package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.PipelineConfig
import ai.datris.util.{LineageService, SharedDatasets}

import java.util.Locale

/** A table named in caller SQL (or a MongoDB collection) to the datasets
  * Datris lands there (plans/stories/access-ledger-sql-tables.md, Decisions
  * 6-9). Pure: the config list and the environment's key inputs are passed in.
  *
  * The name is filled in from the [[Context]] (Decision 6), normalised and
  * keyed exactly as `SharedDatasets.keysOf` keys a pipeline's table
  * (`SharedDatasets.tableKey`), and compared with `SharedDatasets.overlaps`
  * against the candidate pipelines' keys of the same family (Decision 7).
  * Each matched `LineageService.DatasetRef.id` is one `exact` entry listing
  * every candidate pipeline that writes it; no match is one `not-datris`
  * entry naming the table as resolved (Decision 8). */
object DatasetResolver {

    /** How a short name is filled in and which pipelines are candidates.
      * `secret` is Some only on the pipeline-bound routes: then only pipelines
      * of `engine` whose `credentialsSecret` is the same are candidates. */
    final case class Context(engine: String, database: String, schema: String, secret: Option[Option[String]])

    private def clean(s: String): Option[String] = Option(s).map(_.trim).filter(_.nonEmpty)

    /** `snowflake` | `sqlserver` | `databricks`: a missing database and
      * schema come from `named.destination.database`; only pipelines of
      * `engine` with the same `credentialsSecret` as `named` are candidates. */
    def pipelineBound(engine: String, named: PipelineConfig): Context = {
        val db = Option(named).flatMap(n => Option(n.destination)).flatMap(d => Option(d.database))
        Context(
            Option(engine).map(_.toLowerCase(Locale.ROOT)).orNull,
            db.map(_.dbName).orNull,
            db.map(_.schema).orNull,
            Some(db.flatMap(d => clean(d.credentialsSecret)))
        )
    }

    /** `/query/postgres` and `/query/natural`: `database` (the request's or
      * the default), schema `public`; every Postgres and pgvector pipeline is
      * a candidate (one platform connection). */
    def postgres(database: String): Context = Context("postgres", database, "public", None)

    private def orEmpty(s: String): String = if (s == null) "" else s

    /** The (database, schema, table) a name means in `ctx`, before the
      * engine's normalisation; None for a name of four or more parts. */
    private def filled(ctx: Context, parts: Seq[String], fold: Boolean): Option[(String, String, String)] = {
        // PostgreSQL folds an unquoted name to lower case; [[resolve]] takes
        // every name as unquoted, [[resolveAsStored]] takes names already as
        // PostgreSQL keeps them (a quoted name exactly, an unquoted one folded).
        val ps = if (fold && ctx.engine == "postgres") parts.map(p => orEmpty(p).toLowerCase(Locale.ROOT)) else parts.map(orEmpty)
        ps match {
            case Seq(t) => Some((ctx.database, ctx.schema, t))
            case Seq(s, t) => Some((ctx.database, s, t))
            case Seq(d, s, t) => Some((d, s, t))
            case _ => None
        }
    }

    private def isCandidate(ctx: Context, c: PipelineConfig): Boolean =
        c != null && c.destination != null && (ctx.secret match {
            case None => true
            case Some(secret) => c.destination.database != null && clean(c.destination.database.credentialsSecret) == secret
        })

    /** `unresolvedReason` of a read whose unqualified name the store may
      * look up in a schema the platform cannot tell:
      *   - SQL Server, a pipeline whose schema is not `dbo`: the connection
      *     does not set a session schema, so SQL Server resolves the name in
      *     the login's default schema, which the platform does not know;
      *   - SQL Server, a name starting with `sys` (any case): the `sys`
      *     catalog and the compatibility views (`sysobjects`, `syscolumns`)
      *     resolve from every database and schema;
      *   - PostgreSQL (`/query/postgres`, `/query/natural`), a name starting
      *     with `pg_` (any case): PostgreSQL searches `pg_catalog` before
      *     `public`, so the name is the system relation when one of that
      *     name exists and the `public` table otherwise; the ledger cannot
      *     ask the store which (Docker E2E finding A1). */
    val SchemaUnknown: String = "schema-unknown"

    /** True when some one-part name is one [[SchemaUnknown]] describes. A
      * qualified name is matched as usual. With no pipeline list and logins
      * given, the PostgreSQL `"$user"` rule ([[schemaUnknown(Context, Seq, Seq, LedgerValueCache.Lookup)]])
      * has nothing to apply to. */
    def schemaUnknown(ctx: Context, tables: Seq[Seq[String]]): Boolean =
        schemaUnknown(ctx, tables, Nil, LedgerValueCache.Known(Set.empty[String]))

    /** [[schemaUnknown]] with PostgreSQL's `"$user"` search-path entry
      * (review round 1, finding 3). The query connection sets no
      * `search_path`, so PostgreSQL looks a short name up in the schema named
      * like the session user before `public`, and the loader creates each
      * pipeline's schema. On `/query/postgres` and `/query/natural`:
      *   - `users` Known: a short name is schema-unknown when a Postgres or
      *     pgvector pipeline writes a schema named like one of the users
      *     (case-folded; any table may be in that schema);
      *   - `users` Unknown (not read yet, or unreadable): a short name is
      *     schema-unknown when a Postgres or pgvector pipeline writes a table
      *     of that name in a schema other than `public`. */
    def schemaUnknown(ctx: Context, tables: Seq[Seq[String]], configs: Seq[PipelineConfig], users: LedgerValueCache.Lookup[Set[String]]): Boolean =
        ctx != null && {
            val short = Option(tables).getOrElse(Nil).filter(_.size == 1).map(t => orEmpty(t.head).toLowerCase(Locale.ROOT))
            ctx.engine match {
                case "postgres" =>
                    short.exists(_.startsWith("pg_")) || short.nonEmpty && {
                        val written = Option(configs).getOrElse(Nil).flatMap(postgresTablesOf).filter(_._1 != "public")
                        users match {
                            case LedgerValueCache.Known(us) => written.exists(w => us.contains(w._1))
                            case LedgerValueCache.Unknown => written.exists(w => short.contains(w._2))
                        }
                    }
                case "sqlserver" =>
                    short.exists(_.startsWith("sys")) || short.nonEmpty && {
                        val dbo = ai.datris.util.SqlServerConnectionUtil.DefaultSchema.toLowerCase(Locale.ROOT)
                        clean(ctx.schema).map(_.toLowerCase(Locale.ROOT)).getOrElse(dbo) != dbo
                    }
                case _ => false
            }
        }

    /** The (schema, table) pairs, lower-cased, a Postgres or pgvector
      * pipeline writes (a blank schema is `public`). */
    private[datris] def postgresTablesOf(c: PipelineConfig): Seq[(String, String)] =
        if (c == null || c.destination == null) Nil
        else {
            val d = c.destination
            def low(s: String): String = orEmpty(s).trim.toLowerCase(Locale.ROOT)
            def schemaOr(s: String): String = if (clean(s).isEmpty) "public" else low(s)
            val pg = Option(d.database).filter(db => db.usePostgres && clean(db.table).isDefined).map(db => (schemaOr(db.schema), low(db.table)))
            val vec = Option(d.pgvector).filter(v => clean(v.tableName).isDefined).map(v => (schemaOr(v.schemaName), low(v.tableName)))
            pg.toSeq ++ vec.toSeq
        }

    /** The schemas, lower-cased, a Postgres or pgvector pipeline writes. */
    private[datris] def postgresSchemaOf(c: PipelineConfig): Seq[String] = postgresTablesOf(c).map(_._1)

    /** `unresolvedReason` of a caller-SQL record that matched a pgvector table
      * while the pgvector database was not known (its secret not read yet,
      * unreadable or absent): the match is not claimed exact (review round 1,
      * finding 2). */
    val PgvectorDatabaseUnknown: String = "pgvector-database-unknown"

    /** One table name (`SqlTables.tablesRead` parts) to its entries. */
    def resolve(ctx: Context, parts: Seq[String], configs: Seq[PipelineConfig], env: SharedDatasets.Env): Seq[AccessDataset] =
        resolve(ctx, parts, configs, env, fold = true)

    /** [[resolve]] for a PostgreSQL name already as the store resolves it
      * (`SqlTables.Part`s: a double-quoted part exactly as written, an
      * unquoted one lower-cased), compared as given: `"Orders"` is only the
      * table stored as `Orders` (the loader quotes the configured name), never
      * a pipeline's `orders`. On other engines the same as [[resolve]]. */
    def resolveAsStored(ctx: Context, parts: Seq[String], configs: Seq[PipelineConfig], env: SharedDatasets.Env): Seq[AccessDataset] =
        resolve(ctx, parts, configs, env, fold = false)

    /** The PostgreSQL name of `parts` as the store resolves it: a quoted part
      * as written, an unquoted one lower-cased (unquoted names reaching here
      * are ASCII: Spark's lexer takes no other letter in a bare name). */
    def postgresStoredName(parts: Seq[SqlTables.Part]): Seq[String] =
        Option(parts).getOrElse(Nil).map(p => if (p.quoted) orEmpty(p.name) else orEmpty(p.name).toLowerCase(Locale.ROOT))

    private def resolve(ctx: Context, parts: Seq[String], configs: Seq[PipelineConfig], env: SharedDatasets.Env, fold: Boolean): Seq[AccessDataset] = {
        val engine = ctx.engine
        filled(ctx, Option(parts).getOrElse(Nil), fold) match {
            case None => Seq(notDatris(engine, Option(parts).getOrElse(Nil).map(orEmpty).mkString(".")))
            case Some((d, s, t)) =>
                val key = SharedDatasets.tableKey(engine, d, s, t)
                val found = matches(key, Option(configs).getOrElse(Nil).filter(c => isCandidate(ctx, c)), env)
                if (found.nonEmpty) found else Seq(notDatris(engine, key.parts.mkString(".")))
        }
    }

    /** Decision 9: a MongoDB collection in `database` (as MongoDBQueryUtil
      * resolves it), family `mongodb`; every MongoDB pipeline is a candidate. */
    def mongodb(database: String, collection: String, configs: Seq[PipelineConfig], env: SharedDatasets.Env): Seq[AccessDataset] = {
        val key = SharedDatasets.tableKey("mongodb", database, null, collection)
        val found = matches(key, Option(configs).getOrElse(Nil).filter(c => c != null && c.destination != null), env)
        if (found.nonEmpty) found else Seq(notDatris("mongodb", key.parts.mkString(".")))
    }

    /** The table label is bounded as a dataset id is
      * (`AccessLedgerRoutes.boundedDatasetId`: at most 255 characters, a
      * longer one cut with `~sha256:` and the hash of the whole name). */
    private def notDatris(kind: String, table: String): AccessDataset =
        AccessDataset(None, kind, Nil, ResolvedAccess.NotDatris, table = Some(AccessLedgerRoutes.boundedDatasetId(table)))

    /** One exact entry per distinct DatasetRef.id the key overlaps, in
      * config order, each listing every pipeline writing it. */
    private def matches(key: SharedDatasets.Key, candidates: Seq[PipelineConfig], env: SharedDatasets.Env): Seq[AccessDataset] = {
        val hits: Seq[(LineageService.DatasetRef, String)] = candidates.flatMap { c =>
            val refs = LineageService.datasets(c)
            SharedDatasets
                .keysOf(c, env)
                .filter(k => k.family == key.family && SharedDatasets.overlaps(key, k))
                .flatMap(k => refs.find(_.kind == k.kind))
                .distinct
                .map(ref => ref -> c.name)
        }
        hits.map(_._1.id).distinct.map { id =>
            val mine = hits.filter(_._1.id == id)
            AccessDataset(Some(id), mine.head._1.kind, mine.map(_._2).distinct, ResolvedAccess.Exact)
        }
    }
}
