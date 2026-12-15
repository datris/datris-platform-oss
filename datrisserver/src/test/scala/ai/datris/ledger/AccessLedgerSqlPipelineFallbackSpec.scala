package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.{CountDownLatch, LinkedBlockingQueue, TimeUnit}
import scala.collection.mutable

/** plans/stories/access-ledger-sql-tables.md, review round 2, finding 1
  * (lead: every unresolved record on a pipeline-bound route carries the
  * named pipeline, whatever the reason). `AccessLedgerCall.readSql` takes a
  * defaulted `fallback` (the request-thread answer: the pipeline); the
  * records it builds itself, and every answer of the resolver without a
  * pipeline, take the pipeline from it. One case per reason. */
class AccessLedgerSqlPipelineFallbackSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {
    import LedgerFixtures._

    private var sunk: LinkedBlockingQueue[AccessRecord] = _

    override def beforeEach(): Unit = {
        activate(env())
        sunk = new LinkedBlockingQueue[AccessRecord]()
        AccessLedger.sinkOverride = (rec: AccessRecord) => { sunk.add(rec); () }
    }

    private val Route = "/api/v1/query/snowflake"
    private val rows = java.util.Arrays.asList("a", "b")
    private val countRows = AccessLedgerCall.rows[java.util.List[String]](_.size())

    private def read(sql: String, resolve: String => ResolvedAccess, fallback: ResolvedAccess = AccessLedgerCall.pipelineFallback("orders")): Unit = {
        val out = AccessLedgerCall.readSql(request("POST", Route, key = key("agent-pad")), sql, resolve, fallback)(countRows)(rows)
        assert(out eq rows)
    }

    private def next(): AccessRecord = {
        val r = sunk.poll(20, TimeUnit.SECONDS)
        assert(r != null, "no record")
        r
    }

    private def assertPipelineKept(r: AccessRecord, reason: String): Unit = {
        assert(r.unresolvedReason.exists(_.startsWith(reason)), r)
        assert(r.flagged && r.resolution == "unresolved", r)
        assert(r.pipeline.contains("orders"), s"$reason: the named pipeline is lost: $r")
    }

    test("over-long SQL on a warehouse route keeps pipeline (whitespace padding does not hide the read)") {
        val sql = "SELECT * FROM orders" + (" " * (SqlTables.MaxLength + 1))
        read(sql, (_: String) => fail("no hand-off for a statement over the cap"))
        val r = next()
        assertPipelineKept(r, SqlTables.TooLong)
        assert(r.rowCount.contains(2L) && r.sqlLength.contains(sql.length))
    }

    test("parse-timeout keeps pipeline") {
        AccessLedger.sqlResolveTimeoutMsOverride = 50L
        val release = new CountDownLatch(1)
        try {
            read("SELECT * FROM orders", (_: String) => { release.await(30, TimeUnit.SECONDS); AccessLedgerRoutes.unresolved() })
            assertPipelineKept(next(), AccessLedgerRoutes.ParseTimeout)
        } finally release.countDown()
    }

    test("resolve-failed keeps pipeline (a resolver that throws, and one that answers null)") {
        read("SELECT * FROM orders", (_: String) => throw new IllegalStateException("boom"))
        assertPipelineKept(next(), AccessLedgerRoutes.ResolveFailed)
        read("SELECT * FROM orders", (_: String) => null)
        assertPipelineKept(next(), AccessLedgerRoutes.ResolveFailed)
    }

    test("parse-busy keeps pipeline") {
        AccessLedger.sqlResolveTimeoutMsOverride = 60000L
        val release = new CountDownLatch(1)
        val stuck = (_: String) => { release.await(60, TimeUnit.SECONDS); AccessLedgerRoutes.unresolved() }
        try {
            // two parse threads and 256 queue slots, then one more
            (1 to 2 + 256).foreach(_ => read("SELECT * FROM orders", stuck))
            read("SELECT * FROM orders", stuck)
            assertPipelineKept(next(), AccessLedgerRoutes.ParseBusy)
        } finally release.countDown()
        val rest = mutable.Buffer[AccessRecord]()
        while (rest.size < 258) rest += next()
        assert(rest.forall(_.pipeline.contains("orders")), rest.filterNot(_.pipeline.contains("orders")).take(3))
    }

    test("expired at shutdown keeps pipeline") {
        AccessLedger.sqlResolveTimeoutMsOverride = 60000L
        val release = new CountDownLatch(1)
        try {
            read("SELECT * FROM orders", (_: String) => { release.await(60, TimeUnit.SECONDS); AccessLedgerRoutes.unresolved() })
            AccessLedger.expirePendingSql()
            assertPipelineKept(next(), AccessLedgerRoutes.ParseTimeout)
        } finally release.countDown()
    }

    test("the resolver's own answer without a pipeline takes it; one with a pipeline keeps its own") {
        read("SELECT 1", (_: String) => ResolvedAccess(AccessLedgerRoutes.Rows, Nil, unresolvedReason = Some(SqlTables.ParseFailed)))
        assertPipelineKept(next(), SqlTables.ParseFailed)
        read("SELECT 1", (_: String) => ResolvedAccess(AccessLedgerRoutes.Rows, Nil, pipeline = Some("other"), catalog = Some("Sales")))
        val r = next()
        assert(r.pipeline.contains("other") && r.catalog.contains("Sales"), r)
    }

    test("without a fallback (postgres, natural) nothing is invented") {
        read("SELECT * FROM orders", (_: String) => throw new IllegalStateException("boom"), fallback = null)
        val r = next()
        assert(r.unresolvedReason.exists(_.startsWith(AccessLedgerRoutes.ResolveFailed)) && r.pipeline.isEmpty, r)
    }

    // Review round 3, finding 4 (lead: the catalog only from a list already held, no store read).
    test("the fallback carries the catalog when the config list is held in memory; none read, none invented") {
        AccessLedgerCall.configListOverride = (_: String) => Seq(warehousePipeline("orders", "snowflake", catalog = "Sales"))
        try {
            val f = AccessLedgerCall.pipelineFallback("orders")
            assert(f.pipeline.contains("orders") && f.catalog.contains("Sales"), f)
            assert(AccessLedgerCall.pipelineFallback("other").catalog.isEmpty, "a pipeline the list does not name gets no catalog")
            read(SqlTablesTooLong, (_: String) => fail("no hand-off"), f)
            val r = next()
            assert(r.pipeline.contains("orders") && r.catalog.contains("Sales"), r)
        } finally AccessLedgerCall.configListOverride = null
        AccessLedgerCall.configListOverride = (_: String) => throw new IllegalStateException("config store down")
        try assert(AccessLedgerCall.pipelineFallback("orders").catalog.isEmpty)
        finally AccessLedgerCall.configListOverride = null
        // The cache is only peeked: nothing held means no catalog and no read.
        var reads = 0
        val cache = new PipelineListCache(_ => { reads += 1; Seq(warehousePipeline("orders", "snowflake")) })
        assert(cache.peek("t").isEmpty && reads == 0)
        assert(cache.get("t", _ => true).isRight && reads == 1)
        assert(cache.peek("t").exists(_.exists(_.name == "orders")) && reads == 1)
        assert(AccessLedgerCall.pipelineLists.size == 0)
        assert(AccessLedgerCall.pipelineFallback("orders").catalog.isEmpty, "no list held: catalog left empty")
    }

    private def SqlTablesTooLong: String = "SELECT * FROM orders" + (" " * (SqlTables.MaxLength + 1))
}
