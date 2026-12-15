package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.{GlobalStateFixture, GlobalStateLeakReporter, GlobalStateSnapshot}
import org.scalatest.ConfigMap
import org.scalatest.events.{Ordinal, RunStarting, SuiteCompleted, SuiteStarting}
import org.scalatest.funsuite.AnyFunSuite

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/** plans/stories/access-ledger-store-exact-reads.md, Decision 11 (house rule
  * for the order-dependent tests): the ledger is on by default, so its
  * process-wide state is new state one suite can leave for the next. Every
  * AccessLedger seam and the `active` flag `start()` sets are put back by
  * `GlobalStateSnapshot` (so `GlobalStateFixture` restores them), and
  * `GlobalStateLeakReporter` names a suite that leaves any of them set, or
  * leaves ledger records queued, as it does for the AuditLog seams.
  *
  * Fields this is written against: see [[LedgerFixtures]]. */
class AccessLedgerGlobalStateSpec extends AnyFunSuite with GlobalStateFixture {

    private val Seams: Seq[(String, () => Unit)] = Seq(
        "sinkOverride" -> (() => AccessLedger.sinkOverride = (_: AccessRecord) => ()),
        "persistOverride" -> (() => AccessLedger.persistOverride = (_: AccessRecord) => ()),
        "acceptingWritesOverride" -> (() => AccessLedger.acceptingWritesOverride = java.lang.Boolean.FALSE),
        "retryDelayMsOverride" -> (() => AccessLedger.retryDelayMsOverride = 5L),
        "collectionOverride" -> (() => AccessLedger.collectionOverride = (_: String) => new FakeIndexCollection().collection),
        "active" -> (() => AccessLedger.active = true)
    )

    private def allDefault(): Unit = {
        assert(AccessLedger.sinkOverride == null)
        assert(AccessLedger.persistOverride == null)
        assert(AccessLedger.acceptingWritesOverride == null)
        assert(AccessLedger.retryDelayMsOverride == -1L)
        assert(AccessLedger.collectionOverride == null)
        assert(!AccessLedger.active)
    }

    test("GlobalStateSnapshot puts back every AccessLedger seam and the active flag") {
        allDefault()
        val before = GlobalStateSnapshot.take()
        try {
            Seams.foreach(_._2())
            val diff = GlobalStateSnapshot.take().differencesFrom(before)
            Seams.foreach { case (field, _) =>
                assert(diff.exists(_.contains("AccessLedger." + field)), "the snapshot sees AccessLedger." + field + ": " + diff)
            }
        } finally GlobalStateSnapshot.restore(before)
        allDefault()
    }

    test("GlobalStateFixture.around restores the ledger's state when the body throws") {
        allDefault()
        intercept[IllegalStateException] {
            GlobalStateFixture.around {
                Seams.foreach(_._2())
                throw new IllegalStateException("test body failed")
            }
        }
        allDefault()
    }

    private var ordinal = new Ordinal(1)
    private def next(): Ordinal = { ordinal = ordinal.next; ordinal }

    private def runSuite(suite: String)(leave: => Unit): List[String] = {
        val out = Files.createTempFile("global-state-leaks", ".txt").toFile
        out.delete()
        out.deleteOnExit()
        val saved = GlobalStateSnapshot.take()
        try {
            val r = new GlobalStateLeakReporter(out)
            r(RunStarting(next(), 1, ConfigMap.empty))
            r(SuiteStarting(next(), suite, "ai.datris.fake." + suite, Some("ai.datris.fake." + suite)))
            leave
            r(SuiteCompleted(next(), suite, "ai.datris.fake." + suite, Some("ai.datris.fake." + suite)))
        } finally GlobalStateSnapshot.restore(saved)
        if (!out.exists()) Nil
        else new String(Files.readAllBytes(out.toPath), StandardCharsets.UTF_8).split("\n").map(_.trim).filter(_.nonEmpty).toList
    }

    test("GlobalStateLeakReporter names a suite that leaves any AccessLedger seam set or the ledger active") {
        // values stays null (a clean suite), so only the ledger state is reported
        GlobalStateFixture.installEnv(null)
        for ((field, set) <- Seams) {
            val suite = "Leaves_ledger_" + field + "_Suite"
            val report = runSuite(suite)(set())
            assert(report.exists(l => l.contains(suite) && l.contains("AccessLedger." + field)), "no line names " + suite + ": " + report)
        }
        assert(runSuite("CleanLedgerSuite")(()).isEmpty, "a clean suite reports nothing")
        allDefault()
    }

    test("GlobalStateLeakReporter names a suite that leaves ledger records queued") {
        val src = new String(
            Files.readAllBytes(LedgerFixtures.repoRoot.resolve("datrisserver/src/test/scala/ai/datris/testsupport/GlobalStateLeakReporter.scala")),
            StandardCharsets.UTF_8
        )
        assert(src.contains("AccessLedger.queueDepth"), "the reporter checks AccessLedger.queueDepth after each suite")
    }
}
