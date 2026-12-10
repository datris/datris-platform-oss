package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{Data, DatrisEnvironment, DatrisException, PipelineConfig, SchemaField, StagedFormat, StagedPayload}
import com.google.gson.{GsonBuilder, JsonArray}
import org.slf4j.{Logger, LoggerFactory}

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.collection.JavaConverters._

object CodeGenRuleEvaluator {
    private val logger: Logger = LoggerFactory.getLogger(getClass)
    private val SCRIPT_TIMEOUT_SECONDS = 300
    private val MAX_SAMPLE_ROWS = 5

    private val SYSTEM_PROMPT =
        """You are a code generator. Output ONLY a valid Python 3 script with no explanation,
          |no markdown fences, and no commentary. The script must:
          |- Accept a data file path as sys.argv[1]
          |- Read and parse the file appropriately based on the format described
          |- Validate every record against the rule provided
          |- Print a JSON array to stdout: [{"index": <record_number>, "reason": "..."}]
          |- If all records pass, print: []
          |- Use 0-based record indexing (first data record = 0)
          |- Handle edge cases: empty values, whitespace, encoding
          |- Use ONLY Python standard library (no pip packages)
          |- The script must be completely self-contained""".stripMargin

    /**
     * Evaluate a plain-English rule against CSV data using CodeGen, generating
     * the script for this call only (no stored script). The script reads the
     * staged payload (header line first) from a file; the rows never pass
     * through the JVM heap.
     *
     * @param rule      Plain-English validation rule
     * @param data      The delimited payload (header + staged rows)
     * @param delimiter CSV delimiter
     * @return List of (rowIndex, failureReason) tuples
     */
    def evaluateCsv(rule: String, data: Data, delimiter: String): List[(Int, String)] =
        evaluateCsv(rule, data, delimiter, codegenAI)

    /** Seam for specs: `ai(systemPrompt, userPrompt)` returns the script text. */
    private[datris] def evaluateCsv(rule: String, data: Data, delimiter: String, ai: (String, String) => String): List[(Int, String)] =
        runScript(generate(csvPrompt(rule, data, delimiter), ai), data, "csv")

    /** Pipeline run: executes the pipeline's stored script when it still
      * matches (see [[PipelineScripts.forRun]]), else generates from this
      * run's data. `note` receives the status line saying which. */
    def evaluateCsv(rule: String, data: Data, delimiter: String, config: PipelineConfig, note: String => Unit): List[(Int, String)] =
        evaluateCsv(rule, data, delimiter, config, note, PipelineScripts, codegenAI)

    /** Seam for specs: script store/records and the model call injected. */
    private[datris] def evaluateCsv(
        rule: String,
        data: Data,
        delimiter: String,
        config: PipelineConfig,
        note: String => Unit,
        scripts: PipelineScripts,
        ai: (String, String) => String
    ): List[(Int, String)] = {
        val resolved = scripts.forRun(config, PipelineScripts.DataQuality, data.header, () => generate(csvPrompt(rule, data, delimiter), ai))
        note(PipelineScripts.statusLine(resolved))
        PipelineScripts.runResolved(resolved, config.name, PipelineScripts.DataQuality)(s => runScript(s, data, "csv"))
    }

    /** The run-time prompt for a delimited payload (sample rows, or the
      * withheld lines when DATRIS_AI_SAMPLE_VALUES=false). */
    private def csvPrompt(rule: String, data: Data, delimiter: String): String = {
        val headerLine = data.header.mkString(delimiter)
        if (!AiSampleValues.enabled)
            s"""Format: CSV (delimiter: "${escapeDelimiter(delimiter)}")
               |Columns: ${CodeGenRuleEvaluator.withheldColumns(data, delimiter)}
               |${withheldCsvLines(data)}
               |
               |Rule: "$rule"
               |
               |The CSV file has a header row as the first line. Read with the csv module using the appropriate delimiter.""".stripMargin
        else {
            val sampleRows = CloseableIterator.using(data.rowIterator())(_.take(MAX_SAMPLE_ROWS).toList)
            s"""Format: CSV (delimiter: "${escapeDelimiter(delimiter)}")
               |Columns: $headerLine
               |Sample rows:
               |${sampleRows.mkString("\n")}
               |
               |Rule: "$rule"
               |
               |The CSV file has a header row as the first line. Read with the csv module using the appropriate delimiter.""".stripMargin
        }
    }

    /** Line used in place of sample rows when a script is generated at
      * pipeline save (no content is available then). */
    private[util] val NoSampleAtSave =
        "No sample rows are available when a pipeline is saved; write the script from the column names, types and the instruction alone, without assuming what the values look like."

    /** The schema-only `Columns:` / `Column types:` lines for a save-time prompt. */
    private[util] def schemaLines(fields: List[SchemaField], delimiter: String): String = {
        val fs = fields.filter(f => f != null && f.name != null)
        "Columns: " + fs.map(_.name).mkString(delimiter) + "\n" +
            "Column types: " + fs.map(f => f.name + ":" + Option(f.`type`).getOrElse("string")).mkString(", ") + "\n" +
            NoSampleAtSave
    }

    /** The save-time prompt: delimiter, ordered names and types, no row value. */
    private[util] def schemaPrompt(rule: String, fields: List[SchemaField], delimiter: String): String =
        s"""Format: CSV (delimiter: "${escapeDelimiter(delimiter)}")
           |${schemaLines(fields, delimiter)}
           |
           |Rule: "$rule"
           |
           |The CSV file has a header row as the first line. Read with the csv module using the appropriate delimiter.""".stripMargin

    /** Generate the rule's script from the source schema alone (pipeline save). */
    def generateFromSchema(rule: String, fields: List[SchemaField], delimiter: String, ai: (String, String) => String): String =
        generate(schemaPrompt(rule, fields, delimiter), ai)

    /** The codegen-slot call both evaluators use outside specs. */
    private[util] val codegenAI: (String, String) => String = (system, user) => {
        val codegenCfg = DatrisEnvironment.aiConfigForCodegen
        val responseText = AIUtil.callAIWithSystem(system, user, codegenCfg)
        AIUtil.extractText(responseText, codegenCfg)
    }

    /** With DATRIS_AI_SAMPLE_VALUES=false: the header as the `Columns:` line.
      * Kept verbatim when it is the pipeline's stored schema (operator-entered
      * names); otherwise a cell that is not an identifier is sent as
      * `column_N` (a headerless file's first row is never sent). */
    private[util] def withheldColumns(data: Data, delimiter: String): String = {
        val header = if (data.header == null) Nil else data.header
        val schemaNames = if (data.headerWithSchema == null) Nil else data.headerWithSchema.filter(_ != null).map(f => String.valueOf(f.name))
        val fromSchema = schemaNames.nonEmpty && schemaNames.map(_.trim.toLowerCase) == header.map(h => String.valueOf(h).trim.toLowerCase)
        val names = if (fromSchema) header else AiSampleValues.safeColumnNames(header, header = true)
        val note =
            if (names == header) ""
            else " (column_N: header withheld because it does not read as a column name; refer to that column by position)"
        names.mkString(delimiter) + note
    }

    /** With DATRIS_AI_SAMPLE_VALUES=false: the schema types (when known) and
      * the withheld line, in place of the sample rows. */
    private[util] def withheldCsvLines(data: Data): String = {
        val types =
            if (data.headerWithSchema == null || data.headerWithSchema.isEmpty) None
            else Some("Column types: " + data.headerWithSchema.filter(_ != null).map(f => f.name + ":" + Option(f.`type`).getOrElse("string")).mkString(", "))
        (types.toList :+ ("Sample rows withheld by configuration (" + AiSampleValues.EnvVar + "=false); write the script from the column names" +
            (if (types.isDefined) ", types" else "") + " and the instruction alone, without assuming what the values look like.")).mkString("\n")
    }

    /** With DATRIS_AI_SAMPLE_VALUES=false: the value-free skeleton of the
      * whole staged payload (streamed), in place of the sample. A payload that
      * cannot be parsed yields "structure unavailable", never its text. */
    private[util] def withheldStructure(data: Data, isJson: Boolean): String = {
        val kind = if (isJson) "JSON" else "XML"
        val size = if (data.staged == null) 0L else data.staged.bytes
        val skeleton =
            try {
                if (isJson && data.isNdJson) {
                    val it = data.recordIterator()
                    try AiSampleValues.jsonSkeletonOfRecords(it, data.staged.arraySource)
                    finally it.close()
                } else if (!isJson && data.staged != null && !data.staged.isEmpty) {
                    val reader = new java.io.InputStreamReader(data.openStream(), StandardCharsets.UTF_8)
                    try AiSampleValues.xmlSkeletonOf(reader, size)
                    finally reader.close()
                } else AiSampleValues.structureUnavailable(kind, size)
            } catch { case _: Exception => AiSampleValues.structureUnavailable(kind, size) }
        val capped = if (skeleton.length > MAX_SKELETON_CHARS) skeleton.substring(0, MAX_SKELETON_CHARS) + "\n…[skeleton truncated]" else skeleton
        val legend =
            if (isJson) "every string is \"<string>\", every number 0, every boolean true; arrays keep one element per distinct shape"
            else "element and attribute names kept, text and attribute values removed; repeated elements are marked"
        "Sample data withheld by configuration (" + AiSampleValues.EnvVar + "=false). Value-free structure of the whole file (" + legend + "):\n" + capped
    }

    private val MAX_SKELETON_CHARS = 4000

    /**
     * Evaluate a plain-English rule against raw JSON/XML data using CodeGen.
     *
     * @param rule   Plain-English validation rule
     * @param data   The JSON or XML payload
     * @param isJson True for JSON, false for XML
     * @return List of (recordIndex, failureReason) tuples
     */
    def evaluateRaw(rule: String, data: Data, isJson: Boolean): List[(Int, String)] =
        evaluateRaw(rule, data, isJson, codegenAI)

    /** Seam for specs: `ai(systemPrompt, userPrompt)` returns the script text. */
    private[datris] def evaluateRaw(rule: String, data: Data, isJson: Boolean, ai: (String, String) => String): List[(Int, String)] =
        runScript(generate(rawPrompt(rule, data, isJson), ai), data, if (isJson) "json" else "xml")

    /** Pipeline run (see the delimited overload). */
    def evaluateRaw(rule: String, data: Data, isJson: Boolean, config: PipelineConfig, note: String => Unit): List[(Int, String)] =
        evaluateRaw(rule, data, isJson, config, note, PipelineScripts, codegenAI)

    /** Seam for specs: script store/records and the model call injected. */
    private[datris] def evaluateRaw(
        rule: String,
        data: Data,
        isJson: Boolean,
        config: PipelineConfig,
        note: String => Unit,
        scripts: PipelineScripts,
        ai: (String, String) => String
    ): List[(Int, String)] = {
        val resolved = scripts.forRun(config, PipelineScripts.DataQuality, Nil, () => generate(rawPrompt(rule, data, isJson), ai))
        note(PipelineScripts.statusLine(resolved))
        PipelineScripts.runResolved(resolved, config.name, PipelineScripts.DataQuality)(s => runScript(s, data, if (isJson) "json" else "xml"))
    }

    private def rawPrompt(rule: String, data: Data, isJson: Boolean): String = {
        val format = if (isJson) "JSON" else "XML"
        val withheld = !AiSampleValues.enabled

        val parseInstruction = if (isJson) {
            "Parse the file as a JSON array of objects using the json module."
        } else {
            "Parse the file as XML. Each child element of the root is one record. Use xml.etree.ElementTree."
        }

        if (withheld)
            s"""Format: $format
               |${withheldStructure(data, isJson)}
               |
               |Rule: "$rule"
               |
               |$parseInstruction""".stripMargin
        else {
            val sample = sampleDocument(data, 2000)
            s"""Format: $format
               |Sample data (first 2000 chars):
               |$sample
               |
               |Rule: "$rule"
               |
               |$parseInstruction""".stripMargin
        }
    }

    /** The first `chars` characters of the document exactly as the script will
      * see it (a JSON array re-wrapped in `[...]`, NDJSON line per record, XML
      * verbatim) — read from the staged file, never the whole payload. */
    private[util] def sampleDocument(data: Data, chars: Int): String = {
        val sb = new java.lang.StringBuilder(chars)
        val staged = data.staged
        if (staged == null || staged.isEmpty) return ""
        if (data.isNdJson) {
            val open = if (staged.arraySource) "[" else ""
            val sep = if (staged.arraySource) "," else "\n"
            sb.append(open)
            val it = data.recordIterator()
            try {
                var first = true
                while (it.hasNext && sb.length < chars) {
                    if (!first) sb.append(sep)
                    sb.append(it.next())
                    first = false
                }
                if (!it.hasNext && staged.arraySource) sb.append("]")
            } finally it.close()
        } else {
            val reader = Files.newBufferedReader(Paths.get(staged.path), StandardCharsets.UTF_8)
            try {
                val buf = new Array[Char](chars)
                var n = reader.read(buf)
                while (n > 0 && sb.length < chars) {
                    sb.append(buf, 0, n)
                    n = reader.read(buf)
                }
            } finally reader.close()
        }
        val text = sb.toString
        if (text.length > chars) text.substring(0, chars) else text
    }

    /** The file handed to a CodeGen script as `sys.argv[1]`, written into the
      * run's staging area (so `JobRunner`'s cleanup reclaims it) by streaming
      * the staged payload — the script contract is unchanged:
      *  - delimited: header line, then the staged rows (byte-equal to the
      *    `(headerLine +: rows).mkString("\n")` the script used to get);
      *  - JSON: one array `[...]` when the payload arrived as an array, else
      *    the NDJSON lines as they are;
      *  - XML / text: the document verbatim.
      * `documentExtension` names the file a verbatim document gets (a JSON
      * pipeline whose payload was staged as text still hands the script a
      * `.json`); null means the staged format's own extension.
      * Shared with `CodeGenTransformationEvaluator`. */
    private[util] def stageInput(data: Data, documentExtension: String = null): Path = {
        val staged = if (data.staged == null) StagedPayload.empty else data.staged
        staged.format match {
            case StagedFormat.Delimited(delimiter) =>
                val (path, writer) = StagingArea.newWriter("codegen-input", "csv")
                try {
                    if (data.header != null) writer.write(data.header.mkString(delimiter))
                    if (!staged.isEmpty && staged.rowCount > 0) {
                        if (data.header != null) writer.write("\n")
                        if (staged.emptyRecordsAreRows) {
                            // A one-column payload: an empty record is a row
                            // of no value, handed to the script as a quoted
                            // empty value (what Python's csv writer writes),
                            // never as a blank line, and with no terminator.
                            val it = data.rowIterator()
                            try {
                                var first = true
                                while (it.hasNext) {
                                    val r = it.next()
                                    if (!first) writer.write("\n")
                                    writer.write(if (r.isEmpty) "\"\"" else r)
                                    first = false
                                }
                            } finally it.close()
                        } else copyText(data.openStream(), writer)
                    }
                } finally writer.close()
                path
            case StagedFormat.NdJson =>
                val (path, writer) = StagingArea.newWriter("codegen-input", "json")
                try {
                    if (staged.arraySource) writer.write("[")
                    val it = data.recordIterator()
                    try {
                        var first = true
                        while (it.hasNext) {
                            if (!first) writer.write(if (staged.arraySource) "," else "\n")
                            writer.write(it.next())
                            first = false
                        }
                    } finally it.close()
                    if (staged.arraySource) writer.write("]")
                } finally writer.close()
                path
            case other =>
                val (path, writer) = StagingArea.newWriter("codegen-input", Option(documentExtension).getOrElse(other.extension))
                try copyText(data.openStream(), writer)
                finally writer.close()
                path
        }
    }

    private def copyText(in: java.io.InputStream, out: java.io.Writer): Unit = {
        val reader = new java.io.InputStreamReader(in, StandardCharsets.UTF_8)
        try {
            val buf = new Array[Char](64 * 1024)
            var n = reader.read(buf)
            while (n >= 0) {
                if (n > 0) out.write(buf, 0, n)
                n = reader.read(buf)
            }
        } finally reader.close()
    }

    /** The generate half: one model call, the script text cleaned of fences. */
    private def generate(userPrompt: String, ai: (String, String) => String): String = {
        logger.info("CodeGen DQ: generating Python validation script")
        val cleanScript = cleanGeneratedScript(ai(SYSTEM_PROMPT, userPrompt))
        logger.info("CodeGen DQ: generated script (" + cleanScript.length + " chars)")
        logger.info("CodeGen DQ: script content:\n" + cleanScript)
        cleanScript
    }

    /** The run half: execute `script` against the staged payload (no model
      * call) and parse its JSON failure list. */
    private[datris] def runScript(script: String, data: Data, fileExtension: String): List[(Int, String)] = {
        // Stream the data into the staging area; the script goes to a temp file
        val dataFile: Path = stageInput(data, fileExtension)
        val scriptFile: Path = Files.createTempFile("dq_codegen_", ".py")

        try {
            Files.write(scriptFile, script.getBytes("UTF-8"))

            val result = executeWithTimeout(scriptFile.toString, dataFile.toString, SCRIPT_TIMEOUT_SECONDS)
            logger.info("CodeGen DQ: script executed, output length: " + result.length + " chars")

            parseFailures(result)
        } catch {
            case e: DatrisException => throw e
            case e: Exception =>
                logger.error("CodeGen DQ script failed", e)
                throw new DatrisException("CodeGen data quality script failed: " + e.getMessage)
        } finally {
            Files.deleteIfExists(dataFile)
            Files.deleteIfExists(scriptFile)
        }
    }

    private def executeWithTimeout(scriptPath: String, dataPath: String, timeoutSec: Int): String = {
        // SECURITY: the script is LLM-generated and shaped by untrusted ingested
        // data. CodeGenRunner runs it in the datris-codegen-runner sidecar (no
        // platform secrets, no server filesystem, internal-only network) when
        // USE_CODEGEN_RUNNER is on; otherwise in-process through SandboxedPython,
        // which only scrubs the environment (it shares this container's files and
        // network). Never use scala.sys.process here; it would inherit the JVM's
        // full secret environment.
        val result = CodeGenRunner.run(Paths.get(scriptPath), Paths.get(dataPath), None, timeoutSec)
        if (result.exitCode != 0) {
            val errOutput = result.stderr.take(1000)
            logger.error("CodeGen script exited with code " + result.exitCode + ": " + errOutput)
            throw new DatrisException("CodeGen validation script failed (exit code " + result.exitCode + "): " + errOutput)
        }
        result.stdout
    }

    private[util] def cleanGeneratedScript(script: String): String = {
        var cleaned = script.trim
        // Remove markdown code fences if present
        if (cleaned.startsWith("```python"))
            cleaned = cleaned.stripPrefix("```python").trim
        else if (cleaned.startsWith("```"))
            cleaned = cleaned.stripPrefix("```").trim
        if (cleaned.endsWith("```"))
            cleaned = cleaned.stripSuffix("```").trim
        cleaned
    }

    private def parseFailures(output: String): List[(Int, String)] = {
        if (output.isEmpty) return List.empty

        val start = output.indexOf('[')
        val end = findMatchingBracket(output, start)
        if (start < 0 || end < 0) {
            val lower = output.toLowerCase
            if (lower.contains("no failures") || lower.contains("all pass") || lower.contains("[]"))
                return List.empty
            throw new DatrisException("CodeGen script output did not contain a JSON array. Output: " + output.take(500))
        }

        val jsonArray = output.substring(start, end + 1).trim
        if (jsonArray == "[]") return List.empty

        val gson = new GsonBuilder().setLenient().create()
        val resultList = gson.fromJson(jsonArray, classOf[java.util.List[java.util.Map[String, Any]]])
        if (resultList == null || resultList.isEmpty)
            return List.empty

        resultList.asScala.flatMap { entry =>
            val index = entry.get("index") match {
                case d: java.lang.Double => d.toInt
                case i: java.lang.Integer => i.toInt
                case _ => -1
            }
            val reason = Option(entry.get("reason")).map(_.toString).getOrElse("")
            if (index < 0 || reason.isEmpty)
                None
            else
                Some((index, reason))
        }.toList
    }

    private def findMatchingBracket(text: String, start: Int): Int = {
        if (start < 0) return -1
        var depth = 0
        for (i <- start until text.length) {
            text.charAt(i) match {
                case '[' => depth += 1
                case ']' => depth -= 1; if (depth == 0) return i
                case _ =>
            }
        }
        -1
    }

    private[util] def escapeDelimiter(d: String): String = d match {
        case "\t" => "\\t"
        case other => other
    }
}
