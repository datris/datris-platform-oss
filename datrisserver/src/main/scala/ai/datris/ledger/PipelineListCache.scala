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
  *     with none held waits for the read's answer, at most its `waitMs`
  *     (the call site's bound), and otherwise answers Left (unreadable). No
  *     lock is held across the read; a read older than `guardMs` no longer
  *     blocks a new one from starting.
  *   - If [[invalidate]] ran while the read was in flight, the owner reads
  *     once more; if it ran again during that read, the answer goes to the
  *     waiters but is not kept. So a burst of config writes costs back-to-back
  *     single reads, never parallel ones, and nothing read before an
  *     invalidation is kept. */
final class PipelineListCache(
    read: String => Seq[PipelineConfig],
    ttlMs: Long = 60000L,
    refreshAfterMs: Long = 5000L,
    now: () => Long = () => System.currentTimeMillis(),
    guardMs: Long = 30000L,
    await: (CompletableFuture[Either[String, Seq[PipelineConfig]]], Long) => Option[Either[String, Seq[PipelineConfig]]] =
        PipelineListCache.awaitFor
) {

    private val entries = new ConcurrentHashMap[String, (Long, Seq[PipelineConfig])]()

    /** The read in flight per table: when it started, and its answer. */
    private final class Flight(val startedAt: Long) {
        val answer = new CompletableFuture[Either[String, Seq[PipelineConfig]]]()
    }
    private val flights = new ConcurrentHashMap[String, Flight]()

    /** When a re-read last failed with a list still held (review round 1,
      * finding 4): no re-read for an unsatisfied caller until `refreshAfterMs`
      * after it. */
    private val failedAt = new ConcurrentHashMap[String, java.lang.Long]()

    /** How many tables have a list held, a failed re-read noted or a read in flight (for the specs' leak guard). */
    def size: Int = entries.size + failedAt.size + flights.size

    def clear(): Unit = {
        entries.clear()
        failedAt.clear()
        flights.clear()
    }

    /** Bumped by [[invalidate]]: a read that started before it is not kept. */
    private val generation = new java.util.concurrent.atomic.AtomicLong(0L)

    /** How many invalidations this cache has seen (for the specs' runtime guard). */
    def invalidations: Long = generation.get()

    /** Drops the list held for `table` (a config was saved or deleted through
      * this server); a read in flight when this is called reads once more.
      * Cheap; never reads. */
    def invalidate(table: String): Unit = {
        val key = String.valueOf(table)
        generation.incrementAndGet()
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

    /** The list for `table`, as the class doc says; `waitMs` bounds a wait for
      * another caller's read when no list is held. */
    def get(table: String, satisfied: Seq[PipelineConfig] => Boolean, waitMs: Long): Either[String, Seq[PipelineConfig]] = {
        val key = String.valueOf(table)
        val t = now()
        val cached = entries.get(key)
        val usable = cached != null && t - cached._1 < ttlMs && {
            val ok =
                try satisfied(cached._2)
                catch { case NonFatal(_) => false }
            ok || t - cached._1 < refreshAfterMs || Option(failedAt.get(key)).exists(f => t - f < refreshAfterMs)
        }
        if (usable) return Right(cached._2)
        val inFlight = flights.get(key)
        // A list still held (not invalidated meanwhile) is used without waiting.
        def held: Option[Seq[PipelineConfig]] = Option(entries.get(key)).map(_._2)
        if (inFlight != null && t - inFlight.startedAt < guardMs) {
            held.map(Right(_)).getOrElse(await(inFlight.answer, waitMs).getOrElse(Left(PipelineListCache.WaitedOut)))
        } else {
            val mine = new Flight(t)
            val owns = if (inFlight == null) flights.putIfAbsent(key, mine) == null else flights.replace(key, inFlight, mine)
            if (!owns) {
                val other = flights.get(key)
                held.map(Right(_)).getOrElse {
                    if (other == null) Left(PipelineListCache.WaitedOut)
                    else await(other.answer, waitMs).getOrElse(Left(PipelineListCache.WaitedOut))
                }
            } else {
                val answer =
                    try Right(readOwned(key, table, t))
                    catch {
                        // A list still within its TTL is served when a re-read fails, and the
                        // next re-read waits `refreshAfterMs` (not one per record while the store is down).
                        case NonFatal(_) if cached != null && t - cached._1 < ttlMs && entries.get(key) != null =>
                            failedAt.put(key, t)
                            Right(cached._2)
                        case NonFatal(e) => Left(e.getClass.getSimpleName + ": " + String.valueOf(e.getMessage))
                    }
                try mine.answer.complete(answer)
                finally flights.remove(key, mine)
                answer
            }
        }
    }

    /** The owner's read: kept when no invalidation ran during it; read once
      * more when one did; that second answer is kept only if no further
      * invalidation ran during it. */
    private def readOwned(key: String, table: String, t: Long): Seq[PipelineConfig] = {
        // Each read is stamped with when it started, so a read finishing late
        // (one past `guardMs`) never replaces a list read after it began.
        def once(startedAt: Long): (Seq[PipelineConfig], Boolean, Long) = {
            val g = generation.get()
            val list = Option(read(table)).getOrElse(Nil).filter(_ != null)
            (list, generation.get() == g, startedAt)
        }
        val (first, stable, firstAt) = once(t)
        val (list, keep, at) = if (stable) (first, true, firstAt) else once(now())
        if (keep) {
            val g = generation.get()
            entries.merge(key, (at, list), (held, fresh) => if (held._1 > fresh._1) held else fresh)
            failedAt.remove(key)
            // A change between the check and the merge drops what was just kept.
            if (generation.get() != g) entries.remove(key)
        }
        list
    }
}

object PipelineListCache {

    /** A caller's wait for another caller's read ran out (or the read was abandoned). */
    val WaitedOut: String = "a pipeline list read is in flight"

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
