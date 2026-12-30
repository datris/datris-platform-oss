package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.{doAnswer, mock, when}
import org.mockito.invocation.InvocationOnMock
import org.neo4j.driver.exceptions.{ClientException, DatabaseException, Neo4jException, TransientException}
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
    private class RecordingSession(
        refuse: String => Boolean = _ => false,
        truncated: List[Long] = List(0L),
        // A schema statement's refusal, by its text and how often it was sent; None is accepted.
        answer: (String, Int) => Option[Neo4jException] = (_, _) => None
    ) {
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
                answer(text, sent.count(_._2 == text)).foreach(e => throw e)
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
            (GraphCypher.constraints(g) ++ GraphCypher.linkIndexes(g)).toList.map(0 -> _) ++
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
        val schema = GraphCypher.constraints(g) ++ GraphCypher.linkIndexes(g) :+ GraphCypher.stampIndex(g)
        assert(status.warns.size == schema.size)
        schema.zip(status.warns).foreach { case (s, w) => assert(w.contains(s) && w.contains("refused by the server"), w) }
        assert(server.data.map(_._2) == List(GraphCypher.upsert(g), GraphCypher.relationship(g, 0)))
    }

    // The codes are Neo4j 5.26.35's. The texts are too, some shortened; where a spec depends on a text, it is the server's in full.
    private def refusal(code: String, message: String) = new ClientException("Neo.ClientError.Schema." + code, message)
    private val Constraint = GraphCypher.constraints(graph()).head
    private val LinkToOrder = GraphCypher.ownLinkIndex(graph()).get
    private def isIndex(text: String) = text.startsWith("CREATE INDEX")

    test("an index or constraint that is already there is no warning: the owner's constraint, another index, or one a second load makes meanwhile") {
        for (
            e <- Seq(
                refusal(
                    "ConstraintAlreadyExists",
                    "There is a uniqueness constraint on (:Customer {customer_id}), so an index is already created that matches this."
                ),
                refusal("IndexAlreadyExists", "There already exists an index (:Customer {customer_id})."),
                refusal("EquivalentSchemaRuleAlreadyExists", "An equivalent index already exists")
            )
        ) {
            val server = new RecordingSession(answer = (text, _) => Some(e).filter(_ => isIndex(text)))
            assert(run(graph(), threeRows, server).warns.isEmpty, e)
            assert(!server.sent.exists(_._2 == LinkToOrder.drop) && server.data.size == 2)
        }
        val twin = new RecordingSession(answer = (text, _) => Some(refusal("EquivalentSchemaRuleAlreadyExists", "exists")).filter(_ => text == Constraint))
        assert(run(graph(), threeRows, twin).warns.isEmpty && !twin.sent.exists(_._2 == LinkToOrder.drop))
        // Anything else is.
        val clash = new RecordingSession(answer = (text, _) => Some(refusal("IndexWithNameAlreadyExists", "called that")).filter(_ => isIndex(text)))
        assert(run(graph(), threeRows, clash).warns.size == 2)
    }

    private val InTheWay =
        refusal("IndexAlreadyExists", "There already exists an index (:Order {order_id}). A constraint cannot be created until the index has been dropped.")

    /** What the server answers a constraint over duplicate keys: two lines, and a cause that says nothing. */
    private def duplicates(value: String = "10"): Neo4jException =
        new DatabaseException(
            "50N42",
            "error: general processing exception - unexpected error. Unexpected error has occurred. See debug log for details.",
            "Neo.DatabaseError.Schema.ConstraintCreationFailed",
            "Unable to create Constraint( name='constraint_fe80b2d2', type='UNIQUENESS', schema=(:Order {order_id}) ):\n" +
                "Both Node(38) and Node(41) have the label `Order` and property `order_id` = " + value +
                ". Note that only the first found violation is shown.",
            java.util.Collections.emptyMap[String, Value](),
            new Neo4jException("50N42: Unexpected error has occurred. See debug log for details.")
        )
    private val Deadlock =
        new TransientException("Neo.TransientError.Transaction.DeadlockDetected", "ForsetiClient[transactionId=7] can't acquire ExclusiveLock")

    private def schemaOf(server: RecordingSession): List[String] = server.sent.toList.filter(_._1 == 0).map(_._2)

    test("the owner's constraint replaces the index of a link to its key, and only when an index is in the way") {
        val server = new RecordingSession(answer = (text, n) => Some(InTheWay).filter(_ => text == Constraint && n == 1))
        val g = graph()
        val status = run(g, threeRows, server)
        assert(status.warns.isEmpty, status.warns)
        assert(schemaOf(server) == List(Constraint, LinkToOrder.drop, Constraint) ++ GraphCypher.linkIndexes(g) ++ List(GraphCypher.stampIndex(g)))
        assert(server.data.map(_._2) == List(GraphCypher.upsert(g), GraphCypher.relationship(g, 0)), "no schema statement in a transaction with others")
    }

    test("a constraint still refused after that puts the index back and is one warning with the last reason; with a composite key nothing is dropped") {
        val server = new RecordingSession(answer = (text, n) => if (text != Constraint) None else Some(if (n == 1) InTheWay else duplicates()))
        val g = graph()
        val status = run(g, threeRows, server)
        assert(status.warns.size == 1 && status.warns.head.contains(Constraint) && status.warns.head.contains("Both Node(38) and Node(41)"), status.warns)
        assert(schemaOf(server).take(4) == List(Constraint, LinkToOrder.drop, Constraint, LinkToOrder.create))
        assert(server.data.map(_._2) == List(GraphCypher.upsert(g), GraphCypher.relationship(g, 0)))

        val composite = new RecordingSession(answer = (text, _) => Some(InTheWay).filter(_ => text.startsWith("CREATE CONSTRAINT")))
        assert(run(graph(keys = Seq("order_id", "customer_id"), rels = Nil), List("1,10,5.5"), composite).warns.size == 1)
        assert(!composite.sent.exists(_._2.startsWith("DROP")), composite.sent)
    }

    test("the warning for duplicate keys has the statement, the server's own reason and where to read what to do; a long key value is cut") {
        val server = new RecordingSession(answer = (text, _) => Some(duplicates()).filter(_ => text == Constraint))
        val hint = " To find and merge nodes with the same key, see \"Two loads creating the same target\" in the Neo4j destination docs."
        assert(run(graph(), threeRows, server).warns.toList == List(
            "Could not create a constraint or index, the load continues: CREATE CONSTRAINT IF NOT EXISTS FOR (n:`Order`) REQUIRE n.`order_id` IS UNIQUE: " +
                "Unable to create Constraint( name='constraint_fe80b2d2', type='UNIQUENESS', schema=(:Order {order_id}) ): " +
                "Both Node(38) and Node(41) have the label `Order` and property `order_id` = 10. Note that only the first found violation is shown." + hint
        ))
        val long = Neo4jLoader.schemaRefusal(duplicates("x" * 5000))
        assert(long.length == 1000 + hint.length && long.endsWith("x…" + hint), long)
    }

    test("a refusal for missing rights does not repeat the server's text, which quotes the secret's user name; other reasons get no advice on duplicates") {
        val forbidden = new ClientException(
            "Neo.ClientError.Security.Forbidden",
            "Schema operation 'create_constraint' on database 'neo4j' is not allowed for user 'loader' with roles [PUBLIC, reader]."
        )
        val server = new RecordingSession(answer = (text, _) => Some(forbidden).filter(_ => text == Constraint))
        assert(run(graph(), threeRows, server).warns.toList ==
            List("Could not create a constraint or index, the load continues: " + Constraint + ": the secret's 'user' does not have the right to do this"))
        for (code <- Seq("CredentialsExpired", "AuthorizationExpired", "TokenExpired", "Unauthorized")) {
            val text = Neo4jLoader.schemaRefusal(new ClientException("Neo.ClientError.Security." + code, "Refused for user 'loader'."))
            assert(text == "the server refused the login or authorization. Check the secret's 'user' and 'password' on Configuration → Secrets → Platform.")
        }
        assert(Neo4jLoader.schemaRefusal(InTheWay) == InTheWay.getMessage)
        assert(Neo4jLoader.schemaRefusal(new IllegalStateException("closed")) == "closed")
    }

    test("a key value quoted in a warning loses its line breaks and control characters, and is cut between characters") {
        val Start = "Unable to create Constraint( name='constraint_fe80b2d2', type='UNIQUENESS', schema=(:Order {order_id}) ): " +
            "Both Node(38) and Node(41) have the label `Order` and property `order_id` = "
        val text = Neo4jLoader.schemaRefusal(duplicates("'line1\nline2\r\nx\u001b[31mred\ttab\u009b\u0000'"))
        assert(text.startsWith(Start + "'line1 line2 x [31mred tab  '. Note that"), text)
        assert(!text.exists(Character.isISOControl), text)
        // The same for a failure the server did not send.
        assert(Neo4jLoader.schemaRefusal(new IllegalStateException("a\u001b[31mb", new RuntimeException("c\td"))) == "a [31mb caused by: c d")
        // The pair's first half would be the last character kept, then its second half.
        val pair = "\ud83d\ude00"
        val split = Neo4jLoader.schemaRefusal(duplicates("x" * (998 - Start.length) + pair + "y" * 50))
        assert(split.startsWith(Start) && split.contains("xx… To find") && !split.exists(Character.isSurrogate), split)
        val whole = Neo4jLoader.schemaRefusal(duplicates("x" * (997 - Start.length) + pair + "y" * 50))
        assert(whole.contains("x" + pair + "… To find"), whole)
    }

    test("an interrupt during the pause before a schema statement is sent again fails the load and keeps the interrupt; it is no warning") {
        def interrupted(when: Int): RecordingSession = {
            val server = new RecordingSession(answer =
                (text, n) =>
                    if (text != Constraint) None
                    else if (n < when) Some(InTheWay)
                    else { Thread.currentThread().interrupt(); Some(Deadlock) }
            )
            val status = new RecordingStatus
            val e =
                try intercept[InterruptedException](run(graph(), threeRows, server, status))
                finally assert(Thread.interrupted(), "the interrupt is kept")
            assert(e.getMessage == "The load was interrupted while creating a constraint or index")
            assert(status.warns.isEmpty && server.data.isEmpty, status.warns)
            server
        }
        assert(schemaOf(interrupted(when = 1)) == List(Constraint))
        assert(schemaOf(interrupted(when = 2)) == List(Constraint, LinkToOrder.drop, Constraint, LinkToOrder.create), "the index is put back")
    }

    test("a schema statement that fails with a transient error is sent again, twice at most; a batch of rows is not") {
        val passing = new RecordingSession(answer = (text, n) => Some(Deadlock).filter(_ => n <= 2 && (text == Constraint || isIndex(text))))
        val g = graph()
        assert(run(g, threeRows, passing).warns.isEmpty)
        assert(schemaOf(passing) == (GraphCypher.constraints(g) ++ GraphCypher.linkIndexes(g) :+ GraphCypher.stampIndex(g)).toList.flatMap(List.fill(3)(_)))

        val lasting = new RecordingSession(answer = (text, _) => Some(Deadlock).filter(_ => text == Constraint))
        val warns = run(g, threeRows, lasting).warns
        assert(warns.size == 1 && warns.head.contains(Constraint) && warns.head.contains("ExclusiveLock"), warns)
        assert(schemaOf(lasting).count(_ == Constraint) == 3 && lasting.data.size == 2, "the rows still load")

        val refused = new RecordingSession(answer = (text, _) => Some(duplicates()).filter(_ => text == Constraint))
        run(g, threeRows, refused)
        assert(schemaOf(refused).count(_ == Constraint) == 1, "only a transient failure is tried again")
    }

    test("the drop, the constraint after it and the index put back are each sent again after a transient error") {
        val server = new RecordingSession(answer =
            (text, n) =>
                text match {
                    case Constraint => Some(if (n == 1) InTheWay else if (n == 2) Deadlock else duplicates())
                    case t if t == LinkToOrder.drop || t == LinkToOrder.create => Some(Deadlock).filter(_ => n == 1)
                    case _ => None
                }
        )
        assert(run(graph(), threeRows, server).warns.size == 1)
        assert(schemaOf(server).take(7) ==
            List(Constraint, LinkToOrder.drop, LinkToOrder.drop, Constraint, Constraint, LinkToOrder.create, LinkToOrder.create))
    }

    test("a constraint another load made while the link index was being replaced is no warning, and the index is not put back") {
        for (code <- Seq("EquivalentSchemaRuleAlreadyExists", "ConstraintAlreadyExists")) {
            val server = new RecordingSession(answer =
                (text, n) => if (text != Constraint) None else Some(if (n == 1) InTheWay else refusal(code, "An equivalent constraint already exists"))
            )
            val status = run(graph(), threeRows, server)
            assert(status.warns.isEmpty, code + ": " + status.warns)
            assert(schemaOf(server).take(3) == List(Constraint, LinkToOrder.drop, Constraint) && !schemaOf(server).contains(LinkToOrder.create), code)
        }
    }

    test("a refused drop of the link index is one warning naming the constraint with the drop's reason; the rows still load") {
        val notDropped = new DatabaseException("Neo.DatabaseError.Schema.IndexDropFailed", "Unable to drop the index")
        val server = new RecordingSession(answer =
            (text, _) => if (text == Constraint) Some(InTheWay) else Some(notDropped).filter(_ => text == LinkToOrder.drop)
        )
        val status = run(graph(), threeRows, server)
        assert(status.warns.toList == List("Could not create a constraint or index, the load continues: " + Constraint + ": Unable to drop the index"))
        assert(schemaOf(server).count(_ == Constraint) == 1 && !schemaOf(server).contains(LinkToOrder.create), "the index is still there")
        assert(server.data.size == 2)
    }

    test("an index that cannot be put back is logged, not a second warning; the warning keeps the constraint's reason and the rows still load") {
        import ch.qos.logback.classic.Logger
        import ch.qos.logback.classic.spi.ILoggingEvent
        import ch.qos.logback.core.read.ListAppender
        val log = org.slf4j.LoggerFactory.getLogger(classOf[Neo4jLoader]).asInstanceOf[Logger]
        val seen = new ListAppender[ILoggingEvent]
        seen.start()
        log.addAppender(seen)
        val server = new RecordingSession(answer =
            (text, n) =>
                if (text == Constraint) Some(if (n == 1) InTheWay else duplicates())
                else Some(refusal("IndexWithNameAlreadyExists", "called that")).filter(_ => text == LinkToOrder.create)
        )
        val status =
            try run(graph(), threeRows, server)
            finally log.detachAppender(seen)
        assert(status.warns.size == 1 && status.warns.head.contains("Both Node(38)") && !status.warns.head.contains("called that"), status.warns)
        assert(seen.list.asScala.exists(_.getFormattedMessage == "Graph index not created again: " + LinkToOrder.create), seen.list)
        assert(server.data.size == 2)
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
