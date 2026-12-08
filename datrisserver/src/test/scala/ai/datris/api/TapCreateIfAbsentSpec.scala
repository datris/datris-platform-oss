package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{SecretNames, TapDefinitionWritesReflect, TapLockProbe, TapScriptAuthor, TapScriptAuthorWorld}
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: Tap restore, revert, catalog and pipeline renames, and create no
  * longer undo a concurrent change (plans/stories/tap-definition-writes-serialised.md),
  * PART 1, N5 (create), Decision 4, Acceptance block `TapCreateIfAbsentSpec`.
  *
  * Seams (by reflection through [[TapDefinitionWritesReflect]], so this file
  * compiles before they exist):
  * {{{
  * object TapConfigIO {
  *   /** writeVersionedWith made create-if-absent: under withTapLock(tap.name)
  *     * read the tap; a stored tap -> None, nothing written, appended,
  *     * settled or cleaned up; else what writeVersionedWith does
  *     * (TapScriptAuthor.settle included), Some(the written tap). */
  *   def createVersionedWith(tap: TapConfig, changeNote: String, actor: String,
  *                           readTap: String => TapConfig, write: TapConfig => Unit,
  *                           latestVersion: String => Int, append: EntityVersion => Unit,
  *                           afterWrite: String => Unit): Option[TapConfig]
  *   def createVersioned(tap: TapConfig, changeNote: String, actor: String): Option[TapConfig]   // the real store
  * }
  * object TapAPIController {
  *   /** 409: "Tap 'X' ... a tap named X was created while this save was in progress; nothing was saved" */
  *   def tapCreatedDuringSave(name: String): ResponseEntity[String]
  * }
  * }}}
  * `POST /tap` of a new name (`saveTapCore`, `existing == null`): under
  * `TapConfigIO.withTapLock(name)` the tap is re-read through `io.readTap`
  * and written through `io.writeVersioned` only when none is stored; else
  * `tapCreatedDuringSave` (no new `TapSaveIO` argument). The catalog
  * placeholders (rename, restore) are created with `createVersioned`; a name
  * taken meanwhile is reported under `failed`.
  *
  * Script author (plans/stories/tap-script-author-field.md, built): the
  * create that wins records its creator (a key: (label, "key")); the loser
  * writes nothing and records nothing; a platform create records `none`. */
class TapCreateIfAbsentSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val keysOn: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _
    private var savedScope: Option[String] = None

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(keysOn)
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

    private val Script = "def fetch():\n    return [{'a': 1}]"
    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")

    private val agentA = ScopeDenialFixtures.key("agent-a", "*:*")
    private val agentB = ScopeDenialFixtures.key("agent-b", "*:*")
    private def keyRequest(rk: ResolvedKey): HttpServletRequest = ScopeDenialFixtures.request(rk, "POST", "/api/v1/tap")._1

    private def body(name: String, description: String): TapConfig = TapConfig(
        name = name,
        description = description,
        scriptPath = "tap-scripts/" + name + "_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales"
    )

    /** The save core's stores over [[TapScriptAuthorWorld]] (the real
      * versioned writer, lock and settle included). `readTap` is the core's
      * read; `onRead(holdsTapLock)` decides what it sees. */
    private class World {
        val world = new TapScriptAuthorWorld
        val files: mutable.Map[String, String] = mutable.Map.empty
        @volatile var onRead: (String, Boolean) => TapConfig = (n, _) => world.tap(n)
        val io: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
            readTap = n => onRead(n, TapLockProbe.tapHeld(n)),
            readPipeline = n => if (n == salesOrders.name) salesOrders else null,
            secretType = _ => None,
            scriptExists = t => t.scriptPath != null && files.synchronized(files.contains(t.scriptPath)),
            readScript = t => files.synchronized(files.get(t.scriptPath)),
            loadAll = () => (world.taps.synchronized(world.taps.values.toList), Seq(salesOrders)),
            writeVersioned = (t, note, actor) => world.versioned(t, note, actor),
            secretOwner = _ => None,
            repoPathPrefix = () => ""
        )
        def save(b: TapConfig, request: HttpServletRequest): Either[ResponseEntity[String], TapConfig] =
            new TapAPIController().saveTapInternalWith(b, null, request, restored = false, io)
    }

    private def createdConflict(r: ResponseEntity[String], name: String): Unit = {
        assert(r.getStatusCode.value == 409, r.getStatusCode + " " + r.getBody)
        assert(r.getBody.contains("was created while this save was in progress; nothing was saved"), r.getBody)
        assert(r.getBody.contains(name), r.getBody)
    }

    // ================================================================ Acceptance (TapCreateIfAbsentSpec)

    test("two creates of one name started together: one is stored, the other answers 409, and the stored owner is the winner's") {
        val n = "create-race"
        val w = new World
        w.files(body(n, "x").scriptPath) = Script
        // Each create's first read made without the tap's lock (its "is there
        // a tap of this name" check) waits for the other's: both see none.
        val both = new CountDownLatch(2)
        val checked = ConcurrentHashMap.newKeySet[Thread]()
        w.onRead = (name, held) => {
            val t = w.world.tap(name)
            if (!held && checked.add(Thread.currentThread())) {
                both.countDown()
                assert(both.await(10, TimeUnit.SECONDS), "the other create never reached its check")
            }
            t
        }
        val results = new ConcurrentHashMap[String, Either[ResponseEntity[String], TapConfig]]()
        val errors = new CopyOnWriteArrayList[Throwable]()
        val start = new CountDownLatch(1)
        val threads = Seq("agent-a" -> agentA, "agent-b" -> agentB).map { case (label, rk) =>
            val t = new Thread(() =>
                try {
                    start.await()
                    results.put(label, w.save(body(n, "by " + label), keyRequest(rk)))
                } catch { case e: Throwable => errors.add(e) }
            )
            t.setDaemon(true)
            t.start()
            t
        }
        start.countDown()
        threads.foreach(_.join(20000))
        assert(threads.forall(!_.isAlive), "a create did not finish")
        assert(errors.isEmpty, errors.toString)
        val (wins, losses) = results.asScala.toList.partition(_._2.isRight)
        assert(
            wins.size == 1 && losses.size == 1,
            "one create is stored, the other refused: " + results.asScala.mapValues(_.fold(e => e.getStatusCode + " " + e.getBody, _.createdByKeyLabel))
        )
        val winner = wins.head._1
        createdConflict(losses.head._2.left.get, n)
        val s = w.world.tap(n)
        assert(s.createdByKeyLabel == winner && s.description == "by " + winner, "the stored owner is the winner's: " + s)
        assert((s.scriptAuthor, s.scriptAuthorKind) == (winner, "key"), "the winner is the recorded author: " + s)
        val versions = w.world.versionsOf(n)
        assert(versions.map(v => (v.version, v.changeNote, v.createdBy)) == List((1, "created", winner)), "one version, the winner's: " + versions)
        assert(w.world.tapWrites.get == 1, "the loser wrote nothing: " + w.world.tapWrites.get)
    }

    test("a catalog placeholder is not written over a tap created under its name") {
        val n = "__catalog__Sales"
        val real = TapConfig(
            name = n,
            description = "a real tap that took the name",
            targetPipeline = "sales-orders",
            catalog = "Ops",
            createdByKeyLabel = "agent-a",
            createdAt = "2026-12-01 09:00:00",
            version = 1,
            scriptAuthor = "agent-a",
            scriptAuthorKind = "key"
        )
        val docs = new ConcurrentHashMap[String, TapConfig]()
        docs.put(n, real)
        val appended = new CopyOnWriteArrayList[EntityVersion]()
        val cleaned = new AtomicInteger(0)
        val placeholder =
            TapConfig(name = n, description = "Catalog placeholder", targetPipeline = null, catalog = "Sales", enabled = false, createdByKeyLabel = "agent-b")
        val out = TapScriptAuthor.by(("agent-b", "key")) {
            TapDefinitionWritesReflect.createVersionedWith(
                placeholder,
                "catalog placeholder created by rename Old → Sales by agent-b",
                "agent-b",
                docs.get(_),
                t => { docs.put(t.name, t); () },
                _ => 1,
                v => { appended.add(v); () },
                _ => { cleaned.incrementAndGet(); () }
            )
        }
        assert(out.isEmpty, "a name that is taken is not created: " + out)
        assert(docs.get(n) eq real, "the stored tap is untouched: " + docs.get(n))
        assert(appended.isEmpty && cleaned.get == 0, "no version, no cleanup: " + appended)

        // Wiring: both placeholder creates (rename, restore) go through createVersioned.
        val src = {
            val rel = "src/main/scala/ai/datris/api/CatalogAPIController.scala"
            val f = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel)).find(java.nio.file.Files.isRegularFile(_)).get
            new String(java.nio.file.Files.readAllBytes(f), java.nio.charset.StandardCharsets.UTF_8)
        }
        var at = src.indexOf("description = \"Catalog placeholder\"")
        var sites = 0
        while (at >= 0) {
            sites += 1
            val window = src.substring(math.max(0, at - 600), at)
            val createCall = window.lastIndexOf("createVersioned(")
            val writeCall = window.lastIndexOf("TapConfigIO.writeVersioned(")
            assert(createCall >= 0 && createCall > writeCall, "placeholder " + sites + " is created with TapConfigIO.createVersioned, not writeVersioned")
            at = src.indexOf("description = \"Catalog placeholder\"", at + 1)
        }
        assert(sites == 2, "the rename and the restore placeholder: " + sites)
    }

    // ================================================================ N5 harm (i), deterministic interleaving

    test("a create whose check saw no tap answers 409 when another create of that name landed first, and the first tap stays as it was") {
        val n = "create-after-other"
        val w = new World
        w.files(body(n, "x").scriptPath) = Script
        // agent-a creates first.
        val first = w.save(body(n, "by agent-a"), keyRequest(agentA))
        assert(first.isRight, first.toString)
        val stored = w.world.tap(n)
        // agent-b's check ran before agent-a's create: its unlocked reads see no tap.
        w.onRead = (name, held) => if (held) w.world.tap(name) else null
        val second = w.save(body(n, "by agent-b"), keyRequest(agentB))
        assert(second.isLeft, "the second create replaced the first: " + w.world.tap(n))
        createdConflict(second.left.get, n)
        assert(w.world.tap(n) == stored, "owner, author and version 1 stay agent-a's: " + w.world.tap(n))
        assert(w.world.versionsOf(n).map(_.version) == List(1), w.world.versionsOf(n).map(v => (v.version, v.changeNote)).toString)
    }

    test("createVersionedWith of a free name writes version 1 and records its creator; a platform create records none") {
        val docs = new ConcurrentHashMap[String, TapConfig]()
        val versions = new CopyOnWriteArrayList[EntityVersion]()
        val cleaned = new CopyOnWriteArrayList[String]()
        @volatile var heldAtWrite: Option[Boolean] = None
        def create(t: TapConfig, actor: String): Option[TapConfig] =
            TapDefinitionWritesReflect.createVersionedWith(
                t,
                "created",
                actor,
                docs.get(_),
                w => { heldAtWrite = Some(TapLockProbe.tapHeld(w.name)); docs.put(w.name, w); () },
                n => versions.asScala.count(_.entityName == n),
                v => { versions.add(v); () },
                n => { cleaned.add(n); () }
            )
        val byAda = TapScriptAuthor.by(("session:ada", "user"))(create(body("cv-free", "d"), "session:ada"))
        assert(byAda.isDefined && byAda.get.version == 1, byAda.toString)
        assert(heldAtWrite.contains(true), "written under the tap's lock")
        assert((docs.get("cv-free").scriptAuthor, docs.get("cv-free").scriptAuthorKind) == ("session:ada", "user"), docs.get("cv-free").toString)
        assert(versions.asScala.map(v => (v.entityName, v.version, v.changeNote, v.createdBy)).toList == List(("cv-free", 1, "created", "session:ada")))
        assert(cleaned.asScala.toList == List("cv-free"), "cleanup after the write, as writeVersionedWith")
        val bySystem = create(body("cv-platform", "d"), "system")
        assert(bySystem.isDefined, bySystem.toString)
        assert(docs.get("cv-platform").scriptAuthorKind == TapScriptAuthor.KindNone, docs.get("cv-platform").toString)
    }

    // ================================================================ pins: passes today and after

    test("a create with no other create of its name stores the caller as owner and author, version 1 'created' (pin: passes today and after)") {
        val n = "create-plain"
        val w = new World
        w.files(body(n, "x").scriptPath) = Script
        val r = w.save(body(n, "by agent-a"), keyRequest(agentA))
        assert(r.isRight, r.left.toOption.map(_.getBody).toString)
        val s = w.world.tap(n)
        assert(s.createdByKeyLabel == "agent-a" && (s.scriptAuthor, s.scriptAuthorKind) == ("agent-a", "key"), s.toString)
        assert(w.world.versionsOf(n).map(v => (v.version, v.changeNote)) == List((1, "created")))
    }

    test("a save of an existing tap is an update, not a refused create (pin: passes today and after)") {
        val n = "create-then-update"
        val w = new World
        w.files(body(n, "x").scriptPath) = Script
        assert(w.save(body(n, "one"), keyRequest(agentA)).isRight)
        val r = w.save(body(n, "two"), keyRequest(agentA))
        assert(r.isRight, r.left.toOption.map(_.getBody).toString)
        assert(w.world.tap(n).description == "two" && w.world.tap(n).createdByKeyLabel == "agent-a")
        assert(w.world.versionsOf(n).map(_.changeNote) == List("created", "updated"))
    }
}
