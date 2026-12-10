package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.controller.RestEndpointRunner
import ai.datris.model._
import ai.datris.testsupport.GlobalStateFixture
import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}
import org.scalatest.{BeforeAndAfterAll, BeforeAndAfterEach}
import org.scalatest.funsuite.AnyFunSuite

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.collection.JavaConverters._
import scala.collection.mutable.ListBuffer

/** Review round 1 of plans/stories/csv-empty-cells-row-loss.md: the places
  * that write a delimited payload again.
  *  - Only a one-column stage ends its file with "\n" after an empty last
  *    row; a wider payload is written byte for byte as v1.67.0 wrote it
  *    (`Data.apply`, `withRows`, the batched REST preprocessor).
  *  - The single-call REST preprocessor marks a one-column result.
  *  - A CodeGen script gets a one-column payload's empty rows as `""`, never
  *    as blank lines, and a one-column script output keeps its empty rows. */
class CsvEmptyCellsRestageSpec extends AnyFunSuite with BeforeAndAfterAll with BeforeAndAfterEach with GlobalStateFixture {

    private val root: Path = Files.createTempDirectory("csv-empty-cells-restage-spec")

    private def env: DatrisEnvironment = DatrisEnvironment(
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
        tempDir = root.toString
    )

    private var server: HttpServer = _

    /** Answers every call with `body`. */
    private def fixed(body: String): HttpHandler = new HttpHandler {
        override def handle(exchange: HttpExchange): Unit = {
            exchange.getRequestBody.readAllBytes()
            val bytes = body.getBytes(StandardCharsets.UTF_8)
            exchange.getResponseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.length.toLong)
            exchange.getResponseBody.write(bytes)
            exchange.close()
        }
    }

    override def beforeAll(): Unit = {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/one-column-rows", fixed("{\"data\":{\"header\":[\"c1\"],\"rows\":[\"A\",\"\",\"B\",\"\"]}}"))
        server.createContext("/keep", fixed("{\"data\":{}}"))
        server.createContext("/two-column-rows", fixed("{\"data\":{\"header\":[\"a\",\"b\"],\"rows\":[\"1,2\",\"\"]}}"))
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool())
        server.start()
    }

    override def afterAll(): Unit = if (server != null) server.stop(0)

    override def beforeEach(): Unit = {
        GlobalStateFixture.installEnv(env)
        // Loopback is blocked by SsrfGuard by default; these run against a local endpoint.
        System.setProperty("datris.allowPrivateEgress", "true")
    }

    private class Status extends StatusUtil {
        val events: ListBuffer[String] = ListBuffer[String]()
        override def overrideProcessName(processName: String): Unit = ()
        override def info(state: String, description: String): Unit = events += description
        override def warn(state: String, description: String): Unit = events += description
        override def error(state: String, description: String): Unit = events += description
    }

    private def fields(names: Seq[String]): java.util.List[SchemaField] =
        new java.util.ArrayList[SchemaField](names.map(n => SchemaField(n, "string")).asJava)

    private def config(columns: Seq[String]): PipelineConfig =
        PipelineConfig(
            name = "restage",
            source = Source(schemaProperties = SchemaProperties("db", fields(columns)), fileAttributes = FileAttributes(csvAttributes = CsvAttributes())),
            destination = Destination(schemaProperties = SchemaProperties("db", fields(columns)), database = Database(usePostgres = true, table = "t"))
        )

    private def ctx(cfg: PipelineConfig, data: Data): JobContext =
        JobContext("restage-token", null, data, cfg, null, null, null, new Status)

    private def inRun[T](body: => T): T = {
        val token = "restage-" + java.util.UUID.randomUUID().toString
        try StagingArea.withToken(token)(body)
        finally StagingArea.delete(token)
    }

    private def text(path: String): String = new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8)
    private def stagedText(data: Data): String = text(data.staged.path)

    private def readBack(data: Data): List[String] = {
        val it = data.rowIterator()
        try it.toList
        finally it.close()
    }

    private def oneColumn(rows: List[String]): Data = Data(0L, List("c1"), List(SchemaField("c1", "string")), rows, null)

    // ---- byte identity for a wider payload (finding 2) -------------------------

    test("a two-column payload whose last row is empty stages the v1.67.0 bytes: Data.apply and withRows add no terminator and no row") {
        inRun {
            val built = Data(0L, List("a", "b"), null, List("a,b", "c,d", ""), null)
            assert(stagedText(built) == "a,b\nc,d\n", stagedText(built).replace("\n", "\\n"))
            assert(readBack(built) == List("a,b", "c,d"))
            assert(!built.staged.emptyRecordsAreRows)
            val rewritten = built.withRows(List("a,b", "c,d", ""))
            assert(stagedText(rewritten) == "a,b\nc,d\n", stagedText(rewritten).replace("\n", "\\n"))
            assert(!rewritten.staged.emptyRecordsAreRows)
        }
    }

    test("the batched REST preprocessor's two-column result whose last row is empty stages the v1.67.0 bytes") {
        inRun {
            val endpoint = RestEndpoint(endpoint = "http://127.0.0.1:" + server.getAddress.getPort + "/two-column-rows", batchSize = 5)
            val cfg = config(Seq("a", "b")).copy(preprocessor = endpoint)
            val out = new RestEndpointRunner(ctx(cfg, Data(0L, List("a", "b"), null, List("x,y"), null)), endpoint).process().data
            assert(stagedText(out) == "1,2\n", stagedText(out).replace("\n", "\\n"))
            assert(!out.staged.emptyRecordsAreRows)
        }
    }

    test("a one-column payload built with Data.apply ends in a line break after an empty last row, and is marked") {
        inRun {
            val d = oneColumn(List("A", ""))
            assert(stagedText(d) == "A\n\n", stagedText(d).replace("\n", "\\n"))
            assert(d.rowCount == 2L && readBack(d) == List("A", ""))
            assert(d.staged.emptyRecordsAreRows)
        }
    }

    // ---- the single-call REST preprocessor (finding 1) ------------------------

    test("the single-call REST preprocessor marks a one-column result and keeps every row, whether the endpoint returns rows or not") {
        inRun {
            val returns = RestEndpoint(endpoint = "http://127.0.0.1:" + server.getAddress.getPort + "/one-column-rows")
            val out = new RestEndpointRunner(ctx(config(Seq("c1")).copy(preprocessor = returns), oneColumn(List("x"))), returns).process().data
            assert(out.rowCount == 4L && readBack(out) == List("A", "", "B", ""), readBack(out))
            assert(out.staged.emptyRecordsAreRows, "a one-column result is marked")

            val keeps = RestEndpoint(endpoint = "http://127.0.0.1:" + server.getAddress.getPort + "/keep")
            val kept = new RestEndpointRunner(ctx(config(Seq("c1")).copy(preprocessor = keeps), oneColumn(List("A", "B", ""))), keeps).process().data
            assert(kept.rowCount == 3L && readBack(kept) == List("A", "B", ""), readBack(kept))
            assert(kept.staged.emptyRecordsAreRows, "the kept one-column rows are marked")
        }
    }

    // ---- CodeGen input and output (finding 3) ---------------------------------

    test("a CodeGen script gets a one-column payload's empty rows as a quoted empty value, never as blank lines") {
        inRun {
            val input = CodeGenRuleEvaluator.stageInput(oneColumn(List("A", "B", "")))
            assert(text(input.toString) == "c1\nA\nB\n\"\"", text(input.toString).replace("\n", "\\n"))
            val middle = CodeGenRuleEvaluator.stageInput(oneColumn(List("", "A")))
            assert(text(middle.toString) == "c1\n\"\"\nA", text(middle.toString).replace("\n", "\\n"))
        }
    }

    test("a CodeGen script gets a wider payload's staged bytes as before") {
        inRun {
            val d = Data(0L, List("a", "b"), null, List("1,", ",2"), null)
            val input = CodeGenRuleEvaluator.stageInput(d)
            assert(text(input.toString) == "a,b\n1,\n,2", text(input.toString).replace("\n", "\\n"))
        }
    }

    test("a one-column CodeGen output keeps blank lines and quoted empty values as rows of no value") {
        inRun {
            val out = Files.createTempFile(root, "tx_output_", ".csv")
            Files.write(out, "v\nA\n\n\"\"\nB\n\"\"\n".getBytes(StandardCharsets.UTF_8))
            val r = CodeGenTransformationEvaluator.stageCsvOutput(out, List("c1"), 5L, ",")
            assert(r.headerFromScript && r.header == List("v"), r.header)
            val d = new Data(0L, r.header, null, r.staged, null)
            assert(r.staged.rowCount == 5L && readBack(d) == List("A", "", "", "B", ""), readBack(d))
            assert(r.staged.emptyRecordsAreRows)
            assert(stagedText(d) == "A\n\n\nB\n\n", stagedText(d).replace("\n", "\\n"))
        }
    }

    test("a two-column CodeGen output still drops blank lines") {
        inRun {
            val out = Files.createTempFile(root, "tx_output_", ".csv")
            Files.write(out, "id,v\n1,a\n\n2,b\n".getBytes(StandardCharsets.UTF_8))
            val r = CodeGenTransformationEvaluator.stageCsvOutput(out, List("id", "v"), 2L, ",")
            val d = new Data(0L, r.header, null, r.staged, null)
            assert(readBack(d) == List("1,a", "2,b") && !r.staged.emptyRecordsAreRows)
            assert(stagedText(d) == "1,a\n2,b")
        }
    }
}
