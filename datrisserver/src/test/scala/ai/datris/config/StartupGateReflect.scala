package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.mockito.ArgumentMatchers.{any, anyInt, anyString}
import org.mockito.Mockito.{doAnswer, mock, when}
import org.springframework.web.servlet.HandlerInterceptor

import java.io.{PrintWriter, StringWriter}
import java.lang.reflect.InvocationTargetException
import scala.collection.mutable

/** Reaches the members plans/stories/api-key-rejected-at-startup.md adds, by
  * name, so its specs compile before those members exist (the
  * TapRepositoryGuardReflect pattern). A missing member fails only the test
  * that needs it, with an AssertionError naming the member and the shape the
  * specs expect. Once the members exist these calls keep working unchanged.
  *
  * The seams (Files and Steps 2-4 of the story):
  * {{{
  * package ai.datris.util
  * object ServerReadiness {
  *   def begin(): Unit      // starting = true
  *   def ready(): Unit      // starting = false
  *   def starting: Boolean  // @volatile flag (or AtomicBoolean), false by default
  * }
  * object APIKeyValidator {
  *   val KeyCheckFailedMessage: String // "API key could not be checked"
  * }
  *
  * package ai.datris.config
  * class StartupGateInterceptor extends HandlerInterceptor  // no-arg constructor
  * object TenantInterceptor {
  *   def rejectionReason(e: Throwable): String  // may be private[config]
  * }
  * }}}
  */
private[datris] object StartupGateReflect {

    val Story = "plans/stories/api-key-rejected-at-startup.md"

    private def missing(what: String): Nothing =
        throw new AssertionError(what + " is missing (" + Story + ")")

    private def unwrap[A](body: => A): A =
        try body
        catch { case e: InvocationTargetException if e.getCause != null => throw e.getCause }

    // ------------------------------------------------------------ ServerReadiness

    private def readiness: AnyRef =
        try Class.forName("ai.datris.util.ServerReadiness$").getField("MODULE$").get(null)
        catch { case _: ClassNotFoundException => missing("object ai.datris.util.ServerReadiness") }

    def readinessClass: Class[_] =
        try Class.forName("ai.datris.util.ServerReadiness$")
        catch { case _: ClassNotFoundException => missing("object ai.datris.util.ServerReadiness") }

    /** The ServerReadiness module instance (to hold its monitor in a test). */
    def readinessModule: AnyRef = readiness

    private def call0(name: String): AnyRef = {
        val r = readiness
        val m =
            try r.getClass.getMethod(name)
            catch { case _: NoSuchMethodException => missing("ServerReadiness." + name) }
        unwrap(m.invoke(r))
    }

    def begin(): Unit = call0("begin")
    def ready(): Unit = call0("ready")
    def starting: Boolean = call0("starting") match {
        case b: java.lang.Boolean => b.booleanValue
        case other => throw new AssertionError("ServerReadiness.starting answered " + other + ", not a Boolean")
    }

    /** True once ServerReadiness exists (so a cleanup can call `ready()`). */
    def readinessExists: Boolean =
        try { Class.forName("ai.datris.util.ServerReadiness$"); true }
        catch { case _: ClassNotFoundException => false }

    // ------------------------------------------------------------ the gate

    def gateClass: Class[_] =
        try Class.forName("ai.datris.config.StartupGateInterceptor")
        catch { case _: ClassNotFoundException => missing("class ai.datris.config.StartupGateInterceptor") }

    def newGate(): HandlerInterceptor = {
        val c = gateClass
        if (!classOf[HandlerInterceptor].isAssignableFrom(c))
            throw new AssertionError("StartupGateInterceptor must be a HandlerInterceptor (" + Story + ")")
        unwrap(c.getDeclaredConstructor().newInstance()).asInstanceOf[HandlerInterceptor]
    }

    // ------------------------------------------------------------ key check reasons

    def keyCheckFailedMessage: String = {
        val v = ai.datris.util.APIKeyValidator
        val m =
            try v.getClass.getMethod("KeyCheckFailedMessage")
            catch { case _: NoSuchMethodException => missing("APIKeyValidator.KeyCheckFailedMessage") }
        unwrap(m.invoke(v)).asInstanceOf[String]
    }

    def rejectionReason(e: Throwable): String = {
        val t = TenantInterceptor
        val m = (t.getClass.getMethods.toSeq ++ t.getClass.getDeclaredMethods.toSeq).find { m =>
            (m.getName == "rejectionReason" || m.getName.endsWith("$$rejectionReason")) &&
            m.getParameterCount == 1 && m.getParameterTypes()(0).isAssignableFrom(classOf[Throwable])
        }.getOrElse(missing("TenantInterceptor.rejectionReason(e: Throwable): String"))
        m.setAccessible(true)
        unwrap(m.invoke(t, e)).asInstanceOf[String]
    }

    // ------------------------------------------------------------ requests

    /** A mocked request backed by a real attribute map. */
    def request(method: String, uri: String, remote: String, headers: (String, String)*): (HttpServletRequest, mutable.Map[String, AnyRef]) = {
        val attrs = mutable.Map[String, AnyRef]()
        val r = mock(classOf[HttpServletRequest])
        when(r.getCookies).thenReturn(null)
        when(r.getMethod).thenReturn(method)
        when(r.getRequestURI).thenReturn(uri)
        when(r.getServletPath).thenReturn(uri)
        when(r.getContextPath).thenReturn("")
        when(r.getRemoteAddr).thenReturn(remote)
        when(r.getHeader(anyString())).thenReturn(null)
        headers.foreach { case (k, v) => when(r.getHeader(k)).thenReturn(v) }
        when(r.getAttribute(anyString())).thenAnswer(i => attrs.getOrElse(i.getArgument[String](0), null))
        doAnswer { i => attrs.put(i.getArgument[String](0), i.getArgument[AnyRef](1)); null }.when(r).setAttribute(anyString(), any())
        doAnswer { i => attrs.remove(i.getArgument[String](0)); null }.when(r).removeAttribute(anyString())
        (r, attrs)
    }

    /** A response that records status, headers, content type and body. */
    class Captured {
        val out = new StringWriter()
        @volatile var status: Option[Int] = None
        val headers: mutable.Map[String, String] = mutable.LinkedHashMap[String, String]()
        @volatile var contentType: Option[String] = None
        val response: HttpServletResponse = mock(classOf[HttpServletResponse])
        when(response.getWriter).thenReturn(new PrintWriter(out, true))
        private val bytes = new java.io.ByteArrayOutputStream()
        when(response.getOutputStream).thenReturn(new jakarta.servlet.ServletOutputStream {
            override def isReady: Boolean = true
            override def setWriteListener(l: jakarta.servlet.WriteListener): Unit = ()
            override def write(b: Int): Unit = bytes.write(b)
        })
        doAnswer { i => status = Some(i.getArgument[Int](0)); null }.when(response).setStatus(anyInt())
        doAnswer { i => status = Some(i.getArgument[Int](0)); null }.when(response).sendError(anyInt())
        doAnswer { i => status = Some(i.getArgument[Int](0)); null }.when(response).sendError(anyInt(), anyString())
        doAnswer { i => headers.put(i.getArgument[String](0).toLowerCase, i.getArgument[String](1)); null }.when(response).setHeader(anyString(), anyString())
        doAnswer { i => headers.put(i.getArgument[String](0).toLowerCase, i.getArgument[String](1)); null }.when(response).addHeader(anyString(), anyString())
        doAnswer { i => headers.put(i.getArgument[String](0).toLowerCase, String.valueOf(i.getArgument[Int](1))); null }.when(response).setIntHeader(
            anyString(),
            anyInt()
        )
        doAnswer { i => headers.put(i.getArgument[String](0).toLowerCase, String.valueOf(i.getArgument[Int](1))); null }.when(response).addIntHeader(
            anyString(),
            anyInt()
        )
        doAnswer { i => contentType = Option(i.getArgument[String](0)); null }.when(response).setContentType(anyString())
        def body: String = out.toString + new String(bytes.toByteArray, java.nio.charset.StandardCharsets.UTF_8)
        def contentTypeSeen: Option[String] = contentType.orElse(headers.get("content-type"))
    }
}
