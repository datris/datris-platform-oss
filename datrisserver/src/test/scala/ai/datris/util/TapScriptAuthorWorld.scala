package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisEnvironment, EntityVersion, TapConfig}
import com.google.gson.Gson

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

/** Story plans/stories/tap-script-author-field.md: one tap store and one
  * version store behind the REAL [[TapConfigIO.writeVersionedWith]] (so the
  * story's `TapScriptAuthor.settle` runs on every versioned write, as in
  * production), with the kept-version cap applied after each write as
  * `TapConfigIO.writeVersioned` does (`versionCap`, 50 by default). The
  * version store counts every read the v1.65.0 fallback
  * ([[TapLastEditor.Lookup]]) makes. */
class TapScriptAuthorWorld {

    private val gson = new Gson

    val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap.empty
    val versions: mutable.Buffer[EntityVersion] = mutable.Buffer.empty
    val tapWrites = new AtomicInteger(0)
    val headReads = new AtomicInteger(0)
    val listReads = new AtomicInteger(0)

    def versionReads: Int = headReads.get + listReads.get

    def tap(n: String): TapConfig = taps.synchronized(taps.get(n).orNull)

    def put(t: TapConfig): TapConfig = { taps.synchronized(taps(t.name) = t); t }

    def versionsOf(n: String): List[EntityVersion] = versions.synchronized(versions.filter(_.entityName == n).sortBy(_.version).toList)

    private def cap: Int = scala.util.Try(DatrisEnvironment.current.versionCap).toOption.getOrElse(50)

    /** A versioned write through the real writer, `afterWrite` pruning to the cap. */
    def versioned(t: TapConfig, note: String, actor: String): TapConfig =
        TapConfigIO.writeVersionedWith(
            t,
            note,
            actor,
            readTap = n => tap(n),
            write = w => { tapWrites.incrementAndGet(); put(w); () },
            latestVersion = n => versionsOf(n).lastOption.map(_.version).getOrElse(0),
            append = v => versions.synchronized { versions += v; () },
            afterWrite = n =>
                versions.synchronized {
                    val mine = versionsOf(n)
                    if (cap > 0 && mine.size > cap) {
                        val drop = mine.take(mine.size - cap).map(_.version).toSet
                        versions --= versions.filter(v => v.entityName == n && drop(v.version))
                    }
                    ()
                }
        )

    /** The (author, kind) pair a tap carries. */
    def pair(n: String): (String, String) = Option(tap(n)).map(t => (t.scriptAuthor, t.scriptAuthorKind)).orNull

    private def snapshot(v: EntityVersion): TapLastEditor.Snapshot =
        TapLastEditor.Snapshot(
            v.version,
            v.createdAt,
            v.createdBy,
            v.changeNote,
            scala.util.Try(gson.fromJson(v.config, classOf[TapConfig])).toOption.orNull
        )

    /** The version store as the v1.65.0 lookup reads it, counting reads. */
    val store: TapLastEditor.Store = new TapLastEditor.Store {
        def head(tapName: String): Option[TapLastEditor.Head] = {
            headReads.incrementAndGet()
            versionsOf(tapName).lastOption.map(v => snapshot(v).head)
        }
        def newest(tapName: String, limit: Int): List[TapLastEditor.Snapshot] = {
            listReads.incrementAndGet()
            versionsOf(tapName).reverse.take(limit).map(snapshot)
        }
    }

    /** v1.65.0's derivation over this world (the fallback). */
    lazy val fallback: TapLastEditor.Lookup = new TapLastEditor.Lookup(store)

    /** The story's lookup: the recorded pair, else [[fallback]]. */
    lazy val lookup: TapScriptAuthor.Lookup = new TapScriptAuthor.Lookup(fallback)
}
