package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{SecretNames, TapFixResult}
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

        /** Once set (by `duringValidation`), every later tap read returns
          * this function of the stored tap: what reads under the lock see. */
        @volatile var lockedRead: Option[TapConfig => TapConfig] = None
        val io: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
            readTap = n => {
                val t = taps.synchronized(taps.get(n).orNull)
                lockedRead.filter(_ => t != null).map(_(t)).getOrElse(t)
            },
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

    // ================================================================ review follow-ups: the gate on the fresh tap, "kept changing"

    private val Url = "https://feed.example.org/v1/items"

    /** A scheduled HTTP tap (its identity needs no read) that passed a test. */
    private def scheduledHttp(name: String): TapConfig = TapConfig(
        name = name,
        description = "feed",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        scriptKind = "http",
        endpointUrl = Url,
        cronExpression = "0 0 * * * ?",
        createdByKeyLabel = "old-owner",
        createdAt = "2026-01-01 00:00:00",
        version = 3,
        lastRunStatus = "success",
        lastTestRunStatus = "success",
        lastTestRunScriptId = "http:" + Url
    )

    test("a save whose tap's passing test was replaced by a failing one while it validated is refused by the gate on the fresh tap: 409, nothing written") {
        val n = "srd-gate-fresh"
        val s = new SaveStore(scheduledHttp(n))
        s.duringValidation = () => s.taps.synchronized { s.taps(n) = s.taps(n).copy(lastTestRunStatus = "failure", lastTestRunError = "boom") }
        val r = save(s, scheduledHttp(n).copy(description = "edited"))
        assert(r.isLeft, "written over a failed test: " + r)
        assert(r.left.get.getStatusCode.value == 409, r.left.get.getBody)
        assert(r.left.get.getBody.contains("cannot be scheduled"), r.left.get.getBody)
        assert(s.writes.isEmpty, s.writes.toString)
        assert(s.taps(n).description == "feed" && s.taps(n).lastTestRunStatus == "failure")
        // the same save with nothing changed meanwhile is written (pin)
        val ok = new SaveStore(scheduledHttp(n))
        assert(save(ok, scheduledHttp(n).copy(description = "edited")).isRight && ok.writes.size == 1)
    }

    test("a save whose tap's script keeps changing under the lock gives up after three attempts: 409, nothing written") {
        val n = "srd-kept-changing"
        // a legacy scheduled tap (no stamp): the gate needs the stored tap's identity
        val legacy = scheduledHttp(n).copy(lastTestRunScriptId = null)
        val s = new SaveStore(legacy)
        val reads = new java.util.concurrent.atomic.AtomicInteger(0)
        s.duringValidation = () => s.lockedRead = Some(t => t.copy(endpointUrl = Url + "?v=" + reads.incrementAndGet()))
        val r = save(s, legacy.copy(description = "edited"))
        assert(r.isLeft, r.toString)
        val e = r.left.get
        assert(e.getStatusCode.value == 409, e.getBody)
        val msg = JsonParser.parseString(e.getBody).getAsJsonObject.get("error").getAsString
        assert(msg.contains("'" + n + "'") && msg.contains("kept changing"), msg)
        assert(reads.get == 3, "three attempts under the lock: " + reads.get)
        assert(s.writes.isEmpty, s.writes.toString)
    }

    test("an AI fix whose tap's script keeps changing under the lock is not repointed and says so") {
        val n = "srd-ai-kept-changing"
        val stored0 = TapConfig(
            name = n,
            description = "orders",
            scriptPath = "tap-scripts/" + n + "_aaaa1111.py",
            targetPipeline = "sales-orders",
            catalog = "Sales",
            createdByKeyLabel = "old-owner",
            createdAt = "2026-01-01 00:00:00",
            lastRunStatus = "failure"
        )
        val taps = mutable.LinkedHashMap(n -> stored0)
        @volatile var fixed = false
        val reads = new java.util.concurrent.atomic.AtomicInteger(0)
        val writes = mutable.Buffer[TapConfig]()
        val io = TapAPIController.TapAiIO(
            readTap = name => {
                val t = taps.synchronized(taps.get(name).orNull)
                // the first read after the fix is the tap the route decides on;
                // every later one (under the lock) sees a new script
                if (fixed && t != null && reads.incrementAndGet() > 1) t.copy(scriptPath = "tap-scripts/" + n + "_" + "%08x".format(reads.get) + ".py") else t
            },
            readScript = _ => Some(Script),
            write = t => { writes += t; taps.synchronized(taps(t.name) = t) },
            writeVersioned = (t, _, _) => { writes += t; taps.synchronized(taps(t.name) = t); t },
            secretType = _ => Some(Some(SecretNames.TapScopeTap)),
            secretOwner = _ => None,
            generate = (_, _, _, _, _) => throw new IllegalStateException("not used"),
            fix = (name, _, _, _, _, _, _) => {
                fixed = true
                TapFixResult("def fetch():\n    return [{'a': 3}]", new java.util.ArrayList[String](), "tap-scripts/" + name + "_f1x3d000.py")
            },
            review = (_, _, _, _, _, _, _) => throw new IllegalStateException("not used"),
            optimize = (_, _, _, _, _, _, _) => throw new IllegalStateException("not used")
        )
        val body = new java.util.HashMap[String, String]()
        body.put("tapName", n)
        body.put("script", Script)
        body.put("diagnosis", "the endpoint moved")
        body.put("logs", "HTTP 301")
        body.put("error", "moved")
        body.put("oldScriptPath", stored0.scriptPath)
        body.put("priorIterations", "[]")
        val r = new TapAPIController().fixScriptWith(body, authOff("/api/v1/tap/fix"), io)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(r.getBody.contains("kept changing"), r.getBody)
        assert(writes.isEmpty, "repointed: " + writes)
        assert(taps(n).scriptPath == stored0.scriptPath)
    }
}
