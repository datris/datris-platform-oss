package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{CallerVisibility, ScopeDenialFixtures, TapPrincipal, TapRunTokens}
import ai.datris.auth.TapPrincipal.{Full, Resolution}
import ai.datris.model._
import ai.datris.util.{
    APIKeyValidator,
    CodeStore,
    ScriptRef,
    StoredScript,
    TapCodeStore,
    TapLastEditor,
    TapOwnerChange,
    TapRunner,
    TapScriptStoreVersioning,
    TapState,
    UserStore
}
import com.google.gson.{JsonObject, JsonParser}
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._
import scala.collection.mutable

/** Whole-branch review of feature/row-header-and-enforcement, finding A1
  * (blocking), lead ruling 2 (option b, 2026-12-01). An owner change writes
  * no tap version and does NOT lift the hold of the tap's last script editor:
  * a limited identity's script does not gain an administrator's reads because
  * an administrator took ownership. So the owner-change answer (and the
  * dialog, which lists it) says when callback reads stay held to the last
  * script editor, and what lifts it: a user or key that holds the reads
  * changes the script. Storing the script again through `POST /tap/script`
  * counts as a script change by whoever stores it, even with the same bytes
  * (a new stored object, a new reference, a new version naming them); saving
  * the tap unchanged does not. */
class TapOwnerChangeLastEditorSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv() // API keys on
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        DatrisEnvironment.init(env)
        ScopeDenialFixtures.install(env)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(savedValues)
    }

    // ---------------------------------------------------------------- identities

    private val ada = User("ada", "h", User.RoleAdmin, null, null, null)
    private val adminSession = APIKeyValidator.resolveFromSession(ada)

    /** rag-builder shaped: may build and run what it created, holds no query. */
    private val ragK = ScopeDenialFixtures.key(
        "rag-k",
        "pipeline:create",
        "pipeline:read",
        "pipeline:run:owner=self",
        "tap:create",
        "tap:read",
        "tap:run:owner=self",
        "search:vector",
        "secret:read:_type=tap",
        "job:read"
    )

    /** Limited to catalog Sales. */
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
    private val users = Map("ada" -> ada, "rita" -> rita)
    private val keys = Map("rag-k" -> ragK, "mcp-agent" -> agentKey)
    private def findUser(n: String): Option[User] = users.get(UserStore.normalize(n))

    private val Script = "def fetch():\n    return [{'n': datris.query('select 1')}]"

    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "rag-k")

    /** Created and last edited by K; its last run read through the callback. */
    private def tapOfK(name: String): TapConfig = TapConfig(
        name = name,
        description = "orders",
        scriptPath = "tap-scripts/" + name + "_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "rag-k",
        createdAt = "2026-01-01 00:00:00",
        version = 1,
        lastRunStatus = "failure",
        lastRunUsedCallback = true,
        // stamped by the save that created it
        inferredDependsOn = new java.util.ArrayList[String]()
    )

    // ---------------------------------------------------------------- one world: tap store, version store, script store

    private class World(initial: TapConfig) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.name -> initial)
        val versions: mutable.Buffer[TapLastEditor.Snapshot] = mutable.Buffer(TapLastEditor.Snapshot(1, "2026-01-01 00:00:00", "rag-k", "created", initial))
        val files: mutable.Map[String, String] = mutable.Map(initial.scriptPath -> Script)
        var stores = 0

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

        val ownerIO: TapAPIController.TapOwnerChangeIO = TapAPIController.TapOwnerChangeIO(
            readTap = tap,
            write = t => taps.synchronized(taps(t.name) = t),
            findUser = findUser,
            keyByLabel = keys.get,
            readPipeline = n => if (n == salesOrders.name) salesOrders else null,
            secretOwner = _ => None,
            writeVersioned = versioned,
            lastEditor = n => lookup.lastScriptAuthors(n)
        )

        private val builtIn = new CodeStore {
            val storage = "minio"
            override def readScript(ref: ScriptRef): Option[String] = Option(ref).flatMap(r => Option(r.scriptPath)).flatMap(files.get)
            override def storeScript(name: String, script: String, prior: ScriptRef, actor: String): StoredScript = {
                stores += 1
                val key = "tap-scripts/" + name + "_" + "%08x".format(0xb0 + stores) + ".py"
                files(key) = script
                StoredScript("minio", scriptPath = key)
            }
            override def deleteScript(ref: ScriptRef): Unit = ()
            override def scriptExists(ref: ScriptRef): Boolean = readScript(ref).isDefined
        }

        val uploadIO: TapAPIController.TapScriptUploadIO = TapAPIController.TapScriptUploadIO(
            readTap = tap,
            allTaps = () => taps.synchronized(taps.values.toList),
            repoConfig = () => None,
            storeFor = (_, _) => new TapCodeStore { protected val underlying: CodeStore = builtIn },
            write = t => taps.synchronized(taps(t.name) = t),
            writeVersioned = versioned,
            loadAll = () => (taps.synchronized(taps.values.toList), Seq(salesOrders)),
            readPipeline = n => if (n == salesOrders.name) salesOrders else null
        )

        val saveIO: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
            readTap = tap,
            readPipeline = n => if (n == salesOrders.name) salesOrders else null,
            secretType = _ => None,
            scriptExists = t => t.scriptPath != null && files.contains(t.scriptPath),
            readScript = t => files.get(t.scriptPath),
            loadAll = () => (taps.synchronized(taps.values.toList), Seq(salesOrders)),
            writeVersioned = versioned,
            secretOwner = _ => None,
            repoPathPrefix = () => "datris-taps/"
        )

        /** The run's effects: owners and last editors resolved over this world. */
        val fx: TapRunner.Effects = new TapRunner.Effects {
            override def writeTap(t: TapConfig): Unit = ()
            override def readState(tapName: String): String = null
            override def commitState(state: TapState): Unit = ()
            override def writeRunLog(log: TapRunLog): Unit = ()
            override def readPipeline(name: String): PipelineConfig = null
            override def submit(s: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = "pt"
            override def resolveOwner(label: String): Resolution =
                if (label == null) Full else TapPrincipal.resolveEnforcedWith(label, findUser, keys.get)
            override def resolveLastEditor(tapName: String): List[Resolution] = lookup.identitiesWith(tapName, findUser, keys.get)
        }

        /** What a scheduled run's callback may read. */
        def callback(n: String): ResolvedKey = {
            val t = tap(n)
            val token = TapRunTokens.issue(t.name, None, 60, TapRunner.heldTo(t, "run", None, fx))
            try TapRunTokens.resolve(token).getOrElse(fail("the run token does not resolve"))
            finally TapRunTokens.revoke(token)
        }
    }

    private def adminRequest(path: String): HttpServletRequest = ScopeDenialFixtures.request(adminSession, "POST", path)._1

    private def changeOwnerToAda(w: World, n: String): JsonObject = {
        val body = new java.util.HashMap[String, String]()
        body.put("name", n)
        body.put("user", "ada")
        val r = new TapAPIController().changeTapOwnerWith(body, adminRequest("/api/v1/tap/owner"), w.ownerIO)
        assert(r.getStatusCode.value == 200, r.getStatusCode + " " + r.getBody)
        JsonParser.parseString(r.getBody).getAsJsonObject
    }

    private def warnings(o: JsonObject): List[String] = o.getAsJsonArray("warnings").asScala.map(_.getAsString).toList

    private def queries(rk: ResolvedKey): Boolean = CallerVisibility.holdsAny(rk, "query", "postgres")

    // ================================================================ A1

    test("owner K and last editor K, owner changed to an administrator: runs stay held to K, and the answer says so and what lifts it") {
        val n = "olk-held"
        val w = new World(tapOfK(n))
        assert(!queries(w.callback(n)), "before: held to K")
        val o = changeOwnerToAda(w, n)
        assert(o.get("changed").getAsBoolean && w.tap(n).createdByKeyLabel == "session:ada", o.toString)
        assert(w.versions.size == 1, "an owner change writes no tap version")
        // who the next run is held to
        val held = TapRunner.heldTo(w.tap(n), "run", None, w.fx)
        assert(held.reads.map(_.label).contains("rag-k"), "the last script editor still holds the run: " + held.reads.map(_.label))
        assert(!queries(w.callback(n)), "the next run still cannot query: the owner change did not lift K's hold")
        // what the answer says
        val ws = warnings(o)
        val editor = ws.filter(_.contains("last script editor 'rag-k'"))
        assert(editor.size == 1, "the answer does not say reads stay held to the last script editor: " + ws)
        assert(editor.head.contains("cannot query data"), editor.head)
        assert(editor.head.contains("takeOverScript") && editor.head.contains("Take over the script"), "names the remedy: " + editor.head)
        assert(editor.head.contains("unchanged does not"), "says an unchanged save does not count: " + editor.head)
        assert(o.getAsJsonArray("lastScriptEditors").asScala.map(_.getAsString).toList == List("rag-k"), o.toString)
    }

    test("an unchanged save by the administrator mints no version and does not lift K's hold") {
        val n = "olk-unchanged-save"
        val w = new World(tapOfK(n))
        changeOwnerToAda(w, n)
        val r = new TapAPIController().saveTapInternalWith(w.tap(n), null, adminRequest("/api/v1/tap"), restored = false, w.saveIO)
        assert(r.isRight, r.left.toOption.map(_.getBody).toString)
        assert(w.versions.size == 1, "an unchanged save minted a version: " + w.versions.map(_.changeNote))
        assert(w.lookup.lastScriptAuthors(n) == List("rag-k"))
        assert(!queries(w.callback(n)))
    }

    test("a description or cron edit by the administrator does not lift K's hold either") {
        val n = "olk-edit"
        val w = new World(tapOfK(n))
        changeOwnerToAda(w, n)
        val r =
            new TapAPIController().saveTapInternalWith(w.tap(n).copy(description = "reviewed"), null, adminRequest("/api/v1/tap"), restored = false, w.saveIO)
        assert(r.isRight, r.left.toOption.map(_.getBody).toString)
        assert(w.versions.size == 2 && w.versions.last.createdBy == "session:ada")
        assert(w.lookup.lastScriptAuthors(n) == List("rag-k"))
        assert(!queries(w.callback(n)))
    }

    private def store(w: World, n: String, request: HttpServletRequest, script: String = Script, takeOver: Boolean = false) = {
        val body = new java.util.HashMap[String, String]()
        body.put("tapName", n)
        body.put("script", script)
        if (takeOver) body.put("takeOverScript", "true")
        new TapAPIController().storeScriptWith(body, request, w.uploadIO)
    }

    test("the remedy: the administrator takes over the script (takeOverScript); it is a new version by the administrator, and runs read as the administrator") {
        val n = "olk-restore"
        val w = new World(tapOfK(n))
        changeOwnerToAda(w, n)
        val r = store(w, n, adminRequest("/api/v1/tap/script"), takeOver = true) // the same bytes
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(JsonParser.parseString(r.getBody).getAsJsonObject.get("scriptEditor").getAsString == "session:ada", r.getBody)
        // round 2, finding 3: a take-over of the same content stores nothing and leaves the tap on its script
        assert(w.tap(n).scriptPath == tapOfK(n).scriptPath && w.stores == 0, "something was stored")
        assert(w.versions.size == 2, "storing the script again minted no version: " + w.versions.map(_.changeNote))
        assert(w.versions.last.createdBy == "session:ada" && w.versions.last.changeNote == TapLastEditor.TakeOverNote, w.versions.last.toString)
        assert(w.lookup.lastScriptAuthors(n) == List("session:ada"))
        assert(queries(w.callback(n)), "the next run reads as the administrator")
    }

    test("no warning about the last script editor when it does not narrow reads, or when the tap's last run did not use the callback") {
        val n = "olk-quiet"
        val w = new World(tapOfK(n).copy(lastRunUsedCallback = false))
        assert(warnings(changeOwnerToAda(w, n)).isEmpty)
        val m = "olk-admin-edited"
        val w2 = new World(tapOfK(m))
        w2.versions.clear()
        w2.versions += TapLastEditor.Snapshot(1, "2026-01-01 00:00:00", "session:ada", "created", tapOfK(m))
        assert(warnings(changeOwnerToAda(w2, m)).isEmpty)
    }

    // ================================================================ review of 87381b69, finding 1: "stored again" is explicit

    private def limitedRequest(path: String) = ScopeDenialFixtures.request(APIKeyValidator.resolveFromSession(rita), "POST", path)._1
    private def keyRequest(path: String) = ScopeDenialFixtures.request(agentKey, "POST", path)._1

    for (
        (who, req) <- Seq[(String, String => HttpServletRequest)](
            "a user limited to Sales (tap editor Save)" -> limitedRequest,
            "an MCP key (create_tap / update_tap with the script)" -> keyRequest
        )
    )
        test("an unchanged script stored and the tap saved by " + who + ": no write, no version, the last script editor unchanged") {
            val n = "olk-unchanged-" + who.take(8).replace(' ', '-')
            val w = new World(tapOfK(n).copy(createdByKeyLabel = "session:ada"))
            val before = w.tap(n)
            val r = store(w, n, req("/api/v1/tap/script"))
            assert(r.getStatusCode.value == 200, r.getBody)
            val ref = JsonParser.parseString(r.getBody).getAsJsonObject
            assert(ref.get("scriptPath").getAsString == before.scriptPath, "the existing reference is returned: " + r.getBody)
            assert(!ref.has("scriptEditor"), r.getBody)
            assert(w.stores == 0, "a duplicate object was stored")
            assert(w.tap(n) eq before, "the tap was written")
            val saved = new TapAPIController().saveTapInternalWith(w.tap(n), null, req("/api/v1/tap"), restored = false, w.saveIO)
            assert(saved.isRight, saved.left.toOption.map(_.getBody).toString)
            assert(w.versions.size == 1, "a version was minted: " + w.versions.map(v => v.createdBy + " " + v.changeNote))
            assert(w.lookup.lastScriptAuthors(n) == List("rag-k"))
        }

    test("sequence B: an administrator's description edit through the editor (unchanged script stored, then saved) does not lift K's hold") {
        val n = "olk-seq-b"
        val w = new World(tapOfK(n))
        changeOwnerToAda(w, n)
        assert(store(w, n, adminRequest("/api/v1/tap/script")).getStatusCode.value == 200)
        val r = new TapAPIController().saveTapInternalWith(w.tap(n).copy(description = "x"), null, adminRequest("/api/v1/tap"), restored = false, w.saveIO)
        assert(r.isRight)
        assert(w.versions.size == 2 && w.versions.last.changeNote == "updated", w.versions.map(_.changeNote).toString)
        assert(w.lookup.lastScriptAuthors(n) == List("rag-k"))
        assert(!queries(w.callback(n)))
    }

    test("a changed script stored without the field is a script change by the caller, as on v1.64.0 (pin)") {
        val n = "olk-changed"
        val w = new World(tapOfK(n))
        val r = store(w, n, adminRequest("/api/v1/tap/script"), script = Script + "\n# reviewed\n")
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(w.versions.size == 2 && w.versions.last.changeNote == TapScriptStoreVersioning.ScriptReplaced && w.versions.last.createdBy == "session:ada")
    }

    test("takeOverScript from the platform's own key (the UI with sign-in off) is refused: 400, nothing stored") {
        val n = "olk-ui-takeover"
        val w = new World(tapOfK(n))
        val ui = ScopeDenialFixtures.request(ScopeDenialFixtures.key("ui", "*:*"), "POST", "/api/v1/tap/script")._1
        val r = store(w, n, ui, takeOver = true)
        assert(r.getStatusCode.value == 400, r.getStatusCode + " " + r.getBody)
        assert(r.getBody.contains("takeOverScript"), r.getBody)
        assert(w.stores == 0 && w.versions.size == 1)
    }

    // ================================================================ findings 2 and 8: every author named; log-only qualified

    test("an unestablished script author: the answer names every examined author that narrows") {
        val n = "olk-many"
        val w = new World(tapOfK(n))
        w.versions.clear()
        for (i <- 1 to TapLastEditor.Window + 2)
            w.versions += TapLastEditor.Snapshot(
                i + 3,
                "2026-12-01 10:00:00",
                if (i % 2 == 0) "rag-k" else "session:ada",
                "updated",
                tapOfK(n).copy(description = "d" + i)
            )
        val o = changeOwnerToAda(w, n)
        assert(o.getAsJsonArray("lastScriptEditors").asScala.map(_.getAsString).toList == List("rag-k"), o.toString)
        assert(warnings(o).exists(_.contains("'rag-k'")), warnings(o).toString)
    }

    test("under CAPABILITY_ENFORCEMENT=log-only, an editor that narrows only by a missing capability is reported as logged, not applied") {
        val n = "olk-log-only"
        val w = new World(tapOfK(n))
        ai.datris.config.CapabilityInterceptor.enforceOverride = Some(false)
        try {
            val ws = warnings(changeOwnerToAda(w, n))
            assert(ws.exists(x => x.contains("'rag-k'") && x.contains("log-only")), ws.toString)
            assert(!ws.exists(_.startsWith("Callback reads are still held")), ws.toString)
        } finally ai.datris.config.CapabilityInterceptor.enforceOverride = None
    }

    // ================================================================ round 3: an author not in the history, or never recorded

    private def ioWith(w: World): TapAPIController.TapOwnerChangeIO = w.ownerIO.copy(authorOutcome = n => w.lookup.outcome(n))

    private def changeWith(w: World, n: String): List[String] = {
        val body = new java.util.HashMap[String, String]()
        body.put("name", n)
        body.put("user", "ada")
        val r = new TapAPIController().changeTapOwnerWith(body, adminRequest("/api/v1/tap/owner"), ioWith(w))
        assert(r.getStatusCode.value == 200, r.getBody)
        warnings(JsonParser.parseString(r.getBody).getAsJsonObject)
    }

    test("round 3: the owner-change answer says when the script's last author is no longer in the tap's history") {
        val n = "olk-unknown"
        val w = new World(tapOfK(n))
        w.versions.clear()
        for (i <- 30 to 35) w.versions += TapLastEditor.Snapshot(i, "t", "ui", "updated", tapOfK(n).copy(description = "d" + i))
        val ws = changeWith(w, n)
        assert(ws.exists(x => x.contains("no longer in the tap's history") && x.contains("Take over the script")), ws.toString)
    }

    test("round 3, finding 4: the owner-change answer says the script's author is not recorded for a tap whose history starts with a seed") {
        val n = "olk-seed"
        val w = new World(tapOfK(n))
        w.versions.clear()
        w.versions += TapLastEditor.Snapshot(1, "t", "system", "(seeded from pre-versioning state)", tapOfK(n))
        val ws = changeWith(w, n)
        assert(ws.exists(x => x.contains("not recorded") && x.contains("Take over the script")), ws.toString)
    }

    test("round 3, finding 2: the remedy says any user or key that may update the tap can take it over, and to read the script first") {
        assert(TapOwnerChange.Remedy.contains("Any user or key that may update the tap can take its script over"), TapOwnerChange.Remedy)
        assert(TapOwnerChange.Remedy.contains("read the script first"), TapOwnerChange.Remedy)
    }

    // ================================================================ plans/stories/tap-script-author-field.md

    // Story: A tap remembers who wrote its script. The owner change reads a
    // tap carrying a recorded author (`scriptAuthor` + `scriptAuthorKind`)
    // from the tap (TapScriptAuthor), never through the IO's history reads
    // (`lastEditor`, `authorOutcome`), which stay the fallback for
    // unrecorded taps; `lastScriptEditors` keeps its name, shape and value form.

    test("a recorded author whose version left the history: the answer still names it, holds the run to it, and reads no history") {
        val n = "olk-recorded"
        val w = new World(tapOfK(n).copy(scriptAuthor = "rag-k", scriptAuthorKind = "key"))
        w.versions.clear()
        for (i <- 30 to 35) w.versions += TapLastEditor.Snapshot(i, "t", "ui", "updated", tapOfK(n).copy(description = "d" + i))
        var historyReads = 0
        val io = w.ownerIO.copy(
            lastEditor = x => { historyReads += 1; w.lookup.lastScriptAuthors(x) },
            authorOutcome = x => { historyReads += 1; w.lookup.outcome(x) }
        )
        val body = new java.util.HashMap[String, String]()
        body.put("name", n)
        body.put("user", "ada")
        val r = new TapAPIController().changeTapOwnerWith(body, adminRequest("/api/v1/tap/owner"), io)
        assert(r.getStatusCode.value == 200, r.getBody)
        val o = JsonParser.parseString(r.getBody).getAsJsonObject
        assert(o.getAsJsonArray("lastScriptEditors").asScala.map(_.getAsString).toList == List("rag-k"), o.toString)
        val ws = warnings(o)
        assert(ws.exists(_.contains("last script editor 'rag-k'")), ws.toString)
        assert(!ws.exists(_.contains("no longer in the tap's history")), "a recorded author is not 'unknown': " + ws)
        assert(historyReads == 0, "the version history was read for a recorded tap")
        // the owner change keeps the author
        assert(w.tap(n).scriptAuthor == "rag-k" && w.tap(n).scriptAuthorKind == "key", w.tap(n).toString)
    }

    // Review follow-up 1: a tap recorded with no person or key author (kind
    // `none`, e.g. created by the platform and backfilled so) still gets
    // v1.65.0's "not recorded" warning, with no history read.
    test("a tap recorded with kind none whose last run used the callback: the answer says the script's author is not recorded") {
        val n = "olk-none"
        val w = new World(tapOfK(n).copy(scriptAuthor = null, scriptAuthorKind = "none", lastRunUsedCallback = true))
        var historyReads = 0
        val io = w.ownerIO.copy(
            lastEditor = x => { historyReads += 1; w.lookup.lastScriptAuthors(x) },
            authorOutcome = x => { historyReads += 1; w.lookup.outcome(x) }
        )
        val body = new java.util.HashMap[String, String]()
        body.put("name", n)
        body.put("user", "ada")
        val r = new TapAPIController().changeTapOwnerWith(body, adminRequest("/api/v1/tap/owner"), io)
        assert(r.getStatusCode.value == 200, r.getBody)
        val ws = warnings(JsonParser.parseString(r.getBody).getAsJsonObject)
        assert(ws.exists(x => x.contains("not recorded") && x.contains("Take over the script")), ws.toString)
        assert(historyReads == 0, "the version history was read for a recorded tap")
    }
}
