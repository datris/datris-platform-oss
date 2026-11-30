package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.util.ObjectStoreQueryUtil.QueryResult
import com.google.gson.{JsonObject, JsonParser}
import org.scalatest.funsuite.AnyFunSuite

import java.util.{ArrayList => JArrayList, HashMap => JHashMap, List => JList, Map => JMap}

/** Story: Iceberg in MCP tools, wizard and prompt wording — story-3 handoff.
  *
  *  `QueryAPIController.queryObjectStore` hand-builds its response map, so the
  *  `snapshotId` / `snapshotTimestamp` that `ObjectStoreQueryUtil.QueryResult`
  *  already carries never leave the server. The controller needs a live config
  *  DB and an API-key validator to reach that code, so the map + Gson step must
  *  be lifted into a seam this spec drives directly:
  *
  *  {{{
  *  object QueryAPIController {
  *      // Exactly the JSON body POST /api/v1/query/objectstore returns for a
  *      // successful read: 8 keys (pipeline, path, format, columns, results,
  *      // count, snapshotId, snapshotTimestamp), serializeNulls so parquet and
  *      // ORC results emit an explicit null for both snapshot fields rather
  *      // than omitting them. snapshotId is emitted as a JSON STRING of decimal
  *      // digits (Long.toString), never a JSON number: real Iceberg ids exceed
  *      // 2^53 and a browser cannot round-trip them as numbers. QueryResult
  *      // keeps the Long internally.
  *      private[api] def objectStoreResponseJson(pipeline: String, result: QueryResult): String
  *  }
  *  }}}
  *
  *  and `queryObjectStore` must return that string as its 200 body.
  */
class QueryAPIControllerObjectStoreResponseSpec extends AnyFunSuite {

    private def cols(names: String*): JList[String] = {
        val l = new JArrayList[String](); names.foreach(l.add); l
    }

    private def rows(n: Int): JList[JMap[String, Any]] = {
        val l = new JArrayList[JMap[String, Any]]()
        (1 to n).foreach { i =>
            val m = new JHashMap[String, Any](); m.put("id", Integer.valueOf(i)); m.put("name", "row" + i); l.add(m)
        }
        l
    }

    private def parse(json: String): JsonObject = JsonParser.parseString(json).getAsJsonObject

    test("iceberg result: snapshotId is a JSON string of decimal digits and snapshotTimestamp an ISO instant") {
        val result = QueryResult(
            cols("id", "name"),
            rows(2),
            "s3a://bucket/orders",
            "iceberg",
            snapshotId = java.lang.Long.valueOf(8533883885102256461L),
            snapshotTimestamp = "2026-09-16T12:34:56Z"
        )
        val body = parse(QueryAPIController.objectStoreResponseJson("orders", result))

        assert(body.has("snapshotId"), body.toString)
        val id = body.get("snapshotId")
        assert(id.isJsonPrimitive && id.getAsJsonPrimitive.isString, "snapshotId must be a JSON string, got " + id.toString)
        assert(id.getAsString.matches("^\\d+$"), id.getAsString)
        assert(id.getAsString == java.lang.Long.valueOf(8533883885102256461L).toString)
        assert(body.get("snapshotTimestamp").getAsJsonPrimitive.isString)
        assert(body.get("snapshotTimestamp").getAsString == "2026-09-16T12:34:56Z")
    }

    test("parquet result: both snapshot fields are present as explicit JSON null") {
        val result = QueryResult(cols("id", "name"), rows(1), "s3a://bucket/orders", "parquet")
        val json = QueryAPIController.objectStoreResponseJson("orders", result)
        val body = parse(json)

        assert(body.has("snapshotId"), "snapshotId key must be present (serializeNulls): " + json)
        assert(body.get("snapshotId").isJsonNull, json)
        assert(body.has("snapshotTimestamp"), "snapshotTimestamp key must be present (serializeNulls): " + json)
        assert(body.get("snapshotTimestamp").isJsonNull, json)
    }

    test("orc result: same explicit nulls as parquet") {
        val body = parse(QueryAPIController.objectStoreResponseJson("orders", QueryResult(cols("id"), rows(0), "s3a://b/p", "orc")))
        assert(body.get("snapshotId").isJsonNull && body.get("snapshotTimestamp").isJsonNull, body.toString)
    }

    test("the six existing fields are unchanged around the two new ones") {
        val result = QueryResult(
            cols("id", "name"),
            rows(3),
            "s3a://bucket/orders",
            "iceberg",
            snapshotId = java.lang.Long.valueOf(42L),
            snapshotTimestamp = "2026-09-16T00:00:00Z"
        )
        val body = parse(QueryAPIController.objectStoreResponseJson("orders", result))

        assert(body.get("pipeline").getAsString == "orders")
        assert(body.get("path").getAsString == "s3a://bucket/orders")
        assert(body.get("format").getAsString == "iceberg")
        assert(body.getAsJsonArray("columns").size() == 2)
        assert(body.getAsJsonArray("results").size() == 3)
        assert(body.get("count").getAsInt == 3)
        assert(
            body.keySet().size() == 8,
            "expected exactly pipeline, path, format, columns, results, count, snapshotId, snapshotTimestamp; got " + body.keySet()
        )
    }

    // ------------------------------------------------------------------
    // Story: object-store-query-stray-files-error-text-fallback, lead ruling
    // B2 (Decision 2 reversed). A read that was retried with the format's
    // file ending carries `skippedFiles`, the number of non-hidden files the
    // filter left out; the body then has an additive `skippedFiles` number.
    // Without a retry the field is absent (not 0, not null), so the body is
    // byte-identical to v1.63.0's.
    //
    //   case class QueryResult(columns, rows, path, format,
    //       snapshotId: java.lang.Long = null, snapshotTimestamp: String = null,
    //       skippedFiles: java.lang.Integer = null)        // NEW, reached by reflection here

    /** v1.63.0's objectStoreResponseJson, verbatim. */
    private def v163Body(pipeline: String, result: QueryResult): String = {
        val gson = new com.google.gson.GsonBuilder().serializeNulls().create()
        val response = new java.util.LinkedHashMap[String, Any]()
        response.put("pipeline", pipeline)
        response.put("path", result.path)
        response.put("format", result.format)
        response.put("columns", result.columns)
        response.put("results", result.rows)
        response.put("count", result.rows.size())
        response.put("snapshotId", Option(result.snapshotId).map(_.toString).orNull)
        response.put("snapshotTimestamp", result.snapshotTimestamp)
        gson.toJson(response)
    }

    private def withSkipped(columns: JList[String], rs: JList[JMap[String, Any]], path: String, format: String, skipped: Int): QueryResult = {
        val ctor = classOf[QueryResult].getConstructors.find(_.getParameterCount == 7).getOrElse(
            fail("QueryResult has no skippedFiles field (added by the story)")
        )
        ctor.newInstance(columns, rs, path, format, null, null, Integer.valueOf(skipped)).asInstanceOf[QueryResult]
    }

    test("no retry: the body has no skippedFiles key and is byte-identical to v1.63.0's") {
        val results = Seq(
            QueryResult(cols("id", "name"), rows(2), "s3a://bucket/orders", "parquet"),
            QueryResult(cols("id"), rows(0), "s3a://b/p", "orc"),
            QueryResult(cols("id", "name"), rows(1), "s3a://bucket/t", "iceberg", java.lang.Long.valueOf(42L), "2026-09-16T00:00:00Z")
        )
        for (r <- results) {
            val json = QueryAPIController.objectStoreResponseJson("orders", r)
            assert(!parse(json).has("skippedFiles"), json)
            assert(json == v163Body("orders", r), json)
        }
        // A QueryResult built the new way with no retry (skippedFiles null).
        val ctor = classOf[QueryResult].getConstructors.find(_.getParameterCount == 7).getOrElse(
            fail("QueryResult has no skippedFiles field (added by the story)")
        )
        val none = ctor.newInstance(cols("id"), rows(1), "s3a://b/p", "parquet", null, null, null).asInstanceOf[QueryResult]
        val noneJson = QueryAPIController.objectStoreResponseJson("orders", none)
        assert(noneJson == v163Body("orders", none), noneJson)
    }

    test("a retried read: skippedFiles is a JSON number, and the other eight fields are unchanged") {
        val r = withSkipped(cols("id", "name"), rows(2), "s3a://bucket/orders", "parquet", 2)
        val body = parse(QueryAPIController.objectStoreResponseJson("orders", r))
        assert(body.has("skippedFiles"), body.toString)
        val n = body.get("skippedFiles")
        assert(n.isJsonPrimitive && n.getAsJsonPrimitive.isNumber && n.getAsInt == 2, n.toString)
        body.remove("skippedFiles")
        assert(body == parse(v163Body("orders", r)), body.toString)
    }

    test("a caller limited for taps keeps skippedFiles (restrictedObjectStoreResult copies the result)") {
        val r = withSkipped(cols("id", "_datris_tap_run"), rows(1), "s3a://bucket/orders", "parquet", 3)
        val m = r.getClass.getMethods.find(_.getName == "skippedFiles").get
        val copied = r.copy(columns = cols("id"))
        assert(m.invoke(copied) == Integer.valueOf(3))
        assert(parse(QueryAPIController.objectStoreResponseJson("orders", copied)).get("skippedFiles").getAsInt == 3)
    }
}
