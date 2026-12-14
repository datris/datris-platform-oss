package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import ai.datris.util.{LineageService, SharedDatasets}
import org.scalatest.funsuite.AnyFunSuite

/** plans/stories/access-ledger-sql-tables.md, Acceptance,
  * `DatasetResolverSpec`: a table name read by caller SQL (or a MongoDB
  * collection) to the datasets Datris lands there (Decisions 6-9). Pure: the
  * config list and the environment's key inputs are passed in.
  *
  * Seam (does not exist at ddbcefb0; the implementation adds it):
  * {{{
  * // ai.datris.ledger.DatasetResolver (new, pure)
  * object DatasetResolver {
  *     // How a short name is filled in and which pipelines are candidates.
  *     // Opaque to the specs: they only build one with the two constructors.
  *     type Context  // (a case class is fine)
  *
  *     // Pipeline-bound routes (snowflake | sqlserver | databricks): a missing
  *     // database and schema come from `named.destination.database`; only
  *     // pipelines of `engine` with the same `credentialsSecret` as `named`
  *     // are candidates (Decisions 6, 7).
  *     def pipelineBound(engine: String, named: PipelineConfig): Context
  *
  *     // /query/postgres and /query/natural: `database` (the request's or the
  *     // default), schema `public`; every Postgres and pgvector pipeline is a
  *     // candidate (one platform connection).
  *     def postgres(database: String): Context
  *
  *     // One table name (SqlTables.tablesRead parts) to its entries:
  *     //  - each overlapping pipeline key (SharedDatasets.overlaps, the key
  *     //    built exactly as keysOf builds it): one `exact` AccessDataset per
  *     //    distinct LineageService.DatasetRef.id, every writing pipeline listed;
  *     //  - no match: one `not-datris` entry, datasetId None, pipelines empty,
  *     //    kind = the engine, `table` = "database.schema.table" as resolved.
  *     def resolve(ctx: Context, parts: Seq[String], configs: Seq[PipelineConfig], env: SharedDatasets.Env): Seq[AccessDataset]
  *
  *     // Decision 9: a MongoDB collection in `database` (as MongoDBQueryUtil
  *     // resolves it), family mongodb; not-datris `table` = "database.collection".
  *     def mongodb(database: String, collection: String, configs: Seq[PipelineConfig], env: SharedDatasets.Env): Seq[AccessDataset]
  * }
  *
  * // ai.datris.ledger.AccessDataset gains a last field (story 4's CSV column):
  * table: Option[String] = None   // the name as resolved; set on not-datris entries
  * }}}
  */
class DatasetResolverSpec extends AnyFunSuite {
    import LedgerFixtures._

    private val sharedEnv = SharedDatasets.Env("datris-bucket", Some("datris"))

    private def idOf(p: PipelineConfig, kind: String): String =
        LineageService.datasets(p).find(_.kind == kind).map(_.id).getOrElse(fail(p.name + " has no " + kind + " dataset"))

    private def pg(name: String, table: String = null, schema: String = "public", database: String = "datris"): PipelineConfig =
        PipelineConfig(
            name = name,
            catalog = "Sales",
            destination = Destination(database = Database(dbName = database, schema = schema, table = Option(table).getOrElse(name), usePostgres = true))
        )

    private def snowflake(name: String, table: String, secret: String, database: String = "ANALYTICS", schema: String = "PUBLIC"): PipelineConfig =
        PipelineConfig(
            name = name,
            catalog = "Sales",
            destination = Destination(database = Database(dbName = database, schema = schema, table = table, useSnowflake = true, credentialsSecret = secret))
        )

    private def mongo(name: String, database: String, collection: String): PipelineConfig =
        PipelineConfig(name = name, catalog = "Sales", destination = Destination(database = Database(dbName = database, table = collection, useMongoDB = true)))

    private def single(ds: Seq[AccessDataset]): AccessDataset = {
        assert(ds.size == 1, "one entry: " + ds)
        ds.head
    }

    private def assertNotDatris(d: AccessDataset, kind: String): Unit = {
        assert(d.resolution == "not-datris", d)
        assert(d.datasetId.isEmpty, "no datasetId for a table no pipeline writes: " + d)
        assert(d.pipelines.isEmpty, d)
        assert(d.kind == kind, d)
        assert(ResolvedAccess("rows", Seq(d)).flagged)
        assert(ResolvedAccess("rows", Seq(d)).resolution == "not-datris")
    }

    // ------------------------------------------------------------ the named cases

    test("postgres public.orders matches the pipeline that writes it, exact, its DatasetRef.id") {
        val orders = pg("orders")
        val configs = Seq(pg("customers"), orders, objectStorePipeline("orders_os"))
        val d = single(DatasetResolver.resolve(DatasetResolver.postgres("datris"), Seq("public", "orders"), configs, sharedEnv))
        assert(d.resolution == "exact")
        assert(d.datasetId.contains(idOf(orders, "postgres")))
        assert(d.kind == "postgres")
        assert(d.pipelines == Seq("orders"))
        assert(!ResolvedAccess("rows", Seq(d)).flagged)
        // A three-part name in the same database is the same table.
        val three = single(DatasetResolver.resolve(DatasetResolver.postgres("datris"), Seq("datris", "public", "orders"), configs, sharedEnv))
        assert(three.datasetId.contains(idOf(orders, "postgres")))
    }

    test("an unqualified name takes the pipeline's database and schema") {
        // pipeline-bound: database and schema from the named pipeline
        val trades = snowflake("trades", "TRADES", "sf")
        val positions = snowflake("positions", "POSITIONS", "sf", schema = "RISK")
        val configs = Seq(trades, positions)
        val bound = DatasetResolver.pipelineBound("snowflake", trades)
        val short = single(DatasetResolver.resolve(bound, Seq("TRADES"), configs, sharedEnv))
        assert(short.resolution == "exact" && short.datasetId.contains(idOf(trades, "snowflake")), short)
        // schema.table: the database still comes from the pipeline
        val two = single(DatasetResolver.resolve(bound, Seq("RISK", "POSITIONS"), configs, sharedEnv))
        assert(two.resolution == "exact" && two.datasetId.contains(idOf(positions, "snowflake")), two)
        // a short name the pipeline's schema does not hold
        val notThere = single(DatasetResolver.resolve(bound, Seq("POSITIONS"), configs, sharedEnv))
        assertNotDatris(notThere, "snowflake")
        assert(notThere.table.map(_.toUpperCase).contains("ANALYTICS.PUBLIC.POSITIONS"), notThere)

        // /query/postgres: the request's database, schema public
        val orders = pg("orders")
        val elsewhere = pg("ledger", schema = "finance")
        val pgShort = single(DatasetResolver.resolve(DatasetResolver.postgres("datris"), Seq("orders"), Seq(orders, elsewhere), sharedEnv))
        assert(pgShort.resolution == "exact" && pgShort.datasetId.contains(idOf(orders, "postgres")), pgShort)
        // Stated limit (Decision 6): search_path is not seen, so a short name
        // outside public is not-datris.
        val pgOther = single(DatasetResolver.resolve(DatasetResolver.postgres("datris"), Seq("ledger"), Seq(orders, elsewhere), sharedEnv))
        assertNotDatris(pgOther, "postgres")
        assert(pgOther.table.contains("datris.public.ledger"), pgOther)
        // Another request database: the same names are other tables.
        assertNotDatris(single(DatasetResolver.resolve(DatasetResolver.postgres("otherdb"), Seq("orders"), Seq(orders), sharedEnv)), "postgres")
    }

    test("snowflake names match case-insensitively as effectiveName does") {
        val trades = snowflake("trades", "TRADES", "sf")
        val bound = DatasetResolver.pipelineBound("snowflake", trades)
        for (parts <- Seq(Seq("trades"), Seq("Public", "Trades"), Seq("analytics", "public", "trades"), Seq("ANALYTICS", "PUBLIC", "TRADES"))) {
            val d = single(DatasetResolver.resolve(bound, parts, Seq(trades), sharedEnv))
            assert(d.resolution == "exact", parts + ": " + d)
            assert(d.datasetId.contains(idOf(trades, "snowflake")), parts + ": " + d)
        }
        // A pipeline whose configured name is lower case lands the upper-case
        // table (effectiveName); an unquoted name in SQL matches it.
        val lower = snowflake("events", "events", "sf", database = "analytics", schema = "public")
        val d = single(DatasetResolver.resolve(DatasetResolver.pipelineBound("snowflake", lower), Seq("EVENTS"), Seq(lower), sharedEnv))
        assert(d.resolution == "exact" && d.datasetId.contains(idOf(lower, "snowflake")), d)
    }

    test("a table two pipelines write lists both") {
        val a = pg("orders_loader_a", table = "orders")
        val b = pg("orders_loader_b", table = "orders")
        val other = pg("customers")
        val d = single(DatasetResolver.resolve(DatasetResolver.postgres("datris"), Seq("public", "orders"), Seq(a, other, b), sharedEnv))
        assert(d.resolution == "exact")
        assert(d.datasetId.contains(idOf(a, "postgres")))
        assert(d.pipelines.toSet == Set("orders_loader_a", "orders_loader_b"), d)
    }

    test("a same-named table under another credentials secret is not-datris") {
        val mine = snowflake("trades", "TRADES", "sf")
        // Another account (secret) has a VENDOR table at the same coordinates.
        val theirs = snowflake("vendor", "VENDOR", "sf-other-account")
        val configs = Seq(mine, theirs)
        val bound = DatasetResolver.pipelineBound("snowflake", mine)
        val d = single(DatasetResolver.resolve(bound, Seq("ANALYTICS", "PUBLIC", "VENDOR"), configs, sharedEnv))
        assertNotDatris(d, "snowflake")
        // A pipeline on the same secret writing it makes it exact.
        val sameAccount = snowflake("vendor_here", "VENDOR", "sf")
        val e = single(DatasetResolver.resolve(bound, Seq("ANALYTICS", "PUBLIC", "VENDOR"), configs :+ sameAccount, sharedEnv))
        assert(e.resolution == "exact" && e.pipelines == Seq("vendor_here"), e)
        // Two pipelines on two secrets at the same coordinates: only the one on
        // the named pipeline's secret is listed.
        val twin = snowflake("trades_twin", "TRADES", "sf-other-account")
        val t = single(DatasetResolver.resolve(bound, Seq("TRADES"), Seq(mine, twin), sharedEnv))
        assert(t.resolution == "exact" && t.pipelines == Seq("trades"), t)
    }

    test("a table no pipeline writes is not-datris with its full name and flagged") {
        val configs = Seq(pg("orders"), pg("customers"))
        val d = single(DatasetResolver.resolve(DatasetResolver.postgres("datris"), Seq("pg_catalog", "pg_class"), configs, sharedEnv))
        assertNotDatris(d, "postgres")
        assert(d.table.contains("datris.pg_catalog.pg_class"), d)
        // an unqualified one is filled in before it is recorded
        val short = single(DatasetResolver.resolve(DatasetResolver.postgres("datris"), Seq("nobody_writes_this"), configs, sharedEnv))
        assert(short.table.contains("datris.public.nobody_writes_this"), short)
        // the record of a read of only such a table is not-datris and flagged
        val rec = ResolvedAccess("rows", Seq(d, short))
        assert(rec.resolution == "not-datris" && rec.flagged)
    }

    test("a mongodb collection matches by database and collection") {
        val events = mongo("events", "datris", "events")
        val configs = Seq(events, mongo("orders_m", "datris", "orders"))
        val d = single(DatasetResolver.mongodb("datris", "events", configs, sharedEnv))
        assert(d.resolution == "exact")
        assert(d.datasetId.contains(idOf(events, "mongodb")))
        assert(d.kind == "mongodb")
        assert(d.pipelines == Seq("events"))
        // Another database: the same collection name is another collection.
        val other = single(DatasetResolver.mongodb("analytics", "events", configs, sharedEnv))
        assertNotDatris(other, "mongodb")
        assert(other.table.contains("analytics.events"), other)
        // MongoDB names are case-sensitive.
        assertNotDatris(single(DatasetResolver.mongodb("datris", "Events", configs, sharedEnv)), "mongodb")
        // A Postgres table of the same name is not this collection.
        assertNotDatris(single(DatasetResolver.mongodb("datris", "customers", Seq(pg("customers")), sharedEnv)), "mongodb")
    }

    test("a postgres table that is a pgvector table resolves to the pgvector dataset") {
        val kb = pgvectorPipeline("kb", "kb_chunks", "rag")
        val d = single(DatasetResolver.resolve(DatasetResolver.postgres("datris"), Seq("rag", "kb_chunks"), Seq(kb, pg("orders")), sharedEnv))
        assert(d.resolution == "exact", d)
        assert(d.kind == "pgvector", d)
        assert(d.datasetId.contains(LineageService.vectorDatasetRef("pgvector", "kb_chunks", Some("rag")).id), d)
        assert(d.datasetId.contains(idOf(kb, "pgvector")))
        assert(d.pipelines == Seq("kb"))
        // pgvector database unknown (no pgvector secret database): the
        // over-matching direction, as SharedDatasets.overlaps.
        val unknown = SharedDatasets.Env("datris-bucket", None)
        val u = single(DatasetResolver.resolve(DatasetResolver.postgres("datris"), Seq("rag", "kb_chunks"), Seq(kb), unknown))
        assert(u.resolution == "exact" && u.kind == "pgvector", u)
        // pgvector in a known other database: not this table.
        val elsewhere = SharedDatasets.Env("datris-bucket", Some("vectors"))
        assertNotDatris(single(DatasetResolver.resolve(DatasetResolver.postgres("datris"), Seq("rag", "kb_chunks"), Seq(kb), elsewhere)), "postgres")
    }

    // ------------------------------------------------------------ adversarial

    test("case and quoting against SharedDatasets.Key: each engine compares names the way it resolves them") {
        // PostgreSQL folds an unquoted name to lower case (Catalyst cannot
        // parse a double-quoted table name, so every name it hands over was
        // unquoted in the PostgreSQL statement).
        val orders = pg("orders")
        for (parts <- Seq(Seq("PUBLIC", "ORDERS"), Seq("Public", "Orders"), Seq("DATRIS", "public", "orders"))) {
            val d = single(DatasetResolver.resolve(DatasetResolver.postgres("datris"), parts, Seq(orders), sharedEnv))
            assert(d.resolution == "exact" && d.datasetId.contains(idOf(orders, "postgres")), parts + ": " + d)
        }
        // SQL Server: lower-cased with the default schema, as keysOf.
        val ms = warehousePipeline("trades_sqlserver", "sqlserver")
        val msBound = DatasetResolver.pipelineBound("sqlserver", ms)
        for (parts <- Seq(Seq("TRADES_SQLSERVER"), Seq("DBO", "Trades_SqlServer"), Seq("Sales", "dbo", "trades_sqlserver"))) {
            val d = single(DatasetResolver.resolve(msBound, parts, Seq(ms), sharedEnv))
            assert(d.resolution == "exact" && d.datasetId.contains(idOf(ms, "sqlserver")), parts + ": " + d)
        }
        // Databricks: effectiveName lower-cases, backtick-quoted or not.
        val dbx = warehousePipeline("trades_databricks", "databricks")
        val dbxBound = DatasetResolver.pipelineBound("databricks", dbx)
        for (parts <- Seq(Seq("TRADES_DATABRICKS"), Seq("Main", "Default", "Trades_Databricks"))) {
            val d = single(DatasetResolver.resolve(dbxBound, parts, Seq(dbx), sharedEnv))
            assert(d.resolution == "exact" && d.datasetId.contains(idOf(dbx, "databricks")), parts + ": " + d)
        }
    }

    test("Postgres names compare on the 63 bytes PostgreSQL keeps") {
        val long = "t" * 70
        val p = pg("long_name", table = long)
        // PostgreSQL cuts both to the same 63 bytes: the same table.
        val d = single(DatasetResolver.resolve(DatasetResolver.postgres("datris"), Seq("public", ("t" * 63) + "zzzz"), Seq(p), sharedEnv))
        assert(d.resolution == "exact" && d.datasetId.contains(idOf(p, "postgres")), d)
    }

    test("an engine's tables never match another engine's pipelines") {
        val sf = snowflake("orders_sf", "ORDERS", "sf", database = "datris", schema = "public")
        val ms = warehousePipeline("orders", "sqlserver")
        // /query/postgres reading public.orders: neither the Snowflake nor the SQL Server table.
        assertNotDatris(single(DatasetResolver.resolve(DatasetResolver.postgres("datris"), Seq("public", "orders"), Seq(sf, ms), sharedEnv)), "postgres")
        // A Snowflake read of a table only a Postgres pipeline writes.
        val pgOrders = pg("orders_pg", table = "ORDERS", schema = "PUBLIC", database = "ANALYTICS")
        assertNotDatris(
            single(DatasetResolver.resolve(DatasetResolver.pipelineBound("snowflake", snowflake("t", "T", "sf")), Seq("ORDERS"), Seq(pgOrders), sharedEnv)),
            "snowflake"
        )
    }
}
