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

    // ================================================================ plans/stories/tap-run-warned-rules-enforced.md

    // Story: the four tap-run rules `datris doctor` warned about in v1.65.0 are
    // enforced. Not applied, so still a warning: a shared-name or
    // anonymous-key finding that narrows only by a missing capability
    // (`byLimits` false) while `CAPABILITY_ENFORCEMENT=log-only` (the same rule
    // as `applied` for readsNarrowed). Applied in both modes: a gone last
    // editor (held to the tap's own catalog, a limit) and the E9 feed refusal.

    import TapOwnerScopeScan.{EditorSharedName, EditorUnresolved, FeedOutsideLoadChecked, Finding, ReservedLabelKey, Result}

    private def one(f: Finding, logOnly: Boolean): CheckResult = row(Result(List(f), Nil), logOnly)

    private val sharedByCapability = Finding(
        EditorSharedName,
        "shared-reads",
        "sales-orders",
        "session:ada",
        "its last script editor 'shared' is both a user and an API key, and the key cannot query data"
    )
    private val sharedByLimits = sharedByCapability.copy(
        tap = "shared-sales",
        reason = "its last script editor 'shared' is both a user and an API key, and the key is limited to catalog Sales",
        byLimits = true
    )
    private val anonByCapability =
        Finding(ReservedLabelKey, "anon-reads", "sales-orders", "anonymous", "its owner 'anonymous' is also an API key label; that key cannot query data")
    private val anonByLimits = anonByCapability.copy(tap = "anon-sales", byLimits = true)
    private val goneEditor = Finding(EditorUnresolved, "gone-reads", "sales-orders", "session:ada", "its last script editor 'gone-agent' no longer exists")
    private val e9 = Finding(FeedOutsideLoadChecked, "rag-into-finance", "finance-ledger", "rag-builder")

    test("pin (passes today and after): log-only, a shared-name or anonymous-key finding by a missing capability alone is a warning") {
        for (f <- Seq(sharedByCapability, anonByCapability)) {
            val r = one(f, logOnly = true)
            assert(r.status == "warn", f.group + ": " + r)
        }
    }

    test("enforce mode: a shared-name or anonymous-key finding by a missing capability is an error") {
        for (f <- Seq(sharedByCapability, anonByCapability)) {
            val r = one(f, logOnly = false)
            assert(r.status == "error", f.group + ": " + r)
        }
    }

    test("log-only: a shared-name or anonymous-key finding by catalog limits is still an error") {
        for (f <- Seq(sharedByLimits, anonByLimits)) {
            val r = one(f, logOnly = true)
            assert(r.status == "error", f.group + ": " + r)
        }
    }

    test("a last script editor that no longer exists is an error in both modes") {
        for (lo <- Seq(true, false)) assert(one(goneEditor, logOnly = lo).status == "error", "log-only " + lo)
    }

    test("the E9 feed refusal is an error in both modes") {
        for (lo <- Seq(true, false)) assert(one(e9, logOnly = lo).status == "error", "log-only " + lo)
    }
}
