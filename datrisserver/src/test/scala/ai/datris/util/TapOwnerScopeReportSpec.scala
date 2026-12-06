package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.InMemoryUserDb.grants
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory

import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.collection.JavaConverters._
import scala.collection.mutable

/** [[TapOwnerScopeReport]]: the once-a-day map's overflow; the script-upload
  * refusal (rule 6, enforced by plans/stories/tap-runs-hold-owner-scope-enforced.md)
  * recorded every time; rule 1 for a caller lacking a run-token read (still a
  * report); catalog placeholder taps never refused or reported; the feed
  * refusal's remedy text and its once-a-day bound per owner. */
class TapOwnerScopeReportSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _
    private val audit = mutable.ArrayBuffer[AuditEntry]()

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

    private def withWarns[T](f: => T): (T, List[String]) = {
        val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[ch.qos.logback.classic.Logger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        rootLogger.addAppender(appender)
        try {
            val r = f
            (r, appender.list.asScala.toList.filter(_.getLevel == Level.WARN).map(_.getFormattedMessage))
        } finally rootLogger.detachAppender(appender)
    }

    private val salesKey = ScopeDenialFixtures.key("sales-agent", "pipeline:read:catalog=Sales", "pipeline:run:catalog=Sales", "tap:read:catalog=Sales")
    private val monitorKey = ScopeDenialFixtures.key("monitor", "job:read", "pipeline:read", "tap:read")
    private val rita = APIKeyValidator.resolveFromSession(
        User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))
    )

    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")
    private val financeLedger = PipelineConfig(name = "finance-ledger", catalog = "Finance", createdByKeyLabel = "session:ada")
    private val pipelines = Seq(salesOrders, financeLedger).map(p => p.name -> p).toMap

    private def tap(name: String, target: String, owner: String = "sales-agent") =
        TapConfig(name = name, description = "d", targetPipeline = target, catalog = "Sales", createdByKeyLabel = owner)

    // ================================================================ the once-a-day map

    test("the de-duplication map: past MaxEntries it drops earlier days first, then everything but the new key; a dropped key reports once more") {
        val saved = TapOwnerScopeReport.today
        val day = new AtomicLong(40000L)
        TapOwnerScopeReport.today = () => day.get
        try {
            assert(TapOwnerScopeReport.firstToday("overflow|old"))
            assert(!TapOwnerScopeReport.firstToday("overflow|old"), "the same day: not first")
            day.incrementAndGet()
            (1 to TapOwnerScopeReport.MaxEntries - 2).foreach(i => TapOwnerScopeReport.firstToday("overflow|today-" + i))
            // the entries that cross the bound drop every earlier day's entry (the first day's at least), keeping today's
            TapOwnerScopeReport.firstToday("overflow|cross-1")
            TapOwnerScopeReport.firstToday("overflow|cross-2")
            assert(TapOwnerScopeReport.seenSize == TapOwnerScopeReport.MaxEntries, "exactly today's entries: " + TapOwnerScopeReport.seenSize)
            assert(!TapOwnerScopeReport.firstToday("overflow|today-1"), "today's entries survive the first drop")
            // still over with only today's entries: everything but the new key goes
            (1 to TapOwnerScopeReport.MaxEntries).foreach(i => TapOwnerScopeReport.firstToday("overflow|more-" + i))
            assert(TapOwnerScopeReport.seenSize <= TapOwnerScopeReport.MaxEntries, TapOwnerScopeReport.seenSize.toString)
            assert(TapOwnerScopeReport.firstToday("overflow|today-2"), "a key dropped by an overflow is first again: one extra line at most")
            // a new day is first again for every key
            day.incrementAndGet()
            assert(TapOwnerScopeReport.firstToday("overflow|today-2"))
        } finally TapOwnerScopeReport.today = saved
    }

    // ================================================================ rule 6: the script upload refusal

    test("rule 6: a script upload whose stored target the caller may not load into is refused and recorded every time; one in scope is not") {
        val reads = new AtomicInteger(0)
        val read: String => PipelineConfig = n => { reads.incrementAndGet(); pipelines.get(n).orNull }
        val r = ScopeDenialFixtures.request(salesKey, "POST", "/api/v1/tap/script")._1
        val (inScope, warns) =
            withWarns((1 to 5).map(_ => ai.datris.api.TapAPIController.scriptTargetRefusal(r, tap("in-scope-uploads", "sales-orders"), read)))
        assert(inScope.forall(_.isEmpty) && reads.get == 5, reads.get.toString)
        assert(!warns.exists(_.contains("in-scope-uploads")), warns.mkString("\n"))
        val (refused, refusedWarns) =
            withWarns((1 to 3).map(_ => ai.datris.api.TapAPIController.scriptTargetRefusal(r, tap("out-of-scope-uploads", "finance-ledger"), read)))
        assert(refused.forall(_.exists(_.getStatusCode.value == 403)), refused.toString)
        assert(refusedWarns.count(_.contains("out-of-scope-uploads")) == 3, refusedWarns.mkString("\n"))
        val rows = audit.synchronized(audit.toList).filter(e => e.resourceName.contains("out-of-scope-uploads"))
        assert(rows.size == 3 && rows.forall(e => e.action == "script-target-refused" && e.outcome == "denied"), rows.toString)
    }

    test("rule 6: a pipeline read that throws is an error, never a pass") {
        val r = ScopeDenialFixtures.request(salesKey, "POST", "/api/v1/tap/script")._1
        intercept[IllegalStateException] {
            ai.datris.api.TapAPIController.scriptTargetRefusal(
                r,
                tap("flaky-read-uploads", "finance-ledger"),
                _ => throw new IllegalStateException("mongo down")
            )
        }
    }

    // ================================================================ rule 1: a caller lacking a run-token read

    test(
        "rule 1 (enforced): a test caller that is not limited but holds no query capability gets a token without queries, and the refused read names the caller kind"
    ) {
        val held = ai.datris.auth.TapRunTokens.HeldTo(reads = Seq(monitorKey), kinds = Map(monitorKey.label -> "caller"))
        val t = ai.datris.auth.TapRunTokens.issue("monitor-test-run", None, 60, held)
        val rk = ai.datris.auth.TapRunTokens.resolve(t).get
        assert(!ai.datris.auth.CallerVisibility.holdsAny(rk, "query", "postgres"))
        ai.datris.auth.TapRunTokens.noteAnswer(t, "POST", "/api/v1/query/postgres", 403, Some("query" -> "postgres"))
        val lines = ai.datris.auth.TapRunTokens.revokeWithRefusals(t)._2.map(_.line)
        assert(lines == List("POST /api/v1/query/postgres answered 403: the tap's caller does not hold query:postgres"), lines.toString)
        val (_, warns) =
            withWarns(TapOwnerScopeReport.callbackRefused(tap("monitor-test-run", "sales-orders", "monitor"), "test", "manual", Some(monitorKey), lines))
        assert(warns.count(_.contains("monitor-test-run")) == 1, warns.mkString("\n"))
        assert(!warns.exists(_.contains("next release")), warns.mkString("\n"))
        assert(audit.synchronized(audit.toList).count(e =>
            e.action == "reads-narrowed" && e.outcome == "denied" && e.resourceName.contains("monitor-test-run")
        ) == 1)
        // a limited caller's refusal says it is limited
        val ritaHeld = ai.datris.auth.TapRunTokens.HeldTo(reads = Seq(rita), kinds = Map(rita.label -> "caller"))
        val rt = ai.datris.auth.TapRunTokens.issue("rita-test-run", None, 60, ritaHeld)
        ai.datris.auth.TapRunTokens.noteAnswer(rt, "GET", "/api/v1/pipeline/{name}", 404, Some("pipeline" -> "read"))
        val ritaLines = ai.datris.auth.TapRunTokens.revokeWithRefusals(rt)._2.map(_.line)
        assert(ritaLines.size == 1 && ritaLines.head.contains("not found, or outside what the tap's caller may read"), ritaLines.toString)
    }

    test("a refused write, chat or unmapped request on a held token says the run token does not allow it; only refused reads get the held-to wording") {
        val held = ai.datris.auth.TapRunTokens.HeldTo(reads = Seq(monitorKey), kinds = Map(monitorKey.label -> "owner"))
        val t = ai.datris.auth.TapRunTokens.issue("write-attempt", None, 60, held)
        ai.datris.auth.TapRunTokens.noteAnswer(t, "POST", "/api/v1/pipeline", 403, Some("pipeline" -> "create"))
        ai.datris.auth.TapRunTokens.noteAnswer(t, "POST", "/api/v1/chat", 403, None)
        ai.datris.auth.TapRunTokens.noteAnswer(t, "POST", "/api/v1/query/postgres", 403, Some("query" -> "postgres"))
        val lines = ai.datris.auth.TapRunTokens.revokeWithRefusals(t)._2.map(_.line)
        assert(
            lines == List(
                "POST /api/v1/pipeline answered 403: the run token does not allow POST /api/v1/pipeline",
                "POST /api/v1/chat answered 403: the run token does not allow POST /api/v1/chat",
                "POST /api/v1/query/postgres answered 403: the tap's owner does not hold query:postgres"
            ),
            lines.toString
        )
    }

    test("the once-a-day bound is per environment: two tenants with the same tap and owner each get their row") {
        val t = tap("tenant-twin-" + System.nanoTime(), "finance-ledger", "sales-agent")
        val lines = List("POST /api/v1/query/postgres answered 403: the tap's owner does not hold query:postgres")
        def rows(action: String) = audit.synchronized(audit.toList).filter(e => e.resourceName.contains(t.name) && e.action == action)
        for (envName <- Seq("tenant-a", "tenant-b")) {
            TenantContext.set(env.copy(environment = envName))
            try {
                TapOwnerScopeReport.feedRefused(t, TapOwnerScopeReport.FeedOutsideOwnerAction, "cron", "Tap '" + t.name + "' was not run: x")
                TapOwnerScopeReport.callbackRefused(t, "run", "cron", None, lines)
            } finally TenantContext.clear()
        }
        assert(rows(TapOwnerScopeReport.FeedOutsideOwnerAction).size == 2, rows(TapOwnerScopeReport.FeedOutsideOwnerAction).toString)
        assert(rows(TapOwnerScopeReport.ReadsNarrowedAction).size == 2, rows(TapOwnerScopeReport.ReadsNarrowedAction).toString)
    }

    test("scheduled runs record a refused read once per tap and read a UTC day; manual runs every time") {
        val saved = TapOwnerScopeReport.today
        val day = new AtomicLong(42000L)
        TapOwnerScopeReport.today = () => day.get
        try {
            val t = tap("cron-refusals", "sales-orders", "monitor")
            val lines = List("POST /api/v1/query/postgres answered 403: the tap's owner does not hold query:postgres")
            (1 to 3).foreach(_ => TapOwnerScopeReport.callbackRefused(t, "run", "cron", None, lines))
            def rows = audit.synchronized(audit.toList).filter(e => e.resourceName.contains("cron-refusals"))
            assert(rows.size == 1 && rows.head.actor == ai.datris.audit.AuditActorInfo.System, rows.toString)
            day.incrementAndGet()
            TapOwnerScopeReport.callbackRefused(t, "run", "cron", None, lines)
            assert(rows.size == 2)
            (1 to 2).foreach(_ => TapOwnerScopeReport.callbackRefused(t, "run", "manual", Some(monitorKey), lines))
            assert(rows.size == 4 && rows.takeRight(2).forall(_.actor.label == "monitor"), rows.toString)
        } finally TapOwnerScopeReport.today = saved
    }

    // ================================================================ catalog placeholders

    private class OwnerFx(owner: String => ai.datris.auth.TapPrincipal.Resolution, read: String => PipelineConfig) extends TapRunner.Effects {
        override def writeTap(t: TapConfig): Unit = ()
        override def readState(tapName: String): String = null
        override def commitState(st: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = ()
        override def readPipeline(name: String): PipelineConfig = read(name)
        override def submit(st: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = "pt"
        override def resolveOwner(label: String): ai.datris.auth.TapPrincipal.Resolution = owner(label)
    }

    test("a catalog placeholder tap is never refused or reported by the run, feed or script-upload rules, and nothing is read for it") {
        val reads = new AtomicInteger(0)
        val read: String => PipelineConfig = n => { reads.incrementAndGet(); pipelines.get(n).orNull }
        val placeholder = tap(CatalogOps.Placeholder.name("Finance"), "finance-ledger")
        val (_, warns) = withWarns {
            TapOwnerScopeReport.callbackRefused(placeholder, "test", "manual", Some(rita), List("GET /x answered 403: x"))
            assert(
                ai.datris.api.TapAPIController.scriptTargetRefusal(ScopeDenialFixtures.request(salesKey, "POST", "/api/v1/tap/script")._1, placeholder, read).isEmpty
            )
            assert(TapRunner.feedRefusal(placeholder, new OwnerFx(_ => throw new IllegalStateException("never called"), read)).isEmpty)
        }
        assert(reads.get == 0, reads.get.toString)
        assert(!warns.exists(_.contains(placeholder.name)), warns.mkString("\n"))
        assert(audit.synchronized(audit.toList).forall(e => !e.resourceName.contains(placeholder.name)))
    }

    // ================================================================ remedy text (plans/stories/tap-change-owner.md)

    // Story: Change a tap's owner, Design 8: the feed rule's run errors and
    // WARN lines name an administrator's owner change instead of recreating
    // the tap. Widening the owner stays a remedy.

    private def assertNamesOwnerChange(line: String): Unit = {
        assert(line.contains("change the tap's owner"), "names the change-owner action: " + line)
        assert(line.contains("POST /api/v1/tap/owner"), "names the route: " + line)
        assert(line.contains("administrator"), "says an administrator does it: " + line)
        assert(!line.toLowerCase.contains("recreate"), "no longer says recreate: " + line)
    }

    private def refuse(t: TapConfig, owner: String => ai.datris.auth.TapPrincipal.Resolution, trigger: String = "cron"): Option[(String, String)] = {
        val r = TapRunner.feedRefusal(t, new OwnerFx(owner, n => pipelines.get(n).orNull))
        r.foreach { case (action, msg) => TapOwnerScopeReport.feedRefused(t, action, trigger, msg) }
        r
    }

    test("the feed refusal for an owner that may not load into the target names the owner change, not recreating the tap") {
        val name = "remedy-outside-" + System.nanoTime()
        val (r, warns) = withWarns(refuse(tap(name, "finance-ledger"), _ => ai.datris.auth.TapPrincipal.Resolved(salesKey)))
        assert(r.isDefined)
        val lines = warns.filter(_.contains(name))
        assert(lines.size == 1, warns.mkString("\n"))
        assertNamesOwnerChange(lines.head)
        assertNamesOwnerChange(r.get._2)
        assert(lines.head.contains("point the tap at a pipeline its owner may load into"), lines.head)
        assert(audit.synchronized(audit.toList).count(e =>
            e.resourceName.contains(name) && e.action == "feed-outside-owner-scope" && e.outcome == "denied"
        ) == 1)
    }

    test("the feed refusal for an owner that no longer exists names the owner change, not recreating the tap") {
        val name = "remedy-unresolved-" + System.nanoTime()
        val (r, warns) = withWarns(refuse(tap(name, "sales-orders", "gone-agent"), _ => ai.datris.auth.TapPrincipal.Unresolved))
        assert(r.isDefined)
        val lines = warns.filter(_.contains(name))
        assert(lines.size == 1, warns.mkString("\n"))
        assertNamesOwnerChange(lines.head)
        assertNamesOwnerChange(r.get._2)
        assert(audit.synchronized(audit.toList).count(e => e.resourceName.contains(name) && e.action == "owner-unresolved" && e.outcome == "denied") == 1)
    }

    // Story: Change a tap's owner. A tap handed to another owner that is
    // also refused is recorded again the same day for the new owner; the
    // same tap and owner is still recorded once a day on scheduled runs.

    test("a scheduled tap handed to another owner that also may not load into the target is recorded again the same day") {
        val name = "handed-outside-" + System.nanoTime()
        val otherKey = ScopeDenialFixtures.key("other-sales-agent", "pipeline:read:catalog=Sales", "pipeline:run:catalog=Sales", "tap:read:catalog=Sales")
        val resolve: String => ai.datris.auth.TapPrincipal.Resolution = {
            case "other-sales-agent" => ai.datris.auth.TapPrincipal.Resolved(otherKey)
            case _ => ai.datris.auth.TapPrincipal.Resolved(salesKey)
        }
        val (_, warns) = withWarns {
            refuse(tap(name, "finance-ledger"), resolve)
            refuse(tap(name, "finance-ledger"), resolve)
            refuse(tap(name, "finance-ledger", "other-sales-agent"), resolve)
            refuse(tap(name, "finance-ledger", "other-sales-agent"), resolve)
        }
        val lines = warns.filter(_.contains(name))
        assert(lines.size == 2, warns.mkString("\n"))
        val rows = audit.synchronized(audit.toList).filter(e => e.resourceName.contains(name) && e.action == "feed-outside-owner-scope")
        assert(rows.size == 2, rows.toString)
        assert(
            rows.head.metadata.exists(_.toString.contains("sales-agent")) && rows(1).metadata.exists(_.toString.contains("other-sales-agent")),
            rows.toString
        )
    }

    test("a scheduled tap handed to another owner that also no longer exists is recorded again the same day") {
        val name = "handed-unresolved-" + System.nanoTime()
        val gone: String => ai.datris.auth.TapPrincipal.Resolution = _ => ai.datris.auth.TapPrincipal.Unresolved
        val (_, warns) = withWarns {
            refuse(tap(name, "sales-orders", "gone-agent"), gone)
            refuse(tap(name, "sales-orders", "gone-agent"), gone)
            refuse(tap(name, "sales-orders", "also-gone-agent"), gone)
        }
        val lines = warns.filter(_.contains(name))
        assert(lines.size == 2, warns.mkString("\n"))
        assert(lines.head.contains("'gone-agent'") && lines(1).contains("'also-gone-agent'"), lines.mkString("\n"))
        val rows = audit.synchronized(audit.toList).filter(e => e.resourceName.contains(name) && e.action == "owner-unresolved")
        assert(rows.size == 2, rows.toString)
    }
}
