package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{CallerVisibility, ScopeDenialFixtures, TapPrincipal}
import ai.datris.model._
import ai.datris.util.DoctorService._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

/** Review follow-up on plans/stories/tap-run-warned-rules-enforced.md: the
  * both-ways agreement of [[TapWarnedRulesScanRunAgreeSpec]] (enforce mode,
  * API keys on) also holds with API keys off and under
  * `CAPABILITY_ENFORCEMENT=log-only`. Per tap, the `tap.owner_scope` row over
  * that tap alone is an error exactly when the run applies a refusal or a
  * hold:
  *  - API keys off: the run refuses its feed (E9 still applies; nothing is
  *    read-narrowed and no key store is asked for `anonymous`);
  *  - log-only (API keys on): the run refuses its feed, or holds its reads by
  *    an identity that is limited (catalog or ownership limits, including the
  *    no pipeline or tap read for an author that no longer exists); a hold only by a
  *    missing capability is logged, not applied, and the row is a warning.
  * Both sides read the same users and keys, as in the enforce-mode spec. */
class TapWarnedRulesScanRunAgreeModesSpec extends AnyFunSuite with BeforeAndAfterEach {

    private var saved: DatrisEnvironment = _
    private var savedDb: NoSQLDbUtility = _
    private var savedKeys: String => Option[ResolvedKey] = _

    private val ada = User("ada", "h", User.RoleAdmin, null, null, null)
    private val shared = User("shared", "h", User.RoleEditor, null, null, null)
    private val limsh = User("limsh", "h", User.RoleEditor, null, null, null)
    private val users = List(ada, shared, limsh)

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

    /** Same name as the user `shared`: holds no query (a capability-only narrowing). */
    private val sharedKey = ScopeDenialFixtures.key("shared", "pipeline:read", "tap:read", "tap:update", "metadata:read", "search:vector")

    /** Same name as the user `limsh`: limited to catalog Sales (a narrowing by limits). */
    private val limshKey =
        ScopeDenialFixtures.key("limsh", "pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "query:*", "metadata:read", "search:vector")

    /** Issued as `anonymous` before such labels were refused: limited to Sales. */
    private val anonymousKey =
        ScopeDenialFixtures.key("anonymous", "pipeline:read:catalog=Sales", "pipeline:run:catalog=Sales", "tap:read:catalog=Sales", "tap:create:catalog=Sales")

    private val keys = List(ragBuilder, sharedKey, limshKey, anonymousKey)

    private val pipelines: Map[String, PipelineConfig] = Seq(
        PipelineConfig(name = "finance-ledger", catalog = "Finance", createdByKeyLabel = "session:ada"),
        PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada"),
        PipelineConfig(name = "rag-docs", catalog = "Docs", createdByKeyLabel = "rag-builder")
    ).map(p => p.name -> p).toMap

    private def env(keysOn: Boolean): DatrisEnvironment = ScopeDenialFixtures.auditEnv().copy(useApiKeys = keysOn)

    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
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

    private val versionAuthors: Map[String, String] = Map("u-gone-editor" -> "departed", "u-shared-name" -> "shared", "u-control" -> "ada")

    private val taps: List[TapConfig] = List(
        tap("e9-feed", "rag-builder", "finance-ledger"),
        tap("e9-own", "rag-builder", "rag-docs"),
        tap("gone-key", "session:ada", "sales-orders", "revoked-agent", TapScriptAuthor.KindKey),
        tap("gone-user", "session:ada", "sales-orders", "session:departed", TapScriptAuthor.KindUser),
        tap("gone-history", "session:ada", "sales-orders", "departed", TapScriptAuthor.KindHistory),
        tap("shared-history", "session:ada", "sales-orders", "shared", TapScriptAuthor.KindHistory),
        tap("shared-limited-history", "session:ada", "sales-orders", "limsh", TapScriptAuthor.KindHistory),
        tap("anon-owned", "anonymous", "finance-ledger"),
        tap("anon-may-load", "anonymous", "sales-orders"),
        tap("u-gone-editor", "session:ada", "sales-orders", null, null),
        tap("u-shared-name", "session:ada", "sales-orders", null, null),
        tap("u-control", "session:ada", "sales-orders", null, null),
        tap("control-admin", "session:ada", "sales-orders", "session:ada", TapScriptAuthor.KindUser)
    )

    private val versionStore = new TapLastEditor.Lookup(new TapLastEditor.Store {
        def head(tapName: String): Option[TapLastEditor.Head] = versionAuthors.get(tapName).map(a => TapLastEditor.Head(1, "2026-12-01 10:00:00", a))
        def newest(tapName: String, limit: Int): List[TapLastEditor.Snapshot] =
            versionAuthors.get(tapName).toList.map(a => TapLastEditor.Snapshot(1, "2026-12-01 10:00:00", a, "created", taps.find(_.name == tapName).orNull))
    })

    private class Stores(only: TapConfig) extends TapOwnerScopeScan.Stores {
        def taps(): List[TapConfig] = List(only)
        def users(): List[User] = TapWarnedRulesScanRunAgreeModesSpec.this.users
        def keys(): APIKeyValidator.KeyDirectory = new APIKeyValidator.KeyDirectory {
            def byLabel(label: String): Option[ResolvedKey] = TapWarnedRulesScanRunAgreeModesSpec.this.keys.find(_.label == label)
            def all(): List[ResolvedKey] = TapWarnedRulesScanRunAgreeModesSpec.this.keys
        }
        def readPipeline(name: String): PipelineConfig = pipelines.get(name).orNull
        def latestAuthor(tapName: String): Option[String] = versionStore.lastScriptAuthors(tapName).headOption
        override def lastScriptAuthors(tapName: String): List[String] = versionStore.lastScriptAuthors(tapName)
        override def scriptAuthorOutcome(tapName: String): TapLastEditor.Outcome = versionStore.outcome(tapName)
    }

    private object Fx extends TapRunner.Effects {
        override def writeTap(tap: TapConfig): Unit = ()
        override def readState(tapName: String): String = null
        override def commitState(state: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = ()
        override def readPipeline(name: String): PipelineConfig = pipelines.get(name).orNull
        override def submit(s: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = "pt"
        override def resolveLastEditor(tapName: String): List[TapPrincipal.Resolution] =
            versionStore.identitiesWith(tapName, n => UserStore.find(n), l => APIKeyValidator.resolveByLabel(l))
    }

    private val doctorSpec = new DoctorServiceSpec
    private val slots = Slots("oss/ai-primary", "oss/codegen", "oss/embedding")

    private def row(r: TapOwnerScopeScan.Result, keysOn: Boolean, logOnly: Boolean): CheckResult = {
        val p = new doctorSpec.FakeProbes() {
            override def tapOwnerScopeScan(): TapOwnerScopeScan.Result = r
            override def capabilityLogOnly(): Boolean = logOnly
            override def governanceControls(): Map[String, Boolean] =
                Map("USE_USER_AUTH" -> true, "USE_API_KEYS" -> keysOn, "USE_AUDIT_LOG" -> true, "USE_AGENT_POLICY" -> true)
        }
        DoctorService.runOne(DoctorService.checks(p, slots, "1.66.0", Map.empty).find(_.id == "tap.owner_scope").get)
    }

    /** True when the run applies a refusal or a hold in this mode. */
    private def runApplies(t: TapConfig, logOnly: Boolean): Boolean = {
        val refused = TapRunner.feedRefusal(t, Fx).isDefined
        val held = TapRunner.heldTo(t, "run", None, Fx)
        val holds =
            if (logOnly) (held.reads ++ held.limits).exists(rk => rk != null && CallerVisibility.limited(rk))
            else held.narrows
        refused || holds
    }

    private def agree(keysOn: Boolean, logOnly: Boolean, expected: Map[String, Boolean]): Unit = {
        ScopeDenialFixtures.install(env(keysOn))
        for (t <- taps) {
            val res = TapOwnerScopeScan.scanWith(new Stores(t))
            assert(res.unreadable.isEmpty, t.name + ": " + res)
            val r = row(res, keysOn, logOnly)
            val doctorError = r.status == "error"
            val run = runApplies(t, logOnly)
            assert(
                doctorError == run,
                t.name + ": doctor " + r.status + " (" + res.findings.map(_.group) + ") but the run " + (if (run) "applies"
                                                                                                         else "does not apply") + " a refusal or hold"
            )
            expected.get(t.name).foreach(e => assert(run == e, t.name + ": expected the run to " + (if (e) "" else "not ") + "refuse or hold"))
        }
    }

    test("API keys off: the row is an error exactly for the taps the run refuses (E9 only; nothing is held, no anonymous key is read)") {
        agree(
            keysOn = false,
            logOnly = false,
            Map(
                "e9-feed" -> true,
                "e9-own" -> false,
                "gone-key" -> false,
                "gone-user" -> false,
                "gone-history" -> false,
                "shared-history" -> false,
                "shared-limited-history" -> false,
                "anon-owned" -> false,
                "u-gone-editor" -> false,
                "u-shared-name" -> false,
                "u-control" -> false,
                "control-admin" -> false
            )
        )
    }

    test("log-only: the row is an error exactly for the taps the run refuses or holds by limits; a capability-only hold is a warning") {
        agree(
            keysOn = true,
            logOnly = true,
            Map(
                "e9-feed" -> true,
                "gone-key" -> true,
                "gone-user" -> true,
                "gone-history" -> true,
                "u-gone-editor" -> true,
                "shared-limited-history" -> true,
                "anon-owned" -> true,
                "shared-history" -> false,
                "u-shared-name" -> false,
                "u-control" -> false,
                "control-admin" -> false
            )
        )
    }

    test("enforce mode, keys on, per tap: the same agreement (the extra taps of this spec)") {
        agree(
            keysOn = true,
            logOnly = false,
            Map("shared-history" -> true, "shared-limited-history" -> true, "anon-may-load" -> true, "u-control" -> false, "control-admin" -> false)
        )
    }
}
