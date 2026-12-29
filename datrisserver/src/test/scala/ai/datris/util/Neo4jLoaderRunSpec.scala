package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.{doAnswer, mock, when}
import org.mockito.invocation.InvocationOnMock
import org.neo4j.driver.exceptions.ClientException
import org.neo4j.driver.{Record, Result, Session, TransactionCallback, TransactionContext, Value, Values}
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Files, Path}
import scala.collection.JavaConverters._
import scala.collection.mutable.ListBuffer

/** Story: Neo4j graph destination, write path (plans/stories/neo4j-destination.md),
  * Step 6: what [[Neo4jLoader]] sends, in which order and in which
  * transaction, against a recording session. No server. */
class Neo4jLoaderRunSpec extends AnyFunSuite {

    private val root: Path = Files.createTempDirectory("neo4j-loader-run-spec")
    private val Owner = "0b7e4c1e-5b0f-4b52-9a44-0d4b8f7f2c11"

    private class RecordingStatus extends StatusUtil {
        val infos = ListBuffer[String]()
        val warns = ListBuffer[String]()
        override def overrideProcessName(processName: String): Unit = ()
        override def info(state: String, description: String): Unit = infos += description
        override def warn(state: String, description: String): Unit = warns += description
        override def error(state: String, description: String): Unit = ()
    }

    /** (transaction number, 0 for an auto-commit statement; text; parameters). */
    private class RecordingSession(refuse: String => Boolean = _ => false, truncated: List[Long] = List(0L)) {
        val sent = ListBuffer[(Int, String, Map[String, AnyRef])]()
        private var tx = 0
        private var deletes = truncated

        private def result(text: String): Result = {
            val r = mock(classOf[Result])
            if (text.contains("DETACH DELETE")) {
                val rec = mock(classOf[Record])
                when(rec.get("deleted")).thenReturn(Values.value(deletes.head))
                deletes = deletes.tail
                when(r.single()).thenReturn(rec)
            }
            r
        }
        private val context: TransactionContext = {
            val c = mock(classOf[TransactionContext])
            when(c.run(any[String](), any[java.util.Map[String, AnyRef]]())).thenAnswer((i: InvocationOnMock) => {
                val text = i.getArgument[String](0)
                val params = i.getArgument[java.util.Map[String, AnyRef]](1)
                // The driver converts the parameters: a type it cannot send throws here.
                Values.value(params: Any): Value
                sent += ((tx, text, params.asScala.toMap))
                result(text)
            })
            c
        }
        val session: Session = {
            val s = mock(classOf[Session])
            when(s.run(any[String]())).thenAnswer((i: InvocationOnMock) => {
                val text = i.getArgument[String](0)
                sent += ((0, text, Map.empty[String, AnyRef]))
                if (refuse(text)) throw new ClientException("Neo.ClientError.Schema.ConstraintCreationFailed", "refused by the server")
                result(text)
            })
            when(s.executeWrite[AnyRef](any[TransactionCallback[AnyRef]]())).thenAnswer((i: InvocationOnMock) => {
                tx += 1
                i.getArgument[TransactionCallback[AnyRef]](0).execute(context)
            })
            doAnswer((i: InvocationOnMock) => {
                tx += 1
                i.getArgument[java.util.function.Consumer[TransactionContext]](0).accept(context)
                null
            }).when(s).executeWriteWithoutResult(any[java.util.function.Consumer[TransactionContext]]())
            s
        }
        def data: List[(Int, String, Map[String, AnyRef])] = sent.toList.filter(_._1 > 0)
        def rows(i: Int): List[Map[String, Map[String, AnyRef]]] =
            data(i)._3("rows").asInstanceOf[java.util.List[java.util.Map[String, java.util.Map[String, AnyRef]]]].asScala.toList
                .map(_.asScala.toMap.map { case (k, v) => k -> v.asScala.toMap })
    }

    private val columns = List(SchemaField("order_id", "int"), SchemaField("customer_id", "int"), SchemaField("amount", "double"))
    private val placedBy = GraphRelationship("PLACED_BY", "customer_id", "Customer", "customer_id", "out")

    private def graph(keys: Seq[String] = Seq("order_id"), rels: Seq[GraphRelationship] = Seq(placedBy), truncate: Boolean = false, owner: String = Owner) =
        GraphConfig("graphdb", null, "Order", keys.asJava, truncate, rels.asJava, owner)

    private def loader(g: GraphConfig, rows: List[String], status: StatusUtil, header: List[String] = columns.map(_.name)): Neo4jLoader = {
        val schema = SchemaProperties("db", columns.asJava)
        val env = testEnv
        TenantContext.set(env)
        try {
            val token = "graph-run-" + System.nanoTime()
            val fields = header.map(h => columns.find(_.name == h).getOrElse(SchemaField(h, "string")))
            val data = StagingArea.withToken(token)(Data(6L, header, fields, rows, null))
            val config = PipelineConfig(
                name = "graph_orders",
                source = Source(schemaProperties = schema, fileAttributes = FileAttributes(csvAttributes = CsvAttributes())),
                destination = Destination(schemaProperties = schema, graph = g)
            )
            new Neo4jLoader(JobContext(
                token,
                PipelineMetadata("graph_orders", "f.csv", null, token, bulkUpload = false),
                data,
                config,
                null,
                INITIALIZED,
                null,
                status,
                env
            ))
        } finally TenantContext.clear()
    }

    private def testEnv: DatrisEnvironment = DatrisEnvironment(
        initialized = true,
        environment = "test",
        fileNotifierQueue = null,
        ttlFileNotifierQueueMessages = 0,
        pipelineTopic = null,
        pipelineTableName = null,
        archivedMetadataTableName = null,
        pipelineStatusTableName = null,
        fileNotifierMessageTableName = null,
        dataPullTableName = null,
        useApiKeys = false,
        apiKeysSecretName = null,
        postgresSecretName = null,
        mongoDbSecretName = null,
        kafkaProducerSecretName = null,
        kafkaConsumerConfig = null,
        mongoDbConfig = null,
        minIOConfig = null,
        activeMQConfig = null,
        aiConfig = null,
        aiEnabled = false,
        embeddingSecretName = null,
        qdrantSecretName = null,
        weaviateSecretName = null,
        milvusSecretName = null,
        chromaSecretName = null,
        pgvectorSecretName = null,
        tempDir = root.toString
    )

    private def run(g: GraphConfig, rows: List[String], server: RecordingSession, status: RecordingStatus = new RecordingStatus): RecordingStatus = {
        val l = loader(g, rows, status)
        l.load(server.session, Neo4jLoader.plan(g, l.loadedFields()))
        status
    }

    private val threeRows = List("1,10,5.5", "2,10,7.25", "3,,1.0")

    test("a load creates constraints and the stamp index, then writes nodes and relationships in one transaction") {
        val server = new RecordingSession
        val g = graph()
        val status = run(g, threeRows, server)
        assert(server.sent.toList.map(s => (s._1, s._2)) ==
            GraphCypher.constraints(g).toList.map(0 -> _) ++
            List(0 -> GraphCypher.stampIndex(g), 1 -> GraphCypher.upsert(g), 1 -> GraphCypher.relationship(g, 0)))
        assert(server.data.head._3("owner") == Owner && server.data.head._3("ownerName") == "graph_orders")
        assert(status.warns.isEmpty, status.warns)
        assert(status.infos.contains("Nodes written: 3"), status.infos)
        assert(status.infos.contains("Relationships merged: 2 PLACED_BY to Customer"), status.infos)
    }

    test("a refused constraint or index is a warning naming the statement; the rows still load") {
        val server = new RecordingSession(refuse = _ => true)
        val g = graph()
        val status = run(g, threeRows, server)
        val schema = GraphCypher.constraints(g) :+ GraphCypher.stampIndex(g)
        assert(status.warns.size == schema.size)
        schema.zip(status.warns).foreach { case (s, w) => assert(w.contains(s) && w.contains("refused by the server"), w) }
        assert(server.data.map(_._2) == List(GraphCypher.upsert(g), GraphCypher.relationship(g, 0)))
    }

    test("truncate repeats until nothing is left, by owner, then a keyed load merges") {
        val server = new RecordingSession(truncated = List(10000L, 42L, 0L))
        val g = graph(truncate = true)
        val status = run(g, threeRows, server)
        assert(server.data.map(_._2) == List.fill(3)(GraphCypher.truncate(g)) ++ List(GraphCypher.upsert(g), GraphCypher.relationship(g, 0)))
        assert(server.data.take(3).forall(_._3 == Map("owner" -> Owner)))
        assert(server.data.map(_._1) == List(1, 2, 3, 4, 4), "each delete is its own transaction")
        assert(status.infos.contains("Nodes deleted: 10042"), status.infos)
    }

    test("without truncateBeforeWrite nothing is deleted; without key fields every row is created") {
        val server = new RecordingSession
        val g = graph(keys = Nil, rels = Nil)
        run(g, threeRows, server)
        assert(server.data.map(_._2) == List(GraphCypher.append(g)))
        assert(server.rows(0).map(_("props")("order_id")) == List(1L, 2L, 3L))
    }

    test("an empty cell is sent as null, so an update removes the property") {
        val server = new RecordingSession
        run(graph(), threeRows, server)
        val third = server.rows(0)(2)
        assert(third("props").contains("customer_id") && third("props")("customer_id") == null, third)
        assert(third("rels")("r0") == null)
    }

    test("batches are separate transactions of BatchSize rows; a relationship no row of a batch has is not sent") {
        val server = new RecordingSession
        val g = graph()
        run(g, (1 to 2001).toList.map(i => s"$i,${if (i <= 1000) "7" else ""},1.5"), server)
        assert(server.data.map(d => (d._1, d._2)) ==
            List(1 -> GraphCypher.upsert(g), 1 -> GraphCypher.relationship(g, 0), 2 -> GraphCypher.upsert(g), 3 -> GraphCypher.upsert(g)))
        assert(Seq(0, 2, 3).map(server.rows(_).size) == Seq(1000, 1000, 1))
    }

    test("a bad value fails with its row number; the batches before it stay written") {
        val server = new RecordingSession
        val e = intercept[DatrisException](run(graph(), (1 to 1000).toList.map(i => s"$i,7,1.5") :+ "oops,7,1.5", server))
        assert(e.getMessage.contains("Row 1001") && e.getMessage.contains("order_id"), e.getMessage)
        assert(server.data.map(_._1).distinct == List(1))
    }

    test("the plan refuses a missing key column, a missing owner and a bad name before anything is sent") {
        val noKey = intercept[DatrisException](Neo4jLoader.plan(graph(), columns.tail))
        assert(noKey.getMessage.contains("order_id"), noKey.getMessage)
        intercept[DatrisException](Neo4jLoader.plan(graph(owner = null), columns))
        intercept[DatrisException](Neo4jLoader.plan(graph(rels = Seq(placedBy.copy(targetLabel = "a`b"))), columns))
    }

    test("a relationship source column the rows no longer have is a warning") {
        val status = new RecordingStatus
        val server = new RecordingSession
        val g = graph()
        val l = loader(g, List("1,5.5"), status, header = List("order_id", "amount"))
        l.load(server.session, Neo4jLoader.plan(g, l.loadedFields()))
        assert(status.warns.exists(_.contains("customer_id")), status.warns)
        assert(server.data.map(_._2) == List(GraphCypher.upsert(g)))
    }

    test("timestamps: a date alone, an offset and a fraction; a timestamp in a date column") {
        def cell(t: String, v: String): AnyRef = {
            val row = Neo4jLoader.rowParams(graph(Nil, Nil), Seq(SchemaField("c", t)), Seq(v), 1L)
            row.get("props").asInstanceOf[java.util.Map[String, AnyRef]].get("c")
        }
        val wall = java.time.LocalDateTime.of(2026, 12, 29, 10, 15, 30)
        for (v <- Seq("2026-12-29T10:15:30Z", "2026-12-29 10:15:30+02:00", "2026-12-29T10:15:30+0200", "2026-12-29 10:15:30+00"))
            assert(cell("timestamp", v) == wall, v)
        assert(cell("timestamp", "2026-12-29 10:15:30.123") == wall.withNano(123000000))
        assert(cell("timestamp", "2026-12-29") == wall.toLocalDate.atStartOfDay)
        assert(cell("date", "2026-12-29 10:15:30") == wall.toLocalDate)
        for ((t, v) <- Seq("timestamp" -> "2026-12-2910:15:30", "double" -> "NaN", "double" -> "1d", "double" -> "1e999", "int" -> "5.0"))
            withClue(t + " " + v)(intercept[DatrisException](cell(t, v)))
    }
}
