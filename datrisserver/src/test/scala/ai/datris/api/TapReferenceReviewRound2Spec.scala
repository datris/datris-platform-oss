package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.TapReferenceRules.{Enforced, Lookups}
import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{APIKeyValidator, CatalogOps, SecretNames}
import ai.datris.util.InMemoryUserDb.grants
import com.google.gson.JsonParser
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.mutable

/** Story: tap script references and secrets enforced
  * (plans/stories/tap-save-references-in-scope-enforced.md), review round 2:
  *  - finding 1: only a genuine catalog placeholder (a `__catalog__` name
  *    with no script reference, no secret and not an HTTP tap) is exempt;
  *    any other tap whose name starts with `__catalog__` is judged as any tap;
  *  - finding 2: the "secret's owner alone" judgement applies only to a
  *    generate or test of a tap not saved yet with no usable catalog; a save
  *    or run of an uncataloged tap is judged strictly, as v1.64.0 reported;
  *  - finding 4 (b): a lookup the rules need that fails is a 503 saying the
  *    check could not be completed and nothing was run or written. */
class TapReferenceReviewRound2Spec extends AnyFunSuite with BeforeAndAfterEach {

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
    private def req(rk: ResolvedKey, path: String = "/api/v1/tap"): HttpServletRequest = ScopeDenialFixtures.request(rk, "POST", path)._1

    private val selfKey = key("self-runner", "tap:run", "tap:create", "tap:update:owner=self", "tap:read:owner=self")
    private val rita = APIKeyValidator.resolveFromSession(
        User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))
    )
    private val admin = APIKeyValidator.resolveFromSession(User("ada", "h", User.RoleAdmin, null, null, null))

    private val secretOwners: Map[String, Option[String]] = Map("admin-secret" -> Some("session:ada"), "own-secret" -> Some("self-runner"))
    private def lookups(taps: Seq[TapConfig] = Nil): Lookups = Lookups(() => taps, n => secretOwners.get(n), () => "datris-taps/", () => Nil)

    private val disguised = TapConfig(
        name = "__catalog__x",
        description = "d",
        targetPipeline = null,
        createdByKeyLabel = "self-runner",
        scriptPath = "tap-scripts/__catalog__x_1a2b3c4d.py",
        secretName = "admin-secret"
    )

    private class Store(initial: Seq[TapConfig] = Nil) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.map(t => t.name -> t): _*)
        val writes: mutable.Buffer[TapConfig] = mutable.Buffer.empty
        val io: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
            readTap = n => taps.get(n).orNull,
            readPipeline = _ => null,
            secretType = _ => Some(Some(SecretNames.TapScopeTap)),
            scriptExists = _ => true,
            readScript = _ => Some("def fetch():\n    return []"),
            loadAll = () => (taps.values.toSeq, Nil),
            writeVersioned = (t, _, _) => { writes += t; taps(t.name) = t; t },
            secretOwner = n => secretOwners.get(n),
            repoPathPrefix = () => "datris-taps/"
        )
    }

    // ================================================================ finding 1

    test("finding 1: a __catalog__-named tap with a script and an uncovered secret is judged as any tap at test, save and run") {
        for (site <- Seq(TapReferenceRules.Test, TapReferenceRules.Save, TapReferenceRules.Run)) {
            val fs = TapReferenceRules.judge(Some(selfKey), site, disguised, disguised, lookups())
            assert(fs.exists(_.mode == Enforced), site + ": " + fs)
            val r = TapAPIController.referenceRefusal(req(selfKey), site, disguised, disguised, lookups())
            assert(r.exists(_.getStatusCode.value == 403), site + ": " + r.map(_.getBody))
        }
        // a restricted session: the tap's 404
        val sales = disguised.copy(catalog = "Sales", createdByKeyLabel = "session:rita", secretName = "admin-secret")
        val hiddenScript = TapConfig(
            name = "fin",
            description = "d",
            targetPipeline = null,
            catalog = "Finance",
            createdByKeyLabel = "x",
            scriptPath = "tap-scripts/fin_aaaaaaaa.py"
        )
        val r = TapAPIController.referenceRefusal(
            req(rita),
            TapReferenceRules.Save,
            sales.copy(scriptPath = hiddenScript.scriptPath, secretName = null),
            null,
            lookups(Seq(hiddenScript))
        )
        assert(r.exists(_.getStatusCode.value == 404), r.map(_.getBody))
    }

    test("finding 1: POST /tap of a __catalog__-named tap with an uncovered secret is refused; nothing written") {
        // Re-pinned by plans/stories/tap-placeholder-name-and-small-gaps.md
        // (Gap A): the placeholder name rule answers first, 400 (was 403).
        val s = new Store()
        val out = new TapAPIController().saveTapInternalWith(disguised, null, req(selfKey), restored = false, s.io)
        assert(out.isLeft && out.left.get.getStatusCode.value == 400, out.toString)
        assert(s.writes.isEmpty)
    }

    test("finding 1: POST /tap of a stored real __catalog__-named tap with an uncovered secret is refused by rule 7 (403); nothing written") {
        // The disguised tap is stored (a real tap the key created), so the
        // placeholder name rule lets the save through and rule 7 answers.
        val s = new Store(Seq(disguised))
        val out = new TapAPIController().saveTapInternalWith(disguised.copy(description = "changed"), null, req(selfKey), restored = false, s.io)
        assert(out.isLeft && out.left.get.getStatusCode.value == 403, out.toString)
        assert(out.left.get.getBody.contains("tap:read"), out.left.get.getBody)
        assert(s.writes.isEmpty)
    }

    test("finding 1, pin: a bare catalog placeholder (no script, no secret) is still exempt and saves") {
        val placeholder = TapConfig(name = CatalogOps.Placeholder.name("Sales"), description = "d", targetPipeline = null, catalog = "Sales")
        for (site <- Seq(TapReferenceRules.Save, TapReferenceRules.Run))
            assert(TapReferenceRules.judge(Some(selfKey), site, placeholder, null, lookups()).isEmpty, site)
        val s = new Store()
        val out = new TapAPIController().saveTapInternalWith(placeholder, null, req(admin), restored = false, s.io)
        assert(out.isRight && s.writes.size == 1, out.toString)
    }

    test("finding 1: the refusal of a __catalog__-named tap is audited as denied like any other") {
        val rows = mutable.Buffer[AuditEntry]()
        AuditLog.sinkOverride = (e: AuditEntry) => rows.synchronized { rows += e; () }
        val r = TapAPIController.referenceRefusal(req(selfKey), TapReferenceRules.Run, disguised, disguised, lookups())
        assert(r.isDefined)
        assert(rows.exists(e => e.resourceName.contains("__catalog__x") && e.outcome == "denied"), rows.toString)
    }

    // ================================================================ finding 2

    private val crossKey = key("cross", "tap:create", "tap:read:owner=self", "tap:read:catalog=Sales", "tap:run")

    test("finding 2: a stored uncataloged tap with another identity's secret is refused at save and run for a key whose read names a catalog") {
        val t = TapConfig(
            name = "loose",
            description = "d",
            targetPipeline = null,
            createdByKeyLabel = "cross",
            scriptPath = "tap-scripts/loose_1a2b3c4d.py",
            secretName = "admin-secret"
        )
        for (site <- Seq(TapReferenceRules.Save, TapReferenceRules.Run)) {
            val fs = TapReferenceRules.judge(Some(crossKey), site, t, t, lookups())
            assert(fs.exists(f => f.rule == 7 || f.rule == 8), site + ": " + fs)
        }
        val s = new Store()
        val out = new TapAPIController().saveTapInternalWith(t, null, req(crossKey), restored = false, s.io)
        assert(out.isLeft && out.left.get.getStatusCode.value == 403, out.toString)
    }

    test("finding 2, pin: the owner-alone judgement still applies to a test of a tap not saved yet with no usable catalog") {
        val t = TapConfig(name = "fresh", description = "d", targetPipeline = null, scriptPath = "tap-scripts/fresh_1a2b3c4d.py", secretName = "admin-secret")
        val fs = TapReferenceRules.judge(Some(crossKey), TapReferenceRules.Test, t, null, lookups(), ownerOnly = true)
        assert(fs.isEmpty, fs.toString)
        assert(TapReferenceRules.judge(Some(crossKey), TapReferenceRules.Test, t, null, lookups()).nonEmpty, "without the flag it is strict")
    }

    // ================================================================ finding 4 (b)

    test("finding 4: a failed lookup is a 503 saying the check could not be completed and nothing was run or written") {
        val failing =
            Lookups(() => throw new IllegalStateException("mongo down"), _ => throw new IllegalStateException("vault down"), () => "datris-taps/", () => Nil)
        val r: Option[ResponseEntity[String]] =
            TapAPIController.referenceRefusal(
                req(selfKey),
                TapReferenceRules.Run,
                disguised.copy(name = "t1", scriptPath = "tap-scripts/t1_1a2b3c4d.py"),
                disguised.copy(name = "t1", scriptPath = "tap-scripts/t1_1a2b3c4d.py"),
                failing
            )
        assert(r.exists(_.getStatusCode.value == 503), r.map(_.getBody))
        val msg = JsonParser.parseString(r.get.getBody).getAsJsonObject.get("error").getAsString
        assert(msg.contains("could not be completed") && msg.contains("nothing was run or written"), msg)
        // the save path: nothing written
        val s = new Store()
        val out = new TapAPIController().saveTapInternalWith(
            disguised.copy(name = "t1", scriptPath = "tap-scripts/t1_1a2b3c4d.py"),
            null,
            req(selfKey),
            restored = false,
            s.io.copy(secretOwner = _ => throw new IllegalStateException("vault down"))
        )
        assert(out.isLeft && out.left.get.getStatusCode.value == 503 && s.writes.isEmpty, out.toString)
    }
}
