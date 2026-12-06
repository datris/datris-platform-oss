package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.auth.TapPrincipal
import ai.datris.auth.TapPrincipal.{Full, Resolution, Resolved, Unresolved}
import ai.datris.model._
import ai.datris.util.InMemoryUserDb.grants
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: Tap runs and owner access, report-only release
  * (plans/stories/tap-runs-hold-owner-scope.md), Acceptance bullet 5, rewritten
  * for the enforcement story (plans/stories/tap-runs-hold-owner-scope-enforced.md,
  * Part B, lead ruling c): a scheduled run of a tap whose owner may not load
  * into the target, or whose owner no longer exists, is refused before its
  * script runs; the refusal writes one WARN line and one audit row with
  * outcome `denied`, at most once per tap a UTC day for scheduled runs and
  * retries; a failure while resolving the owner fails the run.
  * TapFeedOwnerScopeSpec covers the run kinds; this file keeps the report
  * release's names-only, stamp and placeholder pins.
  *
  * Driven like TapRunnerScratchSpec: TapRunner.effects and
  * TapScriptRunner.executeOverride, no Mongo, no MinIO, no sidecar. The audit
  * log is on with a test sink (AuditLog.sinkOverride); WARN lines are read off
  * the root logger.
  */
class TapFeedOwnerReportSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val root: Path = Files.createTempDirectory("tap-feed-owner-report-spec")

    private val env: DatrisEnvironment = ScopeDenialFixtures
        .auditEnv()
        .copy(tempDir = root.toString, pipelineTableName = "test-pipeline", tapTableName = "test-tap", tapLogTableName = "test-tap-log")

    private val audit = mutable.ArrayBuffer[AuditEntry]()
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(env)
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => audit.synchronized { audit += e; () }
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(savedValues)
    }

    // ---------------------------------------------------------------- identities

    private val rita: ResolvedKey = APIKeyValidator.resolveFromSession(
        User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))
    )
    private val salesKey: ResolvedKey = ResolvedKey(
        None,
        "sales-agent",
        Capability.parseList(Seq("pipeline:read:catalog=Sales", "pipeline:run:catalog=Sales", "tap:read:catalog=Sales", "tap:create:catalog=Sales")),
        isLegacyFullAccess = false
    )

    // ---------------------------------------------------------------- stored items

    private val SecretRowValue = "SENSITIVE-ROW-VALUE-7f3a"
    private val ScriptMarker = "SCRIPT-BODY-MARKER-91c2"
    private val LogMarker = "SCRIPT-LOG-MARKER-55d0"

    private def pipelineIn(name: String, catalog: String) = PipelineConfig(
        name = name,
        catalog = catalog,
        createdByKeyLabel = "session:ada",
        source = Source(
            schemaProperties = SchemaProperties("db", new java.util.ArrayList[SchemaField]()),
            fileAttributes = FileAttributes(jsonAttributes = JsonAttributes())
        ),
        destination = Destination(
            schemaProperties = SchemaProperties("db", new java.util.ArrayList[SchemaField](java.util.Arrays.asList(SchemaField("id", "int")))),
            database = Database(dbName = "db", schema = "public", table = name.replace('-', '_'))
        )
    )

    private val pipelines: Map[String, PipelineConfig] =
        Seq(pipelineIn("finance-ledger", "Finance"), pipelineIn("sales-orders", "Sales")).map(p => p.name -> p).toMap

    private def tapNamed(name: String, owner: String, target: String = "finance-ledger") = TapConfig(
        name = name,
        description = "d",
        targetPipeline = target,
        scriptPath = "taps/" + name + "/does-not-exist-in-spec.py",
        secretName = "weather-api",
        cronExpression = "0 */5 * * * ?",
        catalog = "Sales",
        createdByKeyLabel = owner,
        source = "source.example",
        lastRunStatus = "success",
        lastRunTime = "2026-11-21 09:00:00 UTC"
    )

    // ---------------------------------------------------------------- fakes

    private class FakeEffects(owner: String => Resolution) extends TapRunner.Effects {
        val scriptRuns = new AtomicInteger(0)
        val tapWrites = mutable.ArrayBuffer[TapConfig]()
        val runLogs = mutable.ArrayBuffer[TapRunLog]()
        val submits = mutable.ArrayBuffer[(String, String, PipelineConfig, TapFeedInfo, Long)]() // (pipeline, filename, override, feed, bytes)
        val ownerReads = new AtomicInteger(0)
        override def writeTap(t: TapConfig): Unit = synchronized { tapWrites += t; () }
        override def readState(tapName: String): String = null
        override def commitState(s: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = synchronized { runLogs += log; () }
        override def readPipeline(name: String): PipelineConfig = pipelines.get(name).orNull
        override def submit(
            staged: StagedPayload,
            sizeHint: Long,
            filename: String,
            pipeline: String,
            publisherToken: String,
            tapFeed: TapFeedInfo,
            configOverride: PipelineConfig
        ): String = synchronized { submits += ((pipeline, filename, configOverride, tapFeed, sizeHint)); "pt-" + submits.size }
        override def resolveOwner(label: String): TapPrincipal.Resolution = { ownerReads.incrementAndGet(); owner(label) }
        // No last editor here: only the owner decides (the expected edit for unit 2's read of it).
        override def resolveLastEditor(tapName: String): List[TapPrincipal.Resolution] = Nil
    }

    private def stagedResult(records: Int = 3, usedCallback: Boolean = false): TapScriptResult = {
        val f = Files.createTempFile(root, "staged", ".ndjson")
        val body = (1 to records).map(i => s"""{"id":$i,"note":"$SecretRowValue"}""").mkString("", "\n", if (records > 0) "\n" else "")
        Files.write(f, body.getBytes(StandardCharsets.UTF_8))
        TapScriptResult(
            staged = StagedPayload(f.toString, StagedFormat.NdJson, records.toLong, Files.size(f), arraySource = true),
            recordCount = records,
            error = null,
            logs = LogMarker,
            columns = java.util.Arrays.asList("id", "note"),
            usedCallback = usedCallback
        )
    }

    /** Runs `tap` with the fakes; returns the effects, the result and every WARN line logged. */
    private def runWith(
        tap: TapConfig,
        owner: String => Resolution,
        mode: String = "run",
        trigger: String = "cron",
        script: () => TapScriptResult = () => stagedResult()
    ): (FakeEffects, TapScriptResult, List[String]) = {
        val fx = new FakeEffects(owner)
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[ch.qos.logback.classic.Logger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        rootLogger.addAppender(appender)
        TapRunner.effects = fx
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => { fx.scriptRuns.incrementAndGet(); script() }
        try {
            val result = TapRunner.run(tap, mode = mode, trigger = trigger, scriptOverride = "# " + ScriptMarker + "\n")
            val warns = appender.list.asScala.toList.filter(_.getLevel == Level.WARN).map(_.getFormattedMessage)
            (fx, result, warns)
        } finally {
            rootLogger.detachAppender(appender)
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
        }
    }

    private def ownerRows(tapName: String): List[AuditEntry] =
        audit.synchronized(audit.toList).filter(e => e.category == "tap" && e.resourceName.contains(tapName) && e.action != "run")

    private def warnsFor(warns: List[String], tap: TapConfig): List[String] = warns.filter(w => w.contains(tap.name) && w.contains(tap.targetPipeline))

    private val fine: String => Resolution = _ => Full
    private val ritaOwns: String => Resolution = { case "session:rita" => Resolved(rita); case _ => Full }

    /** The run was refused before its script: nothing fed, the script never ran, the tap stamped failure. */
    private def assertRefused(fx: FakeEffects, result: TapScriptResult, t: TapConfig): Unit = {
        assert(result.error != null && result.error.contains("Tap '" + t.name + "' was not run"), String.valueOf(result.error))
        assert(fx.submits.isEmpty, "nothing fed: " + fx.submits)
        assert(fx.scriptRuns.get == 0, "the script never ran")
        assert(fx.tapWrites.map(_.lastRunStatus).toList == List("running", "failure"), fx.tapWrites.map(_.lastRunStatus).toString)
        assert(!fx.tapWrites.last.lastRunRetrySafe, "a retry hits the same wall")
        assert(fx.runLogs.map(_.status).toList == List("failure"))
    }

    // ================================================================ rule 3: feed outside the owner's scope

    test("a scheduled run of a tap whose owner may not load into the target is refused before its script, and records one denied row and one WARN line") {
        val t = tapNamed("rita-finance-feed", "session:rita")
        val (fx, result, warns) = runWith(t, ritaOwns)
        assertRefused(fx, result, t)
        assert(result.error.contains("its owner may not load into the target pipeline"), result.error)
        assert(warnsFor(warns, t).size == 1, warns.mkString("\n"))
        val rows = ownerRows(t.name)
        assert(rows.size == 1, rows.toString)
        val row = rows.head
        assert(row.action == "feed-outside-owner-scope" && row.outcome == "denied" && row.resourceType.contains("tap"), row.toString)
        assert(row.actor == ai.datris.audit.AuditActorInfo.System, row.toString)
        val md = row.metadata.map(_.toString).getOrElse("")
        assert(md.contains("finance-ledger"), "names the target pipeline: " + md)
        assert(md.contains("session:rita"), "names the owner: " + md)
        assert(md.contains("\"enforced\":true") && md.contains("\"trigger\":\"cron\""), md)
    }

    test("the same holds for a catalog-scoped key owner") {
        val t = tapNamed("key-finance-feed", "sales-agent")
        val (fx, result, _) = runWith(t, { case "sales-agent" => Resolved(salesKey); case _ => Full })
        assertRefused(fx, result, t)
        assert(ownerRows(t.name).map(_.action) == List("feed-outside-owner-scope"), ownerRows(t.name).toString)
    }

    test("the same tap aimed at a pipeline its owner may load into runs, feeds and succeeds as before") {
        val t = tapNamed("guard-compare", "session:rita", target = "sales-orders")
        val (fx, r, _) = runWith(t, ritaOwns)
        assert(r.error == null && fx.scriptRuns.get == 1 && fx.submits.map(_._1).toList == List("sales-orders"), String.valueOf(r.error))
        assert(fx.tapWrites.map(_.lastRunStatus).toList == List("running", "success"))
    }

    test("no record when the owner may load into the target, for a full-access owner, or for a tap with no owner") {
        val inScope = tapNamed("rita-sales-feed", "session:rita", target = "sales-orders")
        val (_, r1, w1) = runWith(inScope, ritaOwns)
        assert(r1.error == null && ownerRows(inScope.name).isEmpty && warnsFor(w1, inScope).isEmpty, ownerRows(inScope.name).toString)

        val adminOwned = tapNamed("ada-finance-feed", "session:ada")
        val adminKey = APIKeyValidator.resolveFromSession(User("ada", "h", User.RoleAdmin, null, null, null))
        val (_, r2, w2) = runWith(adminOwned, _ => Resolved(adminKey))
        assert(r2.error == null && ownerRows(adminOwned.name).isEmpty && warnsFor(w2, adminOwned).isEmpty)

        val noOwner = tapNamed("nobody-finance-feed", null)
        val (_, r3, w3) = runWith(noOwner, fine)
        assert(r3.error == null && ownerRows(noOwner.name).isEmpty && warnsFor(w3, noOwner).isEmpty)
    }

    test("the default Effects.resolveOwner resolves a tap with no owner to full access without any store read") {
        // An Effects fake that does not override resolveOwner (every existing spec's fake): a
        // null owner must not reach UserStore or the key store, which are not wired here.
        val t = tapNamed("default-seam", null)
        val fx = new TapRunner.Effects {
            val submits = new AtomicInteger(0)
            override def writeTap(tap: TapConfig): Unit = ()
            override def readState(tapName: String): String = null
            override def commitState(state: TapState): Unit = ()
            override def writeRunLog(log: TapRunLog): Unit = ()
            override def readPipeline(name: String): PipelineConfig = pipelines.get(name).orNull
            override def submit(s: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = {
                submits.incrementAndGet(); "pt"
            }
            // No last editor in this spec (the live default reads the version store).
            override def resolveLastEditor(tapName: String): List[TapPrincipal.Resolution] = Nil
        }
        assert(fx.resolveOwner(null) == Full)
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        TapRunner.effects = fx
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => stagedResult()
        try {
            val r = TapRunner.run(t, mode = "run", trigger = "cron", scriptOverride = "# x\n")
            assert(r.error == null && fx.submits.get == 1, String.valueOf(r.error))
        } finally {
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
        }
    }

    // ================================================================ rule 4: owner no longer resolves

    test("a scheduled run of a tap whose owner no longer resolves is refused before its script, and records one denied row") {
        val t = tapNamed("orphan-feed", "gone-agent", target = "sales-orders")
        val (fx, result, warns) = runWith(t, { case "gone-agent" => Unresolved; case _ => Full })
        assertRefused(fx, result, t)
        assert(result.error.contains("no longer exists"), result.error)
        val rows = ownerRows(t.name)
        assert(rows.map(_.action) == List("owner-unresolved") && rows.head.outcome == "denied", rows.toString)
        assert(rows.head.metadata.map(_.toString).getOrElse("").contains("gone-agent"), rows.toString)
        assert(warns.count(_.contains(t.name)) == 1, warns.mkString("\n"))
    }

    // ================================================================ store failures

    test("a failure while resolving the owner fails the run before its script: nothing fed, retry-safe, no claim about the owner") {
        val t = tapNamed("flaky-owner-feed", "session:rita")
        val (fx, result, _) = runWith(t, _ => throw new IllegalStateException("user store down"))
        assert(result.error != null && result.error.contains("could not be checked") && result.error.contains("user store down"), String.valueOf(result.error))
        assert(fx.submits.isEmpty && fx.scriptRuns.get == 0)
        assert(fx.tapWrites.map(_.lastRunStatus).toList == List("running", "failure"), fx.tapWrites.map(_.lastRunError).toString)
        assert(fx.tapWrites.last.lastRunRetrySafe, "nothing was fed, so a retry is safe")
        assert(!ownerRows(t.name).exists(_.action == "feed-outside-owner-scope"), "nothing is claimed about an owner that could not be read")
    }

    test("a failure in the audit write of a refusal does not change the run's outcome") {
        AuditLog.sinkOverride = (_: AuditEntry) => throw new IllegalStateException("audit sink down")
        val t = tapNamed("audit-down-feed", "session:rita")
        val (fx, result, _) = runWith(t, ritaOwns)
        assertRefused(fx, result, t)
        assert(result.error.contains("its owner may not load into the target pipeline"), result.error)
    }

    test("an owner lookup that answers null fails the run rather than feeding unchecked") {
        val t = tapNamed("null-answer-feed", "session:rita")
        val (fx, result, _) = runWith(t, _ => null)
        assert(result.error != null && fx.submits.isEmpty && fx.scriptRuns.get == 0, String.valueOf(result.error))
    }

    // ================================================================ no secrets, scripts or data in the record

    test("the refusal row and line carry names only: no record values, script text, script logs or secret name") {
        val t = tapNamed("names-only-feed", "session:rita")
        val (_, _, warns) = runWith(t, ritaOwns)
        val rows = ownerRows(t.name)
        assert(rows.size == 1, rows.toString)
        val text = rows.head.toJson.toString + "\n" + warnsFor(warns, t).mkString("\n")
        for (marker <- Seq(SecretRowValue, ScriptMarker, LogMarker, "weather-api"))
            assert(!text.contains(marker), "record carries '" + marker + "': " + text)
    }

    // ================================================================ when the rule is checked

    test("a test run never checks the feed: no owner read, no record, nothing written to the tap") {
        val t = tapNamed("test-mode-feed", "session:rita")
        val (fx, result, warns) = runWith(t, ritaOwns, mode = "test", trigger = "manual")
        assert(result.error == null)
        assert(fx.ownerReads.get == 0, "a test run resolves no owner")
        assert(fx.submits.isEmpty && fx.tapWrites.isEmpty, "a test run feeds and stamps nothing, as before")
        assert(ownerRows(t.name).isEmpty && warnsFor(warns, t).isEmpty)
    }

    test("the owner is resolved once per push run, before the script; a run that may feed then runs its script as before") {
        val t = tapNamed("once-per-run-feed", "session:rita", target = "sales-orders")
        val (fx, _, _) = runWith(t, ritaOwns)
        assert(fx.ownerReads.get == 1 && fx.scriptRuns.get == 1, (fx.ownerReads.get, fx.scriptRuns.get).toString)
        val empty = tapNamed("empty-run-feed", "session:rita", target = "sales-orders")
        val (fx0, r0, _) = runWith(empty, ritaOwns, script = () => stagedResult(records = 0))
        assert(r0.error == null && fx0.submits.isEmpty && fx0.ownerReads.get == 1)
        val noTarget = tapNamed("no-target-feed", "session:rita", target = null)
        val (fx1, r1, _) = runWith(noTarget, ritaOwns)
        // A tap with no target is not refused by the feed rule; its owner is still read once,
        // for who its callback reads are held to (unit 2; was: no owner read).
        assert(r1.error == null && fx1.ownerReads.get == 1, "a tap with no target is not refused, and its owner is read once")
    }

    test("repeated scheduled refusals of the same tap: every run is refused, with one audit row and one WARN line a UTC day") {
        val saved = TapOwnerScopeReport.today
        val day = new java.util.concurrent.atomic.AtomicLong(31000L)
        TapOwnerScopeReport.today = () => day.get
        try {
            val t = tapNamed("every-five-minutes-feed", "session:rita")
            val all = (1 to 3).map(_ => runWith(t, ritaOwns))
            all.foreach { case (fx, r, _) => assertRefused(fx, r, t) }
            assert(ownerRows(t.name).size == 1, ownerRows(t.name).toString)
            assert(all.map { case (_, _, w) => warnsFor(w, t).size }.sum == 1, all.map(_._3).toString)
            day.incrementAndGet()
            runWith(t, ritaOwns)
            assert(ownerRows(t.name).size == 2, "a new day records again: " + ownerRows(t.name))
        } finally TapOwnerScopeReport.today = saved
    }

    test("manual runs refused by the feed rule are recorded every time") {
        val t = tapNamed("manual-refusals-feed", "session:rita")
        (1 to 3).foreach { _ =>
            val (fx, r, _) = runWith(t, ritaOwns, trigger = "manual")
            assertRefused(fx, r, t)
        }
        val rows = ownerRows(t.name)
        assert(rows.size == 3 && rows.forall(r => r.outcome == "denied" && r.metadata.exists(_.toString.contains("\"trigger\":\"manual\""))), rows.toString)
    }

    // ================================================================ the additive lastRunUsedCallback stamp

    test("a run whose script used the callback stamps lastRunUsedCallback on the tap; one that did not stamps false") {
        val t = tapNamed("stamp-feed", null)
        val (fxUsed, rUsed, _) = runWith(t, fine, script = () => stagedResult(usedCallback = true))
        assert(rUsed.usedCallback, "the result carries the mark")
        assert(fxUsed.tapWrites.last.lastRunStatus == "success" && fxUsed.tapWrites.last.lastRunUsedCallback, fxUsed.tapWrites.toString)
        val (fxQuiet, _, _) = runWith(t.copy(lastRunUsedCallback = true), fine, script = () => stagedResult(usedCallback = false))
        assert(!fxQuiet.tapWrites.last.lastRunUsedCallback, "the mark is per run, not sticky")
        // nothing else differs between the two runs' tap writes
        assert(fxUsed.tapWrites.map(_.copy(lastRunTime = null, lastRunUsedCallback = false)).toList ==
            fxQuiet.tapWrites.map(_.copy(lastRunTime = null, lastRunUsedCallback = false)).toList)
    }

    test("a failed run stamps the mark the same way (where lastRunRetrySafe is stamped)") {
        val t = tapNamed("stamp-failure", null)
        val (fx, r, _) = runWith(t, fine, script = () => TapScriptResult(null, 0, "boom", usedCallback = true))
        assert(r.error == "boom")
        assert(
            fx.tapWrites.last.lastRunStatus == "failure" && fx.tapWrites.last.lastRunRetrySafe && fx.tapWrites.last.lastRunUsedCallback,
            fx.tapWrites.toString
        )
    }

    test("a test run stamps nothing on the tap, used callback or not (as before)") {
        val t = tapNamed("stamp-test", null)
        val (fx, r, _) = runWith(t, fine, mode = "test", trigger = "manual", script = () => stagedResult(usedCallback = true))
        assert(r.error == null && fx.tapWrites.isEmpty)
    }

    test("a feed refusal is recognised by its run error (the scheduler asks no fix suggestion and opens no incident for it); a store failure is not") {
        val t = tapNamed("recognised-feed", "session:rita")
        val (_, refused, _) = runWith(t, ritaOwns)
        assert(TapOwnerScopeReport.isFeedRefusal(t.name, refused.error), refused.error)
        val (_, orphan, _) = runWith(t.copy(createdByKeyLabel = "gone-agent"), { case "gone-agent" => Unresolved; case _ => Full })
        assert(TapOwnerScopeReport.isFeedRefusal(t.name, orphan.error), orphan.error)
        val (_, failed, _) = runWith(t, _ => throw new IllegalStateException("user store down"))
        assert(!TapOwnerScopeReport.isFeedRefusal(t.name, failed.error), failed.error)
        assert(!TapOwnerScopeReport.isFeedRefusal("other-tap", refused.error) && !TapOwnerScopeReport.isFeedRefusal(t.name, "boom"))
    }

    // ================================================================ store failures on every run

    test("a failed owner lookup fails every run: the lookup is asked again on each run, not once a day") {
        val t = tapNamed("outage-feed", "session:rita")
        val failing: String => Resolution = _ => throw new IllegalStateException("user store down")
        val (fx1, r1, _) = runWith(t, failing)
        val (fx2, r2, _) = runWith(t, failing)
        assert(r1.error != null && r2.error != null)
        assert(fx1.ownerReads.get == 1 && fx2.ownerReads.get == 1, (fx1.ownerReads.get, fx2.ownerReads.get).toString)
        val (fx3, r3, _) = runWith(t.copy(targetPipeline = "sales-orders"), ritaOwns)
        assert(r3.error == null && fx3.submits.size == 1, "once the store answers, a tap in scope feeds")
    }

    // Lead ruling on review round 1, finding 4. Was: "a tap named like a catalog placeholder
    // is never refused or recorded at the feed; its callback reads are held like any tap's".
    test("a genuine catalog placeholder is never refused or recorded at the feed, and nothing is read for it") {
        val t = tapNamed(CatalogOps.Placeholder.name("Sales"), "gone-agent").copy(scriptPath = null, secretName = null)
        val (fx, r, warns) = runWith(t, _ => Unresolved)
        assert(r.error == null && fx.submits.size == 1)
        assert(fx.ownerReads.get == 0, "no owner lookup for a genuine placeholder")
        assert(ownerRows(t.name).isEmpty && !warns.exists(_.contains(t.name)))
    }

    test("a tap named like a catalog placeholder that has a script is refused and recorded like any tap") {
        // A manual run is recorded every time (a scheduled one once a day, which another spec may already have used).
        val t = tapNamed(CatalogOps.Placeholder.name("Sales"), "gone-agent")
        val (fx, r, _) = runWith(t, _ => Unresolved, trigger = "manual")
        assertRefused(fx, r, t)
        assert(ownerRows(t.name).map(_.action) == List("owner-unresolved"), ownerRows(t.name).toString)
    }

    // ================================================================ end-to-end oddity A (round 3): the scheduler's audit row

    test("a scheduled run refused at the feed check is not audited as a successful run") {
        val t = tapNamed("refused-cron", "session:rita")
        val fx = new FakeEffects(ritaOwns)
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        TapRunner.effects = fx
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => { fx.scriptRuns.incrementAndGet(); stagedResult() }
        try TapScheduler.cronRunAudited(t)
        finally { TapRunner.effects = savedEffects; TapScriptRunner.executeOverride = savedExec }
        val runRows = audit.synchronized(audit.toList).filter(e => e.category == "tap" && e.action == "run" && e.resourceName.contains(t.name))
        assert(runRows.nonEmpty && runRows.forall(_.outcome == "failure"), runRows.map(r => r.outcome + " " + r.errorMessage).toString)
        assert(runRows.exists(r => r.errorMessage.exists(_.contains("was not run"))), runRows.toString)
    }
}
