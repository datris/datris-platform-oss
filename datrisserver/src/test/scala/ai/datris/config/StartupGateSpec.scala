package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.config.StartupGateReflect._
import ai.datris.model.DatrisEnvironment
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{APIKeyValidator, KeyStoreFake, SecretMapStore}
import org.mockito.Mockito.{mock, verifyNoInteractions}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.server.PathContainer
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.handler.MappedInterceptor
import org.springframework.web.util.pattern.PathPatternParser

import java.lang.reflect.Modifier
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.collection.JavaConverters._

/** plans/stories/api-key-rejected-at-startup.md (owner ruling 2026-12-08:
  * decisions as recommended).
  *
  * Requests to every `/api/` route that arrive before startup finishes (until the END
  * of `StartupRunner.run`) answer `503 {"error":"Server is starting"}` with
  * `Retry-After: 1` (was a 500 error page: the NullPointerException from the
  * half-built environment). `/api/v1/version` and `/api/v1/health` are NOT
  * exempt (Decision 3). `/`, `/actuator` paths, `/minio-events` and static
  * assets are unchanged, so the image healthcheck (which asks `/`) is not
  * gated. Once startup has finished the gate is a cheap in-memory check: no
  * store read, no environment read, no lock.
  *
  * Seams (reached by reflection, see [[StartupGateReflect]]):
  * `ai.datris.util.ServerReadiness.{begin(), ready(), starting}` and
  * `ai.datris.config.StartupGateInterceptor` (a HandlerInterceptor with a
  * no-arg constructor). Tests marked "pin" pass before and after the story. */
class StartupGateSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val Key = "sk-7f3a9c2e5b1d4068aa91c0de55e1b2f3"

    override def afterEach(): Unit =
        // Never leave the gate shut for the next suite.
        if (readinessExists) ready()

    private def gated(c: Captured): Unit = {
        assert(c.status.contains(503), "status " + c.status)
        val body = com.google.gson.JsonParser.parseString(c.body).getAsJsonObject
        assert(body.entrySet().size == 1 && body.get("error").getAsString == "Server is starting", "body " + c.body)
        assert(c.headers.get("retry-after").contains("1"), "headers " + c.headers)
    }

    // ------------------------------------------------------------ Acceptance 1

    test("starting: GET /api/v1/pipelines with a key answers 503 Server is starting, Retry-After: 1, preHandle false") {
        begin()
        assert(starting)
        val (req, _) = request("GET", "/api/v1/pipelines", "172.20.0.1", "x-api-key" -> Key)
        val c = new Captured
        val proceed = newGate().preHandle(req, c.response, new Object)
        assert(!proceed, "a starting server must not hand the request on")
        gated(c)
        assert(c.contentTypeSeen.exists(_.toLowerCase.startsWith("application/json")), "content type " + c.contentTypeSeen)
        assert(!c.body.contains(Key))
    }

    test("after ready() the same request passes and the response is untouched") {
        begin()
        ready()
        assert(!starting)
        val (req, _) = request("GET", "/api/v1/pipelines", "172.20.0.1", "x-api-key" -> Key)
        val response = mock(classOf[jakarta.servlet.http.HttpServletResponse])
        assert(newGate().preHandle(req, response, new Object))
        verifyNoInteractions(response)
    }

    test("ServerReadiness is not starting by default, so nothing outside a real startup is gated") {
        // Every spec that never calls begin() runs with the gate open.
        assert(!starting)
        val (req, _) = request("GET", "/api/v1/version", "127.0.0.1")
        val response = mock(classOf[jakarta.servlet.http.HttpServletResponse])
        assert(newGate().preHandle(req, response, new Object))
        verifyNoInteractions(response)
    }

    // ------------------------------------------------------------ Decision 3: every /api/ route, no exemptions

    test("starting: /api/v1/version and /api/v1/health are gated too, with or without a key, any method") {
        begin()
        val routes = Seq(
            "GET" -> "/api/v1/version",
            "GET" -> "/api/v1/health",
            "GET" -> "/api/v1/health/ready",
            "GET" -> "/api/v1/destinations/available",
            "GET" -> "/api/v1/mcp/tools",
            "POST" -> "/api/v1/pipeline",
            "DELETE" -> "/api/v1/pipeline"
        )
        for ((m, p) <- routes; key <- Seq(Some(Key), None)) {
            val (req, _) = request(m, p, "10.0.0.9", key.map("x-api-key" -> _).toSeq: _*)
            val c = new Captured
            assert(!newGate().preHandle(req, c.response, new Object), m + " " + p + " key=" + key.isDefined)
            withClue(m + " " + p + " key=" + key.isDefined + ": ")(gated(c))
        }
    }

    // ------------------------------------------------------------ cheap check: no store, no environment, no audit, no lock

    test("starting: the 503 reads no store and no environment and writes no audit row") {
        val fake = new KeyStoreFake
        val savedBackend = SecretMapStore.backendOverride
        val entries = new java.util.concurrent.CopyOnWriteArrayList[AuditEntry]()
        try {
            SecretMapStore.backendOverride = fake.backend
            AuditLog.sinkOverride = (e: AuditEntry) => { entries.add(e); () }
            GlobalStateFixture.installEnv(null) // the half-built environment: any read throws
            begin()
            val (req, _) = request("GET", "/api/v1/version", "172.20.0.1", "x-api-key" -> Key)
            val c = new Captured
            assert(!newGate().preHandle(req, c.response, new Object))
            gated(c)
            assert(fake.reads.isEmpty, "store reads " + fake.reads)
            assert(entries.isEmpty, "audit rows " + entries)
        } finally SecretMapStore.backendOverride = savedBackend
    }

    test("after startup: the gate adds no store read and no environment read to the request path") {
        val fake = new KeyStoreFake
        val savedBackend = SecretMapStore.backendOverride
        try {
            SecretMapStore.backendOverride = fake.backend
            GlobalStateFixture.installEnv(null)
            begin()
            ready()
            val gate = newGate()
            for (p <- Seq("/api/v1/pipelines", "/api/v1/version", "/api/v1/health")) {
                val (req, _) = request("GET", p, "172.20.0.1", "x-api-key" -> Key)
                val response = mock(classOf[jakarta.servlet.http.HttpServletResponse])
                assert(gate.preHandle(req, response, new Object), p)
                verifyNoInteractions(response)
            }
            assert(fake.reads.isEmpty, "store reads " + fake.reads)
            assert(DatrisEnvironment.values == null)
        } finally SecretMapStore.backendOverride = savedBackend
    }

    test("after startup: the gate takes no lock (it answers while another thread holds every monitor it could use)") {
        begin()
        ready()
        val gate = newGate()
        val monitors: Seq[AnyRef] = Seq(readinessModule, gate, readinessClass, gate.getClass, DatrisEnvironment, APIKeyValidator, TenantInterceptor)
        val held = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            pool.submit(new Runnable {
                def run(): Unit = {
                    def hold(ms: List[AnyRef]): Unit = ms match {
                        case Nil => held.countDown(); release.await(10, TimeUnit.SECONDS)
                        case m :: rest => m.synchronized(hold(rest))
                    }
                    hold(monitors.toList)
                }
            })
            assert(held.await(5, TimeUnit.SECONDS))
            val (req, _) = request("GET", "/api/v1/pipelines", "172.20.0.1", "x-api-key" -> Key)
            val response = mock(classOf[jakarta.servlet.http.HttpServletResponse])
            val f = pool.submit(new java.util.concurrent.Callable[Boolean] {
                def call(): Boolean = gate.preHandle(req, response, new Object)
            })
            val answered =
                try f.get(3, TimeUnit.SECONDS)
                catch { case _: java.util.concurrent.TimeoutException => fail("the gate blocked on a lock held by another thread") }
            assert(answered)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    test("ServerReadiness keeps its flag in a volatile field or an atomic, never behind a lock") {
        val fields = readinessClass.getDeclaredFields.toSeq.filterNot(f => Modifier.isStatic(f.getModifiers) && f.getName == "MODULE$")
        val flag = fields.filter { f =>
            (f.getType == java.lang.Boolean.TYPE && Modifier.isVolatile(f.getModifiers)) ||
            f.getType == classOf[java.util.concurrent.atomic.AtomicBoolean]
        }
        assert(flag.nonEmpty, "no volatile boolean or AtomicBoolean field in " + fields.map(f => f.getType.getSimpleName + " " + f.getName))
        val locks = fields.filter(f => classOf[java.util.concurrent.locks.Lock].isAssignableFrom(f.getType))
        assert(locks.isEmpty, "lock fields " + locks.map(_.getName))
    }

    // ------------------------------------------------------------ registration: every /api/ route, nothing else

    private def registrations(): Seq[MappedInterceptor] = {
        val cfg = new WebMvcConfig
        cfg.getClass.getDeclaredFields.foreach { f =>
            if (classOf[HandlerInterceptor].isAssignableFrom(f.getType)) {
                f.setAccessible(true)
                if (f.get(cfg) == null)
                    f.set(cfg, if (f.getType.getName == "ai.datris.config.StartupGateInterceptor") newGate() else mock(f.getType))
            }
        }
        val registry = new InterceptorRegistry
        cfg.addInterceptors(registry)
        val m = classOf[InterceptorRegistry].getDeclaredMethod("getInterceptors")
        m.setAccessible(true)
        m.invoke(registry).asInstanceOf[java.util.List[AnyRef]].asScala.toSeq.map {
            case mi: MappedInterceptor => mi
            case other => fail("an interceptor registered without path patterns: " + other.getClass.getName)
        }
    }

    private def isGate(mi: MappedInterceptor): Boolean = mi.getInterceptor.getClass.getName.startsWith("ai.datris.config.StartupGateInterceptor")
    private def isTenant(mi: MappedInterceptor): Boolean = classOf[TenantInterceptor].isAssignableFrom(mi.getInterceptor.getClass)

    private def covers(mi: MappedInterceptor, path: String): Boolean = {
        val parser = PathPatternParser.defaultInstance
        val pc = PathContainer.parsePath(path)
        def any(ps: Array[String]) = Option(ps).getOrElse(Array.empty[String]).exists(p => parser.parse(p).matches(pc))
        any(mi.getIncludePathPatterns) && !any(mi.getExcludePathPatterns)
    }

    test("WebMvcConfig registers the gate first, ahead of TenantInterceptor, on the same paths") {
        gateClass // missing class -> named failure
        val regs = registrations()
        val gates = regs.filter(isGate)
        assert(gates.size == 1, "gate registrations: " + regs.map(_.getInterceptor.getClass.getSimpleName))
        assert(isGate(regs.head), "first interceptor is " + regs.head.getInterceptor.getClass.getSimpleName)
        val tenant = regs.find(isTenant).getOrElse(fail("TenantInterceptor is not registered"))
        assert(gates.head.getIncludePathPatterns.toSet == tenant.getIncludePathPatterns.toSet)
        assert(Option(gates.head.getExcludePathPatterns).map(_.toSet) == Option(tenant.getExcludePathPatterns).map(_.toSet))
    }

    test("the gate covers every /api/** route including /version and /health, and not /, static assets, /actuator or /minio-events") {
        gateClass
        val gate = registrations().find(isGate).getOrElse(fail("the gate is not registered in WebMvcConfig"))
        Seq(
            "/api/v1/version",
            "/api/v1/health",
            "/api/v1/health/ready",
            "/api/v1/pipelines",
            "/api/v1/mcp/tools",
            "/api/v1/destinations/available",
            "/api/v1/keys"
        ).foreach(p => assert(covers(gate, p), p + " must be gated"))
        Seq("/", "/index.html", "/assets/main.js", "/favicon.ico", "/actuator/health", "/actuator", "/minio-events").foreach(p =>
            assert(!covers(gate, p), p + " must not be gated")
        )
    }

    // ------------------------------------------------------------ wiring (source scan, like PlatformCollectionsSpec)

    private def mainRoot: Path = Seq(Paths.get("src/main/scala"), Paths.get("datrisserver/src/main/scala")).find(Files.exists(_)).get
    private def read(p: Path): String = new String(Files.readAllBytes(p), StandardCharsets.UTF_8)
    private val ReadyCall = """(?:ai\.datris\.util\.)?ServerReadiness\.ready\(\)""".r
    private val BeginCall = """(?:ai\.datris\.util\.)?ServerReadiness\.begin\(\)""".r

    test("DatrisServiceApplication.main shuts the gate before SpringApplication.run starts Tomcat") {
        val src = read(mainRoot.resolve("ai/datris/DatrisServiceApplication.scala"))
        val main = src.substring(src.indexOf("def main("))
        val begin = BeginCall.findFirstMatchIn(main).map(_.start).getOrElse(fail("main does not call ServerReadiness.begin()"))
        val run = main.indexOf("SpringApplication.run")
        assert(run > 0 && begin < run, "begin() must come before SpringApplication.run")
    }

    test("StartupRunner.run opens the gate only at its end, after auditServerStart (Decision 2)") {
        val src = read(mainRoot.resolve("ai/datris/StartupRunner.scala"))
        val start = src.indexOf("def run(args: ApplicationArguments)")
        assert(start > 0)
        val end = src.indexOf("private def auditServerStart", start)
        val body = src.substring(start, end)
        val ready = ReadyCall.findAllMatchIn(body).map(_.start).toList
        assert(ready.nonEmpty, "StartupRunner.run does not call ServerReadiness.ready()")
        val audit = body.indexOf("auditServerStart()")
        assert(audit > 0 && ready.forall(_ > audit), "ready() must come after auditServerStart()")
        val elsewhere = ReadyCall.findAllMatchIn(src).size - ready.size
        assert(elsewhere == 0, "ServerReadiness.ready() is also called outside StartupRunner.run")
    }

    // ------------------------------------------------------------ pin: the image healthcheck is not gated

    private def repoRoot: Path = Seq(Paths.get("Dockerfile"), Paths.get("../Dockerfile")).find(Files.exists(_)).map(_.toAbsolutePath.getParent).get

    test("pin: the image healthcheck asks a path outside /api/ and compose gives datris no healthcheck of its own") {
        val docker = read(repoRoot.resolve("Dockerfile"))
        val hc = docker.substring(docker.indexOf("HEALTHCHECK"))
        val cmd = hc.split("\n").take(3).mkString("\n")
        val url = """https?://[^\s'"]+""".r.findFirstIn(cmd).getOrElse(fail("no URL in the healthcheck: " + cmd))
        val path = new java.net.URI(url).getPath
        assert(!path.startsWith("/api"), "the healthcheck asks " + path)
        assert(!cmd.contains(" -f") && !cmd.contains("--fail"), "the healthcheck must not fail on an HTTP status: " + cmd)

        for (compose <- Seq("docker-compose.yml", "docker-compose.standalone.yml")) {
            val text = read(repoRoot.resolve(compose))
            val start = text.indexOf("\n  datris:\n")
            assert(start >= 0, compose)
            val rest = text.substring(start + 1)
            val next = """\n  [A-Za-z0-9_-]+:\n""".r.findFirstMatchIn(rest.drop(3)).map(_.start + 3).getOrElse(rest.length)
            val svc = rest.substring(0, next)
            assert(!svc.contains("healthcheck:"), compose + ": the datris service defines its own healthcheck")
        }
    }
}
