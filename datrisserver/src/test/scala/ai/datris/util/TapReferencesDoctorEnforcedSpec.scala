package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.util.DoctorService._
import org.scalatest.funsuite.AnyFunSuite

/** Story: A tap's script reference and secret are used only by a caller
  * entitled to them, and review needs update permission (enforcement)
  * (plans/stories/tap-save-references-in-scope-enforced.md): the
  * `tap.references` doctor row after enforcement.
  *
  * Required behaviour:
  *  - `error` for stored taps that are now refused on their next save or
  *    run: a script outside the tap script area (rule 6), a secret outside
  *    the owner's tap access (rules 7 and 8).
  *  - `warn` only for what it cannot check (a failed read, a scan that
  *    throws); `ok` with nothing to report.
  *  - The review group is removed (review is refused at the route now).
  *  - The text of the now-refused groups no longer says a later or the next
  *    release refuses them, nor that nothing is refused.
  *
  * Acceptance: "DoctorServiceSpec: `tap.references` is an error for taps now
  * refused." (kept in its own file so the report-only cases the implementer
  * flips in DoctorServiceSpec and TapReferenceScanSpec stay readable).
  */
class TapReferencesDoctorEnforcedSpec extends AnyFunSuite {

    private val doctorSpec = new DoctorServiceSpec
    private val slots = Slots("oss/ai-primary", "oss/codegen", "oss/embedding")

    private def probes(r: => TapReferenceScan.Result): Probes =
        new doctorSpec.FakeProbes() {
            override def tapReferenceScan(): TapReferenceScan.Result = r
        }

    private def row(r: => TapReferenceScan.Result): CheckResult = {
        val all = DoctorService.checks(probes(r), slots, "1.65.0", Map.empty)
        DoctorService.runOne(all.find(_.id == "tap.references").getOrElse(fail("no tap.references check in " + all.map(_.id))))
    }

    private val outside = TapReferenceScan.Finding(TapReferenceScan.OutsideArea, "hand-saved-tap")
    private val secret = TapReferenceScan.Finding(TapReferenceScan.SecretOutsideOwner, "builder-weather")

    test("tap.references is an error for a tap whose script sits outside the tap script area, naming it") {
        val r = row(TapReferenceScan.Result(List(outside), Nil))
        assert(r.status == "error" && r.severity == "error", r.toString)
        assert(r.detail.contains("hand-saved-tap"), r.detail)
        assert(r.remediation.nonEmpty)
    }

    test("tap.references is an error for a tap whose secret its limited owner's tap access does not cover, naming it") {
        val r = row(TapReferenceScan.Result(List(secret), Nil))
        assert(r.status == "error" && r.severity == "error", r.toString)
        assert(r.detail.contains("builder-weather"), r.detail)
    }

    test("tap.references is an error when refused taps are listed alongside taps it could not check") {
        val r = row(TapReferenceScan.Result(List(outside), List("t-flaky")))
        assert(r.status == "error", r.toString)
        assert(r.detail.contains("t-flaky"), "still says what it could not check: " + r.detail)
    }

    test("tap.references warns only for what it cannot check") {
        val partial = row(TapReferenceScan.Result(Nil, List("t-flaky")))
        assert(partial.status == "warn" && partial.detail.contains("could not"), partial.toString)
        val thrown = row(throw new RuntimeException("mongo down"))
        assert(thrown.status == "warn" && thrown.detail.contains("could not"), thrown.toString)
    }

    test("pin: tap.references is ok with nothing to report, and startup-safe") {
        val r = row(TapReferenceScan.Result(Nil, Nil))
        assert(r.status == "ok", r.toString)
        val all = DoctorService.checks(probes(TapReferenceScan.Result.empty), slots, "1.65.0", Map.empty)
        assert(all.find(_.id == "tap.references").exists(_.startupSafe))
    }

    test("the now-refused groups no longer say a later release refuses them, or that nothing is refused") {
        for (f <- Seq(outside, secret)) {
            val r = row(TapReferenceScan.Result(List(f), Nil))
            for (stale <- Seq("nothing is refused in this release", "the next release refuses", "a later release"))
                assert(!r.detail.contains(stale), f.group + ": '" + stale + "' in " + r.detail)
            assert(!r.namelessDetail.contains("nothing is refused in this release"), r.namelessDetail)
            val text = TapReferencesCheck.Groups.toMap.apply(f.group)
            assert(!text.contains("in the next release"), f.group + ": " + text)
        }
    }

    test("the review group is gone from the row") {
        assert(!TapReferencesCheck.Groups.map(_._1).contains("reviewWithoutUpdate"), TapReferencesCheck.Groups.map(_._1).toString)
        val r = row(TapReferenceScan.Result(List(outside), Nil))
        assert(!r.remediation.contains("Review without tap update"), r.remediation)
    }

    // ================================================================ story: tap-placeholder-name-and-small-gaps, Part C
    //
    // Owner ruling 2026-12-07, C1 (b), kept by
    // plans/stories/tap-repository-script-guard-enforced.md (owner ruling
    // 2026-12-08): the outsideArea text no longer says a code-repository
    // schedule "keeps running until the script is moved", nor that a later
    // release stops it: a scheduled run of such a tap now fails on both
    // storages. (C2 (a), the scan no longer listing a tap under a recorded
    // earlier prefix, is pinned in TapReferenceScanSpec; the full wording is
    // pinned in TapRepositoryGuardDoctorSpec.)

    private def outsideText: String = TapReferencesCheck.Groups.toMap.apply(TapReferenceScan.OutsideArea)

    test("C1 (b): the outsideArea text no longer says a code-repository schedule keeps running until the script is moved") {
        assert(!outsideText.contains("keeps running"), outsideText)
        val r = row(TapReferenceScan.Result(List(outside), Nil))
        assert(!r.detail.contains("keeps running") && !r.namelessDetail.contains("keeps running"), r.detail)
    }

    test("the outsideArea text says a scheduled run of such a tap in a code repository fails now, with no 'next release'") {
        val t = outsideText.toLowerCase
        assert(t.contains("code repository"), outsideText)
        assert(!t.contains("next release"), "no longer announces the next release: " + outsideText)
        assert("""scheduled run[^;.]*\bfail""".r.findFirstIn(t).isDefined, "says the scheduled run fails: " + outsideText)
    }

    test(
        "C1 (b), pin (passes today and after): the row stays an error for taps outside the area, and the remedy still moves the script to built-in storage and back"
    ) {
        val r = row(TapReferenceScan.Result(List(outside), Nil))
        assert(r.status == "error", r.toString)
        assert(r.remediation.contains("move the tap's script to built-in storage and back"), r.remediation)
    }
}
