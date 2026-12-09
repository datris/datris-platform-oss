package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.policy.{PolicyGate, PolicyReplay}
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.InMemoryUserDb
import jakarta.servlet.{FilterChain, ReadListener, ServletInputStream, ServletRequest, ServletResponse}
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.mockito.Mockito.{mock, when}
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.atomic.AtomicLong

/** Review follow-up (finding C) to plans/stories/approval-token-bound-to-request.md:
  * PolicyBodyCacheFilter reads at most one byte past the cap up front,
  * whatever the request says about its length. A body sent without a
  * length (chunked) that is larger is marked uncached and handed on as the
  * bytes read followed by the rest of the input, so a handler still reads
  * every byte. At and below the cap: cached as before. Driven through the
  * filter's own `doFilter` with a counting input stream. */
class PolicyBodyCacheBoundedReadSpec extends AnyFunSuite with GlobalStateFixture {

    private val Cap = PolicyGate.MaxBodyBytes

    /** A body of `size` bytes produced on demand, counting what was read from it. */
    private final class CountingBody(size: Long) extends ServletInputStream {
        val consumed = new AtomicLong
        private def byteAt(i: Long): Int = ((i * 31 + 7) % 251).toInt
        override def isFinished: Boolean = consumed.get >= size
        override def isReady: Boolean = true
        override def setReadListener(l: ReadListener): Unit = ()
        override def read(): Int =
            if (consumed.get >= size) -1
            else { val b = byteAt(consumed.get); consumed.incrementAndGet(); b }
        override def read(b: Array[Byte], off: Int, len: Int): Int = {
            if (len == 0) return 0
            val left = size - consumed.get
            if (left <= 0) return -1
            val n = math.min(len.toLong, left).toInt
            var i = 0
            while (i < n) { b(off + i) = byteAt(consumed.get + i).toByte; i += 1 }
            consumed.addAndGet(n.toLong)
            n
        }
        def expectedAt(i: Long): Int = byteAt(i)
    }

    private def request(body: CountingBody, ct: String, withHeader: Boolean): (HttpServletRequest, scala.collection.mutable.Map[String, AnyRef]) = {
        val headers = if (withHeader) Seq(PolicyReplay.HeaderApproval -> "pa_x.tok") else Nil
        val (r, attrs) = ChatAuthorityFixtures.request("POST", "/api/v1/pipelines/orders/rename", headers: _*)
        when(r.getContentType).thenReturn(ct)
        when(r.getContentLengthLong).thenReturn(-1L)
        when(r.getContentLength).thenReturn(-1)
        when(r.getHeader("Transfer-Encoding")).thenReturn("chunked")
        when(r.getInputStream).thenReturn(body)
        (r, attrs)
    }

    private case class Seen(readBeforeHandler: Long, cached: Option[Int], uncached: Boolean, handlerBytes: Long, sameBytes: Boolean)

    /** Runs the filter; the "handler" reads the whole body it is handed. */
    private def run(size: Long, ct: String, withHeader: Boolean): Seen = {
        val body = new CountingBody(size)
        val (r, attrs) = request(body, ct, withHeader)
        var seen: Seen = null
        val chain = new FilterChain {
            override def doFilter(req: ServletRequest, res: ServletResponse): Unit = {
                val before = body.consumed.get
                val cached = Option(attrs.getOrElse(PolicyGate.BodyAttr, null)).collect { case b: Array[Byte] => b.length }
                val uncached = attrs.get(PolicyGate.BodyUncachedAttr).isDefined
                val in = req.asInstanceOf[HttpServletRequest].getInputStream
                val buf = new Array[Byte](64 * 1024)
                var total = 0L
                var same = true
                var n = in.read(buf, 0, buf.length)
                while (n >= 0) {
                    var i = 0
                    while (i < n) { if ((buf(i) & 0xff) != body.expectedAt(total + i)) same = false; i += 1 }
                    total += n
                    n = in.read(buf, 0, buf.length)
                }
                seen = Seen(before, cached, uncached, total, same)
            }
        }
        new PolicyBodyCacheFilter().doFilter(r, mock(classOf[HttpServletResponse]), chain)
        assert(seen != null, "the handler was not reached")
        seen
    }

    private def agentPolicyOn(): Unit =
        GlobalStateFixture.installEnv(InMemoryUserDb.env(useAuditLog = false).copy(useAgentPolicy = true))

    private val Large: Long = Cap.toLong + 8L * 1024 * 1024

    for ((ct, withHeader) <- Seq(("text/plain", true), ("application/json", true), ("application/json", false), (null, true)))
        test(s"a chunked body far over the cap (content type $ct, approval header $withHeader): at most cap+1 bytes read before the handler, " +
            "marked uncached, and the handler reads every byte in order") {
            agentPolicyOn()
            val s = run(Large, ct, withHeader)
            assert(s.readBeforeHandler <= Cap.toLong + 1, "read up front: " + s.readBeforeHandler)
            assert(s.cached.isEmpty, "a body over the cap was cached")
            assert(s.uncached, "not marked uncached")
            assert(s.handlerBytes == Large && s.sameBytes, "the handler got " + s.handlerBytes + " of " + Large + " bytes, in order: " + s.sameBytes)
        }

    test("a chunked body of cap+1 bytes: uncached, the handler reads all of it") {
        agentPolicyOn()
        val s = run(Cap.toLong + 1, "application/json", withHeader = true)
        assert(s.cached.isEmpty && s.uncached)
        assert(s.handlerBytes == Cap.toLong + 1 && s.sameBytes)
    }

    for (size <- Seq(Cap.toLong, Cap.toLong - 1, 1L))
        test(s"a chunked body of $size bytes (at or below the cap) is cached whole, as before, and the handler reads the same bytes") {
            agentPolicyOn()
            val s = run(size, "application/json", withHeader = true)
            assert(s.cached.contains(size.toInt), "cached: " + s.cached)
            assert(!s.uncached)
            assert(s.readBeforeHandler == size)
            assert(s.handlerBytes == size && s.sameBytes)
        }
}
