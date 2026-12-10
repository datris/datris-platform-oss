package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.DatrisException
import ai.datris.testsupport.GlobalStateFixture
import ch.qos.logback.classic.{Level, Logger => LogbackLogger}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.jopenlibs.vault.VaultException
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory

import java.net.{InetAddress, ServerSocket}
import scala.collection.JavaConverters._

/** E2E follow-up: during a Vault outage the per-request API key check logged
  * `Vault read failed for secret path: secret/oss/api-keys` at ERROR with a
  * full stack trace for every request. The key check's reads now log through
  * [[KeyCheckReadLog]]: no stack trace, the first failure of a path at once,
  * then at most one line a minute with a count, and one INFO when the read
  * succeeds again. Other Vault reads keep their stack trace. */
class KeyCheckReadLogSpec extends AnyFunSuite with GlobalStateFixture {

    private val Min = KeyCheckReadLog.IntervalMs

    // ------------------------------------------------------------ the pure transitions

    test("the first failure of a path logs one line naming the path and the cause, and says repeats are limited") {
        val (s, line) = KeyCheckReadLog.onFailure(Map.empty, "oss/api-keys", "java.net.ConnectException", 1000L)
        assert(s == Map("oss/api-keys" -> KeyCheckReadLog.Entry(1000L, 1000L, 0L)))
        assert(
            line.contains(
                "Vault read failed for secret path: secret/oss/api-keys (java.net.ConnectException) during an API key check; " +
                    "API key checks answer 503 until it can be read. Further failures of this read are logged at most once a minute"
            ),
            line
        )
    }

    test("failures within a minute of the last line are counted, not logged; the next one after it logs the count and resets it") {
        var s = KeyCheckReadLog.onFailure(Map.empty, "oss/api-keys", "c", 0L)._1
        for (t <- Seq(1L, 500L, Min - 1)) {
            val (n, l) = KeyCheckReadLog.onFailure(s, "oss/api-keys", "c", t)
            assert(l.isEmpty, t)
            s = n
        }
        assert(s("oss/api-keys").unlogged == 3L)
        val (after, line) = KeyCheckReadLog.onFailure(s, "oss/api-keys", "java.net.SocketTimeoutException", Min)
        assert(
            line.contains(
                "Vault read failed for secret path: secret/oss/api-keys (java.net.SocketTimeoutException) during an API key check; failing for 60 s, 4 failed reads since the last line"
            ),
            line
        )
        assert(after("oss/api-keys") == KeyCheckReadLog.Entry(0L, Min, 0L))
        // the next minute is limited from the new line
        assert(KeyCheckReadLog.onFailure(after, "oss/api-keys", "c", Min + 1)._2.isEmpty)
        assert(KeyCheckReadLog.onFailure(after, "oss/api-keys", "c", 2 * Min)._2.isDefined)
    }

    test("each path is limited on its own") {
        val s = KeyCheckReadLog.onFailure(Map.empty, "oss/api-keys", "c", 0L)._1
        val (s2, l) = KeyCheckReadLog.onFailure(s, "oss/api-key-metadata", "c", 1L)
        assert(l.exists(_.contains("secret/oss/api-key-metadata")), l)
        assert(s2.keySet == Set("oss/api-keys", "oss/api-key-metadata"))
    }

    test("a success after failures logs one INFO with the unlogged count and clears the path; a success otherwise logs nothing") {
        val s = KeyCheckReadLog.onFailure(KeyCheckReadLog.onFailure(Map.empty, "oss/api-keys", "c", 0L)._1, "oss/api-keys", "c", 10L)._1
        val (cleared, line) = KeyCheckReadLog.onSuccess(s, "oss/api-keys", 125000L)
        assert(cleared.isEmpty)
        assert(
            line.contains(
                "Vault read for secret path: secret/oss/api-keys succeeded again during an API key check after failing for 125 s (1 failed reads since the last line)"
            ),
            line
        )
        assert(KeyCheckReadLog.onSuccess(Map.empty, "oss/api-keys", 1L) == ((Map.empty, None)))
    }

    /** Runs (failed?, atMs) events through the pure transitions; the lines logged, as (level, text). */
    private def replay(events: Seq[(Boolean, Long)], path: String = "oss/api-keys"): (Map[String, KeyCheckReadLog.Entry], List[(String, String)]) =
        events.foldLeft((Map.empty[String, KeyCheckReadLog.Entry], List.empty[(String, String)])) { case ((st, out), (fail, t)) =>
            if (fail) { val (n, l) = KeyCheckReadLog.onFailure(st, path, "c", t); (n, out ++ l.map("ERROR" -> _)) }
            else { val (n, l) = KeyCheckReadLog.onSuccess(st, path, t); (n, out ++ l.map("INFO" -> _)) }
        }

    test("fail, succeed, fail within a minute: exactly one ERROR (the success keeps the window)") {
        val (st, lines) = replay(Seq(true -> 0L, false -> 10L, true -> 20L))
        assert(lines.count(_._1 == "ERROR") == 1, lines)
        assert(lines.count(_._1 == "INFO") == 1, lines)
        assert(st("oss/api-keys").unlogged == 1L, st)
    }

    test("a Vault failing every other read logs at most one ERROR and two INFO lines a minute, and no failure goes uncounted") {
        // 10 minutes of alternating fail/success, 100 ms apart
        val events = (0L until 6000L).map(i => (i % 2 == 0) -> i * 100L)
        val (st, lines) = replay(events)
        val errors = lines.filter(_._1 == "ERROR")
        val infos = lines.filter(_._1 == "INFO")
        assert(errors.size <= 11, errors.size)
        assert(infos.size <= 21, infos.size)
        // every failure is reported exactly once: a first line, or a count in a later line, or still counted in the state
        val counts = "(\\d+) failed reads since".r
        val reported = lines.map { case (_, l) => counts.findFirstMatchIn(l).map(_.group(1).toLong).getOrElse(1L) }.sum
        assert(reported + st.get("oss/api-keys").map(_.unlogged).getOrElse(0L) == 3000L, (reported, st))
    }

    test("a success a minute after the last ERROR forgets the path; the next failure is a first failure again") {
        val (st, lines) = replay(Seq(true -> 0L, false -> 10L, false -> (Min + 1)))
        assert(st.isEmpty, st)
        assert(lines.size == 2, lines)
        val (_, again) = KeyCheckReadLog.onFailure(st, "oss/api-keys", "c", Min + 2)
        assert(again.exists(_.contains("Further failures of this read are logged at most once a minute")), again)
    }

    test("a recovered path failing again after the window logs the count, not a first failure") {
        val (_, lines) = replay(Seq(true -> 0L, false -> 10L, true -> 20L, true -> (Min + 5)))
        assert(lines.map(_._1) == List("ERROR", "INFO", "ERROR"), lines)
        assert(lines.last._2.contains("2 failed reads since the last line"), lines)
    }

    test("at most MaxPaths paths are kept; a new one drops the path logged longest ago") {
        val full = (0 until KeyCheckReadLog.MaxPaths).foldLeft(Map.empty[String, KeyCheckReadLog.Entry]) { (st, i) =>
            KeyCheckReadLog.onFailure(st, "p" + i, "c", i.toLong)._1
        }
        assert(full.size == KeyCheckReadLog.MaxPaths)
        val (next, line) = KeyCheckReadLog.onFailure(full, "new", "c", 1000L)
        assert(next.size == KeyCheckReadLog.MaxPaths && next.contains("new") && !next.contains("p0"), next.keySet)
        assert(line.isDefined)
    }

    test("the cause is the root cause's class, or our own HTTP status text; never a driver message") {
        val wrapped = new VaultException(new java.net.ConnectException("Connection refused to http://vault:8200/v1/secret/data/oss/api-keys"))
        assert(KeyCheckReadLog.causeOf(wrapped) == "java.net.ConnectException")
        assert(KeyCheckReadLog.causeOf(new VaultException("http://vault:8200 secret detail")) == classOf[VaultException].getName)
        assert(KeyCheckReadLog.causeOf(new DatrisException("Vault read returned HTTP 403")) == "Vault read returned HTTP 403")
        assert(KeyCheckReadLog.causeOf(null) == "unknown")
    }

    // ------------------------------------------------------------ against a Vault that refuses connections

    private def capture[A](body: => A): (A, List[ILoggingEvent]) = {
        val logger = LoggerFactory.getLogger(classOf[VaultSecretsUtil]).asInstanceOf[LogbackLogger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        logger.addAppender(appender)
        val saved = logger.getLevel
        logger.setLevel(Level.DEBUG)
        try {
            val r = body
            (r, appender.list.asScala.toList)
        } finally {
            logger.detachAppender(appender)
            logger.setLevel(saved)
        }
    }

    /** A loopback address nothing listens on: every connection is refused at once. */
    private def deadVault(): String = {
        val s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
        val port = s.getLocalPort
        s.close()
        "http://127.0.0.1:" + port
    }

    test("key-check reads during an outage: one ERROR without a stack trace for many failed reads; every read still fails") {
        val client = VaultSecretsUtilBuilder.clientFor(deadVault(), "t", VaultTimeouts(1, 1))
        val (results, events) = capture((1 to 20).map(_ => client.tryGetSecretMapForKeyCheck("test/api-keys")))
        assert(results.forall(_.isFailure), results)
        val errors = events.filter(_.getLevel == Level.ERROR)
        assert(errors.size == 1, errors.map(_.getFormattedMessage))
        assert(errors.head.getThrowableProxy == null, "no stack trace on the key-check path")
        assert(errors.head.getFormattedMessage.startsWith("Vault read failed for secret path: secret/test/api-keys ("), errors.head.getFormattedMessage)
        assert(!errors.head.getFormattedMessage.contains("127.0.0.1"), errors.head.getFormattedMessage)
        assert(KeyCheckReadLog.state("test/api-keys").unlogged == 19L)
    }

    test("other Vault reads keep their ERROR with the stack trace on every failure") {
        val client = VaultSecretsUtilBuilder.clientFor(deadVault(), "t", VaultTimeouts(1, 1))
        val (_, events) = capture {
            client.tryGetSecretMap("test/other")
            client.tryGetSecretMap("test/other")
            client.getSecretMap("test/other")
        }
        val errors = events.filter(_.getLevel == Level.ERROR)
        assert(errors.size == 3, errors.map(_.getFormattedMessage))
        assert(errors.forall(e => e.getThrowableProxy != null && e.getFormattedMessage == "Vault read failed for secret path: secret/test/other"), errors)
        assert(KeyCheckReadLog.state.isEmpty, "non key-check reads do not enter the key-check log")
    }

    test("the API key check reads through the limited path: KeyStoreUnavailableException every request, one ERROR") {
        val client = VaultSecretsUtilBuilder.clientFor(deadVault(), "t", VaultTimeouts(1, 1))
        val savedBackend = SecretMapStore.backendOverride
        try {
            SecretMapStore.backendOverride = client
            GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv().copy(useApiKeys = true, useAuditLog = false, apiKeysSecretName = "test/api-keys"))
            val (_, events) = capture {
                for (i <- 1 to 5) intercept[KeyStoreUnavailableException](APIKeyValidator.resolveKey("presented-" + i))
            }
            val errors = events.filter(_.getLevel == Level.ERROR)
            assert(errors.size == 1 && errors.head.getThrowableProxy == null, errors.map(_.getFormattedMessage))
            assert(errors.head.getFormattedMessage.contains("during an API key check"), errors.head.getFormattedMessage)
        } finally SecretMapStore.backendOverride = savedBackend
    }

    test("the stack trace of a key-check read failure is logged at DEBUG only") {
        val client = VaultSecretsUtilBuilder.clientFor(deadVault(), "t", VaultTimeouts(1, 1))
        val (_, events) = capture((1 to 3).map(_ => client.tryGetSecretMapForKeyCheck("test/api-keys")))
        val debug = events.filter(_.getLevel == Level.DEBUG).filter(_.getFormattedMessage == "key-check Vault read fault")
        assert(debug.size == 3 && debug.forall(_.getThrowableProxy != null), events.map(e => (e.getLevel, e.getFormattedMessage)))
        assert(events.filter(_.getLevel == Level.ERROR).forall(_.getThrowableProxy == null))
    }

    test("keyDirectory (tap runs, scope scans, owner lookups) keeps the full ERROR and stays out of the key-check log") {
        val client = VaultSecretsUtilBuilder.clientFor(deadVault(), "t", VaultTimeouts(1, 1))
        val savedBackend = SecretMapStore.backendOverride
        try {
            SecretMapStore.backendOverride = client
            GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv().copy(useApiKeys = true, useAuditLog = false, apiKeysSecretName = "test/api-keys"))
            val (_, events) = capture {
                intercept[Exception](APIKeyValidator.keyDirectory().all())
                intercept[Exception](APIKeyValidator.keyDirectory().all())
            }
            val errors = events.filter(_.getLevel == Level.ERROR)
            assert(errors.size == 2, errors.map(_.getFormattedMessage))
            assert(
                errors.forall(e => e.getThrowableProxy != null && e.getFormattedMessage == "Vault read failed for secret path: secret/test/api-keys"),
                errors
            )
            assert(KeyCheckReadLog.state.isEmpty, KeyCheckReadLog.state)
        } finally SecretMapStore.backendOverride = savedBackend
    }

    test("the default key-check read of a backend is its tryGetSecretMap") {
        val fake = new KeyStoreFake
        fake.backend.tryGetSecretMapForKeyCheck("x/api-keys")
        assert(!fake.reads.isEmpty, "the default delegates to tryGetSecretMap")
    }
}
