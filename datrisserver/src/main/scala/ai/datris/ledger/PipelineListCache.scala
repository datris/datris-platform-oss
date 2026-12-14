package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.PipelineConfig

import java.util.concurrent.ConcurrentHashMap
import scala.util.control.NonFatal

/** The pipeline config list the access ledger resolves datasets from, cached
  * per pipeline table for `ttlMs` (pipelines only: no taps, runs or graph).
  *
  *   - A read error is never cached: [[get]] answers Left (the record is then
  *     unresolved, `config-list-unreadable`) and the next read tries again.
  *   - A cached list that does not satisfy the caller (it does not name the
  *     pipeline, or no pipeline names the searched container) is re-read
  *     when it is older than `refreshAfterMs`, so a pipeline created a moment
  *     ago is found without re-reading on every read of an unknown name.
  *   - One re-read per table at a time: while one is in flight, other reads
  *     use the list already held (nobody waits on it; with no list held yet
  *     each read reads), and an older read finishing late never replaces a
  *     newer list. */
final class PipelineListCache(
    read: String => Seq[PipelineConfig],
    ttlMs: Long = 60000L,
    refreshAfterMs: Long = 5000L,
    now: () => Long = () => System.currentTimeMillis()
) {

    private val entries = new ConcurrentHashMap[String, (Long, Seq[PipelineConfig])]()
    private val refreshing = ConcurrentHashMap.newKeySet[String]()

    /** How many tables have a list held (for the specs' leak guard). */
    def size: Int = entries.size

    def clear(): Unit = entries.clear()

    /** The list held for `table` when it is younger than `ttlMs`; never reads
      * the store (a caller that must not wait on one, such as a record's
      * fallback built on the request thread). */
    def peek(table: String): Option[Seq[PipelineConfig]] = {
        val cached = entries.get(String.valueOf(table))
        if (cached != null && now() - cached._1 < ttlMs) Some(cached._2) else None
    }

    def get(table: String, satisfied: Seq[PipelineConfig] => Boolean): Either[String, Seq[PipelineConfig]] = {
        val key = String.valueOf(table)
        val t = now()
        val cached = entries.get(key)
        val usable = cached != null && t - cached._1 < ttlMs && {
            val ok =
                try satisfied(cached._2)
                catch { case NonFatal(_) => false }
            ok || t - cached._1 < refreshAfterMs
        }
        if (usable) Right(cached._2)
        else {
            val owns = refreshing.add(key)
            if (!owns && cached != null) Right(cached._2)
            else
                try {
                    val list = Option(read(table)).getOrElse(Nil).filter(_ != null)
                    entries.merge(key, (t, list), (held, fresh) => if (held._1 > fresh._1) held else fresh)
                    Right(list)
                } catch {
                    case NonFatal(e) => Left(e.getClass.getSimpleName + ": " + String.valueOf(e.getMessage))
                } finally if (owns) refreshing.remove(key)
        }
    }
}
