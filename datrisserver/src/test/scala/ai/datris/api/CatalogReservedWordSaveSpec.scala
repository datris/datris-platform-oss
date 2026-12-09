package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.APIKeyValidator
import ai.datris.util.InMemoryUserDb.grants
import com.google.gson.JsonParser
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.mutable

/** Story plans/stories/tap-small-leftovers-v1-66.md, Part B (owner ruling
  * 2026-12-08: decisions as recommended): `Uncataloged` and `All` (any case,
  * trimmed) are refused 400 as a NEW catalog value on every write path that
  * sets one, for every caller (administrator, full-access key, API keys
  * off), after a restricted session's hidden-item answer; a save that KEEPS
  * the stored value is accepted (Decision: do not strand documents); a new
  * member is refused into an existing catalog named `All` (Decision 4);
  * renaming FROM `All` stays allowed; a version restore of a DELETED item
  * whose snapshot carries a reserved word restores with no catalog
  * (Decision 5); the shape rule is not enforced on saves (Decision 6).
  *
  * Entry points (no Mongo is reached):
  *  - `POST /api/v1/tap`: `TapAPIController.saveTapInternalWith` over an
  *    in-memory [[TapAPIController.TapSaveIO]] (the whole save path);
  *  - `POST /api/v1/pipeline`: `PipelineAPIController.saveGuardDecision`,
  *    which the story names as the place the rule applies for every caller
  *    (`savePipelineCore` reads the stored pipeline from Mongo, so the full
  *    path for an administrator is covered by the manual Docker Verify);
  *  - version restore: `EntityVersionAPIController.tapRestoreCandidate` /
  *    `pipelineRestoreCandidate` (live null = a deleted item);
  *  - `PUT /api/v1/catalog/{name}` and `POST /api/v1/catalog/{name}/restore`
  *    (target checks run before any store read; the rename cases use a
  *    restricted user without a grant on the source, whose answer before the
  *    target checks reads nothing, and API keys off so key validation passes).
  *
  * The 400 must carry the message of `CatalogOps.assignRefusal` ("... is
  * reserved and cannot be used as a catalog name ..."); the catalog routes
  * must say "reserved". Tests marked "passes today and after" pin what must
  * not change. */
class CatalogReservedWordSaveSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val keysOn: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private val keysOff: DatrisEnvironment = keysOn.copy(useApiKeys = false)

    override def beforeEach(): Unit = {
        AuditLog.sinkOverride = (_: AuditEntry) => ()
        GlobalStateFixture.installEnv(keysOn)
    }

    // ---------------------------------------------------------------- callers

    private val ada = User("ada", "h", User.RoleAdmin, null, null, null)
    private val rita = User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))

    /** A restricted user holding an edit grant on an existing catalog named All. */
    private val alma = User("alma", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("All" -> "edit", "Sales" -> "edit"))
    private val fullKey = ScopeDenialFixtures.key("full-agent", "*:*")

    private def req(rk: ResolvedKey, path: String, method: String = "POST"): HttpServletRequest = ScopeDenialFixtures.request(rk, method, path)._1
    private def session(u: User): ResolvedKey = APIKeyValidator.resolveFromSession(u)

    /** (caller, environment, request builder) for the three unrestricted callers of Acceptance B1. */
    private def callers(path: String): Seq[(String, DatrisEnvironment, () => HttpServletRequest)] = Seq(
        ("an administrator", keysOn, () => req(session(ada), path)),
        ("a full-access key", keysOn, () => req(fullKey, path)),
        ("API keys off", keysOff, () => req(null, path))
    )

    private val ReservedForms = Seq("Uncataloged", "uncataloged", "All", "ALL", " all ")
    private val OrdinaryNames = Seq("Sales_Q3", "Allowed", "all-hands", "Sales")

    private val MessageCore = "is reserved and cannot be used as a catalog name"

    private def body(r: ResponseEntity[String]): String = Option(r.getBody).getOrElse("")

    // ---------------------------------------------------------------- the tap store

    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")

    private class TapWorld(initial: TapConfig*) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.map(t => t.name -> t): _*)
        val written: mutable.Buffer[TapConfig] = mutable.Buffer()
        val files: Set[String] = Set("tap-scripts/x_aaaa1111.py")
        def tap(n: String): TapConfig = taps.synchronized(taps.get(n).orNull)
        val io: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
            readTap = tap,
            readPipeline = n => if (n == salesOrders.name) salesOrders else null,
            secretType = _ => None,
            scriptExists = t => t.scriptPath == null || files.contains(t.scriptPath),
            readScript = t => Option(t.scriptPath).filter(files.contains).map(_ => "def fetch():\n    return []"),
            loadAll = () => (taps.synchronized(taps.values.toList), Seq(salesOrders)),
            writeVersioned = (t, _, _) => { val v = t.copy(version = t.version + 1); taps.synchronized(taps(t.name) = v); written += v; v },
            secretOwner = _ => None,
            repoPathPrefix = () => "datris-taps/"
        )
    }

    private def newTap(name: String, catalog: String): TapConfig = TapConfig(
        name = name,
        description = "orders",
        scriptPath = "tap-scripts/x_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = catalog,
        createdAt = null,
        inferredDependsOn = new java.util.ArrayList[String]()
    )

    private def storedTap(name: String, catalog: String, owner: String = "session:ada"): TapConfig =
        newTap(name, catalog).copy(createdByKeyLabel = owner, createdAt = "2026-01-01 00:00:00", version = 1)

    private def saveTap(w: TapWorld, t: TapConfig, request: HttpServletRequest): Either[ResponseEntity[String], TapConfig] =
        new TapAPIController().saveTapInternalWith(t, null, request, restored = false, w.io)

    private def assertRefused(what: String, sent: String, e: Either[ResponseEntity[String], _]): Unit =
        e match {
            case Left(r) =>
                assert(r.getStatusCode.value == 400, what + ": " + r.getStatusCode + " " + body(r))
                assert(body(r).contains(MessageCore), what + ": the answer does not carry the reserved-word message: " + body(r))
                assert(body(r).contains(sent.trim), what + ": the answer does not name the value: " + body(r))
            case Right(saved) => fail(what + ": saved with catalog '" + sent + "': " + saved)
        }

    // ================================================================ B1: POST /api/v1/tap, every caller

    for ((who, env, request) <- callers("/api/v1/tap"))
        test("B1: POST /tap with catalog Uncataloged, uncataloged, All, ALL or ' all ' by " + who + " answers 400 with the message; nothing is written") {
            for (sent <- ReservedForms) {
                GlobalStateFixture.installEnv(env)
                val w = new TapWorld()
                assertRefused(who + " / '" + sent + "'", sent, saveTap(w, newTap("rw-new-tap", sent), request()))
                assert(w.written.isEmpty && w.taps.isEmpty, "something was written: " + w.written)
            }
        }

    test("B1: a catalog placeholder for a new catalog named All (the UI's Create Catalog) is refused 400") {
        val w = new TapWorld()
        val ph = TapConfig(name = "__catalog__All", description = "Catalog placeholder", targetPipeline = null, enabled = false, catalog = "All")
        assertRefused("placeholder", "All", saveTap(w, ph, req(session(ada), "/api/v1/tap")))
        assert(w.written.isEmpty)
    }

    test("B2: a tap stored with catalog All (or Uncataloged) saves again keeping that value: 200") {
        for (v <- Seq("All", "Uncataloged", "all")) {
            val w = new TapWorld(storedTap("rw-keep", v))
            val r = saveTap(w, w.tap("rw-keep").copy(description = "edited"), req(session(ada), "/api/v1/tap"))
            assert(r.isRight, v + ": " + r.left.toOption.map(body).getOrElse(""))
            assert(w.tap("rw-keep").catalog == v && w.tap("rw-keep").description == "edited")
        }
    }

    test("B2: moving another stored tap into All answers 400; nothing is written") {
        val w = new TapWorld(storedTap("rw-move", "Sales"), storedTap("rw-in-all", "All"))
        assertRefused("move", "All", saveTap(w, w.tap("rw-move").copy(catalog = "All"), req(session(ada), "/api/v1/tap")))
        assert(w.written.isEmpty && w.tap("rw-move").catalog == "Sales")
    }

    test("B2 (Decision 4): a restricted user with a grant on an existing catalog named All cannot add a new tap to it") {
        val w = new TapWorld(storedTap("rw-existing", "All"))
        assertRefused("restricted new member", "All", saveTap(w, newTap("rw-new-member", "All"), req(session(alma), "/api/v1/tap")))
        assert(w.written.isEmpty)
    }

    // ---------------------------------------------------------------- pins

    test("passes today and after: every ordinary catalog name still saves on a new tap, case kept, for every caller") {
        for ((who, env, request) <- callers("/api/v1/tap"); name <- OrdinaryNames) {
            GlobalStateFixture.installEnv(env)
            val w = new TapWorld()
            val r = saveTap(w, newTap("rw-ok", name), request())
            assert(r.isRight, who + " / " + name + ": " + r.left.toOption.map(x => x.getStatusCode + " " + body(x)).getOrElse(""))
            assert(w.tap("rw-ok").catalog == name, who + ": " + w.tap("rw-ok").catalog)
        }
    }

    test("passes today and after: a blank catalog (no catalog) still saves for an unrestricted caller") {
        for (blank <- Seq(null, "")) {
            val w = new TapWorld()
            assert(saveTap(w, newTap("rw-blank", blank), req(session(ada), "/api/v1/tap")).isRight, String.valueOf(blank))
        }
    }

    test("passes today and after: a misshaped catalog name (shape rule, Decision 6) is still accepted on a tap save") {
        val w = new TapWorld()
        assert(saveTap(w, newTap("rw-shape", "Sales Q3"), req(session(ada), "/api/v1/tap")).isRight)
    }

    test("passes today and after: a restricted user saving over a tap it cannot see gets the hidden 404 before any reserved-word answer") {
        val w = new TapWorld(storedTap("rw-hidden", "Finance"))
        saveTap(w, w.tap("rw-hidden").copy(catalog = "All"), req(session(rita), "/api/v1/tap")) match {
            case Left(r) => assert(r.getStatusCode.value == 404, r.getStatusCode + " " + body(r))
            case Right(t) => fail("saved: " + t)
        }
    }

    // ================================================================ B1: POST /api/v1/pipeline (saveGuardDecision, every caller)

    private def pipeline(name: String, catalog: String, owner: String = "session:ada"): PipelineConfig =
        PipelineConfig(name = name, catalog = catalog, createdByKeyLabel = owner)

    private def pipelineGuard(request: HttpServletRequest, config: PipelineConfig, stored: PipelineConfig): Either[ResponseEntity[String], PipelineConfig] =
        PipelineAPIController.saveGuardDecision(request, config, stored, () => Seq(stored).filter(_ != null))

    for ((who, env, request) <- callers("/api/v1/pipeline"))
        test("B1: POST /pipeline with catalog Uncataloged, uncataloged, All, ALL or ' all ' by " + who + " is refused 400 with the message") {
            for (sent <- ReservedForms) {
                GlobalStateFixture.installEnv(env)
                assertRefused(who + " / '" + sent + "'", sent, pipelineGuard(request(), pipeline("rw-new-pipe", sent), null))
            }
        }

    test("B2: a pipeline stored with catalog All saves again with the same value; moving another pipeline to All is refused") {
        val r = pipelineGuard(req(session(ada), "/api/v1/pipeline"), pipeline("rw-p-keep", "All"), pipeline("rw-p-keep", "All"))
        assert(r.isRight, r.left.toOption.map(body).getOrElse(""))
        val u = pipelineGuard(req(session(ada), "/api/v1/pipeline"), pipeline("rw-p-keep", "uncataloged"), pipeline("rw-p-keep", "uncataloged"))
        assert(u.isRight, u.left.toOption.map(body).getOrElse(""))
        assertRefused("move", "All", pipelineGuard(req(session(ada), "/api/v1/pipeline"), pipeline("rw-p-move", "All"), pipeline("rw-p-move", "Sales")))
    }

    test("B2 (Decision 4): a restricted user with a grant on All cannot add a new pipeline to it") {
        assertRefused("restricted new member", "All", pipelineGuard(req(session(alma), "/api/v1/pipeline"), pipeline("rw-p-new", "All", "session:alma"), null))
    }

    test("passes today and after: every ordinary catalog name passes the pipeline save guard, case kept, for every caller") {
        for ((who, env, request) <- callers("/api/v1/pipeline"); name <- OrdinaryNames) {
            GlobalStateFixture.installEnv(env)
            val r = pipelineGuard(request(), pipeline("rw-p-ok", name), null)
            assert(r.isRight && r.right.get.catalog == name, who + " / " + name + ": " + r.left.toOption.map(body).getOrElse(""))
        }
    }

    test("passes today and after: a restricted user saving over a pipeline it cannot see gets the hidden 404 first") {
        pipelineGuard(req(session(rita), "/api/v1/pipeline"), pipeline("rw-p-hidden", "All"), pipeline("rw-p-hidden", "Finance")) match {
            case Left(r) => assert(r.getStatusCode.value == 404, r.getStatusCode + " " + body(r))
            case Right(p) => fail("passed: " + p)
        }
    }

    // ================================================================ version restore of a deleted item (Decision 5)

    test("Decision 5: restoring a DELETED tap whose version carries a reserved word restores it with no catalog") {
        for (v <- ReservedForms) {
            val c = EntityVersionAPIController.tapRestoreCandidate("rw-gone", storedTap("rw-gone", v), null)
            assert(c.catalog == null || c.catalog.trim.isEmpty, v + ": the candidate keeps '" + c.catalog + "'")
        }
    }

    test("Decision 5: restoring a DELETED pipeline whose version carries a reserved word restores it with no catalog") {
        for (v <- ReservedForms) {
            val c = EntityVersionAPIController.pipelineRestoreCandidate("rw-p-gone", pipeline("rw-p-gone", v), null)
            assert(c.catalog == null || c.catalog.trim.isEmpty, v + ": the candidate keeps '" + c.catalog + "'")
        }
    }

    test("passes today and after: a restore keeps an ordinary snapshot catalog for a deleted item, and the LIVE catalog (even All) for a live one") {
        assert(EntityVersionAPIController.tapRestoreCandidate("t", storedTap("t", "Sales_Q3"), null).catalog == "Sales_Q3")
        assert(EntityVersionAPIController.pipelineRestoreCandidate("p", pipeline("p", "Sales_Q3"), null).catalog == "Sales_Q3")
        assert(EntityVersionAPIController.tapRestoreCandidate("t", storedTap("t", "Sales"), storedTap("t", "All")).catalog == "All")
        assert(EntityVersionAPIController.pipelineRestoreCandidate("p", pipeline("p", "Sales"), pipeline("p", "All")).catalog == "All")
    }

    // ================================================================ catalog rename and restore targets

    private def newNameBody(n: String): String = { val o = new com.google.gson.JsonObject; o.addProperty("newName", n); o.toString }

    private def rename(rk: ResolvedKey, from: String, to: String): ResponseEntity[String] = {
        GlobalStateFixture.installEnv(keysOff)
        new CatalogAPIController().renameCatalog(null, from, newNameBody(to), req(rk, "/api/v1/catalog/" + from, "PUT"))
    }

    private def restoreInto(name: String): ResponseEntity[String] = {
        GlobalStateFixture.installEnv(keysOff)
        new CatalogAPIController().restoreCatalog(null, name, null, "new", null, true, false, req(session(ada), "/api/v1/catalog/" + name + "/restore"))
    }

    private def errorOf(r: ResponseEntity[String]): String =
        scala.util.Try(JsonParser.parseString(body(r)).getAsJsonObject.get("error").getAsString).getOrElse(body(r))

    test("B2: PUT /catalog/x {newName: All | all | ALL | ' all '} answers 400 saying the name is reserved") {
        for (to <- Seq("All", "all", "ALL", " all ")) {
            val r = rename(session(rita), "x", to)
            assert(r.getStatusCode.value == 400, to + ": " + r.getStatusCode + " " + body(r))
            assert(errorOf(r).toLowerCase.contains("reserved"), to + ": " + body(r))
        }
    }

    test("B2: POST /catalog/all/restore (and All, ALL) answers 400 saying the name is reserved") {
        for (into <- Seq("all", "All", "ALL")) {
            val r = restoreInto(into)
            assert(r.getStatusCode.value == 400, into + ": " + r.getStatusCode + " " + body(r))
            assert(errorOf(r).toLowerCase.contains("reserved"), into + ": " + body(r))
        }
    }

    test("passes today and after: PUT /catalog/All is not refused as reserved (rename FROM All stays allowed)") {
        val r = rename(session(rita), "All", "Everything")
        assert(
            r.getStatusCode.value == 404,
            "a user without a grant on All gets the hidden-catalog answer, not a reserved-word 400: " + r.getStatusCode + " " + body(r)
        )
        assert(!errorOf(r).toLowerCase.contains("reserved"), body(r))
    }

    test("passes today and after: the Uncataloged behaviour of the catalog routes is unchanged") {
        val from = rename(session(rita), "Uncataloged", "Other")
        assert(from.getStatusCode.value == 400 && errorOf(from).contains("reserved"), body(from))
        for (to <- Seq("Uncataloged", "uncataloged")) {
            val r = rename(session(rita), "x", to)
            assert(r.getStatusCode.value == 400 && errorOf(r).toLowerCase.contains("reserved"), to + ": " + body(r))
        }
        val into = restoreInto("Uncataloged")
        assert(into.getStatusCode.value == 400 && errorOf(into).contains("reserved"), body(into))
    }

    test("passes today and after: an ordinary restore target still passes the name checks (answered by the missing archive)") {
        val r = restoreInto("Sales_Q3")
        assert(r.getStatusCode.value == 400 && errorOf(r).contains("archive"), body(r))
    }
}
