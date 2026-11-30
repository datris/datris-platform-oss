package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.controller.UploadLaneProbe
import ai.datris.model._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.collection.JavaConverters._
import scala.collection.mutable.ListBuffer

/** A leading byte order mark (U+FEFF) on a CSV file is not part of the first
  * column's name, nor of the first value of a header-less file (owner ruling
  * 2026-11-30).
  *
  * Before: the header was parsed with the BOM, so `﻿id,name` read as the
  * columns `﻿id` and `name`. On a plain pipeline (source `id,name`) that
  * evolved a junk column `﻿id` into the source and destination schemas
  * and loaded `id` as NULL ("CSV is missing columns ... id"). On an object
  * store pipeline whose destination declares a column the file brings
  * (`admit_date`), v1.63.0 refused the file by its order check; on this
  * branch the by-name lift accepted it and persisted `﻿id`, `id` NULL.
  *
  * After: the BOM is stripped where the header is parsed (both ingest lanes:
  * the upload lane `StreamNotifier.stageData`, the file lane `DataUtil.read`),
  * and where the rows are read (`CSVReader.readToWriter`, every file), so the
  * header and the rows agree. A pipeline whose stored source schema already
  * holds a BOM-prefixed name (from an earlier load) and not the plain name
  * keeps loading a BOM file's first column into that stored column. */
class CsvHeaderBomSpec extends AnyFunSuite with BeforeAndAfterAll {

    private val Bom = "﻿"
    private val root: Path = Files.createTempDirectory("csv-header-bom-spec")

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

    override def beforeAll(): Unit = TenantContext.set(env)
    override def afterAll(): Unit = TenantContext.clear()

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

    private def config(
        source: Seq[String],
        dest: Seq[SchemaField],
        os: ObjectStore = null,
        csv: CsvAttributes = CsvAttributes()
    ): PipelineConfig =
        PipelineConfig(
            name = "bom_pipe",
            source = Source(schemaProperties = SchemaProperties("db", jfields(source.map(sf(_)))), fileAttributes = FileAttributes(csvAttributes = csv)),
            destination = Destination(schemaProperties = SchemaProperties("db", jfields(dest)), objectStore = os)
        )

    private def sourceNames(c: PipelineConfig): List[String] = c.source.schemaProperties.fields.asScala.map(_.name).toList
    private def destNames(c: PipelineConfig): List[String] = c.destination.schemaProperties.fields.asScala.map(_.name).toList

    private def inRun[T](body: => T): T = {
        val token = "csv-bom-" + java.util.UUID.randomUUID().toString
        try StagingArea.withToken(token)(body)
        finally StagingArea.delete(token)
    }

    private def stagedLines(d: Data): List[String] =
        new String(Files.readAllBytes(Paths.get(d.staged.path)), StandardCharsets.UTF_8).split("\n").toList

    /** The upload lane (`StreamNotifier.stageData`, schema write off). */
    private def upload(csv: String, cfg: PipelineConfig, status: Status = new Status): (Data, PipelineConfig, List[String]) = {
        val (d, c) = UploadLaneProbe.stage(csv, cfg, status)
        (d, c, stagedLines(d))
    }

    /** The file lane (`DataUtil.read`), files read in order; the schema write
      * is the default persist, which a null pipeline table cannot reach, so
      * only files that evolve nothing are fed here. */
    private def fileLane(files: List[(String, String)], cfg: PipelineConfig, status: Status = new Status): (Data, PipelineConfig, List[String]) = {
        val m = files.toMap
        val (d, c) = DataUtil.read(files.map(_._1), n => new ByteArrayInputStream(m(n).getBytes(StandardCharsets.UTF_8)), 1L, cfg, status)
        (d, c, stagedLines(d))
    }

    private def noBom(xs: Iterable[String], what: String): Unit =
        assert(!xs.exists(_.contains(Bom)), what + " carries a BOM: " + xs.map(_.replace(Bom, "<BOM>")))

    // ---- (a) the reviewer's case: the object store lift ----------------------

    test("(a) a BOM file on an object store pipeline with a declared new column: id matches, no BOM column is persisted, id is not null") {
        inRun {
            val cfg =
                config(Seq("id", "name"), Seq(sf("id", "int"), sf("admit_date", "date"), sf("name")), ObjectStore(prefixKey = "bom", fileFormat = "parquet"))
            val status = new Status
            val (data, evolved, rows) = upload(Bom + "id,name,admit_date\n1,alice,2024-01-02\n2,bob,2024-03-04\n", cfg, status)
            assert(sourceNames(evolved) == List("id", "name", "admit_date"))
            assert(destNames(evolved) == List("id", "admit_date", "name"))
            noBom(sourceNames(evolved) ++ destNames(evolved) ++ data.header, "schema or header")
            assert(!status.lines.exists(_.contains("CSV is missing columns")), status.lines)
            assert(rows == List("1,alice,2024-01-02", "2,bob,2024-03-04"))
        }
    }

    // ---- (b) a plain pipeline, no column-order difference --------------------

    test("(b) a BOM file on a plain pipeline: no column is evolved and id is loaded, on the upload lane and the file lane") {
        val cfg = config(Seq("id", "name"), Seq(sf("id", "int"), sf("name")))
        for (lane <- Seq("upload", "file")) inRun {
            val status = new Status
            val csv = Bom + "id,name\n1,alice\n2,bob\n"
            val (data, evolved, rows) =
                if (lane == "upload") upload(csv, cfg, status) else fileLane(List("s3://b/one.csv" -> csv), cfg, status)
            assert(sourceNames(evolved) == List("id", "name"), lane)
            assert(destNames(evolved) == List("id", "name"), lane)
            assert(data.header == List("id", "name"), lane)
            assert(!status.lines.exists(l => l.contains("Schema evolution") || l.contains("CSV is missing columns")), lane + ": " + status.lines)
            assert(rows == List("1,alice", "2,bob"), lane)
        }
    }

    // ---- other delimiters and a quoted first cell ----------------------------

    test("a BOM before a tab, pipe, or quoted first header cell is stripped too") {
        val cases = Seq(
            (CsvAttributes(delimiter = "\t"), Bom + "id\tname\n1\talice\n", "1\talice"),
            (CsvAttributes(delimiter = "|"), Bom + "id|name\n1|alice\n", "1|alice"),
            (CsvAttributes(), Bom + "\"id\",name\n1,alice\n", "1,alice")
        )
        for ((csvAttrs, csv, row) <- cases) inRun {
            val cfg = config(Seq("id", "name"), Seq(sf("id", "int"), sf("name")), csv = csvAttrs)
            val status = new Status
            val (data, evolved, rows) = upload(csv, cfg, status)
            assert(sourceNames(evolved) == List("id", "name"), csv)
            assert(data.header == List("id", "name"), csv)
            assert(rows == List(row), csv)
        }
    }

    test("validatedCsvHeader strips one leading BOM only") {
        assert(DataUtil.validatedCsvHeader(Bom + "ID,Name", ",", "p") == List("id", "name"))
        assert(DataUtil.validatedCsvHeader(Bom + "\"id\",name", ",", "p") == List("id", "name"))
        assert(DataUtil.validatedCsvHeader(Bom + Bom + "id,name", ",", "p") == List(Bom + "id", "name"))
        assert(DataUtil.validatedCsvHeader("id," + Bom + "name", ",", "p") == List("id", Bom + "name"))
        // What v1.63.0 parsed (no strip): the quotes after a BOM were kept as
        // part of the name, so an earlier load could store `﻿"id"`.
        val raw = new org.apache.commons.csv.CSVParser(new java.io.StringReader(Bom + "\"id\",name"), org.apache.commons.csv.CSVFormat.RFC4180)
        try assert(raw.getRecords.get(0).get(0) == Bom + "\"id\"")
        finally raw.close()
    }

    // ---- header-less files and later files of a multi-file input ------------

    test("header=false: a BOM before the first value of each file is not part of the value") {
        val cfg = config(Seq("id", "name"), Seq(sf("id", "int"), sf("name")), csv = CsvAttributes(header = false))
        inRun {
            val (_, _, rows) = upload(Bom + "1,alice\n2,bob\n", cfg)
            assert(rows == List("1,alice", "2,bob"))
        }
        inRun {
            val (_, _, rows) = fileLane(List("s3://b/1.csv" -> (Bom + "1,alice\n"), "s3://b/2.csv" -> (Bom + "2,bob\n")), cfg)
            assert(rows == List("1,alice", "2,bob"))
        }
    }

    test("file lane: every file of a multi-file input may start with a BOM") {
        val cfg = config(Seq("id", "name"), Seq(sf("id", "int"), sf("name")))
        inRun {
            val (data, evolved, rows) =
                fileLane(List("s3://b/1.csv" -> (Bom + "id,name\n1,alice\n"), "s3://b/2.csv" -> (Bom + "id,name\n2,bob\n")), cfg)
            assert(sourceNames(evolved) == List("id", "name"))
            assert(data.header == List("id", "name"))
            assert(rows == List("1,alice", "2,bob"))
        }
    }

    test("a file with no BOM reads as before") {
        val cfg = config(Seq("id", "name"), Seq(sf("id", "int"), sf("name")))
        inRun {
            val (data, evolved, rows) = upload("id,name\n1,alice\n", cfg)
            assert(sourceNames(evolved) == List("id", "name"))
            assert(data.header == List("id", "name"))
            assert(rows == List("1,alice"))
        }
    }

    // ---- a stored schema that already holds a BOM-prefixed name --------------

    test("stored schema with only a BOM-prefixed name: a BOM file keeps loading its first column into that stored column") {
        // An earlier load (before the BOM was stripped) evolved `﻿id`; the
        // pipeline has no plain `id`. The column is not left null and nothing evolves.
        // The earlier file's header was `\uFEFFid,name` or `\uFEFF"id",name`;
        // the same file arrives again.
        for ((stored, firstCell) <- Seq(Bom + "id" -> "id", Bom + "\"id\"" -> "\"id\"")) {
            val cfg = config(Seq(stored, "name"), Seq(sf(stored), sf("name")))
            for (lane <- Seq("upload", "file")) inRun {
                val status = new Status
                val csv = Bom + firstCell + ",name\n1,alice\n"
                val (data, evolved, rows) =
                    if (lane == "upload") upload(csv, cfg, status) else fileLane(List("s3://b/one.csv" -> csv), cfg, status)
                assert(sourceNames(evolved) == List(stored, "name"), lane)
                assert(data.header == List(stored, "name"), lane)
                assert(!status.lines.exists(l => l.contains("Schema evolution") || l.contains("CSV is missing columns")), lane + ": " + status.lines)
                assert(rows == List("1,alice"), lane)
            }
        }
    }

    test("stored schema with both id and a BOM-prefixed id: a BOM file loads id, the BOM-prefixed column is reported missing (null)") {
        // v1.63.0 loaded such a file's first column into the BOM-prefixed
        // column and left id null; now it is the other way round, reported.
        val cfg = config(Seq("id", "name", Bom + "id"), Seq(sf("id"), sf("name"), sf(Bom + "id")))
        inRun {
            val status = new Status
            val (data, evolved, rows) = upload(Bom + "id,name\n1,alice\n", cfg, status)
            assert(sourceNames(evolved) == List("id", "name", Bom + "id"))
            assert(data.header == List("id", "name"))
            assert(status.lines.exists(l => l.startsWith("CSV is missing columns") && l.contains(Bom + "id")), status.lines)
            assert(rows == List("1,alice"))
        }
    }

    test("a file without a BOM on a pipeline whose stored schema holds a BOM-prefixed name reads as on v1.63.0") {
        // The stored-name match is made only for a header that carried a BOM.
        val cfg = config(Seq(Bom + "id", "name"), Seq(sf(Bom + "id"), sf("name")))
        inRun {
            val status = new Status
            val (data, evolved, rows) = upload("id,name\n1,alice\n", cfg, status)
            assert(sourceNames(evolved) == List(Bom + "id", "name", "id"))
            assert(data.header == List("name", "id"))
            assert(rows == List("alice,1"))
        }
    }

    // ---- pipeline creation from a file ---------------------------------------

    test("an all-strings config generated from a BOM file names its first field without the BOM") {
        val json = AISchemaUtil.buildCsvConfigAllStrings("p", Bom + "id,name\n1,alice\n", ",", header = true)
        assert(!json.contains(Bom), json)
        assert(json.contains("\"name\":\"id\""), json)
    }
}
