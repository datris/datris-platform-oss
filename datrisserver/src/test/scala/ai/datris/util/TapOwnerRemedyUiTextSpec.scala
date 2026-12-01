package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory

import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: Change a tap's owner from the UI (plans/stories/tap-change-owner-ui.md),
  * decision U6 (b), carried into the enforcement story
  * (plans/stories/tap-runs-hold-owner-scope-enforced.md): the feed rule's two
  * refusals (the run error and its WARN line) name the Catalog's Change owner
  * action next to the route, "(Catalog, the tap's Change owner action, or
  * POST /api/v1/tap/owner)". The substrings `TapOwnerScopeReportSpec` pins
  * ("change the tap's owner", "POST /api/v1/tap/owner") still hold. */
class TapOwnerRemedyUiTextSpec extends AnyFunSuite with BeforeAndAfterEach {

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

    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")
    private val financeLedger = PipelineConfig(name = "finance-ledger", catalog = "Finance", createdByKeyLabel = "session:ada")
    private val pipelines = Seq(salesOrders, financeLedger).map(p => p.name -> p).toMap

    private def tap(name: String, target: String, owner: String = "sales-agent") =
        TapConfig(name = name, description = "d", targetPipeline = target, catalog = "Sales", createdByKeyLabel = owner)

    private val UiOwnerChange = "(Catalog, the tap's Change owner action, or POST /api/v1/tap/owner)"

    private def assertNamesUiAndRoute(line: String): Unit = {
        assert(line.contains(UiOwnerChange), "names the Catalog action and the route: " + line)
        assert(!line.contains("(POST /api/v1/tap/owner)"), "does not name only the route: " + line)
        assert(line.contains("change the tap's owner"), "keeps the pinned action words: " + line)
        assert(line.contains("POST /api/v1/tap/owner"), "keeps the pinned route: " + line)
    }

    private class OwnerFx(owner: ai.datris.auth.TapPrincipal.Resolution) extends TapRunner.Effects {
        override def writeTap(t: TapConfig): Unit = ()
        override def readState(tapName: String): String = null
        override def commitState(st: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = ()
        override def readPipeline(name: String): PipelineConfig = pipelines.get(name).orNull
        override def submit(st: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = "pt"
        override def resolveOwner(label: String): ai.datris.auth.TapPrincipal.Resolution = owner
    }

    private def refusalLines(t: TapConfig, owner: ai.datris.auth.TapPrincipal.Resolution): List[String] = {
        val (r, warns) = withWarns {
            val refused = TapRunner.feedRefusal(t, new OwnerFx(owner))
            refused.foreach { case (action, msg) => TapOwnerScopeReport.feedRefused(t, action, "manual", msg) }
            refused
        }
        assert(r.isDefined, "refused")
        val lines = warns.filter(_.contains(t.name))
        assert(lines.size == 1, warns.mkString("\n"))
        List(r.get._2, lines.head)
    }

    test("the feed refusal for an owner that may not load into the target names the Catalog's Change owner action and the route") {
        val name = "ui-remedy-outside-" + System.nanoTime()
        refusalLines(tap(name, "finance-ledger"), ai.datris.auth.TapPrincipal.Resolved(salesKey)).foreach(assertNamesUiAndRoute)
    }

    test("the feed refusal for an owner that no longer exists names the Catalog's Change owner action and the route") {
        val name = "ui-remedy-unresolved-" + System.nanoTime()
        refusalLines(tap(name, "sales-orders", "gone-agent"), ai.datris.auth.TapPrincipal.Unresolved).foreach(assertNamesUiAndRoute)
    }
}
