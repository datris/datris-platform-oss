package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.model.DatrisEnvironment
import ai.datris.policy.{AgentPolicy, PolicyGate, PolicyIO, PolicyReplay}
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.InMemoryUserDb
import jakarta.servlet.MultipartConfigElement
import jakarta.servlet.http.HttpServletRequest
import org.apache.catalina.startup.Tomcat
import org.apache.tomcat.util.descriptor.web.{FilterDef, FilterMap}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.{BeforeAndAfterAll, BeforeAndAfterEach}
import org.springframework.context.annotation.{Bean, Configuration}
import org.springframework.web.bind.annotation._
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.multipart.support.StandardServletMultipartResolver
import org.springframework.web.servlet.DispatcherServlet
import org.springframework.web.servlet.config.annotation.{EnableWebMvc, InterceptorRegistry, WebMvcConfigurer}

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue

/** plans/stories/approval-token-bound-to-request.md, lead ruling (c): once
  * PolicyBodyCacheFilter caches a multipart body that carries the approval
  * header, Spring's multipart resolver (eager, as Spring Boot configures it:
  * it parses before any interceptor runs) must not fail on the consumed
  * stream. Such a request is never the approved one (multipart is not
  * queueable), so it is refused 403 `policy_replay_rejected` by
  * PolicyInterceptor, not answered 400/500 by the resolver; a multipart
  * request WITHOUT the header is untouched and its handler gets the file.
  *
  * Runs an embedded Tomcat with the servlet's multipart config and a
  * StandardServletMultipartResolver bean (as the application's), the
  * production PolicyBodyCacheFilter and the real PolicyInterceptor in front of
  * an upload handler. */
class ApprovalHeaderMultipartSpec extends AnyFunSuite with BeforeAndAfterAll with BeforeAndAfterEach with GlobalStateFixture {

    private var tomcat: Tomcat = _
    private var port: Int = 0
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val audit = new ConcurrentLinkedQueue[AuditEntry]()

    private def env: DatrisEnvironment =
        InMemoryUserDb.env(useAuditLog = true).copy(useAgentPolicy = true, useApiKeys = false, useUserAuth = false)

    override def beforeAll(): Unit = {
        super.beforeAll()
        org.apache.catalina.webresources.TomcatURLStreamHandlerFactory.disable()
        val base = Files.createTempDirectory("approval-multipart").toFile
        tomcat = new Tomcat()
        tomcat.setBaseDir(base.getAbsolutePath)
        tomcat.setPort(0)
        tomcat.getConnector.setProperty("address", "127.0.0.1")
        val ctx = tomcat.addContext("", base.getAbsolutePath)
        val fd = new FilterDef()
        fd.setFilterName("policyBody")
        fd.setFilter(new PolicyBodyCacheFilter)
        ctx.addFilterDef(fd)
        val fm = new FilterMap()
        fm.setFilterName("policyBody")
        fm.addURLPattern("/*")
        ctx.addFilterMap(fm)
        val app = new AnnotationConfigWebApplicationContext()
        app.register(classOf[ApprovalHeaderMultipartMvcConfig], classOf[ApprovalHeaderMultipartController])
        val w = Tomcat.addServlet(ctx, "dispatcher", new DispatcherServlet(app))
        w.setLoadOnStartup(1)
        w.setMultipartConfigElement(new MultipartConfigElement(base.getAbsolutePath))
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
        AuditLog.sinkOverride = (e: AuditEntry) => { audit.add(e); () }
        GlobalStateFixture.installEnv(env)
        PolicyIO.currentOverride = AgentPolicy()
        ApprovalHeaderMultipartController.reached.clear()
        audit.clear()
    }

    override def afterEach(): Unit = {
        try {
            PolicyIO.currentOverride = null
            AuditLog.sinkOverride = null
        } finally super.afterEach()
    }

    private val Boundary = "datris-test-boundary"

    private def multipart(content: String): String =
        "--" + Boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"orders.csv\"\r\nContent-Type: text/csv\r\n\r\n" +
            content + "\r\n--" + Boundary + "--\r\n"

    private def upload(body: String, headers: (String, String)*): (Int, String) = {
        val b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/pipeline/upload?pipeline=orders"))
        b.header("Content-Type", "multipart/form-data; boundary=" + Boundary)
        headers.foreach { case (k, v) => b.header(k, v) }
        val r = client.send(b.POST(HttpRequest.BodyPublishers.ofByteArray(body.getBytes(StandardCharsets.UTF_8))).build(), HttpResponse.BodyHandlers.ofString())
        (r.statusCode(), Option(r.body()).getOrElse(""))
    }

    private def refused(r: (Int, String)): Boolean = r._1 == 403 && r._2.contains("\"errorKind\":\"policy_replay_rejected\"")

    test("a multipart upload with no approval header is untouched: the handler gets the file") {
        val r = upload(multipart("a,b\n1,2"))
        assert(r == (200, "file:a,b\n1,2"), r.toString)
    }

    test("a multipart upload carrying the approval header is refused 403 by the policy gate, not failed by the multipart resolver") {
        for (header <- Seq("pa_none.whatever", "pa_x")) {
            ApprovalHeaderMultipartController.reached.clear()
            audit.clear()
            val r = upload(multipart("a,b\n1,2"), PolicyReplay.HeaderApproval -> header)
            assert(refused(r), header + ": " + r)
            assert(ApprovalHeaderMultipartController.reached.isEmpty, "the handler was reached")
            assert(audit.toArray.count { case e: AuditEntry => e.category == "security" && e.action == "denied" } == 1, audit.toString)
        }
    }

    test("a multipart upload over the body-cache limit carrying the approval header is refused 403 too") {
        val r = upload(multipart("x" * (PolicyGate.MaxBodyBytes + 10)), PolicyReplay.HeaderApproval -> "pa_none.whatever")
        assert(refused(r), r.toString)
        assert(ApprovalHeaderMultipartController.reached.isEmpty, "the handler was reached")
    }
}

object ApprovalHeaderMultipartController {
    val reached = new ConcurrentLinkedQueue[String]()
}

@Configuration
@EnableWebMvc
class ApprovalHeaderMultipartMvcConfig extends WebMvcConfigurer {
    @Bean def multipartResolver: StandardServletMultipartResolver = new StandardServletMultipartResolver

    override def addInterceptors(registry: InterceptorRegistry): Unit =
        registry.addInterceptor(new PolicyInterceptor).addPathPatterns("/api/**")
}

/** The upload route's own mapping (FileUploadAPIController), recording the file it got. */
@RestController
@RequestMapping(Array("/api/v1"))
class ApprovalHeaderMultipartController {
    @PostMapping(path = Array("/pipeline/upload"))
    def upload(@RequestParam("pipeline") pipeline: String, @RequestPart("file") file: MultipartFile, r: HttpServletRequest): String = {
        val s = new String(file.getBytes, StandardCharsets.UTF_8)
        ApprovalHeaderMultipartController.reached.add(s)
        "file:" + s
    }
}
