package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.{CallerVisibility, ScopeDenialFixtures, TapPrincipal, TapRunTokens}
import ai.datris.auth.TapPrincipal.{Full, Resolution, Resolved}
import ai.datris.model._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

/** Whole-branch review of feature/row-header-and-enforcement, finding A4,
  * with the owner's ruling (Todd, 2026-12-01) and the lead's ruling 1: the
  * "last editor" a tap's unattended callback reads are held to is the author
  * of the newest version in which the tap's SCRIPT changed (its kind, HTTP
  * endpoint, storage, object path, repository path or commit) compared with
  * the version before it. Versions authored by platform identities (the
  * recovery agent, `ui`, `system`, `agent`, `anonymous`) are skipped. The
  * first version (creation) counts as a script change by its author. A
  * storage move of the same bytes (the server's own "moved script storage
  * to" note with a changed storage) is not a script change. At most
  * [[TapLastEditor.Window]] versions are examined; when none qualifies, the
  * oldest examined non-platform author is used. The answer is cached per tap
  * by its newest version: an unchanged tap costs one one-document read per
  * run, as before. A store failure throws. The doctor scan uses the same
  * lookup. */
class TapLastScriptEditorSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val keysOn: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        GlobalStateFixture.installEnv(keysOn)
    }

    override def afterEach(): Unit = GlobalStateFixture.installEnv(savedValues)

    // ---------------------------------------------------------------- versions

    private val base = TapConfig(
        name = "orders-feed",
        description = "orders",
        scriptPath = "tap-scripts/orders-feed_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "rag-k"
    )

    /** A version store over a list of (author, note, config) in version order. */
    private class Versions {
        val rows: mutable.Buffer[TapLastEditor.Snapshot] = mutable.Buffer.empty
        val headReads = new AtomicInteger(0)
        val listReads = new AtomicInteger(0)
        val listed = mutable.Buffer[Int]()
        @volatile var fail = false
        def add(author: String, note: String, config: TapConfig): this.type = {
            val v = rows.size + 1
            rows += TapLastEditor.Snapshot(v, "2026-11-" + "%02d".format(math.min(v, 28)) + " 10:00:00", author, note, config)
            this
        }
        val store: TapLastEditor.Store = new TapLastEditor.Store {
            def head(tapName: String): Option[TapLastEditor.Head] = {
                headReads.incrementAndGet()
                if (fail) throw new IllegalStateException("version store down")
                rows.lastOption.map(_.head)
            }
            def newest(tapName: String, limit: Int): List[TapLastEditor.Snapshot] = {
                listReads.incrementAndGet()
                listed += limit
                if (fail) throw new IllegalStateException("version store down")
                rows.reverse.take(limit).toList
            }
        }
        def lookup = new TapLastEditor.Lookup(store)
    }

    private def created(by: String) = new Versions().add(by, "created", base)

    private def scriptEdit(t: TapConfig, n: Int) = t.copy(scriptPath = "tap-scripts/orders-feed_" + "%08x".format(n) + ".py")

    // ================================================================ the rule

    test("the first version counts as a script change by its author") {
        assert(created("rag-k").lookup.lastScriptAuthors(base.name) == List("rag-k"))
    }

    test("a platform-authored fix after K's edit: still K (the recovery agent, ui, system, agent and anonymous are skipped)") {
        for (platform <- Seq("recovery-agent", "ui", "system", "agent", "anonymous")) {
            val v =
                created("session:ada").add("rag-k", "script replaced", scriptEdit(base, 2)).add(platform, "script fixed (incident inc_1)", scriptEdit(base, 3))
            assert(v.lookup.lastScriptAuthors(base.name) == List("rag-k"), platform)
        }
    }

    test("an unrestricted editor's catalog rename, enable, cron edit, target change and owner-style edits after K's script edit: still K") {
        val k = scriptEdit(base, 2)
        val v = created("session:ada")
            .add("rag-k", "script replaced", k)
            .add("session:ed", "catalog renamed from Sales to Revenue", k.copy(catalog = "Revenue"))
            .add("session:ed", "enabled in order", k.copy(catalog = "Revenue", enabled = true))
            .add("session:ed", "updated", k.copy(catalog = "Revenue", cronExpression = "0 0 * * * ?"))
            .add("session:ed", "updated", k.copy(catalog = "Revenue", cronExpression = "0 0 * * * ?", targetPipeline = "rev-orders", description = "x"))
            .add(
                "session:ed",
                "updated",
                k.copy(catalog = "Revenue", cronExpression = "0 0 * * * ?", targetPipeline = "rev-orders", secretName = "s", tags = jl("t"))
            )
        assert(v.lookup.lastScriptAuthors(base.name) == List("rag-k"))
    }

    // Coordinator ruling on 87381b69: a package runs code at install and import,
    // so a change of the package list is a change of the code a run executes.
    test("a package edit by an editor makes that editor the last script editor") {
        val k = scriptEdit(base, 2)
        val added = created("session:ada").add("rag-k", "script replaced", k).add("session:ed", "updated", k.copy(packages = jl("pandas")))
        assert(added.lookup.lastScriptAuthors(base.name) == List("session:ed"))
        val changed = created("session:ada")
            .add("rag-k", "script replaced", k.copy(packages = jl("pandas")))
            .add("session:ed", "updated", k.copy(packages = jl("pandas==2.2")))
        assert(changed.lookup.lastScriptAuthors(base.name) == List("session:ed"))
        val removed = created("session:ada")
            .add("rag-k", "script replaced", k.copy(packages = jl("pandas")))
            .add("session:ed", "updated", k.copy(packages = null))
        assert(removed.lookup.lastScriptAuthors(base.name) == List("session:ed"))
        // null and an empty list are the same list (no change)
        val same = created("session:ada").add("rag-k", "script replaced", k).add("session:ed", "updated", k.copy(packages = jl()))
        assert(same.lookup.lastScriptAuthors(base.name) == List("rag-k"))
    }

    test("a package edit by a platform identity is skipped") {
        val k = scriptEdit(base, 2)
        for (platform <- Seq("recovery-agent", "ui", "system", "agent", "anonymous")) {
            val v = created("session:ada").add("rag-k", "script replaced", k).add(platform, "script fixed", k.copy(packages = jl("requests")))
            assert(v.lookup.lastScriptAuthors(base.name) == List("rag-k"), platform)
        }
    }

    test("a restricted user's ordered enable is not the last editor") {
        val v = created("session:ada").add("session:rita", "enabled in order", base.copy(enabled = true))
        assert(v.lookup.lastScriptAuthors(base.name) == List("session:ada"))
    }

    test("an administrator's real script change makes the administrator the last editor") {
        val v = created("rag-k").add("session:ada", "script replaced", scriptEdit(base, 2))
        assert(v.lookup.lastScriptAuthors(base.name) == List("session:ada"))
    }

    test("the same bytes stored again at a new reference count as a script change by whoever stored them") {
        val v = created("rag-k").add("session:ada", TapScriptStoreVersioning.ScriptStoredAgain, scriptEdit(base, 2))
        assert(v.lookup.lastScriptAuthors(base.name) == List("session:ada"))
    }

    test("a drift pull (new commit) counts by its author; a storage move of the same bytes does not") {
        val gh = base.copy(scriptPath = null, scriptStorage = "github", scriptRepoPath = "datris-taps/orders-feed.py", scriptCommitSha = "abc1234")
        val pulled = created("rag-k").add("session:ada", "pulled external repo edits (def5678)", gh.copy(scriptCommitSha = "def5678"))
        val v0 = new Versions().add("rag-k", "created", gh).add("session:ada", "pulled external repo edits (def5678)", gh.copy(scriptCommitSha = "def5678"))
        assert(v0.lookup.lastScriptAuthors(base.name) == List("session:ada"))
        assert(pulled.lookup.lastScriptAuthors(base.name) == List("session:ada"))
        val moved = new Versions().add("rag-k", "created", base).add("session:ada", "moved script storage to github", gh)
        assert(moved.lookup.lastScriptAuthors(base.name) == List("rag-k"))
        val back = new Versions().add("rag-k", "created", gh).add("session:ada", "moved script storage to minio", base)
        assert(back.lookup.lastScriptAuthors(base.name) == List("rag-k"))
    }

    test("the storage-move note on a version whose storage did not change is a script change (a note alone proves nothing)") {
        val v = created("rag-k").add("session:ada", "moved script storage to minio", scriptEdit(base, 2))
        assert(v.lookup.lastScriptAuthors(base.name) == List("session:ada"))
    }

    test("a save cannot carry the server's storage-move note: a user note that starts with it is stored marked as a note") {
        assert(TapLastEditor.userNote("moved script storage to github") != "moved script storage to github")
        assert(!TapLastEditor.userNote("moved script storage to github").startsWith(TapLastEditor.StorageMoveNotePrefix))
        assert(TapLastEditor.userNote("nightly cron") == "nightly cron")
        assert(TapLastEditor.userNote(null) == null)
    }

    test("an HTTP endpoint change, and a change of kind, count") {
        val http = base.copy(scriptPath = null, scriptKind = "http", endpointUrl = "https://feed.example.org/v1")
        val v = new Versions().add("rag-k", "created", http).add("session:ada", "updated", http.copy(endpointUrl = "https://feed.example.org/v2"))
        assert(v.lookup.lastScriptAuthors(base.name) == List("session:ada"))
        val kind = created("rag-k").add("session:ada", "updated", http)
        assert(kind.lookup.lastScriptAuthors(base.name) == List("session:ada"))
    }

    test("only platform versions: no last editor") {
        val v = new Versions().add("system", "(seeded from pre-versioning state)", base).add("recovery-agent", "script fixed", scriptEdit(base, 2))
        assert(v.lookup.lastScriptAuthors(base.name).isEmpty)
        assert(new Versions().lookup.lastScriptAuthors(base.name).isEmpty, "no version at all")
    }

    // Review of 87381b69, finding 2 (lead ruling): when the examined versions
    // do not establish who wrote the script, the run is held to EVERY distinct
    // non-platform author examined (the most restrictive outcome).
    test("window exhausted: at most Window versions are examined, and every distinct non-platform author examined holds the run") {
        val v = created("rag-k")
        for (i <- 1 to TapLastEditor.Window + 10) v.add(if (i % 2 == 0) "session:ed" else "session:vi", "updated", base.copy(description = "d" + i))
        val answer = v.lookup.lastScriptAuthors(base.name)
        // round 3: one read of at most the kept-version cap + 1; at most Window people's versions are examined
        assert(v.listed.forall(_ <= TapLastEditor.MaxRead + 1), "read more than the cap: " + v.listed)
        assert(answer.toSet == Set("session:ed", "session:vi") && answer.size == 2, answer.toString)
        // a pre-versioning seed (system) followed by edits that never touch the script
        // (round 2, finding 5) a pre-versioning seed (system, version 1) followed by edits that never
        // touch the script: the whole history is in view, so there is no last script editor
        val seeded =
            new Versions().add("system", "(seeded from pre-versioning state)", base).add("session:ed", "updated", base.copy(cronExpression = "0 0 * * * ?"))
        assert(seeded.lookup.lastScriptAuthors(base.name) == Nil)
    }

    test("the reviewer's sequence: a limited key's script change followed by 24 of its own description edits does not shed its hold") {
        // U owns; L changes the script (v5); U makes a non-script edit (v6); L makes 24 description edits (v7..v30)
        val v = created("session:ada")
        for (i <- 2 to 4) v.add("session:ada", "updated", base.copy(description = "u" + i))
        val byL = scriptEdit(base, 5)
        v.add("lim-l", "script replaced", byL)
        v.add("session:ada", "updated", byL.copy(enabled = false))
        for (i <- 7 to 30) v.add("lim-l", "updated", byL.copy(enabled = false, description = "l" + i))
        val answer = v.lookup.lastScriptAuthors(base.name)
        assert(answer.contains("lim-l"), "L shed its own hold: " + answer)
        assert(answer.toSet == Set("lim-l", "session:ada"), answer.toString)
    }

    test("a pruned history: the oldest kept version (number above 1, not a creation) does not count as a script change by its author") {
        val v = new Versions()
        // versions 1..20 were pruned; the oldest kept is v21, an editor's description edit
        def at(n: Int, by: String, note: String, c: TapConfig) =
            v.rows += TapLastEditor.Snapshot(n, "2026-11-" + "%02d".format(1 + n % 28) + " 10:00:00", by, note, c)
        at(21, "session:ed", "updated", base.copy(description = "x"))
        at(22, "lim-l", "updated", base.copy(description = "y"))
        val answer = v.lookup.lastScriptAuthors(base.name)
        assert(answer.toSet == Set("session:ed", "lim-l"), answer.toString)
        // a kept version 1 is a creation and counts for its author
        val created1 = created("rag-k").add("session:ed", "updated", base.copy(description = "x"))
        assert(created1.lookup.lastScriptAuthors(base.name) == List("rag-k"))
    }

    test("held to every author: a run of an unrestricted owner's tap whose script author is not established reads only what each examined author may") {
        val owned = base.copy(createdByKeyLabel = "session:ada")
        val v = created("session:ada")
        for (i <- 1 to TapLastEditor.Window + 2) v.add(if (i % 2 == 0) "session:ed" else "rag-k", "updated", owned.copy(description = "d" + i))
        val cb = callback(owned, new Fx(v.lookup))
        assert(!CallerVisibility.holdsAny(cb, "query", "postgres"), "rag-k is among the examined authors: " + cb.capabilities.map(_.raw))
    }

    test("cache: an unchanged tap costs one head read per lookup; a new version is seen at once") {
        val v = created("rag-k").add("session:ed", "updated", base.copy(description = "x"))
        val lookup = v.lookup
        assert(lookup.lastScriptAuthors(base.name) == List("rag-k"))
        assert(v.headReads.get == 1 && v.listReads.get == 1)
        for (_ <- 1 to 5) assert(lookup.lastScriptAuthors(base.name) == List("rag-k"))
        assert(v.headReads.get == 6 && v.listReads.get == 1, "an unchanged tap read its history again: " + v.listReads.get)
        v.add("session:ada", "script replaced", scriptEdit(base, 3))
        assert(lookup.lastScriptAuthors(base.name) == List("session:ada"))
        assert(v.listReads.get == 2)
    }

    test("cache: a tap deleted and created again under the same name at the same version number is not answered from the cache") {
        val v = created("rag-k")
        val lookup = v.lookup
        assert(lookup.lastScriptAuthors(base.name) == List("rag-k"))
        v.rows.clear()
        v.rows += TapLastEditor.Snapshot(1, "2026-12-01 09:00:00", "session:ada", "created", base)
        assert(lookup.lastScriptAuthors(base.name) == List("session:ada"))
    }

    test("a store failure throws (never no editor)") {
        val v = created("rag-k")
        v.fail = true
        intercept[IllegalStateException](v.lookup.lastScriptAuthors(base.name))
    }

    // ================================================================ who a run is held to

    private def key(label: String, caps: String*): ResolvedKey = ScopeDenialFixtures.key(label, caps: _*)
    private val ragK = key(
        "rag-k",
        "pipeline:create",
        "pipeline:read",
        "pipeline:run:owner=self",
        "tap:create",
        "tap:read",
        "tap:run:owner=self",
        "search:vector",
        "job:read"
    )
    private val ada = User("ada", "h", User.RoleAdmin, null, null, null)
    private val ed = User("ed", "h", User.RoleEditor, null, null, null)
    private val rita = User(
        "rita",
        "h",
        User.RoleEditor,
        null,
        null,
        null,
        restricted = true,
        catalogGrants = {
            val m = new java.util.HashMap[String, String](); m.put("Sales", "edit"); m
        }
    )
    private val users = Map("ada" -> ada, "ed" -> ed, "rita" -> rita)
    private val keys = Map("rag-k" -> ragK)

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](java.util.Arrays.asList(xs: _*))

    private class Fx(lookup: TapLastEditor.Lookup) extends TapRunner.Effects {
        override def writeTap(tap: TapConfig): Unit = ()
        override def readState(tapName: String): String = null
        override def commitState(state: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = ()
        override def readPipeline(name: String): PipelineConfig = null
        override def submit(s: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = "pt"
        override def resolveOwner(label: String): Resolution =
            if (label == null) Full else TapPrincipal.resolveEnforcedWith(label, users.get, keys.get)
        override def resolveLastEditor(tapName: String): List[Resolution] = lookup.identitiesWith(tapName, users.get, keys.get)
    }

    private def callback(t: TapConfig, fx: TapRunner.Effects): ResolvedKey = {
        val token = TapRunTokens.issue(t.name, None, 60, TapRunner.heldTo(t, "run", None, fx))
        try TapRunTokens.resolve(token).getOrElse(fail("the run token does not resolve"))
        finally TapRunTokens.revoke(token)
    }

    test("a scheduled run of an administrator-owned tap whose script K last changed, then a recovery fix and an editor's rename: held to K") {
        val owned = base.copy(createdByKeyLabel = "session:ada")
        val v = new Versions()
            .add("session:ada", "created", owned)
            .add("rag-k", "script replaced", scriptEdit(owned, 2))
            .add("recovery-agent", "script fixed (incident inc_9)", scriptEdit(owned, 3))
            .add("session:ed", "catalog renamed", scriptEdit(owned, 3).copy(catalog = "Revenue"))
        val cb = callback(owned, new Fx(v.lookup))
        assert(!CallerVisibility.holdsAny(cb, "query", "postgres"), "K holds no query: " + cb.capabilities.map(_.raw))
    }

    test("a restricted user's ordered enable does not narrow an administrator's tap") {
        val owned = base.copy(createdByKeyLabel = "session:ada")
        val v = new Versions().add("session:ada", "created", owned).add("session:rita", "enabled in order", owned.copy(enabled = true))
        val cb = callback(owned, new Fx(v.lookup))
        assert(!CallerVisibility.limited(cb), "held to rita: " + cb.capabilities.map(_.raw))
        assert(CallerVisibility.holdsAny(cb, "query", "postgres"))
    }

    test("the live wiring: the run and the doctor scan read the last editor through the same lookup (source)") {
        def source(rel: String): String = {
            val file = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel))
                .find(java.nio.file.Files.isRegularFile(_)).getOrElse(fail(rel + " not found"))
            new String(java.nio.file.Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8)
        }
        val runner = source("src/main/scala/ai/datris/util/TapRunner.scala")
        val scan = source("src/main/scala/ai/datris/util/TapOwnerScopeScan.scala")
        assert(runner.contains("TapLastEditor.live.identities(tapName)"), "the run's last editor is not the script-editor lookup")
        assert(scan.contains("TapLastEditor.live.lastScriptAuthors(tapName)"), "the doctor scan's last editor is not the script-editor lookup")
        assert(!runner.contains("EntityVersionIO.latestAuthor") && !scan.contains("EntityVersionIO.latestAuthor"))
    }

    // ================================================================ round 2 of the fix round

    test("finding 5: a complete history whose script dates from a platform creation or backfill, never changed since: no last script editor") {
        val rita =
            new Versions().add("system", "(seeded from pre-versioning state)", base).add("session:rita", "updated", base.copy(cronExpression = "0 0 * * * ?"))
        assert(rita.lookup.lastScriptAuthors(base.name) == Nil, "a restricted editor who changed only the cron holds the tap")
        val ui = new Versions().add("ui", "created", base).add("session:ed", "updated", base.copy(description = "x")).add(
            "lim-l",
            "updated",
            base.copy(enabled = false)
        )
        assert(ui.lookup.lastScriptAuthors(base.name) == Nil)
    }

    test("finding 5: a limited author's code change pushed out of view (incomplete history): every author held, the limited one included") {
        val v = new Versions().add("system", "(seeded from pre-versioning state)", base).add("lim-l", "script replaced", scriptEdit(base, 2))
        for (i <- 1 to TapLastEditor.Window + 5) v.add(if (i % 3 == 0) "session:ada" else "lim-l", "updated", scriptEdit(base, 2).copy(description = "d" + i))
        val answer = v.lookup.lastScriptAuthors(base.name)
        assert(answer.toSet == Set("lim-l", "session:ada"), answer.toString)
    }

    test("finding 3: a take-over version (server-only note, same code) counts as a script change by its author; a save cannot carry that note") {
        val v = created("rag-k").add("session:ada", TapLastEditor.TakeOverNote, base)
        assert(v.lookup.lastScriptAuthors(base.name) == List("session:ada"))
        assert(TapLastEditor.userNote(TapLastEditor.TakeOverNote) != TapLastEditor.TakeOverNote)
        assert(!TapLastEditor.userNote("script taken over (same content) by me").startsWith("script taken over"))
    }

    // ================================================================ round 3 of the fix round (owner: bounded fix)

    private def kChangedThen(after: Int, by: String, changeCode: Boolean): Versions = {
        val v = new Versions().add("ui", "created", base).add("finance-key", "script replaced", scriptEdit(base, 2))
        for (i <- 1 to after) v.add(
            by,
            if (changeCode) "script fixed (incident i)" else "updated",
            if (changeCode) scriptEdit(base, 2 + i) else scriptEdit(base, 2).copy(description = "d" + i)
        )
        v
    }

    test("R3-W1: a limited key's script change followed by 24 or 25 (or more) versions by the platform's own key 'ui': still held to the key") {
        for (n <- Seq(24, 25, 40)) {
            val v = kChangedThen(n, "ui", changeCode = false)
            assert(v.lookup.lastScriptAuthors(base.name) == List("finance-key"), n + " ui versions after it")
        }
    }

    test("R3-W2: a limited key's script change followed by 25 recovery-agent fixes: still held to the key") {
        val v = kChangedThen(25, "recovery-agent", changeCode = true)
        assert(v.lookup.lastScriptAuthors(base.name) == List("finance-key"))
    }

    test("round 3: platform versions do not use up the window; the read stays bounded by the kept-version cap (one read on a cache miss)") {
        val v = kChangedThen(45, "ui", changeCode = false)
        assert(v.lookup.lastScriptAuthors(base.name) == List("finance-key"))
        assert(v.listReads.get == 1, "more than one history read on a miss: " + v.listReads.get)
        assert(v.listed.forall(_ <= TapLastEditor.MaxRead + 1), v.listed.toString)
        assert(TapLastEditor.MaxRead >= 50)
    }

    test("round 3: a history pruned of every person or key version is 'unknown' (narrows nothing this release), not 'no editor'") {
        val v = new Versions()
        for (n <- 30 to 40)
            v.rows += TapLastEditor.Snapshot(n, "2026-11-01 10:00:00", if (n % 2 == 0) "ui" else "recovery-agent", "updated", scriptEdit(base, n))
        assert(v.lookup.outcome(base.name) == TapLastEditor.Unknown)
        assert(v.lookup.lastScriptAuthors(base.name) == Nil)
    }

    test("round 3: a seed (any version number) or platform creation starts the history: no editor, recorded as unrecorded") {
        val seed7 = new Versions()
        seed7.rows += TapLastEditor.Snapshot(7, "t7", "system", "(seeded from pre-versioning state)", base)
        seed7.rows += TapLastEditor.Snapshot(8, "t8", "session:rita", "updated", base.copy(description = "x"))
        assert(seed7.lookup.outcome(base.name) == TapLastEditor.NoEditor(true), seed7.lookup.outcome(base.name).toString)
        val ui1 = new Versions().add("ui", "created", base).add("session:rita", "updated", base.copy(description = "x"))
        assert(ui1.lookup.outcome(base.name) == TapLastEditor.NoEditor(true))
        assert(created("rag-k").lookup.outcome(base.name) == TapLastEditor.Authors(List("rag-k"), true))
    }

    // ================================================================ round 4 of the fix round

    /** A version store that prunes oldest-first to `cap` after each append (cap <= 0: never). */
    private class Pruning(cap: Int) {
        val v = new Versions()
        def add(by: String, note: String, c: TapConfig): Pruning = {
            v.add(by, note, c)
            if (cap > 0 && v.rows.size > cap) v.rows.remove(0, v.rows.size - cap)
            this
        }
    }

    private def withCap[T](cap: Int)(body: => T): T = {
        GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv().copy(versionCap = cap))
        try body
        finally GlobalStateFixture.installEnv(keysOn)
    }

    private def kThenPlatform(cap: Int, n: Int): Pruning = {
        val p = new Pruning(cap).add("session:ada", "created", base).add("finance-key", "script replaced", scriptEdit(base, 2))
        for (i <- 1 to n) p.add("ui", "updated", scriptEdit(base, 2).copy(description = "d" + i))
        p
    }

    test("round 4, finding 2: with pruning at the cap, a key's hold lasts until its version leaves the kept history (caps 50, 10, 30)") {
        for (cap <- Seq(50, 10, 30)) withCap(cap) {
            assert(kThenPlatform(cap, cap - 1).v.lookup.lastScriptAuthors(base.name) == List("finance-key"), "cap " + cap + ": " + (cap - 1) + " after")
            assert(kThenPlatform(cap, cap).v.lookup.outcome(base.name) == TapLastEditor.Unknown, "cap " + cap + ": " + cap + " after")
        }
    }

    test("round 4, finding 2: with versionCap 0 (never prunes) a stored version is found behind up to 199 platform versions (read bound 200)") {
        withCap(0) {
            for (n <- Seq(49, 50, 150, 198)) {
                val p = kThenPlatform(0, n)
                assert(p.v.lookup.outcome(base.name) == TapLastEditor.Authors(List("finance-key"), established = true), n + " after")
                assert(p.v.listed.forall(_ <= 201), p.v.listed.toString)
            }
        }
    }

    test("round 4, finding 4: a seed is the 'system' author with the exact seed note; a forged note neither starts the history nor passes a save") {
        val forged = new Versions()
        forged.rows += TapLastEditor.Snapshot(7, "t7", "ui", "(seeded from pre-versioning state)", base)
        forged.rows += TapLastEditor.Snapshot(8, "t8", "session:rita", "updated", base.copy(description = "x"))
        assert(forged.lookup.outcome(base.name) == TapLastEditor.Authors(List("session:rita"), established = false), forged.lookup.outcome(base.name).toString)
        assert(TapLastEditor.userNote("(seeded from pre-versioning state)") != "(seeded from pre-versioning state)")
    }

    test("round 4, finding 5: a head with an empty history read fails closed and is not cached") {
        val v = created("rag-k")
        var empty = true
        val lookup = new TapLastEditor.Lookup(new TapLastEditor.Store {
            def head(tapName: String): Option[TapLastEditor.Head] = v.rows.lastOption.map(_.head)
            def newest(tapName: String, limit: Int): List[TapLastEditor.Snapshot] = if (empty) Nil else v.rows.reverse.take(limit).toList
        })
        intercept[IllegalStateException](lookup.outcome(base.name))
        empty = false
        assert(lookup.lastScriptAuthors(base.name) == List("rag-k"))
    }
}
