package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditActorInfo, AuditEntry, AuditLog}
import ai.datris.config.ChatAuthorityFixtures._
import ai.datris.config.ReplayScopeFixtures._
import ai.datris.model.{Capability, DatrisEnvironment, ResolvedKey, TenantContext, User, UserContext}
import ai.datris.policy.{AgentPolicy, PendingAction, PolicyIO, PolicyReplay}
import ai.datris.util.InMemoryUserDb.grants
import ai.datris.util.{APIKeyValidator, InMemoryUserDb, UserStore}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.google.gson.JsonParser
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory

import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: a user limited to some catalogs cannot approve an agent key's
  * request; their approval of another user's chat is held to both
  * (plans/stories/approval-restricted-approver-enforced.md), the replay side
  * (Design "At the replay", Step 3; owner ruling D1 = build the chat fold
  * now, D2 = refuse full-access keys too).
  *
  * `TenantInterceptor.replayIdentity` is called directly (pure, with the
  * lookups passed in), and the real `TenantInterceptor.preHandle` /
  * `PolicyInterceptor.preHandle` are driven on the replay as
  * `PolicyReplay.execute` sends it (as RestrictedApproverReplayOutcomeSpec does).
  *
  * The refusal body is matched on its JSON (`errorKind`
  * `approver_restricted`, the story's message), not on the story's new
  * constant `TenantInterceptor.ApproverRestrictedReplayBody`, so this file compiles
  * before the change (RestrictedApproverRefusalSpec reads the constant
  * reflectively). */
class RestrictedApproverReplaySideSpec extends AnyFunSuite with BeforeAndAfterEach {

    /** Restricted editor: owns Finance, views Sales. */
    private val pia: User =
        User("pia", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Finance" -> "own", "Sales" -> "view"))

    /** Never stored: a chat user who no longer exists. */
    private val ghost: User = User("ghost", "h", User.RoleEditor, null, null, null)

    private val starAgent: ResolvedKey = ResolvedKey(None, "star-agent", Capability.parseList(Seq("*:*")), isLegacyFullAccess = false, keyId = Some("k_star"))

    private var saved: DatrisEnvironment = _
    private var db: InMemoryUserDb = _
    private var store: MemoryStore = _
    private val audit = new ConcurrentLinkedQueue[AuditEntry]()
    @volatile private var keys: Map[String, ResolvedKey] = liveKeys

    private val Token = "tok-restricted-enforced-0001"

    /** The replay-side refusal's message (lead ruling, review follow-up: the
      * approval ends failed there, so it does not say "still pending"). */
    private val RefusalMessage =
        "This request was made with an agent's API key. A user who is not limited to specific catalogs must approve it. This approval was not carried out; ask the agent to request it again."

    private def keysOnEnv: DatrisEnvironment =
        InMemoryUserDb.env(useAuditLog = true).copy(useApiKeys = true, useAgentPolicy = true)

    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        DatrisEnvironment.values = keysOnEnv
        db = new InMemoryUserDb
        (users :+ pia).foreach(db.put)
        UserStore.dbOverride = db
        APIKeyValidator.invalidateCache()
        keys = liveKeys + (starAgent.label -> starAgent)
        APIKeyValidator.resolveByLabelOverride = (l: String) => keys.get(l)
        store = new MemoryStore
        PolicyInterceptor.store = store
        PolicyIO.currentOverride = AgentPolicy()
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => { audit.add(e); () }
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

    // ------------------------------------------------------------ replayIdentity, called directly

    private def lookupKey: String => Option[ResolvedKey] = l => keys.get(l)
    private def lookupUser: String => Option[User] = n => db.user(n)

    private def deleteAction(id: String, actor: AuditActorInfo, pipeline: String = "sales_orders", approver: String = "olga") =
        approved(id, actor, Token, query = Some(deleteQuery(pipeline)), approver = approver)

    private def identityFor(pa: PendingAction, approver: Option[User], useApiKeys: Boolean = true) =
        TenantInterceptor.replayIdentity(pa, uiLegacy, approver, useApiKeys, lookupKey, lookupUser)

    private def assertRefused403(r: Either[(Int, String, String), ResolvedKey], what: String): Unit =
        r match {
            case Left((status, body, _)) =>
                assert(status == 403, what + ": " + status + " " + body)
                val o = JsonParser.parseString(body).getAsJsonObject
                assert(o.get("errorKind").getAsString == "approver_restricted", what + ": " + body)
                assert(o.get("error").getAsString == RefusalMessage, what + ": " + body)
            case Right(rk) => fail(what + ": expected the 403 approver_restricted refusal, got the identity " + rk)
        }

    private def fold(approver: User, requester: User): ResolvedKey =
        TenantInterceptor.heldToRequester(
            TenantInterceptor.approverIdentity(uiLegacy, Some(approver)),
            TenantInterceptor.onBehalfOfIdentity(uiLegacy, requester)
        )

    test(
        "Acceptance 4: replayIdentity refuses a key requester with a restricted approver 403 approver_restricted (unscoped, catalog-limited, owner=self keys)"
    ) {
        for (k <- Seq(opsAgent, salesDeleter, ragBuilder))
            assertRefused403(identityFor(deleteAction("pa_rs_" + k.label, keyActor(k)), Some(olga)), k.label + " approved by olga")
        assertRefused403(identityFor(deleteAction("pa_rs_pia", keyActor(salesDeleter), approver = "pia"), Some(pia)), "sales-deleter approved by pia")
    }

    test("Acceptance 4 (D2): a full-access key requester (legacy, *:*) with a restricted approver is refused too") {
        assertRefused403(identityFor(deleteAction("pa_rs_old", keyActor(oldAgent)), Some(olga)), "old-agent")
        assertRefused403(identityFor(deleteAction("pa_rs_star", keyActor(starAgent)), Some(olga)), "star-agent")
    }

    test(
        "passes today and after: the requester checks come first at the replay: a gone or replaced key is 401, an unreadable key store 503, also for a restricted approver"
    ) {
        keys = keys - "ops-agent"
        identityFor(deleteAction("pa_rs_gone", keyActor(opsAgent)), Some(olga)) match {
            case Left((401, body, _)) => assert(body == TenantInterceptor.RequesterKeyInvalidBody)
            case other => fail("revoked: " + other)
        }
        keys = keys + ("ops-agent" -> opsAgent.copy(keyId = Some("k_new")))
        assert(identityFor(deleteAction("pa_rs_new", keyActor(opsAgent)), Some(olga)).left.toOption.map(_._1).contains(401))
        val unreadable = TenantInterceptor.replayIdentity(
            deleteAction("pa_rs_503", keyActor(opsAgent)),
            uiLegacy,
            Some(olga),
            true,
            _ => throw new IllegalStateException("key store down"),
            lookupUser
        )
        assert(unreadable.left.toOption.map(t => (t._1, t._2)).contains((503, TenantInterceptor.RequesterUncheckedBody)), unreadable.toString)
    }

    test("Acceptance 5: another user's chat approved by a restricted user gets heldToRequester(approver, requester)") {
        for (requester <- Seq(vic, pia, bob, rita, ed)) {
            val got = identityFor(deleteAction("pa_rs_chat_" + requester.username, chatActor(requester)), Some(olga))
            assert(got == Right(fold(olga, requester)), requester.username + "'s chat approved by olga: " + got)
            assert(got.toOption.exists(_.label == "session:olga") && got.toOption.exists(_.restrictedSession), got.toString)
        }
        // pia approving olga's chat: held to Sales view
        val piaOverOlga = identityFor(deleteAction("pa_rs_olga_by_pia", chatActor(olga), approver = "pia"), Some(pia))
        assert(piaOverOlga == Right(fold(pia, olga)), piaOverOlga.toString)
        assert(!piaOverOlga.toOption.get.matchesResourceAction("pipeline", "delete"), "olga's chat through pia keeps no delete: " + piaOverOlga)
    }

    test("Acceptance 5: the fold only narrows: a viewer's chat through a restricted editor keeps no capability the viewer lacks") {
        val got = identityFor(deleteAction("pa_rs_vic", chatActor(vic)), Some(olga)).toOption.getOrElse(fail("refused"))
        val viewer = TenantInterceptor.onBehalfOfIdentity(uiLegacy, vic)
        assert(got.capabilities.forall(c => viewer.grants(c.resource, c.action, c.scope)), got.capabilities.map(_.raw).toString)
        assert(!got.matchesResourceAction("pipeline", "delete"), got.capabilities.map(_.raw).toString)
    }

    test("passes today and after: the restricted approver's own chat, and an admin's or an unrestricted editor's chat, keep the approver's identity") {
        for (requester <- Seq(olga, root, ed)) {
            val got = identityFor(deleteAction("pa_rs_same_" + requester.username, chatActor(requester)), Some(olga))
            assert(got == Right(TenantInterceptor.approverIdentity(uiLegacy, Some(olga))), requester.username + ": " + got)
        }
    }

    test("passes today and after: a chat whose user is gone is 401 and an unreadable user store 503, with a restricted approver") {
        val gone = identityFor(deleteAction("pa_rs_chat_gone", chatActor(ghost)), Some(olga))
        assert(gone.left.toOption.map(t => (t._1, t._2)).contains((401, TenantInterceptor.RequesterUserGoneBody)), gone.toString)
        val down = TenantInterceptor.replayIdentity(
            deleteAction("pa_rs_chat_503", chatActor(vic)),
            uiLegacy,
            Some(olga),
            true,
            lookupKey,
            _ => throw new IllegalStateException("user store down")
        )
        assert(down.left.toOption.map(t => (t._1, t._2)).contains((503, TenantInterceptor.RequesterUncheckedBody)), down.toString)
    }

    test("passes today and after: the ui key as requester, API keys off, and every unrestricted approver are unchanged") {
        keys = keys + ("ui" -> uiLegacy)
        assert(identityFor(deleteAction("pa_rs_ui", keyActor(uiLegacy)), Some(olga)) == Right(TenantInterceptor.approverIdentity(uiLegacy, Some(olga))))
        assert(identityFor(deleteAction("pa_rs_off", keyActor(opsAgent)), Some(olga), useApiKeys = false) == Right(TenantInterceptor.approverIdentity(
            uiLegacy,
            Some(olga)
        )))
        for (approver <- Seq(ed, root, rootFlagged))
            assert(identityFor(deleteAction("pa_rs_by_" + approver.username, keyActor(opsAgent)), Some(approver)) == Right(opsAgent), approver.username)
        // no person named (user sign-in off): the key's own identity
        assert(identityFor(deleteAction("pa_rs_none", keyActor(opsAgent)), None) == Right(opsAgent))
    }

    test("passes today and after: needsUnrestrictedApprover is true only for a restricted approver, API keys on and a key other than ui") {
        def needs(actor: AuditActorInfo, approver: Option[User], keysOn: Boolean = true) =
            TenantInterceptor.needsUnrestrictedApprover(deleteAction("pa_n", actor), approver, keysOn)
        assert(needs(keyActor(opsAgent), Some(olga)))
        assert(needs(keyActor(oldAgent), Some(pia)))
        assert(!needs(keyActor(opsAgent), Some(olga), keysOn = false))
        assert(!needs(keyActor(uiLegacy), Some(olga)))
        assert(!needs(chatActor(vic), Some(olga)))
        assert(!needs(chatActor(olga), Some(olga)))
        for (u <- Seq(ed, root, rootFlagged)) assert(!needs(keyActor(opsAgent), Some(u)), u.username)
        assert(!needs(keyActor(opsAgent), None))
    }

    // ------------------------------------------------------------ the replay, through the interceptors

    private case class Outcome(tenant: Boolean, policy: Boolean, resp: Resp, attrs: mutable.Map[String, AnyRef]) {
        def identity: Option[ResolvedKey] = resolved(attrs)
    }

    private def replay(pa: PendingAction, approver: String): Outcome = {
        store.put(pa)
        seedKey(UiValue, uiLegacy)
        val headers = Seq("x-api-key" -> UiValue, AuditActor.HeaderOnBehalfOf -> approver, PolicyReplay.HeaderApproval -> (pa.id + "." + Token))
        val (r, attrs) = call(pa.method, pa.path, pa.query, pa.body, headers)
        val resp = new Resp
        val t = new TenantInterceptor().preHandle(r, resp.response, null)
        val p = t && new PolicyInterceptor().preHandle(r, resp.response, handler)
        Outcome(t, p, resp, attrs)
    }

    test(
        "Acceptance 4: a verified replay naming a restricted approver for a key requester is refused 403 before the token is used, audited with the approval"
    ) {
        val o = replay(deleteAction("pa_rs_pre", keyActor(opsAgent)), "olga")
        assert(!o.tenant, "the replay must be refused: identity " + o.identity)
        assert(o.resp.status == 403, o.resp.status + " " + o.resp.body)
        val body = JsonParser.parseString(o.resp.body).getAsJsonObject
        assert(body.get("errorKind").getAsString == "approver_restricted" && body.get("error").getAsString == RefusalMessage, o.resp.body)
        assert(store.consumed.isEmpty, "the token was not used: " + store.consumed)
        assert(store.docs("pa_rs_pre").replayTokenHash.isDefined && store.docs("pa_rs_pre").replayConsumedAt.isEmpty, store.docs("pa_rs_pre").toString)
        assert(o.identity.isEmpty, "no identity attached: " + o.identity)
        val denied = audit.asScala.toList.filter(e => e.category == "security" && e.action == "denied")
        assert(denied.size == 1, audit.toString)
        val md = denied.head.metadata.get
        assert(md.get("approvalId").getAsString == "pa_rs_pre" && md.get("originalActor").getAsString == "ops-agent", md.toString)
        assert(denied.head.httpStatus.contains(403), denied.head.toString)
    }

    test("Acceptance 5: a verified replay of another user's chat approved by a restricted user runs with the folded identity") {
        val o = replay(deleteAction("pa_rs_chat_pre", chatActor(vic)), "olga")
        assert(o.tenant, o.resp.status + " " + o.resp.body)
        assert(o.identity.contains(fold(olga, vic)), String.valueOf(o.identity))
    }

    // ------------------------------------------------------------ Acceptance 7: no "next release" log line

    private def allLines[T](f: => T): List[String] = {
        val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[ch.qos.logback.classic.Logger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        rootLogger.addAppender(appender)
        try { f; appender.list.asScala.toList.map(_.getFormattedMessage) }
        finally rootLogger.detachAppender(appender)
    }

    test("Acceptance 7: no log line contains \"next release\" for an approval replay (key, legacy key, another user's chat, own chat, sent twice)") {
        val lines = allLines {
            replay(deleteAction("pa_rs_log_ops", keyActor(opsAgent)), "olga")
            replay(deleteAction("pa_rs_log_old", keyActor(oldAgent), approver = "pia"), "pia")
            replay(deleteAction("pa_rs_log_vic", chatActor(vic)), "olga")
            replay(deleteAction("pa_rs_log_pia", chatActor(pia)), "olga")
            replay(deleteAction("pa_rs_log_own", chatActor(olga)), "olga")
            val twice = deleteAction("pa_rs_log_twice", keyActor(salesDeleter))
            replay(twice, "olga")
            replay(twice, "olga")
        }
        val offending = lines.filter(_.toLowerCase.contains("next release"))
        assert(offending.isEmpty, "log lines announcing the next release: " + offending)
    }
}
