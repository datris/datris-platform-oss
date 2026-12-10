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

    test("the default key-check read of a backend is its tryGetSecretMap") {
        val fake = new KeyStoreFake
        fake.backend.tryGetSecretMapForKeyCheck("x/api-keys")
        assert(!fake.reads.isEmpty, "the default delegates to tryGetSecretMap")
    }
}
