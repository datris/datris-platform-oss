package ai.datris.controller

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.common.base.Throwables
import com.google.gson.Gson
import ai.datris.model._
import ai.datris.util._
import ai.datris.model.{INITIALIZED, JobContext}
import ai.datris.util.{DataUtil, PipelineMetadataUtil}
import org.slf4j.{Logger, LoggerFactory}

import java.util.UUID

class FileNotifier private[controller] (
    statusUtil: StatusUtil,
    archiveMetadata: (String, PipelineMetadata) => Unit,
    readConfig: String => PipelineConfig,
    readAllConfigs: () => Seq[PipelineConfig]
) {

    /** Spec seam without a pipeline listing: a missing pipeline is reported
      * with the plain not-configured text. */
    private[controller] def this(statusUtil: StatusUtil, archiveMetadata: (String, PipelineMetadata) => Unit, readConfig: String => PipelineConfig) =
        this(statusUtil, archiveMetadata, readConfig, () => Nil)

    // Defaults are resolved per instance, so production still picks up the
    // tenant's DatrisEnvironment.current set by newFileReceived.
    def this() = this(FileNotifier.defaultStatusUtil, FileNotifier.archiveMetadata, FileNotifier.readConfig, () => FileNotifier.readAll())

    private val logger: Logger = LoggerFactory.getLogger(classOf[FileNotifier])

    def process(bucket: String, key: String): JobContext = process(bucket, key, (_: String, body: () => JobContext) => body())

    /** As above; `admitted(pipeline, body)` runs everything from the
      * archived-metadata write and the config read to the JobContext, once the
      * key has been attributed to `pipeline` (the file-drop lane counts the
      * name in [[ai.datris.util.PipelineIngestGate]] there and lists the job
      * inside it). */
    def process(bucket: String, key: String, admitted: (String, () => JobContext) => JobContext): JobContext = {
        logger.info("Processing queue message, bucket: " + bucket + ", key: " + key)
        statusUtil.setFilename(bucket + "/" + key)
        // Generate a UUID to track the pipeline through the pipeline
        val pipelineToken = UUID.randomUUID().toString
        // StatusUtil resolves the pipeline name of a key without ".pipeline." in it
        // from the archived-metadata row, so no status event may be written before
        // that row exists; otherwise the status write throws and masks the real error.
        var metadataArchived = false

        try {
            statusUtil.setPipelineToken(pipelineToken)

            val metadata = new PipelineMetadataUtil(statusUtil).read(bucket, key)
            statusUtil.setFilename(metadata)
            statusUtil.setPublisherToken(metadata.publisherToken)

            admitted(
                metadata.pipeline,
                () => {
                    // Save the metadata in NoSQL
                    archiveMetadata(pipelineToken, metadata)
                    metadataArchived = true

                    statusUtil.info("begin", "Data received, bucket: " + bucket + ", key: " + key)

                    val config = readConfig(metadata.pipeline)
                    if (config == null)
                        throw new DatrisException(FileNotifier.notStoredText(metadata.pipeline, readAllConfigs))

                    // Read the data (includes schema evolution). Staged under the run
                    // token so JobRunner.run()'s finally removes the files with the run.
                    val (data, resolvedConfig) = StagingArea.withToken(pipelineToken)(DataUtil.read(bucket, key, config, metadata, statusUtil))
                    statusUtil.info("processing", "Total file size: " + data.size.toString)

                    statusUtil.info("end", "Process completed successfully")

                    JobContext(pipelineToken, metadata, data, resolvedConfig, null, INITIALIZED, null, statusUtil, DatrisEnvironment.current)
                }
            )
        } catch {
            case e: Exception =>
                // No JobContext exists yet, so no JobRunner finally will reclaim
                // whatever DataUtil.read staged before the failure.
                StagingArea.delete(pipelineToken)
                if (metadataArchived) {
                    // Plain words on the status; the full trace in the event's
                    // detail and in the log under the run token (the queue
                    // dispatcher logs bucket/key only, the Kafka path nothing).
                    logger.error(pipelineToken + ": ingest failed before the job started", e)
                    try statusUtil.error("end", "Process completed, error: " + ErrorText.messageChain(e), Throwables.getStackTraceAsString(e))
                    catch {
                        case inner: Exception =>
                            logger.warn("FileNotifier: could not write status event: " + inner.getMessage)
                    }
                } else {
                    // dispatch logs the full stack with bucket/key; keep this to one line.
                    logger.error(
                        "FileNotifier: cannot attribute bucket=" + bucket + " key=" + key +
                            " to a pipeline, no status event written: " + e.getMessage
                    )
                }
                throw e
        }
    }
}

object FileNotifier {
    private[controller] def defaultStatusUtil: StatusUtil =
        new StatusUtil().init(DatrisEnvironment.current.pipelineStatusTableName, classOf[FileNotifier].getSimpleName)

    private[controller] def archiveMetadata(pipelineToken: String, metadata: PipelineMetadata): Unit = {
        val jsonMetadata = new Gson().toJson(metadata)
        NoSQLDbUtil.setItemNameValue(DatrisEnvironment.current.archivedMetadataTableName, "pipeline_token", pipelineToken, "metadata", jsonMetadata)
    }

    private[controller] def readConfig(pipeline: String): PipelineConfig =
        PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, pipeline)

    private[controller] def readAll(): Seq[PipelineConfig] =
        PipelineConfigIO.readAll(DatrisEnvironment.current.pipelineTableName)

    /** The error of a file dropped under a pipeline name that is not stored.
      * A file drop is not followed to a renamed pipeline (the object stays in
      * the raw bucket, unloaded). When no pipeline carries the name and
      * exactly one pipeline lists it as an earlier name
      * (`PipelineAliases.ownerOf`), the text says the name now belongs to
      * that pipeline (not that a rename happened during the drop: there is
      * no evidence of when, and no caller to check visibility for);
      * otherwise, or when the listing cannot be read, the plain
      * not-configured text. */
    private[controller] def notStoredText(pipeline: String, readAllConfigs: () => Seq[PipelineConfig]): String = {
        val renamedTo =
            try Option(PipelineAliases.ownerOf(pipeline, Option(readAllConfigs()).getOrElse(Nil))).map(_.name).filter(n => n != null && n != pipeline)
            catch { case _: Exception => None }
        renamedTo match {
            case Some(q) =>
                "Pipeline " + pipeline + " is not configured: the name " + pipeline + " now belongs to pipeline " + q + "; nothing was loaded. Use " + q + "."
            case None => "Pipeline: " + pipeline + " is not configured in the NoSQL database"
        }
    }
}
