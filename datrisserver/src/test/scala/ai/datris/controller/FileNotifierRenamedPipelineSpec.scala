package ai.datris.controller

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import ai.datris.util.StatusUtil
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._
import scala.collection.mutable.ListBuffer

/** plans/stories/pipeline-rename-during-tap-run.md, D4 and lead ruling 2: a
  * file dropped under a pipeline name that was renamed is not loaded (the
  * object stays in the raw bucket, nothing follows the rename), and its
  * error names the new name the way the upload 409 does. With no single
  * live owner of the old name, or a listing that cannot be read, the plain
  * not-configured text is kept. */
class FileNotifierRenamedPipelineSpec extends AnyFunSuite {

    private class CapturingStatusUtil extends StatusUtil {
        val events = ListBuffer[(String, String, String)]()
        override def info(state: String, description: String): Unit = events += ((state, "info", description))
        override def warn(state: String, description: String): Unit = events += ((state, "warning", description))
        override def error(state: String, description: String): Unit = events += ((state, "error", description))
    }

    private def pipeline(name: String, previous: Seq[String] = Nil): PipelineConfig = PipelineConfig(
        name = name,
        previousNames = if (previous.isEmpty) null else new java.util.ArrayList[String](previous.asJava),
        source = Source(fileAttributes = FileAttributes(jsonAttributes = JsonAttributes()))
    )

    private def drop(all: () => Seq[PipelineConfig]): (DatrisException, CapturingStatusUtil) = {
        val su = new CapturingStatusUtil
        val notifier = new FileNotifier(su, (_: String, _: PipelineMetadata) => (), (_: String) => null, all)
        (intercept[DatrisException](notifier.process("oss-raw", "rn_p.tok.x.pipeline.json")), su)
    }

    test("a file dropped under a renamed pipeline's old name fails naming the pipeline that now has the name; nothing is loaded") {
        val (e, su) = drop(() => Seq(pipeline("rn_q", previous = Seq("rn_p")), pipeline("rn_other")))
        assert(e.getMessage == "Pipeline rn_p is not configured: the name rn_p now belongs to pipeline rn_q; nothing was loaded. Use rn_q.", e.getMessage)
        val errors = su.events.filter(_._2 == "error")
        assert(errors.size == 1 && errors.head._3.contains("now belongs to pipeline rn_q"), su.events.toString)
    }

    test("a chain names the current name") {
        val (e, _) = drop(() => Seq(pipeline("rn_r", previous = Seq("rn_p", "rn_q"))))
        assert(e.getMessage == "Pipeline rn_p is not configured: the name rn_p now belongs to pipeline rn_r; nothing was loaded. Use rn_r.", e.getMessage)
    }

    test("deleted, listed by two pipelines, or an unreadable listing: the plain not-configured text") {
        val plain = "Pipeline: rn_p is not configured in the NoSQL database"
        assert(drop(() => Seq(pipeline("rn_other")))._1.getMessage == plain)
        assert(drop(() => Seq(pipeline("rn_q1", previous = Seq("rn_p")), pipeline("rn_q2", previous = Seq("rn_p"))))._1.getMessage == plain)
        assert(drop(() => throw new RuntimeException("config store unreachable"))._1.getMessage == plain)
    }

    test("the drop is admitted on the pipeline its key names, after the key is parsed, around the archive write and the config read") {
        val su = new CapturingStatusUtil
        val order = ListBuffer[String]()
        var inside = false
        val notifier = new FileNotifier(
            su,
            (_: String, _: PipelineMetadata) => { order += ("archive inside=" + inside); () },
            (n: String) => { order += ("read " + n + " inside=" + inside); null },
            () => Nil
        )
        intercept[DatrisException](
            notifier.process(
                "oss-raw",
                "orders.tok.x.pipeline.json",
                (p: String, body: () => JobContext) => {
                    order += ("admit " + p)
                    inside = true
                    try body()
                    finally inside = false
                }
            )
        )
        assert(order.toList == List("admit orders", "archive inside=true", "read orders inside=true"), order.toString)
    }

    test("a key that cannot be attributed is never admitted") {
        val su = new CapturingStatusUtil
        var admitted = false
        val notifier = new FileNotifier(su, (_: String, _: PipelineMetadata) => (), (_: String) => null, () => Nil)
        intercept[DatrisException](notifier.process("oss-raw", "noprefixsingletoken", (_: String, b: () => JobContext) => { admitted = true; b() }))
        assert(!admitted)
    }
}
