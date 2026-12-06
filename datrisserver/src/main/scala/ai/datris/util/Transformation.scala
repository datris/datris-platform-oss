package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.gson.Gson
import ai.datris.model.{CsvAttributes, DatrisEnvironment, DatrisException, PipelineConfig}
import ai.datris.model.JobContext

import java.text.SimpleDateFormat
import java.util.Date
import javax.script.ScriptEngineManager
import scala.collection.JavaConverters._
import scala.collection.mutable
import scala.util.Try

/** `readScript` fetches a javascript row function's script by its resolved
  * url; the default reads it from the object store. */
class Transformation(
    jobContext: JobContext,
    readScript: String => Option[String] = url => ObjectStoreUtil.readBucketObject(ObjectStoreUtil.getBucket(url), ObjectStoreUtil.getKey(url))
) {
    private val config = jobContext.config
    private val statusUtil = jobContext.statusUtil

    def process(): JobContext = {
        statusUtil.overrideProcessName(this.getClass.getSimpleName)
        statusUtil.info("begin", "Process started")

        val jobContextDD = {
            if (config.transformation.deduplicate)
                deduplicate(jobContext)
            else
                jobContext
        }

        val jobContextRF = {
            if (config.transformation.rowFunctions != null)
                runRowFunctions(jobContextDD)
            else
                jobContextDD
        }

        val jobContextAI = {
            // A blank instruction is no transformation: the save hook records
            // no script for it, so the run skips it too.
            if (config.transformation.aiTransformation == null)
                jobContextRF
            else if (Transformation.aiTransformationRuns(config))
                runAITransformation(jobContextRF)
            else {
                statusUtil.info("processing", "AI Transformation instruction is blank; skipping the AI transformation")
                jobContextRF
            }
        }

        statusUtil.info("end", "Process completed successfully")
        jobContextAI
    }

    private def deduplicate(jobContext: JobContext): JobContext = {
        statusUtil.info("processing", "Running deduplication")

        // Deprecated, in-heap: gated by name above PIPELINE_MATERIALIZE_MAX_MB.
        jobContext.data.materializeFor("Deduplication (transformation.deduplicate)")
        val distinct = jobContext.data.rows.distinct
        val deduped = jobContext.data.rows.size - distinct.size
        if (deduped > 0) {
            statusUtil.info("processing", deduped.toString + " rows were duplicates and removed")
            val newData = jobContext.data.withRows(distinct)
            jobContext.copy(data = newData)
        } else
            jobContext
    }

    private def runRowFunctions(jobContextRF: JobContext): JobContext = {
        var currentContext = jobContextRF

        config.transformation.rowFunctions.asScala.foreach { rowFunction =>
            rowFunction.function.toLowerCase match {
                case "javascript" =>
                    currentContext = runJavaScriptFunction(currentContext, rowFunction)
                case "restendpoint" =>
                    currentContext = runRestEndpointFunction(currentContext, rowFunction)
                case other =>
                    statusUtil.info("processing", "Unknown row function type: " + other + ", skipping")
            }
        }

        currentContext
    }

    private def runJavaScriptFunction(ctx: JobContext, rowFunction: ai.datris.model.RowFunction): JobContext = {
        if (rowFunction.parameters == null || rowFunction.parameters.isEmpty)
            throw new DatrisException("Javascript row function does not contain any parameters")

        // Deprecated, in-heap: gated by name above PIPELINE_MATERIALIZE_MAX_MB,
        // before the script is even fetched.
        ctx.data.materializeFor("JavaScript row function")
        val filePath = rowFunction.parameters.get(0)
        val javascript = {
            val url = {
                if (filePath.startsWith("s3"))
                    filePath
                else
                    "s3://" + DatrisEnvironment.current.environment + "-config/javascript/" + filePath
            }
            statusUtil.info("processing", "Running row function: javascript, using script: " + url)
            readScript(url).getOrElse(
                throw new DatrisException("Javascript file not found using the first parameter of the row function: " + filePath)
            )
        }

        val output = RowFunctionColumns(config, ctx.data.header)
        var removed: Long = 0
        val transformed = ctx.data.rows.iterator.flatMap(row => {
            val columnMap = RowUtil.getRowAsMap(row, config, ctx.data.header)
            val changedValues = runScript(columnMap, javascript)
            if (changedValues != null) {
                Some(output.cells(changedValues, columnMap, _.toString))
            } else {
                removed = removed + 1
                None
            }
        })
        val results = output.stageResults("js-row-function", transformed)

        if (removed > 0)
            statusUtil.info("processing", removed.toString + " rows were removed during the javascript transformation")

        ctx.copy(data = output.finish(ctx.data, results, "js-row-function"))
    }

    private def runRestEndpointFunction(ctx: JobContext, rowFunction: ai.datris.model.RowFunction): JobContext = {
        if (rowFunction.parameters == null || rowFunction.parameters.isEmpty)
            throw new DatrisException("REST endpoint row function does not contain any parameters")

        val endpointUrl = rowFunction.parameters.get(0)
        val mode = if (rowFunction.parameters.size() > 1) rowFunction.parameters.get(1).toLowerCase else "row"
        val timeoutMs = if (rowFunction.parameters.size() > 2)
            try { rowFunction.parameters.get(2).toInt }
            catch { case _: NumberFormatException => 30000 }
        else 30000
        val bearerToken = if (rowFunction.parameters.size() > 3 && rowFunction.parameters.get(3).nonEmpty) rowFunction.parameters.get(3) else null
        val apiKey = if (rowFunction.parameters.size() > 4 && rowFunction.parameters.get(4).nonEmpty) rowFunction.parameters.get(4) else null
        // parameters[5]: batch mode only — rows per call; 0 (default) is one call carrying every row.
        val batchSize =
            if (rowFunction.parameters.size() > 5)
                Option(rowFunction.parameters.get(5)).map(_.trim).filter(_.nonEmpty).flatMap(s => Try(s.toInt).toOption).map(math.max(0, _)).getOrElse(0)
            else 0
        val pipelineName = config.name
        val pipelineToken = jobContext.pipelineToken

        val output = RowFunctionColumns(config, ctx.data.header)

        statusUtil.info("processing", "Running transformation row function: restEndpoint, mode: " + mode + ", URL: " + endpointUrl)

        mode match {
            case "batch" if batchSize > 0 =>
                // Chunks of `batchSize` rows read from the staged file; each call
                // carries the same {pipelineName, pipelineToken, rows} envelope and
                // the responses are stitched into one new staged file in call order.
                val rows = ctx.data.rowIterator()
                val newStaged =
                    try {
                        val transformed = rows.grouped(batchSize).flatMap { batch =>
                            val rowMaps = batch.toList.map(row => RowUtil.getRowAsMap(row, config, ctx.data.header).asJava)
                            callRestTransformBatch(endpointUrl, pipelineName, pipelineToken, rowMaps, timeoutMs, bearerToken, apiKey, output)
                        }
                        output.stageResults("rest-batch", transformed)
                    } finally rows.close()
                statusUtil.info(
                    "processing",
                    "REST batch transformation returned " + newStaged.rowCount + " rows (from " + ctx.data.rowCount + ", " + batchSize + " per call)"
                )
                ctx.copy(data = output.finish(ctx.data, newStaged, "rest-batch"))

            case "batch" =>
                // No batch size: today's exact single call with every row, in heap
                // and gated by name above PIPELINE_MATERIALIZE_MAX_MB.
                ctx.data.materializeFor("REST endpoint row function in batch mode without a batch size (parameters[5])")
                val rowMaps = ctx.data.rows.map(row => RowUtil.getRowAsMap(row, config, ctx.data.header).asJava)
                val transformedRows = callRestTransformBatch(endpointUrl, pipelineName, pipelineToken, rowMaps, timeoutMs, bearerToken, apiKey, output)
                statusUtil.info("processing", "REST batch transformation returned " + transformedRows.size + " rows (from " + ctx.data.rowCount + ")")
                val results = output.stageResults("rest-batch", transformedRows.iterator)
                ctx.copy(data = output.finish(ctx.data, results, "rest-batch"))

            case _ => // "row" mode: one call per row, streamed straight into a new staged file
                var removed: Long = 0
                val rows = ctx.data.rowIterator()
                val newStaged =
                    try {
                        val transformed = rows.flatMap(row => {
                            val columnMap = RowUtil.getRowAsMap(row, config, ctx.data.header)
                            val result =
                                callRestTransformRow(endpointUrl, pipelineName, pipelineToken, columnMap, timeoutMs, bearerToken, apiKey, output)
                            if (result != null) {
                                Some(result)
                            } else {
                                removed = removed + 1
                                None
                            }
                        })
                        output.stageResults("rest-row", transformed)
                    } finally rows.close()

                if (removed > 0)
                    statusUtil.info("processing", removed.toString + " rows were removed during the REST endpoint transformation")

                ctx.copy(data = output.finish(ctx.data, newStaged, "rest-row"))
        }
    }

    private def callRestTransformRow(
        endpointUrl: String,
        pipelineName: String,
        pipelineToken: String,
        columnMap: mutable.ListMap[String, Any],
        timeoutMs: Int,
        bearerToken: String,
        apiKey: String,
        output: RowFunctionColumns
    ): Array[String] = {
        val gson = new Gson()
        val payload = mutable.ListMap[String, Any](
            "pipelineName" -> pipelineName,
            "pipelineToken" -> pipelineToken,
            "row" -> columnMap.asJava
        )
        val jsonPayload = gson.toJson(payload.asJava)

        val response = HttpUtil.post(
            url = endpointUrl,
            contentType = "application/json",
            dataToPost = jsonPayload,
            bearerToken = bearerToken,
            apiKey = apiKey,
            timeoutMillis = timeoutMs
        )

        if (response == null || response.trim.isEmpty || response.trim == "null")
            throw new DatrisException("REST transform endpoint returned null for pipeline: " + pipelineName)

        val responseMap = gson.fromJson(response.trim, classOf[java.util.Map[String, Any]])
        val status = Option(responseMap.get("status")).map(_.toString).getOrElse("failure")
        if (status != "success") {
            val message = Option(responseMap.get("message")).map(_.toString).getOrElse("Unknown error")
            throw new DatrisException("REST transform endpoint failed: " + message)
        }

        val rowData = responseMap.get("row")
        if (rowData == null) return null // null row = remove

        output.cells(rowData.asInstanceOf[java.util.Map[String, Any]], columnMap, valueToString)
    }

    private def callRestTransformBatch(
        endpointUrl: String,
        pipelineName: String,
        pipelineToken: String,
        rowMaps: List[java.util.Map[String, Any]],
        timeoutMs: Int,
        bearerToken: String,
        apiKey: String,
        output: RowFunctionColumns
    ): List[Array[String]] = {
        val gson = new Gson()
        val wrapper = mutable.ListMap[String, Any](
            "pipelineName" -> pipelineName,
            "pipelineToken" -> pipelineToken,
            "rows" -> rowMaps.asJava
        )
        val jsonPayload = gson.toJson(wrapper.asJava)

        val response = HttpUtil.post(
            url = endpointUrl,
            contentType = "application/json",
            dataToPost = jsonPayload,
            bearerToken = bearerToken,
            apiKey = apiKey,
            timeoutMillis = timeoutMs
        )

        if (response == null || response.trim.isEmpty || response.trim == "null")
            throw new DatrisException("REST batch transform endpoint returned null for pipeline: " + pipelineName)

        val responseMap = gson.fromJson(response.trim, classOf[java.util.Map[String, Any]])
        val status = Option(responseMap.get("status")).map(_.toString).getOrElse("failure")
        if (status != "success") {
            val message = Option(responseMap.get("message")).map(_.toString).getOrElse("Unknown error")
            throw new DatrisException("REST batch transform endpoint failed: " + message)
        }

        val rows = responseMap.get("rows")
        if (rows == null) throw new DatrisException("REST batch transform endpoint did not return 'rows'")

        val rowsList = rows.asInstanceOf[java.util.List[Any]]
        rowsList.asScala.flatMap { entry =>
            if (entry == null) None // null entry = remove row
            else {
                // Batch mode has no fallback to the incoming value: a column
                // the endpoint leaves out is written "".
                Some(output.cells(entry.asInstanceOf[java.util.Map[String, Any]], Map.empty[String, Any], valueToString))
            }
        }.toList
    }

    private def runAITransformation(jobContext: JobContext): JobContext = {
        val aiTransformation = config.transformation.aiTransformation
        val instruction = aiTransformation.instruction
        val data = jobContext.data

        statusUtil.info("processing", "AI Transformation instruction: " + instruction)

        // Dispatch on the staged format; the CodeGen script reads and writes
        // files, so the payload never passes through heap.
        if (data.isDelimited && data.rowCount > 0 && data.header != null) {
            val delimiter = CsvAttributes.delimiterOf(config)
            statusUtil.info("processing", "CodeGen transformation on " + data.rowCount + " rows")
            val result =
                CodeGenTransformationEvaluator.transformCsv(instruction, data, delimiter, config, (line: String) => statusUtil.info("processing", line))
            // The transformation may add, drop or reorder columns. Carry the
            // emitted header forward so downstream loaders project by name
            // against the new shape instead of positionally against the old
            // one (which silently landed values in the wrong columns).
            val newHeader = result.header
            val oldHeader = jobContext.data.header
            if (newHeader.map(_.toLowerCase) != oldHeader.map(_.toLowerCase)) {
                val added = newHeader.filterNot(h => oldHeader.exists(_.equalsIgnoreCase(h)))
                val removed = oldHeader.filterNot(h => newHeader.exists(_.equalsIgnoreCase(h)))
                statusUtil.info(
                    "processing",
                    "CodeGen transformation changed columns" +
                        (if (added.nonEmpty) " — added: " + added.mkString(", ") else "") +
                        (if (removed.nonEmpty) " — removed: " + removed.mkString(", ") else "") +
                        (if (added.isEmpty && removed.isEmpty) " — reordered" else "")
                )
            } else if (!result.headerFromScript)
                statusUtil.info("processing", "CodeGen transformation output carried no header; keeping the source columns")
            // A row function's one-column output keeps its empty rows through here.
            val newStaged = result.staged.copy(emptyRecordsAreRows = data.staged != null && data.staged.emptyRecordsAreRows)
            val newData = data.withStaged(newStaged).copy(
                header = newHeader,
                headerWithSchema = rebuildHeaderSchema(newHeader, data.headerWithSchema)
            )
            // A column the transformation created is not in the destination
            // schema yet (the schema was built from the source columns at save):
            // it joins the schema here as string. A column the rows carried
            // before the transformation (oldHeader) or the source schema lists
            // was not created by it and is never added, so a source column the
            // destination schema leaves out stays out.
            TransformedColumns.reconcile(jobContext.copy(data = newData), oldHeader)
        } else if (data.isDocument) {
            val isJson = config.source.fileAttributes.jsonAttributes != null
            statusUtil.info("processing", "CodeGen transformation on " + (if (isJson) "JSON" else "XML") + " data")
            val transformed =
                CodeGenTransformationEvaluator.transformRaw(instruction, data, isJson, config, (line: String) => statusUtil.info("processing", line))
            jobContext.copy(data = data.withStaged(transformed))
        } else {
            jobContext
        }
    }

    /** Schema for the transformed header: known columns keep their type, new
      * columns take the declared destination type when there is one, else string. */
    private def rebuildHeaderSchema(header: List[String], existing: List[ai.datris.model.SchemaField]): List[ai.datris.model.SchemaField] = {
        val known = Option(existing).getOrElse(Nil).map(f => f.name.toLowerCase -> f).toMap
        val declared =
            if (config.destination != null && config.destination.schemaProperties != null && config.destination.schemaProperties.fields != null)
                config.destination.schemaProperties.fields.asScala.map(f => f.name.toLowerCase -> f).toMap
            else Map.empty[String, ai.datris.model.SchemaField]
        header.map(h => known.get(h.toLowerCase).orElse(declared.get(h.toLowerCase)).getOrElse(ai.datris.model.SchemaField(h, "string")))
    }

    private def valueToString(value: Any): String = {
        value match {
            case d: java.lang.Double if d == d.longValue().toDouble => d.longValue().toString
            case _ => value.toString
        }
    }

    private def runScript(columnMap: mutable.ListMap[String, Any], script: String): java.util.HashMap[String, Any] = {
        val engine = new ScriptEngineManager().getEngineByName("JavaScript")
        val bindings = engine.createBindings()

        // Add all of the column key/values as parameters
        columnMap.foreach { case (key, value) => bindings.put(key, value) }

        // Add the _pipelinetimestamp as the last parameter
        val formatter = new SimpleDateFormat(DatrisEnvironment.current.dateFormat)
        formatter.setTimeZone(java.util.TimeZone.getTimeZone(DatrisEnvironment.current.dateTimezone))
        val pipelineTimestamp = formatter.format(new Date(System.currentTimeMillis()))
        bindings.put("_pipelinetimestamp", pipelineTimestamp)

        engine.eval(script, bindings).asInstanceOf[java.util.HashMap[String, Any]]
    }
}

/** What a row function stage writes and names ("kept"), decided over the
  * whole stage. A destination field is kept when the incoming header carries
  * it (compared without regard to case), or when the function supplies a
  * value for it in at least one row: a key of its result that matches the
  * field without regard to case, whose value is not null and not blank
  * (empty or only whitespace). A null or blank value does not supply: in the
  * staged CSV it reads as no value at all (the object-store read trims), and
  * naming the column would only make the SQL loaders write an explicit null
  * over the table default. A `_datris_` field is never kept by being
  * supplied (the provenance stamp owns those names). Kept fields are written
  * in destination order; a destination field nothing supplies is neither
  * written nor named, so the SQL loaders leave it to the table default and
  * the object-store pre-flight still sees it as null-filled. A source column
  * the destination lacks is dropped.
  *
  * Because a later row (or a later batch call) can supply a column an earlier
  * one did not, the stage runs in two passes: [[stageResults]] stages every
  * result row with a cell for every destination field (one JSON array per
  * line) while noting which fields were supplied, then [[finish]] writes the
  * kept cells of each row to the stage's output and sets one header for all
  * of them. In a row without a value for a kept field, a field the incoming
  * header carries keeps the incoming value (row and javascript modes) and any
  * other is empty, which a SQL destination loads as NULL. A supplied-only
  * field the config names as a SQL key field, an Iceberg merge key or a
  * partition column (as the object-store pre-flight requires them,
  * `SparkObjectStoreLoader.requiredColumns`) must have a value in every row,
  * or the stage fails. A Kafka key is not required: a row without it is sent
  * with an empty key, as a plain file with a blank key cell is.
  *
  * `data.header` spells each kept field the way the incoming header does, and
  * a supplied-only field as the destination does; `headerWithSchema` is the
  * kept destination fields. With no incoming header every destination field
  * is written and the header is left as it was; with no rows the header is
  * left as it was too. */
private[util] final class RowFunctionColumns private (
    destination: List[ai.datris.model.SchemaField],
    incomingHeader: List[String],
    delimiter: String,
    requiredNames: Set[String]
) {
    private val gson = new Gson()
    private val fields: Array[ai.datris.model.SchemaField] = destination.toArray

    /** Destination index -> the incoming header's spelling of it. */
    private val inHeader: Map[Int, String] =
        if (incomingHeader == null) Map.empty
        else destination.zipWithIndex.flatMap { case (f, i) => incomingHeader.find(_.equalsIgnoreCase(f.name)).map(i -> _) }.toMap

    /** Fields a result may make kept: not a provenance (`_datris_`) name. */
    private val suppliable: Array[Boolean] =
        fields.map(f => f.name == null || !f.name.toLowerCase.startsWith(ProvenanceStamper.Prefix))

    private val supplied = new Array[Boolean](fields.length)

    /** One result row: a cell for every destination field, in destination
      * order. Each value comes from the function's result, else from the row
      * it was given (`incoming`), else "", looked up by the destination name
      * and, failing that, without regard to case. Notes the fields the result
      * supplies. */
    def cells(result: java.util.Map[String, Any], incoming: scala.collection.Map[String, Any], render: Any => String): Array[String] =
        fields.zipWithIndex.map { case (field, i) =>
            RowFunctionColumns.lookup(result, field.name).map(render) match {
                case Some(value) =>
                    if (suppliable(i) && value.trim.nonEmpty) supplied(i) = true
                    value
                case None =>
                    RowFunctionColumns.lookup(incoming, field.name) match {
                        case Some(value) => String.valueOf(value)
                        case None => ""
                    }
            }
        }

    /** First pass: stage `results` (consumed) as one JSON array of cells per line. */
    def stageResults(stage: String, results: Iterator[Array[String]]): ai.datris.model.StagedPayload =
        PayloadStager.stageRowIterator(stage + "-results", results.map(r => gson.toJson(r)), delimiter)

    /** The kept destination indexes, once every result has been seen. */
    private def keptIndexes: List[Int] =
        fields.indices.toList.filter(i => incomingHeader == null || inHeader.contains(i) || supplied(i))

    /** Second pass: `data` with the kept cells of each staged result as its
      * rows, and its header and schema naming them. Fails when the stage has
      * rows and no destination field is kept, or when a supplied-only key or
      * partition column has no value in some row. */
    def finish(data: ai.datris.model.Data, results: ai.datris.model.StagedPayload, stage: String): ai.datris.model.Data = {
        val kept = keptIndexes
        if (kept.isEmpty && fields.nonEmpty && results.rowCount > 0)
            throw new DatrisException(
                "Row function: no destination column is in the incoming header and the row function returned a value for none of them, so the rows would carry no values. Incoming header: " +
                    incomingHeader.mkString(", ") + ". Destination columns: " + destination.map(_.name).mkString(", ") +
                    ". Make the destination schema list the columns the row function receives or returns."
            )
        // Supplied-only fields the config needs a value in every row for.
        val required = kept.filter(i => !inHeader.contains(i) && incomingHeader != null && requiredNames.contains(String.valueOf(fields(i).name).toLowerCase))
        var rowNumber = 0L
        val lines = StagedRows.lines(results.path)
        val staged =
            try
                RowFunctionColumns.stageRows(
                    stage,
                    lines.map { line =>
                        val cells = gson.fromJson(line, classOf[Array[String]])
                        rowNumber += 1
                        required.find(i => cells(i).trim.isEmpty).foreach { i =>
                            throw new DatrisException(
                                "Row function: destination column '" + fields(i).name +
                                    "' is a key field or partition column that only the row function provides, and it returned no value for it in output row " +
                                    rowNumber + ". Every row needs a value for it: return one in every row, or add the column to the source."
                            )
                        }
                        kept.map(cells(_)).mkString(delimiter)
                    },
                    delimiter,
                    oneColumn = kept.size == 1
                )
            finally lines.close()
        Try(java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(results.path)))
        if (incomingHeader == null || results.rowCount == 0) data.withStaged(staged)
        else data.withStaged(staged).copy(header = kept.map(i => inHeader.getOrElse(i, fields(i).name)), headerWithSchema = kept.map(fields(_)))
    }
}

private[util] object RowFunctionColumns {

    def apply(config: PipelineConfig, incomingHeader: List[String]): RowFunctionColumns =
        new RowFunctionColumns(
            config.destination.schemaProperties.fields.asScala.toList,
            incomingHeader,
            CsvAttributes.delimiterOf(config),
            requiredNames(config)
        )

    /** Lower-cased names the config needs a value in every row for: database
      * key fields, and the object-store merge keys and partition columns the
      * object-store pre-flight requires (`SparkObjectStoreLoader.requiredColumns`). */
    private[util] def requiredNames(config: PipelineConfig): Set[String] = {
        val d = config.destination
        def names(l: java.util.List[String]): List[String] = Option(l).map(_.asScala.toList).getOrElse(Nil)
        val all =
            Option(d.database).toList.flatMap(db => names(db.keyFields)) ++
                Option(d.objectStore).toList.flatMap { os =>
                    val (keys, partitions) = SparkObjectStoreLoader.requiredColumns(os)
                    keys ++ partitions
                }
        all.filter(_ != null).map(_.trim.toLowerCase).filter(_.nonEmpty).toSet
    }

    /** [[PayloadStager.stageRowIterator]]'s layout (rows joined by "\n"), plus
      * one "\n" after the last row when that row is empty. A row is empty only
      * when one column is kept and its value is empty; without the newline the
      * staged reader would see no last record and the row would be lost. A
      * one-column output is marked `emptyRecordsAreRows`. */
    private[util] def stageRows(stage: String, rows: Iterator[String], delimiter: String, oneColumn: Boolean): ai.datris.model.StagedPayload = {
        val format = ai.datris.model.StagedFormat.Delimited(delimiter)
        val (path, writer) = StagingArea.newWriter(stage, format)
        var count = 0L
        var lastEmpty = false
        try {
            while (rows.hasNext) {
                val row = rows.next()
                if (count > 0) writer.write("\n")
                writer.write(row)
                lastEmpty = row.isEmpty
                count += 1
            }
            if (lastEmpty) writer.write("\n")
        } finally writer.close()
        ai.datris.model.StagedPayload(path.toString, format, count, java.nio.file.Files.size(path), emptyRecordsAreRows = oneColumn)
    }

    private def lookup(m: java.util.Map[String, Any], name: String): Option[Any] =
        if (m == null) None
        else Option(m.get(name)).orElse(m.asScala.collectFirst { case (k, v) if k != null && v != null && k.equalsIgnoreCase(name) => v })

    private def lookup(m: scala.collection.Map[String, Any], name: String): Option[Any] =
        m.get(name).orElse(m.collectFirst { case (k, v) if k != null && k.equalsIgnoreCase(name) => v })
}

object Transformation {

    /** The row function types [[Transformation]]'s row function stage runs
      * (its dispatch lower-cases `function`, untrimmed); any other type is
      * skipped there. */
    private[util] val RowFunctionTypes: Set[String] = Set("javascript", "restendpoint")

    /** True when [[Transformation]] runs this pipeline's AI (CodeGen)
      * transformation: its instruction is set and not blank. The step writes
      * its own rows and header. */
    def aiTransformationRuns(config: PipelineConfig): Boolean =
        config != null && PipelineScripts.instructionOf(config, PipelineScripts.Transformation).isDefined

    /** The stages of a run of this pipeline, after ingest, that can rewrite the
      * rows or replace their header, in the order they run: "REST preprocessor"
      * ([[ai.datris.controller.RestEndpointRunner.preprocessorRuns]]), "row
      * function" ([[rowFunctionsRewriteRows]]) and "AI transformation"
      * ([[aiTransformationRuns]]). Each is the stage's own condition. Empty when
      * the rows reach the loaders with the header ingest wrote (field
      * protection and the provenance stamp keep header and rows together).
      * Schema evolution asks this before it lets an object store match a
      * declared column by name (`DataUtil.evolveSchema`). */
    def laterStagesChangingRows(config: PipelineConfig): List[String] =
        List(
            ai.datris.controller.RestEndpointRunner.preprocessorRuns(config) -> "REST preprocessor",
            rowFunctionsRewriteRows(config) -> "row function",
            aiTransformationRuns(config) -> "AI transformation"
        ).collect { case (true, stage) => stage }

    /** True when the row function stage of this pipeline rewrites rows: the
      * pipeline has a transformation whose `rowFunctions` list holds at least
      * one entry of a type the stage runs. An empty list, or one holding only
      * types the stage skips, leaves the rows and their header as ingest wrote
      * them. Schema evolution asks this before it lets an object store match
      * columns by name (`DataUtil.evolveSchema`). */
    def rowFunctionsRewriteRows(config: PipelineConfig): Boolean =
        config != null && config.transformation != null && config.transformation.rowFunctions != null &&
            config.transformation.rowFunctions.asScala.exists(rf => rf != null && rf.function != null && RowFunctionTypes.contains(rf.function.toLowerCase))
}
