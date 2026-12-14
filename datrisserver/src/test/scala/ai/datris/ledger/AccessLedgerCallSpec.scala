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

    /** A body that reaches the store, then throws `e` (what a utility does). */
    private def storeFails(e: Throwable): Nothing = {
        StoreTouch.reached()
        throw e
    }

    test("the store fails after it was reached: one failure record, and the same exception reaches the handler") {
        activate(env())
        capture()
        val boom = new RuntimeException("store down")
        val thrown = intercept[RuntimeException](AccessLedgerCall.read(objectStoreRequest(), access)(countRows)(storeFails(boom)))
        assert(thrown eq boom)
        assert(captured.map(_.outcome) == List("failure"))
        assert(captured.head.rowCount.isEmpty)
    }

    test("a throw before the store was reached is not a read: not recorded, rethrown unchanged") {
        activate(env())
        capture()
        // validation, an unknown pipeline, a missing prefixKey, a missing secret, the embedding call
        Seq(
            new DatrisException("Only SELECT queries are allowed (WITH/CTE is also permitted)"),
            new DatrisException("Pipeline not found: orders"),
            new DatrisException("Pipeline 'orders' objectStore is missing prefixKey"),
            new DatrisException("Chroma secret not found: oss/chroma"),
            new java.io.IOException("embedding provider unreachable"),
            new ai.datris.util.MongoDBQueryUtil.DatabaseNotAvailableException
        ).foreach { e =>
            val thrown = intercept[Exception](AccessLedgerCall.read(objectStoreRequest(), access)(countRows)(throw e))
            assert(thrown eq e)
        }
        assert(captured.isEmpty, captured)
    }

    test("Chroma and Weaviate failures after the store call are recorded, whatever the exception type") {
        activate(env())
        capture()
        val search = AccessLedgerRoutes.search("chroma", "docs", None, Nil)
        Seq(
            new DatrisException("Chroma query failed (HTTP 500): internal error"),
            new DatrisException("Chroma collection not found: docs"),
            new DatrisException("Failed to get Weaviate class schema: no such class"),
            new DatrisException("Weaviate search failed: timeout"),
            new ai.datris.util.MongoDBQueryUtil.QueryTimeLimitException(30),
            new ai.datris.util.MongoDBQueryUtil.ResultTooLargeException(1024L)
        ).foreach { e =>
            val thrown = intercept[Exception](AccessLedgerCall.read(request("POST", "/api/v1/search/chroma", key = key("a")), search)(countRows)(storeFails(e)))
            assert(thrown eq e)
        }
        assert(captured.map(_.outcome) == List.fill(6)("failure"), captured)
    }

    test("the utilities signal the store just before their store call, and the Chroma and Weaviate failures come after it") {
        val util = mainScala.resolve("util")
        def after(file: String, marker: String, messages: Seq[String]): Unit = {
            val src = read(util.resolve(file))
            val at = src.indexOf("ai.datris.ledger.StoreTouch.reached()")
            assert(at >= 0, file + " never signals the store")
            messages.foreach(m => assert(src.indexOf(m) > at, file + ": '" + m + "' is thrown before the store signal"))
            assert(src.indexOf(marker) > at, file + ": " + marker + " runs before the store signal")
        }
        after("ChromaSearchUtil.scala", "httpClient.execute(", Seq("Chroma query failed", "Chroma collection not found"))
        after("WeaviateSearchUtil.scala", "classGetter()", Seq("Failed to get Weaviate class schema", "Weaviate search failed"))
        after("QdrantSearchUtil.scala", "searchAsync(", Nil)
        after("MilvusSearchUtil.scala", "new MilvusClientV2(", Nil)
        after("PGVectorSearchUtil.scala", "DriverManager.getConnection(", Nil)
        after("MongoDBQueryUtil.scala", "coll.find(", Nil)
        after("ObjectStoreQueryUtil.scala", "readFuture", Nil)
        after("SnowflakeQueryUtil.scala", "SnowflakeConnectionUtil.withConnection(", Nil)
        after("SqlServerQueryUtil.scala", "SqlServerConnectionUtil.withConnection(", Nil)
        after("DatabricksQueryUtil.scala", "DatabricksConnectionUtil.withConnection(db, pipelineName", Nil)
        after("PostgresQueryUtil.scala", "PostgresPool.withEvictableConnection(", Nil)
        // Embedding and the secret come first: their failures are not reads.
        Seq("QdrantSearchUtil.scala", "MilvusSearchUtil.scala", "WeaviateSearchUtil.scala", "ChromaSearchUtil.scala", "PGVectorSearchUtil.scala").foreach { f =>
            val src = read(util.resolve(f))
            assert(src.indexOf("EmbeddingUtil.generateVectors") < src.indexOf("ai.datris.ledger.StoreTouch.reached()"), f)
        }
    }

    test("a refusal after the store was contacted (the pgvector dimension pre-check) is not recorded") {
        activate(env())
        capture()
        val e = new DatrisException("Vector dimension mismatch on public.kb: collection stores 1024-dim vectors")
        intercept[DatrisException](AccessLedgerCall.read(objectStoreRequest(), access)(countRows) {
            StoreTouch.reached()
            StoreTouch.refused()
            throw e
        })
        assert(captured.isEmpty)
        val src = read(mainScala.resolve("util/PGVectorSearchUtil.scala"))
        assert(src.indexOf("ai.datris.ledger.StoreTouch.refused()") < src.indexOf("Vector dimension mismatch"))
    }

    test("the store signal outside a recorded read does nothing and does not leak into the next read") {
        StoreTouch.reached() // no read running: a no-op
        activate(env())
        capture()
        intercept[DatrisException](AccessLedgerCall.read(objectStoreRequest(), access)(countRows)(throw new DatrisException("refused")))
        assert(captured.isEmpty)
        // nested: the inner read's signal is its own
        AccessLedgerCall.read(objectStoreRequest(), access)(countRows) {
            intercept[RuntimeException](AccessLedgerCall.read(objectStoreRequest(), access)(countRows)(storeFails(new RuntimeException("inner"))))
            rows3
        }
        assert(captured.map(_.outcome) == List("failure", "success"))
    }

    test("a pipeline the config list does not know: a success is recorded flagged, a refusal is not") {
        activate(env())
        capture()
        val unknown = AccessLedgerRoutes.objectStore("missing", configs)
        assert(unknown.unresolvedReason.contains(AccessLedgerRoutes.NoDataset))
        intercept[DatrisException](AccessLedgerCall.read(objectStoreRequest(), unknown)(countRows)(throw new DatrisException("Pipeline not found: missing")))
        assert(captured.isEmpty, "the utility refused an unknown pipeline before reaching the store")
        AccessLedgerCall.read(objectStoreRequest(), unknown)(countRows)(rows3)
        assert(captured.size == 1 && captured.head.flagged && captured.head.pipeline.contains("missing"))
    }

    test("the config list could not be read: the read is still recorded, unresolved, success and store failure alike") {
        activate(env())
        capture()
        val unreadable = AccessLedgerRoutes.configListUnreadable(AccessLedgerRoutes.Rows, Some("orders"))
        assert(unreadable.unresolvedReason.contains("config-list-unreadable") && unreadable.flagged)
        AccessLedgerCall.read(objectStoreRequest(), unreadable)(countRows)(rows3)
        intercept[RuntimeException](AccessLedgerCall.read(objectStoreRequest(), unreadable)(countRows)(storeFails(new RuntimeException("down"))))
        assert(captured.map(_.outcome) == List("success", "failure"))
        assert(captured.forall(r => r.unresolvedReason.contains("config-list-unreadable") && r.pipeline.contains("orders")))
    }

    // ------------------------------------------------------------ PipelineListCache

    test("PipelineListCache: cached for the TTL, a read error is never cached, a list that lacks the name is re-read after a few seconds") {
        var clock = 0L
        var reads = 0
        var fail = false
        var stored = Seq(objectStorePipeline("orders"))
        val cache = new PipelineListCache(
            _ => {
                reads += 1
                if (fail) throw new IllegalStateException("config store down")
                stored
            },
            ttlMs = 60000L,
            refreshAfterMs = 5000L,
            now = () => clock
        )
        def names(r: Either[String, Seq[ai.datris.model.PipelineConfig]]) = r.map(_.map(_.name))
        val hasOrders: Seq[ai.datris.model.PipelineConfig] => Boolean = _.exists(_.name == "orders")
        assert(names(cache.get("t", hasOrders)) == Right(Seq("orders")) && reads == 1)
        clock = 30000L
        assert(cache.get("t", hasOrders).isRight && reads == 1, "within the TTL: cached")
        // a pipeline created a moment ago
        stored = stored :+ objectStorePipeline("fresh")
        val hasFresh: Seq[ai.datris.model.PipelineConfig] => Boolean = _.exists(_.name == "fresh")
        assert(names(cache.get("t", hasFresh)).exists(_.contains("fresh")) && reads == 2, "re-read: the cached list did not name it")
        clock = 31000L
        assert(names(cache.get("t", _.exists(_.name == "nope"))).isRight && reads == 2, "an unknown name re-reads at most every few seconds")
        // a read error: Left, and not cached as an empty list
        clock = 200000L
        fail = true
        assert(cache.get("t", hasOrders).isLeft)
        assert(cache.get("t", hasOrders).isLeft && reads == 4, "the error was not cached: tried again")
        fail = false
        assert(names(cache.get("t", hasOrders)).exists(_.contains("orders")))
    }

    // ------------------------------------------------------------ bounded not-datris id

    test("an oversized searched container: datasetId keeps a prefix and a hash, at most 255 characters, still not-datris") {
        val huge = "c" * (1024 * 1024)
        val r = AccessLedgerRoutes.search("qdrant", huge, None, Seq(qdrantPipeline("docs", "docs_chunks")))
        assert(r.resolution == "not-datris" && r.flagged)
        val id = r.datasets.head.datasetId.get
        assert(id.length == AccessLedgerRoutes.MaxRequestDatasetIdLength, id.length)
        assert(id.startsWith("dataset:qdrant:ccc"))
        assert(id.contains("~sha256:"))
        // identical oversized names correlate; different ones do not
        assert(AccessLedgerRoutes.search("qdrant", huge, None, Nil).datasets.head.datasetId.contains(id))
        assert(!AccessLedgerRoutes.search("qdrant", huge + "d", None, Nil).datasets.head.datasetId.contains(id))
        // a pgvector schema counts toward the same bound
        val pg = AccessLedgerRoutes.search("pgvector", "t", Some("s" * 5000), Nil).datasets.head.datasetId.get
        assert(pg.length == 255 && pg.startsWith("dataset:pgvector:sss"))
        // short names are untouched
        assert(AccessLedgerRoutes.search("qdrant", "short", None, Nil).datasets.head.datasetId.contains("dataset:qdrant:short"))
        assert(AccessLedgerRoutes.boundedDatasetId("x" * 255) == "x" * 255)
        // the match is made on the full name: a pipeline's own long container stays exact with its stored id
        val longName = "k" * 300
        val p = qdrantPipeline("long", longName)
        val exact = AccessLedgerRoutes.search("qdrant", longName, None, Seq(p))
        assert(exact.resolution == "exact" && exact.datasets.head.datasetId.contains("dataset:qdrant:" + longName))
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
