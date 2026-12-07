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
import ai.datris.model.{Capability, DatrisEnvironment, PipelineConfig, ResolvedKey, TapConfig, TenantContext, User, UserContext}
import ai.datris.policy.{FakePendingActionCollection, PendingAction, PendingActionIO, PolicyReplay}
import ai.datris.util.InMemoryUserDb.grants
import ai.datris.util.{APIKeyValidator, InMemoryUserDb, MongoDBUtil, PipelineDeletePlan, UserStore}
import com.google.gson.{JsonObject, JsonParser}
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.JavaConverters._

/** Story: a user limited to some catalogs cannot approve an agent key's
  * request; their approval of another user's chat is held to both
  * (plans/stories/approval-restricted-approver-enforced.md). Owner ruling
  * 2026-12-07: D1 = build the chat fold now; D2 (refuse full-access keys
  * too), D3, D4, D5 as recommended.
  *
  * End to end as ApprovalReplayRestrictedApproverSpec:
  * `ApprovalsAPIController.approve` / `reject` with the approval in
  * [[FakePendingActionCollection]], and `PolicyReplay.execute` sending the
  * replay to a loopback stand-in that runs the real `TenantInterceptor`,
  * `CapabilityInterceptor`, `PolicyInterceptor`, `RoleEnforcementInterceptor`
  * and `AuditInterceptor` with API keys on, then the real controller checks.
  *
  * HARNESS NOTE (story "What differs" 2): the up-front refusal reads
  * `DatrisEnvironment.values.useApiKeys`, so every test that expects it
  * approves under [[serverEnv]] ([[approveKeysOn]]). A refused approve never
  * reaches `PolicyReplay.uiApiKey`. Approvals expected to RUN are approved
  * under [[approveEnv]] (keys off around `approve`, so `uiApiKey` does not
  * read Vault); the stand-in always runs with keys on. One test keeps
  * [[approveEnv]] for a key request so the up-front check does not fire and
  * the replay-side refusal (`TenantInterceptor.replayIdentity`) answers.
  *
  * Seams named by the story (not used directly here so the test tree keeps
  * compiling before the change; [[approverRestrictedConstants]] reads them
  * reflectively): `TenantInterceptor.ApproverRestrictedErrorKind` and
  * `TenantInterceptor.ApproverRestrictedBody`. */
class RestrictedApproverRefusalSpec extends AnyFunSuite with BeforeAndAfterEach {

    // ------------------------------------------------------------ people and keys

    /** Restricted editor: owns Finance, views Sales. */
    private val pia: User =
        User("pia", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Finance" -> "own", "Sales" -> "view"))

    /** Restricted editor: owns Sales. */
    private val oona: User = User("oona", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "own"))

    private val root: User = ai.datris.config.ChatAuthorityFixtures.root
    private val ed: User = ai.datris.config.ChatAuthorityFixtures.ed
    private val vic: User = ai.datris.config.ChatAuthorityFixtures.vic
    private val rootFlagged: User = ai.datris.config.ChatAuthorityFixtures.rootFlagged

    private def key(label: String, caps: String*): ResolvedKey =
        ResolvedKey(None, label, Capability.parseList(caps), isLegacyFullAccess = false, keyId = Some("k_" + label))

    /** Limited to what it created. */
    private val selfDeleter = key("self-deleter", "pipeline:read:owner=self", "pipeline:delete:owner=self")

    /** Unscoped delete, read only in Finance. */
    private val finReader = key("fin-reader", "pipeline:delete", "pipeline:read:catalog=Finance")

    /** Runs taps; holds no pipeline capability at all. */
    private val tapRunner = key("tap-runner", "tap:read", "tap:run")

    /** A stored `*:*` key (full access with metadata). */
    private val starAgent = key("star-agent", "*:*")

    private val extraKeys: Map[String, ResolvedKey] =
        Seq(selfDeleter, finReader, tapRunner, starAgent).map(k => k.label -> k).toMap

    // ------------------------------------------------------------ harness

    private var saved: DatrisEnvironment = _
    private var savedPort: Int = 0
    private var fake: FakePendingActionCollection = _
    private var server: HttpServer = _
    private var db: InMemoryUserDb = _
    private val audit = new ConcurrentLinkedQueue[AuditEntry]()
    private val deleted = new ConcurrentLinkedQueue[String]()
    private val handled = new ConcurrentLinkedQueue[String]()
    private val replays = new ConcurrentLinkedQueue[String]()
    @volatile private var lastIdentity: Option[ResolvedKey] = None
    @volatile private var lastOwnerLabel: Option[String] = None
    @volatile private var check: jakarta.servlet.http.HttpServletRequest => Option[(Int, String)] = (_: jakarta.servlet.http.HttpServletRequest) => None

    private def entity(e: org.springframework.http.ResponseEntity[String]): (Int, String) = (e.getStatusCode.value, e.getBody)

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

    @volatile private var keys: Map[String, ResolvedKey] = Map.empty

    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        savedPort = PolicyReplay.port
        ScopeDenialFixtures.install(approveEnv)
        fake = new FakePendingActionCollection
        PendingActionIO.dbOverride = new MongoDBUtil(fake.database)
        PolicyInterceptor.store = PolicyInterceptor.MongoStore
        db = new InMemoryUserDb
        (users ++ Seq(pia, oona)).foreach(db.put)
        UserStore.dbOverride = db
        APIKeyValidator.invalidateCache()
        keys = liveKeys ++ extraKeys
        APIKeyValidator.resolveByLabelOverride = (l: String) => keys.get(l)
        audit.clear()
        deleted.clear()
        handled.clear()
        replays.clear()
        lastIdentity = None
        lastOwnerLabel = None
        check = _ => None
        AuditLog.sinkOverride = (e: AuditEntry) => { audit.add(e); () }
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

    private def handlerOf(bean: AnyRef, name: String) =
        new org.springframework.web.method.HandlerMethod(bean, bean.getClass.getMethods.find(_.getName == name).get)

    private def handle(ex: HttpExchange): (Int, String) = {
        val h = ex.getRequestHeaders
        val headers = Seq("x-api-key" -> UiValue) ++
            Seq(AuditActor.HeaderOnBehalfOf, PolicyReplay.HeaderApproval).flatMap(n => Option(h.getFirst(n)).map(n -> _))
        val body = Option(new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)).filter(_.nonEmpty)
        seedKey(UiValue, uiLegacy)
        val (r, _) = call(ex.getRequestMethod, ex.getRequestURI.getRawPath, Option(ex.getRequestURI.getRawQuery), body, headers)
        val resp = new Resp
        val path = ex.getRequestURI.getRawPath
        val hm = (ex.getRequestMethod, path) match {
            case ("DELETE", DeletePath) => handlerOf(new PipelineAPIController, "deletePipeline")
            case _ => handler
        }
        if (!new TenantInterceptor().preHandle(r, resp.response, null)) return (resp.status, resp.body)
        lastIdentity = ai.datris.auth.ResolvedKeyAccess.fromRequest(r)
        lastOwnerLabel = ai.datris.auth.ResolvedKeyAccess.keyLabel(r)
        if (!new CapabilityInterceptor().preHandle(r, resp.response, hm)) return (resp.status, resp.body)
        if (!new PolicyInterceptor().preHandle(r, resp.response, hm)) return (resp.status, resp.body)
        if (!new RoleEnforcementInterceptor().preHandle(r, resp.response, hm)) return (resp.status, resp.body)
        val auditI = new AuditInterceptor()
        auditI.preHandle(r, resp.response, hm)
        val answer =
            if (ex.getRequestMethod == "DELETE" && path == DeletePath) {
                val name = Option(r.getParameter("pipeline")).getOrElse("")
                pipelines.get(name) match {
                    case None => (404, "{\"error\":\"no pipeline " + name + "\"}")
                    case Some(cfg) =>
                        PipelineAPIController.deleteRefusal(r, cfg, fullDelete) match {
                            case Some(refusal) => (refusal.getStatusCode.value, refusal.getBody)
                            case None =>
                                deleted.add(name)
                                (200, PipelineAPIController.deleteResponseBody(Nil, None))
                        }
                }
            } else
                check(r).getOrElse {
                    handled.add(ex.getRequestMethod + " " + path)
                    (200, "{\"status\":\"ok\"}")
                }
        resp.status = answer._1
        auditI.afterCompletion(r, resp.response, hm, null)
        answer
    }

    // ------------------------------------------------------------ approvals

    private def pending(id: String, actor: AuditActorInfo, method: String, path: String, query: Option[String], body: Option[String], action: String) = {
        val now = Instant.now()
        PendingAction(
            id = id,
            action = action,
            resourceType = Some(action.takeWhile(_ != ':')),
            resourceName = None,
            resourceVersion = None,
            actor = actor,
            reason = Some("cleanup"),
            agentSession = None,
            method = method,
            path = path,
            query = query,
            contentType = body.map(_ => "application/json"),
            body = body,
            bodyHash = "h-" + id,
            createdAt = now,
            expiresAt = now.plus(1, ChronoUnit.HOURS),
            state = PendingAction.Pending,
            hashVersion = Some(PendingAction.CurrentHashVersion)
        )
    }

    private def queueDelete(id: String, actor: AuditActorInfo, pipeline: String): Unit =
        PendingActionIO.insert(pending(id, actor, "DELETE", DeletePath, Some(deleteQuery(pipeline)), None, "pipeline:delete"))

    private def nameOf(method: String, path: String, body: Option[String]): Option[String] =
        ai.datris.policy.PolicyGate.resourceName(call(method, path, None, body)._1)

    private def queueRequest(id: String, actor: AuditActorInfo, method: String, path: String, body: String, action: String): Unit =
        PendingActionIO.insert(pending(id, actor, method, path, None, Some(body), action).copy(resourceName = nameOf(method, path, Some(body))))

    private def decide(
        env: DatrisEnvironment,
        approver: User
    )(f: jakarta.servlet.http.HttpServletRequest => org.springframework.http.ResponseEntity[String]) = {
        ScopeDenialFixtures.install(env)
        val (req, _) = ScopeDenialFixtures.request(null, "POST", "/api/v1/approvals/x/approve")
        UserContext.set(approver)
        try f(req)
        finally { UserContext.clear(); ScopeDenialFixtures.install(approveEnv) }
    }

    /** Approve with API keys on: the server's real setting, so the up-front check can fire. */
    private def approveKeysOn(approver: User, id: String) = decide(serverEnv, approver)(r => new ApprovalsAPIController().approve(id, r))

    /** Approve with API keys off around `approve` (the replay still runs with keys on). */
    private def approveAs(approver: User, id: String) = decide(approveEnv, approver)(r => new ApprovalsAPIController().approve(id, r))

    private def record(id: String) = fake.doc(id).getOrElse(fail("no record " + id))

    private def assertFailed(id: String, res: org.springframework.http.ResponseEntity[String], statuses: Int*): Unit = {
        assert(res.getStatusCode.value == 502, s"${res.getStatusCode} ${res.getBody}")
        val d = record(id)
        assert(d.getString("state") == PendingAction.Failed, d.toJson)
        assert(statuses.contains(d.getInteger("resultStatus").intValue), d.toJson)
    }

    private def assertRan(id: String, res: org.springframework.http.ResponseEntity[String]): Unit = {
        assert(res.getStatusCode.value == 200, res.getBody)
        assert(record(id).getString("state") == PendingAction.Executed, record(id).toJson)
    }

    private val RefusalMessage =
        "This request was made with an agent's API key. A user who is not limited to specific catalogs must approve it. It is still pending."

    /** The replay-side refusal's message (lead ruling, review follow-up:
      * the approval ends failed there, so it does not say "still pending"). */
    private val ReplayRefusalMessage =
        "This request was made with an agent's API key. A user who is not limited to specific catalogs must approve it. This approval was not carried out; ask the agent to request it again."

    private def json(s: String): JsonObject = JsonParser.parseString(s).getAsJsonObject

    private def approvalRows(id: String): List[AuditEntry] =
        audit.asScala.toList.filter(e => e.category == "approval" && e.resourceName.contains(id))

    /** Acceptance bullet 1, every part: 403 `approver_restricted`, still
      * pending with no decidedBy and no replayTokenHash, nothing sent to the
      * stand-in, one audit row approval/approve/denied (and no other
      * approval row). */
    private def assertRefusedUpFront(id: String, res: org.springframework.http.ResponseEntity[String], requester: String): Unit = {
        assert(res.getStatusCode.value == 403, s"${res.getStatusCode} ${res.getBody}")
        val body = json(res.getBody)
        assert(body.has("errorKind") && body.get("errorKind").getAsString == "approver_restricted", res.getBody)
        assert(body.has("error") && body.get("error").getAsString == RefusalMessage, res.getBody)
        val d = record(id)
        assert(d.getString("state") == PendingAction.Pending, d.toJson)
        assert(!d.containsKey("decidedBy") || d.get("decidedBy") == null, "decidedBy is not set: " + d.toJson)
        assert(!d.containsKey("replayTokenHash") || d.get("replayTokenHash") == null, "no replay token: " + d.toJson)
        assert(!d.containsKey("decidedAt") || d.get("decidedAt") == null, d.toJson)
        assert(replays.isEmpty, "the stand-in received " + replays)
        assert(deleted.isEmpty && handled.isEmpty && lastIdentity.isEmpty)
        val rows = approvalRows(id)
        assert(rows.size == 1, "one approval audit row: " + rows)
        val row = rows.head
        assert(row.action == "approve" && row.outcome == "denied" && row.httpStatus.contains(403), row.toString)
        val md = row.metadata.getOrElse(fail("no metadata: " + row))
        assert(md.has("errorKind") && md.get("errorKind").getAsString == "approver_restricted", md.toString)
        assert(md.has("policyAction") && md.get("policyAction").getAsString == "pipeline:delete", md.toString)
        assert(md.get("originalActor").getAsString == requester, md.toString)
        assert(md.has("originalActorType"), "the approve row's metadata plus errorKind: " + md)
        assert(!audit.asScala.exists(e => e.metadata.exists(_.has("approvalId"))), "no replay row for a refused approval: " + audit)
    }

    // ================================================================ Acceptance 1

    test(
        "Acceptance 1: a restricted user approving a request made with an agent's API key gets 403 approver_restricted; it stays pending, nothing runs, one denied audit row"
    ) {
        queueDelete("pa_ref_ops", keyActor(opsAgent), "sales_orders")
        assertRefusedUpFront("pa_ref_ops", approveKeysOn(olga, "pa_ref_ops"), "ops-agent")
    }

    test("Acceptance 1 (story seam): the refusal body is TenantInterceptor.ApproverRestrictedBody and the kind ApproverRestrictedErrorKind") {
        val (kind, body) = approverRestrictedConstants()
        assert(kind == "approver_restricted")
        assert(json(body).get("errorKind").getAsString == "approver_restricted" && json(body).get("error").getAsString == RefusalMessage, body)
        queueDelete("pa_ref_body", keyActor(opsAgent), "sales_orders")
        val res = approveKeysOn(olga, "pa_ref_body")
        assert(res.getStatusCode.value == 403 && json(res.getBody) == json(body), res.getBody)
    }

    /** `TenantInterceptor.ApproverRestrictedErrorKind` / `ApproverRestrictedBody`, read reflectively. */
    private def approverRestrictedConstants(): (String, String) = {
        val module = TenantInterceptor
        def read(name: String): String =
            try module.getClass.getMethod(name).invoke(module).asInstanceOf[String]
            catch {
                case _: NoSuchMethodException => fail("TenantInterceptor." + name + " does not exist (story Files: add it beside RequesterKeyInvalidBody)")
            }
        (read("ApproverRestrictedErrorKind"), read("ApproverRestrictedBody"))
    }

    test("Acceptance 1: a second approve by the same restricted user is refused the same way and the approval is still pending") {
        queueDelete("pa_ref_twice", keyActor(opsAgent), "sales_orders")
        assert(approveKeysOn(olga, "pa_ref_twice").getStatusCode.value == 403)
        audit.clear()
        assertRefusedUpFront("pa_ref_twice", approveKeysOn(olga, "pa_ref_twice"), "ops-agent")
    }

    // ================================================================ Acceptance 2

    test("Acceptance 2: the same for a full-access key with no metadata (legacy) and a stored *:* key (D2: refuse)") {
        queueDelete("pa_ref_old", keyActor(oldAgent), "sales_orders")
        assertRefusedUpFront("pa_ref_old", approveKeysOn(olga, "pa_ref_old"), "old-agent")
        audit.clear()
        queueDelete("pa_ref_star", keyActor(starAgent), "sales_orders")
        assertRefusedUpFront("pa_ref_star", approveKeysOn(olga, "pa_ref_star"), "star-agent")
    }

    test("Acceptance 2: the same for a key limited to what it created acting on its own pipeline in the approver's catalog") {
        queueDelete("pa_ref_self", keyActor(selfDeleter), "self_sales")
        assertRefusedUpFront("pa_ref_self", approveKeysOn(olga, "pa_ref_self"), "self-deleter")
    }

    private val salesTap = TapConfig(name = "sales_feed", description = "d", targetPipeline = "sales_orders", catalog = "Sales", createdByKeyLabel = "someone")

    private def tapCheck: jakarta.servlet.http.HttpServletRequest => Option[(Int, String)] = r =>
        TapAPIController.scopeRefusal(r, salesTap, "run").orElse(TapAPIController.targetPipelineRefusal(r, salesTap, pipelines.apply)).map(entity)

    test("Acceptance 2: the same for a tap run by a key with no pipeline capability") {
        check = tapCheck
        queueRequest("pa_ref_tap", keyActor(tapRunner), "POST", "/api/v1/tap/run", "{\"name\":\"sales_feed\",\"mode\":\"run\"}", "tap:run")
        val res = approveKeysOn(olga, "pa_ref_tap")
        assert(res.getStatusCode.value == 403, res.getBody)
        assert(json(res.getBody).get("errorKind").getAsString == "approver_restricted", res.getBody)
        val d = record("pa_ref_tap")
        assert(d.getString("state") == PendingAction.Pending && !d.containsKey("decidedBy") && !d.containsKey("replayTokenHash"), d.toJson)
        assert(replays.isEmpty && handled.isEmpty)
        val rows = approvalRows("pa_ref_tap")
        assert(rows.size == 1 && rows.head.outcome == "denied" && rows.head.httpStatus.contains(403), rows.toString)
    }

    test("Acceptance 2: the same when the requesting key was revoked (403 pending, not 401: the refusal answers before the requester is looked at)") {
        keys = keys - "ops-agent"
        queueDelete("pa_ref_gone", keyActor(opsAgent), "sales_orders")
        assertRefusedUpFront("pa_ref_gone", approveKeysOn(olga, "pa_ref_gone"), "ops-agent")
        // replaced under the same name: also refused up front
        keys = keys + ("ops-agent" -> opsAgent.copy(keyId = Some("k_new")))
        audit.clear()
        queueDelete("pa_ref_new", keyActor(opsAgent), "sales_orders")
        assertRefusedUpFront("pa_ref_new", approveKeysOn(olga, "pa_ref_new"), "ops-agent")
    }

    test("Acceptance 2: another restricted approver (pia) and a restricted approver whose catalogs cover nothing of the request are refused the same way") {
        queueDelete("pa_ref_pia", keyActor(salesDeleter), "sales_orders")
        assertRefusedUpFront("pa_ref_pia", approveKeysOn(pia, "pa_ref_pia"), "sales-deleter")
        audit.clear()
        queueDelete("pa_ref_fin", keyActor(opsAgent), "fin_ledger")
        assertRefusedUpFront("pa_ref_fin", approveKeysOn(olga, "pa_ref_fin"), "ops-agent")
    }

    // ================================================================ Acceptance 3

    test("Acceptance 3: after the refusal an unrestricted editor approves: it runs with the requesting key's identity and owner label") {
        queueDelete("pa_then_ed", keyActor(opsAgent), "sales_orders")
        assert(approveKeysOn(olga, "pa_then_ed").getStatusCode.value == 403)
        assertRan("pa_then_ed", approveAs(ed, "pa_then_ed"))
        assert(record("pa_then_ed").getString("decidedBy") == "ed", record("pa_then_ed").toJson)
        assert(deleted.asScala.toList == List("sales_orders"))
        assert(lastIdentity.contains(opsAgent), String.valueOf(lastIdentity))
        assert(lastOwnerLabel.contains("ops-agent"), String.valueOf(lastOwnerLabel))
    }

    test("Acceptance 3: after the refusal an admin approves: the key limited to what it created deletes its own pipeline with its own identity") {
        queueDelete("pa_then_root", keyActor(selfDeleter), "self_sales")
        assert(approveKeysOn(olga, "pa_then_root").getStatusCode.value == 403)
        assertRan("pa_then_root", approveAs(root, "pa_then_root"))
        assert(deleted.asScala.toList == List("self_sales"))
        assert(lastIdentity.contains(selfDeleter) && lastOwnerLabel.contains("self-deleter"), lastIdentity + " " + lastOwnerLabel)
    }

    test("Acceptance 3: after the refusal an unrestricted editor approves the tap run: it runs with the tap runner key's identity") {
        check = tapCheck
        queueRequest("pa_then_tap", keyActor(tapRunner), "POST", "/api/v1/tap/run", "{\"name\":\"sales_feed\",\"mode\":\"run\"}", "tap:run")
        assert(approveKeysOn(olga, "pa_then_tap").getStatusCode.value == 403)
        assertRan("pa_then_tap", approveAs(ed, "pa_then_tap"))
        assert(handled.asScala.toList == List("POST /api/v1/tap/run"))
        assert(lastIdentity.contains(tapRunner) && lastOwnerLabel.contains("tap-runner"), lastIdentity + " " + lastOwnerLabel)
    }

    test(
        "Acceptance 3 (Backward compat): a key the approver's grants would have let through now ends failed with the key's own refusal when an admin approves"
    ) {
        ScopeDenialFixtures.install(serverEnv)
        val direct =
            try {
                val (r, _) = ScopeDenialFixtures.request(finReader, "DELETE", DeletePath)
                PipelineAPIController.deleteRefusal(r, pipelines("sales_orders"), fullDelete).map(entity)
            } finally ScopeDenialFixtures.install(approveEnv)
        assert(direct.isDefined, "a direct call by fin-reader on a Sales pipeline is refused")
        queueDelete("pa_then_fr", keyActor(finReader), "sales_orders")
        assert(approveKeysOn(olga, "pa_then_fr").getStatusCode.value == 403)
        val res = approveAs(root, "pa_then_fr")
        assertFailed("pa_then_fr", res, direct.get._1)
        assert(record("pa_then_fr").getString("resultBody") == direct.get._2)
        assert(deleted.isEmpty)
    }

    test("Acceptance 3 (Backward compat): a revoked requesting key, refused 403 for the restricted user, ends failed 401 when an unrestricted user approves") {
        keys = keys - "ops-agent"
        queueDelete("pa_then_gone", keyActor(opsAgent), "sales_orders")
        assert(approveKeysOn(olga, "pa_then_gone").getStatusCode.value == 403)
        assertFailed("pa_then_gone", approveAs(ed, "pa_then_gone"), 401)
        assert(record("pa_then_gone").getString("resultBody") == TenantInterceptor.RequesterKeyInvalidBody)
    }

    // ================================================================ Acceptance 4 (replay side, through approve)

    test(
        "Acceptance 4: with the up-front check not firing (API keys off around approve), the replay refuses a key request approved by a restricted user: failed 403, nothing ran, token unused"
    ) {
        queueDelete("pa_replay_side", keyActor(opsAgent), "sales_orders")
        val res = approveAs(olga, "pa_replay_side")
        assertFailed("pa_replay_side", res, 403)
        val d = record("pa_replay_side")
        val body = json(d.getString("resultBody"))
        assert(body.get("errorKind").getAsString == "approver_restricted", d.toJson)
        assert(body.get("error").getAsString == ReplayRefusalMessage, d.toJson)
        assert(deleted.isEmpty && lastIdentity.isEmpty, "nothing ran: " + lastIdentity)
        assert(!d.containsKey("replayConsumedAt"), "the token was not used: " + d.toJson)
        // the existing replay-refused denial: approval id and requester
        val denied = audit.asScala.toList.filter(e => e.category == "security" && e.action == "denied")
        assert(denied.size == 1, audit.toString)
        val md = denied.head.metadata.get
        assert(md.get("approvalId").getAsString == "pa_replay_side" && md.get("originalActor").getAsString == "ops-agent", md.toString)
    }

    // ================================================================ Acceptance 5 (D1: the chat fold)

    /** `TenantInterceptor.heldToRequester(approverIdentity(ui, approver),
      * onBehalfOfIdentity(ui, requester))` for a restricted approver, written
      * out field by field (both are `private[config]`; the config-side
      * equality is pinned in RestrictedApproverReplaySideSpec). */
    private def folded(approver: User, requester: User): ResolvedKey = {
        val approverSide = TenantInterceptor.onBehalfOfIdentity(uiLegacy, approver)
        val requesterSide = TenantInterceptor.onBehalfOfIdentity(uiLegacy, requester)
        if (requesterSide.isFullAccess) approverSide.copy(restrictedSession = true)
        else
            approverSide.copy(
                capabilities = approverSide.capabilities.filter(c => requesterSide.grants(c.resource, c.action, c.scope)),
                isLegacyFullAccess = false,
                restrictedSession = true
            )
    }

    test("Acceptance 5: a restricted user approving a viewer's chat request beyond the viewer's access: the approval ends failed and nothing changes") {
        queueDelete("pa_fold_vic", chatActor(vic), "sales_orders")
        val res = approveAs(olga, "pa_fold_vic")
        assertFailed("pa_fold_vic", res, 403, 404)
        assert(deleted.isEmpty, "a viewer's chat deleted a pipeline through a restricted approver")
    }

    test("Acceptance 5: the replay identity of another user's chat approved by a restricted user equals heldToRequester(approver, requester)") {
        // pia (owns Finance, views Sales) approves olga's (owns Sales) chat: held to Sales view
        queueDelete("pa_fold_pia", chatActor(olga), "sales_orders")
        val res = approveAs(pia, "pa_fold_pia")
        assert(lastIdentity.contains(folded(pia, olga)), String.valueOf(lastIdentity))
        assert(lastIdentity.exists(_.restrictedSession) && lastIdentity.exists(_.label == "session:pia"), String.valueOf(lastIdentity))
        // re-derivation of ApprovalReplayRestrictedApproverSpec L424: the delete is refused (now at the gate)
        assertFailed("pa_fold_pia", res, 403, 404)
        assert(deleted.isEmpty)
    }

    test(
        "Acceptance 5 (review follow-up): a folded chat replay passes the route gate and is stopped by the controller's catalog check: failed 404, nothing deleted"
    ) {
        // ed (unrestricted editor) asks for a Finance delete; olga (owns Sales) approves
        queueDelete("pa_fold_ed_fin", chatActor(ed), "fin_ledger")
        val res = approveAs(olga, "pa_fold_ed_fin")
        assertFailed("pa_fold_ed_fin", res, 404)
        assert(
            record("pa_fold_ed_fin").getString("resultBody") == PipelineAPIController.pipelineNotFound("fin_ledger").getBody,
            record("pa_fold_ed_fin").toJson
        )
        assert(deleted.isEmpty, "a Sales-only approver had a Finance pipeline deleted")
        assert(lastIdentity.contains(folded(olga, ed)), String.valueOf(lastIdentity))
    }

    test("Acceptance 5 (passes today and after): inside both users' access the chat request runs, owned by session:<approver>") {
        queueDelete("pa_fold_ed", chatActor(ed), "sales_orders")
        assertRan("pa_fold_ed", approveAs(olga, "pa_fold_ed"))
        assert(deleted.asScala.toList == List("sales_orders"))
        assert(lastIdentity.contains(folded(olga, ed)), String.valueOf(lastIdentity))
        assert(lastOwnerLabel.contains("session:olga"), String.valueOf(lastOwnerLabel))
        // re-derivation of ApprovalReplayRestrictedApproverSpec L370: oona (owns Sales) approving olga's (owns Sales) chat runs
        deleted.clear()
        queueDelete("pa_fold_oona", chatActor(olga), "sales_orders")
        assertRan("pa_fold_oona", approveAs(oona, "pa_fold_oona"))
        assert(deleted.asScala.toList == List("sales_orders"))
        assert(lastIdentity.contains(folded(oona, olga)) && lastOwnerLabel.contains("session:oona"), lastIdentity + " " + lastOwnerLabel)
    }

    // ================================================================ Acceptance 6: unchanged (passes today and after)

    test("passes today and after: a restricted user approving their own chat's request runs with their own identity, owned by them") {
        queueDelete("pa_pin_own", chatActor(olga), "sales_orders")
        assertRan("pa_pin_own", approveAs(olga, "pa_pin_own"))
        assert(deleted.asScala.toList == List("sales_orders"))
        assert(lastIdentity.contains(TenantInterceptor.onBehalfOfIdentity(uiLegacy, olga)), String.valueOf(lastIdentity))
        assert(lastOwnerLabel.contains("session:olga"))
    }

    test("passes today and after: a restricted user approving an admin's chat request runs, owned by the approver") {
        queueDelete("pa_pin_root_chat", chatActor(root), "sales_orders")
        assertRan("pa_pin_root_chat", approveAs(olga, "pa_pin_root_chat"))
        assert(deleted.asScala.toList == List("sales_orders"))
        assert(lastOwnerLabel.contains("session:olga"))
    }

    test("passes today and after: a request made under the platform's own ui key, approved by a restricted user, runs with the approver's identity") {
        keys = keys + ("ui" -> uiLegacy)
        queueDelete("pa_pin_ui", keyActor(uiLegacy), "sales_orders")
        assertRan("pa_pin_ui", approveAs(olga, "pa_pin_ui"))
        assert(lastIdentity.contains(TenantInterceptor.onBehalfOfIdentity(uiLegacy, olga)), String.valueOf(lastIdentity))
    }

    test("passes today and after: a restricted user rejecting an agent key's request (keys on): 200 rejected, nothing replayed") {
        queueDelete("pa_pin_rej", keyActor(opsAgent), "sales_orders")
        val res = decide(serverEnv, olga)(r => new ApprovalsAPIController().reject("pa_pin_rej", "{\"note\":\"no\"}", r))
        assert(res.getStatusCode.value == 200, res.getBody)
        assert(record("pa_pin_rej").getString("state") == PendingAction.Rejected && record("pa_pin_rej").getString("decidedBy") == "olga")
        assert(replays.isEmpty && deleted.isEmpty)
    }

    test("passes today and after: approving the same approval twice answers 409 the second time and replays once") {
        queueDelete("pa_pin_twice", keyActor(opsAgent), "sales_orders")
        assertRan("pa_pin_twice", approveAs(ed, "pa_pin_twice"))
        val again = approveAs(ed, "pa_pin_twice")
        assert(again.getStatusCode.value == 409, again.getBody)
        // a restricted user approving the decided approval also gets 409, not 403
        val third = approveKeysOn(olga, "pa_pin_twice")
        assert(third.getStatusCode.value == 409, third.getBody)
        assert(replays.size == 1 && deleted.asScala.toList == List("sales_orders"), replays.toString)
    }

    test("passes today and after: every unrestricted approver (editor, admin, admin flagged restricted) runs a key's request with the key's identity") {
        for (approver <- Seq(ed, root, rootFlagged)) {
            val id = "pa_pin_by_" + approver.username
            queueDelete(id, keyActor(salesDeleter), "sales_orders")
            assertRan(id, approveAs(approver, id))
            assert(lastIdentity.contains(salesDeleter), approver.username + ": " + lastIdentity)
        }
    }

    test("passes today and after: a chat whose user was deleted, approved by a restricted user, ends failed 401") {
        queueDelete("pa_pin_chat_gone", chatActor(vic), "sales_orders")
        db.rows.remove("vic")
        assertFailed("pa_pin_chat_gone", approveAs(olga, "pa_pin_chat_gone"), 401)
        assert(record("pa_pin_chat_gone").getString("resultBody") == TenantInterceptor.RequesterUserGoneBody)
        assert(deleted.isEmpty)
    }
}
