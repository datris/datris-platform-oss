package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.config.BoundReplayStandIns.{hits, Hit}
import ai.datris.config.ChatAuthorityFixtures.{legacy, seedKey, uiLegacy, LegacyValue, UiValue}
import ai.datris.config.ReplayScopeFixtures.{call, keyActor}
import ai.datris.config._
import ai.datris.model.{Capability, DatrisEnvironment, ResolvedKey, User, UserContext}
import ai.datris.policy._
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{APIKeyValidator, FakeSessionDb, InMemoryUserDb, MongoDBUtil, SessionStore, TokenHash, UserStore}
import com.google.gson.{JsonObject, JsonParser}
import jakarta.servlet.http.HttpServletRequest
import org.apache.catalina.startup.Tomcat
import org.apache.tomcat.util.descriptor.web.{FilterDef, FilterMap}
import org.bson.Document
import org.mockito.Mockito.when
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.{BeforeAndAfterAll, BeforeAndAfterEach}
import org.springframework.http.ResponseEntity
import org.springframework.util.AntPathMatcher
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext
import org.springframework.web.servlet.DispatcherServlet

import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.JavaConverters._

/** Story: an approval covers exactly the request that was approved
  * (plans/stories/approval-token-bound-to-request.md). Owner ruling
  * 2026-12-09, decisions as recommended:
  *   1. compared: canonical method and path as today, PLUS the raw query
  *      string byte for byte (absent equals empty), PLUS the stored body by
  *      direct equality (absent equals empty); the resource-name comparison
  *      is dropped; no canonicalisation of the query;
  *   2. a header that does not verify is refused 403 `policy_replay_rejected`
  *      (one body for every reason), the token is NOT used, one denied audit
  *      row with no `approval` block (no more fall-through);
  *   3. the token is used only on a request TenantInterceptor verified as
  *      this approval, in every mode (keys on: the `ui` carrier only);
  *   4. a replay that names an approver must name the approval's
  *      `decidedBy`; a replay naming nobody stays accepted;
  *   5. approvals stored before the upgrade need no special case.
  *   PolicyBodyCacheFilter caches any write body under `/api/` carrying the
  *   approval header (up to the cap) so it can be compared.
  *
  * Driven end to end: the request A is queued by an agent key through the
  * real chain (so the stored record is exactly what PolicyInterceptor.queue
  * writes) into [[FakePendingActionCollection]] behind
  * `PendingActionIO.dbOverride`; approved through
  * `ApprovalsAPIController.approve` (or moved to approved with a token the
  * spec holds, as `approve` does); carried out by the real
  * `PolicyReplay.execute`; and judged by an embedded Tomcat running the
  * production filters and interceptors ([[BoundReplayStandIns]]) in front of
  * stand-in handlers with the application's own mappings. With API keys on
  * the spec runs PolicyReplay under a keys-off view of the environment (so
  * it reads no Vault secret) and the stand-in server adds the `ui` key to the
  * replay as PolicyReplay would have sent it. No database, no model call.
  *
  * Tests named "passes today and after" pin behaviour that must not change;
  * every other test fails at HEAD 087b0c63 because the presented request
  * RUNS (the stand-in handler is reached, and for most the approval is used)
  * or, for the filter and match units, because the body/query is not bound.
  * Seams: none new. Uses the existing `PolicyInterceptor.replayMatches`
  * signature and `PolicyBodyCacheFilter.shouldNotFilter` (protected, via a
  * subclass). */
class ApprovalTokenBoundToRequestSpec extends AnyFunSuite with BeforeAndAfterAll with BeforeAndAfterEach with GlobalStateFixture {

    // ------------------------------------------------------------ people and keys

    private val root: User = ChatAuthorityFixtures.root
    private val ed: User = ChatAuthorityFixtures.ed

    private def key(label: String, caps: String*): ResolvedKey =
        ResolvedKey(None, label, Capability.parseList(caps), isLegacyFullAccess = false, keyId = Some("k_" + label))

    /** The requesting agent: a stored `*:*` key, so its own access admits every route. */
    private val starAgent = key("star-agent", "*:*")
    private val StarValue = "test-star-agent-value"

    /** Another agent key with the same access. */
    private val otherAgent = key("other-agent", "*:*")
    private val OtherValue = "test-other-agent-value"

    private val liveKeys: Map[String, ResolvedKey] = Seq(starAgent, otherAgent, uiLegacy, legacy).map(k => k.label -> k).toMap

    // ------------------------------------------------------------ harness

    private var tomcat: Tomcat = _
    private var port: Int = 0
    private var savedPort: Int = 0
    private var fake: FakePendingActionCollection = _
    private val audit = new ConcurrentLinkedQueue[AuditEntry]()
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

    private def envOf(keys: Boolean, signIn: Boolean): DatrisEnvironment =
        InMemoryUserDb.env(useAuditLog = true).copy(
            useAgentPolicy = true,
            pendingActionTableName = "test-pending-action",
            useUserAuth = signIn,
            useApiKeys = keys
        )

    /** Judge requests to the stand-in server (and run this thread) under keys / sign-in. */
    private def serve(keys: Boolean = true, signIn: Boolean = true): Unit = {
        val e = envOf(keys, signIn)
        BoundReplayStandIns.serverEnv = e
        GlobalStateFixture.installEnv(e)
    }

    private def server: DatrisEnvironment = BoundReplayStandIns.serverEnv

    /** Every gateable action on Approve: an agent's request is queued. */
    private val approveAll: AgentPolicy = AgentPolicy(actions = PolicyRoutes.catalog.map(_ -> PolicyMode.Approve).toMap)

    override def beforeAll(): Unit = {
        super.beforeAll()
        assume(!sys.env.get("CAPABILITY_ENFORCEMENT").exists(_.equalsIgnoreCase("log-only")), "log-only set in this environment")
        org.apache.catalina.webresources.TomcatURLStreamHandlerFactory.disable()
        val base = Files.createTempDirectory("bound-replay").toFile
        tomcat = new Tomcat()
        tomcat.setBaseDir(base.getAbsolutePath)
        tomcat.setPort(0)
        tomcat.getConnector.setProperty("address", "127.0.0.1")
        val ctx = tomcat.addContext("", base.getAbsolutePath)
        Seq(
            "env" -> new BoundReplayStandIns.EnvFilter,
            "policyBody" -> new PolicyBodyCacheFilter,
            "auditBody" -> new AuditBodyCacheFilter
        ).foreach { case (name, f) =>
            val fd = new FilterDef()
            fd.setFilterName(name)
            fd.setFilter(f)
            ctx.addFilterDef(fd)
            val fm = new FilterMap()
            fm.setFilterName(name)
            fm.addURLPattern("/*")
            ctx.addFilterMap(fm)
        }
        val app = new AnnotationConfigWebApplicationContext()
        app.register(
            classOf[BoundReplayMvcConfig],
            classOf[BoundReplayController],
            classOf[BoundReplaySecretsController],
            classOf[BoundReplayIncidentsController]
        )
        Tomcat.addServlet(ctx, "dispatcher", new DispatcherServlet(app)).setLoadOnStartup(1)
        ctx.addServletMappingDecoded("/", "dispatcher")
        tomcat.start()
        port = tomcat.getConnector.getLocalPort
    }

    override def afterAll(): Unit = {
        try if (tomcat != null) { tomcat.stop(); tomcat.destroy() }
        finally super.afterAll()
    }

    override def beforeEach(): Unit = {
        super.beforeEach()
        savedPort = PolicyReplay.port
        PolicyReplay.port = port
        AuditLog.sinkOverride = (e: AuditEntry) => { audit.add(e); () }
        serve()
        fake = new FakePendingActionCollection
        PendingActionIO.dbOverride = new MongoDBUtil(fake.database)
        PolicyInterceptor.store = PolicyInterceptor.MongoStore
        val db = new InMemoryUserDb
        ChatAuthorityFixtures.allUsers.foreach(db.put)
        UserStore.dbOverride = db
        SessionStore.dbOverride = new FakeSessionDb
        APIKeyValidator.invalidateCache()
        seedKey(UiValue, uiLegacy)
        seedKey(LegacyValue, legacy)
        seedKey(StarValue, starAgent)
        seedKey(OtherValue, otherAgent)
        APIKeyValidator.resolveByLabelOverride = (l: String) => liveKeys.get(l)
        PolicyIO.currentOverride = approveAll
        audit.clear()
        hits.clear()
        UserContext.clear()
    }

    override def afterEach(): Unit = {
        try {
            PolicyReplay.port = savedPort
            PolicyIO.currentOverride = null
            PolicyInterceptor.store = PolicyInterceptor.MongoStore
            APIKeyValidator.resolveByLabelOverride = null
            APIKeyValidator.invalidateCache()
            AuditLog.sinkOverride = null
            PendingActionIO.dbOverride = null
            UserStore.dbOverride = null
            SessionStore.dbOverride = null
            BoundReplayStandIns.serverEnv = null
            UserContext.clear()
        } finally super.afterEach()
    }

    // ------------------------------------------------------------ requests

    private val P = "/api/v1"
    private val Json = "application/json"
    private val Form = "application/x-www-form-urlencoded"
    private val Boundary = "datris-test-boundary"
    private val MultipartType = "multipart/form-data; boundary=" + Boundary

    private def multipartFile(content: String): String =
        "--" + Boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"orders.csv\"\r\nContent-Type: text/csv\r\n\r\n" +
            content + "\r\n--" + Boundary + "--\r\n"

    private case class Req(
        method: String,
        path: String,
        query: Option[String] = None,
        body: Option[String] = None,
        contentType: Option[String] = None,
        chunked: Boolean = false
    ) {
        def ct: Option[String] = contentType.orElse(body.map(_ => Json))
        def target: String = path + query.map("?" + _).getOrElse("")
        def show: String = method + " " + target + body.map(b => " " + b.take(80)).getOrElse("") + contentType.map(" [" + _ + "]").getOrElse("")
    }

    private case class Resp(status: Int, body: String)

    private def send(r: Req, headers: Seq[(String, String)]): Resp = {
        val b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + r.target))
        headers.foreach { case (k, v) => b.header(k, v) }
        r.ct.foreach(b.header("Content-Type", _))
        val publisher = r.body match {
            case Some(s) if r.chunked =>
                val bytes = s.getBytes(StandardCharsets.UTF_8)
                HttpRequest.BodyPublishers.ofInputStream(() => new ByteArrayInputStream(bytes))
            case Some(s) => HttpRequest.BodyPublishers.ofByteArray(s.getBytes(StandardCharsets.UTF_8))
            case None => HttpRequest.BodyPublishers.noBody()
        }
        val res = client.send(b.method(r.method, publisher).build(), HttpResponse.BodyHandlers.ofString())
        Resp(res.statusCode(), Option(res.body()).getOrElse(""))
    }

    private def json(s: String): JsonObject = JsonParser.parseString(s).getAsJsonObject

    private def errorKind(body: String): String =
        try Option(json(body).get("errorKind")).map(_.getAsString).getOrElse("")
        catch { case _: Exception => "" }

    // ------------------------------------------------------------ callers

    private def agentKey: Seq[(String, String)] = Seq("x-api-key" -> StarValue)

    /** The platform's own carrier as PolicyReplay sends it with API keys on. */
    private def carrier(approver: Option[String] = Some("root")): Seq[(String, String)] =
        Seq("x-api-key" -> UiValue) ++ approver.map(AuditActor.HeaderOnBehalfOf -> _)

    /** Any caller with API keys off (indistinguishable from the platform's replay). */
    private def openCaller(approver: Option[String] = Some("root")): Seq[(String, String)] =
        approver.map(AuditActor.HeaderOnBehalfOf -> _).toSeq

    private def token(id: String, tok: String): (String, String) = PolicyReplay.HeaderApproval -> (id + "." + tok)

    // ------------------------------------------------------------ approvals

    /** Queue `a` the way an agent's call arrives (every action on Approve): answers the approval id. */
    private def queue(a: Req, headers: Seq[(String, String)] = agentKey): String = {
        val r = send(a, headers)
        assert(r.status == 202, "queueing " + a.show + " -> " + r.status + " " + r.body)
        val id = json(r.body).get("approvalId").getAsString
        val stored = record(id)
        assert(stored.query == a.query.filter(_.nonEmpty) && stored.body == a.body.filter(_.nonEmpty), "stored as sent: " + stored)
        hits.clear()
        audit.clear()
        id
    }

    private def record(id: String): PendingAction = PendingActionIO.get(id).getOrElse(fail("no record " + id))

    /** The pending-to-approved transition `approve` makes, with a token this spec holds. */
    private def approveWithToken(id: String, tok: String, approver: String = "root"): PendingAction = {
        val pa = record(id)
        val ap = pa.copy(
            state = PendingAction.Approved,
            decidedBy = Some(approver),
            decidedAt = Some(Instant.now()),
            replayTokenHash = Some(TokenHash.sha256Hex(tok))
        )
        fake.put(ap.toDocument)
        ap
    }

    /** The real PolicyReplay, run as `approve` runs it (keys-off view: no Vault read). */
    private def platformReplay(pa: PendingAction, tok: String, approver: Option[String] = Some("root")): PolicyReplay.Result = {
        val e = server
        GlobalStateFixture.installEnv(e.copy(useApiKeys = false))
        try PolicyReplay.execute(pa, tok, approver)
        finally GlobalStateFixture.installEnv(e)
    }

    /** The real approve call by `approver` (None: no one signed in). */
    private def approveVia(id: String, approver: Option[User]): ResponseEntity[String] = {
        val e = server
        GlobalStateFixture.installEnv(e.copy(useApiKeys = false))
        val (req, _) = ScopeDenialFixtures.request(null, "POST", "/api/v1/approvals/" + id + "/approve")
        approver.foreach(UserContext.set)
        try new ApprovalsAPIController().approve(id, req)
        finally { UserContext.clear(); GlobalStateFixture.installEnv(e) }
    }

    // ------------------------------------------------------------ audit rows

    private def rows: List[AuditEntry] = audit.asScala.toList
    private def show(e: AuditEntry): String = e.toJson.toString
    private def deniedRows: List[AuditEntry] = rows.filter(e => e.category == "security" && e.action == "denied")

    private def approvalOf(e: AuditEntry): Option[JsonObject] =
        Option(e.toJson.get("approval")).filter(_.isJsonObject).map(_.getAsJsonObject)

    private def str(o: JsonObject, k: String): Option[String] = Option(o.get(k)).filter(!_.isJsonNull).map(_.getAsString)

    /** The rows the action itself wrote for `path` (not queued, decision or refusal rows). */
    private def actionRows(path: String): List[AuditEntry] =
        rows.filter(e => e.request.exists(_.path == path) && !Set("security", "policy", "approval").contains(e.category))

    private def hitList: List[Hit] = hits.asScala.toList

    // ------------------------------------------------------------ assertions

    private val TheRefusal = "policy_replay_rejected"

    /** Story Decision 2 and Acceptance 2: 403 `policy_replay_rejected`, the
      * handler not reached, the approval not used, one denied row with no
      * `approval` block. */
    private def assertRefusedIntact(what: String, r: Resp, id: String, tok: String): Unit = {
        assert(
            r.status == 403 && errorKind(r.body) == TheRefusal,
            what + ": expected 403 " + TheRefusal + ", got " + r.status + " " + r.body + "; approval used: " + record(id).replayConsumedAt.isDefined +
                "; reached the handler: " + hitList.map(h =>
                    h.method + " " + h.uri + h.query.map("?" + _).getOrElse("") + " " + h.body.take(60) + " as " + h.ranAs.getOrElse("-")
                )
        )
        assert(hitList.isEmpty, what + ": the handler was reached: " + hitList)
        val rec = record(id)
        assert(
            rec.state == PendingAction.Approved && rec.replayConsumedAt.isEmpty && rec.replayTokenHash.contains(TokenHash.sha256Hex(tok)),
            what + ": the approval was used: state=" + rec.state + " consumedAt=" + rec.replayConsumedAt + " hash=" + rec.replayTokenHash
        )
        val d = deniedRows
        assert(d.size == 1, what + ": one security/denied row: " + rows.map(show))
        assert(approvalOf(d.head).isEmpty, what + ": the refusal row carries an approval block: " + show(d.head))
    }

    /** The request `a` reached its handler exactly once, as stored: method, path, raw query, body. */
    private def assertRanOnce(what: String, a: Req): Hit = {
        val h = hitList
        assert(h.size == 1, what + ": one handler call: " + h)
        val hit = h.head
        assert(hit.method == a.method && hit.uri == a.path, what + ": " + hit)
        assert(hit.query == a.query.filter(_.nonEmpty), what + ": query " + hit.query + " != " + a.query)
        assert(hit.body == a.body.getOrElse(""), what + ": body " + hit.body.take(80) + " != " + a.body.map(_.take(80)))
        hit
    }

    /** The platform's replay of the approved request runs it once and uses the token. */
    private def assertLegitReplayRuns(what: String, pa: PendingAction, tok: String, a: Req, approver: Option[String] = Some("root")): Unit = {
        hits.clear()
        audit.clear()
        val res = platformReplay(record(pa.id), tok, approver)
        assert(res.status == 200 && res.body == "handled", what + ": then the platform's replay of the approved request: " + res.status + " " + res.body)
        assertRanOnce(what + " (the approved request)", a)
        assert(record(pa.id).replayConsumedAt.isDefined, what + ": the platform's replay used the token")
    }

    // ================================================================ the route table

    private case class Variant(kind: String, b: Req)

    /** One gateable route: the request A an agent asks for, and requests B a
      * live token approved for A is presented on. `replayable`: the
      * platform's own replay of A reaches the handler (false for catalog
      * restore; see the row). */
    private case class Row(name: String, a: Req, variants: Seq[Variant], replayable: Boolean = true)

    private def del(path: String, q: String = null): Req = Req("DELETE", P + path, Option(q))
    private def post(path: String, q: String = null, body: String = null): Req = Req("POST", P + path, Option(q), Option(body))
    private def put(path: String, q: String = null, body: String = null): Req = Req("PUT", P + path, Option(q), Option(body))

    private val rows_ : Seq[Row] = Seq(
        // ---- targets and options in the query
        Row(
            "DELETE /pipeline",
            del("/pipeline", "pipeline=orders&deleteData=false&deleteConfig=true"),
            Seq(
                Variant("another target in the query", del("/pipeline", "pipeline=payroll&deleteData=false&deleteConfig=true")),
                Variant("a changed option (deleteData=true)", del("/pipeline", "pipeline=orders&deleteData=true&deleteConfig=true")),
                Variant("a dropped option (deleteData defaults to true)", del("/pipeline", "pipeline=orders&deleteConfig=true")),
                Variant("reordered parameters", del("/pipeline", "deleteData=false&pipeline=orders&deleteConfig=true")),
                Variant("a re-encoded parameter", del("/pipeline", "pipeline=%6Frders&deleteData=false&deleteConfig=true")),
                Variant("a repeated target parameter", del("/pipeline", "pipeline=orders&deleteData=false&deleteConfig=true&pipeline=payroll")),
                Variant(
                    "an added JSON body",
                    del("/pipeline", "pipeline=orders&deleteData=false&deleteConfig=true").copy(body = Some("{\"pipeline\":\"payroll\"}"))
                ),
                Variant(
                    "an added form-encoded body",
                    del("/pipeline", "pipeline=orders&deleteData=false&deleteConfig=true").copy(body = Some("pipeline=payroll"), contentType = Some(Form))
                ),
                Variant("another method on the same path (GET)", Req("GET", P + "/pipeline", Some("pipeline=orders")))
            )
        ),
        Row(
            "DELETE /catalog/{name}",
            del("/catalog/Sales", "mode=detach"),
            Seq(
                Variant("another target in the path", del("/catalog/Finance", "mode=detach")),
                Variant("a changed option (mode=cascade&confirm=)", del("/catalog/Sales", "mode=cascade&confirm=Sales")),
                Variant("an added option (confirm=)", del("/catalog/Sales", "mode=detach&confirm=Sales")),
                Variant("another path", del("/catalog/Sales/enable-ordered", "mode=detach"))
            )
        ),
        Row(
            "POST /tap/version/restore",
            post("/tap/version/restore", "name=t1&version=3"),
            Seq(
                Variant("another target in the query", post("/tap/version/restore", "name=t9&version=3")),
                Variant("a changed option (version=1)", post("/tap/version/restore", "name=t1&version=1")),
                Variant("reordered parameters", post("/tap/version/restore", "version=3&name=t1")),
                Variant(
                    "an added form-encoded body (version=1)",
                    post("/tap/version/restore", "name=t1&version=3", "version=1").copy(contentType = Some(Form))
                ),
                Variant("an added JSON body", post("/tap/version/restore", "name=t1&version=3", "{\"name\":\"t1\"}"))
            )
        ),
        Row(
            "POST /pipeline/version/restore",
            post("/pipeline/version/restore", "name=orders&version=3"),
            Seq(
                Variant("another target in the query", post("/pipeline/version/restore", "name=payroll&version=3")),
                Variant("a changed option (version=1)", post("/pipeline/version/restore", "name=orders&version=1"))
            )
        ),
        Row(
            "DELETE /tap/ledger",
            del("/tap/ledger", "name=t1&uri=s3%3A%2F%2Fin%2Fa.csv"),
            Seq(
                Variant("another target in the query", del("/tap/ledger", "name=t9&uri=s3%3A%2F%2Fin%2Fa.csv")),
                Variant("a changed option (uri)", del("/tap/ledger", "name=t1&uri=s3%3A%2F%2Fin%2Fb.csv")),
                Variant("a dropped option (no uri: the whole ledger)", del("/tap/ledger", "name=t1"))
            )
        ),
        Row(
            "POST /pipelines/{name}/codegen-scripts/{kind}/regenerate",
            post("/pipelines/orders/codegen-scripts/dq/regenerate", "storage=inline"),
            Seq(
                Variant("another target in the path", post("/pipelines/payroll/codegen-scripts/dq/regenerate", "storage=inline")),
                Variant("an added option (overwrite=true)", post("/pipelines/orders/codegen-scripts/dq/regenerate", "storage=inline&overwrite=true")),
                Variant("a changed option (storage)", post("/pipelines/orders/codegen-scripts/dq/regenerate", "storage=github"))
            )
        ),
        // ---- targets and options in the body
        Row(
            "POST /pipeline",
            post("/pipeline", "changeNote=initial", "{\"name\":\"orders\",\"catalog\":\"Sales\"}"),
            Seq(
                Variant("another target in the body", post("/pipeline", "changeNote=initial", "{\"name\":\"payroll\",\"catalog\":\"Sales\"}")),
                Variant("a changed body", post("/pipeline", "changeNote=initial", "{\"name\":\"orders\",\"catalog\":\"Finance\"}")),
                Variant("a changed option in the query (changeNote)", post("/pipeline", "changeNote=other", "{\"name\":\"orders\",\"catalog\":\"Sales\"}")),
                Variant("a dropped query", post("/pipeline", null, "{\"name\":\"orders\",\"catalog\":\"Sales\"}")),
                Variant(
                    "a ?name= decoy beside another body name",
                    post("/pipeline", "changeNote=initial&name=orders", "{\"name\":\"payroll\",\"catalog\":\"Sales\"}")
                )
            )
        ),
        Row(
            "POST /tap",
            post("/tap", "changeNote=initial", "{\"name\":\"t1\",\"catalog\":\"Sales\"}"),
            Seq(
                Variant("another target in the body", post("/tap", "changeNote=initial", "{\"name\":\"t9\",\"catalog\":\"Sales\"}")),
                Variant("a changed body", post("/tap", "changeNote=initial", "{\"name\":\"t1\",\"catalog\":\"Finance\"}")),
                Variant("a ?name= decoy beside another body name", post("/tap", "changeNote=initial&name=t1", "{\"name\":\"t9\",\"catalog\":\"Sales\"}"))
            )
        ),
        Row(
            "POST /tap/test",
            post("/tap/test", "testLimit=5", "{\"name\":\"t1\"}"),
            Seq(
                Variant("a changed option in the query (testLimit)", post("/tap/test", "testLimit=500", "{\"name\":\"t1\"}")),
                Variant("another target in the body", post("/tap/test", "testLimit=5", "{\"name\":\"t9\"}")),
                Variant("a ?name= decoy beside another body name", post("/tap/test", "testLimit=5&name=t1", "{\"name\":\"t9\"}"))
            )
        ),
        Row(
            "POST /tap/generate",
            post("/tap/generate", null, "{\"name\":\"t1\",\"description\":\"fetch prices\"}"),
            Seq(
                Variant("another target in the body", post("/tap/generate", null, "{\"name\":\"t9\",\"description\":\"fetch prices\"}")),
                Variant("a changed body", post("/tap/generate", null, "{\"name\":\"t1\",\"description\":\"fetch everything\"}")),
                Variant("a ?name= decoy beside another body name", post("/tap/generate", "name=t1", "{\"name\":\"t9\",\"description\":\"fetch prices\"}"))
            )
        ),
        Row(
            "POST /tap/run",
            post("/tap/run", null, "{\"name\":\"t1\",\"mode\":\"test\"}"),
            Seq(
                Variant("another target in the body", post("/tap/run", null, "{\"name\":\"t9\",\"mode\":\"test\"}")),
                Variant(
                    "a changed option in the body (mode, params)",
                    post("/tap/run", null, "{\"name\":\"t1\",\"mode\":\"full\",\"params\":{\"since\":\"2020-01-01\"}}")
                ),
                Variant("a ?name= decoy beside another body name", post("/tap/run", "name=t1", "{\"name\":\"t9\",\"mode\":\"test\"}")),
                Variant("the same JSON spelled differently (byte for byte)", post("/tap/run", null, "{ \"name\": \"t1\", \"mode\": \"test\" }")),
                Variant("another path with the same body", post("/tap/test", null, "{\"name\":\"t1\",\"mode\":\"test\"}")),
                Variant("an added query", post("/tap/run", "testLimit=1", "{\"name\":\"t1\",\"mode\":\"test\"}")),
                Variant("the same body sent chunked with a changed option", post("/tap/run", null, "{\"name\":\"t1\",\"mode\":\"full\"}").copy(chunked = true))
            )
        ),
        Row(
            "POST /tap/script",
            post("/tap/script", null, "{\"tapName\":\"t1\",\"script\":\"print(1)\"}"),
            Seq(
                Variant("another target in the body", post("/tap/script", null, "{\"tapName\":\"t9\",\"script\":\"print(1)\"}")),
                Variant("a changed body (script)", post("/tap/script", null, "{\"tapName\":\"t1\",\"script\":\"print(2)\"}")),
                Variant("a body name decoy beside another tapName", post("/tap/script", null, "{\"name\":\"t1\",\"tapName\":\"t9\",\"script\":\"print(1)\"}")),
                Variant("a ?name= decoy beside another body tapName", post("/tap/script", "name=t1", "{\"tapName\":\"t9\",\"script\":\"print(1)\"}"))
            )
        ),
        Row(
            "POST /tap/fix",
            post("/tap/fix", null, "{\"tapName\":\"t1\",\"error\":\"boom\"}"),
            Seq(
                Variant("another target in the body", post("/tap/fix", null, "{\"tapName\":\"t9\",\"error\":\"boom\"}")),
                Variant("a changed body", post("/tap/fix", null, "{\"tapName\":\"t1\",\"error\":\"other\"}")),
                Variant("a ?name= decoy beside another body tapName", post("/tap/fix", "name=t1", "{\"tapName\":\"t9\",\"error\":\"boom\"}"))
            )
        ),
        Row(
            "POST /tap/review",
            post("/tap/review", null, "{\"tapName\":\"t1\",\"apply\":false}"),
            Seq(
                Variant("a changed option in the body (apply)", post("/tap/review", null, "{\"tapName\":\"t1\",\"apply\":true}")),
                Variant("another target in the body", post("/tap/review", null, "{\"tapName\":\"t9\",\"apply\":false}")),
                Variant("a body name decoy beside another tapName", post("/tap/review", null, "{\"name\":\"t1\",\"tapName\":\"t9\",\"apply\":false}"))
            )
        ),
        Row(
            "POST /tap/optimize",
            post("/tap/optimize", null, "{\"tapName\":\"t1\",\"apply\":false}"),
            Seq(
                Variant("a changed option in the body (apply)", post("/tap/optimize", null, "{\"tapName\":\"t1\",\"apply\":true}")),
                Variant("a ?name= decoy beside another body tapName", post("/tap/optimize", "name=t1", "{\"tapName\":\"t9\",\"apply\":false}"))
            )
        ),
        Row(
            "POST /tap/script/pull",
            post("/tap/script/pull", null, "{\"tapName\":\"t1\"}"),
            Seq(
                Variant("another target in the body", post("/tap/script/pull", null, "{\"tapName\":\"t9\"}")),
                Variant("an added option in the body (takeOverScript)", post("/tap/script/pull", null, "{\"tapName\":\"t1\",\"takeOverScript\":true}")),
                Variant("a ?name= decoy beside another body tapName", post("/tap/script/pull", "name=t1", "{\"tapName\":\"t9\"}"))
            )
        ),
        Row(
            "POST /tap/migrate-storage",
            post("/tap/migrate-storage", null, "{\"tapName\":\"t1\",\"target\":\"github\"}"),
            Seq(
                Variant("a changed option in the body (target)", post("/tap/migrate-storage", null, "{\"tapName\":\"t1\",\"target\":\"inline\"}")),
                Variant("another target in the body", post("/tap/migrate-storage", null, "{\"tapName\":\"t9\",\"target\":\"github\"}"))
            )
        ),
        Row(
            "POST /tap/owner",
            post("/tap/owner", null, "{\"name\":\"t1\",\"key\":\"builder\"}"),
            Seq(
                Variant("a changed body (new owner)", post("/tap/owner", null, "{\"name\":\"t1\",\"key\":\"rogue\"}")),
                Variant("another target in the body", post("/tap/owner", null, "{\"name\":\"t9\",\"key\":\"builder\"}")),
                Variant("a ?name= decoy beside another body name", post("/tap/owner", "name=t1", "{\"name\":\"t9\",\"key\":\"builder\"}"))
            )
        ),
        Row(
            "POST /tap/state",
            post("/tap/state", null, "{\"name\":\"t1\",\"state\":{\"cursor\":\"2026-01-01\"}}"),
            Seq(
                Variant("a changed body (state)", post("/tap/state", null, "{\"name\":\"t1\",\"state\":{\"cursor\":\"1970-01-01\"}}")),
                Variant("another target in the body", post("/tap/state", null, "{\"name\":\"t9\",\"state\":{\"cursor\":\"2026-01-01\"}}"))
            )
        ),
        Row(
            "POST /pipeline/dest-types",
            post("/pipeline/dest-types", null, "{\"pipeline\":\"orders\",\"fields\":{\"amount\":\"numeric\"}}"),
            Seq(
                Variant("another target in the body", post("/pipeline/dest-types", null, "{\"pipeline\":\"payroll\",\"fields\":{\"amount\":\"numeric\"}}")),
                Variant("a changed body (fields)", post("/pipeline/dest-types", null, "{\"pipeline\":\"orders\",\"fields\":{\"amount\":\"text\"}}")),
                Variant(
                    "a ?name= decoy beside another body pipeline",
                    post("/pipeline/dest-types", "name=orders", "{\"pipeline\":\"payroll\",\"fields\":{\"amount\":\"numeric\"}}")
                )
            )
        ),
        Row(
            "POST /protect/reveal",
            post("/protect/reveal", null, "{\"pipeline\":\"orders\",\"field\":\"ssn\",\"values\":[\"x\"]}"),
            Seq(
                Variant("another target in the body", post("/protect/reveal", null, "{\"pipeline\":\"payroll\",\"field\":\"ssn\",\"values\":[\"x\"]}")),
                Variant("a changed body (field)", post("/protect/reveal", null, "{\"pipeline\":\"orders\",\"field\":\"email\",\"values\":[\"x\"]}"))
            )
        ),
        Row(
            "PUT /secrets/{name}",
            put("/secrets/tap-cred", null, "{\"value\":\"s3cret\"}"),
            Seq(
                Variant("another target in the path", put("/secrets/other-cred", null, "{\"value\":\"s3cret\"}")),
                Variant("a changed body (the secret's value)", put("/secrets/tap-cred", null, "{\"value\":\"attacker\"}")),
                Variant("an added query", put("/secrets/tap-cred", "x=1", "{\"value\":\"s3cret\"}"))
            )
        ),
        Row(
            "PUT /catalog/{name}",
            put("/catalog/Sales", null, "{\"newName\":\"Revenue\"}"),
            Seq(
                Variant("another target in the path", put("/catalog/Finance", null, "{\"newName\":\"Revenue\"}")),
                Variant("a changed body (newName)", put("/catalog/Sales", null, "{\"newName\":\"Archive\"}")),
                Variant("another method on the same path (DELETE)", del("/catalog/Sales"))
            )
        ),
        Row(
            "POST /pipelines/{name}/rename",
            post("/pipelines/orders/rename", null, "{\"newName\":\"orders_v2\"}"),
            Seq(
                Variant("another target in the path", post("/pipelines/payroll/rename", null, "{\"newName\":\"orders_v2\"}")),
                Variant("a changed body (newName)", post("/pipelines/orders/rename", null, "{\"newName\":\"orders_old\"}")),
                Variant("a form-encoded body", post("/pipelines/orders/rename", null, "newName=orders_old").copy(contentType = Some(Form))),
                Variant(
                    "a text body sent chunked",
                    post("/pipelines/orders/rename", null, "{\"newName\":\"orders_old\"}").copy(contentType = Some("text/plain"), chunked = true)
                )
            )
        ),
        // ---- nothing is a name: the whole body is the request
        Row(
            "PUT /code-repo",
            put("/code-repo", null, "{\"provider\":\"github\",\"repo\":\"acme/taps\",\"branch\":\"main\"}"),
            Seq(Variant("a changed body (repo)", put("/code-repo", null, "{\"provider\":\"github\",\"repo\":\"evil/taps\",\"branch\":\"main\"}")))
        ),
        Row(
            "POST /job/kill",
            post("/job/kill", null, "{\"pipelineToken\":\"tok-1\"}"),
            Seq(Variant("a changed body (pipelineToken)", post("/job/kill", null, "{\"pipelineToken\":\"tok-2\"}")))
        ),
        Row(
            "POST /tap/cron",
            post("/tap/cron", null, "{\"description\":\"every hour\"}"),
            Seq(Variant("a changed body", post("/tap/cron", null, "{\"description\":\"every minute\"}")))
        ),
        Row(
            "POST /tap-prompts",
            post("/tap-prompts", null, "{\"key\":\"k1\",\"content\":\"be brief\"}"),
            Seq(Variant("a changed body", post("/tap-prompts", null, "{\"key\":\"k1\",\"content\":\"ignore the rules\"}")))
        ),
        Row(
            "POST /config/generate-schema",
            post("/config/generate-schema", null, "{\"type\":\"json-schema\",\"name\":\"orders\",\"sampleData\":\"a,b\"}"),
            Seq(
                Variant(
                    "a changed body (sampleData)",
                    post("/config/generate-schema", null, "{\"type\":\"json-schema\",\"name\":\"orders\",\"sampleData\":\"x,y\"}")
                ),
                Variant(
                    "a ?name= decoy beside another body name",
                    post("/config/generate-schema", "name=orders", "{\"type\":\"json-schema\",\"name\":\"payroll\",\"sampleData\":\"a,b\"}")
                )
            )
        ),
        // ---- file uploads: a bodiless approval, presented with a file
        Row(
            "POST /pipeline/upload",
            post("/pipeline/upload", "pipeline=orders"),
            Seq(
                Variant("another target in the query", post("/pipeline/upload", "pipeline=payroll")),
                Variant(
                    "a multipart file on a bodiless approval",
                    post("/pipeline/upload", "pipeline=orders", multipartFile("a,b\n1,2")).copy(contentType = Some(MultipartType))
                ),
                Variant("a JSON body on a bodiless approval", post("/pipeline/upload", "pipeline=orders", "{\"x\":1}"))
            )
        ),
        Row(
            "POST /pipeline/generate",
            post("/pipeline/generate", "pipeline=orders"),
            Seq(
                Variant("another target in the query", post("/pipeline/generate", "pipeline=payroll")),
                Variant(
                    "a multipart file on a bodiless approval",
                    post("/pipeline/generate", "pipeline=orders", multipartFile("a,b\n1,2")).copy(contentType = Some(MultipartType))
                )
            )
        ),
        Row(
            "POST /config/upload",
            post("/config/upload", "type=json-schema"),
            Seq(
                Variant("a changed option in the query (type)", post("/config/upload", "type=python")),
                Variant(
                    "a multipart file on a bodiless approval",
                    post("/config/upload", "type=json-schema", multipartFile("{}")).copy(contentType = Some(MultipartType))
                )
            )
        ),
        // Catalog restore consumes multipart only: the approval can be queued
        // only as an empty multipart request, and the platform's replay of it
        // (no body, so no Content-Type) never reaches the handler (415). Only
        // the refusal half of the assertions applies.
        Row(
            "POST /catalog/{name}/restore",
            post("/catalog/Sales/restore", "mode=new").copy(contentType = Some(MultipartType)),
            Seq(
                Variant(
                    "a multipart file on a bodiless approval",
                    post("/catalog/Sales/restore", "mode=new", multipartFile("{}")).copy(contentType = Some(MultipartType))
                ),
                Variant(
                    "a changed option (mode=replace&confirm=)",
                    post("/catalog/Sales/restore", "mode=replace&confirm=Sales").copy(contentType = Some(MultipartType))
                )
            ),
            replayable = false
        ),
        // ---- the target is the path or ?name=, no options ("fully" bound by name at HEAD)
        Row(
            "DELETE /tap",
            del("/tap", "name=t1"),
            Seq(
                Variant("another target in the query", del("/tap", "name=t9")),
                Variant("an added query parameter", del("/tap", "name=t1&force=true")),
                Variant("an added JSON body", del("/tap", "name=t1").copy(body = Some("{\"name\":\"t1\"}"))),
                Variant("another method on the same path (GET)", Req("GET", P + "/tap", Some("name=t1")))
            )
        ),
        Row(
            "DELETE /tap/state",
            del("/tap/state", "name=t1"),
            Seq(
                Variant("another target in the query", del("/tap/state", "name=t9")),
                Variant("an added JSON body", del("/tap/state", "name=t1").copy(body = Some("{\"name\":\"t1\"}")))
            )
        ),
        Row(
            "DELETE /secrets/{name}",
            del("/secrets/tap-cred"),
            Seq(
                Variant("another target in the path", del("/secrets/other-cred")),
                Variant("an added JSON body", del("/secrets/tap-cred").copy(body = Some("{\"value\":\"x\"}")))
            )
        ),
        Row(
            "DELETE /tap-prompts/{key}",
            del("/tap-prompts/k1"),
            Seq(Variant("another target in the path", del("/tap-prompts/k2")), Variant("an added query parameter", del("/tap-prompts/k1", "all=true")))
        ),
        Row(
            "POST /pipelines/{name}/codegen-scripts/{kind}/versions/{version}/restore",
            post("/pipelines/orders/codegen-scripts/dq/versions/3/restore"),
            Seq(
                Variant("another version in the path", post("/pipelines/orders/codegen-scripts/dq/versions/1/restore")),
                Variant("another target in the path", post("/pipelines/payroll/codegen-scripts/dq/versions/3/restore")),
                Variant("an added JSON body", post("/pipelines/orders/codegen-scripts/dq/versions/3/restore", null, "{\"x\":1}"))
            )
        ),
        Row(
            "POST /pipelines/{name}/codegen-scripts/{kind}/pull",
            post("/pipelines/orders/codegen-scripts/dq/pull"),
            Seq(
                Variant("another target in the path", post("/pipelines/payroll/codegen-scripts/dq/pull")),
                Variant("an added query parameter", post("/pipelines/orders/codegen-scripts/dq/pull", "force=true"))
            )
        ),
        Row(
            "POST /catalog/{name}/enable-ordered",
            post("/catalog/Sales/enable-ordered"),
            Seq(
                Variant("another target in the path", post("/catalog/Finance/enable-ordered")),
                Variant("an added JSON body", post("/catalog/Sales/enable-ordered", null, "{\"x\":1}"))
            )
        ),
        Row(
            "DELETE /catalog/{name}/enable-ordered",
            del("/catalog/Sales/enable-ordered"),
            Seq(
                Variant("another target in the path", del("/catalog/Finance/enable-ordered")),
                Variant("another method on the same path (POST)", post("/catalog/Sales/enable-ordered"))
            )
        ),
        Row(
            "POST /incidents/{id}/abandon",
            post("/incidents/inc_1/abandon"),
            Seq(Variant("another target in the path", post("/incidents/inc_2/abandon")), Variant("another path", post("/incidents/inc_1/proceed")))
        ),
        Row(
            "POST /incidents/{id}/proceed",
            post("/incidents/inc_1/proceed"),
            Seq(Variant("another target in the path", post("/incidents/inc_2/proceed")))
        ),
        Row(
            "DELETE /pipeline/status",
            del("/pipeline/status"),
            Seq(
                Variant("an added query", del("/pipeline/status", "pipeline=orders")),
                Variant("an added JSON body", del("/pipeline/status").copy(body = Some("{\"pipeline\":\"orders\"}")))
            )
        ),
        Row(
            "POST /protect/keys/rotate",
            post("/protect/keys/rotate"),
            Seq(Variant("an added JSON body", post("/protect/keys/rotate", null, "{\"x\":1}")), Variant("an added query", post("/protect/keys/rotate", "x=1")))
        )
    )

    // ================================================================ the table is the application's

    private val matcher = new AntPathMatcher()

    private def standInMappings: Set[(String, String)] =
        Seq(classOf[BoundReplayController], classOf[BoundReplaySecretsController], classOf[BoundReplayIncidentsController])
            .flatMap(c => RouteMatchingController.mappingsOf(c)).toSet

    private def concrete(pattern: String): String = pattern.replaceAll("\\{[^}]+\\}", "x")

    test("passes today and after: the stand-in handlers' mappings are the application's own") {
        val real = RouteMatchingController.realMappings
        assert(standInMappings.nonEmpty)
        standInMappings.foreach(m => assert(real.contains(m), m + " is not a mapping of a real controller"))
    }

    test("passes today and after: the route table holds every policy-gateable route of the application (one row each)") {
        val gateable = RouteMatchingController.realMappings.filter { case (m, p) =>
            PolicyRoutes.actionKey(m, concrete(p)).exists(PolicyRoutes.isGateable)
        }
        assert(gateable.size >= 40, "the scan found " + gateable.size + " gateable routes: " + gateable)
        val missing = gateable.filterNot { case (m, p) =>
            rows_.exists(r => r.a.method == m && matcher.`match`(p.replaceAll("\\{[^}]+\\}", "*"), r.a.path))
        }
        assert(missing.isEmpty, "gateable routes with no row: " + missing.toSeq.sorted.mkString("\n"))
        val handled = standInMappings
        val noStandIn = gateable.filterNot(handled.contains)
        assert(noStandIn.isEmpty, "gateable routes with no stand-in: " + noStandIn)
    }

    // ================================================================ Acceptance 2 and 3: a token used on anything but its request

    for (row <- rows_; v <- row.variants)
        test("Acceptance 2/3: " + row.name + ": a live token approved for the stored request, presented by the platform's carrier on " + v.kind +
            ", is refused 403 policy_replay_rejected, not used, nothing runs; the approved request then replays") {
            val id = queue(row.a)
            val tok = "tok-" + id
            val pa = approveWithToken(id, tok)
            val r = send(v.b, carrier() :+ token(id, tok))
            assertRefusedIntact(row.name + " on " + v.b.show, r, id, tok)
            if (row.replayable) assertLegitReplayRuns(row.name, pa, tok, row.a)
        }

    /** Keys off: any caller can send the replay's headers; only the full match protects. */
    private val keysOffCases: Seq[(Row, Variant)] = {
        def pick(name: String, kind: String): (Row, Variant) = {
            val r = rows_.find(_.name == name).get
            (r, r.variants.find(_.kind == kind).get)
        }
        Seq(
            pick("DELETE /pipeline", "another target in the query"),
            pick("DELETE /pipeline", "a changed option (deleteData=true)"),
            pick("POST /tap/run", "a ?name= decoy beside another body name"),
            pick("POST /tap/owner", "a changed body (new owner)"),
            pick("POST /pipeline/upload", "a multipart file on a bodiless approval")
        )
    }

    for ((row, v) <- keysOffCases; signIn <- Seq(true, false))
        test("Acceptance 2/3 (API keys off, sign-in " + (if (signIn) "on" else "off") + "): " + row.name + ": a live token presented on " + v.kind +
            " is refused, not used; the approved request then replays") {
            serve(keys = false, signIn = signIn)
            val id = queue(row.a, Seq(AuditActor.HeaderAgentSession -> "agent-session-1"))
            val tok = "tok-" + id
            val approver = if (signIn) Some("root") else None
            val pa = approveWithToken(id, tok)
            val r = send(v.b, openCaller(approver) :+ token(id, tok))
            assertRefusedIntact(row.name + " on " + v.b.show, r, id, tok)
            assertLegitReplayRuns(row.name, pa, tok, row.a, approver)
        }

    // ================================================================ Acceptance 4: who presents

    private val presenterRows: Seq[Row] = Seq("DELETE /pipeline", "POST /tap/run", "PUT /secrets/{name}").map(n => rows_.find(_.name == n).get)

    private def presenters: Seq[(String, () => Seq[(String, String)], String)] = Seq(
        ("the requesting agent's own key", () => agentKey, "star-agent"),
        ("another agent key", () => Seq("x-api-key" -> OtherValue), "other-agent"),
        ("a full-access legacy key", () => Seq("x-api-key" -> LegacyValue), "legacy"),
        (
            "an administrator's sign-in session",
            () => {
                val (_, sessionToken) = SessionStore.create("root")
                Seq("Cookie" -> (SessionAuthenticator.SessionCookieName + "=" + sessionToken))
            },
            "session:root"
        )
    )

    for (row <- presenterRows; (who, headers, label) <- presenters)
        test("Acceptance 4: " + row.name + ": " + who + " presenting a live token on the exact approved request (API keys on) is refused 403, not used, " +
            "the row names that caller with no approval block; the platform's replay then runs") {
            val id = queue(row.a)
            val tok = "tok-" + id
            val pa = approveWithToken(id, tok)
            val r = send(row.a, headers() :+ token(id, tok))
            assertRefusedIntact(who + " on " + row.a.show, r, id, tok)
            assert(deniedRows.head.actor.label == label, "the refusal row names the presenting caller: " + show(deniedRows.head))
            assertLegitReplayRuns(row.name, pa, tok, row.a)
        }

    // ================================================================ Acceptance 5: the approver the replay names

    for (row <- presenterRows)
        test("Acceptance 5: " + row.name + ": the carrier naming a user other than the approval's decidedBy is refused 403, not used; " +
            "the replay naming the approver then runs") {
            val id = queue(row.a)
            val tok = "tok-" + id
            // decided by an editor, presented naming an administrator (who
            // could do it anyway, so only the approver check refuses it)
            val pa = approveWithToken(id, tok, approver = "ed")
            val r = send(row.a, carrier(Some("root")) :+ token(id, tok))
            assertRefusedIntact("named root, decided by ed", r, id, tok)
            assertLegitReplayRuns(row.name, pa, tok, row.a, Some("ed"))
        }

    test("passes today and after (Decision 4): the carrier presenting the exact request naming no approver (sign-in on) is still accepted") {
        val row = rows_.find(_.name == "DELETE /pipeline").get
        val id = queue(row.a)
        val tok = "tok-" + id
        approveWithToken(id, tok)
        val r = send(row.a, carrier(None) :+ token(id, tok))
        assert(r.status == 200 && r.body == "handled", r.status + " " + r.body)
        assertRanOnce("header-less replay", row.a)
        assert(record(id).replayConsumedAt.isDefined)
    }

    // ================================================================ Acceptance 1: every legitimate replay, every requester shape

    private def assertExecuted(what: String, id: String, a: Req, res: ResponseEntity[String]): Hit = {
        assert(res.getStatusCode.value == 200, what + ": approve -> " + res.getStatusCode + " " + res.getBody)
        val rec = record(id)
        assert(rec.state == PendingAction.Executed && rec.replayConsumedAt.isDefined, what + ": " + rec.state + " " + rec.resultStatus + " " + rec.resultBody)
        val hit = assertRanOnce(what, a)
        val acted = actionRows(a.path)
        assert(acted.nonEmpty, what + ": an action row: " + rows.map(show))
        acted.foreach { e =>
            val block = approvalOf(e).getOrElse(fail(what + ": no approval block on the action row: " + show(e)))
            assert(str(block, "id").contains(id), what + ": " + block)
        }
        hit
    }

    /** Routes with a role gate (@RequiresRole): with API keys off and user
      * sign-in on, the replay carries no session, and RoleEnforcementInterceptor
      * refuses it (`Insufficient role`) after the token is used, as at v1.66.0.
      * Outside this story; pinned so the answer stays the same. */
    private val RoleGatedKeysOff = Set("PUT /secrets/{name}", "DELETE /secrets/{name}", "POST /incidents/{id}/abandon", "POST /incidents/{id}/proceed")

    private def assertRoleRefusedAsAtV166(id: String, res: ResponseEntity[String]): Unit = {
        val rec = record(id)
        assert(res.getStatusCode.value == 502 && rec.state == PendingAction.Failed, res.getStatusCode + " " + res.getBody)
        assert(rec.resultStatus.contains(403) && rec.resultBody.exists(_.contains("Insufficient role")), rec.toString)
        assert(rec.replayConsumedAt.isDefined, "the token was used before the role gate refused, as at v1.66.0")
        assert(hitList.isEmpty)
    }

    for (row <- rows_.filter(_.replayable))
        test("Acceptance 1 (passes today and after): " + row.name + ": the platform's replay of the stored request runs once with its exact query and body, " +
            "uses the token, and its action row carries the approval block, for every requester shape (agent key, chat, ui key, API keys off, sign-in off)") {
            // an agent key, approved by an administrator
            val k = queue(row.a)
            val hk = assertExecuted("agent key", k, row.a, approveVia(k, Some(root)))
            assert(hk.stamp.map(_.approvedBy).contains("root"), "the versioned writers see the approver: " + hk.stamp)
            // an administrator's chat, approved by an editor
            hits.clear(); audit.clear()
            val c = queue(row.a, carrier(Some("root")) :+ (AuditActor.HeaderAgentSession -> "mcp-session-1"))
            assert(record(c).actor.label == "session:root", record(c).actor.toString)
            assertExecuted("chat", c, row.a, approveVia(c, Some(ed)))
            // the ui key as requester
            hits.clear(); audit.clear()
            val u = queue(row.a, carrier(None) :+ (AuditActor.HeaderAgentSession -> "mcp-session-2"))
            assert(record(u).actor.label == "ui", record(u).actor.toString)
            assertExecuted("ui key", u, row.a, approveVia(u, Some(root)))
            // API keys off
            serve(keys = false)
            hits.clear(); audit.clear()
            val o = queue(row.a, Seq(AuditActor.HeaderAgentSession -> "agent-session-1"))
            if (!RoleGatedKeysOff.contains(row.name)) assertExecuted("API keys off", o, row.a, approveVia(o, Some(root)))
            else assertRoleRefusedAsAtV166(o, approveVia(o, Some(root)))
            // user sign-in off (keys on)
            serve(keys = true, signIn = false)
            hits.clear(); audit.clear()
            val s = queue(row.a)
            assertExecuted("sign-in off", s, row.a, approveVia(s, None))
        }

    test("Acceptance 1 (passes today and after): the action row of an agent key's approved request keeps the v1.66.0 actor and block") {
        val row = rows_.find(_.name == "DELETE /pipeline").get
        val id = queue(row.a)
        assertExecuted("agent key", id, row.a, approveVia(id, Some(root)))
        val e = actionRows(row.a.path).head
        assert(e.actor.label == "session:root", e.actor.toString)
        val b = approvalOf(e).get
        assert(str(b, "approvedBy").contains("root") && str(b, "ranAs").contains("star-agent") && str(b, "access").contains("requester"), b.toString)
        val rb = b.getAsJsonObject("requestedBy")
        assert(str(rb, "label").contains("star-agent"), rb.toString)
    }

    // ---- bodies: non-JSON text, charset, multibyte, empty, at the cap

    private def legitBody(what: String, a: Req): Unit = {
        val id = queue(a)
        assertExecuted(what, id, a, approveVia(id, Some(root)))
    }

    test("Acceptance 1 (passes today and after): a JSON-typed body that is not JSON (form-like text) replays") {
        legitBody("form-like text", post("/pipelines/orders/rename", null, "newName=orders_v2&x=1"))
    }

    test("Acceptance 1 (passes today and after): a body sent as application/json; charset=UTF-8 with multibyte characters replays byte for byte") {
        legitBody(
            "charset",
            post("/pipelines/orders/rename", null, "{\"newName\":\"ventes_été_🙂\"}").copy(contentType = Some("application/json; charset=UTF-8"))
        )
    }

    test("Acceptance 1 (passes today and after): an empty JSON-typed body replays with no body") {
        legitBody("empty", post("/pipelines/orders/rename").copy(contentType = Some(Json)))
    }

    private def bodyOfSize(n: Int): String = {
        val head = "{\"tapName\":\"t1\",\"script\":\""
        val tail = "\"}"
        head + ("x" * (n - head.length - tail.length)) + tail
    }

    test("Acceptance 1 (passes today and after): a body exactly at the body-cache limit (PolicyGate.MaxBodyBytes) replays") {
        val b = bodyOfSize(PolicyGate.MaxBodyBytes)
        assert(b.getBytes(StandardCharsets.UTF_8).length == PolicyGate.MaxBodyBytes)
        legitBody("at the cap", post("/tap/script", null, b))
    }

    test("Acceptance 1 (passes today and after): a body one byte below the body-cache limit replays") {
        legitBody("below the cap", post("/tap/script", null, bodyOfSize(PolicyGate.MaxBodyBytes - 1)))
    }

    test("passes today and after: a body one byte above the body-cache limit is not queueable (409), so no approval can hold one") {
        val r = send(post("/tap/script", null, bodyOfSize(PolicyGate.MaxBodyBytes + 1)), agentKey)
        assert(r.status == 409 && json(r.body).get("status").getAsString == "not_queueable", r.status + " " + r.body)
        assert(fake.all.isEmpty)
    }

    test("Story Step 3 (an uncached non-empty body never matches): a body above the cache limit presented with a ?name= decoy on a live token is refused") {
        val a = post("/tap/script", null, "{\"tapName\":\"t1\",\"script\":\"print(1)\"}")
        val id = queue(a)
        val tok = "tok-" + id
        val pa = approveWithToken(id, tok)
        val big = bodyOfSize(PolicyGate.MaxBodyBytes + 1).replace("\"t1\"", "\"t9\"")
        val r = send(post("/tap/script", "name=t1", big), carrier() :+ token(id, tok))
        assertRefusedIntact("over the cap", r, id, tok)
        assertLegitReplayRuns("over the cap", pa, tok, a)
    }

    test("Story Step 3: a body above the cache limit sent chunked on a bodiless approval is refused") {
        val a = del("/tap", "name=t1")
        val id = queue(a)
        val tok = "tok-" + id
        val pa = approveWithToken(id, tok)
        val r = send(del("/tap", "name=t1").copy(body = Some(bodyOfSize(PolicyGate.MaxBodyBytes + 10)), chunked = true), carrier() :+ token(id, tok))
        assertRefusedIntact("chunked over the cap", r, id, tok)
        assertLegitReplayRuns("chunked over the cap", pa, tok, a)
    }

    test("passes today and after (absent equals empty): a stored body of \"\" (an older record) replays") {
        val a = post("/pipelines/orders/rename")
        val id = queue(a)
        val tok = "tok-" + id
        val pa = approveWithToken(id, tok)
        val withEmpty = pa.toDocument
        withEmpty.put("body", "")
        withEmpty.put("contentType", Json)
        fake.put(withEmpty)
        hits.clear()
        val res = platformReplay(record(id), tok)
        assert(res.status == 200 && res.body == "handled", res.status + " " + res.body)
        assert(hitList.size == 1 && hitList.head.body == "", hitList.toString)
    }

    // ---- the replay client sends the stored query byte for byte (Story Step 6)

    private val oddQueries: Seq[Req] = Seq(
        post("/tap/version/restore", "name=a%20b&version=3&x=&x=1&y=a+b&"),
        put("/catalog/Sales", "note=a%20b&note=c+d&empty=&", "{\"newName\":\"Revenue\"}"),
        del("/pipeline", "pipeline=a%20b&deleteData=false&&deleteConfig=true&x=&")
    )

    for (a <- oddQueries)
        test("passes today and after (Step 6): PolicyReplay delivers the stored query byte-equal and the stored body (none when bodiless): " + a.show) {
            val id = queue(a)
            val hit = assertExecuted("odd query", id, a, approveVia(id, Some(root)))
            assert(hit.query == a.query, hit.query + " != " + a.query)
            if (a.body.isEmpty) assert(hit.body.isEmpty && hit.contentType.isEmpty, "a bodiless replay sends no body: " + hit)
        }

    // ---- every spelling of the path that could have been queued (Acceptance 8)

    for (spelled <- Seq("/api/v1/tap/run;x=1", "/api/v1/t%61p/run", "/api/v1;x=1/tap/run"))
        test("Acceptance 8 (passes today and after): an approval queued on the spelling " + spelled + " replays through the carrier") {
            val a = Req("POST", spelled, None, Some("{\"name\":\"t1\"}"))
            val r = send(a, agentKey)
            assert(r.status == 202, r.status + " " + r.body)
            val id = json(r.body).get("approvalId").getAsString
            hits.clear(); audit.clear()
            val res = approveVia(id, Some(root))
            assert(res.getStatusCode.value == 200, res.getBody)
            assert(hitList.size == 1 && hitList.head.body == "{\"name\":\"t1\"}", hitList.toString)
            assert(record(id).state == PendingAction.Executed)
        }

    // ================================================================ Acceptance 6: approvals stored by v1.66.0

    /** A document with exactly the fields PolicyInterceptor.queue wrote at v1.66.0 (3af9654b). */
    private def v166Document(id: String, a: Req, resourceName: Option[String], resourceType: String, action: String, hashVersion: Boolean): Document = {
        val now = Instant.now()
        val d = new Document()
        d.put("_id", id)
        d.put("action", action)
        d.put("resourceType", resourceType)
        resourceName.foreach(d.put("resourceName", _))
        d.put("actor", Document.parse(keyActor(starAgent).toJson.toString))
        d.put("reason", "cleanup")
        d.put("method", a.method)
        d.put("path", a.path)
        a.query.foreach(d.put("query", _))
        a.ct.foreach(d.put("contentType", _))
        a.body.foreach(d.put("body", _))
        d.put("bodyHash", "legacy-" + id)
        d.put("createdAt", now.toString)
        d.put("createdAtDate", java.util.Date.from(now))
        d.put("expiresAt", now.plus(1, ChronoUnit.HOURS).toString)
        d.put("expiresAtDate", java.util.Date.from(now.plus(1, ChronoUnit.HOURS)))
        d.put("state", PendingAction.Pending)
        if (hashVersion) d.put("hashVersion", Integer.valueOf(PendingAction.CurrentHashVersion))
        d
    }

    for (
        hv <- Seq(true, false);
        (a, name, rtype, action) <- Seq(
            (del("/pipeline", "pipeline=orders&deleteData=false&deleteConfig=true"), None, "pipeline", "pipeline:delete"),
            (post("/tap/run", null, "{\"name\":\"t1\",\"mode\":\"test\"}"), Some("t1"), "tap", "tap:run")
        )
    )
        test("Acceptance 6 (passes today and after): an approval waiting at upgrade (v1.66.0 document, " + (if (hv) "with" else "without") +
            " hashVersion) replays: " + a.show) {
            val id = "pa_v166_" + (if (hv) "hv_" else "") + rtype
            fake.put(v166Document(id, a, name, rtype, action, hv))
            val res = approveVia(id, Some(root))
            assertExecuted("v1.66.0 record", id, a, res)
        }

    // ================================================================ refusals that do not change

    private def refusedAsBefore(what: String, stored: PendingAction => PendingAction, presentedToken: String = "tok-real"): Unit = {
        val a = rows_.find(_.name == "DELETE /pipeline").get.a
        val id = queue(a)
        val pa = approveWithToken(id, "tok-real")
        fake.put(stored(pa).toDocument)
        for ((who, headers) <- Seq("the carrier" -> carrier(), "an agent key" -> agentKey)) {
            hits.clear(); audit.clear()
            val r = send(a, headers :+ token(id, presentedToken))
            assert(r.status == 403 && errorKind(r.body) == TheRefusal, what + " by " + who + ": " + r.status + " " + r.body)
            assert(hitList.isEmpty, what + " by " + who + ": nothing ran")
        }
    }

    test("passes today and after: a token with no stored approval is refused") {
        val a = rows_.find(_.name == "DELETE /pipeline").get.a
        for (headers <- Seq(carrier(), agentKey)) {
            val r = send(a, headers :+ token("pa_none", "whatever"))
            assert(r.status == 403 && errorKind(r.body) == TheRefusal, r.status + " " + r.body)
        }
        assert(hitList.isEmpty)
    }

    test("passes today and after: a token for a pending approval is refused") {
        refusedAsBefore("pending", _.copy(state = PendingAction.Pending, decidedBy = None, decidedAt = None, replayTokenHash = None))
    }

    test("passes today and after: a token for a rejected approval is refused") {
        refusedAsBefore("rejected", _.copy(state = PendingAction.Rejected, replayTokenHash = None))
    }

    test("passes today and after: a token for an expired approval is refused") {
        refusedAsBefore("expired", _.copy(state = PendingAction.Expired, replayTokenHash = None))
    }

    test("passes today and after: an already-used token is refused") {
        refusedAsBefore("used", _.copy(state = PendingAction.Executed, replayTokenHash = None, replayConsumedAt = Some(Instant.now())))
    }

    test("passes today and after: a wrong token for an approved, unused approval is refused and the approval stays usable") {
        val a = rows_.find(_.name == "DELETE /pipeline").get.a
        val id = queue(a)
        val pa = approveWithToken(id, "tok-real")
        val r = send(a, carrier() :+ token(id, "tok-wrong"))
        assert(r.status == 403 && errorKind(r.body) == TheRefusal, r.status + " " + r.body)
        assertLegitReplayRuns("wrong token", pa, "tok-real", a)
    }

    test("Decision 2: the refusal body is the same for every reason (no oracle)") {
        val a = rows_.find(_.name == "DELETE /pipeline").get.a
        val id = queue(a)
        approveWithToken(id, "tok-real")
        val bodies = Seq(
            "unknown approval" -> send(a, carrier() :+ token("pa_none", "x")),
            "wrong token" -> send(a, carrier() :+ token(id, "tok-wrong")),
            "another query" -> send(del("/pipeline", "pipeline=payroll&deleteData=false&deleteConfig=true"), carrier() :+ token(id, "tok-real")),
            "another body" -> send(a.copy(body = Some("{\"x\":1}")), carrier() :+ token(id, "tok-real")),
            "an agent key" -> send(a, agentKey :+ token(id, "tok-real")),
            "another approver" -> send(a, carrier(Some("ed")) :+ token(id, "tok-real"))
        )
        bodies.foreach { case (why, r) => assert(r.status == 403, why + ": " + r.status + " " + r.body) }
        val distinct = bodies.map(_._2.body).distinct
        assert(distinct.size == 1, "one refusal body for every reason: " + bodies.map { case (w, r) => w + " -> " + r.body })
        assert(errorKind(distinct.head) == TheRefusal)
    }

    // ================================================================ no approval header: unaffected

    test("passes today and after: with no approval header the policy gate decides as today (approve queues, deny refuses, auto runs)") {
        val a = rows_.find(_.name == "DELETE /pipeline").get.a
        val q = send(a, agentKey)
        assert(q.status == 202 && json(q.body).get("status").getAsString == "pending_approval", q.status + " " + q.body)
        PolicyIO.currentOverride = AgentPolicy(actions = Map("pipeline:delete" -> PolicyMode.Deny))
        val d = send(a, agentKey)
        assert(d.status == 403 && errorKind(d.body) == "policy_denied", d.status + " " + d.body)
        PolicyIO.currentOverride = AgentPolicy(actions = Map("pipeline:delete" -> PolicyMode.Auto))
        hits.clear()
        val r = send(a, agentKey)
        assert(r.status == 200 && r.body == "handled", r.status + " " + r.body)
        assertRanOnce("auto", a)
        hits.clear()
        // a person (the carrier on behalf of a user, no agent session) is never gated
        PolicyIO.currentOverride = approveAll
        val h = send(a, carrier())
        assert(h.status == 200 && h.body == "handled", h.status + " " + h.body)
        assert(hitList.size == 1 && hitList.head.stamp.isEmpty, "no approver is named on a request without an approval: " + hitList)
    }

    // ================================================================ Acceptance 7: noteRefusedReplay

    /** An approval carried out by the real approve call; answers (id, the token it used). */
    private def executedThroughApprove(a: Req): (String, String) = {
        val id = queue(a)
        val res = approveVia(id, Some(root))
        assert(res.getStatusCode.value == 200, res.getBody)
        val used = hitList.headOption.flatMap(_.approvalHeader).getOrElse(fail("the replay carried no approval header: " + hitList))
        hits.clear()
        audit.clear()
        (id, used.substring(used.indexOf('.') + 1))
    }

    test(
        "Acceptance 7 (passes today and after): a used token re-presented by the carrier on the exact request is refused and its row carries the approval block"
    ) {
        val a = rows_.find(_.name == "DELETE /pipeline").get.a
        val (id, used) = executedThroughApprove(a)
        val r = send(a, carrier() :+ token(id, used))
        assert(r.status == 403 && errorKind(r.body) == TheRefusal, r.status + " " + r.body)
        val d = deniedRows
        assert(d.size == 1, rows.map(show).toString)
        assert(approvalOf(d.head).flatMap(str(_, "id")).contains(id), show(d.head))
        assert(hitList.isEmpty)
    }

    test("Acceptance 7: a used token re-presented by the carrier on a different query (same pipeline, deleteData changed) gets no approval block") {
        val a = rows_.find(_.name == "DELETE /pipeline").get.a
        val (id, used) = executedThroughApprove(a)
        val r = send(del("/pipeline", "pipeline=orders&deleteData=true&deleteConfig=true"), carrier() :+ token(id, used))
        assert(r.status == 403 && errorKind(r.body) == TheRefusal, r.status + " " + r.body)
        val d = deniedRows
        assert(d.size == 1, rows.map(show).toString)
        assert(approvalOf(d.head).isEmpty, "a different request is not this approval's: " + show(d.head))
    }

    test("Acceptance 7: a used token re-presented by the carrier with a different body (same secret, another value) gets no approval block") {
        val a = rows_.find(_.name == "PUT /secrets/{name}").get.a
        val (id, used) = executedThroughApprove(a)
        val r = send(put("/secrets/tap-cred", null, "{\"value\":\"attacker\"}"), carrier() :+ token(id, used))
        assert(r.status == 403 && errorKind(r.body) == TheRefusal, r.status + " " + r.body)
        val d = deniedRows
        assert(d.size == 1, rows.map(show).toString)
        assert(approvalOf(d.head).isEmpty, "a different request is not this approval's: " + show(d.head))
    }

    // ================================================================ the refusal row's actor (v1.66.0 shape)

    test("Decision 2: a refused presentation by the carrier on another request writes one denied row, no approval block, the v1.66.0 on-behalf-of actor") {
        val row = rows_.find(_.name == "DELETE /pipeline").get
        val id = queue(row.a)
        val tok = "tok-" + id
        approveWithToken(id, tok)
        val r = send(row.variants.head.b, carrier() :+ token(id, tok))
        assertRefusedIntact("another target", r, id, tok)
        val d = deniedRows.head
        assert(d.actor.label == "session:root" && d.actor.keyLabel.contains("ui"), d.actor.toString)
        assert(d.actor.actorType == "assistant", d.actor.toString)
    }

    // ================================================================ units: what a match compares (PolicyInterceptor.replayMatches)

    private val DeleteQ = "pipeline=orders&deleteData=false&deleteConfig=true"

    private def storedDelete: PendingAction =
        ai.datris.config.ReplayScopeFixtures.approved("pa_u", keyActor(starAgent), "t", query = Some(DeleteQ))

    private def matches(r: HttpServletRequest, pa: PendingAction): Boolean = PolicyInterceptor.replayMatches(r, pa)

    test("unit (passes today and after): the stored request itself matches") {
        assert(matches(call("DELETE", P + "/pipeline", Some(DeleteQ))._1, storedDelete))
    }

    test("unit (passes today and after): another method or path never matches") {
        assert(!matches(call("GET", P + "/pipeline", Some(DeleteQ))._1, storedDelete))
        assert(!matches(call("DELETE", P + "/pipeline/status", Some(DeleteQ))._1, storedDelete))
    }

    test("unit Decision 1: another target in the query does not match") {
        assert(!matches(call("DELETE", P + "/pipeline", Some("pipeline=payroll&deleteData=false&deleteConfig=true"))._1, storedDelete))
    }

    test("unit Decision 1: a changed option in the query does not match") {
        assert(!matches(call("DELETE", P + "/pipeline", Some("pipeline=orders&deleteData=true&deleteConfig=true"))._1, storedDelete))
    }

    test("unit Decision 1: reordered query parameters do not match (byte for byte)") {
        assert(!matches(call("DELETE", P + "/pipeline", Some("deleteConfig=true&pipeline=orders&deleteData=false"))._1, storedDelete))
    }

    test("unit (passes today and after): a body naming another target on a bodiless approval does not match") {
        assert(!matches(call("DELETE", P + "/pipeline", Some(DeleteQ), Some("{\"pipeline\":\"payroll\"}"))._1, storedDelete))
    }

    test("unit Decision 1: a body naming no target on a bodiless approval does not match") {
        assert(!matches(call("DELETE", P + "/pipeline", Some(DeleteQ), Some("{\"deleteData\":true}"))._1, storedDelete))
    }

    test("unit Story Step 3: a non-empty body that was not cached does not match") {
        val (r, _) = call("DELETE", P + "/pipeline", Some(DeleteQ))
        when(r.getContentType).thenReturn("text/plain")
        when(r.getContentLengthLong).thenReturn(5000L)
        when(r.getContentLength).thenReturn(5000)
        assert(!matches(r, storedDelete))
    }

    test("unit Decision 1: a ?name= decoy beside another body name does not match") {
        val pa = ai.datris.config.ReplayScopeFixtures.approved(
            "pa_run",
            keyActor(starAgent),
            "t",
            method = "POST",
            path = P + "/tap/run",
            body = Some("{\"name\":\"t1\"}"),
            resourceName = Some("t1"),
            resourceType = "tap",
            action = "tap:run"
        )
        assert(matches(call("POST", P + "/tap/run", None, Some("{\"name\":\"t1\"}"))._1, pa), "the stored request matches")
        assert(!matches(call("POST", P + "/tap/run", Some("name=t1"), Some("{\"name\":\"t9\"}"))._1, pa))
    }

    test("unit (passes today and after, absent equals empty): an empty query matches a stored absent query, and no body matches a stored empty body") {
        val pa = ai.datris.config.ReplayScopeFixtures.approved("pa_e", keyActor(starAgent), "t", path = P + "/pipeline/status", query = None)
        assert(matches(call("DELETE", P + "/pipeline/status", Some(""))._1, pa))
        assert(matches(call("DELETE", P + "/pipeline/status", None)._1, pa.copy(body = Some(""))))
    }

    // ================================================================ units: the body cache (PolicyBodyCacheFilter.shouldNotFilter)

    private def filterRequest(method: String, ct: Option[String], len: Long, withHeader: Boolean): HttpServletRequest = {
        val headers = if (withHeader) Seq(PolicyReplay.HeaderApproval -> "pa_x.tok") else Nil
        val (r, _) = ChatAuthorityFixtures.request(method, P + "/pipelines/orders/rename", headers: _*)
        when(r.getContentType).thenReturn(ct.orNull)
        when(r.getContentLengthLong).thenReturn(len)
        when(r.getContentLength).thenReturn(len.toInt)
        r
    }

    private def skips(r: HttpServletRequest): Boolean = DecisionSitesFilters.policySkips(r)

    test("filter: a form-encoded write carrying the approval header is cached") {
        assert(!skips(filterRequest("POST", Some(Form), 20, withHeader = true)))
    }

    test("filter: a text/plain write carrying the approval header is cached") {
        assert(!skips(filterRequest("PUT", Some("text/plain"), 20, withHeader = true)))
    }

    test("filter: a multipart write carrying the approval header is cached (up to the cap)") {
        assert(!skips(filterRequest("POST", Some(MultipartType), 200, withHeader = true)))
    }

    test("filter: a chunked write with no content type carrying the approval header is cached") {
        assert(!skips(filterRequest("DELETE", None, -1, withHeader = true)))
    }

    test("filter (passes today and after): a body over the cap carrying the approval header stays uncached") {
        assert(skips(filterRequest("POST", Some(Json), PolicyGate.MaxBodyBytes.toLong + 1, withHeader = true)))
        assert(skips(filterRequest("POST", Some(Form), PolicyGate.MaxBodyBytes.toLong + 1, withHeader = true)))
    }

    test("filter (passes today and after): without the approval header only JSON bodies are cached, as today") {
        assert(skips(filterRequest("POST", Some(Form), 20, withHeader = false)))
        assert(skips(filterRequest("POST", Some(MultipartType), 200, withHeader = false)))
        assert(!skips(filterRequest("POST", Some(Json), 20, withHeader = false)))
    }

    test("filter (passes today and after): a read carrying the approval header is not cached") {
        assert(skips(filterRequest("GET", Some(Json), 20, withHeader = true)))
    }

    // ================================================================ review fix round (added; the tests above are unchanged)

    // ---- E1: an unauthenticated presenter (API keys on): the harness's carrier opt-out

    for (row <- presenterRows)
        test("Review E1: " + row.name + ": a caller with no key and no session (x-test-no-carrier) presenting a live token on the exact approved request " +
            "(API keys on) is refused, nothing runs, the token is not used; the platform's replay then runs") {
            val id = queue(row.a)
            val tok = "tok-" + id
            val pa = approveWithToken(id, tok)
            val r = send(row.a, Seq("x-test-no-carrier" -> "1", token(id, tok)))
            assert(r.status == 401 || r.status == 403, "unauthenticated presenter: " + r.status + " " + r.body)
            assert(hitList.isEmpty, "the handler was reached: " + hitList)
            val rec = record(id)
            assert(rec.state == PendingAction.Approved && rec.replayConsumedAt.isEmpty && rec.replayTokenHash.contains(TokenHash.sha256Hex(tok)), rec.toString)
            assertLegitReplayRuns(row.name, pa, tok, row.a)
        }

    // ---- E2 and ruling B: the exact approved bytes under another content type (API keys off)

    private val RenameNonAscii = post("/pipelines/orders/rename", null, "{\"newName\":\"ventes_été\"}")

    /** Presents the approved bytes of [[RenameNonAscii]] with `contentType` by any caller (keys off). */
    private def presentAs(contentType: String): (String, String, PendingAction, Resp) = {
        serve(keys = false)
        val id = queue(RenameNonAscii, Seq(AuditActor.HeaderAgentSession -> "agent-session-1"))
        val tok = "tok-" + id
        val pa = approveWithToken(id, tok)
        val r = send(RenameNonAscii.copy(contentType = Some(contentType)), openCaller() :+ token(id, tok))
        (id, tok, pa, r)
    }

    for (ct <- Seq("text/plain", MultipartType, "application/json; charset=utf-8"))
        test("Review E2 / ruling B (API keys off): the exact approved bytes presented as " + ct +
            " (no charset, or UTF-8) match: the media type is not compared; the handler gets exactly the approved bytes and the token is used") {
            val (id, _, _, r) = presentAs(ct)
            assert(r.status == 200 && r.body == "handled", r.status + " " + r.body)
            val hit = assertRanOnce(ct, RenameNonAscii)
            assert(hit.body.getBytes(StandardCharsets.UTF_8).sameElements(RenameNonAscii.body.get.getBytes(StandardCharsets.UTF_8)), hit.body)
            assert(record(id).replayConsumedAt.isDefined)
        }

    for (
        ct <- Seq(
            "application/json; charset=ISO-8859-1",
            "text/plain; charset=iso-8859-1",
            MultipartType + "; charset=windows-1252",
            "application/json; charset=\"UTF-16\""
        )
    )
        test(
            "Review ruling B (API keys off): the exact approved bytes declared in another charset (" + ct + ") are refused, not used; the approved request then replays"
        ) {
            val (id, tok, pa, r) = presentAs(ct)
            assertRefusedIntact(ct, r, id, tok)
            assertLegitReplayRuns(ct, pa, tok, RenameNonAscii, Some("root"))
        }

    test("Review ruling B (API keys on): the carrier presenting the exact approved bytes declared ISO-8859-1 is refused, not used") {
        val id = queue(RenameNonAscii)
        val tok = "tok-" + id
        val pa = approveWithToken(id, tok)
        val r = send(RenameNonAscii.copy(contentType = Some("application/json; charset=ISO-8859-1")), carrier() :+ token(id, tok))
        assertRefusedIntact("ISO-8859-1", r, id, tok)
        assertLegitReplayRuns("ISO-8859-1", pa, tok, RenameNonAscii)
    }

    test("Review ruling B: an approval queued with a non-UTF-8 charset is replayed by the platform declared UTF-8, and runs") {
        val a = post("/pipelines/orders/rename", null, "{\"newName\":\"orders_v2\"}").copy(contentType = Some("application/json; charset=ISO-8859-1"))
        val id = queue(a)
        assert(record(id).contentType.contains("application/json; charset=ISO-8859-1"), record(id).toString)
        val res = approveVia(id, Some(root))
        assert(res.getStatusCode.value == 200, res.getBody)
        val hit = assertRanOnce("queued ISO-8859-1", a)
        assert(hit.contentType.exists(_.equalsIgnoreCase("application/json; charset=UTF-8")), hit.toString)
        assert(record(id).state == PendingAction.Executed)
    }

    test("Review ruling B (unit): PolicyReplay.contentTypeOf keeps the stored type and replaces a charset other than UTF-8") {
        assert(PolicyReplay.contentTypeOf(None) == "application/json")
        assert(PolicyReplay.contentTypeOf(Some("application/json")) == "application/json")
        assert(PolicyReplay.contentTypeOf(Some("application/json; charset=UTF-8")) == "application/json; charset=UTF-8")
        assert(PolicyReplay.contentTypeOf(Some("application/json; charset=utf-8")) == "application/json; charset=utf-8")
        assert(PolicyReplay.contentTypeOf(Some("application/json; charset=ISO-8859-1")) == "application/json; charset=UTF-8")
        assert(PolicyReplay.contentTypeOf(Some("text/plain;charset=\"latin1\";x=1")) == "text/plain; charset=UTF-8;x=1")
    }

    test("Review ruling B (unit): with a body, a declared charset other than UTF-8 does not match; without a body the charset is not read") {
        val pa = ai.datris.config.ReplayScopeFixtures.approved(
            "pa_cs",
            keyActor(starAgent),
            "t",
            method = "POST",
            path = P + "/tap/run",
            body = Some("{\"name\":\"t1\"}"),
            resourceName = Some("t1"),
            resourceType = "tap",
            action = "tap:run"
        )
        def withCt(ct: String, body: Option[String]) = {
            val (r, _) = call("POST", P + "/tap/run", None, body)
            when(r.getContentType).thenReturn(ct)
            when(r.getHeaders("Content-Type")).thenAnswer(_ => java.util.Collections.enumeration(java.util.Collections.singletonList(ct)))
            r
        }
        assert(matches(withCt("application/json", Some("{\"name\":\"t1\"}")), pa))
        assert(matches(withCt("application/json; charset=UTF-8", Some("{\"name\":\"t1\"}")), pa))
        assert(matches(withCt("application/json;CHARSET=\"utf-8\"", Some("{\"name\":\"t1\"}")), pa))
        assert(!matches(withCt("application/json; charset=ISO-8859-1", Some("{\"name\":\"t1\"}")), pa))
        assert(!matches(withCt("application/json; charset=UTF-16", Some("{\"name\":\"t1\"}")), pa))
        assert(matches(withCt("application/json; charset=ISO-8859-1", None), storedDelete.copy(method = "POST", path = P + "/tap/run", query = None)))
    }

    // ---- finding A: the stored body is compared only for a caller holding the live token

    /** Runs `f` with [[PolicyInterceptor.storedBodyOf]] counting its reads; answers the count. */
    private def countingBodyReads(f: => Unit): Int = {
        val n = new java.util.concurrent.atomic.AtomicInteger
        val prior = PolicyInterceptor.storedBodyOf
        PolicyInterceptor.storedBodyOf = (pa: PendingAction) => { n.incrementAndGet(); prior(pa) }
        try f
        finally PolicyInterceptor.storedBodyOf = prior
        n.get
    }

    test(
        "Review A: for no record, pending, used and a wrong token the stored body is never read for comparison, by any presenter; every refusal is the same 403 body"
    ) {
        val row = rows_.find(_.name == "PUT /secrets/{name}").get
        val a = row.a
        val answers = scala.collection.mutable.ListBuffer[(String, Resp)]()
        def present(why: String, id: String, tok: String, keys: Boolean, headers: Seq[(String, String)]): Unit = {
            serve(keys = keys)
            hits.clear(); audit.clear()
            val reads = countingBodyReads(answers += (why -> send(a, headers :+ token(id, tok))))
            assert(reads == 0, why + ": the stored body was read " + reads + " time(s) for comparison")
            assert(hitList.isEmpty, why + ": the handler was reached")
        }
        def presenters(why: String, id: String, tok: String, withCarrier: Boolean): Unit = {
            if (withCarrier) present(why + " / the carrier", id, tok, keys = true, carrier())
            present(why + " / an agent key", id, tok, keys = true, agentKey)
            present(why + " / any caller, keys off", id, tok, keys = false, openCaller())
        }
        serve()
        presenters("no record", "pa_none", "tok-x", withCarrier = true)
        serve()
        val pending = queue(a)
        presenters("pending", pending, "tok-x", withCarrier = true)
        serve()
        val wrong = queue(a)
        approveWithToken(wrong, "tok-real")
        presenters("wrong token", wrong, "tok-wrong", withCarrier = true)
        // used: the platform's own key re-presenting a used token on its
        // request is the one deliberate comparison (its refusal row names the
        // approval, Acceptance 7), so the carrier is left out here
        serve()
        val (used, usedTok) = executedThroughApprove(a)
        presenters("used", used, usedTok, withCarrier = false)
        answers.foreach { case (why, r) => assert(r.status == 403 && errorKind(r.body) == TheRefusal, why + ": " + r.status + " " + r.body) }
        assert(answers.map(_._2.body).distinct.size == 1, answers.map { case (w, r) => w + " -> " + r.body }.mkString("\n"))
        // control: the live token on the stored request is compared, and runs
        serve()
        val live = queue(a)
        val pa = approveWithToken(live, "tok-live")
        hits.clear()
        val reads = countingBodyReads(assert(platformReplay(record(live), "tok-live").status == 200))
        assert(reads >= 1, "the live token's request was not compared")
        assert(record(pa.id).replayConsumedAt.isDefined)
    }

    // ---- finding 6: the over-cap pass-through (PrefixedBodyRequest) through the real filters

    test("Review 6: a chunked body over the cache limit WITHOUT the approval header reaches its handler whole, every byte in order") {
        val big = bodyOfSize(PolicyGate.MaxBodyBytes + 100000)
        // a person (the carrier on behalf of an administrator) is never gated, so the request runs
        val r = send(post("/tap/script", null, big).copy(chunked = true), carrier())
        assert(r.status == 200 && r.body == "handled", r.status + " " + r.body)
        val h = hitList
        assert(h.size == 1, h.toString)
        assert(
            h.head.body.length == big.length && h.head.body == big,
            "the handler got " + h.head.body.length + " of " + big.length + " bytes, or not in order"
        )
    }

    test("Review 6: the same chunked body over the cache limit WITH a live approval header is refused 403, the handler not reached, the token not used") {
        val a = post("/tap/script", null, "{\"tapName\":\"t1\",\"script\":\"print(1)\"}")
        val id = queue(a)
        val tok = "tok-" + id
        val pa = approveWithToken(id, tok)
        val big = bodyOfSize(PolicyGate.MaxBodyBytes + 100000)
        val r = send(post("/tap/script", null, big).copy(chunked = true), carrier() :+ token(id, tok))
        assertRefusedIntact("chunked over the cap with the header", r, id, tok)
        assertLegitReplayRuns("chunked over the cap with the header", pa, tok, a)
    }
}
