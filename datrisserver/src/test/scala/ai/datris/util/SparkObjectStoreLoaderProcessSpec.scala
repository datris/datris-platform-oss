package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.controller.UploadLaneProbe
import ai.datris.model._
import ai.datris.testsupport.GlobalStateFixture
import org.apache.spark.sql.{DataFrame, SparkSession}
import org.scalatest.{BeforeAndAfterAll, BeforeAndAfterEach}
import org.scalatest.funsuite.AnyFunSuite

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.collection.JavaConverters._
import scala.collection.mutable.ListBuffer

/** Object store load end to end: a real CSV through ingest (the file lane,
  * `DataUtil.read`, and the upload lane, `UploadLaneProbe.stage`), staging and
  * `SparkObjectStoreLoader.process()` to files on disk, read back
  * (plans/stories/object-store-loader-process-spec.md, matrix M1-M12).
  *
  * The loader is built with the four test collaborators of the story's
  * Decision 1 (this spec's Spark session, a `file:` output location under a
  * temp root, a recording catalog prepare returning
  * `IcebergRestSession.Inactive`, a recording notification publish), through
  * the seam
  *
  * {{{
  * object SparkObjectStoreLoader {
  *     private[util] case class Collaborators(
  *         spark: () => SparkSession,                                         // default SparkSessionManager.getOrCreate()
  *         outputLocation: (String, String) => String,                        // default defaultOutputLocation
  *         prepare: (JobContext, String, Boolean) => IcebergRestSession.Plan, // default IcebergRestSession.prepare
  *         publish: (String, Map[String, String]) => Unit                     // (json, attributes); default
  *                                                                            // NotificationUtil.add(DatrisEnvironment.current.pipelineTopic, json, attributes)
  *     )
  *     private[util] def defaultOutputLocation(bucket: String, prefixKey: String): String // "s3a://" + bucket + "/" + prefixKey
  * }
  * class SparkObjectStoreLoader(jobContext: JobContext, collaborators: SparkObjectStoreLoader.Collaborators) {
  *     def this(jobContext: JobContext) = this(jobContext, <the defaults>)
  * }
  * }}}
  *
  * reached by reflection ([[Seam]]) until it exists, so this spec compiles on
  * a tree without it and every row fails with "seam missing". Once the seam
  * lands, [[Seam]] may be replaced by direct calls. */
class SparkObjectStoreLoaderProcessSpec extends AnyFunSuite with BeforeAndAfterAll with BeforeAndAfterEach with GlobalStateFixture {

    private val root: Path = Files.createTempDirectory("os-loader-process-spec")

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
        tempDir = root.resolve("staging").toString
    )

    private var spark: SparkSession = _

    override def beforeAll(): Unit =
        spark = SparkSession.builder()
            .master("local[1]")
            .appName("SparkObjectStoreLoaderProcessSpec")
            .config("spark.ui.enabled", "false")
            .config("spark.sql.shuffle.partitions", "1")
            .config("spark.sql.extensions", "org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions")
            .config("spark.sql.catalog.datris", "org.apache.iceberg.spark.SparkCatalog")
            .config("spark.sql.catalog.datris.type", "hadoop")
            .config("spark.sql.catalog.datris.warehouse", root.resolve("warehouse").toUri.toString)
            .getOrCreate()

    override def afterAll(): Unit = {
        if (spark != null) spark.stop()
        deleteTree(root)
    }

    override def beforeEach(): Unit = GlobalStateFixture.installEnv(env)

    // ---- the seam, by reflection ---------------------------------------------

    private object Seam {
        private val CollaboratorsClass = "ai.datris.util.SparkObjectStoreLoader$Collaborators"

        def collaborators(
            sparkFn: () => SparkSession,
            outputLocation: (String, String) => String,
            prepare: (JobContext, String, Boolean) => IcebergRestSession.Plan,
            publish: (String, Map[String, String]) => Unit
        ): AnyRef = {
            val cls =
                try Class.forName(CollaboratorsClass)
                catch {
                    case _: ClassNotFoundException =>
                        fail(
                            "seam missing: SparkObjectStoreLoader.Collaborators(spark: () => SparkSession, outputLocation: (String, String) => String, " +
                                "prepare: (JobContext, String, Boolean) => IcebergRestSession.Plan, publish: (String, Map[String, String]) => Unit)"
                        )
                }
            val ctor = cls.getConstructors.find(_.getParameterCount == 4).getOrElse(
                fail("seam shape: Collaborators must have a 4-argument constructor (spark, outputLocation, prepare, publish); has " +
                    cls.getConstructors.map(_.getParameterTypes.map(_.getSimpleName).mkString("(", ", ", ")")).mkString(" "))
            )
            val expected =
                Seq(classOf[scala.Function0[_]], classOf[scala.Function2[_, _, _]], classOf[scala.Function3[_, _, _, _]], classOf[scala.Function2[_, _, _]])
            assert(ctor.getParameterTypes.toSeq == expected, "seam shape: Collaborators(Function0, Function2, Function3, Function2)")
            construct(ctor, sparkFn, outputLocation, prepare, publish)
        }

        def loader(ctx: JobContext, collaborators: AnyRef): SparkObjectStoreLoader = {
            val ctor = classOf[SparkObjectStoreLoader].getConstructors
                .find(c => c.getParameterCount == 2 && c.getParameterTypes()(0) == classOf[JobContext] && c.getParameterTypes()(1) == collaborators.getClass)
                .getOrElse(fail("seam missing: new SparkObjectStoreLoader(jobContext: JobContext, collaborators: SparkObjectStoreLoader.Collaborators)"))
            construct(ctor, ctx, collaborators).asInstanceOf[SparkObjectStoreLoader]
        }

        def defaultOutputLocation(bucket: String, prefixKey: String): String = {
            val module = Class.forName("ai.datris.util.SparkObjectStoreLoader$").getField("MODULE$").get(null)
            val m =
                try module.getClass.getMethod("defaultOutputLocation", classOf[String], classOf[String])
                catch {
                    case _: NoSuchMethodException =>
                        fail("seam missing: SparkObjectStoreLoader.defaultOutputLocation(bucket: String, prefixKey: String): String")
                }
            try m.invoke(module, bucket, prefixKey).asInstanceOf[String]
            catch { case e: java.lang.reflect.InvocationTargetException => throw e.getCause }
        }

        private def construct(ctor: java.lang.reflect.Constructor[_], args: AnyRef*): AnyRef =
            try ctor.newInstance(args: _*).asInstanceOf[AnyRef]
            catch { case e: java.lang.reflect.InvocationTargetException => throw e.getCause }
    }

    // ---- fixtures ------------------------------------------------------------

    private class Status extends StatusUtil {
        val events: ListBuffer[String] = ListBuffer[String]()
        override def overrideProcessName(processName: String): Unit = ()
        override def info(state: String, description: String): Unit = events.synchronized(events += description)
        override def warn(state: String, description: String): Unit = events.synchronized(events += description)
        override def error(state: String, description: String): Unit = events.synchronized(events += description)
        def lines: List[String] = events.synchronized(events.toList)
    }

    sealed trait Lane
    case object FileLane extends Lane { override def toString = "file lane" }
    case object UploadLane extends Lane { override def toString = "upload lane" }
    private val bothLanes = Seq(FileLane, UploadLane)

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](java.util.Arrays.asList(xs: _*))
    private def jfields(fs: Seq[SchemaField]): java.util.List[SchemaField] = new java.util.ArrayList[SchemaField](fs.asJava)

    private val cityFields = List(SchemaField("id", "int"), SchemaField("name", "string"), SchemaField("city", "string"))

    private def config(os: ObjectStore, dest: List[SchemaField] = cityFields, name: String = "os_process"): PipelineConfig =
        PipelineConfig(
            name = name,
            source = Source(
                schemaProperties = SchemaProperties("db", jfields(dest.map(f => SchemaField(f.name, "string")))),
                fileAttributes = FileAttributes(csvAttributes = CsvAttributes())
            ),
            destination = Destination(schemaProperties = SchemaProperties("db", jfields(dest)), objectStore = os)
        )

    private def os(
        fmt: String,
        mode: String = null,
        partitionBy: java.util.List[String] = null,
        deleteBeforeWrite: Boolean = false,
        keyFields: java.util.List[String] = null
    ): ObjectStore =
        ObjectStore(
            prefixKey = "os_process",
            fileFormat = fmt,
            writeMode = mode,
            partitionBy = partitionBy,
            deleteBeforeWrite = deleteBeforeWrite,
            keyFields = keyFields
        )

    private val fullCsv = "id,name,city\n1,alice,paris\n2,bob,rome\n"
    private val shortCsv = "id,name\n3,carol\n4,dave\n" // lacks city
    private val reorderedCsv = "city,id,name\nlisbon,5,erin\noslo,6,frank\n"

    /** One destination: a temp directory the output location points into. */
    private class Dest(label: String) {
        val dir: Path = Files.createTempDirectory(root, "dest-" + label.replaceAll("[^A-Za-z0-9]", "_") + "-")
        val locationCalls: ListBuffer[(String, String)] = ListBuffer[(String, String)]()
        def locationFor(bucket: String, prefixKey: String): String = {
            locationCalls += ((bucket, prefixKey))
            "file://" + dir.resolve(bucket).resolve(prefixKey).toAbsolutePath.toString
        }

        /** What the loader writes to for the fixture's prefix in the `test` environment. */
        def location: String = "file://" + dir.resolve("test-data").resolve("os_process").toAbsolutePath.toString
        def path: Path = dir.resolve("test-data").resolve("os_process")
    }

    case class PrepareCall(location: String, deleteBeforeWrite: Boolean, eventsBefore: Int)

    case class Outcome(
        header: List[String],
        events: List[String],
        notifications: List[(String, Map[String, String])],
        prepareCalls: List[PrepareCall],
        failure: Option[Throwable],
        loaderBuilt: Boolean
    ) {
        def endLine: Option[String] = events.lastOption.filter(_.startsWith("Process completed"))
        def failureMessage: String = failure.map(e => String.valueOf(e.getMessage)).getOrElse("<no failure>")
    }

    /** Runs `body` under one staging token; the run's staged files go afterwards. */
    private def inRun[T](body: => T): T = {
        val token = "os-process-" + java.util.UUID.randomUUID().toString
        try StagingArea.withToken(token)(body)
        finally StagingArea.delete(token)
    }

    private def ctx(cfg: PipelineConfig, data: Data, status: StatusUtil): JobContext =
        JobContext(
            pipelineToken = "os-process-token",
            metadata = PipelineMetadata(cfg.name, "rows.csv", "/tmp/rows.csv", "pub-1", bulkUpload = false),
            data = data,
            config = cfg,
            pipelineProperties = null,
            state = null,
            thread = null,
            statusUtil = status
        )

    /** `data` through `new SparkObjectStoreLoader(ctx, <test collaborators>).process()`. */
    private def runLoader(
        cfg: PipelineConfig,
        data: Data,
        dest: Dest,
        status: Status = new Status,
        prepareHook: (JobContext, String, Boolean) => Unit = (_, _, _) => ()
    ): Outcome = {
        val notifications = ListBuffer[(String, Map[String, String])]()
        val prepares = ListBuffer[PrepareCall]()
        val collaborators = Seam.collaborators(
            () => spark,
            (b, p) => dest.locationFor(b, p),
            (c, loc, del) => {
                prepares += PrepareCall(loc, del, status.lines.size)
                prepareHook(c, loc, del)
                IcebergRestSession.Inactive
            },
            (json, attrs) => notifications += ((json, attrs))
        )
        val loader = Seam.loader(ctx(cfg, data, status), collaborators)
        val failure =
            try { loader.process(); None }
            catch { case e: Exception => Some(e) }
        Outcome(Option(data.header).getOrElse(Nil), status.lines, notifications.toList, prepares.toList, failure, loaderBuilt = true)
    }

    /** One file through `lane`'s ingest read, staging and the loader. An
      * ingest refusal is returned as the failure with `loaderBuilt` false. */
    private def runThroughLoader(
        lane: Lane,
        cfg: PipelineConfig,
        csv: String,
        dest: Dest,
        prepareHook: (JobContext, String, Boolean) => Unit = (_, _, _) => (),
        afterLoad: Data => Unit = _ => ()
    ): Outcome =
        inRun {
            val status = new Status
            val ingested =
                try Right(ingest(lane, cfg, csv, status))
                catch { case e: DatrisException => Left(e) }
            ingested match {
                case Left(e) => Outcome(Nil, status.lines, Nil, Nil, Some(e), loaderBuilt = false)
                case Right((data, evolved)) =>
                    val outcome = runLoader(evolved, data, dest, status, prepareHook)
                    // Still inside the run: the staged file's directory is there to inspect.
                    afterLoad(data)
                    outcome
            }
        }

    private def ingest(lane: Lane, cfg: PipelineConfig, csv: String, status: StatusUtil): (Data, PipelineConfig) = lane match {
        case FileLane =>
            val bytes = csv.getBytes(StandardCharsets.UTF_8)
            DataUtil.read(List("s3://raw/os_process/f.csv"), _ => new ByteArrayInputStream(bytes), bytes.length.toLong, cfg, status)
        case UploadLane => UploadLaneProbe.stage(csv, cfg, status)
    }

    private def ok(o: Outcome, what: String): Outcome = {
        o.failure.foreach(e => fail(what + " failed: " + e.getClass.getName + ": " + e.getMessage + "\nstatus: " + o.events.mkString("\n  "), e))
        o
    }

    // ---- read-back -----------------------------------------------------------

    private def rowsOf(df: DataFrame): List[List[Any]] =
        df.select("id", "name", "city").collect().toList.map(_.toSeq.toList).sortBy(_.head.asInstanceOf[Int])

    private def readBack(fmt: String, dest: Dest): List[List[Any]] = rowsOf(spark.read.format(fmt).load(dest.location))

    /** Every file under the destination with its size and modification time. */
    private def listing(dest: Dest): List[(String, Long, Long)] =
        if (!Files.exists(dest.dir)) Nil
        else {
            val s = Files.walk(dest.dir)
            try s.iterator().asScala.filter(Files.isRegularFile(_)).map(p =>
                    (dest.dir.relativize(p).toString, Files.size(p), Files.getLastModifiedTime(p).toMillis)
                ).toList.sorted
            finally s.close()
        }

    private def deleteTree(p: Path): Unit =
        if (Files.exists(p)) {
            val s = Files.walk(p)
            try s.iterator().asScala.toList.reverse.foreach(f => Files.deleteIfExists(f))
            finally s.close()
        }

    private def stage(name: String, lines: Seq[String]): String = {
        val dir = Files.createDirectories(root.resolve("built"))
        val f = Files.createTempFile(dir, name, ".csv")
        Files.write(f, lines.mkString("\n").getBytes(StandardCharsets.UTF_8))
        f.toAbsolutePath.toString
    }

    private val RefusalTail = "Nothing was written to the object store"

    // ==========================================================================
    // The default output location
    // ==========================================================================

    test("the default output location is s3a://<bucket>/<prefix>") {
        assert(Seam.defaultOutputLocation("test-data", "os_process") == "s3a://test-data/os_process")
        assert(Seam.defaultOutputLocation("my-bucket", "a/b/c") == "s3a://my-bucket/a/b/c")
    }

    // ==========================================================================
    // M1: both lanes, parquet and orc, append: a full file, then one lacking city
    // ==========================================================================

    test("M1: both lanes, parquet and orc, append: a file lacking city loads with city null, reports it, and notifies once without a snapshot") {
        for (lane <- bothLanes; fmt <- Seq("parquet", "orc")) {
            val what = s"$lane $fmt"
            val dest = new Dest("m1-" + what)
            val cfg = config(os(fmt, "append"))
            val first = ok(runThroughLoader(lane, cfg, fullCsv, dest), what + " first")
            assert(dest.locationCalls.head == (("test-data", "os_process")), what + ": the location is asked for the bucket and prefix")
            assert(first.endLine.contains("Process completed, wrote 2 rows to " + dest.location), what + ": " + first.events)
            val second = ok(runThroughLoader(lane, cfg, shortCsv, dest), what + " second")
            assert(second.events.contains("CSV is missing columns (will be NULL in destination): city"), what + ": " + second.events)
            assert(second.events.last == "Process completed, wrote 2 rows to " + dest.location, what + ": " + second.events)
            assert(second.notifications.size == 1, what + ": " + second.notifications)
            val attrs = second.notifications.head._2
            assert(attrs.get("destination").contains("objectStore"), what + ": " + attrs)
            assert(!attrs.contains("snapshotId"), what + ": " + attrs)
            assert(
                readBack(fmt, dest) == List(List(1, "alice", "paris"), List(2, "bob", "rome"), List(3, "carol", null), List(4, "dave", null)),
                what
            )
        }
    }

    // ==========================================================================
    // M2: both lanes, parquet: header and rows equal lane to lane
    // ==========================================================================

    test("M2: both lanes, parquet: Data.header and the rows on disk are equal lane to lane for a full, a short and a reordered file") {
        for ((csv, label) <- Seq(fullCsv -> "full", shortCsv -> "lacking city", reorderedCsv -> "reordered")) {
            val byLane = bothLanes.map { lane =>
                val dest = new Dest("m2-" + label + "-" + lane)
                val o = ok(runThroughLoader(lane, config(os("parquet", "append")), csv, dest), s"$lane $label")
                lane -> ((o.header, readBack("parquet", dest)))
            }.toMap
            assert(byLane(FileLane)._1 == byLane(UploadLane)._1, label + ": Data.header differs lane to lane: " + byLane)
            assert(byLane(FileLane)._2 == byLane(UploadLane)._2, label + ": rows on disk differ lane to lane: " + byLane)
            assert(byLane(FileLane)._2.nonEmpty, label)
        }
    }

    // ==========================================================================
    // M3: both lanes, parquet and orc, partitionBy city
    // ==========================================================================

    test("M3: both lanes, parquet and orc, partitionBy city: one folder per city, and the partitioning line precedes the write line") {
        for (lane <- bothLanes; fmt <- Seq("parquet", "orc")) {
            val what = s"$lane $fmt"
            val dest = new Dest("m3-" + what)
            val o = ok(runThroughLoader(lane, config(os(fmt, "append", partitionBy = jl("city"))), fullCsv, dest), what)
            val folders = Files.list(dest.path).iterator().asScala.filter(Files.isDirectory(_)).map(_.getFileName.toString).toSet
            assert(folders == Set("city=paris", "city=rome"), what + ": " + folders)
            val partitioning = o.events.indexOf("Partitioning by: city")
            val writing = o.events.indexOf("Writing " + fmt + " to: " + dest.location)
            assert(partitioning >= 0 && writing > partitioning, what + ": " + o.events)
        }
    }

    // ==========================================================================
    // M4: both lanes, parquet, partitionBy city, data already loaded
    // ==========================================================================

    test("M4: both lanes, parquet, partitionBy city, data loaded: a file lacking city is refused at ingest, the loader never built, the files unchanged") {
        for (lane <- bothLanes) {
            val dest = new Dest("m4-" + lane)
            val cfg = config(os("parquet", "append", partitionBy = jl("city")))
            ok(runThroughLoader(lane, cfg, fullCsv, dest), lane + " first")
            val before = listing(dest)
            assert(before.nonEmpty, lane.toString)
            val o = runThroughLoader(lane, cfg, shortCsv, dest)
            assert(o.failureMessage.contains("CSV is missing required partition column(s): city"), lane + ": " + o.failureMessage)
            assert(!o.loaderBuilt, lane + ": the loader must never be built")
            assert(listing(dest) == before, lane.toString)
        }
    }

    // ==========================================================================
    // M5: built Data (header id,name), parquet, orc and iceberg, deleteBeforeWrite
    // ==========================================================================

    test("M5: a built Data without city, partitionBy city with deleteBeforeWrite: process() refuses before prepare, writes and notifies nothing") {
        for (fmt <- Seq("parquet", "orc", "iceberg")) {
            val dest = new Dest("m5-" + fmt)
            val cfg = config(os(fmt, partitionBy = jl("city"), deleteBeforeWrite = true))
            ok(runThroughLoader(FileLane, cfg, fullCsv, dest), fmt + " first")
            val before = listing(dest)
            assert(before.nonEmpty, fmt)
            val data = Data(
                size = 0L,
                header = List("id", "name"),
                headerWithSchema = null,
                staged = StagedPayload(stage("m5-", Seq("9,zoe")), StagedFormat.Delimited(","), 1L, 0L),
                rawBytes = null
            )
            val o = runLoader(cfg, data, dest)
            assert(o.failure.exists(_.isInstanceOf[DatrisException]), fmt + ": " + o.failure)
            assert(o.failureMessage.contains("missing required partition column(s): city"), fmt + ": " + o.failureMessage)
            assert(o.failureMessage.endsWith(RefusalTail), fmt + ": " + o.failureMessage)
            assert(o.events == List("Writing data to object store"), fmt + ": " + o.events)
            assert(o.prepareCalls.isEmpty, fmt + ": " + o.prepareCalls)
            assert(o.notifications.isEmpty, fmt)
            assert(listing(dest) == before, fmt)
        }
    }

    // ==========================================================================
    // M6: file lane, parquet and orc, ignore, partitionBy city
    // ==========================================================================

    test("M6: file lane, ignore, partitionBy city, a file lacking city: refused when nothing is at the path, left as it is when data is") {
        for (fmt <- Seq("parquet", "orc")) {
            val cfg = config(os(fmt, "ignore", partitionBy = jl("city")))

            val empty = new Dest("m6-empty-" + fmt)
            val refused = runThroughLoader(FileLane, cfg, shortCsv, empty)
            assert(refused.loaderBuilt, fmt + ": ingest exempts ignore mode; the loader refuses")
            assert(refused.failureMessage.contains("missing required partition column(s): city"), fmt + ": " + refused.failureMessage)
            assert(refused.failureMessage.endsWith(RefusalTail), fmt + ": " + refused.failureMessage)
            assert(!Files.exists(empty.path), fmt + ": nothing may be written")
            assert(refused.notifications.isEmpty, fmt)

            val loaded = new Dest("m6-loaded-" + fmt)
            ok(runThroughLoader(FileLane, cfg, fullCsv, loaded), fmt + " first")
            val before = listing(loaded)
            assert(before.nonEmpty, fmt)
            ok(runThroughLoader(FileLane, cfg, shortCsv, loaded), fmt + " ignore on existing data")
            assert(listing(loaded) == before, fmt + ": Spark writes nothing over existing data in ignore mode")
            // Decision 4: the end line's row count is not pinned here.
        }
    }

    // ==========================================================================
    // M7: both lanes, parquet, deleteBeforeWrite
    // ==========================================================================

    test("M7: both lanes, parquet, deleteBeforeWrite: only the second file's rows remain; prepare runs once per run, before the delete line") {
        for (lane <- bothLanes) {
            val dest = new Dest("m7-" + lane)
            val cfg = config(os("parquet", "append", deleteBeforeWrite = true))
            for ((csv, label) <- Seq(fullCsv -> "A", shortCsv -> "B")) {
                val o = ok(runThroughLoader(lane, cfg, csv, dest), s"$lane $label")
                val deleting = o.events.indexOf("Deleting existing data at: " + dest.location)
                assert(deleting >= 0, s"$lane $label: " + o.events)
                assert(o.prepareCalls.map(c => (c.location, c.deleteBeforeWrite)) == List((dest.location, true)), s"$lane $label: " + o.prepareCalls)
                assert(o.prepareCalls.head.eventsBefore <= deleting, s"$lane $label: prepare must come before the delete line")
            }
            assert(readBack("parquet", dest) == List(List(3, "carol", null), List(4, "dave", null)), lane.toString)
        }
    }

    // ==========================================================================
    // M8: file lane, parquet, errorifexists
    // ==========================================================================

    test("M8: file lane, parquet, errorifexists: the second run fails with Spark's error, the first rows stay, no end line, no notification") {
        val dest = new Dest("m8")
        val cfg = config(os("parquet", "errorifexists"))
        ok(runThroughLoader(FileLane, cfg, fullCsv, dest), "A")
        val o = runThroughLoader(FileLane, cfg, shortCsv, dest)
        assert(o.loaderBuilt)
        assert(o.failure.isDefined, "the second write must fail")
        assert(!o.failure.get.isInstanceOf[DatrisException], "Spark's own error, not a Datris refusal: " + o.failureMessage)
        assert(o.failureMessage.toLowerCase.contains("already exists"), o.failureMessage)
        assert(readBack("parquet", dest) == List(List(1, "alice", "paris"), List(2, "bob", "rome")))
        assert(!o.events.exists(_.startsWith("Process completed")), o.events.toString)
        assert(o.notifications.isEmpty)
    }

    // ==========================================================================
    // M9: file lane, iceberg, append
    // ==========================================================================

    test("M9: file lane, iceberg append: a file lacking city appends with city null; the end line and the notification name the snapshot") {
        val dest = new Dest("m9")
        val cfg = config(os("iceberg", "append"))
        ok(runThroughLoader(FileLane, cfg, fullCsv, dest), "first")
        val o = ok(runThroughLoader(FileLane, cfg, shortCsv, dest), "second")
        assert(readBack("iceberg", dest) == List(List(1, "alice", "paris"), List(2, "bob", "rome"), List(3, "carol", null), List(4, "dave", null)))
        val end = o.endLine.getOrElse(fail("no end line: " + o.events))
        assert(end.startsWith("Process completed, wrote 2 rows to " + dest.location + ", snapshot "), end)
        assert(end.contains("total 4 rows"), end)
        assert(o.notifications.size == 1, o.notifications.toString)
        val snapshot = o.notifications.head._2.get("snapshotId")
        assert(snapshot.exists(_.nonEmpty), o.notifications.toString)
        assert(end.contains("snapshot " + snapshot.get + " "), end)
        assert(o.prepareCalls.map(c => (c.location, c.deleteBeforeWrite)) == List((dest.location, false)), o.prepareCalls.toString)
    }

    // ==========================================================================
    // M10: both lanes, iceberg merge on id
    // ==========================================================================

    test("M10: both lanes, iceberg merge on id: ids 1,2 then 2,3 leave 3 rows, id 2 holding the second file's values") {
        for (lane <- bothLanes) {
            val dest = new Dest("m10-" + lane)
            val cfg = config(os("iceberg", "merge", keyFields = jl("id")))
            ok(runThroughLoader(lane, cfg, "id,name,city\n1,alice,paris\n2,bob,rome\n", dest), lane + " first")
            ok(runThroughLoader(lane, cfg, "id,name,city\n2,bobby,milan\n3,carol,oslo\n", dest), lane + " second")
            assert(
                readBack("iceberg", dest) == List(List(1, "alice", "paris"), List(2, "bobby", "milan"), List(3, "carol", "oslo")),
                lane.toString
            )
        }
    }

    // ==========================================================================
    // M11: the write lock is keyed on the location
    // ==========================================================================

    test("M11: the write lock key is the output location: another thread waits on it until process() returns; another key does not") {
        val dest = new Dest("m11")
        val cfg = config(os("parquet", "append", deleteBeforeWrite = true))
        val pool = Executors.newCachedThreadPool()
        val sameKeyEntered = new CountDownLatch(1)
        val otherKeyEntered = new CountDownLatch(1)
        @volatile var waitedWhileHeld: Option[Boolean] = None
        @volatile var otherKeyAtOnce: Option[Boolean] = None
        try {
            ok(
                runThroughLoader(
                    FileLane,
                    cfg,
                    fullCsv,
                    dest,
                    prepareHook = (_, location, _) => {
                        pool.submit(new Runnable { def run(): Unit = SparkObjectStoreLoader.withPipelineWriteLock(location)(sameKeyEntered.countDown()) })
                        waitedWhileHeld = Some(!sameKeyEntered.await(200, TimeUnit.MILLISECONDS))
                        pool.submit(new Runnable {
                            def run(): Unit = SparkObjectStoreLoader.withPipelineWriteLock(location + "-elsewhere")(otherKeyEntered.countDown())
                        })
                        otherKeyAtOnce = Some(otherKeyEntered.await(60, TimeUnit.SECONDS))
                    }
                ),
                "A"
            )
            assert(waitedWhileHeld.contains(true), "another thread entered the lock on the location while process() held it: " + waitedWhileHeld)
            assert(otherKeyAtOnce.contains(true), "a different key must not wait on the location's lock")
            assert(sameKeyEntered.await(60, TimeUnit.SECONDS), "the waiting thread must enter once process() returns")
        } finally pool.shutdownNow()
    }

    // ==========================================================================
    // M12: a row function's one-column output with an empty record
    // ==========================================================================

    test("M12: a built one-column payload A, empty, B loads 3 rows with the middle null; no read copy is left after success or a failing write") {
        val fields = List(SchemaField("v", "string"))
        val dest = new Dest("m12")
        val cfg = config(os("parquet", "errorifexists"), dest = fields, name = "os_process_rowfn")
        val stagedPath = stage("m12-", Seq("A", "", "B"))
        val staged = java.nio.file.Paths.get(stagedPath)
        def copies: List[String] = {
            val s = Files.list(staged.getParent)
            try s.iterator().asScala.map(_.getFileName.toString).filter(_.startsWith(staged.getFileName.toString + "-nonblank-")).toList
            finally s.close()
        }
        def data = Data(
            size = 0L,
            header = List("v"),
            headerWithSchema = null,
            staged = StagedPayload(stagedPath, StagedFormat.Delimited(","), 3L, Files.size(staged), emptyRecordsAreRows = true),
            rawBytes = null
        )
        ok(runLoader(cfg, data, dest), "first")
        val rows = spark.read.parquet(dest.location).collect().map(r => Option(r.getString(0))).toList.sortBy(_.getOrElse(""))
        assert(rows == List(None, Some("A"), Some("B")), rows.toString)
        assert(copies.isEmpty, "a read copy was left after success: " + copies)
        val failing = runLoader(cfg, data, dest)
        assert(failing.failure.isDefined, "errorifexists on an existing path must fail")
        assert(copies.isEmpty, "a read copy was left after a failing write: " + copies)
    }

    // ==========================================================================
    // M13, M14: one-column files with empty values, from ingest
    // (plans/stories/csv-empty-cells-row-loss.md; added with that story)
    // ==========================================================================

    private val oneColumn = List(SchemaField("v", "string"))

    /** The one column's values on disk, nulls first. */
    private def oneColumnBack(fmt: String, dest: Dest): List[Option[String]] =
        spark.read.format(fmt).load(dest.location).select("v").collect().map(r => Option(r.getString(0))).toList.sortBy(_.getOrElse(""))

    /** The read copies (`<staged>-nonblank-*`) next to `data`'s staged file. */
    private def readCopies(data: Data): List[String] = {
        val staged = java.nio.file.Paths.get(data.staged.path)
        val s = Files.list(staged.getParent)
        try s.iterator().asScala.map(_.getFileName.toString).filter(_.startsWith(staged.getFileName.toString + "-nonblank-")).toList
        finally s.close()
    }

    test("M13: both lanes, parquet and iceberg: a one-column file A, \"\", B loads 3 rows, null where empty; no read copy is left") {
        for (lane <- bothLanes; fmt <- Seq("parquet", "iceberg")) {
            val what = s"$lane $fmt"
            val dest = new Dest("m13-" + what)
            val cfg = config(os(fmt, "append"), dest = oneColumn)
            var left: List[String] = Nil
            ok(runThroughLoader(lane, cfg, "v\nA\n\"\"\nB\n", dest, afterLoad = d => left = readCopies(d)), what)
            val rows = oneColumnBack(fmt, dest)
            assert(rows == List(None, Some("A"), Some("B")), what + ": " + rows)
            assert(left.isEmpty, what + ": read copies left: " + left)
        }
    }

    test("M14: both lanes, parquet: a one-column file of three \"\" loads 3 rows, all null; the end line says wrote 3 rows") {
        for (lane <- bothLanes) {
            val dest = new Dest("m14-" + lane)
            val cfg = config(os("parquet", "append"), dest = oneColumn)
            val o = ok(runThroughLoader(lane, cfg, "v\n\"\"\n\"\"\n\"\"\n", dest), lane.toString)
            val rows = oneColumnBack("parquet", dest)
            assert(rows == List(None, None, None), lane + ": " + rows)
            assert(o.endLine.contains("Process completed, wrote 3 rows to " + dest.location), lane + ": " + o.events)
        }
    }
}
