package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.{DatrisEnvironment, TapConfig}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Files, Path}
import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import scala.collection.JavaConverters._

/** Story: Concurrent writes to one tap (plans/stories/tap-writes-serialised.md),
  * PART 1, Decision 6 and Acceptance block `TapStateCommitSpec`: a run
  * commits its cursor only when the state row is the one it read at its
  * start (same `updatedAt` and `updatedBy`, or both absent) and the tap is
  * still the same tap (`TapConfigIO.sameTap`); otherwise it commits nothing.
  * State writes and deletes take the tap's lock.
  *
  * Seams the implementation must provide (called by reflection / a dynamic
  * proxy so this file compiles before they exist; defaults keep every
  * existing call site and every existing `TapRunner.Effects` fake compiling
  * and behaving as before):
  * {{{
  * object TapStateIO {
  *   /** Under TapConfigIO.withTapLock(next.name): commit `next` (writeRow)
  *     * and answer true only when readRow(next.name) is the row `expected`
  *     * describes (equal updatedAt and updatedBy; `expected` null = nothing
  *     * stored) AND readTap(next.name) is the same tap as `tap`
  *     * (TapConfigIO.sameTap). Otherwise write nothing, log why (naming the
  *     * tap), answer false. */
  *   def commitIfUnchanged(expected: TapState, next: TapState, tap: TapConfig,
  *                         readRow: String => TapState = n => TapStateIO.read(n),
  *                         writeRow: TapState => Unit = s => TapStateIO.write(s),
  *                         readTap: String => TapConfig = n => TapConfigIO.read(DatrisEnvironment.current.tapTableName, n)): Boolean
  * }
  * object TapRunner {
  *   trait Effects {
  *     /** The state row read once at run start; its `state` is the blob the
  *       * run injects (replaces the readState call). Default over readState,
  *       * so existing fakes keep working. */
  *     def readStateRow(tapName: String): TapState =
  *       { val s = readState(tapName); if (s == null) null else TapState(tapName, s) }
  *     /** Production: TapStateIO.commitIfUnchanged(expected, next, tap).
  *       * Default: commitState(next); true. */
  *     def commitStateIfUnchanged(expected: TapState, next: TapState, tap: TapConfig): Boolean =
  *       { commitState(next); true }
  *   }
  * }
  * }}}
  * TapRunner's commit (success and no_records) calls
  * `commitStateIfUnchanged(<the row it read at start>, next, <the run's tap>)`.
  */
class TapStateCommitSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    import TapWritesReflect._

    private val root: Path = Files.createTempDirectory("tap-state-commit-spec")
    private val env: DatrisEnvironment = ScopeDenialFixtures
        .auditEnv()
        .copy(tempDir = root.toString, pipelineTableName = "test-pipeline", tapTableName = "test-tap", tapLogTableName = "test-tap-log")
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        GlobalStateFixture.installEnv(env)
    }

    override def afterEach(): Unit = GlobalStateFixture.installEnv(savedValues)

    private def tap(name: String): TapConfig = TapConfig(
        name = name,
        description = "d",
        targetPipeline = null,
        scriptPath = "tap-scripts/" + name + "_1a2b3c4d.py",
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        createdAt = "2026-01-01 00:00:00",
        lastRunStatus = "success",
        lastRunTime = "2026-11-30 09:00:00"
    )

    private def runRow(name: String, cursor: Int, at: String): TapState = TapState(name, "{\"cursor\":" + cursor + "}", at, name + "|" + at)
    private def manualRow(name: String, json: String): TapState = TapState(name, json, "2026-11-30 09:30:00", "manual")
    private def next(name: String): TapState = runRow(name, 43, "2026-11-30 10:00:00")

    private class Rows(initial: TapState*) {
        val rows = new ConcurrentHashMap[String, TapState]()
        initial.foreach(r => rows.put(r.name, r))
        val writes = new CopyOnWriteArrayList[TapState]()
        @volatile var onRead: () => Unit = () => ()
        val read: String => TapState = n => { onRead(); rows.get(n) }
        val write: TapState => Unit = s => { writes.add(s); rows.put(s.name, s) }
    }

    private def tapsOf(ts: TapConfig*): String => TapConfig = n => ts.find(_.name == n).orNull

    private def result(records: Int, newState: String = "{\"cursor\":43}"): TapScriptResult =
        TapScriptResult(staged = null, recordCount = records, error = null, logs = "", columns = java.util.Arrays.asList("id"), newState = newState)

    // ================================================================ Acceptance (TapStateCommitSpec), at the store

    test("a run commits its cursor when the state is the one it read") {
        val n = "state-unchanged"
        val start = runRow(n, 42, "2026-11-30 09:00:00")
        // the row as stored now: an equal copy, not the same instance
        val rows = new Rows(start.copy())
        assert(commitIfUnchanged(start, next(n), tap(n), rows.read, rows.write, tapsOf(tap(n))), "committed")
        assert(rows.writes.asScala.toList == List(next(n)))
        // no state at the start and none now: committed
        val m = "state-first-run"
        val empty = new Rows()
        assert(commitIfUnchanged(null, next(m), tap(m), empty.read, empty.write, tapsOf(tap(m))))
        assert(empty.rows.get(m) == next(m))
    }

    test("a manual reset made during the run is kept and the run's cursor is not committed") {
        val n = "state-manual-reset"
        val start = runRow(n, 42, "2026-11-30 09:00:00")
        for (
            (what, now) <- Seq[(String, Option[TapState])](
                "reset to {}" -> Some(manualRow(n, "{}")),
                "edited" -> Some(manualRow(n, "{\"cursor\":7}")),
                "deleted (DELETE /tap/state)" -> None,
                "committed by another run" -> Some(runRow(n, 99, "2026-11-30 09:45:00"))
            )
        ) {
            val rows = new Rows(now.toSeq: _*)
            assert(!commitIfUnchanged(start, next(n), tap(n), rows.read, rows.write, tapsOf(tap(n))), what + ": not committed")
            assert(rows.writes.isEmpty, what + ": " + rows.writes)
            assert(Option(rows.rows.get(n)) == now, what)
        }
        // a run that started with no state: a manual state set meanwhile is kept
        val rows = new Rows(manualRow(n, "{\"cursor\":7}"))
        assert(!commitIfUnchanged(null, next(n), tap(n), rows.read, rows.write, tapsOf(tap(n))))
        assert(rows.writes.isEmpty)
    }

    test("a run that ends after its tap was deleted leaves no state row") {
        val n = "state-tap-deleted"
        val start = runRow(n, 42, "2026-11-30 09:00:00")
        // the delete removed the row and the tap
        val gone = new Rows()
        assert(!commitIfUnchanged(start, next(n), tap(n), gone.read, gone.write, tapsOf()))
        assert(gone.writes.isEmpty && gone.rows.isEmpty)
        // a first run (no row at its start) of a tap deleted meanwhile
        assert(!commitIfUnchanged(null, next(n), tap(n), gone.read, gone.write, tapsOf()))
        assert(gone.writes.isEmpty && gone.rows.isEmpty, "a recreated tap would inherit this row: " + gone.writes)
        // deleted and created again under the same name: the new tap starts from scratch
        val recreated = tap(n).copy(createdAt = "2026-11-30 09:40:00", description = "new")
        assert(!commitIfUnchanged(null, next(n), tap(n), gone.read, gone.write, tapsOf(recreated)))
        assert(gone.writes.isEmpty && gone.rows.isEmpty)
    }

    test("a state commit takes the tap's lock") {
        val n = "state-lock"
        val rows = new Rows(runRow(n, 42, "2026-11-30 09:00:00"))
        val holding = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val commitRead = new CountDownLatch(1)
        val errors = new CopyOnWriteArrayList[Throwable]()
        val h = new Thread(() =>
            try withTapLock(n) { holding.countDown(); release.await(10, TimeUnit.SECONDS) }
            catch { case e: Throwable => errors.add(e); holding.countDown() }
        )
        h.setDaemon(true)
        h.start()
        assert(holding.await(10, TimeUnit.SECONDS))
        assert(errors.isEmpty, errors.toString)
        rows.onRead = () => commitRead.countDown()
        val c = new Thread(() =>
            try commitIfUnchanged(runRow(n, 42, "2026-11-30 09:00:00"), next(n), tap(n), rows.read, rows.write, tapsOf(tap(n)))
            catch { case e: Throwable => errors.add(e) }
        )
        c.setDaemon(true)
        c.start()
        assert(!commitRead.await(400, TimeUnit.MILLISECONDS), "the commit read the state row while another writer held the tap's lock")
        release.countDown()
        h.join(10000)
        c.join(10000)
        assert(errors.isEmpty, errors.toString)
        assert(rows.writes.asScala.toList == List(next(n)))
    }

    // ================================================================ the same, through a run (TapRunner)

    test("run: a run commits its cursor when the state is the one it read (pin: passes today and after)") {
        val n = "run-state-unchanged"
        val w = new TapEffectsWorld(Seq(tap(n)), Seq(runRow(n, 42, "2026-11-30 09:00:00")))
        val r = w.run(tap(n), result(3))
        assert(r.error == null, String.valueOf(r.error))
        assert(w.states.get(n).state == "{\"cursor\":43}", "the run's cursor is committed: " + w.states.get(n))
    }

    test("run: a manual reset made during the run is kept and the run's cursor is not committed") {
        val n = "run-state-manual-reset"
        val start = runRow(n, 42, "2026-11-30 09:00:00")
        for (records <- Seq(3, 0)) { // success and no_records both commit
            val w = new TapEffectsWorld(Seq(tap(n)), Seq(start))
            w.duringScript = () => w.states.put(n, manualRow(n, "{}"))
            val r = w.run(tap(n), result(records))
            assert(r.error == null, String.valueOf(r.error))
            assert(w.states.get(n) == manualRow(n, "{}"), records + " records: the manual reset is kept: " + w.states.get(n))
            assert(w.blindCommits.isEmpty, records + " records: no blind commit: " + w.blindCommits)
        }
    }

    test("run: the run's commit names the state row it read at its start") {
        val n = "run-state-expected"
        val start = runRow(n, 42, "2026-11-30 09:00:00")
        val w = new TapEffectsWorld(Seq(tap(n)), Seq(start))
        w.run(tap(n), result(3))
        assert(
            w.expectedRows.asScala.toList == List(Some(start)),
            "commitStateIfUnchanged(expected = the row read at start): " + w.expectedRows + " calls " + w.calls
        )
        val m = "run-state-expected-none"
        val w2 = new TapEffectsWorld(Seq(tap(m)))
        w2.run(tap(m), result(3))
        assert(w2.expectedRows.asScala.toList == List(None), w2.expectedRows.toString)
        assert(w2.states.get(m).state == "{\"cursor\":43}")
    }

    test("run: a run that ends after its tap was deleted leaves no state row (and does not bring the tap back)") {
        val n = "run-state-tap-deleted"
        for (initial <- Seq(Seq(runRow(n, 42, "2026-11-30 09:00:00")), Nil)) {
            val w = new TapEffectsWorld(Seq(tap(n)), initial)
            w.duringScript = () => { w.states.remove(n); w.taps.remove(n); () }
            w.run(tap(n), result(3))
            assert(!w.states.containsKey(n), "no state row is left for a recreated tap to inherit: " + w.states.get(n))
            assert(!w.taps.containsKey(n), "the deleted tap stays deleted: " + w.taps.get(n))
            assert(!w.runLogs.isEmpty, "the run log row is still written")
        }
    }

    test("run: a run that failed commits no state (pin: passes today and after)") {
        val n = "run-state-failed"
        val w = new TapEffectsWorld(Seq(tap(n)), Seq(runRow(n, 42, "2026-11-30 09:00:00")))
        w.run(tap(n), result(3).copy(error = "boom"))
        assert(w.states.get(n) == runRow(n, 42, "2026-11-30 09:00:00"))
        assert(w.blindCommits.isEmpty && w.expectedRows.isEmpty)
    }
}
