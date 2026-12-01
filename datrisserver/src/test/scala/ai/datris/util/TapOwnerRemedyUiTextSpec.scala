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
  * decision U6 (b): the two scheduled-feed WARN lines of
  * [[TapOwnerScopeReport.feedReport]] name the Catalog's Change owner action
  * next to the route, "(Catalog, the tap's Change owner action, or POST
  * /api/v1/tap/owner)". The substrings `TapOwnerScopeReportSpec` pins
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

    test("the scheduled-feed line for an owner that may not load into the target names the Catalog's Change owner action and the route") {
        val name = "ui-remedy-outside-" + System.nanoTime()
        val (_, warns) = withWarns {
            TapOwnerScopeReport.feedReport(tap(name, "finance-ledger"), _ => ai.datris.auth.TapPrincipal.Resolved(salesKey), n => pipelines.get(n).orNull)
        }
        val lines = warns.filter(_.contains(name))
        assert(lines.size == 1, warns.mkString("\n"))
        assertNamesUiAndRoute(lines.head)
    }

    test("the scheduled-feed line for an owner that no longer exists names the Catalog's Change owner action and the route") {
        val name = "ui-remedy-unresolved-" + System.nanoTime()
        val (_, warns) = withWarns {
            TapOwnerScopeReport.feedReport(tap(name, "sales-orders", "gone-agent"), _ => ai.datris.auth.TapPrincipal.Unresolved, n => pipelines.get(n).orNull)
        }
        val lines = warns.filter(_.contains(name))
        assert(lines.size == 1, warns.mkString("\n"))
        assertNamesUiAndRoute(lines.head)
    }
}
