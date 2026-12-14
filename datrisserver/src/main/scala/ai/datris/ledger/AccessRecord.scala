package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditActorInfo
import com.google.gson.{JsonArray, JsonObject}
import org.bson.Document

import java.time.Instant

/** One dataset a read touched (plans/stories/access-ledger-store-exact-reads.md,
  * Decision 2).
  *   - `datasetId`: the stored `LineageService.DatasetRef.id`; None only where
  *     no id can be built.
  *   - `kind`: the `DatasetRef.kind` (`objectstore`, `snowflake`, `qdrant`, ...).
  *   - `pipelines`: every pipeline that writes it (empty for `not-datris`).
  *   - `resolution`: `exact` | `not-datris` | `unresolved`. */
final case class AccessDataset(datasetId: Option[String], kind: String, pipelines: Seq[String], resolution: String) {
    def toJson: JsonObject = {
        val o = new JsonObject()
        datasetId.foreach(o.addProperty("datasetId", _))
        o.addProperty("kind", kind)
        val arr = new JsonArray()
        Option(pipelines).getOrElse(Nil).foreach(arr.add)
        o.add("pipelines", arr)
        o.addProperty("resolution", resolution)
        o
    }
}

/** What a recorded read touched, resolved on the request thread from the
  * route and the config list ([[AccessLedgerRoutes]]). Holds no SQL text and
  * nothing from the result but its size (`rowCount`). */
final case class ResolvedAccess(
    accessType: String, // rows | search | discovery
    datasets: Seq[AccessDataset],
    pipeline: Option[String] = None, // when the route names one pipeline
    catalog: Option[String] = None, // that pipeline's catalog
    unresolvedReason: Option[String] = None,
    rowCount: Option[Long] = None
) {

    /** `unresolved` when [[unresolvedReason]] is set, else the worst of the
      * datasets (`exact` < `not-datris` < `unresolved`); `exact` when there
      * are none (a find that matched nothing read nothing). */
    def resolution: String = ResolvedAccess.resolutionOf(datasets, unresolvedReason)

    /** True unless the read is `exact`. */
    def flagged: Boolean = resolution != ResolvedAccess.Exact
}

object ResolvedAccess {
    val Exact = "exact"
    val NotDatris = "not-datris"
    val Unresolved = "unresolved"

    private val Rank: Map[String, Int] = Map(Exact -> 0, NotDatris -> 1, Unresolved -> 2)

    def resolutionOf(datasets: Seq[AccessDataset], unresolvedReason: Option[String]): String =
        if (unresolvedReason.isDefined) Unresolved
        else
            Option(datasets).getOrElse(Nil).filter(_ != null).map(_.resolution)
                .foldLeft(Exact)((worst, r) => if (Rank.getOrElse(r, 2) > Rank.getOrElse(worst, 2)) r else worst)
}

/** One access ledger document: one read of landed data
  * (plans/stories/access-ledger-store-exact-reads.md, Decision 2). Nothing
  * from the result is stored but `rowCount`, and no SQL text.
  *
  * `tableName` is the collection, resolved on the request thread; it is not
  * part of the document. Optional fields are left out when None. */
final case class AccessRecord(
    ts: Instant,
    actor: AuditActorInfo,
    route: String, // "POST /api/v1/query/objectstore"
    access: String, // the capability key, "query:objectstore"
    accessType: String,
    datasets: Seq[AccessDataset],
    outcome: String, // success | failure (an open string)
    agentSession: Option[String] = None,
    reason: Option[String] = None,
    incident: Option[String] = None,
    pipeline: Option[String] = None,
    catalog: Option[String] = None,
    unresolvedReason: Option[String] = None,
    rowCount: Option[Long] = None,
    durationMs: Option[Long] = None,
    tableName: String = null,
    /** The owner and team of the key that made the read, as the key had
      * them at read time (`ResolvedKey.owner` / `team`); only for an
      * `api-key` actor, never for the Assistant (its person is
      * `actor.username`). Labels for records, never an access decision. */
    keyOwner: Option[String] = None,
    keyTeam: Option[String] = None
) {

    def resolution: String = ResolvedAccess.resolutionOf(datasets, unresolvedReason)
    def flagged: Boolean = resolution != ResolvedAccess.Exact

    def toJson: JsonObject = {
        val o = new JsonObject()
        o.addProperty("ts", ts.toString)
        o.add("actor", actor.toJson)
        agentSession.foreach(o.addProperty("agentSession", _))
        reason.foreach(o.addProperty("reason", _))
        incident.foreach(o.addProperty("incident", _))
        o.addProperty("route", route)
        o.addProperty("access", access)
        o.addProperty("accessType", accessType)
        pipeline.foreach(o.addProperty("pipeline", _))
        catalog.foreach(o.addProperty("catalog", _))
        keyOwner.foreach(o.addProperty("keyOwner", _))
        keyTeam.foreach(o.addProperty("keyTeam", _))
        val arr = new JsonArray()
        Option(datasets).getOrElse(Nil).filter(_ != null).foreach(d => arr.add(d.toJson))
        o.add("datasets", arr)
        o.addProperty("resolution", resolution)
        o.addProperty("flagged", flagged)
        unresolvedReason.foreach(o.addProperty("unresolvedReason", _))
        rowCount.foreach(n => o.addProperty("rowCount", n))
        o.addProperty("outcome", outcome)
        durationMs.foreach(d => o.addProperty("durationMs", d))
        o
    }

    /** Mongo document: [[toJson]] plus a BSON Date `tsDate` for the index
      * (and the TTL, when `accessLedger.retentionDays` is positive). */
    def toDocument: Document = {
        val doc = Document.parse(toJson.toString)
        doc.put("tsDate", java.util.Date.from(ts))
        doc
    }
}
