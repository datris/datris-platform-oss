package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.util.AgentLoop
import com.google.gson.{JsonArray, JsonObject, JsonParser}
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

/** Story: The Assistant's destination question also shows the supported
  * destinations that are not set up on this install
  * (plans/stories/assistant-destination-card-not-set-up.md), review
  * follow-ups: the Assistant chat sink's mapping is a companion seam
  * (`assistantSinkEvent`) that only the Assistant sink calls, with the
  * availability the request's prompt was built from; and the prompt's two
  * new sentences are pinned word for word. */
class AssistantDestinationSinkSpec extends AnyFunSuite {

    private val Three = Seq("mongodb", "postgres", "objectstore")

    private val destinationJson =
        """[{"header":"Destination","question":"Where should it land?","multiSelect":false,"kind":"destination",
          |  "options":[{"label":"MongoDB","description":"m"},{"label":"PostgreSQL","description":"p"}]}]""".stripMargin

    private lazy val source: String = {
        val f = Seq(
            new java.io.File("datrisserver/src/main/scala/ai/datris/api/AssistantAPIController.scala"),
            new java.io.File("src/main/scala/ai/datris/api/AssistantAPIController.scala")
        ).find(_.isFile).getOrElse(fail("AssistantAPIController.scala not found"))
        val src = scala.io.Source.fromFile(f)
        try src.mkString
        finally src.close()
    }

    test("assistantSinkEvent enriches an AskUser with notSetUp from the availability it is given") {
        val in = JsonParser.parseString(destinationJson).getAsJsonArray
        val out = AssistantAPIController.assistantSinkEvent(AgentLoop.LoopEvent.AskUser("toolu_1", in), Three)
        out match {
            case AgentLoop.LoopEvent.AskUser(id, qs) =>
                assert(id == "toolu_1")
                val q = qs.get(0).getAsJsonObject
                assert(q.get("kind").getAsString == "destination")
                val names = q.getAsJsonArray("notSetUp").asScala.map(_.getAsJsonObject.get("name").getAsString).toList
                assert(names == List("snowflake", "databricks", "sqlserver"))
            case other => fail("expected AskUser, got " + other)
        }
        assert(!in.get(0).getAsJsonObject.has("notSetUp"), "the event's own questions are not mutated")
    }

    test("assistantSinkEvent uses exactly the availability passed in (no second read)") {
        val in = JsonParser.parseString(destinationJson).getAsJsonArray
        val out = AssistantAPIController.assistantSinkEvent(AgentLoop.LoopEvent.AskUser("t", in), Seq("mongodb", "postgres", "snowflake"))
        val q = out.asInstanceOf[AgentLoop.LoopEvent.AskUser].questions.get(0).getAsJsonObject
        val names = q.getAsJsonArray("notSetUp").asScala.map(_.getAsJsonObject.get("name").getAsString).toList
        assert(names == List("objectstore", "databricks", "sqlserver"))
    }

    test("assistantSinkEvent returns every other event by reference") {
        val events: Seq[AgentLoop.LoopEvent] = Seq(
            AgentLoop.LoopEvent.InputDelta("a", 3),
            AgentLoop.LoopEvent.ToolUseComplete("b", "list_taps", new JsonObject()),
            AgentLoop.LoopEvent.ToolResult("c", "list_taps", "[]", isError = false),
            AgentLoop.LoopEvent.SecretRequest("d", "s", List("k"), "r"),
            AgentLoop.LoopEvent.RuleProposal("e", "data_quality", "p", new JsonArray())
        )
        events.foreach(e => assert(AssistantAPIController.assistantSinkEvent(e, Three) eq e, e.toString))
    }

    test("the chat sink emits through assistantSinkEvent with the prompt's availability, read once per request") {
        assert(source.contains("AssistantAPIController.assistantSinkEvent(evt, structuredDests)"), "the sink must map events through the seam")
        assert(
            source.contains("buildSystemPrompt(workflowReference, env.environment, structuredDests, catalogAccess)"),
            "the prompt must be built from the same availability"
        )
        val reads = "availableStructuredDestinations\\(\\)".r.findAllIn(source).size
        assert(reads == 1, s"availability must be read once per request (found $reads reads)")
    }

    test("the not-set-up sentences are pinned word for word and end the destination rule for every availability set") {
        val expected =
            " On a question card, set `kind: \"destination\"` on the question that asks where the data should land, and on no other question." +
                " The card may also show destinations that are supported but not set up on this install: never list or offer them yourself, and when the user asks for one, say it must be set up under Configuration first."
        assert(AssistantAPIController.DestinationKindRule == expected)
        for (dests <- Seq(Three, Seq("postgres"), Seq("objectstore"), Seq("mongodb", "postgres", "objectstore", "snowflake", "databricks", "sqlserver"))) {
            val text = AssistantAPIController.destinationDefaultsRule(dests)
            assert(text.endsWith(expected), s"rule for $dests must end with the fixed sentences:\n$text")
            assert(text.indexOf("not set up") == text.lastIndexOf("not set up"), s"the sentence appears once for $dests")
        }
    }
}
