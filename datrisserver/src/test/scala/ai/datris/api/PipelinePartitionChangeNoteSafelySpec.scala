package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import org.scalatest.funsuite.AnyFunSuite

/** The partitionBy change note on save is advisory: when working it out
  * throws, the save (already written) still answers, without the note. */
class PipelinePartitionChangeNoteSafelySpec extends AnyFunSuite {

    test("a note that throws gives None instead of failing the save") {
        assert(PipelineAPIController.partitionChangeNoteSafely("p", throw new IllegalStateException("boom")).isEmpty)
    }

    test("a note that works is returned as it is") {
        assert(PipelineAPIController.partitionChangeNoteSafely("p", Some("note")) == Some("note"))
        assert(PipelineAPIController.partitionChangeNoteSafely("p", None).isEmpty)
    }
}
