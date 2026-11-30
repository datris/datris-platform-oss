package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisException, JobContext, PipelineConfig, PipelineMetadata, RowFunction}
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._
import scala.collection.mutable.ListBuffer

/** `Transformation.rowFunctionsRewriteRows` (asked by schema evolution before
  * an object store matches columns by name) agrees with the row function
  * stage it describes: true exactly when the stage runs a function, for every
  * type the stage knows, in any case, and false for a type it skips
  * (plans/stories/object-store-column-order-refusal-text.md). The stage is
  * run for real with no parameters, so a function it runs fails on its
  * parameter check before anything is fetched or called. */
class TransformationRowFunctionsSpec extends AnyFunSuite {

    private class Status extends StatusUtil {
        val lines: ListBuffer[String] = ListBuffer[String]()
        override def overrideProcessName(processName: String): Unit = ()
        override def info(state: String, description: String): Unit = lines += description
        override def warn(state: String, description: String): Unit = lines += description
        override def error(state: String, description: String): Unit = lines += description
    }

    private def config(fns: java.util.List[RowFunction]): PipelineConfig =
        PipelineConfig(name = "rowfn", transformation = ai.datris.model.Transformation(rowFunctions = fns))

    private def list(fns: RowFunction*): java.util.List[RowFunction] = new java.util.ArrayList[RowFunction](fns.asJava)

    /** True when the stage ran a row function (it failed on the missing
      * parameters), false when it skipped every entry. */
    private def stageRuns(cfg: PipelineConfig): Boolean = {
        val status = new Status
        val ctx = JobContext(
            pipelineToken = "rowfn",
            metadata = PipelineMetadata(cfg.name, "rows.csv", "/tmp/rows.csv", "pub-1", bulkUpload = false),
            data = null,
            config = cfg,
            pipelineProperties = null,
            state = null,
            thread = null,
            statusUtil = status
        )
        try {
            new Transformation(ctx).process()
            false
        } catch {
            case e: DatrisException if e.getMessage.contains("row function does not contain any parameters") => true
        }
    }

    test("the predicate is true exactly when the row function stage runs a function, for each type it knows and the ones it skips") {
        val types = Seq("javascript", "JavaScript", "JAVASCRIPT", "restEndpoint", "restendpoint", "RESTENDPOINT", "python", " javascript", "restEndpoint ", "")
        types.foreach { t =>
            val cfg = config(list(RowFunction(t, null)))
            assert(Transformation.rowFunctionsRewriteRows(cfg) == stageRuns(cfg), "type '" + t + "'")
        }
        assert(Transformation.rowFunctionsRewriteRows(config(list(RowFunction("restEndpoint", null)))))
        assert(!Transformation.rowFunctionsRewriteRows(config(list(RowFunction("python", null)))))
    }

    test("a skipped type before a known one still counts; an empty list, no list and no transformation do not") {
        val mixed = config(list(RowFunction("python", null), RowFunction("javascript", null)))
        assert(Transformation.rowFunctionsRewriteRows(mixed) && stageRuns(mixed))
        val empty = config(list())
        assert(!Transformation.rowFunctionsRewriteRows(empty) && !stageRuns(empty))
        val none = config(null)
        assert(!Transformation.rowFunctionsRewriteRows(none) && !stageRuns(none))
        assert(!Transformation.rowFunctionsRewriteRows(PipelineConfig(name = "rowfn")))
    }
}
