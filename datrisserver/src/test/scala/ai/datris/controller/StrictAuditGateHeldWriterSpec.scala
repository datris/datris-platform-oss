package ai.datris.controller

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditLog
import ai.datris.testsupport.{GlobalStateSnapshot, HeldAuditWriter, NestedRun}
import ai.datris.util.TapSchedulerStrictSpec
import org.scalatest.funsuite.AnyFunSuite

/** Guard for plans/stories/server-tests-order-dependent.md (Acceptance 1-2):
  * the strict-gate tests must not depend on the shared audit writer thread.
  * Each case holds that writer itself (as a sink-less entry leaked by an
  * earlier suite did on the v1.65.0 release commit), then runs the existing
  * gate test unedited in this thread. Today the gate helper waits 30 s for the
  * writer, fails, and leaves its strict environment, tenant context and audit
  * overrides behind; after the story the gate is a loan on
  * `AuditLog.acceptingWritesOverride` and none of that can happen. */
class StrictAuditGateHeldWriterSpec extends AnyFunSuite {

    private val MinioTest = "the MinIO webhook answers 503 and queues nothing while the strict audit gate is closed"
    private val SchedulerTest = "a due tap is skipped while the strict audit gate is closed and fires once it reopens"

    // The story asks for under 1 s; the bound here only has to tell a loan
    // (milliseconds) from a wait on the writer (30 s), without a clock flake.
    private val NotWaitingOnTheWriterMs = 5000L

    private def assumeNoWebhookToken(): Unit =
        assume(sys.env.getOrElse("MINIO_WEBHOOK_TOKEN", "").isEmpty, "token configured in this environment")

    test("the MinIO gate test passes while another test holds the audit writer, submits nothing and does not wait on the writer") {
        assumeNoWebhookToken()
        val held = HeldAuditWriter.hold()
        try {
            val depth = AuditLog.queueDepth
            val out = NestedRun(new StrictAuditGateControllerSpec, Some(MinioTest))
            assert(out.failed.isEmpty && out.succeeded == Seq(MinioTest), out.summary)
            assert(AuditLog.queueDepth == depth, "the gate test submitted audit entries (queue depth " + depth + " -> " + AuditLog.queueDepth + ")")
            assert(out.elapsedMs < NotWaitingOnTheWriterMs, "the gate test waited on the audit writer: " + out.summary)
        } finally held.release()
    }

    test("the MinIO gate test leaves no environment, tenant context or audit override behind, even when the writer is held") {
        assumeNoWebhookToken()
        val held = HeldAuditWriter.hold()
        try {
            val before = GlobalStateSnapshot.take()
            val out = NestedRun(new StrictAuditGateControllerSpec, Some(MinioTest))
            val leaked = GlobalStateSnapshot.take().differencesFrom(before)
            assert(leaked.isEmpty, "left behind: " + leaked.mkString(", ") + " (" + out.summary + ")")
        } finally held.release()
    }

    test("the scheduler gate test passes while another test holds the audit writer and leaves nothing behind") {
        val held = HeldAuditWriter.hold()
        try {
            val before = GlobalStateSnapshot.take()
            val out = NestedRun(new TapSchedulerStrictSpec, Some(SchedulerTest))
            val leaked = GlobalStateSnapshot.take().differencesFrom(before)
            assert(out.failed.isEmpty && out.succeeded == Seq(SchedulerTest), out.summary)
            assert(leaked.isEmpty, "left behind: " + leaked.mkString(", "))
            assert(out.elapsedMs < NotWaitingOnTheWriterMs, "the gate test waited on the audit writer: " + out.summary)
        } finally held.release()
    }
}
