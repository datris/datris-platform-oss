package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.PipelineIngestGateReflect.{admit, beginRename, daemon, endRename}
import com.google.gson.JsonParser
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.Files
import java.util.concurrent.{CountDownLatch, TimeUnit}

/** plans/stories/pipeline-rename-during-tap-run.md, review round 1, finding
  * 3: a caller who may not see the pipeline gets the 404 it got before, not
  * the ingest gate's 409, while an upload or feed of it is in admission, and
  * its refused rename leaves no mark behind. The pre-check config read goes
  * through `PipelineAPIController.renamePreCheckRead` (no MongoDB here). */
class PipelineRenameGateAccessSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment =
        ScopeDenialFixtures.auditEnv().copy(tempDir = Files.createTempDirectory("rename-gate-access-spec").toString, useApiKeys = false)
    private var savedValues: DatrisEnvironment = _
    private var savedRead: (String, String) => PipelineConfig = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        savedRead = PipelineAPIController.renamePreCheckRead
        ScopeDenialFixtures.install(env)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        PipelineAPIController.renamePreCheckRead = savedRead
        ScopeDenialFixtures.install(savedValues)
    }

    private def finance(name: String): PipelineConfig = PipelineConfig(
        name = name,
        catalog = "Finance",
        createdByKeyLabel = "someone",
        source = Source(fileAttributes = FileAttributes(jsonAttributes = JsonAttributes())),
        destination = Destination(database = Database(dbName = "datris", schema = "public", table = "t", usePostgres = true))
    )

    private def renameAs(rk: ResolvedKey, name: String) =
        new PipelineAPIController().renamePipeline(
            null,
            name,
            "{\"newName\":\"" + name + "_v2\"}",
            ScopeDenialFixtures.request(rk, "POST", "/api/v1/pipelines/" + name + "/rename")._1
        )

    // A restricted user's session limited to Sales: a Finance pipeline is hidden (404).
    test("a caller who cannot see the pipeline gets 404, not the gate's 409, while an upload or feed of it is in admission") {
        PipelineAPIController.renamePreCheckRead = (_, n) => if (n == "rn_hidden") finance(n) else null
        val salesOnly = ScopeDenialFixtures.key("sales-owner", "pipeline:read:catalog=Sales", "pipeline:delete:catalog=Sales").copy(restrictedSession = true)
        val inside = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val a = daemon(admit("rn_hidden") { inside.countDown(); release.await(10, TimeUnit.SECONDS) })
        try {
            assert(inside.await(10, TimeUnit.SECONDS))
            val r = renameAs(salesOnly, "rn_hidden")
            assert(r.getStatusCode.value == 404, r + " " + r.getBody)
            assert(!r.getBody.contains("in progress"), r.getBody)
            // Missing pipeline: 404 as well.
            assert(renameAs(salesOnly, "rn_missing").getStatusCode.value == 404)
        } finally release.countDown()
        a.join(10000)
        assert(beginRename("rn_hidden"), "the refused rename left no mark")
        endRename("rn_hidden")
    }

    test("the pre-check is the first three checks of renameRefusal") {
        val salesOnly = ScopeDenialFixtures.key("sales-owner", "pipeline:read:catalog=Sales", "pipeline:delete:catalog=Sales").copy(restrictedSession = true)
        val req = ScopeDenialFixtures.request(salesOnly, "POST", "/api/v1/pipelines/x/rename")._1
        assert(PipelineAPIController.renameNeedsPreCheck(req))
        assert(!PipelineAPIController.renameNeedsPreCheck(ScopeDenialFixtures.request(null, "POST", "/api/v1/pipelines/x/rename")._1))
        assert(PipelineAPIController.renameAccessRefusal(req, "x", null).get.getStatusCode.value == 404)
        val hidden = PipelineAPIController.renameAccessRefusal(req, "x", finance("x"))
        assert(hidden.isDefined && hidden.get.getStatusCode.value == 404, hidden.toString)
        assert(JsonParser.parseString(hidden.get.getBody).getAsJsonObject.get("error").getAsString.contains("not configured"))
    }

    /** `rk` renames `name` (a Finance pipeline) while an admission of it is open: the answer, and whether a mark was left. */
    private def renameDuringAdmission(rk: ResolvedKey, name: String): (Int, String) = {
        PipelineAPIController.renamePreCheckRead = (_, n) => if (n == name) finance(n) else null
        val inside = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val a = daemon(admit(name) { inside.countDown(); release.await(10, TimeUnit.SECONDS) })
        val r =
            try {
                assert(inside.await(10, TimeUnit.SECONDS))
                renameAs(rk, name)
            } finally release.countDown()
        a.join(10000)
        assert(beginRename(name), "no mark left behind by " + rk.label)
        endRename(name)
        (r.getStatusCode.value, r.getBody)
    }

    test("a key with pipeline:delete scoped to Sales renaming a Finance pipeline: 403, not the gate's 409, no mark") {
        val k = ScopeDenialFixtures.key("sales-deleter", "pipeline:read", "pipeline:delete:catalog=Sales")
        val (status, body) = renameDuringAdmission(k, "rn_fin_a")
        assert(status == 403 && !body.contains("in progress"), status + " " + body)
    }

    test("a key with unscoped delete but reads limited to Sales: 403, not the gate's 409, no mark") {
        val k = ScopeDenialFixtures.key("sales-reader", "pipeline:delete", "pipeline:read:catalog=Sales")
        val (status, body) = renameDuringAdmission(k, "rn_fin_b")
        assert(status == 403 && !body.contains("in progress"), status + " " + body)
    }

    test("a *:* key needs no pre-check and gets the gate's 409") {
        val k = ScopeDenialFixtures.key("mcp-agent", "*:*")
        assert(!PipelineAPIController.renameNeedsPreCheck(ScopeDenialFixtures.request(k, "POST", "/api/v1/pipelines/x/rename")._1))
        val (status, body) = renameDuringAdmission(k, "rn_fin_c")
        assert(status == 409, status + " " + body)
        assert(JsonParser.parseString(body).getAsJsonObject.get("error").getAsString ==
            "Pipeline rn_fin_c has an upload or tap feed in progress; rename it once it has finished")
    }
}
