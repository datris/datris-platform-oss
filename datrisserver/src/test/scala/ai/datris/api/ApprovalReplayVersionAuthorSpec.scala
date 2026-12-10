package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditActorInfo, AuditEntry, AuditLog}
import ai.datris.auth.{ScopeDenialFixtures, TapPrincipal, TapRunTokens}
import ai.datris.auth.TapPrincipal.{Full, Resolution}
import ai.datris.config.ChatAuthorityFixtures.{bob, seedKey, uiLegacy, UiValue}
import ai.datris.config.ReplayScopeFixtures._
import ai.datris.config.{AuditInterceptor, CapabilityInterceptor, PolicyInterceptor, RoleEnforcementInterceptor, TenantInterceptor}
import ai.datris.model._
import ai.datris.policy.{AgentPolicy, FakePendingActionCollection, PendingAction, PendingActionIO, PolicyGate, PolicyIO, PolicyReplay}
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util._
import com.google.gson.{Gson, JsonObject, JsonParser}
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
import scala.collection.mutable

/** Story: an approved request records its requester, not the approver, as
  * version author and tap script author
  * (plans/stories/approved-request-version-author.md). Owner ruling
  * 2026-12-08: decisions as recommended (D1 the requester is `createdBy` and
  * the tap's script author wherever the action runs with the requester's
  * access or is held to it; D2 optional `approvedBy` on the version row; D3
  * sign-in off names the key; D4 shape 3: the approver owns, the requester
  * authors; D5 keys off and the `ui` key as requester unchanged; D6 no
  * backfill). Decision 1 overturns the v1.60 ruling "the version names the
  * approver".
  *
  * End to end, as ApprovalReplayRequesterScopeSpec and AuditApprovalRowSpec:
  * the request is stored as an approval in [[FakePendingActionCollection]]
  * behind `PendingActionIO.dbOverride`, decided through
  * `ApprovalsAPIController.approve`, and `PolicyReplay.execute` sends the
  * replay to a loopback stand-in that runs the real `TenantInterceptor`,
  * `CapabilityInterceptor`, `PolicyInterceptor` (which uses the token),
  * `RoleEnforcementInterceptor` and `AuditInterceptor`, then the real lane:
  * `TapAPIController.storeScriptWith` (script store, take-over),
  * `saveTapInternalWith` (create, save) and `restoreTapInternal` over
  * `EntityVersionAPIController.tapRestoreCandidate` (version restore), each
  * over in-memory tap and version stores behind the REAL
  * `TapConfigIO.writeVersionedWith` and `TapScriptAuthor.settle`
  * ([[TapScriptAuthorWorld]]). Fixed, hand-written script text; no model, no
  * network beyond loopback. Then the stored tap is run through
  * `TapRunner.heldTo` and a run token (`TapRunTokens`), as
  * TapScriptAuthorSpec does.
  *
  * `approvedBy` on a version row is read through Gson (the stored form), so
  * this spec compiles before `EntityVersion.approvedBy` exists. The stand-in
  * completes every interceptor whose preHandle passed (`afterCompletion`, in
  * reverse order), as the dispatcher does. */
class ApprovalReplayVersionAuthorSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    // ------------------------------------------------------------ people and keys

    private val root: User = ai.datris.config.ChatAuthorityFixtures.root

    /** K: limited to catalog Sales; edits taps and reads pipelines there. */
    private val k1: ResolvedKey = ResolvedKey(
        None,
        "k1",
        Capability.parseList(Seq(
            "tap:read:catalog=Sales",
            "tap:create:catalog=Sales",
            "tap:update:catalog=Sales",
            "pipeline:read:catalog=Sales",
            "query:*"
        )),
        isLegacyFullAccess = false,
        keyId = Some("k_k1")
    )

    /** A previous author broader than K (full access). */
    private val broad: ResolvedKey = ResolvedKey(None, "broad-key", Capability.parseList(Seq("*:*")), isLegacyFullAccess = false, keyId = Some("k_broad"))

    private val K1Value = "test-k1-value"

    // ------------------------------------------------------------ harness

    private var savedPort: Int = 0
    private var fake: FakePendingActionCollection = _
    private var server: HttpServer = _
    private var db: InMemoryUserDb = _
    private val audit = new ConcurrentLinkedQueue[AuditEntry]()
    @volatile private var keys: Map[String, ResolvedKey] = Map.empty
    @volatile private var signIn = true
    @volatile private var replayKeys = true

    private def baseEnv: DatrisEnvironment =
        InMemoryUserDb.env(useAuditLog = true).copy(useAgentPolicy = true, pendingActionTableName = "test-pending-action", useUserAuth = signIn)
    private def approveEnv: DatrisEnvironment = baseEnv.copy(useApiKeys = false)
    private def serverEnv: DatrisEnvironment = baseEnv.copy(useApiKeys = replayKeys)
    private def keysOnEnv: DatrisEnvironment = baseEnv.copy(useApiKeys = true)

    private var world: TapScriptAuthorWorld = _
    private val files: mutable.Map[String, String] = mutable.Map.empty
    @volatile private var stores = 0

    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:root")
    private val finLedger = PipelineConfig(name = "fin-ledger", catalog = "Finance", createdByKeyLabel = "session:root")
    private val pipelines = Seq(salesOrders, finLedger)

    override def beforeEach(): Unit = {
        savedPort = PolicyReplay.port
        signIn = true
        replayKeys = true
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => { audit.add(e); () }
        GlobalStateFixture.installEnv(approveEnv)
        fake = new FakePendingActionCollection
        PendingActionIO.dbOverride = new MongoDBUtil(fake.database)
        PolicyInterceptor.store = PolicyInterceptor.MongoStore
        PolicyIO.currentOverride = AgentPolicy()
        db = new InMemoryUserDb
        users.foreach(db.put)
        UserStore.dbOverride = db
        APIKeyValidator.invalidateCache()
        keys = liveKeys ++ Seq(k1, broad).map(k => k.label -> k)
        APIKeyValidator.resolveByLabelOverride = (l: String) => keys.get(l)
        UserContext.clear()
        world = new TapScriptAuthorWorld
        files.clear()
        stores = 0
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
        PendingActionIO.dbOverride = null
        UserStore.dbOverride = null
        UserContext.clear()
        APIKeyValidator.invalidateCache()
    }

    // ------------------------------------------------------------ in-memory stores behind the real lanes

    private val builtIn: CodeStore = new CodeStore {
        val storage = "minio"
        override def readScript(ref: ScriptRef): Option[String] = Option(ref).flatMap(r => Option(r.scriptPath)).flatMap(p => files.synchronized(files.get(p)))
        override def storeScript(name: String, script: String, prior: ScriptRef, actor: String): StoredScript = files.synchronized {
            stores += 1
            val key = "tap-scripts/" + name + "_" + "%08x".format(0xc0 + stores) + ".py"
            files(key) = script
            StoredScript("minio", scriptPath = key)
        }
        override def deleteScript(ref: ScriptRef): Unit = ()
        override def scriptExists(ref: ScriptRef): Boolean = readScript(ref).isDefined
    }

    private def uploadIO: TapAPIController.TapScriptUploadIO = TapAPIController.TapScriptUploadIO(
        readTap = world.tap,
        allTaps = () => world.taps.synchronized(world.taps.values.toList),
        repoConfig = () => None,
        storeFor = (_, _) => new TapCodeStore { protected val underlying: CodeStore = builtIn },
        write = t => { world.put(t); () },
        writeVersioned = world.versioned,
        loadAll = () => (world.taps.synchronized(world.taps.values.toList), pipelines),
        readPipeline = n => pipelines.find(_.name == n).orNull
    )

    private def saveIO: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
        readTap = world.tap,
        readPipeline = n => pipelines.find(_.name == n).orNull,
        secretType = _ => None,
        scriptExists = t => t.scriptPath != null && files.synchronized(files.contains(t.scriptPath)),
        readScript = t => files.synchronized(files.get(t.scriptPath)),
        loadAll = () => (world.taps.synchronized(world.taps.values.toList), pipelines),
        writeVersioned = world.versioned,
        secretOwner = _ => None,
        repoPathPrefix = () => "datris-taps/"
    )

    // ------------------------------------------------------------ the stand-in server

    private val ScriptPath = "/api/v1/tap/script"
    private val TapPath = "/api/v1/tap"
    private val RestorePath = "/api/v1/tap/version/restore"

    private def standIn(ex: HttpExchange): Unit = {
        val h = ex.getRequestHeaders
        val headers = Seq(AuditActor.HeaderOnBehalfOf, PolicyReplay.HeaderApproval).flatMap(n => Option(h.getFirst(n)).map(n -> _))
        val body = Option(new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)).filter(_.nonEmpty)
        val (status, text) =
            try {
                GlobalStateFixture.installEnv(serverEnv)
                try handle(ex.getRequestMethod, ex.getRequestURI.getRawPath, Option(ex.getRequestURI.getRawQuery), body, Seq("x-api-key" -> UiValue) ++ headers)
                finally { GlobalStateFixture.installEnv(approveEnv); TenantContext.clear() }
            } catch { case e: Throwable => (500, "stand-in failed: " + e) }
        val out = text.getBytes(StandardCharsets.UTF_8)
        ex.sendResponseHeaders(status, out.length.toLong)
        ex.getResponseBody.write(out)
        ex.close()
    }

    private def handlerOf(bean: AnyRef, name: String) =
        new org.springframework.web.method.HandlerMethod(bean, bean.getClass.getMethods.find(_.getName == name).get)

    private def route(method: String, path: String): org.springframework.web.method.HandlerMethod =
        (method, path) match {
            case ("POST", ScriptPath) => handlerOf(new TapAPIController, "storeScript")
            case ("POST", TapPath) => handlerOf(new TapAPIController, "createOrUpdateTap")
            case ("POST", RestorePath) => handlerOf(new EntityVersionAPIController, "restoreTapVersion")
            case _ => handler
        }

    private val gson = new Gson

    private def bodyMap(body: Option[String]): java.util.Map[String, String] = {
        val m = new java.util.LinkedHashMap[String, String]()
        body.foreach(b => JsonParser.parseString(b).getAsJsonObject.entrySet().asScala.foreach(e => m.put(e.getKey, e.getValue.getAsString)))
        m
    }

    private def either(e: Either[ResponseEntity[String], TapConfig]): (Int, String) =
        e match {
            case Left(refused) => (refused.getStatusCode.value, refused.getBody)
            case Right(t) => (200, gson.toJson(t))
        }

    /** One request through the application's chain and the lane it names. */
    private def handle(method: String, path: String, query: Option[String], body: Option[String], headers: Seq[(String, String)]): (Int, String) = {
        seedKey(UiValue, uiLegacy)
        val (r, _) = call(method, path, query, body, headers)
        val resp = new Resp
        val hm = route(method, path)
        val tenant = new TenantInterceptor()
        val capability = new CapabilityInterceptor()
        val policy = new PolicyInterceptor()
        val role = new RoleEnforcementInterceptor()
        val auditI = new AuditInterceptor()
        val passed = mutable.Buffer[org.springframework.web.servlet.HandlerInterceptor]()
        def complete(): Unit = passed.reverse.foreach(i => i.afterCompletion(r, resp.response, if (i eq tenant) null else hm, null))
        try {
            if (!tenant.preHandle(r, resp.response, null)) return (resp.status, resp.body)
            passed += tenant
            for (i <- Seq(capability, policy, role)) {
                if (!i.preHandle(r, resp.response, hm)) return (resp.status, resp.body)
                passed += i
            }
            auditI.preHandle(r, resp.response, hm)
            passed += auditI
            val answer =
                (method, path) match {
                    case ("POST", ScriptPath) =>
                        val e = new TapAPIController().storeScriptWith(bodyMap(body), r, uploadIO)
                        (e.getStatusCode.value, e.getBody)
                    case ("POST", TapPath) =>
                        either(new TapAPIController().saveTapInternalWith(gson.fromJson(body.orNull, classOf[TapConfig]), null, r, false, saveIO))
                    case ("POST", RestorePath) =>
                        val name = r.getParameter("name")
                        val version = r.getParameter("version").toInt
                        val live = world.tap(name)
                        val snap = gson.fromJson(world.versionsOf(name).find(_.version == version).get.config, classOf[TapConfig])
                        val candidate = EntityVersionAPIController.tapRestoreCandidate(name, snap, live)
                        either(new TapAPIController().restoreTapInternal(
                            candidate,
                            live,
                            version,
                            ResponseEntity.status(404).body[String]("hidden"),
                            r,
                            saveIO
                        ))
                    case _ => (404, "{\"error\":\"no route\"}")
                }
            resp.status = answer._1
            answer
        } finally complete()
    }

    // ------------------------------------------------------------ approvals

    private def pending(
        id: String,
        actor: AuditActorInfo,
        method: String,
        path: String,
        query: Option[String],
        body: Option[String],
        action: String
    ): PendingAction = {
        val now = Instant.now()
        PendingAction(
            id = id,
            action = action,
            resourceType = Some("tap"),
            resourceName = PolicyGate.resourceName(call(method, path, query, body)._1),
            resourceVersion = None,
            actor = actor,
            reason = Some("change"),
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

    private def decide(approver: Option[User], id: String): ResponseEntity[String] = {
        GlobalStateFixture.installEnv(approveEnv)
        val (req, _) = ScopeDenialFixtures.request(null, "POST", "/api/v1/approvals/" + id + "/approve")
        approver.foreach(UserContext.set)
        try new ApprovalsAPIController().approve(id, req)
        finally { UserContext.clear(); GlobalStateFixture.installEnv(approveEnv) }
    }

    /** Queue `pa`, approve it as `approver` (None: no person, sign-in off), and expect the replay to have run (200). */
    private def approveRan(pa: PendingAction, approver: Option[User] = Some(root)): Unit = {
        PendingActionIO.insert(pa)
        val res = decide(approver, pa.id)
        assert(res.getStatusCode.value == 200, "the approved request did not run: " + res.getStatusCode + " " + res.getBody)
    }

    private val Script1 = "def fetch():\n    return [{'a': 1}]"
    private val Script2 = "def fetch():\n    return [{'a': 2}]"

    private def storeBody(tap: String, script: String, takeOver: Boolean = false): String = {
        val o = new JsonObject
        o.addProperty("tapName", tap)
        if (script != null) o.addProperty("script", script)
        if (takeOver) o.addProperty("takeOverScript", "true")
        o.toString
    }

    private def storeAction(id: String, actor: AuditActorInfo, tap: String, script: String, takeOver: Boolean = false) =
        pending(id, actor, "POST", ScriptPath, None, Some(storeBody(tap, script, takeOver)), "tap:update")

    private def saveAction(id: String, actor: AuditActorInfo, t: TapConfig) =
        pending(id, actor, "POST", TapPath, None, Some(gson.toJson(t)), if (world.tap(t.name) == null) "tap:create" else "tap:update")

    private def restoreAction(id: String, actor: AuditActorInfo, tap: String, version: Int) =
        pending(id, actor, "POST", RestorePath, Some("name=" + tap + "&version=" + version), None, "tap:update")

    // ------------------------------------------------------------ taps

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](java.util.Arrays.asList(xs: _*))

    /** A tap in catalog Sales feeding sales-orders, created by an admin, its script by `author`. */
    private def tap(name: String, author: (String, String) = ("session:root", "user"), owner: String = "session:root"): TapConfig = TapConfig(
        name = name,
        description = "orders",
        scriptPath = "tap-scripts/" + name + "_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = owner,
        createdAt = "2026-01-01 00:00:00",
        packages = jl("requests"),
        scriptAuthor = author._1,
        scriptAuthorKind = author._2
    )

    /** Store `t` as it was before the story's change: its live document, its script and a version 1 row. */
    private def stored(t: TapConfig, by: String = "root"): TapConfig = {
        files.synchronized(files(t.scriptPath) = Script1)
        val v1 = t.copy(version = 1)
        world.put(v1)
        world.versions.synchronized {
            world.versions += EntityVersion(EntityVersionIO.docKey(t.name, 1), t.name, 1, gson.toJson(v1), t.scriptPath, "created", "2026-01-01 00:00:00", by)
        }
        v1
    }

    /** A new tap's body, as an agent sends it (no owner, author or creation time). */
    private def newTap(name: String): TapConfig = {
        val t = tap(name).copy(createdByKeyLabel = null, createdAt = null, scriptAuthor = null, scriptAuthorKind = null)
        files.synchronized(files(t.scriptPath) = Script1)
        t
    }

    private def pairOf(n: String): (String, String) = world.pair(n)
    private def last(n: String): EntityVersion = world.versionsOf(n).last

    private def approvedByOf(v: EntityVersion): Option[String] =
        Option(gson.toJsonTree(v).getAsJsonObject.get("approvedBy")).filter(!_.isJsonNull).map(_.getAsString)

    private def showVersion(v: EntityVersion): String = gson.toJson(v)

    // ------------------------------------------------------------ runs

    private val allUsers: Seq[User] = users
    private def findUser(n: String): Option[User] = allUsers.find(_.username == UserStore.normalize(n))

    private class RunFx extends TapRunner.Effects {
        override def writeTap(t: TapConfig): Unit = ()
        override def readState(tapName: String): String = null
        override def commitState(state: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = ()
        override def readPipeline(name: String): PipelineConfig = pipelines.find(_.name == name).orNull
        override def submit(s: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = "pt"
        override def resolveOwner(label: String): Resolution = if (label == null) Full else TapPrincipal.resolveEnforcedWith(label, findUser, keys.get)
        override def resolveLastEditor(tapName: String): List[Resolution] = world.fallback.identitiesWith(tapName, findUser, keys.get)
    }

    /** Who the next scheduled run of the stored tap `n` is held to (keys on). */
    private def heldTo(n: String): TapRunTokens.HeldTo = {
        GlobalStateFixture.installEnv(keysOnEnv)
        try TapRunner.heldTo(world.tap(n), "run", None, new RunFx)
        finally GlobalStateFixture.installEnv(approveEnv)
    }

    private def readLabels(n: String): List[String] = heldTo(n).reads.map(_.label).toList

    /** The run token's identity for the stored tap `n`. */
    private def callback(n: String): ResolvedKey = {
        GlobalStateFixture.installEnv(keysOnEnv)
        try {
            val token = TapRunTokens.issue(n, None, 60, TapRunner.heldTo(world.tap(n), "run", None, new RunFx))
            try TapRunTokens.resolve(token).getOrElse(fail("the run token does not resolve"))
            finally TapRunTokens.revoke(token)
        } finally GlobalStateFixture.installEnv(approveEnv)
    }

    private def readsPipelinesIn(cb: ResolvedKey, catalog: String): Boolean =
        cb.grants("pipeline", "read", CatalogOps.scopeContext(catalog, "session:root"))

    // ------------------------------------------------------------ audit rows

    private def rows: List[AuditEntry] = audit.asScala.toList
    private def actionRows(path: String): List[AuditEntry] =
        rows.filter(e => e.request.exists(_.path == path) && e.category != "policy" && e.category != "security" && e.category != "approval")

    // ================================================================ Acceptance 1: shape 1, script store on an admin-owned tap

    test("Acceptance 1: a Sales-limited key's approved script store on an admin's tap records (K, key), createdBy K, approvedBy A") {
        stored(tap("t-store"))
        approveRan(storeAction("pa_store", keyActor(k1), "t-store", Script2))
        assert(pairOf("t-store") == ("k1", "key"), pairOf("t-store").toString)
        val v = last("t-store")
        assert(v.createdBy == "k1", showVersion(v))
        assert(approvedByOf(v).contains("root"), showVersion(v))
    }

    test("Acceptance 1 (the gap): the next run of that tap is held to the key: its reads list K, and a Finance read is refused") {
        stored(tap("t-hold"))
        approveRan(storeAction("pa_hold", keyActor(k1), "t-hold", Script2))
        assert(readLabels("t-hold").contains("k1"), readLabels("t-hold").toString)
        val cb = callback("t-hold")
        assert(!readsPipelinesIn(cb, "Finance"), "v1.66.0: held to the admin owner alone, so the key's script reads Finance")
        assert(readsPipelinesIn(cb, "Sales"), "the owner and the key may both read Sales")
    }

    test("passes today and after (Out of scope): the audit action row of that store keeps actor session:<approver> and its approval block") {
        stored(tap("t-audit"))
        approveRan(storeAction("pa_audit", keyActor(k1), "t-audit", Script2))
        val a = actionRows(ScriptPath)
        assert(a.size == 1, rows.map(_.toJson.toString).toString)
        assert(a.head.actor.actorType == "user" && a.head.actor.label == "session:root", a.head.actor.toString)
        val block = a.head.toJson.getAsJsonObject("approval")
        assert(block != null, a.head.toJson.toString)
        assert(block.get("id").getAsString == "pa_audit", block.toString)
        assert(block.getAsJsonObject("requestedBy").get("label").getAsString == "k1", block.toString)
        assert(block.get("approvedBy").getAsString == "root" && block.get("ranAs").getAsString == "k1", block.toString)
        assert(block.get("access").getAsString == "requester", block.toString)
    }

    // ================================================================ Acceptance 2: shape 1, create and take-over

    test("Acceptance 2: an approved create by K: owner K, pair (K, key), createdBy K, approvedBy A") {
        approveRan(saveAction("pa_create", keyActor(k1), newTap("t-new")))
        val t = world.tap("t-new")
        assert(t != null, "not created")
        assert(t.createdByKeyLabel == "k1", "owner (unchanged by this story): " + t.createdByKeyLabel)
        assert(pairOf("t-new") == ("k1", "key"), pairOf("t-new").toString)
        val v = last("t-new")
        assert(v.createdBy == "k1" && approvedByOf(v).contains("root"), showVersion(v))
    }

    test("Acceptance 2: an approved take-over by K of a script a broader key wrote: pair (K, key), and the run is held to K") {
        stored(tap("t-take", author = ("broad-key", "key")))
        approveRan(storeAction("pa_take", keyActor(k1), "t-take", null, takeOver = true))
        assert(pairOf("t-take") == ("k1", "key"), pairOf("t-take").toString)
        assert(stores == 0, "a take-over of the same content stores nothing")
        assert(readLabels("t-take").contains("k1") && !readLabels("t-take").contains("broad-key"), readLabels("t-take").toString)
    }

    test("a key that authored a tap cannot shed its own hold by sending its next change through an approval") {
        stored(tap("t-shed", author = ("k1", "key")))
        approveRan(storeAction("pa_shed", keyActor(k1), "t-shed", Script2))
        assert(pairOf("t-shed") == ("k1", "key"), "the approver replaced the key as author: " + pairOf("t-shed"))
        assert(!readsPipelinesIn(callback("t-shed"), "Finance"), "the key's script reads Finance after an approved change")
    }

    // ================================================================ Acceptance 3: shape 1b (sign-in off, Decision 3)

    test(
        "Acceptance 3 (deliberately not 'never wider than v1.66.0'): sign-in off: createdBy K, pair (K, key), no approvedBy; the hold moves from the previous author P to K, bounded by K and the owner"
    ) {
        signIn = false
        stored(tap("t-off", author = ("broad-key", "key")))
        approveRan(storeAction("pa_off", keyActor(k1), "t-off", Script2), approver = None)
        assert(pairOf("t-off") == ("k1", "key"), pairOf("t-off").toString)
        val v = last("t-off")
        assert(v.createdBy == "k1", showVersion(v))
        assert(approvedByOf(v).isEmpty, showVersion(v))
        val held = readLabels("t-off")
        assert(held.toSet == Set("session:root", "k1"), "held to the owner and K, never P: " + held)
        val cb = callback("t-off")
        assert(!readsPipelinesIn(cb, "Finance") && readsPipelinesIn(cb, "Sales"), "bounded by K's own access")
    }

    test("Acceptance 3: sign-in off: an approved take-over by K is stored (v1.66.0 refused it 400) and names K") {
        signIn = false
        stored(tap("t-off-take", author = ("broad-key", "key")))
        approveRan(storeAction("pa_off_take", keyActor(k1), "t-off-take", null, takeOver = true), approver = None)
        assert(pairOf("t-off-take") == ("k1", "key"), pairOf("t-off-take").toString)
        assert(last("t-off-take").changeNote == TapLastEditor.TakeOverNote, showVersion(last("t-off-take")))
    }

    test("passes today and after: sign-in off, the ui key as requester: a take-over is still refused, nothing is written") {
        signIn = false
        stored(tap("t-off-ui", author = ("broad-key", "key")))
        PendingActionIO.insert(storeAction("pa_off_ui_take", keyActor(uiLegacy), "t-off-ui", null, takeOver = true))
        val res = decide(None, "pa_off_ui_take")
        assert(res.getStatusCode.value != 200, res.getBody)
        assert(JsonParser.parseString(res.getBody).getAsJsonObject.get("resultStatus").getAsInt == 400, res.getBody)
        assert(pairOf("t-off-ui") == ("broad-key", "key") && world.versionsOf("t-off-ui").size == 1)
    }

    // ================================================================ Acceptance 4: shape 2 (a chat, unrestricted approver)

    test("Acceptance 4: a chat of a limited user approved by an admin: a create is owned by session:U, pair (session:U, user), approvedBy A") {
        approveRan(saveAction("pa_chat_create", chatActor(bob), newTap("t-chat-new")))
        val t = world.tap("t-chat-new")
        assert(t != null && t.createdByKeyLabel == "session:bob", String.valueOf(t))
        assert(pairOf("t-chat-new") == ("session:bob", "user"), pairOf("t-chat-new").toString)
        val v = last("t-chat-new")
        assert(v.createdBy == "session:bob" && approvedByOf(v).contains("root"), showVersion(v))
    }

    test("Acceptance 4: that user's approved edit of an admin's tap is held to the user (a Finance read is refused)") {
        stored(tap("t-chat-edit"))
        approveRan(storeAction("pa_chat_edit", chatActor(bob), "t-chat-edit", Script2))
        assert(pairOf("t-chat-edit") == ("session:bob", "user"), pairOf("t-chat-edit").toString)
        assert(approvedByOf(last("t-chat-edit")).contains("root"), showVersion(last("t-chat-edit")))
        assert(readLabels("t-chat-edit").contains("session:bob"), readLabels("t-chat-edit").toString)
        assert(!readsPipelinesIn(callback("t-chat-edit"), "Finance"), "the user's script reads Finance")
    }

    // ================================================================ Acceptance 5: shape 3 (a chat, catalog-limited approver)

    test("Acceptance 5: a chat approved by a catalog-limited user: owner session:A, pair (session:U, user), the run held to both") {
        val olgaU: User = olga
        approveRan(saveAction("pa_s3", chatActor(bob), newTap("t-s3")), approver = Some(olgaU))
        val t = world.tap("t-s3")
        assert(t != null && t.createdByKeyLabel == "session:olga", "owner (unchanged by this story): " + String.valueOf(t))
        assert(pairOf("t-s3") == ("session:bob", "user"), pairOf("t-s3").toString)
        assert(approvedByOf(last("t-s3")).contains("olga"), showVersion(last("t-s3")))
        val held = readLabels("t-s3")
        assert(held.contains("session:olga") && held.contains("session:bob"), held.toString)
    }

    // ================================================================ Acceptance 6: pins (shapes 4 and 5, no code change)

    test("passes today and after: the ui key as requester (sign-in on): createdBy session:A, pair (session:A, user)") {
        stored(tap("t-ui", author = ("broad-key", "key")))
        approveRan(storeAction("pa_ui", keyActor(uiLegacy), "t-ui", Script2))
        assert(pairOf("t-ui") == ("session:root", "user"), pairOf("t-ui").toString)
        assert(last("t-ui").createdBy == "session:root", showVersion(last("t-ui")))
    }

    test("passes today and after: the ui key as requester writes no approvedBy (the approver is the author, Decision 5)") {
        stored(tap("t-ui-ab", author = ("broad-key", "key")))
        approveRan(storeAction("pa_ui_ab", keyActor(uiLegacy), "t-ui-ab", Script2))
        assert(approvedByOf(last("t-ui-ab")).isEmpty, showVersion(last("t-ui-ab")))
    }

    test("passes today and after: the ui key as requester with sign-in off: createdBy ui, the stored pair kept") {
        signIn = false
        stored(tap("t-ui-off", author = ("broad-key", "key")))
        approveRan(storeAction("pa_ui_off", keyActor(uiLegacy), "t-ui-off", Script2), approver = None)
        assert(last("t-ui-off").createdBy == "ui", showVersion(last("t-ui-off")))
        assert(pairOf("t-ui-off") == ("broad-key", "key"), pairOf("t-ui-off").toString)
    }

    private val anonymousActor = AuditActorInfo("api-key", AuditActor.Anonymous, keyLabel = Some(AuditActor.Anonymous), legacyFullAccess = true)

    test("passes today and after: API keys off: createdBy session:A, pair (session:A, user)") {
        replayKeys = false
        stored(tap("t-nokeys", author = ("broad-key", "key")))
        approveRan(storeAction("pa_nokeys", anonymousActor, "t-nokeys", Script2))
        assert(pairOf("t-nokeys") == ("session:root", "user"), pairOf("t-nokeys").toString)
        assert(last("t-nokeys").createdBy == "session:root", showVersion(last("t-nokeys")))
    }

    test("passes today and after: an approved save that changes no code keeps the stored pair") {
        val t = stored(tap("t-desc", author = ("broad-key", "key")))
        approveRan(saveAction("pa_desc", keyActor(k1), t.copy(description = "renamed in the UI")))
        assert(world.tap("t-desc").description == "renamed in the UI")
        assert(pairOf("t-desc") == ("broad-key", "key"), pairOf("t-desc").toString)
    }

    // ================================================================ Acceptance 8: version restore

    /** A tap with two versions: v1 on script A; v2 live, on script B (`codeDiffers`) or only described differently. */
    private def twoVersions(name: String, codeDiffers: Boolean): Unit = {
        val v1 = stored(tap(name, author = ("broad-key", "key")))
        val v2 =
            if (codeDiffers) v1.copy(version = 2, scriptPath = "tap-scripts/" + name + "_bbbb2222.py")
            else v1.copy(version = 2, description = "described again")
        files.synchronized(files(v2.scriptPath) = Script2)
        world.put(v2)
        world.versions.synchronized {
            world.versions += EntityVersion(
                EntityVersionIO.docKey(name, 2),
                name,
                2,
                gson.toJson(v2),
                v2.scriptPath,
                "updated",
                "2026-01-02 00:00:00",
                "broad-key"
            )
        }
    }

    test("Acceptance 8: a version restore approved for K that brings back other code: pair (K, key), createdBy K, approvedBy A") {
        twoVersions("t-restore", codeDiffers = true)
        approveRan(restoreAction("pa_restore", keyActor(k1), "t-restore", 1))
        assert(world.tap("t-restore").scriptPath == "tap-scripts/t-restore_aaaa1111.py", world.tap("t-restore").toString)
        assert(pairOf("t-restore") == ("k1", "key"), pairOf("t-restore").toString)
        val v = last("t-restore")
        assert(v.createdBy == "k1" && approvedByOf(v).contains("root"), showVersion(v))
    }

    test("passes today and after: a version restore approved for K that brings back the same code keeps the stored pair") {
        twoVersions("t-restore-same", codeDiffers = false)
        approveRan(restoreAction("pa_restore_same", keyActor(k1), "t-restore-same", 1))
        assert(world.versionsOf("t-restore-same").size == 3, "the restore wrote a version")
        assert(pairOf("t-restore-same") == ("broad-key", "key"), pairOf("t-restore-same").toString)
    }

    // ================================================================ the second deliberate widening (story, Backward compat)

    test("deliberate: a tap whose author is an approver limited since is released from that approver by a new approved change, bounded by K and the owner") {
        // olga (limited to Sales) approved an earlier change before this story: the tap records her
        stored(tap("t-release", author = ("session:olga", "user")))
        approveRan(storeAction("pa_release", keyActor(k1), "t-release", Script2))
        assert(pairOf("t-release") == ("k1", "key"), pairOf("t-release").toString)
        val held = readLabels("t-release")
        assert(!held.contains("session:olga") && held.toSet == Set("session:root", "k1"), held.toString)
        val cb = callback("t-release")
        assert(!readsPipelinesIn(cb, "Finance"), "never wider than K")
    }

    // ================================================================ Acceptance 9: stored taps are not rewritten (Decision 6)

    test("passes today and after: a tap stored before the change with pair (session:A, user) is read and run as before; nothing rewrites it") {
        val before = stored(tap("t-old", author = ("session:root", "user")))
        assert(TapScriptAuthor.backfillWith(
            () => world.taps.values.toList,
            _ => fail("a recorded tap is not derived"),
            world.tap,
            t => { world.put(t); () }
        ) == 0)
        assert(world.tap("t-old") == before)
        assert(readLabels("t-old").toSet == Set("session:root"), readLabels("t-old").toString)
        assert(readsPipelinesIn(callback("t-old"), "Finance"), "held as on v1.66.0: the admin owner and author")
    }

    // ================================================================ outside a replay: byte-for-byte as before

    /** A direct call by K (no approval) through the chain with keys on. */
    private def direct(method: String, path: String, body: String, extra: Seq[(String, String)] = Nil): (Int, String) = {
        seedKey(K1Value, k1)
        GlobalStateFixture.installEnv(keysOnEnv)
        try handle(method, path, None, Some(body), Seq("x-api-key" -> K1Value) ++ extra)
        finally { GlobalStateFixture.installEnv(approveEnv); TenantContext.clear() }
    }

    private val V166VersionFields = Set("key", "entityName", "version", "config", "scriptPath", "changeNote", "createdAt", "createdBy")

    test("passes today and after: a version row written outside a replay has exactly v1.66.0's fields (no approvedBy)") {
        stored(tap("t-direct"))
        val (status, body) = direct("POST", ScriptPath, storeBody("t-direct", Script2))
        assert(status == 200, body)
        val v = last("t-direct")
        val o = gson.toJsonTree(v).getAsJsonObject
        assert(o.keySet.asScala.toSet == V166VersionFields, o.toString)
        assert(v.createdBy == "k1" && pairOf("t-direct") == ("k1", "key"))
    }

    test("passes today and after: a forged X-Datris-Approval (another approval's token) on K's own store changes nothing") {
        stored(tap("t-forged"))
        val other = pending("pa_other", keyActor(opsAgent), "POST", ScriptPath, None, Some(storeBody("t-other", Script2)), "tap:update")
        PendingActionIO.insert(
            other.copy(
                state = PendingAction.Approved,
                decidedBy = Some("root"),
                decidedAt = Some(Instant.now()),
                replayTokenHash = Some(TokenHash.sha256Hex("tok-other"))
            )
        )
        val (status, body) = direct(
            "POST",
            ScriptPath,
            storeBody("t-forged", Script2),
            Seq(PolicyReplay.HeaderApproval -> "pa_other.tok-other", AuditActor.HeaderOnBehalfOf -> "root")
        )
        // approval-token-bound-to-request, Decision 2: refused (was: 200, run
        // as K with no approver recorded); nothing is written
        assert(status == 403 && body.contains("policy_replay_rejected"), status + " " + body)
        assert(world.versionsOf("t-forged").size == 1, world.versionsOf("t-forged").map(showVersion).toString)
        val v = last("t-forged")
        assert(v.version == 1 && v.createdBy == "root", showVersion(v))
        assert(gson.toJsonTree(v).getAsJsonObject.keySet.asScala.toSet == V166VersionFields, showVersion(v))
        assert(!fake.doc("pa_other").get.containsKey("replayConsumedAt"), "the other approval's token was used")
    }

    // ================================================================ review round 2: the real lane for the round-1 rulings

    test(
        "deliberate (owner ruling 2026-12-09): a chat of an unrestricted editor approved by a catalog-limited user stores the requester as author through the real lane"
    ) {
        val edU: User = ai.datris.config.ChatAuthorityFixtures.ed
        stored(tap("t-s3-edit"))
        approveRan(storeAction("pa_s3_edit", chatActor(edU), "t-s3-edit", Script2), approver = Some(olga))
        assert(pairOf("t-s3-edit") == ("session:ed", "user"), pairOf("t-s3-edit").toString)
        val v = last("t-s3-edit")
        assert(v.createdBy == "session:ed", showVersion(v))
        assert(approvedByOf(v).contains("olga"), showVersion(v))
        assert(readLabels("t-s3-edit").toSet == Set("session:root", "session:ed"), readLabels("t-s3-edit").toString)
    }

    test(
        "an approved recovery-agent proposal keeps the stored script author through the real lane; the version reads recovery-agent, approved by the approver"
    ) {
        val recovery = ResolvedKey(
            None,
            ai.datris.incident.RecoveryKey.Label,
            Capability.parseList(ai.datris.incident.RecoveryKey.Capabilities),
            isLegacyFullAccess = false,
            keyId = Some("k_rec")
        )
        keys = keys + (recovery.label -> recovery)
        stored(tap("t-rec", author = ("broad-key", "key")))
        approveRan(storeAction("pa_rec_store", keyActor(recovery), "t-rec", Script2))
        assert(pairOf("t-rec") == ("broad-key", "key"), "the stored author hold was released: " + pairOf("t-rec"))
        val v = last("t-rec")
        assert(v.createdBy == ai.datris.incident.RecoveryKey.Label, showVersion(v))
        assert(approvedByOf(v).contains("root"), showVersion(v))
    }

    // ================================================================ plans/stories/tap-small-leftovers-v1-66.md, Part A
    // A repeated take-over compares the caller with the recorded author using
    // the pair the versioned writer would record: on a verified replay, the
    // REQUESTER (VersionActor.author), never the approver.

    test("Part A: an approved take-over by the key already recorded as author writes no version and keeps the pair") {
        stored(tap("t-again", author = ("k1", "key")))
        approveRan(storeAction("pa_again", keyActor(k1), "t-again", null, takeOver = true))
        assert(world.versionsOf("t-again").size == 1, "the repeat wrote a version: " + world.versionsOf("t-again").map(_.changeNote))
        assert(pairOf("t-again") == ("k1", "key"), pairOf("t-again").toString)
        assert(stores == 0)
    }

    test("Part A: sign-in off, an approved take-over by the key already recorded as author writes no version") {
        signIn = false
        stored(tap("t-again-off", author = ("k1", "key")))
        approveRan(storeAction("pa_again_off", keyActor(k1), "t-again-off", null, takeOver = true), approver = None)
        assert(world.versionsOf("t-again-off").size == 1, "the repeat wrote a version: " + world.versionsOf("t-again-off").map(_.changeNote))
        assert(pairOf("t-again-off") == ("k1", "key"), pairOf("t-again-off").toString)
    }

    test("passes today and after (Part A): an approved take-over by a key over a script the APPROVER authored still records the key") {
        stored(tap("t-approver-authored", author = ("session:root", "user")))
        approveRan(storeAction("pa_approver_authored", keyActor(k1), "t-approver-authored", null, takeOver = true))
        assert(world.versionsOf("t-approver-authored").size == 2, "compared with the approver, not the requester")
        assert(pairOf("t-approver-authored") == ("k1", "key"), pairOf("t-approver-authored").toString)
        assert(last("t-approver-authored").changeNote == TapLastEditor.TakeOverNote, showVersion(last("t-approver-authored")))
    }
}
