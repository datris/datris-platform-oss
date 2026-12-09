package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditActorInfo, AuditEntry, AuditLog, AuditLogReadFake}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.config.ChatAuthorityFixtures.{seedKey, uiLegacy, UiValue}
import ai.datris.config.ReplayScopeFixtures._
import ai.datris.config.{AuditInterceptor, CapabilityInterceptor, PolicyInterceptor, RoleEnforcementInterceptor, TenantInterceptor}
import ai.datris.model.{Capability, DatrisEnvironment, PipelineConfig, ResolvedKey, TapConfig, TenantContext, User, UserContext}
import ai.datris.policy.{AgentPolicy, FakePendingActionCollection, PendingAction, PendingActionIO, PolicyGate, PolicyIO, PolicyMode, PolicyReplay}
import ai.datris.util.InMemoryUserDb.grants
import ai.datris.util.{APIKeyValidator, InMemoryUserDb, MongoDBUtil, PipelineDeletePlan, UserStore}
import com.google.gson.{JsonObject, JsonParser}
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.JavaConverters._

/** Story: audit rows of an approved request say who asked, who approved and
  * whose access ran (plans/stories/approval-replay-audit-actor.md). Owner
  * ruling 2026-12-08: every decision as recommended (D1 `actor` stays the
  * approver and an `approval` block is added; D2 one actor shape for refusal
  * rows during a replay; D3 CSV columns appended; D4 `approval` on the
  * queued row too; D5 UI rows, no new filter controls).
  *
  * End to end as ApprovalReplayRequesterScopeSpec and
  * RestrictedApproverRefusalSpec: the request is queued through the real
  * `TenantInterceptor`, `CapabilityInterceptor` and `PolicyInterceptor` (or
  * inserted into [[FakePendingActionCollection]] behind
  * `PendingActionIO.dbOverride`), decided through
  * `ApprovalsAPIController.approve` / `reject`, and `PolicyReplay.execute`
  * sends the replay to a loopback stand-in that runs the real
  * `TenantInterceptor`, `CapabilityInterceptor`, `PolicyInterceptor`,
  * `RoleEnforcementInterceptor` and `AuditInterceptor`, then the real
  * controller code (pipeline delete check, tap owner change over an
  * in-memory `TapOwnerChangeIO`, generate-schema over in-memory deps; no
  * model call). Every audit entry is captured through `AuditLog.sinkOverride`.
  *
  * The new field is read from [[AuditEntry.toJson]] (`approval`), the form
  * that goes to Mongo, the `ai.datris.audit` log line and the API, so this
  * spec compiles before `AuditApprovalInfo` exists. Shape (story, Row shape):
  * `approval: {id, requestedBy: {type, label, keyLabel?, keyId?, username?},
  * approvedBy?, ranAs?, access?}`, `access` one of `requester`,
  * `approver-held-to-requester`, `approver`.
  *
  * The `approvalId=` chain test reads through the real
  * `AuditLogAPIController.list` over [[AuditLogReadFake]] (seam
  * `AuditLogIO.dbOverride`, named there). */
class AuditApprovalRowSpec extends AnyFunSuite with BeforeAndAfterEach with ai.datris.testsupport.GlobalStateFixture {

    // ------------------------------------------------------------ people and keys

    private val root: User = ai.datris.config.ChatAuthorityFixtures.root
    private val ed: User = ai.datris.config.ChatAuthorityFixtures.ed
    private val vic: User = ai.datris.config.ChatAuthorityFixtures.vic

    /** Restricted editor: owns Finance, views Sales. */
    private val pia: User =
        User("pia", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Finance" -> "own", "Sales" -> "view"))

    private def key(label: String, caps: String*): ResolvedKey =
        ResolvedKey(None, label, Capability.parseList(caps), isLegacyFullAccess = false, keyId = Some("k_" + label))

    /** A stored `*:*` key (full access with metadata). */
    private val starAgent = key("star-agent", "*:*")

    /** New tap owner for the owner-change replay. */
    private val builder = key("builder", "pipeline:read", "tap:read:owner=self", "tap:create", "tap:update:owner=self", "tap:run:owner=self")

    private val SalesDeleterValue = "test-sales-deleter-value"

    // ------------------------------------------------------------ harness

    private var saved: DatrisEnvironment = _
    private var savedPort: Int = 0
    private var fake: FakePendingActionCollection = _
    private var server: HttpServer = _
    private var db: InMemoryUserDb = _
    private val audit = new ConcurrentLinkedQueue[AuditEntry]()
    private val deleted = new ConcurrentLinkedQueue[String]()
    private val handled = new ConcurrentLinkedQueue[String]()
    private val ownerWrites = new ConcurrentLinkedQueue[TapConfig]()
    @volatile private var keys: Map[String, ResolvedKey] = Map.empty
    @volatile private var keyStoreDown = false
    @volatile private var approvalStoreDown = false

    /** The last replay the stand-in received: method, raw path, raw query, body, headers. */
    @volatile private var lastReplay: Option[(String, String, Option[String], Option[String], Seq[(String, String)])] = None

    /** User sign-in on (the default) or off, for the approve call and the replay. */
    @volatile private var signIn = true

    /** API keys on (the default) or off for the replay. */
    @volatile private var replayKeys = true

    private def baseEnv: DatrisEnvironment =
        InMemoryUserDb.env(useAuditLog = true).copy(useAgentPolicy = true, pendingActionTableName = "test-pending-action", useUserAuth = signIn)

    /** What the approve call runs under: keys off (PolicyReplay reads no secret store). */
    private def approveEnv: DatrisEnvironment = baseEnv.copy(useApiKeys = false)

    /** What the replay is judged under. */
    private def serverEnv: DatrisEnvironment = baseEnv.copy(useApiKeys = replayKeys)

    /** Keys on: queueing an agent's request, and the up-front restricted-approver refusal. */
    private def keysOnEnv: DatrisEnvironment = baseEnv.copy(useApiKeys = true)

    private val pipelines: Map[String, PipelineConfig] = Seq(
        PipelineConfig(name = "fin_ledger", catalog = "Finance", createdByKeyLabel = "someone"),
        PipelineConfig(name = "sales_orders", catalog = "Sales", createdByKeyLabel = "someone"),
        PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:root")
    ).map(p => p.name -> p).toMap

    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        savedPort = PolicyReplay.port
        signIn = true
        replayKeys = true
        ScopeDenialFixtures.install(approveEnv)
        fake = new FakePendingActionCollection
        PendingActionIO.dbOverride = new MongoDBUtil(fake.database)
        PolicyInterceptor.store = PolicyInterceptor.MongoStore
        db = new InMemoryUserDb
        (users ++ Seq(pia)).foreach(db.put)
        UserStore.dbOverride = db
        APIKeyValidator.invalidateCache()
        keys = liveKeys ++ Seq(starAgent, builder).map(k => k.label -> k)
        keyStoreDown = false
        approvalStoreDown = false
        APIKeyValidator.resolveByLabelOverride = (l: String) => {
            if (keyStoreDown) throw new IllegalStateException("key store unavailable")
            keys.get(l)
        }
        audit.clear()
        deleted.clear()
        handled.clear()
        ownerWrites.clear()
        lastReplay = None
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
        PolicyIO.currentOverride = null
        PolicyInterceptor.store = PolicyInterceptor.MongoStore
        APIKeyValidator.resolveByLabelOverride = null
        AuditLog.sinkOverride = null
        AuditLogReadFake.uninstall()
        PendingActionIO.dbOverride = null
        UserStore.dbOverride = null
        UserContext.clear()
        APIKeyValidator.invalidateCache()
        ScopeDenialFixtures.install(saved)
        TenantContext.clear()
    }

    // ------------------------------------------------------------ the stand-in server

    private def standIn(ex: HttpExchange): Unit = {
        val h = ex.getRequestHeaders
        val headers = Seq(AuditActor.HeaderOnBehalfOf, PolicyReplay.HeaderApproval).flatMap(n => Option(h.getFirst(n)).map(n -> _))
        val body = Option(new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)).filter(_.nonEmpty)
        val method = ex.getRequestMethod
        val path = ex.getRequestURI.getRawPath
        val query = Option(ex.getRequestURI.getRawQuery)
        lastReplay = Some((method, path, query, body, headers))
        val (status, text) =
            try replayAgain(method, path, query, body, headers)
            catch { case e: Throwable => (500, "stand-in failed: " + e) }
        val out = text.getBytes(StandardCharsets.UTF_8)
        ex.sendResponseHeaders(status, out.length.toLong)
        ex.getResponseBody.write(out)
        ex.close()
    }

    /** One request as the platform's carrier presents it, through the whole chain. */
    private def replayAgain(method: String, path: String, query: Option[String], body: Option[String], headers: Seq[(String, String)]): (Int, String) =
        try {
            ScopeDenialFixtures.install(serverEnv)
            handle(method, path, query, body, Seq("x-api-key" -> UiValue) ++ headers)
        } finally { ScopeDenialFixtures.install(approveEnv); TenantContext.clear() }

    private def handlerOf(bean: AnyRef, name: String) =
        new org.springframework.web.method.HandlerMethod(bean, bean.getClass.getMethods.find(_.getName == name).get)

    private val SecretPath = "/api/v1/secrets/tap-cred"
    private val OwnerPath = "/api/v1/tap/owner"
    private val SchemaPath = "/api/v1/config/generate-schema"

    private def route(method: String, path: String): (org.springframework.web.method.HandlerMethod, Map[String, String]) =
        (method, path) match {
            case ("DELETE", DeletePath) => (handlerOf(new PipelineAPIController, "deletePipeline"), Map.empty)
            case ("PUT", SecretPath) => (handlerOf(new SecretsAPIController, "putSecret"), Map("name" -> "tap-cred"))
            case ("POST", OwnerPath) => (handlerOf(new TapAPIController, "changeTapOwner"), Map.empty)
            case ("POST", SchemaPath) => (handlerOf(new ConfigAPIController, "generateSchema"), Map.empty)
            case _ => (handler, Map.empty)
        }

    private val storedTap =
        TapConfig(name = "orders-feed", description = "orders", targetPipeline = "sales-orders", catalog = "Sales", createdByKeyLabel = "old-builder")

    private def ownerIO: TapAPIController.TapOwnerChangeIO = TapAPIController.TapOwnerChangeIO(
        readTap = n => if (n == storedTap.name) storedTap else null,
        write = t => { ownerWrites.add(t); () },
        findUser = n => (users ++ Seq(pia)).find(_.username == UserStore.normalize(n)),
        keyByLabel = l => keys.get(l),
        readPipeline = n => pipelines.get(n).orNull,
        secretOwner = _ => None,
        writeVersioned = (t, _, _) => t
    )

    private object schemaDeps extends ConfigAPIController.GenerateSchemaDeps {
        override def pipelines(): Seq[PipelineConfig] = Nil
        override def generate(schemaType: String, sampleData: String): String = "{\"type\":\"object\"}"
        override def write(bucket: String, key: String, bytes: Array[Byte]): Unit = ()
    }

    private def bodyMap(body: Option[String]): java.util.Map[String, String] = {
        val m = new java.util.LinkedHashMap[String, String]()
        body.foreach(b => JsonParser.parseString(b).getAsJsonObject.entrySet().asScala.foreach(e => m.put(e.getKey, e.getValue.getAsString)))
        m
    }

    private def handle(method: String, path: String, query: Option[String], body: Option[String], headers: Seq[(String, String)]): (Int, String) = {
        seedKey(UiValue, uiLegacy)
        val (r, _) = call(method, path, query, body, headers)
        val resp = new Resp
        val (hm, vars) = route(method, path)
        if (vars.nonEmpty) r.setAttribute(org.springframework.web.servlet.HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, vars.asJava)
        val tenantOk =
            if (!approvalStoreDown) new TenantInterceptor().preHandle(r, resp.response, null)
            else {
                val down = new MemoryStore
                down.failReads = true
                PolicyInterceptor.store = down
                try new TenantInterceptor().preHandle(r, resp.response, null)
                finally PolicyInterceptor.store = PolicyInterceptor.MongoStore
            }
        if (!tenantOk) return (resp.status, resp.body)
        if (!new CapabilityInterceptor().preHandle(r, resp.response, hm)) return (resp.status, resp.body)
        if (!new PolicyInterceptor().preHandle(r, resp.response, hm)) return (resp.status, resp.body)
        if (!new RoleEnforcementInterceptor().preHandle(r, resp.response, hm)) return (resp.status, resp.body)
        val auditI = new AuditInterceptor()
        auditI.preHandle(r, resp.response, hm)
        def entity(e: ResponseEntity[String]): (Int, String) = (e.getStatusCode.value, e.getBody)
        val answer =
            (method, path) match {
                case ("DELETE", DeletePath) =>
                    val name = Option(r.getParameter("pipeline")).getOrElse("")
                    pipelines.get(name) match {
                        case None => (404, "{\"error\":\"no pipeline " + name + "\"}")
                        case Some(cfg) =>
                            PipelineAPIController.deleteRefusal(r, cfg, PipelineDeletePlan.of("true", "true")) match {
                                case Some(refusal) => entity(refusal)
                                case None =>
                                    deleted.add(name)
                                    (200, PipelineAPIController.deleteResponseBody(Nil, None))
                            }
                    }
                case ("POST", OwnerPath) => entity(new TapAPIController().changeTapOwnerWith(bodyMap(body), r, ownerIO))
                case ("POST", SchemaPath) => entity(ConfigAPIController.generateSchemaWith(r, body.orNull, schemaDeps))
                case _ =>
                    handled.add(method + " " + path)
                    (200, "{\"status\":\"ok\"}")
            }
        resp.status = answer._1
        auditI.afterCompletion(r, resp.response, hm, null)
        answer
    }

    // ------------------------------------------------------------ approvals

    private def pending(
        id: String,
        actor: AuditActorInfo,
        method: String,
        path: String,
        query: Option[String],
        body: Option[String],
        action: String,
        resourceName: Option[String] = None
    ): PendingAction = {
        val now = Instant.now()
        PendingAction(
            id = id,
            action = action,
            resourceType = Some(action.takeWhile(_ != ':')),
            resourceName = resourceName,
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
        PolicyGate.resourceName(call(method, path, None, body)._1)

    private def queueRequest(id: String, actor: AuditActorInfo, method: String, path: String, body: String, action: String): Unit =
        PendingActionIO.insert(pending(id, actor, method, path, None, Some(body), action, nameOf(method, path, Some(body))))

    private def decide(env: DatrisEnvironment, approver: Option[User])(f: HttpServletRequest => ResponseEntity[String]): ResponseEntity[String] = {
        ScopeDenialFixtures.install(env)
        val (req, _) = ScopeDenialFixtures.request(null, "POST", "/api/v1/approvals/x/approve")
        approver.foreach(UserContext.set)
        try f(req)
        finally { UserContext.clear(); ScopeDenialFixtures.install(approveEnv) }
    }

    private def approveAs(approver: User, id: String) = decide(approveEnv, Some(approver))(r => new ApprovalsAPIController().approve(id, r))
    private def approveByNobody(id: String) = decide(approveEnv, None)(r => new ApprovalsAPIController().approve(id, r))
    private def approveKeysOn(approver: User, id: String) = decide(keysOnEnv, Some(approver))(r => new ApprovalsAPIController().approve(id, r))
    private def rejectAs(approver: User, id: String) =
        decide(approveEnv, Some(approver))(r => new ApprovalsAPIController().reject(id, "{\"note\":\"no\"}", r))

    private def record(id: String) = fake.doc(id).getOrElse(fail("no record " + id))

    /** Queue a pipeline delete through the real chain the way an agent's call
      * arrives (policy `pipeline:delete` = approve); answers the approval id. */
    private def queueThroughPolicy(headers: Seq[(String, String)], pipeline: String): String = {
        PolicyIO.currentOverride = AgentPolicy(actions = Map("pipeline:delete" -> PolicyMode.Approve))
        ScopeDenialFixtures.install(keysOnEnv)
        try {
            val (r, _) = call("DELETE", DeletePath, Some(deleteQuery(pipeline)), None, headers)
            val resp = new Resp
            val hm = handlerOf(new PipelineAPIController, "deletePipeline")
            assert(new TenantInterceptor().preHandle(r, resp.response, null), resp.body)
            assert(new CapabilityInterceptor().preHandle(r, resp.response, hm), resp.body)
            assert(!new PolicyInterceptor().preHandle(r, resp.response, hm), "the delete was queued, not run")
            assert(resp.status == 202, resp.status + " " + resp.body)
            JsonParser.parseString(resp.body).getAsJsonObject.get("approvalId").getAsString
        } finally { ScopeDenialFixtures.install(approveEnv); TenantContext.clear() }
    }

    private def keyHeaders: Seq[(String, String)] = {
        seedKey(SalesDeleterValue, salesDeleter)
        Seq("x-api-key" -> SalesDeleterValue)
    }

    private def chatHeaders(u: User): Seq[(String, String)] = {
        seedKey(UiValue, uiLegacy)
        Seq("x-api-key" -> UiValue, AuditActor.HeaderOnBehalfOf -> u.username)
    }

    /** A chat's tool call as the MCP server relays it (its session header makes it an agent call). */
    private def chatToolHeaders(u: User): Seq[(String, String)] = chatHeaders(u) :+ (AuditActor.HeaderAgentSession -> "mcp-session-1")

    // ------------------------------------------------------------ rows

    private def rows: List[AuditEntry] = audit.asScala.toList

    private def approvalOf(e: AuditEntry): Option[JsonObject] =
        Option(e.toJson.get("approval")).filter(_.isJsonObject).map(_.getAsJsonObject)

    private def str(o: JsonObject, k: String): Option[String] =
        Option(o.get(k)).filter(v => !v.isJsonNull).map(_.getAsString)

    /** The rows the replay of a request to `path` wrote (not the queued row). */
    private def replayRows(path: String): List[AuditEntry] =
        rows.filter(e => e.request.exists(_.path == path) && e.category != "policy")

    /** The replayed action's own rows (not refusals). */
    private def actionRows(path: String): List[AuditEntry] = replayRows(path).filter(_.category != "security")

    private def deniedRows: List[AuditEntry] = rows.filter(e => e.category == "security" && e.action == "denied")

    private def decisionRows(id: String, action: String): List[AuditEntry] =
        rows.filter(e => e.category == "approval" && e.action == action && e.resourceName.contains(id))

    private def queuedRows: List[AuditEntry] = rows.filter(e => e.category == "policy" && e.action == "queued")

    private def show(e: AuditEntry): String = e.toJson.toString

    private def blockOf(e: AuditEntry): JsonObject = approvalOf(e).getOrElse(fail("no approval block on " + e.category + "/" + e.action + ": " + show(e)))

    /** `approval.id` and `approval.requestedBy` = the stored requester, field by field. */
    private def assertTrail(e: AuditEntry, id: String, requester: AuditActorInfo): JsonObject = {
        val a = blockOf(e)
        assert(str(a, "id").contains(id), a.toString)
        val rb = Option(a.get("requestedBy")).filter(_.isJsonObject).map(_.getAsJsonObject).getOrElse(fail("no requestedBy: " + a))
        assert(str(rb, "type").contains(requester.actorType), rb.toString)
        assert(str(rb, "label").contains(requester.label), rb.toString)
        assert(str(rb, "keyLabel") == requester.keyLabel, rb.toString)
        assert(str(rb, "keyId") == requester.keyId, rb.toString)
        assert(str(rb, "username") == requester.username, rb.toString)
        a
    }

    private def assertApproval(
        e: AuditEntry,
        id: String,
        requester: AuditActorInfo,
        approvedBy: Option[String],
        ranAs: Option[String],
        access: Option[String]
    ): Unit = {
        val a = assertTrail(e, id, requester)
        assert(str(a, "approvedBy") == approvedBy, "approvedBy: " + a)
        assert(str(a, "ranAs") == ranAs, "ranAs: " + a)
        assert(str(a, "access") == access, "access: " + a)
    }

    private def assertNoRun(e: AuditEntry): Unit = {
        val a = blockOf(e)
        assert(!a.has("ranAs") && !a.has("access"), "nothing ran under a replay identity: " + a)
    }

    private def oneActionRow(path: String): AuditEntry = {
        val a = actionRows(path)
        assert(a.size == 1, "one action row on " + path + ": " + rows.map(show))
        a.head
    }

    private def oneDenied(): AuditEntry = {
        val d = deniedRows
        assert(d.size == 1, "one security/denied row: " + rows.map(show))
        d.head
    }

    private val noAnonymous = (e: AuditEntry) => e.actor.label != AuditActor.Anonymous

    // ================================================================ Acceptance 1: a key's request, unrestricted approver

    test("Acceptance 1: a key request approved by an unrestricted user: the action row's actor is still session:<approver> and it carries the approval block") {
        queueDelete("pa_k1", keyActor(salesDeleter), "sales_orders")
        val res = approveAs(ed, "pa_k1")
        assert(res.getStatusCode.value == 200, res.getBody)
        val row = oneActionRow(DeletePath)
        assert(row.actor.actorType == "user" && row.actor.label == "session:ed", row.actor.toString)
        assertApproval(row, "pa_k1", keyActor(salesDeleter), Some("ed"), Some("sales-deleter"), Some("requester"))
    }

    test("passes today and after (Row shape): the existing metadata keys of the action row stay as written today") {
        queueDelete("pa_k1md", keyActor(salesDeleter), "sales_orders")
        assert(approveAs(ed, "pa_k1md").getStatusCode.value == 200)
        val md = oneActionRow(DeletePath).metadata.getOrElse(fail("no metadata"))
        assert(md.get("approvalId").getAsString == "pa_k1md", md.toString)
        assert(md.get("originalActor").getAsString == "sales-deleter", md.toString)
        assert(md.get("originalActorType").getAsString == "api-key", md.toString)
        assert(md.get("approvedBy").getAsString == "ed", md.toString)
    }

    test("Acceptance 1: a key's approved request refused by the controller's own scope check: that row carries the block, ranAs the key") {
        queueDelete("pa_k_scope", keyActor(salesDeleter), "fin_ledger")
        val res = approveAs(ed, "pa_k_scope")
        assert(res.getStatusCode.value == 502, res.getBody)
        assert(deleted.isEmpty)
        val rs = replayRows(DeletePath)
        assert(rs.nonEmpty, rows.map(show).toString)
        rs.foreach(r => assertApproval(r, "pa_k_scope", keyActor(salesDeleter), Some("ed"), Some("sales-deleter"), Some("requester")))
        rs.foreach(r => assert(r.actor.label == "session:ed", show(r)))
    }

    // ================================================================ Acceptance 2: chats

    test("Acceptance 2: a chat request approved by an unrestricted user: ranAs session:<requester>, access requester") {
        queueDelete("pa_c1", chatActor(ed), "fin_ledger")
        val res = approveAs(root, "pa_c1")
        assert(res.getStatusCode.value == 200, res.getBody)
        val row = oneActionRow(DeletePath)
        assert(row.actor.actorType == "user" && row.actor.label == "session:root", row.actor.toString)
        assertApproval(row, "pa_c1", chatActor(ed), Some("root"), Some("session:ed"), Some("requester"))
    }

    test("Acceptance 2: a chat request approved by a restricted user: ranAs session:<approver>, access approver-held-to-requester") {
        queueDelete("pa_c2", chatActor(ed), "sales_orders")
        val res = approveAs(olga, "pa_c2")
        assert(res.getStatusCode.value == 200, res.getBody)
        val row = oneActionRow(DeletePath)
        assert(row.actor.actorType == "user" && row.actor.label == "session:olga", row.actor.toString)
        assertApproval(row, "pa_c2", chatActor(ed), Some("olga"), Some("session:olga"), Some("approver-held-to-requester"))
    }

    // ================================================================ Acceptance 3: the approver's access

    test("Acceptance 3: the ui key as requester with sign-in off: access approver, ranAs ui, no approvedBy") {
        signIn = false
        queueDelete("pa_ui", keyActor(uiLegacy), "fin_ledger")
        val res = approveByNobody("pa_ui")
        assert(res.getStatusCode.value == 200, res.getBody)
        val row = oneActionRow(DeletePath)
        assert(row.actor.label == "ui", "actor unchanged: the carrier: " + row.actor)
        assertApproval(row, "pa_ui", keyActor(uiLegacy), None, Some("ui"), Some("approver"))
    }

    test("Acceptance 3: the ui key as requester with sign-in on: access approver, ranAs session:<approver>") {
        queueDelete("pa_ui_on", keyActor(uiLegacy), "sales_orders")
        val res = approveAs(ed, "pa_ui_on")
        assert(res.getStatusCode.value == 200, res.getBody)
        assertApproval(oneActionRow(DeletePath), "pa_ui_on", keyActor(uiLegacy), Some("ed"), Some("session:ed"), Some("approver"))
    }

    private val anonymousActor = AuditActorInfo("api-key", "anonymous", keyLabel = Some("anonymous"), legacyFullAccess = true)

    test("Acceptance 3: API keys off with sign-in on: access approver, ranAs session:<approver>") {
        replayKeys = false
        queueDelete("pa_nokeys", anonymousActor, "sales_orders")
        val res = approveAs(ed, "pa_nokeys")
        assert(res.getStatusCode.value == 200, res.getBody)
        val row = oneActionRow(DeletePath)
        assert(row.actor.label == "session:ed", row.actor.toString)
        assertApproval(row, "pa_nokeys", anonymousActor, Some("ed"), Some("session:ed"), Some("approver"))
    }

    test("Acceptance 3 (Row shape): API keys off and sign-in off: access approver, ranAs the carrier label, no approvedBy") {
        replayKeys = false
        signIn = false
        queueDelete("pa_open", anonymousActor, "sales_orders")
        val res = approveByNobody("pa_open")
        assert(res.getStatusCode.value == 200, res.getBody)
        val row = oneActionRow(DeletePath)
        val a = assertTrail(row, "pa_open", anonymousActor)
        assert(str(a, "access").contains("approver"), a.toString)
        assert(str(a, "ranAs").exists(Set("ui", "anonymous").contains), a.toString)
        assert(!a.has("approvedBy"), a.toString)
    }

    // ================================================================ Acceptance 4 and controller-written rows

    private val ownerBody = "{\"name\":\"orders-feed\",\"key\":\"builder\"}"

    test("Acceptance 4: an approved replay that changes a tap's owner writes the owner-change row with the approval block and its own from/to") {
        queueRequest("pa_owner", keyActor(starAgent), "POST", OwnerPath, ownerBody, "tap:update")
        val res = approveAs(root, "pa_owner")
        assert(res.getStatusCode.value == 200, res.getBody)
        assert(ownerWrites.size == 1 && ownerWrites.peek().createdByKeyLabel == "builder", ownerWrites.toString)
        val oc = rows.filter(e => e.category == "tap" && e.action == "owner-change")
        assert(oc.size == 1, rows.map(show).toString)
        val row = oc.head
        assert(row.actor.label == "session:root", row.actor.toString)
        assertApproval(row, "pa_owner", keyActor(starAgent), Some("root"), Some("star-agent"), Some("requester"))
        val md = row.metadata.getOrElse(fail("no metadata"))
        assert(md.get("from").getAsString == "old-builder" && md.get("to").getAsString == "builder", md.toString)
    }

    test("controller rows: an approved generate-schema keeps the approval trail in its metadata (merged, not replaced) and carries the block") {
        val body = "{\"type\":\"json-schema\",\"name\":\"orders\",\"sampleData\":\"a,b\\n1,2\"}"
        queueRequest("pa_schema", keyActor(starAgent), "POST", SchemaPath, body, "config:write")
        val res = approveAs(root, "pa_schema")
        assert(res.getStatusCode.value == 200, res.getBody)
        val row = oneActionRow(SchemaPath)
        val md = row.metadata.getOrElse(fail("no metadata: " + show(row)))
        assert(md.has("file") && md.get("file").getAsString == "orders.json", "the controller's own metadata: " + md)
        assert(md.has("approvalId") && md.get("approvalId").getAsString == "pa_schema", "the approval trail is kept: " + md)
        assert(md.has("originalActor") && md.get("originalActor").getAsString == "star-agent", md.toString)
        assertApproval(row, "pa_schema", keyActor(starAgent), Some("root"), Some("star-agent"), Some("requester"))
    }

    // ================================================================ Acceptance 5: tenant refusals

    test("Acceptance 5: a replay refused 401 (requester key revoked): approval {id, requestedBy, approvedBy}, no ranAs; actor the approver, not anonymous") {
        keys = keys - "sales-deleter"
        queueDelete("pa_401", keyActor(salesDeleter), "sales_orders")
        val res = approveAs(ed, "pa_401")
        assert(JsonParser.parseString(res.getBody).getAsJsonObject.get("resultStatus").getAsInt == 401, res.getBody)
        val d = oneDenied()
        assert(d.httpStatus.contains(401), show(d))
        assertApproval(d, "pa_401", keyActor(salesDeleter), Some("ed"), None, None)
        assert(noAnonymous(d), show(d))
        assert(d.actor.actorType == "user" && d.actor.label == "session:ed", d.actor.toString)
    }

    test("Acceptance 5: the same 401 with sign-in off: the actor is the carrier ui, never anonymous; no approvedBy") {
        signIn = false
        keys = keys - "sales-deleter"
        queueDelete("pa_401_off", keyActor(salesDeleter), "sales_orders")
        approveByNobody("pa_401_off")
        val d = oneDenied()
        assert(d.actor.label == "ui", d.actor.toString)
        assertApproval(d, "pa_401_off", keyActor(salesDeleter), None, None, None)
    }

    test("Acceptance 5: a chat replay refused 401 (requesting user deleted): the same block and actor shape") {
        queueDelete("pa_401_chat", chatActor(vic), "sales_orders")
        db.rows.remove("vic")
        approveAs(root, "pa_401_chat")
        val d = oneDenied()
        assert(d.httpStatus.contains(401), show(d))
        assert(d.actor.actorType == "user" && d.actor.label == "session:root", d.actor.toString)
        assertApproval(d, "pa_401_chat", chatActor(vic), Some("root"), None, None)
    }

    test("Acceptance 5: a replay refused 403 (approver restricted since the click): approval without ranAs; actor the approver") {
        queueDelete("pa_403", keyActor(opsAgent), "sales_orders")
        // keys off around approve: the up-front check does not fire, the replay refuses
        val res = approveAs(olga, "pa_403")
        assert(JsonParser.parseString(res.getBody).getAsJsonObject.get("resultStatus").getAsInt == 403, res.getBody)
        val d = oneDenied()
        assert(d.httpStatus.contains(403), show(d))
        assertApproval(d, "pa_403", keyActor(opsAgent), Some("olga"), None, None)
        assert(d.actor.actorType == "user" && d.actor.label == "session:olga", d.actor.toString)
    }

    test("Acceptance 5: a replay refused 503 (key store unreadable): approval without ranAs; actor the approver") {
        keyStoreDown = true
        queueDelete("pa_503", keyActor(salesDeleter), "sales_orders")
        val res = approveAs(ed, "pa_503")
        assert(JsonParser.parseString(res.getBody).getAsJsonObject.get("resultStatus").getAsInt == 503, res.getBody)
        val d = oneDenied()
        assert(d.httpStatus.contains(503), show(d))
        assertApproval(d, "pa_503", keyActor(salesDeleter), Some("ed"), None, None)
        assert(d.actor.actorType == "user" && d.actor.label == "session:ed", d.actor.toString)
    }

    test("passes today and after: a replay refused 503 because the approval store is unreadable verified no approval: no approval block") {
        approvalStoreDown = true
        queueDelete("pa_503_store", keyActor(salesDeleter), "sales_orders")
        approveAs(ed, "pa_503_store")
        val d = oneDenied()
        assert(d.httpStatus.contains(503), show(d))
        assert(approvalOf(d).isEmpty, show(d))
    }

    // ================================================================ Acceptance 6: capability step, used token

    test("Acceptance 6: a replay refused by the capability step carries approval.id and its actor is type user (the approver)") {
        PendingActionIO.insert(
            pending("pa_cap", keyActor(salesDeleter), "PUT", SecretPath, None, Some("{\"value\":\"x\"}"), "secret:write", Some("tap-cred"))
        )
        val res = approveAs(root, "pa_cap")
        assert(JsonParser.parseString(res.getBody).getAsJsonObject.get("resultStatus").getAsInt == 403, res.getBody)
        assert(handled.isEmpty)
        val d = oneDenied()
        assert(str(blockOf(d), "id").contains("pa_cap"), show(d))
        assert(d.actor.actorType == "user" && d.actor.label == "session:root", d.actor.toString)
        assert(d.actor.keyLabel.isEmpty, "no carrier key on a user actor: " + d.actor)
    }

    test("Acceptance 6: a replay presenting a used token carries approval.id and its actor is type user (the approver)") {
        queueDelete("pa_used", keyActor(opsAgent), "sales_orders")
        assert(approveAs(ed, "pa_used").getStatusCode.value == 200)
        val (m, p, q, b, h) = lastReplay.getOrElse(fail("no replay was sent"))
        audit.clear()
        val (status, body) = replayAgain(m, p, q, b, h)
        assert(status == 403 && body.contains("policy_replay_rejected"), status + " " + body)
        assert(deleted.size == 1, "ran once")
        val d = oneDenied()
        assert(str(blockOf(d), "id").contains("pa_used"), show(d))
        assert(d.actor.actorType == "user" && d.actor.label == "session:ed", d.actor.toString)
    }

    // ================================================================ Acceptance 7: queued and decision rows

    test("Acceptance 7: the queued row of a key's request carries approval {id, requestedBy}, no approvedBy/ranAs/access; actor unchanged") {
        val id = queueThroughPolicy(keyHeaders, "sales_orders")
        val q = queuedRows
        assert(q.size == 1, rows.map(show).toString)
        assert(q.head.actor.actorType == "api-key" && q.head.actor.label == "sales-deleter", q.head.actor.toString)
        val stored = PendingActionIO.get(id).getOrElse(fail("not stored")).actor
        assertApproval(q.head, id, stored, None, None, None)
        assert(stored.label == "sales-deleter" && stored.keyId.contains("k_sales"), stored.toString)
    }

    test("Acceptance 7: the queued row of a chat's request carries requestedBy as the approval stores it (assistant, session:<user>, keyLabel ui)") {
        val id = queueThroughPolicy(chatToolHeaders(ed), "sales_orders")
        val q = queuedRows
        assert(q.size == 1, rows.map(show).toString)
        val stored = PendingActionIO.get(id).getOrElse(fail("not stored")).actor
        assert(stored.actorType == "assistant" && stored.label == "session:ed", stored.toString)
        assertApproval(q.head, id, stored, None, None, None)
    }

    test("Acceptance 7: the approve row carries approval.id and requestedBy, and nothing that ran (no ranAs, no access)") {
        queueDelete("pa_dec", keyActor(salesDeleter), "sales_orders")
        assert(approveAs(ed, "pa_dec").getStatusCode.value == 200)
        val d = decisionRows("pa_dec", "approve")
        assert(d.size == 1, rows.map(show).toString)
        assert(d.head.actor.label == "session:ed", "actor unchanged: " + d.head.actor)
        assertTrail(d.head, "pa_dec", keyActor(salesDeleter))
        assertNoRun(d.head)
    }

    test("Acceptance 7: the denied approve row (restricted approver, key request) carries approval.id and requestedBy, no ranAs") {
        queueDelete("pa_dec_denied", keyActor(opsAgent), "sales_orders")
        val res = approveKeysOn(olga, "pa_dec_denied")
        assert(res.getStatusCode.value == 403, res.getBody)
        val d = decisionRows("pa_dec_denied", "approve")
        assert(d.size == 1 && d.head.outcome == "denied", rows.map(show).toString)
        assertTrail(d.head, "pa_dec_denied", keyActor(opsAgent))
        assertNoRun(d.head)
    }

    test("Acceptance 7: the reject row carries approval.id and requestedBy, no ranAs") {
        queueDelete("pa_rej", chatActor(ed), "sales_orders")
        val res = rejectAs(root, "pa_rej")
        assert(res.getStatusCode.value == 200, res.getBody)
        val d = decisionRows("pa_rej", "reject")
        assert(d.size == 1, rows.map(show).toString)
        assertTrail(d.head, "pa_rej", chatActor(ed))
        assertNoRun(d.head)
    }

    // ================================================================ Acceptance 8: the whole chain through the API

    test("Acceptance 8: approvalId=<id> returns the queued, approve and action rows; requester=<key> the action row; actor=<key> only the queued row") {
        val store = new AuditLogReadFake
        if (!AuditLogReadFake.install(store)) fail(AuditLogReadFake.SeamMissing)
        val id = queueThroughPolicy(keyHeaders, "sales_orders")
        assert(approveAs(ed, id).getStatusCode.value == 200)
        rows.foreach(store.add)
        def list(params: (String, String)*): List[JsonObject] = {
            val res =
                try AuditLogReadFake.invoke(new AuditLogAPIController, "list", params.toMap).asInstanceOf[ResponseEntity[String]]
                catch { case e: java.lang.reflect.InvocationTargetException => throw e.getCause }
            assert(res.getStatusCode.value == 200, res.getBody)
            AuditLogReadFake.entriesOf(res.getBody)
        }
        def kind(o: JsonObject) = o.get("category").getAsString + "/" + o.get("action").getAsString
        val chain = list("approvalId" -> id).map(kind)
        assert(chain.sorted == List("approval/approve", "pipeline/delete", "policy/queued"), chain.toString)
        val asked = list("requester" -> "sales-deleter")
        assert(asked.map(kind).contains("pipeline/delete"), asked.toString)
        assert(list("actor" -> "sales-deleter").map(kind) == List("policy/queued"))
    }

    // ================================================================ Acceptance 10: not a replay

    private val AutoDelete = AgentPolicy(actions = Map("pipeline:delete" -> PolicyMode.Auto))

    /** A direct call (no approval) through the chain under keys on. */
    private def direct(headers: Seq[(String, String)], pipeline: String, path: String = DeletePath): Unit = {
        PolicyIO.currentOverride = AutoDelete
        ScopeDenialFixtures.install(keysOnEnv)
        try handle("DELETE", path, Some(deleteQuery(pipeline)), None, headers)
        finally { ScopeDenialFixtures.install(approveEnv); TenantContext.clear() }
    }

    test("passes today and after: a key's direct call writes a row with no approval field and the same actor as v1.66.0") {
        direct(keyHeaders, "sales_orders")
        val row = oneActionRow(DeletePath)
        assert(!row.toJson.has("approval"), show(row))
        assert(row.actor == AuditActorInfo("api-key", "sales-deleter", keyLabel = Some("sales-deleter"), keyId = Some("k_sales")), row.actor.toString)
        assert(!row.toDocument.containsKey("approval"))
    }

    test("passes today and after: a chat's direct call keeps its assistant actor and has no approval; its capability refusal stays assistant too") {
        direct(chatHeaders(ed), "sales_orders")
        val row = oneActionRow(DeletePath)
        assert(!row.toJson.has("approval"), show(row))
        assert(row.actor.actorType == "assistant" && row.actor.label == "session:ed" && row.actor.keyLabel.contains("ui"), row.actor.toString)
        audit.clear()
        // a viewer's chat may not delete: the capability refusal of a non-replay is unchanged (Decision 2 touches replays only)
        direct(chatHeaders(vic), "sales_orders")
        val d = oneDenied()
        assert(approvalOf(d).isEmpty, show(d))
        assert(d.actor.actorType == "assistant" && d.actor.label == "session:vic", d.actor.toString)
    }

    test("passes today and after: a valid approval token presented by another key on a different request adds no approval block") {
        // an approved secret write; its token presented on a key's pipeline delete
        PendingActionIO.insert(
            approved(
                "pa_forged",
                keyActor(opsAgent),
                "tok-1",
                method = "PUT",
                path = SecretPath,
                body = Some("{\"value\":\"x\"}"),
                resourceName = Some("tap-cred"),
                resourceType = "secret",
                action = "secret:write"
            )
        )
        direct(keyHeaders ++ Seq(PolicyReplay.HeaderApproval -> "pa_forged.tok-1"), "sales_orders")
        assert(rows.nonEmpty)
        rows.foreach(e => assert(approvalOf(e).isEmpty, show(e)))
        // approval-token-bound-to-request, Decision 2: the presentation is
        // refused (was: one action row, run as the key), still no block
        assert(actionRows(DeletePath).isEmpty, rows.map(show).toString)
        val row = oneDenied()
        assert(row.actor.label == "sales-deleter", row.actor.toString)
    }

    test("passes today and after: a non-ui key sending an on-behalf-of header: the spoof row and its own row carry no approval block") {
        direct(keyHeaders ++ Seq(AuditActor.HeaderOnBehalfOf -> "root"), "sales_orders")
        val spoof = rows.filter(e => e.category == "security" && e.action == "spoofed-on-behalf-of")
        assert(spoof.size == 1, rows.map(show).toString)
        rows.foreach(e => assert(approvalOf(e).isEmpty, show(e)))
    }

    // ================================================================ review follow-ups (lead rulings 2026-12-08)

    /** A request the platform's `ui` carrier presents for `ed` with
      * `X-Datris-Approval: <header>` on the stored pipeline delete, judged
      * with API keys on (or off with `replayKeys = false`). */
    private def presentToken(header: String, pipeline: String = "sales_orders"): (Int, String) =
        replayAgain(
            "DELETE",
            DeletePath,
            Some(deleteQuery(pipeline)),
            None,
            Seq(AuditActor.HeaderOnBehalfOf -> "ed", PolicyReplay.HeaderApproval -> header)
        )

    private def deleteName(pipeline: String): Option[String] =
        PolicyGate.resourceName(call("DELETE", DeletePath, Some(deleteQuery(pipeline)), None)._1)

    private def storedDelete(id: String, pipeline: String = "sales_orders"): PendingAction =
        approved(id, keyActor(opsAgent), "tok-real", query = Some(deleteQuery(pipeline)), resourceName = deleteName(pipeline))

    /** The v1.66.0 refusal row: the chat shape of `ed` through the carrier, no block. */
    private def assertV166Refusal(carrierKey: String): Unit = {
        val d = oneDenied()
        assert(approvalOf(d).isEmpty, show(d))
        assert(d.actor.actorType == "assistant" && d.actor.label == "session:ed", d.actor.toString)
        assert(d.actor.keyLabel.contains(carrierKey), d.actor.toString)
        assert(deleted.isEmpty, "nothing ran")
    }

    test("review 1: the ui carrier presenting a never-valid token on an approved, unused approval: no approval block, the v1.66.0 actor") {
        PendingActionIO.insert(storedDelete("pa_wrong"))
        val (status, body) = presentToken("pa_wrong.garbage")
        assert(status == 403 && body.contains("policy_replay_rejected"), status + " " + body)
        assertV166Refusal("ui")
    }

    test("review 1: a token for a pending approval adds no block") {
        PendingActionIO.insert(pending(
            "pa_pend",
            keyActor(opsAgent),
            "DELETE",
            DeletePath,
            Some(deleteQuery("sales_orders")),
            None,
            "pipeline:delete",
            deleteName("sales_orders")
        ))
        val (status, _) = presentToken("pa_pend.garbage")
        assert(status == 403)
        assertV166Refusal("ui")
    }

    test("review 1: a token for a rejected approval adds no block") {
        val now = Instant.now()
        PendingActionIO.insert(
            pending("pa_rejd", keyActor(opsAgent), "DELETE", DeletePath, Some(deleteQuery("sales_orders")), None, "pipeline:delete", deleteName("sales_orders"))
                .copy(state = PendingAction.Rejected, decidedBy = Some("root"), decidedAt = Some(now))
        )
        val (status, _) = presentToken("pa_rejd.garbage")
        assert(status == 403)
        assertV166Refusal("ui")
    }

    test("review 1: API keys off, a forged header pair on a used approval: no block, and exactly the v1.66.0 actor") {
        replayKeys = false
        val now = Instant.now()
        PendingActionIO.insert(storedDelete("pa_open_used").copy(state = PendingAction.Executed, replayTokenHash = None, replayConsumedAt = Some(now)))
        // an unauthenticated caller: no key at all, only the two headers
        val (status, _) =
            try {
                ScopeDenialFixtures.install(serverEnv)
                handle(
                    "DELETE",
                    DeletePath,
                    Some(deleteQuery("sales_orders")),
                    None,
                    Seq(AuditActor.HeaderOnBehalfOf -> "ed", PolicyReplay.HeaderApproval -> "pa_open_used.garbage")
                )
            } finally { ScopeDenialFixtures.install(approveEnv); TenantContext.clear() }
        assert(status == 403)
        assertV166Refusal(AuditActor.Anonymous)
    }

    test("review 4: a replay refused by the capability step keeps who asked and who approved, but no ranAs or access (nothing ran)") {
        PendingActionIO.insert(
            pending("pa_cap_norun", keyActor(salesDeleter), "PUT", SecretPath, None, Some("{\"value\":\"x\"}"), "secret:write", Some("tap-cred"))
        )
        approveAs(root, "pa_cap_norun")
        val d = oneDenied()
        assertTrail(d, "pa_cap_norun", keyActor(salesDeleter))
        assert(str(blockOf(d), "approvedBy").contains("root"), show(d))
        assertNoRun(d)
    }
}
