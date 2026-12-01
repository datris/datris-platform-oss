package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{APIKeyValidator, CatalogArchive, SecretNames, TapScriptResult}
import ai.datris.util.InMemoryUserDb.grants
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.google.gson.{Gson, JsonParser}
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory
import org.springframework.http.ResponseEntity

import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: Tap runs and owner access, report-only release
  * (plans/stories/tap-runs-hold-owner-scope.md), Design "Run-time lines" at
  * the controller sites, and the additive `lastRunUsedCallback` field.
  * Rules 5 and 6 are refusals since plans/stories/tap-runs-hold-owner-scope-enforced.md
  * (one WARN line and one denied audit row each); rule 1 is still a report.
  *
  * - Rule 5, at the save (`POST /tap`, driven through the real save core
  *   `saveTapInternalWith` with in-memory stores): a key whose loads are
  *   checked saves a tap whose target does not exist yet. Refused (404
  *   naming the pipeline), nothing written, one WARN line and one
  *   `tap/target-missing` audit row.
  * - Rule 1, at `POST /tap/test` and `POST /tap/run` after the run: when the
  *   caller is limited and the script used the callback, one WARN line and
  *   one audit row; nothing otherwise. `testTap` / `runTap` read Mongo and
  *   Vault before they answer, so the report is a companion seam they call.
  * - Rule 6, at `POST /tap/script` (`TapAPIController.scriptTargetRefusal`,
  *   before anything is stored): the target rule's answer, one WARN line and
  *   one `tap/script-target-refused` audit row.
  *
  * Pinned seams (do not exist at 4f38ae31; the implementation adds them):
  * {{{
  * object TapAPIController {
  *   // Called by testTap and runTap (every mode) right after TapRunner.run, before
  *   // the response is built. Never throws; never sets AuditLog.RecordedAttr (the
  *   // request's own audit entry is kept). Audit action "reads-narrowed" (name chosen here).
  *   def reportCallerReads(request: HttpServletRequest, tap: TapConfig, result: TapScriptResult): Unit
  *   // Called by storeScript after the existing checks, with the stored tap. Never throws.
  *   def reportScriptTarget(request: HttpServletRequest, tap: TapConfig, readPipeline: String => PipelineConfig): Unit
  * }
  * }}}
  * The rule-5 report is observed through the save core. One seam change is
  * needed for that, identical in production: `saveTapCore` must pass
  * `io.readPipeline` to `targetPipelineRefusal` on `POST /tap` (at 4f38ae31 it
  * uses the default `PipelineConfigIO.read`, so a load-checked caller's save
  * reaches Mongo even with a TapSaveIO given; the version restore already
  * passes `io.readPipeline`). `ProductionSaveIO.readPipeline` is that same read.
  */
class TapOwnerScopeReportSitesSpec extends AnyFunSuite with BeforeAndAfterEach {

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

    private def req(rk: ResolvedKey, uri: String = "/api/v1/tap"): (HttpServletRequest, mutable.Map[String, AnyRef]) =
        ScopeDenialFixtures.request(rk, "POST", uri)

    private val salesCaps = Seq(
        "pipeline:read:catalog=Sales",
        "pipeline:run:catalog=Sales",
        "tap:read:catalog=Sales",
        "tap:create:catalog=Sales",
        "tap:update:catalog=Sales",
        "tap:run:catalog=Sales"
    )
    private val salesKey = ScopeDenialFixtures.key("sales-agent", salesCaps: _*)
    private val fullKey = ResolvedKey(None, "root", Seq(Capability.FullAccess), isLegacyFullAccess = true)
    private val rita = APIKeyValidator.resolveFromSession(
        User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))
    )
    private val editor = APIKeyValidator.resolveFromSession(User("ed", "h", User.RoleEditor, null, null, null))

    // ---------------------------------------------------------------- stores

    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")
    private val financeLedger = PipelineConfig(name = "finance-ledger", catalog = "Finance", createdByKeyLabel = "session:ada")
    private val pipelineMap = Seq(salesOrders, financeLedger).map(p => p.name -> p).toMap
    private val readPipeline: String => PipelineConfig = n => pipelineMap.get(n).orNull

    private class Store(initial: Seq[TapConfig] = Nil) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.map(t => t.name -> t): _*)
        val writes: mutable.Buffer[TapConfig] = mutable.Buffer.empty
        val io: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
            readTap = n => taps.get(n).orNull,
            readPipeline = readPipeline,
            secretType = _ => None,
            scriptExists = t => t.scriptPath == "tap-scripts/" + t.name + "_1a2b3c4d.py",
            readScript = _ => Some("print('hello')"),
            loadAll = () => (taps.values.toSeq, pipelineMap.values.toSeq),
            writeVersioned = (t, _, _) => {
                writes += t
                taps(t.name) = t
                t
            }
        )
    }

    // Each tap's script is stored under its own name, as the tap script store writes it: since
    // plans/stories/tap-save-references-in-scope-enforced.md a limited key's new reference must
    // name the tap (rule 5), and these cases are about the target pipeline, not the reference.
    private def body(name: String, target: String) =
        TapConfig(name = name, description = "d", targetPipeline = target, catalog = "Sales", scriptPath = "tap-scripts/" + name + "_1a2b3c4d.py")

    private def withWarns[T](f: => T): (T, List[String]) = {
        val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[ch.qos.logback.classic.Logger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        rootLogger.addAppender(appender)
        try {
            val r = f
            (r, appender.list.asScala.toList.filter(_.getLevel == Level.WARN).map(_.getFormattedMessage))
        } finally rootLogger.detachAppender(appender)
    }

    private def save(rk: ResolvedKey, store: Store, b: TapConfig): (Either[ResponseEntity[String], TapConfig], List[String]) =
        withWarns(new TapAPIController().saveTapInternalWith(b, null, req(rk)._1, restored = false, store.io))

    private def comparable(t: TapConfig): TapConfig = t.copy(createdAt = null, updatedAt = null, createdByKeyLabel = null)

    // ================================================================ rule 5: save of a tap whose target does not exist

    test(
        "rule 5: a load-checked key saving a tap whose target does not exist is refused, with one WARN line and one denied row naming the tap and the pipeline"
    ) {
        val store = new Store()
        val (out, warns) = save(salesKey, store, body("early-tap", "not-created-yet"))
        assert(out.isLeft && out.left.get.getStatusCode.value == 404 && out.left.get.getBody.contains("not-created-yet"), out.toString)
        assert(store.writes.isEmpty)
        // the same body saved by a full-access key is written as before
        val fullStore = new Store()
        val (fullOut, fullWarns) = save(fullKey, fullStore, body("early-tap", "not-created-yet"))
        assert(fullOut.isRight && fullStore.writes.size == 1 && fullStore.writes.head.targetPipeline == "not-created-yet")
        // the record
        assert(warns.count(w => w.contains("early-tap") && w.contains("not-created-yet")) == 1, warns.mkString("\n"))
        val rows = rowsFor("early-tap")
        assert(rows.size == 1 && rows.head.action == "target-missing" && rows.head.outcome == "denied", rows.toString)
        assert(!fullWarns.exists(w => w.contains("early-tap") && w.contains("not-created-yet")), "a full-access key is never load-checked: " + fullWarns)
    }

    test("rule 5: no WARN line when the target exists in the key's scope") {
        val store = new Store()
        val (out, warns) = save(salesKey, store, body("sales-tap", "sales-orders"))
        assert(out.isRight && store.writes.size == 1)
        assert(!warns.exists(w => w.contains("sales-tap") && w.contains("sales-orders")), warns.mkString("\n"))
    }

    test("rule 5: an update of an existing early tap by the same key is refused; pointed at a pipeline in scope it is saved") {
        val existing = body("early-tap", "not-created-yet").copy(createdByKeyLabel = "sales-agent", createdAt = "2026-11-01", version = 3)
        val store = new Store(Seq(existing))
        val (out, _) = save(salesKey, store, body("early-tap", "not-created-yet").copy(description = "changed"))
        assert(out.isLeft && store.writes.isEmpty, out.toString)
        val (fixed, _) = save(salesKey, store, body("early-tap", "sales-orders").copy(description = "changed"))
        assert(fixed.isRight && store.writes.size == 1 && store.writes.head.targetPipeline == "sales-orders", fixed.toString)
    }

    test("unchanged: a restricted session's save of a tap whose target does not exist gets today's answer, nothing written") {
        val store = new Store()
        val (out, _) = save(rita, store, body("rita-early", "not-created-yet"))
        val today = TapAPIController.targetPipelineRefusal(req(rita)._1, body("rita-early", "not-created-yet"), readPipeline)
        assert(today.isDefined, "a restricted session's target must exist (v1.61.0)")
        assert(out.isLeft && out.left.get.getStatusCode == today.get.getStatusCode && out.left.get.getBody == today.get.getBody, out.toString)
        assert(store.writes.isEmpty)
    }

    // ================================================================ rule 1: test and manual run

    private def result(usedCallback: Boolean): TapScriptResult =
        TapScriptResult(
            staged = StagedPayload("/nonexistent/staged.ndjson", StagedFormat.NdJson, 1L, 10L, arraySource = true),
            recordCount = 1,
            error = null,
            logs = "SCRIPT-LOG-MARKER-55d0",
            usedCallback = usedCallback
        )

    private def tapOwnedBy(name: String, owner: String, target: String = "sales-orders") =
        TapConfig(name = name, description = "d", targetPipeline = target, catalog = "Sales", createdByKeyLabel = owner, secretName = "weather-api")

    private def rowsFor(name: String): List[AuditEntry] = audit.synchronized(audit.toList).filter(_.resourceName.contains(name))

    /** The refusal lines a held token keeps for one refused callback answer. */
    private def refusedLines(held: ai.datris.auth.TapRunTokens.HeldTo, route: String, status: Int, required: Option[(String, String)]): List[String] = {
        val t = ai.datris.auth.TapRunTokens.issue("rule-one", None, 60, held)
        ai.datris.auth.TapRunTokens.noteAnswer(t, "GET", route, status, required)
        ai.datris.auth.TapRunTokens.revokeWithRefusals(t)._2.map(_.line)
    }

    test("rule 1 (enforced): a read the caller's test token refuses gets one WARN line and one denied row naming the caller, every time") {
        for ((rk, name) <- Seq(rita -> "rita-reads-test", salesKey -> "key-reads-test")) {
            val held = ai.datris.auth.TapRunTokens.HeldTo(reads = Seq(rk), kinds = Map(rk.label -> "caller"))
            val lines = refusedLines(held, "/api/v1/pipeline/{name}", if (rk.restrictedSession) 404 else 403, Some("pipeline" -> "read"))
            assert(lines.size == 1 && lines.head.contains("the tap's caller") && lines.head.contains("/api/v1/pipeline/{name}"), lines.toString)
            val (r, attrs) = req(rk, "/api/v1/tap/test")
            for (_ <- 1 to 2) {
                val (_, warns) = withWarns(ai.datris.util.TapOwnerScopeReport.callbackRefused(tapOwnedBy(name, rk.label), "test", "manual", Some(rk), lines))
                assert(warns.count(_.contains(name)) == 1, warns.mkString("\n"))
            }
            val rows = rowsFor(name)
            assert(rows.size == 2, rows.toString)
            assert(rows.forall(e => e.category == "tap" && e.action == "reads-narrowed" && e.outcome == "denied" && e.actor.label == rk.label), rows.toString)
            assert(!attrs.contains(AuditLog.RecordedAttr), "the request's own audit entry is kept (no AuditLog.record)")
            val text = rows.head.toJson.toString
            assert(!text.contains("SCRIPT-LOG-MARKER-55d0") && !text.contains("weather-api") && !text.contains("finance"), "names only: " + text)
        }
    }

    test("rule 1: nothing is kept or recorded when the token is not held, or the answer is not a refusal") {
        assert(refusedLines(ai.datris.auth.TapRunTokens.HeldTo(), "/api/v1/pipeline/{name}", 403, Some("pipeline" -> "read")).isEmpty, "today's bundle")
        assert(refusedLines(ai.datris.auth.TapRunTokens.HeldTo(reads = Seq(editor, fullKey)), "/x", 403, None).isEmpty, "nobody narrows")
        assert(refusedLines(ai.datris.auth.TapRunTokens.HeldTo(reads = Seq(salesKey)), "/x", 404, None).isEmpty, "a key-held 404 is a plain not found")
        assert(refusedLines(ai.datris.auth.TapRunTokens.HeldTo(reads = Seq(salesKey)), "/x", 200, None).isEmpty)
        val (_, warns) = withWarns(ai.datris.util.TapOwnerScopeReport.callbackRefused(tapOwnedBy("quiet-run", null), "run", "manual", None, Nil))
        assert(rowsFor("quiet-run").isEmpty && !warns.exists(_.contains("quiet-run")))
    }

    test("rule 1: the refusal record never throws, whatever it is given") {
        ai.datris.util.TapOwnerScopeReport.callbackRefused(null, "test", "manual", Some(rita), List("x"))
        ai.datris.util.TapOwnerScopeReport.callbackRefused(tapOwnedBy("nulls", null), null, null, None, null)
        ai.datris.auth.TapRunTokens.noteAnswer(null, null, null, 403, None)
        AuditLog.sinkOverride = (_: AuditEntry) => throw new IllegalStateException("audit sink down")
        ai.datris.util.TapOwnerScopeReport.callbackRefused(tapOwnedBy("sink-down", "session:rita"), "run", "manual", Some(rita), List("x"))
    }

    // ================================================================ rule 6: script upload

    test("rule 6: a script upload to a tap whose stored target the caller may not load into is refused, with one WARN line and one denied row") {
        for ((rk, name) <- Seq(salesKey -> "key-finance-script", rita -> "rita-finance-script")) {
            val (out, warns) =
                withWarns(TapAPIController.scriptTargetRefusal(req(rk, "/api/v1/tap/script")._1, tapOwnedBy(name, rk.label, "finance-ledger"), readPipeline))
            assert(out.isDefined, name)
            assert(warns.count(w => w.contains(name) && w.contains("finance-ledger")) == 1, warns.mkString("\n"))
            assert(rowsFor(name).map(r => (r.action, r.outcome)) == List(("script-target-refused", "denied")), rowsFor(name).toString)
            // review round 1, finding 3: a stable machine field the tap editor keys its repair on
            val body = JsonParser.parseString(out.get.getBody).getAsJsonObject
            assert(body.has("code") && body.get("code").getAsString == TapAPIController.ScriptTargetRefusedCode, out.get.getBody)
            assert(body.has("error"), "the error text is kept: " + out.get.getBody)
        }
        // the save-time answer for the same target carries no such field
        val save = TapAPIController.targetPipelineRefusal(req(salesKey)._1, tapOwnedBy("key-finance-save", "sales-agent", "finance-ledger"), readPipeline).get
        assert(!JsonParser.parseString(save.getBody).getAsJsonObject.has("code"), save.getBody)
    }

    test("rule 6: not refused when the target is in the caller's scope, for full access, or with no target; a key's missing target is left to the save") {
        val cases = Seq(
            (salesKey, "sales-orders", "key-sales-script"),
            (rita, "sales-orders", "rita-sales-script"),
            (fullKey, "finance-ledger", "full-finance-script"),
            (editor, "finance-ledger", "editor-finance-script"),
            (salesKey, null, "key-none-script")
        )
        for ((rk, target, name) <- cases) {
            val (out, warns) =
                withWarns(TapAPIController.scriptTargetRefusal(req(rk, "/api/v1/tap/script")._1, tapOwnedBy(name, rk.label, target), readPipeline))
            assert(out.isEmpty && !warns.exists(_.contains(name)), name + ": " + warns)
        }
        // a key's missing target is the save's case (rule 5): the upload is not refused and records nothing
        val (early, earlyWarns) = withWarns(
            TapAPIController.scriptTargetRefusal(
                req(salesKey, "/api/v1/tap/script")._1,
                tapOwnedBy("key-early-script", "sales-agent", "not-created-yet"),
                readPipeline
            )
        )
        assert(early.isEmpty && !earlyWarns.exists(_.contains("key-early-script")) && rowsFor("key-early-script").isEmpty, earlyWarns.toString)
    }

    test("rule 6: a tap named like a catalog placeholder that has a script is judged like any tap; a genuine placeholder is not") {
        val named = ai.datris.util.CatalogOps.Placeholder.name("Sales")
        val scripted = tapOwnedBy(named, "sales-agent", "finance-ledger").copy(secretName = null, scriptPath = "tap-scripts/x_1a2b3c4d.py")
        assert(TapAPIController.scriptTargetRefusal(req(salesKey, "/api/v1/tap/script")._1, scripted, readPipeline).isDefined)
        val genuine = scripted.copy(scriptPath = null)
        assert(TapAPIController.scriptTargetRefusal(req(salesKey, "/api/v1/tap/script")._1, genuine, readPipeline).isEmpty)
    }

    test("rule 6: a null tap is not refused, and a failing pipeline read is an error, never a pass") {
        assert(TapAPIController.scriptTargetRefusal(req(salesKey)._1, null, readPipeline).isEmpty)
        intercept[IllegalStateException] {
            TapAPIController.scriptTargetRefusal(
                req(salesKey)._1,
                tapOwnedBy("read-fails", "sales-agent", "finance-ledger"),
                _ => throw new IllegalStateException("mongo down")
            )
        }
    }

    // ================================================================ the caller's rule on the run and save paths

    test("a run or save of a limited owner's tap by a caller who may load into the target is not refused; a key's missing target is") {
        // POST /tap/run and the save apply the caller's load rule (the feed rule at the run is the owner's)
        val ritaFinance = tapOwnedBy("rita-finance", "session:rita", "finance-ledger")
        for (rk <- Seq(fullKey, editor, null))
            assert(TapAPIController.targetPipelineRefusal(req(rk, "/api/v1/tap/run")._1, ritaFinance, readPipeline).isEmpty, String.valueOf(rk))
        // a key whose target does not exist yet is refused (rule 5)
        assert(TapAPIController.targetPipelineRefusal(req(salesKey)._1, tapOwnedBy("early", "sales-agent", "not-created-yet"), readPipeline).isDefined)
    }

    // ================================================================ the additive field

    /** `new Gson().toJson` of this tap on v1.61.0 (GET /tap serializes the stored TapConfig with Gson). */
    private val sample = TapConfig(
        name = "t",
        description = "d",
        targetPipeline = "p",
        catalog = "Sales",
        createdByKeyLabel = "session:rita",
        lastRunStatus = "success",
        lastRunRetrySafe = true,
        retryCount = 2
    )
    private val SampleJsonV1610 =
        """{"name":"t","description":"d","targetPipeline":"p","enabled":true,"tapType":"structured","lastRunStatus":"success",""" +
            """"lastRunRecordCount":0,"lastTestRunRecordCount":0,"catalog":"Sales","createdByKeyLabel":"session:rita","version":1,""" +
            """"lastRunRetrySafe":true,"retryCount":2}"""

    test("the existing fields of a tap serialize byte-identically; the new field is present beside them") {
        val o = JsonParser.parseString(new Gson().toJson(sample)).getAsJsonObject
        assert(o.has("lastRunUsedCallback") && !o.get("lastRunUsedCallback").getAsBoolean, o.toString)
        o.remove("lastRunUsedCallback")
        assert(o.toString == SampleJsonV1610, o.toString)
    }

    test("a tap stored before the upgrade (no lastRunUsedCallback) reads as false, and every other field reads as before") {
        val read = new Gson().fromJson(SampleJsonV1610, classOf[TapConfig])
        assert(!read.lastRunUsedCallback)
        assert(read.copy(lastRunUsedCallback = false) == sample.copy(lastRunUsedCallback = false))
    }

    test("a version restore keeps the live tap's lastRunUsedCallback, like the other run stamps") {
        val live = sample.copy(lastRunUsedCallback = true)
        val snap = sample.copy(description = "older", lastRunUsedCallback = false)
        assert(EntityVersionAPIController.tapRestoreCandidate("t", snap, live).lastRunUsedCallback)
        val liveQuiet = sample.copy(lastRunUsedCallback = false)
        assert(!EntityVersionAPIController.tapRestoreCandidate("t", snap.copy(lastRunUsedCallback = true), liveQuiet).lastRunUsedCallback)
    }

    test("a save keeps the stored lastRunUsedCallback whatever the body says; a new tap starts false") {
        // run-stamped like lastTestRunStatus: a client echoing an older copy neither sets nor clears it
        for (stored <- Seq(true, false)) {
            val existing = body("stamped-tap", "sales-orders").copy(createdByKeyLabel = "root", createdAt = "2026-11-01", lastRunUsedCallback = stored)
            val store = new Store(Seq(existing))
            val (out, _) = save(fullKey, store, body("stamped-tap", "sales-orders").copy(description = "changed", lastRunUsedCallback = !stored))
            assert(out.isRight && store.writes.size == 1, out.toString)
            assert(store.writes.head.lastRunUsedCallback == stored, "stored " + stored + ": " + store.writes.head)
        }
        val fresh = new Store()
        val (out, _) = save(fullKey, fresh, body("fresh-tap", "sales-orders").copy(lastRunUsedCallback = true))
        assert(out.isRight && !fresh.writes.head.lastRunUsedCallback, fresh.writes.toString)
    }

    test("a catalog export clears lastRunUsedCallback, like the other run stamps") {
        assert(!CatalogArchive.stripTapForExport(sample.copy(lastRunUsedCallback = true)).lastRunUsedCallback)
    }
}
