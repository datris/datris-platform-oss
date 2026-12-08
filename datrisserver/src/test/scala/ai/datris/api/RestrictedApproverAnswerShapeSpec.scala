package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditActorInfo, AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.config.ChatAuthorityFixtures.{seedKey, uiLegacy, UiValue}
import ai.datris.config.ReplayScopeFixtures._
import ai.datris.config.{AuditInterceptor, CapabilityInterceptor, PolicyInterceptor, RoleEnforcementInterceptor, TenantInterceptor}
import ai.datris.model.{Capability, DatrisEnvironment, PipelineConfig, ResolvedKey, TenantContext, User, UserContext}
import ai.datris.policy.{FakePendingActionCollection, PendingAction, PendingActionIO, PolicyReplay}
import ai.datris.util.{APIKeyValidator, InMemoryUserDb, MongoDBUtil, PipelineDeletePlan, UserStore}
import com.google.gson.JsonParser
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.JavaConverters._

/** Story: an approval by a user limited to some catalogs is also held to the
  * requester's access (plans/stories/approval-by-restricted-approver-holds-requester-scope.md),
  * PART R (owner ruling 2026-12-01: D1 (b), the warning only in this
  * release). Backward compat, Part R: "no request is answered differently,
  * no stored field, no config key". Re-pinned for Part E
  * (plans/stories/approval-restricted-approver-enforced.md): an agent key's
  * request approved by a restricted user is refused (403
  * `approver_restricted` and still pending with API keys on around
  * `approve`; failed 403 at the replay when the up-front check does not
  * fire), and another user's chat is held to both users' access. The answer
  * keeps the v1.64.0 shape (no new field); rejecting and the second approve
  * stay as they are.
  *
  * End to end as ApprovalReplayRestrictedApproverSpec (left unedited, its two
  * "released behaviour ..." tests are the story's own pins):
  * `ApprovalsAPIController.approve` / `reject` with the approval in
  * [[FakePendingActionCollection]], and `PolicyReplay.execute` sending the
  * replay to a loopback stand-in that runs the real `TenantInterceptor`,
  * `CapabilityInterceptor`, `PolicyInterceptor`, `RoleEnforcementInterceptor`
  * and `AuditInterceptor` with API keys on, then DELETE /pipeline's real
  * `PipelineAPIController.deleteRefusal`. */
class RestrictedApproverAnswerShapeSpec extends AnyFunSuite with BeforeAndAfterEach {

    /** Limited to what it created. */
    private val selfDeleter: ResolvedKey =
        ResolvedKey(
            None,
            "self-deleter",
            Capability.parseList(Seq("pipeline:read:owner=self", "pipeline:delete:owner=self")),
            isLegacyFullAccess = false,
            keyId = Some("k_self-deleter")
        )

    private val extraKeys: Map[String, ResolvedKey] = Map(selfDeleter.label -> selfDeleter)

    private var saved: DatrisEnvironment = _
    private var savedPort: Int = 0
    private var fake: FakePendingActionCollection = _
    private var server: HttpServer = _
    private var db: InMemoryUserDb = _
    private val deleted = new ConcurrentLinkedQueue[String]()
    private val replays = new ConcurrentLinkedQueue[String]()
    @volatile private var lastIdentity: Option[ResolvedKey] = None
    @volatile private var lastOwnerLabel: Option[String] = None

    private val pipelines: Map[String, PipelineConfig] = Seq(
        PipelineConfig(name = "fin_ledger", catalog = "Finance", createdByKeyLabel = "someone"),
        PipelineConfig(name = "sales_orders", catalog = "Sales", createdByKeyLabel = "someone"),
        PipelineConfig(name = "self_sales", catalog = "Sales", createdByKeyLabel = "self-deleter")
    ).map(p => p.name -> p).toMap

    private val fullDelete = PipelineDeletePlan.of("true", "true")

    private def baseEnv: DatrisEnvironment =
        InMemoryUserDb.env(useAuditLog = true).copy(useAgentPolicy = true, pendingActionTableName = "test-pending-action")
    private def approveEnv: DatrisEnvironment = baseEnv.copy(useApiKeys = false)
    private def serverEnv: DatrisEnvironment = baseEnv.copy(useApiKeys = true)

    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        savedPort = PolicyReplay.port
        ScopeDenialFixtures.install(approveEnv)
        fake = new FakePendingActionCollection
        PendingActionIO.dbOverride = new MongoDBUtil(fake.database)
        PolicyInterceptor.store = PolicyInterceptor.MongoStore
        db = new InMemoryUserDb
        users.foreach(db.put)
        UserStore.dbOverride = db
        APIKeyValidator.invalidateCache()
        val keys = liveKeys ++ extraKeys
        APIKeyValidator.resolveByLabelOverride = (l: String) => keys.get(l)
        deleted.clear()
        replays.clear()
        lastIdentity = None
        lastOwnerLabel = None
        AuditLog.sinkOverride = (_: AuditEntry) => ()
        UserContext.clear()
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/", (ex: HttpExchange) => standIn(ex))
        server.start()
        PolicyReplay.port = server.getAddress.getPort
    }

    override def afterEach(): Unit = {
        if (server != null) server.stop(0)
        PolicyReplay.port = savedPort
        APIKeyValidator.resolveByLabelOverride = null
        AuditLog.sinkOverride = null
        PendingActionIO.dbOverride = null
        UserStore.dbOverride = null
        UserContext.clear()
        APIKeyValidator.invalidateCache()
        ScopeDenialFixtures.install(saved)
        TenantContext.clear()
    }

    private def standIn(ex: HttpExchange): Unit = {
        replays.add(ex.getRequestMethod + " " + ex.getRequestURI.getRawPath)
        val (status, text) =
            try {
                ScopeDenialFixtures.install(serverEnv)
                try handle(ex)
                finally { ScopeDenialFixtures.install(approveEnv); TenantContext.clear() }
            } catch { case e: Throwable => (500, "stand-in failed: " + e) }
        val out = text.getBytes(StandardCharsets.UTF_8)
        ex.sendResponseHeaders(status, out.length.toLong)
        ex.getResponseBody.write(out)
        ex.close()
    }

    private def deleteHandler = {
        val bean = new PipelineAPIController
        new org.springframework.web.method.HandlerMethod(bean, bean.getClass.getMethods.find(_.getName == "deletePipeline").get)
    }

    private def handle(ex: HttpExchange): (Int, String) = {
        val h = ex.getRequestHeaders
        val headers = Seq("x-api-key" -> UiValue) ++
            Seq(AuditActor.HeaderOnBehalfOf, PolicyReplay.HeaderApproval).flatMap(n => Option(h.getFirst(n)).map(n -> _))
        seedKey(UiValue, uiLegacy)
        val (r, _) = call(ex.getRequestMethod, ex.getRequestURI.getRawPath, Option(ex.getRequestURI.getRawQuery), None, headers)
        val resp = new Resp
        val hm = deleteHandler
        if (!new TenantInterceptor().preHandle(r, resp.response, null)) return (resp.status, resp.body)
        lastIdentity = ai.datris.auth.ResolvedKeyAccess.fromRequest(r)
        lastOwnerLabel = ai.datris.auth.ResolvedKeyAccess.keyLabel(r)
        if (!new CapabilityInterceptor().preHandle(r, resp.response, hm)) return (resp.status, resp.body)
        if (!new PolicyInterceptor().preHandle(r, resp.response, hm)) return (resp.status, resp.body)
        if (!new RoleEnforcementInterceptor().preHandle(r, resp.response, hm)) return (resp.status, resp.body)
        val auditI = new AuditInterceptor()
        auditI.preHandle(r, resp.response, hm)
        val name = Option(r.getParameter("pipeline")).getOrElse("")
        val answer = pipelines.get(name) match {
            case None => (404, "{\"error\":\"no pipeline " + name + "\"}")
            case Some(cfg) =>
                PipelineAPIController.deleteRefusal(r, cfg, fullDelete) match {
                    case Some(refusal) => (refusal.getStatusCode.value, refusal.getBody)
                    case None =>
                        deleted.add(name)
                        (200, PipelineAPIController.deleteResponseBody(Nil, None))
                }
        }
        resp.status = answer._1
        auditI.afterCompletion(r, resp.response, hm, null)
        answer
    }

    private def queueDelete(id: String, actor: AuditActorInfo, pipeline: String): Unit = {
        val now = Instant.now()
        PendingActionIO.insert(
            PendingAction(
                id = id,
                action = "pipeline:delete",
                resourceType = Some("pipeline"),
                resourceName = None,
                resourceVersion = None,
                actor = actor,
                reason = Some("cleanup"),
                agentSession = None,
                method = "DELETE",
                path = DeletePath,
                query = Some(deleteQuery(pipeline)),
                contentType = None,
                body = None,
                bodyHash = "h-" + id,
                createdAt = now,
                expiresAt = now.plus(1, ChronoUnit.HOURS),
                state = PendingAction.Pending,
                hashVersion = Some(PendingAction.CurrentHashVersion)
            )
        )
    }

    private def asApprover(approver: User)(decide: jakarta.servlet.http.HttpServletRequest => org.springframework.http.ResponseEntity[String]) = {
        ScopeDenialFixtures.install(approveEnv)
        val (req, _) = ScopeDenialFixtures.request(null, "POST", "/api/v1/approvals/x")
        UserContext.set(approver)
        try decide(req)
        finally UserContext.clear()
    }

    private def approveAs(approver: User, id: String) = asApprover(approver)(r => new ApprovalsAPIController().approve(id, r))

    /** Approve with API keys on around `approve`: the up-front refusal can fire. */
    private def approveKeysOn(approver: User, id: String) = {
        ScopeDenialFixtures.install(serverEnv)
        val (req, _) = ScopeDenialFixtures.request(null, "POST", "/api/v1/approvals/x")
        UserContext.set(approver)
        try new ApprovalsAPIController().approve(id, req)
        finally { UserContext.clear(); ScopeDenialFixtures.install(approveEnv) }
    }
    private def rejectAs(approver: User, id: String) = asApprover(approver)(r => new ApprovalsAPIController().reject(id, "{\"note\":\"no\"}", r))

    private def record(id: String) = fake.doc(id).getOrElse(fail("no record " + id))

    /** The fields of the answer to an executed or failed approval on v1.64.0
      * (`PendingAction.toPublicJson` with no resource name, version, incident
      * or agent session). Part R adds none. */
    private val DecidedFields = Set(
        "id",
        "action",
        "resourceType",
        "actor",
        "reason",
        "request",
        "createdAt",
        "expiresAt",
        "state",
        "decidedBy",
        "decidedAt",
        "executedAt",
        "resultStatus",
        "resultBody"
    )

    /** The fields stored on an executed or failed approval on v1.64.0. Part R adds none. */
    private val StoredFields = Set(
        "_id",
        "action",
        "resourceType",
        "actor",
        "reason",
        "method",
        "path",
        "query",
        "bodyHash",
        "createdAt",
        "createdAtDate",
        "expiresAt",
        "expiresAtDate",
        "state",
        "decidedBy",
        "decidedAt",
        "replayConsumedAt",
        "executedAt",
        "resultStatus",
        "resultBody",
        "hashVersion"
    )

    private def answerOf(res: org.springframework.http.ResponseEntity[String]) = JsonParser.parseString(res.getBody).getAsJsonObject

    /** The answer has the v1.64.0 shape. `approver_restricted` appears in it
      * only when the replay's own result body carries it. `consumed`: the
      * replay reached the route and used the token (`replayConsumedAt`); a
      * replay refused in TenantInterceptor or at the gate does not. */
    private def assertAnsweredAsReleased(
        id: String,
        res: org.springframework.http.ResponseEntity[String],
        status: Int,
        state: String,
        resultStatus: Int,
        resultBody: String,
        consumed: Boolean = true
    ): Unit = {
        assert(res.getStatusCode.value == status, res.getStatusCode + " " + res.getBody)
        val body = answerOf(res)
        assert(body.keySet.asScala.toSet == DecidedFields, "answer fields: " + body.keySet)
        if (!resultBody.contains("approver_restricted")) assert(!res.getBody.contains("approver_restricted"), res.getBody)
        assert(body.get("state").getAsString == state && body.get("decidedBy").getAsString == "olga", res.getBody)
        assert(body.get("resultStatus").getAsInt == resultStatus && body.get("resultBody").getAsString == resultBody, res.getBody)
        assert(
            body == JsonParser.parseString(new com.google.gson.Gson().toJson(PendingActionIO.get(id).get.toPublicJson)),
            "the answer is the stored approval's public JSON"
        )
        val d = record(id)
        val stored = if (consumed) StoredFields else StoredFields - "replayConsumedAt"
        assert(d.keySet.asScala.toSet == stored, "stored fields: " + d.keySet)
        assert(d.getString("state") == state && d.getInteger("resultStatus") == resultStatus && d.getString("resultBody") == resultBody, d.toJson)
    }

    /** Refused up front: 403 with exactly the refusal body; still pending,
      * never decided, no token, nothing replayed. */
    private def assertRefusedUpFront(id: String, res: org.springframework.http.ResponseEntity[String]): Unit = {
        assert(res.getStatusCode.value == 403, res.getStatusCode + " " + res.getBody)
        assert(answerOf(res) == JsonParser.parseString(TenantInterceptor.ApproverRestrictedBody), res.getBody)
        val d = record(id)
        assert(d.getString("state") == PendingAction.Pending, d.toJson)
        for (f <- Seq("decidedBy", "decidedAt", "replayTokenHash", "replayConsumedAt", "executedAt", "resultStatus", "resultBody"))
            assert(!d.containsKey(f), f + " is set: " + d.toJson)
        assert(replays.isEmpty && deleted.isEmpty && lastIdentity.isEmpty)
    }

    // ================================================================ approved by a restricted user: refused or held to both

    test("enforced: an agent key's request approved by a restricted user is refused 403 approver_restricted and stays pending") {
        queueDelete("pa_pin_ops", keyActor(opsAgent), "sales_orders")
        assertRefusedUpFront("pa_pin_ops", approveKeysOn(olga, "pa_pin_ops"))
    }

    test("enforced: outside the restricted approver's catalogs, with the up-front check not firing, the replay ends failed 403 approver_restricted") {
        queueDelete("pa_pin_fin", keyActor(opsAgent), "fin_ledger")
        val res = approveAs(olga, "pa_pin_fin")
        assertAnsweredAsReleased("pa_pin_fin", res, 502, PendingAction.Failed, 403, TenantInterceptor.ApproverRestrictedReplayBody, consumed = false)
        assert(deleted.isEmpty && lastIdentity.isEmpty)
    }

    test("enforced: a key limited to what it created deleting its own pipeline, approved by a restricted user, is refused 403 and stays pending") {
        queueDelete("pa_pin_self", keyActor(selfDeleter), "self_sales")
        assertRefusedUpFront("pa_pin_self", approveKeysOn(olga, "pa_pin_self"))
    }

    test("enforced: a viewer's chat approved by a restricted user is held to both: the delete is refused at the gate and the approval ends failed 403") {
        queueDelete("pa_pin_chat", chatActor(ai.datris.config.ChatAuthorityFixtures.vic), "sales_orders")
        val res = approveAs(olga, "pa_pin_chat")
        val resultBody = record("pa_pin_chat").getString("resultBody")
        assertAnsweredAsReleased("pa_pin_chat", res, 502, PendingAction.Failed, 403, resultBody, consumed = false)
        assert(JsonParser.parseString(resultBody).getAsJsonObject.get("errorKind").getAsString == "capability_denied", resultBody)
        assert(deleted.isEmpty)
        assert(lastIdentity.exists(rk => rk.label == "session:olga" && !rk.matchesResourceAction("pipeline", "delete")), String.valueOf(lastIdentity))
    }

    test("unchanged: a restricted user rejecting an agent key's request; nothing is replayed") {
        queueDelete("pa_pin_rej", keyActor(opsAgent), "sales_orders")
        val res = rejectAs(olga, "pa_pin_rej")
        assert(res.getStatusCode.value == 200, res.getBody)
        assert(record("pa_pin_rej").getString("state") == PendingAction.Rejected && record("pa_pin_rej").getString("decidedBy") == "olga")
        assert(replays.isEmpty && deleted.isEmpty)
    }

    test("unchanged: approving the same approval twice answers 409 the second time and replays once") {
        queueDelete("pa_pin_twice", keyActor(opsAgent), "sales_orders")
        // the first approval by an unrestricted editor (a restricted user's is refused 403 now)
        assert(approveAs(ai.datris.config.ChatAuthorityFixtures.ed, "pa_pin_twice").getStatusCode.value == 200)
        val again = approveAs(ai.datris.config.ChatAuthorityFixtures.ed, "pa_pin_twice")
        assert(again.getStatusCode.value == 409, again.getBody)
        // a restricted user approving the decided approval also gets 409, not 403
        val third = approveKeysOn(olga, "pa_pin_twice")
        assert(third.getStatusCode.value == 409, third.getBody)
        assert(replays.size == 1 && deleted.asScala.toList == List("sales_orders"), replays.toString)
    }
}
