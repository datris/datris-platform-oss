package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisEnvironment, PipelineStatus, PipelineStatusSummary, PipelineStatusSummaryTable, PipelineStatusTable, TenantContext}
import com.google.gson.Gson
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._
import scala.collection.mutable

/** Rollup classification of one job's event stream. Pins the contract agents
  * rely on: `lastError` names the destination loader that failed and carries
  * its own message, not JobRunner plus a stack trace. */
class PipelineStatusUtilSpec extends AnyFunSuite {

    private var clock = 1000L
    private def ev(process: String, state: String, code: String, description: String, aiSummary: String = null): PipelineStatus = {
        clock += 1
        PipelineStatus(0, "t" + clock, "orders", process, "pub-1", "job-1", "orders.csv", state, code, description, clock, aiSummary = aiSummary)
    }

    test("loader failure: lastError names the loader and carries its message, not the JobRunner stack") {
        val events = List(
            ev("JobRunner", "begin", "info", "Process started"),
            ev("PostgresLoader", "processing", "info", "Loading 6 rows"),
            ev("PostgresLoader", "end", "error", "PostgresLoader failed: connection refused: db:5432"),
            ev("JobRunner", "end", "info", "Process completed, error: PostgresLoader failed: connection refused: db:5432\njava.lang.RuntimeException: ...")
        )
        val job = PipelineStatusUtil.classifyJob(events)
        assert(job.status == "error")
        assert(job.lastError.processName == "PostgresLoader")
        assert(job.lastError.description == "PostgresLoader failed: connection refused: db:5432")
        assert(!job.lastError.description.contains("java.lang"))
    }

    test("two destinations, one fails: still one job, lastError is the failing loader") {
        val events = List(
            ev("JobRunner", "begin", "info", "Process started"),
            ev("MongoDBLoader", "end", "info", "Process completed successfully"),
            ev("SnowflakeLoader", "end", "error", "SnowflakeLoader failed: Table ORDERS does not exist"),
            ev("JobRunner", "end", "info", "Process completed, error: SnowflakeLoader failed: Table ORDERS does not exist\nstack")
        )
        val job = PipelineStatusUtil.classifyJob(events)
        assert(job.status == "error")
        assert(job.pipelineToken == "job-1")
        assert(job.lastError.processName == "SnowflakeLoader")
        assert(job.lastError.description == "SnowflakeLoader failed: Table ORDERS does not exist")
    }

    test("all destinations succeed: success with no lastError") {
        val events = List(
            ev("JobRunner", "begin", "info", "Process started"),
            ev("PostgresLoader", "end", "info", "Process completed successfully"),
            ev("QdrantLoader", "end", "info", "Process completed successfully"),
            ev("JobRunner", "end", "info", "Process completed")
        )
        val job = PipelineStatusUtil.classifyJob(events)
        assert(job.status == "success")
        assert(job.lastError == null)
    }

    test("job-thread failure (no loader involved) keeps the JobRunner error event") {
        val events = List(
            ev("JobRunner", "begin", "info", "Process started"),
            ev("DataQuality", "processing", "info", "Validating"),
            ev("JobRunner", "end", "error", "Process completed, error: java.lang.IllegalStateException: bad schema\n\tat ...")
        )
        val job = PipelineStatusUtil.classifyJob(events)
        assert(job.status == "error")
        assert(job.lastError.processName == "JobRunner")
    }

    test("AI suggestion headline is picked up independently of which event carries the error") {
        val events = List(
            ev("JobRunner", "begin", "info", "Process started"),
            ev("PostgresLoader", "end", "error", "PostgresLoader failed: connection refused"),
            ev("JobRunner", "end", "info", "Process completed, error: PostgresLoader failed: connection refused\nstack"),
            ev("JobRunner", "end", "info", "AI Suggested Fix: check the host", aiSummary = "check the host")
        )
        val job = PipelineStatusUtil.classifyJob(events)
        assert(job.status == "error")
        assert(job.lastError.processName == "PostgresLoader")
        assert(job.lastError.aiSummary == "check the host")
    }

    // ---- scratch destination (story: scratch-destination-server) ----

    test("non-scratch jobs have null result fields") {
        val events = List(
            ev("JobRunner", "begin", "info", "Process started"),
            ev("PostgresLoader", "end", "info", "Process completed successfully"),
            ev("JobRunner", "end", "info", "Process completed")
        )
        val job = PipelineStatusUtil.classifyJob(events)
        assert(job.status == "success")
        assert(job.resultUri == null)
        assert(job.resultRowCount == null)
        assert(job.resultExpiresAt == null)
        assert(job.resultPreview == null)
        assert(job.resultTruncated == null)
    }

    // ---- status by pipeline name (story: status-pipelinename-filter) ----
    // GET /pipeline/status?pipelinename=X reads only X's summary rows, a page
    // of 20 at a time, newest first. Without a name the read is the v1.63.0
    // one: getPageOfItemsAsJSON(summary table, page - 1, 20, "created_at").

    private val gson = new Gson

    /** Summary table `status-summary` and events table `status` in memory.
      * The unfiltered page read sorts and pages like MongoDBUtil (no
      * filter); the filtered read is the trait default over
      * getAllItemsAsJSON. Every page read is recorded. */
    private class SummaryDb(summaries: Seq[PipelineStatusSummary], events: Map[String, Seq[PipelineStatus]] = Map.empty) extends InMemoryUserDb {
        val pageCalls: mutable.Buffer[(String, Int, Int, String, Boolean)] = mutable.Buffer()
        val whereInCalls: mutable.Buffer[(String, String, Set[String], Int, Int, String)] = mutable.Buffer()
        private def rowJson(s: PipelineStatusSummary): String = gson.toJson(PipelineStatusSummaryTable(s.pipelineToken, s, s.createdAt))
        override def getAllItemsAsJSON(tableName: String): List[String] =
            if (tableName == "status-summary") scala.util.Random.shuffle(summaries.map(rowJson).toList) else Nil
        override def getPageOfItemsAsJSON(tableName: String, pageNbr: Int, maxPageSize: Int, sortField: String, sortDescending: Boolean): List[String] = {
            pageCalls += ((tableName, pageNbr, maxPageSize, sortField, sortDescending))
            if (tableName != "status-summary") Nil
            else summaries.sortBy(-_.createdAt).drop(pageNbr * maxPageSize).take(maxPageSize).map(rowJson).toList
        }
        override def getPageOfItemsWhereInAsJSON(
            tableName: String,
            field: String,
            values: Set[String],
            pageNbr: Int,
            maxPageSize: Int,
            sortField: String,
            sortDescending: Boolean
        ): List[String] = {
            whereInCalls += ((tableName, field, values, pageNbr, maxPageSize, sortField))
            super.getPageOfItemsWhereInAsJSON(tableName, field, values, pageNbr, maxPageSize, sortField, sortDescending)
        }
        override def queryJSONItemsByKey(tableName: String, keyName: String, key: String): List[String] =
            if (tableName == "status" && keyName == "pipeline_token")
                events.getOrElse(key, Nil).map(e => gson.toJson(PipelineStatusTable(e.pipelineToken, e, e.epoch))).toList
            else Nil
    }

    private val base = 1800000000000L

    /** Row `i` of `pipeline`: created `i` seconds before `base` (higher i = older). */
    private def row(i: Int, pipeline: String, status: String = "success"): PipelineStatusSummary = {
        val at = base - i * 1000L
        PipelineStatusSummary("ts" + i, at, at, pipeline, "tok-" + i, "JobRunner", "s", "e", "1s", status)
    }

    /** Three pipelines' runs interleaved in time: i % 3 picks the pipeline. */
    private val interleaved: Seq[PipelineStatusSummary] =
        (0 until 75).map(i => row(i, Seq("orders", "payroll", "orders_old")(i % 3)))

    private def withEnv[T](body: => T): T = {
        val saved = DatrisEnvironment.values
        val e = InMemoryUserDb.env().copy(pipelineStatusTableName = "status")
        DatrisEnvironment.init(e)
        TenantContext.set(e)
        try body
        finally {
            TenantContext.clear()
            DatrisEnvironment.values = saved
        }
    }

    private def tokens(l: java.util.List[PipelineStatusSummary]): Seq[String] = l.asScala.map(_.pipelineToken).toSeq

    test("a named query returns only that pipeline's jobs, newest first") {
        withEnv {
            val db = new SummaryDb(interleaved)
            val got = PipelineStatusUtil.getPipelineStatusSummary("payroll", 1, db)
            val expected = interleaved.filter(_.pipeline == "payroll").sortBy(-_.createdAt).take(20).map(_.pipelineToken)
            assert(got.asScala.forall(_.pipeline == "payroll"), got.asScala.map(_.pipeline))
            assert(tokens(got) == expected)
            assert(got.size == 20)
            assert(db.pageCalls.isEmpty, "a named query must not read the unfiltered page")
        }
    }

    test("page 2 of a named query continues that pipeline's jobs") {
        withEnv {
            val db = new SummaryDb(interleaved)
            val all = interleaved.filter(_.pipeline == "orders").sortBy(-_.createdAt).map(_.pipelineToken)
            assert(all.size == 25)
            val p1 = tokens(PipelineStatusUtil.getPipelineStatusSummary("orders", 1, db))
            val p2 = tokens(PipelineStatusUtil.getPipelineStatusSummary("orders", 2, db))
            val p3 = tokens(PipelineStatusUtil.getPipelineStatusSummary("orders", 3, db))
            assert(p1 == all.take(20))
            assert(p2 == all.slice(20, 25))
            assert(p3.isEmpty)
        }
    }

    test("an unknown name returns an empty page") {
        withEnv {
            val db = new SummaryDb(interleaved)
            val got = PipelineStatusUtil.getPipelineStatusSummary("no_such_pipeline", 1, db)
            assert(got != null)
            assert(got.isEmpty)
            assert(db.pageCalls.isEmpty, "an unknown name must not fall back to every pipeline's page")
        }
    }

    test("a blank or absent name returns every pipeline's jobs, as before") {
        withEnv {
            for (name <- Seq(null, "", "   "); page <- Seq(1, 2, 4)) {
                val db = new SummaryDb(interleaved)
                val got = PipelineStatusUtil.getPipelineStatusSummary(name, page, db)
                // the v1.63.0 read, exactly: one unfiltered page, same arguments
                assert(db.pageCalls.toList == List(("status-summary", page - 1, 20, "created_at", true)), (name, page))
                assert(db.whereInCalls.isEmpty, (name, page))
                // and the same answer, byte for byte, as that page mapped as before
                val v163 = interleaved.sortBy(-_.createdAt).drop((page - 1) * 20).take(20).toList.asJava
                assert(gson.toJson(got) == gson.toJson(v163), (name, page))
            }
        }
    }

    // Bullet 5, lead ruling 2026-11-29: exact match on the stored name, the
    // parameter trimmed; no lower-casing and no case-insensitive fallback. A
    // pipeline's name is stored as saved and the run writes that name into
    // json.pipeline, so "Orders" and "orders" can be two pipelines. A run
    // recorded under an earlier name of a renamed pipeline is not included.
    test("the filter matches the stored name as a save stores it (verbatim; the parameter trimmed)") {
        withEnv {
            val rows = (0 until 30).map(i => row(i, if (i % 2 == 0) "Orders_Daily" else "payroll"))
            val db = new SummaryDb(rows)
            val expected = rows.filter(_.pipeline == "Orders_Daily").sortBy(-_.createdAt).take(20).map(_.pipelineToken)
            for (sent <- Seq("Orders_Daily", "  Orders_Daily ", "\tOrders_Daily\n")) {
                val got = PipelineStatusUtil.getPipelineStatusSummary(sent, 1, db)
                assert(tokens(got) == expected, sent)
            }
        }
    }

    test("a name differing only in letter case from a stored one returns an empty page; \"Orders\" and \"orders\" each return only their own rows") {
        withEnv {
            val rows = (0 until 40).map(i => row(i, Seq("Orders", "orders", "payroll", "Orders_Daily")(i % 4)))
            val db = new SummaryDb(rows)
            def own(n: String) = rows.filter(_.pipeline == n).sortBy(-_.createdAt).take(20).map(_.pipelineToken)
            assert(own("Orders").size == 10 && own("orders").size == 10)
            assert(tokens(PipelineStatusUtil.getPipelineStatusSummary("Orders", 1, db)) == own("Orders"))
            assert(tokens(PipelineStatusUtil.getPipelineStatusSummary("orders", 1, db)) == own("orders"))
            assert(tokens(PipelineStatusUtil.getPipelineStatusSummary(" orders ", 1, db)) == own("orders"))
            for (sent <- Seq("ORDERS", "oRdErS", "orders_daily", "PAYROLL", "Payroll")) {
                val got = PipelineStatusUtil.getPipelineStatusSummary(sent, 1, db)
                assert(got != null && got.isEmpty, sent + ": " + tokens(got))
            }
            assert(db.pageCalls.isEmpty, "a named query must not read the unfiltered page")
        }
    }

    test("a row stuck on processing is still corrected from its events in a named query") {
        withEnv {
            val stuck = row(0, "orders", status = "processing")
            val otherStuck = row(1, "payroll", status = "processing")
            val done = row(2, "orders")
            def e(tok: String, process: String, state: String, code: String, at: Long) =
                PipelineStatus(0, "dt", "orders", process, "pub", tok, "orders.csv", state, code, "d", at)
            val events = Map(
                stuck.pipelineToken -> Seq(
                    e(stuck.pipelineToken, "JobRunner", "begin", "info", stuck.createdAt + 1000),
                    e(stuck.pipelineToken, "JobRunner", "end", "info", stuck.createdAt + 5000)
                )
            )
            val db = new SummaryDb(Seq(stuck, otherStuck, done), events)
            val got = PipelineStatusUtil.getPipelineStatusSummary("orders", 1, db).asScala
            assert(got.map(_.pipelineToken) == Seq(stuck.pipelineToken, done.pipelineToken))
            assert(got.head.status == "success", got.head)
            assert(got.head.totalTime != stuck.totalTime, got.head)
            assert(got(1).status == "success")
        }
    }

    // ---- the (json.pipeline, created_at desc) index: once per table, retried after a failure ----

    private def uniqueTable(tag: String): String = "idx-" + tag + "-" + java.util.UUID.randomUUID()

    test("index: two calls for one table give one build, with the summary index keys") {
        val table = uniqueTable("once")
        val builds = mutable.Buffer[(String, Seq[(String, Int)])]()
        val submitted = mutable.Buffer[Runnable]()
        def call(): Unit = PipelineStatusUtil.ensureSummaryPipelineIndex(table, (t, k) => builds += ((t, k)), r => { submitted += r; r.run() })
        call()
        call()
        assert(submitted.size == 1)
        assert(builds.toList == List((table, Seq("json.pipeline" -> 1, "created_at" -> -1))))
        // another table is its own build
        val other = uniqueTable("other")
        PipelineStatusUtil.ensureSummaryPipelineIndex(other, (t, k) => builds += ((t, k)), _.run())
        assert(builds.map(_._1).toList == List(table, other))
    }

    test("index: a build that throws is retried on the next call, and nothing reaches the caller") {
        val table = uniqueTable("retry")
        var attempts = 0
        def failing(t: String, k: Seq[(String, Int)]): Unit = { attempts += 1; throw new RuntimeException("mongo down") }
        PipelineStatusUtil.ensureSummaryPipelineIndex(table, failing, _.run())
        assert(attempts == 1)
        PipelineStatusUtil.ensureSummaryPipelineIndex(table, failing, _.run())
        assert(attempts == 2, "a failed build is tried again")
        var built = 0
        PipelineStatusUtil.ensureSummaryPipelineIndex(table, (_, _) => built += 1, _.run())
        PipelineStatusUtil.ensureSummaryPipelineIndex(table, (_, _) => built += 1, _.run())
        assert(built == 1, "once it succeeds it is not built again")
    }

    test("index: a submit that throws reaches no caller and is retried on the next call") {
        val table = uniqueTable("submit")
        PipelineStatusUtil.ensureSummaryPipelineIndex(
            table,
            (_, _) => fail("not submitted"),
            _ => throw new java.util.concurrent.RejectedExecutionException("full")
        )
        var built = 0
        PipelineStatusUtil.ensureSummaryPipelineIndex(table, (_, _) => built += 1, _.run())
        assert(built == 1)
    }

    test("index: a store that is not Mongo builds nothing, and a null table is ignored") {
        withEnv {
            PipelineStatusUtil.ensureSummaryPipelineIndex("status-summary", new SummaryDb(Nil))
            PipelineStatusUtil.ensureSummaryPipelineIndex(null, (_, _) => fail("no table"), _.run())
        }
    }
}
