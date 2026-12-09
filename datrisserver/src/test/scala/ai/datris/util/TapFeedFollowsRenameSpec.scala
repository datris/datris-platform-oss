package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.auth.TapPrincipal.{Full, Resolution, Resolved}
import ai.datris.model._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import scala.collection.JavaConverters._

/** Story: A pipeline renamed while a tap run or upload is in flight
  * (plans/stories/pipeline-rename-during-tap-run.md), PART 1, Acceptance
  * bullet 2 (`TapFeedFollowsRenameSpec`), owner ruling 2026-12-08 (every
  * decision as recommended).
  *
  * A tap run whose target P is renamed while it runs follows the rename (D2):
  * when P is not stored, the target is `PipelineAliases.ownerOf(P, all)`, the
  * single live pipeline listing P in `previousNames` (a chain resolves to the
  * last name); the feed rule is evaluated again on the followed target; the
  * run log gains "target pipeline P was renamed to Q during this run; loaded
  * into Q". A target that cannot be followed (deleted, or listed by several
  * pipelines) fails the run with the D3 text, nothing fed, not retry-safe.
  * `feedStarted` moves to just before the first submit, so every other
  * failure before it is retry-safe (D3, Step 3).
  *
  * Driven like TapFeedOwnerScopeSpec (TapRunner.effects and
  * TapScriptRunner.executeOverride; no Mongo, no MinIO, no sidecar). The run
  * goes on its own thread; its script blocks on a latch while the test
  * renames (or deletes) the pipeline in the fake store, then is released:
  * no sleeps. The fake `submit` answers as v1.66.0 production answers a feed
  * into a name that is not stored (the masked "Internal error ... NoSQL
  * table" text), and records it, so "nothing is loaded under a name with no
  * pipeline" is checked on every run.
  *
  * Seams (Part 1; the Effects are a dynamic proxy, so this file compiles
  * before they exist):
  * {{{
  * object TapRunner {
  *   trait Effects {
  *     // Every stored pipeline; default PipelineConfigIO.readAll(pipelineTableName).
  *     // Read on the run thread, outside every lock, only when the target is not stored.
  *     def readAllPipelines(): Seq[PipelineConfig]   // (List / java.util.List also answered)
  *   }
  *   // Pure: stored P (`stored` = the stored config of `name`, null when not stored) -> Right(P);
  *   // else ownerOf(name, all) -> Right(its name); else Left(the D3 text).
  *   private[util] def feedTarget(name: String, stored: PipelineConfig, all: Seq[PipelineConfig]): Either[String, String]
  * }
  * }}}
  * and the document lane (`feedDocumentPipeline`) reads its target through
  * `effects.readPipeline` instead of `PipelineConfigIO.read`, so a spec can
  * see which pipeline it was handed (it still needs the ledger and the
  * object store to load: the load itself is E2E-ONLY).
  */
class TapFeedFollowsRenameSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val root: Path = Files.createTempDirectory("tap-feed-follows-rename-spec")

    // No pipeline table name: nothing in this spec may reach a config store.
    private val env: DatrisEnvironment = ScopeDenialFixtures
        .auditEnv()
        .copy(tempDir = root.toString, pipelineTableName = null, tapTableName = "test-tap", tapLogTableName = "test-tap-log")

    private val audit = new CopyOnWriteArrayList[AuditEntry]()
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(env)
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => { audit.add(e); () }
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(savedValues)
    }

    // ---------------------------------------------------------------- texts

    private def d3(p: String): String =
        "Target pipeline " + p + " no longer exists (it was deleted, or renamed and the new name could not be determined); nothing was loaded. " +
            "Point the tap at a pipeline and run it again."

    private def followLine(p: String, q: String): String = "target pipeline " + p + " was renamed to " + q + " during this run; loaded into " + q

    private val OwnerMayNotLoad = "was not run: its owner may not load into the target pipeline"

    // ---------------------------------------------------------------- stored items

    private def pipeline(name: String, catalog: String = "Sales", previous: Seq[String] = Nil): PipelineConfig = PipelineConfig(
        name = name,
        catalog = catalog,
        createdByKeyLabel = "session:ada",
        previousNames = if (previous.isEmpty) null else new java.util.ArrayList[String](previous.asJava),
        source = Source(
            schemaProperties = SchemaProperties("db", new java.util.ArrayList[SchemaField]()),
            fileAttributes = FileAttributes(jsonAttributes = JsonAttributes())
        ),
        destination = Destination(
            schemaProperties = SchemaProperties("db", new java.util.ArrayList[SchemaField](java.util.Arrays.asList(SchemaField("id", "int")))),
            database = Database(dbName = "db", schema = "public", table = "rn_rows")
        )
    )

    /** A pipeline a document tap may feed: unstructured source, vector destination. */
    private def docPipeline(name: String, previous: Seq[String] = Nil): PipelineConfig =
        pipeline(name, previous = previous).copy(
            source = Source(fileAttributes = FileAttributes(unstructuredAttributes = UnstructuredAttributes())),
            destination = Destination(qdrant = QdrantConfig("rn_docs", ChunkingConfig(), null, null, null))
        )

    private def tapNamed(name: String, target: String = "rn_p", owner: String = null): TapConfig = TapConfig(
        name = name,
        description = "d",
        targetPipeline = target,
        scriptPath = "tap-scripts/" + name + "_1a2b3c4d.py",
        cronExpression = "0 */5 * * * ?",
        catalog = "Sales",
        createdByKeyLabel = owner,
        source = "source.example",
        lastRunStatus = "success",
        lastRunTime = "2026-12-01 09:00:00 UTC"
    )

    private val salesKey: ResolvedKey = ResolvedKey(
        None,
        "sales-agent",
        Capability.parseList(Seq("pipeline:read:catalog=Sales", "pipeline:run:catalog=Sales", "tap:read:catalog=Sales", "tap:create:catalog=Sales")),
        isLegacyFullAccess = false
    )

    private val owners: String => Resolution = {
        case "sales-agent" => Resolved(salesKey)
        case _ => Full
    }

    // ---------------------------------------------------------------- the world

    /** Which tap and pipeline locks this thread holds (the real lock maps, by reflection). */
    private object Locks {
        private def held(obj: AnyRef, field: String): Int = {
            val f = obj.getClass.getDeclaredField(field)
            f.setAccessible(true)
            f.get(obj).asInstanceOf[ConcurrentHashMap[String, ReentrantLock]].values.asScala.count(_.isHeldByCurrentThread)
        }
        def tapLocks: Int = held(TapConfigIO, "tapLocks")
        def pipelineLocks: Int = held(PipelineConfigIO, "pipelineLocks")
    }

    private class World(initial: Seq[PipelineConfig], owner: String => Resolution = owners) {
        val pipelines = new ConcurrentHashMap[String, PipelineConfig]()
        initial.foreach(p => pipelines.put(p.name, p))

        val statuses = new CopyOnWriteArrayList[TapConfig]() // the run's copy after each status write
        val runLogs = new CopyOnWriteArrayList[TapRunLog]()
        val commits = new CopyOnWriteArrayList[TapState]()
        val submits = new CopyOnWriteArrayList[(String, String, PipelineConfig)]() // (pipeline, filename, configOverride)
        val submitsToMissing = new CopyOnWriteArrayList[String]()
        val pipelineReads = new CopyOnWriteArrayList[String]()
        val readAlls = new AtomicInteger(0)
        val lockViolations = new CopyOnWriteArrayList[String]()
        val unexpected = new CopyOnWriteArrayList[String]()
        @volatile var readPipelineFailure: String = null
        @volatile var readAllFailure: String = null
        @volatile var submitFailure: String = null

        // The stored taps (review round 1: a rename is followed only when the
        // stored tap was re-pointed to the new name). A rename re-points the
        // taps that target the old name, before the old row is removed, as
        // the rename route does.
        val taps = new ConcurrentHashMap[String, TapConfig]()
        val docSubmits = new CopyOnWriteArrayList[String]()
        val ledger = new ConcurrentHashMap[String, TapDocumentLedger]()

        def rename(from: String, to: PipelineConfig): Unit = {
            pipelines.put(to.name, to)
            taps.asScala.foreach { case (n, t) => if (t.targetPipeline == from) taps.put(n, t.copy(targetPipeline = to.name)) }
            pipelines.remove(from)
            ()
        }

        private def lockCheck(what: String): Unit = {
            if (Locks.tapLocks > 0) lockViolations.add(what + " under a tap lock")
            if (Locks.pipelineLocks > 0) lockViolations.add(what + " under a pipeline lock")
            ()
        }

        private val handler = new InvocationHandler {
            override def invoke(proxy: Any, m: Method, args: Array[AnyRef]): AnyRef = {
                val a: Array[AnyRef] = if (args == null) Array.empty[AnyRef] else args
                m.getName match {
                    case "toString" => "TapFeedFollowsRenameSpec.World"
                    case "hashCode" => Integer.valueOf(System.identityHashCode(this))
                    case "equals" => java.lang.Boolean.valueOf(a(0) eq proxy.asInstanceOf[AnyRef])
                    case "writeTap" => statuses.add(a(0).asInstanceOf[TapConfig]); null
                    case "updateRunState" =>
                        statuses.add(a(1).asInstanceOf[TapConfig => TapConfig](a(0).asInstanceOf[TapConfig])); null
                    case "readState" => """{"cursor":1}"""
                    case "readStateRow" => TapState(a(0).asInstanceOf[String], """{"cursor":1}""")
                    case "commitState" => commits.add(a(0).asInstanceOf[TapState]); null
                    case "commitStateIfUnchanged" => commits.add(a(1).asInstanceOf[TapState]); java.lang.Boolean.TRUE
                    case "writeRunLog" => runLogs.add(a(0).asInstanceOf[TapRunLog]); null
                    case "readPipeline" =>
                        val n = a(0).asInstanceOf[String]
                        lockCheck("readPipeline(" + n + ")")
                        pipelineReads.add(n)
                        if (readPipelineFailure != null) throw new RuntimeException(readPipelineFailure)
                        pipelines.get(n)
                    case "readAllPipelines" =>
                        lockCheck("readAllPipelines")
                        readAlls.incrementAndGet()
                        if (readAllFailure != null) throw new RuntimeException(readAllFailure)
                        val all = pipelines.values.asScala.toList
                        if (classOf[java.util.List[_]].isAssignableFrom(m.getReturnType)) new java.util.ArrayList[PipelineConfig](all.asJava) else all
                    case "submit" =>
                        val p = a(3).asInstanceOf[String]
                        val configOverride = a(6).asInstanceOf[PipelineConfig]
                        lockCheck("submit(" + p + ")")
                        if (submitFailure != null) throw new RuntimeException(submitFailure)
                        if (configOverride == null && !pipelines.containsKey(p)) {
                            // What v1.66.0 production answers (StreamNotifier, masked by the status lookup).
                            submitsToMissing.add(p)
                            throw new RuntimeException(
                                "Internal error, pipelineToken: " + java.util.UUID.randomUUID() + " was not found in the NoSQL table"
                            )
                        }
                        submits.add((p, a(2).asInstanceOf[String], configOverride))
                        "pt-" + submits.size
                    case "readTap" => taps.get(a(0).asInstanceOf[String])
                    case "knownDocumentHashes" => Map.empty[String, String]
                    case "readDocument" => ledger.get(a(0).asInstanceOf[String] + "|" + a(1).asInstanceOf[String])
                    case "writeDocument" =>
                        val e = a(0).asInstanceOf[TapDocumentLedger]; ledger.put(e.tapName + "|" + e.uri, e); null
                    case "deleteDocument" => ledger.remove(a(0).asInstanceOf[String] + "|" + a(1).asInstanceOf[String]); null
                    case "stageDocument" => null
                    case "submitDocument" =>
                        val p = a(2).asInstanceOf[String]
                        lockCheck("submitDocument(" + p + ")")
                        if (!pipelines.containsKey(p)) {
                            submitsToMissing.add(p)
                            throw new RuntimeException("Internal error, pipelineToken: " + java.util.UUID.randomUUID() + " was not found in the NoSQL table")
                        }
                        docSubmits.add(p)
                        "dt-" + docSubmits.size
                    case "resolveOwner" => owner(a(0).asInstanceOf[String])
                    case "resolveLastEditor" | "resolveScriptAuthor" => Nil
                    case "enabledRepo" => None
                    case other =>
                        unexpected.add(other)
                        throw new RuntimeException("unexpected TapRunner.Effects call: " + other)
                }
            }
        }

        val effects: TapRunner.Effects =
            Proxy
                .newProxyInstance(classOf[TapRunner.Effects].getClassLoader, Array[Class[_]](classOf[TapRunner.Effects]), handler)
                .asInstanceOf[TapRunner.Effects]

        def lastStatus: TapConfig = { assert(!statuses.isEmpty, "no status written"); statuses.asScala.last }
        def lastLog: TapRunLog = { assert(!runLogs.isEmpty, "no run log written"); runLogs.asScala.last }
    }

    // ---------------------------------------------------------------- script results

    private def stagedResult(records: Int = 3): TapScriptResult = {
        val f = Files.createTempFile(root, "staged", ".ndjson")
        val body = (1 to records).map(i => s"""{"id":$i}""").mkString("", "\n", "\n")
        Files.write(f, body.getBytes(StandardCharsets.UTF_8))
        TapScriptResult(
            staged = StagedPayload(f.toString, StagedFormat.NdJson, records.toLong, Files.size(f), arraySource = true),
            recordCount = records,
            error = null,
            logs = "fetched " + records,
            columns = java.util.Arrays.asList("id"),
            newState = """{"cursor":2}"""
        )
    }

    private def documentResult(): TapScriptResult = {
        val f = Files.createTempFile(root, "docs", ".ndjson")
        val content = java.util.Base64.getEncoder.encodeToString("hello".getBytes(StandardCharsets.UTF_8))
        Files.write(f, (s"""{"uri":"s3://docs/a.txt","filename":"a.txt","content":"$content"}""" + "\n").getBytes(StandardCharsets.UTF_8))
        TapScriptResult(
            staged = StagedPayload(f.toString, StagedFormat.NdJson, 1L, Files.size(f), arraySource = true),
            recordCount = 1,
            error = null,
            logs = "fetched 1",
            dataType = "document",
            newState = """{"cursor":2}"""
        )
    }

    // ---------------------------------------------------------------- the run, with a latch in the script

    /** Run `tap` (mode run, trigger cron) on its own thread; its script blocks
      * until `duringScript` has run on the test thread, then answers `result`. */
    private def runWith(w: World, tap: TapConfig, result: => TapScriptResult)(duringScript: => Unit): TapScriptResult = {
        val inScript = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val out = new AtomicReference[Either[Throwable, TapScriptResult]]()
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        w.taps.putIfAbsent(tap.name, tap)
        TapRunner.effects = w.effects
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => {
            inScript.countDown()
            if (!release.await(10, TimeUnit.SECONDS)) TapScriptResult(null, 0, "spec: the script was never released")
            else result
        }
        try {
            val t = new Thread(() =>
                out.set(
                    try Right(TapRunner.run(tap, mode = "run", trigger = "cron", scriptOverride = "# spec\n"))
                    catch { case e: Throwable => Left(e) }
                )
            )
            t.setDaemon(true)
            t.start()
            assert(inScript.await(10, TimeUnit.SECONDS), "the run reached its script")
            try duringScript
            finally release.countDown()
            t.join(10000)
            assert(!t.isAlive, "the run finished")
            TapOwnerScopeReport.awaitIdle()
            out.get match {
                case Right(r) => r
                case Left(e) => fail("TapRunner.run threw instead of recording the outcome: " + e, e)
            }
        } finally {
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
        }
    }

    private def assertNothingUnderAMissingName(w: World): Unit = {
        assert(w.submitsToMissing.isEmpty, "a feed was sent to a name with no pipeline: " + w.submitsToMissing)
        assert(w.lockViolations.isEmpty, "pipeline reads and submits run outside every lock: " + w.lockViolations)
    }

    private def assertNoMaskedText(what: String, texts: String*): Unit =
        texts.filter(_ != null).foreach { t =>
            assert(!t.contains("Internal error"), what + ": " + t)
            assert(!t.contains("NoSQL table"), what + ": " + t)
        }

    /** The run failed with `error`, recorded it, fed and committed nothing. */
    private def assertUnfedFailure(w: World, r: TapScriptResult, error: String, retrySafe: Boolean): Unit = {
        assert(w.submits.isEmpty, "nothing submitted: " + w.submits)
        assertNothingUnderAMissingName(w)
        assert(r.error == error, "the run's error: " + r.error)
        val s = w.lastStatus
        assert(s.lastRunStatus == "failure", s.lastRunStatus)
        assert(s.lastRunError == error, s.lastRunError)
        assert(s.lastRunRecordCount == 0, "lastRunRecordCount: " + s.lastRunRecordCount)
        assert(s.lastRunRetrySafe == retrySafe, "lastRunRetrySafe should be " + retrySafe)
        assert(w.lastLog.status == "failure" && w.lastLog.error == error, "the run log records the failure: " + w.lastLog)
        assert(w.commits.isEmpty, "the cursor is not committed: " + w.commits)
        assertNoMaskedText("failure text", r.error, s.lastRunError, w.lastLog.error)
    }

    // ================================================================ follows the rename (fails today)

    test("target renamed while the script runs: the feed goes to the new name, status success, record count kept, cursor committed, run log names both names") {
        val w = new World(Seq(pipeline("rn_p")))
        val r = runWith(w, tapNamed("rn_tap"), stagedResult(3))(w.rename("rn_p", pipeline("rn_q", previous = Seq("rn_p"))))

        assert(r.error == null, "the run succeeded: " + r.error)
        assert(w.submits.asScala.map(_._1).toList == List("rn_q"), "fed into the renamed pipeline, once: " + w.submits)
        assert(w.submits.asScala.head._3 == null, "the stored config of the new name, no override")
        assertNothingUnderAMissingName(w)
        val s = w.lastStatus
        assert(s.lastRunStatus == "success" && s.lastRunError == null, s.toString)
        assert(s.lastRunRecordCount == 3, "record count kept: " + s.lastRunRecordCount)
        assert(!s.lastRunRetrySafe, "a success is never retry-safe (as today)")
        assert(w.commits.asScala.map(_.state).toList == List("""{"cursor":2}"""), "cursor committed once: " + w.commits)
        val log = w.lastLog
        assert(log.status == "success" && log.recordCount == 3, log.toString)
        assert(Option(log.logs).exists(_.contains(followLine("rn_p", "rn_q"))), "the run log names both names: " + log.logs)
        assert(Option(log.logs).exists(_.contains("fetched 3")), "the script's own log is kept: " + log.logs)
        assert(w.readAlls.get >= 1, "the follow reads the stored pipelines")
    }

    test("a run started from a tap read just before the repoint (target already renamed at start) follows the rename") {
        val w = new World(Seq(pipeline("rn_q", previous = Seq("rn_p"))))
        // The run's copy was read before the repoint; the stored tap has it.
        w.taps.put("rn_tap_start", tapNamed("rn_tap_start").copy(targetPipeline = "rn_q"))
        val r = runWith(w, tapNamed("rn_tap_start"), stagedResult(2))(())
        assert(r.error == null, String.valueOf(r.error))
        assert(w.submits.asScala.map(_._1).toList == List("rn_q"), w.submits.toString)
        assert(w.lastStatus.lastRunStatus == "success" && w.lastStatus.lastRunRecordCount == 2)
        assert(Option(w.lastLog.logs).exists(_.contains(followLine("rn_p", "rn_q"))), w.lastLog.logs)
        assertNothingUnderAMissingName(w)
    }

    test("a rename chain resolves to the last name") {
        val w = new World(Seq(pipeline("rn_p")))
        val r = runWith(w, tapNamed("rn_chain"), stagedResult(3)) {
            w.rename("rn_p", pipeline("rn_q", previous = Seq("rn_p")))
            w.rename("rn_q", pipeline("rn_r", previous = Seq("rn_p", "rn_q")))
        }
        assert(r.error == null, String.valueOf(r.error))
        assert(w.submits.asScala.map(_._1).toList == List("rn_r"), w.submits.toString)
        assert(w.lastStatus.lastRunStatus == "success" && w.lastStatus.lastRunRecordCount == 3)
        assert(Option(w.lastLog.logs).exists(_.contains(followLine("rn_p", "rn_r"))), w.lastLog.logs)
        assertNothingUnderAMissingName(w)
    }

    test("target deleted mid-run: failure with the D3 text, nothing submitted, lastRunRetrySafe false, cursor not committed") {
        val w = new World(Seq(pipeline("rn_p"), pipeline("rn_other")))
        val r = runWith(w, tapNamed("rn_deleted"), stagedResult(3)) { w.pipelines.remove("rn_p"); () }
        assertUnfedFailure(w, r, d3("rn_p"), retrySafe = false)
    }

    test("a name listed by two pipelines is not followed") {
        val w = new World(Seq(pipeline("rn_p")))
        val r = runWith(w, tapNamed("rn_contested"), stagedResult(3)) {
            w.rename("rn_p", pipeline("rn_q1", previous = Seq("rn_p")))
            w.pipelines.put("rn_q2", pipeline("rn_q2", previous = Seq("rn_p")))
            ()
        }
        assertUnfedFailure(w, r, d3("rn_p"), retrySafe = false)
    }

    test("the followed target is refused by the feed rule: failure with the refusal text, nothing submitted") {
        // The owner may load into rn_p (Sales) but not into rn_q (Finance).
        val w = new World(Seq(pipeline("rn_p", catalog = "Sales")))
        val t = tapNamed("rn_refused", owner = "sales-agent")
        val r = runWith(w, t, stagedResult(3))(w.rename("rn_p", pipeline("rn_q", catalog = "Finance", previous = Seq("rn_p"))))

        assert(w.submits.isEmpty, "nothing submitted: " + w.submits)
        assertNothingUnderAMissingName(w)
        assert(r.error != null && r.error.contains("Tap 'rn_refused' " + OwnerMayNotLoad), "the existing refusal text: " + r.error)
        assert(r.error.contains("rn_q"), "the refusal names the followed target: " + r.error)
        val s = w.lastStatus
        assert(s.lastRunStatus == "failure" && s.lastRunError == r.error && s.lastRunRecordCount == 0, s.toString)
        assert(!s.lastRunRetrySafe, "a refusal is structural (as the feed rule at run start): not retry-safe")
        assert(w.lastLog.status == "failure", w.lastLog.toString)
        assert(w.commits.isEmpty, "the cursor is not committed")
        assert(w.pipelineReads.asScala.contains("rn_q"), "the rule read the followed target: " + w.pipelineReads)
        assertNoMaskedText("refusal", r.error)
    }

    test("a config-read failure before the first submit is retry-safe; a failure thrown by submit is not") {
        // The target's read fails (no rename): nothing fed, retry-safe, the read's own text.
        val w1 = new World(Seq(pipeline("rn_p")))
        w1.readPipelineFailure = "config store unreachable"
        val r1 = runWith(w1, tapNamed("rn_read_fails"), stagedResult(3))(())
        assertUnfedFailure(w1, r1, "config store unreachable", retrySafe = true)

        // The listing a follow needs fails: nothing fed, retry-safe.
        val w2 = new World(Seq(pipeline("rn_p")))
        w2.readAllFailure = "pipeline listing unreachable"
        val r2 = runWith(w2, tapNamed("rn_list_fails"), stagedResult(3))(w2.rename("rn_p", pipeline("rn_q", previous = Seq("rn_p"))))
        assertUnfedFailure(w2, r2, "pipeline listing unreachable", retrySafe = true)

        // Pin (passes today and after): a failure thrown by submit may have fed: not retry-safe.
        val w3 = new World(Seq(pipeline("rn_p")))
        w3.submitFailure = "destination refused the batch"
        val r3 = runWith(w3, tapNamed("rn_submit_fails"), stagedResult(3))(())
        assert(r3.error == "destination refused the batch", r3.error)
        assert(w3.lastStatus.lastRunStatus == "failure" && !w3.lastStatus.lastRunRetrySafe, w3.lastStatus.toString)
        assert(w3.commits.isEmpty)
    }

    test("a document tap follows the rename") {
        // The load itself needs the ledger and the object store (E2E-ONLY); here:
        // the document lane is handed the followed name and never says the target is gone.
        val w = new World(Seq(docPipeline("rn_docs_p")))
        val r = runWith(w, tapNamed("rn_doc_tap", target = "rn_docs_p"), documentResult())(
            w.rename("rn_docs_p", docPipeline("rn_docs_q", previous = Seq("rn_docs_p")))
        )
        val texts = Seq(r.error, w.lastStatus.lastRunError, w.lastLog.error).filter(_ != null)
        texts.foreach { t =>
            assert(!t.contains("target pipeline not found"), "F4: the document lane must follow the rename: " + t)
            assert(!t.contains("no longer exists"), "a followed rename is not a missing target: " + t)
        }
        assertNoMaskedText("document lane", texts: _*)
        assert(w.pipelineReads.asScala.contains("rn_docs_q"), "the document lane read the renamed pipeline (through effects.readPipeline): " + w.pipelineReads)
        assertNothingUnderAMissingName(w)
        assert(r.error == null, "the document run succeeded: " + r.error)
        assert(w.docSubmits.asScala.toList == List("rn_docs_q"), "the document was submitted to the renamed pipeline: " + w.docSubmits)
        assert(w.submits.isEmpty, "documents go through the document lane only: " + w.submits)
        assert(w.lastStatus.lastRunStatus == "success" && w.lastStatus.lastRunRecordCount == 1, w.lastStatus.toString)
        assert(Option(w.lastLog.logs).exists(_.contains(followLine("rn_docs_p", "rn_docs_q"))), w.lastLog.logs)
        assert(w.ledger.values.asScala.map(_.status).toList == List("processed"), "the ledger records the document as processed: " + w.ledger)
    }

    test("no failure text contains 'Internal error' or 'NoSQL table'") {
        val cases: Seq[(String, World => Unit)] = Seq(
            "deleted" -> (w => { w.pipelines.remove("rn_p"); () }),
            "listed by two" -> (w => {
                w.rename("rn_p", pipeline("rn_q1", previous = Seq("rn_p"))); w.pipelines.put("rn_q2", pipeline("rn_q2", previous = Seq("rn_p"))); ()
            }),
            "listing unreadable" -> (w => { w.readAllFailure = "pipeline listing unreachable"; w.rename("rn_p", pipeline("rn_q", previous = Seq("rn_p"))) })
        )
        for ((what, change) <- cases) {
            val w = new World(Seq(pipeline("rn_p")))
            val r = runWith(w, tapNamed("rn_text_" + what.replace(' ', '_')), stagedResult(3))(change(w))
            withClue(what + ": ") {
                assert(r.error != null, "the run failed")
                assertNoMaskedText(what, r.error, w.lastStatus.lastRunError, w.lastLog.error)
                assert(w.submitsToMissing.isEmpty, "nothing was sent to a name with no pipeline")
            }
        }
    }

    // ================================================================ feedTarget (pure; fails today: not there)

    private def feedTarget(name: String, stored: PipelineConfig, all: Seq[PipelineConfig]): Either[String, String] = {
        val m = TapRunner.getClass.getDeclaredMethods
            .find(m => m.getName.endsWith("feedTarget") && !m.getName.contains("$anonfun") && m.getParameterCount == 3)
            .getOrElse(fail(
                "seam missing (Part 1): TapRunner.feedTarget(name: String, stored: PipelineConfig, all: Seq[PipelineConfig]): Either[String, String]"
            ))
        m.setAccessible(true)
        val allArg: AnyRef =
            if (classOf[java.util.List[_]].isAssignableFrom(m.getParameterTypes()(2))) new java.util.ArrayList[PipelineConfig](all.asJava) else all.toList
        try m.invoke(TapRunner, name, stored, allArg).asInstanceOf[Either[String, String]]
        catch { case e: InvocationTargetException => throw e.getCause }
    }

    test(
        "feedTarget: stored -> itself; renamed -> the single lister; a chain -> the last name; deleted or listed twice -> the D3 text; a reused name -> the new pipeline"
    ) {
        val p = pipeline("rn_p")
        val q = pipeline("rn_q", previous = Seq("rn_p"))
        val r = pipeline("rn_r", previous = Seq("rn_p", "rn_q"))
        val other = pipeline("rn_other")
        assert(feedTarget("rn_p", p, Seq(p, other)) == Right("rn_p"))
        assert(feedTarget("rn_p", null, Seq(q, other)) == Right("rn_q"))
        assert(feedTarget("rn_p", null, Seq(r, other)) == Right("rn_r"))
        assert(feedTarget("rn_q", null, Seq(r)) == Right("rn_r"))
        assert(feedTarget("rn_p", null, Seq(other)) == Left(d3("rn_p")))
        assert(feedTarget("rn_p", null, Seq(q, pipeline("rn_q2", previous = Seq("rn_p")))) == Left(d3("rn_p")))
        assert(feedTarget("rn_p", null, Nil) == Left(d3("rn_p")))
        // A name freed by a rename and reused by a new pipeline simply is that pipeline.
        val newP = pipeline("rn_p", catalog = "Finance")
        assert(feedTarget("rn_p", newP, Seq(newP, q)) == Right("rn_p"))
    }

    // ================================================================ pins: pass today and after

    test("pin (passes today and after): a run with no rename feeds exactly as before") {
        val w = new World(Seq(pipeline("rn_p"), pipeline("rn_q", previous = Seq("rn_old"))))
        val r = runWith(w, tapNamed("rn_plain"), stagedResult(3))(())
        assert(r.error == null, String.valueOf(r.error))
        assert(w.submits.asScala.toList == List(("rn_p", "tap-rn_plain.json", null)), w.submits.toString)
        val s = w.lastStatus
        assert(s.lastRunStatus == "success" && s.lastRunRecordCount == 3 && s.lastRunError == null && !s.lastRunRetrySafe, s.toString)
        assert(w.commits.size == 1, "cursor committed")
        assert(w.lastLog.status == "success" && w.lastLog.recordCount == 3)
        assert(!Option(w.lastLog.logs).exists(_.contains("was renamed to")), "no follow line: " + w.lastLog.logs)
        assert(r.pipelineTokens != null && r.pipelineTokens.asScala.toList == List("pt-1"), String.valueOf(r.pipelineTokens))
        assertNothingUnderAMissingName(w)
    }

    test("pin (passes today and after): a name freed by a rename and reused by a new pipeline mid-run is fed as today (the new pipeline)") {
        val w = new World(Seq(pipeline("rn_p")))
        val r = runWith(w, tapNamed("rn_reused"), stagedResult(3)) {
            w.rename("rn_p", pipeline("rn_q", previous = Seq("rn_p")))
            w.pipelines.put("rn_p", pipeline("rn_p", catalog = "Sales"))
            ()
        }
        assert(r.error == null, String.valueOf(r.error))
        assert(w.submits.asScala.map(_._1).toList == List("rn_p"), w.submits.toString)
        assert(!Option(w.lastLog.logs).exists(_.contains("was renamed to")), w.lastLog.logs)
        assertNothingUnderAMissingName(w)
    }

    test("pin (passes today and after): a run reads pipelines and submits with no tap lock and no pipeline lock held, and TapRunner takes neither") {
        val w = new World(Seq(pipeline("rn_p")))
        val r = runWith(w, tapNamed("rn_locks", owner = "sales-agent"), stagedResult(3))(())
        assert(r.error == null, String.valueOf(r.error))
        assert(w.pipelineReads.size > 0 && w.submits.size == 1)
        assert(w.lockViolations.isEmpty, w.lockViolations.toString)
        val src = {
            val rel = "src/main/scala/ai/datris/util/TapRunner.scala"
            val file = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel))
                .find(java.nio.file.Files.isRegularFile(_)).getOrElse(fail(rel + " not found"))
            new String(java.nio.file.Files.readAllBytes(file), StandardCharsets.UTF_8)
        }
        assert(!src.contains("withTapLock"), "TapRunner never takes a tap lock (its status writes go through Effects)")
        assert(!src.contains("withPipelineLock"), "TapRunner never takes a pipeline lock")
    }

    // ================================================================ the run's answer names where the rows went (E2E follow-up)

    test("a followed rename: the run's result reports the pipeline the rows were loaded into (loadedInto = the new name)") {
        val w = new World(Seq(pipeline("rn_p")))
        val r = runWith(w, tapNamed("rn_answer"), stagedResult(3))(w.rename("rn_p", pipeline("rn_q", previous = Seq("rn_p"))))
        assert(r.error == null, String.valueOf(r.error))
        assert(w.submits.asScala.map(_._1).toList == List("rn_q"), w.submits.toString)
        assert(r.loadedInto == "rn_q", "the result names the old target: " + r.loadedInto)
    }

    test("a rename chain: the result reports the last name") {
        val w = new World(Seq(pipeline("rn_p")))
        val r = runWith(w, tapNamed("rn_answer_chain"), stagedResult(3)) {
            w.rename("rn_p", pipeline("rn_q", previous = Seq("rn_p")))
            w.rename("rn_q", pipeline("rn_r", previous = Seq("rn_p", "rn_q")))
        }
        assert(r.error == null && r.loadedInto == "rn_r", r.error + " / " + r.loadedInto)
    }

    test("no rename: the result reports the tap's target; a run that fed nothing reports none") {
        val w = new World(Seq(pipeline("rn_p")))
        val r = runWith(w, tapNamed("rn_answer_plain"), stagedResult(3))(())
        assert(r.error == null && r.loadedInto == "rn_p", r.error + " / " + r.loadedInto)
        val w2 = new World(Seq(pipeline("rn_p")))
        val gone = runWith(w2, tapNamed("rn_answer_gone"), stagedResult(3))(w2.pipelines.remove("rn_p"))
        assert(gone.error != null && gone.loadedInto == null, gone.error + " / " + gone.loadedInto)
    }
}
