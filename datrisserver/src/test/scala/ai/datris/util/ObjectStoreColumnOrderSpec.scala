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
import java.nio.file.{Files, Path, Paths}
import scala.collection.JavaConverters._
import scala.collection.mutable.ListBuffer

/** Object store: the column-order refusal says what is true, and is lifted
  * where columns are now matched by name
  * (plans/stories/object-store-column-order-refusal-text.md).
  *
  * Rulings: the refusal at ingest (`DataUtil.evolveSchema`, a new source
  * column the destination schema already declares, on a pipeline with an
  * object store) is lifted when the loader's by-name read is certain: the
  * source schema after evolution has no name twice (case-insensitively) and
  * every source column is in the merged destination schema, by the SAME rule
  * the loader uses (`SparkObjectStoreLoader.mapsByName`, shared), and the
  * pipeline has no row function (owner ruling 2026-11-29: row functions keep
  * the source-order header, a separate story). Otherwise it stays, with the text
  *   "Object store pipelines match columns by name only when every source
  *    column is a destination column and no name repeats. Here <reason>. Make
  *    the source and destination schemas list the same columns, or remove the
  *    repeated name."
  * A run that proceeds with the orders different gets the status line
  *   "Source and destination schemas list columns in a different order; values
  *    are matched by name."
  *
  * The ingest read is the upload lane's real one (`UploadLaneProbe.stage`,
  * i.e. `StreamNotifier.stageData` with the schema write off), and the load
  * read is the loader's (`SparkObjectStoreLoader.refuseNullFilledRequired`,
  * `stagedDataFrameFor`, and `projectToSchema` + `IcebergWriter.write` for
  * Iceberg), then written to a temp directory and read back.
  *
  * "proof:" tests run the same ingest on a twin of the pipeline without an
  * object store (for these fixtures the order refusal is the only step of the
  * ingest read that depends on the object store), so they show today, before
  * anything is lifted, where the by-name read places each value. */
class ObjectStoreColumnOrderSpec extends AnyFunSuite with BeforeAndAfterAll {

    private val root: Path = Files.createTempDirectory("os-column-order-spec")
    private val TOKEN = "os-column-order"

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
        multiTenant = false,
        tempDir = root.toString
    )

    private var spark: SparkSession = _
    private var server: HttpServer = _
    private val gson = new Gson

    /** REST row function endpoint: echoes each row back unchanged. */
    private val echoRow = new HttpHandler {
        override def handle(exchange: HttpExchange): Unit = {
            val body = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
            val req = JsonParser.parseString(body).getAsJsonObject
            val resp = new com.google.gson.JsonObject
            resp.addProperty("status", "success")
            resp.add("row", req.getAsJsonObject("row"))
            val bytes = gson.toJson(resp).getBytes(StandardCharsets.UTF_8)
            exchange.getResponseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.length.toLong)
            exchange.getResponseBody.write(bytes)
            exchange.close()
        }
    }

    private def rowFnUrl: String = "http://127.0.0.1:" + server.getAddress.getPort + "/rowfn"

    override def beforeAll(): Unit = {
        TenantContext.set(env)
        spark = SparkSession.builder()
            .master("local[1]")
            .appName("ObjectStoreColumnOrderSpec")
            .config("spark.ui.enabled", "false")
            .config("spark.sql.shuffle.partitions", "1")
            .config("spark.sql.extensions", "org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions")
            .config("spark.sql.catalog.datris", "org.apache.iceberg.spark.SparkCatalog")
            .config("spark.sql.catalog.datris.type", "hadoop")
            .config("spark.sql.catalog.datris.warehouse", root.resolve("warehouse").toUri.toString)
            .getOrCreate()
        // Loopback is blocked by SsrfGuard by default; the row function here is local.
        System.setProperty("datris.allowPrivateEgress", "true")
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rowfn", echoRow)
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool())
        server.start()
    }

    override def afterAll(): Unit = {
        if (server != null) server.stop(0)
        System.clearProperty("datris.allowPrivateEgress")
        if (spark != null) spark.stop()
        TenantContext.clear()
    }

    // ---- texts ---------------------------------------------------------------

    private val NewLead =
        "Object store pipelines match columns by name only when every source column is a destination column and no name repeats. Here "
    private val NewTail = ". Make the source and destination schemas list the same columns, or remove the repeated name."
    private val OrderLine = "Source and destination schemas list columns in a different order; values are matched by name."
    private val OldPhrase = "map columns by position"

    /** The `<reason>` of the new refusal, failing the test when `m` is not that refusal. */
    private def newRefusalReason(m: String): String = {
        assert(!m.contains(OldPhrase), "the old text is still used: " + m)
        val start = m.indexOf(NewLead)
        assert(start >= 0, "not the new refusal text: " + m)
        val end = m.indexOf(NewTail, start + NewLead.length)
        assert(end > start, "the new refusal must end with the advice sentence: " + m)
        m.substring(start + NewLead.length, end)
    }

    // ---- fixtures ------------------------------------------------------------

    private class Status extends StatusUtil {
        val events: ListBuffer[(String, String)] = ListBuffer[(String, String)]()
        override def overrideProcessName(processName: String): Unit = ()
        override def info(state: String, description: String): Unit = events += (("info", description))
        override def warn(state: String, description: String): Unit = events += (("warn", description))
        override def error(state: String, description: String): Unit = events += (("error", description))
        def lines: List[String] = events.map(_._2).toList
    }

    private def sf(n: String, t: String = "string"): SchemaField = SchemaField(n, t)
    private def jfields(fs: Seq[SchemaField]): java.util.List[SchemaField] = new java.util.ArrayList[SchemaField](fs.asJava)
    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](java.util.Arrays.asList(xs: _*))

    private def config(
        source: Seq[String],
        dest: Seq[SchemaField],
        os: ObjectStore = ObjectStore(prefixKey = "os_cols", fileFormat = "parquet"),
        name: String = "os_cols"
    ): PipelineConfig =
        PipelineConfig(
            name = name,
            source =
                Source(schemaProperties = SchemaProperties("db", jfields(source.map(sf(_)))), fileAttributes = FileAttributes(csvAttributes = CsvAttributes())),
            destination = Destination(schemaProperties = SchemaProperties("db", jfields(dest)), objectStore = os)
        )

    private def withoutObjectStore(cfg: PipelineConfig): PipelineConfig = cfg.copy(destination = cfg.destination.copy(objectStore = null))

    private def withObjectStore(cfg: PipelineConfig, os: ObjectStore): PipelineConfig = cfg.copy(destination = cfg.destination.copy(objectStore = os))

    private def destFieldsOf(cfg: PipelineConfig): List[SchemaField] = cfg.destination.schemaProperties.fields.asScala.toList

    /** Run `body` under one staging token; the run's staged files go afterwards. */
    private def inRun[T](body: => T): T = {
        val token = TOKEN + "-" + java.util.UUID.randomUUID().toString
        try StagingArea.withToken(token)(body)
        finally StagingArea.delete(token)
    }

    /** The upload lane's ingest read: Left when it refuses the file. */
    private def ingest(csv: String, cfg: PipelineConfig, status: StatusUtil = new Status): Either[DatrisException, (Data, PipelineConfig)] =
        try Right(UploadLaneProbe.stage(csv, cfg, status))
        catch { case e: DatrisException => Left(e) }

    private def ingested(csv: String, cfg: PipelineConfig): (Data, PipelineConfig) =
        ingest(csv, cfg) match {
            case Right(r) => r
            case Left(e) => fail("the ingest read refused the file: " + e.getMessage)
        }

    private def ctx(cfg: PipelineConfig, data: Data, status: StatusUtil = new Status): JobContext =
        JobContext(
            pipelineToken = TOKEN,
            metadata = PipelineMetadata(cfg.name, "rows.csv", "/tmp/rows.csv", "pub-1", bulkUpload = false),
            data = data,
            config = cfg,
            pipelineProperties = null,
            state = null,
            thread = null,
            statusUtil = status
        )

    /** The loader's read of `data` under `cfg` (its guard, then
      * `stagedDataFrameFor`), materialised before the staged file goes. */
    private def loaderFrame(cfg: PipelineConfig, data: Data): DataFrame = {
        val fields = destFieldsOf(cfg)
        SparkObjectStoreLoader.refuseNullFilledRequired(cfg, fields, data.header, data.rowCount)
        val df = SparkObjectStoreLoader.stagedDataFrameFor(spark, data.staged.path, fields, data.header, ",")
        spark.createDataFrame(java.util.Arrays.asList(df.collect(): _*), df.schema)
    }

    private def writeAndReadBack(df: DataFrame, fmt: String): DataFrame = {
        val out = Files.createTempDirectory(root, "out-" + fmt).resolve("t").toUri.toString
        df.write.mode("append").format(fmt).save(out)
        spark.read.format(fmt).load(out)
    }

    private def date(s: String): java.sql.Date = java.sql.Date.valueOf(s)

    private def rowsOf(df: DataFrame): List[List[Any]] =
        df.collect().toList.map(r =>
            r.toSeq.toList.map {
                case d: java.math.BigDecimal => d.stripTrailingZeros().toPlainString
                case v => v
            }
        )

    // The story's fixture: destination id int, admit_date date, name string;
    // source schema id, name; a file id,name,admit_date. A positional read of
    // the file would put a name into admit_date (date) and fail the cast.
    private val admitDest = Seq(sf("id", "int"), sf("admit_date", "date"), sf("name"))
    private val admitCsv = "id,name,admit_date\n1,alice,2024-01-02\n2,bob,2024-03-04\n"
    private val admitRows = List(List(1, date("2024-01-02"), "alice"), List(2, date("2024-03-04"), "bob"))

    // ==========================================================================
    // Acceptance 1: parquet and orc
    // ==========================================================================

    test("Acceptance 1: a declared destination column that arrives in a different position loads under its own name, for parquet and orc") {
        for (fmt <- Seq("parquet", "orc")) inRun {
            val cfg = config(Seq("id", "name"), admitDest, ObjectStore(prefixKey = "os_cols", fileFormat = fmt))
            val (data, evolved) = ingested(admitCsv, cfg)
            assert(destFieldsOf(evolved).map(f => f.name -> f.`type`) == List("id" -> "int", "admit_date" -> "date", "name" -> "string"), fmt)
            assert(evolved.source.schemaProperties.fields.asScala.map(_.name).toList == List("id", "name", "admit_date"), fmt)
            val back = writeAndReadBack(loaderFrame(evolved, data), fmt)
            assert(back.columns.toSeq == Seq("id", "admit_date", "name"), fmt)
            assert(rowsOf(back).sortBy(_.head.asInstanceOf[Int]) == admitRows, fmt)
        }
    }

    test("Acceptance 1: a declared column arriving while the destination also declares a column the file lacks loads, the lacking one null") {
        // On v1.63.0 this is refused by the second check ("same columns in the
        // same order"); the by-name read fills discharge_date with null.
        for (fmt <- Seq("parquet", "orc")) inRun {
            val dest = admitDest :+ sf("discharge_date", "date")
            val cfg = config(Seq("id", "name"), dest, ObjectStore(prefixKey = "os_cols", fileFormat = fmt))
            val (data, evolved) = ingested(admitCsv, cfg)
            val back = writeAndReadBack(loaderFrame(evolved, data), fmt)
            assert(back.columns.toSeq == Seq("id", "admit_date", "name", "discharge_date"), fmt)
            assert(rowsOf(back).sortBy(_.head.asInstanceOf[Int]) == admitRows.map(_ :+ null), fmt)
        }
    }

    // ==========================================================================
    // Acceptance 2: Iceberg merge
    // ==========================================================================

    /** The Iceberg write the loader makes: projectToSchema to the destination
      * schema, then IcebergWriter.write with the null-filled columns. */
    private def icebergLoad(cfg: PipelineConfig, data: Data, location: String, mode: String): DataFrame = {
        val fields = destFieldsOf(cfg)
        val schema = SparkObjectStoreLoader.buildSchema(fields)
        val projected = SparkObjectStoreLoader.projectToSchema(loaderFrame(cfg, data), schema)
        assert(projected.columns.toSeq == fields.map(_.name), "the frame reaches the writer in destination order: " + projected.columns.toSeq)
        val nullFilled = if (data.rowCount > 0) SparkObjectStoreLoader.nullFilledColumns(fields, data.header) else Nil
        IcebergWriter.write(projected, location, mode, Nil, Seq("id"), schema, new Status, cfg.name, None, nullFilled)
        projected
    }

    private def readIceberg(location: String): List[List[Any]] =
        rowsOf(spark.read.format("iceberg").load(location)).sortBy(_.head.asInstanceOf[Int])

    test("Acceptance 2: the same for an Iceberg merge: the frame reaches the writer in destination order") {
        val location = root.resolve("iceberg-acceptance-2").toUri.toString.stripSuffix("/")
        val merge = ObjectStore(prefixKey = "os_cols", fileFormat = "iceberg", writeMode = "merge", keyFields = jl("id"))
        // An earlier file without admit_date: loads with admit_date null.
        val (_, afterFirst) = inRun {
            val cfg = config(Seq("id", "name"), admitDest, merge)
            val (data, evolved) = ingested("id,name\n1,alice\n2,bob\n", cfg)
            icebergLoad(evolved, data, location, "append")
            (data, evolved)
        }
        // admit_date arrives, after name: refused on v1.63.0; merged now.
        inRun {
            val (data, evolved) = ingested("id,name,admit_date\n2,bobby,2024-03-05\n3,carol,2024-05-06\n", afterFirst)
            icebergLoad(evolved, data, location, "merge")
        }
        assert(
            readIceberg(location) == List(
                List(1, null, "alice"),
                List(2, date("2024-03-05"), "bobby"),
                List(3, date("2024-05-06"), "carol")
            )
        )
    }

    // ==========================================================================
    // Acceptance 3 and the conservative side: the refusal stays, new text
    // ==========================================================================

    test("Acceptance 3: a source schema that repeats a name is still refused, with the new text") {
        // The stored source schema lists `name` twice (case differs). The loader
        // reads such a header by position, so the order mismatch would misplace
        // values: the refusal must stay, naming the repeated name.
        Seq(Seq("id", "name", "NAME"), Seq("id", "Name", "name")).foreach { source =>
            val persisted = ListBuffer[PipelineConfig]()
            val cfg = config(source, admitDest.map(f => sf(f.name)))
            val e = intercept[DatrisException](DataUtil.evolveSchema(List("id", "name", "admit_date"), cfg, new Status, c => persisted += c))
            val reason = newRefusalReason(e.getMessage)
            assert(reason.toLowerCase.contains("name"), "the reason names the repeated name: " + e.getMessage)
            assert(persisted.isEmpty, "a refused file stores nothing: " + persisted)
        }
    }

    test("e2e FAIL 1: a file whose header repeats a name is refused at ingest as on v1.63.0, naming the header, and nothing is stored") {
        // Fresh pipeline: source id,name; destination id int, admit_date date,
        // name string (parquet). The file's header is id,name,admit_date,NAME
        // (or name twice). The evolved source schema has no repeat (NAME folds
        // into name), but the rows' header does, so the loader reads by position
        // and the run failed at load after the schema had been stored.
        // v1.63.0 refused the file at ingest (the order check).
        Seq(Seq("id", "name", "admit_date", "NAME"), Seq("id", "name", "admit_date", "name")).foreach { header =>
            // evolveSchema sees the header as the ingest read gives it (lower-cased).
            val persisted = ListBuffer[PipelineConfig]()
            val su = new Status
            val cfg = config(Seq("id", "name"), admitDest)
            val e = intercept[DatrisException](DataUtil.evolveSchema(header.map(_.toLowerCase).toList, cfg, su, c => persisted += c))
            val reason = newRefusalReason(e.getMessage)
            assert(reason.contains("header"), "the reason names the file's header: " + e.getMessage)
            assert(reason.contains("'name'"), "the reason names the repeated name: " + e.getMessage)
            assert(persisted.isEmpty, "a refused file stores nothing: " + persisted)
            assert(su.lines.isEmpty, "nothing is reported before the refusal: " + su.lines)

            // And on the upload lane's real ingest read.
            inRun {
                val lane = new Status
                ingest(taggedCsv(header, 2), cfg, lane) match {
                    case Left(err) => assert(newRefusalReason(err.getMessage).contains("header"), err.getMessage)
                    case Right((data, _)) => fail(header + ": loaded, header " + data.header + "; status " + lane.lines)
                }
                assert(!lane.lines.exists(_.startsWith("Schema evolution")), lane.lines)
            }
        }
    }

    test("pin (v1.63.0): a header that repeats a name with the schemas' orders agreeing is not refused at ingest") {
        // v1.63.0 let this file through ingest (and evolved the schema) as well;
        // this story does not change that path.
        val cfg = config(Seq("id", "name"), Seq(sf("id", "int"), sf("name"), sf("admit_date", "date")))
        val persisted = ListBuffer[PipelineConfig]()
        DataUtil.evolveSchema(List("id", "name", "admit_date", "name"), cfg, new Status, c => persisted += c)
        assert(persisted.size == 1)
    }

    test("conservative: a source column the destination schema lacks is still refused when a declared column arrives out of order, naming it") {
        // source id, note; destination id, admit_date (no note). The rows'
        // header (id, note, admit_date) names a column the destination lacks,
        // so the loader reads by position: admit_date would get the note.
        val persisted = ListBuffer[PipelineConfig]()
        val cfg = config(Seq("id", "note"), Seq(sf("id"), sf("admit_date")))
        val e = intercept[DatrisException](DataUtil.evolveSchema(List("id", "note", "admit_date"), cfg, new Status, c => persisted += c))
        val reason = newRefusalReason(e.getMessage)
        assert(reason.contains("note"), "the reason names the source column the destination lacks: " + e.getMessage)
        assert(!reason.toLowerCase.contains("repeat"), "the reason names the actual cause, not a repeated name: " + e.getMessage)
        assert(persisted.isEmpty)
    }

    /** Tagged string values: the value of column c in row i is "c#i", so any
      * value under another column's name is visible. */
    private def taggedCsv(header: Seq[String], rows: Int): String =
        (header.mkString(",") +: (1 to rows).map(i => header.map(h => h.trim.toLowerCase + "#" + i).mkString(","))).mkString("\n") + "\n"

    test("every ingest outcome is the new refusal or a load with every value under its own name (one by-name rule for ingest and loader)") {
        case class Case(label: String, source: Seq[String], dest: Seq[String], fileHeader: Seq[String], mustLoad: Option[Boolean])
        val cases = Seq(
            Case(
                "declared column after the shared ones, out of order",
                Seq("id", "name"),
                Seq("id", "admit_date", "name"),
                Seq("id", "name", "admit_date"),
                Some(true)
            ),
            Case(
                "declared columns swapped",
                Seq("id", "name"),
                Seq("id", "name", "admit_date", "discharge_date"),
                Seq("id", "name", "discharge_date", "admit_date"),
                Some(true)
            ),
            Case("source schema out of order", Seq("name", "id"), Seq("id", "name", "admit_date"), Seq("id", "name", "admit_date"), Some(true)),
            Case("destination declares one more column", Seq("id"), Seq("id", "admit_date", "extra"), Seq("id", "admit_date"), Some(true)),
            Case("destination names in another case", Seq("id", "name"), Seq("ID", "Admit_Date", "NAME"), Seq("id", "name", "admit_date"), Some(true)),
            Case(
                "a source column missing from the file",
                Seq("id", "name", "note"),
                Seq("id", "admit_date", "name", "note"),
                Seq("id", "name", "admit_date"),
                Some(true)
            ),
            Case("orders agree (v1.63.0 loads)", Seq("id", "name"), Seq("id", "name", "admit_date"), Seq("id", "name", "admit_date"), Some(true)),
            Case("source column the destination lacks", Seq("id", "note"), Seq("id", "admit_date"), Seq("id", "note", "admit_date"), Some(false)),
            Case("source schema repeats a name", Seq("id", "name", "NAME"), Seq("id", "admit_date", "name"), Seq("id", "name", "admit_date"), Some(false)),
            // Docker e2e FAIL 1: the source schema has no repeat (NAME folds into
            // name), but the run's header does; the loader reads it by position.
            Case(
                "the file's header repeats a name in another case",
                Seq("id", "name"),
                Seq("id", "admit_date", "name"),
                Seq("id", "name", "admit_date", "NAME"),
                Some(false)
            ),
            Case(
                "the file's header repeats a name",
                Seq("id", "name"),
                Seq("id", "admit_date", "name"),
                Seq("id", "name", "admit_date", "name"),
                Some(false)
            ),
            // The ingest compares names trimmed; the loader does not. The ingest
            // rule is the loader's (untrimmed), so this is refused at ingest or
            // loads with every value in place; it must never misplace a value.
            Case("stored source name with a trailing space", Seq("id", "name "), Seq("id", "admit_date", "name"), Seq("id", "name ", "admit_date"), None)
        )
        val problems = ListBuffer[String]()
        cases.foreach { c =>
            inRun {
                val cfg = config(c.source, c.dest.map(sf(_)))
                ingest(taggedCsv(c.fileHeader, 2), cfg) match {
                    case Left(e) =>
                        if (c.mustLoad.contains(true)) problems += c.label + ": refused, must load: " + e.getMessage
                        else if (e.getMessage.contains(OldPhrase) || !e.getMessage.contains(NewLead))
                            problems += c.label + ": refused without the new text: " + e.getMessage
                    case Right((data, evolved)) =>
                        if (c.mustLoad.contains(false)) problems += c.label + ": loaded, must be refused"
                        val df = scala.util.Try(loaderFrame(evolved, data))
                        df.failed.foreach(t => problems += c.label + ": the load failed: " + t.getMessage)
                        df.foreach { frame =>
                            val fileKeys = c.fileHeader.map(_.trim.toLowerCase).toSet
                            frame.collect().zipWithIndex.foreach { case (row, _) =>
                                val i = row.toSeq.collectFirst { case s: String if s.contains("#") => s.substring(s.indexOf('#') + 1) }.getOrElse("?")
                                frame.columns.foreach { col =>
                                    val key = col.trim.toLowerCase
                                    val expected = if (fileKeys.contains(key)) key + "#" + i else null
                                    val actual = row.getAs[String](col)
                                    if (actual != expected) problems += c.label + ": column " + col + " holds " + actual + ", expected " + expected
                                }
                            }
                        }
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    /** The row function kinds a config can express (Transformation.runRowFunctions:
      * `javascript`, `restEndpoint` in row and batch mode). They are never run here:
      * the refusal comes at ingest, before any row function. */
    private val rowFunctionKinds: Seq[(String, RowFunction)] = Seq(
        "restEndpoint row" -> RowFunction("restEndpoint", jl("http://127.0.0.1:9/rowfn", "row")),
        "restEndpoint batch" -> RowFunction("restEndpoint", jl("http://127.0.0.1:9/rowfn", "batch", "30000", "", "", "2")),
        "restEndpoint batch, one call" -> RowFunction("restEndpoint", jl("http://127.0.0.1:9/rowfn", "batch")),
        "javascript" -> RowFunction("javascript", jl("s3://test-config/javascript/fn.js"))
    )

    private def withRowFunctions(cfg: PipelineConfig, fns: RowFunction*): PipelineConfig =
        cfg.copy(transformation = ai.datris.model.Transformation(rowFunctions = new java.util.ArrayList[RowFunction](fns.asJava)))

    test("a row function pipeline: a declared column out of order is still refused, with the by-name text and a reason that names the row function") {
        // Row functions write each row in the destination schema's order and keep
        // the source-order header (a separate story), so values cannot be matched
        // by name: the refusal stays for these pipelines, before any write.
        val cases = Seq(
            ("orders differ", Seq(sf("id"), sf("admit_date"), sf("name"))),
            ("column lists differ (one more destination column)", Seq(sf("id"), sf("name"), sf("admit_date"), sf("discharge_date")))
        )
        val problems = ListBuffer[String]()
        for ((kind, fn) <- rowFunctionKinds; (label, dest) <- cases) {
            val persisted = ListBuffer[PipelineConfig]()
            val cfg = withRowFunctions(config(Seq("id", "name"), dest), fn)
            scala.util.Try(DataUtil.evolveSchema(List("id", "name", "admit_date"), cfg, new Status, c => persisted += c)) match {
                case scala.util.Failure(e: DatrisException) =>
                    val m = e.getMessage
                    if (m.contains(OldPhrase) || !m.contains(NewLead) || !m.contains(NewTail))
                        problems += kind + " / " + label + ": not the by-name text: " + m
                    else {
                        val reason = m.substring(m.indexOf(NewLead) + NewLead.length, m.indexOf(NewTail))
                        if (!reason.toLowerCase.contains("row function")) problems += kind + " / " + label + ": the reason does not name the row function: " + m
                    }
                case other => problems += kind + " / " + label + ": not refused: " + other
            }
            if (persisted.nonEmpty) problems += kind + " / " + label + ": stored a schema before refusing"
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("pin (v1.63.0): a row function pipeline whose file met neither refusal is not newly refused") {
        // The row-function condition only narrows "certain" inside the existing
        // declared-column check; it adds no refusal elsewhere.
        val problems = ListBuffer[String]()
        for ((kind, fn) <- rowFunctionKinds) {
            val cases = Seq(
                // no new column at all, source order differs from the destination
                ("no new column", config(Seq("name", "id"), Seq(sf("id"), sf("name"))), List("name", "id")),
                // a declared column arriving, both schemas list the same columns in the same order
                (
                    "declared column in the destination's order",
                    config(Seq("id", "name"), Seq(sf("id"), sf("name"), sf("admit_date"))),
                    List("id", "name", "admit_date")
                ),
                // a new column the destination does not declare (appended to both)
                ("new undeclared column", config(Seq("name", "id"), Seq(sf("id"), sf("name"))), List("name", "id", "note"))
            )
            cases.foreach { case (label, base, columns) =>
                val su = new Status
                scala.util.Try(DataUtil.evolveSchema(columns, withRowFunctions(base, fn), su, _ => ())).failed
                    .foreach(e => problems += kind + " / " + label + ": refused: " + e.getMessage)
                if (su.lines.exists(_.contains("values are matched by name"))) problems += kind + " / " + label + ": matched-by-name line: " + su.lines
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("a row function list Transformation runs nothing from (empty, or only unknown function types) does not keep the refusal") {
        // Transformation.runRowFunctions only rewrites rows for `javascript` and
        // `restEndpoint` (case-insensitive); an empty list or an unknown type
        // leaves the rows and header as ingest wrote them, so the by-name read
        // is certain and the declared column loads.
        Seq(Seq.empty[RowFunction], Seq(RowFunction("python", jl("x")))).foreach { fns =>
            val su = new Status
            val cfg = withRowFunctions(config(Seq("id", "name"), admitDest), fns: _*)
            DataUtil.evolveSchema(List("id", "name", "admit_date"), cfg, su, _ => ())
            assert(su.lines.count(_ == OrderLine) == 1, fns + ": " + su.lines)
        }
    }

    // ---- review round 1: a preprocessor or an AI transformation keeps the refusal ----
    //  Lead ruling: the refusal is lifted only for an object-store pipeline with
    //  none of: a row function (Transformation.rowFunctionsRewriteRows), a REST
    //  preprocessor (JobRunner runs one when `config.preprocessor != null`), an
    //  AI/CodeGen transformation (Transformation.process runs one when
    //  `PipelineScripts.instructionOf(config, PipelineScripts.Transformation)`
    //  is defined). Each can change the rows' header after ingest.

    private def withPreprocessor(cfg: PipelineConfig, pre: RestEndpoint = RestEndpoint("http://127.0.0.1:9/pre")): PipelineConfig =
        cfg.copy(preprocessor = pre)

    private def withAiTransformation(cfg: PipelineConfig, instruction: String = "Upper-case the name column"): PipelineConfig =
        cfg.copy(transformation = ai.datris.model.Transformation(aiTransformation = AITransformation(instruction)))

    /** Problems when `cfg` is not refused before any write with the by-name
      * text and a reason containing `word`. */
    private def keptRefusalProblems(label: String, cfg: PipelineConfig, columns: List[String], word: String): List[String] = {
        val persisted = ListBuffer[PipelineConfig]()
        val problems = ListBuffer[String]()
        scala.util.Try(DataUtil.evolveSchema(columns, cfg, new Status, c => persisted += c)) match {
            case scala.util.Failure(e: DatrisException) =>
                val m = e.getMessage
                if (m.contains(OldPhrase) || !m.contains(NewLead) || !m.contains(NewTail)) problems += label + ": not the by-name text: " + m
                else {
                    val reason = m.substring(m.indexOf(NewLead) + NewLead.length, m.indexOf(NewTail))
                    if (!reason.toLowerCase.contains(word)) problems += label + ": the reason does not name the " + word + ": " + m
                }
            case other => problems += label + ": not refused: " + other
        }
        if (persisted.nonEmpty) problems += label + ": stored a schema before refusing"
        problems.toList
    }

    /** The three files that met neither v1.63.0 refusal, as in the row function pin. */
    private def notNewlyRefusedProblems(label: String, has: PipelineConfig => PipelineConfig): List[String] = {
        val problems = ListBuffer[String]()
        Seq(
            ("no new column", config(Seq("name", "id"), Seq(sf("id"), sf("name"))), List("name", "id")),
            (
                "declared column in the destination's order",
                config(Seq("id", "name"), Seq(sf("id"), sf("name"), sf("admit_date"))),
                List("id", "name", "admit_date")
            ),
            ("new undeclared column", config(Seq("name", "id"), Seq(sf("id"), sf("name"))), List("name", "id", "note"))
        ).foreach { case (file, base, columns) =>
            val su = new Status
            scala.util.Try(DataUtil.evolveSchema(columns, has(base), su, _ => ())).failed.foreach(e =>
                problems += label + " / " + file + ": refused: " + e.getMessage
            )
            if (su.lines.exists(_.contains("values are matched by name"))) problems += label + " / " + file + ": matched-by-name line: " + su.lines
        }
        problems.toList
    }

    private val keptCases = Seq(
        ("orders differ", Seq(sf("id"), sf("admit_date"), sf("name"))),
        ("column lists differ (one more destination column)", Seq(sf("id"), sf("name"), sf("admit_date"), sf("discharge_date")))
    )

    test("a preprocessor pipeline: a declared column out of order is still refused, with the by-name text and a reason that names the preprocessor") {
        val problems = ListBuffer[String]()
        // A REST preprocessor runs whatever the endpoint config holds (JobRunner
        // checks only that it is set), including a null endpoint.
        for (
            (pre, preLabel) <- Seq(
                RestEndpoint("http://127.0.0.1:9/pre") -> "sync",
                RestEndpoint("http://127.0.0.1:9/pre", async = true, batchSize = 2) -> "async batched",
                RestEndpoint(null) -> "null endpoint"
            ); (label, dest) <- keptCases
        )
            problems ++= keptRefusalProblems(
                preLabel + " / " + label,
                withPreprocessor(config(Seq("id", "name"), dest), pre),
                List("id", "name", "admit_date"),
                "preprocessor"
            )
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("review scenario 1: a preprocessor that renames name to full_name is refused at ingest, not loaded with admit_date holding the name") {
        // source id,name; destination id, admit_date, name; the preprocessor would
        // return the header id,full_name,admit_date. On HEAD 6cb5d32d the ingest
        // lifted the refusal and the loader read by position: admit_date='alice'.
        val cfg = withPreprocessor(config(Seq("id", "name"), Seq(sf("id"), sf("admit_date"), sf("name"))))
        inRun {
            val su = new Status
            ingest("id,name,admit_date\n1,alice,2024-01-02\n", cfg, su) match {
                case Left(e) => assert(newRefusalReason(e.getMessage).toLowerCase.contains("preprocessor"), e.getMessage)
                case Right((data, _)) => fail("loaded, header " + data.header + "; status " + su.lines)
            }
            assert(!su.lines.contains(OrderLine), su.lines)
        }
    }

    test("pin (v1.63.0): a preprocessor pipeline whose file met neither refusal is not newly refused") {
        val problems = notNewlyRefusedProblems("preprocessor", c => withPreprocessor(c))
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("an AI transformation pipeline: a declared column out of order is still refused, with the by-name text and a reason that names the transformation") {
        val problems = ListBuffer[String]()
        for ((label, dest) <- keptCases)
            problems ++= keptRefusalProblems(label, withAiTransformation(config(Seq("id", "name"), dest)), List("id", "name", "admit_date"), "transformation")
        // with a row function as well: both are named
        val both = withAiTransformation(config(Seq("id", "name"), admitDest)).copy(transformation =
            ai.datris.model.Transformation(
                rowFunctions = new java.util.ArrayList[RowFunction](java.util.Arrays.asList(rowFunctionKinds.head._2)),
                aiTransformation = AITransformation("Upper-case the name column")
            )
        )
        problems ++= keptRefusalProblems("row function and AI transformation", both, List("id", "name", "admit_date"), "transformation")
        problems ++= keptRefusalProblems("row function and AI transformation", both, List("id", "name", "admit_date"), "row function")
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("review scenario 2: an AI transformation that could repeat name is refused at ingest, not loaded by position") {
        // source id,name; destination id, admit_date, name, notes; the script
        // would emit id,name,admit_date,NAME (a repeat reconcile does not
        // create), so the loader reads by position. On HEAD 6cb5d32d the ingest
        // lifted the refusal: admit_date='alice', name='2024-01-02', notes='ALICE'.
        val cfg = withAiTransformation(config(Seq("id", "name"), Seq(sf("id"), sf("admit_date"), sf("name"), sf("notes"))))
        inRun {
            ingest("id,name,admit_date\n1,alice,2024-01-02\n", cfg) match {
                case Left(e) => assert(newRefusalReason(e.getMessage).toLowerCase.contains("transformation"), e.getMessage)
                case Right((data, _)) => fail("loaded, header " + data.header)
            }
        }
    }

    test("pin (v1.63.0): an AI transformation pipeline whose file met neither refusal is not newly refused") {
        val problems = notNewlyRefusedProblems("AI transformation", c => withAiTransformation(c))
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("the predicate agrees with the AI transformation stage: refused exactly when Transformation.process runs the AI step") {
        // The stage runs the AI step when transformation.aiTransformation has a
        // non-blank instruction (PipelineScripts.instructionOf); it says so
        // first with "AI Transformation instruction: " before reading any data.
        def stageRuns(cfg: PipelineConfig): Boolean = {
            val su = new Status
            val c = JobContext(
                pipelineToken = TOKEN,
                metadata = PipelineMetadata(cfg.name, "rows.csv", "/tmp/rows.csv", "pub-1", bulkUpload = false),
                data = null,
                config = cfg,
                pipelineProperties = null,
                state = null,
                thread = null,
                statusUtil = su
            )
            scala.util.Try(new ai.datris.util.Transformation(c).process())
            su.lines.exists(_.startsWith("AI Transformation instruction: "))
        }
        val base = config(Seq("id", "name"), admitDest)
        val variants = Seq(
            "instruction" -> withAiTransformation(base),
            "blank instruction" -> withAiTransformation(base, "   "),
            "empty instruction" -> withAiTransformation(base, ""),
            "null instruction" -> withAiTransformation(base, null),
            "no aiTransformation (deduplicate only)" -> base.copy(transformation = ai.datris.model.Transformation(deduplicate = false))
        )
        val problems = ListBuffer[String]()
        variants.foreach { case (label, cfg) =>
            val runs = stageRuns(cfg)
            val refused = scala.util.Try(DataUtil.evolveSchema(List("id", "name", "admit_date"), cfg, new Status, _ => ())).isFailure
            if (runs != refused)
                problems += label + ": the stage " + (if (runs) "runs" else "skips") + " the AI step, the ingest " + (if (refused) "refuses" else "lifts")
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("the refusal shows stored column names the way IngestColumnNames.display does: no raw newline, bounded length") {
        val newline = "bad\nname"
        val long = "x" * 5000
        val plain = config(Seq("id", newline, long), Seq(sf("id"), sf("admit_date")))
        val withRowFunction =
            withRowFunctions(config(Seq("id", newline, long), Seq(sf("id"), sf("admit_date"), sf(newline), sf(long))), rowFunctionKinds.head._2)
        val problems = ListBuffer[String]()
        Seq("source columns not in the destination" -> plain, "row function, schema lists in the message" -> withRowFunction).foreach { case (label, cfg) =>
            scala.util.Try(DataUtil.evolveSchema(List("id", newline, long, "admit_date"), cfg, new Status, _ => ())) match {
                case scala.util.Failure(e: DatrisException) =>
                    val m = e.getMessage
                    if (m.contains("\n")) problems += label + ": raw newline in the message"
                    if (m.contains(long)) problems += label + ": the 5,000-character name appears in full"
                    if (m.length > 2000) problems += label + ": message is " + m.length + " characters"
                    if (!m.contains(IngestColumnNames.display(newline)))
                        problems += label + ": no " + IngestColumnNames.display(newline) + " in: " + m.take(300)
                    if (!m.contains(IngestColumnNames.display(long))) problems += label + ": the long name is not shown as display() cuts it"
                case other => problems += label + ": not refused: " + other
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    // ==========================================================================
    // Acceptance 4: the matched-by-name status line
    // ==========================================================================

    test("Acceptance 4: the run's status has the matched-by-name line when the orders differ, and not when they agree") {
        val differ = new Status
        DataUtil.evolveSchema(List("id", "name", "admit_date"), config(Seq("id", "name"), admitDest), differ, _ => ())
        assert(differ.lines.count(_ == OrderLine) == 1, "one matched-by-name line: " + differ.lines)

        val agree = new Status
        DataUtil.evolveSchema(
            List("id", "name", "admit_date"),
            config(Seq("id", "name"), Seq(sf("id", "int"), sf("name"), sf("admit_date", "date"))),
            agree,
            _ => ()
        )
        assert(!agree.lines.exists(_.contains("values are matched by name")), "no line when the orders agree: " + agree.lines)

        // Ruling 3: an extra destination column with the same relative order of
        // the shared columns runs (by name, the extra one null) with no line.
        val extra = new Status
        DataUtil.evolveSchema(
            List("id", "name", "admit_date"),
            config(Seq("id", "name"), Seq(sf("id", "int"), sf("name"), sf("admit_date", "date"), sf("discharge_date", "date"))),
            extra,
            _ => ()
        )
        assert(!extra.lines.exists(_.contains("values are matched by name")), "no line for an extra destination column: " + extra.lines)

        // A file with no new column (nothing to evolve) gets no line either.
        val nothingNew = new Status
        DataUtil.evolveSchema(List("id", "name"), config(Seq("id", "name"), admitDest), nothingNew, _ => ())
        assert(!nothingNew.lines.exists(_.contains("values are matched by name")), nothingNew.lines)

        // And in the status of a run on the upload lane's ingest read.
        inRun {
            val su = new Status
            ingest(admitCsv, config(Seq("id", "name"), admitDest), su).left.foreach(e => fail("refused: " + e.getMessage))
            assert(su.lines.count(_ == OrderLine) == 1, su.lines)
        }
    }

    // ==========================================================================
    // Acceptance 5 (pin, passes today): a pipeline without an object store
    // ==========================================================================

    test("Acceptance 5 (pin): without an object store the same reordered file evolves as before, with no matched-by-name line") {
        val su = new Status
        val persisted = ListBuffer[PipelineConfig]()
        val cfg = withoutObjectStore(config(Seq("id", "name"), admitDest))
        val (evolved, schemaColumns, present, missing) = DataUtil.evolveSchema(List("id", "name", "admit_date"), cfg, su, c => persisted += c)
        assert(schemaColumns == List("id", "name", "admit_date") && present == schemaColumns && missing.isEmpty)
        assert(destFieldsOf(evolved).map(_.name) == List("id", "admit_date", "name"))
        assert(persisted.size == 1)
        assert(!su.lines.exists(_.contains("values are matched by name")), su.lines)
        // and a repeated source name is not refused there either (loaders map by name)
        DataUtil.evolveSchema(List("id", "name", "admit_date"), withoutObjectStore(config(Seq("id", "name", "NAME"), admitDest)), new Status, _ => ())
    }

    // ==========================================================================
    // Acceptance 6: the old phrase is gone from server source and docs
    // ==========================================================================

    private lazy val repoRoot: Path = {
        var p = Paths.get("").toAbsolutePath
        while (p != null && !(Files.isDirectory(p.resolve("datrisserver")) && Files.isDirectory(p.resolve("docs")))) p = p.getParent
        assert(p != null, "repository root not found from " + Paths.get("").toAbsolutePath)
        p
    }

    private def hits(dir: Path, phrase: String): List[String] = {
        val s = Files.walk(dir)
        try s.iterator().asScala.filter(Files.isRegularFile(_)).flatMap { f =>
                val text = new String(Files.readAllBytes(f), StandardCharsets.UTF_8)
                text.split("\n").zipWithIndex.collect { case (l, n) if l.contains(phrase) => repoRoot.relativize(f).toString + ":" + (n + 1) }
            }.toList
        finally s.close()
    }

    test("Acceptance 6: no remaining occurrence of the old refusal phrase in datrisserver/src/main or docs/") {
        val found = hits(repoRoot.resolve("datrisserver/src/main"), OldPhrase) ++ hits(repoRoot.resolve("docs"), OldPhrase)
        assert(found.isEmpty, found.mkString("\n"))
    }

    test("docs: the declared-column paragraph no longer says the two schemas must list the same columns in the same order") {
        val found = hits(repoRoot.resolve("docs"), "same columns in the same order") ++
            hits(repoRoot.resolve("datrisserver/src/main"), "same columns in the same order")
        assert(found.isEmpty, found.mkString("\n"))
    }

    // ==========================================================================
    // Step 2 proofs (pass today): where the by-name read places each value
    // ==========================================================================

    test("proof: a declared column in a different position, typed int, date and string, lands under its own name (parquet and orc)") {
        for (fmt <- Seq("parquet", "orc")) inRun {
            val os = ObjectStore(prefixKey = "os_cols", fileFormat = fmt)
            val (data, evolved) = ingested(admitCsv, withoutObjectStore(config(Seq("id", "name"), admitDest)))
            assert(data.header == List("id", "name", "admit_date"), "the ingest header is the source schema's order")
            val loadCfg = withObjectStore(evolved, os)
            assert(SparkObjectStoreLoader.nullFilledColumns(destFieldsOf(loadCfg), data.header) == Nil, "read by name, nothing null-filled")
            val back = writeAndReadBack(loaderFrame(loadCfg, data), fmt)
            assert(back.columns.toSeq == Seq("id", "admit_date", "name"), fmt)
            assert(rowsOf(back).sortBy(_.head.asInstanceOf[Int]) == admitRows, fmt)
        }
    }

    test("proof: several declared columns reordered, typed int, date and decimal, land under their own names (parquet and orc)") {
        val dest = Seq(sf("id", "int"), sf("admit_date", "date"), sf("score", "decimal(10,2)"), sf("name"), sf("visits", "int"))
        val csv = "visits,name,admit_date,id,score\n7,alice,2024-01-02,1,12.50\n9,bob,2024-03-04,2,0.25\n"
        for (fmt <- Seq("parquet", "orc")) inRun {
            val (data, evolved) = ingested(csv, withoutObjectStore(config(Seq("name", "id"), dest)))
            assert(data.header == List("name", "id", "visits", "admit_date", "score"), data.header)
            val back = writeAndReadBack(loaderFrame(withObjectStore(evolved, ObjectStore(prefixKey = "os_cols", fileFormat = fmt)), data), fmt)
            assert(back.columns.toSeq == Seq("id", "admit_date", "score", "name", "visits"), fmt)
            assert(
                rowsOf(back).sortBy(_.head.asInstanceOf[Int]) == List(
                    List(1, date("2024-01-02"), "12.5", "alice", 7),
                    List(2, date("2024-03-04"), "0.25", "bob", 9)
                ),
                fmt
            )
        }
    }

    test("proof: a destination column absent from the file is null-filled with its type while the declared column lands by name") {
        val dest = Seq(sf("id", "int"), sf("admit_date", "date"), sf("name"), sf("discharge_date", "date"), sf("visits", "bigint"))
        for (fmt <- Seq("parquet", "orc")) inRun {
            val (data, evolved) = ingested(admitCsv, withoutObjectStore(config(Seq("id", "name"), dest)))
            val loadCfg = withObjectStore(evolved, ObjectStore(prefixKey = "os_cols", fileFormat = fmt))
            assert(SparkObjectStoreLoader.nullFilledColumns(destFieldsOf(loadCfg), data.header) == List("discharge_date", "visits"))
            val out = Files.createTempDirectory(root, "null-typed-" + fmt).resolve("t").toUri.toString
            loaderFrame(loadCfg, data).write.mode("append").format(fmt).save(out)
            val back = spark.read.format(fmt).load(out)
            assert(back.schema("discharge_date").dataType == org.apache.spark.sql.types.DateType, fmt)
            assert(back.schema("visits").dataType == org.apache.spark.sql.types.LongType, fmt)
            assert(rowsOf(back).sortBy(_.head.asInstanceOf[Int]) == admitRows.map(_ ++ List(null, null)), fmt)
        }
    }

    test("proof: an Iceberg append then merge through projectToSchema keeps every value in its column") {
        val location = root.resolve("iceberg-proof").toUri.toString.stripSuffix("/")
        val merge = ObjectStore(prefixKey = "os_cols", fileFormat = "iceberg", writeMode = "merge", keyFields = jl("id"))
        val first = inRun {
            val (data, evolved) = ingested("id,name\n1,alice\n2,bob\n", withoutObjectStore(config(Seq("id", "name"), admitDest)))
            icebergLoad(withObjectStore(evolved, merge), data, location, "append")
            evolved
        }
        inRun {
            val (data, evolved) = ingested("id,name,admit_date\n2,bobby,2024-03-05\n3,carol,2024-05-06\n", first)
            assert(data.header == List("id", "name", "admit_date"))
            icebergLoad(withObjectStore(evolved, merge), data, location, "merge")
        }
        assert(readIceberg(location) == List(List(1, null, "alice"), List(2, date("2024-03-05"), "bobby"), List(3, date("2024-05-06"), "carol")))
    }

    test("proof: a transformation that reorders the rows and carries its header forward still lands every value by name") {
        // A CodeGen transformation hands the loader its own header
        // (Transformation.runAITransformation), then TransformedColumns.reconcile;
        // simulated here: the staged rows rewritten as admit_date, name, id.
        for (fmt <- Seq("parquet", "orc")) inRun {
            val os = ObjectStore(prefixKey = "os_cols", fileFormat = fmt)
            val (data, evolved) = ingested(admitCsv, withoutObjectStore(config(Seq("id", "name"), admitDest)))
            val it = data.rowIterator()
            val rows =
                try it.toList
                finally it.close()
            val idx = List("admit_date", "name", "id").map(data.header.indexOf(_))
            val staged = PayloadStager.stageRowIterator("codegen-sim", rows.map(r => { val v = r.split(",", -1); idx.map(v(_)).mkString(",") }).iterator, ",")
            val transformed = data.withStaged(staged).copy(header = List("admit_date", "name", "id"))
            val reconciled = TransformedColumns.reconcile(ctx(withObjectStore(evolved, os), transformed), data.header, (_, _) => fail("nothing is stored"))
            assert(reconciled.data.header == List("admit_date", "name", "id"))
            val back = writeAndReadBack(loaderFrame(reconciled.config, reconciled.data), fmt)
            assert(rowsOf(back).sortBy(_.head.asInstanceOf[Int]) == admitRows, fmt)
        }
    }

    test("proof: with the provenance stamp on, the stamp columns and every value land under their own names") {
        for (fmt <- Seq("parquet", "orc")) inRun {
            val os = ObjectStore(prefixKey = "os_cols", fileFormat = fmt)
            val (data, evolved) = ingested(admitCsv, withoutObjectStore(config(Seq("id", "name"), admitDest)))
            val stampedCfg = withObjectStore(evolved, os).copy(provenance = ProvenanceConfig(stamp = true, fields = jl(ProvenanceStamper.RunId)))
            val stamped = ProvenanceStamper.stamp(ctx(stampedCfg, data), strict = true)
            assert(stamped.data.header == List("id", "name", "admit_date", ProvenanceStamper.RunId), stamped.data.header)
            val back = writeAndReadBack(loaderFrame(stamped.config, stamped.data), fmt)
            assert(back.columns.toSeq == Seq("id", "admit_date", "name", ProvenanceStamper.RunId), fmt)
            assert(rowsOf(back).sortBy(_.head.asInstanceOf[Int]) == admitRows.map(_ :+ TOKEN), fmt)
        }
    }

    test("pin: the loader reads by position for a header equal to destination order, an empty header, a repeated name and a non-destination column") {
        // These are the cases the ingest rule must never call certain when the
        // orders differ: the loader places values by position, not by name.
        val dest = List(sf("a"), sf("b"), sf("c"))
        val path = Files.createTempFile(root, "positional-", ".csv")
        Files.write(path, "x1,x2,x3\n".getBytes(StandardCharsets.UTF_8))
        def read(header: List[String]): List[Any] =
            SparkObjectStoreLoader.stagedDataFrameFor(spark, path.toString, dest, header, ",").collect().head.toSeq.toList
        Seq(List("a", "b", "c"), List("A", "B", "C"), Nil, null, List("c", "b", "b"), List("c", "note", "a")).foreach { h =>
            assert(read(h) == List("x1", "x2", "x3"), "positional for header " + h)
            assert(SparkObjectStoreLoader.nullFilledColumns(dest, h) == Nil, "nothing null-filled for header " + h)
        }
        // and by name for a duplicate-free header of destination names in another order
        assert(read(List("c", "a", "b")) == List("x2", "x3", "x1"))
    }

    // ---- row-function-header-matches-rows: the two cases cut at 74dd1529 -------

    test(
        "row-function-header-matches-rows: released bug (v1.63.0, no declared column involved): a REST row function's rows land under their own names on the object store"
    ) {
        // source schema name, id; destination id, name; no new column, so no
        // ingest check runs, on v1.63.0 or now. The row function writes the
        // rows as id,name; on v1.63.0 the header stays name,id and the loader
        // reads by that header, swapping the two.
        val rowFn = ai.datris.model.Transformation(rowFunctions =
            new java.util.ArrayList[RowFunction](List(RowFunction("restEndpoint", List(rowFnUrl, "row").asJava)).asJava)
        )
        val cfg = config(Seq("name", "id"), Seq(sf("id"), sf("name"))).copy(transformation = rowFn)
        inRun {
            val (data, evolved) = ingested(taggedCsv(Seq("name", "id"), 1), cfg)
            val out = new ai.datris.util.Transformation(ctx(evolved, data)).process()
            assert(rowsOf(loaderFrame(out.config, out.data)) == List(List("id#1", "name#1")), "header " + out.data.header)
        }
    }

    test("row-function-header-matches-rows: after an ingest without the object store, a REST row function's rows land under their own names") {
        // The ingest the lift lets through (same as the twin without an object
        // store), then the row function, then the loader's read. On v1.63.0
        // the row function writes id,admit_date,name under the header
        // id,name,admit_date and the by-name read swaps name and admit_date.
        val rowFn = ai.datris.model.Transformation(rowFunctions =
            new java.util.ArrayList[RowFunction](List(RowFunction("restEndpoint", List(rowFnUrl, "row").asJava)).asJava)
        )
        val cfg = config(Seq("id", "name"), Seq(sf("id"), sf("admit_date"), sf("name"))).copy(transformation = rowFn)
        inRun {
            val (data, evolved) = ingested(taggedCsv(Seq("id", "name", "admit_date"), 2), withoutObjectStore(cfg))
            val out = new ai.datris.util.Transformation(ctx(withObjectStore(evolved, cfg.destination.objectStore), data)).process()
            val rows = rowsOf(loaderFrame(out.config, out.data)).sortBy(_.head.toString)
            assert(rows == List(List("id#1", "admit_date#1", "name#1"), List("id#2", "admit_date#2", "name#2")), "header " + out.data.header)
        }
    }
}
