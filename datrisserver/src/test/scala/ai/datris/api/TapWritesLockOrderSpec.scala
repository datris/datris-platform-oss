package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{APIKeyValidator, CatalogOps, TapWritesReflect}
import com.google.gson.JsonParser
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: Concurrent writes to one tap (plans/stories/tap-writes-serialised.md),
  * PART 1 at the controllers: the owner change (`changeTapOwnerWith`) still
  * re-reads and writes under the catalog lock, and now also under the tap's
  * lock taken INSIDE it (Decision 5: catalog lock, then one tap lock), so a
  * run's status write cannot land between its re-read and its write; the
  * test stamps (`runTap` mode test, the ordered enable's test, the recovery
  * agent's rehearsal stamp and its restore) send only `lastTestRun*`
  * deltas; delete removes the state row and the document under the tap's
  * lock; and no tap lock is ever held with a pipeline lock, a second tap
  * lock, or around the catalog lock.
  *
  * Seams: the owner change keeps `TapOwnerChangeIO` unchanged (no new
  * argument); its re-read and write go through `io.readTap` / `io.write`
  * inside `TapConfigIO.withTapLock(name)` (directly, or through
  * `TapConfigIO.updateStored(name, io.readTap, io.write)`), inside
  * `CatalogOps.withCatalogLock`. The status writer here is
  * `TapConfigIO.updateRunState` (see util.TapConfigUpdateSpec), called by
  * reflection so this file compiles before it exists.
  */
class TapWritesLockOrderSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _
    private val audit = mutable.ArrayBuffer[AuditEntry]()

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        DatrisEnvironment.init(env)
        ScopeDenialFixtures.install(env)
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => audit.synchronized { audit += e; () }
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(savedValues)
    }

    private val adminSession: ResolvedKey = APIKeyValidator.resolveFromSession(User("ada", "h", User.RoleAdmin, null, null, null))
    private val fullKey: ResolvedKey = ScopeDenialFixtures.key("full-agent", "*:*")

    private def req(rk: ResolvedKey): HttpServletRequest = ScopeDenialFixtures.request(rk, "POST", "/api/v1/tap/owner")._1

    private def tap(name: String): TapConfig = TapConfig(
        name = name,
        description = "orders",
        scriptPath = "tap-scripts/" + name + ".py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "old-builder",
        createdAt = "2026-01-01 00:00:00",
        lastRunStatus = "running",
        lastRunTime = "2026-11-30 09:00:00"
    )

    private def daemon(body: => Unit): Thread = {
        val t = new Thread(() => body)
        t.setDaemon(true)
        t.start()
        t
    }

    /** An in-memory owner-change store. `onFreshRead(stored)` runs inside the
      * second tap read (the one under the locks) after the stored tap was
      * read and before it is returned. */
    private class Store(initial: TapConfig) {
        val docs = new ConcurrentHashMap[String, TapConfig]()
        docs.put(initial.name, initial)
        val reads = new AtomicInteger(0)
        val writes = new CopyOnWriteArrayList[TapConfig]()
        @volatile var onFreshRead: TapConfig => Unit = (_: TapConfig) => ()
        val read: String => TapConfig = n => docs.get(n)
        val write: TapConfig => Unit = t => { writes.add(t); docs.put(t.name, t); () }
        val io: TapAPIController.TapOwnerChangeIO = TapAPIController.TapOwnerChangeIO(
            readTap = n => {
                val t = docs.get(n)
                if (reads.incrementAndGet() == 2) onFreshRead(t)
                t
            },
            write = write,
            findUser = _ => None,
            keyByLabel = l => if (l == "full-agent") Some(fullKey) else None,
            readPipeline = n => if (n == "sales-orders") PipelineConfig(name = n, catalog = "Sales", createdByKeyLabel = "session:ada") else null,
            secretOwner = _ => None,
            writeVersioned = (t, _, _) => t
        )
    }

    private def changeOwner(store: Store, name: String): Int = {
        val b = new java.util.LinkedHashMap[String, String]()
        b.put("name", name)
        b.put("key", "full-agent")
        val r = new TapAPIController().changeTapOwnerWith(b, req(adminSession), store.io)
        assert(r.getStatusCode.value == 200, r.getBody)
        assert(JsonParser.parseString(r.getBody).getAsJsonObject.get("changed").getAsBoolean, r.getBody)
        r.getStatusCode.value
    }

    // ================================================================ owner change: catalog lock, then the tap's lock

    test("an owner change still re-reads and writes under the catalog lock (pin: passes today and after)") {
        val name = "lock-owner-catalog"
        val s = new Store(tap(name))
        @volatile var catalogFree: Option[Boolean] = None
        s.onFreshRead = _ => {
            val probe = new java.util.concurrent.atomic.AtomicReference[java.lang.Boolean](null)
            val t = daemon(probe.set(CatalogOps.withCatalogLockWithin(300L)(held => java.lang.Boolean.valueOf(held))))
            t.join(5000)
            catalogFree = Option(probe.get).map(_.booleanValue())
        }
        changeOwner(s, name)
        assert(catalogFree.contains(false), "the catalog lock was free during the owner change's re-read: " + catalogFree)
        assert(s.docs.get(name).createdByKeyLabel == "full-agent")
    }

    test("an owner change re-reads and writes under the tap's lock, taken inside the catalog lock") {
        val name = "lock-owner-tap"
        val s = new Store(tap(name))
        val acquired = new CountDownLatch(1)
        val errors = new CopyOnWriteArrayList[Throwable]()
        @volatile var tapLockFree: Option[Boolean] = None
        @volatile var probe: Thread = null
        s.onFreshRead = _ => {
            probe = daemon(
                try TapWritesReflect.withTapLock(name) { acquired.countDown() }
                catch { case e: Throwable => errors.add(e) }
            )
            tapLockFree = Some(acquired.await(400, TimeUnit.MILLISECONDS))
        }
        changeOwner(s, name)
        if (probe != null) probe.join(10000)
        assert(errors.isEmpty, errors.toString)
        assert(tapLockFree.contains(false), "the tap's lock was free during the owner change's re-read: " + tapLockFree)
        assert(acquired.getCount == 0, "the tap's lock is released after the owner change")
    }

    test("a run's status write that lands during an owner change is kept, and so is the new owner") {
        val name = "lock-owner-vs-status"
        val held = tap(name)
        val s = new Store(held)
        val errors = new CopyOnWriteArrayList[Throwable]()
        val statusDone = new CountDownLatch(1)
        @volatile var status: Thread = null
        val outcome = held.copy(lastRunStatus = "success", lastRunTime = "2026-11-30 09:05:00", lastRunRecordCount = 12)
        s.onFreshRead = _ => {
            // The run finishes after the owner change read the tap and before it writes.
            status = daemon(
                try {
                    TapWritesReflect.updateRunState(held, s.read, s.write)(TapWritesReflect.runFieldsOf(outcome))
                    statusDone.countDown()
                } catch { case e: Throwable => errors.add(e) }
            )
            statusDone.await(750, TimeUnit.MILLISECONDS)
        }
        changeOwner(s, name)
        if (status != null) status.join(10000)
        assert(errors.isEmpty, errors.toString)
        val stored = s.docs.get(name)
        assert(stored.createdByKeyLabel == "full-agent", "the new owner is stored: " + stored)
        assert(stored.lastRunStatus == "success" && stored.lastRunRecordCount == 12, "the run's status is stored: " + stored)
    }

    // ================================================================ stamp writers send deltas; delete under the lock (source)

    private def source(rel: String): String = {
        val file = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel))
            .find(java.nio.file.Files.isRegularFile(_)).getOrElse(fail(rel + " not found"))
        new String(java.nio.file.Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8)
    }

    private def methodBody(src: String, signature: String): String = {
        val i = src.indexOf(signature)
        assert(i >= 0, signature)
        val ends = Seq("\n    def ", "\n    private def ", "\n    private[datris] def ", "\n    private[api] def ", "\n    @", "\n        override def ")
            .map(src.indexOf(_, i + signature.length)).filter(_ >= 0)
        src.substring(i, if (ends.isEmpty) src.length else ends.min)
    }

    private val Main = "src/main/scala/ai/datris/"

    /** Whether `body` contains `needle` (a plain Boolean, so a failure prints the message, not the source). */
    private def has(body: String, needle: String): Boolean = body.contains(needle)

    test("test stamps (POST /tap/run mode test, the ordered enable's test) send only the test fields") {
        val run = methodBody(source(Main + "api/TapAPIController.scala"), "def runTap(")
        val runWhole = has(run, "TapConfigIO.writeRunState(")
        val runDelta = has(run, "updateRunState(") && has(run, "testFieldsOf(")
        assert(!runWhole, "runTap writes the whole tap as its test stamp")
        assert(runDelta, "runTap's test stamp is a lastTestRun* delta (updateRunState + testFieldsOf)")
        val enable = methodBody(source(Main + "api/CatalogAPIController.scala"), "override def test(tap: TapConfig)")
        val enableWhole = has(enable, "TapConfigIO.writeRunState(")
        val enableDelta = has(enable, "updateRunState(") && has(enable, "testFieldsOf(")
        assert(!enableWhole, "the ordered enable's test stamp writes the whole tap")
        assert(enableDelta, "the ordered enable's test stamp is a lastTestRun* delta (updateRunState + testFieldsOf)")
    }

    test("the recovery agent's rehearsal stamp and its restore never write back a whole stored copy") {
        val src = source(Main + "incident/IncidentRunner.scala")
        val stamp = methodBody(src, "private def writeRehearsalStamp(")
        val whole = has(stamp, "TapConfigIO.write(")
        val delta = has(stamp, "updateRunState(") || has(stamp, "updateStored(")
        assert(!whole, "writeRehearsalStamp reads then writes the whole tap outside any lock")
        assert(delta, "writeRehearsalStamp applies its stamp to the fresh tap under its lock")
        val tapWriteLine = src.linesIterator.find(_.contains("var tapWrite")).getOrElse(fail("IncidentRunner.tapWrite"))
        val blind = has(tapWriteLine, "TapConfigIO.write(t)")
        assert(!blind, "the default tapWrite (restoreRehearsalStamp) is a blind whole-document write: " + tapWriteLine.trim)
    }

    test("delete removes the state row and the tap document under the tap's lock") {
        val del = methodBody(source(Main + "api/TapAPIController.scala"), "def deleteTapInternal(")
        val at = del.indexOf("withTapLock(")
        assert(at >= 0, "deleteTapInternal takes the tap's lock")
        val held = del.substring(at)
        val both = has(held, "TapStateIO.delete(") && has(held, "TapConfigIO.delete(")
        assert(both, "the state and document deletes are inside the tap's lock")
    }

    // ================================================================ lock order across the server (source scan)

    /** The end (exclusive) of the bracketed group opening at `open`. */
    private def closing(src: String, open: Int, o: Char, c: Char): Int = {
        var depth = 0
        var j = open
        var done = false
        while (j < src.length && !done) {
            val ch = src.charAt(j)
            if (ch == o) depth += 1
            else if (ch == c) {
                depth -= 1
                if (depth == 0) done = true
            }
            j += 1
        }
        j
    }

    /** Every `marker(args) { ... }` block of code in `src` (naive bracket
      * matching; occurrences on comment lines and `marker(args)(expr)` forms
      * are skipped). Returned from the marker to the closing brace. */
    private def blocks(src: String, marker: String): Seq[String] = {
        val out = mutable.Buffer[String]()
        var i = src.indexOf(marker)
        while (i >= 0) {
            val lineStart = src.lastIndexOf('\n', i) + 1
            val linePrefix = src.substring(lineStart, i).trim
            val comment = linePrefix.startsWith("*") || linePrefix.startsWith("//") || linePrefix.startsWith("/*")
            if (!comment) {
                val argsEnd = closing(src, i + marker.length - 1, '(', ')')
                var k = argsEnd
                while (k < src.length && src.charAt(k).isWhitespace) k += 1
                if (k < src.length && src.charAt(k) == '{') out += src.substring(i, closing(src, k, '{', '}'))
            }
            i = src.indexOf(marker, i + marker.length)
        }
        out.toList
    }

    private def mainSources: Seq[(String, String)] = {
        val base = Seq(java.nio.file.Paths.get(Main), java.nio.file.Paths.get("datrisserver", Main)).find(java.nio.file.Files.isDirectory(_))
            .getOrElse(fail(Main + " not found"))
        val stream = java.nio.file.Files.walk(base)
        try stream.iterator().asScala.filter(_.toString.endsWith(".scala")).toList.map(p =>
                p.toString -> new String(java.nio.file.Files.readAllBytes(p), java.nio.charset.StandardCharsets.UTF_8)
            )
        finally stream.close()
    }

    test("lock order: no tap lock is held with a pipeline lock, a second tap lock, or around the catalog lock (scan; passes today and after)") {
        val problems = mainSources.flatMap { case (path, src) =>
            val inTap = blocks(src, "withTapLock(").filterNot(_.startsWith("withTapLock[")).flatMap { b =>
                val inner = b.substring("withTapLock(".length)
                Seq(
                    if (inner.contains("withCatalogLock")) Some(path + ": the catalog lock taken inside a tap lock") else None,
                    if (inner.contains("withPipelineLock") || inner.contains("PipelineConfigIO.write") || inner.contains("PipelineConfigIO.updateStored"))
                        Some(path + ": a pipeline lock taken inside a tap lock")
                    else None,
                    if (inner.contains("withTapLock(")) Some(path + ": a second tap lock inside a tap lock") else None
                ).flatten
            }
            val inPipeline = blocks(src, "withPipelineLock(").filterNot(_.startsWith("withPipelineLock[")).flatMap { b =>
                if (
                    b.contains("withTapLock(") || b.contains("TapConfigIO.write") || b.contains("TapConfigIO.update") || b.contains("TapConfigIO.delete") ||
                    b.contains("TapStateIO.write") || b.contains("TapStateIO.delete")
                ) Some(path + ": a tap lock taken inside a pipeline lock")
                else None
            }
            inTap ++ inPipeline
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    // ================================================================ plans/stories/tap-definition-writes-serialised.md (Step 3)

    /** What may never run under a tap lock (the lock's doc comment): pipeline
      * reads and grant checks, the revert's decision and notes, audit writes,
      * grant moves, script cleanup, and object-store, repository, vault or
      * model calls. */
    private val NotUnderTapLock = Seq(
        "readPipeline",
        "tapRestoreRecheck",
        "tapRestoreGuardDecision",
        "catalogForSave",
        "CapabilityCheck",
        "assertMemberMove",
        "assertMemberWrite",
        "UserStore",
        "decideRevert",
        "step(",
        "AuditLog",
        "deleteTapScripts",
        "TapScriptGenerator",
        "ObjectStoreUtil",
        "TapCodeStore",
        "CodeRepo",
        "SecretsUtil",
        "loadAll",
        "listing()"
    )

    private def offending(label: String, block: String): Seq[String] =
        NotUnderTapLock.filter(block.substring(block.indexOf('{') max 0).contains(_)).map(label + ": " + _ + " inside a tap lock")

    test("the new tap-lock sites (restore, revert, create, member moves, repoint, seed) hold only that tap's reads and writes (scan)") {
        val tapSrc = source(Main + "api/TapAPIController.scala")
        val core = tapSrc.substring(tapSrc.indexOf("private def saveTapScoped("), tapSrc.indexOf("@DeleteMapping(path = Array(\"/tap\")"))
        val coreBlocks = blocks(core, "withTapLock(")
        assert(coreBlocks.size >= 2, "the save core re-reads and writes a create and a version restore inside TapConfigIO.withTapLock: " + coreBlocks.size)
        val incident = methodBody(source(Main + "incident/IncidentRunner.scala"), "private def restoreTapVersion(")
        val revertBlocks = blocks(incident, "withTapLock(")
        assert(revertBlocks.nonEmpty, "the recovery agent's revert compares and writes inside TapConfigIO.withTapLock")
        val io = source(Main + "util/TapConfigIO.scala")
        val helpers = Seq("def createVersionedWith(", "def updateIfSame[").map { sig =>
            assert(io.contains(sig), "TapConfigIO." + sig.stripPrefix("def ").stripSuffix("(").stripSuffix("[") + " exists")
            val body = methodBody(io, sig)
            assert(body.contains("withTapLock("), sig + " holds the tap's lock")
            sig -> body
        }
        val seed = methodBody(source(Main + "util/VersionBackfill.scala"), "def seedTapsWith(")
        assert(seed.contains("withTapLock("), "the startup seed checks and appends under the tap's lock")
        val problems =
            coreBlocks.flatMap(offending("saveTapCore", _)) ++ revertBlocks.flatMap(offending("restoreTapVersion", _)) ++
                blocks(seed, "withTapLock(").flatMap(offending("seedTapsWith", _)) ++
                helpers.flatMap { case (sig, body) => offending("TapConfigIO." + sig, body.substring(body.indexOf("withTapLock("))) }
        assert(problems.isEmpty, problems.mkString("\n"))
        // The routes that use the helper never wrap it in a lock of their own.
        for (
            (file, sig) <- Seq(
                "api/CatalogAPIController.scala" -> "def renameCatalog(",
                "api/CatalogAPIController.scala" -> "def deleteCatalog(",
                "api/PipelineAPIController.scala" -> "def renamePipeline("
            )
        ) {
            val body = methodBody(source(Main + file), sig)
            assert(body.contains("TapConfigIO.updateIfSame("), sig + " writes tap members through TapConfigIO.updateIfSame")
            assert(blocks(body, "withPipelineLock(").forall(!_.contains("updateIfSame(")), sig + ": a tap write inside a pipeline lock")
        }
    }
}
