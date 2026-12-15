package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.{GlobalStateFixture, GlobalStateLeakReporter, GlobalStateSnapshot}
import org.scalatest.ConfigMap
import org.scalatest.events.{Ordinal, RunStarting, SuiteCompleted, SuiteStarting}
import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.Files

/** plans/stories/access-ledger-sql-tables.md, house rule for process-wide
  * state: the caller-SQL resolution's time-bound seam
  * (`AccessLedger.sqlResolveTimeoutMsOverride`, default -1 = the real bound)
  * is put back by `GlobalStateSnapshot` (so `GlobalStateFixture` restores
  * it), and `GlobalStateLeakReporter` names a suite that leaves it set. */
class AccessLedgerSqlGlobalStateSpec extends AnyFunSuite with GlobalStateFixture {

    test("the time-bound seam defaults to -1 (the real bound)") {
        assert(AccessLedger.sqlResolveTimeoutMsOverride == -1L)
    }

    test("GlobalStateSnapshot sees and puts back sqlResolveTimeoutMsOverride") {
        val before = GlobalStateSnapshot.take()
        try {
            AccessLedger.sqlResolveTimeoutMsOverride = 25L
            val diff = GlobalStateSnapshot.take().differencesFrom(before)
            assert(diff.exists(_.contains("AccessLedger.sqlResolveTimeoutMsOverride")), diff)
        } finally GlobalStateSnapshot.restore(before)
        assert(AccessLedger.sqlResolveTimeoutMsOverride == -1L)
        intercept[IllegalStateException] {
            GlobalStateFixture.around {
                AccessLedger.sqlResolveTimeoutMsOverride = 25L
                throw new IllegalStateException("test body failed")
            }
        }
        assert(AccessLedger.sqlResolveTimeoutMsOverride == -1L)
    }

    test("GlobalStateLeakReporter names a suite that leaves sqlResolveTimeoutMsOverride set") {
        GlobalStateFixture.installEnv(null)
        val out = Files.createTempFile("global-state-leaks", ".txt").toFile
        out.delete()
        out.deleteOnExit()
        val saved = GlobalStateSnapshot.take()
        var o = new Ordinal(1)
        def next(): Ordinal = { o = o.next; o }
        val suite = "Leaves_sqlResolveTimeout_Suite"
        try {
            val r = new GlobalStateLeakReporter(out)
            r(RunStarting(next(), 1, ConfigMap.empty))
            r(SuiteStarting(next(), suite, "ai.datris.fake." + suite, Some("ai.datris.fake." + suite)))
            AccessLedger.sqlResolveTimeoutMsOverride = 25L
            r(SuiteCompleted(next(), suite, "ai.datris.fake." + suite, Some("ai.datris.fake." + suite)))
        } finally GlobalStateSnapshot.restore(saved)
        val lines = if (!out.exists()) Nil else new String(Files.readAllBytes(out.toPath), StandardCharsets.UTF_8).split("\n").toList
        assert(lines.exists(l => l.contains(suite) && l.contains("AccessLedger.sqlResolveTimeoutMsOverride")), lines)
    }
}
