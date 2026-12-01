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

        val kept = RowFunctionColumns.of(config, ctx.data.header, ctx.data.rowCount)
        val delimiter = CsvAttributes.delimiterOf(config)
        var removed: Long = 0
        val transformed = ctx.data.rows.flatMap(row => {
            val columnMap = RowUtil.getRowAsMap(row, config, ctx.data.header)
            val changedValues = runScript(columnMap, javascript)
            if (changedValues != null) {
                Some(kept.row(changedValues, columnMap, delimiter, _.toString))
            } else {
                removed = removed + 1
                None
            }
        })

        if (removed > 0)
            statusUtil.info("processing", removed.toString + " rows were removed during the javascript transformation")

        ctx.copy(data = kept.describe(ctx.data.withRows(transformed)))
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
        val delimiter = CsvAttributes.delimiterOf(config)
        val pipelineName = config.name
        val pipelineToken = jobContext.pipelineToken

        val kept = RowFunctionColumns.of(config, ctx.data.header, ctx.data.rowCount)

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
                            callRestTransformBatch(endpointUrl, pipelineName, pipelineToken, rowMaps, timeoutMs, bearerToken, apiKey, delimiter, kept)
                        }
                        PayloadStager.stageRowIterator("rest-batch", transformed, delimiter)
                    } finally rows.close()
                statusUtil.info(
                    "processing",
                    "REST batch transformation returned " + newStaged.rowCount + " rows (from " + ctx.data.rowCount + ", " + batchSize + " per call)"
                )
                ctx.copy(data = kept.describe(ctx.data.withStaged(newStaged)))

            case "batch" =>
                // No batch size: today's exact single call with every row, in heap
                // and gated by name above PIPELINE_MATERIALIZE_MAX_MB.
                ctx.data.materializeFor("REST endpoint row function in batch mode without a batch size (parameters[5])")
                val rowMaps = ctx.data.rows.map(row => RowUtil.getRowAsMap(row, config, ctx.data.header).asJava)
                val transformedRows = callRestTransformBatch(endpointUrl, pipelineName, pipelineToken, rowMaps, timeoutMs, bearerToken, apiKey, delimiter, kept)
                statusUtil.info("processing", "REST batch transformation returned " + transformedRows.size + " rows (from " + ctx.data.rowCount + ")")
                ctx.copy(data = kept.describe(ctx.data.withRows(transformedRows)))

            case _ => // "row" mode: one call per row, streamed straight into a new staged file
                var removed: Long = 0
                val rows = ctx.data.rowIterator()
                val newStaged =
                    try {
                        val transformed = rows.flatMap(row => {
                            val columnMap = RowUtil.getRowAsMap(row, config, ctx.data.header)
                            val result =
                                callRestTransformRow(endpointUrl, pipelineName, pipelineToken, columnMap, timeoutMs, bearerToken, apiKey, delimiter, kept)
                            if (result != null) {
                                Some(result)
                            } else {
                                removed = removed + 1
                                None
                            }
                        })
                        PayloadStager.stageRowIterator("rest-row", transformed, delimiter)
                    } finally rows.close()

                if (removed > 0)
                    statusUtil.info("processing", removed.toString + " rows were removed during the REST endpoint transformation")

                ctx.copy(data = kept.describe(ctx.data.withStaged(newStaged)))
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
        delimiter: String,
        kept: RowFunctionColumns
    ): String = {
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

        kept.row(rowData.asInstanceOf[java.util.Map[String, Any]], columnMap, delimiter, valueToString)
    }

    private def callRestTransformBatch(
        endpointUrl: String,
        pipelineName: String,
        pipelineToken: String,
        rowMaps: List[java.util.Map[String, Any]],
        timeoutMs: Int,
        bearerToken: String,
        apiKey: String,
        delimiter: String,
        kept: RowFunctionColumns
    ): List[String] = {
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
                Some(kept.row(entry.asInstanceOf[java.util.Map[String, Any]], Map.empty[String, Any], delimiter, valueToString))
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
            val newData = data.withStaged(result.staged).copy(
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

/** The columns a row function writes and names ("kept"): the destination
  * fields whose names the incoming header carries, compared without regard to
  * case, in destination order. A destination field the incoming header does
  * not carry is neither written nor named, so the SQL loaders leave it to the
  * table default and the object-store pre-flight still sees it as
  * null-filled; a source column the destination leaves out is dropped.
  * `header` keeps the incoming header's spelling of each kept name (message
  * keys and payload headers stay as they were where they were right);
  * `fields` are the destination fields themselves (`headerWithSchema`).
  * With no incoming header every destination field is written, as before. */
private[util] final case class RowFunctionColumns(fields: List[ai.datris.model.SchemaField], header: List[String]) {

    /** One output row: each kept field's value from the function's result,
      * else from the row it was given (`incoming`), else "", looked up by the
      * destination name and, failing that, without regard to case. */
    def row(result: java.util.Map[String, Any], incoming: scala.collection.Map[String, Any], delimiter: String, render: Any => String): String = {
        val cells = fields.map { field =>
            RowFunctionColumns.lookup(result, field.name) match {
                case Some(value) => render(value)
                case None =>
                    RowFunctionColumns.lookup(incoming, field.name) match {
                        case Some(value) => String.valueOf(value)
                        case None => ""
                    }
            }
        }
        // One column holding an empty value would be a zero-length line, which
        // the staged reader drops when it is last and the Spark CSV read always
        // skips: the row would be lost. It is written as a quoted empty value
        // instead (what a CSV writer emits for a one-field empty record).
        if (cells.size == 1 && cells.head.isEmpty) RowFunctionColumns.EmptySingleCell
        else cells.mkString(delimiter)
    }

    /** `data` with its header and schema naming the rows this stage wrote. */
    def describe(data: ai.datris.model.Data): ai.datris.model.Data =
        if (header == null) data.copy(headerWithSchema = fields)
        else data.copy(header = header, headerWithSchema = fields)
}

private[util] object RowFunctionColumns {

    /** A single empty cell, quoted so the row is not a zero-length line. */
    val EmptySingleCell: String = "\"\""

    /** "kept" for a stage whose incoming rows are `incomingHeader`. When the
      * stage has rows and no destination column is in the incoming header,
      * there is nothing to write: the stage fails, naming both lists, rather
      * than writing rows no reader keeps. */
    def of(config: PipelineConfig, incomingHeader: List[String], rowCount: Long): RowFunctionColumns = {
        val destination = config.destination.schemaProperties.fields.asScala.toList
        if (incomingHeader == null) RowFunctionColumns(destination, null)
        else {
            val spelled = destination.flatMap(f => incomingHeader.find(_.equalsIgnoreCase(f.name)).map(f -> _))
            if (spelled.isEmpty && destination.nonEmpty && rowCount > 0)
                throw new DatrisException(
                    "Row function: no destination column is in the incoming header, so the rows would carry no values. Incoming header: " +
                        incomingHeader.mkString(", ") + ". Destination columns: " + destination.map(_.name).mkString(", ") +
                        ". Make the destination schema list the columns the row function receives."
                )
            RowFunctionColumns(spelled.map(_._1), spelled.map(_._2))
        }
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
