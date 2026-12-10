package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.{TapAPIController, TapReferenceRules}
import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{ScopeDenialFixtures, TapPrincipal}
import ai.datris.auth.TapPrincipal.{Resolved, Unresolved}
import ai.datris.model._
import ai.datris.util.DoctorService._
import ai.datris.util.InMemoryUserDb.grants
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: Tap script, script reference and secret rules, first release
  * (plans/stories/tap-save-references-in-scope.md): the `tap.references`
  * doctor row and the scan behind it. Since the enforcement story
  * (plans/stories/tap-save-references-in-scope-enforced.md) the row is an
  * error for taps now refused, the review group is gone, and each refusal
  * is logged and audited (no once-a-day bound).
  *
  * Names the implementation must provide (modelled on TapOwnerScopeScan and
  * the `tap.owner_scope` row):
  * {{{
  * object ai.datris.util.TapReferenceScan {
  *   val OutsideArea = "outsideArea"                 // a built-in script outside tap-scripts/ (rule 6)
  *   val SharedScript = "sharedScript"               // one script shared by taps of different catalogs or owners (rule 5)
  *   val SecretOutsideOwner = "secretOutsideOwner"   // owner (TapPrincipal) has scoped tap read not covering the secret (rules 7, 8)
  *   case class Finding(group: String, name: String, detail: String = null)   // name: the tap
  *   case class Result(findings: List[Finding], unreadable: List[String])
  *   object Result { val empty: Result }
  *   // pure; each distinct owner label and secret looked up at most once; a failed lookup lists the tap under `unreadable`;
  *   // catalog placeholder taps skipped
  *   def scan(taps: List[TapConfig], resolveOwner: String => TapPrincipal.Resolution,
  *            secretOwner: String => Option[Option[String]]): Result
  *   def liveScan(): Result
  * }
  * object DoctorService {
  *   trait Probes { def tapReferenceScan(): TapReferenceScan.Result = TapReferenceScan.Result.empty }   // LiveProbes overrides
  *   class TapReferencesCheck(probes: Probes) extends Check   // id "tap.references", startupSafe, error for refused taps,
  *                                                            // registered right after tap.owner_scope
  * }
  * }}}
  * A refusal's log and audit rows are written for every refusal.
  */
class TapReferenceScanSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _
    private val audit = mutable.ArrayBuffer[AuditEntry]()

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        DatrisEnvironment.init(env)
        ScopeDenialFixtures.install(env)
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => audit.synchronized { audit += e; () }
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(savedValues)
    }

    // ---------------------------------------------------------------- fixtures

    private def key(label: String, caps: String*): ResolvedKey = ScopeDenialFixtures.key(label, caps: _*)
    private val builder = key("builder", "tap:read:owner=self", "tap:create", "tap:update:owner=self", "tap:run:owner=self")
    private val rita = APIKeyValidator.resolveFromSession(
        User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))
    )

    private def tap(name: String, catalog: String, owner: String, path: String, secret: String = null) =
        TapConfig(name = name, description = "d", targetPipeline = "p", catalog = catalog, createdByKeyLabel = owner, scriptPath = path, secretName = secret)

    private val owners: Map[String, TapPrincipal.Resolution] = Map("builder" -> Resolved(builder), "session:rita" -> Resolved(rita), "gone" -> Unresolved)
    private def resolve(label: String): TapPrincipal.Resolution = owners.getOrElse(label, TapPrincipal.Full)
    private val secretOwners: Map[String, Option[String]] = Map("ada-weather" -> Some("session:ada"), "builder-secret" -> Some("builder"))

    private def scan(taps: List[TapConfig]): TapReferenceScan.Result =
        TapReferenceScan.scan(taps, resolve, n => secretOwners.get(n))

    private def names(r: TapReferenceScan.Result, group: String): List[String] = r.findings.filter(_.group == group).map(_.name)

    // ================================================================ the scan

    test("scan: nothing to report for taps inside the area, unshared, with secrets their owners' access covers") {
        val r = scan(
            List(
                tap("a", "Sales", "session:ada", "tap-scripts/a_11111111.py", "ada-weather"),
                tap("b", "Sales", "builder", "tap-scripts/b_22222222.py", "builder-secret"),
                tap("c", "Sales", "session:rita", "tap-scripts/c_33333333.py", "ada-weather")
            )
        )
        assert(r.findings.isEmpty && r.unreadable.isEmpty, r.toString)
    }

    test("scan: a tap whose built-in script sits outside the tap script area is listed (every form)") {
        val outside =
            Seq("uploads/x.csv", "pipeline-scripts/p/transformation_1a2b.py", "tap-scripts/../uploads/x.py", "/tap-scripts/o_1.py", "TAP-SCRIPTS/o_1.py")
        val taps = outside.zipWithIndex.map { case (p, i) => tap("out-" + i, "Sales", "session:ada", p) }.toList :+ tap(
            "in",
            "Sales",
            "session:ada",
            "tap-scripts/in_1.py"
        )
        val r = scan(taps)
        assert(names(r, TapReferenceScan.OutsideArea).toSet == outside.indices.map("out-" + _).toSet, r.toString)
    }

    test("scan: the built-in forms with an empty or dot segment are listed as outside the area") {
        val outside = Seq("tap-scripts//o_1.py", "tap-scripts/o_1.py/", "tap-scripts/./o_1.py", "./tap-scripts/o_1.py")
        val r = scan(outside.zipWithIndex.map { case (p, i) => tap("sp-" + i, "Sales", "session:ada", p) }.toList)
        assert(names(r, TapReferenceScan.OutsideArea).toSet == outside.indices.map("sp-" + _).toSet, r.toString)
    }

    private def repoTap(name: String, path: String) =
        TapConfig(
            name = name,
            description = "d",
            targetPipeline = "p",
            catalog = "Sales",
            createdByKeyLabel = "session:ada",
            scriptStorage = "github",
            scriptRepoPath = path,
            scriptCommitSha = "abc123"
        )

    test("scan: a tap stored in a code repository whose path is outside the current repository tap path is listed; the settings are read once") {
        val reads = new AtomicInteger(0)
        val taps = List(
            repoTap("repo-in", "datris-taps/repo-in.py"),
            repoTap("repo-old-prefix", "old-taps/repo-old-prefix.py"),
            repoTap("repo-pipelines", "datris-taps/pipelines/p/transformation.py"),
            repoTap("repo-doubled", "datris-taps//repo-doubled.py"),
            tap("builtin-in", "Sales", "session:ada", "tap-scripts/b_1.py")
        )
        val r = TapReferenceScan.scan(taps, resolve, n => secretOwners.get(n), () => { reads.incrementAndGet(); "datris-taps/" })
        assert(names(r, TapReferenceScan.OutsideArea) == List("repo-old-prefix", "repo-pipelines", "repo-doubled"), r.toString)
        assert(reads.get == 1, reads.get.toString)
        assert(r.unreadable.isEmpty, r.toString)
    }

    test("scan: on an install whose path prefix has an empty or dot segment, the repository taps the store wrote are not listed; the rest still is") {
        for (prefix <- Seq("/datris-taps", "//datris-taps/", "datris-taps//", "./datris-taps/", "org//taps/", "/", "./")) {
            val pre = TapReferenceRules.normalizePrefix(prefix)
            val taps = List(
                repoTap("repo-in", pre + "repo-in.py"),
                repoTap("repo-doubled", pre + "/repo-doubled.py"),
                repoTap("repo-pipelines", pre + "pipelines/p/transformation.py"),
                repoTap("pipelines_p_transformation", pre + "pipelines_p_transformation.py")
            )
            val r = TapReferenceScan.scan(taps, resolve, n => secretOwners.get(n), () => pre)
            assert(names(r, TapReferenceScan.OutsideArea) == List("repo-doubled", "repo-pipelines"), prefix + ": " + r)
        }
    }

    test("scan: taps of different catalogs on one repository file, however its path is written, share one script; two different paths do not") {
        val r = TapReferenceScan.scan(
            List(
                repoTap("c-sales", "datris-taps/shared/x.py"),
                repoTap("c-finance", "datris-taps/shared_x.py").copy(catalog = "Finance"),
                repoTap("n-sales", "datris-taps/n.py"),
                repoTap("n-finance", "datris-taps//n.py").copy(catalog = "Finance"),
                repoTap("alone-sales", "datris-taps/alone-x.py"),
                repoTap("alone-finance", "datris-taps/alone_y.py").copy(catalog = "Finance")
            ),
            resolve,
            n => secretOwners.get(n),
            () => "datris-taps/"
        )
        assert(names(r, TapReferenceScan.SharedScript).toSet == Set("n-sales", "n-finance"), r.toString)
    }

    test("scan: a repository tap whose name starts with the pipelines word, at the path the store writes, is not listed") {
        for (n <- Seq("pipelines_sales-orders_transformation", "pipelines", "pipelines-tap", "pipelinesx")) {
            val r = TapReferenceScan.scan(List(repoTap(n, "datris-taps/" + n + ".py")), resolve, x => secretOwners.get(x), () => "datris-taps/")
            assert(names(r, TapReferenceScan.OutsideArea).isEmpty && r.unreadable.isEmpty, n + ": " + r)
        }
        val r = TapReferenceScan.scan(
            List(repoTap("in-folder", "datris-taps/pipelines/p/transformation.py")),
            resolve,
            x => secretOwners.get(x),
            () => "datris-taps/"
        )
        assert(names(r, TapReferenceScan.OutsideArea) == List("in-folder"), r.toString)
    }

    test("scan: the repository settings are not read when no tap is stored in a repository; a failed read lists the repository taps as unreadable") {
        val reads = new AtomicInteger(0)
        TapReferenceScan.scan(
            List(tap("b", "Sales", "session:ada", "tap-scripts/b_1.py")),
            resolve,
            n => secretOwners.get(n),
            () => {
                reads.incrementAndGet(); "datris-taps/"
            }
        )
        assert(reads.get == 0)
        val r = TapReferenceScan.scan(
            List(repoTap("repo-a", "datris-taps/repo-a.py"), tap("out", "Sales", "session:ada", "uploads/x.py")),
            resolve,
            n => secretOwners.get(n),
            () => throw new IllegalStateException("mongo down")
        )
        assert(r.unreadable == List("repo-a"), r.toString)
        assert(names(r, TapReferenceScan.OutsideArea) == List("out"), r.toString)
    }

    test("scan: one script shared by taps of different catalogs or owners lists each of them; sharing within one catalog and owner is not listed") {
        val shared = "tap-scripts/shared_44444444.py"
        val r = scan(
            List(
                tap("s-sales", "Sales", "session:ada", shared),
                tap("s-finance", "Finance", "session:ada", shared),
                tap("o-1", "Sales", "session:ada", "tap-scripts/o_5.py"),
                tap("o-2", "Sales", "builder", "tap-scripts/o_5.py"),
                tap("same-1", "Sales", "session:ada", "tap-scripts/same_6.py"),
                tap("same-2", "Sales", "session:ada", "tap-scripts/same_6.py")
            )
        )
        assert(names(r, TapReferenceScan.SharedScript).toSet == Set("s-sales", "s-finance", "o-1", "o-2"), r.toString)
    }

    test("scan: a tap whose owner's scoped tap read does not cover its secret is listed; full, unresolved and covered owners are not") {
        val r = scan(
            List(
                tap("b-ada", "Sales", "builder", "tap-scripts/b-ada_1.py", "ada-weather"),
                tap("b-own", "Sales", "builder", "tap-scripts/b-own_1.py", "builder-secret"),
                tap("r-ada", "Sales", "session:rita", "tap-scripts/r-ada_1.py", "ada-weather"),
                tap("full-ada", "Sales", "session:ada", "tap-scripts/full-ada_1.py", "ada-weather"),
                tap("gone-ada", "Sales", "gone", "tap-scripts/gone-ada_1.py", "ada-weather"),
                tap("b-missing", "Sales", "builder", "tap-scripts/b-missing_1.py", "no-such-secret")
            )
        )
        assert(names(r, TapReferenceScan.SecretOutsideOwner) == List("b-ada"), r.toString)
    }

    test("scan: a failed owner or secret lookup lists the tap as unreadable, never as nothing to report; each lookup is made at most once") {
        val secretReads = new AtomicInteger(0)
        val ownerReads = new AtomicInteger(0)
        val taps = List(
            tap("flaky-1", "Sales", "builder", "tap-scripts/f1_1.py", "vault-down"),
            tap("flaky-2", "Sales", "builder", "tap-scripts/f2_1.py", "vault-down"),
            tap("lost-owner", "Sales", "key-store-down", "tap-scripts/l_1.py", "ada-weather")
        )
        val r = TapReferenceScan.scan(
            taps,
            l => { ownerReads.incrementAndGet(); if (l == "key-store-down") throw new IllegalStateException("keys down") else resolve(l) },
            n => { secretReads.incrementAndGet(); if (n == "vault-down") throw new IllegalStateException("vault down") else secretOwners.get(n) }
        )
        assert(r.unreadable.toSet == Set("flaky-1", "flaky-2", "lost-owner"), r.toString)
        assert(secretReads.get <= 2, "one read per distinct secret: " + secretReads.get)
        assert(ownerReads.get <= 2, "one lookup per distinct owner: " + ownerReads.get)
    }

    test("scan: genuine catalog placeholders (no script, no secret) are never listed") {
        val r = scan(List(tap(CatalogOps.Placeholder.name("Sales"), "Sales", "session:ada", null)))
        assert(r.findings.isEmpty, r.toString)
    }

    test("scan: a tap named like a placeholder but carrying a script is judged as any tap (enforcement refuses it, so the doctor lists it)") {
        // (was: every __catalog__ name skipped, a script outside the area included)
        val r =
            scan(List(tap("__catalog__x", "Sales", "session:ada", "pipeline-scripts/p/x.py"), tap("real", "Sales", "session:ada", "pipeline-scripts/p/x.py")))
        assert(names(r, TapReferenceScan.OutsideArea).toSet == Set("__catalog__x", "real"), r.toString)
    }

    // ================================================================ the doctor row

    private val doctorSpec = new DoctorServiceSpec
    private val slots = Slots("oss/ai-primary", "oss/codegen", "oss/embedding")

    private def probes(r: => TapReferenceScan.Result): Probes =
        new doctorSpec.FakeProbes() {
            override def tapReferenceScan(): TapReferenceScan.Result = r
        }

    private def referencesCheck(p: Probes): Check = {
        val all = DoctorService.checks(p, slots, "1.62.0", Map.empty)
        all.find(_.id == "tap.references").getOrElse(fail("no tap.references check in " + all.map(_.id)))
    }

    private val sample = TapReferenceScan.Result(
        List(
            TapReferenceScan.Finding(TapReferenceScan.OutsideArea, "hand-saved-tap"),
            TapReferenceScan.Finding(TapReferenceScan.SharedScript, "finance-copy"),
            TapReferenceScan.Finding(TapReferenceScan.SecretOutsideOwner, "builder-weather")
        ),
        Nil
    )
    private val sampleNames = Seq("hand-saved-tap", "finance-copy", "builder-weather")

    test("tap.references is ok with nothing to report") {
        val byDefault = referencesCheck(new doctorSpec.FakeProbes()).run()
        assert(byDefault.status == "ok", "the Probes default has nothing to report: " + byDefault)
        val empty = referencesCheck(probes(TapReferenceScan.Result(Nil, Nil))).run()
        assert(empty.status == "ok" && empty.remediation.isEmpty, empty.toString)
    }

    test("tap.references is an error naming each tap, saying which taps are refused on their next save, test or run (no review group)") {
        val r = referencesCheck(probes(sample)).run()
        assert(r.status == "error" && r.severity == "error", r.toString)
        sampleNames.foreach(n => assert(r.detail.contains(n), n + " in " + r.detail))
        assert(r.detail.contains("refused on their next save, test or run"), "says what is refused: " + r.detail)
        assert(!r.detail.contains("since"), "no review group: " + r.detail)
        assert(r.remediation.nonEmpty)
    }

    test("tap.references is an error only when a refused group (outside the area, secret outside the owner's access) has a finding") {
        val errors = Seq(
            sample,
            TapReferenceScan.Result(sample.findings, List("t-flaky")),
            TapReferenceScan.Result((1 to 300).toList.map(i => TapReferenceScan.Finding(TapReferenceScan.OutsideArea, "t" + i)), Nil),
            TapReferenceScan.Result(List(TapReferenceScan.Finding(TapReferenceScan.SecretOutsideOwner, "s")), Nil)
        )
        for (in <- errors) {
            val r = DoctorService.runOne(referencesCheck(probes(in)))
            assert(r.status == "error" && r.severity == "error", in.toString + " -> " + r)
        }
        val notErrors = Seq(
            TapReferenceScan.Result(Nil, Nil),
            TapReferenceScan.Result(Nil, List("t-flaky")),
            TapReferenceScan.Result(List(TapReferenceScan.Finding(TapReferenceScan.SharedScript, "finance-copy")), Nil)
        )
        for (in <- notErrors) {
            val r = DoctorService.runOne(referencesCheck(probes(in)))
            assert(r.status != "error" && r.severity != "error", in.toString + " -> " + r)
        }
        val failing = DoctorService.runOne(referencesCheck(probes(throw new RuntimeException("mongo down"))))
        assert(failing.status != "error" && failing.severity != "error", failing.toString)
    }

    test("tap.references warns that it could not check when a store read fails") {
        val thrown = DoctorService.runOne(referencesCheck(probes(throw new RuntimeException("mongo down"))))
        assert(thrown.status == "warn" && thrown.detail.contains("could not"), thrown.toString)
        val partial = referencesCheck(probes(TapReferenceScan.Result(Nil, List("t-flaky", "t-broken")))).run()
        assert(partial.status == "warn" && partial.detail.contains("could not"), partial.toString)
        assert(partial.detail.contains("t-flaky") && partial.detail.contains("t-broken"), partial.detail)
    }

    test("tap.references is startup-safe and in the full report, right after tap.owner_scope; the other checks keep their order") {
        val p = probes(sample)
        assert(referencesCheck(p).startupSafe)
        val fullIds = DoctorService.run("full", Set.empty, Map.empty, p, slots, "1.62.0").checks.map(_.id)
        assert(fullIds.indexOf("tap.references") == fullIds.indexOf("tap.owner_scope") + 1, fullIds.toString)
        val quickIds = DoctorService.run("quick", Set.empty, Map.empty, p, slots, "1.62.0").checks.map(_.id)
        assert(quickIds.contains("tap.references"), quickIds.toString)
        val startup = DoctorService.runStartup(p, slots, "1.62.0")
        assert(startup.find(_.id == "tap.references").exists(_.status == "error"), startup.toString)
        val v1610Order = Seq(
            "vault.token_ttl",
            "vault.ai_slots",
            "jdbc.mssql_driver",
            "objectstore.bucket_overrides",
            "ai.embedding_model",
            "disk.usage",
            "staging.area",
            "staging.orphans",
            "tap.secret_scope",
            "tap.owner_scope",
            "keys.inert_scopes",
            "codegen.isolation",
            "runner.concurrency",
            "ai.sample_values",
            "governance.controls",
            // plans/stories/pipeline-delete-policy-override-applies.md
            "policy.inert_overrides",
            "audit.strict",
            "provenance.strict",
            "version.skew",
            "env.seen",
            "env.label"
        )
        // approvals.restricted_approver (plans/stories/approval-by-restricted-approver-holds-requester-scope.md)
        // has its position pinned in DoctorServiceSpec.
        // catalog.reserved_names (plans/stories/tap-small-leftovers-v1-66.md, Part B) sits right after approvals.restricted_approver.
        // mongo.destination_database (plans/stories/mongo-database-name-delete-vs-load.md) is registered; position not pinned.
        assert(
            fullIds.filterNot(Set("tap.references", "approvals.restricted_approver", "catalog.reserved_names", "mongo.destination_database")) == v1610Order,
            fullIds.toString
        )
        // a failing scan does not fail the doctor run
        val failing = DoctorService.run("full", Set.empty, Map.empty, probes(throw new RuntimeException("mongo down")), slots, "1.62.0")
        assert(failing.checks.map(_.id) == fullIds)
    }

    test("tap.references: many listed taps give a bounded detail that still states how many") {
        val many = (1 to 500).toList.map(i => TapReferenceScan.Finding(TapReferenceScan.OutsideArea, "tap-number-" + i))
        val r = referencesCheck(probes(TapReferenceScan.Result(many, Nil))).run()
        assert(r.status == "error")
        assert(r.detail.length < 4000, "detail is " + r.detail.length + " chars")
        assert(r.detail.contains("500") && r.detail.contains("tap-number-1"), r.detail.take(300))
    }

    test("tap.references carries a counts-only detail naming no tap or key, for a caller that does not see the whole installation") {
        val r = referencesCheck(probes(TapReferenceScan.Result(sample.findings, List("t-flaky")))).run()
        assert(r.namelessDetail != null, r.toString)
        (sampleNames :+ "t-flaky").foreach(n => assert(!r.namelessDetail.contains(n), n + " in " + r.namelessDetail))
        assert(r.namelessDetail.contains("refused on their next save, test or run"), r.namelessDetail)
        val nameless = Report("full", Map.empty, Seq(r)).withoutNames
        assert(nameless.checks.head.detail == r.namelessDetail && nameless.checks.head.status == r.status)
    }

    // ================================================================ the report lines: once per tap and rule a UTC day

    private def withWarns[T](f: => T): (T, List[String]) = {
        val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[ch.qos.logback.classic.Logger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        rootLogger.addAppender(appender)
        try {
            val r = f
            (r, appender.list.asScala.toList.filter(_.getLevel == Level.WARN).map(_.getFormattedMessage))
        } finally rootLogger.detachAppender(appender)
    }

    test("a refusal is logged and audited every time, as denied (no once-a-day bound: the report lines became the refusal's rows)") {
        val admin = ResolvedKey(None, "root", Seq(Capability.FullAccess), isLegacyFullAccess = true)
        val n = "daily-" + System.nanoTime()
        val candidate = TapConfig(name = n, description = "d", targetPipeline = "p", catalog = "Sales", scriptPath = "uploads/x.py")
        val lookups = TapReferenceRules.Lookups(() => Nil, _ => None, () => "", () => Nil)
        def once(): List[String] =
            withWarns(TapAPIController.referenceRefusal(
                ScopeDenialFixtures.request(admin, "POST", "/api/v1/tap")._1,
                TapReferenceRules.Save,
                candidate,
                null,
                lookups
            ))._2
                .filter(_.contains(n))
        val savedToday = TapOwnerScopeReport.today
        try {
            TapOwnerScopeReport.today = () => 30000L
            assert(once().size == 1)
            assert(once().size == 1 && once().size == 1, "every refusal is logged, the same day too")
            val rows = audit.synchronized(audit.toList).filter(_.resourceName.contains(n))
            assert(rows.size == 3 && rows.forall(_.outcome == "denied"), rows.toString)
        } finally TapOwnerScopeReport.today = savedToday
    }

    // ================================================================ story: tap-script-store-writes-and-deletes-in-scope
    //
    // Names the implementation must provide:
    // {{{
    // object TapReferenceScan {
    //   /** A tap stored in a code repository whose stored path is not its own file
    //     * (<prefix><tap>.py for the current or a recorded earlier prefix). */
    //   val NotOwnScript = "notOwnScript"
    //   def scan(taps, resolveOwner, secretOwner,
    //            repoPathPrefix: () => String = () => "",
    //            repoEarlierPrefixes: () => Seq[String] = () => Nil): Result
    // }
    // object DoctorService.TapReferencesCheck { val Groups: Seq[(String, String)] }   // gains NotOwnScript
    // }}}

    private def scanRepo(taps: List[TapConfig], earlier: Seq[String] = Nil): TapReferenceScan.Result =
        TapReferenceScan.scan(taps, resolve, n => secretOwners.get(n), () => "datris-taps/", () => earlier)

    test("scan: a repository tap whose stored path is not its own file is listed under notOwnScript; one at its own path is not") {
        val r = scanRepo(
            List(
                repoTap("own", "datris-taps/own.py"),
                repoTap("own-respelled", "datris-taps//own-respelled.py"),
                repoTap("hand-placed", "datris-taps/lib/shared.py"),
                repoTap("copy-of-own", "datris-taps/own.py"),
                repoTap("old-prefix", "old-taps/old-prefix.py"),
                repoTap("pipeline-file", "datris-taps/pipelines/p/transformation.py")
            )
        )
        assert(names(r, TapReferenceScan.NotOwnScript) == List("hand-placed", "copy-of-own", "old-prefix", "pipeline-file"), r.toString)
        assert(r.unreadable.isEmpty, r.toString)
    }

    test("scan: a repository tap under a recorded earlier prefix is not listed under notOwnScript, exactly as one under the current prefix") {
        val taps = List(repoTap("old-prefix", "old-taps/old-prefix.py"), repoTap("own", "datris-taps/own.py"))
        assert(names(scanRepo(taps, Seq("old-taps/")), TapReferenceScan.NotOwnScript).isEmpty)
        assert(names(scanRepo(taps, Seq("old-taps")), TapReferenceScan.NotOwnScript).isEmpty, "recorded without its trailing separator")
        assert(names(scanRepo(taps), TapReferenceScan.NotOwnScript) == List("old-prefix"))
    }

    test("scan: the pipelines folder name with no separator after it is outside the area; a file named like it is not") {
        val r = scanRepo(List(repoTap("folder-ref", "datris-taps/pipelines"), repoTap("pipelines-x", "datris-taps/pipelines-x.py")))
        assert(names(r, TapReferenceScan.OutsideArea) == List("folder-ref"), r.toString)
    }

    test("scan: when the repository settings cannot be read, repository taps are listed as unreadable, never as nothing to report") {
        val r = TapReferenceScan.scan(
            List(repoTap("hand-placed", "datris-taps/lib/shared.py")),
            resolve,
            n => secretOwners.get(n),
            () => "datris-taps/",
            () => throw new IllegalStateException("mongo down")
        )
        assert(r.unreadable == List("hand-placed") || names(r, TapReferenceScan.NotOwnScript) == List("hand-placed"), r.toString)
        val r2 = TapReferenceScan.scan(
            List(repoTap("hand-placed", "datris-taps/lib/shared.py")),
            resolve,
            n => secretOwners.get(n),
            () => throw new IllegalStateException("mongo down"),
            () => Nil
        )
        assert(r2.unreadable == List("hand-placed"), r2.toString)
    }

    test("tap.references lists taps whose script file is not their own and says what changes: deleting leaves the file, the remedy is the earlier prefix") {
        assert(DoctorService.TapReferencesCheck.Groups.map(_._1).contains(TapReferenceScan.NotOwnScript))
        val in = TapReferenceScan.Result(List(TapReferenceScan.Finding(TapReferenceScan.NotOwnScript, "hand-placed-tap")), Nil)
        val r = referencesCheck(probes(in)).run()
        assert(r.status == "warn" && r.severity == "warn", r.toString)
        assert(r.detail.contains("hand-placed-tap"), r.detail)
        val label = DoctorService.TapReferencesCheck.Groups.find(_._1 == TapReferenceScan.NotOwnScript).get._2.toLowerCase
        assert(label.contains("delet") && label.contains("left"), "says a delete leaves the file in place: " + label)
        assert(label.contains("own"), label)
        assert(r.remediation.toLowerCase.contains("earlier"), "names recording the earlier prefix as a remedy: " + r.remediation)
        assert(!r.namelessDetail.contains("hand-placed-tap"), r.namelessDetail)
    }

    // With the code repository disabled the not-own group is judged against
    // the stored repository configuration (its prefix and earlier prefixes
    // survive a disable), never against an empty prefix; with no stored
    // configuration the group is skipped.
    //
    //   def scan(..., ownPrefixes: () => Option[Seq[String]] = null): Result   // given: what notOwnScript is judged against
    //   def storedOwnPrefixes(stored: Option[CodeRepoConfig]): Option[Seq[String]]

    private def scanDisabled(taps: List[TapConfig], stored: Option[ai.datris.model.CodeRepoConfig]): TapReferenceScan.Result =
        TapReferenceScan.scan(
            taps,
            resolve,
            n => secretOwners.get(n),
            () => "", // no enabled repository
            () => Nil,
            () => TapReferenceScan.storedOwnPrefixes(stored)
        )

    test("scan with the code repository disabled: the not-own group is judged against the stored configuration's prefixes") {
        val stored = ai.datris.model.CodeRepoConfig(
            repo = "o/r",
            enabled = false,
            pathPrefix = "datris-taps/",
            earlierPathPrefixes = new java.util.ArrayList[String](java.util.Arrays.asList("old-taps/"))
        )
        val taps = List(
            repoTap("own", "datris-taps/own.py"),
            repoTap("old-prefix", "old-taps/old-prefix.py"),
            repoTap("hand-placed", "datris-taps/lib/shared.py")
        )
        val r = scanDisabled(taps, Some(stored))
        assert(names(r, TapReferenceScan.NotOwnScript) == List("hand-placed"), r.toString)
        assert(r.unreadable.isEmpty, r.toString)
    }

    test("scan with no stored repository configuration skips the not-own group") {
        val taps = List(repoTap("own", "datris-taps/own.py"), repoTap("hand-placed", "datris-taps/lib/shared.py"))
        val r = scanDisabled(taps, None)
        assert(names(r, TapReferenceScan.NotOwnScript).isEmpty, r.toString)
        assert(r.unreadable.isEmpty, r.toString)
    }

    test("scan: a stored configuration that cannot be read lists repository taps as unreadable, never as nothing to report") {
        val r = TapReferenceScan.scan(
            List(repoTap("hand-placed", "datris-taps/lib/shared.py")),
            resolve,
            n => secretOwners.get(n),
            () => "",
            () => Nil,
            () => throw new IllegalStateException("mongo down")
        )
        assert(r.unreadable == List("hand-placed"), r.toString)
    }

    test("the stored prefixes are the configured prefix then the recorded earlier ones, whether or not the repository is enabled") {
        val stored = ai.datris.model.CodeRepoConfig(
            pathPrefix = "datris-taps/",
            enabled = false,
            earlierPathPrefixes = new java.util.ArrayList[String](java.util.Arrays.asList("old-taps/"))
        )
        assert(TapReferenceScan.storedOwnPrefixes(Some(stored)).contains(Seq("datris-taps/", "old-taps/")))
        assert(TapReferenceScan.storedOwnPrefixes(Some(stored.copy(enabled = true))).contains(Seq("datris-taps/", "old-taps/")))
        assert(TapReferenceScan.storedOwnPrefixes(None).isEmpty)
    }

    test("tap.references never errors with taps whose script file is not their own") {
        val many = (1 to 300).toList.map(i => TapReferenceScan.Finding(TapReferenceScan.NotOwnScript, "t" + i))
        for (in <- Seq(TapReferenceScan.Result(many, Nil), TapReferenceScan.Result(many.take(1), List("t-flaky")))) {
            val r = DoctorService.runOne(referencesCheck(probes(in)))
            assert(r.status == "warn" && r.severity != "error", r.toString)
        }
    }

    // ================================================================ story: tap-placeholder-name-and-small-gaps
    //
    // plans/stories/tap-placeholder-name-and-small-gaps.md:
    //  - Part A step 4 (A2 (a)): a new group "placeholderName" lists stored
    //    taps whose name starts with `__catalog__` that are not genuine
    //    placeholders; it is a warning (never an error) whose remedy is to
    //    recreate the tap under another name; the counts-only form is kept;
    //    a genuine placeholder is never listed.
    //  - Part C, C2 (a): the outsideArea group counts a recorded earlier path
    //    prefix as inside the area (the scan's existing
    //    `repoEarlierPrefixes`), so a tap under one is no longer listed.

    private val PlaceholderName = "placeholderName"

    test("scan: a real tap named __catalog__... is listed under placeholderName; a genuine placeholder never is") {
        val r = scan(
            List(
                tap("__catalog__x", "Sales", "session:ada", "tap-scripts/__catalog__x_1a2b3c4d.py"),
                tap("__catalog__sec", "Sales", "session:ada", null, "ada-weather"),
                tap(CatalogOps.Placeholder.name("Sales"), "Sales", "session:ada", null),
                tap("ordinary", "Sales", "session:ada", "tap-scripts/ordinary_1a2b3c4d.py")
            )
        )
        assert(names(r, PlaceholderName) == List("__catalog__x", "__catalog__sec"), r.toString)
    }

    test("tap.references: the placeholderName group is a warning (never an error), names the tap, and its remedy is another name") {
        assert(DoctorService.TapReferencesCheck.Groups.map(_._1).contains(PlaceholderName), DoctorService.TapReferencesCheck.Groups.map(_._1).toString)
        assert(!DoctorService.TapReferencesCheck.Refused.contains(PlaceholderName))
        val in = TapReferenceScan.Result(List(TapReferenceScan.Finding(PlaceholderName, "__catalog__x")), Nil)
        val r = DoctorService.runOne(referencesCheck(probes(in)))
        assert(r.status == "warn" && r.severity == "warn", r.toString)
        assert(r.detail.contains("__catalog__x"), r.detail)
        assert(!r.namelessDetail.contains("__catalog__x") && r.namelessDetail.contains("(1)"), "counts only: " + r.namelessDetail)
        assert(r.remediation.toLowerCase.contains("another name"), r.remediation)
    }

    test("scan: a repository tap under a recorded earlier prefix is not listed under outsideArea (was: listed)") {
        val taps = List(repoTap("repo-old-prefix", "old-taps/repo-old-prefix.py"), repoTap("repo-in", "datris-taps/repo-in.py"))
        for (earlier <- Seq("old-taps/", "old-taps")) {
            val r = scanRepo(taps, Seq(earlier))
            assert(names(r, TapReferenceScan.OutsideArea).isEmpty, "'" + earlier + "': " + r)
        }
    }

    test("scan, pin (passes today and after): under a recorded earlier prefix the pipelines folder, an empty segment and an unrecorded prefix stay outside") {
        val taps = List(
            repoTap("old-pipelines", "old-taps/pipelines/p/transformation.py"),
            repoTap("old-doubled", "old-taps//old-doubled.py"),
            repoTap("unrecorded", "elsewhere/unrecorded.py")
        )
        val r = scanRepo(taps, Seq("old-taps/"))
        assert(names(r, TapReferenceScan.OutsideArea) == List("old-pipelines", "old-doubled", "unrecorded"), r.toString)
    }
}
