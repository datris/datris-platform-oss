package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.gson.{JsonArray, JsonObject, JsonParser}
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

/** Story: The Assistant's destination question also shows the supported
  * destinations that are not set up on this install
  * (plans/stories/assistant-destination-card-not-set-up.md), Acceptance
  * bullets 2-3, Decisions D1-D4.
  *
  * `AssistantAPIController.destinationQuestionExtras(questions, available)`
  * is pure: it keeps `kind: "destination"` only on the first question whose
  * option labels match an available destination's display name, and attaches
  * `notSetUp: [{name, label, needs}]` = AllStructuredDestinations minus the
  * available ones minus any the model offered, in canonical order. `needs`
  * is `secret` for snowflake / databricks / sqlserver and `service` for
  * mongodb / postgres / objectstore. No Live Read entry, ever. Reached through
  * [[DestinationCardReflect]] so this spec compiles before the member exists.
  */
class AssistantDestinationQuestionSpec extends AnyFunSuite {

    private val Three = Seq("mongodb", "postgres", "objectstore")
    private val AllSix = Seq("mongodb", "postgres", "objectstore", "snowflake", "databricks", "sqlserver")

    private def q(header: String, labels: Seq[String], kind: Option[String] = Some("destination")): String = {
        val opts = labels.map(l => s"""{"label":"$l","description":"d"}""").mkString(",")
        val k = kind.map(v => s""","kind":"$v"""").getOrElse("")
        s"""{"header":"$header","question":"Where should $header go?","options":[$opts],"multiSelect":false$k}"""
    }

    private def arr(qs: String*): JsonArray = JsonParser.parseString(qs.mkString("[", ",", "]")).getAsJsonArray

    private def run(qs: JsonArray, available: Seq[String]): List[JsonObject] =
        DestinationCardReflect.extras(qs, available).asScala.map(_.getAsJsonObject).toList

    private def notSetUp(o: JsonObject): List[JsonObject] =
        if (!o.has("notSetUp")) Nil else o.getAsJsonArray("notSetUp").asScala.map(_.getAsJsonObject).toList

    private def names(o: JsonObject): List[String] = notSetUp(o).map(_.get("name").getAsString)

    private val CardLabels = Seq("MongoDB", "PostgreSQL", "Object store", "Live Read")

    // ------------------------------------------------------------ bullet 2 ---

    test("available [mongodb, postgres, objectstore]: the kind question gets snowflake, databricks, sqlserver in order, each with label and needs secret") {
        val out = run(arr(q("Destination", CardLabels)), Three)
        assert(out.size == 1)
        val dq = out.head
        assert(dq.has("kind") && dq.get("kind").getAsString == "destination", s"kind must be kept: $dq")
        assert(names(dq) == List("snowflake", "databricks", "sqlserver"), s"notSetUp names/order: $dq")
        notSetUp(dq).foreach { e =>
            val name = e.get("name").getAsString
            assert(e.get("label").getAsString == AssistantAPIController.destinationDisplayNames(name), s"label from destinationDisplayNames: $e")
            assert(e.get("needs").getAsString == "secret", s"$name needs a secret: $e")
        }
        // The model's options are untouched.
        val labels = dq.getAsJsonArray("options").asScala.map(_.getAsJsonObject.get("label").getAsString).toList
        assert(labels == CardLabels.toList)
    }

    test("available [postgres]: mongodb and objectstore come with needs service, no Live Read entry") {
        val out = run(arr(q("Destination", Seq("PostgreSQL", "Live Read"))), Seq("postgres"))
        val dq = out.head
        assert(dq.has("kind"), s"kind must be kept: $dq")
        assert(names(dq) == List("mongodb", "objectstore", "snowflake", "databricks", "sqlserver"), s"canonical order: $dq")
        val needs = notSetUp(dq).map(e => e.get("name").getAsString -> e.get("needs").getAsString).toMap
        assert(needs("mongodb") == "service" && needs("objectstore") == "service", needs)
        assert(needs("snowflake") == "secret" && needs("databricks") == "secret" && needs("sqlserver") == "secret", needs)
        assert(notSetUp(dq).find(_.get("name").getAsString == "objectstore").get.get("label").getAsString ==
            AssistantAPIController.destinationDisplayNames("objectstore"))
        val all = notSetUp(dq).flatMap(e => List(e.get("name").getAsString, e.get("label").getAsString)).map(_.toLowerCase)
        assert(!all.exists(s => s.contains("scratch") || s.contains("live read")), s"no Live Read chip: $all")
    }

    // ------------------------------------------------------------ bullet 3 ---

    test("all six available: no notSetUp key") {
        val out = run(arr(q("Destination", CardLabels)), AllSix)
        assert(!out.head.has("notSetUp"), s"nothing unavailable means no key: ${out.head}")
        assert(out.head.has("kind"), "kind is still kept on a qualifying question")
    }

    test("a kind question whose labels match no destination loses kind and gets nothing") {
        val out = run(arr(q("Schedule", Seq("Hourly", "Daily"))), Three)
        assert(!out.head.has("kind"), s"kind must be dropped: ${out.head}")
        assert(!out.head.has("notSetUp"), s"no notSetUp: ${out.head}")
        assert(out.head.get("header").getAsString == "Schedule")
    }

    test("a question without kind whose labels are MongoDB and PostgreSQL gets nothing") {
        val out = run(arr(q("Source", Seq("MongoDB", "PostgreSQL"), kind = None)), Three)
        assert(!out.head.has("kind") && !out.head.has("notSetUp"), s"untouched: ${out.head}")
    }

    test("two kind questions: only the first is enriched") {
        val out = run(arr(q("Destination", Seq("MongoDB", "PostgreSQL")), q("Backup", Seq("Object store", "PostgreSQL"))), Three)
        assert(out.size == 2)
        assert(out.head.has("kind") && names(out.head) == List("snowflake", "databricks", "sqlserver"), s"first: ${out.head}")
        assert(!out(1).has("notSetUp"), s"second must not be enriched: ${out(1)}")
        assert(!out(1).has("kind"), s"at most one question per card keeps kind: ${out(1)}")
    }

    test("a destination the model listed as an option is never also in notSetUp") {
        val out = run(arr(q("Destination", Seq("MongoDB", "PostgreSQL", "Snowflake"))), Seq("mongodb", "postgres"))
        val n = names(out.head)
        assert(!n.contains("snowflake"), s"offered Snowflake must not be a chip: $n")
        assert(n == List("objectstore", "databricks", "sqlserver"), s"rest in canonical order: $n")
    }

    test("label match is case-insensitive, ignores punctuation, and knows Postgres and Mongo") {
        for (labels <- Seq(Seq("mongo", "Other thing"), Seq("Postgres", "Other thing"), Seq("OBJECT-STORE", "Other thing"), Seq("PostgreSQL.", "Other"))) {
            val out = run(arr(q("Destination", labels)), Three)
            assert(out.head.has("kind"), s"$labels must match an available destination: ${out.head}")
            assert(names(out.head).nonEmpty, s"$labels: ${out.head}")
        }
    }

    test("the input array passed in is not mutated") {
        val input = arr(q("Destination", CardLabels), q("Schedule", Seq("Hourly", "Daily")), q("Source", Seq("MongoDB", "PostgreSQL"), kind = None))
        val before = input.deepCopy()
        run(input, Seq("postgres"))
        assert(input == before, s"input changed:\n$before\n->\n$input")
    }
}
