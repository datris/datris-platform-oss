package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.APIKeyValidator
import ai.datris.util.InMemoryUserDb.grants
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

/** plans/stories/tap-small-leftovers-v1-66.md, Part B, review follow-up 2: a
  * restricted user whose only editable catalog is an existing catalog named
  * `All` saves a new tap or pipeline with a blank catalog. The default would
  * fill in `All`, which a save no longer assigns: the 400 says the user's
  * only catalog has a reserved name and to ask an administrator to rename
  * it, never "Leave catalog empty" (they did). */
class CatalogReservedDefaultSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    override def beforeEach(): Unit = {
        AuditLog.sinkOverride = (_: AuditEntry) => ()
        GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv())
    }

    private val onlyAll = User("olive", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("All" -> "edit"))
    private val onlyLower = User("otto", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("all" -> "edit"))
    private val onlySales = User("sam", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))

    private def req(u: User, path: String) = ScopeDenialFixtures.request(APIKeyValidator.resolveFromSession(u), "POST", path)._1

    private val Filled = "has a reserved name and cannot take new items; ask an administrator to rename it"

    private def assertFilled(what: String, catalog: String, e: Either[ResponseEntity[String], _]): Unit =
        e match {
            case Left(r) =>
                assert(r.getStatusCode.value == 400, what + ": " + r.getStatusCode + " " + r.getBody)
                assert(r.getBody.contains("Your only catalog") && r.getBody.contains(Filled), what + ": " + r.getBody)
                assert(r.getBody.contains(catalog), what + ": " + r.getBody)
                assert(!r.getBody.contains("Leave catalog empty"), what + ": " + r.getBody)
            case Right(saved) => fail(what + ": saved " + saved)
        }

    private def tap(name: String, catalog: String) = TapConfig(name = name, description = "d", targetPipeline = null, catalog = catalog)
    private def pipeline(name: String, catalog: String) = PipelineConfig(name = name, catalog = catalog, createdByKeyLabel = "session:olive")

    test("a new tap with a blank catalog, for a user whose only catalog is All (any case): 400 naming the catalog and the remedy") {
        for (blank <- Seq(null, "", "  ")) {
            assertFilled("tap '" + blank + "'", "All", TapAPIController.saveGuardDecision(req(onlyAll, "/api/v1/tap"), tap("t-new", blank), null))
            assertFilled("tap lower '" + blank + "'", "all", TapAPIController.saveGuardDecision(req(onlyLower, "/api/v1/tap"), tap("t-new", blank), null))
        }
    }

    test("a new pipeline with a blank catalog, for a user whose only catalog is All: 400 naming the catalog and the remedy") {
        for (blank <- Seq(null, "")) {
            val r = PipelineAPIController.saveGuardDecision(req(onlyAll, "/api/v1/pipeline"), pipeline("p-new", blank), null, () => Nil)
            assertFilled("pipeline '" + blank + "'", "All", r)
        }
    }

    test("sending All explicitly keeps the ordinary reserved-word message") {
        TapAPIController.saveGuardDecision(req(onlyAll, "/api/v1/tap"), tap("t-new", "All"), null) match {
            case Left(r) =>
                assert(r.getStatusCode.value == 400 && r.getBody.contains("is reserved and cannot be used as a catalog name"), r.getBody)
                assert(!r.getBody.contains("Your only catalog"), r.getBody)
            case Right(t) => fail("saved " + t)
        }
    }

    test("passes today and after: a user whose only catalog is ordinary still gets it filled in") {
        TapAPIController.saveGuardDecision(req(onlySales, "/api/v1/tap"), tap("t-new", null), null) match {
            case Right(t) => assert(t.catalog == "Sales", t.toString)
            case Left(r) => fail(r.getStatusCode + " " + r.getBody)
        }
        PipelineAPIController.saveGuardDecision(
            req(onlySales, "/api/v1/pipeline"),
            pipeline("p-new", null).copy(createdByKeyLabel = "session:sam"),
            null,
            () => Nil
        ) match {
            case Right(p) => assert(p.catalog == "Sales", p.toString)
            case Left(r) => fail(r.getStatusCode + " " + r.getBody)
        }
    }
}
