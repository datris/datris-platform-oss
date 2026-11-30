package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.HiddenTapScrub
import ai.datris.model._
import org.apache.spark.sql.{SaveMode, SparkSession}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.collection.JavaConverters._

/** The object-store query of a Parquet pipeline, and of an ORC one, returns every column
  * its data has, not the columns of one file.
  *
  * {{{
  * object ObjectStoreQueryUtil {
  *     private[util] def readSchemaFor(config: PipelineConfig): Option[ReadSchema]
  *     private[util] def readPath(spark, path, format, limit, resolved, bucket, readSchema: Option[ReadSchema], schemaScanMaxFiles: Int = FileSchemaScanMaxFiles, stats: ReadStats = new ReadStats()): QueryResult
  * }
  * }}}
  * `query` (the route and the MCP `query_objectstore` tool) reads with
  * `readSchemaFor(<stored config>)`. Files are written in batches with a
  * growing schema the way SparkObjectStoreLoader writes them (its staged
  * read, then `write.mode(append)[.partitionBy].format(fmt).save`). Local
  * Spark, file:// paths. */
class ObjectStoreQueryReadSpec extends AnyFunSuite with BeforeAndAfterAll {

    private lazy val localSpark: SparkSession =
        SparkSession.builder().master("local[1]").appName("ObjectStoreQueryReadSpec").config("spark.ui.enabled", "false").getOrCreate()
    private var started = false
    private def spark: SparkSession = { started = true; localSpark }
    override def afterAll(): Unit = if (started) localSpark.stop()

    private def stage(rows: String*): String = {
        val f = Files.createTempFile("object-store-query-read-", ".csv")
        f.toFile.deleteOnExit()
        Files.write(f, rows.mkString("\n").getBytes(StandardCharsets.UTF_8))
        f.toAbsolutePath.toString
    }

    /** One loader write of `rows` under `fields`. */
    private def load(out: String, fmt: String, fields: List[SchemaField], partitionBy: Seq[String], rows: String*): Unit = {
        val df = SparkObjectStoreLoader.stagedDataFrame(spark, stage(rows: _*), fields, ",")
        val w = df.write.mode(SaveMode.Append)
        (if (partitionBy.nonEmpty) w.partitionBy(partitionBy: _*) else w).format(fmt).save(out)
    }

    private def config(fmt: String, fields: List[SchemaField], provenance: ProvenanceConfig = null): PipelineConfig = {
        val fs = new java.util.ArrayList[SchemaField](fields.asJava)
        PipelineConfig(
            name = "q",
            source = Source(schemaProperties = SchemaProperties("db", fs), fileAttributes = FileAttributes(csvAttributes = CsvAttributes())),
            destination = Destination(schemaProperties = SchemaProperties("db", fs), objectStore = ObjectStore(prefixKey = "q", fileFormat = fmt)),
            provenance = provenance
        )
    }

    private def read(out: String, fmt: String, cfg: PipelineConfig, limit: Int = 100): ObjectStoreQueryUtil.QueryResult =
        ObjectStoreQueryUtil.readPath(spark, out, fmt, limit, None, null, ObjectStoreQueryUtil.readSchemaFor(cfg))

    private def rowsBy(r: ObjectStoreQueryUtil.QueryResult, key: String): Map[Any, Map[String, Any]] =
        r.rows.asScala.map(m => m.get(key) -> m.asScala.toMap).toMap

    private def newDir(label: String): (Path, String) = {
        val root = Files.createTempDirectory("object-store-query-read-" + label + "-")
        (root, root.resolve("data").toUri.toString)
    }

    private val f1 = List(SchemaField("id", "int"), SchemaField("region", "string"), SchemaField("amount", "double"))

    private def growing(fmt: String): List[List[SchemaField]] = {
        val odd = List(SchemaField("a.b", "string"), SchemaField("a. b c", "string")) ++
            (if (fmt == "parquet") List(SchemaField("x`y", "string")) else Nil)
        List(f1, f1 :+ SchemaField("extra", "string"), (f1 :+ SchemaField("extra", "string")) ++ odd)
    }

    test("every column of every batch comes back, in the stored order, with nulls for earlier rows (Parquet and ORC, unpartitioned and partitioned)") {
        for (fmt <- Seq("parquet", "orc"); partitioned <- Seq(false, true)) {
            val label = fmt + (if (partitioned) " partitioned" else "")
            val (_, out) = newDir(fmt + partitioned)
            val parts = if (partitioned) Seq("region") else Nil
            val Seq(s1, s2, s3) = growing(fmt)
            load(out, fmt, s1, parts, "1,east,1.5")
            load(out, fmt, s2, parts, "2,west,2.5,e2")
            val oddValues = if (fmt == "parquet") ",d3,s3,b3" else ",d3,s3"
            load(out, fmt, s3, parts, "3,east,3.5,e3" + oddValues)
            val r = read(out, fmt, config(fmt, s3))
            assert(r.columns.asScala.toList == s3.map(_.name), label + ": " + r.columns)
            val byId = rowsBy(r, "id")
            assert(byId.keySet == Set(1, 2, 3), label + ": " + r.rows)
            assert(byId(1)("region") == "east" && byId(2)("region") == "west", label + ": partition values")
            assert(byId(1)("extra") == null && byId(2)("extra") == "e2" && byId(3)("extra") == "e3", label + ": " + byId)
            assert(byId(1)("a.b") == null && byId(2)("a.b") == null && byId(3)("a.b") == "d3", label + ": " + byId)
            assert(byId(3)("a. b c") == "s3", label)
            if (fmt == "parquet") assert(byId(3)("x`y") == "b3" && byId(1)("x`y") == null, label)
            assert(byId(1)("amount") == 1.5 && byId(3)("amount") == 3.5, label)
        }
    }

    test("a column in the stored schema that no file holds yet reads as null; a column removed from the schema is still returned, after the schema") {
        for (fmt <- Seq("parquet", "orc")) {
            val (_, out) = newDir(fmt + "-removed")
            val withOld = f1 :+ SchemaField("old", "string")
            load(out, fmt, withOld, Nil, "1,east,1.5,o1")
            val stored = f1 :+ SchemaField("later", "string")
            val r = read(out, fmt, config(fmt, stored))
            assert(r.columns.asScala.toList == List("id", "region", "amount", "later", "old"), fmt + ": " + r.columns)
            assert(r.rows.asScala.head.get("later") == null && r.rows.asScala.head.get("old") == "o1", fmt + ": " + r.rows)
        }
    }

    /** (stored type before, after, CSV value written before, written after) */
    private val typeEdits = Seq(
        ("string", "int", "abc", "7"),
        ("int", "bigint", "5", "6"),
        ("float", "double", "1.5", "2.5"),
        ("int", "string", "5", "x"),
        ("date", "timestamp", "2024-01-02", "2024-01-03 04:05:06"),
        ("int", "decimal(10,2)", "5", "6.25")
    )

    test("a field type edited after files were written: the query still returns every row, under the files' own types") {
        for (fmt <- Seq("parquet", "orc"); (before, after, oldValue, newValue) <- typeEdits) {
            val label = fmt + " " + before + " -> " + after
            val oldFields = List(SchemaField("id", "int"), SchemaField("c", before))
            val newFields = List(SchemaField("id", "int"), SchemaField("c", after))
            // only old files
            val (_, onlyOld) = newDir(fmt + "-old")
            load(onlyOld, fmt, oldFields, Nil, "1," + oldValue, "2," + oldValue)
            val r1 = read(onlyOld, fmt, config(fmt, newFields))
            assert(r1.columns.asScala.toList == List("id", "c"), label + ": " + r1.columns)
            assert(r1.rows.size == 2 && r1.rows.asScala.forall(_.get("c") != null), label + ": " + r1.rows)
            // old and new files
            val (_, mixed) = newDir(fmt + "-mixed")
            load(mixed, fmt, oldFields, Nil, "1," + oldValue)
            load(mixed, fmt, newFields, Nil, "2," + newValue)
            val r2 = read(mixed, fmt, config(fmt, newFields))
            assert(r2.columns.asScala.toList == List("id", "c"), label + ": " + r2.columns)
            assert(rowsBy(r2, "id").keySet == Set(1, 2), label + ": " + r2.rows)
            assert(r2.rows.asScala.forall(_.get("c") != null), label + ": no value lost: " + r2.rows)
            // the limit met by one file
            val r3 = read(mixed, fmt, config(fmt, newFields), limit = 1)
            assert(r3.rows.size == 1 && r3.rows.get(0).get("c") != null, label + ": " + r3.rows)
        }
    }

    test("ORC files that disagree on a type: rows come back, the column as text where the files disagree") {
        val (_, out) = newDir("orc-disagree")
        load(out, "orc", List(SchemaField("id", "int"), SchemaField("c", "string")), Nil, "1,abc")
        load(out, "orc", List(SchemaField("id", "int"), SchemaField("c", "int")), Nil, "2,7")
        val r = read(out, "orc", config("orc", List(SchemaField("id", "int"), SchemaField("c", "int"))))
        assert(rowsBy(r, "id").map { case (k, m) => k -> m("c") } == Map(1 -> "abc", 2 -> "7"), r.rows)
    }

    test("the row limit is honoured") {
        for (fmt <- Seq("parquet", "orc")) {
            val (_, out) = newDir(fmt + "-limit")
            (1 to 5).foreach(i => load(out, fmt, f1, Nil, s"$i,east,$i.0"))
            assert(read(out, fmt, config(fmt, f1), limit = 2).rows.size == 2, fmt)
        }
    }

    test("stamp columns the provenance block selects come back after the schema, null for unstamped rows, and are scrubbed for a caller limited for taps") {
        for (fmt <- Seq("parquet", "orc")) {
            val (_, out) = newDir(fmt + "-stamps")
            load(out, fmt, f1, Nil, "1,east,1.5")
            val stamped = f1 ++ List(SchemaField("_datris_run_id", "string"), SchemaField("_datris_tap_run", "string"))
            load(out, fmt, stamped, Nil, "2,west,2.5,r2,t2")
            val cfg = config(fmt, f1, ProvenanceConfig(stamp = true, fields = java.util.Arrays.asList("_datris_run_id", "_datris_tap_run")))
            val r = read(out, fmt, cfg)
            assert(r.columns.asScala.toList == List("id", "region", "amount", "_datris_run_id", "_datris_tap_run"), fmt + ": " + r.columns)
            val byId = rowsBy(r, "id")
            assert(byId(1)("_datris_tap_run") == null && byId(2)("_datris_tap_run") == "t2" && byId(2)("_datris_run_id") == "r2", fmt + ": " + byId)
            // what QueryAPIController.restrictedObjectStoreResult does for a caller limited for taps
            val cols = HiddenTapScrub.dropTapStampNames(r.columns).asScala.toList
            val rows = HiddenTapScrub.dropTapStampColumns(r.rows).asScala.toList
            assert(cols == List("id", "region", "amount", "_datris_run_id"), fmt + ": " + cols)
            assert(rows.forall(m => !m.containsKey("_datris_tap_run")), fmt + ": " + rows)
            // no provenance block: only the stamp columns the data holds
            // (ORC: every file's; Parquet: the sampled file's, here one of two)
            val noBlock = read(out, fmt, config(fmt, f1)).columns.asScala.toList
            if (fmt == "orc") assert(noBlock == List("id", "region", "amount", "_datris_run_id", "_datris_tap_run"), fmt + ": " + noBlock)
            else
                assert(
                    noBlock == List("id", "region", "amount") || noBlock == List("id", "region", "amount", "_datris_run_id", "_datris_tap_run"),
                    fmt + ": " + noBlock
                )
        }
    }

    test("readSchemaFor follows the stored destination schema and its types, and is None without fields") {
        val s = ObjectStoreQueryUtil.readSchemaFor(config("parquet", List(SchemaField("id", "int"), SchemaField("a.b", "string")))).get
        assert(s.stored.fieldNames.toList == List("id", "a.b"))
        assert(s.stored("id").dataType == org.apache.spark.sql.types.IntegerType)
        assert(s.stamps.isEmpty)
        assert(ObjectStoreQueryUtil.readSchemaFor(config("parquet", Nil)).isEmpty)
    }

    test("without a read schema (no stored config) the files' schemas are merged") {
        val (_, out) = newDir("merge")
        load(out, "parquet", f1, Nil, "1,east,1.5")
        load(out, "parquet", f1 :+ SchemaField("extra", "string"), Nil, "2,west,2.5,e2")
        val r = ObjectStoreQueryUtil.readPath(spark, out, "parquet", 100)
        assert(r.columns.asScala.toSet == Set("id", "region", "amount", "extra"), r.columns)
    }

    // ------------------------------------------------ review follow-ups

    test("a pipeline whose provenance block has stamp=false, and that never stamped, gets no stamp columns") {
        for (fmt <- Seq("parquet", "orc")) {
            val (_, out) = newDir(fmt + "-nostamp")
            load(out, fmt, f1, Nil, "1,east,1.5")
            load(out, fmt, f1, Nil, "2,west,2.5")
            val cfg = config(fmt, f1, ProvenanceConfig(stamp = false))
            assert(ObjectStoreQueryUtil.readSchemaFor(cfg).get.stamps.isEmpty)
            val r = read(out, fmt, cfg)
            assert(r.columns.asScala.toList == List("id", "region", "amount"), fmt + ": " + r.columns)
            assert(r.rows.asScala.forall(m => m.keySet.asScala == Set("id", "region", "amount")), fmt + ": " + r.rows)
        }
    }

    test("stamping switched off after stamped files exist: ORC shows the stamps its files hold; Parquet shows them when the sampled file holds them") {
        for (fmt <- Seq("parquet", "orc")) {
            val (_, out) = newDir(fmt + "-stampoff")
            val stamped = f1 :+ SchemaField("_datris_run_id", "string")
            load(out, fmt, stamped, Nil, "1,east,1.5,r1")
            load(out, fmt, stamped, Nil, "2,west,2.5,r2")
            val r = read(out, fmt, config(fmt, f1, ProvenanceConfig(stamp = false)))
            // every file holds the stamp, so whichever file Parquet samples holds it
            assert(r.columns.asScala.toList == List("id", "region", "amount", "_datris_run_id"), fmt + ": " + r.columns)
            assert(rowsBy(r, "id").map { case (k, m) => k -> m("_datris_run_id") } == Map(1 -> "r1", 2 -> "r2"), fmt)
        }
    }

    test("stamps written through the real ProvenanceStamper come back after the schema columns") {
        val root = Files.createTempDirectory("object-store-query-read-stamper-")
        val env = DatrisEnvironment(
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
        TenantContext.set(env)
        try {
            for (fmt <- Seq("parquet", "orc")) {
                val (_, out) = newDir(fmt + "-stamper")
                load(out, fmt, f1, Nil, "1,east,1.5") // before stamping was turned on
                val cfg: PipelineConfig =
                    config(fmt, f1, ProvenanceConfig(stamp = true, fields = java.util.Arrays.asList("_datris_run_id", "_datris_config_version")))
                val ctx = JobContext(
                    "run-9",
                    null,
                    Data(10L, List("id", "region", "amount"), f1, List("2,west,2.5"), null),
                    cfg,
                    null,
                    INITIALIZED,
                    null,
                    null
                )
                val stamped = ProvenanceStamper.stamp(ctx)
                val fields = stamped.config.destination.schemaProperties.fields.asScala.toList
                val df = SparkObjectStoreLoader.stagedDataFrame(spark, stamped.data.staged.path, fields, ",")
                df.write.mode(SaveMode.Append).format(fmt).save(out)
                val r = read(out, fmt, cfg)
                assert(r.columns.asScala.toList == List("id", "region", "amount", "_datris_run_id", "_datris_config_version"), fmt + ": " + r.columns)
                val byId = rowsBy(r, "id")
                assert(byId(1)("_datris_run_id") == null && byId(2)("_datris_run_id") == "run-9", fmt + ": " + byId)
            }
        } finally TenantContext.clear()
    }

    test("a partition column returns the same values on both formats, as the plain read did (directory values, type inferred)") {
        val withZip = List(SchemaField("id", "int"), SchemaField("zip", "string"))
        val got = Seq("parquet", "orc").map { fmt =>
            val (_, out) = newDir(fmt + "-zip")
            load(out, fmt, withZip, Seq("zip"), "1,00123", "2,00456")
            val r = read(out, fmt, config(fmt, withZip))
            assert(r.columns.asScala.toList == List("id", "zip"), fmt + ": " + r.columns)
            val plain = spark.read.format(fmt).load(out).collect().map(row => row.getAs[Any]("id") -> row.getAs[Any]("zip")).toMap
            val mine = rowsBy(r, "id").map { case (k, m) => k -> m("zip") }
            assert(mine == plain, fmt + ": " + mine + " vs the plain read " + plain)
            mine
        }
        assert(got(0) == got(1), "Parquet and ORC agree: " + got)
    }

    test("an existing location with no data files returns an empty result on both formats") {
        for (fmt <- Seq("parquet", "orc")) {
            val (root, out) = newDir(fmt + "-empty")
            Files.createDirectories(root.resolve("data"))
            Files.write(root.resolve("data").resolve("_SUCCESS"), Array[Byte]())
            val r = read(out, fmt, config(fmt, f1))
            assert(r.rows.isEmpty, fmt + ": " + r.rows)
        }
    }

    test("ORC above the merge threshold reads with the stored types; a type edit the sampled file shows still returns rows") {
        val (_, out) = newDir("orc-threshold")
        load(out, "orc", f1, Nil, "1,east,1.5")
        load(out, "orc", f1 :+ SchemaField("extra", "string"), Nil, "2,west,2.5,e2")
        val r = ObjectStoreQueryUtil.readPath(
            spark,
            out,
            "orc",
            100,
            None,
            null,
            ObjectStoreQueryUtil.readSchemaFor(config("orc", f1 :+ SchemaField("extra", "string"))),
            schemaScanMaxFiles = 1
        )
        assert(r.columns.asScala.toList == List("id", "region", "amount", "extra"), r.columns)
        assert(rowsBy(r, "id").map { case (k, m) => k -> m("extra") } == Map(1 -> null, 2 -> "e2"))
        val (_, typed) = newDir("orc-threshold-typed")
        load(typed, "orc", List(SchemaField("id", "int"), SchemaField("c", "string")), Nil, "1,abc", "2,def")
        val t = ObjectStoreQueryUtil.readPath(
            spark,
            typed,
            "orc",
            100,
            None,
            null,
            ObjectStoreQueryUtil.readSchemaFor(config("orc", List(SchemaField("id", "int"), SchemaField("c", "int")))),
            schemaScanMaxFiles = 0
        )
        assert(t.rows.asScala.map(_.get("c")).toSet == Set("abc", "def"), "no silent null: " + t.rows)
    }

    test("a Parquet limit is honoured across files with a growing schema") {
        val (_, out) = newDir("parquet-limit-growing")
        load(out, "parquet", f1, Nil, "1,east,1.5", "2,east,2.5")
        load(out, "parquet", f1 :+ SchemaField("extra", "string"), Nil, "3,west,3.5,e3", "4,west,4.5,e4")
        val r = read(out, "parquet", config("parquet", f1 :+ SchemaField("extra", "string")), limit = 3)
        assert(r.rows.size == 3 && r.columns.asScala.toList == List("id", "region", "amount", "extra"), r.toString)
    }

    // ------------------------------------------------ round-two review

    private def readStats(
        out: String,
        fmt: String,
        cfg: PipelineConfig,
        limit: Int = 100,
        maxScan: Int = ObjectStoreQueryUtil.FileSchemaScanMaxFiles,
        hook: () => Unit = () => ()
    ): (ObjectStoreQueryUtil.QueryResult, ObjectStoreQueryUtil.ReadStats) = {
        val stats = new ObjectStoreQueryUtil.ReadStats(hook)
        (ObjectStoreQueryUtil.readPath(spark, out, fmt, limit, None, null, ObjectStoreQueryUtil.readSchemaFor(cfg), maxScan, stats), stats)
    }

    private def dataFiles(out: String): List[java.nio.file.Path] = {
        val root = java.nio.file.Paths.get(java.net.URI.create(out))
        val st = Files.walk(root)
        try st.iterator().asScala.filter(p => Files.isRegularFile(p) && !p.getFileName.toString.startsWith(".") && !p.getFileName.toString.startsWith("_")).toList
        finally st.close()
    }

    private val vInt = List(SchemaField("id", "int"), SchemaField("v", "int"), SchemaField("code", "string"))
    private val vBig = List(SchemaField("id", "int"), SchemaField("v", "bigint"), SchemaField("code", "string"))

    test("files holding a column under two types: partition values are those the plain read gives (numeric-looking, text and null directories)") {
        for (fmt <- Seq("parquet", "orc"); dirs <- Seq(Seq("007", "A12", ""), Seq("007", "012", ""))) {
            val (_, out) = newDir(fmt + "-fallback-parts")
            load(out, fmt, vInt, Seq("code"), dirs.zipWithIndex.map { case (d, i) => s"${i + 1},${i + 1},$d" }: _*)
            load(out, fmt, vBig, Seq("code"), s"9,9,${dirs.head}")
            val r = read(out, fmt, config(fmt, vBig))
            val plain = spark.read.format(fmt).load(out).select("id", "code").collect().map(row => row.getAs[Any]("id") -> row.getAs[Any]("code")).toMap
            val mine = rowsBy(r, "id").map { case (k, m) => k -> m("code") }
            assert(mine == plain, fmt + " " + dirs + ": " + mine + " vs the plain read " + plain)
            assert(rowsBy(r, "id").keySet == Set(1, 2, 3, 9), fmt + ": " + r.rows)
        }
    }

    test("two partition columns, numeric-looking and null values, match the plain read") {
        val f = List(SchemaField("id", "int"), SchemaField("yr", "string"), SchemaField("code", "string"))
        for (fmt <- Seq("parquet", "orc")) {
            val (_, out) = newDir(fmt + "-two-parts")
            load(out, fmt, f, Seq("yr", "code"), "1,2024,007", "2,,A1", "3,2025,")
            val r = read(out, fmt, config(fmt, f))
            assert(r.columns.asScala.toList == List("id", "yr", "code"), fmt + ": " + r.columns)
            val plain = spark.read.format(fmt).load(out).collect().map(row => row.getAs[Any]("id") -> ((row.getAs[Any]("yr"), row.getAs[Any]("code")))).toMap
            val mine = rowsBy(r, "id").map { case (k, m) => k -> ((m("yr"), m("code"))) }
            assert(mine == plain, fmt + ": " + mine + " vs " + plain)
        }
    }

    test("a partition column the stored schema does not name is still returned, last") {
        val (_, out) = newDir("parquet-unnamed-part")
        load(out, "parquet", f1, Seq("region"), "1,east,1.5")
        val r = read(out, "parquet", config("parquet", List(SchemaField("id", "int"), SchemaField("amount", "double"))))
        assert(r.columns.asScala.toList == List("id", "amount", "region"), r.columns)
    }

    test("zero-byte files are skipped, with and without a type difference") {
        for (fmt <- Seq("parquet", "orc"); fields <- Seq(vInt, vBig)) {
            val (_, out) = newDir(fmt + "-zero")
            load(out, fmt, vInt, Nil, "1,1,a")
            load(out, fmt, fields, Nil, "2,2,b")
            Files.write(java.nio.file.Paths.get(java.net.URI.create(out)).resolve("zzz-0000." + fmt), Array[Byte]())
            val r = read(out, fmt, config(fmt, vBig))
            assert(rowsBy(r, "id").keySet == Set(1, 2), fmt + ": " + r.rows)
            assert(read(out, fmt, config(fmt, vBig), limit = 2).rows.size == 2, fmt)
        }
    }

    test("a file that cannot be read, or that disappears after the listing, fails the query where the plain read fails; never an empty or partial result") {
        for (fmt <- Seq("parquet", "orc")) {
            val (_, out) = newDir(fmt + "-corrupt")
            load(out, fmt, vInt, Nil, "1,1,a")
            load(out, fmt, vBig, Nil, "2,2,b")
            val bad = java.nio.file.Paths.get(java.net.URI.create(out)).resolve("zzz-0001." + fmt)
            Files.write(bad, "not a data file at all".getBytes(StandardCharsets.UTF_8))
            intercept[Exception](read(out, fmt, config(fmt, vBig)))
            assert(scala.util.Try(spark.read.format(fmt).load(out).collect()).isFailure, fmt + ": the plain read fails here too")

            val (_, gone) = newDir(fmt + "-deleted")
            load(gone, fmt, vInt, Nil, "1,1,a")
            load(gone, fmt, vBig, Nil, "2,2,b")
            val victim = dataFiles(gone).head
            intercept[Exception](readStats(gone, fmt, config(fmt, vBig), hook = () => Files.delete(victim)))
        }
    }

    test("cost is bounded: one footer per file and one Spark read per distinct schema; none above the scan cap") {
        for (fmt <- Seq("parquet", "orc")) {
            val (_, out) = newDir(fmt + "-cost")
            (1 to 3).foreach(i => load(out, fmt, vInt, Nil, s"$i,$i,a"))
            (4 to 6).foreach(i => load(out, fmt, vBig, Nil, s"$i,$i,b"))
            val n = dataFiles(out).size
            val (r, st) = readStats(out, fmt, config(fmt, vBig))
            assert(r.rows.size == 6 && st.footersRead == n && st.dataReads == 2, fmt + s": footers ${st.footersRead} of $n, reads ${st.dataReads}")
            val (same, st2) = readStats(newDirWith(fmt, vInt, 4), fmt, config(fmt, vInt))
            assert(same.rows.size == 4 && st2.dataReads == 1, fmt + ": " + st2.dataReads)
            // exactly at the cap the footers are read; one above, none are
            val atCap = newDirWith(fmt, vInt, 3)
            val (_, at) = readStats(atCap, fmt, config(fmt, vInt), maxScan = 3)
            assert(at.footersRead == 3, fmt)
            val (_, above) = readStats(newDirWith(fmt, vInt, 4), fmt, config(fmt, vInt), maxScan = 3)
            assert(above.footersRead == 0 && above.dataReads == 1, fmt)
        }
        assert(ObjectStoreQueryUtil.FileSchemaScanMaxFiles == 1000)
    }

    private def newDirWith(fmt: String, fields: List[SchemaField], files: Int): String = {
        val (_, out) = newDir(fmt + "-n")
        (1 to files).foreach(i => load(out, fmt, fields, Nil, s"$i,$i,a"))
        out
    }

    test("above the scan cap, files that disagree on a type fail the query with a clear message, as the plain read failed") {
        val (_, out) = newDir("parquet-above-cap")
        load(out, "parquet", vInt, Nil, "1,1,a")
        load(out, "parquet", vBig, Nil, "2,2,b")
        val e = intercept[Exception](readStats(out, "parquet", config("parquet", vBig), maxScan = 1))
        assert(String.valueOf(e.getMessage).contains("different types"), e.getMessage)
    }

    test("widening edits stay numbers, other differences are text, and the typing does not depend on the limit") {
        val cases = Seq(
            ("int", "bigint", "5", "6", true),
            ("smallint", "int", "5", "6", true),
            ("float", "double", "1.5", "2.5", true),
            ("bigint", "int", "5", "6", true),
            ("decimal(10,2)", "decimal(12,2)", "1.25", "2.50", false), // decimals are always strings in the JSON
            ("int", "string", "5", "x", false),
            ("decimal(10,2)", "decimal(10,3)", "1.25", "2.500", false),
            ("boolean", "string", "true", "y", false)
        )
        for (fmt <- Seq("parquet", "orc"); (a, b, va, vb, numeric) <- cases) {
            val label = fmt + " " + a + "/" + b
            val (_, out) = newDir(fmt + "-widen")
            load(out, fmt, List(SchemaField("id", "int"), SchemaField("c", a)), Nil, "1," + va)
            load(out, fmt, List(SchemaField("id", "int"), SchemaField("c", b)), Nil, "2," + vb)
            val stored = config(fmt, List(SchemaField("id", "int"), SchemaField("c", b)))
            val kinds = Seq(1, 100).map { lim =>
                val r = read(out, fmt, stored, limit = lim)
                assert(r.rows.size == math.min(lim, 2), label)
                r.rows.asScala.map(_.get("c")).map(v => v.isInstanceOf[Number]).toSet
            }
            assert(kinds.forall(_ == Set(numeric)), label + ": " + kinds)
        }
    }

    // ------------------------------------------------ round-three review

    /** A Parquet file written by parquet-hadoop itself (no Spark schema in
      * its metadata): int32 id, binary name (UTF8), int64 n. */
    private def foreignParquet(file: java.nio.file.Path, rows: Seq[(Int, String, Long)]): Unit = {
        import org.apache.parquet.example.data.simple.SimpleGroupFactory
        import org.apache.parquet.hadoop.example.ExampleParquetWriter
        val schema = org.apache.parquet.schema.MessageTypeParser.parseMessageType(
            "message m { required int32 id; required binary name (UTF8); required int64 n; }"
        )
        val w =
            ExampleParquetWriter.builder(new org.apache.hadoop.fs.Path(file.toUri)).withType(schema).withConf(new org.apache.hadoop.conf.Configuration()).build()
        try {
            val g = new SimpleGroupFactory(schema)
            rows.foreach { case (i, n, l) => w.write(g.newGroup().append("id", i).append("name", n).append("n", l)) }
        } finally w.close()
    }

    private def plainRows(out: String, fmt: String, limit: Int): scala.util.Try[Set[Seq[Any]]] =
        scala.util.Try(spark.read.format(fmt).load(out).limit(limit).collect().map(_.toSeq).toSet)

    private def mineRows(r: ObjectStoreQueryUtil.QueryResult, cols: Seq[String]): Set[Seq[Any]] =
        r.rows.asScala.map(m => cols.map(c => m.get(c))).toSet

    test("a Parquet file written without Spark's schema metadata: the scan derives Spark's own schema for it and the query returns its rows") {
        val (root, out) = newDir("parquet-foreign")
        val dir = root.resolve("data")
        Files.createDirectories(dir)
        val foreign = dir.resolve("part-foreign.parquet")
        foreignParquet(foreign, Seq((1, "a", 10L), (2, "b", 20L)))
        assert(ObjectStoreQueryUtil.fileSchemaOf(spark, "parquet", foreign.toUri.toString) == spark.read.parquet(foreign.toUri.toString).schema)
        val stored = List(SchemaField("id", "int"), SchemaField("name", "string"), SchemaField("n", "bigint"))
        val (r, st) = readStats(out, "parquet", config("parquet", stored))
        assert(st.footersRead == 1 && rowsBy(r, "id").map { case (k, m) => k -> m("name") } == Map(1 -> "a", 2 -> "b"), r.rows)
        // beside a Spark-written file
        load(out, "parquet", stored, Nil, "3,c,30")
        val r2 = read(out, "parquet", config("parquet", stored))
        assert(rowsBy(r2, "id").keySet == Set(1, 2, 3), r2.rows)
    }

    test(
        "a stray non-data file returns the data files' rows; a truncated file with the format's ending gives what the plain read gives, at small and large limits"
    ) {
        val cases: Seq[(String, Seq[(String, String)])] = Seq(
            ("parquet", Seq("zzz.txt" -> "x" * 700)),
            ("parquet", Seq("part-99999-trunc.parquet" -> ("PAR1" + "y" * 46))),
            ("orc", Seq("README.md" -> "read me", "zzz.txt" -> "z" * 700))
        )
        for ((fmt, extras) <- cases; lim <- Seq(1, 2, 100)) {
            val (root, out) = newDir(fmt + "-stray")
            load(out, fmt, f1, Nil, "1,east,1.5", "2,west,2.5")
            val dataRows = plainRows(out, fmt, 100).get
            extras.foreach { case (n, body) => Files.write(root.resolve("data").resolve(n), body.getBytes(StandardCharsets.UTF_8)) }
            val mine = scala.util.Try(read(out, fmt, config(fmt, f1), limit = lim))
            val label = fmt + " " + extras.map(_._1) + " limit " + lim
            if (extras.forall { case (n, _) => !n.endsWith("." + fmt) }) {
                // Not of the format: skipped (stray-files story, Decision 1).
                assert(mine.isSuccess, label + ": " + mine)
                val got = mineRows(mine.get, Seq("id", "region", "amount"))
                assert(got.size == math.min(lim, dataRows.size) && got.subsetOf(dataRows), label + ": " + got + " vs the data files' " + dataRows)
            } else {
                val main = plainRows(out, fmt, lim)
                assert(main.isSuccess == mine.isSuccess, label + ": plain " + main + " vs " + mine)
                mine.foreach(r => assert(mineRows(r, Seq("id", "region", "amount")) == main.get, fmt + " limit " + lim))
            }
        }
    }

    test("when the footer scan runs out of time the query reads the faster way and returns what the plain read returns") {
        for (fmt <- Seq("parquet", "orc")) {
            val (_, out) = newDir(fmt + "-budget")
            (1 to 3).foreach(i => load(out, fmt, f1, Nil, s"$i,east,$i.5"))
            val stats = new ObjectStoreQueryUtil.ReadStats(beforeFooter = () => Thread.sleep(300))
            val r = ObjectStoreQueryUtil.readPath(
                spark,
                out,
                fmt,
                100,
                None,
                null,
                ObjectStoreQueryUtil.readSchemaFor(config(fmt, f1)),
                stats = stats,
                scanBudgetMs = 50
            )
            assert(mineRows(r, Seq("id", "region", "amount")) == plainRows(out, fmt, 100).get, fmt)
            assert(r.columns.asScala.toList == List("id", "region", "amount"), fmt)
        }
    }

    test("above the cap, a Parquet location whose stored type was edited returns what the plain read returns") {
        val (_, out) = newDir("parquet-above-edited")
        load(out, "parquet", vInt, Nil, "1,1,a", "2,2,b")
        load(out, "parquet", vInt, Nil, "3,3,c")
        val (r, st) = readStats(out, "parquet", config("parquet", vBig), maxScan = 0)
        assert(st.footersRead == 0)
        assert(mineRows(r, Seq("id", "v", "code")) == plainRows(out, "parquet", 100).get, r.rows)
    }

    test("above the cap, ORC: a column only an unsampled file holds is read as the stored type (documented: a value that does not convert is null)") {
        val (_, out) = newDir("orc-above-mismatch")
        load(out, "orc", List(SchemaField("id", "int"), SchemaField("v", "string")), Nil, "1,a")
        load(out, "orc", List(SchemaField("id", "int"), SchemaField("v", "string"), SchemaField("extra", "string")), Nil, "2,b,abc")
        val r = readStats(out, "orc", config("orc", List(SchemaField("id", "int"), SchemaField("v", "string"), SchemaField("extra", "int"))), maxScan = 0)._1
        val sampledHasExtra = spark.read.format("orc").load(out).columns.contains("extra")
        val extra = rowsBy(r, "id").map { case (k, m) => k -> m("extra") }
        if (sampledHasExtra) assert(extra == Map(1 -> null, 2 -> "abc"), extra)
        else assert(extra == Map(1 -> null, 2 -> null), extra)
    }

    test("boundary values keep their exact value when files differ in type: bigint max, 0.1f, decimal precision growth; int with double is numeric") {
        def two(fmt: String, a: String, b: String, va: String, vb: String): Map[Any, Any] = {
            val (_, out) = newDir(fmt + "-boundary")
            load(out, fmt, List(SchemaField("id", "int"), SchemaField("c", a)), Nil, "1," + va)
            load(out, fmt, List(SchemaField("id", "int"), SchemaField("c", b)), Nil, "2," + vb)
            rowsBy(read(out, fmt, config(fmt, List(SchemaField("id", "int"), SchemaField("c", b)))), "id").map { case (k, m) => k -> m("c") }
        }
        for (fmt <- Seq("parquet", "orc")) {
            assert(two(fmt, "int", "bigint", "5", "9223372036854775807") == Map(1 -> 5, 2 -> 9223372036854775807L), fmt)
            val fd = two(fmt, "float", "double", "0.1", "0.2")
            assert(fd(1) == 0.1f && fd(2) == 0.2, fmt + ": " + fd)
            assert(two(fmt, "decimal(10,2)", "decimal(12,4)", "12345678.12", "1.2345") == Map(1 -> "12345678.1200", 2 -> "1.2345"), fmt)
            val id = two(fmt, "int", "double", "5", "6.5")
            assert(id == Map(1 -> 5.0, 2 -> 6.5) && id.values.forall(_.isInstanceOf[java.lang.Double]), fmt + ": " + id)
        }
    }

    test("text form of a date, a timestamp and a boolean when the files also hold the column as a string") {
        def two(fmt: String, a: String, va: String): Map[Any, Any] = {
            val (_, out) = newDir(fmt + "-text")
            load(out, fmt, List(SchemaField("id", "int"), SchemaField("c", a)), Nil, "1," + va)
            load(out, fmt, List(SchemaField("id", "int"), SchemaField("c", "string")), Nil, "2,s")
            rowsBy(read(out, fmt, config(fmt, List(SchemaField("id", "int"), SchemaField("c", "string")))), "id").map { case (k, m) => k -> m("c") }
        }
        for (fmt <- Seq("parquet", "orc")) {
            assert(two(fmt, "date", "2024-01-02") == Map(1 -> "2024-01-02", 2 -> "s"), fmt)
            val ts = two(fmt, "timestamp", "2024-01-03 04:05:06")
            assert(ts(1).isInstanceOf[String] && ts(1).toString.startsWith("2024-01-0") && ts(1).toString.endsWith("Z") && ts(2) == "s", fmt + ": " + ts)
            assert(two(fmt, "boolean", "true") == Map(1 -> "true", 2 -> "s"), fmt)
        }
    }

    test("a column the files name in another letter case keeps the files' case, as the plain read did") {
        val (_, out) = newDir("parquet-case")
        load(out, "parquet", List(SchemaField("ID", "int"), SchemaField("Name", "string")), Nil, "1,a")
        val r = read(out, "parquet", config("parquet", List(SchemaField("id", "int"), SchemaField("name", "string"))))
        assert(r.columns.asScala.toList == List("ID", "Name"), r.columns)
        assert(r.rows.get(0).get("ID") == 1 && r.rows.get(0).get("Name") == "a", r.rows)
    }

    test("file schemas are cached: a second query reads no footers, and a changed file is read again") {
        val (_, out) = newDir("parquet-cache")
        (1 to 3).foreach(i => load(out, "parquet", f1, Nil, s"$i,east,$i.5"))
        val cfg = config("parquet", f1)
        assert(readStats(out, "parquet", cfg)._2.footersRead == 3)
        assert(readStats(out, "parquet", cfg)._2.footersRead == 0)
        val f = dataFiles(out).head
        Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(Files.getLastModifiedTime(f).toMillis + 60000))
        assert(readStats(out, "parquet", cfg)._2.footersRead == 1)
    }

    // ------------------------------------------------ round-four review

    test("above the cap, a stored type the files cannot be read as (ORC) returns what the plain read returns") {
        for ((fileType, value, storedType) <- Seq(("bigint", "1700000000000000", "timestamp"), ("int", "7", "date"))) {
            // Which file Spark samples follows the directory listing, so
            // locations are made until one samples the run-1 file (no `c`).
            var sampledLacksC = false
            var tries = 0
            while (!sampledLacksC && tries < 40) {
                tries += 1
                val (_, out) = newDir("orc-degrade-" + storedType)
                load(out, "orc", List(SchemaField("id", "int")), Nil, "1")
                dataFiles(out).foreach(f => Files.move(f, f.resolveSibling("run1-" + java.util.UUID.randomUUID() + ".orc")))
                load(out, "orc", List(SchemaField("id", "int"), SchemaField("c", fileType)), Nil, "2," + value)
                val plain = spark.read.format("orc").load(out)
                sampledLacksC = !plain.columns.contains("c")
                val r = readStats(out, "orc", config("orc", List(SchemaField("id", "int"), SchemaField("c", storedType))), maxScan = 0)._1
                assert(mineRows(r, plain.columns.toSeq) == plain.collect().map(_.toSeq).toSet, fileType + " as " + storedType + ": " + r.rows)
                assert(rowsBy(r, "id").keySet == Set(1, 2), r.rows)
            }
            assert(sampledLacksC, "no location sampled the run-1 file in " + tries + " tries")
        }
    }

    test("above the cap, a stored tinyint or smallint the sampled file lacks is read as int, never truncated (Parquet)") {
        for ((storedType, value) <- Seq(("tinyint", "300"), ("smallint", "70000"))) {
            val (_, out) = newDir("parquet-degrade-" + storedType)
            load(out, "parquet", List(SchemaField("id", "int")), Nil, "1")
            load(out, "parquet", List(SchemaField("id", "int"), SchemaField("c", "int")), Nil, "2," + value)
            val r = readStats(out, "parquet", config("parquet", List(SchemaField("id", "int"), SchemaField("c", storedType))), maxScan = 0)._1
            assert(rowsBy(r, "id")(2)("c") == value.toInt, storedType + ": " + r.rows)
        }
    }

    // ------------------------------------------------ story: object-store-query-stray-files-error-text-fallback
    //
    // Gap 10 (Decision 1, as re-ruled after review round 1): a file that is
    // not of the format (README.md, a note) no longer fails the read: after a
    // failure that says a file is not of the format, `readPath` reads once
    // more with Spark's `pathGlobFilter` set to `*.parquet` / `*.orc`. No
    // retry when the file the failure names has a data-format ending of
    // either format in any letter case (`.parquet`, `.orc`, `.PARQUET`, ...):
    // the first error is answered, as on v1.63.0. A retry that answers says so
    // in `QueryResult.skippedFiles` (the non-hidden files the ending filter
    // left out; null, i.e. absent from the body, when no retry happened) and
    // in one WARN naming the location, the file and how many files were left
    // out.
    //
    // Failures observed with local Spark 3.5 (file:// paths) on v1.63.0:
    //  - Parquet, README.md sorts first: the plain `load` fails (schema
    //    inference reads its footer): SparkException "Job aborted due to
    //    stage failure: ..." <- SparkException "Exception thrown in
    //    awaitResult:" <- SparkException "[CANNOT_READ_FILE_FOOTER] Could not
    //    read footer for file: file:/.../README.md. Please ensure that the
    //    file is in either ORC or Parquet format. ..." <- RuntimeException
    //    "file:/.../README.md is not a Parquet file. Expected magic number at
    //    tail, but found [120, 120, 120, 120]".
    //  - Parquet, zzz.txt sorts last: `load` succeeds, the footer scan gives
    //    up, the row read fails: SparkException "Job aborted due to stage
    //    failure: ... java.lang.RuntimeException: file:/.../zzz.txt is not a
    //    Parquet file. ..." <- RuntimeException "file:/.../zzz.txt is not a
    //    Parquet file. Expected magic number at tail, but found [...]".
    //  - ORC, README.md first: `load` fails: SparkException
    //    "[CANNOT_READ_FILE_FOOTER] Could not read footer for file:
    //    file:/.../README.md. ..." <- org.apache.orc.FileFormatException
    //    "Malformed ORC file file:/.../README.md. Invalid postscript."
    //  - ORC, zzz.txt last: the row read fails: SparkException "Job aborted
    //    due to stage failure: ... org.apache.orc.FileFormatException:
    //    Malformed ORC file file:/.../zzz.txt. Invalid postscript." <-
    //    FileFormatException "Malformed ORC file ... Invalid postscript."
    //  - Only README.md, retried with the glob: AnalysisException
    //    "[UNABLE_TO_INFER_SCHEMA] Unable to infer schema for Parquet" (or ORC) --
    //    which `readFiles` answers as an empty result, so the retry must
    //    answer the FIRST read's error instead.
    //
    // Gap 12 (Decision 4, re-ruled to "remember only, no deadline"): the wide
    // read runs as on v1.63.0 (no time share, no watchdog). A wide read that
    // FAILED and was followed by the narrow read (not a not-of-format
    // failure, not a cancel) is remembered per location (format, path, stored
    // schema, data file count, newest modification time) with the limit L it
    // failed at, for 10 minutes. A later read goes straight to the narrow
    // read only when its limit is >= L; a smaller limit tries the wide read,
    // and a failure there lowers L.
    //
    // Seams:
    // {{{
    // // exist after c569243a (plain calls):
    // private[util] final class ReadStats(afterListing, beforeFooter,
    //     beforeWide: () => Unit = () => ()) { retried; wideSkipped; narrowReads }
    // // new (reached by reflection; each test fails naming the member):
    // case class QueryResult(..., snapshotTimestamp: String = null,
    //     skippedFiles: java.lang.Integer = null)            // null: no retry
    // private[util] var wideReadMemoClock: () => Long = () => System.currentTimeMillis()
    // private[util] val WideReadMemoTtlMs: Long = 600000L    // 10 minutes
    // // removed: readPath's deadlineNanos (no caller in these specs passes it)
    // }}}

    private def retried(st: ObjectStoreQueryUtil.ReadStats): Boolean = st.retried
    private def wideSkipped(st: ObjectStoreQueryUtil.ReadStats): Boolean = st.wideSkipped
    private def narrowReads(st: ObjectStoreQueryUtil.ReadStats): Int = st.narrowReads

    private def statsWithWide(beforeWide: () => Unit): ObjectStoreQueryUtil.ReadStats =
        new ObjectStoreQueryUtil.ReadStats(beforeWide = beforeWide)

    /** `QueryResult.skippedFiles` (added by the story); null when absent. */
    private def skippedFiles(r: ObjectStoreQueryUtil.QueryResult): java.lang.Integer = {
        val m = r.getClass.getMethods.find(m => m.getName == "skippedFiles" && m.getParameterCount == 0).getOrElse(
            fail("QueryResult has no member 'skippedFiles' (added by the story)")
        )
        m.invoke(r).asInstanceOf[java.lang.Integer]
    }

    private def utilMember(name: String, params: Int): java.lang.reflect.Method =
        ObjectStoreQueryUtil.getClass.getMethods.find(m => m.getName == name && m.getParameterCount == params).getOrElse(
            fail("ObjectStoreQueryUtil has no member '" + name + "' (added by the story)")
        )

    /** Runs `f` with the wide-read memo's clock at `now()`, then restores it. */
    private def withMemoClock[T](now: () => Long)(f: => T): T = {
        val get = utilMember("wideReadMemoClock", 0)
        val set = utilMember("wideReadMemoClock_$eq", 1)
        val saved = get.invoke(ObjectStoreQueryUtil)
        set.invoke(ObjectStoreQueryUtil, now)
        try f
        finally set.invoke(ObjectStoreQueryUtil, saved)
    }

    private def withWarns[T](f: => T): (T, List[String]) = {
        val root = org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[ch.qos.logback.classic.Logger]
        val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]()
        appender.start()
        root.addAppender(appender)
        try {
            val r = f
            (
                r,
                appender.list.asScala.toList
                    .filter(e => e.getLevel == ch.qos.logback.classic.Level.WARN && e.getLoggerName.startsWith("ai.datris.util.ObjectStoreQueryUtil"))
                    .map(_.getFormattedMessage)
            )
        } finally root.detachAppender(appender)
    }

    /** Warnings logged while `f` fails, and the failure. */
    private def failureWithWarns(f: => Any): (Throwable, List[String]) = {
        var thrown: Throwable = null
        val (_, warns) = withWarns {
            try { f; () }
            catch { case e: Exception => thrown = e }
        }
        assert(thrown != null, "expected the read to fail")
        (thrown, warns)
    }

    private def causeText(e: Throwable): String =
        Iterator.iterate(e)(_.getCause).takeWhile(_ != null).take(20).map(t => t.getClass.getName + ": " + t.getMessage).mkString("\n")

    private def dirOf(root: Path): java.nio.file.Path = root.resolve("data")

    private def writeStray(root: Path, name: String, body: String = "# read me\n" + ("notes " * 120)): Unit =
        Files.write(dirOf(root).resolve(name), body.getBytes(StandardCharsets.UTF_8))

    private def plainIds(out: String, fmt: String): List[Any] =
        spark.read.format(fmt).load(out).collect().map(_.getAs[Any]("id")).toList

    private def readWith(
        out: String,
        fmt: String,
        cfg: PipelineConfig,
        stats: ObjectStoreQueryUtil.ReadStats,
        limit: Int = 100
    ): ObjectStoreQueryUtil.QueryResult =
        ObjectStoreQueryUtil.readPath(spark, out, fmt, limit, None, null, ObjectStoreQueryUtil.readSchemaFor(cfg), stats = stats)

    /** A WARN that says how many files were left out: the number, then "file". */
    private def saysCount(w: String, n: Int): Boolean = ("""\b""" + n + """\b[^0-9]{0,60}\bfiles?\b""").r.findFirstIn(w).isDefined

    test("a README.md that sorts first does not fail the read: the data files' rows come back, for parquet and for orc") {
        for (fmt <- Seq("parquet", "orc")) {
            val (root, out) = newDir(fmt + "-readme-first")
            load(out, fmt, f1, Nil, "1,east,1.5", "2,west,2.5")
            writeStray(root, "README.md")
            val names =
                Files.list(dirOf(root)).iterator().asScala.map(_.getFileName.toString).filterNot(n => n.startsWith(".") || n.startsWith("_")).toList.sorted
            assert(names.head == "README.md", "README.md sorts first: " + names)
            val stats = new ObjectStoreQueryUtil.ReadStats()
            val (r, warns) = withWarns(readWith(out, fmt, config(fmt, f1), stats))
            assert(r.columns.asScala.toList == List("id", "region", "amount"), fmt + ": " + r.columns)
            assert(rowsBy(r, "id").keySet == Set(1, 2), fmt + ": " + r.rows)
            assert(rowsBy(r, "id")(1)("region") == "east", fmt)
            assert(retried(stats), fmt + ": the read was retried with the format's file ending")
            assert(skippedFiles(r) == Integer.valueOf(1), fmt + ": one file left out, got " + skippedFiles(r))
            // The retry's WARN names the location, the file and how many files
            // were left out; other lines may name the file too.
            val loc = root.getFileName.toString
            assert(
                warns.exists(w => w.contains(loc) && w.contains("README.md") && saysCount(w, 1)),
                fmt + ": a warning naming the location, README.md and the 1 file left out, got " + warns
            )
        }
    }

    test("a stray file that sorts last does not fail the read") {
        for (fmt <- Seq("parquet", "orc"); lim <- Seq(1, 100)) {
            val (root, out) = newDir(fmt + "-stray-last")
            load(out, fmt, f1, Nil, "1,east,1.5", "2,west,2.5")
            writeStray(root, "zzz.txt", "z" * 700)
            val stats = new ObjectStoreQueryUtil.ReadStats()
            val (r, warns) = withWarns(readWith(out, fmt, config(fmt, f1), stats, lim))
            assert(r.columns.asScala.toList == List("id", "region", "amount"), fmt + ": " + r.columns)
            assert(r.rows.size == math.min(lim, 2) && r.rows.asScala.forall(m => Set[Any](1, 2).contains(m.get("id"))), fmt + " limit " + lim + ": " + r.rows)
            if (lim == 100) {
                assert(retried(stats), fmt + ": retried with the format's file ending")
                assert(skippedFiles(r) == Integer.valueOf(1), fmt + ": " + skippedFiles(r))
                assert(warns.exists(_.contains(root.getFileName.toString)), fmt + ": a warning names the location: " + warns)
            }
        }
    }

    test("the footer scan's warning names the file it could not read, as on v1.63.0") {
        for (fmt <- Seq("parquet", "orc")) {
            val (root, out) = newDir(fmt + "-scan-warn")
            load(out, fmt, f1, Nil, "1,east,1.5")
            writeStray(root, "zzz-0001." + fmt, "not a data file at all " * 30)
            val stats = new ObjectStoreQueryUtil.ReadStats()
            val (_, warns) = failureWithWarns(readWith(out, fmt, config(fmt, f1), stats))
            assert(!retried(stats), fmt + ": a ." + fmt + " file is data: no retry, so the warning below is the scan's")
            assert(warns.exists(_.contains("zzz-0001." + fmt)), fmt + ": the scan's warning names the file: " + warns)
        }
    }

    test("a location with no stray file is read once, without the ending filter") {
        for (fmt <- Seq("parquet", "orc"); maxScan <- Seq(ObjectStoreQueryUtil.FileSchemaScanMaxFiles, 0)) {
            val (_, out) = newDir(fmt + "-clean")
            load(out, fmt, f1, Nil, "1,east,1.5", "2,west,2.5", "3,east,3.5")
            load(out, fmt, f1, Nil, "4,west,4.5")
            val (r, st) = readStats(out, fmt, config(fmt, f1), maxScan = maxScan)
            val label = fmt + " maxScan " + maxScan
            // the same columns, rows and order as the plain read, in one Spark read
            assert(r.columns.asScala.toList == List("id", "region", "amount"), label + ": " + r.columns)
            assert(r.rows.asScala.map(_.get("id")).toList == plainIds(out, fmt), label + ": " + r.rows)
            assert(st.dataReads == 1, label + ": one Spark read, got " + st.dataReads)
            assert(!retried(st), label + ": no retry")
            assert(narrowReads(st) == 0 && !wideSkipped(st), label)
            assert(skippedFiles(r) == null, label + ": no skippedFiles without a retry")
        }
    }

    test("a location of data files without the ending, and no stray file, reads as before") {
        for (fmt <- Seq("parquet", "orc")) {
            val (_, out) = newDir(fmt + "-no-ending")
            load(out, fmt, f1, Nil, "1,east,1.5")
            load(out, fmt, f1, Nil, "2,west,2.5")
            dataFiles(out).foreach(f => Files.move(f, f.resolveSibling(f.getFileName.toString.replace(".snappy." + fmt, "").replace("." + fmt, ""))))
            assert(dataFiles(out).forall(f => !f.getFileName.toString.endsWith("." + fmt)), dataFiles(out).toString)
            val (r, st) = readStats(out, fmt, config(fmt, f1))
            assert(rowsBy(r, "id").keySet == Set(1, 2), fmt + ": " + r.rows)
            assert(r.rows.asScala.map(_.get("id")).toSet == plainIds(out, fmt).toSet, fmt)
            assert(st.dataReads == 1, fmt + ": reads " + st.dataReads)
            assert(!retried(st), fmt + ": no retry")
            assert(skippedFiles(r) == null, fmt)
        }
    }

    test("a location whose only files are stray answers the first read's error, not an empty result") {
        for (fmt <- Seq("parquet", "orc")) {
            // Only a README.md.
            val (root, out) = newDir(fmt + "-only-stray")
            Files.createDirectories(dirOf(root))
            writeStray(root, "README.md")
            val e = intercept[Throwable](read(out, fmt, config(fmt, f1)))
            val text = causeText(e)
            assert(text.contains("README.md"), fmt + ": the first read's error names the file: " + text)
            assert(!text.contains("UNABLE_TO_INFER_SCHEMA"), fmt + ": not the retry's error: " + text)

            // Data files without the ending, and a stray file: the retry finds
            // no files, so the first read's error stands (backward compat).
            val (root2, out2) = newDir(fmt + "-no-ending-stray")
            load(out2, fmt, f1, Nil, "1,east,1.5")
            dataFiles(out2).foreach(f => Files.move(f, f.resolveSibling(f.getFileName.toString.replace(".snappy." + fmt, "").replace("." + fmt, ""))))
            writeStray(root2, "README.md")
            val e2 = intercept[Throwable](read(out2, fmt, config(fmt, f1)))
            val text2 = causeText(e2)
            assert(text2.contains("README.md") && !text2.contains("UNABLE_TO_INFER_SCHEMA"), fmt + ": " + text2)
        }
    }

    test("data files with the ending, a valid data file without it and a README: the retry answers the files with the ending, skippedFiles 2") {
        for (fmt <- Seq("parquet", "orc")) {
            val (root, out) = newDir(fmt + "-mixed-ending")
            load(out, fmt, f1, Nil, "9,north,9.5")
            dataFiles(out).foreach(f => Files.move(f, f.resolveSibling("data-no-ending-" + java.util.UUID.randomUUID())))
            load(out, fmt, f1, Nil, "1,east,1.5", "2,west,2.5")
            writeStray(root, "README.md")
            val stats = new ObjectStoreQueryUtil.ReadStats()
            val (r, warns) = withWarns(readWith(out, fmt, config(fmt, f1), stats))
            assert(retried(stats), fmt)
            assert(rowsBy(r, "id").keySet == Set(1, 2), fmt + ": only the files with the ending: " + r.rows)
            assert(skippedFiles(r) == Integer.valueOf(2), fmt + ": the file without the ending and README.md, got " + skippedFiles(r))
            assert(warns.exists(w => w.contains(root.getFileName.toString) && saysCount(w, 2)), fmt + ": the WARN says 2 files were left out: " + warns)
        }
    }

    /** The data files of one loader write of `rows` to a scratch location in `fmt`. */
    private def writtenFiles(fmt: String, rows: String*): List[java.nio.file.Path] = {
        val (_, tmp) = newDir(fmt + "-scratch")
        load(tmp, fmt, f1, Nil, rows: _*)
        dataFiles(tmp)
    }

    test("review round 2: the retry reads a data file of the pipeline's format whatever the letter case of its ending") {
        val (root, out) = newDir("parquet-upper-ending")
        load(out, "parquet", f1, Nil, "1,east,1.5", "2,west,2.5", "3,east,3.5")
        val upper = writtenFiles("parquet", (101 to 108).map(i => i + ",north," + i + ".5"): _*)
        upper.zipWithIndex.foreach { case (f, i) => Files.copy(f, dirOf(root).resolve("zDATA-" + i + ".PARQUET")) }
        writeStray(root, "README.md")
        val stats = new ObjectStoreQueryUtil.ReadStats()
        val r = readWith(out, "parquet", config("parquet", f1), stats)
        assert(retried(stats))
        assert(rowsBy(r, "id").keySet == (Set(1, 2, 3) ++ (101 to 108).toSet), "all 8 + 3 rows: " + r.rows)
        assert(skippedFiles(r) == Integer.valueOf(1), "only README.md is left out, got " + skippedFiles(r))
    }

    test("review round 2: files of the other format are left out by the retry and counted") {
        val (root, out) = newDir("orc-stale-parquet")
        load(out, "orc", f1, Nil, "1,east,1.5", "2,west,2.5", "3,east,3.5")
        Files.copy(writtenFiles("parquet", "9,north,9.5").head, dirOf(root).resolve("stale.parquet"))
        writeStray(root, "README.md")
        // Which unreadable file the read meets first depends on the listing
        // and on Spark's split order: if it names README.md the retry runs
        // and leaves out both files; if it names stale.parquet (a data
        // ending) that error is the answer, with no retry (ruling B1).
        val stats = new ObjectStoreQueryUtil.ReadStats()
        scala.util.Try(readWith(out, "orc", config("orc", f1), stats)) match {
            case scala.util.Success(r) =>
                assert(retried(stats))
                assert(rowsBy(r, "id").keySet == Set(1, 2, 3), r.rows)
                assert(skippedFiles(r) == Integer.valueOf(2), "stale.parquet and README.md, got " + skippedFiles(r))
            case scala.util.Failure(e) =>
                assert(!retried(stats), "a failure after the retry: " + causeText(e))
                assert(causeText(e).contains("stale.parquet"), causeText(e))
        }
        // Deterministic: a Parquet read infers its schema from the first file
        // in path order, README.md, so the retry runs; it leaves out
        // README.md and the ORC file.
        val (root2, out2) = newDir("parquet-stale-orc")
        load(out2, "parquet", f1, Nil, "1,east,1.5", "2,west,2.5", "3,east,3.5")
        Files.copy(writtenFiles("orc", "9,north,9.5").head, dirOf(root2).resolve("zz-stale.orc"))
        writeStray(root2, "README.md")
        val s2 = new ObjectStoreQueryUtil.ReadStats()
        val r2 = readWith(out2, "parquet", config("parquet", f1), s2)
        assert(retried(s2))
        assert(rowsBy(r2, "id").keySet == Set(1, 2, 3), r2.rows)
        assert(skippedFiles(r2) == Integer.valueOf(2), "zz-stale.orc and README.md, got " + skippedFiles(r2))
    }

    test("review round 2: skippedFiles counts only what Spark's read would have listed: a non-partition subfolder is not counted, partition subfolders are") {
        for (fmt <- Seq("parquet", "orc")) {
            val (root, out) = newDir(fmt + "-nested")
            load(out, fmt, f1, Nil, "1,east,1.5", "2,west,2.5")
            writeStray(root, "README.md")
            val archive = Files.createDirectories(dirOf(root).resolve("archive"))
            Files.write(archive.resolve("old1.csv"), "1,a\n".getBytes(StandardCharsets.UTF_8))
            Files.write(archive.resolve("old2.csv"), "2,b\n".getBytes(StandardCharsets.UTF_8))
            Files.copy(writtenFiles(fmt, "7,south,7.5").head, archive.resolve("nested." + fmt))
            val stats = new ObjectStoreQueryUtil.ReadStats()
            val (r, warns) = withWarns(readWith(out, fmt, config(fmt, f1), stats))
            assert(retried(stats), fmt)
            assert(rowsBy(r, "id").keySet == Set(1, 2), fmt + ": " + r.rows)
            assert(skippedFiles(r) == Integer.valueOf(1), fmt + ": only README.md; archive/ is read by neither read, got " + skippedFiles(r))
            assert(warns.exists(w => w.contains(root.getFileName.toString) && saysCount(w, 1)), fmt + ": " + warns)

            val (proot, pout) = newDir(fmt + "-nested-partitioned")
            load(pout, fmt, f1, Seq("region"), "1,east,1.5", "2,west,2.5")
            writeStray(proot, "README.md")
            Files.write(dirOf(proot).resolve("region=east").resolve("notes.txt"), ("notes " * 100).getBytes(StandardCharsets.UTF_8))
            val ps = new ObjectStoreQueryUtil.ReadStats()
            val pr = readWith(pout, fmt, config(fmt, f1), ps)
            assert(retried(ps), fmt + " partitioned")
            assert(rowsBy(pr, "id").keySet == Set(1, 2), fmt + " partitioned: " + pr.rows)
            assert(skippedFiles(pr) == Integer.valueOf(2), fmt + " partitioned: README.md and region=east/notes.txt, got " + skippedFiles(pr))
        }
    }

    test("no retry when the file the failure names has a data-format ending (either format, any letter case): the first error is answered") {
        // A Parquet location holding only ORC data files.
        val (_, orcOnly) = newDir("parquet-holding-orc")
        load(orcOnly, "orc", f1, Nil, "1,east,1.5", "2,west,2.5")
        val s1 = new ObjectStoreQueryUtil.ReadStats()
        val e1 = intercept[Throwable](readWith(orcOnly, "parquet", config("parquet", f1), s1))
        assert(causeText(e1).contains(".orc"), causeText(e1))
        assert(!retried(s1), "a .orc file is data: no retry")

        // A Parquet location whose fileFormat was switched without clearing
        // the prefix: Parquet and ORC files.
        val (_, switched) = newDir("parquet-and-orc")
        load(switched, "parquet", f1, Nil, "1,east,1.5")
        load(switched, "orc", f1, Nil, "2,west,2.5")
        val s2 = new ObjectStoreQueryUtil.ReadStats()
        val r2 = scala.util.Try(readWith(switched, "parquet", config("parquet", f1), s2))
        assert(r2.isFailure, "files of both formats still fail, as on v1.63.0, got " + r2.map(_.rows))
        assert(!retried(s2), "no retry")

        // The same for an ORC location holding a Parquet file.
        val (_, orcSwitched) = newDir("orc-and-parquet")
        load(orcSwitched, "orc", f1, Nil, "1,east,1.5")
        load(orcSwitched, "parquet", f1, Nil, "2,west,2.5")
        val s3 = new ObjectStoreQueryUtil.ReadStats()
        assert(scala.util.Try(readWith(orcSwitched, "orc", config("orc", f1), s3)).isFailure, "orc + parquet still fails")
        assert(!retried(s3), "no retry")

        // A corrupt data file whose ending is upper case.
        for (fmt <- Seq("parquet", "orc")) {
            val (root, out) = newDir(fmt + "-corrupt-upper")
            load(out, fmt, f1, Nil, "1,east,1.5", "2,west,2.5")
            writeStray(root, "zzz-0002." + fmt.toUpperCase, "not a data file at all " * 30)
            val s = new ObjectStoreQueryUtil.ReadStats()
            val r = scala.util.Try(readWith(out, fmt, config(fmt, f1), s))
            assert(r.isFailure, fmt + ": a corrupt ." + fmt.toUpperCase + " file fails the read, got " + r.map(_.rows))
            assert(!retried(s), fmt + ": no retry")
        }
    }

    test("a hidden file (_SUCCESS, .crc) is skipped as before") {
        for (fmt <- Seq("parquet", "orc")) {
            val (root, out) = newDir(fmt + "-hidden")
            load(out, fmt, f1, Nil, "1,east,1.5", "2,west,2.5")
            val names = Files.list(dirOf(root)).iterator().asScala.map(_.getFileName.toString).toList
            assert(
                names.contains("_SUCCESS") && names.exists(n => n.startsWith(".") && n.endsWith(".crc")),
                "the writer left _SUCCESS and .crc files: " + names
            )
            writeStray(root, "_notes", "not data " * 100)
            writeStray(root, ".DS_Store", "not data " * 100)
            val (r, st) = readStats(out, fmt, config(fmt, f1))
            assert(rowsBy(r, "id").keySet == Set(1, 2), fmt + ": " + r.rows)
            assert(st.dataReads == 1, fmt + ": reads " + st.dataReads)
            assert(!retried(st), fmt + ": hidden files need no retry")
            assert(skippedFiles(r) == null, fmt)
        }
    }

    /** A location above the scan cap (maxScan = 0) whose stored schema has a
      * column the sampled file lacks, so the wide read runs. */
    private def wideLocation(fmt: String, label: String): (Path, String, PipelineConfig) = {
        val (root, out) = newDir(fmt + "-" + label)
        load(out, fmt, f1, Nil, "1,east,1.5")
        load(out, fmt, f1, Nil, "2,west,2.5")
        (root, out, config(fmt, f1 :+ SchemaField("extra", "string")))
    }

    private def readWide(
        out: String,
        fmt: String,
        cfg: PipelineConfig,
        stats: ObjectStoreQueryUtil.ReadStats,
        limit: Int = 100,
        cancelled: java.util.concurrent.atomic.AtomicBoolean = new java.util.concurrent.atomic.AtomicBoolean(false)
    ): ObjectStoreQueryUtil.QueryResult =
        ObjectStoreQueryUtil.readPath(spark, out, fmt, limit, None, null, ObjectStoreQueryUtil.readSchemaFor(cfg), 0, stats, cancelled = cancelled)

    private def wideFails(count: () => Unit): ObjectStoreQueryUtil.ReadStats =
        statsWithWide(() => { count(); throw new IllegalStateException("simulated wide-read failure") })

    test("a wide read that fails is followed by the narrow read, and the next query of the same location goes straight to the narrow read") {
        for (fmt <- Seq("parquet", "orc")) {
            val (_, out, cfg) = wideLocation(fmt, "wide-fails")
            // Without a failure the wide read answers, with the stored column.
            val (_, okOut, okCfg) = wideLocation(fmt, "wide-ok")
            val ok = statsWithWide(() => ())
            val okR = readWide(okOut, fmt, okCfg, ok)
            assert(okR.columns.asScala.toList == List("id", "region", "amount", "extra"), fmt + ": " + okR.columns)
            assert(narrowReads(ok) == 0 && !wideSkipped(ok) && ok.dataReads == 1, fmt + ": no extra read when the wide read answers")

            var attempts = 0
            val failing = wideFails(() => attempts += 1)
            val r1 = readWide(out, fmt, cfg, failing)
            assert(attempts == 1, fmt + ": the wide read ran once")
            assert(narrowReads(failing) == 1, fmt + ": then the narrow read")
            assert(r1.columns.asScala.toList == List("id", "region", "amount") && rowsBy(r1, "id").keySet == Set(1, 2), fmt + ": " + r1.rows)

            val second = statsWithWide(() => { attempts += 1; () })
            val r2 = readWide(out, fmt, cfg, second)
            assert(attempts == 1, fmt + ": the next query did not try the wide read again")
            assert(wideSkipped(second) && narrowReads(second) == 1 && second.dataReads == 1, fmt + ": straight to the narrow read, one Spark read")
            assert(r2.columns == r1.columns && rowsBy(r2, "id").keySet == Set(1, 2), fmt + ": " + r2.rows)
        }
    }

    test(
        "a remembered wide-read failure sends a later read straight to narrow only at a limit >= the one it failed at; a failure at a smaller limit lowers it"
    ) {
        val fmt = "parquet"
        val (_, out, cfg) = wideLocation(fmt, "wide-limits")
        var attempts = 0
        readWide(out, fmt, cfg, wideFails(() => attempts += 1), limit = 50)
        assert(attempts == 1)
        val at100 = statsWithWide(() => attempts += 1)
        readWide(out, fmt, cfg, at100, limit = 100)
        assert(attempts == 1 && wideSkipped(at100), "limit 100 >= 50: straight to narrow")
        val atMax = statsWithWide(() => attempts += 1)
        readWide(out, fmt, cfg, atMax, limit = Int.MaxValue)
        assert(attempts == 1 && wideSkipped(atMax), "the largest limit: straight to narrow")
        val at50 = statsWithWide(() => attempts += 1)
        readWide(out, fmt, cfg, at50, limit = 50)
        assert(attempts == 1 && wideSkipped(at50), "the same limit: straight to narrow")

        // A smaller limit tries the wide read as on v1.63.0; it fails there too.
        val at10 = wideFails(() => attempts += 1)
        val r10 = readWide(out, fmt, cfg, at10, limit = 10)
        assert(attempts == 2 && !wideSkipped(at10) && narrowReads(at10) == 1, "limit 10 < 50: the wide read is tried, attempts " + attempts)
        assert(rowsBy(r10, "id").keySet == Set(1, 2), r10.rows)
        // The remembered limit is now 10.
        val at20 = statsWithWide(() => attempts += 1)
        readWide(out, fmt, cfg, at20, limit = 20)
        assert(attempts == 2 && wideSkipped(at20), "limit 20 >= the lowered 10: straight to narrow")
        val at5 = statsWithWide(() => attempts += 1)
        val r5 = readWide(out, fmt, cfg, at5, limit = 5)
        assert(attempts == 3 && !wideSkipped(at5) && narrowReads(at5) == 0, "limit 5 < 10: the wide read is tried and answers")
        assert(r5.columns.asScala.toList == List("id", "region", "amount", "extra"), r5.columns)
    }

    test("a remembered wide-read failure expires after 10 minutes") {
        val fmt = "parquet"
        val (_, out, cfg) = wideLocation(fmt, "wide-expiry")
        val ttl = utilMember("WideReadMemoTtlMs", 0).invoke(ObjectStoreQueryUtil).asInstanceOf[Long]
        assert(ttl == 10L * 60L * 1000L, "10 minutes, got " + ttl)
        @volatile var now = 1000000000000L
        withMemoClock(() => now) {
            var attempts = 0
            readWide(out, fmt, cfg, wideFails(() => attempts += 1))
            assert(attempts == 1)
            now += ttl - 1000L
            val before = statsWithWide(() => attempts += 1)
            readWide(out, fmt, cfg, before)
            assert(attempts == 1 && wideSkipped(before), "still remembered just before 10 minutes")
            now += 2000L
            val after = statsWithWide(() => attempts += 1)
            val r = readWide(out, fmt, cfg, after)
            assert(attempts == 2 && !wideSkipped(after), "expired: the wide read is tried again")
            assert(r.columns.asScala.toList == List("id", "region", "amount", "extra"), r.columns)
        }
    }

    test("a wide read that fails because a file is not of the format is not remembered") {
        val fmt = "parquet"
        val (_, out, cfg) = wideLocation(fmt, "wide-not-of-format")
        var attempts = 0
        val notData = statsWithWide(() => {
            attempts += 1; throw new RuntimeException("file:/tmp/x/zzz.txt is not a Parquet file. Expected magic number at tail")
        })
        scala.util.Try(readWide(out, fmt, cfg, notData))
        assert(attempts == 1)
        val next = statsWithWide(() => attempts += 1)
        readWide(out, fmt, cfg, next)
        assert(attempts == 2 && !wideSkipped(next), "not remembered: the wide read is tried again")
    }

    test("the query's own cancel stops the wide read, no narrow read follows, and the cancelled wide read is not remembered") {
        val fmt = "parquet"
        val (_, out, cfg) = wideLocation(fmt, "wide-query-cancel")
        // As `query` does on its timeout: the `cancelled` flag and cancelJobGroup.
        val group = "objectstore-query-spec-" + java.util.UUID.randomUUID()
        val cancelled = new java.util.concurrent.atomic.AtomicBoolean(false)
        val stuck = statsWithWide(() => { spark.sparkContext.parallelize(Seq(1), 1).map(ObjectStoreQueryReadSpecSlowTask.block).collect(); () })
        val canceller = new Thread(() => {
            Thread.sleep(1500)
            cancelled.set(true)
            spark.sparkContext.cancelJobGroup(group)
        })
        spark.sparkContext.setJobGroup(group, "spec", interruptOnCancel = true)
        val t1 = System.nanoTime()
        try {
            canceller.start()
            intercept[Throwable](readWide(out, fmt, cfg, stuck, cancelled = cancelled))
        } finally {
            spark.sparkContext.clearJobGroup()
            canceller.join()
        }
        val took = (System.nanoTime() - t1) / 1000000L
        assert(took < 15000, "the query's cancel did not stop the wide read: took " + took + " ms")
        assert(narrowReads(stuck) == 0, "no narrow read after the query was cancelled")
        var attempts = 0
        val next = statsWithWide(() => attempts += 1)
        readWide(out, fmt, cfg, next)
        assert(attempts == 1 && !wideSkipped(next), "a cancelled wide read is not remembered")
    }

    test("a location whose files changed (count or newest time) tries the wide read again") {
        for (fmt <- Seq("parquet", "orc")) {
            val (_, out, cfg) = wideLocation(fmt, "wide-changed")
            var attempts = 0
            def failing = wideFails(() => attempts += 1)
            readWide(out, fmt, cfg, failing)
            assert(attempts == 1, fmt)
            readWide(out, fmt, cfg, failing)
            assert(attempts == 1, fmt + ": unchanged location: remembered")

            // A changed stored schema.
            readWide(out, fmt, config(fmt, f1 ++ List(SchemaField("extra", "string"), SchemaField("extra2", "string"))), failing)
            assert(attempts == 2, fmt + ": a changed stored schema: the wide read is tried again")

            // One more data file: the count changed.
            load(out, fmt, f1, Nil, "3,east,3.5")
            val r = readWide(out, fmt, cfg, failing)
            assert(attempts == 3, fmt + ": a new file: the wide read is tried again")
            assert(rowsBy(r, "id").keySet == Set(1, 2, 3), fmt + ": " + r.rows)
            readWide(out, fmt, cfg, failing)
            assert(attempts == 3, fmt + ": remembered again")

            // Same files, one rewritten later: the newest time changed.
            val f = dataFiles(out).head
            Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(Files.getLastModifiedTime(f).toMillis + 120000))
            val passing = statsWithWide(() => { attempts += 1; () })
            val r2 = readWide(out, fmt, cfg, passing)
            assert(attempts == 4, fmt + ": a newer file: the wide read is tried again")
            assert(!wideSkipped(passing) && narrowReads(passing) == 0, fmt)
            assert(r2.columns.asScala.toList == List("id", "region", "amount", "extra"), fmt + ": " + r2.columns)
        }
    }
}

/** A Spark task that runs until its job is cancelled (at most 30 s). A
  * top-level object so the closure does not capture the spec. */
object ObjectStoreQueryReadSpecSlowTask {
    def block(i: Int): Int = {
        val ctx = org.apache.spark.TaskContext.get()
        val until = System.currentTimeMillis() + 30000L
        try while (System.currentTimeMillis() < until && (ctx == null || !ctx.isInterrupted())) Thread.sleep(20)
        catch { case _: InterruptedException => () }
        i
    }
}
