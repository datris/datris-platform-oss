package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisEnvironment, TenantContext}
import org.slf4j.{Logger, LoggerFactory}

import java.util.concurrent._
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.util.control.NonFatal

/** Runs caller-SQL resolutions off the request thread
  * (plans/stories/access-ledger-sql-tables.md, Decision 3) and delivers
  * exactly one answer per resolution:
  *   - the resolver's own answer, when it comes within `timeoutMs` of the
  *     hand-off;
  *   - unresolved / `parse-timeout` at `timeoutMs` otherwise (the late answer
  *     is discarded: the parse cannot be interrupted, it runs out on its
  *     thread);
  *   - unresolved / `parse-busy` at once when every parse thread is busy and
  *     the pending queue is full (never blocks, never drops);
  *   - unresolved / `resolve-failed: <exception class>` when the resolver
  *     throws anything (a StackOverflowError included).
  *
  * `threads` parse threads (daemon, a large stack so ordinary SQL never
  * overflows Catalyst's recursive descent) over a bounded queue, and one
  * daemon timer thread for the time bound. Nothing here throws to the
  * caller, and no Throwable from a resolver or a delivery stops a thread. */
private[ledger] final class SqlResolver(threads: Int, queueCapacity: Int, stackBytes: Long, namePrefix: String) {

    private val logger: Logger = LoggerFactory.getLogger(classOf[SqlResolver])

    private val parseCount = new AtomicInteger(0)

    private val pool = new ThreadPoolExecutor(
        threads,
        threads,
        0L,
        TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue[Runnable](queueCapacity),
        (r: Runnable) => {
            val t = new Thread(null, r, namePrefix + "-parse-" + parseCount.incrementAndGet(), stackBytes)
            t.setDaemon(true)
            t
        },
        new ThreadPoolExecutor.AbortPolicy()
    )

    private val timer = {
        val t = new ScheduledThreadPoolExecutor(
            1,
            (r: Runnable) => {
                val th = new Thread(r, namePrefix + "-timer")
                th.setDaemon(true)
                th
            }
        )
        t.setRemoveOnCancelPolicy(true)
        t
    }

    private val pendingCount = new AtomicInteger(0)

    /** The delivery of each pending resolution, keyed by itself: fired with
      * `parse-timeout` by [[expirePending]]. */
    private val inflight = ConcurrentHashMap.newKeySet[Runnable]()

    /** Resolutions handed over and not yet delivered. */
    def pending: Int = pendingCount.get()

    private def unresolved(reason: String): ResolvedAccess = AccessLedgerRoutes.unresolved(reason = reason)

    /** Hands `resolve(sql)` to a parse thread (with `tenant` as its tenant
      * context) and `deliver`s one answer, as the class doc says. Returns at
      * once; never throws. */
    def submit(
        sql: String,
        resolve: String => ResolvedAccess,
        timeoutMs: Long,
        tenant: Option[DatrisEnvironment],
        deliver: ResolvedAccess => Unit
    ): Unit = {
        val claimed = new AtomicBoolean(false)
        val timeout = new AtomicReference[ScheduledFuture[_]](null)
        val queued = new AtomicReference[Runnable](null)
        pendingCount.incrementAndGet()

        def once(answer: => ResolvedAccess): Unit =
            if (claimed.compareAndSet(false, true))
                try {
                    val f = timeout.getAndSet(null)
                    if (f != null) f.cancel(false)
                    // A task still waiting for a parse thread leaves the queue
                    // (and lets go of its SQL) now.
                    val t = queued.getAndSet(null)
                    if (t != null) pool.remove(t)
                    val a =
                        try answer
                        catch { case t: Throwable => unresolved(AccessLedgerRoutes.ResolveFailed + ": " + t.getClass.getSimpleName) }
                    deliver(a)
                } catch {
                    case t: Throwable => logger.warn("Access ledger SQL resolution not delivered: " + t.getClass.getSimpleName)
                } finally {
                    inflight.remove(expire)
                    pendingCount.decrementAndGet()
                }

        lazy val expire: Runnable = () => once(unresolved(AccessLedgerRoutes.ParseTimeout))

        val task: Runnable = () => {
            queued.set(null)
            if (!claimed.get()) {
                val answer =
                    try {
                        tenant match {
                            case Some(e) => TenantContext.set(e)
                            case None => TenantContext.clear()
                        }
                        Option(resolve(sql)).getOrElse(unresolved(AccessLedgerRoutes.ResolveFailed))
                    } catch {
                        case t: Throwable => unresolved(AccessLedgerRoutes.ResolveFailed + ": " + t.getClass.getSimpleName)
                    } finally TenantContext.clear()
                once(answer)
            }
        }

        try {
            inflight.add(expire)
            timeout.set(timer.schedule(expire, math.max(0L, timeoutMs), TimeUnit.MILLISECONDS))
            // A resolution delivered before the timer was set must not leave it scheduled.
            if (claimed.get()) Option(timeout.getAndSet(null)).foreach(_.cancel(false))
            queued.set(task)
            pool.execute(task)
        } catch {
            case _: RejectedExecutionException => once(unresolved(AccessLedgerRoutes.ParseBusy))
            case NonFatal(e) => once(unresolved(AccessLedgerRoutes.ResolveFailed + ": " + e.getClass.getSimpleName))
        }
    }

    /** Runs `f` on a parse thread and waits up to `waitMs` for it; false when
      * it did not finish in time or threw. */
    def runAndWait(f: () => Unit, waitMs: Long): Boolean =
        try {
            pool.submit((() => f()): Runnable).get(waitMs, TimeUnit.MILLISECONDS)
            true
        } catch { case _: Throwable => false }

    /** Waits up to `waitMs` for every pending resolution to be delivered. */
    def awaitIdle(waitMs: Long): Boolean = {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
        while (pendingCount.get() > 0 && System.nanoTime() < deadline) Thread.sleep(10)
        pendingCount.get() == 0
    }

    /** Delivers unresolved / `parse-timeout` for every resolution still
      * pending (shutdown: nothing handed over is lost without a record). */
    def expirePending(): Unit = {
        val it = inflight.iterator()
        val all = Seq.newBuilder[Runnable]
        while (it.hasNext) all += it.next()
        all.result().foreach(r =>
            try r.run()
            catch { case _: Throwable => }
        )
    }

    def shutdownNow(): Unit = {
        try timer.shutdownNow()
        catch { case _: Throwable => }
        try pool.shutdownNow()
        catch { case _: Throwable => }
    }
}
