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
  *    ([[scriptChanged]]). A rename, a catalog move, an enable or disable, a
  *    cron, target, secret, tag or description edit changes no code; a drift pull (a new commit) and a script stored again (a new
  *    object, even with the same bytes) do;
  *  - a storage move of the same bytes (the server's own note
  *    [[StorageMoveNotePrefix]] on a version whose storage changed) is not a
  *    script change; a save cannot carry that note ([[userNote]]);
  *  - versions authored by platform identities ([[PlatformAuthors]]: the
  *    recovery agent, `ui`, `system`, `agent`, `anonymous`) are skipped, so an
  *    automatic fix cannot widen what a tap may read;
  *  - the first stored version (creation, or the oldest one kept) counts as a
  *    script change by its author;
  *  - at most [[Window]] versions are examined; when none of them qualifies,
  *    the oldest examined non-platform author is used; with none, there is no
  *    last editor (it narrows nothing).
  *
  * Cost: each lookup reads the newest version (one document, three fields),
  * as the run did before; the history (at most `Window + 1` documents) is read
  * only when the newest version differs from the one the cached answer was
  * computed on. A store failure throws (never "no last editor"). */
object TapLastEditor {

    /** How many versions are examined at most. */
    val Window: Int = 25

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
        if (note != null && note.startsWith(StorageMoveNotePrefix)) "note: " + note else note

    private def packages(t: TapConfig): List[String] =
        Option(t.packages).map(p => scala.collection.JavaConverters.asScalaBuffer(p).toList).getOrElse(Nil)

    private def storage(t: TapConfig): String = Option(t.scriptStorage).filter(s => s.nonEmpty && s != "minio").getOrElse("minio")

    /** True when `v` runs other code than `before` (null: no version before
      * it is stored, so `v` counts). An unreadable config counts. */
    def scriptChanged(v: Snapshot, before: Snapshot): Boolean =
        if (before == null || v.config == null || before.config == null) true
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

    /** The rule over `newestFirst` (up to `window + 1` versions, newest
      * first): the author of the newest examined non-platform version whose
      * script changed against the version after it in the list; else the
      * oldest examined non-platform author; else None. Pure. */
    def pick(newestFirst: List[Snapshot], window: Int = Window): Option[String] = {
        val all = Option(newestFirst).getOrElse(Nil).filter(_ != null)
        val examined = all.take(window)
        examined.indices
            .collectFirst {
                case i if !platform(examined(i).createdBy) && scriptChanged(examined(i), all.lift(i + 1).orNull) => examined(i).createdBy
            }
            .orElse(examined.reverse.find(s => !platform(s.createdBy)).map(_.createdBy))
    }

    /** The last script editor of each tap over `store`, cached per tap by its
      * newest version. */
    class Lookup(store: Store) {
        private val cache = new ConcurrentHashMap[String, (Head, Option[String])]()

        /** The raw author (`createdBy`) of the tap's last script change, or
          * None. Throws on a store failure. */
        def lastScriptAuthor(tapName: String): Option[String] =
            store.head(tapName) match {
                case None =>
                    cache.remove(String.valueOf(tapName))
                    None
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

        /** The identities the last script editor stands for, as a run is held
          * to it ([[TapPrincipal.editorEnforcedWith]]). Throws on a store failure. */
        def identitiesWith(
            tapName: String,
            findUser: String => Option[User],
            keyByLabel: String => Option[ResolvedKey]
        ): List[TapPrincipal.Resolution] =
            TapPrincipal.editorEnforcedWith(lastScriptAuthor(tapName).orNull, findUser, keyByLabel)

        /** Live [[identitiesWith]]. */
        def identities(tapName: String): List[TapPrincipal.Resolution] =
            identitiesWith(tapName, UserStore.find, APIKeyValidator.resolveByLabel)
    }

    /** The version store of the current environment. */
    object LiveStore extends Store {
        private def table: String = DatrisEnvironment.current.tapVersionTableName
        private def str(o: com.google.gson.JsonObject, f: String): String =
            if (o.has(f) && o.get(f).isJsonPrimitive) o.get(f).getAsString else null
        private def int(o: com.google.gson.JsonObject, f: String): Int =
            if (o.has(f) && o.get(f).isJsonPrimitive && o.get(f).getAsJsonPrimitive.isNumber) o.get(f).getAsInt else 0

        def head(tapName: String): Option[Head] =
            NoSQLDbUtil.getNewestItemByKeyAsJSON(table, "entityName", tapName, "version", Seq("version", "createdAt", "createdBy")).map { json =>
                val o = JsonParser.parseString(json).getAsJsonObject
                Head(int(o, "version"), str(o, "createdAt"), str(o, "createdBy"))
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
