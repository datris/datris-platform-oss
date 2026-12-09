package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.policy.{AgentPolicy, PolicyIO, PolicyMode}
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.DoctorService._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

/** Story: a per-pipeline or per-tap policy override applies on every route
  * that acts on it (plans/stories/pipeline-delete-policy-override-applies.md),
  * Acceptance "Doctor": `policy.inert_overrides` warns for
  * `tap:X -> pipeline:delete`, naming the entry; ok for `pipeline:X -> job:kill`
  * and for a policy with no overrides. (`PUT /policy` still accepting both is
  * pinned in AgentPolicyTargetKindSpec.)
  *
  * The row reads the stored policy through `PolicyIO.current` (set here with
  * `PolicyIO.currentOverride`), either directly or through a Probes method
  * whose default, and DoctorServiceSpec.FakeProbes, read `PolicyIO.current`.
  * Rows are built with DoctorServiceSpec's FakeProbes, every governance
  * control on.
  *
  * Name the implementation must match: the check id `policy.inert_overrides`
  * in `DoctorService.checks(...)`.
  *
  * Fails at HEAD: there is no `policy.inert_overrides` check. */
class PolicyInertOverridesDoctorSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val doctorSpec = new DoctorServiceSpec
    private val slots = Slots("oss/ai-primary", "oss/codegen", "oss/embedding")
    private val Id = "policy.inert_overrides"

    private val on = Map("USE_USER_AUTH" -> true, "USE_API_KEYS" -> true, "USE_AUDIT_LOG" -> true, "USE_AGENT_POLICY" -> true)

    override def afterEach(): Unit =
        try PolicyIO.currentOverride = null
        finally super.afterEach()

    private def row(p: AgentPolicy): CheckResult = {
        PolicyIO.currentOverride = p
        val probes = new doctorSpec.FakeProbes(governance = on)
        val check = DoctorService.checks(probes, slots, "1.66.0", Map.empty).find(_.id == Id).getOrElse(fail("no " + Id + " check"))
        DoctorService.runOne(check)
    }

    test("Doctor: warns for tap:X -> pipeline:delete, naming the entry") {
        val r = row(AgentPolicy(overrides = Map("tap:inert_tap" -> Map("pipeline:delete" -> PolicyMode.Deny))))
        assert(r.status == "warn" && r.severity == "warn", r.toString)
        assert(r.detail.contains("tap:inert_tap") && r.detail.contains("pipeline:delete"), "names the entry: " + r.detail)
        assert(r.remediation != null && r.remediation.trim.nonEmpty, "says what to do: " + r)
    }

    test("Doctor: ok for pipeline:X -> job:kill (applies to a kill of a run of X)") {
        val r = row(AgentPolicy(overrides = Map("pipeline:orders" -> Map("job:kill" -> PolicyMode.Deny))))
        assert(r.status == "ok", r.toString)
    }

    test("Doctor: ok for a policy with no overrides") {
        assert(row(AgentPolicy.Empty).status == "ok")
        assert(row(AgentPolicy(actions = Map("pipeline:delete" -> PolicyMode.Approve))).status == "ok")
    }

    test("Doctor: names only the inert entries when applicable ones sit beside them") {
        val r = row(AgentPolicy(overrides =
            Map(
                "tap:inert_tap" -> Map("pipeline:delete" -> PolicyMode.Deny, "tap:run" -> PolicyMode.Approve),
                "pipeline:orders" -> Map("job:kill" -> PolicyMode.Deny)
            )
        ))
        assert(r.status == "warn", r.toString)
        assert(r.detail.contains("tap:inert_tap") && r.detail.contains("pipeline:delete"), r.detail)
        assert(!r.detail.contains("job:kill"), "an applicable entry is not reported: " + r.detail)
    }
}
