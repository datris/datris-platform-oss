package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.controller.UploadLaneProbe
import ai.datris.model._
import com.google.gson.{Gson, JsonParser}
import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}
import org.apache.spark.sql.{DataFrame, SparkSession}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.collection.JavaConverters._
import scala.collection.mutable.ListBuffer
import scala.util.Try

/** Row functions leave `data.header` describing the rows they wrote
  * (plans/stories/row-function-header-matches-rows.md; Decisions 1a "kept",
  * 2 incoming spelling in `data.header`, 3 the REST destination stops
  * receiving destination-only values, 5 the constructor seam, 6 letter-case
  * lookup in). Started from the evidence spec of 74dd1529.
  *
  * Every row function (`restEndpoint` row mode, `restEndpoint` batch mode with
  * and without a batch size, `javascript`) writes each row in the DESTINATION
  * schema's order (`config.destination.schemaProperties.fields`), and on
  * v1.63.0 keeps the incoming header (the source schema's order). Every
  * consumer after the stage that reads rows by header (the object-store
  * by-name read, the SQL projection, scratch, the REST destination) then puts
  * values under the wrong names whenever the two orders differ.
  *
  * Recommended fix (the pins below hold it to v1.63.0 where v1.63.0 is
  * correct): the stage writes, and names in the header, the destination
  * columns the incoming header carries, in destination order; a destination
  * column the incoming header does not carry is neither written nor named, so
  * the SQL column list still leaves it to the table default and the
  * object-store guard still sees it as null-filled.
  *
  * JavaScript needs a seam to run without the object store that holds the
  * script (smallest, default keeps `new Transformation(ctx)` compiling):
  * {{{
  * class Transformation(jobContext: JobContext, readScript: String => Option[String] = <ObjectStoreUtil.readBucketObject of the url>)
  * }}}
  * where `readScript` gets the resolved script url (Decision 5). */
class RowFunctionHeaderSpec extends AnyFunSuite with BeforeAndAfterAll {

    private val root: Path = Files.createTempDirectory("row-function-header-spec")
    private val TOKEN = "row-function-header"
    private val gson = new Gson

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

    private var spark: SparkSession = _
    private var server: HttpServer = _

    /** Row function endpoint: echoes the row (row mode) or the rows (batch mode). */
    private val echo = new HttpHandler {
        override def handle(exchange: HttpExchange): Unit = {
            val req = JsonParser.parseString(new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject
            val resp = new com.google.gson.JsonObject
            resp.addProperty("status", "success")
            if (req.has("row")) resp.add("row", req.getAsJsonObject("row")) else resp.add("rows", req.getAsJsonArray("rows"))
            val bytes = gson.toJson(resp).getBytes(StandardCharsets.UTF_8)
            exchange.getResponseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.length.toLong)
            exchange.getResponseBody.write(bytes)
            exchange.close()
        }
    }

    override def beforeAll(): Unit = {
        TenantContext.set(env)
        spark = SparkSession.builder().master("local[1]").appName("RowFunctionHeaderSpec").config("spark.ui.enabled", "false").getOrCreate()
        System.setProperty("datris.allowPrivateEgress", "true")
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rowfn", echo)
        resultFunctions.foreach { case (path, f) => server.createContext("/" + path, rowResultHandler(f)) }
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool())
        server.start()
    }

    override def afterAll(): Unit = {
        if (server != null) server.stop(0)
        System.clearProperty("datris.allowPrivateEgress")
        if (spark != null) spark.stop()
        TenantContext.clear()
    }

    // ---- fixtures ------------------------------------------------------------

    private class Status extends StatusUtil {
        val events: ListBuffer[String] = ListBuffer[String]()
        override def overrideProcessName(processName: String): Unit = ()
        override def info(state: String, description: String): Unit = events += description
        override def warn(state: String, description: String): Unit = events += description
        override def error(state: String, description: String): Unit = events += description
        override def scratchResult(result: ScratchResult): Unit = ()
    }

    private def url: String = "http://127.0.0.1:" + server.getAddress.getPort + "/rowfn"

    /** The row function kinds Transformation.runRowFunctions has. */
    private sealed trait Kind { def label: String; def function: RowFunction }
    private case object RestRow extends Kind {
        val label = "restEndpoint row"
        def function: RowFunction = RowFunction("restEndpoint", List(url, "row").asJava)
    }
    private case object RestBatchSized extends Kind {
        val label = "restEndpoint batch (batch size 2)"
        def function: RowFunction = RowFunction("restEndpoint", List(url, "batch", "30000", "", "", "2").asJava)
    }
    private case object RestBatchWhole extends Kind {
        val label = "restEndpoint batch (one call)"
        def function: RowFunction = RowFunction("restEndpoint", List(url, "batch").asJava)
    }
    private case object Js extends Kind {
        val label = "javascript"
        def function: RowFunction = RowFunction("javascript", List("s3://test-config/javascript/echo.js").asJava)
    }
    private val kinds: Seq[Kind] = Seq(RestRow, RestBatchSized, RestBatchWhole, Js)

    /** Returns no changed value: every column keeps its input value. */
    private val echoScript = "var HashMap = Java.type('java.util.HashMap'); new HashMap();"

    private def transformation(kind: Kind, c: JobContext): Transformation = kind match {
        case Js => new Transformation(c, (_: String) => Some(echoScript))
        case _ => new Transformation(c)
    }

    private def sf(n: String, t: String = "string"): SchemaField = SchemaField(n, t)
    private def jfields(fs: Seq[SchemaField]): java.util.List[SchemaField] = new java.util.ArrayList[SchemaField](fs.asJava)
    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](java.util.Arrays.asList(xs: _*))

    private def config(
        kind: Kind,
        source: Seq[String],
        dest: Seq[SchemaField],
        os: ObjectStore = ObjectStore(prefixKey = "rowfn", fileFormat = "parquet")
    ): PipelineConfig =
        PipelineConfig(
            name = "rowfn_header",
            source =
                Source(schemaProperties = SchemaProperties("db", jfields(source.map(sf(_)))), fileAttributes = FileAttributes(csvAttributes = CsvAttributes())),
            destination = Destination(schemaProperties = SchemaProperties("db", jfields(dest)), objectStore = os),
            transformation = ai.datris.model.Transformation(rowFunctions = new java.util.ArrayList[RowFunction](List(kind.function).asJava))
        )

    private def destFieldsOf(cfg: PipelineConfig): List[SchemaField] = cfg.destination.schemaProperties.fields.asScala.toList

    private def ctx(cfg: PipelineConfig, data: Data): JobContext =
        JobContext(
            pipelineToken = TOKEN,
            metadata = PipelineMetadata(cfg.name, "rows.csv", "/tmp/rows.csv", "pub-1", bulkUpload = false),
            data = data,
            config = cfg,
            pipelineProperties = null,
            state = null,
            thread = null,
            statusUtil = new Status
        )

    private def inRun[T](body: => T): T = {
        val token = TOKEN + "-" + java.util.UUID.randomUUID().toString
        try StagingArea.withToken(token)(body)
        finally StagingArea.delete(token)
    }

    /** The upload lane's ingest read, then the row function stage. */
    private def afterRowFunction(kind: Kind, cfg: PipelineConfig, csv: String): JobContext =
        withIncoming(kind, cfg, csv)._2

    /** [[afterRowFunction]] with the header the stage received. */
    private def withIncoming(kind: Kind, cfg: PipelineConfig, csv: String): (List[String], JobContext) = {
        val (data, evolved) = UploadLaneProbe.stage(csv, cfg, new Status)
        (data.header, transformation(kind, ctx(evolved, data)).process())
    }

    /** The ingest read without the object store (a declared column may then
      * arrive out of order: the column-order refusal for row-function
      * pipelines stays, Decision 7), then the stage with it. */
    private def afterRowFunctionIngestedWithoutObjectStore(kind: Kind, cfg: PipelineConfig, csv: String): JobContext = {
        val noOs = cfg.copy(destination = cfg.destination.copy(objectStore = null))
        val (data, evolved) = UploadLaneProbe.stage(csv, noOs, new Status)
        val withOs = evolved.copy(destination = evolved.destination.copy(objectStore = cfg.destination.objectStore))
        transformation(kind, ctx(withOs, data)).process()
    }

    private def stagedRows(c: JobContext): List[String] = {
        val it = c.data.rowIterator()
        try it.toList
        finally it.close()
    }

    /** Tagged string values: column c of row i holds "c#i". */
    private def taggedCsv(header: Seq[String], rows: Int): String =
        (header.mkString(",") +: (1 to rows).map(i => header.map(h => h.toLowerCase + "#" + i).mkString(","))).mkString("\n") + "\n"

    private def loaderFrame(c: JobContext): DataFrame = {
        val fields = destFieldsOf(c.config)
        SparkObjectStoreLoader.refuseNullFilledRequired(c.config, fields, c.data.header, c.data.rowCount)
        // As the loader reads it (with the staged payload's marker), and with
        // the loader's clean-up of any read copy once the rows are read.
        val df = SparkObjectStoreLoader.stagedDataFrameFor(spark, c.data.staged.path, fields, c.data.header, ",", c.data.staged.emptyRecordsAreRows)
        try spark.createDataFrame(java.util.Arrays.asList(df.collect(): _*), df.schema)
        finally SparkObjectStoreLoader.deleteReadCopies(c.data.staged.path)
    }

    private def writeAndReadBack(df: DataFrame, fmt: String): DataFrame = {
        val out = Files.createTempDirectory(root, "out-" + fmt).resolve("t").toUri.toString
        df.write.mode("append").format(fmt).save(out)
        spark.read.format(fmt).load(out)
    }

    /** Rows of `df` as column -> value maps. */
    private def records(df: DataFrame): List[Map[String, Any]] =
        df.collect().toList.map(r => df.columns.toList.map(c => c -> r.getAs[Any](c)).toMap)

    /** Problems with tagged records: a value that is not "<its column>#<row>",
      * or not null for a column the file does not carry. */
    private def tagProblems(label: String, recs: List[Map[String, Any]], fileColumns: Set[String]): List[String] =
        recs.flatMap { rec =>
            val i = rec.values.collectFirst { case s: String if s.contains("#") => s.substring(s.indexOf('#') + 1) }.getOrElse("?")
            rec.toList.collect {
                case (col, v) if v != (if (fileColumns.contains(col.toLowerCase)) col.toLowerCase + "#" + i else null) =>
                    label + ": " + col + " holds " + v
            }
        }

    /** What the four SQL loaders send (Postgres, SQL Server, Snowflake,
      * Databricks): the column list `copyFields()` builds (destination fields
      * the header names, in destination order; identical in all four) and
      * the body DestSchemaProjector.csvBody streams, as column -> value maps. */
    private def sqlRecords(c: JobContext): (List[String], List[Map[String, String]]) = {
        val dest = destFieldsOf(c.config)
        val header = c.data.header
        val columns =
            if (header != null && header.nonEmpty) { val hs = header.map(_.toLowerCase).toSet; dest.filter(f => hs.contains(f.name.toLowerCase)) }
            else dest
        val body = DestSchemaProjector.csvBody(c)
        val text =
            try body.mkString
            finally body.close()
        val names = columns.map(_.name)
        (names, text.split("\n").toList.map(line => names.zip(line.split(",", -1).toList).toMap))
    }

    private def collect(problems: ListBuffer[String], label: String)(body: => Unit): Unit =
        Try(body).failed.foreach(t => problems += label + ": " + String.valueOf(t.getMessage).split("\n").head)

    // ==========================================================================
    // Object store: every value under its own name (fail today)
    // ==========================================================================

    test("object store, string columns, source order differs from the destination, no declared column: every value under its own name") {
        val problems = ListBuffer[String]()
        for (kind <- kinds; fmt <- Seq("parquet", "orc")) {
            val label = kind.label + " / " + fmt
            collect(problems, label) {
                inRun {
                    val cfg = config(kind, Seq("name", "id"), Seq(sf("id"), sf("name")), ObjectStore(prefixKey = "rowfn", fileFormat = fmt))
                    val out = afterRowFunction(kind, cfg, taggedCsv(Seq("name", "id"), 2))
                    problems ++= tagProblems(label + " (header " + out.data.header + ")", records(writeAndReadBack(loaderFrame(out), fmt)), Set("id", "name"))
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("object store, typed columns, source order differs from the destination, no declared column: every value under its own name") {
        val problems = ListBuffer[String]()
        val dest = Seq(sf("id", "int"), sf("admit_date", "date"), sf("name"))
        for (kind <- kinds; fmt <- Seq("parquet", "orc")) {
            val label = kind.label + " / " + fmt
            collect(problems, label) {
                inRun {
                    val cfg = config(kind, Seq("name", "id", "admit_date"), dest, ObjectStore(prefixKey = "rowfn", fileFormat = fmt))
                    val out = afterRowFunction(kind, cfg, "name,id,admit_date\nalice,1,2024-01-02\nbob,2,2024-03-04\n")
                    val rows = records(writeAndReadBack(loaderFrame(out), fmt)).sortBy(_("id").asInstanceOf[Int])
                    val expected = List(
                        Map("id" -> 1, "admit_date" -> java.sql.Date.valueOf("2024-01-02"), "name" -> "alice"),
                        Map("id" -> 2, "admit_date" -> java.sql.Date.valueOf("2024-03-04"), "name" -> "bob")
                    )
                    if (rows != expected) problems += label + ": " + rows + " (header " + out.data.header + ")"
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("object store, a declared column out of order (ingested without the object store), typed: every value under its own name") {
        // On v1.64.0 the object-store ingest still refuses a declared column out
        // of order for a row-function pipeline (Decision 7 keeps that refusal),
        // so the ingest runs without the object store, as the restored
        // ObjectStoreColumnOrderSpec case does; the stage and the read then
        // see source id,name,admit_date against destination id,admit_date,name.
        val problems = ListBuffer[String]()
        val dest = Seq(sf("id", "int"), sf("admit_date", "date"), sf("name"))
        for (kind <- kinds; fmt <- Seq("parquet", "orc")) {
            val label = kind.label + " / " + fmt
            collect(problems, label) {
                inRun {
                    val cfg = config(kind, Seq("id", "name"), dest, ObjectStore(prefixKey = "rowfn", fileFormat = fmt))
                    val out = afterRowFunctionIngestedWithoutObjectStore(kind, cfg, "id,name,admit_date\n1,alice,2024-01-02\n2,bob,2024-03-04\n")
                    val rows = records(writeAndReadBack(loaderFrame(out), fmt)).sortBy(_("id").asInstanceOf[Int])
                    val expected = List(
                        Map("id" -> 1, "admit_date" -> java.sql.Date.valueOf("2024-01-02"), "name" -> "alice"),
                        Map("id" -> 2, "admit_date" -> java.sql.Date.valueOf("2024-03-04"), "name" -> "bob")
                    )
                    if (rows != expected) problems += label + ": " + rows + " (header " + out.data.header + ")"
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    // ==========================================================================
    // Object store pins (pass today for the REST kinds): what must not change
    // ==========================================================================

    test("pin (v1.63.0): source order equal to the destination order loads exactly as before, string and typed") {
        val problems = ListBuffer[String]()
        for (kind <- kinds; fmt <- Seq("parquet", "orc")) {
            val label = kind.label + " / " + fmt
            collect(problems, label) {
                inRun {
                    val os = ObjectStore(prefixKey = "rowfn", fileFormat = fmt)
                    val strings = afterRowFunction(kind, config(kind, Seq("id", "name"), Seq(sf("id"), sf("name")), os), taggedCsv(Seq("id", "name"), 2))
                    assert(strings.data.header == List("id", "name"), "header " + strings.data.header)
                    problems ++= tagProblems(label, records(writeAndReadBack(loaderFrame(strings), fmt)), Set("id", "name"))
                    val typed = afterRowFunction(
                        kind,
                        config(kind, Seq("id", "admit_date", "name"), Seq(sf("id", "int"), sf("admit_date", "date"), sf("name")), os),
                        "id,admit_date,name\n1,2024-01-02,alice\n"
                    )
                    val rows = records(writeAndReadBack(loaderFrame(typed), fmt))
                    if (rows != List(Map("id" -> 1, "admit_date" -> java.sql.Date.valueOf("2024-01-02"), "name" -> "alice"))) problems += label + ": " + rows
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("pin (v1.63.0): a destination-only column after the source columns stays out of the SQL column list") {
        // source id, name; destination id, name, created_at. On v1.63.0 the SQL
        // loaders COPY (id, name) only, so the table's default fills created_at.
        // Naming created_at in the header would COPY an explicit null over that
        // default (or fail a NOT NULL column with a default).
        val problems = ListBuffer[String]()
        for (kind <- kinds) {
            collect(problems, kind.label) {
                inRun {
                    val out =
                        afterRowFunction(kind, config(kind, Seq("id", "name"), Seq(sf("id"), sf("name"), sf("created_at"))), taggedCsv(Seq("id", "name"), 2))
                    val (columns, rows) = sqlRecords(out)
                    if (columns != List("id", "name")) problems += kind.label + ": SQL column list " + columns
                    problems ++= tagProblems(kind.label + " SQL", rows, Set("id", "name"))
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("object store: a destination-only column after the source columns loads null, the rest under their own names (parquet and orc)") {
        // On v1.63.0 the row function writes id,name,<empty> under the header
        // (id, name); the by-name read takes two columns from three-value rows
        // and FAILFAST refuses them (malformed record), so the run fails.
        val problems = ListBuffer[String]()
        for (kind <- kinds; fmt <- Seq("parquet", "orc")) {
            val label = kind.label + " / " + fmt
            collect(problems, label) {
                inRun {
                    val cfg = config(kind, Seq("id", "name"), Seq(sf("id"), sf("name"), sf("created_at")), ObjectStore(prefixKey = "rowfn", fileFormat = fmt))
                    val out = afterRowFunction(kind, cfg, taggedCsv(Seq("id", "name"), 2))
                    problems ++= tagProblems(label + " (header " + out.data.header + ")", records(writeAndReadBack(loaderFrame(out), fmt)), Set("id", "name"))
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("pin (v1.63.0): an Iceberg merge key only the destination declares is still refused by the pre-flight after a row function") {
        val problems = ListBuffer[String]()
        val os = ObjectStore(prefixKey = "rowfn", fileFormat = "iceberg", writeMode = "merge", keyFields = jl("k"))
        for (kind <- kinds) {
            collect(problems, kind.label) {
                inRun {
                    val out = afterRowFunction(kind, config(kind, Seq("id", "name"), Seq(sf("id"), sf("name"), sf("k")), os), taggedCsv(Seq("id", "name"), 1))
                    Try(SparkObjectStoreLoader.refuseBeforeLoaders(out)) match {
                        case scala.util.Failure(e: DatrisException) if e.getMessage.contains("key field(s): k") => ()
                        case other => problems += kind.label + ": not refused for the null merge key: " + other + " (header " + out.data.header + ")"
                    }
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("pin (v1.64.0): a partition column only the destination declares is still refused by the pre-flight after a row function") {
        // Parquet / ORC partitionBy and Iceberg with deleteBeforeWrite are the
        // cases refuseBeforeLoaders checks partition columns for.
        val problems = ListBuffer[String]()
        val stores = Seq(
            "parquet" -> ObjectStore(prefixKey = "rowfn", fileFormat = "parquet", partitionBy = jl("p")),
            "orc" -> ObjectStore(prefixKey = "rowfn", fileFormat = "orc", partitionBy = jl("p")),
            "iceberg deleteBeforeWrite" -> ObjectStore(prefixKey = "rowfn", fileFormat = "iceberg", partitionBy = jl("p"), deleteBeforeWrite = true)
        )
        for (kind <- kinds; (osLabel, os) <- stores) {
            val label = kind.label + " / " + osLabel
            collect(problems, label) {
                inRun {
                    val out = afterRowFunction(kind, config(kind, Seq("id", "name"), Seq(sf("id"), sf("name"), sf("p")), os), taggedCsv(Seq("id", "name"), 1))
                    Try(SparkObjectStoreLoader.refuseBeforeLoaders(out)) match {
                        case scala.util.Failure(e: DatrisException) if e.getMessage.contains("partition column(s): p") => ()
                        case other => problems += label + ": not refused for the null partition column: " + other + " (header " + out.data.header + ")"
                    }
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    // ==========================================================================
    // SQL loaders (column list + projected body, the same for all four engines)
    // ==========================================================================

    test("SQL loaders: source order differs from the destination: every value under its own column") {
        val problems = ListBuffer[String]()
        for (kind <- kinds) {
            collect(problems, kind.label) {
                inRun {
                    val out = afterRowFunction(kind, config(kind, Seq("name", "id"), Seq(sf("id"), sf("name"))), taggedCsv(Seq("name", "id"), 2))
                    val (columns, rows) = sqlRecords(out)
                    if (columns.toSet != Set("id", "name")) problems += kind.label + ": column list " + columns
                    problems ++= tagProblems(kind.label + " (header " + out.data.header + ")", rows, Set("id", "name"))
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("SQL loaders: a source column the destination leaves out: every value under its own column") {
        val problems = ListBuffer[String]()
        for (kind <- kinds) {
            collect(problems, kind.label) {
                inRun {
                    val out =
                        afterRowFunction(kind, config(kind, Seq("id", "note", "name"), Seq(sf("id"), sf("name"))), taggedCsv(Seq("id", "note", "name"), 2))
                    val (columns, rows) = sqlRecords(out)
                    if (columns != List("id", "name")) problems += kind.label + ": column list " + columns
                    problems ++= tagProblems(kind.label + " (header " + out.data.header + ")", rows, Set("id", "name"))
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("SQL loaders: a destination-only column between source columns: left out of the column list, the other values in place") {
        // source id, name; destination id, created_at, name. On v1.64.0 the rows
        // are id,<empty>,name under the header (id, name): name reads cell 1, the empty one.
        val problems = ListBuffer[String]()
        for (kind <- kinds) {
            collect(problems, kind.label) {
                inRun {
                    val out =
                        afterRowFunction(kind, config(kind, Seq("id", "name"), Seq(sf("id"), sf("created_at"), sf("name"))), taggedCsv(Seq("id", "name"), 2))
                    val (columns, rows) = sqlRecords(out)
                    if (columns != List("id", "name")) problems += kind.label + ": column list " + columns
                    problems ++= tagProblems(kind.label + " (header " + out.data.header + ")", rows, Set("id", "name"))
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("pin (v1.63.0): same columns, same order: staged rows, header, SQL column list and body as before") {
        val problems = ListBuffer[String]()
        for (kind <- kinds) {
            collect(problems, kind.label) {
                inRun {
                    val out = afterRowFunction(kind, config(kind, Seq("id", "name"), Seq(sf("id"), sf("name"))), taggedCsv(Seq("id", "name"), 2))
                    if (stagedRows(out) != List("id#1,name#1", "id#2,name#2")) problems += kind.label + ": staged rows " + stagedRows(out)
                    if (out.data.header != List("id", "name")) problems += kind.label + ": header " + out.data.header
                    val (columns, rows) = sqlRecords(out)
                    if (columns != List("id", "name")) problems += kind.label + ": column list " + columns
                    if (rows != List(Map("id" -> "id#1", "name" -> "name#1"), Map("id" -> "id#2", "name" -> "name#2"))) problems += kind.label + ": " + rows
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    // ==========================================================================
    // Header-keyed destinations: scratch and the REST destination
    // ==========================================================================

    /** The scratch loader's records for `out`, as key -> value maps. */
    private def scratchRecords(out: JobContext): List[Map[String, Any]] = {
        val dir = Files.createTempDirectory(root, "scratch-")
        new ScratchLoader(out, ScratchLoader.Settings(dir.toUri.toString.stripSuffix("/"), 100, 1)).process()
        val files = Files.walk(dir).iterator().asScala.filter(p => Files.isRegularFile(p) && p.toString.endsWith(".jsonl")).toList
        files.flatMap(f => Files.readAllLines(f).asScala).map { line =>
            JsonParser.parseString(line).getAsJsonObject.entrySet().asScala.map(e => e.getKey -> (e.getValue.getAsString: Any)).toMap
        }
    }

    test("scratch destination: each record's keys hold their own values when the source order differs") {
        val problems = ListBuffer[String]()
        for (kind <- kinds) {
            collect(problems, kind.label) {
                inRun {
                    val out = afterRowFunction(kind, config(kind, Seq("name", "id"), Seq(sf("id"), sf("name"))), taggedCsv(Seq("name", "id"), 2))
                    val recs = scratchRecords(out)
                    if (recs.size != 2) problems += kind.label + ": " + recs.size + " records"
                    problems ++= tagProblems(kind.label + " (header " + out.data.header + ")", recs, Set("id", "name"))
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("scratch destination: a source column the destination leaves out: records carry only the destination's columns, each its own value") {
        // source id, note, name; destination id, name. On v1.64.0 the rows are
        // id,name under the header (id, note, name): note holds name's value
        // and name is empty.
        val problems = ListBuffer[String]()
        for (kind <- kinds) {
            collect(problems, kind.label) {
                inRun {
                    val out =
                        afterRowFunction(kind, config(kind, Seq("id", "note", "name"), Seq(sf("id"), sf("name"))), taggedCsv(Seq("id", "note", "name"), 2))
                    val recs = scratchRecords(out)
                    if (recs.size != 2) problems += kind.label + ": " + recs.size + " records"
                    recs.foreach(r => if (r.keySet != Set("id", "name")) problems += kind.label + ": record keys " + r.keySet.toList.sorted)
                    problems ++= tagProblems(kind.label + " (header " + out.data.header + ")", recs, Set("id", "name"))
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    /** The REST destination's batch payloads for `out`: (header, row values) per row. */
    private def restDestinationRows(out: JobContext): List[(List[String], List[String])] = {
        val runner = new ai.datris.controller.RestEndpointRunner(out, RestEndpoint(url, batchSize = 10), destination = true)
        val batches = runner.requestBatches()
        val bodies =
            try batches.toList
            finally batches.close()
        bodies.flatMap { case (json, _) =>
            val data = JsonParser.parseString(json).getAsJsonObject.getAsJsonObject("data")
            val header = data.getAsJsonArray("header").asScala.map(_.getAsString).toList
            data.getAsJsonArray("rows").asScala.map(r => (header, r.getAsString.split(",", -1).toList)).toList
        }
    }

    test("REST destination: the batch payload's header describes its rows when the source order differs") {
        val problems = ListBuffer[String]()
        for (kind <- kinds) {
            collect(problems, kind.label) {
                inRun {
                    val out = afterRowFunction(kind, config(kind, Seq("name", "id"), Seq(sf("id"), sf("name"))), taggedCsv(Seq("name", "id"), 2))
                    val recs = restDestinationRows(out).map { case (h, vs) => h.zip(vs).toMap[String, Any] }
                    problems ++= tagProblems(kind.label + " (header " + out.data.header + ")", recs, Set("id", "name"))
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("REST destination (Decision 3): with a destination-only column each row has exactly as many values as the payload header has names") {
        // On v1.64.0 the rows carry a trailing empty value for created_at that
        // the header (id, name) does not name.
        val problems = ListBuffer[String]()
        for (kind <- kinds) {
            collect(problems, kind.label) {
                inRun {
                    val out =
                        afterRowFunction(kind, config(kind, Seq("id", "name"), Seq(sf("id"), sf("name"), sf("created_at"))), taggedCsv(Seq("id", "name"), 2))
                    restDestinationRows(out).foreach { case (h, vs) =>
                        if (h.size != vs.size) problems += kind.label + ": header " + h + " with row " + vs
                    }
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    // ==========================================================================
    // The stage itself (stands in for Kafka and ActiveMQ, which label cell i
    // with header(i) and have no local seam)
    // ==========================================================================

    /** Problems with the stage's output against "kept": the destination fields
      * the incoming header names (without regard to case), in destination
      * order. `data.header` spells each the way the incoming header does
      * (Decision 2), `headerWithSchema` is those destination fields, every row
      * has exactly one value per header name, and each value is its column's
      * tag. */
    private def stageProblems(label: String, incoming: List[String], out: JobContext): List[String] = {
        val in = incoming.map(_.toLowerCase).toSet
        val kept = destFieldsOf(out.config).filter(f => in.contains(f.name.toLowerCase))
        val expectedHeader = kept.map(f => incoming.find(_.equalsIgnoreCase(f.name)).get)
        val problems = ListBuffer[String]()
        if (out.data.header != expectedHeader) problems += label + ": header " + out.data.header + ", expected " + expectedHeader
        val hws = Option(out.data.headerWithSchema).map(_.map(_.name)).orNull
        if (hws != kept.map(_.name)) problems += label + ": headerWithSchema " + hws + ", expected " + kept.map(_.name)
        stagedRows(out).zipWithIndex.foreach { case (row, i) =>
            val values = row.split(",", -1).toList
            if (values.size != out.data.header.size) problems += label + ": row " + (i + 1) + " has " + values.size + " values under " + out.data.header
            else {
                val want = expectedHeader.map(h => h.toLowerCase + "#" + (i + 1))
                if (values != want) problems += label + ": row " + (i + 1) + " is " + values + ", expected " + want
            }
        }
        problems.toList
    }

    test(
        "after the stage, the header has as many names as every row has values, and they are the destination columns the incoming header carried, in destination order"
    ) {
        val cases: Seq[(String, Seq[String], Seq[SchemaField])] = Seq(
            ("orders differ", Seq("name", "id"), Seq(sf("id"), sf("name"))),
            ("a source column the destination leaves out", Seq("id", "note", "name"), Seq(sf("id"), sf("name"))),
            ("a destination-only column between source columns", Seq("id", "name"), Seq(sf("id"), sf("created_at"), sf("name"))),
            ("a destination-only column after the source columns", Seq("id", "name"), Seq(sf("id"), sf("name"), sf("created_at"))),
            ("a destination-only column first, orders differ", Seq("name", "id"), Seq(sf("created_at"), sf("id"), sf("name"))),
            ("same columns, same order", Seq("id", "name"), Seq(sf("id"), sf("name")))
        )
        val problems = ListBuffer[String]()
        for (kind <- kinds; (caseLabel, source, dest) <- cases) {
            val label = kind.label + " / " + caseLabel
            collect(problems, label) {
                inRun {
                    // No object store: the stage is what is under test, for every destination.
                    val cfg = config(kind, source, dest, os = null)
                    val (incoming, out) = withIncoming(kind, cfg, taggedCsv(source, 2))
                    problems ++= stageProblems(label, incoming, out)
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    // ==========================================================================
    // Decision 6 (letter case IN)
    // ==========================================================================

    test("a destination column named in another letter case than the source keeps its value") {
        // source id, name; destination ID, Name. On v1.64.0 the stage looks each
        // value up by the exact destination name in a map keyed by source names,
        // so both columns are written "".
        val problems = ListBuffer[String]()
        for (kind <- kinds) {
            collect(problems, kind.label) {
                inRun {
                    val cfg = config(kind, Seq("id", "name"), Seq(sf("ID"), sf("Name")), os = null)
                    val (incoming, out) = withIncoming(kind, cfg, taggedCsv(Seq("id", "name"), 2))
                    problems ++= stageProblems(kind.label, incoming, out)
                    val (columns, rows) = sqlRecords(out)
                    if (columns != List("ID", "Name")) problems += kind.label + ": SQL column list " + columns
                    problems ++= tagProblems(kind.label + " SQL (header " + out.data.header + ")", rows, Set("id", "name"))
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    // ==========================================================================
    // What the function returns (review round 1, finding 3): every case runs
    // the four kinds with a function that does more than echo.
    // ==========================================================================

    /** A row function endpoint that applies `f` to each row it receives (row
      * mode: `row`; batch mode: each of `rows`). `f` returns the result row,
      * or JsonNull to remove the row. */
    private def rowResultHandler(f: com.google.gson.JsonObject => com.google.gson.JsonElement): HttpHandler = new HttpHandler {
        override def handle(exchange: HttpExchange): Unit = {
            val req = JsonParser.parseString(new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject
            val resp = new com.google.gson.JsonObject
            resp.addProperty("status", "success")
            if (req.has("row")) resp.add("row", f(req.getAsJsonObject("row")))
            else {
                val out = new com.google.gson.JsonArray
                req.getAsJsonArray("rows").asScala.foreach(r => out.add(f(r.getAsJsonObject)))
                resp.add("rows", out)
            }
            val bytes = new com.google.gson.GsonBuilder().serializeNulls().create().toJson(resp).getBytes(StandardCharsets.UTF_8)
            exchange.getResponseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.length.toLong)
            exchange.getResponseBody.write(bytes)
            exchange.close()
        }
    }

    private def str(o: com.google.gson.JsonObject, k: String): String = o.get(k).getAsString

    private def obj(kvs: (String, com.google.gson.JsonElement)*): com.google.gson.JsonObject = {
        val o = new com.google.gson.JsonObject
        kvs.foreach { case (k, v) => o.add(k, v) }
        o
    }

    private def js(s: String): com.google.gson.JsonElement = new com.google.gson.JsonPrimitive(s)
    private def jn(n: Number): com.google.gson.JsonElement = new com.google.gson.JsonPrimitive(n)

    /** The REST endpoints (path -> row result) and the javascript twin of each. */
    private lazy val resultFunctions: Map[String, com.google.gson.JsonObject => com.google.gson.JsonElement] = Map(
        // changes a value, adds a key no schema has
        "upper" -> (r => obj("id" -> r.get("id"), "name" -> js(str(r, "name").toUpperCase), "junk" -> js("j"))),
        // returns numbers (gson reads them as doubles)
        "number" -> (_ => obj("id" -> jn(7), "name" -> jn(1.5))),
        // returns the destination column under another letter case only
        "case" -> (r => obj("id" -> r.get("id"), "NAME" -> js("X"))),
        // returns null for a column
        "nullvalue" -> (r => obj("id" -> r.get("id"), "name" -> com.google.gson.JsonNull.INSTANCE)),
        // removes the second row
        "drop" -> (r => if (str(r, "id") == "id#2") com.google.gson.JsonNull.INSTANCE else r),
        // derives a destination-only column from a source column
        "derive" -> (r => { val o = r.deepCopy(); o.addProperty("derived", "D-" + str(r, "raw")); o.addProperty("k", "K-" + str(r, "raw")); o }),
        // derives the destination-only column only for raw = c (the last row)
        "derive-last" -> (r => { val o = r.deepCopy(); if (str(r, "raw") == "c") o.addProperty("derived", "D-c"); o }),
        // returns the destination-only columns, empty or null
        "derive-blank" -> (r => { val o = r.deepCopy(); o.addProperty("derived", ""); o.add("k", com.google.gson.JsonNull.INSTANCE); o }),
        // supplies the key column k only for id 2
        "k-some" -> (r => { val o = r.deepCopy(); if (str(r, "id") == "2") o.addProperty("k", "K2"); o }),
        // whitespace, a zero, a false, and d only for id 2
        "mixed" -> (r => {
            val o = r.deepCopy(); o.addProperty("w", " "); o.addProperty("z", 0); o.addProperty("f", false)
            if (str(r, "id") == "2") o.addProperty("d", "D")
            o
        }),
        // the one kept column as whitespace, except bob for id 2
        "ws" -> (r => { val o = r.deepCopy(); o.addProperty("name", if (str(r, "id") == "2") "bob" else " "); o }),
        // returns a provenance column name
        "datris" -> (r => { val o = r.deepCopy(); o.addProperty("_datris_run_id", "planted"); o })
    )

    private val jsPrelude = "var HashMap = Java.type('java.util.HashMap'); var m = new HashMap(); "
    private val resultScripts: Map[String, String] = Map(
        "upper" -> (jsPrelude + "m.put('name', name.toUpperCase()); m.put('junk', 'j'); m;"),
        "number" -> (jsPrelude + "m.put('id', 7); m.put('name', 1.5); m;"),
        "case" -> (jsPrelude + "m.put('NAME', 'X'); m;"),
        "nullvalue" -> (jsPrelude + "m.put('name', null); m;"),
        "drop" -> (jsPrelude + "id == 'id#2' ? null : m;"),
        "derive" -> (jsPrelude + "m.put('derived', 'D-' + raw); m.put('k', 'K-' + raw); m;"),
        "derive-last" -> (jsPrelude + "if (raw == 'c') m.put('derived', 'D-c'); m;"),
        "derive-blank" -> (jsPrelude + "m.put('derived', ''); m.put('k', null); m;"),
        "k-some" -> (jsPrelude + "if (id == '2') m.put('k', 'K2'); m;"),
        "mixed" -> (jsPrelude + "m.put('w', ' '); m.put('z', 0); m.put('f', false); if (id == '2') m.put('d', 'D'); m;"),
        "datris" -> (jsPrelude + "m.put('_datris_run_id', 'planted'); m;"),
        "ws" -> (jsPrelude + "m.put('name', id == '2' ? 'bob' : ' '); m;")
    )

    private def functionAt(kind: Kind, path: String): RowFunction = {
        val u = "http://127.0.0.1:" + server.getAddress.getPort + "/" + path
        kind match {
            case RestRow => RowFunction("restEndpoint", List(u, "row").asJava)
            case RestBatchSized => RowFunction("restEndpoint", List(u, "batch", "30000", "", "", "2").asJava)
            case RestBatchWhole => RowFunction("restEndpoint", List(u, "batch").asJava)
            case Js => RowFunction("javascript", List("s3://test-config/javascript/" + path + ".js").asJava)
        }
    }

    /** The ingest read, then the stage running the `path` function of `kind`. */
    private def afterResultFunction(
        kind: Kind,
        path: String,
        source: Seq[String],
        dest: Seq[SchemaField],
        csv: String,
        os: ObjectStore = null
    ): JobContext = {
        val base = config(kind, source, dest, os)
        val cfg =
            base.copy(transformation = ai.datris.model.Transformation(rowFunctions = new java.util.ArrayList[RowFunction](List(functionAt(kind, path)).asJava)))
        val (data, evolved) = UploadLaneProbe.stage(csv, cfg, new Status)
        val c = ctx(evolved, data)
        (kind match {
            case Js => new Transformation(c, (_: String) => Some(resultScripts(path)))
            case _ => new Transformation(c)
        }).process()
    }

    /** Runs `body` for every kind and fails with every problem it reports. */
    private def forEveryKind(body: Kind => List[String]): Unit = {
        val problems = ListBuffer[String]()
        for (kind <- kinds) collect(problems, kind.label)(inRun(problems ++= body(kind)))
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    private def expectStage(label: String, out: JobContext, header: List[String], rows: List[String]): List[String] =
        List(
            if (out.data.header != header) Some(label + ": header " + out.data.header + ", expected " + header) else None,
            if (stagedRows(out) != rows) Some(label + ": staged rows " + stagedRows(out) + ", expected " + rows) else None
        ).flatten

    test("a value the function changes is written under its own column, orders differ; a key no schema has is ignored") {
        forEveryKind { kind =>
            val out = afterResultFunction(kind, "upper", Seq("name", "id"), Seq(sf("id"), sf("name")), taggedCsv(Seq("name", "id"), 2))
            expectStage(kind.label, out, List("id", "name"), List("id#1,NAME#1", "id#2,NAME#2"))
        }
    }

    test("numbers the function returns are written as text: a whole number without a fraction, others as they are") {
        forEveryKind { kind =>
            val out = afterResultFunction(kind, "number", Seq("id", "name"), Seq(sf("id"), sf("name")), taggedCsv(Seq("id", "name"), 1))
            expectStage(kind.label, out, List("id", "name"), List("7,1.5"))
        }
    }

    test("a result key in another letter case than the destination column is that column's value (Decision 6)") {
        // v1.64.0: row and javascript modes wrote the incoming value, batch wrote "".
        forEveryKind { kind =>
            val out = afterResultFunction(kind, "case", Seq("id", "name"), Seq(sf("id"), sf("name")), taggedCsv(Seq("id", "name"), 1))
            expectStage(kind.label, out, List("id", "name"), List("id#1,X"))
        }
    }

    test("a null result value: row and javascript modes keep the incoming value, batch mode writes empty (unchanged)") {
        forEveryKind { kind =>
            val out = afterResultFunction(kind, "nullvalue", Seq("name", "id"), Seq(sf("id"), sf("name")), taggedCsv(Seq("name", "id"), 1))
            val name = kind match {
                case RestBatchSized | RestBatchWhole => ""
                case _ => "name#1"
            }
            expectStage(kind.label, out, List("id", "name"), List("id#1," + name))
        }
    }

    test("a row the function returns null for is removed; the header still names the kept columns") {
        forEveryKind { kind =>
            val out = afterResultFunction(kind, "drop", Seq("name", "id"), Seq(sf("id"), sf("name")), taggedCsv(Seq("name", "id"), 3))
            expectStage(kind.label, out, List("id", "name"), List("id#1,name#1", "id#3,name#3"))
        }
    }

    // ---- review round 1, finding 2: one kept column, empty values ---------------

    /** The SQL body text exactly as the loaders stream it. */
    private def sqlBodyText(c: JobContext, emptyRow: String = ""): String = {
        val body = DestSchemaProjector.csvBody(c, emptyRow)
        try body.mkString
        finally body.close()
    }

    test("one kept column holding empty values: every row reaches the staged reader, object store, SQL body and scratch, as an unquoted empty value") {
        // source name, id; destination name, created_at: kept is (name). The
        // empty value stays an empty line (as v1.64.0's projected SQL body and
        // scratch values had it); the stage ends the file with a line break
        // when the last row is empty so the staged reader keeps it, the object
        // store read keeps empty records of a one-column file, and the SQL body
        // ends with a line break when its last row is empty.
        val csv = "name,id\n,1\nbob,2\n,3\n"
        forEveryKind { kind =>
            val problems = ListBuffer[String]()
            val os = ObjectStore(prefixKey = "rowfn", fileFormat = "parquet")
            val out = afterRowFunction(kind, config(kind, Seq("name", "id"), Seq(sf("name"), sf("created_at")), os), csv)
            if (out.data.header != List("name")) problems += kind.label + ": header " + out.data.header
            if (out.data.rowCount != 3L || stagedRows(out) != List("", "bob", ""))
                problems += kind.label + ": rowCount " + out.data.rowCount + ", staged " + stagedRows(out)
            val loaded = records(writeAndReadBack(loaderFrame(out), "parquet")).map(r => (r("name"), r("created_at")))
            if (loaded.size != 3 || loaded.count(_ == (("bob", null))) != 1 || loaded.count(_ == ((null, null))) != 2)
                problems += kind.label + ": object store rows " + loaded
            // Postgres COPY, Snowflake PUT and SQL Server read this body: three
            // lines, the empty ones unquoted (NULL).
            val text = sqlBodyText(out)
            if (text != "\nbob\n\n") problems += kind.label + ": SQL body " + text.replace("\n", "\\n")
            // SQL Server's parse of that body (the loader's format): null, bob, null.
            val parsed = SqlServerLoader.csvFormat(out).parse(new java.io.StringReader(text)).getRecords.asScala.toList.map(r => Option(r.get(0)))
            if (parsed != List(None, Some("bob"), None)) problems += kind.label + ": SQL Server records " + parsed
            // Databricks (read_files skips empty lines) gets a quoted empty value, null under nullValue ''.
            val databricks = sqlBodyText(out, "\"\"")
            if (databricks != "\"\"\nbob\n\"\"") problems += kind.label + ": Databricks body " + databricks
            val recs = scratchRecords(out)
            if (recs.size != 3 || recs.map(_.keySet) != List.fill(3)(Set("name")) || recs.map(_("name")) != List("", "bob", ""))
                problems += kind.label + ": scratch " + recs
            restDestinationRows(out).map(_._2) match {
                case rows if rows == List(List(""), List("bob"), List("")) => ()
                case rows => problems += kind.label + ": REST destination rows " + rows
            }
            problems.toList
        }
    }

    test("one kept typed column holding empty values: every row loads on the object store as null") {
        val csv = "n,id\n,1\n5,2\n,3\n"
        forEveryKind { kind =>
            val os = ObjectStore(prefixKey = "rowfn", fileFormat = "orc")
            val out = afterRowFunction(kind, config(kind, Seq("n", "id"), Seq(sf("n", "int"), sf("created_at", "date")), os), csv)
            val loaded = records(writeAndReadBack(loaderFrame(out), "orc")).map(_("n"))
            if (loaded.size != 3 || loaded.count(_ == 5) != 1 || loaded.count(_ == null) != 2) List(kind.label + ": object store " + loaded) else Nil
        }
    }

    test("no destination column kept (none in the incoming header, none returned by the function): the stage fails, naming both column lists") {
        // v1.64.0 wrote one all-empty row per input row under the incoming
        // header; on the object store that loaded all-null rows.
        forEveryKind { kind =>
            Try(afterRowFunction(kind, config(kind, Seq("a", "b"), Seq(sf("x"), sf("y"))), taggedCsv(Seq("a", "b"), 1))) match {
                case scala.util.Failure(e: DatrisException)
                    if e.getMessage.contains("no destination column is in the incoming header and the row function returned a value for none of them") &&
                        e.getMessage.contains("a, b") && e.getMessage.contains("x, y") =>
                    Nil
                case other => List(kind.label + ": " + other)
            }
        }
    }

    // ---- owner ruling on finding 1 (2026-12-01): "load it everywhere" -----------
    // A destination column is kept when the incoming header has it OR the
    // function supplies a value for it (a non-null, non-empty value under a
    // key matching it without regard to case) in at least one row of the stage.

    test("a value the function derives for a destination-only column is written (source id, raw; destination id, derived), and loads on the object store") {
        forEveryKind { kind =>
            val problems = ListBuffer[String]()
            val os = ObjectStore(prefixKey = "rowfn", fileFormat = "parquet")
            val out = afterResultFunction(kind, "derive", Seq("id", "raw"), Seq(sf("id"), sf("derived")), "id,raw\n1,a\n2,b\n", os)
            problems ++= expectStage(kind.label, out, List("id", "derived"), List("1,D-a", "2,D-b"))
            if (Option(out.data.headerWithSchema).map(_.map(_.name)).orNull != List("id", "derived"))
                problems += kind.label + ": headerWithSchema " + out.data.headerWithSchema
            val loaded = records(writeAndReadBack(loaderFrame(out), "parquet")).sortBy(_("id").toString)
            if (loaded != List(Map("id" -> "1", "derived" -> "D-a"), Map("id" -> "2", "derived" -> "D-b"))) problems += kind.label + ": object store " + loaded
            problems.toList
        }
    }

    test("a derived destination-only column after kept columns is written; a source column the destination lacks is not (source id, raw, note)") {
        forEveryKind { kind =>
            val out = afterResultFunction(kind, "derive", Seq("id", "raw", "note"), Seq(sf("id"), sf("raw"), sf("derived")), "id,raw,note\n1,a,n\n")
            expectStage(kind.label, out, List("id", "raw", "derived"), List("1,a,D-a"))
        }
    }

    test(
        "source id, raw; destination id, raw, derived (failed on v1.64.0): the derived value loads on the object store, SQL, scratch and the REST destination"
    ) {
        forEveryKind { kind =>
            val problems = ListBuffer[String]()
            val os = ObjectStore(prefixKey = "rowfn", fileFormat = "orc")
            val out = afterResultFunction(kind, "derive", Seq("id", "raw"), Seq(sf("id"), sf("raw"), sf("derived")), "id,raw\n1,a\n2,b\n", os)
            problems ++= expectStage(kind.label, out, List("id", "raw", "derived"), List("1,a,D-a", "2,b,D-b"))
            val loaded = records(writeAndReadBack(loaderFrame(out), "orc")).sortBy(_("id").toString)
            if (loaded != List(Map("id" -> "1", "raw" -> "a", "derived" -> "D-a"), Map("id" -> "2", "raw" -> "b", "derived" -> "D-b")))
                problems += kind.label + ": object store " + loaded
            val (columns, rows) = sqlRecords(out)
            if (columns != List("id", "raw", "derived")) problems += kind.label + ": SQL column list " + columns
            if (rows != List(Map("id" -> "1", "raw" -> "a", "derived" -> "D-a"), Map("id" -> "2", "raw" -> "b", "derived" -> "D-b")))
                problems += kind.label + ": SQL body " + rows
            val recs = scratchRecords(out).sortBy(_("id").toString)
            if (recs != List(Map("id" -> "1", "raw" -> "a", "derived" -> "D-a"), Map("id" -> "2", "raw" -> "b", "derived" -> "D-b")))
                problems += kind.label + ": scratch " + recs
            val rest = restDestinationRows(out).map { case (h, vs) => h.zip(vs).toMap }
            if (rest != List(Map("id" -> "1", "raw" -> "a", "derived" -> "D-a"), Map("id" -> "2", "raw" -> "b", "derived" -> "D-b")))
                problems += kind.label + ": REST destination " + rest
            problems.toList
        }
    }

    test("a derived column between source columns is written in destination order") {
        forEveryKind { kind =>
            val out = afterResultFunction(kind, "derive", Seq("id", "name", "raw"), Seq(sf("id"), sf("derived"), sf("name")), "id,name,raw\n1,n1,a\n")
            val problems = expectStage(kind.label, out, List("id", "derived", "name"), List("1,D-a,n1"))
            val (columns, rows) = sqlRecords(out)
            problems ++ (if (columns != List("id", "derived", "name") || rows != List(Map("id" -> "1", "derived" -> "D-a", "name" -> "n1")))
                             List(kind.label + ": SQL " + columns + " " + rows)
                         else Nil)
        }
    }

    test("a column the function supplies only in the last row (another batch call when batched) is kept for every row, empty where not supplied") {
        // Three rows; batch size 2 makes two calls, and only the second call's
        // row supplies derived. One header for the whole stage.
        forEveryKind { kind =>
            val out = afterResultFunction(kind, "derive-last", Seq("id", "raw"), Seq(sf("id"), sf("derived")), "id,raw\n1,a\n2,b\n3,c\n")
            expectStage(kind.label, out, List("id", "derived"), List("1,", "2,", "3,D-c"))
        }
    }

    test("a destination-only column the function returns only as empty or null is not kept: it stays out of the SQL column list (table default)") {
        forEveryKind { kind =>
            val out = afterResultFunction(kind, "derive-blank", Seq("id", "raw"), Seq(sf("id"), sf("raw"), sf("derived"), sf("k")), "id,raw\n1,a\n")
            val problems = expectStage(kind.label, out, List("id", "raw"), List("1,a"))
            val (columns, _) = sqlRecords(out)
            problems ++ (if (columns != List("id", "raw")) List(kind.label + ": SQL column list " + columns) else Nil)
        }
    }

    test("a function that echoes only the incoming columns names exactly what the pins name (no supplied-only column)") {
        forEveryKind { kind =>
            val out = afterRowFunction(kind, config(kind, Seq("id", "name"), Seq(sf("id"), sf("name"), sf("created_at"))), taggedCsv(Seq("id", "name"), 2))
            expectStage(kind.label, out, List("id", "name"), List("id#1,name#1", "id#2,name#2"))
        }
    }

    test("pre-flight: a merge key or partition column the function supplies is not refused; a partition column it does not supply still is") {
        forEveryKind { kind =>
            val problems = ListBuffer[String]()
            def preflight(os: ObjectStore, dest: Seq[SchemaField]): Try[Unit] = {
                val out = afterResultFunction(kind, "derive", Seq("id", "raw"), dest, "id,raw\n1,a\n", os)
                Try(SparkObjectStoreLoader.refuseBeforeLoaders(out))
            }
            val merge = ObjectStore(prefixKey = "rowfn", fileFormat = "iceberg", writeMode = "merge", keyFields = jl("k"))
            preflight(merge, Seq(sf("id"), sf("raw"), sf("k"))) match {
                case scala.util.Failure(e) if String.valueOf(e.getMessage).contains("key field(s): k") =>
                    problems += kind.label + ": supplied merge key refused: " + e.getMessage
                case _ => ()
            }
            val partitionK = ObjectStore(prefixKey = "rowfn", fileFormat = "parquet", partitionBy = jl("k"))
            preflight(partitionK, Seq(sf("id"), sf("raw"), sf("k"))) match {
                case scala.util.Failure(e) if String.valueOf(e.getMessage).contains("partition column(s): k") =>
                    problems += kind.label + ": supplied partition column refused: " + e.getMessage
                case _ => ()
            }
            val partitionP = ObjectStore(prefixKey = "rowfn", fileFormat = "parquet", partitionBy = jl("p"))
            preflight(partitionP, Seq(sf("id"), sf("raw"), sf("p"))) match {
                case scala.util.Failure(e: DatrisException) if e.getMessage.contains("partition column(s): p") => ()
                case other => problems += kind.label + ": partition column the function does not supply not refused: " + other
            }
            problems.toList
        }
    }

    test("a function that derives every destination column loads (no destination column in the incoming header)") {
        forEveryKind { kind =>
            val out = afterResultFunction(kind, "derive", Seq("id", "raw"), Seq(sf("derived")), "id,raw\n1,a\n")
            expectStage(kind.label, out, List("derived"), List("D-a"))
        }
    }

    test("pin: same columns, same order: SQL body text exact, and the object store reads the staged file itself (no copy)") {
        forEveryKind { kind =>
            val out = afterRowFunction(kind, config(kind, Seq("id", "name"), Seq(sf("id"), sf("name"))), taggedCsv(Seq("id", "name"), 2))
            val problems = ListBuffer[String]()
            if (sqlBodyText(out) != "id#1,name#1\nid#2,name#2") problems += kind.label + ": SQL body " + sqlBodyText(out)
            if (sqlBodyText(out, "\"\"") != "id#1,name#1\nid#2,name#2") problems += kind.label + ": Databricks body " + sqlBodyText(out, "\"\"")
            if (SparkObjectStoreLoader.withoutBlankRecords(out.data.staged.path, ",") != out.data.staged.path)
                problems += kind.label + ": object store read a copy"
            val bytes = new String(Files.readAllBytes(java.nio.file.Paths.get(out.data.staged.path)), StandardCharsets.UTF_8)
            if (bytes != "id#1,name#1\nid#2,name#2") problems += kind.label + ": staged bytes " + bytes
            problems.toList
        }
    }

    // ---- review round 2 ---------------------------------------------------------

    test("round 2 finding 2: a merge key only the function supplies, missing in some rows, fails the stage naming the column and the first row without it") {
        forEveryKind { kind =>
            val os = ObjectStore(prefixKey = "rowfn", fileFormat = "iceberg", writeMode = "merge", keyFields = jl("k"))
            Try(afterResultFunction(kind, "k-some", Seq("id"), Seq(sf("id"), sf("k")), "id\n1\n2\n3\n", os)) match {
                case scala.util.Failure(e: DatrisException)
                    if e.getMessage.contains("destination column 'k' is a key field or partition column") && e.getMessage.contains("output row 1.") =>
                    Nil
                case other => List(kind.label + ": " + other)
            }
        }
    }

    test("round 2 finding 2: a partition column or SQL key field only the function supplies, missing in some rows, fails the stage too") {
        forEveryKind { kind =>
            val partition = ObjectStore(prefixKey = "rowfn", fileFormat = "parquet", partitionBy = jl("k"))
            val viaPartition = Try(afterResultFunction(kind, "k-some", Seq("id"), Seq(sf("id"), sf("k")), "id\n1\n2\n", partition))
            val base = config(kind, Seq("id"), Seq(sf("id"), sf("k")), os = null)
            val withKey = base.copy(destination = base.destination.copy(database = Database(table = "t", keyFields = jl("k"), usePostgres = true)))
            val viaKey = Try {
                val cfg = withKey.copy(transformation =
                    ai.datris.model.Transformation(rowFunctions = new java.util.ArrayList[RowFunction](List(functionAt(kind, "k-some")).asJava))
                )
                val (data, evolved) = UploadLaneProbe.stage("id\n1\n2\n", cfg, new Status)
                val c = ctx(evolved, data)
                (kind match {
                    case Js => new Transformation(c, (_: String) => Some(resultScripts("k-some")))
                    case _ => new Transformation(c)
                }).process()
            }
            List("partition" -> viaPartition, "SQL key" -> viaKey).collect {
                case (label, r) if !r.failed.toOption.exists(e => String.valueOf(e.getMessage).contains("'k' is a key field or partition column")) =>
                    kind.label + " / " + label + ": " + r
            }
        }
    }

    test("round 2 finding 2: a key column supplied in every row loads; a key column the incoming header carries is not checked (parity with plain files)") {
        forEveryKind { kind =>
            val os = ObjectStore(prefixKey = "rowfn", fileFormat = "iceberg", writeMode = "merge", keyFields = jl("k"))
            val supplied = afterResultFunction(kind, "k-some", Seq("id"), Seq(sf("id"), sf("k")), "id\n2\n", os)
            val inHeader = afterResultFunction(kind, "drop", Seq("k", "id"), Seq(sf("id"), sf("k")), "k,id\n,1\n", os)
            expectStage(kind.label + " supplied", supplied, List("id", "k"), List("2,K2")) ++
                expectStage(kind.label + " in header", inHeader, List("id", "k"), List("1,"))
        }
    }

    test("round 2 finding 3: whitespace does not supply; a zero or false does; a column supplied in some rows is an explicit empty elsewhere") {
        forEveryKind { kind =>
            val dest = Seq(sf("id"), sf("w"), sf("z"), sf("f"), sf("d"), sf("never"))
            val out = afterResultFunction(kind, "mixed", Seq("id"), dest, "id\n1\n2\n")
            val problems = expectStage(kind.label, out, List("id", "z", "f", "d"), List("1,0,false,", "2,0,false,D"))
            val (columns, _) = sqlRecords(out)
            problems ++ (if (columns != List("id", "z", "f", "d")) List(kind.label + ": SQL column list " + columns) else Nil)
        }
    }

    test("round 2 finding 5: no rows: the header is left as it was") {
        forEveryKind { kind =>
            // Ingest refuses a file with no rows, so the stage gets an empty payload directly.
            val cfg = config(kind, Seq("a", "b"), Seq(sf("x"), sf("y")))
            val empty = PayloadStager.stageRows("plain", Nil, ",")
            val out = transformation(kind, ctx(cfg, Data(0L, List("a", "b"), null, empty, null))).process()
            if (out.data.header != List("a", "b") || out.data.rowCount != 0L) List(kind.label + ": header " + out.data.header + ", rows " + out.data.rowCount)
            else Nil
        }
    }

    test("round 2 finding 7: a _datris_ column the function returns is never kept by being supplied") {
        forEveryKind { kind =>
            val out = afterResultFunction(kind, "datris", Seq("id"), Seq(sf("id"), sf("_datris_run_id")), "id\n1\n")
            expectStage(kind.label, out, List("id"), List("1"))
        }
    }

    test("the one-column marker: set on a row function's one-column output only, and carried by the provenance stamp") {
        forEveryKind { kind =>
            val problems = ListBuffer[String]()
            val one = afterRowFunction(kind, config(kind, Seq("name", "id"), Seq(sf("name"), sf("created_at"))), "name,id\n,1\nbob,2\n")
            val two = afterRowFunction(kind, config(kind, Seq("id", "name"), Seq(sf("id"), sf("name"))), taggedCsv(Seq("id", "name"), 1))
            if (!one.data.staged.emptyRecordsAreRows) problems += kind.label + ": one-column output not marked"
            if (two.data.staged.emptyRecordsAreRows) problems += kind.label + ": two-column output marked"
            val stamped = ProvenanceStamper.stamp(one.copy(config = one.config.copy(provenance = ProvenanceConfig(stamp = true))), strict = false)
            if (stamped.data.staged eq one.data.staged) problems += kind.label + ": not stamped"
            else if (!stamped.data.staged.emptyRecordsAreRows) problems += kind.label + ": marker lost by the provenance stamp"
            problems.toList
        }
    }

    // ---- plain (no row function) inputs: every reader exactly as v1.64.0 ---------

    /** A plain run's staged payload: the upload lane's ingest read, no stage after it. */
    private def plain(source: Seq[String], dest: Seq[SchemaField], csv: String): JobContext = {
        val cfg = config(RestRow, source, dest, ObjectStore(prefixKey = "rowfn", fileFormat = "parquet")).copy(transformation = null)
        val (data, evolved) = UploadLaneProbe.stage(csv, cfg, new Status)
        ctx(evolved, data)
    }

    private def sqlServerRecords(c: JobContext): List[List[String]] =
        SqlServerLoader.csvFormat(c).parse(new java.io.StringReader(sqlBodyText(c))).getRecords.asScala.toList.map(_.asScala.toList)

    // plans/stories/csv-empty-cells-row-loss.md replaces the v1.64.0 pins (a)
    // and (b): a one-column payload (or a projection that keeps one column) is
    // no longer special to row functions; its empty values are rows everywhere.
    test(
        "csv-empty-cells (was plain pin (a)): one-column file with quoted empty values: every row reaches the object store, SQL body, SQL Server and Databricks"
    ) {
        inRun {
            val c = plain(Seq("name"), Seq(sf("name")), "name\nalice\n\"\"\nbob\n\"\"\n")
            assert(c.data.staged.emptyRecordsAreRows, "a one-column payload is marked")
            assert(c.data.rowCount == 4L && stagedRows(c) == List("alice", "", "bob", ""), c.data.rowCount + " " + stagedRows(c))
            assert(records(loaderFrame(c)).map(_("name")) == List("alice", null, "bob", null))
            assert(sqlBodyText(c) == "alice\n\nbob\n\n", sqlBodyText(c).replace("\n", "\\n"))
            assert(sqlServerRecords(c) == List(List("alice"), List(null), List("bob"), List(null)))
            assert(sqlBodyText(c, "\"\"") == "alice\n\"\"\nbob\n\"\"", sqlBodyText(c, "\"\"").replace("\n", "\\n"))
        }
    }

    test(
        "csv-empty-cells (was plain pin (b)): an empty value in the only column the destination keeps: every row reaches the SQL body, SQL Server and Databricks"
    ) {
        inRun {
            val c = plain(Seq("id", "name"), Seq(sf("name")), "id,name\n1,bob\n2,\n3,\n")
            assert(!c.data.staged.emptyRecordsAreRows, "a two-column payload is not marked")
            assert(sqlBodyText(c) == "bob\n\n\n", sqlBodyText(c).replace("\n", "\\n"))
            assert(sqlServerRecords(c) == List(List("bob"), List(null), List(null)))
            assert(sqlBodyText(c, "\"\"") == "bob\n\"\"\n\"\"", sqlBodyText(c, "\"\"").replace("\n", "\\n"))
        }
    }

    test("plain pin (c): SQL Server, a multi-column body with an empty record parses as on v1.64.0 (the empty record skipped)") {
        inRun {
            val cfg = config(RestRow, Seq("id", "v"), Seq(sf("id"), sf("v"))).copy(transformation = null)
            val staged = PayloadStager.stageRows("plain", List("1,a", "", "2,b"), ",")
            val c = ctx(cfg, Data(3L, List("id", "v"), null, staged, null))
            assert(sqlBodyText(c) == "1,a\n\n2,b")
            assert(sqlServerRecords(c) == List(List("1", "a"), List("2", "b")))
        }
    }

    test("the object store read copy of a one-column row function output is deleted once the rows are read") {
        forEveryKind { kind =>
            val out = afterRowFunction(kind, config(kind, Seq("name", "id"), Seq(sf("name"), sf("created_at"))), "name,id\n,1\nbob,2\n")
            val rows = records(loaderFrame(out)).size
            val dir = java.nio.file.Paths.get(out.data.staged.path).getParent
            val listing = Files.list(dir)
            val copies =
                try listing.iterator().asScala.count(_.getFileName.toString.contains("-nonblank-"))
                finally listing.close()
            (if (rows != 2) List(kind.label + ": " + rows + " rows") else Nil) ++ (if (copies != 0) List(kind.label + ": " + copies + " read copies left")
                                                                                   else Nil)
        }
    }

    // ---- review round 3 ---------------------------------------------------------

    /** The stage with `k-some` for `kind` under `destination` (any extra
      * destination config), source id, rows 1, 2, 3. */
    private def kSome(kind: Kind, destination: Destination => Destination): Try[JobContext] = Try {
        val base = config(kind, Seq("id"), Seq(sf("id"), sf("k")), os = null)
        val cfg = base.copy(
            destination = destination(base.destination),
            transformation = ai.datris.model.Transformation(rowFunctions = new java.util.ArrayList[RowFunction](List(functionAt(kind, "k-some")).asJava))
        )
        val (data, evolved) = UploadLaneProbe.stage("id\n1\n2\n3\n", cfg, new Status)
        val c = ctx(evolved, data)
        (kind match {
            case Js => new Transformation(c, (_: String) => Some(resultScripts("k-some")))
            case _ => new Transformation(c)
        }).process()
    }

    test("round 3 finding 1: a Kafka key only the function supplies, missing in some rows, does not fail the stage; rows carry it, empty where not supplied") {
        forEveryKind { kind =>
            kSome(kind, _.copy(kafka = Kafka("t", "k", null))) match {
                case scala.util.Success(out) => expectStage(kind.label, out, List("id", "k"), List("1,", "2,K2", "3,"))
                case other => List(kind.label + ": " + other)
            }
        }
    }

    test(
        "round 3 finding 2: object-store keyFields outside an Iceberg merge, and partitionBy on an Iceberg append, are not required of a function-only column"
    ) {
        forEveryKind { kind =>
            val cases = Seq(
                "parquet keyFields" -> ObjectStore(prefixKey = "rowfn", fileFormat = "parquet", keyFields = jl("k")),
                "iceberg append keyFields" -> ObjectStore(prefixKey = "rowfn", fileFormat = "iceberg", writeMode = "append", keyFields = jl("k")),
                "iceberg append partitionBy" -> ObjectStore(prefixKey = "rowfn", fileFormat = "iceberg", partitionBy = jl("k"))
            )
            cases.toList.flatMap { case (label, os) =>
                kSome(kind, _.copy(objectStore = os)) match {
                    case scala.util.Success(out) => expectStage(kind.label + " / " + label, out, List("id", "k"), List("1,", "2,K2", "3,"))
                    case other => List(kind.label + " / " + label + ": " + other)
                }
            }
        }
    }

    test(
        "round 3 finding 2: the stage requires what the object-store pre-flight requires (Iceberg merge keys; partitionBy on Parquet, ORC, and Iceberg with deleteBeforeWrite)"
    ) {
        forEveryKind { kind =>
            val cases = Seq(
                "iceberg merge keyFields" -> ObjectStore(prefixKey = "rowfn", fileFormat = "iceberg", writeMode = "merge", keyFields = jl("k")),
                "parquet partitionBy" -> ObjectStore(prefixKey = "rowfn", fileFormat = "parquet", partitionBy = jl("k")),
                "orc partitionBy ignore" -> ObjectStore(prefixKey = "rowfn", fileFormat = "orc", writeMode = "ignore", partitionBy = jl("k")),
                "iceberg deleteBeforeWrite partitionBy" -> ObjectStore(
                    prefixKey = "rowfn",
                    fileFormat = "iceberg",
                    partitionBy = jl("k"),
                    deleteBeforeWrite = true
                )
            )
            cases.toList.flatMap { case (label, os) =>
                kSome(kind, _.copy(objectStore = os)) match {
                    case scala.util.Failure(e: DatrisException) if e.getMessage.contains("'k' is a key field or partition column") => Nil
                    case other => List(kind.label + " / " + label + ": " + other)
                }
            }
        }
    }

    test("round 3 finding 3: one kept column holding whitespace values: every row loads on the object store (null) and reaches the SQL body") {
        forEveryKind { kind =>
            val problems = ListBuffer[String]()
            val os = ObjectStore(prefixKey = "rowfn", fileFormat = "parquet")
            val out = afterResultFunction(kind, "ws", Seq("name", "id"), Seq(sf("name"), sf("created_at")), "name,id\na,1\nb,2\nc,3\n", os)
            problems ++= expectStage(kind.label, out, List("name"), List(" ", "bob", " "))
            val loaded = records(writeAndReadBack(loaderFrame(out), "parquet")).map(_("name"))
            if (loaded.size != 3 || loaded.count(_ == "bob") != 1 || loaded.count(_ == null) != 2) problems += kind.label + ": object store " + loaded
            if (sqlBodyText(out) != " \nbob\n ") problems += kind.label + ": SQL body " + sqlBodyText(out)
            problems.toList
        }
    }

    test("round 3 finding 5: when the load fails, the object store read copy is deleted all the same") {
        forEveryKind { kind =>
            val out = afterRowFunction(kind, config(kind, Seq("name", "id"), Seq(sf("name"), sf("created_at"))), "name,id\n,1\nbob,2\n")
            def copies: Int = {
                val listing = Files.list(java.nio.file.Paths.get(out.data.staged.path).getParent)
                try listing.iterator().asScala.count(_.getFileName.toString.contains("-nonblank-"))
                finally listing.close()
            }
            var during = -1
            // The loader's process() runs its write inside deletingReadCopies;
            // here the write reads the staged file as the loader does, then fails.
            val failed = Try(SparkObjectStoreLoader.deletingReadCopies(out.data) {
                SparkObjectStoreLoader.stagedDataFrameFor(
                    spark,
                    out.data.staged.path,
                    destFieldsOf(out.config),
                    out.data.header,
                    ",",
                    out.data.staged.emptyRecordsAreRows
                )
                during = copies
                throw new DatrisException("write failed")
            })
            List(
                if (!failed.failed.toOption.exists(_.getMessage == "write failed")) Some(kind.label + ": " + failed) else None,
                if (during != 1) Some(kind.label + ": " + during + " read copies during the write") else None,
                if (copies != 0) Some(kind.label + ": " + copies + " read copies left after the failed load") else None
            ).flatten
        }
    }

    // ---- plans/stories/csv-empty-cells-row-loss.md, Part A: trailing empty cells ----

    private def threeColumns(kind: Kind, delimiter: String = null): PipelineConfig = {
        val cfg = config(kind, Seq("c1", "c2", "c3"), Seq(sf("c1"), sf("c2"), sf("c3")))
        if (delimiter == null) cfg
        else cfg.copy(source = cfg.source.copy(fileAttributes = FileAttributes(csvAttributes = CsvAttributes(delimiter = delimiter))))
    }

    test("csv-empty-cells: a,b, then d,e,f runs through every row function and stages 2 rows with the trailing value empty") {
        forEveryKind { kind =>
            val out = afterRowFunction(kind, threeColumns(kind), "c1,c2,c3\na,b,\nd,e,f\n")
            expectStage(kind.label, out, List("c1", "c2", "c3"), List("a,b,", "d,e,f"))
        }
    }

    test("csv-empty-cells: rows ending in one or more empty cells, and a row of all empty cells, run through every row function") {
        forEveryKind { kind =>
            val out = afterRowFunction(kind, threeColumns(kind), "c1,c2,c3\na,b,\na,,\n,,\nd,e,f\n")
            expectStage(kind.label, out, List("c1", "c2", "c3"), List("a,b,", "a,,", ",,", "d,e,f"))
        }
    }

    test("csv-empty-cells: with the | delimiter every row function receives and stages the real cells") {
        forEveryKind { kind =>
            val out = afterRowFunction(kind, threeColumns(kind, "|"), "c1|c2|c3\na|b|c\nd|e|\n")
            expectStage(kind.label, out, List("c1", "c2", "c3"), List("a|b|c", "d|e|"))
        }
    }
}
