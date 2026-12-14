package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{CsvAttributes, DatrisEnvironment, PipelineConfig, PipelineMetadata, DatrisException, SchemaField, StagedFormat, StagedPayload}
import ai.datris.model.Data
import org.slf4j.{Logger, LoggerFactory}

import org.apache.commons.csv.{CSVFormat, CSVParser}

import java.io.{BufferedReader, InputStream, InputStreamReader, StringReader, Writer}
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import scala.collection.JavaConverters._

object DataUtil {
    private val logger: Logger = LoggerFactory.getLogger(DataUtil.getClass)

    /**
     * Merge newly detected columns into a destination field list. Names match
     * case-insensitively after trimming; an existing entry (and its declared
     * type) is kept untouched; new names are appended in order; a duplicate
     * already inside `existing` is dropped (first occurrence wins).
     */
    private[datris] def mergeDestFields(existing: List[SchemaField], added: List[SchemaField]): List[SchemaField] = {
        def key(f: SchemaField): String = Option(f.name).map(_.trim.toLowerCase).getOrElse("")
        val seen = scala.collection.mutable.LinkedHashSet[String]()
        val out = scala.collection.mutable.ListBuffer[SchemaField]()
        (existing ++ added).foreach { f =>
            if (seen.add(key(f))) out += f
        }
        out.toList
    }

    /** The destination schema with duplicate names removed (first entry
      * wins), and the names of the removed columns (empty when none). The
      * caller reports the repair once it is persisted. */
    private def repairDestDuplicates(config: PipelineConfig): (PipelineConfig, List[String]) = {
        if (config.destination == null || config.destination.schemaProperties == null || config.destination.schemaProperties.fields == null)
            return (config, Nil)
        val existing = config.destination.schemaProperties.fields.asScala.toList
        val deduped = mergeDestFields(existing, Nil)
        if (deduped.size == existing.size) return (config, Nil)
        val removed = existing.diff(deduped).map(_.name).distinct
        val schema = config.destination.schemaProperties.copy(fields = new java.util.ArrayList[SchemaField](deduped.asJava))
        (config.copy(destination = config.destination.copy(schemaProperties = schema)), removed)
    }

    private def reportRepair(config: PipelineConfig, removed: List[String], statusUtil: StatusUtil): Unit =
        if (removed.nonEmpty) {
            logger.info("Schema evolution: removed duplicate destination column(s) [" + removed.mkString(", ") + "] from pipeline " + config.name)
            statusUtil.info("processing", "Schema evolution: removed duplicate destination column(s) [" + removed.mkString(", ") + "]; the first entry is kept")
        }

    /** Columns present in both lists (trimmed, case-insensitive), each in its
      * own list's order; Some((source, destination)) when the relative orders
      * differ, None when they match. */
    private[datris] def objectStoreOrderMismatch(sourceOrder: List[String], destOrder: List[String]): Option[(List[String], List[String])] = {
        def key(n: String): String = Option(n).map(_.trim.toLowerCase).getOrElse("")
        val destKeys = destOrder.map(key).toSet
        val srcKeys = sourceOrder.map(key).toSet
        val src = sourceOrder.filter(n => destKeys.contains(key(n)))
        val dest = destOrder.filter(n => srcKeys.contains(key(n)))
        if (src.map(key) == dest.map(key)) None else Some((src, dest))
    }

    /** The status line of a run whose new declared column is matched by name
      * while the source and destination schemas list the shared columns in a
      * different order. */
    private[datris] val ObjectStoreMatchedByNameLine =
        "Source and destination schemas list columns in a different order; values are matched by name."

    /** A new source column the destination schema already declares, on a
      * pipeline with an object store
      * (plans/stories/object-store-column-order-refusal-text.md).
      *
      * Where v1.63.0 refused the file (the shared columns in a different
      * relative order, or the source and merged destination schemas listing
      * different columns), the file now loads when the object store loader
      * matches the rows' columns by name for certain: every source column is a
      * destination column and no name repeats, by the loader's own rule
      * ([[SparkObjectStoreLoader.namesMatchDestination]]), asked of the source
      * schema after evolution AND of the run's own header (`header`, the rows'
      * header: its names fold into the source schema's, but it can still list
      * one name twice, `id,name,admit_date,NAME`, which the loader reads by
      * position; v1.63.0 refused such a file by its order check), and the
      * pipeline has no later stage that can rewrite the rows or replace their
      * header ([[Transformation.laterStagesChangingRows]]: a REST preprocessor,
      * a row function, an AI transformation). Otherwise it throws, naming the
      * cause. Returns None when the file is not on this path (v1.63.0 loaded
      * it, or no declared column arrives), else Some((orderDiffers,
      * destOnly, destOrder)): `orderDiffers` when the shared columns are in a
      * different relative order (the caller reports
      * [[ObjectStoreMatchedByNameLine]]), `destOnly` the merged destination
      * columns the source schema does not list, which the by-name read fills
      * with null, and `destOrder` the merged destination columns. */
    private def objectStoreDeclaredColumns(
        config: PipelineConfig,
        newColumns: List[String],
        header: List[String]
    ): Option[(Boolean, List[String], List[String])] = {
        if (newColumns.isEmpty || config.destination == null || config.destination.schemaProperties == null || config.destination.objectStore == null)
            return None
        val existingDest = Option(config.destination.schemaProperties.fields).map(_.asScala.toList).getOrElse(Nil)
        val declaredNew = newColumns.filter(n => existingDest.exists(d => d.name != null && d.name.trim.equalsIgnoreCase(n.trim)))
        if (declaredNew.isEmpty) return None
        val mergedDest = mergeDestFields(existingDest, newColumns.map(col => SchemaField(col, "string")))
        val sourceOrder = config.source.schemaProperties.fields.asScala.map(_.name).toList ++ newColumns
        val destOrder = mergedDest.map(_.name)
        def keys(ns: List[String]): List[String] = ns.map(n => Option(n).map(_.trim.toLowerCase).getOrElse(""))
        val orderDiffers = objectStoreOrderMismatch(sourceOrder, destOrder).isDefined
        // What v1.63.0 loaded is unchanged, with no line.
        if (!orderDiffers && keys(sourceOrder) == keys(destOrder)) return None

        val laterStages = Transformation.laterStagesChangingRows(config)
        if (
            SparkObjectStoreLoader.namesMatchDestination(mergedDest, sourceOrder) &&
            SparkObjectStoreLoader.namesMatchDestination(mergedDest, header) && laterStages.isEmpty
        ) {
            val sourceKeys = keys(sourceOrder).toSet
            return Some((orderDiffers, destOrder.filterNot(n => sourceKeys.contains(keys(List(n)).head)), destOrder))
        }

        def shown(ns: List[String]): String = ns.map(IngestColumnNames.display).mkString(", ")
        def quoted(ns: List[String]): String = ns.map(n => "'" + IngestColumnNames.display(n) + "'").mkString(", ")
        val destKeys = mergedDest.map(f => SparkObjectStoreLoader.columnKey(f.name)).toSet
        val notInDest = sourceOrder.filterNot(n => destKeys.contains(SparkObjectStoreLoader.columnKey(n)))
        val repeated = sourceOrder.groupBy(SparkObjectStoreLoader.columnKey).filter(_._2.size > 1)
        val repeatedInOrder = sourceOrder.map(SparkObjectStoreLoader.columnKey).distinct.filter(repeated.contains).map(repeated)
        val headerRepeated = header.groupBy(SparkObjectStoreLoader.columnKey).filter(_._2.size > 1)
        val headerRepeatedInOrder = header.map(SparkObjectStoreLoader.columnKey).distinct.filter(headerRepeated.contains).map(headerRepeated)
        def article(stage: String): String = (if (stage.startsWith("AI")) "an " else "a ") + stage
        val stagesText = laterStages.map(article) match {
            case Nil => ""
            case one :: Nil => one
            case many => many.init.mkString(", ") + " and " + many.last
        }
        val reasons = List(
            if (notInDest.isEmpty) None
            else if (notInDest.size == 1) Some("source column " + quoted(notInDest) + " is not in the destination schema")
            else Some("source columns " + quoted(notInDest) + " are not in the destination schema"),
            repeatedInOrder.map(ns => "the source schema lists the name " + quoted(List(ns.head)) + " more than once (" + quoted(ns) + ")") match {
                case Nil => None
                case rs => Some(rs.mkString("; "))
            },
            headerRepeatedInOrder.map(ns => "the file's header lists the name " + quoted(List(ns.head)) + " more than once (" + shown(header) + ")") match {
                case Nil => None
                case rs => Some(rs.mkString("; "))
            },
            if (laterStages.isEmpty) None
            else
                Some(
                    "the pipeline has " + stagesText + ", which can rewrite the rows or replace their header after ingest, so values cannot be matched by name and the source schema (" +
                        shown(sourceOrder) + ") must list the destination schema's columns (" + shown(destOrder) + ") in the same order"
                )
        ).flatten
        val reason =
            if (reasons.nonEmpty) reasons.mkString("; ")
            else "the source schema (" + shown(sourceOrder) + ") cannot be matched to the destination schema (" + shown(destOrder) + ")"
        throw new DatrisException(
            "Object store pipelines match columns by name only when every source column is a destination column and no name repeats. Here " +
                reason + ". Make the source and destination schemas list the same columns, or remove the repeated name."
        )
    }

    /** The columns the provenance stamp adds to this pipeline's rows after
      * ingest: the stamper's own selection ([[ProvenanceStamper.stampValues]]
      * behind [[ProvenanceStamper.enabled]], as `TransformedColumns.reconcile`
      * asks it); empty with the stamp off. */
    private def provenanceStampColumns(config: PipelineConfig): List[String] =
        if (!ProvenanceStamper.enabled(config)) Nil
        else
            ProvenanceStamper
                .stampValues(
                    ai.datris.model.JobContext(
                        pipelineToken = "",
                        metadata = null,
                        data = null,
                        config = config,
                        pipelineProperties = null,
                        state = null,
                        thread = null,
                        statusUtil = null
                    ),
                    ""
                )
                .map(_._1)

    /** Store what schema evolution changed (`evolved`, the config a run built
      * from its own copy) into the pipeline config stored NOW, under the
      * pipeline's lock ([[PipelineConfigIO.updateStored]]), instead of writing
      * the run's whole copy over it
      * (plans/stories/run-time-schema-writes-serialised.md, Decision 3):
      *  - source fields of `evolved` the stored source schema does not list
      *    (names trimmed, case-insensitive) are appended, with their `protect`;
      *  - destination fields of `evolved` the stored destination schema does
      *    not list are appended, and a name the stored destination lists twice
      *    keeps its first entry (the duplicate repair);
      *  - when source fields were added, the stored source and destination
      *    `schemaVersion` become the stored source version + 1.
      * Everything else stored (a save, another run's column) is kept. The
      * change is worked out against the stored config, since only the evolved
      * config reaches the persister: a column a person removed while the run
      * was in progress is therefore added back by that run. A missing stored
      * config is not created. */
    private[datris] def persistEvolved(
        evolved: PipelineConfig,
        read: String => PipelineConfig = n => PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, n),
        write: PipelineConfig => Unit = c => PipelineConfigIO.write(c)
    ): Unit =
        PipelineConfigIO.updateStored(evolved.name, read, write)(stored => mergeEvolved(stored, evolved))

    private def fieldsOf(sp: ai.datris.model.SchemaProperties): List[SchemaField] =
        if (sp == null || sp.fields == null) Nil else sp.fields.asScala.toList.filter(_ != null)

    private def mergeEvolved(stored: PipelineConfig, evolved: PipelineConfig): PipelineConfig = {
        def key(f: SchemaField): String = Option(f.name).map(_.trim.toLowerCase).getOrElse("")
        val storedSourceSp = Option(stored.source).map(_.schemaProperties).orNull
        if (storedSourceSp == null) return stored
        val storedSource = fieldsOf(storedSourceSp)
        val haveSource = storedSource.map(key).toSet
        val addedSource = fieldsOf(Option(evolved.source).map(_.schemaProperties).orNull).filterNot(f => haveSource.contains(key(f)))
        val newVersion = storedSourceSp.schemaVersion + 1

        val source =
            if (addedSource.isEmpty) stored.source
            else
                stored.source.copy(schemaProperties =
                    storedSourceSp.copy(fields = new java.util.ArrayList[SchemaField]((storedSource ++ addedSource).asJava), schemaVersion = newVersion)
                )

        val storedDestSp = Option(stored.destination).map(_.schemaProperties).orNull
        val destination =
            if (storedDestSp == null) stored.destination
            else {
                // No `fields` reads as an empty list, as evolveSchema does.
                val existing = Option(storedDestSp.fields).map(_.asScala.toList).getOrElse(Nil)
                val merged = mergeDestFields(existing, fieldsOf(Option(evolved.destination).map(_.schemaProperties).orNull))
                if (merged == existing && addedSource.isEmpty) stored.destination
                else {
                    val version = if (addedSource.nonEmpty) newVersion else storedDestSp.schemaVersion
                    stored.destination.copy(schemaProperties =
                        storedDestSp.copy(fields = new java.util.ArrayList[SchemaField](merged.asJava), schemaVersion = version)
                    )
                }
            }

        if ((source eq stored.source) && (destination eq stored.destination)) stored
        else stored.copy(source = source, destination = destination)
    }

    /**
     * Schema evolution: detect new/missing columns and update config.
     * Returns (updatedConfig, updatedSchemaColumns, presentColumns, missingColumns).
     * `persist` stores the change; by default [[persistEvolved]], which merges
     * it into the config stored now. The returned config is built from
     * `storedConfig` (the run's copy) either way.
     */
    def evolveSchema(
        sourceColumns: List[String],
        storedConfig: PipelineConfig,
        statusUtil: StatusUtil,
        persist: PipelineConfig => Unit = c => DataUtil.persistEvolved(c)
    ): (PipelineConfig, List[String], List[String], List[String]) = {
        // Repair a destination schema that already lists a column twice (written
        // by an earlier run before the duplicate check existed): first entry wins.
        val (config, removedDuplicates) = repairDestDuplicates(storedConfig)
        var updatedConfig = config
        var schemaColumns = config.source.schemaProperties.fields.asScala.map(_.name).toList

        // Detect new columns in the CSV that are not in the schema (additive schema evolution)
        val newColumns = sourceColumns.filterNot(col =>
            schemaColumns.exists(_.equalsIgnoreCase(col))
        )

        // A new name no configured destination can hold fails the run here,
        // before anything is logged, reported or persisted, so the stored
        // schema stays unchanged. Names already in the schema are not examined.
        if (newColumns.nonEmpty)
            IngestColumnNames.problem(newColumns, schemaColumns, IngestColumnNames.limitsFor(config)).foreach { p =>
                throw new DatrisException("Pipeline " + config.name + ": " + p + ". The run is stopped and the pipeline schema is unchanged")
            }

        // Columns of the schema the file lacks. New columns are all in the
        // file, so these are also the ones missing once the schema has evolved.
        val missingColumns = schemaColumns.filterNot(col => sourceColumns.exists(_.equalsIgnoreCase(col)))
        val expectedColumns = schemaColumns ++ newColumns

        // Both missing-column refusals run here, before anything is persisted
        // or reported, so a refused file leaves the stored schema unchanged.
        // The database key check runs first: a column that is both a database
        // key and an object-store partition column is reported as a key field,
        // as on v1.60.0.
        val keyFields = Option(config.destination)
            .flatMap(d => Option(d.database))
            .flatMap(db => Option(db.keyFields))
            .map(_.asScala.map(_.toLowerCase).toSet)
            .getOrElse(Set.empty)
        val missingKeyFields = missingColumns.filter(col => keyFields.contains(col.toLowerCase))
        if (missingKeyFields.nonEmpty)
            throw new DatrisException(
                "CSV is missing required key field(s): " + missingKeyFields.mkString(", ") +
                    ". CSV columns: " + sourceColumns.mkString(", ") +
                    ". Expected columns: " + expectedColumns.mkString(", ")
            )

        // An object store cannot load a file that lacks an Iceberg merge key
        // (a null key never matches, so every row would be inserted again) or a
        // partition column (the rows would land in the null partition).
        objectStoreMissingRequired(config, missingColumns).foreach {
            case (kind, cols) =>
                throw new DatrisException(
                    "CSV is missing required " + kind + ": " + cols.mkString(", ") +
                        ". CSV columns: " + sourceColumns.mkString(", ") +
                        ". Expected columns: " + expectedColumns.mkString(", ")
                )
        }

        // A declared column arriving on an object store pipeline is refused
        // here too, with the other refusals, before anything is reported or
        // persisted.
        val lifted = objectStoreDeclaredColumns(config, newColumns, sourceColumns)
        // A lifted file loads the destination columns the source schema does
        // not list as null: one that is an Iceberg merge key or a partition
        // column refuses the file here, as a source column the file lacks does
        // (same exemptions). v1.63.0 refused every such file by its order check.
        // A provenance stamp column this run adds (ProvenanceStamper, after
        // ingest) is not left null, so it is not checked here.
        lifted.foreach { case (_, destOnly, destOrder) =>
            val stamped = provenanceStampColumns(config).map(SparkObjectStoreLoader.columnKey).toSet
            val nullFilled = destOnly.filterNot(n => stamped.contains(SparkObjectStoreLoader.columnKey(n)))
            objectStoreMissingRequired(config, nullFilled).foreach {
                case (kind, cols) =>
                    def shown(ns: List[String]): String = ns.map(IngestColumnNames.display).mkString(", ")
                    throw new DatrisException(
                        "CSV is missing required " + kind + ": " + shown(cols) +
                            ". CSV columns: " + shown(sourceColumns) +
                            ". Destination columns: " + shown(destOrder) +
                            (if (cols.size == 1) ". It is listed only in the destination schema, so this file would load it as null"
                             else ". They are listed only in the destination schema, so this file would load them as null")
                    )
            }
        }
        val matchedByName = lifted.exists(_._1)

        if (newColumns.nonEmpty) {
            logger.info("Schema evolved: added fields [" + newColumns.mkString(", ") + "] to pipeline " + config.name)
            statusUtil.info("processing", "Schema evolution: new columns detected [" + newColumns.mkString(", ") + "], adding to pipeline schema")

            val newFields = newColumns.map(col => SchemaField(col, "string"))
            // Field protection preset (field-protection-10): a new column the
            // preset recognises joins the SOURCE schema with its (clamped)
            // policy, so FieldProtection protects it in this same run (it reads
            // the config returned here) and the persisted config carries it.
            val newSourceFields = ProtectionPreset.supportedPresetOf(config) match {
                case Some(preset) =>
                    val (keys, destTypes) = FieldProtectionAdvisor.constraintsOf(config)
                    val exempt = ProtectionPreset.exemptOf(config)
                    newFields.map { f =>
                        if (exempt.contains(f.name.trim.toLowerCase)) {
                            statusUtil.info(
                                "processing",
                                "Preset " + preset + ": new column '" + f.name + "' is listed under protection.presetExempt and is not protected"
                            )
                            f
                        } else ProtectionPreset.classify(f.name) match {
                            case Some((klass, policy)) =>
                                FieldProtectionAdvisor.constrain(f.name, f.`type`, policy, keys, destTypes) match {
                                    case Right(p) =>
                                        statusUtil.info(
                                            "processing",
                                            "Preset " + preset + ": new column '" + f.name + "' protected as " + klass + " (" + p.label + ")"
                                        )
                                        f.copy(protect = p)
                                    case Left(why) =>
                                        statusUtil.warn(
                                            "processing",
                                            "Preset " + preset + ": new column '" + f.name + "' looks like " + klass + " but is not protected (" + why +
                                                "); it lands as is, and the next save of this pipeline will be refused until it is protected or listed under protection.presetExempt"
                                        )
                                        f
                                }
                            case None =>
                                statusUtil.warn(
                                    "processing",
                                    "Preset " + preset + ": new column '" + f.name + "' is not recognised by the preset and is not protected"
                                )
                                f
                        }
                    }
                case None => newFields
            }
            val updatedFields = new java.util.ArrayList[SchemaField](config.source.schemaProperties.fields)
            newSourceFields.foreach(f => updatedFields.add(f))

            val newVersion = config.source.schemaProperties.schemaVersion + 1
            val updatedSourceSchema = config.source.schemaProperties.copy(fields = updatedFields, schemaVersion = newVersion)
            val updatedSource = config.source.copy(schemaProperties = updatedSourceSchema)

            // Update destination schema if it exists
            val updatedDest = if (config.destination != null && config.destination.schemaProperties != null) {
                val existingDest = Option(config.destination.schemaProperties.fields).map(_.asScala.toList).getOrElse(Nil)
                newFields.foreach { f =>
                    existingDest.find(d => d.name != null && d.name.trim.equalsIgnoreCase(f.name.trim)).foreach { d =>
                        statusUtil.info(
                            "processing",
                            "Schema evolution: column '" + f.name + "' is already in the destination schema (" + d.`type` + "); kept as declared"
                        )
                    }
                }
                // Checked before anything was reported (objectStoreDeclaredColumns).
                if (matchedByName) statusUtil.info("processing", ObjectStoreMatchedByNameLine)
                val mergedDest = mergeDestFields(existingDest, newFields)
                val destFields = new java.util.ArrayList[SchemaField](mergedDest.asJava)
                val updatedDestSchema = config.destination.schemaProperties.copy(fields = destFields, schemaVersion = newVersion)
                config.destination.copy(schemaProperties = updatedDestSchema)
            } else config.destination

            updatedConfig = config.copy(source = updatedSource, destination = updatedDest)
            // The default persist merges the new fields (with `protect`) into
            // the stored config; the rest of the stored config is kept.
            persist(updatedConfig)
            reportRepair(config, removedDuplicates, statusUtil)

            schemaColumns = updatedSourceSchema.fields.asScala.map(_.name).toList
        } else if (removedDuplicates.nonEmpty) {
            persist(config)
            reportRepair(config, removedDuplicates, statusUtil)
        }

        if (missingColumns.nonEmpty)
            statusUtil.info("processing", "CSV is missing columns (will be NULL in destination): " + missingColumns.mkString(", "))

        // Only columns that exist in the CSV
        val presentColumns = schemaColumns.filter(col =>
            sourceColumns.exists(_.equalsIgnoreCase(col))
        )

        (updatedConfig, schemaColumns, presentColumns, missingColumns)
    }

    /** The first kind of column an object-store destination cannot load
      * without that `missing` contains, with the missing names: the MERGE ON
      * keys of an Iceberg merge (keyFields are ignored for any other format or
      * mode, so they refuse nothing there), then the `partitionBy` columns.
      * Names compare case-insensitively. None for non-object-store pipelines.
      * Used by the ingest check only. writeMode ignore without
      * deleteBeforeWrite skips the partition columns: when the target exists
      * nothing is written (as on v1.60.0), and when it does not the loader
      * refuses (SparkObjectStoreLoader.refuseIgnoreWrite for Parquet and ORC,
      * IcebergWriter with the config's list for a new Iceberg table). */
    private[util] def objectStoreMissingRequired(config: PipelineConfig, missing: List[String]): Option[(String, List[String])] = {
        val os = Option(config.destination).flatMap(d => Option(d.objectStore))
        if (missing.isEmpty || os.isEmpty) None
        else {
            def names(l: java.util.List[String]): Set[String] =
                Option(l).map(_.asScala.filter(n => n != null && n.trim.nonEmpty).map(_.trim.toLowerCase).toSet).getOrElse(Set.empty)
            def norm(s: String): String = Option(s).map(_.trim.toLowerCase).getOrElse("")
            val o = os.get
            val merging = norm(o.fileFormat) == "iceberg" && norm(o.writeMode) == "merge"
            val keys = if (merging) names(o.keyFields) else Set.empty[String]
            val ignoring = norm(o.writeMode) == "ignore" && !o.deleteBeforeWrite
            val partitions = if (ignoring) Set.empty[String] else names(o.partitionBy)
            val missingKeys = missing.filter(c => keys.contains(c.trim.toLowerCase))
            val missingPartitions = missing.filter(c => partitions.contains(c.trim.toLowerCase))
            if (missingKeys.nonEmpty) Some(("key field(s)", missingKeys))
            else if (missingPartitions.nonEmpty) Some(("partition column(s)", missingPartitions))
            else None
        }
    }

    /** The CSV header line, validated with commons-csv BEFORE `evolveSchema` sees
      * it: exactly one record, at least one column, every column non-blank
      * after trim. A payload whose line 1 is not CSV (a JSON array, a JSON
      * object, binary junk) used to be split on the delimiter, evolve the
      * schema with garbage columns — writing the config — and only then fail in
      * the parser. Now the parser's own message is thrown first and nothing is
      * written. Returns the lower-cased column names, as the callers always did. */
    def validatedCsvHeader(headerLine: String, rawDelimiter: String, pipelineName: String): List[String] = {
        val delimiter = CsvAttributes.resolveDelimiter(rawDelimiter)
        val format = CSVFormat.RFC4180.builder().setDelimiter(delimiter).build()
        // One leading byte order mark is not part of the first column's name.
        val line = Option(headerLine).getOrElse("").stripPrefix(ByteOrderMark)
        val records =
            try {
                val parser = new CSVParser(new StringReader(line), format)
                try parser.getRecords.asScala.toList
                finally parser.close()
            } catch {
                case e: DatrisException => throw e
                case e: Exception =>
                    throw new DatrisException(
                        "Invalid CSV header line for pipeline " + pipelineName + ": " + e.getMessage +
                            ". The first line of the file must be a delimited header row."
                    )
            }
        if (records.size != 1)
            throw new DatrisException(
                "Invalid CSV header line for pipeline " + pipelineName + ": expected one header record, parsed " + records.size
            )
        // Trailing empties (`id,amount,` — Excel / Sheets exports) are dropped, as
        // the previous String.split did; an interior blank (`id,,amount`) or an
        // all-blank header is still rejected.
        val columns = records.head.iterator().asScala.map(_.toLowerCase).toList.reverse.dropWhile(_.trim.isEmpty).reverse
        if (columns.isEmpty || columns.exists(_.trim.isEmpty))
            throw new DatrisException(
                "Invalid CSV header line for pipeline " + pipelineName + ": every column must have a name, got [" +
                    columns.mkString(delimiter) + "]"
            )
        columns
    }

    /** U+FEFF, the byte order mark some tools (Excel's "CSV UTF-8") write at
      * the start of a file. */
    val ByteOrderMark: String = "\uFEFF"

    /** The header columns of a CSV file for `config`: [[validatedCsvHeader]]
      * (a leading byte order mark stripped), and, when the line did start
      * with a byte order mark, the first column read as the stored source
      * column an earlier load named with that mark (`\uFEFFid`, or
      * `\uFEFF"id"` for a quoted first cell) when the stored source schema
      * lists that name and not the plain one, so such a pipeline keeps loading
      * the first column where it did and evolves nothing. Without a byte order
      * mark the columns are [[validatedCsvHeader]]'s, unchanged. */
    def csvHeaderColumns(headerLine: String, rawDelimiter: String, config: PipelineConfig): List[String] = {
        val columns = validatedCsvHeader(headerLine, rawDelimiter, config.name)
        if (headerLine == null || !headerLine.startsWith(ByteOrderMark)) columns
        else {
            val stored = Option(config.source)
                .flatMap(s => Option(s.schemaProperties))
                .flatMap(sp => Option(sp.fields))
                .map(_.asScala.toList.flatMap(f => Option(f).flatMap(f => Option(f.name))))
                .getOrElse(Nil)
            val first = columns.head
            def unmarked(n: String): String = {
                val rest = n.stripPrefix(ByteOrderMark)
                if (rest.length >= 2 && rest.startsWith("\"") && rest.endsWith("\"")) rest.substring(1, rest.length - 1).replace("\"\"", "\"")
                else rest
            }
            if (stored.exists(_.equalsIgnoreCase(first))) columns
            else
                stored.find(n => n.startsWith(ByteOrderMark) && unmarked(n).equalsIgnoreCase(first)) match {
                    case Some(n) => n.toLowerCase :: columns.tail
                    case None => columns
                }
        }
    }

    def read(bucket: String, key: String, config: PipelineConfig, metadata: PipelineMetadata, statusUtil: StatusUtil): (Data, PipelineConfig) = {
        val files = new PipelineMetadataUtil(statusUtil).getFiles(metadata)
        val size = getSize(bucket, key, metadata)
        read(files, url => ObjectStoreUtil.getInputStream(ObjectStoreUtil.getBucket(url), ObjectStoreUtil.getKey(url)), size, config, statusUtil)
    }

    /** The FileNotifier read (plans/stories/streaming-pipeline-phase5.md, Step 5),
      * with the object-store opener injected so the stream-level body is testable.
      * `files` are read in list order; `open` returns a fresh stream for one of
      * them (closed here).
      *  - CSV: the header comes off file 1 (`header = true`), `evolveSchema`
      *    runs exactly as before, then every file streams through
      *    `CSVReader.readToWriter` into ONE `Delimited` staged file — the
      *    header line of files 2+ dropped — and zero rows raise the existing
      *    "No data rows found" error.
      *  - JSON: `files.head` staged as NDJSON (`PayloadStager.stageJson`, values
      *    verbatim); a file that does not parse is staged verbatim as text, the
      *    fallback this lane has always had.
      *  - XML and unstructured: `files.head` copied verbatim (unstructured also
      *    fills `rawBytes`, as the loaders expect). */
    def read(files: List[String], open: String => InputStream, size: Long, config: PipelineConfig, statusUtil: StatusUtil): (Data, PipelineConfig) = {
        if (config.source.fileAttributes.csvAttributes != null) {
            val csvAttributes = config.source.fileAttributes.csvAttributes
            val trimColumns = config.transformation != null && config.transformation.trimColumnWhitespace
            val delimiter = csvAttributes.effectiveDelimiter

            // Read the actual header from the first file if header=true
            val sourceColumns = {
                if (csvAttributes.header) {
                    val reader = new BufferedReader(new InputStreamReader(open(files.head), StandardCharsets.UTF_8))
                    try {
                        val headerLine = Option(reader.readLine()).getOrElse("")
                        csvHeaderColumns(headerLine, delimiter, config)
                    } finally reader.close()
                } else
                    config.source.schemaProperties.fields.asScala.map(_.name).toList
            }

            // Schema evolution: detect new/missing columns, update config
            val (resolvedConfig, schemaColumns, presentColumns, missingColumns) = evolveSchema(sourceColumns, config, statusUtil)

            val format = StagedFormat.Delimited(delimiter)
            // Budgeted like the upload lane: PIPELINE_MAX_PAYLOAD_MB bounds what
            // one pickup may stage on disk; FileNotifier drops the run dir on failure.
            val (path, writer) = StagingArea.newBudgetedWriter("notifier", format)
            var rowCount = 0L
            var lastRowEmpty = false
            try {
                files.foreach { fileUrl =>
                    // readToWriter separates its own rows with "\n" but writes the
                    // first one bare; between files the separator is ours, and only
                    // once the next file proves it has a row.
                    val out = new FileSeparatorWriter(writer, rowCount > 0)
                    val written = new CSVReader().readToWriterReporting(
                        open(fileUrl),
                        csvAttributes.header,
                        delimiter,
                        sourceColumns, // actual CSV column order
                        presentColumns, // only columns present in CSV
                        trimColumns = trimColumns,
                        removeHeader = true,
                        out = out
                    )
                    rowCount += written.rows
                    // Between files the separator ends an empty last row; only
                    // the last file that wrote rows decides the terminator.
                    if (written.rows > 0) lastRowEmpty = written.lastRowEmpty
                }
                // One "\n" after an empty last row, so it is read back as a row.
                if (lastRowEmpty) writer.write("\n")
            } finally writer.close()

            if (rowCount == 0)
                throw new DatrisException(
                    "No data rows found in uploaded file for pipeline: " + config.name + ". The file may be empty or contain only a header row."
                )

            // Return only present columns when some are missing — PostgresLoader
            // will COPY only these, and Postgres will default missing columns to NULL
            val header = if (missingColumns.isEmpty) schemaColumns else presentColumns
            val headerWithSchema = resolvedConfig.source.schemaProperties.fields.asScala.toList
            val staged = StagedPayload(path.toString, format, rowCount, Files.size(path), emptyRecordsAreRows = PayloadStager.isOneColumn(header))
            (new Data(size, header, headerWithSchema, staged, null), resolvedConfig)
        } else if (config.source.fileAttributes.jsonAttributes != null) {
            val fileUrl = files.head
            val staged =
                try PayloadStager.stageJson("notifier", new InputStreamReader(open(fileUrl), StandardCharsets.UTF_8), budgeted = true)
                catch {
                    case e: DatrisException => throw e // the disk budget, not a parse failure
                    case e: Exception =>
                        logger.warn("Source file " + fileUrl + " is not valid JSON (" + e.getMessage + "); staging it verbatim")
                        PayloadStager.stageStream("notifier", StagedFormat.Text, open(fileUrl), budgeted = true)
                }
            (new Data(size, null, null, staged, null), config)
        } else if (config.source.fileAttributes.xmlAttributes != null) {
            (new Data(size, null, null, PayloadStager.stageStream("notifier", StagedFormat.Xml, open(files.head), budgeted = true), null), config)
        } else if (config.source.fileAttributes.unstructuredAttributes != null) {
            val inputStream = open(files.head)
            val rawBytes =
                try inputStream.readAllBytes()
                finally inputStream.close()
            (new Data(size, null, null, PayloadStager.stageBytes("notifier", rawBytes), rawBytes), config)
        } else
            throw new DatrisException("Unsupported file type in pipeline config for pipeline: " + config.name)
    }

    /** Writes a "\n" ahead of the first write when `separate` is set, so a
      * second file's rows join the first file's without a blank line and a
      * file with no rows adds nothing. `out` is not closed. */
    private class FileSeparatorWriter(out: Writer, separate: Boolean) extends Writer {
        private var pending = separate
        override def write(cbuf: Array[Char], off: Int, len: Int): Unit = {
            if (pending) { out.write("\n"); pending = false }
            out.write(cbuf, off, len)
        }
        override def flush(): Unit = out.flush()
        override def close(): Unit = out.flush()
    }

    private def getSize(bucket: String, key: String, metadata: PipelineMetadata): Long = {
        // Get the file size
        val objectMetadata = ObjectStoreUtil.getObjectMetadata(bucket, key)
        val objectSize = {
            // Bulk file ingestion?
            if (metadata.dataFilePath != null) {
                val summaries = ObjectStoreUtil.listSummaries(ObjectStoreUtil.getBucket(metadata.dataFilePath), ObjectStoreUtil.getKey(metadata.dataFilePath))
                summaries.map(_.size).sum
            } else
                objectMetadata.contentLength
        }

        objectSize
    }
}
