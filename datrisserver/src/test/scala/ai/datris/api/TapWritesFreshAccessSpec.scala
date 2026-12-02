package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{CodeStore, ScriptRef, SecretNames, StoredScript, TapCodeStore, TapFixResult}
import com.google.gson.JsonParser
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.JavaConverters._
import scala.collection.mutable

/** Whole-branch review of feature/row-header-and-enforcement, findings A2 and
  * A3 (lead rulings 3 and 4, 2026-12-01).
  *
  * A2: the save, the AI repoint and the script upload decide their access
  * rules on the tap as read before the tap's lock. Under the lock, a tap
  * that was moved to another catalog or handed to another owner meanwhile
  * (for the upload: also pointed at another target pipeline) is not written:
  * the save and the upload answer 409 `tapChangedDuringWrite`; the AI repoint
  * says the tap was not repointed because it changed.
  *
  * A3: a save whose body omits fields it carries over from the stored tap
  * (the script reference, the script kind, tags, source, dependsOn) takes
  * them from the tap read under the lock, not from the copy read before; a
  * script reference that changed meanwhile would need rule 6 (I/O) again, so
  * that save answers 409 and the newer script stays. */
class TapWritesFreshAccessSpec extends AnyFunSuite with BeforeAndAfterEach {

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

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](xs.asJava)

    private val Script = "def fetch():\n    return [{'a': 1}]"

    private def stored(name: String): TapConfig = TapConfig(
        name = name,
        description = "orders",
        scriptPath = "tap-scripts/" + name + "_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "k-builder",
        createdAt = "2026-01-01 00:00:00",
        updatedAt = "2026-11-20 12:00:00",
        version = 4,
        lastRunStatus = "success",
        tags = jl("orders"),
        source = "orders.example",
        dependsOn = jl()
    )

    private def assertChanged409(r: ResponseEntity[String], name: String): Unit = {
        assert(r.getStatusCode.value == 409, r.getStatusCode + " " + r.getBody)
        val msg = JsonParser.parseString(r.getBody).getAsJsonObject.get("error").getAsString
        assert(msg.contains("'" + name + "'") && msg.contains("kept changing"), msg)
    }

    // ================================================================ the save

    private class SaveStore(initial: TapConfig) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.name -> initial)
        val writes: mutable.Buffer[TapConfig] = mutable.Buffer.empty
        @volatile var duringValidation: () => Unit = () => ()
        private var fired = false
        private val pipelines = Seq(
            PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada"),
            PipelineConfig(name = "finance-ledger", catalog = "Finance", createdByKeyLabel = "session:ada")
        )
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
        def edit(name: String)(f: TapConfig => TapConfig): Unit = taps.synchronized(taps(name) = f(taps(name)))
    }

    private def save(store: SaveStore, body: TapConfig): Either[ResponseEntity[String], TapConfig] =
        new TapAPIController().saveTapInternalWith(body, null, authOff("/api/v1/tap"), restored = false, store.io)

    private def saveRefused(store: SaveStore, body: TapConfig): ResponseEntity[String] = {
        val r = save(store, body)
        assert(r.isLeft, "the save was written: " + r)
        r.left.get
    }

    /** The body an MCP `update_tap` (cron only) sends: no script reference,
      * no tags, source or dependsOn. */
    private def cronOnly(t: TapConfig, cron: String): TapConfig =
        TapConfig(name = t.name, description = t.description, targetPipeline = t.targetPipeline, catalog = t.catalog, cronExpression = cron)

    test("A2 save: a save validated in catalog Sales that lands after an administrator moved the tap to Finance answers 409 and leaves it in Finance") {
        val n = "fa-save-moved"
        val s = new SaveStore(stored(n))
        s.duringValidation = () => s.edit(n)(_.copy(catalog = "Finance"))
        assertChanged409(saveRefused(s, stored(n).copy(description = "edited")), n)
        assert(s.writes.isEmpty, s.writes.toString)
        assert(s.taps(n).catalog == "Finance", "the move is not undone: " + s.taps(n).catalog)
        assert(s.taps(n).description == "orders")
    }

    test("A2 save: a save that lands after an administrator changed the tap's owner answers 409 and keeps the new owner") {
        val n = "fa-save-owner"
        val s = new SaveStore(stored(n))
        s.duringValidation = () => s.edit(n)(_.copy(createdByKeyLabel = "session:ada"))
        assertChanged409(saveRefused(s, stored(n).copy(description = "edited")), n)
        assert(s.writes.isEmpty, s.writes.toString)
        assert(s.taps(n).createdByKeyLabel == "session:ada")
    }

    test("A2 save: an edit of another field meanwhile is not a change of catalog or owner: the save is written (pin)") {
        val n = "fa-save-other"
        val s = new SaveStore(stored(n))
        s.duringValidation = () => s.edit(n)(_.copy(description = "someone else", lastRunStatus = "running"))
        val r = save(s, stored(n).copy(description = "mine"))
        assert(r.isRight, r.left.toOption.map(_.getBody).toString)
        assert(s.taps(n).description == "mine" && s.taps(n).lastRunStatus == "running")
    }

    test("A3 save: an update that omits the script reference, landing after a script upload repointed the tap, answers 409 and the new script stays") {
        val n = "fa-save-stale-script"
        val s = new SaveStore(stored(n))
        val fixedPath = "tap-scripts/" + n + "_f1x3d000.py"
        s.duringValidation = () => s.edit(n)(_.copy(scriptPath = fixedPath, version = 5))
        assertChanged409(saveRefused(s, cronOnly(stored(n), null).copy(description = "edited by an agent")), n)
        assert(s.writes.isEmpty, "the old script reference was written back: " + s.writes)
        assert(s.taps(n).scriptPath == fixedPath)
    }

    test("A3 save: a body that names its script reference is not refused by a repoint meanwhile; its reference is the one written (pin)") {
        val n = "fa-save-named-script"
        val s = new SaveStore(stored(n))
        s.duringValidation = () => s.edit(n)(_.copy(scriptPath = "tap-scripts/" + n + "_f1x3d000.py"))
        val r = save(s, stored(n).copy(description = "edited"))
        assert(r.isRight, r.left.toOption.map(_.getBody).toString)
        assert(s.taps(n).scriptPath == stored(n).scriptPath && s.taps(n).description == "edited")
    }

    test("A3 save: a body that omits tags, source and dependsOn takes them from the tap read under the lock") {
        val n = "fa-save-carried"
        val s = new SaveStore(stored(n))
        s.duringValidation = () => s.edit(n)(_.copy(tags = jl("orders", "eu"), source = "eu.orders.example", dependsOn = jl("fa-other")))
        val body = cronOnly(stored(n), null).copy(scriptPath = stored(n).scriptPath, description = "edited")
        val r = save(s, body)
        assert(r.isRight, r.left.toOption.map(_.getBody).toString)
        val after = s.taps(n)
        assert(after.description == "edited")
        assert(after.tags.asScala == Seq("orders", "eu"), after.tags.toString)
        assert(after.source == "eu.orders.example", after.source)
        assert(after.dependsOn.asScala == Seq("fa-other"), String.valueOf(after.dependsOn))
    }

    test("A3 save: an HTTP tap update that omits the kind, landing after its endpoint changed, answers 409 and the new endpoint stays") {
        val n = "fa-save-stale-endpoint"
        val http = stored(n).copy(scriptPath = null, scriptKind = "http", endpointUrl = "https://feed.example.org/v1")
        val s = new SaveStore(http)
        s.duringValidation = () => s.edit(n)(_.copy(endpointUrl = "https://feed.example.org/v2"))
        assertChanged409(saveRefused(s, cronOnly(http, null).copy(description = "edited")), n)
        assert(s.taps(n).endpointUrl == "https://feed.example.org/v2")
    }

    // ================================================================ the AI repoint

    private class AiWorld(initial: TapConfig) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.name -> initial)
        val scripts: mutable.Map[String, String] = mutable.Map(initial.scriptPath -> Script)
        val writes: mutable.Buffer[TapConfig] = mutable.Buffer.empty
        @volatile var armed = false
        @volatile var onScriptRead: () => Unit = () => ()
        val io: TapAPIController.TapAiIO = TapAPIController.TapAiIO(
            readTap = n => taps.synchronized(taps.get(n).orNull),
            readScript = t => {
                if (armed) { armed = false; onScriptRead() }
                scripts.get(t.scriptPath)
            },
            write = t => { writes += t; taps.synchronized(taps(t.name) = t) },
            writeVersioned = (t, _, _) => { writes += t; taps.synchronized(taps(t.name) = t); t },
            secretType = _ => Some(Some(SecretNames.TapScopeTap)),
            secretOwner = _ => None,
            generate = (_, _, _, _, _) => throw new IllegalStateException("not used"),
            fix = (n, _, _, _, _, _, _) => {
                scripts("tap-scripts/" + n + "_f1x3d000.py") = "def fetch():\n    return [{'a': 3}]"
                armed = true
                TapFixResult("def fetch():\n    return [{'a': 3}]", jl("requests"), "tap-scripts/" + n + "_f1x3d000.py")
            },
            review = (_, _, _, _, _, _, _) => throw new IllegalStateException("not used"),
            optimize = (_, _, _, _, _, _, _) => throw new IllegalStateException("not used")
        )
        def edit(name: String)(f: TapConfig => TapConfig): Unit = taps.synchronized(taps(name) = f(taps(name)))
    }

    private def fix(w: AiWorld, n: String): ResponseEntity[String] = {
        val body = new java.util.HashMap[String, String]()
        body.put("tapName", n)
        body.put("script", Script)
        body.put("diagnosis", "the endpoint moved")
        body.put("logs", "HTTP 301")
        body.put("error", "moved")
        body.put("oldScriptPath", stored(n).scriptPath)
        body.put("priorIterations", "[]")
        new TapAPIController().fixScriptWith(body, authOff("/api/v1/tap/fix"), w.io)
    }

    for (
        (what, change) <- Seq[(String, TapConfig => TapConfig)](
            "given another owner" -> (_.copy(createdByKeyLabel = "session:ada")),
            "moved to another catalog" -> (_.copy(catalog = "Finance"))
        )
    )
        test("A2 AI repoint: a fix whose tap was " + what + " while the repoint was decided is not repointed and says the tap changed") {
            val n = "fa-fix-" + what.replace(' ', '-')
            val w = new AiWorld(stored(n).copy(lastRunStatus = "failure"))
            w.onScriptRead = () => w.edit(n)(change)
            val r = fix(w, n)
            assert(r.getStatusCode.value == 200, r.getBody)
            assert(r.getBody.contains("was not repointed") && r.getBody.contains("moved to another catalog or given another owner"), r.getBody)
            assert(w.writes.isEmpty, "repointed: " + w.writes)
            assert(w.taps(n).scriptPath == stored(n).scriptPath)
        }

    test("A2 AI repoint: a description edit meanwhile still repoints (pin)") {
        val n = "fa-fix-description"
        val w = new AiWorld(stored(n).copy(lastRunStatus = "failure"))
        w.onScriptRead = () => w.edit(n)(_.copy(description = "edited meanwhile"))
        val r = fix(w, n)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(w.taps(n).scriptPath == "tap-scripts/" + n + "_f1x3d000.py" && w.taps(n).description == "edited meanwhile", w.taps(n).toString)
    }

    // ================================================================ the script upload

    private class FakeCodeStore(val storage: String) extends CodeStore {
        val files: mutable.Map[String, String] = mutable.LinkedHashMap.empty
        var stores = 0
        @volatile var onStore: () => Unit = () => ()
        private def pathOf(ref: ScriptRef): String = if (ref == null) null else ref.scriptPath
        override def readScript(ref: ScriptRef): Option[String] = Option(pathOf(ref)).flatMap(files.get)
        override def storeScript(name: String, script: String, prior: ScriptRef, actor: String): StoredScript = {
            onStore()
            stores += 1
            val key = "tap-scripts/" + name + "_" + "%08x".format(stores) + ".py"
            files(key) = script
            StoredScript("minio", scriptPath = key)
        }
        override def deleteScript(ref: ScriptRef): Unit = Option(pathOf(ref)).foreach(files.remove)
        override def scriptExists(ref: ScriptRef): Boolean = readScript(ref).isDefined
    }

    private def adapter(s: CodeStore): TapCodeStore = new TapCodeStore { protected val underlying: CodeStore = s }

    private class UploadWorld(initial: TapConfig) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.name -> initial)
        val builtIn = new FakeCodeStore("minio")
        val tapWrites: mutable.Buffer[TapConfig] = mutable.Buffer.empty
        Option(initial.scriptPath).foreach(p => builtIn.files(p) = Script)
        val io: TapAPIController.TapScriptUploadIO = TapAPIController.TapScriptUploadIO(
            readTap = n => taps.synchronized(taps.get(n).orNull),
            allTaps = () => taps.synchronized(taps.values.toList),
            repoConfig = () => None,
            storeFor = (_, _) => adapter(builtIn),
            write = t => { tapWrites += t; taps.synchronized(taps(t.name) = t) },
            writeVersioned = (t, _, _) => { tapWrites += t; taps.synchronized(taps(t.name) = t); t },
            loadAll = () => (taps.synchronized(taps.values.toList), Nil),
            readPipeline = n =>
                if (n == "sales-orders") PipelineConfig(name = n, catalog = "Sales", createdByKeyLabel = "session:ada")
                else if (n == "finance-ledger") PipelineConfig(name = n, catalog = "Finance", createdByKeyLabel = "session:ada")
                else null
        )
        def edit(name: String)(f: TapConfig => TapConfig): Unit = taps.synchronized(taps(name) = f(taps(name)))
    }

    private def upload(w: UploadWorld, name: String): ResponseEntity[String] = {
        val body = new java.util.HashMap[String, String]()
        body.put("tapName", name)
        body.put("script", "def fetch():\n    return [{'a': 2}]")
        new TapAPIController().storeScriptWith(body, authOff("/api/v1/tap/script"), w.io)
    }

    for (
        (what, change) <- Seq[(String, TapConfig => TapConfig)](
            "given another owner" -> (_.copy(createdByKeyLabel = "session:ada")),
            "moved to another catalog" -> (_.copy(catalog = "Finance")),
            "pointed at another target pipeline" -> (_.copy(targetPipeline = "finance-ledger"))
        )
    )
        test("A2 script upload: an upload whose tap was " + what + " while the script was stored answers 409 and does not repoint it") {
            val n = "fa-upload-" + what.replace(' ', '-')
            val w = new UploadWorld(stored(n))
            w.builtIn.onStore = () => w.edit(n)(change)
            assertChanged409(upload(w, n), n)
            assert(w.tapWrites.isEmpty, "repointed: " + w.tapWrites)
            assert(w.taps(n).scriptPath == stored(n).scriptPath)
        }

    test("A2 script upload: a description edit meanwhile still repoints (pin)") {
        val n = "fa-upload-description"
        val w = new UploadWorld(stored(n))
        w.builtIn.onStore = () => w.edit(n)(_.copy(description = "edited meanwhile"))
        val r = upload(w, n)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(w.taps(n).scriptPath != stored(n).scriptPath && w.taps(n).description == "edited meanwhile", w.taps(n).toString)
    }

    // ================================================================ review of 87381b69, findings 3 and 6

    // Round 2 of the fix round (finding 1, lead's rule): the answer names the tap's own reference, not the new object.
    test("finding 3: an AI fix that returns the same bytes at a new path does not repoint the tap, and answers the tap's own reference") {
        val n = "fa-fix-same-bytes"
        val w = new AiWorld(stored(n).copy(lastRunStatus = "failure"))
        val io = w.io.copy(fix = (name, _, _, _, _, _, _) => {
            w.scripts("tap-scripts/" + name + "_5a3eb17e.py") = Script // the same bytes
            TapFixResult(Script, jl("requests"), "tap-scripts/" + name + "_5a3eb17e.py")
        })
        val body = new java.util.HashMap[String, String]()
        body.put("tapName", n)
        body.put("script", Script)
        body.put("diagnosis", "d")
        body.put("logs", "l")
        body.put("error", "e")
        body.put("oldScriptPath", stored(n).scriptPath)
        body.put("priorIterations", "[]")
        val r = new TapAPIController().fixScriptWith(body, authOff("/api/v1/tap/fix"), io)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(r.getBody.contains(stored(n).scriptPath) && !r.getBody.contains("_5a3eb17e.py"), r.getBody)
        assert(w.writes.isEmpty, "the tap was moved to another reference with no version: " + w.writes)
        assert(w.taps(n).scriptPath == stored(n).scriptPath)
    }

    private class RepoStore extends CodeStore {
        val storage = "github"
        @volatile var onStore: () => Unit = () => ()
        override def readScript(ref: ScriptRef): Option[String] = Some(Script)
        override def storeScript(name: String, script: String, prior: ScriptRef, actor: String): StoredScript = {
            onStore()
            StoredScript("github", scriptRepoPath = "datris-taps/" + name + ".py", scriptCommitSha = "c0ffee1")
        }
        override def deleteScript(ref: ScriptRef): Unit = ()
        override def scriptExists(ref: ScriptRef): Boolean = true
    }

    for (
        (what, change) <- Seq[(String, TapConfig => TapConfig)](
            "given another owner" -> (_.copy(createdByKeyLabel = "session:ada")),
            "moved to another catalog" -> (_.copy(catalog = "Finance"))
        )
    )
        test("finding 6: a storage move whose tap was " + what + " while the script was copied answers 409 and does not move it") {
            val n = "fa-move-" + what.replace(' ', '-')
            val w = new UploadWorld(stored(n))
            val repo = new RepoStore
            repo.onStore = () => w.edit(n)(change)
            val io = w.io.copy(storeFor = (storage, existing) => if (storage == "github") adapter(repo) else adapter(w.builtIn))
            val body = new java.util.HashMap[String, String]()
            body.put("tapName", n)
            body.put("target", "github")
            val r = new CodeRepoAPIController().migrateStorageWith(body, authOff("/api/v1/tap/migrate-storage"), io)
            assertChanged409(r, n)
            assert(w.tapWrites.isEmpty, w.tapWrites.toString)
            assert(w.taps(n).scriptStorage == null)
        }
}
