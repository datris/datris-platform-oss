package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditEntry, AuditLog}
import ai.datris.auth.{CapabilityScopes, ScopeDenialFixtures}
import ai.datris.model.{Capability, DatrisEnvironment, ResolvedKey, TenantContext, User, UserContext}
import ai.datris.policy._
import ai.datris.testsupport.GlobalStateFixture
import com.google.gson.{JsonObject, JsonParser}
import jakarta.servlet.MultipartConfigElement
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.apache.catalina.startup.Tomcat
import org.apache.tomcat.util.descriptor.web.{FilterDef, FilterMap}
import org.scalatest.concurrent.Eventually
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.time.{Millis, Seconds, Span}
import org.scalatest.{BeforeAndAfterAll, BeforeAndAfterEach}
import org.springframework.context.annotation.{Bean, Configuration}
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext
import org.springframework.web.multipart.support.StandardServletMultipartResolver
import org.springframework.web.servlet.config.annotation.{EnableWebMvc, InterceptorRegistry, WebMvcConfigurer}
import org.springframework.web.servlet.{DispatcherServlet, HandlerInterceptor}

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue}
import scala.collection.JavaConverters._

/** Story: a per-pipeline or per-tap policy override applies on every route
  * that acts on it (plans/stories/pipeline-delete-policy-override-applies.md).
  * One test per Acceptance bullet and form (rows R1-R9, Ruling 1, re-save,
  * recovery, C1-C4 pins).
  *
  * "Override decides" ([[overrideDecides]]), as the Acceptance defines it,
  * with the instance-wide action on auto:
  *   - deny override: 403 `policy_denied` with the existing body (`error`,
  *     `errorKind`, `action`, `message`) plus `resource`, the handler not
  *     reached, exactly one `security/denied` audit row naming the target;
  *   - approve override: 202 `pending_approval` with `resource`, the stored
  *     action's `resourceName` and (pipeline or tap) `resourceVersion` (the
  *     store's `currentVersion` of the target); for a request that cannot be
  *     queued (multipart): 409 `not_queueable`, its audit row naming the
  *     target;
  *   - the same call on a target without an override runs.
  *
  * Runs the production chain on an embedded Tomcat (loopback, ephemeral
  * port), as DecisionSitesDispatchSpec does: the two body-caching filters, a
  * real DispatcherServlet with the servlet multipart config and a
  * StandardServletMultipartResolver bean (as the application has), and the
  * real CapabilityInterceptor, PolicyInterceptor, RoleEnforcementInterceptor
  * and AuditInterceptor in WebMvcConfig's order, with a test identity
  * interceptor in place of TenantInterceptor / SessionAuthenticator. The
  * handlers are BoundReplayStandIns' stand-ins (the application's own
  * mappings, every policy-gateable route), which record what reached them
  * and touch nothing. Audit entries go to a test sink; the policy, the
  * pending-action store and the target lookups are in memory.
  *
  * Seams the implementation must provide (names chosen here):
  *   - `PolicyTargets.lookups: PolicyTargets.Lookups` (`@volatile
  *     private[datris] var`) with `exists(kind, name): Boolean` (re-save;
  *     a throw counts as existing), `catalogMembers(catalog):
  *     Option[Seq[(kind, name)]]` (None = members cannot be loaded) and
  *     `pipelineOfRun(token): Option[String]` (kill). The gate reads
  *     existence, members and runs only through it.
  *   - The queued action's version still comes from
  *     `PolicyInterceptor.Store.currentVersion(kind, name)`.
  *   - The 403 and 202 bodies carry the resolved name as `resource`.
  *
  * Fails at HEAD: `PolicyTargets` does not exist (compile error). Tests
  * named "(pin)" pass at HEAD's behaviour and must keep passing. */
class PolicyOverrideAppliesSpec extends AnyFunSuite with BeforeAndAfterAll with BeforeAndAfterEach with Eventually with GlobalStateFixture {

    implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(5, Seconds), interval = Span(20, Millis))

    import PolicyMode.{Approve, Auto, Deny}
    import PolicyOverrideAppliesSpec.world

    private var tomcat: Tomcat = _
    private var port: Int = 0
    private var savedPort: Int = 0
    private var savedLookups: PolicyTargets.Lookups = _
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val entries = new ConcurrentLinkedQueue[AuditEntry]()
    private val store = new PolicyOverrideStore

    private def baseEnv: DatrisEnvironment =
        ScopeDenialFixtures.auditEnv(logReads = false).copy(useUserAuth = true, useApiKeys = true, useAgentPolicy = true)

    private def install(e: DatrisEnvironment): Unit = {
        PolicyOverrideAppliesSpec.env = e
        GlobalStateFixture.installEnv(e)
    }

    override def beforeAll(): Unit = {
        super.beforeAll()
        assume(!sys.env.get("CAPABILITY_ENFORCEMENT").exists(_.equalsIgnoreCase("log-only")), "log-only set in this environment")
        assume(sys.env.get(CapabilityScopes.InertScopesEnv).isEmpty, CapabilityScopes.InertScopesEnv + " is set in this environment")
        org.apache.catalina.webresources.TomcatURLStreamHandlerFactory.disable()
        val base = Files.createTempDirectory("policy-override-applies").toFile
        tomcat = new Tomcat()
        tomcat.setBaseDir(base.getAbsolutePath)
        tomcat.setPort(0)
        tomcat.getConnector.setProperty("address", "127.0.0.1")
        val ctx = tomcat.addContext("", base.getAbsolutePath)
        Seq("policyBody" -> new PolicyBodyCacheFilter, "auditBody" -> new AuditBodyCacheFilter).foreach { case (name, f) =>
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
        app.register(classOf[PolicyOverrideMvcConfig], classOf[BoundReplayController], classOf[BoundReplaySecretsController])
        val w = Tomcat.addServlet(ctx, "dispatcher", new DispatcherServlet(app))
        w.setLoadOnStartup(1)
        w.setMultipartConfigElement(new MultipartConfigElement(base.getAbsolutePath))
        ctx.addServletMappingDecoded("/", "dispatcher")
        tomcat.start()
        port = tomcat.getConnector.getLocalPort
    }

    override def afterAll(): Unit =
        try if (tomcat != null) { tomcat.stop(); tomcat.destroy() }
        finally super.afterAll()

    override def beforeEach(): Unit = {
        super.beforeEach()
        install(baseEnv)
        AuditLog.sinkOverride = (e: AuditEntry) => { entries.add(e); () }
        savedPort = PolicyReplay.port
        savedLookups = PolicyTargets.lookups
        PolicyTargets.lookups = PolicyOverrideAppliesSpec.FakeLookups
        PolicyInterceptor.store = store
        PolicyIO.currentOverride = AgentPolicy()
        world.reset()
        reset()
    }

    override def afterEach(): Unit =
        try {
            PolicyIO.currentOverride = null
            PolicyInterceptor.store = PolicyInterceptor.MongoStore
            PolicyTargets.lookups = savedLookups
            PolicyReplay.port = savedPort
            AuditLog.sinkOverride = null
            PolicyOverrideAppliesSpec.env = null
        } finally super.afterEach()

    private def reset(): Unit = {
        BoundReplayStandIns.hits.clear()
        entries.clear()
        store.clear()
    }

    // ------------------------------------------------------------ identities

    private def asKey(rk: ResolvedKey): String = { PolicyOverrideAppliesSpec.keys.put(rk.label, rk); rk.label }

    /** An agent-typed key whose own access admits every route. */
    private lazy val agent = asKey(ResolvedKey(None, "agent-key", Capability.parseList(Seq("*:*")), isLegacyFullAccess = false, keyId = Some("k_agent")))

    /** The platform's own `ui` key: never gated. */
    private lazy val uiKey = asKey(ChatAuthorityFixtures.uiLegacy)

    /** The recovery agent's key: an agent, trusted with the incident header. */
    private lazy val recovery =
        asKey(ResolvedKey(None, ai.datris.incident.RecoveryKey.Label, Capability.parseList(Seq("*:*")), isLegacyFullAccess = false, keyId = Some("k_rec")))

    // ------------------------------------------------------------ requests

    private case class Resp(status: Int, body: String) {
        def json: JsonObject =
            try JsonParser.parseString(body).getAsJsonObject
            catch { case _: Exception => new JsonObject }
        def str(k: String): Option[String] = Option(json.get(k)).filter(e => e != null && !e.isJsonNull).map(_.getAsString)
        override def toString: String = status + " " + body.take(400)
    }

    private val Boundary = "datris-override-boundary"

    /** A multipart body: `fields` as form fields, then one file part. */
    private def multipart(fields: Seq[(String, String)], fileName: String = "orders.csv", content: String = "a,b\n1,2"): String =
        fields.map { case (k, v) => "--" + Boundary + "\r\nContent-Disposition: form-data; name=\"" + k + "\"\r\n\r\n" + v + "\r\n" }.mkString +
            "--" + Boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + fileName + "\"\r\nContent-Type: text/csv\r\n\r\n" +
            content + "\r\n--" + Boundary + "--\r\n"

    private def send(
        caller: Option[String],
        method: String,
        target: String,
        body: Option[String] = None,
        contentType: Option[String] = None,
        headers: Seq[(String, String)] = Nil
    ): Resp = {
        val b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + target))
        caller.foreach { c => b.header("x-test-identity", c); b.header("x-api-key", "test-key-value") }
        headers.foreach { case (k, v) => b.header(k, v) }
        val req = body match {
            case Some(s) =>
                b.header("Content-Type", contentType.getOrElse("application/json"))
                b.method(method, HttpRequest.BodyPublishers.ofByteArray(s.getBytes(StandardCharsets.UTF_8))).build()
            case None => b.method(method, HttpRequest.BodyPublishers.noBody()).build()
        }
        val r = client.send(req, HttpResponse.BodyHandlers.ofString())
        Resp(r.statusCode(), Option(r.body()).getOrElse(""))
    }

    private def asAgent(method: String, target: String, body: Option[String] = None, contentType: Option[String] = None): Resp =
        send(Some(agent), method, target, body, contentType)

    private def asAgentMultipart(target: String, fields: Seq[(String, String)]): Resp =
        send(Some(agent), "POST", target, Some(multipart(fields)), Some("multipart/form-data; boundary=" + Boundary))

    private val P = "/api/v1"

    // ------------------------------------------------------------ policies

    private def overrides(entries: (String, Map[String, PolicyMode])*): AgentPolicy = AgentPolicy(overrides = entries.toMap)

    private def setPolicy(p: AgentPolicy): Unit = PolicyIO.currentOverride = p

    /** A name no request in this spec targets. */
    private val Unrelated = "unrelated_item"

    // ------------------------------------------------------------ outcomes

    private def hits: List[BoundReplayStandIns.Hit] = BoundReplayStandIns.hits.asScala.toList

    private def deniedRows: List[AuditEntry] = entries.asScala.toList.filter(e => e.category == "security" && e.action == "denied")

    private def assertRan(what: String, r: Resp): Unit = {
        assert(r.status == 200 && r.body == "handled", s"$what: expected the handler to run, got $r")
        assert(hits.nonEmpty, s"$what: the handler was not reached")
    }

    /** 403 `policy_denied`, the existing body plus `resource` (when named),
      * the handler not reached, one denied audit row (naming the target when named). */
    private def assertDenied(what: String, r: Resp, resource: Option[String]): Unit = {
        assert(r.status == 403, s"$what: expected 403, got $r")
        val o = r.json
        assert(r.str("errorKind").contains("policy_denied"), s"$what: $r")
        for (k <- Seq("error", "action", "message")) assert(o.has(k), s"$what: the 403 body keeps `$k`: $r")
        resource.foreach(n => assert(r.str("resource").contains(n), s"$what: the 403 body names the resource $n: $r"))
        assert(hits.isEmpty, s"$what: the handler was reached: $hits")
        eventually(assert(deniedRows.nonEmpty, s"$what: no denied audit row"))
        Thread.sleep(50)
        assert(deniedRows.size == 1, s"$what: exactly one denied row: $deniedRows")
        resource.foreach(n => assert(deniedRows.head.resourceName.contains(n), s"$what: the denied row names $n: ${deniedRows.head}"))
    }

    /** 202 `pending_approval` naming `resource`; the stored action carries
      * the name and, for a pipeline or tap, the target's current version. */
    private def assertHeld(what: String, r: Resp, kind: String, resource: Option[String]): PendingAction = {
        assert(r.status == 202, s"$what: expected 202, got $r")
        assert(r.str("status").contains("pending_approval"), s"$what: $r")
        resource.foreach(n => assert(r.str("resource").contains(n), s"$what: the 202 body names the resource $n: $r"))
        assert(hits.isEmpty, s"$what: the handler was reached: $hits")
        val pa = store.get(r.str("approvalId").getOrElse(fail(s"$what: no approvalId: $r"))).getOrElse(fail(s"$what: nothing stored"))
        assert(pa.resourceName == resource, s"$what: stored resourceName ${pa.resourceName}")
        val version = if (kind == "pipeline" || kind == "tap") resource.flatMap(n => store.currentVersion(kind, n)) else None
        assert(pa.resourceVersion == version, s"$what: stored resourceVersion ${pa.resourceVersion}, expected $version")
        pa
    }

    /** 409 `not_queueable`; nothing ran; the not-queueable audit row names the target. */
    private def assertNotQueueable(what: String, r: Resp, resource: String): Unit = {
        assert(r.status == 409, s"$what: expected 409, got $r")
        assert(r.str("status").contains("not_queueable"), s"$what: $r")
        assert(hits.isEmpty, s"$what: the handler was reached: $hits")
        eventually(assert(entries.asScala.exists(e => e.action == "not-queueable"), s"$what: no not-queueable row"))
        val row = entries.asScala.find(_.action == "not-queueable").get
        assert(row.resourceName.contains(resource), s"$what: the not-queueable row names $resource: $row")
    }

    /** Acceptance "override decides" for one request form. `call` is sent
      * three times: under a deny override on `kind:name`, under an approve
      * override, and under an override on another item only. */
    private def overrideDecides(what: String, kind: String, name: String, action: String, queueable: Boolean = true)(call: => Resp): Unit = {
        reset()
        setPolicy(overrides(s"$kind:$name" -> Map(action -> Deny)))
        assertDenied(s"$what [deny]", call, Some(name))

        reset()
        setPolicy(overrides(s"$kind:$name" -> Map(action -> Approve)))
        val held = call
        if (queueable) assertHeld(s"$what [approve]", held, kind, Some(name)) else assertNotQueueable(s"$what [approve]", held, name)

        reset()
        setPolicy(overrides(s"$kind:$Unrelated" -> Map(action -> Deny)))
        assertRan(s"$what [no override on the target]", call)
    }

    // ================================================================ R1

    test("R1: DELETE /pipeline?pipeline=X: the override decides") {
        world.exist("pipeline", "orders_x")
        overrideDecides("DELETE ?pipeline=X", "pipeline", "orders_x", "pipeline:delete") {
            asAgent("DELETE", P + "/pipeline?pipeline=orders_x")
        }
    }

    test("R1: DELETE /pipeline?pipeline=X with the MCP tool's keep-data / reset flags: the override decides") {
        world.exist("pipeline", "orders_x")
        overrideDecides("DELETE ?pipeline=X&deleteData=false", "pipeline", "orders_x", "pipeline:delete") {
            asAgent("DELETE", P + "/pipeline?pipeline=orders_x&deleteData=false")
        }
    }

    test("R1: the approved replay matches its approval unchanged, uses the token once, deletes X, and its row names X with the approval block") {
        world.exist("pipeline", "orders_x")
        setPolicy(overrides("pipeline:orders_x" -> Map("pipeline:delete" -> Approve)))
        val held = assertHeld("queue", asAgent("DELETE", P + "/pipeline?pipeline=orders_x"), "pipeline", Some("orders_x"))
        assert(held.method == "DELETE" && held.query.contains("pipeline=orders_x") && held.body.forall(_.isEmpty), held.toString)
        val token = "tok-r1"
        store.put(held.copy(
            state = PendingAction.Approved,
            decidedBy = Some("root"),
            decidedAt = Some(Instant.now()),
            replayTokenHash = Some(ai.datris.util.TokenHash.sha256Hex(token))
        ))
        reset0KeepStore()
        // the platform's replay (API keys off: as the replay client sends it)
        install(baseEnv.copy(useApiKeys = false))
        PolicyReplay.port = port
        val res = PolicyReplay.execute(store.get(held.id).get, token, None)
        assert(res.status == 200 && res.body == "handled", s"${res.status} ${res.body}")
        assert(store.consumed.contains(held.id))
        assert(hits.size == 1 && hits.head.method == "DELETE" && hits.head.query.contains("pipeline=orders_x"), hits.toString)
        eventually(assert(entries.asScala.exists(_.approval.isDefined), "no row carries the approval block"))
        val row = entries.asScala.find(_.approval.isDefined).get
        assert(row.approval.exists(_.id == held.id), row.toString)
        assert(row.resourceName.contains("orders_x"), "the replay's row names the pipeline: " + row)
        // used once
        val again = PolicyReplay.execute(store.get(held.id).get, token, None)
        assert(again.status == 403 && again.body.contains("policy_replay_rejected"), s"${again.status} ${again.body}")
        assert(hits.size == 1, "the delete ran once")
    }

    private def reset0KeepStore(): Unit = {
        BoundReplayStandIns.hits.clear()
        entries.clear()
    }

    test("R1 (pin): a person's session and the ui key deleting X are not gated") {
        setPolicy(overrides("pipeline:orders_x" -> Map("pipeline:delete" -> Deny)))
        assertRan("ui key", send(Some(uiKey), "DELETE", P + "/pipeline?pipeline=orders_x"))
        reset()
        assertRan("person's session", send(None, "DELETE", P + "/pipeline?pipeline=orders_x", headers = Seq("x-test-user" -> "root")))
    }

    // ================================================================ R2, R3

    test("R2: POST /pipeline/generate with `pipeline` as a query parameter: the override decides (approve = 409 not_queueable)") {
        overrideDecides("generate ?pipeline=X", "pipeline", "orders_x", "pipeline:create", queueable = false) {
            asAgentMultipart(P + "/pipeline/generate?pipeline=orders_x", Nil)
        }
    }

    test("R2: POST /pipeline/generate with `pipeline` as a multipart form field: the override decides (approve = 409 not_queueable)") {
        overrideDecides("generate form pipeline=X", "pipeline", "orders_x", "pipeline:create", queueable = false) {
            asAgentMultipart(P + "/pipeline/generate", Seq("pipeline" -> "orders_x"))
        }
    }

    test("R3: POST /pipeline/upload with `pipeline` as a query parameter, under pipeline:X -> document:upload: the override decides") {
        world.exist("pipeline", "orders_x")
        overrideDecides("upload ?pipeline=X", "pipeline", "orders_x", "document:upload", queueable = false) {
            asAgentMultipart(P + "/pipeline/upload?pipeline=orders_x", Nil)
        }
    }

    test("R3: POST /pipeline/upload with `pipeline` as a multipart form field (as MCP upload_data sends it): the override decides") {
        world.exist("pipeline", "orders_x")
        overrideDecides("upload form pipeline=X", "pipeline", "orders_x", "document:upload", queueable = false) {
            asAgentMultipart(P + "/pipeline/upload", Seq("pipeline" -> "orders_x"))
        }
    }

    // ================================================================ R4

    test("R4: POST /pipeline/dest-types is judged on body `pipeline`: alone, with ?name=other, and with body name=other") {
        world.exist("pipeline", "orders_x")
        val forms = Seq(
            "body pipeline" -> (() => asAgent("POST", P + "/pipeline/dest-types", Some("""{"pipeline":"orders_x","columns":{}}"""))),
            "?name=other" -> (() => asAgent("POST", P + "/pipeline/dest-types?name=other", Some("""{"pipeline":"orders_x","columns":{}}"""))),
            "body name=other" -> (() => asAgent("POST", P + "/pipeline/dest-types", Some("""{"name":"other","pipeline":"orders_x","columns":{}}""")))
        )
        for ((form, call) <- forms) {
            overrideDecides("dest-types " + form, "pipeline", "orders_x", "pipeline:update:dest-types")(call())
            // a decoy's own override does not decide
            reset()
            setPolicy(overrides("pipeline:other" -> Map("pipeline:update" -> Deny)))
            assertRan("dest-types " + form + " [override on the decoy only]", call())
        }
    }

    // ================================================================ R5

    private val R5Routes: Seq[(String, String, String)] = Seq(
        ("/pipeline", "pipeline", "pipeline:create"),
        ("/tap", "tap", "tap:create"),
        ("/tap/test", "tap", "tap:run"),
        ("/tap/run", "tap", "tap:run"),
        ("/tap/state", "tap", "tap:update"),
        ("/tap/owner", "tap", "tap:update")
    )

    test("R5: each of the six body-`name` routes is judged on body `name`, alone and with ?name=other") {
        for ((route, kind, action) <- R5Routes) {
            world.reset()
            world.exist(kind, "item_x")
            val body = Some("""{"name":"item_x","owner":"someone","state":{}}""")
            overrideDecides(s"POST $route", kind, "item_x", action)(asAgent("POST", P + route, body))
            overrideDecides(s"POST $route?name=other", kind, "item_x", action)(asAgent("POST", P + route + "?name=other", body))
            reset()
            setPolicy(overrides(s"$kind:other" -> Map(s"$kind:*" -> Deny)))
            assertRan(s"POST $route?name=other [override on the decoy only]", asAgent("POST", P + route + "?name=other", body))
        }
    }

    test("R5 / Ruling 1: POST /tap with a body over 256 KB under tap:Z -> tap:create = deny is refused 403") {
        setPolicy(overrides("tap:some_other_tap" -> Map("tap:create" -> Deny)))
        val big = """{"name":"item_x","script":"""" + ("x" * (300 * 1024)) + """"}"""
        val r = asAgent("POST", P + "/tap", Some(big))
        assertDenied("POST /tap over 256 KB", r, None)
    }

    test("R5: a duplicate JSON `name` key is judged on the value the handler binds (the last)") {
        val body = Some("""{"name":"decoy_tap","name":"item_x"}""")
        setPolicy(overrides("tap:item_x" -> Map("tap:run" -> Deny)))
        assertDenied("duplicate name, override on the bound value", asAgent("POST", P + "/tap/run", body), Some("item_x"))
        reset()
        setPolicy(overrides("tap:decoy_tap" -> Map("tap:run" -> Deny)))
        assertRan("duplicate name, override on the unbound value only", asAgent("POST", P + "/tap/run", body))
    }

    // ------------------------------------------------------------ R5 re-save (Ruling 4)

    test("R5 re-save: X exists, pipeline:X -> pipeline:update = deny: POST /pipeline {name: X} is 403 naming pipeline:update; a new name runs") {
        world.exist("pipeline", "orders_x")
        setPolicy(overrides("pipeline:orders_x" -> Map("pipeline:update" -> Deny), "pipeline:new_pipe" -> Map("pipeline:update" -> Deny)))
        val r = asAgent("POST", P + "/pipeline", Some("""{"name":"orders_x"}"""))
        assertDenied("re-save X", r, Some("orders_x"))
        assert(r.str("action").contains("pipeline:update"), "the refusal names the stricter action: " + r)
        reset()
        assertRan("a new pipeline", asAgent("POST", P + "/pipeline", Some("""{"name":"new_pipe"}""")))
    }

    test("R5 re-save: instance-wide tap:update = approve, tap:create = auto: POST /tap for an existing tap is 202 naming tap:update; a new tap runs") {
        world.exist("tap", "tap_x")
        setPolicy(AgentPolicy(actions = Map("tap:update" -> Approve, "tap:create" -> Auto)))
        val r = asAgent("POST", P + "/tap", Some("""{"name":"tap_x"}"""))
        val pa = assertHeld("re-save tap", r, "tap", Some("tap_x"))
        assert(r.str("action").contains("tap:update"), "the approval names the stricter action: " + r)
        assert(pa.action == "tap:update", pa.toString)
        reset()
        assertRan("a new tap", asAgent("POST", P + "/tap", Some("""{"name":"new_tap"}""")))
    }

    test("R5 re-save: a failed existence read counts as existing") {
        world.existsFails = true
        setPolicy(AgentPolicy(actions = Map("tap:update" -> Deny, "tap:create" -> Auto)))
        assertDenied("existence read failed", asAgent("POST", P + "/tap", Some("""{"name":"tap_x"}""")), Some("tap_x"))
    }

    // ================================================================ R6

    private val R6Routes: Seq[(String, String)] = Seq(
        "/tap/script" -> "tap:update",
        "/tap/fix" -> "tap:update",
        "/tap/review" -> "tap:update",
        "/tap/optimize" -> "tap:update",
        "/tap/generate" -> "tap:create",
        "/tap/script/pull" -> "tap:update",
        "/tap/migrate-storage" -> "tap:update"
    )

    test("R6: each of the seven body-`tapName` routes is judged on `tapName`: alone, with ?name=other, and with body name=other") {
        world.exist("tap", "tap_x")
        for ((route, action) <- R6Routes) {
            overrideDecides(s"POST $route", "tap", "tap_x", action)(asAgent("POST", P + route, Some("""{"tapName":"tap_x"}""")))
            overrideDecides(s"POST $route?name=other", "tap", "tap_x", action)(asAgent("POST", P + route + "?name=other", Some("""{"tapName":"tap_x"}""")))
            overrideDecides(s"POST $route body name=other", "tap", "tap_x", action)(
                asAgent("POST", P + route, Some("""{"name":"other","tapName":"tap_x"}"""))
            )
            reset()
            setPolicy(overrides("tap:other" -> Map("tap:*" -> Deny)))
            assertRan(s"POST $route [override on the decoy only]", asAgent("POST", P + route + "?name=other", Some("""{"name":"other","tapName":"tap_x"}""")))
        }
    }

    test("R6 / Ruling 1: POST /tap/script with a 300 KB script: the strictest tap override on tap:update applies (deny = 403, approve = 409)") {
        val big = """{"tapName":"tap_x","script":"""" + ("x" * (300 * 1024)) + """"}"""
        setPolicy(overrides("tap:some_other_tap" -> Map("tap:update" -> Deny)))
        assertDenied("300 KB script, deny", asAgent("POST", P + "/tap/script", Some(big)), None)
        reset()
        setPolicy(overrides("tap:some_other_tap" -> Map("tap:update" -> Approve)))
        val r = asAgent("POST", P + "/tap/script", Some(big))
        assert(r.status == 409 && r.str("status").contains("not_queueable"), r.toString)
        assert(hits.isEmpty)
        reset()
        setPolicy(overrides("tap:some_other_tap" -> Map("tap:run" -> Deny)))
        assertRan("300 KB script, no tap override sets tap:update", asAgent("POST", P + "/tap/script", Some(big)))
    }

    // ================================================================ Ruling 1

    test("Ruling 1: DELETE /pipeline with no `pipeline`, a blank one, or ?pipeline=X&pipeline=Y: the strictest pipeline:delete override applies") {
        setPolicy(overrides("pipeline:some_pipe" -> Map("pipeline:delete" -> Deny)))
        for (t <- Seq("/pipeline", "/pipeline?pipeline=", "/pipeline?pipeline=%20", "/pipeline?pipeline=orders_x&pipeline=orders_y")) {
            reset()
            assertDenied("DELETE " + t, asAgent("DELETE", P + t), None)
        }
        setPolicy(overrides("pipeline:some_pipe" -> Map("pipeline:delete" -> Approve), "pipeline:other_pipe" -> Map("pipeline:update" -> Deny)))
        reset()
        val r = asAgent("DELETE", P + "/pipeline?pipeline=orders_x&pipeline=orders_y")
        assert(r.status == 202 && r.str("status").contains("pending_approval"), "the strictest is approve: " + r)
        assert(hits.isEmpty)
    }

    test("Ruling 1: a JSON array body on a body route: the strictest override of that kind applies") {
        setPolicy(overrides("tap:some_tap" -> Map("tap:run" -> Deny)))
        assertDenied("POST /tap/run [array]", asAgent("POST", P + "/tap/run", Some("""[{"name":"tap_x"}]""")), None)
        reset()
        setPolicy(overrides("pipeline:some_pipe" -> Map("pipeline:update" -> Deny)))
        assertDenied("POST /pipeline/dest-types [array]", asAgent("POST", P + "/pipeline/dest-types", Some("""[{"pipeline":"orders_x"}]""")), None)
    }

    test("Ruling 1 (pin): with no override of that kind setting the action, an unreadable target gets the v1.66.0 answer") {
        setPolicy(overrides("tap:some_tap" -> Map("pipeline:delete" -> Deny), "pipeline:some_pipe" -> Map("pipeline:update" -> Deny)))
        assertRan("DELETE /pipeline [no target]", asAgent("DELETE", P + "/pipeline"))
        reset()
        setPolicy(AgentPolicy(actions = Map("pipeline:delete" -> Approve)))
        val r = asAgent("DELETE", P + "/pipeline")
        assert(r.status == 202 && r.str("status").contains("pending_approval"), r.toString)
        reset()
        setPolicy(AgentPolicy())
        assertRan("POST /tap/run [array, no policy]", asAgent("POST", P + "/tap/run", Some("""[{"name":"tap_x"}]""")))
    }

    // ================================================================ R7

    /** Catalog `cat_one`: pipelines orders_x and orders_z, tap tap_t.
      * Catalog `cat_two`: pipeline orders_y only. */
    private def catalogs(): Unit = {
        world.members("cat_one") = Some(Seq("pipeline" -> "orders_x", "pipeline" -> "orders_z", "tap" -> "tap_t"))
        world.members("cat_two") = Some(Seq("pipeline" -> "orders_y"))
    }

    private def catalogHeldOrRefused(what: String, policyFor: PolicyMode => AgentPolicy)(call: => Resp): Unit = {
        reset()
        setPolicy(policyFor(Deny))
        assertDenied(what + " [deny]", call, Some("cat_one"))
        reset()
        setPolicy(policyFor(Approve))
        assertHeld(what + " [approve]", call, "catalog", Some("cat_one"))
    }

    test("R7: rename and detach of a catalog containing X, with pipeline:X -> pipeline:update: held or refused, resource = the catalog") {
        catalogs()
        val pol = (m: PolicyMode) => overrides("pipeline:orders_x" -> Map("pipeline:update" -> m))
        catalogHeldOrRefused("rename", pol)(asAgent("PUT", P + "/catalog/cat_one", Some("""{"newName":"cat_renamed"}""")))
        catalogHeldOrRefused("detach", pol)(asAgent("DELETE", P + "/catalog/cat_one"))
        catalogHeldOrRefused("detach (explicit)", pol)(asAgent("DELETE", P + "/catalog/cat_one?mode=detach"))
    }

    test("R7: cascade with pipeline:X -> pipeline:delete, and with tap:T -> tap:delete: held or refused, resource = the catalog") {
        catalogs()
        val cascade = P + "/catalog/cat_one?mode=cascade&confirm=cat_one"
        catalogHeldOrRefused("cascade, pipeline member", m => overrides("pipeline:orders_x" -> Map("pipeline:delete" -> m)))(asAgent("DELETE", cascade))
        catalogHeldOrRefused("cascade, tap member", m => overrides("tap:tap_t" -> Map("tap:delete" -> m)))(asAgent("DELETE", cascade))
        // detach does not delete members: a delete override does not decide it
        reset()
        setPolicy(overrides("pipeline:orders_x" -> Map("pipeline:delete" -> Deny), "tap:tap_t" -> Map("tap:delete" -> Deny)))
        assertRan("detach under member delete overrides", asAgent("DELETE", P + "/catalog/cat_one?mode=detach"))
    }

    test("R7: ordered enable start and cancel with tap:T -> tap:run = approve: held, resource = the catalog") {
        catalogs()
        val pol = (m: PolicyMode) => overrides("tap:tap_t" -> Map("tap:run" -> m))
        catalogHeldOrRefused("enable-ordered start", pol)(asAgent("POST", P + "/catalog/cat_one/enable-ordered"))
        catalogHeldOrRefused("enable-ordered cancel", pol)(asAgent("DELETE", P + "/catalog/cat_one/enable-ordered"))
    }

    test("R7: a catalog without such members is unchanged") {
        catalogs()
        setPolicy(overrides(
            "pipeline:orders_x" -> Map("pipeline:*" -> Deny),
            "tap:tap_t" -> Map("tap:*" -> Deny)
        ))
        assertRan("rename cat_two", asAgent("PUT", P + "/catalog/cat_two", Some("""{"newName":"cat_renamed"}""")))
        reset()
        assertRan("detach cat_two", asAgent("DELETE", P + "/catalog/cat_two"))
        reset()
        assertRan("cascade cat_two", asAgent("DELETE", P + "/catalog/cat_two?mode=cascade&confirm=cat_two"))
        reset()
        assertRan("enable-ordered cat_two", asAgent("POST", P + "/catalog/cat_two/enable-ordered"))
    }

    test("R7: a pipeline or tap named like the catalog but outside it has no effect") {
        catalogs()
        setPolicy(overrides("pipeline:cat_two" -> Map("pipeline:*" -> Deny), "tap:cat_two" -> Map("tap:*" -> Deny)))
        assertRan("rename", asAgent("PUT", P + "/catalog/cat_two", Some("""{"newName":"cat_renamed"}""")))
        reset()
        assertRan("cascade", asAgent("DELETE", P + "/catalog/cat_two?mode=cascade&confirm=cat_two"))
        reset()
        assertRan("enable-ordered", asAgent("POST", P + "/catalog/cat_two/enable-ordered"))
    }

    test("R7: restore with any pipeline:* -> pipeline:create = deny stored is 403 (and with a tap:create deny); none stored, it runs") {
        catalogs()
        val restore = () =>
            send(
                Some(agent),
                "POST",
                P + "/catalog/cat_two/restore",
                Some(multipart(Nil, "backup.zip", "PK")),
                Some("multipart/form-data; boundary=" + Boundary)
            )
        setPolicy(overrides("pipeline:far_away" -> Map("pipeline:create" -> Deny)))
        assertDenied("restore, pipeline create deny", restore(), None)
        reset()
        setPolicy(overrides("tap:far_away" -> Map("tap:create" -> Deny)))
        assertDenied("restore, tap create deny", restore(), None)
        reset()
        setPolicy(overrides("pipeline:far_away" -> Map("pipeline:delete" -> Deny)))
        assertRan("restore, no create override", restore())
    }

    test("R7 (review): a restore that may overwrite existing members is also judged as their update; mode=new only as a create") {
        catalogs()
        val restore = (query: String) =>
            send(
                Some(agent),
                "POST",
                P + "/catalog/cat_one/restore" + query,
                Some(multipart(Nil, "backup.zip", "PK")),
                Some("multipart/form-data; boundary=" + Boundary)
            )
        setPolicy(overrides("pipeline:orders_x" -> Map("pipeline:update" -> Deny)))
        for (q <- Seq("?mode=overwrite&confirm=cat_one", "?mode=OVERWRITE&confirm=cat_one", "?mode=bogus", "?mode=new&mode=overwrite")) {
            reset()
            assertDenied("restore " + q, restore(q), Some("cat_one"))
        }
        for (q <- Seq("", "?mode=new", "?mode=%20New%20", "?mode=")) {
            reset()
            assertRan("restore " + q, restore(q))
        }
        // a form field `mode` counts as the handler's @RequestParam does
        reset()
        val form = send(
            Some(agent),
            "POST",
            P + "/catalog/cat_one/restore",
            Some(multipart(Seq("mode" -> "overwrite", "confirm" -> "cat_one"), "backup.zip", "PK")),
            Some("multipart/form-data; boundary=" + Boundary)
        )
        assertDenied("restore, form mode=overwrite", form, Some("cat_one"))
    }

    /** A multipart body of raw parts: (name, Some(filename)) is a file part. */
    private def rawMultipart(parts: Seq[(String, Option[String], String)]): String =
        parts.map { case (n, file, v) =>
            "--" + Boundary + "\r\nContent-Disposition: form-data; name=\"" + n + "\"" + file.map(f => "; filename=\"" + f + "\"").getOrElse("") +
                "\r\n" + file.map(_ => "Content-Type: application/octet-stream\r\n").getOrElse("") + "\r\n" + v + "\r\n"
        }.mkString + "--" + Boundary + "--\r\n"

    private def restoreWith(query: String, parts: Seq[(String, Option[String], String)]): Resp =
        send(
            Some(agent),
            "POST",
            P + "/catalog/cat_one/restore" + query,
            Some(rawMultipart(parts :+ (("file", Some("backup.zip"), "PK")))),
            Some("multipart/form-data; boundary=" + Boundary)
        )

    test("R7 (review 2): cascade sent as `mode[]` (Spring's fallback when `mode` is absent) is judged as a delete of the members") {
        catalogs()
        setPolicy(overrides("pipeline:orders_x" -> Map("pipeline:delete" -> Deny)))
        for (
            q <- Seq(
                "?mode%5B%5D=cascade&confirm=cat_one",
                "?mode%5B%5D=CASCADE&confirm=cat_one",
                // both forms, or repeated: not read with certainty, judged as every mode
                "?mode=detach&mode%5B%5D=cascade&confirm=cat_one",
                "?mode%5B%5D=detach&mode%5B%5D=cascade&confirm=cat_one",
                "?mode=%20&confirm=cat_one"
            )
        ) {
            reset()
            assertDenied("cascade " + q, asAgent("DELETE", P + "/catalog/cat_one" + q), Some("cat_one"))
        }
        // `mode[]=detach` alone is read with certainty: a detach
        reset()
        assertRan("detach via mode[]", asAgent("DELETE", P + "/catalog/cat_one?mode%5B%5D=detach"))
    }

    test("R7 (review 2): overwrite sent as `mode[]`, in the query or as a multipart field, or a mode file part, is judged as an update") {
        catalogs()
        setPolicy(overrides("pipeline:orders_x" -> Map("pipeline:update" -> Deny)))
        val denied = Seq(
            "?mode[]=overwrite query" -> (() => restoreWith("?mode%5B%5D=overwrite&confirm=cat_one", Nil)),
            "multipart mode[]=overwrite" -> (() => restoreWith("", Seq(("mode[]", None, "overwrite"), ("confirm", None, "cat_one")))),
            "?mode=new&mode[]=overwrite" -> (() => restoreWith("?mode=new&mode%5B%5D=overwrite&confirm=cat_one", Nil)),
            "a file part named mode" -> (() => restoreWith("", Seq(("mode", Some("m.txt"), "overwrite"), ("confirm", None, "cat_one")))),
            "a file part named mode beside a text mode=new" ->
                (() => restoreWith("?mode=new", Seq(("mode", Some("m.txt"), "overwrite"))))
        )
        for ((what, call) <- denied) {
            reset()
            assertDenied("restore " + what, call(), Some("cat_one"))
        }
        reset()
        assertRan("restore mode[]=new", restoreWith("?mode%5B%5D=new", Nil))
        reset()
        assertRan("restore multipart mode[]=new", restoreWith("", Seq(("mode[]", None, "new"))))
    }

    test("Ruling 1 (review 2): a target sent only as `name[]`, or as a file part, is unreadable; never no target") {
        setPolicy(overrides("pipeline:some_pipe" -> Map("pipeline:delete" -> Deny)))
        reset()
        assertDenied("DELETE ?pipeline[]=X", asAgent("DELETE", P + "/pipeline?pipeline%5B%5D=orders_x"), None)
        reset()
        setPolicy(overrides("tap:some_tap" -> Map("tap:delete" -> Deny)))
        assertDenied("DELETE /tap?name[]=T", asAgent("DELETE", P + "/tap?name%5B%5D=tap_t"), None)
        // `pipeline` beside `pipeline[]`: the handler binds `pipeline`, as the gate does
        reset()
        setPolicy(overrides("pipeline:orders_y" -> Map("pipeline:delete" -> Deny)))
        assertDenied(
            "DELETE ?pipeline=Y&pipeline[]=X",
            asAgent("DELETE", P + "/pipeline?pipeline=orders_y&pipeline%5B%5D=orders_x"),
            Some("orders_y")
        )
        // a multipart file part named `pipeline` is bound in place of the text field
        reset()
        setPolicy(overrides("pipeline:some_pipe" -> Map("document:upload" -> Deny)))
        val upload = send(
            Some(agent),
            "POST",
            P + "/pipeline/upload",
            Some(rawMultipart(Seq(("pipeline", None, "orders_y"), ("pipeline", Some("p.txt"), "x"), ("file", Some("orders.csv"), "a,b\n1,2")))),
            Some("multipart/form-data; boundary=" + Boundary)
        )
        assertDenied("upload with a file part named pipeline", upload, None)
    }

    test("R7 (review): the catalog name is taken exactly as the handler matches it, never trimmed") {
        world.members(" cat_sp") = Some(Seq("pipeline" -> "orders_x"))
        world.members("cat_sp") = Some(Seq("pipeline" -> "orders_y"))
        setPolicy(overrides("pipeline:orders_x" -> Map("pipeline:update" -> Deny)))
        assertDenied("rename ' cat_sp'", asAgent("PUT", P + "/catalog/%20cat_sp", Some("""{"newName":"cat_renamed"}""")), Some(" cat_sp"))
        reset()
        assertRan("rename 'cat_sp'", asAgent("PUT", P + "/catalog/cat_sp", Some("""{"newName":"cat_renamed"}""")))
    }

    private def requiredOfDenied: Option[String] =
        deniedRows.headOption.flatMap(_.metadata).filter(_.has("required")).map(_.get("required").getAsString)

    test("R7 (e2e): the refusal and the approval name the member action whose rule decided, not the route's own action") {
        catalogs()
        // detach (route action pipeline:delete) refused by a member's update deny
        setPolicy(overrides("pipeline:orders_x" -> Map("pipeline:update" -> Deny)))
        val detach = asAgent("DELETE", P + "/catalog/cat_one?mode=detach")
        assertDenied("detach", detach, Some("cat_one"))
        assert(detach.str("action").contains("pipeline:update"), detach.toString)
        assert(detach.str("message").exists(_.contains("'pipeline:update'")), detach.toString)
        assert(requiredOfDenied.contains("pipeline:update"), deniedRows.toString)
        // held: the 202 and the stored approval name the member action
        reset()
        setPolicy(overrides("tap:tap_t" -> Map("tap:delete" -> Approve)))
        val cascade = asAgent("DELETE", P + "/catalog/cat_one?mode=cascade&confirm=cat_one")
        val pa = assertHeld("cascade", cascade, "catalog", Some("cat_one"))
        assert(cascade.str("action").contains("tap:delete"), cascade.toString)
        assert(pa.action == "tap:delete", pa.toString)
        // restore mode=overwrite (route action pipeline:create) refused by an update deny
        reset()
        setPolicy(overrides("pipeline:orders_x" -> Map("pipeline:update" -> Deny)))
        val overwrite = send(
            Some(agent),
            "POST",
            P + "/catalog/cat_one/restore?mode=overwrite&confirm=cat_one",
            Some(multipart(Nil, "backup.zip", "PK")),
            Some("multipart/form-data; boundary=" + Boundary)
        )
        assertDenied("restore overwrite", overwrite, Some("cat_one"))
        assert(overwrite.str("action").contains("pipeline:update"), overwrite.toString)
        // members that cannot be loaded: the unreadable rule's action
        reset()
        world.members("cat_lost") = None
        setPolicy(overrides("tap:far_away" -> Map("tap:update" -> Deny)))
        val lost = asAgent("DELETE", P + "/catalog/cat_lost")
        assertDenied("detach, members unreadable", lost, Some("cat_lost"))
        assert(lost.str("action").contains("tap:update"), lost.toString)
    }

    test("R7 (review): a duplicate of a held request answers the action stored on the approval it returns") {
        catalogs()
        setPolicy(overrides("tap:tap_t" -> Map("tap:delete" -> Approve)))
        val cascade = P + "/catalog/cat_one?mode=cascade&confirm=cat_one"
        val first = asAgent("DELETE", cascade)
        val pa = assertHeld("cascade", first, "catalog", Some("cat_one"))
        assert(pa.action == "tap:delete" && first.str("duplicate").contains("false"), first.toString)
        // the policy changes: now the route's own action holds it
        setPolicy(AgentPolicy(actions = Map("pipeline:delete" -> Approve)))
        val again = asAgent("DELETE", cascade)
        assert(again.status == 202 && again.str("duplicate").contains("true"), again.toString)
        assert(again.str("approvalId").contains(pa.id), again.toString)
        assert(again.str("action").contains("tap:delete"), "the duplicate names the stored action: " + again)
        assert(again.str("message").exists(_.contains("'tap:delete'")), again.toString)
        // a new request is answered with its own judgement
        reset()
        val fresh = asAgent("DELETE", cascade)
        assert(fresh.str("duplicate").contains("false") && fresh.str("action").contains("pipeline:delete"), fresh.toString)
    }

    test("R7 (e2e): the route's own action is named when its rule decided, or ties with a member's") {
        catalogs()
        // instance-wide pipeline:delete deny and a member's update deny: a tie, the route's own action
        setPolicy(AgentPolicy(actions = Map("pipeline:delete" -> Deny), overrides = Map("pipeline:orders_x" -> Map("pipeline:update" -> Deny))))
        val tie = asAgent("DELETE", P + "/catalog/cat_one?mode=detach")
        assertDenied("detach, tie", tie, Some("cat_one"))
        assert(tie.str("action").contains("pipeline:delete"), tie.toString)
        // instance-wide deny beats a member's approve: the route's own action
        reset()
        setPolicy(AgentPolicy(actions = Map("pipeline:delete" -> Deny), overrides = Map("pipeline:orders_x" -> Map("pipeline:update" -> Approve))))
        val own = asAgent("DELETE", P + "/catalog/cat_one?mode=detach")
        assertDenied("detach, instance deny", own, Some("cat_one"))
        assert(own.str("action").contains("pipeline:delete"), own.toString)
        // restore mode=new under a create deny: the route's own action, as before
        reset()
        setPolicy(overrides("pipeline:far_away" -> Map("pipeline:create" -> Deny)))
        val restoreNew = send(
            Some(agent),
            "POST",
            P + "/catalog/cat_two/restore",
            Some(multipart(Nil, "backup.zip", "PK")),
            Some("multipart/form-data; boundary=" + Boundary)
        )
        assertDenied("restore new", restoreNew, None)
        assert(restoreNew.str("action").contains("pipeline:create"), restoreNew.toString)
    }

    test("strictestRule: the mode is the strictest; the action changes only for a strictly stricter mode, first one named") {
        import PolicyInterceptor.strictestRule
        assert(strictestRule((Auto, "pipeline:delete"), Nil) == ((Auto, "pipeline:delete")))
        assert(strictestRule((Auto, "pipeline:delete"), Seq(Auto -> "pipeline:update")) == ((Auto, "pipeline:delete")))
        assert(strictestRule((Auto, "pipeline:delete"), Seq(Approve -> "pipeline:update", Deny -> "tap:update")) == ((Deny, "tap:update")))
        assert(strictestRule((Approve, "pipeline:delete"), Seq(Approve -> "pipeline:update")) == ((Approve, "pipeline:delete")))
        assert(strictestRule((Auto, "pipeline:delete"), Seq(Deny -> "pipeline:update", Deny -> "tap:update")) == ((Deny, "pipeline:update")))
        assert(strictestRule((Deny, "pipeline:delete"), Seq(Deny -> "pipeline:update")) == ((Deny, "pipeline:delete")))
    }

    test("R7 / Ruling 1: members that cannot be loaded get the unreadable rule for the member action") {
        world.members("cat_lost") = None
        setPolicy(overrides("pipeline:far_away" -> Map("pipeline:delete" -> Deny)))
        assertDenied("cascade, members unreadable", asAgent("DELETE", P + "/catalog/cat_lost?mode=cascade&confirm=cat_lost"), Some("cat_lost"))
    }

    // ================================================================ R8, R9

    test("R8: pipeline:X -> job:kill = deny: a kill of a run of X is refused, of a run of Y runs, of an unknown token is refused") {
        world.runs("tok-x") = "orders_x"
        world.runs("tok-y") = "orders_y"
        world.exist("pipeline", "orders_x")
        overrideDecides("kill run of X", "pipeline", "orders_x", "job:kill") {
            asAgent("POST", P + "/job/kill", Some("""{"pipelineToken":"tok-x"}"""))
        }
        reset()
        setPolicy(overrides("pipeline:orders_x" -> Map("job:kill" -> Deny)))
        assertRan("kill run of Y", asAgent("POST", P + "/job/kill", Some("""{"pipelineToken":"tok-y"}""")))
        reset()
        assertDenied("kill unknown token", asAgent("POST", P + "/job/kill", Some("""{"pipelineToken":"tok-unknown"}""")), None)
    }

    test("R9: pipeline:X -> protect:reveal = deny: reveal on X refused, on Y unchanged") {
        world.exist("pipeline", "orders_x")
        overrideDecides("reveal X", "pipeline", "orders_x", "protect:reveal") {
            asAgent("POST", P + "/protect/reveal", Some("""{"pipeline":"orders_x","field":"ssn","values":["abc"]}"""))
        }
        reset()
        setPolicy(overrides("pipeline:orders_x" -> Map("protect:reveal" -> Deny)))
        assertRan("reveal Y", asAgent("POST", P + "/protect/reveal", Some("""{"pipeline":"orders_y","field":"ssn","values":["abc"]}""")))
    }

    // ================================================================ recovery

    private def asRecovery(method: String, target: String): Resp =
        send(Some(recovery), method, target, headers = Seq(AuditActor.HeaderIncident -> "inc-1"))

    test("Recovery: an incident-tagged DELETE /pipeline?pipeline=X with recovery override pipeline:X = off is refused") {
        val pol =
            AgentPolicy(recovery = RecoverySettings(mode = RecoverySettings.Autopilot), recoveryOverrides = Map("pipeline:orders_x" -> RecoverySettings.Off))
        setPolicy(pol)
        assertDenied("recovery off on X", asRecovery("DELETE", P + "/pipeline?pipeline=orders_x"), Some("orders_x"))
        reset()
        assertRan("recovery on Y (autopilot)", asRecovery("DELETE", P + "/pipeline?pipeline=orders_y"))
        reset()
        setPolicy(pol.copy(recoveryOverrides = Map("pipeline:orders_x" -> RecoverySettings.Propose)))
        world.exist("pipeline", "orders_x")
        assertHeld("recovery propose on X", asRecovery("DELETE", P + "/pipeline?pipeline=orders_x"), "pipeline", Some("orders_x"))
    }

    test("Recovery: with an unreadable target the strictest recovery override of that kind applies") {
        val base = AgentPolicy(recovery = RecoverySettings(mode = RecoverySettings.Autopilot))
        setPolicy(base.copy(recoveryOverrides = Map("pipeline:some_pipe" -> RecoverySettings.Off)))
        assertDenied("unreadable, a pipeline override off", asRecovery("DELETE", P + "/pipeline"), None)
        reset()
        setPolicy(base.copy(recoveryOverrides = Map("pipeline:some_pipe" -> RecoverySettings.Propose)))
        val r = asRecovery("DELETE", P + "/pipeline?pipeline=a&pipeline=b")
        assert(r.status == 202 && r.str("status").contains("pending_approval"), r.toString)
        reset()
        setPolicy(base.copy(recoveryOverrides = Map("tap:some_tap" -> RecoverySettings.Off)))
        assertRan("unreadable, only another kind off", asRecovery("DELETE", P + "/pipeline"))
    }

    // ================================================================ audit rows

    test("Audit: a run request's row names the route's target, not a decoy, and DELETE /pipeline's row names ?pipeline=") {
        assertRan("tap run", asAgent("POST", P + "/tap/run?name=decoy", Some("""{"name":"tap_x"}""")))
        eventually(assert(entries.asScala.exists(e => e.category == "tap" && e.action == "run"), entries.toString))
        assert(entries.asScala.find(e => e.category == "tap" && e.action == "run").get.resourceName.contains("tap_x"))
        reset()
        assertRan("pipeline delete", asAgent("DELETE", P + "/pipeline?pipeline=orders_x"))
        eventually(assert(entries.asScala.exists(e => e.category == "pipeline" && e.action == "delete"), entries.toString))
        assert(entries.asScala.find(e => e.category == "pipeline" && e.action == "delete").get.resourceName.contains("orders_x"))
    }

    // ================================================================ C1-C4

    test("C1 (pin): query-named routes keep their v1.66.0 answer") {
        val routes = Seq(
            ("DELETE", "/tap?name=tap_x", "tap", "tap:delete"),
            ("DELETE", "/tap/state?name=tap_x", "tap", "tap:update"),
            ("DELETE", "/tap/ledger?name=tap_x", "tap", "tap:update"),
            ("POST", "/tap/version/restore?name=tap_x&version=2", "tap", "tap:update"),
            ("POST", "/pipeline/version/restore?name=tap_x&version=2", "pipeline", "pipeline:update")
        )
        for ((m, t, kind, action) <- routes) {
            reset()
            setPolicy(overrides(s"$kind:tap_x" -> Map(action -> Deny)))
            val r = asAgent(m, P + t)
            assert(r.status == 403 && r.str("errorKind").contains("policy_denied"), s"$m $t: $r")
            assert(hits.isEmpty)
            reset()
            setPolicy(overrides(s"$kind:$Unrelated" -> Map(action -> Deny)))
            assertRan(s"$m $t [no override]", asAgent(m, P + t))
        }
    }

    test("C1: a repeated `name` is unreadable: the strictest tap override applies") {
        setPolicy(overrides("tap:some_tap" -> Map("tap:delete" -> Deny)))
        assertDenied("DELETE /tap?name=a&name=b", asAgent("DELETE", P + "/tap?name=tap_a&name=tap_b"), None)
        reset()
        setPolicy(overrides("tap:some_tap" -> Map("tap:run" -> Deny)))
        assertRan("DELETE /tap?name=a&name=b, no override sets tap:delete", asAgent("DELETE", P + "/tap?name=tap_a&name=tap_b"))
    }

    test("C2 (pin): path-named routes keep their v1.66.0 answer") {
        val routes = Seq(
            ("/pipelines/orders_x/rename", "pipeline:delete:rename"),
            ("/pipelines/orders_x/codegen-scripts/dq/regenerate", "pipeline:update:codegen-scripts"),
            ("/pipelines/orders_x/codegen-scripts/dq/versions/2/restore", "pipeline:update:codegen-scripts"),
            ("/pipelines/orders_x/codegen-scripts/dq/pull", "pipeline:update")
        )
        for ((t, action) <- routes) {
            reset()
            setPolicy(overrides("pipeline:orders_x" -> Map(action -> Deny)))
            val r = asAgent("POST", P + t, Some("{}"))
            assert(r.status == 403 && r.str("errorKind").contains("policy_denied"), s"$t: $r")
            assert(hits.isEmpty)
            reset()
            setPolicy(overrides("pipeline:orders_y" -> Map(action -> Deny)))
            assertRan(t + " [no override]", asAgent("POST", P + t, Some("{}")))
        }
    }

    test("C3 (pin): routes with no pipeline or tap target follow the instance-wide mode only") {
        val everyOverride = overrides(
            "pipeline:s1" -> Map("pipeline:*" -> Deny, "job:kill" -> Deny, "secret:write" -> Deny, "code-repo:write" -> Deny),
            "tap:s1" -> Map("tap:*" -> Deny),
            "pipeline:orders_x" -> Map("job:kill" -> Deny)
        )
        val calls = Seq(
            ("PUT", "/secrets/s1", Some("""{"value":"v"}"""), "secret:write"),
            ("DELETE", "/secrets/s1", None, "secret:write"),
            ("PUT", "/code-repo", Some("""{"name":"s1"}"""), "code-repo:write"),
            ("DELETE", "/pipeline/status?pipelinetoken=tok-x", None, "job:kill")
        )
        world.runs("tok-x") = "orders_x"
        for ((m, t, body, action) <- calls) {
            reset()
            setPolicy(everyOverride)
            assertRan(s"$m $t [overrides only]", asAgent(m, P + t, body))
            reset()
            setPolicy(AgentPolicy(actions = Map(action -> Deny)))
            val r = asAgent(m, P + t, body)
            assert(r.status == 403 && r.str("errorKind").contains("policy_denied"), s"$m $t [instance deny]: $r")
        }
    }

    test("C3: a tap-prompt save is no longer matched to a tap's override; the instance-wide mode still applies") {
        setPolicy(overrides("tap:tap_x" -> Map("tap:update" -> Deny)))
        assertRan("POST /tap-prompts {name: tap_x}", asAgent("POST", P + "/tap-prompts", Some("""{"name":"tap_x","text":"hint"}""")))
        reset()
        setPolicy(AgentPolicy(actions = Map("tap:update" -> Deny)))
        val r = asAgent("POST", P + "/tap-prompts", Some("""{"name":"tap_x","text":"hint"}"""))
        assert(r.status == 403 && r.str("errorKind").contains("policy_denied"), r.toString)
    }

    test("C4 (pin): validation schema upload and generation follow the instance-wide mode") {
        val upload = () =>
            send(
                Some(agent),
                "POST",
                P + "/config/upload?type=validation",
                Some(multipart(Nil, "orders.json", "{}")),
                Some("multipart/form-data; boundary=" + Boundary)
            )
        val generate = () => asAgent("POST", P + "/config/generate-schema", Some("""{"name":"orders.json","sample":"a,b"}"""))
        assertRan("upload, no policy", upload())
        reset()
        assertRan("generate, no policy", generate())
        reset()
        setPolicy(AgentPolicy(actions = Map("config:write" -> Deny)))
        val u = upload()
        assert(u.status == 403 && u.str("errorKind").contains("policy_denied"), u.toString)
        reset()
        setPolicy(AgentPolicy(actions = Map("pipeline:update" -> Deny)))
        val g = generate()
        assert(g.status == 403 && g.str("errorKind").contains("policy_denied"), g.toString)
    }
}

object PolicyOverrideAppliesSpec {
    @volatile var env: DatrisEnvironment = _
    val keys = new ConcurrentHashMap[String, ResolvedKey]()
    val users: Map[String, User] = Map("root" -> ChatAuthorityFixtures.root)

    /** What the gate may look up: existing items, catalog members, runs. */
    object world {
        val existing = scala.collection.concurrent.TrieMap[(String, String), Int]()
        val members = scala.collection.concurrent.TrieMap[String, Option[Seq[(String, String)]]]()
        val runs = scala.collection.concurrent.TrieMap[String, String]()
        @volatile var existsFails: Boolean = false
        def exist(kind: String, name: String): Unit = existing.put(kind -> name, 7)
        def reset(): Unit = { existing.clear(); members.clear(); runs.clear(); existsFails = false }
    }

    object FakeLookups extends PolicyTargets.Lookups {
        def exists(kind: String, name: String): Boolean = {
            if (world.existsFails) throw new IllegalStateException("config store unreachable")
            world.existing.contains(kind -> name)
        }
        def catalogMembers(catalog: String): Option[Seq[(String, String)]] = world.members.getOrElse(catalog, Some(Nil))
        def pipelineOfRun(pipelineToken: String): Option[String] = world.runs.get(pipelineToken)
    }
}

/** In-memory pending actions; an existing pipeline or tap has version 7. */
class PolicyOverrideStore extends DecisionSitesStore {
    override def currentVersion(resourceType: String, name: String): Option[Int] =
        PolicyOverrideAppliesSpec.world.existing.get(resourceType -> name)
}

/** Attaches the test identity the way TenantInterceptor does: a key
  * (`x-test-identity`) or a person's sign-in session (`x-test-user`). With API
  * keys off it records the verified replay of an approval as
  * TenantInterceptor does (see DecisionSitesIdentity). */
class PolicyOverrideIdentity extends HandlerInterceptor {
    override def preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean = {
        TenantContext.set(PolicyOverrideAppliesSpec.env)
        Option(request.getHeader("x-test-identity")).flatMap(id => Option(PolicyOverrideAppliesSpec.keys.get(id))).foreach { rk =>
            request.setAttribute(TenantInterceptor.ResolvedKeyAttr, rk)
        }
        Option(request.getHeader("x-test-user")).flatMap(PolicyOverrideAppliesSpec.users.get).foreach(UserContext.set)
        val env = PolicyOverrideAppliesSpec.env
        if (env != null && !env.useApiKeys)
            ai.datris.policy.ReplayAuthority.verify(request, PolicyInterceptor.store) match {
                case ai.datris.policy.ReplayAuthority.Replay(pa) =>
                    val anonymous = ResolvedKey(None, "anonymous", Seq(Capability.FullAccess), isLegacyFullAccess = true)
                    request.setAttribute(TenantInterceptor.ReplayVerifiedAttr, TenantInterceptor.verifiedOf(pa, anonymous, None, anonymous, useApiKeys = false))
                case _ =>
            }
        true
    }
    override def afterCompletion(request: HttpServletRequest, response: HttpServletResponse, handler: Any, ex: Exception): Unit = {
        UserContext.clear()
        TenantContext.clear()
    }
}

@Configuration
@EnableWebMvc
class PolicyOverrideMvcConfig extends WebMvcConfigurer {
    @Bean def multipartResolver: StandardServletMultipartResolver = new StandardServletMultipartResolver

    override def addInterceptors(registry: InterceptorRegistry): Unit = {
        registry.addInterceptor(new PolicyOverrideIdentity).addPathPatterns("/api/**")
        registry.addInterceptor(new CapabilityInterceptor).addPathPatterns("/api/**")
        registry.addInterceptor(new PolicyInterceptor).addPathPatterns("/api/**")
        registry.addInterceptor(new RoleEnforcementInterceptor).addPathPatterns("/api/**")
        registry.addInterceptor(new AuditInterceptor).addPathPatterns("/api/**")
    }
}
