package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.auth.TapPrincipal.{Full, Resolution}
import ai.datris.controller.PipelineNotStoredException
import ai.datris.model._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList}
import scala.collection.JavaConverters._

/** plans/stories/pipeline-rename-during-tap-run.md, review round 1:
  *  - finding 1 (lead ruling): a target that is not stored is followed only
  *    with evidence that the rename was of this tap's target (the stored tap
  *    now points at the new name); otherwise D3, nothing submitted;
  *  - finding 2: a rename landing between the run's target read and its
  *    hand-off (the notifier answers PipelineNotStoredException) is followed
  *    once, in the record lane and the document lane; unfollowable -> D3,
  *    nothing left "staged" or "failed" in the document ledger;
  *  - finding 4: a D3 run asks no AI fix and opens no incident;
  *  - finding 5: a CSV projection failure and an incompatible document
  *    target stay not retry-safe; a target read failure is retry-safe;
  *  - finding 11: no tap or pipeline lock is held when the tap lane enters
  *    the ingest gate (behavioural, through ProductionEffects.submit).
  * Driven with a fake Effects and TapScriptRunner.executeOverride; no Mongo. */
class TapFeedRenameEvidenceSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val root: Path = Files.createTempDirectory("tap-feed-rename-evidence-spec")
    private val env: DatrisEnvironment = ScopeDenialFixtures
        .auditEnv()
        .copy(tempDir = root.toString, pipelineTableName = null, tapTableName = "test-tap", tapLogTableName = "test-tap-log")
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(env)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        PipelineIngestGate.enterProbe = null
        ScopeDenialFixtures.install(savedValues)
    }

    private def d3(p: String): String =
        "Target pipeline " + p + " no longer exists (it was deleted, or renamed and the new name could not be determined); nothing was loaded. " +
            "Point the tap at a pipeline and run it again."

    private def pipeline(name: String, previous: Seq[String] = Nil, csv: Boolean = false): PipelineConfig = PipelineConfig(
        name = name,
        catalog = "Sales",
        previousNames = if (previous.isEmpty) null else new java.util.ArrayList[String](previous.asJava),
        source = Source(
            schemaProperties = SchemaProperties("db", new java.util.ArrayList[SchemaField](java.util.Arrays.asList(SchemaField("id", "int")))),
            fileAttributes = if (csv) FileAttributes(csvAttributes = CsvAttributes()) else FileAttributes(jsonAttributes = JsonAttributes())
        ),
        destination = Destination(
            schemaProperties = SchemaProperties("db", new java.util.ArrayList[SchemaField](java.util.Arrays.asList(SchemaField("id", "int")))),
            database = Database(dbName = "db", schema = "public", table = "rn_rows")
        )
    )

    private def docPipeline(name: String, previous: Seq[String] = Nil, catalog: String = "Sales"): PipelineConfig =
        pipeline(name, previous).copy(
            catalog = catalog,
            source = Source(fileAttributes = FileAttributes(unstructuredAttributes = UnstructuredAttributes())),
            destination = Destination(qdrant = QdrantConfig("rn_docs", ChunkingConfig(), null, null, null))
        )

    private def tap(name: String, target: String = "rn_p", createdAt: String = "2026-12-01 09:00:00 UTC", owner: String = null): TapConfig = TapConfig(
        name = name,
        createdByKeyLabel = owner,
        description = "d",
        targetPipeline = target,
        scriptPath = "tap-scripts/" + name + "_1a2b3c4d.py",
        catalog = "Sales",
        createdAt = createdAt
    )

    private class Fake(initial: Seq[PipelineConfig], owner: String => Resolution = _ => Full) extends TapRunner.Effects {
        val pipelines = new ConcurrentHashMap[String, PipelineConfig]()
        initial.foreach(p => pipelines.put(p.name, p))
        val taps = new ConcurrentHashMap[String, TapConfig]()
        val statuses = new CopyOnWriteArrayList[TapConfig]()
        val runLogs = new CopyOnWriteArrayList[TapRunLog]()
        val commits = new CopyOnWriteArrayList[TapState]()
        val submits = new CopyOnWriteArrayList[String]() // accepted hand-offs
        val refused = new CopyOnWriteArrayList[String]() // PipelineNotStoredException answers
        val docSubmits = new CopyOnWriteArrayList[String]()
        val ledger = new ConcurrentHashMap[String, TapDocumentLedger]()
        val ledgerWrites = new CopyOnWriteArrayList[String]() // statuses written
        @volatile var readFailure: String = null

        /** Runs once, at the first hand-off, before it is answered (a rename landing then). */
        @volatile var atFirstHandOff: () => Unit = () => ()

        /** Runs at every hand-off with its index (0 = first), before it is answered. */
        @volatile var atHandOff: Int => Unit = (_: Int) => ()
        @volatile var readAllFailure: String = null
        @volatile var readTapFailure: String = null
        private var handOffs = 0
        @volatile var submitOverride: (StagedPayload, Long, String, String, String, TapFeedInfo, PipelineConfig) => String = null
        private var handedOff = false

        def rename(from: String, to: PipelineConfig): Unit = {
            pipelines.put(to.name, to)
            taps.asScala.foreach { case (n, t) => if (t.targetPipeline == from) taps.put(n, t.copy(targetPipeline = to.name)) }
            pipelines.remove(from)
            ()
        }

        private def handOff(p: String): Unit = synchronized {
            if (!handedOff) { handedOff = true; atFirstHandOff() }
            atHandOff(handOffs)
            handOffs += 1
            if (!pipelines.containsKey(p)) { refused.add(p); throw new PipelineNotStoredException(p) }
        }

        override def writeTap(t: TapConfig): Unit = { statuses.add(t); () }
        override def updateRunState(t: TapConfig, delta: TapConfig => TapConfig): Unit = { statuses.add(delta(t)); () }
        override def readState(n: String): String = null
        override def commitState(s: TapState): Unit = { commits.add(s); () }
        override def writeRunLog(log: TapRunLog): Unit = { runLogs.add(log); () }
        override def readPipeline(name: String): PipelineConfig = {
            if (readFailure != null) throw new RuntimeException(readFailure)
            pipelines.get(name)
        }
        override def readAllPipelines(): Seq[PipelineConfig] = {
            if (readAllFailure != null) throw new RuntimeException(readAllFailure)
            pipelines.values.asScala.toList
        }
        override def readTap(name: String): TapConfig = {
            if (readTapFailure != null) throw new RuntimeException(readTapFailure)
            taps.get(name)
        }
        override def submit(
            staged: StagedPayload,
            sizeHint: Long,
            filename: String,
            p: String,
            publisherToken: String,
            tapFeed: TapFeedInfo,
            configOverride: PipelineConfig
        ): String = {
            val o = submitOverride
            if (o != null) return o(staged, sizeHint, filename, p, publisherToken, tapFeed, configOverride)
            handOff(p)
            submits.add(p)
            "pt-" + submits.size
        }
        override def resolveOwner(label: String): Resolution = owner(label)
        override def resolveLastEditor(tapName: String): List[Resolution] = Nil
        override def resolveScriptAuthor(t: TapConfig): List[Resolution] = Nil
        override def enabledRepo(): Option[CodeRepoConfig] = None
        override def knownDocumentHashes(tapName: String): Map[String, String] = Map.empty
        override def readDocument(tapName: String, uri: String): TapDocumentLedger = ledger.get(uri)
        override def writeDocument(e: TapDocumentLedger): Unit = { ledger.put(e.uri, e); ledgerWrites.add(e.status); () }
        override def deleteDocument(tapName: String, uri: String): Unit = { ledger.remove(uri); () }
        override def stageDocument(key: String, bytes: Array[Byte]): Unit = ()
        override def submitDocument(bytes: Array[Byte], filename: String, p: String, publisherToken: String, tapFeed: TapFeedInfo): String = {
            handOff(p)
            docSubmits.add(p)
            "dt-" + docSubmits.size
        }

        def lastStatus: TapConfig = statuses.asScala.last
        def lastLog: TapRunLog = runLogs.asScala.last
    }

    private def staged(records: Int = 3, body: String = null): TapScriptResult = {
        val f = Files.createTempFile(root, "staged", ".ndjson")
        val text = Option(body).getOrElse((1 to records).map(i => s"""{"id":$i}""").mkString("", "\n", "\n"))
        Files.write(f, text.getBytes(StandardCharsets.UTF_8))
        TapScriptResult(
            staged = StagedPayload(f.toString, StagedFormat.NdJson, records.toLong, Files.size(f), arraySource = true),
            recordCount = records,
            error = null,
            logs = "fetched " + records,
            newState = """{"cursor":2}"""
        )
    }

    private def documents(n: Int): TapScriptResult = {
        val f = Files.createTempFile(root, "docs", ".ndjson")
        val content = java.util.Base64.getEncoder.encodeToString("hello".getBytes(StandardCharsets.UTF_8))
        val lines = (1 to n).map(i => s"""{"uri":"s3://docs/$i.txt","filename":"$i.txt","content":"$content"}""").mkString("", "\n", "\n")
        Files.write(f, lines.getBytes(StandardCharsets.UTF_8))
        TapScriptResult(
            staged = StagedPayload(f.toString, StagedFormat.NdJson, n.toLong, Files.size(f), arraySource = true),
            recordCount = n,
            error = null,
            logs = "fetched " + n,
            dataType = "document",
            newState = """{"cursor":2}"""
        )
    }

    private def run(fx: Fake, t: TapConfig, result: => TapScriptResult, storeTap: Boolean = true): TapScriptResult = {
        if (storeTap) fx.taps.putIfAbsent(t.name, t)
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        TapRunner.effects = fx
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => result
        try TapRunner.run(t, mode = "run", trigger = "cron", scriptOverride = "# spec\n")
        finally {
            TapOwnerScopeReport.awaitIdle()
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
        }
    }

    private def assertD3(fx: Fake, r: TapScriptResult, p: String): Unit = {
        assert(r.error == d3(p), String.valueOf(r.error))
        assert(r.targetGone, "typed D3 flag")
        assert(fx.submits.isEmpty && fx.docSubmits.isEmpty, "nothing handed off: " + fx.submits + fx.docSubmits)
        val s = fx.lastStatus
        assert(s.lastRunStatus == "failure" && s.lastRunError == d3(p) && s.lastRunRecordCount == 0 && !s.lastRunRetrySafe, s.toString)
        assert(fx.lastLog.status == "failure" && fx.lastLog.error == d3(p))
        assert(fx.commits.isEmpty, "cursor not committed")
        assert(!TapScheduler.suggestsFix(Some(r)), "no AI fix and no incident for a target that no longer exists")
    }

    // ---------------------------------------------------------------- finding 1: evidence

    test("an old alias of another pipeline is not followed: the stored tap still points at the old name -> D3, nothing submitted") {
        // sales -> sales_v1 long ago; a new sales was created, fed by T, then deleted (delete does not touch taps).
        val fx = new Fake(Seq(pipeline("sales_v1", previous = Seq("sales"))))
        val r = run(fx, tap("t_sales", target = "sales"), staged())
        assertD3(fx, r, "sales")
    }

    test("the stored tap deleted, or deleted and created again, during the run -> D3") {
        val t = tap("t_gone")
        // Renamed before the run, but the stored tap no longer exists.
        val fx1 = new Fake(Seq(pipeline("rn_q", previous = Seq("rn_p"))))
        assertD3(fx1, run(fx1, t, staged(), storeTap = false), "rn_p")
        // A tap of the same name created again (another createdAt), pointing at rn_q.
        val fx2 = new Fake(Seq(pipeline("rn_q", previous = Seq("rn_p"))))
        fx2.taps.put(t.name, tap("t_gone", target = "rn_q", createdAt = "2026-12-08 10:00:00 UTC"))
        assertD3(fx2, run(fx2, t, staged()), "rn_p")
    }

    test("with the evidence (the stored tap re-pointed), the run follows") {
        val fx = new Fake(Seq(pipeline("rn_q", previous = Seq("rn_p"))))
        fx.taps.put("t_ok", tap("t_ok", target = "rn_q"))
        val r = run(fx, tap("t_ok"), staged())
        assert(r.error == null, String.valueOf(r.error))
        assert(fx.submits.asScala.toList == List("rn_q"))
        assert(fx.lastLog.logs.contains("target pipeline rn_p was renamed to rn_q during this run; loaded into rn_q"), fx.lastLog.logs)
    }

    // ---------------------------------------------------------------- finding 2: a rename at the hand-off

    test("records: a rename landing at the hand-off is followed once (the notifier refuses the old name)") {
        val fx = new Fake(Seq(pipeline("rn_p")))
        fx.atFirstHandOff = () => fx.rename("rn_p", pipeline("rn_q", previous = Seq("rn_p")))
        val r = run(fx, tap("t_handoff"), staged(3))
        assert(r.error == null, String.valueOf(r.error))
        assert(fx.refused.asScala.toList == List("rn_p"), fx.refused.toString)
        assert(fx.submits.asScala.toList == List("rn_q"), fx.submits.toString)
        assert(fx.lastStatus.lastRunStatus == "success" && fx.lastStatus.lastRunRecordCount == 3)
        assert(fx.commits.size == 1)
        assert(fx.lastLog.logs.contains("target pipeline rn_p was renamed to rn_q during this run; loaded into rn_q"), fx.lastLog.logs)
    }

    test("records: a CSV target renamed at the hand-off is projected again and followed") {
        val fx = new Fake(Seq(pipeline("rn_p", csv = true)))
        fx.atFirstHandOff = () => fx.rename("rn_p", pipeline("rn_q", previous = Seq("rn_p"), csv = true))
        val r = run(fx, tap("t_handoff_csv"), staged(2))
        assert(r.error == null, String.valueOf(r.error))
        assert(fx.submits.asScala.toList == List("rn_q"))
    }

    test("records: the target deleted at the hand-off -> D3, nothing fed, not stored as fed") {
        val fx = new Fake(Seq(pipeline("rn_p")))
        fx.atFirstHandOff = () => { fx.pipelines.remove("rn_p"); () }
        val r = run(fx, tap("t_handoff_gone"), staged(3))
        assertD3(fx, r, "rn_p")
        assert(fx.refused.asScala.toList == List("rn_p"))
    }

    test("documents: a rename landing at the first document hand-off is followed for it and the rest; nothing marked failed") {
        val fx = new Fake(Seq(docPipeline("rn_docs_p")))
        fx.atFirstHandOff = () => fx.rename("rn_docs_p", docPipeline("rn_docs_q", previous = Seq("rn_docs_p")))
        val r = run(fx, tap("t_docs", target = "rn_docs_p"), documents(2))
        assert(r.error == null, String.valueOf(r.error))
        assert(fx.docSubmits.asScala.toList == List("rn_docs_q", "rn_docs_q"), fx.docSubmits.toString)
        assert(!fx.ledgerWrites.contains("failed"), fx.ledgerWrites.toString)
        assert(fx.ledger.values.asScala.map(_.status).toSet == Set("processed"))
        assert(fx.lastStatus.lastRunStatus == "success" && fx.lastStatus.lastRunRecordCount == 2)
        assert(fx.lastLog.logs.contains("target pipeline rn_docs_p was renamed to rn_docs_q during this run; loaded into rn_docs_q"), fx.lastLog.logs)
    }

    test("documents: the target deleted at the hand-off -> D3, the staged ledger row removed, nothing marked failed") {
        val fx = new Fake(Seq(docPipeline("rn_docs_p")))
        fx.atFirstHandOff = () => { fx.pipelines.remove("rn_docs_p"); () }
        val r = run(fx, tap("t_docs_gone", target = "rn_docs_p"), documents(2))
        assertD3(fx, r, "rn_docs_p")
        assert(fx.ledger.isEmpty, "no staged or failed row left behind: " + fx.ledger)
        assert(!fx.ledgerWrites.contains("failed"), fx.ledgerWrites.toString)
    }

    // ---------------------------------------------------------------- finding 5: retry flags

    test("retry flags: a target read failure is retry-safe; a CSV projection failure and an incompatible document target are not") {
        val read = new Fake(Seq(pipeline("rn_p")))
        read.readFailure = "config store unreachable"
        val r1 = run(read, tap("t_read"), staged())
        assert(r1.error == "config store unreachable" && read.lastStatus.lastRunRetrySafe, read.lastStatus.toString)

        val csv = new Fake(Seq(pipeline("rn_p", csv = true)))
        val r2 = run(csv, tap("t_csv"), staged(2, body = "{\"id\":1}\nnot json\n"))
        assert(r2.error != null && csv.submits.isEmpty, String.valueOf(r2.error))
        assert(!csv.lastStatus.lastRunRetrySafe, "a CSV projection failure fails the same way again: " + csv.lastStatus.lastRunError)

        val doc = new Fake(Seq(pipeline("rn_p")))
        val r3 = run(doc, tap("t_doc_incompatible"), documents(1))
        assert(r3.error != null && r3.error.contains("is not compatible with document tap"), String.valueOf(r3.error))
        assert(!doc.lastStatus.lastRunRetrySafe, "structural: not retry-safe")
    }

    // ---------------------------------------------------------------- finding 11: locks at the gate

    private object Locks {
        private def held(obj: AnyRef, field: String): Int = {
            val f = obj.getClass.getDeclaredField(field)
            f.setAccessible(true)
            f.get(obj).asInstanceOf[ConcurrentHashMap[String, ReentrantLock]].values.asScala.count(_.isHeldByCurrentThread)
        }
        def tapLocks: Int = held(TapConfigIO, "tapLocks")
        def pipelineLocks: Int = held(PipelineConfigIO, "pipelineLocks")
    }

    test("the tap lane enters the ingest gate holding no tap lock and no pipeline lock (behavioural)") {
        val seen = new CopyOnWriteArrayList[(String, Int, Int)]()
        PipelineIngestGate.enterProbe = (p: String) => {
            seen.add((p, Locks.tapLocks, Locks.pipelineLocks))
            throw new IllegalStateException("probe: stop before the store")
        }
        val fx = new Fake(Seq(pipeline("rn_p")))
        // The production hand-off (it enters the gate first).
        fx.submitOverride = (st, size, fn, p, pub, feed, co) => TapRunner.ProductionEffects.submit(st, size, fn, p, pub, feed, co)
        val r = run(fx, tap("t_locks"), staged())
        assert(r.error != null && r.error.contains("probe: stop"), String.valueOf(r.error))
        assert(seen.asScala.toList == List(("rn_p", 0, 0)), seen.toString)
    }

    // ---------------------------------------------------------------- round 2

    private def docRows(fx: Fake): Map[String, String] = fx.ledger.asScala.map { case (u, e) => u -> e.status }.toMap

    test("documents: the target deleted at the second hand-off -> the partial D3 text, count 0, cursor not committed, rows as loaded") {
        val fx = new Fake(Seq(docPipeline("rn_docs_p")))
        fx.atHandOff = i => if (i == 1) { fx.pipelines.remove("rn_docs_p"); () }
        val r = run(fx, tap("t_docs_partial", target = "rn_docs_p"), documents(3))
        val text = "Target pipeline rn_docs_p no longer exists (it was deleted, or renamed and the new name could not be determined); " +
            "1 document(s) were loaded before that and the rest were not. Point the tap at a pipeline and run it again."
        assert(r.error == text && r.targetGone, String.valueOf(r.error))
        val s = fx.lastStatus
        assert(s.lastRunStatus == "failure" && s.lastRunError == text && s.lastRunRecordCount == 0 && !s.lastRunRetrySafe, s.toString)
        assert(fx.commits.isEmpty, "cursor not committed")
        assert(
            docRows(fx) == Map("s3://docs/1.txt" -> "processed"),
            "the first document processed, the gone one's row removed, the third never staged: " + docRows(fx)
        )
        assert(fx.docSubmits.asScala.toList == List("rn_docs_p"))
    }

    test("documents: a feed-rule refusal on the followed target after a document loaded names how many loaded") {
        val sales = ResolvedKey(
            None,
            "sales-agent",
            Capability.parseList(Seq("pipeline:read:catalog=Sales", "pipeline:run:catalog=Sales", "tap:read:catalog=Sales", "tap:create:catalog=Sales")),
            isLegacyFullAccess = false
        )
        val fx = new Fake(
            Seq(docPipeline("rn_docs_p")),
            owner = {
                case "sales-agent" => ai.datris.auth.TapPrincipal.Resolved(sales)
                case _ => Full
            }
        )
        fx.atHandOff = i => if (i == 1) fx.rename("rn_docs_p", docPipeline("rn_docs_q", previous = Seq("rn_docs_p"), catalog = "Finance"))
        val r = run(fx, tap("t_docs_refused", target = "rn_docs_p", owner = "sales-agent"), documents(3))
        assert(r.error != null && r.error.startsWith("Tap 't_docs_refused' was not run: its owner may not load into the target pipeline 'rn_docs_q'"), r.error)
        assert(
            r.error.endsWith(
                "(Target pipeline 'rn_docs_p' was renamed to 'rn_docs_q' during this run; 1 document(s) were loaded before that and the rest were not.)"
            ),
            r.error
        )
        assert(!r.error.contains("nothing was loaded"), r.error)
        assert(!fx.lastStatus.lastRunRetrySafe && fx.commits.isEmpty)
        assert(docRows(fx) == Map("s3://docs/1.txt" -> "processed"), docRows(fx).toString)
    }

    test("documents: a store failure while resolving again at a hand-off fails the run (retry-safe when nothing loaded); no failed row") {
        val fx = new Fake(Seq(docPipeline("rn_docs_p")))
        fx.atFirstHandOff = () => {
            fx.rename("rn_docs_p", docPipeline("rn_docs_q", previous = Seq("rn_docs_p")))
            fx.readTapFailure = "tap store unreachable"
        }
        val r = run(fx, tap("t_docs_blip", target = "rn_docs_p"), documents(2))
        assert(r.error == "tap store unreachable" && !r.targetGone, String.valueOf(r.error))
        assert(fx.lastStatus.lastRunStatus == "failure" && fx.lastStatus.lastRunRetrySafe, fx.lastStatus.toString)
        assert(fx.commits.isEmpty && fx.docSubmits.isEmpty)
        assert(fx.ledger.isEmpty && !fx.ledgerWrites.contains("failed"), fx.ledger.toString)

        // After a document loaded: not retry-safe, and the text says one loaded.
        val fx2 = new Fake(Seq(docPipeline("rn_docs_p")))
        fx2.atHandOff = i =>
            if (i == 1) {
                fx2.rename("rn_docs_p", docPipeline("rn_docs_q", previous = Seq("rn_docs_p")))
                fx2.readAllFailure = "pipeline listing unreachable"
            }
        val r2 = run(fx2, tap("t_docs_blip2", target = "rn_docs_p"), documents(2))
        assert(r2.error == "pipeline listing unreachable (1 document(s) were loaded before this failure; the rest were not.)", r2.error)
        assert(!fx2.lastStatus.lastRunRetrySafe && fx2.commits.isEmpty)
        assert(docRows(fx2) == Map("s3://docs/1.txt" -> "processed"), docRows(fx2).toString)
    }

    test("documents: a followed target that is not compatible fails the run, not retry-safe; no failed row") {
        val fx = new Fake(Seq(docPipeline("rn_docs_p")))
        fx.atFirstHandOff = () => fx.rename("rn_docs_p", pipeline("rn_docs_q", previous = Seq("rn_docs_p")))
        val r = run(fx, tap("t_docs_incompatible", target = "rn_docs_p"), documents(1))
        assert(r.error != null && r.error.contains("'rn_docs_q' is not compatible with document tap"), String.valueOf(r.error))
        assert(!fx.lastStatus.lastRunRetrySafe && fx.commits.isEmpty)
        assert(fx.ledger.isEmpty && !fx.ledgerWrites.contains("failed"), fx.ledger.toString)
    }

    test("records: a store failure while resolving again at the hand-off is retry-safe (nothing was handed over)") {
        val fx = new Fake(Seq(pipeline("rn_p")))
        fx.atFirstHandOff = () => {
            fx.rename("rn_p", pipeline("rn_q", previous = Seq("rn_p")))
            fx.readAllFailure = "pipeline listing unreachable"
        }
        val r = run(fx, tap("t_rec_blip"), staged())
        assert(r.error == "pipeline listing unreachable" && !r.targetGone, String.valueOf(r.error))
        assert(fx.lastStatus.lastRunStatus == "failure" && fx.lastStatus.lastRunRetrySafe && fx.submits.isEmpty && fx.commits.isEmpty)
    }

    // ---------------------------------------------------------------- the run's answer names where the rows went (review follow-up)

    test("a rename there and back (A to B before the feed, B back to A at the hand-off): the result reports A, where the rows went") {
        // A was renamed to B before the run's target read; the stored tap points at B.
        val fx = new Fake(Seq(pipeline("rn_q", previous = Seq("rn_p"))))
        fx.taps.put("t_back", tap("t_back", target = "rn_q"))
        // B is renamed back to A as the feed is handed over: the notifier refuses B.
        fx.atFirstHandOff = () => fx.rename("rn_q", pipeline("rn_p", previous = Seq("rn_p", "rn_q")))
        val r = run(fx, tap("t_back"), staged(3))
        assert(r.error == null, String.valueOf(r.error))
        assert(fx.refused.asScala.toList == List("rn_q"), fx.refused.toString)
        assert(fx.submits.asScala.toList == List("rn_p"), "the rows went to A: " + fx.submits)
        assert(r.loadedInto == "rn_p", "the result names a pipeline that no longer exists: " + r.loadedInto)
    }

    test("a rename landing at the hand-off: the result reports the new name") {
        val fx = new Fake(Seq(pipeline("rn_p")))
        fx.atFirstHandOff = () => fx.rename("rn_p", pipeline("rn_q", previous = Seq("rn_p")))
        val r = run(fx, tap("t_handoff_answer"), staged(3))
        assert(r.error == null && fx.submits.asScala.toList == List("rn_q"), r.error + " / " + fx.submits)
        assert(r.loadedInto == "rn_q", String.valueOf(r.loadedInto))
    }
}
