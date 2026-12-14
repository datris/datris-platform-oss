package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.RequestPaths
import ai.datris.model.PipelineConfig
import ai.datris.util.{LineageService, VectorSearchRegistry}
import com.google.gson.JsonObject

import scala.collection.JavaConverters._

/** The routes the access ledger records and the pure dataset resolution for
  * each route kind (plans/stories/access-ledger-store-exact-reads.md). Every
  * function takes the config list and reads nothing itself; the controllers
  * pass `LineageService.pipelines()` (cached) or the list they already read.
  * Nothing here keeps SQL text or anything from a result. */
object AccessLedgerRoutes {

    /** `unresolvedReason` of a read this story cannot name (Decision 6):
      * caller SQL on the warehouse routes, and every call of
      * `/query/postgres`, `/query/mongodb`, `/query/natural`. */
    val NotResolvedYet: String = "not-resolved-yet"

    /** `unresolvedReason` when the named pipeline is not in the config list
      * or lands no dataset of the route's kind. The query utilities refuse
      * such a pipeline before touching the store, so only a success (a config
      * list older than the store) carries it, flagged. */
    val NoDataset: String = "no-dataset"

    /** `unresolvedReason` when the pipeline config list could not be read, so
      * no dataset could be resolved. The read is still recorded, success or
      * store failure. */
    val ConfigListUnreadable: String = "config-list-unreadable"

    /** Longest `datasetId` built from a request (a `not-datris` container):
      * a longer one keeps a readable prefix and the SHA-256 of the whole id,
      * so identical oversized names still correlate. */
    val MaxRequestDatasetIdLength: Int = 255

    private val HashMarker = "~sha256:"

    /** `id` itself when at most [[MaxRequestDatasetIdLength]] characters,
      * else its prefix plus `~sha256:` and the hex SHA-256 of the whole id,
      * [[MaxRequestDatasetIdLength]] characters in all. */
    def boundedDatasetId(id: String): String =
        if (id == null || id.length <= MaxRequestDatasetIdLength) id
        else {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(id.getBytes(java.nio.charset.StandardCharsets.UTF_8))
            val hex = digest.map(b => f"${b & 0xff}%02x").mkString
            id.take(MaxRequestDatasetIdLength - HashMarker.length - hex.length) + HashMarker + hex
        }

    /** The record of a read whose config list could not be read. */
    def configListUnreadable(accessType: String, pipeline: Option[String]): ResolvedAccess =
        ResolvedAccess(accessType, Nil, pipeline = pipeline, unresolvedReason = Some(ConfigListUnreadable))

    val Rows = "rows"
    val Search = "search"
    val Discovery = "discovery"

    /** The pipeline-bound and unbound query routes: `POST /api/v1/query/<kind>`. */
    val QueryKinds: Seq[String] = Seq("objectstore", "snowflake", "sqlserver", "databricks", "postgres", "mongodb", "natural")

    /** The vector stores of `POST /api/v1/search/{store}`
      * (`VectorSearchRegistry.storeKeys`; a spec keeps the two equal). */
    val SearchStores: Seq[String] = Seq("chroma", "milvus", "pgvector", "qdrant", "weaviate")

    /** Every recorded `(method, path)`: the read routes this story names. */
    val Recorded: Seq[(String, String)] =
        QueryKinds.map(k => "POST" -> ("/api/v1/query/" + k)) ++
            SearchStores.map(s => "POST" -> ("/api/v1/search/" + s)) :+
            ("GET" -> "/api/v1/catalog/find")

    private val RecordedSet: Set[(String, String)] = Recorded.toSet

    /** Whether `method path` is a route the ledger records (and so one the
      * strict gate may refuse). HEAD counts as GET; one trailing slash is
      * ignored. */
    def isRecorded(method: String, path: String): Boolean =
        method != null && path != null && {
            val p = if (path.length > 1 && path.endsWith("/")) path.dropRight(1) else path
            RecordedSet.contains(RequestPaths.method(method) -> p)
        }

    // ------------------------------------------------------------ resolution

    private def configNamed(name: String, configs: Seq[PipelineConfig]): Option[PipelineConfig] =
        if (name == null) None else Option(configs).getOrElse(Nil).find(c => c != null && c.name == name)

    private def catalogOf(c: PipelineConfig): Option[String] = Option(c.catalog).map(_.trim).filter(_.nonEmpty)

    /** datasetId -> the names of every pipeline in `configs` landing it. */
    private def writers(configs: Seq[PipelineConfig]): Map[String, Seq[String]] =
        Option(configs).getOrElse(Nil).filter(_ != null)
            .flatMap(c => LineageService.datasets(c).map(_.id -> c.name))
            .groupBy(_._1)
            .map { case (id, pairs) => id -> pairs.map(_._2).distinct }

    private def exactDataset(ref: LineageService.DatasetRef, owner: PipelineConfig, configs: Seq[PipelineConfig]): AccessDataset =
        AccessDataset(Some(ref.id), ref.kind, writers(configs).getOrElse(ref.id, Seq(owner.name)), ResolvedAccess.Exact)

    /** A route that names one pipeline and reads its `kind` dataset. */
    private def pipelineRead(kind: String, pipeline: String, configs: Seq[PipelineConfig]): ResolvedAccess =
        configNamed(pipeline, configs) match {
            case None => ResolvedAccess(Rows, Nil, pipeline = Option(pipeline), unresolvedReason = Some(NoDataset))
            case Some(c) =>
                LineageService.datasets(c).find(_.kind == kind) match {
                    case Some(ref) => ResolvedAccess(Rows, Seq(exactDataset(ref, c, configs)), Some(c.name), catalogOf(c))
                    case None => ResolvedAccess(Rows, Nil, Some(c.name), catalogOf(c), Some(NoDataset))
                }
        }

    /** `POST /query/objectstore`: the pipeline's objectstore dataset, exact. */
    def objectStore(pipeline: String, configs: Seq[PipelineConfig]): ResolvedAccess = pipelineRead("objectstore", pipeline, configs)

    /** `POST /query/{snowflake|sqlserver|databricks}`: without caller SQL
      * (`QueryAPIController.callerSqlPresent` false) the server-built preview
      * of the pipeline's table, exact. With caller SQL the pipeline only picks
      * the connection and the SQL may read any table: unresolved
      * ([[NotResolvedYet]]), the pipeline named, no dataset claimed and no
      * SQL text kept. */
    def warehouse(engine: String, pipeline: String, sql: Option[String], configs: Seq[PipelineConfig]): ResolvedAccess =
        if (ai.datris.api.QueryAPIController.callerSqlPresent(Option(sql).flatten))
            unresolved(Option(pipeline)).copy(catalog = configNamed(pipeline, configs).flatMap(catalogOf))
        else pipelineRead(engine, pipeline, configs)

    /** `POST /search/{store}`: the container the request names. Pipelines
      * that write it (`VectorSearchRegistry.pipelinesForContainer`): one
      * exact dataset, the first writer's stored `DatasetRef.id`, every writer
      * listed. None: `not-datris`, the id built from the request by
      * `LineageService.vectorDatasetRef` (Decision 7), bounded by
      * [[boundedDatasetId]] (the matching above uses the full name). */
    def search(store: String, container: String, schema: Option[String], configs: Seq[PipelineConfig]): ResolvedAccess = {
        val all = Option(configs).getOrElse(Nil).filter(_ != null)
        val namers = VectorSearchRegistry.pipelinesForContainer(store, container, all, Option(schema).flatten)
        val requested = LineageService.vectorDatasetRef(store, container, Option(schema).flatten)
        val ds =
            if (namers.isEmpty) AccessDataset(Some(boundedDatasetId(requested.id)), requested.kind, Nil, ResolvedAccess.NotDatris)
            else {
                val ref = LineageService.datasets(namers.head).find(_.kind == store).getOrElse(requested)
                AccessDataset(Some(ref.id), ref.kind, namers.map(_.name).distinct, ResolvedAccess.Exact)
            }
        ResolvedAccess(Search, Seq(ds))
    }

    /** `GET /catalog/find` (Decision 8): one discovery record listing each
      * returned Datris hit's datasets (at most `CatalogFind.MaxLimit` hits);
      * `rowCount` is the number of those hits. Unity Catalog hits
      * (`source: unity-catalog`) are not Datris-landed and are left out. A hit
      * naming no pipeline in `configs` adds nothing. */
    def find(result: JsonObject, configs: Seq[PipelineConfig]): ResolvedAccess = {
        val hits =
            Option(result).flatMap(r => Option(r.get("results"))).filter(_.isJsonArray).map(_.getAsJsonArray.asScala.toList).getOrElse(Nil)
                .filter(_.isJsonObject).map(_.getAsJsonObject)
                .filter { h =>
                    val src = h.get("source")
                    src == null || src.isJsonNull || src.getAsString != "unity-catalog"
                }
                .take(ai.datris.util.CatalogFind.MaxLimit)
        val names = hits.flatMap(h => Option(h.get("name")).filter(n => n.isJsonPrimitive).map(_.getAsString))
        val all = Option(configs).getOrElse(Nil).filter(_ != null)
        val byId = writers(all)
        val datasets = names.flatMap(n => configNamed(n, all)).flatMap { c =>
            LineageService.datasets(c).map(ref => AccessDataset(Some(ref.id), ref.kind, byId.getOrElse(ref.id, Seq(c.name)), ResolvedAccess.Exact))
        }
        val distinct = datasets.groupBy(_.datasetId).values.map(_.head).toSeq
        // Keep the hits' order.
        val ordered = datasets.map(_.datasetId).distinct.flatMap(id => distinct.find(_.datasetId == id))
        ResolvedAccess(Discovery, ordered, rowCount = Some(names.size.toLong))
    }

    /** A read this story cannot name (Decision 6): unresolved,
      * [[NotResolvedYet]], the named pipeline when there is one. */
    def unresolved(pipeline: Option[String] = None): ResolvedAccess =
        ResolvedAccess(Rows, Nil, pipeline = pipeline, unresolvedReason = Some(NotResolvedYet))
}
