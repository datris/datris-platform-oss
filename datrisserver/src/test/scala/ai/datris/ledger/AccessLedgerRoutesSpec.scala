package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import ai.datris.util.LineageService
import com.google.gson.{JsonArray, JsonObject}
import org.scalatest.funsuite.AnyFunSuite

/** plans/stories/access-ledger-store-exact-reads.md, Acceptance,
  * `AccessLedgerRoutesSpec`: the pure dataset resolution for each route kind,
  * from the config list (no Mongo, no request).
  *
  * Seam (does not exist at 266f7ee3; the implementation adds it):
  * {{{
  * // ai.datris.ledger (AccessRecord.scala or AccessLedgerRoutes.scala)
  * final case class AccessDataset(
  *     datasetId: Option[String],   // LineageService.DatasetRef.id; None only where no id can be built (story 3)
  *     kind: String,                // DatasetRef.kind
  *     pipelines: Seq[String],      // every pipeline that writes it (empty for not-datris)
  *     resolution: String           // "exact" | "not-datris" | "unresolved"
  * )
  * final case class ResolvedAccess(
  *     accessType: String,          // "rows" | "search" | "discovery"
  *     datasets: Seq[AccessDataset],
  *     pipeline: Option[String] = None,        // when the route names one pipeline
  *     catalog: Option[String] = None,         // that pipeline's catalog
  *     unresolvedReason: Option[String] = None,
  *     rowCount: Option[Long] = None           // the controller sets it; find sets the hit count
  * ) {
  *     def resolution: String   // "unresolved" when unresolvedReason is set, else the worst of
  *                              // datasets (exact < not-datris < unresolved)
  *     def flagged: Boolean     // resolution != "exact"
  * }
  *
  * object AccessLedgerRoutes {
  *     val NotResolvedYet: String = "not-resolved-yet"
  *     def isRecorded(method: String, path: String): Boolean
  *     def objectStore(pipeline: String, configs: Seq[PipelineConfig]): ResolvedAccess
  *     def warehouse(engine: String, pipeline: String, sql: Option[String], configs: Seq[PipelineConfig]): ResolvedAccess
  *     def search(store: String, container: String, schema: Option[String], configs: Seq[PipelineConfig]): ResolvedAccess
  *     def find(result: com.google.gson.JsonObject, configs: Seq[PipelineConfig]): ResolvedAccess  // CatalogFind.find's output
  *     def unresolved(pipeline: Option[String] = None): ResolvedAccess   // postgres, mongodb, natural, caller SQL
  * }
  *
  * // ai.datris.util.LineageService (Decision 7; LineageService.datasets uses it for the vector kinds)
  * def vectorDatasetRef(store: String, container: String, schema: Option[String]): DatasetRef
  * }}}
  */
class AccessLedgerRoutesSpec extends AnyFunSuite {
    import LedgerFixtures._

    private def idOf(p: PipelineConfig, kind: String): String =
        LineageService.datasets(p).find(_.kind == kind).map(_.id).getOrElse(fail(p.name + " has no " + kind + " dataset"))

    // ------------------------------------------------------------ bullet 1

    test("object-store preview: exact, the pipeline's objectstore DatasetRef.id") {
        // The pipeline also lands into Postgres: only the object-store dataset was read.
        val both = PipelineConfig(
            name = "orders",
            catalog = "Sales",
            destination = Destination(
                objectStore = ObjectStore(prefixKey = "orders_os", fileFormat = "parquet"),
                database = Database(dbName = "datris", schema = "public", table = "orders", usePostgres = true)
            )
        )
        val configs = Seq(objectStorePipeline("other"), both)
        val r = AccessLedgerRoutes.objectStore("orders", configs)
        assert(r.accessType == "rows")
        assert(r.resolution == "exact")
        assert(!r.flagged)
        assert(r.pipeline.contains("orders"))
        assert(r.catalog.contains("Sales"))
        assert(r.unresolvedReason.isEmpty)
        assert(r.datasets.size == 1, r.datasets)
        val ds = r.datasets.head
        assert(ds.datasetId.contains(idOf(both, "objectstore")))
        assert(ds.datasetId.exists(_.startsWith("dataset:objectstore:")), ds)
        assert(ds.kind == "objectstore")
        assert(ds.pipelines == Seq("orders"))
        assert(ds.resolution == "exact")
    }

    // ------------------------------------------------------------ bullet 2

    test("warehouse preview without sql: exact") {
        for (engine <- Seq("snowflake", "sqlserver", "databricks")) {
            val p = warehousePipeline("trades_" + engine, engine, catalog = "Risk")
            val configs = Seq(objectStorePipeline("unrelated"), p)
            // No sql, and blank sql (QueryAPIController.callerSqlPresent is false for both).
            for (sql <- Seq(None, Some(""), Some("   "))) {
                val r = AccessLedgerRoutes.warehouse(engine, p.name, sql, configs)
                assert(r.accessType == "rows", engine)
                assert(r.resolution == "exact", engine + " sql=" + sql)
                assert(!r.flagged, engine)
                assert(r.pipeline.contains(p.name), engine)
                assert(r.catalog.contains("Risk"), engine)
                assert(r.datasets.map(_.datasetId) == Seq(Some(idOf(p, engine))), engine + ": " + r.datasets)
                assert(r.datasets.head.kind == engine)
                assert(r.datasets.head.pipelines == Seq(p.name))
            }
        }
    }

    // ------------------------------------------------------------ bullet 3

    test("warehouse with caller sql: the tables it reads, pipeline named, no sql text") {
        // plans/stories/access-ledger-sql-tables.md replaces story 1's
        // not-resolved-yet placeholder: the caller's SQL is resolved to the
        // tables it reads (here one no pipeline writes).
        val secret = "SELECT ssn, salary FROM HR.PAYROLL WHERE name = 'Jane Q Public'"
        for (engine <- Seq("snowflake", "sqlserver", "databricks")) {
            val p = warehousePipeline("trades_" + engine, engine)
            val r = AccessLedgerRoutes.warehouse(engine, p.name, Some(secret), Seq(p))
            assert(r.accessType == "rows")
            assert(r.unresolvedReason.isEmpty, engine + ": " + r.unresolvedReason)
            assert(r.resolution == "not-datris", engine)
            assert(r.flagged, engine)
            assert(r.pipeline.contains(p.name), "the named pipeline is kept: " + r)
            // The pipeline only picks the connection; its own table was not read.
            assert(!r.datasets.exists(_.resolution == "exact"), r.datasets)
            assert(r.datasets.size == 1, r.datasets)
            val d = r.datasets.head
            assert(d.resolution == "not-datris" && d.datasetId.isEmpty && d.pipelines.isEmpty, d)
            assert(d.kind == engine, d)
            // database from the pipeline (Decision 6), schema and table from the SQL
            val db = p.destination.database.dbName
            assert(d.table.map(_.toLowerCase).contains((db + ".hr.payroll").toLowerCase), engine + ": " + d.table)
            assert(r.sqlSha256.exists(_.length == 64), r)
            // No SQL text anywhere in what the ledger keeps (every field shows in toString).
            Seq(secret, "SELECT", "salary", "Jane Q Public").foreach(s => assert(!r.toString.contains(s), engine + ": " + r))
        }
    }

    // ------------------------------------------------------------ bullet 4

    test("search of a container two pipelines write: one dataset, both pipelines") {
        val a = qdrantPipeline("docs_a", "shared_docs")
        val b = qdrantPipeline("docs_b", "shared_docs", catalog = "Support")
        val other = qdrantPipeline("elsewhere", "other_docs")
        val r = AccessLedgerRoutes.search("qdrant", "shared_docs", None, Seq(a, other, b))
        assert(r.accessType == "search")
        assert(r.resolution == "exact")
        assert(!r.flagged)
        assert(r.datasets.size == 1, r.datasets)
        val ds = r.datasets.head
        assert(ds.datasetId.contains(idOf(a, "qdrant")))
        assert(ds.datasetId.contains("dataset:qdrant:shared_docs"))
        assert(ds.kind == "qdrant")
        assert(ds.pipelines.toSet == Set("docs_a", "docs_b"))
        assert(ds.resolution == "exact")
    }

    test("search of a pgvector table one pipeline writes: exact, its stored DatasetRef.id") {
        val p = pgvectorPipeline("kb", "kb_chunks", "rag")
        val r = AccessLedgerRoutes.search("pgvector", "kb_chunks", Some("rag"), Seq(p))
        assert(r.resolution == "exact")
        assert(r.datasets.map(_.datasetId) == Seq(Some(idOf(p, "pgvector"))))
        assert(r.datasets.head.pipelines == Seq("kb"))
    }

    // ------------------------------------------------------------ bullet 5

    test("search of a container no pipeline names: not-datris, flagged") {
        val configs = Seq(qdrantPipeline("docs_a", "shared_docs"), pgvectorPipeline("kb", "kb_chunks", "rag"))
        val r = AccessLedgerRoutes.search("qdrant", "nobody_writes_this", None, configs)
        assert(r.accessType == "search")
        assert(r.resolution == "not-datris")
        assert(r.flagged)
        assert(r.datasets.size == 1, r.datasets)
        val ds = r.datasets.head
        assert(ds.resolution == "not-datris")
        assert(ds.pipelines.isEmpty)
        assert(ds.kind == "qdrant")
        // Built from the request by the same function LineageService.datasets uses.
        assert(ds.datasetId.contains(LineageService.vectorDatasetRef("qdrant", "nobody_writes_this", None).id))
        assert(ds.datasetId.contains("dataset:qdrant:nobody_writes_this"))

        // A pgvector table in another schema than the one a pipeline writes is not that table.
        val pg = AccessLedgerRoutes.search("pgvector", "kb_chunks", Some("other_schema"), configs)
        assert(pg.resolution == "not-datris" && pg.flagged)
        assert(pg.datasets.map(_.datasetId) == Seq(Some(LineageService.vectorDatasetRef("pgvector", "kb_chunks", Some("other_schema")).id)))
    }

    test("vectorDatasetRef gives the id LineageService.datasets stores for each vector store") {
        val chunking = ChunkingConfig()
        val cases: Seq[(String, String, Option[String], Destination)] = Seq(
            ("qdrant", "q1", None, Destination(qdrant = QdrantConfig("q1", chunking, null, null, null))),
            ("weaviate", "W1", None, Destination(weaviate = WeaviateConfig("W1", chunking, null, null, null))),
            ("milvus", "m1", None, Destination(milvus = MilvusConfig("m1", chunking, null, null, null))),
            ("chroma", "c1", None, Destination(chroma = ChromaConfig("c1", chunking, null, null, null))),
            ("pgvector", "t1", Some("s1"), Destination(pgvector = PGVectorConfig("t1", "s1", chunking, null, null, null))),
            // a pgvector destination with no schema is stored under public
            ("pgvector", "t2", None, Destination(pgvector = PGVectorConfig("t2", null, chunking, null, null, null)))
        )
        for ((store, container, schema, dest) <- cases) {
            val stored = LineageService.datasets(PipelineConfig(name = "p", destination = dest))
            assert(stored.size == 1, stored)
            assert(LineageService.vectorDatasetRef(store, container, schema) == stored.head, store)
        }
    }

    // ------------------------------------------------------------ bullet 6

    private def hit(name: String, source: Option[String] = None): JsonObject = {
        val o = new JsonObject()
        o.addProperty("name", name)
        source.foreach(o.addProperty("source", _))
        o
    }

    private def findResult(hits: JsonObject*): JsonObject = {
        val out = new JsonObject()
        val arr = new JsonArray()
        hits.foreach(arr.add)
        out.add("results", arr)
        out.addProperty("count", hits.size)
        out.addProperty("totalMatches", hits.size)
        out
    }

    test("find: discovery record with each hit's datasets and the hit count") {
        val orders = PipelineConfig(
            name = "orders",
            catalog = "Sales",
            destination = Destination(
                objectStore = ObjectStore(prefixKey = "orders", fileFormat = "parquet"),
                database = Database(dbName = "datris", schema = "public", table = "orders", usePostgres = true)
            )
        )
        val docs = qdrantPipeline("docs", "docs_chunks")
        val notHit = postgresPipeline("payroll")
        val configs = Seq(orders, docs, notHit)

        val r = AccessLedgerRoutes.find(findResult(hit("orders"), hit("docs")), configs)
        assert(r.accessType == "discovery")
        assert(r.rowCount.contains(2L), "rowCount is the hit count: " + r.rowCount)
        assert(r.resolution == "exact")
        val ids = r.datasets.flatMap(_.datasetId).toSet
        val expected = (LineageService.datasets(orders) ++ LineageService.datasets(docs)).map(_.id).toSet
        assert(ids == expected, r.datasets)
        assert(!ids.exists(_.contains("payroll")), "a pipeline that was not a hit is not listed")
        r.datasets.filter(_.datasetId.exists(id => LineageService.datasets(orders).map(_.id).contains(id))).foreach(d =>
            assert(d.pipelines.contains("orders"), d)
        )
        r.datasets.filter(_.datasetId.contains(idOf(docs, "qdrant"))).foreach(d => assert(d.pipelines.contains("docs"), d))
    }

    test("find: Unity Catalog hits are not Datris-landed and are left out") {
        val orders = objectStorePipeline("orders")
        // With includeUnityCatalog every hit carries `source`.
        val r = AccessLedgerRoutes.find(
            findResult(hit("orders", Some("datris")), hit("main.default.vendor_prices", Some("unity-catalog"))),
            Seq(orders)
        )
        assert(r.accessType == "discovery")
        assert(r.datasets.flatMap(_.datasetId) == Seq(idOf(orders, "objectstore")), r.datasets)
        assert(!r.datasets.exists(d => d.datasetId.exists(_.contains("vendor_prices"))))
    }

    // ------------------------------------------------------------ bullet 7

    test("postgres, mongodb and natural: resolved from the sql or the collection") {
        // plans/stories/access-ledger-sql-tables.md replaces story 1's
        // not-resolved-yet placeholder on these three routes.
        for (route <- Seq("/api/v1/query/postgres", "/api/v1/query/mongodb", "/api/v1/query/natural"))
            assert(AccessLedgerRoutes.isRecorded("POST", route), route + " is a recorded route")
        val env = ai.datris.util.SharedDatasets.Env("datris-bucket", Some("datris"))
        val orders = postgresPipeline("orders")
        val events = PipelineConfig(
            name = "events",
            catalog = "Ops",
            destination = Destination(database = Database(dbName = "datris", table = "events", useMongoDB = true))
        )
        val configs = Seq(orders, events)
        val pg = AccessLedgerRoutes.postgres("SELECT * FROM public.orders", "datris", configs, env)
        val mongo = AccessLedgerRoutes.mongodb("datris", "events", configs, env)
        val natural = AccessLedgerRoutes.natural("orders", "public", "SELECT id FROM public.orders LIMIT 5", "datris", configs, env)
        for (
            (label, r, ds) <- Seq(("postgres", pg, orders -> "postgres"), ("mongodb", mongo, events -> "mongodb"), ("natural", natural, orders -> "postgres"))
        ) {
            assert(r.accessType == "rows", label)
            assert(r.resolution == "exact", label + ": " + r)
            assert(!r.flagged, label)
            assert(r.unresolvedReason.isEmpty, label)
            assert(r.pipeline.isEmpty, label + ": these routes name no pipeline")
            assert(r.datasets.flatMap(_.datasetId) == Seq(idOf(ds._1, ds._2)), label + ": " + r.datasets)
        }
        assert(pg.sqlSha256.isDefined && natural.sqlSha256.isDefined)
        assert(mongo.sqlSha256.isEmpty, "mongodb takes no SQL")
    }

    // ------------------------------------------------------------ the recorded route list

    test("the recorded routes are the read routes this story names, and nothing else") {
        val recorded = Seq(
            "POST" -> "/api/v1/query/objectstore",
            "POST" -> "/api/v1/query/snowflake",
            "POST" -> "/api/v1/query/sqlserver",
            "POST" -> "/api/v1/query/databricks",
            "POST" -> "/api/v1/query/postgres",
            "POST" -> "/api/v1/query/mongodb",
            "POST" -> "/api/v1/query/natural",
            "POST" -> "/api/v1/search/qdrant",
            "POST" -> "/api/v1/search/pgvector",
            "GET" -> "/api/v1/catalog/find"
        )
        recorded.foreach { case (m, p) => assert(AccessLedgerRoutes.isRecorded(m, p), m + " " + p) }
        val notRecorded = Seq(
            "POST" -> "/api/v1/ai/answer", // answers from the caller's own context
            "GET" -> "/api/v1/pipeline/dest-types", // a known gap, out of scope
            "POST" -> "/api/v1/pipeline",
            "GET" -> "/api/v1/pipeline",
            "GET" -> "/api/v1/query/objectstore", // wrong method
            "GET" -> "/api/v1/audit-log"
        )
        notRecorded.foreach { case (m, p) => assert(!AccessLedgerRoutes.isRecorded(m, p), m + " " + p) }
    }
}
