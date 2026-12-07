package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{CodeStore, ScriptRef, StoredScript, TapCodeStore, TapFixResult, TapScriptAuthorWorld}
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.mutable

/** Story: A tap remembers who wrote its script
  * (plans/stories/tap-script-author-field.md), the `TapScriptAuthorSpec`
  * bullets that name a request lane, driven through the lane's own entry
  * point (`saveTapInternalWith`, `restoreTapInternal`, `migrateStorageWith`,
  * all `private[api]`) over the REAL `TapConfigIO.writeVersionedWith`
  * ([[TapScriptAuthorWorld]]), plus Decision 5's "an import records the
  * importer". Lanes 1 and 2 stamp `VersionActor.author(request)`; the
  * storage move does not; `settle` decides on the tap the writer re-reads.
  */
class TapScriptAuthorLanesSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val keysOn: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(keysOn)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(savedValues)
    }

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](java.util.Arrays.asList(xs: _*))

    private val mcpAgent = ScopeDenialFixtures.key("mcp-agent", "*:*")
    private val importer = ScopeDenialFixtures.key("importer", "*:*")
    private def keyRequest(rk: ResolvedKey, path: String): HttpServletRequest = ScopeDenialFixtures.request(rk, "POST", path)._1

    private val Script = "def fetch():\n    return [{'a': 1}]"
    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")
    private val revOrders = PipelineConfig(name = "rev-orders", catalog = "Sales", createdByKeyLabel = "session:ada")
    private val pipelines = Seq(salesOrders, revOrders)

    private def byK(name: String): TapConfig = TapConfig(
        name = name,
        description = "orders",
        scriptPath = "tap-scripts/" + name + "_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        createdAt = "2026-01-01 00:00:00",
        packages = jl("requests"),
        scriptAuthor = "rag-k",
        scriptAuthorKind = "key"
    )

    private class Lanes(initial: TapConfig*) {
        val world = new TapScriptAuthorWorld
        initial.foreach(world.put)
        val files: mutable.Map[String, String] = mutable.Map(initial.filter(_.scriptPath != null).map(_.scriptPath -> Script): _*)
        val saveIO: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
            readTap = world.tap,
            readPipeline = n => pipelines.find(_.name == n).orNull,
            secretType = _ => None,
            scriptExists = t => t.scriptPath != null && files.contains(t.scriptPath),
            readScript = t => files.get(t.scriptPath),
            loadAll = () => (world.taps.synchronized(world.taps.values.toList), pipelines),
            writeVersioned = world.versioned,
            secretOwner = _ => None,
            repoPathPrefix = () => "datris-taps/"
        )
        def save(body: TapConfig, request: HttpServletRequest, restored: Boolean = false): Either[ResponseEntity[String], TapConfig] =
            new TapAPIController().saveTapInternalWith(body, null, request, restored, saveIO)
        def pair(n: String): (String, String) = world.pair(n)
    }

    private def ok(r: Either[ResponseEntity[String], TapConfig]): TapConfig = {
        assert(r.isRight, r.left.toOption.map(e => e.getStatusCode + " " + e.getBody).toString)
        r.right.get
    }

    // ================================================================ lane 2: the save

    test("a save that changes packages, the endpoint of an HTTP tap, or the script kind records its caller (through POST /tap)") {
        val n = "lane-packages"
        val l = new Lanes(byK(n))
        ok(l.save(byK(n).copy(packages = jl("pandas")), keyRequest(mcpAgent, "/api/v1/tap")))
        assert(l.pair(n) == ("mcp-agent", "key"), "packages: " + l.pair(n))

        val h = "lane-endpoint"
        val http = byK(h).copy(scriptPath = null, packages = null, scriptKind = "http", endpointUrl = "https://a.example.org/tap")
        val l2 = new Lanes(http)
        ok(l2.save(http.copy(endpointUrl = "https://b.example.org/tap"), keyRequest(mcpAgent, "/api/v1/tap")))
        assert(l2.pair(h) == ("mcp-agent", "key"), "endpoint: " + l2.pair(h))

        val k = "lane-kind"
        val l3 = new Lanes(byK(k))
        ok(l3.save(
            byK(k).copy(scriptPath = null, packages = null, scriptKind = "http", endpointUrl = "https://a.example.org/tap"),
            keyRequest(mcpAgent, "/api/v1/tap")
        ))
        assert(l3.pair(k) == ("mcp-agent", "key"), "script kind: " + l3.pair(k))
    }

    test("a save that changes only the description or target keeps the author (through POST /tap)") {
        val n = "lane-target"
        val l = new Lanes(byK(n))
        val saved = ok(l.save(
            byK(n).copy(targetPipeline = "rev-orders", description = "moved", scriptAuthor = null, scriptAuthorKind = null),
            keyRequest(mcpAgent, "/api/v1/tap")
        ))
        assert(saved.targetPipeline == "rev-orders")
        assert(l.pair(n) == ("rag-k", "key"), l.pair(n).toString)
    }

    // ================================================================ lane 1: create, catalog import (Decision 5)

    test("an import records the importer") {
        val n = "lane-import"
        val l = new Lanes()
        l.files("tap-scripts/" + n + "_aaaa1111.py") = Script
        // an archive from another install: owner and author cleared on export, or a hand-edited body naming one
        val body = byK(n).copy(createdByKeyLabel = null, createdAt = null, scriptAuthor = "foreign-key", scriptAuthorKind = "key")
        ok(l.save(body, keyRequest(importer, "/api/v1/catalog/restore"), restored = true))
        assert(l.pair(n) == ("importer", "key"), l.pair(n).toString)
    }

    test("an import by the platform's own identity records none") {
        ScopeDenialFixtures.install(keysOn.copy(useApiKeys = false))
        val n = "lane-import-platform"
        val l = new Lanes()
        l.files("tap-scripts/" + n + "_aaaa1111.py") = Script
        ok(l.save(
            byK(n).copy(createdByKeyLabel = null, createdAt = null),
            ScopeDenialFixtures.request(null, "POST", "/api/v1/catalog/restore")._1,
            restored = true
        ))
        assert(l.world.tap(n).scriptAuthorKind == "none", l.pair(n).toString)
    }

    test("a create by a key records the key") {
        val n = "lane-create"
        val l = new Lanes()
        l.files("tap-scripts/" + n + "_aaaa1111.py") = Script
        ok(l.save(byK(n).copy(createdByKeyLabel = null, createdAt = null, scriptAuthor = null, scriptAuthorKind = null), keyRequest(mcpAgent, "/api/v1/tap")))
        assert(l.pair(n) == ("mcp-agent", "key"), l.pair(n).toString)
    }

    // ================================================================ lane 3: version restore (Decision 6)

    test("a version restore records the restorer and never the snapshot's author (through the restore save)") {
        val n = "lane-restore"
        val live = byK(n)
        val l = new Lanes(live)
        val oldPath = "tap-scripts/" + n + "_0ld00001.py"
        l.files(oldPath) = Script
        val snap = byK(n).copy(scriptPath = oldPath, scriptAuthor = "session:old", scriptAuthorKind = "user")
        val candidate = EntityVersionAPIController.tapRestoreCandidate(n, snap, live)
        val r = new TapAPIController().restoreTapInternal(
            candidate,
            live,
            2,
            ResponseEntity.status(404).body[String]("hidden"),
            keyRequest(mcpAgent, "/api/v1/tap/version/restore"),
            l.saveIO
        )
        ok(r)
        assert(l.world.tap(n).scriptPath == oldPath)
        assert(l.pair(n) == ("mcp-agent", "key"), l.pair(n).toString)
    }

    // ================================================================ lane 7: storage move

    test("a storage move keeps the author (through the storage move)") {
        val n = "lane-move"
        val repoTap = byK(n).copy(scriptPath = null, scriptStorage = "github", scriptRepoPath = "datris-taps/" + n + ".py", scriptCommitSha = "abc1234")
        val world = new TapScriptAuthorWorld
        world.put(repoTap)
        val repoFiles = mutable.Map("datris-taps/" + n + ".py" -> Script)
        val builtInFiles = mutable.Map[String, String]()
        def store(kind: String, files: mutable.Map[String, String]): TapCodeStore = new TapCodeStore {
            protected val underlying: CodeStore = new MapCodeStore(kind, files)
        }
        val io = TapAPIController.TapScriptUploadIO(
            readTap = world.tap,
            allTaps = () => world.taps.values.toList,
            repoConfig = () => Some(CodeRepoConfig(repo = "o/r", authSecretName = "s", enabled = true, pathPrefix = "datris-taps/")),
            storeFor = (storage, existing) =>
                storage match {
                    case "github" => store("github", repoFiles)
                    case "minio" | "builtin" => store("minio", builtInFiles)
                    case _ => if (existing != null && existing.scriptStorage == "github") store("github", repoFiles) else store("minio", builtInFiles)
                },
            write = t => { world.put(t); () },
            writeVersioned = world.versioned,
            loadAll = () => (world.taps.values.toList, pipelines),
            readPipeline = n => pipelines.find(_.name == n).orNull
        )
        val body = new java.util.HashMap[String, String]()
        body.put("tapName", n)
        body.put("target", "minio")
        val r = new CodeRepoAPIController().migrateStorageWith(body, keyRequest(mcpAgent, "/api/v1/tap/migrate-storage"), io)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(world.tap(n).scriptStorage == "minio", world.tap(n).toString)
        assert(world.pair(n) == ("rag-k", "key"), world.pair(n).toString)
    }

    private class MapCodeStore(val storage: String, files: mutable.Map[String, String]) extends CodeStore {
        override def readScript(ref: ScriptRef): Option[String] =
            Option(ref).flatMap(r => Option(if (storage == "github") r.scriptRepoPath else r.scriptPath)).flatMap(files.get)
        override def storeScript(name: String, script: String, prior: ScriptRef, actor: String): StoredScript = {
            val key = "tap-scripts/" + name + "_c0ffee00.py"
            files(key) = script
            StoredScript("minio", scriptPath = key)
        }
        override def deleteScript(ref: ScriptRef): Unit = ()
        override def scriptExists(ref: ScriptRef): Boolean = readScript(ref).isDefined
    }

    // ================================================================ wiring (source)

    private def source(rel: String): String = {
        val file = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel))
            .find(java.nio.file.Files.isRegularFile(_)).getOrElse(fail(rel + " not found"))
        new String(java.nio.file.Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8)
    }

    test("wiring: the versioned writer settles the author, and the request lanes stamp VersionActor.author (source)") {
        assert(source("src/main/scala/ai/datris/util/TapConfigIO.scala").contains("TapScriptAuthor.settle("))
        assert(source("src/main/scala/ai/datris/api/TapAPIController.scala").contains("VersionActor.author("))
        assert(source("src/main/scala/ai/datris/api/CodeRepoAPIController.scala").contains("VersionActor.author("), "the drift pull stamps the puller")
    }

    // ================================================================ review follow-up 2: the AI and drift-pull lanes

    /** A key whose label is also a username: the lane names it as the key. */
    private val sharedKey = ScopeDenialFixtures.key("shared", "*:*")

    test("an AI script fix by a key whose label is also a username records the key (through POST /tap/fix)") {
        val n = "lane-ai-fix"
        val w = new TapScriptAuthorWorld
        w.put(byK(n))
        val fixedPath = "tap-scripts/" + n + "_f1x3d000.py"
        val scripts = mutable.Map(byK(n).scriptPath -> Script)
        val io = TapAPIController.TapAiIO(
            readTap = w.tap,
            readScript = t => scripts.get(t.scriptPath),
            write = t => { w.put(t); () },
            writeVersioned = w.versioned,
            secretType = _ => Some(Some(ai.datris.util.SecretNames.TapScopeTap)),
            secretOwner = _ => None,
            generate = (_, _, _, _, _) => throw new IllegalStateException("not used"),
            fix = (_, _, _, _, _, _, _) => {
                scripts(fixedPath) = "def fetch():\n    return [{'a': 3}]"
                TapFixResult("def fetch():\n    return [{'a': 3}]", jl("requests"), fixedPath)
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
        body.put("oldScriptPath", byK(n).scriptPath)
        body.put("priorIterations", "[]")
        val r = new TapAPIController().fixScriptWith(body, keyRequest(sharedKey, "/api/v1/tap/fix"), io)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(w.tap(n).scriptPath == fixedPath, w.tap(n).toString)
        assert(w.pair(n) == ("shared", "key"), w.pair(n).toString)
    }

    test("a drift pull by a key whose label is also a username records the key (the pull's versioned write)") {
        val n = "lane-pull"
        val repoTap = byK(n).copy(scriptPath = null, scriptStorage = "github", scriptRepoPath = "datris-taps/" + n + ".py", scriptCommitSha = "abc1234")
        val w = new TapScriptAuthorWorld
        w.put(repoTap)
        val applied = CodeRepoAPIController.applyDriftPull(repoTap, "fff9999aaaa", keyRequest(sharedKey, "/api/v1/tap/script/pull"), w.tap, w.versioned)
        assert(applied)
        assert(w.tap(n).scriptCommitSha == "fff9999aaaa", w.tap(n).toString)
        assert(w.pair(n) == ("shared", "key"), w.pair(n).toString)
        assert(w.versionsOf(n).last.createdBy == "shared")
    }
}
