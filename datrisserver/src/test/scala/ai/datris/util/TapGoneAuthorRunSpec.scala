package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{ScopeDenialFixtures, TapPrincipal, TapRunTokens}
import ai.datris.auth.TapPrincipal.{Resolution, Resolved, Unresolved}
import ai.datris.model._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

/** Whole-branch review of feature/enforcement-round-two, finding 5 (lead
  * ruling): a run of a tap held by the gone-script-author rule (the
  * `TapRunTokens.NoReads` hold on its token) whose script made at least one
  * refused callback read and then failed is stored NOT retry-safe, gets no AI
  * fix suggestion and no recovery incident (as a feed refusal), and its
  * `lastRunError` says why in one sentence naming the remedy (take the script
  * over). The signal is the run's held identities and its refused-read list,
  * never the script's error text. A held run with no refused read, a run not
  * held by the rule, and a held run that succeeded keep today's behaviour. */
class TapGoneAuthorRunSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val root: Path = Files.createTempDirectory("tap-gone-author-run-spec")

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

    private val admin: ResolvedKey = APIKeyValidator.resolveFromSession(User("ada", "h", User.RoleAdmin, null, null, null))

    private val target = PipelineConfig(name = "ledger", catalog = "Sales", createdByKeyLabel = "session:ada")

    private class Fx(editor: List[Resolution]) extends TapRunner.Effects {
        val tapWrites = mutable.ArrayBuffer[TapConfig]()
        val runLogs = mutable.ArrayBuffer[TapRunLog]()
        val submits = mutable.ArrayBuffer[String]()
        override def writeTap(t: TapConfig): Unit = synchronized { tapWrites += t; () }
        override def readState(tapName: String): String = null
        override def commitState(s: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = synchronized { runLogs += log; () }
        override def readPipeline(name: String): PipelineConfig = if (name == target.name) target else null
        override def submit(
            staged: StagedPayload,
            sizeHint: Long,
            filename: String,
            pipeline: String,
            publisherToken: String,
            tapFeed: TapFeedInfo,
            configOverride: PipelineConfig
        ): String = synchronized { submits += pipeline; "pt-" + submits.size }
        override def resolveOwner(label: String): TapPrincipal.Resolution = Resolved(admin)
        override def resolveLastEditor(tapName: String): List[TapPrincipal.Resolution] = editor
        override def resolveScriptAuthor(tap: TapConfig): List[TapPrincipal.Resolution] = editor
    }

    private def tapNamed(name: String) = TapConfig(
        name = name,
        description = "d",
        targetPipeline = target.name,
        scriptPath = "tap-scripts/" + name + "_1a2b3c4d.py",
        cronExpression = "0 */5 * * * ?",
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        source = "source.example",
        lastRunStatus = "success",
        lastRunTime = "2026-11-30 09:00:00 UTC"
    )

    private val Refused = List("GET /api/v1/pipeline/{name} -> 403 (refused by the last editor)")
    private val ScriptError = "Traceback: requests.exceptions.HTTPError: 403 Client Error"

    private val NonRead = List("POST /api/v1/pipeline answered 403: the run token does not allow POST /api/v1/pipeline")

    private def failed(refusals: List[String], byLimit: Boolean = true): TapScriptResult =
        TapScriptResult(
            null,
            0,
            ScriptError,
            logs = "script log",
            usedCallback = true,
            callbackRefusals = refusals,
            limitRefusedReads = byLimit && refusals.nonEmpty
        )

    private def succeeded(refusals: List[String]): TapScriptResult = {
        val f = Files.createTempFile(root, "staged", ".ndjson")
        Files.write(f, "{\"id\":1}\n".getBytes(StandardCharsets.UTF_8))
        TapScriptResult(
            staged = StagedPayload(f.toString, StagedFormat.NdJson, 1L, Files.size(f), arraySource = true),
            recordCount = 1,
            error = null,
            logs = "",
            columns = java.util.Arrays.asList("id"),
            usedCallback = true,
            callbackRefusals = refusals,
            limitRefusedReads = refusals.nonEmpty
        )
    }

    private def run(t: TapConfig, editor: List[Resolution], script: TapScriptResult, trigger: String = "cron"): (Fx, TapScriptResult, TapRunTokens.HeldTo) = {
        val fx = new Fx(editor)
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        val savedObserver = TapScriptRunner.heldToObserver
        var held: TapRunTokens.HeldTo = null
        TapRunner.effects = fx
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => script
        TapScriptRunner.heldToObserver = (h: TapRunTokens.HeldTo) => held = h
        try {
            val result = TapRunner.run(t, mode = "run", trigger = trigger, scriptOverride = "# spec\n")
            (fx, result, held)
        } finally {
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
            TapScriptRunner.heldToObserver = savedObserver
        }
    }

    private def holdsNoReads(h: TapRunTokens.HeldTo): Boolean = h != null && h.limits.exists(_.label == TapRunTokens.NoReadsLabel)

    // ---------------------------------------------------------------- built

    for (trigger <- Seq("cron", "manual")) {
        test(
            "a " + trigger + " run held by the gone-author rule whose read was refused and whose script failed is not retry-safe and names the remedy"
        ) {
            val t = tapNamed("gone-author-" + trigger)
            // A real gone-author refused read also sets goneAuthorRefusedReads (story tap-small-leftovers-v1-66, Part C).
            val (fx, r, held) = run(t, List(Unresolved), failed(Refused).copy(goneAuthorRefusedReads = true), trigger)
            assert(holdsNoReads(held), "the run is held by NoReads: " + held)
            val stamped = fx.tapWrites.last
            assert(stamped.lastRunStatus == "failure", stamped.toString)
            assert(!stamped.lastRunRetrySafe, "a retry hits the same hold: not retry-safe")
            assert(stamped.lastRunUsedCallback)
            val err = stamped.lastRunError
            assert(
                err.startsWith(
                    "Tap '" + t.name + "': its script's reads of pipelines and taps are refused because the user or key that last changed its script no longer exists"
                ),
                err
            )
            // follow-up review 1: no claim that the refused read caused the failure
            assert(!err.contains("failed because"), err)
            assert(err.contains("takes the script over") && err.contains("takeOverScript: true"), err)
            assert(err.contains("not retried automatically until"), err)
            assert(err.endsWith("Script error: " + ScriptError), "the script's own error is kept after the sentence: " + err)
            assert(r.error == err && r.readsHeldByGoneAuthor && r.scriptError == ScriptError, r.toString)
            assert(fx.runLogs.last.status == "failure" && fx.runLogs.last.error == err, fx.runLogs.last.toString)
            assert(fx.runLogs.last.logs.contains("Platform reads refused for this run"), "the refused read stays on the run log")
            assert(fx.submits.isEmpty)
            assert(!TapScheduler.suggestsFix(Some(r)), "no AI fix suggestion and no incident for this run")
        }
    }

    test("the decision reads the run's held identities and refused reads, never the error text") {
        val goneHeld = TapRunTokens.HeldTo(reads = Seq(admin), limits = Seq(TapRunTokens.NoReads))
        assert(
            TapRunner.readsHeldByGoneAuthor(
                goneHeld,
                TapScriptResult(null, 0, "anything", callbackRefusals = Refused, limitRefusedReads = true, goneAuthorRefusedReads = true)
            )
        )
        assert(!TapRunner.readsHeldByGoneAuthor(goneHeld, TapScriptResult(null, 0, "403 Forbidden")), "no refused read")
        assert(
            !TapRunner.readsHeldByGoneAuthor(goneHeld, TapScriptResult(null, 0, "x", callbackRefusals = Refused)),
            "refusals none of which is a read refused by a limit do not count"
        )
        val ownCatalog = TapRunTokens.HeldTo(reads = Nil, limits = Seq(TapRunTokens.ownCatalog("Sales")))
        assert(
            !TapRunner.readsHeldByGoneAuthor(ownCatalog, TapScriptResult(null, 0, "x", callbackRefusals = Refused, limitRefusedReads = true)),
            "an owner that no longer exists is not this rule"
        )
        assert(!TapRunner.readsHeldByGoneAuthor(TapRunTokens.HeldTo(), TapScriptResult(null, 0, "x", callbackRefusals = Refused, limitRefusedReads = true)))
    }

    test("settleCronRun: a flagged run asks no fix suggestion (no model call, no incident); any other failed run still does") {
        val savedRunner = TapScheduler.cronRunner
        val savedFresh = TapScheduler.freshTap
        val savedFix = TapScheduler.fixSuggester
        val asked = new AtomicInteger(0)
        TapScheduler.freshTap = _ => null
        TapScheduler.fixSuggester = _ => { asked.incrementAndGet(); () }
        try {
            TapScheduler.cronRunner = _ => TapScriptResult(null, 0, "held", readsHeldByGoneAuthor = true)
            TapScheduler.settleCronRun(tapNamed("settle-held"))
            assert(asked.get == 0, "a flagged run asks no fix")
            TapScheduler.cronRunner = _ => TapScriptResult(null, 0, "boom")
            TapScheduler.settleCronRun(tapNamed("settle-other"))
            assert(asked.get == 1, "any other failed run is handed to the fix suggestion as before")
            TapScheduler.cronRunner = _ => throw new IllegalStateException("thrown")
            TapScheduler.settleCronRun(tapNamed("settle-thrown"))
            assert(asked.get == 2, "a thrown run is handed to the fix suggestion as before")
        } finally {
            TapScheduler.cronRunner = savedRunner
            TapScheduler.freshTap = savedFresh
            TapScheduler.fixSuggester = savedFix
        }
    }

    // ---------------------------------------------------------------- pins: today's behaviour kept

    test("pin: a run held by the gone-author rule whose script made no refused read and failed keeps today's retry-safe failure") {
        val t = tapNamed("gone-author-no-read")
        val (fx, r, held) = run(t, List(Unresolved), failed(Nil))
        assert(holdsNoReads(held))
        val stamped = fx.tapWrites.last
        assert(stamped.lastRunRetrySafe && stamped.lastRunError == ScriptError, stamped.toString)
        assert(r.error == ScriptError && !r.readsHeldByGoneAuthor)
        assert(TapScheduler.suggestsFix(Some(r)))
    }

    test("pin: a run not held by the gone-author rule keeps today's retry-safe failure even with a refused read") {
        val t = tapNamed("live-author-refused")
        val (fx, r, held) = run(t, List(Resolved(admin)), failed(Refused))
        assert(!holdsNoReads(held))
        val stamped = fx.tapWrites.last
        assert(stamped.lastRunRetrySafe && stamped.lastRunError == ScriptError, stamped.toString)
        assert(!r.readsHeldByGoneAuthor && TapScheduler.suggestsFix(Some(r)))
    }

    test("pin: a held run whose script read was refused but which succeeded feeds and succeeds as today") {
        val t = tapNamed("gone-author-success")
        val (fx, r, held) = run(t, List(Unresolved), succeeded(Refused))
        assert(holdsNoReads(held))
        assert(r.error == null && !r.readsHeldByGoneAuthor, String.valueOf(r.error))
        assert(fx.tapWrites.last.lastRunStatus == "success" && fx.submits.toList == List(target.name), fx.tapWrites.last.toString)
    }

    // ---------------------------------------------------------------- follow-up review of cc3c88e2

    private def withEnforcement[T](enforce: Boolean)(body: => T): T = {
        val saved = ai.datris.config.CapabilityInterceptor.enforceOverride
        ai.datris.config.CapabilityInterceptor.enforceOverride = Some(enforce)
        try body
        finally ai.datris.config.CapabilityInterceptor.enforceOverride = saved
    }

    /** The refusals a held token records for the given answers. */
    private def refusalsFor(held: TapRunTokens.HeldTo, answers: (String, String, Option[(String, String)])*): List[TapRunTokens.Refusal] = {
        val token = TapRunTokens.issue("refusal-spec", None, 60, held)
        answers.foreach { case (m, route, req) => TapRunTokens.noteAnswer(token, m, route, 403, req) }
        TapRunTokens.revokeWithRefusals(token)._2
    }

    private val goneHeld = TapRunTokens.HeldTo(reads = Seq(admin), limits = Seq(TapRunTokens.NoReads))

    /** A narrowing owner that holds pipeline and tap read but no query. */
    private val noQueryOwner: ResolvedKey =
        ResolvedKey(None, "no-query", Capability.parseList(Seq("pipeline:read", "tap:read")), isLegacyFullAccess = false)

    test("byLimit: a pipeline or tap read the gone-author hold refused is a limit refusal") {
        withEnforcement(true) {
            val rs = refusalsFor(goneHeld, ("GET", "/api/v1/pipeline/{name}", Some("pipeline" -> "read")), ("GET", "/api/v1/taps", Some("tap" -> "read")))
            assert(rs.size == 2 && rs.forall(_.byLimit), rs.toString)
        }
    }

    test("byLimit: a refused write or chat route is never a limit refusal") {
        withEnforcement(true) {
            val rs = refusalsFor(goneHeld, ("POST", "/api/v1/pipeline", Some("pipeline" -> "create")), ("POST", "/api/v1/chat", None))
            assert(rs.size == 2 && rs.forall(!_.byLimit), rs.toString)
        }
    }

    test("byLimit: a read refused only because the owner lacks the capability is not a limit refusal") {
        withEnforcement(true) {
            val held = TapRunTokens.HeldTo(reads = Seq(noQueryOwner), limits = Seq(TapRunTokens.NoReads))
            val rs = refusalsFor(held, ("POST", "/api/v1/query/postgres", Some("query" -> "postgres")))
            assert(rs.size == 1 && !rs.head.byLimit, rs.toString)
            assert(rs.head.why.contains("does not hold query:postgres"), rs.head.why)
        }
    }

    test("pin: a gone-author run whose only refusal is not a read, then fails, keeps today's retry-safe failure and plain error") {
        val t = tapNamed("gone-author-non-read")
        val (fx, r, held) = run(t, List(Unresolved), failed(NonRead, byLimit = false))
        assert(holdsNoReads(held))
        val stamped = fx.tapWrites.last
        assert(stamped.lastRunRetrySafe && stamped.lastRunError == ScriptError, stamped.toString)
        assert(!r.readsHeldByGoneAuthor && TapScheduler.suggestsFix(Some(r)))
    }

    test("pin: a gone-author run whose only refused read is one the owner lacks the capability for keeps today's retry-safe failure") {
        val t = tapNamed("gone-author-lacking")
        val lacking = List("POST /api/v1/query/postgres answered 403: the tap's owner does not hold query:postgres")
        val (fx, r, held) = run(t, List(Unresolved), failed(lacking, byLimit = false))
        assert(holdsNoReads(held))
        val stamped = fx.tapWrites.last
        assert(stamped.lastRunRetrySafe && stamped.lastRunError == ScriptError, stamped.toString)
        assert(!r.readsHeldByGoneAuthor && TapScheduler.suggestsFix(Some(r)))
    }

    test("the audit row of a flagged cron run leads with the script's own error") {
        val savedRunner = TapScheduler.cronRunner
        val long = "E" * 450
        TapScheduler.cronRunner = _ =>
            TapScriptResult(null, 0, TapRunner.goneAuthorError(tapNamed("audit-held"), long), readsHeldByGoneAuthor = true, scriptError = long)
        try TapScheduler.cronRunAudited(tapNamed("audit-held"))
        finally TapScheduler.cronRunner = savedRunner
        val row = audit.synchronized(audit.toList).filter(e => e.action == "run" && e.resourceName.contains("audit-held")).last
        val msg = row.errorMessage.getOrElse(fail("no error message: " + row))
        assert(row.outcome == "failure" && msg.startsWith("Script error: " + long), msg)
    }

    test("log-only: a gone-author token's list read answers nothing and an item read is refused; enforce mode refuses both") {
        val token = TapRunTokens.issue("log-only-gone", None, 60, goneHeld)
        val cb = TapRunTokens.resolve(token).getOrElse(fail("no token"))
        TapRunTokens.revoke(token)
        val stored = List(PipelineConfig(name = "ledger", catalog = "Sales", createdByKeyLabel = "session:ada"))
        def gate(enforce: Boolean, path: String): Boolean = withEnforcement(enforce) {
            val (r, attrs) = ai.datris.config.ChatAuthorityFixtures.request("GET", path)
            attrs.put(ai.datris.config.TenantInterceptor.ResolvedKeyAttr, cb)
            val resp = new ai.datris.config.ReplayScopeFixtures.Resp
            new ai.datris.config.CapabilityInterceptor().preHandle(r, resp.response, ai.datris.config.ReplayScopeFixtures.handler)
        }
        assert(!gate(enforce = true, "/api/v1/pipelines"), "enforce: the list read is refused at the route gate")
        assert(gate(enforce = false, "/api/v1/pipelines"), "log-only: the list read is answered")
        val (req, _) = ScopeDenialFixtures.request(cb, "GET", "/api/v1/pipelines")
        assert(ai.datris.api.PipelineAPIController.visiblePipelines(req, stored).isEmpty, "log-only: the list answers nothing")
        assert(ai.datris.api.PipelineAPIController.refusalFor(req, "ledger", stored.head, "read").isDefined, "an item read is refused")
    }

    // ---------------------------------------------------------------- E2E follow-up: truthful gone-author refusal text

    private val OldSuffix = "limited to catalogs or to what it created"

    test("gone-author refusal lines for a pipeline read, a tap read and raw SQL say the author no longer exists, not a catalog limit") {
        for (enforce <- Seq(true, false)) withEnforcement(enforce) {
            val rs = refusalsFor(
                goneHeld,
                ("GET", "/api/v1/pipeline/{name}", Some("pipeline" -> "read")),
                ("GET", "/api/v1/taps", Some("tap" -> "read")),
                ("POST", "/api/v1/query/postgres", Some("query" -> "postgres"))
            )
            assert(rs.size == 3, rs.toString)
            for (r <- rs) {
                assert(r.why == TapRunTokens.GoneAuthorWhy, "enforce=" + enforce + ": " + r.line)
                assert(!r.line.contains(OldSuffix), r.line)
                assert(r.line.endsWith("the script reads no pipelines or taps until it is taken over"), r.line)
                assert(r.byLimit, r.line)
            }
        }
    }

    test("the gone-author token is marked by its identity, and the marker grants nothing and passes no gate") {
        val token = TapRunTokens.issue("gone-mark", None, 60, goneHeld)
        val cb = TapRunTokens.resolve(token).getOrElse(fail("no token"))
        TapRunTokens.revoke(token)
        assert(TapRunTokens.heldByGoneAuthor(cb), cb.capabilities.map(_.raw).toString)
        assert(cb.capabilities.filter(TapRunTokens.isLimitMarker) == Seq(TapRunTokens.GoneAuthorLimitMarker))
        for (r <- Seq("pipeline", "tap")) assert(!cb.matchesResourceAction(r, "read"), r)
        val other = TapRunTokens.issue("limited-mark", None, 60, TapRunTokens.HeldTo(reads = Seq(admin), limits = Seq(TapRunTokens.ownCatalog("Sales"))))
        val ob = TapRunTokens.resolve(other).getOrElse(fail("no token"))
        TapRunTokens.revoke(other)
        assert(!TapRunTokens.heldByGoneAuthor(ob), ob.capabilities.map(_.raw).toString)
    }

    test("the raw SQL refusal answered to a gone-author run says why, in enforce and log-only mode") {
        val token = TapRunTokens.issue("gone-sql", None, 60, goneHeld)
        val cb = TapRunTokens.resolve(token).getOrElse(fail("no token"))
        TapRunTokens.revoke(token)
        for (enforce <- Seq(true, false)) withEnforcement(enforce) {
            val (r, attrs) = ai.datris.config.ChatAuthorityFixtures.request("POST", "/api/v1/query/postgres")
            attrs.put(ai.datris.config.TenantInterceptor.ResolvedKeyAttr, cb)
            val resp = new ai.datris.config.ReplayScopeFixtures.Resp
            val passed = new ai.datris.config.CapabilityInterceptor().preHandle(r, resp.response, ai.datris.config.ReplayScopeFixtures.handler)
            assert(!passed && resp.status == 403, "enforce=" + enforce + ": " + resp.body)
            assert(resp.body.contains(TapRunTokens.GoneAuthorWhy), resp.body)
            assert(!resp.body.contains("limited to a catalog or to what it created"), resp.body)
        }
        assert(
            ai.datris.auth.CallerVisibility.installWideMessageFor(Some(cb), "this request") ==
                "capability denied: this request covers the whole installation and is not available to this tap run: " + TapRunTokens.GoneAuthorWhy
        )
    }

    test("pin: other holds keep their wording (catalog limit line, install-wide text)") {
        withEnforcement(true) {
            val sales = ResolvedKey(
                None,
                "sales-reader-pin",
                Capability.parseList(Seq("pipeline:read:catalog=Sales", "tap:read:catalog=Sales")),
                isLegacyFullAccess = false
            )
            val rs = refusalsFor(TapRunTokens.HeldTo(reads = Seq(sales)), ("GET", "/api/v1/pipeline/{name}", Some("pipeline" -> "read")))
            assert(rs.size == 1 && rs.head.why.endsWith("(" + OldSuffix + ")"), rs.toString)
            val token = TapRunTokens.issue("sales-pin", None, 60, TapRunTokens.HeldTo(reads = Seq(sales)))
            val tb = TapRunTokens.resolve(token).getOrElse(fail("no token"))
            TapRunTokens.revoke(token)
            assert(
                ai.datris.auth.CallerVisibility.installWideMessageFor(Some(tb), "this request") == ai.datris.auth.CallerVisibility.InstallWideRequestMessage
            )
        }
    }

    test("a limit-refused read after 20 kept non-limit refusals still flags the run") {
        withEnforcement(true) {
            val token = TapRunTokens.issue("cap-spec", None, 60, goneHeld)
            for (i <- 1 to TapRunTokens.MaxRefusals) TapRunTokens.noteAnswer(token, "POST", "/api/v1/write-" + i, 403, Some("pipeline" -> "create"))
            TapRunTokens.noteAnswer(token, "GET", "/api/v1/pipeline/{name}", 403, Some("pipeline" -> "read"))
            val (_, refused, limitRead) = TapRunTokens.revokeWithLimitRead(token)
            assert(refused.size == TapRunTokens.MaxRefusals && refused.forall(!_.byLimit), refused.toString)
            assert(limitRead, "the limit-refused read past the cap is still seen")
        }
    }
}
