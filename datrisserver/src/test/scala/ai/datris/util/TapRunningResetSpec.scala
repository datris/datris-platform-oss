package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.{DatrisEnvironment, EntityVersion, TapConfig}
import ch.qos.logback.classic.{Level, Logger => LogbackLogger}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory

import java.nio.file.{Files, Path}
import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import scala.collection.JavaConverters._

/** Story: Tap restore, revert, catalog and pipeline renames, and create no
  * longer undo a concurrent change; a tap left "running" clears itself
  * (plans/stories/tap-definition-writes-serialised.md).
  *
  * PART 2 (N8, Decisions 5 (a) and 6), Acceptance block `TapRunningResetSpec`,
  * and, at the end, PART 3 (N7 startup seed, N6 delete's version rows).
  *
  * Seams (by reflection through [[TapDefinitionWritesReflect]], so this file
  * compiles before they exist; see its doc comments for the exact shapes):
  *  - `TapConfig.lastRunInstance: String = null` (read and set through Gson);
  *    `TapConfigIO.runFieldsOf` carries it; `CatalogArchive.stripTapForExport` clears it.
  *  - `object TapRunInstance { val id: String }`: random per JVM.
  *  - `TapRunner.registerLiveRun / unregisterLiveRun / isLive(tapName)`: the
  *    in-memory registry `liveRuns`. A run registers before it writes the
  *    mark (`lastRunStatus = "running"`, `lastRunInstance = TapRunInstance.id`),
  *    clears `lastRunInstance` with its final status and unregisters in
  *    `finally` after its last status write.
  *  - `object TapRunningReset { val RestartMessage; atStartup(); onTick(taps);
  *    atStartupWith(taps, read, write): Seq[String]; onTickWith(taps, read, write): Seq[String] }`.
  *    Startup rule: a mark carrying another id or none is reset. Tick rule: a
  *    mark carrying this process's id with no live run is reset; another
  *    instance's mark never. Every reset is `TapConfigIO.updateStored` that
  *    writes only when the stored mark is still the one seen (status,
  *    `lastRunTime`, instance) and, for the tick rule, no run is live. A
  *    reset writes `failure`, [[RestartMessage]], `lastRunRetrySafe = false`;
  *    `retryCount`, `lastRunTime` and everything else unchanged (the script
  *    author pair included); one WARN naming the tap.
  *  - `StartupRunner` calls `TapRunningReset.atStartup()` beside
  *    `VersionBackfill.run()`; `TapScheduler.checkSchedules` calls
  *    `TapRunningReset.onTick(taps)` first (a reset tap fires on the next tick).
  *  - Part 3: `VersionBackfill.seedTapsWith(taps, latestVersion, append): Int`.
  */
class TapRunningResetSpec extends AnyFunSuite with BeforeAndAfterEach {

    import TapDefinitionWritesReflect._

    private val root: Path = Files.createTempDirectory("tap-running-reset-spec")
    private val env: DatrisEnvironment = ScopeDenialFixtures
        .auditEnv()
        .copy(tempDir = root.toString, pipelineTableName = "test-pipeline", tapTableName = "test-tap", tapLogTableName = "test-tap-log")
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(env)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        TapScheduler.fireOverride = null
        ScopeDenialFixtures.install(savedValues)
    }

    // ---------------------------------------------------------------- fixtures

    private val RestartText = "The server restarted while this run was in progress; its outcome was not recorded"
    // Lead ruling (review item 4): a tick-rule reset names the real cause.
    private val TickText = "This run's final status could not be recorded; its outcome is unknown"
    private val Other = "another-jvm-0001"

    private def fmt = {
        val sdf = new java.text.SimpleDateFormat(env.dateFormat)
        sdf.setTimeZone(java.util.TimeZone.getTimeZone(env.dateTimezone))
        sdf
    }
    private def at(iso: String): java.util.Date = java.util.Date.from(java.time.Instant.parse(iso))
    private val markTime: String = fmt.format(at("2026-12-01T09:00:00Z"))

    /** A tap whose last run was marked running at [[markTime]] by `instance`. */
    private def marked(name: String, instance: String): TapConfig =
        withInstance(
            TapConfig(
                name = name,
                description = "orders",
                scriptPath = "tap-scripts/" + name + "_1a2b3c4d.py",
                targetPipeline = null,
                catalog = "Sales",
                createdByKeyLabel = "session:ada",
                createdAt = "2026-01-01 00:00:00 UTC",
                cronExpression = "0 0 * * * ?",
                enabled = true,
                lastRunStatus = "running",
                lastRunTime = markTime,
                lastRunTrigger = "cron",
                lastRunRetrySafe = true,
                lastRunRecordCount = 5,
                retryCount = 1,
                scriptAuthor = "rag-k",
                scriptAuthorKind = "key"
            ),
            instance
        )

    private class Store(initial: TapConfig*) {
        val docs = new ConcurrentHashMap[String, TapConfig]()
        initial.foreach(t => docs.put(t.name, t))
        val writes = new CopyOnWriteArrayList[TapConfig]()
        val read: String => TapConfig = n => docs.get(n)
        val write: TapConfig => Unit = t => { writes.add(t); docs.put(t.name, t); () }
        def stored(n: String): TapConfig = docs.get(n)
    }

    /** What a reset writes over `t`: the run fields of Decision 6 only. */
    private def assertReset(before: TapConfig, after: TapConfig, message: String = RestartText): Unit = {
        assert(after.lastRunStatus == "failure", after.toString)
        assert(after.lastRunError == message, after.lastRunError)
        assert(!after.lastRunRetrySafe, "not retry-safe: " + after)
        val same = after.copy(lastRunStatus = before.lastRunStatus, lastRunError = before.lastRunError, lastRunRetrySafe = before.lastRunRetrySafe)
        // lastRunInstance may be cleared by the reset; nothing else changes.
        assert(withInstance(same, null) == withInstance(before, null), "only the status, error and retry-safe fields change:\n" + after + "\n" + before)
        assert(after.retryCount == before.retryCount && after.lastRunTime == before.lastRunTime, "retry count and cron anchor unchanged: " + after)
        assert(
            (after.scriptAuthor, after.scriptAuthorKind) == (before.scriptAuthor, before.scriptAuthorKind),
            "the script author pair is never changed: " + after
        )
    }

    private class Capture(level: Level, needle: String) extends AppenderBase[ILoggingEvent] {
        val lines = new CopyOnWriteArrayList[String]()
        override def append(e: ILoggingEvent): Unit =
            if (e.getLevel == level && String.valueOf(e.getFormattedMessage).contains(needle)) lines.add(e.getFormattedMessage)
    }

    private def capturing[T](level: Level, needle: String)(f: Capture => T): T = {
        val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[LogbackLogger]
        val c = new Capture(level, needle)
        c.start()
        rootLogger.addAppender(c)
        try f(c)
        finally rootLogger.detachAppender(c)
    }

    private def daemon(body: => Unit): Thread = {
        val t = new Thread(() => body)
        t.setDaemon(true)
        t.start()
        t
    }

    // ================================================================ Acceptance (TapRunningResetSpec)

    test("at startup a tap marked running by another instance is stored as failed, not retry-safe, with the restart message") {
        assert(restartMessage == RestartText, restartMessage)
        val n = "reset-startup-other"
        val t = marked(n, Other)
        val idle = marked("reset-startup-idle", Other).copy(lastRunStatus = "success")
        val s = new Store(t, idle)
        capturing(Level.WARN, n) { c =>
            val names = atStartupWith(Seq(t, idle), s.read, s.write)
            assert(names == Seq(n), names.toString)
            assert(c.lines.size == 1, "one WARN naming the tap: " + c.lines)
        }
        assertReset(t, s.stored(n))
        assert(s.stored(idle.name) eq idle, "a tap not marked running is untouched")
        assert(s.writes.size == 1, s.writes.toString)
        // At startup a mark of THIS process (a run it already started) is not reset.
        val mine = marked("reset-startup-mine", thisInstance)
        val s2 = new Store(mine)
        assert(atStartupWith(Seq(mine), s2.read, s2.write).isEmpty)
        assert(s2.writes.isEmpty)
    }

    test("at startup a tap marked running with no instance (stored by v1.65.0) is reset") {
        val n = "reset-startup-legacy"
        val t = marked(n, null)
        assert(instanceOf(t) == null)
        val s = new Store(t)
        assert(atStartupWith(Seq(t), s.read, s.write) == Seq(n))
        assertReset(t, s.stored(n))
    }

    test("a tick resets a tap marked running by this instance when no run of it is live") {
        val n = "reset-tick-mine"
        val t = marked(n, thisInstance)
        assert(!isLive(n))
        val s = new Store(t)
        capturing(Level.WARN, n) { c =>
            assert(onTickWith(Seq(t), s.read, s.write) == Seq(n))
            assert(c.lines.size == 1, c.lines.toString)
        }
        assertReset(t, s.stored(n), TickText)
    }

    test("a tick leaves a tap marked running by this instance while its run is live") {
        val n = "reset-tick-live"
        val t = marked(n, thisInstance)
        val s = new Store(t)
        registerLiveRun(n)
        try {
            assert(isLive(n))
            assert(onTickWith(Seq(t), s.read, s.write).isEmpty)
            assert(s.writes.isEmpty && (s.stored(n) eq t))
        } finally unregisterLiveRun(n)
        assert(!isLive(n), "unregistered")
    }

    test("a tick never resets a mark that carries another instance's id") {
        val n = "reset-tick-other"
        val t = marked(n, Other)
        val legacy = marked("reset-tick-legacy", null)
        val s = new Store(t, legacy)
        assert(onTickWith(Seq(t, legacy), s.read, s.write).isEmpty)
        assert(s.writes.isEmpty, "another process's run (or a v1.65.0 mark) is left to the startup rule: " + s.writes)
    }

    test("a run that ends while the reset is waiting for the lock keeps its real outcome") {
        for (
            (label, instance, reset) <- Seq[(String, String, (Seq[TapConfig], Store) => Seq[String])](
                ("tick", thisInstance, (ts, s) => onTickWith(ts, s.read, s.write)),
                ("startup", Other, (ts, s) => atStartupWith(ts, s.read, s.write))
            )
        ) {
            val n = "reset-waits-" + label
            val seen = marked(n, instance)
            val s = new Store(seen)
            val holding = new CountDownLatch(1)
            val release = new CountDownLatch(1)
            val errors = new CopyOnWriteArrayList[Throwable]()
            // The run's final status write holds the tap's lock.
            val run = daemon(
                try TapConfigIO.withTapLock(n) {
                        holding.countDown()
                        release.await(10, TimeUnit.SECONDS)
                        TapConfigIO.updateRunState(seen, s.read, s.write)(
                            TapConfigIO.runFieldsOf(withInstance(seen.copy(lastRunStatus = "success", lastRunRecordCount = 40, retryCount = 0), null))
                        )
                    }
                catch { case e: Throwable => errors.add(e); holding.countDown() }
            )
            assert(holding.await(10, TimeUnit.SECONDS))
            // The reset decided on the tick's (or startup's) copy, still marked running.
            val resetter = daemon(
                try { reset(Seq(seen), s); () }
                catch { case e: Throwable => errors.add(e) }
            )
            release.countDown()
            run.join(10000)
            resetter.join(10000)
            assert(!run.isAlive && !resetter.isAlive)
            assert(errors.isEmpty, label + ": " + errors)
            val after = s.stored(n)
            assert(
                after.lastRunStatus == "success" && after.lastRunRecordCount == 40 && after.lastRunError == null,
                label + ": the run's outcome stands: " + after
            )
            assert(s.writes.size == 1, label + ": only the run wrote: " + s.writes)
        }
    }

    test("a reset tap is fired at its next cron slot") {
        val n = "reset-cron"
        val t = marked(n, Other)
        val s = new Store(t)
        atStartupWith(Seq(t), s.read, s.write)
        val reset = s.stored(n)
        assertReset(t, reset)
        val fired = new CopyOnWriteArrayList[String]()
        TapScheduler.fireOverride = (x: TapConfig) => { fired.add(x.name); () }
        // Before the next slot: nothing (and no retry: the interrupted run is not retry-safe).
        TapScheduler.checkSchedules(Seq(reset), at("2026-12-01T09:30:00Z"))
        assert(fired.isEmpty, fired.toString)
        // The tick that still saw it running does not fire it.
        TapScheduler.checkSchedules(Seq(t), at("2026-12-01T10:00:30Z"))
        assert(fired.isEmpty, fired.toString)
        // The next slot after its last run time fires it, with no manual run.
        TapScheduler.checkSchedules(Seq(reset), at("2026-12-01T10:00:30Z"))
        assert(fired.asScala.toList == List(n), fired.toString)
    }

    test("the run fields, the instance stamp included, are cleared on catalog export") {
        val t = marked("reset-export", Other)
        val out = CatalogArchive.stripTapForExport(t)
        assert(instanceOf(out) == null, "lastRunInstance exported: " + out)
        assert(out.lastRunStatus == null && out.lastRunTime == null && out.retryCount == 0, out.toString)
        // and a run's status delta carries it
        val carried = TapConfigIO.runFieldsOf(withInstance(t, "jvm-x"))(withInstance(t, null).copy(lastRunStatus = "success"))
        assert(instanceOf(carried) == "jvm-x" && carried.lastRunStatus == "running", "runFieldsOf carries lastRunInstance: " + carried)
    }

    // ================================================================ the stamp and the registry, through a run

    private def result(error: String = null): TapScriptResult =
        TapScriptResult(staged = null, recordCount = 3, error = error, logs = "", columns = java.util.Arrays.asList("id"), newState = null)

    private def plain(name: String): TapConfig = withInstance(marked(name, null), null).copy(lastRunStatus = "success")

    test("a run stamps its mark with this instance's id and is live while it runs; its final status clears both") {
        for (error <- Seq(null, "boom")) {
            val n = "reset-stamp-" + (if (error == null) "ok" else "failed")
            val w = new TapEffectsWorld(Seq(plain(n)))
            @volatile var during: Option[(String, String, Boolean)] = None
            w.duringScript = () => {
                val t = w.taps.get(n)
                during = Some((t.lastRunStatus, instanceOf(t), isLive(n)))
            }
            w.run(plain(n), result(error))
            assert(during.contains(("running", thisInstance, true)), "while running: " + during)
            val after = w.taps.get(n)
            assert(after.lastRunStatus == (if (error == null) "success" else "failure"), after.toString)
            assert(instanceOf(after) == null, "the stamp is cleared with the final status: " + after)
            assert(!isLive(n), "unregistered after the last status write")
        }
    }

    test("a run whose final status write fails leaves a mark that the next tick resets") {
        val n = "reset-final-write-fails"
        val w = new TapEffectsWorld(Seq(plain(n))) {
            @volatile var writesLeft = 1
            override val writeTapDoc: TapConfig => Unit = t => {
                if (writesLeft <= 0) throw new IllegalStateException("config DB down")
                writesLeft -= 1
                taps.put(t.name, t)
                ()
            }
        }
        try w.run(plain(n), result())
        catch { case _: Exception => () }
        val left = w.taps.get(n)
        assert(left.lastRunStatus == "running" && instanceOf(left) == thisInstance, "the mark stays: " + left)
        assert(!isLive(n), "the run unregistered although its final write failed")
        val s = new Store(left)
        assert(onTickWith(Seq(left), s.read, s.write) == Seq(n))
        assertReset(left, s.stored(n), TickText)
    }

    test("wiring: startup resets beside the version backfill; the scheduler's tick resets first") {
        def source(rel: String): String = {
            val f = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel)).find(java.nio.file.Files.isRegularFile(_))
                .getOrElse(fail(rel + " not found"))
            new String(java.nio.file.Files.readAllBytes(f), java.nio.charset.StandardCharsets.UTF_8)
        }
        val startup = source("src/main/scala/ai/datris/StartupRunner.scala")
        val backfill = startup.indexOf("VersionBackfill.run()")
        val reset = startup.indexOf("TapRunningReset.atStartup()")
        assert(backfill > 0 && reset > 0 && math.abs(reset - backfill) < 1500, "StartupRunner calls TapRunningReset.atStartup() beside VersionBackfill.run()")
        val scheduler = source("src/main/scala/ai/datris/util/TapScheduler.scala")
        val tick = scheduler.indexOf("TapRunningReset.onTick(")
        val loop = scheduler.indexOf("taps.foreach(tap =>")
        assert(tick > 0 && tick < loop, "TapScheduler.checkSchedules calls TapRunningReset.onTick(taps) before it walks the taps")
    }

    // ================================================================ PART 3 (N7, N6)

    test("Part 3: the startup seed and a first save of the same tap leave one version 1") {
        val n = "seed-vs-save"
        val legacy = withInstance(marked(n, null), null).copy(lastRunStatus = "success", version = 1, updatedAt = "2026-11-01 00:00:00 UTC")
        val docs = new ConcurrentHashMap[String, TapConfig]()
        docs.put(n, legacy)
        val versions = new ConcurrentHashMap[Int, EntityVersion]()
        val heldAtCheck = new CopyOnWriteArrayList[java.lang.Boolean]()
        // Both writers check "no version yet" together unless serialised.
        @volatile var rendezvous = new CountDownLatch(2)
        val latest: String => Int = name => {
            heldAtCheck.add(TapLockProbe.tapHeld(name))
            val r = rendezvous
            r.countDown()
            r.await(750, TimeUnit.MILLISECONDS)
            if (versions.isEmpty) 0 else versions.keySet().asScala.max
        }
        val append: EntityVersion => Unit = v => {
            val prior = versions.putIfAbsent(v.version, v)
            if (prior != null) throw new IllegalStateException("E11000 duplicate key " + v.key)
        }
        val errors = new CopyOnWriteArrayList[Throwable]()
        val start = new CountDownLatch(1)
        val a = daemon(
            try { start.await(); seedTapsWith(Seq(legacy), latest, append); () }
            catch { case e: Throwable => errors.add(e) }
        )
        val b = daemon(
            try {
                start.await()
                TapConfigIO.writeVersionedWith(
                    legacy.copy(description = "first save"),
                    "updated",
                    "session:ada",
                    docs.get(_),
                    t => { docs.put(t.name, t); () },
                    latest,
                    append,
                    _ => ()
                )
                ()
            } catch { case e: Throwable => errors.add(e) }
        )
        start.countDown()
        a.join(20000)
        b.join(20000)
        assert(!a.isAlive && !b.isAlive)
        assert(errors.isEmpty, errors.asScala.map(e => e.getClass.getSimpleName + ": " + e.getMessage).toString)
        assert(versions.keySet().asScala.toSet == Set(1, 2), "one version 1 (the seed) and the save's version 2: " + versions.keySet())
        assert(versions.get(1).changeNote == "(seeded from pre-versioning state)", versions.get(1).toString)
        assert(docs.get(n).version == 2 && docs.get(n).description == "first save")
        assert(heldAtCheck.asScala.forall(_.booleanValue()), "every check ran under the tap's lock: " + heldAtCheck)
    }

    test("Part 3: a seed refused for one tap still seeds the next") {
        val a = withInstance(marked("seed-a", null), null).copy(lastRunStatus = "success")
        val b = withInstance(marked("seed-b", null), null).copy(lastRunStatus = "success")
        val appended = new CopyOnWriteArrayList[String]()
        val seeded = seedTapsWith(
            Seq(a, b),
            _ => 0,
            v => {
                if (v.entityName == "seed-a") throw new IllegalStateException("E11000 duplicate key " + v.key)
                appended.add(v.key)
                ()
            }
        )
        assert(appended.asScala.toList == List(EntityVersionIO.docKey("seed-b", 1)), appended.toString)
        assert(seeded == 1, seeded.toString)
    }

    test("Part 3: delete leaves no version row when a save lands during it") {
        // deleteTapInternal reads the real stores (no seam): its version-row
        // delete must sit in the same TapConfigIO.withTapLock block as the
        // state-row and document deletes (a save waits for the whole delete,
        // then finds the tap gone), and the script cleanup of the returned
        // paths must run after that block (object-store reads may not run
        // under a tap lock).
        val rel = "src/main/scala/ai/datris/api/TapAPIController.scala"
        val f = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel)).find(java.nio.file.Files.isRegularFile(_)).get
        val src = new String(java.nio.file.Files.readAllBytes(f), java.nio.charset.StandardCharsets.UTF_8)
        val start = src.indexOf("def deleteTapInternal(")
        val end = src.indexOf("\n    def ", start + 10) match { case -1 => src.length; case e => e }
        val del = src.substring(start, end)
        val lockAt = del.indexOf("TapConfigIO.withTapLock(name)")
        assert(lockAt > 0, "deleteTapInternal takes the tap's lock")
        val open = del.indexOf('{', lockAt)
        var depth = 0
        var j = open
        var done = false
        while (j < del.length && !done) {
            if (del.charAt(j) == '{') depth += 1
            else if (del.charAt(j) == '}') { depth -= 1; if (depth == 0) done = true }
            j += 1
        }
        val block = del.substring(lockAt, j)
        assert(block.contains("EntityVersionIO.deleteAllForEntity("), "the version rows are deleted inside the tap's lock")
        assert(block.contains("TapConfigIO.delete(") && block.contains("TapStateIO.delete("), "with the state row and the document")
        assert(!block.contains("deleteTapScripts("), "the script cleanup runs inside the tap's lock")
        val gc = del.indexOf("TapScriptGenerator.deleteTapScripts(")
        assert(gc >= j, "the script cleanup of the deleted versions' paths runs after the lock block")
    }
}
