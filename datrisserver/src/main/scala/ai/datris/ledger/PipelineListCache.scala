package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.PipelineConfig

import java.util.concurrent.{CompletableFuture, ConcurrentHashMap, TimeUnit, TimeoutException}
import scala.util.control.NonFatal

/** The pipeline config list the access ledger resolves datasets from, cached
  * per pipeline table for `ttlMs` (pipelines only: no taps, runs or graph).
  *
  *   - A read error is never cached as a list: with no list held within
  *     `ttlMs`, [[get]] answers Left (the record is then unresolved,
  *     `config-list-unreadable`) and the next read tries again; with one
  *     held, it is served and the next re-read waits `refreshAfterMs`.
  *   - A cached list that does not satisfy the caller (it does not name the
  *     pipeline, or no pipeline names the searched container) is re-read
  *     when it is older than `refreshAfterMs`, so a pipeline created a moment
  *     ago is found without re-reading on every read of an unknown name.
  *   - One read per table in flight at any time (single-flight, cold start
  *     and after [[invalidate]] included). While it runs, a caller with a
  *     list held (not invalidated) uses that list and does not wait; a caller
  *     with none held waits for the read's answer, and otherwise answers Left
  *     (unreadable). No lock is held across the read; a read older than
  *     `guardMs` no longer blocks a new one from starting.
  *   - Each table has a generation, bumped by [[invalidate]]. A read is
  *     stamped with the generation it started under, and is kept only if the
  *     table's generation is still that stamp when it is stored (checked
  *     inside the store, so an invalidation is never lost between the check
  *     and the store). If [[invalidate]] ran during the owner's read, the
  *     owner reads once more; if it ran again during that read, the answer
  *     goes to the owner (who arrived before both) but is not kept.
  *   - Nothing read before an invalidation reaches a caller that arrived
  *     after it: a waiter handed an answer stamped older than the generation
  *     it arrived under (and a caller that lost the race to own a read that
  *     had already finished) tries [[get]] once more, then answers Left.
  *   - Every wait, retry included, stays inside the caller's one `waitMs`
  *     (the call site's bound), measured from when it called [[get]]; a retry
  *     with no time left answers Left without reading. */
final class PipelineListCache(
    read: String => Seq[PipelineConfig],
    ttlMs: Long = 60000L,
    refreshAfterMs: Long = 5000L,
    now: () => Long = () => System.currentTimeMillis(),
    guardMs: Long = 30000L,
    await: (CompletableFuture[Either[String, Seq[PipelineConfig]]], Long) => Option[Either[String, Seq[PipelineConfig]]] =
        PipelineListCache.awaitFor,
    beforeKeep: String => Unit = _ => ()
) {

    private val entries = new ConcurrentHashMap[String, (Long, Seq[PipelineConfig])]()

    /** The read in flight per table: when it started, and its answer stamped
      * with the generation the answering read started under (set before the
      * answer completes, so a waiter that sees the answer sees the stamp). */
    private final class Flight(val startedAt: Long) {
        val answer = new CompletableFuture[Either[String, Seq[PipelineConfig]]]()
        @volatile var stamp: Long = Long.MinValue
    }
    private val flights = new ConcurrentHashMap[String, Flight]()

    /** When a re-read last failed with a list still held (review round 1,
      * finding 4): no re-read for an unsatisfied caller until `refreshAfterMs`
      * after it. */
    private val failedAt = new ConcurrentHashMap[String, java.lang.Long]()

    /** Every invalidation draws a number from `sequence`; a table's generation
      * is the number of its latest invalidation (0 before any). Per table, so
      * a change to one table never makes another table's caller retry. */
    private val sequence = new java.util.concurrent.atomic.AtomicLong(0L)
    private val generations = new ConcurrentHashMap[String, java.lang.Long]()

    /** Drawn from `sequence` by [[clear]]: every table's generation is at
      * least this, so a read in flight across a clear is never kept (a clear
      * never hands back a generation value already used). */
    @volatile private var clearedUnder = 0L
    private val clears = new java.util.concurrent.atomic.AtomicLong(0L)

    private def generationOf(key: String): Long = {
        val g = generations.get(key)
        math.max(clearedUnder, if (g == null) 0L else g.longValue)
    }

    /** How many tables have a list held, a failed re-read noted or a read in flight (for the specs' leak guard). */
    def size: Int = entries.size + failedAt.size + flights.size

    def clear(): Unit = {
        entries.clear()
        failedAt.clear()
        flights.clear()
        clears.incrementAndGet()
        clearedUnder = sequence.incrementAndGet()
        generations.clear()
    }

    /** How many invalidations this cache has seen, all tables (for the specs' runtime guard). */
    def invalidations: Long = sequence.get() - clears.get()

    /** Drops the list held for `table` (a config was saved or deleted through
      * this server); a read in flight when this is called is not kept, and
      * its owner reads once more. Cheap; never reads. The generation moves
      * before the entry is dropped, so a store racing this either sees the
      * new generation and keeps nothing, or lands first and is dropped here. */
    def invalidate(table: String): Unit = {
        val key = String.valueOf(table)
        val g = sequence.incrementAndGet()
        generations.merge(key, g, (a, b) => if (a.longValue >= b.longValue) a else b)
        entries.remove(key)
        failedAt.remove(key)
    }

    /** The list held for `table` when it is younger than `ttlMs`; never reads
      * the store (a caller that must not wait on one, such as a record's
      * fallback built on the request thread). */
    def peek(table: String): Option[Seq[PipelineConfig]] = {
        val cached = entries.get(String.valueOf(table))
        if (cached != null && now() - cached._1 < ttlMs) Some(cached._2) else None
    }

    def get(table: String, satisfied: Seq[PipelineConfig] => Boolean): Either[String, Seq[PipelineConfig]] =
        get(table, satisfied, PipelineListCache.DefaultWaitMs)

    /** The list for `table`, as the class doc says; `waitMs` bounds all of
      * this caller's waiting for another caller's read when no list is held. */
    def get(table: String, satisfied: Seq[PipelineConfig] => Boolean, waitMs: Long): Either[String, Seq[PipelineConfig]] = {
        val key = String.valueOf(table)
        val arrivedUnder = generationOf(key)
        val deadline = System.nanoTime() + math.max(0L, waitMs) * 1000000L
        attempt(key, table, satisfied, arrivedUnder, waitMs, deadline, retried = false)
    }

    private def attempt(
        key: String,
        table: String,
        satisfied: Seq[PipelineConfig] => Boolean,
        arrivedUnder: Long,
        waitMs: Long,
        deadline: Long,
        retried: Boolean
    ): Either[String, Seq[PipelineConfig]] = {
        val t = now()
        val cached = entries.get(key)
        val usable = cached != null && t - cached._1 < ttlMs && {
            val ok =
                try satisfied(cached._2)
                catch { case NonFatal(_) => false }
            ok || t - cached._1 < refreshAfterMs || Option(failedAt.get(key)).exists(f => t - f < refreshAfterMs)
        }
        if (usable) return Right(cached._2)
        // The first wait gets the whole bound; a retry gets what is left of it.
        def remainingMs: Long =
            if (!retried) math.max(0L, waitMs)
            else math.max(0L, (deadline - System.nanoTime() + 999999L) / 1000000L)
        // Once more, inside the same bound; with none left (or after one retry), unreadable.
        def retry(): Either[String, Seq[PipelineConfig]] =
            if (!retried && remainingMs > 0L) attempt(key, table, satisfied, arrivedUnder, waitMs, deadline, retried = true)
            else Left(PipelineListCache.WaitedOut)
        def waitFor(f: Flight): Either[String, Seq[PipelineConfig]] =
            await(f.answer, remainingMs) match {
                case None => Left(PipelineListCache.WaitedOut)
                // Read before an invalidation this caller arrived after: never served.
                case Some(Right(_)) if f.stamp < arrivedUnder => retry()
                case Some(answer) => answer
            }
        val inFlight = flights.get(key)
        // A list still held (not invalidated meanwhile) is used without waiting.
        def held: Option[Seq[PipelineConfig]] = Option(entries.get(key)).map(_._2)
        // A finished flight (answered, not yet removed) is no live flight: this caller owns the next read.
        if (inFlight != null && !inFlight.answer.isDone && t - inFlight.startedAt < guardMs) {
            held.map(Right(_)).getOrElse(waitFor(inFlight))
        } else {
            val mine = new Flight(t)
            val owns = if (inFlight == null) flights.putIfAbsent(key, mine) == null else flights.replace(key, inFlight, mine)
            if (!owns) {
                val other = flights.get(key)
                held.map(Right(_)).getOrElse {
                    // The read that won already finished: its answer is gone, so look again.
                    if (other == null) retry()
                    else waitFor(other)
                }
            } else {
                val startedUnder = generationOf(key)
                mine.stamp = startedUnder
                // Removed and completed whatever happens, a fatal throwable included:
                // waiters then get unreadable, never a hang until their bound. Removed
                // first, so a caller arriving after the answer never meets this flight.
                var answer: Either[String, Seq[PipelineConfig]] = Left(PipelineListCache.ReadAbandoned)
                try {
                    answer =
                        try {
                            val (list, stamp) = readOwned(key, table, t, startedUnder)
                            mine.stamp = stamp
                            Right(list)
                        } catch {
                            // A list still within its TTL is served when a re-read fails, and the
                            // next re-read waits `refreshAfterMs` (not one per record while the store is down).
                            case NonFatal(_) if cached != null && t - cached._1 < ttlMs && entries.get(key) != null && generationOf(key) == startedUnder =>
                                failedAt.put(key, t)
                                // Held when this owner arrived: valid as of that generation, no later.
                                mine.stamp = arrivedUnder
                                Right(cached._2)
                            case NonFatal(e) => Left(e.getClass.getSimpleName + ": " + String.valueOf(e.getMessage))
                        }
                } finally {
                    try flights.remove(key, mine)
                    finally mine.answer.complete(answer)
                }
                answer
            }
        }
    }

    /** The owner's read, and the generation it started under: kept when the
      * table's generation is still that one when it is stored; read once more
      * when an invalidation ran during it; that second answer is kept only on
      * the same condition. */
    private def readOwned(key: String, table: String, t: Long, startedUnder: Long): (Seq[PipelineConfig], Long) = {
        def once(): Seq[PipelineConfig] = Option(read(table)).getOrElse(Nil).filter(_ != null)
        val first = once()
        // Each read is stamped with when it started, so a read finishing late
        // (one past `guardMs`) never replaces a list read after it began.
        val (list, g, at) =
            if (generationOf(key) == startedUnder) (first, startedUnder, t)
            else {
                val at2 = now()
                val g2 = generationOf(key)
                (once(), g2, at2)
            }
        beforeKeep(table)
        // The keep decision uses the generation the read started under, made
        // inside the store: an invalidation either precedes it (nothing kept)
        // or follows it (and drops what was kept).
        var kept = false
        entries.compute(
            key,
            (_, current) =>
                if (generationOf(key) != g) current
                else if (current != null && current._1 > at) current
                else { kept = true; (at, list) }
        )
        if (kept) failedAt.remove(key)
        (list, g)
    }
}

object PipelineListCache {

    /** A caller's wait for another caller's read ran out, or the only answer
      * it could get was read before an invalidation it arrived after. */
    val WaitedOut: String = "a pipeline list read is in flight"

    /** The answer waiters get when the owner's read ended in a fatal throwable. */
    val ReadAbandoned: String = "a pipeline list read was abandoned"

    /** The bound when a caller gives none. */
    val DefaultWaitMs: Long = 2000L

    private[ledger] def awaitFor(
        f: CompletableFuture[Either[String, Seq[PipelineConfig]]],
        waitMs: Long
    ): Option[Either[String, Seq[PipelineConfig]]] =
        try Some(f.get(math.max(0L, waitMs), TimeUnit.MILLISECONDS))
        catch {
            case _: TimeoutException => None
            case _: InterruptedException => Thread.currentThread().interrupt(); None
            case NonFatal(_) => None
        }
}
