package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.audit.AuditActorInfo
import ai.datris.config.{CapabilityInterceptor, ChatAuthorityFixtures, ReplayScopeFixtures}
import ai.datris.model.{DatrisEnvironment, TenantContext, User}
import ai.datris.policy.{AgentPolicy, FakePendingActionCollection, PendingAction, PendingActionIO, PolicyIO}
import ai.datris.util.DoctorService._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

/** Story: a user limited to some catalogs cannot approve an agent key's
  * request (plans/stories/approval-restricted-approver-enforced.md), the
  * doctor row after enforcement (D3 as recommended: `ok`, informational).
  *
  * Acceptance: "the row is `ok` with restricted editors under log-only
  * (names in the detail, counts-only `namelessDetail`), `ok` with stored
  * approvals by restricted users, `warn` only when users cannot be read
  * under log-only, never `error`; same id, same position; a failing store
  * does not hold boot." Backward compat: "Doctor no longer reads (or
  * first-touches) the approval collection."
  *
  * The rows are built with DoctorServiceSpec's FakeProbes, overriding only
  * probes that stay (`users`, `capabilityLogOnly`, `governanceControls`), so
  * this file keeps compiling once `decidedApprovals`, `decidedApprovalsBy`
  * and `approvalRetentionHours` are deleted (story Step 4). Stored approvals
  * are put in the approval collection itself and the row is run with the
  * real `LiveProbes`, so "ok with stored approvals" and "does not read the
  * approval collection" are checked the same way before and after. */
class RestrictedApproverDoctorEnforcedSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val doctorSpec = new DoctorServiceSpec
    private val slots = Slots("oss/ai-primary", "oss/codegen", "oss/embedding")
    private val Id = "approvals.restricted_approver"

    private val olga: User = ReplayScopeFixtures.olga
    private val bob: User = ChatAuthorityFixtures.bob // restricted editor
    private val rita: User = ChatAuthorityFixtures.rita // restricted viewer
    private val unrestricted: List[User] =
        List(ChatAuthorityFixtures.root, ChatAuthorityFixtures.ed, ChatAuthorityFixtures.vic, ChatAuthorityFixtures.rootFlagged)

    private val on = Map("USE_USER_AUTH" -> true, "USE_API_KEYS" -> true, "USE_AUDIT_LOG" -> true, "USE_AGENT_POLICY" -> true)

    private def probes(people: => List[User], logOnly: Boolean, controls: Map[String, Boolean] = on) =
        new doctorSpec.FakeProbes(governance = controls) {
            override def users(): List[User] = people
            override def capabilityLogOnly(): Boolean = logOnly
        }

    private def checkOf(p: Probes): Check =
        DoctorService.checks(p, slots, "1.66.0", Map.empty).find(_.id == Id).getOrElse(fail("no " + Id + " check"))

    private def row(p: Probes): CheckResult = DoctorService.runOne(checkOf(p))

    private def noNextRelease(r: CheckResult): Unit = {
        val text = (String.valueOf(r.detail) + " " + String.valueOf(r.remediation) + " " + String.valueOf(r.namelessDetail)).toLowerCase
        assert(!text.contains("next release"), "the row no longer announces the next release: " + r)
    }

    // ================================================================ log-only with restricted editors: ok

    test("D3: under log-only with a restricted editor the row is ok, names the editor in the detail and gives a counts-only namelessDetail") {
        val r = row(probes(unrestricted ++ List(bob, olga, rita), logOnly = true))
        assert(r.status == "ok" && r.severity == "ok", r.toString)
        assert(r.detail.contains("bob") && r.detail.contains("olga"), "names the editors limited to specific catalogs: " + r.detail)
        assert(!r.detail.contains("rita"), "a restricted viewer cannot reach approve: " + r.detail)
        assert(r.namelessDetail != null, "a caller that does not see the whole installation gets counts only: " + r)
        for (n <- Seq("bob", "olga", "rita")) assert(!r.namelessDetail.contains(n), n + " in " + r.namelessDetail)
        assert(r.namelessDetail.contains("2"), "states how many editors: " + r.namelessDetail)
        val shown = Report("full", Map.empty, Seq(r)).withoutNames.checks.head
        assert(shown.detail == r.namelessDetail && shown.status == "ok", shown.toString)
        noNextRelease(r)
    }

    test("D3: an install whose only restricted-approver finding was log-only editors no longer warns, in the quick and full reports and at startup") {
        val p = probes(unrestricted :+ bob, logOnly = true)
        for (mode <- Seq("quick", "full")) {
            val got = DoctorService.run(mode, Set.empty, Map.empty, p, slots, "1.66.0").checks.find(_.id == Id)
            assert(got.exists(_.status == "ok"), mode + ": " + got)
        }
        assert(DoctorService.runStartup(p, slots, "1.66.0").find(_.id == Id).exists(_.status == "ok"))
    }

    // ================================================================ users unreadable

    test("passes today and after: under log-only, users that cannot be read warn with the reason and a fix, and the check itself never throws") {
        val r = row(probes(throw new RuntimeException("user store down"), logOnly = true))
        assert(r.status == "warn" && r.severity == "warn", r.toString)
        assert(r.detail.contains("could not") && r.detail.contains("user store down"), r.detail)
        assert(r.remediation.nonEmpty, r.toString)
        assert(checkOf(probes(throw new RuntimeException("user store down"), logOnly = true)).run().status == "warn")
    }

    test("D3 (warn only under log-only): in enforce mode the row does not warn when the users cannot be read") {
        val r = row(probes(throw new RuntimeException("user store down"), logOnly = false))
        assert(r.status == "ok", "enforce mode: a restricted user cannot reach approve, so the row has nothing to warn about: " + r)
    }

    test("passes today and after: with the agent policy, API keys or user sign-in off the row is ok") {
        for (off <- Seq("USE_AGENT_POLICY", "USE_API_KEYS", "USE_USER_AUTH")) {
            val r = row(probes(unrestricted :+ bob, logOnly = true, controls = on + (off -> false)))
            assert(r.status == "ok", off + " off: " + r)
        }
    }

    // ================================================================ never error, same id and position, startup

    test("passes today and after: the row is never an error") {
        val cases: Seq[Probes] = Seq(
            new doctorSpec.FakeProbes(),
            probes(unrestricted :+ bob, logOnly = true),
            probes(unrestricted :+ bob, logOnly = false),
            probes(throw new RuntimeException("down"), logOnly = true),
            probes(throw new RuntimeException("down"), logOnly = false)
        )
        for (p <- cases) {
            val r = row(p)
            assert(r.status != "error" && r.severity != "error", r.toString)
        }
    }

    test("passes today and after: same id, once, right after keys.inert_scopes, startup-safe, no opt-in group; a failing store does not hold boot") {
        val p = probes(unrestricted :+ bob, logOnly = true)
        assert(checkOf(p).startupSafe && checkOf(p).optInGroup.isEmpty)
        val fullIds = DoctorService.run("full", Set.empty, Map.empty, p, slots, "1.66.0").checks.map(_.id)
        assert(fullIds.count(_ == Id) == 1, fullIds.toString)
        assert(fullIds.indexOf(Id) == fullIds.indexOf("keys.inert_scopes") + 1, fullIds.toString)
        val down = DoctorService.runStartup(probes(throw new RuntimeException("mongo down"), logOnly = true), slots, "1.66.0")
        assert(down.find(_.id == Id).exists(r => r.status != "error"), down.toString)
    }

    // ================================================================ stored approvals: ok, and not read

    private var saved: DatrisEnvironment = _
    private var fake: FakePendingActionCollection = _
    private var savedEnforce: Option[Boolean] = None

    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        savedEnforce = CapabilityInterceptor.enforceOverride
    }

    override def afterEach(): Unit = {
        PendingActionIO.dbOverride = null
        UserStore.dbOverride = null
        PolicyIO.currentOverride = null
        CapabilityInterceptor.enforceOverride = savedEnforce
        GlobalStateFixture.installEnv(saved)
        TenantContext.clear()
    }

    private def decided(id: String, actor: AuditActorInfo, by: String, state: String): PendingAction = {
        val now = java.time.Instant.now()
        PendingAction(
            id = id,
            action = "pipeline:delete",
            resourceType = Some("pipeline"),
            resourceName = Some("sales_orders"),
            resourceVersion = None,
            actor = actor,
            reason = Some("cleanup"),
            agentSession = None,
            method = "DELETE",
            path = "/api/v1/pipeline",
            query = Some("pipeline=sales_orders"),
            contentType = None,
            body = None,
            bodyHash = "h-" + id,
            createdAt = now.minusSeconds(600),
            expiresAt = now.plusSeconds(3000),
            state = state,
            decidedBy = Some(by),
            decidedAt = Some(now.minusSeconds(300))
        )
    }

    /** The live probes over an install with the controls on, `people` in the
      * user store, and approvals decided by olga for agent keys stored in
      * the approval collection. */
    private def liveRow(people: List[User], logOnly: Boolean): CheckResult = {
        val env = InMemoryUserDb.env(useAuditLog = true).copy(
            useApiKeys = true,
            useUserAuth = true,
            useAgentPolicy = true,
            pendingActionTableName = "test-pending-action"
        )
        GlobalStateFixture.installEnv(env)
        val db = new InMemoryUserDb
        people.foreach(db.put)
        UserStore.dbOverride = db
        PolicyIO.currentOverride = AgentPolicy()
        CapabilityInterceptor.enforceOverride = Some(!logOnly)
        fake = new FakePendingActionCollection
        PendingActionIO.dbOverride = new MongoDBUtil(fake.database)
        val ops = ReplayScopeFixtures.keyActor(ReplayScopeFixtures.opsAgent)
        val sales = ReplayScopeFixtures.keyActor(ReplayScopeFixtures.salesDeleter)
        PendingActionIO.insert(decided("pa_live_1", ops, "olga", PendingAction.Executed))
        PendingActionIO.insert(decided("pa_live_2", sales, "olga", PendingAction.Failed))
        fake.clearRecords()
        TenantContext.clear()
        DoctorService.runOne(DoctorService.checks(LiveProbes, slots, "1.66.0", Map.empty).find(_.id == Id).get)
    }

    test("D3: stored approvals of agent requests decided by a user limited to specific catalogs leave the row ok") {
        val r = liveRow(unrestricted :+ olga, logOnly = false)
        assert(r.status == "ok" && r.severity == "ok", r.toString)
        noNextRelease(r)
    }

    test("Backward compat: doctor no longer reads the approval collection, in enforce mode or under log-only") {
        liveRow(unrestricted :+ olga, logOnly = false)
        assert(fake.filters.isEmpty, "the row read the approval collection: " + fake.filters)
        val logOnly = liveRow(unrestricted ++ List(olga, bob), logOnly = true)
        assert(fake.filters.isEmpty, "the row read the approval collection under log-only: " + fake.filters)
        assert(logOnly.status == "ok" && logOnly.detail.contains("bob"), logOnly.toString)
    }
}
