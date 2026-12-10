package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.{CapabilityCheck, CapabilityDeniedException, TapRunTokens}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.{Capability, ResolvedKey, User}
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{APIKeyValidator, TapRunner}
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.web.servlet.HandlerMapping

/** Story plans/stories/tap-small-leftovers-v1-66.md, Part C (owner ruling
  * 2026-12-08: decisions as recommended): on a run held by the
  * gone-script-author rule (`TapRunTokens.NoReads` among its limits), a read
  * refused ONLY by a scope check of the owner's own on a capability other
  * than `pipeline:read` / `tap:read` (here `search:vector:collection=a`,
  * searching collection `b`) is described with the ordinary scope reason
  * and is not a gone-author refusal. Everything else stays as v1.66.0: a
  * pipeline or tap read (Decision 7), a refused install-wide request, a
  * refused read with no recorded check. `byLimit` keeps its meaning; no
  * token, capability or access decision changes.
  *
  * Driven through the real request path, as the callback is answered: the
  * controller's check (`CapabilityCheck.assertCollectionScope` into
  * `assertScope`, which the story has record the failed (resource, action)
  * on the request for a tap token), the route gate
  * (`CapabilityInterceptor.preHandle`) where a read is refused there, then
  * `TenantInterceptor.noteTapCallbackAnswer` (which the story has pass the
  * recorded checks to `TapRunTokens.noteAnswer`). The spec does not name the
  * request attribute or noteAnswer's new parameter.
  *
  * Seams read by reflection (do not exist at 0677ec8b):
  * {{{
  * final case class TapRunTokens.Refusal(..., byGoneAuthor: Boolean = false)
  * case class TapRunTokens.TapRunToken { @volatile private[auth] var goneAuthorRefusedRead: Boolean } // set before the 20-refusal cap
  * }}}
  * Tests marked "passes today and after" pin behaviour this story must not
  * change. */
class TapGoneAuthorScopeRefusalSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var savedEnforce: Option[Boolean] = None

    override def beforeEach(): Unit = {
        ai.datris.audit.AuditLog.sinkOverride = (_: ai.datris.audit.AuditEntry) => ()
        GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv())
        savedEnforce = CapabilityInterceptor.enforceOverride
        CapabilityInterceptor.enforceOverride = Some(true)
    }

    override def afterEach(): Unit = CapabilityInterceptor.enforceOverride = savedEnforce

    // ---------------------------------------------------------------- who the run is held to

    /** The owner: limited to catalog Sales, searches vector collection `a` only, holds every query kind. */
    private val vecOwner: ResolvedKey = ResolvedKey(
        None,
        "vec-owner",
        Capability.parseList(Seq("pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "search:vector:collection=a", "query:*", "metadata:read")),
        isLegacyFullAccess = false
    )

    private val kinds = Map(vecOwner.label -> TapRunner.OwnerKind, TapRunTokens.NoReadsLabel -> TapRunner.GoneEditorKind)
    private val goneHeld = TapRunTokens.HeldTo(reads = Seq(vecOwner), limits = Seq(TapRunTokens.NoReads), kinds = kinds)
    private val liveHeld = TapRunTokens.HeldTo(reads = Seq(vecOwner), kinds = kinds)

    // ---------------------------------------------------------------- one callback request

    private val SearchPath = "/api/v1/search/vector"

    /** A callback request presenting `token` and resolved to its identity. */
    private def callback(token: String, method: String, path: String): (HttpServletRequest, ReplayScopeFixtures.Resp) = {
        val (r, attrs) = ChatAuthorityFixtures.request(method, path, "x-api-key" -> token)
        attrs.put(TenantInterceptor.ResolvedKeyAttr, TapRunTokens.resolve(token).getOrElse(fail("the token does not resolve")))
        attrs.put(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, path)
        (r, new ReplayScopeFixtures.Resp)
    }

    /** A vector search of `collection` refused by the controller's collection check, answered 403. */
    private def searchRefused(token: String, collection: String = "b", path: String = SearchPath): Unit = {
        val (r, resp) = callback(token, "POST", path)
        intercept[CapabilityDeniedException](CapabilityCheck.assertCollectionScope(r, "search", "vector", Seq(Some(collection))))
        resp.status = 403
        TenantInterceptor.noteTapCallbackAnswer(r, resp.response)
    }

    /** A request refused by the route gate (`CapabilityInterceptor`), as the dispatcher answers it. */
    private def gateRefused(token: String, method: String, path: String): Unit = {
        val (r, resp) = callback(token, method, path)
        val passed = new CapabilityInterceptor().preHandle(r, resp.response, ReplayScopeFixtures.handler)
        assert(!passed && resp.status == 403, method + " " + path + " was not refused at the gate: " + resp.status + " " + resp.body)
        TenantInterceptor.noteTapCallbackAnswer(r, resp.response)
    }

    /** A 403 answered to a read with no check recorded on the request (a refusal site other than assertScope). */
    private def refusedWithoutCheck(token: String, method: String, path: String): Unit = {
        val (r, resp) = callback(token, method, path)
        resp.status = 403
        TenantInterceptor.noteTapCallbackAnswer(r, resp.response)
    }

    private def byGoneAuthor(r: TapRunTokens.Refusal): Boolean =
        scala.util.Try(r.getClass.getMethod("byGoneAuthor")).map(_.invoke(r).asInstanceOf[Boolean]).getOrElse(
            fail("seam missing: TapRunTokens.Refusal.byGoneAuthor")
        )

    private def tokenFlag(token: String): Boolean = {
        val t = TapRunTokens.lookup(token).getOrElse(fail("the token is not live"))
        scala.util.Try(t.getClass.getMethod("goneAuthorRefusedRead")).map(_.invoke(t).asInstanceOf[Boolean]).getOrElse(
            fail("seam missing: TapRunTokens.TapRunToken.goneAuthorRefusedRead")
        )
    }

    private def withToken[T](held: TapRunTokens.HeldTo)(body: String => T): T = {
        val token = TapRunTokens.issue("scope-refusal-spec", None, 60, held)
        try body(token)
        finally TapRunTokens.revoke(token)
    }

    private def refusals(token: String): List[TapRunTokens.Refusal] = {
        val (_, rs, _) = TapRunTokens.revokeWithLimitRead(token)
        rs
    }

    // ================================================================ C1: a read refused by the owner's own scope

    test("C1: a vector search refused by the owner's collection scope is described by that scope, not as a gone-author refusal") {
        withToken(goneHeld) { token =>
            searchRefused(token)
            val rs = refusals(token)
            assert(rs.size == 1, rs.toString)
            val why = rs.head.why
            assert(why != TapRunTokens.GoneAuthorWhy, "described as the gone author: " + rs.head.line)
            assert(!why.contains("no longer exists"), rs.head.line)
            assert(why.contains("the tap's owner"), "the owner's limit is not named: " + rs.head.line)
            assert(!why.contains(TapRunner.GoneEditorKind), "the NoReads identity is named among the kinds: " + rs.head.line)
        }
    }

    test("C1: that refusal is not byGoneAuthor, and the token's goneAuthorRefusedRead flag stays false") {
        withToken(goneHeld) { token =>
            searchRefused(token)
            assert(!tokenFlag(token), "the token flags a gone-author read")
            val rs = refusals(token)
            assert(rs.size == 1 && !byGoneAuthor(rs.head), rs.toString)
        }
    }

    test("passes today and after: byLimit keeps its meaning (a scope-refused read no identity lacks the capability for is byLimit)") {
        withToken(goneHeld) { token =>
            searchRefused(token)
            val rs = refusals(token)
            assert(rs.size == 1 && rs.head.byLimit, rs.toString)
            assert(rs.head.route == SearchPath && rs.head.status == 403, rs.head.toString)
        }
    }

    // ================================================================ C2: the same run also reads a pipeline

    test("C2: a scope-refused search and a refused pipeline read on the same run: the pipeline read is byGoneAuthor and flags the token") {
        withToken(goneHeld) { token =>
            searchRefused(token)
            gateRefused(token, "GET", "/api/v1/pipelines")
            assert(tokenFlag(token), "the refused pipeline read does not flag the run")
            val rs = refusals(token)
            val (search, pipe) = (rs.find(_.route == SearchPath).get, rs.find(_.route == "/api/v1/pipelines").get)
            assert(byGoneAuthor(pipe) && !byGoneAuthor(search), rs.toString)
        }
    }

    test("passes today and after: that refused pipeline read is still described as the gone author") {
        withToken(goneHeld) { token =>
            searchRefused(token)
            gateRefused(token, "GET", "/api/v1/pipelines")
            val pipe = refusals(token).find(_.route == "/api/v1/pipelines").getOrElse(fail("not recorded"))
            assert(pipe.why == TapRunTokens.GoneAuthorWhy && pipe.byLimit, pipe.line)
        }
    }

    // ================================================================ C3: past the 20 kept refusals

    test("C3: 25 scope-refused searches on distinct routes fill the 20 kept, then one refused pipeline read: the flag is set (past the cap)") {
        withToken(goneHeld) { token =>
            // identical refusals are kept once (noteAnswer), so distinct routes fill the kept list
            for (i <- 1 to 25) searchRefused(token, path = SearchPath + "/" + i)
            assert(!tokenFlag(token), "scope-refused searches alone flag the run")
            gateRefused(token, "GET", "/api/v1/pipelines")
            assert(tokenFlag(token), "the gone-author read past the cap is not seen")
            val rs = refusals(token)
            assert(rs.size == TapRunTokens.MaxRefusals, "the kept list is not full: " + rs.size)
            assert(!rs.exists(_.route == "/api/v1/pipelines"), "the pipeline refusal was kept, so it was not past the cap: " + rs)
            assert(rs.forall(r => !byGoneAuthor(r)), "a kept refusal is byGoneAuthor: " + rs)
        }
    }

    test("passes today and after: 25 scope-refused searches then a refused pipeline read: revokeWithLimitRead still answers true past the cap") {
        withToken(goneHeld) { token =>
            for (_ <- 1 to 25) searchRefused(token)
            gateRefused(token, "GET", "/api/v1/pipelines")
            val (_, rs, flagged) = TapRunTokens.revokeWithLimitRead(token)
            assert(rs.size <= TapRunTokens.MaxRefusals, rs.size.toString)
            assert(flagged, "the read past the cap is not seen")
        }
    }

    // ================================================================ C4: no recorded check, or install-wide: v1.66.0

    test("C4: a refused install-wide request (raw SQL) on a gone-held run is byGoneAuthor and flags the token") {
        withToken(goneHeld) { token =>
            gateRefused(token, "POST", "/api/v1/query/postgres")
            assert(tokenFlag(token))
            val rs = refusals(token)
            assert(rs.size == 1 && byGoneAuthor(rs.head), rs.toString)
        }
    }

    test("C4: a refused search with no check recorded on the request is byGoneAuthor and flags the token") {
        withToken(goneHeld) { token =>
            refusedWithoutCheck(token, "POST", SearchPath)
            assert(tokenFlag(token))
            val rs = refusals(token)
            assert(rs.size == 1 && byGoneAuthor(rs.head), rs.toString)
        }
    }

    test("passes today and after: a refused install-wide request and a refused read with no recorded check are described as the gone author") {
        withToken(goneHeld) { token =>
            gateRefused(token, "POST", "/api/v1/query/postgres")
            refusedWithoutCheck(token, "POST", SearchPath)
            val rs = refusals(token)
            assert(rs.size == 2 && rs.forall(_.why == TapRunTokens.GoneAuthorWhy) && rs.forall(_.byLimit), rs.map(_.line).toString)
        }
    }

    // ================================================================ Decision 7: a recorded pipeline or tap read check stays gone-author

    private def recordedChecksRefused(token: String, checks: Seq[(String, String, Map[String, String])]): Unit = {
        val (r, resp) = callback(token, "POST", SearchPath)
        for ((res, act, ctx) <- checks) intercept[CapabilityDeniedException](CapabilityCheck.assertScope(r, res, act, ctx))
        resp.status = 403
        TenantInterceptor.noteTapCallbackAnswer(r, resp.response)
    }

    test("Decision 7: a request whose recorded failed check is pipeline:read, or that also failed one, is a gone-author refusal") {
        val pipelineCheck = ("pipeline", "read", Map("catalog" -> "Finance", "owner" -> "session:ada"))
        val searchCheck = ("search", "vector", Map("collection" -> "b"))
        for (checks <- Seq(Seq(pipelineCheck), Seq(searchCheck, pipelineCheck), Seq(("tap", "read", Map("catalog" -> "Sales", "owner" -> "x"))))) {
            withToken(goneHeld) { token =>
                recordedChecksRefused(token, checks)
                assert(tokenFlag(token), checks.toString)
                val rs = refusals(token)
                assert(rs.size == 1 && byGoneAuthor(rs.head) && rs.head.why == TapRunTokens.GoneAuthorWhy, checks + ": " + rs)
            }
        }
    }

    // ================================================================ pins: other runs and the token itself

    test("passes today and after: a run NOT held by the gone-author rule keeps its scope-refusal wording") {
        withToken(liveHeld) { token =>
            searchRefused(token)
            val rs = refusals(token)
            assert(rs.size == 1, rs.toString)
            assert(rs.head.why == "outside what the tap's owner may read (limited to catalogs or to what it created)", rs.head.line)
            assert(rs.head.byLimit)
        }
    }

    test("passes today and after: recording refusals does not change the token's identity") {
        withToken(goneHeld) { token =>
            val before = TapRunTokens.resolve(token).get
            searchRefused(token)
            gateRefused(token, "GET", "/api/v1/pipelines")
            gateRefused(token, "POST", "/api/v1/query/postgres")
            assert(TapRunTokens.resolve(token).get == before)
            assert(TapRunTokens.heldByGoneAuthor(before))
        }
    }

    test("passes today and after: an ordinary API key's scope refusal is unaffected (no token, nothing recorded on any run)") {
        val live = TapRunTokens.liveCount
        val (r, _) = ChatAuthorityFixtures.request("POST", SearchPath, "x-api-key" -> "dk_plain")
        r.setAttribute(TenantInterceptor.ResolvedKeyAttr, vecOwner)
        val e = intercept[CapabilityDeniedException](CapabilityCheck.assertCollectionScope(r, "search", "vector", Seq(Some("b"))))
        assert(e.getMessage.contains("search:vector"), e.getMessage)
        assert(TapRunTokens.liveCount == live)
    }

    test("passes today and after: an administrator owner's gone-held token still holds the search it held") {
        val admin = APIKeyValidator.resolveFromSession(User("ada", "h", User.RoleAdmin, null, null, null))
        withToken(TapRunTokens.HeldTo(reads = Seq(admin), limits = Seq(TapRunTokens.NoReads))) { token =>
            val rk = TapRunTokens.resolve(token).get
            assert(rk.grants("search", "vector", Map("collection" -> "b")) && !rk.matchesResourceAction("pipeline", "read"))
        }
    }
}
