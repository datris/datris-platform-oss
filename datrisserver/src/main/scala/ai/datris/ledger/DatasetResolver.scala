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
    private def filled(ctx: Context, parts: Seq[String]): Option[(String, String, String)] = {
        // PostgreSQL folds an unquoted name to lower case, and every name
        // Catalyst hands over was unquoted (it cannot parse a double-quoted
        // table name).
        val ps = if (ctx.engine == "postgres") parts.map(p => orEmpty(p).toLowerCase(Locale.ROOT)) else parts.map(orEmpty)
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
      * qualified name is matched as usual. */
    def schemaUnknown(ctx: Context, tables: Seq[Seq[String]]): Boolean =
        ctx != null && {
            val short = Option(tables).getOrElse(Nil).filter(_.size == 1).map(t => orEmpty(t.head).toLowerCase(Locale.ROOT))
            ctx.engine match {
                case "postgres" => short.exists(_.startsWith("pg_"))
                case "sqlserver" =>
                    short.exists(_.startsWith("sys")) || short.nonEmpty && {
                        val dbo = ai.datris.util.SqlServerConnectionUtil.DefaultSchema.toLowerCase(Locale.ROOT)
                        clean(ctx.schema).map(_.toLowerCase(Locale.ROOT)).getOrElse(dbo) != dbo
                    }
                case _ => false
            }
        }

    /** One table name (`SqlTables.tablesRead` parts) to its entries. */
    def resolve(ctx: Context, parts: Seq[String], configs: Seq[PipelineConfig], env: SharedDatasets.Env): Seq[AccessDataset] = {
        val engine = ctx.engine
        filled(ctx, Option(parts).getOrElse(Nil)) match {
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

    private def notDatris(kind: String, table: String): AccessDataset =
        AccessDataset(None, kind, Nil, ResolvedAccess.NotDatris, table = Some(table))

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
