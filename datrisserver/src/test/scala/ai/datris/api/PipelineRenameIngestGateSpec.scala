package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{DataUtil, PipelineIngestGateReflect, StatusUtil}
import ai.datris.util.PipelineIngestGateReflect.{admit, beginRename, daemon, endRename}
import com.google.gson.JsonParser
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import scala.collection.JavaConverters._

/** Story: A pipeline renamed while a tap run or upload is in flight
  * (plans/stories/pipeline-rename-during-tap-run.md), PART 2, Acceptance
  * bullet 5 (`PipelineRenameIngestGateSpec`), Steps 7-8.
  *
  * `POST /api/v1/pipelines/{name}/rename` marks the name in the gate
  * (`PipelineIngestGate.beginRename`) inside the catalog lock and before its
  * first config read; a name with an upload or feed being staged answers
  * 409 `{"error": "Pipeline P has an upload or tap feed in progress; rename
  * it once it has finished"}` with nothing read or written; the mark is
  * cleared in a `finally`.
  *
  * The route is called for real: this spec has no MongoDB, so a rename that
  * gets past the gate fails at its first config read (500) and one that the
  * gate refuses answers before any store call. A feed "being staged" is an
  * open `PipelineIngestGate.admit` on another thread, held by a latch. The
  * wiring of `admit` into the four ingest lanes (upload route, tap feed
  * submit, file drop, Kafka) and a successful route rename are E2E-ONLY;
  * here they are pinned by source scan.
  */
class PipelineRenameIngestGateSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val root: Path = Files.createTempDirectory("pipeline-rename-ingest-gate-spec")
    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv().copy(tempDir = root.toString, useApiKeys = false)
    private val audit = new CopyOnWriteArrayList[AuditEntry]()
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(env)
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => { audit.add(e); () }
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(savedValues)
    }

    private val InProgress = "Pipeline rn_p has an upload or tap feed in progress; rename it once it has finished"

    private def rename(name: String, newName: String): ResponseEntity[String] = {
        val req = ScopeDenialFixtures.request(null, "POST", "/api/v1/pipelines/" + name + "/rename")._1
        new PipelineAPIController().renamePipeline(null, name, "{\"newName\":\"" + newName + "\"}", req)
    }

    private def errorOf(r: ResponseEntity[String]): String = JsonParser.parseString(r.getBody).getAsJsonObject.get("error").getAsString

    /** Run `staging` inside an admission of `pipeline` on another thread; `whileOpen` runs on the test thread while it is open. */
    private def withOpenAdmission[T](pipeline: String, staging: => Unit = ())(whileOpen: => T): T = {
        val inside = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val failure = new java.util.concurrent.atomic.AtomicReference[Throwable]()
        val a = daemon {
            try admit(pipeline) {
                    inside.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    staging
                }
            catch { case e: Throwable => failure.set(e); inside.countDown() }
        }
        assert(inside.await(10, TimeUnit.SECONDS), "the admission is open")
        assert(failure.get == null, "admission failed: " + failure.get)
        try whileOpen
        finally {
            release.countDown()
            a.join(10000)
            assert(!a.isAlive, "the admission closed")
            assert(failure.get == null, "the staging inside the admission failed: " + failure.get)
        }
    }

    test("rename is 409 and writes nothing while a feed is being staged") {
        val r = withOpenAdmission("rn_p")(rename("rn_p", "rn_q"))
        assert(r.getStatusCode.value == 409, "refused by the gate (a 500 here means the route read the config store): " + r + " " + r.getBody)
        assert(errorOf(r) == InProgress, r.getBody)
    }

    test("a column added by schema evolution during a refused rename is in the stored config") {
        val fields = new java.util.ArrayList[SchemaField](java.util.Arrays.asList(SchemaField("id", "int"), SchemaField("amount", "int")))
        val csv = PipelineConfig(
            name = "rn_p",
            source = Source(schemaProperties = SchemaProperties("db", fields), fileAttributes = FileAttributes(csvAttributes = CsvAttributes())),
            destination = Destination(
                schemaProperties = SchemaProperties("db", new java.util.ArrayList[SchemaField](fields)),
                database = Database(dbName = "db", schema = "public", table = "rn_rows")
            )
        )
        val store = new ConcurrentHashMap[String, PipelineConfig]()
        store.put("rn_p", csv)
        val su = new StatusUtil {
            override def info(state: String, description: String): Unit = ()
            override def warn(state: String, description: String): Unit = ()
            override def error(state: String, description: String): Unit = ()
        }
        // The feed's staging step: schema evolution of rn_p, persisted to the store, inside the admission.
        def staging: Unit = {
            DataUtil.evolveSchema(
                List("id", "amount", "note"),
                csv,
                su,
                c => DataUtil.persistEvolved(c, n => store.get(n), c2 => { store.put(c2.name, c2); () })
            )
            ()
        }
        val r = withOpenAdmission("rn_p", staging)(rename("rn_p", "rn_q"))
        assert(r.getStatusCode.value == 409 && errorOf(r) == InProgress, r.getBody)
        val stored = store.get("rn_p")
        assert(stored != null, "the pipeline keeps its name")
        assert(stored.source.schemaProperties.fields.asScala.map(_.name).contains("note"), "the evolved column is in the stored config")
        assert(!store.containsKey("rn_q"), "nothing was written under the new name")
    }

    test("the mark is cleared after a refused, failed and successful rename") {
        // Refused by the gate: nothing marked, the admission's count is all there is.
        val refused = withOpenAdmission("rn_p")(rename("rn_p", "rn_q"))
        assert(refused.getStatusCode.value == 409 && errorOf(refused) == InProgress, refused.getBody)
        assert(beginRename("rn_p"), "free after a refused rename")
        endRename("rn_p")

        // Failed: the route passes the gate and fails at its config read (no store here).
        val failed = rename("rn_p", "rn_q")
        assert(failed.getStatusCode.value == 500, "the store is unreachable in this spec: " + failed.getBody)
        assert(beginRename("rn_p"), "the mark of a failed rename is cleared")
        endRename("rn_p")
        val again = rename("rn_p", "rn_q")
        assert(again.getStatusCode.value != 409, "a second rename is not refused by a mark left behind: " + again.getBody)

        // Successful (gate level; the route's success needs MongoDB: E2E-ONLY).
        assert(beginRename("rn_p"))
        endRename("rn_p")
        assert(beginRename("rn_p"), "the mark of a finished rename is cleared")
        endRename("rn_p")
        // No admission waits on a cleared name.
        assert(PipelineIngestGateReflect.admit("rn_p")("ran") == "ran")
    }

    // ================================================================ source scans (Steps 7-8)

    private val Main = "src/main/scala/ai/datris/"

    private def source(rel: String): String = {
        val file = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel))
            .find(java.nio.file.Files.isRegularFile(_)).getOrElse(fail(rel + " not found"))
        new String(java.nio.file.Files.readAllBytes(file), StandardCharsets.UTF_8)
    }

    private def methodBody(src: String, signature: String): String = {
        val i = src.indexOf(signature)
        assert(i >= 0, signature)
        val ends = Seq("\n    @", "\n    def ", "\n    private def ").map(src.indexOf(_, i + signature.length)).filter(_ >= 0)
        src.substring(i, if (ends.isEmpty) src.length else ends.min)
    }

    test("rename marks the name inside the catalog lock, before its first config read and job snapshot, and clears it in a finally (scan)") {
        val body = methodBody(source(Main + "api/PipelineAPIController.scala"), "def renamePipeline(")
        val lock = body.indexOf("CatalogOps.withCatalogLock")
        val begin = body.indexOf("PipelineIngestGate.beginRename")
        val read = body.indexOf("PipelineConfigIO.read(table, name)")
        val jobs = body.indexOf("GlobalJobContext")
        assert(begin >= 0, "renamePipeline calls PipelineIngestGate.beginRename")
        assert(lock >= 0 && lock < begin, "the mark is taken inside the catalog lock")
        assert(read > begin && jobs > begin, "the mark comes before the config read and the job snapshot")
        val end = body.indexOf("PipelineIngestGate.endRename")
        assert(end > begin && body.lastIndexOf("finally", end) > begin, "endRename in a finally after the mark")
        assert(body.contains("has an upload or tap feed in progress; rename it once it has finished"), "the 409 text")
    }

    test("every ingest lane admits through the gate, and none does so under a tap or pipeline lock (scan)") {
        val lanes = Seq(
            "api/FileUploadAPIController.scala",
            "util/TapRunner.scala",
            "ScheduledBatchTasks.scala",
            "controller/KafkaConsumerRunner.scala"
        )
        for (rel <- lanes) {
            val src = source(Main + rel)
            assert(src.contains("PipelineIngestGate.admit"), rel + " admits its uploads / feeds through PipelineIngestGate.admit")
            // The gate is never taken or waited on under a tap lock or a pipeline lock.
            src.linesIterator.filter(_.contains("PipelineIngestGate.admit")).foreach { line =>
                assert(!line.contains("withTapLock") && !line.contains("withPipelineLock"), rel + ": " + line.trim)
            }
        }
        val runner = source(Main + "util/TapRunner.scala")
        assert(!runner.contains("withTapLock") && !runner.contains("withPipelineLock"), "TapRunner takes no tap or pipeline lock")
    }
}
