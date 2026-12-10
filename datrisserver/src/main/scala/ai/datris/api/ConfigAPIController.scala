package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.common.base.Throwables
import com.google.gson.{Gson, JsonElement, JsonObject, JsonParseException, JsonParser}
import ai.datris.audit.AuditLog
import ai.datris.auth.{CallerVisibility, CapabilityCheck, RequestPaths}
import ai.datris.config.CapabilityInterceptor
import ai.datris.model.{DatrisEnvironment, PipelineConfig, ResolvedKey, ValidationException}
import ai.datris.util.{AISchemaUtil, APIKeyValidator, AiSampleValues, CatalogOps, LogSafe, ObjectStoreUtil, PipelineConfigIO}
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.{Logger, LoggerFactory}
import org.springframework.http.{HttpStatus, MediaType, ResponseEntity}
import org.springframework.web.bind.annotation._
import org.springframework.web.multipart.MultipartFile

import java.io.ByteArrayInputStream
import java.net.URI

/** Pure request checks for [[ConfigAPIController]]. Every refusal is a
  * [[ValidationException]], which `ApiErrors.classify` maps to
  * `400 {"error": <message>}`. No message echoes the request body or the JSON
  * parser's own text. */
object ConfigAPIController {
    private[api] val ValidTypes = Set("validation-schema", "javascript")
    private[api] val ValidSchemaTypes = Set("json-schema", "xsd")

    private val RequiredFields = Seq("type", "name", "sampleData")

    /** A checked generate-schema request; `name` is trimmed and already a safe key segment. */
    case class GenerateSchemaRequest(schemaType: String, name: String, sampleData: String)

    /** Reduce a user-supplied filename to a safe single object-key segment.
      * Without this, a name like `../tap-scripts/x.py` escapes the intended
      * prefix and can write into another prefix of the same config bucket —
      * including the tap-scripts prefix, whose files are later executed. Strip
      * any path, reject traversal, and restrict to a safe charset. */
    private[api] def sanitizeKeySegment(name: String): String = {
        if (name == null) throw new ValidationException("File name is required")
        val base = name.replace("\\", "/").split("/").filter(_.nonEmpty).lastOption.getOrElse("")
        if (base.isEmpty || base == "." || base == "..")
            throw new ValidationException("Invalid file name: " + name)
        if (!base.matches("[A-Za-z0-9._-]+"))
            throw new ValidationException("File name '" + base + "' contains invalid characters. Allowed: letters, digits, . _ -")
        base
    }

    private[api] def requireUploadType(fileType: String): Unit =
        if (!ValidTypes.contains(fileType))
            throw new ValidationException("Invalid config file type: " + fileType + ". Must be one of: " + ValidTypes.mkString(", "))

    /** Parse and check a POST /config/generate-schema body. Checks, in order:
      * valid JSON, a JSON object, all of type/name/sampleData present and not
      * null, each a JSON primitive, then the schema type, blank name, blank
      * sample data, and finally the name as an object-key segment. */
    private[api] def parseGenerateSchema(body: String): GenerateSchemaRequest = {
        val parsed: JsonElement =
            if (body == null) null
            else
                try JsonParser.parseString(body)
                catch { case _: JsonParseException => throw new ValidationException("Request body is not valid JSON") }
        if (parsed == null || !parsed.isJsonObject)
            throw new ValidationException("Request body must be a JSON object with string fields: " + RequiredFields.mkString(", "))
        val json = parsed.getAsJsonObject

        val missing = RequiredFields.filter(f => !json.has(f) || json.get(f).isJsonNull)
        if (missing.nonEmpty)
            throw new ValidationException("Missing required field(s): " + missing.mkString(", "))
        RequiredFields.find(f => !json.get(f).isJsonPrimitive).foreach { f =>
            throw new ValidationException("Field '" + f + "' must be a string")
        }

        val schemaType = json.get("type").getAsString
        val name = json.get("name").getAsString
        val sampleData = json.get("sampleData").getAsString

        if (!ValidSchemaTypes.contains(schemaType))
            throw new ValidationException("Invalid schema type: " + schemaType + ". Must be one of: " + ValidSchemaTypes.mkString(", "))
        if (name.trim.isEmpty)
            throw new ValidationException("Schema name is required")
        if (sampleData.trim.isEmpty)
            throw new ValidationException("Sample data is required")

        GenerateSchemaRequest(schemaType, sanitizeKeySegment(name.trim), sampleData)
    }

    private val companionLogger: Logger = LoggerFactory.getLogger(classOf[ConfigAPIController])

    /** What POST /config/generate-schema reads and writes, so the handler can
      * be exercised without the object store, the config DB or a model. */
    trait GenerateSchemaDeps {

        /** Every stored pipeline config. Throws when they cannot be read. */
        def pipelines(): Seq[PipelineConfig]

        /** The model call; schemaType is "json-schema" or "xsd". */
        def generate(schemaType: String, sampleData: String): String

        def write(bucket: String, key: String, bytes: Array[Byte]): Unit
    }

    /** The live dependencies: config DB, model, object store. */
    object LiveGenerateSchemaDeps extends GenerateSchemaDeps {
        override def pipelines(): Seq[PipelineConfig] = PipelineConfigIO.readAll(DatrisEnvironment.current.pipelineTableName)
        override def generate(schemaType: String, sampleData: String): String = schemaType match {
            case "json-schema" => AISchemaUtil.generateJsonSchema(sampleData)
            case "xsd" => AISchemaUtil.generateXsdSchema(sampleData)
        }
        override def write(bucket: String, key: String, bytes: Array[Byte]): Unit =
            ObjectStoreUtil.writeBucketObjectFromStream(bucket, key, new ByteArrayInputStream(bytes), bytes.length.toLong)
    }

    /** The object (bucket, key) a `dataQuality.validationSchema` value names,
      * resolved as `DataQuality` and `SchemaValidationUtil` resolve it at run
      * time: an `s3://` value as given, any other value under
      * `<configBucket>/validation-schema/`; bucket and key through
      * `java.net.URI`, so percent-encoding is decoded. None when the value
      * cannot be parsed (a run cannot read any object through it either). */
    private[api] def schemaObject(value: String, configBucket: String): Option[(String, String)] = {
        if (value == null || value.isEmpty) return None
        val url = if (value.startsWith("s3://")) value else "s3://" + configBucket + "/validation-schema/" + value
        try {
            val uri = new URI(url)
            Option(uri.getPath).map(p => (uri.getHost, if (p.startsWith("/")) p.substring(1) else p))
        } catch { case _: Exception => None }
    }

    /** An object key for comparison only: repeated `/` collapsed and a
      * leading `/` removed, so `validation-schema//orders.json` and
      * `/validation-schema/orders.json` compare equal to
      * `validation-schema/orders.json`. */
    private def comparableKey(key: String): String = key.replaceAll("/+", "/").stripPrefix("/")

    /** [[schemaObject]] with its key in [[comparableKey]] form. */
    private def comparableObject(value: String, configBucket: String): Option[(String, String)] =
        schemaObject(value, configBucket).map { case (b, k) => (b, comparableKey(k)) }

    /** The stored pipelines whose validation schema is the object at
      * configBucket/validation-schema/file, keys compared after
      * [[comparableKey]]. Keys are case-sensitive. A value that cannot be
      * parsed names no object and matches nothing. */
    private[api] def pipelinesUsing(file: String, configBucket: String, all: Seq[PipelineConfig]): Seq[PipelineConfig] = {
        val target = comparableObject(file, configBucket)
        all.filter { p =>
            p != null && p.dataQuality != null &&
            target.isDefined && comparableObject(p.dataQuality.validationSchema, configBucket) == target
        }
    }

    private def inUseMessage(file: String): String =
        "A validation schema named '" + file + "' is already in use. Choose another schema name."

    /** 409 when a pipeline the caller may not update validates against the
      * schema `file` (whether or not the file is stored yet): writing it would
      * change what that pipeline accepts. The answer names no pipeline and is
      * the same for every caller. None otherwise. */
    def schemaOverwriteRefusal(file: String, referencing: Seq[PipelineConfig], mayUpdate: PipelineConfig => Boolean): Option[ResponseEntity[String]] =
        if (referencing.forall(mayUpdate)) None
        else
            Some(
                ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON).body[String](ApiErrors.errorBody(inUseMessage(file)))
            )

    /** The rule the pipeline update routes apply to a stored pipeline: the
      * caller's identity grants `pipeline:update` on the pipeline's catalog
      * and owner, and, for an API key, the key may also read it
      * ([[CallerVisibility.storedWriteDenial]] for update is empty: a key
      * writes only what it may read). A signed-in session is decided on its
      * grants alone. No identity (keys off): yes. */
    private[api] def mayUpdatePipeline(request: HttpServletRequest)(p: PipelineConfig): Boolean =
        CapabilityCheck.resolvedKey(request) match {
            case None => true
            case Some(rk) =>
                val context = CatalogOps.scopeContext(p.catalog, p.createdByKeyLabel)
                rk.grants("pipeline", "update", context) &&
                (rk.restrictedSession || CallerVisibility.storedWriteDenial(rk, "pipeline", context, Seq("update"), "update").isEmpty)
        }

    /** Whether the in-use rule needs the stored pipelines for this caller.
      * False (nothing is read, nothing can be refused) for: no identity
      * (keys off); full access; a caller that is not a restricted session,
      * holds `pipeline:update` with no scope, and whose pipeline read cannot
      * be refused by a key scope ([[CallerVisibility.keyScopeApplies]]),
      * since [[mayUpdatePipeline]] is true for every pipeline then. True for
      * everyone else. Pure. */
    private[api] def pipelineReadNeeded(rk: Option[ResolvedKey]): Boolean = rk match {
        case None => false
        case Some(k) =>
            !(k.isFullAccess ||
                (!k.restrictedSession && k.grants("pipeline", "update") && !CallerVisibility.keyScopeApplies(k, "pipeline", "read")))
    }

    /** What POST /config/upload reads and writes, so the handler can be
      * exercised without the object store or the config DB. */
    trait UploadConfigDeps {

        /** Every stored pipeline config. Throws when they cannot be read. */
        def pipelines(): Seq[PipelineConfig]

        def write(bucket: String, key: String, bytes: Array[Byte]): Unit
    }

    /** The live dependencies: config DB, object store. */
    object LiveUploadConfigDeps extends UploadConfigDeps {
        override def pipelines(): Seq[PipelineConfig] = PipelineConfigIO.readAll(DatrisEnvironment.current.pipelineTableName)
        override def write(bucket: String, key: String, bytes: Array[Byte]): Unit =
            ObjectStoreUtil.writeBucketObjectFromStream(bucket, key, new ByteArrayInputStream(bytes), bytes.length.toLong)
    }

    /** The `type` of a POST /config/upload, from every value the request
      * carries for it (query parameter and multipart form field alike): the
      * value when there is exactly one, otherwise the values joined with ","
      * (as Spring binds a repeated parameter to a String), which no valid
      * type equals, so a repeated or conflicting `type` fails the type check.
      * Null when absent. Never trimmed or case-folded: the value checked is
      * the value the storage key is built from. */
    private[api] def uploadTypeFrom(values: Array[String]): String =
        if (values == null || values.isEmpty) null
        else if (values.length == 1) values(0)
        else values.mkString(",")

    /** Whether the caller holds `config:write` as the route gate decides it
      * (scope-agnostic, [[ResolvedKey.matchesResourceAction]]): the
      * requirement POST /config/upload had for every type on v1.63.0. No
      * identity (keys off): yes. */
    private[api] def holdsConfigWrite(request: HttpServletRequest): Boolean =
        CapabilityCheck.resolvedKey(request) match {
            case None => true
            case Some(rk) => rk.matchesResourceAction("config", "write")
        }

    private def javascriptRefusalMessage(label: String): String =
        "'" + label + "' does not hold capability 'config:write'. Uploading a javascript file needs config:write; " +
            "pipeline:update is enough only for a validation-schema file."

    /** POST /config/upload after the key check: the type and file-name
      * checks (400, text unchanged), then the capability the type needs
      * (403 naming `config:write` for `javascript` without it), then, for a
      * `validation-schema` upload by a caller without `config:write`, the
      * in-use rule of generate-schema ([[pipelineReadNeeded]],
      * [[pipelinesUsing]], [[mayUpdatePipeline]], [[schemaOverwriteRefusal]]:
      * 409, or 500 with nothing written when the stored pipelines cannot be
      * read), then the write. A caller holding `config:write` is exempt from
      * the in-use rule (it could replace any schema file before). The type
      * checked is the type the storage key is built from. */
    def uploadConfigWith(
        request: HttpServletRequest,
        fileType: String,
        originalFilename: String,
        bytes: Array[Byte],
        deps: UploadConfigDeps
    ): ResponseEntity[String] = uploadConfigWith(request, fileType, originalFilename, () => bytes, deps)

    /** [[uploadConfigWith]] with the file content read only once the upload
      * is decided: `bytes` is called only for a request that is stored, never
      * for a 400, 403, 409 or a failed pipelines read, so a refused request
      * never reads the file into memory. */
    def uploadConfigWith(
        request: HttpServletRequest,
        fileType: String,
        originalFilename: String,
        bytes: () => Array[Byte],
        deps: UploadConfigDeps
    ): ResponseEntity[String] = {
        try {
            requireUploadType(fileType)
            val filename = sanitizeKeySegment(originalFilename)
            val bucket = DatrisEnvironment.current.environment + "-config"
            val key = fileType + "/" + filename
            val configWriter = holdsConfigWrite(request)

            // The audit row names the file, as generate-schema's does.
            if (request != null) {
                val md = new JsonObject()
                md.addProperty("file", filename)
                md.addProperty("type", fileType)
                // Merged: an approved replay's trail (approvalId, originalActor) stays.
                request.setAttribute(AuditLog.MetadataAttr, TapAPIController.mergedAuditMetadata(request.getAttribute(AuditLog.MetadataAttr), md))
            }

            if (fileType != "validation-schema" && !configWriter) {
                val label = CapabilityCheck.resolvedKey(request).map(_.label).getOrElse("anonymous")
                val message = javascriptRefusalMessage(label)
                companionLogger.info("Config upload refused: type " + fileType + " needs config:write (key '" + label + "')")
                if (request != null) request.setAttribute(AuditLog.ErrorMessageAttr, message)
                val method = Option(RequestPaths.method(request)).getOrElse("POST")
                val path = Option(RequestPaths.path(request)).getOrElse("/api/v1/config/upload")
                return ResponseEntity
                    .status(HttpStatus.FORBIDDEN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body[String](CapabilityInterceptor.deniedBody(label, "config", "write", method, path, Some(message)))
            }

            val inUse =
                if (fileType != "validation-schema" || configWriter || !pipelineReadNeeded(CapabilityCheck.resolvedKey(request))) None
                else schemaOverwriteRefusal(filename, pipelinesUsing(filename, bucket, deps.pipelines()), mayUpdatePipeline(request))
            inUse match {
                case Some(refusal) =>
                    companionLogger.info("Config upload refused: " + filename + " is used by a pipeline the caller may not update")
                    if (request != null) request.setAttribute(AuditLog.ErrorMessageAttr, inUseMessage(filename))
                    refusal
                case None =>
                    deps.write(bucket, key, bytes())
                    companionLogger.info("Config file uploaded: s3://" + bucket + "/" + key)
                    val gson = new Gson
                    val response = new java.util.LinkedHashMap[String, Any]()
                    response.put("filename", filename)
                    response.put("path", "s3://" + bucket + "/" + key)
                    new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
            }
        } catch {
            case e: Exception =>
                companionLogger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    /** POST /config/generate-schema after the key check: the request checks
      * of [[parseGenerateSchema]] (400), then the in-use rule (409), then the
      * model call and the write. The stored pipelines are read only when
      * [[pipelineReadNeeded]]; a failed read is then a 500 with nothing
      * generated or written. */
    def generateSchemaWith(request: HttpServletRequest, body: String, deps: GenerateSchemaDeps): ResponseEntity[String] = {
        try {
            val req = parseGenerateSchema(body)
            val extension = if (req.schemaType == "xsd") ".xsd" else ".json"
            val filename = req.name + extension
            val bucket = DatrisEnvironment.current.environment + "-config"
            val key = "validation-schema/" + filename

            if (request != null) {
                val md = new JsonObject()
                md.addProperty("file", filename)
                // Merged: an approved replay's trail (approvalId, originalActor) stays.
                request.setAttribute(AuditLog.MetadataAttr, TapAPIController.mergedAuditMetadata(request.getAttribute(AuditLog.MetadataAttr), md))
            }

            val inUse =
                if (!pipelineReadNeeded(CapabilityCheck.resolvedKey(request))) None
                else schemaOverwriteRefusal(filename, pipelinesUsing(filename, bucket, deps.pipelines()), mayUpdatePipeline(request))
            inUse match {
                case Some(refusal) =>
                    companionLogger.info("Generate schema refused: " + filename + " is used by a pipeline the caller may not update")
                    if (request != null) request.setAttribute(AuditLog.ErrorMessageAttr, inUseMessage(filename))
                    refusal
                case None =>
                    val schema = deps.generate(req.schemaType, req.sampleData)
                    deps.write(bucket, key, schema.getBytes("UTF-8"))

                    companionLogger.info("Generated schema uploaded: s3://" + bucket + "/" + key)

                    val gson = new Gson
                    val response = new java.util.LinkedHashMap[String, Any]()
                    response.put("filename", filename)
                    response.put("path", "s3://" + bucket + "/" + key)
                    response.put("schema", schema)
                    // DATRIS_AI_SAMPLE_VALUES=false: generated from a value-free skeleton.
                    if (!AiSampleValues.enabled) response.put("valuesWithheld", true)
                    new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
            }
        } catch {
            case e: Exception =>
                companionLogger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }
}

@RestController
@RequestMapping(Array("/api/v1"))
class ConfigAPIController {
    private val logger: Logger = LoggerFactory.getLogger(classOf[ConfigAPIController])

    @PostMapping(path = Array("/config/upload"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def uploadConfigFile(
        request: HttpServletRequest,
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestParam("type") fileType: String,
        @RequestPart("file") file: MultipartFile
    ): ResponseEntity[String] = {
        try {
            logger.info(
                "API endpoint POST /config/upload called, type: " + LogSafe.text(fileType) + ", filename: " + LogSafe.text(file.getOriginalFilename)
            )
            APIKeyValidator.validate(apiKey)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                return ApiErrors.internal(e)
        }
        // `type` from the query parameter or the multipart form field (both
        // are request parameters; the UI sends the first, the MCP server the
        // second). `fileType` (Spring's binding) only makes the parameter
        // required; the value used is read from every value the request
        // carries, so a repeated or conflicting `type` is refused (400).
        // The file content is read only once the upload is decided.
        ConfigAPIController.uploadConfigWith(
            request,
            ConfigAPIController.uploadTypeFrom(request.getParameterValues("type")),
            file.getOriginalFilename,
            () => file.getBytes,
            ConfigAPIController.LiveUploadConfigDeps
        )
    }

    @PostMapping(
        path = Array("/config/generate-schema"),
        consumes = Array(MediaType.APPLICATION_JSON_VALUE),
        produces = Array(MediaType.APPLICATION_JSON_VALUE)
    )
    def generateSchema(
        request: HttpServletRequest,
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: String
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /config/generate-schema called")
            APIKeyValidator.validate(apiKey)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                return ApiErrors.internal(e)
        }
        ConfigAPIController.generateSchemaWith(request, body, ConfigAPIController.LiveGenerateSchemaDeps)
    }
}
