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
  *     ago is found without re-reading on every read of an unknown name. */
final class PipelineListCache(
    read: String => Seq[PipelineConfig],
    ttlMs: Long = 60000L,
    refreshAfterMs: Long = 5000L,
    now: () => Long = () => System.currentTimeMillis()
) {

    private val entries = new ConcurrentHashMap[String, (Long, Seq[PipelineConfig])]()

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
        else
            try {
                val list = Option(read(table)).getOrElse(Nil).filter(_ != null)
                entries.put(key, (t, list))
                Right(list)
            } catch {
                case NonFatal(e) => Left(e.getClass.getSimpleName + ": " + String.valueOf(e.getMessage))
            }
    }
}
