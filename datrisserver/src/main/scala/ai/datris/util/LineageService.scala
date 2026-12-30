package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import com.google.gson.{Gson, JsonArray, JsonObject}
import org.slf4j.LoggerFactory

import scala.collection.JavaConverters._

/** Deterministic lineage: the graph Source → Tap → Pipeline → Dataset →
  * Catalog built purely from stored configuration — no AI, no inference, no
  * new storage. Freshness per pipeline comes from the status summaries, the
  * tap staleness classification is shared with [[ActivitySignals]] so the
  * catalog and the activity dashboard never disagree, and the incremental
  * cursor comes from [[TapStateIO]].
  *
  * Node ids are `type:name` (`dataset` names are destination coordinates,
  * e.g. `postgres:datris.public.orders`). Column-level lineage and
  * OpenLineage export are additive on top of this graph, not part of it.
  */
object LineageService {

    private val logger = LoggerFactory.getLogger(getClass)
    private val gson = new Gson()

    private val FreshnessWindowMs = 30L * 86400000L
    private val MaxRows = 5000
    private val cacheTtlMs = 60000L

    /** How far back run-lineage docs are scanned for datasets a pipeline
      * landed into under an earlier destination config ("historical") and for
      * edge evidence counts. */
    private val EvidenceWindowDays = 90
    private val ObservedWindowMs = EvidenceWindowDays.toLong * 86400000L
    private val ObservedMaxRows = 5000
    private val MaxRecentRuns = 50

    /** What actually traversed an edge inside the evidence window (plan L5a):
      * aggregated from recorded runs (pipeline edges) or the tap run log
      * (source → tap). An edge without evidence is a configuration claim. */
    case class EdgeEvidence(runs: Int, records: Long, lastRunAt: String, lastStatus: String, failedRuns: Int) {
        def toJson: JsonObject = {
            val o = new JsonObject()
            o.addProperty("runs", runs)
            o.addProperty("records", records)
            if (lastRunAt != null) o.addProperty("lastRunAt", lastRunAt)
            if (lastStatus != null) o.addProperty("lastStatus", lastStatus)
            o.addProperty("failedRuns", failedRuns)
            o.addProperty("windowDays", EvidenceWindowDays)
            o
        }
    }

    /** Authority of a dataset node (plan L5b): `authoritative` (the system of
      * record), `derived` (a copy — rollup, replica, index, or historical), or
      * `undeclared` (more than one candidate and no declaration). Declared,
      * never inferred. */
    val AuthorityAuthoritative = "authoritative"
    val AuthorityDerived = "derived"
    val AuthorityUndeclared = "undeclared"

    /** `historical` marks a dataset (or the edge into it) that no current
      * config lands into but a recorded run did — the destination changed
      * since. `tags` come straight from the tap/pipeline definition.
      * `format` is the objectstore dataset's effective file format (iceberg,
      * parquet, orc) — a label only, never part of the id; absent on every
      * other node type so their JSON is unchanged. `owner` is the stored
      * tap's or pipeline's `createdByKeyLabel`, kept so a caller's
      * `owner=self` scope is judged on the stored item
      * (plans/stories/scoped-key-read-routes.md, Part B); it is never
      * written to the node's JSON. */
    case class Node(
        id: String,
        nodeType: String,
        name: String,
        catalog: Option[String] = None,
        tags: List[String] = Nil,
        historical: Boolean = false,
        authority: Option[String] = None,
        format: Option[String] = None,
        owner: Option[String] = None
    ) {
        def toJson: JsonObject = {
            val o = new JsonObject()
            o.addProperty("id", id)
            o.addProperty("type", nodeType)
            o.addProperty("name", name)
            catalog.foreach(o.addProperty("catalog", _))
            if (tags.nonEmpty) { val t = new JsonArray(); tags.foreach(t.add); o.add("tags", t) }
            if (historical) o.addProperty("historical", true)
            authority.foreach(o.addProperty("authority", _))
            format.foreach(o.addProperty("format", _))
            o
        }
    }

    case class Edge(from: String, to: String, historical: Boolean = false, evidence: Option[EdgeEvidence] = None) {
        def toJson: JsonObject = {
            val o = new JsonObject()
            o.addProperty("from", from)
            o.addProperty("to", to)
            if (historical) o.addProperty("historical", true)
            evidence.foreach(e => o.add("evidence", e.toJson))
            o
        }
    }

    /** A dataset a recorded run wrote: (pipeline name, dataset node id). */
    case class ObservedDataset(pipeline: String, datasetId: String)

    private def tagsOf(l: java.util.List[String]): List[String] =
        if (l == null) Nil else l.asScala.toList.filter(t => t != null && t.trim.nonEmpty).map(_.trim)

    case class Graph(nodes: List[Node], edges: List[Edge]) {
        def toJson: JsonObject = {
            val o = new JsonObject()
            val n = new JsonArray(); nodes.foreach(x => n.add(x.toJson)); o.add("nodes", n)
            val e = new JsonArray(); edges.foreach(x => e.add(x.toJson)); o.add("edges", e)
            o
        }
    }

    /** Coords that describe a dataset without locating it. They appear in the
      * node JSON but stay out of `DatasetRef.name`, because stored
      * RunLineageOutput.datasetId keys on `id` = "dataset:" + name and adding
      * them to the join would re-key every existing node. */
    val DescriptiveCoords: Set[String] = Set("format")

    /** One landed dataset: destination kind + its coordinates. */
    case class DatasetRef(kind: String, coords: List[(String, String)]) {
        def name: String =
            kind + ":" + coords.filterNot(c => DescriptiveCoords.contains(c._1)).map(_._2).filter(v => v != null && v.nonEmpty).mkString(".")
        def id: String = "dataset:" + name

        /** The `format` descriptive coord, when the destination has one. */
        def format: Option[String] = coords.collectFirst { case ("format", v) if v != null && v.nonEmpty => v }
        def toJson: JsonObject = {
            val o = new JsonObject()
            o.addProperty("kind", kind)
            coords.foreach { case (k, v) => if (v != null && v.nonEmpty) o.addProperty(k, v) }
            o
        }
    }

    /** The dataset a vector store container is, from the store key
      * (`qdrant`, `weaviate`, `pgvector`, `milvus`, `chroma`), the container
      * name as the destination or a search request names it, and (pgvector
      * only) its schema, `public` when None. [[datasets]] builds every vector
      * destination's ref through this, so a search request that names a
      * container no pipeline writes (the access ledger's `not-datris`) gets
      * the id a pipeline writing it would store. */
    def vectorDatasetRef(store: String, container: String, schema: Option[String]): DatasetRef =
        store match {
            case "pgvector" => DatasetRef("pgvector", List("schema" -> schema.filter(_ != null).getOrElse("public"), "table" -> container))
            case other => DatasetRef(other, List("collection" -> container))
        }

    /** The datasets a pipeline lands into, from its destination section alone. */
    def datasets(p: PipelineConfig): List[DatasetRef] = {
        if (p == null || p.destination == null) return Nil
        val d = p.destination
        val out = List.newBuilder[DatasetRef]
        if (d.database != null) {
            val db = d.database
            val coords = List("database" -> db.dbName, "schema" -> db.schema, "table" -> db.table)
            if (db.usePostgres) out += DatasetRef("postgres", coords)
            // The database the loader writes to; none when the stored name is unusable (it loads nothing).
            if (db.useMongoDB)
                MongoReservedNames.storedDatabase(db).foreach(n => out += DatasetRef("mongodb", List("database" -> n, "collection" -> db.table)))
            if (db.useSnowflake) out += DatasetRef("snowflake", coords)
            if (db.useDatabricks) out += DatasetRef("databricks", coords)
            if (db.useSqlServer) out += DatasetRef("sqlserver", coords)
        }
        if (d.objectStore != null) {
            val os = d.objectStore
            // Effective file format (the loader and reader default to parquet):
            // labels an Iceberg table as such in the graph.
            val format = Option(os.fileFormat).map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("parquet")
            out += DatasetRef(
                "objectstore",
                List(
                    "bucket" -> Option(os.destinationBucketOverride).getOrElse(""),
                    "prefix" -> Option(os.prefixKey).getOrElse(p.name),
                    "format" -> format
                )
            )
        }
        if (d.kafka != null) out += DatasetRef("kafka", List("topic" -> d.kafka.topic))
        if (d.activeMQ != null) out += DatasetRef("activemq", List("queue" -> d.activeMQ.queueName))
        if (d.qdrant != null) out += vectorDatasetRef("qdrant", d.qdrant.collectionName, None)
        if (d.weaviate != null) out += vectorDatasetRef("weaviate", d.weaviate.className, None)
        if (d.pgvector != null) out += vectorDatasetRef("pgvector", d.pgvector.tableName, Option(d.pgvector.schemaName))
        if (d.milvus != null) out += vectorDatasetRef("milvus", d.milvus.collectionName, None)
        if (d.chroma != null) out += vectorDatasetRef("chroma", d.chroma.collectionName, None)
        // The label the pipeline loads; relationship targets are not datasets
        // of this pipeline (their stubs hold only a key).
        if (d.graph != null)
            out += DatasetRef("neo4j", List("database" -> Option(d.graph.database).map(_.trim).getOrElse(""), "label" -> d.graph.label))
        // `d.scratch` is deliberately NOT a dataset: a scratch result is a
        // throwaway JSON-lines object under `_scratch/<pipeline>/` that expires,
        // is never catalogued and is never queryable later. Giving it a node
        // would advertise it as data downstream can depend on. The run-lineage
        // doc still records a "scratch" output (kind from the JobRunner dispatch
        // tag) with datasetId = null.
        out.result()
    }

    /** Pure graph construction from configs — the unit-testable core. */
    private[datris] def build(taps: List[TapConfig], pipelines: List[PipelineConfig]): Graph = build(taps, pipelines, Nil, Map.empty)

    private[datris] def build(taps: List[TapConfig], pipelines: List[PipelineConfig], observed: List[ObservedDataset]): Graph =
        build(taps, pipelines, observed, Map.empty)

    /** Authority of a dataset from every pipeline's own claim on it (L5b
      * rules 1–4): exactly one authoritative claim ⇒ authoritative; any
      * undeclared claim or two authoritative claims ⇒ undeclared; otherwise
      * (every writer says derived) ⇒ derived. */
    private[datris] def resolveAuthority(claims: List[String]): String = {
        val auth = claims.count(_ == AuthorityAuthoritative)
        if (claims.contains(AuthorityUndeclared) || auth > 1) AuthorityUndeclared
        else if (auth == 1) AuthorityAuthoritative
        else AuthorityDerived
    }

    /** What this pipeline alone says about one of its datasets. */
    private[datris] def ownClaim(p: PipelineConfig, ds: DatasetRef): String = {
        if (p.authoritative != null && !p.authoritative.booleanValue()) return AuthorityDerived
        val all = datasets(p)
        if (all.size <= 1) return AuthorityAuthoritative
        val declared = Option(p.destination).flatMap(d => Option(d.authoritative)).map(_.trim.toLowerCase).filter(_.nonEmpty)
        declared match {
            case Some(kind) => if (kind == ds.kind) AuthorityAuthoritative else AuthorityDerived
            case None => AuthorityUndeclared
        }
    }

    /** A save-time authority problem. `other` is the pipeline that already
      * is the authoritative writer of `dataset` (None for a problem with the
      * pipeline's own declaration, whose text is in `ownProblem`).
      * `alsoTry` is a further remedy, added to the end of the message. */
    case class AuthorityProblem(other: Option[PipelineConfig], dataset: String, ownProblem: String = null, alsoTry: String = "") {

        /** The message; `otherVisible = false` leaves the other pipeline's
          * name out (it is outside the caller's visibility). */
        def message(otherVisible: Boolean): String = other match {
            case None => ownProblem
            case Some(o) if otherVisible =>
                "pipeline '" + o.name + "' is already the authoritative writer of " + dataset +
                    "; set authoritative=false on one of them (or destination.authoritative on the other)" + alsoTry
            case Some(_) =>
                "another pipeline is already the authoritative writer of " + dataset +
                    "; set authoritative=false on this pipeline (or destination.authoritative to another of its destinations)" + alsoTry
        }
    }

    /** Whether one authoritative writer is allowed for the two together: the
      * same id, or graph labels that may be the same nodes
      * (`SharedDatasets.graphMayMatch`: a blank database is one the server
      * names). The remedy for a wrong match is to name both databases. */
    private def sameAuthority(a: DatasetRef, b: DatasetRef): Boolean = {
        def coord(d: DatasetRef, name: String): String = d.coords.collectFirst { case (`name`, v) => v }.orNull
        a.id == b.id || (a.kind == "neo4j" && b.kind == "neo4j" &&
            SharedDatasets.graphMayMatch(coord(a, "database"), coord(a, "label"), coord(b, "database"), coord(b, "label")))
    }

    /** `other` is already the authoritative writer of `ds`. For a graph label
      * the text names no database and is the same for every match: the two may
      * name different ones ([[sameAuthority]]), and a text only such a pair
      * got would tell a caller how a pipeline they cannot see is set up. */
    private def authorityTaken(other: PipelineConfig, ds: DatasetRef): AuthorityProblem =
        if (ds.kind == "neo4j")
            AuthorityProblem(
                Some(other),
                SharedDatasets.graphLabel(ds.coords.collectFirst { case ("label", v) => v }.orNull),
                alsoTry = ", or name the database in both pipelines if they use different databases"
            )
        else AuthorityProblem(Some(other), ds.name)

    /** Pure core of [[authorityConflict]]: the first problem, with the
      * conflicting pipeline so the caller can decide whether to name it. */
    def authorityProblem(p: PipelineConfig, others: List[PipelineConfig]): Option[AuthorityProblem] = {
        val own = datasets(p)
        val declared = Option(p.destination).flatMap(d => Option(d.authoritative)).map(_.trim.toLowerCase).filter(_.nonEmpty)
        declared.filterNot(k => own.exists(_.kind == k)).foreach { k =>
            return Some(
                AuthorityProblem(
                    None,
                    null,
                    "destination.authoritative names '" + k + "' but the pipeline has no such destination (" + own.map(_.kind).mkString(", ") + ")"
                )
            )
        }
        own.filter(ds => ownClaim(p, ds) == AuthorityAuthoritative).foreach { ds =>
            others.filter(o => o != null && o.name != p.name).foreach { o =>
                datasets(o).find(sameAuthority(ds, _)).filter(od => ownClaim(o, od) == AuthorityAuthoritative).foreach { _ =>
                    return Some(authorityTaken(o, ds))
                }
            }
        }
        None
    }

    /** Save-time check for a pipeline definition: a declared authoritative kind
      * must be one of its destinations, and no other pipeline may already be
      * the authoritative writer of the same dataset. Returns the problem,
      * naming the other pipeline. */
    def authorityConflict(p: PipelineConfig, others: List[PipelineConfig]): Option[String] =
        authorityProblem(p, others).map(_.message(otherVisible = true))

    /** Graph from configs plus datasets observed in recorded runs. An observed
      * dataset the current config still lands into is a no-op; one it no
      * longer lands into becomes a `historical` node with a `historical` edge
      * from its pipeline (and into the pipeline's catalog, so it stays
      * browsable by catalog). Observed datasets of deleted pipelines are
      * dropped — there is no node to hang them from. */
    private[datris] def build(
        taps: List[TapConfig],
        pipelines: List[PipelineConfig],
        observed: List[ObservedDataset],
        evidence: Map[(String, String), EdgeEvidence]
    ): Graph = {
        val nodes = scala.collection.mutable.LinkedHashMap[String, Node]()
        val edges = List.newBuilder[Edge]

        def addNode(n: Node): Unit = if (!nodes.contains(n.id)) nodes.put(n.id, n)
        def edge(from: String, to: String, historical: Boolean = false): Edge = Edge(from, to, historical, evidence.get((from, to)))

        taps.filter(_ != null).foreach { t =>
            val tapId = "tap:" + t.name
            addNode(Node(tapId, "tap", t.name, Option(t.catalog), tagsOf(t.tags), owner = Option(t.createdByKeyLabel)))
            val source = TapRunner.declaredSource(t)
            addNode(Node("source:" + source, "source", source))
            edges += edge("source:" + source, tapId)
            if (t.targetPipeline != null && t.targetPipeline.nonEmpty)
                edges += edge(tapId, "pipeline:" + t.targetPipeline)
        }

        // Every pipeline's own claim on each dataset it lands into (rule 4).
        val live = pipelines.filter(_ != null)
        val authority: Map[String, String] =
            live.flatMap(p => datasets(p).map(ds => ds.id -> ownClaim(p, ds))).groupBy(_._1).mapValues(cs => resolveAuthority(cs.map(_._2)))

        live.foreach { p =>
            val pipelineId = "pipeline:" + p.name
            addNode(Node(pipelineId, "pipeline", p.name, Option(p.catalog), tagsOf(p.tags), owner = Option(p.createdByKeyLabel)))
            datasets(p).foreach { ds =>
                addNode(Node(ds.id, "dataset", ds.name, Option(p.catalog), authority = authority.get(ds.id), format = ds.format))
                edges += edge(pipelineId, ds.id)
                if (p.catalog != null && p.catalog.nonEmpty) {
                    addNode(Node("catalog:" + p.catalog, "catalog", p.catalog))
                    edges += edge(ds.id, "catalog:" + p.catalog)
                }
            }
        }

        val byName = pipelines.filter(_ != null).map(p => p.name -> p).toMap
        observed.filter(o => o != null && o.datasetId != null && o.datasetId.startsWith("dataset:")).distinct.foreach { o =>
            byName.get(o.pipeline).foreach { p =>
                val pipelineId = "pipeline:" + p.name
                if (!nodes.contains(o.datasetId))
                    addNode(Node(
                        o.datasetId,
                        "dataset",
                        o.datasetId.stripPrefix("dataset:"),
                        Option(p.catalog),
                        historical = true,
                        authority = Some(AuthorityDerived)
                    ))
                if (nodes(o.datasetId).historical) {
                    edges += edge(pipelineId, o.datasetId, historical = true)
                    if (p.catalog != null && p.catalog.nonEmpty) {
                        addNode(Node("catalog:" + p.catalog, "catalog", p.catalog))
                        edges += edge(o.datasetId, "catalog:" + p.catalog, historical = true)
                    }
                }
            }
        }

        // Drop edges whose target node doesn't exist (e.g. a tap pointing at a
        // deleted pipeline) — the UI should not render dangling references.
        val ids = nodes.keySet
        Graph(nodes.values.toList, edges.result().distinct.filter(e => ids.contains(e.from) && ids.contains(e.to)))
    }

    // ------------------------------------------------------------------

    private case class CacheEntry(atMs: Long, graph: Graph, taps: List[TapConfig], pipelines: List[PipelineConfig])
    private val cache = new java.util.concurrent.ConcurrentHashMap[String, CacheEntry]()

    private def loadCached(): CacheEntry = {
        val env = DatrisEnvironment.current
        val now = System.currentTimeMillis()
        val cached = cache.get(env.environment)
        if (cached != null && now - cached.atMs < cacheTtlMs) return cached
        val taps =
            try TapConfigIO.readAll(env.tapTableName)
            catch { case _: Exception => Nil }
        val pipelines =
            try PipelineConfigIO.readAll(env.pipelineTableName)
            catch { case _: Exception => Nil }
        val runs =
            try RunLineageIO.since(now - ObservedWindowMs, ObservedMaxRows)
            catch { case _: Exception => Nil }
        val observed = runs.flatMap { r =>
            Option(r.outputs).map(_.asScala.toList).getOrElse(Nil)
                .filter(o => o.datasetId != null)
                .map(o => ObservedDataset(r.pipeline, o.datasetId))
        }.distinct
        val tapLogs =
            try NoSQLDbUtil.getItemsSinceAsJSON(env.tapLogTableName, "created_at", now - ObservedWindowMs, ObservedMaxRows).flatMap { json =>
                    try {
                        val el = com.google.gson.JsonParser.parseString(json)
                        if (el.isJsonObject && el.getAsJsonObject.has("value")) Option(gson.fromJson(el.getAsJsonObject.get("value"), classOf[TapRunLog]))
                        else None
                    } catch { case _: Exception => None }
                }
            catch { case _: Exception => Nil }
        val entry = CacheEntry(now, build(taps, pipelines, observed, edgeEvidence(runs, tapLogs, taps)), taps, pipelines)
        cache.put(env.environment, entry)
        entry
    }

    /** Aggregate recorded runs and tap-run logs into per-edge evidence. Pure.
      *  - `pipeline → dataset`: one count per run output (SUCCESS records summed)
      *  - `tap → pipeline`: runs whose input names the tap
      *  - `source → tap`: non-test tap runs, resolved through the tap's source */
    private[datris] def edgeEvidence(runs: List[RunLineage], tapLogs: List[TapRunLog], taps: List[TapConfig]): Map[(String, String), EdgeEvidence] = {
        case class Acc(var runs: Int = 0, var records: Long = 0L, var lastAt: String = null, var lastStatus: String = null, var failed: Int = 0) {
            def add(at: String, status: String, count: Long): Unit = {
                runs += 1
                val ok = status != null && (status.equalsIgnoreCase("SUCCESS") || status.equalsIgnoreCase("WARNING"))
                if (ok) records += count else failed += 1
                if (at != null && (lastAt == null || at.compareTo(lastAt) > 0)) { lastAt = at; lastStatus = status }
            }
            def result: EdgeEvidence = EdgeEvidence(runs, records, lastAt, lastStatus, failed)
        }
        val acc = scala.collection.mutable.LinkedHashMap[(String, String), Acc]()
        def at(k: (String, String)): Acc = acc.getOrElseUpdate(k, Acc())

        runs.filter(r => r != null && r.pipeline != null).foreach { r =>
            val pipelineId = "pipeline:" + r.pipeline
            Option(r.outputs).map(_.asScala.toList).getOrElse(Nil).filter(_.datasetId != null).foreach { o =>
                at((pipelineId, o.datasetId)).add(r.completedAt, o.status, o.recordCount.toLong)
            }
            if (r.input != null && r.input.tapName != null)
                at(("tap:" + r.input.tapName, pipelineId)).add(r.completedAt, r.status, r.recordCount.toLong)
        }
        val sourceOf = taps.filter(_ != null).map(t => t.name -> ("source:" + TapRunner.declaredSource(t))).toMap
        tapLogs.filter(l => l != null && l.tapName != null && l.mode != "test" && l.mode != TapRunner.ScratchMode).foreach { l =>
            sourceOf.get(l.tapName).foreach { src =>
                at((src, "tap:" + l.tapName)).add(l.runTime, l.status, l.recordCount.toLong)
            }
        }
        acc.map { case (k, a) => k -> a.result }.toMap
    }

    /** Evidence for one edge of the cached graph, if any. */
    def evidenceFor(from: String, to: String): Option[EdgeEvidence] =
        loadCached().graph.edges.find(e => e.from == from && e.to == to).flatMap(_.evidence)

    /** Authority label of one dataset node of the cached graph, if known. */
    def authorityOfDataset(datasetId: String): Option[String] =
        loadCached().graph.nodes.find(_.id == datasetId).flatMap(_.authority)

    /** Drop the cached graph so the next read rebuilds (tests / after writes). */
    private[datris] def invalidate(): Unit = cache.clear()

    /** Compact JSON for one recorded run, for neighborhood `runs` lists. */
    private[datris] def runToJson(r: RunLineage): JsonObject = {
        val o = new JsonObject()
        o.addProperty("runId", r.runId)
        if (r.pipeline != null) o.addProperty("pipeline", r.pipeline)
        o.addProperty("configVersion", r.configVersion)
        if (r.status != null) o.addProperty("status", r.status)
        if (r.startedAt != null) o.addProperty("startedAt", r.startedAt)
        if (r.completedAt != null) o.addProperty("completedAt", r.completedAt)
        o.addProperty("durationMs", r.durationMs)
        o.addProperty("recordCount", r.recordCount)
        if (r.input != null) {
            val in = new JsonObject()
            in.addProperty("kind", r.input.kind)
            if (r.input.tapName != null) in.addProperty("tapName", r.input.tapName)
            if (r.input.tapRunTime != null) in.addProperty("tapRunTime", r.input.tapRunTime)
            if (r.input.scriptSha != null) in.addProperty("scriptSha", r.input.scriptSha)
            if (r.input.source != null) in.addProperty("source", r.input.source)
            if (r.input.filename != null) in.addProperty("filename", r.input.filename)
            o.add("input", in)
        }
        val outs = new JsonArray()
        Option(r.outputs).map(_.asScala.toList).getOrElse(Nil).foreach { x =>
            val oo = new JsonObject()
            oo.addProperty("kind", x.kind)
            if (x.coords != null) oo.addProperty("coords", x.coords)
            if (x.datasetId != null) oo.addProperty("datasetId", x.datasetId)
            oo.addProperty("status", x.status)
            oo.addProperty("recordCount", x.recordCount)
            if (x.error != null) oo.addProperty("error", x.error)
            outs.add(oo)
        }
        o.add("outputs", outs)
        o
    }

    /** Recent recorded runs touching one node, newest first. Catalog nodes
      * have no runs of their own. */
    def recentRuns(nodeType: String, name: String, max: Int): List[RunLineage] = {
        val n = math.max(0, math.min(max, MaxRecentRuns))
        if (n == 0) return Nil
        nodeType match {
            case "pipeline" => RunLineageIO.recentBy("pipeline", name, n)
            case "tap" => RunLineageIO.recentBy("tap", name, n)
            case "source" => RunLineageIO.recentBy("source", name, n)
            case "dataset" => RunLineageIO.recentBy("datasets", "dataset:" + name, n)
            case _ => Nil
        }
    }

    /** The part of `g` a caller may see. Pipeline, tap and catalog nodes
      * failing `keep` are dropped; then source and dataset nodes left with no
      * edge to a kept pipeline, tap or catalog node; then every edge with a
      * dropped endpoint. A source or dataset shared with hidden items survives
      * with only its visible edges. `keep` = everything is the identity.
      * `anchors` are the node types whose kept nodes hold a source or dataset
      * in the graph: by default pipeline, tap and catalog (a restricted
      * session, whose granted catalog means every pipeline in it is
      * readable); an API key passes pipeline and tap only, since a catalog
      * node it keeps can also link datasets of pipelines it cannot read. */
    def visibleTo(g: Graph, keep: Node => Boolean, anchors: Set[String] = Set("pipeline", "tap", "catalog")): Graph = {
        val gated = Set("pipeline", "tap", "catalog")
        val keptGated = g.nodes.filter(n => gated.contains(n.nodeType) && keep(n)).map(_.id).toSet
        val keptAnchors = g.nodes.filter(n => anchors.contains(n.nodeType) && keptGated.contains(n.id)).map(_.id).toSet
        def linkedToKept(id: String): Boolean =
            g.edges.exists(e => (e.from == id && keptAnchors.contains(e.to)) || (e.to == id && keptAnchors.contains(e.from)))
        val nodes = g.nodes.filter(n => if (gated.contains(n.nodeType)) keptGated.contains(n.id) else linkedToKept(n.id))
        val ids = nodes.map(_.id).toSet
        val base = Graph(nodes, g.edges.filter(e => ids.contains(e.from) && ids.contains(e.to)))
        if (anchors.contains("catalog")) base else withoutDroppedWriters(g, base)
    }

    /** For a graph anchored by pipelines and taps only (an API key's,
      * [[visibleTo]]), what a kept shared dataset still says about the
      * pipelines dropped from `kept`: a `dataset -> catalog:X` edge stays
      * only when a kept pipeline of catalog X writes that dataset; a catalog
      * node left with no edge goes; a kept dataset's `catalog` comes from a
      * kept writer, and its `authority` (decided over every writer) is
      * omitted when any writer was dropped. `kept` itself when nothing
      * changes. Pure. */
    private def withoutDroppedWriters(g: Graph, kept: Graph): Graph = {
        val keptPipelineCatalog: Map[String, Option[String]] =
            kept.nodes.filter(_.nodeType == "pipeline").map(n => n.id -> n.catalog.filter(_.nonEmpty)).toMap
        val nodeType: Map[String, String] = kept.nodes.map(n => n.id -> n.nodeType).toMap
        def writers(graph: Graph, dataset: String): List[String] =
            graph.edges.filter(e => e.to == dataset && e.from.startsWith("pipeline:")).map(_.from).distinct
        val catalogName: Map[String, String] = kept.nodes.filter(_.nodeType == "catalog").map(n => n.id -> n.name).toMap
        val edges = kept.edges.filter { e =>
            if (nodeType.get(e.from).contains("dataset") && nodeType.get(e.to).contains("catalog"))
                writers(kept, e.from).exists(w => keptPipelineCatalog.get(w).flatten == catalogName.get(e.to))
            else true
        }
        val linked = edges.flatMap(e => Seq(e.from, e.to)).toSet
        val nodes = kept.nodes.filter(n => n.nodeType != "catalog" || linked.contains(n.id)).map { n =>
            if (n.nodeType != "dataset") n
            else {
                val all = writers(g, n.id)
                val keptWriters = all.filter(keptPipelineCatalog.contains)
                val catalog =
                    if (keptWriters.isEmpty || keptWriters.exists(w => keptPipelineCatalog(w) == n.catalog)) n.catalog
                    else keptPipelineCatalog(keptWriters.head)
                val authority = if (keptWriters.size < all.size) None else n.authority
                if (catalog == n.catalog && authority == n.authority) n else n.copy(catalog = catalog, authority = authority)
            }
        }
        if (edges.size == kept.edges.size && nodes.size == kept.nodes.size && nodes.zip(kept.nodes).forall { case (a, b) => a eq b }) kept
        else Graph(nodes, edges)
    }

    /** The recorded-run filter of a caller-filtered [[neighborhood]]: a run
      * filed under `pipeline` is kept when the name's records are shown
      * under [[PipelineAliases.recordShown]] with the graph's pipeline nodes
      * as what the caller can see, or when no stored pipeline carries or
      * lists the name and its node is in the graph. */
    def runShown(pipeline: String, pipelines: Seq[PipelineConfig], inGraph: String => Boolean): Boolean =
        pipeline != null && {
            val all = Option(pipelines).getOrElse(Nil).filter(_ != null)
            PipelineAliases.recordShown(pipeline, all, c => inGraph("pipeline:" + c.name)) ||
            (PipelineAliases.claimantsOf(pipeline, all).isEmpty && inGraph("pipeline:" + pipeline))
        }

    /** The whole graph (cached ~1 minute). */
    def graph(): Graph = loadCached().graph

    /** Per-pipeline freshness: last successful landing, its record count, the
      * incremental cursor when the feeding tap keeps one, and the stale/fresh
      * classification shared with ActivitySignals. */
    def freshness(pipelineName: String, taps: List[TapConfig]): JsonObject = freshness(pipelineName, taps, recordsShown = true)

    /** [[freshness]]; `recordsShown` false (a restricted session that may not
      * see the runs filed under the name, [[PipelineAliases.recordShown]])
      * reports as if the pipeline had no runs: no summary read, no
      * `lastLandedAt` / `recordCount` / `latestRunId`. */
    def freshness(pipelineName: String, taps: List[TapConfig], recordsShown: Boolean): JsonObject = {
        val env = DatrisEnvironment.current
        val now = System.currentTimeMillis()
        freshnessOf(
            pipelineName,
            taps,
            () =>
                try NoSQLDbUtil.getItemsSinceAsJSON(env.pipelineStatusSummaryTableName, "created_at", now - FreshnessWindowMs, MaxRows).flatMap {
                        json =>
                            try Some(gson.fromJson(json, classOf[PipelineStatusSummaryTable]))
                            catch { case _: Exception => None }
                    }
                catch { case e: Exception => logger.debug("lineage: summary read failed: " + e.getMessage); Nil },
            recordsShown,
            now,
            tapName =>
                try Option(TapStateIO.read(tapName)).flatMap(st => Option(st.updatedAt))
                catch { case _: Exception => None }
        )
    }

    /** [[freshness]] over `readSummaries` (called only when `recordsShown`)
      * and `cursorOf` (the feeding tap's state `updatedAt`). Pure otherwise. */
    private[datris] def freshnessOf(
        pipelineName: String,
        taps: List[TapConfig],
        readSummaries: () => List[PipelineStatusSummaryTable],
        recordsShown: Boolean,
        now: Long,
        cursorOf: String => Option[String]
    ): JsonObject = {
        val o = new JsonObject()

        val summaries: List[PipelineStatusSummaryTable] = if (recordsShown) readSummaries() else Nil

        val landed = ActivitySignals.withoutRehearsals(summaries)
            .filter(s =>
                s.json != null && pipelineName.equals(s.json.pipeline) &&
                    Option(s.json.status).exists(st => st.equalsIgnoreCase("success") || st.equalsIgnoreCase("warning"))
            )
            .sortBy(s => Option(s.created_at).map(_.longValue()).getOrElse(0L))

        val feedingTap = taps.find(t => t != null && pipelineName.equals(t.targetPipeline))
        lazy val staleNames = ActivitySignals.computeStale(now, taps).map(_.name).toSet

        landed.lastOption match {
            case Some(last) =>
                o.addProperty("lastLandedAt", java.time.Instant.ofEpochMilli(last.created_at.longValue()).toString)
                o.addProperty("recordCount", last.json.recordCount)
                if (last.json.pipelineToken != null) o.addProperty("latestRunId", last.json.pipelineToken)
                val state = if (feedingTap.exists(t => staleNames.contains(t.name))) "stale" else "fresh"
                o.addProperty("state", state)
            case None =>
                o.addProperty("state", if (feedingTap.exists(t => staleNames.contains(t.name))) "stale" else "unknown")
        }

        feedingTap.foreach(t => cursorOf(t.name).foreach(o.addProperty("cursorUpdatedAt", _)))
        o
    }

    /** The taps freshness is computed from on a walk of `graph`: `taps`
      * itself when `graph` is null (the whole cached graph); otherwise only
      * the taps whose `tap:<name>` node is in `graph`. On a caller-filtered
      * graph ([[visibleTo]]) a tap the caller may not read is absent, so a
      * visible pipeline it feeds is reported from its own landings only
      * (`fresh` or `unknown`, never `stale`, no `cursorUpdatedAt`) and the
      * hidden tap's state is never read. Pure. */
    def freshnessTaps(taps: List[TapConfig], graph: Graph): List[TapConfig] =
        if (graph == null) taps
        else {
            val ids = graph.nodes.iterator.map(_.id).filter(_.startsWith("tap:")).toSet
            taps.filter(t => t != null && t.name != null && ids.contains("tap:" + t.name))
        }

    /** The stored pipelines the cached graph was built from. */
    def pipelines(): List[PipelineConfig] = loadCached().pipelines

    /** A restricted session's graph (already [[visibleTo]]-filtered): for a
      * pipeline node whose name's stored runs the caller may not see
      * ([[runShown]] with the graph's pipeline nodes as what it can see: a
      * name reused after a hidden pipeline's rename), run evidence is removed
      * from its edges and the historical datasets its runs landed in (with
      * their edges) are dropped, as if the name had no runs. `g` itself when
      * no such node exists. Pure. */
    def withoutHiddenRuns(g: Graph, pipelines: Seq[PipelineConfig]): Graph = {
        val ids = g.nodes.map(_.id).toSet
        val hidden = g.nodes.filter(n => n.nodeType == "pipeline" && !runShown(n.name, pipelines, ids.contains)).map(_.id).toSet
        if (hidden.isEmpty) g
        else {
            val edges = g.edges.filterNot(e => e.historical && hidden.contains(e.from)).map(e =>
                if (hidden.contains(e.from) || hidden.contains(e.to)) e.copy(evidence = None) else e
            )
            val orphaned = g.nodes.filter(n =>
                n.nodeType == "dataset" && n.historical && !edges.exists(e => e.to == n.id && e.from.startsWith("pipeline:"))
            ).map(_.id).toSet
            Graph(g.nodes.filterNot(n => orphaned.contains(n.id)), edges.filterNot(e => orphaned.contains(e.from) || orphaned.contains(e.to)))
        }
    }

    /** Neighborhood of one node: the node, everything transitively upstream,
      * and everything transitively downstream. 404-style null when unknown. */
    def neighborhood(nodeType: String, name: String): JsonObject = neighborhood(nodeType, name, "both", 0, 0, columns = false)

    def neighborhood(nodeType: String, name: String, direction: String, depth: Int, runs: Int): JsonObject =
        neighborhood(nodeType, name, direction, depth, runs, columns = false)

    /** Neighborhood with traversal controls. `direction` is up, down or both;
      * `depth` bounds the hop count (0 = unbounded); `runs` > 0 appends that
      * many recent recorded runs for the node (capped at 50). */
    /** `columns` true ⇒ embed column lineage (plan L3): for a pipeline node its
      * current definition; for a dataset node its feeding pipeline's current
      * definition, or — when the dataset is historical — the definition version
      * of the last recorded run that wrote it. Deterministic tier only; the
      * inferred tier is fetched on demand via /lineage/columns.
      * `graph` is the graph to walk (default: the whole cached graph); a
      * caller-filtered graph (see [[visibleTo]]) makes a node absent from it
      * unknown, and drops recorded runs of pipelines it does not contain. */
    def neighborhood(
        nodeType: String,
        name: String,
        direction: String,
        depth: Int,
        runs: Int,
        columns: Boolean,
        graph: Graph = null
    ): JsonObject = {
        val entry = loadCached()
        val g = if (graph == null) entry.graph else graph
        val id = nodeType + ":" + name
        val node = g.nodes.find(_.id == id).orNull
        if (node == null) return null

        val forward = g.edges.groupBy(_.from).mapValues(_.map(_.to))
        val backward = g.edges.groupBy(_.to).mapValues(_.map(_.from))
        val dir = Option(direction).map(_.trim.toLowerCase).filter(d => d == "up" || d == "down").getOrElse("both")
        val maxHops = if (depth <= 0) Int.MaxValue else depth

        def walk(start: String, next: String => List[String]): List[String] = {
            val seen = scala.collection.mutable.LinkedHashSet[String]()
            var frontier = next(start)
            var hops = 1
            while (frontier.nonEmpty && hops <= maxHops) {
                val fresh = frontier.filterNot(seen.contains)
                fresh.foreach(seen.add)
                frontier = fresh.flatMap(next)
                hops += 1
            }
            seen.toList
        }

        val upstream = if (dir == "down") Nil else walk(id, i => backward.getOrElse(i, Nil))
        val downstream = if (dir == "up") Nil else walk(id, i => forward.getOrElse(i, Nil))
        val byId = g.nodes.map(n => n.id -> n).toMap

        val o = new JsonObject()
        o.add("node", node.toJson)
        val up = new JsonArray(); upstream.flatMap(byId.get).foreach(n => up.add(n.toJson)); o.add("upstream", up)
        val down = new JsonArray(); downstream.flatMap(byId.get).foreach(n => down.add(n.toJson)); o.add("downstream", down)
        val relevant = (upstream ++ downstream :+ id).toSet
        val e = new JsonArray()
        g.edges.filter(x => relevant.contains(x.from) && relevant.contains(x.to)).foreach(x => e.add(x.toJson))
        o.add("edges", e)

        // Freshness for the pipeline this node is (or feeds).
        val pipelineName: Option[String] =
            if (nodeType == "pipeline") Some(name)
            else (upstream ++ downstream).find(_.startsWith("pipeline:")).map(_.stripPrefix("pipeline:"))
        // A caller-filtered graph: a name whose runs the caller may not see
        // (PipelineAliases.recordShown) reports as if it had no runs.
        def runsShown(p: String): Boolean = graph == null || runShown(p, entry.pipelines, byId.contains)
        // Freshness comes from the taps the walked graph holds: on a
        // caller-filtered graph a feeding tap the caller may not read is not
        // there, so the pipeline reads from its own landings only.
        pipelineName.foreach(p =>
            o.add("freshness", if (graph == null) freshness(p, entry.taps) else freshness(p, freshnessTaps(entry.taps, graph), runsShown(p)))
        )

        if (runs > 0) {
            val arr = new JsonArray()
            val visibleRuns =
                if (graph == null) recentRuns(nodeType, name, runs)
                else {
                    // A run filed under a renamed pipeline's earlier name
                    // counts for that pipeline; a reused name only when every
                    // pipeline it may belong to is in the graph
                    // (PipelineAliases.recordShown). A name no stored
                    // pipeline carries or lists (a historical node) is kept
                    // when its node is in the graph, as before.
                    recentRuns(nodeType, name, runs).filter(r => runShown(r.pipeline, entry.pipelines, byId.contains))
                }
            visibleRuns.foreach(r => arr.add(runToJson(r)))
            o.add("runs", arr)
        }

        if (columns && (nodeType == "pipeline" || nodeType == "dataset")) {
            try {
                val target: Option[(String, Option[Int])] =
                    if (nodeType == "pipeline") Some((name, None))
                    else {
                        // The pipeline that lands into this dataset (first upstream pipeline).
                        upstream.find(_.startsWith("pipeline:")).map(_.stripPrefix("pipeline:")).map { p =>
                            val version =
                                if (node.historical) recentRuns("dataset", name, 1).headOption.map(_.configVersion).filter(_ > 0)
                                else None
                            (p, version)
                        }
                    }
                target.flatMap { case (p, v) =>
                    Option(
                        if (graph == null) ColumnLineageService.forPipeline(p, v, runInference = false)
                        else ColumnLineageService.forPipeline(p, v, runInference = false, storedInference = runsShown(p))
                    )
                }
                    .foreach(r => o.add("columns", r.toJson))
            } catch {
                case e: Exception => logger.debug("column lineage embed skipped for " + id + ": " + e.getMessage)
            }
        }
        o
    }
}
