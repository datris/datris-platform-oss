package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{
    APIKeyValidator,
    CodeStore,
    ScriptRef,
    StoredScript,
    TapCodeStore,
    TapFixResult,
    TapLastEditor,
    TapScriptIdentity,
    TapScriptStoreVersioning,
    UserStore
}
import com.google.gson.JsonParser
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.mutable

/** Review round 2 of the fix round (6874779e), findings 1, 2, 3 and 8, over
  * a built-in store fake that reads back as the real one does
  * (MinIOUtility.readBucketObject: lines joined with "\n", the final newline
  * dropped). The rule: content the store considers the same as the tap's
  * current script never produces a new reference in an answer, a version,
  * or a change of last script editor, on any lane, unless it is an explicit
  * take-over or the tap does not run its own file. Every case is followed by
  * the save a client makes with the reference it got back. */
class TapScriptSameContentSpec extends AnyFunSuite with BeforeAndAfterEach {
    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _
    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        DatrisEnvironment.init(env)
        ScopeDenialFixtures.install(env)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
    }
    override def afterEach(): Unit = { AuditLog.sinkOverride = null; ScopeDenialFixtures.install(savedValues) }

    private val ada = User("ada", "h", User.RoleAdmin, null, null, null)
    private val adminSession = APIKeyValidator.resolveFromSession(ada)
    private val rita = User(
        "rita",
        "h",
        User.RoleEditor,
        null,
        null,
        null,
        restricted = true,
        catalogGrants = { val m = new java.util.HashMap[String, String](); m.put("Sales", "edit"); m }
    )
    private val agentKey = ScopeDenialFixtures.key("mcp-agent", "*:*")
    private val Script = "def fetch():\n    return [{'n': 1}]"
    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")

    /** As MinIOUtility.readBucketObject: lines joined with "\n", no trailing one. */
    private def asMinioReads(text: String): String = {
        val r = new java.io.BufferedReader(new java.io.StringReader(text))
        Stream.continually(r.readLine()).takeWhile(_ != null).mkString("\n")
    }

    private class World(initial: TapConfig, github: Boolean = false, author: String = "session:ada") {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.name -> initial)
        val versions: mutable.Buffer[TapLastEditor.Snapshot] = mutable.Buffer(TapLastEditor.Snapshot(1, "2026-01-01 00:00:00", author, "created", initial))
        val files: mutable.Map[String, String] = mutable.Map()
        val deleted: mutable.Buffer[String] = mutable.Buffer()
        var stores = 0
        @volatile var onStore: () => Unit = () => ()
        def tap(n: String): TapConfig = taps.synchronized(taps.get(n).orNull)
        private def versioned(t: TapConfig, note: String, actor: String): TapConfig = {
            val v = t.copy(version = versions.size + 1)
            taps.synchronized(taps(t.name) = v)
            versions += TapLastEditor.Snapshot(v.version, "2026-12-01 10:" + "%02d".format(versions.size) + ":00", actor, note, v)
            v
        }
        val lookup = new TapLastEditor.Lookup(new TapLastEditor.Store {
            def head(tapName: String): Option[TapLastEditor.Head] = versions.lastOption.map(_.head)
            def newest(tapName: String, limit: Int): List[TapLastEditor.Snapshot] = versions.reverse.take(limit).toList
        })
        private val builtIn = new CodeStore {
            val storage = "minio"
            override def readScript(ref: ScriptRef): Option[String] = Option(ref).flatMap(r => Option(r.scriptPath)).flatMap(files.get).map(asMinioReads)
            override def storeScript(name: String, script: String, prior: ScriptRef, actor: String): StoredScript = {
                onStore()
                stores += 1
                val key = "tap-scripts/" + name + "_" + "%08x".format(0xb0 + stores) + ".py"
                files(key) = script
                StoredScript("minio", scriptPath = key)
            }
            override def deleteScript(ref: ScriptRef): Unit = Option(ref).flatMap(r => Option(r.scriptPath)).foreach { p => deleted += p; files.remove(p) }
            override def scriptExists(ref: ScriptRef): Boolean = readScript(ref).isDefined
        }
        private val repo = new CodeStore {
            val storage = "github"
            override def readScript(ref: ScriptRef): Option[String] = Option(ref).flatMap(r => Option(r.scriptCommitSha)).flatMap(files.get)
            override def storeScript(name: String, script: String, prior: ScriptRef, actor: String): StoredScript = {
                stores += 1
                val sha = "c" + (1 + stores)
                files(sha) = script
                StoredScript("github", scriptRepoPath = prior.scriptRepoPath, scriptCommitSha = sha)
            }
            override def deleteScript(ref: ScriptRef): Unit = ()
            override def scriptExists(ref: ScriptRef): Boolean = readScript(ref).isDefined
        }
        val uploadIO: TapAPIController.TapScriptUploadIO = TapAPIController.TapScriptUploadIO(
            readTap = tap,
            allTaps = () => taps.synchronized(taps.values.toList),
            repoConfig = () => Some(CodeRepoConfig(repo = "o/r", authSecretName = "s", enabled = true, pathPrefix = "datris-taps/")),
            storeFor = (_, _) => new TapCodeStore { protected val underlying: CodeStore = if (github) repo else builtIn },
            write = t => taps.synchronized(taps(t.name) = t),
            writeVersioned = versioned,
            loadAll = () => (taps.synchronized(taps.values.toList), Seq(salesOrders)),
            readPipeline = n => if (n == salesOrders.name) salesOrders else null
        )
        val saveIO: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
            readTap = tap,
            readPipeline = n => if (n == salesOrders.name) salesOrders else null,
            secretType = _ => None,
            scriptExists = t => (t.scriptPath != null && files.contains(t.scriptPath)) || (t.scriptCommitSha != null && files.contains(t.scriptCommitSha)),
            readScript = t => Option(t.scriptPath).flatMap(files.get).map(asMinioReads).orElse(Option(t.scriptCommitSha).flatMap(files.get)),
            loadAll = () => (taps.synchronized(taps.values.toList), Seq(salesOrders)),
            writeVersioned = versioned,
            secretOwner = _ => None,
            repoPathPrefix = () => "datris-taps/"
        )
        def aiIO(fixed: String): TapAPIController.TapAiIO = TapAPIController.TapAiIO(
            readTap = tap,
            readScript = t => Option(t.scriptPath).flatMap(files.get).map(asMinioReads),
            write = t => taps.synchronized(taps(t.name) = t),
            writeVersioned = versioned,
            secretType = _ => Some(Some(ai.datris.util.SecretNames.TapScopeTap)),
            secretOwner = _ => None,
            generate = (_, _, _, _, _) => throw new IllegalStateException("not used"),
            fix = (name, _, _, _, _, _, _) => {
                stores += 1
                val p = "tap-scripts/" + name + "_f1f1f1f1.py"
                files(p) = fixed
                TapFixResult(fixed, new java.util.ArrayList[String](), p)
            },
            review = (_, _, _, _, _, _, _) => throw new IllegalStateException("not used"),
            optimize = (_, _, _, _, _, _, _) => throw new IllegalStateException("not used")
        )
    }

    private def store(w: World, n: String, request: HttpServletRequest, script: String, takeOver: Boolean = false) = {
        val body = new java.util.HashMap[String, String]()
        body.put("tapName", n)
        if (script != null) body.put("script", script)
        if (takeOver) body.put("takeOverScript", "true")
        new TapAPIController().storeScriptWith(body, request, w.uploadIO)
    }

    private def ref(r: org.springframework.http.ResponseEntity[String]) = JsonParser.parseString(r.getBody).getAsJsonObject
    private def str(r: org.springframework.http.ResponseEntity[String], f: String): String = {
        val o = ref(r); if (o.has(f) && !o.get(f).isJsonNull) o.get(f).getAsString else null
    }

    private def tapOf(name: String, owner: String = "session:ada"): TapConfig = TapConfig(
        name = name,
        description = "orders",
        scriptPath = "tap-scripts/" + name + "_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = owner,
        createdAt = "2026-01-01 00:00:00",
        version = 1,
        lastRunStatus = "success",
        lastRunUsedCallback = true,
        inferredDependsOn = new java.util.ArrayList[String]()
    )

    private def ritaReq(p: String) = ScopeDenialFixtures.request(APIKeyValidator.resolveFromSession(rita), "POST", p)._1
    private def keyReq(p: String) = ScopeDenialFixtures.request(agentKey, "POST", p)._1
    private def adminReq(p: String) = ScopeDenialFixtures.request(adminSession, "POST", p)._1

    /** The save a client makes with the reference the store gave back. */
    private def saveWith(w: World, n: String, scriptPath: String, req: String => HttpServletRequest): Unit = {
        val saved = new TapAPIController().saveTapInternalWith(w.tap(n).copy(scriptPath = scriptPath), null, req("/api/v1/tap"), restored = false, w.saveIO)
        assert(saved.isRight, saved.left.toOption.map(_.getBody).toString)
    }

    // ================================================================ finding 1: the store's notion of the same content

    for (
        (what, sent) <- Seq("a final newline" -> (Script + "\n"), "CRLF line ends" -> Script.replace("\n", "\r\n"), "no final newline" -> Script);
        (who, req) <- Seq[(String, String => HttpServletRequest)]("a user limited to Sales" -> ritaReq, "an MCP key" -> keyReq)
    )
        test("finding 1: the stored script sent again with " + what + " by " + who + ", then saved with the returned reference: nothing changes") {
            val n = "sc-" + what.take(4).trim.replace(' ', '-') + "-" + who.take(4).trim
            val w = new World(tapOf(n))
            w.files(tapOf(n).scriptPath) = Script + "\n" // the object as written
            val before = w.tap(n)
            val r = store(w, n, req("/api/v1/tap/script"), sent)
            assert(r.getStatusCode.value == 200, r.getBody)
            assert(str(r, "scriptPath") == before.scriptPath, "a new reference was answered: " + r.getBody)
            assert(w.files.keySet == Set(before.scriptPath), "an object was left behind: " + w.files.keySet)
            assert(w.tap(n) eq before)
            saveWith(w, n, str(r, "scriptPath"), req)
            assert(w.versions.size == 1, w.versions.map(v => v.createdBy + " " + v.changeNote).toString)
            assert(w.lookup.lastScriptAuthors(n) == List("session:ada"))
        }

    test("finding 1: an AI fix that returns the stored script with a final newline answers the tap's own reference; the follow-up save changes nothing") {
        val n = "sc-ai"
        val w = new World(tapOf(n).copy(lastRunStatus = "failure"))
        w.files(tapOf(n).scriptPath) = Script + "\n"
        val body = new java.util.HashMap[String, String]()
        body.put("tapName", n)
        body.put("script", Script)
        body.put("diagnosis", "d")
        body.put("logs", "l")
        body.put("error", "e")
        body.put("oldScriptPath", tapOf(n).scriptPath)
        body.put("priorIterations", "[]")
        val r = new TapAPIController().fixScriptWith(body, adminReq("/api/v1/tap/fix"), w.aiIO(Script + "\n"))
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(str(r, "scriptPath") == tapOf(n).scriptPath, "a new reference was answered: " + r.getBody)
        saveWith(w, n, str(r, "scriptPath"), adminReq)
        assert(w.versions.size == 1 && w.lookup.lastScriptAuthors(n) == List("session:ada"), w.versions.map(_.changeNote).toString)
    }

    // ================================================================ finding 2: a tap that does not run its own file

    test("finding 2: a tap running another tap's file, its script stored again under its own name: own copy, a version naming the caller") {
        val n = "sc-shared"
        val shared = "tap-scripts/other-tap_aaaa1111.py"
        val w = new World(tapOf(n).copy(scriptPath = shared), author = "rag-k")
        w.files(shared) = Script + "\n"
        val r = store(w, n, adminReq("/api/v1/tap/script"), Script)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(w.stores == 1 && w.tap(n).scriptPath != shared && w.tap(n).scriptPath.startsWith("tap-scripts/" + n + "_"), w.tap(n).scriptPath)
        assert(str(r, "scriptPath") == w.tap(n).scriptPath)
        assert(w.versions.size == 2 && w.versions.last.createdBy == "session:ada" && w.versions.last.changeNote == TapScriptStoreVersioning.ScriptStoredAgain)
        saveWith(w, n, str(r, "scriptPath"), adminReq)
        assert(w.versions.size == 2)
        assert(w.lookup.lastScriptAuthors(n) == List("session:ada"))
    }

    // ================================================================ findings 3 and 8: the storage-independent take-over

    private def assertTakenOver(w: World, n: String, r: org.springframework.http.ResponseEntity[String], before: TapConfig, by: String): Unit = {
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(str(r, "scriptEditor") == by, r.getBody)
        assert(w.stores == 0, "something was stored or committed")
        assert(w.versions.size == 2 && w.versions.last.createdBy == by && w.versions.last.changeNote == TapLastEditor.TakeOverNote, w.versions.toString)
        val after = w.tap(n)
        assert(
            TapLastEditor.sameCode(before, after) && after.cronExpression == before.cronExpression && after.lastTestRunScriptId == before.lastTestRunScriptId
        )
        assert(w.lookup.lastScriptAuthors(n) == List(by))
    }

    test("finding 3: take-over of a SCHEDULED built-in tap writes one version naming the caller; nothing stored, schedule and stamp kept") {
        val n = "sc-to-minio"
        val t = tapOf(n).copy(cronExpression = "0 0 * * * ?", lastTestRunStatus = "success", lastTestRunScriptId = TapScriptIdentity.ofText(Script + "\n"))
        val w = new World(t, author = "rag-k")
        w.files(t.scriptPath) = Script + "\n"
        assertTakenOver(w, n, store(w, n, adminReq("/api/v1/tap/script"), Script, takeOver = true), t, "session:ada")
        // (no follow-up save here: a save of a scheduled tap re-checks the test stamp against the live store)
    }

    test("finding 3: take-over of a SCHEDULED repository tap writes one version naming the caller; no commit") {
        val n = "sc-to-repo"
        val t = tapOf(n).copy(
            scriptPath = null,
            scriptStorage = "github",
            scriptRepoPath = "datris-taps/" + n + ".py",
            scriptCommitSha = "c1",
            cronExpression = "0 0 * * * ?",
            lastTestRunStatus = "success",
            lastTestRunScriptId = "gh:c1"
        )
        val w = new World(t, github = true, author = "rag-k")
        w.files("c1") = Script + "\n"
        assertTakenOver(w, n, store(w, n, adminReq("/api/v1/tap/script"), Script + "\n", takeOver = true), t, "session:ada")
    }

    test("finding 8: take-over of an HTTP tap (the field alone, no script) writes one version naming the caller") {
        val n = "sc-to-http"
        val t = tapOf(n).copy(scriptPath = null, scriptKind = "http", endpointUrl = "https://feed.example.org/v1")
        val w = new World(t, author = "rag-k")
        assertTakenOver(w, n, store(w, n, keyReq("/api/v1/tap/script"), null, takeOver = true), t, "mcp-agent")
    }

    test("finding 3: take-over with the field alone (no script) on a built-in tap") {
        val n = "sc-to-alone"
        val w = new World(tapOf(n), author = "rag-k")
        w.files(tapOf(n).scriptPath) = Script + "\n"
        assertTakenOver(w, n, store(w, n, adminReq("/api/v1/tap/script"), null, takeOver = true), tapOf(n), "session:ada")
    }

    test("finding 3: take-over with DIFFERENT content is an ordinary replacement ('script replaced'), the caller its editor") {
        val n = "sc-to-different"
        val w = new World(tapOf(n), author = "rag-k")
        w.files(tapOf(n).scriptPath) = Script + "\n"
        val r = store(w, n, adminReq("/api/v1/tap/script"), Script + "\n# reviewed\n", takeOver = true)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(w.stores == 1 && w.versions.last.changeNote == TapScriptStoreVersioning.ScriptReplaced && w.versions.last.createdBy == "session:ada")
        assert(str(r, "scriptEditor") == "session:ada")
    }

    test("a store with no script and no take-over is still refused") {
        val n = "sc-none"
        val w = new World(tapOf(n))
        val r = store(w, n, adminReq("/api/v1/tap/script"), null)
        assert(r.getStatusCode.value != 200, r.getBody)
    }

    // ================================================================ round 3, findings 3 and 6

    test("round 3, finding 3: takeOverScript for a tap that does not exist answers 404") {
        val w = new World(tapOf("sc-exists"))
        val r = store(w, "sc-missing", adminReq("/api/v1/tap/script"), null, takeOver = true)
        assert(r.getStatusCode.value == 404, r.getStatusCode + " " + r.getBody)
    }

    test("round 3, finding 6: a race that leaves the tap on another object with the same content answers the fresh tap's reference") {
        val n = "sc-race"
        val w = new World(tapOf(n))
        w.files(tapOf(n).scriptPath) = Script + "\n"
        val newer = "tap-scripts/" + n + "_cccccccc.py"
        val sent = Script + "\n# v2\n"
        w.onStore = () => { w.files(newer) = sent; w.taps.synchronized(w.taps(n) = w.taps(n).copy(scriptPath = newer)) }
        val r = store(w, n, adminReq("/api/v1/tap/script"), sent)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(str(r, "scriptPath") == newer, r.getBody)
    }
}
