package ai.datris.controller

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.controller.StreamNotifierSeams.{chain, lookupText, notifier, text, SeamMissing, StoreLessStatusUtil}
import ai.datris.model._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import java.io.{ByteArrayInputStream, IOException, InputStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList}
import scala.collection.JavaConverters._

/** Story: A pipeline renamed while a tap run or upload is in flight
  * (plans/stories/pipeline-rename-during-tap-run.md), PART 1, Acceptance
  * bullet 1 (`StreamNotifierMissingPipelineSpec`).
  *
  * At v1.66.0 `StreamNotifier.processWith` throws "Pipeline: P is not
  * configured in the NoSQL database" when P is not stored, before it archives
  * the run's metadata; its catch then writes a status event, whose name
  * lookup finds no archived-metadata row and throws "Internal error,
  * pipelineToken: <uuid> was not found in the NoSQL table", which replaces
  * the real error. `process(config, data)` (Kafka JSON/XML) writes its begin
  * event before it archives, so every such message fails the same way (F2).
  *
  * Required (Files, Step 1):
  * {{{
  * class StatusUtil { def setPipelineName(name: String): Unit }  // getPipelineName prefers it, no store read
  * class PipelineNotStoredException(name: String) extends DatrisException("Pipeline: " + name + " is not configured in the NoSQL database")
  * }}}
  * `StreamNotifier` sets the name before its first status write (both
  * lanes), guards its catch's status write (as FileNotifier does), and
  * throws `PipelineNotStoredException` for a pipeline not stored (thrown
  * as-is or as the cause of what is thrown; matched by simple name so its
  * package is the implementer's choice).
  *
  * Status writes go through a REAL StatusUtil with only its store write
  * replaced (`write`, the seam at StatusUtil L211): each event's pipeline
  * name is resolved by the real `getPipelineName`, over an archived-metadata
  * table this spec controls ([[StreamNotifierSeams.StoreLessStatusUtil]]).
  * The config read and the archived-metadata write go through the seam
  * documented on [[StreamNotifierSeams]]; where the seam is not needed to
  * show today's failure, the test falls back to today's constructor (and an
  * override of `resolveConfig`) so it fails today for the story's reason.
  */
class StreamNotifierMissingPipelineSpec extends AnyFunSuite with BeforeAndAfterAll {

    private val root: Path = Files.createTempDirectory("stream-notifier-missing-pipeline-spec")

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
        tempDir = root.toString
    )

    override def beforeAll(): Unit = TenantContext.set(testEnv)
    override def afterAll(): Unit = TenantContext.clear()

    private def jsonConfig(name: String): PipelineConfig =
        PipelineConfig(
            name = name,
            source = Source(
                schemaProperties = SchemaProperties("db", new java.util.ArrayList[SchemaField]()),
                fileAttributes = FileAttributes(jsonAttributes = JsonAttributes())
            ),
            destination = Destination(
                schemaProperties = SchemaProperties("db", new java.util.ArrayList[SchemaField](java.util.Arrays.asList(SchemaField("id", "int")))),
                database = Database(dbName = "db", schema = "public", table = name)
            )
        )

    private def payload(s: String): InputStream = new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8))

    private def assertNoLookupText(e: Throwable): Unit =
        chain(e).foreach { c =>
            val m = String.valueOf(c.getMessage)
            assert(!m.contains("Internal error"), "masked by the pipelineToken lookup: " + text(e))
            assert(!m.contains("NoSQL table"), "masked by the pipelineToken lookup: " + text(e))
        }

    test("a pipeline not stored throws PipelineNotStoredException naming it, never the pipelineToken lookup text") {
        val su = new StoreLessStatusUtil(new ConcurrentHashMap[String, String]())
        val archived = new CopyOnWriteArrayList[String]()
        val sn = notifier(su, (_: String) => null, (t: String, _: PipelineMetadata) => { archived.add(t); () }).getOrElse(
            // Today's constructor; the stored config is "not there".
            new StreamNotifier(su) {
                override private[controller] def resolveConfig(pipeline: String, configOverride: PipelineConfig): PipelineConfig = configOverride
            }
        )

        val e = intercept[Exception](sn.process(payload("""[{"id":1}]"""), 10L, "upload.json", "rn_p", null, null))

        val typed = chain(e).find(_.getClass.getSimpleName == "PipelineNotStoredException")
        assert(typed.isDefined, "expected PipelineNotStoredException (thrown, or as the cause), got: " + text(e))
        assert(typed.get.isInstanceOf[DatrisException], "PipelineNotStoredException is a DatrisException")
        assert(typed.get.getMessage == "Pipeline: rn_p is not configured in the NoSQL database", typed.get.getMessage)
        assertNoLookupText(e)
        assert(archived.isEmpty, "nothing is archived for a pipeline that is not stored")
        val errors = su.events.asScala.filter(_._2 == "error")
        assert(errors.size <= 1, "at most one error event: " + su.events)
        errors.foreach(ev => assert(ev._4 == "rn_p" && ev._1 == "end", "the error event is filed under the name the caller sent: " + ev))
    }

    test("a staging failure after the config read writes one end/error event and throws the wrapped original") {
        val rows = new ConcurrentHashMap[String, String]()
        val su = new StoreLessStatusUtil(rows)
        val sn = notifier(
            su,
            (n: String) => if (n == "rn_p") jsonConfig("rn_p") else null,
            (t: String, md: PipelineMetadata) => { rows.put(t, md.pipeline); () }
        ).getOrElse(fail(SeamMissing))
        val failing = new InputStream { override def read(): Int = throw new IOException("disk full while staging") }

        val e = intercept[Exception](sn.process(failing, 10L, "upload.json", "rn_p", null, null))

        assert(e.isInstanceOf[DatrisException], "the notifier's own exception type: " + text(e))
        assert(chain(e).exists(c => String.valueOf(c.getMessage).contains("disk full while staging")), "the original is what is thrown: " + text(e))
        assertNoLookupText(e)
        assert(rows.size == 1, "the run's metadata was archived once, after the config read: " + rows)
        val errors = su.events.asScala.filter(_._2 == "error").toList
        assert(errors.size == 1, "exactly one error event: " + su.events)
        val (state, _, description, name) = errors.head
        assert(state == "end" && description.contains("disk full while staging"), errors.head.toString)
        assert(name == "rn_p", "filed under the pipeline: " + errors.head)
        assert(su.events.asScala.exists(ev => ev._1 == "begin" && ev._4 == "rn_p"), "the begin event: " + su.events)
    }

    test("process(config, data) writes its begin event with no archived-metadata row") {
        // The table never holds a row for this run: the begin event must
        // resolve its pipeline without one (F2: Kafka JSON/XML messages).
        val su = new StoreLessStatusUtil(new ConcurrentHashMap[String, String]())
        val archived = new CopyOnWriteArrayList[String]()
        val sn = notifier(
            su,
            (n: String) => fail("process(config, data) reads no config: " + n),
            (t: String, _: PipelineMetadata) => {
                archived.add(t); ()
            }
        ).getOrElse(new StreamNotifier(su))

        val jc =
            try sn.process(jsonConfig("rn_k"), """{"id":1}""")
            catch { case e: Exception => fail("the message failed before its job started: " + text(e)) }

        assert(jc != null && jc.pipelineToken != null)
        val begins = su.events.asScala.filter(ev => ev._1 == "begin" && ev._2 == "info")
        assert(begins.size == 1 && begins.head._4 == "rn_k", "one begin event filed under the pipeline: " + su.events)
        assert(!su.events.asScala.exists(_._2 == "error"), "no error event: " + su.events)
        assert(!su.events.asScala.exists(ev => String.valueOf(ev._3).contains(lookupText(jc.pipelineToken))), su.events.toString)
    }
}
