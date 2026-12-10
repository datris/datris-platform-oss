package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.util.DoctorService.{Check, CheckResult, Probes, Slots}
import org.scalatest.funsuite.AnyFunSuite

import java.lang.reflect.{InvocationHandler, Method, Proxy}

/** Story plans/stories/tap-small-leftovers-v1-66.md, Part B, Step 8 (owner
  * ruling 2026-12-08: decisions as recommended): a new doctor row
  * `catalog.reserved_names` lists stored taps and pipelines whose catalog is
  * a reserved word (`Uncataloged` or `All`, any case) or a misshaped name
  * (Decision 6: reported, not refused on save). Warning when there is any,
  * so doctor's exit code goes 0 to 1 on such installs; ok otherwise. The
  * detail gives counts and up to 20 names per reserved word; the
  * remediation says to clear or change the item's catalog, or rename the
  * catalog `All`. No stored document is rewritten.
  *
  * Seam (does not exist at 0677ec8b; the story names the row but not its
  * probe; pinned here):
  * {{{
  * trait DoctorService.Probes {
  *   /** Every stored tap (placeholders included) and pipeline with a
  *     * non-blank catalog: (kind "tap" | "pipeline", name, catalog as stored).
  *     * LiveProbes reads the config collections. */
  *   def catalogAssignments(): List[(String, String, String)] = Nil
  * }
  * }}}
  * The probes here are a java.lang.reflect.Proxy over the Probes interface:
  * `catalogAssignments` answers the spec's list, default methods run as
  * written, anything else fails the test, so the spec compiles before the
  * seam exists and the check may read nothing else. */
class CatalogReservedNamesDoctorSpec extends AnyFunSuite {

    private val slots = Slots("oss/ai-primary", "oss/codegen", "oss/embedding")
    private val Id = "catalog.reserved_names"

    private def probes(rows: => List[(String, String, String)]): Probes =
        Proxy.newProxyInstance(
            classOf[Probes].getClassLoader,
            Array[Class[_]](classOf[Probes]),
            new InvocationHandler {
                def invoke(proxy: AnyRef, m: Method, args: Array[AnyRef]): AnyRef =
                    m.getName match {
                        case "catalogAssignments" => rows
                        case "toString" => "reserved-names probes"
                        case "hashCode" => Integer.valueOf(System.identityHashCode(proxy))
                        case "equals" => java.lang.Boolean.valueOf(proxy eq args(0))
                        case _ if m.isDefault => InvocationHandler.invokeDefault(proxy, m, (if (args == null) Array.empty[AnyRef] else args): _*)
                        case other => throw new UnsupportedOperationException("the " + Id + " check read probe " + other)
                    }
            }
        ).asInstanceOf[Probes]

    private def check(p: Probes): Check = {
        val all = DoctorService.checks(p, slots, "1.66.0", Map.empty)
        all.find(_.id == Id).getOrElse(fail("no " + Id + " check in " + all.map(_.id)))
    }

    private def run(rows: (String, String, String)*): CheckResult = DoctorService.runOne(check(probes(rows.toList)))

    test("a stored tap whose catalog is Uncataloged is listed as a warning") {
        val r = run(("tap", "legacy-feed", "Uncataloged"), ("pipeline", "sales-orders", "Sales"))
        assert(r.status == "warn", r.toString)
        assert(r.detail.contains("legacy-feed"), r.detail)
        assert(!r.detail.contains("sales-orders"), "an ordinary catalog is listed: " + r.detail)
    }

    test("taps and pipelines in a catalog named All (any case) are listed as a warning; the remediation names the fix") {
        val r = run(("pipeline", "everything-p", "All"), ("tap", "lower-t", "all"), ("tap", "ok-t", "Allowed"))
        assert(r.status == "warn", r.toString)
        assert(r.detail.contains("everything-p") && r.detail.contains("lower-t"), r.detail)
        assert(!r.detail.contains("ok-t"), r.detail)
        assert(r.remediation.toLowerCase.contains("rename") && r.remediation.contains("All"), r.remediation)
        assert(r.remediation.toLowerCase.contains("catalog"), r.remediation)
    }

    test("a misshaped catalog name is reported in the same row (Decision 6)") {
        val r = run(("tap", "spaced-t", "Sales Q3"))
        assert(r.status == "warn", r.toString)
        assert(r.detail.contains("spaced-t"), r.detail)
    }

    test("counts, and at most 20 names per reserved word") {
        val rows = (1 to 25).map(i => ("tap", "all-tap-%02d".format(i), "All")).toList
        val r = DoctorService.runOne(check(probes(rows)))
        assert(r.status == "warn", r.toString)
        assert(r.detail.contains("25"), "the count is not given: " + r.detail)
        val named = (1 to 25).count(i => r.detail.contains("all-tap-%02d".format(i)))
        assert(named > 0 && named <= 20, named + " names listed: " + r.detail)
    }

    test("ok when every stored catalog is an ordinary name (or none)") {
        val r = run(("tap", "a", "Sales_Q3"), ("pipeline", "b", "all-hands"), ("pipeline", "c", "Finance"))
        assert(r.status == "ok", r.toString)
        assert(run().status == "ok")
    }
}
