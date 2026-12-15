package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.RequestPaths
import ai.datris.model.PipelineConfig
import ai.datris.util.{LineageService, SharedDatasets, VectorSearchRegistry}
import com.google.gson.JsonObject

import scala.collection.JavaConverters._

/** The routes the access ledger records and the pure dataset resolution for
  * each route kind (plans/stories/access-ledger-store-exact-reads.md). Every
  * function takes the config list and reads nothing itself; the controllers
  * pass `LineageService.pipelines()` (cached) or the list they already read.
  * Nothing here keeps SQL text or anything from a result. */
object AccessLedgerRoutes {

    /** `unresolvedReason` when resolving the read's datasets itself failed
      * (an exception from the resolution, or no answer); a resolver that
      * threw adds `: <exception class>`. */
    val ResolveFailed: String = "resolve-failed"

    /** `unresolvedReason` when the caller-SQL resolution did not answer
      * within its time bound (plans/stories/access-ledger-sql-tables.md,
      * Decision 3); the late answer is discarded. */
    val ParseTimeout: String = "parse-timeout"

    /** `unresolvedReason` when every caller-SQL resolver was busy and the
      * pending queue was full: the read is recorded at once, unresolved,
      * rather than waited on or dropped. */
    val ParseBusy: String = "parse-busy"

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
      * the connection and the SQL may read any table: the tables it reads
      * ([[sqlRead]]), short names filled in from the pipeline's database and
      * schema, only pipelines on the pipeline's credentials secret as
      * candidates (plans/stories/access-ledger-sql-tables.md, Decisions 6
      * and 7); the pipeline and its catalog named; the SQL kept only as its
      * fingerprint. Pure; the controller runs it after the read returned
      * ([[AccessLedgerCall.readSql]]). */
    def warehouse(engine: String, pipeline: String, sql: Option[String], configs: Seq[PipelineConfig]): ResolvedAccess =
        Option(sql).flatten.filter(s => ai.datris.api.QueryAPIController.callerSqlPresent(Some(s))) match {
            case Some(callerSql) =>
                val named = configNamed(pipeline, configs)
                sqlRead(callerSql, DatasetResolver.pipelineBound(engine, named.orNull), configs, WarehouseEnv)
                    .copy(pipeline = Option(pipeline), catalog = named.flatMap(catalogOf))
            case None => pipelineRead(engine, pipeline, configs)
        }

    /** The warehouse families' keys depend on nothing outside the config. */
    private val WarehouseEnv = SharedDatasets.Env("", None)

    /** `POST /query/postgres`: the tables `sql` reads in `database` (the
      * request's or the default), schema `public` for a short name, every
      * Postgres and pgvector pipeline a candidate. Pure. */
    def postgres(sql: String, database: String, configs: Seq[PipelineConfig], env: SharedDatasets.Env): ResolvedAccess =
        postgres(sql, database, configs, env, LedgerValueCache.Unknown)

    /** [[postgres]] with the users PostgreSQL's `"$user"` search-path entry
      * may name (`AccessLedgerCall.postgresSearchPathUsers`; Unknown applies
      * the fallback rule, `DatasetResolver.schemaUnknown`). Pure. */
    def postgres(
        sql: String,
        database: String,
        configs: Seq[PipelineConfig],
        env: SharedDatasets.Env,
        users: LedgerValueCache.Lookup[Set[String]]
    ): ResolvedAccess =
        sqlRead(sql, DatasetResolver.postgres(database), configs, env, users)

    /** `POST /query/natural` (Decision 10): the AI-written `generatedSql` is
      * resolved like caller SQL on `/query/postgres`; the `table` and
      * `schema` the caller named are not assumed to be what was read (SQL
      * that does not parse is unresolved, not the named table). Pure. */
    def natural(
        table: String,
        schema: String,
        generatedSql: String,
        database: String,
        configs: Seq[PipelineConfig],
        env: SharedDatasets.Env
    ): ResolvedAccess = postgres(generatedSql, database, configs, env)

    /** [[natural]] with the `"$user"` users, as [[postgres]]. Pure. */
    def natural(
        table: String,
        schema: String,
        generatedSql: String,
        database: String,
        configs: Seq[PipelineConfig],
        env: SharedDatasets.Env,
        users: LedgerValueCache.Lookup[Set[String]]
    ): ResolvedAccess = postgres(generatedSql, database, configs, env, users)

    /** `POST /query/mongodb` (Decision 9): the collection in `database` (as
      * `MongoDBQueryUtil.resolveQueryDatabase` resolves it). No SQL, so no
      * fingerprint. Pure. */
    def mongodb(database: String, collection: String, configs: Seq[PipelineConfig], env: SharedDatasets.Env): ResolvedAccess =
        ResolvedAccess(Rows, DatasetResolver.mongodb(database, collection, configs, env))

    /** Caller SQL to the datasets it reads: each table `SqlTables.tablesRead`
      * names, through [[DatasetResolver.resolve]], one entry per distinct
      * dataset or not-datris table. SQL that is not resolved
      * (`SqlTables`' reason) is unresolved with no dataset claimed. Always
      * carries the fingerprint ([[fingerprint]]), never the text. */
    def sqlRead(sql: String, ctx: DatasetResolver.Context, configs: Seq[PipelineConfig], env: SharedDatasets.Env): ResolvedAccess =
        sqlRead(sql, ctx, configs, env, LedgerValueCache.Known(Set.empty[String]))

    /** [[sqlRead]] with the `"$user"` users for the PostgreSQL rule of
      * `DatasetResolver.schemaUnknown`. A pgvector table matched while the
      * pgvector database is not known is an unresolved entry, and the record
      * carries `DatasetResolver.PgvectorDatabaseUnknown`. */
    def sqlRead(
        sql: String,
        ctx: DatasetResolver.Context,
        configs: Seq[PipelineConfig],
        env: SharedDatasets.Env,
        users: LedgerValueCache.Lookup[Set[String]]
    ): ResolvedAccess =
        withFingerprint(
            {
                // PostgreSQL: each name as the store resolves it (a double-quoted part
                // exactly, an unquoted one folded), compared as given.
                val pg = ctx.engine == SqlTables.Postgres
                val read =
                    if (pg) SqlTables.tablesReadParts(sql, ctx.engine).map(_.map(DatasetResolver.postgresStoredName))
                    else SqlTables.tablesRead(sql, ctx.engine)
                read
            } match {
                case Left(reason) => ResolvedAccess(Rows, Nil, unresolvedReason = Some(reason))
                case Right(tables) if DatasetResolver.schemaUnknown(ctx, tables, configs, users) =>
                    ResolvedAccess(Rows, Nil, unresolvedReason = Some(DatasetResolver.SchemaUnknown))
                case Right(tables) =>
                    // DatasetResolver over-matches a pgvector table whose database is unknown; a
                    // caller-SQL record does not claim such a match exact (review round 1, finding 2).
                    val entries = tables.flatMap(t => resolveTable(ctx, t, configs, env)).map(d =>
                        if (d.kind == "pgvector" && env != null && env.pgvectorDatabase.isEmpty && d.resolution == ResolvedAccess.Exact)
                            d.copy(resolution = ResolvedAccess.Unresolved)
                        else d
                    )
                    // A table named twice (`orders`, `public.orders`) is one entry.
                    def same(a: AccessDataset, b: AccessDataset): Boolean =
                        if (b.datasetId.isDefined) a.datasetId == b.datasetId else a.datasetId.isEmpty && a.kind == b.kind && a.table == b.table
                    val distinct = entries.foldLeft(Vector.empty[AccessDataset])((acc, d) => if (acc.exists(same(_, d))) acc else acc :+ d)
                    val vectorUnknown = distinct.exists(d => d.kind == "pgvector" && d.resolution == ResolvedAccess.Unresolved)
                    ResolvedAccess(Rows, distinct, unresolvedReason = if (vectorUnknown) Some(DatasetResolver.PgvectorDatabaseUnknown) else None)
            },
            sql
        )

    /** One name from [[sqlRead]]'s table list: on PostgreSQL already as the
      * store resolves it ([[DatasetResolver.postgresStoredName]]). */
    private def resolveTable(ctx: DatasetResolver.Context, t: Seq[String], configs: Seq[PipelineConfig], env: SharedDatasets.Env): Seq[AccessDataset] =
        if (ctx.engine == SqlTables.Postgres) DatasetResolver.resolveAsStored(ctx, t, configs, env) else DatasetResolver.resolve(ctx, t, configs, env)

    /** `access` with the fingerprint of `sql` when it has none. */
    def withFingerprint(access: ResolvedAccess, sql: String): ResolvedAccess =
        if (access == null || sql == null || access.sqlSha256.isDefined) access
        else {
            val (sha, length) = fingerprint(sql)
            access.copy(sqlSha256 = Some(sha), sqlLength = Some(length))
        }

    /** Lower-case hex SHA-256 of the UTF-8 bytes of `sql` as received, and
      * its length in characters (Decision 11). */
    def fingerprint(sql: String): (String, Int) = {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(sql.getBytes(java.nio.charset.StandardCharsets.UTF_8))
        (digest.map(b => f"${b & 0xff}%02x").mkString, sql.length)
    }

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

    /** A read whose datasets could not be resolved: unresolved with
      * `reason` ([[ResolveFailed]] by default), the named pipeline when there
      * is one. */
    def unresolved(pipeline: Option[String] = None, reason: String = ResolveFailed): ResolvedAccess =
        ResolvedAccess(Rows, Nil, pipeline = pipeline, unresolvedReason = Some(reason))
}
