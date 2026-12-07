package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.{ResolvedKey, User}
import ai.datris.util.{APIKeyValidator, DoctorService, TapOwnerScopeScan}
import ai.datris.util.DoctorService.{CheckResult, Report}
import ai.datris.util.InMemoryUserDb.grants
import org.scalatest.funsuite.AnyFunSuite

/** Story: plans/stories/tap-runs-hold-owner-scope-enforced.md, Acceptance
  * bullet 11 (`DoctorReportCallerSpec`): when `tap.owner_scope` becomes an
  * error, a caller that does not see the whole installation still gets
  * counts only (no tap, pipeline, user or key names), with the same status;
  * a caller that sees the whole installation gets the names. Uses only
  * existing seams. */
class DoctorReportCallerEnforcedSpec extends AnyFunSuite {

    private def session(u: User): ResolvedKey = APIKeyValidator.resolveFromSession(u)

    private val admin = session(User("ada", "h", User.RoleAdmin, null, null, null))
    private val restrictedEditor = session(User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit")))
    private val catalogKey = ScopeDenialFixtures.key("sales-agent", "pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "config:read")

    private val row: CheckResult = {
        val probes = new DoctorServiceSpecProbes(
            TapOwnerScopeScan.Result(
                List(
                    TapOwnerScopeScan.Finding(TapOwnerScopeScan.FeedOutsideOwner, "rita-finance", "finance-ledger", "session:rita"),
                    TapOwnerScopeScan.Finding(TapOwnerScopeScan.OwnerUnresolved, "orphan-tap", "sales-orders", "gone-agent")
                ),
                Nil
            )
        ) {
            override def governanceControls(): Map[String, Boolean] =
                Map("USE_USER_AUTH" -> true, "USE_API_KEYS" -> true, "USE_AUDIT_LOG" -> true, "USE_AGENT_POLICY" -> true)
        }
        DoctorService.checks(probes, DoctorService.Slots("", "", ""), "1.65.0", Map.empty).find(_.id == "tap.owner_scope").get.run()
    }
    private val report = Report("full", Map("server" -> "1.65.0"), Seq(row, CheckResult("other.check", "ok", "ok", "fine", "")))
    private val names = Seq("rita-finance", "finance-ledger", "session:rita", "orphan-tap", "sales-orders", "gone-agent")

    test("the row is an error once the feed and owner rules are enforced") {
        assert(row.status == "error", row.toString)
    }

    test("a caller that does not see the whole installation still gets counts only, with the error status") {
        for ((who, caller) <- Seq("restricted editor" -> restrictedEditor, "catalog key" -> catalogKey)) {
            val out = DoctorAPIController.forCaller(report, Some(caller))
            val json = out.toJson
            for (n <- names) assert(!json.contains(n), who + " must not see " + n + ": " + json)
            val r = out.checks.find(_.id == "tap.owner_scope").get
            assert(r.status == "error", who + ": " + r)
            assert(r.detail.contains("(1)") && r.detail.contains("2 tap(s)"), who + ": " + r.detail)
            assert(out.summary == report.summary, "same statuses")
        }
    }

    test("pin: an administrator sees the names") {
        val out = DoctorAPIController.forCaller(report, Some(admin))
        for (n <- names) assert(out.toJson.contains(n), n)
    }

    // ================================================================ plans/stories/tap-run-warned-rules-enforced.md

    // Story: the four tap-run rules `datris doctor` warned about in v1.65.0 are
    // enforced; their groups make `tap.owner_scope` an error. A caller that
    // does not see the whole installation still gets counts only (no tap,
    // pipeline, user or key names), with the same error status.

    private val warnedRow: CheckResult = {
        val probes = new DoctorServiceSpecProbes(
            TapOwnerScopeScan.Result(
                List(
                    TapOwnerScopeScan.Finding(TapOwnerScopeScan.FeedOutsideLoadChecked, "rag-into-finance", "finance-ledger", "rag-builder"),
                    TapOwnerScopeScan.Finding(
                        TapOwnerScopeScan.EditorUnresolved,
                        "edited-by-gone",
                        "sales-orders",
                        "session:ada",
                        "its last script editor 'gone-agent' no longer exists"
                    ),
                    TapOwnerScopeScan.Finding(
                        TapOwnerScopeScan.EditorSharedName,
                        "edited-by-shared",
                        "sales-orders",
                        "session:ada",
                        "its last script editor 'shared-name' is both a user and an API key, and the key cannot query data"
                    ),
                    TapOwnerScopeScan.Finding(
                        TapOwnerScopeScan.ReservedLabelKey,
                        "anon-owned",
                        "orders-in",
                        "anonymous",
                        "its owner 'anonymous' is also an API key label; that key cannot query data"
                    )
                ),
                Nil
            )
        ) {
            override def governanceControls(): Map[String, Boolean] =
                Map("USE_USER_AUTH" -> true, "USE_API_KEYS" -> true, "USE_AUDIT_LOG" -> true, "USE_AGENT_POLICY" -> true)
        }
        DoctorService.checks(probes, DoctorService.Slots("", "", ""), "1.66.0", Map.empty).find(_.id == "tap.owner_scope").get.run()
    }
    private val warnedReport = Report("full", Map("server" -> "1.66.0"), Seq(warnedRow, CheckResult("other.check", "ok", "ok", "fine", "")))
    private val warnedNames =
        Seq("rag-into-finance", "finance-ledger", "rag-builder", "edited-by-gone", "gone-agent", "edited-by-shared", "shared-name", "anon-owned", "orders-in")

    test("warned rules enforced: the row is an error for the four groups") {
        assert(warnedRow.status == "error", warnedRow.toString)
    }

    test("warned rules enforced: a caller that does not see the whole installation gets counts only, with the same error status") {
        for ((who, caller) <- Seq("restricted editor" -> restrictedEditor, "catalog key" -> catalogKey)) {
            val out = DoctorAPIController.forCaller(warnedReport, Some(caller))
            val json = out.toJson
            for (n <- warnedNames) assert(!json.contains(n), who + " must not see " + n + ": " + json)
            val r = out.checks.find(_.id == "tap.owner_scope").get
            assert(r.status == "error", who + ": " + r)
            assert(r.detail.contains("4 tap(s)"), who + ": " + r.detail)
            assert(out.summary == warnedReport.summary, "same statuses")
        }
    }

    test("pin (passes today and after): an administrator sees the names of the four groups") {
        val out = DoctorAPIController.forCaller(warnedReport, Some(admin))
        for (n <- warnedNames) assert(out.toJson.contains(n), n)
    }
}
