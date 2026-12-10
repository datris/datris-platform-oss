package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.auth.TapPrincipal.Resolved
import ai.datris.model._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Files, Path}
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: Repository tap scripts outside the tap script area: scheduled runs
  * stop (plans/stories/tap-repository-script-guard-enforced.md), owner
  * ruling 2026-12-08 (D1 a: the guard sits on the RUN, `TapRunner.run`
  * refuses before the script is read; D2: a scratch rehearsal is refused only
  * when it would read the stored script; D5: the error names the prefix).
  *
  * A run of a tap whose script is stored in the enabled code repository
  * outside the tap script area (under neither the current nor a recorded
  * earlier prefix, or in a `pipelines/` folder;
  * `TapReferenceRules.repoInAnyArea`, unchanged) fails before its script is
  * read: stored failure, not retry-safe, a run-log row, the result flagged
  * `scriptOutsideArea` (typed, never matched from error text), so the
  * scheduler asks no AI fix and opens no incident.
  *
  * The runs here go through the real `TapRunner.run` over fake Effects
  * ([[TapRepositoryGuardReflect.effects]], a proxy so `enabledRepo` can be
  * answered before the trait declares it). A run the guard lets through is
  * stopped at the next step, who the callback reads are held to
  * (`resolveScriptAuthor` throws [[PastGuard]]), so no spec reaches the live
  * script store, the configuration store or a model; a failure carrying
  * [[PastGuard]] means "not refused by the guard". Seams this story adds:
  * `Effects.enabledRepo`, `TapRunner.scriptAreaRefusal`,
  * `TapScriptResult.scriptOutsideArea` (see [[TapRepositoryGuardReflect]]).
  */
class TapRepositoryScriptGuardRunSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val root: Path = Files.createTempDirectory("tap-repo-guard-run-spec")

    private val env: DatrisEnvironment = ScopeDenialFixtures
        .auditEnv()
        .copy(
            tempDir = root.toString,
            pipelineTableName = "test-pipeline",
            tapTableName = "test-tap",
            tapLogTableName = "test-tap-log",
            cronRetryEnabled = true,
            cronRetryCap = 3,
            cronRetryBackoffMinutes = "0"
        )

    private val audit = mutable.ArrayBuffer[AuditEntry]()
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(env)
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => audit.synchronized { audit += e; () }
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(savedValues)
    }

    private val R = TapRepositoryGuardReflect

    private val admin: ResolvedKey = APIKeyValidator.resolveFromSession(User("ada", "h", User.RoleAdmin, null, null, null))
    private val target = PipelineConfig(name = "ledger", catalog = "Sales", createdByKeyLabel = "session:ada")

    /** The message a run the guard let through fails with (the step after the guard). */
    private val PastGuard = "past-the-script-area-guard"

    private def cfg(prefix: String, earlier: String*): CodeRepoConfig =
        CodeRepoConfig(
            repo = "acme/scripts",
            authSecretName = "repo-token",
            enabled = true,
            pathPrefix = prefix,
            earlierPathPrefixes = new java.util.ArrayList[String](earlier.asJava)
        )

    /** Current `datris-taps/`, earlier `old-taps/`. */
    private val Repo = cfg("datris-taps/", "old-taps/")

    private def uniq(p: String): String = p + "-" + System.nanoTime()

    private def repoTap(name: String, path: String): TapConfig = TapConfig(
        name = name,
        description = "d",
        targetPipeline = target.name,
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        cronExpression = "0 0 0 1 1 ?",
        scriptStorage = "github",
        scriptRepoPath = path,
        scriptCommitSha = "abc1234def",
        source = "source.example",
        lastRunStatus = "success",
        lastRunTime = "2026-12-01 09:00:00 UTC"
    )

    /** Fake effects. `repo` answers `enabledRepo` (may throw); `probe` makes
      * the step after the guard throw [[PastGuard]]. */
    private class World(repo: () => Option[CodeRepoConfig], probe: Boolean = true) {
        val tapWrites = mutable.ArrayBuffer[TapConfig]()
        val runLogs = mutable.ArrayBuffer[TapRunLog]()
        val repoReads = new AtomicInteger(0)
        val authorReads = new AtomicInteger(0)
        val executions = mutable.ArrayBuffer[String]()
        val effects: TapRunner.Effects = R.effects { (name, a) =>
            name match {
                case "writeTap" => synchronized { tapWrites += a(0).asInstanceOf[TapConfig] }; Some(null)
                case "readState" => Some(null)
                case "commitState" => Some(null)
                case "writeRunLog" => synchronized { runLogs += a(0).asInstanceOf[TapRunLog] }; Some(null)
                case "readPipeline" => Some(if (a(0) == target.name) target else null)
                case "submit" => Some("pt-1")
                case "resolveOwner" => Some(Resolved(admin))
                case "resolveLastEditor" => Some(Nil)
                case "resolveScriptAuthor" =>
                    authorReads.incrementAndGet()
                    if (probe) throw new IllegalStateException(PastGuard) else Some(Nil)
                case "enabledRepo" =>
                    repoReads.incrementAndGet()
                    Some(repo())
                case _ => None
            }
        }
    }

    /** Run `t` through TapRunner over `w`; the sidecar seam records what it would execute. */
    private def runIn(w: World, t: TapConfig, mode: String = "run", trigger: String = "cron", scriptOverride: String = null): TapScriptResult = {
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        TapRunner.effects = w.effects
        TapScriptRunner.executeOverride = (_: TapConfig, script: String, _: String) => {
            w.executions.synchronized { w.executions += script }
            TapScriptResult(null, 0, "candidate ran")
        }
        try TapRunner.run(t, mode = mode, trigger = trigger, scriptOverride = scriptOverride)
        finally {
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
        }
    }

    /** The flag, or false while the field does not exist yet (pins only). */
    private def flaggedOrFalse(r: TapScriptResult): Boolean =
        R.missing.forall(!_.startsWith("TapScriptResult")) && R.scriptOutsideArea(r)

    private def refusalHead(t: TapConfig): String =
        "Tap '" + t.name + "' was not run: its script '" + t.scriptRepoPath + "' in the code repository is outside the tap script area"

    /** `onlyMove` (review follow-up 1): a path in a pipelines/ folder, or an
      * earlier prefix's pipeline CodeGen script, which no recorded prefix
      * brings inside the area, is offered the storage move only. */
    private def assertRefusalText(err: String, t: TapConfig, prefix: String, onlyMove: Boolean = false): Unit = {
        assert(err != null, "no error")
        assert(err.startsWith(refusalHead(t)), err)
        val first500 = err.take(500)
        assert(first500.contains(t.name) && first500.contains(t.scriptRepoPath), "tap and path within the audit row's 500 characters: " + err)
        assert(first500.contains("path prefix '" + prefix + "'"), "names the path prefix (D5): " + err)
        assert(err.contains("built-in storage and back"), "remedy 1, the storage move: " + err)
        if (onlyMove) {
            assert(!err.contains("earlierPathPrefixes"), "a pipelines/ folder path is not offered the earlier-prefix remedy: " + err)
            assert(err.contains("pipelines/ folder is never inside the area"), "says why only the move helps: " + err)
        } else assert(err.contains("earlierPathPrefixes"), "remedy 2, record the earlier prefix: " + err)
        assert(!TapOwnerScopeReport.isFeedRefusal(t.name, err), "not matched by the feed-refusal text test: " + err)
        assert(!err.contains(PastGuard), err)
    }

    /** Refused cases: (configuration, path, only the storage move is offered). */
    private val PipelineFile: String = ScriptPaths.PipelineScriptFiles.head
    private val refusedCases: Seq[(String, CodeRepoConfig, String, Boolean)] = Seq(
        ("outside every prefix", Repo, "elsewhere/x.py", false),
        ("in the current prefix's pipelines/ folder", Repo, "datris-taps/pipelines/orders/x.py", true),
        ("in an earlier prefix's pipelines/ folder", Repo, "old-taps/pipelines/orders/x.py", true),
        ("a pipeline CodeGen script of an earlier prefix, current prefix empty", cfg("", "taps/"), "taps/pipelines/orders/" + PipelineFile, true),
        ("in pipelines/ with no prefix configured", cfg(""), "pipelines/orders/x.py", true),
        // review follow-up 1: recording the pipelines/ folder itself as an earlier prefix does not bring it inside
        ("in the current pipelines/ folder with that folder recorded as an earlier prefix", cfg("taps/", "taps/pipelines/"), "taps/pipelines/x.py", true)
    )

    // ================================================================ Acceptance 1: a cron run outside the area is refused

    for ((what, c, path, onlyMove) <- refusedCases) {
        test("a cron run of a repository tap " + what + " is refused: flagged, failure, not retry-safe, cron, one run-log row, nothing read or run") {
            val w = new World(() => Some(c))
            val t = repoTap(uniq("outside"), path)
            val r = runIn(w, t)
            assert(R.scriptOutsideArea(r), "the result carries the typed flag: " + r)
            val prefix = ai.datris.api.TapReferenceRules.normalizePrefix(c.pathPrefix)
            assertRefusalText(r.error, t, prefix, onlyMove)
            assert(r.recordCount == 0 && r.staged == null, r.toString)
            val stamped = w.tapWrites.last
            assert(stamped.lastRunStatus == "failure", stamped.toString)
            assert(!stamped.lastRunRetrySafe, "a retry hits the same wall: not retry-safe")
            assert(stamped.lastRunTrigger == "cron" && stamped.lastRunRecordCount == 0, stamped.toString)
            assert(stamped.lastRunError == r.error, stamped.lastRunError)
            assert(stamped.lastRunInstance == null, "the running mark is cleared")
            assert(w.runLogs.size == 1, w.runLogs.toString)
            assert(w.runLogs.head.status == "failure" && w.runLogs.head.error == r.error && w.runLogs.head.mode == "run", w.runLogs.head.toString)
            assert(w.executions.isEmpty, "the script executor is never called")
            assert(w.authorReads.get == 0, "refused before who the run is held to is read, so before the script is read")
            assert(w.repoReads.get == 1, "the enabled configuration is read once: " + w.repoReads.get)
        }
    }

    test("a manual run reaching TapRunner outside the area is refused the same way and keeps its trigger") {
        val w = new World(() => Some(Repo))
        val t = repoTap(uniq("manual-outside"), "elsewhere/y.py")
        val r = runIn(w, t, trigger = "manual")
        assert(R.scriptOutsideArea(r), r.toString)
        assert(w.tapWrites.last.lastRunTrigger == "manual" && !w.tapWrites.last.lastRunRetrySafe, w.tapWrites.last.toString)
    }

    test("review follow-up 1: the two message variants, exactly") {
        val outside = repoTap("variant-a", "elsewhere/x.py")
        assert(
            R.scriptAreaRefusal(outside, () => Some(Repo)).contains(
                "Tap 'variant-a' was not run: its script 'elsewhere/x.py' in the code repository is outside the tap script area (path prefix " +
                    "'datris-taps/' or a recorded earlier prefix, not in a pipelines/ folder). Move the tap's script to built-in storage and back, " +
                    "which stores it at the tap's own path under the current path prefix, or record the prefix it sits under in the code " +
                    "repository's earlierPathPrefixes."
            )
        )
        val inPipelines = repoTap("variant-b", "datris-taps/pipelines/x.py")
        assert(
            R.scriptAreaRefusal(inPipelines, () => Some(Repo)).contains(
                "Tap 'variant-b' was not run: its script 'datris-taps/pipelines/x.py' in the code repository is outside the tap script area " +
                    "(path prefix 'datris-taps/' or a recorded earlier prefix, not in a pipelines/ folder). A script in a pipelines/ folder is " +
                    "never inside the area, so recording a prefix does not help: move the tap's script to built-in storage and back, which " +
                    "stores it at the tap's own path under the current path prefix."
            )
        )
    }

    // ================================================================ Acceptance 2: the scheduler

    private def withScheduler[T](w: World)(body: AtomicInteger => T): T = {
        val savedRunner = TapScheduler.cronRunner
        val savedFresh = TapScheduler.freshTap
        val savedFix = TapScheduler.fixSuggester
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        val asked = new AtomicInteger(0)
        TapRunner.effects = w.effects
        TapScriptRunner.executeOverride = (_: TapConfig, s: String, _: String) => { w.executions += s; TapScriptResult(null, 0, "ran") }
        TapScheduler.cronRunner = t => TapRunner.run(t, mode = "run", trigger = "cron", actingAs = None)
        TapScheduler.freshTap = _ => null
        TapScheduler.fixSuggester = _ => { asked.incrementAndGet(); () }
        try body(asked)
        finally {
            TapScheduler.cronRunner = savedRunner
            TapScheduler.freshTap = savedFresh
            TapScheduler.fixSuggester = savedFix
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
        }
    }

    test("settleCronRun: a refused run asks no fix suggester (no model call, no incident)") {
        val w = new World(() => Some(Repo))
        withScheduler(w) { asked =>
            TapScheduler.settleCronRun(repoTap(uniq("settle-outside"), "elsewhere/x.py"))
            assert(asked.get == 0, "no fix suggestion and no incident for a run refused by the script area guard")
        }
    }

    test("pin (passes today and after): settleCronRun still asks a fix suggestion for a failed run of any other kind") {
        val savedRunner = TapScheduler.cronRunner
        val savedFresh = TapScheduler.freshTap
        val savedFix = TapScheduler.fixSuggester
        val asked = new AtomicInteger(0)
        TapScheduler.freshTap = _ => null
        TapScheduler.fixSuggester = _ => { asked.incrementAndGet(); () }
        try {
            TapScheduler.cronRunner = _ => TapScriptResult(null, 0, "Traceback: boom")
            TapScheduler.settleCronRun(repoTap(uniq("settle-other"), "datris-taps/x.py"))
            assert(asked.get == 1)
            TapScheduler.cronRunner = _ => throw new IllegalStateException("thrown")
            TapScheduler.settleCronRun(repoTap(uniq("settle-thrown"), "datris-taps/x.py"))
            assert(asked.get == 2)
        } finally {
            TapScheduler.cronRunner = savedRunner
            TapScheduler.freshTap = savedFresh
            TapScheduler.fixSuggester = savedFix
        }
    }

    test("pin (passes today and after): a run that passed the guard and failed is still handed to the fix suggestion") {
        val w = new World(() => Some(Repo))
        withScheduler(w) { asked =>
            TapScheduler.settleCronRun(repoTap(uniq("settle-inside"), "datris-taps/inside.py"))
            assert(asked.get == 1, "an in-area run that fails (here at the step after the guard) is handed on as before")
        }
    }

    test("the tap/run audit row of a refused cron run has outcome failure and its message starts with the refusal sentence") {
        val w = new World(() => Some(Repo))
        val t = repoTap(uniq("audit-outside"), "elsewhere/audited.py")
        withScheduler(w)(_ => TapScheduler.cronRunAudited(t))
        val rows = audit.synchronized(audit.toList).filter(e => e.action == "run" && e.resourceName.contains(t.name))
        assert(rows.size == 1, rows.toString)
        assert(rows.head.outcome == "failure", rows.head.toString)
        val msg = rows.head.errorMessage.getOrElse(fail("no error message: " + rows.head))
        assert(msg.startsWith(refusalHead(t)), msg)
        assert(msg.contains("path prefix 'datris-taps/'"), "the prefix survives the 500-character cut: " + msg)
    }

    test("shouldRetry is false on the next tick for a refused run (no retry)") {
        val w = new World(() => Some(Repo))
        val stamped = { runIn(w, repoTap(uniq("no-retry"), "elsewhere/x.py")); w.tapWrites.last }
        val fired = mutable.ArrayBuffer[String]()
        TapScheduler.fireOverride = (t: TapConfig) => fired.synchronized { fired += t.name; () }
        try TapScheduler.checkSchedules(Seq(stamped), new Date())
        finally TapScheduler.fireOverride = null
        assert(fired.isEmpty, "a refused run is not retried: " + fired + " (stamped retry-safe = " + stamped.lastRunRetrySafe + ")")
    }

    test("pin (passes today and after): the same tap stamped retry-safe would be retried on the next tick (the check above is not vacuous)") {
        val t = repoTap(uniq("retry-pin"), "elsewhere/x.py")
        val sdf = new java.text.SimpleDateFormat(env.dateFormat)
        sdf.setTimeZone(java.util.TimeZone.getTimeZone(env.dateTimezone))
        val failed =
            t.copy(lastRunStatus = "failure", lastRunTrigger = "cron", lastRunRetrySafe = true, retryCount = 0, lastRunTime = sdf.format(new Date()))
        val fired = mutable.ArrayBuffer[String]()
        TapScheduler.fireOverride = (x: TapConfig) => fired.synchronized { fired += x.name; () }
        try TapScheduler.checkSchedules(Seq(failed), new Date())
        finally TapScheduler.fireOverride = null
        assert(fired.toList == List(t.name), fired.toString)
    }

    // ================================================================ Acceptance 3: inside the area, and taps never judged

    private val insideCases: Seq[(String, CodeRepoConfig, String)] = Seq(
        ("under the current prefix", Repo, "datris-taps/sales.py"),
        ("under a recorded earlier prefix", Repo, "old-taps/sales.py"),
        ("anywhere outside pipelines/ with no prefix configured", cfg(""), "anywhere/sales.py"),
        ("in a pipelines/ folder of an earlier prefix but inside the current \"\" area (v1.66.0 rule)", cfg("", "taps/"), "taps/pipelines/x.py")
    )

    for ((what, c, path) <- insideCases) {
        test("pin (passes today and after): a repository tap " + what + " is not refused by the guard") {
            val w = new World(() => Some(c))
            val t = repoTap(uniq("inside"), path)
            val r = runIn(w, t)
            assert(r.error != null && r.error.contains(PastGuard), "the run went past the guard: " + r.error)
            assert(!flaggedOrFalse(r), r.toString)
            assert(w.repoReads.get <= 1, "the enabled configuration is read at most once per run: " + w.repoReads.get)
        }
    }

    test("pin (passes today and after): an HTTP tap, a built-in tap and a genuine placeholder are never judged and enabledRepo is not read") {
        val http = repoTap(uniq("http"), "elsewhere/x.py").copy(scriptKind = "http", endpointUrl = "https://tap.example.invalid/run")
        val builtIn = repoTap(uniq("builtin"), null).copy(scriptStorage = null, scriptRepoPath = null, scriptPath = "tap-scripts/b_1a2b3c4d.py")
        val builtInOutside = builtIn.copy(name = uniq("builtin-outside"), scriptPath = "uploads/legacy/b.py")
        val placeholder =
            TapConfig(name = CatalogOps.Placeholder.name("Sales"), description = "", targetPipeline = null, catalog = "Sales", scriptStorage = "github")
        for (t <- Seq(http, builtIn, builtInOutside, placeholder)) {
            val w = new World(() => Some(Repo))
            val r = runIn(w, t)
            assert(w.repoReads.get == 0, t.name + ": enabledRepo is not read")
            assert(!flaggedOrFalse(r), t.name + ": " + r)
            assert(r.error == null || !r.error.contains("in the code repository is outside the tap script area"), t.name + ": " + r.error)
        }
    }

    test("pin (passes today and after): a repository tap with an empty scriptRepoPath is not judged by the guard") {
        val w = new World(() => Some(Repo))
        val r = runIn(w, repoTap(uniq("empty-path"), ""))
        assert(!flaggedOrFalse(r), r.toString)
        assert(r.error == null || !r.error.contains("outside the tap script area"), r.error)
    }

    test("scriptAreaRefusal: None for an HTTP tap, a built-in tap, a genuine placeholder and an empty scriptRepoPath, without reading the configuration") {
        val reads = new AtomicInteger(0)
        val repo = () => { reads.incrementAndGet(); Some(Repo) }
        val http = repoTap("http", "elsewhere/x.py").copy(scriptKind = "http", endpointUrl = "https://tap.example.invalid/run")
        val builtIn = repoTap("builtin", null).copy(scriptStorage = null, scriptRepoPath = null, scriptPath = "uploads/legacy/b.py")
        val placeholder =
            TapConfig(name = CatalogOps.Placeholder.name("Sales"), description = "", targetPipeline = null, catalog = "Sales", scriptStorage = "github")
        for (t <- Seq(http, builtIn, placeholder, repoTap("empty", ""), repoTap("null-path", null)))
            assert(R.scriptAreaRefusal(t, repo).isEmpty, t.name)
        assert(R.scriptAreaRefusal(repoTap("probe", "elsewhere/x.py"), repo).isDefined, "the helper is reached and refuses an outside path")
    }

    // ================================================================ Acceptance 4: disabled repository, configuration read that throws

    test("scriptAreaRefusal: None for a disabled repository (the existing TapDisabledMessage path answers)") {
        assert(R.scriptAreaRefusal(repoTap("disabled", "elsewhere/x.py"), () => None).isEmpty)
    }

    test("pin (passes today and after): a run with no enabled repository is not refused by the guard and is unflagged") {
        val w = new World(() => None)
        val r = runIn(w, repoTap(uniq("disabled"), "elsewhere/x.py"))
        assert(r.error != null && r.error.contains(PastGuard), "left to the store, which answers TapDisabledMessage: " + r.error)
        assert(!flaggedOrFalse(r), r.toString)
    }

    test("pin (passes today and after): with no enabled repository the repository store answers TapDisabledMessage for an outside path") {
        val store = new GithubScriptStore(n => ScriptFamily.Tap(n), null, () => None, _ => "head", (_, _, _) => fail("no repository request"))
        val e = intercept[DatrisException](store.readScript(ScriptRef("disabled", "github", scriptRepoPath = "elsewhere/x.py", scriptCommitSha = "abc")))
        assert(e.getMessage == GithubScriptStore.TapDisabledMessage, e.getMessage)
    }

    test("a configuration read that throws gives an unflagged, retry-safe failure (as any store failure)") {
        val w = new World(() => throw new IllegalStateException("code repository settings unreadable"))
        val r = runIn(w, repoTap(uniq("config-throws"), "elsewhere/x.py"))
        assert(r.error != null && r.error.contains("code repository settings unreadable"), "the configuration error is the run's error: " + r.error)
        assert(!R.scriptOutsideArea(r), r.toString)
        val stamped = w.tapWrites.last
        assert(stamped.lastRunStatus == "failure" && stamped.lastRunRetrySafe, stamped.toString)
        assert(w.executions.isEmpty)
        assert(TapScheduler.suggestsFix(Some(r)), "an unflagged failure keeps today's fix-suggestion path")
    }

    // ================================================================ Acceptance 5: test and scratch modes

    for (mode <- Seq("test", TapRunner.ScratchMode)) {
        test("mode " + mode + " with no scriptOverride is refused for a tap outside the area and stamps nothing on the tap") {
            R.requireSeams() // otherwise this run would reach the live repository store
            val w = new World(() => Some(Repo))
            val t = repoTap(uniq(mode + "-outside"), "elsewhere/x.py")
            val r = runIn(w, t, mode = mode, trigger = "manual")
            assert(R.scriptOutsideArea(r), r.toString)
            assertRefusalText(r.error, t, "datris-taps/")
            assert(w.tapWrites.isEmpty, "nothing stamped on the tap: " + w.tapWrites)
            assert(w.executions.isEmpty, "the script executor is never called")
            assert(w.runLogs.size == 1 && w.runLogs.head.mode == mode && w.runLogs.head.status == "failure", w.runLogs.toString)
        }
    }

    test("pin (passes today and after): mode scratch with a scriptOverride runs the candidate (the stored script is not read)") {
        val w = new World(() => Some(Repo), probe = false)
        val t = repoTap(uniq("scratch-candidate"), "elsewhere/x.py")
        val r = runIn(w, t, mode = TapRunner.ScratchMode, trigger = "manual", scriptOverride = "# candidate\n")
        assert(w.executions.toList == List("# candidate\n"), "the candidate is what runs: " + w.executions)
        assert(r.error == "candidate ran" && !flaggedOrFalse(r), r.toString)
        assert(w.tapWrites.isEmpty)
    }
}
