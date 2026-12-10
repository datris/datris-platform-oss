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
  * (`SecretMapStore.backendOverride`, which the validator reads through),
  * including the check's other failures (an absent key secret, unparseable
  * metadata, a fault in the check), answered as the interceptor answers them.
  *
  * And a source scan of all of main: every catch around
  * `APIKeyValidator.validate` answers a [[ai.datris.util.KeyCheckException]]
  * through `ApiErrors` before any case that could catch it otherwise (case
  * types resolved by class; an unparsed case head, a guarded broad case or a
  * body that only mentions `ApiErrors` fails). Exceptions by file name: the
  * five chat streams (an SSE `error` event once the status is sent) and
  * MCPActivityAPIController (outage-only guard). `resolveKey` only in the
  * interceptor; label lookups only in the files listed. */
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

    // ================================================================ the key check's other failures (review notes 5 and 6)

    // What the interceptor answers for them (TenantInterceptor.rejectionReason
    // + CapabilityInterceptor.rejectionResponse): an absent key secret and
    // unparseable metadata are a rejected key, 401 with the fixed body; a
    // throwable that is not the check's own answer is 503 "API key could not
    // be checked". Never the secret path or the key label.
    private val CheckFailedBody = """{"error":"API key could not be checked"}"""

    private val otherFailureSites: Seq[Site] = Seq(
        sites(0), // GET /pipeline: a catch that answered 500
        sites(2), // GET /pipeline/dest-types: a DatrisException case that answered 400
        sites(4) // GET /unity-catalog/browse: the inline catch
    )

    /** What the interceptor answers for `Value` in this world: its reason
      * (TenantInterceptor.rejectionReason: a DatrisException keeps its
      * message, anything else is KeyCheckFailedMessage) through
      * CapabilityInterceptor.rejectionResponse. */
    private def interceptorAnswer(): (Int, String) = {
        APIKeyValidator.invalidateCache()
        try { APIKeyValidator.resolveKey(Value); fail("the key resolved") }
        catch {
            case d: ai.datris.model.DatrisException => CapabilityInterceptor.rejectionResponse(d.getMessage)
            // TenantInterceptor catches every throwable (a LinkageError included).
            case _: Throwable => CapabilityInterceptor.rejectionResponse(APIKeyValidator.KeyCheckFailedMessage)
        } finally APIKeyValidator.invalidateCache()
    }

    private def assertInterceptorAnswer(r: ResponseEntity[_], status: Int, body: String): Unit = {
        assert(interceptorAnswer() == ((status, body)), "the interceptor's answer")
        assert(r.getStatusCode.value == status && bodyOf(r) == body, r.getStatusCode + " " + bodyOf(r))
        assert(!bodyOf(r).contains(KeysPath) && !bodyOf(r).contains("agent"), "no secret path or key label: " + bodyOf(r))
    }

    for (s <- otherFailureSites) {
        test(s.name + ": the key secret deleted answers the interceptor's 401, no secret path") {
            KeyStoreReflect.setBackend(new KeyStoreFake().backend) // nothing stored: the key secret is absent
            assertInterceptorAnswer(s.call(Value), 401, CapabilityInterceptor.RejectedKeyBody)
        }

        test(s.name + ": unparseable metadata answers the interceptor's 401, no key label") {
            fake.seed(MetaPath, Map("agent" -> "{not json"))
            assertInterceptorAnswer(s.call(Value), 401, CapabilityInterceptor.RejectedKeyBody)
        }

        test(s.name + ": a fault in the check (not its own answer) answers the interceptor's 503") {
            KeyStoreReflect.setBackend(new ai.datris.util.KeyStoreBackend((_: String, _: Array[AnyRef]) => throw new IllegalStateException("half-built")))
            assertInterceptorAnswer(s.call(Value), 503, CheckFailedBody)
        }
    }

    // ---------------------------------------------------------------- /mcp/activity (its own answers)

    private def mcpGet(k: String) = new MCPActivityAPIController().getActivity(k, "0", req("GET", "/api/v1/mcp/activity"))
    private def mcpDelete(k: String) = new MCPActivityAPIController().clearActivity(k, req("DELETE", "/api/v1/mcp/activity"))
    private val McpAuthBody = """{"server_time":0,"sessions":[],"calls":[],"error":"API key is revoked or invalid","errorKind":"auth"}"""

    private def assertNoDetail(r: ResponseEntity[_]): Unit =
        assert(!bodyOf(r).contains(KeysPath) && !bodyOf(r).contains("agent") && !bodyOf(r).contains("half-built"), bodyOf(r))

    test("GET /mcp/activity: the key secret deleted or unparseable metadata answers 200 errorKind=auth with the fixed text (was the raw text)") {
        KeyStoreReflect.setBackend(new KeyStoreFake().backend)
        val absent = mcpGet(Value)
        assert(absent.getStatusCode.value == 200 && bodyOf(absent) == McpAuthBody, absent.getStatusCode + " " + bodyOf(absent))
        assertNoDetail(absent)
        KeyStoreReflect.setBackend(fake.backend)
        fake.seed(MetaPath, Map("agent" -> "{not json"))
        val unparseable = mcpGet(Value)
        assert(unparseable.getStatusCode.value == 200 && bodyOf(unparseable) == McpAuthBody, bodyOf(unparseable))
    }

    test("GET /mcp/activity: a fault in the check answers 503 (was 200 errorKind=unreachable); an outage 503; a bad key 200 errorKind=auth") {
        KeyStoreReflect.setBackend(new ai.datris.util.KeyStoreBackend((_: String, _: Array[AnyRef]) => throw new IllegalStateException("half-built")))
        val fault = mcpGet(Value)
        assert(fault.getStatusCode.value == 503 && bodyOf(fault) == CheckFailedBody, fault.getStatusCode + " " + bodyOf(fault))
        KeyStoreReflect.setBackend(fake.backend)
        fake.failRead(KeysPath, KeyStoreFake.Timeout)
        val outage = mcpGet(Value)
        assert(outage.getStatusCode.value == 503 && bodyOf(outage) == OutageBody, bodyOf(outage))
        fake.healRead(KeysPath)
        val bad = mcpGet("unknown-key-value")
        assert(bad.getStatusCode.value == 200 && bodyOf(bad).contains("\"errorKind\":\"auth\"") && bodyOf(bad).contains("Invalid x-api-key"), bodyOf(bad))
    }

    test("DELETE /mcp/activity: the three failures answer as the interceptor does (were 502)") {
        KeyStoreReflect.setBackend(new KeyStoreFake().backend)
        assertInterceptorAnswer(mcpDelete(Value), 401, CapabilityInterceptor.RejectedKeyBody)
        KeyStoreReflect.setBackend(fake.backend)
        fake.seed(MetaPath, Map("agent" -> "{not json"))
        assertInterceptorAnswer(mcpDelete(Value), 401, CapabilityInterceptor.RejectedKeyBody)
        KeyStoreReflect.setBackend(new ai.datris.util.KeyStoreBackend((_: String, _: Array[AnyRef]) => throw new IllegalStateException("half-built")))
        assertInterceptorAnswer(mcpDelete(Value), 503, CheckFailedBody)
    }

    // ---------------------------------------------------------------- validate keeps the original, logs it, catches LinkageError

    private def validateFailure(): ai.datris.util.KeyCheckException =
        intercept[ai.datris.util.KeyCheckException](APIKeyValidator.validate(Value))

    test("validate keeps the original failure as the cause in every wrapped arm") {
        fake.failRead(KeysPath, KeyStoreFake.Timeout)
        val outage = validateFailure()
        assert(outage.getMessage == APIKeyValidator.KeyStoreUnavailableMessage)
        assert(outage.getCause.isInstanceOf[ai.datris.util.KeyStoreUnavailableException], String.valueOf(outage.getCause))

        KeyStoreReflect.setBackend(new KeyStoreFake().backend)
        val absent = validateFailure()
        assert(absent.getMessage == APIKeyValidator.RejectedKeyMessage)
        assert(absent.getCause != null && absent.getCause.getClass == classOf[ai.datris.model.DatrisException], String.valueOf(absent.getCause))
        assert(absent.getCause.getMessage.contains(KeysPath), "the cause keeps the detail: " + absent.getCause.getMessage)

        val boom = new IllegalStateException("half-built")
        KeyStoreReflect.setBackend(new ai.datris.util.KeyStoreBackend((_: String, _: Array[AnyRef]) => throw boom))
        val fault = validateFailure()
        assert(fault.getMessage == APIKeyValidator.KeyCheckFailedMessage && (fault.getCause eq boom), String.valueOf(fault.getCause))
    }

    test("a LinkageError in the check answers 503 as at the interceptor; a fatal error is not caught") {
        val linkage = new NoClassDefFoundError("ai/datris/Half")
        KeyStoreReflect.setBackend(new ai.datris.util.KeyStoreBackend((_: String, _: Array[AnyRef]) => throw linkage))
        val e = validateFailure()
        assert(e.getMessage == APIKeyValidator.KeyCheckFailedMessage && (e.getCause eq linkage))
        assertInterceptorAnswer(sites(0).call(Value), 503, CheckFailedBody)
        KeyStoreReflect.setBackend(
            new ai.datris.util.KeyStoreBackend((_: String, _: Array[AnyRef]) => throw new ExceptionInInitializerError(new RuntimeException("x")))
        )
        assert(validateFailure().getMessage == APIKeyValidator.KeyCheckFailedMessage)
        val fatal = new StackOverflowError("deep")
        KeyStoreReflect.setBackend(new ai.datris.util.KeyStoreBackend((_: String, _: Array[AnyRef]) => throw fatal))
        val thrown = intercept[StackOverflowError](APIKeyValidator.validate(Value))
        assert(thrown eq fatal)
    }

    private def warnLines(body: => Unit): List[ch.qos.logback.classic.spi.ILoggingEvent] = {
        val logger = org.slf4j.LoggerFactory.getLogger(APIKeyValidator.getClass).asInstanceOf[ch.qos.logback.classic.Logger]
        val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]()
        appender.start()
        logger.addAppender(appender)
        val saved = logger.getLevel
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG)
        try { body; appender.list.asScala.toList }
        finally { logger.detachAppender(appender); logger.setLevel(saved) }
    }

    test("a wrapped failure is logged once at WARN with the fixed reason and the cause's class, never its message or the key; the stack at DEBUG") {
        val cases: Seq[(String, () => Unit, String, String)] = Seq(
            (
                "absent key secret",
                () => KeyStoreReflect.setBackend(new KeyStoreFake().backend),
                APIKeyValidator.RejectedKeyMessage,
                "ai.datris.model.DatrisException"
            ),
            (
                "unparseable metadata",
                () => fake.seed(MetaPath, Map("agent" -> "{not json")),
                APIKeyValidator.RejectedKeyMessage,
                "ai.datris.model.DatrisException"
            ),
            (
                "fault",
                () =>
                    KeyStoreReflect.setBackend(new ai.datris.util.KeyStoreBackend((_: String, _: Array[AnyRef]) =>
                        throw new IllegalStateException("half-built")
                    )),
                APIKeyValidator.KeyCheckFailedMessage,
                "java.lang.IllegalStateException"
            )
        )
        for ((what, arrange, reason, cls) <- cases) {
            KeyStoreReflect.setBackend(fake.backend)
            fake.seed(MetaPath, Map("agent" -> """{"capabilities":["*:*"],"revoked":false,"keyId":"k_1"}"""))
            arrange()
            val events = warnLines(sites(0).call(Value))
            val warns = events.filter(_.getLevel == ch.qos.logback.classic.Level.WARN).map(_.getFormattedMessage)
            withClue(what + ": ") {
                assert(warns.size == 1, warns)
                assert(warns.head.contains(reason) && warns.head.contains("[" + cls + "]"), warns.head)
                Seq(Value, KeysPath, "agent", "half-built", "not json").foreach(t => assert(!warns.head.contains(t), t + " in " + warns.head))
                assert(events.exists(e => e.getLevel == ch.qos.logback.classic.Level.DEBUG && e.getThrowableProxy != null), "the stack at DEBUG")
            }
        }
        // The key's own answers and an outage add no line here (as before).
        KeyStoreReflect.setBackend(fake.backend)
        fake.seed(MetaPath, Map("agent" -> """{"capabilities":["*:*"],"revoked":false,"keyId":"k_1"}"""))
        assert(warnLines(sites(0).call("unknown-key-value")).isEmpty)
        fake.failRead(KeysPath, KeyStoreFake.Timeout)
        assert(warnLines(sites(0).call(Value)).isEmpty)
    }

    test("an application error with a key check's text is not taken for one (by type only)") {
        import ai.datris.model.DatrisException
        for (m <- Seq(APIKeyValidator.InvalidKeyMessage, APIKeyValidator.KeyStoreUnavailableMessage, APIKeyValidator.MissingKeyMessage)) {
            val e = new DatrisException(m)
            assert(!APIKeyValidator.isKeyRejection(e), m)
            assert(ApiErrors.classify(e)._1 == 500, m)
        }
        assert(ApiErrors.classify(new ai.datris.util.KeyCheckException(APIKeyValidator.InvalidKeyMessage)) == ((401, CapabilityInterceptor.RejectedKeyBody)))
        assert(ApiErrors.classify(new ai.datris.util.KeyStoreUnavailableException(APIKeyValidator.KeyStoreUnavailableMessage)) == ((503, OutageBody)))
    }

    // ================================================================ the source scan

    private def mainRoot: Path =
        Seq("src/main/scala", "datrisserver/src/main/scala").map(Paths.get(_)).find(Files.isDirectory(_)).getOrElse(fail("main sources not found"))

    private def mainSources: Seq[Path] = {
        val w = Files.walk(mainRoot)
        try w.iterator().asScala.filter(_.toString.endsWith(".scala")).toList.sortBy(_.toString)
        finally w.close()
    }

    private def read(f: Path): String = new String(Files.readAllBytes(f), StandardCharsets.UTF_8)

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

    /** The five chat streams: a worker whose status is already sent reports
      * the key check's failure as an SSE `error` event. */
    private val ChatFiles = Set(
        "AssistantAPIController.scala",
        "OpsChatAPIController.scala",
        "ConfigChatAPIController.scala",
        "SearchChatAPIController.scala",
        "CatalogChatAPIController.scala"
    )

    /** Answers a key-store outage 503 and a bad key with its own 200
      * `errorKind=auth` payload (the Agents tab tells the two apart). */
    private val OutageOnlyFiles = Set("MCPActivityAPIController.scala")

    /** Lookups of OTHER keys by label (owner checks, approval replay), not
      * the request's own key check; an outage raises the typed
      * KeyStoreUnavailableException (503 by ApiErrors.classify). Listed by
      * file so a new caller is looked at. */
    private val LabelLookupFiles = Set(
        "TapAPIController.scala",
        "TenantInterceptor.scala",
        "TapPrincipal.scala",
        "TapRunner.scala",
        "TapScriptAuthor.scala",
        "TapLastEditor.scala",
        "TapOwnerScopeScan.scala",
        "TapReferenceScan.scala"
    )

    /** A body routes the failure through the classifier: after comment lines
      * and leading log lines, its first expression is one of these. */
    private val RoutedStarts =
        Seq("ApiErrors.internal(", "jsonBytes(ApiErrors.internal(", "SecretsAPIController.failed(", "val (status, body) = ApiErrors.classify(")

    private def routed(body: String, file: String): Boolean = {
        // `failed(` unqualified only inside SecretsAPIController (its own helper).
        val starts = if (file == "SecretsAPIController.scala") RoutedStarts :+ "failed(" else RoutedStarts
        val lines = body.split("\n").map(_.trim).filter(l => l.nonEmpty && !l.startsWith("//"))
        val rest = lines.dropWhile(_.startsWith("logger."))
        rest.headOption.map(_.stripPrefix("return ").trim).exists(h => starts.exists(h.startsWith))
    }

    private val loader = getClass.getClassLoader

    /** simple name -> candidate fully-qualified names, from the imports. */
    private def importsOf(src: String): (Map[String, String], Seq[String]) = {
        val named = scala.collection.mutable.Map[String, String]()
        val wild = scala.collection.mutable.ListBuffer[String]()
        """(?m)^\s*import\s+([\w.]+)\.\{([^}]*)\}""".r.findAllMatchIn(src).foreach { m =>
            m.group(2).split(",").map(_.trim).foreach { e =>
                val parts = e.split("=>").map(_.trim)
                if (parts.length == 2) named(parts(1)) = m.group(1) + "." + parts(0)
                else if (e == "_") wild += m.group(1)
                else named(e) = m.group(1) + "." + e
            }
        }
        """(?m)^\s*import\s+([\w.]+)\.(\w+)\s*$""".r.findAllMatchIn(src).foreach(m => named(m.group(2)) = m.group(1) + "." + m.group(2))
        """(?m)^\s*import\s+([\w.]+)\._\s*$""".r.findAllMatchIn(src).foreach(m => wild += m.group(1))
        (named.toMap, wild.toList)
    }

    private def classFor(name: String, src: String): Option[Class[_]] = {
        val (named, wild) = importsOf(src)
        val pkg = """(?m)^package\s+([\w.]+)""".r.findFirstMatchIn(src).map(_.group(1)).getOrElse("")
        val first = name.takeWhile(_ != '.')
        val rest = name.drop(first.length)
        val heads = Seq(name) ++ named.get(first).map(_ + rest) ++ Seq(pkg + "." + name, "java.lang." + name, "ai.datris." + name) ++
            wild.map(_ + "." + name)
        val candidates = heads.flatMap { c =>
            // An object's nested class: Outer.Inner -> Outer$Inner.
            val dots = c.zipWithIndex.collect { case ('.', i) => i }
            c +: dots.reverse.take(2).map(i => c.substring(0, i) + "$" + c.substring(i + 1))
        }
        candidates.iterator.map(c => scala.util.Try[Class[_]](Class.forName(c, false, loader)).toOption).collectFirst { case Some(c) => c }
    }

    private val KeyCheck = classOf[ai.datris.util.KeyCheckException]

    /** The pattern part of a case head (before any guard) can catch a
      * KeyCheckException: Right(true/false); Left(why) when it is not
      * understood. */
    private def catchesKeyCheck(pattern: String, src: String): Either[String, Boolean] = {
        val p = pattern.trim
        def typ(t: String): Either[String, Boolean] =
            // A supertype catches it; a subtype (RevokedKeyException) catches some of it.
            classFor(t, src).map(c => Right(c.isAssignableFrom(KeyCheck) || KeyCheck.isAssignableFrom(c))).getOrElse(Left("unresolved type " + t))
        val Typed = """^(?:\w+|_)\s*:\s*([\w.]+)$""".r
        val Alts = """^(?:\w+\s*@\s*)?\(?\s*(_\s*:\s*[\w.]+(?:\s*\|\s*_\s*:\s*[\w.]+)+)\s*\)?$""".r
        val Bare = """^[a-z]\w*$""".r
        val NonFatalP = """^(?:scala\.util\.control\.)?NonFatal\(\s*\w+\s*\)$""".r
        p match {
            case "_" => Right(true)
            case Bare() => Right(true)
            case NonFatalP() => Right(true)
            case Typed(t) => typ(t)
            case Alts(alts) =>
                val each = alts.split("\\|").map(a => typ(a.trim.stripPrefix("_").trim.stripPrefix(":").trim))
                each.collectFirst { case l @ Left(_) => l }.getOrElse(Right(each.exists(_ == Right(true))))
            case _ => Left("unparsed case head: " + p.take(100))
        }
    }

    /** Index of the first `=>` at bracket depth 0 in `s`. */
    private def arrowOf(s: String): Int = {
        var d = 0
        var j = 0
        while (j < s.length - 1) {
            s.charAt(j) match {
                case '(' | '[' | '{' => d += 1
                case ')' | ']' | '}' => d -= 1
                case '=' if d == 0 && s.charAt(j + 1) == '>' => return j
                case _ => ()
            }
            j += 1
        }
        -1
    }

    /** Index of a top-level ` if ` guard in a case head, or -1. */
    private def guardOf(h: String): Int = {
        var d = 0
        var j = 0
        while (j < h.length) {
            h.charAt(j) match {
                case '(' | '[' => d += 1
                case ')' | ']' => d -= 1
                case _
                    if d == 0 && h.startsWith("if", j) && (j == 0 || h.charAt(j - 1).isWhitespace) && j + 2 < h.length &&
                        (h.charAt(j + 2).isWhitespace || h.charAt(j + 2) == '(') =>
                    return j
                case _ => ()
            }
            j += 1
        }
        -1
    }

    /** None when the catch `c` (its `{ ... }` block) answers a
      * KeyCheckException through ApiErrors before any case that would answer
      * it otherwise; else why not. */
    private def catchProblem(c: String, file: String, src: String): Option[String] = {
        val firstCase = """\n([ \t]*)case\b""".r.findFirstMatchIn(c).getOrElse(return Some("no case"))
        val parts = c.split("\n" + firstCase.group(1) + "case\\b").drop(1)
        parts.foreach { part =>
            val a = arrowOf(part)
            if (a < 0) return Some("no => in case: " + part.trim.take(100))
            val head = part.substring(0, a)
            val body = part.substring(a + 2)
            val g = guardOf(head)
            val (pattern, guard) = if (g < 0) (head, "") else (head.substring(0, g), head.substring(g + 2).trim)
            catchesKeyCheck(pattern, src) match {
                case Left(why) => return Some(why)
                case Right(false) => () // cannot catch the key check's failure
                case Right(true) =>
                    if (guard.isEmpty) {
                        if (routed(body, file)) return None
                        if (ChatFiles(file) && body.contains("AssistantSseSupport.sendEvent")) return None
                        return Some("first broad case does not route through ApiErrors: " + part.trim.take(120))
                    } else if ("""^APIKeyValidator\.isKeyRejection\(\s*\w+\s*\)$""".r.findFirstIn(guard).isDefined) {
                        return if (routed(body, file)) None else Some("isKeyRejection case does not route through ApiErrors: " + part.trim.take(120))
                    } else if ("""^APIKeyValidator\.isKeyStoreOutage\(\s*\w+\s*\)$""".r.findFirstIn(guard).isDefined) {
                        if (!OutageOnlyFiles(file)) return Some("an outage-only guard outside " + OutageOnlyFiles.mkString(", "))
                        return if (routed(body, file)) None else Some("isKeyStoreOutage case does not route through ApiErrors")
                    } else {
                        return Some("a guarded broad case ahead of the key check's: " + part.trim.take(120))
                    }
            }
        }
        Some("no case can catch the key check's failure")
    }

    /** `{` of the catch block following the `try` body that closes at `e`, or -1. */
    private def catchBlockAfter(s: String, e: Int): Int = {
        val rest = s.substring(e + 1)
        """^\s*catch\s*\{""".r.findFirstMatchIn(rest).map(m => e + 1 + rest.indexOf('{')).getOrElse(-1)
    }

    private def isComment(s: String, at: Int): Boolean = {
        val lineStart = s.lastIndexOf('\n', at) + 1
        val before = s.substring(lineStart, at).trim
        before.startsWith("*") || before.startsWith("/*") || before.contains("//") || s.substring(math.max(0, at - 2), at) == "[["
    }

    test(
        "source scan: every request key check in main (validate, resolveKey) routes its failure through ApiErrors first; resolve* callers are known"
    ) {
        val problems = scala.collection.mutable.ListBuffer[String]()
        var checked = 0
        val Call = """APIKeyValidator\.(validate|resolve\w*|labelResolver|keyDirectory)\b""".r
        for (f <- mainSources) {
            val name = f.getFileName.toString
            val s = read(f)
            if (name != "APIKeyValidator.scala")
                for (m <- Call.findAllMatchIn(s) if !isComment(s, m.start)) {
                    val at = m.start
                    val where = name + ":" + (s.substring(0, at).count(_ == '\n') + 1)
                    m.group(1) match {
                        case "validate" =>
                            val inline = s.substring(math.max(0, at - 10), at).contains("try ")
                            if (inline) {
                                val c = s.indexOf("catch", at)
                                val cb = s.indexOf('{', c)
                                catchProblem(s.substring(cb, closeOf(s, cb) + 1), name, s).foreach(p => problems += where + ": inline catch: " + p)
                            } else {
                                val tries = "\\btry\\s*\\{".r.findAllMatchIn(s.substring(0, at)).map(t => s.indexOf('{', t.start)).toList
                                tries.filter(o => closeOf(s, o) > at).lastOption match {
                                    case None =>
                                        // EntityVersionAPIController: each route's body runs in `handle`, checked below.
                                        val ok = name == "EntityVersionAPIController.scala" &&
                                            s.substring(s.lastIndexOf("def ", at), at).contains("= handle {")
                                        if (!ok) problems += where + ": no enclosing try"
                                    case Some(o) =>
                                        val cb = catchBlockAfter(s, closeOf(s, o))
                                        if (cb < 0) problems += where + ": no catch"
                                        else catchProblem(s.substring(cb, closeOf(s, cb) + 1), name, s).foreach(p => problems += where + ": " + p)
                                }
                            }
                            checked += 1
                        case "resolveKey" =>
                            // The interceptor's own check (TenantInterceptor.rejectionReason).
                            if (name != "TenantInterceptor.scala") problems += where + ": resolveKey outside the interceptor"
                        case "resolveFromSession" => () // reads no store (asserted below)
                        case "resolveByLabel" | "labelResolver" | "keyDirectory" =>
                            if (!LabelLookupFiles(name)) problems += where + ": a lookup of keys by label in a file not looked at: " + name
                        case other => problems += where + ": unknown key-check call APIKeyValidator." + other
                    }
                }
        }
        // EntityVersionAPIController.handle: its catch routes too.
        locally {
            val f = mainSources.find(_.getFileName.toString == "EntityVersionAPIController.scala").getOrElse(fail("EntityVersionAPIController.scala"))
            val s = read(f)
            val d = s.indexOf("private def handle(body: => ResponseEntity[String])")
            assert(d >= 0, "EntityVersionAPIController.handle")
            val c = s.indexOf("catch", d)
            val cb = s.indexOf('{', c)
            catchProblem(s.substring(cb, closeOf(s, cb) + 1), "EntityVersionAPIController.scala", s).foreach(p =>
                problems += "EntityVersionAPIController.handle: " + p
            )
        }
        // resolveFromSession reads no store.
        locally {
            val s = read(mainSources.find(_.getFileName.toString == "APIKeyValidator.scala").getOrElse(fail("APIKeyValidator.scala")))
            val d = s.indexOf("def resolveFromSession(")
            val body = s.substring(d, closeOf(s, s.indexOf('{', d)) + 1)
            Seq("readKeysMap", "readMetadataMap", "SecretMapStore", "SecretsUtil").foreach(r => assert(!body.contains(r), "resolveFromSession reads " + r))
        }
        assert(checked >= 100, "the scan found only " + checked + " validate sites")
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("the scan's case reader: broad, narrow, alternatives, NonFatal, bare and unparsed heads") {
        val src = "package ai.datris.api\nimport ai.datris.model.{DatrisException, ValidationException}\nimport ai.datris.util.KeyCheckException\n"
        def k(p: String) = catchesKeyCheck(p, src)
        assert(k("e: Exception") == Right(true))
        assert(k("e: RuntimeException") == Right(false), "a KeyCheckException is not a RuntimeException")
        assert(k("e: DatrisException") == Right(true))
        assert(k("e: ValidationException") == Right(false))
        assert(k("e: KeyCheckException") == Right(true))
        assert(k("r: ai.datris.util.RevokedKeyException") == Right(true), "a subtype catches some of the key check's failures")
        assert(k("_: Throwable") == Right(true))
        assert(k("e @ (_: ValidationException | _: DatrisException)") == Right(true))
        assert(k("_: ValidationException | _: java.io.IOException") == Right(false))
        assert(k("NonFatal(e)") == Right(true))
        assert(k("e") == Right(true))
        assert(k("_") == Right(true))
        assert(k("Some(x)").isLeft)
        assert(k("e: NoSuchTypeAnywhere").isLeft)
        val inner = "\n            case e: Exception =>\n                // ApiErrors.internal(e) in a comment\n                bad(e)\n        }"
        assert(catchProblem("{" + inner, "X.scala", src).isDefined, "a comment naming ApiErrors does not route")
        val branch = "\n            case e: Exception =>\n                if (x) ApiErrors.internal(e) else bad(e)\n        }"
        assert(catchProblem("{" + branch, "X.scala", src).isDefined, "one branch does not route")
        val sse = "\n            case e: Exception =>\n                AssistantSseSupport.sendEvent(em, \"error\", e.getMessage)\n        }"
        assert(catchProblem("{" + sse, "X.scala", src).isDefined, "an SSE event outside the chat files")
        assert(catchProblem("{" + sse, "OpsChatAPIController.scala", src).isEmpty)
        val outage =
            "\n            case e: Exception if APIKeyValidator.isKeyStoreOutage(e) => ApiErrors.internal(e)\n            case e: DatrisException => ok(e)\n        }"
        assert(catchProblem("{" + outage, "X.scala", src).isDefined, "an outage-only guard outside MCPActivityAPIController")
        assert(catchProblem("{" + outage, "MCPActivityAPIController.scala", src).isEmpty)
        val guarded =
            "\n            case e: Exception if other(e) => bad(e)\n            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)\n        }"
        assert(catchProblem("{" + guarded, "X.scala", src).isDefined, "a guarded broad case ahead")
        val narrowFirst =
            "\n            case e: ValidationException => bad(e)\n            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)\n        }"
        assert(catchProblem("{" + narrowFirst, "X.scala", src).isEmpty)
        val bareFailed = "\n            case e: Exception =>\n                failed(e)\n        }"
        assert(catchProblem("{" + bareFailed, "X.scala", src).isDefined, "bare failed( outside SecretsAPIController")
        assert(catchProblem("{" + bareFailed, "SecretsAPIController.scala", src).isEmpty)
        val revokedFirst =
            "\n            case r: RevokedKeyException => bad(r)\n            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)\n        }"
        assert(catchProblem("{" + revokedFirst, "X.scala", src + "import ai.datris.util.RevokedKeyException\n").isDefined, "a subtype case ahead")
        val logged = "\n            case e: Exception =>\n                logger.error(\"x\")\n                ApiErrors.internal(e)\n        }"
        assert(catchProblem("{" + logged, "X.scala", src).isEmpty)
    }
}
