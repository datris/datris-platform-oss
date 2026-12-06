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
}
