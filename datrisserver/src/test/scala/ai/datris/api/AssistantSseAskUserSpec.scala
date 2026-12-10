package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.util.AgentLoop
import com.google.gson.{JsonArray, JsonParser}
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

import scala.collection.JavaConverters._

/** Story: Assistant structured question cards (plans/stories/assistant-question-cards.md),
  * Step 3: `LoopEvent.AskUser(id, questions)` goes onto the wire as SSE event
  * `ask_user {type,id,questions}`. */
class AssistantSseAskUserSpec extends AnyFunSuite {

    private class CapturingEmitter extends SseEmitter {
        val frames = scala.collection.mutable.ListBuffer.empty[String]
        override def send(builder: SseEmitter.SseEventBuilder): Unit =
            frames += builder.build().asScala.map(_.getData.toString).mkString
    }

    private val questionsJson: String =
        """[{"header":"Source","question":"Which weather API?","multiSelect":false,
          |  "options":[{"label":"Open-Meteo","description":"Free, no key"},{"label":"NWS","description":"US only"}]},
          | {"header":"Schedule","question":"How often?","multiSelect":true,
          |  "options":[{"label":"Hourly","description":"Every hour"},{"label":"Daily","description":"Once a day"}]}]""".stripMargin

    test("AskUser is emitted as an ask_user SSE event with id and questions round-tripped") {
        val questions: JsonArray = JsonParser.parseString(questionsJson).getAsJsonArray
        val em = new CapturingEmitter
        val ok = AssistantSseSupport.emitLoopEvent(em, AgentLoop.LoopEvent.AskUser("toolu_9", questions))
        assert(ok)
        val frame = em.frames.mkString
        assert(frame.contains("event:ask_user"), s"no ask_user event name: $frame")
        val json = frame.substring(frame.indexOf('{'), frame.lastIndexOf('}') + 1)
        val o = JsonParser.parseString(json).getAsJsonObject
        assert(o.get("type").getAsString == "ask_user")
        assert(o.get("id").getAsString == "toolu_9")
        assert(o.get("questions").isJsonArray)
        assert(o.getAsJsonArray("questions") == JsonParser.parseString(questionsJson).getAsJsonArray)
    }

    // -------------------------------------------------------------------
    // Story: The Assistant's destination question also shows the supported
    // destinations that are not set up on this install
    // (plans/stories/assistant-destination-card-not-set-up.md), Acceptance
    // bullets 4-5. The Assistant chat sink runs the AskUser questions through
    // `AssistantAPIController.destinationQuestionExtras` (reached via
    // [[DestinationCardReflect]]) before `emitLoopEvent`; the other chats
    // call `emitLoopEvent` directly and must never carry `notSetUp`.

    private val destinationJson: String =
        """[{"header":"Destination","question":"Where should the rows land?","multiSelect":false,"kind":"destination",
          |  "options":[{"label":"MongoDB","description":"d"},{"label":"PostgreSQL","description":"d"},
          |             {"label":"Object store","description":"d"},{"label":"Live Read","description":"d"}]}]""".stripMargin

    private def frameOf(questions: JsonArray): String = {
        val em = new CapturingEmitter
        assert(AssistantSseSupport.emitLoopEvent(em, AgentLoop.LoopEvent.AskUser("toolu_d", questions)))
        em.frames.mkString
    }

    private def questionsIn(frame: String): JsonArray = {
        val json = frame.substring(frame.indexOf('{'), frame.lastIndexOf('}') + 1)
        JsonParser.parseString(json).getAsJsonObject.getAsJsonArray("questions")
    }

    test("destination card: the ask_user frame for an enriched question carries kind and notSetUp") {
        val enriched = DestinationCardReflect.extras(JsonParser.parseString(destinationJson).getAsJsonArray, Seq("mongodb", "postgres", "objectstore"))
        val frame = frameOf(enriched)
        assert(frame.contains("event:ask_user"), frame)
        val q = questionsIn(frame).get(0).getAsJsonObject
        assert(q.has("kind") && q.get("kind").getAsString == "destination", s"kind on the wire: $q")
        assert(q.has("notSetUp") && q.get("notSetUp").isJsonArray, s"notSetUp on the wire: $q")
        val names = q.getAsJsonArray("notSetUp").asScala.map(_.getAsJsonObject.get("name").getAsString).toList
        assert(names == List("snowflake", "databricks", "sqlserver"), s"$q")
        q.getAsJsonArray("notSetUp").asScala.map(_.getAsJsonObject).foreach { e =>
            assert(e.has("label") && e.has("needs"), s"each entry is {name, label, needs}: $e")
        }
    }

    test("destination card: the frame for a plain question is byte-for-byte today's") {
        val plain = JsonParser.parseString(questionsJson).getAsJsonArray
        val today = frameOf(plain.deepCopy())
        val passed = DestinationCardReflect.extras(plain.deepCopy(), Seq("mongodb", "postgres", "objectstore"))
        assert(frameOf(passed) == today, "a plain question must go out unchanged")
    }

    test("pin: other chats: an AskUser passed through emitLoopEvent without the Assistant sink carries no notSetUp") {
        val frame = frameOf(JsonParser.parseString(destinationJson).getAsJsonArray)
        assert(!frame.contains("notSetUp"), s"emitLoopEvent itself must never enrich: $frame")
        assert(questionsIn(frame) == JsonParser.parseString(destinationJson).getAsJsonArray, "emitLoopEvent passes questions through as given")
    }
}
