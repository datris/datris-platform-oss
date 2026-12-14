package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditQueue}
import ai.datris.auth.{CapabilityRoutes, RequestPaths, RouteCheck}
import ai.datris.model.DatrisEnvironment
import ai.datris.util.{MongoDBUtil, NoSQLDbUtil}
import com.mongodb.MongoCommandException
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.IndexOptions
import io.micrometer.core.instrument.Metrics
import jakarta.servlet.http.HttpServletRequest
import net.logstash.logback.argument.StructuredArguments
import org.bson.Document
import org.slf4j.{Logger, LoggerFactory}

import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import scala.util.control.NonFatal

/** The data access ledger (plans/stories/access-ledger-store-exact-reads.md):
  * one durable document per read of landed data, in `{env}-access-ledger`.
  * Who read (`AuditActor.resolve`), in which agent session, why if the caller
  * said, which datasets, through which route, how many rows came back, and
  * whether it worked. Never a row value and never SQL text.
  *
  * ON by default (`useAccessLedger`, owner ruling 2026-12-10). Records are
  * written only after [[start]] succeeded in this process ([[active]]), so a
  * unit spec that builds an environment without Mongo starts no writer.
  *
  * Write path as the audit log's (and separate from it: none of the audit
  * log's settings is read here): request threads hand records to a bounded
  * queue, one daemon writer thread (`access-ledger-writer`) drains it.
  *
  * Default (best effort): a read is never refused or delayed. Queue overflow
  * evicts the oldest record (`datris_access_ledger_dropped_total`) and a
  * failed write is logged and skipped.
  *
  * Strict (`accessLedger.strict`, [[strict]]): nothing is evicted and a
  * failed write is retried with backoff until it lands, in order. While the
  * queue is at its high-water mark ([[acceptingWrites]] false)
  * [[ai.datris.config.AccessLedgerInterceptor]] answers a recorded route 503
  * before its handler runs. A record that still cannot be queued in time is
  * counted (`datris_access_ledger_unrecorded_total`) and logged at ERROR. */
object AccessLedger {

    private val logger: Logger = LoggerFactory.getLogger(getClass)

    val WriterThreadName = "access-ledger-writer"

    private val QueueCapacity = 10000
    private val WarnFraction = 0.8

    /** Strict: below `QueueCapacity - Headroom` recorded routes are admitted;
      * the headroom covers every request already past the gate. */
    private val Headroom = 1000

    /** Strict: how long a producer waits for room before the record is
      * counted as unrecorded. */
    private val StrictOfferTimeoutMs = 5000L

    private val RetryInitialMs = 100L
    private val RetryMaxMs = 5000L

    /** How long the shutdown flush keeps writing before giving up. */
    private val ShutdownFlushMs = 10000L

    /** Caller-SQL resolution (plans/stories/access-ledger-sql-tables.md,
      * Decision 3): the per-statement time bound, the parse threads, how
      * many resolutions may wait for one (more: `parse-busy` at once), and
      * each parse thread's stack. */
    private val SqlResolveTimeoutMs = 5000L
    private val SqlParseThreads = 2
    private val SqlPendingCapacity = 256
    private val SqlParseStackBytes = 16L * 1024 * 1024

    private val queue = new AuditQueue[AccessRecord](QueueCapacity)
    private val writerStarted = new AtomicBoolean(false)
    private val dropped = new AtomicLong(0)
    private val unrecorded = new AtomicLong(0)
    private val inFlight = new AtomicReference[AccessRecord](null)
    @volatile private var shutdownDeadlineNanos: Long = Long.MaxValue
    @volatile private var flushDone = false
    private val lastQueueWarnMs = new AtomicLong(0)

    // ------------------------------------------------------------------
    // State and test seams
    // ------------------------------------------------------------------

    /** Set by [[start]] once the collection and its indexes exist. */
    @volatile private[datris] var active: Boolean = false

    /** Test seam: the collection for a table name; null = the Mongo config store. */
    @volatile private[datris] var collectionOverride: String => MongoCollection[Document] = null

    /** Test sink, on the request thread; null = the bounded queue. Still gated by [[enabled]]. */
    @volatile private[datris] var sinkOverride: AccessRecord => Unit = null

    /** Test seam for the persist step of the writer; null = Mongo. A throw is a failed persist. */
    @volatile private[datris] var persistOverride: AccessRecord => Unit = null

    /** Test seam: when set, [[acceptingWrites]] answers it. */
    @volatile private[datris] var acceptingWritesOverride: java.lang.Boolean = null

    /** Test seam: fixed delay between strict retries; < 0 = the real backoff. */
    @volatile private[datris] var retryDelayMsOverride: Long = -1L

    /** Test seam: the per-statement time bound of a caller-SQL resolution
      * ([[SqlResolver]]), in ms; < 0 = the real bound. */
    @volatile private[datris] var sqlResolveTimeoutMsOverride: Long = -1L

    /** `useAccessLedger` on and [[start]] succeeded in this process. */
    def enabled: Boolean = {
        val v = DatrisEnvironment.values
        v != null && v.useAccessLedger && active
    }

    /** `accessLedger.strict` in effect (needs the ledger enabled). */
    def strict: Boolean = enabled && DatrisEnvironment.values.accessLedgerStrict

    /** False only under strict while the queue is at its high-water mark:
      * recorded routes are then refused. Always true otherwise. */
    def acceptingWrites: Boolean = {
        val o = acceptingWritesOverride
        if (o != null) o.booleanValue() else !strict || queue.hasRoom(Headroom + pendingSqlResolutions)
    }

    /** Caller-SQL reads whose record waits for its resolution
      * ([[AccessLedgerCall.readSql]]); under strict they count against the
      * queue's headroom, so each still finds room when it is delivered. */
    def pendingSqlResolutions: Int = {
        val r = resolverRef
        if (r == null) 0 else r.pending
    }

    /** The time bound of one caller-SQL resolution, in ms. */
    private[ledger] def sqlResolveTimeoutMs: Long = {
        val o = sqlResolveTimeoutMsOverride
        if (o >= 0) o else SqlResolveTimeoutMs
    }

    @volatile private var resolverRef: SqlResolver = null

    /** The caller-SQL resolver, created on first use (by [[start]] or by the
      * first caller-SQL read), so no thread starts in a process that never
      * starts the ledger. */
    private def sqlResolver(): SqlResolver = {
        val r = resolverRef
        if (r != null) r
        else
            synchronized {
                if (resolverRef == null) resolverRef = new SqlResolver(SqlParseThreads, SqlPendingCapacity, SqlParseStackBytes, "access-ledger-sql")
                resolverRef
            }
    }

    private val parserWarmed = new AtomicBoolean(false)

    /** Catalyst's first parse sets up its lexer and parser (about 250 ms):
      * done once, at start, on a parse thread, so the first caller-SQL read
      * is not timed against it and every class is initialised before any
      * caller statement reaches the parser. */
    private def warmSqlParser(): Unit =
        if (parserWarmed.compareAndSet(false, true)) {
            val ok = sqlResolver().runAndWait(() => { SqlTables.tablesRead("SELECT 1 FROM t"); () }, 30000L)
            if (!ok) {
                parserWarmed.set(false)
                logger.warn("Access ledger: the SQL parser did not warm up; caller SQL is still resolved on first use")
            }
        }

    def queueDepth: Int = queue.size
    def droppedCount: Long = dropped.get()
    def unrecordedCount: Long = unrecorded.get()

    // ------------------------------------------------------------------
    // Startup
    // ------------------------------------------------------------------

    /** Startup (StartupRunner): with `useAccessLedger` off, false and nothing
      * touched (no collection asked for). Otherwise the collection and its
      * indexes ([[ensureIndexes]]); on success the ledger is [[active]] and
      * the startup line says it is on and how to turn it off. Any failure is
      * a WARN and the ledger runs disabled. Never throws. */
    def start(): Boolean = {
        try {
            active = false
            val v = DatrisEnvironment.values
            if (v == null) {
                logger.warn("Access ledger not started: no environment")
                return false
            }
            if (!v.useAccessLedger) {
                logger.info(startupMessage(on = false, v.accessLedgerTableName, v.accessLedgerRetentionDays, v.accessLedgerStrict))
                return false
            }
            val table = v.accessLedgerTableName
            if (table == null) throw new IllegalStateException("no access ledger collection name")
            val coll = collectionFor(table)
            ensureIndexes(coll, v.accessLedgerRetentionDays)
            warmSqlParser()
            active = true
            logger.info(startupMessage(on = true, table, v.accessLedgerRetentionDays, v.accessLedgerStrict))
            true
        } catch {
            case NonFatal(e) =>
                active = false
                logger.warn(
                    "Access ledger could not create its collection or index and is DISABLED: reads are not recorded until the next start (" +
                        e.getClass.getSimpleName + ": " + String.valueOf(e.getMessage) + "). Startup continues."
                )
                false
        }
    }

    /** The startup line: whether reads are recorded, where, for how long, and
      * how to turn it off (on) or on (off). Pure. */
    def startupMessage(on: Boolean, table: String, retentionDays: Int, strictMode: Boolean): String =
        if (!on)
            "Access ledger off (USE_ACCESS_LEDGER=false): reads of pipeline data are not recorded. Remove USE_ACCESS_LEDGER=false from .env " +
                "and recreate datris (`docker compose up -d datris`) to turn it on."
        else
            "Access ledger on: every read of pipeline data is recorded in " + table + " (" +
                (if (retentionDays > 0) "records expire after " + retentionDays + " days" else "records never expire, ACCESS_LEDGER_RETENTION_DAYS=0") +
                ", " + (if (strictMode) "strict: a recorded read is refused with 503 rather than its record dropped" else "best effort") +
                "). To turn it off set USE_ACCESS_LEDGER=false in .env and recreate datris (`docker compose up -d datris`)."

    private def collectionFor(table: String): MongoCollection[Document] = {
        val o = collectionOverride
        if (o != null) o(table)
        else
            NoSQLDbUtil match {
                case m: MongoDBUtil => m.collection(table)
                case _ => throw new IllegalStateException("the access ledger requires the Mongo config store")
            }
    }

    /** The ledger's indexes: `tsDate` (a TTL index when `retentionDays` is
      * positive, a plain one at 0 = never expire; a changed value recreates
      * it), `actor.label`, `datasets.datasetId`, and the read side's filters
      * `pipeline`, `datasets.pipelines`, `keyOwner`, `keyTeam`. Only createIndex and
      * dropIndex. Throws on failure. */
    private[datris] def ensureIndexes(coll: MongoCollection[Document], retentionDays: Int): Unit = {
        coll.createIndex(new Document("actor.label", 1))
        coll.createIndex(new Document("datasets.datasetId", 1))
        // The read side's equality filters (plans/stories/access-ledger-api-mcp-ui.md).
        coll.createIndex(new Document("pipeline", 1))
        coll.createIndex(new Document("datasets.pipelines", 1))
        coll.createIndex(new Document("keyOwner", 1))
        coll.createIndex(new Document("keyTeam", 1))
        val opts =
            if (retentionDays > 0) new IndexOptions().expireAfter(retentionDays.toLong * 86400L, TimeUnit.SECONDS)
            else new IndexOptions()
        try coll.createIndex(new Document("tsDate", 1), opts)
        catch {
            case e: MongoCommandException if e.getErrorCode == 85 || e.getErrorCode == 86 =>
                // IndexOptionsConflict / IndexKeySpecsConflict: the retention changed.
                coll.dropIndex("tsDate_1")
                coll.createIndex(new Document("tsDate", 1), opts)
        }
    }

    // ------------------------------------------------------------------
    // Producers
    // ------------------------------------------------------------------

    /** The capability key of a route (`query:objectstore`, `search:vector`,
      * `metadata:read`); "" for an unmapped route. */
    private def capabilityKey(method: String, path: String): String =
        if (method == null || path == null) ""
        else
            CapabilityRoutes.lookup(method, path) match {
                case RouteCheck.Require(r, a) => r + ":" + a
                case any: RouteCheck.RequireAny => any.primary._1 + ":" + any.primary._2
                case _ => ""
            }

    private def header(request: HttpServletRequest, name: String, max: Int): Option[String] =
        Option(request.getHeader(name)).map(_.trim).filter(_.nonEmpty).map(_.take(max))

    /** One read of `access` on `request` that reached the store: `outcome`
      * `success`, or `failure` for the store's own failure. False when the
      * ledger is not [[enabled]] or the record was not taken; never throws. */
    def record(request: HttpServletRequest, access: ResolvedAccess, outcome: String, durationMs: Option[Long] = None): Boolean = {
        if (!enabled) return false
        try {
            if (request == null || access == null) return false
            submit(withAccess(capture(request, outcome, durationMs), access))
        } catch {
            case NonFatal(e) =>
                logger.warn("Access ledger record not taken: " + e.getClass.getSimpleName + ": " + String.valueOf(e.getMessage))
                false
        }
    }

    /** A caller-SQL read ([[AccessLedgerCall.readSql]]): the request's part of
      * the record is taken now, on the request thread; `resolve(sql)` runs
      * afterwards on a parse thread ([[SqlResolver]], bounded by
      * [[sqlResolveTimeoutMs]]) and its answer, with `rowCount` and the SQL's
      * fingerprint, completes the one record. Returns at once; false when the
      * ledger is not [[enabled]] or the record was not taken; never throws. */
    private[ledger] def recordSql(
        request: HttpServletRequest,
        sql: String,
        resolve: String => ResolvedAccess,
        rowCount: Option[Long],
        outcome: String,
        durationMs: Option[Long],
        fallback: ResolvedAccess = null
    ): Boolean = {
        if (!enabled) return false
        try {
            if (request == null || sql == null || resolve == null) return false
            val base = capture(request, outcome, durationMs)
            val fb = Option(fallback)
            // An answer without the route's pipeline (and catalog) takes them from the fallback.
            def withRoute(a: ResolvedAccess): ResolvedAccess = fb match {
                case Some(f) if a.pipeline.isEmpty && f.pipeline.isDefined => a.copy(pipeline = f.pipeline, catalog = a.catalog.orElse(f.catalog))
                case _ => a
            }
            // Over the parse cap the answer is known now: the record is taken
            // at once and the text (up to the routes' 1,000,000 characters)
            // is not held in the resolver's queue.
            if (sql.length > SqlTables.MaxLength) {
                val tooLong =
                    AccessLedgerRoutes.withFingerprint(withRoute(AccessLedgerRoutes.unresolved(reason = SqlTables.TooLong)), sql).copy(rowCount = rowCount)
                return submit(withAccess(base, tooLong))
            }
            val tenant = ai.datris.model.TenantContext.get()
            sqlResolver().submit(
                sql,
                resolve,
                sqlResolveTimeoutMs,
                tenant,
                a => {
                    val done = AccessLedgerRoutes.withFingerprint(withRoute(a), sql).copy(rowCount = rowCount)
                    try submit(withAccess(base, done))
                    catch {
                        case NonFatal(e) =>
                            logger.warn("Access ledger record not taken: " + e.getClass.getSimpleName + ": " + String.valueOf(e.getMessage))
                    }
                    ()
                }
            )
            true
        } catch {
            case NonFatal(e) =>
                logger.warn("Access ledger record not taken: " + e.getClass.getSimpleName + ": " + String.valueOf(e.getMessage))
                false
        }
    }

    /** The request's part of a record (who, which route, the identity
      * headers, the key's owner and team, the collection), read on the
      * request thread: a container may recycle the request once the response
      * is written. The access fields are filled by [[withAccess]]. */
    private def capture(request: HttpServletRequest, outcome: String, durationMs: Option[Long]): AccessRecord = {
        val method = RequestPaths.method(request)
        val path = RequestPaths.path(request)
        val actor = AuditActor.resolve(request)
        // Owner and team from the key as it is now (read time): only for
        // a key acting for itself, never lent to the Assistant's record.
        val key =
            if (actor != null && actor.actorType == "api-key") ai.datris.auth.ResolvedKeyAccess.fromRequest(request)
            else None
        AccessRecord(
            ts = Instant.now(),
            actor = actor,
            route = Seq(Option(method), Option(path)).flatten.mkString(" "),
            access = capabilityKey(method, path),
            accessType = AccessLedgerRoutes.Rows,
            datasets = Nil,
            outcome = Option(outcome).getOrElse("unknown"),
            agentSession = header(request, AuditActor.HeaderAgentSession, 64),
            reason = header(request, AuditActor.HeaderReason, 500),
            incident = AuditActor.incidentOf(request),
            durationMs = Option(durationMs).flatten,
            tableName = DatrisEnvironment.current.accessLedgerTableName,
            keyOwner = key.flatMap(_.owner),
            keyTeam = key.flatMap(_.team)
        )
    }

    private def withAccess(base: AccessRecord, access: ResolvedAccess): AccessRecord =
        base.copy(
            accessType = access.accessType,
            datasets = Option(access.datasets).getOrElse(Nil),
            pipeline = access.pipeline,
            catalog = access.catalog,
            unresolvedReason = access.unresolvedReason,
            rowCount = access.rowCount,
            sqlSha256 = access.sqlSha256,
            sqlLength = access.sqlLength
        )

    /** Enqueue a record. Never blocks in default mode; under strict it waits
      * (bounded) for room instead of evicting an older record. */
    private def submit(rec: AccessRecord): Boolean = {
        val sink = sinkOverride
        if (sink != null) {
            sink(rec)
            return true
        }
        if (flushDone) {
            markUnrecorded(rec, "submitted after the shutdown flush")
            return false
        }
        ensureWriter()
        if (strict) {
            val queued =
                try queue.offerBlocking(rec, StrictOfferTimeoutMs)
                catch {
                    case _: InterruptedException =>
                        Thread.currentThread().interrupt()
                        false
                }
            if (!queued) {
                markUnrecorded(rec, "access ledger queue full for " + StrictOfferTimeoutMs + "ms")
                return false
            }
        } else if (queue.offer(rec)) {
            dropped.incrementAndGet()
            Metrics.counter("datris_access_ledger_dropped_total").increment()
        }
        warnIfNearlyFull()
        true
    }

    /** A record that will never reach the store: counted and logged whole. */
    private def markUnrecorded(rec: AccessRecord, why: String): Unit = {
        unrecorded.incrementAndGet()
        Metrics.counter("datris_access_ledger_unrecorded_total").increment()
        try logger.error("access-ledger-unrecorded ({}) {}", why: Any, StructuredArguments.raw("accessLedger", rec.toJson.toString): Any)
        catch { case _: Exception => }
    }

    // ------------------------------------------------------------------
    // Writer
    // ------------------------------------------------------------------

    private def ensureWriter(): Unit = {
        if (writerStarted.compareAndSet(false, true)) {
            val t = new Thread(() => writerLoop(), WriterThreadName)
            t.setDaemon(true)
            t.start()
            Runtime.getRuntime.addShutdownHook(new Thread(() => jvmShutdownHook(), "access-ledger-flush"))
        }
    }

    private def writerLoop(): Unit = {
        while (true) {
            try {
                queue.poll(1000L).foreach { r =>
                    inFlight.set(r)
                    try write(r, Long.MaxValue, tracked = true)
                    finally inFlight.compareAndSet(r, null)
                }
            } catch {
                case _: InterruptedException => return
                case e: Throwable => logger.warn("Access ledger writer loop error (continuing): " + e.getMessage)
            }
        }
    }

    /** True once [[AccessLedgerLifecycle]] owns the shutdown flush. */
    @volatile private[datris] var lifecycleManaged = false

    private val flushed = new AtomicBoolean(false)

    /** Pending caller-SQL resolutions are delivered first (each within its
      * time bound), then the queue is flushed, then the resolver's threads
      * are stopped. */
    /** Delivers unresolved / `parse-timeout` for every caller-SQL resolution
      * still pending (the shutdown step; a seam for specs). */
    private[ledger] def expirePendingSql(): Unit = Option(resolverRef).foreach(_.expirePending())

    private[datris] def shutdownFlush(): Unit = {
        val r = resolverRef
        if (r != null)
            try {
                r.awaitIdle(math.min(sqlResolveTimeoutMs + 1000L, ShutdownFlushMs / 2))
                // Whatever is still pending is recorded now, unresolved /
                // parse-timeout, before the threads are stopped.
                r.expirePending()
            } catch { case _: Throwable => }
        try if (writerStarted.get() && flushed.compareAndSet(false, true)) flushOnShutdown(ShutdownFlushMs)
        finally
            if (r != null) {
                synchronized { if (resolverRef eq r) resolverRef = null }
                r.shutdownNow()
            }
    }

    private def jvmShutdownHook(): Unit = if (!lifecycleManaged) shutdownFlush()

    /** Bounded to `flushMs`: what is queued is written (each attempt time
      * limited); under strict what is left at the deadline is counted as
      * unrecorded. */
    private def flushOnShutdown(flushMs: Long): Unit = {
        var lost = 0
        try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(flushMs)
            shutdownDeadlineNanos = deadline
            val pending = queue.drain()
            flushDone = true
            val stragglers = queue.drain()
            (pending ++ stragglers).foreach(r =>
                try { if (!write(r, deadline, tracked = false)) lost += 1 }
                catch { case _: Throwable => lost += 1 }
            )
            if (strict) {
                while (inFlight.get() != null && System.nanoTime() < deadline) Thread.sleep(20)
                val left = inFlight.getAndSet(null)
                if (left != null) {
                    markUnrecorded(left, "still being written at shutdown")
                    lost += 1
                }
            }
        } catch {
            case _: Throwable =>
        } finally {
            if (lost > 0)
                try System.err.println("access-ledger-unrecorded total=" + unrecorded.get() + " at shutdown (" + lost + " not persisted by the shutdown flush)")
                catch { case _: Throwable => }
        }
    }

    private lazy val flushExecutor: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { (r: Runnable) =>
            val t = new Thread(r, "access-ledger-flush-persist")
            t.setDaemon(true)
            t
        }

    private def persistWithin(rec: AccessRecord, remainingNanos: Long): Unit = {
        val f = flushExecutor.submit(new java.util.concurrent.Callable[Unit] { def call(): Unit = persist(rec) })
        try f.get(math.max(0L, remainingNanos), TimeUnit.NANOSECONDS)
        catch {
            case _: java.util.concurrent.TimeoutException =>
                f.cancel(true)
                throw new java.util.concurrent.TimeoutException("config store did not answer before the shutdown deadline")
            case ee: java.util.concurrent.ExecutionException =>
                ee.getCause match {
                    case e: Exception => throw e
                    case t => throw new RuntimeException(t)
                }
        }
    }

    /** Persist one record; true when stored. Default: one attempt, a failure
      * is logged and the record skipped. Strict: the same record is retried
      * with backoff until it lands (the writer holds the queue's order
      * meanwhile); only the shutdown deadline stops it. */
    private def write(rec: AccessRecord, deadlineNanos: Long, tracked: Boolean): Boolean = {
        Metrics.counter("datris_access_ledger_records_total", "outcome", String.valueOf(rec.outcome)).increment()
        var attempt = 0
        var delayMs = RetryInitialMs
        while (true) {
            if (!tracked && System.nanoTime() >= deadlineNanos) {
                if (strict) markUnrecorded(rec, "shutdown flush deadline reached")
                else logger.warn("Access ledger record not persisted (" + rec.route + "): shutdown flush deadline reached")
                return false
            }
            try {
                if (tracked) persist(rec) else persistWithin(rec, deadlineNanos - System.nanoTime())
                if (attempt > 0) logger.info("Access ledger record persisted after " + attempt + " retr" + (if (attempt == 1) "y" else "ies"))
                return true
            } catch {
                case e: Exception if !strict =>
                    logger.warn("Access ledger record not persisted (" + rec.route + "): " + e.getMessage)
                    return false
                case e: Exception =>
                    attempt += 1
                    if (System.nanoTime() >= math.min(deadlineNanos, shutdownDeadlineNanos)) {
                        if (!tracked || inFlight.compareAndSet(rec, null)) markUnrecorded(rec, "not persisted before shutdown: " + e.getMessage)
                        return false
                    }
                    if (attempt == 1 || attempt % 20 == 0)
                        logger.warn(
                            "Access ledger record not persisted, ACCESS_LEDGER_STRICT is on, retrying (attempt " + attempt + ", queue depth " + queue
                                .size + "): " + e.getMessage
                        )
                    val fixed = retryDelayMsOverride
                    val sleepMs = if (fixed >= 0) fixed else delayMs
                    Thread.sleep(if (tracked) sleepMs else math.max(0L, math.min(sleepMs, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()))))
                    delayMs = math.min(delayMs * 2, RetryMaxMs)
            }
        }
        false
    }

    private def persist(rec: AccessRecord): Unit = {
        val o = persistOverride
        if (o != null) {
            o(rec)
            return
        }
        collectionFor(rec.tableName).insertOne(rec.toDocument)
    }

    // Registered once; micrometer warns on re-registration.
    private lazy val queueDepthGauge: AuditQueue[AccessRecord] =
        Metrics.gauge("datris_access_ledger_queue_depth", queue, (q: AuditQueue[AccessRecord]) => q.size.toDouble)

    private def warnIfNearlyFull(): Unit = {
        val depth = queueDepthGauge.size
        if (depth > QueueCapacity * WarnFraction) {
            val now = System.currentTimeMillis()
            val last = lastQueueWarnMs.get()
            if (now - last > 60000L && lastQueueWarnMs.compareAndSet(last, now))
                logger.warn(
                    if (strict)
                        "Access ledger queue is " + depth + "/" + QueueCapacity + " full: ACCESS_LEDGER_STRICT is on, recorded reads get 503 from " +
                            (QueueCapacity - Headroom) + " until the config store catches up"
                    else
                        "Access ledger queue is " + depth + "/" + QueueCapacity + " full: records will be dropped if the config store cannot keep up (dropped so far: " +
                            dropped.get() + ")"
                )
        }
    }
}
