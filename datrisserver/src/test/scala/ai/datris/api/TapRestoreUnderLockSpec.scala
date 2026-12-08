package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{APIKeyValidator, SecretNames, TapConfigIO, TapDefinitionWritesReflect, TapLockProbe, TapScriptAuthorWorld}
import ai.datris.util.InMemoryUserDb.grants
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import java.util.concurrent.{CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: Tap restore, revert, catalog and pipeline renames, and create no
  * longer undo a concurrent change (plans/stories/tap-definition-writes-serialised.md),
  * PART 1, N1 (version restore), Decision 1, Acceptance block
  * `TapRestoreUnderLockSpec`.
  *
  * Driven through the restore's own entry point
  * (`TapAPIController.restoreTapInternal`, the save core) over the REAL
  * `TapConfigIO.writeVersionedWith` ([[TapScriptAuthorWorld]]: the tap lock
  * and `TapScriptAuthor.settle` run as in production). The gap W is opened
  * deterministically: the restore's check read (the first `io.readTap` it
  * makes without holding the tap's lock, under the catalog lock) runs
  * another writer of the same tap to completion before it returns, i.e. a
  * run status, a save or a create that lands between the check and the
  * write. Nothing sleeps to win a race.
  *
  * What the implementation must do (Decision 1): keep the re-check
  * (`tapRestoreRecheck`, pipeline reads, grants) where it is, on `fresh`
  * under the catalog lock; then inside `TapConfigIO.withTapLock(name)`
  * re-read through `io.readTap` (`locked`) and write
  * `tapRestoreWriteConfig(stamped, locked)` through `io.writeVersioned` only
  * when `EntityVersionAPIController.sameRestoreTarget(fresh, locked)`;
  * otherwise 409 `restoreConflict`, nothing written. New pure seam:
  * {{{ object EntityVersionAPIController { def sameRestoreTarget(checked: TapConfig, locked: TapConfig): Boolean } }}}
  * (both null, or `sameTap`, `sameTapGuardState` and the same `targetPipeline`).
  *
  * Script author (plans/stories/tap-script-author-field.md, built): the
  * restore keeps the live pair and `settle` records the restorer only when
  * the restored code differs; the platform keeps the pair. Pinned below on
  * the converted write. */
class TapRestoreUnderLockSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv().copy(useApiKeys = false)
    private var savedValues: DatrisEnvironment = _
    private var savedScope: Option[String] = None

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(env)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
        savedScope = sys.props.get(SecretNames.TapScopeProperty)
        sys.props(SecretNames.TapScopeProperty) = "tap"
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        savedScope match {
            case Some(v) => sys.props(SecretNames.TapScopeProperty) = v
            case None => sys.props -= SecretNames.TapScopeProperty
        }
        ScopeDenialFixtures.install(savedValues)
    }

    // ---------------------------------------------------------------- fixtures

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](xs.asJava)

    private val Script = "def fetch():\n    return [{'a': 1}]"
    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")
    private val revOrders = PipelineConfig(name = "rev-orders", catalog = "Sales", createdByKeyLabel = "session:ada")

    private def ownPath(name: String, hex: String): String = "tap-scripts/" + name + "_" + hex + ".py"

    /** The live tap: a run in progress, a recorded script author. */
    private def live(name: String): TapConfig = TapConfig(
        name = name,
        description = "live",
        scriptPath = ownPath(name, "aaaa1111"),
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        createdAt = "2026-01-01 00:00:00",
        updatedAt = "2026-11-30 08:00:00",
        version = 4,
        enabled = true,
        packages = jl("requests"),
        lastRunStatus = "running",
        lastRunTime = "2026-12-01 09:00:00",
        lastRunTrigger = "cron",
        retryCount = 1,
        scriptAuthor = "rag-k",
        scriptAuthorKind = "key"
    )

    /** Version 3 of the tap: another description, same script. */
    private def snap(name: String): TapConfig = live(name).copy(description = "restored", version = 3, lastRunStatus = "success", retryCount = 0)

    /** The run's outcome that lands in W. */
    private def finished(t: TapConfig): TapConfig =
        t.copy(lastRunStatus = "success", lastRunTime = "2026-12-01 09:05:00", lastRunRecordCount = 12, lastRunError = null, retryCount = 0)

    private val hidden: ResponseEntity[String] = ResponseEntity.status(404).body[String]("{\"error\": \"No version 3\"}")

    private def req(rk: ResolvedKey): HttpServletRequest = ScopeDenialFixtures.request(rk, "POST", "/api/v1/tap/version/restore")._1
    private def authOff: HttpServletRequest = req(null)

    /** One tap store and version store behind the real writer; the save
      * core's reads go through `readTap`, which records whether the tap's
      * lock was held and runs `onCheckRead` once, at the first read made
      * without the tap's lock (the restore's check read), after reading. */
    private class World(initial: TapConfig*) {
        val world = new TapScriptAuthorWorld
        initial.foreach(world.put)
        val files: mutable.Map[String, String] = mutable.Map.empty
        initial.foreach(t => files(t.scriptPath) = Script)
        val events = new CopyOnWriteArrayList[(String, Boolean)]()
        @volatile var onCheckRead: () => Unit = () => ()
        private val fired = new AtomicBoolean(false)
        def readTap(n: String): TapConfig = {
            val held = TapLockProbe.tapHeld(n)
            events.add(("readTap", held))
            val t = world.tap(n)
            if (!held && fired.compareAndSet(false, true)) onCheckRead()
            t
        }
        val io: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
            readTap = n => readTap(n),
            readPipeline = n => {
                events.add(("readPipeline", TapLockProbe.tapsHeld.nonEmpty))
                Seq(salesOrders, revOrders).find(_.name == n).orNull
            },
            secretType = _ => None,
            scriptExists = t => t.scriptPath != null && files.contains(t.scriptPath),
            readScript = t => files.get(t.scriptPath),
            loadAll = () => (world.taps.synchronized(world.taps.values.toList), Seq(salesOrders, revOrders)),
            writeVersioned = (t, note, actor) => world.versioned(t, note, actor),
            secretOwner = _ => None,
            repoPathPrefix = () => ""
        )
        def stored(n: String): TapConfig = world.tap(n)
        def versions(n: String): List[EntityVersion] = world.versionsOf(n)
    }

    private def restore(
        w: World,
        name: String,
        snapshot: TapConfig,
        liveTap: TapConfig,
        request: HttpServletRequest = authOff
    ): Either[ResponseEntity[String], TapConfig] =
        new TapAPIController().restoreTapInternal(
            EntityVersionAPIController.tapRestoreCandidate(name, snapshot, liveTap),
            liveTap,
            3,
            hidden,
            request,
            w.io
        )

    /** Run `body` on another thread to completion (the restore thread holds
      * no tap lock while it waits; a writer that cannot finish is a failure,
      * not a hang). */
    private def landsNow(body: => Unit): Unit = {
        val done = new CountDownLatch(1)
        val err = new java.util.concurrent.atomic.AtomicReference[Throwable]()
        val t = new Thread(() =>
            try body
            catch { case e: Throwable => err.set(e) }
            finally done.countDown()
        )
        t.setDaemon(true)
        t.start()
        assert(done.await(10, TimeUnit.SECONDS), "the concurrent writer could not finish while the restore held only the catalog lock")
        if (err.get != null) throw err.get
    }

    private def putFn(w: World): TapConfig => Unit = t => { w.world.put(t); () }

    private def ok(r: Either[ResponseEntity[String], TapConfig]): TapConfig = {
        assert(r.isRight, r.left.toOption.map(e => e.getStatusCode + " " + e.getBody).toString)
        r.right.get
    }

    private def conflict(r: Either[ResponseEntity[String], TapConfig], name: String): Unit = {
        assert(r.isLeft, "expected 409, got a write: " + r)
        val e = r.left.get
        assert(e.getStatusCode.value == 409, e.getStatusCode + " " + e.getBody)
        assert(e.getBody == TapAPIController.restoreConflict(name).getBody, e.getBody)
    }

    // ================================================================ Acceptance (TapRestoreUnderLockSpec)

    test("a run's final status that lands between a restore's check and its write is kept, and the restored definition is stored") {
        val n = "rst-status"
        val w = new World(live(n))
        val before = w.versions(n).size
        w.onCheckRead = () => landsNow(TapConfigIO.updateRunState(live(n), n2 => w.world.tap(n2), putFn(w))(TapConfigIO.runFieldsOf(finished(live(n)))))
        ok(restore(w, n, snap(n), live(n)))
        val s = w.stored(n)
        assert(s.description == "restored", "the restored definition is stored: " + s)
        assert(s.lastRunStatus == "success" && s.lastRunRecordCount == 12 && s.retryCount == 0, "the run's final status is kept: " + s)
        assert(s.lastRunTime == "2026-12-01 09:05:00", s.toString)
        // The live tap has no version rows yet (pre-versioning), so the writer's
        // lazy seed records its pre-edit state as v4; then exactly one restore version.
        assert(before == 0, "the World starts with no version rows")
        assert(
            w.versions(n).map(v => (v.version, v.changeNote)) == List((4, "(seeded from pre-versioning state)"), (5, "restored from version 3")),
            "the lazy seed and exactly one restore version: " + w.versions(n).map(v => (v.version, v.changeNote))
        )
        assert((s.scriptAuthor, s.scriptAuthorKind) == ("rag-k", "key"), "the platform's restore of the same code keeps the author pair: " + s)
    }

    test("a restore whose tap was moved to another catalog after its check answers 409 and writes nothing") {
        val n = "rst-moved"
        val w = new World(live(n))
        val before = w.versions(n)
        w.onCheckRead = () => landsNow(TapConfigIO.updateStored(n, n2 => w.world.tap(n2), putFn(w))(_.copy(catalog = "Other")))
        conflict(restore(w, n, snap(n), live(n)), n)
        assert(w.world.tapWrites.get == 0, "the restore wrote the tap")
        assert(w.versions(n) == before, "no version written: " + w.versions(n).map(_.changeNote))
        val s = w.stored(n)
        assert(s.catalog == "Other" && s.description == "live", "the move stands: " + s)
    }

    test("a restore whose tap was disabled after its check answers 409 and writes nothing") {
        val n = "rst-disabled"
        val w = new World(live(n))
        val before = w.versions(n)
        w.onCheckRead = () => landsNow(TapConfigIO.updateStored(n, n2 => w.world.tap(n2), putFn(w))(_.copy(enabled = false)))
        conflict(restore(w, n, snap(n), live(n)), n)
        assert(w.world.tapWrites.get == 0 && w.versions(n) == before, "nothing written")
        assert(!w.stored(n).enabled, "the tap someone just disabled stays disabled: " + w.stored(n))
    }

    test("a restore of a deleted tap answers 409 when a tap of that name was created meanwhile") {
        val n = "rst-recreated"
        val w = new World()
        w.files(ownPath(n, "aaaa1111")) = Script
        val created = TapConfig(
            name = n,
            description = "a new tap",
            targetPipeline = "rev-orders",
            catalog = "Sales",
            createdByKeyLabel = "other-agent",
            createdAt = "2026-12-01 09:01:00",
            version = 1,
            scriptAuthor = "other-agent",
            scriptAuthorKind = "key"
        )
        w.onCheckRead = () => landsNow(TapConfigIO.withTapLock(n) { w.world.put(created); () })
        conflict(restore(w, n, snap(n), null), n)
        assert(w.world.tapWrites.get == 0, "the restore wrote the tap")
        assert(w.stored(n) == created, "the new tap stands, owner and author included: " + w.stored(n))
        assert(w.versions(n).isEmpty, "no version written: " + w.versions(n))
    }

    test("a restore reads no pipeline and checks no grant while it holds the tap's lock") {
        // A restricted session: its guard and re-check read the target
        // pipeline and evaluate its grants.
        val n = "rst-restricted"
        val w = new World(live(n))
        val bob = APIKeyValidator.resolveFromSession(User(
            "bob",
            "h",
            User.RoleEditor,
            null,
            null,
            null,
            restricted = true,
            catalogGrants = grants("Sales" -> "edit")
        ))
        ok(restore(w, n, snap(n), live(n), req(bob)))
        assert(w.stored(n).description == "restored", w.stored(n).toString)
        val ev = w.events.asScala.toList
        val pipelineReads = ev.zipWithIndex.filter(_._1._1 == "readPipeline")
        assert(pipelineReads.nonEmpty, "the re-check reads the target pipeline: " + ev)
        assert(pipelineReads.forall(!_._1._2), "a pipeline was read while the tap's lock was held: " + ev)
        val lockedReads = ev.zipWithIndex.filter(e => e._1._1 == "readTap" && e._1._2)
        assert(lockedReads.nonEmpty, "the restore re-reads the tap under its lock before writing (Decision 1): " + ev)
        assert(pipelineReads.map(_._2).max < lockedReads.map(_._2).min, "the re-check (pipeline, grants) comes before the tap's lock: " + ev)
        // Grants are checked by tapRestoreRecheck / tapRestoreGuardDecision: not inside the tap lock (source).
        val src = {
            val rel = "src/main/scala/ai/datris/api/TapAPIController.scala"
            val f = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel)).find(java.nio.file.Files.isRegularFile(_)).get
            new String(java.nio.file.Files.readAllBytes(f), java.nio.charset.StandardCharsets.UTF_8)
        }
        val core = src.substring(src.indexOf("private def saveTapScoped("), src.indexOf("@DeleteMapping(path = Array(\"/tap\")"))
        val restoreBranch = core.substring(core.indexOf("CatalogOps.withCatalogLock {"))
        val lockAt = restoreBranch.indexOf("withTapLock(")
        val held = if (lockAt < 0) "" else braceBlock(restoreBranch, lockAt)
        assert(held.nonEmpty, "the restore re-reads and writes inside TapConfigIO.withTapLock { ... }")
        for (forbidden <- Seq("tapRestoreRecheck", "tapRestoreGuardDecision", "readPipeline", "CapabilityCheck", "catalogForSave", "UserStore", "AuditLog"))
            assert(!held.contains(forbidden), forbidden + " inside the tap's lock:\n" + held)
    }

    /** From `at` to the brace closing the first `{` after it. */
    private def braceBlock(src: String, at: Int): String = {
        val open = src.indexOf('{', at)
        if (open < 0) return ""
        var depth = 0
        var j = open
        var done = false
        while (j < src.length && !done) {
            if (src.charAt(j) == '{') depth += 1
            else if (src.charAt(j) == '}') { depth -= 1; if (depth == 0) done = true }
            j += 1
        }
        src.substring(at, j)
    }

    // ================================================================ Decision 1: the target pipeline is compared too

    test("a restore whose tap was pointed at another pipeline after its check answers 409 and writes nothing") {
        val n = "rst-repointed"
        val w = new World(live(n))
        val before = w.versions(n)
        w.onCheckRead = () => landsNow(TapConfigIO.updateStored(n, n2 => w.world.tap(n2), putFn(w))(_.copy(targetPipeline = "rev-orders")))
        conflict(restore(w, n, snap(n), live(n)), n)
        assert(w.world.tapWrites.get == 0 && w.versions(n) == before)
        assert(w.stored(n).targetPipeline == "rev-orders", w.stored(n).toString)
    }

    test("sameRestoreTarget: both absent, or the same tap with the same catalog, owner, enabled state and target pipeline") {
        import TapDefinitionWritesReflect.sameRestoreTarget
        val t = live("rst-same")
        assert(sameRestoreTarget(null, null))
        assert(sameRestoreTarget(t, t.copy(lastRunStatus = "success", retryCount = 0, lastTestRunStatus = "failure", description = "edited")))
        assert(!sameRestoreTarget(t, null) && !sameRestoreTarget(null, t))
        assert(!sameRestoreTarget(t, t.copy(createdAt = "2026-12-01 09:01:00")), "deleted and created again")
        assert(!sameRestoreTarget(t, t.copy(catalog = "Other")))
        assert(!sameRestoreTarget(t, t.copy(createdByKeyLabel = "other")))
        assert(!sameRestoreTarget(t, t.copy(enabled = false)))
        assert(!sameRestoreTarget(t, t.copy(targetPipeline = "rev-orders")))
    }

    // ================================================================ pins: passes today and after

    test("a restore with nothing in between writes the restored definition with the live run state (pin: passes today and after)") {
        val n = "rst-plain"
        val w = new World(live(n))
        val saved = ok(restore(w, n, snap(n), live(n)))
        val s = w.stored(n)
        assert(s == saved, s.toString)
        assert(s.description == "restored" && s.lastRunStatus == "running" && s.retryCount == 1 && s.catalog == "Sales" && s.enabled, s.toString)
        assert(w.versions(n).last.changeNote == "restored from version 3")
    }

    test("a restore by a key of different code records the key as script author; the platform's keeps the pair (pin: passes today and after)") {
        val n = "rst-author"
        val agent = ScopeDenialFixtures.key("mcp-agent", "*:*")
        val keysOn = ScopeDenialFixtures.auditEnv()
        ScopeDenialFixtures.install(keysOn)
        val w = new World(live(n))
        val other = snap(n).copy(scriptPath = ownPath(n, "bbbb2222"))
        w.files(other.scriptPath) = Script
        ok(restore(w, n, other, live(n), req(agent)))
        assert((w.stored(n).scriptAuthor, w.stored(n).scriptAuthorKind) == ("mcp-agent", "key"), w.stored(n).toString)

        ScopeDenialFixtures.install(env)
        val m = "rst-author-platform"
        val p = new World(live(m))
        val otherM = snap(m).copy(scriptPath = ownPath(m, "bbbb2222"))
        p.files(otherM.scriptPath) = Script
        ok(restore(p, m, otherM, live(m)))
        assert((p.stored(m).scriptAuthor, p.stored(m).scriptAuthorKind) == ("rag-k", "key"), p.stored(m).toString)
    }

    test("a restore of a deleted tap with nothing created meanwhile creates it (pin: passes today and after)") {
        val n = "rst-deleted-plain"
        val w = new World()
        w.files(ownPath(n, "aaaa1111")) = Script
        val saved = ok(restore(w, n, snap(n), null))
        assert(w.stored(n) == saved && saved.description == "restored", saved.toString)
        assert(w.versions(n).map(_.version) == List(1), w.versions(n).map(_.version).toString)
    }
}
