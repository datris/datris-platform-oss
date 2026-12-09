package ai.datris.policy

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.CapabilityRoutes
import ai.datris.policy.PolicyTargets.{Catalog, Named, NoTarget, Unreadable}
import ai.datris.testsupport.GlobalStateFixture
import jakarta.servlet.http.HttpServletRequest
import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.{doAnswer, mock, when}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.web.servlet.HandlerMapping

import java.nio.charset.StandardCharsets
import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: a per-pipeline or per-tap policy override applies on every route
  * that acts on it (plans/stories/pipeline-delete-policy-override-applies.md),
  * Steps 1-2 and "The rules (as ruled)": the target table.
  *
  * `PolicyTargets` (new) has one row per gateable route: target kind
  * (`pipeline`, `tap`, `catalog`, `none`) and the one place the handler reads
  * the target. `resolve(request)` gives `Named(kind, name)`, `Catalog(name)`,
  * `NoTarget` or `Unreadable(kind)`. Query and form values are read as all
  * values of the parameter (`getParameterValues`: more than one is
  * unreadable); body fields only from the cached JSON body (PolicyGate.BodyAttr),
  * the route's own field only; a body sent but not cached, a non-object body,
  * or a non-string value is unreadable. A kill's run token is turned into
  * its pipeline through `PolicyTargets.lookups.pipelineOfRun`; an unknown
  * token is `Unreadable(pipeline)`.
  *
  * Names the implementation must match (chosen here, the story leaves them open):
  *   object PolicyTargets {
  *     sealed trait Target
  *     final case class Named(kind: String, name: String) extends Target
  *     final case class Catalog(name: String) extends Target
  *     case object NoTarget extends Target
  *     final case class Unreadable(kind: String) extends Target
  *     // a table row; `kind` is "pipeline" | "tap" | "catalog" | "none"
  *     def rowFor(method: String, path: String): Option[Row]   // Row has `kind: String`
  *     def resolve(request: HttpServletRequest): Target
  *     trait Lookups {
  *       def exists(kind: String, name: String): Boolean                       // re-save (a throw = exists)
  *       def catalogMembers(catalog: String): Option[Seq[(String, String)]]    // (kind, name); None = cannot be loaded
  *       def pipelineOfRun(pipelineToken: String): Option[String]              // kill
  *     }
  *     @volatile private[datris] var lookups: Lookups
  *   }
  *
  * Fails at HEAD: `PolicyTargets` does not exist (compile error in this file
  * only). Requests are Mockito mocks read the way the dispatcher leaves them
  * (raw URI, query values, the path-variable attribute, the cached body). */
class PolicyTargetsSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var savedLookups: PolicyTargets.Lookups = _

    /** Runs known to the fake lookups: token -> pipeline. */
    private val runs = mutable.Map("tok-x" -> "orders_x")

    override def beforeEach(): Unit = {
        super.beforeEach()
        savedLookups = PolicyTargets.lookups
        PolicyTargets.lookups = new PolicyTargets.Lookups {
            def exists(kind: String, name: String): Boolean = false
            def catalogMembers(catalog: String): Option[Seq[(String, String)]] = Some(Nil)
            def pipelineOfRun(pipelineToken: String): Option[String] = runs.get(pipelineToken)
        }
    }

    override def afterEach(): Unit =
        try PolicyTargets.lookups = savedLookups
        finally super.afterEach()

    // ------------------------------------------------------------ requests

    /** A request as the dispatcher hands it to the interceptors.
      * `query`: raw query pairs (a name may repeat). `body`: cached JSON body
      * bytes. `uncachedLength`: a body was sent (that length) but not cached. */
    private def req(
        method: String,
        uri: String,
        query: Seq[(String, String)] = Nil,
        body: Option[String] = None,
        uncachedLength: Long = -1L,
        pathVars: Map[String, String] = Map.empty
    ): HttpServletRequest = {
        val attrs = mutable.Map[String, AnyRef]()
        val r = mock(classOf[HttpServletRequest])
        when(r.getMethod).thenReturn(method)
        when(r.getRequestURI).thenReturn(uri)
        when(r.getContextPath).thenReturn("")
        when(r.getRemoteAddr).thenReturn("127.0.0.1")
        when(r.getAttribute(anyString())).thenAnswer(i => attrs.getOrElse(i.getArgument[String](0), null))
        doAnswer { i => attrs.put(i.getArgument[String](0), i.getArgument[AnyRef](1)); null }.when(r).setAttribute(anyString(), any())
        doAnswer { i => attrs.remove(i.getArgument[String](0)); null }.when(r).removeAttribute(anyString())
        val grouped: Map[String, Array[String]] = query.groupBy(_._1).map { case (k, vs) => k -> vs.map(_._2).toArray }
        when(r.getQueryString).thenReturn(if (query.isEmpty) null else query.map { case (k, v) => k + "=" + v }.mkString("&"))
        when(r.getParameterValues(anyString())).thenAnswer(i => grouped.get(i.getArgument[String](0)).orNull)
        when(r.getParameter(anyString())).thenAnswer(i => grouped.get(i.getArgument[String](0)).map(_.head).orNull)
        when(r.getParameterMap).thenReturn(grouped.asJava)
        when(r.getParameterNames).thenAnswer(_ => java.util.Collections.enumeration(grouped.keys.toSeq.asJava))
        if (pathVars.nonEmpty) attrs.put(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, pathVars.asJava)
        body match {
            case Some(b) =>
                val bytes = b.getBytes(StandardCharsets.UTF_8)
                attrs.put(PolicyGate.BodyAttr, bytes)
                when(r.getContentType).thenReturn("application/json")
                when(r.getContentLengthLong).thenReturn(bytes.length.toLong)
                when(r.getContentLength).thenReturn(bytes.length)
            case None if uncachedLength >= 0 =>
                when(r.getContentType).thenReturn("application/json")
                when(r.getContentLengthLong).thenReturn(uncachedLength)
                when(r.getContentLength).thenReturn(uncachedLength.toInt)
            case None =>
                when(r.getContentLengthLong).thenReturn(0L)
                when(r.getContentLength).thenReturn(0)
        }
        r
    }

    private val V1 = "/api/v1"

    // ================================================================ the table

    private def privateSeq(name: String): Seq[Any] = {
        val f =
            try CapabilityRoutes.getClass.getDeclaredField(name)
            catch { case _: NoSuchFieldException => fail(s"CapabilityRoutes has no '$name' field; update this completeness check") }
        f.setAccessible(true)
        f.get(CapabilityRoutes).asInstanceOf[Seq[Any]]
    }

    private def capabilityRows: Seq[(String, String)] = privateSeq("routes").map {
        case p: Product => (p.productElement(0).toString, p.productElement(1).toString)
        case other => fail("unexpected route row " + other)
    }

    private def concrete(pattern: String): String = pattern.replace("/**", "/example").replace("*", "example")

    test("Step 2: every gateable CapabilityRoutes row and policy sub-action has a PolicyTargets row") {
        val rows = capabilityRows
        assert(rows.size > 100, "the reflective read found too few rows: " + rows.size)
        val gateable = rows.map { case (m, p) => (m, concrete(p)) }.filter { case (m, p) =>
            PolicyRoutes.actionKey(m, p).exists(k => PolicyRoutes.isGateable(k))
        }
        assert(gateable.size > 40, "too few gateable routes: " + gateable.size)
        val missing = gateable.filter { case (m, p) => PolicyTargets.rowFor(m, p).isEmpty }
        assert(missing.isEmpty, "gateable routes without a target row: " + missing.mkString(", "))
        // the sub-action routes
        for (
            (m, p) <- Seq(
                "POST" -> (V1 + "/pipeline/dest-types"),
                "POST" -> (V1 + "/pipelines/p/codegen-scripts/dq/regenerate"),
                "POST" -> (V1 + "/pipelines/p/codegen-scripts/dq/versions/2/restore"),
                "POST" -> (V1 + "/pipelines/p/rename"),
                "POST" -> (V1 + "/catalog/c/enable-ordered")
            )
        )
            assert(PolicyTargets.rowFor(m, p).isDefined, s"$m $p has no target row")
    }

    test("the target kind is the route's, never the action key's first word (R1-R9, C1-C3)") {
        val expected = Seq(
            // R1-R3: pipeline (R3 is document:upload, still a pipeline target)
            ("DELETE", "/pipeline", "pipeline"),
            ("POST", "/pipeline/generate", "pipeline"),
            ("POST", "/pipeline/upload", "pipeline"),
            // R4
            ("POST", "/pipeline/dest-types", "pipeline"),
            // R5
            ("POST", "/pipeline", "pipeline"),
            ("POST", "/tap", "tap"),
            ("POST", "/tap/test", "tap"),
            ("POST", "/tap/run", "tap"),
            ("POST", "/tap/state", "tap"),
            ("POST", "/tap/owner", "tap"),
            // R6
            ("POST", "/tap/script", "tap"),
            ("POST", "/tap/fix", "tap"),
            ("POST", "/tap/review", "tap"),
            ("POST", "/tap/optimize", "tap"),
            ("POST", "/tap/generate", "tap"),
            ("POST", "/tap/script/pull", "tap"),
            ("POST", "/tap/migrate-storage", "tap"),
            // R7
            ("PUT", "/catalog/sales", "catalog"),
            ("DELETE", "/catalog/sales", "catalog"),
            ("POST", "/catalog/sales/enable-ordered", "catalog"),
            ("DELETE", "/catalog/sales/enable-ordered", "catalog"),
            ("POST", "/catalog/sales/restore", "catalog"),
            // R8 (job:kill) and R9 (protect:reveal): a pipeline target
            ("POST", "/job/kill", "pipeline"),
            ("POST", "/protect/reveal", "pipeline"),
            // C1
            ("DELETE", "/tap", "tap"),
            ("DELETE", "/tap/state", "tap"),
            ("DELETE", "/tap/ledger", "tap"),
            ("POST", "/tap/version/restore", "tap"),
            ("POST", "/pipeline/version/restore", "pipeline"),
            // C2
            ("POST", "/pipelines/p/rename", "pipeline"),
            ("POST", "/pipelines/p/codegen-scripts/dq/regenerate", "pipeline"),
            ("POST", "/pipelines/p/codegen-scripts/dq/versions/2/restore", "pipeline"),
            ("POST", "/pipelines/p/codegen-scripts/dq/pull", "pipeline"),
            // C3: nothing to override
            ("PUT", "/secrets/s1", "none"),
            ("DELETE", "/secrets/s1", "none"),
            ("PUT", "/code-repo", "none"),
            ("POST", "/tap/cron", "none"),
            ("POST", "/tap-prompts", "none"),
            ("DELETE", "/tap-prompts/k1", "none"),
            ("DELETE", "/pipeline/status", "none"),
            ("POST", "/protect/keys/rotate", "none"),
            ("POST", "/incidents/i1/abandon", "none"),
            ("POST", "/incidents/i1/proceed", "none")
        )
        val wrong = expected.flatMap { case (m, p, kind) =>
            val got = PolicyTargets.rowFor(m, V1 + p).map(_.kind)
            if (got.contains(kind)) None else Some(s"$m $p: expected $kind, got $got")
        }
        assert(wrong.isEmpty, wrong.mkString("\n"))
    }

    // ================================================================ resolve: query

    test("R1: DELETE /pipeline names its target in the query parameter `pipeline`") {
        assert(PolicyTargets.resolve(req("DELETE", V1 + "/pipeline", Seq("pipeline" -> "orders_x"))) == Named("pipeline", "orders_x"))
        // with the reset / keep-data flags the MCP tool adds
        assert(
            PolicyTargets.resolve(req("DELETE", V1 + "/pipeline", Seq("pipeline" -> "orders_x", "deleteData" -> "false"))) ==
                Named("pipeline", "orders_x")
        )
    }

    test("R1 / Ruling 1: DELETE /pipeline with no, a blank, or a repeated `pipeline` is Unreadable(pipeline)") {
        assert(PolicyTargets.resolve(req("DELETE", V1 + "/pipeline")) == Unreadable("pipeline"))
        assert(PolicyTargets.resolve(req("DELETE", V1 + "/pipeline", Seq("pipeline" -> ""))) == Unreadable("pipeline"))
        assert(PolicyTargets.resolve(req("DELETE", V1 + "/pipeline", Seq("pipeline" -> "   "))) == Unreadable("pipeline"))
        assert(PolicyTargets.resolve(req("DELETE", V1 + "/pipeline", Seq("pipeline" -> "orders_x", "pipeline" -> "orders_y"))) == Unreadable("pipeline"))
        // a `?name=` decoy does not stand in for the missing target
        assert(PolicyTargets.resolve(req("DELETE", V1 + "/pipeline", Seq("name" -> "orders_x"))) == Unreadable("pipeline"))
    }

    test("R2 / R3: generate and upload read `pipeline` from the query (or a form field: the same parameter values)") {
        assert(PolicyTargets.resolve(req("POST", V1 + "/pipeline/generate", Seq("pipeline" -> "orders_x"))) == Named("pipeline", "orders_x"))
        assert(PolicyTargets.resolve(req("POST", V1 + "/pipeline/upload", Seq("pipeline" -> "orders_x"))) == Named("pipeline", "orders_x"))
    }

    test("C1: query-named routes read `name`; a repeated `name` is unreadable") {
        assert(PolicyTargets.resolve(req("DELETE", V1 + "/tap", Seq("name" -> "t1"))) == Named("tap", "t1"))
        assert(PolicyTargets.resolve(req("DELETE", V1 + "/tap/state", Seq("name" -> "t1"))) == Named("tap", "t1"))
        assert(PolicyTargets.resolve(req("DELETE", V1 + "/tap/ledger", Seq("name" -> "t1", "uri" -> "s3://b/k"))) == Named("tap", "t1"))
        assert(PolicyTargets.resolve(req("POST", V1 + "/tap/version/restore", Seq("name" -> "t1", "version" -> "3"))) == Named("tap", "t1"))
        assert(PolicyTargets.resolve(req("POST", V1 + "/pipeline/version/restore", Seq("name" -> "p1", "version" -> "3"))) == Named("pipeline", "p1"))
        assert(PolicyTargets.resolve(req("DELETE", V1 + "/tap", Seq("name" -> "t1", "name" -> "t2"))) == Unreadable("tap"))
    }

    // ================================================================ resolve: body

    test("R4: dest-types reads body `pipeline` only; `?name=` and body `name` are decoys") {
        val path = V1 + "/pipeline/dest-types"
        assert(PolicyTargets.resolve(req("POST", path, body = Some("""{"pipeline":"orders_x"}"""))) == Named("pipeline", "orders_x"))
        assert(PolicyTargets.resolve(req("POST", path, Seq("name" -> "other"), Some("""{"pipeline":"orders_x"}"""))) == Named("pipeline", "orders_x"))
        assert(PolicyTargets.resolve(req("POST", path, body = Some("""{"name":"other","pipeline":"orders_x"}"""))) == Named("pipeline", "orders_x"))
    }

    test("R5: the six body-`name` routes read body `name`, never `?name=`") {
        for (
            (p, kind) <-
                Seq("/pipeline" -> "pipeline", "/tap" -> "tap", "/tap/test" -> "tap", "/tap/run" -> "tap", "/tap/state" -> "tap", "/tap/owner" -> "tap")
        ) {
            assert(PolicyTargets.resolve(req("POST", V1 + p, body = Some("""{"name":"x1"}"""))) == Named(kind, "x1"), p)
            assert(PolicyTargets.resolve(req("POST", V1 + p, Seq("name" -> "other"), Some("""{"name":"x1"}"""))) == Named(kind, "x1"), p + " ?name=")
        }
    }

    test("R6: the seven body-`tapName` routes read `tapName`, never `?name=` or body `name`") {
        for (p <- Seq("/tap/script", "/tap/fix", "/tap/review", "/tap/optimize", "/tap/generate", "/tap/script/pull", "/tap/migrate-storage")) {
            assert(PolicyTargets.resolve(req("POST", V1 + p, body = Some("""{"tapName":"t1"}"""))) == Named("tap", "t1"), p)
            assert(PolicyTargets.resolve(req("POST", V1 + p, Seq("name" -> "other"), Some("""{"tapName":"t1"}"""))) == Named("tap", "t1"), p + " ?name=")
            assert(PolicyTargets.resolve(req("POST", V1 + p, body = Some("""{"name":"other","tapName":"t1"}"""))) == Named("tap", "t1"), p + " body name")
        }
    }

    test("Ruling 1: a body sent but not cached, a non-object body, a missing, blank or non-string field is Unreadable(kind)") {
        assert(PolicyTargets.resolve(req("POST", V1 + "/tap", uncachedLength = 300L * 1024)) == Unreadable("tap"))
        assert(PolicyTargets.resolve(req("POST", V1 + "/tap/script", uncachedLength = 300L * 1024)) == Unreadable("tap"))
        assert(PolicyTargets.resolve(req("POST", V1 + "/tap/run", body = Some("""[{"name":"t1"}]"""))) == Unreadable("tap"))
        assert(PolicyTargets.resolve(req("POST", V1 + "/tap/run", body = Some("not json"))) == Unreadable("tap"))
        assert(PolicyTargets.resolve(req("POST", V1 + "/tap/run", body = Some("""{"mode":"test"}"""))) == Unreadable("tap"))
        assert(PolicyTargets.resolve(req("POST", V1 + "/tap/run", body = Some("""{"name":"  "}"""))) == Unreadable("tap"))
        assert(PolicyTargets.resolve(req("POST", V1 + "/tap/run", body = Some("""{"name":5}"""))) == Unreadable("tap"))
        assert(PolicyTargets.resolve(req("POST", V1 + "/tap/run", body = Some("""{"name":["t1"]}"""))) == Unreadable("tap"))
        assert(PolicyTargets.resolve(req("POST", V1 + "/pipeline/dest-types", body = Some("""{"name":"orders_x"}"""))) == Unreadable("pipeline"))
    }

    test("R5: a duplicate JSON `name` key is judged on the value the handler binds (the last one)") {
        assert(PolicyTargets.resolve(req("POST", V1 + "/tap/run", body = Some("""{"name":"other","name":"t1"}"""))) == Named("tap", "t1"))
    }

    // ================================================================ resolve: path, kill, none

    test("R7: catalog routes are Catalog(name): the catalog is not looked up as a pipeline or tap") {
        for (
            (m, p) <- Seq(
                "PUT" -> "/catalog/sales",
                "DELETE" -> "/catalog/sales",
                "POST" -> "/catalog/sales/enable-ordered",
                "DELETE" -> "/catalog/sales/enable-ordered",
                "POST" -> "/catalog/sales/restore"
            )
        )
            assert(PolicyTargets.resolve(req(m, V1 + p, pathVars = Map("name" -> "sales"))) == Catalog("sales"), s"$m $p")
    }

    test("C2: path-named routes read the path variable") {
        assert(PolicyTargets.resolve(req("POST", V1 + "/pipelines/p1/rename", pathVars = Map("name" -> "p1"))) == Named("pipeline", "p1"))
        assert(
            PolicyTargets.resolve(req("POST", V1 + "/pipelines/p1/codegen-scripts/dq/regenerate", pathVars = Map("name" -> "p1", "kind" -> "dq"))) ==
                Named("pipeline", "p1")
        )
    }

    test("R8: a kill names the pipeline of its run; an unknown token is Unreadable(pipeline)") {
        assert(PolicyTargets.resolve(req("POST", V1 + "/job/kill", body = Some("""{"pipelineToken":"tok-x"}"""))) == Named("pipeline", "orders_x"))
        assert(PolicyTargets.resolve(req("POST", V1 + "/job/kill", body = Some("""{"pipelineToken":"tok-unknown"}"""))) == Unreadable("pipeline"))
        assert(PolicyTargets.resolve(req("POST", V1 + "/job/kill", body = Some("""{}"""))) == Unreadable("pipeline"))
    }

    test("R9: reveal reads body `pipeline`") {
        assert(
            PolicyTargets.resolve(req("POST", V1 + "/protect/reveal", body = Some("""{"pipeline":"orders_x","field":"ssn","values":["a"]}"""))) ==
                Named("pipeline", "orders_x")
        )
    }

    test("C3: routes with no pipeline or tap target are NoTarget, whatever names they carry (a tap-prompt `name` included)") {
        assert(PolicyTargets.resolve(req("PUT", V1 + "/secrets/s1", body = Some("""{"value":"v"}"""), pathVars = Map("name" -> "s1"))) == NoTarget)
        assert(PolicyTargets.resolve(req("POST", V1 + "/tap-prompts", body = Some("""{"name":"t1","text":"hint"}"""))) == NoTarget)
        assert(PolicyTargets.resolve(req("DELETE", V1 + "/pipeline/status", Seq("pipelinetoken" -> "tok-x", "name" -> "orders_x"))) == NoTarget)
        assert(PolicyTargets.resolve(req("PUT", V1 + "/code-repo", Seq("name" -> "orders_x"), Some("""{"name":"orders_x"}"""))) == NoTarget)
    }

    // ================================================================ review 2

    test("review 2: a body with no declared charset is read only when the request encoding reads it as the converter will") {
        def withEncoding(enc: String, body: String): HttpServletRequest = {
            val r = req("POST", V1 + "/tap/run", body = Some(body))
            when(r.getCharacterEncoding).thenReturn(enc)
            r
        }
        val nonAscii = "{\"name\":\"tap_\u00e9\"}"
        assert(PolicyTargets.resolve(withEncoding(null, nonAscii)) == Named("tap", "tap_\u00e9"))
        assert(PolicyTargets.resolve(withEncoding("UTF-8", nonAscii)) == Named("tap", "tap_\u00e9"))
        assert(PolicyTargets.resolve(withEncoding("utf8", nonAscii)) == Named("tap", "tap_\u00e9"))
        // ContentCachingRequestWrapper reports ISO-8859-1 when nothing set one:
        // the converter decodes the bytes as that, so non-ASCII is unreadable
        assert(PolicyTargets.resolve(withEncoding("ISO-8859-1", nonAscii)) == Unreadable("tap"))
        assert(PolicyTargets.resolve(withEncoding("ISO-8859-1", """{"name":"tap_x"}""")) == Named("tap", "tap_x"))
        assert(PolicyTargets.resolve(withEncoding("US-ASCII", """{"name":"tap_x"}""")) == Named("tap", "tap_x"))
        assert(PolicyTargets.resolve(withEncoding("Shift_JIS", """{"name":"tap_x"}""")) == Unreadable("tap"))
        assert(PolicyTargets.resolve(withEncoding("no-such-charset", """{"name":"tap_x"}""")) == Unreadable("tap"))
    }

    test("review 2: requestParam reads a parameter in the @RequestParam resolver's order: `name`, else `name[]`") {
        import PolicyTargets.Param
        assert(PolicyTargets.requestParam(req("DELETE", V1 + "/pipeline"), "pipeline") == Param.Absent)
        assert(PolicyTargets.requestParam(req("DELETE", V1 + "/pipeline", Seq("pipeline" -> "a")), "pipeline") ==
            Param.Values(Seq("a"), bracket = false, bothForms = false))
        assert(PolicyTargets.requestParam(req("DELETE", V1 + "/pipeline", Seq("pipeline[]" -> "a")), "pipeline") ==
            Param.Values(Seq("a"), bracket = true, bothForms = false))
        assert(PolicyTargets.requestParam(req("DELETE", V1 + "/pipeline", Seq("pipeline" -> "a", "pipeline[]" -> "b")), "pipeline") ==
            Param.Values(Seq("a"), bracket = false, bothForms = true))
        // a target only in the `[]` form is unreadable, never no target
        assert(PolicyTargets.resolve(req("DELETE", V1 + "/pipeline", Seq("pipeline[]" -> "orders_x"))) == Unreadable("pipeline"))
        assert(PolicyTargets.resolve(req("DELETE", V1 + "/pipeline", Seq("pipeline" -> "orders_y", "pipeline[]" -> "orders_x"))) ==
            Named("pipeline", "orders_y"))
    }

    test("review 2: requestMode parses as the catalog handlers do, and is None whenever it is not certain") {
        def mode(q: Seq[(String, String)], default: String, blank: Boolean, known: Set[String]) =
            PolicyTargets.requestMode(req("DELETE", V1 + "/catalog/c", q), default, blank, known)
        val del = Set("detach", "cascade")
        assert(mode(Nil, "detach", blank = false, del).contains("detach"))
        assert(mode(Seq("mode" -> ""), "detach", blank = false, del).contains("detach"))
        assert(mode(Seq("mode" -> " Cascade "), "detach", blank = false, del).contains("cascade"))
        assert(mode(Seq("mode[]" -> "cascade"), "detach", blank = false, del).contains("cascade"))
        assert(mode(Seq("mode" -> " "), "detach", blank = false, del).isEmpty)
        assert(mode(Seq("mode" -> "detach", "mode[]" -> "cascade"), "detach", blank = false, del).isEmpty)
        assert(mode(Seq("mode" -> "detach", "mode" -> "cascade"), "detach", blank = false, del).isEmpty)
        assert(mode(Seq("mode[]" -> "detach", "mode[]" -> "detach"), "detach", blank = false, del).isEmpty)
        assert(mode(Seq("mode" -> "bogus"), "detach", blank = false, del).isEmpty)
        val res = Set("new", "overwrite")
        assert(mode(Seq("mode" -> " "), "new", blank = true, res).contains("new"))
        assert(mode(Seq("mode[]" -> "OVERWRITE"), "new", blank = true, res).contains("overwrite"))
    }
}
