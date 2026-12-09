package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.DatrisEnvironment
import ai.datris.policy.PolicyReplay
import jakarta.servlet.http.{HttpServletRequest, HttpServletRequestWrapper, HttpServletResponse}
import jakarta.servlet.{Filter, FilterChain, ServletRequest, ServletResponse}
import org.springframework.context.annotation.Configuration
import org.springframework.http.MediaType
import org.springframework.util.StreamUtils
import org.springframework.web.bind.annotation._
import org.springframework.web.servlet.config.annotation.{EnableWebMvc, InterceptorRegistry, WebMvcConfigurer}
import org.springframework.web.util.ContentCachingResponseWrapper

import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue

/** Stand-ins for plans/stories/approval-token-bound-to-request.md
  * (ApprovalTokenBoundToRequestSpec): an embedded server whose filters and
  * interceptors are the production ones in WebMvcConfig's order
  * (PolicyBodyCacheFilter, AuditBodyCacheFilter; TenantInterceptor,
  * SessionAuthenticator, CapabilityInterceptor, PolicyInterceptor,
  * RoleEnforcementInterceptor, AuditInterceptor; the startup gate is left
  * out), in front of handlers that carry the application's own mappings
  * (method, path, `consumes`, role gate) for every policy-gateable route,
  * record what reached them, and touch nothing.
  *
  * Kept in this package, not `ai.datris.api`, so the scan of the
  * application's controllers (RouteMatchingController.realMappings) does not
  * count them. */
object BoundReplayStandIns {

    /** One request a stand-in handler was reached with. */
    final case class Hit(
        method: String,
        uri: String,
        query: Option[String],
        body: String,
        contentType: Option[String],
        approvalHeader: Option[String],
        ranAs: Option[String],
        stamp: Option[ai.datris.auth.VersionApproval.Stamp]
    )

    val hits = new ConcurrentLinkedQueue[Hit]()

    /** The environment every request to the stand-in server is judged under. */
    @volatile var serverEnv: DatrisEnvironment = _

    /** The `ui` key value the platform's replay carries with API keys on.
      * PolicyReplay reads it from Vault; the spec runs PolicyReplay under a
      * keys-off view of the environment (no Vault read, no key sent) and
      * [[EnvFilter]] adds this value to a replay that arrives without a key
      * or a session, the way PolicyReplay would have sent it. */
    @volatile var uiKeyValue: String = ChatAuthorityFixtures.UiValue

    def record(request: HttpServletRequest): String = {
        val body =
            try StreamUtils.copyToString(request.getInputStream, StandardCharsets.UTF_8)
            catch { case _: Exception => "" }
        hits.add(Hit(
            request.getMethod,
            request.getRequestURI,
            Option(request.getQueryString),
            body,
            Option(request.getContentType),
            Option(request.getHeader(PolicyReplay.HeaderApproval)),
            ai.datris.auth.ResolvedKeyAccess.fromRequest(request).map(_.label),
            ai.datris.auth.VersionApproval.stamp
        ))
        "handled"
    }

    /** First filter: judges the request under [[serverEnv]] and puts the
      * caller's environment back before any byte of the answer leaves (the
      * answer is buffered), so the calling thread never sees the server's
      * environment. Adds the platform's `ui` key to an approval replay sent
      * without a key or a session cookie while API keys are on. */
    class EnvFilter extends Filter {
        override def doFilter(req: ServletRequest, res: ServletResponse, chain: FilterChain): Unit = {
            val request = req.asInstanceOf[HttpServletRequest]
            val response = new ContentCachingResponseWrapper(res.asInstanceOf[HttpServletResponse])
            val prior = DatrisEnvironment.values
            val env = serverEnv
            DatrisEnvironment.values = env
            try {
                val asSent =
                    if (
                        env != null && env.useApiKeys && request.getHeader("x-api-key") == null && request.getHeader("Cookie") == null &&
                        request.getHeader(PolicyReplay.HeaderApproval) != null && request.getHeader("x-test-no-carrier") == null
                    ) withUiKey(request)
                    else request
                chain.doFilter(asSent, response)
            } finally {
                DatrisEnvironment.values = prior
                response.copyBodyToResponse()
            }
        }
    }

    private def withUiKey(request: HttpServletRequest): HttpServletRequest =
        new HttpServletRequestWrapper(request) {
            override def getHeader(name: String): String =
                if (name.equalsIgnoreCase("x-api-key")) uiKeyValue else super.getHeader(name)
            override def getHeaders(name: String): java.util.Enumeration[String] =
                if (name.equalsIgnoreCase("x-api-key")) java.util.Collections.enumeration(java.util.Collections.singletonList(uiKeyValue))
                else super.getHeaders(name)
            override def getHeaderNames: java.util.Enumeration[String] = {
                val names = new java.util.ArrayList[String](java.util.Collections.list(super.getHeaderNames))
                names.add("x-api-key")
                java.util.Collections.enumeration(names)
            }
        }
}

@Configuration
@EnableWebMvc
class BoundReplayMvcConfig extends WebMvcConfigurer {
    override def addInterceptors(registry: InterceptorRegistry): Unit = {
        registry.addInterceptor(new TenantInterceptor).addPathPatterns("/api/**")
        registry.addInterceptor(new SessionAuthenticator).addPathPatterns("/api/**")
        registry.addInterceptor(new CapabilityInterceptor).addPathPatterns("/api/**")
        registry.addInterceptor(new PolicyInterceptor).addPathPatterns("/api/**")
        registry.addInterceptor(new RoleEnforcementInterceptor).addPathPatterns("/api/**")
        registry.addInterceptor(new AuditInterceptor).addPathPatterns("/api/**")
    }
}

/** Every policy-gateable route (and the two reads the spec presents a token
  * on), with the application's own method, path and `consumes`. */
@RestController
@RequestMapping(Array("/api/v1"))
class BoundReplayController {
    import BoundReplayStandIns.record

    // reads
    @GetMapping(path = Array("/pipeline")) def readPipeline(r: HttpServletRequest): String = record(r)
    @GetMapping(path = Array("/tap")) def readTap(r: HttpServletRequest): String = record(r)

    // pipelines
    @PostMapping(path = Array("/pipeline"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def putPipeline(r: HttpServletRequest): String = record(r)
    @DeleteMapping(path = Array("/pipeline")) def deletePipeline(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/pipelines/{name}/rename")) def renamePipeline(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/pipelines/{name}/codegen-scripts/{kind}/versions/{version}/restore")) def restoreScript(r: HttpServletRequest): String =
        record(r)
    @PostMapping(path = Array("/pipelines/{name}/codegen-scripts/{kind}/regenerate")) def regenerate(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/pipelines/{name}/codegen-scripts/{kind}/pull")) def pullCodegen(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/pipeline/generate")) def generatePipeline(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/pipeline/upload")) def upload(r: HttpServletRequest): String = record(r)
    @DeleteMapping(path = Array("/pipeline/status")) def clearStatus(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/pipeline/version/restore")) def restorePipelineVersion(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/pipeline/dest-types"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def destTypes(r: HttpServletRequest): String =
        record(r)
    @PostMapping(path = Array("/protect/reveal"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def reveal(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/protect/keys/rotate")) def rotate(r: HttpServletRequest): String = record(r)

    // catalogs
    @PostMapping(path = Array("/catalog/{name}/enable-ordered")) def enableOrdered(r: HttpServletRequest): String = record(r)
    @DeleteMapping(path = Array("/catalog/{name}/enable-ordered")) def cancelEnableOrdered(r: HttpServletRequest): String = record(r)
    @PutMapping(path = Array("/catalog/{name}")) def renameCatalog(r: HttpServletRequest): String = record(r)
    @DeleteMapping(path = Array("/catalog/{name}")) def deleteCatalog(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/catalog/{name}/restore"), consumes = Array(MediaType.MULTIPART_FORM_DATA_VALUE)) def restoreCatalog(r: HttpServletRequest)
        : String =
        record(r)

    // taps
    @PostMapping(path = Array("/tap"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def saveTap(r: HttpServletRequest): String = record(r)
    @DeleteMapping(path = Array("/tap")) def deleteTap(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/tap/run"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def runTap(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/tap/cron"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def cron(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/tap/owner"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def owner(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/tap/script"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def script(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/tap/test"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def testTap(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/tap/generate"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def generateTap(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/tap/fix"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def fix(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/tap/review"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def review(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/tap/optimize"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def optimize(r: HttpServletRequest): String = record(r)
    @DeleteMapping(path = Array("/tap/ledger")) def deleteLedger(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/tap/state"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def setState(r: HttpServletRequest): String = record(r)
    @DeleteMapping(path = Array("/tap/state")) def deleteState(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/tap/version/restore")) def restoreTapVersion(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/tap/script/pull"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def pullScript(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/tap/migrate-storage"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def migrateStorage(r: HttpServletRequest): String =
        record(r)
    @PostMapping(path = Array("/tap-prompts"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def saveFragment(r: HttpServletRequest): String = record(r)
    @DeleteMapping(path = Array("/tap-prompts/{key}")) def deleteFragment(r: HttpServletRequest): String = record(r)

    // the rest
    @PutMapping(path = Array("/code-repo"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def codeRepo(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/job/kill"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def killJob(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/config/generate-schema"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def generateSchema(r: HttpServletRequest)
        : String =
        record(r)
    @PostMapping(path = Array("/config/upload")) def uploadConfig(r: HttpServletRequest): String = record(r)
}

/** Secrets: the controller's class-level role gate, as SecretsAPIController. */
@RestController
@RequestMapping(Array("/api/v1"))
@RequiresRole(Array("admin"))
class BoundReplaySecretsController {
    import BoundReplayStandIns.record
    @PutMapping(path = Array("/secrets/{name}"), consumes = Array(MediaType.APPLICATION_JSON_VALUE)) def putSecret(r: HttpServletRequest): String = record(r)
    @DeleteMapping(path = Array("/secrets/{name}")) def deleteSecret(r: HttpServletRequest): String = record(r)
}

/** Incidents: the method-level role gates, as IncidentsAPIController. */
@RestController
@RequestMapping(Array("/api/v1/incidents"))
class BoundReplayIncidentsController {
    import BoundReplayStandIns.record
    @PostMapping(path = Array("/{id}/abandon")) @RequiresRole(Array("admin", "editor")) def abandon(r: HttpServletRequest): String = record(r)
    @PostMapping(path = Array("/{id}/proceed")) @RequiresRole(Array("admin", "editor")) def proceed(r: HttpServletRequest): String = record(r)
}
