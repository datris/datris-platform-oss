package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{CapabilityDeniedException, ScopeDenialFixtures}
import ai.datris.model._
import ai.datris.util.{
    APIKeyValidator,
    CatalogArchive,
    CatalogOps,
    CodeStore,
    ScriptRef,
    SecretNames,
    StoredScript,
    TapCodeStore,
    TapGenerateResult,
    TapMemberSteps
}
import com.google.gson.JsonParser
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

/** Story: Three small tap access gaps, Part A: placeholder-named taps
  * (plans/stories/tap-placeholder-name-and-small-gaps.md). Owner rulings
  * 2026-12-07: A1 (a), A2 (a), A3 ship now, A4 not built.
  *
  * Required behaviour:
  *  - A tap name starting with `__catalog__` is refused with a 400 ("A tap
  *    name may not start with `__catalog__`: that prefix is reserved for
  *    catalog placeholders") on `POST /tap` when no real tap of that name is
  *    stored and the body is not placeholder-shaped (A1: a genuine
  *    placeholder, i.e. not HTTP, no `scriptPath`, no `scriptRepoPath`, no
  *    secret, AND no `targetPipeline` and no `cronExpression`; `enabled` is
  *    not part of the test); on a save that would make a stored genuine
  *    placeholder real; on `POST /tap/script` and a named
  *    `POST /tap/generate` unless a real tap of that name is stored. Before
  *    any model, store or secret read; nothing is written.
  *  - The UI's placeholder body `{name, description, catalog, enabled:false}`
  *    is accepted; a stored real tap with the prefix keeps saving (A2).
  *  - A real prefix-named tap is a catalog member: a catalog rename, detach
  *    and cascade delete move or delete it under the caller's scope check,
  *    never through the unchecked placeholder cleanup; a caller that may not
  *    write it gets the usual refusal and the tap is untouched (A3).
  *  - The catalog restore's clash list and the dependency rule see it.
  *
  * Entry points: `TapAPIController.saveTapInternalWith` (POST /tap and the
  * catalog restore), `storeScriptWith` (POST /tap/script),
  * `generateScriptWith` (POST /tap/generate, model stubbed: nothing is ever
  * generated or saved), and the catalog routes' pure steps
  * (`CatalogOps.members` / `Placeholder.of`, `CatalogAPIController.moveRefusal`,
  * `assertMemberMove` / `assertMemberWrite`, `TapMemberSteps.moveMember`,
  * `CatalogArchive.clashes`): `PUT` and `DELETE /catalog/{name}` and the
  * export read every member through Mongo, so their member lists are
  * pinned through `CatalogOps.members`, which they all read. */
class CatalogPlaceholderNameSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _
    private var savedScope: Option[String] = None

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        DatrisEnvironment.init(env)
        ScopeDenialFixtures.install(env)
        savedScope = sys.props.get(SecretNames.TapScopeProperty)
        sys.props(SecretNames.TapScopeProperty) = "tap"
        AuditLog.sinkOverride = (_: AuditEntry) => ()
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(savedValues)
        savedScope match {
            case Some(v) => sys.props(SecretNames.TapScopeProperty) = v
            case None => sys.props -= SecretNames.TapScopeProperty
        }
    }

    // ---------------------------------------------------------------- identities

    private def key(label: String, caps: String*): ResolvedKey = ScopeDenialFixtures.key(label, caps: _*)
    private val admin = APIKeyValidator.resolveFromSession(User("ada", "h", User.RoleAdmin, null, null, null))
    private val fullKey = key("full-agent", "*:*")

    /** Unrestricted callers (null: no identity, API keys off). */
    private val unrestricted: Seq[ResolvedKey] = Seq(admin, fullKey, null)

    /** A key that may read every Sales tap but write only the ones it created. */
    private val selfInSales = key(
        "sales-self",
        "tap:read:catalog=Sales",
        "tap:create:catalog=Sales,owner=self",
        "tap:update:catalog=Sales,owner=self",
        "tap:delete:catalog=Sales,owner=self",
        "pipeline:read:catalog=Sales",
        "pipeline:update:catalog=Sales,owner=self",
        "pipeline:delete:catalog=Sales,owner=self"
    )

    private def req(rk: ResolvedKey, method: String = "POST", path: String = "/api/v1/tap"): HttpServletRequest =
        ScopeDenialFixtures.request(rk, method, path)._1

    private def who(rk: ResolvedKey): String = Option(rk).map(_.label).getOrElse("no identity")

    // ---------------------------------------------------------------- taps

    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")
    private val Script = "def fetch():\n    return []"

    /** The UI's placeholder body (`data-catalog.component.ts` createCatalog). */
    private val uiPlaceholder =
        TapConfig(name = "__catalog__Sales", description = "Catalog placeholder", targetPipeline = null, catalog = "Sales", enabled = false)

    /** A real tap that already carries the prefix (A2: keeps working). */
    private val realLegacy = TapConfig(
        name = "__catalog__legacy",
        description = "a real tap named like a placeholder",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        scriptPath = "tap-scripts/__catalog__legacy_1a2b3c4d.py",
        createdAt = "2026-01-01 00:00:00"
    )

    private val NewName = "__catalog__e2e_real"

    /** Bodies of a new tap named with the prefix that are not placeholder-shaped (A1 (a)). */
    private val notPlaceholderShaped: Seq[(String, TapConfig)] = {
        val base = TapConfig(name = NewName, description = "d", targetPipeline = null, catalog = "Sales")
        Seq(
            "a script reference" -> base.copy(scriptPath = "tap-scripts/__catalog__e2e_real_1a2b3c4d.py"),
            "a script reference and a target" -> base.copy(scriptPath = "tap-scripts/__catalog__e2e_real_1a2b3c4d.py", targetPipeline = "sales-orders"),
            "a repository script" -> base.copy(scriptStorage = "github", scriptRepoPath = "datris-taps/__catalog__e2e_real.py", scriptCommitSha = "c0ffee"),
            "a secret" -> base.copy(secretName = "ada-weather"),
            "an endpoint" -> base.copy(scriptKind = "http", endpointUrl = "https://tap.example/run"),
            "a target pipeline only (A1 (a))" -> base.copy(targetPipeline = "sales-orders"),
            "a schedule only (A1 (a))" -> base.copy(cronExpression = "0 0 6 * * ?")
        )
    }

    // ---------------------------------------------------------------- in-memory stores

    private class World(initial: Seq[TapConfig] = Nil) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.map(t => t.name -> t): _*)
        val files: mutable.Map[String, String] = mutable.Map(initial.flatMap(t => Option(t.scriptPath)).map(_ -> Script): _*)
        val writes: mutable.Buffer[TapConfig] = mutable.Buffer.empty
        val scriptChecks = new AtomicInteger(0)
        val scriptReads = new AtomicInteger(0)
        val secretReads = new AtomicInteger(0)
        val stores = new AtomicInteger(0)
        val generated = new AtomicInteger(0)

        def tap(n: String): TapConfig = taps.synchronized(taps.get(n).orNull)
        private def written(t: TapConfig): TapConfig = { writes += t; taps.synchronized(taps(t.name) = t); t }

        val saveIO: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
            readTap = tap,
            readPipeline = n => if (n == salesOrders.name) salesOrders else null,
            secretType = _ => { secretReads.incrementAndGet(); Some(Some(SecretNames.TapScopeTap)) },
            scriptExists = _ => { scriptChecks.incrementAndGet(); true },
            readScript = _ => { scriptReads.incrementAndGet(); Some(Script) },
            loadAll = () => (taps.synchronized(taps.values.toList), Seq(salesOrders)),
            writeVersioned = (t, _, _) => written(t),
            secretOwner = _ => { secretReads.incrementAndGet(); Some(Some("session:ada")) },
            repoPathPrefix = () => "datris-taps/"
        )

        private val builtIn = new CodeStore {
            val storage = "minio"
            override def readScript(ref: ScriptRef): Option[String] = {
                scriptReads.incrementAndGet(); Option(ref).flatMap(r => Option(r.scriptPath)).flatMap(files.get)
            }
            override def storeScript(name: String, script: String, prior: ScriptRef, actor: String): StoredScript = {
                val key = "tap-scripts/" + name + "_" + "%08x".format(0xc0 + stores.incrementAndGet()) + ".py"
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
            write = t => { written(t); () },
            writeVersioned = (t, _, _) => written(t),
            loadAll = () => (taps.synchronized(taps.values.toList), Seq(salesOrders)),
            readPipeline = n => if (n == salesOrders.name) salesOrders else null
        )

        val aiIO: TapAPIController.TapAiIO = TapAPIController.TapAiIO(
            readTap = tap,
            readScript = t => { scriptReads.incrementAndGet(); Option(t.scriptPath).flatMap(files.get) },
            write = t => { written(t); () },
            writeVersioned = (t, _, _) => written(t),
            secretType = _ => { secretReads.incrementAndGet(); Some(Some(SecretNames.TapScopeTap)) },
            secretOwner = _ => { secretReads.incrementAndGet(); Some(Some("session:ada")) },
            // Stubbed model: no real call, and the "generated" script is a fixed
            // hand-written one that is never saved anywhere but this map.
            generate = (_, nm, _, _, _) => {
                generated.incrementAndGet()
                val p = "tap-scripts/" + nm + "_9e9e9e9e.py"
                files(p) = Script
                TapGenerateResult(Script, new java.util.ArrayList[String](), p)
            },
            fix = (_, _, _, _, _, _, _) => fail("not called"),
            review = (_, _, _, _, _, _, _) => fail("not called"),
            optimize = (_, _, _, _, _, _, _) => fail("not called")
        )

        /** Nothing written, stored, generated, and no script or secret read. */
        def nothingDone(what: String): Unit = {
            assert(writes.isEmpty, what + ": nothing written: " + writes)
            assert(stores.get == 0 && generated.get == 0, what + ": nothing stored or generated: " + stores.get + "/" + generated.get)
            assert(scriptChecks.get == 0 && scriptReads.get == 0, what + ": no script read: " + scriptChecks.get + "/" + scriptReads.get)
            assert(secretReads.get == 0, what + ": no secret read: " + secretReads.get)
        }
    }

    private def save(rk: ResolvedKey, w: World, body: TapConfig, restored: Boolean = false): Either[ResponseEntity[String], TapConfig] =
        new TapAPIController().saveTapInternalWith(body, null, req(rk), restored, w.saveIO)

    private def errorOf(r: ResponseEntity[String]): String =
        try JsonParser.parseString(r.getBody).getAsJsonObject.get("error").getAsString
        catch { case _: Exception => String.valueOf(r.getBody) }

    /** The name refusal: 400 naming the prefix as reserved for catalog placeholders. */
    private def assertNameRefusal(r: ResponseEntity[String], what: String): Unit = {
        assert(r.getStatusCode.value == 400, what + ": " + r.getStatusCode + " " + r.getBody)
        val msg = errorOf(r)
        assert(msg.contains("__catalog__") && msg.toLowerCase.contains("reserved") && msg.toLowerCase.contains("placeholder"), what + ": " + msg)
    }

    private def storeBody(name: String): java.util.Map[String, String] = {
        val b = new java.util.HashMap[String, String]()
        b.put("tapName", name)
        b.put("script", "def fetch():\n    return [{'n': 2}]")
        b
    }

    private def generateBody(name: String, secret: String = "ada-weather"): java.util.Map[String, String] = {
        val b = new java.util.HashMap[String, String]()
        b.put("description", "fetch the weather")
        b.put("tapName", name)
        if (secret != null) b.put("secretName", secret)
        b
    }

    // ================================================================ POST /tap

    test("POST /tap: a new tap named __catalog__... that is not placeholder-shaped is 400 for every caller; nothing is read or written") {
        for (rk <- unrestricted; (what, body) <- notPlaceholderShaped) {
            val w = new World()
            val out = save(rk, w, body)
            assert(out.isLeft, who(rk) + ", " + what + ": saved " + out)
            assertNameRefusal(out.left.get, who(rk) + ", " + what)
            w.nothingDone(who(rk) + ", " + what)
        }
    }

    test("pin (passes today and after): the UI's placeholder body is accepted and written, enabled or not") {
        for (rk <- unrestricted; body <- Seq(uiPlaceholder, uiPlaceholder.copy(enabled = true))) {
            val w = new World()
            val out = save(rk, w, body)
            assert(out.isRight, who(rk) + " " + body + ": " + out.left.toOption.map(_.getBody))
            assert(w.writes.size == 1 && w.writes.head.name == "__catalog__Sales", w.writes.toString)
        }
    }

    test("POST /tap: a save adding a script, secret, endpoint, target or schedule to a stored genuine placeholder is 400; the placeholder is left as it is") {
        val stored = uiPlaceholder.copy(createdByKeyLabel = "session:ada", createdAt = "2026-01-01 00:00:00")
        val additions = Seq(
            "a script reference" -> stored.copy(scriptPath = "tap-scripts/__catalog__Sales_1a2b3c4d.py"),
            "a repository script" -> stored.copy(scriptStorage = "github", scriptRepoPath = "datris-taps/__catalog__Sales.py", scriptCommitSha = "c0ffee"),
            "a secret" -> stored.copy(secretName = "ada-weather"),
            "an endpoint" -> stored.copy(scriptKind = "http", endpointUrl = "https://tap.example/run"),
            "a target pipeline" -> stored.copy(targetPipeline = "sales-orders"),
            "a schedule" -> stored.copy(cronExpression = "0 0 6 * * ?")
        )
        for (rk <- unrestricted; (what, body) <- additions) {
            val w = new World(Seq(stored))
            val out = save(rk, w, body)
            assert(out.isLeft, who(rk) + ", " + what + ": saved " + out)
            assertNameRefusal(out.left.get, who(rk) + ", " + what)
            assert(w.writes.isEmpty && w.tap(stored.name) == stored, who(rk) + ", " + what + ": " + w.writes)
            assert(w.scriptChecks.get == 0 && w.scriptReads.get == 0 && w.secretReads.get == 0, who(rk) + ", " + what + ": a store or secret was read")
        }
    }

    test("pin (passes today and after): a stored genuine placeholder saved again as a placeholder (description, enabled) still saves") {
        val stored = uiPlaceholder.copy(createdByKeyLabel = "session:ada", createdAt = "2026-01-01 00:00:00")
        for (rk <- unrestricted; body <- Seq(stored.copy(description = "Sales catalog"), stored.copy(enabled = true))) {
            val w = new World(Seq(stored))
            assert(save(rk, w, body).isRight, who(rk) + " " + body)
            assert(w.writes.size == 1)
        }
    }

    test("pin (passes today and after): a stored real tap whose name starts with __catalog__ still saves (A2), with or without its reference in the body") {
        for (rk <- unrestricted; body <- Seq(realLegacy.copy(description = "changed"), realLegacy.copy(description = "changed again", scriptPath = null))) {
            val w = new World(Seq(realLegacy))
            val out = save(rk, w, body)
            assert(out.isRight, who(rk) + ": " + out.left.toOption.map(_.getBody))
            assert(w.writes.size == 1 && w.writes.head.scriptPath == realLegacy.scriptPath, w.writes.toString)
        }
    }

    test("a catalog restore of an archived real __catalog__ tap is refused (the restore lists it under failed); nothing written") {
        for (rk <- unrestricted) {
            val w = new World()
            val archived = notPlaceholderShaped.head._2.copy(enabled = false)
            val out = save(rk, w, archived, restored = true)
            assert(out.isLeft, who(rk) + ": restored " + out)
            assertNameRefusal(out.left.get, who(rk))
            assert(w.writes.isEmpty)
        }
    }

    test("pin (passes today and after): a catalog restore of an archived genuine placeholder is accepted") {
        val w = new World()
        assert(save(admin, w, uiPlaceholder, restored = true).isRight)
    }

    // ================================================================ POST /tap/script

    test("POST /tap/script: a __catalog__ name with no stored real tap is 400 before anything is read or stored") {
        for (rk <- unrestricted; stored <- Seq(None, Some(uiPlaceholder.copy(createdByKeyLabel = "session:ada")))) {
            val w = new World(stored.toSeq)
            val name = stored.map(_.name).getOrElse(NewName)
            val r = new TapAPIController().storeScriptWith(storeBody(name), req(rk, "POST", "/api/v1/tap/script"), w.uploadIO)
            assertNameRefusal(r, who(rk) + ", stored " + stored.map(_.name))
            assert(w.stores.get == 0 && w.writes.isEmpty, who(rk) + ": stored " + w.stores.get + ", wrote " + w.writes)
            stored.foreach(s => assert(w.tap(s.name) == s, "the placeholder is left as it is"))
        }
    }

    test("pin (passes today and after): POST /tap/script for a stored real __catalog__ tap stores the script as before") {
        val w = new World(Seq(realLegacy))
        val r = new TapAPIController().storeScriptWith(storeBody(realLegacy.name), req(null, "POST", "/api/v1/tap/script"), w.uploadIO)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(w.stores.get == 1, w.stores.get.toString)
    }

    // ================================================================ POST /tap/generate (model stubbed)

    test("named POST /tap/generate: a __catalog__ name with no stored real tap is 400 before the model and any secret read; nothing stored") {
        for (rk <- unrestricted; stored <- Seq(None, Some(uiPlaceholder.copy(createdByKeyLabel = "session:ada"))); secret <- Seq("ada-weather", null)) {
            val w = new World(stored.toSeq)
            val name = stored.map(_.name).getOrElse(NewName)
            val r = new TapAPIController().generateScriptWith(generateBody(name, secret), req(rk, "POST", "/api/v1/tap/generate"), w.aiIO)
            assertNameRefusal(r, who(rk) + ", stored " + stored.map(_.name) + ", secret " + secret)
            assert(w.generated.get == 0, "no model call")
            assert(w.writes.isEmpty && w.secretReads.get == 0, who(rk) + ": " + w.writes + " / secret reads " + w.secretReads.get)
            stored.foreach(s => assert(w.tap(s.name) == s, "a stored placeholder is never turned into a real tap by a repoint"))
        }
    }

    test("pin (passes today and after): named POST /tap/generate for a stored real __catalog__ tap answers 200 as before") {
        val w = new World(Seq(realLegacy))
        val r = new TapAPIController().generateScriptWith(generateBody(realLegacy.name, null), req(null, "POST", "/api/v1/tap/generate"), w.aiIO)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(w.generated.get == 1)
    }

    test("pin (passes today and after): POST /tap/generate naming no tap is not held to the name rule") {
        val w = new World()
        val b = generateBody(null, null)
        b.remove("tapName")
        val r = new TapAPIController().generateScriptWith(b, req(admin, "POST", "/api/v1/tap/generate"), w.aiIO, "tap-1700000000000")
        assert(r.getStatusCode.value == 200, r.getBody)
    }

    // ================================================================ catalog rename, detach, cascade (A3)

    /** Sales: a real prefix-named tap another identity created, the key's own tap, a genuine placeholder. */
    private val realOfAda = realLegacy
    private val ownTap = TapConfig(
        name = "own-tap",
        description = "d",
        targetPipeline = null,
        catalog = "Sales",
        createdByKeyLabel = "sales-self",
        scriptPath = "tap-scripts/own-tap_1a2b3c4d.py"
    )
    private val salesPlaceholder = uiPlaceholder.copy(createdByKeyLabel = "session:ada")
    private val salesTaps = Seq(realOfAda, ownTap, salesPlaceholder)

    test("rename and detach: a caller that may not write a real __catalog__ member is refused all or nothing (was: allowed, and the tap deleted unchecked)") {
        val members = CatalogOps.members(salesTaps, Nil, "Sales")
        val placeholders = CatalogOps.Placeholder.of(salesTaps, "Sales")
        assert(members.taps.map(_.name).contains(realOfAda.name), "the real tap is a member: " + members.taps.map(_.name))
        assert(!placeholders.map(_.name).contains(realOfAda.name), "and never a placeholder: " + placeholders.map(_.name))
        for ((action, to) <- Seq("update" -> "Revenue", "delete" -> (null: String))) {
            val r = CatalogAPIController.moveRefusal(
                req(selfInSales, if (to == null) "DELETE" else "PUT", "/api/v1/catalog/Sales"),
                action,
                "Sales",
                to,
                members,
                placeholders
            )
            assert(r.exists(_.getStatusCode.value == 403), action + ": " + r.map(_.getBody))
        }
    }

    test("rename: an allowed caller moves a real __catalog__ member under the scope check, like any member; it is never deleted") {
        val docs = mutable.LinkedHashMap(salesTaps.map(t => t.name -> t): _*)
        val checked = mutable.Buffer[String]()
        val deleted = mutable.Buffer[String]()
        val members = CatalogOps.members(salesTaps, Nil, "Sales")
        assert(
            CatalogAPIController.moveRefusal(req(admin, "PUT"), "update", "Sales", "Revenue", members, CatalogOps.Placeholder.of(salesTaps, "Sales")).isEmpty
        )
        val result = CatalogOps.execute(members.taps.map(_.name)) { n =>
            TapMemberSteps
                .moveMember[TapConfig](
                    n,
                    docs.get(_).orNull,
                    live => {
                        checked += live.name;
                        CatalogAPIController.assertMemberMove(req(admin, "PUT"), "tap", "update", live.catalog, "Revenue", live.createdByKeyLabel)
                    },
                    live => { val moved = live.copy(catalog = "Revenue"); docs(n) = moved; Right(moved) },
                    n => "changed: " + n
                )
                .foreach(t => throw new IllegalStateException(t))
        }
        // the placeholder phase touches only Placeholder.of
        CatalogOps.Placeholder.of(salesTaps, "Sales").foreach(ph => deleted += ph.name)
        assert(result.ok.contains(realOfAda.name), result.toString)
        assert(checked.contains(realOfAda.name), "moved under the scope check: " + checked)
        assert(docs(realOfAda.name).catalog == "Revenue" && docs(realOfAda.name).scriptPath == realOfAda.scriptPath, docs(realOfAda.name).toString)
        assert(!deleted.contains(realOfAda.name), "never removed as a placeholder: " + deleted)
        assert(deleted.toList == List(salesPlaceholder.name))
    }

    test("cascade delete: a real __catalog__ member the caller may not delete is refused per member and left untouched") {
        val members = CatalogOps.members(salesTaps, Nil, "Sales")
        val deleted = mutable.Buffer[String]()
        val result = CatalogOps.execute(members.taps.map(_.name)) { n =>
            val live = salesTaps.find(_.name == n).get
            CatalogAPIController.assertMemberWrite(req(selfInSales, "DELETE", "/api/v1/catalog/Sales"), "tap", "delete", live.catalog, live.createdByKeyLabel)
            deleted += n
        }
        assert(result.failed.map(_._1).contains(realOfAda.name), "reported as refused: " + result)
        assert(!deleted.contains(realOfAda.name), deleted.toString)
        assert(result.ok.contains(ownTap.name), result.toString)
        // the placeholder cleanup never reaches it
        assert(!CatalogOps.Placeholder.of(salesTaps, "Sales").map(_.name).contains(realOfAda.name))
    }

    test("pin (passes today and after): the scope check refuses a delete of another identity's Sales tap for a key limited to what it created") {
        intercept[CapabilityDeniedException] {
            CatalogAPIController.assertMemberWrite(req(selfInSales, "DELETE"), "tap", "delete", "Sales", "session:ada")
        }
    }

    // ================================================================ catalog restore clash list, dependencies

    private def manifest(taps: String*): CatalogArchive.Manifest =
        CatalogArchive.Manifest(1, "Sales", "2026-12-07T00:00:00Z", "1.65.0", taps, Nil, Nil, Nil)

    test("restore: the clash list sees a stored real __catalog__ tap of the archived name") {
        val clashes = CatalogArchive.clashes(manifest(realLegacy.name), Seq(realLegacy.copy(catalog = "Ops")), Nil, "Sales")
        assert(clashes.map(_.name) == Seq(realLegacy.name), clashes.toString)
    }

    test("pin (passes today and after): the clash list ignores a genuine placeholder of the archived name") {
        assert(CatalogArchive.clashes(manifest("__catalog__Ops"), Seq(uiPlaceholder.copy(name = "__catalog__Ops", catalog = "Ops")), Nil, "Sales").isEmpty)
    }

    test("POST /tap: a dependsOn naming a real __catalog__ tap of the same catalog is accepted (was: 400 'not in catalog')") {
        val consumer = TapConfig(
            name = "consumer",
            description = "d",
            targetPipeline = "sales-orders",
            catalog = "Sales",
            scriptPath = "tap-scripts/consumer_1a2b3c4d.py",
            dependsOn = new java.util.ArrayList[String](java.util.Arrays.asList(realLegacy.name))
        )
        val w = new World(Seq(realLegacy))
        val out = save(admin, w, consumer)
        assert(out.isRight, out.left.toOption.map(_.getBody).toString)
    }

    test("pin (passes today and after): a dependsOn naming a genuine placeholder is still refused") {
        val consumer = TapConfig(
            name = "consumer",
            description = "d",
            targetPipeline = "sales-orders",
            catalog = "Sales",
            scriptPath = "tap-scripts/consumer_1a2b3c4d.py",
            dependsOn = new java.util.ArrayList[String](java.util.Arrays.asList(uiPlaceholder.name))
        )
        val w = new World(Seq(uiPlaceholder))
        val out = save(admin, w, consumer)
        assert(out.isLeft && out.left.get.getStatusCode.value == 400, out.toString)
    }
}
