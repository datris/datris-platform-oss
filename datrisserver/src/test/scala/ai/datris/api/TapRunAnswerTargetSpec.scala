package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.TapConfig
import ai.datris.util.TapScriptResult
import org.scalatest.funsuite.AnyFunSuite

/** E2E follow-up: the `POST /tap/run` answer's `targetPipeline` names the
  * pipeline the rows were loaded into (`TapScriptResult.loadedInto`, the
  * renamed pipeline when the run followed a rename of its target). */
class TapRunAnswerTargetSpec extends AnyFunSuite {

    private val tap = TapConfig(name = "t1", description = null, targetPipeline = "orders")

    test("a run that followed a rename reports the new name") {
        assert(TapAPIController.reportedTarget(tap, TapScriptResult(null, 3, null, loadedInto = "orders_v2")) == "orders_v2")
    }

    test("a run that fed nothing (or no rename) reports the tap's target, as before") {
        assert(TapAPIController.reportedTarget(tap, TapScriptResult(null, 0, null)) == "orders")
        assert(TapAPIController.reportedTarget(tap, null) == "orders")
    }
}
