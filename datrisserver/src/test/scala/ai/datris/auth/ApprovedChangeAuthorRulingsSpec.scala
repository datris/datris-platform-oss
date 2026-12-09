package ai.datris.auth

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditActorInfo, AuditEntry, AuditLog}
import ai.datris.auth.TapPrincipal.{Full, Resolution}
import ai.datris.config.ChatAuthorityFixtures.{bob, ed, seedKey, uiLegacy, UiValue}
import ai.datris.config.ReplayScopeFixtures._
import ai.datris.config.{PolicyInterceptor, TenantInterceptor}
import ai.datris.model._
import ai.datris.policy.{AgentPolicy, PendingAction, PolicyGate, PolicyIO, PolicyReplay}
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util._
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

/** Story plans/stories/approved-request-version-author.md, review round 1
  * rulings:
  *  - OWNER RULING 2026-12-09 (third deliberate widening): a chat of U
  *    approved by a catalog-limited A (shape 3) that changes the code of a
  *    tap A does not own records U as script author, so the tap's later
  *    runs are held to its owner and U, no longer to A; never wider than
  *    U's own direct save.
  *  - The recovery agent as requester (a platform actor): an approved
  *    change keeps the tap's stored author; the version names
  *    `recovery-agent` with the approver as `approvedBy`.
  * The replay goes through the REAL TenantInterceptor and PolicyInterceptor
  * over an approval held in [[MemoryStore]], as VersionActorReplaySpec. */
class ApprovedChangeAuthorRulingsSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var db: InMemoryUserDb = _
    private var store: MemoryStore = _
    private val Token = "tok-author-rulings-0001"

    private val recovery: ResolvedKey = ResolvedKey(
        None,
        ai.datris.incident.RecoveryKey.Label,
        Capability.parseList(ai.datris.incident.RecoveryKey.Capabilities),
        isLegacyFullAccess = false,
        keyId = Some("k_rec")
    )

    private val keys: Map[String, ResolvedKey] = liveKeys + (recovery.label -> recovery)

    private def env: DatrisEnvironment =
        InMemoryUserDb.env(useAuditLog = true).copy(useApiKeys = true, useAgentPolicy = true, useUserAuth = true)

    override def beforeEach(): Unit = {
        AuditLog.sinkOverride = (_: AuditEntry) => ()
        GlobalStateFixture.installEnv(env)
        db = new InMemoryUserDb
        users.foreach(db.put)
        UserStore.dbOverride = db
        APIKeyValidator.invalidateCache()
        APIKeyValidator.resolveByLabelOverride = (l: String) => keys.get(l)
        store = new MemoryStore
        PolicyInterceptor.store = store
        PolicyIO.currentOverride = AgentPolicy()
        UserContext.clear()
        VersionApproval.end()
    }

    override def afterEach(): Unit = {
        APIKeyValidator.resolveByLabelOverride = null
        PolicyInterceptor.store = PolicyInterceptor.MongoStore
        PolicyIO.currentOverride = null
        AuditLog.sinkOverride = null
        UserStore.dbOverride = null
        UserContext.clear()
        APIKeyValidator.invalidateCache()
        VersionApproval.end()
    }

    /** `requester`'s approved request, approved by `approver`, as the platform's carrier presents it. */
    private def replayed[A](id: String, requester: AuditActorInfo, approver: String)(use: HttpServletRequest => A): A = {
        val pa: PendingAction = approved(
            id,
            requester,
            Token,
            query = Some(deleteQuery("sales_orders")),
            resourceName = PolicyGate.resourceName(call("DELETE", DeletePath, Some(deleteQuery("sales_orders")), None)._1),
            approver = approver
        )
        store.put(pa)
        seedKey(UiValue, uiLegacy)
        val headers = Seq("x-api-key" -> UiValue, AuditActor.HeaderOnBehalfOf -> approver, PolicyReplay.HeaderApproval -> (pa.id + "." + Token))
        val (r, _) = call(pa.method, pa.path, pa.query, pa.body, headers)
        val resp = new Resp
        val tenant = new TenantInterceptor()
        val policy = new PolicyInterceptor()
        assert(tenant.preHandle(r, resp.response, handler), resp.status + " " + resp.body)
        val ok = policy.preHandle(r, resp.response, handler)
        try {
            assert(ok, resp.status + " " + resp.body)
            assert(TenantInterceptor.verifiedReplay(r).exists(_.approvalId == id))
            use(r)
        } finally {
            policy.afterCompletion(r, resp.response, handler, null)
            tenant.afterCompletion(r, resp.response, handler, null)
        }
    }

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](java.util.Arrays.asList(xs: _*))

    /** Tap T in Sales owned by an admin (root), its script last changed by `author`. */
    private def storedTap(author: (String, String) = ("session:root", "user")): TapConfig = TapConfig(
        name = "orders-feed",
        description = "orders",
        scriptPath = "tap-scripts/orders-feed_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "session:root",
        createdAt = "2026-01-01 00:00:00",
        packages = jl("requests"),
        scriptAuthor = author._1,
        scriptAuthorKind = author._2
    )

    private def codeChange(t: TapConfig): TapConfig = t.copy(scriptPath = "tap-scripts/orders-feed_bbbb2222.py")
    private def pairOf(t: TapConfig): (String, String) = (t.scriptAuthor, t.scriptAuthorKind)

    /** The tap the request `r` would store: its code change settled as the versioned writer does. */
    private def changedBy(r: HttpServletRequest, stored: TapConfig = storedTap()): TapConfig = {
        val pair = VersionActor.author(r)
        TapScriptAuthor.settle(stored, codeChange(stored).copy(scriptAuthor = pair._1, scriptAuthorKind = pair._2), "updated", VersionActor.resolve(r))
    }

    // ------------------------------------------------------------ runs

    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:root")
    private def findUser(n: String): Option[User] = users.find(_.username == UserStore.normalize(n))

    private class RunFx extends TapRunner.Effects {
        override def writeTap(t: TapConfig): Unit = ()
        override def readState(tapName: String): String = null
        override def commitState(state: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = ()
        override def readPipeline(name: String): PipelineConfig = if (name == salesOrders.name) salesOrders else null
        override def submit(s: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = "pt"
        override def resolveOwner(label: String): Resolution = if (label == null) Full else TapPrincipal.resolveEnforcedWith(label, findUser, keys.get)
        override def resolveLastEditor(tapName: String): List[Resolution] = throw new IllegalStateException("a recorded tap reads no history")
    }

    private def heldTo(t: TapConfig): TapRunTokens.HeldTo = TapRunner.heldTo(t, "run", None, new RunFx)
    private def readLabels(t: TapConfig): Set[String] = heldTo(t).reads.map(_.label).toSet

    private def readsFinance(t: TapConfig): Boolean = {
        val token = TapRunTokens.issue(t.name, None, 60, heldTo(t))
        try {
            val cb = TapRunTokens.resolve(token).getOrElse(fail("the run token does not resolve"))
            cb.grants("pipeline", "read", CatalogOps.scopeContext("Finance", "session:root"))
        } finally TapRunTokens.revoke(token)
    }

    /** U's own direct code change of T (a signed-in browser session), as the versioned writer settles it. */
    private def directSaveBy(u: User): TapConfig = {
        UserContext.set(u)
        try {
            val (r, _) = ScopeDenialFixtures.request(APIKeyValidator.resolveFromSession(u), "POST", "/api/v1/tap/script")
            changedBy(r)
        } finally UserContext.clear()
    }

    // ================================================================ OWNER RULING 2026-12-09: the third deliberate widening

    test(
        "deliberate (owner ruling 2026-12-09): shape 3 edit of a tap the limited approver does not own is held to the owner and the requester, no longer the approver"
    ) {
        val changed = replayed("pa_s3_edit_ed", chatActor(ed), approver = "olga")(r => changedBy(r))
        assert(pairOf(changed) == ("session:ed", "user"), pairOf(changed).toString)
        assert(changed.createdByKeyLabel == "session:root", "the owner is unchanged")
        val held = readLabels(changed)
        assert(!held.contains("session:olga"), "the approver no longer holds the run: " + held)
        assert(held == Set("session:root", "session:ed"), held.toString)
        // an unrestricted requester: the Finance read v1.66.0 refused (held to olga) is now granted
        assert(readsFinance(changed), "an unrestricted requester's script reads Finance, as on its own direct save")
        // never wider than U's own direct save
        val direct = directSaveBy(ed)
        assert(pairOf(direct) == pairOf(changed) && readLabels(direct) == held && readsFinance(direct))
    }

    test("shape 3 edit by a requester limited to Sales: the Finance read stays refused, exactly as on the requester's own direct save") {
        val changed = replayed("pa_s3_edit_bob", chatActor(bob), approver = "olga")(r => changedBy(r))
        assert(pairOf(changed) == ("session:bob", "user"), pairOf(changed).toString)
        assert(readLabels(changed) == Set("session:root", "session:bob"), readLabels(changed).toString)
        assert(!readsFinance(changed), "a Sales-limited requester's script reads Finance")
        val direct = directSaveBy(bob)
        assert(pairOf(direct) == pairOf(changed) && readLabels(direct) == readLabels(changed) && !readsFinance(direct))
    }

    // ================================================================ the recovery agent as requester

    test("an approved recovery-agent proposal keeps the tap's stored author; the version names recovery-agent, approved by the approver") {
        val stored = storedTap(author = ("session:olga", "user"))
        replayed("pa_recovery", keyActor(recovery), approver = "root") { r =>
            assert(VersionActor.resolve(r) == ai.datris.incident.RecoveryKey.Label, VersionActor.resolve(r))
            assert(TapLastEditor.platform(VersionActor.resolve(r)))
            assert(VersionActor.author(r) == (ai.datris.incident.RecoveryKey.Label, "key"), VersionActor.author(r).toString)
            assert(VersionActor.approvedBy(r).contains("root"), VersionActor.approvedBy(r).toString)
            val changed = changedBy(r, stored)
            assert(pairOf(changed) == ("session:olga", "user"), "the stored author hold was released: " + pairOf(changed))
        }
    }
}
