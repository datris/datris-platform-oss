package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditActorInfo, AuditEntry, AuditLog}
import ai.datris.config.ChatAuthorityFixtures._
import ai.datris.config.ReplayScopeFixtures._
import ai.datris.model.{DatrisEnvironment, ResolvedKey, TenantContext, User, UserContext}
import ai.datris.policy.{AgentPolicy, PendingAction, PolicyIO, PolicyReplay}
import ai.datris.util.InMemoryUserDb.grants
import ai.datris.util.{APIKeyValidator, InMemoryUserDb, UserStore}
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory

import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: an approval by a user limited to some catalogs is also held to the
  * requester's access (plans/stories/approval-by-restricted-approver-holds-requester-scope.md),
  * PART R only (owner ruling 2026-12-01: D1 (b), the warning part in this
  * release; nothing is refused or narrowed). Steps 2 and Backward compat:
  * "one WARN log line per affected replay", naming the approval id and
  * saying the next release refuses or narrows it.
  *
  * Drives the real `TenantInterceptor.preHandle` and
  * `PolicyInterceptor.preHandle` on the replay of an approved action as
  * `PolicyReplay.execute` sends it (as ReplayRequesterIdentitySpec does),
  * with WARN lines captured on the root logger, so the line is found
  * wherever in the replay path it is written.
  *
  * Affected (a line): the approver is restricted, API keys are on, and
  * either the requester is an API key other than the platform's own `ui`
  * key (Part E refuses it up front), or the requester is another user's chat
  * and folding the approver's bundle with that user's would drop a
  * capability (Part E narrows it). Not affected (no line): an approver who is
  * not restricted, an admin, the restricted approver's own chat, a chat
  * whose user holds everything the approver holds, the `ui` key as the
  * requester, API keys off, and any request that is not a verified replay.
  *
  * Re-pinned for Part E (plans/stories/approval-restricted-approver-enforced.md):
  * the WARN line is gone. The formerly affected replays are now refused (an
  * agent key's request: 403 `approver_restricted`, token unused) or held to
  * both users' access (another user's chat: `heldToRequester`), and no
  * approval replay writes a WARN line. The not-affected cases run as on
  * v1.64.0. */
class RestrictedApproverReplayOutcomeSpec extends AnyFunSuite with BeforeAndAfterEach {

    /** Restricted editor: owns Finance, views Sales. */
    private val pia: User =
        User("pia", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Finance" -> "own", "Sales" -> "view"))

    private var saved: DatrisEnvironment = _
    private var db: InMemoryUserDb = _
    private var store: MemoryStore = _
    @volatile private var keys: Map[String, ResolvedKey] = liveKeys

    private val Token = "tok-restricted-approver-0001"

    private def keysOnEnv: DatrisEnvironment =
        InMemoryUserDb.env(useAuditLog = true).copy(useApiKeys = true, useAgentPolicy = true)

    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        DatrisEnvironment.values = keysOnEnv
        db = new InMemoryUserDb
        (users :+ pia).foreach(db.put)
        UserStore.dbOverride = db
        APIKeyValidator.invalidateCache()
        keys = liveKeys
        APIKeyValidator.resolveByLabelOverride = (l: String) => keys.get(l)
        store = new MemoryStore
        PolicyInterceptor.store = store
        PolicyIO.currentOverride = AgentPolicy()
        AuditLog.sinkOverride = (_: AuditEntry) => ()
        UserContext.clear()
        TenantContext.clear()
    }

    override def afterEach(): Unit = {
        APIKeyValidator.resolveByLabelOverride = null
        PolicyInterceptor.store = PolicyInterceptor.MongoStore
        PolicyIO.currentOverride = null
        AuditLog.sinkOverride = null
        UserStore.dbOverride = null
        UserContext.clear()
        TenantContext.clear()
        APIKeyValidator.invalidateCache()
        DatrisEnvironment.values = saved
    }

    // ------------------------------------------------------------ the replay

    private case class Outcome(tenant: Boolean, policy: Boolean, resp: Resp, attrs: mutable.Map[String, AnyRef]) {
        def identity: Option[ResolvedKey] = resolved(attrs)
    }

    private def replayHeaders(id: String, approver: String): Seq[(String, String)] =
        (if (DatrisEnvironment.values.useApiKeys) Seq("x-api-key" -> UiValue) else Nil) ++
            Seq(AuditActor.HeaderOnBehalfOf -> approver, PolicyReplay.HeaderApproval -> (id + "." + Token))

    private def send(pa: PendingAction, headers: Seq[(String, String)]): Outcome = {
        if (DatrisEnvironment.values.useApiKeys) seedKey(UiValue, uiLegacy)
        val (r, attrs) = call(pa.method, pa.path, pa.query, pa.body, headers)
        val resp = new Resp
        val t = new TenantInterceptor().preHandle(r, resp.response, null)
        val p = t && new PolicyInterceptor().preHandle(r, resp.response, handler)
        Outcome(t, p, resp, attrs)
    }

    private def replay(pa: PendingAction, approver: String): Outcome = {
        store.put(pa)
        send(pa, replayHeaders(pa.id, approver))
    }

    private def deleteAction(id: String, actor: AuditActorInfo, pipeline: String = "sales_orders", approver: String) =
        approved(id, actor, Token, query = Some(deleteQuery(pipeline)), approver = approver)

    /** WARN lines written while `f` runs. */
    private def withWarns[T](f: => T): (T, List[String]) = {
        val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[ch.qos.logback.classic.Logger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        rootLogger.addAppender(appender)
        try {
            val r = f
            (r, appender.list.asScala.toList.filter(_.getLevel == Level.WARN).map(_.getFormattedMessage))
        } finally rootLogger.detachAppender(appender)
    }

    /** The WARN lines that name approval `id`. */
    private def linesFor(id: String, warns: List[String]): List[String] = warns.filter(_.contains(id))

    /** The identity v1.64.0 attached to the replay of an approval by `approver`
      * (the released restricted-approver branch: the approver's own narrowed
      * session bundle through the carrier). */
    private def released(approver: User): ResolvedKey = TenantInterceptor.onBehalfOfIdentity(uiLegacy, approver)

    private def assertRanAsReleased(o: Outcome, approver: User, what: String): Unit = {
        assert(o.tenant && o.policy, what + ": refused: " + o.resp.status + " " + o.resp.body)
        assert(o.identity.contains(released(approver)), what + ": the identity changed: " + o.identity)
    }

    /** Part E: an agent key's request approved by a restricted user is
      * refused 403 approver_restricted in TenantInterceptor; the token is unused. */
    private def assertRefused(o: Outcome, id: String, what: String): Unit = {
        assert(!o.tenant && !o.policy, what + ": expected the refusal, got the identity " + o.identity)
        assert(o.resp.status == 403, what + ": " + o.resp.status + " " + o.resp.body)
        assert(o.resp.body == TenantInterceptor.ApproverRestrictedReplayBody, what + ": " + o.resp.body)
        assert(o.identity.isEmpty, what + ": no identity attached: " + o.identity)
        assert(!store.consumed.contains(id), what + ": the token was used")
    }

    /** Part E: another user's chat runs with the approver held to the requester. */
    private def assertFolded(o: Outcome, approver: User, requester: User, what: String): Unit = {
        assert(o.tenant && o.policy, what + ": refused: " + o.resp.status + " " + o.resp.body)
        val fold = TenantInterceptor.heldToRequester(released(approver), TenantInterceptor.onBehalfOfIdentity(uiLegacy, requester))
        assert(o.identity.contains(fold), what + ": " + o.identity)
        assert(fold != released(approver), what + ": the fold drops a capability the approver holds")
    }

    private def assertNoLine(id: String, warns: List[String], what: String): Unit =
        assert(linesFor(id, warns).isEmpty, what + ": no WARN line expected for " + id + ": " + linesFor(id, warns))

    // ================================================================ formerly affected: refused or folded, no WARN line

    test("a restricted user approving an agent key's request: the replay is refused 403, the token unused, and no WARN line") {
        val (o, warns) = withWarns(replay(deleteAction("pa_rw_ops", keyActor(opsAgent), approver = "olga"), "olga"))
        assertRefused(o, "pa_rw_ops", "ops-agent approved by olga")
        assertNoLine("pa_rw_ops", warns, "ops-agent approved by olga")
    }

    test(
        "a request both may make (a Sales-limited key deleting in Sales, approved by Sales's owner) is refused too: every key request a restricted user approves"
    ) {
        val (o, warns) = withWarns(replay(deleteAction("pa_rw_both", keyActor(salesDeleter), approver = "olga"), "olga"))
        assertRefused(o, "pa_rw_both", "sales-deleter approved by olga")
        assertNoLine("pa_rw_both", warns, "sales-deleter approved by olga")
    }

    test("a key with no metadata (legacy full access) approved by a restricted user is refused") {
        val (o, warns) = withWarns(replay(deleteAction("pa_rw_old", keyActor(oldAgent), approver = "pia"), "pia"))
        assertRefused(o, "pa_rw_old", "old-agent approved by pia")
        assertNoLine("pa_rw_old", warns, "old-agent approved by pia")
    }

    test("another user's chat whose user holds less than the restricted approver (a viewer) runs with the folded identity, no WARN line") {
        val (o, warns) = withWarns(replay(deleteAction("pa_rw_vic", chatActor(vic), approver = "olga"), "olga"))
        assertFolded(o, olga, vic, "vic's chat approved by olga")
        assertNoLine("pa_rw_vic", warns, "vic's chat approved by olga")
    }

    test("another restricted user's chat holding other catalogs runs with the folded identity, no WARN line") {
        val (o, warns) = withWarns(replay(deleteAction("pa_rw_pia_chat", chatActor(pia), approver = "olga"), "olga"))
        assertFolded(o, olga, pia, "pia's chat approved by olga")
        assertNoLine("pa_rw_pia_chat", warns, "pia's chat approved by olga")
    }

    test("the same refused replay sent twice is refused both times and logs nothing") {
        val pa = deleteAction("pa_rw_twice", keyActor(opsAgent), approver = "olga")
        val (_, warns) = withWarns {
            assertRefused(replay(pa, "olga"), pa.id, "first")
            assertRefused(send(pa, replayHeaders(pa.id, "olga")), pa.id, "second")
        }
        assertNoLine("pa_rw_twice", warns, "sent twice")
        assert(!warns.exists(_.toLowerCase.contains("next release")), warns.toString)
    }

    test("two refused approvals log nothing") {
        val (_, warns) = withWarns {
            replay(deleteAction("pa_rw_a", keyActor(opsAgent), approver = "olga"), "olga")
            replay(deleteAction("pa_rw_b", keyActor(salesDeleter), approver = "olga"), "olga")
        }
        assertNoLine("pa_rw_a", warns, "first approval")
        assertNoLine("pa_rw_b", warns, "second approval")
    }

    // ================================================================ not affected: no line, outcome unchanged

    test("a restricted user approving their own chat's request logs nothing (the fold of an identity with itself)") {
        val (o, warns) = withWarns(replay(deleteAction("pa_rw_own", chatActor(olga), approver = "olga"), "olga"))
        assertRanAsReleased(o, olga, "olga's own chat")
        assertNoLine("pa_rw_own", warns, "olga's own chat")
    }

    test("a restricted user approving the chat of a user who holds everything they hold (an unrestricted editor, an admin) logs nothing") {
        val (o1, w1) = withWarns(replay(deleteAction("pa_rw_ed_chat", chatActor(ed), approver = "olga"), "olga"))
        assertRanAsReleased(o1, olga, "ed's chat approved by olga")
        assertNoLine("pa_rw_ed_chat", w1, "ed's chat approved by olga")
        val (o2, w2) = withWarns(replay(deleteAction("pa_rw_root_chat", chatActor(root), approver = "olga"), "olga"))
        assertRanAsReleased(o2, olga, "root's chat approved by olga")
        assertNoLine("pa_rw_root_chat", w2, "root's chat approved by olga")
    }

    test("a request made under the platform's own ui key, approved by a restricted user, logs nothing") {
        keys = liveKeys + ("ui" -> uiLegacy)
        val (o, warns) = withWarns(replay(deleteAction("pa_rw_ui", keyActor(uiLegacy), approver = "olga"), "olga"))
        assertRanAsReleased(o, olga, "ui key approved by olga")
        assertNoLine("pa_rw_ui", warns, "ui key approved by olga")
    }

    test("an approver who is not restricted, or an admin (also one flagged restricted), logs nothing and the replay runs with the key's own identity") {
        for (approver <- Seq(ed, root, rootFlagged)) {
            val id = "pa_rw_by_" + approver.username
            val (o, warns) = withWarns(replay(deleteAction(id, keyActor(opsAgent), approver = approver.username), approver.username))
            assert(o.tenant && o.policy, approver.username + ": " + o.resp.body)
            assert(o.identity.contains(opsAgent), approver.username + ": " + o.identity)
            assertNoLine(id, warns, "approved by " + approver.username)
        }
    }

    test("API keys off: a restricted user's approval logs nothing and runs as before") {
        DatrisEnvironment.values = keysOnEnv.copy(useApiKeys = false)
        val anon = AuditActorInfo("api-key", AuditActor.Anonymous, keyLabel = Some(AuditActor.Anonymous), legacyFullAccess = true)
        val (o, warns) = withWarns(replay(deleteAction("pa_rw_keys_off", anon, approver = "olga"), "olga"))
        assert(o.tenant && o.policy, o.resp.body)
        assert(o.identity.contains(TenantInterceptor.onBehalfOfIdentity(anonymous, olga)), String.valueOf(o.identity))
        assertNoLine("pa_rw_keys_off", warns, "keys off")
    }

    test("an ordinary request on behalf of a restricted user (no approval) logs nothing about approvals") {
        seedKey(UiValue, uiLegacy)
        val (r, _) = call("DELETE", DeletePath, Some(deleteQuery("sales_orders")), None, Seq("x-api-key" -> UiValue, AuditActor.HeaderOnBehalfOf -> "olga"))
        val (ok, warns) = withWarns(new TenantInterceptor().preHandle(r, new Resp().response, null))
        assert(ok)
        assert(!warns.exists(_.toLowerCase.contains("next release")), warns.toString)
    }
}
