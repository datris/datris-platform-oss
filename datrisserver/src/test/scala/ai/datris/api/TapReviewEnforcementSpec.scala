package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.{CapabilityRoutes, MCPToolRoutes, RouteCheck, ScopeDenialFixtures}
import ai.datris.config.CapabilityInterceptor
import ai.datris.model._
import ai.datris.util.{APIKeyValidator, SecretNames, TapCronGate, TapReviewResult}
import ai.datris.util.InMemoryUserDb.grants
import com.google.gson.{JsonObject, JsonParser}
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.{doAnswer, mock, when}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: A tap's script reference and secret are used only by a caller
  * entitled to them, and review needs update permission (enforcement)
  * (plans/stories/tap-save-references-in-scope-enforced.md), rule 4.
  * Owner ruling 2026-12-01: review needs tap update only; tap create does
  * NOT admit review.
  *
  * Required behaviour:
  *  - The `POST /api/v1/tap/review` route row is tap update. A key or
  *    session with tap read and no tap update gets 403 on review (the
  *    read-only, reporting and rag-builder templates included).
  *  - `reviewScript` answers 400 when the tap name is missing (or blank),
  *    before the model is called; the model is not called when the caller
  *    may not update the named stored tap, and the stored tap, its versions
  *    and the script store are unchanged.
  *  - An editor session's review of its own tap behaves as before, the
  *    schedule gate message included.
  *  - No MCP tool maps to the review route.
  *  - `TapReviewAccessLog` is removed.
  *
  * Entry points: `CapabilityRoutes.lookup` and `CapabilityInterceptor.preHandle`
  * (the route gate), `reviewScriptWith` (the handler behind the gate, through
  * the `TapAiIO` seam pinned in TapReviewRepointSpec).
  */
class TapReviewEnforcementSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _
    private var savedScope: Option[String] = None

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        DatrisEnvironment.init(env)
        GlobalStateFixture.installEnv(env)
        savedScope = sys.props.get(SecretNames.TapScopeProperty)
        sys.props(SecretNames.TapScopeProperty) = "tap"
    }

    override def afterEach(): Unit = {
        GlobalStateFixture.installEnv(savedValues)
        savedScope match {
            case Some(v) => sys.props(SecretNames.TapScopeProperty) = v
            case None => sys.props -= SecretNames.TapScopeProperty
        }
    }

    // ---------------------------------------------------------------- identities

    private def key(label: String, caps: String*): ResolvedKey = ScopeDenialFixtures.key(label, caps: _*)
    private def template(label: String, name: String): ResolvedKey = key(label, KeyTemplatesForSpecs.capabilities(name): _*)
    private def session(u: User): ResolvedKey = APIKeyValidator.resolveFromSession(u)

    private val admin = session(User("ada", "h", User.RoleAdmin, null, null, null))
    private val editor = session(User("ed", "h", User.RoleEditor, null, null, null))
    private val viewer = session(User("vera", "h", User.RoleViewer, null, null, null))
    private val rita = session(User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit")))
    private val fullKey = key("full-agent", "*:*")
    private val legacyKey = ResolvedKey(None, "root", Seq(Capability.FullAccess), isLegacyFullAccess = true)
    private val salesKey = key(
        "sales-agent",
        "pipeline:read:catalog=Sales",
        "pipeline:run:catalog=Sales",
        "tap:read:catalog=Sales",
        "tap:create:catalog=Sales",
        "tap:update:catalog=Sales",
        "tap:run:catalog=Sales"
    )
    private val readOnlyKey = template("ro-agent", "read-only")
    private val reportingKey = template("report-agent", "reporting")
    private val ragKey = template("rag-agent", "rag-builder")
    private val plainReadKey = key("plain-reader", "tap:read")
    private val creatorKey = key("creator", "tap:read", "tap:create")
    private val financeWriter = key("finance-writer", "tap:read", "tap:update:catalog=Finance")

    /** Callers holding tap read and no tap update (rag-builder and a create-only key included, by the ruling). */
    private val readNoUpdate = Seq(readOnlyKey, reportingKey, ragKey, plainReadKey, creatorKey, viewer)

    /** Callers that may update the stored Sales tap. */
    private val updaters = Seq(admin, editor, rita, fullKey, legacyKey, salesKey)

    private def who(rk: ResolvedKey): String = Option(rk).map(_.label).getOrElse("(no identity)")

    private def req(rk: ResolvedKey): HttpServletRequest = ScopeDenialFixtures.request(rk, "POST", "/api/v1/tap/review")._1

    // ---------------------------------------------------------------- the stores and the model

    private val OldPath = "tap-scripts/sales-tap_0ld0ld00.py"
    private val OldScript = "def fetch():\n    return [{'a': 1}]"
    private val NewScript = "def fetch():\n    return [{'a': 2}]"
    private def newPath(name: String): String = "tap-scripts/" + Option(name).filter(_.trim.nonEmpty).getOrElse("tap") + "_n3wb7t3s.py"
    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](xs.asJava)

    private val salesTap = TapConfig(
        name = "sales-tap",
        description = "d",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        scriptPath = OldPath,
        lastTestRunStatus = "success",
        lastTestRunScriptId = "sha-of-old",
        version = 4
    )

    private class World(initial: Seq[TapConfig] = Seq(salesTap)) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.map(t => t.name -> t): _*)
        val reads: mutable.Buffer[String] = mutable.Buffer.empty
        val plainWrites: mutable.Buffer[TapConfig] = mutable.Buffer.empty
        val versioned: mutable.Buffer[(TapConfig, String)] = mutable.Buffer.empty
        val aiCalls: mutable.Buffer[String] = mutable.Buffer.empty
        val scripts: mutable.Map[String, String] = mutable.Map(OldPath -> OldScript)
        val io: TapAPIController.TapAiIO = TapAPIController.TapAiIO(
            readTap = n => { reads += n; taps.get(n).orNull },
            readScript = t => scripts.get(t.scriptPath),
            write = t => { plainWrites += t; taps(t.name) = t },
            writeVersioned = (t, note, _) => {
                versioned += ((t, note))
                val s = t.copy(version = t.version + 1)
                taps(t.name) = s
                s
            },
            secretType = _ => Some(Some(SecretNames.TapScopeTap)),
            secretOwner = _ => None,
            generate = (_, _, _, _, _) => fail("not called"),
            fix = (_, _, _, _, _, _, _) => fail("not called"),
            review = (n, _, _, _, _, _, _) => {
                aiCalls += n
                val p = newPath(n)
                scripts(p) = NewScript
                TapReviewResult(NewScript, jl("requests"), p, jl("handle HTTP 429"), rewritten = true)
            },
            optimize = (_, _, _, _, _, _, _) => fail("not called")
        )
        def untouched(original: TapConfig): Unit = {
            assert(plainWrites.isEmpty && versioned.isEmpty, "nothing written: " + plainWrites + " " + versioned)
            assert(taps(original.name) eq original, "the stored tap and its versions are as they were")
            assert(scripts.toMap == Map(OldPath -> OldScript), "the script store is unchanged: " + scripts.keys)
        }
    }

    private def body(tapName: Option[String]): java.util.Map[String, Object] = {
        val m = new java.util.HashMap[String, Object]()
        tapName.foreach(n => m.put("tapName", n))
        m.put("script", OldScript)
        m.put("recordCount", "5")
        m.put("durationMs", "120")
        m.put("logs", "HTTP 429 Too Many Requests")
        m.put("oldScriptPath", OldPath)
        m.put("priorIterations", "[]")
        m
    }

    private def review(rk: ResolvedKey, w: World, tapName: Option[String] = Some("sales-tap")): ResponseEntity[String] =
        new TapAPIController().reviewScriptWith(body(tapName), req(rk), w.io)

    private def json(r: ResponseEntity[String]): JsonObject = JsonParser.parseString(r.getBody).getAsJsonObject

    // ---------------------------------------------------------------- the route gate

    private def interceptor(logOnly: Boolean): CapabilityInterceptor = {
        val i = new CapabilityInterceptor()
        val f = classOf[CapabilityInterceptor].getDeclaredFields
            .find(f => f.getType == java.lang.Boolean.TYPE && f.getName.toLowerCase.contains("enforce"))
            .getOrElse(fail("CapabilityInterceptor has no boolean 'enforce' field"))
        f.setAccessible(true)
        f.setBoolean(i, !logOnly)
        i
    }

    private def gate(i: CapabilityInterceptor, request: HttpServletRequest): Boolean = {
        val resp = mock(classOf[HttpServletResponse])
        when(resp.getWriter).thenReturn(new java.io.PrintWriter(new java.io.StringWriter()))
        doAnswer(_ => null).when(resp).setStatus(anyInt())
        i.preHandle(request, resp, null)
    }

    // ================================================================ the route row

    test("the review route row is tap update; generate, fix and optimize keep theirs") {
        assert(CapabilityRoutes.lookup("POST", "/api/v1/tap/review") == RouteCheck.Require("tap", "update"))
        assert(CapabilityRoutes.lookup("POST", "/api/v1/tap/generate") == RouteCheck.Require("tap", "create"))
        assert(CapabilityRoutes.lookup("POST", "/api/v1/tap/fix") == RouteCheck.Require("tap", "update"))
        assert(CapabilityRoutes.lookup("POST", "/api/v1/tap/optimize") == RouteCheck.Require("tap", "update"))
    }

    test("enforce: a caller holding tap read and no tap update is refused at the review gate (read-only, reporting, rag-builder, tap:create only, viewer)") {
        val en = interceptor(logOnly = false)
        for (rk <- readNoUpdate) {
            val (r, _) = ScopeDenialFixtures.request(rk, "POST", "/api/v1/tap/review")
            assert(!gate(en, r), who(rk) + " passes the review gate")
        }
    }

    test("pin: callers holding tap update pass the review gate (editor and admin sessions, a restricted editor, full and catalog keys)") {
        val en = interceptor(logOnly = false)
        for (rk <- updaters) {
            val (r, _) = ScopeDenialFixtures.request(rk, "POST", "/api/v1/tap/review")
            assert(gate(en, r), who(rk) + " is refused at the review gate")
        }
    }

    test("log-only: a caller with tap read and no tap update passes the review gate only as a would-deny") {
        val lo = interceptor(logOnly = true)
        for (rk <- Seq(readOnlyKey, plainReadKey, ragKey)) {
            val (r, attrs) = ScopeDenialFixtures.request(rk, "POST", "/api/v1/tap/review")
            assert(gate(lo, r), who(rk))
            assert(attrs.contains(CapabilityInterceptor.LogOnlyWouldDenyAttr), who(rk) + ": the gate notes the would-deny")
        }
    }

    // ================================================================ the handler

    test("a caller holding only tap read gets 403 on review; no model call, and the stored tap, its versions and the script store are unchanged") {
        for (rk <- readNoUpdate) {
            val w = new World()
            val r = review(rk, w)
            assert(r.getStatusCode.value == 403, who(rk) + ": " + r.getStatusCode + " " + r.getBody)
            assert(w.aiCalls.isEmpty, who(rk) + ": no model call: " + w.aiCalls)
            w.untouched(salesTap)
        }
    }

    test("a review request with no tap name, or a blank one, gets 400 for every caller, before the model; no stored tap is read or written") {
        for (rk <- updaters :+ null; name <- Seq(None, Some(""), Some("   "))) {
            val w = new World(Seq(salesTap, salesTap.copy(name = "tap")))
            val r = review(rk, w, name)
            assert(r.getStatusCode.value == 400, who(rk) + " " + name + ": " + r.getStatusCode + " " + r.getBody)
            assert(w.aiCalls.isEmpty, who(rk) + " " + name + ": no model call")
            assert(w.plainWrites.isEmpty && w.versioned.isEmpty, who(rk) + " " + name + ": nothing written")
        }
    }

    test("pin: an editor session's review of its own tap behaves as before (200, the rewrite, the stored tap repointed in one new version)") {
        val own = salesTap.copy(createdByKeyLabel = "session:ed")
        val w = new World(Seq(own))
        val r = review(editor, w)
        assert(r.getStatusCode.value == 200, r.getBody)
        val o = json(r)
        assert(!o.has("error") && o.get("script").getAsString == NewScript && o.get("rewritten").getAsBoolean, r.getBody)
        assert(w.versioned.size == 1 && w.versioned.head._2 == "script reviewed", w.versioned.toString)
        assert(w.versioned.head._1 == own.copy(scriptPath = newPath("sales-tap")), w.versioned.head._1.toString)
        assert(w.aiCalls == Seq("sales-tap"))
    }

    test("pin: an editor session's review of its own scheduled tap gets the schedule gate message, as before") {
        val scheduled = salesTap.copy(createdByKeyLabel = "session:ed", cronExpression = "0 0 * * * ?")
        val w = new World(Seq(scheduled))
        val r = review(editor, w)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(json(r).get("error").getAsString == TapCronGate.storeRefusal("sales-tap"), r.getBody)
        assert(w.aiCalls == Seq("sales-tap"), "the model is called as before")
        assert(w.plainWrites.isEmpty && w.versioned.isEmpty && (w.taps("sales-tap") eq scheduled), "the scheduled tap is not repointed")
    }

    test("pin: the wizard's review of a named tap not saved yet is answered by the model for a caller holding tap update; nothing is written") {
        for (rk <- Seq(editor, rita, admin)) {
            val w = new World(Nil)
            val r = review(rk, w, Some("draft-tap"))
            assert(r.getStatusCode.value == 200, who(rk) + ": " + r.getBody)
            assert(w.aiCalls == Seq("draft-tap") && w.plainWrites.isEmpty && w.versioned.isEmpty, who(rk))
        }
    }

    test("pin: every caller that may update the tap reviews and changes it as before") {
        for (rk <- updaters) {
            val w = new World()
            val r = review(rk, w)
            assert(r.getStatusCode.value == 200 && !json(r).has("error"), who(rk) + ": " + r.getBody)
            assert(w.versioned.size == 1, who(rk))
        }
    }

    test("pin: a key whose tap update covers another catalog only is refused before the model, as before") {
        val w = new World()
        val r = review(financeWriter, w)
        assert(r.getStatusCode.value == 403, r.getBody)
        assert(w.aiCalls.isEmpty)
        w.untouched(salesTap)
    }

    // ================================================================ MCP and removed pieces

    test("pin: no MCP tool maps to the review route") {
        val onReview = MCPToolRoutes.tools.collect { case (name, MCPToolRoutes.Mapped(_, path)) if path.startsWith("/api/v1/tap/review") => name }
        assert(onReview.isEmpty, onReview.toString)
    }

    test("TapReviewAccessLog is removed") {
        val found = scala.util.Try(Class.forName("ai.datris.util.TapReviewAccessLog$")).isSuccess ||
            scala.util.Try(Class.forName("ai.datris.util.TapReviewAccessLog")).isSuccess
        assert(!found, "ai.datris.util.TapReviewAccessLog still exists")
    }
}
