package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.SharedDatasets
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._
import scala.util.{Failure, Success}

/** Docker end-to-end findings on the access ledger (lead rulings):
  *   - A1: an unqualified name the store may find in an implicit schema
  *     (`pg_*` on PostgreSQL, `sys*` on SQL Server) is `schema-unknown`;
  *   - A2: no secret-store read per record (the pgvector database is cached,
  *     single-flight, a failed read not cached), so a burst resolves;
  *   - A3: caller SQL naming a table no pipeline writes re-reads a list a few
  *     seconds old once, at most one read per refresh interval in total. */
class AccessLedgerE2eFindingsSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {
    import LedgerFixtures._

    private val Env = SharedDatasets.Env("", Some("datris"))

    private def pgTable(name: String, table: String, schema: String = "public"): PipelineConfig =
        PipelineConfig(
            name = name,
            catalog = "Sales",
            destination = Destination(database = Database(dbName = "datris", schema = schema, table = table, usePostgres = true))
        )

    private def sqlServerTable(name: String, table: String, schema: String = "dbo"): PipelineConfig =
        PipelineConfig(
            name = name,
            catalog = "Sales",
            destination = Destination(database = Database(dbName = "sales", schema = schema, table = table, useSqlServer = true, credentialsSecret = "ms"))
        )

    private def onlyEntry(r: ResolvedAccess): AccessDataset = {
        assert(r.unresolvedReason.isEmpty && r.datasets.size == 1, r)
        r.datasets.head
    }

    // ------------------------------------------------------------------ A1

    test("A1 postgres: an unqualified pg_ name is schema-unknown (any case); qualified names resolve as before") {
        val configs = Seq(pgTable("led_pgcls", "pg_settings"))
        for (sql <- Seq("SELECT count(*) FROM pg_settings", "SELECT * FROM PG_Settings", "SELECT * FROM orders JOIN pg_class ON true")) {
            for (r <- Seq(AccessLedgerRoutes.postgres(sql, "datris", configs, Env), AccessLedgerRoutes.natural("t", "public", sql, "datris", configs, Env))) {
                assert(r.unresolvedReason.contains(DatasetResolver.SchemaUnknown) && r.datasets.isEmpty, sql + ": " + r)
                assert(r.flagged, r)
            }
        }
        val qualified = onlyEntry(AccessLedgerRoutes.postgres("SELECT * FROM public.pg_settings", "datris", configs, Env))
        assert(qualified.resolution == ResolvedAccess.Exact && qualified.pipelines == Seq("led_pgcls"), qualified)
        val system = onlyEntry(AccessLedgerRoutes.postgres("SELECT * FROM pg_catalog.pg_settings", "datris", configs, Env))
        assert(system.resolution == ResolvedAccess.NotDatris, system)
        // A CTE named pg_x is not a table read.
        assert(AccessLedgerRoutes.postgres("WITH pg_x AS (SELECT 1) SELECT * FROM pg_x", "datris", configs, Env).unresolvedReason.isEmpty)
    }

    test("A1 postgres: a pgvector table named pg_ is matched through the same rule") {
        val configs = Seq(pgvectorPipeline("kb", "pg_docs", "public"))
        assert(AccessLedgerRoutes.postgres("SELECT * FROM pg_docs", "datris", configs, Env).unresolvedReason.contains(DatasetResolver.SchemaUnknown))
        val e = onlyEntry(AccessLedgerRoutes.postgres("SELECT * FROM public.pg_docs", "datris", configs, Env))
        assert(e.resolution == ResolvedAccess.Exact && e.kind == "pgvector", e)
    }

    test("A1 postgres: information_schema is not on the search path, so an unqualified tables is public.tables") {
        val configs = Seq(pgTable("tbls", "tables"))
        val short = onlyEntry(AccessLedgerRoutes.postgres("SELECT * FROM tables", "datris", configs, Env))
        assert(short.resolution == ResolvedAccess.Exact && short.pipelines == Seq("tbls"), short)
        val info = onlyEntry(AccessLedgerRoutes.postgres("SELECT * FROM information_schema.tables", "datris", configs, Env))
        assert(info.resolution == ResolvedAccess.NotDatris, info)
    }

    test("A1 sqlserver: an unqualified sys name is schema-unknown in any schema; qualified and ordinary names are unchanged") {
        val configs = Seq(sqlServerTable("sysreport", "sysreport"), sqlServerTable("orders", "orders"))
        for (sql <- Seq("SELECT * FROM sysobjects", "SELECT * FROM SysColumns", "SELECT * FROM sysreport")) {
            val r = AccessLedgerRoutes.warehouse("sqlserver", "orders", Some(sql), configs)
            assert(r.unresolvedReason.contains(DatasetResolver.SchemaUnknown), sql + ": " + r)
        }
        val qualified = onlyEntry(AccessLedgerRoutes.warehouse("sqlserver", "orders", Some("SELECT * FROM dbo.sysreport"), configs))
        assert(qualified.resolution == ResolvedAccess.Exact, qualified)
        val sys = onlyEntry(AccessLedgerRoutes.warehouse("sqlserver", "orders", Some("SELECT * FROM sys.objects"), configs))
        assert(sys.resolution == ResolvedAccess.NotDatris, sys)
        val plain = onlyEntry(AccessLedgerRoutes.warehouse("sqlserver", "orders", Some("SELECT * FROM orders"), configs))
        assert(plain.resolution == ResolvedAccess.Exact, plain)
    }

    test("A1 snowflake and databricks: their system schemas need qualification, so a short name keeps the pipeline's schema") {
        val sf = Seq(warehousePipeline("tables", "snowflake"))
        val sfShort = onlyEntry(AccessLedgerRoutes.warehouse("snowflake", "tables", Some("SELECT * FROM tables"), sf))
        assert(sfShort.resolution == ResolvedAccess.Exact, sfShort)
        val sfInfo = onlyEntry(AccessLedgerRoutes.warehouse("snowflake", "tables", Some("SELECT * FROM information_schema.tables"), sf))
        assert(sfInfo.resolution == ResolvedAccess.NotDatris, sfInfo)
        val dbx = Seq(warehousePipeline("tables", "databricks"))
        val dbxShort = onlyEntry(AccessLedgerRoutes.warehouse("databricks", "tables", Some("SELECT * FROM tables"), dbx))
        assert(dbxShort.resolution == ResolvedAccess.Exact, dbxShort)
        for (sql <- Seq("SELECT * FROM information_schema.tables", "SELECT * FROM system.access.audit")) {
            val e = onlyEntry(AccessLedgerRoutes.warehouse("databricks", "tables", Some(sql), dbx))
            assert(e.resolution == ResolvedAccess.NotDatris, sql + ": " + e)
        }
        // sys and pg_ prefixes mean nothing special there.
        assert(AccessLedgerRoutes.warehouse("snowflake", "tables", Some("SELECT * FROM sysobjects"), sf).unresolvedReason.isEmpty)
        assert(AccessLedgerRoutes.warehouse("databricks", "tables", Some("SELECT * FROM pg_settings"), dbx).unresolvedReason.isEmpty)
    }

    // ------------------------------------------------------------------ A2

    private val PgvectorUrl = java.util.Collections.singletonMap("jdbcUrl", "jdbc:postgresql://pgvector:5432/vectors")

    test("A2 the pgvector database is read once per TTL, single-flight; a failed read is not cached") {
        var t = 0L
        val reads = new AtomicInteger(0)
        var fail = false
        val cache = new SecretDatabaseCache(
            _ => { reads.incrementAndGet(); if (fail) Failure(new IllegalStateException("vault down")) else Success(Some(PgvectorUrl)) },
            ttlMs = 60000L,
            now = () => t
        )
        fail = true
        assert(cache.get("test|oss/pgvector", "oss/pgvector").isEmpty && cache.get("test|oss/pgvector", "oss/pgvector").isEmpty)
        assert(reads.get == 2, "a failed read is not cached")
        fail = false
        assert(cache.get("test|oss/pgvector", "oss/pgvector").contains("vectors"))
        t = 59999L
        assert(cache.get("test|oss/pgvector", "oss/pgvector").contains("vectors") && reads.get == 3)
        // Another environment is its own key.
        assert(cache.get("qa|oss/pgvector", "oss/pgvector").contains("vectors") && reads.get == 4)
        t = 60000L + 3L
        assert(cache.get("test|oss/pgvector", "oss/pgvector").contains("vectors") && reads.get == 5, "re-read after the TTL")
        // An absent secret is an answer: cached.
        val absent = new SecretDatabaseCache(_ => { reads.incrementAndGet(); Success(None) }, now = () => t)
        assert(absent.get("k", "s").isEmpty && absent.get("k", "s").isEmpty && reads.get == 6)
    }

    test("A2 2,000 caller-SQL reads from 16 threads with a pgvector pipeline all resolve, the secret read once") {
        activate(env().copy(pgvectorSecretName = "oss/pgvector"))
        val sunk = new ConcurrentLinkedQueue[AccessRecord]()
        AccessLedger.sinkOverride = (r: AccessRecord) => { sunk.add(r); () }
        AccessLedgerCall.configListOverride = (_: String) => Seq(postgresPipeline("orders"), pgvectorPipeline("kb", "kb_docs", "public"))
        val secretReads = new AtomicInteger(0)
        AccessLedgerCall.pgvectorSecretReadOverride = (_: String) => {
            secretReads.incrementAndGet()
            Thread.sleep(20) // a slow secret store
            Success(Some(PgvectorUrl))
        }
        val N = 2000
        // Catalyst's first parse loads the parser (a second or more on a cold JVM); a server
        // has done it long before a burst, so do it here too.
        assert(SqlTables.tablesRead("SELECT * FROM t", "postgres").isRight)
        val pool = Executors.newFixedThreadPool(16)
        val done = new CountDownLatch(N)
        val rows = java.util.Arrays.asList("a")
        try {
            (0 until N).foreach { i =>
                pool.execute { () =>
                    try {
                        val sql = if (i % 2 == 0) "SELECT * FROM orders WHERE id = " + i else "SELECT * FROM vectors.public.kb_docs LIMIT " + (i + 1)
                        AccessLedgerCall.readSql(
                            request("POST", "/api/v1/query/postgres", key = key("agent-burst")),
                            sql,
                            s => AccessLedgerCall.forCallerSql(cs => AccessLedgerRoutes.postgres(s, "datris", cs, AccessLedgerCall.postgresDatasetEnv(cs)))
                        )(AccessLedgerCall.rows[java.util.List[String]](_.size())) {
                            // The store's read: 16 callers at 5 ms is about 3,200 reads/s, over six
                            // times the rate the Docker E2E measured (485/s).
                            Thread.sleep(5)
                            rows
                        }
                    } finally done.countDown()
                }
            }
            assert(done.await(120, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while ((AccessLedger.pendingSqlResolutions > 0 || sunk.size < N) && System.nanoTime() < deadline) Thread.sleep(20)
            assert(AccessLedger.pendingSqlResolutions == 0, "resolutions still pending")
        } finally pool.shutdownNow()
        val recs = sunk.asScala.toList
        assert(recs.size == N, recs.size)
        val reasons = recs.flatMap(_.unresolvedReason).groupBy(identity).map { case (k, v) => k -> v.size }
        assert(reasons.isEmpty, "unresolved records: " + reasons)
        assert(recs.forall(r => r.resolution == ResolvedAccess.Exact && r.datasets.size == 1), recs.filter(_.resolution != ResolvedAccess.Exact).take(3))
        assert(recs.count(_.datasets.head.kind == "pgvector") == N / 2)
        assert(secretReads.get == 1, "the pgvector secret was read " + secretReads.get + " times")
    }

    // ------------------------------------------------------------------ A3

    test("A3 a just-saved pipeline is seen within the refresh interval; unmatched tables read the list at most once per interval") {
        var t = 0L
        var listed = Seq(pgTable("orders", "orders"))
        val listReads = new AtomicInteger(0)
        val cache = new PipelineListCache(_ => { listReads.incrementAndGet(); listed }, ttlMs = 60000L, refreshAfterMs = 5000L, now = () => t)
        def resolve(sql: String): ResolvedAccess =
            AccessLedgerCall.resolveUntilMatched(
                cache.get("datris_pipeline", _),
                cs => AccessLedgerRoutes.postgres(sql, "datris", cs, Env),
                _ => true,
                AccessLedgerRoutes.configListUnreadable(AccessLedgerRoutes.Rows, None)
            )
        assert(onlyEntry(resolve("SELECT * FROM orders")).resolution == ResolvedAccess.Exact && listReads.get == 1)
        // A pipeline saved now: within the first 5 s the held list is used.
        listed = listed :+ pgTable("led_new", "fresh_table")
        t = 1000L
        assert(onlyEntry(resolve("SELECT * FROM fresh_table")).resolution == ResolvedAccess.NotDatris && listReads.get == 1)
        // Past 5 s: one re-read, and the record is exact on the fresh list.
        t = 5001L
        val seen = onlyEntry(resolve("SELECT * FROM fresh_table"))
        assert(seen.resolution == ResolvedAccess.Exact && seen.pipelines == Seq("led_new") && listReads.get == 2, seen)
        // Tables that are not Datris's: 1,000 records over the next 5 s cost no read, then one.
        (0 until 1000).foreach { i =>
            t = 5002L + i * 4L
            assert(onlyEntry(resolve("SELECT * FROM elsewhere_" + (i % 7))).resolution == ResolvedAccess.NotDatris)
        }
        assert(listReads.get == 2, listReads.get)
        t = 10002L
        resolve("SELECT * FROM elsewhere")
        resolve("SELECT * FROM elsewhere")
        assert(listReads.get == 3, "at most one list read per interval: " + listReads.get)
        // A matched read never re-reads.
        t = 15003L + 1
        resolve("SELECT * FROM orders")
        assert(listReads.get == 3)
    }

    test("A3 the routes use the refreshing resolution for caller SQL (postgres, natural, warehouses), off the request thread") {
        val src = read(mainScala.resolve("api/QueryAPIController.scala"))
        assert(!src.contains("AccessLedgerCall.forConfigs(cs => AccessLedgerRoutes.postgres("), "postgres caller SQL still uses forConfigs")
        assert(src.contains("AccessLedgerCall.forCallerSql(cs => AccessLedgerRoutes.postgres("))
        assert(src.contains("AccessLedgerCall.forCallerSql(cs =>\n                        AccessLedgerRoutes.natural("))
        for (e <- Seq("snowflake", "sqlserver", "databricks"))
            assert(src.contains("AccessLedgerCall.forPipelineSql(pipelineName)(AccessLedgerRoutes.warehouse(\"" + e + "\", pipelineName, Some(s), _))"), e)
    }
}
