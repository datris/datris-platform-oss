package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditLog
import ai.datris.config.{AccessLedgerInterceptor, AuditInterceptor}
import ai.datris.testsupport.GlobalStateFixture
import com.google.gson.JsonParser
import org.mockito.ArgumentMatchers.{anyInt, anyString, eq => eqTo}
import org.mockito.Mockito.{never, verify}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.concurrent.Eventually
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.time.{Millis, Seconds, Span}

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

/** plans/stories/access-ledger-store-exact-reads.md, Acceptance,
  * `AccessLedgerStrictSpec` (Decision 4: strict is the ledger's own).
  *
  * The real ledger queue and writer thread, with the store replaced by a fake
  * behind `AccessLedger.persistOverride` that can be down, fail N times, or
  * block. No Mongo, no Spring.
  *
  * Seam beyond [[LedgerFixtures]]:
  * {{{
  * // ai.datris.config.AccessLedgerInterceptor (registered in WebMvcConfig after auditInterceptor)
  * class AccessLedgerInterceptor extends HandlerInterceptor {
  *   // AccessLedger.strict && !AccessLedger.acceptingWrites && AccessLedgerRoutes.isRecorded(method, path):
  *   // response.setStatus(503), a Retry-After header, the JSON body {"error":"access_ledger_unavailable"}
  *   // written through response.getWriter, and false. Anything else: true, response untouched.
  *   override def preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean
  * }
  * }}}
  * Records are told apart by `rowCount`, which the test sets to a sequence number.
  */
class AccessLedgerStrictSpec extends AnyFunSuite with BeforeAndAfterEach with Eventually with GlobalStateFixture {
    import LedgerFixtures._

    implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(60, Seconds), interval = Span(20, Millis))

    private class FakeStore {
        @volatile var down = false
        @volatile var failNext = 0
        @volatile var gate: CountDownLatch = null
        val attempts = new AtomicInteger(0)
        private val stored = mutable.ArrayBuffer[Long]()

        def persist(r: AccessRecord): Unit = {
            attempts.incrementAndGet()
            val g = gate
            if (g != null) g.await()
            if (down) throw new RuntimeException("config store unavailable")
            synchronized {
                if (failNext > 0) { failNext -= 1; throw new RuntimeException("transient write failure") }
            }
            stored.synchronized { stored += r.rowCount.getOrElse(-1L); () }
        }
        def ids: List[Long] = stored.synchronized(stored.toList)
    }

    private var store: FakeStore = _

    private val configs = Seq(objectStorePipeline("orders"))
    private lazy val readRequest = objectStoreRequest()
    private lazy val ordersAccess = AccessLedgerRoutes.objectStore("orders", configs)
    private def submit(n: Long): Boolean =
        AccessLedger.record(readRequest, ordersAccess.copy(rowCount = Some(n)), "success")

    private def useStore(): Unit = {
        store = new FakeStore
        AccessLedger.sinkOverride = null
        AccessLedger.persistOverride = (r: AccessRecord) => store.persist(r)
        AccessLedger.retryDelayMsOverride = 5L
    }

    override def beforeEach(): Unit = {
        super.beforeEach()
        // This spec drives the real ledger queue: it starts empty.
        eventually(assert(AccessLedger.queueDepth == 0, "an earlier suite left ledger records queued"))
        store = null
    }

    override def afterEach(): Unit = {
        try {
            if (store != null) {
                store.down = false
                store.failNext = 0
                Option(store.gate).foreach(_.countDown())
                eventually(assert(AccessLedger.queueDepth == 0))
                eventually {
                    val before = store.attempts.get
                    Thread.sleep(50)
                    assert(store.attempts.get == before, "the writer is idle")
                }
            }
        } finally super.afterEach()
    }

    private val interceptor = new AccessLedgerInterceptor

    private def assertRefused(method: String, uri: String): Unit = {
        val (resp, body) = response()
        assert(!interceptor.preHandle(request(method, uri), resp, new Object), method + " " + uri + " is refused before the handler")
        verify(resp).setStatus(503)
        verify(resp).setHeader(eqTo("Retry-After"), anyString())
        val json = JsonParser.parseString(body.toString).getAsJsonObject
        assert(json.get("error").getAsString == "access_ledger_unavailable", body.toString)
    }

    private def assertPasses(method: String, uri: String): Unit = {
        val (resp, _) = response()
        assert(interceptor.preHandle(request(method, uri), resp, new Object), method + " " + uri + " passes")
        verify(resp, never()).setStatus(anyInt())
    }

    // ------------------------------------------------------------ bullet 1

    test("strict: nothing is evicted and a failed write is retried in order") {
        activate(env(strict = true))
        assert(AccessLedger.strict)
        useStore()
        store.down = true
        val droppedBefore = AccessLedger.droppedCount
        val expected = (1L to 300L).toList
        expected.foreach(n => assert(submit(n), "record " + n + " accepted"))
        eventually(assert(store.attempts.get >= 3, "the writer keeps retrying the head record"))
        assert(store.ids.isEmpty, "nothing stored while the store is down")
        assert(AccessLedger.droppedCount == droppedBefore, "nothing evicted under strict")
        store.down = false
        eventually(assert(store.ids.size == expected.size && AccessLedger.queueDepth == 0))
        assert(store.ids == expected, "every record, once, in submission order")
        assert(AccessLedger.droppedCount == droppedBefore)

        // Three failures, then success, on the SAME record.
        val attemptsBefore = store.attempts.get
        store.failNext = 3
        assert(submit(1000L))
        eventually(assert(store.ids.lastOption.contains(1000L)))
        assert(store.attempts.get - attemptsBefore == 4, "retried, not skipped: " + (store.attempts.get - attemptsBefore))
    }

    test("default mode, for contrast: a failed write is skipped, not retried") {
        activate(env(strict = false))
        useStore()
        store.failNext = 1
        assert(submit(1L))
        eventually(assert(store.attempts.get == 1))
        assert(submit(2L))
        eventually(assert(store.ids == List(2L)))
        assert(store.attempts.get == 2)
    }

    // ------------------------------------------------------------ bullet 2

    test("strict and full: acceptingWrites is false and a recorded route answers 503 access_ledger_unavailable") {
        activate(env(strict = true))
        useStore()
        store.gate = new CountDownLatch(1) // the writer is held inside its first persist
        assert(submit(0L))
        eventually(assert(store.attempts.get >= 1 && AccessLedger.queueDepth == 0))
        assert(AccessLedger.acceptingWrites, "an empty queue accepts")
        val droppedBefore = AccessLedger.droppedCount
        var n = 0L
        while (AccessLedger.acceptingWrites && n < 200000L) {
            n += 1
            assert(submit(n), "record " + n + " accepted below the high-water mark")
        }
        assert(!AccessLedger.acceptingWrites, "the gate closes at the queue's high-water mark (" + n + " queued)")
        assert(AccessLedger.queueDepth == n, "nothing was evicted to make room")
        assert(AccessLedger.droppedCount == droppedBefore)

        assertRefused("POST", "/api/v1/query/objectstore")
        assertRefused("POST", "/api/v1/query/snowflake")
        assertRefused("POST", "/api/v1/query/postgres")
        assertRefused("POST", "/api/v1/search/qdrant")
        assertRefused("GET", "/api/v1/catalog/find")

        // The store catches up: every record lands and the gate reopens.
        store.gate.countDown()
        eventually(assert(AccessLedger.queueDepth == 0 && AccessLedger.acceptingWrites))
        eventually(assert(store.ids.size == n + 1))
        assert(store.ids == (0L to n).toList, "every record, in order")
        assertPasses("POST", "/api/v1/query/objectstore")
    }

    test("strict and full: the 503 gate is registered after the audit interceptor") {
        val text = read(mainScala.resolve("config/WebMvcConfig.scala"))
        val audit = text.indexOf("registry.addInterceptor(auditInterceptor)")
        val ledger = """registry\.addInterceptor\(\s*accessLedgerInterceptor""".r.findFirstMatchIn(text).map(_.start).getOrElse(-1)
        assert(audit >= 0, "WebMvcConfig registers auditInterceptor")
        assert(ledger > audit, "WebMvcConfig registers accessLedgerInterceptor after auditInterceptor")
    }

    // ------------------------------------------------------------ bullet 3

    test("strict has no effect on a route outside AccessLedgerRoutes") {
        activate(env(strict = true))
        AccessLedger.acceptingWritesOverride = java.lang.Boolean.FALSE
        assert(AccessLedger.strict && !AccessLedger.acceptingWrites)
        // control: a recorded route is refused
        assertRefused("POST", "/api/v1/query/objectstore")
        // everything else is untouched
        assertPasses("POST", "/api/v1/pipeline")
        assertPasses("GET", "/api/v1/pipeline")
        assertPasses("POST", "/api/v1/ai/answer")
        assertPasses("GET", "/api/v1/pipeline/dest-types")
        assertPasses("GET", "/api/v1/query/objectstore")
        assertPasses("GET", "/api/v1/audit-log")
        assertPasses("GET", "/api/v1/version")
    }

    test("default mode never refuses: a closed queue answers nothing but the handler") {
        activate(env(strict = false))
        AccessLedger.acceptingWritesOverride = java.lang.Boolean.FALSE
        assert(!AccessLedger.strict)
        assertPasses("POST", "/api/v1/query/objectstore")
        assertPasses("GET", "/api/v1/catalog/find")
    }

    // ------------------------------------------------------------ bullet 4

    test("AUDIT_LOG_STRICT alone does not make the ledger strict, and the reverse") {
        // AUDIT_LOG_STRICT on, ACCESS_LEDGER_STRICT off, the audit gate closed.
        activate(env(strict = false, auditOn = true, auditStrict = true))
        assert(AuditLog.strict, "the audit log is strict")
        assert(!AccessLedger.strict, "the ledger is not")
        AuditLog.acceptingWritesOverride = java.lang.Boolean.FALSE
        assertPasses("POST", "/api/v1/query/objectstore")

        // ACCESS_LEDGER_STRICT on, AUDIT_LOG_STRICT off, the ledger gate closed.
        AuditLog.acceptingWritesOverride = null
        activate(env(strict = true, auditOn = true, auditStrict = false))
        assert(AccessLedger.strict, "the ledger is strict")
        assert(!AuditLog.strict, "the audit log is not")
        AccessLedger.acceptingWritesOverride = java.lang.Boolean.FALSE
        assert(AuditLog.acceptingWrites, "the audit gate does not follow the ledger's")
        val (resp, _) = response()
        assert(new AuditInterceptor().preHandle(request("POST", "/api/v1/pipeline"), resp, new Object), "an audited write passes the audit gate")
        verify(resp, never()).setStatus(anyInt())

        // The ledger reads none of the audit log's settings, and the audit log none of the ledger's.
        val ledgerSrc = read(mainScala.resolve("ledger/AccessLedger.scala"))
        Seq("auditLogStrict", "auditLogRetentionDays", "auditLogLogReads", "useAuditLog").foreach(k =>
            assert(!ledgerSrc.contains(k), "AccessLedger reads " + k)
        )
        val auditSrc = read(mainScala.resolve("audit/AuditLog.scala"))
        assert(!auditSrc.toLowerCase.contains("accessledger"), "AuditLog reads a ledger setting")
    }
}
