package ai.datris.incident

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.DatrisEnvironment
import ai.datris.util.{KeyStoreFake, KeyStoreReflect}
import ai.datris.util.KeyStoreFake._
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.google.gson.JsonParser
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory

import java.util.concurrent.CopyOnWriteArrayList
import scala.collection.JavaConverters._

/** Story: Key and secret writes refuse to proceed when the store could not be
  * read (plans/stories/api-key-store-write-after-failed-read.md), Acceptance
  * bullet 8 (`RecoveryKeyUnreadableStoreSpec`), rows 7-9, Decision 7, Step 5.
  *
  * `RecoveryKey.ensure()` over [[KeyStoreFake]] through
  * `SecretMapStore.backendOverride`: with either key secret unreadable it
  * writes nothing, audits nothing, does not throw and logs at ERROR "could
  * not read the key store; the recovery-agent key was not issued and nothing
  * was changed". */
class RecoveryKeyUnreadableStoreSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val ApiKeys = "test/api-keys"
    private val Metadata = "test/api-key-metadata"

    private var fake: KeyStoreFake = _
    private val audits = new CopyOnWriteArrayList[AuditEntry]()
    private var saved: DatrisEnvironment = _
    private val keysOn: DatrisEnvironment = ScopeDenialFixtures.auditEnv() // useApiKeys = true

    override def beforeEach(): Unit = {
        fake = new KeyStoreFake
        audits.clear()
        saved = DatrisEnvironment.values
        ScopeDenialFixtures.install(keysOn)
        AuditLog.sinkOverride = (e: AuditEntry) => { audits.add(e); () }
    }

    override def afterEach(): Unit = {
        KeyStoreReflect.reset()
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(saved)
    }

    private def install(): Unit = KeyStoreReflect.setBackend(fake.backend)

    private val others = Map("ui" -> "ui-value-000000000001", "agent" -> "agent-value-0000000002")
    private val othersMeta = Map("agent" -> """{"capabilities":["pipeline:read"],"revoked":false,"keyId":"k_2"}""")

    private def capsJson(caps: Seq[String]): String =
        s"""{"capabilities":[${caps.map("\"" + _ + "\"").mkString(",")}],"createdBy":"system:recovery-agent","revoked":false,"keyId":"k_9"}"""

    private def withErrors[T](f: => T): (T, List[String]) = {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[ch.qos.logback.classic.Logger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        root.addAppender(appender)
        try {
            val r = f
            (r, appender.list.asScala.toList.filter(_.getLevel == Level.ERROR).map(_.getFormattedMessage))
        } finally root.detachAppender(appender)
    }

    private def assertSkipped(what: String, before: Map[String, Map[String, String]]): Unit = {
        val (_, errors) = withErrors(RecoveryKey.ensure()) // must not throw
        assert(fake.attempts.isEmpty, what + ": wrote " + fake.attempts)
        assert(fake.snapshot == before, what + ": the store changed")
        assert(audits.isEmpty, what + ": audited " + audits)
        assert(
            errors.exists(_.toLowerCase.contains("could not read the key store")),
            what + ": no ERROR saying the key store could not be read: " + errors
        )
        errors.foreach(e => LeakMarkers.foreach(m => assert(!e.contains(m), what + ": store detail logged: " + e)))
    }

    for (f <- Failures) {
        test(s"api-keys unreadable ($f): ensure writes nothing, audits nothing, does not throw, logs at ERROR") {
            fake.seed(ApiKeys, others)
            fake.seed(Metadata, othersMeta)
            install()
            fake.failRead(ApiKeys, f)
            assertSkipped("api-keys " + f, fake.snapshot)
        }

        test(s"api-key-metadata unreadable, label absent ($f): ensure writes nothing (neither secret)") {
            fake.seed(ApiKeys, others)
            fake.seed(Metadata, othersMeta)
            install()
            fake.failRead(Metadata, f)
            assertSkipped("metadata " + f, fake.snapshot)
        }

        test(s"label present and api-key-metadata unreadable ($f): nothing is written or granted") {
            fake.seed(ApiKeys, others + (RecoveryKey.Label -> "recovery-value-0000000003"))
            fake.seed(Metadata, othersMeta + (RecoveryKey.Label -> capsJson(RecoveryKey.Capabilities.filterNot(_ == "config:read"))))
            install()
            fake.failRead(Metadata, f)
            assertSkipped("grant " + f, fake.snapshot)
        }
    }

    test("api-keys absent and metadata unreadable: nothing is issued") {
        install()
        fake.failRead(Metadata, Error)
        assertSkipped("fresh keys, unreadable metadata", fake.snapshot)
    }

    test("pin: 'not found' (fresh store): ensure issues the key to both secrets and audits the issue") {
        install()
        RecoveryKey.ensure()
        val keys = fake.get(ApiKeys).getOrElse(fail("api-keys not written"))
        assert(keys.keySet == Set(RecoveryKey.Label), keys.keySet)
        val meta = fake.get(Metadata).getOrElse(fail("metadata not written"))
        val caps = JsonParser.parseString(meta(RecoveryKey.Label)).getAsJsonObject.getAsJsonArray("capabilities").asScala.map(_.getAsString).toList
        assert(caps == RecoveryKey.Capabilities.toList)
        assert(audits.asScala.exists(a => a.category == "key" && a.action == "issue"), audits)
    }

    test("pin: healthy store with other keys: ensure adds the label and keeps every other key and metadata entry") {
        fake.seed(ApiKeys, others)
        fake.seed(Metadata, othersMeta)
        install()
        RecoveryKey.ensure()
        assert(fake.get(ApiKeys).get - RecoveryKey.Label == others)
        assert(fake.get(Metadata).get - RecoveryKey.Label == othersMeta)
    }

    test("pin: healthy store, label present with an old capability list: the missing capability is granted, others kept, audited as grant") {
        fake.seed(ApiKeys, others + (RecoveryKey.Label -> "recovery-value-0000000003"))
        fake.seed(Metadata, othersMeta + (RecoveryKey.Label -> capsJson(RecoveryKey.Capabilities.filterNot(_ == "config:read"))))
        install()
        RecoveryKey.ensure()
        assert(fake.writesTo(ApiKeys).isEmpty, "the key value is never rewritten")
        val meta = fake.get(Metadata).get
        assert(meta - RecoveryKey.Label == othersMeta)
        val caps = JsonParser.parseString(meta(RecoveryKey.Label)).getAsJsonObject.getAsJsonArray("capabilities").asScala.map(_.getAsString).toSet
        assert(caps == RecoveryKey.Capabilities.toSet)
        assert(audits.asScala.exists(a => a.category == "key" && a.action == "grant"), audits)
    }

    test("pin: API keys off: ensure reads and writes nothing") {
        ScopeDenialFixtures.install(keysOn.copy(useApiKeys = false))
        install()
        RecoveryKey.ensure()
        assert(fake.reads.isEmpty && fake.attempts.isEmpty)
    }
}
