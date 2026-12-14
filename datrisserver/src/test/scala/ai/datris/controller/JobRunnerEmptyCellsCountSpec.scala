package ai.datris.controller

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{DataUtil, StagingArea, StatusUtil}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.collection.JavaConverters._
import scala.collection.mutable.ListBuffer

/** The run's reported record count equals the rows the destination receives
  * (plans/stories/csv-empty-cells-row-loss.md, Acceptance: "`JobRunner.deriveCountAndType`
  * equals the rows read back for every table row above"). Every row of the
  * story's table, through both ingest lanes (`DataUtil.read`, the file lane;
  * `StreamNotifier.stageData`, the upload lane). */
class JobRunnerEmptyCellsCountSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val root: Path = Files.createTempDirectory("jobrunner-empty-cells-count-spec")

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

    override def beforeEach(): Unit = GlobalStateFixture.installEnv(env)

    private class Status extends StatusUtil {
        override def overrideProcessName(processName: String): Unit = ()
        override def info(state: String, description: String): Unit = ()
        override def warn(state: String, description: String): Unit = ()
        override def error(state: String, description: String): Unit = ()
    }

    private def fields(names: Seq[String]): java.util.List[SchemaField] =
        new java.util.ArrayList[SchemaField](names.map(n => SchemaField(n, "string")).asJava)

    private def config(source: Seq[String], dest: Seq[String]): PipelineConfig =
        PipelineConfig(
            name = "count_rows",
            source = Source(schemaProperties = SchemaProperties("db", fields(source)), fileAttributes = FileAttributes(csvAttributes = CsvAttributes())),
            destination = Destination(schemaProperties = SchemaProperties("db", fields(dest)), database = Database(usePostgres = true, table = "t"))
        )

    private val Q = "\"\""

    /** The story's table: (label, source columns, destination columns, csv, rows). */
    private val table: Seq[(String, Seq[String], Seq[String], String, Int)] = Seq(
        ("one column, \"\" x3", Seq("c1"), Seq("c1"), "c1\n" + Q + "\n" + Q + "\n" + Q + "\n", 3),
        ("one column, A, \"\", B", Seq("c1"), Seq("c1"), "c1\nA\n" + Q + "\nB\n", 3),
        ("one column, A, B, \"\" with a final newline", Seq("c1"), Seq("c1"), "c1\nA\nB\n" + Q + "\n", 3),
        ("one column, A, B, \"\" without a final newline", Seq("c1"), Seq("c1"), "c1\nA\nB\n" + Q, 3),
        ("two columns -> one destination column, kept cell empty x3", Seq("a", "b"), Seq("b"), "a,b\nx,\ny,\nz,\n", 3)
    )

    private def ingest(lane: String, cfg: PipelineConfig, csv: String): Data = {
        val bytes = csv.getBytes(StandardCharsets.UTF_8)
        lane match {
            case "file lane" => DataUtil.read(List("s3://raw/count_rows/f.csv"), _ => new ByteArrayInputStream(bytes), bytes.length.toLong, cfg, new Status)._1
            case _ => new StreamNotifier(new Status).stageData(new ByteArrayInputStream(bytes), bytes.length.toLong, cfg, persistSchema = false)._1
        }
    }

    test("deriveCountAndType equals the rows read back, and the rows in the file, for every row of the story's table, both lanes") {
        val problems = ListBuffer[String]()
        for (lane <- Seq("file lane", "upload lane"); (label, source, dest, csv, rows) <- table) {
            val token = "count-rows-" + java.util.UUID.randomUUID().toString
            try StagingArea.withToken(token) {
                    val data = ingest(lane, config(source, dest), csv)
                    val (count, dataType) = JobRunner.deriveCountAndType(data)
                    val it = data.rowIterator()
                    val readBack =
                        try it.size
                        finally it.close()
                    if (count != readBack || count != rows || dataType != "record")
                        problems += s"$lane $label: reported $count ($dataType), read back $readBack, expected $rows"
                }
            finally StagingArea.delete(token)
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }
}
