package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.util.ServerReadiness
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.springframework.web.servlet.HandlerInterceptor

/** Answers every `/api/` request `503 {"error":"Server is starting"}` with
  * `Retry-After: 1` until `StartupRunner.run` has finished
  * (plans/stories/api-key-rejected-at-startup.md). Registered first in
  * [[WebMvcConfig]], so no other interceptor reads the half-built environment.
  *
  * While starting it reads no store and no environment and writes no audit
  * row (the audit store may not be ready). Once started it only reads a
  * volatile flag: no lock, nothing else on the request path.
  *
  * If startup threw ([[ServerReadiness.startFailed]]) the answer is
  * `503 {"error":"Server failed to start"}` with no `Retry-After`, until Spring
  * has closed the context and Tomcat stops accepting connections. */
class StartupGateInterceptor extends HandlerInterceptor {

    override def preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean =
        if (!ServerReadiness.starting) true
        else {
            val failed = ServerReadiness.startFailed
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE)
            if (!failed) response.setHeader("Retry-After", StartupGateInterceptor.RetryAfterSeconds)
            response.setContentType("application/json")
            response.setCharacterEncoding("UTF-8")
            val w = response.getWriter
            w.write(if (failed) StartupGateInterceptor.FailedBody else StartupGateInterceptor.StartingBody)
            w.flush()
            false
        }
}

object StartupGateInterceptor {
    val StartingBody: String = "{\"error\":\"Server is starting\"}"
    val FailedBody: String = "{\"error\":\"Server failed to start\"}"
    val RetryAfterSeconds: String = "1"
}
