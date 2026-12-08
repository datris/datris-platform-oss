package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.TapReferenceRules.{Enforced, Lookups}
import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{APIKeyValidator, MinioScriptStore, ObjectStoreUtility, ScriptRef, SecretNames, TapGenerateResult}
import ai.datris.util.InMemoryUserDb.grants
import jakarta.servlet.http.HttpServletRequest
import org.mockito.ArgumentMatchers.{anyString, eq => eqTo}
import org.mockito.Mockito.{mock, never, verify, when}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.mutable

/** Story: tap script references and secrets enforced
  * (plans/stories/tap-save-references-in-scope-enforced.md), review round 1:
  *  - finding 1: the secret rule at generate and test judges a tap not saved
  *    yet in the catalog its save would give it (the body's `catalog` when
  *    the caller may use it; a restricted session's default catalog; for a
  *    key with none, the secret's owner alone), so a covered secret passes;
  *  - finding 2: a limited caller's reference is this tap's or a readable
  *    tap's own script only in the exact form the store writes
  *    (`tap-scripts/<name>_<8 hex>.py`);
  *  - finding 3: enable in order is held to the rules a manual run applies;
  *  - finding 5: rule 6 answers 400 for every caller holding tap read that
  *    may see the tap; a hidden tap keeps the 404 / 403;
  *  - finding 8: the display read shows a script outside the tap script
  *    area; the run read still reads nothing. */
class TapReferenceReviewFollowupSpec extends AnyFunSuite with BeforeAndAfterEach {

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

    private def key(label: String, caps: String*): ResolvedKey = ScopeDenialFixtures.key(label, caps: _*)
    private def session(u: User): ResolvedKey = APIKeyValidator.resolveFromSession(u)

    private val rita = session(User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit")))
    private val salesKey = key(
        "sales-agent",
        "pipeline:read:catalog=Sales",
        "pipeline:run:catalog=Sales",
        "tap:read:catalog=Sales",
        "tap:create:catalog=Sales",
        "tap:update:catalog=Sales",
        "tap:run:catalog=Sales"
    )
    private val builder = key("builder", "pipeline:read", "tap:read:owner=self", "tap:create", "tap:update:owner=self", "tap:run:owner=self")
    private val admin = session(User("ada", "h", User.RoleAdmin, null, null, null))

    private def req(rk: ResolvedKey, path: String = "/api/v1/tap"): HttpServletRequest = ScopeDenialFixtures.request(rk, "POST", path)._1

    private val secretOwners: Map[String, Option[String]] = Map("ada-weather" -> Some("session:ada"), "builder-secret" -> Some("builder"))

    private val salesTap = TapConfig(
        name = "sales-tap",
        description = "d",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        scriptPath = "tap-scripts/sales-tap_11111111.py"
    )
    private val legacyTap = salesTap.copy(name = "sales-legacy", createdByKeyLabel = "root", scriptPath = "uploads/legacy/sales-legacy.py")
    private val hiddenLegacy = legacyTap.copy(name = "finance-legacy", catalog = "Finance")
    private val ledgerTap = TapConfig(
        name = "sales_ledger",
        description = "d",
        targetPipeline = "finance-ledger",
        catalog = "Finance",
        createdByKeyLabel = "session:ada",
        scriptPath = "tap-scripts/sales_ledger_bbbbbbbb.py"
    )

    private def lookups(taps: Seq[TapConfig] = Seq(salesTap, legacyTap, ledgerTap)): Lookups =
        Lookups(() => taps, n => secretOwners.get(n), () => "datris-taps/", () => Nil)

    // ================================================================ finding 1: generate and test of a tap not saved yet

    private def generateIO(seen: mutable.Buffer[String]): TapAPIController.TapAiIO =
        TapAPIController.TapAiIO(
            readTap = _ => null,
            readScript = _ => None,
            write = _ => fail("no write"),
            writeVersioned = (_, _, _) => fail("no write"),
            secretType = _ => Some(Some(SecretNames.TapScopeTap)),
            secretOwner = n => secretOwners.get(n),
            generate = (_, nm, _, _, _) => {
                seen += nm
                TapGenerateResult("def fetch():\n    return []", new java.util.ArrayList[String](), "tap-scripts/" + nm + "_1a2b3c4d.py")
            },
            fix = (_, _, _, _, _, _, _) => fail("not called"),
            review = (_, _, _, _, _, _, _) => fail("not called"),
            optimize = (_, _, _, _, _, _, _) => fail("not called")
        )

    private def generate(rk: ResolvedKey, catalog: Option[String], secret: String = "ada-weather"): (ResponseEntity[String], Seq[String]) = {
        val b = new java.util.HashMap[String, String]()
        b.put("description", "fetch the weather")
        b.put("tapName", "brand-new-tap")
        b.put("secretName", secret)
        catalog.foreach(b.put("catalog", _))
        val seen = mutable.Buffer[String]()
        (new TapAPIController().generateScriptWith(b, req(rk, "/api/v1/tap/generate"), generateIO(seen)), seen.toList)
    }

    test("finding 1: generate for a tap not saved yet with a covered secret answers 200 for a restricted editor and a catalog key, with or without a catalog") {
        for (rk <- Seq(rita, salesKey); catalog <- Seq(None, Some("Sales"))) {
            val (r, seen) = generate(rk, catalog)
            assert(r.getStatusCode.value == 200, rk.label + " " + catalog + ": " + r.getBody)
            assert(seen == Seq("brand-new-tap"), rk.label + ": the model is called")
        }
    }

    test("finding 1: a key limited to what it created is still refused another identity's secret for a tap not saved yet") {
        val (r, seen) = generate(builder, None)
        assert(r.getStatusCode.value == 403 && seen.isEmpty, r.getBody)
        val (ok, _) = generate(builder, None, "builder-secret")
        assert(ok.getStatusCode.value == 200, ok.getBody)
    }

    test("finding 1: the secret catalog is the one the save would give; a body catalog the caller may not use widens nothing") {
        // restricted editor: no catalog -> its default; a catalog outside its grants -> its default too
        assert(TapAPIController.secretCatalog(req(rita), "brand-new-tap", null, null) == "Sales")
        assert(TapAPIController.secretCatalog(req(rita), "brand-new-tap", "Finance", null) == "Sales")
        assert(TapAPIController.secretCatalog(req(rita), "brand-new-tap", "Sales", null) == "Sales")
        // a stored tap keeps its catalog for a body that sends none
        assert(TapAPIController.secretCatalog(req(rita), "sales-tap", null, salesTap) == "Sales")
        // catalog key: a catalog it may create in is used; any other is ignored (the owner alone is judged)
        assert(TapAPIController.secretCatalog(req(salesKey), "brand-new-tap", "Sales", null) == "Sales")
        assert(TapAPIController.secretCatalog(req(salesKey), "brand-new-tap", "Finance", null) == null)
        assert(TapAPIController.secretCatalog(req(salesKey), "sales-tap", "Finance", salesTap) == "Sales")
    }

    test("finding 1: POST /tap/test of a tap not saved yet: the one secret rule passes a covered secret for a restricted editor and a catalog key") {
        for (rk <- Seq(rita, salesKey); bodyCatalog <- Seq[String](null, "Sales")) {
            val body = TapConfig(
                name = "brand-new-tap",
                description = "d",
                targetPipeline = null,
                catalog = bodyCatalog,
                secretName = "ada-weather",
                scriptPath = "tap-scripts/brand-new-tap_1a2b3c4d.py"
            )
            val r = req(rk, "/api/v1/tap/test")
            val judged = body.copy(catalog = TapAPIController.secretCatalog(r, body.name, body.catalog, null))
            val out = TapAPIController.testRefusal(r, body, _ => null, n => secretOwners.get(n))
                .orElse(TapAPIController.referenceRefusal(r, TapReferenceRules.Test, judged, null, lookups(), ownerOnly = judged.catalog == null))
            assert(out.isEmpty, rk.label + " " + bodyCatalog + ": " + out.map(_.getBody))
        }
    }

    // ================================================================ finding 2: exact own-name match

    test("finding 2: a limited caller's tap whose name prefixes a hidden tap's may not reference that tap's earlier script") {
        val sales = TapConfig(
            name = "sales",
            description = "d",
            targetPipeline = "sales-orders",
            catalog = "Sales",
            scriptPath = "tap-scripts/sales_ledger_aaaaaaaa.py"
        )
        for (rk <- Seq(rita, salesKey); site <- Seq(TapReferenceRules.Save, TapReferenceRules.Test, TapReferenceRules.Restore)) {
            val fs = TapReferenceRules.judge(Some(rk), site, sales, null, lookups())
            assert(fs.exists(f => f.rule == 5 && f.mode == Enforced), rk.label + " " + site + ": " + fs)
        }
        // through the readable-tap clause: a readable tap named `sales` does not admit `sales_ledger_...` either
        val readableSales = sales.copy(scriptPath = "tap-scripts/sales_cccccccc.py")
        val other = sales.copy(name = "other-tap")
        for (rk <- Seq(rita, salesKey)) {
            val fs = TapReferenceRules.judge(Some(rk), TapReferenceRules.Save, other, null, lookups(Seq(readableSales, ledgerTap)))
            assert(fs.exists(_.rule == 5), rk.label + ": " + fs)
        }
    }

    test("finding 2: a file merely named after a tap is not its script: a tap named <victim>_<8 hex> may not reference tap-scripts/<victim>_<8 hex>.py") {
        val t = TapConfig(
            name = "victim_1a2b3c4d",
            description = "d",
            targetPipeline = "sales-orders",
            catalog = "Sales",
            scriptPath = "tap-scripts/victim_1a2b3c4d.py"
        )
        for (rk <- Seq(rita, salesKey)) {
            val fs = TapReferenceRules.judge(Some(rk), TapReferenceRules.Save, t, null, lookups())
            assert(fs.exists(_.rule == 5), rk.label + ": " + fs)
            val plain = t.copy(name = "victim", scriptPath = "tap-scripts/victim.py")
            assert(TapReferenceRules.judge(Some(rk), TapReferenceRules.Save, plain, null, lookups()).exists(_.rule == 5), rk.label)
        }
        // pin: the store's own form passes
        for (rk <- Seq(rita, salesKey)) {
            val own = t.copy(name = "victim", scriptPath = "tap-scripts/victim_1a2b3c4d.py")
            assert(TapReferenceRules.judge(Some(rk), TapReferenceRules.Save, own, null, lookups()).isEmpty, rk.label)
        }
    }

    // ================================================================ finding 3: enable in order

    test("finding 3: enable in order is refused, before anything starts, when a member tap's run would be refused; otherwise none") {
        val own = salesTap.copy(name = "own-a", createdByKeyLabel = "builder", scriptPath = "tap-scripts/own-a_aaaaaaaa.py", secretName = "builder-secret")
        val foreignSecret = own.copy(name = "own-b", scriptPath = "tap-scripts/own-b_bbbbbbbb.py", secretName = "ada-weather")
        val r = CatalogAPIController.enableOrderedReferenceRefusal(req(builder, "/api/v1/catalog/Sales/enable-ordered"), Seq(own, foreignSecret), lookups())
        assert(r.exists(_.getStatusCode.value == 403), r.map(_.getBody))
        assert(CatalogAPIController.enableOrderedReferenceRefusal(req(builder), Seq(own), lookups()).isEmpty)
        // rule 6 for every caller: an administrator's catalog holding a tap outside the area
        val a = CatalogAPIController.enableOrderedReferenceRefusal(req(admin), Seq(salesTap, legacyTap), lookups())
        assert(a.exists(x => x.getStatusCode.value == 400 && x.getBody.contains("tap-scripts/")), a.map(_.getBody))
    }

    // ================================================================ finding 5: rule 6 answer for limited callers

    test("finding 5: a limited caller that may see the tap gets the 400 naming the area for its tap outside the area, at save and run") {
        for (rk <- Seq(rita, salesKey); site <- Seq(TapReferenceRules.Save, TapReferenceRules.Run)) {
            val r = TapAPIController.referenceRefusal(req(rk), site, legacyTap.copy(description = "x"), legacyTap, lookups())
            assert(r.exists(x => x.getStatusCode.value == 400 && x.getBody.contains("tap-scripts/")), rk.label + " " + site + ": " + r.map(_.getBody))
        }
    }

    test("finding 5: a hidden tap outside the area keeps the 404 (restricted user) and 403 (key), revealing nothing") {
        val r = TapAPIController.referenceRefusal(req(rita), TapReferenceRules.Run, hiddenLegacy, hiddenLegacy, lookups())
        assert(r.exists(_.getStatusCode.value == 404), r.map(_.getBody))
        assert(!r.get.getBody.contains("tap-scripts/"))
        val k = TapAPIController.referenceRefusal(req(salesKey), TapReferenceRules.Run, hiddenLegacy, hiddenLegacy, lookups())
        assert(k.exists(_.getStatusCode.value == 403), k.map(_.getBody))
        assert(!k.get.getBody.contains("tap-scripts/") && !k.get.getBody.contains("Finance"), k.get.getBody)
    }

    // ================================================================ finding 8: display read

    test("finding 8: the display read shows a script outside the tap script area; the run read still reads nothing") {
        val bucket = env.environment + "-config"
        val objects = mock(classOf[ObjectStoreUtility])
        when(objects.readBucketObject(eqTo(bucket), anyString())).thenReturn(Some("def fetch():\n    return []"))
        val store = new MinioScriptStore("tap-scripts/", objects, guardDeletes = true)
        val ref = ScriptRef("sales-legacy", "minio", "uploads/legacy/sales-legacy.py")
        assert(store.readScript(ref).isEmpty, "the run path reads nothing outside the area")
        verify(objects, never()).readBucketObject(anyString(), eqTo("uploads/legacy/sales-legacy.py"))
        assert(store.readForDisplay(ref).isDefined, "the display path shows it")
        assert(store.readForDisplay(ScriptRef("x", "minio", "tap-scripts/../uploads/x.py")).isEmpty, "a dot segment is never read")
        assert(store.readForDisplay(ScriptRef("sales-tap", "minio", "tap-scripts/sales-tap_11111111.py")).isDefined)
    }
}
