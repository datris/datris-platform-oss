package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditClassifier, AuditEntry, AuditLog}
import ai.datris.auth.RequestPaths
import ai.datris.model.DatrisEnvironment
import com.google.gson.{JsonArray, JsonObject, JsonParser}
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.servlet.{HandlerInterceptor, HandlerMapping}
import org.springframework.web.util.{ContentCachingRequestWrapper, WebUtils}

import java.time.Instant
import scala.collection.JavaConverters._

/** Records one audit entry per audited `/api/...` request.
  *
  * MUST be registered LAST in [[WebMvcConfig]]: `afterCompletion` runs in
  * reverse registration order, so being last means this runs BEFORE
  * [[SessionAuthenticator]] clears UserContext and [[TenantInterceptor]]
  * clears TenantContext — identity and tenant are still readable here.
  *
  * A request refused by an earlier interceptor never reaches this one (a
  * `false` preHandle stops the chain), which is why the denying interceptors
  * call [[AuditLog.denied]] themselves. */
@Component
class AuditInterceptor extends HandlerInterceptor {

    private val logger = LoggerFactory.getLogger(getClass)
    private val StartAttr = AuditInterceptor.StartAttr

    /** Body fields tried, in order, when the entity name is not in the path
      * or query string. Only the name is extracted; the body is never stored. */
    private val NameFields = Seq("name", "username", "label", "tapName", "pipelineName")
    private val PathVarNames = Seq("name", "username", "label")

    override def preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean = {
        if (AuditLog.enabled) {
            // Strict evidence mode: an audited request whose entry the audit
            // log cannot take is refused before the handler runs, so nothing
            // happens that would go unrecorded. Default mode never refuses.
            if (AuditLog.strict && !AuditLog.acceptingWrites) {
                // The audit-log status read is never gated: it is how the UI
                // banner and scripts see `acceptingWrites: false`. While the
                // gate is closed it is not recorded either (it changes nothing).
                if (AuditInterceptor.isStatusRead(request)) {
                    request.setAttribute(AuditLog.RecordedAttr, java.lang.Boolean.TRUE)
                    return true
                }
                val logReads = Option(DatrisEnvironment.values).exists(_.auditLogLogReads)
                if (AuditClassifier.classify(RequestPaths.method(request), RequestPaths.path(request), logReads).isDefined) {
                    logger.warn("Refusing " + ai.datris.util.LogSafe.text(request.getMethod) + " " + ai.datris.util.LogSafe.text(
                        request.getRequestURI
                    ) + ": audit log not accepting entries (AUDIT_LOG_STRICT)")
                    val body = new JsonObject()
                    body.addProperty("error", "audit_log_unavailable")
                    body.addProperty(
                        "message",
                        "The audit log cannot record this request right now and AUDIT_LOG_STRICT is on, so it was not performed. Retry shortly."
                    )
                    response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE)
                    response.setHeader("Retry-After", AuditInterceptor.RetryAfterSeconds)
                    response.setContentType("application/json")
                    response.getWriter.write(body.toString)
                    response.getWriter.flush()
                    return false
                }
            }
            request.setAttribute(StartAttr, java.lang.Long.valueOf(System.nanoTime()))
        }
        true
    }

    override def afterCompletion(request: HttpServletRequest, response: HttpServletResponse, handler: Any, ex: Exception): Unit = {
        if (!AuditLog.enabled) return
        if (request.getAttribute(AuditLog.RecordedAttr) != null) return
        try {
            val logReads = Option(DatrisEnvironment.values).exists(_.auditLogLogReads)
            val route0 = AuditClassifier.classify(RequestPaths.method(request), RequestPaths.path(request), logReads)
            val plan = AuditInterceptor.scopeDenialPlan(response.getStatus, route0.isDefined, AuditLog.scopeDenials(request))
            // A scoped key refused on a route the audit log does not otherwise
            // record (a read): the same security/denied row a route-level
            // refusal writes, carrying the target's scope.
            plan.deniedRow.foreach { case (required, detail) => AuditLog.denied(request, detail, 403, Some(required)) }
            route0.foreach { route =>
                val status = response.getStatus
                val outcome =
                    if (status == 401 || status == 403) "denied"
                    else if (status >= 200 && status < 400 && ex == null) "success"
                    else "failure"
                val start = Option(request.getAttribute(StartAttr)).collect { case l: java.lang.Long => l.longValue() }
                val durationMs = start.map(s => (System.nanoTime() - s) / 1000000L)
                val errorMessage =
                    Option(request.getAttribute(AuditLog.ErrorMessageAttr)).collect { case s: String => s }
                        .orElse(plan.errorMessage)
                        .orElse(Option(ex).map(e => Option(e.getMessage).getOrElse(e.getClass.getSimpleName).take(500)))
                        .orElse(if (outcome == "success") None else Some("HTTP " + status))
                val redacted = Option(request.getAttribute(AuditLog.MetadataAttr)).collect { case o: JsonObject => AuditLog.redact(o) }
                // Scope denials noted by CapabilityCheck.assertScope (the
                // target's catalog/owner/_type the 403 body no longer names),
                // alongside the controller's own metadata.
                val metadata =
                    if (plan.scopeDenied.isEmpty) redacted
                    else {
                        val o = redacted.getOrElse(new JsonObject())
                        val arr = new JsonArray()
                        plan.scopeDenied.foreach(arr.add)
                        o.add("scopeDenied", arr)
                        Some(o)
                    }
                // MCP session id forwarded by the MCP server — joins this entry
                // to the Agent Monitor's activity buffer while it still holds it.
                val withSession = Option(request.getHeader(AuditActor.HeaderAgentSession)).map(_.trim).filter(_.nonEmpty).map { sid =>
                    val o = metadata.getOrElse(new JsonObject())
                    o.addProperty("agentSession", sid.take(64))
                    o
                }.orElse(metadata)
                // An agent's stated intent for a mutating call (optional `reason`
                // argument on the MCP tools). Recorded verbatim, never acted on.
                val withReason = Option(request.getHeader(AuditActor.HeaderReason)).map(_.trim).filter(_.nonEmpty).map { r =>
                    val o = withSession.getOrElse(new JsonObject())
                    if (!o.has("reason")) o.addProperty("reason", r.take(500))
                    o
                }.orElse(withSession)
                // Incident id from the recovery agent's calls — the audit log is
                // the incident's ledger, joined on this field. Only the
                // platform's own callers can tag a call (AuditActor.incidentOf).
                val withIncident = AuditActor.incidentOf(request).map { iid =>
                    val o = withReason.getOrElse(new JsonObject())
                    if (!o.has("incidentId")) o.addProperty("incidentId", iid)
                    o
                }.orElse(withReason)
                // Surface that made an on-behalf-of call (e.g. the Configuration
                // chat). Only honored when TenantInterceptor trusted the
                // on-behalf-of header, so a plain caller cannot set it.
                val withVia =
                    if (request.getAttribute(AuditActor.OnBehalfOfAttr) == null) withIncident
                    else Option(request.getHeader(AuditActor.HeaderVia)).map(_.trim).filter(_.nonEmpty).map { v =>
                        val o = withIncident.getOrElse(new JsonObject())
                        if (!o.has("via")) o.addProperty("via", v.take(32))
                        o
                    }.orElse(withIncident)

                AuditLog.submit(AuditEntry(
                    ts = Instant.now(),
                    actor = AuditActor.resolve(request),
                    category = route.category,
                    action = route.action,
                    resourceType = Some(route.resourceType),
                    resourceName = resourceName(request),
                    outcome = outcome,
                    httpStatus = Some(status),
                    durationMs = durationMs,
                    errorMessage = errorMessage,
                    request = Some(AuditLog.requestInfo(request)),
                    metadata = withVia,
                    // An approved request's replay: who asked, who approved,
                    // whose access ran (None on any other request).
                    approval = AuditActor.approvalOf(request)
                ))
            }
        } catch {
            case e: Exception =>
                logger.debug("Audit interceptor skipped a request: " + e.getMessage)
        }
    }

    /** Path variable → `?name=` → JSON body field. Bodies are only visible
      * when [[AuditBodyCacheFilter]] wrapped the request (JSON, small). */
    private def resourceName(request: HttpServletRequest): Option[String] = {
        val fromPath = Option(request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE))
            .collect { case m: java.util.Map[_, _] => m.asInstanceOf[java.util.Map[String, String]].asScala }
            .flatMap(vars => PathVarNames.flatMap(vars.get).headOption)
        fromPath
            .orElse(Option(request.getParameter("name")).map(_.trim).filter(_.nonEmpty))
            .orElse(fromBody(request))
            .map(_.take(256))
    }

    private def fromBody(request: HttpServletRequest): Option[String] = {
        val wrapper = WebUtils.getNativeRequest(request, classOf[ContentCachingRequestWrapper])
        if (wrapper == null) return None
        val bytes = wrapper.getContentAsByteArray
        if (bytes == null || bytes.isEmpty) return None
        try {
            val el = JsonParser.parseString(new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
            if (!el.isJsonObject) return None
            val obj = el.getAsJsonObject
            NameFields.collectFirst {
                case f if obj.has(f) && obj.get(f).isJsonPrimitive => obj.get(f).getAsString
            }.map(_.trim).filter(_.nonEmpty)
        } catch {
            case _: Exception => None
        }
    }
}

object AuditInterceptor {

    /** Request attribute set by [[AuditInterceptor.preHandle]] (the last
      * interceptor) when the request is about to reach its handler. Absent on
      * a request an earlier interceptor refused. */
    val StartAttr: String = "ai.datris.audit.startNanos"

    /** What the scope denials noted on a request add to its audit record.
      * `scopeDenied`: details for `metadata.scopeDenied` on a classified
      * route; `errorMessage`: the first detail, used when the route answered
      * 403 and no controller set [[AuditLog.ErrorMessageAttr]]; `deniedRow`:
      * `(required, detail)` for one `security/denied` row on a 403 the audit
      * log would otherwise skip (an unaudited read). */
    final case class ScopeDenialPlan(scopeDenied: Seq[String], errorMessage: Option[String], deniedRow: Option[(String, String)])

    val NoScopeDenial: ScopeDenialPlan = ScopeDenialPlan(Nil, None, None)

    /** Pure: the plan for a request that answered `status`, whose route the
      * classifier did (`classified`) or did not record, given the denials
      * `CapabilityCheck.assertScope` noted, in order. A 200/207 that only
      * filtered members keeps `scopeDenied` and no `errorMessage`. */
    def scopeDenialPlan(status: Int, classified: Boolean, denials: Seq[(String, String)]): ScopeDenialPlan = {
        if (denials.isEmpty) NoScopeDenial
        else if (classified)
            ScopeDenialPlan(denials.map(_._2), if (status == 403) Some(denials.head._2) else None, None)
        else if (status == 403) ScopeDenialPlan(Nil, None, Some(denials.head))
        else NoScopeDenial
    }

    /** Retry-After on a strict-mode refusal (seconds). */
    val RetryAfterSeconds = "5"

    val StatusPath = "/api/v1/audit-log/status"

    /** `GET /api/v1/audit-log/status`, exempt from the strict gate. */
    def isStatusRead(request: HttpServletRequest): Boolean = {
        val uri = RequestPaths.path(request)
        "GET" == RequestPaths.method(request) && uri != null && (uri == StatusPath || uri == StatusPath + "/")
    }
}
