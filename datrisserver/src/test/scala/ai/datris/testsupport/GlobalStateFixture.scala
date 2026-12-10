package ai.datris.testsupport

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.model.{DatrisEnvironment, TenantContext}
import org.scalatest.{Args, Status, TestSuite, TestSuiteMixin}

/** Keeps one suite's global state out of the next one in the single forked
  * test JVM (plans/stories/server-tests-order-dependent.md, Decision 3).
  *
  * Mix it in LAST (`extends AnyFunSuite with BeforeAndAfterEach with
  * GlobalStateFixture`) so `beforeAll`/`afterAll` and `beforeEach`/`afterEach`
  * run inside the snapshot: the whole suite and each test (with its
  * before/after hooks) run in [[GlobalStateFixture.around]], which puts back
  * `DatrisEnvironment.values`, this thread's `TenantContext`, the five
  * `AuditLog` test seams and every `datris.*` system property, whatever the
  * test did or threw.
  *
  * A suite that turns the audit log on installs its environment through
  * [[GlobalStateFixture.installEnv]], which also installs a discarding audit
  * sink (unless the test already set one), so no entry reaches the real
  * process-wide queue and writer thread. */
trait GlobalStateFixture extends TestSuiteMixin { this: TestSuite =>

    abstract override def run(testName: Option[String], args: Args): Status =
        GlobalStateFixture.around(super.run(testName, args))

    abstract override protected def runTest(testName: String, args: Args): Status =
        GlobalStateFixture.around(super.runTest(testName, args))
}

object GlobalStateFixture {

    /** Accepts and drops every entry: an audit-on test environment with no
      * collecting sink of its own. */
    val DiscardingSink: AuditEntry => Unit = (_: AuditEntry) => ()

    /** Snapshots the global state, runs `body`, and restores the snapshot in
      * `finally` (so a throwing body leaves nothing behind). */
    def around[A](body: => A): A = {
        val saved = GlobalStateSnapshot.take()
        try body
        finally GlobalStateSnapshot.restore(saved)
    }

    /** Installs `e` as `DatrisEnvironment.values` and this thread's
      * `TenantContext` (null clears both). With the audit log on, installs
      * [[DiscardingSink]] unless a sink is already set. Call it inside
      * [[around]] (or a suite mixing in the trait), which removes the sink
      * again. */
    def installEnv(e: DatrisEnvironment): Unit = {
        if (e != null && e.useAuditLog && AuditLog.sinkOverride == null) AuditLog.sinkOverride = DiscardingSink
        DatrisEnvironment.values = e
        if (e == null) TenantContext.clear() else TenantContext.set(e)
    }
}
