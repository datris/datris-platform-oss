package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{APIKeyValidator, CodeStore, ScriptRef, SecretNames, StoredScript, TapCodeStore}
import ai.datris.util.InMemoryUserDb.grants
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.mutable

/** Story: A tap run reads and feeds only what the people behind the tap may
  * read and feed (enforcement), plans/stories/tap-runs-hold-owner-scope-enforced.md,
  * Part B, Acceptance bullets 9 and 10: R's rule 5 (save with a missing
  * target) and rule 6 (`POST /tap/script` against the stored target) turn
  * from report lines into refusals.
  *
  * Required behaviour:
  *  - Rule 5 (D5): an API key whose loads are checked
  *    ([[ai.datris.auth.CallerVisibility.loadChecked]]) cannot save a tap
  *    naming a target pipeline that is not stored; the refusal names the
  *    pipeline and nothing is written. `targetPipelineRefusal` no longer
  *    skips a missing target for such a key. An administrator's or a
  *    full-access key's save is accepted as before; a restricted session
  *    keeps today's answer.
  *  - Rule 6: a script upload for a stored tap whose stored target the
  *    caller may not load into is refused with the save-time target rule's
  *    answer ([[TapAPIController.targetPipelineRefusal]]) and stores no
  *    bytes; the same caller can still point that tap at a pipeline in its
  *    scope and save it (the repair path the story requires; which of its
  *    two options the wizard uses is Step 1's choice and is not pinned).
  *
  * Driven through the real save core (`saveTapInternalWith`) and the real
  * script upload (`storeScriptWith`) over in-memory stores. Uses only seams
  * that exist at 24ce3e09.
  */
class TapOwnerScopeSaveAndScriptSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _
    private var savedScope: Option[String] = None
    private val audit = mutable.ArrayBuffer[AuditEntry]()

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        DatrisEnvironment.init(env)
        ScopeDenialFixtures.install(env)
        savedScope = sys.props.get(SecretNames.TapScopeProperty)
        sys.props(SecretNames.TapScopeProperty) = "tap"
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => audit.synchronized { audit += e; () }
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(savedValues)
        savedScope match {
            case Some(v) => sys.props(SecretNames.TapScopeProperty) = v
            case None => sys.props -= SecretNames.TapScopeProperty
        }
    }

    // ---------------------------------------------------------------- identities

    private def req(rk: ResolvedKey, uri: String = "/api/v1/tap"): HttpServletRequest = ScopeDenialFixtures.request(rk, "POST", uri)._1

    private val salesKey = ScopeDenialFixtures.key(
        "sales-agent",
        "pipeline:read:catalog=Sales",
        "pipeline:run:catalog=Sales",
        "tap:read:catalog=Sales",
        "tap:create:catalog=Sales",
        "tap:update:catalog=Sales",
        "tap:run:catalog=Sales"
    )
    private val fullKey = ResolvedKey(None, "root", Seq(Capability.FullAccess), isLegacyFullAccess = true)
    private val admin = APIKeyValidator.resolveFromSession(User("ada", "h", User.RoleAdmin, null, null, null))
    private val rita = APIKeyValidator.resolveFromSession(
        User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))
    )

    // ---------------------------------------------------------------- stores

    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")
    private val financeLedger = PipelineConfig(name = "finance-ledger", catalog = "Finance", createdByKeyLabel = "session:ada")
    private val pipelineMap = Seq(salesOrders, financeLedger).map(p => p.name -> p).toMap
    private val readPipeline: String => PipelineConfig = n => pipelineMap.get(n).orNull

    private def scriptKey(name: String) = "tap-scripts/" + name + "_1a2b3c4d.py"

    private class SaveStore(initial: Seq[TapConfig] = Nil) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.map(t => t.name -> t): _*)
        val writes: mutable.Buffer[TapConfig] = mutable.Buffer.empty
        val io: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
            readTap = n => taps.get(n).orNull,
            readPipeline = readPipeline,
            secretType = _ => None,
            scriptExists = t => t.scriptPath == scriptKey(t.name),
            readScript = _ => Some("def fetch():\n    return []"),
            loadAll = () => (taps.values.toSeq, pipelineMap.values.toSeq),
            writeVersioned = (t, _, _) => { writes += t; taps(t.name) = t; t },
            secretOwner = _ => None,
            repoPathPrefix = () => ""
        )
    }

    private def body(name: String, target: String) =
        TapConfig(name = name, description = "d", targetPipeline = target, catalog = "Sales", scriptPath = scriptKey(name))

    private def save(rk: ResolvedKey, store: SaveStore, b: TapConfig): Either[ResponseEntity[String], TapConfig] =
        new TapAPIController().saveTapInternalWith(b, null, req(rk), restored = false, store.io)

    // ================================================================ rule 5: save of a tap whose target does not exist

    test("a load-checked key's save of a tap naming a pipeline that does not exist is refused with a message naming the pipeline; nothing is written") {
        val store = new SaveStore()
        val out = save(salesKey, store, body("early-tap", "not-created-yet"))
        assert(out.isLeft, "refused: " + out)
        val refusal = out.left.get
        assert(refusal.getStatusCode.is4xxClientError, refusal.toString)
        assert(refusal.getBody.contains("not-created-yet"), "names the pipeline: " + refusal.getBody)
        assert(store.writes.isEmpty, "nothing written: " + store.writes)
    }

    test("the same refusal applies to an update of an existing early tap by that key") {
        val existing = body("early-tap", "not-created-yet").copy(createdByKeyLabel = "sales-agent", createdAt = "2026-11-01", version = 3)
        val store = new SaveStore(Seq(existing))
        val out = save(salesKey, store, body("early-tap", "not-created-yet").copy(description = "changed"))
        assert(out.isLeft && out.left.get.getBody.contains("not-created-yet"), out.toString)
        assert(store.writes.isEmpty)
    }

    test("targetPipelineRefusal no longer skips a missing target for a load-checked key") {
        val r = TapAPIController.targetPipelineRefusal(req(salesKey), body("early", "not-created-yet"), readPipeline)
        assert(r.isDefined, "a missing target is refused for a key whose loads are checked")
        assert(r.get.getBody.contains("not-created-yet"), r.get.getBody)
    }

    test("pin: an administrator's and a full-access key's save of a tap whose target does not exist is accepted as before") {
        for (rk <- Seq(admin, fullKey)) {
            val store = new SaveStore()
            val out = save(rk, store, body("admin-early", "not-created-yet"))
            assert(out.isRight, rk.label + ": " + out.left.toOption.map(_.getBody))
            assert(store.writes.size == 1)
            assert(TapAPIController.targetPipelineRefusal(req(rk), body("admin-early", "not-created-yet"), readPipeline).isEmpty)
        }
    }

    test("pin: a load-checked key's save naming a stored pipeline in its scope is accepted") {
        val store = new SaveStore()
        assert(save(salesKey, store, body("sales-tap", "sales-orders")).isRight)
        assert(store.writes.size == 1)
    }

    test("pin: a restricted session's save of a tap whose target does not exist keeps today's answer") {
        val store = new SaveStore()
        val out = save(rita, store, body("rita-early", "not-created-yet"))
        val today = TapAPIController.targetPipelineRefusal(req(rita), body("rita-early", "not-created-yet"), readPipeline)
        assert(today.isDefined)
        assert(out.isLeft && out.left.get.getStatusCode == today.get.getStatusCode && out.left.get.getBody == today.get.getBody, out.toString)
        assert(store.writes.isEmpty)
    }

    // ================================================================ rule 6: script upload against the stored target

    /** A built-in script store over a map of files; every write is recorded. */
    private class FakeStore extends CodeStore {
        val storage: String = "minio"
        val files: mutable.Map[String, String] = mutable.LinkedHashMap.empty
        val writes: mutable.Buffer[(String, String)] = mutable.Buffer.empty
        override def readScript(ref: ScriptRef): Option[String] = Option(ref).flatMap(r => Option(r.scriptPath)).flatMap(files.get)
        override def storeScript(name: String, script: String, prior: ScriptRef, actor: String): StoredScript = {
            val key = "tap-scripts/" + name + "_" + "%08x".format(writes.size + 100) + ".py"
            files(key) = script
            writes += (name -> key)
            StoredScript("minio", scriptPath = key)
        }
        override def deleteScript(ref: ScriptRef): Unit = ()
        override def scriptExists(ref: ScriptRef): Boolean = readScript(ref).isDefined
    }

    private class UploadWorld(initial: Seq[TapConfig]) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.map(t => t.name -> t): _*)
        val builtIn = new FakeStore
        val tapWrites: mutable.Buffer[TapConfig] = mutable.Buffer.empty
        initial.foreach(t => Option(t.scriptPath).foreach(p => builtIn.files(p) = "def fetch():\n    return []"))
        private val adapter: TapCodeStore = new TapCodeStore { protected val underlying: CodeStore = builtIn }
        val io: TapAPIController.TapScriptUploadIO = TapAPIController.TapScriptUploadIO(
            readTap = n => taps.get(n).orNull,
            allTaps = () => taps.values.toSeq,
            repoConfig = () => None,
            storeFor = (_, _) => adapter,
            write = t => { tapWrites += t; taps(t.name) = t },
            writeVersioned = (t, _, _) => { tapWrites += t; taps(t.name) = t; t },
            loadAll = () => (taps.values.toSeq, pipelineMap.values.toSeq),
            readPipeline = readPipeline
        )
    }

    /** A stored, unscheduled built-in tap in Sales (so the test-before-cron gate does not apply). */
    private def storedTap(name: String, target: String, owner: String = "sales-agent") =
        TapConfig(name = name, description = "d", targetPipeline = target, catalog = "Sales", createdByKeyLabel = owner, scriptPath = scriptKey(name))

    private def upload(rk: ResolvedKey, w: UploadWorld, name: String): ResponseEntity[String] = {
        val b = new java.util.HashMap[String, String]()
        b.put("tapName", name)
        b.put("script", "def fetch():\n    return [1]")
        new TapAPIController().storeScriptWith(b, req(rk, "/api/v1/tap/script"), w.io)
    }

    test("a script upload to a tap whose stored target is outside the caller's load scope is refused and stores no bytes") {
        for ((rk, name) <- Seq(salesKey -> "key-finance-tap", rita -> "rita-finance-tap")) {
            val t = storedTap(name, "finance-ledger", rk.label)
            val w = new UploadWorld(Seq(t))
            val out = upload(rk, w, name)
            val expected = TapAPIController.targetPipelineRefusal(req(rk, "/api/v1/tap/script"), t, readPipeline)
            assert(expected.isDefined, rk.label + ": the save-time target rule refuses this target")
            withClue(rk.label + ": ") {
                assert(out.getStatusCode == expected.get.getStatusCode, out.toString)
                assert(w.builtIn.writes.isEmpty, "no bytes stored: " + w.builtIn.writes)
                assert(w.tapWrites.isEmpty, "the tap is not repointed: " + w.tapWrites)
            }
        }
    }

    test("after the refused upload, the same caller can point that tap at a pipeline in scope and save it, then upload") {
        val t = storedTap("key-finance-tap", "finance-ledger")
        val w = new UploadWorld(Seq(t))
        assert(upload(salesKey, w, t.name).getStatusCode.value != 200)
        val store = new SaveStore(Seq(t.copy(createdAt = "2026-11-01", version = 2)))
        val saved = save(salesKey, store, t.copy(targetPipeline = "sales-orders", createdByKeyLabel = null))
        assert(saved.isRight, "the repair save is accepted: " + saved.left.toOption.map(_.getBody))
        assert(store.writes.size == 1 && store.writes.head.targetPipeline == "sales-orders")
        val repaired = new UploadWorld(Seq(store.writes.head))
        val again = upload(salesKey, repaired, t.name)
        assert(again.getStatusCode.value == 200, again.getBody)
        assert(repaired.builtIn.writes.size == 1)
    }

    test("pin: a script upload to a tap whose stored target is in the caller's scope, or by an administrator, is stored as before") {
        val inScope = new UploadWorld(Seq(storedTap("key-sales-tap", "sales-orders")))
        val a = upload(salesKey, inScope, "key-sales-tap")
        assert(a.getStatusCode.value == 200 && inScope.builtIn.writes.size == 1, a.getBody)
        for (rk <- Seq(admin, fullKey)) {
            val w = new UploadWorld(Seq(storedTap("finance-by-admin", "finance-ledger", "session:ada")))
            val out = upload(rk, w, "finance-by-admin")
            assert(out.getStatusCode.value == 200 && w.builtIn.writes.size == 1, rk.label + ": " + out.getBody)
        }
    }

    test("pin: a script upload to a tap with no target, or under a new name, is not refused by the target rule") {
        val noTarget = new UploadWorld(Seq(storedTap("key-no-target", null)))
        assert(upload(salesKey, noTarget, "key-no-target").getStatusCode.value == 200)
        val fresh = new UploadWorld(Nil)
        assert(upload(salesKey, fresh, "brand-new-tap").getStatusCode.value == 200)
    }
}
