package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{CatalogOps, SecretNames, StoredScript, TapFixResult, TapGenerateResult, TapOptimizeResult, TapReferenceScan, TapReviewResult}
import com.google.gson.JsonParser
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

/** Review follow-ups of plans/stories/tap-placeholder-name-and-small-gaps.md:
  *  1. a path in the `pipelines` folder of ANY prefix (current or recorded
  *     earlier) is outside the tap script area, also when an earlier prefix
  *     is a parent of the current one or is "" / "/" (the repository root);
  *  2. a catalog restore refuses a real `__catalog__` tap before its script
  *     is stored (no orphan script, no repository commit);
  *  3. `/tap/fix`, `/tap/review` and `/tap/optimize` refuse a `__catalog__`
  *     name unless a real tap of that name is stored, before the model. */
class TapPlaceholderFollowupSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        DatrisEnvironment.init(env)
        ScopeDenialFixtures.install(env)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(savedValues)
    }

    // ================================================================ 1. pipelines folder of any prefix

    test("repoInAnyArea: an earlier prefix that is a parent of the current one does not admit the current prefix's pipelines folder") {
        assert(!TapReferenceRules.repoInAnyArea("taps/prod/pipelines/p1/t.py", "taps/prod/", Seq("taps/")))
        assert(!TapReferenceRules.repoInAnyArea("taps/prod/pipelines", "taps/prod/", Seq("taps/")))
        assert(!TapReferenceRules.repoInAnyArea("taps/pipelines/p1/t.py", "taps/prod/", Seq("taps/")))
        assert(TapReferenceRules.repoInAnyArea("taps/prod/t.py", "taps/prod/", Seq("taps/")))
        assert(TapReferenceRules.repoInAnyArea("taps/old.py", "taps/prod/", Seq("taps/")))
    }

    test("repoInAnyArea: an earlier prefix of \"\" or \"/\" is the repository root, minus every prefix's pipelines folder") {
        for (root <- Seq("", "/")) {
            assert(!TapReferenceRules.repoInAnyArea("datris/pipelines/p1/transform.py", "datris/", Seq(root)), root)
            assert(!TapReferenceRules.repoInAnyArea("pipelines/p1/transform.py", "datris/", Seq(root)), root)
            assert(TapReferenceRules.repoInAnyArea("anywhere/t.py", "datris/", Seq(root)), root)
            assert(TapReferenceRules.repoInAnyArea("datris/t.py", "datris/", Seq(root)), root)
        }
    }

    // Whole-branch review finding 6: a current prefix under the pipelines
    // folder of an earlier prefix still admits its own taps (v1.65.0 did).
    test("repoInAnyArea: a current prefix under an earlier prefix's pipelines folder still admits a tap at its own current path") {
        for (root <- Seq("", "/")) {
            assert(TapReferenceRules.repoInAnyArea("pipelines/taps/t.py", "pipelines/taps/", Seq(root)), root)
            // the current prefix's own pipelines folder stays outside
            assert(!TapReferenceRules.repoInAnyArea("pipelines/taps/pipelines/p1/t.py", "pipelines/taps/", Seq(root)), root)
            // the earlier prefix's pipelines folder outside the current prefix stays outside
            assert(!TapReferenceRules.repoInAnyArea("pipelines/p1/transform.py", "pipelines/taps/", Seq(root)), root)
            // a script elsewhere under the earlier root is still inside
            assert(TapReferenceRules.repoInAnyArea("anywhere/t.py", "pipelines/taps/", Seq(root)), root)
        }
        val t = repoTap("tp", "pipelines/taps/tp.py")
        val lk = TapReferenceRules.Lookups(() => Nil, _ => None, () => "pipelines/taps/", () => Seq(""))
        val fs = TapReferenceRules.judge(None, TapReferenceRules.Run, t, t, lk)
        assert(!fs.exists(_.rule == 6), fs.toString)
    }

    // Follow-up review of cc3c88e2, note 4: a path in an earlier prefix's
    // pipelines folder that lies in the current area is inside (as rules 3
    // and 5 judge it).
    test("repoInAnyArea: a path in an earlier prefix's pipelines folder that lies in the current area is inside") {
        assert(TapReferenceRules.repoInAnyArea("taps/pipelines/x.py", "", Seq("taps/")))
        assert(TapReferenceRules.repoInArea("taps/pipelines/x.py", ""), "rules 3 and 5 accept it too")
        assert(!TapReferenceRules.repoInAnyArea("pipelines/x.py", "", Seq("taps/")), "the current prefix's own pipelines folder stays outside")
    }

    // Follow-up review of cc3c88e2, note 3: ownRepo mirrors repoInAnyArea.
    test("ownRepo: the tap's file at the current prefix is its own even under an earlier prefix's pipelines folder") {
        assert(ai.datris.util.TapScriptOwnership.ownRepo("t", "pipelines/taps/t.py", Seq("pipelines/taps/", "")))
        assert(!ai.datris.util.TapScriptOwnership.ownRepo("t", "pipelines/t.py", Seq("pipelines/taps/", "")))
        // a tap name reaching into the current prefix's own pipelines folder still owns nothing there
        assert(!ai.datris.util.TapScriptOwnership.ownRepo("pipelines/x", "pipelines/taps/pipelines/x.py", Seq("pipelines/taps/", "")))
        assert(ai.datris.util.TapScriptOwnership.ownRepo("t", "old/t.py", Seq("pipelines/taps/", "old/")))
        assert(!ai.datris.util.TapScriptOwnership.ownRepo("t", "taps/prod/pipelines/t.py", Seq("taps/prod/", "taps/prod/pipelines/")))
    }

    // Follow-up review of 5d48eb7c, finding 1: a pipeline CodeGen script of an
    // earlier prefix never becomes a tap's own file, nor inside the tap area.
    test("ownRepo and repoInAnyArea: an earlier prefix's pipeline CodeGen script is never a tap's own nor in the tap script area") {
        import ai.datris.util.{ScriptPaths, TapScriptOwnership}
        assert(ScriptPaths.PipelineScriptFiles.toSet == Set("data-quality.py", "transformation.py"), ScriptPaths.PipelineScriptFiles.toString)
        for (file <- ScriptPaths.PipelineScriptFiles; root <- Seq("", "/")) {
            val name = file.stripSuffix(".py")
            assert(!TapScriptOwnership.ownRepo(name, "pipelines/taps/" + file, Seq("pipelines/taps/", root)), file + " " + root)
            assert(!TapReferenceRules.repoInAnyArea("pipelines/taps/" + file, "pipelines/taps/", Seq(root)), file + " " + root)
            // with no earlier prefix, a tap of that name at the current prefix is its own, as before
            assert(TapScriptOwnership.ownRepo(name, "taps/" + file, Seq("taps/")), file)
        }
        // other files under the current prefix stay the tap's own and inside
        assert(TapScriptOwnership.ownRepo("t", "pipelines/taps/t.py", Seq("pipelines/taps/", "")))
        assert(TapReferenceRules.repoInAnyArea("pipelines/taps/t.py", "pipelines/taps/", Seq("")))
        val t = repoTap("data-quality", "pipelines/taps/data-quality.py")
        val lk = TapReferenceRules.Lookups(() => Nil, _ => None, () => "pipelines/taps/", () => Seq(""))
        assert(TapReferenceRules.judge(None, TapReferenceRules.Run, t, t, lk).exists(_.rule == 6))
    }

    test("pin: with no earlier prefix repoInAnyArea is repoInArea") {
        for (p <- Seq("datris/t.py", "datris/pipelines/x.py", "elsewhere/t.py", "datris//t.py"))
            assert(TapReferenceRules.repoInAnyArea(p, "datris/", Nil) == TapReferenceRules.repoInArea(p, "datris/"), p)
    }

    private def repoTap(name: String, path: String): TapConfig =
        TapConfig(name = name, description = "d", targetPipeline = null, scriptStorage = "github", scriptRepoPath = path, scriptCommitSha = "c0ffee")

    test("rule 6 and the scan: a pipeline script under the current prefix stays outside when a parent prefix is recorded") {
        val t = repoTap("tp", "taps/prod/pipelines/p1/t.py")
        val lk = TapReferenceRules.Lookups(() => Nil, _ => None, () => "taps/prod/", () => Seq("taps/"))
        val fs = TapReferenceRules.judge(None, TapReferenceRules.Run, t, t, lk)
        assert(fs.exists(_.rule == 6), fs.toString)
        val r = TapReferenceScan.scan(List(t), _ => throw new IllegalStateException("no owner read"), _ => None, () => "taps/prod/", () => Seq("taps/"))
        assert(r.findings.exists(f => f.group == TapReferenceScan.OutsideArea && f.name == "tp"), r.toString)
        val ok = repoTap("ok", "taps/old.py")
        val r2 = TapReferenceScan.scan(List(ok), _ => throw new IllegalStateException("no owner read"), _ => None, () => "taps/prod/", () => Seq("taps/"))
        assert(!r2.findings.exists(_.group == TapReferenceScan.OutsideArea), r2.toString)
    }

    // ================================================================ 2. catalog restore

    private class Restore(script: Option[String], live: TapConfig) {
        val stores = new AtomicInteger(0)
        val saves = mutable.Buffer[TapConfig]()
        val warnings = mutable.Buffer[String]()
        def run(base: TapConfig, isHttp: Boolean = false): Unit =
            CatalogAPIController.restoreTap(
                base,
                isHttp,
                script,
                () => live,
                (_, _) => { stores.incrementAndGet(); StoredScript("minio", scriptPath = "tap-scripts/" + base.name + "_1a2b3c4d.py") },
                w => warnings += w,
                t => saves += t
            )
    }

    private val archivedReal = TapConfig(name = "__catalog__x", description = "d", targetPipeline = null, catalog = "Sales", enabled = false)

    test("restore: a real __catalog__ tap with no real tap of that name stored is refused before its script is stored") {
        for (live <- Seq(null, TapConfig(name = "__catalog__x", description = "Catalog placeholder", targetPipeline = null, catalog = "Sales"))) {
            val r = new Restore(Some("def fetch():\n    return []"), live)
            val e = intercept[DatrisException](r.run(archivedReal))
            assert(e.getMessage.contains("__catalog__") && e.getMessage.contains("reserved"), e.getMessage)
            assert(r.stores.get == 0, "no script stored")
            assert(r.saves.isEmpty)
        }
        // an HTTP tap or one with a secret is real without a script
        val http = new Restore(None, null)
        intercept[DatrisException](http.run(archivedReal.copy(scriptKind = "http", endpointUrl = "https://tap.example/run"), isHttp = true))
        assert(http.saves.isEmpty)
    }

    test("pin: a restore of a genuine placeholder, or over a stored real __catalog__ tap, goes ahead") {
        val placeholder = new Restore(None, null)
        placeholder.run(archivedReal.copy(description = "Catalog placeholder"))
        assert(placeholder.saves.size == 1)
        val overReal = new Restore(Some("def fetch():\n    return []"), archivedReal.copy(scriptPath = "tap-scripts/__catalog__x_00000000.py"))
        overReal.run(archivedReal)
        assert(overReal.stores.get == 1 && overReal.saves.size == 1)
        val ordinary = new Restore(Some("def fetch():\n    return []"), null)
        ordinary.run(archivedReal.copy(name = "orders-tap"))
        assert(ordinary.stores.get == 1 && ordinary.saves.size == 1)
    }

    // ================================================================ 3. fix, review, optimize

    private val realLegacy = TapConfig(
        name = "__catalog__legacy",
        description = "d",
        targetPipeline = null,
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        scriptPath = "tap-scripts/__catalog__legacy_1a2b3c4d.py"
    )
    private val placeholder = TapConfig(name = "__catalog__Sales", description = "Catalog placeholder", targetPipeline = null, catalog = "Sales")

    private class Ai(stored: Seq[TapConfig]) {
        val calls = new AtomicInteger(0)
        val writes = mutable.Buffer[TapConfig]()
        private val taps = stored.map(t => t.name -> t).toMap
        private val none = new java.util.ArrayList[String]()
        val io: TapAPIController.TapAiIO = TapAPIController.TapAiIO(
            readTap = n => taps.get(n).orNull,
            readScript = _ => Some("def fetch():\n    return []"),
            write = t => { writes += t; () },
            writeVersioned = (t, _, _) => { writes += t; t },
            secretType = _ => Some(Some(SecretNames.TapScopeTap)),
            secretOwner = _ => Some(Some("session:ada")),
            generate = (_, nm, _, _, _) => { calls.incrementAndGet(); TapGenerateResult("x", none, "tap-scripts/" + nm + "_9e9e9e9e.py") },
            fix = (nm, _, _, _, _, _, _) => { calls.incrementAndGet(); TapFixResult("x", none, "tap-scripts/" + nm + "_9e9e9e9e.py") },
            review = (nm, _, _, _, _, _, _) => {
                calls.incrementAndGet(); TapReviewResult("x", none, "tap-scripts/" + nm + "_9e9e9e9e.py", none, rewritten = false)
            },
            optimize = (nm, _, _, _, _, _, _) => {
                calls.incrementAndGet(); TapOptimizeResult("x", none, "tap-scripts/" + nm + "_9e9e9e9e.py", none)
            }
        )
    }

    private def call(route: String, name: String, ai: Ai): ResponseEntity[String] = {
        val r = ScopeDenialFixtures.request(null, "POST", "/api/v1/tap/" + route)._1
        val c = new TapAPIController()
        route match {
            case "fix" =>
                val b = new java.util.HashMap[String, String]()
                b.put("tapName", name); b.put("script", "def fetch():\n    return []"); b.put("diagnosis", "it failed")
                c.fixScriptWith(b, r, ai.io)
            case "review" =>
                val b = new java.util.HashMap[String, Object]()
                b.put("tapName", name); b.put("script", "def fetch():\n    return []")
                c.reviewScriptWith(b, r, ai.io)
            case "optimize" =>
                val b = new java.util.HashMap[String, Object]()
                b.put("tapName", name); b.put("script", "def fetch():\n    return []")
                c.optimizeScriptWith(b, r, ai.io)
        }
    }

    private def errorOf(r: ResponseEntity[String]): String =
        try JsonParser.parseString(r.getBody).getAsJsonObject.get("error").getAsString
        catch { case _: Exception => String.valueOf(r.getBody) }

    for (route <- Seq("fix", "review", "optimize")) {
        test(s"POST /tap/$route: a __catalog__ name with no stored real tap is 400 before the model; a stored placeholder is left as it is") {
            for (stored <- Seq(Nil, Seq(placeholder))) {
                val ai = new Ai(stored)
                val name = stored.headOption.map(_.name).getOrElse("__catalog__new")
                val r = call(route, name, ai)
                assert(r.getStatusCode.value == 400, route + ": " + r.getBody)
                val msg = errorOf(r)
                assert(msg.contains("__catalog__") && msg.contains("reserved") && msg.contains("placeholder"), msg)
                assert(ai.calls.get == 0, "no model call")
                assert(ai.writes.isEmpty, ai.writes.toString)
            }
        }

        test(s"pin: POST /tap/$route for a stored real __catalog__ tap passes the name rule and reaches the (stubbed) model") {
            val ai = new Ai(Seq(realLegacy))
            val r = call(route, realLegacy.name, ai)
            assert(!errorOf(r).contains("reserved"), r.getBody)
            assert(ai.calls.get == 1, route + ": " + r.getStatusCode + " " + r.getBody)
        }
    }
}
