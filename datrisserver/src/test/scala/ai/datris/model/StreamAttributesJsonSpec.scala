package ai.datris.model

import com.fasterxml.jackson.databind.{DeserializationFeature, ObjectMapper}
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule
import com.google.gson.Gson
import org.scalatest.funsuite.AnyFunSuite

/** A pipeline definition with `source.streamAttributes` (a Kafka-fed
  * pipeline) must parse through the mapper Spring uses for request bodies:
  * ParameterNamesModule, no Scala module. A one-field case class is ambiguous
  * to that mapper unless its constructor is marked as a property creator. */
class StreamAttributesJsonSpec extends AnyFunSuite {

    private val mapper = new ObjectMapper()
        .registerModule(new ParameterNamesModule())
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private val definition =
        """{"name":"orders","source":{"streamAttributes":{"type":"kafka"},
          |"fileAttributes":{"jsonAttributes":{"encoding":"UTF-8"}},
          |"schemaProperties":{"fields":[{"name":"id","type":"bigint"}]}}}""".stripMargin

    test("streamAttributes parses on its own") {
        assert(mapper.readValue("""{"type":"kafka"}""", classOf[StreamAttributes]).`type` == "kafka")
    }

    test("a Kafka-fed pipeline definition parses as a request body") {
        val cfg = mapper.readValue(definition, classOf[PipelineConfig])
        assert(cfg.source.streamAttributes != null)
        assert(cfg.source.streamAttributes.`type` == "kafka")
    }

    test("a definition without streamAttributes leaves it null") {
        val cfg = mapper.readValue("""{"name":"p","source":{}}""", classOf[PipelineConfig])
        assert(cfg.source.streamAttributes == null)
    }

    // Storage and API responses serialize pipeline definitions with Gson.
    test("the stored form is unchanged: {\"type\":...} through Gson") {
        assert(new Gson().toJson(StreamAttributes("kafka")) == """{"type":"kafka"}""")
        assert(new Gson().fromJson("""{"type":"kafka"}""", classOf[StreamAttributes]).`type` == "kafka")
    }
}
