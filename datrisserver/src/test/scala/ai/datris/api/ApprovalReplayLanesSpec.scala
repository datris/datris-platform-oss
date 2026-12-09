package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditActorInfo, AuditEntry, AuditLog}
import ai.datris.config.ChatAuthorityFixtures.{bob, seedKey, uiLegacy, UiValue}
import ai.datris.config.ReplayScopeFixtures._
import ai.datris.config.{PolicyInterceptor, TenantInterceptor}
import ai.datris.model._
import ai.datris.policy.{AgentPolicy, PendingAction, PolicyGate, PolicyIO, PolicyReplay}
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{APIKeyValidator, InMemoryUserDb, SecretNames, TapFixResult, TapScriptAuthorWorld, UserStore}
import com.google.gson.Gson
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.mutable

/** Story: an approved request records its requester, not the approver, as
  * version author and tap script author
  * (plans/stories/approved-request-version-author.md), the replayed lanes
  * not driven end to end in ApprovalReplayVersionAuthorSpec: the drift pull
  * (`CodeRepoAPIController.applyDriftPull`), the AI repoint
  * (`TapAPIController.fixScriptWith`, the model stubbed with fixed text) and
  * a catalog import (`saveTapInternalWith`, `restored = true`). Each lane
  * takes a request the REAL `TenantInterceptor` and `PolicyInterceptor`
  * verified as the replay of an approval held in [[MemoryStore]] (the
  * requester read from the stored record), over the REAL
  * `TapConfigIO.writeVersionedWith` ([[TapScriptAuthorWorld]]). Both
  * interceptors complete after the lane.
  *
  * `approvedBy` on a version row is read through Gson, so this spec compiles
  * before `EntityVersion.approvedBy` exists. */
class ApprovalReplayLanesSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var db: InMemoryUserDb = _
    private var store: MemoryStore = _
    private val Token = "tok-lanes-0001"

    /** K: limited to catalog Sales; deletes pipelines there (the approval's own request) and edits taps there. */
    private val k1: ResolvedKey = ResolvedKey(
        None,
        "k1",
        Capability.parseList(Seq(
            "pipeline:read:catalog=Sales",
            "pipeline:delete:catalog=Sales",
            "tap:read:catalog=Sales",
            "tap:create:catalog=Sales",
            "tap:update:catalog=Sales"
        )),
        isLegacyFullAccess = false,
        keyId = Some("k_k1")
    )

    private val keys: Map[String, ResolvedKey] = liveKeys + (k1.label -> k1)

    override def beforeEach(): Unit = {
        AuditLog.sinkOverride = (_: AuditEntry) => ()
        GlobalStateFixture.installEnv(InMemoryUserDb.env(useAuditLog = true).copy(useApiKeys = true, useAgentPolicy = true))
        db = new InMemoryUserDb
        users.foreach(db.put)
        UserStore.dbOverride = db
        APIKeyValidator.invalidateCache()
        APIKeyValidator.resolveByLabelOverride = (l: String) => keys.get(l)
        store = new MemoryStore
        PolicyInterceptor.store = store
        PolicyIO.currentOverride = AgentPolicy()
        UserContext.clear()
    }

    override def afterEach(): Unit = {
        APIKeyValidator.resolveByLabelOverride = null
        PolicyInterceptor.store = PolicyInterceptor.MongoStore
        PolicyIO.currentOverride = null
        AuditLog.sinkOverride = null
        UserStore.dbOverride = null
        UserContext.clear()
        APIKeyValidator.invalidateCache()
    }

    private def deleteName(pipeline: String): Option[String] =
        PolicyGate.resourceName(call("DELETE", DeletePath, Some(deleteQuery(pipeline)), None)._1)

    /** The replay of `requester`'s approved request, approved by `approver`,
      * as the platform's carrier presents it; `use` runs once both checks pass. */
    private def replayed[A](id: String, requester: AuditActorInfo, approver: String = "root")(use: HttpServletRequest => A): A = {
        val pa: PendingAction =
            approved(id, requester, Token, query = Some(deleteQuery("sales_orders")), resourceName = deleteName("sales_orders"), approver = approver)
        store.put(pa)
        seedKey(UiValue, uiLegacy)
        val headers = Seq("x-api-key" -> UiValue, AuditActor.HeaderOnBehalfOf -> approver, PolicyReplay.HeaderApproval -> (pa.id + "." + Token))
        val (r, _) = call(pa.method, pa.path, pa.query, pa.body, headers)
        val resp = new Resp
        val tenant = new TenantInterceptor()
        val policy = new PolicyInterceptor()
        assert(tenant.preHandle(r, resp.response, handler), resp.status + " " + resp.body)
        val ok = policy.preHandle(r, resp.response, handler)
        try {
            assert(ok, resp.status + " " + resp.body)
            assert(TenantInterceptor.verifiedReplay(r).exists(_.approvalId == id))
            use(r)
        } finally {
            policy.afterCompletion(r, resp.response, handler, null)
            tenant.afterCompletion(r, resp.response, handler, null)
        }
    }

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](java.util.Arrays.asList(xs: _*))

    private val Script = "def fetch():\n    return [{'a': 1}]"
    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:root")

    private val storedTap = TapConfig(
        name = "orders-feed",
        description = "orders",
        scriptPath = "tap-scripts/orders-feed_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "session:root",
        createdAt = "2026-01-01 00:00:00",
        packages = jl("requests"),
        scriptAuthor = "session:root",
        scriptAuthorKind = "user"
    )

    private val gson = new Gson
    private def approvedByOf(v: EntityVersion): Option[String] =
        Option(gson.toJsonTree(v).getAsJsonObject.get("approvedBy")).filter(!_.isJsonNull).map(_.getAsString)

    // ================================================================ drift pull

    test("drift pull approved for a key: pair (K, key), version createdBy K, approvedBy A") {
        val repoTap = storedTap.copy(scriptPath = null, scriptStorage = "github", scriptRepoPath = "datris-taps/orders-feed.py", scriptCommitSha = "abc1234")
        val w = new TapScriptAuthorWorld
        w.put(repoTap)
        replayed("pa_pull", keyActor(k1))(r => assert(CodeRepoAPIController.applyDriftPull(repoTap, "fff9999aaaa", r, w.tap, w.versioned)))
        assert(w.tap(repoTap.name).scriptCommitSha == "fff9999aaaa")
        assert(w.pair(repoTap.name) == ("k1", "key"), w.pair(repoTap.name).toString)
        val v = w.versionsOf(repoTap.name).last
        assert(v.createdBy == "k1" && approvedByOf(v).contains("root"), gson.toJson(v))
    }

    test("drift pull approved for a chat of a limited user: pair (session:U, user)") {
        val repoTap = storedTap.copy(scriptPath = null, scriptStorage = "github", scriptRepoPath = "datris-taps/orders-feed.py", scriptCommitSha = "abc1234")
        val w = new TapScriptAuthorWorld
        w.put(repoTap)
        replayed("pa_pull_chat", chatActor(bob))(r => assert(CodeRepoAPIController.applyDriftPull(repoTap, "fff9999aaaa", r, w.tap, w.versioned)))
        assert(w.pair(repoTap.name) == ("session:bob", "user"), w.pair(repoTap.name).toString)
        assert(w.versionsOf(repoTap.name).last.createdBy == "session:bob")
    }

    // ================================================================ AI repoint (model stubbed)

    test("AI fix repoint approved for a key (model stubbed with fixed text): pair (K, key), createdBy K, approvedBy A") {
        val w = new TapScriptAuthorWorld
        w.put(storedTap)
        val fixedPath = "tap-scripts/orders-feed_f1x3d000.py"
        val fixedText = "def fetch():\n    return [{'a': 3}]"
        val scripts = mutable.Map(storedTap.scriptPath -> Script)
        val io = TapAPIController.TapAiIO(
            readTap = w.tap,
            readScript = t => scripts.get(t.scriptPath),
            write = t => { w.put(t); () },
            writeVersioned = w.versioned,
            secretType = _ => Some(Some(SecretNames.TapScopeTap)),
            secretOwner = _ => None,
            generate = (_, _, _, _, _) => throw new IllegalStateException("no model in this spec"),
            fix = (_, _, _, _, _, _, _) => {
                scripts(fixedPath) = fixedText
                TapFixResult(fixedText, jl("requests"), fixedPath)
            },
            review = (_, _, _, _, _, _, _) => throw new IllegalStateException("no model in this spec"),
            optimize = (_, _, _, _, _, _, _) => throw new IllegalStateException("no model in this spec")
        )
        val body = new java.util.HashMap[String, String]()
        body.put("tapName", storedTap.name)
        body.put("script", Script)
        body.put("diagnosis", "the endpoint moved")
        body.put("logs", "HTTP 301")
        body.put("error", "moved")
        body.put("oldScriptPath", storedTap.scriptPath)
        body.put("priorIterations", "[]")
        replayed("pa_fix", keyActor(k1)) { r =>
            val res = new TapAPIController().fixScriptWith(body, r, io)
            assert(res.getStatusCode.value == 200, res.getBody)
        }
        assert(w.tap(storedTap.name).scriptPath == fixedPath, w.tap(storedTap.name).toString)
        assert(w.pair(storedTap.name) == ("k1", "key"), w.pair(storedTap.name).toString)
        val v = w.versionsOf(storedTap.name).last
        assert(v.createdBy == "k1" && approvedByOf(v).contains("root"), gson.toJson(v))
    }

    // ================================================================ catalog import

    test("catalog import of a new tap approved for a key: owner K, pair (K, key), createdBy K, approvedBy A") {
        val w = new TapScriptAuthorWorld
        val files = mutable.Map(storedTap.scriptPath -> Script)
        val io = TapAPIController.TapSaveIO(
            readTap = w.tap,
            readPipeline = n => if (n == salesOrders.name) salesOrders else null,
            secretType = _ => None,
            scriptExists = t => t.scriptPath != null && files.contains(t.scriptPath),
            readScript = t => files.get(t.scriptPath),
            loadAll = () => (w.taps.synchronized(w.taps.values.toList), Seq(salesOrders)),
            writeVersioned = w.versioned,
            secretOwner = _ => None,
            repoPathPrefix = () => "datris-taps/"
        )
        val body = storedTap.copy(createdByKeyLabel = null, createdAt = null, scriptAuthor = null, scriptAuthorKind = null)
        replayed("pa_import", keyActor(k1)) { r =>
            val res = new TapAPIController().saveTapInternalWith(body, null, r, true, io)
            assert(res.isRight, res.left.toOption.map(e => e.getStatusCode + " " + e.getBody).toString)
        }
        val t = w.tap(storedTap.name)
        assert(t.createdByKeyLabel == "k1", "owner (unchanged by this story): " + t.createdByKeyLabel)
        assert(w.pair(storedTap.name) == ("k1", "key"), w.pair(storedTap.name).toString)
        val v = w.versionsOf(storedTap.name).last
        assert(v.createdBy == "k1" && approvedByOf(v).contains("root"), gson.toJson(v))
    }
}
