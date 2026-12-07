package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.{EntityVersionAPIController, TapAPIController}
import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{CallerVisibility, ScopeDenialFixtures, TapPrincipal, TapRunTokens, VersionActor}
import ai.datris.auth.TapPrincipal.{Full, Resolution, Resolved}
import ai.datris.model._
import ai.datris.util.InMemoryUserDb.grants
import com.google.gson.JsonParser
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.mutable

/** Story: A tap remembers who wrote its script: the script-author hold no
  * longer depends on how much version history is kept
  * (plans/stories/tap-script-author-field.md), Acceptance block
  * `TapScriptAuthorSpec`, under the owner's ruling of 2026-12-07 (every
  * decision as recommended).
  *
  * Seams this spec is written against (they do not exist at ddbc7c96):
  * {{{
  * case class TapConfig(..., scriptAuthor: String = null, scriptAuthorKind: String = null)   // Decision 1
  * object TapScriptAuthor {
  *   /** `incoming` with the settled (scriptAuthor, scriptAuthorKind) pair; nothing else changed.
  *     * `stored` null = a create. Called by TapConfigIO.writeVersionedWith on the tap it re-reads. */
  *   def settle(stored: TapConfig, incoming: TapConfig, note: String, actor: String): TapConfig
  *   /** True when `after` runs other code than `before` (null before: a create). */
  *   def codeChanged(before: TapConfig, after: TapConfig, note: String): Boolean
  *   /** The recorded pair, zero version reads; else `fallback` (v1.65.0's derivation). */
  *   class Lookup(fallback: TapLastEditor.Lookup) {
  *     def outcome(tap: TapConfig): TapLastEditor.Outcome
  *     def identitiesWith(tap: TapConfig, findUser: String => Option[User], keyByLabel: String => Option[ResolvedKey]): List[TapPrincipal.Resolution]
  *   }
  * }
  * object VersionActor { def author(request: HttpServletRequest): (String, String) }       // (label, kind)
  * object TapPrincipal { def authorWith(label: String, kind: String, findUser, keyByLabel): List[Resolution] }
  * trait TapRunner.Effects { def resolveScriptAuthor(tap: TapConfig): List[Resolution] }   // concrete: the
  *   // recorded pair through TapPrincipal.authorWith (live stores), else resolveLastEditor(tap.name)
  * }}}
  * Kinds are the strings "user", "key", "history", "none"; absent (null) =
  * not recorded yet.
  */
class TapScriptAuthorSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val keysOn: DatrisEnvironment = ScopeDenialFixtures.auditEnv() // useApiKeys = true, versionCap 50
    private var savedValues: DatrisEnvironment = _
    private var savedUserDb: NoSQLDbUtility = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(keysOn)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
        savedUserDb = UserStore.dbOverride
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        APIKeyValidator.resolveByLabelOverride = null
        UserStore.dbOverride = savedUserDb
        UserContext.clear()
        ScopeDenialFixtures.install(savedValues)
    }

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](java.util.Arrays.asList(xs: _*))

    private def pair(t: TapConfig): (String, String) = (t.scriptAuthor, t.scriptAuthorKind)

    // ---------------------------------------------------------------- identities

    private val ada = User("ada", "h", User.RoleAdmin, null, null, null)

    /** An unrestricted editor whose username is also an API key's label. */
    private val sharedUser = User("shared", "h", User.RoleEditor, null, null, null)

    /** The key of the same name: may edit taps, holds no query. */
    private val sharedKey = ScopeDenialFixtures.key("shared", "tap:read", "tap:update", "tap:create", "pipeline:read", "metadata:read")

    /** Limited to catalog Sales, holds every query kind. */
    private val salesReader =
        ScopeDenialFixtures.key("sales-reader", "pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "tap:create:catalog=Sales", "query:*")
    private val mcpAgent = ScopeDenialFixtures.key("mcp-agent", "*:*")
    private val rita = User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))

    private val users: Map[String, User] = Seq(ada, sharedUser, rita).map(u => u.username -> u).toMap
    private val keys: Map[String, ResolvedKey] = Seq(sharedKey, salesReader, mcpAgent).map(k => k.label -> k).toMap
    private def findUser(n: String): Option[User] = users.get(UserStore.normalize(n))

    /** Live user and key reads answered from the maps above (no Mongo, no Vault). */
    private def installLiveIdentities(): Unit = {
        val db = new InMemoryUserDb
        users.values.foreach(db.put)
        UserStore.dbOverride = db
        APIKeyValidator.resolveByLabelOverride = l => keys.get(l)
    }

    // ---------------------------------------------------------------- taps

    private val base = TapConfig(
        name = "orders-feed",
        description = "orders",
        scriptPath = "tap-scripts/orders-feed_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        createdAt = "2026-01-01 00:00:00",
        packages = jl("requests")
    )

    /** `base`, its script last changed by key rag-k (recorded). */
    private val byK = base.copy(scriptAuthor = "rag-k", scriptAuthorKind = "key")

    private val httpTap = base.copy(scriptPath = null, packages = null, scriptKind = "http", endpointUrl = "https://a.example.org/tap")

    private val repoTap =
        base.copy(scriptPath = null, scriptStorage = "github", scriptRepoPath = "datris-taps/orders-feed.py", scriptCommitSha = "abc1234")

    private def stamped(t: TapConfig, author: String, kind: String): TapConfig = t.copy(scriptAuthor = author, scriptAuthorKind = kind)

    // ================================================================ codeChanged (moved from TapLastEditor.scriptChanged)

    test("codeChanged: a create, and a change of kind, endpoint, storage, object, repository path, commit or packages, is a code change") {
        assert(TapScriptAuthor.codeChanged(null, base, "created"))
        val changed = Seq(
            "kind" -> (base, httpTap),
            "endpoint" -> (httpTap, httpTap.copy(endpointUrl = "https://b.example.org/tap")),
            "object" -> (base, base.copy(scriptPath = "tap-scripts/orders-feed_bbbb2222.py")),
            "repository path" -> (repoTap, repoTap.copy(scriptRepoPath = "datris-taps/other.py")),
            "commit" -> (repoTap, repoTap.copy(scriptCommitSha = "def5678")),
            "packages" -> (base, base.copy(packages = jl("pandas"))),
            "storage without the move note" -> (repoTap, base)
        )
        for ((what, (a, b)) <- changed) assert(TapScriptAuthor.codeChanged(a, b, "updated"), what)
    }

    test("codeChanged: cron, catalog, target, secret, description, tags, enabled and owner are not code; null and empty packages are the same") {
        val same = Seq(
            "cron" -> base.copy(cronExpression = "0 0 * * * ?"),
            "catalog" -> base.copy(catalog = "Revenue"),
            "target" -> base.copy(targetPipeline = "rev-orders"),
            "secret" -> base.copy(secretName = "orders-secret"),
            "description" -> base.copy(description = "x"),
            "tags" -> base.copy(tags = jl("t")),
            "enabled" -> base.copy(enabled = false),
            "owner" -> base.copy(createdByKeyLabel = "rag-k")
        )
        for ((what, b) <- same) assert(!TapScriptAuthor.codeChanged(base, b, "updated"), what)
        assert(!TapScriptAuthor.codeChanged(base.copy(packages = null), base.copy(packages = jl()), "updated"))
    }

    test("codeChanged: a storage move of the same bytes (the server's own note) is not a code change; a take-over is one") {
        assert(!TapScriptAuthor.codeChanged(repoTap, base, TapLastEditor.StorageMoveNotePrefix + "minio"))
        assert(TapScriptAuthor.codeChanged(base, base, TapLastEditor.TakeOverNote))
    }

    // ================================================================ settle: the code did not change

    test("a save that changes only the cron, catalog, target or secret keeps the author") {
        val edits = Seq(
            "cron" -> byK.copy(cronExpression = "0 0 * * * ?"),
            "catalog" -> byK.copy(catalog = "Revenue"),
            "target" -> byK.copy(targetPipeline = "rev-orders"),
            "secret" -> byK.copy(secretName = "orders-secret")
        )
        for ((what, edit) <- edits) {
            // whether or not the lane stamped its caller, the author is kept
            for (incoming <- Seq(edit, stamped(edit, "session:ed", "user"))) {
                val out = TapScriptAuthor.settle(byK, incoming, "updated", "ed")
                assert(pair(out) == ("rag-k", "key"), what + ": " + pair(out))
            }
        }
    }

    test("settle changes nothing but the author pair") {
        val incoming = stamped(byK.copy(cronExpression = "0 0 * * * ?", description = "edited", scriptPath = "tap-scripts/x_1.py"), "session:ed", "user")
        val out = TapScriptAuthor.settle(byK, incoming, "updated", "ed")
        assert(out.copy(scriptAuthor = null, scriptAuthorKind = null) == incoming.copy(scriptAuthor = null, scriptAuthorKind = null))
    }

    // ================================================================ settle: the code changed

    test("a save that changes packages, the endpoint of an HTTP tap, or the script kind records its caller") {
        val changes = Seq(
            "packages" -> (byK, byK.copy(packages = jl("pandas"))),
            "endpoint" -> (stamped(httpTap, "rag-k", "key"), httpTap.copy(endpointUrl = "https://b.example.org/tap")),
            "script kind" -> (byK, httpTap)
        )
        for ((what, (stored, edit)) <- changes) {
            val asUser = TapScriptAuthor.settle(stored, stamped(edit, "session:ed", "user"), "updated", "ed")
            assert(pair(asUser) == ("session:ed", "user"), what + " by a signed-in user: " + pair(asUser))
            val asKey = TapScriptAuthor.settle(stored, stamped(edit, "mcp-agent", "key"), "updated", "mcp-agent")
            assert(pair(asKey) == ("mcp-agent", "key"), what + " by a key: " + pair(asKey))
            // the save copied the stored pair onto its body before the lane stamped (or a lane forgot to stamp)
            val carried =
                TapScriptAuthor.settle(stored, edit.copy(scriptAuthor = stored.scriptAuthor, scriptAuthorKind = stored.scriptAuthorKind), "updated", "ed")
            assert(carried.scriptAuthor == "ed", what + " with the stored pair carried: " + pair(carried))
        }
    }

    test("a take-over of the same content records the caller and changes nothing else") {
        val incoming = stamped(byK, "mcp-agent", "key")
        val out = TapScriptAuthor.settle(byK, incoming, TapLastEditor.TakeOverNote, "mcp-agent")
        assert(pair(out) == ("mcp-agent", "key"))
        assert(out.copy(scriptAuthor = "rag-k", scriptAuthorKind = "key") == byK, "nothing else changed")
        val unstamped = TapScriptAuthor.settle(byK, byK, TapLastEditor.TakeOverNote, "mcp-agent")
        assert(unstamped.scriptAuthor == "mcp-agent", pair(unstamped).toString)
    }

    test("a storage move keeps the author") {
        val stored = stamped(repoTap, "rag-k", "key")
        val moved = stamped(base.copy(scriptPath = "tap-scripts/orders-feed_cccc3333.py"), "session:ed", "user")
        val out = TapScriptAuthor.settle(stored, moved, TapLastEditor.StorageMoveNotePrefix + "minio", "ed")
        assert(pair(out) == ("rag-k", "key"), pair(out).toString)
    }

    test("a drift pull records the puller") {
        val stored = stamped(repoTap, "rag-k", "key")
        val pulled = stamped(repoTap.copy(scriptCommitSha = "fff9999"), "puller", "key")
        assert(pair(TapScriptAuthor.settle(stored, pulled, "pulled external commit fff9999", "puller")) == ("puller", "key"))
        val unstamped =
            TapScriptAuthor.settle(stored, repoTap.copy(scriptCommitSha = "fff9999", scriptAuthor = "rag-k", scriptAuthorKind = "key"), "pulled", "puller")
        assert(unstamped.scriptAuthor == "puller", pair(unstamped).toString)
    }

    test("a version restore records the restorer and never the snapshot's author") {
        val live = byK
        val snap = stamped(base.copy(scriptPath = "tap-scripts/orders-feed_0ld00001.py", createdByKeyLabel = "old-owner"), "session:old", "user")
        // Decision 6: the candidate takes the live pair, never the snapshot's
        val candidate = EntityVersionAPIController.tapRestoreCandidate(live.name, snap, live)
        assert(pair(candidate) == ("rag-k", "key"), "the candidate carries the snapshot's author: " + pair(candidate))
        // the restorer (stamped by the lane, or not) becomes the author when the restored code differs
        val stampedOut = TapScriptAuthor.settle(live, stamped(candidate, "restorer", "key"), "restored version 2", "restorer")
        assert(pair(stampedOut) == ("restorer", "key"), pair(stampedOut).toString)
        val unstampedOut = TapScriptAuthor.settle(live, candidate, "restored version 2", "restorer")
        assert(unstampedOut.scriptAuthor == "restorer" && unstampedOut.scriptAuthorKind != "user", pair(unstampedOut).toString)
        // the same code restored keeps the live author
        val sameCode = EntityVersionAPIController.tapRestoreCandidate(live.name, snap.copy(scriptPath = live.scriptPath), live)
        assert(pair(TapScriptAuthor.settle(live, stamped(sameCode, "restorer", "key"), "restored version 2", "restorer")) == ("rag-k", "key"))
    }

    test("a recovery-agent fix and its revert keep the author") {
        val fixed = byK.copy(scriptPath = "tap-scripts/orders-feed_f1x30001.py")
        for (incoming <- Seq(fixed, stamped(fixed, ai.datris.incident.RecoveryKey.Label, "key"))) {
            val fix = TapScriptAuthor.settle(byK, incoming, "script fixed (incident inc_1)", ai.datris.incident.RecoveryKey.Label)
            assert(pair(fix) == ("rag-k", "key"), "fix: " + pair(fix))
            val revert = TapScriptAuthor.settle(fix, byK, "reverted to version 3 (incident inc_1)", ai.datris.incident.RecoveryKey.Label)
            assert(pair(revert) == ("rag-k", "key"), "revert: " + pair(revert))
        }
        // an unrecorded tap stays unrecorded (it degrades to v1.65.0's reading, never to a platform author)
        val unrecorded = TapScriptAuthor.settle(base, fixed.copy(scriptAuthor = null, scriptAuthorKind = null), "script fixed", "recovery-agent")
        assert(pair(unrecorded) == ((null, null)), pair(unrecorded).toString)
    }

    test("a create by the platform's own identity records none") {
        for (platform <- Seq("ui", "system", "agent", "anonymous", ai.datris.incident.RecoveryKey.Label)) {
            val out = TapScriptAuthor.settle(null, base, "created", platform)
            assert(out.scriptAuthorKind == "none", platform + ": " + pair(out))
        }
        // a create by a person or key records it
        assert(pair(TapScriptAuthor.settle(null, stamped(base, "rag-k", "key"), "created", "rag-k")) == ("rag-k", "key"))
        assert(pair(TapScriptAuthor.settle(null, stamped(base, "session:ada", "user"), "created", "ada")) == ("session:ada", "user"))
    }

    test("a versioned write whose caller did not stamp records the actor as history, never the previous author") {
        val stored = stamped(base, "session:ada", "user")
        // the save copied the stored pair onto its body, and no lane stamped the caller
        val edit = stored.copy(scriptPath = "tap-scripts/orders-feed_dddd4444.py")
        val bare = TapScriptAuthor.settle(stored, edit, "updated", "rag-k")
        assert(pair(bare) == ("rag-k", "history"), pair(bare).toString)
        val session = TapScriptAuthor.settle(stored, edit, "updated", "session:bob")
        assert(pair(session) == ("session:bob", "user"), pair(session).toString)
        // a pair naming someone else than the actor is never taken
        val forged = TapScriptAuthor.settle(stored, stamped(edit, "evil-key", "key"), "updated", "rag-k")
        assert(pair(forged) == ("rag-k", "history"), pair(forged).toString)
    }

    // ================================================================ settle inside the real versioned writer

    test("a versioned write settles the author on the tap it re-reads, and the version snapshot carries the pair") {
        val w = new TapScriptAuthorWorld
        w.put(stamped(base, "session:ada", "user"))
        w.versioned(w.tap(base.name).copy(scriptPath = "tap-scripts/orders-feed_eeee5555.py"), "updated", "rag-k")
        assert(w.pair(base.name) == ("rag-k", "history"), w.pair(base.name).toString)
        val cfg = JsonParser.parseString(w.versionsOf(base.name).last.config).getAsJsonObject
        assert(cfg.get("scriptAuthor").getAsString == "rag-k" && cfg.get("scriptAuthorKind").getAsString == "history", cfg.toString)
        // a non-code write by another identity keeps it, even with another pair in its body
        w.versioned(stamped(w.tap(base.name).copy(cronExpression = "0 0 * * * ?"), "session:ed", "user"), "updated", "ed")
        assert(w.pair(base.name) == ("rag-k", "history"), w.pair(base.name).toString)
    }

    test("pin: a version's createdBy keeps its form (bare username, key label, session:<approver>)") {
        val w = new TapScriptAuthorWorld
        w.versioned(stamped(base, "session:ada", "user"), "created", "ada")
        assert(w.versionsOf(base.name).map(_.createdBy) == List("ada"))
    }

    // ================================================================ the v1.65.0 lapse

    test("60 platform-authored versions after a limited key's script change leave the run held to that key") {
        assert(DatrisEnvironment.current.versionCap == 50)
        installLiveIdentities()
        val w = new TapScriptAuthorWorld
        val created = w.versioned(stamped(base.copy(createdByKeyLabel = "session:ada"), "sales-reader", "key"), "created", "sales-reader")
        assert(created.version == 1)
        for (i <- 1 to 60) w.versioned(w.tap(base.name).copy(description = "nightly " + i), "updated", "ui")
        assert(w.versionsOf(base.name).size == 50, "the history was pruned to the cap")
        assert(w.versionsOf(base.name).forall(_.createdBy == "ui"), "the key's version left the kept history")
        assert(w.pair(base.name) == ("sales-reader", "key"), w.pair(base.name).toString)
        // the story's lookup answers from the tap, not the pruned history
        assert(w.lookup.identitiesWith(w.tap(base.name), findUser, keys.get) == List(Resolved(salesReader)))
        // and the run is held to it (v1.65.0: Unknown, held to the owner only)
        val fx = new RunFx(w)
        val held = TapRunner.heldTo(w.tap(base.name), "run", None, fx)
        assert(held.reads.map(_.label).contains("sales-reader"), held.reads.map(_.label).toString)
        val cb = callback(w.tap(base.name), fx)
        assert(CallerVisibility.limited(cb), "held to the Sales-limited key")
        assert(cb.grants("pipeline", "read", CatalogOps.scopeContext("Sales", "session:ada")))
        assert(!cb.grants("pipeline", "read", CatalogOps.scopeContext("Finance", "session:ada")))
    }

    /** Run effects whose last editor (unrecorded taps) is v1.65.0's derivation over `w`. */
    private class RunFx(w: TapScriptAuthorWorld) extends TapRunner.Effects {
        override def writeTap(t: TapConfig): Unit = ()
        override def readState(tapName: String): String = null
        override def commitState(state: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = ()
        override def readPipeline(name: String): PipelineConfig = null
        override def submit(s: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = "pt"
        override def resolveOwner(label: String): Resolution = if (label == null) Full else TapPrincipal.resolveEnforcedWith(label, findUser, keys.get)
        override def resolveLastEditor(tapName: String): List[Resolution] = w.fallback.identitiesWith(tapName, findUser, keys.get)
    }

    private def callback(t: TapConfig, fx: TapRunner.Effects): ResolvedKey = {
        val token = TapRunTokens.issue(t.name, None, 60, TapRunner.heldTo(t, "run", None, fx))
        try TapRunTokens.resolve(token).getOrElse(fail("the run token does not resolve"))
        finally TapRunTokens.revoke(token)
    }

    // ================================================================ the lookup: a recorded tap reads no version rows

    test("a recorded author is answered from the tap with no version read; an unrecorded tap falls back to v1.65.0's derivation") {
        val w = new TapScriptAuthorWorld
        w.versioned(base, "created", "rag-k")
        for (
            (recorded, expected) <- Seq(
                stamped(base, "rag-k", "key") -> List("rag-k"),
                stamped(base, "session:ada", "user") -> List("session:ada"),
                stamped(base, "rag-k", "history") -> List("rag-k"),
                stamped(base, null, "none") -> Nil
            )
        ) {
            val before = w.versionReads
            assert(w.lookup.outcome(recorded).authors == expected, recorded.scriptAuthorKind)
            assert(w.versionReads == before, recorded.scriptAuthorKind + ": version rows read for a recorded tap")
        }
        val unrecorded = base.copy(scriptAuthor = null, scriptAuthorKind = null)
        assert(w.lookup.outcome(unrecorded) == new TapLastEditor.Lookup(w.store).outcome(base.name))
        assert(w.versionReads > 0)
    }

    // ================================================================ who a kind stands for

    test("a script store by an API key whose label is also a username records the key, and the run is held to the key") {
        installLiveIdentities()
        val w = new UploadWorld(byK.copy(createdByKeyLabel = "session:ada"))
        val r = w.store(keyRequest(sharedKey), "def fetch():\n    return [{'a': 2}]")
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(w.world.pair(base.name) == ("shared", "key"), w.world.pair(base.name).toString)
        // the kind decides: the key, not the user of that name (v1.65.0's bare-name rule picks the user)
        assert(TapPrincipal.authorWith("shared", "key", findUser, keys.get) == List(Resolved(sharedKey)))
        assert(w.world.lookup.identitiesWith(w.world.tap(base.name), findUser, keys.get) == List(Resolved(sharedKey)))
        val held = TapRunner.heldTo(w.world.tap(base.name), "run", None, new RunFx(w.world))
        assert(held.reads.map(_.label).contains("shared") && !held.reads.map(_.label).contains("session:shared"), held.reads.map(_.label).toString)
        assert(!CallerVisibility.holdsAny(callback(w.world.tap(base.name), new RunFx(w.world)), "query", "postgres"), "held to the key's missing query")
    }

    // Re-pinned by plans/stories/tap-run-warned-rules-enforced.md (E6 b enforced for kind history): was
    // "history reads a bare name as v1.65.0 does" (the user of that name only, editorEnforcedWith).
    test("authorWith: user and key are one identity each; history reads a bare name by the one editor rule (user and key); none is nobody") {
        assert(TapPrincipal.authorWith("session:shared", "user", findUser, keys.get) == List(Resolved(APIKeyValidator.resolveFromSession(sharedUser))))
        assert(TapPrincipal.authorWith("shared", "history", findUser, keys.get) == TapPrincipal.editorWith("shared", findUser, keys.get))
        assert(
            TapPrincipal.authorWith("shared", "history", findUser, keys.get) ==
                List(Resolved(APIKeyValidator.resolveFromSession(sharedUser)), Resolved(sharedKey))
        )
        assert(TapPrincipal.authorWith("sales-reader", "history", findUser, keys.get) == List(Resolved(salesReader)))
        assert(TapPrincipal.authorWith(null, "none", findUser, keys.get) == Nil)
    }

    test("a script store by a signed-in user records session:<user> with kind user") {
        installLiveIdentities()
        ScopeDenialFixtures.install(keysOn.copy(useUserAuth = true, userTableName = "test-user"))
        UserContext.set(ada)
        val w = new UploadWorld(byK)
        val r = w.store(sessionRequest(ada), "def fetch():\n    return [{'a': 3}]")
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(w.world.pair(base.name) == ("session:ada", "user"), w.world.pair(base.name).toString)
        assert(w.world.versionsOf(base.name).last.createdBy == "ada", "the version's createdBy keeps its form")
    }

    test("VersionActor.author: a signed-in user is session:<user> of kind user, a key its label of kind key; resolve is unchanged") {
        ScopeDenialFixtures.install(keysOn.copy(useUserAuth = true, userTableName = "test-user"))
        UserContext.set(ada)
        val user = sessionRequest(ada)
        assert(VersionActor.author(user) == ("session:ada", "user"))
        assert(VersionActor.resolve(user) == "ada")
        UserContext.clear()
        val key = keyRequest(sharedKey)
        assert(VersionActor.author(key) == ("shared", "key"))
        assert(VersionActor.resolve(key) == "shared")
    }

    // ================================================================ the script store lane over the real versioned writer

    private def keyRequest(rk: ResolvedKey): HttpServletRequest = ScopeDenialFixtures.request(rk, "POST", "/api/v1/tap/script")._1
    private def sessionRequest(u: User): HttpServletRequest =
        ScopeDenialFixtures.request(APIKeyValidator.resolveFromSession(u), "POST", "/api/v1/tap/script")._1

    private val Script = "def fetch():\n    return [{'a': 1}]"

    private class UploadWorld(initial: TapConfig) {
        val world = new TapScriptAuthorWorld
        world.put(initial)
        world.versions += EntityVersion(
            EntityVersionIO.docKey(initial.name, 1),
            initial.name,
            1,
            new com.google.gson.Gson().toJson(initial.copy(version = 1)),
            initial.scriptPath,
            "created",
            "2026-01-01 00:00:00",
            "rag-k"
        )
        val files: mutable.Map[String, String] = mutable.Map(initial.scriptPath -> Script)
        var stores = 0
        private val builtIn = new CodeStore {
            val storage = "minio"
            override def readScript(ref: ScriptRef): Option[String] = Option(ref).flatMap(r => Option(r.scriptPath)).flatMap(files.get)
            override def storeScript(name: String, script: String, prior: ScriptRef, actor: String): StoredScript = {
                stores += 1
                val key = "tap-scripts/" + name + "_" + "%08x".format(0xc0 + stores) + ".py"
                files(key) = script
                StoredScript("minio", scriptPath = key)
            }
            override def deleteScript(ref: ScriptRef): Unit = ()
            override def scriptExists(ref: ScriptRef): Boolean = readScript(ref).isDefined
        }
        private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")
        val io: TapAPIController.TapScriptUploadIO = TapAPIController.TapScriptUploadIO(
            readTap = world.tap,
            allTaps = () => world.taps.synchronized(world.taps.values.toList),
            repoConfig = () => None,
            storeFor = (_, _) => new TapCodeStore { protected val underlying: CodeStore = builtIn },
            write = t => { world.put(t); () },
            writeVersioned = world.versioned,
            loadAll = () => (world.taps.synchronized(world.taps.values.toList), Seq(salesOrders)),
            readPipeline = n => if (n == salesOrders.name) salesOrders else null
        )
        def store(request: HttpServletRequest, script: String, takeOver: Boolean = false) = {
            val body = new java.util.HashMap[String, String]()
            body.put("tapName", initial.name)
            if (script != null) body.put("script", script)
            if (takeOver) body.put("takeOverScript", "true")
            new TapAPIController().storeScriptWith(body, request, io)
        }
    }

    test("a take-over of the same content through POST /tap/script records the caller and changes nothing else") {
        val w = new UploadWorld(byK)
        val before = w.world.tap(base.name)
        val r = w.store(keyRequest(mcpAgent), Script, takeOver = true)
        assert(r.getStatusCode.value == 200, r.getBody)
        val after = w.world.tap(base.name)
        assert(w.world.pair(base.name) == ("mcp-agent", "key"), w.world.pair(base.name).toString)
        assert(w.stores == 0, "nothing was stored")
        assert(
            after.copy(version = before.version, updatedAt = before.updatedAt, scriptAuthor = "rag-k", scriptAuthorKind = "key") == before,
            "nothing else changed: " + after
        )
    }

    test("the same content stored again without takeOverScript writes nothing") {
        val w = new UploadWorld(byK)
        val versionsBefore = w.world.versions.size
        val r = w.store(keyRequest(mcpAgent), Script)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(w.world.tapWrites.get == 0 && w.world.versions.size == versionsBefore && w.stores == 0, "something was written")
        assert(w.world.pair(base.name) == ("rag-k", "key"))
    }
}
