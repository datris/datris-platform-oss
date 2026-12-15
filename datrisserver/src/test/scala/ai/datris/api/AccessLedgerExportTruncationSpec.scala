package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.ledger.{AccessLedger, LedgerFixtures, LedgerReadFake}
import ai.datris.model.{Capability, ResolvedKey}
import ai.datris.testsupport.GlobalStateFixture
import com.mongodb.MongoExecutionTimeoutException
import com.mongodb.client.MongoCollection
import jakarta.servlet.http.HttpServletResponse
import org.bson.Document
import org.mockito.Mockito.{mock, when}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.io.{PrintWriter, StringWriter, Writer}
import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.time.Instant
import scala.collection.mutable

/** plans/stories/access-ledger-api-mcp-ui.md, review round 1, finding 2: an
  * export cut short never looks complete. The 50,000-row cap and a failed
  * read end the CSV with a `# truncated` line and mark the audit row
  * `truncated` with the reason; a client that went away stops the read
  * (`client-disconnected`, `delivered: false`). */
class AccessLedgerExportTruncationSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {
    import LedgerReadFake._

    private val audit = mutable.ArrayBuffer[AuditEntry]()
    private var store: LedgerReadFake = _

    override def beforeEach(): Unit = {
        audit.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => { audit.synchronized(audit += e); () }
        GlobalStateFixture.installEnv(
            ScopeDenialFixtures.auditEnv(logReads = false).copy(useAccessLedger = true, accessLedgerTableName = LedgerFixtures.Table)
        )
        store = new LedgerReadFake
        AccessLedger.collectionOverride = (_: String) => store.collection
        AccessLedger.active = true
    }

    private val T0 = Instant.parse("2026-12-10T10:00:00Z")

    private def exporter: ResolvedKey = ResolvedKey(None, "exporter", Capability.parseList(Seq("access-ledger:read")), isLegacyFullAccess = false)

    private def export(response: HttpServletResponse): Unit = {
        val (req, _) = ScopeDenialFixtures.request(exporter, "GET", "/api/v1/access-ledger/export")
        LedgerReadFake.invoke(new AccessLedgerAPIController, "export", Map.empty, req, response)
    }

    private def exportBody(): String = {
        val resp = new ai.datris.config.ReplayScopeFixtures.Resp
        export(resp.response)
        assert(resp.status == 200, resp.status + " " + resp.body.take(300))
        resp.body
    }

    private def exportAudit: com.google.gson.JsonObject = {
        val e = audit.filter(a => a.category == "access-ledger" && a.action == "export")
        assert(e.size == 1, audit.toString)
        e.head.metadata.getOrElse(fail("no metadata"))
    }

    private def lines(body: String): List[String] = body.split("\n", -1).toList.filter(_.nonEmpty)

    test("with AUDIT_LOG_READS on, an export is still one audit row (the interceptor sees it recorded); a page read is an access-ledger read row") {
        GlobalStateFixture.installEnv(
            ScopeDenialFixtures.auditEnv(logReads = true).copy(useAccessLedger = true, accessLedgerTableName = LedgerFixtures.Table)
        )
        store.add(record(T0, keyActor("a"), Seq(exact("dataset:objectstore:datris.a"))))
        val (req, _) = ScopeDenialFixtures.request(exporter, "GET", "/api/v1/access-ledger/export")
        val resp = new ai.datris.config.ReplayScopeFixtures.Resp
        LedgerReadFake.invoke(new AccessLedgerAPIController, "export", Map.empty, req, resp.response)
        new ai.datris.config.AuditInterceptor().afterCompletion(req, resp.response, new Object, null)
        assert(audit.map(e => e.category + "/" + e.action) == List("access-ledger/export"), audit.toString)
        assert(ai.datris.audit.AuditClassifier.classify("GET", "/api/v1/access-ledger", logReads = true).map(_.category).contains("access-ledger"))
    }

    test("an export that fits is not marked") {
        (0 until 3).foreach(i => store.add(record(T0.plusSeconds(i.toLong), keyActor("a"), Seq(exact("dataset:objectstore:datris.a")))))
        val ls = lines(exportBody())
        assert(ls.size == 4 && !ls.exists(_.startsWith("#")), ls)
        val md = exportAudit
        assert(md.get("rows").getAsInt == 3 && !md.has("truncated"), md)
    }

    test("exactly 50,000 rows and no more records: complete, not marked") {
        (0 until 50000).foreach(i => store.add(record(T0.plusSeconds(i.toLong), keyActor("a"), Seq(exact("dataset:objectstore:datris.a")))))
        val ls = lines(exportBody())
        assert(ls.size == 50001 && !ls.last.startsWith("#"), ls.last)
        assert(!exportAudit.has("truncated"))
    }

    test("the row cap ends the file with the marker and marks the audit row") {
        (0 to 50000).foreach(i => store.add(record(T0.plusSeconds(i.toLong), keyActor("a"), Seq(exact("dataset:objectstore:datris.a")))))
        val ls = lines(exportBody())
        assert(ls.size == 50002, ls.size)
        assert(ls.last == AccessLedgerAPIController.truncatedMarker(AccessLedgerAPIController.StopRowCap), ls.last)
        val md = exportAudit
        assert(md.get("rows").getAsInt == 50000, md)
        assert(md.get("truncated").getAsBoolean && md.get("truncatedReason").getAsString == "row-cap", md)
    }

    private def failingCollection(e: => Exception): MongoCollection[Document] =
        Proxy
            .newProxyInstance(
                getClass.getClassLoader,
                Array(classOf[MongoCollection[_]]),
                new InvocationHandler {
                    override def invoke(proxy: Any, m: Method, args: Array[AnyRef]): AnyRef =
                        if (m.getName == "toString") "failing collection" else throw e
                }
            )
            .asInstanceOf[MongoCollection[Document]]

    test("a read that times out after the header was sent ends with the marker and marks the audit row") {
        AccessLedger.collectionOverride = (_: String) => failingCollection(new MongoExecutionTimeoutException(50, "operation exceeded time limit"))
        val ls = lines(exportBody())
        assert(ls.head == AccessLedgerAPIController.CsvHeader, ls)
        assert(ls.last == AccessLedgerAPIController.truncatedMarker(AccessLedgerAPIController.StopReadTimeout), ls)
        assert(ls.last.contains("could not be read in time"), ls.last)
        val md = exportAudit
        assert(md.get("truncated").getAsBoolean && md.get("truncatedReason").getAsString == "read-timeout", md)
    }

    // Review round 2, finding 4: an error that is not a timeout does not claim one.
    test("any other error ends with a neutral marker, not the timeout text") {
        AccessLedger.collectionOverride = (_: String) => failingCollection(new IllegalStateException("malformed record"))
        val ls = lines(exportBody())
        assert(ls.last == AccessLedgerAPIController.truncatedMarker(AccessLedgerAPIController.StopReadError), ls)
        assert(ls.last.startsWith("# truncated: the export stopped early") && !ls.last.contains("in time"), ls.last)
        val md = exportAudit
        assert(md.get("truncated").getAsBoolean && md.get("truncatedReason").getAsString == "read-error", md)
    }

    test("no marker holds a double quote (the UI tells the marker from a quoted data cell by it)") {
        for (why <- Seq(AccessLedgerAPIController.StopRowCap, AccessLedgerAPIController.StopReadTimeout, AccessLedgerAPIController.StopReadError)) {
            val m = AccessLedgerAPIController.truncatedMarker(why)
            assert(m.startsWith("# truncated:") && !m.contains("\"") && !m.contains("\n"), m)
        }
    }

    test("a client that went away stops the read; the audit row says the file was not delivered") {
        (0 until 20000).foreach(i => store.add(record(T0.plusSeconds(i.toLong), keyActor("a"), Seq(exact("dataset:objectstore:datris.a")))))
        // a socket that fails once about 2,000 rows have gone out
        val sink = new StringWriter()
        val broken = new Writer {
            private var n = 0L
            override def write(c: Array[Char], off: Int, len: Int): Unit = {
                n += len
                if (n > 400000L) throw new java.io.IOException("Broken pipe")
                sink.write(c, off, len)
            }
            override def flush(): Unit = ()
            override def close(): Unit = ()
        }
        val response = mock(classOf[HttpServletResponse])
        when(response.getWriter).thenReturn(new PrintWriter(broken, false))
        export(response)
        val md = exportAudit
        assert(md.get("truncatedReason").getAsString == "client-disconnected", md)
        assert(!md.get("delivered").getAsBoolean, md)
        assert(md.get("rows").getAsInt < 20000, md)
        assert(!sink.toString.contains("# truncated"), "no marker can reach a client that is gone")
    }
}
