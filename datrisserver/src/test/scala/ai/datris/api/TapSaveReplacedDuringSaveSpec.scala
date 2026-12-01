package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.SecretNames
import com.google.gson.JsonParser
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.mutable

/** Story: Concurrent writes to one tap (plans/stories/tap-writes-serialised.md),
  * Part 2, lead ruling 4: a save that is an UPDATE (it read a stored tap) and
  * finds, on the re-read under the tap's lock just before it writes, that the
  * tap no longer exists or is a different tap (deleted, or deleted and
  * created again, since it was read) writes nothing and answers 409 saying
  * the tap was deleted or replaced while the save was in progress. A CREATE
  * (nothing stored when the save read) is unaffected. Driven as
  * `TapSaveServerOwnedFieldsSpec` drives the save. */
class TapSaveReplacedDuringSaveSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment = DatrisEnvironment(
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
        pgvectorSecretName = null
    )

    private var savedValues: DatrisEnvironment = _
    private var savedScope: Option[String] = None

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        DatrisEnvironment.init(env)
        TenantContext.set(env)
        savedScope = sys.props.get(SecretNames.TapScopeProperty)
        sys.props(SecretNames.TapScopeProperty) = "tap"
    }

    override def afterEach(): Unit = {
        TenantContext.clear()
        DatrisEnvironment.values = savedValues
        savedScope match {
            case Some(v) => sys.props(SecretNames.TapScopeProperty) = v
            case None => sys.props -= SecretNames.TapScopeProperty
        }
    }

    private def authOff(path: String): HttpServletRequest = ScopeDenialFixtures.request(null, "POST", path)._1

    private val Script = "def fetch():\n    return [{'a': 1}]"

    private def stored(name: String): TapConfig = TapConfig(
        name = name,
        description = "orders",
        scriptPath = "tap-scripts/" + name + "_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "old-owner",
        createdAt = "2026-01-01 00:00:00",
        updatedAt = "2026-11-20 12:00:00",
        version = 4,
        lastRunStatus = "success"
    )

    /** In-memory stores behind the save; `duringValidation` runs at the save's
      * first listing read, after it read the stored tap and before it writes. */
    private class SaveStore(initial: TapConfig*) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.map(t => t.name -> t): _*)
        val writes: mutable.Buffer[TapConfig] = mutable.Buffer.empty
        @volatile var duringValidation: () => Unit = () => ()
        private var fired = false
        private val pipelines = Seq(PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada"))
        val io: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
            readTap = n => taps.synchronized(taps.get(n).orNull),
            readPipeline = n => pipelines.find(_.name == n).orNull,
            secretType = _ => None,
            scriptExists = t => t.scriptPath != null && t.scriptPath.startsWith("tap-scripts/"),
            readScript = _ => Some(Script),
            loadAll = () => {
                if (!fired) { fired = true; duringValidation() }
                (taps.synchronized(taps.values.toList), pipelines)
            },
            writeVersioned = (t, _, _) => {
                val saved = t.copy(version = taps.synchronized(taps.get(t.name).map(_.version).getOrElse(0)) + 1)
                writes += saved
                taps.synchronized(taps(t.name) = saved)
                saved
            }
        )
    }

    private def save(store: SaveStore, body: TapConfig): Either[ResponseEntity[String], TapConfig] =
        new TapAPIController().saveTapInternalWith(body, null, authOff("/api/v1/tap"), restored = false, store.io)

    private def assertReplaced409(r: Either[ResponseEntity[String], TapConfig], name: String): Unit = {
        assert(r.isLeft, "the save was written: " + r)
        val e = r.left.get
        assert(e.getStatusCode.value == 409, e.getStatusCode + " " + e.getBody)
        val msg = JsonParser.parseString(e.getBody).getAsJsonObject.get("error").getAsString
        assert(msg.contains("'" + name + "'") && msg.contains("deleted or replaced while the save was in progress"), msg)
    }

    test("an update of a tap deleted while the save was in progress writes nothing and answers 409") {
        val n = "srd-deleted"
        val s = new SaveStore(stored(n))
        s.duringValidation = () => s.taps.synchronized { s.taps.remove(n); () }
        assertReplaced409(save(s, stored(n).copy(description = "edited")), n)
        assert(s.writes.isEmpty, "a deleted tap is not created again by the save: " + s.writes)
        assert(!s.taps.contains(n))
    }

    test("an update of a tap deleted and created again while the save was in progress writes nothing and answers 409") {
        val n = "srd-recreated"
        val s = new SaveStore(stored(n))
        val recreated = TapConfig(name = n, description = "another tap", targetPipeline = null, catalog = "Sales", createdAt = "2026-11-30 09:05:00")
        s.duringValidation = () => s.taps.synchronized { s.taps(n) = recreated }
        assertReplaced409(save(s, stored(n).copy(description = "edited")), n)
        assert(s.writes.isEmpty, s.writes.toString)
        assert(s.taps(n) eq recreated, "the new tap is left as it is")
    }

    test("a create is unaffected: nothing stored when the save read it, the save writes (pin)") {
        val n = "srd-create"
        val s = new SaveStore(stored("other-tap"))
        val r = save(
            s,
            TapConfig(name = n, description = "new", scriptPath = "tap-scripts/" + n + "_bbbb2222.py", targetPipeline = "sales-orders", catalog = "Sales")
        )
        assert(r.isRight, r.toString)
        assert(s.writes.size == 1 && s.taps(n).description == "new" && s.taps(n).version == 1)
    }

    test("an update with no other writer is written as before (pin)") {
        val n = "srd-alone"
        val s = new SaveStore(stored(n))
        val r = save(s, stored(n).copy(description = "edited"))
        assert(r.isRight, r.left.toOption.map(_.getBody).toString)
        assert(s.writes.size == 1 && s.taps(n).description == "edited" && s.taps(n).version == 5)
    }
}
