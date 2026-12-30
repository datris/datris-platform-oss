package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import com.google.gson.Gson
import org.apache.commons.csv.CSVRecord
import org.neo4j.driver.exceptions.Neo4jException
import org.neo4j.driver.{Session, TransactionContext}
import org.slf4j.{Logger, LoggerFactory}

import java.io.{InputStreamReader, Reader}
import java.nio.charset.StandardCharsets
import java.time.format.{DateTimeFormatter, DateTimeFormatterBuilder}
import java.time.{LocalDate, LocalDateTime}
import java.util.Locale
import scala.collection.JavaConverters._
import scala.util.Try

/** Graph destination (`destination.graph`): one node per row over Bolt, plus
  * the configured relationships. The projected CSV body
  * ([[DestSchemaProjector.csvBody]], the bytes the SQL loaders load) is parsed
  * and sent as parameters in batches of [[Neo4jLoader.BatchSize]].
  *
  * Each batch is its own transaction (one transaction over a large load would
  * not fit a small server's heap), so a failed run leaves the batches before
  * it; with key fields a re-run converges. The statements are
  * [[GraphCypher]]'s; the connection is [[Neo4jConnectionUtil]]'s. */
class Neo4jLoader(jobContext: JobContext) {
    private val logger: Logger = LoggerFactory.getLogger(classOf[Neo4jLoader])
    private val config = jobContext.config
    private val statusUtil = jobContext.statusUtil
    private val graph = config.destination.graph

    def process(): Unit = {
        statusUtil.overrideProcessName(this.getClass.getSimpleName)
        statusUtil.info(
            "begin",
            "Loading the data into the graph database" + Neo4jConnectionUtil.databaseOf(graph).map(" " + _).getOrElse("") + ", label: " + graph.label
        )

        // Fail on an empty payload, a missing key column or an unusable config
        // before anything is sent, so nothing is truncated.
        DestSchemaProjector.requireCsvBody(jobContext)
        val plan = Neo4jLoader.plan(graph, loadedFields())

        Neo4jConnectionUtil.withSession(graph, onInfo = msg => statusUtil.info("processing", msg))(load(_, plan))

        sendNotification()
        statusUtil.info("end", "Process completed")
    }

    /** Everything a run sends, on an open session. */
    private[util] def load(session: Session, plan: Neo4jLoader.Plan): Unit = {
        plan.missingSources.foreach(c =>
            statusUtil.warn("processing", "Column '" + c + "' is not in the loaded rows: its relationships are not written in this run")
        )

        createSchema(session, plan)

        if (graph.truncateBeforeWrite) {
            statusUtil.info("processing", "'truncateBeforeWrite' is set, deleting the " + graph.label + " nodes this pipeline wrote")
            statusUtil.info("processing", "Nodes deleted: " + Neo4jConnectionUtil.deleteOwned(session, graph))
        }

        statusUtil.info("processing", "Node statement: " + plan.nodes)
        val (nodes, relationships) = writeRows(session, plan)
        statusUtil.info("processing", "Nodes written: " + nodes)
        plan.relationships.zip(relationships).foreach { case ((r, _), count) =>
            statusUtil.info("processing", "Relationships merged: " + count + " " + r.`type` + " to " + r.targetLabel)
        }
    }

    /** The constraint, then the indexes. MERGE works without them, only slower;
      * a server may refuse one (existing duplicates, no schema rights, other
      * syntax), which is a warning. One that is already there is not. */
    private def createSchema(session: Session, plan: Neo4jLoader.Plan): Unit = {
        def attempt(statement: String)(create: => Unit): Unit =
            try create
            catch {
                case e: InterruptedException => throw e
                case e: Exception =>
                    logger.warn("Graph schema statement refused: " + statement, e)
                    statusUtil.warn(
                        "processing",
                        "Could not create a constraint or index, the load continues: " + statement + ": " + Neo4jLoader.schemaRefusal(e)
                    )
            }

        plan.constraints.foreach { constraint =>
            attempt(constraint) {
                try runSchema(session, constraint)
                catch {
                    case e: Neo4jException if Neo4jLoader.AlreadyConstrained.contains(Neo4jLoader.code(e)) => ()
                    case e: Neo4jException if Neo4jLoader.code(e) == Neo4jLoader.IndexExists && plan.ownLinkIndex.isDefined =>
                        replaceLinkIndex(session, constraint, plan.ownLinkIndex.get)
                }
            }
        }
        plan.indexes.foreach { index =>
            attempt(index) {
                try runSchema(session, index)
                // IF NOT EXISTS does not cover another load creating it at the same moment.
                catch { case e: Neo4jException if Neo4jLoader.AlreadyIndexed.contains(Neo4jLoader.code(e)) => () }
            }
        }
    }

    /** One schema statement in its own transaction. The driver does not retry
      * these, and two loads creating the same rule can deadlock, so a failure
      * the server calls transient is tried again, [[Neo4jLoader.SchemaAttempts]]
      * times in all. An interrupt during the pause ends the load. */
    private def runSchema(session: Session, statement: String, attempts: Int = Neo4jLoader.SchemaAttempts): Unit =
        try session.run(statement).consume()
        catch {
            case e: Neo4jException if attempts > 1 && Neo4jLoader.code(e).startsWith("Neo.TransientError.") =>
                logger.info("Graph schema statement tried again after " + Neo4jLoader.code(e) + ": " + statement)
                try Thread.sleep(Neo4jLoader.SchemaRetryPauseMs)
                catch {
                    case _: InterruptedException =>
                        Thread.currentThread().interrupt()
                        throw new InterruptedException("The load was interrupted while creating a constraint or index")
                }
                runSchema(session, statement, attempts - 1)
        }

    /** The constraint in place of the index a linking pipeline made; an index
      * of any other name stays, and the constraint is refused again. When it is
      * refused (duplicates), the index is made again, or both pipelines would
      * search the whole label. Each statement commits on its own: on Neo4j 5.26
      * a drop rolled back by a refused constraint leaves the server answering
      * every later write to the label with "No index was found". */
    private def replaceLinkIndex(session: Session, constraint: String, index: GraphCypher.LinkIndex): Unit = {
        runSchema(session, index.drop)
        try runSchema(session, constraint)
        catch {
            // Another load of this label made the constraint meanwhile.
            case e: Neo4jException if Neo4jLoader.AlreadyConstrained.contains(Neo4jLoader.code(e)) => ()
            case e: Exception =>
                Try(runSchema(session, index.create)).failed.foreach(f => logger.warn("Graph index not created again: " + index.create, f))
                throw e
        }
    }

    /** Rows sent, and per relationship the rows that had a value for it. */
    private def writeRows(session: Session, plan: Neo4jLoader.Plan): (Long, Seq[Long]) = {
        val input = new StagedRows.TextChunkInputStream(DestSchemaProjector.csvBody(jobContext))
        val reader: Reader = new InputStreamReader(input, StandardCharsets.UTF_8)
        val linked = new Array[Long](plan.relationships.size)
        var rows = 0L
        var batch = new java.util.ArrayList[java.util.Map[String, AnyRef]](Neo4jLoader.BatchSize)

        def flush(): Unit = if (!batch.isEmpty) {
            val withValue = plan.relationships.indices.map(i => batch.asScala.count(Neo4jLoader.relationshipValue(_, i) != null))
            val nodeParams = params("rows" -> batch, "owner" -> graph.ownerId, "ownerName" -> config.name)
            val relParams = params("rows" -> batch)
            session.executeWriteWithoutResult { (tx: TransactionContext) =>
                tx.run(plan.nodes, nodeParams).consume()
                plan.relationships.zip(withValue).foreach { case ((_, statement), n) => if (n > 0) tx.run(statement, relParams).consume() }
            }
            withValue.zipWithIndex.foreach { case (n, i) => linked(i) += n }
            batch = new java.util.ArrayList[java.util.Map[String, AnyRef]](Neo4jLoader.BatchSize)
        }

        try {
            try {
                SqlServerLoader.csvFormat(jobContext).parse(reader).iterator().asScala.foreach { rec: CSVRecord =>
                    val values = plan.fields.indices.map(i => if (i < rec.size()) rec.get(i) else null)
                    batch.add(Neo4jLoader.rowParams(graph, plan.fields, values, rows + 1))
                    rows += 1
                    if (batch.size >= Neo4jLoader.BatchSize) flush()
                }
            } catch {
                case e: Exception if input.failure != null =>
                    val failure = new DatrisException("Failed while projecting rows for the graph load: " + input.failure.getMessage)
                    failure.initCause(input.failure)
                    throw failure
            }
            flush()
            (rows, linked.toSeq)
        } finally Try(reader.close())
    }

    private def params(entries: (String, AnyRef)*): java.util.Map[String, AnyRef] = {
        val m = new java.util.HashMap[String, AnyRef]()
        entries.foreach { case (k, v) => m.put(k, v) }
        m
    }

    /** Destination fields present in the load (a transformation may drop
      * columns), in destination-schema order: the CSV column order. */
    private[util] def loadedFields(): Seq[SchemaField] = {
        val destFields = config.destination.schemaProperties.fields.asScala.toList
        if (jobContext.data.header != null && jobContext.data.header.nonEmpty) {
            val header = jobContext.data.header.map(_.toLowerCase).toSet
            destFields.filter(f => header.contains(f.name.toLowerCase))
        } else destFields
    }

    private def sendNotification(): Unit = {
        val database = Neo4jConnectionUtil.databaseOf(graph)
        val notification = Notification(
            config.name,
            jobContext.metadata.publisherToken,
            jobContext.pipelineToken,
            "neo4j",
            null,
            null,
            null,
            null,
            database.orNull,
            graph.label,
            null
        )
        val jsonNotification = new Gson().toJson(notification)
        val attributes = Map("pipeline" -> config.name, "destination" -> "neo4j", "table" -> graph.label) ++ database.map("database" -> _)

        NotificationUtil.add(DatrisEnvironment.current.pipelineTopic, jsonNotification, attributes)
        statusUtil.info("processing", "notification sent: " + jsonNotification)
    }
}

/** The driver-free half of the loader, public so it can be checked offline. */
object Neo4jLoader {

    /** Rows per transaction. */
    val BatchSize = 1000

    /** How often a schema statement is sent while its failure is transient, and the pause between. */
    private val SchemaAttempts = 3
    private val SchemaRetryPauseMs = 300L

    private val IndexExists = "Neo.ClientError.Schema.IndexAlreadyExists"

    /** The codes of a refused constraint that say the key has one already. */
    private val AlreadyConstrained =
        Set("Neo.ClientError.Schema.EquivalentSchemaRuleAlreadyExists", "Neo.ClientError.Schema.ConstraintAlreadyExists")

    /** The codes of a refused index that say the property has one already: the
      * same index, another one, or a constraint's. */
    private val AlreadyIndexed = AlreadyConstrained + IndexExists

    private def code(e: Neo4jException): String = Option(e.code()).getOrElse("")

    /** Longest server reason a warning repeats: it can quote a key value. */
    private val MaxReason = 1000

    /** Why a schema statement was refused, for the run's status: all lines of
      * the server's message on one line (for duplicates the second line is the
      * one that names the nodes), without the causes the driver adds. A
      * security refusal can quote the secret's user name, so its text is
      * Datris's own. A failure the server did not send reads as elsewhere. */
    private[util] def schemaRefusal(e: Exception): String = e match {
        case n: Neo4jException if code(n) == "Neo.ClientError.Security.Forbidden" => "the secret's 'user' does not have the right to do this"
        case n: Neo4jException if code(n).startsWith("Neo.ClientError.Security.") =>
            "the server refused the login or authorization. Check the secret's 'user' and 'password' on Configuration → Secrets → Platform."
        case n: Neo4jException if code(n).startsWith("Neo.") && n.getMessage != null =>
            if (!n.getMessage.contains("Both Node(")) oneLine(n.getMessage)
            else oneLine(n.getMessage) + " To find and merge nodes with the same key, see \"Two loads creating the same target\" in the Neo4j destination docs."
        case _ => oneLine(ErrorText.messageChain(e))
    }

    /** `text` on one line, without control characters (a quoted key value can
      * hold any, terminal escapes too), cut at [[MaxReason]] between characters. */
    private def oneLine(text: String): String = {
        val line = text.split("\\R").map(_.trim).filter(_.nonEmpty).mkString(" ").replaceAll("\\p{Cc}", " ")
        if (line.length <= MaxReason) line
        else line.take(if (Character.isHighSurrogate(line.charAt(MaxReason - 2))) MaxReason - 2 else MaxReason - 1) + "…"
    }

    /** A run's statements, all built before a connection is opened.
      * `ownLinkIndex` is used only when an index is in the constraint's way.
      * `missingSources` are relationship source columns the rows do not have. */
    case class Plan(
        fields: Seq[SchemaField],
        constraints: Seq[String],
        ownLinkIndex: Option[GraphCypher.LinkIndex],
        indexes: Seq[String],
        nodes: String,
        relationships: Seq[(GraphRelationship, String)],
        missingSources: Seq[String]
    )

    /** The statements that load `fields` (the columns the rows have). Throws
      * for a key column the rows lack, a name that is not a plain identifier
      * or a missing `ownerId`. */
    def plan(graph: GraphConfig, fields: Seq[SchemaField]): Plan = {
        GraphCypher.keysOf(graph).filterNot(k => fields.exists(_.name.equalsIgnoreCase(k))).headOption.foreach(k =>
            throw new DatrisException(
                "Key column '" + k + "' is not in the loaded rows. Check that the transformation keeps it, or change 'destination.graph.keyFields'"
            )
        )
        val relationships = relationshipsOf(graph)
        Plan(
            fields = fields,
            constraints = GraphCypher.constraints(graph),
            ownLinkIndex = GraphCypher.ownLinkIndex(graph),
            indexes = GraphCypher.linkIndexes(graph) :+ GraphCypher.stampIndex(graph),
            nodes = GraphCypher.writeNodes(graph),
            relationships = relationships.zipWithIndex.map { case (r, i) => (r, GraphCypher.relationship(graph, i)) },
            missingSources = relationships.map(_.sourceField).filterNot(s => fields.exists(_.name.equalsIgnoreCase(s))).distinct
        )
    }

    private def relationshipsOf(graph: GraphConfig): List[GraphRelationship] = Option(graph.relationships).map(_.asScala.toList).getOrElse(Nil)

    /** One CSV row as its `$rows` element: `key` (the key columns), `props`
      * (every other column) and `rels` (`r<i>`: relationship i's source value).
      * `fields` are the loaded columns and `values` their cells, in the same
      * order. An empty cell (null or "") is null: on an update it removes the
      * property, as the SQL destinations write NULL. An empty key and a value
      * its column type cannot hold fail, naming the row (`rowNumber`, 1-based)
      * and the column. */
    def rowParams(graph: GraphConfig, fields: Seq[SchemaField], values: Seq[String], rowNumber: Long): java.util.Map[String, AnyRef] = {
        val keys = GraphCypher.keysOf(graph)
        val cells = fields.zip(values).map { case (f, v) => f.name -> convert(f, v, rowNumber) }
        def cell(column: String): AnyRef = cells.collectFirst { case (name, v) if name.equalsIgnoreCase(column) => v }.orNull

        val key = new java.util.HashMap[String, AnyRef]()
        keys.foreach { k =>
            val v = cell(k)
            if (v == null)
                throw new DatrisException(
                    "Row " + rowNumber + " has no value in key column '" + k + "'. Every row needs a value in each of 'destination.graph.keyFields'"
                )
            key.put(k, v)
        }
        val props = new java.util.HashMap[String, AnyRef]()
        cells.foreach { case (name, v) => if (!keys.exists(_.equalsIgnoreCase(name))) props.put(name, v) }
        val rels = new java.util.HashMap[String, AnyRef]()
        relationshipsOf(graph).zipWithIndex.foreach { case (r, i) => rels.put("r" + i, cell(r.sourceField)) }

        val row = new java.util.HashMap[String, AnyRef]()
        row.put("key", key)
        row.put("props", props)
        row.put("rels", rels)
        row
    }

    /** Relationship `index`'s source value in a [[rowParams]] row; null for none. */
    private def relationshipValue(row: java.util.Map[String, AnyRef], index: Int): AnyRef =
        row.get("rels").asInstanceOf[java.util.Map[String, AnyRef]].get("r" + index)

    /** ISO date and time, `T` or a space between them. An offset (`Z`,
      * `+02:00`) is accepted and dropped: the wall-clock time is kept, as
      * PostgreSQL's `timestamp` does. A date alone is its midnight. */
    private val Timestamp: DateTimeFormatter = new DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .append(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
        .appendPattern("[XXX][XX][X]")
        .toFormatter(Locale.ROOT)

    private def timestamp(v: String): LocalDateTime =
        if (v.length <= 10) LocalDate.parse(v).atStartOfDay()
        else LocalDateTime.parse(if (v.charAt(10) == ' ') v.updated(10, 'T') else v, Timestamp)

    /** One cell as the driver value of its column type: int types Long, float,
      * double and decimal Double, boolean Boolean, date LocalDate, timestamp
      * LocalDateTime, anything else the text as it is. */
    private def convert(field: SchemaField, value: String, rowNumber: Long): AnyRef = {
        if (value == null || value.isEmpty) return null
        val declared = Option(field.`type`).map(_.trim.toLowerCase(Locale.ROOT)).getOrElse("string")
        def parsed(parse: String => AnyRef): AnyRef =
            Try(parse(value.trim)).getOrElse(
                throw new DatrisException(
                    "Row " + rowNumber + ", column '" + field.name + "': '" + value.take(100) + "' is not a valid " + declared +
                        " value. Fix the source value, or change the column's type in the destination schema"
                )
            )
        declared.takeWhile(_ != '(').trim match {
            case "int" | "integer" | "smallint" | "tinyint" | "bigint" => parsed(v => java.lang.Long.valueOf(v))
            case "float" | "double" | "decimal" | "numeric" =>
                parsed { v =>
                    // Not Double.parseDouble: it also takes "1d", "0x1p3" and "NaN" (never equal to itself, so no use as a key).
                    val d = new java.math.BigDecimal(v).doubleValue
                    if (d.isInfinite) throw new NumberFormatException(v)
                    java.lang.Double.valueOf(d)
                }
            case "boolean" => java.lang.Boolean.valueOf(SqlServerLoader.normalizeBoolean(value, field.name, rowNumber) == "1")
            case "date" => parsed(v => timestamp(v).toLocalDate)
            case "timestamp" => parsed(v => timestamp(v))
            case _ => value
        }
    }
}
