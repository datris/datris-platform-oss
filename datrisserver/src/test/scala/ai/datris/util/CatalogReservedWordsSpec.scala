package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.CatalogGrants
import ai.datris.model.User
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

/** Story plans/stories/tap-small-leftovers-v1-66.md, Part B (owner ruling
  * 2026-12-08: decisions as recommended): `Uncataloged` and `All` (any case)
  * can no longer be newly assigned as a catalog; `CatalogOps.isReserved`
  * keeps its meaning so `CatalogGrants` keeps every existing grant on a
  * catalog named `All`.
  *
  * Seams (do not exist at 0677ec8b; reached by reflection so the test tree
  * compiles before they do):
  * {{{
  * object CatalogOps {
  *   val AllScopes: String = "All"
  *   /** The refusal of assigning `sent` as an item's catalog when the item
  *     * stores `stored` (null: a new item): Some(message) when `sent`,
  *     * trimmed, is `Uncataloged` or `All` in any case; None when `sent` is
  *     * blank or equal to `stored`, and for every other name. The message:
  *     * "<value> is reserved and cannot be used as a catalog name. Leave
  *     * catalog empty for no catalog, or choose another name." */
  *   def assignRefusal(sent: String, stored: String): Option[String]
  * }
  * }}}
  * Tests marked "passes today and after" pin what must not change. */
class CatalogReservedWordsSpec extends AnyFunSuite {

    private def assignRefusal(sent: String, stored: String): Option[String] = {
        val m = scala.util.Try(CatalogOps.getClass.getMethod("assignRefusal", classOf[String], classOf[String])).getOrElse(
            fail("seam missing: CatalogOps.assignRefusal(sent: String, stored: String): Option[String]")
        )
        m.invoke(CatalogOps, sent, stored).asInstanceOf[Option[String]]
    }

    private val ReservedForms = Seq("Uncataloged", "uncataloged", "UNCATALOGED", "All", "all", "ALL", " all ", "aLL")
    private val Ordinary = Seq("Sales_Q3", "Allowed", "all-hands", "All_2026", "Uncataloged2", "Finance", "sales", "A", "Al", "Alll")

    test("CatalogOps.AllScopes is \"All\"") {
        val m = scala.util.Try(CatalogOps.getClass.getMethod("AllScopes")).getOrElse(fail("seam missing: CatalogOps.AllScopes"))
        assert(m.invoke(CatalogOps) == "All")
    }

    test("assignRefusal: Uncataloged and All in any case (trimmed) are refused for a new item and for a move from another catalog") {
        for (sent <- ReservedForms; stored <- Seq(null, "Sales", "")) {
            val r = assignRefusal(sent, stored)
            assert(r.isDefined, "'" + sent + "' over stored '" + stored + "' was not refused")
        }
    }

    test("assignRefusal: the message names the value and says what to do instead") {
        for (sent <- Seq("All", "uncataloged", "ALL")) {
            val msg = assignRefusal(sent, null).getOrElse(fail("not refused: " + sent))
            assert(msg.contains(sent), msg)
            assert(msg.contains("is reserved and cannot be used as a catalog name"), msg)
            assert(msg.contains("Leave catalog empty for no catalog, or choose another name"), msg)
        }
    }

    test("assignRefusal: a blank catalog (no catalog) is never refused") {
        for (sent <- Seq(null, "", "   "); stored <- Seq(null, "Sales", "All")) assert(assignRefusal(sent, stored).isEmpty, "'" + sent + "' / '" + stored + "'")
    }

    test("assignRefusal: a save that keeps the stored reserved value is not refused (no document is stranded)") {
        for (v <- Seq("All", "all", "Uncataloged", "uncataloged", "ALL")) assert(assignRefusal(v, v).isEmpty, v)
    }

    test("assignRefusal: every ordinary name is accepted, whatever the item stored, and keeps its case") {
        for (sent <- Ordinary; stored <- Seq(null, "Sales", "All")) assert(assignRefusal(sent, stored).isEmpty, sent + " over " + stored)
    }

    // ---------------------------------------------------------------- pins: isReserved and the grants are untouched

    test("passes today and after: isReserved keeps its meaning (blank or Uncataloged; All is NOT reserved here)") {
        for (n <- Seq(null, "", "  ", "Uncataloged", "uncataloged", " UNCATALOGED ")) assert(CatalogOps.isReserved(n), String.valueOf(n))
        for (n <- Seq("All", "all", "ALL", "Sales_Q3", "Allowed")) assert(!CatalogOps.isReserved(n), n)
    }

    test("passes today and after: isValidLabel is unchanged (All is a valid label; the shape rule is not tightened)") {
        assert(CatalogOps.isValidLabel("All") && CatalogOps.isValidLabel("Sales_Q3") && CatalogOps.isValidLabel("all-hands"))
        assert(!CatalogOps.isValidLabel("Sales Q3") && !CatalogOps.isValidLabel(""))
    }

    private def grantMap(kv: (String, String)*): java.util.Map[String, String] = {
        val m = new java.util.LinkedHashMap[String, String]()
        kv.foreach { case (k, v) => m.put(k, v) }
        m
    }

    test("passes today and after: an existing grant on a catalog named All is kept by CatalogGrants.grantsOf") {
        val g = grantMap("All" -> "edit", "all" -> "view", "Sales" -> "own", "Uncataloged" -> "edit")
        val kept = CatalogGrants.grantsOf(g)
        assert(kept == Seq("All" -> "edit", "all" -> "view", "Sales" -> "own"), kept.toString)
    }

    test("passes today and after: a restricted user's grant on All still yields catalog=All capabilities") {
        val caps = CatalogGrants.capabilitiesFor(User.RoleEditor, grantMap("All" -> "edit")).map(_.raw)
        assert(caps.contains("pipeline:read:catalog=All") && caps.contains("tap:create:catalog=All"), caps.toString)
        val rk = ai.datris.util.APIKeyValidator.resolveFromSession(
            User("ann", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grantMap("All" -> "edit"))
        )
        assert(rk.grants("pipeline", "read", Map("catalog" -> "All")), rk.capabilities.map(_.raw).toString)
        assert(CatalogGrants.visibleCatalogs(rk) == Seq("All") && CatalogGrants.editableCatalogs(rk) == Seq("All"))
    }

    test("passes today and after: CatalogGrants.validate still accepts a grant on All and still refuses Uncataloged") {
        val ok = CatalogGrants.validate(grantMap("All" -> "view"))
        assert(ok.isRight && ok.right.get.asScala.toMap == Map("All" -> "view"), ok.toString)
        assert(CatalogGrants.validate(grantMap("Uncataloged" -> "view")).isLeft)
    }

    test("passes today and after: renameIn and removeFrom treat All as any other catalog") {
        assert(CatalogGrants.renameIn(grantMap("All" -> "own"), "All", "Everything").asScala.toMap == Map("Everything" -> "own"))
        assert(CatalogGrants.removeFrom(grantMap("All" -> "own", "Sales" -> "view"), "All").asScala.toMap == Map("Sales" -> "view"))
    }
}
