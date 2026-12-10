package ai.datris.policy

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import org.scalatest.funsuite.AnyFunSuite

/** Story: a per-pipeline or per-tap policy override applies on every route
  * that acts on it (plans/stories/pipeline-delete-policy-override-applies.md),
  * Step 3: the policy functions the gate calls.
  *
  *   - `decide(actionKey, Some(kind), Some(name))` looks up `<kind>:<name>`
  *     by the TARGET kind the gate passes, so `pipeline:X -> job:kill`
  *     applies to a kill of a run of X (Ruling 3).
  *   - `decideUnreadable(actionKey, kind)` (Ruling 1): the strictest of the
  *     instance-wide mode and every stored override of that kind that sets
  *     the action (each override read most-specific first, as `decide`
  *     reads it); no override of that kind setting it = the instance mode.
  *   - `strictestRecoveryMode(kind)` (Ruling 1, recovery): the strictest
  *     (`off` over `propose` over `autopilot`) of the instance recovery mode
  *     and every recovery override of that kind.
  *   - `inertOverrides` (Ruling 3): the stored override entries whose action
  *     no route of that target kind carries, as (overrideKey, actionKey).
  *
  * Names the implementation must match:
  *   def decideUnreadable(actionKey: String, kind: String): PolicyMode
  *   def strictestRecoveryMode(kind: String): String
  *   def inertOverrides: Seq[(String, String)]
  *
  * Fails at HEAD: the three members do not exist (compile error in this file
  * only). The `decide` and `fromJson` pins pass today and after. */
class AgentPolicyTargetKindSpec extends AnyFunSuite {

    import PolicyMode.{Approve, Auto, Deny}

    private def policy(json: String): AgentPolicy = AgentPolicy.fromJson(json) match {
        case Right(p) => p
        case Left(err) => fail("expected a valid policy: " + err)
    }

    // ------------------------------------------------------------ decide by target kind

    test("Ruling 3 (passes today and after): an override is looked up by the target kind the gate passes, not the action's first word") {
        val p = AgentPolicy(overrides =
            Map(
                "pipeline:orders" -> Map("job:kill" -> Deny, "document:upload" -> Approve, "protect:reveal" -> Deny)
            )
        )
        assert(p.decide("job:kill", Some("pipeline"), Some("orders")) == Deny)
        assert(p.decide("document:upload", Some("pipeline"), Some("orders")) == Approve)
        assert(p.decide("protect:reveal", Some("pipeline"), Some("orders")) == Deny)
        assert(p.decide("job:kill", Some("pipeline"), Some("other")) == Auto)
        // looked up by the action's first word, as the gate does at HEAD, it never matches
        assert(p.decide("job:kill", Some("job"), Some("orders")) == Auto)
    }

    // ------------------------------------------------------------ unreadable target

    test("Ruling 1: decideUnreadable takes the strictest override of that kind that sets the action") {
        val p = AgentPolicy(overrides =
            Map(
                "pipeline:a" -> Map("pipeline:delete" -> Approve),
                "pipeline:b" -> Map("pipeline:update" -> Deny),
                "tap:t" -> Map("pipeline:delete" -> Deny)
            )
        )
        // tap:t is another kind and pipeline:b sets another action
        assert(p.decideUnreadable("pipeline:delete", "pipeline") == Approve)
        val q = p.copy(overrides = p.overrides + ("pipeline:c" -> Map("pipeline:*" -> Deny)))
        assert(q.decideUnreadable("pipeline:delete", "pipeline") == Deny, "a resource wildcard sets the action")
    }

    test("Ruling 1: each override is read most-specific first, as decide reads it") {
        val p = AgentPolicy(overrides =
            Map(
                "pipeline:a" -> Map("pipeline:update" -> Deny, "pipeline:update:dest-types" -> Auto)
            )
        )
        assert(p.decideUnreadable("pipeline:update:dest-types", "pipeline") == Auto)
        assert(p.decideUnreadable("pipeline:update", "pipeline") == Deny)
        assert(p.decideUnreadable("pipeline:update:codegen-scripts", "pipeline") == Deny, "a sub-action inherits its parent within the override")
    }

    test("Ruling 1: the instance-wide mode is never loosened, and no override of that kind setting the action changes nothing") {
        val p = AgentPolicy(
            actions = Map("tap:update" -> Approve, "tap:run" -> Deny),
            overrides = Map("tap:t" -> Map("tap:update" -> Auto), "pipeline:p" -> Map("tap:run" -> Approve))
        )
        assert(p.decideUnreadable("tap:update", "tap") == Approve)
        assert(p.decideUnreadable("tap:run", "tap") == Deny)
        assert(p.decideUnreadable("tap:delete", "tap") == Auto)
        assert(AgentPolicy.Empty.decideUnreadable("pipeline:delete", "pipeline") == Auto)
        // other-kind actions through the target kind
        val k = AgentPolicy(overrides = Map("pipeline:x" -> Map("job:kill" -> Deny)))
        assert(k.decideUnreadable("job:kill", "pipeline") == Deny)
        assert(k.decideUnreadable("job:kill", "tap") == Auto)
    }

    test("Ruling 1, recovery: strictestRecoveryMode is the strictest of the instance mode and every recovery override of that kind") {
        val base = AgentPolicy(recovery = RecoverySettings(mode = RecoverySettings.Autopilot))
        assert(base.strictestRecoveryMode("pipeline") == RecoverySettings.Autopilot)
        val propose = base.copy(recoveryOverrides = Map("pipeline:a" -> RecoverySettings.Propose, "tap:t" -> RecoverySettings.Off))
        assert(propose.strictestRecoveryMode("pipeline") == RecoverySettings.Propose, "tap:t is another kind")
        assert(propose.strictestRecoveryMode("tap") == RecoverySettings.Off)
        val off = propose.copy(recoveryOverrides = propose.recoveryOverrides + ("pipeline:b" -> RecoverySettings.Off))
        assert(off.strictestRecoveryMode("pipeline") == RecoverySettings.Off)
        // an override never loosens the instance value
        val strict = AgentPolicy(
            recovery = RecoverySettings(mode = RecoverySettings.Propose),
            recoveryOverrides = Map("pipeline:a" -> RecoverySettings.Autopilot)
        )
        assert(strict.strictestRecoveryMode("pipeline") == RecoverySettings.Propose)
    }

    // ------------------------------------------------------------ inert entries

    test("Ruling 3: inertOverrides lists an entry whose action no route of its target kind carries") {
        val p = AgentPolicy(overrides =
            Map(
                "tap:x" -> Map("pipeline:delete" -> Deny, "tap:run" -> Approve),
                "pipeline:y" -> Map("job:kill" -> Deny, "secret:write" -> Deny, "document:upload" -> Approve, "protect:reveal" -> Deny),
                "pipeline:z" -> Map("pipeline:update:dest-types" -> Approve)
            )
        )
        assert(p.inertOverrides.toSet == Set("tap:x" -> "pipeline:delete", "pipeline:y" -> "secret:write"), p.inertOverrides.toString)
    }

    test("Ruling 3: a policy with no overrides, or only applicable ones, has no inert entries") {
        assert(AgentPolicy.Empty.inertOverrides.isEmpty)
        assert(AgentPolicy(actions = Map("pipeline:delete" -> Deny)).inertOverrides.isEmpty)
        assert(AgentPolicy(overrides = Map("pipeline:x" -> Map("job:kill" -> Deny))).inertOverrides.isEmpty)
        assert(AgentPolicy(overrides = Map("tap:t" -> Map("tap:run:enable-ordered" -> Approve, "tap:delete" -> Deny))).inertOverrides.isEmpty)
    }

    test("Ruling 3 (passes today and after): PUT /policy still accepts entries that can never apply") {
        val p = policy("""{"overrides":{"tap:x":{"pipeline:delete":"deny"},"pipeline:y":{"job:kill":"deny","secret:write":"deny"}}}""")
        assert(p.overrides("tap:x") == Map("pipeline:delete" -> Deny))
        assert(p.overrides("pipeline:y") == Map("job:kill" -> Deny, "secret:write" -> Deny))
    }
}
