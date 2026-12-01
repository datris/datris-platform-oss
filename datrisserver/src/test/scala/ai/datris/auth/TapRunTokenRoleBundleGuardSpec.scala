package ai.datris.auth

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.User
import ai.datris.util.APIKeyValidator
import org.scalatest.funsuite.AnyFunSuite

/** Story: plans/stories/tap-runs-hold-owner-scope-enforced.md, decision
  * E4 (a), the guard the story asks for: unrestricted roles keep today's
  * bundle literally, so a query kind added to the vocabulary must also be
  * added to the editor and viewer role bundles. Uses only existing symbols;
  * passes today and fails the day the two drift apart. */
class TapRunTokenRoleBundleGuardSpec extends AnyFunSuite {

    private val reads: Seq[(String, String)] = {
        val vocab = CapabilityScopes.Vocabulary.toMap
        TapRunTokens.Capabilities.flatMap(c => if (c.action == "*") vocab(c.resource).map(c.resource -> _) else Seq(c.resource -> c.action))
    }

    test("every query kind in CapabilityScopes.Vocabulary is in the editor and viewer role bundles, unscoped") {
        val kinds = CapabilityScopes.Vocabulary.toMap.apply("query")
        assert(kinds.nonEmpty)
        for (role <- Seq(User.RoleEditor, User.RoleViewer); k <- kinds) {
            val bundle = APIKeyValidator.roleToCapabilities(role)
            assert(bundle.exists(c => c.scope.isEmpty && c.matchesResourceAction("query", k)), role + " lacks query:" + k)
        }
    }

    test("the editor and viewer role bundles hold every read the run token carries, unscoped (so they never narrow a tap's reads)") {
        for (role <- Seq(User.RoleEditor, User.RoleViewer)) {
            val rk = APIKeyValidator.resolveFromSession(User("u-" + role, "h", role, null, null, null))
            for ((r, a) <- reads) assert(CallerVisibility.holdsUnscoped(rk, r, a), role + " lacks " + r + ":" + a)
            assert(!ai.datris.util.TapOwnerScopeScan.narrowsReads(rk), role)
        }
    }
}
