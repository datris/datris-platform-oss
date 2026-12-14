package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.DatrisException
import ai.datris.testsupport.GlobalStateFixture
import ch.qos.logback.classic.{Level, Logger => LogbackLogger}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory

import java.nio.file.Files
import scala.collection.JavaConverters._
import scala.collection.mutable

/** The call-site helper the read handlers wrap their store call in
  * ([[AccessLedgerCall.read]]), the startup line, and the wiring of the three
  * controllers (plans/stories/access-ledger-store-exact-reads.md, Steps 6
  * and 7; Decision 11's startup line). The controllers call the static query
  * utilities directly, so their records are E2E-checked; here the helper's
  * rules are pinned, plus a source check that every recorded handler wraps
  * its store call. */
class AccessLedgerCallSpec extends AnyFunSuite with GlobalStateFixture {
    import LedgerFixtures._

    private val sunk = mutable.ArrayBuffer[AccessRecord]()
    private def capture(): Unit = {
        sunk.clear()
        AccessLedger.sinkOverride = (r: AccessRecord) => sunk.synchronized { sunk += r; () }
    }
    private def captured: List[AccessRecord] = sunk.synchronized(sunk.toList)

    private val configs = Seq(objectStorePipeline("orders"))
    private def access: ResolvedAccess = AccessLedgerRoutes.objectStore("orders", configs)
    private val rows3 = java.util.Arrays.asList("a", "b", "c")

    private def countRows = AccessLedgerCall.rows[java.util.List[String]](_.size())

    test("ledger not enabled: the body runs and access is never resolved") {
        GlobalStateFixture.installEnv(env(on = false))
        capture()
        var resolved = false
        val out = AccessLedgerCall.read(objectStoreRequest(), { resolved = true; access })(countRows)(rows3)
        assert(out eq rows3)
        assert(!resolved, "no config list is read with the ledger off")
        assert(captured.isEmpty)
        // on but never started: the same
        GlobalStateFixture.installEnv(env())
        AccessLedger.active = false
        assert(AccessLedgerCall.read(objectStoreRequest(), { resolved = true; access })(countRows)(rows3) eq rows3)
        assert(!resolved && captured.isEmpty)
    }

    test("a null request (a handler called outside Spring): the body only") {
        activate(env())
        capture()
        assert(AccessLedgerCall.read(null, access)(countRows)(rows3) eq rows3)
        assert(captured.isEmpty)
    }

    test("success: one success record with the caller's row count and a duration; the result is returned unchanged") {
        activate(env())
        capture()
        val out = AccessLedgerCall.read(objectStoreRequest(), access)(countRows)(rows3)
        assert(out eq rows3)
        assert(captured.size == 1)
        val r = captured.head
        assert(r.outcome == "success")
        assert(r.rowCount.contains(3L))
        assert(r.durationMs.exists(_ >= 0L))
        assert(r.resolution == "exact")
    }

    test("the store fails: one failure record, and the same exception reaches the handler") {
        activate(env())
        capture()
        val boom = new RuntimeException("store down")
        val thrown = intercept[RuntimeException](AccessLedgerCall.read(objectStoreRequest(), access)(countRows)(throw boom))
        assert(thrown eq boom)
        assert(captured.map(_.outcome) == List("failure"))
        assert(captured.head.rowCount.isEmpty)
    }

    test("a refusal the utility makes before reading is not a read: not recorded, still rethrown") {
        activate(env())
        capture()
        val refusal = new DatrisException("Only SELECT queries are allowed (WITH/CTE is also permitted)")
        val thrown = intercept[DatrisException](
            AccessLedgerCall.read(objectStoreRequest(), AccessLedgerRoutes.unresolved(), AccessLedgerCall.PlatformRefusal)(countRows)(throw refusal)
        )
        assert(thrown eq refusal)
        assert(captured.isEmpty)
        // A driver failure wrapped in a DatrisException is the store's: recorded.
        val driver = new DatrisException("query failed")
        driver.initCause(new java.sql.SQLException("connection reset"))
        intercept[DatrisException](
            AccessLedgerCall.read(objectStoreRequest(), AccessLedgerRoutes.unresolved(), AccessLedgerCall.PlatformRefusal)(countRows)(throw driver)
        )
        assert(captured.map(_.outcome) == List("failure"))
    }

    test("MongoRefusal: the two bounds are the store's, other platform refusals are not reads") {
        assert(!AccessLedgerCall.MongoRefusal(new ai.datris.util.MongoDBQueryUtil.QueryTimeLimitException(30)))
        assert(!AccessLedgerCall.MongoRefusal(new ai.datris.util.MongoDBQueryUtil.ResultTooLargeException(1024L)))
        assert(AccessLedgerCall.MongoRefusal(new ai.datris.util.MongoDBQueryUtil.DatabaseNotAvailableException))
        assert(AccessLedgerCall.MongoRefusal(new DatrisException("MongoDB filter contains blocked operator: $where")))
        assert(!AccessLedgerCall.MongoRefusal(new RuntimeException("socket closed")))
    }

    test("a pipeline the config list does not know: a failure is not recorded, a success is recorded flagged") {
        activate(env())
        capture()
        val unknown = AccessLedgerRoutes.objectStore("missing", configs)
        assert(unknown.unresolvedReason.contains(AccessLedgerRoutes.NoDataset))
        intercept[DatrisException](AccessLedgerCall.read(objectStoreRequest(), unknown)(countRows)(throw new DatrisException("Pipeline not found: missing")))
        assert(captured.isEmpty, "the utility refused an unknown pipeline before reading")
        AccessLedgerCall.read(objectStoreRequest(), unknown)(countRows)(rows3)
        assert(captured.size == 1 && captured.head.flagged && captured.head.pipeline.contains("missing"))
    }

    test("resolving access or completing it throws: recorded unresolved or as resolved, never a throw into the handler") {
        activate(env())
        capture()
        val out = AccessLedgerCall.read(objectStoreRequest(), throw new IllegalStateException("config store down"))(countRows)(rows3)
        assert(out eq rows3)
        assert(captured.size == 1 && captured.head.resolution == "unresolved")
        val out2 = AccessLedgerCall.read(objectStoreRequest(), access)((_, _: java.util.List[String]) => throw new IllegalStateException("bad"))(rows3)
        assert(out2 eq rows3)
        assert(captured.size == 2 && captured.last.resolution == "exact")
        // A sink that throws is swallowed by record (false), not the handler's problem.
        AccessLedger.sinkOverride = (_: AccessRecord) => throw new RuntimeException("sink broke")
        assert(AccessLedgerCall.read(objectStoreRequest(), access)(countRows)(rows3) eq rows3)
    }

    test("find: the discovery record is built from the result") {
        activate(env())
        capture()
        val result = new com.google.gson.JsonObject()
        val arr = new com.google.gson.JsonArray()
        val hit = new com.google.gson.JsonObject()
        hit.addProperty("name", "orders")
        arr.add(hit)
        result.add("results", arr)
        val out = AccessLedgerCall.read(request("GET", "/api/v1/catalog/find", key = key("agent-one")), ResolvedAccess(AccessLedgerRoutes.Discovery, Nil))(
            (_, r: com.google.gson.JsonObject) => AccessLedgerRoutes.find(r, configs)
        )(result)
        assert(out eq result)
        val rec = captured.head
        assert(rec.accessType == "discovery" && rec.rowCount.contains(1L))
        assert(rec.access == "metadata:read", rec.access)
        assert(rec.route == "GET /api/v1/catalog/find")
        assert(rec.datasets.flatMap(_.datasetId).exists(_.startsWith("dataset:objectstore:")))
    }

    test("the access key of each recorded route is its capability") {
        activate(env())
        capture()
        AccessLedger.record(request("POST", "/api/v1/search/qdrant", key = key("a")), AccessLedgerRoutes.search("qdrant", "c", None, Nil), "success")
        AccessLedger.record(request("POST", "/api/v1/query/snowflake", key = key("a")), AccessLedgerRoutes.unresolved(), "success")
        assert(captured.map(_.access) == List("search:vector", "query:snowflake"))
    }

    test("the search stores the ledger records are the registry's") {
        assert(AccessLedgerRoutes.SearchStores.sorted == ai.datris.util.VectorSearchRegistry.storeKeys.sorted)
    }

    // ------------------------------------------------------------ startup line (Decision 11)

    private def ledgerLog(body: => Unit): List[ILoggingEvent] = {
        val logger = LoggerFactory.getLogger("ai.datris.ledger").asInstanceOf[LogbackLogger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        logger.addAppender(appender)
        try body
        finally logger.detachAppender(appender)
        appender.list.asScala.toList
    }

    test("startup line: on says where reads are recorded and how to turn it off") {
        val m = AccessLedger.startupMessage(on = true, "oss-access-ledger", 0, strictMode = false)
        assert(m.contains("Access ledger on"))
        assert(m.contains("oss-access-ledger"))
        assert(m.contains("never expire"))
        assert(m.contains("USE_ACCESS_LEDGER=false"), "how to turn it off: " + m)
        assert(AccessLedger.startupMessage(on = true, "t", 30, strictMode = true).contains("expire after 30 days"))
        assert(AccessLedger.startupMessage(on = false, "t", 0, strictMode = false).contains("Access ledger off"))
    }

    test("start() logs the startup line at INFO on success, and the off line when off") {
        val events = ledgerLog(activate(env()))
        assert(
            events.exists(e =>
                e.getLevel == Level.INFO && e.getFormattedMessage.contains("Access ledger on") && e.getFormattedMessage.contains("USE_ACCESS_LEDGER=false")
            ),
            events.map(_.getFormattedMessage)
        )
        GlobalStateFixture.installEnv(env(on = false))
        val off = ledgerLog(assert(!AccessLedger.start()))
        assert(off.exists(e => e.getLevel == Level.INFO && e.getFormattedMessage.contains("Access ledger off")), off.map(_.getFormattedMessage))
    }

    // ------------------------------------------------------------ the call sites

    test("every recorded handler wraps its store call in AccessLedgerCall.read") {
        val api = mainScala.resolve("api")
        def count(file: String): Int = "AccessLedgerCall\\.read\\(".r.findAllMatchIn(read(api.resolve(file))).size
        // postgres, mongodb, objectstore, snowflake, sqlserver, databricks, natural
        assert(count("QueryAPIController.scala") == 7)
        assert(count("SearchAPIController.scala") == 1)
        assert(count("CatalogFindAPIController.scala") == 1)
        val query = read(api.resolve("QueryAPIController.scala"))
        Seq("ObjectStoreQueryUtil.query(", "SnowflakeQueryUtil.query(", "SqlServerQueryUtil.query(", "DatabricksQueryUtil.query(", "MongoDBQueryUtil.query(")
            .foreach(u => assert(query.contains(u), u))
        assert(Files.isRegularFile(mainScala.resolve("ledger/AccessLedgerLifecycle.scala")))
    }
}
