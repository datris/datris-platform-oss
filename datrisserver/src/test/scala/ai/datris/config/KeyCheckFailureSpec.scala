package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.ApiErrors
import ai.datris.config.StartupGateReflect._
import ai.datris.model.DatrisException
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{APIKeyValidator, RevokedKeyException, StoreUnreadableException}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.mockito.Mockito.mock
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

/** plans/stories/api-key-rejected-at-startup.md (owner ruling 2026-12-08:
  * decisions as recommended).
  *
  * Decision 4: only a throwable that is NOT a `DatrisException` inside the
  * key check (a fault in the server, such as the NullPointerException of the
  * half-built environment) becomes `503 {"error":"API key could not be
  * checked"}`; every `DatrisException` keeps its message, so an unknown,
  * missing, revoked or rotated-away key, an absent key secret and unparseable
  * key metadata stay `401` with today's body, and a key-store read failure
  * stays `503`.
  *
  * Decision 5: the rejection log line gains the route and the remote address
  * only: ` (route=<METHOD> <path>, from=<address>)`. No key value, no part of
  * one, no fingerprint.
  *
  * Seams (by reflection, [[StartupGateReflect]]):
  * `APIKeyValidator.KeyCheckFailedMessage` and
  * `TenantInterceptor.rejectionReason(e: Throwable): String`.
  * Tests marked "pin" pass before and after the story. */
class KeyCheckFailureSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val Key = "sk-7f3a9c2e5b1d4068aa91c0de55e1b2f3"
    private val CheckFailedBody = "{\"error\":\"API key could not be checked\"}"

    override def beforeEach(): Unit = APIKeyValidator.invalidateCache()
    override def afterEach(): Unit = APIKeyValidator.invalidateCache()

    // ------------------------------------------------------------ Acceptance 3

    test("KeyCheckFailedMessage is 'API key could not be checked' and rejectionResponse answers it 503 with that body") {
        val m = keyCheckFailedMessage
        assert(m == "API key could not be checked")
        assert(CapabilityInterceptor.rejectionResponse(m) == ((503, CheckFailedBody)))
    }

    test("pin: Invalid x-api-key and a revoked reason stay 401 with today's body") {
        assert(CapabilityInterceptor.rejectionResponse(APIKeyValidator.InvalidKeyMessage) == ((401, CapabilityInterceptor.RejectedKeyBody)))
        assert(CapabilityInterceptor.rejectionResponse(new RevokedKeyException("old").getMessage) == ((401, CapabilityInterceptor.RejectedKeyBody)))
        assert(CapabilityInterceptor.RejectedKeyBody == "{\"error\":\"API key is revoked or invalid\"}")
    }

    // ------------------------------------------------------------ Acceptance 4

    test("rejectionReason: a NullPointerException (and any other non-DatrisException) is KeyCheckFailedMessage") {
        val m = keyCheckFailedMessage
        assert(rejectionReason(new NullPointerException) == m)
        assert(
            rejectionReason(new NullPointerException(
                "Cannot invoke \"ai.datris.model.DatrisEnvironment.useApiKeys()\" because the return value of \"ai.datris.model.DatrisEnvironment$.values()\" is null"
            )) == m
        )
        assert(rejectionReason(new IllegalStateException("boom")) == m)
        assert(rejectionReason(new RuntimeException()) == m)
    }

    test("rejectionReason: a DatrisException keeps its message (Invalid x-api-key, missing, revoked, store outage)") {
        assert(rejectionReason(new DatrisException("Invalid x-api-key")) == "Invalid x-api-key")
        assert(rejectionReason(new DatrisException(APIKeyValidator.MissingKeyMessage)) == APIKeyValidator.MissingKeyMessage)
        assert(rejectionReason(new RevokedKeyException("old")) == "API key 'old' is revoked")
        assert(rejectionReason(new DatrisException(APIKeyValidator.KeyStoreUnavailableMessage)) == APIKeyValidator.KeyStoreUnavailableMessage)
        assert(rejectionReason(new DatrisException(APIKeyValidator.MetadataUnavailableMessage)) == APIKeyValidator.MetadataUnavailableMessage)
    }

    test("Decision 4: an absent key secret and unparseable key metadata stay 401, not the new 503") {
        val absent = new DatrisException("The Secrets Manager entry for value: oss/api-keys was not found")
        val unparseable = new DatrisException("Failed to parse metadata for API key 'k': Expected BEGIN_OBJECT")
        for (e <- Seq(absent, unparseable)) {
            val reason = rejectionReason(e)
            assert(reason == e.getMessage)
            assert(CapabilityInterceptor.rejectionResponse(reason) == ((401, CapabilityInterceptor.RejectedKeyBody)), reason)
        }
    }

    test("a store-unreadable fault inside the key check is a 503, consistent with the key-store story") {
        // StoreUnreadableException is not a DatrisException: inside the key
        // check it becomes KeyCheckFailedMessage (503), never a 401.
        val (status, _) = CapabilityInterceptor.rejectionResponse(rejectionReason(new StoreUnreadableException("key")))
        assert(status == 503)
    }

    // ------------------------------------------------------------ pins: what does not change

    test("pin: an unknown, rotated-away or revoked key's rejection is 401 with today's body, at the interceptor and a controller") {
        // The key check's own answers (APIKeyValidatorOutageRecoverySpec pins
        // that an unknown or rotated-away value is "Invalid x-api-key").
        for (e <- Seq(new ai.datris.util.KeyCheckException(APIKeyValidator.InvalidKeyMessage), new RevokedKeyException("old"))) {
            assert(CapabilityInterceptor.rejectionResponse(e.getMessage) == ((401, "{\"error\":\"API key is revoked or invalid\"}")), e.getMessage)
            assert(ApiErrors.classify(e) == ((401, "{\"error\":\"API key is revoked or invalid\"}")), e.getMessage)
        }
    }

    test("pin: a missing key is 401 Authentication required at a controller") {
        assert(ApiErrors.classify(new ai.datris.util.KeyCheckException(APIKeyValidator.MissingKeyMessage)) == ((
            401,
            "{\"error\":\"Authentication required\"}"
        )))
    }

    test("pin: a key-store or metadata read failure stays 503 with today's bodies") {
        assert(CapabilityInterceptor.rejectionResponse(APIKeyValidator.KeyStoreUnavailableMessage) == ((503, "{\"error\":\"API key store unavailable\"}")))
        assert(CapabilityInterceptor.rejectionResponse(APIKeyValidator.MetadataUnavailableMessage) == ((503, "{\"error\":\"API key metadata unavailable\"}")))
        assert(ApiErrors.classify(new StoreUnreadableException("key")) == ((503, "{\"error\":\"Could not read the key store; nothing was changed\"}")))
    }

    // ------------------------------------------------------------ TenantInterceptor: a server fault in the key check

    /** A presented key checked against the half-built environment of a
      * starting server (`DatrisEnvironment.values` null), as in the e2e log:
      * the key check throws a NullPointerException. */
    private def rejectAtStartup(uri: String, remote: String): (scala.collection.mutable.Map[String, AnyRef], List[ILoggingEvent]) = {
        GlobalStateFixture.installEnv(null)
        val logger = org.slf4j.LoggerFactory.getLogger(classOf[TenantInterceptor]).asInstanceOf[ch.qos.logback.classic.Logger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        logger.addAppender(appender)
        val savedLevel = logger.getLevel
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG)
        try {
            val (req, attrs) = request("GET", uri, remote, "x-api-key" -> Key)
            val proceed = new TenantInterceptor().preHandle(req, mock(classOf[jakarta.servlet.http.HttpServletResponse]), new Object)
            assert(proceed)
            (attrs, appender.list.asScala.toList)
        } finally {
            logger.detachAppender(appender)
            logger.setLevel(savedLevel)
        }
    }

    test("a server fault in the key check is recorded as KeyCheckFailedMessage, so the caller gets 503, never 401 or the exception text") {
        val (attrs, _) = rejectAtStartup("/api/v1/version", "172.20.0.1")
        val reason = attrs.get(TenantInterceptor.ApiKeyRejectedAttr).map(_.toString).getOrElse(fail("no rejection recorded"))
        assert(reason == keyCheckFailedMessage, "recorded reason: " + reason)
        assert(CapabilityInterceptor.rejectionResponse(reason) == ((503, CheckFailedBody)))
    }

    // ------------------------------------------------------------ Acceptance 5: the log line

    private def rejectionLines(events: List[ILoggingEvent]): List[String] =
        events.map(_.getFormattedMessage).filter(_.contains("Rejected presented x-api-key"))

    test("the rejection log line names route=GET /api/v1/version and from=<remote address>") {
        val (_, events) = rejectAtStartup("/api/v1/version", "172.20.0.1")
        val lines = rejectionLines(events)
        assert(lines.size == 1, "rejection lines: " + lines)
        assert(lines.head.contains("route=GET /api/v1/version"), lines.head)
        assert(lines.head.contains("from=172.20.0.1"), lines.head)
    }

    test("pin: the rejection log line carries no key material: not the value, no part of it, no fingerprint") {
        val (_, events) = rejectAtStartup("/api/v1/version", "172.20.0.1")
        val lines = rejectionLines(events)
        assert(lines.nonEmpty, "no rejection line logged")
        val all = events.map(e => e.getFormattedMessage + Option(e.getThrowableProxy).map(_.getMessage).getOrElse(""))
        for (l <- all) {
            assert(!l.contains(Key), l)
            Key.sliding(6).foreach(w => assert(!l.contains(w), "a piece of the key ('" + w + "') is in: " + l))
        }
        for (l <- lines) {
            assert("""[0-9a-fA-F]{8,}""".r.findFirstIn(l).isEmpty, "a hex run (a fingerprint?) is in: " + l)
            assert(!l.toLowerCase.contains("fingerprint") && !l.toLowerCase.contains("sha"), l)
        }
    }

    test("pin: the log line still starts 'Rejected presented x-api-key: ' (anything grepping by prefix keeps working)") {
        val (_, events) = rejectAtStartup("/api/v1/version", "172.20.0.1")
        assert(rejectionLines(events).forall(_.startsWith("Rejected presented x-api-key: ")))
    }

    test("the route in the log line is made log-safe (no forged line from a crafted path)") {
        val (_, events) = rejectAtStartup("/api/v1/version\nRejected presented x-api-key: forged", "10.1.2.3")
        val lines = rejectionLines(events)
        assert(lines.size == 1, lines)
        assert(!lines.head.contains("\n"), lines.head)
        assert(lines.head.contains("from=10.1.2.3"), lines.head)
    }
}
