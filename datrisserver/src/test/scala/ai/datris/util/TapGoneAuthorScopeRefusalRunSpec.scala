package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{ScopeDenialFixtures, TapPrincipal, TapRunTokens}
import ai.datris.auth.TapPrincipal.{Resolution, Resolved, Unresolved}
import ai.datris.model._
import ai.datris.testsupport.GlobalStateFixture
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Files, Path}
import scala.collection.mutable

/** Story plans/stories/tap-small-leftovers-v1-66.md, Part C, run level
  * (Steps 12-14; owner ruling 2026-12-08: decisions as recommended): a
  * failed run held by the gone-script-author rule whose only refused reads
  * were refused by a scope of the owner's own on a capability other than
  * pipeline or tap read is stored as v1.65.0 stored it: retry-safe, its own
  * error, AI fix and incident rules as usual, no take-over sentence. A run
  * with a gone-author refused read (`goneAuthorRefusedReads`) is stored as
  * v1.66.0 stores it. `readsHeldByGoneAuthor` reads the new flag instead of
  * `limitRefusedReads`.
  *
  * Seam (does not exist at 0677ec8b; set by reflection so the test tree
  * compiles before it does):
  * {{{
  * case class TapScriptResult(..., goneAuthorRefusedReads: Boolean = false)
  *   // carried by TapScriptRunner.runScript from the run token's goneAuthorRefusedRead
  *   // (TapRunTokens.revokeWithLimitRead answers it); `limitRefusedReads` keeps its meaning
  * }}}
  * Harness as util.TapGoneAuthorRunSpec: `TapRunner.run` with the script's
  * execution replaced (`TapScriptRunner.executeOverride`), no model, no
  * network. */
class TapGoneAuthorScopeRefusalRunSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val root: Path = Files.createTempDirectory("tap-gone-author-scope-refusal-run-spec")

    private val env: DatrisEnvironment = ScopeDenialFixtures
        .auditEnv()
        .copy(tempDir = root.toString, pipelineTableName = "test-pipeline", tapTableName = "test-tap", tapLogTableName = "test-tap-log")

    override def beforeEach(): Unit = {
        AuditLog.sinkOverride = (_: AuditEntry) => ()
        GlobalStateFixture.installEnv(env)
    }

    private val admin: ResolvedKey = APIKeyValidator.resolveFromSession(User("ada", "h", User.RoleAdmin, null, null, null))
    private val target = PipelineConfig(name = "ledger", catalog = "Sales", createdByKeyLabel = "session:ada")

    private class Fx(editor: List[Resolution]) extends TapRunner.Effects {
        val tapWrites = mutable.ArrayBuffer[TapConfig]()
        val runLogs = mutable.ArrayBuffer[TapRunLog]()
        override def writeTap(t: TapConfig): Unit = synchronized { tapWrites += t; () }
        override def readState(tapName: String): String = null
        override def commitState(s: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = synchronized { runLogs += log; () }
        override def readPipeline(name: String): PipelineConfig = if (name == target.name) target else null
        override def submit(s: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = "pt"
        override def resolveOwner(label: String): TapPrincipal.Resolution = Resolved(admin)
        override def resolveLastEditor(tapName: String): List[TapPrincipal.Resolution] = editor
        override def resolveScriptAuthor(tap: TapConfig): List[TapPrincipal.Resolution] = editor
    }

    private def tapNamed(name: String) = TapConfig(
        name = name,
        description = "d",
        targetPipeline = target.name,
        scriptPath = "tap-scripts/" + name + "_1a2b3c4d.py",
        cronExpression = "0 */5 * * * ?",
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        source = "source.example",
        lastRunStatus = "success",
        lastRunTime = "2026-11-30 09:00:00 UTC"
    )

    private val ScriptError = "Traceback: requests.exceptions.HTTPError: 403 Client Error"
    private val ScopeLine = "POST /api/v1/search/** answered 403: outside what the tap's owner may read (limited to catalogs or to what it created)"
    private val PipelineLine = "GET /api/v1/pipelines answered 403: " + TapRunTokens.GoneAuthorWhy

    /** `r` with the story's `goneAuthorRefusedReads` set (reflection: the field does not exist before Part C). */
    private def withGoneAuthorRead(r: TapScriptResult, value: Boolean): TapScriptResult = {
        val f = scala.util.Try(classOf[TapScriptResult].getDeclaredField("goneAuthorRefusedReads")).getOrElse(
            fail("seam missing: TapScriptResult.goneAuthorRefusedReads: Boolean")
        )
        f.setAccessible(true)
        val c = r.copy()
        f.setBoolean(c, value)
        c
    }

    private def failed(refusals: List[String], limitRead: Boolean): TapScriptResult =
        TapScriptResult(null, 0, ScriptError, logs = "script log", usedCallback = true, callbackRefusals = refusals, limitRefusedReads = limitRead)

    private def run(t: TapConfig, editor: List[Resolution], script: TapScriptResult): (Fx, TapScriptResult, TapRunTokens.HeldTo) = {
        val fx = new Fx(editor)
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        val savedObserver = TapScriptRunner.heldToObserver
        var held: TapRunTokens.HeldTo = null
        TapRunner.effects = fx
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => script
        TapScriptRunner.heldToObserver = (h: TapRunTokens.HeldTo) => held = h
        try {
            val result = TapRunner.run(t, mode = "run", trigger = "cron", scriptOverride = "# spec\n")
            (fx, result, held)
        } finally {
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
            TapScriptRunner.heldToObserver = savedObserver
        }
    }

    private def holdsNoReads(h: TapRunTokens.HeldTo): Boolean = h != null && h.limits.exists(_.label == TapRunTokens.NoReadsLabel)

    // ================================================================ C1 at run level

    test("C1: a gone-held run whose only refused read was refused by the owner's own scope fails retry-safe with its own error") {
        val t = tapNamed("gone-scope-only")
        // byLimit keeps its meaning: the scope-refused search IS a limit-refused read; no gone-author read was refused
        val (fx, r, held) = run(t, List(Unresolved), failed(List(ScopeLine), limitRead = true))
        assert(holdsNoReads(held), "the run is held by NoReads: " + held)
        val stamped = fx.tapWrites.last
        assert(stamped.lastRunStatus == "failure")
        assert(stamped.lastRunRetrySafe, "stored not retry-safe")
        assert(stamped.lastRunError == ScriptError, "the error carries more than the script's own: " + stamped.lastRunError)
        assert(!stamped.lastRunError.contains("takeOverScript") && !stamped.lastRunError.contains("taken over"), stamped.lastRunError)
        assert(!r.readsHeldByGoneAuthor && TapScheduler.suggestsFix(Some(r)), r.toString)
        assert(fx.runLogs.last.logs.contains("Platform reads refused for this run"), "the refused read stays on the run log")
    }

    test("C1: readsHeldByGoneAuthor reads the gone-author flag, not limitRefusedReads") {
        val goneHeld = TapRunTokens.HeldTo(reads = Seq(admin), limits = Seq(TapRunTokens.NoReads))
        val scopeOnly = TapScriptResult(null, 0, "x", callbackRefusals = List(ScopeLine), limitRefusedReads = true)
        assert(!TapRunner.readsHeldByGoneAuthor(goneHeld, scopeOnly), "a scope-only refused read flags the run")
        val gone = withGoneAuthorRead(TapScriptResult(null, 0, "x", callbackRefusals = List(PipelineLine), limitRefusedReads = true), value = true)
        assert(TapRunner.readsHeldByGoneAuthor(goneHeld, gone))
        val ownCatalog = TapRunTokens.HeldTo(reads = Nil, limits = Seq(TapRunTokens.ownCatalog("Sales")))
        assert(!TapRunner.readsHeldByGoneAuthor(ownCatalog, gone), "an owner that no longer exists is not this rule")
    }

    // ================================================================ C2 / C3 at run level

    test("C2: the same run also had a pipeline read refused by the hold: not retry-safe, the take-over sentence, as v1.66.0") {
        val t = tapNamed("gone-scope-and-pipeline")
        val script = withGoneAuthorRead(failed(List(ScopeLine, PipelineLine), limitRead = true), value = true)
        val (fx, r, held) = run(t, List(Unresolved), script)
        assert(holdsNoReads(held))
        val stamped = fx.tapWrites.last
        assert(!stamped.lastRunRetrySafe, "retry-safe")
        assert(stamped.lastRunError.contains("takeOverScript: true") && stamped.lastRunError.endsWith("Script error: " + ScriptError), stamped.lastRunError)
        assert(r.readsHeldByGoneAuthor && !TapScheduler.suggestsFix(Some(r)))
    }

    test("C3: 20 kept scope refusals and a gone-author read past the cap: the run is still not retry-safe") {
        val t = tapNamed("gone-past-cap")
        val kept = List.fill(TapRunTokens.MaxRefusals)(ScopeLine)
        val (fx, r, _) = run(t, List(Unresolved), withGoneAuthorRead(failed(kept, limitRead = true), value = true))
        assert(!fx.tapWrites.last.lastRunRetrySafe && r.readsHeldByGoneAuthor, fx.tapWrites.last.toString)
    }

    // ================================================================ pins

    test("passes today and after: a run not held by the gone-author rule with a scope-refused read keeps today's retry-safe failure") {
        val t = tapNamed("live-scope")
        val (fx, r, held) = run(t, List(Resolved(admin)), failed(List(ScopeLine), limitRead = true))
        assert(!holdsNoReads(held))
        assert(fx.tapWrites.last.lastRunRetrySafe && fx.tapWrites.last.lastRunError == ScriptError)
        assert(!r.readsHeldByGoneAuthor)
    }

    test("passes today and after: a gone-held run with no refused read keeps today's retry-safe failure") {
        val t = tapNamed("gone-no-read")
        val (fx, r, held) = run(t, List(Unresolved), failed(Nil, limitRead = false))
        assert(holdsNoReads(held))
        assert(fx.tapWrites.last.lastRunRetrySafe && fx.tapWrites.last.lastRunError == ScriptError && !r.readsHeldByGoneAuthor)
    }
}
