package ai.datris.audit

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.AuditLogAPIController
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.config.ChatAuthorityFixtures
import ai.datris.config.ReplayScopeFixtures.Resp
import ai.datris.model.{DatrisEnvironment, TenantContext}
import ai.datris.util.InMemoryUserDb
import com.google.gson.{JsonObject, JsonParser}
import com.mongodb.client.model.Filters
import org.bson.conversions.Bson
import org.bson.types.ObjectId
import org.bson.{BsonDocument, Document}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.JavaConverters._

/** Story: audit rows of an approved request say who asked, who approved and
  * whose access ran (plans/stories/approval-replay-audit-actor.md), the
  * reading side: Acceptance bullets 8 (`approvalId=`, `requester=`,
  * `actor=`) and 9 (CSV), plus the pins of Backward compat (rows without
  * `approval`, existing filters, pagination, the CSV's existing columns).
  *
  * Rows are stored documents in the shape the story specifies
  * (`approval: {id, requestedBy: {type, label, keyLabel?, keyId?,
  * username?}, approvedBy?, ranAs?, access?}`), read through the real
  * `AuditLogAPIController.list` / `export` and `AuditLogIO` over
  * [[AuditLogReadFake]] (seam `AuditLogIO.dbOverride`, see there). The
  * controller methods are called reflectively with their `@RequestParam`s
  * bound by name, so the new `requester` and `approvalId` parameters can be
  * passed before they exist (the call then fails naming them). The end to
  * end version (rows written by a real approve and replay) is in
  * ai.datris.api.AuditApprovalRowSpec. */
class AuditLogApprovalFilterSpec extends AnyFunSuite with BeforeAndAfterEach {

    private var saved: DatrisEnvironment = _
    private var store: AuditLogReadFake = _
    private var seam = false
    private val audit = new ConcurrentLinkedQueue[AuditEntry]()

    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        ScopeDenialFixtures.install(InMemoryUserDb.env(useAuditLog = true))
        store = new AuditLogReadFake
        seam = AuditLogReadFake.install(store)
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => { audit.add(e); () }
        seed()
    }

    override def afterEach(): Unit = {
        AuditLogReadFake.uninstall()
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(saved)
        TenantContext.clear()
    }

    // ------------------------------------------------------------ stored rows

    private val Approval =
        """{"id":"pa_1","requestedBy":{"type":"api-key","label":"sales-deleter","keyLabel":"sales-deleter","keyId":"k_sales"}}"""
    private val ApprovalDecided =
        """{"id":"pa_1","requestedBy":{"type":"api-key","label":"sales-deleter","keyLabel":"sales-deleter","keyId":"k_sales"},"approvedBy":"ed"}"""
    private val ApprovalRan =
        """{"id":"pa_1","requestedBy":{"type":"api-key","label":"sales-deleter","keyLabel":"sales-deleter","keyId":"k_sales"},"approvedBy":"ed","ranAs":"sales-deleter","access":"requester"}"""
    private val ChatApprovalRan =
        """{"id":"pa_2","requestedBy":{"type":"assistant","label":"session:ed","keyLabel":"ui","username":"ed"},"approvedBy":"root","ranAs":"session:ed","access":"requester"}"""

    private def row(
        ts: String,
        actor: String,
        category: String,
        action: String,
        resource: String,
        approval: Option[String],
        metadata: String = "{}"
    ): String =
        "{\"ts\":\"" + ts + "\",\"actor\":" + actor + ",\"category\":\"" + category + "\",\"action\":\"" + action +
            "\",\"resource\":" + resource + ",\"outcome\":\"success\",\"httpStatus\":200," +
            "\"request\":{\"method\":\"DELETE\",\"path\":\"/api/v1/pipeline\",\"ip\":\"10.0.0.1\"},\"metadata\":" + metadata +
            approval.map(a => ",\"approval\":" + a).getOrElse("") + "}"

    private val keyActor = """{"type":"api-key","label":"sales-deleter","keyLabel":"sales-deleter","keyId":"k_sales","legacyFullAccess":false}"""
    private val edActor = """{"type":"user","label":"session:ed","keyId":null,"username":"ed","role":"editor","legacyFullAccess":false}"""
    private val rootActor = """{"type":"user","label":"session:root","keyId":null,"username":"root","role":"admin","legacyFullAccess":true}"""

    /** Oldest first (each later `_id` is newer). */
    private def seed(): Unit = {
        def put(json: String): Unit = {
            val d = Document.parse(json)
            d.put("tsDate", java.util.Date.from(Instant.parse(d.getString("ts"))))
            store.addDoc(d)
        }
        // a row written before the upgrade: the trail only in metadata
        put(
            row(
                "2026-12-01T10:00:00Z",
                edActor,
                "pipeline",
                "delete",
                """{"type":"pipeline","name":"old_one"}""",
                None,
                """{"approvalId":"pa_1","originalActor":"sales-deleter","originalActorType":"api-key","approvedBy":"ed"}"""
            )
        )
        // an ordinary row by the same key, no approval
        put(row("2026-12-02T10:00:00Z", keyActor, "pipeline", "update", """{"type":"pipeline","name":"sales_orders"}""", None))
        // approval pa_1: queued, approve, the action
        put(
            row(
                "2026-12-03T10:00:00Z",
                keyActor,
                "policy",
                "queued",
                """{"type":"pipeline"}""",
                Some(Approval),
                """{"policyAction":"pipeline:delete","approvalId":"pa_1"}"""
            )
        )
        put(row("2026-12-03T10:05:00Z", edActor, "approval", "approve", """{"type":"approval","name":"pa_1"}""", Some(ApprovalDecided)))
        put(
            row(
                "2026-12-03T10:05:01Z",
                edActor,
                "pipeline",
                "delete",
                """{"type":"pipeline","name":"sales_orders"}""",
                Some(ApprovalRan),
                """{"approvalId":"pa_1","originalActor":"sales-deleter","originalActorType":"api-key","approvedBy":"ed"}"""
            )
        )
        // approval pa_2: a chat of ed, approved by root
        put(row("2026-12-04T10:00:00Z", rootActor, "pipeline", "delete", """{"type":"pipeline","name":"fin_ledger"}""", Some(ChatApprovalRan)))
    }

    // ------------------------------------------------------------ calls

    private def requireSeam(): Unit = if (!seam) fail(AuditLogReadFake.SeamMissing)

    private def list(params: (String, String)*): List[JsonObject] = {
        requireSeam()
        val res =
            try AuditLogReadFake.invoke(new AuditLogAPIController, "list", params.toMap).asInstanceOf[ResponseEntity[String]]
            catch { case e: java.lang.reflect.InvocationTargetException => throw e.getCause }
        assert(res.getStatusCode.value == 200, res.getStatusCode + " " + res.getBody)
        AuditLogReadFake.entriesOf(res.getBody)
    }

    private def export(params: (String, String)*): List[List[String]] = {
        requireSeam()
        val (req, _) = ChatAuthorityFixtures.request("GET", "/api/v1/audit-log/export")
        val resp = new Resp
        try AuditLogReadFake.invoke(new AuditLogAPIController, "export", params.toMap, req, resp.response)
        catch { case e: java.lang.reflect.InvocationTargetException => throw e.getCause }
        assert(resp.status == 200, resp.body)
        resp.body.split("\n").toList.filter(_.nonEmpty).map(parseCsvLine)
    }

    /** One CSV line (the export quotes values holding a comma or quote). */
    private def parseCsvLine(line: String): List[String] = {
        val out = scala.collection.mutable.ListBuffer[String]()
        val cur = new StringBuilder
        var inQ = false
        var i = 0
        while (i < line.length) {
            val c = line.charAt(i)
            if (inQ) {
                if (c == '"' && i + 1 < line.length && line.charAt(i + 1) == '"') { cur += '"'; i += 1 }
                else if (c == '"') inQ = false
                else cur += c
            } else if (c == '"') inQ = true
            else if (c == ',') { out += cur.toString; cur.clear() }
            else cur += c
            i += 1
        }
        out += cur.toString
        out.toList
    }

    private def keyOf(o: JsonObject): String =
        o.get("category").getAsString + "/" + o.get("action").getAsString + "/" +
            Option(o.getAsJsonObject("resource")).flatMap(r => Option(r.get("name"))).map(_.getAsString).getOrElse("")

    private val OldColumns: List[String] = List(
        "ts",
        "actorType",
        "actor",
        "keyLabel",
        "keyId",
        "username",
        "category",
        "action",
        "resourceType",
        "resource",
        "outcome",
        "httpStatus",
        "durationMs",
        "ip",
        "method",
        "path",
        "errorMessage"
    )
    private val NewColumns: List[String] = List("approvalId", "requestedBy", "requestedByType", "requestedByKeyId", "approvedBy", "ranAs", "access")

    // ================================================================ Acceptance 8: the filters

    test("Acceptance 8: list and export take requester and approvalId as request parameters") {
        for (m <- Seq("list", "export")) {
            val names = AuditLogReadFake.paramNames(new AuditLogAPIController, m)
            assert(names.contains("requester"), m + ": " + names)
            assert(names.contains("approvalId"), m + ": " + names)
            // the existing ones are all still there
            for (n <- Seq("since", "until", "category", "action", "actor", "actorType", "outcome", "resource")) assert(names.contains(n), m + ": " + names)
        }
    }

    test("Acceptance 8: approvalId=<id> returns the queued, decision and action rows of that approval, newest first, and nothing else") {
        val got = list("approvalId" -> "pa_1")
        assert(got.map(keyOf) == List("pipeline/delete/sales_orders", "approval/approve/pa_1", "policy/queued/"), got.toString)
        assert(got.forall(_.getAsJsonObject("approval").get("id").getAsString == "pa_1"), got.toString)
    }

    test("Backward compat: approvalId= does not find a row written before the upgrade (its metadata names the approval, it has no approval block)") {
        val got = list("approvalId" -> "pa_1")
        assert(!got.exists(o => keyOf(o) == "pipeline/delete/old_one"), got.toString)
    }

    test("Acceptance 8: requester=<key label> returns the action row the key asked for, and only rows that key asked for") {
        val got = list("requester" -> "sales-deleter")
        assert(got.exists(o => keyOf(o) == "pipeline/delete/sales_orders"), got.toString)
        assert(
            got.forall(o =>
                o.has("approval") && o.getAsJsonObject("approval").getAsJsonObject("requestedBy").get("label").getAsString == "sales-deleter"
            ),
            got.toString
        )
        // not the key's own direct call (no approval), not the pre-upgrade row
        assert(!got.exists(o => keyOf(o) == "pipeline/update/sales_orders" || keyOf(o) == "pipeline/delete/old_one"), got.toString)
    }

    test("Acceptance 8: requester=session:<user> returns what that user's chat asked for") {
        val got = list("requester" -> "session:ed")
        assert(got.map(keyOf) == List("pipeline/delete/fin_ledger"), got.toString)
    }

    test("Acceptance 8: actor=<key label> still returns only the rows the key itself made (the queued row and its direct call), never the approved action") {
        val got = list("actor" -> "sales-deleter")
        assert(got.map(keyOf) == List("policy/queued/", "pipeline/update/sales_orders"), got.toString)
    }

    test("Acceptance 8: approvalId and requester combine with the existing filters") {
        val got = list("approvalId" -> "pa_1", "category" -> "approval")
        assert(got.map(keyOf) == List("approval/approve/pa_1"), got.toString)
        val none = list("requester" -> "sales-deleter", "actor" -> "session:root")
        assert(none.isEmpty, none.toString)
    }

    // ================================================================ Acceptance 9: the CSV

    test("Acceptance 9: the CSV header is the existing columns in order followed by the seven approval columns") {
        val lines = export()
        assert(lines.head == OldColumns ++ NewColumns, lines.head.mkString(","))
    }

    test("Acceptance 9: an approved action's CSV row fills the seven columns; a row without approval leaves them empty") {
        val lines = export("approvalId" -> "pa_1")
        val header = lines.head
        val rows = lines.tail.map(v => header.zip(v).toMap)
        val action = rows.find(r => r("action") == "delete").getOrElse(fail("no delete row: " + lines))
        assert(action("approvalId") == "pa_1", action.toString)
        assert(action("requestedBy") == "sales-deleter", action.toString)
        assert(action("requestedByType") == "api-key", action.toString)
        assert(action("requestedByKeyId") == "k_sales", action.toString)
        assert(action("approvedBy") == "ed", action.toString)
        assert(action("ranAs") == "sales-deleter", action.toString)
        assert(action("access") == "requester", action.toString)
        // the actor columns are unchanged: the approver
        assert(action("actor") == "session:ed" && action("actorType") == "user", action.toString)
        val queued = rows.find(r => r("action") == "queued").getOrElse(fail("no queued row: " + lines))
        assert(queued("approvalId") == "pa_1" && queued("requestedBy") == "sales-deleter", queued.toString)
        assert(queued("approvedBy") == "" && queued("ranAs") == "" && queued("access") == "", queued.toString)

        val all = export()
        val plain = all.tail.map(v => all.head.zip(v).toMap).find(r => r("action") == "update").getOrElse(fail("no update row"))
        assert(all.tail.forall(_.size == OldColumns.size + NewColumns.size), all.toString)
        NewColumns.foreach(c => assert(plain(c) == "", c + ": " + plain))
    }

    test("Acceptance 9: the export takes requester= too (Verify: one key's approved requests)") {
        val lines = export("requester" -> "session:ed")
        assert(lines.tail.size == 1, lines.toString)
        val r = lines.head.zip(lines.tail.head).toMap
        assert(r("resource") == "fin_ledger" && r("ranAs") == "session:ed" && r("approvedBy") == "root", r.toString)
    }

    // ================================================================ pins: passes today and after

    private def csvRowOf(d: Document): List[String] = {
        val m = classOf[AuditLogAPIController].getDeclaredMethods.find(_.getName.endsWith("csvRow")).getOrElse(fail("csvRow"))
        m.setAccessible(true)
        parseCsvLine(m.invoke(new AuditLogAPIController, d).asInstanceOf[String])
    }

    test("passes today and after: a row without approval keeps its first seventeen CSV values exactly; anything after them is empty") {
        val d = Document.parse(
            row(
                "2026-12-02T10:00:00Z",
                keyActor,
                "pipeline",
                "update",
                """{"type":"pipeline","name":"sales_orders"}""",
                None
            )
        )
        d.put("durationMs", 12L)
        val values = csvRowOf(d)
        assert(
            values.take(17) == List(
                "2026-12-02T10:00:00Z",
                "api-key",
                "sales-deleter",
                "sales-deleter",
                "k_sales",
                "",
                "pipeline",
                "update",
                "pipeline",
                "sales_orders",
                "success",
                "200",
                "12",
                "10.0.0.1",
                "DELETE",
                "/api/v1/pipeline",
                ""
            ),
            values.toString
        )
        assert(values.drop(17).forall(_.isEmpty), values.toString)
        assert(values.size == 17 || values.size == 17 + NewColumns.size, values.toString)
    }

    private def filterFor(q: AuditLogIO.Query): BsonDocument = {
        val m = AuditLogIO.getClass.getDeclaredMethods.find(_.getName.endsWith("filterFor")).getOrElse(fail("AuditLogIO.filterFor"))
        m.setAccessible(true)
        m.invoke(AuditLogIO, q).asInstanceOf[Bson].toBsonDocument()
    }

    test("passes today and after: the existing filters and the pagination cursor build the same Mongo filter as on v1.66.0") {
        val since = Instant.parse("2026-12-01T00:00:00Z")
        val cursor = new ObjectId().toHexString
        val got = filterFor(
            AuditLogIO.Query(
                since = Some(since),
                category = Some("pipeline"),
                actor = Some("sales-deleter"),
                actorType = Some("api-key"),
                outcome = Some("success"),
                cursor = Some(cursor)
            )
        )
        val want = Filters.and(
            Filters.gte("tsDate", java.util.Date.from(since)),
            Filters.eq("category", "pipeline"),
            Filters.eq("actor.label", "sales-deleter"),
            Filters.eq("actor.type", "api-key"),
            Filters.eq("outcome", "success"),
            Filters.lt("_id", new ObjectId(cursor))
        ).toBsonDocument()
        assert(got == want, got.toJson)
        assert(filterFor(AuditLogIO.Query()).isEmpty, "no filter at all for an empty query")
    }

    test("pin (fails today only for the missing read seam): a list page still answers nextCursor when there are more rows than the limit") {
        val got = {
            requireSeam()
            val res = AuditLogReadFake.invoke(new AuditLogAPIController, "list", Map("limit" -> "2")).asInstanceOf[ResponseEntity[String]]
            JsonParser.parseString(res.getBody).getAsJsonObject
        }
        assert(got.getAsJsonArray("entries").size == 2, got.toString)
        assert(got.has("nextCursor"), got.toString)
    }

    test("passes today and after: an entry with no approval serializes exactly as on v1.66.0") {
        val e = AuditEntry(
            ts = Instant.parse("2026-12-02T10:00:00Z"),
            actor = AuditActorInfo("api-key", "sales-deleter", keyLabel = Some("sales-deleter"), keyId = Some("k_sales")),
            category = "pipeline",
            action = "update",
            resourceType = Some("pipeline"),
            resourceName = Some("sales_orders"),
            outcome = "success",
            httpStatus = Some(200),
            durationMs = Some(12L),
            request = Some(AuditRequestInfo("PUT", "/api/v1/pipeline", None, Some("10.0.0.1"), None)),
            metadata = Some(JsonParser.parseString("{\"approvalId\":\"pa_x\"}").getAsJsonObject)
        )
        assert(
            e.toJson.toString ==
                "{\"ts\":\"2026-12-02T10:00:00Z\",\"actor\":{\"type\":\"api-key\",\"label\":\"sales-deleter\",\"keyLabel\":\"sales-deleter\",\"keyId\":\"k_sales\",\"legacyFullAccess\":false}," +
                "\"category\":\"pipeline\",\"action\":\"update\",\"resource\":{\"type\":\"pipeline\",\"name\":\"sales_orders\"},\"outcome\":\"success\",\"httpStatus\":200," +
                "\"durationMs\":12,\"request\":{\"method\":\"PUT\",\"path\":\"/api/v1/pipeline\",\"ip\":\"10.0.0.1\"},\"metadata\":{\"approvalId\":\"pa_x\"}}",
            e.toJson.toString
        )
        val d = e.toDocument
        assert(!d.containsKey("approval"), d.toJson)
        assert(d.keySet.asScala.toSet == Set(
            "ts",
            "actor",
            "category",
            "action",
            "resource",
            "outcome",
            "httpStatus",
            "durationMs",
            "request",
            "metadata",
            "tsDate"
        ))
    }
}
