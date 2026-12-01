package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.gson.Gson
import ai.datris.model.{DatrisEnvironment, TapConfig}
import org.slf4j.{Logger, LoggerFactory}

/** One row per tap in `{env}-tap-state`.
  *
  * @param name         tap name (row key)
  * @param state        the opaque state blob the tap's script emitted, as raw JSON.
  *                     The platform stores, injects, and displays it — never interprets it.
  * @param updatedAt    platform-format timestamp of the committing run/edit
  * @param updatedBy    what wrote it: the committing run's time key, or "manual" for
  *                     API/MCP/UI overrides
  */
case class TapState(
    name: String,
    state: String,
    updatedAt: String = null,
    updatedBy: String = null
)

object TapStateIO {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    def read(tapName: String): TapState = {
        val json = NoSQLDbUtil.getItemJSON(DatrisEnvironment.current.tapStateTableName, "name", tapName, "value").orNull
        if (json != null) new Gson().fromJson(json, classOf[TapState]) else null
    }

    /** Just the state blob (raw JSON) for env-var injection; null when none exists. */
    def readStateJson(tapName: String): String = {
        val row = read(tapName)
        if (row != null) row.state else null
    }

    /** Blind put of the row, under the tap's lock (TapConfigIO.withTapLock). */
    def write(tapState: TapState): Unit =
        TapConfigIO.withTapLock(tapState.name) {
            val gson = new Gson
            NoSQLDbUtil.putItemJSON(DatrisEnvironment.current.tapStateTableName, "name", tapState.name, "value", gson.toJson(tapState))
        }

    def delete(tapName: String): Unit =
        TapConfigIO.withTapLock(tapName) {
            NoSQLDbUtil.deleteItemJSON(DatrisEnvironment.current.tapStateTableName, "name", tapName)
        }

    /** A run's cursor commit (Decision 6 of plans/stories/tap-writes-serialised.md).
      * Under the tap's lock: `next` is written (`writeRow`) and true answered
      * only when the stored row is the one `expected` describes (equal
      * `updatedAt` and `updatedBy`; `expected` null = no row stored) AND the
      * stored tap is still the same tap as `tap` (TapConfigIO.sameTap).
      * Otherwise nothing is written, one INFO line naming the tap says why,
      * and false is answered: a manual reset or edit, another run's commit or
      * a delete made while the run held its state is kept. */
    def commitIfUnchanged(
        expected: TapState,
        next: TapState,
        tap: TapConfig,
        readRow: String => TapState = n => TapStateIO.read(n),
        writeRow: TapState => Unit = s => TapStateIO.write(s),
        readTap: String => TapConfig = n => TapConfigIO.read(DatrisEnvironment.current.tapTableName, n)
    ): Boolean =
        TapConfigIO.withTapLock(next.name) {
            def mark(r: TapState): Option[(String, String)] = Option(r).map(x => (x.updatedAt, x.updatedBy))
            val liveTap = readTap(next.name)
            if (liveTap == null || !TapConfigIO.sameTap(tap, liveTap)) {
                logger.info(
                    "Tap '" + next.name + "': incremental state not committed: the tap was deleted" +
                        (if (liveTap == null) "" else " and created again") + " while it ran"
                )
                false
            } else if (mark(readRow(next.name)) != mark(expected)) {
                logger.info(
                    "Tap '" + next.name + "': incremental state not committed: the state was changed while the tap ran " +
                        "(a manual edit or reset, or another run's commit); the stored state is kept"
                )
                false
            } else {
                writeRow(next)
                true
            }
        }
}
