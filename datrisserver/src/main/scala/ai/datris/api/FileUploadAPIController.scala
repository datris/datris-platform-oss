package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.common.base.Throwables
import ai.datris.auth.{CapabilityCheck, CapabilityDeniedException, CapabilityScopes}
import ai.datris.model.{DatrisEnvironment, DatrisException, GlobalJobContext, JobContext, PipelineConfig}
import jakarta.servlet.http.HttpServletRequest
import ai.datris.util.{AIProfileUtil, AISchemaUtil, AiSampleValues, PipelineConfigIO, PipelineIngestGate, StagingArea, StatusUtil}
import com.google.gson.{GsonBuilder, JsonParser}
import ai.datris.controller.{PipelineNotStoredException, StreamNotifier}
import ai.datris.util.APIKeyValidator
import org.slf4j.{Logger, LoggerFactory}
import org.springframework.http.{HttpStatus, MediaType, ResponseEntity}
import org.springframework.web.bind.annotation._
import org.springframework.web.multipart.MultipartFile

import java.io.BufferedInputStream
import java.nio.file.Files
import java.util.UUID

object FileUploadAPIController {

    /** The answer of an upload whose pipeline was not stored any more when
      * its file was handed to the pipeline (renamed or deleted after the
      * route's own check; plans/stories/pipeline-rename-during-tap-run.md,
      * D4). An upload is never followed to the new name: when `pipeline` was
      * renamed to a single live pipeline ([[ai.datris.util.PipelineAliases.ownerOf]]
      * over `all`), 409 naming it; otherwise exactly the route's
      * not-registered answer. Pure. */
    private[api] def notStoredAnswer(pipeline: String, all: Seq[PipelineConfig]): ResponseEntity[String] =
        notStoredAnswer(pipeline, all, _ => true)

    /** As above, naming the new pipeline only when `mayName` holds for it
      * (the route: the caller may see it and upload into it,
      * [[uploadRefusal]] None); otherwise the not-registered answer. */
    private[api] def notStoredAnswer(pipeline: String, all: Seq[PipelineConfig], mayName: PipelineConfig => Boolean): ResponseEntity[String] =
        Option(ai.datris.util.PipelineAliases.ownerOf(pipeline, Option(all).getOrElse(Nil)))
            .filter(c => c.name != null && c.name != pipeline && mayName(c))
            .map(_.name) match {
            case Some(q) =>
                PipelineAPIController.renameError(
                    HttpStatus.CONFLICT,
                    "Pipeline " + pipeline + " was renamed to " + q + " while this upload was in progress; nothing was loaded. Send the file to " + q + "."
                )
            case None =>
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](QueryAPIController.errorBody(notRegistered(pipeline)))
        }

    /** The answer of an archive upload whose pipeline stopped being stored
      * after `submitted` of its `total` entries were handed to it: the
      * not-configured text and how many entries already went in, so the
      * archive is not sent again whole. */
    private[api] def notStoredMidArchive(pipeline: String, submitted: Int, total: Int): String =
        "Pipeline: " + pipeline + " is not configured in the NoSQL database; " + submitted + " of " + total +
            " file(s) were already submitted before it was renamed or deleted, and the rest were not."

    /** Store reads, the notifier and the error status write of the upload
      * route: production by default; a spec seam. */
    private[api] case class UploadIO(
        readConfig: String => PipelineConfig,
        readAll: () => Seq[PipelineConfig],
        notifier: () => StreamNotifier,
        errorStatus: (String, String) => Unit
    )

    private[api] val ProductionIO: UploadIO = UploadIO(
        n => PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, n),
        () => PipelineConfigIO.readAll(DatrisEnvironment.current.pipelineTableName),
        () => new StreamNotifier(),
        (pipeline, message) => {
            val statusUtil = new StatusUtil().init(DatrisEnvironment.current.pipelineStatusTableName, classOf[FileUploadAPIController].getSimpleName)
            statusUtil.setFilename(pipeline)
            statusUtil.error("end", message)
        }
    )

    @volatile private[api] var io: UploadIO = ProductionIO

    /** The route's refusal of a pipeline that is not stored. */
    private[api] def notRegistered(pipeline: String): IllegalArgumentException =
        new IllegalArgumentException("Pipeline '" + pipeline + "' is not registered. Use POST /api/v1/pipeline to register it first.")

    /** The vector containers a pipeline's destination names, each as a
      * `collection=` scope must name it
      * ([[ai.datris.auth.CapabilityScopes.collectionNameOpt]] over the names
      * the loaders use, untrimmed; pgvector's schema as
      * `PGVectorSql.schemaOf` reads it). None for a present destination whose
      * name is null or blank, or otherwise unnameable: no scope covers it. */
    private[api] def collectionsOf(config: PipelineConfig): Seq[Option[String]] = {
        val d = Option(config).flatMap(c => Option(c.destination)).orNull
        if (d == null) Nil
        else
            Seq(
                Option(d.qdrant).map(q => CapabilityScopes.collectionNameOpt("qdrant", q.collectionName, None)),
                Option(d.weaviate).map(w => CapabilityScopes.collectionNameOpt("weaviate", w.className, None)),
                Option(d.milvus).map(m => CapabilityScopes.collectionNameOpt("milvus", m.collectionName, None)),
                Option(d.chroma).map(c => CapabilityScopes.collectionNameOpt("chroma", c.collectionName, None)),
                Option(d.pgvector).map(p => CapabilityScopes.collectionNameOpt("pgvector", p.tableName, Option(p.schemaName)))
            ).flatten
    }

    /** The `document:upload:collection=` check (plans/stories/api-key-inert-scopes.md,
      * Fix 2): in scope when the pipeline has at least one vector container
      * and the key grants every one. Some(403) otherwise, for a key whose
      * applied `document:upload` is held only under `collection=` scopes.
      * Unscoped keys, sessions, legacy keys, a request with no identity and
      * a key with no applied `document:upload` (the gate decided): None. */
    def uploadScopeRefusal(request: HttpServletRequest, config: PipelineConfig): Option[ResponseEntity[String]] =
        try {
            CapabilityCheck.assertCollectionScope(request, "document", "upload", collectionsOf(config))
            None
        } catch {
            case e: CapabilityDeniedException => Some(PipelineAPIController.capabilityDenied(e))
        }

    /** POST /pipeline/upload, after the config load (`config` null = no such
      * pipeline), before any status row or staging. First the pipeline scope
      * (plans/stories/scoped-key-read-routes.md): a restricted session gets
      * [[PipelineAPIController.refusalFor]] on `run` (404 when hidden or
      * missing, 403 when view-only); an API key that holds a `pipeline:run`
      * capability or is limited for pipelines must hold, in scope on the
      * stored pipeline, `pipeline:run` (when it holds any `pipeline:run`
      * capability) and `pipeline:read`
      * ([[ai.datris.auth.CallerVisibility.loadDenial]]), or gets the
      * capability-denied 403 naming the one it lacks. Then, for an existing pipeline, the `collection=` check
      * ([[uploadScopeRefusal]]). Both must pass; when both would refuse the
      * pipeline refusal is the answer. None for everyone else (a key holding
      * no pipeline capability, unscoped keys, unrestricted sessions, no
      * identity). */
    def uploadRefusal(request: HttpServletRequest, name: String, config: PipelineConfig): Option[ResponseEntity[String]] =
        if (CapabilityCheck.isRestrictedSession(request))
            PipelineAPIController.refusalFor(request, name, config, "run").orElse(if (config == null) None else uploadScopeRefusal(request, config))
        else if (config == null) None
        else
            CapabilityCheck
                .resolvedKey(request)
                .filter(ai.datris.auth.CallerVisibility.loadChecked)
                .flatMap { rk =>
                    val ctx = ai.datris.util.CatalogOps.scopeContext(config.catalog, config.createdByKeyLabel)
                    ai.datris.auth.CallerVisibility.loadDenial(rk, ctx).map { action =>
                        try {
                            CapabilityCheck.assertScope(request, "pipeline", action, ctx)
                            PipelineAPIController.capabilityDenied(new CapabilityDeniedException("capability denied"))
                        } catch {
                            case e: CapabilityDeniedException => PipelineAPIController.capabilityDenied(e)
                        }
                    }
                }
                .orElse(uploadScopeRefusal(request, config))
}

@RestController
@RequestMapping(Array("/api/v1"))
class FileUploadAPIController {
    private val logger: Logger = LoggerFactory.getLogger(classOf[FileUploadAPIController])

    @PostMapping(path = Array("/pipeline/upload"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def uploadRawFile(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestPart("file") multipartFile: MultipartFile,
        @RequestParam("pipeline") pipeline: String,
        @RequestParam(required = false) publishertoken: String,
        request: jakarta.servlet.http.HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /pipeline/upload called for pipeline: " + pipeline + ", filename: " + multipartFile
                .getOriginalFilename + ", publishertoken: " + publishertoken)
            APIKeyValidator.validate(apiKey)
            val uio = FileUploadAPIController.io
            val config = uio.readConfig(pipeline)
            // A restricted user uploads only into a pipeline it may run (a
            // hidden or missing one answers the pipeline 404, and no error
            // status row is written for it); a scoped key only into a
            // pipeline in its scope; a key scoped to collections only into
            // pipelines whose vector destinations it names. Before any status
            // row or staging.
            FileUploadAPIController.uploadRefusal(request, pipeline, config).foreach(r => return r)

            // Validate pipeline is registered before processing
            if (config == null)
                throw FileUploadAPIController.notRegistered(pipeline)

            val filename = multipartFile.getOriginalFilename
            val isCsv = config.source.fileAttributes != null && config.source.fileAttributes.csvAttributes != null
            val csvHeader = isCsv && config.source.fileAttributes.csvAttributes.header

            // The part streams into staged files under an upload token
            // (plans/stories/streaming-pipeline-phase5.md, Step 2); each staged
            // file is then fed to its own run, which copies it into the run's
            // own directory (JobRunner's to reclaim). The upload directory goes
            // in the finally, success or failure.
            val uploadToken = "upload-" + UUID.randomUUID().toString
            var submitted = 0
            try
                StagingArea.withToken(uploadToken) {
                    val staged = UploadStager.stage(multipartFile.getInputStream, filename, isCsv, csvHeader)

                    // Counted in on the pipeline from the notifier's config read
                    // until the job is listed, so a rename cannot land in
                    // between (PipelineIngestGate); a rename under way is
                    // waited for (bounded), then the config is read again.
                    def submit(file: StagedUpload): JobContext = PipelineIngestGate.admit(pipeline) {
                        val in = new BufferedInputStream(Files.newInputStream(file.path))
                        val jobContext =
                            try uio.notifier().process(in, file.bytes, file.name, pipeline, publishertoken, null)
                            catch {
                                // The pipeline was renamed or deleted after the
                                // check above (D4): answered below, by name, when
                                // nothing of this upload was handed on yet;
                                // otherwise saying how much already went in.
                                case e: PipelineNotStoredException if submitted == 0 => throw e
                                case _: PipelineNotStoredException =>
                                    throw new DatrisException(FileUploadAPIController.notStoredMidArchive(pipeline, submitted, staged.size))
                            }
                        GlobalJobContext.addJobContext(jobContext)
                        submitted += 1
                        jobContext
                    }

                    if (!UploadStager.isArchive(filename)) {
                        // Single file: process directly via StreamNotifier
                        new ResponseEntity[String](submit(staged.head).pipelineToken, HttpStatus.OK)
                    } else if (staged.size == 1 && staged.head.batchedEntries > 1) {
                        // CSV batch mode: every entry concatenated into one payload, one run
                        new ResponseEntity[String](submit(staged.head).pipelineToken, HttpStatus.OK)
                    } else {
                        // Non-CSV or single file: process each file individually
                        logger.info("Processing " + staged.size + " file(s) individually from " + filename)
                        staged.foreach { file =>
                            logger.info("  Processing: " + file.name + " (" + file.bytes + " bytes)")
                            submit(file)
                        }
                        new ResponseEntity[String](staged.size + " file(s) submitted", HttpStatus.OK)
                    }
                }
            finally StagingArea.delete(uploadToken)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                try FileUploadAPIController.io.errorStatus(pipeline, e.getMessage)
                catch {
                    case e2: Exception =>
                        // ignore status write failures
                        logger.debug("Failed to write error status for pipeline '" + pipeline + "'", e2)
                }
                e match {
                    case _: PipelineNotStoredException => notStoredAnswer(pipeline, request)
                    case _ => ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](QueryAPIController.errorBody(e))
                }
        }
    }

    /** [[FileUploadAPIController.notStoredAnswer]] over the stored pipelines;
      * when they cannot be listed, the not-registered answer. */
    private def notStoredAnswer(pipeline: String, request: HttpServletRequest): ResponseEntity[String] = {
        val all =
            try FileUploadAPIController.io.readAll()
            catch {
                case e: Exception =>
                    logger.warn("Upload: could not list pipelines to name a rename of '" + pipeline + "': " + e.getMessage)
                    Nil
            }
        // The new name is told only to a caller who may see it and upload into it.
        FileUploadAPIController.notStoredAnswer(pipeline, all, q => FileUploadAPIController.uploadRefusal(request, q.name, q).isEmpty)
    }

    @PostMapping(path = Array("/pipeline/generate"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def generateAiPipeline(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestPart("file") multipartFile: MultipartFile,
        @RequestParam(required = false) pipeline: String,
        @RequestParam(required = false) delimiter: String,
        @RequestParam(required = false) header: Boolean,
        @RequestParam(required = false, defaultValue = "false") allStrings: String
    ): ResponseEntity[String] = {
        try {
            val filename = multipartFile.getOriginalFilename
            val pipelineName = {
                if (pipeline != null && pipeline.nonEmpty)
                    pipeline
                else {
                    val name = filename.lastIndexOf('.') match {
                        case -1 => filename
                        case i => filename.substring(0, i)
                    }
                    name.toLowerCase.replaceAll("[^a-z0-9_]", "_")
                }
            }
            logger.info("API endpoint POST /pipeline/generate called for pipeline: " + pipelineName + ", filename: " + filename)
            APIKeyValidator.validate(apiKey)

            if (!DatrisEnvironment.current.aiEnabled)
                throw new DatrisException("AI schema generation is disabled. Set 'ai.enabled: true' in application.yaml to enable it.")

            val json = {
                if (filename.toLowerCase.endsWith(".json"))
                    AISchemaUtil.buildJsonConfig(pipelineName)
                else if (filename.toLowerCase.endsWith(".xml"))
                    AISchemaUtil.buildXmlConfig(pipelineName)
                else {
                    val fileContent = new String(multipartFile.getBytes, "UTF-8")
                    if (allStrings.equalsIgnoreCase("true"))
                        AISchemaUtil.buildCsvConfigAllStrings(pipelineName, fileContent, delimiter, header)
                    else if (!AiSampleValues.enabled) {
                        // DATRIS_AI_SAMPLE_VALUES=false: all-string fields, no model call; say so.
                        val config = JsonParser.parseString(AISchemaUtil.buildCsvConfig(pipelineName, fileContent, delimiter, header)).getAsJsonObject
                        config.addProperty("valuesWithheld", true)
                        new GsonBuilder().setPrettyPrinting().create().toJson(config)
                    } else
                        AISchemaUtil.buildCsvConfig(pipelineName, fileContent, delimiter, header)
                }
            }
            new ResponseEntity[String](json, HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](QueryAPIController.errorBody(e))
        }
    }

    @PostMapping(path = Array("/pipeline/profile"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def profilePipeline(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestPart("file") multipartFile: MultipartFile,
        @RequestParam(required = false, defaultValue = ",") delimiter: String,
        @RequestParam(required = false, defaultValue = "true") header: Boolean,
        @RequestParam(required = false, defaultValue = "200") sampleSize: Int
    ): ResponseEntity[String] = {
        try {
            val filename = multipartFile.getOriginalFilename
            logger.info("API endpoint POST /pipeline/profile called, filename: " + filename)
            APIKeyValidator.validate(apiKey)

            if (!DatrisEnvironment.current.aiEnabled)
                throw new DatrisException("AI data profiling is disabled. Set 'ai.enabled: true' in application.yaml to enable it.")

            val fileContent = new String(multipartFile.getBytes, "UTF-8")
            val json = AIProfileUtil.profile(fileContent, filename, delimiter, header, sampleSize)
            new ResponseEntity[String](json, HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](QueryAPIController.errorBody(e))
        }
    }
}
