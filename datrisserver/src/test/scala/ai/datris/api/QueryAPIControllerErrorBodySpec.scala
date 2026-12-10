package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.model.DatrisException
import com.google.gson.{JsonObject, JsonParser}
import org.scalatest.funsuite.AnyFunSuite

/** Story: objectstore-endpoint-ssrf-and-error-bodies (B3).
  *
  *  The catch-all 500 paths in `QueryAPIController` (8 sites) and
  *  `PipelineAPIController` (4 sites) return
  *  `Throwables.getStackTraceAsString(e)` as the response body, which the MCP
  *  server's `_call` passes straight through to agents. The body must become a
  *  one-line JSON object built from the message only. Both controllers need a
  *  live config DB and an API-key validator to reach those catch blocks, so
  *  the body builder is lifted into ONE seam that this spec drives directly.
  *
  *  Pinned seam (shared by both controllers — PipelineAPIController calls the
  *  same `QueryAPIController.errorBody`; there is no second copy):
  *
  *  {{{
  *  object QueryAPIController {
  *      // Exactly the 500 body: {"error": "<e.getMessage>"}. Null-safe
  *      // (a null message still yields a string value, never "null" as JSON
  *      // null and never an empty body), quotes/backslashes/newlines escaped
  *      // so the result is always a single valid JSON line, and never a
  *      // stack frame. logger.error(getStackTraceAsString) stays as-is.
  *      private[api] def errorBody(e: Throwable): String
  *  }
  *  }}}
  */
class QueryAPIControllerErrorBodySpec extends AnyFunSuite with GlobalStateFixture {

    private def parse(json: String): JsonObject = JsonParser.parseString(json).getAsJsonObject

    private def thrownFromDatris(message: String): Throwable =
        // A real throw so the trace carries `at ai.datris.` frames.
        try { throw new DatrisException(message) }
        catch { case e: DatrisException => e }

    test("errorBody returns a JSON object with a single 'error' key holding the message") {
        val body = QueryAPIController.errorBody(thrownFromDatris("Iceberg read failed for pipeline orders"))
        val obj = parse(body)
        assert(obj.keySet().size() == 1, s"expected exactly one key 'error', got ${obj.keySet()}: $body")
        assert(obj.get("error").getAsString == "Iceberg read failed for pipeline orders", body)
    }

    test("errorBody never contains stack frames or the exception class name") {
        val e = thrownFromDatris("boom")
        val body = QueryAPIController.errorBody(e)
        assert(!body.contains("at ai.datris."), s"stack frames leaked into the body: $body")
        assert(!body.contains("\tat "), s"stack frames leaked into the body: $body")
        assert(!body.contains(classOf[DatrisException].getName), s"exception class name leaked into the body: $body")
        assert(!body.contains("\n"), s"body must be a single line: $body")
    }

    test("errorBody handles a null message without emitting JSON null or crashing") {
        val body = QueryAPIController.errorBody(new RuntimeException(null: String))
        val obj = parse(body)
        assert(obj.has("error"), body)
        assert(obj.get("error").isJsonPrimitive && obj.get("error").getAsJsonPrimitive.isString, s"'error' must be a JSON string: $body")
        assert(!body.contains("at ai.datris."), body)
    }

    test("errorBody escapes embedded double quotes and backslashes so the body stays valid JSON") {
        val message = """secret "prod/s3" not found at path C:\vault\secrets"""
        val body = QueryAPIController.errorBody(new RuntimeException(message))
        val obj = parse(body) // throws if the quotes were not escaped
        assert(obj.get("error").getAsString == message, body)
    }

    test("errorBody escapes embedded newlines so the body is a single line") {
        val body = QueryAPIController.errorBody(new RuntimeException("line one\nline two"))
        assert(!body.contains("\n"), s"raw newline leaked: $body")
        assert(parse(body).get("error").getAsString == "line one\nline two", body)
    }

    test("errorBody is message-only even when the exception has a cause with its own trace") {
        val cause = thrownFromDatris("root cause")
        val body = QueryAPIController.errorBody(new RuntimeException("wrapper", cause))
        assert(parse(body).get("error").getAsString == "wrapper", body)
        assert(!body.contains("at ai.datris."), body)
        assert(!body.contains("Caused by"), body)
    }

    // ------------------------------------------------------------------
    // Story: object-store-query-stray-files-error-text-fallback (gap 11,
    // Decision 3). `errorBody` and `jsonError` cut the message at the first
    // stack frame or "Driver stacktrace:", then cap it at 2,000 characters
    // (`DatabricksErrorText.stripStack`, extended, and `cap`). A message
    // with no frame and under the cap comes back whole, so the test above
    // ("escapes embedded newlines") is unchanged.

    private val Cap = 2000

    private def errorOf(body: String): String = parse(body).get("error").getAsString

    /** The shape of a Spark job failure's message (as seen from a local
      * Spark 3.5 read of a Parquet location holding README.md): the reason,
      * the executor's frames, then "Driver stacktrace:" and driver frames. */
    private val sparkLead =
        "Job aborted due to stage failure: Task 0 in stage 9.0 failed 1 times, most recent failure: Lost task 0.0 in stage 9.0 (TID 9) " +
            "(10.0.0.190 executor driver): java.lang.RuntimeException: file:/data/orders/README.md is not a Parquet file. " +
            "Expected magic number at tail, but found [120, 120, 120, 120]"
    private val sparkJobMessage =
        sparkLead +
            "\n\tat org.apache.parquet.hadoop.ParquetFileReader.readFooter(ParquetFileReader.java:565)" +
            "\n\tat org.apache.spark.sql.execution.datasources.parquet.ParquetFooterReader.readFooter(ParquetFooterReader.java:85)" +
            "\n\tat java.base/java.lang.Thread.run(Thread.java:840)" +
            "\n\nDriver stacktrace:" +
            "\n\tat org.apache.spark.scheduler.DAGScheduler.failJobAndIndependentStages(DAGScheduler.scala:2898)" +
            "\n\tat org.apache.spark.scheduler.DAGScheduler.$anonfun$abortStage$2(DAGScheduler.scala:2834)"

    test("a message with 'Driver stacktrace:' and frames keeps only the text before them") {
        val body = QueryAPIController.errorBody(new org.apache.spark.SparkException(sparkJobMessage))
        val error = errorOf(body)
        assert(error.trim == sparkLead, body)
        assert(!error.contains("Driver stacktrace"), body)
        assert(!error.contains("at org.apache"), body)
        assert(!body.contains("\n"), "still one line: " + body)

        // "Driver stacktrace:" with no tab-frame before it is a cut point too.
        val lead = "Job aborted due to stage failure: Task 3 in stage 1.0 failed 4 times, most recent failure: Lost task 3.3: ExecutorLostFailure"
        val noFrames = lead + "\nDriver stacktrace:\norg.apache.spark.scheduler.DAGScheduler.failJobAndIndependentStages(DAGScheduler.scala:2898)"
        val e2 = errorOf(QueryAPIController.errorBody(new RuntimeException(noFrames)))
        assert(e2.trim == lead, e2)
    }

    test("a two-line message without frames keeps both lines (PostgreSQL's Hint and Position survive)") {
        val pg = "ERROR: column \"amountt\" does not exist\n  Hint: Perhaps you meant to reference the column \"t.amount\".\n  Position: 8"
        assert(errorOf(QueryAPIController.errorBody(new RuntimeException(pg))) == pg)
        val detail = "ERROR: duplicate key value violates unique constraint \"orders_pkey\"\n  Detail: Key (id)=(7) already exists."
        assert(errorOf(QueryAPIController.errorBody(new RuntimeException(detail))) == detail)
        assert(errorOf(QueryAPIController.errorBody(new RuntimeException("line one\nline two"))) == "line one\nline two")
    }

    test("a line of ordinary prose that starts with 'at ' is not mistaken for a stack frame; a frame-shaped line is") {
        // Prose: "at" followed by words, no `pkg.Class.method(` shape.
        val prose = "The preview could not be built\nat least one load must succeed before the location has rows"
        assert(errorOf(QueryAPIController.errorBody(new RuntimeException(prose))) == prose)
        val prose2 = "Upload stopped\n  at line 12 of the file the value was not a number"
        assert(errorOf(QueryAPIController.errorBody(new RuntimeException(prose2))) == prose2)
        assert(errorOf(QueryAPIController.jsonError(prose)) == prose)
        // Frames as Throwables.getStackTraceAsString prints them (tab) and as
        // some libraries print them (four spaces).
        val tab = "Read failed\n\tat org.apache.hadoop.fs.s3a.S3AFileSystem.open(S3AFileSystem.java:1123)"
        assert(errorOf(QueryAPIController.errorBody(new RuntimeException(tab))) == "Read failed")
        val spaces = "Read failed\n    at org.apache.hadoop.fs.s3a.S3AFileSystem.open(S3AFileSystem.java:1123)"
        assert(errorOf(QueryAPIController.errorBody(new RuntimeException(spaces))) == "Read failed")
    }

    test("a message longer than the cap is cut and ends with ...") {
        val long = "Load failed: " + ("y" * 5000)
        val error = errorOf(QueryAPIController.errorBody(new RuntimeException(long)))
        assert(error.length <= Cap, "length " + error.length)
        assert(error.length >= Cap - 10, "cut at the 2,000-character cap, not shorter: length " + error.length)
        assert(error.endsWith("..."), error.takeRight(20))
        assert(error.startsWith("Load failed: yyy"), error.take(40))
        // At the cap exactly: unchanged.
        val exact = "z" * Cap
        assert(errorOf(QueryAPIController.errorBody(new RuntimeException(exact))) == exact)
        // Frames first, then the cap: a long lead before a frame is capped too.
        val both = ("w" * 3000) + "\n\tat org.apache.spark.Foo.bar(Foo.scala:1)"
        val e2 = errorOf(QueryAPIController.errorBody(new RuntimeException(both)))
        assert(e2.length <= Cap && e2.endsWith("...") && !e2.contains("at org.apache"), e2.takeRight(40))
    }

    test("a null message still yields the class name") {
        assert(errorOf(QueryAPIController.errorBody(new IllegalStateException())) == "IllegalStateException")
        assert(errorOf(QueryAPIController.errorBody(new RuntimeException(null: String))) == "RuntimeException")
    }

    test("jsonError trims the same way") {
        assert(errorOf(QueryAPIController.jsonError(sparkJobMessage)).trim == sparkLead)
        val long = "x" * 5000
        val capped = errorOf(QueryAPIController.jsonError(long))
        assert(capped.length <= Cap && capped.length >= Cap - 10 && capped.endsWith("..."), "length " + capped.length)
        val pg = "ERROR: syntax error at or near \"FORM\"\n  Position: 10"
        assert(errorOf(QueryAPIController.jsonError(pg)) == pg)
        assert(!QueryAPIController.jsonError(sparkJobMessage).contains("\n"))
        // A short warehouse message passes unchanged (the warehouse helpers
        // already cut and cap at 500 before calling jsonError).
        val (_, body) =
            QueryAPIController.snowflakeQueryError(new java.sql.SQLException("SQL compilation error:\nObject 'A.B.C' does not exist or not authorized."))
        assert(errorOf(body) == "SQL compilation error: Object 'A.B.C' does not exist or not authorized.", body)
    }

    test("jsonError trims on a route: POST /query/objectstore answers a bad limit with 400 and a trimmed message") {
        val saved = ai.datris.model.DatrisEnvironment.values
        GlobalStateFixture.installEnv(
            ai.datris.auth.ScopeDenialFixtures.auditEnv().copy(useApiKeys = false, useAuditLog = false)
        )
        try {
            val c = new QueryAPIController()
            def post(limit: String) = {
                val body = new java.util.LinkedHashMap[String, Any]()
                body.put("pipeline", "orders")
                body.put("limit", limit)
                c.queryObjectStore(null, body, null)
            }
            val framed = post("abc\nDriver stacktrace:\n\tat org.apache.spark.Foo.bar(Foo.scala:1)")
            assert(framed.getStatusCode.value == 400, framed.getStatusCode + " " + framed.getBody)
            assert(parse(framed.getBody).keySet().size() == 1, framed.getBody)
            val e1 = errorOf(framed.getBody)
            assert(e1.startsWith("limit must be an integer"), e1)
            assert(!e1.contains("Driver stacktrace") && !e1.contains("at org.apache"), e1)

            val long = post("9" * 10 + "x" * 5000)
            assert(long.getStatusCode.value == 400, long.getStatusCode + " " + long.getBody)
            val e2 = errorOf(long.getBody)
            assert(e2.length <= Cap && e2.endsWith("..."), "length " + e2.length)
        } finally GlobalStateFixture.installEnv(saved)
    }

    test("the 400 branches that return a DatrisException's message go through jsonError on the object-store and warehouse routes") {
        val src = new String(
            java.nio.file.Files.readAllBytes(
                Seq("src/main/scala/", "datrisserver/src/main/scala/").map(p => java.nio.file.Paths.get(p + "ai/datris/api/QueryAPIController.scala"))
                    .find(java.nio.file.Files.exists(_)).get
            ),
            java.nio.charset.StandardCharsets.UTF_8
        )
        for (route <- Seq("objectstore", "snowflake", "sqlserver", "databricks")) {
            val at = src.indexOf("logger.warn(\"query/" + route + ": \" + e.getMessage)")
            assert(at >= 0, "the DatrisException branch of /query/" + route + " was not found")
            val line = src.substring(at, src.indexOf('\n', src.indexOf('\n', at) + 1))
            assert(line.contains("jsonError(e.getMessage)"), "/query/" + route + " 400 body is built without jsonError: " + line.trim)
        }
    }

    // ------------------------------------------------------------------
    // Review round 1 (lead ruling A): the trim is linear in the message and
    // cannot overflow the stack, whatever the caller's text. Each call runs
    // on its own thread with a hard bound so a slow trim fails the case
    // instead of hanging the suite.

    private val TrimBoundMs = 2000L

    /** `f` on a daemon thread: its result, or a failure naming `label` when it
      * throws anything (StackOverflowError included) or runs past the bound. */
    private def bounded(label: String)(f: => String): String = {
        @volatile var out: Either[Throwable, String] = null
        val t = new Thread(() =>
            out =
                try Right(f)
                catch { case e: Throwable => Left(e) }
        )
        t.setDaemon(true)
        val start = System.nanoTime()
        t.start()
        t.join(TrimBoundMs)
        val tookMs = (System.nanoTime() - start) / 1000000L
        if (out == null) fail(label + ": did not finish within " + TrimBoundMs + " ms (still running)")
        out match {
            case Left(e) => fail(label + ": threw " + e.getClass.getName + " after " + tookMs + " ms")
            case Right(body) => body
        }
    }

    private def bothBodies(label: String, message: String): Seq[(String, String)] =
        Seq(
            ("errorBody " + label, bounded("errorBody " + label)(QueryAPIController.errorBody(new RuntimeException(message)))),
            ("jsonError " + label, bounded("jsonError " + label)(QueryAPIController.jsonError(message)))
        )

    test("the trim is linear: a long whitespace run before 'Driver stacktrace:' finishes fast, through errorBody and jsonError") {
        val message = "x" + (" " * 200000) + "y Driver stacktrace:"
        bothBodies("200,000 spaces", message).foreach { case (label, body) =>
            val error = errorOf(body)
            assert(error.length <= Cap, label + ": length " + error.length)
            assert(error.startsWith("x") && !error.contains("Driver stacktrace"), label + ": " + error.take(40))
        }
    }

    test("the trim cannot overflow the stack: a 100,000-segment dotted name after 'at ', with and without '('") {
        val dotted = "x\nat a" + (".a" * 100000)
        bothBodies("dotted name with (", dotted + "(").foreach { case (label, body) =>
            // frame-shaped: cut before it
            assert(errorOf(body) == "x", label + ": " + errorOf(body).take(60))
        }
        bothBodies("dotted name without (", dotted).foreach { case (label, body) =>
            // not a frame: the text, capped
            val error = errorOf(body)
            assert(error.length <= Cap && error.startsWith("x\nat a.a.a") && error.endsWith("..."), label + ": length " + error.length)
        }
    }

    test("a message that is only a stack trace: errorBody answers the class's simple name, jsonError 'Request failed'") {
        val onlyFrames =
            "\tat org.apache.spark.sql.Dataset.collect(Dataset.scala:3)\n\tat ai.datris.util.ObjectStoreQueryUtil.query(ObjectStoreQueryUtil.scala:9)"
        val onlyDriver = "Driver stacktrace:\n\tat org.apache.spark.scheduler.DAGScheduler.failJob(DAGScheduler.scala:1)"
        for (m <- Seq(onlyFrames, onlyDriver)) {
            assert(errorOf(QueryAPIController.errorBody(new IllegalStateException(m))) == "IllegalStateException", m)
            assert(errorOf(QueryAPIController.jsonError(m)) == "Request failed", m)
        }
    }

    test("a cut point beyond the first 2,000 characters cannot change the output") {
        val lead = "a" * 1990 + (" " * 40) + ("b" * 500)
        val variants = Seq(
            lead,
            lead + "\n\tat org.apache.spark.Foo.bar(Foo.scala:1)",
            lead + " Driver stacktrace:\n\tat org.apache.spark.Foo.bar(Foo.scala:1)",
            lead + " and more prose\nat least one more line",
            lead + (" " * 3000) + "Driver stacktrace:"
        )
        val viaErrorBody = variants.map(m => errorOf(bounded("errorBody")(QueryAPIController.errorBody(new RuntimeException(m)))))
        val viaJsonError = variants.map(m => errorOf(bounded("jsonError")(QueryAPIController.jsonError(m))))
        assert(viaErrorBody.distinct.size == 1, "errorBody outputs differ: " + viaErrorBody.map(e => e.length + " ..." + e.takeRight(10)))
        assert(viaJsonError.distinct.size == 1, "jsonError outputs differ: " + viaJsonError.map(e => e.length + " ..." + e.takeRight(10)))
        assert(viaErrorBody.head == viaJsonError.head && viaErrorBody.head.length <= Cap)
    }
}
