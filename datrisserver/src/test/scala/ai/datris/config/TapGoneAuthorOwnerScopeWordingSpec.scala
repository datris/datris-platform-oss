package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.{CapabilityCheck, CapabilityDeniedException, ScopeDenialFixtures, TapRunTokens}
import ai.datris.model.{Capability, ResolvedKey}
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.TapRunner
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.web.servlet.HandlerMapping

/** plans/stories/tap-small-leftovers-v1-66.md, Part C, review follow-up 4: on
  * a gone-held run, a read refused only by the owner's own scope on a
  * capability other than pipeline or tap read names the tap's owner and the
  * capability whose scope refused it, also when the owner is NOT limited to
  * catalogs or to what it created ("the tap's owner's search:vector access
  * does not cover this collection"), built from the recorded failed check.
  * Runs not held by the gone-author rule keep their wording. */
class TapGoneAuthorOwnerScopeWordingSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var savedEnforce: Option[Boolean] = None

    override def beforeEach(): Unit = {
        ai.datris.audit.AuditLog.sinkOverride = (_: ai.datris.audit.AuditEntry) => ()
        GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv())
        savedEnforce = CapabilityInterceptor.enforceOverride
        CapabilityInterceptor.enforceOverride = Some(true)
    }

    override def afterEach(): Unit = CapabilityInterceptor.enforceOverride = savedEnforce

    private def owner(caps: String*): ResolvedKey = ResolvedKey(None, "vec-plain", Capability.parseList(caps), isLegacyFullAccess = false)

    /** Not limited to catalogs or to what it created: only its collection scope narrows. */
    private val plainOwner = owner("pipeline:read", "tap:read", "search:vector:collection=a")
    private val limitedOwner = owner("pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "search:vector:collection=a", "query:*", "metadata:read")

    private def held(o: ResolvedKey, gone: Boolean): TapRunTokens.HeldTo = {
        val kinds = Map(o.label -> TapRunner.OwnerKind, TapRunTokens.NoReadsLabel -> TapRunner.GoneEditorKind)
        if (gone) TapRunTokens.HeldTo(reads = Seq(o), limits = Seq(TapRunTokens.NoReads), kinds = kinds)
        else TapRunTokens.HeldTo(reads = Seq(o), kinds = kinds)
    }

    private val SearchPath = "/api/v1/search/vector"

    private def callback(token: String): (HttpServletRequest, ReplayScopeFixtures.Resp) = {
        val (r, attrs) = ChatAuthorityFixtures.request("POST", SearchPath, "x-api-key" -> token)
        attrs.put(TenantInterceptor.ResolvedKeyAttr, TapRunTokens.resolve(token).getOrElse(fail("the token does not resolve")))
        attrs.put(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, SearchPath)
        (r, new ReplayScopeFixtures.Resp)
    }

    private def searchRefused(token: String): Unit = {
        val (r, resp) = callback(token)
        intercept[CapabilityDeniedException](CapabilityCheck.assertCollectionScope(r, "search", "vector", Seq(Some("b"))))
        resp.status = 403
        TenantInterceptor.noteTapCallbackAnswer(r, resp.response)
    }

    private def whyOf(h: TapRunTokens.HeldTo): (String, Boolean) = {
        val token = TapRunTokens.issue("owner-scope-wording-spec", None, 60, h)
        try {
            searchRefused(token)
            val (_, rs, _, gone) = TapRunTokens.revokeWithReadFlags(token)
            assert(rs.size == 1, rs.toString)
            (rs.head.why, gone)
        } finally TapRunTokens.revoke(token)
    }

    private val Expected = "the tap's owner's search:vector access does not cover this collection"

    test("an owner NOT limited to catalogs: the reason names the owner and its search:vector collection scope") {
        val (why, flagged) = whyOf(held(plainOwner, gone = true))
        assert(why == Expected, why)
        assert(!why.contains("identities behind the run") && !why.contains("limited to catalogs"), why)
        assert(!why.contains(TapRunner.GoneEditorKind) && why != TapRunTokens.GoneAuthorWhy, why)
        assert(!flagged, "flagged as a gone-author read")
    }

    test("an owner also limited to catalogs gets the same collection wording (still naming the tap's owner)") {
        val (why, flagged) = whyOf(held(limitedOwner, gone = true))
        assert(why == Expected, why)
        assert(!flagged)
    }

    test("passes today and after: a run not held by the gone-author rule keeps its wording") {
        assert(whyOf(held(plainOwner, gone = false))._1 == "outside what the identities behind the run may read (limited to catalogs or to what it created)")
        assert(whyOf(held(limitedOwner, gone = false))._1 == "outside what the tap's owner may read (limited to catalogs or to what it created)")
    }

    test("the wording is built from the recorded check and the held identity, never from the request") {
        val h = held(plainOwner, gone = true)
        assert(TapRunTokens.ownScopeWhy(h, Seq("search" -> "vector")).contains(Expected))
        assert(TapRunTokens.ownScopeWhy(h, Seq("query" -> "postgres")).isEmpty, "no held scope explains a check the owner holds unscoped or not at all")
    }
}
