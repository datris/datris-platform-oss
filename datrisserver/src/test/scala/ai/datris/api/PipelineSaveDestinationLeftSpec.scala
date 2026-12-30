package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.testsupport.{GlobalStateFixture, InMemoryPlatformStore}
import ai.datris.util.{CatalogArchive, EntityVersionIO, PipelineConfigIO, PipelineScripts, PlatformCollectionFixtures, SharedDatasets}
import com.google.gson.{Gson, JsonObject, JsonParser}
import jakarta.servlet.http.HttpServletRequest
import org.mockito.Mockito.{mock, when}
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.web.multipart.MultipartFile

import scala.collection.JavaConverters._

/** Story: Pipeline save: changing a destination says that the earlier table,
  * collection or prefix stays behind
  * (plans/stories/pipeline-destination-change-leaves-old-data.md), Acceptance.
  *
  * Seams (pure, no I/O):
  * {{{
  * object SharedDatasets {
  *   def leftOnSaveMessage(label: String): String
  * }
  * object PipelineAPIController {
  *   def destinationsLeft(candidate: PipelineConfig, stored: PipelineConfig,
  *                        others: Seq[PipelineConfig], env: SharedDatasets.Env): Seq[String]
  * }
  * }}}
  * `destinationsLeft` gives one line per destination the stored config names
  * that the candidate no longer names (same destination = as the identity
  * helpers resolve it: `SharedDatasets.keysOf` / `overlaps` and
  * `VectorContainers.keysOf`), unless another pipeline (a config in `others`
  * with another name; `others` holds the stored config too, as
  * `PipelineConfigIO.readAll` does) still names it. A pgvector table is in
  * both key spaces and is one destination: one line. `savePipelineCore`
  * appends the lines to `warnings` after the Unity Catalog hints and the
  * partition note; a failed read of the other configs reaches it as `Nil`
  * (`othersForSave`), so the line is given. */
class PipelineSaveDestinationLeftSpec extends AnyFunSuite {
    import SharedDatasets.Env

    private val env = Env(defaultBucket = "dev-data", pgvectorDatabase = Some("datris"))

    private def left(candidate: PipelineConfig, stored: PipelineConfig, others: Seq[PipelineConfig] = Nil, e: Env = env): Seq[String] =
        PipelineAPIController.destinationsLeft(candidate, stored, others, e)

    private def line(label: String): String =
        "This pipeline no longer writes to " + label +
            ". The data already there is kept and will not be removed when this pipeline is deleted; remove it yourself if it is no longer needed."

    private def p(d: Destination, name: String = "orders"): PipelineConfig =
        PipelineConfig(name = name, destination = d, catalog = "sales", createdByKeyLabel = "someone")

    private def pgDb(db: String = "datris", schema: String = "public", table: String = "orders_old"): Database =
        Database(dbName = db, schema = schema, table = table, usePostgres = true)
    private def pg(db: String = "datris", schema: String = "public", table: String = "orders_old", name: String = "orders"): PipelineConfig =
        p(Destination(database = pgDb(db, schema, table)), name)
    private def snowflake(db: String = "ANALYTICS", schema: String = "PUBLIC", table: String = "ORDERS"): PipelineConfig =
        p(Destination(database = Database(dbName = db, schema = schema, table = table, useSnowflake = true, credentialsSecret = "sf_creds_secret")))
    private def databricks(db: String = "main", schema: String = "sales", table: String = "orders"): PipelineConfig =
        p(Destination(database = Database(dbName = db, schema = schema, table = table, useDatabricks = true, credentialsSecret = "dbx_creds_secret")))
    private def sqlserver(db: String = "Sales", schema: String = "dbo", table: String = "Orders"): PipelineConfig =
        p(Destination(database = Database(dbName = db, schema = schema, table = table, useSqlServer = true, credentialsSecret = "mssql_creds_secret")))
    private def mongo(db: String = "datris", coll: String = "orders_old", name: String = "orders"): PipelineConfig =
        p(Destination(database = Database(dbName = db, table = coll, useMongoDB = true)), name)
    private def osStore(prefix: String = "orders_lake", bucket: String = null, partitionBy: Seq[String] = null): ObjectStore =
        ObjectStore(
            prefixKey = prefix,
            destinationBucketOverride = bucket,
            partitionBy = if (partitionBy == null) null else new java.util.ArrayList[String](partitionBy.asJava),
            endpoint = "https://minio-host.internal.example:9000",
            credentialsSecret = "s3_creds_secret"
        )
    private def os(prefix: String = "orders_lake", bucket: String = null, name: String = "orders"): PipelineConfig =
        p(Destination(objectStore = osStore(prefix, bucket)), name)
    private def kafka(topic: String = "orders_old", name: String = "orders"): PipelineConfig =
        p(Destination(kafka = Kafka(topic = topic, keyField = "id", overrideBootstrapServers = "kafka-broker.internal.example:9092")), name)
    private def activemq(queue: String = "orders_old"): PipelineConfig =
        p(Destination(activeMQ = ActiveMQ(queue)))
    private def rest(url: String): PipelineConfig =
        p(Destination(restEndpoint = RestEndpoint(endpoint = url)))
    private def qdrant(c: String, name: String = "orders"): PipelineConfig =
        p(Destination(qdrant = QdrantConfig(c, null, null, "embed_secret_x", "qdrant_secret_x")), name)
    private def weaviate(c: String): PipelineConfig =
        p(Destination(weaviate = WeaviateConfig(c, null, null, "embed_secret_x", "weaviate_secret_x")))
    private def milvus(c: String): PipelineConfig =
        p(Destination(milvus = MilvusConfig(c, null, null, "embed_secret_x", "milvus_secret_x")))
    private def chroma(c: String): PipelineConfig =
        p(Destination(chroma = ChromaConfig(c, null, null, "embed_secret_x", "chroma_secret_x")))
    private def pgvector(table: String, schema: String = null): PipelineConfig =
        p(Destination(pgvector = PGVectorConfig(table, schema, null, null, "embed_secret_x", "pgvector_secret_x")))

    // ------------------------------------------------------------ bullet 1 ---

    test("a changed postgres table yields one line naming the earlier table; the same table yields none") {
        assert(SharedDatasets.leftOnSaveMessage("postgres table datris.public.orders_old") == line("postgres table datris.public.orders_old"))
        assert(left(pg(table = "orders_new"), pg(table = "orders_old")) == Seq(line("postgres table datris.public.orders_old")))

        // The same table: unchanged, and every way of writing it the identity helpers resolve to it.
        assert(left(pg(), pg()) == Nil, "unchanged destination")
        assert(left(pg(schema = null), pg(schema = "public")) == Nil, "a blank schema is public")
        assert(left(pg(schema = "public"), pg(schema = " ")) == Nil, "a blank schema is public")
        // Unrelated fields changed: no line.
        val stored = pg()
        val edited = stored.copy(
            catalog = "finance",
            tags = new java.util.ArrayList[String](Seq("t1").asJava),
            destination = stored.destination.copy(database =
                stored.destination.database.copy(truncateBeforeWrite = true, keyFields = new java.util.ArrayList[String](Seq("id").asJava))
            )
        )
        assert(left(edited, stored) == Nil, "unrelated fields")
        // Two names PostgreSQL cuts to one table are one table.
        val base = "t" * 63
        assert(left(pg(table = base + "_new"), pg(table = base + "_old")) == Nil, "names PostgreSQL keeps as the same 63 bytes")
    }

    // ------------------------------------------------------------ bullet 2 ---

    test("a changed schema, a changed database, and a switch from postgres to snowflake each yield one line") {
        assert(left(pg(schema = "sales"), pg()) == Seq(line("postgres table datris.public.orders_old")), "schema")
        assert(left(pg(db = "analytics"), pg()) == Seq(line("postgres table datris.public.orders_old")), "database")
        assert(left(snowflake(), pg()) == Seq(line("postgres table datris.public.orders_old")), "postgres -> snowflake")

        // The other engines: a changed table yields one line with that engine's label.
        assert(left(snowflake(table = "ORDERS_V2"), snowflake()) == Seq(line("snowflake table ANALYTICS.PUBLIC.ORDERS")))
        assert(left(databricks(table = "orders_v2"), databricks()) == Seq(line("databricks table main.sales.orders")))
        assert(left(sqlserver(table = "Orders2"), sqlserver()) == Seq(line("sqlserver table sales.dbo.orders")))
        assert(left(pg(), sqlserver()) == Seq(line("sqlserver table sales.dbo.orders")), "sqlserver -> postgres")

        // Letter case the engine folds is the same table: no line.
        assert(left(snowflake("analytics", "public", "orders"), snowflake()) == Nil, "snowflake folds simple names to upper case")
        assert(left(databricks("MAIN", "Sales", "ORDERS"), databricks()) == Nil, "databricks folds to lower case")
        assert(left(sqlserver("SALES", "DBO", "orders"), sqlserver()) == Nil, "sqlserver compares case-insensitively")
        assert(left(sqlserver(schema = null), sqlserver(schema = "dbo")) == Nil, "sqlserver blank schema is dbo")
    }

    // ------------------------------------------------------------ bullet 3 ---

    test("a changed object-store prefix, mongodb collection, kafka topic and vector collection each yield one line with that kind's label") {
        // Object store: prefix and bucket.
        assert(left(os("orders_lake_v2"), os()) == Seq(line("object-store prefix dev-data.orders_lake")), "prefix")
        assert(left(os(bucket = "archive"), os()) == Seq(line("object-store prefix dev-data.orders_lake")), "bucket")
        assert(left(os(), os(bucket = "archive")) == Seq(line("object-store prefix archive.orders_lake")), "bucket override dropped")
        assert(left(os("/orders_lake/"), os("orders_lake")) == Nil, "the same prefix written with slashes")
        assert(left(os(bucket = "dev-data"), os()) == Nil, "the default bucket named explicitly")

        // MongoDB collection.
        assert(left(mongo(coll = "orders_new"), mongo()) == Seq(line("mongodb collection datris.orders_old")))
        // plans/stories/mongo-database-name-delete-vs-load.md moved this pin: a
        // null dbName is no database (no shared key; the save gives a blank
        // name mongodb.database first), no longer the literal "datris". So a
        // candidate with none has left the stored collection, and a stored
        // config with none has nothing to leave.
        assert(left(mongo(db = null), mongo(db = "datris")) == Seq(line("mongodb collection datris.orders_old")), "a null dbName is no database")
        assert(left(mongo(db = "datris"), mongo(db = null)) == Nil, "a stored null dbName names no collection")

        // Kafka topic, ActiveMQ queue.
        assert(left(kafka("orders_new"), kafka()) == Seq(line("kafka topic orders_old")))
        assert(left(activemq("orders_new"), activemq()) == Seq(line("activemq queue orders_old")))

        // The four other vector stores.
        assert(left(qdrant("docs_new"), qdrant("docs_old")) == Seq(line("qdrant collection docs_old")))
        assert(left(milvus("docs_new"), milvus("docs_old")) == Seq(line("milvus collection docs_old")))
        assert(left(chroma("docs_new"), chroma("docs_old")) == Seq(line("chroma collection docs_old")))
        assert(left(weaviate("DocsNew"), weaviate("DocsOld")) == Seq(line("weaviate class DocsOld")), "the class as the stored config wrote it")
        assert(left(weaviate("docsold"), weaviate("DocsOld")) == Nil, "weaviate class names compare case-insensitively")
        assert(left(weaviate("docs_old"), qdrant("docs_old")) == Seq(line("qdrant collection docs_old")), "another store is another container")

        // pgvector is in both key spaces: one destination, one line.
        assert(left(pgvector("docs_new"), pgvector("docs_old")) == Seq(line("pgvector table public.docs_old")))
        assert(left(pgvector("docs_old", "rag"), pgvector("docs_old")) == Seq(line("pgvector table public.docs_old")), "pgvector schema")
        assert(left(pgvector("docs_old", "public"), pgvector("docs_old", null)) == Nil, "a blank pgvector schema is public")
        val base = "v" * 63
        assert(left(pgvector(base + "_b"), pgvector(base + "_a")) == Nil, "pgvector names PostgreSQL keeps as one table")

        // A REST endpoint destination has no identity key (it keeps no data here): no line.
        assert(left(rest("https://hooks.example.com/b"), rest("https://hooks.example.com/a")) == Nil)
    }

    // ------------------------------------------------------------ bullet 4 ---

    test("a pipeline with two destinations that changes one yields one line; changing both yields two, in destination order") {
        def both(table: String, prefix: String) = p(Destination(database = pgDb(table = table), objectStore = osStore(prefix)))
        val stored = both("orders_old", "orders_lake")
        assert(left(both("orders_old", "orders_lake_v2"), stored) == Seq(line("object-store prefix dev-data.orders_lake")))
        assert(left(both("orders_new", "orders_lake"), stored) == Seq(line("postgres table datris.public.orders_old")))
        assert(
            left(both("orders_new", "orders_lake_v2"), stored) ==
                Seq(line("postgres table datris.public.orders_old"), line("object-store prefix dev-data.orders_lake")),
            "database destination first, then the object store"
        )
        // A destination dropped from the config is left too.
        assert(left(pg(), stored) == Seq(line("object-store prefix dev-data.orders_lake")))
        // A destination added leaves nothing behind.
        assert(left(stored, pg()) == Nil, "added object store")
        assert(left(p(Destination(database = pgDb(), kafka = Kafka("orders_old", "id", null))), pg()) == Nil, "added kafka topic")
        // A structured table plus a vector container, both changed.
        val vStored = p(Destination(database = pgDb(), qdrant = QdrantConfig("docs_old", null, null, "e", "q")))
        val vCand = p(Destination(database = pgDb(table = "orders_new"), qdrant = QdrantConfig("docs_new", null, null, "e", "q")))
        assert(left(vCand, vStored) == Seq(line("postgres table datris.public.orders_old"), line("qdrant collection docs_old")))
    }

    // ------------------------------------------------------------ bullet 5 ---

    test("an earlier destination another pipeline still writes yields no line; when the other configs could not be read the line is given") {
        val stored = pg()
        val candidate = pg(table = "orders_new")
        // readAll returns the stored config of this name too: it is not "another pipeline".
        assert(left(candidate, stored, Seq(stored)) == Seq(line("postgres table datris.public.orders_old")), "the stored config itself")
        assert(left(candidate, stored, Seq(null, stored, null)) == Seq(line("postgres table datris.public.orders_old")), "nulls are skipped")
        // Another pipeline writes the old table: nothing is left behind.
        assert(left(candidate, stored, Seq(stored, pg(name = "orders_copy"))) == Nil)
        assert(left(os("orders_lake_v2"), os(), Seq(os(name = "lake_writer"))) == Nil, "object-store prefix")
        assert(left(kafka("orders_new"), kafka(), Seq(kafka(name = "topic_writer"))) == Nil, "kafka topic")
        assert(left(mongo(coll = "orders_new"), mongo(), Seq(mongo(name = "mongo_writer"))) == Nil, "mongodb collection")
        assert(left(qdrant("docs_new"), qdrant("docs_old"), Seq(qdrant("docs_old", name = "vec_writer"))) == Nil, "vector collection")
        // Another pipeline writing something else does not hide the line.
        assert(left(candidate, stored, Seq(pg(table = "unrelated", name = "orders_copy"))) == Seq(line("postgres table datris.public.orders_old")))

        // A failed read of the other configs reaches the helper as Nil (othersForSave fails open
        // for a save that adds no vector container): the line is given.
        val others = PipelineAPIController.othersForSave(candidate, stored, () => throw new RuntimeException("mongo unreachable"))
        assert(others == Right(Nil), s"$others")
        assert(left(candidate, stored, others.right.get) == Seq(line("postgres table datris.public.orders_old")))
    }

    // ------------------------------------------------------------ bullet 6 ---

    test("a create (no stored config) yields none") {
        assert(left(pg(), null) == Nil)
        assert(left(qdrant("docs"), null) == Nil)
        assert(left(pg(), p(null)) == Nil, "a stored config with no destination")
    }

    // ------------------------------------------------------------ bullet 7 ---

    test("no line contains the words error or exception, another pipeline's name, a host or a secret name") {
        val pairs: Seq[(PipelineConfig, PipelineConfig)] = Seq(
            pg(table = "orders_new") -> pg(),
            snowflake(table = "X2") -> snowflake(),
            databricks(table = "x2") -> databricks(),
            sqlserver(table = "x2") -> sqlserver(),
            mongo(coll = "x2") -> mongo(),
            os("x2") -> os(),
            kafka("x2") -> kafka(),
            activemq("x2") -> activemq(),
            qdrant("x2") -> qdrant("x1"),
            weaviate("X2") -> weaviate("X1"),
            milvus("x2") -> milvus("x1"),
            chroma("x2") -> chroma("x1"),
            pgvector("x2") -> pgvector("x1")
        )
        val others = Seq(pg(table = "elsewhere", name = "neighbour_pipeline_zeta"), qdrant("elsewhere", name = "vector_neighbour_omega"))
        val lines = pairs.flatMap { case (c, s) => left(c, s, others) }
        assert(lines.size == pairs.size, s"one line per pair: $lines")
        val forbidden = Seq(
            "neighbour_pipeline_zeta",
            "vector_neighbour_omega",
            "kafka-broker.internal.example",
            "minio-host.internal.example",
            "sf_creds_secret",
            "dbx_creds_secret",
            "mssql_creds_secret",
            "s3_creds_secret",
            "embed_secret_x",
            "qdrant_secret_x",
            "weaviate_secret_x",
            "milvus_secret_x",
            "chroma_secret_x",
            "pgvector_secret_x"
        )
        lines.foreach { l =>
            val low = l.toLowerCase
            assert(!low.contains("error"), l)
            assert(!low.contains("exception"), l)
            forbidden.foreach(f => assert(!l.contains(f), s"'$f' in: $l"))
        }
        // The fixed text is clean; a name the user chose is shown as written.
        val userNamed = left(pg(table = "orders_new"), pg(table = "error_log_exception"))
        assert(userNamed == Seq(line("postgres table datris.public.error_log_exception")), s"$userNamed")
        val fixed = userNamed.head.replace("postgres table datris.public.error_log_exception", "").toLowerCase
        assert(!fixed.contains("error") && !fixed.contains("exception"), fixed)
    }

    // ------------------------------------------------------------ bullet 8 ---

    test("saveResponseBody places the lines in warnings beside Unity Catalog hints and script warnings") {
        val stored = p(Destination(objectStore = osStore("orders_lake", partitionBy = Seq("region"))))
        val moved = p(Destination(objectStore = osStore("orders_lake_v2", partitionBy = Seq("year"))))
        // A save that moves the prefix and also edits partitionBy: the left line for the old prefix, no partition line.
        val partition = PipelineAPIController.partitionChangeNote(stored, moved)
        assert(partition.isEmpty, s"$partition")
        val leftLines = left(moved, stored)
        assert(leftLines == Seq(line("object-store prefix dev-data.orders_lake")))
        // A partitionBy edit in place: the partition line and no left line.
        val inPlace = p(Destination(objectStore = osStore("orders_lake", partitionBy = Seq("year"))))
        assert(PipelineAPIController.partitionChangeNote(stored, inPlace).isDefined)
        assert(left(inPlace, stored) == Nil)

        val ucHint = "Unity Catalog hint"
        val scriptWarning = "Repository file kept: it was edited in the repository."
        val outcomes = List(PipelineScripts.Outcome("transformation", PipelineScripts.Ready, warning = scriptWarning))
        val body = PipelineAPIController.saveResponseBody(List(ucHint) ++ partition.toList ++ leftLines, outcomes)
        val json = JsonParser.parseString(body.toString).getAsJsonObject
        val warnings = json.getAsJsonArray("warnings").asScala.map(_.getAsString).toList
        assert(warnings == List(ucHint, line("object-store prefix dev-data.orders_lake"), scriptWarning), s"$warnings")

        // A save that changes no destination answers as before: nothing added.
        val unchanged = PipelineAPIController.saveResponseBody(left(pg(), pg()).toList, Nil)
        assert(unchanged.toString == """{"warnings":[],"codegenScripts":[]}""", unchanged.toString)
    }

    // =====================================================================
    // Story: Neo4j graph destination, write path
    // (plans/stories/neo4j-destination.md), Acceptance bullet 5: who decides
    // `destination.graph.ownerId`. Driven through the real endpoints
    // (POST /pipeline, rename, version restore, catalog restore) over an
    // in-memory config store; what is asserted is the stored document. API keys
    // are off. Configs are parsed with Gson, which drops the unknown `graph` key
    // today, so these fail on "the stored config has no graph block".
    // =====================================================================

    private val gson = new Gson
    private val Forged = "11111111-2222-3333-4444-555555555555"

    private def withStore[A](body: => A): A =
        GlobalStateFixture.around {
            GlobalStateFixture.installEnv(
                PlatformCollectionFixtures.named(ScopeDenialFixtures.auditEnv().copy(useApiKeys = false, useAuditLog = false))
            )
            InMemoryPlatformStore.installed(new InMemoryPlatformStore)(body)
        }

    private def plainRequest(): HttpServletRequest = {
        val r = mock(classOf[HttpServletRequest])
        when(r.getMethod).thenReturn("POST")
        when(r.getRequestURI).thenReturn("/api/v1/pipeline")
        when(r.getRemoteAddr).thenReturn("127.0.0.1")
        r
    }

    private def graphPipeline(name: String, ownerId: String = null, label: String = "Order"): PipelineConfig = {
        val graph = new JsonObject
        graph.addProperty("credentialsSecret", "graphdb")
        graph.addProperty("label", label)
        graph.add("keyFields", JsonParser.parseString("""["order_id"]"""))
        if (ownerId != null) graph.addProperty("ownerId", ownerId)
        gson.fromJson(
            s"""{"name":"$name",
               |"source":{"schemaProperties":{"fields":[{"name":"order_id","type":"int"},{"name":"amount","type":"double"}]},
               |"fileAttributes":{"csvAttributes":{"delimiter":",","header":true,"encoding":"UTF-8"}}},
               |"destination":{"graph":$graph}}""".stripMargin,
            classOf[PipelineConfig]
        )
    }

    private def post(config: PipelineConfig): Unit = {
        val r = new PipelineAPIController().putPipeline(null, null, config, plainRequest())
        assert(r.getStatusCode.value == 200, s"${r.getStatusCode} ${r.getBody}")
    }

    private def pipelineTable: String = DatrisEnvironment.current.pipelineTableName

    private def ownerIn(c: PipelineConfig): String = {
        assert(c != null, "no such pipeline")
        val graph = Option(gson.toJsonTree(c.destination).getAsJsonObject.getAsJsonObject("graph")).getOrElse(fail("the config has no graph block"))
        if (graph.has("ownerId")) graph.get("ownerId").getAsString else null
    }

    private def storedOwner(name: String): String = ownerIn(PipelineConfigIO.read(pipelineTable, name))

    private def assertGenerated(owner: String): Unit = {
        assert(owner != null && owner.nonEmpty, "no ownerId was generated")
        assert(java.util.UUID.fromString(owner).toString == owner.toLowerCase, owner)
        assert(owner != Forged, "the caller's ownerId was taken")
    }

    test("graph ownerId: a first save generates a UUID, a different one per pipeline, and ignores one in the body") {
        withStore {
            post(graphPipeline("orders_a"))
            // Other labels: one label has one authoritative writer (LineageService.authorityProblem).
            post(graphPipeline("orders_b", ownerId = Forged, label = "OrderB"))
            post(graphPipeline("orders_c", ownerId = storedOwner("orders_a"), label = "OrderC"))
            val owners = Seq("orders_a", "orders_b", "orders_c").map(storedOwner)
            owners.foreach(assertGenerated)
            assert(owners.distinct.size == 3, "a body naming another pipeline's ownerId must not get it: " + owners)
        }
    }

    test("graph ownerId: a later save keeps the stored one, whether the body omits it or sends another") {
        withStore {
            post(graphPipeline("orders_a"))
            val owner = storedOwner("orders_a")
            assertGenerated(owner)
            for (sent <- Seq(null, Forged, "", owner)) {
                post(graphPipeline("orders_a", ownerId = sent))
                assert(storedOwner("orders_a") == owner, "body ownerId: " + sent)
            }
            post(graphPipeline("orders_a", ownerId = Forged, label = "SalesOrder"))
            assert(storedOwner("orders_a") == owner, "an edit of the graph block keeps the id")
        }
    }

    test("graph ownerId: a rename keeps it, and a new pipeline under the freed name gets its own") {
        withStore {
            post(graphPipeline("orders_a"))
            val owner = storedOwner("orders_a")
            assertGenerated(owner)
            val r = new PipelineAPIController().renamePipeline(null, "orders_a", """{"newName":"orders_renamed"}""", plainRequest())
            assert(r.getStatusCode.value == 200, s"${r.getStatusCode} ${r.getBody}")
            assert(storedOwner("orders_renamed") == owner)
            post(graphPipeline("orders_a", label = "OtherOrder"))
            assertGenerated(storedOwner("orders_a"))
            assert(storedOwner("orders_a") != owner, "the freed name must not inherit the renamed pipeline's nodes")
        }
    }

    test("graph ownerId: a version restore keeps the live one, not the snapshot's") {
        val candidate =
            EntityVersionAPIController.pipelineRestoreCandidate("orders_a", graphPipeline("orders_a", Forged, "OldLabel"), graphPipeline("orders_a", "live-id"))
        assert(ownerIn(candidate) == "live-id")
        assert(gson.toJson(candidate.destination).contains("OldLabel"), "the rest of the block is the snapshot's")
        withStore {
            post(graphPipeline("orders_a", label = "OldLabel"))
            val owner = storedOwner("orders_a")
            assertGenerated(owner)
            post(graphPipeline("orders_a", label = "NewLabel"))
            // A version 1 snapshot that carries another id (written on another install, or edited in the store).
            val versions = DatrisEnvironment.current.pipelineVersionTableName
            def versionOne() = EntityVersionIO.get(versions, "orders_a", 1).map(v => v.copy(config = v.config.replace(owner, Forged)))
            assert(versionOne().exists(_.config.contains(Forged)), "fixture: the snapshot carries the other id")
            val r = new EntityVersionAPIController()
                .restorePipelineVersionWith("orders_a", 1, plainRequest(), () => PipelineConfigIO.read(pipelineTable, "orders_a"), () => versionOne())
            assert(r.getStatusCode.value == 200, s"${r.getStatusCode} ${r.getBody}")
            assert(gson.toJson(PipelineConfigIO.read(pipelineTable, "orders_a")).contains("OldLabel"), "version 1 was restored")
            assert(storedOwner("orders_a") == owner)
        }
    }

    /** `POST /catalog/{catalog}/restore` of an archive holding `config`. */
    private def restoreCatalog(catalog: String, config: PipelineConfig, mode: String = "new"): Unit = {
        val manifest = CatalogArchive.Manifest(
            formatVersion = CatalogArchive.FormatVersion,
            catalog = "Sales",
            exportedAt = "2026-12-29 10:00:00",
            datrisVersion = "1.71.0",
            taps = Nil,
            pipelines = Seq(config.name),
            requiredSecrets = Nil,
            warnings = Nil
        )
        // Not stripped: an archive may carry an ownerId whatever an export leaves out.
        val zip = CatalogArchive.pack(CatalogArchive.archiveEntries(manifest, Nil, Seq(config)))
        val file = mock(classOf[MultipartFile])
        when(file.isEmpty).thenReturn(false)
        when(file.getBytes).thenReturn(zip)
        val r = new CatalogAPIController()
            .restoreCatalog(null, catalog, file, mode, if (mode == "overwrite") catalog else null, true, false, plainRequest())
        val restored = JsonParser.parseString(r.getBody).getAsJsonObject.getAsJsonObject("restored")
        assert(
            restored != null && restored.getAsJsonArray("pipelines").asScala.map(_.getAsString).toList == List(config.name),
            s"${r.getStatusCode} ${r.getBody}"
        )
    }

    test("graph ownerId: a catalog restore with no live pipeline mints a new one even when the archive carries a value") {
        withStore {
            restoreCatalog("Imported", graphPipeline("orders_a", ownerId = Forged))
            assertGenerated(storedOwner("orders_a"))
        }
        // Two installs restoring the same archive never share ownership.
        val owners = Seq.fill(2)(withStore { restoreCatalog("Imported", graphPipeline("orders_a", ownerId = Forged)); storedOwner("orders_a") })
        assert(owners.distinct.size == 2, owners)
    }

    test("graph ownerId: a catalog restore over a live pipeline keeps the live one") {
        withStore {
            post(graphPipeline("orders_a").copy(catalog = "Sales"))
            val owner = storedOwner("orders_a")
            assertGenerated(owner)
            restoreCatalog("Sales", graphPipeline("orders_a", ownerId = Forged, label = "OldLabel").copy(catalog = "Sales"), mode = "overwrite")
            assert(gson.toJson(PipelineConfigIO.read(pipelineTable, "orders_a")).contains("OldLabel"), "the archived config was written")
            assert(storedOwner("orders_a") == owner)
        }
    }

    test("a graph pipeline given another database, label or secret says when its earlier nodes stay, and never promises that they do") {
        def g(database: String, name: String = "orders", label: String = "Order", secret: String = "graphdb") =
            p(Destination(graph = ai.datris.model.GraphConfig(secret, database, label, keyFields = null, relationships = null)), name)
        val moved = Seq(
            "This pipeline's neo4j label, database or credentials secret changed. A delete or truncate removes only the nodes this pipeline wrote in the " +
                "label, database and server it points at when it runs. The nodes it wrote in label `Order` under the earlier setting stay, unless the new " +
                "setting reaches the same place; in that case they are still this pipeline's nodes and will be removed with it."
        )
        for (candidate <- Seq(g("neo4j"), g(null, label = "Archive"), g(null, secret = "other"))) assert(left(candidate, g(null)) == moved)
        assert(left(g(null), g("neo4j")) == moved)
        assert(left(g("neo4j"), g(null), Seq(g("neo4j", "other"))) == moved, "a writer of the named database does not hide it")
        for (word <- Seq("will not be removed", "is kept", "nodes of this pipeline in label", "error", "exception"))
            assert(!moved.head.toLowerCase.contains(word))
        assert(left(g("Sales"), g("sales")) == Nil && left(g(null, secret = " graphdb "), g(null)) == Nil)
        // Without a graph destination the nodes do stay.
        assert(left(pg(), g(null)) == Seq(line("neo4j label `Order`")))
    }

    test("a changed relationship of a graph pipeline leaves nothing behind to name") {
        def g(targets: String*) = {
            val rels = targets.map(t => ai.datris.model.GraphRelationship("PLACED_BY", "customer_id", t, "customer_id")).asJava
            p(Destination(graph = ai.datris.model.GraphConfig("graphdb", null, "Order", keyFields = null, relationships = rels)))
        }
        assert(left(g("Client"), g("Customer")) == Nil && left(g(), g("Customer")) == Nil)
    }
}
