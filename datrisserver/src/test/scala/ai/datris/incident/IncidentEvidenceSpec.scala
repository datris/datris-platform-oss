package ai.datris.incident

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditLogIO
import ai.datris.ledger.{AccessLedger, AccessRecord, LedgerFixtures, LedgerReadFake}
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{MongoDBUtil, RunProfiler}
import ai.datris.util.RunProfiler.{ColumnStats, Quantiles, Stats}
import org.bson.Document
import org.scalatest.funsuite.AnyFunSuite

import java.time.Instant

/** Story: Incident evidence model (plans/stories/self-healing-1-evidence-model.md),
  * Acceptance bullets 2 and 3 — `RunProfiler.diff` maths, `Thresholds.evaluate`
  * verdicts (table-driven) and the `IncidentEvidence` JSON round-trip.
  *
  * Units: `recordDeltaPct` / `recordDeltaVsMeanOfLastN` / `maxRecordDeltaPct`
  * are percentages (30,112 -> 29,870 is -0.80, i.e. -0.80 %); null rates and
  * DQ pass rates are fractions (0.0-1.0). */
class IncidentEvidenceSpec extends AnyFunSuite with GlobalStateFixture {

    private def num(name: String, q: Quantiles, nullRate: Double = 0.0): ColumnStats =
        ColumnStats(name, "number", nullRate, 100L, Some(q), None, None)

    private def str(name: String, nullRate: Double = 0.0): ColumnStats =
        ColumnStats(name, "string", nullRate, 3L, None, None, Some(List(("a", 2L), ("b", 1L))))

    private val q = Quantiles(1.0, 10.0, 20.0, 30.0, 99.0)

    private val baseStats = Stats(1000L, List(num("amount", q), str("status"), str("region")))

    private def round2(d: Double): Double = BigDecimal(d).setScale(2, BigDecimal.RoundingMode.HALF_UP).toDouble

    private val t0 = Instant.parse("2026-10-16T10:00:00Z")

    private def profile(
        stats: Stats,
        dqPassRate: Double = 1.0,
        runId: String = "run_base",
        source: String = "landed-sample"
    ): RunProfile = RunProfile(
        runId = runId,
        source = source,
        recordCount = stats.recordCount,
        columns = stats.columns,
        dqFailures = 0,
        dqPassRate = dqPassRate,
        durationMs = 1234L,
        scriptSha = Some("abc123"),
        tapVersion = Some(3),
        pipelineVersion = None,
        sampledRows = stats.recordCount,
        computedAt = t0
    )

    private val defaults = Thresholds(
        maxRecordDeltaPct = 25.0,
        allowColumnRemoval = false,
        allowTypeChange = false,
        minDqPassRate = None,
        maxNullRateIncrease = 0.10
    )

    private def emptyDiff = ProfileDiff(
        columnsAdded = Nil,
        columnsRemoved = Nil,
        typeChanges = Nil,
        recordDeltaPct = Some(0.0),
        recordDeltaVsMeanOfLastN = None,
        lastN = 0,
        nullRateDeltas = Nil,
        quantileShift = Nil,
        dqPassRateDelta = Some(0.0)
    )

    // ------------------------------------------------------------------
    // Bullet 2: diff maths
    // ------------------------------------------------------------------

    test("diff reports columnsAdded / columnsRemoved / typeChanges exactly") {
        val candidate = Stats(
            1000L,
            List(
                ColumnStats("amount", "string", 0.0, 100L, None, None, None), // number -> string
                str("status"),
                str("channel") // added; region removed
            )
        )
        val d = RunProfiler.diff(baseStats, candidate, Nil)
        assert(d.columnsAdded == List("channel"))
        assert(d.columnsRemoved == List("region"))
        assert(d.typeChanges == List(("amount", "number", "string")))
    }

    test("an identical profile diffs to no column changes and a zero record delta") {
        val d = RunProfiler.diff(baseStats, baseStats, Seq(1000L, 1000L))
        assert(d.columnsAdded.isEmpty && d.columnsRemoved.isEmpty && d.typeChanges.isEmpty)
        assert(d.recordDeltaPct.map(round2) == Some(0.0))
    }

    test("recordDeltaPct of 30,112 -> 29,870 is -0.80 (2 dp)") {
        val d = RunProfiler.diff(baseStats.copy(recordCount = 30112L), baseStats.copy(recordCount = 29870L), Nil)
        assert(d.recordDeltaPct.map(round2) == Some(-0.80), d.recordDeltaPct)
    }

    test("recordDeltaVsMeanOfLastN uses the given counts and lastN = counts.size") {
        // mean(100, 200, 300) = 200; candidate 220 is +10 % against it.
        val d = RunProfiler.diff(baseStats.copy(recordCount = 999L), baseStats.copy(recordCount = 220L), Seq(100L, 200L, 300L))
        assert(d.lastN == 3)
        assert(d.recordDeltaVsMeanOfLastN.map(round2) == Some(10.0), d.recordDeltaVsMeanOfLastN)

        val none = RunProfiler.diff(baseStats, baseStats, Nil)
        assert(none.lastN == 0)
        assert(none.recordDeltaVsMeanOfLastN.isEmpty)
    }

    test("quantileShift is (p50 delta) / (baseline p75 - p25), and 0 when the IQR is 0") {
        val flat = Stats(10L, List(num("amount", Quantiles(5.0, 5.0, 5.0, 5.0, 5.0))))
        val moved = Stats(10L, List(num("amount", Quantiles(7.0, 7.0, 7.0, 7.0, 7.0))))
        val zero = RunProfiler.diff(flat, moved, Nil)
        assert(zero.quantileShift == List(("amount", 0.0)))

        // baseline p25 = 10, p50 = 20, p75 = 30 -> IQR 20; candidate p50 = 25 -> 5 / 20 = 0.25
        val cand = Stats(1000L, List(num("amount", Quantiles(1.0, 10.0, 25.0, 30.0, 99.0)), str("status"), str("region")))
        val shifted = RunProfiler.diff(baseStats, cand, Nil)
        val s = shifted.quantileShift.toMap
        assert(s.get("amount").map(round2) == Some(0.25), shifted.quantileShift)
        assert(!s.contains("status"), "only numeric columns carry a quantile shift")
    }

    test("nullRateDeltas is the 5 largest by magnitude, sign preserved") {
        val names = List("c1", "c2", "c3", "c4", "c5", "c6", "c7")
        val baseRates = List(0.0, 0.0, 0.5, 0.0, 0.0, 0.0, 0.0)
        val candRates = List(0.30, 0.01, 0.10, 0.20, 0.02, 0.15, 0.05) // deltas .30 .01 -.40 .20 .02 .15 .05
        val b = Stats(100L, names.zip(baseRates).map { case (n, r) => str(n, r) })
        val c = Stats(100L, names.zip(candRates).map { case (n, r) => str(n, r) })
        val d = RunProfiler.diff(b, c, Nil)
        assert(d.nullRateDeltas.size == 5, d.nullRateDeltas)
        val got = d.nullRateDeltas.map { case (n, v) => n -> round2(v) }.toMap
        assert(got == Map("c3" -> -0.40, "c1" -> 0.30, "c4" -> 0.20, "c6" -> 0.15, "c7" -> 0.05))
    }

    // ------------------------------------------------------------------
    // Bullet 3: Thresholds.evaluate, table-driven
    // ------------------------------------------------------------------

    test("defaults pass an identical profile") {
        val base = profile(baseStats)
        val d = RunProfiler.diff(baseStats, baseStats, Seq(1000L, 1000L, 1000L))
        val (checks, verdict) = defaults.evaluate(base, d.copy(dqPassRateDelta = Some(0.0)))
        assert(verdict == "pass", checks)
        assert(checks.nonEmpty && checks.forall(_.passed), checks)
    }

    private case class Row(label: String, thresholds: Thresholds, baseline: RunProfile, diff: ProfileDiff, verdict: String)

    private val base = profile(baseStats)

    private val table: List[Row] = List(
        Row("-26 % rows", defaults, base, emptyDiff.copy(recordDeltaPct = Some(-26.0)), "fail"),
        Row("-24 % rows", defaults, base, emptyDiff.copy(recordDeltaPct = Some(-24.0)), "pass"),
        Row("one removed column", defaults, base, emptyDiff.copy(columnsRemoved = List("region")), "needs-human"),
        Row("one removed column, removal allowed", defaults.copy(allowColumnRemoval = true), base, emptyDiff.copy(columnsRemoved = List("region")), "pass"),
        Row("one type change", defaults, base, emptyDiff.copy(typeChanges = List(("amount", "number", "string"))), "needs-human"),
        Row("one added column", defaults, base, emptyDiff.copy(columnsAdded = List("channel")), "pass"),
        Row("null-rate +0.11", defaults, base, emptyDiff.copy(nullRateDeltas = List(("status", 0.11))), "fail"),
        Row("null-rate +0.09", defaults, base, emptyDiff.copy(nullRateDeltas = List(("status", 0.09))), "pass"),
        Row("DQ 0.985 vs baseline 1.0 (default min = baseline - 0.01)", defaults, base, emptyDiff.copy(dqPassRateDelta = Some(-0.015)), "fail"),
        Row("DQ 0.995 vs baseline 1.0", defaults, base, emptyDiff.copy(dqPassRateDelta = Some(-0.005)), "pass"),
        Row("DQ 0.985 with minDqPassRate = 0.9", defaults.copy(minDqPassRate = Some(0.9)), base, emptyDiff.copy(dqPassRateDelta = Some(-0.015)), "pass"),
        Row("DQ 0.85 with minDqPassRate = 0.9", defaults.copy(minDqPassRate = Some(0.9)), base, emptyDiff.copy(dqPassRateDelta = Some(-0.15)), "fail")
    )

    table.foreach { r =>
        test("thresholds: " + r.label + " -> " + r.verdict) {
            val (checks, verdict) = r.thresholds.evaluate(r.baseline, r.diff)
            assert(verdict == r.verdict, checks)
        }
    }

    test("-26 % rows fails with the maxRecordDeltaPct check false") {
        val (checks, verdict) = defaults.evaluate(base, emptyDiff.copy(recordDeltaPct = Some(-26.0)))
        assert(verdict == "fail")
        val c = checks.find(_.name == "maxRecordDeltaPct").getOrElse(fail("no maxRecordDeltaPct check in " + checks))
        assert(!c.passed)
    }

    test("one added column passes and the diff lists it") {
        val cand = baseStats.copy(columns = baseStats.columns :+ str("channel"))
        val d = RunProfiler.diff(baseStats, cand, Nil)
        assert(d.columnsAdded == List("channel"))
        val (_, verdict) = defaults.evaluate(base, d.copy(dqPassRateDelta = Some(0.0)))
        assert(verdict == "pass")
    }

    // ------------------------------------------------------------------
    // Bullet 3: JSON round-trip
    // ------------------------------------------------------------------

    private val fullEvidence = IncidentEvidence(
        baseline = Some(base),
        candidate = Some(profile(baseStats, dqPassRate = 0.99, runId = "run_scratch", source = "scratch")),
        real = Some(profile(baseStats.copy(recordCount = 990L), dqPassRate = 0.98, runId = "run_real")),
        diff = Some(
            ProfileDiff(
                columnsAdded = List("channel"),
                columnsRemoved = List("region"),
                typeChanges = List(("amount", "number", "string")),
                recordDeltaPct = Some(-1.0),
                recordDeltaVsMeanOfLastN = Some(-0.5),
                lastN = 3,
                nullRateDeltas = List(("status", 0.02)),
                quantileShift = List(("amount", 0.25)),
                dqPassRateDelta = Some(-0.02)
            )
        ),
        blastRadius = BlastRadius(
            downstreamPipelines = List("orders", "orders_daily"),
            downstreamDatasets = List(("postgres", "datris.public.orders")),
            ucTables = List("main.sales.orders"),
            consumersFromContracts = Nil,
            lastDownstreamRunAt = Some("2026-10-16T09:00:00Z"),
            agentsThatQueriedLast7d = Some(List("agent-a", "agent-b")),
            secretName = Some("orders-api")
        ),
        thresholds = defaults.copy(minDqPassRate = Some(0.95)),
        checks = List(ThresholdCheck("maxRecordDeltaPct", passed = true, observed = "-1.00", limit = "25")),
        verdict = "pass",
        computedAt = t0
    )

    private val sparseEvidence = IncidentEvidence(
        baseline = Some(
            profile(baseStats, source = "lineage-only").copy(scriptSha = None, tapVersion = None, pipelineVersion = None)
        ),
        candidate = None,
        real = None,
        diff = None,
        blastRadius = BlastRadius(
            downstreamPipelines = Nil,
            downstreamDatasets = Nil,
            ucTables = Nil,
            lastDownstreamRunAt = None,
            agentsThatQueriedLast7d = None
        ),
        thresholds = defaults,
        checks = Nil,
        verdict = "pending",
        computedAt = t0
    )

    test("toJson / fromJson round-trips every field") {
        assert(IncidentEvidence.fromJson(fullEvidence.toJson) == fullEvidence)
    }

    test("toJson / fromJson round-trips the Nones (and keeps None distinct from an empty agents list)") {
        assert(IncidentEvidence.fromJson(sparseEvidence.toJson) == sparseEvidence)
        val knownNobody = sparseEvidence.copy(blastRadius = sparseEvidence.blastRadius.copy(agentsThatQueriedLast7d = Some(Nil)))
        assert(IncidentEvidence.fromJson(knownNobody.toJson) == knownNobody)
    }

    test("the round-trip survives a trip through JSON text") {
        val text = fullEvidence.toJson.toString
        val back = IncidentEvidence.fromJson(com.google.gson.JsonParser.parseString(text).getAsJsonObject)
        assert(back == fullEvidence)
    }

    // ------------------------------------------------------------------
    // Story: Scratch-first verification (plans/stories/self-healing-3-scratch-first-verify.md),
    // Acceptance bullet 3 (last clause) — IncidentEvidenceBuilder.withCandidate and
    // the no-baseline rule: never fall back to `real` silently.
    //
    //   def withCandidate(evidence: IncidentEvidence, candidate: RunProfile, thresholds: Thresholds): IncidentEvidence
    // ------------------------------------------------------------------

    private val atOpen = sparseEvidence.copy(baseline = Some(profile(baseStats)), candidate = None, real = None, diff = None, checks = Nil)

    test("withCandidate with no baseline is needs-human with a failed `baseline` check") {
        val cand = profile(baseStats, runId = "scratch_1", source = "scratch")
        val ev = IncidentEvidenceBuilder.withCandidate(atOpen.copy(baseline = None), cand, defaults)
        assert(ev.candidate.contains(cand), "the candidate is stored")
        assert(ev.verdict == Thresholds.NeedsHuman, ev.verdict)
        val b = ev.checks.find(_.name == "baseline")
        assert(b.isDefined, "a check named baseline: " + ev.checks)
        assert(!b.get.passed)
        assert(b.get.observed == "no successful run in the last 30 days", b.get.observed)
    }

    test("withCandidate diffs baseline -> candidate and judges with the given thresholds") {
        val same = IncidentEvidenceBuilder.withCandidate(atOpen, profile(baseStats, runId = "scratch_1", source = "scratch"), defaults)
        assert(same.verdict == Thresholds.Pass, same.checks)
        assert(same.diff.isDefined && same.diff.get.columnsRemoved.isEmpty)

        // 60 % of rows dropped -> fail on maxRecordDeltaPct.
        val dropped =
            IncidentEvidenceBuilder.withCandidate(atOpen, profile(baseStats.copy(recordCount = 400L), runId = "scratch_2", source = "scratch"), defaults)
        assert(dropped.verdict == Thresholds.Fail, dropped.checks)
        assert(dropped.checks.exists(c => c.name == "maxRecordDeltaPct" && !c.passed))

        // A column removed with allowColumnRemoval = false -> needs-human.
        val removed = IncidentEvidenceBuilder.withCandidate(
            atOpen,
            profile(baseStats.copy(columns = baseStats.columns.filterNot(_.name == "region")), runId = "scratch_3", source = "scratch"),
            defaults
        )
        assert(removed.verdict == Thresholds.NeedsHuman, removed.checks)
        assert(removed.diff.get.columnsRemoved == List("region"))
    }

    // ------------------------------------------------------------------
    // Story: Data access ledger 4 (plans/stories/access-ledger-api-mcp-ui.md),
    // Acceptance `IncidentEvidenceSpec`, Decision 8 and Backward compat.
    //
    // Assumed (the story names `blastRadius` / `blastRadiusLine`; the seam is
    // these specs'):
    //   // IncidentEvidenceBuilder: the readers half of `blastRadius`, which calls it
    //   private[incident] def readersOf(downstreamPipelines: List[String],
    //                                   downstreamDatasets: List[(String, String)]): (Option[List[String]], Option[String])
    //     // (agents, which source answered): ledger on (AccessLedger.enabled) ->
    //     //   (Some(AccessLedgerIO.agentsThatRead(ids, pipelines, now - 7d)), Some("access-ledger")),
    //     //   ids = "dataset:" + kind + ":" + coords, Some(Nil) when nobody read;
    //     // ledger off -> today's code: AUDIT_LOG_READS on -> (agentsThatQueried(...), Some("audit-log")),
    //     //   off -> (None, None)
    //   // BlastRadius gains `readersSource: Option[String] = None` ("access-ledger" | "audit-log"),
    //   // JSON key `readersSource`, absent when None; stored evidence without it reads as None.
    // The ledger is read through the existing AccessLedger.collectionOverride
    // (see ai.datris.ledger.LedgerReadFake); the audit log through the
    // existing AuditLogIO.dbOverride.
    // ------------------------------------------------------------------

    private val incident = Incident(
        id = "inc_test",
        kind = "pipeline_failure",
        resourceType = "pipeline",
        resourceName = "orders",
        openedAt = t0,
        state = "open",
        trigger = new com.google.gson.JsonObject()
    )

    private val DownPipelines = List("orders_daily")
    private val DownDatasets = List(("objectstore", "datris.orders"))
    private val OrdersId = "dataset:objectstore:datris.orders"

    /** Runs `body` with the ledger `on` (or off) over `ledger`, reads audited
      * or not, and the audit log's read side over `auditLog`. */
    private def withStores[A](ledgerOn: Boolean, logReads: Boolean, ledger: LedgerReadFake, auditLog: LedgerReadFake)(body: => A): A =
        GlobalStateFixture.around {
            val env = LedgerFixtures.env(on = ledgerOn, auditOn = true).copy(auditLogLogReads = logReads)
            GlobalStateFixture.installEnv(env)
            AccessLedger.collectionOverride = (_: String) => ledger.collection
            AccessLedger.active = ledgerOn
            AccessLedger.sinkOverride = (_: AccessRecord) => ()
            AuditLogIO.dbOverride = new MongoDBUtil(auditLog.database)
            try body
            finally AuditLogIO.dbOverride = null
        }

    private def ledgerWithReads(): LedgerReadFake = {
        import LedgerReadFake._
        val f = new LedgerReadFake
        val now = Instant.now()
        def ago(h: Long): Instant = now.minusSeconds(h * 3600)
        f.add(record(ago(30), keyActor("agent-x"), Seq(exact(OrdersId, "orders_daily"))))
        f.add(record(ago(29), keyActor("agent-y"), Seq(exact(OrdersId + "_archive", "orders_archive")))) // a different dataset sharing the name
        f.add(record(ago(28), keyActor("agent-z"), Nil, pipeline = Some("orders_daily"), unresolvedReason = Some("no-dataset")))
        f.add(record(ago(27), userActor("rhea"), Seq(exact(OrdersId)))) // a person
        f.add(record(ago(26), assistantActor("ed"), Seq(exact(OrdersId)), accessType = "search"))
        f.add(record(ago(24 * 9), keyActor("agent-last-month"), Seq(exact(OrdersId)))) // older than a week
        f
    }

    /** An audit log holding one audited query by `label` on the dataset's last name segment. */
    private def auditWithQuery(label: String): LedgerReadFake = {
        val f = new LedgerReadFake("test-audit-log")
        val now = Instant.now().minusSeconds(3600)
        val d = Document.parse(
            "{\"ts\":\"" + now + "\",\"actor\":{\"type\":\"api-key\",\"label\":\"" + label + "\"},\"category\":\"query\",\"action\":\"objectstore\"," +
                "\"resource\":{\"type\":\"pipeline\",\"name\":\"orders\"},\"outcome\":\"success\"}"
        )
        d.put("tsDate", java.util.Date.from(now))
        f.addDoc(d, Some(now))
        f
    }

    test("ledger on: agents come from the ledger by dataset id, with AUDIT_LOG_READS off") {
        val ledger = ledgerWithReads()
        val auditLog = auditWithQuery("audit-only-agent")
        val (agents, source) = withStores(ledgerOn = true, logReads = false, ledger, auditLog) {
            IncidentEvidenceBuilder.readersOf(DownPipelines, DownDatasets)
        }
        assert(source.contains("access-ledger"), source)
        assert(agents.isDefined, "known, not unknown")
        assert(agents.get.toSet == Set("agent-x", "agent-z", "session:ed"), agents)
        assert(agents.get.distinct == agents.get)
        assert(auditLog.finds == 0, "the audit log is not read: " + auditLog.calls)
    }

    test("ledger on and AUDIT_LOG_READS on: the ledger answers, the audit log is not read") {
        val ledger = ledgerWithReads()
        val auditLog = auditWithQuery("audit-only-agent")
        val (agents, source) = withStores(ledgerOn = true, logReads = true, ledger, auditLog) {
            IncidentEvidenceBuilder.readersOf(DownPipelines, DownDatasets)
        }
        assert(source.contains("access-ledger"), source)
        assert(!agents.get.contains("audit-only-agent"), agents)
        assert(auditLog.finds == 0, auditLog.calls)
    }

    test("ledger on and no reads: an empty list, not unknown") {
        val (agents, source) = withStores(ledgerOn = true, logReads = false, new LedgerReadFake, new LedgerReadFake("test-audit-log")) {
            IncidentEvidenceBuilder.readersOf(DownPipelines, DownDatasets)
        }
        assert(agents.contains(Nil), agents)
        assert(source.contains("access-ledger"), source)
        val (none, src2) = withStores(ledgerOn = true, logReads = false, new LedgerReadFake, new LedgerReadFake("test-audit-log")) {
            IncidentEvidenceBuilder.readersOf(Nil, Nil)
        }
        assert(none.contains(Nil) && src2.contains("access-ledger"), (none, src2))
    }

    test("ledger off: the audit-log path is unchanged") {
        val ledger = ledgerWithReads()
        val auditLog = auditWithQuery("audit-agent")
        val (agents, source) = withStores(ledgerOn = false, logReads = true, ledger, auditLog) {
            IncidentEvidenceBuilder.readersOf(DownPipelines, DownDatasets)
        }
        assert(agents.contains(List("audit-agent")), agents)
        assert(source.contains("audit-log"), source)
        assert(ledger.finds == 0, "the ledger is not read while it is off: " + ledger.calls)

        val auditReads = auditLog.calls.size
        val (unknown, noSource) = withStores(ledgerOn = false, logReads = false, ledger, auditLog) {
            IncidentEvidenceBuilder.readersOf(DownPipelines, DownDatasets)
        }
        assert(unknown.isEmpty && noSource.isEmpty, (unknown, noSource))
        assert(ledger.finds == 0 && auditLog.calls.size == auditReads, "neither store is read with both off: " + auditLog.calls)
    }

    test("blastRadius takes its readers from readersOf") {
        val src = LedgerFixtures.read(LedgerFixtures.mainScala.resolve("incident/IncidentEvidenceBuilder.scala"))
        val body = src.substring(src.indexOf("def blastRadius("), src.indexOf("def blastRadiusLine("))
        val callsReadersOf = body.contains("readersOf(")
        val storesSource = body.contains("readersSource")
        assert(callsReadersOf, "blastRadius must call readersOf")
        assert(storesSource, "blastRadius stores which source answered (readersSource)")
    }

    private def blast(agents: Option[List[String]], source: Option[String]): BlastRadius =
        BlastRadius(
            downstreamPipelines = List("orders_daily"),
            downstreamDatasets = List(("objectstore", "datris.orders")),
            ucTables = Nil,
            lastDownstreamRunAt = None,
            agentsThatQueriedLast7d = agents,
            readersSource = source
        )

    test("the line says where the answer came from") {
        val fromLedger = IncidentEvidenceBuilder.blastRadiusLine(incident, blast(Some(List("agent-x", "agent-z")), Some("access-ledger")))
        assert(fromLedger.contains("2 agent identities"), fromLedger)
        assert(fromLedger.toLowerCase.contains("access ledger"), fromLedger)
        assert(!fromLedger.toLowerCase.contains("audit"), fromLedger)

        val nobody = IncidentEvidenceBuilder.blastRadiusLine(incident, blast(Some(Nil), Some("access-ledger")))
        assert(nobody.toLowerCase.contains("access ledger") && !nobody.contains("unknown"), nobody)

        val fromAudit = IncidentEvidenceBuilder.blastRadiusLine(incident, blast(Some(List("agent-x")), Some("audit-log")))
        assert(fromAudit.contains("1 agent identity"), fromAudit)
        assert(fromAudit.toLowerCase.contains("audit log"), fromAudit)
        assert(!fromAudit.toLowerCase.contains("access ledger"), fromAudit)

        val ledgerSummary = fullEvidence.copy(blastRadius = blast(Some(List("agent-x")), Some("access-ledger"))).summaryLine
        assert(ledgerSummary.toLowerCase.contains("access ledger"), ledgerSummary)
    }

    test("passes today and after: with no readers known, and on stored evidence that names no source, the wording is unchanged") {
        assert(
            IncidentEvidenceBuilder.blastRadiusLine(incident, blast(None, None)) ==
                "This pipeline feeds 1 pipeline and 0 Unity Catalog tables; downstream readers unknown (reads not audited)."
        )
        assert(
            IncidentEvidenceBuilder.blastRadiusLine(incident, blast(Some(List("a", "b")), None)) ==
                "This pipeline feeds 1 pipeline and 0 Unity Catalog tables; 2 agent identities queried them this week."
        )
        assert(fullEvidence.copy(blastRadius = blast(None, None)).summaryLine.contains(", readers unknown"))
        assert(fullEvidence.copy(blastRadius = blast(Some(List("a")), None)).summaryLine.contains(", 1 agent identity(ies) queried in 7d"))
    }

    test("readersSource round-trips, is left out when None, and stored evidence without it reads as None") {
        val withSource = fullEvidence.copy(blastRadius = fullEvidence.blastRadius.copy(readersSource = Some("access-ledger")))
        val json = withSource.toJson
        assert(json.getAsJsonObject("blastRadius").get("readersSource").getAsString == "access-ledger", json.toString)
        assert(IncidentEvidence.fromJson(json) == withSource)
        val old = fullEvidence.toJson
        assert(!old.getAsJsonObject("blastRadius").has("readersSource"), old.toString)
        assert(IncidentEvidence.fromJson(old).blastRadius.readersSource.isEmpty)
        // the agents field keeps its name and stored shape
        assert(json.getAsJsonObject("blastRadius").getAsJsonArray("agentsThatQueriedLast7d").size == 2, json.toString)
    }
}
