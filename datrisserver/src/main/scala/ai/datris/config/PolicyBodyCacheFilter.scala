package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.policy.{PolicyGate, PolicyIO, PolicyReplay}
import jakarta.servlet.{FilterChain, ReadListener, ServletInputStream}
import jakarta.servlet.http.{HttpServletRequest, HttpServletRequestWrapper, HttpServletResponse}
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

import java.io.{BufferedReader, ByteArrayInputStream, InputStream, InputStreamReader, SequenceInputStream}
import java.nio.charset.StandardCharsets

/** Reads small JSON write bodies up front so PolicyInterceptor can park the
  * request for approval BEFORE the controller consumes the stream. Unlike
  * AuditBodyCacheFilter (which caches lazily as the controller reads), this
  * has to read eagerly — an approval decision needs the whole body while the
  * controller has not run yet. The controller then reads the same bytes
  * from the wrapper, unchanged. At most one byte past the cap is read up
  * front. A write that presents an approval
  * (`X-Datris-Approval`) is cached whatever its content type, so its body can
  * be compared with the approved one; a request without that header is
  * handled exactly as before (JSON only). Bodies over the cap stay uncached
  * and match no approval. Inert while `useAgentPolicy` is off. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class PolicyBodyCacheFilter extends OncePerRequestFilter {

    override def shouldNotFilter(request: HttpServletRequest): Boolean = {
        if (!PolicyIO.enabled) return true
        val method = request.getMethod
        val isWrite = method == "POST" || method == "PUT" || method == "PATCH" || method == "DELETE"
        // The path the dispatcher will match (RequestPaths), not the raw URI.
        val uri = ai.datris.auth.RequestPaths.path(request)
        val ct = Option(request.getContentType).getOrElse("").toLowerCase
        val len = request.getContentLengthLong
        // A write presenting an approval is cached whatever its content type,
        // so PolicyInterceptor can compare its body with the approved one
        // (PolicyInterceptor.replayMatches). Without the header: JSON only.
        val presentsApproval = Option(request.getHeader(PolicyReplay.HeaderApproval)).exists(_.trim.nonEmpty)
        val cacheable = presentsApproval || ct.contains("application/json")
        !(isWrite && uri != null && uri.startsWith("/api/") && cacheable && len != 0 && len <= PolicyGate.MaxBodyBytes)
    }

    override def doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain): Unit = {
        // At most one byte past the cap is read up front, whatever the
        // request says about its length (a chunked body says nothing), and
        // before any authentication: never the whole of a large body.
        val in = request.getInputStream
        val bytes = in.readNBytes(PolicyGate.MaxBodyBytes + 1)
        if (bytes.length > PolicyGate.MaxBodyBytes) {
            // Chunked body larger than the cap: not cached, so the request is
            // not queueable and matches no approval (PolicyGate.presentedBody).
            // The handler still reads every byte: the ones read here, then
            // the rest of the input.
            request.setAttribute(PolicyGate.BodyUncachedAttr, java.lang.Boolean.TRUE)
            chain.doFilter(new PrefixedBodyRequest(request, bytes, in), response)
        } else {
            request.setAttribute(PolicyGate.BodyAttr, bytes)
            chain.doFilter(new CachedBodyRequest(request, bytes), response)
        }
    }
}

/** A request whose body is served from a byte array, re-readable. */
class CachedBodyRequest(request: HttpServletRequest, bytes: Array[Byte]) extends HttpServletRequestWrapper(request) {

    override def getInputStream: ServletInputStream = {
        val in = new ByteArrayInputStream(bytes)
        new ServletInputStream {
            override def isFinished: Boolean = in.available() == 0
            override def isReady: Boolean = true
            override def setReadListener(listener: ReadListener): Unit = {}
            override def read(): Int = in.read()
            override def read(b: Array[Byte], off: Int, len: Int): Int = in.read(b, off, len)
        }
    }

    override def getReader: BufferedReader =
        new BufferedReader(new InputStreamReader(getInputStream, Option(request.getCharacterEncoding).getOrElse(StandardCharsets.UTF_8.name())))

    override def getContentLength: Int = bytes.length
    override def getContentLengthLong: Long = bytes.length.toLong
}

/** A request whose body is `prefix` (already read from `rest`) followed by
  * the rest of the original input, read on demand: an uncached body over the
  * cap reaches its handler whole without being held in memory. */
class PrefixedBodyRequest(request: HttpServletRequest, prefix: Array[Byte], rest: ServletInputStream) extends HttpServletRequestWrapper(request) {

    private lazy val stream: ServletInputStream = {
        val head = new ByteArrayInputStream(prefix)
        val in: InputStream = new SequenceInputStream(head, rest)
        new ServletInputStream {
            override def isFinished: Boolean = head.available() == 0 && rest.isFinished
            override def isReady: Boolean = head.available() > 0 || rest.isReady
            override def setReadListener(listener: ReadListener): Unit = rest.setReadListener(listener)
            override def read(): Int = in.read()
            override def read(b: Array[Byte], off: Int, len: Int): Int = in.read(b, off, len)
        }
    }

    override def getInputStream: ServletInputStream = stream

    override def getReader: BufferedReader =
        new BufferedReader(new InputStreamReader(getInputStream, Option(request.getCharacterEncoding).getOrElse(StandardCharsets.UTF_8.name())))
}
