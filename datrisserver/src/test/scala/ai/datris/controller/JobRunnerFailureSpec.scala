package ai.datris.controller

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import ai.datris.util.{StagingArea, StatusUtil}
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Files, Path}
import scala.collection.mutable.ListBuffer

/** JobRunner's terminal status events on failure. A loader failure must
  * surface under the loader's name with a destination-facing message; the
  * JobRunner-level event is then info level so the rollup does not see a
  * second, misleading error event. Every terminal failure event carries the
  * message chain in `description` and the full stack trace in `detail`. */
class JobRunnerFailureSpec extends AnyFunSuite {

    /** Captures events instead of writing to Mongo. (processName, state, code, description);
      * `details(i)` is the `detail` of `events(i)` (null when none). */
    private class CapturingStatusUtil extends StatusUtil {
        val events = ListBuffer[(String, String, String, String)]()
        val details = ListBuffer[String]()
        // Mirrors the real StatusUtil: a shared, last-writer-wins process name.
        var current = "SomeLoader"
        // When set, the first "begin" event throws — a failure raised on the job thread itself.
        var failOnBegin: Boolean = false
        override def overrideProcessName(processName: String): Unit = current = processName
        override def info(state: String, description: String): Unit = {
            if (failOnBegin && state == "begin") throw new IllegalStateException("begin boom")
            events += ((current, state, "info", description))
            details += currentDetail
        }
        override def error(state: String, description: String): Unit = {
            events += ((current, state, "error", description))
            details += currentDetail
        }
        override def errorAs(processName: String, state: String, description: String): Unit = {
            events += ((processName, state, "error", description))
            details += currentDetail
        }
    }

    test("loaderErrorMessage is the exception message, never the class name when a message exists") {
        assert(JobRunner.loaderErrorMessage(new RuntimeException("connection refused")) == "connection refused")
        assert(JobRunner.loaderErrorMessage(new RuntimeException("  padded  ")) == "padded")
    }

    test("loaderErrorMessage falls back to the class name when the message is missing or blank") {
        assert(JobRunner.loaderErrorMessage(new IllegalStateException()) == "java.lang.IllegalStateException")
        assert(JobRunner.loaderErrorMessage(new IllegalStateException("   ")) == "java.lang.IllegalStateException")
    }

    test("loader failure: JobRunner writes an info end event with the stack in detail, not a second error event") {
        val su = new CapturingStatusUtil
        val cause = new RuntimeException("relation \"orders\" does not exist")
        val wrapped = new RuntimeException("PostgresLoader failed: java.lang.RuntimeException: " + cause.getMessage, cause)

        val message = JobRunner.reportFailure(su, Some(("PostgresLoader", cause)), wrapped)

        assert(message == "PostgresLoader failed: relation \"orders\" does not exist")
        assert(su.events.size == 1)
        val (process, state, code, description) = su.events.head
        assert(process == "JobRunner", "terminal event is JobRunner's even though a loader last set the shared process name")
        assert(state == "end")
        assert(code == "info", "a JobRunner error event would shadow the loader's own error in the rollup")
        assert(description.startsWith("Process completed, error: PostgresLoader failed: relation \"orders\" does not exist"))
        assert(!description.contains("java.lang.RuntimeException"), "the stack trace is not in the description")
        val detail = su.details.head
        assert(
            detail != null && detail.contains("java.lang.RuntimeException") && detail.contains("\tat "),
            "stack trace stays on the event, in detail, for the detail view"
        )
    }

    test("job-thread failure (no loader): the error event is preserved, its stack moved to detail") {
        val su = new CapturingStatusUtil
        val e = new IllegalStateException("schema mismatch")

        val message = JobRunner.reportFailure(su, None, e)

        assert(su.events.size == 1)
        val (process, state, code, description) = su.events.head
        // Job-thread failures keep the pre-existing attribution (the stage that
        // last set the process name, e.g. DataQuality) — unchanged behaviour.
        assert(process == "SomeLoader" && state == "end" && code == "error")
        assert(description == "Process completed, error: schema mismatch")
        assert(!description.contains("IllegalStateException"), "the exception class from the trace header is not in the description")
        assert(message == "schema mismatch")
        val detail = su.details.head
        assert(detail != null && detail.contains("IllegalStateException: schema mismatch") && detail.contains("\tat "), "full trace in detail")
    }

    // plans/stories/streaming-pipeline.md, Phase 1, Acceptance 8: the run's
    // staging directory is gone after the job ends, on success and on failure.
    private val stagingRoot: Path = Files.createTempDirectory("job-runner-staging")

    private def testEnv: DatrisEnvironment = DatrisEnvironment(
        initialized = true,
        environment = "test",
        fileNotifierQueue = null,
        ttlFileNotifierQueueMessages = 0,
        pipelineTopic = null,
        pipelineTableName = null,
        archivedMetadataTableName = null,
        pipelineStatusTableName = null,
        fileNotifierMessageTableName = null,
        dataPullTableName = null,
        useApiKeys = false,
        apiKeysSecretName = null,
        postgresSecretName = null,
        mongoDbSecretName = null,
        kafkaProducerSecretName = null,
        kafkaConsumerConfig = null,
        mongoDbConfig = null,
        minIOConfig = null,
        activeMQConfig = null,
        aiConfig = null,
        aiEnabled = false,
        embeddingSecretName = null,
        qdrantSecretName = null,
        weaviateSecretName = null,
        milvusSecretName = null,
        chromaSecretName = null,
        pgvectorSecretName = null,
        tempDir = stagingRoot.toString
    )

    /** A job with no destinations whose payload is staged under `token`, the way
      * StreamNotifier / FileNotifier stage it. Returns the context and its staging dir. */
    private def stagedJob(token: String, status: StatusUtil): (JobContext, Path) = {
        val env = testEnv
        TenantContext.set(env)
        try {
            val data = StagingArea.withToken(token)(Data(6L, List("id"), List(SchemaField("id", "string")), List("1", "2"), null))
            val dir = StagingArea.root.resolve(token)
            assert(Files.isDirectory(dir) && Files.list(dir).count() == 1, "the payload is staged under the run token before the job starts")
            val config = new com.google.gson.Gson().fromJson("""{"name":"staged_pipe","destination":{}}""", classOf[PipelineConfig])
            (
                JobContext(
                    token,
                    PipelineMetadata("staged_pipe", "f.csv", null, token, bulkUpload = false),
                    data,
                    config,
                    null,
                    INITIALIZED,
                    null,
                    status,
                    env
                ),
                dir
            )
        } finally TenantContext.clear()
    }

    test("run() success path removes the run's staging directory when the job ends") {
        val su = new CapturingStatusUtil
        val (ctx, dir) = stagedJob("run-success-" + System.nanoTime(), su)

        new JobRunner(ctx).run()

        assert(!Files.exists(dir), "staging dir must be gone after a successful run")
        assert(Files.isDirectory(stagingRoot), "only the run directory is removed, never the root")
        assert(su.events.exists { case (_, state, code, _) => state == "end" && code == "info" })
    }

    test("run() failure path removes the run's staging directory when the job ends") {
        val su = new CapturingStatusUtil
        su.failOnBegin = true
        val (ctx, dir) = stagedJob("run-failure-" + System.nanoTime(), su)

        val e = intercept[DatrisException](new JobRunner(ctx).run())

        assert(e.getMessage.contains("begin boom"))
        assert(!Files.exists(dir), "staging dir must be gone after a failed run")
        assert(su.events.exists { case (_, state, code, _) => state == "end" && code == "error" }, "job-thread failure still writes the JobRunner error event")
    }

    test("run() cleanup does not touch other runs' staging directories") {
        val su = new CapturingStatusUtil
        val (ctx, dir) = stagedJob("run-a-" + System.nanoTime(), su)
        val (_, otherDir) = stagedJob("run-b-" + System.nanoTime(), new CapturingStatusUtil)

        new JobRunner(ctx).run()

        assert(!Files.exists(dir))
        assert(Files.isDirectory(otherDir), "a different run's staged payload is left alone")
    }

    // plans/stories/run-status-message-not-stacktrace.md, Acceptance bullet 2.
    // The terminal status carries the message chain (ErrorText.messageChain:
    // message, then "\ncaused by: <message>" per distinct cause), never a stack
    // trace; reportFailure returns that same chain. The full trace goes to the
    // server log and to FixSuggestionUtil (not observable through a seam here).
    private def assertNoFrames(text: String): Unit = {
        assert(!text.contains("\tat "), s"stack frame in: $text")
        assert(!text.linesIterator.exists(_.trim.startsWith("at ai.datris")), s"stack frame in: $text")
        assert(!text.linesIterator.exists(_.trim.startsWith("at java.")), s"stack frame in: $text")
    }

    test("the terminal status of a failed run contains the message and no stack frames") {
        val su = new CapturingStatusUtil
        val e = new IllegalStateException("schema mismatch", new RuntimeException("column amount missing"))

        val message = JobRunner.reportFailure(su, None, e)

        assert(su.events.size == 1)
        val (_, state, code, description) = su.events.head
        assert(state == "end" && code == "error")
        assert(description.startsWith("Process completed, error: "))
        assert(description.contains("schema mismatch"))
        assertNoFrames(description)
        assert(description == "Process completed, error: schema mismatch\ncaused by: column amount missing")
        assert(message == "schema mismatch\ncaused by: column amount missing", "returned value is the message chain, not a trace")
        assertNoFrames(message)
    }

    test("a loader failure reads '<Loader> failed: <message>' with no stack frames") {
        val su = new CapturingStatusUtil
        val cause = new RuntimeException("relation \"orders\" does not exist")
        val wrapped = new RuntimeException("PostgresLoader failed: java.lang.RuntimeException: " + cause.getMessage, cause)

        val message = JobRunner.reportFailure(su, Some(("PostgresLoader", cause)), wrapped)

        assert(message == "PostgresLoader failed: relation \"orders\" does not exist")
        assert(su.events.size == 1)
        val (process, state, code, description) = su.events.head
        assert(process == "JobRunner" && state == "end" && code == "info")
        assert(description == "Process completed, error: PostgresLoader failed: relation \"orders\" does not exist")
        assertNoFrames(description)
    }

    test("the exception thrown out of a failed run carries the message, not a stack trace") {
        val su = new CapturingStatusUtil
        su.failOnBegin = true
        val (ctx, _) = stagedJob("run-msg-" + System.nanoTime(), su)

        val e = intercept[DatrisException](new JobRunner(ctx).run())

        assert(e.getMessage == "Pipeline error: begin boom")
        assertNoFrames(e.getMessage)
        val ends = su.events.filter { case (_, state, code, _) => state == "end" && code == "error" }
        assert(ends.size == 1)
        assert(ends.head._4 == "Process completed, error: begin boom")
    }

    test("deriveCountAndType keeps (0, \"record\") for an empty JSON array, as when rawData held \"[]\"") {
        TenantContext.set(testEnv)
        try {
            val empty = Data(2L, null, null, null, "[]")
            assert(empty.staged.arraySource && empty.staged.bytes == 0L)
            assert(JobRunner.deriveCountAndType(empty) == ((0, "record")))
            assert(JobRunner.deriveCountAndType(Data(0L, null, null, null, null, rawBytes = null)) == ((0, null)))
        } finally TenantContext.clear()
    }

    // plans/stories/missing-required-column-refusal-all-or-nothing.md, Decision 3:
    // JobRunner runs the object-store guard on the final job context before
    // it builds the destination futures, so a refusal ends the run with no
    // destination touched. The second destination here is a REST endpoint on
    // a local HTTP server, which records whether it was ever called.
    test("rows that lack an object-store partition column end the run before any loader starts") {
        val calls = new java.util.concurrent.CountDownLatch(1)
        val server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext(
            "/",
            (ex: com.sun.net.httpserver.HttpExchange) => {
                calls.countDown()
                val body = """{"data":{"size":1}}""".getBytes("UTF-8")
                ex.sendResponseHeaders(200, body.length.toLong)
                ex.getResponseBody.write(body)
                ex.close()
            }
        )
        server.start()
        try {
            val su = new CapturingStatusUtil
            val env = testEnv
            val token = "run-preflight-" + System.nanoTime()
            TenantContext.set(env)
            val ctx =
                try {
                    // The rows carry id and name; the destination lists city, the partition column.
                    val data = StagingArea.withToken(token)(
                        Data(8L, List("id", "name"), List(SchemaField("id", "string"), SchemaField("name", "string")), List("1,a", "2,b"), null)
                    )
                    val endpoint = "http://127.0.0.1:" + server.getAddress.getPort + "/load"
                    val config = new com.google.gson.Gson().fromJson(
                        s"""{"name":"preflight_pipe","destination":{
                           |"schemaProperties":{"dbName":"db","fields":[{"name":"id","type":"string"},{"name":"name","type":"string"},{"name":"city","type":"string"}]},
                           |"objectStore":{"prefixKey":"preflight_pipe","fileFormat":"parquet","partitionBy":["city"]},
                           |"restEndpoint":{"endpoint":"$endpoint","timeoutMs":5000}}}""".stripMargin,
                        classOf[PipelineConfig]
                    )
                    JobContext(
                        token,
                        PipelineMetadata("preflight_pipe", "f.csv", null, token, bulkUpload = false),
                        data,
                        config,
                        null,
                        INITIALIZED,
                        null,
                        su,
                        env
                    )
                } finally TenantContext.clear()

            val e = intercept[DatrisException](new JobRunner(ctx).run())

            assert(e.getMessage.contains("partition column(s): city"), e.getMessage)
            assert(!calls.await(2, java.util.concurrent.TimeUnit.SECONDS), "the REST destination of the same pipeline must never be called")
            assert(!su.events.exists(_._4.startsWith("Preprocessor calling endpoint")), "no loader starts: " + su.events)
            assert(!su.events.exists(_._4 == "Writing data to object store"), "the object-store loader does not start either: " + su.events)
            val errors = su.events.filter(_._3 == "error")
            assert(errors.size == 1, "the refusal is reported once: " + errors)
            assert(errors.head._4.contains("partition column(s): city"), errors.head.toString)
        } finally server.stop(0)
    }

    // Review round 1 (missing-required-column story), finding 5: a pre-flight
    // refusal still records the object store as a failed output in run
    // lineage, with the text a loader failure carries, as v1.63.0 did.
    test("a pre-flight refusal records the object-store output as ERROR in run lineage") {
        val config = new com.google.gson.Gson().fromJson(
            """{"name":"preflight_pipe","destination":{
              |"schemaProperties":{"dbName":"db","fields":[{"name":"id","type":"string"}]},
              |"objectStore":{"prefixKey":"preflight_pipe","fileFormat":"parquet","partitionBy":["city"]}}}""".stripMargin,
            classOf[PipelineConfig]
        )
        val refusal = new DatrisException("The rows to load are missing required partition column(s): city")
        val outputs = JobRunner.lineageOutputs(config, List(JobRunner.refusedObjectStore(refusal)), 5)
        assert(outputs.size == 1, outputs.toString)
        val o = outputs.get(0)
        assert(o.kind == "objectstore" && o.status == "ERROR" && o.recordCount == 0, o.toString)
        assert(o.datasetId != null, "the object-store dataset is named, so the edge counts the failure: " + o)
        assert(
            o.error == "SparkObjectStoreLoader failed: ai.datris.model.DatrisException: The rows to load are missing required partition column(s): city",
            o.error
        )
    }

    // Review round 2: a scratch rehearsal job suppresses every side effect a
    // real run has beyond its scratch result.
    test("sideEffectsFor: a rehearsal suppresses fix suggestions, incidents, run lineage and stored CodeGen scripts") {
        val real = PipelineMetadata("orders", "f.json", null, "pub", bulkUpload = false)
        assert(JobRunner.sideEffectsFor(real) == JobRunner.SideEffects(true, true, true, true))
        assert(JobRunner.sideEffectsFor(null) == JobRunner.SideEffects(true, true, true, true))
        assert(JobRunner.sideEffectsFor(real.copy(rehearsal = true)) == JobRunner.SideEffects(false, false, false, false))
    }

    // self-healing-5: the pipeline-failure trigger's failingStage, from class
    // names and code frames only.
    private def thrownAt(cls: String, message: String = "row value 42 leaked"): Exception = {
        val e = new DatrisException(message)
        e.setStackTrace(Array(new StackTraceElement(cls, "run", "X.scala", 1), new StackTraceElement("ai.datris.controller.JobRunner", "run", "J.scala", 1)))
        e
    }

    test("failingStage names the script stage from the stack, a loader failure, or other") {
        assert(JobRunner.failingStage(thrownAt("ai.datris.util.CodeGenRuleEvaluator$"), None) == "dq-script")
        assert(JobRunner.failingStage(thrownAt("ai.datris.util.CodeGenTransformationEvaluator$"), None) == "transformation-script")
        // The transformation evaluator shares CodeGenRuleEvaluator helpers: still a transformation failure.
        val shared = new DatrisException("x")
        shared.setStackTrace(Array(
            new StackTraceElement("ai.datris.util.CodeGenRuleEvaluator$", "stageInput", "R.scala", 1),
            new StackTraceElement("ai.datris.util.CodeGenTransformationEvaluator$", "runScript", "T.scala", 1)
        ))
        assert(JobRunner.failingStage(shared, None) == "transformation-script")
        // The cause chain counts.
        val wrapped = new RuntimeException("outer", thrownAt("ai.datris.util.CodeGenRuleEvaluator$"))
        assert(JobRunner.failingStage(wrapped, None) == "dq-script")
        assert(JobRunner.failingStage(thrownAt("ai.datris.util.PostgresLoader"), None) == "loader")
        assert(JobRunner.failingStage(thrownAt("ai.datris.util.DataQuality"), Some(new RuntimeException("pg down"))) == "loader")
        assert(JobRunner.failingStage(thrownAt("ai.datris.util.DataQuality"), None) == "other")
        assert(JobRunner.failingStage(thrownAt("java.lang.ClassLoader"), None) == "other")
    }

    // plans/stories/neo4j-destination.md, Step 8. The secret name is blank, so
    // the loader fails before it reads any secret.
    test("a graph destination runs Neo4jLoader, and its failure is reported under that name") {
        val su = new CapturingStatusUtil
        val (base, _) = stagedJob("run-graph-" + System.nanoTime(), su)
        val config = new com.google.gson.Gson().fromJson(
            """{"name":"staged_pipe","source":{"schemaProperties":{"fields":[{"name":"id","type":"string"}]}},
              |"destination":{"schemaProperties":{"fields":[{"name":"id","type":"string"}]},
              |"graph":{"credentialsSecret":"","label":"Item","keyFields":["id"],"ownerId":"o"}}}""".stripMargin,
            classOf[PipelineConfig]
        )
        val e = intercept[DatrisException](new JobRunner(base.copy(config = config)).run())
        assert(e.getMessage.contains("Neo4jLoader failed: Graph destination requires a credentialsSecret"), e.getMessage)
        assert(su.events.exists { case (process, state, code, _) => process == "Neo4jLoader" && state == "end" && code == "error" }, su.events)
    }
}
