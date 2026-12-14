package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.SharedDatasets
import org.scalatest.BeforeAndAfterEach
import org.scalatest.concurrent.Eventually
import org.scalatest.time.{Millis, Seconds, Span}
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
class AccessLedgerE2eFindingsSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture with Eventually {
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

    import LedgerValueCache.{Known, Unknown}

    test("A2 a value is read once per TTL; another key is its own; an absent secret is an answer") {
        var t = 0L
        val reads = new AtomicInteger(0)
        val cache = new LedgerValueCache[Option[String]](ttlMs = 60000L, retryAfterMs = 5000L, now = () => t)
        def get(key: String) = cache.get(key) { reads.incrementAndGet(); Success(Some("vectors")) }
        assert(get("test|oss/pgvector") == Known(Some("vectors")) && reads.get == 1)
        t = 59999L
        assert(get("test|oss/pgvector") == Known(Some("vectors")) && reads.get == 1)
        assert(get("qa|oss/pgvector") == Known(Some("vectors")) && reads.get == 2)
        t = 60000L
        assert(get("test|oss/pgvector") == Known(Some("vectors")) && reads.get == 3, "re-read after the TTL")
        assert(cache.get("absent") { reads.incrementAndGet(); Success(None) } == Known(None))
        assert(cache.get("absent") { reads.incrementAndGet(); Success(None) } == Known(None) && reads.get == 4)
    }

    // Review round 1, finding 2.
    test("A2 a failed read with nothing held answers Unknown and is not retried for 5 s") {
        var t = 0L
        val reads = new AtomicInteger(0)
        val cache = new LedgerValueCache[Option[String]](now = () => t)
        def failing = cache.get("k") { reads.incrementAndGet(); Failure(new IllegalStateException("vault 403")) }
        (0 until 100).foreach(_ => assert(failing == Unknown))
        assert(reads.get == 1, "one read per retry interval, not per record: " + reads.get)
        t = 5000L
        assert(failing == Unknown && reads.get == 2)
        t = 10000L
        assert(cache.get("k") { reads.incrementAndGet(); Success(Some("vectors")) } == Known(Some("vectors")) && reads.get == 3)
    }

    // Final follow-ups, finding 1.
    test("A2 a value is never served past its maximum age while re-reads keep failing") {
        var t = 0L
        val reads = new AtomicInteger(0)
        val cache = new LedgerValueCache[Option[String]](ttlMs = 60000L, retryAfterMs = 5000L, now = () => t)
        assert(cache.get("k")(Success(Some("vectors"))) == Known(Some("vectors")))
        def failing = cache.get("k") { reads.incrementAndGet(); Failure(new IllegalStateException("vault sealed")) }
        // Failures every 5 s up to the maximum age (5 x TTL = 300 s): the old value is served.
        (60000L to 300000L by 5000L).foreach { at =>
            t = at
            assert(failing == Known(Some("vectors")), "at " + at)
        }
        t = 300001L
        assert(failing == Unknown, "past the maximum age the value is not served")
        t = 305001L
        assert(failing == Unknown)
        // An explicit maximum age, and a hanging re-read: the caller in the in-flight branch
        // gets Unknown once the held value is too old.
        val short = new LedgerValueCache[Option[String]](ttlMs = 1000L, now = () => t, maxStaleMs = 2000L)
        t = 0L
        assert(short.get("k")(Success(Some("v"))) == Known(Some("v")))
        t = 1500L
        val entered = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val th = new Thread(() => { short.get("k") { entered.countDown(); release.await(60, TimeUnit.SECONDS); Success(Some("w")) }; () })
        th.start()
        assert(entered.await(60, TimeUnit.SECONDS))
        assert(short.get("k")(Success(Some("unused"))) == Known(Some("v")))
        t = 2001L
        assert(short.get("k")(Success(Some("unused"))) == Unknown)
        release.countDown()
        th.join(60000L)
    }

    test("A2 a failed re-read past the TTL serves the value held, re-stamped for 5 s") {
        var t = 0L
        val reads = new AtomicInteger(0)
        val cache = new LedgerValueCache[Option[String]](now = () => t)
        assert(cache.get("k")(Success(Some("vectors"))) == Known(Some("vectors")))
        t = 61000L
        (0 until 50).foreach(_ => assert(cache.get("k") { reads.incrementAndGet(); Failure(new IllegalStateException("slow")) } == Known(Some("vectors"))))
        assert(reads.get == 1, reads.get)
        t = 66000L
        assert(cache.get("k") { reads.incrementAndGet(); Success(Some("other")) } == Known(Some("other")) && reads.get == 2)
    }

    test("A2 a caller never waits on another caller's read: it gets the value held, or Unknown") {
        val cache = new LedgerValueCache[Option[String]]()
        def blockedRead(key: String, answer: String): (Thread, CountDownLatch) = {
            val entered = new CountDownLatch(1)
            val release = new CountDownLatch(1)
            val th = new Thread(() => {
                cache.get(key) { entered.countDown(); release.await(60, TimeUnit.SECONDS); Success(Some(answer)) }
                ()
            })
            th.start()
            assert(entered.await(60, TimeUnit.SECONDS))
            (th, release)
        }
        // Nothing held: Unknown at once, and no second read.
        val (first, releaseFirst) = blockedRead("cold", "vectors")
        val reads = new AtomicInteger(0)
        assert(cache.get("cold") { reads.incrementAndGet(); Success(Some("x")) } == Unknown)
        assert(reads.get == 0)
        releaseFirst.countDown()
        first.join(60000L)
        assert(cache.get("cold") { reads.incrementAndGet(); Success(Some("x")) } == Known(Some("vectors")) && reads.get == 0)
        // A stale value held: served at once while the re-read is blocked.
        var t = 0L
        val stale = new LedgerValueCache[Option[String]](now = () => t)
        assert(stale.get("k")(Success(Some("old"))) == Known(Some("old")))
        t = 61000L
        val entered = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val th = new Thread(() => { stale.get("k") { entered.countDown(); release.await(60, TimeUnit.SECONDS); Success(Some("new")) }; () })
        th.start()
        assert(entered.await(60, TimeUnit.SECONDS))
        assert(stale.get("k")(Success(Some("unused"))) == Known(Some("old")))
        release.countDown()
        th.join(60000L)
        assert(stale.get("k")(Success(Some("unused"))) == Known(Some("new")))
    }

    test("A2 while the pgvector database is not known, a pgvector match is unresolved and flagged, never exact") {
        val configs = Seq(postgresPipeline("orders"), pgvectorPipeline("kb", "kb_docs", "public"))
        val unknown = SharedDatasets.Env("", None)
        val r = AccessLedgerRoutes.postgres("SELECT * FROM kb_docs JOIN orders ON true", "datris", configs, unknown)
        assert(r.unresolvedReason.contains(DatasetResolver.PgvectorDatabaseUnknown), r)
        assert(r.resolution == ResolvedAccess.Unresolved && r.flagged, r)
        val vec = r.datasets.find(_.kind == "pgvector").get
        assert(vec.resolution == ResolvedAccess.Unresolved && vec.pipelines == Seq("kb"), vec)
        assert(r.datasets.find(_.kind == "postgres").exists(_.resolution == ResolvedAccess.Exact), r)
        // A plain Postgres read is unaffected by the unknown pgvector database.
        assert(AccessLedgerRoutes.postgres("SELECT * FROM orders", "datris", configs, unknown).resolution == ResolvedAccess.Exact)
        // Known: exact.
        val known = AccessLedgerRoutes.postgres("SELECT * FROM vectors.public.kb_docs", "datris", configs, SharedDatasets.Env("", Some("vectors")))
        assert(onlyEntry(known).resolution == ResolvedAccess.Exact)
    }

    test("A2 2,000 caller-SQL reads from 16 threads with a pgvector pipeline all resolve, the secret read once") {
        activate(env().copy(pgvectorSecretName = "oss/pgvector"))
        // No time bound in play: the parse bound (which counts queue wait) far above any wave,
        // and Catalyst's parser loaded before the first record (final follow-ups, finding 2).
        AccessLedger.sqlResolveTimeoutMsOverride = 120000L
        assert(SqlTables.tablesRead("SELECT * FROM t", "postgres").isRight)
        val sunk = new ConcurrentLinkedQueue[AccessRecord]()
        AccessLedger.sinkOverride = (r: AccessRecord) => { sunk.add(r); () }
        AccessLedgerCall.configListOverride = (_: String) => Seq(postgresPipeline("orders"), pgvectorPipeline("kb", "kb_docs", "public"))
        val secretReads = new AtomicInteger(0)
        AccessLedgerCall.pgvectorSecretReadOverride = (_: String) => { secretReads.incrementAndGet(); Success(Some(PgvectorUrl)) }
        val rows = java.util.Arrays.asList("a")
        def readOne(i: Int): Unit = {
            val sql = if (i % 2 == 0) "SELECT * FROM orders WHERE id = " + i else "SELECT * FROM vectors.public.kb_docs LIMIT " + (i + 1)
            AccessLedgerCall.readSql(
                request("POST", "/api/v1/query/postgres", key = key("agent-burst")),
                sql,
                s => AccessLedgerCall.forCallerSql(cs => AccessLedgerRoutes.postgres(s, "datris", cs, AccessLedgerCall.postgresDatasetEnv(cs)))
            )(AccessLedgerCall.rows[java.util.List[String]](_.size()))(rows)
            ()
        }
        // No wall clock: waves of at most 200 (under the resolver's 256 slots), each drained
        // before the next; the wait is only a failure guard.
        def drained(expected: Int): Unit =
            eventually(timeout(Span(120, Seconds)), interval(Span(10, Millis))) {
                assert(AccessLedger.pendingSqlResolutions == 0 && sunk.size == expected, (AccessLedger.pendingSqlResolutions, sunk.size))
            }
        // The first record reads the secret; until then a pgvector match is not claimed (spec above).
        readOne(1)
        drained(1)
        val N = 2000
        val Wave = 200
        val pool = Executors.newFixedThreadPool(16)
        try {
            (0 until N by Wave).foreach { start =>
                val done = new CountDownLatch(Wave)
                (start until start + Wave).foreach(i =>
                    pool.execute(() =>
                        try readOne(i)
                        finally done.countDown()
                    )
                )
                assert(done.await(120, TimeUnit.SECONDS))
                drained(1 + start + Wave)
            }
        } finally pool.shutdownNow()
        val recs = sunk.asScala.toList
        assert(recs.size == N + 1, recs.size)
        val reasons = recs.flatMap(_.unresolvedReason).groupBy(identity).map { case (k, v) => k -> v.size }
        assert(reasons.isEmpty, "unresolved records: " + reasons)
        assert(recs.forall(r => r.resolution == ResolvedAccess.Exact && r.datasets.size == 1), recs.filter(_.resolution != ResolvedAccess.Exact).take(3))
        assert(recs.count(_.datasets.head.kind == "pgvector") == N / 2 + 1)
        assert(secretReads.get == 1, "the pgvector secret was read " + secretReads.get + " times")
    }

    // ------------------------------------------------------------------ review round 1, finding 3

    test("$user: with the login known, a short name is schema-unknown when a pipeline writes a schema named like the login") {
        val configs = Seq(pgTable("orders_pub", "orders"), pgTable("orders_dat", "orders", schema = "Datris"))
        val known = Known(Set("datris"))
        for (sql <- Seq("SELECT * FROM orders", "SELECT * FROM anything_else")) {
            val r = AccessLedgerRoutes.postgres(sql, "datris", configs, Env, known)
            assert(r.unresolvedReason.contains(DatasetResolver.SchemaUnknown), sql + ": " + r)
        }
        val natural = AccessLedgerRoutes.natural("orders", "public", "SELECT * FROM orders", "datris", configs, Env, known)
        assert(natural.unresolvedReason.contains(DatasetResolver.SchemaUnknown))
        // Qualified names are matched as usual.
        val lowerConfigs = Seq(pgTable("orders_pub", "orders"), pgTable("orders_dat", "orders", schema = "datris"))
        assert(AccessLedgerRoutes.postgres("SELECT * FROM orders", "datris", lowerConfigs, Env, known).unresolvedReason.contains(DatasetResolver.SchemaUnknown))
        assert(onlyEntry(AccessLedgerRoutes.postgres("SELECT * FROM datris.orders", "datris", lowerConfigs, Env, known)).pipelines == Seq("orders_dat"))
        // A login no pipeline schema is named like: short names keep resolving to public.
        val other = onlyEntry(AccessLedgerRoutes.postgres("SELECT * FROM orders", "datris", configs, Env, Known(Set("reader"))))
        assert(other.resolution == ResolvedAccess.Exact && other.pipelines == Seq("orders_pub"), other)
    }

    test("$user: with the login not known, a short name is schema-unknown when a non-public pipeline schema holds that table") {
        val configs = Seq(pgTable("orders_pub", "orders"), pgTable("orders_sales", "orders", schema = "sales"), pgTable("only_pub", "customers"))
        assert(AccessLedgerRoutes.postgres("SELECT * FROM orders", "datris", configs, Env, Unknown).unresolvedReason.contains(DatasetResolver.SchemaUnknown))
        assert(AccessLedgerRoutes.postgres("SELECT * FROM ORDERS", "datris", configs, Env, Unknown).unresolvedReason.contains(DatasetResolver.SchemaUnknown))
        val customers = onlyEntry(AccessLedgerRoutes.postgres("SELECT * FROM customers", "datris", configs, Env, Unknown))
        assert(customers.resolution == ResolvedAccess.Exact && customers.pipelines == Seq("only_pub"), customers)
        // A pgvector table in a non-public schema counts too.
        val vec = Seq(pgTable("orders_pub", "orders"), pgvectorPipeline("kb", "orders", "kb"))
        assert(AccessLedgerRoutes.postgres("SELECT * FROM orders", "datris", vec, Env, Unknown).unresolvedReason.contains(DatasetResolver.SchemaUnknown))
    }

    test("$user: an ordinary install (every pipeline in public) resolves short names to public, and the login is never looked up") {
        val configs = Seq(pgTable("orders", "orders"), pgvectorPipeline("kb", "kb_docs", "public"))
        AccessLedgerCall.postgresLoginReadOverride = (_: String) => fail("no lookup when every pipeline writes public")
        assert(AccessLedgerCall.postgresSearchPathUsers(configs) == Known(Set.empty))
        for (users <- Seq(Unknown, Known(Set("datris")), Known(Set("postgres")))) {
            val e = onlyEntry(AccessLedgerRoutes.postgres("SELECT * FROM orders", "datris", configs, Env, users))
            assert(e.resolution == ResolvedAccess.Exact && e.pipelines == Seq("orders"), users + ": " + e)
        }
        assert(AccessLedgerCall.postgresLogins.size == 0)
    }

    test("$user: the logins are read once through the cache, lower-cased by the reader; a failed read is Unknown") {
        GlobalStateFixture.installEnv(env().copy(postgresSecretName = "oss/postgres"))
        val configs = Seq(pgTable("orders_sales", "orders", schema = "sales"))
        val reads = new AtomicInteger(0)
        AccessLedgerCall.postgresLoginReadOverride = (_: String) => { reads.incrementAndGet(); Success(Set("datris", "reader")) }
        (0 until 100).foreach(_ => assert(AccessLedgerCall.postgresSearchPathUsers(configs) == Known(Set("datris", "reader"))))
        assert(reads.get == 1)
        AccessLedgerCall.postgresLogins.clear()
        AccessLedgerCall.postgresLoginReadOverride = (_: String) => { reads.incrementAndGet(); Failure(new IllegalStateException("vault")) }
        (0 until 100).foreach(_ => assert(AccessLedgerCall.postgresSearchPathUsers(configs) == Unknown))
        assert(reads.get == 2)
    }

    test("$user: the routes pass the logins (postgres and natural)") {
        val src = read(mainScala.resolve("api/QueryAPIController.scala"))
        assert(
            src.contains("AccessLedgerRoutes.postgres(s, database, cs, AccessLedgerCall.postgresDatasetEnv(cs), AccessLedgerCall.postgresSearchPathUsers(cs))")
        )
        val natural = src.substring(src.indexOf("AccessLedgerRoutes.natural("))
        assert(natural.take(400).contains("AccessLedgerCall.postgresSearchPathUsers(cs)"), natural.take(400))
    }

    // ------------------------------------------------------------------ review round 1, finding 4

    test("a failed re-read while a list within its TTL is held serves that list and waits the refresh interval") {
        var t = 0L
        var down = false
        val reads = new AtomicInteger(0)
        val cache = new PipelineListCache(
            _ => { reads.incrementAndGet(); if (down) throw new IllegalStateException("config store down") else Seq(pgTable("orders", "orders")) },
            ttlMs = 60000L,
            refreshAfterMs = 5000L,
            now = () => t
        )
        def resolve(sql: String): ResolvedAccess =
            AccessLedgerCall.resolveUntilMatched(
                cache.get("datris_pipeline", _),
                cs => AccessLedgerRoutes.postgres(sql, "datris", cs, Env),
                _ => true,
                AccessLedgerRoutes.configListUnreadable(AccessLedgerRoutes.Rows, None)
            )
        assert(onlyEntry(resolve("SELECT * FROM orders")).resolution == ResolvedAccess.Exact && reads.get == 1)
        down = true
        t = 6000L
        (0 until 100).foreach { i =>
            t = 6000L + i
            assert(onlyEntry(resolve("SELECT * FROM elsewhere")).resolution == ResolvedAccess.NotDatris, "the held list is served")
        }
        assert(reads.get == 2, "one re-read while the store is down, not one per record: " + reads.get)
        t = 11000L
        resolve("SELECT * FROM elsewhere")
        assert(reads.get == 3)
        // Past the TTL with the store still down: unreadable, as before.
        t = 61000L
        assert(resolve("SELECT * FROM orders").unresolvedReason.contains(AccessLedgerRoutes.ConfigListUnreadable))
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
        assert(src.contains("AccessLedgerCall.forCallerSql(cs =>\n                        AccessLedgerRoutes.postgres("))
        assert(src.contains("AccessLedgerCall.forCallerSql(cs =>\n                        AccessLedgerRoutes.natural("))
        for (e <- Seq("snowflake", "sqlserver", "databricks"))
            assert(src.contains("AccessLedgerCall.forPipelineSql(pipelineName)(AccessLedgerRoutes.warehouse(\"" + e + "\", pipelineName, Some(s), _))"), e)
    }
}
