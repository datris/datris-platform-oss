package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditActor
import ai.datris.testsupport.GlobalStateFixture
import ch.qos.logback.classic.{Level, Logger => LogbackLogger}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.google.gson.JsonParser
import org.bson.Document
import org.scalatest.BeforeAndAfterEach
import org.scalatest.concurrent.Eventually
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.time.{Millis, Seconds, Span}
import org.slf4j.LoggerFactory

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._
import scala.collection.mutable

/** plans/stories/access-ledger-store-exact-reads.md, Acceptance,
  * `AccessLedgerSpec`. Owner rulings 2026-12-14: on by default, no expiry by
  * default (`retentionDays: 0`), and the record never stores SQL text or
  * anything from the result.
  *
  * No Mongo: the collection is a [[FakeIndexCollection]] behind
  * `AccessLedger.collectionOverride`; records go to `sinkOverride` (captured
  * on the request thread) or `persistOverride` (the real queue and writer
  * thread). The seam is listed in [[LedgerFixtures]] and
  * [[AccessLedgerRoutesSpec]]; the record fields read here:
  * {{{
  * // ai.datris.ledger.AccessRecord
  * final case class AccessRecord(ts: java.time.Instant, actor: ai.datris.audit.AuditActorInfo,
  *     route: String,            // "POST /api/v1/query/objectstore"
  *     access: String,           // the capability key, "query:objectstore"
  *     accessType: String, datasets: Seq[AccessDataset], resolution: String, flagged: Boolean,
  *     outcome: String,          // "success" | "failure" (an open string)
  *     agentSession: Option[String], reason: Option[String], incident: Option[String],
  *     pipeline: Option[String], catalog: Option[String], unresolvedReason: Option[String],
  *     rowCount: Option[Long], durationMs: Option[Long], tableName: String) {
  *   def toJson: com.google.gson.JsonObject
  *   def toDocument: org.bson.Document      // toJson plus a BSON Date `tsDate`
  * }
  * }}}
  */
class AccessLedgerSpec extends AnyFunSuite with BeforeAndAfterEach with Eventually with GlobalStateFixture {
    import LedgerFixtures._

    implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(30, Seconds), interval = Span(20, Millis))

    private val sunk = mutable.ArrayBuffer[AccessRecord]()

    private def captureSink(): Unit = {
        sunk.clear()
        AccessLedger.sinkOverride = (r: AccessRecord) => sunk.synchronized { sunk += r; () }
    }

    private def captured: List[AccessRecord] = sunk.synchronized(sunk.toList)

    override def afterEach(): Unit = {
        // A test that used the real writer leaves nothing queued behind it.
        try eventually(assert(AccessLedger.queueDepth == 0))
        finally super.afterEach()
    }

    private def ledgerWarnings(body: => Unit): List[String] = {
        val logger = LoggerFactory.getLogger("ai.datris.ledger").asInstanceOf[LogbackLogger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        logger.addAppender(appender)
        try body
        finally logger.detachAppender(appender)
        appender.list.asScala.filter(_.getLevel == Level.WARN).map(_.getFormattedMessage).toList
    }

    private def writerThreads: Int = Thread.getAllStackTraces.keySet.asScala.count(_.getName == WriterThread)

    private val ordersConfigs = Seq(objectStorePipeline("orders", catalog = "Sales"), objectStorePipeline("other"))
    private def ordersRead(rows: Long = 2L): ResolvedAccess = AccessLedgerRoutes.objectStore("orders", ordersConfigs).copy(rowCount = Some(rows))

    // ------------------------------------------------------------ bullet 1

    test("flag unset: the ledger is on") {
        val e = baseEnv().copy(accessLedgerTableName = Table) // no ledger flag passed
        assert(e.useAccessLedger, "DatrisEnvironment defaults useAccessLedger to true")
        assert(e.accessLedgerRetentionDays == 0, "no expiry by default")
        assert(!e.accessLedgerStrict, "strict is off by default")
        val coll = activate(e)
        assert(AccessLedger.enabled)
        assert(!AccessLedger.strict)
        assert(coll.has("tsDate_1"), "the collection's index was created at startup: " + coll.indexes.keys)
        captureSink()
        assert(AccessLedger.record(objectStoreRequest(), ordersRead(), "success"))
        assert(captured.size == 1)
    }

    test("flag unset: the ledger is on (application.yaml, compose and StartupRunner default it to true)") {
        val yaml = new org.yaml.snakeyaml.Yaml()
            .load[java.util.Map[String, Any]](read(repoRoot.resolve("datrisserver/src/main/resources/application.yaml")))
            .asScala
        assert(yaml.get("useAccessLedger").map(_.toString).contains("true"), "application.yaml useAccessLedger: " + yaml.get("useAccessLedger"))
        val block = yaml.get("accessLedger").collect { case m: java.util.Map[_, _] => m.asScala.map { case (k, v) => k.toString -> v }.toMap }
            .getOrElse(fail("application.yaml has no accessLedger block"))
        assert(block.get("retentionDays").map(_.toString).contains("0"), block)
        assert(block.get("strict").map(_.toString).contains("false"), block)

        for (f <- Seq("docker-compose.yml", "docker-compose.standalone.yml")) {
            val text = read(repoRoot.resolve(f))
            assert(text.contains("\"${USE_ACCESS_LEDGER:-true}\""), f + " passes USE_ACCESS_LEDGER through with default true")
            assert(text.contains("${ACCESS_LEDGER_RETENTION_DAYS"), f + " passes ACCESS_LEDGER_RETENTION_DAYS through")
            assert(text.contains("${ACCESS_LEDGER_STRICT"), f + " passes ACCESS_LEDGER_STRICT through")
        }

        val startup = read(mainScala.resolve("StartupRunner.scala"))
        assert(startup.contains("${useAccessLedger:true}"), "StartupRunner reads the flag with default true")
        assert(startup.contains("\"-access-ledger\""), "StartupRunner names the {env}-access-ledger collection")
        assert(startup.contains("AccessLedger.start("), "StartupRunner starts the ledger")
    }

    // ------------------------------------------------------------ bullet 2

    test("collection or index creation fails at startup: WARN, ledger disabled, startup continues") {
        // The collection cannot be had at all.
        GlobalStateFixture.installEnv(env())
        AccessLedger.collectionOverride = (_: String) => throw new IllegalStateException("config store unreachable")
        var started = true
        val w1 = ledgerWarnings { started = AccessLedger.start() } // must not throw
        assert(!started)
        assert(!AccessLedger.enabled, "the ledger runs disabled")
        assert(w1.nonEmpty, "a WARN on a logger under ai.datris.ledger")
        captureSink()
        assert(!AccessLedger.record(objectStoreRequest(), ordersRead(), "success"), "a disabled ledger records nothing")
        assert(captured.isEmpty)

        // The collection is there but refuses the index.
        val refusing = new FakeIndexCollection(Table)
        refusing.failCreateIndex = true
        AccessLedger.collectionOverride = (_: String) => refusing.collection
        val w2 = ledgerWarnings { started = AccessLedger.start() }
        assert(!started)
        assert(!AccessLedger.enabled)
        assert(w2.nonEmpty, "a WARN on a logger under ai.datris.ledger")
        assert(!AccessLedger.record(objectStoreRequest(), ordersRead(), "success"))
        assert(captured.isEmpty)
    }

    // ------------------------------------------------------------ bullet 3

    test("off: record returns false and nothing is queued") {
        GlobalStateFixture.installEnv(env(on = false))
        val asked = new AtomicInteger(0)
        val coll = new FakeIndexCollection(Table)
        AccessLedger.collectionOverride = (_: String) => { asked.incrementAndGet(); coll.collection }
        assert(!AccessLedger.start())
        assert(asked.get == 0, "no collection is created with the ledger off")
        assert(coll.calls.isEmpty)
        assert(!AccessLedger.enabled && !AccessLedger.strict)
        assert(AccessLedger.acceptingWrites, "off never refuses a request")

        captureSink()
        val depth = AccessLedger.queueDepth
        assert(!AccessLedger.record(objectStoreRequest(IdentityHeaders), ordersRead(), "success"))
        assert(captured.isEmpty, "nothing reaches the sink")
        assert(AccessLedger.queueDepth == depth, "nothing is queued")

        // Turned off after an earlier start in the same process: still nothing.
        activate(env())
        GlobalStateFixture.installEnv(env(on = false))
        assert(!AccessLedger.enabled)
        assert(!AccessLedger.record(objectStoreRequest(), ordersRead(), "success"))
        assert(captured.isEmpty)
    }

    test("flag on but never started (a unit spec without Mongo): record returns false and no writer thread starts") {
        // Every existing spec that builds an environment gets useAccessLedger = true
        // by default and never runs StartupRunner: it must not start a writer.
        GlobalStateFixture.installEnv(baseEnv())
        assert(baseEnv().useAccessLedger)
        AccessLedger.active = false
        val threadsBefore = writerThreads
        assert(!AccessLedger.enabled)
        assert(!AccessLedger.record(objectStoreRequest(IdentityHeaders), ordersRead(), "success"))
        assert(!AccessLedger.record(null, ordersRead(), "success"), "a null request is not a throw")
        assert(AccessLedger.queueDepth == 0)
        assert(writerThreads == threadsBefore, "no access-ledger-writer thread was started")
    }

    // ------------------------------------------------------------ bullet 4

    test("on: one document per read with actor, route, access and datasets") {
        activate(env())
        captureSink()
        assert(AccessLedger.record(objectStoreRequest(IdentityHeaders), ordersRead(rows = 3), "success", durationMs = Some(12L)))
        assert(captured.size == 1, "one record per read")
        val rec = captured.head
        assert(rec.route == "POST /api/v1/query/objectstore")
        assert(rec.access == "query:objectstore")
        assert(rec.accessType == "rows")
        assert(rec.outcome == "success")
        assert(rec.rowCount.contains(3L))
        assert(rec.resolution == "exact" && !rec.flagged)
        assert(rec.pipeline.contains("orders"))
        assert(rec.agentSession.contains("session-42"))
        assert(rec.reason.contains("weekly check"))
        assert(rec.tableName == Table, "the collection is resolved on the request thread")
        assert(rec.actor.actorType == "api-key")
        assert(rec.actor.label == "agent-one")
        assert(rec.incident.isEmpty, "no incident header was sent")

        val doc: Document = rec.toDocument
        assert(doc.get("tsDate").isInstanceOf[java.util.Date], "a BSON date for the index")
        assert(doc.getString("ts") != null)
        val actor = doc.get("actor", classOf[Document])
        assert(actor.getString("label") == "agent-one")
        assert(actor.getString("type") == "api-key")
        assert(actor.getString("keyId") == "kid-1")
        assert(doc.getString("route") == "POST /api/v1/query/objectstore")
        assert(doc.getString("access") == "query:objectstore")
        assert(doc.getString("accessType") == "rows")
        assert(doc.getString("pipeline") == "orders")
        assert(doc.getString("catalog") == "Sales")
        assert(doc.getString("agentSession") == "session-42")
        assert(doc.getString("reason") == "weekly check")
        assert(doc.getString("resolution") == "exact")
        assert(doc.getBoolean("flagged") == false)
        assert(doc.getString("outcome") == "success")
        assert(doc.get("rowCount").asInstanceOf[Number].longValue() == 3L)
        assert(doc.get("durationMs").asInstanceOf[Number].longValue() == 12L)
        val datasets = doc.getList("datasets", classOf[Document]).asScala
        assert(datasets.size == 1)
        assert(datasets.head.getString("datasetId") == AccessLedgerRoutes.objectStore("orders", ordersConfigs).datasets.head.datasetId.get)
        assert(datasets.head.getString("datasetId").startsWith("dataset:objectstore:"))
        assert(datasets.head.getString("kind") == "objectstore")
        assert(datasets.head.getList("pipelines", classOf[String]).asScala == Seq("orders"))
        assert(datasets.head.getString("resolution") == "exact")

        // The same as JSON (what story 4 serves).
        val json = rec.toJson
        assert(json.getAsJsonObject("actor").get("label").getAsString == "agent-one")
        assert(json.get("route").getAsString == "POST /api/v1/query/objectstore")
    }

    test("on: agentSession, reason and incident are written only when sent; a store failure is outcome failure") {
        activate(env())
        captureSink()
        assert(AccessLedger.record(objectStoreRequest(), ordersRead(), "failure"))
        val doc = captured.head.toDocument
        Seq("agentSession", "reason", "incident").foreach(k => assert(!doc.containsKey(k), k + " is absent when not sent: " + doc.toJson))
        assert(doc.getString("outcome") == "failure")
        // Every read is one record: a second read is a second record.
        assert(AccessLedger.record(objectStoreRequest(), ordersRead(), "success"))
        assert(captured.size == 2)
        // An incident header is kept exactly as the audit log's trust rule keeps it.
        val withIncident = objectStoreRequest(IdentityHeaders + (AuditActor.HeaderIncident -> "inc-7"))
        assert(AccessLedger.record(withIncident, ordersRead(), "success"))
        assert(captured.last.incident == AuditActor.incidentOf(withIncident))
    }

    // ------------------------------------------------------------ bullet 5

    test("the document holds no key from the result rows") {
        activate(env())
        captureSink()
        // What the store answered; only its size may reach the ledger.
        val rows = Seq(
            Map("ssn" -> "123-45-6789", "email" -> "jane@example.invalid", "salary" -> "98765"),
            Map("ssn" -> "987-65-4321", "email" -> "joe@example.invalid", "salary" -> "56789")
        )
        assert(AccessLedger.record(objectStoreRequest(IdentityHeaders), ordersRead(rows = rows.size.toLong), "success"))
        val sql = "SELECT ssn, salary FROM HR.PAYROLL WHERE email = 'jane@example.invalid'"
        val sqlReq = request("POST", "/api/v1/query/snowflake", IdentityHeaders, key("agent-one"))
        val sf = warehousePipeline("trades", "snowflake")
        assert(AccessLedger.record(sqlReq, AccessLedgerRoutes.warehouse("snowflake", "trades", Some(sql), Seq(sf)).copy(rowCount = Some(2L)), "success"))
        assert(captured.size == 2)

        // Decision 2's shape, plus the optional fields stories 2 and 3 add.
        val allowedTop = Set(
            "ts",
            "tsDate",
            "actor",
            "agentSession",
            "reason",
            "incident",
            "route",
            "access",
            "accessType",
            "pipeline",
            "catalog",
            "datasets",
            "resolution",
            "flagged",
            "unresolvedReason",
            "rowCount",
            "outcome",
            "durationMs",
            "keyOwner",
            "keyTeam",
            "sqlSha256",
            "sqlLength"
        )
        val allowedDataset = Set("datasetId", "kind", "pipelines", "resolution", "table")
        for (rec <- captured) {
            val doc = rec.toDocument
            val extra = doc.keySet().asScala.toSet -- allowedTop
            assert(extra.isEmpty, "keys outside the record shape: " + extra)
            doc.getList("datasets", classOf[Document]).asScala.foreach { d =>
                val dx = d.keySet().asScala.toSet -- allowedDataset
                assert(dx.isEmpty, "dataset keys outside the shape: " + dx)
            }
            val text = doc.toJson
            for (row <- rows; (k, v) <- row) {
                assert(!text.contains("\"" + k + "\""), "row key " + k + " in " + text)
                assert(!text.contains(v), "row value " + v + " in " + text)
            }
            // The table name itself may be recorded (a not-datris entry's
            // `table`, plans/stories/access-ledger-sql-tables.md Decision 8);
            // the statement's text never is.
            assert(!text.contains("SELECT"), "no SQL text: " + text)
            // and the JSON form too
            val json = JsonParser.parseString(rec.toJson.toString).getAsJsonObject
            assert((jsonKeys(json) -- allowedTop).isEmpty, jsonKeys(json))
        }
    }

    // ------------------------------------------------------------ bullet 6

    test("retentionDays 0 builds no TTL index; 30 builds one; changing it recreates it") {
        val plain = new FakeIndexCollection(Table)
        AccessLedger.ensureIndexes(plain.collection, 0)
        assert(plain.has("tsDate_1"), plain.indexes.keys)
        assert(plain.ttlSeconds("tsDate_1").isEmpty, "0 = never expire: a plain tsDate index")
        assert(plain.indexes.values.forall(_._2.isEmpty), "no index of any name expires: " + plain.indexes)

        val ttl = new FakeIndexCollection(Table)
        AccessLedger.ensureIndexes(ttl.collection, 30)
        assert(ttl.ttlSeconds("tsDate_1").contains(30L * 86400L))

        // An existing collection whose retention changes (restart with a new value).
        val changing = new FakeIndexCollection(Table)
        AccessLedger.ensureIndexes(changing.collection, 0)
        AccessLedger.ensureIndexes(changing.collection, 30)
        assert(changing.ttlSeconds("tsDate_1").contains(30L * 86400L), "0 -> 30 adds the TTL")
        AccessLedger.ensureIndexes(changing.collection, 7)
        assert(changing.ttlSeconds("tsDate_1").contains(7L * 86400L), "30 -> 7 recreates it")
        AccessLedger.ensureIndexes(changing.collection, 0)
        assert(changing.has("tsDate_1") && changing.ttlSeconds("tsDate_1").isEmpty, "7 -> 0 removes the expiry")

        // start() uses the configured value.
        val started = activate(env(retentionDays = 45))
        assert(started.ttlSeconds("tsDate_1").contains(45L * 86400L))
    }

    // ------------------------------------------------------------ bullet 7

    test("a failing persist never reaches the caller in default mode") {
        activate(env())
        assert(!AccessLedger.strict)
        AccessLedger.sinkOverride = null
        val attempts = new AtomicInteger(0)
        val persisted = mutable.ArrayBuffer[Long]()
        @volatile var failing = true
        AccessLedger.persistOverride = (r: AccessRecord) => {
            attempts.incrementAndGet()
            if (failing) throw new RuntimeException("config store unavailable")
            persisted.synchronized { persisted += r.rowCount.getOrElse(-1L); () }
        }
        assert(AccessLedger.record(objectStoreRequest(), ordersRead(rows = 1), "success"), "accepted; the failure happens later, off the request")
        eventually(assert(attempts.get >= 1 && AccessLedger.queueDepth == 0))
        Thread.sleep(100)
        assert(attempts.get == 1, "default mode does not retry")

        // The writer survived the failure.
        failing = false
        assert(AccessLedger.record(objectStoreRequest(), ordersRead(rows = 2), "success"))
        eventually(assert(persisted.synchronized(persisted.toList) == List(2L)))

        // A sink (or anything before the queue) that throws: false, never a throw.
        AccessLedger.sinkOverride = (_: AccessRecord) => throw new RuntimeException("sink broke")
        assert(!AccessLedger.record(objectStoreRequest(), ordersRead(), "success"))
        AccessLedger.sinkOverride = null

        // Inputs a handler could pass on a failure arm: no throw either.
        AccessLedger.record(null, ordersRead(), "failure")
        AccessLedger.record(objectStoreRequest(), null, "failure")
        AccessLedger.record(request(null, null), ordersRead(), null)
    }
}
