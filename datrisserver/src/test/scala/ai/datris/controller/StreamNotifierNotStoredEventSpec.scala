package ai.datris.controller

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.controller.StreamNotifierSeams.{notifier, SeamMissing, StoreLessStatusUtil}
import ai.datris.model._
import org.scalatest.funsuite.AnyFunSuite

import java.io.{ByteArrayInputStream, IOException, InputStream}
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import scala.collection.JavaConverters._

/** plans/stories/pipeline-rename-during-tap-run.md, review round 2, note 7:
  * a hand-off refused because the pipeline is not stored writes no status
  * event under the old name (a tap run then follows the rename and may
  * succeed; the upload route writes its own error status), so a followed
  * run leaves no "not configured" error row behind. Other failures still
  * write their end/error event. */
class StreamNotifierNotStoredEventSpec extends AnyFunSuite {

    private def payload(s: String): InputStream = new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8))

    test("a pipeline not stored: PipelineNotStoredException, and no status event at all") {
        val su = new StoreLessStatusUtil(new ConcurrentHashMap[String, String]())
        val sn = notifier(su, (_: String) => null, (_: String, _: PipelineMetadata) => ()).getOrElse(fail(SeamMissing))
        intercept[PipelineNotStoredException](sn.process(payload("""[{"id":1}]"""), 10L, "tap-t.json", "rn_p", null, null))
        assert(su.events.isEmpty, "no status row under the old name: " + su.events)
    }

    test("any other failure before the job still writes one end/error event") {
        val su = new StoreLessStatusUtil(new ConcurrentHashMap[String, String]())
        val cfg = PipelineConfig(name = "rn_p", source = Source(fileAttributes = FileAttributes(jsonAttributes = JsonAttributes())))
        val sn = notifier(su, (_: String) => cfg, (_: String, _: PipelineMetadata) => ()).getOrElse(fail(SeamMissing))
        val failing = new InputStream { override def read(): Int = throw new IOException("disk full") }
        intercept[DatrisException](sn.process(failing, 10L, "tap-t.json", "rn_p", null, null))
        assert(su.events.asScala.count(_._2 == "error") == 1, su.events.toString)
    }
}
