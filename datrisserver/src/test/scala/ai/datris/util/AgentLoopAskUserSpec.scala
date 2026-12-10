package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.AssistantAPIController
import com.google.gson.{JsonArray, JsonObject, JsonParser}
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

/** Story: Assistant structured question cards (plans/stories/assistant-question-cards.md),
  * Steps 1-2 and 8.
  *
  *  `AgentLoop.askUserQuestionsOf(input)` validates and normalises an `ask_user`
  *  call: 1-4 questions, 2-8 options each, non-empty header/question/label,
  *  header clipped to 12 chars, `multiSelect` defaulting to false. A malformed
  *  call is a `Left` (error tool result, no card).
  *
  *  The tool definition is read through the companion object so the spec can
  *  reach it, same as `KeepOrScratchRule`:
  *
  *  {{{
  *  object AssistantAPIController {
  *      private[datris] def syntheticAskUserToolDef(): JsonObject
  *  }
  *  }}}
  */
class AgentLoopAskUserSpec extends AnyFunSuite {

    private def obj(json: String): JsonObject = JsonParser.parseString(json).getAsJsonObject

    private def opt(label: String, desc: String = "d"): String =
        s"""{"label":"$label","description":"$desc"}"""

    private def q(header: String, nOpts: Int = 2, multi: Option[Boolean] = None): String = {
        val opts = (1 to nOpts).map(i => opt(s"Option $i")).mkString(",")
        val m = multi.map(b => s""","multiSelect":$b""").getOrElse("")
        s"""{"header":"$header","question":"Which $header?","options":[$opts]$m}"""
    }

    private def input(qs: String*): JsonObject = obj(s"""{"questions":[${qs.mkString(",")}]}""")

    private def questionsOf(a: JsonArray): List[JsonObject] = a.asScala.map(_.getAsJsonObject).toList

    test("the synthetic tool name is ask_user") {
        assert(AgentLoop.SyntheticAskUserTool == "ask_user")
    }

    test("a valid input is Right with multiSelect defaulted to false") {
        val r = AgentLoop.askUserQuestionsOf(input(q("Source"), q("Schedule", 4, Some(true))))
        assert(r.isRight, s"expected Right, got $r")
        val qs = questionsOf(r.toOption.get)
        assert(qs.size == 2)
        assert(qs.head.get("header").getAsString == "Source")
        assert(qs.head.get("question").getAsString == "Which Source?")
        assert(qs.head.has("multiSelect"), "multiSelect must be present after normalisation")
        assert(!qs.head.get("multiSelect").getAsBoolean, "multiSelect defaults to false")
        assert(qs(1).get("multiSelect").getAsBoolean)
        val opts = qs.head.getAsJsonArray("options").asScala.map(_.getAsJsonObject).toList
        assert(opts.map(_.get("label").getAsString) == List("Option 1", "Option 2"))
        assert(opts.forall(_.get("description").getAsString == "d"))
        assert(qs(1).getAsJsonArray("options").size == 4)
    }

    test("one question and four questions are both accepted") {
        assert(AgentLoop.askUserQuestionsOf(input(q("A"))).isRight)
        assert(AgentLoop.askUserQuestionsOf(input(q("A"), q("B"), q("C"), q("D"))).isRight)
    }

    test("five questions is Left") {
        val r = AgentLoop.askUserQuestionsOf(input(q("A"), q("B"), q("C"), q("D"), q("E")))
        assert(r.isLeft, s"expected Left, got $r")
        assert(r.left.toOption.get.nonEmpty, "the validation message must not be empty")
    }

    test("zero questions or a missing questions array is Left") {
        assert(AgentLoop.askUserQuestionsOf(input()).isLeft)
        assert(AgentLoop.askUserQuestionsOf(obj("{}")).isLeft)
        assert(AgentLoop.askUserQuestionsOf(obj("""{"questions":"pick one"}""")).isLeft)
    }

    test("one option is Left") {
        assert(AgentLoop.askUserQuestionsOf(input(q("Source", nOpts = 1))).isLeft)
    }

    test("no options is Right: a free-text question") {
        val noOpts = s"""{"header":"Locations","question":"Which places?"}"""
        val r = AgentLoop.askUserQuestionsOf(input(noOpts))
        assert(r.isRight)
        val nq = r.toOption.get.get(0).getAsJsonObject
        assert(nq.getAsJsonArray("options").size == 0)
        assert(!nq.get("multiSelect").getAsBoolean)
        val emptyOpts = s"""{"header":"Locations","question":"Which places?","options":[]}"""
        assert(AgentLoop.askUserQuestionsOf(input(emptyOpts)).isRight)
    }

    test("seven and eight options are Right: every destination fits on one card") {
        val r7 = AgentLoop.askUserQuestionsOf(input(q("Destination", nOpts = 7)))
        assert(r7.isRight, s"expected Right, got $r7")
        assert(questionsOf(r7.toOption.get).head.getAsJsonArray("options").size == 7)
        assert(AgentLoop.askUserQuestionsOf(input(q("Destination", nOpts = 8))).isRight)
    }

    test("nine options is Left and the message names 2-8") {
        val r = AgentLoop.askUserQuestionsOf(input(q("Source", nOpts = 9)))
        assert(r.isLeft, s"expected Left, got $r")
        assert(r.left.toOption.get.contains("2-8"), s"message must name 2-8: $r")
    }

    test("a missing header is Left") {
        val noHeader = s"""{"question":"Which source?","options":[${opt("A")},${opt("B")}]}"""
        assert(AgentLoop.askUserQuestionsOf(input(noHeader)).isLeft)
    }

    test("an empty header, question or option label is Left") {
        assert(AgentLoop.askUserQuestionsOf(input(q("  "))).isLeft)
        val noQuestion = s"""{"header":"Source","question":"","options":[${opt("A")},${opt("B")}]}"""
        assert(AgentLoop.askUserQuestionsOf(input(noQuestion)).isLeft)
        val emptyLabel = s"""{"header":"Source","question":"Which?","options":[${opt("")},${opt("B")}]}"""
        assert(AgentLoop.askUserQuestionsOf(input(emptyLabel)).isLeft)
    }

    test("a header longer than 12 chars is clipped to 12") {
        val r = AgentLoop.askUserQuestionsOf(input(q("DestinationChoice")))
        assert(r.isRight, s"a long header is clipped, not rejected: $r")
        val h = questionsOf(r.toOption.get).head.get("header").getAsString
        assert(h.length == 12)
        assert(h == "DestinationC")
    }

    test("a header clipped at a space carries no trailing space") {
        val r = AgentLoop.askUserQuestionsOf(input(q("Destination database")))
        assert(r.isRight, s"a long header is clipped, not rejected: $r")
        assert(questionsOf(r.toOption.get).head.get("header").getAsString == "Destination")
    }

    // ---------------------------------------------------------- tool def ---

    private lazy val toolDef: JsonObject = AssistantAPIController.syntheticAskUserToolDef()

    test("tool def is named ask_user and has a description") {
        assert(toolDef.get("name").getAsString == "ask_user")
        assert(toolDef.has("description") && toolDef.get("description").getAsString.nonEmpty)
    }

    test("tool def input_schema requires exactly questions") {
        val schema = toolDef.getAsJsonObject("input_schema")
        assert(schema.get("type").getAsString == "object")
        val req = schema.getAsJsonArray("required").asScala.map(_.getAsString).toList
        assert(req == List("questions"))
        val questions = schema.getAsJsonObject("properties").getAsJsonObject("questions")
        assert(questions.get("type").getAsString == "array")
        assert(questions.get("minItems").getAsInt == 1)
        assert(questions.get("maxItems").getAsInt == 4)
    }

    test("tool def question items require header and question; options are optional (2-8 when given)") {
        val item = toolDef.getAsJsonObject("input_schema").getAsJsonObject("properties")
            .getAsJsonObject("questions").getAsJsonObject("items")
        val req = item.getAsJsonArray("required").asScala.map(_.getAsString).toSet
        assert(Set("header", "question").subsetOf(req))
        assert(!req.contains("options"), "options are optional: none means a free-text question")
        assert(!req.contains("multiSelect"), "multiSelect is optional (default false)")
        val props = item.getAsJsonObject("properties")
        assert(props.getAsJsonObject("multiSelect").get("type").getAsString == "boolean")
        val options = props.getAsJsonObject("options")
        assert(options.get("minItems").getAsInt == 2)
        assert(options.get("maxItems").getAsInt == 8)
        assert(options.get("description").getAsString.startsWith("2-8 "), "options description must say 2-8")
        val optProps = options.getAsJsonObject("items").getAsJsonObject("properties")
        assert(optProps.has("label") && optProps.has("description"))
    }

    // -------------------------------------------------------------------
    // Story: Assistant cards: Clear all on rule proposals, exclusive "None"
    // on multi-select questions (plans/stories/assistant-card-clear-all-exclusive-option.md),
    // Acceptance bullet 4. `askUserQuestionsOf` carries `exclusive` through
    // only when it is boolean `true`; the tool def gains an optional boolean
    // `exclusive` option property and the description says so.

    private def exclusiveOpts(exclusiveJson: Option[String]): List[JsonObject] = {
        val ex = exclusiveJson.map(v => s""","exclusive":$v""").getOrElse("")
        val qj = s"""{"header":"Extras","question":"Which extras?","multiSelect":true,"options":[""" +
            s"""{"label":"None","description":"d"$ex},${opt("A")},${opt("B")}]}"""
        val r = AgentLoop.askUserQuestionsOf(input(qj))
        assert(r.isRight, s"expected Right, got $r")
        questionsOf(r.toOption.get).head.getAsJsonArray("options").asScala.map(_.getAsJsonObject).toList
    }

    test("exclusive: an option with exclusive true comes out with exclusive true") {
        val opts = exclusiveOpts(Some("true"))
        val none = opts.head
        assert(none.has("exclusive"), s"exclusive must be carried through: $none")
        val e = none.get("exclusive")
        assert(e.isJsonPrimitive && e.getAsJsonPrimitive.isBoolean && e.getAsBoolean, s"exclusive must be boolean true: $none")
        assert(!opts(1).has("exclusive") && !opts(2).has("exclusive"), s"other options carry no exclusive key: $opts")
    }

    test("exclusive: false, the string \"true\", null or no key comes out without the key") {
        for (v <- List(Some("false"), Some("\"true\""), Some("null"), None)) {
            val none = exclusiveOpts(v).head
            assert(!none.has("exclusive"), s"exclusive=$v must be dropped: $none")
            assert(none.get("label").getAsString == "None")
        }
    }

    private def optionItemSchema: JsonObject =
        toolDef.getAsJsonObject("input_schema").getAsJsonObject("properties")
            .getAsJsonObject("questions").getAsJsonObject("items")
            .getAsJsonObject("properties").getAsJsonObject("options").getAsJsonObject("items")

    test("exclusive: tool def option properties include exclusive of type boolean, not required") {
        val props = optionItemSchema.getAsJsonObject("properties")
        assert(props.has("exclusive"), s"option properties must include exclusive: $props")
        assert(props.getAsJsonObject("exclusive").get("type").getAsString == "boolean")
        val req = optionItemSchema.getAsJsonArray("required").asScala.map(_.getAsString).toSet
        assert(!req.contains("exclusive"), s"exclusive must not be required: $req")
        assert(Set("label", "description").subsetOf(req), "label and description stay required")
    }

    test("exclusive: the tool description mentions exclusive") {
        val d = toolDef.get("description").getAsString
        assert(d.contains("exclusive"), s"tool description must contain exclusive:\n$d")
    }

    // -------------------------------------------------------------------
    // Story: The Assistant's destination question also shows the supported
    // destinations that are not set up on this install
    // (plans/stories/assistant-destination-card-not-set-up.md), Acceptance
    // bullet 1. `askUserQuestionsOf` keeps `kind` only when it is the string
    // "destination"; any other value is dropped without failing the call.
    // The tool def gains an optional `kind` with enum ["destination"].

    private def kindQuestion(kindJson: Option[String]): JsonObject = {
        val k = kindJson.map(v => s""","kind":$v""").getOrElse("")
        val qj = s"""{"header":"Destination","question":"Where should it land?","options":[${opt("MongoDB")},${opt("PostgreSQL")}]$k}"""
        val r = AgentLoop.askUserQuestionsOf(input(qj))
        assert(r.isRight, s"kind=$kindJson must not fail the call: $r")
        questionsOf(r.toOption.get).head
    }

    test("kind: \"destination\" comes out as kind: \"destination\"") {
        val nq = kindQuestion(Some("\"destination\""))
        assert(nq.has("kind"), s"kind must be carried through: $nq")
        val k = nq.get("kind")
        assert(k.isJsonPrimitive && k.getAsJsonPrimitive.isString && k.getAsString == "destination", s"kind must be the string destination: $nq")
    }

    test("kind: \"source\", 7, null or no key comes out without the key and the call is still Right") {
        for (v <- List(Some("\"source\""), Some("7"), Some("null"), None, Some("[\"destination\"]"), Some("{\"x\":1}"))) {
            val nq = kindQuestion(v)
            assert(!nq.has("kind"), s"kind=$v must be dropped: $nq")
            assert(nq.get("header").getAsString == "Destination")
        }
    }

    private def questionItemSchema: JsonObject =
        toolDef.getAsJsonObject("input_schema").getAsJsonObject("properties")
            .getAsJsonObject("questions").getAsJsonObject("items")

    test("kind: the tool def lists kind with enum [\"destination\"] and does not require it") {
        val props = questionItemSchema.getAsJsonObject("properties")
        assert(props.has("kind"), s"question properties must include kind: $props")
        val kind = props.getAsJsonObject("kind")
        assert(kind.get("type").getAsString == "string", s"kind is a string: $kind")
        val enumVals = kind.getAsJsonArray("enum").asScala.map(_.getAsString).toList
        assert(enumVals == List("destination"), s"enum must be exactly [destination]: $kind")
        val req = questionItemSchema.getAsJsonArray("required").asScala.map(_.getAsString).toSet
        assert(!req.contains("kind"), s"kind must not be required: $req")
    }
}
