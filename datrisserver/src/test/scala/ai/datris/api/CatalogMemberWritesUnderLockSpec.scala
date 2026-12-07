package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{CatalogOps, PipelineRename, TapDefinitionWritesReflect, TapLockProbe, TapScriptAuthorWorld}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.CopyOnWriteArrayList
import scala.collection.JavaConverters._

/** Story: Tap restore, revert, catalog and pipeline renames, and create no
  * longer undo a concurrent change (plans/stories/tap-definition-writes-serialised.md),
  * PART 1, N3 (catalog rename and detach) and N4 (pipeline-rename repoint),
  * Decision 3, Acceptance block `CatalogMemberWritesUnderLockSpec`.
  *
  * The rename, detach and repoint routes read and write every member through
  * Mongo (`loadAll`, `UserStore`, placeholders, `affectedKeys`), and
  * `CatalogMoveScopeSpec` (pass UNEDITED) pins their member-loop text
  * (`readTap(n, name)`, `assertMemberMove(... live ...)`,
  * `TapConfigIO.writeVersioned(live.copy(catalog = newName), note, actor)`),
  * so the loop stays in the routes and the new behaviour lives in ONE locked
  * single-field helper (story: Files, TapConfigIO) the loops wrap their
  * existing write in:
  * {{{
  * object TapConfigIO {
  *   /** Under withTapLock(tapName): read the tap; nothing stored ->
  *     * Left("missing"); a different tap (!sameTap(expected, stored)) ->
  *     * Left("replaced"); another owner than expected's, or still(stored)
  *     * false -> Left("changed"); otherwise Right(write(stored)), `write`
  *     * running on the tap read under the lock, inside the lock. */
  *   def updateIfSame[T](tapName: String, expected: TapConfig, read: String => TapConfig = <real read>)
  *                      (still: TapConfig => Boolean)(write: TapConfig => T): Either[String, T]
  * }
  * }}}
  * e.g. in `renameCatalog`, after the unchanged pre-lock read and scope check:
  * {{{
  * TapConfigIO.updateIfSame(n, live)(_.catalog == name)(live => TapConfigIO.writeVersioned(live.copy(catalog = newName), note, actor))
  *   .left.foreach(_ => throw new DatrisException("Tap " + n + " changed while the catalog was being renamed; send the request again"))
  * }}}
  * The member behaviour is driven here through that helper exactly as the
  * routes use it (`CatalogOps.withCatalogLock`, `CatalogOps.execute`, the
  * pre-lock read, then the helper; the gap is opened by the pre-lock read,
  * which lets another writer's change land before returning), over the REAL
  * `writeVersionedWith` ([[TapScriptAuthorWorld]]); the routes' use of it is
  * pinned by source. The whole route's 207 body (`renamed` + `failed`) is
  * today's `respond(out, failures)` and is covered end to end by the manual
  * Verify. */
class CatalogMemberWritesUnderLockSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv().copy(useApiKeys = false)
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(env)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(savedValues)
    }

    import TapDefinitionWritesReflect.updateIfSame

    // ---------------------------------------------------------------- fixtures

    // Re-worded by lead ruling (review finding 1): a re-sent rename cannot
    // finish anything (the new name exists), so the text says the member was
    // left as it is and how to move it.
    private val RenameFailure = "changed while the catalog was being renamed and was left as it is"

    private def member(name: String, catalog: String = "Sales"): TapConfig = TapConfig(
        name = name,
        description = "orders",
        scriptPath = "tap-scripts/" + name + "_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = catalog,
        createdByKeyLabel = "session:ada",
        createdAt = "2026-01-01 00:00:00",
        version = 4,
        lastRunStatus = "running",
        lastRunTime = "2026-12-01 09:00:00",
        scriptAuthor = "rag-k",
        scriptAuthorKind = "key"
    )

    private def finished(t: TapConfig): TapConfig =
        t.copy(lastRunStatus = "success", lastRunTime = "2026-12-01 09:05:00", lastRunRecordCount = 12, retryCount = 0)

    /** Members in a world behind the real versioned writer. `read` is the
      * route's read: at the FIRST read of a member made without its tap
      * lock (the pre-lock read), `meanwhile(stored)` lands after the value
      * was read; every write records the tap locks and the catalog lock held. */
    private class World(initial: TapConfig*) {
        val world = new TapScriptAuthorWorld
        initial.foreach(world.put)
        @volatile var meanwhile: TapConfig => TapConfig = null
        private val seen = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
        val reads = new CopyOnWriteArrayList[(String, Boolean)]()
        val writes = new CopyOnWriteArrayList[(String, Set[String], Boolean)]()
        val read: String => TapConfig = n => {
            val held = TapLockProbe.tapHeld(n)
            reads.add((n, held))
            val t = world.tap(n)
            val m = meanwhile
            if (!held && m != null && t != null && seen.add(n)) {
                val changed = m(t)
                if (changed ne t) world.put(changed)
            }
            t
        }
        def versioned(t: TapConfig, note: String, actor: String): TapConfig = {
            writes.add((t.name, TapLockProbe.tapsHeld, TapLockProbe.catalogHeld))
            world.versioned(t, note, actor)
        }
        def stored(n: String): TapConfig = world.tap(n)
    }

    /** The rename's member loop as the route runs it: the catalog lock, then
      * each member: the pre-lock read (must still be in `from`), then the
      * locked single-field write. */
    private def renameMembers(w: World, names: Seq[String], from: String, to: String): CatalogOps.Result =
        CatalogOps.withCatalogLock {
            CatalogOps.execute(names) { n =>
                val live = w.read(n)
                if (live == null) throw new DatrisException("Tap " + n + " no longer exists")
                CatalogOps.requireInCatalog(n, live.catalog, from)
                updateIfSame(n, live, w.read)(_.catalog == from)(l =>
                    w.versioned(l.copy(catalog = to), "catalog renamed " + from + " → " + to + " by ada", "session:ada")
                )
                    .left
                    .foreach(_ => throw new DatrisException("Tap " + n + " " + RenameFailure))
            }
        }

    // ================================================================ Acceptance (CatalogMemberWritesUnderLockSpec)

    test("a rename keeps the status of a member whose run ended during the rename") {
        val w = new World(member("cm-status"))
        w.meanwhile = t => finished(t)
        val r = renameMembers(w, Seq("cm-status"), "Sales", "Revenue")
        assert(r.ok == Seq("cm-status") && r.failed.isEmpty, r.toString)
        val s = w.stored("cm-status")
        assert(s.catalog == "Revenue", s.toString)
        assert(s.lastRunStatus == "success" && s.lastRunRecordCount == 12, "the run's status is kept: " + s)
        assert((s.scriptAuthor, s.scriptAuthorKind) == ("rag-k", "key"), "a catalog move keeps the script author: " + s)
    }

    test("a member moved to another catalog during a rename is listed as failed and left where it is; the others are renamed (207)") {
        val w = new World(member("cm-a"), member("cm-b"), member("cm-c"))
        w.meanwhile = t => if (t.name == "cm-b") t.copy(catalog = "Other") else t
        val r = renameMembers(w, Seq("cm-a", "cm-b", "cm-c"), "Sales", "Revenue")
        assert(r.ok == Seq("cm-a", "cm-c"), r.toString)
        assert(r.failed.map(_._1) == Seq("cm-b") && r.failed.head._2.contains(RenameFailure), r.failed.toString)
        assert(w.stored("cm-b").catalog == "Other" && w.stored("cm-b").version == 4, "left where it is: " + w.stored("cm-b"))
        assert(!w.writes.asScala.exists(_._1 == "cm-b"), "no write of the moved member")
        assert(w.stored("cm-a").catalog == "Revenue" && w.stored("cm-c").catalog == "Revenue")
        // The route lists `failed` and answers 207 for any failure (today's respond); its member loops use the helper.
        val rename = methodBody(source(CatalogSrc), "def renameCatalog(")
        assert(rename.contains("TapConfigIO.updateIfSame("), "renameCatalog writes each tap member through TapConfigIO.updateIfSame")
        assert(rename.contains(RenameFailure), "renameCatalog names a member changed meanwhile: " + RenameFailure)
        assert(rename.contains("failed ++= tapResult.failed") && rename.contains("respond(out, failures)"), "the failure reaches `failed` and the 207")
    }

    test("a rename never holds two tap locks, and takes each inside the catalog lock") {
        val names = Seq("cm-lock-a", "cm-lock-b", "cm-lock-c")
        val w = new World(names.map(member(_)): _*)
        val r = renameMembers(w, names, "Sales", "Revenue")
        assert(r.ok == names, r.toString)
        val ws = w.writes.asScala.toList
        assert(ws.map(_._1) == names, "members written in name order: " + ws)
        ws.foreach { case (n, held, catalog) =>
            assert(held == Set(n), "while writing " + n + " the tap locks held were " + held)
            assert(catalog, "the write of " + n + " was outside the catalog lock")
        }
        val locked = w.reads.asScala.filter(_._2).map(_._1).toList
        assert(locked == names, "each member is re-read under its own lock: " + w.reads)
        // The routes: one helper call per member, inside the catalog lock, no tap lock held around another.
        for ((sig, marker) <- Seq("def renameCatalog(" -> "CatalogOps.withCatalogLock {", "def deleteCatalog(" -> "CatalogOps.withCatalogLock {")) {
            val body = methodBody(source(CatalogSrc), sig)
            val lock = body.indexOf(marker)
            val helper = body.indexOf("TapConfigIO.updateIfSame(")
            assert(lock >= 0 && helper > lock, sig + ": the member write goes through updateIfSame inside the catalog lock")
            assert(!body.contains("withTapLock("), sig + " takes a tap lock itself (two could nest)")
        }
    }

    test("detach leaves a member edited during the detach with its edit and without its catalog") {
        val w = new World(member("cm-detach"))
        w.meanwhile = t => t.copy(cronExpression = "0 0 * * * ?", description = "edited during the detach")
        val r = CatalogOps.withCatalogLock {
            CatalogOps.execute(Seq("cm-detach")) { n =>
                val live = w.read(n)
                updateIfSame(n, live, w.read)(_.catalog == "Sales")(l =>
                    w.versioned(l.copy(catalog = null), "catalog detached from Sales by ada", "session:ada")
                )
                    .left
                    .foreach(why => throw new DatrisException("Tap " + n + " " + why))
            }
        }
        assert(r.ok == Seq("cm-detach"), r.toString)
        val s = w.stored("cm-detach")
        assert(s.catalog == null, "detached: " + s)
        assert(s.cronExpression == "0 0 * * * ?" && s.description == "edited during the detach", "the edit is kept: " + s)
        val detach = methodBody(source(CatalogSrc), "def deleteCatalog(")
        val cascadeFrom = detach.indexOf("// Taps first so nothing lands in a pipeline mid-delete.")
        assert(cascadeFrom > 0)
        val loops = detach.substring(0, cascadeFrom)
        assert(loops.contains("TapConfigIO.updateIfSame("), "detach writes each tap member through TapConfigIO.updateIfSame")
        assert(loops.contains("send the request again"), "detach names a member changed meanwhile")
    }

    test("a pipeline rename does not re-point a tap that was pointed at another pipeline meanwhile") {
        val listed = member("cm-repoint-moved")
        val w = new World(listed)
        // A save after the route listed the taps points it at pipeline Z.
        w.world.put(listed.copy(targetPipeline = "z-pipeline", description = "pointed at z"))
        val out = updateIfSame(listed.name, listed, w.read)(_.targetPipeline == "sales-orders")(l =>
            w.versioned(PipelineRename.repointed(l, "sales-orders-v2"), "target pipeline renamed", "session:ada")
        )
        assert(out == Left("changed"), out.toString)
        assert(w.writes.isEmpty, "not re-pointed")
        assert(w.stored(listed.name).targetPipeline == "z-pipeline" && w.stored(listed.name).description == "pointed at z")
        val rename = methodBody(source(PipelineSrc), "def renamePipeline(")
        assert(rename.contains("TapConfigIO.updateIfSame("), "renamePipeline re-points each tap through TapConfigIO.updateIfSame")
    }

    test("a pipeline rename keeps the status of a tap whose run ended during the rename") {
        val listed = member("cm-repoint-status")
        val w = new World(listed)
        w.world.put(finished(listed))
        val out = updateIfSame(listed.name, listed, w.read)(_.targetPipeline == "sales-orders")(l =>
            w.versioned(PipelineRename.repointed(l, "sales-orders-v2"), "target pipeline renamed", "session:ada")
        )
        assert(out.isRight, out.toString)
        val s = w.stored(listed.name)
        assert(s.targetPipeline == "sales-orders-v2", s.toString)
        assert(s.lastRunStatus == "success" && s.lastRunRecordCount == 12, "the run's status is kept: " + s)
        assert((s.scriptAuthor, s.scriptAuthorKind) == ("rag-k", "key"), "a repoint keeps the script author: " + s)
    }

    // ================================================================ the helper's outcomes

    test("updateIfSame: a missing tap, a tap deleted and created again, and another owner write nothing and say why") {
        val t = member("cm-why")
        val w = new World()
        assert(updateIfSame(t.name, t, w.read)(_ => true)(l => w.versioned(l, "n", "a")) == Left("missing"))
        w.world.put(t.copy(createdAt = "2026-12-01 09:01:00"))
        assert(updateIfSame(t.name, t, w.read)(_ => true)(l => w.versioned(l, "n", "a")) == Left("replaced"))
        w.world.put(t.copy(createdByKeyLabel = "new-owner"))
        assert(updateIfSame(t.name, t, w.read)(_ => true)(l => w.versioned(l, "n", "a")) == Left("changed"))
        assert(w.writes.isEmpty, w.writes.toString)
        w.world.put(t)
        val ok = updateIfSame(t.name, t, w.read)(_ => true)(l => { assert(TapLockProbe.tapHeld(t.name)); "written" })
        assert(ok == Right("written"), ok.toString)
    }

    // ================================================================ source helpers

    private val CatalogSrc = "src/main/scala/ai/datris/api/CatalogAPIController.scala"
    private val PipelineSrc = "src/main/scala/ai/datris/api/PipelineAPIController.scala"

    private def source(rel: String): String = {
        val file = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel))
            .find(java.nio.file.Files.isRegularFile(_)).getOrElse(fail(rel + " not found"))
        new String(java.nio.file.Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8)
    }

    private def methodBody(src: String, signature: String): String = {
        val i = src.indexOf(signature)
        assert(i >= 0, signature)
        val ends = Seq("\n    @", "\n    def ", "\n    private def ").map(src.indexOf(_, i + signature.length)).filter(_ >= 0)
        src.substring(i, if (ends.isEmpty) src.length else ends.min)
    }
}
