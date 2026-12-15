package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.LineageService
import org.scalatest.BeforeAndAfterEach
import org.scalatest.concurrent.Eventually
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.time.{Millis, Seconds, Span}

import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

/** plans/stories/access-ledger-sql-tables.md, review round 1: the
  * route-level answers for SQL Server bracketed names (finding 1) and
  * unqualified names in a non-dbo schema (finding 4, lead ruling:
  * `schema-unknown`), and a statement over the parse cap recorded without a
  * hand-off (finding 5). */
class AccessLedgerSqlReviewSpec extends AnyFunSuite with BeforeAndAfterEach with Eventually with GlobalStateFixture {
    import LedgerFixtures._

    implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(30, Seconds), interval = Span(20, Millis))

    private def sqlServer(name: String, schema: String, table: String): PipelineConfig =
        PipelineConfig(
            name = name,
            catalog = "Sales",
            destination = Destination(database = Database(dbName = "erp", schema = schema, table = table, useSqlServer = true, credentialsSecret = "ms"))
        )

    private val ordersSales = sqlServer("orders_sales", "sales", "orders")
    private val salaries = sqlServer("salaries", "hr", "salaries")
    private val configs = Seq(ordersSales, salaries)

    private def idOf(p: PipelineConfig): String = LineageService.datasets(p).find(_.kind == "sqlserver").get.id

    test("SQL Server: a bracketed name holding a quote is unresolved, never a clean read of the other table") {
        for (
            sql <- Seq(
                "SELECT id [ '], name FROM hr.salaries AS [ ' ]",
                "SELECT id [ '] FROM hr.salaries UNION ALL SELECT id [ ' ] FROM sales.orders"
            )
        ) {
            val r = AccessLedgerRoutes.warehouse("sqlserver", "orders_sales", Some(sql), configs)
            assert(r.resolution == "unresolved" && r.flagged, sql + ": " + r)
            assert(r.unresolvedReason.contains("unrecognised-source"), r)
            assert(r.datasets.isEmpty, r.datasets)
            assert(r.pipeline.contains("orders_sales"))
        }
        // Without brackets the same statement resolves both tables.
        val plain = AccessLedgerRoutes.warehouse("sqlserver", "orders_sales", Some("SELECT id FROM hr.salaries UNION ALL SELECT id FROM sales.orders"), configs)
        assert(plain.datasets.flatMap(_.datasetId).toSet == Set(idOf(ordersSales), idOf(salaries)), plain)
    }

    test("SQL Server: a one-part name in a pipeline whose schema is not dbo is schema-unknown") {
        val r = AccessLedgerRoutes.warehouse("sqlserver", "orders_sales", Some("SELECT * FROM orders"), configs)
        assert(r.resolution == "unresolved" && r.flagged, r)
        assert(r.unresolvedReason.contains("schema-unknown"), r)
        assert(r.datasets.isEmpty)
        // Qualified, it resolves.
        val q = AccessLedgerRoutes.warehouse("sqlserver", "orders_sales", Some("SELECT * FROM sales.orders"), configs)
        assert(q.resolution == "exact" && q.datasets.flatMap(_.datasetId) == Seq(idOf(ordersSales)), q)
        // A dbo pipeline: a one-part name is taken to be in dbo.
        val dbo = sqlServer("orders_dbo", "dbo", "orders")
        val d = AccessLedgerRoutes.warehouse("sqlserver", "orders_dbo", Some("SELECT * FROM orders"), Seq(dbo))
        assert(d.resolution == "exact" && d.datasets.flatMap(_.datasetId) == Seq(idOf(dbo)), d)
        // Snowflake and Databricks set the session schema, so a one-part name there still resolves.
        val sf = warehousePipeline("trades", "snowflake")
        assert(AccessLedgerRoutes.warehouse("snowflake", "trades", Some("SELECT * FROM trades"), Seq(sf)).resolution == "exact")
    }

    test("over the parse cap: recorded too-long at once with its fingerprint, the resolver never called") {
        activate(env())
        val sunk = new LinkedBlockingQueue[AccessRecord]()
        AccessLedger.sinkOverride = (rec: AccessRecord) => { sunk.add(rec); () }
        val calls = new AtomicInteger(0)
        val sql = "SELECT * FROM t WHERE a = '" + ("x" * SqlTables.MaxLength) + "'"
        val rows = java.util.Arrays.asList("a", "b")
        val out = AccessLedgerCall.readSql(
            request("POST", "/api/v1/query/postgres", key = key("agent-one")),
            sql,
            (_: String) => {
                calls.incrementAndGet(); null
            }
        )(AccessLedgerCall.rows[java.util.List[String]](_.size()))(rows)
        assert(out eq rows)
        val rec = sunk.poll(5, TimeUnit.SECONDS)
        assert(rec != null)
        assert(rec.unresolvedReason.contains("too-long") && rec.flagged, rec)
        assert(rec.rowCount.contains(2L))
        assert(rec.sqlLength.contains(sql.length) && rec.sqlSha256.exists(_.length == 64))
        assert(calls.get == 0, "no hand-off for a statement over the cap")
        assert(AccessLedger.pendingSqlResolutions == 0)
    }
}
