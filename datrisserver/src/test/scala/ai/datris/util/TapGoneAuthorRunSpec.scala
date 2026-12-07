package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{ScopeDenialFixtures, TapPrincipal, TapRunTokens}
import ai.datris.auth.TapPrincipal.{Resolution, Resolved, Unresolved}
import ai.datris.model._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

/** Whole-branch review of feature/enforcement-round-two, finding 5 (lead
  * ruling): a run of a tap held by the gone-script-author rule (the
  * `TapRunTokens.NoReads` hold on its token) whose script made at least one
  * refused callback read and then failed is stored NOT retry-safe, gets no AI
  * fix suggestion and no recovery incident (as a feed refusal), and its
  * `lastRunError` says why in one sentence naming the remedy (take the script
  * over). The signal is the run's held identities and its refused-read list,
  * never the script's error text. A held run with no refused read, a run not
  * held by the rule, and a held run that succeeded keep today's behaviour. */
class TapGoneAuthorRunSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val root: Path = Files.createTempDirectory("tap-gone-author-run-spec")

    private val env: DatrisEnvironment = ScopeDenialFixtures
        .auditEnv()
        .copy(tempDir = root.toString, pipelineTableName = "test-pipeline", tapTableName = "test-tap", tapLogTableName = "test-tap-log")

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

    private val admin: ResolvedKey = APIKeyValidator.resolveFromSession(User("ada", "h", User.RoleAdmin, null, null, null))

    private val target = PipelineConfig(name = "ledger", catalog = "Sales", createdByKeyLabel = "session:ada")

    private class Fx(editor: List[Resolution]) extends TapRunner.Effects {
        val tapWrites = mutable.ArrayBuffer[TapConfig]()
        val runLogs = mutable.ArrayBuffer[TapRunLog]()
        val submits = mutable.ArrayBuffer[String]()
        override def writeTap(t: TapConfig): Unit = synchronized { tapWrites += t; () }
        override def readState(tapName: String): String = null
        override def commitState(s: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = synchronized { runLogs += log; () }
        override def readPipeline(name: String): PipelineConfig = if (name == target.name) target else null
        override def submit(
            staged: StagedPayload,
            sizeHint: Long,
            filename: String,
            pipeline: String,
            publisherToken: String,
            tapFeed: TapFeedInfo,
            configOverride: PipelineConfig
        ): String = synchronized { submits += pipeline; "pt-" + submits.size }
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

    private val Refused = List("GET /api/v1/pipeline/{name} -> 403 (refused by the last editor)")
    private val ScriptError = "Traceback: requests.exceptions.HTTPError: 403 Client Error"

    private def failed(refusals: List[String]): TapScriptResult =
        TapScriptResult(null, 0, ScriptError, logs = "script log", usedCallback = true, callbackRefusals = refusals)

    private def succeeded(refusals: List[String]): TapScriptResult = {
        val f = Files.createTempFile(root, "staged", ".ndjson")
        Files.write(f, "{\"id\":1}\n".getBytes(StandardCharsets.UTF_8))
        TapScriptResult(
            staged = StagedPayload(f.toString, StagedFormat.NdJson, 1L, Files.size(f), arraySource = true),
            recordCount = 1,
            error = null,
            logs = "",
            columns = java.util.Arrays.asList("id"),
            usedCallback = true,
            callbackRefusals = refusals
        )
    }

    private def run(t: TapConfig, editor: List[Resolution], script: TapScriptResult, trigger: String = "cron"): (Fx, TapScriptResult, TapRunTokens.HeldTo) = {
        val fx = new Fx(editor)
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        val savedObserver = TapScriptRunner.heldToObserver
        var held: TapRunTokens.HeldTo = null
        TapRunner.effects = fx
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => script
        TapScriptRunner.heldToObserver = (h: TapRunTokens.HeldTo) => held = h
        try {
            val result = TapRunner.run(t, mode = "run", trigger = trigger, scriptOverride = "# spec\n")
            (fx, result, held)
        } finally {
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
            TapScriptRunner.heldToObserver = savedObserver
        }
    }

    private def holdsNoReads(h: TapRunTokens.HeldTo): Boolean = h != null && h.limits.exists(_.label == TapRunTokens.NoReadsLabel)

    // ---------------------------------------------------------------- built

    for (trigger <- Seq("cron", "manual")) {
        test(
            "a " + trigger + " run held by the gone-author rule whose read was refused and whose script failed is not retry-safe and names the remedy"
        ) {
            val t = tapNamed("gone-author-" + trigger)
            val (fx, r, held) = run(t, List(Unresolved), failed(Refused), trigger)
            assert(holdsNoReads(held), "the run is held by NoReads: " + held)
            val stamped = fx.tapWrites.last
            assert(stamped.lastRunStatus == "failure", stamped.toString)
            assert(!stamped.lastRunRetrySafe, "a retry hits the same hold: not retry-safe")
            assert(stamped.lastRunUsedCallback)
            val err = stamped.lastRunError
            assert(err.startsWith("Tap '" + t.name + "' failed because the user or key that last changed its script no longer exists"), err)
            assert(err.contains("take the script over") && err.contains("takeOverScript: true"), err)
            assert(err.contains("not retried automatically"), err)
            assert(err.endsWith("Script error: " + ScriptError), "the script's own error is kept after the sentence: " + err)
            assert(r.error == err && r.readsHeldByGoneAuthor, r.toString)
            assert(fx.runLogs.last.status == "failure" && fx.runLogs.last.error == err, fx.runLogs.last.toString)
            assert(fx.runLogs.last.logs.contains("Platform reads refused for this run"), "the refused read stays on the run log")
            assert(fx.submits.isEmpty)
            assert(!TapScheduler.suggestsFix(Some(r)), "no AI fix suggestion and no incident for this run")
        }
    }

    test("the decision reads the run's held identities and refused reads, never the error text") {
        val goneHeld = TapRunTokens.HeldTo(reads = Seq(admin), limits = Seq(TapRunTokens.NoReads))
        assert(TapRunner.readsHeldByGoneAuthor(goneHeld, TapScriptResult(null, 0, "anything", callbackRefusals = Refused)))
        assert(!TapRunner.readsHeldByGoneAuthor(goneHeld, TapScriptResult(null, 0, "403 Forbidden")), "no refused read")
        val ownCatalog = TapRunTokens.HeldTo(reads = Nil, limits = Seq(TapRunTokens.ownCatalog("Sales")))
        assert(
            !TapRunner.readsHeldByGoneAuthor(ownCatalog, TapScriptResult(null, 0, "x", callbackRefusals = Refused)),
            "an owner that no longer exists is not this rule"
        )
        assert(!TapRunner.readsHeldByGoneAuthor(TapRunTokens.HeldTo(), TapScriptResult(null, 0, "x", callbackRefusals = Refused)))
    }

    test("settleCronRun: a flagged run asks no fix suggestion (no model call, no incident); any other failed run still does") {
        val savedRunner = TapScheduler.cronRunner
        val savedFresh = TapScheduler.freshTap
        val savedFix = TapScheduler.fixSuggester
        val asked = new AtomicInteger(0)
        TapScheduler.freshTap = _ => null
        TapScheduler.fixSuggester = _ => { asked.incrementAndGet(); () }
        try {
            TapScheduler.cronRunner = _ => TapScriptResult(null, 0, "held", readsHeldByGoneAuthor = true)
            TapScheduler.settleCronRun(tapNamed("settle-held"))
            assert(asked.get == 0, "a flagged run asks no fix")
            TapScheduler.cronRunner = _ => TapScriptResult(null, 0, "boom")
            TapScheduler.settleCronRun(tapNamed("settle-other"))
            assert(asked.get == 1, "any other failed run is handed to the fix suggestion as before")
            TapScheduler.cronRunner = _ => throw new IllegalStateException("thrown")
            TapScheduler.settleCronRun(tapNamed("settle-thrown"))
            assert(asked.get == 2, "a thrown run is handed to the fix suggestion as before")
        } finally {
            TapScheduler.cronRunner = savedRunner
            TapScheduler.freshTap = savedFresh
            TapScheduler.fixSuggester = savedFix
        }
    }

    // ---------------------------------------------------------------- pins: today's behaviour kept

    test("pin: a run held by the gone-author rule whose script made no refused read and failed keeps today's retry-safe failure") {
        val t = tapNamed("gone-author-no-read")
        val (fx, r, held) = run(t, List(Unresolved), failed(Nil))
        assert(holdsNoReads(held))
        val stamped = fx.tapWrites.last
        assert(stamped.lastRunRetrySafe && stamped.lastRunError == ScriptError, stamped.toString)
        assert(r.error == ScriptError && !r.readsHeldByGoneAuthor)
        assert(TapScheduler.suggestsFix(Some(r)))
    }

    test("pin: a run not held by the gone-author rule keeps today's retry-safe failure even with a refused read") {
        val t = tapNamed("live-author-refused")
        val (fx, r, held) = run(t, List(Resolved(admin)), failed(Refused))
        assert(!holdsNoReads(held))
        val stamped = fx.tapWrites.last
        assert(stamped.lastRunRetrySafe && stamped.lastRunError == ScriptError, stamped.toString)
        assert(!r.readsHeldByGoneAuthor && TapScheduler.suggestsFix(Some(r)))
    }

    test("pin: a held run whose script read was refused but which succeeded feeds and succeeds as today") {
        val t = tapNamed("gone-author-success")
        val (fx, r, held) = run(t, List(Unresolved), succeeded(Refused))
        assert(holdsNoReads(held))
        assert(r.error == null && !r.readsHeldByGoneAuthor, String.valueOf(r.error))
        assert(fx.tapWrites.last.lastRunStatus == "success" && fx.submits.toList == List(target.name), fx.tapWrites.last.toString)
    }
}
