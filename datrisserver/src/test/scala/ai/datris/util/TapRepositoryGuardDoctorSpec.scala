package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.util.DoctorService._
import org.scalatest.funsuite.AnyFunSuite

/** Story: Repository tap scripts outside the tap script area: scheduled runs
  * stop (plans/stories/tap-repository-script-guard-enforced.md), Acceptance
  * bullet 9: the `tap.references` row's `outsideArea` text, named and
  * counts-only, says in the present tense that a scheduled run of such a
  * tap fails on both storages (no "next release", no "still runs", no daily
  * warning), and its fix names both remedies for a repository tap: the
  * storage move and `earlierPathPrefixes`.
  *
  * Kept beside [[TapReferencesDoctorEnforcedSpec]], whose Part C tests pin
  * the v1.66.0 wording ("next release") and are rewritten by the
  * implementer. */
class TapRepositoryGuardDoctorSpec extends AnyFunSuite {

    private val doctorSpec = new DoctorServiceSpec
    private val slots = Slots("oss/ai-primary", "oss/codegen", "oss/embedding")

    private def probes(r: => TapReferenceScan.Result): Probes =
        new doctorSpec.FakeProbes() {
            override def tapReferenceScan(): TapReferenceScan.Result = r
        }

    private def row(r: => TapReferenceScan.Result): CheckResult = {
        val all = DoctorService.checks(probes(r), slots, "1.66.0", Map.empty)
        DoctorService.runOne(all.find(_.id == "tap.references").getOrElse(fail("no tap.references check in " + all.map(_.id))))
    }

    private val outside = TapReferenceScan.Finding(TapReferenceScan.OutsideArea, "hand-saved-tap")

    private def outsideText: String = TapReferencesCheck.Groups.toMap.apply(TapReferenceScan.OutsideArea)

    /** Acceptance: neither "next release" nor "still runs"; D4: no daily warning is logged any more. */
    private val Stale = Seq("next release", "still runs", "logs a warning", "warning each day")

    test("the outsideArea group text has no 'next release', 'still runs' or daily warning") {
        val t = outsideText.toLowerCase
        for (s <- Stale) assert(!t.contains(s), "'" + s + "' in: " + outsideText)
    }

    test("the row's named and counts-only details have no 'next release' or 'still runs'") {
        val r = row(TapReferenceScan.Result(List(outside), Nil))
        for (s <- Stale) {
            assert(!r.detail.toLowerCase.contains(s), "named detail: '" + s + "' in " + r.detail)
            assert(!r.namelessDetail.toLowerCase.contains(s), "counts-only detail: '" + s + "' in " + r.namelessDetail)
        }
        assert(r.detail.contains("hand-saved-tap") && !r.namelessDetail.contains("hand-saved-tap"), r.toString)
    }

    test("the outsideArea text says a scheduled run of such a tap fails, on built-in storage and in a code repository") {
        val t = outsideText.toLowerCase
        assert(t.contains("built-in storage") && t.contains("code repository"), outsideText)
        // one clause (between ; or .) says a scheduled run fails and covers both storages, or
        // the clause saying it fails names neither storage (so it is about every such tap)
        val clauses = t.split("[;.]").toSeq
        val fails = clauses.filter(c => """scheduled run[^;.]*\bfail""".r.findFirstIn(c).isDefined)
        assert(fails.nonEmpty, "no clause saying a scheduled run fails: " + outsideText)
        assert(
            fails.exists(c => (c.contains("built-in") && c.contains("code repository")) || (!c.contains("built-in") && !c.contains("code repository"))) ||
                (fails.exists(_.contains("built-in")) && fails.exists(_.contains("code repository"))),
            "the failing scheduled run is said for both storages: " + outsideText
        )
    }

    test("the fix for a script outside the area names both remedies for a repository tap: the storage move and earlierPathPrefixes") {
        val r = row(TapReferenceScan.Result(List(outside), Nil))
        val fix = r.remediation
        val start = fix.indexOf("Script outside the tap script area")
        assert(start >= 0, fix)
        val end = fix.indexOf("Script file not the tap's own", start)
        val clause = if (end < 0) fix.substring(start) else fix.substring(start, end)
        assert(clause.contains("built-in storage and back"), "remedy 1 in the outside-area fix: " + clause)
        assert(clause.contains("earlierPathPrefixes"), "remedy 2 in the outside-area fix: " + clause)
    }

    test("pin (passes today and after): the row stays an error for a tap outside the area (exit codes do not change)") {
        val r = row(TapReferenceScan.Result(List(outside), Nil))
        assert(r.status == "error" && r.severity == "error", r.toString)
        assert(TapReferencesCheck.Refused.contains(TapReferenceScan.OutsideArea))
    }

    test("pin (passes today and after): the notOwnScript group keeps its 'later release' wording (not this story's)") {
        val t = TapReferencesCheck.Groups.toMap.apply(TapReferenceScan.NotOwnScript)
        assert(t.contains("in a later release"), t)
    }
}
