package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{SecretNames, TapScriptAuthorWorld}
import jakarta.servlet.http.HttpServletRequest
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.mutable

/** Review follow-up 5 of plans/stories/tap-definition-writes-serialised.md:
  * a new tap is never created marked running with no run behind it. A
  * create stores no run fields whatever the body carried; a version
  * restore of a deleted tap drops only a "running" mark. */
class TapCreateClearsRunFieldsSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv().copy(useApiKeys = false)
    private var savedValues: DatrisEnvironment = _
    private var savedScope: Option[String] = None

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(env)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
        savedScope = sys.props.get(SecretNames.TapScopeProperty)
        sys.props(SecretNames.TapScopeProperty) = "tap"
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        savedScope match {
            case Some(v) => sys.props(SecretNames.TapScopeProperty) = v
            case None => sys.props -= SecretNames.TapScopeProperty
        }
        ScopeDenialFixtures.install(savedValues)
    }

    private val Script = "def fetch():\n    return [{'a': 1}]"
    private val salesOrders = PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada")

    private class World {
        val world = new TapScriptAuthorWorld
        val files: mutable.Map[String, String] = mutable.Map.empty
        val io: TapAPIController.TapSaveIO = TapAPIController.TapSaveIO(
            readTap = n => world.tap(n),
            readPipeline = n => if (n == salesOrders.name) salesOrders else null,
            secretType = _ => None,
            scriptExists = t => t.scriptPath != null && files.contains(t.scriptPath),
            readScript = t => files.get(t.scriptPath),
            loadAll = () => (world.taps.synchronized(world.taps.values.toList), Seq(salesOrders)),
            writeVersioned = (t, note, actor) => world.versioned(t, note, actor),
            secretOwner = _ => None,
            repoPathPrefix = () => ""
        )
    }

    private def req: HttpServletRequest = ScopeDenialFixtures.request(null, "POST", "/api/v1/tap")._1

    /** Every run field set, as a client echoing a running tap would send. */
    private def midRun(name: String): TapConfig = TapConfig(
        name = name,
        description = "d",
        scriptPath = "tap-scripts/" + name + "_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        lastRunStatus = "running",
        lastRunTime = "2026-12-01 09:00:00",
        lastRunRecordCount = 7,
        lastRunError = "x",
        lastRunDataType = "json",
        lastRunColumns = java.util.Arrays.asList("a"),
        lastRunTrigger = "cron",
        lastRunRetrySafe = true,
        lastRunUsedCallback = true,
        lastRunInstance = "another-jvm",
        retryCount = 2
    )

    private def assertCleared(s: TapConfig): Unit = {
        assert(s != null)
        assert(s.lastRunStatus == null && s.lastRunTime == null && s.lastRunRecordCount == 0 && s.lastRunError == null, s.toString)
        assert(s.lastRunDataType == null && s.lastRunColumns == null && s.lastRunTrigger == null, s.toString)
        assert(!s.lastRunRetrySafe && !s.lastRunUsedCallback && s.lastRunInstance == null && s.retryCount == 0, s.toString)
    }

    test("a create whose body carries a running status stores a tap that has not run") {
        val w = new World
        val b = midRun("cc-create")
        w.files(b.scriptPath) = Script
        val r = new TapAPIController().saveTapInternalWith(b, null, req, restored = false, w.io)
        assert(r.isRight, r.left.toOption.map(_.getBody).toString)
        assertCleared(w.world.tap("cc-create"))
    }

    test("a version restore of a deleted tap from a snapshot taken mid-run is not stored marked running") {
        val w = new World
        val snap = midRun("cc-restore").copy(createdAt = "2026-01-01 00:00:00", version = 3)
        w.files(snap.scriptPath) = Script
        val hidden: ResponseEntity[String] = ResponseEntity.status(404).body[String]("{}")
        val r = new TapAPIController().restoreTapInternal(EntityVersionAPIController.tapRestoreCandidate("cc-restore", snap, null), null, 3, hidden, req, w.io)
        assert(r.isRight, r.left.toOption.map(_.getBody).toString)
        val s = w.world.tap("cc-restore")
        // The running mark is cleared; the version's other recorded run
        // details are kept (TapVersionRestoreSaveChecksSpec pins that).
        assert(s.lastRunStatus == null && s.lastRunInstance == null, s.toString)
        assert(s.lastRunTime == "2026-12-01 09:00:00" && s.lastRunRecordCount == 7, s.toString)
    }
}
