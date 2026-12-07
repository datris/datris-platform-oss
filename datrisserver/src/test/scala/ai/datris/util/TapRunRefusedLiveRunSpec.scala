package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{ScopeDenialFixtures, TapPrincipal}
import ai.datris.model.{DatrisEnvironment, PipelineConfig, StagedPayload, TapConfig, TapFeedInfo, TapRunLog}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/** plans/stories/tap-definition-writes-serialised.md, Part 2 (lead ruling 2):
  * a run refused before its script runs (the feed rule refuses it, or its
  * owner cannot be checked) still unregisters its live-run mark and clears
  * the instance stamp with its final status, so neither the tick rule nor
  * the scheduler sees a run that is not there. */
class TapRunRefusedLiveRunSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment =
        ScopeDenialFixtures.auditEnv().copy(tempDir = Files.createTempDirectory("tap-run-refused-spec").toString, tapLogTableName = "test-tap-log")
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(env)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(savedValues)
    }

    private def tap(name: String): TapConfig = TapConfig(
        name = name,
        description = "orders",
        scriptPath = "tap-scripts/" + name + "_1a2b3c4d.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "gone-key",
        createdAt = "2026-01-01 00:00:00 UTC",
        cronExpression = "0 0 * * * ?",
        enabled = true,
        lastRunStatus = "success",
        lastRunTime = "2026-12-01 08:00:00 UTC"
    )

    /** Runs `t` (cron) with effects over one in-memory tap; `owner` answers
      * the owner lookup. Returns (stored tap, live, stamp) as seen when the
      * owner was looked up, i.e. after the mark and before the refusal. */
    private def runRefused(t: TapConfig, owner: () => TapPrincipal.Resolution): (TapConfig, Boolean) = {
        val taps = new ConcurrentHashMap[String, TapConfig]()
        taps.put(t.name, t)
        val read: String => TapConfig = n => taps.get(n)
        val write: TapConfig => Unit = x => { taps.put(x.name, x); () }
        @volatile var atLookup: (TapConfig, Boolean) = null
        val fx = new TapRunner.Effects {
            override def writeTap(x: TapConfig): Unit = TapConfigIO.writeRunStateWith(x, read, write)
            override def updateRunState(x: TapConfig, delta: TapConfig => TapConfig): Unit = TapConfigIO.updateRunState(x, read, write)(delta)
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
            ): String = throw new AssertionError("a refused run feeds nothing")
            override def resolveOwner(label: String): TapPrincipal.Resolution = {
                atLookup = (taps.get(t.name), TapRunner.isLive(t.name))
                owner()
            }
            override def resolveLastEditor(tapName: String): List[TapPrincipal.Resolution] = Nil
            override def resolveScriptAuthor(x: TapConfig): List[TapPrincipal.Resolution] = Nil
        }
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        TapRunner.effects = fx
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => throw new AssertionError("the script of a refused run ran")
        try TapRunner.run(t, trigger = "cron", scriptOverride = "# spec\n")
        finally {
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
        }
        assert(atLookup != null, "the owner was looked up")
        val (during, liveDuring) = atLookup
        assert(during.lastRunStatus == "running" && during.lastRunInstance == TapRunInstance.id, "marked with this instance's id: " + during)
        assert(liveDuring, "live while the run decided")
        (taps.get(t.name), TapRunner.isLive(t.name))
    }

    test("a run refused by the feed rule (owner no longer exists) unregisters and clears its instance stamp") {
        val (after, live) = runRefused(tap("refused-owner-gone"), () => TapPrincipal.Unresolved)
        assert(after.lastRunStatus == "failure" && !after.lastRunRetrySafe, after.toString)
        assert(after.lastRunInstance == null, "the stamp is cleared with the refusal: " + after)
        assert(!live, "unregistered after the refusal")
    }

    test("a run whose owner cannot be checked unregisters and clears its instance stamp") {
        val (after, live) = runRefused(tap("refused-owner-unchecked"), () => throw new IllegalStateException("user store down"))
        assert(after.lastRunStatus == "failure", after.toString)
        assert(after.lastRunInstance == null, "the stamp is cleared with the failure: " + after)
        assert(!live, "unregistered after the failure")
    }
}
