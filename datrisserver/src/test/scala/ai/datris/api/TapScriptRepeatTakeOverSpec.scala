package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{
    APIKeyValidator,
    CodeStore,
    EntityVersionIO,
    ScriptRef,
    StoredScript,
    TapCodeStore,
    TapLastEditor,
    TapScriptAuthorWorld,
    TapScriptStoreVersioning
}
import com.google.gson.{JsonObject, JsonParser}
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.mutable

/** Story plans/stories/tap-small-leftovers-v1-66.md, Part A (owner ruling
  * 2026-12-08: decisions as recommended): taking over a tap script the caller
  * already holds writes nothing and says so.
  *
  *  - Decision 1: a repeated take-over by the recorded author (same label AND
  *    same kind, the pair `VersionActor.author(request)` names, the one the
  *    versioned writer would record) answers 200 with the existing reference
  *    plus `scriptEditor`, `scriptAuthor`, `scriptAuthorKind` and
  *    `changed: false`; every real take-over adds `changed: true`.
  *  - Decision 2: no audit row of its own; the request's ordinary row
  *    carries `takeOver: true, changed: false`, merged into the metadata on
  *    the request (`AuditLog.MetadataAttr`), as the owner-change no-op does.
  *
  * Runs over [[TapScriptAuthorWorld]] (the REAL `TapConfigIO.writeVersionedWith`,
  * so `TapScriptAuthor.settle` runs on every versioned write) and a built-in
  * store fake. `changed` is read with `getAsString`, so a JSON boolean or a
  * string both pass.
  *
  * Seam (Part A): `TapScriptAuthor.sameAuthor(tap: TapConfig, author: (String, String)): Boolean`
  * (story Step 2) is exercised in `util.TapScriptSameAuthorSpec`; this spec
  * drives `TapAPIController.storeScriptWith` only.
  *
  * Tests marked "passes today and after" pin behaviour this story must not
  * change; the others fail until Part A is built. */
class TapScriptRepeatTakeOverSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val audit = mutable.ArrayBuffer[AuditEntry]()

    override def beforeEach(): Unit = {
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => audit.synchronized { audit += e; () }
        GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv())
    }

    // ---------------------------------------------------------------- identities

    private val ada = User("ada", "h", User.RoleAdmin, null, null, null)
    private val bob = User("bob", "h", User.RoleEditor, null, null, null)
    private val shared = User("shared", "h", User.RoleEditor, null, null, null)
    private val rita =
        User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = ai.datris.util.InMemoryUserDb.grants("Sales" -> "edit"))
    private val mcpAgent = ScopeDenialFixtures.key("mcp-agent", "*:*")
    private val sharedKey = ScopeDenialFixtures.key("shared", "*:*")

    private def userReq(u: User): HttpServletRequest =
        ScopeDenialFixtures.request(APIKeyValidator.resolveFromSession(u), "POST", "/api/v1/tap/script")._1
    private def keyReq(rk: ResolvedKey): HttpServletRequest = ScopeDenialFixtures.request(rk, "POST", "/api/v1/tap/script")._1

    // ---------------------------------------------------------------- the world

    private val Script = "def fetch():\n    return [{'a': 1}]"
    private val Other = "def fetch():\n    return [{'a': 2}]"
    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")
    private val finLedger = PipelineConfig(name = "fin-ledger", catalog = "Finance", createdByKeyLabel = "session:ada")

    private def tapOf(name: String, author: String, kind: String, catalog: String = "Sales", target: String = "sales-orders"): TapConfig =
        TapConfig(
            name = name,
            description = "orders",
            scriptPath = "tap-scripts/" + name + "_aaaa1111.py",
            targetPipeline = target,
            catalog = catalog,
            createdByKeyLabel = "session:ada",
            createdAt = "2026-01-01 00:00:00",
            packages = new java.util.ArrayList[String](java.util.Arrays.asList("requests")),
            scriptAuthor = author,
            scriptAuthorKind = kind
        )

    private class World(initial: TapConfig) {
        val world = new TapScriptAuthorWorld
        world.put(initial.copy(version = 1))
        world.versions += EntityVersion(
            EntityVersionIO.docKey(initial.name, 1),
            initial.name,
            1,
            new com.google.gson.Gson().toJson(initial.copy(version = 1)),
            initial.scriptPath,
            "created",
            "2026-01-01 00:00:00",
            "ada"
        )
        val files: mutable.Map[String, String] = mutable.Map(initial.scriptPath -> Script)
        var stores = 0
        private val builtIn = new CodeStore {
            val storage = "minio"
            override def readScript(ref: ScriptRef): Option[String] = Option(ref).flatMap(r => Option(r.scriptPath)).flatMap(files.get)
            override def storeScript(name: String, script: String, prior: ScriptRef, actor: String): StoredScript = {
                stores += 1
                val key = "tap-scripts/" + name + "_" + "%08x".format(0xd0 + stores) + ".py"
                files(key) = script
                StoredScript("minio", scriptPath = key)
            }
            override def deleteScript(ref: ScriptRef): Unit = ()
            override def scriptExists(ref: ScriptRef): Boolean = readScript(ref).isDefined
        }
        val io: TapAPIController.TapScriptUploadIO = TapAPIController.TapScriptUploadIO(
            readTap = world.tap,
            allTaps = () => world.taps.synchronized(world.taps.values.toList),
            repoConfig = () => None,
            storeFor = (_, _) => new TapCodeStore { protected val underlying: CodeStore = builtIn },
            write = t => { world.put(t); () },
            writeVersioned = world.versioned,
            loadAll = () => (world.taps.synchronized(world.taps.values.toList), Seq(salesOrders, finLedger)),
            readPipeline = n => Seq(salesOrders, finLedger).find(_.name == n).orNull
        )
        def store(request: HttpServletRequest, script: String = null, takeOver: Boolean = true): ResponseEntity[String] = {
            val body = new java.util.HashMap[String, String]()
            body.put("tapName", initial.name)
            if (script != null) body.put("script", script)
            if (takeOver) body.put("takeOverScript", "true")
            new TapAPIController().storeScriptWith(body, request, io)
        }
        def versionCount: Int = world.versionsOf(initial.name).size
        def pair: (String, String) = world.pair(initial.name)
    }

    private def json(r: ResponseEntity[String]): JsonObject = JsonParser.parseString(r.getBody).getAsJsonObject
    private def field(r: ResponseEntity[String], f: String): String = {
        val o = json(r); if (o.has(f) && !o.get(f).isJsonNull) o.get(f).getAsString else null
    }
    private def metadataOf(request: HttpServletRequest): JsonObject =
        request.getAttribute(AuditLog.MetadataAttr) match {
            case o: JsonObject => o
            case other => fail("no audit metadata on the request: " + other)
        }

    // ================================================================ Acceptance A1: a repeat by the recorded author

    test("A1: a take-over by the recorded user (same label, kind user) answers 200 changed:false and writes nothing") {
        val w = new World(tapOf("rt-user", "session:ada", "user"))
        val before = w.world.tap("rt-user")
        val req = userReq(ada)
        val r = w.store(req)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(field(r, "changed") == "false", "the answer does not say nothing changed: " + r.getBody)
        assert(w.versionCount == 1, "a version was written: " + w.world.versionsOf("rt-user").map(_.changeNote))
        assert(w.world.tapWrites.get == 0 && w.stores == 0, "something was written or stored")
        assert(w.world.tap("rt-user") == before, "the tap changed")
        assert(field(r, "scriptPath") == before.scriptPath, "the existing reference is answered: " + r.getBody)
    }

    test("A1: the no-op answer carries scriptEditor, scriptAuthor and scriptAuthorKind (Decision 1)") {
        val w = new World(tapOf("rt-fields", "session:ada", "user"))
        val r = w.store(userReq(ada))
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(field(r, "changed") == "false", r.getBody)
        assert(field(r, "scriptEditor") != null, r.getBody)
        assert(field(r, "scriptAuthor") == "session:ada" && field(r, "scriptAuthorKind") == "user", r.getBody)
    }

    test("A1: a take-over by the recorded key (same label, kind key) answers changed:false and writes no version") {
        val w = new World(tapOf("rt-key", "mcp-agent", "key"))
        val r = w.store(keyReq(mcpAgent))
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(field(r, "changed") == "false", r.getBody)
        assert(w.versionCount == 1 && w.world.tapWrites.get == 0 && w.stores == 0, w.world.versionsOf("rt-key").map(_.changeNote).toString)
        assert(w.pair == ("mcp-agent", "key"))
    }

    test("A1 (the acceptance sequence): a first take-over writes one version (changed:true), the second by the same key writes none (changed:false)") {
        val w = new World(tapOf("rt-twice", "rag-k", "key"))
        val first = w.store(keyReq(mcpAgent))
        assert(first.getStatusCode.value == 200, first.getBody)
        assert(field(first, "changed") == "true", "a real take-over answers changed:true: " + first.getBody)
        assert(w.versionCount == 2 && w.pair == ("mcp-agent", "key"), w.world.versionsOf("rt-twice").map(_.changeNote).toString)
        val second = w.store(keyReq(mcpAgent))
        assert(second.getStatusCode.value == 200, second.getBody)
        assert(field(second, "changed") == "false", second.getBody)
        assert(w.versionCount == 2, "the repeat wrote a version: " + w.world.versionsOf("rt-twice").map(_.changeNote))
        assert(w.world.versionsOf("rt-twice").count(_.changeNote == TapLastEditor.TakeOverNote) == 1)
    }

    test("A1: the same script sent with takeOverScript by the recorded author is the same no-op") {
        val w = new World(tapOf("rt-same-script", "session:ada", "user"))
        val r = w.store(userReq(ada), script = Script)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(field(r, "changed") == "false", r.getBody)
        assert(w.versionCount == 1 && w.stores == 0, "something was written")
    }

    test("A1 (Decision 2): the no-op writes no audit row of its own; the request's metadata carries takeOver:true and changed:false") {
        val w = new World(tapOf("rt-audit", "session:ada", "user"))
        val req = userReq(ada)
        val prior = new JsonObject
        prior.addProperty("approvalId", "pa_kept")
        req.setAttribute(AuditLog.MetadataAttr, prior)
        val r = w.store(req)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(audit.synchronized(audit.isEmpty), "the controller wrote its own audit row: " + audit.map(_.toJson.toString))
        val md = metadataOf(req)
        assert(md.has("takeOver") && md.get("takeOver").getAsString == "true", md.toString)
        assert(md.has("changed") && md.get("changed").getAsString == "false", md.toString)
        assert(md.has("approvalId") && md.get("approvalId").getAsString == "pa_kept", "the metadata already on the request was dropped: " + md)
    }

    // ================================================================ Acceptance A2: other identities still record

    test("A2: a take-over by another user writes one version, records that user, and answers changed:true") {
        val w = new World(tapOf("rt-other-user", "session:ada", "user"))
        val r = w.store(userReq(bob))
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(field(r, "changed") == "true", r.getBody)
        assert(w.versionCount == 2 && w.pair == ("session:bob", "user"))
    }

    test("A2: a take-over by an API key named like the recorded user writes one version, records (key, key), answers changed:true") {
        val w = new World(tapOf("rt-name-as-key", "session:shared", "user"))
        val r = w.store(keyReq(sharedKey))
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(field(r, "changed") == "true", r.getBody)
        assert(w.versionCount == 2 && w.pair == ("shared", "key"), w.pair.toString)
    }

    test("A2: a take-over over a tap whose recorded kind is history writes one version, records the caller, answers changed:true") {
        val w = new World(tapOf("rt-history", "ada", "history"))
        val r = w.store(userReq(ada))
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(field(r, "changed") == "true", r.getBody)
        assert(w.versionCount == 2 && w.pair == ("session:ada", "user"), w.pair.toString)
    }

    // ---------------------------------------------------------------- pins: real take-overs unchanged

    private def assertRecorded(w: World, r: ResponseEntity[String], pair: (String, String)): Unit = {
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(w.versionCount == 2, "no version was written: " + w.world.versionsOf(w.world.taps.keys.head).map(_.changeNote))
        val last = w.world.versionsOf(w.world.taps.keys.head).last
        assert(last.changeNote == TapLastEditor.TakeOverNote, last.toString)
        assert(w.pair == pair, w.pair.toString)
        assert(w.stores == 0, "a take-over of the same content stores nothing")
        assert(audit.synchronized(audit.isEmpty), "the controller wrote an audit row of its own: " + audit.map(_.toJson.toString))
        assert(field(r, "scriptAuthor") == pair._1 && field(r, "scriptAuthorKind") == pair._2, r.getBody)
    }

    test("passes today and after: a first take-over (another key's script) writes one version naming the caller, no own audit row") {
        val w = new World(tapOf("rt-pin-first", "rag-k", "key"))
        assertRecorded(w, w.store(keyReq(mcpAgent)), ("mcp-agent", "key"))
    }

    test("passes today and after: a take-over by another user records that user") {
        val w = new World(tapOf("rt-pin-user", "session:ada", "user"))
        assertRecorded(w, w.store(userReq(bob)), ("session:bob", "user"))
    }

    test("passes today and after: the same name of another kind still records (user over key, key over user)") {
        val w1 = new World(tapOf("rt-pin-k2u", "shared", "key"))
        assertRecorded(w1, w1.store(userReq(shared)), ("session:shared", "user"))
        audit.synchronized(audit.clear())
        val w2 = new World(tapOf("rt-pin-u2k", "session:shared", "user"))
        assertRecorded(w2, w2.store(keyReq(sharedKey)), ("shared", "key"))
    }

    test("passes today and after: kinds history and none, and an unrecorded tap, still record the caller") {
        val w1 = new World(tapOf("rt-pin-hist", "ada", "history"))
        assertRecorded(w1, w1.store(userReq(ada)), ("session:ada", "user"))
        audit.synchronized(audit.clear())
        val w2 = new World(tapOf("rt-pin-none", null, "none"))
        assertRecorded(w2, w2.store(userReq(ada)), ("session:ada", "user"))
        audit.synchronized(audit.clear())
        val w3 = new World(tapOf("rt-pin-unrec", null, null))
        assertRecorded(w3, w3.store(userReq(ada)), ("session:ada", "user"))
    }

    test("passes today and after (A3): take-over with other content by the recorded author replaces the script as before") {
        val w = new World(tapOf("rt-pin-other", "session:ada", "user"))
        val r = w.store(userReq(ada), script = Other)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(w.stores == 1, "the script was not stored")
        val last = w.world.versionsOf("rt-pin-other").last
        assert(w.versionCount == 2 && last.changeNote == TapScriptStoreVersioning.ScriptReplaced, last.toString)
        assert(w.world.tap("rt-pin-other").scriptPath != tapOf("rt-pin-other", null, null).scriptPath, "not repointed")
        assert(w.pair == ("session:ada", "user"))
    }

    test("passes today and after: the same content stored again without takeOverScript writes nothing (recorded author or not)") {
        for ((who, req) <- Seq("the recorded author" -> userReq(ada), "another key" -> keyReq(mcpAgent))) {
            val w = new World(tapOf("rt-pin-plain", "session:ada", "user"))
            val r = w.store(req, script = Script, takeOver = false)
            assert(r.getStatusCode.value == 200, who + ": " + r.getBody)
            assert(w.versionCount == 1 && w.world.tapWrites.get == 0 && w.stores == 0, who + ": something was written")
            assert(w.pair == ("session:ada", "user"), who)
        }
    }

    test("passes today and after: a restricted user taking over a hidden tap it is recorded as author of still gets the 404, not a no-op") {
        val w = new World(tapOf("rt-pin-hidden", "session:rita", "user", catalog = "Finance", target = "fin-ledger"))
        val r = w.store(userReq(rita))
        assert(r.getStatusCode.value == 404, r.getStatusCode + " " + r.getBody)
        assert(w.versionCount == 1)
    }

    test("passes today and after: takeOverScript for a tap that does not exist still answers 404") {
        val w = new World(tapOf("rt-pin-exists", "session:ada", "user"))
        val body = new java.util.HashMap[String, String]()
        body.put("tapName", "rt-pin-missing")
        body.put("takeOverScript", "true")
        val r = new TapAPIController().storeScriptWith(body, userReq(ada), w.io)
        assert(r.getStatusCode.value == 404, r.getStatusCode + " " + r.getBody)
    }
}
