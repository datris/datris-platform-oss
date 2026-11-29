package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.audit.{AuditClassifier, AuditRoute}
import ai.datris.auth.TapRunTokens
import ai.datris.policy.{AgentPolicy, PolicyMode, PolicyRoutes}
import ai.datris.config.{CapabilityInterceptor, TenantInterceptor}
import ai.datris.model._
import ai.datris.util.{APIKeyValidator, InMemoryUserDb}
import ai.datris.util.InMemoryUserDb.grants
import com.google.gson.{Gson, JsonParser}
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.{doAnswer, mock, when}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.mutable

/** Story: Pipeline editor: uploading a validation schema file works for the
  * people who may edit the pipeline, and a failed upload is shown
  * (plans/stories/editor-schema-file-upload.md).
  *
  * Owner rulings: Decision 1 (a) — `POST /api/v1/config/upload` with
  * `type=validation-schema` is allowed to a caller holding `pipeline:update`
  * OR `config:write`; `type=javascript` stays `config:write` only.
  * Decision 2 — a validation-schema upload applies the overwrite rule that
  * shipped for `POST /config/generate-schema` (v1.62.0), through the same
  * helpers (`pipelineReadNeeded`, `pipelinesUsing`, `mayUpdatePipeline`,
  * `schemaOverwriteRefusal`), so the two routes answer alike.
  *
  * Every case runs the real `CapabilityInterceptor` (the route gate; the
  * request carries `type` as a request parameter, as the UI and the MCP
  * server send it) and, when the gate lets the request through, the handler
  * through a seam the Spring method delegates to, in the style of
  * `generateSchemaWith`:
  * {{{
  * object ConfigAPIController {
  *   /** What POST /config/upload reads and writes. */
  *   trait UploadConfigDeps {
  *     /** Every stored pipeline config. Throws when they cannot be read. */
  *     def pipelines(): Seq[PipelineConfig]
  *     def write(bucket: String, key: String, bytes: Array[Byte]): Unit
  *   }
  *   /** POST /config/upload after the key check: type and file-name checks
  *     * (400, unchanged), then the capability the type needs (403 for
  *     * javascript without config:write), then, for validation-schema, the
  *     * in-use rule of generate-schema (409), then the write. */
  *   def uploadConfigWith(request: HttpServletRequest, fileType: String, originalFilename: String,
  *                        bytes: Array[Byte], deps: UploadConfigDeps): ResponseEntity[String]
  * }
  * }}}
  * Whether the `javascript` refusal happens at the gate or in the handler is
  * the implementer's choice; these cases only require that the request is
  * refused with 403 naming `config:write` and nothing is written. */
class ConfigUploadAuthoritySpec extends AnyFunSuite with BeforeAndAfterEach {

    import ConfigAPIController.{generateSchemaWith, pipelineReadNeeded, uploadConfigWith, GenerateSchemaDeps, UploadConfigDeps}

    private val Path = "/api/v1/config/upload"

    private var savedEnv: DatrisEnvironment = _
    private val captured = mutable.ArrayBuffer[AuditEntry]()

    override def beforeEach(): Unit = {
        savedEnv = DatrisEnvironment.values
        val e = InMemoryUserDb.env(useAuditLog = true)
        DatrisEnvironment.init(e)
        TenantContext.set(e)
        captured.clear()
        AuditLog.sinkOverride = (a: AuditEntry) => captured.synchronized { captured += a; () }
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        UserContext.clear()
        TenantContext.clear()
        DatrisEnvironment.values = savedEnv
    }

    // ------------------------------------------------------------ fakes

    private val Bucket = "test-config"
    private val SchemaBytes = """{"type":"array"}""".getBytes("UTF-8")
    private val ScriptBytes = "function f(r) { return r; }".getBytes("UTF-8")
    private val InUse = "A validation schema named 'orders.json' is already in use. Choose another schema name."

    private class FakeDeps(configs: Seq[PipelineConfig] = Nil, pipelinesFail: Boolean = false) extends UploadConfigDeps {
        val written = mutable.ArrayBuffer[(String, String, String)]()
        var pipelineReads = 0
        override def pipelines(): Seq[PipelineConfig] = {
            pipelineReads += 1
            if (pipelinesFail) throw new RuntimeException("pipeline configs unavailable")
            configs
        }
        override def write(bucket: String, key: String, bytes: Array[Byte]): Unit =
            written += ((bucket, key, new String(bytes, "UTF-8")))
    }

    /** The generate-schema fake, to compare the two routes' refusals. */
    private class FakeGenerateDeps(configs: Seq[PipelineConfig]) extends GenerateSchemaDeps {
        override def pipelines(): Seq[PipelineConfig] = configs
        override def generate(schemaType: String, sampleData: String): String = """{"type":"array"}"""
        override def write(bucket: String, key: String, bytes: Array[Byte]): Unit = ()
    }

    private def req(rk: ResolvedKey, fileType: String, path: String = Path): HttpServletRequest = {
        val r = mock(classOf[HttpServletRequest])
        when(r.getMethod).thenReturn("POST")
        when(r.getRequestURI).thenReturn(path)
        when(r.getRemoteAddr).thenReturn("127.0.0.1")
        when(r.getParameter("type")).thenReturn(fileType)
        when(r.getParameterValues("type")).thenReturn(if (fileType == null) null else Array(fileType))
        when(r.getAttribute(TenantInterceptor.ResolvedKeyAttr)).thenAnswer(_ => rk)
        r
    }

    /** (status, body, deps): the real gate, then the handler when the gate passes. */
    private def upload(rk: ResolvedKey, fileType: String, file: String = "orders.json", deps: FakeDeps = new FakeDeps()): (Int, String, FakeDeps) = {
        val request = req(rk, fileType)
        val out = new java.io.StringWriter()
        val writer = new java.io.PrintWriter(out)
        var gateStatus = 200
        val resp = mock(classOf[HttpServletResponse])
        when(resp.getWriter).thenReturn(writer)
        doAnswer { i => gateStatus = i.getArgument[Int](0); null }.when(resp).setStatus(anyInt())
        val passed = new CapabilityInterceptor().preHandle(request, resp, null)
        writer.flush()
        if (!passed) (gateStatus, out.toString, deps)
        else {
            val bytes = if (fileType == "javascript") ScriptBytes else SchemaBytes
            val r: ResponseEntity[String] = uploadConfigWith(request, fileType, file, bytes, deps)
            (r.getStatusCode.value, r.getBody, deps)
        }
    }

    /** The response today's handler builds for a stored file. */
    private def todaysResponse(fileType: String, filename: String): String = {
        val m = new java.util.LinkedHashMap[String, Any]()
        m.put("filename", filename)
        m.put("path", "s3://" + Bucket + "/" + fileType + "/" + filename)
        new Gson().toJson(m)
    }

    private def assertStored(what: String, res: (Int, String, FakeDeps), fileType: String, file: String = "orders.json"): Unit = {
        val (status, body, d) = res
        withClue(s"$what, $fileType: ") {
            assert(status == 200, s"$status $body")
            assert(body == todaysResponse(fileType, file), body)
            val bytes = if (fileType == "javascript") ScriptBytes else SchemaBytes
            assert(d.written.toList == List((Bucket, fileType + "/" + file, new String(bytes, "UTF-8"))))
        }
    }

    private def assertRefused(what: String, res: (Int, String, FakeDeps), fileType: String, naming: Option[String] = None): Unit = {
        val (status, body, d) = res
        withClue(s"$what, $fileType: ") {
            assert(status == 403, s"expected 403, got $status $body")
            assert(d.written.isEmpty, s"refused, yet wrote ${d.written}")
            naming.foreach(cap => assert(body.contains(cap), body))
        }
    }

    private def assertInUse(what: String, res: (Int, String, FakeDeps)): Unit = {
        val (status, body, d) = res
        withClue(what + ": ") {
            assert(status == 409, s"$status $body")
            assert(JsonParser.parseString(body).getAsJsonObject.get("error").getAsString == InUse, body)
            assert(d.written.isEmpty, s"refused, yet wrote ${d.written}")
            Seq("hr_payroll_feed", "sales_orders", "mkt_orders", "HR", "Sales", "Marketing").foreach { n =>
                assert(!body.contains(n), s"the refusal names '$n': $body")
            }
        }
    }

    // ------------------------------------------------------------ callers

    private def session(u: User): ResolvedKey = APIKeyValidator.resolveFromSession(u)
    private def user(role: String): User = User("u_" + role, "h", role, null, null, null)
    private val admin = session(user(User.RoleAdmin))
    private val editor = session(user(User.RoleEditor))
    private val viewer = session(user(User.RoleViewer))
    private def restrictedUser(role: String, g: (String, String)*): User =
        User("bob", "h", role, null, null, null, restricted = true, catalogGrants = grants(g: _*))
    private def restricted(role: String, g: (String, String)*): ResolvedKey = session(restrictedUser(role, g: _*))

    /** Edit in Marketing, view in Sales, nothing in HR. */
    private val bob = restricted(User.RoleEditor, "Marketing" -> "edit", "Sales" -> "view")

    private def key(label: String, caps: String*): ResolvedKey = ResolvedKey(None, label, Capability.parseList(caps), isLegacyFullAccess = false)
    private def template(name: String): ResolvedKey = key("tpl-" + name, KeyTemplatesForSpecs.capabilities(name): _*)

    private val configWriteKey = key("cfg-writer", "config:write")
    private val pipelineReadKey = key("reader", "pipeline:read")
    private val authorKey = key("author", "pipeline:read", "pipeline:create", "pipeline:update")
    private val marketingKey = key("mkt-builder", "pipeline:read:catalog=Marketing", "pipeline:create:catalog=Marketing", "pipeline:update:catalog=Marketing")
    private val fullAccessKey = ResolvedKey(None, "full", Seq(Capability.FullAccess), isLegacyFullAccess = false)
    private val legacyKey = ResolvedKey(None, "legacy", Seq(Capability.FullAccess), isLegacyFullAccess = true)
    private val keysOff = ResolvedKey(None, "anonymous", Seq(Capability.FullAccess), isLegacyFullAccess = true)
    private val tapToken = ResolvedKey(None, TapRunTokens.LabelPrefix + "orders_tap", TapRunTokens.Capabilities, isLegacyFullAccess = false)
    private val uiCarrier = ResolvedKey(None, "ui", Seq(Capability.FullAccess), isLegacyFullAccess = true)
    private def chatFor(u: User): ResolvedKey = TenantInterceptor.onBehalfOfIdentity(uiCarrier, u)

    private def pipe(name: String, catalog: String, schema: String, owner: String = "someone"): PipelineConfig =
        PipelineConfig(name = name, catalog = catalog, createdByKeyLabel = owner, dataQuality = DataQuality(validationSchema = schema))

    private val mktOrders = pipe("mkt_orders", "Marketing", "orders.json", owner = "mkt-builder")
    private val salesOrders = pipe("sales_orders", "Sales", "orders.json")
    private val hrPayroll = pipe("hr_payroll_feed", "HR", "orders.json")
    private val unrelated = pipe("other_feed", "HR", "other.json")

    // ------------------------------------------------------------ Acceptance (server) 1

    test("an editor session may upload a validation-schema file") {
        assertStored("editor session", upload(editor, "validation-schema"), "validation-schema")
        // The file is stored under the name the server reduced it to, as today.
        assertStored("editor session", upload(editor, "validation-schema", file = "../dir/orders.json"), "validation-schema")
        // A pipeline-authoring key and a restricted editor with an edit grant: the same (pipeline:update).
        assertStored("unscoped pipeline-authoring key", upload(authorKey, "validation-schema"), "validation-schema")
        assertStored(
            "restricted editor, edit grant",
            upload(restricted(User.RoleEditor, "Sales" -> "edit"), "validation-schema", deps = new FakeDeps(Seq(unrelated))),
            "validation-schema"
        )
        assertStored("chat acting for an editor", upload(chatFor(user(User.RoleEditor)), "validation-schema"), "validation-schema")
    }

    // ------------------------------------------------------------ Acceptance (server) 2

    test("an editor session may not upload a javascript file") {
        assertRefused("editor session", upload(editor, "javascript", file = "transform.js"), "javascript", naming = Some("config:write"))
        assertRefused("unscoped pipeline-authoring key", upload(authorKey, "javascript", file = "transform.js"), "javascript", naming = Some("config:write"))
        assertRefused(
            "restricted editor, edit grant",
            upload(restricted(User.RoleEditor, "Sales" -> "edit"), "javascript", file = "transform.js"),
            "javascript",
            naming = Some("config:write")
        )
        assertRefused("chat acting for an editor", upload(chatFor(user(User.RoleEditor)), "javascript", file = "transform.js"), "javascript")
    }

    // ------------------------------------------------------------ Acceptance (server) 3

    test("a key with pipeline:read only may upload neither") {
        assertRefused("pipeline:read key", upload(pipelineReadKey, "validation-schema"), "validation-schema", naming = Some("\"required\":\"config:write\""))
        assertRefused("pipeline:read key", upload(pipelineReadKey, "javascript", file = "transform.js"), "javascript", naming = Some("config:write"))
        // The read-only template and a tap callback token: the same.
        Seq("read-only template" -> template("read-only"), "tap callback token" -> tapToken).foreach { case (what, rk) =>
            assertRefused(what, upload(rk, "validation-schema"), "validation-schema", naming = Some("\"required\":\"config:write\""))
            assertRefused(what, upload(rk, "javascript", file = "transform.js"), "javascript", naming = Some("\"required\":\"config:write\""))
        }
    }

    // ------------------------------------------------------------ Acceptance (server) 4

    test("an admin session and a config:write key may upload both, as before") {
        Seq(
            "admin session" -> admin,
            "config:write key" -> configWriteKey,
            "full-access template" -> template("full-access"),
            "full-access key" -> fullAccessKey,
            "legacy full-access key" -> legacyKey,
            "keys-off anonymous" -> keysOff
        ).foreach { case (what, rk) =>
            assertStored(what, upload(rk, "validation-schema"), "validation-schema")
            assertStored(what, upload(rk, "javascript", file = "transform.js"), "javascript", file = "transform.js")
        }
    }

    test("a javascript upload is unchanged: it never reads the stored pipelines and no in-use rule applies") {
        Seq("admin session" -> admin, "config:write key" -> configWriteKey, "keys-off anonymous" -> keysOff).foreach { case (what, rk) =>
            val d = new FakeDeps(Seq(hrPayroll), pipelinesFail = true)
            assertStored(what, upload(rk, "javascript", file = "orders.json", deps = d), "javascript")
            assert(d.pipelineReads == 0, what)
        }
    }

    // ------------------------------------------------------------ Acceptance (server) 5

    test("a viewer session may upload neither") {
        assertRefused("viewer session", upload(viewer, "validation-schema"), "validation-schema", naming = Some("\"required\":\"config:write\""))
        assertRefused("viewer session", upload(viewer, "javascript", file = "transform.js"), "javascript", naming = Some("config:write"))
        Seq(
            "restricted viewer, edit grant" -> restricted(User.RoleViewer, "Sales" -> "edit"),
            "restricted editor, view grant" -> restricted(User.RoleEditor, "Sales" -> "view"),
            "chat acting for a viewer" -> chatFor(user(User.RoleViewer))
        ).foreach { case (what, rk) =>
            assertRefused(what, upload(rk, "validation-schema"), "validation-schema", naming = Some("\"required\":\"config:write\""))
            assertRefused(what, upload(rk, "javascript", file = "transform.js"), "javascript", naming = Some("\"required\":\"config:write\""))
        }
    }

    // ------------------------------------------------------------ Decision 2: the generate-schema overwrite rule

    test("replacing a validation schema used by a pipeline the caller may not update is refused with the generate-schema 409, nothing written") {
        // Visible but not editable (Sales: view), and not visible at all (HR): the same answer.
        val visible = upload(bob, "validation-schema", deps = new FakeDeps(Seq(mktOrders, salesOrders)))
        assertInUse("restricted editor, pipeline in a view-only catalog", visible)
        val hidden = upload(bob, "validation-schema", deps = new FakeDeps(Seq(mktOrders, hrPayroll)))
        assertInUse("restricted editor, pipeline in a catalog it cannot see", hidden)
        assert(hidden._2 == visible._2)
        assertInUse("catalog-limited key", upload(marketingKey, "validation-schema", deps = new FakeDeps(Seq(mktOrders, hrPayroll))))
        // The uploaded name in path form is the object it reduces to.
        assertInUse(
            "catalog-limited key, path-form name",
            upload(marketingKey, "validation-schema", file = "../orders.json", deps = new FakeDeps(Seq(hrPayroll)))
        )
    }

    test("the upload refusal is the generate-schema refusal, word for word") {
        Seq("restricted editor" -> bob, "catalog-limited key" -> marketingKey).foreach { case (what, rk) =>
            val configs = Seq(mktOrders, hrPayroll)
            val viaUpload = upload(rk, "validation-schema", deps = new FakeDeps(configs))
            val genBody = """{"type":"json-schema","name":"orders","sampleData":"[{\"id\":1}]"}"""
            val viaGenerate = generateSchemaWith(req(rk, null, "/api/v1/config/generate-schema"), genBody, new FakeGenerateDeps(configs))
            withClue(what + ": ") {
                assert(viaGenerate.getStatusCode.value == 409, viaGenerate.getBody)
                assert(viaUpload._1 == 409, viaUpload._2)
                assert(viaUpload._2 == viaGenerate.getBody)
            }
        }
    }

    test("replacing a validation schema used only by pipelines the caller may update is stored, as is a name no pipeline uses") {
        assertStored("restricted editor, own catalog", upload(bob, "validation-schema", deps = new FakeDeps(Seq(mktOrders, unrelated))), "validation-schema")
        assertStored("catalog-limited key, own catalog", upload(marketingKey, "validation-schema", deps = new FakeDeps(Seq(mktOrders))), "validation-schema")
        assertStored(
            "restricted editor, unused name",
            upload(bob, "validation-schema", file = "fresh_feed.json", deps = new FakeDeps(Seq(salesOrders, hrPayroll))),
            "validation-schema",
            file = "fresh_feed.json"
        )
        // Callers who may update every pipeline (and admins) replace a name any pipeline uses.
        Seq(
            "editor session" -> editor,
            "unscoped pipeline-authoring key" -> authorKey,
            "admin session" -> admin,
            "full-access key" -> fullAccessKey,
            "keys-off anonymous" -> keysOff
        ).foreach { case (what, rk) =>
            assertStored(what, upload(rk, "validation-schema", deps = new FakeDeps(Seq(salesOrders, hrPayroll, mktOrders))), "validation-schema")
        }
    }

    test("the stored pipelines are read only for callers the in-use rule can refuse; a failed read refuses them with nothing written") {
        Seq("editor session" -> editor, "unscoped pipeline-authoring key" -> authorKey, "admin session" -> admin, "keys-off anonymous" -> keysOff)
            .foreach { case (what, rk) =>
                val d = new FakeDeps(Seq(hrPayroll), pipelinesFail = true)
                assertStored(what, upload(rk, "validation-schema", deps = d), "validation-schema")
                assert(d.pipelineReads == 0, what)
            }
        Seq("restricted editor" -> bob, "catalog-limited key" -> marketingKey).foreach { case (what, rk) =>
            val (status, body, d) = upload(rk, "validation-schema", deps = new FakeDeps(Seq(hrPayroll), pipelinesFail = true))
            withClue(what + ": ") {
                assert(status == 500, body)
                assert(d.written.isEmpty)
                assert(d.pipelineReads == 1)
            }
        }
    }

    // ------------------------------------------------------------ lead ruling B: config:write is exempt from the in-use rule

    /** config:write plus pipeline:update and read limited to Marketing. */
    private val configWriteMarketingKey =
        key("cfg-mkt", "config:write", "pipeline:read:catalog=Marketing", "pipeline:update:catalog=Marketing")

    test("a config:write-only key replaces a schema file a pipeline names: 200, written, and the stored pipelines are not read") {
        Seq("config:write-only key" -> configWriteKey, "config:write key with Marketing-scoped pipeline rights" -> configWriteMarketingKey)
            .foreach { case (what, rk) =>
                val d = new FakeDeps(Seq(salesOrders, hrPayroll, mktOrders), pipelinesFail = true)
                assertStored(what, upload(rk, "validation-schema", deps = d), "validation-schema")
                assert(d.pipelineReads == 0, what)
            }
    }

    test("generate-schema is unchanged: the shared helper still checks a config:write key that holds scoped pipeline:update, as on v1.63.0") {
        // pipelineReadNeeded answers as before for these callers ...
        assert(pipelineReadNeeded(Some(configWriteMarketingKey)))
        assert(pipelineReadNeeded(Some(configWriteKey)))
        assert(pipelineReadNeeded(Some(bob)))
        assert(pipelineReadNeeded(Some(marketingKey)))
        assert(!pipelineReadNeeded(Some(editor)))
        assert(!pipelineReadNeeded(Some(authorKey)))
        assert(!pipelineReadNeeded(Some(admin)))
        assert(!pipelineReadNeeded(None))
        // ... and generate-schema still refuses that key a name a pipeline outside Marketing uses.
        val genBody = """{"type":"json-schema","name":"orders","sampleData":"[{\"id\":1}]"}"""
        val r =
            generateSchemaWith(req(configWriteMarketingKey, null, "/api/v1/config/generate-schema"), genBody, new FakeGenerateDeps(Seq(mktOrders, hrPayroll)))
        assert(r.getStatusCode.value == 409, r.getBody)
        assert(r.getBody == ApiErrors.errorBody(InUse), r.getBody)
        val own = generateSchemaWith(req(configWriteMarketingKey, null, "/api/v1/config/generate-schema"), genBody, new FakeGenerateDeps(Seq(mktOrders)))
        assert(own.getStatusCode.value == 200, own.getBody)
    }

    // ------------------------------------------------------------ lead ruling C: policy and audit unchanged

    // Lead ruling (review round 1, reversing the earlier ruling C): agent policy
    // is judged on the capability that admits the caller.
    test(
        "the agent-policy action key for the upload is the capability that admits the caller: config:write for a config:write holder, pipeline:update otherwise"
    ) {
        // No caller in hand: the primary, as before.
        assert(PolicyRoutes.actionKey("POST", Path) == Some("config:write"))
        // A config:write holder is judged on config:write, which the Recommended policy denies.
        Seq(configWriteKey, configWriteMarketingKey, fullAccessKey, key("both", "config:write", "pipeline:update")).foreach { rk =>
            assert(PolicyRoutes.actionKey("POST", Path, Some(rk)) == Some("config:write"), rk.label)
        }
        assert(AgentPolicy.Recommended.decide("config:write", Some("config"), None) == PolicyMode.Deny)
        // A caller admitted only by pipeline:update is judged on pipeline:update, as generate-schema is.
        Seq(authorKey, marketingKey, key("upd", "pipeline:update")).foreach { rk =>
            assert(PolicyRoutes.actionKey("POST", Path, Some(rk)) == Some("pipeline:update"), rk.label)
        }
        assert(PolicyRoutes.actionKey("POST", "/api/v1/config/generate-schema", Some(authorKey)) == Some("pipeline:update"))
        // The Recommended policy leaves pipeline:update to run on its own.
        assert(AgentPolicy.Recommended.decide("pipeline:update", Some("pipeline"), None) == PolicyMode.Auto)
        // Every other route answers as without a caller.
        assert(PolicyRoutes.actionKey("POST", "/api/v1/pipeline/dest-types", Some(configWriteKey)) == Some("pipeline:update:dest-types"))
        assert(PolicyRoutes.actionKey("POST", "/api/v1/tap/run", Some(authorKey)) == Some("tap:run"))
    }

    test("the audit classification of the upload is unchanged") {
        val expected = Some(AuditRoute("config", "write", "config"))
        assert(AuditClassifier.classify("POST", Path, logReads = false) == expected)
        assert(AuditClassifier.classify("POST", Path, logReads = true) == expected)
    }

    // ------------------------------------------------------------ input errors unchanged

    test("a bad type or file name keeps its 400 text and comes before the in-use rule") {
        val (s1, b1, d1) = upload(admin, "bogus")
        assert(s1 == 400, b1)
        assert(b1 == ApiErrors.errorBody("Invalid config file type: bogus. Must be one of: validation-schema, javascript"), b1)
        assert(d1.written.isEmpty)
        val (s2, b2, d2) = upload(marketingKey, "validation-schema", file = "a b.json", deps = new FakeDeps(Seq(hrPayroll)))
        assert(s2 == 400, b2)
        assert(b2 == ApiErrors.errorBody("File name 'a b.json' contains invalid characters. Allowed: letters, digits, . _ -"), b2)
        assert(d2.written.isEmpty)
    }
}
