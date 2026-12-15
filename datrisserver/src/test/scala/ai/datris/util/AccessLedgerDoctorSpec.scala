package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.DoctorService._
import org.scalatest.funsuite.AnyFunSuite

/** Owner ruling 2026-12-14 (plans/stories/access-ledger-store-exact-reads.md,
  * Decision 11): the ledger has no expiry by default, so `datris doctor`
  * reports the size of its collection (`access_ledger.size`). Built with
  * DoctorServiceSpec's FakeProbes; the ledger state comes from the
  * `accessLedger()` probe. */
class AccessLedgerDoctorSpec extends AnyFunSuite with GlobalStateFixture {

    private val doctorSpec = new DoctorServiceSpec
    private val slots = Slots("oss/ai-primary", "oss/codegen", "oss/embedding")
    private val Id = "access_ledger.size"

    private val running = AccessLedgerState(
        on = true,
        active = true,
        strict = false,
        acceptingWrites = true,
        retentionDays = 0,
        collection = "oss-access-ledger",
        size = Right((1234L, 3L * 1048576L, 5L * 1048576L))
    )

    private def probes(state: => Option[AccessLedgerState]): Probes = new doctorSpec.FakeProbes() {
        override def accessLedger(): Option[AccessLedgerState] = state
    }

    private def row(state: => Option[AccessLedgerState]): Option[CheckResult] =
        DoctorService.run("full", Set.empty, Map.empty, probes(state), slots, "1.68.0").checks.find(_.id == Id)

    test("on: ok with the record count, the size and that records never expire") {
        val r = row(Some(running)).getOrElse(fail("no " + Id + " row"))
        assert(r.status == StatusOk, r)
        assert(r.detail.contains("1234 records"), r.detail)
        assert(r.detail.contains("3.0 MB"), r.detail)
        assert(r.detail.contains("5.0 MB on disk"), r.detail)
        assert(r.detail.contains("oss-access-ledger"), r.detail)
        assert(r.detail.contains("never expire") && r.detail.contains("ACCESS_LEDGER_RETENTION_DAYS"), r.detail)
    }

    test("on with a retention: the detail says when records expire") {
        val r = row(Some(running.copy(retentionDays = 30))).get
        assert(r.status == StatusOk)
        assert(r.detail.contains("expire after 30 days"), r.detail)
    }

    test("on but the size cannot be read: still ok, says why") {
        val r = row(Some(running.copy(size = Left("MongoTimeoutException: timed out")))).get
        assert(r.status == StatusOk)
        assert(r.detail.contains("could not be read") && r.detail.contains("timed out"), r.detail)
    }

    test("off: ok, says reads are not recorded") {
        val r = row(Some(running.copy(on = false, active = false))).get
        assert(r.status == StatusOk)
        assert(r.detail.contains("USE_ACCESS_LEDGER=false"), r.detail)
    }

    test("on but it did not start: warn, reads are not being recorded") {
        val r = row(Some(running.copy(active = false, size = Left("the ledger is not running")))).get
        assert(r.status == StatusWarn, r)
        assert(r.detail.contains("not being recorded"), r.detail)
        assert(r.remediation.nonEmpty)
    }

    test("strict and not accepting records: error") {
        val r = row(Some(running.copy(strict = true, acceptingWrites = false))).get
        assert(r.status == StatusError, r)
        assert(r.detail.contains("503"), r.detail)
    }

    test("no probe state: no row (the registered order of other checks is unchanged)") {
        assert(row(None).isEmpty)
        val ids = DoctorService.checks(probes(None), slots, "1.68.0", Map.empty).map(_.id)
        assert(ids.contains(Id), "registered: " + ids)
        assert(!DoctorService.checks(probes(None), slots, "1.68.0", Map.empty).find(_.id == Id).get.startupSafe, "reads the store: not at startup")
    }

    test("a probe that throws is a skip row, not a failed report") {
        val r = row(throw new RuntimeException("boom")).get
        assert(r.status == StatusSkip, r)
    }
}
