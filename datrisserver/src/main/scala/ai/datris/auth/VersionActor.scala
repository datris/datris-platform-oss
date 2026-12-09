package ai.datris.auth

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisEnvironment, UserContext}
import jakarta.servlet.http.HttpServletRequest

/** Resolves the actor to stamp on a definition version (`createdBy`), per the
  * deployment's auth mode (tap-pipeline-versioning decision #2):
  *
  *   - `useUserAuth`  → the logged-in username (UI edits), falling back to the
  *                      request's API key label, then "system".
  *   - `useApiKeys`   → the request's API key label (MCP / API edits), else "agent".
  *   - neither (OSS)  → the API key label if somehow present, else "system".
  *
  * The replay of an approved request
  * (plans/stories/approved-request-version-author.md, Decision 1): where it
  * runs with the requester's access or is held to it
  * (`TenantInterceptor.VerifiedReplay.requester`: an agent key, or a chat,
  * approved by an unrestricted user, by a catalog-limited user, or with
  * user sign-in off), the version names the REQUESTER (the key's label, or
  * `session:<user>`), exactly as the requester's own call would, and
  * [[approvedBy]] names the approver. Where the replay runs with the
  * approver's access (API keys off, or the platform's own `ui` key as the
  * requester) it names the approver, `session:<approver>`, as before; with
  * no approver named (user sign-in off), the platform key that presented
  * it. The requester comes only from the approval record the server
  * verified, never from a header or the body; outside a verified replay
  * nothing here changed.
  */
object VersionActor {

    /** The requester of the verified replay `request` is, as (label, kind),
      * where the version names it; None otherwise. The verification must be
      * for the approval whose token this request used. */
    private def replayRequester(request: HttpServletRequest): Option[(String, String)] =
        verifiedForThisReplay(request).flatMap(_.requester).filter { case (l, k) => l != null && l.nonEmpty && k != null }

    private def verifiedForThisReplay(request: HttpServletRequest): Option[ai.datris.config.TenantInterceptor.VerifiedReplay] =
        if (request == null) None
        else
            Option(request.getAttribute(ai.datris.audit.AuditActor.ApprovalReplayAttr)).map(String.valueOf).flatMap { id =>
                ai.datris.config.TenantInterceptor.verifiedReplay(request).filter(_.approvalId == id)
            }

    def resolve(request: HttpServletRequest): String = {
        val env = DatrisEnvironment.current
        val replay = request != null && request.getAttribute(ai.datris.audit.AuditActor.ApprovalReplayAttr) != null
        val requester = if (replay) replayRequester(request) else None
        val approver =
            if (!replay) None
            else Option(request.getAttribute(ai.datris.audit.AuditActor.OnBehalfOfAttr)).collect { case u: ai.datris.model.User => u }
        val presentedBy = if (replay) ai.datris.config.TenantInterceptor.verifiedReplay(request).map(_.carrier.label) else None
        if (requester.isDefined) requester.get._1
        else if (approver.isDefined) "session:" + approver.get.username
        else if (presentedBy.isDefined) presentedBy.get
        else if (env.useUserAuth) {
            UserContext.get().map(_.username)
                .orElse(ResolvedKeyAccess.keyLabel(request))
                .getOrElse("system")
        } else if (env.useApiKeys) {
            ResolvedKeyAccess.keyLabel(request).getOrElse("agent")
        } else {
            ResolvedKeyAccess.keyLabel(request).getOrElse("system")
        }
    }

    /** The script author a request's code change records
      * (plans/stories/tap-script-author-field.md, Decision 1): (label, kind).
      * The same identity as [[resolve]], with no ambiguity left:
      * `("session:<username>", "user")` for a signed-in user or a chat;
      * `(<key label>, "key")` for an API key; on the verified replay of an
      * approved request, the requester's pair where [[resolve]] names the
      * requester (its kind from the requester's branch, key or chat, never
      * from the label), else the approver as a user, else the platform key
      * that presented it; `(null, null)` when the request names neither
      * ([[resolve]]'s fallbacks `system` / `agent`).
      * `TapScriptAuthor.settle` takes it only when it names the version's
      * actor, and never for a platform identity. */
    def author(request: HttpServletRequest): (String, String) = {
        val env = DatrisEnvironment.current
        val replay = request != null && request.getAttribute(ai.datris.audit.AuditActor.ApprovalReplayAttr) != null
        val requester = if (replay) replayRequester(request) else None
        val approver =
            if (!replay) None
            else Option(request.getAttribute(ai.datris.audit.AuditActor.OnBehalfOfAttr)).collect { case u: ai.datris.model.User => u }
        val presentedBy = if (replay) ai.datris.config.TenantInterceptor.verifiedReplay(request).map(_.carrier.label) else None
        def user(name: String): (String, String) = ("session:" + name, "user")
        // A signed-in session presents a resolved key labelled session:<username>.
        def key(label: String): (String, String) = if (label.startsWith("session:")) (label, "user") else (label, "key")
        val none: (String, String) = (null, null)
        if (requester.isDefined) requester.get
        else if (approver.isDefined) user(approver.get.username)
        else if (presentedBy.isDefined) key(presentedBy.get)
        else if (env.useUserAuth) {
            UserContext.get().map(u => user(u.username))
                .orElse(ResolvedKeyAccess.keyLabel(request).map(key))
                .getOrElse(none)
        } else ResolvedKeyAccess.keyLabel(request).map(key).getOrElse(none)
    }

    /** Who approved the request, where the version names its requester
      * (Decision 2): the deciding username from the verified approval
      * record; None when no person is named (user sign-in off), where the
      * approver is itself the version's author (API keys off, the `ui` key
      * as requester), and outside a verified replay. */
    def approvedBy(request: HttpServletRequest): Option[String] =
        if (request == null || request.getAttribute(ai.datris.audit.AuditActor.ApprovalReplayAttr) == null) None
        else verifiedForThisReplay(request).filter(v => replayRequester(request).isDefined).flatMap(_.approvedBy).filter(_.nonEmpty)

    /** The [[VersionApproval.Stamp]] of `request`: its version actor
      * ([[resolve]]) and [[approvedBy]]; None when no approver is recorded. */
    def approvalStamp(request: HttpServletRequest): Option[VersionApproval.Stamp] =
        approvedBy(request).map(a => VersionApproval.Stamp(resolve(request), a))
}
