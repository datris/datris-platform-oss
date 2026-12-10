package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditApprovalInfo, AuditLog}
import ai.datris.policy._
import ai.datris.util.TokenHash
import com.google.gson.JsonObject
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.AsyncHandlerInterceptor

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import scala.collection.JavaConverters._

/** The agent policy gate. Runs after CapabilityInterceptor (a key that may
  * not do something at all is refused there, as today) and before the role
  * and audit interceptors.
  *
  * For an agent-initiated request whose action the policy marks:
  *   - `auto`    → continue, nothing changes.
  *   - `deny`    → 403 with a parseable body; recorded as a security denial.
  *   - `approve` → the request is NOT executed. It is stored as a
  *                 [[PendingAction]] and the caller gets 202 with an
  *                 `approvalId`. A human approves or rejects it later; on
  *                 approval the stored request is replayed through this same
  *                 chain carrying `X-Datris-Approval`, which this interceptor
  *                 recognizes and consumes (single use) instead of gating.
  *                 TenantInterceptor has already given that replay the
  *                 requester's current access ([[ReplayAuthority]]).
  *
  * Humans are never gated (see [[PolicyActor]]). Two rules are not policy
  * but hard-wired: an agent can never change the policy, and can never
  * decide an approval. Inert while `useAgentPolicy` is off. */
@Component
class PolicyInterceptor extends AsyncHandlerInterceptor {

    private val logger = LoggerFactory.getLogger(getClass)

    override def preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean = {
        // Never inherit the approver of whatever this thread served last
        // (the versioned writers read it: ai.datris.auth.VersionApproval).
        ai.datris.auth.VersionApproval.end()
        if (!PolicyIO.enabled) return true
        // Only a request the dispatcher routes to a controller method is an
        // action: anything else (the not-found answer, static resources) is
        // never gated, queued or replayed, and gets the dispatcher's answer.
        if (!handler.isInstanceOf[HandlerMethod]) return true

        val approvalHeader = Option(request.getHeader(PolicyReplay.HeaderApproval)).map(_.trim).filter(_.nonEmpty)
        // A request presenting an approval is either the approved request
        // itself, presented by the platform's replay, or refused: it is never
        // gated as if it carried none.
        if (approvalHeader.isDefined) return handleReplay(request, response, approvalHeader.get)

        if (!PolicyActor.isAgent(request)) return true

        // The route as the dispatcher matched it (RequestPaths), so the
        // policy decides on the same route the capability gate did. The
        // stored approval keeps the raw request URI: that is what a replay
        // sends again.
        val method = ai.datris.auth.RequestPaths.method(request)
        val path = ai.datris.auth.RequestPaths.path(request)
        // A route any of several capabilities admits is judged by the one
        // that admits this caller (PolicyRoutes.actionKey with the caller).
        val actionKey = PolicyRoutes.actionKey(method, path, ai.datris.auth.ResolvedKeyAccess.fromRequest(request)).getOrElse(return true)

        // Hard rules, independent of the policy document.
        if (actionKey == "policy:update" || actionKey == "approval:decide")
            return deny(request, response, actionKey, "agents may not change the agent policy or decide approvals", hardRule = true)

        if (!PolicyRoutes.isGateable(actionKey)) return true

        // The target, read from the one place this route's handler reads it
        // (PolicyTargets), once: the decision, the refusal, the approval and
        // the audit row all name it.
        val target = PolicyTargets.resolve(request)
        request.setAttribute(PolicyTargets.ResolvedAttr, target)
        val policy = PolicyIO.current
        val j = PolicyInterceptor.judge(policy, actionKey, method, path, target, request)
        // Recovery-agent calls (tagged with an incident id) additionally obey
        // the recovery mode: `propose` parks EVERY mutation for approval
        // regardless of the action matrix; `off` refuses them outright — the
        // runner should not be acting at all. `autopilot` follows the matrix.
        // Only the platform's own callers can tag a call (AuditActor.incidentOf).
        val incidentTagged = AuditActor.incidentOf(request).isDefined
        val effectiveMode =
            if (!incidentTagged) j.mode
            else j.recoveryMode match {
                case ai.datris.policy.RecoverySettings.Off => PolicyMode.Deny
                case ai.datris.policy.RecoverySettings.Propose => PolicyMode.stricter(j.mode, PolicyMode.Approve)
                case _ => j.mode
            }
        effectiveMode match {
            case PolicyMode.Auto => true
            case PolicyMode.Deny => deny(request, response, j.action, "denied by agent policy", hardRule = false, j.resourceName)
            case PolicyMode.Approve => queue(request, response, policy, j.action, j.resourceType, j.resourceName, j.versioned)
        }
    }

    // ------------------------------------------------------------------

    private def deny(
        request: HttpServletRequest,
        response: HttpServletResponse,
        actionKey: String,
        reason: String,
        hardRule: Boolean,
        resourceName: Option[String] = None
    ): Boolean = {
        val actor = AuditActor.resolve(request)
        logger.info(
            "agent policy: {} {} action={} actor={} outcome=deny",
            Array[AnyRef](
                ai.datris.util.LogSafe.text(request.getMethod),
                ai.datris.util.LogSafe.text(request.getRequestURI),
                actionKey,
                ai.datris.util.LogSafe.text(actor.label)
            ): _*
        )
        val body = new JsonObject()
        body.addProperty("error", reason)
        body.addProperty("errorKind", "policy_denied")
        body.addProperty("action", actionKey)
        resourceName.foreach(body.addProperty("resource", _))
        body.addProperty(
            "message",
            "The agent policy on this Datris instance does not allow agents to perform '" + actionKey + "'. " +
                (if (hardRule) "This rule cannot be changed by policy: only a person can do this. "
                 else "An administrator can change this under Configuration → Agent Policy. ") +
                "Tell the user; do not retry."
        )
        PolicyGate.writeJson(response, HttpServletResponse.SC_FORBIDDEN, body)
        AuditLog.denied(request, reason + " (" + actionKey + ")", HttpServletResponse.SC_FORBIDDEN, required = Some(actionKey), resourceName = resourceName)
        false
    }

    private def queue(
        request: HttpServletRequest,
        response: HttpServletResponse,
        policy: AgentPolicy,
        actionKey: String,
        resourceType: String,
        resourceName: Option[String],
        versioned: Boolean
    ): Boolean = {
        val actor = AuditActor.resolve(request)
        if (!PolicyGate.isQueueable(request)) {
            val body = new JsonObject()
            body.addProperty("status", "not_queueable")
            body.addProperty("action", actionKey)
            resourceName.foreach(body.addProperty("resource", _))
            body.addProperty(
                "message",
                "This action requires human approval under the agent policy, but its request body cannot be stored for later replay " +
                    "(file uploads and very large bodies are not queueable). Ask the user to perform it in the Datris UI."
            )
            PolicyGate.writeJson(response, HttpServletResponse.SC_CONFLICT, body)
            AuditLog.record(
                request,
                "policy",
                "not-queueable",
                resourceType,
                resourceName.orNull,
                outcome = "denied",
                httpStatus = HttpServletResponse.SC_CONFLICT,
                metadata = md(actionKey, None, request)
            )
            return false
        }

        val bodyStr = PolicyGate.bodyString(request)
        val query = Option(request.getQueryString).filter(_.nonEmpty)
        val hash = PolicyInterceptor.dedupHash(actor.label, request, query, bodyStr)
        val store = PolicyInterceptor.store

        try {
            val existing =
                PolicyInterceptor.pendingDuplicate(store, hash, PolicyInterceptor.legacyDedupHash(actor.label, request, query, bodyStr), actor.label)
            val pa = existing.getOrElse {
                if (store.countPending(actor.label) >= policy.limits.maxPendingPerActor) {
                    val body = new JsonObject()
                    body.addProperty("error", "too many pending approvals for this agent")
                    body.addProperty("errorKind", "policy_queue_full")
                    body.addProperty("message", "Wait for a person to decide the existing pending approvals before requesting more.")
                    PolicyGate.writeJson(response, 429, body)
                    return false
                }
                val now = Instant.now()
                val created = PendingAction(
                    id = PendingAction.newId(),
                    action = actionKey,
                    resourceType = Some(resourceType),
                    resourceName = resourceName,
                    // Only a named pipeline or tap has a definition version
                    // (a catalog, an unreadable target or another kind none).
                    resourceVersion = if (versioned) resourceName.flatMap(n => store.currentVersion(resourceType, n)) else None,
                    actor = actor,
                    reason = reasonOf(request),
                    agentSession = Option(request.getHeader(AuditActor.HeaderAgentSession)).map(_.trim).filter(_.nonEmpty).map(_.take(64)),
                    incidentId = AuditActor.incidentOf(request),
                    method = request.getMethod,
                    path = request.getRequestURI,
                    query = query,
                    contentType = Option(request.getContentType).filter(_.nonEmpty),
                    body = bodyStr,
                    bodyHash = hash,
                    createdAt = now,
                    expiresAt = now.plus(policy.limits.pendingTtlHours.toLong, ChronoUnit.HOURS),
                    state = PendingAction.Pending,
                    hashVersion = Some(PendingAction.CurrentHashVersion)
                )
                store.insert(created)
                logger.info(
                    "agent policy: {} {} action={} actor={} outcome=queued id={}",
                    Array[AnyRef](
                        ai.datris.util.LogSafe.text(request.getMethod),
                        ai.datris.util.LogSafe.text(request.getRequestURI),
                        actionKey,
                        ai.datris.util.LogSafe.text(actor.label),
                        created.id
                    ): _*
                )
                AuditLog.record(
                    request,
                    "policy",
                    "queued",
                    resourceType,
                    resourceName.orNull,
                    httpStatus = HttpServletResponse.SC_ACCEPTED,
                    metadata = md(actionKey, Some(created.id), request),
                    // The approval's chain starts here: its id and the
                    // requester as stored (no approver, nothing ran yet).
                    approval = Some(AuditApprovalInfo(created.id, created.actor))
                )
                created
            }

            // A duplicate answers with the action stored on the approval it
            // returns (the policy may have changed since it was queued).
            val shownAction = if (existing.isDefined) pa.action else actionKey
            val body = new JsonObject()
            body.addProperty("status", "pending_approval")
            body.addProperty("approvalId", pa.id)
            body.addProperty("action", shownAction)
            body.addProperty("resourceType", resourceType)
            resourceName.foreach(body.addProperty("resource", _))
            body.addProperty("expiresAt", pa.expiresAt.toString)
            body.addProperty("duplicate", existing.isDefined)
            body.addProperty(
                "message",
                "This action was NOT performed. The agent policy requires a person to approve '" + shownAction + "' first; it is queued as approval " + pa.id + ". " +
                    "Tell the user it is waiting for approval in Datris (Activity → Approvals). " +
                    "To wait for the decision, poll get_approval with this id, pausing with wait_seconds between polls; " +
                    "do not re-issue the action — a retry returns this same id."
            )
            PolicyGate.writeJson(response, HttpServletResponse.SC_ACCEPTED, body)
            false
        } catch {
            case e: Exception =>
                logger.error("agent policy: could not queue " + actionKey + " for approval: " + e.getMessage, e)
                val body = new JsonObject()
                body.addProperty("error", "could not queue the action for approval: " + e.getMessage)
                body.addProperty("errorKind", "policy_queue_error")
                PolicyGate.writeJson(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, body)
                false
        }
    }

    /** `X-Datris-Approval: <id>.<token>` on a replay of an approved action.
      * true: the approved request itself ([[PolicyInterceptor.replayMatches]]:
      * method, path, query and body), presented on a request TenantInterceptor
      * verified as THIS approval ([[TenantInterceptor.VerifiedReplay]]), its
      * single-use token consumed; the policy gate is skipped and the audit
      * row carries the approval.
      * false: anything else (no such approval, pending, rejected, expired or
      * used, a wrong token, another request, another presenter, another
      * approver): 403 `policy_replay_rejected`, one body for every reason,
      * nothing consumed or stamped, so the approval stays usable for the
      * request it was given for. */
    private def handleReplay(request: HttpServletRequest, response: HttpServletResponse, header: String): Boolean = {
        val (id, token) = ReplayAuthority.split(header)
        val store = PolicyInterceptor.store
        val stored =
            try store.get(id)
            catch { case e: Exception => logger.warn("approval replay lookup failed: " + e.getMessage); None }
        // The presented token is always hashed and compared in constant time,
        // against the stored hash or a fixed stand-in when there is no record
        // (PolicyInterceptor.replayable). Only a caller holding the live token
        // of an approved, unused approval gets its request compared with the
        // stored one, so the stored body (secret material on PUT /secrets) is
        // never compared for anyone else. Every refusal has one status and body.
        val usable = PolicyInterceptor.replayable(stored.filter(_.id == id).orNull, token)
        val same = usable && PolicyInterceptor.replayMatches(request, stored.get)
        val verified = TenantInterceptor.verifiedReplay(request).exists(_.approvalId == id)
        if (!(usable & same & verified)) {
            logger.info(
                "agent policy: approval {} presented on a request it does not cover; refused, not used",
                ai.datris.util.LogSafe.text(id)
            )
            noteRefusedReplay(request, stored)
            return rejectReplay(request, response, id)
        }
        val ok =
            try store.consumeReplay(id, token)
            catch { case e: Exception => logger.warn("approval replay lookup failed: " + e.getMessage); None }
        ok match {
            case Some(pa) =>
                request.setAttribute(AuditActor.ApprovalReplayAttr, pa.id)
                val m = new JsonObject()
                m.addProperty("approvalId", pa.id)
                m.addProperty("originalActor", pa.actor.label)
                m.addProperty("originalActorType", pa.actor.actorType)
                pa.decidedBy.foreach(m.addProperty("approvedBy", _))
                pa.reason.foreach(m.addProperty("reason", _))
                request.setAttribute(AuditLog.MetadataAttr, m)
                // The approver the versions this replay writes record beside
                // their author, the requester (approved-request-version-author,
                // Decision 2): from the verified approval record only; cleared
                // in afterCompletion / afterConcurrentHandlingStarted.
                ai.datris.auth.VersionApproval.begin(ai.datris.auth.VersionActor.approvalStamp(request))
                true
            case None => rejectReplay(request, response, id)
        }
    }

    /** The platform's own `ui` key, with API keys on, re-presented the
      * token of an approval whose token was already used, on the very
      * request that approval stores: the refusal row names that approval,
      * from its record, and the approver as actor
      * ([[TenantInterceptor.RefusedReplay]]). Nothing is recorded otherwise
      * (API keys off, where any caller may send the headers; another key;
      * a pending, rejected, or approved-but-unused approval, whose presented
      * token the server cannot tie to its replay; another request): that
      * row stays exactly as on v1.66.0. The block comes from the server's
      * record, never the header. */
    private def noteRefusedReplay(request: HttpServletRequest, stored: Option[PendingAction]): Unit = {
        val env = ai.datris.model.DatrisEnvironment.values
        if (env == null || !env.useApiKeys) return
        val carrier = Option(request.getAttribute(TenantInterceptor.OnBehalfOfCarrierAttr)).collect { case k: ai.datris.model.ResolvedKey => k }
            .orElse(ai.datris.auth.ResolvedKeyAccess.fromRequest(request))
            .filter(_.label == AuditActor.UiKeyLabel)
        for {
            c <- carrier
            pa <- stored
            if pa.replayConsumedAt.isDefined && pa.decidedAt.isDefined && pa.state != PendingAction.Rejected && PolicyInterceptor.replayMatches(request, pa)
        } {
            val approver = Option(request.getAttribute(AuditActor.OnBehalfOfAttr)).collect { case u: ai.datris.model.User => u }
            request.setAttribute(
                TenantInterceptor.ReplayRefusedAttr,
                TenantInterceptor.RefusedReplay(pa.id, c, approver, pa.actor, TenantInterceptor.approvedByOf(pa, approver))
            )
        }
    }

    /** The approver named for this request's versioned writes is cleared
      * when the request completes, whatever its outcome. */
    override def afterCompletion(request: HttpServletRequest, response: HttpServletResponse, handler: Any, ex: Exception): Unit =
        ai.datris.auth.VersionApproval.end()

    /** Called instead of `afterCompletion` on the servlet thread when the
      * handler goes async: the thread must not carry the approver into its
      * next request. */
    override def afterConcurrentHandlingStarted(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Unit =
        ai.datris.auth.VersionApproval.end()

    private def rejectReplay(request: HttpServletRequest, response: HttpServletResponse, id: String): Boolean = {
        val body = new JsonObject()
        body.addProperty("error", "invalid, already used, or unapproved approval token")
        body.addProperty("errorKind", "policy_replay_rejected")
        PolicyGate.writeJson(response, HttpServletResponse.SC_FORBIDDEN, body)
        AuditLog.denied(request, "approval replay rejected for " + ai.datris.util.LogSafe.text(id), HttpServletResponse.SC_FORBIDDEN)
        false
    }

    private def reasonOf(request: HttpServletRequest): Option[String] =
        Option(request.getHeader(AuditActor.HeaderReason)).map(_.trim).filter(_.nonEmpty).map(_.take(500))

    private def md(actionKey: String, approvalId: Option[String], request: HttpServletRequest): JsonObject = {
        val m = new JsonObject()
        m.addProperty("policyAction", actionKey)
        approvalId.foreach(m.addProperty("approvalId", _))
        reasonOf(request).foreach(m.addProperty("reason", _))
        AuditActor.incidentOf(request).foreach(i => m.addProperty("incidentId", i))
        m
    }
}

object PolicyInterceptor {

    /** Where pending actions live. [[MongoStore]] in the server; specs swap it. */
    trait Store {
        def get(id: String): Option[PendingAction]
        def consumeReplay(id: String, token: String): Option[PendingAction]
        def findPendingDuplicate(hash: String, actorLabel: String): Option[PendingAction]
        def countPending(actorLabel: String): Long
        def listPending(actorLabel: String): List[PendingAction]
        def insert(pa: PendingAction): Unit
        def currentVersion(resourceType: String, name: String): Option[Int]

        /** The actor's pending actions that may be this request: the one
          * stored with `hash`, and every one stored without a `hashVersion`
          * (hashed the earlier way). Expiry is decided by the caller.
          * [[MongoStore]] answers it with one query. */
        def pendingCandidates(hash: String, actorLabel: String): List[PendingAction] =
            findPendingDuplicate(hash, actorLabel).toList ++ listPending(actorLabel).filter(_.hashVersion.isEmpty)
    }

    object MongoStore extends Store {
        def get(id: String): Option[PendingAction] = PendingActionIO.get(id)
        def consumeReplay(id: String, token: String): Option[PendingAction] = PendingActionIO.consumeReplay(id, token)
        def findPendingDuplicate(hash: String, actorLabel: String): Option[PendingAction] = PendingActionIO.findPendingDuplicate(hash, actorLabel)
        def countPending(actorLabel: String): Long = PendingActionIO.countPending(actorLabel)
        def listPending(actorLabel: String): List[PendingAction] = PendingActionIO.list(Some(PendingAction.Pending), Some(actorLabel), Int.MaxValue)
        def insert(pa: PendingAction): Unit = PendingActionIO.insert(pa)
        def currentVersion(resourceType: String, name: String): Option[Int] = PolicyGate.currentVersion(resourceType, name)
        override def pendingCandidates(hash: String, actorLabel: String): List[PendingAction] = PendingActionIO.pendingCandidates(hash, actorLabel)
    }

    @volatile private[datris] var store: Store = MongoStore

    /** What the policy says about one agent request: the matrix `mode`, the
      * `action` it is judged (and refused, queued and audited) as, the
      * resource it names, whether that resource has a definition version
      * (a named pipeline or tap), and the recovery mode for an
      * incident-tagged call. */
    final case class Judgement(
        mode: PolicyMode,
        action: String,
        resourceType: String,
        resourceName: Option[String],
        versioned: Boolean,
        recoveryMode: String
    )

    import PolicyTargets.{Catalog, KindCatalog, KindPipeline, KindTap, Named, NoTarget, Unreadable}

    /** The policy's answer for `actionKey` on `target`
      * (plans/stories/pipeline-delete-policy-override-applies.md):
      *   - Named: the override on `<kind>:<name>`, by the route's target
      *     kind; a re-save of an existing pipeline or tap (Ruling 4) takes the
      *     stricter of create and update.
      *   - Unreadable (Ruling 1): the strictest of the instance-wide mode and
      *     every stored override of that kind that sets the action; recovery
      *     the strictest recovery mode of that kind.
      *   - Catalog (Ruling 2): the strictest of the instance-wide mode and
      *     each member's override for what the request does to it.
      *   - NoTarget: the instance-wide mode only.
      *
      * The judgement's `action` names the rule that decided: the route's own
      * action, unless a stricter mode came from another action (a re-save's
      * update, a catalog member's update, delete or create). */
    def judge(policy: AgentPolicy, actionKey: String, method: String, path: String, target: PolicyTargets.Target, request: HttpServletRequest): Judgement =
        target match {
            case Named(kind, name) =>
                val asSent = policy.decide(actionKey, Some(kind), Some(name))
                val (mode, action) = resaveUpdate(actionKey, method, path) match {
                    case Some(update) =>
                        val asUpdate = policy.decide(update, Some(kind), Some(name))
                        // The existence read only when it can change the answer.
                        if (asUpdate.rank > asSent.rank && existsOrUnknown(kind, name)) (asUpdate, update) else (asSent, actionKey)
                    case None => (asSent, actionKey)
                }
                Judgement(mode, action, kind, Some(name), versioned = true, policy.effectiveRecoveryMode(kind, name))
            case Unreadable(kind) if kind == KindPipeline || kind == KindTap =>
                val asSent = policy.decideUnreadable(actionKey, kind)
                // An unreadable re-save may be of any existing item.
                val (mode, action) = resaveUpdate(actionKey, method, path) match {
                    case Some(update) =>
                        val asUpdate = policy.decideUnreadable(update, kind)
                        if (asUpdate.rank > asSent.rank) (asUpdate, update) else (asSent, actionKey)
                    case None => (asSent, actionKey)
                }
                Judgement(mode, action, kind, None, versioned = false, policy.strictestRecoveryMode(kind))
            case Unreadable(KindCatalog) => catalogJudgement(policy, actionKey, method, path, None, request)
            case Catalog(name) => catalogJudgement(policy, actionKey, method, path, Some(name), request)
            case Unreadable(_) =>
                Judgement(policy.instanceMode(actionKey), actionKey, PolicyRoutes.resourceType(actionKey), None, versioned = false, policy.recovery.mode)
            case NoTarget =>
                Judgement(
                    policy.instanceMode(actionKey),
                    actionKey,
                    PolicyRoutes.resourceType(actionKey),
                    PolicyTargets.displayName(request, PolicyGate.bodyString(request)),
                    versioned = false,
                    policy.recovery.mode
                )
        }

    /** `POST /pipeline` and `POST /tap` save an item whether or not it
      * exists: an existing one is also judged as an update (Ruling 4). */
    private def resaveUpdate(actionKey: String, method: String, path: String): Option[String] =
        if (method != "POST") None
        else if (path == "/api/v1/pipeline" && actionKey == "pipeline:create") Some("pipeline:update")
        else if (path == "/api/v1/tap" && actionKey == "tap:create") Some("tap:update")
        else None

    /** A failed existence read counts as existing. */
    private def existsOrUnknown(kind: String, name: String): Boolean =
        try PolicyTargets.lookups.exists(kind, name)
        catch { case _: Exception => true }

    /** What a catalog route does to each member, as (member kind, action);
      * `restore` is answered by the unreadable rule for creates. */
    private def memberActions(method: String, path: String, request: HttpServletRequest): (Boolean, Seq[(String, String)]) = {
        val pattern = PolicyTargets.rowFor(method, path).map(_.pattern).getOrElse("")
        val update = Seq(KindPipeline -> "pipeline:update", KindTap -> "tap:update")
        val delete = Seq(KindPipeline -> "pipeline:delete", KindTap -> "tap:delete")
        // `mode` is read as the handler's @RequestParam reads it
        // (PolicyTargets.requestMode: `mode`, else `mode[]`); a mode that
        // cannot be read with certainty is judged as every mode.
        if (pattern.endsWith("/restore")) {
            // mode=new (the default; blank counts as new) creates; overwrite,
            // or a mode not read with certainty, may re-save existing
            // members, so it is also judged as their update.
            val creates = Seq(KindPipeline -> "pipeline:create", KindTap -> "tap:create")
            val mode = PolicyTargets.requestMode(request, "new", blankIsDefault = true, Set("new", "overwrite"))
            (true, if (mode.contains("new")) creates else creates ++ update)
        } else if (pattern.endsWith("/enable-ordered")) (false, Seq(KindTap -> "tap:run:enable-ordered"))
        else if (method == "PUT") (false, update)
        else if (method == "DELETE")
            PolicyTargets.requestMode(request, "detach", blankIsDefault = false, Set("detach", "cascade")) match {
                case Some("detach") => (false, update)
                case Some("cascade") => (false, delete)
                case _ => (false, update ++ delete)
            }
        else (false, update ++ delete)
    }

    private def catalogJudgement(
        policy: AgentPolicy,
        actionKey: String,
        method: String,
        path: String,
        name: Option[String],
        request: HttpServletRequest
    ): Judgement = {
        val (restore, actions) = memberActions(method, path, request)
        val kinds = actions.map(_._1).distinct
        val own = (policy.instanceMode(actionKey), actionKey)
        // The unreadable rule over the member actions: a restore (its
        // members are in the upload), or members that cannot be loaded.
        def unreadable: ((PolicyMode, String), String) = {
            val decided = PolicyInterceptor.strictestRule(own, actions.flatMap { case (k, a) => policy.strictestOverride(a, k).map(_ -> a) })
            val recovery = kinds.map(policy.strictestRecoveryMode).foldLeft(policy.recovery.mode)(AgentPolicy.stricterRecovery)
            (decided, recovery)
        }
        val touchesOverrides = actions.exists { case (k, a) => policy.strictestOverride(a, k).isDefined } ||
            policy.recoveryOverrides.keys.exists(k => kinds.exists(kind => k.startsWith(kind + ":")))
        val ((mode, action), recovery) =
            if (restore) unreadable
            // No stored override can change the answer: the members are not read.
            else if (!touchesOverrides) (own, policy.recovery.mode)
            else {
                val members = name.flatMap { n =>
                    try PolicyTargets.lookups.catalogMembers(n)
                    catch { case _: Exception => None }
                }
                members match {
                    case None => unreadable
                    case Some(ms) =>
                        val acted = ms.filter { case (k, _) => kinds.contains(k) }
                        val perMember = acted.flatMap { case (k, n) => actions.collect { case (ak, a) if ak == k => (k, n, a) } }
                        val recoveryMode =
                            acted.map { case (k, n) => policy.effectiveRecoveryMode(k, n) }.foldLeft(policy.recovery.mode)(AgentPolicy.stricterRecovery)
                        val decided = PolicyInterceptor.strictestRule(own, perMember.flatMap { case (k, n, a) => policy.overrideMode(a, k, n).map(_ -> a) })
                        // Same mode as AgentPolicy.decideMembers; the action is the rule that set it.
                        (decided, recoveryMode)
                }
            }
        Judgement(mode, action, KindCatalog, name, versioned = false, recovery)
    }

    /** The strictest of `own` (the route's own action and its mode) and
      * `others` (mode, action), as (mode, action whose rule set it). The mode
      * is the fold of [[PolicyMode.stricter]] over all of them; the action
      * changes from `own`'s only for a strictly stricter mode, and the first
      * such action of the strictest mode is named. Pure. */
    private[datris] def strictestRule(own: (PolicyMode, String), others: Seq[(PolicyMode, String)]): (PolicyMode, String) =
        others.foldLeft(own) { case (best, next) => if (next._1.rank > best._1.rank) next else best }

    /** Compared with the presented token's hash when there is no record or
      * the record holds no hash, so every presentation costs one hash and
      * one constant-time comparison. Matches no token: the value hashed is
      * not a hex digest, so no SHA-256 of a token equals it. */
    private val NoHash: String = "-" * 64

    /** An approved action that holds the hash of `token` and is not used
      * yet (`pa` may be null: no record). The presented value is always
      * hashed and compared in constant time, with the stored hash or
      * [[NoHash]]; the state checks do not short-circuit it. A record
      * without a hash accepts nothing. */
    def replayable(pa: PendingAction, token: String): Boolean = {
        val stored = Option(pa).flatMap(_.replayTokenHash)
        val presented = TokenHash.sha256Hex(Option(token).getOrElse(""))
        val hashOk = MessageDigest.isEqual(presented.getBytes(StandardCharsets.UTF_8), stored.getOrElse(NoHash).getBytes(StandardCharsets.UTF_8))
        val live = pa != null && pa.state == PendingAction.Approved && pa.replayConsumedAt.isEmpty
        hashOk & stored.isDefined & live & (token != null && token.nonEmpty)
    }

    /** Test seam: how [[replayMatches]] reads an approval's stored body, the
      * one place it is read for comparison. */
    @volatile private[datris] var storedBodyOf: PendingAction => Option[String] = (pa: PendingAction) => pa.body

    /** The `charset` parameters of the request's Content-Type header(s), as sent. */
    private[datris] def declaredCharsets(request: HttpServletRequest): Seq[String] = {
        val values = Option(request.getHeaders("Content-Type")).map(e => java.util.Collections.list(e).asScala.toList).filter(_.nonEmpty)
            .getOrElse(Option(request.getContentType).toList)
        values.flatMap(v => Option(v).toSeq.flatMap(_.split(';').drop(1))).flatMap { param =>
            val eq = param.indexOf('=')
            if (eq > 0 && param.substring(0, eq).trim.equalsIgnoreCase("charset"))
                Some(param.substring(eq + 1).trim.stripPrefix("\"").stripSuffix("\"").trim)
            else None
        }
    }

    /** A body is decoded as UTF-8 for comparison; one declared in another
      * charset would reach a handler as other text, so it matches nothing. */
    private[datris] def charsetAbsentOrUtf8(request: HttpServletRequest): Boolean =
        declaredCharsets(request).forall(_.equalsIgnoreCase("UTF-8"))

    /** Is `request` exactly the approved action `pa`?
      *   - the same canonical method and path ([[ai.datris.auth.RequestPaths]],
      *     the stored raw path read the same way): the replay re-sends the
      *     stored raw path, so every spelling that could have been queued
      *     matches;
      *   - the same raw query string, byte for byte (absent equals empty): no
      *     decoding, reordering or case folding;
      *   - the same body as stored (the cached bytes decoded as the stored
      *     body was, absent equals empty, compared as UTF-8 bytes in constant
      *     time); a body that was sent but not cached
      *     ([[PolicyGate.presentedBody]]) never matches;
      *   - a request with a body declares no charset, or UTF-8 (any case):
      *     the body was compared as UTF-8 text, so a handler decoding by
      *     another declared charset would see other text.
      * The media type is not compared. The resource name is not compared
      * on its own: it is part of the path, query or body compared here.
      * Callers compare a request only for a caller holding the approval's
      * live token ([[replayable]]), except the refusal row of the platform's
      * own key re-presenting a used one (noteRefusedReplay). */
    def replayMatches(request: HttpServletRequest, pa: PendingAction): Boolean = {
        val path = ai.datris.auth.RequestPaths.path(request)
        path != null &&
        ai.datris.auth.RequestPaths.method(request) == ai.datris.auth.RequestPaths.method(pa.method) &&
        path == ai.datris.auth.RequestPaths.canonicalOf(pa.path) &&
        Option(request.getQueryString).filter(_.nonEmpty) == pa.query.filter(_.nonEmpty) &&
        (PolicyGate.presentedBody(request) match {
            case None => false
            case Some(presented) =>
                sameText(presented, storedBodyOf(pa).filter(_.nonEmpty)) && (presented.isEmpty || charsetAbsentOrUtf8(request))
        })
    }

    /** Both absent, or both present with equal UTF-8 bytes (constant time). */
    private def sameText(a: Option[String], b: Option[String]): Boolean = (a, b) match {
        case (None, None) => true
        case (Some(x), Some(y)) => MessageDigest.isEqual(x.getBytes(StandardCharsets.UTF_8), y.getBytes(StandardCharsets.UTF_8))
        case _ => false
    }

    /** The dedup hash of a request, stored on new actions: over its
      * canonical method and path ([[ai.datris.auth.RequestPaths]]), so two
      * spellings of one route are one action, with every field delimited
      * ([[PendingAction.delimitedHashOf]], [[PendingAction.CurrentHashVersion]]). */
    def dedupHash(actorLabel: String, request: HttpServletRequest, query: Option[String], body: Option[String]): String =
        PendingAction.delimitedHashOf(actorLabel, ai.datris.auth.RequestPaths.method(request), ai.datris.auth.RequestPaths.path(request), query, body)

    /** The request's hash in the earlier form ([[PendingAction.hashOf]]) over
      * the canonical method and path, to match actions stored without a
      * `hashVersion`. */
    def legacyDedupHash(actorLabel: String, request: HttpServletRequest, query: Option[String], body: Option[String]): String =
        PendingAction.hashOf(actorLabel, ai.datris.auth.RequestPaths.method(request), ai.datris.auth.RequestPaths.path(request), query, body)

    /** [[legacyDedupHash]] of a stored pending action, from its stored method
      * and raw path read the same way. */
    def legacyDedupHashOf(pa: PendingAction): String =
        PendingAction.hashOf(pa.actor.label, ai.datris.auth.RequestPaths.method(pa.method), ai.datris.auth.RequestPaths.canonicalOf(pa.path), pa.query, pa.body)

    /** The still-pending, unexpired action of `actorLabel` that is this
      * request, from one [[Store.pendingCandidates]] read: one stored with
      * the current hash version and `hash`, else one stored without a hash
      * version (queued before this version) whose earlier-form hash,
      * recomputed over its canonical method and path, is `legacyHash`. Only
      * the actor's unmarked documents are rehashed. Stored documents are
      * never rewritten. */
    def pendingDuplicate(store: Store, hash: String, legacyHash: String, actorLabel: String): Option[PendingAction] = {
        val now = Instant.now()
        val live = store.pendingCandidates(hash, actorLabel).filter(pa => pa.isPending && !pa.isExpired(now) && pa.actor.label == actorLabel)
        live.find(pa => pa.hashVersion.isDefined && pa.bodyHash == hash)
            .orElse(live.find(pa => pa.hashVersion.isEmpty && legacyDedupHashOf(pa) == legacyHash))
    }
}
