package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditActorInfo, AuditApprovalInfo, AuditLog}
import ai.datris.model.{DatrisEnvironment, DatrisException, ResolvedKey, TenantContext, User}
import ai.datris.policy.{PendingAction, ReplayAuthority}
import ai.datris.util.{APIKeyValidator, LogSafe, RevokedKeyException, UserStore}
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.servlet.AsyncHandlerInterceptor

object TenantInterceptor {

    /** A 403 (or a hidden 404) answered to a request that presented a tap
      * run token, recorded on the token with the route pattern (no item
      * names) and the route's capability ([[ai.datris.auth.TapRunTokens.noteAnswer]]).
      * Never throws. */
    private[config] def noteTapCallbackAnswer(request: HttpServletRequest, response: HttpServletResponse): Unit =
        try {
            val token = request.getHeader("x-api-key")
            val status = response.getStatus
            if (token != null && token.startsWith("trt_") && (status == 403 || status == 404)) {
                val route = Option(request.getAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)).map(_.toString).orNull
                val required =
                    ai.datris.auth.CapabilityRoutes.lookup(ai.datris.auth.RequestPaths.method(request), ai.datris.auth.RequestPaths.path(request)) match {
                        case ai.datris.auth.RouteCheck.Require(r, a) => Some(r -> a)
                        case any: ai.datris.auth.RouteCheck.RequireAny => Some(any.primary)
                        case _ => None
                    }
                ai.datris.auth.TapRunTokens.noteAnswer(token, request.getMethod, route, status, required, ai.datris.auth.CapabilityCheck.failedChecks(request))
            }
        } catch { case e: Throwable if scala.util.control.NonFatal(e) => () }

    /** Request attribute name under which the ResolvedKey is stored.
      * Controllers and the CapabilityInterceptor read it via
      * `request.getAttribute(TenantInterceptor.ResolvedKeyAttr)`. */
    val ResolvedKeyAttr: String = "ai.datris.resolvedKey"

    /** Request attribute set (to the failure reason) when the request
      * PRESENTED an x-api-key that could not be resolved — revoked, unknown,
      * or malformed. CapabilityInterceptor denies such requests instead of
      * treating them like a request that carried no key at all. */
    val ApiKeyRejectedAttr: String = "datris.apiKeyRejected"

    /** Request attribute set (to the key's LABEL, never its value) when the
      * rejected key was a known-but-revoked key. Unknown values leave it unset
      * so the audit log never echoes a presented value. */
    val ApiKeyRejectedLabelAttr: String = "datris.apiKeyRejectedLabel"

    /** The reason recorded for a presented key that could not be resolved
      * (plans/stories/api-key-rejected-at-startup.md, Decision 4). A
      * [[DatrisException]] is the key check's own answer (unknown, missing,
      * revoked, store outage, absent key secret, unparseable metadata) and
      * keeps its message; any other throwable is a fault in the server
      * (a half-built environment, an unreadable store) and becomes
      * [[APIKeyValidator.KeyCheckFailedMessage]], answered 503, never 401. */
    private[config] def rejectionReason(e: Throwable): String = e match {
        case d: DatrisException => Option(d.getMessage).getOrElse(d.getClass.getSimpleName)
        case _ => APIKeyValidator.KeyCheckFailedMessage
    }

    /** Longest request path written into the rejection line; a longer one
      * is cut there and ends in `...`. */
    private[config] val LoggedPathMax: Int = 200

    /** `Rejected presented x-api-key: <reason> (route=<METHOD> <path>, from=<address>)`,
      * each part made log-safe, the path cut at [[LoggedPathMax]] characters.
      * `from=` is the address the connection came from (a proxy's, when there
      * is one). Never any part of the key; no query string. */
    private[config] def rejectionLogLine(reason: String, request: HttpServletRequest): String = {
        val uri = String.valueOf(request.getRequestURI)
        val path = if (uri.length > LoggedPathMax) uri.take(LoggedPathMax) + "..." else uri
        "Rejected presented x-api-key: " + LogSafe.text(reason) +
            " (route=" + LogSafe.text(request.getMethod + " " + path) +
            ", from=" + LogSafe.text(request.getRemoteAddr) + ")"
    }

    /** Logs the rejection of a presented key and returns its reason
      * ([[rejectionReason]]). The key check's own answer (a DatrisException)
      * is one INFO line; a fault in the server is one WARN line that also
      * names the exception class (never its message, which could echo
      * anything), with the stack trace at DEBUG. */
    private[config] def logRejection(logger: org.slf4j.Logger, e: Throwable, request: HttpServletRequest): String = {
        val reason = rejectionReason(e)
        val line = rejectionLogLine(reason, request)
        e match {
            case _: DatrisException => logger.info(line)
            case _ =>
                logger.warn(line + " [" + e.getClass.getName + "]")
                logger.debug("x-api-key check fault", e)
        }
        reason
    }

    /** True when the header carries a non-blank value. A blank header is
      * treated exactly like no header (pre-existing behaviour). */
    def presented(apiKey: String): Boolean = apiKey != null && apiKey.trim.nonEmpty

    /** Request attribute holding the carrier's own ResolvedKey (before the
      * on-behalf-of narrowing or relabel), set together with
      * `AuditActor.OnBehalfOfAttr`. CapabilityInterceptor restores it when the
      * request turns out to carry its own sign-in session (the header is
      * ignored on such a request). */
    val OnBehalfOfCarrierAttr: String = "ai.datris.onBehalfOfCarrier"

    /** `errorKind` of [[UnverifiedUserBody]]. */
    final val UnverifiedUserErrorKind: String = "acting_user_unverified"

    /** `errorKind` of [[UserStoreUnavailableBody]]. */
    final val UserStoreUnavailableErrorKind: String = "user_store_unavailable"

    /** Body of the 401 a trusted carrier gets when the on-behalf-of user is
      * unknown or was deleted. Names neither the user nor the carrier, and is
      * not the capability-denied body: the identity, not a permission, failed. */
    val UnverifiedUserBody: String =
        "{\"error\":\"The user this request acts for could not be verified\",\"errorKind\":\"" + UnverifiedUserErrorKind + "\"}"

    /** Body of the 503 a trusted carrier gets when the user store could not
      * be read to resolve the on-behalf-of user. */
    val UserStoreUnavailableBody: String =
        "{\"error\":\"The user this request acts for could not be checked: the user store is unavailable\",\"errorKind\":\"" + UserStoreUnavailableErrorKind + "\"}"

    /** The identity a trusted carrier (`ui`, or the keys-off identity) gets
      * acting on behalf of `user`. Pure: reads no thread-local and no store.
      *   - an admin (`user.role == User.RoleAdmin`, exactly): the carrier's
      *     own bundle, relabelled `session:<user>` (attribution only);
      *   - anyone else: the user's session bundle
      *     (`APIKeyValidator.resolveFromSession`: the role bundle, or the
      *     catalog-grant bundle for a restricted user), kept only where the
      *     carrier itself grants it, with `restrictedSession` as the bundle
      *     has it. This only ever narrows.
      * `approvalReplay` no longer changes the result (kept for existing
      * callers): a verified replay gets [[replayIdentity]] instead. */
    def onBehalfOfIdentity(carrier: ResolvedKey, user: User, approvalReplay: Boolean = false): ResolvedKey =
        if (user.role == User.RoleAdmin) carrier.copy(label = "session:" + user.username)
        else narrowTo(carrier, APIKeyValidator.resolveFromSession(user))

    /** The approver's identity for an approval replay, used where the
      * replay does not run with its requester's (API keys off, the
      * platform's own key as the requester, or, held to the requesting
      * user's, a restricted approver of a chat: [[replayIdentity]]): with
      * no approver named (user sign-in off)
      * the carrier itself; an admin or an approver who is not restricted
      * the carrier's bundle relabelled `session:<approver>`; a restricted
      * approver their own narrowed bundle. */
    private[config] def approverIdentity(carrier: ResolvedKey, approver: Option[User]): ResolvedKey =
        approver match {
            case None => carrier
            case Some(u) if u.role == User.RoleAdmin || !u.isRestricted => carrier.copy(label = "session:" + u.username)
            case Some(u) => onBehalfOfIdentity(carrier, u)
        }

    /** The carrier `rk` acting for the user whose session bundle is
      * `bundle`: the bundle's capabilities, kept only where `rk` itself
      * grants them under the same scope, with the bundle's label. Only ever
      * narrows. */
    private def narrowTo(rk: ResolvedKey, bundle: ResolvedKey): ResolvedKey = {
        val narrowed =
            if (rk.isLegacyFullAccess) bundle.capabilities
            else bundle.capabilities.filter(c => rk.grants(c.resource, c.action, c.scope))
        rk.copy(
            label = bundle.label,
            capabilities = narrowed,
            isLegacyFullAccess = false,
            restrictedSession = bundle.restrictedSession,
            // The session bundle holds only applied scopes; the key's inert
            // ones are not the bundle's.
            inertCapabilities = Nil
        )
    }

    /** Body of the 401 a verified approval replay gets when the key that
      * requested the action was revoked (or re-issued under its label) since. */
    val RequesterKeyInvalidBody: String =
        "{\"error\":\"The key that requested this action is no longer valid, so the approved action was not carried out\",\"errorKind\":\"requester_key_invalid\"}"

    /** Body of the 401 a verified approval replay gets when the user whose
      * chat requested the action no longer exists. */
    val RequesterUserGoneBody: String =
        "{\"error\":\"The user whose chat requested this action no longer exists, so the approved action was not carried out\",\"errorKind\":\"requester_user_gone\"}"

    /** `errorKind` of the 403 a user limited to specific catalogs gets when
      * approving a request made with an agent's API key. */
    val ApproverRestrictedErrorKind: String = "approver_restricted"

    /** Body of that 403 from `ApprovalsAPIController.approve`: the approval
      * stays pending. */
    val ApproverRestrictedBody: String =
        "{\"error\":\"This request was made with an agent's API key. A user who is not limited to specific catalogs must approve it. It is still pending.\",\"errorKind\":\"" +
            ApproverRestrictedErrorKind + "\"}"

    /** Body of the same refusal from a verified replay ([[replayIdentity]]):
      * the approval was already decided and ends failed, so it is not pending
      * and cannot be approved again. Same `errorKind`. */
    val ApproverRestrictedReplayBody: String =
        "{\"error\":\"This request was made with an agent's API key. A user who is not limited to specific catalogs must approve it. This approval was not carried out; ask the agent to request it again.\",\"errorKind\":\"" + ApproverRestrictedErrorKind + "\"}"

    /** Body of the 503 a verified approval replay gets when the key store or
      * the user store could not be read to check its requester. */
    val RequesterUncheckedBody: String =
        "{\"error\":\"The requester of this action could not be checked right now, so the approved action was not carried out. " +
            "Try again later: the agent can request the action again and it can then be approved\",\"errorKind\":\"requester_unchecked\"}"

    /** True when both sides hold a key id and they differ: the label now
      * names a different key. A side with no id (queued before key ids were
      * recorded, or a key issued before they existed) matches on the label. */
    private[config] def otherKey(queued: Option[String], current: Option[String]): Boolean =
        (queued, current) match {
            case (Some(q), Some(c)) => q != c
            case _ => false
        }

    /** The identity the verified replay of `pa` runs with: the requester's
      * current access, never more.
      *   - API keys off: [[approverIdentity]], as before (the API is open);
      *   - a chat (actor `assistant`, or a `user`): that user's on-behalf-of
      *     identity through the presenting carrier ([[onBehalfOfIdentity]]);
      *     a user that no longer exists refuses 401;
      *   - the platform's own `ui` key as the requester: [[approverIdentity]],
      *     as before;
      *   - any other key: the key now issued under the label
      *     (`APIKeyValidator.resolveByLabel`), refused 401 when it is gone,
      *     revoked or a different key ([[otherKey]]);
      *   - a store that cannot be read refuses 503: nothing runs.
      * `approver` is None when no person is named (user sign-in off). For a
      * chat or a key approved by a restricted user (limited to some
      * catalogs), the requester is checked as above first (401/503); then a
      * key requester is refused 403 [[ApproverRestrictedReplayBody]] (approve
      * refuses it up front, so this is reached only when the approver became
      * restricted after the click, or an older instance approved it), and a
      * chat runs with the approver's identity held to the requesting user's
      * ([[heldToRequester]]: still the approver's label, which owns what the
      * replay creates). Otherwise the result is the requester's identity unchanged,
      * so the rules for keys apply exactly as on a direct call by that key
      * and what the replay creates is the requester's. */
    private[config] def replayIdentity(
        pa: PendingAction,
        carrier: ResolvedKey,
        approver: Option[User],
        useApiKeys: Boolean,
        lookupKey: String => Option[ResolvedKey],
        lookupUser: String => Option[User]
    ): Either[(Int, String, String), ResolvedKey] = {
        if (!useApiKeys) return Right(approverIdentity(carrier, approver))
        val actor = pa.actor
        val chat = actor.actorType == "assistant" || actor.actorType == "user"
        val label = actor.keyLabel.getOrElse(actor.label)
        if (!chat && label == AuditActor.UiKeyLabel) return Right(approverIdentity(carrier, approver))
        val requester: Either[(Int, String, String), ResolvedKey] =
            try
                if (chat)
                    actor.username.flatMap(lookupUser) match {
                        case Some(u) => Right(onBehalfOfIdentity(carrier, u))
                        case None => Left((HttpServletResponse.SC_UNAUTHORIZED, RequesterUserGoneBody, "approval requester user no longer exists"))
                    }
                else
                    lookupKey(label) match {
                        case Some(rk) if !otherKey(actor.keyId, rk.keyId) => Right(rk)
                        case _ => Left((HttpServletResponse.SC_UNAUTHORIZED, RequesterKeyInvalidBody, "approval requester key is no longer valid"))
                    }
            catch {
                case e: Exception =>
                    Left((
                        HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                        RequesterUncheckedBody,
                        "approval requester could not be checked: " + LogSafe.text(String.valueOf(e.getMessage)).take(200)
                    ))
            }
        if (approver.exists(_.isRestricted))
            requester.flatMap { rq =>
                // An agent key's request needs an approver who is not
                // restricted (approve refuses it up front; this catches an
                // approver restricted since the click, or an older instance).
                if (!chat) Left((HttpServletResponse.SC_FORBIDDEN, ApproverRestrictedReplayBody, "approval approver is limited to specific catalogs"))
                // Another user's chat: what both the approver and the
                // requesting user may do.
                else Right(heldToRequester(approverIdentity(carrier, approver), rq))
            }
        else requester
    }

    /** True when the requester of `pa` is an API key other than the
      * platform's own `ui` key (not a chat). Pure. */
    private[datris] def agentKeyRequester(pa: PendingAction): Boolean = {
        val actor = pa.actor
        val chat = actor.actorType == "assistant" || actor.actorType == "user"
        !chat && actor.keyLabel.getOrElse(actor.label) != AuditActor.UiKeyLabel
    }

    /** The restricted approver's identity held to the requesting user's
      * session identity: the approver's capabilities kept only where the
      * requester grants them under the same scope (the [[narrowTo]]
      * operation), still a restricted session carrying the approver's label.
      * Exact for two session identities (their bundles carry only `catalog=`
      * scopes or none). Only ever narrows. Pure.
      *
      * Not shared with the tap run token's intersection
      * ([[ai.datris.auth.TapRunTokens]]): that one rebuilds a reads-only
      * bundle with merged scopes, `owner=self` resolved and a limit marker,
      * while this keeps the approver's own capabilities untouched (an
      * identity folded with itself is equal to itself) and keeps writes. */
    private[config] def heldToRequester(approverIdentity: ResolvedKey, requesterIdentity: ResolvedKey): ResolvedKey =
        if (requesterIdentity.isFullAccess) approverIdentity.copy(restrictedSession = true)
        else
            approverIdentity.copy(
                capabilities = approverIdentity.capabilities.filter(c => requesterIdentity.grants(c.resource, c.action, c.scope)),
                isLegacyFullAccess = false,
                restrictedSession = true
            )

    /** True when a restricted approver may not approve `pa`: the approver
      * is restricted (limited to specific catalogs), API keys are on, and the
      * requester is an API key other than the platform's own `ui` key
      * (chats are folded with [[heldToRequester]], not refused). Pure.
      * `ApprovalsAPIController.approve` refuses such an approval up front
      * (403 [[ApproverRestrictedBody]], still pending); [[replayIdentity]]
      * refuses the replay the same way ([[ApproverRestrictedReplayBody]]). */
    private[datris] def needsUnrestrictedApprover(pa: PendingAction, approver: Option[User], useApiKeys: Boolean): Boolean =
        useApiKeys && approver.exists(_.isRestricted) && agentKeyRequester(pa)

    /** Request attribute TenantInterceptor sets on a request it verified as
      * the replay of an approved action ([[ReplayAuthority]]) and gave the
      * requester's identity: a [[VerifiedReplay]]. PolicyInterceptor uses
      * the one-time token only on a request that holds this record for that
      * approval, so the check that set the identity and the use of the token
      * cannot disagree. */
    val ReplayVerifiedAttr: String = "ai.datris.policy.replayVerified"

    /** The approval a request was verified as, the key that presented it,
      * the person who approved it (None when user sign-in is off), and the
      * requester's label as the approval records it (`originalActor`).
      *
      * Set only by [[TenantInterceptor]] from the approval record it
      * verified (never from a header or the body), it also carries what the
      * audit row's `approval` block says
      * (plans/stories/approval-replay-audit-actor.md), for any reader of the
      * replay to use without deriving it again:
      *   - `requestedBy`: the queued request's actor, as the approval stores it;
      *   - `approvedBy`: the deciding username from the approval record, None
      *     when no person is named (user sign-in off);
      *   - `ranAs`: the label of the identity the replay runs with (the
      *     `Right` of [[replayIdentity]]);
      *   - `access`: whose access that is ([[replayAccess]]:
      *     [[AuditApprovalInfo.AccessRequester]],
      *     [[AuditApprovalInfo.AccessApproverHeldToRequester]] or
      *     [[AuditApprovalInfo.AccessApprover]]);
      *   - `requesterKind`: `key` (an agent key's request) or `user` (a
      *     chat's), only where the replay runs with the requester's access
      *     (`access` is not `approver`): see [[requester]].
      * The defaults keep older constructions (specs) compiling; the server
      * always fills them. */
    final case class VerifiedReplay(
        approvalId: String,
        carrier: ResolvedKey,
        approver: Option[User],
        originalActor: Option[String] = None,
        requestedBy: Option[AuditActorInfo] = None,
        approvedBy: Option[String] = None,
        ranAs: Option[String] = None,
        access: Option[String] = None,
        requesterKind: Option[String] = None
    ) {

        /** The requester the replay runs for, as (label, kind): a chat
          * `("session:<user>", "user")`, an agent key `(<key label>, "key")`;
          * None where the replay runs with the approver's access (API keys
          * off, or the platform's own `ui` key as the requester). */
        def requester: Option[(String, String)] =
            for { by <- requestedBy; kind <- requesterKind } yield
                if (kind == RequesterKindUser) ("session:" + by.username.getOrElse(by.label.stripPrefix("session:")), kind)
                else (by.keyLabel.getOrElse(by.label), kind)

        /** The audit row's `approval` block for this replay. */
        def approval: Option[AuditApprovalInfo] =
            requestedBy.map(by => AuditApprovalInfo(approvalId, by, approvedBy, ranAs, access))
    }

    /** `VerifiedReplay.requesterKind` of an agent key's request. */
    val RequesterKindKey: String = "key"

    /** `VerifiedReplay.requesterKind` of a chat's request. */
    val RequesterKindUser: String = "user"

    def verifiedReplay(request: HttpServletRequest): Option[VerifiedReplay] =
        if (request == null) None else Option(request.getAttribute(ReplayVerifiedAttr)).collect { case v: VerifiedReplay => v }

    /** Request attribute holding a [[RefusedReplay]]: the approved request
      * the platform's own carrier presented was refused before it ran (its
      * requester gone 401, a store unreadable 503, its approver restricted
      * 403, or its token already used). Read by the audit log only. */
    val ReplayRefusedAttr: String = "ai.datris.policy.replayRefused"

    /** A replay of approval `approvalId` refused before anything ran, from
      * the approval record the server read: the carrier that presented it,
      * the person named as approver (None: none named), the requester as the
      * approval stores it, and the deciding username. Its audit row carries
      * `approval {id, requestedBy, approvedBy}` and names the approver as
      * actor (the carrier when none is named). */
    final case class RefusedReplay(
        approvalId: String,
        carrier: ResolvedKey,
        approver: Option[User],
        requestedBy: AuditActorInfo,
        approvedBy: Option[String]
    ) {
        def approval: AuditApprovalInfo = AuditApprovalInfo(approvalId, requestedBy, approvedBy)
    }

    def refusedReplay(request: HttpServletRequest): Option[RefusedReplay] =
        if (request == null) None else Option(request.getAttribute(ReplayRefusedAttr)).collect { case v: RefusedReplay => v }

    /** The deciding username of `pa` when a person is named for its replay
      * (`approver` defined), else None. From the approval record. */
    private[config] def approvedByOf(pa: PendingAction, approver: Option[User]): Option[String] =
        if (approver.isEmpty) None else pa.decidedBy.orElse(approver.map(_.username))

    /** Whose access the verified replay of `pa` runs with: the same branches
      * as [[replayIdentity]], for a replay it lets run. Pure.
      *   - API keys off, or the platform's own `ui` key as the requester:
      *     [[AuditApprovalInfo.AccessApprover]];
      *   - a chat approved by a user limited to specific catalogs:
      *     [[AuditApprovalInfo.AccessApproverHeldToRequester]];
      *   - otherwise (a key, or a chat approved by an unrestricted user or
      *     with no person named): [[AuditApprovalInfo.AccessRequester]]. */
    private[datris] def replayAccess(pa: PendingAction, approver: Option[User], useApiKeys: Boolean): String = {
        if (!useApiKeys) return AuditApprovalInfo.AccessApprover
        val actor = pa.actor
        val chat = actor.actorType == "assistant" || actor.actorType == "user"
        if (!chat && actor.keyLabel.getOrElse(actor.label) == AuditActor.UiKeyLabel) AuditApprovalInfo.AccessApprover
        else if (chat && approver.exists(_.isRestricted)) AuditApprovalInfo.AccessApproverHeldToRequester
        else AuditApprovalInfo.AccessRequester
    }

    /** The [[VerifiedReplay]] of `pa` presented by `carrier` for `approver`,
      * running with `identity` (the `Right` of [[replayIdentity]]). Pure. */
    private[config] def verifiedOf(
        pa: PendingAction,
        carrier: ResolvedKey,
        approver: Option[User],
        identity: ResolvedKey,
        useApiKeys: Boolean
    ): VerifiedReplay = {
        val access = replayAccess(pa, approver, useApiKeys)
        val chat = pa.actor.actorType == "assistant" || pa.actor.actorType == "user"
        VerifiedReplay(
            pa.id,
            carrier,
            approver,
            originalActor = Some(pa.actor.label),
            requestedBy = Some(pa.actor),
            approvedBy = approvedByOf(pa, approver),
            ranAs = Some(identity.label),
            access = Some(access),
            requesterKind = if (access == AuditApprovalInfo.AccessApprover) None else Some(if (chat) RequesterKindUser else RequesterKindKey)
        )
    }

    /** Must PolicyInterceptor find a [[VerifiedReplay]] before it uses an
      * approval token on this request? Yes for a request the platform's own
      * carrier presented: the `ui` key with API keys on, or, with keys off, a
      * request naming a user to act for. Those are the requests whose
      * identity depends on the verification. (With keys off and no user
      * named, the request already has the open API's full access.) */
    def replayNeedsVerification(request: HttpServletRequest): Boolean = {
        val env = DatrisEnvironment.values
        val keysOn = env != null && env.useApiKeys
        val presenting = verifiedReplay(request).map(_.carrier.label)
            .orElse(Option(request.getAttribute(AuditActor.CarrierKeyLabelAttr)).collect { case l: String => l })
            .orElse(ai.datris.auth.ResolvedKeyAccess.fromRequest(request).map(_.label))
        if (keysOn) presenting.contains(AuditActor.UiKeyLabel)
        else Option(request.getHeader(AuditActor.HeaderOnBehalfOf)).exists(_.trim.nonEmpty)
    }

    /** What applyOnBehalfOf decided: the identity to attach, or a refusal
      * (status, body, audit reason) answered before any handler runs. */
    private[config] sealed trait OnBehalf
    private[config] final case class Act(identity: ResolvedKey) extends OnBehalf

    /** Writes a Decision 7 refusal (no identity is attached and no handler
      * runs) and records it, then answers false. The tenant preHandle may
      * have set is cleared in a `finally`: afterCompletion is not called for
      * an interceptor whose preHandle answered false or threw, and a write
      * to a dropped connection (or the audit call) can throw. Without it the
      * tenant would stay on the servlet thread for its next request, and
      * `/minio-events` (outside this interceptor) would run under it. */
    private[config] def answerRefusal(request: HttpServletRequest, response: HttpServletResponse, r: RefuseOnBehalf): Boolean =
        try {
            response.setStatus(r.status)
            response.setContentType("application/json")
            response.getWriter.write(r.body)
            response.getWriter.flush()
            AuditLog.denied(request, r.reason, r.status, names = r.auditNames)
            false
        } finally TenantContext.clear()

    private[config] final case class RefuseOnBehalf(status: Int, body: String, reason: String, auditNames: Seq[(String, String)]) extends OnBehalf
}

@Component
class TenantInterceptor extends AsyncHandlerInterceptor {

    private val logger = LoggerFactory.getLogger(getClass)

    override def preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean = {
        // Never inherit a tenant from whatever this thread served last (see
        // SessionAuthenticator for why async SSE requests leave it behind).
        TenantContext.clear()
        val apiKey = request.getHeader("x-api-key")

        // Attach the ResolvedKey (capabilities + label) to the request so the
        // CapabilityInterceptor and controllers can read it for owner tagging
        // and scope checks. resolveKey handles the no-key case for anonymous
        // mode (`useApiKeys=false`) — we always get a ResolvedKey there even
        // without a header. Failures only happen in modes where a key IS
        // required. With NO key presented the failure is left to the
        // per-controller `validate()` calls (missing-key errors, session
        // flows). With a key presented, the failure is recorded on the
        // request so CapabilityInterceptor fails closed — a revoked or
        // unknown key must never be treated like an anonymous request.
        val refusal: Option[TenantInterceptor.RefuseOnBehalf] =
            try {
                val resolved = APIKeyValidator.resolveKey(apiKey)
                applyOnBehalfOf(request, resolved) match {
                    case TenantInterceptor.Act(identity) =>
                        request.setAttribute(TenantInterceptor.ResolvedKeyAttr, identity)
                        noteIgnoredIncident(request)
                        None
                    case r: TenantInterceptor.RefuseOnBehalf => Some(r)
                }
            } catch {
                case e: Throwable =>
                    if (TenantInterceptor.presented(apiKey)) {
                        val reason = TenantInterceptor.logRejection(logger, e, request)
                        request.setAttribute(TenantInterceptor.ApiKeyRejectedAttr, reason)
                        e match {
                            case r: RevokedKeyException => request.setAttribute(TenantInterceptor.ApiKeyRejectedLabelAttr, r.label)
                            case _ =>
                        }
                    } else
                        logger.debug("Could not resolve x-api-key into ResolvedKey: {}", e.getMessage)
                    None
            }

        refusal match {
            case Some(r) => TenantInterceptor.answerRefusal(request, response, r)
            case None => true
        }
    }

    /** An incident header from a key the platform does not trust with it
      * (AuditActor.trustsIncident) is ignored by every reader
      * (AuditActor.incidentOf); the attempt is recorded once, as a
      * `security` / `spoofed-incident` event naming the presenting key. The
      * claimed id is kept as `claimedIncident`, never as `incidentId`, so the
      * event is not part of that incident's ledger. The request itself goes
      * on and gets its normal audit row. */
    private def noteIgnoredIncident(request: HttpServletRequest): Unit =
        AuditActor.ignoredIncident(request).foreach { claimed =>
            val label = ai.datris.auth.ResolvedKeyAccess.keyLabel(request).getOrElse(AuditActor.Anonymous)
            logger.warn("Ignoring " + AuditActor.HeaderIncident + " from key '" + LogSafe.text(label) + "': only the platform's own callers may send it")
            val md = new com.google.gson.JsonObject()
            md.addProperty("claimedIncident", claimed)
            val alreadyRecorded = request.getAttribute(AuditLog.RecordedAttr) != null
            AuditLog.record(request, "security", "spoofed-incident", "key", label, outcome = "denied", httpStatus = 200, metadata = md)
            if (!alreadyRecorded) request.removeAttribute(AuditLog.RecordedAttr)
        }

    /** The in-platform chats reach REST through the MCP server with the
      * reserved `ui` key, on behalf of the human whose chat it is; the
      * approval replay (PolicyReplay) and the Configuration chat's loopback
      * calls do the same. They send that user as `X-Datris-On-Behalf-Of`.
      * When the header is present AND the carrying key is one we trust to
      * vouch for a user (see AuditActor.trustsOnBehalfOf: the `ui` key, or
      * any request with API keys off) AND user sign-in is on:
      *   - a request that carries its own sign-in session (one the server
      *     validates, as SessionAuthenticator does) ignores the header and
      *     acts as that session's user (Decision 8). The platform's internal
      *     callers never send a session cookie;
      *   - a user who cannot be resolved (unknown, deleted, or the user store
      *     read fails) refuses the request: 401 [[TenantInterceptor.UnverifiedUserBody]]
      *     or 503 [[TenantInterceptor.UserStoreUnavailableBody]], never the
      *     carrier's own identity (Decision 7);
      *   - the replay of an approved action (PolicyReplay: the header names
      *     the approver) that [[ReplayAuthority]] verifies runs with the
      *     requester's current access ([[TenantInterceptor.replayIdentity]]);
      *     approved by a restricted user, once the requester is checked, an
      *     agent key's request is refused 403 and another user's chat runs
      *     with the approver's identity held to that user's; a requester that no longer
      *     exists is refused 401 and an unreadable key, user or approval
      *     store 503 before anything runs or the token is used. The same
      *     holds for a replay that names no approver (user sign-in off, or
      *     no person behind the approve call), whether or not the header is
      *     sent. An approval header that does not verify grants nothing: the
      *     request is handled as if it carried none;
      *   - otherwise the identity is [[TenantInterceptor.onBehalfOfIdentity]]:
      *     an admin keeps the carrier's bundle relabelled `session:<user>`;
      *     every other user is narrowed to their own session bundle (role
      *     bundle, or catalog grants for a restricted user), so a chat acting
      *     for them can do what their role allows and no more.
      * The audit log attributes the action to the person (for a replay, the
      * approver, with the requester as `originalActor`); owner tagging uses
      * the identity's label (for a replay, the requester's; the restricted
      * approver's when that approver approved another user's chat).
      *
      * Any other key sending the header is ignored — and the attempt is
      * itself recorded as a security event. */
    private def applyOnBehalfOf(request: HttpServletRequest, resolved: ResolvedKey): TenantInterceptor.OnBehalf = {
        val header = Option(request.getHeader(AuditActor.HeaderOnBehalfOf)).map(_.trim).filter(_.nonEmpty)
        val env = DatrisEnvironment.values
        val trusted = AuditActor.trustsOnBehalfOf(resolved.label, env.useApiKeys)
        if (header.isEmpty || (trusted && !env.useUserAuth)) {
            // No person is named (none sent, or user sign-in is off and the
            // name is not used). The platform's own carrier may still be
            // presenting the replay of an approved action: it then runs with
            // the requester's access, as when a person is named.
            if (trusted) replayOf(request, resolved, None, env).foreach(return _)
            return TenantInterceptor.Act(resolved)
        }
        if (!trusted) {
            logger.warn(
                "Ignoring " + AuditActor.HeaderOnBehalfOf + " from key '" + LogSafe.text(resolved.label) + "' — only the ui key may act on behalf of a user"
            )
            val md = new com.google.gson.JsonObject()
            md.addProperty("claimedUser", header.get.take(64))
            // Attach the key first so the security entry names the offending
            // key rather than resolving to "anonymous".
            request.setAttribute(TenantInterceptor.ResolvedKeyAttr, resolved)
            AuditLog.record(request, "security", "spoofed-on-behalf-of", "key", resolved.label, outcome = "denied", httpStatus = 200, metadata = md)
            // Let the request proceed under the key's own identity; the
            // capability check still applies. Clear the mark so the audit
            // interceptor also records the underlying action normally.
            request.removeAttribute(AuditLog.RecordedAttr)
            return TenantInterceptor.Act(resolved)
        }
        if (carriesOwnSession(request)) {
            logger.warn("Ignoring " + AuditActor.HeaderOnBehalfOf + " on a request that carries its own sign-in session")
            return TenantInterceptor.Act(resolved)
        }
        // The audit row for a refusal carries the carrier's label and the
        // claimed name (truncated); the response body names neither.
        val names = Seq("carrierKey" -> resolved.label, "claimedUser" -> header.get.take(64))
        try {
            UserStore.find(header.get) match {
                case Some(user) =>
                    replayOf(request, resolved, Some(user), env).getOrElse {
                        request.setAttribute(AuditActor.OnBehalfOfAttr, user)
                        request.setAttribute(AuditActor.CarrierKeyLabelAttr, resolved.label)
                        request.setAttribute(TenantInterceptor.OnBehalfOfCarrierAttr, resolved)
                        TenantInterceptor.Act(TenantInterceptor.onBehalfOfIdentity(resolved, user))
                    }
                case None =>
                    logger.info(AuditActor.HeaderOnBehalfOf + " names a user that does not exist; request refused")
                    TenantInterceptor.RefuseOnBehalf(
                        HttpServletResponse.SC_UNAUTHORIZED,
                        TenantInterceptor.UnverifiedUserBody,
                        "on-behalf-of user could not be verified",
                        names
                    )
            }
        } catch {
            case e: Exception =>
                logger.warn("On-behalf-of user lookup failed; request refused: " + LogSafe.text(String.valueOf(e.getMessage)))
                TenantInterceptor.RefuseOnBehalf(
                    HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    TenantInterceptor.UserStoreUnavailableBody,
                    "user store unavailable; on-behalf-of user could not be checked",
                    names
                )
        }
    }

    /** The platform's own carrier `resolved` presenting a request for
      * `approver` (None: no person named): Some(identity or refusal) when it
      * is the verified replay of an approved action, or when the approval
      * store could not be read to tell (503, nothing runs); None when it is
      * not a replay (the request is handled as if it carried no approval).
      * A verified replay is recorded on the request
      * ([[TenantInterceptor.ReplayVerifiedAttr]]). */
    private def replayOf(
        request: HttpServletRequest,
        resolved: ResolvedKey,
        approver: Option[User],
        env: DatrisEnvironment
    ): Option[TenantInterceptor.OnBehalf] = {
        val names = Seq("carrierKey" -> resolved.label) ++ approver.map(u => "claimedUser" -> u.username.take(64))
        ReplayAuthority.verify(request, PolicyInterceptor.store) match {
            case ReplayAuthority.NotReplay => None
            case ReplayAuthority.Unchecked =>
                Some(TenantInterceptor.RefuseOnBehalf(
                    HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    TenantInterceptor.RequesterUncheckedBody,
                    "approval could not be checked: the approval store is unavailable",
                    names
                ))
            case ReplayAuthority.Replay(pa) =>
                val decided = TenantInterceptor.replayIdentity(pa, resolved, approver, env.useApiKeys, APIKeyValidator.resolveByLabel, UserStore.find)
                Some(decided match {
                    case Right(rk) =>
                        approver.foreach { u =>
                            request.setAttribute(AuditActor.OnBehalfOfAttr, u)
                            request.setAttribute(AuditActor.CarrierKeyLabelAttr, resolved.label)
                            request.setAttribute(TenantInterceptor.OnBehalfOfCarrierAttr, resolved)
                        }
                        request.setAttribute(
                            TenantInterceptor.ReplayVerifiedAttr,
                            TenantInterceptor.verifiedOf(pa, resolved, approver, rk, env.useApiKeys)
                        )
                        TenantInterceptor.Act(rk)
                    case Left((status, body, reason)) =>
                        logger.info("Approval " + pa.id + " replay refused: " + reason)
                        // The refusal row names the approval, its requester
                        // and its approver (the actor), from the record read.
                        request.setAttribute(
                            TenantInterceptor.ReplayRefusedAttr,
                            TenantInterceptor.RefusedReplay(pa.id, resolved, approver, pa.actor, TenantInterceptor.approvedByOf(pa, approver))
                        )
                        TenantInterceptor.RefuseOnBehalf(status, body, reason, names ++ Seq("approvalId" -> pa.id, "originalActor" -> pa.actor.label))
                })
        }
    }

    /** True when the request carries a sign-in session the server validates
      * (SessionAuthenticator.validatedSessionUser: a live session for an
      * existing user). A stale or invalid cookie is not a session; a lookup
      * that fails counts as none (the header then applies, and
      * CapabilityInterceptor still drops it if SessionAuthenticator later
      * finds the session). */
    private def carriesOwnSession(request: HttpServletRequest): Boolean =
        try SessionAuthenticator.validatedSessionUser(request).isDefined
        catch { case _: Exception => false }

    override def afterCompletion(request: HttpServletRequest, response: HttpServletResponse, handler: Any, ex: Exception): Unit = {
        // A tap run's held token refused this callback request: keep it for
        // the run log (plans/stories/tap-runs-hold-owner-scope-enforced.md).
        // Runs for every request, including those a later interceptor refused.
        TenantInterceptor.noteTapCallbackAnswer(request, response)
        TenantContext.clear()
    }

    /** Called instead of `afterCompletion` on the servlet thread when the
      * handler started async processing (SseEmitter). Clear here so the
      * servlet thread does not carry a tenant into its next request. */
    override def afterConcurrentHandlingStarted(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Unit = {
        TenantContext.clear()
    }
}
