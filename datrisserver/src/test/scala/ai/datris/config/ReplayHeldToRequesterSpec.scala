package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditActorInfo
import ai.datris.config.ChatAuthorityFixtures._
import ai.datris.config.ReplayScopeFixtures._
import ai.datris.model.{Capability, ResolvedKey, User}
import ai.datris.policy.PendingAction
import ai.datris.util.APIKeyValidator
import ai.datris.util.InMemoryUserDb.grants
import org.scalatest.funsuite.AnyFunSuite

/** Story: an approval by a user limited to some catalogs is also held to the
  * requester's access (plans/stories/approval-by-restricted-approver-holds-requester-scope.md),
  * PART R, Step 1 and Acceptance bullet 2 (`ReplayHeldToRequesterSpec`).
  * Owner ruling 2026-12-01: D1 (b); in this release both functions exist and
  * are used only to decide whether to log (Step 2), never to decide access.
  *
  * Pinned seams (do not exist at dad6405e), beside `replayIdentity` in
  * `object TenantInterceptor`, both pure (no store, no thread-local):
  * {{{
  * /** The restricted approver's identity held to the requesting user's
  *   * session identity: the approver's capabilities kept only where the
  *   * requester grants them under the same scope (the narrowTo operation),
  *   * still a restricted session carrying the approver's label. */
  * private[config] def heldToRequester(approverIdentity: ResolvedKey, requesterIdentity: ResolvedKey): ResolvedKey
  *
  * /** True when the next release refuses this approval up front: the
  *   * approver is restricted, API keys are on, and the requester is an API
  *   * key other than the platform's own `ui` key (chats are folded, not refused). */
  * private[config] def needsUnrestrictedApprover(pa: PendingAction, approver: Option[User], useApiKeys: Boolean): Boolean
  * }}}
  * Identities below are what `replayIdentity` already builds for each side:
  * `onBehalfOfIdentity(ui, user)` (a restricted user's narrowed bundle, an
  * unrestricted user's role bundle, an admin's relabelled carrier). */
class ReplayHeldToRequesterSpec extends AnyFunSuite {

    /** Restricted editor: owns Finance, views Sales. */
    private val pia: User =
        User("pia", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Finance" -> "own", "Sales" -> "view"))

    private def id(u: User): ResolvedKey = TenantInterceptor.onBehalfOfIdentity(uiLegacy, u)

    private val Catalogs = Seq("Sales", "Finance", "Ops")

    /** Every (resource, action) either side's bundle names, unscoped. */
    private def pairs(ids: ResolvedKey*): Seq[(String, String)] =
        (ids.flatMap(_.capabilities) ++ APIKeyValidator.roleToCapabilities(User.RoleEditor)).map(c => c.resource -> c.action).distinct

    private def contexts: Seq[Map[String, String]] = Map.empty[String, String] +: Catalogs.map(c => Map("catalog" -> c))

    private def assertRestrictedAsApprover(out: ResolvedKey, approver: ResolvedKey, what: String): Unit = {
        assert(out.restrictedSession, what + ": the result is a restricted session: " + out)
        assert(out.label == approver.label, what + ": the result carries the approver's label: " + out.label)
        assert(!out.isLegacyFullAccess && !out.isFullAccess, what + ": " + out)
    }

    // ================================================================ heldToRequester

    test("an identity folded with itself is unchanged") {
        for (u <- Seq(olga, pia, bob)) {
            val a = id(u)
            assert(TenantInterceptor.heldToRequester(a, a) == a, u.username)
        }
    }

    test("a restricted approver folded with a viewer keeps no write capability") {
        val viewerOnly: Set[(String, String)] = APIKeyValidator.roleToCapabilities(User.RoleViewer).map(c => c.resource -> c.action).toSet
        val writes = APIKeyValidator.roleToCapabilities(User.RoleEditor).map(c => c.resource -> c.action).filterNot(viewerOnly.contains)
        assert(writes.contains("pipeline" -> "delete") && writes.contains("tap" -> "run"), writes.toString)
        for (viewer <- Seq(vic, rita)) {
            val out = TenantInterceptor.heldToRequester(id(olga), id(viewer))
            for ((r, a) <- writes; ctx <- contexts)
                assert(!out.grants(r, a, ctx), viewer.username + ": " + r + ":" + a + " " + ctx + " kept in " + out.capabilities.map(_.raw))
            // what is kept is what both read: Sales pipelines, for instance
            assert(out.grants("pipeline", "read", Map("catalog" -> "Sales")), out.capabilities.map(_.raw).toString)
            assertRestrictedAsApprover(out, id(olga), "viewer " + viewer.username)
        }
    }

    test("with an admin requester the approver's identity is unchanged") {
        for (admin <- Seq(root, rootFlagged)) {
            assert(TenantInterceptor.heldToRequester(id(olga), id(admin)) == id(olga), admin.username)
            assert(TenantInterceptor.heldToRequester(id(pia), id(admin)) == id(pia), admin.username)
        }
        // so is a requester whose role bundle holds everything the approver holds
        assert(TenantInterceptor.heldToRequester(id(olga), id(ed)) == id(olga))
    }

    test("with a restricted requester it keeps exactly the catalogs and actions both hold") {
        for ((approver, requester) <- Seq(olga -> pia, pia -> olga, olga -> bob, pia -> rita)) {
            val a = id(approver)
            val q = id(requester)
            val out = TenantInterceptor.heldToRequester(a, q)
            val what = approver.username + " approving " + requester.username + "'s chat"
            for ((r, act) <- pairs(a, q); ctx <- contexts)
                assert(
                    out.grants(r, act, ctx) == (a.grants(r, act, ctx) && q.grants(r, act, ctx)),
                    what + ": " + r + ":" + act + " " + ctx + " -> " + out.capabilities.map(_.raw)
                )
            assertRestrictedAsApprover(out, a, what)
        }
        // olga owns Sales, pia only views it and owns Finance: only Sales reads survive
        val out = TenantInterceptor.heldToRequester(id(olga), id(pia))
        assert(out.grants("pipeline", "read", Map("catalog" -> "Sales")))
        assert(!out.grants("pipeline", "delete", Map("catalog" -> "Sales")))
        assert(!out.grants("pipeline", "read", Map("catalog" -> "Finance")))
    }

    test("the result is always a restricted session carrying the approver's label") {
        for (approver <- Seq(olga, pia, bob); requester <- Seq(olga, pia, bob, rita, vic, ed, root, rootFlagged)) {
            val out = TenantInterceptor.heldToRequester(id(approver), id(requester))
            assertRestrictedAsApprover(out, id(approver), approver.username + " / " + requester.username)
            assert(out.capabilities.forall(c => id(approver).grants(c.resource, c.action, c.scope)), "only ever narrows: " + out.capabilities.map(_.raw))
        }
    }

    // ================================================================ needsUnrestrictedApprover

    private def action(actor: AuditActorInfo): PendingAction = approved("pa_n", actor, "t", query = Some(deleteQuery("sales_orders")))

    private val selfOnly: ResolvedKey =
        ResolvedKey(
            None,
            "self-deleter",
            Capability.parseList(Seq("pipeline:read:owner=self", "pipeline:delete:owner=self")),
            isLegacyFullAccess = false,
            keyId = Some("k_self")
        )

    test("needsUnrestrictedApprover: a restricted approver, API keys on, a requester that is an agent's API key") {
        for (k <- Seq(opsAgent, salesDeleter, oldAgent, selfOnly); approver <- Seq(olga, pia))
            assert(TenantInterceptor.needsUnrestrictedApprover(action(keyActor(k)), Some(approver), useApiKeys = true), k.label + " / " + approver.username)
    }

    test("needsUnrestrictedApprover is false for a chat, the ui key, API keys off, no approver, an unrestricted approver or an admin") {
        def needs(actor: AuditActorInfo, approver: Option[User], keysOn: Boolean = true) =
            TenantInterceptor.needsUnrestrictedApprover(action(actor), approver, keysOn)
        // chats are folded, not refused: the approver's own and another user's
        for (u <- Seq(olga, pia, ed, vic, root)) assert(!needs(chatActor(u), Some(olga)), "chat of " + u.username)
        assert(!needs(keyActor(uiLegacy), Some(olga)), "the platform's own key")
        assert(!needs(keyActor(opsAgent), Some(olga), keysOn = false), "API keys off")
        assert(!needs(keyActor(opsAgent), None), "no approver named (user sign-in off)")
        for (u <- Seq(ed, root, rootFlagged)) assert(!needs(keyActor(opsAgent), Some(u)), "approved by " + u.username)
    }
}
