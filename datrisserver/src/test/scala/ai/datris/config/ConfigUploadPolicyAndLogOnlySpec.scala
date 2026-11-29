package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.ConfigAPIController
import ai.datris.api.ConfigAPIController.UploadConfigDeps
import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.config.ReplayScopeFixtures.{handler, MemoryStore, Resp}
import ai.datris.model._
import ai.datris.policy.{AgentPolicy, PolicyIO, PolicyMode}
import ai.datris.util.InMemoryUserDb
import com.google.gson.{JsonObject, JsonParser}
import jakarta.servlet.http.HttpServletRequest
import org.mockito.Mockito.when
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.mutable

/** Story: Pipeline editor: uploading a validation schema file works for the
  * people who may edit the pipeline (plans/stories/editor-schema-file-upload.md),
  * review round 1.
  *
  *  - Agent policy is judged on the capability that admits the caller
  *    (lead ruling, reversing the earlier one): a `config:write` holder on
  *    `config:write`, a caller admitted only by `pipeline:update` on
  *    `pipeline:update`. The upload is a multipart body, which the policy
  *    cannot store for replay, so an `approve` rule answers `not_queueable`
  *    (409): the upload is not performed and nothing is queued or written.
  *  - Under `CAPABILITY_ENFORCEMENT=log-only` the handler's own rules hold:
  *    javascript without `config:write` is 403, the in-use rule applies.
  *  - A refused upload never reads the file content; the audit row names the
  *    file.
  *
  * Drives the real CapabilityInterceptor and PolicyInterceptor on a mocked
  * multipart request, then the handler seam when both let it through. */
class ConfigUploadPolicyAndLogOnlySpec extends AnyFunSuite with BeforeAndAfterEach {

    private val Path = "/api/v1/config/upload"
    private var saved: DatrisEnvironment = _
    private var store: MemoryStore = _

    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        val e = InMemoryUserDb.env(useAuditLog = true).copy(useAgentPolicy = true)
        DatrisEnvironment.init(e)
        TenantContext.set(e)
        store = new MemoryStore
        PolicyInterceptor.store = store
        AuditLog.sinkOverride = (_: AuditEntry) => ()
        UserContext.clear()
    }

    override def afterEach(): Unit = {
        PolicyInterceptor.store = PolicyInterceptor.MongoStore
        PolicyIO.currentOverride = null
        CapabilityInterceptor.enforceOverride = None
        AuditLog.sinkOverride = null
        UserContext.clear()
        TenantContext.clear()
        DatrisEnvironment.values = saved
    }

    private class FakeDeps(configs: Seq[PipelineConfig] = Nil) extends UploadConfigDeps {
        val written = mutable.ArrayBuffer[String]()
        override def pipelines(): Seq[PipelineConfig] = configs
        override def write(bucket: String, key: String, bytes: Array[Byte]): Unit = written += key
    }

    private def key(label: String, caps: String*): ResolvedKey = ResolvedKey(None, label, Capability.parseList(caps), isLegacyFullAccess = false)

    private val pipelineUpdateAgent = key("schema-agent", "pipeline:read", "pipeline:update")
    private val configWriteAgent = key("config-agent", "config:write")
    private val pipelineReadKey = key("reader", "pipeline:read")

    /** A person's session identity (never policy-gated). */
    private val editorSession = ai.datris.util.APIKeyValidator.resolveFromSession(User("ed", "h", User.RoleEditor, null, null, null))

    private def multipart(rk: ResolvedKey, headers: Seq[(String, String)]): (HttpServletRequest, mutable.Map[String, AnyRef]) = {
        val (r, attrs) = ChatAuthorityFixtures.request("POST", Path, headers: _*)
        when(r.getQueryString).thenReturn("type=validation-schema")
        when(r.getContentType).thenReturn("multipart/form-data; boundary=x")
        when(r.getContentLengthLong).thenReturn(512L)
        attrs.put(TenantInterceptor.ResolvedKeyAttr, rk)
        (r, attrs)
    }

    private case class Out(status: Int, body: String, written: Seq[String], bytesRead: Int, attrs: mutable.Map[String, AnyRef])

    /** The gate, the policy, then the handler when both pass. */
    private def upload(
        rk: ResolvedKey,
        fileType: String = "validation-schema",
        file: String = "orders.json",
        deps: FakeDeps = new FakeDeps(),
        headers: Seq[(String, String)] = Nil
    ): Out = {
        val (r, attrs) = multipart(rk, headers)
        val resp = new Resp
        var reads = 0
        val passed = new CapabilityInterceptor().preHandle(r, resp.response, handler) && new PolicyInterceptor().preHandle(r, resp.response, handler)
        if (!passed) Out(resp.status, resp.body, deps.written.toSeq, reads, attrs)
        else {
            val res = ConfigAPIController.uploadConfigWith(r, fileType, file, () => { reads += 1; "{}".getBytes("UTF-8") }, deps)
            Out(res.getStatusCode.value, res.getBody, deps.written.toSeq, reads, attrs)
        }
    }

    private def json(body: String): JsonObject = JsonParser.parseString(body).getAsJsonObject

    private def pipe(name: String, catalog: String, schema: String): PipelineConfig =
        PipelineConfig(name = name, catalog = catalog, createdByKeyLabel = "someone", dataQuality = DataQuality(validationSchema = schema))

    // ------------------------------------------------------------ agent policy

    test("pipeline:update -> approve: a pipeline:update-only agent's upload is not performed, nothing is queued or written") {
        PolicyIO.currentOverride = AgentPolicy(actions = Map("pipeline:update" -> PolicyMode.Approve))
        val o = upload(pipelineUpdateAgent)
        assert(o.status == 409, o.body)
        assert(json(o.body).get("status").getAsString == "not_queueable", o.body)
        assert(json(o.body).get("action").getAsString == "pipeline:update", o.body)
        assert(o.written.isEmpty)
        assert(o.bytesRead == 0)
        assert(store.inserted.isEmpty)
    }

    test("pipeline:update -> deny: a pipeline:update-only agent's upload is refused naming pipeline:update, nothing written") {
        PolicyIO.currentOverride = AgentPolicy(actions = Map("pipeline:update" -> PolicyMode.Deny))
        val o = upload(pipelineUpdateAgent)
        assert(o.status == 403, o.body)
        assert(json(o.body).get("errorKind").getAsString == "policy_denied", o.body)
        assert(json(o.body).get("action").getAsString == "pipeline:update", o.body)
        assert(o.written.isEmpty)
    }

    test("the Recommended policy: a pipeline:update-only agent uploads (pipeline:update runs on its own); a config:write agent is refused as on v1.63.0") {
        PolicyIO.currentOverride = AgentPolicy.Recommended
        val ok = upload(pipelineUpdateAgent)
        assert(ok.status == 200, ok.body)
        assert(ok.written == Seq("validation-schema/orders.json"))
        val cw = upload(configWriteAgent)
        assert(cw.status == 403, cw.body)
        assert(json(cw.body).get("action").getAsString == "config:write", cw.body)
        assert(cw.written.isEmpty)
    }

    test("a config:write agent is judged on config:write: a pipeline:update rule does not apply to it") {
        PolicyIO.currentOverride = AgentPolicy(actions = Map("pipeline:update" -> PolicyMode.Deny))
        val o = upload(configWriteAgent)
        assert(o.status == 200, o.body)
        assert(o.written == Seq("validation-schema/orders.json"))
    }

    test("a caller no agent policy applies to is unaffected: a person's session, and an agent with policy off") {
        PolicyIO.currentOverride = AgentPolicy(actions = Map("pipeline:update" -> PolicyMode.Deny, "config:write" -> PolicyMode.Deny))
        val ed = upload(editorSession)
        assert(ed.status == 200, ed.body)
        assert(ed.written == Seq("validation-schema/orders.json"))
        DatrisEnvironment.values = DatrisEnvironment.values.copy(useAgentPolicy = false)
        val agent = upload(pipelineUpdateAgent)
        assert(agent.status == 200, agent.body)
    }

    // ------------------------------------------------------------ log-only

    test("log-only: javascript without config:write is 403 for a pipeline:read key and a pipeline:update key; nothing read or written") {
        CapabilityInterceptor.enforceOverride = Some(false)
        DatrisEnvironment.values = DatrisEnvironment.values.copy(useAgentPolicy = false)
        Seq(pipelineReadKey, pipelineUpdateAgent).foreach { rk =>
            val o = upload(rk, fileType = "javascript", file = "transform.js")
            withClue(rk.label + ": ") {
                assert(o.status == 403, o.body)
                assert(json(o.body).get("required").getAsString == "config:write", o.body)
                assert(o.written.isEmpty)
                assert(o.bytesRead == 0)
            }
        }
    }

    test("log-only: a pipeline:read key gets the in-use 409 for a name a pipeline uses, and 200 for an unused name") {
        CapabilityInterceptor.enforceOverride = Some(false)
        DatrisEnvironment.values = DatrisEnvironment.values.copy(useAgentPolicy = false)
        val deps = new FakeDeps(Seq(pipe("sales_orders", "Sales", "orders.json")))
        val used = upload(pipelineReadKey, deps = deps)
        assert(used.status == 409, used.body)
        assert(used.written.isEmpty)
        assert(used.bytesRead == 0)
        val fresh = upload(pipelineReadKey, file = "fresh.json", deps = new FakeDeps(Seq(pipe("sales_orders", "Sales", "orders.json"))))
        assert(fresh.status == 200, fresh.body)
        assert(fresh.written == Seq("validation-schema/fresh.json"))
        // Enforce mode refuses that key at the gate, as before.
        CapabilityInterceptor.enforceOverride = Some(true)
        assert(upload(pipelineReadKey, file = "fresh.json").status == 403)
    }

    // ------------------------------------------------------------ the file is read only for a stored upload; audit names the file

    test("a refused upload never reads the file content; a stored one reads it once") {
        DatrisEnvironment.values = DatrisEnvironment.values.copy(useAgentPolicy = false)
        val marketing = key("mkt", "pipeline:read:catalog=Marketing", "pipeline:update:catalog=Marketing")
        val cases = Seq(
            ("bad type", upload(pipelineUpdateAgent, fileType = "bogus"), 400),
            ("bad name", upload(pipelineUpdateAgent, file = "a b.json"), 400),
            ("javascript", upload(pipelineUpdateAgent, fileType = "javascript", file = "t.js"), 403),
            ("in use", upload(marketing, deps = new FakeDeps(Seq(pipe("hr", "HR", "orders.json")))), 409)
        )
        cases.foreach { case (what, o, status) =>
            withClue(what + ": ") {
                assert(o.status == status, o.body)
                assert(o.bytesRead == 0)
                assert(o.written.isEmpty)
            }
        }
        val ok = upload(pipelineUpdateAgent)
        assert(ok.status == 200 && ok.bytesRead == 1, ok.body)
    }

    test("the audit metadata names the uploaded file, on a stored upload and on the in-use refusal") {
        DatrisEnvironment.values = DatrisEnvironment.values.copy(useAgentPolicy = false)
        def md(o: Out): JsonObject = o.attrs.get(AuditLog.MetadataAttr).collect { case j: JsonObject => j }.getOrElse(fail("no audit metadata"))
        val ok = upload(pipelineUpdateAgent, file = "../x/orders.json")
        assert(ok.status == 200)
        assert(md(ok).get("file").getAsString == "orders.json")
        assert(md(ok).get("type").getAsString == "validation-schema")
        val marketing = key("mkt", "pipeline:read:catalog=Marketing", "pipeline:update:catalog=Marketing")
        val refused = upload(marketing, deps = new FakeDeps(Seq(pipe("hr", "HR", "orders.json"))))
        assert(refused.status == 409)
        assert(md(refused).get("file").getAsString == "orders.json")
        assert(refused.attrs.get(AuditLog.ErrorMessageAttr).contains("A validation schema named 'orders.json' is already in use. Choose another schema name."))
    }

    // ------------------------------------------------------------ review round 2: on-behalf-of and inert scopes, through the interceptors

    test("a chat acting for a person: not gated without an agent session; with one, judged by the capability that admits the person's bundle") {
        val uiCarrier = ResolvedKey(None, "ui", Seq(Capability.FullAccess), isLegacyFullAccess = true)
        val forEditor = TenantInterceptor.onBehalfOfIdentity(uiCarrier, User("ed", "h", User.RoleEditor, null, null, null))
        val forAdmin = TenantInterceptor.onBehalfOfIdentity(uiCarrier, User("root", "h", User.RoleAdmin, null, null, null))
        val agentSession = Seq(ai.datris.audit.AuditActor.HeaderAgentSession -> "mcp-session-1")

        PolicyIO.currentOverride = AgentPolicy(actions = Map("pipeline:update" -> PolicyMode.Deny))
        // No agent session: a person's chat is never gated.
        val plain = upload(forEditor)
        assert(plain.status == 200, plain.body)
        assert(plain.written == Seq("validation-schema/orders.json"))
        // An agent session: the editor's bundle holds pipeline:update, not config:write.
        val ed = upload(forEditor, headers = agentSession)
        assert(ed.status == 403, ed.body)
        assert(json(ed.body).get("action").getAsString == "pipeline:update", ed.body)
        assert(ed.written.isEmpty)
        // The admin's identity holds config:write: the pipeline:update rule does not apply ...
        val adm = upload(forAdmin, headers = agentSession)
        assert(adm.status == 200, adm.body)
        // ... a config:write rule does.
        PolicyIO.currentOverride = AgentPolicy.Recommended
        val admRec = upload(forAdmin, headers = agentSession)
        assert(admRec.status == 403, admRec.body)
        assert(json(admRec.body).get("action").getAsString == "config:write", admRec.body)
        val edRec = upload(forEditor, headers = agentSession)
        assert(edRec.status == 200, edRec.body)
    }

    test(
        "an inert config:write: refused by default, so the key is judged (and held to the in-use rule) as pipeline:update; under the opt-out it is config:write"
    ) {
        val (kept, inert) =
            ai.datris.auth.CapabilityScopes.partition(Capability.parseList(Seq("config:write:catalog=Sales", "pipeline:read", "pipeline:update")))
        assert(inert.map(_.raw) == Seq("config:write:catalog=Sales"))
        val rk = ResolvedKey(None, "inert-agent", kept, isLegacyFullAccess = false, inertCapabilities = inert)
        val prop = ai.datris.auth.CapabilityScopes.InertScopesProperty
        val before = sys.props.get(prop)
        try {
            sys.props.put(prop, "refuse")
            PolicyIO.currentOverride = AgentPolicy(actions = Map("pipeline:update" -> PolicyMode.Deny))
            val denied = upload(rk)
            assert(denied.status == 403, denied.body)
            assert(json(denied.body).get("action").getAsString == "pipeline:update", denied.body)
            PolicyIO.currentOverride = AgentPolicy.Recommended
            val ok = upload(rk)
            assert(ok.status == 200, ok.body)
            // Not a config:write holder: javascript is refused by the handler.
            val js = upload(rk, fileType = "javascript", file = "t.js")
            assert(js.status == 403, js.body)
            assert(js.written.isEmpty)

            sys.props.put(prop, "allow")
            PolicyIO.currentOverride = AgentPolicy(actions = Map("pipeline:update" -> PolicyMode.Deny))
            val allowed = upload(rk)
            assert(allowed.status == 200, allowed.body)
            PolicyIO.currentOverride = AgentPolicy.Recommended
            val rec = upload(rk)
            assert(rec.status == 403, rec.body)
            assert(json(rec.body).get("action").getAsString == "config:write", rec.body)
        } finally {
            before match {
                case Some(v) => sys.props.put(prop, v)
                case None => sys.props.remove(prop)
            }
        }
    }
}
