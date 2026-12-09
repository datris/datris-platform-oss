package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.{DatrisEnvironment, EntityVersion, TapConfig}
import ch.qos.logback.classic.{Level, Logger => LogbackLogger}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory

import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._

/** Story: Concurrent writes to one tap: a run, a save, a delete and an owner
  * change never undo each other (plans/stories/tap-writes-serialised.md),
  * PART 1 (Decisions 1, 2, 5, 7 and delete), Acceptance block
  * `TapConfigUpdateSpec`, plus the lock-order, slow-store and lock-scope
  * cases the lead asked for. Part 2 (saves and the single-purpose
  * definition writers) is in `ai.datris.api.TapSaveServerOwnedFieldsSpec`.
  *
  * Copied from the pipeline pair (`PipelineConfigIO.withPipelineLock` /
  * `updateStored`, spec `PipelineConfigUpdateSpec`, v1.64.0). Seams the
  * implementation must provide (called through [[TapWritesReflect]] so this
  * file compiles before they exist; every default is the real store, so
  * every existing call site compiles and behaves as before):
  * {{{
  * object TapConfigIO {
  *   /** One ReentrantLock per tap name (entries never removed; same-named
  *     * taps of two tenants share one). Lock order (doc comment):
  *     * the catalog lock, then ONE tap lock; never the catalog lock while
  *     * holding a tap lock; never two tap locks; never a tap lock and a
  *     * pipeline lock together, in either order. Inside: config-DB reads and
  *     * writes of that tap, its version rows and its state row only. A wait
  *     * longer than [[lockWaitWarnMs]] logs ONE WARN naming the tap and then
  *     * keeps waiting (no timeout drops a write). */
  *   def withTapLock[T](tapName: String)(body: => T): T
  *   @volatile private[util] var lockWaitWarnMs: Long = 5000L
  *
  *   /** Under withTapLock: read fresh, apply f, write only when the JSON
  *     * differs. A missing tap is left missing (f not called); null result
  *     * writes nothing. */
  *   def updateStored(tapName: String,
  *                    read: String => TapConfig = <real read>,
  *                    write: TapConfig => Unit = <real write>)(f: TapConfig => TapConfig): Unit
  *
  *   /** A run / test / rehearsal status write (Decision 2). Under
  *     * withTapLock: re-read `tap.name`; when the stored tap is the same tap
  *     * (sameTap(tap, stored)) write delta(stored) if it differs; when
  *     * nothing is stored or a different tap is stored: no write and ONE
  *     * INFO line naming the tap. A re-read that THROWS writes delta(tap)
  *     * (the v1.64.0 fallback: a tap stuck at "running" is never scheduled). */
  *   def updateRunState(tap: TapConfig,
  *                      read: String => TapConfig = <real read>,
  *                      write: TapConfig => Unit = <real write>)(delta: TapConfig => TapConfig): Unit
  *
  *   /** The delta that copies a run's own fields from `src`: lastRunStatus,
  *     * lastRunTime, lastRunRecordCount, lastRunError, lastRunDataType,
  *     * lastRunColumns, lastRunTrigger, lastRunRetrySafe, lastRunUsedCallback,
  *     * retryCount. Nothing else. */
  *   def runFieldsOf(src: TapConfig): TapConfig => TapConfig
  *   /** The delta that copies the seven lastTestRun* fields from `src`. */
  *   def testFieldsOf(src: TapConfig): TapConfig => TapConfig
  *
  *   /** writeRunState / writeRunStateWith: SIGNATURES KEPT, reimplemented
  *     * on updateRunState with the delta "every status field of `tap`"
  *     * (runFieldsOf andThen testFieldsOf). */
  *
  *   /** writeVersioned's body over seams; writeVersioned(t, note, actor)
  *     * delegates to it with the real store. readTap + latestVersion +
  *     * lazy seed + write + append run under withTapLock(tap.name);
  *     * afterWrite(tap.name) (production: prune + TapScriptGenerator.deleteTapScripts)
  *     * runs AFTER the lock is released. */
  *   def writeVersionedWith(tap: TapConfig, changeNote: String, actor: String,
  *                          readTap: String => TapConfig, write: TapConfig => Unit,
  *                          latestVersion: String => Int, append: EntityVersion => Unit,
  *                          afterWrite: String => Unit): TapConfig
  *
  *   // write and delete: bodies under withTapLock(name).
  * }
  * object TapStateIO { // write and delete: bodies under TapConfigIO.withTapLock(name) }
  * }}}
  * `keepLiveOwner` and `sameTap` stay (TapRunStateOwnerSpec pins them).
  */
class TapConfigUpdateSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    import TapWritesReflect._

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        GlobalStateFixture.installEnv(env)
    }

    override def afterEach(): Unit = GlobalStateFixture.installEnv(savedValues)

    // ---------------------------------------------------------------- fixtures

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](xs.asJava)

    /** The tap as stored when a run starts (and as the run holds it). */
    private def tap(name: String): TapConfig = TapConfig(
        name = name,
        description = "orders",
        scriptPath = "tap-scripts/" + name + "_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "old-agent",
        createdAt = "2026-01-01 00:00:00",
        updatedAt = "2026-11-20 12:00:00",
        version = 4,
        lastRunStatus = "success",
        lastRunTime = "2026-11-22 02:00:00",
        lastRunRecordCount = 5,
        lastRunColumns = jl("a"),
        lastRunTrigger = "cron",
        lastTestRunStatus = "success",
        lastTestRunTime = "2026-11-21 01:00:00",
        lastTestRunScriptId = "sha-1"
    )

    /** The run's copy once it finished: its own fields set, nothing else. */
    private def finished(t: TapConfig): TapConfig =
        t.copy(
            lastRunStatus = "success",
            lastRunTime = "2026-11-22 03:00:00",
            lastRunRecordCount = 12,
            lastRunError = null,
            lastRunDataType = "json",
            lastRunColumns = jl("a", "b"),
            lastRunTrigger = "manual",
            lastRunRetrySafe = false,
            lastRunUsedCallback = true,
            retryCount = 0
        )

    /** The run fields of `src` over `dst` (what runFieldsOf must do), for expectations. */
    private def runFields(src: TapConfig, dst: TapConfig): TapConfig =
        dst.copy(
            lastRunStatus = src.lastRunStatus,
            lastRunTime = src.lastRunTime,
            lastRunRecordCount = src.lastRunRecordCount,
            lastRunError = src.lastRunError,
            lastRunDataType = src.lastRunDataType,
            lastRunColumns = src.lastRunColumns,
            lastRunTrigger = src.lastRunTrigger,
            lastRunRetrySafe = src.lastRunRetrySafe,
            lastRunUsedCallback = src.lastRunUsedCallback,
            retryCount = src.retryCount
        )

    private def testFields(src: TapConfig, dst: TapConfig): TapConfig =
        dst.copy(
            lastTestRunStatus = src.lastTestRunStatus,
            lastTestRunTime = src.lastTestRunTime,
            lastTestRunRecordCount = src.lastTestRunRecordCount,
            lastTestRunError = src.lastTestRunError,
            lastTestRunDataType = src.lastTestRunDataType,
            lastTestRunColumns = src.lastTestRunColumns,
            lastTestRunScriptId = src.lastTestRunScriptId
        )

    /** An in-memory tap store. When `rendezvous` is set, each read counts it
      * down and then waits (up to `waitMs`) for the other reader: two
      * unserialised writers therefore both read the same stored tap. A
      * serialised writer's read times out waiting and carries on alone (the
      * PipelineConfigUpdateSpec pattern). `onRead` runs on every read. */
    private class Store(initial: TapConfig*) {
        val docs = new ConcurrentHashMap[String, TapConfig]()
        initial.foreach(t => docs.put(t.name, t))
        val writes = new CopyOnWriteArrayList[TapConfig]()
        val reads = new AtomicInteger(0)
        @volatile var rendezvous: CountDownLatch = null
        @volatile var waitMs: Long = 0L
        @volatile var onRead: () => Unit = () => ()
        @volatile var failRead: Boolean = false
        val read: String => TapConfig = n => {
            reads.incrementAndGet()
            onRead()
            if (failRead) throw new IllegalStateException("config DB down")
            val r = rendezvous
            if (r != null) {
                r.countDown()
                r.await(waitMs, TimeUnit.MILLISECONDS)
            }
            docs.get(n)
        }
        val write: TapConfig => Unit = t => { writes.add(t); docs.put(t.name, t) }
        def stored(n: String): TapConfig = docs.get(n)
    }

    private def runTogether(bodies: (() => Unit)*): List[Throwable] = {
        val start = new CountDownLatch(1)
        val errors = new CopyOnWriteArrayList[Throwable]()
        val threads = bodies.map { b =>
            val t = new Thread(() =>
                try {
                    start.await()
                    b()
                } catch { case e: Throwable => errors.add(e) }
            )
            t.setDaemon(true)
            t.start()
            t
        }
        start.countDown()
        threads.foreach(_.join(20000))
        assert(threads.forall(!_.isAlive), "a writer did not finish")
        errors.asScala.toList
    }

    private def daemon(body: => Unit): Thread = {
        val t = new Thread(() => body)
        t.setDaemon(true)
        t.start()
        t
    }

    /** Log events of `level` whose text mentions `needle`, captured while `f` runs. */
    private class Capture(level: Level, needle: String) extends AppenderBase[ILoggingEvent] {
        val lines = new CopyOnWriteArrayList[String]()
        val seen = new CountDownLatch(1)
        override def append(e: ILoggingEvent): Unit =
            if (e.getLevel == level && String.valueOf(e.getFormattedMessage).contains(needle)) {
                lines.add(e.getFormattedMessage)
                seen.countDown()
            }
    }

    private def capturing[T](level: Level, needle: String)(f: Capture => T): T = {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[LogbackLogger]
        val c = new Capture(level, needle)
        c.start()
        root.addAppender(c)
        try f(c)
        finally root.detachAppender(c)
    }

    private def source(rel: String): String = {
        val file = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel))
            .find(java.nio.file.Files.isRegularFile(_)).getOrElse(fail(rel + " not found"))
        new String(java.nio.file.Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8)
    }

    private def methodBody(src: String, signature: String): String = {
        val i = src.indexOf(signature)
        assert(i >= 0, signature)
        val ends = Seq("\n    def ", "\n    private def ", "\n    private[util] def ", "\n    private[datris] def ", "\n    @volatile ", "\n}")
            .map(src.indexOf(_, i + signature.length)).filter(_ >= 0)
        src.substring(i, if (ends.isEmpty) src.length else ends.min)
    }

    private val TapConfigIOSrc = "src/main/scala/ai/datris/util/TapConfigIO.scala"
    private val TapStateIOSrc = "src/main/scala/ai/datris/util/TapStateIO.scala"

    // ================================================================ Acceptance (TapConfigUpdateSpec)

    test("a run's final status and a save that started from the same stored tap leave both the new cron and the run status stored") {
        val name = "upd-run-vs-save"
        val held = tap(name).copy(lastRunStatus = "running")
        val store = new Store(held)
        store.waitMs = 750L
        store.rendezvous = new CountDownLatch(2)
        val errors = runTogether(
            () => updateRunState(held, store.read, store.write)(runFieldsOf(finished(held))),
            () => updateStored(name, store.read, store.write)(_.copy(cronExpression = "0 0 * * * ?"))
        )
        assert(errors.isEmpty, errors.toString)
        val s = store.stored(name)
        assert(s.cronExpression == "0 0 * * * ?", "the save's cron is stored: " + s)
        assert(s.lastRunStatus == "success" && s.lastRunRecordCount == 12, "the run's status is stored: " + s)
        assert(store.writes.size == 2, store.writes.toString)

        // The ordered case of harm 2: the save lands while the run is in
        // progress, the run's outcome is written after it.
        val name2 = "upd-run-after-save"
        val held2 = tap(name2).copy(lastRunStatus = "running")
        val store2 = new Store(held2)
        store2.write(held2.copy(cronExpression = "0 30 * * * ?", enabled = false, description = "edited during the run"))
        updateRunState(held2, store2.read, store2.write)(runFieldsOf(finished(held2)))
        val s2 = store2.stored(name2)
        assert(s2.cronExpression == "0 30 * * * ?" && !s2.enabled && s2.description == "edited during the run", "the edit survives the run: " + s2)
        assert(
            s2 == runFields(finished(held2), held2.copy(cronExpression = "0 30 * * * ?", enabled = false, description = "edited during the run")),
            s2.toString
        )
    }

    test("a test stamp written after the script was replaced keeps the new script reference") {
        val name = "upd-test-after-script"
        val held = tap(name)
        val replaced = held.copy(scriptPath = "tap-scripts/" + name + "_bbbb2222.py", version = 5, lastRunStatus = "running")
        val store = new Store(replaced)
        val stamp = held.copy(
            lastTestRunStatus = "success",
            lastTestRunTime = "2026-11-22 04:00:00",
            lastTestRunRecordCount = 9,
            lastTestRunError = null,
            lastTestRunDataType = "json",
            lastTestRunColumns = jl("a", "b"),
            lastTestRunScriptId = "sha-of-old-script"
        )
        updateRunState(held, store.read, store.write)(testFieldsOf(stamp))
        val s = store.stored(name)
        assert(s.scriptPath == replaced.scriptPath && s.version == 5, "the new script reference is kept: " + s)
        assert(s.lastTestRunStatus == "success" && s.lastTestRunRecordCount == 9 && s.lastTestRunTime == "2026-11-22 04:00:00", s.toString)
        // the stamp names the script that was tested, which is no longer the stored one
        assert(s.lastTestRunScriptId == "sha-of-old-script", s.toString)
        assert(s.lastRunStatus == "running", "a test stamp does not touch the run status: " + s)
        assert(s == testFields(stamp, replaced), s.toString)
    }

    test("a status write for a tap that is no longer stored writes nothing") {
        val name = "upd-status-deleted"
        val held = tap(name).copy(lastRunStatus = "running")
        val store = new Store()
        capturing(Level.INFO, name) { c =>
            updateRunState(held, store.read, store.write)(runFieldsOf(finished(held)))
            assert(store.writes.isEmpty, "a deleted tap is not created again: " + store.writes)
            assert(!store.docs.containsKey(name))
            assert(store.reads.get == 1, "the tap is re-read once")
            assert(c.lines.size == 1, "one INFO line names the tap: " + c.lines)
        }
        // the test stamp too
        updateRunState(held, store.read, store.write)(testFieldsOf(held.copy(lastTestRunStatus = "failure")))
        assert(store.writes.isEmpty && !store.docs.containsKey(name))
    }

    test("a status write for a tap deleted and created again under the same name leaves the new tap untouched") {
        val name = "upd-status-recreated"
        val held = tap(name).copy(lastRunStatus = "running")
        val recreated = TapConfig(
            name = name,
            description = "a different tap",
            targetPipeline = "finance-ledger",
            catalog = "Finance",
            createdByKeyLabel = "someone-else",
            createdAt = "2026-11-22 02:30:00",
            version = 1
        )
        val store = new Store(recreated)
        updateRunState(held, store.read, store.write)(runFieldsOf(finished(held)))
        updateRunState(held, store.read, store.write)(testFieldsOf(held.copy(lastTestRunStatus = "success")))
        assert(store.writes.isEmpty, "the new tap is not written: " + store.writes)
        assert(store.stored(name) eq recreated)
        // a legacy tap with no creation time replaced by a new one is a different tap as well
        val legacy = held.copy(createdAt = null)
        updateRunState(legacy, store.read, store.write)(runFieldsOf(finished(legacy)))
        assert(store.writes.isEmpty && (store.stored(name) eq recreated))
    }

    test("an owner change that lands during a run is kept and the status is written") {
        val name = "upd-owner-during-run"
        val held = tap(name).copy(lastRunStatus = "running")
        val store = new Store(held.copy(createdByKeyLabel = "new-agent"))
        updateRunState(held, store.read, store.write)(runFieldsOf(finished(held)))
        val s = store.stored(name)
        assert(s.createdByKeyLabel == "new-agent", "the new owner is kept: " + s)
        assert(s == runFields(finished(held), held.copy(createdByKeyLabel = "new-agent")), s.toString)
        assert(store.writes.size == 1)

        // the same, started together
        val name2 = "upd-owner-together"
        val held2 = tap(name2).copy(lastRunStatus = "running")
        val store2 = new Store(held2)
        store2.waitMs = 750L
        store2.rendezvous = new CountDownLatch(2)
        val errors = runTogether(
            () => updateRunState(held2, store2.read, store2.write)(runFieldsOf(finished(held2))),
            () => updateStored(name2, store2.read, store2.write)(_.copy(createdByKeyLabel = "new-agent"))
        )
        assert(errors.isEmpty, errors.toString)
        val s2 = store2.stored(name2)
        assert(s2.createdByKeyLabel == "new-agent" && s2.lastRunStatus == "success", s2.toString)
    }

    test("an update whose function returns the tap unchanged writes nothing") {
        val name = "upd-unchanged"
        val stored = tap(name)
        val store = new Store(stored)
        val seen = new CopyOnWriteArrayList[TapConfig]()
        updateStored(name, store.read, store.write) { t => seen.add(t); t }
        assert(seen.size == 1 && seen.get(0) == stored, "the function sees the stored tap once")
        assert(store.writes.isEmpty, store.writes.toString)
        // an equal copy is no change either
        updateStored(name, store.read, store.write)(_.copy())
        assert(store.writes.isEmpty, store.writes.toString)
        // a status write that changes nothing writes nothing
        updateRunState(stored, store.read, store.write)(runFieldsOf(stored))
        assert(store.writes.isEmpty, store.writes.toString)
        assert(store.stored(name) eq stored)
        // a change is written, once
        updateStored(name, store.read, store.write)(_.copy(description = "changed"))
        assert(store.writes.size == 1 && store.stored(name).description == "changed")
        // a missing tap is not created by an update
        val missing = new Store()
        updateStored("upd-missing", missing.read, missing.write)(t => if (t == null) tap("upd-missing") else t.copy(description = "x"))
        assert(missing.writes.isEmpty && !missing.docs.containsKey("upd-missing"))
    }

    test("updates of two different taps do not wait on each other") {
        val store = new Store(tap("upd-a"), tap("upd-b"))
        val aInside = new CountDownLatch(1)
        val bDone = new CountDownLatch(1)
        @volatile var aSawB = false
        val errors = new CopyOnWriteArrayList[Throwable]()
        val a = daemon(
            try
                updateStored("upd-a", store.read, store.write) { t =>
                    aInside.countDown()
                    aSawB = bDone.await(5, TimeUnit.SECONDS)
                    t.copy(description = "a")
                }
            catch { case e: Throwable => errors.add(e); aInside.countDown() }
        )
        assert(aInside.await(10, TimeUnit.SECONDS), "tap a's update started")
        val b = daemon(
            try {
                updateRunState(tap("upd-b"), store.read, store.write)(runFieldsOf(finished(tap("upd-b"))))
                bDone.countDown()
            } catch { case e: Throwable => errors.add(e) }
        )
        b.join(10000)
        a.join(10000)
        assert(errors.isEmpty, errors.toString)
        assert(!a.isAlive && !b.isAlive)
        assert(aSawB, "tap b's status write finished while tap a's update was in progress")
        assert(store.stored("upd-a").description == "a" && store.stored("upd-b").lastRunRecordCount == 12)
    }

    test("updateStored, write and delete share one lock per tap name") {
        val name = "upd-shared-lock"
        val store = new Store(tap(name))
        val inside = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        @volatile var otherRan = false
        val errors = new CopyOnWriteArrayList[Throwable]()
        val a = daemon(
            try
                updateStored(name, store.read, store.write) { t =>
                    inside.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    t.copy(description = "a")
                }
            catch { case e: Throwable => errors.add(e); inside.countDown() }
        )
        assert(inside.await(10, TimeUnit.SECONDS), "the update started")
        assert(errors.isEmpty, errors.toString)
        val b = daemon(
            try withTapLock(name) { otherRan = true }
            catch { case e: Throwable => errors.add(e) }
        )
        b.join(400)
        assert(!otherRan, "a holder of the tap's lock ran while an update of the same tap was in progress")
        release.countDown()
        a.join(10000)
        b.join(10000)
        assert(errors.isEmpty, errors.toString)
        assert(!a.isAlive && !b.isAlive && otherRan)

        // reentrant: an update inside the tap's lock does not deadlock
        withTapLock(name) { updateStored(name, store.read, store.write)(_.copy(description = "b")) }
        assert(store.stored(name).description == "b")

        // The real-store writers take the same lock (they cannot run without
        // MongoDB here, so their bodies are read).
        val io = source(TapConfigIOSrc)
        val state = source(TapStateIOSrc)
        def locked(src: String, sig: String): Boolean = src.contains(sig) && methodBody(src, sig).contains("withTapLock(")
        val writeLocked = locked(io, "def write(")
        val deleteLocked = locked(io, "def delete(")
        val versionedDelegates = methodBody(io, "def writeVersioned(").contains("writeVersionedWith(")
        val versionedLocked = locked(io, "def writeVersionedWith(")
        val stateWriteLocked = locked(state, "def write(")
        val stateDeleteLocked = locked(state, "def delete(")
        assert(writeLocked, "TapConfigIO.write holds the tap's lock")
        assert(deleteLocked, "TapConfigIO.delete holds the tap's lock")
        assert(versionedDelegates, "writeVersioned delegates to writeVersionedWith")
        assert(versionedLocked, "writeVersionedWith holds the tap's lock")
        assert(stateWriteLocked, "TapStateIO.write holds the tap's lock")
        assert(stateDeleteLocked, "TapStateIO.delete holds the tap's lock")
    }

    test("two versioned writes of one tap get different version numbers") {
        val name = "upd-versioned"
        val store = new Store(tap(name))
        val versions = new ConcurrentHashMap[Int, EntityVersion]()
        versions.put(4, EntityVersion(key = name + "|4", entityName = name, version = 4, config = "{}"))
        @volatile var rendezvous = new CountDownLatch(2)
        val latest: String => Int = _ => {
            val r = rendezvous
            r.countDown()
            r.await(750, TimeUnit.MILLISECONDS)
            versions.keySet().asScala.max
        }
        val append: EntityVersion => Unit = v => {
            val prior = versions.putIfAbsent(v.version, v)
            assert(prior == null, "version " + v.version + " appended twice")
        }
        val results = new CopyOnWriteArrayList[TapConfig]()
        val errors = runTogether(
            () => results.add(writeVersionedWith(tap(name).copy(description = "one"), "one", "ada", store.read, store.write, latest, append, _ => ())),
            () => results.add(writeVersionedWith(tap(name).copy(description = "two"), "two", "ada", store.read, store.write, latest, append, _ => ()))
        )
        assert(errors.isEmpty, errors.toString)
        assert(results.asScala.map(_.version).toSet == Set(5, 6), "each write gets its own number: " + results.asScala.map(_.version))
        assert(versions.keySet().asScala == Set(4, 5, 6), versions.keySet().toString)
        assert(store.stored(name).version == 6, "the stored tap is the later write: " + store.stored(name))
    }

    test("a status write whose re-read throws still writes the run's status") {
        val name = "upd-reread-throws"
        val held = tap(name).copy(lastRunStatus = "running")
        val store = new Store(held)
        store.failRead = true
        updateRunState(held, store.read, store.write)(runFieldsOf(finished(held)))
        // Decision 2's exception: the v1.64.0 fallback, the run's own copy with its status.
        assert(store.writes.asScala.toList == List(finished(held)), store.writes.toString)
        assert(store.stored(name).lastRunStatus == "success", "a tap is never left at running because the re-read failed")
    }

    // ================================================================ lock scope, lock order, slow store (Decisions 5, 7)

    test("two status writers of one tap started together (a run and a test stamp) both land") {
        val name = "upd-two-status"
        val held = tap(name).copy(lastRunStatus = "running")
        val store = new Store(held)
        store.waitMs = 750L
        store.rendezvous = new CountDownLatch(2)
        val stamp = held.copy(lastTestRunStatus = "failure", lastTestRunError = "boom", lastTestRunScriptId = null)
        val errors = runTogether(
            () => updateRunState(held, store.read, store.write)(runFieldsOf(finished(held))),
            () => updateRunState(held, store.read, store.write)(testFieldsOf(stamp))
        )
        assert(errors.isEmpty, errors.toString)
        val s = store.stored(name)
        assert(s.lastRunStatus == "success" && s.lastTestRunStatus == "failure" && s.lastTestRunError == "boom", s.toString)
    }

    test("a status write that arrives while the tap is being deleted waits, then writes nothing") {
        val name = "upd-delete-vs-status"
        val held = tap(name).copy(lastRunStatus = "running")
        val store = new Store(held)
        val deleting = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val statusRead = new CountDownLatch(1)
        val errors = new CopyOnWriteArrayList[Throwable]()
        // a delete: state and document removed under the tap's lock
        val d = daemon(
            try withTapLock(name) {
                    deleting.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    store.docs.remove(name)
                }
            catch { case e: Throwable => errors.add(e); deleting.countDown() }
        )
        assert(deleting.await(10, TimeUnit.SECONDS))
        assert(errors.isEmpty, errors.toString)
        store.onRead = () => statusRead.countDown()
        val s = daemon(
            try updateRunState(held, store.read, store.write)(runFieldsOf(finished(held)))
            catch { case e: Throwable => errors.add(e) }
        )
        assert(!statusRead.await(400, TimeUnit.MILLISECONDS), "the status write re-read the tap while its delete was in progress")
        release.countDown()
        d.join(10000)
        s.join(10000)
        assert(!d.isAlive && !s.isAlive)
        assert(errors.isEmpty, errors.toString)
        assert(store.writes.isEmpty && !store.docs.containsKey(name), "the deleted tap stays deleted: " + store.writes)
    }

    test("lock order: a tap writer never needs the catalog lock, so the catalog lock then a tap lock cannot deadlock (probe fails, never hangs)") {
        val name = "upd-lock-order"
        val held = tap(name).copy(lastRunStatus = "running")
        val store = new Store(held)
        val inside = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val catalogHeld = new CountDownLatch(1)
        val errors = new CopyOnWriteArrayList[Throwable]()
        store.onRead = () => {
            if (inside.getCount > 0) {
                inside.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        // X: a status write holding the tap's lock (paused inside it)
        val x = daemon(
            try updateRunState(held, store.read, store.write)(runFieldsOf(finished(held)))
            catch { case e: Throwable => errors.add(e); inside.countDown() }
        )
        assert(inside.await(10, TimeUnit.SECONDS), "the status write is inside the tap's lock")
        // Y: an owner change: the catalog lock, then the tap's lock
        val y = daemon(
            try CatalogOps.withCatalogLock {
                    catalogHeld.countDown()
                    updateStored(name, store.read, store.write)(_.copy(createdByKeyLabel = "new-agent"))
                }
            catch { case e: Throwable => errors.add(e); catalogHeld.countDown() }
        )
        assert(catalogHeld.await(10, TimeUnit.SECONDS))
        release.countDown()
        x.join(10000)
        y.join(10000)
        assert(!x.isAlive && !y.isAlive, "deadlock: a tap writer waited for the catalog lock while holding the tap's lock")
        assert(errors.isEmpty, errors.toString)
        val s = store.stored(name)
        assert(s.lastRunStatus == "success" && s.createdByKeyLabel == "new-agent", s.toString)
    }

    test("lock order is written on withTapLock, and the tap and state stores never take the catalog lock or a pipeline lock") {
        val io = source(TapConfigIOSrc)
        val state = source(TapStateIOSrc)
        for ((label, src) <- Seq("TapConfigIO" -> io, "TapStateIO" -> state)) {
            val catalogLock = src.contains("withCatalogLock")
            val pipelineLock = src.contains("withPipelineLock")
            assert(!catalogLock, label + " takes the catalog lock")
            assert(!pipelineLock, label + " takes a pipeline lock")
        }
        val at = io.indexOf("def withTapLock")
        assert(at > 0, "TapConfigIO.withTapLock")
        val doc = io.substring(io.lastIndexOf("/**", at), at).toLowerCase(java.util.Locale.ROOT)
        val catalogOrder = doc.contains("catalog lock")
        val pipelineOrder = doc.contains("pipeline lock")
        val twoTaps = doc.contains("two tap locks")
        assert(catalogOrder, "the doc comment of withTapLock states the order against the catalog lock")
        assert(pipelineOrder, "the doc comment of withTapLock states that a tap lock and a pipeline lock are never held together")
        assert(twoTaps, "the doc comment of withTapLock says never two tap locks")
    }

    test("writeVersioned releases the tap's lock before prune and script cleanup") {
        val name = "upd-versioned-prune"
        val store = new Store(tap(name))
        @volatile var lockFreeDuringCleanup: Option[Boolean] = None
        val cleanup: String => Unit = n => {
            assert(n == name)
            val acquired = new CountDownLatch(1)
            daemon(withTapLock(name) { acquired.countDown() })
            lockFreeDuringCleanup = Some(acquired.await(2, TimeUnit.SECONDS))
        }
        val saved = writeVersionedWith(tap(name).copy(description = "x"), "x", "ada", store.read, store.write, _ => 4, _ => (), cleanup)
        assert(saved.version == 5)
        assert(lockFreeDuringCleanup.contains(true), "prune and script cleanup ran while the tap's lock was held: " + lockFreeDuringCleanup)
    }

    test("a writer that waits more than 5 s for a tap's lock logs one WARN naming the tap and still writes (no timeout drops it)") {
        assert(lockWaitWarnMs == 5000L, "the slow-store WARN threshold is 5 s")
        val name = "upd-slow-store"
        val held = tap(name).copy(lastRunStatus = "running")
        val store = new Store(held)
        val holding = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val errors = new CopyOnWriteArrayList[Throwable]()
        val saved = lockWaitWarnMs
        setLockWaitWarnMs(100L)
        try capturing(Level.WARN, name) { c =>
                val h = daemon(
                    try withTapLock(name) { holding.countDown(); release.await(20, TimeUnit.SECONDS) }
                    catch { case e: Throwable => errors.add(e); holding.countDown() }
                )
                assert(holding.await(10, TimeUnit.SECONDS))
                val s = daemon(
                    try updateRunState(held, store.read, store.write)(runFieldsOf(finished(held)))
                    catch { case e: Throwable => errors.add(e) }
                )
                assert(c.seen.await(10, TimeUnit.SECONDS), "a WARN naming the tap after the wait threshold")
                assert(store.writes.isEmpty, "nothing written while the lock is held")
                assert(s.isAlive, "the waiting writer keeps waiting")
                release.countDown()
                h.join(10000)
                s.join(10000)
                assert(!h.isAlive && !s.isAlive)
                assert(errors.isEmpty, errors.toString)
                assert(store.writes.size == 1 && store.stored(name).lastRunStatus == "success", "the status write is not dropped: " + store.writes)
                assert(c.lines.size == 1, "one WARN per wait: " + c.lines)
            }
        finally setLockWaitWarnMs(saved)
    }

    // ================================================================ writeRunStateWith (signature kept, Decision 2)

    test("writeRunStateWith writes nothing for a tap that is no longer stored (Decision 2; replaces the v1.64.0 case in TapRunStateOwnerSpec)") {
        val held = tap("upd-wrs-deleted").copy(lastRunStatus = "success")
        val store = new Store()
        TapConfigIO.writeRunStateWith(held, store.read, store.write)
        assert(store.writes.isEmpty, store.writes.toString)
    }

    test("writeRunStateWith leaves a tap deleted and created again untouched (Decision 2; replaces the v1.64.0 case in TapRunStateOwnerSpec)") {
        val held = tap("upd-wrs-recreated")
        val recreated = TapConfig(name = held.name, description = "new", targetPipeline = null, createdAt = "2026-11-22 02:30:00")
        val store = new Store(recreated)
        TapConfigIO.writeRunStateWith(held, store.read, store.write)
        assert(store.writes.isEmpty && (store.stored(held.name) eq recreated), store.writes.toString)
    }

    test("writeRunStateWith writes only status fields: an edit stored during the run is kept") {
        val name = "upd-wrs-edit"
        val held = tap(name).copy(lastRunStatus = "running")
        val edited = held.copy(cronExpression = "0 0 * * * ?", description = "edited", catalog = "Ops", scriptPath = "tap-scripts/" + name + "_cccc3333.py")
        val store = new Store(edited)
        TapConfigIO.writeRunStateWith(finished(held), store.read, store.write)
        val s = store.stored(name)
        assert(s == testFields(finished(held), runFields(finished(held), edited)), s.toString)
    }

    test("writeRunStateWith whose re-read throws writes the tap as given (pin: passes today and after)") {
        val held = finished(tap("upd-wrs-throws"))
        val store = new Store(tap("upd-wrs-throws"))
        store.failRead = true
        TapConfigIO.writeRunStateWith(held, store.read, store.write)
        assert(store.writes.asScala.toList == List(held))
    }

    test("writeRunStateWith with nothing changed under it writes exactly the run's tap (pin: passes today and after)") {
        val held = tap("upd-wrs-same").copy(lastRunStatus = "running")
        val store = new Store(held)
        TapConfigIO.writeRunStateWith(finished(held), store.read, store.write)
        assert(store.writes.asScala.toList == List(finished(held)), store.writes.toString)
    }

    // ================================================================ review follow-ups (deferral, identity retry, updateVersioned, preview drop, drift pull)

    test("a versioned write inside an outer tap lock runs its cleanup once, after the outer lock is released") {
        val name = "upd-nested-cleanup"
        val store = new Store(tap(name))
        val runs = new AtomicInteger(0)
        @volatile var outerDone = false
        @volatile var lockFree: Option[Boolean] = None
        val cleanup: String => Unit = _ => {
            runs.incrementAndGet()
            assert(outerDone, "the cleanup ran inside the outer lock")
            val acquired = new CountDownLatch(1)
            daemon(withTapLock(name) { acquired.countDown() })
            lockFree = Some(acquired.await(2, TimeUnit.SECONDS))
        }
        TapConfigIO.withTapLock(name) {
            val saved = TapConfigIO.writeVersionedWith(tap(name).copy(description = "x"), "x", "ada", store.read, store.write, _ => 4, _ => (), cleanup)
            assert(saved.version == 5)
            assert(runs.get == 0, "the cleanup waits for the outer lock")
            outerDone = true
        }
        assert(runs.get == 1, "the cleanup runs exactly once: " + runs.get)
        assert(lockFree.contains(true), "the tap's lock was free during the cleanup")
    }

    test("a deferred cleanup still runs once when the outer body throws; its own failure is then logged, not thrown") {
        val name = "upd-nested-cleanup-throws"
        val store = new Store(tap(name))
        val runs = new AtomicInteger(0)
        val boom = new IllegalStateException("outer body failed")
        val thrown = intercept[IllegalStateException] {
            TapConfigIO.withTapLock(name) {
                TapConfigIO.writeVersionedWith(
                    tap(name),
                    "x",
                    "ada",
                    store.read,
                    store.write,
                    _ => 4,
                    _ => (),
                    _ => {
                        runs.incrementAndGet()
                        throw new RuntimeException("prune failed")
                    }
                )
                throw boom
            }
        }
        assert(thrown eq boom, "the body's failure is what the caller sees: " + thrown)
        assert(runs.get == 1, runs.get.toString)
        // with a body that succeeded, the cleanup's failure reaches the caller (as on v1.64.0)
        val e = intercept[RuntimeException] {
            TapConfigIO.withTapLock(name) {
                TapConfigIO.writeVersionedWith(tap(name), "x", "ada", store.read, store.write, _ => 4, _ => (), _ => throw new RuntimeException("prune failed"))
            }
        }
        assert(e.getMessage == "prune failed")
        // nothing is left queued for the next lock holder
        val later = new AtomicInteger(0)
        TapConfigIO.withTapLock(name) { later.incrementAndGet() }
        assert(later.get == 1 && runs.get == 1)
    }

    test("underTapLock computes an unknown identity outside the lock and retries; it gives up after three attempts") {
        val name = "upd-identity-retry"
        val computed = new CopyOnWriteArrayList[String]()
        val ids = new TapScriptIdentities(t => { computed.add(t.endpointUrl); Some("http:" + t.endpointUrl) })
        val http = TapConfig(name = name, description = "d", targetPipeline = null, scriptKind = "http", endpointUrl = "https://a.example/x")
        val attempts = new AtomicInteger(0)
        @volatile var computedUnderLock = false
        val once = TapScriptIdentities.underTapLock(name) {
            attempts.incrementAndGet()
            ids.known(http)
        }
        assert(once.contains(Some("http:https://a.example/x")), once.toString)
        assert(attempts.get == 2 && computed.size == 1, attempts.get + " attempts, computed " + computed)
        // the identity is computed while the tap's lock is free
        val ids2 = new TapScriptIdentities(t => {
            val acquired = new CountDownLatch(1)
            daemon(withTapLock(name) { acquired.countDown() })
            computedUnderLock = !acquired.await(2, TimeUnit.SECONDS)
            None
        })
        TapScriptIdentities.underTapLock(name)(ids2.known(http))
        assert(!computedUnderLock, "the identity was computed while the tap's lock was held")
        // a tap whose script keeps changing under the lock: None after three attempts
        val n = new AtomicInteger(0)
        val always = TapScriptIdentities.underTapLock(name) {
            ids.known(http.copy(endpointUrl = "https://a.example/v" + n.incrementAndGet()))
        }
        assert(always.isEmpty, always.toString)
        assert(n.get == TapScriptIdentities.Attempts && TapScriptIdentities.Attempts == 3, n.get.toString)
    }

    test("updateVersioned applies its change to the tap read under the lock and writes a version only when it changes something") {
        val name = "upd-versioned-delta"
        val store = new Store(tap(name).copy(description = "edited meanwhile"))
        val versioned = new CopyOnWriteArrayList[(TapConfig, String, String)]()
        val wv: (TapConfig, String, String) => TapConfig = (t, note, actor) => { versioned.add((t, note, actor)); store.write(t); t }
        val out = TapConfigIO.updateVersioned(name, "note", "ada", store.read, wv)(_.copy(catalog = "Ops"))
        assert(out.isDefined && versioned.size == 1, versioned.toString)
        val s = store.stored(name)
        assert(s.catalog == "Ops" && s.description == "edited meanwhile", s.toString)
        assert(versioned.get(0)._2 == "note" && versioned.get(0)._3 == "ada")
        // no change: no version
        assert(TapConfigIO.updateVersioned(name, "note", "ada", store.read, wv)(identity).isEmpty)
        assert(TapConfigIO.updateVersioned(name, "note", "ada", store.read, wv)(_.copy()).isEmpty)
        assert(versioned.size == 1)
        // a missing tap is not created
        assert(TapConfigIO.updateVersioned("upd-versioned-missing", "n", "a", store.read, wv)(_ => tap("upd-versioned-missing")).isEmpty)
        assert(!store.docs.containsKey("upd-versioned-missing") && versioned.size == 1)
    }

    test("a versioned write whose version append fails still drops the held test preview") {
        val name = "upd-preview-drop"
        val http = TapConfig(name = name, description = "d", targetPipeline = null, scriptKind = "http", endpointUrl = "https://feed.example.org/x")
        val rows = new com.google.gson.JsonArray()
        val row = new com.google.gson.JsonObject()
        row.addProperty("id", "1")
        rows.add(row)
        TapTestPreviewCache.put(http, rows, jl("id"), 1, recordsTruncated = false, testLimit = 20, scriptId = Some("http:" + http.endpointUrl))
        assert(TapTestPreviewCache.get(http, 20).isDefined, "the preview is held")
        val store = new Store(http)
        intercept[RuntimeException] {
            TapConfigIO.writeVersionedWith(
                http.copy(secretName = "other"),
                "x",
                "ada",
                store.read,
                store.write,
                _ => 1,
                _ => throw new RuntimeException("append failed"),
                _ => ()
            )
        }
        assert(store.stored(name).secretName == "other", "the definition was written")
        assert(TapTestPreviewCache.get(http, 20).isEmpty, "rows of the old definition are no longer held")
    }

    test("a drift pull never moves the pin back over a script stored while it read the repository") {
        val name = "upd-drift"
        val pulled = tap(name).copy(scriptPath = null, scriptStorage = "github", scriptRepoPath = "datris-taps/" + name + ".py", scriptCommitSha = "aaa")
        val versioned = new CopyOnWriteArrayList[TapConfig]()
        def wv(store: Store): (TapConfig, String, String) => TapConfig = (t, _, _) => { versioned.add(t); store.write(t); t }
        // a script store repointed the tap at a newer commit meanwhile
        val newer = new Store(pulled.copy(scriptCommitSha = "ccc", description = "fixed"))
        val moved = TapConfigIO.updateVersioned(name, "pull", "ada", newer.read, wv(newer))(ai.datris.api.CodeRepoAPIController.driftPullDelta(pulled, "bbb"))
        assert(moved.isEmpty && versioned.isEmpty, "the pin was moved back: " + versioned)
        assert(newer.stored(name).scriptCommitSha == "ccc")
        // a moved repository path, a move to built-in storage, a recreated tap: not written either
        for (
            now <- Seq(
                pulled.copy(scriptRepoPath = "datris-taps/other.py"),
                pulled.copy(scriptStorage = "minio", scriptPath = "tap-scripts/" + name + "_1a2b3c4d.py"),
                pulled.copy(createdAt = "2026-11-30 09:00:00")
            )
        ) {
            val s = new Store(now)
            assert(TapConfigIO.updateVersioned(name, "pull", "ada", s.read, wv(s))(ai.datris.api.CodeRepoAPIController.driftPullDelta(pulled, "bbb")).isEmpty)
        }
        assert(versioned.isEmpty, versioned.toString)
        // an edit that left the reference alone: the pin moves and the edit is kept
        val edited = new Store(pulled.copy(description = "edited", enabled = false))
        val out = TapConfigIO.updateVersioned(name, "pull", "ada", edited.read, wv(edited))(ai.datris.api.CodeRepoAPIController.driftPullDelta(pulled, "bbb"))
        assert(out.isDefined && edited.stored(name).scriptCommitSha == "bbb" && edited.stored(name).description == "edited" && !edited.stored(name).enabled)
    }

    // ================================================================ plans/stories/tap-definition-writes-serialised.md, PART 1
    // The two new TapConfigIO writers over this spec's Store and rendezvous:
    // createVersionedWith (Decision 4) and updateIfSame (Decision 3), shapes in
    // TapDefinitionWritesReflect. Unserialised, both writers read the same
    // stored tap; serialised, the second reads the first's write.

    test("two creates of one name started together: one writes version 1 and records its creator, the other writes nothing") {
        val name = "upd-create-race"
        val store = new Store()
        store.waitMs = 750L
        store.rendezvous = new CountDownLatch(2)
        val versions = new ConcurrentHashMap[Int, EntityVersion]()
        val appended = new AtomicInteger(0)
        val results = new ConcurrentHashMap[String, Option[TapConfig]]()
        def create(who: String): () => Unit = () => {
            val t = TapConfig(name = name, description = "by " + who, targetPipeline = null, createdByKeyLabel = who, createdAt = "2026-12-01 09:00:00")
            results.put(
                who,
                TapScriptAuthor.by((who, "key")) {
                    TapDefinitionWritesReflect.createVersionedWith(
                        t,
                        "created",
                        who,
                        store.read,
                        store.write,
                        _ => if (versions.isEmpty) 0 else versions.keySet().asScala.max,
                        v => { appended.incrementAndGet(); versions.put(v.version, v); () },
                        _ => ()
                    )
                }
            )
        }
        val errors = runTogether(create("agent-a"), create("agent-b"))
        assert(errors.isEmpty, errors.toString)
        val won = results.asScala.collect { case (who, Some(_)) => who }.toList
        assert(won.size == 1, "exactly one create is written: " + results)
        val s = store.stored(name)
        assert(s.createdByKeyLabel == won.head && (s.scriptAuthor, s.scriptAuthorKind) == (won.head, "key"), s.toString)
        assert(
            store.writes.size == 1 && appended.get == 1 && versions.keySet().asScala == Set(1),
            "the loser wrote and recorded nothing: " + store.writes + " " + versions.keySet()
        )
    }

    test("a catalog move (updateIfSame) and a run's status write started together both land") {
        val name = "upd-member-vs-status"
        val held = tap(name).copy(lastRunStatus = "running")
        val store = new Store(held)
        store.waitMs = 750L
        store.rendezvous = new CountDownLatch(2)
        val moved = new java.util.concurrent.atomic.AtomicReference[Either[String, Unit]]()
        val errors = runTogether(
            () => updateRunState(held, store.read, store.write)(runFieldsOf(finished(held))),
            () =>
                moved.set(TapDefinitionWritesReflect.updateIfSame(name, held, store.read)(_.catalog == "Sales")(t => store.write(t.copy(catalog = "Revenue"))))
        )
        assert(errors.isEmpty, errors.toString)
        assert(moved.get == Right(()), String.valueOf(moved.get))
        val s = store.stored(name)
        assert(s.catalog == "Revenue" && s.lastRunStatus == "success" && s.lastRunRecordCount == 12, "both the move and the status are stored: " + s)
    }
}
