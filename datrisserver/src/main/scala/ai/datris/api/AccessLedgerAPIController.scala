package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditLog
import ai.datris.config.RequiresRole
import ai.datris.ledger.{AccessLedger, AccessLedgerIO}
import ai.datris.model.DatrisEnvironment
import com.google.common.base.Throwables
import com.google.gson.{Gson, JsonArray, JsonObject}
import com.mongodb.MongoExecutionTimeoutException
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.bson.Document
import org.slf4j.{Logger, LoggerFactory}
import org.springframework.http.{HttpStatus, MediaType, ResponseEntity}
import org.springframework.web.bind.annotation._

import java.time.Instant
import scala.collection.JavaConverters._

/** Read access to the data access ledger (plans/stories/access-ledger-api-mcp-ui.md):
  * a filtered page, the facet lists, the status, and a CSV export. No
  * mutation route: records are removed only by the retention TTL.
  *
  * Gating as the audit log: `@RequiresRole(admin)` for sessions; the routes
  * are capability-mapped to `access-ledger:read`, which full-access keys hold
  * implicitly and a scoped key must be issued explicitly; a caller limited to
  * a catalog or to what it created is refused install-wide
  * (`CapabilityRoutes.InstallWideForLimited`).
  *
  * Ledger off: the page, facets and status answer 200 `{"enabled": false}`
  * (the UI shows how to turn it on). Reading the ledger is neither a ledger
  * record nor audited; the export is audited (`access-ledger` / `export`). */
@RestController
@RequestMapping(Array("/api/v1/access-ledger"))
@RequiresRole(Array("admin"))
class AccessLedgerAPIController {
    private val logger: Logger = LoggerFactory.getLogger(classOf[AccessLedgerAPIController])
    private val gson = new Gson()

    @GetMapping(produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def list(
        @RequestParam(name = "since", required = false) since: String,
        @RequestParam(name = "until", required = false) until: String,
        @RequestParam(name = "actor", required = false) actor: String,
        @RequestParam(name = "actorType", required = false) actorType: String,
        @RequestParam(name = "keyOwner", required = false) keyOwner: String,
        @RequestParam(name = "keyTeam", required = false) keyTeam: String,
        @RequestParam(name = "dataset", required = false) dataset: String,
        @RequestParam(name = "pipeline", required = false) pipeline: String,
        @RequestParam(name = "resolution", required = false) resolution: String,
        @RequestParam(name = "flagged", required = false) flagged: java.lang.Boolean,
        @RequestParam(name = "accessType", required = false) accessType: String,
        @RequestParam(name = "outcome", required = false) outcome: String,
        @RequestParam(name = "limit", required = false) limit: Integer,
        @RequestParam(name = "cursor", required = false) cursor: String
    ): ResponseEntity[String] =
        try {
            if (!AccessLedger.enabled) return ok(disabledJson(withEntries = true))
            val q = AccessLedgerAPIController.buildQuery(
                since,
                until,
                actor,
                actorType,
                keyOwner,
                keyTeam,
                dataset,
                pipeline,
                resolution,
                flagged,
                accessType,
                outcome,
                limit,
                cursor
            )
            val page = AccessLedgerIO.query(q)
            val entries = new JsonArray()
            page.entries.foreach(d => entries.add(AccessLedgerIO.toPublicJson(d)))
            val out = new JsonObject()
            out.addProperty("enabled", true)
            out.add("entries", entries)
            page.nextCursor.foreach(out.addProperty("nextCursor", _))
            ok(out)
        } catch {
            case e: IllegalArgumentException => error(HttpStatus.BAD_REQUEST, e.getMessage)
            case _: MongoExecutionTimeoutException => error(HttpStatus.SERVICE_UNAVAILABLE, AccessLedgerAPIController.TimeoutMessage)
            case e: Exception =>
                logger.error("Error listing the access ledger: " + Throwables.getStackTraceAsString(e))
                error(HttpStatus.INTERNAL_SERVER_ERROR, "The access ledger could not be read.")
        }

    /** Distinct actors, actor types, key owners and teams, and pipelines seen
      * in the last 30 days, for the UI's filter lists. */
    @GetMapping(path = Array("/facets"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def facets(): ResponseEntity[String] =
        try {
            if (!AccessLedger.enabled) return ok(disabledJson(withEntries = false))
            val out = AccessLedgerIO.facets()
            out.addProperty("enabled", true)
            ok(out)
        } catch {
            case _: MongoExecutionTimeoutException => error(HttpStatus.SERVICE_UNAVAILABLE, AccessLedgerAPIController.TimeoutMessage)
            case e: Exception =>
                logger.error("Error reading access ledger facets: " + Throwables.getStackTraceAsString(e))
                error(HttpStatus.INTERNAL_SERVER_ERROR, "The access ledger could not be read.")
        }

    /** Whether the ledger records reads, its retention and strict mode, and
      * its queue counters. */
    @GetMapping(path = Array("/status"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def status(): ResponseEntity[String] = {
        val out = if (AccessLedger.enabled) new JsonObject() else disabledJson(withEntries = false)
        out.addProperty("enabled", AccessLedger.enabled)
        val env = DatrisEnvironment.values
        if (env != null) {
            out.addProperty("retentionDays", env.accessLedgerRetentionDays)
            out.addProperty("strict", env.accessLedgerStrict)
        }
        out.addProperty("dropped", AccessLedger.droppedCount)
        out.addProperty("unrecorded", AccessLedger.unrecordedCount)
        out.addProperty("queueDepth", AccessLedger.queueDepth)
        ok(out)
    }

    /** CSV of the filter, newest first: one row per dataset a record touched
      * (one row for a record with none), at most 50,000 rows, whole records
      * only. Streamed. The export is recorded in the audit log. */
    @GetMapping(path = Array("/export"), produces = Array("text/csv"))
    def export(
        @RequestParam(name = "since", required = false) since: String,
        @RequestParam(name = "until", required = false) until: String,
        @RequestParam(name = "actor", required = false) actor: String,
        @RequestParam(name = "actorType", required = false) actorType: String,
        @RequestParam(name = "keyOwner", required = false) keyOwner: String,
        @RequestParam(name = "keyTeam", required = false) keyTeam: String,
        @RequestParam(name = "dataset", required = false) dataset: String,
        @RequestParam(name = "pipeline", required = false) pipeline: String,
        @RequestParam(name = "resolution", required = false) resolution: String,
        @RequestParam(name = "flagged", required = false) flagged: java.lang.Boolean,
        @RequestParam(name = "accessType", required = false) accessType: String,
        @RequestParam(name = "outcome", required = false) outcome: String,
        request: HttpServletRequest,
        response: HttpServletResponse
    ): Unit = {
        def json(status: HttpStatus, body: String): Unit = {
            response.setStatus(status.value())
            response.setContentType("application/json")
            response.getWriter.write(body)
        }
        if (!AccessLedger.enabled) return json(HttpStatus.NOT_FOUND, gson.toJson(disabledJson(withEntries = false)))
        val q =
            try
                AccessLedgerAPIController.buildQuery(
                    since,
                    until,
                    actor,
                    actorType,
                    keyOwner,
                    keyTeam,
                    dataset,
                    pipeline,
                    resolution,
                    flagged,
                    accessType,
                    outcome,
                    null,
                    null
                )
            catch { case e: IllegalArgumentException => return json(HttpStatus.BAD_REQUEST, errorJson(e.getMessage)) }
        response.setStatus(HttpStatus.OK.value())
        response.setContentType("text/csv; charset=utf-8")
        response.setHeader("Content-Disposition", "attachment; filename=\"datris-access-ledger.csv\"")
        val w = response.getWriter
        w.write(AccessLedgerAPIController.CsvHeader + "\n")
        var rows = 0
        // Why the export stopped short, if it did (review round 1, finding 2).
        var stopped: Option[String] = None
        try
            AccessLedgerIO.foreachWhile(q, AccessLedgerIO.ExportMaxRows + 1) { d =>
                val lines = AccessLedgerAPIController.csvRows(d)
                if (rows + lines.size > AccessLedgerIO.ExportMaxRows) {
                    stopped = Some(AccessLedgerAPIController.StopRowCap)
                    false
                } else {
                    val before = rows
                    lines.foreach { l => w.write(l); w.write("\n") }
                    rows += lines.size
                    // A PrintWriter swallows IOExceptions: check now and then, and stop
                    // reading once the client has gone.
                    if (rows / AccessLedgerAPIController.CheckEveryRows != before / AccessLedgerAPIController.CheckEveryRows && w.checkError()) {
                        stopped = Some(AccessLedgerAPIController.StopDisconnected)
                        false
                    } else true
                }
            }
        catch {
            case e: Exception =>
                // The header is already sent: the marker line below says the file is cut short.
                logger.warn("Access ledger export stopped after " + rows + " rows: " + e.getClass.getSimpleName)
                stopped = Some(e match {
                    case _: MongoExecutionTimeoutException => AccessLedgerAPIController.StopReadTimeout
                    case _ => AccessLedgerAPIController.StopReadError
                })
        }
        stopped.foreach {
            case AccessLedgerAPIController.StopDisconnected => // nobody to tell
            case why => w.write(AccessLedgerAPIController.truncatedMarker(why) + "\n")
        }
        w.flush()
        val delivered = !w.checkError()

        val md = new JsonObject()
        md.addProperty("rows", rows)
        stopped.foreach { why =>
            md.addProperty("truncated", true)
            md.addProperty("truncatedReason", why)
        }
        if (!delivered) md.addProperty("delivered", false)
        Seq(
            "since" -> since,
            "until" -> until,
            "actor" -> actor,
            "actorType" -> actorType,
            "keyOwner" -> keyOwner,
            "keyTeam" -> keyTeam,
            "dataset" -> dataset,
            "pipeline" -> pipeline,
            "resolution" -> resolution,
            "flagged" -> Option(flagged).map(_.toString).orNull,
            "accessType" -> accessType,
            "outcome" -> outcome
        ).foreach { case (k, v) => if (v != null && v.nonEmpty) md.addProperty(k, v) }
        AuditLog.record(request, "access-ledger", "export", "access-ledger", DatrisEnvironment.current.accessLedgerTableName, metadata = md)
    }

    // ------------------------------------------------------------------

    private def ok(o: JsonObject): ResponseEntity[String] = new ResponseEntity[String](gson.toJson(o), HttpStatus.OK)

    private def error(status: HttpStatus, msg: String): ResponseEntity[String] = ResponseEntity.status(status).body[String](errorJson(msg))

    private def errorJson(msg: String): String = {
        val o = new JsonObject()
        o.addProperty("error", Option(msg).getOrElse(""))
        gson.toJson(o)
    }

    private def disabledJson(withEntries: Boolean): JsonObject = {
        val o = new JsonObject()
        o.addProperty("enabled", false)
        if (withEntries) o.add("entries", new JsonArray())
        o.addProperty("message", AccessLedgerAPIController.DisabledMessage)
        o
    }
}

object AccessLedgerAPIController {

    val DisabledMessage: String =
        "The data access ledger is off, so reads are not recorded. Remove USE_ACCESS_LEDGER=false from .env and recreate the datris container " +
            "(`docker compose up -d datris`) to turn it on."

    val TimeoutMessage: String =
        "The access ledger read took too long. Narrow the filter (for example add since, or give a dataset id instead of text) and try again."

    /** The export's columns. */
    val CsvColumns: Seq[String] = Seq(
        "ts",
        "actorType",
        "actor",
        "keyOwner",
        "keyTeam",
        "onBehalfOf",
        "agentSession",
        "reason",
        "route",
        "access",
        "accessType",
        "pipeline",
        "datasetId",
        "table",
        "resolution",
        "flagged",
        "rowCount",
        "outcome"
    )

    val CsvHeader: String = CsvColumns.mkString(",")

    /** Why an export stopped short: the 50,000-row cap, a read past its time
      * limit, any other error (a failed read, a record that could not be
      * written), or a client that went away. */
    val StopRowCap = "row-cap"
    val StopReadTimeout = "read-timeout"
    val StopReadError = "read-error"
    val StopDisconnected = "client-disconnected"

    /** How often (rows) the export checks the writer for a gone client. */
    private[api] val CheckEveryRows = 1000

    /** The last line of an export that stopped short (documented): a CSV
      * consumer sees it as a one-field row starting with `#`. It never holds a
      * double quote, which is how the UI tells it from a data cell. */
    def truncatedMarker(why: String): String = why match {
        case StopRowCap =>
            "# truncated: more records match than the 50,000-row export limit; narrow the filter (for example a later since) and export again"
        case StopReadTimeout =>
            "# truncated: the export stopped early because the ledger could not be read in time; narrow the filter and export again"
        case _ => "# truncated: the export stopped early because of an error; try the export again"
    }

    private def opt(s: String): Option[String] = Option(s).map(_.trim).filter(_.nonEmpty)

    private def parseInstant(name: String, s: String): Option[Instant] =
        opt(s).map { v =>
            try Instant.parse(v)
            catch {
                case _: Exception =>
                    try Instant.ofEpochMilli(v.toLong)
                    catch { case _: Exception => throw new IllegalArgumentException(name + " must be an ISO-8601 instant or epoch millis") }
            }
        }

    private[api] def buildQuery(
        since: String,
        until: String,
        actor: String,
        actorType: String,
        keyOwner: String,
        keyTeam: String,
        dataset: String,
        pipeline: String,
        resolution: String,
        flagged: java.lang.Boolean,
        accessType: String,
        outcome: String,
        limit: Integer,
        cursor: String
    ): AccessLedgerIO.Query =
        AccessLedgerIO.Query(
            since = parseInstant("since", since),
            until = parseInstant("until", until),
            actor = opt(actor),
            actorType = opt(actorType),
            keyOwner = opt(keyOwner),
            keyTeam = opt(keyTeam),
            dataset = opt(dataset),
            pipeline = opt(pipeline),
            resolution = opt(resolution),
            flagged = Option(flagged).map(_.booleanValue()),
            accessType = opt(accessType),
            outcome = opt(outcome),
            limit = if (limit == null) AccessLedgerIO.DefaultLimit else limit.intValue(),
            cursor = opt(cursor)
        )

    /** The CSV lines of one record: one per dataset, one when it has none. */
    private[api] def csvRows(d: Document): Seq[String] = {
        val actor = Option(d.get("actor", classOf[Document])).getOrElse(new Document())
        def s(doc: Document, k: String): String = Option(doc.get(k)).map(_.toString).getOrElse("")
        val actorType = s(actor, "type")
        val head = Seq(
            s(d, "ts"),
            actorType,
            s(actor, "label"),
            s(d, "keyOwner"),
            s(d, "keyTeam"),
            if (actorType == "assistant") s(actor, "username") else "",
            s(d, "agentSession"),
            s(d, "reason"),
            s(d, "route"),
            s(d, "access"),
            s(d, "accessType"),
            s(d, "pipeline")
        )
        val tail = Seq(s(d, "resolution"), s(d, "flagged"), s(d, "rowCount"), s(d, "outcome"))
        val datasets = Option(d.getList("datasets", classOf[Document])).map(_.asScala.toList).getOrElse(Nil).filter(_ != null)
        val middles = if (datasets.isEmpty) Seq(Seq("", "")) else datasets.map(ds => Seq(s(ds, "datasetId"), s(ds, "table")))
        middles.map(m => (head ++ m ++ tail).map(AuditLogAPIController.csvEscape).mkString(","))
    }
}
