package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.DatrisEnvironment
import ai.datris.util.{MongoDBUtil, NoSQLDbUtil}
import com.google.gson.{JsonArray, JsonObject}
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.{Filters, Sorts}
import org.bson.Document
import org.bson.conversions.Bson
import org.bson.json.{JsonMode, JsonWriterSettings}
import org.bson.types.ObjectId

import java.time.Instant
import java.util.concurrent.TimeUnit
import scala.collection.JavaConverters._

/** Read side of the data access ledger (plans/stories/access-ledger-api-mcp-ui.md):
  * filtered, cursor-paged queries over `{env}-access-ledger`, the CSV
  * export's stream, the UI's facet lists, and the incident evidence's
  * "which agents read this". Modelled on `AuditLogIO`.
  *
  * Reads only (find and distinct), through the collection the writer uses
  * (`AccessLedger.collectionOverride` when a spec sets it, else the Mongo
  * config store). Reading the ledger is not itself a ledger record.
  *
  * Every filter value is data: each is compared for equality
  * (`Filters.eq`, which a value holding `$` or a JSON object cannot turn into
  * an operator), except a `dataset` that does not start with `dataset:`,
  * which is a case-insensitive substring of `datasets.datasetId` with the
  * value quoted (`Pattern.quote`). That substring cannot use an index, so
  * every read is bounded in server time ([[QueryMaxTimeMs]],
  * [[ExportMaxTimeMs]]): a heavy filter on a large collection fails with
  * `MongoExecutionTimeoutException` (the API answers 503 asking for a
  * narrower filter, such as `since`) rather than holding a connection. */
object AccessLedgerIO {

    val DefaultLimit = 100
    val MaxLimit = 1000
    val ExportMaxRows = 50000

    /** Server-side time bound of a page, facet or evidence read. */
    val QueryMaxTimeMs: Long = 15000L

    /** Server-side time bound of the export's whole cursor. */
    val ExportMaxTimeMs: Long = 120000L

    /** Facet lists cover the records of the last this many days. */
    val FacetWindowDays: Long = 30L

    /** Resolution values a record can hold. */
    val Resolutions: Set[String] = Set(ResolvedAccess.Exact, ResolvedAccess.NotDatris, ResolvedAccess.Unresolved)

    private val jsonSettings = JsonWriterSettings.builder().outputMode(JsonMode.RELAXED).build()

    case class Query(
        since: Option[Instant] = None,
        until: Option[Instant] = None,
        actor: Option[String] = None, // actor.label, exact
        actorType: Option[String] = None, // actor.type, exact
        keyOwner: Option[String] = None, // exact
        keyTeam: Option[String] = None, // exact
        dataset: Option[String] = None, // "dataset:..." exact datasetId, else a case-insensitive literal substring
        pipeline: Option[String] = None, // the record's pipeline or a pipeline writing one of its datasets, exact
        resolution: Option[String] = None, // exact | not-datris | unresolved
        flagged: Option[Boolean] = None,
        accessType: Option[String] = None, // rows | search | discovery
        outcome: Option[String] = None,
        limit: Int = DefaultLimit, // 1..MaxLimit; below 1 = DefaultLimit
        cursor: Option[String] = None // the last _id of the previous page
    )

    case class Page(entries: List[Document], nextCursor: Option[String])

    /** The ledger's collection, or None when the config store is not Mongo. */
    private def collection(): Option[MongoCollection[Document]] = {
        val table = DatrisEnvironment.current.accessLedgerTableName
        val o = AccessLedger.collectionOverride
        if (o != null) Some(o(table))
        else
            NoSQLDbUtil match {
                case m: MongoDBUtil => Some(m.collection(table))
                case _ => None
            }
    }

    private[ledger] def filterFor(q: Query): Bson = {
        val parts = List.newBuilder[Bson]
        q.since.foreach(s => parts += Filters.gte("tsDate", java.util.Date.from(s)))
        q.until.foreach(u => parts += Filters.lte("tsDate", java.util.Date.from(u)))
        q.actor.foreach(a => parts += Filters.eq("actor.label", a))
        q.actorType.foreach(t => parts += Filters.eq("actor.type", t))
        q.keyOwner.foreach(o => parts += Filters.eq("keyOwner", o))
        q.keyTeam.foreach(t => parts += Filters.eq("keyTeam", t))
        q.dataset.foreach { d =>
            if (d.startsWith("dataset:")) parts += Filters.eq("datasets.datasetId", d)
            else {
                // Text matches a dataset id or the table name of a not-datris entry (review round 1, finding 1).
                val quoted = java.util.regex.Pattern.quote(d)
                parts += Filters.or(Filters.regex("datasets.datasetId", quoted, "i"), Filters.regex("datasets.table", quoted, "i"))
            }
        }
        q.pipeline.foreach(p => parts += Filters.or(Filters.eq("pipeline", p), Filters.eq("datasets.pipelines", p)))
        q.resolution.foreach(r => parts += Filters.eq("resolution", r))
        q.flagged.foreach(f => parts += Filters.eq("flagged", f))
        q.accessType.foreach(t => parts += Filters.eq("accessType", t))
        q.outcome.foreach(o => parts += Filters.eq("outcome", o))
        q.cursor.filter(ObjectId.isValid).foreach(c => parts += Filters.lt("_id", new ObjectId(c)))
        val all = parts.result()
        if (all.isEmpty) new Document() else Filters.and(all.asJava)
    }

    private def pageSize(limit: Int): Int = if (limit < 1) DefaultLimit else math.min(limit, MaxLimit)

    /** Newest first (`_id` order: one writer thread mints them in order). */
    def query(q: Query): Page = {
        val coll = collection().getOrElse(return Page(Nil, None))
        val limit = pageSize(q.limit)
        val docs = coll
            .find(filterFor(q))
            .sort(Sorts.descending("_id"))
            .limit(limit + 1)
            .maxTime(QueryMaxTimeMs, TimeUnit.MILLISECONDS)
            .asScala
            .toList
        val page = docs.take(limit)
        val next = if (docs.size > limit) page.lastOption.map(_.getObjectId("_id").toHexString) else None
        Page(page, next)
    }

    /** Streams the matching records, newest first, at most `max`, to `f`
      * (the CSV export); `f` returning is the only buffering. The count of
      * records passed to `f`. */
    def foreachMatching(q: Query, max: Int)(f: Document => Unit): Int = foreachWhile(q, max)(d => { f(d); true })

    /** As [[foreachMatching]], stopping before a record for which `f`
      * answers false (that record is not counted). */
    def foreachWhile(q: Query, max: Int)(f: Document => Boolean): Int = {
        val coll = collection().getOrElse(return 0)
        var n = 0
        val it = coll
            .find(filterFor(q))
            .sort(Sorts.descending("_id"))
            .limit(math.max(0, max))
            .maxTime(ExportMaxTimeMs, TimeUnit.MILLISECONDS)
            .iterator()
        try {
            var go = true
            while (go && n < max && it.hasNext) {
                if (f(it.next())) n += 1 else go = false
            }
        } finally it.close()
        n
    }

    /** The stored document with `_id` as `id` and the BSON date dropped
      * (`ts` is the ISO string). */
    def toPublicJson(doc: Document): JsonObject = {
        val copy = new Document(doc)
        val id = Option(copy.getObjectId("_id")).map(_.toHexString)
        copy.remove("_id")
        copy.remove("tsDate")
        val obj = com.google.gson.JsonParser.parseString(copy.toJson(jsonSettings)).getAsJsonObject
        id.foreach(obj.addProperty("id", _))
        obj
    }

    private[datris] final case class CachedFacets(json: JsonObject, expiresAt: Long)

    /** Facets for 60 seconds, per tenant environment and collection
      * (review round 1, finding 4; as `AuditLogIO.facets`). Process-wide:
      * `GlobalStateSnapshot` records its size and `GlobalStateLeakReporter`
      * reports one left filled. */
    private[datris] val facetCache = new java.util.concurrent.ConcurrentHashMap[String, CachedFacets]()
    private val FacetTtlMs = 60000L

    private def facetKey: String = {
        val env = DatrisEnvironment.current
        String.valueOf(env.environment) + "|" + String.valueOf(env.accessLedgerTableName)
    }

    /** Distinct values seen in the last [[FacetWindowDays]] days, for the
      * UI's filter lists: actors, actor types, key owners and teams,
      * pipelines; cached 60 seconds. Each list is a bounded distinct. A
      * failed read is not cached. */
    def facets(): JsonObject = {
        val key = facetKey
        val now = System.currentTimeMillis()
        val hit = facetCache.get(key)
        if (hit != null && hit.expiresAt > now) return hit.json.deepCopy()
        val fresh = readFacets()
        facetCache.put(key, CachedFacets(fresh.deepCopy(), now + FacetTtlMs))
        fresh
    }

    private def readFacets(): JsonObject = {
        val out = new JsonObject()
        val fields = Seq("actors" -> "actor.label", "actorTypes" -> "actor.type", "keyOwners" -> "keyOwner", "keyTeams" -> "keyTeam", "pipelines" -> "pipeline")
        collection() match {
            case None => fields.foreach { case (k, _) => out.add(k, new JsonArray()) }
            case Some(coll) =>
                val window = Filters.gte("tsDate", java.util.Date.from(Instant.now().minusSeconds(FacetWindowDays * 86400L)))
                fields.foreach { case (k, field) =>
                    val arr = new JsonArray()
                    coll
                        .distinct(field, window, classOf[String])
                        .maxTime(QueryMaxTimeMs, TimeUnit.MILLISECONDS)
                        .asScala
                        .toList
                        .filter(_ != null)
                        .sorted
                        .foreach(arr.add)
                    out.add(k, arr)
                }
        }
        out.addProperty("windowDays", FacetWindowDays)
        out
    }

    /** Actor types that are agents: an API key and the in-platform Assistant. */
    val AgentActorTypes: Seq[String] = Seq("api-key", "assistant")

    /** Outcomes that are reads (a read refused by policy is not). */
    val ReadOutcomes: Seq[String] = Seq("success", "failure")

    /** Distinct actor labels of agents (API keys and the Assistant, never a
      * person, a tap or the platform) with a read since `since`, success or
      * store failure, of a dataset in `datasetIds` (exact ids) or naming a
      * pipeline in `pipelines`. Empty when there is nothing to look for. */
    /** When the oldest record still stored was made (`_id` order, one
      * indexed read); None when there is none or the store is not Mongo. */
    def oldestRecordAt(): Option[Instant] = {
        val coll = collection().getOrElse(return None)
        Option(coll.find(new Document()).sort(Sorts.ascending("_id")).limit(1).maxTime(QueryMaxTimeMs, TimeUnit.MILLISECONDS).first()).flatMap { d =>
            Option(d.get("tsDate")).collect { case dt: java.util.Date => dt.toInstant }
                .orElse(Option(d.getString("ts")).flatMap(t => scala.util.Try(Instant.parse(t)).toOption))
        }
    }

    def agentsThatRead(datasetIds: Seq[String], pipelines: Seq[String], since: Instant): List[String] = {
        val ids = Option(datasetIds).getOrElse(Nil).filter(_ != null).distinct
        val ps = Option(pipelines).getOrElse(Nil).filter(_ != null).distinct
        if (ids.isEmpty && ps.isEmpty) return Nil
        val coll = collection().getOrElse(return Nil)
        val what = List.newBuilder[Bson]
        if (ids.nonEmpty) what += Filters.in("datasets.datasetId", ids.asJava)
        if (ps.nonEmpty) what += Filters.in("pipeline", ps.asJava)
        val filter = Filters.and(
            Filters.gte("tsDate", java.util.Date.from(since)),
            Filters.in("actor.type", AgentActorTypes.asJava),
            Filters.in("outcome", ReadOutcomes.asJava),
            Filters.or(what.result().asJava)
        )
        coll.distinct("actor.label", filter, classOf[String]).maxTime(QueryMaxTimeMs, TimeUnit.MILLISECONDS).asScala.toList.filter(_ != null).distinct.sorted
    }
}
