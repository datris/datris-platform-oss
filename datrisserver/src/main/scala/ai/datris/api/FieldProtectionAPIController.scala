package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditLog
import ai.datris.auth.{CapabilityCheck, CapabilityDeniedException}
import ai.datris.model.{DatrisEnvironment, DatrisException, PipelineConfig, ProtectionPolicy, SchemaField}
import ai.datris.util.{APIKeyValidator, CatalogOps, FieldCipher, FieldProtectionAdvisor, FieldProtectionKey, PipelineConfigIO, ProtectionPreset}
import com.google.common.base.Throwables
import com.google.gson.{Gson, JsonArray, JsonNull, JsonObject}
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.{Logger, LoggerFactory}
import org.springframework.http.{HttpStatus, MediaType, ResponseEntity}
import org.springframework.web.bind.annotation._

import scala.collection.JavaConverters._

/** Field protection suggestions (plans/stories/field-protection-3-classifier.md).
  * Stateless and read-only: asks the CodeGen model which fields should carry
  * `protect`, from field names and types only. Nothing is saved.
  *
  * Reveal and encryption-key rotation (plans/stories/field-protection-5-encrypt-reveal.md):
  * REST only, gated by `protect:reveal` / `protect:admin` in CapabilityRoutes,
  * never exposed as an MCP tool. Reveal is stateless (the caller supplies the
  * ciphertext it read from the destination) and always audited; neither a
  * value nor a ciphertext is ever logged or written to audit metadata.
  *
  * Scope (plans/stories/field-protection-key-scope.md): reveal, suggest and
  * preset on a named pipeline run [[FieldProtectionAPIController.targetRefusal]]
  * on the stored config before any field, schema or key is touched. A key
  * limited to a catalog or to what it created may act only on a pipeline it
  * may read in that scope, and a scoped `protect:reveal:catalog=X` /
  * `:owner=self` reveals only in a pipeline that scope covers. A reveal-only
  * key with no pipeline capability, and an unscoped `protect:reveal`, stay
  * install-wide. Rotation (`protect:admin`) takes no scope. */
@RestController
@RequestMapping(Array("/api/v1"))
class FieldProtectionAPIController {
    private val logger: Logger = LoggerFactory.getLogger(classOf[FieldProtectionAPIController])

    /** Body: `{"pipeline": "<name>"}` (uses the stored source schema) or
      * `{"fields": [{"name": "...", "type": "...", "protect"?: {...}}]}`. */
    @PostMapping(
        path = Array("/pipeline/protect/suggest"),
        consumes = Array(MediaType.APPLICATION_JSON_VALUE),
        produces = Array(MediaType.APPLICATION_JSON_VALUE)
    )
    def suggest(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: SuggestProtectionRequest,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        val pipeline = Option(body).flatMap(b => Option(b.pipeline)).map(_.trim).filter(_.nonEmpty).orNull
        // Set once the field list is resolved, i.e. once the call can reach
        // the model: from then on every outcome is audited (names only).
        var md: JsonObject = null

        def audit(outcome: String, status: Int, error: String): Unit =
            if (md != null)
                try AuditLog.record(request, "pipeline", "protect-suggest", "pipeline", pipeline, outcome, status, md, error)
                catch { case e: Exception => logger.warn("audit record failed: " + e.getMessage) }

        try {
            logger.info("API endpoint POST /pipeline/protect/suggest called" + Option(pipeline).map(" for pipeline: " + _).getOrElse(""))
            APIKeyValidator.validate(apiKey)

            val (fields, keyFields, destTypes) = FieldProtectionAPIController.resolveFields(
                pipeline,
                Option(body).map(_.fields).orNull,
                config => FieldProtectionAPIController.targetRefusal(request, pipeline, config, None)
            )

            md = new JsonObject()
            val names = new JsonArray()
            fields.flatMap(f => Option(f.name)).foreach(names.add)
            md.add("fields", names)
            val model =
                try Option(DatrisEnvironment.aiConfigForCodegen).map(_.model).orNull
                catch { case _: Exception => null }
            if (model != null) md.addProperty("model", model)

            val suggestion = FieldProtectionAdvisor.suggest(fields, keyFields, destTypes)
            audit("success", 200, null)
            new ResponseEntity[String](FieldProtectionAdvisor.toJson(suggestion), HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            // A scoped key outside its scope: 403 before the field list is read.
            case e: CapabilityDeniedException =>
                logger.warn("Field protection suggest refused: capability denied")
                audit("failure", 403, e.getMessage)
                PipelineAPIController.capabilityDenied(e)
            case e: DatrisException =>
                logger.warn("Field protection suggest refused: " + e.getMessage)
                audit("failure", 400, e.getMessage)
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String]("{\"error\": " + new Gson().toJson(e.getMessage) + "}")
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                audit("failure", 500, e.getMessage)
                ApiErrors.internal(e)
        }
    }

    /** Safe Harbor preset proposal (plans/stories/field-protection-10-safe-harbor-preset-server.md).
      * Body: `{"preset": "hipaa-safe-harbor", "pipeline": "<name>"}` (stored
      * source schema and its key/destination constraints) or
      * `{"preset": ..., "fields": [{"name", "type", "protect"?}]}`. Stateless
      * and deterministic: a fixed name table, no model call, nothing saved,
      * nothing sent out, so no audit entry. */
    @PostMapping(
        path = Array("/pipeline/protect/preset"),
        consumes = Array(MediaType.APPLICATION_JSON_VALUE),
        produces = Array(MediaType.APPLICATION_JSON_VALUE)
    )
    def preset(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: PresetProtectionRequest,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        val pipeline = Option(body).flatMap(b => Option(b.pipeline)).map(_.trim).filter(_.nonEmpty).orNull
        try {
            logger.info("API endpoint POST /pipeline/protect/preset called" + Option(pipeline).map(" for pipeline: " + _).getOrElse(""))
            APIKeyValidator.validate(apiKey)

            val preset = Option(body).flatMap(b => Option(b.preset)).map(_.trim.toLowerCase).filter(_.nonEmpty).orNull
            if (preset == null)
                throw new DatrisException("Pass 'preset' (supported: " + ProtectionPreset.Presets.toList.sorted.mkString(", ") + ")")
            if (!ProtectionPreset.Presets.contains(preset))
                throw new DatrisException(
                    "Unknown preset '" + body.preset.trim + "' (supported: " + ProtectionPreset.Presets.toList.sorted.mkString(", ") + ")"
                )

            val (fields, keyFields, destTypes) = FieldProtectionAPIController.resolveFields(
                pipeline,
                Option(body).map(_.fields).orNull,
                config => {
                    FieldProtectionAPIController.targetRefusal(request, pipeline, config, None)
                    ProtectionPreset.proposalRefusal(preset, config).foreach(m => throw new DatrisException(m))
                }
            )
            val input = fields.filter(f => f.name != null && f.name.trim.nonEmpty)
            if (input.isEmpty) throw new DatrisException("No fields to propose protection for")
            if (input.size > FieldProtectionAdvisor.MaxFields)
                throw new DatrisException("Too many fields for one preset call (" + input.size + "); pass a subset through 'fields'")

            val proposal = ProtectionPreset.propose(input, keyFields, destTypes)
            val current: Map[String, ProtectionPolicy] = input.map(f => f.name -> f.protect).toMap
            new ResponseEntity[String](ProtectionPreset.toJson(proposal, current), HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: CapabilityDeniedException =>
                logger.warn("Field protection preset refused: capability denied")
                PipelineAPIController.capabilityDenied(e)
            case e: DatrisException =>
                logger.warn("Field protection preset refused: " + e.getMessage)
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String]("{\"error\": " + new Gson().toJson(e.getMessage) + "}")
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    /** Body: `{"pipeline": "<name>", "field": "<name>", "values": ["enc:v1:...", ...]}`.
      * Response: `{"pipeline", "field", "values": [plaintext | null], "revealed", "failed", "errors": [{index, message}]}`. */
    @PostMapping(
        path = Array("/protect/reveal"),
        consumes = Array(MediaType.APPLICATION_JSON_VALUE),
        produces = Array(MediaType.APPLICATION_JSON_VALUE)
    )
    def reveal(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: RevealRequest,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        val pipeline = Option(body).flatMap(b => Option(b.pipeline)).map(_.trim).filter(_.nonEmpty).orNull
        val fieldName = Option(body).flatMap(b => Option(b.field)).map(_.trim).filter(_.nonEmpty).orNull
        val values0: java.util.List[String] = Option(body).map(_.values).orNull
        val requested = Option(values0).map(_.size).getOrElse(0)

        // Names and counts only: never a value or a ciphertext.
        def audit(outcome: String, status: Int, revealed: Int, failed: Int, error: String): Unit =
            try {
                val md = new JsonObject()
                if (fieldName != null) md.addProperty("field", fieldName)
                md.addProperty("requested", requested)
                md.addProperty("revealed", revealed)
                md.addProperty("failed", failed)
                AuditLog.record(request, "protect", "reveal", "pipeline", pipeline, outcome, status, md, error)
            } catch { case e: Exception => logger.warn("audit record failed: " + e.getMessage) }

        try {
            logger.info("API endpoint POST /protect/reveal called" + Option(pipeline).map(" for pipeline: " + _).getOrElse(""))
            FieldProtectionAPIController.requireCapability(request, "reveal")
            APIKeyValidator.validate(apiKey)
            if (pipeline == null) throw new DatrisException("'pipeline' is required")
            if (fieldName == null) throw new DatrisException("'field' is required")
            if (values0 == null) throw new DatrisException("'values' is required (an array of enc:v<n>: ciphertexts)")
            if (requested > FieldProtectionAPIController.MaxRevealValues)
                throw new DatrisException(
                    "At most " + FieldProtectionAPIController.MaxRevealValues + " values per reveal call (got " + requested + ")"
                )

            val config = PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, pipeline)
            if (config == null)
                throw new DatrisException("Pipeline: " + pipeline + " is not configured in the NoSQL database")
            // A scoped key reveals only in a pipeline it may read, and a scoped
            // reveal capability only inside its scope, before the field, the
            // schema or any key is looked at.
            FieldProtectionAPIController.targetRefusal(request, pipeline, config, Some("reveal"))
            val sp = if (config.source != null) config.source.schemaProperties else null
            val sourceField: SchemaField =
                Option(sp).flatMap(s => Option(s.fields)).map(_.asScala.toList).getOrElse(Nil)
                    .find(f => f != null && f.name != null && f.name.trim.equalsIgnoreCase(fieldName))
                    .orNull
            val isEncrypt = sourceField != null && sourceField.protect != null && sourceField.protect.method != null &&
                sourceField.protect.method.trim.equalsIgnoreCase("encrypt")
            if (!isEncrypt)
                throw new DatrisException("Field '" + fieldName + "' of pipeline '" + pipeline + "' is not protected with method 'encrypt'")

            // The ciphertext is bound to the names the run used: the stored
            // pipeline name and the source field name.
            val boundPipeline = Option(config.name).getOrElse(pipeline)
            val boundField = sourceField.name

            // One secret read per key version per call, not per value. A
            // read failure is a server error, not a bad ciphertext.
            val keys = scala.collection.mutable.Map[Int, Array[Byte]]()
            var keyStoreError: DatrisException = null
            val lookup: Int => Array[Byte] = v =>
                keys.getOrElseUpdate(
                    v,
                    try FieldProtectionKey.encryptionKey(v)
                    catch {
                        case e: DatrisException =>
                            if (e.getMessage != null && e.getMessage.contains("could not read")) keyStoreError = e
                            null
                    }
                )

            val (values, errors, revealed, failed) =
                FieldProtectionAPIController.decryptAll(lookup, boundPipeline, boundField, values0.asScala.toSeq)
            if (keyStoreError != null) throw keyStoreError

            audit(if (failed > 0) "warning" else "success", 200, revealed, failed, null)
            val response = new JsonObject()
            response.addProperty("pipeline", pipeline)
            response.addProperty("field", fieldName)
            response.add("values", values)
            response.addProperty("revealed", revealed)
            response.addProperty("failed", failed)
            response.add("errors", errors)
            new ResponseEntity[String](new Gson().toJson(response), HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: CapabilityDeniedException =>
                FieldProtectionAPIController.denied(request, e, "reveal", pipeline, fieldName)
            case e: DatrisException if e.getMessage != null && e.getMessage.startsWith("Field protection: could not read") =>
                logger.error("Field protection reveal: " + e.getMessage)
                audit("failure", 500, 0, 0, e.getMessage)
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String]("{\"error\": " + new Gson().toJson(e.getMessage) + "}")
            case e: DatrisException =>
                logger.warn("Field protection reveal refused: " + e.getMessage)
                audit("failure", 400, 0, 0, e.getMessage)
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String]("{\"error\": " + new Gson().toJson(e.getMessage) + "}")
            case e: Exception =>
                // Class name only: an underlying message could quote a value.
                logger.error("Field protection reveal failed (" + e.getClass.getName + ")")
                audit("failure", 500, 0, 0, "Reveal failed (" + e.getClass.getSimpleName + ")")
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String]("{\"error\": \"Reveal failed\"}")
        }
    }

    /** Issue a new encryption key version and make it current; older versions
      * stay readable. Response: `{"version": n}`. Audited as `key / rotate`. */
    @PostMapping(path = Array("/protect/keys/rotate"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def rotateKey(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /protect/keys/rotate called")
            FieldProtectionAPIController.requireCapability(request, "admin")
            APIKeyValidator.validate(apiKey)
            val version = FieldProtectionKey.rotateEncryptionKey((action: String, field: String) =>
                try AuditLog.record(request, "key", action, "field-protection", field)
                catch { case e: Exception => logger.warn("audit record failed: " + e.getMessage) }
            )
            val response = new JsonObject()
            response.addProperty("version", version)
            new ResponseEntity[String](new Gson().toJson(response), HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: CapabilityDeniedException =>
                FieldProtectionAPIController.denied(request, e, "admin", null, null)
            case e: DatrisException =>
                logger.warn("Field protection key rotation refused: " + e.getMessage)
                try AuditLog.record(request, "key", "rotate", "field-protection", null, "failure", 400, null, e.getMessage)
                catch { case _: Exception => () }
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String]("{\"error\": " + new Gson().toJson(e.getMessage) + "}")
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                try AuditLog.record(request, "key", "rotate", "field-protection", null, "failure", 500, null, e.getMessage)
                catch { case _: Exception => () }
                ApiErrors.internal(e)
        }
    }
}

object FieldProtectionAPIController {

    /** The refusal for a named pipeline whose stored config is `config`, run
      * right after the config is read and before any field, schema or key is
      * touched (reveal, suggest, preset;
      * plans/stories/field-protection-key-scope.md). Context =
      * `CatalogOps.scopeContext(config.catalog, config.createdByKeyLabel)`.
      *   1. Pipeline read: a restricted user's session outside its catalog
      *      grants gets the same `DatrisException` as a missing pipeline (so
      *      the field list and protection policy never leak); an API key
      *      whose scope refuses `pipeline:read` on it
      *      ([[CapabilityCheck.assertKeyScope]]) gets a
      *      [[CapabilityDeniedException]] in the shared wording.
      *   2. Then, for `protectAction = Some(a)`, `protect:<a>` on the same
      *      context ([[CapabilityCheck.assertScope]]): a scoped
      *      `protect:reveal:catalog=X` / `:owner=self` holds only inside its
      *      scope; an unscoped one (and full access) everywhere.
      *      When no unscoped capability grants reveal (every reveal capability
      *      the key holds is scoped), `pipeline:read` on the same context is
      *      required first, through the same shared refusal, so a scoped
      *      reveal-only key reveals nothing until it may also read the
      *      pipeline in scope (owner decision, review finding 1).
      * No-op for no identity, full access and callers neither check refuses.
      * An unscoped reveal-only key with no pipeline capability is not limited
      * for pipelines (`CallerVisibility.limitedPipelines`), so only the
      * (always granted) reveal check applies to it (D2). */
    private[api] def targetRefusal(
        request: HttpServletRequest,
        pipeline: String,
        config: PipelineConfig,
        protectAction: Option[String]
    ): Unit = {
        val ctx = CatalogOps.scopeContext(config.catalog, config.createdByKeyLabel)
        if (CapabilityCheck.isRestrictedSession(request)) {
            if (!CapabilityCheck.grants(request, "pipeline", "read", ctx))
                throw new DatrisException("Pipeline: " + pipeline + " is not configured in the NoSQL database")
        } else CapabilityCheck.assertKeyScope(request, "pipeline", "read", ctx)
        protectAction.foreach { a =>
            // Owner decision on review finding 1: a reveal granted only by a
            // scoped capability also needs pipeline read on the same pipeline
            // ("may act and may read"). An unscoped reveal keeps D2.
            if (a == "reveal" && !CapabilityCheck.isRestrictedSession(request) && !holdsUnscopedReveal(request))
                CapabilityCheck.assertScope(request, "pipeline", "read", ctx)
            CapabilityCheck.assertScope(request, "protect", a, ctx)
        }
    }

    /** True when reveal is granted by an unscoped capability (`protect:reveal`,
      * `protect:*`, `*:reveal`, `*:*`) among the key's granting capabilities,
      * a legacy key, or no resolved key. Only then is reveal not tied to
      * pipeline read (D2); a key whose reveal capabilities are all scoped is. */
    private def holdsUnscopedReveal(request: HttpServletRequest): Boolean =
        CapabilityCheck.resolvedKey(request) match {
            case None => true
            case Some(rk) => rk.isLegacyFullAccess || rk.effectiveCapabilities.exists(c => c.scope.isEmpty && c.matchesResourceAction("protect", "reveal"))
        }

    /** The field list a suggest or preset call works on, with the pipeline's
      * constraints: the stored source schema when `pipeline` is named, else
      * the caller's `fields` (no constraints). `checkStored` may refuse the
      * stored config before its schema is read. */
    private[api] def resolveFields(
        pipeline: String,
        bodyFields: java.util.List[SchemaField],
        checkStored: ai.datris.model.PipelineConfig => Unit = _ => ()
    ): (List[SchemaField], Set[String], Map[String, String]) =
        if (pipeline != null) {
            val config = PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, pipeline)
            if (config == null)
                throw new DatrisException("Pipeline: " + pipeline + " is not configured in the NoSQL database")
            checkStored(config)
            val sp = if (config.source != null) config.source.schemaProperties else null
            if (sp == null || sp.fields == null || sp.fields.isEmpty)
                throw new DatrisException("Pipeline '" + pipeline + "' has no source schema fields")
            val (keys, dest) = FieldProtectionAdvisor.constraintsOf(config)
            (sp.fields.asScala.toList.filter(_ != null), keys, dest)
        } else if (bodyFields != null && !bodyFields.isEmpty)
            (bodyFields.asScala.toList.filter(_ != null), Set.empty[String], Map.empty[String, String])
        else
            throw new DatrisException("Pass either 'pipeline' (a pipeline name) or 'fields' (an array of {name, type})")

    /** Values per reveal call. */
    val MaxRevealValues = 1000

    /** Decrypt each token for (pipeline, field): a bad one yields `null` in
      * its slot plus `{index, message}` in errors and the rest still reveal.
      * Empty and null inputs pass through unchanged and count as neither
      * revealed nor failed. Returns (values, errors, revealed, failed). */
    private[api] def decryptAll(
        lookup: Int => Array[Byte],
        pipeline: String,
        field: String,
        tokens: Seq[String]
    ): (JsonArray, JsonArray, Int, Int) = {
        val values = new JsonArray()
        val errors = new JsonArray()
        var revealed = 0
        var failed = 0
        tokens.zipWithIndex.foreach { case (token, i) =>
            try {
                val plain = FieldCipher.decrypt(lookup, pipeline, field, token)
                if (plain == null) values.add(JsonNull.INSTANCE) else values.add(plain)
                if (token != null && token.nonEmpty) revealed += 1
            } catch {
                case e: Exception =>
                    values.add(JsonNull.INSTANCE)
                    failed += 1
                    val err = new JsonObject()
                    err.addProperty("index", i)
                    err.addProperty(
                        "message",
                        e match {
                            case d: DatrisException => d.getMessage
                            case _ => "Value could not be revealed"
                        }
                    )
                    errors.add(err)
            }
        }
        (values, errors, revealed, failed)
    }

    /** Defence in depth behind CapabilityInterceptor: reveal decrypts PHI and
      * admin rotates its key, so the controller enforces `protect:<action>`
      * itself and CAPABILITY_ENFORCEMENT=log-only never opens either route.
      * Runs before anything is read. A no-op when the request carries no
      * resolved key (the platform-wide auth-disabled posture).
      *
      * `reveal` is scope-agnostic here: a key holding a scoped
      * `protect:reveal:catalog=X` passes, and its scope is held against the
      * named pipeline by [[targetRefusal]]. Only an unscoped capability or an
      * explicit `protect:reveal:<scope>` counts; a scoped wildcard
      * (`*:*:catalog=X`, `protect:*:catalog=X`) never grants reveal
      * (`Capability.grants`), in either DATRIS_KEY_INERT_SCOPES mode. A key
      * with none is refused through [[CapabilityCheck.assertScope]] with an
      * empty context, which no scoped capability satisfies. `admin` keeps the
      * empty context: rotation is install-wide and a scoped `protect:admin`
      * stays refused. */
    private[api] def requireCapability(request: HttpServletRequest, action: String): Unit =
        if (action != "reveal" || !holdsRevealAnywhere(request))
            CapabilityCheck.assertScope(request, "protect", action, Map.empty)

    /** True when the request's key holds `protect:reveal` in some scope:
      * an unscoped capability covering it, or an APPLIED explicit scoped
      * `protect:reveal:...` (`rk.capabilities`, never the inert ones, so a
      * stored `protect:reveal:catalog=X,collection=y` is refused here before
      * any read in both DATRIS_KEY_INERT_SCOPES modes). True with no resolved
      * key. */
    private def holdsRevealAnywhere(request: HttpServletRequest): Boolean =
        CapabilityCheck.resolvedKey(request) match {
            case None => true
            case Some(rk) =>
                rk.isLegacyFullAccess ||
                rk.effectiveCapabilities.exists(c => c.scope.isEmpty && c.matchesResourceAction("protect", "reveal")) ||
                rk.capabilities.exists(c => c.resource == "protect" && c.action == "reveal")
        }

    /** Boolean form of [[requireCapability]]: true when the request's resolved
      * key holds `protect:<action>`, and true when no resolved key is on the
      * request (auth disabled). */
    private[api] def holdsCapability(request: HttpServletRequest, action: String): Boolean =
        CapabilityCheck.grants(request, "protect", action, Map.empty)

    /** 403 in the CapabilityInterceptor's shape, recorded once as a
      * `security` denied entry (no `protect` entry for a denied call).
      * `required` is the protect action the route needs; `pipeline` and
      * `field` (either may be null) are the names the caller sent, recorded
      * with the detail in the audit row and log only, never in the body.
      * Never a value or a ciphertext. */
    private[api] def denied(
        request: HttpServletRequest,
        e: CapabilityDeniedException,
        required: String,
        pipeline: String,
        field: String
    ): ResponseEntity[String] = {
        // The detail (target scope) goes to the log and audit row only; the
        // body carries the message.
        val detail = Option(e.detail).getOrElse(e.getMessage)
        val names = Seq("pipeline" -> pipeline, "field" -> field).filter(_._2 != null)
        LoggerFactory.getLogger(classOf[FieldProtectionAPIController]).warn(
            "Field protection " + required + " denied: " + detail + names.map { case (k, v) => ", " + k + "=" + v }.mkString
        )
        try AuditLog.denied(request, detail, 403, Some("protect:" + required), Option(pipeline), names)
        catch { case _: Exception => () }
        ResponseEntity.status(HttpStatus.FORBIDDEN).contentType(MediaType.APPLICATION_JSON).body[String](CatalogOps.capabilityDeniedBody(e.getMessage))
    }
}

/** Reveal request body. */
case class RevealRequest(
    pipeline: String = null,
    field: String = null,
    values: java.util.List[String] = null
)

/** Request body — bound the same way ApplyDestTypesRequest is. */
case class SuggestProtectionRequest(
    pipeline: String = null,
    fields: java.util.List[SchemaField] = null
)

/** Preset proposal body: `preset` plus `pipeline` or `fields`. */
case class PresetProtectionRequest(
    preset: String = null,
    pipeline: String = null,
    fields: java.util.List[SchemaField] = null
)
