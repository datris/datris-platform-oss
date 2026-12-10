package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.gson.Gson
import ai.datris.model.{TapConfig, DatrisEnvironment, EntityVersion}
import org.slf4j.{Logger, LoggerFactory}

import java.util.concurrent.{ConcurrentHashMap, TimeUnit}
import java.util.concurrent.locks.ReentrantLock

object TapConfigIO {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    /** One lock per tap name, for writes of that tap's stored document and
      * its state row within this JVM (plans/stories/tap-writes-serialised.md).
      * As with the pipeline locks, entries are never removed (one small lock
      * per distinct tap name this process has written); keyed by tap name. */
    private val tapLocks = new ConcurrentHashMap[String, ReentrantLock]()

    /** A wait for a tap's lock longer than this logs one WARN naming the tap,
      * then keeps waiting: no timeout ever drops a write. */
    @volatile private[util] var lockWaitWarnMs: Long = 5000L

    /** Run `body` holding the lock of tap `tapName`. Reentrant.
      *
      * Lock order, which every caller keeps:
      *  - the catalog lock, then ONE tap lock; never the catalog lock while
      *    holding a tap lock;
      *  - never two tap locks at once;
      *  - never a tap lock and a pipeline lock together, in either order (a
      *    tap save only reads its pipeline).
      * An operation over many taps (catalog rename and detach, the
      * pipeline-rename repoint) takes the catalog lock once, then one tap
      * lock at a time ([[updateIfSame]]), releasing each before the next; a
      * member that changed since it was checked is reported, not written.
      * Inside it: config-DB reads and writes of that tap's document, its
      * version rows and its state row only. No object-store read, no
      * repository, model or vault call, no audit write: compute those first
      * and pass the results in.
      *
      * A wait longer than [[lockWaitWarnMs]] (a slow config DB holding
      * another writer of the same tap) logs one WARN naming the tap and keeps
      * waiting; other taps and all reads are unaffected. */
    def withTapLock[T](tapName: String)(body: => T): T = {
        val name = String.valueOf(tapName)
        val lock = tapLocks.computeIfAbsent(name, _ => new ReentrantLock())
        if (!lock.tryLock()) {
            val acquired =
                try lock.tryLock(lockWaitWarnMs, TimeUnit.MILLISECONDS)
                catch {
                    case _: InterruptedException =>
                        Thread.currentThread().interrupt()
                        false
                }
            if (!acquired) {
                logger.warn(
                    "Waited more than " + lockWaitWarnMs + " ms for the write lock of tap '" + name +
                        "' (another writer of this tap is slow, e.g. a slow config DB); still waiting"
                )
                lock.lock()
            }
        }
        depth.set(depth.get + 1)
        var finished = false
        try {
            val result = body
            finished = true
            result
        } finally {
            lock.unlock()
            depth.set(depth.get - 1)
            if (depth.get == 0) runDeferred(rethrow = finished)
        }
    }

    /** How many [[withTapLock]] bodies this thread is inside. */
    private val depth: ThreadLocal[Int] = ThreadLocal.withInitial[Int](() => 0)

    /** Work this thread put off until it holds no tap lock ([[afterTapLocks]]). */
    private val deferred: ThreadLocal[java.util.ArrayList[() => Unit]] =
        ThreadLocal.withInitial[java.util.ArrayList[() => Unit]](() => new java.util.ArrayList[() => Unit]())

    /** Run `action` now when this thread holds no tap lock, else as soon as it
      * releases the last one: store work that may not run under a tap lock
      * (object-store reads, the tap listing), such as a versioned write's
      * prune and script cleanup when that write is made inside a caller's
      * [[withTapLock]]. A failure is thrown to the caller, unless the locked
      * body itself failed (then it is logged). */
    private[util] def afterTapLocks(action: () => Unit): Unit =
        if (depth.get > 0) deferred.get.add(action) else action()

    private def runDeferred(rethrow: Boolean): Unit = {
        val list = deferred.get
        var first: Throwable = null
        while (!list.isEmpty) {
            val action = list.remove(0)
            try action()
            catch {
                case scala.util.control.NonFatal(e) =>
                    if (first == null) first = e
                    logger.warn("Tap store follow-up after a write failed: " + e.getMessage)
            }
        }
        if (first != null && rethrow) throw first
    }

    private def realRead: String => TapConfig = n => read(DatrisEnvironment.current.tapTableName, n)
    private def realWrite: TapConfig => Unit = t => write(t)

    private def differs(a: TapConfig, b: TapConfig): Boolean = {
        val gson = new Gson
        gson.toJson(a) != gson.toJson(b)
    }

    /** Read-modify-write of one stored tap, serialised per tap name: under
      * [[withTapLock]] the stored tap is read fresh, `f` is applied to it and
      * the result is written only when its content (the serialised JSON)
      * differs. A missing tap (`read` returns null) is left missing and `f`
      * is not called; a null result writes nothing. `read` and `write`
      * default to the real store. */
    def updateStored(tapName: String, read: String => TapConfig = realRead, write: TapConfig => Unit = realWrite)(f: TapConfig => TapConfig): Unit =
        withTapLock(tapName) {
            val stored = read(tapName)
            if (stored != null) {
                val updated = f(stored)
                if (updated != null && (updated ne stored) && differs(updated, stored)) write(updated)
            }
        }

    /** [[updateStored]] for a definition edit: under [[withTapLock]] the
      * stored tap is read fresh, `f` applied, and the result written with
      * [[writeVersioned]] when it differs (a new version; prune and script
      * cleanup run after the lock is released). A missing tap is left missing
      * and `f` is not called; a null or unchanged result writes nothing.
      * Some(the written tap) when written. */
    def updateVersioned(
        tapName: String,
        changeNote: String,
        actor: String,
        read: String => TapConfig = realRead,
        writeVersioned: (TapConfig, String, String) => TapConfig = (t, n, a) => TapConfigIO.writeVersioned(t, n, a)
    )(f: TapConfig => TapConfig): Option[TapConfig] =
        withTapLock(tapName) {
            val stored = read(tapName)
            if (stored == null) None
            else {
                val updated = f(stored)
                if (updated != null && (updated ne stored) && differs(updated, stored)) Some(writeVersioned(updated, changeNote, actor))
                else None
            }
        }

    /** A run, test or rehearsal status write (Decision 2 of
      * plans/stories/tap-writes-serialised.md). Under [[withTapLock]] the tap
      * is re-read by name: when the stored tap is the same tap as `tap`
      * ([[sameTap]]), `delta` (the writer's own fields only) is applied to it
      * and the result written when it differs, so every edit stored while the
      * run or test held its copy is kept. When nothing is stored (the tap was
      * deleted) or a different tap of the same name is stored (deleted and
      * created again), nothing is written and one INFO line says so. A
      * re-read that throws writes `delta(tap)`: a tap left at "running" is
      * never scheduled again. */
    def updateRunState(tap: TapConfig, read: String => TapConfig = realRead, write: TapConfig => Unit = realWrite)(delta: TapConfig => TapConfig): Unit = {
        if (tap == null) return
        withTapLock(tap.name) {
            val live: Either[Throwable, TapConfig] =
                try Right(read(tap.name))
                catch { case scala.util.control.NonFatal(e) => Left(e) }
            live match {
                case Left(e) =>
                    logger.warn("Tap '" + tap.name + "': re-read before the status write failed (" + e.getMessage + "); writing the run's copy")
                    write(delta(tap))
                case Right(null) =>
                    logger.info("Tap '" + tap.name + "' is no longer stored: its status write is skipped (the tap stays deleted)")
                case Right(stored) if !sameTap(tap, stored) =>
                    logger.info("Tap '" + tap.name + "' was deleted and created again since the run or test started: its status write is skipped")
                case Right(stored) =>
                    val updated = delta(stored)
                    if (updated != null && (updated ne stored) && differs(updated, stored)) write(updated)
            }
        }
    }

    /** The delta that sets a run's own fields from `src`: every `lastRun*`
      * field (the running mark's `lastRunInstance` included) and
      * `retryCount`. Nothing else. */
    def runFieldsOf(src: TapConfig): TapConfig => TapConfig =
        (t: TapConfig) =>
            t.copy(
                lastRunStatus = src.lastRunStatus,
                lastRunTime = src.lastRunTime,
                lastRunRecordCount = src.lastRunRecordCount,
                lastRunError = src.lastRunError,
                lastRunDataType = src.lastRunDataType,
                lastRunColumns = src.lastRunColumns,
                lastRunTrigger = src.lastRunTrigger,
                lastRunRetrySafe = src.lastRunRetrySafe,
                lastRunUsedCallback = src.lastRunUsedCallback,
                retryCount = src.retryCount,
                lastRunInstance = src.lastRunInstance
            )

    /** The delta that sets the seven `lastTestRun*` fields from `src`. */
    def testFieldsOf(src: TapConfig): TapConfig => TapConfig =
        (t: TapConfig) =>
            t.copy(
                lastTestRunStatus = src.lastTestRunStatus,
                lastTestRunTime = src.lastTestRunTime,
                lastTestRunRecordCount = src.lastTestRunRecordCount,
                lastTestRunError = src.lastTestRunError,
                lastTestRunDataType = src.lastTestRunDataType,
                lastTestRunColumns = src.lastTestRunColumns,
                lastTestRunScriptId = src.lastTestRunScriptId
            )

    /** Every server-owned field of `src` (run and test status, `retryCount`,
      * owner and creation time, the recorded script author and its kind):
      * what a save takes from the fresh stored tap rather than from its body.
      * A code change records a new author only through
      * [[TapScriptAuthor.settle]] in [[writeVersionedWith]]. */
    def serverOwnedOf(src: TapConfig): TapConfig => TapConfig =
        (t: TapConfig) =>
            (runFieldsOf(src) andThen testFieldsOf(src))(t).copy(
                createdByKeyLabel = src.createdByKeyLabel,
                createdAt = src.createdAt,
                scriptAuthor = src.scriptAuthor,
                scriptAuthorKind = src.scriptAuthorKind
            )

    def readAll(tableName: String): List[TapConfig] = {
        val tapNames = NoSQLDbUtil.getItemsKeysByKeyName(tableName, "name")
        tapNames.map(name => read(tableName, name))
    }

    /** Every stored tap of the current environment (the tap listing the
      * script ownership rules read). Throws when the listing or any tap
      * cannot be read, so a caller keeping files on failure keeps them. */
    def listing(): Seq[TapConfig] = readAll(DatrisEnvironment.current.tapTableName).filter(_ != null)

    def read(tableName: String, tapName: String): TapConfig = {
        val json = NoSQLDbUtil.getItemJSON(tableName, "name", tapName, "value").orNull
        if (json != null) {
            val gson = new Gson
            val config = gson.fromJson(json, classOf[TapConfig])
            // Gson does NOT honor Scala case-class default values: a pre-versioning
            // doc with no `version` field deserializes to the primitive zero (0),
            // not the `= 1` default. Normalize so untouched taps read as version 1,
            // consistent with the v1 the lazy seed records on first edit.
            if (config != null && config.version <= 0) config.copy(version = 1) else config
        } else
            null
    }

    /** Blind replace of the stored document, under the tap's lock so it never
      * lands in the middle of an [[updateStored]] or a status write. */
    def write(tapConfig: TapConfig): Unit =
        withTapLock(tapConfig.name) {
            val gson = new Gson
            val json = gson.toJson(tapConfig)
            NoSQLDbUtil.putItemJSON(DatrisEnvironment.current.tapTableName, "name", tapConfig.name, "value", json)
        }

    /** `toWrite` with `live`'s owner (`createdByKeyLabel`) when `live` is
      * the same tap ([[sameTap]]) and its owner differs; otherwise `toWrite`
      * itself. A tap deleted and created again under the same name while a
      * run held the earlier one is not the same tap: the run's copy is
      * written unchanged. Nothing else is taken from `live`. Pure. */
    def keepLiveOwner(toWrite: TapConfig, live: TapConfig): TapConfig =
        if (toWrite == null || live == null || !sameTap(toWrite, live) || live.createdByKeyLabel == toWrite.createdByKeyLabel) toWrite
        else toWrite.copy(createdByKeyLabel = live.createdByKeyLabel)

    /** True when `a` and `b` are the same stored tap: equal creation times
      * (`createdAt`), a missing or blank time on both sides counting as
      * equal (taps stored before creation times were recorded). */
    def sameTap(a: TapConfig, b: TapConfig): Boolean = {
        def created(t: TapConfig): Option[String] = Option(t.createdAt).map(_.trim).filter(_.nonEmpty)
        a != null && b != null && created(a) == created(b)
    }

    /** A run or test status write of `tap` as a whole (signature kept from
      * v1.62.0): now [[updateRunState]] with the delta "every status field of
      * `tap`" (its run fields and its test fields). Edits stored since the run
      * or test started, the owner included, are kept; a tap no longer stored,
      * or deleted and created again, is not written; a re-read that throws
      * writes `tap` as given. */
    def writeRunStateWith(tap: TapConfig, read: String => TapConfig, write: TapConfig => Unit): Unit =
        updateRunState(tap, read, write)(runFieldsOf(tap) andThen testFieldsOf(tap))

    /** [[writeRunStateWith]] over the live tap store. */
    def writeRunState(tap: TapConfig): Unit = writeRunStateWith(tap, realRead, realWrite)

    /** Definition-edit write: persists the live config AND appends an immutable
      * snapshot to `<env>-tap-version`. Use ONLY from create/update controller
      * paths — NOT from TapRunner status churn (that must stay on plain `write`,
      * or every cron tick would mint a bogus version).
      *
      * On the first versioned write for a tap that predates versioning, the
      * pre-edit config is lazily seeded as version 1 so the "before" state is
      * preserved. Returns the persisted config carrying its new `version`. */
    def writeVersioned(tapConfig: TapConfig, changeNote: String, actor: String): TapConfig = {
        val env = DatrisEnvironment.current
        val versionTable = env.tapVersionTableName
        val versioned = writeVersionedWith(
            tapConfig,
            changeNote,
            actor,
            readTap = n => read(env.tapTableName, n),
            write = t => TapConfigIO.write(t),
            latestVersion = n => EntityVersionIO.latestVersion(versionTable, n),
            append = v => EntityVersionIO.append(versionTable, v),
            // Retention cap: prune old snapshots and GC their now-unreferenced
            // scripts: only script objects no stored tap references that are this
            // tap's own or were written under a name no stored tap has (the live
            // listing is read only when such an object is pruned).
            afterWrite = n => TapScriptGenerator.deleteTapScripts(n, EntityVersionIO.prune(versionTable, n, env.versionCap), allTaps = () => listing())
        )
        versioned
    }

    /** [[writeVersioned]] made create-if-absent (plans/stories/tap-definition-writes-serialised.md,
      * Decision 4) over the live store: None, with nothing written, when a
      * tap of that name is stored by the time the tap's lock is held. */
    def createVersioned(tapConfig: TapConfig, changeNote: String, actor: String): Option[TapConfig] = {
        val env = DatrisEnvironment.current
        val versionTable = env.tapVersionTableName
        createVersionedWith(
            tapConfig,
            changeNote,
            actor,
            readTap = n => read(env.tapTableName, n),
            write = t => TapConfigIO.write(t),
            latestVersion = n => EntityVersionIO.latestVersion(versionTable, n),
            append = v => EntityVersionIO.append(versionTable, v),
            afterWrite = n => TapScriptGenerator.deleteTapScripts(n, EntityVersionIO.prune(versionTable, n, env.versionCap), allTaps = () => listing())
        )
    }

    /** [[writeVersioned]] over seams. The read of the stored tap, the latest
      * version number, the lazy seed, the write and the snapshot append run
      * under [[withTapLock]], so two versioned writes of one tap never share
      * a version number and no status write lands between them. `afterWrite`
      * (production: prune and script cleanup, which read the object store and
      * list every tap) runs after the lock is released. */
    def writeVersionedWith(
        tapConfig: TapConfig,
        changeNote: String,
        actor: String,
        readTap: String => TapConfig,
        write: TapConfig => Unit,
        latestVersion: String => Int,
        append: EntityVersion => Unit,
        afterWrite: String => Unit
    ): TapConfig = {
        val env = DatrisEnvironment.current
        val versioned = withTapLock(tapConfig.name) {
            val gson = new Gson
            val now = timestamp(env)

            val existing = readTap(tapConfig.name)
            var baseVersion = latestVersion(tapConfig.name)

            // Lazy seed: no snapshots yet but a pre-edit config exists → snapshot it.
            if (baseVersion == 0 && existing != null) {
                val seedVersion = if (existing.version > 0) existing.version else 1
                append(
                    EntityVersion(
                        key = EntityVersionIO.docKey(tapConfig.name, seedVersion),
                        entityName = tapConfig.name,
                        version = seedVersion,
                        config = gson.toJson(existing),
                        scriptPath = existing.scriptPath,
                        changeNote = "(seeded from pre-versioning state)",
                        createdAt = if (existing.updatedAt != null) existing.updatedAt else now,
                        createdBy = "system"
                    )
                )
                baseVersion = seedVersion
            }

            val nextVersion = baseVersion + 1
            // Who last changed the code (plans/stories/tap-script-author-field.md):
            // decided here, on the tap re-read under the lock, for every
            // versioned write; the pair travels in the version snapshot.
            val v = TapScriptAuthor.settle(existing, TapScriptAuthor.requestStamped(tapConfig), changeNote, actor).copy(version = nextVersion)
            write(v)
            // A definition save (secret, packages, type, script, ...) may change what
            // the tap produces: rows held from an earlier test no longer vouch for it.
            // Dropped at once after the document write, so a failing append, prune
            // or script cleanup still drops it. Plain `write` (test stamps, status
            // churn) must NOT drop, or a test followed by propose_pipeline_schema
            // would never reuse.
            // A take-over (TapLastEditor.TakeOverNote) changes no definition.
            if (changeNote != TapLastEditor.TakeOverNote) TapTestPreviewCache.drop(tapConfig.name)
            append(
                EntityVersion(
                    key = EntityVersionIO.docKey(tapConfig.name, nextVersion),
                    entityName = tapConfig.name,
                    version = nextVersion,
                    config = gson.toJson(v),
                    scriptPath = v.scriptPath,
                    changeNote = changeNote,
                    createdAt = now,
                    createdBy = actor,
                    // The approver of the replayed request this version
                    // names as author (ai.datris.auth.VersionApproval); null
                    // outside one, so the row keeps v1.66.0's fields.
                    approvedBy = ai.datris.auth.VersionApproval.approvedByFor(actor)
                )
            )
            v
        }
        afterTapLocks(() => afterWrite(tapConfig.name))
        versioned
    }

    /** [[writeVersionedWith]] made create-if-absent (Decision 4 of
      * plans/stories/tap-definition-writes-serialised.md): under the tap's
      * lock the tap is read; when one of that name is stored the answer is
      * None and nothing is written, appended, settled or cleaned up.
      * Otherwise exactly what [[writeVersionedWith]] does (the script author
      * settled, `afterWrite` once the lock is released): Some(the written tap). */
    def createVersionedWith(
        tapConfig: TapConfig,
        changeNote: String,
        actor: String,
        readTap: String => TapConfig,
        write: TapConfig => Unit,
        latestVersion: String => Int,
        append: EntityVersion => Unit,
        afterWrite: String => Unit
    ): Option[TapConfig] =
        withTapLock(tapConfig.name) {
            if (readTap(tapConfig.name) != null) None
            else Some(writeVersionedWith(tapConfig, changeNote, actor, readTap, write, latestVersion, append, afterWrite))
        }

    /** One member of a multi-tap operation (catalog rename and detach, the
      * pipeline-rename repoint), Decision 3 of
      * plans/stories/tap-definition-writes-serialised.md. Under the tap's
      * lock the tap is read again: nothing stored is Left("missing"); a
      * different tap of that name ([[sameTap]] false) is Left("replaced");
      * another owner than `expected`'s, or `still` false on the stored tap,
      * is Left("changed"); otherwise `write` runs on the tap read under the
      * lock, inside the lock, and its result is Right. Callers hold the
      * catalog lock (or none) and take one tap at a time: never two tap
      * locks. `read` defaults to the live store. */
    def updateIfSame[T](tapName: String, expected: TapConfig, read: String => TapConfig = realRead)(still: TapConfig => Boolean)(
        write: TapConfig => T
    ): Either[String, T] =
        withTapLock(tapName) {
            val stored = read(tapName)
            if (stored == null) Left("missing")
            else if (!sameTap(expected, stored)) Left("replaced")
            else if (stored.createdByKeyLabel != expected.createdByKeyLabel || !still(stored)) Left("changed")
            else Right(write(stored))
        }

    /** Delete the stored document, under the tap's lock. */
    def delete(tableName: String, tapName: String): Unit =
        withTapLock(tapName) {
            NoSQLDbUtil.deleteItemJSON(tableName, "name", tapName)
        }

    private def timestamp(env: DatrisEnvironment): String = {
        val sdf = new java.text.SimpleDateFormat(env.dateFormat)
        sdf.setTimeZone(java.util.TimeZone.getTimeZone(env.dateTimezone))
        sdf.format(new java.util.Date())
    }
}
