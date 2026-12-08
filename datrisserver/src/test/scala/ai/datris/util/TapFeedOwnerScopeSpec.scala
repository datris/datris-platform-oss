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
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

/** Story: A tap run reads and feeds only what the people behind the tap may
  * read and feed (enforcement), plans/stories/tap-runs-hold-owner-scope-enforced.md,
  * Part B and Acceptance bullet 7 (`TapFeedOwnerScopeSpec`), under the
  * owner's ruling of 2026-12-01 (E9 b for limited owners; E10 a).
  *
  * Required behaviour:
  *  - On every covered run kind of a stored tap (mode "run": a scheduled run,
  *    a scheduled retry, a manual run; ordered enable and recovery replays of
  *    `POST /tap/run` reach TapRunner as trigger "manual"), a tap whose owner
  *    is limited and may not load into the target
  *    ([[TapOwnerScopeScan.feedOutsideOwner]], the same predicate the doctor
  *    row uses) writes nothing to the pipeline and records the failure: the
  *    result's error and the tap's `lastRunError` say
  *    "Tap '<name>' was not run: its owner may not load into the target pipeline",
  *    the tap is stamped `failure`, the run log is a `failure`, and the
  *    incremental state is not committed.
  *  - Aimed at a pipeline the owner may load into, it feeds; an
  *    administrator-owned tap feeds anywhere; test mode never checks the feed.
  *  - A tap whose owner no longer exists (E10) does not feed, whatever its
  *    enabled flag or schedule; a tap with no target has nothing to refuse.
  *  - A store failure while resolving the owner fails the run (the lookup is
  *    on the run thread now), and nothing is fed.
  *  - A load-checked owner that is not limited (the rag-builder shape) is
  *    refused the same way when it may not load into the target (E9, enforced
  *    by plans/stories/tap-run-warned-rules-enforced.md; v1.65.0 only listed
  *    it); a catalog placeholder tap is never refused (E5).
  *
  * Driven like TapFeedOwnerReportSpec: TapRunner.effects and
  * TapScriptRunner.executeOverride, no Mongo, no MinIO, no sidecar.
  *
  * Pinned seam (does not exist at 24ce3e09; Part A adds it, because every run
  * of a stored tap is held to its owner AND its last editor):
  * {{{
  * object TapRunner {
  *   trait Effects {
  *     ... // unchanged, including resolveOwner
  *     /** The identities the tap's last editor stands for today
  *       * (TapPrincipal.editorWith over the newest version's author): Nil when
  *       * the author names no identity. CONCRETE default (live stores). May
  *       * throw: the run then fails before anything is fed. */
  *     def resolveLastEditor(tapName: String): List[TapPrincipal.Resolution]
  *   }
  * }
  * }}}
  * Every existing TapRunner Effects fake that does not override it gets the
  * live default; the implementer must keep those specs passing (an override
  * returning Nil is the expected edit, not a weakening).
  */
class TapFeedOwnerScopeSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val root: Path = Files.createTempDirectory("tap-feed-owner-scope-spec")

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
    private val admin: ResolvedKey = APIKeyValidator.resolveFromSession(User("ada", "h", User.RoleAdmin, null, null, null))

    /** The shipped rag-builder template: load-checked (`pipeline:run:owner=self`) but not limited (unscoped read). */
    private val ragBuilder: ResolvedKey = ResolvedKey(
        None,
        "rag-builder",
        Capability.parseList(
            Seq(
                "pipeline:create",
                "pipeline:read",
                "pipeline:run:owner=self",
                "tap:create",
                "tap:read",
                "tap:run:owner=self",
                "document:upload",
                "search:vector",
                "job:read"
            )
        ),
        isLegacyFullAccess = false
    )

    private val owners: String => Resolution = {
        case "session:rita" => Resolved(rita)
        case "sales-agent" => Resolved(salesKey)
        case "session:ada" => Resolved(admin)
        case "rag-builder" => Resolved(ragBuilder)
        case "gone-agent" => Unresolved
        case _ => Full
    }

    // ---------------------------------------------------------------- stored items

    private def pipelineIn(name: String, catalog: String, createdBy: String = "session:ada") = PipelineConfig(
        name = name,
        catalog = catalog,
        createdByKeyLabel = createdBy,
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
        Seq(pipelineIn("finance-ledger", "Finance"), pipelineIn("sales-orders", "Sales"), pipelineIn("rag-docs", "Docs", createdBy = "rag-builder"))
            .map(p => p.name -> p).toMap

    private def tapNamed(name: String, owner: String, target: String = "finance-ledger") = TapConfig(
        name = name,
        description = "d",
        targetPipeline = target,
        scriptPath = "tap-scripts/" + name + "_1a2b3c4d.py",
        cronExpression = "0 */5 * * * ?",
        catalog = "Sales",
        createdByKeyLabel = owner,
        source = "source.example",
        lastRunStatus = "success",
        lastRunTime = "2026-11-30 09:00:00 UTC"
    )

    // ---------------------------------------------------------------- fakes

    private class FakeEffects(owner: String => Resolution) extends TapRunner.Effects {
        val tapWrites = mutable.ArrayBuffer[TapConfig]()
        val runLogs = mutable.ArrayBuffer[TapRunLog]()
        val submits = mutable.ArrayBuffer[String]()
        val commits = new AtomicInteger(0)
        val ownerReads = new AtomicInteger(0)
        override def writeTap(t: TapConfig): Unit = synchronized { tapWrites += t; () }
        override def readState(tapName: String): String = null
        override def commitState(s: TapState): Unit = { commits.incrementAndGet(); () }
        override def writeRunLog(log: TapRunLog): Unit = synchronized { runLogs += log; () }
        override def readPipeline(name: String): PipelineConfig = pipelines.get(name).orNull
        // plans/stories/pipeline-rename-during-tap-run.md: a target not stored at
        // feed time is looked up among the stored pipelines (to follow a rename).
        override def readAllPipelines(): Seq[PipelineConfig] = pipelines.values.toList
        override def submit(
            staged: StagedPayload,
            sizeHint: Long,
            filename: String,
            pipeline: String,
            publisherToken: String,
            tapFeed: TapFeedInfo,
            configOverride: PipelineConfig
        ): String = synchronized { submits += pipeline; "pt-" + submits.size }
        override def resolveOwner(label: String): TapPrincipal.Resolution = { ownerReads.incrementAndGet(); owner(label) }
        // Pinned (Part A): no last editor in these cases, so only the owner decides.
        override def resolveLastEditor(tapName: String): List[TapPrincipal.Resolution] = Nil
    }

    private def stagedResult(records: Int = 3): TapScriptResult = {
        val f = Files.createTempFile(root, "staged", ".ndjson")
        val body = (1 to records).map(i => s"""{"id":$i}""").mkString("", "\n", if (records > 0) "\n" else "")
        Files.write(f, body.getBytes(StandardCharsets.UTF_8))
        TapScriptResult(
            staged = StagedPayload(f.toString, StagedFormat.NdJson, records.toLong, Files.size(f), arraySource = true),
            recordCount = records,
            error = null,
            logs = "",
            columns = java.util.Arrays.asList("id"),
            newState = "{\"cursor\":42}"
        )
    }

    private def runWith(
        tap: TapConfig,
        owner: String => Resolution = owners,
        mode: String = "run",
        trigger: String = "cron"
    ): (FakeEffects, TapScriptResult) = {
        val fx = new FakeEffects(owner)
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        TapRunner.effects = fx
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => stagedResult()
        try {
            val result = TapRunner.run(tap, mode = mode, trigger = trigger, scriptOverride = "# spec\n")
            TapOwnerScopeReport.awaitIdle()
            (fx, result)
        } finally {
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
        }
    }

    private val OwnerMayNotLoad = "was not run: its owner may not load into the target pipeline"

    /** The covered run kinds at TapRunner: (label, trigger, tap transform). */
    private val coveredRuns: Seq[(String, String, TapConfig => TapConfig)] = Seq(
        ("scheduled run", "cron", identity),
        ("scheduled retry", "cron", (t: TapConfig) => t.copy(retryCount = 1, lastRunStatus = "failure", lastRunRetrySafe = true)),
        ("manual run (also ordered enable and recovery replays of POST /tap/run)", "manual", identity)
    )

    private def assertRefusedFeed(t: TapConfig, fx: FakeEffects, r: TapScriptResult, what: String): Unit = {
        assert(fx.submits.isEmpty, what + ": nothing is written to the pipeline: " + fx.submits)
        assert(r.error != null && r.error.contains(t.name), what + ": the result records the failure naming the tap: " + r.error)
        assert(fx.tapWrites.nonEmpty && fx.tapWrites.last.lastRunStatus == "failure", what + ": " + fx.tapWrites.map(_.lastRunStatus))
        assert(fx.tapWrites.last.lastRunError != null && fx.tapWrites.last.lastRunError.contains(t.name), what + ": " + fx.tapWrites.last.lastRunError)
        assert(fx.runLogs.nonEmpty && fx.runLogs.last.status == "failure", what + ": the run log records the failure: " + fx.runLogs.map(_.status))
        assert(fx.commits.get == 0, what + ": the incremental state is not committed")
    }

    // ================================================================ owner may not load into the target

    for ((what, trigger, shape) <- coveredRuns; (who, owner) <- Seq("restricted user" -> "session:rita", "catalog-scoped key" -> "sales-agent")) {
        test("covered run, " + what + ": a tap whose " + who + " owner may not load into the target writes nothing and records the failure") {
            val t = shape(tapNamed("refused-" + trigger + "-" + owner.replace(':', '-'), owner))
            val (fx, r) = runWith(t, trigger = trigger)
            assertRefusedFeed(t, fx, r, what)
            assert(r.error.contains("Tap '" + t.name + "' " + OwnerMayNotLoad), String.valueOf(r.error))
            assert(fx.tapWrites.last.lastRunError.contains(OwnerMayNotLoad), fx.tapWrites.last.lastRunError)
        }
    }

    test("the refusal is decided by the same predicate as the doctor row (TapOwnerScopeScan.feedOutsideOwner)") {
        // the case refused above is exactly the case the row lists
        assert(TapOwnerScopeScan.feedOutsideOwner(Resolved(rita), pipelines("finance-ledger")))
        assert(!TapOwnerScopeScan.feedOutsideOwner(Resolved(rita), pipelines("sales-orders")))
    }

    test("a refused feed resolves the owner at most once and is recorded on every run, not once a day") {
        val t = tapNamed("refused-every-time", "session:rita")
        val runs = (1 to 3).map(_ => runWith(t))
        runs.foreach { case (fx, r) =>
            assertRefusedFeed(t, fx, r, "repeat")
            assert(fx.ownerReads.get <= 1, "one owner resolve per run: " + fx.ownerReads.get)
        }
    }

    // ================================================================ feeds as before

    test("pin: aimed at a pipeline the owner may load into, it feeds on every covered run") {
        for ((what, trigger, shape) <- coveredRuns; owner <- Seq("session:rita", "sales-agent")) {
            val t = shape(tapNamed("in-scope-" + trigger + "-" + owner.replace(':', '-'), owner, target = "sales-orders"))
            val (fx, r) = runWith(t, trigger = trigger)
            withClue(what + " / " + owner + ": ") {
                assert(r.error == null, String.valueOf(r.error))
                assert(fx.submits.toList == List("sales-orders"))
                assert(fx.tapWrites.last.lastRunStatus == "success")
            }
        }
    }

    test("pin: an administrator-owned tap, a full-access owner and a tap with no owner feed anywhere") {
        for (owner <- Seq("session:ada", "ui", null)) {
            val t = tapNamed("anywhere-" + String.valueOf(owner).replace(':', '-'), owner)
            val (fx, r) = runWith(t)
            assert(r.error == null && fx.submits.toList == List("finance-ledger"), owner + ": " + r.error)
        }
    }

    test("pin: test mode never checks the feed (no owner read, nothing fed, nothing stamped), even for an owner that may not load") {
        val t = tapNamed("test-mode", "session:rita")
        val (fx, r) = runWith(t, mode = "test", trigger = "manual")
        assert(r.error == null, String.valueOf(r.error))
        assert(fx.ownerReads.get == 0 && fx.submits.isEmpty && fx.tapWrites.isEmpty)
    }

    // Re-pinned by plans/stories/tap-run-warned-rules-enforced.md (E9 enforced); was: "pin (E9): a
    // load-checked owner that is not limited (rag-builder shape) still feeds a pipeline it did not
    // create, in this release".
    test("pin (E9): a load-checked owner that is not limited (rag-builder shape) is refused a pipeline it did not create, and feeds its own") {
        val t = tapNamed("rag-other", "rag-builder", target = "finance-ledger")
        for ((what, trigger, shape) <- coveredRuns) {
            val (fx, r) = runWith(shape(t), trigger = trigger)
            assert(r.error != null && r.error.contains(OwnerMayNotLoad) && fx.submits.isEmpty, what + ": " + r.error)
        }
        val own = tapNamed("rag-own", "rag-builder", target = "rag-docs")
        val (fx, r) = runWith(own)
        assert(r.error == null && fx.submits.toList == List("rag-docs"))
    }

    // Lead ruling on review round 1, finding 4: only a GENUINE catalog placeholder
    // (TapReferenceRules.genuinePlaceholder: no script, no repository path, no secret,
    // not HTTP) is exempt; a tap merely named like one is judged like any tap.
    // Was: "pin (E5): a catalog placeholder tap is never refused, whatever its owner"
    // (any tap with the placeholder name).
    test("pin (E5): a genuine catalog placeholder tap is never refused, whatever its owner") {
        for (owner <- Seq("session:rita", "gone-agent")) {
            val t = tapNamed(CatalogOps.Placeholder.name("Sales"), owner).copy(scriptPath = null)
            val (fx, r) = runWith(t)
            assert(r.error == null && fx.submits.toList == List("finance-ledger"), owner + ": " + r.error)
        }
    }

    test(
        "a tap named like a catalog placeholder that has a script is judged like any tap: refused when its owner may not load into the target or no longer exists"
    ) {
        for (owner <- Seq("session:rita", "gone-agent")) {
            val t = tapNamed(CatalogOps.Placeholder.name("Sales"), owner)
            val (fx, r) = runWith(t)
            assertRefusedFeed(t, fx, r, owner)
        }
    }

    // ================================================================ owner no longer exists (E10)

    test("a tap whose owner no longer exists does not feed on any covered run, enabled, disabled or unscheduled") {
        for ((what, trigger, shape) <- coveredRuns) {
            val t = shape(tapNamed("orphan-" + trigger, "gone-agent", target = "sales-orders"))
            val (fx, r) = runWith(t, trigger = trigger)
            assertRefusedFeed(t, fx, r, what)
        }
        for (shape <- Seq((t: TapConfig) => t.copy(enabled = false), (t: TapConfig) => t.copy(cronExpression = null))) {
            val t = shape(tapNamed("orphan-idle", "gone-agent", target = "sales-orders"))
            val (fx, r) = runWith(t, trigger = "manual")
            assertRefusedFeed(t, fx, r, "disabled or unscheduled, run by hand")
        }
    }

    test("pin: a tap with no target pipeline has nothing to feed, so an owner that no longer exists does not fail its run") {
        val t = tapNamed("orphan-no-target", "gone-agent", target = null)
        val (fx, r) = runWith(t)
        assert(r.error == null && fx.submits.isEmpty, String.valueOf(r.error))
        assert(fx.tapWrites.last.lastRunStatus == "success")
    }

    // ================================================================ store failure

    test("a store failure while resolving the owner fails the run, and nothing is fed") {
        val t = tapNamed("owner-store-down", "session:rita", target = "sales-orders")
        val (fx, r) = runWith(t, owner = _ => throw new IllegalStateException("user store down"))
        assert(r.error != null, "the run fails")
        assert(fx.submits.isEmpty, "nothing is fed: " + fx.submits)
        assert(fx.tapWrites.nonEmpty && fx.tapWrites.last.lastRunStatus == "failure", fx.tapWrites.map(_.lastRunStatus).toString)
        assert(fx.runLogs.nonEmpty && fx.runLogs.last.status == "failure")
        assert(fx.commits.get == 0)
    }

    // PROPOSED (the story says only "a store failure fails the run"): an answer of
    // null is not a resolution, so it is treated like a failed read.
    test("(proposed) an owner lookup that answers nothing (null) fails the run rather than feeding unchecked") {
        val t = tapNamed("owner-null-answer", "session:rita", target = "sales-orders")
        val (fx, r) = runWith(t, owner = _ => null)
        assert(r.error != null && fx.submits.isEmpty, String.valueOf(r.error))
    }

    // ================================================================ plans/stories/tap-run-warned-rules-enforced.md

    // Story: the four tap-run rules `datris doctor` warned about in v1.65.0 are
    // enforced (owner rulings 2026-12-07: D2 a, D4 a, D5 a).
    //  - E9: a push run of a tap whose owner is a load-checked but NOT limited
    //    key (the rag-builder shape) aimed at a stored pipeline that key may not
    //    load into is refused before its script runs, API keys on or off, with
    //    the existing `feedOutsideOwnerError` text, not retry-safe, and one
    //    `tap/feed-outside-owner-scope` audit row (`denied`, `enforced: true`,
    //    new metadata `reason: owner-load-checked`).
    //  - E7: with API keys on, an owner `anonymous` that is also the label of a
    //    live key resolves to that key (`TapPrincipal.resolve` through
    //    `resolveWith`, the Effects default), so its push run is refused when
    //    that key may not load (`reason: owner-label-is-key`).
    // The pin "pin (E9) ... still feeds ..., in this release" above is the
    // v1.65.0 behaviour the implementer re-pins (it flips).

    private def feedRows(tapName: String): List[AuditEntry] =
        audit
            .synchronized(audit.toList)
            .filter(e => e.category == "tap" && e.action == TapOwnerScopeReport.FeedOutsideOwnerAction && e.resourceName.contains(tapName))

    private def md(e: AuditEntry, field: String): String =
        e.metadata.flatMap(m => Option(m.get(field))).filter(!_.isJsonNull).map(_.getAsString).orNull

    /** A run that counts how often the script ran. */
    private def runCounting(
        tap: TapConfig,
        owner: String => Resolution,
        mode: String = "run",
        trigger: String = "cron"
    ): (FakeEffects, TapScriptResult, Int) = {
        val fx = new FakeEffects(owner)
        val scripts = new AtomicInteger(0)
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        TapRunner.effects = fx
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => { scripts.incrementAndGet(); stagedResult() }
        try {
            val result = TapRunner.run(tap, mode = mode, trigger = trigger, scriptOverride = "# spec\n")
            TapOwnerScopeReport.awaitIdle()
            (fx, result, scripts.get)
        } finally {
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
        }
    }

    private def assertWarnedRefusal(t: TapConfig, fx: FakeEffects, r: TapScriptResult, scripts: Int, reason: String, what: String): Unit = {
        assertRefusedFeed(t, fx, r, what)
        assert(scripts == 0, what + ": the script ran before the refusal")
        assert(r.error.contains("Tap '" + t.name + "' " + OwnerMayNotLoad), what + ": " + r.error)
        assert(fx.tapWrites.last.lastRunError.contains(OwnerMayNotLoad), what + ": " + fx.tapWrites.last.lastRunError)
        assert(!fx.tapWrites.last.lastRunRetrySafe, what + ": a structural refusal is not retry-safe")
        assert(TapOwnerScopeReport.isFeedRefusal(t.name, r.error), what + ": not classed as a feed refusal (no AI fix, no incident): " + r.error)
        val rows = feedRows(t.name)
        assert(rows.size == 1, what + ": one tap/feed-outside-owner-scope row: " + rows)
        assert(rows.head.outcome == "denied", what + ": " + rows.head)
        assert(md(rows.head, "enforced") == "true", what + ": " + rows.head.metadata)
        assert(md(rows.head, "reason") == reason, what + ": reason metadata: " + rows.head.metadata)
    }

    private val warnedRuns: Seq[(String, String, TapConfig => TapConfig, Int)] = coveredRuns.zipWithIndex.map { case ((w, tr, s), i) => (w, tr, s, i) }

    // ---------------------------------------------------------------- E9

    for ((what, trigger, shape, i) <- warnedRuns) {
        test(
            "E9, " + what + ": a tap owned by a load-checked, not limited key aimed at a pipeline that key did not create writes nothing and records the refusal"
        ) {
            val t = shape(tapNamed("warned-e9-" + i, "rag-builder", target = "finance-ledger"))
            val (fx, r, scripts) = runCounting(t, owners, trigger = trigger)
            assertWarnedRefusal(t, fx, r, scripts, "owner-load-checked", what)
        }
    }

    test("E9: the refusal is decided by the predicate the doctor row listed (TapOwnerScopeScan.feedOutsideLoadChecked)") {
        assert(TapOwnerScopeScan.feedOutsideLoadChecked(Resolved(ragBuilder), pipelines("finance-ledger")))
        assert(!TapOwnerScopeScan.feedOutsideLoadChecked(Resolved(ragBuilder), pipelines("rag-docs")))
    }

    test("pin (passes today and after), E9: aimed at a pipeline the key created, it feeds on every covered run") {
        for ((what, trigger, shape, i) <- warnedRuns) {
            val t = shape(tapNamed("warned-e9-own-" + i, "rag-builder", target = "rag-docs"))
            val (fx, r, _) = runCounting(t, owners, trigger = trigger)
            assert(r.error == null && fx.submits.toList == List("rag-docs"), what + ": " + r.error)
            assert(feedRows(t.name).isEmpty, what)
        }
    }

    test("E9: with API keys off the same tap is refused the same way (the feed rule does not depend on API keys)") {
        ScopeDenialFixtures.install(env.copy(useApiKeys = false))
        val t = tapNamed("warned-e9-keys-off", "rag-builder", target = "finance-ledger")
        val (fx, r, scripts) = runCounting(t, owners, trigger = "manual")
        assertWarnedRefusal(t, fx, r, scripts, "owner-load-checked", "keys off")
        val own = tapNamed("warned-e9-keys-off-own", "rag-builder", target = "rag-docs")
        val (fxOwn, rOwn, _) = runCounting(own, owners, trigger = "manual")
        assert(rOwn.error == null && fxOwn.submits.toList == List("rag-docs"), String.valueOf(rOwn.error))
    }

    test("pin (passes today and after), E9: test mode never checks the feed (no owner read, nothing fed, nothing stamped)") {
        val t = tapNamed("warned-e9-test", "rag-builder", target = "finance-ledger")
        val (fx, r, _) = runCounting(t, owners, mode = "test", trigger = "manual")
        assert(r.error == null, String.valueOf(r.error))
        assert(fx.ownerReads.get == 0 && fx.submits.isEmpty && fx.tapWrites.isEmpty)
        assert(feedRows(t.name).isEmpty)
    }

    test("pin (passes today and after), E9: a target that is not stored is left to the feed (not refused before the script)") {
        val t = tapNamed("warned-e9-missing-target", "rag-builder", target = "not-created-yet")
        val (fx, r, scripts) = runCounting(t, owners, trigger = "manual")
        assert(scripts == 1, "the script runs")
        assert(r.error == null || !TapOwnerScopeReport.isFeedRefusal(t.name, r.error), String.valueOf(r.error))
        // Re-pinned (plans/stories/pipeline-rename-during-tap-run.md, D3): a
        // target that is not stored and that no rename leads to is never fed.
        assert(fx.submits.isEmpty, fx.submits.toString)
        assert(r.error == TapRunner.targetGoneError("not-created-yet"), String.valueOf(r.error))
        assert(feedRows(t.name).isEmpty)
    }

    // ---------------------------------------------------------------- E7: owner 'anonymous' that is a live key

    /** The live key store answered through APIKeyValidator.resolveByLabelOverride; reads counted. */
    private def withKeyStore[T](answer: String => Option[ResolvedKey])(body: AtomicInteger => T): T = {
        val reads = new AtomicInteger(0)
        val saved = APIKeyValidator.resolveByLabelOverride
        APIKeyValidator.resolveByLabelOverride = l => { reads.incrementAndGet(); answer(l) }
        try body(reads)
        finally APIKeyValidator.resolveByLabelOverride = saved
    }

    /** The production owner rule (the Effects default). */
    private val liveOwner: String => Resolution = l => TapPrincipal.resolve(l)

    /** A key issued as `anonymous` before such labels were refused: load-checked, not limited. */
    private val anonymousLoadChecked: ResolvedKey = ragBuilder.copy(label = "anonymous")

    /** A key issued as `anonymous`, limited to catalog Sales. */
    private val anonymousSales: ResolvedKey = salesKey.copy(label = "anonymous")

    for ((what, trigger, shape, i) <- warnedRuns; (shapeName, anonKey) <- Seq("load-checked" -> anonymousLoadChecked, "catalog-limited" -> anonymousSales)) {
        test(
            "E7, " + what + ": with API keys on, an anonymous-owned tap is refused when a live " + shapeName + " key labelled anonymous may not load into the target"
        ) {
            withKeyStore(l => if (l == "anonymous") Some(anonKey) else None) { _ =>
                val t = shape(tapNamed("warned-e7-" + shapeName + "-" + i, "anonymous", target = "finance-ledger"))
                val (fx, r, scripts) = runCounting(t, liveOwner, trigger = trigger)
                assertWarnedRefusal(t, fx, r, scripts, "owner-label-is-key", what + " / " + shapeName)
            }
        }
    }

    test("pin (passes today and after), E7: with no key labelled anonymous, an anonymous-owned tap feeds") {
        withKeyStore(_ => None) { _ =>
            val t = tapNamed("warned-e7-no-key", "anonymous", target = "finance-ledger")
            val (fx, r, _) = runCounting(t, liveOwner, trigger = "manual")
            assert(r.error == null && fx.submits.toList == List("finance-ledger"), String.valueOf(r.error))
            assert(feedRows(t.name).isEmpty)
        }
    }

    test("pin (passes today and after), E7: with API keys off, an anonymous-owned tap feeds and no key is read") {
        ScopeDenialFixtures.install(env.copy(useApiKeys = false))
        withKeyStore(l => if (l == "anonymous") Some(anonymousSales) else None) { reads =>
            val t = tapNamed("warned-e7-keys-off", "anonymous", target = "finance-ledger")
            val (fx, r, _) = runCounting(t, liveOwner, trigger = "manual")
            assert(r.error == null && fx.submits.toList == List("finance-ledger"), String.valueOf(r.error))
            assert(reads.get == 0, "a key was read with API keys off: " + reads.get)
        }
    }

    test("pin (passes today and after), E7: an anonymous key that may load into the target lets the tap feed") {
        withKeyStore(l => if (l == "anonymous") Some(anonymousSales) else None) { _ =>
            val t = tapNamed("warned-e7-may-load", "anonymous", target = "sales-orders")
            val (fx, r, _) = runCounting(t, liveOwner, trigger = "manual")
            assert(r.error == null && fx.submits.toList == List("sales-orders"), String.valueOf(r.error))
        }
    }
}
