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
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.web.servlet.DispatcherServlet
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import scala.collection.JavaConverters._

/** Story: a per-pipeline or per-tap policy override applies on every route
  * that acts on it (plans/stories/pipeline-delete-policy-override-applies.md),
  * implementer's pins beside PolicyOverrideAppliesSpec, on the same
  * production chain (PolicyFormsMvcConfig: PolicyOverrideMvcConfig's
  * interceptors, and a Jackson converter built as Spring Boot builds it,
  * whose mapper PolicyBodyMapperWiring gives the gate) in front of handlers
  * that bind their arguments as the application's do (the same `@RequestBody`
  * types):
  *   - the gate and the handler read the same target from the same body
  *     bytes: a body the gate cannot decode exactly as the JSON converter
  *     does (a declared non-UTF-8 charset, malformed or overlong UTF-8, a
  *     UTF-16 body, a repeated key on a bean-bound route, trailing content)
  *     is unreadable, so the strictest rule applies; with no rule of that
  *     kind it still runs;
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
        // Boot's HttpEncodingAutoConfiguration registers this filter first
        // (UTF-8, request encoding forced): the converter then reads a body
        // with no declared charset as UTF-8, as in the application.
        val encoding = new org.springframework.web.filter.CharacterEncodingFilter("UTF-8", true, false)
        Seq("encoding" -> encoding, "policyBody" -> new PolicyBodyCacheFilter, "auditBody" -> new AuditBodyCacheFilter).foreach { case (name, f) =>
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
        app.register(classOf[PolicyFormsMvcConfig], classOf[PolicyFormsController])
        val w = Tomcat.addServlet(ctx, "dispatcher", new DispatcherServlet(app))
        w.setLoadOnStartup(1)
        w.setMultipartConfigElement(new MultipartConfigElement(base.getAbsolutePath))
        ctx.addServletMappingDecoded("/", "dispatcher")
        tomcat.start()
        port = tomcat.getConnector.getLocalPort
        this.app = app
    }

    private var app: AnnotationConfigWebApplicationContext = _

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
        // The gate reads bodies with the handlers' own mapper (restored by GlobalStateFixture).
        PolicyBodyMapperWiring.wire(Seq(app.getBean(classOf[RequestMappingHandlerAdapter])))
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

    private def send(method: String, target: String, body: String, contentType: String): (Int, String) =
        sendBytes(method, target, body.getBytes(StandardCharsets.UTF_8), contentType)

    private def sendBytes(method: String, target: String, body: Array[Byte], contentType: String): (Int, String) = {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + target))
            .header("x-test-identity", agentKey.label)
            .header("x-api-key", "test-key-value")
            .header("Content-Type", contentType)
            .method(method, HttpRequest.BodyPublishers.ofByteArray(body))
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
    // ================================================================ the gate reads the body as the handler binds it

    /** (route, target kind, body field, action, policy override key). The
      * handler answers `bound <value>` with the value it bound. */
    private val BodyRoutes: Seq[(String, String, String, String)] = Seq(
        ("/api/v1/tap/run", "tap", "name", "tap:run"),
        ("/api/v1/tap", "tap", "name", "tap:create"),
        ("/api/v1/tap/script", "tap", "tapName", "tap:update"),
        ("/api/v1/pipeline", "pipeline", "name", "pipeline:create"),
        ("/api/v1/protect/reveal", "pipeline", "pipeline", "protect:reveal"),
        ("/api/v1/job/kill", "pipeline", "pipelineToken", "job:kill")
    )

    /** The value that names X on each route: the name, or (kill) a run of X. */
    private def valueFor(field: String): String = if (field == "pipelineToken") "tokX" else "X"

    private def bytes(parts: Any*): Array[Byte] = parts.flatMap {
        case s: String => s.getBytes(StandardCharsets.UTF_8).toSeq
        case b: Array[Byte] => b.toSeq
        case i: Int => Seq(i.toByte)
    }.toArray

    private def utf16le(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_16LE)

    /** Bodies whose target the handler binds as X while a lenient UTF-8 /
      * Gson reading saw something else, or could not be sure: every one is
      * unreadable to the gate. */
    private def differentialBodies(field: String): Seq[(String, Array[Byte], String)] = {
        val v = valueFor(field)
        // `X` written as the overlong two-byte sequence C1 98
        val overlong = bytes("{\"" + field + "\":\"" + v.dropRight(1), 0xc1, 0x98, "\"}")
        // ISO-2022-JP: ESC $ B ... ESC ( B turns the decoy pair into kanji inside "a"
        val middle0 = "\",\"" + field + "\":\"decoy\",\"b\":\""
        // an even number of bytes, so they pair up as two-byte characters
        val middle = if (middle0.length % 2 == 0) middle0 else middle0.replace("decoy", "decoyy")
        val iso = bytes("{\"" + field + "\":\"" + v + "\",\"a\":\"", 0x1b, "$B" + middle, 0x1b, "(B\"}")
        Seq(
            ("overlong UTF-8", overlong, "application/json"),
            ("declared ISO-2022-JP", iso, "application/json;charset=ISO-2022-JP"),
            ("UTF-16LE without a charset", utf16le("{\"" + field + "\":\"" + v + "\"}"), "application/json"),
            ("declared UTF-16", ("{\"" + field + "\":\"" + v + "\"}").getBytes(StandardCharsets.UTF_16), "application/json;charset=UTF-16"),
            ("trailing content", bytes("{\"" + field + "\":\"" + v + "\"} {\"" + field + "\":\"decoy\"}"), "application/json")
        )
    }

    test("a body the gate cannot read exactly as the JSON converter does is unreadable: the strictest rule applies, and with none it runs") {
        PolicyOverrideAppliesSpec.world.runs("tokX") = "X"
        for ((route, kind, field, action) <- BodyRoutes; (what, body, ct) <- differentialBodies(field)) {
            PolicyIO.currentOverride = AgentPolicy(overrides = Map(s"$kind:X" -> Map(action -> Deny)))
            val (s1, b1) = sendBytes("POST", route, body, ct)
            assert(s1 == 403 && str(b1, "errorKind").contains("policy_denied"), s"$route $what [deny on $kind:X]: $s1 $b1")
            assert(str(b1, "resource").isEmpty, s"$route $what: unreadable names no resource: $b1")
            // No rule of that kind sets the action: the request runs, and the
            // handler binds what it binds (X for the decoding differentials).
            PolicyIO.currentOverride = AgentPolicy()
            val (s2, b2) = sendBytes("POST", route, body, ct)
            // It reaches the converter, which binds it or refuses it (400);
            // the policy does not stop it.
            assert(s2 == 400 || (s2 == 200 && b2.startsWith("bound ")), s"$route $what [no rule]: $s2 $b2")
            // The declared-charset differential: the converter binds X where a
            // UTF-8 reading of the same bytes sees the decoy.
            if (what == "declared ISO-2022-JP") assert(b2 == "bound " + valueFor(field), s"$route $what: the handler binds X: $b2")
        }
    }

    test("the same bytes read the same way: a BOM, an escaped key name and a declared UTF-8 charset name X for gate and handler alike") {
        PolicyOverrideAppliesSpec.world.runs("tokX") = "X"
        for ((route, kind, field, action) <- BodyRoutes) {
            val v = valueFor(field)
            val forms = Seq(
                ("BOM", bytes(0xef, 0xbb, 0xbf, "{\"" + field + "\":\"" + v + "\"}"), "application/json"),
                ("escaped key", bytes("{\"" + field.head + field.tail.map(c => "\\u%04x".format(c.toInt)).mkString + "\":\"" + v + "\"}"), "application/json"),
                ("charset=utf-8", bytes("{\"" + field + "\":\"" + v + "\"}"), "application/json; charset=utf-8")
            )
            for ((what, body, ct) <- forms) {
                PolicyIO.currentOverride = AgentPolicy(overrides = Map(s"$kind:X" -> Map(action -> Deny)))
                val (s1, b1) = sendBytes("POST", route, body, ct)
                assert(s1 == 403 && str(b1, "resource").contains("X"), s"$route $what [deny on $kind:X]: $s1 $b1")
                PolicyIO.currentOverride = AgentPolicy(overrides = Map(s"$kind:other" -> Map(action -> Deny)))
                val (s2, b2) = sendBytes("POST", route, body, ct)
                assert(s2 == 200 && b2 == "bound " + v, s"$route $what [override on another item]: $s2 $b2")
            }
        }
    }

    test("a repeated target key: a Map-bound handler binds the last value (judged on it); a bean-bound handler is unreadable") {
        PolicyIO.currentOverride = AgentPolicy(overrides = Map("tap:X" -> Map("tap:*" -> Deny)))
        val (m, mb) = send("POST", "/api/v1/tap/script", """{"tapName":"decoy","tapName":"X"}""", "application/json")
        assert(m == 403 && str(mb, "resource").contains("X"), s"$m $mb")
        PolicyIO.currentOverride = AgentPolicy(overrides = Map("tap:decoy" -> Map("tap:*" -> Deny)))
        val (m2, mb2) = send("POST", "/api/v1/tap/script", """{"tapName":"decoy","tapName":"X"}""", "application/json")
        assert(m2 == 200 && mb2 == "bound X", s"$m2 $mb2")
        for ((route, kind) <- Seq("/api/v1/tap" -> "tap", "/api/v1/pipeline" -> "pipeline")) {
            PolicyIO.currentOverride = AgentPolicy(overrides = Map(s"$kind:some_item" -> Map(s"$kind:create" -> Deny)))
            val (b, bb) = send("POST", route, """{"name":"decoy","name":"X"}""", "application/json")
            assert(b == 403 && str(bb, "resource").isEmpty, s"$route: $b $bb")
        }
    }

    test("PolicyBodyMapperWiring: the gate gets the JSON converter's own mapper; a converter it cannot mirror makes body targets unreadable") {
        val adapter = app.getBean(classOf[RequestMappingHandlerAdapter])
        val conv = adapter.getMessageConverters.asScala.collectFirst { case j: MappingJackson2HttpMessageConverter => j }.get
        assert(PolicyTargets.bodyMapper eq conv.getObjectMapper)
        PolicyBodyMapperWiring.wire(Seq(new RequestMappingHandlerAdapter {
            setMessageConverters(java.util.Collections.singletonList[org.springframework.http.converter.HttpMessageConverter[_]](
                new org.springframework.http.converter.json.GsonHttpMessageConverter()
            ))
        }))
        assert(PolicyTargets.bodyMapper == null)
        PolicyIO.currentOverride = AgentPolicy(overrides = Map("tap:some_tap" -> Map("tap:run" -> Deny)))
        val (s, b) = send("POST", "/api/v1/tap/run", """{"name":"tap_x"}""", "application/json")
        assert(s == 403 && str(b, "resource").isEmpty, s"$s $b")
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

    // The application's own @RequestBody types for each body-named route.
    @PostMapping(path = Array("/tap/run"), consumes = Array(MediaType.APPLICATION_JSON_VALUE))
    def runTap(@RequestBody body: java.util.Map[String, Any]): String = "bound " + body.get("name")

    @PostMapping(path = Array("/tap"), consumes = Array(MediaType.APPLICATION_JSON_VALUE))
    def saveTap(@RequestBody tap: ai.datris.model.TapConfig): String = "bound " + tap.name

    @PostMapping(path = Array("/tap/script"), consumes = Array(MediaType.APPLICATION_JSON_VALUE))
    def storeScript(@RequestBody body: java.util.Map[String, String]): String = "bound " + body.get("tapName")

    @PostMapping(path = Array("/pipeline"), consumes = Array(MediaType.APPLICATION_JSON_VALUE))
    def savePipeline(@RequestBody config: ai.datris.model.PipelineConfig): String = "bound " + config.name

    @PostMapping(path = Array("/protect/reveal"), consumes = Array(MediaType.APPLICATION_JSON_VALUE))
    def reveal(@RequestBody body: ai.datris.api.RevealRequest): String = "bound " + body.pipeline

    @PostMapping(path = Array("/job/kill"), consumes = Array(MediaType.APPLICATION_JSON_VALUE))
    def kill(@RequestBody body: java.util.Map[String, Any]): String = "bound " + body.get("pipelineToken")
}

/** PolicyOverrideMvcConfig's chain, with the JSON converter's mapper built as
  * Spring Boot builds the application's (ParameterNamesModule, unknown
  * properties ignored). */
@org.springframework.context.annotation.Configuration
@org.springframework.web.servlet.config.annotation.EnableWebMvc
class PolicyFormsMvcConfig extends org.springframework.web.servlet.config.annotation.WebMvcConfigurer {
    @org.springframework.context.annotation.Bean
    def multipartResolver: org.springframework.web.multipart.support.StandardServletMultipartResolver =
        new org.springframework.web.multipart.support.StandardServletMultipartResolver

    override def extendMessageConverters(converters: java.util.List[org.springframework.http.converter.HttpMessageConverter[_]]): Unit =
        converters.asScala.foreach {
            case j: MappingJackson2HttpMessageConverter =>
                j.setObjectMapper(
                    org.springframework.http.converter.json.Jackson2ObjectMapperBuilder.json()
                        .modulesToInstall(new com.fasterxml.jackson.module.paramnames.ParameterNamesModule())
                        .build[com.fasterxml.jackson.databind.ObjectMapper]()
                )
            case _ =>
        }

    override def addInterceptors(registry: org.springframework.web.servlet.config.annotation.InterceptorRegistry): Unit =
        new PolicyOverrideMvcConfig().addInterceptors(registry)
}
