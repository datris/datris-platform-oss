package ai.datris.auth

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditActorInfo, AuditEntry, AuditLog}
import ai.datris.config.ChatAuthorityFixtures.{bob, ed, root, seedKey, uiLegacy, UiValue}
import ai.datris.config.ReplayScopeFixtures._
import ai.datris.config.{PolicyInterceptor, TenantInterceptor}
import ai.datris.model._
import ai.datris.policy.{AgentPolicy, PendingAction, PolicyIO, PolicyReplay}
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{APIKeyValidator, InMemoryUserDb, TapLastEditor, TapScriptAuthor, UserStore}
import com.google.gson.Gson
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.ConcurrentLinkedQueue

/** Story: an approved request records its requester, not the approver, as
  * version author and tap script author
  * (plans/stories/approved-request-version-author.md). Owner ruling
  * 2026-12-08: decisions as recommended (D1 the requester for `createdBy` and
  * the script author; D2 an optional `approvedBy` on the version row; D3
  * sign-in off names the key; D4 shape 3: approver owns, requester authors;
  * D5 keys off and the `ui` key as requester unchanged; D6 no backfill).
  *
  * `VersionActor` one shape at a time, on requests the REAL
  * `TenantInterceptor` and `PolicyInterceptor` verified as the replay of an
  * approval held in [[MemoryStore]] (as ReplayRequesterRulingsSpec), so the
  * requester comes from the stored approval record, never from a header;
  * the lanes that take `VersionActor` and are not driven end to end are in
  * ApprovalReplayLanesSpec (drift pull, AI repoint, catalog import).
  *
  * Seams written against (story, Files):
  * {{{
  * object VersionActor { def approvedBy(request: HttpServletRequest): Option[String] }   // read by reflection
  * case class EntityVersion(..., approvedBy: String = null)                             // read through Gson
  * }}}
  * The approver reaches `TapConfigIO.writeVersionedWith` and
  * `PipelineConfigIO.writeVersioned` with their signatures unchanged (set
  * and cleared around the request, as `PolicyInterceptor` sets the replay;
  * the story's "one mechanism"). Each replay here runs the interceptors'
  * `afterCompletion` once its lanes are done.
  *
  * Shapes (story table): 1 a key K approved by an unrestricted user A; 1b K
  * with user sign-in off; 2 a chat of U approved by an unrestricted A; 3 a
  * chat of U approved by a catalog-limited A; 4 the `ui` key as requester;
  * 5 API keys off. */
class VersionActorReplaySpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var db: InMemoryUserDb = _
    private var store: MemoryStore = _
    private val audit = new ConcurrentLinkedQueue[AuditEntry]()

    private val Token = "tok-version-author-0001"

    /** K: limited to catalog Sales; may read and delete pipelines and edit taps there. */
    private val salesTapper: ResolvedKey =
        ResolvedKey(
            None,
            "sales-tapper",
            Capability.parseList(Seq(
                "pipeline:read:catalog=Sales",
                "pipeline:delete:catalog=Sales",
                "tap:read:catalog=Sales",
                "tap:create:catalog=Sales",
                "tap:update:catalog=Sales"
            )),
            isLegacyFullAccess = false,
            keyId = Some("k_tapper")
        )

    /** A key carrying a platform identity's label (issued before such labels were reserved). */
    private val agentLabelled: ResolvedKey =
        ResolvedKey(
            None,
            "agent",
            Capability.parseList(Seq("pipeline:read", "pipeline:delete", "tap:read", "tap:update")),
            isLegacyFullAccess = false,
            keyId = Some("k_agent")
        )

    /** A key whose label is also a username (vic). */
    private val vicKey: ResolvedKey =
        ResolvedKey(
            None,
            "vic",
            Capability.parseList(Seq("pipeline:read", "pipeline:delete", "tap:read", "tap:update")),
            isLegacyFullAccess = false,
            keyId = Some("k_vic")
        )

    private val keys: Map[String, ResolvedKey] = liveKeys ++ Seq(salesTapper, agentLabelled, vicKey).map(k => k.label -> k)

    private val TapperValue = "test-sales-tapper-value"

    private def env(signIn: Boolean = true, apiKeys: Boolean = true): DatrisEnvironment =
        InMemoryUserDb.env(useAuditLog = true).copy(useApiKeys = apiKeys, useAgentPolicy = true, useUserAuth = signIn)

    override def beforeEach(): Unit = {
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => { audit.add(e); () }
        GlobalStateFixture.installEnv(env())
        db = new InMemoryUserDb
        users.foreach(db.put)
        UserStore.dbOverride = db
        APIKeyValidator.invalidateCache()
        APIKeyValidator.resolveByLabelOverride = (l: String) => keys.get(l)
        store = new MemoryStore
        PolicyInterceptor.store = store
        PolicyIO.currentOverride = AgentPolicy()
        UserContext.clear()
    }

    override def afterEach(): Unit = {
        APIKeyValidator.resolveByLabelOverride = null
        PolicyInterceptor.store = PolicyInterceptor.MongoStore
        PolicyIO.currentOverride = null
        AuditLog.sinkOverride = null
        UserStore.dbOverride = null
        UserContext.clear()
        APIKeyValidator.invalidateCache()
    }

    // ------------------------------------------------------------ the replay

    /** A request the platform's `ui` carrier presents for approval `pa`
      * (approver `approver`; None: no person named, user sign-in off), through
      * the real TenantInterceptor and PolicyInterceptor; `use` runs with the
      * request once both let it through, then both interceptors complete. */
    private def replayed[A](pa: PendingAction, approver: Option[String])(use: HttpServletRequest => A): A = {
        store.put(pa)
        seedKey(UiValue, uiLegacy)
        val headers = Seq("x-api-key" -> UiValue) ++ approver.map(AuditActor.HeaderOnBehalfOf -> _).toSeq ++
            Seq(PolicyReplay.HeaderApproval -> (pa.id + "." + Token))
        presented(pa, headers)(use)
    }

    /** `pa`'s request with `headers`, through TenantInterceptor and PolicyInterceptor. */
    private def presented[A](pa: PendingAction, headers: Seq[(String, String)])(use: HttpServletRequest => A): A = {
        val (r, _) = call(pa.method, pa.path, pa.query, pa.body, headers)
        val resp = new Resp
        val tenant = new TenantInterceptor()
        val policy = new PolicyInterceptor()
        val t = tenant.preHandle(r, resp.response, handler)
        assert(t, "tenant check: " + resp.status + " " + resp.body)
        val p = policy.preHandle(r, resp.response, handler)
        try {
            assert(p, "policy check: " + resp.status + " " + resp.body)
            use(r)
        } finally {
            policy.afterCompletion(r, resp.response, handler, null)
            tenant.afterCompletion(r, resp.response, handler, null)
        }
    }

    /** The resource name the policy gate reads from a delete of `pipeline` (what an approval stores). */
    private def deleteName(pipeline: String): Option[String] =
        ai.datris.policy.PolicyGate.resourceName(call("DELETE", DeletePath, Some(deleteQuery(pipeline)), None)._1)

    private def approval(id: String, requester: AuditActorInfo, decidedBy: String = "root"): PendingAction =
        approved(id, requester, Token, query = Some(deleteQuery("sales_orders")), resourceName = deleteName("sales_orders"), approver = decidedBy)

    /** VersionActor.approvedBy(request) (story seam), by reflection so this spec compiles before it exists. */
    private def approvedBy(r: HttpServletRequest): Option[String] = {
        val m =
            try VersionActor.getClass.getMethod("approvedBy", classOf[HttpServletRequest])
            catch {
                case _: NoSuchMethodException =>
                    fail("seam missing: VersionActor.approvedBy(request: HttpServletRequest): Option[String] (story, Files)")
            }
        m.invoke(VersionActor, r) match {
            case null => None
            case o: Option[_] => o.map(String.valueOf)
            case s: String => Some(s)
            case other => fail("VersionActor.approvedBy answered " + other)
        }
    }

    private def ownerLabel(r: HttpServletRequest): Option[String] = ResolvedKeyAccess.keyLabel(r)

    private def anonymousActor = AuditActorInfo("api-key", AuditActor.Anonymous, keyLabel = Some(AuditActor.Anonymous), legacyFullAccess = true)

    // ================================================================ Acceptance: shape 1 (a key, unrestricted approver)

    test("shape 1: a key's request approved by an unrestricted user: createdBy is the key's label, author (K, key), approvedBy the approver") {
        replayed(approval("pa_s1", keyActor(salesTapper)), Some("root")) { r =>
            assert(VersionActor.resolve(r) == "sales-tapper", VersionActor.resolve(r))
            assert(VersionActor.author(r) == ("sales-tapper", "key"), VersionActor.author(r).toString)
            assert(approvedBy(r).contains("root"), approvedBy(r).toString)
        }
    }

    test("shape 1: the kind comes from the requester's branch (a key), not the label: a key labelled like a user is (label, key)") {
        replayed(approval("pa_s1_vic", keyActor(vicKey)), Some("root")) { r =>
            assert(VersionActor.resolve(r) == "vic", VersionActor.resolve(r))
            assert(VersionActor.author(r) == ("vic", "key"), VersionActor.author(r).toString)
        }
    }

    // ================================================================ Acceptance: shape 1b (sign-in off)

    test("shape 1b: sign-in off: createdBy is the key's label, author (K, key), no approvedBy") {
        GlobalStateFixture.installEnv(env(signIn = false))
        replayed(approval("pa_s1b", keyActor(salesTapper)), None) { r =>
            assert(VersionActor.resolve(r) == "sales-tapper", VersionActor.resolve(r))
            assert(VersionActor.author(r) == ("sales-tapper", "key"), VersionActor.author(r).toString)
            assert(approvedBy(r).isEmpty, approvedBy(r).toString)
        }
    }

    // ================================================================ Acceptance: shape 2 (a chat, unrestricted approver)

    test("shape 2: a chat of a limited user approved by an unrestricted user: createdBy session:U, author (session:U, user), approvedBy A") {
        replayed(approval("pa_s2", chatActor(bob)), Some("root")) { r =>
            assert(VersionActor.resolve(r) == "session:bob", VersionActor.resolve(r))
            assert(VersionActor.author(r) == ("session:bob", "user"), VersionActor.author(r).toString)
            assert(approvedBy(r).contains("root"), approvedBy(r).toString)
        }
    }

    test("shape 2: a chat of an unrestricted editor approved by an admin: the requester, not the approver") {
        replayed(approval("pa_s2_ed", chatActor(ed)), Some("root")) { r =>
            assert(VersionActor.resolve(r) == "session:ed", VersionActor.resolve(r))
            assert(VersionActor.author(r) == ("session:ed", "user"), VersionActor.author(r).toString)
        }
    }

    // ================================================================ Acceptance: shape 3 (a chat, restricted approver)

    test("shape 3: a chat approved by a catalog-limited user: createdBy session:U, author (session:U, user), approvedBy A") {
        replayed(approval("pa_s3", chatActor(bob), decidedBy = "olga"), Some("olga")) { r =>
            assert(VersionActor.resolve(r) == "session:bob", VersionActor.resolve(r))
            assert(VersionActor.author(r) == ("session:bob", "user"), VersionActor.author(r).toString)
            assert(approvedBy(r).contains("olga"), approvedBy(r).toString)
        }
    }

    // ================================================================ pins: the identity and owner label of every shape

    test("passes today and after: the owner label (what a create is owned by) of every shape is ReplayRequesterRulingsSpec's") {
        replayed(approval("pa_o1", keyActor(salesTapper)), Some("root"))(r => assert(ownerLabel(r).contains("sales-tapper")))
        replayed(approval("pa_o2", chatActor(bob)), Some("root"))(r => assert(ownerLabel(r).contains("session:bob")))
        replayed(approval("pa_o3", chatActor(bob), decidedBy = "olga"), Some("olga"))(r => assert(ownerLabel(r).contains("session:olga")))
        replayed(approval("pa_o4", keyActor(uiLegacy), decidedBy = "ed"), Some("ed"))(r => assert(ownerLabel(r).contains("session:ed")))
        GlobalStateFixture.installEnv(env(apiKeys = false))
        replayed(approval("pa_o5", anonymousActor, decidedBy = "ed"), Some("ed"))(r => assert(ownerLabel(r).contains("session:ed")))
    }

    test("passes today and after: VerifiedReplay.requester names the requester where it is recorded and nothing where the approver's access ran") {
        replayed(approval("pa_rq1", keyActor(salesTapper)), Some("root")) { r =>
            assert(TenantInterceptor.verifiedReplay(r).flatMap(_.requester).contains(("sales-tapper", "key")))
        }
        replayed(approval("pa_rq3", chatActor(bob), decidedBy = "olga"), Some("olga")) { r =>
            val v = TenantInterceptor.verifiedReplay(r).get
            assert(v.requester.contains(("session:bob", "user")), v.toString)
            assert(v.ranAs.contains("session:olga"), "shape 3 runs as the approver: requester != ranAs: " + v)
        }
        replayed(approval("pa_rq4", keyActor(uiLegacy), decidedBy = "ed"), Some("ed")) { r =>
            assert(TenantInterceptor.verifiedReplay(r).flatMap(_.requester).isEmpty)
        }
    }

    // ================================================================ pins: shapes 4 and 5 unchanged (Decision 5)

    test("passes today and after: the ui key as requester (sign-in on): createdBy session:A, author (session:A, user)") {
        replayed(approval("pa_s4", keyActor(uiLegacy), decidedBy = "ed"), Some("ed")) { r =>
            assert(VersionActor.resolve(r) == "session:ed")
            assert(VersionActor.author(r) == ("session:ed", "user"))
        }
    }

    test("shape 4: the ui key as requester records no approvedBy (the approver is the author)") {
        replayed(approval("pa_s4_ab", keyActor(uiLegacy), decidedBy = "ed"), Some("ed"))(r => assert(approvedBy(r).isEmpty, approvedBy(r).toString))
    }

    test("passes today and after: the ui key as requester with sign-in off: createdBy ui, a platform actor, so settle keeps the stored pair") {
        GlobalStateFixture.installEnv(env(signIn = false))
        replayed(approval("pa_s4_off", keyActor(uiLegacy)), None) { r =>
            assert(VersionActor.resolve(r) == "ui")
            assert(TapLastEditor.platform(VersionActor.resolve(r)))
            val stored = storedTap.copy(scriptAuthor = "p-key", scriptAuthorKind = "key")
            val settled = TapScriptAuthor.settle(stored, stamped(codeChange(stored), VersionActor.author(r)), "updated", VersionActor.resolve(r))
            assert(pairOf(settled) == ("p-key", "key"), pairOf(settled).toString)
        }
    }

    test("passes today and after: API keys off, sign-in on: createdBy session:A, author (session:A, user)") {
        GlobalStateFixture.installEnv(env(apiKeys = false))
        replayed(approval("pa_s5", anonymousActor, decidedBy = "ed"), Some("ed")) { r =>
            assert(VersionActor.resolve(r) == "session:ed")
            assert(VersionActor.author(r) == ("session:ed", "user"))
        }
    }

    test("shape 5: API keys off records no approvedBy (the approver is the author)") {
        GlobalStateFixture.installEnv(env(apiKeys = false))
        replayed(approval("pa_s5_ab", anonymousActor, decidedBy = "ed"), Some("ed"))(r => assert(approvedBy(r).isEmpty, approvedBy(r).toString))
    }

    test("passes today and after: API keys off and sign-in off: a platform actor, and settle keeps the stored pair") {
        GlobalStateFixture.installEnv(env(signIn = false, apiKeys = false))
        replayed(approval("pa_s5_off", anonymousActor), None) { r =>
            val actor = VersionActor.resolve(r)
            assert(TapLastEditor.platform(actor), actor)
            val stored = storedTap.copy(scriptAuthor = "p-key", scriptAuthorKind = "key")
            val settled = TapScriptAuthor.settle(stored, stamped(codeChange(stored), VersionActor.author(r)), "updated", actor)
            assert(pairOf(settled) == ("p-key", "key"), pairOf(settled).toString)
        }
    }

    // ================================================================ a key named like a platform identity

    test("a key labelled agent as the requester: a code change through its approval keeps the stored pair, as on its direct call") {
        replayed(approval("pa_agent", keyActor(agentLabelled)), Some("root")) { r =>
            val actor = VersionActor.resolve(r)
            assert(actor == "agent", actor)
            val stored = storedTap.copy(scriptAuthor = "p-key", scriptAuthorKind = "key")
            val settled = TapScriptAuthor.settle(stored, stamped(codeChange(stored), VersionActor.author(r)), "updated", actor)
            assert(pairOf(settled) == ("p-key", "key"), "the approver was recorded instead: " + pairOf(settled))
        }
    }

    test("passes today and after: a key labelled agent calling directly keeps the stored pair") {
        seedKey("agent-value", agentLabelled)
        val (r, _) = ScopeDenialFixtures.request(agentLabelled, "POST", "/api/v1/tap/script")
        val actor = VersionActor.resolve(r)
        assert(actor == "agent")
        val stored = storedTap.copy(scriptAuthor = "p-key", scriptAuthorKind = "key")
        assert(pairOf(TapScriptAuthor.settle(stored, stamped(codeChange(stored), VersionActor.author(r)), "updated", actor)) == ("p-key", "key"))
    }

    // ================================================================ pins: outside a verified replay, exactly v1.66.0

    test("passes today and after: a browser session resolves to the bare username and authors as (session:<user>, user)") {
        UserContext.set(ed)
        val (r, _) = ScopeDenialFixtures.request(APIKeyValidator.resolveFromSession(ed), "POST", "/api/v1/tap/script")
        assert(VersionActor.resolve(r) == "ed")
        assert(VersionActor.author(r) == ("session:ed", "user"))
    }

    test("passes today and after: a key calling directly resolves to its label and authors as (label, key)") {
        val (r, _) = ScopeDenialFixtures.request(salesTapper, "POST", "/api/v1/tap/script")
        assert(VersionActor.resolve(r) == "sales-tapper")
        assert(VersionActor.author(r) == ("sales-tapper", "key"))
    }

    test("a request that is not a replay records no approvedBy (browser session, key)") {
        UserContext.set(ed)
        val (s, _) = ScopeDenialFixtures.request(APIKeyValidator.resolveFromSession(ed), "POST", "/api/v1/tap/script")
        assert(approvedBy(s).isEmpty)
        UserContext.clear()
        val (k, _) = ScopeDenialFixtures.request(salesTapper, "POST", "/api/v1/tap/script")
        assert(approvedBy(k).isEmpty)
    }

    /** Another approved action (another key's secret write, approved by root), whose token a different caller presents on its own request. */
    private def otherApproval(): PendingAction = {
        val pa = approved(
            "pa_forged",
            keyActor(opsAgent),
            Token,
            method = "PUT",
            path = "/api/v1/secrets/tap-cred",
            body = Some("{\"value\":\"x\"}"),
            resourceName = Some("tap-cred"),
            resourceType = "secret",
            action = "secret:write",
            approver = "root"
        )
        store.put(pa)
        pa
    }

    /** `pa`'s request with `headers` from a caller other than the platform's
      * carrier: TenantInterceptor lets it through, PolicyInterceptor refuses
      * it 403 `policy_replay_rejected` (approval-token-bound-to-request,
      * Decision 2/3; before it, the policy check passed and the request ran as
      * the caller), and no approver is stamped on the thread; `use` then reads
      * the refused request. */
    private def refusedPresentation[A](pa: PendingAction, headers: Seq[(String, String)])(use: HttpServletRequest => A): A = {
        val (r, _) = call(pa.method, pa.path, pa.query, pa.body, headers)
        val resp = new Resp
        val tenant = new TenantInterceptor()
        val policy = new PolicyInterceptor()
        val t = tenant.preHandle(r, resp.response, handler)
        assert(t, "tenant check: " + resp.status + " " + resp.body)
        val p = policy.preHandle(r, resp.response, handler)
        try {
            assert(!p && resp.status == 403 && resp.body.contains("policy_replay_rejected"), "policy check: " + p + " " + resp.status + " " + resp.body)
            assert(VersionApproval.stamp.isEmpty, "a refused presentation stamps no approver")
            use(r)
        } finally {
            policy.afterCompletion(r, resp.response, handler, null)
            tenant.afterCompletion(r, resp.response, handler, null)
        }
    }

    test("passes today and after: a forged X-Datris-Approval from another key changes nothing: the caller's own label and pair") {
        val other = otherApproval()
        seedKey(TapperValue, salesTapper)
        val mine = approval("pa_mine_unused", keyActor(salesTapper))
        val headers = Seq("x-api-key" -> TapperValue, PolicyReplay.HeaderApproval -> (other.id + "." + Token), AuditActor.HeaderOnBehalfOf -> "root")
        refusedPresentation(mine, headers) { r =>
            assert(TenantInterceptor.verifiedReplay(r).isEmpty)
            assert(VersionActor.resolve(r) == "sales-tapper", VersionActor.resolve(r))
            assert(VersionActor.author(r) == ("sales-tapper", "key"), VersionActor.author(r).toString)
        }
        assert(store.docs(other.id).replayConsumedAt.isEmpty, "the other approval's token was used")
    }

    test("a forged X-Datris-Approval from another key records no approvedBy") {
        val other = otherApproval()
        seedKey(TapperValue, salesTapper)
        val headers = Seq("x-api-key" -> TapperValue, PolicyReplay.HeaderApproval -> (other.id + "." + Token), AuditActor.HeaderOnBehalfOf -> "root")
        refusedPresentation(approval("pa_mine_unused2", keyActor(salesTapper)), headers)(r => assert(approvedBy(r).isEmpty, approvedBy(r).toString))
    }

    /** K's approved delete, its valid token presented directly by another key
      * (ops-agent) on the very request it approves: no carrier verified it. */
    private def stolenToken[A](id: String)(use: HttpServletRequest => A): A = {
        val pa = approval(id, keyActor(salesTapper))
        store.put(pa)
        seedKey("ops-agent-value", opsAgent)
        refusedPresentation(pa, Seq("x-api-key" -> "ops-agent-value", PolicyReplay.HeaderApproval -> (pa.id + "." + Token)))(use)
    }

    test("passes today and after: an approval's valid token presented directly by another key: that key's own label and pair, never the requester's") {
        stolenToken("pa_stolen") { r =>
            assert(TenantInterceptor.verifiedReplay(r).isEmpty, "only the platform's carrier is verified")
            assert(VersionActor.resolve(r) == "ops-agent", VersionActor.resolve(r))
            assert(VersionActor.author(r) == ("ops-agent", "key"), VersionActor.author(r).toString)
        }
    }

    test("an approval's valid token presented directly by another key records no approvedBy") {
        stolenToken("pa_stolen_ab")(r => assert(approvedBy(r).isEmpty, approvedBy(r).toString))
    }

    test("passes today and after: the ui carrier presenting a never-valid token answers exactly as the same request without the token") {
        val pa = approval("pa_garbage", keyActor(salesTapper))
        store.put(pa)
        seedKey(UiValue, uiLegacy)
        def asPresented(withToken: Boolean): (String, (String, String)) = {
            val headers = Seq("x-api-key" -> UiValue, AuditActor.HeaderOnBehalfOf -> "ed") ++
                (if (withToken) Seq(PolicyReplay.HeaderApproval -> (pa.id + ".garbage")) else Nil)
            val (r, _) = call(pa.method, pa.path, pa.query, pa.body, headers)
            val resp = new Resp
            new TenantInterceptor().preHandle(r, resp.response, handler)
            new PolicyInterceptor().preHandle(r, resp.response, handler)
            assert(TenantInterceptor.verifiedReplay(r).isEmpty || !withToken || store.docs(pa.id).replayConsumedAt.isEmpty)
            (VersionActor.resolve(r), VersionActor.author(r))
        }
        assert(asPresented(withToken = true) == asPresented(withToken = false))
        assert(store.docs(pa.id).replayConsumedAt.isEmpty, "the token was used")
    }

    // ================================================================ the version row

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](java.util.Arrays.asList(xs: _*))

    private val storedTap = TapConfig(
        name = "orders-feed",
        description = "orders",
        scriptPath = "tap-scripts/orders-feed_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "session:root",
        createdAt = "2026-01-01 00:00:00",
        packages = jl("requests"),
        scriptAuthor = "session:root",
        scriptAuthorKind = "user"
    )

    private def codeChange(t: TapConfig): TapConfig = t.copy(scriptPath = "tap-scripts/orders-feed_bbbb2222.py")
    private def stamped(t: TapConfig, pair: (String, String)): TapConfig = t.copy(scriptAuthor = pair._1, scriptAuthorKind = pair._2)
    private def pairOf(t: TapConfig): (String, String) = (t.scriptAuthor, t.scriptAuthorKind)

    private def versionApprovedBy(v: EntityVersion): Option[String] =
        Option(new Gson().toJsonTree(v).getAsJsonObject.get("approvedBy")).filter(!_.isJsonNull).map(_.getAsString)

    test("pipeline saves and destination types (VersionActor.resolve): an approved request of K is written as K with approvedBy A") {
        replayed(approval("pa_pipe", keyActor(salesTapper)), Some("root")) { r =>
            assert(VersionActor.resolve(r) == "sales-tapper", VersionActor.resolve(r))
            assert(approvedBy(r).contains("root"), approvedBy(r).toString)
        }
    }

    // ================================================================ approvedBy on the version row (wiring)

    test("EntityVersion has an optional approvedBy; a stored row without it reads as before (null)") {
        val f =
            try classOf[EntityVersion].getDeclaredField("approvedBy")
            catch { case _: NoSuchFieldException => fail("seam missing: EntityVersion.approvedBy: String = null (story, Files)") }
        assert(f.getType == classOf[String], f.getType.toString)
        val old = "{\"key\":\"t|1\",\"entityName\":\"t\",\"version\":1,\"config\":\"{}\",\"createdBy\":\"root\"}"
        val v = new Gson().fromJson(old, classOf[EntityVersion])
        assert(versionApprovedBy(v).isEmpty && v.createdBy == "root")
    }

    private def source(rel: String): String = {
        val file = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel))
            .find(java.nio.file.Files.isRegularFile(_)).getOrElse(fail(rel + " not found"))
        new String(java.nio.file.Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8)
    }

    test("wiring: both versioned writers record approvedBy and the version list and detail return it (source)") {
        assert(source("src/main/scala/ai/datris/util/PipelineConfigIO.scala").contains("approvedBy"), "PipelineConfigIO writes approvedBy")
        assert(source("src/main/scala/ai/datris/util/TapConfigIO.scala").contains("approvedBy"), "TapConfigIO writes approvedBy")
        val api = source("src/main/scala/ai/datris/api/EntityVersionAPIController.scala")
        assert(api.split("\"approvedBy\"", -1).length - 1 >= 2, "the list and the detail JSON both carry approvedBy")
    }
}
