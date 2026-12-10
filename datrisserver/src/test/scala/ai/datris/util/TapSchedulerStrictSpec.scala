package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.StrictAuditGate
import ai.datris.model.TapConfig
import org.scalatest.funsuite.AnyFunSuite

import java.util.Date
import scala.collection.mutable

/** Strict evidence mode (plans/stories/strict-evidence-mode.md): no scheduled
  * tap fires while the audit log is not accepting entries; due taps fire on
  * the first tick after it recovers. */
class TapSchedulerStrictSpec extends AnyFunSuite {

    private val dueTap = TapConfig(name = "due", description = "d", targetPipeline = "p", cronExpression = "0 * * * * ?")

    test("a due tap is skipped while the strict audit gate is closed and fires once it reopens") {
        val fired = mutable.ArrayBuffer[String]()
        TapScheduler.fireOverride = (t: TapConfig) => fired.synchronized { fired += t.name; () }
        try {
            StrictAuditGate.closed {
                TapScheduler.checkSchedules(Seq(dueTap), new Date())
                assert(fired.isEmpty, "nothing fires while audited actions are refused")
            }
            StrictAuditGate.open(TapScheduler.checkSchedules(Seq(dueTap), new Date()))
            assert(fired.toList == List("due"), "the due tap fires on the first open tick")
        } finally TapScheduler.fireOverride = null
    }
}
