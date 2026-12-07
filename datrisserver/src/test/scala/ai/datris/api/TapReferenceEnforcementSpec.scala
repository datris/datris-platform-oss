package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.TapReferenceRules.{Enforced, Finding, Lookups}
import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{ScopeDenialFixtures, ScopeDenialWording}
import ai.datris.model._
import ai.datris.util.{APIKeyValidator, SecretNames, TapGenerateResult}
import ai.datris.util.InMemoryUserDb.grants
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

/** Story: A tap's script reference and secret are used only by a caller
  * entitled to them, and review needs update permission (enforcement)
  * (plans/stories/tap-save-references-in-scope-enforced.md), rules 5-8 of
  * plans/archive/stories/tap-save-references-in-scope.md turned from reports
  * into refusals. Rule 4 (review) is in TapReviewEnforcementSpec; the store
  * read guard in util/TapScriptStoreReadGuardSpec; the doctor row in
  * util/TapReferencesDoctorEnforcedSpec.
  *
  * Required behaviour (Acceptance):
  *  - For a caller limited to one catalog or to what it created, a save,
  *    test or version restore whose new or changed script reference names
  *    neither this tap (`tap-scripts/<tap>_...`, what the tap script store
  *    writes for this name) nor a tap it can read (the current script of a
  *    readable tap: cloning, D5) is refused, and nothing is read or run;
  *    the refusal is the one `testRefusal` gives (restricted session: the
  *    tap's 404; key: the shared 403 on `tap:read` through
  *    `CapabilityCheck.assertScope`). Its own tap's reference and a readable
  *    tap's reference pass.
  *  - For an administrator (every caller, D4) a reference outside the tap
  *    script area is refused, with a message naming the area, and nothing is
  *    written; any reference inside passes. A stored tap whose script sits
  *    outside the area is refused its next save and run.
  *  - A caller whose tap read does not cover a secret is refused a save, a
  *    generate and a run naming it, with the answer a test gives; a secret
  *    its access covers passes. A restricted session's use of any tap secret
  *    in its own catalog's taps stays as it is (Out of scope).
  *  - A version restore of a version whose script reference fails the rule
  *    is refused and nothing is written.
  *
  * Entry points: `TapReferenceRules.judge` (pure), `saveTapInternalWith` and
  * `restoreTapInternal` (the save core), `generateScriptWith` (the
  * `TapAiIO` seam), and the companion `TapAPIController.referenceRefusal` at
  * sites Test and Run (`testTap` and `runTap` have no seam; they call it).
  * No new seam is added.
  */
class TapReferenceEnforcementSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _
    private var savedScope: Option[String] = None
    private val audit = mutable.ArrayBuffer[AuditEntry]()

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        DatrisEnvironment.init(env)
        ScopeDenialFixtures.install(env)
        savedScope = sys.props.get(SecretNames.TapScopeProperty)
        sys.props(SecretNames.TapScopeProperty) = "tap"
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => audit.synchronized { audit += e; () }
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
    private def session(u: User): ResolvedKey = APIKeyValidator.resolveFromSession(u)

    private val salesCaps = Seq(
        "pipeline:read:catalog=Sales",
        "pipeline:run:catalog=Sales",
        "tap:read:catalog=Sales",
        "tap:create:catalog=Sales",
        "tap:update:catalog=Sales",
        "tap:run:catalog=Sales"
    )
    private val builderCaps = Seq("pipeline:read", "tap:read:owner=self", "tap:create", "tap:update:owner=self", "tap:run:owner=self")

    private val rita = session(User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit")))
    private val salesKey = key("sales-agent", salesCaps: _*)
    private val builder = key("builder", builderCaps: _*)
    private val limited: Seq[ResolvedKey] = Seq(rita, salesKey, builder)

    private val admin = session(User("ada", "h", User.RoleAdmin, null, null, null))
    private val editor = session(User("ed", "h", User.RoleEditor, null, null, null))
    private val fullKey = key("full-agent", "*:*")
    private val legacyKey = ResolvedKey(None, "root", Seq(Capability.FullAccess), isLegacyFullAccess = true)

    /** Unrestricted identities (no-identity callers are covered separately). */
    private val unrestricted: Seq[ResolvedKey] = Seq(admin, editor, fullKey, legacyKey)

    private def who(rk: ResolvedKey): String = Option(rk).map(_.label).getOrElse("(no identity)")

    private def req(rk: ResolvedKey, path: String = "/api/v1/tap"): HttpServletRequest = ScopeDenialFixtures.request(rk, "POST", path)._1

    // ---------------------------------------------------------------- stored taps

    private val RepoPrefix = "datris-taps/"

    private val salesTap = TapConfig(
        name = "sales-tap",
        description = "d",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        scriptPath = "tap-scripts/sales-tap_11111111.py"
    )
    private val builderTap = salesTap.copy(name = "builder-tap", createdByKeyLabel = "builder", scriptPath = "tap-scripts/builder-tap_22222222.py")
    private val financeTap = TapConfig(
        name = "finance-secret-tap",
        description = "d",
        targetPipeline = "finance-ledger",
        catalog = "Finance",
        createdByKeyLabel = "session:ada",
        scriptPath = "tap-scripts/finance-secret-tap_9f8e7d6c.py"
    )

    /** Hand-saved by an administrator with a script outside the tap script area (works on v1.64.0). */
    private val legacyTap = salesTap.copy(name = "sales-legacy", createdByKeyLabel = "root", scriptPath = "uploads/legacy/sales-legacy.py")
    private val allTaps = Seq(salesTap, builderTap, financeTap, legacyTap)

    private val secretOwners: Map[String, Option[String]] = Map("ada-weather" -> Some("session:ada"), "builder-secret" -> Some("builder"))

    private def lookups(taps: Seq[TapConfig] = allTaps): Lookups = Lookups(() => taps, n => secretOwners.get(n), () => RepoPrefix, () => Nil)

    private def judge(rk: ResolvedKey, site: String, candidate: TapConfig, stored: TapConfig): Seq[Finding] =
        TapReferenceRules.judge(Option(rk), site, candidate, stored, lookups())

    private def enforced(fs: Seq[Finding]): Seq[Finding] = fs.filter(_.mode == Enforced)

    private def newTap(name: String, path: String): TapConfig =
        TapConfig(name = name, description = "d", targetPipeline = "sales-orders", catalog = "Sales", scriptPath = path)

    private def newRepoTap(name: String, repoPath: String): TapConfig =
        TapConfig(
            name = name,
            description = "d",
            targetPipeline = "sales-orders",
            catalog = "Sales",
            scriptStorage = "github",
            scriptRepoPath = repoPath,
            scriptCommitSha = "abc123"
        )

    /** A built-in reference inside the tap script area that names no tap at all. */
    private val Unrelated = "tap-scripts/unrelated-name_1a2b3c4d.py"

    private val Sites3 = Seq(TapReferenceRules.Save, TapReferenceRules.Test, TapReferenceRules.Restore)

    /** The tap each limited caller may read (whose current script it may clone). */
    private def readableFor(rk: ResolvedKey): TapConfig = if (rk eq builder) builderTap else salesTap

    // ---------------------------------------------------------------- the save core

    private val pipelines = Seq(
        PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada"),
        PipelineConfig(name = "finance-ledger", catalog = "Finance", createdByKeyLabel = "session:ada")
    )

    private class Store(initial: Seq[TapConfig] = allTaps) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.map(t => t.name -> t): _*)
        val writes: mutable.Buffer[TapConfig] = mutable.Buffer.empty
        val scriptChecks = new AtomicInteger(0)
        val scriptReads = new AtomicInteger(0)
        val io: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
            readTap = n => taps.get(n).orNull,
            readPipeline = n => pipelines.find(_.name == n).orNull,
            secretType = _ => Some(Some(SecretNames.TapScopeTap)),
            scriptExists = _ => { scriptChecks.incrementAndGet(); true },
            readScript = _ => { scriptReads.incrementAndGet(); Some("def fetch():\n    return []") },
            loadAll = () => (taps.values.toSeq, pipelines),
            writeVersioned = (t, _, _) => {
                writes += t
                taps(t.name) = t
                t
            },
            secretOwner = n => secretOwners.get(n),
            repoPathPrefix = () => RepoPrefix
        )
        def nothingWritten(): Unit = assert(writes.isEmpty, "nothing written: " + writes)
        def nothingDone(): Unit = {
            nothingWritten()
            assert(scriptChecks.get == 0 && scriptReads.get == 0, "no script read: " + scriptChecks.get + "/" + scriptReads.get)
        }
    }

    private def save(rk: ResolvedKey, store: Store, body: TapConfig): Either[ResponseEntity[String], TapConfig] =
        new TapAPIController().saveTapInternalWith(body, null, req(rk), restored = false, store.io)

    private val hiddenVersion: ResponseEntity[String] = ResponseEntity.status(404).body[String]("{\"error\": \"No version 3 for tap 'x'\"}")

    private def restore(rk: ResolvedKey, store: Store, snap: TapConfig, live: TapConfig): Either[ResponseEntity[String], TapConfig] =
        new TapAPIController().restoreTapInternal(
            EntityVersionAPIController.tapRestoreCandidate(live.name, snap, live),
            live,
            3,
            hiddenVersion,
            req(rk, "/api/v1/tap/version/restore"),
            store.io
        )

    private def capsOf(rk: ResolvedKey): Seq[String] = if (rk eq builder) builderCaps else salesCaps

    /** The answer `POST /tap/test` gives a tap or secret the caller may not
      * use: a restricted session the 404 of the tap named, a key the shared
      * 403 on `tap:read`. */
    private def assertTestAnswer(rk: ResolvedKey, name: String, r: ResponseEntity[String]): Unit =
        if (rk.restrictedSession) {
            val nf = TapAPIController.tapNotFound(name)
            assert(r.getStatusCode == nf.getStatusCode && r.getBody == nf.getBody, who(rk) + ": " + r.getBody)
        } else {
            assert(r.getStatusCode.value == 403, who(rk) + ": " + r.getBody)
            ScopeDenialWording.assertBody(r.getBody, ScopeDenialWording.message(rk.label, "tap", "read", capsOf(rk)), Seq("session:ada", "Finance"))
        }

    private def companion(rk: ResolvedKey, site: String, candidate: TapConfig, stored: TapConfig): Option[ResponseEntity[String]] =
        TapAPIController.referenceRefusal(req(rk, "/api/v1/tap/" + site), site, candidate, stored, lookups())

    // ================================================================ rule 5: a limited caller's reference names this tap or a readable one

    test("rule 5 (judge): a limited caller's new reference naming neither this tap nor a tap it can read is an enforced finding on save, test and restore") {
        for (rk <- limited; site <- Sites3) {
            val fs = judge(rk, site, newTap("new-tap", Unrelated), null)
            assert(enforced(fs).nonEmpty, who(rk) + " " + site + ": " + fs)
        }
        // a changed reference on a stored tap is judged the same way
        for (rk <- limited; site <- Sites3) {
            val own = readableFor(rk)
            val fs = judge(rk, site, own.copy(scriptPath = Unrelated), own)
            assert(enforced(fs).nonEmpty, who(rk) + " " + site + " changed: " + fs)
        }
    }

    test("rule 5 (judge), pins: this tap's own name, a readable tap's current script, and the stored tap's current reference pass") {
        for (rk <- limited; site <- Sites3) {
            assert(enforced(judge(rk, site, newTap("new-tap", "tap-scripts/new-tap_1a2b3c4d.py"), null)).isEmpty, who(rk) + " " + site + " own name")
            val readable = readableFor(rk)
            assert(enforced(judge(rk, site, newTap("clone-tap", readable.scriptPath), null)).isEmpty, who(rk) + " " + site + " clone")
            assert(enforced(judge(rk, site, readable.copy(description = "changed"), readable)).isEmpty, who(rk) + " " + site + " unchanged")
            assert(enforced(judge(rk, site, readable.copy(description = "changed", scriptPath = null), readable)).isEmpty, who(rk) + " " + site + " omitted")
        }
    }

    test("rule 5 (judge), pin: an unrestricted caller's reference inside the area that names no tap passes") {
        for (rk <- unrestricted; site <- Sites3)
            assert(enforced(judge(rk, site, newTap("admin-tap", Unrelated), null)).isEmpty, who(rk) + " " + site)
    }

    test("rule 5 at POST /tap: a limited caller's reference naming no tap it can read is refused with the test answer; nothing is read or written") {
        for (rk <- limited) {
            val s = new Store()
            val out = save(rk, s, newTap("new-tap", Unrelated))
            assert(out.isLeft, who(rk) + ": " + out)
            assertTestAnswer(rk, "new-tap", out.left.get)
            s.nothingDone()
        }
    }

    test("rule 5 at POST /tap, pins: its own tap's reference and a readable tap's reference save as before") {
        for (rk <- limited) {
            val s1 = new Store()
            assert(save(rk, s1, newTap("new-tap", "tap-scripts/new-tap_1a2b3c4d.py")).isRight && s1.writes.size == 1, who(rk))
            val s2 = new Store()
            assert(save(rk, s2, newTap("clone-tap", readableFor(rk).scriptPath)).isRight && s2.writes.size == 1, who(rk))
        }
    }

    test("rule 5 at POST /tap/test: the same refusal as the save; its own and a readable tap's reference pass") {
        for (rk <- limited) {
            val t = companion(rk, TapReferenceRules.Test, newTap("new-tap", Unrelated), null)
            assert(t.isDefined, who(rk))
            assertTestAnswer(rk, "new-tap", t.get)
            val s = new Store()
            val saved = save(rk, s, newTap("new-tap", Unrelated))
            assert(saved.isLeft && saved.left.get.getStatusCode == t.get.getStatusCode && saved.left.get.getBody == t.get.getBody, who(rk))
            assert(companion(rk, TapReferenceRules.Test, newTap("new-tap", "tap-scripts/new-tap_1a2b3c4d.py"), null).isEmpty, who(rk))
            assert(companion(rk, TapReferenceRules.Test, newTap("clone-tap", readableFor(rk).scriptPath), null).isEmpty, who(rk))
        }
    }

    // ================================================================ version restore

    test(
        "version restore: a limited caller's version whose reference fails the rule (outside the area, a hidden tap's script, naming no readable tap) is refused; nothing is written"
    ) {
        for (rk <- Seq(rita, salesKey); snapPath <- Seq("uploads/legacy/old.py", financeTap.scriptPath, Unrelated)) {
            val live = salesTap.copy(name = "restore-" + System.nanoTime())
            val s = new Store(allTaps :+ live)
            val out = restore(rk, s, live.copy(scriptPath = snapPath, description = "v3"), live)
            assert(out.isLeft, who(rk) + " '" + snapPath + "': " + out)
            assert(Set(403, 404).contains(out.left.get.getStatusCode.value), out.left.get.getBody)
            if (rk.restrictedSession) assert(out.left.get.getStatusCode.value == 404, out.left.get.getBody)
            else assert(out.left.get.getStatusCode.value == 403, out.left.get.getBody)
            ScopeDenialWording.assertHides(out.left.get.getBody, Seq("finance-secret-tap", "Finance", "9f8e7d6c"))
            s.nothingWritten()
        }
    }

    test("version restore, pins: a version on this tap's own earlier script restores as before") {
        for (rk <- Seq(rita, salesKey)) {
            val s = new Store()
            assert(restore(rk, s, salesTap.copy(scriptPath = "tap-scripts/sales-tap_00000000.py", description = "v3"), salesTap).isRight, who(rk))
            assert(s.writes.size == 1)
        }
    }

    test("version restore: an administrator's version whose script sits outside the tap script area is refused, naming the area; nothing is written") {
        for (rk <- unrestricted) {
            val s = new Store()
            val out = restore(rk, s, salesTap.copy(scriptPath = "uploads/legacy/old.py", description = "v3"), salesTap)
            assert(out.isLeft, who(rk) + ": " + out)
            assert(out.left.get.getStatusCode.is4xxClientError, out.left.get.getBody)
            assert(out.left.get.getBody.contains("tap-scripts/"), "the message names the tap script area: " + out.left.get.getBody)
            s.nothingWritten()
        }
    }

    // ================================================================ rule 6: every caller, inside the tap script area

    test(
        "rule 6 (judge): for an administrator a reference outside the tap script area is an enforced finding at save, test and restore; any reference inside passes"
    ) {
        val outside =
            Seq("uploads/legacy/x.py", "pipeline-scripts/sales-orders/transformation_1a2b3c4d.py", "/tap-scripts/admin-tap_1.py", "TAP-SCRIPTS/admin-tap_1.py")
        for (rk <- unrestricted :+ null; site <- Sites3) {
            for (p <- outside) assert(enforced(judge(rk, site, newTap("admin-tap", p), null)).nonEmpty, who(rk) + " " + site + " '" + p + "'")
            for (p <- Seq("tap-scripts/admin-tap_1a2b3c4d.py", Unrelated, financeTap.scriptPath, salesTap.scriptPath))
                assert(enforced(judge(rk, site, newTap("admin-tap", p), null)).isEmpty, who(rk) + " " + site + " '" + p + "'")
        }
    }

    test("rule 6 (judge): a repository reference outside the repository's tap path is an enforced finding for an administrator; one inside passes") {
        for (rk <- unrestricted; site <- Sites3) {
            for (p <- Seq("elsewhere/admin-tap.py", RepoPrefix + "pipelines/sales-orders/transformation.py", RepoPrefix + "../admin-tap.py"))
                assert(enforced(judge(rk, site, newRepoTap("admin-tap", p), null)).nonEmpty, who(rk) + " " + site + " '" + p + "'")
            assert(enforced(judge(rk, site, newRepoTap("admin-tap", RepoPrefix + "admin-tap.py"), null)).isEmpty, who(rk) + " " + site)
        }
    }

    test("rule 6 (judge): a stored tap whose script sits outside the area is refused its next save and its run, for every caller") {
        for (rk <- unrestricted ++ limited) {
            assert(enforced(judge(rk, TapReferenceRules.Save, legacyTap.copy(description = "changed"), legacyTap)).nonEmpty, who(rk) + " save")
            assert(enforced(judge(rk, TapReferenceRules.Run, legacyTap, legacyTap)).nonEmpty, who(rk) + " run")
        }
        for (rk <- unrestricted ++ limited)
            assert(enforced(judge(rk, TapReferenceRules.Run, salesTap, salesTap)).isEmpty, who(rk) + " run inside the area")
    }

    test("rule 6 at POST /tap: an administrator's reference outside the area is refused with a message naming the area; nothing is read or written") {
        for (rk <- unrestricted :+ null) {
            val s = new Store()
            val out = save(rk, s, newTap("admin-tap", "uploads/legacy/sales-legacy.py"))
            assert(out.isLeft, who(rk) + ": " + out)
            assert(out.left.get.getStatusCode.is4xxClientError, out.left.get.getBody)
            assert(out.left.get.getBody.contains("tap-scripts/"), "names the tap script area: " + out.left.get.getBody)
            s.nothingDone()
        }
    }

    test(
        "rule 6 at POST /tap: the next save of a stored tap whose script sits outside the area is refused, naming the area, with or without the reference in the body"
    ) {
        for (rk <- unrestricted; body <- Seq(legacyTap.copy(description = "changed"), legacyTap.copy(description = "changed", scriptPath = null))) {
            val s = new Store()
            val out = save(rk, s, body)
            assert(out.isLeft, who(rk) + " " + body.scriptPath + ": " + out)
            assert(out.left.get.getBody.contains("tap-scripts/"), out.left.get.getBody)
            s.nothingWritten()
        }
    }

    test("rule 6 at POST /tap, pins: an administrator's reference inside the area (another tap's script included) saves as before") {
        for (rk <- unrestricted; p <- Seq("tap-scripts/admin-tap_1a2b3c4d.py", financeTap.scriptPath)) {
            val s = new Store()
            val out = save(rk, s, newTap("admin-tap", p))
            assert(out.isRight && s.writes.size == 1, who(rk) + " '" + p + "': " + out)
        }
    }

    test("rule 6 at POST /tap/test and POST /tap/run: an administrator's script outside the area is refused") {
        for (rk <- unrestricted) {
            assert(companion(rk, TapReferenceRules.Test, newTap("admin-tap", "uploads/legacy/x.py"), null).isDefined, who(rk) + " test")
            assert(companion(rk, TapReferenceRules.Run, legacyTap, legacyTap).isDefined, who(rk) + " run")
            assert(companion(rk, TapReferenceRules.Run, salesTap, salesTap).isEmpty, who(rk) + " run inside the area")
        }
    }

    // ================================================================ rules 7 and 8: the secret

    /** builder (tap read limited to what it created) and ada's secret: not covered. */
    private val notCovered = builderTap.copy(secretName = "ada-weather")
    private val covered = builderTap.copy(secretName = "builder-secret")

    test("pin: POST /tap/test's answer for a secret outside the caller's tap read is the shared 403 (testRefusal now, the one rule after)") {
        // The test route makes both checks; together they must keep this answer.
        val r = req(builder, "/api/v1/tap/test")
        val answer = TapAPIController
            .testRefusal(r, notCovered, n => allTaps.find(_.name == n).orNull, n => secretOwners.get(n))
            .orElse(TapAPIController.referenceRefusal(r, TapReferenceRules.Test, notCovered, builderTap, lookups()))
        assert(answer.isDefined)
        assertTestAnswer(builder, notCovered.name, answer.get)
        val ok = TapAPIController
            .testRefusal(r, covered, n => allTaps.find(_.name == n).orNull, n => secretOwners.get(n))
            .orElse(TapAPIController.referenceRefusal(r, TapReferenceRules.Test, covered, builderTap, lookups()))
        assert(ok.isEmpty, ok.map(_.getBody).toString)
    }

    test("rule 7 (judge): a save, generate or test naming a secret the caller's tap read does not cover is an enforced finding; rule 8: so is a run") {
        for (site <- Seq(TapReferenceRules.Save, TapReferenceRules.Generate, TapReferenceRules.Test, TapReferenceRules.Run)) {
            val fs = judge(builder, site, notCovered, builderTap)
            assert(enforced(fs).nonEmpty, site + ": " + fs)
        }
    }

    test("rules 7 and 8 at the test site: the one rule gives the test answer for the secret (testRefusal's secret half is folded into it)") {
        val t = companion(builder, TapReferenceRules.Test, notCovered, builderTap)
        assert(t.isDefined)
        assertTestAnswer(builder, notCovered.name, t.get)
    }

    test(
        "rules 7 and 8, pins: a secret the caller's access covers, a missing secret, a catalog key in its catalog, a restricted session in its own catalog, and unrestricted callers pass"
    ) {
        for (site <- Seq(TapReferenceRules.Save, TapReferenceRules.Generate, TapReferenceRules.Test, TapReferenceRules.Run)) {
            assert(enforced(judge(builder, site, covered, builderTap)).isEmpty, site)
            assert(enforced(judge(builder, site, builderTap.copy(secretName = "no-such-secret"), builderTap)).isEmpty, site)
            val salesWithSecret = salesTap.copy(secretName = "ada-weather")
            assert(enforced(judge(rita, site, salesWithSecret, salesTap)).isEmpty, "rita " + site)
            assert(enforced(judge(salesKey, site, salesWithSecret, salesTap)).isEmpty, "sales-agent " + site)
            for (rk <- unrestricted :+ null) assert(enforced(judge(rk, site, notCovered, builderTap)).isEmpty, who(rk) + " " + site)
        }
    }

    test("rule 7 at POST /tap: a key saving its tap with a secret its tap read does not cover is refused with the test answer; nothing is written") {
        val s = new Store()
        val out = save(builder, s, notCovered.copy(description = "now with a secret"))
        assert(out.isLeft, out.toString)
        assertTestAnswer(builder, notCovered.name, out.left.get)
        s.nothingWritten()
        assert(s.taps(builderTap.name) eq builderTap)
    }

    test("rule 7 at POST /tap, pins: the same key saves with its own secret; a restricted session saves its catalog's tap with any tap secret") {
        val s = new Store()
        assert(save(builder, s, covered.copy(description = "own secret")).isRight && s.writes.size == 1)
        val s2 = new Store()
        val out = save(rita, s2, salesTap.copy(secretName = "ada-weather", description = "with ada's secret"))
        assert(out.isRight && s2.writes.size == 1, out.toString)
    }

    private def generateIO(seen: mutable.Buffer[String], writes: mutable.Buffer[TapConfig], stored: Seq[TapConfig]): TapAPIController.TapAiIO =
        TapAPIController.TapAiIO(
            readTap = n => stored.find(_.name == n).orNull,
            readScript = _ => None,
            write = t => { writes += t; () },
            writeVersioned = (t, _, _) => { writes += t; t },
            secretType = _ => Some(Some(SecretNames.TapScopeTap)),
            secretOwner = nm => secretOwners.get(nm),
            generate = (_, nm, _, _, _) => {
                seen += nm
                TapGenerateResult("def fetch():\n    return []", new java.util.ArrayList[String](), "tap-scripts/" + nm + "_1a2b3c4d.py")
            },
            fix = (_, _, _, _, _, _, _) => fail("not called"),
            review = (_, _, _, _, _, _, _) => fail("not called"),
            optimize = (_, _, _, _, _, _, _) => fail("not called")
        )

    private def generateBody(tapName: String, secret: String): java.util.Map[String, String] = {
        val b = new java.util.HashMap[String, String]()
        b.put("description", "fetch the weather")
        b.put("tapName", tapName)
        b.put("secretName", secret)
        b
    }

    test(
        "rule 7 at POST /tap/generate: a key naming a secret its tap read does not cover is refused with the test answer, before the model; nothing is written"
    ) {
        for (name <- Seq(builderTap.name, "brand-new-tap")) {
            val seen = mutable.Buffer[String]()
            val writes = mutable.Buffer[TapConfig]()
            val r = new TapAPIController().generateScriptWith(
                generateBody(name, "ada-weather"),
                req(builder, "/api/v1/tap/generate"),
                generateIO(seen, writes, allTaps)
            )
            assertTestAnswer(builder, name, r)
            assert(seen.isEmpty, "no model call: " + seen)
            assert(writes.isEmpty, "nothing written: " + writes)
        }
    }

    test("rule 7 at POST /tap/generate, pins: the key's own secret and a restricted session's catalog tap with any tap secret generate as before") {
        val seen = mutable.Buffer[String]()
        val writes = mutable.Buffer[TapConfig]()
        val r = new TapAPIController().generateScriptWith(
            generateBody(builderTap.name, "builder-secret"),
            req(builder, "/api/v1/tap/generate"),
            generateIO(seen, writes, allTaps)
        )
        assert(r.getStatusCode.value == 200 && seen.size == 1, r.getBody)
        val seen2 = mutable.Buffer[String]()
        val r2 = new TapAPIController().generateScriptWith(
            generateBody(salesTap.name, "ada-weather"),
            req(rita, "/api/v1/tap/generate"),
            generateIO(seen2, mutable.Buffer(), allTaps)
        )
        assert(r2.getStatusCode.value == 200 && seen2.size == 1, r2.getBody)
    }

    test("rule 8 at POST /tap/run: a limited caller's run of a stored tap with a secret its tap read does not cover is refused with the test answer") {
        val r = companion(builder, TapReferenceRules.Run, notCovered, notCovered)
        assert(r.isDefined)
        assertTestAnswer(builder, notCovered.name, r.get)
    }

    test("rule 8 at POST /tap/run, pins: its own secret, a restricted session's catalog tap with any tap secret, and an unrestricted caller run as before") {
        assert(companion(builder, TapReferenceRules.Run, covered, covered).isEmpty)
        val salesWithSecret = salesTap.copy(secretName = "ada-weather")
        assert(companion(rita, TapReferenceRules.Run, salesWithSecret, salesWithSecret).isEmpty)
        for (rk <- unrestricted :+ null) assert(companion(rk, TapReferenceRules.Run, notCovered, notCovered).isEmpty, who(rk))
    }

    // ================================================================ the refusals' log and audit rows

    test("a refusal is audited as denied (the report rows of the first release become the refusal's rows)") {
        val n = "denied-" + System.nanoTime()
        val r = TapAPIController.referenceRefusal(
            req(builder, "/api/v1/tap/run"),
            TapReferenceRules.Run,
            notCovered.copy(name = n),
            notCovered.copy(name = n),
            lookups()
        )
        assert(r.isDefined)
        val rows = audit.synchronized(audit.toList).filter(_.resourceName.contains(n))
        // as the enforced rule S4 rows are: outcome denied, metadata enforced true
        assert(
            rows.exists(e => e.category == "tap" && e.outcome == "denied" && e.metadata.exists(md => md.has("enforced") && md.get("enforced").getAsBoolean)),
            rows.toString
        )
        assert(!rows.exists(_.outcome == "warning"), "no report row for a refusal: " + rows)
    }
}
