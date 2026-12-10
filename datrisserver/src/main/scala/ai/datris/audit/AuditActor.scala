package ai.datris.audit

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.{ResolvedKeyAccess, TapRunTokens}
import ai.datris.config.TenantInterceptor
import ai.datris.incident.RecoveryKey
import ai.datris.model.{DatrisEnvironment, ResolvedKey, User, UserContext}
import jakarta.servlet.http.HttpServletRequest

/** Resolves the actor behind a request for the audit log.
  *
  * Agents are identified by their API key, humans by their session. The
  * in-platform Assistant is the hybrid: the reserved `ui` key carries its
  * REST calls, on behalf of the human whose chat it is — propagated as the
  * `X-Datris-On-Behalf-Of` header and honored by TenantInterceptor only when
  * the presented key really is `ui` (see [[trustsOnBehalfOf]]). */
object AuditActor {

    /** Header the MCP server forwards from the Assistant's chat session. */
    val HeaderOnBehalfOf = "X-Datris-On-Behalf-Of"

    /** MCP session id forwarded on the REST hop — joins an audit entry to the
      * Agent Monitor's activity buffer while that buffer still holds it. */
    val HeaderAgentSession = "X-Datris-Agent-Session"

    /** Incident id the recovery agent attaches to every call it makes while
      * working an incident — joins audit entries to the incident record.
      * Read only through [[incidentOf]]: it counts only from the platform's
      * own callers ([[trustsIncident]]). */
    val HeaderIncident = "X-Datris-Incident"

    /** Free-text intent an agent may attach to a mutating call (the MCP
      * tools' optional `reason` argument). Stored in audit metadata and on
      * pending approvals; never interpreted. */
    val HeaderReason = "X-Datris-Reason"

    /** Which in-platform surface made a call on behalf of a user (the
      * Configuration chat sends `config-chat` on its loopback REST hop).
      * Recorded as `via` in audit metadata only when the on-behalf-of header
      * was trusted; otherwise ignored. */
    val HeaderVia = "X-Datris-Via"

    /** Request attribute (the approval id) PolicyInterceptor sets on the
      * replay of an approved agent action once it has used the replay's
      * one-time token. The replay carries the ui key on behalf of the
      * approver and runs with the requester's current access (see
      * TenantInterceptor); with this attribute present the approver is
      * recorded as a plain user — it is their decision being executed — and
      * the request is not an agent call ([[ai.datris.policy.PolicyActor]]). */
    val ApprovalReplayAttr = "ai.datris.policy.approvalReplay"

    /** Sent by TapScriptRunner on outbound HTTP-tap endpoint calls. NOT used
      * for inbound actor resolution — a tap's identity on the platform
      * callback comes from its per-run token (label `tap:<name>`), which
      * cannot be forged by setting a header. */
    val HeaderTap = "X-Datris-Tap"

    /** Request attribute (a [[User]]) TenantInterceptor sets when an
      * on-behalf-of header was trusted and resolved to a real user. */
    val OnBehalfOfAttr = "ai.datris.audit.onBehalfOf"

    /** Request attribute holding the label the request's key had BEFORE it
      * was relabeled to `session:<user>` for on-behalf-of attribution. */
    val CarrierKeyLabelAttr = "ai.datris.audit.carrierKeyLabel"

    /** The reserved label of the key the UI / Assistant use on the MCP → REST hop. */
    val UiKeyLabel = "ui"

    val Anonymous = "anonymous"

    /** Actor label when a presented key was rejected and its label is not
      * known (unknown value). The value itself is never recorded. */
    val UnknownKey = "unknown-key"

    /** May this key vouch for a user via `X-Datris-On-Behalf-Of`?
      *
      * Only the platform's own `ui` key — its value lives in Vault and is
      * never shown in the UI, so possession already implies platform-internal
      * access. With API keys disabled there is no key to check and no
      * programmatic auth at all, so the header is accepted as-is (spoofing
      * is moot in a mode where anyone can do anything). */
    def trustsOnBehalfOf(keyLabel: String, useApiKeys: Boolean): Boolean =
        keyLabel == UiKeyLabel || !useApiKeys

    /** May this key label a request as incident work via `X-Datris-Incident`?
      *
      * Only the platform's own callers: the `ui` key (the in-platform chats),
      * the recovery agent's key, or any request with API keys off. Labels are
      * matched exactly. From any other key the header is ignored. */
    def trustsIncident(keyLabel: String, useApiKeys: Boolean): Boolean =
        !useApiKeys || keyLabel == UiKeyLabel || keyLabel == RecoveryKey.Label

    /** The trimmed incident header (at most 64 characters), whoever sent it. */
    private def incidentHeader(request: HttpServletRequest): Option[String] =
        Option(request.getHeader(HeaderIncident)).map(_.trim).filter(_.nonEmpty).map(_.take(64))

    /** The key the request presented: the carrier's label when
      * TenantInterceptor relabelled it for on-behalf-of or gave a verified
      * approval replay the requester's identity, else the attached
      * identity's label. */
    private def presentingKeyLabel(request: HttpServletRequest): Option[String] =
        TenantInterceptor.verifiedReplay(request).map(_.carrier.label)
            .orElse(Option(request.getAttribute(CarrierKeyLabelAttr)).collect { case s: String => s })
            .orElse(ResolvedKeyAccess.fromRequest(request).map(_.label))

    private def incidentTrusted(request: HttpServletRequest): Boolean = {
        val env = DatrisEnvironment.values
        trustsIncident(presentingKeyLabel(request).orNull, env != null && env.useApiKeys)
    }

    /** The incident this request works on: the incident header when the key
      * that presented it is trusted ([[trustsIncident]], judged on the
      * carrier key, not the identity a chat acts with), else None. Every
      * reader of the header uses this. */
    def incidentOf(request: HttpServletRequest): Option[String] =
        if (request == null) None else incidentHeader(request).filter(_ => incidentTrusted(request))

    /** The incident header a request carried that [[incidentOf]] ignores
      * (its key is not trusted with it), for the `spoofed-incident` record. */
    def ignoredIncident(request: HttpServletRequest): Option[String] =
        if (request == null) None else incidentHeader(request).filterNot(_ => incidentTrusted(request))

    /** Pure resolution — the matrix the audit log documents. Testable without
      * a servlet request. */
    def from(
        resolved: Option[ResolvedKey],
        sessionUser: Option[User],
        onBehalfOf: Option[User],
        carrierKeyLabel: Option[String],
        rejectedKey: Option[String] = None
    ): AuditActorInfo = {
        // A tap-run token resolves to label `tap:<name>` (see TapRunTokens).
        val tapName = resolved.map(_.label).filter(TapRunTokens.isTapLabel).map(TapRunTokens.tapName)
        (sessionUser, onBehalfOf, tapName, resolved) match {
            case (Some(u), _, _, _) =>
                AuditActorInfo(
                    actorType = "user",
                    label = "session:" + u.username,
                    username = Some(u.username),
                    role = Some(u.role),
                    legacyFullAccess = u.role == User.RoleAdmin
                )
            case (None, Some(u), _, rk) =>
                AuditActorInfo(
                    actorType = "assistant",
                    label = "session:" + u.username,
                    keyLabel = carrierKeyLabel.orElse(rk.map(_.label)),
                    keyId = rk.flatMap(_.keyId),
                    username = Some(u.username),
                    role = Some(u.role),
                    legacyFullAccess = rk.exists(_.isLegacyFullAccess)
                )
            case (None, None, Some(tap), _) =>
                AuditActorInfo(actorType = "tap", label = tap)
            case (None, None, None, Some(rk)) =>
                AuditActorInfo(
                    actorType = "api-key",
                    label = rk.label,
                    keyLabel = Some(rk.label),
                    keyId = rk.keyId,
                    legacyFullAccess = rk.isLegacyFullAccess
                )
            case (None, None, None, None) if rejectedKey.isDefined =>
                // A key WAS presented but was revoked or unknown. Record its
                // label (revoked) or a placeholder (unknown) — never the
                // value — and never claim legacy full access for a request
                // that was denied.
                val label = rejectedKey.get
                AuditActorInfo(actorType = "api-key", label = label, keyLabel = Some(label), legacyFullAccess = false)
            case (None, None, None, None) =>
                // No identity at all: a request that carried no key where one
                // is required (the no-auth mode resolves to a named anonymous
                // ResolvedKey and lands in the arm above). Nothing was
                // granted, so never claim legacy full access here.
                AuditActorInfo(actorType = "api-key", label = Anonymous, keyLabel = Some(Anonymous), legacyFullAccess = false)
        }
    }

    /** Some(label-or-placeholder) when TenantInterceptor rejected a presented key. */
    def rejectedKeyOf(request: HttpServletRequest): Option[String] =
        Option(request.getAttribute(TenantInterceptor.ApiKeyRejectedAttr)).map { _ =>
            Option(request.getAttribute(TenantInterceptor.ApiKeyRejectedLabelAttr)).map(_.toString).getOrElse(UnknownKey)
        }

    /** Every row of one approved replay has one actor shape (owner ruling
      * 2026-12-08, Decision 2): the approver as a plain `user`, or with no
      * approver named the platform key that presented it. A request is such
      * a replay once its one-time token is used ([[ApprovalReplayAttr]]),
      * once TenantInterceptor verified it (so a refusal by the capability
      * or role step names the approver too), or once a replay the platform's
      * own carrier presented was refused before it ran
      * ([[TenantInterceptor.RefusedReplay]]: requester gone, a store
      * unreadable, approver restricted, token already used). Anything else
      * resolves exactly as before. */
    def resolve(request: HttpServletRequest): AuditActorInfo = {
        val onBehalfOf = Option(request.getAttribute(OnBehalfOfAttr)).collect { case u: User => u }
        val carrier = Option(request.getAttribute(CarrierKeyLabelAttr)).collect { case s: String => s }
        val verified = TenantInterceptor.verifiedReplay(request)
        val refused = TenantInterceptor.refusedReplay(request)
        val replay = request.getAttribute(ApprovalReplayAttr) != null || verified.isDefined || refused.isDefined
        val sessionUser = UserContext.get().orElse(if (replay) onBehalfOf.orElse(refused.flatMap(_.approver)) else None)
        // A replay that names no approver (user sign-in off) is recorded as
        // the platform's key that presented it, as before; the requester is
        // its `originalActor`.
        val identity =
            (if (replay && sessionUser.isEmpty) verified.map(_.carrier).orElse(refused.map(_.carrier)) else None)
                .orElse(ResolvedKeyAccess.fromRequest(request))
        from(identity, sessionUser, if (replay) None else onBehalfOf, carrier, rejectedKeyOf(request))
    }

    /** The `approval` block of an audit row written on `request`: the
      * replay TenantInterceptor verified (who asked, who approved, whose
      * access ran), or a replay it refused before anything ran (who asked,
      * who approved). None on every other request, including one presenting
      * an approval header the server did not verify. Null-safe. */
    def approvalOf(request: HttpServletRequest): Option[AuditApprovalInfo] =
        if (request == null) None
        else TenantInterceptor.verifiedReplay(request).flatMap(_.approval).orElse(TenantInterceptor.refusedReplay(request).map(_.approval))
}
