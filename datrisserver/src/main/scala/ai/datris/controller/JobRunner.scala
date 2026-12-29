package ai.datris.controller

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.common.base.Throwables
import com.google.gson.Gson
import ai.datris.model.{DatrisEnvironment, DatrisException, TenantContext, Data, StagedFormat, StagedPayload}
import ai.datris.model.{CANCELLED, JobContext, RunLineage, RunLineageInput, RunLineageOutput}
import ai.datris.util._
import org.slf4j.{Logger, LoggerFactory}

import java.util.concurrent.{Executors, ThreadFactory}
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.{Duration, DurationInt}

object JobRunner {
    // Dedicated thread pool for blocking I/O destination loaders.
    // Sized to handle concurrent jobs each fanning out to multiple destinations.
    // Daemon threads ensure the pool does not prevent JVM shutdown.
    private val destinationEC: ExecutionContext = {
        val tf: ThreadFactory = (r: Runnable) => {
            val t = new Thread(r)
            t.setDaemon(true)
            t
        }
        ExecutionContext.fromExecutorService(Executors.newFixedThreadPool(20, tf))
    }

    private val destinationTimeoutMinutes: Int = 10

    /** What a job does beyond loading its destinations. A scratch rehearsal
      * (PipelineMetadata.rehearsal) does none of it: its outcome belongs to
      * the incident that ran it, not to the pipeline. */
    case class SideEffects(fixSuggestion: Boolean, openIncident: Boolean, recordLineage: Boolean, storeCodeGenScripts: Boolean)

    private[controller] def sideEffectsFor(metadata: ai.datris.model.PipelineMetadata): SideEffects = {
        val real = metadata == null || !metadata.rehearsal
        SideEffects(fixSuggestion = real, openIncident = real, recordLineage = real, storeCodeGenScripts = real)
    }

    /** Wait for every destination loader (a failure or `timeout` throws),
      * then, back under `processName`, store the columns this run's
      * transformation added that no SQL table left out
      * ([[TransformedColumns.storeAfterLoad]]; never for a rehearsal:
      * `storeColumns` false). Nothing is stored when the wait throws. */
    private[controller] def awaitDestinations(
        loaders: List[Future[Unit]],
        timeout: Duration,
        ctx: JobContext,
        storeColumns: Boolean,
        statusUtil: StatusUtil,
        processName: String
    )(implicit ec: ExecutionContext): Unit = {
        Await.result(Future.sequence(loaders), timeout)
        statusUtil.overrideProcessName(processName)
        if (storeColumns) TransformedColumns.storeAfterLoad(ctx)
    }

    /** The destination-facing text for a loader failure: the exception's own
      * message, falling back to its class name. Never a stack trace — this is
      * what lands in `rollup.jobs[].lastError.description`, the field agents
      * already read to decide what to retry. The stack stays on the event stream. */
    /** "dq-script" | "transformation-script" | "loader" | "other" for a failed
      * job, read from the exception cause chain's classes and stack-frame
      * class names — code identity only, never a message or a row value. A
      * destination loader that recorded its own failure is "loader". */
    private[controller] def failingStage(e: Throwable, loaderFailure: Option[Throwable]): String = {
        if (loaderFailure.isDefined) return "loader"
        val seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap[Throwable, java.lang.Boolean]())
        val frames = scala.collection.mutable.ListBuffer[String]()
        var current = e
        while (current != null && seen.add(current)) {
            frames += current.getClass.getName
            Option(current.getStackTrace).foreach(_.foreach(f => frames += f.getClassName))
            current = current.getCause
        }
        def has(cls: String): Boolean = frames.exists(f => f == cls || f.startsWith(cls + "$"))
        // Transformation first: it shares helpers with CodeGenRuleEvaluator
        // (staging, model call), never the other way round.
        if (has("ai.datris.util.CodeGenTransformationEvaluator")) "transformation-script"
        else if (has("ai.datris.util.CodeGenRuleEvaluator")) "dq-script"
        else if (frames.exists(f => f.startsWith("ai.datris.util.") && (f.endsWith("Loader") || f.contains("Loader$")))) "loader"
        else "other"
    }

    private[controller] def loaderErrorMessage(t: Throwable): String =
        Option(t.getMessage).map(_.trim).filter(_.nonEmpty).getOrElse(t.getClass.getName)

    /** Terminal status events for a failed job. Returns the short, destination-
      * facing message the incident trigger and the thrown exception carry.
      *
      * The event's `description` is "Process completed, error: " + plain words
      * (the message chain from `ErrorText.messageChain`, never a stack trace);
      * the full stack trace goes in the event's `detail` for the detail view.
      *
      * When a loader already recorded its own error event (`loaderFailure`),
      * JobRunner must NOT write a second one: the rollup classifier takes the
      * first error event it finds, and a "JobRunner failed" error event would
      * hide which destination died. JobRunner instead closes the stream with an
      * info-level end event reading "<Loader> failed: <message>". Failures
      * raised on the job thread itself (validator, preprocessor, DQ,
      * transformation) keep today's error event. */
    private[controller] def reportFailure(
        statusUtil: StatusUtil,
        loaderFailure: Option[(String, Throwable)],
        e: Throwable
    ): String = {
        val stack = Throwables.getStackTraceAsString(e)
        loaderFailure match {
            case Some((loaderName, t)) =>
                val message = loaderName + " failed: " + loaderErrorMessage(t)
                // The shared processName still names whichever loader last
                // overrode it; the terminal event is JobRunner's, so say so.
                statusUtil.overrideProcessName("JobRunner")
                statusUtil.info("end", "Process completed, error: " + message, stack)
                message
            case None =>
                val message = ErrorText.messageChain(e)
                statusUtil.error("end", "Process completed, error: " + message, stack)
                message
        }
    }

    /** The run-lineage outputs for `loaders`: per destination kind, SUCCESS,
      * ERROR (with the failure's message, at most 500 characters) or UNKNOWN
      * for a loader still running. */
    private[controller] def lineageOutputs(
        config: ai.datris.model.PipelineConfig,
        loaders: List[(String, Future[Unit])],
        recordCount: Int
    ): java.util.ArrayList[RunLineageOutput] = {
        val datasets = LineageService.datasets(config).map(d => d.kind -> d).toMap
        val outputs = new java.util.ArrayList[RunLineageOutput]()
        loaders.foreach { case (kind, f) =>
            val ds = datasets.get(kind)
            val (st, err) = f.value match {
                case Some(scala.util.Success(_)) => ("SUCCESS", null)
                case Some(scala.util.Failure(t)) => ("ERROR", Option(t.getMessage).getOrElse(t.getClass.getName).take(500))
                case None => ("UNKNOWN", null)
            }
            val coords =
                if (ds.isDefined) ds.get.name.stripPrefix(kind + ":")
                else if (kind == "rest" && config.destination.restEndpoint != null) config.destination.restEndpoint.endpoint
                else null
            outputs.add(RunLineageOutput(
                kind = kind,
                coords = coords,
                datasetId = ds.map(_.id).orNull,
                status = st,
                recordCount = if (st == "SUCCESS") recordCount else 0,
                error = err
            ))
        }
        outputs
    }

    /** The object-store loader's entry for run lineage when JobRunner's
      * pre-flight refused the rows before any loader started: a failed
      * future carrying the text a loader failure carries (runLoader). */
    private[controller] def refusedObjectStore(e: Throwable): (String, Future[Unit]) =
        "objectstore" -> Future.failed(new RuntimeException("SparkObjectStoreLoader failed: " + e.getClass.getName + ": " + e.getMessage, e))

    /** Derive a per-job record count and data type from the staged payload.
     *  Delimited → row count, "record". Unstructured (rawBytes) → 1, "document".
     *  JSON → record count (array elements, or 1 for a single object), "record".
     *  XML/text → 1, "record". Same numbers the in-memory shape produced. */
    private[controller] def deriveCountAndType(data: Data): (Int, String) = {
        if (data == null) return (0, null)
        val staged = if (data.staged == null) StagedPayload.empty else data.staged
        staged.format match {
            case StagedFormat.Delimited(_) if staged.rowCount > 0 => return (staged.rowCount.toInt, "record")
            case _ => ()
        }
        if (data.rawBytes != null) return (1, "document")
        staged.format match {
            // An empty JSON array stages as a 0-byte NDJSON file but is still a
            // (0, "record") payload, as it was when rawData held "[]".
            case StagedFormat.NdJson if staged.bytes > 0 || staged.arraySource => (staged.rowCount.toInt, "record")
            case StagedFormat.Xml | StagedFormat.Text if staged.bytes > 0 => (staged.rowCount.toInt, "record")
            case _ => (0, null)
        }
    }
}

class JobRunner(jobContext: JobContext) extends Runnable {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    def run(): Unit = {
        // Set tenant context for this background thread
        if (jobContext.tenantEnvironment != null) {
            TenantContext.set(jobContext.tenantEnvironment)
        }
        try {
            StagingArea.withToken(jobContext.pipelineToken)(runInternal())
        } finally {
            // The run's staged files are dropped only here, once every stage
            // and loader is done — never mid-run.
            StagingArea.delete(jobContext.pipelineToken)
            TenantContext.clear()
        }
    }

    private def runInternal(): Unit = {
        val config = jobContext.config
        val statusUtil = jobContext.statusUtil
        val tenantEnv = jobContext.tenantEnvironment

        statusUtil.overrideProcessName(this.getClass.getSimpleName)
        val startedAtMs = System.currentTimeMillis()

        // Stamp the per-job record count and data type onto the status summary so
        // ops dashboards can sum items across pipeline jobs (and not have to
        // back-derive from tap logs, which omits direct uploads).
        val (recordCount, dataType) = JobRunner.deriveCountAndType(jobContext.data)
        statusUtil.setRecordCount(recordCount)
        statusUtil.setDataType(dataType)

        // Loader futures by lineage kind, captured so the error path can still
        // report which destinations finished before the failure.
        var loaderFutures: List[(String, Future[Unit])] = Nil

        // First destination loader to fail, captured on the pool thread so the
        // outer catch (job thread) can name it. Future completion establishes
        // the happens-before; the AtomicReference keeps the first-wins rule
        // honest when two destinations fail in the same run.
        val loaderFailure = new AtomicReference[(String, Throwable)](null)
        val effects = JobRunner.sideEffectsFor(jobContext.metadata)

        try {
            statusUtil.info("begin", "Process started")

            // Preprocessor?
            val jobContextPreprocessed = {
                if (RestEndpointRunner.preprocessorRuns(config))
                    new RestEndpointRunner(jobContext, config.preprocessor).process()
                else
                    jobContext
            }

            // Field protection: source fields with `protect` are rewritten
            // (hmac / mask / redact / drop) before any DataQuality or
            // transformation stage, so no AI sampler, row function or loader
            // ever sees the original value. Purges the raw copies once the
            // protected one exists. No-op (same context) without `protect`.
            val jobContextProtected =
                FieldProtection.apply(jobContextPreprocessed, rawStaged = if (jobContext.data != null) jobContext.data.staged else null)

            // Data quality, then transformations. A rehearsal may generate
            // CodeGen scripts but never stores them.
            val jobContextTransform = PipelineScripts.withRehearsal(!effects.storeCodeGenScripts) {
                if (config.dataQuality != null)
                    new DataQuality(jobContextProtected).process()

                if (config.transformation != null)
                    new Transformation(jobContextProtected).process()
                else
                    jobContextProtected
            }

            // Provenance stamp (opt-in per pipeline): constant per-run fields
            // appended once, after transformation, so every destination loader
            // below sees the same data. No-op when provenance.stamp is off.
            val jobContextStamped = ProvenanceStamper.stamp(jobContextTransform)

            // Rows the object store cannot load (a missing Iceberg merge key or
            // partition column) end the run here, before any destination loader
            // starts, so no destination of this pipeline is touched. The same
            // check the object-store loader makes on the same context; its own
            // call stays as a second line. Reported as that loader's failure,
            // as when the loader refused: one error event under its name, then
            // JobRunner's end event (reportFailure).
            if (config.destination.objectStore != null)
                try SparkObjectStoreLoader.refuseBeforeLoaders(jobContextStamped)
                catch {
                    case e: DatrisException =>
                        val loaderName = "SparkObjectStoreLoader"
                        loaderFailure.compareAndSet(null, (loaderName, e))
                        // Run lineage records the object store as failed, as
                        // when the loader itself refused.
                        loaderFutures = List(JobRunner.refusedObjectStore(e))
                        try statusUtil.errorAs(loaderName, "end", loaderName + " failed: " + JobRunner.loaderErrorMessage(e))
                        catch { case se: Exception => logger.warn("could not record " + loaderName + " failure event: " + se.getMessage) }
                        throw e
                }

            // Run all destinations in parallel on the dedicated thread pool
            implicit val ec: ExecutionContext = JobRunner.destinationEC

            // Wrap each destination loader to propagate tenant context to the thread pool
            def withTenant[T](f: => T): T = {
                if (tenantEnv != null) TenantContext.set(tenantEnv)
                try { StagingArea.withToken(jobContext.pipelineToken)(f) }
                finally { TenantContext.clear() }
            }

            // Wrap a loader's `process()` body for scheduling on destinationEC. Two
            // jobs in one:
            //  1. Set/clear tenant context on the pool thread (was withTenant).
            //  2. Translate ANY Throwable — including fatal LinkageError /
            //     IllegalAccessError / OutOfMemoryError — into a RuntimeException
            //     so Scala's Future captures it. Without this, fatal errors leave
            //     the Future's Promise uncompleted, the executing thread dies, and
            //     Await.result below blocks for the full destinationTimeoutMinutes
            //     before throwing TimeoutException — the user sees PROCESSING for
            //     ~10 minutes after a failure that should have ended the job
            //     instantly. JobRunner is the right boundary for that translation:
            //     the JVM is still healthy enough to log + fail this job; we don't
            //     need to take down the whole server for one bad pipeline.
            //  3. Record the failure under the LOADER's name before rethrowing, so
            //     `rollup.jobs[].lastError` names the destination that died and
            //     carries its own message rather than JobRunner + a stack trace.
            //     Every failing loader writes its own event; the outer catch
            //     below then stays quiet (see JobRunner.reportFailure).
            def runLoader(loaderName: String)(body: => Unit): Future[Unit] = Future {
                try { withTenant(body) }
                catch {
                    case t: Throwable =>
                        loaderFailure.compareAndSet(null, (loaderName, t))
                        try withTenant(statusUtil.errorAs(loaderName, "end", loaderName + " failed: " + JobRunner.loaderErrorMessage(t)))
                        catch { case se: Exception => logger.warn("could not record " + loaderName + " failure event: " + se.getMessage) }
                        throw new RuntimeException(loaderName + " failed: " + t.getClass.getName + ": " + t.getMessage, t)
                }
            }

            // Each entry is tagged with its lineage dataset kind (the same
            // kinds LineageService.datasets derives) so the run-lineage doc
            // written below can report per-destination outcomes.
            val destinationFutures: List[(String, Future[Unit])] = List(
                if (config.destination.objectStore != null)
                    Some("objectstore" -> runLoader("SparkObjectStoreLoader")(new SparkObjectStoreLoader(jobContextStamped).process()))
                else None,
                if (config.destination.database != null && config.destination.database.usePostgres)
                    Some("postgres" -> runLoader("PostgresLoader")(new PostgresLoader(jobContextStamped).process()))
                else None,
                if (config.destination.database != null && config.destination.database.useMongoDB)
                    Some("mongodb" -> runLoader("MongoDBLoader")(new MongoDBLoader(jobContextStamped).process()))
                else None,
                if (config.destination.database != null && config.destination.database.useSnowflake)
                    Some("snowflake" -> runLoader("SnowflakeLoader")(new SnowflakeLoader(jobContextStamped).process()))
                else None,
                if (config.destination.database != null && config.destination.database.useDatabricks)
                    Some("databricks" -> runLoader("DatabricksLoader")(new DatabricksLoader(jobContextStamped).process()))
                else None,
                if (config.destination.database != null && config.destination.database.useSqlServer)
                    Some("sqlserver" -> runLoader("SqlServerLoader")(new SqlServerLoader(jobContextStamped).process()))
                else None,
                if (config.destination.restEndpoint != null)
                    Some("rest" -> runLoader("RestEndpointRunner")(new RestEndpointRunner(
                        jobContextStamped,
                        config.destination.restEndpoint,
                        destination = true
                    ).process()))
                else None,
                if (config.destination.kafka != null)
                    Some("kafka" -> runLoader("KafkaLoader")(new KafkaLoader(jobContextStamped).process()))
                else None,
                if (config.destination.activeMQ != null)
                    Some("activemq" -> runLoader("ActiveMQLoader")(new ActiveMQLoader(jobContextStamped).process()))
                else None,
                if (config.destination.qdrant != null)
                    Some("qdrant" -> runLoader("QdrantLoader")(new QdrantLoader(jobContextStamped).process()))
                else None,
                if (config.destination.weaviate != null)
                    Some("weaviate" -> runLoader("WeaviateLoader")(new WeaviateLoader(jobContextStamped).process()))
                else None,
                if (config.destination.pgvector != null)
                    Some("pgvector" -> runLoader("PGVectorLoader")(new PGVectorLoader(jobContextStamped).process()))
                else None,
                if (config.destination.milvus != null)
                    Some("milvus" -> runLoader("MilvusLoader")(new MilvusLoader(jobContextStamped).process()))
                else None,
                if (config.destination.chroma != null)
                    Some("chroma" -> runLoader("ChromaLoader")(new ChromaLoader(jobContextStamped).process()))
                else None,
                if (config.destination.graph != null)
                    Some("neo4j" -> runLoader("Neo4jLoader")(new Neo4jLoader(jobContextStamped).process()))
                else None,
                // Scratch has no lineage dataset (LineageService.datasets leaves
                // it out on purpose), so recordRunLineage writes this output with
                // datasetId = null — a run record, never a catalogued dataset.
                if (config.destination.scratch != null)
                    Some("scratch" -> runLoader("ScratchLoader")(new ScratchLoader(jobContextStamped).process()))
                else None
            ).flatten
            loaderFutures = destinationFutures

            // Columns this run's transformation added, on a pipeline with a SQL
            // table, are stored once every destination loaded, less any a SQL
            // table left out; never in a rehearsal, never failing the run.
            JobRunner.awaitDestinations(
                destinationFutures.map(_._2),
                Duration(JobRunner.destinationTimeoutMinutes, "minutes"),
                jobContextStamped,
                effects.storeCodeGenScripts,
                statusUtil,
                this.getClass.getSimpleName
            )
            statusUtil.info("end", "Process completed")
            if (effects.recordLineage) recordRunLineage(startedAtMs, recordCount, dataType, loaderFutures, "SUCCESS", null)
        } catch {
            // Catch Throwable (not Exception) for defense in depth. The runLoader
            // wrapper above already translates fatal errors into RuntimeException
            // at the Future site, but anything raised on this thread directly
            // (validator, preprocessor, transform) could still be a fatal Error.
            // VirtualMachineError (OOM, StackOverflow) gets logged + reported here
            // but the JVM may still be unhealthy — that's a separate concern.
            case e: Throwable =>
                // Full stack for the AI fix suggestion; the message chain (or
                // the destination-facing message when a loader failed) for the
                // incident trigger and the thrown exception, so every downstream reader starts
                // from the same identity the rollup shows.
                val stackTrace = Throwables.getStackTraceAsString(e)
                // The status carries the message chain; the full trace is
                // logged here once, under the run token.
                logger.error(jobContext.pipelineToken + ": pipeline failed", e)
                val errorMessage = JobRunner.reportFailure(statusUtil, Option(loaderFailure.get), e)
                if (effects.recordLineage) recordRunLineage(
                    startedAtMs,
                    recordCount,
                    dataType,
                    loaderFutures,
                    if (jobContext.state == CANCELLED || e.isInstanceOf[InterruptedException]) "CANCELLED" else "ERROR",
                    Option(e.getMessage).getOrElse(e.getClass.getName)
                )
                val fix = if (effects.fixSuggestion) FixSuggestionUtil.suggest("pipeline", new Gson().toJson(jobContext.config), stackTrace) else null
                if (fix != null) {
                    logger.info("AI Fix Suggestion: " + fix.summary)
                    statusUtil.suggestion(fix)
                }
                // Recovery agent: a pipeline job ended in error — open an
                // incident (no-op unless enabled; one per resource; cooldowns
                // and the recovered-rule apply inside).
                if (effects.openIncident)
                    try {
                        val trigger = new com.google.gson.JsonObject()
                        trigger.addProperty("pipelineToken", jobContext.pipelineToken)
                        trigger.addProperty("error", errorMessage.take(500))
                        // Class names only: what the recovery model still sees
                        // when DATRIS_AI_SAMPLE_VALUES=false withholds the text.
                        trigger.addProperty("errorClass", ErrorText.classChain(e))
                        // Which stage failed, from exception classes and code frames
                        // only (never message text or row values): the recovery
                        // runner regenerates scripts only for the script stages.
                        trigger.addProperty("failingStage", JobRunner.failingStage(e, Option(loaderFailure.get).map(_._2)))
                        if (fix != null) trigger.addProperty("aiSummary", fix.summary)
                        ai.datris.incident.IncidentRunner.open(ai.datris.incident.Incident.KindPipelineFailure, "pipeline", jobContext.config.name, trigger)
                    } catch {
                        case ie: Exception => logger.debug("incident open skipped: " + ie.getMessage)
                    }
                throw new DatrisException("Pipeline error: " + errorMessage)
        }
    }

    /** Write the run-lineage doc (what this run read and wrote). Per-destination
      * status comes from each loader future's completed value; a loader still
      * running when the job failed reports UNKNOWN rather than a guess. Must
      * never fail or delay the job — same guarantee as the provenance stamper. */
    private def recordRunLineage(
        startedAtMs: Long,
        recordCount: Int,
        dataType: String,
        loaders: List[(String, Future[Unit])],
        status: String,
        error: String
    ): Unit = {
        try {
            val config = jobContext.config
            val md = jobContext.metadata
            val outputs = JobRunner.lineageOutputs(config, loaders, recordCount)
            val input =
                if (md != null && md.tapName != null)
                    RunLineageInput("tap", md.tapName, md.tapRunTime, md.tapScriptSha, md.tapSource, md.dataFileName)
                else
                    RunLineageInput("upload", filename = if (md != null) md.dataFileName else null)
            val now = System.currentTimeMillis()
            RunLineageIO.write(RunLineage(
                runId = jobContext.pipelineToken,
                pipeline = config.name,
                configVersion = if (config.version > 0) config.version else 1,
                input = input,
                outputs = outputs,
                recordCount = recordCount,
                dataType = dataType,
                startedAt = java.time.Instant.ofEpochMilli(startedAtMs).toString,
                completedAt = java.time.Instant.ofEpochMilli(now).toString,
                durationMs = now - startedAtMs,
                status = status
            ))
        } catch {
            case e: Exception =>
                logger.warn("run-lineage write skipped for " + jobContext.pipelineToken + ": " + e.getMessage)
        }
    }
}
