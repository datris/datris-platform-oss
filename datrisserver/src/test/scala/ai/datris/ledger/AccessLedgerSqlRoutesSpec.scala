package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{LineageService, SharedDatasets}
import org.bson.Document
import org.mockito.Mockito
import org.scalatest.BeforeAndAfterEach
import org.scalatest.concurrent.{Eventually, TimeLimits}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.time.{Millis, Seconds, Span}

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.{CountDownLatch, LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._

/** plans/stories/access-ledger-sql-tables.md, Acceptance,
  * `AccessLedgerRoutesSpec` bullets (kept in this new file so story 1's
  * spec stays as it is but for the two placeholder cases this story
  * replaces): caller SQL resolved to the datasets it read, and the deferred
  * hand-off that keeps the resolution off the request path (Decision 3).
  *
  * Seam (does not exist at ddbcefb0; the implementation adds it):
  * {{{
  * // ai.datris.ledger.ResolvedAccess and AccessRecord gain (AccessRecord.toJson
  * // writes them as "sqlSha256" / "sqlLength", only when set; never the text):
  * sqlSha256: Option[String] = None   // lower-case hex SHA-256 of the SQL's UTF-8 bytes, as received
  * sqlLength: Option[Int] = None      // its length in characters (an Option[Long] also fits these specs)
  * // AccessLedger.record copies both from the ResolvedAccess into the record.
  *
  * // ai.datris.ledger.AccessLedgerRoutes (pure; each parses with SqlTables and
  * // matches with DatasetResolver; sqlSha256 / sqlLength always set):
  * def postgres(sql: String, database: String, configs: Seq[PipelineConfig], env: SharedDatasets.Env): ResolvedAccess
  * def natural(table: String, schema: String, generatedSql: String, database: String,
  *             configs: Seq[PipelineConfig], env: SharedDatasets.Env): ResolvedAccess
  *     // Decision 10: the generated SQL is resolved; the named table is not assumed
  * def mongodb(database: String, collection: String, configs: Seq[PipelineConfig], env: SharedDatasets.Env): ResolvedAccess
  * // existing: warehouse(engine, pipeline, Some(callerSql), configs) now resolves the
  * // caller's SQL (synchronously, pure); the controller defers the call.
  * // Unresolved reasons: SqlTables' Left ("parse-failed", "too-long",
  * // "too-many-tables"); never "not-resolved-yet".
  *
  * // ai.datris.ledger.AccessLedgerCall: AccessLedgerCall.read for a caller-SQL route.
  * def readSql[T](request: HttpServletRequest, sql: String, resolve: String => ResolvedAccess)
  *               (complete: (ResolvedAccess, T) => ResolvedAccess)(body: => T): T
  *     // Ledger not enabled: body only, resolve never called. Otherwise the
  *     // request's context (actor, route, headers, key) is taken on the request
  *     // thread; body runs and its result (or exception) returns at once;
  *     // resolve(sql) runs afterwards OFF the request thread, bounded by the
  *     // per-statement time limit: over it the record is unresolved /
  *     // "parse-timeout"; any Throwable from resolve (StackOverflowError
  *     // included) is unresolved with the exception class name as the reason.
  *     // Exactly one record per read (strict too); sqlSha256 / sqlLength always set.
  *
  * // ai.datris.ledger.AccessLedger: the time bound's test seam
  * @volatile private[datris] var sqlResolveTimeoutMsOverride: Long = -1L   // < 0 = the real bound
  * }}}
  * No sleeps: a slow parse is a `resolve` blocked on a latch; the time bound
  * is set through `sqlResolveTimeoutMsOverride`. */
class AccessLedgerSqlRoutesSpec extends AnyFunSuite with BeforeAndAfterEach with Eventually with TimeLimits with GlobalStateFixture {
    import LedgerFixtures._

    implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(30, Seconds), interval = Span(20, Millis))

    private val sharedEnv = SharedDatasets.Env("datris-bucket", Some("datris"))

    private def idOf(p: PipelineConfig, kind: String): String =
        LineageService.datasets(p).find(_.kind == kind).map(_.id).getOrElse(fail(p.name + " has no " + kind + " dataset"))

    private def sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)).map(b => f"${b & 0xff}%02x").mkString

    private def assertFingerprint(r: ResolvedAccess, sql: String): Unit = {
        assert(r.sqlSha256.contains(sha256(sql)), r)
        assert(r.sqlLength.map(_.toLong).contains(sql.length.toLong), r)
    }

    private def assertRecordFingerprint(r: AccessRecord, sql: String): Unit = {
        assert(r.sqlSha256.contains(sha256(sql)), r)
        assert(r.sqlLength.map(_.toLong).contains(sql.length.toLong), r)
    }

    private val orders = postgresPipeline("orders")
    private val customers = postgresPipeline("customers")
    private val pgConfigs = Seq(orders, customers, objectStorePipeline("files"))

    // A real queue and writer, persisting into this queue.
    private val persisted = new LinkedBlockingQueue[AccessRecord]()

    private def useWriter(e: DatrisEnvironment = env()): Unit = {
        activate(e)
        persisted.clear()
        AccessLedger.persistOverride = (r: AccessRecord) => { persisted.add(r); () }
    }

    private def nextPersisted(): AccessRecord = {
        val r = persisted.poll(30, TimeUnit.SECONDS)
        assert(r != null, "a record reached the store within 30 s")
        r
    }

    override def beforeEach(): Unit = {
        super.beforeEach()
        eventually(assert(AccessLedger.queueDepth == 0, "an earlier suite left ledger records queued"))
    }

    override def afterEach(): Unit = {
        try eventually(assert(AccessLedger.queueDepth == 0))
        finally super.afterEach()
    }

    private def postgresRequest(): jakarta.servlet.http.HttpServletRequest =
        request("POST", "/api/v1/query/postgres", IdentityHeaders, key("agent-one", "kid-1"))

    private val rows3: java.util.List[String] = java.util.Arrays.asList("a", "b", "c")
    private def countRows = AccessLedgerCall.rows[java.util.List[String]](_.size())

    // ------------------------------------------------------------ Acceptance bullets

    test("caller sql with one known and one unknown table: two entries, record resolution not-datris, flagged") {
        val sql = "SELECT o.id FROM public.orders o JOIN audit.shadow s ON o.id = s.id"
        val r = AccessLedgerRoutes.postgres(sql, "datris", pgConfigs, sharedEnv)
        assert(r.accessType == "rows")
        assert(r.unresolvedReason.isEmpty, r)
        assert(r.datasets.size == 2, r.datasets)
        val known = r.datasets.find(_.resolution == "exact").getOrElse(fail("no exact entry: " + r.datasets))
        assert(known.datasetId.contains(idOf(orders, "postgres")))
        assert(known.pipelines == Seq("orders"))
        val unknown = r.datasets.find(_.resolution == "not-datris").getOrElse(fail("no not-datris entry: " + r.datasets))
        assert(unknown.datasetId.isEmpty)
        assert(unknown.table.contains("datris.audit.shadow"), unknown)
        assert(r.resolution == "not-datris")
        assert(r.flagged)
        assertFingerprint(r, sql)

        // The same on a pipeline-bound route: the pipeline's own table exact,
        // another table not-datris, the pipeline named.
        val sf = warehousePipeline("trades", "snowflake", catalog = "Risk")
        val w = AccessLedgerRoutes.warehouse("snowflake", "trades", Some("SELECT * FROM trades t JOIN vendor.prices p ON t.id = p.id"), Seq(sf))
        assert(w.pipeline.contains("trades") && w.catalog.contains("Risk"), w)
        assert(w.datasets.map(_.resolution).sorted == Seq("exact", "not-datris"), w.datasets)
        assert(w.datasets.find(_.resolution == "exact").flatMap(_.datasetId).contains(idOf(sf, "snowflake")))
        assert(w.resolution == "not-datris" && w.flagged)
    }

    test("unparseable caller sql: unresolved, flagged, sqlSha256 set, no sql text") {
        val sql = "SELECT ssn::text FROM public.orders WHERE email = 'jane@example.invalid'"
        val r = AccessLedgerRoutes.postgres(sql, "datris", pgConfigs, sharedEnv)
        assert(r.resolution == "unresolved")
        assert(r.flagged)
        assert(r.unresolvedReason.contains("parse-failed"), r)
        assert(!r.datasets.exists(_.resolution == "exact"), "no table is claimed from SQL that did not parse: " + r.datasets)
        assertFingerprint(r, sql)

        // The document: the fingerprint, never the text.
        activate(env())
        val sunk = new LinkedBlockingQueue[AccessRecord]()
        AccessLedger.sinkOverride = (rec: AccessRecord) => { sunk.add(rec); () }
        assert(AccessLedger.record(postgresRequest(), r.copy(rowCount = Some(1L)), "success"))
        val rec = sunk.poll(5, TimeUnit.SECONDS)
        assert(rec != null)
        assertRecordFingerprint(rec, sql)
        val doc: Document = rec.toDocument
        assert(doc.getString("sqlSha256") == sha256(sql))
        assert(doc.get("sqlLength").asInstanceOf[Number].longValue() == sql.length.toLong)
        assert(doc.getString("resolution") == "unresolved")
        assert(doc.getBoolean("flagged") == true)
        assert(doc.getString("unresolvedReason") == "parse-failed")
        val text = doc.toJson + rec.toJson.toString
        for (piece <- Seq("SELECT", "ssn::text", "jane@example.invalid", "email"))
            assert(!text.contains(piece), "no SQL text (" + piece + ") in " + text)
    }

    test("natural: the generated sql is what is resolved") {
        // The caller named `orders`; the AI wrote SQL that reads customers.
        val generated = "SELECT name FROM public.customers WHERE region = 'EU' LIMIT 5"
        val r = AccessLedgerRoutes.natural("orders", "public", generated, "datris", pgConfigs, sharedEnv)
        assert(r.datasets.flatMap(_.datasetId) == Seq(idOf(customers, "postgres")), r.datasets)
        assert(!r.datasets.flatMap(_.datasetId).contains(idOf(orders, "postgres")), "the named table is not assumed to be what was read")
        assert(r.resolution == "exact" && !r.flagged)
        assertFingerprint(r, generated)
        // Generated SQL that does not parse: unresolved, and the named table is
        // still not assumed (Decision 10).
        val bad = "SELECT total::numeric FROM public.orders"
        val u = AccessLedgerRoutes.natural("orders", "public", bad, "datris", pgConfigs, sharedEnv)
        assert(u.resolution == "unresolved" && u.flagged)
        assert(u.unresolvedReason.contains("parse-failed"))
        assert(!u.datasets.exists(_.resolution == "exact"), u.datasets)
        assertFingerprint(u, bad)
    }

    test("a slow parse times out to unresolved and the response was already returned") {
        useWriter()
        AccessLedger.sqlResolveTimeoutMsOverride = 100L
        val sql = "SELECT * FROM public.orders"
        val entered = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val stuck: String => ResolvedAccess = s => {
            entered.countDown()
            release.await(60, TimeUnit.SECONDS)
            AccessLedgerRoutes.postgres(s, "datris", pgConfigs, sharedEnv)
        }
        try {
            val out = failAfter(Span(10, Seconds)) {
                AccessLedgerCall.readSql(postgresRequest(), sql, stuck)(countRows)(rows3)
            }
            assert(out eq rows3, "the read's own result, unchanged")
            assert(release.getCount == 1, "the response returned while the parse was still running")

            val rec = nextPersisted()
            assert(entered.getCount == 0, "the resolver was called")
            assert(rec.resolution == "unresolved" && rec.flagged, rec)
            assert(rec.unresolvedReason.contains("parse-timeout"), rec)
            assert(rec.outcome == "success")
            assert(rec.rowCount.contains(3L))
            assert(rec.route == "POST /api/v1/query/postgres")
            assert(rec.access == "query:postgres")
            assertRecordFingerprint(rec, sql)

            // The writer is not held by the stuck parse: the next read lands.
            AccessLedgerCall.readSql(postgresRequest(), "SELECT * FROM public.customers", s => AccessLedgerRoutes.postgres(s, "datris", pgConfigs, sharedEnv))(
                countRows
            )(rows3)
            val next = nextPersisted()
            assert(next.sqlSha256.contains(sha256("SELECT * FROM public.customers")), next)
        } finally release.countDown()
        // The late answer of the timed-out parse is not a second record.
        AccessLedgerCall.readSql(postgresRequest(), "SELECT 1", s => AccessLedgerRoutes.postgres(s, "datris", pgConfigs, sharedEnv))(countRows)(rows3)
        val sentinel = nextPersisted()
        assert(sentinel.sqlSha256.contains(sha256("SELECT 1")), "a record of the timed-out read arrived twice: " + sentinel)
        assert(persisted.isEmpty, persisted)
    }

    // ------------------------------------------------------------ the deferred hand-off

    test("readSql: resolution runs after the read returns, and the record carries its datasets") {
        useWriter()
        AccessLedger.sqlResolveTimeoutMsOverride = 30000L
        val release = new CountDownLatch(1)
        val resolverThread = new java.util.concurrent.atomic.AtomicReference[Thread]()
        val slow: String => ResolvedAccess = s => {
            resolverThread.set(Thread.currentThread())
            release.await(60, TimeUnit.SECONDS)
            AccessLedgerRoutes.postgres(s, "datris", pgConfigs, sharedEnv)
        }
        val sql = "SELECT * FROM public.orders o JOIN pg_catalog.pg_class c ON true"
        val out =
            try failAfter(Span(10, Seconds))(AccessLedgerCall.readSql(postgresRequest(), sql, slow)(countRows)(rows3))
            finally release.countDown()
        assert(out eq rows3)
        val rec = nextPersisted()
        assert(resolverThread.get() != null && (resolverThread.get() ne Thread.currentThread()), "resolved off the request thread")
        assert(rec.datasets.size == 2, rec.datasets)
        assert(rec.datasets.exists(d => d.resolution == "exact" && d.datasetId.contains(idOf(orders, "postgres"))))
        assert(rec.datasets.exists(d => d.resolution == "not-datris" && d.table.contains("datris.pg_catalog.pg_class")))
        assert(rec.resolution == "not-datris" && rec.flagged)
        assert(rec.rowCount.contains(3L) && rec.outcome == "success")
        assertRecordFingerprint(rec, sql)
    }

    test("readSql: the request is read on the request thread (a recycled request does not change the record)") {
        useWriter()
        AccessLedger.sqlResolveTimeoutMsOverride = 30000L
        val release = new CountDownLatch(1)
        val req = postgresRequest()
        val sql = "SELECT * FROM public.orders"
        try {
            AccessLedgerCall.readSql(req, sql, s => { release.await(60, TimeUnit.SECONDS); AccessLedgerRoutes.postgres(s, "datris", pgConfigs, sharedEnv) })(
                countRows
            )(rows3)
            // The container recycles the request once the response is written.
            Mockito.reset(req)
        } finally release.countDown()
        val rec = nextPersisted()
        assert(rec.route == "POST /api/v1/query/postgres", rec)
        assert(rec.actor.label == "agent-one", rec.actor)
        assert(rec.agentSession.contains("session-42"))
        assert(rec.reason.contains("weekly check"))
        assert(rec.resolution == "exact", rec)
    }

    test("readSql: a resolver that throws (StackOverflowError included) is unresolved with the exception class, and the writer lives") {
        useWriter()
        AccessLedger.sqlResolveTimeoutMsOverride = 30000L
        for (t <- Seq[Throwable](new IllegalStateException("boom"), new StackOverflowError())) {
            val sql = "SELECT * FROM public.orders /* " + t.getClass.getSimpleName + " */"
            val out = AccessLedgerCall.readSql(postgresRequest(), sql, (_: String) => throw t)(countRows)(rows3)
            assert(out eq rows3, "never an error that reaches the caller")
            val rec = nextPersisted()
            assert(rec.resolution == "unresolved" && rec.flagged, rec)
            assert(rec.unresolvedReason.exists(_.endsWith(t.getClass.getSimpleName)), rec.unresolvedReason)
            assertRecordFingerprint(rec, sql)
        }
        // The writer thread still runs.
        assert(Thread.getAllStackTraces.keySet.asScala.exists(th => th.getName == WriterThread && th.isAlive))
        AccessLedgerCall.readSql(postgresRequest(), "SELECT * FROM public.orders", s => AccessLedgerRoutes.postgres(s, "datris", pgConfigs, sharedEnv))(
            countRows
        )(rows3)
        assert(nextPersisted().resolution == "exact")
    }

    test("readSql: a deeply nested statement under the cap is unresolved through the real parser, never an error") {
        useWriter()
        val n = 4000
        val deep = "SELECT * FROM " + ("(SELECT * FROM " * n) + "public.orders" + (") x" * n)
        assert(deep.length < 100000)
        val out = AccessLedgerCall.readSql(postgresRequest(), deep, s => AccessLedgerRoutes.postgres(s, "datris", pgConfigs, sharedEnv))(countRows)(rows3)
        assert(out eq rows3)
        val rec = nextPersisted()
        // Unresolved (the parser overflowed) or, if it parsed, the one table.
        assert(rec.resolution == "unresolved" || rec.datasets.flatMap(_.datasetId) == Seq(idOf(orders, "postgres")), rec)
        assertRecordFingerprint(rec, deep)
    }

    test("readSql: a store failure after the store was reached is one failure record, resolved; the exception is rethrown") {
        useWriter()
        val sql = "SELECT * FROM public.orders"
        val e = intercept[java.sql.SQLException] {
            AccessLedgerCall.readSql[java.util.List[String]](postgresRequest(), sql, s => AccessLedgerRoutes.postgres(s, "datris", pgConfigs, sharedEnv))(
                countRows
            ) {
                StoreTouch.reached()
                throw new java.sql.SQLException("canceling statement due to statement timeout")
            }
        }
        assert(e.getMessage.contains("statement timeout"))
        val rec = nextPersisted()
        assert(rec.outcome == "failure")
        assert(rec.datasets.flatMap(_.datasetId) == Seq(idOf(orders, "postgres")), rec.datasets)
        // A refusal before the store (the validator) is not a read: no record.
        intercept[DatrisException] {
            AccessLedgerCall.readSql[java.util.List[String]](
                postgresRequest(),
                "DROP TABLE x",
                s => AccessLedgerRoutes.postgres(s, "datris", pgConfigs, sharedEnv)
            )(
                countRows
            )(throw new DatrisException("Only SELECT queries are allowed (WITH/CTE is also permitted)"))
        }
        AccessLedgerCall.readSql(postgresRequest(), "SELECT 1", s => AccessLedgerRoutes.postgres(s, "datris", pgConfigs, sharedEnv))(countRows)(rows3)
        val sentinel = nextPersisted()
        assert(sentinel.sqlSha256.contains(sha256("SELECT 1")), "the refused read was recorded: " + sentinel)
    }

    test("readSql: ledger not enabled, the body only and resolve is never called") {
        GlobalStateFixture.installEnv(env(on = false))
        val calls = new AtomicInteger(0)
        val out = AccessLedgerCall.readSql(postgresRequest(), "SELECT * FROM public.orders", (_: String) => { calls.incrementAndGet(); null })(countRows)(rows3)
        assert(out eq rows3)
        assert(calls.get == 0)
        assert(AccessLedgerCall.readSql(null, "SELECT 1", (_: String) => { calls.incrementAndGet(); null })(countRows)(rows3) eq rows3)
        assert(calls.get == 0)
    }

    test("readSql under accessLedger.strict: the record is written exactly once, timed out or not") {
        useWriter(env(strict = true))
        AccessLedger.sqlResolveTimeoutMsOverride = 100L
        val release = new CountDownLatch(1)
        try {
            AccessLedgerCall.readSql(postgresRequest(), "SELECT * FROM public.orders", s => AccessLedgerRoutes.postgres(s, "datris", pgConfigs, sharedEnv))(
                countRows
            )(rows3)
            assert(nextPersisted().resolution == "exact")
            AccessLedgerCall.readSql(
                postgresRequest(),
                "SELECT * FROM public.customers",
                s => { release.await(60, TimeUnit.SECONDS); AccessLedgerRoutes.postgres(s, "datris", pgConfigs, sharedEnv) }
            )(countRows)(rows3)
            assert(nextPersisted().unresolvedReason.contains("parse-timeout"))
        } finally release.countDown()
        AccessLedgerCall.readSql(postgresRequest(), "SELECT 1", s => AccessLedgerRoutes.postgres(s, "datris", pgConfigs, sharedEnv))(countRows)(rows3)
        assert(nextPersisted().sqlSha256.contains(sha256("SELECT 1")))
        assert(persisted.isEmpty, "exactly one record per read: " + persisted)
    }

    // ------------------------------------------------------------ adversarial, pure

    test("the same table read twice is one dataset entry") {
        val sql = "SELECT * FROM public.orders a JOIN orders b ON a.id = b.parent JOIN ORDERS c ON true"
        val r = AccessLedgerRoutes.postgres(sql, "datris", pgConfigs, sharedEnv)
        assert(r.datasets.size == 1, r.datasets)
        assert(r.datasets.head.datasetId.contains(idOf(orders, "postgres")))
        assert(r.resolution == "exact")
    }

    test("too long, too many tables and several statements: unresolved with their reason, fingerprint kept") {
        val head = "SELECT * FROM public.orders WHERE note = '"
        val atCap = head + ("x" * (100000 - head.length - 1)) + "'"
        assert(atCap.length == 100000)
        val ok = AccessLedgerRoutes.postgres(atCap, "datris", pgConfigs, sharedEnv)
        assert(ok.resolution == "exact", "at the cap the statement is resolved: " + ok.unresolvedReason)
        val over = atCap + " "
        val tooLong = AccessLedgerRoutes.postgres(over, "datris", pgConfigs, sharedEnv)
        assert(tooLong.unresolvedReason.contains("too-long") && tooLong.flagged)
        assertFingerprint(tooLong, over)

        val many = "SELECT * FROM " + (1 to 51).map("t" + _).mkString(", ")
        val tooMany = AccessLedgerRoutes.postgres(many, "datris", pgConfigs, sharedEnv)
        assert(tooMany.unresolvedReason.contains("too-many-tables") && tooMany.flagged)
        assert(tooMany.datasets.isEmpty, "no partial list: " + tooMany.datasets.size)

        val stacked = "SELECT * FROM public.customers; SELECT * FROM public.orders"
        val s = AccessLedgerRoutes.postgres(stacked, "datris", pgConfigs, sharedEnv)
        assert(s.unresolvedReason.contains("parse-failed") && s.datasets.isEmpty)
    }

    test("a CTE named like a real table and a comment hiding a name: only what is read is recorded") {
        val cte = "WITH customers AS (SELECT * FROM public.orders) SELECT * FROM customers"
        val r = AccessLedgerRoutes.postgres(cte, "datris", pgConfigs, sharedEnv)
        assert(r.datasets.flatMap(_.datasetId) == Seq(idOf(orders, "postgres")), "the CTE `customers` is not the customers table: " + r.datasets)
        val commented = "SELECT * FROM public.orders /* JOIN public.customers ON true */"
        val c = AccessLedgerRoutes.postgres(commented, "datris", pgConfigs, sharedEnv)
        assert(c.datasets.flatMap(_.datasetId) == Seq(idOf(orders, "postgres")), c.datasets)
    }

    test("no reason is ever the story 1 placeholder") {
        val sqls = Seq("SELECT * FROM public.orders", "SELECT 1::int", "SELECT * FROM nobody", "SELECT 1")
        for (sql <- sqls) {
            val r = AccessLedgerRoutes.postgres(sql, "datris", pgConfigs, sharedEnv)
            assert(!r.unresolvedReason.contains("not-resolved-yet"), sql)
        }
        val m = AccessLedgerRoutes.mongodb("datris", "events", Nil, sharedEnv)
        assert(!m.unresolvedReason.contains("not-resolved-yet"))
    }

    // ------------------------------------------------------------ wiring (source check)

    private def handlerBody(name: String): String = {
        val src = read(mainScala.resolve("api/QueryAPIController.scala"))
        val start = src.indexOf("def " + name + "(")
        assert(start >= 0, name + " not found")
        val end = src.indexOf("@PostMapping", start)
        src.substring(start, if (end < 0) src.length else end)
    }

    test("the caller-SQL routes hand their SQL to the deferred resolution; mongodb names its collection") {
        // QueryAPIController calls the static query utilities directly, so the
        // records themselves are E2E-checked; here the wiring is pinned.
        for (h <- Seq("queryPostgres", "querySnowflake", "querySqlServer", "queryDatabricks", "queryNatural")) {
            val body = handlerBody(h)
            assert(body.contains("AccessLedgerCall.readSql("), h + " defers the resolution of its SQL")
            assert(!body.contains("AccessLedgerRoutes.unresolved()"), h + " still records the story 1 placeholder")
        }
        assert(handlerBody("queryPostgres").contains("AccessLedgerRoutes.postgres("))
        assert(handlerBody("queryNatural").contains("AccessLedgerRoutes.natural("))
        val mongo = handlerBody("queryMongoDB")
        assert(mongo.contains("AccessLedgerRoutes.mongodb("))
        assert(!mongo.contains("AccessLedgerRoutes.unresolved()"))
    }
}
