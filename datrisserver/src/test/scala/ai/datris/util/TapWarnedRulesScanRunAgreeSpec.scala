package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{ScopeDenialFixtures, TapPrincipal}
import ai.datris.model._
import ai.datris.util.DoctorService.TapOwnerScopeCheck
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

/** Story: the four tap-run rules `datris doctor` warned about in v1.65.0 are
  * enforced (plans/stories/tap-run-warned-rules-enforced.md, Step 6, with
  * the owner's D2 (a) ruling: the skip is removed, so every reason is
  * listed). For every tap the `tap.owner_scope` scan lists in a refused
  * group ([[TapOwnerScopeCheck.Refused]]), the run rule refuses its feed or
  * holds its callback reads; and the reverse: a tap the run refuses or holds
  * is listed in a refused group. API keys on, enforce mode; every tap's last
  * run used the callback (the editor groups are listed only then, story
  * finding 6).
  *
  * Both sides read the same users and keys: the scan through
  * [[TapOwnerScopeScan.scanWith]] over [[TapOwnerScopeScan.Stores]]; the run
  * through the PRODUCTION Effects defaults (`resolveOwner` =
  * `TapPrincipal.resolve`, `resolveScriptAuthor` over the live stores), with
  * users answered by `UserStore.dbOverride` and keys by
  * `APIKeyValidator.resolveByLabelOverride`. An unrecorded tap's version
  * author is read, on both sides, from one fake version store through
  * [[TapLastEditor.Lookup]] (the run's `resolveLastEditor` is
  * `TapLastEditor.live.identities` in production). Lead ruling after
  * tap-script-author-field: the author is resolved through the stored author
  * and its kind; a recorded `user` / `key` is never ambiguous. */
class TapWarnedRulesScanRunAgreeSpec extends AnyFunSuite with BeforeAndAfterEach {

    private var saved: DatrisEnvironment = _
    private var savedDb: NoSQLDbUtility = _
    private var savedKeys: String => Option[ResolvedKey] = _

    // ---------------------------------------------------------------- identities

    private val ada = User("ada", "h", User.RoleAdmin, null, null, null)
    private val shared = User("shared", "h", User.RoleEditor, null, null, null)
    private val users = List(ada, shared)

    private val ragBuilder = ScopeDenialFixtures.key(
        "rag-builder",
        "pipeline:create",
        "pipeline:read",
        "pipeline:run:owner=self",
        "tap:create",
        "tap:read",
        "tap:run:owner=self",
        "document:upload",
        "search:vector",
        "job:read"
    )

    /** The key of the same name as the user `shared`: holds no query. */
    private val sharedKey = ScopeDenialFixtures.key("shared", "pipeline:read", "tap:read", "tap:update", "metadata:read", "search:vector")

    /** A key issued as `anonymous` before such labels were refused: limited to Sales, holds no query. */
    private val anonymousKey =
        ScopeDenialFixtures.key("anonymous", "pipeline:read:catalog=Sales", "pipeline:run:catalog=Sales", "tap:read:catalog=Sales", "tap:create:catalog=Sales")

    private val keys = List(ragBuilder, sharedKey, anonymousKey)

    private val pipelines: Map[String, PipelineConfig] = Seq(
        PipelineConfig(name = "finance-ledger", catalog = "Finance", createdByKeyLabel = "session:ada"),
        PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada"),
        PipelineConfig(name = "rag-docs", catalog = "Docs", createdByKeyLabel = "rag-builder")
    ).map(p => p.name -> p).toMap

    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        ScopeDenialFixtures.install(ScopeDenialFixtures.auditEnv()) // API keys on
        AuditLog.sinkOverride = (_: AuditEntry) => ()
        savedDb = UserStore.dbOverride
        savedKeys = APIKeyValidator.resolveByLabelOverride
        val db = new InMemoryUserDb
        users.foreach(db.put)
        UserStore.dbOverride = db
        APIKeyValidator.resolveByLabelOverride = l => keys.find(_.label == l)
    }

    override def afterEach(): Unit = {
        UserStore.dbOverride = savedDb
        APIKeyValidator.resolveByLabelOverride = savedKeys
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(saved)
    }

    // ---------------------------------------------------------------- taps

    private def tap(name: String, owner: String, target: String, author: String = null, kind: String = TapScriptAuthor.KindNone) =
        TapConfig(
            name = name,
            description = "d",
            targetPipeline = target,
            scriptPath = "tap-scripts/" + name + "_1a2b3c4d.py",
            catalog = "Sales",
            createdByKeyLabel = owner,
            cronExpression = "0 0 * * * ?",
            lastRunUsedCallback = true,
            scriptAuthor = author,
            scriptAuthorKind = kind
        )

    /** Unrecorded taps' version authors (the only version of each). */
    private val versionAuthors: Map[String, String] = Map("u-gone-editor" -> "departed", "u-shared-name" -> "shared", "u-control" -> "ada")

    private val taps: List[TapConfig] = List(
        // E9: a load-checked, not limited owner aimed at a pipeline it did not create
        tap("e9-feed", "rag-builder", "finance-ledger"),
        // E6 (d), recorded key that was revoked / recorded user that was deleted / history name that is neither
        tap("gone-key", "session:ada", "sales-orders", "revoked-agent", TapScriptAuthor.KindKey),
        tap("gone-user", "session:ada", "sales-orders", "session:departed", TapScriptAuthor.KindUser),
        tap("gone-history", "session:ada", "sales-orders", "departed", TapScriptAuthor.KindHistory),
        // E6 (b), kind history
        tap("shared-history", "session:ada", "sales-orders", "shared", TapScriptAuthor.KindHistory),
        // E7: owner anonymous, a live key of that name that may not load and reads less
        tap("anon-owned", "anonymous", "finance-ledger"),
        // unrecorded: E6 (d), E6 (b), and a control
        tap("u-gone-editor", "session:ada", "sales-orders", null, null),
        tap("u-shared-name", "session:ada", "sales-orders", null, null),
        tap("u-control", "session:ada", "sales-orders", null, null),
        // controls: neither listed nor refused nor held
        tap("control-admin", "session:ada", "sales-orders", "session:ada", TapScriptAuthor.KindUser),
        tap("control-recorded-user", "session:ada", "sales-orders", "session:shared", TapScriptAuthor.KindUser),
        tap("control-rag-own", "session:ada", "rag-docs")
    )

    private val versionStore = new TapLastEditor.Lookup(new TapLastEditor.Store {
        def head(tapName: String): Option[TapLastEditor.Head] = versionAuthors.get(tapName).map(a => TapLastEditor.Head(1, "2026-12-01 10:00:00", a))
        def newest(tapName: String, limit: Int): List[TapLastEditor.Snapshot] =
            versionAuthors.get(tapName).toList.map(a => TapLastEditor.Snapshot(1, "2026-12-01 10:00:00", a, "created", taps.find(_.name == tapName).orNull))
    })

    // ---------------------------------------------------------------- the two sides

    private object Stores extends TapOwnerScopeScan.Stores {
        def taps(): List[TapConfig] = TapWarnedRulesScanRunAgreeSpec.this.taps
        def users(): List[User] = TapWarnedRulesScanRunAgreeSpec.this.users
        def keys(): APIKeyValidator.KeyDirectory = new APIKeyValidator.KeyDirectory {
            def byLabel(label: String): Option[ResolvedKey] = TapWarnedRulesScanRunAgreeSpec.this.keys.find(_.label == label)
            def all(): List[ResolvedKey] = TapWarnedRulesScanRunAgreeSpec.this.keys
        }
        def readPipeline(name: String): PipelineConfig = pipelines.get(name).orNull
        def latestAuthor(tapName: String): Option[String] = versionStore.lastScriptAuthors(tapName).headOption
        override def lastScriptAuthors(tapName: String): List[String] = versionStore.lastScriptAuthors(tapName)
        override def scriptAuthorOutcome(tapName: String): TapLastEditor.Outcome = versionStore.outcome(tapName)
    }

    /** The production Effects defaults for the owner and the recorded author. */
    private object Fx extends TapRunner.Effects {
        override def writeTap(tap: TapConfig): Unit = ()
        override def readState(tapName: String): String = null
        override def commitState(state: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = ()
        override def readPipeline(name: String): PipelineConfig = pipelines.get(name).orNull
        override def submit(s: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = "pt"
        // as TapLastEditor.live.identities(tapName), over this spec's version store
        override def resolveLastEditor(tapName: String): List[TapPrincipal.Resolution] =
            versionStore.identitiesWith(tapName, n => UserStore.find(n), l => APIKeyValidator.resolveByLabel(l))
    }

    private def refusedGroups(res: TapOwnerScopeScan.Result, name: String): Set[String] =
        res.findings.filter(f => f.tap == name && TapOwnerScopeCheck.Refused.contains(f.group)).map(_.group).toSet

    private def runRefusesOrHolds(t: TapConfig): (Boolean, Boolean) =
        (TapRunner.feedRefusal(t, Fx).isDefined, TapRunner.heldTo(t, "run", None, Fx).narrows)

    // ================================================================ the agreement

    test("every tap the scan lists in a refused group is refused or held by the run rule") {
        val res = TapOwnerScopeScan.scanWith(Stores)
        assert(res.unreadable.isEmpty, res.toString)
        for (t <- taps if refusedGroups(res, t.name).nonEmpty) {
            val (refused, held) = runRefusesOrHolds(t)
            assert(refused || held, t.name + " is listed as " + refusedGroups(res, t.name) + " but the run neither refuses nor holds it")
        }
    }

    test("every tap the run refuses or holds is listed by the scan in a refused group") {
        val res = TapOwnerScopeScan.scanWith(Stores)
        for (t <- taps) {
            val (refused, held) = runRefusesOrHolds(t)
            if (refused || held)
                assert(
                    refusedGroups(res, t.name).nonEmpty,
                    t.name + ": the run " + (if (refused) "refuses its feed" else "holds its reads") + " but the doctor row lists it as " +
                        res.findings.filter(_.tap == t.name).map(_.group)
                )
        }
    }

    test("each warned case is refused or held, and each control is neither listed nor refused nor held") {
        val res = TapOwnerScopeScan.scanWith(Stores)
        val expected = Map(
            "e9-feed" -> "refused",
            "anon-owned" -> "refused",
            "gone-key" -> "held",
            "gone-user" -> "held",
            "gone-history" -> "held",
            "shared-history" -> "held",
            "u-gone-editor" -> "held",
            "u-shared-name" -> "held"
        )
        for ((name, what) <- expected) {
            val t = taps.find(_.name == name).get
            val (refused, held) = runRefusesOrHolds(t)
            if (what == "refused") assert(refused, name + ": the push run is not refused")
            else assert(held, name + ": the run's callback reads are not held")
            assert(refusedGroups(res, name).nonEmpty, name + ": not listed in a refused group: " + res.findings.filter(_.tap == name))
        }
        for (name <- Seq("u-control", "control-admin", "control-recorded-user", "control-rag-own")) {
            val t = taps.find(_.name == name).get
            assert(runRefusesOrHolds(t) == ((false, false)), name)
            assert(res.findings.forall(_.tap != name), name + ": " + res.findings.filter(_.tap == name))
        }
    }
}
