package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{CapabilityScopes, ScopeDenialFixtures}
import ai.datris.model.{Capability, DatrisEnvironment, ResolvedKey}
import ai.datris.policy._
import ai.datris.testsupport.GlobalStateFixture
import com.google.gson.JsonParser
import jakarta.servlet.MultipartConfigElement
import jakarta.servlet.http.HttpServletRequest
import org.apache.catalina.startup.Tomcat
import org.apache.tomcat.util.descriptor.web.{FilterDef, FilterMap}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.{BeforeAndAfterAll, BeforeAndAfterEach}
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation._
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.servlet.DispatcherServlet

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/** Story: a per-pipeline or per-tap policy override applies on every route
  * that acts on it (plans/stories/pipeline-delete-policy-override-applies.md),
  * implementer's pins beside PolicyOverrideAppliesSpec, on the same
  * production chain (PolicyOverrideMvcConfig) in front of handlers that bind
  * their arguments as the application's do:
  *   - a multipart form field is visible to the gate (`getParameterValues`,
  *     the dispatcher has parsed the parts) without consuming the upload: the
  *     handler still binds the field and reads the whole file;
  *   - C4, the documented exception (docs/agent-policy.mdx): validation
  *     schema upload and generation follow the instance-wide mode only; no
  *     pipeline override applies, whatever name the body, query or form
  *     carries. */
class PolicyOverrideFormsSpec extends AnyFunSuite with BeforeAndAfterAll with BeforeAndAfterEach with GlobalStateFixture {

    import PolicyMode.Deny

    private var tomcat: Tomcat = _
    private var port: Int = 0
    private var savedLookups: PolicyTargets.Lookups = _
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val store = new PolicyOverrideStore

    private def baseEnv: DatrisEnvironment =
        ScopeDenialFixtures.auditEnv(logReads = false).copy(useUserAuth = true, useApiKeys = true, useAgentPolicy = true)

    private val agentKey = ResolvedKey(None, "forms-agent-key", Capability.parseList(Seq("*:*")), isLegacyFullAccess = false, keyId = Some("k_forms"))

    override def beforeAll(): Unit = {
        super.beforeAll()
        assume(!sys.env.get("CAPABILITY_ENFORCEMENT").exists(_.equalsIgnoreCase("log-only")), "log-only set in this environment")
        assume(sys.env.get(CapabilityScopes.InertScopesEnv).isEmpty, CapabilityScopes.InertScopesEnv + " is set in this environment")
        org.apache.catalina.webresources.TomcatURLStreamHandlerFactory.disable()
        val base = Files.createTempDirectory("policy-override-forms").toFile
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
        app.register(classOf[PolicyOverrideMvcConfig], classOf[PolicyFormsController])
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
        PolicyOverrideAppliesSpec.env = baseEnv
        GlobalStateFixture.installEnv(baseEnv)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
        PolicyOverrideAppliesSpec.keys.put(agentKey.label, agentKey)
        savedLookups = PolicyTargets.lookups
        PolicyTargets.lookups = PolicyOverrideAppliesSpec.FakeLookups
        PolicyOverrideAppliesSpec.world.reset()
        PolicyInterceptor.store = store
        store.clear()
        PolicyFormsController.reached.set(0)
        PolicyIO.currentOverride = AgentPolicy()
    }

    override def afterEach(): Unit =
        try {
            PolicyIO.currentOverride = null
            PolicyInterceptor.store = PolicyInterceptor.MongoStore
            PolicyTargets.lookups = savedLookups
            AuditLog.sinkOverride = null
            PolicyOverrideAppliesSpec.keys.remove(agentKey.label)
            PolicyOverrideAppliesSpec.env = null
        } finally super.afterEach()

    private val Boundary = "datris-forms-boundary"

    private def multipart(fields: Seq[(String, String)], fileName: String, content: String): String =
        fields.map { case (k, v) => "--" + Boundary + "\r\nContent-Disposition: form-data; name=\"" + k + "\"\r\n\r\n" + v + "\r\n" }.mkString +
            "--" + Boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + fileName + "\"\r\nContent-Type: text/csv\r\n\r\n" +
            content + "\r\n--" + Boundary + "--\r\n"

    private def send(method: String, target: String, body: String, contentType: String): (Int, String) = {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + target))
            .header("x-test-identity", agentKey.label)
            .header("x-api-key", "test-key-value")
            .header("Content-Type", contentType)
            .method(method, HttpRequest.BodyPublishers.ofByteArray(body.getBytes(StandardCharsets.UTF_8)))
            .build()
        val r = client.send(req, HttpResponse.BodyHandlers.ofString())
        (r.statusCode(), Option(r.body()).getOrElse(""))
    }

    private def upload(target: String, fields: Seq[(String, String)], fileName: String = "orders.csv", content: String = "a,b\n1,2"): (Int, String) =
        send("POST", target, multipart(fields, fileName, content), "multipart/form-data; boundary=" + Boundary)

    private def str(body: String, k: String): Option[String] =
        try Option(JsonParser.parseString(body).getAsJsonObject.get(k)).filter(!_.isJsonNull).map(_.getAsString)
        catch { case _: Exception => None }

    test("a multipart form field is visible to the gate, and the handler still binds it and reads the whole upload") {
        val content = "id,amount\n" + (1 to 2000).map(i => s"$i,${i * 3}").mkString("\n")
        PolicyIO.currentOverride = AgentPolicy(overrides = Map("pipeline:orders_x" -> Map("document:upload" -> Deny)))
        val (s1, b1) = upload("/api/v1/pipeline/upload", Seq("pipeline" -> "orders_x"), content = content)
        assert(s1 == 403 && str(b1, "errorKind").contains("policy_denied") && str(b1, "resource").contains("orders_x"), s"$s1 $b1")
        assert(PolicyFormsController.reached.get == 0, "the handler was reached")

        // The gate read the same form field on a request that runs: the
        // handler still binds it and reads every byte of the file part.
        PolicyIO.currentOverride = AgentPolicy(overrides = Map("pipeline:orders_y" -> Map("document:upload" -> Deny)))
        val (s2, b2) = upload("/api/v1/pipeline/upload", Seq("pipeline" -> "orders_x"), content = content)
        assert(s2 == 200, s"$s2 $b2")
        assert(b2 == "pipeline=orders_x bytes=" + content.getBytes(StandardCharsets.UTF_8).length + " last=" + content.takeRight(8), b2)
    }

    test("a form field and a query parameter of the same name are two values: unreadable, the strictest override applies") {
        PolicyIO.currentOverride = AgentPolicy(overrides = Map("pipeline:some_pipe" -> Map("document:upload" -> Deny)))
        val (s, b) = upload("/api/v1/pipeline/upload?pipeline=orders_y", Seq("pipeline" -> "orders_x"))
        assert(s == 403 && str(b, "errorKind").contains("policy_denied"), s"$s $b")
        assert(str(b, "resource").isEmpty, b)
    }

    test("C4: schema upload and generation follow the instance-wide mode only, whatever pipeline name they carry") {
        val named = "orders.json"
        PolicyIO.currentOverride = AgentPolicy(overrides =
            Map(
                "pipeline:" + named -> Map("pipeline:*" -> Deny, "config:write" -> Deny),
                "pipeline:orders" -> Map("pipeline:*" -> Deny, "config:write" -> Deny)
            )
        )
        val (g, gb) =
            send("POST", "/api/v1/config/generate-schema?name=orders", """{"name":"orders.json","pipeline":"orders","sample":"a,b"}""", "application/json")
        assert(g == 200 && gb == "generated", s"$g $gb")
        val (u, ub) =
            upload("/api/v1/config/upload?type=validation&name=orders", Seq("pipeline" -> "orders", "name" -> named), fileName = named, content = "{}")
        assert(u == 200 && ub == "uploaded", s"$u $ub")
        // the instance-wide mode still decides
        PolicyIO.currentOverride = AgentPolicy(actions = Map("pipeline:update" -> Deny))
        val (g2, gb2) = send("POST", "/api/v1/config/generate-schema", """{"name":"orders.json","sample":"a,b"}""", "application/json")
        assert(g2 == 403 && str(gb2, "errorKind").contains("policy_denied"), s"$g2 $gb2")
    }

    test("PolicyTargets: the C4 routes are rows of kind none") {
        assert(PolicyTargets.rowFor("POST", "/api/v1/config/upload").map(_.kind).contains("none"))
        assert(PolicyTargets.rowFor("POST", "/api/v1/config/generate-schema").map(_.kind).contains("none"))
        // HEAD is decided as GET: no gateable row
        assert(PolicyTargets.rowFor("HEAD", "/api/v1/config/generate-schema").isEmpty)
    }
}

object PolicyFormsController {
    val reached = new java.util.concurrent.atomic.AtomicInteger(0)
}

/** Handlers binding their arguments as the application's do. */
@RestController
@RequestMapping(Array("/api/v1"))
class PolicyFormsController {

    @PostMapping(path = Array("/pipeline/upload"), consumes = Array(MediaType.MULTIPART_FORM_DATA_VALUE))
    def upload(@RequestParam("pipeline") pipeline: String, @RequestParam("file") file: MultipartFile): String = {
        PolicyFormsController.reached.incrementAndGet()
        val bytes = file.getBytes
        "pipeline=" + pipeline + " bytes=" + bytes.length + " last=" + new String(bytes, StandardCharsets.UTF_8).takeRight(8)
    }

    @PostMapping(path = Array("/config/generate-schema"), consumes = Array(MediaType.APPLICATION_JSON_VALUE))
    def generateSchema(r: HttpServletRequest): String = "generated"

    @PostMapping(path = Array("/config/upload"))
    def uploadConfig(@RequestParam("file") file: MultipartFile): String = "uploaded"
}
