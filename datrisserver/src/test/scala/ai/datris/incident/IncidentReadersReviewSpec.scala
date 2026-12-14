package ai.datris.incident

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditLogIO
import ai.datris.ledger.{AccessLedger, AccessRecord, LedgerFixtures, LedgerReadFake}
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.MongoDBUtil
import com.mongodb.client.MongoCollection
import org.bson.Document
import org.scalatest.funsuite.AnyFunSuite

import java.time.Instant

/** plans/stories/access-ledger-api-mcp-ui.md, review round 1:
  *  - finding 5 (lead): ledger on and AUDIT_LOG_READS on while the ledger's
  *    oldest record is younger than the 7-day window (just after an
  *    upgrade): the union of both, source "access-ledger+audit-log";
  *  - finding 6 (lead): a ledger read that fails falls back to the audit log
  *    when reads are audited, and otherwise says the ledger could not be
  *    read rather than "reads not audited". */
class IncidentReadersReviewSpec extends AnyFunSuite with GlobalStateFixture {
    import LedgerReadFake._

    private val DownPipelines = List("orders_daily")
    private val DownDatasets = List(("objectstore", "datris.orders"))
    private val OrdersId = "dataset:objectstore:datris.orders"

    private def withStores[A](logReads: Boolean, ledger: MongoCollection[Document], auditLog: LedgerReadFake)(body: => A): A =
        GlobalStateFixture.around {
            GlobalStateFixture.installEnv(LedgerFixtures.env(on = true, auditOn = true).copy(auditLogLogReads = logReads))
            AccessLedger.collectionOverride = (_: String) => ledger
            AccessLedger.active = true
            AccessLedger.sinkOverride = (_: AccessRecord) => ()
            AuditLogIO.dbOverride = new MongoDBUtil(auditLog.database)
            try body
            finally AuditLogIO.dbOverride = null
        }

    private def auditWithQuery(label: String): LedgerReadFake = {
        val f = new LedgerReadFake("test-audit-log")
        val now = Instant.now().minusSeconds(3600)
        val d = Document.parse(
            "{\"ts\":\"" + now + "\",\"actor\":{\"type\":\"api-key\",\"label\":\"" + label + "\"},\"category\":\"query\",\"action\":\"objectstore\"," +
                "\"resource\":{\"type\":\"pipeline\",\"name\":\"orders\"},\"outcome\":\"success\"}"
        )
        d.put("tsDate", java.util.Date.from(now))
        f.addDoc(d, Some(now))
        f
    }

    private def ledgerSince(hoursAgo: Long): LedgerReadFake = {
        val f = new LedgerReadFake
        f.add(record(Instant.now().minusSeconds(hoursAgo * 3600), keyActor("ledger-agent"), Seq(exact(OrdersId, "orders_daily"))))
        f
    }

    private def failingLedger: MongoCollection[Document] =
        java.lang.reflect.Proxy
            .newProxyInstance(
                getClass.getClassLoader,
                Array(classOf[MongoCollection[_]]),
                (_: Any, m: java.lang.reflect.Method, _: Array[AnyRef]) =>
                    if (m.getName == "toString") "failing" else throw new com.mongodb.MongoExecutionTimeoutException(50, "operation exceeded time limit")
            )
            .asInstanceOf[MongoCollection[Document]]

    test("a ledger younger than the window, with reads audited: both sources, named as both") {
        val ledger = ledgerSince(hoursAgo = 2) // turned on two hours ago
        val (agents, source) = withStores(logReads = true, ledger.collection, auditWithQuery("audit-agent")) {
            IncidentEvidenceBuilder.readersOf(DownPipelines, DownDatasets)
        }
        // Sorted, so the card's order does not depend on which source named whom (review round 2, finding 5).
        assert(agents.contains(List("audit-agent", "ledger-agent")), agents)
        assert(source.contains("access-ledger+audit-log"), source)
    }

    test("an empty ledger with reads audited is young too: the audit log's readers are not lost") {
        val (agents, source) = withStores(logReads = true, new LedgerReadFake().collection, auditWithQuery("audit-agent")) {
            IncidentEvidenceBuilder.readersOf(DownPipelines, DownDatasets)
        }
        assert(agents.contains(List("audit-agent")), agents)
        assert(source.contains("access-ledger+audit-log"), source)
    }

    test("a ledger older than the window: the ledger alone, the audit log not read") {
        val ledger = ledgerSince(hoursAgo = 24 * 8)
        ledger.add(record(Instant.now().minusSeconds(3600), keyActor("ledger-agent"), Seq(exact(OrdersId))))
        val audit = auditWithQuery("audit-agent")
        val (agents, source) = withStores(logReads = true, ledger.collection, audit)(IncidentEvidenceBuilder.readersOf(DownPipelines, DownDatasets))
        assert(agents.contains(List("ledger-agent")) && source.contains("access-ledger"), (agents, source))
        assert(audit.finds == 0, audit.calls)
    }

    test("a ledger younger than the window with reads not audited: the ledger alone") {
        val (agents, source) = withStores(logReads = false, ledgerSince(2).collection, auditWithQuery("audit-agent")) {
            IncidentEvidenceBuilder.readersOf(DownPipelines, DownDatasets)
        }
        assert(agents.contains(List("ledger-agent")) && source.contains("access-ledger"), (agents, source))
    }

    test("a ledger read that fails falls back to the audit log when reads are audited") {
        val (agents, source) = withStores(logReads = true, failingLedger, auditWithQuery("audit-agent")) {
            IncidentEvidenceBuilder.readersOf(DownPipelines, DownDatasets)
        }
        assert(agents.contains(List("audit-agent")) && source.contains("audit-log"), (agents, source))
    }

    test("a ledger read that fails with reads not audited: unknown, and the line says the ledger could not be read") {
        val (agents, source) = withStores(logReads = false, failingLedger, auditWithQuery("audit-agent")) {
            IncidentEvidenceBuilder.readersOf(DownPipelines, DownDatasets)
        }
        assert(agents.isEmpty && source.isEmpty, (agents, source))
        val b = BlastRadius(
            List("orders_daily"),
            DownDatasets,
            Nil,
            lastDownstreamRunAt = None,
            agentsThatQueriedLast7d = None,
            readersUnknown = Some(IncidentEvidence.UnknownLedgerUnreadable)
        )
        val inc = Incident(
            id = "inc_t",
            kind = "pipeline_failure",
            resourceType = "pipeline",
            resourceName = "orders",
            openedAt = Instant.now(),
            state = "open",
            trigger = new com.google.gson.JsonObject()
        )
        val line = IncidentEvidenceBuilder.blastRadiusLine(inc, b)
        assert(line.contains("downstream readers unknown (the access ledger could not be read)"), line)
        assert(!line.contains("not audited"), line)
        // stored and read back
        val json = IncidentEvidence.Codec.blast(b)
        assert(json.get("readersUnknown").getAsString == "access-ledger-unreadable", json)
        assert(IncidentEvidence.Codec.readBlast(json).readersUnknown.contains("access-ledger-unreadable"))
    }

    test("the both-sources wording") {
        val b = BlastRadius(
            List("orders_daily"),
            DownDatasets,
            Nil,
            lastDownstreamRunAt = None,
            agentsThatQueriedLast7d = Some(List("a", "b")),
            readersSource = Some(IncidentEvidence.SourceBoth)
        )
        val inc = Incident(
            id = "inc_t",
            kind = "pipeline_failure",
            resourceType = "pipeline",
            resourceName = "orders",
            openedAt = Instant.now(),
            state = "open",
            trigger = new com.google.gson.JsonObject()
        )
        assert(IncidentEvidenceBuilder.blastRadiusLine(inc, b).contains("(from the access ledger and the audit log)"))
    }
}
