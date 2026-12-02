package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.TapPrincipal
import ai.datris.model.{DatrisEnvironment, ResolvedKey, TapConfig, User}
import com.google.gson.{Gson, JsonParser}

import java.util.concurrent.ConcurrentHashMap

/** Who last changed a tap's SCRIPT: the "last editor" a tap's unattended
  * callback reads are held to ([[TapRunner.heldTo]]) and the `tap.owner_scope`
  * doctor row reports ([[TapOwnerScopeScan]]). Owner ruling (2026-12-01) and
  * lead ruling 1 on the whole-branch review of
  * plans/stories/tap-runs-hold-owner-scope-enforced.md:
  *
  *  - the last editor is the author of the newest tap version in which the
  *    executed code changed compared with the version before it: the script
  *    kind, the HTTP endpoint, the storage, the stored object, the repository
  *    path, the commit, or the package list the runner installs
  *    ([[scriptChanged]]). A catalog move, an enable or disable, a cron, target,
  *    secret, tag or description edit changes no code; a drift pull (a new
  *    commit) and an explicit take-over (`takeOverScript`: the same bytes as
  *    a new object) do;
  *  - a storage move of the same bytes (the server's own note
  *    [[StorageMoveNotePrefix]] on a version whose storage changed) is not a
  *    script change; a save cannot carry that note ([[userNote]]);
  *  - versions authored by platform identities ([[PlatformAuthors]]: the
  *    recovery agent, `ui`, `system`, `agent`, `anonymous`) are skipped, so an
  *    automatic fix cannot widen what a tap may read;
  *  - the first stored version counts only when it is the tap's version 1
  *    (its creation); an older history that was pruned does not establish
  *    an author;
  *  - an explicit take-over ([[TakeOverNote]]: a version of the unchanged
  *    tap, server-only note) counts as a script change by its author;
  *  - at most [[Window]] versions are examined. When they reach version 1
  *    and none qualifies (the script dates from a platform creation or
  *    backfill), there is no last script editor. When the history in view is
  *    incomplete (the window ends before version 1, or older versions were
  *    pruned) and none qualifies, the run is held to EVERY distinct
  *    non-platform author examined.
  *
  * Cost: each lookup reads the newest version (one document, three fields),
  * as the run did before; the history (at most `Window + 1` documents) is read
  * only when the newest version differs from the one the cached answer was
  * computed on. A store failure throws (never "no last editor"). */
object TapLastEditor {

    private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

    /** How many versions are examined at most. */
    val Window: Int = 25

    /** The change note of an explicit take-over (`POST /tap/script` with
      * `takeOverScript` and the same content): a version of the unchanged tap
      * that counts as a script change by its author. Server-only. */
    val TakeOverNote = "script taken over (same content)"

    /** The change note a storage move writes (`CodeRepoAPIController.migrateStorageWith`). */
    val StorageMoveNotePrefix = "moved script storage to "

    /** Version authors that are the platform itself, never a person or a key. */
    val PlatformAuthors: Set[String] =
        Set(ai.datris.audit.AuditActor.UiKeyLabel, ai.datris.incident.RecoveryKey.Label, "system", "agent", "anonymous")

    def platform(author: String): Boolean = author == null || author.trim.isEmpty || PlatformAuthors.contains(author)

    /** The newest version's identity: its number, time and author. */
    final case class Head(version: Int, createdAt: String, createdBy: String)

    /** One version as the rule reads it; `config` null when unreadable. */
    final case class Snapshot(version: Int, createdAt: String, createdBy: String, changeNote: String, config: TapConfig) {
        def head: Head = Head(version, createdAt, createdBy)
    }

    /** The version store reads a lookup makes. */
    trait Store {

        /** The newest version (None: no version). */
        def head(tapName: String): Option[Head]

        /** Up to `limit` versions, newest first. */
        def newest(tapName: String, limit: Int): List[Snapshot]
    }

    /** A save's change note as stored: a note that starts with the storage
      * move's own note is marked as a note, so no save can pass for a storage
      * move. Null stays null. */
    def userNote(note: String): String =
        if (note != null && (note.startsWith(StorageMoveNotePrefix) || note.startsWith(TakeOverNotePrefix))) "note: " + note else note

    /** What every take-over note starts with; no save may start a note so. */
    private val TakeOverNotePrefix = "script taken over"

    private def packages(t: TapConfig): List[String] =
        Option(t.packages).map(p => scala.collection.JavaConverters.asScalaBuffer(p).toList).getOrElse(Nil)

    private def storage(t: TapConfig): String = Option(t.scriptStorage).filter(s => s.nonEmpty && s != "minio").getOrElse("minio")

    /** True when `v` runs other code than `before` (null: no version before
      * it is stored, so `v` counts). An unreadable config counts. */
    def scriptChanged(v: Snapshot, before: Snapshot): Boolean =
        if (v.changeNote == TakeOverNote) true
        else if (before == null || v.config == null || before.config == null) true
        else {
            val a = v.config
            val b = before.config
            if (a.isHttp != b.isHttp) true
            else if (a.isHttp) a.endpointUrl != b.endpointUrl
            else {
                // A package runs code at install and import: a change of the
                // package list (null and empty are the same) is a code change.
                if (packages(a) != packages(b)) return true
                val moved = storage(a) != storage(b)
                val refChanged = moved || a.scriptPath != b.scriptPath || a.scriptRepoPath != b.scriptRepoPath || a.scriptCommitSha != b.scriptCommitSha
                if (!refChanged) false
                else !(moved && v.changeNote != null && v.changeNote.startsWith(StorageMoveNotePrefix))
            }
        }

    /** The fields that decide what code a run executes: the kind, the HTTP
      * endpoint, the storage, the stored object, the repository path and
      * commit, and the package list (null and empty are the same). */
    private def codeOf(t: TapConfig): (Boolean, String, String, String, String, String, List[String]) =
        if (t.isHttp) (true, t.endpointUrl, null, null, null, null, Nil)
        else (false, null, storage(t), t.scriptPath, t.scriptRepoPath, t.scriptCommitSha, packages(t))

    /** True when `a` and `b` run the same code ([[codeOf]]). A write that
      * changes none of it may be a plain write; any other must be a version
      * naming the caller. Pure. */
    def sameCode(a: TapConfig, b: TapConfig): Boolean = a != null && b != null && codeOf(a) == codeOf(b)

    /** The rule over `newestFirst` (up to `window + 1` versions, newest
      * first). `List(author)` when the script's author is established: the
      * newest examined non-platform version whose script changed against the
      * version after it in the list; a version with none after it counts
      * only when it is the tap's first version (number 1: its creation); a
      * take-over version ([[TakeOverNote]]) counts. When the examined
      * versions reach version 1 (the whole history is in view) and none
      * qualifies: Nil, the script dates from a platform creation or backfill.
      * When the history is incomplete (the window ends before version 1, or
      * older versions were pruned) and none qualifies: EVERY distinct
      * non-platform author examined, newest first; the run is held to all of
      * them, the most restrictive outcome. Pure. */
    def pick(newestFirst: List[Snapshot], window: Int = Window): List[String] = {
        val all = Option(newestFirst).getOrElse(Nil).filter(_ != null)
        val examined = all.take(window)
        def qualifies(i: Int): Boolean = {
            val v = examined(i)
            if (platform(v.createdBy)) false
            else
                all.lift(i + 1) match {
                    case Some(before) => scriptChanged(v, before)
                    case None => v.version == 1
                }
        }
        // The whole history is in view when the examined versions reach
        // version 1 (round 2, finding 5): then no code change by a person or
        // key means the script dates from a platform creation or backfill,
        // and there is no last script editor.
        val complete = examined.nonEmpty && examined.last.version == 1
        examined.indices.collectFirst { case i if qualifies(i) => List(examined(i).createdBy) }
            .getOrElse(if (complete) Nil else examined.map(_.createdBy).filterNot(platform).distinct)
    }

    /** The last script editor of each tap over `store`, cached per tap by its
      * newest version. */
    class Lookup(store: Store) {
        private val cache = new ConcurrentHashMap[String, (Head, List[String])]()

        /** The raw authors (`createdBy`) the tap's script is held to ([[pick]]):
          * one when its last script change is established, every examined
          * author otherwise; Nil when none. Throws on a store failure. */
        def lastScriptAuthors(tapName: String): List[String] =
            store.head(tapName) match {
                case None =>
                    cache.remove(String.valueOf(tapName))
                    Nil
                case Some(head) =>
                    val key = String.valueOf(tapName)
                    val held = cache.get(key)
                    if (held != null && held._1 == head) held._2
                    else {
                        val versions = store.newest(tapName, Window + 1)
                        val answer = pick(versions)
                        if (cache.size > 10000) cache.clear()
                        cache.put(key, (versions.headOption.map(_.head).getOrElse(head), answer))
                        answer
                    }
            }

        /** The identities the last script editors stand for, as a run is held
          * to them ([[TapPrincipal.editorEnforcedWith]] of each). Throws on a
          * store failure. */
        def identitiesWith(
            tapName: String,
            findUser: String => Option[User],
            keyByLabel: String => Option[ResolvedKey]
        ): List[TapPrincipal.Resolution] =
            lastScriptAuthors(tapName).flatMap(a => TapPrincipal.editorEnforcedWith(a, findUser, keyByLabel))

        /** Live [[identitiesWith]]. */
        def identities(tapName: String): List[TapPrincipal.Resolution] =
            identitiesWith(tapName, UserStore.find, APIKeyValidator.resolveByLabel)
    }

    // ---------------------------------------------------------------- the version index

    /** The index the lookup reads by: `entityName` ascending, `version` descending. */
    private[util] val VersionIndexKeys: Seq[(String, Int)] = Seq("entityName" -> 1, "version" -> -1)

    private val versionIndexRequested = ConcurrentHashMap.newKeySet[String]()

    private lazy val indexExecutor = java.util.concurrent.Executors.newSingleThreadExecutor((r: Runnable) => {
        val t = new Thread(r, "tap-version-index")
        t.setDaemon(true)
        t
    })

    /** Ensure the (`entityName`, `version` desc) index on tap version table
      * `table`, once per table per process, on a background thread. Mongo
      * store only. Never throws: a failure is logged and the next call tries
      * again. Called at start and on the live lookup's first read. */
    def ensureVersionIndex(table: String): Unit =
        NoSQLDbUtil match {
            case m: MongoDBUtil => ensureVersionIndex(table, (t, keys) => m.ensureCompoundIndex(t, keys), r => { indexExecutor.submit(r); () })
            case _ =>
        }

    /** [[ensureVersionIndex]] with the build and the way it is run given. */
    private[util] def ensureVersionIndex(table: String, build: (String, Seq[(String, Int)]) => Unit, submit: Runnable => Unit): Unit =
        if (table != null && versionIndexRequested.add(table))
            try
                submit(new Runnable {
                    def run(): Unit =
                        try {
                            build(table, VersionIndexKeys)
                            logger.info("Ensured index (entityName, version desc) on " + table)
                        } catch {
                            case e: Exception =>
                                versionIndexRequested.remove(table)
                                logger.warn("Could not create the version index on " + table + " (continuing): " + e.getClass.getSimpleName +
                                    MongoDBUtil.mongoErrorCode(e))
                        }
                })
            catch {
                case e: Exception =>
                    versionIndexRequested.remove(table)
                    logger.warn("Could not schedule the version index on " + table + " (continuing): " + e.getMessage)
            }

    /** The version store of the current environment. */
    object LiveStore extends Store {
        private def table: String = DatrisEnvironment.current.tapVersionTableName
        private def str(o: com.google.gson.JsonObject, f: String): String =
            if (o.has(f) && o.get(f).isJsonPrimitive) o.get(f).getAsString else null
        private def int(o: com.google.gson.JsonObject, f: String): Int =
            if (o.has(f) && o.get(f).isJsonPrimitive && o.get(f).getAsJsonPrimitive.isNumber) o.get(f).getAsInt else 0

        def head(tapName: String): Option[Head] = {
            ensureVersionIndex(table)
            NoSQLDbUtil.getNewestItemByKeyAsJSON(table, "entityName", tapName, "version", Seq("version", "createdAt", "createdBy")).map { json =>
                val o = JsonParser.parseString(json).getAsJsonObject
                Head(int(o, "version"), str(o, "createdAt"), str(o, "createdBy"))
            }
        }

        def newest(tapName: String, limit: Int): List[Snapshot] =
            NoSQLDbUtil.getNewestItemsByKeyAsJSON(
                table,
                "entityName",
                tapName,
                "version",
                limit,
                Seq("version", "createdAt", "createdBy", "changeNote", "config")
            ).map {
                json =>
                    val o = JsonParser.parseString(json).getAsJsonObject
                    val config =
                        try Option(str(o, "config")).map(c => new Gson().fromJson(c, classOf[TapConfig])).orNull
                        catch { case scala.util.control.NonFatal(_) => null }
                    Snapshot(int(o, "version"), str(o, "createdAt"), str(o, "createdBy"), str(o, "changeNote"), config)
            }
    }

    /** The lookup over the live version store, shared by runs, the doctor scan
      * and the owner change. */
    lazy val live: Lookup = new Lookup(LiveStore)
}
