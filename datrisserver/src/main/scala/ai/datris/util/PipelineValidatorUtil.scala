package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import org.quartz.CronExpression
import org.slf4j.{Logger, LoggerFactory}

import scala.collection.JavaConverters._

object PipelineValidatorUtil {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    /** Substitute well-known placeholder values that AISchemaUtil templates emit
      * (DATABASE_NAME, SCHEMA_NAME) with sensible runtime defaults from DatrisEnvironment.
      * Runs before validate so configs that came from auto-generation are immediately usable.
      *
      * - dbName: null/empty/"DATABASE_NAME" → for a MongoDB block
      *   [[MongoReservedNames.saveDatabase]] (the stored config's database
      *   when `stored`, the stored config of this name, is MongoDB with a
      *   usable name; else `mongodb.database`, or `postgres.database` when
      *   `mongodb.database` fails the naming rule); for any other engine
      *   DatrisEnvironment.current.postgresDatabase
      * - schema: "SCHEMA_NAME" → "public"
      *
      * Table name is intentionally left alone — if it's still "TABLE_NAME" the user
      * forgot to fill it in and validation should reject it.
      */
    def applyDefaults(config: PipelineConfig, stored: => PipelineConfig = null): PipelineConfig = {
        if (config == null || config.destination == null || config.destination.database == null)
            return config

        val db = config.destination.database
        val needsDbName = MongoReservedNames.needsDefault(db.dbName)
        val needsSchema = db.schema == "SCHEMA_NAME"
        if (!needsDbName && !needsSchema) return config

        val newDb = db.copy(
            dbName =
                if (!needsDbName) db.dbName
                else if (db.useMongoDB)
                    MongoReservedNames.saveDatabase(
                        db,
                        DatrisEnvironment.current,
                        Option(stored).flatMap(s => Option(s.destination)).map(_.database).orNull
                    )
                else DatrisEnvironment.current.postgresDatabase,
            schema = if (needsSchema) "public" else db.schema
        )
        config.copy(destination = config.destination.copy(database = newDb))
    }

    /** Refuses an invalid pipeline config. Every refusal leaves as a
      * [[ValidationException]] (still a [[DatrisException]]) carrying the
      * validator's message unchanged, so controllers can answer 400 for a
      * config the caller must fix and keep 500 for real server failures. */
    def validate(config: PipelineConfig): Unit =
        validate(config, () => PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, config.name))

    /** As [[validate]], with the stored config of this name given: `stored`
      * is called at most once, and only when a rule needs it (the object
      * store's existing-pipeline rules, or a field name that is not plain,
      * which is kept when the stored config's same schema has exactly that
      * name: [[ColumnNameRule]]). Null when there is no stored pipeline. */
    def validate(config: PipelineConfig, stored: () => PipelineConfig): Unit = {
        lazy val once = stored()
        asValidation(validateConfig(config, () => once))
    }

    /** Runs `body`, turning a [[DatrisException]] it raises into a
      * [[ValidationException]] with the same message and stack. Anything else
      * (a config-store or secret-store failure surfacing as a plain runtime
      * exception) passes through untouched, so it stays a 500. */
    private[util] def asValidation[T](body: => T): T =
        try body
        catch {
            case v: ValidationException => throw v
            case d: DatrisException =>
                val v = new ValidationException(d.getMessage)
                v.setStackTrace(d.getStackTrace)
                throw v
        }

    private def validateConfig(config: PipelineConfig, stored: () => PipelineConfig): Unit = {
        if (config.name == null)
            throw new DatrisException("pipeline 'name' is not defined in the JSON")
        if (config.name.length > 80)
            throw new DatrisException("pipeline 'name' cannot be greater than 80 characters")

        // Source config
        if (config.source == null)
            throw new DatrisException("pipeline 'source' is not defined in the JSON")
        if (config.source.fileAttributes == null && config.source.databaseAttributes == null)
            throw new DatrisException("Either 'source.fileAttributes' or 'source.databaseAttributes must be defined")

        validateSecretReferences(config)
        validateUnityCatalog(config)
        validateFieldProtection(config)
        validateProvenance(config)

        if (config.source.fileAttributes != null && config.source.fileAttributes.unstructuredAttributes != null)
            validateUnstructured(config)
        else
            validateStructuredAndSemiStructured(config, stored)
    }

    /** Every secret a pipeline names (destination/source credentials and
      * connection secrets, vector store and embedding secrets, the Unity
      * Catalog secret), labelled by its config path. */
    private[util] def secretReferences(config: PipelineConfig): Seq[(String, String)] = {
        val d = Option(config.destination)
        val refs = Seq(
            "unityCatalog.credentialsSecret" -> Option(config.unityCatalog).map(_.credentialsSecret),
            "destination.objectStore.credentialsSecret" -> d.flatMap(x => Option(x.objectStore)).map(_.credentialsSecret),
            "destination.database.credentialsSecret" -> d.flatMap(x => Option(x.database)).map(_.credentialsSecret),
            "destination.qdrant.embeddingSecretName" -> d.flatMap(x => Option(x.qdrant)).map(_.embeddingSecretName),
            "destination.qdrant.qdrantSecretName" -> d.flatMap(x => Option(x.qdrant)).map(_.qdrantSecretName),
            "destination.weaviate.embeddingSecretName" -> d.flatMap(x => Option(x.weaviate)).map(_.embeddingSecretName),
            "destination.weaviate.weaviateSecretName" -> d.flatMap(x => Option(x.weaviate)).map(_.weaviateSecretName),
            "destination.pgvector.embeddingSecretName" -> d.flatMap(x => Option(x.pgvector)).map(_.embeddingSecretName),
            "destination.pgvector.postgresSecretName" -> d.flatMap(x => Option(x.pgvector)).map(_.postgresSecretName),
            "destination.milvus.embeddingSecretName" -> d.flatMap(x => Option(x.milvus)).map(_.embeddingSecretName),
            "destination.milvus.milvusSecretName" -> d.flatMap(x => Option(x.milvus)).map(_.milvusSecretName),
            "destination.chroma.embeddingSecretName" -> d.flatMap(x => Option(x.chroma)).map(_.embeddingSecretName),
            "destination.chroma.chromaSecretName" -> d.flatMap(x => Option(x.chroma)).map(_.chromaSecretName),
            "destination.graph.credentialsSecret" -> d.flatMap(x => Option(x.graph)).map(_.credentialsSecret),
            "source.databaseAttributes.postgresSecretsName" -> Option(config.source).flatMap(s => Option(s.databaseAttributes)).map(_.postgresSecretsName),
            "source.databaseAttributes.mssqlSecretsName" -> Option(config.source).flatMap(s => Option(s.databaseAttributes)).map(_.mssqlSecretsName),
            "source.databaseAttributes.mysqlSecretsName" -> Option(config.source).flatMap(s => Option(s.databaseAttributes)).map(_.mysqlSecretsName)
        )
        refs.flatMap { case (label, v) => v.filter(_ != null).map(label -> _) }
    }

    /** Under PROVENANCE_STRICT, every name in `provenance.fields` must be one
      * of [[ProvenanceStamper.AllFields]]: an unknown name would be silently
      * skipped at run time, so the stamp would not carry what the pipeline
      * asked for. Default mode accepts unknown names (today's behaviour). An
      * XML source with `provenance.stamp` is accepted in both modes: it is
      * exempt and loads unstamped. */
    private[util] def validateProvenance(config: PipelineConfig): Unit = {
        val strict = Option(DatrisEnvironment.values).exists(_.provenanceStrict)
        if (!strict || config == null || config.provenance == null || config.provenance.fields == null) return
        val unknown = config.provenance.fields.asScala.filterNot(f => f != null && ProvenanceStamper.AllFields.contains(f)).distinct
        if (unknown.nonEmpty)
            throw new DatrisException(
                "provenance.fields contains unknown field name(s) " + unknown.map(n => "'" + n + "'").mkString(", ") +
                    " (PROVENANCE_STRICT is on); known fields: " + ProvenanceStamper.AllFields.mkString(", ")
            )
    }

    /** No pipeline may reference a server-managed secret (SecretNames.ServerManaged). */
    private def validateSecretReferences(config: PipelineConfig): Unit =
        secretReferences(config).foreach { case (_, name) =>
            SecretNames.referenceProblem(name).foreach(p => throw new DatrisException(p))
        }

    /** `unityCatalog.enabled` is meaningful for a Databricks destination
      * (metadata push + lineage) and for an object-store Iceberg destination
      * (the table is registered in Unity Catalog, which needs the secret and
      * the UC catalog). Any object-store provider is accepted: registering
      * only records a location. `enabled:false` is accepted anywhere (a
      * harmless leftover). `catalogMode` (object-store Iceberg only) is
      * `register`, `rest` or `managed`; `rest` and `managed` need the register
      * knob on and the same secret + catalog; `managed` also refuses
      * deleteBeforeWrite (the catalog owns the table's files). The managed
      * provider rule (s3, or minio with a custom icebergRestPath secret) needs
      * the secret, so it is a run-time refusal (IcebergRestSession.prepare). */
    private def validateUnityCatalog(config: PipelineConfig): Unit = {
        val uc = config.unityCatalog
        if (uc == null || !uc.enabled) return
        val databricks = config.destination != null && config.destination.database != null &&
            config.destination.database.useDatabricks
        // catalogMode first: Databricks returns early below.
        if (uc.catalogMode != null) {
            if (databricks)
                throw new DatrisException("'unityCatalog.catalogMode' applies to object-store Iceberg destinations only")
            val mode = uc.catalogModeOrDefault
            if (mode != "register" && mode != "rest" && mode != "managed")
                throw new DatrisException("'unityCatalog.catalogMode' must be 'register', 'rest' or 'managed'")
            if ((mode == "rest" || mode == "managed") && !uc.registerOn)
                throw new DatrisException("'unityCatalog.catalogMode: " + mode + "' requires the register knob on")
        }
        if (databricks) return
        val objectStore = if (config.destination != null) config.destination.objectStore else null
        if (objectStore != null) {
            val iceberg = objectStore.fileFormat != null && objectStore.fileFormat.trim.equalsIgnoreCase("iceberg")
            if (!iceberg)
                throw new DatrisException(
                    "'unityCatalog.enabled' on an object store requires fileFormat 'iceberg' (parquet and orc tables cannot be registered)"
                )
            def blank(v: String) = v == null || v.trim.isEmpty
            if (blank(uc.credentialsSecret) || blank(uc.catalog))
                throw new DatrisException(
                    "'unityCatalog.credentialsSecret' and 'unityCatalog.catalog' are required for an object-store Iceberg destination"
                )
            if (uc.managedMode && objectStore.deleteBeforeWrite)
                throw new DatrisException("'deleteBeforeWrite' cannot be combined with catalogMode 'managed': the catalog owns the table's files")
            return
        }
        throw new DatrisException(
            "'unityCatalog.enabled' is only supported for a Databricks destination (destination.database.useDatabricks=true) or an object-store Iceberg destination"
        )
    }

    /** Source fields carrying `protect` (FieldProtection). Refused here, at
      * save, so a pipeline can never silently store plaintext: unknown and
      * reserved (not yet supported: fpe, tokenize) methods, `preserve` outside
      * `mask` or outside last4/domain/year/first3, a string-producing method (encrypt
      * included) on a non-string source or destination field, any method but
      * hmac on a key field (mask and redact would make rows share a key,
      * encrypt's fresh IV per value would split one key into many, drop
      * removes it), and any source that is not delimited or JSON. */
    private def validateFieldProtection(config: PipelineConfig): Unit = {
        // Preset rules run first: a preset applies even when no field has
        // `protect` yet (that is exactly the case it refuses).
        val preset = ProtectionPreset.presetOf(config)
        preset.foreach { p =>
            if (!ProtectionPreset.Presets.contains(p.toLowerCase))
                throw new DatrisException(
                    "Unknown protection.preset '" + p + "' (supported: " + ProtectionPreset.Presets.toList.sorted.mkString(", ") + ")"
                )
        }

        val fa = config.source.fileAttributes
        def notDelimitedOrJson: Boolean = fa != null && (fa.xmlAttributes != null || fa.unstructuredAttributes != null)
        // With a preset the source checks come before the schema: a preset on
        // a pipeline with no source schema is still refused on XML/unstructured.
        preset.foreach { p =>
            if (notDelimitedOrJson) throw new DatrisException("Field protection needs a delimited or JSON source")
            // JSON keys are not schema fields, so the preset could neither
            // enforce nor evolve them: refused rather than silently inert.
            if (ProtectionPreset.nonDelimitedKind(config).contains("json"))
                throw new DatrisException(
                    "Preset '" + p.toLowerCase + "' needs a delimited source: a JSON pipeline's keys are not visible to the preset. " +
                        "List the keys to protect explicitly, or use the proposal endpoint with a field list"
                )
        }

        val sp = config.source.schemaProperties
        if (sp == null || sp.fields == null) return
        val protectedFields = sp.fields.asScala.filter(f => f != null && f.protect != null).toList
        if (protectedFields.isEmpty && preset.isEmpty) return

        if (notDelimitedOrJson)
            throw new DatrisException("Field protection needs a delimited or JSON source")

        val destFields: Map[String, SchemaField] =
            if (config.destination != null && config.destination.schemaProperties != null && config.destination.schemaProperties.fields != null)
                config.destination.schemaProperties.fields.asScala
                    .filter(f => f != null && f.name != null)
                    .map(f => f.name.trim.toLowerCase -> f)
                    .toMap
            else Map.empty

        val keyFields: Set[String] = {
            val db = if (config.destination != null && config.destination.database != null) config.destination.database.keyFields else null
            val os = if (config.destination != null && config.destination.objectStore != null) config.destination.objectStore.keyFields else null
            val graph = if (config.destination != null && config.destination.graph != null) config.destination.graph.keyFields else null
            Seq(db, os, graph).flatMap(ks => Option(ks).map(_.asScala.toList).getOrElse(Nil))
                .filter(_ != null)
                .map(_.trim.toLowerCase)
                .toSet
        }

        def isString(t: String): Boolean = t != null && t.trim.equalsIgnoreCase("string")

        protectedFields.foreach { f =>
            val p = f.protect
            val method = if (p.method == null) "" else p.method.trim.toLowerCase
            if (ProtectionPolicy.Reserved.contains(method))
                throw new DatrisException("Field '" + f.name + "': protect.method '" + method + "' is not yet supported")
            if (!ProtectionPolicy.Methods.contains(method))
                throw new DatrisException(
                    "Field '" + f.name + "': unknown protect.method '" + Option(p.method).getOrElse("") + "' (hmac, mask, redact, drop, encrypt)"
                )
            if (p.preserve != null) {
                if (method != "mask")
                    throw new DatrisException("Field '" + f.name + "': protect.preserve is only valid with method 'mask'")
                if (!ProtectionPolicy.Preserves.contains(p.preserve.trim.toLowerCase))
                    throw new DatrisException(
                        "Field '" + f.name + "': unknown protect.preserve '" + p.preserve + "' (last4, domain, year, first3)"
                    )
            }
            if (f.name != null && keyFields.contains(f.name.trim.toLowerCase)) {
                if (method == "drop")
                    throw new DatrisException("Field '" + f.name + "': protect.method 'drop' cannot remove a keyFields column")
                if (method != "hmac")
                    throw new DatrisException(
                        "Field '" + f.name + "': protect.method '" + method + "' on a keyFields column would make different rows share a key; only hmac keeps rows distinct"
                    )
            }
            if (method != "drop") {
                if (!isString(f.`type`))
                    throw new DatrisException(
                        "Field '" + f.name + "': protect.method '" + method + "' produces a string; the source field type must be 'string'"
                    )
                destFields.get(Option(f.name).map(_.trim.toLowerCase).getOrElse("")).foreach { d =>
                    if (!isString(d.`type`))
                        throw new DatrisException(
                            "Field '" + d.name + "': protect.method '" + method + "' produces a string; the destination field type must be 'string'"
                        )
                }
            }
        }

        preset.foreach { p =>
            ProtectionPreset.missing(config) match {
                case (field, klass) :: rest =>
                    val more =
                        if (rest.isEmpty) ""
                        else " (" + rest.size + " more field" + (if (rest.size == 1) "" else "s") + " also need protection or an exemption)"
                    // A non-string source or destination type only takes drop.
                    val srcType = sp.fields.asScala.find(f => f != null && f.name == field).map(_.`type`).orNull
                    val destType = destFields.get(field.trim.toLowerCase).map(_.`type`).orNull
                    val how =
                        if (!isString(srcType))
                            (if (srcType == null) ". It has no type" else ". Its source type is " + srcType) +
                                ", so only protect method 'drop' applies: drop it or list it under protection.presetExempt"
                        else if (destType != null && !isString(destType))
                            ". Its destination type is " + destType +
                                ", so only protect method 'drop' applies: drop it or list it under protection.presetExempt"
                        else ". Add protect to it or list it under protection.presetExempt"
                    throw new DatrisException(
                        "Preset '" + p.toLowerCase + "': field '" + field + "' looks like " + klass + " and has no protection" + more + how
                    )
                case Nil => ()
            }
        }
    }

    private def validateUnstructured(config: PipelineConfig): Unit = {
        if (config.source.fileAttributes.unstructuredAttributes.fileExtension == null)
            throw new DatrisException("For unstructured files, the 'source.fileAttributes.unstructuredAttributes.fileExtension' cannot be null")
        if (config.destination == null)
            throw new DatrisException("For unstructured files, the 'destination' cannot be null")
        // Scratch results are JSON-lines records; there is no record shape for a
        // PDF or an image, so unstructured sources cannot land in scratch.
        if (config.destination.scratch != null)
            throw new DatrisException(
                "For unstructured files, Live Read (the 'scratch' destination) is not supported (structured and semi-structured sources only); use a vector database or object store destination"
            )
        // A node needs named columns; an unstructured file has none.
        if (config.destination.graph != null)
            throw new DatrisException(
                "For unstructured files, a graph destination is not supported (it loads columns as node properties); use a vector database or object store destination"
            )
        // Unstructured files can go to objectStore or qdrant
        if (
            config.destination.objectStore == null && config.destination.qdrant == null && config.destination.weaviate == null && config.destination
                .pgvector == null && config.destination.milvus == null && config.destination.chroma == null
        )
            throw new DatrisException(
                "For unstructured files, a vector database or object store destination must be defined (objectStore, qdrant, weaviate, pgvector, milvus, or chroma)"
            )
        if (config.destination.objectStore != null && config.destination.objectStore.prefixKey == null)
            throw new DatrisException("For unstructured files with objectStore destination, the 'destination.objectStore.prefixKey' cannot be null")
    }

    private def validateStructuredAndSemiStructured(config: PipelineConfig, stored: () => PipelineConfig): Unit = {
        // Source schema properties
        if (config.source.schemaProperties == null)
            throw new DatrisException("'source.schemaProperties' must be defined")

        // Destination config
        if (config.destination == null)
            throw new DatrisException("The 'destination' section must exist")

        // Destination scratch: a run lands as one JSON-lines object under
        // `_scratch/<pipeline>/` for the caller to read back off the run status.
        // Exclusive — the result is a throwaway answer, not a copy of something
        // also landed elsewhere, and never catalogued or in lineage, so a second
        // destination beside it would be invisible to those views.
        if (config.destination.scratch != null) {
            val others = Seq(
                config.destination.database,
                config.destination.objectStore,
                config.destination.restEndpoint,
                config.destination.kafka,
                config.destination.activeMQ,
                config.destination.qdrant,
                config.destination.weaviate,
                config.destination.pgvector,
                config.destination.milvus,
                config.destination.chroma,
                config.destination.graph
            )
            if (others.exists(_ != null))
                throw new DatrisException("A Live Read (scratch) destination cannot be combined with any other destination")
        }

        // Used to determine if keyFields exist in the schema properties
        val schemaFieldNames = {
            if (config.destination.schemaProperties != null)
                config.destination.schemaProperties.fields.asScala.map(_.name)
            else
                config.source.schemaProperties.fields.asScala.map(_.name)
        }

        // Source database attributes
        if (config.source.databaseAttributes != null) {
            if (config.source.databaseAttributes.`type` == null)
                throw new DatrisException("If 'source.databaseAttributes' is defined, the 'type' field must also be defined")
            if (
                config.source.databaseAttributes.`type`.compareToIgnoreCase("postgres") != 0 &&
                config.source.databaseAttributes.`type`.compareToIgnoreCase("mssql") != 0 &&
                config.source.databaseAttributes.`type`.compareToIgnoreCase("mysql") != 0
            ) {
                throw new DatrisException("The only supported 'databaseAttributes.type's are currently 'postgres', 'mysql' and 'mssql'")
            }
            if (config.source.databaseAttributes.`type`.compareToIgnoreCase("postgres") == 0) {
                if (config.source.databaseAttributes.postgresSecretsName == null)
                    throw new DatrisException("If 'source.databaseAttributes' is defined, the 'postgresSecretsName' field must also be defined")
            }
            if (config.source.databaseAttributes.`type`.compareToIgnoreCase("mssql") == 0) {
                if (config.source.databaseAttributes.mssqlSecretsName == null)
                    throw new DatrisException("If 'source.databaseAttributes' is defined, the 'mssqlSecretsName' field must also be defined")
            }
            if (config.source.databaseAttributes.`type`.compareToIgnoreCase("mysql") == 0) {
                if (config.source.databaseAttributes.mysqlSecretsName == null)
                    throw new DatrisException("If 'source.databaseAttributes' is defined, the 'mysqlSecretsName' field must also be defined")
            }
            if (config.source.databaseAttributes.cronExpression == null)
                throw new DatrisException("If 'source.databaseAttributes' is defined, the 'cronExpression' field must also be defined")
            if (!CronExpression.isValidExpression(config.source.databaseAttributes.cronExpression))
                throw new DatrisException("If 'source.databaseAttributes.cronExpression' is invalid: " + config.source.databaseAttributes.cronExpression)

            if (config.source.databaseAttributes.sqlOverride == null) {
                if (config.source.databaseAttributes.table == null)
                    throw new DatrisException("If 'source.databaseAttributes' is defined, the 'table' field must also be defined")
                if (config.source.databaseAttributes.timestampFieldName == null)
                    throw new DatrisException("If 'source.databaseAttributes' is defined, 'timestampFieldName' must also be defined")
            }
        }

        // Preprocessor
        if (config.preprocessor != null) {
            if (config.preprocessor.endpoint == null)
                throw new DatrisException("If 'preprocessor' is defined, the 'endpoint' must be defined")
        }

        // Data quality
        if (config.dataQuality != null) {
            if (config.dataQuality.validateFileHeader && config.source.fileAttributes != null && config.source.fileAttributes.csvAttributes == null)
                throw new DatrisException("In the 'dataQuality' section, 'validateFileHeader' = true is only valid for delimited (CSV) files")
            if (config.dataQuality.validationSchema != null) {
                if (
                    config.source.fileAttributes != null && config.source.fileAttributes.jsonAttributes == null && config.source.fileAttributes.xmlAttributes == null
                )
                    throw new DatrisException("In the 'dataQuality' section, 'validationSchema' is only valid for JSON or XML files")
            }
        }

        // Transformation
        if (config.transformation != null) {
            if (
                config.source.fileAttributes != null &&
                config.source.fileAttributes.csvAttributes == null &&
                config.source.fileAttributes.jsonAttributes == null &&
                config.source.fileAttributes.xmlAttributes == null
            )
                throw new DatrisException("A 'transformation' section is only supported for CSV, JSON, and XML files")
            if (config.transformation.rowFunctions != null) {
                config.transformation.rowFunctions.forEach(function => {
                    if (function.function.compareToIgnoreCase("javascript") != 0 && function.function.compareToIgnoreCase("restEndpoint") != 0)
                        throw new DatrisException("For the 'transformation.rowFunctions' section, only 'javascript' and 'restEndpoint' functions are supported")
                    if (function.parameters == null || function.parameters.isEmpty)
                        throw new DatrisException("For the 'transformation.rowFunctions' section, parameters are required")
                })
            }
        }

        // Destination object store
        if (config.destination.objectStore != null) {
            if (config.source.fileAttributes != null && config.source.fileAttributes.csvAttributes == null)
                throw new DatrisException("A destination of 'objectStore' is only supported for CSV files")
            if (config.destination.objectStore.prefixKey == null)
                throw new DatrisException("If the 'destination.objectStore' section is defined, the 'destination.objectStore.prefixKey' must be defined")
            if (config.destination.objectStore.partitionBy != null) {
                config.destination.objectStore.partitionBy.forEach(field => {
                    if (!schemaFieldNames.contains(field))
                        throw new DatrisException("'partitionBy' field name: " + field + " is not in the schema properties for this pipeline")
                    // A column kept from schema evolution may hold any
                    // character; a partition directory is named after the
                    // column, so a partition field stays a plain name.
                    if (!ColumnNameRule.plain(field))
                        throw new DatrisException("'partitionBy' field name: " + field + " is invalid.  Valid characters are a-z, 0-9 and _")
                })
            }
            if (config.destination.objectStore.fileFormat != null) {
                if (
                    config.destination.objectStore.fileFormat.compareTo("parquet") != 0 && config.destination.objectStore.fileFormat.compareTo("orc") != 0 &&
                    config.destination.objectStore.fileFormat.compareTo("iceberg") != 0
                )
                    throw new DatrisException("If the 'destination.objectStore.fileFormat' is defined, it must be 'parquet', 'orc' or 'iceberg'")
            }

            // Iceberg-only rules: merge needs keyFields present in the destination
            // schema; keyFields mean nothing outside merge; Iceberg commits are
            // already atomic so a temporary-location write would imply behaviour
            // that does not exist. These run BEFORE the existing-pipeline lookup.
            val isIceberg = config.destination.objectStore.fileFormat != null && config.destination.objectStore.fileFormat.compareTo("iceberg") == 0
            val writeMode = if (config.destination.objectStore.writeMode != null) config.destination.objectStore.writeMode.trim.toLowerCase else null
            val objectStoreKeyFields = config.destination.objectStore.keyFields
            if (writeMode != null && writeMode.compareTo("merge") == 0) {
                if (!isIceberg)
                    throw new DatrisException("'destination.objectStore.writeMode' of 'merge' requires 'fileFormat' to be 'iceberg'")
                if (objectStoreKeyFields == null || objectStoreKeyFields.isEmpty)
                    throw new DatrisException(
                        "'destination.objectStore.writeMode' of 'merge' requires a non-empty 'destination.objectStore.keyFields' (the MERGE ON columns)"
                    )
                objectStoreKeyFields.forEach(field => {
                    if (!schemaFieldNames.contains(field))
                        throw new DatrisException("'keyFields' field name: " + field + " is not in the schema properties for this pipeline")
                })
            } else if (objectStoreKeyFields != null && !objectStoreKeyFields.isEmpty) {
                throw new DatrisException("'destination.objectStore.keyFields' only applies to writeMode=merge")
            }
            if (isIceberg && config.destination.objectStore.writeToTemporaryLocation)
                throw new DatrisException(
                    "'destination.objectStore.writeToTemporaryLocation' is not supported when 'fileFormat' is 'iceberg' (Iceberg commits are already atomic)"
                )

            // Provider must be 'minio' (default) or 's3'.
            val provider = if (config.destination.objectStore.provider != null) config.destination.objectStore.provider.toLowerCase else "minio"
            if (provider.compareTo("minio") != 0 && provider.compareTo("s3") != 0)
                throw new DatrisException("'destination.objectStore.provider' must be either 'minio' or 's3'")

            // S3-specific config-level checks. Region lives in the credentials
            // secret, not the pipeline config — CredentialResolver surfaces the
            // missing-region error at resolve time with a clear message, so we
            // do not check it here.
            if (provider.compareTo("s3") == 0) {
                if (config.destination.objectStore.destinationBucketOverride == null)
                    throw new DatrisException(
                        "When 'destination.objectStore.provider' is 's3', 'destinationBucketOverride' is required (no global default S3 bucket exists)"
                    )
                if (config.destination.objectStore.endpoint != null && config.destination.objectStore.endpoint.toLowerCase.startsWith("http://"))
                    throw new DatrisException(
                        "When 'destination.objectStore.provider' is 's3', the 'endpoint' must use https:// (got: " + config.destination.objectStore.endpoint + ")"
                    )
                // A user-supplied S3 endpoint aims the server's own S3A client
                // at whatever host it names, so it goes through the same SSRF
                // guard as tap HTTP. provider=minio is the operator's global
                // endpoint, not user-supplied, and is deliberately not checked.
                if (config.destination.objectStore.endpoint != null && config.destination.objectStore.endpoint.nonEmpty)
                    SsrfGuard.assertAllowed(config.destination.objectStore.endpoint)
            }

            // A provider=minio override targets the built-in MinIO with the
            // global root credentials, so any pipeline could reach another
            // environment's bucket. When DATRIS_OBJECTSTORE_BUCKET_ALLOWLIST is
            // set, only listed buckets (plus the environment default) pass; when
            // it is unset, behaviour is unchanged and we recommend it once per
            // save. provider=s3 is the customer's own bucket and is exempt.
            // Runs BEFORE the existing-pipeline lookup.
            if (provider.compareTo("minio") == 0 && config.destination.objectStore.destinationBucketOverride != null) {
                val bucket = config.destination.objectStore.destinationBucketOverride
                if (ObjectStoreSpark.bucketAllowlist.isDefined) {
                    if (!ObjectStoreSpark.bucketAllowed(bucket))
                        throw new DatrisException(ObjectStoreSpark.bucketNotAllowedMessage(bucket))
                } else
                    logger.warn(
                        "Pipeline '" + config.name + "' uses destinationBucketOverride '" + bucket + "' on the built-in MinIO with no " +
                            ObjectStoreSpark.BucketAllowlistVariable + " set; set it to restrict which buckets pipelines may target"
                    )
            }

            // Get the existing configuration
            val existingConfig = stored()
            if (existingConfig != null) {
                if (existingConfig.destination.objectStore != null) {
                    // Only adding or removing the field itself is refused. An
                    // empty list is no partitioning, so null <-> [] is no change;
                    // a list to or from [] is accepted (the save warns, see
                    // PipelineAPIController.partitionChangeNote).
                    val before = existingConfig.destination.objectStore.partitionBy
                    val after = config.destination.objectStore.partitionBy
                    if (isPartitioned(before) && after == null)
                        throw new DatrisException(
                            "Cannot change an existing object store pipeline from partitioned to not partitioned. Delete all S3 data for this pipeline first and then re-register"
                        )
                    if (before == null && isPartitioned(after))
                        throw new DatrisException(
                            "Cannot change an existing object store pipeline from no partition to partitioned. Delete all S3 data for this pipeline first and then re-register"
                        )
                    checkIcebergFormatFlip(existingConfig.destination.objectStore, config.destination.objectStore)
                }
            }
        }

        // Destination database
        if (config.destination.database != null) {
            if (config.destination.database.dbName == null)
                throw new DatrisException("If the 'destination.database' section is defined, the 'destination.database.dbName' must be defined")
            if (!config.destination.database.useMongoDB && config.destination.database.schema == null)
                throw new DatrisException("If the 'destination.database' section is defined, the 'destination.database.schema' must be defined")
            if (config.destination.database.table == null)
                throw new DatrisException("If the 'destination.database' section is defined, the 'destination.database.table' must be defined")

            // SECURITY: these identifiers are interpolated into DDL/DML by the
            // SQL loaders (PostgresLoader et al.), not bound as parameters, so
            // an unvalidated value like `public; DROP TABLE x; --` would be
            // second-order SQL injection against the destination. Restrict them
            // to the same safe identifier charset the schema columns already use.
            validateSqlIdentifier(config.destination.database.dbName, "destination.database.dbName")
            if (!config.destination.database.useMongoDB) {
                validateSqlIdentifier(config.destination.database.schema, "destination.database.schema")
                validateSqlIdentifier(config.destination.database.table, "destination.database.table")
                // Databricks: a blank warehouse means "use the secret's", not an error.
                val blankDatabricksWarehouse =
                    config.destination.database.useDatabricks && Option(config.destination.database.warehouse).forall(_.trim.isEmpty)
                if (config.destination.database.warehouse != null && !blankDatabricksWarehouse)
                    validateSqlIdentifier(config.destination.database.warehouse, "destination.database.warehouse")
            }
            // COPY options legitimately hold SQL option syntax (FORMAT csv,
            // DELIMITER ',', FORCE_NULL (col), ...) so they can't be charset-
            // restricted, but they must not carry a statement separator that
            // would let them stack a second command after the COPY clause.
            if (config.destination.database.options != null) {
                config.destination.database.options.asScala.foreach { opt =>
                    if (opt != null && opt.contains(";"))
                        throw new DatrisException("destination.database.options entries must not contain ';'")
                }
            }
            // MongoDB is exempt from the schema-membership rule: it stores each record
            // as a whole `_json` document and MongoDBLoader.upsertJSON matches key
            // fields INSIDE the document, so the keys legitimately never appear as
            // schema columns (a JSON→Mongo pipeline's schema is just `_json`).
            // Requiring membership here made Mongo upsert impossible to configure
            // even though the loader fully supports it.
            if (config.destination.database.keyFields != null && !config.destination.database.useMongoDB) {
                config.destination.database.keyFields.forEach(field => {
                    if (!schemaFieldNames.contains(field))
                        throw new DatrisException("Key field: " + field + " is not in the schema properties for this pipeline")
                })
            }

            // Exactly one engine: the flags share dbName/schema/table/warehouse,
            // whose meanings differ per engine, and JobRunner dispatches each
            // flag independently — two flags true would run two loaders against
            // the same destination block.
            val engineFlags = Seq(
                config.destination.database.usePostgres,
                config.destination.database.useMongoDB,
                config.destination.database.useSnowflake,
                config.destination.database.useDatabricks,
                config.destination.database.useSqlServer
            ).count(identity)
            if (engineFlags != 1) {
                throw new DatrisException(
                    "For the 'destination.database' section, you must select exactly one of usePostgres, useMongoDB, useSnowflake, useDatabricks, or useSqlServer" +
                        (if (engineFlags > 1) " — multiple are currently set" else "")
                )
            }

            if (config.destination.database.useSnowflake) {
                if (config.destination.database.credentialsSecret == null)
                    throw new DatrisException(
                        "When 'destination.database.useSnowflake' is true, 'credentialsSecret' is required — the name of a Platform secret holding 'account', 'user', and 'privateKey' (or 'password'). Create it on Configuration → Secrets → Platform"
                    )
                if (config.destination.database.warehouse == null)
                    throw new DatrisException(
                        "When 'destination.database.useSnowflake' is true, 'warehouse' is required — the Snowflake virtual warehouse that runs the load"
                    )
            }

            if (config.destination.database.useDatabricks) {
                if (config.destination.database.credentialsSecret == null)
                    throw new DatrisException(
                        "When 'destination.database.useDatabricks' is true, 'credentialsSecret' is required — the name of a Platform secret holding 'host', plus 'clientId'/'clientSecret' (service principal OAuth) or 'token' (personal access token). Create it on Configuration → Secrets → Platform"
                    )
                // 'warehouse' is optional: when blank it resolves at connection time
                // from the secret's 'warehouse' field (DatabricksWarehouse.effective).
                // Validation never reads Vault, so a missing value surfaces there.
            }

            // SQL Server: no source-type gate (JSON/XML land as one _json/_xml
            // column, as with Postgres). Which fields the secret needs depends
            // on its authMethod; validation never reads Vault, so an incomplete
            // secret surfaces at connection time (CredentialResolver).
            if (config.destination.database.useSqlServer) {
                if (config.destination.database.credentialsSecret == null || config.destination.database.credentialsSecret.trim.isEmpty)
                    throw new DatrisException(
                        "When 'destination.database.useSqlServer' is true, 'credentialsSecret' is required — the name of a Platform secret holding 'host' plus the fields its 'authMethod' needs (sql, the default: 'user' and 'password'). Create it on Configuration → Secrets → Platform"
                    )
            }
        }

        // Destination graph
        if (config.destination.graph != null)
            validateGraph(config, schemaFieldNames)

        // Destination Kafka
        if (config.destination.kafka != null) {
            if (config.destination.kafka.topic == null)
                throw new DatrisException("If the 'destination.kafka' section is defined, the 'topic' must be defined")
            if (config.destination.kafka.keyField != null) {
                if (!schemaFieldNames.map(_.toLowerCase).contains(config.destination.kafka.keyField.toLowerCase))
                    throw new DatrisException(
                        "destination.kafka.keyField '" + config.destination.kafka.keyField + "' is not in the schema properties for this pipeline"
                    )
            }
        }

        // Destination ActiveMQ
        if (config.destination.activeMQ != null) {
            if (config.destination.activeMQ.queueName == null)
                throw new DatrisException("If the 'destination.activeMQ' section is defined, the 'queueName' must be defined")
        }

        // Destination RestEndpoint
        if (config.destination.restEndpoint != null) {
            if (config.destination.restEndpoint.endpoint == null)
                throw new DatrisException("If the 'destination.restEndpoint' section is defined, the 'endpoint' must be defined")
        }

        // Validate semi-structured (JSON, XML)
        if (config.source.fileAttributes != null && (config.source.fileAttributes.jsonAttributes != null || config.source.fileAttributes.xmlAttributes != null))
            validateSemiStructured(config)

        // Validate columns
        validateColumns(sourceSchema = true, config, stored)
        if (config.destination.schemaProperties != null)
            validateColumns(sourceSchema = false, config, stored)
    }

    /** `destination.graph`. Labels, relationship types and key names become
      * Cypher text, so each must pass [[GraphIdentifiers.require]]. Column
      * names are compared without case: the save lower-cases both sides
      * ([[modify]]). Vault is never read here; an incomplete secret surfaces
      * at connection time (CredentialResolver.resolveGraph). */
    private def validateGraph(config: PipelineConfig, schemaFieldNames: Seq[String]): Unit = {
        val graph = config.destination.graph
        val at = "destination.graph."
        val columns = schemaFieldNames.filter(_ != null).map(_.toLowerCase)
        def requireColumn(name: String, path: String): Unit =
            if (name == null || !columns.contains(name.toLowerCase))
                throw new DatrisException("'" + path + "' names '" + Option(name).getOrElse("") + "', which is not in the schema properties for this pipeline")

        if (graph.credentialsSecret == null || graph.credentialsSecret.trim.isEmpty)
            throw new DatrisException(
                "If the 'destination.graph' section is defined, 'destination.graph.credentialsSecret' is required: the name of a Platform secret holding 'uri', plus 'user' and 'password' unless the server has authentication off. Create it on Configuration → Secrets → Platform"
            )
        GraphIdentifiers.require(graph.label, at + "label")

        val fa = config.source.fileAttributes
        if ((fa != null && (fa.jsonAttributes != null || fa.xmlAttributes != null)) || columns.exists(c => c == "_json" || c == "_xml"))
            throw new DatrisException(
                "A graph destination needs columns to use as node properties; a JSON or XML document lands as one field. Use a delimited (CSV) source with a column schema"
            )
        columns.find(GraphIdentifiers.isReservedProperty).foreach(c =>
            throw new DatrisException("Column name '" + c + "' is reserved: a graph destination sets that property on every node it writes. Rename the column")
        )

        val keyFields = Option(graph.keyFields).map(_.asScala.toList).getOrElse(Nil)
        keyFields.foreach { k =>
            GraphIdentifiers.require(k, at + "keyFields")
            requireColumn(k, at + "keyFields")
        }
        if (keyFields.map(_.toLowerCase).distinct.size != keyFields.size)
            throw new DatrisException("'" + at + "keyFields' names the same column more than once")

        val relationships = Option(graph.relationships).map(_.asScala.toList).getOrElse(Nil)
        if (relationships.nonEmpty && keyFields.isEmpty)
            throw new DatrisException(
                "'destination.graph.relationships' requires 'destination.graph.keyFields': a relationship starts at the node with the row's key"
            )
        relationships.zipWithIndex.foreach { case (r, i) =>
            val rel = at + "relationships[" + i + "]"
            if (r == null) throw new DatrisException("'" + rel + "' must not be null")
            GraphIdentifiers.require(r.`type`, rel + ".type")
            GraphIdentifiers.require(r.targetLabel, rel + ".targetLabel")
            GraphIdentifiers.require(r.targetKeyField, rel + ".targetKeyField")
            requireColumn(r.sourceField, rel + ".sourceField")
            if (r.direction != null && r.direction != "out" && r.direction != "in")
                throw new DatrisException("'" + rel + ".direction' must be 'out' or 'in' (got '" + r.direction + "')")
        }
    }

    /** SQL identifiers (db/schema/table/warehouse names) are interpolated into
      * loader SQL rather than bound as parameters, so they must be constrained
      * to a safe charset to prevent injection. Matches the column-name rule:
      * letters, digits, and underscore only. */
    private[util] def validateSqlIdentifier(value: String, label: String): Unit = {
        if (value == null || value.isEmpty)
            throw new DatrisException("'" + label + "' must not be empty")
        if (!value.matches("[A-Za-z0-9_]+"))
            throw new DatrisException(
                "'" + label + "' value '" + value + "' is invalid. Valid characters are a-z, A-Z, 0-9 and _"
            )
    }

    /** A partitionBy list partitions only when it names at least one column; null
      * and an empty list both mean unpartitioned.
      */
    private def isPartitioned(partitionBy: java.util.List[String]): Boolean =
        partitionBy != null && !partitionBy.isEmpty

    /** Iceberg tables carry metadata that plain parquet and orc layouts do not (and
      * vice versa), so flipping an existing pipeline's fileFormat to or from
      * 'iceberg' needs a clean prefix: reject unless deleteBeforeWrite is set.
      * parquet<->orc flips are untouched. Package-private so the spec can reach
      * it without the config-DB lookup that guards its call site.
      */
    private[util] def checkIcebergFormatFlip(existing: ObjectStore, updated: ObjectStore): Unit = {
        val existingIsIceberg = existing.fileFormat != null && existing.fileFormat.compareTo("iceberg") == 0
        val updatedIsIceberg = updated.fileFormat != null && updated.fileFormat.compareTo("iceberg") == 0
        if (existingIsIceberg != updatedIsIceberg && !updated.deleteBeforeWrite)
            throw new DatrisException(
                "Cannot change an existing object store pipeline " + (if (updatedIsIceberg) "to" else "from") +
                    " the 'iceberg' file format. Set 'deleteBeforeWrite' to true (or delete all S3 data for this pipeline first and then re-register)"
            )
    }

    private def validateColumns(sourceSchema: Boolean, config: PipelineConfig, stored: () => PipelineConfig): Unit = {
        val fields = {
            if (sourceSchema)
                config.source.schemaProperties.fields
            else
                config.destination.schemaProperties.fields
        }

        if (fields != null) {
            val fieldNames = fields.asScala.map(_.name).filter(_ != null).map(_.toLowerCase)
            val duplicates = fieldNames.groupBy(identity).collect { case (name, occurrences) if occurrences.size > 1 => name }
            if (duplicates.nonEmpty)
                throw new DatrisException(
                    "Duplicate field name(s) found in " + (if (sourceSchema) "source" else "destination") + " schema: " + duplicates.mkString(", ")
                )

            fields.asScala.foreach(field => {
                if (field.name == null)
                    throw new DatrisException("Column name cannot be null")
                // A name that is not plain is kept only when the stored
                // pipeline has exactly that name in this schema (ColumnNameRule).
                ColumnNameRule.saveProblem(field.name, config, stored, sourceSchema).foreach(p => throw new DatrisException(p))
                if (
                    field.`type` == null ||
                    (
                        field.`type`.compareToIgnoreCase("boolean") != 0 &&
                            field.`type`.compareToIgnoreCase("int") != 0 &&
                            field.`type`.compareToIgnoreCase("tinyint") != 0 &&
                            field.`type`.compareToIgnoreCase("smallint") != 0 &&
                            field.`type`.compareToIgnoreCase("bigint") != 0 &&
                            field.`type`.compareToIgnoreCase("float") != 0 &&
                            field.`type`.compareToIgnoreCase("double") != 0 &&
                            !field.`type`.toLowerCase.startsWith("decimal(") &&
                            field.`type`.compareToIgnoreCase("string") != 0 &&
                            !field.`type`.toLowerCase.startsWith("varchar(") &&
                            !field.`type`.toLowerCase.startsWith("char(") &&
                            field.`type`.compareToIgnoreCase("date") != 0 &&
                            field.`type`.compareToIgnoreCase("timestamp") != 0
                    )
                ) {
                    throw new DatrisException(
                        "Invalid field type passed: " + field.`type` + ", supported types include boolean, int, tinyint, smallint, bigint, float, double, decimal(?,?), string, varchar(?), char(?), date, and timestamp"
                    )
                }
            })
        }
    }

    private def validateSemiStructured(config: PipelineConfig): Unit = {
        val message =
            "For JSON and XML pipelines, the source schema must have only one field named '_json' or '_xml' according to the source file type, with a field type of 'string'"
        // A JSON source may also list fields that carry `protect`: they name
        // the top-level keys FieldProtection rewrites (and strips from the
        // in-memory schemas after the stage, so loaders still see only `_json`).
        val isJson = config.source.fileAttributes != null && config.source.fileAttributes.jsonAttributes != null
        val docFields = config.source.schemaProperties.fields.asScala.toList
            .filterNot(f => isJson && f != null && f.protect != null)
        if (docFields.size != 1)
            throw new DatrisException(message)
        if (docFields.head.`type` == null || docFields.head.`type`.compareToIgnoreCase("string") != 0)
            throw new DatrisException(message)
        if (isJson) {
            if (docFields.head.name.compareToIgnoreCase("_json") != 0)
                throw new DatrisException(message)
        }
        if (config.source.fileAttributes != null && config.source.fileAttributes.xmlAttributes != null) {
            if (docFields.head.name.compareToIgnoreCase("_xml") != 0)
                throw new DatrisException(message)
        }

        if (config.destination.schemaProperties != null) {
            val message =
                "For JSON and XML pipelines, the destination schema must have only one field named '_json' or '_xml' according to the source file type, with a field type of 'string'"
            if (config.destination.schemaProperties.fields.size != 1)
                throw new DatrisException(message)
            if (config.destination.schemaProperties.fields.get(0).`type`.compareToIgnoreCase("string") != 0)
                throw new DatrisException(message)
            if (config.source.fileAttributes != null && config.source.fileAttributes.jsonAttributes != null) {
                if (config.destination.schemaProperties.fields.get(0).name.compareToIgnoreCase("_json") != 0)
                    throw new DatrisException(message)
            }
            if (config.source.fileAttributes != null && config.source.fileAttributes.xmlAttributes != null) {
                if (config.destination.schemaProperties.fields.get(0).name.compareToIgnoreCase("_xml") != 0)
                    throw new DatrisException(message)
            }
        }
    }

    /** A field type lower-cased (Locale.ROOT, so `INT` stays `int` under
      * any default locale); a null type stays null, so the save's type
      * rule (`PipelineAPIController.columnTypeRefusal`) answers it with a 400
      * on a pipeline type the validator does not check. */
    private def lowerOrNull(t: String): String = if (t == null) null else t.toLowerCase(java.util.Locale.ROOT)

    def modify(config: PipelineConfig): PipelineConfig = {
        val sourceSchemaProperties = {
            if (config.source.schemaProperties != null) {
                val fields =
                    config.source.schemaProperties.fields.asScala.map(field => SchemaField(field.name.toLowerCase, lowerOrNull(field.`type`), field.protect))
                        .toList.asJava
                SchemaProperties(config.source.schemaProperties.dbName, fields)
            } else
                null
        }

        val destinationSchemaProperties = {
            if (config.destination.schemaProperties != null) {
                // For JSON or XML fields, define 1 field as a string
                if (config.source.fileAttributes != null && config.source.fileAttributes.jsonAttributes != null) {
                    val fields = List(SchemaField("_json", "string")).asJava
                    SchemaProperties(config.destination.schemaProperties.dbName, fields)
                } else if (config.source.fileAttributes != null && config.source.fileAttributes.xmlAttributes != null) {
                    val fields = List(SchemaField("_xml", "string")).asJava
                    SchemaProperties(config.destination.schemaProperties.dbName, fields)
                } else {
                    val fields =
                        config.destination.schemaProperties.fields.asScala.map(field => SchemaField(field.name.toLowerCase, lowerOrNull(field.`type`))).toList.asJava
                    SchemaProperties(config.destination.schemaProperties.dbName, fields)
                }
            } else {
                null
            }
        }

        val objectStore = {
            if (config.destination.objectStore == null)
                null
            else {
                val partitionBy = {
                    if (config.destination.objectStore.partitionBy != null)
                        config.destination.objectStore.partitionBy.asScala.map(_.toLowerCase).toList.asJava
                    else
                        null
                }
                val keyFields = {
                    if (config.destination.objectStore.keyFields != null)
                        config.destination.objectStore.keyFields.asScala.map(_.toLowerCase).toList.asJava
                    else
                        null
                }
                val fileFormat = {
                    if (config.source.fileAttributes != null && config.source.fileAttributes.unstructuredAttributes != null)
                        null
                    else if (config.destination.objectStore.fileFormat != null)
                        config.destination.objectStore.fileFormat
                    else
                        "parquet" // default output file format
                }
                val destinationBucketOverride = {
                    if (config.destination.objectStore.destinationBucketOverride != null)
                        config.destination.objectStore.destinationBucketOverride
                    else
                        null
                }
                config.destination.objectStore.copy(
                    prefixKey = config.destination.objectStore.prefixKey.toLowerCase,
                    partitionBy = partitionBy,
                    keyFields = keyFields,
                    fileFormat = fileFormat,
                    destinationBucketOverride = destinationBucketOverride
                )
            }
        }

        val database = {
            // Key fields must be lower case
            if (config.destination.database != null) {
                val fields = {
                    if (config.destination.database.keyFields != null)
                        config.destination.database.keyFields.asScala.map(_.toLowerCase).toList.asJava
                    else
                        null
                }
                config.destination.database.copy(keyFields = fields)
            } else
                null
        }

        // The columns a graph block names follow the schema's lower case. Label,
        // type, targetLabel and targetKeyField are graph names, which are
        // case-sensitive, and stay as sent.
        val graph = {
            val g = config.destination.graph
            if (g == null) null
            else
                g.copy(
                    keyFields = if (g.keyFields == null) null else g.keyFields.asScala.map(_.toLowerCase).toList.asJava,
                    relationships =
                        if (g.relationships == null) null
                        else g.relationships.asScala.map(r => r.copy(sourceField = r.sourceField.toLowerCase)).toList.asJava
                )
        }

        val fileAttributes = {
            // If we have database attributes, automatically enforce the file attributes
            if (config.source.databaseAttributes != null) {
                val delimiter = {
                    if (config.source.databaseAttributes.outputDelimiter != null)
                        config.source.databaseAttributes.outputDelimiter
                    else
                        ","
                }
                val csvAttributes = CsvAttributes(
                    delimiter = delimiter,
                    header = false,
                    "UTF-8"
                )
                FileAttributes(csvAttributes, null, null, null, null, null)
            } else
                config.source.fileAttributes
        }

        val source = config.source.copy(schemaProperties = sourceSchemaProperties, fileAttributes = fileAttributes)
        // copy(), not a positional rebuild: only the normalised fields change and
        // every other destination field (scratch, authoritative, anything added
        // later) passes through untouched. The positional form silently dropped
        // `scratch`, so a REST-created scratch pipeline persisted as
        // `"destination":{}` and ran with no loader at all.
        val destination = config.destination.copy(
            schemaProperties = destinationSchemaProperties,
            database = database,
            objectStore = objectStore,
            graph = graph
        )

        config.copy(source = source, destination = destination)
    }
}
