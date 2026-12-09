package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.{DatrisEnvironment, PipelineConfig, StagedPayload, TapConfig, TapFeedInfo, TapRunLog}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Files, Path}
import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: Concurrent writes to one tap (plans/stories/tap-writes-serialised.md),
  * PART 1, Decisions 1 and 2 at the runner: every status write of a push run
  * ("running", then the outcome: success, failure, no_records, a refused
  * feed, an exception) is a field delta applied to the stored tap, so an
  * edit made while the tap runs (a disable, a cron change, a catalog move,
  * a script fix, an owner change, a test stamp) is still stored when the run
  * ends, and a run that ends after its tap was deleted (or deleted and
  * created again) writes no status. The run log row is still written.
  *
  * Seam the implementation must provide (answered here by a dynamic proxy,
  * [[TapEffectsWorld]], so this file compiles before it exists):
  * {{{
  * object TapRunner {
  *   trait Effects {
  *     /** A run's status write: `delta` sets the run's own fields
  *       * (TapConfigIO.runFieldsOf(<the run's copy>)). Production:
  *       * TapConfigIO.updateRunState(tap)(delta). DEFAULT writeTap(delta(tap)),
  *       * so every existing fake that overrides only writeTap compiles and
  *       * sees exactly what it saw before. */
  *     def updateRunState(tap: TapConfig, delta: TapConfig => TapConfig): Unit = writeTap(delta(tap))
  *   }
  * }
  * }}}
  * TapRunner.run makes every status write through `fx.updateRunState(tapConfig, runFieldsOf(<copy>))`
  * and no longer calls `fx.writeTap` itself.
  */
class TapRunStatusDeltaSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val root: Path = Files.createTempDirectory("tap-run-status-delta-spec")
    private val env: DatrisEnvironment = ScopeDenialFixtures
        .auditEnv()
        .copy(tempDir = root.toString, pipelineTableName = "test-pipeline", tapTableName = "test-tap", tapLogTableName = "test-tap-log")
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        GlobalStateFixture.installEnv(env)
    }

    override def afterEach(): Unit = GlobalStateFixture.installEnv(savedValues)

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](xs.asJava)

    private def tap(name: String): TapConfig = TapConfig(
        name = name,
        description = "orders",
        targetPipeline = null,
        scriptPath = "tap-scripts/" + name + "_1a2b3c4d.py",
        cronExpression = null,
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        createdAt = "2026-01-01 00:00:00",
        version = 4,
        lastRunStatus = "success",
        lastRunTime = "2026-11-30 09:00:00",
        lastRunRecordCount = 5,
        lastTestRunStatus = "success",
        lastTestRunScriptId = "sha-1"
    )

    /** What another writer stores while the tap runs: every kind of edit the
      * story lists, plus a test stamp. */
    private def editedDuringRun(t: TapConfig): TapConfig = t.copy(
        description = "edited during the run",
        enabled = false,
        cronExpression = "0 0 * * * ?",
        catalog = "Ops",
        scriptPath = "tap-scripts/" + t.name + "_9f8e7d6c.py",
        createdByKeyLabel = "new-owner",
        updatedAt = "2026-11-30 09:10:00",
        version = 5,
        tags = jl("moved"),
        lastTestRunStatus = "failure",
        lastTestRunError = "boom",
        lastTestRunScriptId = null
    )

    private def isRunField(f: String): Boolean = f.startsWith("lastRun") || f == "retryCount"

    private val fieldNames: Seq[String] = classOf[TapConfig].getDeclaredFields.toSeq.map(_.getName).filterNot(_.contains("$"))

    private def field(t: TapConfig, f: String): Any = {
        val m = classOf[TapConfig].getMethod(f)
        m.invoke(t)
    }

    /** Fields that differ between `a` and `b`. */
    private def diff(a: TapConfig, b: TapConfig): Seq[String] = fieldNames.filter(f => field(a, f) != field(b, f))

    private def records(n: Int, error: String = null): TapScriptResult =
        TapScriptResult(staged = null, recordCount = n, error = error, logs = "", columns = jl("id"), newState = null, usedCallback = true)

    private val outcomes: Seq[(String, TapScriptResult, String)] = Seq(
        ("success", records(3), "success"),
        ("script failure", records(0, "boom"), "failure"),
        ("no records", records(0), "no_records")
    )

    // ================================================================ edits survive the run

    for ((what, result, status) <- outcomes)
        test("a run (" + what + ") keeps every edit stored while it ran and writes its own status") {
            val n = "delta-" + status
            val w = new TapEffectsWorld(Seq(tap(n)))
            w.duringScript = () => { w.taps.put(n, editedDuringRun(w.taps.get(n))); () }
            w.run(tap(n), result)
            val s = w.taps.get(n)
            assert(s.lastRunStatus == status, s.lastRunStatus)
            val changed = diff(editedDuringRun(tap(n)), s)
            assert(changed.forall(isRunField), "the run changed more than its own fields: " + changed + " stored: " + s)
            assert(!changed.contains("cronExpression") && !s.enabled && s.catalog == "Ops" && s.createdByKeyLabel == "new-owner", s.toString)
            assert(s.scriptPath.endsWith("_9f8e7d6c.py"), "the script fix made during the run is kept: " + s.scriptPath)
            assert(s.lastTestRunStatus == "failure", "the test stamp made during the run is kept: " + s)
        }

    test("every status write of a run goes through Effects.updateRunState with a delta of the run's fields only") {
        val n = "delta-shape"
        val w = new TapEffectsWorld(Seq(tap(n)))
        w.run(tap(n), records(3))
        assert(w.wholeWrites.isEmpty, "the runner wrote a whole tap: " + w.wholeWrites)
        val ds = w.deltas.asScala.toList
        assert(ds.size == 2, "the running mark and the outcome: " + w.calls)
        val foreign = editedDuringRun(tap("someone-else")).copy(retryCount = 7, lastRunStatus = "x", lastRunColumns = jl("z"))
        for (((_, delta), i) <- ds.zipWithIndex) {
            val applied = delta(foreign)
            val changed = diff(foreign, applied)
            assert(changed.forall(isRunField), "delta " + i + " changes " + changed)
            assert(applied.name == "someone-else")
        }
        assert(ds.head._2(foreign).lastRunStatus == "running")
        assert(ds(1)._2(foreign).lastRunStatus == "success")
    }

    test("a scheduled retry stores the run's attempt count; a success resets it (pin: passes today and after)") {
        val n = "delta-retry"
        val stored = tap(n).copy(lastRunStatus = "failure", lastRunTrigger = "cron", lastRunRetrySafe = true, retryCount = 1)
        val w = new TapEffectsWorld(Seq(stored))
        w.run(stored.copy(retryCount = 2), records(0, "boom again"), trigger = "cron")
        assert(w.taps.get(n).retryCount == 2 && w.taps.get(n).lastRunStatus == "failure", w.taps.get(n).toString)
        w.run(w.taps.get(n), records(3), trigger = "cron")
        assert(w.taps.get(n).retryCount == 0 && w.taps.get(n).lastRunStatus == "success")
    }

    // ================================================================ a deleted tap stays deleted

    test("a run that ends after its tap was deleted writes no status; its run log is still written") {
        for ((what, result, _) <- outcomes) {
            val n = "delta-deleted"
            val w = new TapEffectsWorld(Seq(tap(n)))
            w.duringScript = () => { w.taps.remove(n); () }
            w.run(tap(n), result)
            assert(!w.taps.containsKey(n), what + ": the deleted tap came back: " + w.taps.get(n))
            assert(w.runLogs.size == 1, what + ": the run log row is written: " + w.runLogs)
        }
    }

    test("a run whose tap was deleted and created again under the same name leaves the new tap untouched") {
        val n = "delta-recreated"
        val recreated = TapConfig(name = n, description = "another tap", targetPipeline = null, createdAt = "2026-11-30 09:05:00", enabled = true)
        val w = new TapEffectsWorld(Seq(tap(n)))
        w.duringScript = () => { w.taps.put(n, recreated); () }
        w.run(tap(n), records(3))
        assert(w.taps.get(n) eq recreated, "the new tap was overwritten by the old run: " + w.taps.get(n))
    }

    // ================================================================ pins (pass today and after)

    test("a test run writes no tap status (pin)") {
        val n = "delta-test-mode"
        val w = new TapEffectsWorld(Seq(tap(n)))
        w.run(tap(n), records(3), mode = "test")
        assert(w.wholeWrites.isEmpty && w.deltas.isEmpty, w.calls.toString)
        assert(w.taps.get(n) == tap(n))
    }

    test("an Effects fake that overrides only writeTap still sees every status write, as on v1.64.0 (pin)") {
        val n = "delta-old-fake"
        val writes = mutable.Buffer[TapConfig]()
        val fake = new TapRunner.Effects {
            override def writeTap(t: TapConfig): Unit = writes.synchronized { writes += t; () }
            override def readState(tapName: String): String = null
            override def commitState(state: TapState): Unit = ()
            override def writeRunLog(log: TapRunLog): Unit = ()
            override def readPipeline(name: String): PipelineConfig = null
            override def submit(
                staged: StagedPayload,
                sizeHint: Long,
                filename: String,
                pipeline: String,
                publisherToken: String,
                tapFeed: TapFeedInfo,
                configOverride: PipelineConfig
            ): String = "pt"
            override def resolveOwner(label: String): ai.datris.auth.TapPrincipal.Resolution = ai.datris.auth.TapPrincipal.Full
            override def resolveLastEditor(tapName: String): List[ai.datris.auth.TapPrincipal.Resolution] = Nil
        }
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        TapRunner.effects = fake
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => records(3)
        try TapRunner.run(tap(n), mode = "run", trigger = "manual", scriptOverride = "# spec\n")
        finally {
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
        }
        assert(writes.map(_.lastRunStatus) == Seq("running", "success"), writes.toString)
        val last = writes.last
        assert(diff(tap(n), last).forall(isRunField), "the fake sees the run's own copy: " + diff(tap(n), last))
        assert(last.lastRunRecordCount == 3 && last.lastRunTrigger == "manual" && last.lastRunUsedCallback)
    }
}
