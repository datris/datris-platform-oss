package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.RequestPaths
import ai.datris.ledger.{AccessLedger, AccessLedgerRoutes}
import com.google.gson.JsonObject
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.slf4j.LoggerFactory
import org.springframework.web.servlet.HandlerInterceptor

/** The access ledger's strict gate (plans/stories/access-ledger-store-exact-reads.md,
  * Decision 4). With `ACCESS_LEDGER_STRICT` on and the ledger's queue at its
  * high-water mark ([[AccessLedger.acceptingWrites]] false), a route the
  * ledger records ([[AccessLedgerRoutes.isRecorded]]) answers 503
  * `{"error":"access_ledger_unavailable"}` with `Retry-After` before its
  * handler runs. An availability refusal, not a policy gate: every other
  * route, and every request in default mode or with the ledger off, passes
  * untouched. Registered in [[WebMvcConfig]] after the audit interceptor. */
class AccessLedgerInterceptor extends HandlerInterceptor {

    private val logger = LoggerFactory.getLogger(getClass)

    override def preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean = {
        if (!AccessLedger.strict || AccessLedger.acceptingWrites) return true
        val method = RequestPaths.method(request)
        val path = RequestPaths.path(request)
        if (!AccessLedgerRoutes.isRecorded(method, path)) return true
        logger.warn(
            "Refusing " + ai.datris.util.LogSafe.text(method) + " " + ai.datris.util.LogSafe.text(path) +
                ": access ledger not accepting records (ACCESS_LEDGER_STRICT)"
        )
        val body = new JsonObject()
        body.addProperty("error", AccessLedgerInterceptor.ErrorCode)
        body.addProperty(
            "message",
            "The access ledger cannot record this read right now and ACCESS_LEDGER_STRICT is on, so it was not performed. Retry shortly."
        )
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE)
        response.setHeader("Retry-After", AccessLedgerInterceptor.RetryAfterSeconds)
        response.setContentType("application/json")
        response.getWriter.write(body.toString)
        response.getWriter.flush()
        false
    }
}

object AccessLedgerInterceptor {
    val ErrorCode = "access_ledger_unavailable"

    /** Retry-After on a strict refusal (seconds). */
    val RetryAfterSeconds = "5"
}
