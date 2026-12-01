package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.ScopeDenialFixtures
import ai.datris.auth.TapPrincipal.{Full, Resolution, Resolved}
import ai.datris.model._
import ai.datris.util.DoctorService._
import org.scalatest.funsuite.AnyFunSuite

/** Story: plans/stories/tap-runs-hold-owner-scope-enforced.md, decision E2 (a)
  * as a report change: while `CAPABILITY_ENFORCEMENT=log-only` is set, the
  * `tap.owner_scope` row says that capability narrowing of callback reads is
  * logged, not applied, and does not make it an error; narrowing by catalog
  * or ownership limits still applies (error).
  *
  * Pinned seam (does not exist at 24ce3e09):
  * {{{
  * trait Probes {
  *   /** CAPABILITY_ENFORCEMENT is log-only. Default false (enforce); LiveProbes reads the same setting
  *     * CapabilityInterceptor reads. */
  *   def capabilityLogOnly(): Boolean = false
  * }
  * }}}
  */
class TapOwnerScopeDoctorLogOnlySpec extends AnyFunSuite {

    private val doctorSpec = new DoctorServiceSpec
    private val slots = Slots("oss/ai-primary", "oss/codegen", "oss/embedding")

    private def row(r: TapOwnerScopeScan.Result, logOnly: Boolean): CheckResult = {
        val p = new doctorSpec.FakeProbes() {
            override def tapOwnerScopeScan(): TapOwnerScopeScan.Result = r
            override def capabilityLogOnly(): Boolean = logOnly
        }
        DoctorService.runOne(DoctorService.checks(p, slots, "1.65.0", Map.empty).find(_.id == "tap.owner_scope").get)
    }

    private val ragBuilder =
        ScopeDenialFixtures.key("rag-builder", "pipeline:create", "pipeline:read", "pipeline:run:owner=self", "tap:create", "tap:read", "search:vector")
    private val salesReader = ScopeDenialFixtures.key(
        "sales-reader",
        "pipeline:read:catalog=Sales",
        "tap:read:catalog=Sales",
        "tap:create:catalog=Sales",
        "query:*",
        "metadata:read",
        "search:vector"
    )
    private val owners: String => Resolution = {
        case "rag-builder" => Resolved(ragBuilder)
        case "sales-reader" => Resolved(salesReader)
        case _ => Full
    }

    private def tap(name: String, owner: String) =
        TapConfig(name = name, description = "d", targetPipeline = null, catalog = "Sales", createdByKeyLabel = owner, lastRunUsedCallback = true)

    private def scanned(t: TapConfig) = TapOwnerScopeScan.scan(List(t), _ => null, owners, _ => null)

    test("log-only: callback reads narrowed only by a missing capability are a warning that says they are logged, not applied") {
        val r = row(scanned(tap("rag-reads", "rag-builder")), logOnly = true)
        assert(r.status == "warn", r.toString)
        assert(r.detail.contains("rag-reads") && r.detail.contains("logged, not applied"), r.detail)
    }

    test("log-only: callback reads narrowed by catalog limits are still an error") {
        val r = row(scanned(tap("sales-reads", "sales-reader")), logOnly = true)
        assert(r.status == "error", r.toString)
    }

    test("enforce mode: both are errors") {
        assert(row(scanned(tap("rag-reads", "rag-builder")), logOnly = false).status == "error")
        assert(row(scanned(tap("sales-reads", "sales-reader")), logOnly = false).status == "error")
    }
}
