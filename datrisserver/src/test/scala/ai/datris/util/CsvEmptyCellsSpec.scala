package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.controller.{RestEndpointRunner, UploadLaneProbe}
import ai.datris.model._
import ai.datris.testsupport.GlobalStateFixture
import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}
import org.scalatest.{BeforeAndAfterAll, BeforeAndAfterEach}
import org.scalatest.funsuite.AnyFunSuite

import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.collection.JavaConverters._
import scala.collection.mutable.ListBuffer

/** A CSV row that is one empty value is a row (plans/stories/csv-empty-cells-row-loss.md,
  * Part B, Decisions 1-2).
  *
  * Ingest (the file lane, `DataUtil.read` with an injected opener, and the
  * upload lane, `StreamNotifier.stageData` through `UploadLaneProbe`) stages
  * every row it counts: a one-column file whose last row is a quoted `""` (or,
  * with trim on, a whitespace-only cell) is read back with that row. An
  * unquoted blank line is still not a row (Decision 1). Files with two or more
  * columns, and one-column files without an empty value, stage exactly the
  * bytes v1.66.0 staged.
  *
  * Then each stage that writes the staged file again (dedupe, field
  * protection, the batched REST preprocessor, the provenance stamp) keeps the
  * row count, the rows, and `StagedPayload.emptyRecordsAreRows` for a
  * one-column payload whose last row is empty. */
class CsvEmptyCellsSpec extends AnyFunSuite with BeforeAndAfterAll with BeforeAndAfterEach with GlobalStateFixture {

    private val root: Path = Files.createTempDirectory("csv-empty-cells-spec")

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

    /** Batched REST preprocessor that leaves `rows` out: every batch keeps its rows. */
    private val keepRows = new HttpHandler {
        override def handle(exchange: HttpExchange): Unit = {
            exchange.getRequestBody.readAllBytes()
            val bytes = "{\"data\":{}}".getBytes(StandardCharsets.UTF_8)
            exchange.getResponseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.length.toLong)
            exchange.getResponseBody.write(bytes)
            exchange.close()
        }
    }

    override def beforeAll(): Unit = {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/keep", keepRows)
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool())
        server.start()
    }

    override def afterAll(): Unit = if (server != null) server.stop(0)

    override def beforeEach(): Unit = {
        GlobalStateFixture.installEnv(env)
        // Loopback is blocked by SsrfGuard by default; the preprocessor test
        // runs against a local endpoint.
        System.setProperty("datris.allowPrivateEgress", "true")
    }

    // ---- fixtures ------------------------------------------------------------

    private class Status extends StatusUtil {
        val events: ListBuffer[String] = ListBuffer[String]()
        override def overrideProcessName(processName: String): Unit = ()
        override def info(state: String, description: String): Unit = events += description
        override def warn(state: String, description: String): Unit = events += description
        override def error(state: String, description: String): Unit = events += description
    }

    private def fields(names: Seq[String]): java.util.List[SchemaField] =
        new java.util.ArrayList[SchemaField](names.map(n => SchemaField(n, "string")).asJava)

    private def config(columns: Seq[String], trim: Boolean = false, delimiter: String = null): PipelineConfig =
        PipelineConfig(
            name = "empty_cells",
            source = Source(
                schemaProperties = SchemaProperties("db", fields(columns)),
                fileAttributes = FileAttributes(csvAttributes = CsvAttributes(delimiter = delimiter))
            ),
            destination = Destination(schemaProperties = SchemaProperties("db", fields(columns)), database = Database(usePostgres = true, table = "t")),
            transformation = if (trim) ai.datris.model.Transformation(trimColumnWhitespace = true) else null
        )

    /** No metadata by default: field protection then has no source object to purge. */
    private def ctx(cfg: PipelineConfig, data: Data, metadata: PipelineMetadata = null): JobContext =
        JobContext(
            pipelineToken = "empty-cells-token",
            metadata = metadata,
            data = data,
            config = cfg,
            pipelineProperties = null,
            state = null,
            thread = null,
            statusUtil = new Status
        )

    private def inRun[T](body: => T): T = {
        val token = "empty-cells-" + java.util.UUID.randomUUID().toString
        try StagingArea.withToken(token)(body)
        finally StagingArea.delete(token)
    }

    sealed trait Lane
    case object FileLane extends Lane { override def toString = "file lane" }
    case object UploadLane extends Lane { override def toString = "upload lane" }
    private val bothLanes = Seq(FileLane, UploadLane)

    /** `csvs` through `lane`'s ingest read (the upload lane takes one file). */
    private def ingest(lane: Lane, cfg: PipelineConfig, csvs: String*): Data = lane match {
        case FileLane =>
            val byName = csvs.zipWithIndex.map { case (c, i) => ("s3://raw/empty_cells/f" + i + ".csv") -> c.getBytes(StandardCharsets.UTF_8) }
            DataUtil.read(
                byName.map(_._1).toList,
                name => new ByteArrayInputStream(byName.toMap.apply(name)),
                byName.map(_._2.length).sum.toLong,
                cfg,
                new Status
            )._1
        case UploadLane =>
            require(csvs.size == 1, "the upload lane takes one payload")
            UploadLaneProbe.stage(csvs.head, cfg, new Status)._1
    }

    private def readBack(data: Data): List[String] = {
        val it = data.rowIterator()
        try it.toList
        finally it.close()
    }

    private def stagedText(data: Data): String = new String(Files.readAllBytes(java.nio.file.Paths.get(data.staged.path)), StandardCharsets.UTF_8)

    /** A one-column staged payload in the shape this story stages: rows joined
      * by "\n", plus one "\n" when the last row is empty; marked as one column. */
    private def builtOneColumn(rows: List[String]): Data = {
        val format = StagedFormat.Delimited(",")
        val (path, writer) = StagingArea.newWriter("built", format)
        try {
            writer.write(rows.mkString("\n"))
            if (rows.nonEmpty && rows.last.isEmpty) writer.write("\n")
        } finally writer.close()
        Data(
            0L,
            List("c1"),
            List(SchemaField("c1", "string")),
            StagedPayload(path.toString, format, rows.size.toLong, Files.size(path), emptyRecordsAreRows = true),
            null
        )
    }

    private def describe(data: Data): String =
        "counted " + data.rowCount + ", read back " + readBack(data) + ", staged " + stagedText(data).replace("\r", "\\r").replace("\n", "\\n") +
            ", emptyRecordsAreRows " + data.staged.emptyRecordsAreRows

    // ==========================================================================
    // One column: counted == read back == the rows the file holds
    // ==========================================================================

    private val Q = "\"\""

    /** (label, csv, expected rows read back). */
    private val oneColumnCases: Seq[(String, String, List[String])] = Seq(
        ("\"\" x3", "c1\n" + Q + "\n" + Q + "\n" + Q + "\n", List("", "", "")),
        ("A, \"\", B", "c1\nA\n" + Q + "\nB\n", List("A", "", "B")),
        ("A, B, \"\" with a final newline", "c1\nA\nB\n" + Q + "\n", List("A", "B", "")),
        ("A, B, \"\" without a final newline", "c1\nA\nB\n" + Q, List("A", "B", "")),
        ("\"\", A, B", "c1\n" + Q + "\nA\nB\n", List("", "A", "B")),
        ("CRLF, \"\" x3", "c1\r\n" + Q + "\r\n" + Q + "\r\n" + Q + "\r\n", List("", "", "")),
        ("BOM, \"\" x3", "\uFEFFc1\n" + Q + "\n" + Q + "\n" + Q + "\n", List("", "", ""))
    )

    test(
        "one column: every row with an empty value is counted and read back, both lanes (\"\" x3, A \"\" B, A B \"\" +/- final newline, \"\" A B, CRLF, BOM)"
    ) {
        val problems = ListBuffer[String]()
        for (lane <- bothLanes; (label, csv, expected) <- oneColumnCases) inRun {
            val data = ingest(lane, config(Seq("c1")), csv)
            if (data.rowCount != 3L || readBack(data) != expected) problems += s"$lane $label: " + describe(data) + ", expected 3 rows " + expected
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("one column, trim on: whitespace-only cells are rows with no value, both lanes") {
        val problems = ListBuffer[String]()
        for (lane <- bothLanes) inRun {
            val data = ingest(lane, config(Seq("c1"), trim = true), "c1\n \n   \n \n")
            if (data.rowCount != 3L || readBack(data) != List("", "", "")) problems += s"$lane: " + describe(data)
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("one column: an unquoted blank line is still not a row (A, blank, B, two trailing blank lines -> 2), both lanes") {
        val problems = ListBuffer[String]()
        for (lane <- bothLanes) inRun {
            val data = ingest(lane, config(Seq("c1")), "c1\nA\n\nB\n\n\n")
            if (data.rowCount != 2L || readBack(data) != List("A", "B")) problems += s"$lane: " + describe(data)
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("header only, or header and blank lines: \"No data rows found\" as today, both lanes") {
        for (lane <- bothLanes; csv <- Seq("c1\n", "c1\n\n\n")) inRun {
            val e = intercept[DatrisException](ingest(lane, config(Seq("c1")), csv))
            assert(
                e.getMessage.startsWith("No data rows found in uploaded file for pipeline: empty_cells"),
                s"$lane ${csv.replace("\n", "\\n")}: " + e.getMessage
            )
        }
    }

    test("file lane, two files: a first file ending in \"\" gives every row and no extra one") {
        val problems = ListBuffer[String]()
        val cases = Seq(
            ("first ends in \"\", second plain", Seq("c1\nA\n" + Q + "\n", "c1\nB\nC\n"), List("A", "", "B", "C")),
            ("both end in \"\"", Seq("c1\nA\n" + Q + "\n", "c1\nB\n" + Q + "\n"), List("A", "", "B", "")),
            ("first ends in \"\", second header only", Seq("c1\nA\n" + Q + "\n", "c1\n"), List("A", ""))
        )
        for ((label, csvs, expected) <- cases) inRun {
            val data = ingest(FileLane, config(Seq("c1")), csvs: _*)
            if (data.rowCount != expected.size.toLong || readBack(data) != expected) problems += label + ": " + describe(data) + ", expected " + expected
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    // Step 6: a delimited payload of exactly one column is marked as one whose
    // empty records are rows; any wider payload is not.
    test("ingest marks a one-column payload emptyRecordsAreRows, and leaves a two-column payload unmarked, both lanes") {
        val problems = ListBuffer[String]()
        for (lane <- bothLanes) inRun {
            val one = ingest(lane, config(Seq("c1")), "c1\nA\n" + Q + "\n")
            if (!one.staged.emptyRecordsAreRows) problems += s"$lane: one-column payload not marked"
            val two = ingest(lane, config(Seq("a", "b")), "a,b\nx,\ny,\n")
            if (two.staged.emptyRecordsAreRows) problems += s"$lane: two-column payload marked"
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    // ==========================================================================
    // Byte identity with v1.66.0 (literal expected strings)
    // ==========================================================================

    test("byte identity: a two-column file stages exactly the bytes v1.66.0 staged, both lanes") {
        for (lane <- bothLanes) inRun {
            val data = ingest(lane, config(Seq("a", "b")), "a,b\n1,2\n3,\n,4\n,\n")
            assert(stagedText(data) == "1,2\n3,\n,4\n,", lane.toString)
            assert(data.rowCount == 4L, lane.toString)
        }
    }

    test("byte identity: a one-column file with no empty value stages exactly the bytes v1.66.0 staged, both lanes") {
        for (lane <- bothLanes) inRun {
            val data = ingest(lane, config(Seq("c1")), "c1\nA\n\"x,y\"\nB\n")
            assert(stagedText(data) == "A\n\"x,y\"\nB", lane.toString)
            assert(data.rowCount == 3L, lane.toString)
        }
    }

    test("byte identity: a one-column file with blank lines and no empty value stages exactly the bytes v1.66.0 staged") {
        for (lane <- bothLanes) inRun {
            val data = ingest(lane, config(Seq("c1")), "c1\nA\n\nB\n\n")
            assert(stagedText(data) == "A\nB", lane.toString)
        }
    }

    // ==========================================================================
    // Kafka / ActiveMQ / scratch / REST destination: the rows they send
    // ==========================================================================

    // Each of these loaders sends one message (or value) per record of
    // `Data.rowIterator()`; the cells are split with limit -1, so an empty
    // record is a message whose value is "".
    test("Kafka, ActiveMQ, scratch and REST destination row source: A, B, \"\" gives 3 records, the last \"\", both lanes") {
        val problems = ListBuffer[String]()
        for (lane <- bothLanes) inRun {
            val data = ingest(lane, config(Seq("c1")), "c1\nA\nB\n" + Q + "\n")
            if (readBack(data) != List("A", "B", "")) problems += s"$lane: " + describe(data)
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    // ==========================================================================
    // Stages that write the staged file again keep the count, rows and marker
    // ==========================================================================

    /** The payloads each stage test starts from: a built one (this story's
      * staged shape) and the same rows from ingest (both lanes). */
    private def sources(rows: List[String]): Seq[(String, () => Data)] = {
        val csv = "c1\n" + rows.map(r => if (r.isEmpty) Q else r).mkString("\n") + "\n"
        Seq(
            ("built payload", () => builtOneColumn(rows)),
            ("file lane", () => ingest(FileLane, config(Seq("c1")), csv)),
            ("upload lane", () => ingest(UploadLane, config(Seq("c1")), csv))
        )
    }

    private def checkStage(label: String, out: Data, expected: List[String], problems: ListBuffer[String]): Unit = {
        val back = readBack(out)
        if (out.rowCount != expected.size.toLong || back != expected || !out.staged.emptyRecordsAreRows)
            problems += label + ": " + describe(out) + "; expected " + expected.size + " rows " + expected + ", marked"
    }

    test("dedupe keeps the row count, the rows and the marker for a one-column payload ending in an empty row") {
        val problems = ListBuffer[String]()
        for ((label, source) <- sources(List("A", "A", "B", ""))) inRun {
            val cfg = config(Seq("c1")).copy(transformation = ai.datris.model.Transformation(deduplicate = true))
            val out = new Transformation(ctx(cfg, source())).process().data
            checkStage(label, out, List("A", "B", ""), problems)
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("field protection keeps the row count, the rows and the marker for a one-column payload ending in an empty row") {
        val problems = ListBuffer[String]()
        for ((label, source) <- sources(List("AB", "CD", ""))) inRun {
            val protectedField = SchemaField("c1", "string", ProtectionPolicy("mask", null, null))
            val base = config(Seq("c1"))
            val cfg = base.copy(source =
                base.source.copy(schemaProperties = SchemaProperties("db", new java.util.ArrayList[SchemaField](List(protectedField).asJava)))
            )
            val out = FieldProtection(ctx(cfg, source())).data
            checkStage(label, out, List("**", "**", ""), problems)
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("the batched REST preprocessor keeps the row count, the rows and the marker for a one-column payload ending in an empty row") {
        val problems = ListBuffer[String]()
        for ((label, source) <- sources(List("A", "B", ""))) inRun {
            val endpoint = RestEndpoint(endpoint = "http://127.0.0.1:" + server.getAddress.getPort + "/keep", batchSize = 2)
            val cfg = config(Seq("c1")).copy(preprocessor = endpoint)
            val out = new RestEndpointRunner(ctx(cfg, source()), endpoint).process().data
            checkStage(label, out, List("A", "B", ""), problems)
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("the provenance stamp keeps the row count, every row and the marker for a one-column payload ending in an empty row") {
        val problems = ListBuffer[String]()
        for ((label, source) <- sources(List("A", "B", ""))) inRun {
            val cfg = config(Seq("c1")).copy(provenance = ProvenanceConfig(stamp = true))
            val out = ProvenanceStamper.stamp(
                ctx(cfg, source(), PipelineMetadata(cfg.name, "rows.csv", "/tmp/rows.csv", "pub-1", bulkUpload = false)),
                strict = true
            ).data
            val back = readBack(out)
            // Stamped rows are never empty: the last one is "" followed by the suffix.
            val firstCells = back.map(r => DestSchemaProjector.splitQuoted(r, ",").head)
            if (out.rowCount != 3L || firstCells != List("A", "B", "") || !out.staged.emptyRecordsAreRows)
                problems += label + ": " + describe(out)
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }
}
