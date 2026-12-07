package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.PipelineAPIController
import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{CallerVisibility, ScopeDenialFixtures, TapPrincipal, TapRunTokens}
import ai.datris.auth.TapPrincipal.{Full, Resolution, Resolved, Unresolved}
import ai.datris.config.{CapabilityInterceptor, ChatAuthorityFixtures, ReplayScopeFixtures, TenantInterceptor}
import ai.datris.model._
import ai.datris.util.InMemoryUserDb.grants
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.atomic.AtomicInteger

/** Story: A tap run reads and feeds only what the people behind the tap may
  * read and feed (enforcement), plans/stories/tap-runs-hold-owner-scope-enforced.md,
  * Part A, under the owner's ruling of 2026-12-01: E1 (a) narrow by
  * capability and by limits; E1b the alternative; E2 (a) tokens follow the
  * capability mode; E3 (a) nothing narrowed with API keys off; E4 (a)
  * unrestricted identities keep today's bundle; E6 (d) a last editor that no
  * longer exists holds reads to the tap's own catalog; E10 the same for an
  * owner that no longer exists; E5 placeholder taps exempt.
  *
  * Who a run is held to (E1b):
  *  - test (`mode = "test"`): the caller, capabilities and limits (D2); the
  *    owner and last editor are not read;
  *  - any run of a stored tap (`mode = "run"` or scratch): the owner and the
  *    last editor, both must allow each read;
  *  - a manual run (`actingAs = Some(caller)`) additionally the caller's
  *    catalog and ownership limits, never its missing capabilities;
  *  - an owner or last editor that no longer exists: reads held to the tap's
  *    own catalog; a version author that names no identity (`system`,
  *    `agent`, null): no narrowing.
  *
  * Observed through the callback identity a run gets: the token minted for
  * the run's [[TapRunTokens.HeldTo]] and resolved as the callback resolves it.
  *
  * Pinned seams (do not exist at 24ce3e09):
  * {{{
  * object TapRunTokens {
  *   /** Who a run's callback reads are held to. Further fields are the implementer's, with defaults. */
  *   final case class HeldTo(reads: Seq[ResolvedKey] = Nil /* , ... */)
  *   def issue(tapName: String, tenantEnvironment: Option[String], ttlSeconds: Int, heldTo: HeldTo = HeldTo()): String
  * }
  * object TapRunner {
  *   trait Effects { ...; def resolveLastEditor(tapName: String): List[TapPrincipal.Resolution] /* concrete, live */ }
  *   /** Who a run of `tap` in `mode` is held to; `actingAs` None = unattended (scheduler, retry, recovery
  *     * scratch). Reads the owner and last editor through `fx` (never for a test or a placeholder tap);
  *     * a store failure throws. Also applies E2/E3 here or in issue (the specs below compose both). */
  *   def heldTo(tap: TapConfig, mode: String, actingAs: Option[ResolvedKey], fx: Effects): TapRunTokens.HeldTo
  *   def run(..., actingAs: Option[ResolvedKey] = None): TapScriptResult   // passed to TapScriptRunner's mint site
  * }
  * }}}
  */
class TapRunHeldToSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val keysOn: DatrisEnvironment = ScopeDenialFixtures.auditEnv() // useApiKeys = true
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(keysOn)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        CapabilityInterceptor.enforceOverride = None
        ScopeDenialFixtures.install(savedValues)
    }

    // ---------------------------------------------------------------- identities

    private def key(label: String, caps: String*): ResolvedKey = ScopeDenialFixtures.key(label, caps: _*)
    private def session(u: User): ResolvedKey = APIKeyValidator.resolveFromSession(u)

    private val admin = session(User("ada", "h", User.RoleAdmin, null, null, null))
    private val editor = session(User("ed", "h", User.RoleEditor, null, null, null))
    private val viewer = session(User("vi", "h", User.RoleViewer, null, null, null))
    private val rita = session(User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit")))
    private val fullKey = key("full-agent", "*:*")

    /** The shipped templates (KeysAPIController.Templates is private[api]; the same lists are pinned
      * in api.KeyIssueScopeSpec, and api.TapOwnerKeyTemplatesEnforcedSpec reads the real list). */
    private val Templates: Map[String, Seq[String]] = Map(
        "ops" -> Seq("pipeline:read", "pipeline:run", "tap:read", "tap:run", "job:read", "job:kill"),
        "rag-builder" -> Seq(
            "pipeline:create",
            "pipeline:read",
            "pipeline:run:owner=self",
            "tap:create",
            "tap:read",
            "tap:run:owner=self",
            "document:upload",
            "search:vector",
            "secret:read:_type=tap",
            "secret:write:_type=tap",
            "job:read"
        ),
        "reporting" -> Seq(
            "pipeline:read",
            "tap:read",
            "query:postgres",
            "query:mongodb",
            "query:objectstore",
            "query:snowflake",
            "query:databricks",
            "query:sqlserver",
            "search:vector",
            "metadata:read",
            "job:read"
        )
    )
    private def template(name: String): ResolvedKey = ResolvedKey(None, name, Capability.parseList(Templates(name)), isLegacyFullAccess = false)
    private val ops = template("ops")
    private val ragBuilder = template("rag-builder")
    private val reporting = template("reporting")

    /** Limited to Sales, may run taps there, holds no query. */
    private val salesRunner = key("sales-runner", "pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "tap:run:catalog=Sales")

    /** Limited to Sales, holds every query kind. */
    private val salesReader =
        key("sales-reader", "pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "tap:create:catalog=Sales", "query:*", "metadata:read", "search:vector")

    private val pgOnly = key("pg-only", "pipeline:read", "tap:read", "tap:create", "query:postgres", "metadata:read", "search:vector")
    private val mongoOnly = key("mongo-only", "pipeline:read", "tap:read", "tap:update", "query:mongodb", "metadata:read", "search:vector")

    private val identities: Map[String, Resolution] = Map(
        "session:ada" -> Resolved(admin),
        "session:rita" -> Resolved(rita),
        "rag-builder" -> Resolved(ragBuilder),
        "reporting" -> Resolved(reporting),
        "sales-reader" -> Resolved(salesReader),
        "pg-only" -> Resolved(pgOnly),
        "mongo-only" -> Resolved(mongoOnly),
        "gone-agent" -> Unresolved
    )

    // ---------------------------------------------------------------- effects

    private class Fx(editors: Map[String, List[Resolution]] = Map.empty, ownerFails: Boolean = false) extends TapRunner.Effects {
        val ownerReads = new AtomicInteger(0)
        val editorReads = new AtomicInteger(0)
        override def writeTap(tap: TapConfig): Unit = ()
        override def readState(tapName: String): String = null
        override def commitState(state: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = ()
        override def readPipeline(name: String): PipelineConfig = null
        override def submit(s: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = "pt"
        override def resolveOwner(label: String): Resolution = {
            ownerReads.incrementAndGet()
            if (ownerFails) throw new IllegalStateException("user store down")
            if (label == null) Full else identities.getOrElse(label, Full)
        }
        override def resolveLastEditor(tapName: String): List[Resolution] = { editorReads.incrementAndGet(); editors.getOrElse(tapName, Nil) }
    }

    private def tap(name: String, owner: String, catalog: String = "Sales") =
        TapConfig(name = name, description = "d", targetPipeline = "sales-orders", catalog = catalog, createdByKeyLabel = owner)

    /** The identity the callback of this run gets. */
    private def callback(t: TapConfig, mode: String, actingAs: Option[ResolvedKey], fx: TapRunner.Effects = new Fx()): ResolvedKey = {
        val token = TapRunTokens.issue(t.name, None, 60, TapRunner.heldTo(t, mode, actingAs, fx))
        try TapRunTokens.resolve(token).getOrElse(fail("the run token does not resolve"))
        finally TapRunTokens.revoke(token)
    }

    private def todays(t: TapConfig): ResolvedKey = ResolvedKey(None, TapRunTokens.LabelPrefix + t.name, TapRunTokens.Capabilities, isLegacyFullAccess = false)

    private def ctx(catalog: String, owner: String = "session:ada") = CatalogOps.scopeContext(catalog, owner)
    private def readsPipelinesIn(rk: ResolvedKey, catalog: String) = rk.grants("pipeline", "read", ctx(catalog))
    private def readsTapsIn(rk: ResolvedKey, catalog: String) = rk.grants("tap", "read", ctx(catalog))
    private def queries(rk: ResolvedKey, kind: String) = CallerVisibility.holdsAny(rk, "query", kind)

    private val QueryKinds = CapabilityScopesVocabulary.queryKinds

    // ================================================================ E4: unrestricted identities keep today's bundle

    test(
        "a scheduled run of a tap owned and last edited by an administrator, an unrestricted editor or viewer, or a full-access key gets today's bundle exactly"
    ) {
        for ((who, rk) <- Seq("admin" -> admin, "editor" -> editor, "viewer" -> viewer, "full key" -> fullKey, "legacy" -> ChatAuthorityFixtures.legacy)) {
            val t = tap("unrestricted-" + who.replace(' ', '-'), "session:ada")
            val fx = new Fx(editors = Map(t.name -> List(Resolved(rk))))
            assert(callback(t, "run", None, fx) == todays(t), who)
        }
    }

    test("pin: a tap with no owner, or owned by the platform's own key, run on schedule with no last editor, gets today's bundle") {
        for (owner <- Seq(null, "ui", "recovery-agent", "anonymous")) {
            val t = tap("platform-owned-" + String.valueOf(owner), owner)
            assert(callback(t, "run", None) == todays(t), String.valueOf(owner))
        }
    }

    // ================================================================ E1 (a): narrowed by capability, and by limits

    test("a scheduled run of a rag-builder-owned tap reads no query kind and no metadata, and keeps vector search, pipeline and tap read") {
        val t = tap("rag-owned", "rag-builder")
        val cb = callback(t, "run", None)
        for (k <- QueryKinds) assert(!queries(cb, k), k)
        assert(!CallerVisibility.holdsAny(cb, "metadata", "read"))
        assert(CallerVisibility.holdsAny(cb, "search", "vector"))
        assert(readsPipelinesIn(cb, "Finance") && readsTapsIn(cb, "Finance"), "rag-builder reads every pipeline and tap")
    }

    test("a scheduled run of a tap owned by a key limited to Sales reads pipelines and taps in Sales only, and is limited") {
        val t = tap("sales-owned", "sales-reader")
        val cb = callback(t, "run", None)
        assert(CallerVisibility.limited(cb), "the token is limited wherever its source identity is")
        assert(readsPipelinesIn(cb, "Sales") && !readsPipelinesIn(cb, "Finance"))
        assert(readsTapsIn(cb, "Sales") && !readsTapsIn(cb, "Finance"))
        assert(QueryKinds.forall(queries(cb, _)), "keeps the query kinds it holds")
    }

    test("owner and last editor both must allow each read: an owner with postgres query only and an editor with mongodb query only leave neither") {
        val t = tap("intersect", "pg-only")
        val cb = callback(t, "run", None, new Fx(editors = Map(t.name -> List(Resolved(mongoOnly)))))
        assert(!queries(cb, "postgres") && !queries(cb, "mongodb"), cb.capabilities.map(_.raw).toString)
        assert(CallerVisibility.holdsAny(cb, "metadata", "read") && readsPipelinesIn(cb, "Finance"))
    }

    test("a last editor that narrows reads narrows an administrator-owned tap's scheduled run") {
        val t = tap("ada-edited-by-rita", "session:ada")
        val cb = callback(t, "run", None, new Fx(editors = Map(t.name -> List(Resolved(rita)))))
        assert(CallerVisibility.limited(cb))
        assert(readsPipelinesIn(cb, "Sales") && !readsPipelinesIn(cb, "Finance"))
    }

    test("an identity that does not narrow reads contributes nothing: an admin editor leaves a rag-builder owner's narrowing as it is") {
        val t = tap("rag-edited-by-ada", "rag-builder")
        val withAdmin = callback(t, "run", None, new Fx(editors = Map(t.name -> List(Resolved(admin)))))
        val alone = callback(t, "run", None)
        assert(withAdmin.capabilities.map(_.raw).toSet == alone.capabilities.map(_.raw).toSet)
    }

    // ================================================================ E1b: test vs manual vs scheduled

    test("a test is held to the caller only: a restricted user's test of an administrator-owned tap reads Sales only; owner and editor are not read") {
        val t = tap("ada-tested-by-rita", "session:ada")
        val fx = new Fx(editors = Map(t.name -> List(Resolved(admin))))
        val cb = callback(t, "test", Some(rita), fx)
        assert(CallerVisibility.limited(cb) && readsPipelinesIn(cb, "Sales") && !readsPipelinesIn(cb, "Finance"))
        assert(fx.ownerReads.get == 0 && fx.editorReads.get == 0, "a test reads no owner and no editor")
    }

    test("a test by a caller that lacks a query capability is held to that capability (test = the caller, D2)") {
        val t = tap("ada-tested-by-ops", "session:ada")
        val cb = callback(t, "test", Some(ops))
        assert(!queries(cb, "postgres"))
    }

    test("pin: a test by a current full caller of a tap whose owner no longer exists, or is limited, gets today's bundle") {
        for (owner <- Seq("gone-agent", "session:rita", "rag-builder")) {
            val t = tap("tested-by-admin-" + owner.replace(':', '-'), owner)
            assert(callback(t, "test", Some(admin)) == todays(t), owner)
        }
    }

    test("a manual run by a caller that may run the tap but holds no query capability reads as the scheduled run does (owner and editor hold it)") {
        val t = tap("ada-run-by-ops", "session:ada")
        val fx = new Fx(editors = Map(t.name -> List(Resolved(editor))))
        val scheduled = callback(t, "run", None, fx)
        val manual = callback(t, "run", Some(ops), fx)
        assert(manual.capabilities.map(_.raw).toSet == scheduled.capabilities.map(_.raw).toSet)
        assert(manual == todays(t), "ops 'run any tap' keeps working on an administrator's tap")
    }

    test("a manual run of a rag-builder-owned tap by an administrator is held to the owner, as the schedule is") {
        val t = tap("rag-run-by-ada", "rag-builder")
        val manual = callback(t, "run", Some(admin))
        assert(!queries(manual, "postgres") && !CallerVisibility.holdsAny(manual, "metadata", "read"))
        assert(manual.capabilities.map(_.raw).toSet == callback(t, "run", None).capabilities.map(_.raw).toSet)
    }

    test("a manual run adds the caller's catalog limits, not its missing capabilities") {
        val t = tap("ada-run-by-sales-runner", "session:ada")
        val cb = callback(t, "run", Some(salesRunner))
        assert(CallerVisibility.limited(cb), "held to the caller's catalogs")
        assert(readsPipelinesIn(cb, "Sales") && !readsPipelinesIn(cb, "Finance"))
        assert(queries(cb, "postgres"), "the caller's missing query capability is not applied on a manual run")
    }

    test("a manual run by a restricted user is held to that user's catalogs") {
        val t = tap("ada-run-by-rita", "session:ada")
        val cb = callback(t, "run", Some(rita))
        assert(readsPipelinesIn(cb, "Sales") && !readsPipelinesIn(cb, "Finance"))
    }

    // ================================================================ E10, E6 (d): an identity that no longer exists

    test("an owner that no longer exists holds a scheduled or manual run's reads to the tap's own catalog") {
        val t = tap("orphan-reads", "gone-agent", catalog = "Sales")
        for (acting <- Seq(None, Some(admin))) {
            val cb = callback(t, "run", acting)
            withClue(String.valueOf(acting.map(_.label)) + ": ") {
                assert(CallerVisibility.limited(cb))
                assert(readsPipelinesIn(cb, "Sales") && readsTapsIn(cb, "Sales"))
                assert(!readsPipelinesIn(cb, "Finance") && !readsTapsIn(cb, "Finance"))
            }
        }
    }

    // Lead ruling 1 (2026-12-01): E6 (d) is report-only this release. A last editor that no longer
    // exists narrows nothing (the doctor lists the tap under its own warning group); was: reads held
    // to the tap's own catalog.
    test("a last editor that no longer exists (deleted user or revoked key) narrows nothing in this release (E6 d is report-only)") {
        val t = tap("deleted-editor", "session:ada", catalog = "Marketing")
        val cb = callback(t, "run", None, new Fx(editors = Map(t.name -> List(Unresolved))))
        assert(cb == todays(t), cb.capabilities.map(_.raw).toString)
    }

    test("pin: a version author that names no identity (system, agent, none) narrows nothing") {
        val t = tap("system-edited", "session:ada")
        assert(callback(t, "run", None, new Fx(editors = Map(t.name -> Nil))) == todays(t))
    }

    // ================================================================ E5: placeholder taps

    test("a catalog placeholder tap is never narrowed, and nothing is read for it") {
        val t = tap(CatalogOps.Placeholder.name("Sales"), "gone-agent")
        val fx = new Fx(editors = Map(t.name -> List(Resolved(rita))))
        assert(callback(t, "run", None, fx) == todays(t))
        assert(callback(t, "run", Some(rita), fx) == todays(t))
        assert(fx.ownerReads.get == 0 && fx.editorReads.get == 0)
    }

    test("a tap named like a catalog placeholder that has a script is no placeholder: it is held like any tap") {
        val t = tap(CatalogOps.Placeholder.name("Sales"), "rag-builder").copy(scriptPath = "tap-scripts/x_1a2b3c4d.py")
        val fx = new Fx()
        val cb = callback(t, "run", None, fx)
        assert(!queries(cb, "postgres") && !CallerVisibility.holdsAny(cb, "metadata", "read"), cb.capabilities.map(_.raw).toString)
        assert(fx.ownerReads.get == 1)
    }

    // ================================================================ store failure

    test("a store failure while resolving the owner is an error, never today's bundle") {
        intercept[Exception](TapRunner.heldTo(tap("store-down", "session:rita"), "run", None, new Fx(ownerFails = true)))
    }

    // ================================================================ E3: API keys off

    test("with API keys off, a tap's callback reads are answered as before this release: every run kind gets today's bundle") {
        ScopeDenialFixtures.install(keysOn.copy(useApiKeys = false))
        for (
            (owner, mode, acting) <- Seq(
                ("rag-builder", "run", None),
                ("session:rita", "run", None),
                ("gone-agent", "run", None),
                ("session:ada", "run", Some(salesRunner)),
                ("session:ada", "test", Some(rita))
            )
        ) {
            val t = tap("keys-off-" + owner.replace(':', '-') + "-" + mode + acting.isDefined, owner)
            val fx = new Fx(editors = Map(t.name -> List(Resolved(rita))))
            assert(callback(t, mode, acting, fx) == todays(t), owner + " " + mode)
        }
    }

    // ================================================================ E2: log-only capability mode, at the route gate

    private def gate(rk: ResolvedKey, path: String, enforce: Boolean): (Boolean, ReplayScopeFixtures.Resp, scala.collection.mutable.Map[String, AnyRef]) = {
        CapabilityInterceptor.enforceOverride = Some(enforce)
        val (r, attrs) = ChatAuthorityFixtures.request("POST", path)
        attrs.put(TenantInterceptor.ResolvedKeyAttr, rk)
        val resp = new ReplayScopeFixtures.Resp
        (new CapabilityInterceptor().preHandle(r, resp.response, ReplayScopeFixtures.handler), resp, attrs)
    }

    test("log-only: a read the tap's identities lack is logged (would-deny) and answered; in enforce mode it is refused") {
        val t = tap("reporting-owned", "reporting") // the reporting template holds no natural-language query
        val cb = callback(t, "run", None)
        assert(!queries(cb, "natural"))
        val (logOnly, _, attrs) = gate(cb, "/api/v1/query/natural", enforce = false)
        assert(logOnly, "answered under log-only")
        assert(attrs.get(CapabilityInterceptor.LogOnlyWouldDenyAttr).contains("query:natural"), attrs.toString)
        val (enforced, resp, _) = gate(cb, "/api/v1/query/natural", enforce = true)
        assert(!enforced && resp.status == 403, resp.body)
    }

    test("log-only: an install-wide read by a limited tap identity is still refused, and a read outside its catalogs is refused") {
        val t = tap("sales-owned-logonly", "sales-reader")
        val cb = callback(t, "run", None)
        val (passed, resp, _) = gate(cb, "/api/v1/query/postgres", enforce = false)
        assert(!passed && resp.status == 403, resp.body)
        val (r, _) = ScopeDenialFixtures.request(cb, "GET", "/api/v1/pipeline")
        assert(
            PipelineAPIController.refusalFor(
                r,
                "finance-ledger",
                PipelineConfig(name = "finance-ledger", catalog = "Finance", createdByKeyLabel = "session:ada"),
                "read"
            )
                .isDefined
        )
    }

    // ================================================================ bullet 3: a restricted user's test reads as that user's own session

    test("a restricted user's test: a pipeline outside the grants gets the answer the user's own session gets; inside the grants it is readable") {
        val t = tap("rita-test-reads", "session:rita")
        val cb = callback(t, "test", Some(rita))
        val finance = PipelineConfig(name = "finance-ledger", catalog = "Finance", createdByKeyLabel = "session:ada")
        val sales = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")
        def answer(rk: ResolvedKey, p: PipelineConfig) =
            PipelineAPIController.refusalFor(ScopeDenialFixtures.request(rk, "GET", "/api/v1/pipeline")._1, p.name, p, "read")
        val asToken = answer(cb, finance)
        val asSession = answer(rita, finance)
        assert(asSession.isDefined && asToken.isDefined, "refused to both")
        assert(asToken.get.getStatusCode == asSession.get.getStatusCode, asToken.toString + " vs " + asSession)
        assert(asToken.get.getBody == asSession.get.getBody, "the same answer, naming nothing more")
        assert(answer(cb, sales).isEmpty && answer(rita, sales).isEmpty, "inside the grants it is readable")
        assert(CallerVisibility.mayReadStored(Some(cb), "tap", "Sales", "session:ada"))
        assert(!CallerVisibility.mayReadStored(Some(cb), "tap", "Finance", "session:ada"))
    }

    // ================================================================ plans/stories/tap-script-author-field.md

    // Story: A tap remembers who wrote its script. A tap carrying a recorded
    // author (`scriptAuthor` + `scriptAuthorKind`) is held to that identity
    // through `TapRunner.Effects.resolveScriptAuthor(tap)` (concrete: the
    // recorded pair through `TapPrincipal.authorWith` over the live user and
    // key stores; an unrecorded tap falls back to `resolveLastEditor(tap.name)`).
    // Live key reads are answered here through `APIKeyValidator.resolveByLabelOverride`.

    private def withKeys[T](body: => T): T = {
        APIKeyValidator.resolveByLabelOverride = l => identities.get(l).collect { case Resolved(rk) => rk }
        try body
        finally APIKeyValidator.resolveByLabelOverride = null
    }

    test("a run of a tap with a recorded author reads no version rows") {
        withKeys {
            val t = tap("recorded-mongo-only", "session:ada").copy(scriptAuthor = "mongo-only", scriptAuthorKind = "key")
            // the derivation would answer someone else: it must not be asked
            val fx = new Fx(editors = Map(t.name -> List(Resolved(pgOnly))))
            val cb = callback(t, "run", None, fx)
            assert(fx.editorReads.get == 0, "the version-history derivation was read for a recorded tap")
            assert(queries(cb, "mongodb") && !queries(cb, "postgres"), "held to the recorded key: " + cb.capabilities.map(_.raw))
        }
    }

    test("a run of a tap recorded with no person or key author is not narrowed, and reads no version rows") {
        val t = tap("recorded-none", "session:ada").copy(scriptAuthor = null, scriptAuthorKind = "none")
        val fx = new Fx(editors = Map(t.name -> List(Resolved(rita))))
        assert(callback(t, "run", None, fx) == todays(t))
        assert(fx.editorReads.get == 0)
    }

    test("pin (passes today and after): an unrecorded tap is still held to the derived last editor") {
        val t = tap("unrecorded", "session:ada")
        val fx = new Fx(editors = Map(t.name -> List(Resolved(rita))))
        val cb = callback(t, "run", None, fx)
        assert(fx.editorReads.get == 1)
        assert(readsPipelinesIn(cb, "Sales") && !readsPipelinesIn(cb, "Finance"))
    }
}

/** The query kinds of the capability vocabulary. */
private object CapabilityScopesVocabulary {
    def queryKinds: Seq[String] = ai.datris.auth.CapabilityScopes.Vocabulary.toMap.apply("query")
}
