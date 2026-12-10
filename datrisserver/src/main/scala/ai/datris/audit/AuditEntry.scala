package ai.datris.audit

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.gson.{JsonObject, JsonPrimitive}
import org.bson.Document

import java.time.Instant

/** Who performed an audited action.
  *
  * Agents are identified by their API key (label + stable keyId), humans by
  * their session, and the in-platform Assistant by both — the `ui` key that
  * carried the request plus the user it acted on behalf of. */
case class AuditActorInfo(
    actorType: String, // user | api-key | assistant | tap | system
    label: String, // ResolvedKey.label — the same string EntityVersion.createdBy uses
    keyLabel: Option[String] = None, // the API key that carried the request (api-key / assistant)
    keyId: Option[String] = None, // stable per-issue id; None for pre-id keys, sessions, anonymous
    username: Option[String] = None, // user / assistant only
    role: Option[String] = None, // when a UserContext was present
    legacyFullAccess: Boolean = false
) {
    def toJson: JsonObject = {
        val o = new JsonObject()
        o.addProperty("type", actorType)
        o.addProperty("label", label)
        keyLabel.foreach(o.addProperty("keyLabel", _))
        o.add("keyId", keyId.map(new JsonPrimitive(_)).getOrElse(com.google.gson.JsonNull.INSTANCE))
        username.foreach(o.addProperty("username", _))
        role.foreach(o.addProperty("role", _))
        o.addProperty("legacyFullAccess", legacyFullAccess)
        o
    }
}

object AuditActorInfo {
    val System: AuditActorInfo = AuditActorInfo(actorType = "system", label = "system")
}

/** The approved request an entry belongs to (plans/stories/approval-replay-audit-actor.md):
  * who asked, who approved, and whose access the action ran with. Built only
  * from the server's own approval record and the replay the server verified
  * (never from request headers or body), on the queued, decision, action and
  * refusal rows of one approval. `actor` keeps its meaning beside it.
  *   - `requestedBy`: the queued request's actor as the approval stores it
  *     (type, label, keyLabel, keyId, username; never a key value).
  *   - `approvedBy`: the deciding username; None on the queued row, the
  *     reject and denied-approve rows, and when no person is named.
  *   - `ranAs` / `access`: the label of the identity the action ran with and
  *     whose it is ([[AuditApprovalInfo.AccessRequester]],
  *     [[AuditApprovalInfo.AccessApproverHeldToRequester]],
  *     [[AuditApprovalInfo.AccessApprover]]); None where nothing ran under a
  *     replay identity. */
case class AuditApprovalInfo(
    id: String,
    requestedBy: AuditActorInfo,
    approvedBy: Option[String] = None,
    ranAs: Option[String] = None,
    access: Option[String] = None
) {
    def toJson: JsonObject = {
        val o = new JsonObject()
        o.addProperty("id", id)
        val rb = new JsonObject()
        rb.addProperty("type", requestedBy.actorType)
        rb.addProperty("label", requestedBy.label)
        requestedBy.keyLabel.foreach(rb.addProperty("keyLabel", _))
        requestedBy.keyId.foreach(rb.addProperty("keyId", _))
        requestedBy.username.foreach(rb.addProperty("username", _))
        o.add("requestedBy", rb)
        approvedBy.foreach(o.addProperty("approvedBy", _))
        ranAs.foreach(o.addProperty("ranAs", _))
        access.foreach(o.addProperty("access", _))
        o
    }

    /** The same approval with nothing that ran: the tenant refusals. */
    def withoutRun: AuditApprovalInfo = copy(ranAs = None, access = None)
}

object AuditApprovalInfo {

    /** The action ran with the requester's own access: a key request (the
      * key's label), or a chat approved by an unrestricted user
      * (`session:<requester>`). */
    val AccessRequester = "requester"

    /** A chat approved by a user limited to specific catalogs: the
      * approver's identity held to the requesting user's (`session:<approver>`). */
    val AccessApproverHeldToRequester = "approver-held-to-requester"

    /** The approver's access: the platform's `ui` key as the requester, or
      * API keys off (`session:<approver>`, or the carrier label when no
      * person is named). */
    val AccessApprover = "approver"
}

/** The HTTP request an entry came from. Absent for system / scheduler events. */
case class AuditRequestInfo(
    method: String,
    path: String,
    query: Option[String], // already redacted
    ip: Option[String],
    userAgent: Option[String]
) {
    def toJson: JsonObject = {
        val o = new JsonObject()
        o.addProperty("method", method)
        o.addProperty("path", path)
        query.foreach(o.addProperty("query", _))
        ip.foreach(o.addProperty("ip", _))
        userAgent.foreach(o.addProperty("userAgent", _))
        o
    }
}

/** One immutable audit record. `metadata` must already be redacted by the
  * caller (see LogRedactUtil.redactJson) — nothing here re-checks it. */
case class AuditEntry(
    ts: Instant,
    actor: AuditActorInfo,
    category: String,
    action: String,
    resourceType: Option[String],
    resourceName: Option[String],
    outcome: String, // success | failure | denied | warning
    httpStatus: Option[Int] = None,
    durationMs: Option[Long] = None,
    errorMessage: Option[String] = None,
    request: Option[AuditRequestInfo] = None,
    metadata: Option[JsonObject] = None,
    /** Collection the entry belongs to — resolved on the request thread so
      * a per-request environment (TenantContext) is honored even though the
      * write happens later on the writer thread. */
    tableName: String = null,
    /** The approved request this row belongs to; None (no field at all) on
      * every row outside an approval. */
    approval: Option[AuditApprovalInfo] = None
) {

    /** Key used to fold bursts of the same event into one record. */
    def collapseKey: String =
        actor.label + "|" + category + "|" + action + "|" + resourceName.getOrElse("")

    def toJson: JsonObject = {
        val o = new JsonObject()
        o.addProperty("ts", ts.toString)
        o.add("actor", actor.toJson)
        o.addProperty("category", category)
        o.addProperty("action", action)
        val r = new JsonObject()
        resourceType.foreach(r.addProperty("type", _))
        resourceName.foreach(r.addProperty("name", _))
        if (r.size() > 0) o.add("resource", r)
        o.addProperty("outcome", outcome)
        httpStatus.foreach(s => o.addProperty("httpStatus", s))
        durationMs.foreach(d => o.addProperty("durationMs", d))
        errorMessage.foreach(o.addProperty("errorMessage", _))
        request.foreach(rq => o.add("request", rq.toJson))
        metadata.foreach(m => o.add("metadata", m))
        approval.foreach(a => o.add("approval", a.toJson))
        o
    }

    /** Mongo document: the JSON above plus a BSON Date `tsDate` for the TTL
      * index (strings are ignored by the TTL monitor). */
    def toDocument: Document = {
        val doc = Document.parse(toJson.toString)
        doc.put("tsDate", java.util.Date.from(ts))
        doc
    }
}
