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
        after("MongoDBQueryUtil.scala", "MongoClients.create(", Nil)
        after("ObjectStoreQueryUtil.scala", "readFuture", Nil)
        // The warehouses signal inside withConnection, after the credentials
        // (and Databricks' warehouse) were resolved, just before the connect.
        after("SnowflakeConnectionUtil.scala", "DriverManager.getConnection(", Nil)
        after("SqlServerConnectionUtil.scala", "DriverManager.getConnection(", Nil)
        after("DatabricksConnectionUtil.scala", "DriverManager.getConnection(", Nil)
        def before(file: String, firsts: Seq[String]): Unit = {
            val src = read(util.resolve(file))
            val at = src.indexOf("ai.datris.ledger.StoreTouch.reached()")
            firsts.foreach { m =>
                val i = src.indexOf(m)
                assert(i >= 0 && i < at, file + ": '" + m + "' must run before the store signal")
            }
        }
        before("SnowflakeConnectionUtil.scala", Seq("CredentialResolver.resolveSnowflake("))
        before("SqlServerConnectionUtil.scala", Seq("CredentialResolver.resolveSqlServer("))
        before("DatabricksConnectionUtil.scala", Seq("CredentialResolver.resolveDatabricks(", "DatabricksWarehouse.effective("))
        // MongoDB: the caller's filter and projection are parsed, and the
        // secret read, before the signal (the override path signals before
        // its factory call).
        before(
            "MongoDBQueryUtil.scala",
            Seq("Document.parse(new com.google.gson.Gson().toJson(filter))", "Document.parse(new com.google.gson.Gson().toJson(projection))")
        )
        locally {
            val src = read(util.resolve("MongoDBQueryUtil.scala"))
            val secrets = src.indexOf("SecretsRetrieverUtil.mongoDbSecrets()")
            val second = src.indexOf("ai.datris.ledger.StoreTouch.reached()", src.indexOf("ai.datris.ledger.StoreTouch.reached()") + 1)
            assert(
                secrets >= 0 && second > secrets && src.indexOf("MongoClients.create(", second) > second,
                "MongoDB signals after mongoDbSecrets() and before the client is created"
            )
            assert(src.indexOf("factory()") > src.indexOf("ai.datris.ledger.StoreTouch.reached()"))
        }
        // The query utilities themselves no longer signal before the connect.
        Seq("SnowflakeQueryUtil.scala", "SqlServerQueryUtil.scala", "DatabricksQueryUtil.scala").foreach { f =>
            assert(!read(util.resolve(f)).contains("StoreTouch.reached()"), f + " signals before its credentials are resolved")
        }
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

    test("PipelineListCache: one re-read at a time, others use the list held; a late older read never replaces a newer list") {
        var clock = 0L
        val inRead = new java.util.concurrent.CountDownLatch(1)
        val release = new java.util.concurrent.CountDownLatch(1)
        val reads = new java.util.concurrent.atomic.AtomicInteger()
        @volatile var stored = Seq(objectStorePipeline("orders"))
        @volatile var block = false
        val cache = new PipelineListCache(
            _ => {
                reads.incrementAndGet()
                val now = stored
                if (block) { inRead.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
                now
            },
            now = () => clock
        )
        assert(cache.get("t", _ => true).isRight && reads.get == 1)
        clock = 120000L // expired
        block = true
        val slow = new Thread(() => { cache.get("t", _ => true); () })
        slow.start()
        assert(inRead.await(10, java.util.concurrent.TimeUnit.SECONDS))
        block = false
        // While that re-read is in flight, another read uses the held list and does not wait.
        val t0 = System.nanoTime()
        assert(cache.get("t", _ => true).map(_.map(_.name)) == Right(Seq("orders")))
        assert(reads.get == 2 && (System.nanoTime() - t0) < 5000000000L)
        release.countDown()
        slow.join(10000)
        assert(cache.size == 1)

        // Cold start is single-flight too (review of 8bee1b16, finding 1): with no
        // list held, a second caller waits (bounded; here at once) for the first
        // read and never starts its own. A read older than guardMs no longer
        // blocks a new one, and when it lands late it does not replace the list
        // read after it began.
        val firstIn = new java.util.concurrent.CountDownLatch(1)
        val firstGo = new java.util.concurrent.CountDownLatch(1)
        val calls = new java.util.concurrent.atomic.AtomicInteger()
        @volatile var clock2 = 100L
        val c2 = new PipelineListCache(
            _ =>
                if (calls.incrementAndGet() == 1) {
                    firstIn.countDown()
                    firstGo.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    Seq(objectStorePipeline("older"))
                } else Seq(objectStorePipeline("newer")),
            now = () => clock2,
            guardMs = 1000L,
            await = (_, _) => None
        )
        val first = new Thread(() => { c2.get("t", _ => true); () })
        first.start()
        assert(firstIn.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assert(c2.get("t", _ => true) == Left(PipelineListCache.WaitedOut) && calls.get == 1, "a second read started")
        clock2 = 1200L // the first read is past the guard
        assert(c2.get("t", _ => true).map(_.map(_.name)) == Right(Seq("newer")) && calls.get == 2)
        firstGo.countDown()
        first.join(10000)
        assert(c2.get("t", _ => true).map(_.map(_.name)) == Right(Seq("newer")), "the older read replaced the newer list")
    }

    test("forPipeline and forSearch: a config list that cannot be read is recorded unresolved, config-list-unreadable") {
        activate(env())
        capture()
        AccessLedgerCall.configListOverride = (_: String) => throw new IllegalStateException("config store down")
        val rows = AccessLedgerCall.forPipeline("orders")(AccessLedgerRoutes.objectStore("orders", _))
        assert(rows.unresolvedReason.contains(AccessLedgerRoutes.ConfigListUnreadable) && rows.flagged && rows.pipeline.contains("orders"), rows)
        assert(rows.accessType == AccessLedgerRoutes.Rows)
        val search = AccessLedgerCall.forSearch("qdrant", "kb", None)
        assert(search.unresolvedReason.contains(AccessLedgerRoutes.ConfigListUnreadable) && search.accessType == AccessLedgerRoutes.Search, search)
        // Through read: both arms recorded with the reason.
        AccessLedgerCall.read(objectStoreRequest(), AccessLedgerCall.forPipeline("orders")(AccessLedgerRoutes.objectStore("orders", _)))(countRows)(rows3)
        assert(captured.size == 1 && captured.head.unresolvedReason.contains(AccessLedgerRoutes.ConfigListUnreadable))

        // A readable list resolves exactly, and nothing is cached through the seam.
        AccessLedgerCall.configListOverride = (_: String) => Seq(objectStorePipeline("orders"), qdrantPipeline("kb-feed", "kb"))
        val ok = AccessLedgerCall.forPipeline("orders")(AccessLedgerRoutes.objectStore("orders", _))
        assert(!ok.flagged && ok.datasets.flatMap(_.pipelines) == Seq("orders"), ok)
        val found = AccessLedgerCall.forSearch("qdrant", "kb", None)
        assert(!found.flagged && found.datasets.flatMap(_.pipelines) == Seq("kb-feed"), found)
        assert(AccessLedgerCall.pipelineLists.size == 0)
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
        def countSql(file: String): Int = "AccessLedgerCall\\.readSql\\(".r.findAllMatchIn(read(api.resolve(file))).size
        // mongodb, objectstore, and the snowflake, sqlserver and databricks
        // previews; caller SQL (postgres, natural and the three warehouse
        // routes) goes through readSql (plans/stories/access-ledger-sql-tables.md).
        assert(count("QueryAPIController.scala") == 5)
        assert(countSql("QueryAPIController.scala") == 5)
        assert(count("SearchAPIController.scala") == 1)
        assert(count("CatalogFindAPIController.scala") == 1)
        val query = read(api.resolve("QueryAPIController.scala"))
        Seq("ObjectStoreQueryUtil.query(", "SnowflakeQueryUtil.query(", "SqlServerQueryUtil.query(", "DatabricksQueryUtil.query(", "MongoDBQueryUtil.query(")
            .foreach(u => assert(query.contains(u), u))
        assert(Files.isRegularFile(mainScala.resolve("ledger/AccessLedgerLifecycle.scala")))
    }
}
