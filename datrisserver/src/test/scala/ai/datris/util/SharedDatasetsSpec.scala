package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

/** Story: Hidden dataset writes
  * (plans/stories/restricted-hidden-dataset-writes.md), Acceptance, SharedDatasetsSpec.
  *
  * Pure identity rules for structured datasets (no I/O). Signatures assumed:
  * {{{
  * object SharedDatasets {
  *   case class Env(defaultBucket: String, pgvectorDatabase: Option[String])
  *   case class Key(family: String, kind: String, parts: Seq[String])
  *   def keysOf(c: PipelineConfig, env: Env, withScratch: Boolean = false): Seq[Key]
  *   def overlaps(a: Key, b: Key): Boolean
  *   def hiddenWriterConflicts(candidate: PipelineConfig, stored: PipelineConfig, others: Seq[PipelineConfig],
  *                             visible: PipelineConfig => Boolean, env: Env): Seq[Key]
  *   def sharedOnDelete(config: PipelineConfig, others: Seq[PipelineConfig], env: Env): Seq[(Key, Seq[PipelineConfig])]
  *   def refusalMessage(datasetName: String): String
  *   def keptOnDeleteMessage(label: String, visibleNames: Option[Seq[String]]): String
  * }
  * }}}
  * Identity is asserted through `overlaps` (and `family` where the story
  * names it), not through the layout of `parts`.
  */
class SharedDatasetsSpec extends AnyFunSuite {
    import SharedDatasets.{Env, Key}

    private val env = Env(defaultBucket = "dev-data", pgvectorDatabase = Some("datris"))

    private def p(name: String, d: Destination, catalog: String = "Sales"): PipelineConfig =
        PipelineConfig(name = name, destination = d, catalog = catalog, createdByKeyLabel = "someone")

    private def pgT(name: String, db: String, schema: String, table: String): PipelineConfig =
        p(name, Destination(database = Database(dbName = db, schema = schema, table = table, usePostgres = true)))
    private def mongo(name: String, db: String, coll: String): PipelineConfig =
        p(name, Destination(database = Database(dbName = db, table = coll, useMongoDB = true)))
    private def snow(name: String, db: String, schema: String, table: String): PipelineConfig =
        p(name, Destination(database = Database(dbName = db, schema = schema, table = table, useSnowflake = true)))
    private def dbx(name: String, db: String, schema: String, table: String): PipelineConfig =
        p(name, Destination(database = Database(dbName = db, schema = schema, table = table, useDatabricks = true)))
    private def mssql(name: String, db: String, schema: String, table: String): PipelineConfig =
        p(name, Destination(database = Database(dbName = db, schema = schema, table = table, useSqlServer = true)))
    private def os(name: String, prefix: String, bucket: String = null): PipelineConfig =
        p(name, Destination(objectStore = ObjectStore(prefixKey = prefix, destinationBucketOverride = bucket)))
    private def pgv(name: String, table: String, schema: String): PipelineConfig =
        p(name, Destination(pgvector = PGVectorConfig(table, schema, ChunkingConfig(), null, null, null)))
    private def qd(name: String, coll: String): PipelineConfig =
        p(name, Destination(qdrant = QdrantConfig(coll, ChunkingConfig(), null, null, null)))
    private def scratch(name: String): PipelineConfig = p(name, Destination(scratch = ScratchConfig()))

    private def keys(c: PipelineConfig, e: Env = env, withScratch: Boolean = false): Seq[Key] =
        SharedDatasets.keysOf(c, e, withScratch)

    /** True when some key of `a` overlaps some key of `b`. */
    private def same(a: PipelineConfig, b: PipelineConfig, e: Env = env): Boolean = {
        val ka = keys(a, e)
        val kb = keys(b, e)
        assert(ka.nonEmpty, "no key for " + a.name)
        assert(kb.nonEmpty, "no key for " + b.name)
        ka.exists(x => kb.exists(y => SharedDatasets.overlaps(x, y)))
    }

    private def onlyKey(c: PipelineConfig, e: Env = env): Key = {
        val ks = keys(c, e)
        assert(ks.size == 1, ks)
        ks.head
    }

    test("postgres keys compare database, schema and table exactly and default a null or blank schema to public") {
        val base = pgT("a", "datris", "public", "orders")
        assert(onlyKey(base).family == "pgtable")
        assert(same(base, pgT("b", "datris", "public", "orders")))
        assert(same(base, pgT("b", "datris", null, "orders")))
        assert(same(base, pgT("b", "datris", "", "orders")))
        assert(same(base, pgT("b", "datris", "  ", "orders")))
        // exact: identifiers are double-quoted
        assert(!same(base, pgT("b", "datris", "public", "ORDERS")))
        assert(!same(base, pgT("b", "datris", "Public", "orders")))
        assert(!same(base, pgT("b", "Datris", "public", "orders")))
        assert(!same(base, pgT("b", "other", "public", "orders")))
        assert(!same(base, pgT("b", "datris", "staging", "orders")))
        assert(!same(base, pgT("b", "datris", "public", "orders2")))
        // keys are deterministic: equal configs give equal keys
        assert(keys(base) == keys(pgT("z", "datris", null, "orders")))
    }

    test("snowflake simple identifiers match across case and quoted-style names do not") {
        val base = snow("a", "ANALYTICS", "PUBLIC", "ORDERS")
        assert(onlyKey(base).family == "snowflake")
        assert(same(base, snow("b", "analytics", "public", "orders")))
        assert(same(base, snow("b", "Analytics", "Public", "Orders")))
        // non-simple identifiers are quoted and keep their case
        assert(!same(snow("a", "ANALYTICS", "PUBLIC", "My Orders"), snow("b", "ANALYTICS", "PUBLIC", "my orders")))
        assert(same(snow("a", "ANALYTICS", "PUBLIC", "My Orders"), snow("b", "analytics", "public", "My Orders")))
        assert(!same(snow("a", "ANALYTICS", "PUBLIC", "ord-ers"), snow("b", "ANALYTICS", "PUBLIC", "ORD-ERS")))
        // a different table is a different dataset
        assert(!same(base, snow("b", "ANALYTICS", "PUBLIC", "ORDERS2")))
        // the same names in another warehouse kind are not the same dataset
        assert(!same(base, pgT("b", "ANALYTICS", "PUBLIC", "ORDERS")))
    }

    test("databricks and sqlserver names match across case, and a blank sqlserver schema is dbo") {
        val d = dbx("a", "main", "sales", "orders")
        assert(onlyKey(d).family == "databricks")
        assert(same(d, dbx("b", "MAIN", "Sales", "ORDERS")))
        assert(!same(d, dbx("b", "main", "sales", "orders_v2")))

        val s = mssql("a", "Shop", "dbo", "Orders")
        assert(onlyKey(s).family == "sqlserver")
        assert(same(s, mssql("b", "shop", "DBO", "orders")))
        assert(same(s, mssql("b", "SHOP", null, "ORDERS")))
        assert(same(s, mssql("b", "shop", "", "orders")))
        assert(same(s, mssql("b", "shop", "  ", "orders")))
        assert(!same(s, mssql("b", "shop", "sales", "orders")))
        assert(!same(s, mssql("b", "other", "dbo", "orders")))

        // families never cross
        assert(!same(d, mssql("b", "main", "sales", "orders")))
    }

    test("an explicit default-bucket override and no override are the same object-store bucket") {
        assert(same(os("a", "hr"), os("b", "hr", bucket = "dev-data")))
        assert(same(os("a", "hr", bucket = "dev-data"), os("b", "hr")))
        assert(!same(os("a", "hr"), os("b", "hr", bucket = "other-bucket")))
        assert(same(os("a", "hr", bucket = "other-bucket"), os("b", "hr", bucket = "other-bucket")))
        // the default comes from Env, not from the running environment
        assert(same(os("a", "hr"), os("b", "hr", bucket = "qa-data"), env.copy(defaultBucket = "qa-data")))
        assert(!same(os("a", "hr"), os("b", "hr", bucket = "dev-data"), env.copy(defaultBucket = "qa-data")))
    }

    test("object-store prefixes match with or without slashes and overlap when one contains the other on a segment boundary, not on a shared name stem") {
        val hr = os("a", "hr")
        assert(same(hr, os("b", "hr/")))
        assert(same(hr, os("b", "/hr")))
        assert(same(hr, os("b", "/hr/")))
        assert(same(hr, os("b", " hr ")))
        assert(same(hr, os("b", "hr/2026")))
        assert(same(os("a", "hr/2026/q1"), os("b", "/hr/")))
        assert(!same(hr, os("b", "hr-archive")))
        assert(!same(hr, os("b", "hrx/2026")))
        assert(!same(os("a", "city"), os("b", "city-forecasts")))
        assert(!same(os("a", "hr/2026"), os("b", "hr/2027")))
        // keys are normalised: three spellings are one key
        assert(keys(os("a", "hr/")) == keys(os("b", "/hr")))
        assert(keys(os("a", "hr")) == keys(os("b", "/hr/")))
    }

    test("an empty object-store prefix overlaps every prefix in its bucket") {
        val root = os("a", "")
        assert(same(root, os("b", "hr")))
        assert(same(root, os("b", "deep/nested/prefix")))
        assert(same(os("a", "/"), os("b", "hr")))
        assert(same(os("a", "hr"), os("b", "/")))
        assert(!same(root, os("b", "hr", bucket = "other-bucket")))
    }

    test(
        "a pgvector table and a postgres table with the same schema and table are one object when the databases match or the pgvector database is unknown, and distinct when they differ"
    ) {
        val vec = pgv("v", "docs", "public")
        assert(onlyKey(vec).family == "pgtable")
        val table = pgT("t", "datris", "public", "docs")
        assert(same(vec, table))
        assert(same(table, vec))
        assert(same(pgv("v", "docs", null), table))
        assert(same(pgv("v", "docs", ""), table))
        // unknown pgvector database: matches any postgres database
        val unknown = env.copy(pgvectorDatabase = None)
        assert(same(vec, pgT("t", "anything", "public", "docs"), unknown))
        assert(same(pgT("t", "anything", "public", "docs"), vec, unknown))
        // databases differ
        val other = env.copy(pgvectorDatabase = Some("vectors"))
        assert(!same(vec, table, other))
        assert(!same(table, vec, other))
        // schema or table differ (exact case)
        assert(!same(vec, pgT("t", "datris", "other", "docs")))
        assert(!same(vec, pgT("t", "datris", "public", "DOCS")))
        assert(!same(pgv("v", "Docs", "public"), table))
    }

    test("a hidden scratch pipeline is hit by an object-store prefix covering its scratch folder; a candidate's own scratch destination never conflicts") {
        val hiddenScratch = scratch("tmp_fetch")
        val hidden: PipelineConfig => Boolean = c => c.name != "tmp_fetch" && c.name != "hidden_root"

        // the scratch folder is only a key on the hidden side
        assert(keys(hiddenScratch).isEmpty)
        assert(keys(hiddenScratch, withScratch = true).nonEmpty)

        for (prefix <- Seq("_scratch", "_scratch/", "/_scratch/tmp_fetch", "_scratch/tmp_fetch/part-0", ""))
            assert(
                SharedDatasets.hiddenWriterConflicts(os("probe", prefix), null, Seq(hiddenScratch), hidden, env).nonEmpty,
                prefix
            )
        // explicit default-bucket override is the same bucket
        assert(SharedDatasets.hiddenWriterConflicts(os("probe", "_scratch", "dev-data"), null, Seq(hiddenScratch), hidden, env).nonEmpty)
        // not covering it
        for (prefix <- Seq("_scratch/other", "_scratch/tmp_fetch_2", "scratch", "tmp_fetch"))
            assert(SharedDatasets.hiddenWriterConflicts(os("probe", prefix), null, Seq(hiddenScratch), hidden, env).isEmpty, prefix)
        assert(SharedDatasets.hiddenWriterConflicts(os("probe", "_scratch", "other-bucket"), null, Seq(hiddenScratch), hidden, env).isEmpty)

        // the candidate's own scratch destination is not a key, even under a hidden whole-bucket writer
        val hiddenRoot = os("hidden_root", "")
        assert(SharedDatasets.hiddenWriterConflicts(scratch("my_fetch"), null, Seq(hiddenRoot, hiddenScratch), hidden, env).isEmpty)
    }

    test("hiddenWriterConflicts is empty when every writer is visible, and when the stored config already writes the dataset") {
        val others = Seq(pgT("mkt_p", "datris", "public", "mkt_tbl"), os("mkt_os", "mkt"))
        val candidate = pgT("bob_p", "datris", "public", "mkt_tbl")
        val allVisible: PipelineConfig => Boolean = _ => true
        val noneVisible: PipelineConfig => Boolean = _ => false

        assert(SharedDatasets.hiddenWriterConflicts(candidate, null, others, allVisible, env).isEmpty)
        assert(SharedDatasets.hiddenWriterConflicts(os("bob_os", "mkt/2026"), null, others, allVisible, env).isEmpty)

        // grandfathered: the stored config already writes it (same dataset, other spelling)
        val stored = pgT("bob_p", "datris", null, "mkt_tbl")
        assert(SharedDatasets.hiddenWriterConflicts(candidate, stored, others :+ stored, noneVisible, env).isEmpty)
        val storedOs = os("bob_os", "/mkt/")
        assert(SharedDatasets.hiddenWriterConflicts(os("bob_os", "mkt"), storedOs, others :+ storedOs, noneVisible, env).isEmpty)

        // a destination with no shared-dataset key never conflicts
        assert(SharedDatasets.hiddenWriterConflicts(qd("bob_q", "mkt_tbl"), null, others, noneVisible, env).isEmpty)
        assert(SharedDatasets.hiddenWriterConflicts(p("bob_none", Destination()), null, others, noneVisible, env).isEmpty)
        assert(SharedDatasets.hiddenWriterConflicts(p("bob_null", null), null, others, noneVisible, env).isEmpty)
    }

    test("hiddenWriterConflicts lists a new or changed dataset that a hidden pipeline writes, ignoring the candidate's own name") {
        val hiddenPg = pgT("mkt_p", "datris", "public", "mkt_tbl")
        val hiddenOs = os("mkt_os", "mkt")
        val visibleOs = os("sales_os", "sales")
        val visible: PipelineConfig => Boolean = c => c.catalog == "Sales"
        def hide(c: PipelineConfig) = c.copy(catalog = "Marketing")
        val hOthers = Seq(hide(hiddenPg), hide(hiddenOs), visibleOs)

        // new
        val candidate = pgT("bob_p", "datris", "public", "mkt_tbl")
        val c1 = SharedDatasets.hiddenWriterConflicts(candidate, null, hOthers, visible, env)
        assert(c1.nonEmpty)
        assert(c1.forall(k => keys(candidate).contains(k)), c1)
        assert(SharedDatasets.hiddenWriterConflicts(os("bob_os", "mkt/sub"), null, hOthers, visible, env).nonEmpty)
        // visible writer: no conflict
        assert(SharedDatasets.hiddenWriterConflicts(os("bob_os2", "sales/sub"), null, hOthers, visible, env).isEmpty)
        // one visible and one hidden writer of the same dataset: conflict
        val mixed = Seq(hide(hiddenPg), pgT("sales_p", "datris", "public", "mkt_tbl"))
        assert(SharedDatasets.hiddenWriterConflicts(candidate, null, mixed, visible, env).nonEmpty)

        // changed: the stored config wrote another table
        val stored = pgT("bob_p", "datris", "public", "bob_tbl")
        assert(SharedDatasets.hiddenWriterConflicts(candidate, stored, hOthers :+ stored, visible, env).nonEmpty)

        // a config with the candidate's own name is never "another pipeline", even if not visible
        val selfCopy = hide(pgT("bob_p", "datris", "public", "mkt_tbl"))
        assert(SharedDatasets.hiddenWriterConflicts(candidate, null, Seq(selfCopy), visible, env).isEmpty)

        // only the conflicting candidate keys are listed
        val two = p(
            "bob_two",
            Destination(
                database = Database(dbName = "datris", schema = "public", table = "free_tbl", usePostgres = true),
                objectStore = ObjectStore(prefixKey = "mkt")
            )
        )
        val c2 = SharedDatasets.hiddenWriterConflicts(two, null, hOthers, visible, env)
        assert(c2.size == 1, c2)
        assert(c2.head.family != "pgtable", c2)
        assert(keys(two).contains(c2.head), c2)
    }

    test("sharedOnDelete lists structured and cross-kind sharers and leaves a pgvector pair to the vector rule") {
        def names(r: Seq[(Key, Seq[PipelineConfig])]): Set[String] = r.flatMap(_._2.map(_.name)).toSet

        val a = pgT("a", "datris", "public", "orders")
        val others = Seq(a, pgT("b", "datris", null, "orders"), pgT("c", "datris", "public", "ORDERS"), pgT("d", "other", "public", "orders"))
        val r = SharedDatasets.sharedOnDelete(a, others, env)
        assert(r.size == 1, r)
        assert(names(r) == Set("b"))
        assert(r.head._1.family == "pgtable")

        // the config's own name is not a sharer; an unshared table lists nothing
        assert(SharedDatasets.sharedOnDelete(a, Seq(a), env).isEmpty)
        assert(SharedDatasets.sharedOnDelete(pgT("z", "datris", "public", "lonely"), others, env).isEmpty)

        // mongodb: exact database and collection. A null database is no
        // database (plans/stories/mongo-database-name-delete-vs-load.md moved
        // this pin from "null is datris"): it shares nothing and is no sharer.
        val m = mongo("m1", "datris", "events")
        assert(names(SharedDatasets.sharedOnDelete(m, Seq(m, mongo("m2", "datris", "events"), mongo("m3", "datris", "Events")), env)) == Set("m2"))
        val nul = mongo("m0", null, "events")
        assert(SharedDatasets.sharedOnDelete(nul, Seq(nul, mongo("m2", "datris", "events")), env).isEmpty)
        assert(SharedDatasets.sharedOnDelete(m, Seq(m, nul), env).isEmpty)
        // snowflake / databricks / sqlserver with their own folding
        assert(names(SharedDatasets.sharedOnDelete(snow("s1", "DB", "PUBLIC", "T"), Seq(snow("s2", "db", "public", "t")), env)) == Set("s2"))
        assert(names(SharedDatasets.sharedOnDelete(dbx("d1", "main", "s", "t"), Seq(dbx("d2", "MAIN", "S", "T")), env)) == Set("d2"))
        assert(names(SharedDatasets.sharedOnDelete(mssql("q1", "shop", null, "t"), Seq(mssql("q2", "SHOP", "dbo", "T")), env)) == Set("q2"))

        // cross-kind, both directions
        val vec = pgv("vec", "orders", "public")
        assert(names(SharedDatasets.sharedOnDelete(a, Seq(a, vec), env)) == Set("vec"))
        assert(names(SharedDatasets.sharedOnDelete(vec, Seq(vec, a), env)) == Set("a"))

        // a pgvector pair is the vector rule's (VectorContainers.sharedOnDelete)
        assert(SharedDatasets.sharedOnDelete(vec, Seq(vec, pgv("vec2", "orders", null)), env).isEmpty)
        // vector stores have no shared-dataset key
        assert(keys(qd("q", "orders")).isEmpty)
        assert(SharedDatasets.sharedOnDelete(qd("q", "orders"), Seq(qd("q2", "orders")), env).isEmpty)
        // object stores, kafka and activemq are not guarded here
        assert(SharedDatasets.sharedOnDelete(os("o1", "hr"), Seq(os("o2", "hr")), env).isEmpty)
        val k1 = p("k1", Destination(kafka = Kafka("topic_x", null, null)))
        assert(SharedDatasets.sharedOnDelete(k1, Seq(p("k2", Destination(kafka = Kafka("topic_x", null, null)))), env).isEmpty)
        // a null config lists nothing
        assert(SharedDatasets.sharedOnDelete(null, others, env).isEmpty)
    }

    // ------------------------------------------------------------------------
    // Story: pgvector: two table names that PostgreSQL cuts to the same 63
    // bytes are treated as one table (review follow-up). A Postgres
    // destination table and a pgvector table compare each name as PostgreSQL
    // keeps it (the first 63 UTF-8 bytes), so a stored over-long pgvector
    // table that PostgreSQL cuts to a Postgres destination table is shared.

    test("a stored long pgvector table cut to a Postgres destination table is shared on delete both ways and is a hidden-writer conflict") {
        def names(r: Seq[(Key, Seq[PipelineConfig])]): Set[String] = r.flatMap(_._2.map(_.name)).toSet
        val t63 = "t" * 63
        val vec = pgv("cut_vec", t63 + "_one", "public")
        val tbl = pgT("cut_tbl", "datris", "public", t63)

        // the reviewer's pair: shared both ways
        assert(same(vec, tbl) && same(tbl, vec))
        assert(names(SharedDatasets.sharedOnDelete(vec, Seq(tbl), env)) == Set("cut_tbl"))
        assert(names(SharedDatasets.sharedOnDelete(tbl, Seq(vec), env)) == Set("cut_vec"))
        // and a hidden writer of the same table
        assert(SharedDatasets.hiddenWriterConflicts(tbl, null, Seq(vec), _ => false, env).nonEmpty)
        assert(SharedDatasets.hiddenWriterConflicts(vec, null, Seq(tbl), _ => false, env).nonEmpty)
        // a long schema is cut the same way
        val longSchema = pgv("cut_vec_s", "docs", "s" * 63 + "_x")
        assert(same(longSchema, pgT("cut_tbl_s", "datris", "s" * 63, "docs")))
        // a two-byte letter straddling byte 63 is dropped whole
        assert(same(pgv("cut_vec_e", "t" * 62 + "\u00e9", "public"), pgT("cut_tbl_e", "datris", "public", "t" * 62)))

        // differing within 63 bytes: not shared, no conflict
        val other = pgT("cut_tbl_2", "datris", "public", "t" * 62 + "u")
        assert(!same(vec, other))
        assert(SharedDatasets.sharedOnDelete(vec, Seq(other), env).isEmpty)
        assert(SharedDatasets.sharedOnDelete(other, Seq(vec), env).isEmpty)
        assert(SharedDatasets.hiddenWriterConflicts(other, null, Seq(vec), _ => false, env).isEmpty)
        // another database still never matches a known pgvector database
        assert(!same(vec, pgT("cut_tbl_db", "otherdb", "public", t63)))

        // names of 63 bytes or fewer behave as before
        assert(same(pgv("v", "docs", "public"), pgT("t", "datris", "public", "docs")))
        assert(!same(pgv("v", "docs", "public"), pgT("t", "datris", "public", "docs2")))
        assert(!same(pgT("a", "datris", "public", "Docs"), pgT("b", "datris", "public", "docs")))
        assert(same(pgT("a", "datris", "public", t63), pgT("b", "datris", null, t63)))

        // keys and labels keep the configured names
        assert(onlyKey(vec).parts.last == t63 + "_one")
        assert(SharedDatasets.label(onlyKey(vec)) == "pgvector table public." + t63 + "_one")
    }

    // ------------------------------------------------------------------------
    // Story: Neo4j graph destination: delete, shared labels, restricted saves
    // (plans/stories/neo4j-destination-lifecycle.md), Acceptance bullet 2.

    private def graph(name: String, label: String, database: String = null, secret: String = "graphdb", catalog: String = "Sales"): PipelineConfig =
        p(name, Destination(graph = GraphConfig(secret, database, label, keyFields = null, relationships = null, ownerId = "owner-of-" + name)), catalog)

    test("a graph destination is exactly one neo4j key: the database, empty for the server's default, and the label") {
        assert(keys(graph("g", "Order")) == Seq(Key("neo4j", "neo4j", Seq("", "Order"))))
        for (blank <- Seq("", "  ")) assert(keys(graph("g", "Order", blank)) == keys(graph("g", "Order")), "database '" + blank + "'")
        assert(keys(graph("g", "Order", "sales")) == Seq(Key("neo4j", "neo4j", Seq("sales", "Order"))))
        val besideATable = pgT("both", "datris", "public", "orders")
        val both = besideATable.copy(destination = besideATable.destination.copy(graph = graph("g", "Order").destination.graph))
        assert(keys(both).toSet == (keys(besideATable) ++ keys(graph("g", "Order"))).toSet && keys(both).size == 2, keys(both))
        assert(SharedDatasets.label(onlyKey(graph("g", "Order", "sales"))) == "neo4j nodes of this pipeline in label `Order`")
    }

    test("graph labels are compared exactly; the secret and the owner are not part of the key; a hidden writer of the label is a conflict") {
        val order = graph("a", "Order")
        assert(same(order, graph("b", "Order")))
        assert(same(order, graph("b", "Order", secret = "graphdb_other")), "over-matching is the safe direction")
        assert(!same(order, graph("b", "order")), "Cypher labels are case-sensitive")
        assert(!same(order, graph("b", "Order", "sales")), "a blank and a named database may be different databases")
        assert(!same(order, pgT("b", "", "", "Order")))

        val hidden = graph("mkt_g", "Order", catalog = "Marketing")
        val visible: PipelineConfig => Boolean = _.catalog == "Sales"
        assert(SharedDatasets.hiddenWriterConflicts(graph("bob_g", "Order"), null, Seq(hidden), visible, env) == keys(order))
        assert(SharedDatasets.hiddenWriterConflicts(graph("bob_g", "order"), null, Seq(hidden), visible, env).isEmpty)
        assert(SharedDatasets.hiddenWriterConflicts(graph("bob_g", "Order"), null, Seq(order), visible, env).isEmpty)
    }

    test("neo4j is not a structured family: ownership is per node, so a delete never keeps a shared label") {
        assert(!SharedDatasets.StructuredFamilies.contains("neo4j"))
        val a = graph("a", "Order")
        val b = graph("b", "Order")
        assert(same(a, b), "fixture: both write the label")
        assert(SharedDatasets.sharedOnDelete(a, Seq(a, b), env).isEmpty)
    }

    test("a postgres and a sql server destination yield the keys they yielded before the graph family") {
        assert(keys(pgT("a", "datris", null, "Orders")) == Seq(Key("pgtable", "postgres", Seq("datris", "public", "Orders"))))
        assert(keys(mssql("a", "Shop", null, "Orders")) == Seq(Key("sqlserver", "sqlserver", Seq("shop", "dbo", "orders"))))
    }

    test("a graph database is compared trimmed and without case, as Neo4j does; the label keeps its case") {
        val lower = Seq(Key("neo4j", "neo4j", Seq("sales", "Order")))
        for (database <- Seq("sales", "Sales", "SALES", " Sales ")) assert(keys(graph("g", "Order", database)) == lower, "'" + database + "'")
        assert(!same(graph("a", "Order", "Sales"), graph("b", "ORDER", "sales")))

        // The hidden-writer rule cannot be slipped past with another spelling.
        val hidden = graph("mkt_g", "Order", "sales", catalog = "Marketing")
        assert(SharedDatasets.hiddenWriterConflicts(graph("bob_g", "Order", "Sales"), null, Seq(hidden), _.catalog == "Sales", env) == lower)
    }

    test("a hidden writer of a graph label conflicts whatever the two databases are called; everywhere else different databases stay apart") {
        val visible: PipelineConfig => Boolean = _.catalog == "Sales"
        def conflicts(candidate: String, hidden: String, label: String = "Order", stored: PipelineConfig = null): Boolean =
            SharedDatasets
                .hiddenWriterConflicts(graph("bob_g", label, candidate), stored, Seq(graph("mkt_g", "Order", hidden, catalog = "Marketing")), visible, env)
                .nonEmpty
        for ((c, h) <- Seq(("neo4j", null), (null, "neo4j"), (" ", "sales"), ("Sales", "sales"), (null, null), ("main", "neo4j"), ("neo4j", "main")))
            assert(conflicts(c, h), (c, h))
        for ((c, h) <- Seq(("neo4j", null), ("main", "neo4j"), ("neo4j", "neo4j"))) assert(!conflicts(c, h, label = "order"), (c, h))
        // Naming the database of a pipeline already there is a change, so it is checked; an unchanged one is not.
        assert(conflicts("neo4j", null, stored = graph("bob_g", "Order")))
        assert(!conflicts(null, null, stored = graph("bob_g", "Order")))

        assert(!same(graph("a", "Order"), graph("b", "Order", "neo4j")), "overlaps itself is unchanged")
        assert(!same(graph("a", "Order", "main"), graph("b", "Order", "neo4j")))
        assert(SharedDatasets.sharedOnDelete(graph("a", "Order"), Seq(graph("b", "Order", "neo4j")), env).isEmpty)
    }

    test("a relationship's target label counts for the hidden-writer rule only, and only while the relationship, its database and its secret are unchanged") {
        val rel = ai.datris.model.GraphRelationship("PLACED_BY", "customer_id", "Customer", "customer_id", null)
        def linked(name: String, label: String, rels: Seq[ai.datris.model.GraphRelationship], database: String = null, secret: String = "graphdb") = {
            val c = graph(name, label, database, secret)
            c.copy(destination = Destination(graph = c.destination.graph.copy(relationships = rels.asJava)))
        }
        def fresh(candidate: PipelineConfig, stored: PipelineConfig): Seq[String] = SharedDatasets.freshWrites(candidate, stored, env).map(_.parts.last)
        val order = linked("a", "Order", Seq(rel, null))
        assert(fresh(order, null) == Seq("Order", "Customer"))
        assert(fresh(order, graph("a", "Order")) == Seq("Customer"))
        assert(fresh(linked("a", "Order", Seq(rel.copy(sourceField = "Customer_ID", direction = "out"))), order).isEmpty, "the same relationship")
        for (changed <- Seq(rel.copy(targetKeyField = "email"), rel.copy(direction = "in"), rel.copy(`type` = "BILLED_TO"), rel.copy(sourceField = "payer")))
            assert(fresh(linked("a", "Order", Seq(rel, changed)), order) == Seq("Customer"), changed)
        assert(fresh(linked("a", "Order", Seq(rel), database = "sales"), order) == Seq("Order", "Customer"))
        assert(fresh(linked("a", "Order", Seq(rel), secret = "other"), order) == Seq("Order", "Customer"))
        assert(fresh(graph("a", "Customer"), order) == Seq("Customer"), "loading a label is more than linking to it")

        // Everywhere else a target label is not a dataset of the pipeline.
        val customers = graph("b", "Customer")
        assert(keys(order) == keys(graph("a", "Order")) && !same(order, customers))
        assert(SharedDatasets.sharedOnDelete(order, Seq(customers), env).isEmpty)
        assert(DestinationTargets.targetsOf(order, env) == DestinationTargets.targetsOf(graph("a", "Order"), env))
        // The secret stays out of the other families' rule.
        def sf(secret: String) =
            p("s", Destination(database = Database(dbName = "d", schema = "s", table = "t", useSnowflake = true, credentialsSecret = secret)))
        assert(SharedDatasets.freshWrites(sf("one"), sf("two"), env).isEmpty)
    }
}
