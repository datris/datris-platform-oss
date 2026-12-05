package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{ScopeDenialFixtures, TapPrincipal}
import ai.datris.auth.TapPrincipal.{Full, Resolution}
import ai.datris.model._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.Files
import scala.collection.mutable

/** Round 4 of the fix round, finding 3: a scheduled run's `tap` / `run` audit
  * row says how the run ended. Success and no records are successes; a
  * script failure, an empty error text, a thrown exception (with or without
  * a message) and a refused run are failures, with the error text stored on
  * the tap as its last-run error (bounded to 500 characters). */
class TapSchedulerAuditSpec extends AnyFunSuite with BeforeAndAfterEach {
    private val root = Files.createTempDirectory("tap-sched-audit")
    private val audit = mutable.ArrayBuffer[AuditEntry]()
    private var saved: DatrisEnvironment = _
    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        ScopeDenialFixtures.install(
            ScopeDenialFixtures.auditEnv().copy(
                tempDir = root.toString,
                pipelineTableName = "test-pipeline",
                tapTableName = "test-tap",
                tapLogTableName = "test-tap-log"
            )
        )
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => audit.synchronized { audit += e; () }
    }
    override def afterEach(): Unit = { AuditLog.sinkOverride = null; ScopeDenialFixtures.install(saved) }

    private class Fx extends TapRunner.Effects {
        val writes = mutable.ArrayBuffer[TapConfig]()
        override def writeTap(t: TapConfig): Unit = synchronized { writes += t; () }
        override def readState(tapName: String): String = null
        override def commitState(s: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = ()
        override def readPipeline(name: String): PipelineConfig = null
        override def submit(s: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = "pt"
        override def resolveOwner(label: String): Resolution = Full
        override def resolveLastEditor(tapName: String): List[TapPrincipal.Resolution] = Nil
    }

    private def staged(records: Int, error: String = null): TapScriptResult = {
        val f = Files.createTempFile(root, "s", ".ndjson")
        Files.write(f, (1 to records).map(i => s"""{"id":$i}""").mkString("", "\n", "\n").getBytes("UTF-8"))
        TapScriptResult(
            staged = StagedPayload(f.toString, StagedFormat.NdJson, records.toLong, Files.size(f), arraySource = true),
            recordCount = records,
            error = error,
            logs = "l",
            columns = java.util.Arrays.asList("id")
        )
    }

    private def tap(name: String, retry: Int = 0) = TapConfig(
        name = name,
        description = "d",
        targetPipeline = null,
        scriptPath = "tap-scripts/" + name + "_aaaa1111.py",
        cronExpression = "0 */5 * * * ?",
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        retryCount = retry
    )

    /** The run's audit row and the tap's last stamped status and error. */
    private def run(t: TapConfig, exec: () => TapScriptResult): (AuditEntry, TapConfig) = {
        val fx = new Fx
        val se = TapRunner.effects
        val sx = TapScriptRunner.executeOverride
        val sr = TapScheduler.cronRunner
        TapRunner.effects = fx
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => exec()
        // The cron run as the scheduler makes it, with the script given inline (no object store).
        TapScheduler.cronRunner = tp => TapRunner.run(tp, mode = "run", trigger = "cron", actingAs = None, scriptOverride = "# spec\n")
        try TapScheduler.cronRunAudited(t)
        finally { TapRunner.effects = se; TapScriptRunner.executeOverride = sx; TapScheduler.cronRunner = sr }
        val rows = audit.synchronized(audit.toList).filter(e => e.category == "tap" && e.action == "run" && e.resourceName.contains(t.name))
        assert(rows.size == 1, rows.toString)
        (rows.head, fx.writes.last)
    }

    test("a successful run, a run with no records and a retry run are audited as successes") {
        for ((t, exec) <- Seq(tap("sa-ok") -> (() => staged(3)), tap("sa-none") -> (() => staged(0)), tap("sa-retry", retry = 2) -> (() => staged(3)))) {
            val (row, _) = run(t, exec)
            assert(row.outcome == "success", t.name + ": " + row)
        }
    }

    test("a script failure is audited as a failure with the error stored on the tap, bounded") {
        val long = "boom: " + ("x" * 900)
        val (row, stamped) = run(tap("sa-fail"), () => staged(0, long))
        assert(row.outcome == "failure", row.toString)
        assert(stamped.lastRunStatus == "failure")
        assert(row.errorMessage.contains(stamped.lastRunError.take(500)), row.errorMessage.toString)
    }

    test("an empty error text is still a failure") {
        val (row, stamped) = run(tap("sa-empty"), () => staged(0, ""))
        assert(stamped.lastRunStatus == "failure" && row.outcome == "failure", row.toString)
    }

    test("a thrown exception with no message is a failure naming the exception, on the tap and in the audit") {
        val (row, stamped) = run(tap("sa-nomsg"), () => throw new java.io.EOFException())
        assert(stamped.lastRunStatus == "failure", stamped.toString)
        assert(stamped.lastRunError == "EOFException", String.valueOf(stamped.lastRunError))
        assert(row.outcome == "failure" && row.errorMessage.contains("EOFException"), row.toString)
    }

    test("follow-up 5: a run that returns no result is audited as a failure") {
        val sr = TapScheduler.cronRunner
        TapScheduler.cronRunner = _ => null
        try TapScheduler.cronRunAudited(tap("sa-null"))
        finally TapScheduler.cronRunner = sr
        val rows = audit.synchronized(audit.toList).filter(e => e.action == "run" && e.resourceName.contains("sa-null"))
        assert(rows.size == 1 && rows.head.outcome == "failure", rows.toString)
    }

    test("follow-up 3: the audited error text never ends in half a surrogate pair") {
        val text = ("a" * 499) + "\uD83D\uDE00" + "tail"
        val (row, _) = run(tap("sa-surrogate"), () => staged(0, text))
        val e = row.errorMessage.get
        assert(e.length <= 500 && !Character.isHighSurrogate(e.last), e.takeRight(3))
    }
}
