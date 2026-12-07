package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{CodeStore, ScriptRef, SecretNames, StoredScript, TapCodeStore, TapConfigIO, TapFixResult}
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: Concurrent writes to one tap (plans/stories/tap-writes-serialised.md),
  * PART 2 (Decisions 3 and 4), Acceptance block `TapSaveServerOwnedFieldsSpec`
  * plus the single-purpose definition writers. Part 2 may be deferred to
  * plans/stories/tap-definition-writes-serialised.md (Decision 8): every test
  * here belongs to it; nothing in Part 1 depends on this file.
  *
  * Decision 3 (saves, `POST /tap` through `saveTapScoped`): under
  * `TapConfigIO.withTapLock(name)`, just before the versioned write, the save
  * re-reads the tap THROUGH `io.readTap` and takes every server-owned field
  * from that fresh document: all `lastRun*` (status, time, record count,
  * error, data type, columns, trigger, retry-safe, used-callback), all seven
  * `lastTestRun*`, `retryCount`, `createdByKeyLabel`, `createdAt`. Whatever
  * the body says about them is ignored (the UI echoes its 5 s list copy; an
  * MCP update body omits them). The save's definition still wins over a
  * concurrent definition edit, as today; no 409. A create (nothing stored)
  * is as today.
  *
  * Decision 4 (script store `storeScriptWith`, AI repoint
  * `repointUnlessGated`, storage move `migrateStorageWith`; also drift pull,
  * ordered enable, catalog restore's dependency re-stamp): the write applies
  * only the writer's own fields to the tap re-read under the tap's lock
  * (through the IO's `readTap`, written through its `write` /
  * `writeVersioned`, or `TapConfigIO.updateStored(name, io.readTap, io.write)`),
  * and `TapCronGate.check` is evaluated again on that fresh tap: a tap that
  * became scheduled meanwhile is not repointed at untested bytes.
  *
  * No IO case class gains a constructor argument (`TapSaveIO`, `TapAiIO`,
  * `TapScriptUploadIO`, `TapOwnerChangeIO` call sites compile unchanged); a
  * helper such as `def update(name)(f)` built over `readTap`/`write` may be
  * added as a MEMBER of the case class (like `TapScriptUploadIO.memoised`).
  *
  * NOTE for the implementer: `TapCronGate.check` is not pure. For a built-in
  * (MinIO) script it reads the script object through
  * `TapScriptIdentity.of(incoming)`, an object-store read; Decision 5 allows
  * only config-DB reads inside a tap lock. Compute identities outside the
  * lock and pass them in, or accept the read in the lock and say so.
  */
class TapSaveServerOwnedFieldsSpec extends AnyFunSuite with BeforeAndAfterEach {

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

    /** A stored tap with every server-owned field set. */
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
        lastRunStatus = "running",
        lastRunTime = "2026-11-30 09:00:00",
        lastRunRecordCount = 17,
        lastRunError = null,
        lastRunDataType = "json",
        lastRunColumns = jl("a", "b"),
        lastRunTrigger = "cron",
        lastRunRetrySafe = true,
        retryCount = 2,
        lastRunUsedCallback = true,
        lastTestRunStatus = "success",
        lastTestRunTime = "2026-11-29 08:00:00",
        lastTestRunRecordCount = 5,
        lastTestRunError = null,
        lastTestRunDataType = "json",
        lastTestRunColumns = jl("a"),
        lastTestRunScriptId = "sha-1"
    )

    /** The server-owned fields of `t`, for comparison. */
    private def serverOwned(t: TapConfig): Seq[(String, Any)] = Seq(
        "lastRunStatus" -> t.lastRunStatus,
        "lastRunTime" -> t.lastRunTime,
        "lastRunRecordCount" -> t.lastRunRecordCount,
        "lastRunError" -> t.lastRunError,
        "lastRunDataType" -> t.lastRunDataType,
        "lastRunColumns" -> t.lastRunColumns,
        "lastRunTrigger" -> t.lastRunTrigger,
        "lastRunRetrySafe" -> t.lastRunRetrySafe,
        "lastRunUsedCallback" -> t.lastRunUsedCallback,
        "retryCount" -> t.retryCount,
        "lastTestRunStatus" -> t.lastTestRunStatus,
        "lastTestRunTime" -> t.lastTestRunTime,
        "lastTestRunRecordCount" -> t.lastTestRunRecordCount,
        "lastTestRunError" -> t.lastTestRunError,
        "lastTestRunDataType" -> t.lastTestRunDataType,
        "lastTestRunColumns" -> t.lastTestRunColumns,
        "lastTestRunScriptId" -> t.lastTestRunScriptId,
        "createdByKeyLabel" -> t.createdByKeyLabel,
        "createdAt" -> t.createdAt
    )

    private def assertServerOwnedFrom(expected: TapConfig, actual: TapConfig, what: String): Unit = {
        val wrong = serverOwned(expected).zip(serverOwned(actual)).collect { case ((k, e), (_, a)) if e != a => k + ": stored " + a + ", expected " + e }
        assert(wrong.isEmpty, what + ":\n" + wrong.mkString("\n"))
    }

    // ================================================================ the save (Decision 3)

    /** In-memory stores behind the save core. `duringValidation` runs once,
      * at the save's first listing read (`loadAll`): after the save read the
      * stored tap and before it writes, i.e. what another writer stores while
      * the save validates. */
    private class SaveStore(initial: TapConfig) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.name -> initial)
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
        def edit(name: String)(f: TapConfig => TapConfig): Unit = taps.synchronized(taps(name) = f(taps(name)))
    }

    private def save(store: SaveStore, body: TapConfig): Either[ResponseEntity[String], TapConfig] =
        new TapAPIController().saveTapInternalWith(body, null, authOff("/api/v1/tap"), restored = false, store.io)

    private def savedOk(store: SaveStore, body: TapConfig): TapConfig = {
        val r = save(store, body)
        assert(r.isRight, r.left.toOption.map(e => e.getStatusCode + " " + e.getBody).toString)
        assert(store.writes.size == 1, store.writes.toString)
        store.taps(body.name)
    }

    /** The body the UI sends: its 5 s list copy with the user's edit. */
    private def uiEcho(listCopy: TapConfig, description: String): TapConfig = listCopy.copy(description = description)

    /** The body an MCP update sends: the definition only. */
    private def mcpBody(t: TapConfig, description: String): TapConfig = TapConfig(
        name = t.name,
        description = description,
        scriptPath = t.scriptPath,
        targetPipeline = t.targetPipeline,
        catalog = t.catalog
    )

    test("a save whose body says success does not change a stored running status") {
        val n = "sof-body-success"
        val s = new SaveStore(stored(n))
        val body = uiEcho(
            stored(n).copy(
                lastRunStatus = "success",
                lastRunTime = "2026-11-30 08:00:00",
                retryCount = 0,
                lastRunRetrySafe = false,
                lastRunUsedCallback = false
            ),
            "edited"
        )
        val after = savedOk(s, body)
        assert(after.description == "edited", "the edit is saved")
        assert(after.lastRunStatus == "running", "a save does not take a tap out of running (the scheduler would start a second run): " + after.lastRunStatus)
        assertServerOwnedFrom(stored(n), after, "every server-owned field is the stored one")
    }

    test("a save whose body omits the run fields keeps the stored ones") {
        val n = "sof-body-omits"
        val s = new SaveStore(stored(n).copy(lastRunStatus = "failure", lastRunError = "boom"))
        val after = savedOk(s, mcpBody(stored(n), "edited by an agent"))
        assert(after.description == "edited by an agent")
        assertServerOwnedFrom(stored(n).copy(lastRunStatus = "failure", lastRunError = "boom"), after, "an MCP update body clears nothing")
    }

    // Whole-branch review A2 (lead ruling 3, 2026-12-01): the save's access
    // rules were decided on the tap before the owner change, so it is no
    // longer written over the new owner; it answers 409 and the owner change
    // stands (it was "stores the new owner" before).
    test("a save that validated before an owner change is not written, and the new owner stays") {
        val n = "sof-owner-change"
        val s = new SaveStore(stored(n))
        s.duringValidation = () => s.edit(n)(_.copy(createdByKeyLabel = "new-owner"))
        val r = save(s, uiEcho(stored(n), "edited"))
        assert(r.isLeft && r.left.get.getStatusCode.value == 409, r.toString)
        assert(s.writes.isEmpty, s.writes.toString)
        assert(s.taps(n).createdByKeyLabel == "new-owner", "the owner change is not undone by the save: " + s.taps(n).createdByKeyLabel)
    }

    test("a save that validated before a run started stores the run's status, and the UI's stale list copy changes no run or test field") {
        val n = "sof-run-during-save"
        val listCopy = stored(n).copy(lastRunStatus = "success", retryCount = 0, lastRunRetrySafe = false)
        val s = new SaveStore(listCopy)
        val running = listCopy.copy(lastRunStatus = "running", lastRunTime = "2026-11-30 09:30:00", lastRunTrigger = "cron", retryCount = 1)
        val stamped =
            running.copy(lastTestRunStatus = "failure", lastTestRunError = "boom", lastTestRunTime = "2026-11-30 09:31:00", lastTestRunScriptId = null)
        s.duringValidation = () => s.edit(n)(_ => stamped)
        val after = savedOk(s, uiEcho(listCopy, "edited"))
        assert(after.lastRunStatus == "running" && after.retryCount == 1, after.toString)
        assertServerOwnedFrom(stamped, after, "the run and test fields written during the save are kept")
        assert(after.description == "edited")
    }

    test("the save's definition wins over a definition edit made while it validated, as on v1.64.0 (pin)") {
        val n = "sof-definition-wins"
        val s = new SaveStore(stored(n))
        s.duringValidation = () => s.edit(n)(_.copy(description = "someone else's edit"))
        val after = savedOk(s, uiEcho(stored(n), "mine"))
        assert(after.description == "mine")
    }

    test("a save with no other writer stores what v1.64.0 stores (pin)") {
        val n = "sof-single-writer"
        val s = new SaveStore(stored(n))
        val after = savedOk(s, uiEcho(stored(n), "edited"))
        // byte-identical to v1.64.0 except the save's own update time
        assert(after.copy(updatedAt = null) == stored(n).copy(
            description = "edited",
            version = 5,
            updatedAt = null,
            inferredDependsOn = after.inferredDependsOn
        ))
        assert(after.updatedAt != stored(n).updatedAt)
    }

    test("a create with nothing stored is as on v1.64.0 (pin)") {
        val n = "sof-create"
        val s = new SaveStore(stored("other-tap"))
        val r = save(s, mcpBody(stored(n), "new"))
        assert(r.isRight, r.toString)
        val after = s.taps(n)
        assert(after.createdAt != null && after.createdAt == after.updatedAt, after.toString)
        assert(after.lastRunStatus == null && after.lastTestRunStatus == null && after.retryCount == 0 && !after.lastRunUsedCallback, after.toString)
        assert(after.version == 1)
    }

    // ================================================================ the script store (Decision 4)

    private val Prefix = "datris-taps/"

    /** A script store over a map of files; `onStore` runs inside each store
      * call (a slow repository commit, during which another writer edits
      * the tap). */
    private class FakeCodeStore(val storage: String) extends CodeStore {
        val files: mutable.Map[String, String] = mutable.LinkedHashMap.empty
        var stores = 0
        @volatile var onStore: () => Unit = () => ()
        private def pathOf(ref: ScriptRef): String = if (ref == null) null else if (storage == "github") ref.scriptRepoPath else ref.scriptPath
        override def readScript(ref: ScriptRef): Option[String] = Option(pathOf(ref)).flatMap(files.get)
        override def storeScript(name: String, script: String, prior: ScriptRef, actor: String): StoredScript = {
            onStore()
            stores += 1
            if (storage == "github") {
                val path =
                    if (prior != null && prior.storage == "github" && prior.scriptRepoPath != null && prior.scriptRepoPath.nonEmpty) prior.scriptRepoPath
                    else Prefix + name + ".py"
                files(path) = script
                StoredScript("github", scriptRepoPath = path, scriptCommitSha = "new" + stores + "sha")
            } else {
                val key = "tap-scripts/" + name + "_" + "%08x".format(stores) + ".py"
                files(key) = script
                StoredScript("minio", scriptPath = key)
            }
        }
        override def deleteScript(ref: ScriptRef): Unit = Option(pathOf(ref)).foreach(files.remove)
        override def scriptExists(ref: ScriptRef): Boolean = readScript(ref).isDefined
    }

    private def adapter(s: CodeStore): TapCodeStore = new TapCodeStore { protected val underlying: CodeStore = s }

    private class UploadWorld(initial: TapConfig) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.name -> initial)
        val repo = new FakeCodeStore("github")
        val builtIn = new FakeCodeStore("minio")
        val tapWrites: mutable.Buffer[TapConfig] = mutable.Buffer.empty
        Option(initial.scriptRepoPath).foreach(p => repo.files(p) = Script)
        Option(initial.scriptPath).foreach(p => builtIn.files(p) = Script)
        val io: TapAPIController.TapScriptUploadIO = TapAPIController.TapScriptUploadIO(
            readTap = n => taps.synchronized(taps.get(n).orNull),
            allTaps = () => taps.synchronized(taps.values.toList),
            repoConfig = () => Some(CodeRepoConfig(repo = "o/r", authSecretName = "s", enabled = true, pathPrefix = Prefix)),
            storeFor = (storage, existing) =>
                storage match {
                    case "github" => adapter(repo)
                    case "minio" | "builtin" => adapter(builtIn)
                    case _ => if (existing != null && existing.scriptStorage != "github") adapter(builtIn) else adapter(repo)
                },
            write = t => { tapWrites += t; taps.synchronized(taps(t.name) = t) },
            writeVersioned = (t, _, _) => { tapWrites += t; taps.synchronized(taps(t.name) = t); t },
            loadAll = () => (taps.synchronized(taps.values.toList), Nil),
            readPipeline = n => if (n == "sales-orders") PipelineConfig(name = n, catalog = "Sales", createdByKeyLabel = "session:ada") else null
        )
        def edit(name: String)(f: TapConfig => TapConfig): Unit = taps.synchronized(taps(name) = f(taps(name)))
    }

    /** A repository tap, tested on its current commit, not scheduled. */
    private def repoTap(name: String): TapConfig = stored(name).copy(
        scriptPath = null,
        scriptStorage = "github",
        scriptRepoPath = Prefix + name + ".py",
        scriptCommitSha = "abc1234",
        lastRunStatus = "success",
        lastTestRunStatus = "success",
        lastTestRunScriptId = "gh:abc1234",
        cronExpression = null
    )

    private def upload(w: UploadWorld, name: String): ResponseEntity[String] = {
        val body = new java.util.HashMap[String, String]()
        body.put("tapName", name)
        body.put("script", "def fetch():\n    return [{'a': 2}]")
        new TapAPIController().storeScriptWith(body, authOff("/api/v1/tap/script"), w.io)
    }

    test("a script repoint after a cron edit keeps the cron") {
        val n = "sof-store-vs-cron"
        val w = new UploadWorld(repoTap(n))
        // the tap is scheduled while its new script is being committed
        w.repo.onStore = () => w.edit(n)(_.copy(cronExpression = "0 0 * * * ?"))
        val r = upload(w, n)
        assert(r.getStatusCode.value == 200, r.getBody)
        val after = w.taps(n)
        assert(after.cronExpression == "0 0 * * * ?", "the cron set during the script store is kept: " + after)
        // TapCronGate.check on the fresh (now scheduled) tap: untested bytes are not scheduled
        assert(after.scriptCommitSha == "abc1234", "a scheduled tap was repointed at an untested commit: " + after.scriptCommitSha)
    }

    test("a script repoint after a description edit keeps the edit and points the tap at the new script") {
        val n = "sof-store-vs-edit"
        val w = new UploadWorld(repoTap(n))
        // An owner change meanwhile is no longer part of this edit: it answers
        // 409 since whole-branch review A2 (TapWritesFreshAccessSpec).
        w.repo.onStore = () => w.edit(n)(_.copy(description = "edited during the commit", lastRunStatus = "running"))
        val r = upload(w, n)
        assert(r.getStatusCode.value == 200, r.getBody)
        val after = w.taps(n)
        assert(after.scriptCommitSha == "new1sha", "the tap points at the new commit: " + after)
        assert(after.description == "edited during the commit" && after.lastRunStatus == "running", after.toString)
    }

    test("a script store with no other writer is as on v1.64.0 (pin)") {
        val n = "sof-store-alone"
        val w = new UploadWorld(repoTap(n))
        val r = upload(w, n)
        assert(r.getStatusCode.value == 200, r.getBody)
        val after = w.taps(n)
        assert(w.tapWrites.size == 1)
        assert(
            after.copy(scriptCommitSha = null, inferredDependsOn = null) == repoTap(n).copy(scriptCommitSha = null, inferredDependsOn = null),
            after.toString
        )
        assert(after.scriptCommitSha == "new1sha")
    }

    test("a storage move keeps an edit made while the script was copied") {
        val n = "sof-move-vs-edit"
        val w = new UploadWorld(repoTap(n))
        w.builtIn.onStore = () => w.edit(n)(_.copy(description = "edited during the move", enabled = false))
        val body = new java.util.HashMap[String, String]()
        body.put("tapName", n)
        body.put("target", "minio")
        val r = new CodeRepoAPIController().migrateStorageWith(body, authOff("/api/v1/tap/migrate-storage"), w.io)
        assert(r.getStatusCode.value == 200, r.getBody)
        val after = w.taps(n)
        assert(after.scriptStorage == "minio" && after.scriptPath != null, after.toString)
        assert(after.description == "edited during the move" && !after.enabled, "the edit is kept: " + after)
    }

    // ================================================================ the AI repoint (Decision 4)

    private class AiWorld(initial: TapConfig) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.name -> initial)
        val scripts: mutable.Map[String, String] = mutable.Map(initial.scriptPath -> Script)
        @volatile var armed = false
        @volatile var onScriptRead: () => Unit = () => ()
        val io: TapAPIController.TapAiIO = TapAPIController.TapAiIO(
            readTap = n => taps.synchronized(taps.get(n).orNull),
            readScript = t => {
                if (armed) { armed = false; onScriptRead() }
                scripts.get(t.scriptPath)
            },
            write = t => taps.synchronized(taps(t.name) = t),
            writeVersioned = (t, _, _) => { taps.synchronized(taps(t.name) = t); t },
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

    test("an AI script fix keeps an edit made while the repoint was being decided, and points the tap at the fixed script") {
        val n = "sof-fix-vs-edit"
        val w = new AiWorld(stored(n).copy(lastRunStatus = "failure"))
        w.onScriptRead = () => w.edit(n)(_.copy(description = "edited meanwhile", lastRunStatus = "running"))
        val body = new java.util.HashMap[String, String]()
        body.put("tapName", n)
        body.put("script", Script)
        body.put("diagnosis", "the endpoint moved")
        body.put("logs", "HTTP 301")
        body.put("error", "moved")
        body.put("oldScriptPath", stored(n).scriptPath)
        body.put("priorIterations", "[]")
        val r = new TapAPIController().fixScriptWith(body, authOff("/api/v1/tap/fix"), w.io)
        assert(r.getStatusCode.value == 200, r.getBody)
        val after = w.taps(n)
        assert(after.scriptPath == "tap-scripts/" + n + "_f1x3d000.py", "the tap points at the fixed script: " + after)
        assert(after.description == "edited meanwhile" && after.lastRunStatus == "running", "the edit is kept: " + after)
    }

    // ================================================================ writers with no store seam (source)

    private def source(rel: String): String = {
        val file = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel))
            .find(java.nio.file.Files.isRegularFile(_)).getOrElse(fail(rel + " not found"))
        new String(java.nio.file.Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8)
    }

    test("drift pull, ordered enable and the catalog restore's dependency re-stamp do not write back a stale whole copy (source)") {
        val repo = source("src/main/scala/ai/datris/api/CodeRepoAPIController.scala")
        val driftWhole = repo.contains("tap.copy(scriptCommitSha = headSha)")
        assert(!driftWhole, "drift pull writes the tap it read before the repository call")
        val catalog = source("src/main/scala/ai/datris/api/CatalogAPIController.scala")
        val enableWhole = catalog.contains("CatalogOps.withCatalogLock { TapConfigIO.writeVersioned(tap, note, actor) }")
        val restampWhole = catalog.contains("TapConfigIO.write(s)")
        assert(!enableWhole, "the ordered enable writes the tap read outside the lock")
        assert(!restampWhole, "the dependency re-stamp writes a loadAll() copy")
    }

    // ================================================================ plans/stories/tap-script-author-field.md

    // Story: A tap remembers who wrote its script. `scriptAuthor` and
    // `scriptAuthorKind` are server-owned: a save takes them from the stored
    // tap before anything else (`TapConfigIO.serverOwnedOf`), whatever its
    // body says; only a code change or take-over settles a new pair
    // (`TapScriptAuthor.settle` inside `writeVersionedWith`, not reached by
    // this spec's in-memory `writeVersioned`).

    private def authored(t: TapConfig): TapConfig = t.copy(scriptAuthor = "rag-k", scriptAuthorKind = "key")
    private def pairOf(t: TapConfig): (String, String) = (t.scriptAuthor, t.scriptAuthorKind)

    test("a save body naming scriptAuthor does not change the stored author") {
        val n = "sof-author-body"
        val s = new SaveStore(authored(stored(n)))
        val forged = uiEcho(authored(stored(n)), "edited").copy(scriptAuthor = "session:mallory", scriptAuthorKind = "user")
        val after = savedOk(s, forged)
        assert(after.description == "edited")
        assert(pairOf(after) == ("rag-k", "key"), "the body's author was stored: " + pairOf(after))
        // a body that omits them (an MCP update) clears nothing
        val s2 = new SaveStore(authored(stored(n)))
        assert(pairOf(savedOk(s2, mcpBody(stored(n), "edited by an agent"))) == ("rag-k", "key"))
        // the server-owned copy carries the pair
        val taken = TapConfigIO.serverOwnedOf(authored(stored(n)))(forged)
        assert(pairOf(taken) == ("rag-k", "key"), pairOf(taken).toString)
    }

    test("a create whose body names a script author does not store the body's author") {
        val n = "sof-author-create"
        val s = new SaveStore(stored("other-tap"))
        val r = save(s, mcpBody(stored(n), "new").copy(scriptAuthor = "foreign-key", scriptAuthorKind = "key"))
        assert(r.isRight, r.toString)
        assert(pairOf(s.taps(n)) != (("foreign-key", "key")), pairOf(s.taps(n)).toString)
    }

    test("an author-only difference is not a definition change (the pair is volatile for the script store)") {
        val t = stored("sof-author-volatile")
        assert(ai.datris.util.TapScriptStoreVersioning.sameDefinition(t, authored(t)))
    }

    test("an owner change keeps the author") {
        val keysOn = ScopeDenialFixtures.auditEnv()
        ScopeDenialFixtures.install(keysOn)
        ai.datris.audit.AuditLog.sinkOverride = (_: ai.datris.audit.AuditEntry) => ()
        try {
            val n = "sof-author-owner"
            val ada = User("ada", "h", User.RoleAdmin, null, null, null)
            val taps = mutable.LinkedHashMap(n -> authored(stored(n)).copy(createdByKeyLabel = "session:ada"))
            val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")
            val io = TapAPIController.TapOwnerChangeIO(
                readTap = x => taps.get(x).orNull,
                write = t => taps(t.name) = t,
                findUser = u => if (u == "ada") Some(ada) else None,
                keyByLabel = l => if (l == "mcp-agent") Some(ScopeDenialFixtures.key("mcp-agent", "*:*")) else None,
                readPipeline = x => if (x == salesOrders.name) salesOrders else null,
                secretOwner = _ => None,
                writeVersioned = (_, _, _) => fail("an owner change writes no version")
            )
            val body = new java.util.HashMap[String, String]()
            body.put("name", n)
            body.put("key", "mcp-agent")
            val admin = ScopeDenialFixtures.request(ai.datris.util.APIKeyValidator.resolveFromSession(ada), "POST", "/api/v1/tap/owner")._1
            val r = new TapAPIController().changeTapOwnerWith(body, admin, io)
            assert(r.getStatusCode.value == 200, r.getBody)
            assert(taps(n).createdByKeyLabel == "mcp-agent", taps(n).toString)
            assert(pairOf(taps(n)) == ("rag-k", "key"), pairOf(taps(n)).toString)
        } finally {
            ai.datris.audit.AuditLog.sinkOverride = null
            DatrisEnvironment.init(env)
            TenantContext.set(env)
        }
    }

    test("a run status write keeps the author") {
        val n = "sof-author-run"
        val taps = mutable.LinkedHashMap(n -> authored(stored(n)))
        // the run's copy was taken before the author was recorded
        val runCopy = stored(n).copy(lastRunStatus = "success", lastRunTime = "2026-12-07 09:00:00", retryCount = 0)
        TapConfigIO.writeRunStateWith(runCopy, x => taps.get(x).orNull, t => taps(t.name) = t)
        assert(taps(n).lastRunStatus == "success")
        assert(pairOf(taps(n)) == ("rag-k", "key"), pairOf(taps(n)).toString)
    }
}
