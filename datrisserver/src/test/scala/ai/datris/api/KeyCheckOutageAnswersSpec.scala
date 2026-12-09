package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.ScopeDenialFixtures
import ai.datris.config.CapabilityInterceptor
import ai.datris.model.{DatrisEnvironment, UserContext}
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{APIKeyValidator, KeyStoreFake, KeyStoreReflect}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.collection.JavaConverters._

/** E2E follow-up: a controller that checks the key itself
  * (`APIKeyValidator.validate`, after the interceptor) answers a key-store or
  * metadata outage with the interceptor's 503 body and a bad key with its
  * 401 body: one mapping, `ApiErrors.classify`. Before, `GET /api/v1/pipeline`
  * answered the outage 500, `GET /api/v1/doctor` and the Unity Catalog browse
  * 401, and `GET /api/v1/pipeline/dest-types` 400.
  *
  * Behaviour through representative controllers over [[KeyStoreFake]]
  * (`SecretMapStore.backendOverride`, which the validator now reads through),
  * and a source scan: in every controller, the catch around a
  * `APIKeyValidator.validate` call routes the key check's rejection to
  * `ApiErrors` before any case that would answer it otherwise (a chat
  * stream's worker, whose status is already sent, reports it as an SSE
  * error event; EntityVersionAPIController's `handle` routes it). */
class KeyCheckOutageAnswersSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val KeysPath = "test/api-keys"
    private val MetaPath = "oss/api-key-metadata"
    private val Value = "valid-key-value-000000000000000000000000000000000000000000000001"

    private var fake: KeyStoreFake = _

    override def beforeEach(): Unit = {
        super.beforeEach()
        fake = new KeyStoreFake
        fake.seed(KeysPath, Map("agent" -> Value))
        fake.seed(MetaPath, Map("agent" -> """{"capabilities":["*:*"],"revoked":false,"keyId":"k_1"}"""))
        KeyStoreReflect.setBackend(fake.backend)
        GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv().copy(useApiKeys = true, useAuditLog = false, apiKeysSecretName = KeysPath))
        UserContext.clear()
        APIKeyValidator.invalidateCache()
    }

    override def afterEach(): Unit =
        try { KeyStoreReflect.reset(); APIKeyValidator.invalidateCache(); UserContext.clear() }
        finally super.afterEach()

    private def req(method: String, path: String) = ScopeDenialFixtures.request(null, method, path)._1

    private val OutageBody = """{"error":"API key store unavailable"}"""
    private val MetadataBody = """{"error":"API key metadata unavailable"}"""

    private case class Site(name: String, call: String => ResponseEntity[_])

    private val sites: Seq[Site] = Seq(
        Site("GET /pipeline (was 500)", k => new PipelineAPIController().getPipeline(k, "orders", req("GET", "/api/v1/pipeline"))),
        Site("POST /query/postgres (was 500)", k => new QueryAPIController().queryPostgres(k, new java.util.HashMap[String, Any]())),
        Site(
            "GET /pipeline/dest-types (was 400)",
            k => new DestSchemaAPIController().propose(k, "orders", req("GET", "/api/v1/pipeline/dest-types"))
        ),
        Site(
            "GET /doctor (was 401)",
            k => new DoctorAPIController().doctor(k, "full", null, null, null, null, req("GET", "/api/v1/doctor"))
        ),
        Site(
            "GET /unity-catalog/browse (was 401)",
            k => new UnityCatalogAPIController().browse(k, "dbx", null, null, null, null, req("GET", "/api/v1/unity-catalog/browse"))
        ),
        Site(
            "GET /catalog/{name}/export (was 500, bytes)",
            k => new CatalogAPIController().exportCatalog(k, "Sales", req("GET", "/api/v1/catalog/Sales/export"))
        ),
        Site("GET /code-repo (classifier already)", k => new CodeRepoAPIController().getCodeRepo(k))
    )

    private def bodyOf(r: ResponseEntity[_]): String = r.getBody match {
        case b: Array[Byte] => new String(b, StandardCharsets.UTF_8)
        case s: String => s
        case other => String.valueOf(other)
    }

    for (s <- sites) {
        test(s.name + ": a key-store outage answers 503 with the interceptor's body") {
            fake.failRead(KeysPath, KeyStoreFake.Timeout)
            val r = s.call(Value)
            assert(r.getStatusCode.value == 503, r.getStatusCode + " " + bodyOf(r))
            assert(bodyOf(r) == OutageBody, bodyOf(r))
            assert(CapabilityInterceptor.rejectionResponse(APIKeyValidator.KeyStoreUnavailableMessage) == ((503, OutageBody)))
        }

        test(s.name + ": a metadata outage answers 503 with the interceptor's body") {
            fake.failRead(MetaPath, KeyStoreFake.Error)
            val r = s.call(Value)
            assert(r.getStatusCode.value == 503 && bodyOf(r) == MetadataBody, r.getStatusCode + " " + bodyOf(r))
        }

        test(s.name + ": an unknown key answers 401 with the interceptor's body, as before") {
            val r = s.call("unknown-key-value")
            assert(r.getStatusCode.value == 401, r.getStatusCode + " " + bodyOf(r))
            assert(bodyOf(r) == CapabilityInterceptor.RejectedKeyBody, bodyOf(r))
        }
    }

    // ================================================================ the source scan

    private def apiSources: Seq[Path] = {
        val dir = Seq("src/main/scala/ai/datris/api", "datrisserver/src/main/scala/ai/datris/api").map(Paths.get(_)).find(Files.isDirectory(_))
            .getOrElse(fail("api sources not found"))
        Files.list(dir).iterator().asScala.filter(_.toString.endsWith(".scala")).toList.sortBy(_.toString)
    }

    /** Index of the `}` closing the block opened at `open` (strings skipped). */
    private def closeOf(s: String, open: Int): Int = {
        var d = 0
        var j = open
        while (j < s.length) {
            s.charAt(j) match {
                case '"' if s.startsWith("\"\"\"", j) => j = s.indexOf("\"\"\"", j + 3) + 2
                case '"' =>
                    j += 1
                    while (j < s.length && s.charAt(j) != '"') { if (s.charAt(j) == '\\') j += 1; j += 1 }
                case '{' => d += 1
                case '}' =>
                    d -= 1
                    if (d == 0) return j
                case _ => ()
            }
            j += 1
        }
        -1
    }

    private val Broad = Set("Exception", "DatrisException", "ai.datris.model.DatrisException", "Throwable", "RevokedKeyException", "_")
    private val Routed = Seq("ApiErrors.internal", "ApiErrors.classify", "SecretsAPIController.failed")
    private val CaseHead = """^\s*(?:(\w+)\s*:\s*([\w.]+)|(_))\s*(if\b[^\n]*?)?=>""".r

    /** None when the catch routes the key check's rejection to ApiErrors
      * first; else why not. */
    private def catchProblem(c: String): Option[String] = {
        val firstCase = """\n([ \t]*)case\b""".r.findFirstMatchIn(c).getOrElse(return Some("no case"))
        val parts = c.split("\n" + firstCase.group(1) + "case\\b").drop(1)
        parts.foreach { p =>
            CaseHead.findFirstMatchIn(p).foreach { m =>
                val typ = Option(m.group(2)).getOrElse("_")
                val guard = Option(m.group(4)).getOrElse("")
                if (guard.contains("isKeyRejection") || guard.contains("isStoreOutage")) return None
                // A chat stream's worker: the status is already sent; the
                // error event carries the store text.
                if (Broad.contains(typ))
                    return if (Routed.exists(p.contains) || p.contains("AssistantSseSupport.sendEvent")) None
                    else Some("first broad case: " + p.trim.take(120))
            }
        }
        Some("no broad case")
    }

    test("source scan: every controller catch around APIKeyValidator.validate routes its rejection through ApiErrors first") {
        val problems = scala.collection.mutable.ListBuffer[String]()
        var checked = 0
        for (f <- apiSources) {
            val name = f.getFileName.toString
            val s = new String(Files.readAllBytes(f), StandardCharsets.UTF_8)
            val calls = "APIKeyValidator\\.validate\\(".r.findAllMatchIn(s).map(_.start).toList
            for (at <- calls) {
                val line = s.substring(0, at).count(_ == '\n') + 1
                val where = name + ":" + line
                val inline = s.substring(math.max(0, at - 10), at).contains("try ")
                locally {
                    if (inline) {
                        val c = s.indexOf("catch", at)
                        val block = s.substring(c, closeOf(s, s.indexOf('{', c)) + 1)
                        if (!block.contains("ApiErrors.classify") && !block.contains("ApiErrors.internal"))
                            problems += where + ": inline catch " + block.take(120)
                        checked += 1
                    } else {
                        val tries = "\\btry\\s*\\{".r.findAllMatchIn(s.substring(0, at)).map(m => s.indexOf('{', m.start)).toList
                        val enclosing = tries.filter(o => closeOf(s, o) > at).lastOption
                        enclosing match {
                            case None =>
                                val ok = name == "EntityVersionAPIController.scala" && s.contains("private def handle(body: => ResponseEntity[String])") &&
                                    s.substring(s.lastIndexOf("def ", at), at).contains("= handle {")
                                if (!ok) problems += where + ": no enclosing try"
                            case Some(o) =>
                                val e = closeOf(s, o)
                                val rest = s.substring(e + 1)
                                val m = """^\s*catch\s*\{""".r.findFirstMatchIn(rest)
                                if (m.isEmpty) problems += where + ": no catch"
                                else {
                                    val cb = e + 1 + rest.indexOf('{')
                                    catchProblem(s.substring(cb, closeOf(s, cb) + 1)).foreach(p => problems += where + ": " + p)
                                }
                        }
                        checked += 1
                    }
                }
            }
        }
        assert(checked >= 100, "the scan found only " + checked + " sites")
        assert(problems.isEmpty, problems.mkString("\n"))
    }
}
