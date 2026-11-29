package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.gson.Gson
import ai.datris.model._
import org.slf4j.{Logger, LoggerFactory}

import java.sql.Timestamp
import java.util.Date
import scala.collection.JavaConverters._

object PipelineStatusUtil {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    /** Page `page` (1-based, [[SummaryPageSize]] rows, newest first) of the
      * summary rows. With a pipeline name (trimmed, not blank): only the rows
      * whose stored `json.pipeline` is exactly that name (case-sensitive; rows
      * recorded under an earlier name of a renamed pipeline are not included),
      * one filtered store read; a name that matches no row gives an empty
      * page. Without a name (null, empty or blank): every pipeline's rows, the
      * unfiltered page read. Each row returned is brought up to date by
      * [[currentSummary]]. */
    def getPipelineStatusSummary(pipelineName: String, page: Int, db: NoSQLDbUtility = NoSQLDbUtil): java.util.List[PipelineStatusSummary] = {
        val table = DatrisEnvironment.current.pipelineStatusSummaryTableName
        val name = Option(pipelineName).map(_.trim).filter(_.nonEmpty)
        val tableList = name match {
            case Some(n) =>
                ensureSummaryPipelineIndex(table, db)
                db.getPageOfItemsWhereInAsJSON(table, SummaryPipelineField, Set(n), page - 1, SummaryPageSize, "created_at")
            case None =>
                db.getPageOfItemsAsJSON(table, page - 1, 20, "created_at")
        }
        val gson = new Gson
        tableList.map(json => currentSummary(gson.fromJson(json, classOf[PipelineStatusSummaryTable]).json, db)).sortWith(_.createdAt > _.createdAt).asJava
    }

    /** Summary tables whose (`json.pipeline`, `created_at` desc) index has
      * been requested in this process (in flight or done). */
    private val summaryIndexRequested = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()

    /** One daemon thread builds the summary indexes, so a build on a large
      * collection never holds up a request or the server's start. */
    private lazy val indexExecutor = java.util.concurrent.Executors.newSingleThreadExecutor((r: Runnable) => {
        val t = new Thread(r, "summary-index")
        t.setDaemon(true)
        t
    })

    /** Ensure the compound index (`json.pipeline` ascending, `created_at`
      * descending) on summary table `table`, once per table per process, on a
      * background thread. Mongo store only (other stores: nothing). Never
      * throws: a failure is logged and the next call tries again. Called at
      * start for the default environment and on a filtered summary read
      * (named, or a limited caller's page) for any other. */
    def ensureSummaryPipelineIndex(table: String, db: NoSQLDbUtility = NoSQLDbUtil): Unit =
        db match {
            case m: MongoDBUtil =>
                ensureSummaryPipelineIndex(table, (t, keys) => m.ensureCompoundIndex(t, keys), r => { indexExecutor.submit(r); () })
            case _ =>
        }

    /** The summary index's key, in order. */
    private[util] def SummaryPipelineIndexKeys: Seq[(String, Int)] = Seq(SummaryPipelineField -> 1, "created_at" -> -1)

    /** [[ensureSummaryPipelineIndex]] with the build (`build(table, keys)`)
      * and the way it is run (`submit`) given: a table is submitted once
      * until its build fails, then submitted again on the next call. Nothing
      * thrown by `submit` or `build` reaches the caller. */
    private[util] def ensureSummaryPipelineIndex(
        table: String,
        build: (String, Seq[(String, Int)]) => Unit,
        submit: Runnable => Unit
    ): Unit =
        if (table != null && summaryIndexRequested.add(table))
            try
                submit(new Runnable {
                    def run(): Unit =
                        try {
                            build(table, SummaryPipelineIndexKeys)
                            logger.info("Ensured index (" + SummaryPipelineField + ", created_at desc) on " + table)
                        } catch {
                            case e: Exception =>
                                summaryIndexRequested.remove(table)
                                val why = e.getClass.getSimpleName + MongoDBUtil.mongoErrorCode(e)
                                logger.warn("Could not create the pipeline-name index on " + table + " (continuing): " + why)
                        }
                })
            catch {
                case e: Exception =>
                    summaryIndexRequested.remove(table)
                    logger.warn("Could not schedule the pipeline-name index on " + table + " (continuing): " + e.getMessage)
            }

    /** Rows per page of the summary table ([[getPipelineStatusSummary]],
      * [[getVisiblePipelineStatusSummary]]). */
    val SummaryPageSize = 20

    /** Store field of a summary row's pipeline name. */
    val SummaryPipelineField = "json.pipeline"

    /** Page `page` (1-based, [[SummaryPageSize]] rows, newest first) of the
      * summary rows filed under one of `pipelines`, for a caller that may
      * see only those: one store query whose filter keeps those names, with
      * the sort, skip and limit [[getPipelineStatusSummary]] uses, so page
      * N is rows [20(N-1), 20N) of the rows the caller may see and every
      * one of them is reachable. Each row returned is brought up to date as
      * [[getPipelineStatusSummary]] does (a row still `processing` is
      * checked against its events, one read per such row returned). No
      * store read for an empty set. */
    def getVisiblePipelineStatusSummary(
        pipelines: Set[String],
        page: Int,
        db: NoSQLDbUtility = NoSQLDbUtil
    ): java.util.List[PipelineStatusSummary] = {
        if (pipelines == null || pipelines.isEmpty) return new java.util.ArrayList[PipelineStatusSummary]()
        ensureSummaryPipelineIndex(DatrisEnvironment.current.pipelineStatusSummaryTableName, db)
        val tableList = db.getPageOfItemsWhereInAsJSON(
            DatrisEnvironment.current.pipelineStatusSummaryTableName,
            SummaryPipelineField,
            pipelines,
            page - 1,
            SummaryPageSize,
            "created_at"
        )
        val gson = new Gson
        tableList.map(json => currentSummary(gson.fromJson(json, classOf[PipelineStatusSummaryTable]).json, db)).sortWith(_.createdAt > _.createdAt).asJava
    }

    /** A summary row as [[getPipelineStatusSummary]] shows it: a row still
      * `processing` takes its status from its events when they hold a
      * terminal one, else its elapsed time (and `error` once timed out). */
    private def currentSummary(pipelineStatusSummary: PipelineStatusSummary, db: NoSQLDbUtility): PipelineStatusSummary =
        if (pipelineStatusSummary.status.compareToIgnoreCase("processing") == 0) {
            deriveStatusFromEvents(pipelineStatusSummary.pipelineToken, db) match {
                case Some((terminalStatus, latestEventMillis)) =>
                    val (elapsed, _) = ElapsedTimeUtil.getElapsedTime(latestEventMillis - pipelineStatusSummary.createdAt)
                    pipelineStatusSummary.copy(totalTime = elapsed, status = terminalStatus)
                case None =>
                    val nowInMillis = new Timestamp(new Date().getTime).getTime
                    val (elapsed, timedout) = ElapsedTimeUtil.getElapsedTime(nowInMillis - pipelineStatusSummary.createdAt)
                    val totalTime = if (timedout) "timed out" else elapsed
                    if (timedout) pipelineStatusSummary.copy(totalTime = totalTime, status = "error")
                    else pipelineStatusSummary.copy(totalTime = totalTime)
            }
        } else pipelineStatusSummary

    private def deriveStatusFromEvents(pipelineToken: String, db: NoSQLDbUtility = NoSQLDbUtil): Option[(String, Long)] = {
        if (pipelineToken == null || pipelineToken.isEmpty)
            return None

        val tableList = db.queryJSONItemsByKey(DatrisEnvironment.current.pipelineStatusTableName, "pipeline_token", pipelineToken)
        if (tableList == null || tableList.isEmpty)
            return None

        val gson = new Gson
        val events = tableList.map(gson.fromJson(_, classOf[PipelineStatusTable]))
        val parsed = events.map(_.json)

        val hasEnd = parsed.exists(e =>
            e.processName != null && e.processName.compareToIgnoreCase("JobRunner") == 0 &&
                e.state != null && e.state.compareToIgnoreCase("end") == 0
        )
        val hasError = parsed.exists(e => e.code != null && e.code.compareToIgnoreCase("error") == 0)
        val hasWarning = parsed.exists(e => e.code != null && e.code.compareToIgnoreCase("warning") == 0)

        val latestEventMillis = events.map(_.created_at).max

        if (hasError)
            Some(("error", latestEventMillis))
        else if (hasEnd && hasWarning)
            Some(("warning", latestEventMillis))
        else if (hasEnd)
            Some(("success", latestEventMillis))
        else
            None
    }

    def getPipelineStatus(pipelineToken: String): java.util.List[PipelineStatus] = {
        val tableList = NoSQLDbUtil.queryJSONItemsByKey(DatrisEnvironment.current.pipelineStatusTableName, "pipeline_token", pipelineToken)
        val gson = new Gson
        tableList.map(json => {
            gson.fromJson(json, classOf[PipelineStatusTable])
        }).sortWith(_.created_at.longValue() < _.created_at.longValue()).map(_.json).asJava
    }

    // Query every status row whose publisher token matches — used to watch all jobs
    // a single tap run submitted (document taps fan out to many pipelineTokens but share
    // one publisherToken). Prefers the top-level indexed `publisher_token` field that
    // StatusUtil.writeToNoSQLDb populates alongside `pipeline_token`. Falls back to the
    // legacy nested `json.publisherToken` path so rows written before the top-level field
    // existed remain readable — no migration step required, mixed-vintage rows just work.
    def getPipelineStatusByPublisher(publisherToken: String): java.util.List[PipelineStatus] = {
        val tableName = DatrisEnvironment.current.pipelineStatusTableName
        val gson = new Gson

        val primary = NoSQLDbUtil.queryJSONItemsByKey(tableName, "publisher_token", publisherToken)
        val rows = {
            if (primary.nonEmpty) primary
            else NoSQLDbUtil.queryJSONItemsByKey(tableName, "json.publisherToken", publisherToken)
        }

        rows.map(json => {
            gson.fromJson(json, classOf[PipelineStatusTable])
        }).sortWith(_.created_at.longValue() < _.created_at.longValue()).map(_.json).asJava
    }

    // ---- Rollup: per-token classification + aggregate response. Used by callers
    // (the MCP `get_pipeline_status` tool, primarily) that want a single boolean to
    // poll on instead of having to replay the begin/info/end/error rules themselves.

    private[util] def classifyJob(events: List[PipelineStatus]): PipelineJobRollup = {
        val sorted = events.sortBy(_.epoch)
        val first = sorted.head
        val last = sorted.last

        val errorEvent = sorted.find(e => e.code != null && e.code.compareToIgnoreCase("error") == 0)
        val hasJobRunnerEnd = sorted.exists(e =>
            e.processName != null && e.processName.compareToIgnoreCase("JobRunner") == 0 &&
                e.state != null && e.state.compareToIgnoreCase("end") == 0 &&
                e.code != null && e.code.compareToIgnoreCase("info") == 0
        )
        val hasWarning = sorted.exists(e => e.code != null && e.code.compareToIgnoreCase("warning") == 0)

        val nowMillis = new Timestamp(new Date().getTime).getTime
        val (elapsedStr, timedOut) = ElapsedTimeUtil.getElapsedTime(nowMillis - first.epoch)

        // The AI fix-suggestion event (written after the error event) carries a
        // one-line headline agents/UI can show without replaying the stream.
        val aiSummary = sorted.reverse.find(_.aiSummary != null).map(_.aiSummary).orNull

        // The scratch-destination result (written by ScratchLoader after the
        // object landed) is copied onto the rollup so the caller reads the
        // pointer and first page of rows off the status it already polls.
        // Absent on every non-scratch job — the fields stay null/omitted.
        val scratch = sorted.reverse.find(_.scratchResult != null).map(_.scratchResult)

        val (status, lastErr) =
            if (errorEvent.isDefined)
                ("error", PipelineJobError(errorEvent.get.processName, errorEvent.get.description, aiSummary))
            else if (hasJobRunnerEnd && hasWarning)
                ("warning", null)
            else if (hasJobRunnerEnd)
                ("success", null)
            else if (timedOut)
                ("timed_out", null)
            else
                ("processing", null)

        // For terminal states, elapsed = last - first; for processing, elapsed = now - first
        val finalElapsed = status match {
            case "success" | "warning" | "error" =>
                ElapsedTimeUtil.getElapsedTime(last.epoch - first.epoch)._1
            case _ => elapsedStr
        }

        PipelineJobRollup(
            pipelineToken = first.pipelineToken,
            pipeline = first.pipeline,
            filename = first.filename,
            status = status,
            startedAt = first.dateTime,
            lastEventAt = last.dateTime,
            elapsed = finalElapsed,
            lastError = lastErr,
            resultUri = scratch.map(_.resultUri).orNull,
            resultRowCount = scratch.map(r => java.lang.Long.valueOf(r.resultRowCount)).orNull,
            resultExpiresAt = scratch.map(_.resultExpiresAt).orNull,
            resultPreview = scratch.map(_.resultPreview).orNull,
            resultTruncated = scratch.map(r => java.lang.Boolean.valueOf(r.resultTruncated)).orNull
        )
    }

    private def buildRollup(events: java.util.List[PipelineStatus]): PipelineStatusResponse = {
        val scalaEvents = events.asScala.toList

        val jobs: List[PipelineJobRollup] =
            if (scalaEvents.isEmpty) Nil
            else scalaEvents
                .filter(_.pipelineToken != null)
                .groupBy(_.pipelineToken)
                .toList
                .map { case (_, rows) => classifyJob(rows) }
                .sortBy(_.startedAt)

        PipelineStatusResponse(rollup = rollupOf(jobs), events = events)
    }

    /** The aggregate rollup of `jobs` (each already classified): all done
      * when every job is terminal; status error, warning, success or
      * processing as the jobs decide; no jobs reads not done, processing. */
    def rollupOf(jobs: List[PipelineJobRollup]): PipelineStatusRollup = {
        val terminalStates = Set("success", "warning", "error", "timed_out")
        val allDone = jobs.nonEmpty && jobs.forall(j => terminalStates.contains(j.status))

        val aggStatus =
            if (jobs.isEmpty) "processing"
            else if (jobs.exists(j => j.status == "error" || j.status == "timed_out")) "error"
            else if (jobs.exists(_.status == "warning")) "warning"
            else if (jobs.forall(_.status == "success")) "success"
            else "processing"

        PipelineStatusRollup(allDone = allDone, status = aggStatus, jobs = jobs.asJava)
    }

    def getPipelineStatusByPublisherWithRollup(publisherToken: String): PipelineStatusResponse =
        buildRollup(getPipelineStatusByPublisher(publisherToken))

    def getPipelineStatusWithRollup(pipelineToken: String): PipelineStatusResponse =
        buildRollup(getPipelineStatus(pipelineToken))
}
