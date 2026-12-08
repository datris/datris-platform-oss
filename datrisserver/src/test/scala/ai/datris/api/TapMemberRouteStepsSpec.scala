package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{CatalogOps, PipelineRename, TapConfigIO, TapLockProbe, TapMemberSteps, TapScriptAuthorWorld}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.HttpStatus

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicReference

/** Review follow-up 3 of plans/stories/tap-definition-writes-serialised.md:
  * the per-tap steps the routes run (catalog rename and detach, the
  * pipeline-rename repoint), the mapping of their outcomes to `failed` / 207
  * / warnings, the grants rule of a partial rename, the placeholder outcome,
  * and the delete's locked rows, driven over the real tap lock and the real
  * versioned writer with in-memory stores. */
class TapMemberRouteStepsSpec extends AnyFunSuite with BeforeAndAfterEach {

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

    private def member(name: String, catalog: String = "Sales", target: String = "sales-orders"): TapConfig = TapConfig(
        name = name,
        description = "orders",
        scriptPath = "tap-scripts/" + name + "_aaaa1111.py",
        targetPipeline = target,
        catalog = catalog,
        createdByKeyLabel = "session:ada",
        createdAt = "2026-01-01 00:00:00",
        version = 4,
        lastRunStatus = "running",
        lastRunTime = "2026-12-01 09:00:00"
    )

    private def finished(t: TapConfig): TapConfig = t.copy(lastRunStatus = "success", lastRunTime = "2026-12-01 09:05:00", lastRunRecordCount = 12)

    /** A world whose first read of a member made without its lock (the
      * route's check read) lets `meanwhile` land before it returns. */
    private class World(initial: TapConfig*) {
        val world = new TapScriptAuthorWorld
        initial.foreach(world.put)
        @volatile var meanwhile: TapConfig => TapConfig = t => t
        private val seen = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
        val read: String => TapConfig = n => {
            val held = TapLockProbe.tapHeld(n)
            val t = world.tap(n)
            if (!held && t != null && seen.add(n)) {
                val c = meanwhile(t)
                if (c eq null) world.taps.synchronized(world.taps.remove(n))
                else if (c ne t) world.put(c)
            }
            t
        }
        def stored(n: String): TapConfig = world.tap(n)
    }

    private val renamed: String => String = n =>
        "Tap " + n + " changed while the catalog was being renamed and was left as it is; move it to Revenue with a tap save if it belongs there"

    /** The rename's tap loop as the route runs it: the catalog lock, then
      * TapMemberSteps.moveMember per member with the locked write. */
    private def rename(w: World, names: Seq[String]): CatalogOps.Result =
        CatalogOps.withCatalogLock {
            CatalogOps.execute(names) { n =>
                TapMemberSteps
                    .moveMember(
                        n,
                        n => {
                            val t = w.read(n)
                            if (t == null) throw new DatrisException("Tap " + n + " no longer exists")
                            CatalogOps.requireInCatalog(n, t.catalog, "Sales")
                            t
                        },
                        _ => (),
                        live =>
                            TapConfigIO.updateIfSame(n, live, w.read)(_.catalog == "Sales")(l =>
                                w.world.versioned(l.copy(catalog = "Revenue"), "renamed", "ada")
                            ),
                        renamed
                    )
                    .foreach(text => throw new DatrisException(text))
            }
        }

    // ---------------------------------------------------------------- rename / detach

    test("rename: a member moved meanwhile is failed with the route's text, the others are renamed, the answer is 207 and grants are copied") {
        val w = new World(member("rs-a"), member("rs-b"), member("rs-c"))
        w.meanwhile = t => if (t.name == "rs-b") t.copy(catalog = "Other") else finished(t)
        val r = rename(w, Seq("rs-a", "rs-b", "rs-c"))
        assert(r.ok == Seq("rs-a", "rs-c"), r.toString)
        assert(r.failed == Seq("rs-b" -> renamed("rs-b")), r.failed.toString)
        assert(w.stored("rs-b").catalog == "Other" && w.stored("rs-b").version == 4, "left as it is: " + w.stored("rs-b"))
        assert(w.stored("rs-a").catalog == "Revenue" && w.stored("rs-a").lastRunStatus == "success", "renamed with the run status kept: " + w.stored("rs-a"))
        assert(CatalogAPIController.statusFor(r.failed) == HttpStatus.MULTI_STATUS)
        assert(CatalogAPIController.statusFor(Nil) == HttpStatus.OK)
        var calls = List.empty[String]
        val users = CatalogAPIController.grantsAfterRename(r.ok, "created", r.failed)({ calls ::= "rename"; Seq("u1") }, { calls ::= "copy"; Seq("u2") })
        assert(users == Seq("u2") && calls == List("copy"), "a partial rename copies the grants, never moves them: " + calls)
    }

    test("rename: deleted, or deleted and created again, after the check is failed and nothing is written over the new tap") {
        val w = new World(member("rs-gone"), member("rs-new"))
        w.meanwhile = t => if (t.name == "rs-gone") null else t.copy(createdAt = "2026-12-01 10:00:00", description = "a new tap")
        val r = rename(w, Seq("rs-gone", "rs-new"))
        assert(r.ok.isEmpty && r.failed.map(_._1) == Seq("rs-gone", "rs-new"), r.toString)
        assert(r.failed.forall { case (n, t) => t == renamed(n) }, r.failed.toString)
        assert(w.stored("rs-gone") == null)
        assert(w.stored("rs-new").catalog == "Sales" && w.stored("rs-new").description == "a new tap")
        assert(w.world.tapWrites.get == 0)
    }

    test("rename: grants move when nothing failed and stay put when nothing moved") {
        var calls = List.empty[String]
        assert(CatalogAPIController.grantsAfterRename(Seq("a"), "skipped", Nil)({ calls ::= "rename"; Seq("u") }, { calls ::= "copy"; Nil }) == Seq("u"))
        assert(CatalogAPIController.grantsAfterRename(Nil, "skipped", Seq("a" -> "x"))({ calls ::= "rename"; Nil }, { calls ::= "copy"; Nil }).isEmpty)
        assert(calls == List("rename"), calls.toString)
    }

    test("detach: an edited member keeps its edit and loses its catalog; a member moved elsewhere is failed and left") {
        val w = new World(member("rd-edit"), member("rd-moved"))
        w.meanwhile = t => if (t.name == "rd-edit") t.copy(description = "edited") else t.copy(catalog = "Other")
        val text: String => String =
            n => "Tap " + n + " changed while the catalog was being removed and was left as it is; if it is still in Sales, send the request again to detach it"
        val r = CatalogOps.withCatalogLock {
            CatalogOps.execute(Seq("rd-edit", "rd-moved")) { n =>
                TapMemberSteps
                    .moveMember(
                        n,
                        w.read,
                        _ => (),
                        live =>
                            TapConfigIO.updateIfSame(n, live, w.read)(_.catalog == "Sales")(l => w.world.versioned(l.copy(catalog = null), "detached", "ada")),
                        text
                    )
                    .foreach(t => throw new DatrisException(t))
            }
        }
        assert(r.ok == Seq("rd-edit") && r.failed == Seq("rd-moved" -> text("rd-moved")), r.toString)
        assert(w.stored("rd-edit").catalog == null && w.stored("rd-edit").description == "edited")
        assert(w.stored("rd-moved").catalog == "Other")
    }

    test("the routes build the failure texts the docs describe") {
        def source(rel: String): String = {
            val f = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel)).find(java.nio.file.Files.isRegularFile(_)).get
            new String(java.nio.file.Files.readAllBytes(f), java.nio.charset.StandardCharsets.UTF_8)
        }
        val c = source("src/main/scala/ai/datris/api/CatalogAPIController.scala")
        assert(c.contains("changed while the catalog was being renamed and was left as it is; move it to \" + newName"))
        assert(c.contains("\" with a tap save if it belongs there\""))
        assert(c.contains("changed while the catalog was being removed and was left as it is; "))
        assert(c.contains("\"if it is still in \" + name + \", send the request again to detach it\""))
        assert(!c.contains("changed while the catalog was being renamed; send the request again"))
        assert(c.split("TapMemberSteps").length - 1 >= 2, "rename and detach run TapMemberSteps.moveMember")
        val p = source("src/main/scala/ai/datris/api/PipelineAPIController.scala")
        assert(p.contains("TapMemberSteps.repointMember(") && p.contains("TapMemberSteps.repointReport("))
    }

    // ---------------------------------------------------------------- placeholder

    test("a placeholder whose name a tap took is reported under failed and the tap is untouched") {
        val docs = new java.util.concurrent.ConcurrentHashMap[String, TapConfig]()
        val real = member("__catalog__Revenue", catalog = "Ops")
        docs.put(real.name, real)
        val ph = TapConfig(name = real.name, description = "Catalog placeholder", targetPipeline = null, catalog = "Revenue", enabled = false)
        def create(t: TapConfig): Option[TapConfig] =
            TapConfigIO.createVersionedWith(t, "placeholder", "ada", docs.get(_), x => { docs.put(x.name, x); () }, _ => 0, _ => (), _ => ())
        val taken = CatalogAPIController.placeholderFailure(ph.name, create(ph))
        assert(taken == Some(ph.name -> CatalogAPIController.placeholderTaken(ph.name)), taken.toString)
        assert(taken.get._2.contains("was created meanwhile") && docs.get(ph.name) == real)
        val free = ph.copy(name = "__catalog__Revenue2")
        assert(CatalogAPIController.placeholderFailure(free.name, create(free)).isEmpty)
        assert(docs.get(free.name).description == "Catalog placeholder")
    }

    // ---------------------------------------------------------------- repoint

    private def repoint(w: World, names: Seq[String]): (CatalogOps.Result, Set[String]) = {
        val changed = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
        val r = CatalogOps.execute(names) { n =>
            val ok = TapMemberSteps.repointMember(
                n,
                "sales-orders",
                w.read,
                live =>
                    TapConfigIO.updateIfSame(n, live, w.read)(_.targetPipeline == "sales-orders")(l =>
                        w.world.versioned(PipelineRename.repointed(l, "sales-orders-v2"), "repointed", "ada")
                    )
            )
            if (!ok) changed.add(n)
        }
        import scala.collection.JavaConverters._
        (r, changed.asScala.toSet)
    }

    test("repoint: a tap pointed elsewhere meanwhile is warned, not re-pointed and not counted as moved; a run status is kept; a deleted tap fails") {
        val listed = Seq(member("rp-ok"), member("rp-elsewhere"), member("rp-gone"), member("rp-hidden"), member("rp-hidden-gone"))
        val w = new World(listed: _*)
        // pointed elsewhere before the route's read (the listing was stale), and one under the lock
        w.world.put(w.stored("rp-hidden").copy(targetPipeline = "z"))
        val elsewhere = w.stored("rp-elsewhere")
        w.meanwhile = t =>
            t.name match {
                case "rp-ok" => finished(t)
                case "rp-elsewhere" => elsewhere.copy(targetPipeline = "z")
                case "rp-hidden" => t
                case _ => null
            }
        val (r, changed) = repoint(w, listed.map(_.name))
        assert(changed == Set("rp-elsewhere", "rp-hidden"), changed.toString)
        assert(r.failed.map(_._1).toSet == Set("rp-gone", "rp-hidden-gone"), r.failed.toString)
        assert(w.stored("rp-ok").targetPipeline == "sales-orders-v2" && w.stored("rp-ok").lastRunStatus == "success", w.stored("rp-ok").toString)
        assert(w.stored("rp-elsewhere").targetPipeline == "z" && w.stored("rp-hidden").targetPipeline == "z")
        val visible: String => Boolean = n => !n.startsWith("rp-hidden")
        val report = TapMemberSteps.repointReport(listed, r, changed, visible, "sales-orders-v2")
        assert(report.moved.map(_.name) == Seq("rp-ok"), "only the re-pointed tap is reported as moved: " + report.moved.map(_.name))
        assert(report.visibleFailed.map(_._1) == Seq("rp-gone"), report.visibleFailed.toString)
        assert(report.warnings.exists(x => x.startsWith("Tap rp-elsewhere changed while the pipeline was being renamed")), report.warnings.toString)
        assert(!report.warnings.exists(_.contains("rp-hidden")), "a hidden tap is never named: " + report.warnings)
        assert(report.warnings.contains(
            "1 tap(s) you cannot see changed while the pipeline was being renamed and were not re-pointed to sales-orders-v2; an administrator can re-point them"
        ))
        assert(report.warnings.contains("1 tap(s) you cannot see could not be re-pointed to sales-orders-v2; an administrator can re-point them"))
    }

    test("repoint: a tap handed to another owner under the lock is left as it is") {
        val w = new World(member("rp-owner"))
        w.meanwhile = t => t.copy(createdByKeyLabel = "someone-else")
        val (r, changed) = repoint(w, Seq("rp-owner"))
        assert(r.ok == Seq("rp-owner") && changed == Set("rp-owner"))
        assert(w.stored("rp-owner").targetPipeline == "sales-orders" && w.world.tapWrites.get == 0)
    }

    // ---------------------------------------------------------------- delete's locked rows

    test("delete leaves no version row when a save lands during it (real interleaving)") {
        val n = "del-vs-save"
        val w = new World(member(n).copy(lastRunStatus = "success"))
        w.world.versioned(w.stored(n).copy(description = "v5"), "updated", "ada")
        assert(w.world.versionsOf(n).nonEmpty)
        val inDelete = new CountDownLatch(1)
        val saveDone = new CountDownLatch(1)
        val saved = new AtomicReference[Option[TapConfig]]()
        val errors = new java.util.concurrent.CopyOnWriteArrayList[Throwable]()
        val save = new Thread(() =>
            try {
                assert(inDelete.await(10, TimeUnit.SECONDS))
                saved.set(
                    TapConfigIO.updateVersioned(n, "updated", "ada", w.world.tap(_), (t, note, a) => w.world.versioned(t, note, a))(_.copy(description =
                        "saved during the delete"
                    ))
                )
            } catch { case e: Throwable => errors.add(e) }
            finally saveDone.countDown()
        )
        save.setDaemon(true)
        save.start()
        val paths = TapAPIController.deleteTapRows(
            n,
            name => {
                val gone = w.world.versions.synchronized {
                    val mine = w.world.versions.filter(_.entityName == name).toList
                    w.world.versions --= mine
                    mine
                }
                inDelete.countDown()
                // Unserialised, the save lands here; under the lock it waits for the whole delete.
                saveDone.await(750, TimeUnit.MILLISECONDS)
                gone.map(_.scriptPath).filter(_ != null).distinct
            },
            _ => (),
            name => { w.world.taps.synchronized(w.world.taps.remove(name)); () }
        )
        save.join(10000)
        assert(errors.isEmpty, errors.toString)
        assert(paths.exists(_.nonEmpty), paths.toString)
        assert(w.stored(n) == null, "the tap stays deleted: " + w.stored(n))
        assert(w.world.versionsOf(n).isEmpty, "no version row survives the delete: " + w.world.versionsOf(n).map(v => (v.version, v.changeNote)))
        assert(saved.get == None, "the save found the tap gone: " + saved.get)
    }

    test("delete rows: a failing version delete is logged, the rest is deleted, and no cleanup paths are returned") {
        var state = false
        var doc = false
        val out = TapAPIController.deleteTapRows("del-fails", _ => throw new IllegalStateException("db"), _ => state = true, _ => doc = true)
        assert(out.isEmpty && state && doc)
    }
}
