package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import ai.datris.testsupport.FakeGraphServer
import ai.datris.util.PipelineIngestGateReflect.daemon
import ai.datris.util.{PipelineConfigIO, PipelineDeletePlan, UnityCatalogDeleteAdvice}
import com.google.gson.JsonParser
import jakarta.servlet.http.HttpServletRequest
import org.mockito.Mockito.{mock, when}
import org.scalatest.funsuite.AnyFunSuite

import scala.jdk.CollectionConverters._

/** Story: Pipeline delete: an explicit `deleteData=false` keeps the
  * destination data (plans/stories/pipeline-delete-keep-data.md), Acceptance,
  * PipelineDeleteKeepDataSpec. Fixtures in the style of
  * VectorContainerFailSafeSpec (no I/O: readers that throw prove nothing is read).
  *
  * Signatures assumed (in addition to PipelineDeletePlanSpec's):
  * {{{
  * object PipelineAPIController {
  *   // DELETE /pipeline 200 body: {"warnings":[...]} and, in keep mode only, "kept":[...]
  *   def deleteResponseBody(warnings: Seq[String], kept: Option[Seq[String]]): String
  *   // 400 ApiErrors.errorBody(PipelineDeletePlan.KeepDataVectorRefusal) when
  *   // PipelineDeletePlan.refusal(plan, config) is defined; None otherwise
  *   def keepDataRefusal(plan: PipelineDeletePlan.Plan, config: PipelineConfig): Option[ResponseEntity[String]]
  *   // whether the delete clears document-tap ledgers for this plan
  *   // (false for a keep plan; otherwise clearTapLedgersOnDelete(plan.deleteConfig, keptSharedVector))
  *   def clearTapLedgersForPlan(plan: PipelineDeletePlan.Plan, keptSharedVector: Boolean): Boolean
  * }
  * }}}
  * The existing othersForDelete / vectorOthersForDelete / deleteDatasetEnv /
  * clearTapLedgersOnDelete signatures are unchanged.
  */
class PipelineDeleteKeepDataSpec extends AnyFunSuite {

    private val keep = PipelineDeletePlan.of("false", "true")
    private val full = PipelineDeletePlan.of("true", "true")
    private val reset = PipelineDeletePlan.of("true", "false")
    private val none = PipelineDeletePlan.of("false", "false")

    private val chunking = ChunkingConfig()

    private def p(name: String, d: Destination): PipelineConfig =
        PipelineConfig(name = name, catalog = "Sales", destination = d, createdByKeyLabel = "someone")

    private def pgT(name: String, table: String): PipelineConfig =
        p(name, Destination(database = Database(dbName = "datris", schema = "public", table = table, usePostgres = true)))
    private def mongo(name: String, coll: String): PipelineConfig =
        p(name, Destination(database = Database(dbName = "datris", table = coll, useMongoDB = true)))
    private def pgv(name: String, table: String): PipelineConfig =
        p(name, Destination(pgvector = PGVectorConfig(table, "public", chunking, null, null, null)))
    private def qd(name: String, coll: String): PipelineConfig =
        p(name, Destination(qdrant = QdrantConfig(coll, chunking, null, null, null)))

    private val boom: () => Seq[PipelineConfig] = () => throw new AssertionError("configs must not be read")

    private def obj(body: String) = JsonParser.parseString(body).getAsJsonObject

    test("deleteResponseBody has no kept key outside keep mode and equals today's body") {
        assert(PipelineAPIController.deleteResponseBody(Nil, None) == """{"warnings":[]}""")
        assert(PipelineAPIController.deleteResponseBody(Seq("w1", "w2"), None) == """{"warnings":["w1","w2"]}""")
        assert(!obj(PipelineAPIController.deleteResponseBody(Seq("w1"), None)).has("kept"))
    }

    test("keep mode carries kept, empty array included") {
        val empty = obj(PipelineAPIController.deleteResponseBody(Nil, Some(Nil)))
        assert(empty.has("kept"), empty)
        assert(empty.getAsJsonArray("kept").size == 0)
        assert(empty.getAsJsonArray("warnings").size == 0)

        val body =
            obj(PipelineAPIController.deleteResponseBody(Seq("w1"), Some(Seq("postgres table datris.public.kd_pg", "object-store prefix dev-data.kd_os"))))
        assert(body.getAsJsonArray("warnings").iterator.asScala.map(_.getAsString).toSeq == Seq("w1"))
        assert(
            body.getAsJsonArray("kept").iterator.asScala.map(_.getAsString).toSeq ==
                Seq("postgres table datris.public.kd_pg", "object-store prefix dev-data.kd_os")
        )
        assert(body.keySet.asScala == Set("warnings", "kept"))
    }

    test("a keep plan reads no configs") {
        assert(keep.keepData && !keep.deleteData && keep.deleteConfig, keep)
        Seq(pgT("kd_pg", "kd_pg"), mongo("kd_mg", "kd_mg"), pgv("kd_pgv", "kd_chunks"), qd("kd_qd", "kd_coll")).foreach { c =>
            val env = PipelineAPIController.deleteDatasetEnv(c, keep.deleteData)
            assert(PipelineAPIController.othersForDelete(c, keep.deleteData, env, boom) == Nil, c.name)
            assert(PipelineAPIController.vectorOthersForDelete(c, keep.deleteData, boom) == Nil, c.name)
        }
    }

    test("the vector refusal is 400 with only the error key, naming no pipeline, catalog or container") {
        val c = qd("kd_hidden_pipe", "kd_hidden_coll")
        val r = PipelineAPIController.keepDataRefusal(keep, c)
        assert(r.isDefined)
        assert(r.get.getStatusCode.value == 400)
        val body = obj(r.get.getBody)
        assert(body.keySet.asScala == Set("error"), body)
        val err = body.get("error").getAsString
        assert(err == PipelineDeletePlan.KeepDataVectorRefusal, err)
        Seq("kd_hidden_pipe", "kd_hidden_coll", "Sales").foreach(s => assert(!err.contains(s), s + " in " + err))

        val pgvMixed = p(
            "kd_mixed",
            Destination(
                database = Database(dbName = "datris", schema = "public", table = "kd_rows", usePostgres = true),
                pgvector = PGVectorConfig("kd_chunks", "public", chunking, null, null, null)
            )
        )
        assert(PipelineAPIController.keepDataRefusal(keep, pgvMixed).map(_.getStatusCode.value).contains(400))

        // Not refused: other plans on a vector pipeline, or keep on a table.
        Seq(full, reset, none).foreach(plan => assert(PipelineAPIController.keepDataRefusal(plan, c).isEmpty, plan))
        assert(PipelineAPIController.keepDataRefusal(keep, pgT("kd_pg", "kd_pg")).isEmpty)
    }

    private val Root = "s3a://lake/kd_ice"

    private def iceberg(uc: UnityCatalogSync): PipelineConfig =
        PipelineConfig(
            name = "kd_ice",
            catalog = "Sales",
            destination = Destination(objectStore = ObjectStore(prefixKey = "kd_ice", fileFormat = "iceberg", destinationBucketOverride = "lake")),
            unityCatalog = uc
        )

    test("Unity Catalog: a rest-committed doc is kept and the kept-files advice is returned for a keep plan; a register-mode doc is not kept") {
        val restCfg = iceberg(UnityCatalogSync(enabled = true, catalog = "main", schema = "sales", catalogMode = "rest"))
        val committed = UnityCatalogSyncState(
            "kd_ice",
            null,
            null,
            null,
            null,
            null,
            null,
            catalogMode = "rest",
            restMetadataLocation = Root.replace("s3a://", "s3://") + "/metadata/00003-ab.metadata.json",
            lastRestCommitAt = "2026-09-29T10:00:03Z"
        )
        val advice = UnityCatalogDeleteAdvice.forPipeline(restCfg, committed, dataDeleted = keep.deleteData, configDeleted = keep.deleteConfig)
        assert(advice.exists(_.contains("can still read it")), advice)
        assert(advice.exists(_.contains("main.sales.kd_ice")), advice)
        assert(UnityCatalogDeleteAdvice.keepStateOnDelete(committed, dataDeleted = keep.deleteData, adviceGiven = advice.isDefined))

        val registerCfg = iceberg(UnityCatalogSync(enabled = true, catalog = "main", schema = "sales"))
        val registered = UnityCatalogSyncState(
            "kd_ice",
            null,
            null,
            null,
            null,
            null,
            null,
            registeredMetadataLocation = Root + "/metadata/v2.metadata.json",
            lastRegisterAt = "2026-09-29T10:00:00Z"
        )
        val regAdvice = UnityCatalogDeleteAdvice.forPipeline(registerCfg, registered, dataDeleted = keep.deleteData, configDeleted = keep.deleteConfig)
        assert(regAdvice.isEmpty, regAdvice)
        assert(!UnityCatalogDeleteAdvice.keepStateOnDelete(registered, dataDeleted = keep.deleteData, adviceGiven = regAdvice.isDefined))
    }

    test("tap ledgers are not cleared on a keep plan") {
        assert(!PipelineAPIController.clearTapLedgersForPlan(keep, keptSharedVector = false))
        assert(!PipelineAPIController.clearTapLedgersForPlan(keep, keptSharedVector = true))
        // Every other plan that deletes data: today's rule.
        assert(PipelineAPIController.clearTapLedgersForPlan(full, keptSharedVector = false))
        assert(PipelineAPIController.clearTapLedgersForPlan(full, keptSharedVector = true))
        assert(PipelineAPIController.clearTapLedgersForPlan(reset, keptSharedVector = false))
        assert(!PipelineAPIController.clearTapLedgersForPlan(reset, keptSharedVector = true))
        // The pinned two-flag rule is unchanged.
        assert(PipelineAPIController.clearTapLedgersOnDelete(deleteConfig = true, keptSharedVector = true))
        assert(!PipelineAPIController.clearTapLedgersOnDelete(deleteConfig = false, keptSharedVector = true))
    }

    // ------------------------------------------------------------------------
    // Story: Neo4j graph destination: delete, shared labels, restricted saves
    // (plans/stories/neo4j-destination-lifecycle.md), Acceptance bullet 6. The
    // real DELETE /pipeline over an in-memory config store, with the real
    // driver against FakeGraphServer.

    private val OwnerA = "0b7e4c1e-5b0f-4b52-9a44-0d4b8f7f2c11"
    private val OwnerB = "9c1d2e3f-0000-4111-8222-333344445555"
    private val LabelLine = "neo4j nodes of this pipeline in label `Order`"

    /** Deletes `graph_orders`; `graph_orders_b` writes the same label. The body, and the names still stored. */
    private def deleteGraphOrders(server: FakeGraphServer, deleteData: String, ownerId: String = OwnerA): (com.google.gson.JsonObject, Set[String]) =
        FakeGraphServer.withPlatform(server.uri) {
            Seq("graph_orders" -> ownerId, "graph_orders_b" -> OwnerB).foreach { case (n, o) => PipelineConfigIO.write(FakeGraphServer.pipeline(n, o)) }
            val request = mock(classOf[HttpServletRequest])
            when(request.getMethod).thenReturn("DELETE")
            when(request.getRequestURI).thenReturn("/api/v1/pipeline")
            when(request.getRemoteAddr).thenReturn("127.0.0.1")
            val r = new PipelineAPIController().deletePipeline(null, "graph_orders", deleteData, "true", request)
            assert(r.getStatusCode.value == 200, r.getBody)
            (obj(r.getBody), PipelineConfigIO.readAll(DatrisEnvironment.current.pipelineTableName).map(_.name).toSet)
        }

    private def fill(server: FakeGraphServer): Unit = {
        server.add("Order", OwnerA, 3)
        server.add("Order", OwnerB, 2)
        server.add("Order", null, 1)
        server.add("Customer", null, 1)
    }

    test("a graph label another pipeline also writes: delete-with-data removes this pipeline's nodes, leaves the rest, and reports nothing kept") {
        FakeGraphServer.using() { server =>
            fill(server)
            val (body, stored) = deleteGraphOrders(server, "true")
            assert(server.count("Order", OwnerA) == 0, "this pipeline's nodes are still there; sent: " + server.sent)
            assert(server.count("Order", OwnerB) == 2 && server.count("Order", null) == 1 && server.count("Customer", null) == 1)
            assert(server.sent.map(_.params).distinct == List(Map("owner" -> OwnerA)), server.sent)
            assert(body.getAsJsonArray("warnings").size == 0 && !body.has("kept"), body)
            assert(stored == Set("graph_orders_b"))
        }
    }

    test("a graph pipeline deleted keeping its data names the label under kept and contacts nothing") {
        FakeGraphServer.using() { server =>
            fill(server)
            val (body, stored) = deleteGraphOrders(server, "false")
            assert(body.getAsJsonArray("kept").iterator.asScala.map(_.getAsString).toSeq == Seq(LabelLine), body)
            assert(body.getAsJsonArray("warnings").size == 0, body)
            assert(server.connections.get == 0 && server.count("Order", OwnerA) == 3)
            assert(stored == Set("graph_orders_b"))
        }
    }

    test("a graph pipeline without an ownerId: delete-with-data leaves the nodes, says why, and logs it") {
        import ch.qos.logback.classic.Logger
        import ch.qos.logback.classic.spi.ILoggingEvent
        import ch.qos.logback.core.read.ListAppender
        val log = org.slf4j.LoggerFactory.getLogger(classOf[PipelineAPIController]).asInstanceOf[Logger]
        val seen = new ListAppender[ILoggingEvent]
        seen.start()
        log.addAppender(seen)
        try FakeGraphServer.using() { server =>
                fill(server)
                val (body, stored) = deleteGraphOrders(server, "true", ownerId = null)
                val warnings = body.getAsJsonArray("warnings").iterator.asScala.map(_.getAsString).toSeq
                assert(
                    warnings == Seq(
                        "The neo4j nodes of this pipeline in label `Order` were not removed because the pipeline has no owner id to find them by; " +
                            "remove them in Neo4j if they are no longer needed."
                    )
                )
                assert(server.connections.get == 0 && stored == Set("graph_orders_b"))
            }
        finally log.detachAppender(seen)
        assert(seen.list.asScala.exists(e => e.getFormattedMessage.contains("graph_orders") && e.getFormattedMessage.contains("no ownerId")), seen.list)
    }

    test("a graph pipeline deleted with its data while a load of it runs says that later nodes stay and how to remove them") {
        import ai.datris.model.{COMPLETED, GlobalJobContext, INITIALIZED, JobContext, JobState, PROCESSING}
        def deleteDuring(jobOf: String, state: JobState, deleteData: String = "true", ownerId: String = OwnerA): Seq[String] =
            FakeGraphServer.using() { server =>
                fill(server)
                val job = JobContext("tok-graph-delete", null, null, FakeGraphServer.pipeline(jobOf, OwnerA), null, state, new Thread(), null)
                GlobalJobContext.addJobContext(job)
                try {
                    val (body, stored) = deleteGraphOrders(server, deleteData, ownerId)
                    assert(stored == Set("graph_orders_b"), "deleted as without a load")
                    body.getAsJsonArray("warnings").iterator.asScala.map(_.getAsString).toSeq
                } finally GlobalJobContext.synchronized(GlobalJobContext.getAll -= job)
            }
        for (state <- Seq(INITIALIZED, PROCESSING))
            assert(
                deleteDuring("graph_orders", state) == Seq(
                    "A load of this pipeline was running or waiting to run during the delete. Nodes it writes in neo4j label `Order` after the delete stay " +
                        "there. Once the load has finished, remove them in Neo4j: MATCH (n:`Order`) WHERE n._datris_pipeline = '" + OwnerA +
                        "' DETACH DELETE n"
                )
            )
        assert(deleteDuring("graph_orders", COMPLETED).isEmpty)
        assert(deleteDuring("graph_orders_b", PROCESSING).isEmpty, "another pipeline's load")
        assert(deleteDuring("graph_orders", PROCESSING, deleteData = "false").isEmpty, "all nodes are kept")
        assert(!deleteDuring("graph_orders", PROCESSING, ownerId = null).exists(_.contains("A load")))

        val reset = PipelineAPIController.graphLoadDeleteWarning(FakeGraphServer.pipeline("graph_orders", OwnerA), configDeleted = false)
        assert(reset.exists(_.endsWith(" after the delete stay there. Once the load has finished, run the reset again to remove them.")), reset)
        assert(PipelineAPIController.graphLoadDeleteWarning(ai.datris.model.PipelineConfig(name = "plain"), configDeleted = true).isEmpty)
    }

    private val LoadWarning = "A load of this pipeline was running or waiting to run during the delete."

    private def warningsOf(body: com.google.gson.JsonObject): Seq[String] =
        body.getAsJsonArray("warnings").iterator.asScala.map(_.getAsString).toSeq

    test("a graph pipeline deleted with its data while an upload of it is being received warns too; another pipeline's upload and a finished one do not") {
        import ai.datris.util.PipelineIngestGate
        import java.util.concurrent.{CountDownLatch, TimeUnit}
        def deleteDuringUpload(uploadOf: String, deleteData: String = "true"): Seq[String] =
            FakeGraphServer.using() { server =>
                fill(server)
                val inside = new CountDownLatch(1)
                val release = new CountDownLatch(1)
                val upload = daemon(PipelineIngestGate.admit(uploadOf) { inside.countDown(); release.await(30, TimeUnit.SECONDS) })
                try {
                    assert(inside.await(10, TimeUnit.SECONDS))
                    val (body, stored) = deleteGraphOrders(server, deleteData)
                    assert(stored == Set("graph_orders_b"), "deleted, not blocked, while the upload is open")
                    assert(server.count("Order", OwnerA) == (if (deleteData == "true") 0 else 3))
                    warningsOf(body)
                } finally { release.countDown(); upload.join(10000) }
            }
        val warnings = deleteDuringUpload("graph_orders")
        assert(warnings.size == 1 && warnings.head.startsWith(LoadWarning) && warnings.head.endsWith("' DETACH DELETE n"), warnings)
        assert(deleteDuringUpload("graph_orders_b").isEmpty, "another pipeline's upload")
        assert(deleteDuringUpload("graph_orders", deleteData = "false").isEmpty, "all nodes are kept")
        assert(!PipelineIngestGate.isAdmitting("graph_orders") && !PipelineIngestGate.isAdmitting(null))
        FakeGraphServer.using() { server => assert(warningsOf(deleteGraphOrders(server, "true")._1).isEmpty, "the upload is over") }
    }

    test("an upload that arrives after the nodes were deleted and before the config row is gives the warning") {
        import ai.datris.util.PipelineIngestGate
        import java.util.concurrent.{CountDownLatch, TimeUnit}
        import java.util.concurrent.atomic.AtomicReference
        FakeGraphServer.using() { server =>
            fill(server)
            FakeGraphServer.withPlatform(server.uri) {
                PipelineConfigIO.write(FakeGraphServer.pipeline("graph_orders", OwnerA))
                val request = mock(classOf[HttpServletRequest])
                when(request.getMethod).thenReturn("DELETE")
                when(request.getRequestURI).thenReturn("/api/v1/pipeline")
                when(request.getRemoteAddr).thenReturn("127.0.0.1")
                val answer = new AtomicReference[String]()
                val inside = new CountDownLatch(1)
                val release = new CountDownLatch(1)
                // Holding the pipeline's lock stops the delete at its config row.
                val (delete, upload) = PipelineConfigIO.withPipelineLock("graph_orders") {
                    val d = daemon(answer.set(new PipelineAPIController().deletePipeline(null, "graph_orders", "true", "true", request).getBody))
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                    def atConfigRow = d.getStackTrace.exists(_.getMethodName == "withPipelineLock")
                    while (!atConfigRow && d.isAlive && System.nanoTime() < deadline) Thread.sleep(5)
                    assert(atConfigRow && server.count("Order", OwnerA) == 0, "the delete is at its config row: " + answer.get)
                    val u = daemon(PipelineIngestGate.admit("graph_orders") { inside.countDown(); release.await(30, TimeUnit.SECONDS) })
                    assert(inside.await(10, TimeUnit.SECONDS))
                    (d, u)
                }
                try {
                    delete.join(20000)
                    assert(answer.get != null)
                    val warnings = warningsOf(obj(answer.get))
                    assert(warnings.size == 1 && warnings.head.startsWith(LoadWarning), warnings)
                } finally { release.countDown(); upload.join(10000) }
            }
        }
    }

    test("the warning about a running load gives no statement for a stored label or owner id that is not safe in Cypher text") {
        def ending(label: String, owner: String): String = {
            val start = "A load of this pipeline was running or waiting to run during the delete. Nodes it writes in neo4j label `" + label +
                "` after the delete stay there. Once the load has finished, remove them in Neo4j"
            val w = PipelineAPIController.graphLoadDeleteWarning(FakeGraphServer.pipeline("graph_orders", owner, label = label), configDeleted = true).get
            assert(w.startsWith(start), w)
            w.stripPrefix(start)
        }
        assert(ending("Order", OwnerA) == ": MATCH (n:`Order`) WHERE n._datris_pipeline = '" + OwnerA + "' DETACH DELETE n")
        val short = " by the pipeline's ownerId."
        for (label <- Seq("Order`) DETACH DELETE n //", "My Order", "")) assert(ending(label, OwnerA) == short, label)
        for (owner <- Seq("x' OR true OR '' = '", "owner-a", OwnerA + "'")) assert(ending("Order", owner) == short, owner)
    }

    test("a job list that cannot be read does not fail a graph delete") {
        import ai.datris.model.GlobalJobContext
        FakeGraphServer.using() { server =>
            fill(server)
            // Reading this entry's config throws.
            GlobalJobContext.addJobContext(null)
            try {
                val (body, stored) = deleteGraphOrders(server, "true")
                assert(server.count("Order", OwnerA) == 0 && stored == Set("graph_orders_b"))
                assert(body.getAsJsonArray("warnings").size == 0, body)
            } finally GlobalJobContext.synchronized(GlobalJobContext.getAll -= null)
        }
    }
}
