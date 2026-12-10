package ai.datris.policy

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.RequestPaths
import ai.datris.model.DatrisEnvironment
import ai.datris.util.{PipelineConfigIO, TapConfigIO}
import com.fasterxml.jackson.core.{JsonParser, JsonToken}
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import org.springframework.util.AntPathMatcher
import org.springframework.web.multipart.MultipartRequest
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.util.WebUtils

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import scala.collection.JavaConverters._

/** What a policy-gateable request acts on, read from the one place its
  * handler reads it (plans/stories/pipeline-delete-policy-override-applies.md).
  *
  * Every gateable route ([[PolicyRoutes]]: every gateable
  * [[ai.datris.auth.CapabilityRoutes]] row and every sub-action) has exactly
  * one [[Row]]: the kind of its target (`pipeline`, `tap`, `catalog`, or
  * `none` when it acts on no pipeline or tap) and where the handler reads it.
  * A per-resource override is looked up as `<kind>:<name>` by that kind,
  * never by the action key's first word, so `pipeline:X -> job:kill` applies
  * to a kill of a run of X.
  *
  * Query and form values are read through [[requestParam]], in the order
  * Spring's `@RequestParam` resolver reads them (multipart form fields
  * included, as the dispatcher has already parsed the request); more than
  * one value, only the `name[]` form, or a file part is unreadable. Body
  * fields come only from the bytes PolicyBodyCacheFilter cached
  * ([[PolicyGate.bodyBytes]]), read with the handlers' own Jackson mapper
  * ([[bodyMapper]]), only the route's own top-level field, as the value the
  * handler binds (the last of a repeated key for a `Map`-bound handler; a
  * repeated key is unreadable for a bean-bound one). A missing, blank or
  * non-string value, a body sent but not cached, a body that is not one JSON
  * object, or bytes the gate cannot decode exactly as the handler does
  * ([[readableBytes]]) is [[Unreadable]]: the gate then applies the strictest
  * stored rule of that kind (Ruling 1). */
object PolicyTargets {

    sealed trait Target
    final case class Named(kind: String, name: String) extends Target
    final case class Catalog(name: String) extends Target
    case object NoTarget extends Target
    final case class Unreadable(kind: String) extends Target

    val KindPipeline = "pipeline"
    val KindTap = "tap"
    val KindCatalog = "catalog"
    val KindNone = "none"

    /** Where a route's handler reads its target. */
    sealed trait Source
    object Source {
        final case class PathVar(variable: String) extends Source
        final case class Query(param: String) extends Source

        /** A field of the JSON body. `lastWins`: the handler binds a
          * `java.util.Map`, so a repeated key binds its last value; otherwise
          * (a bean bound through its constructor) a repeated key is unreadable. */
        final case class Body(field: String, lastWins: Boolean) extends Source

        /** POST /job/kill: body `pipelineToken`, a run of one pipeline. */
        case object KillToken extends Source
        case object NoSource extends Source
    }

    /** One gateable route. `pattern` is an Ant pattern over the canonical
      * path ([[RequestPaths.path]]); `{var}` segments name path variables. */
    final case class Row(method: String, pattern: String, kind: String, source: Source)

    private val matcher = new AntPathMatcher()

    private val V1 = "/api/v1"

    private def pipeline(m: String, p: String, s: Source) = Row(m, V1 + p, KindPipeline, s)
    private def tap(m: String, p: String, s: Source) = Row(m, V1 + p, KindTap, s)
    private def catalog(m: String, p: String) = Row(m, V1 + p, KindCatalog, Source.PathVar("name"))
    private def none(m: String, p: String) = Row(m, V1 + p, KindNone, Source.NoSource)

    import Source._

    /** The table. More specific patterns first (`/catalog/{name}/enable-ordered`
      * before `/catalog/{name}`); the first match wins. */
    val rows: Seq[Row] = Seq(
        // R1-R3: query (or multipart form field) `pipeline`
        pipeline("DELETE", "/pipeline", Query("pipeline")),
        pipeline("POST", "/pipeline/generate", Query("pipeline")),
        pipeline("POST", "/pipeline/upload", Query("pipeline")),
        // R4
        pipeline("POST", "/pipeline/dest-types", Body("pipeline", lastWins = false)),
        // R5: body `name`
        pipeline("POST", "/pipeline", Body("name", lastWins = false)),
        tap("POST", "/tap", Body("name", lastWins = false)),
        tap("POST", "/tap/test", Body("name", lastWins = false)),
        tap("POST", "/tap/run", Body("name", lastWins = true)),
        tap("POST", "/tap/state", Body("name", lastWins = true)),
        tap("POST", "/tap/owner", Body("name", lastWins = true)),
        // R6: body `tapName`
        tap("POST", "/tap/script", Body("tapName", lastWins = true)),
        tap("POST", "/tap/fix", Body("tapName", lastWins = true)),
        tap("POST", "/tap/review", Body("tapName", lastWins = true)),
        tap("POST", "/tap/optimize", Body("tapName", lastWins = true)),
        tap("POST", "/tap/generate", Body("tapName", lastWins = true)),
        tap("POST", "/tap/script/pull", Body("tapName", lastWins = true)),
        tap("POST", "/tap/migrate-storage", Body("tapName", lastWins = true)),
        // R7: a catalog; acts on every member
        catalog("POST", "/catalog/{name}/enable-ordered"),
        catalog("DELETE", "/catalog/{name}/enable-ordered"),
        catalog("POST", "/catalog/{name}/restore"),
        catalog("PUT", "/catalog/{name}"),
        catalog("DELETE", "/catalog/{name}"),
        // R8, R9
        pipeline("POST", "/job/kill", KillToken),
        pipeline("POST", "/protect/reveal", Body("pipeline", lastWins = false)),
        // C1: query `name`
        tap("DELETE", "/tap", Query("name")),
        tap("DELETE", "/tap/state", Query("name")),
        tap("DELETE", "/tap/ledger", Query("name")),
        tap("POST", "/tap/version/restore", Query("name")),
        pipeline("POST", "/pipeline/version/restore", Query("name")),
        // C2: path `name`
        pipeline("POST", "/pipelines/{name}/rename", PathVar("name")),
        pipeline("POST", "/pipelines/{name}/codegen-scripts/{kind}/regenerate", PathVar("name")),
        pipeline("POST", "/pipelines/{name}/codegen-scripts/{kind}/versions/{version}/restore", PathVar("name")),
        pipeline("POST", "/pipelines/{name}/codegen-scripts/{kind}/pull", PathVar("name")),
        // C3: no pipeline or tap target
        none("PUT", "/secrets/**"),
        none("DELETE", "/secrets/**"),
        none("PUT", "/code-repo"),
        none("POST", "/tap/cron"),
        none("POST", "/tap-prompts"),
        none("DELETE", "/tap-prompts/**"),
        none("DELETE", "/pipeline/status"),
        none("POST", "/protect/keys/rotate"),
        none("POST", "/incidents/{id}/abandon"),
        none("POST", "/incidents/{id}/proceed"),
        // C4: the documented exception (docs/agent-policy.mdx): validation
        // schema upload and generation follow the instance-wide mode only.
        none("POST", "/config/upload"),
        none("POST", "/config/generate-schema")
    )

    /** The table row for a request's canonical method and path. */
    def rowFor(method: String, path: String): Option[Row] =
        if (method == null || path == null) None
        else {
            val m = RequestPaths.method(method)
            rows.find(r => r.method == m && matcher.`match`(r.pattern, path))
        }

    /** What the gate may look up beyond the request itself: the re-save
      * rule's existence read, a catalog's members, a run's pipeline. The gate
      * reads them only through [[lookups]] (specs swap it). */
    trait Lookups {

        /** Does `kind` `name` exist? Throws when it cannot be read (the
          * caller counts that as existing). */
        def exists(kind: String, name: String): Boolean

        /** The (kind, name) of every member of `catalog`; None when the
          * members cannot be loaded. */
        def catalogMembers(catalog: String): Option[Seq[(String, String)]]

        /** The pipeline a run token belongs to; None for a token of no known run. */
        def pipelineOfRun(pipelineToken: String): Option[String]
    }

    object StoreLookups extends Lookups {
        def exists(kind: String, name: String): Boolean = {
            val env = DatrisEnvironment.current
            kind match {
                case KindPipeline => PipelineConfigIO.read(env.pipelineTableName, name) != null
                case KindTap => TapConfigIO.read(env.tapTableName, name) != null
                case _ => false
            }
        }
        def catalogMembers(catalog: String): Option[Seq[(String, String)]] = ai.datris.util.CatalogOps.memberNames(catalog)
        def pipelineOfRun(pipelineToken: String): Option[String] = ai.datris.api.QueryAPIController.pipelineOfRun(pipelineToken)
    }

    @volatile private[datris] var lookups: Lookups = StoreLookups

    /** The request attribute holding the target PolicyInterceptor resolved,
      * so the audit row names the same target without a second lookup. */
    val ResolvedAttr = "ai.datris.policy.target"

    /** The mapper the handlers' JSON bodies are bound with (the
      * application's Jackson message converter, wired at startup by
      * ai.datris.config.PolicyBodyMapperWiring; until then, and in specs, one
      * built as Spring MVC builds it). The gate reads body fields with it, so
      * the gate and the handler parse the same bytes the same way. Null: the
      * JSON converter is not one the gate can mirror, and every body target
      * is unreadable. */
    @volatile private[datris] var bodyMapper: ObjectMapper = Jackson2ObjectMapperBuilder.json().build[ObjectMapper]()

    /** The target of `request`. A gateable route without a row is
      * [[Unreadable]] of its action's resource; a route the policy never
      * gates is [[NoTarget]]. */
    def resolve(request: HttpServletRequest): Target = resolveWith(request, PolicyGate.bodyBytes(request), sentButUncached(request))

    /** [[resolve]] reading the body from `body` (the bytes as sent);
      * `uncached`: a body was sent but is not in `body`. */
    private[datris] def resolveWith(request: HttpServletRequest, body: Option[Array[Byte]], uncached: Boolean): Target = {
        val method = RequestPaths.method(request)
        val path = RequestPaths.path(request)
        rowFor(method, path) match {
            case Some(row) => resolveRow(request, row, path, body, uncached)
            case None =>
                PolicyRoutes.actionKey(method, path).filter(PolicyRoutes.isGateable) match {
                    case Some(key) => Unreadable(PolicyRoutes.resourceType(key))
                    case None => NoTarget
                }
        }
    }

    private def resolveRow(request: HttpServletRequest, row: Row, path: String, body: Option[Array[Byte]], uncached: Boolean): Target = {
        // A pipeline or tap name is trimmed: an override key holds no
        // whitespace, so `" X"` is judged under X's override (stricter when
        // the handler does not trim, required where it does). A catalog name
        // is taken exactly: its routes match members by exact value.
        def named(v: Option[String]): Target =
            if (row.kind == KindCatalog) v.filter(_.nonEmpty).map(Catalog(_)).getOrElse(Unreadable(row.kind))
            else v.map(_.trim).filter(_.nonEmpty).map(Named(row.kind, _)).getOrElse(Unreadable(row.kind))
        row.source match {
            case NoSource => NoTarget
            case PathVar(v) => named(pathVar(request, row, path, v))
            case Query(p) => named(single(request, p))
            case Body(f, lastWins) => named(bodyField(request, body, uncached, f, lastWins))
            case KillToken =>
                // The token exactly as the handler looks it up.
                bodyField(request, body, uncached, "pipelineToken", lastWins = true).filter(_.nonEmpty) match {
                    case None => Unreadable(KindPipeline)
                    case Some(token) =>
                        val p =
                            try lookups.pipelineOfRun(token)
                            catch { case _: Exception => None }
                        p.map(_.trim).filter(_.nonEmpty).map(Named(KindPipeline, _)).getOrElse(Unreadable(KindPipeline))
                }
        }
    }

    // ------------------------------------------------------------------
    // Request parameters, read as the handlers' @RequestParam reads them

    /** What a handler's `@RequestParam String` would be given for a
      * parameter ([[requestParam]]). */
    sealed trait Param
    object Param {

        /** Neither form was sent: the handler gets its default (or null). */
        case object Absent extends Param

        /** A multipart file part of that name was sent: the handler binds
          * the file, not any text field of the same name. */
        case object File extends Param

        /** The values of `name`, or (only when `name` was not sent at all)
          * of `name[]`. `bracket`: they came from `name[]`. `bothForms`:
          * `name` and `name[]` were both sent (the handler takes `name`). */
        final case class Values(values: Seq[String], bracket: Boolean, bothForms: Boolean) extends Param
    }

    /** Parameter `name` read in the order Spring's `@RequestParam` resolver
      * reads it (`RequestParamMethodArgumentResolver.resolveName`,
      * spring-web 7.0.9): for a `String` handler parameter the multipart
      * argument step does not apply; then, when the request is a
      * `MultipartRequest`, any file parts named `name` (bound in place of
      * text); then `getParameterValues(name)` (query, form and multipart text
      * fields); and only when that is null, `getParameterValues(name + "[]")`.
      * The one place the gate, the audit name and the approval record read a
      * request parameter. A file check that fails counts as a file. */
    def requestParam(request: HttpServletRequest, name: String): Param = {
        val file =
            try
                Option(WebUtils.getNativeRequest(request, classOf[MultipartRequest])).exists { mr =>
                    val fs = mr.getFiles(name)
                    fs != null && !fs.isEmpty
                }
            catch { case _: Exception => true }
        if (file) Param.File
        else {
            val bracket = Option(request.getParameterValues(name + "[]"))
            Option(request.getParameterValues(name)) match {
                case Some(vs) => Param.Values(vs.toSeq, bracket = false, bothForms = bracket.isDefined)
                case None => bracket.map(vs => Param.Values(vs.toSeq, bracket = true, bothForms = false)).getOrElse(Param.Absent)
            }
        }
    }

    /** The one value of target parameter `p`, sent as `p` exactly once;
      * None (unreadable) when absent, sent more than once (the handler would
      * bind the values joined by commas), sent only as `p[]`, or sent as a
      * file part. */
    private def single(request: HttpServletRequest, p: String): Option[String] =
        requestParam(request, p) match {
            case Param.Values(Seq(v), false, _) => Option(v)
            case _ => None
        }

    /** The mode a handler's `@RequestParam(name = "mode", defaultValue =
      * default) mode: String` parses to, as the catalog handlers parse it
      * (`mode.trim.toLowerCase`; a blank parsed value is `default` only when
      * `blankIsDefault`), when that is one of `known`. None when it cannot
      * be read with certainty: both `mode` and `mode[]`, more than one
      * value, a file part named `mode`, or a value the handler refuses. A
      * sent empty value is the default, as Spring applies `defaultValue` to
      * an empty string. */
    def requestMode(request: HttpServletRequest, default: String, blankIsDefault: Boolean, known: Set[String]): Option[String] = {
        val bound = requestParam(request, "mode") match {
            case Param.Absent => Some(default)
            case Param.Values(Seq(v), _, false) => Some(if (v == null || v.isEmpty) default else v)
            case _ => None
        }
        bound.map(_.trim.toLowerCase).map(m => if (m.isEmpty && blankIsDefault) default else m).filter(known.contains)
    }

    private def pathVar(request: HttpServletRequest, row: Row, path: String, v: String): Option[String] = {
        val fromDispatcher = Option(request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE))
            .collect { case m: java.util.Map[_, _] => m.asInstanceOf[java.util.Map[String, String]].asScala }
            .flatMap(_.get(v))
        fromDispatcher.orElse(
            try Option(matcher.extractUriTemplateVariables(row.pattern, path).get(v))
            catch { case _: Exception => None }
        )
    }

    /** A body was sent and is not cached ([[PolicyGate.presentedBody]]). */
    private def sentButUncached(request: HttpServletRequest): Boolean = PolicyGate.presentedBody(request).isEmpty

    /** Can the gate read these body bytes exactly as the handler's JSON
      * converter will? Only when the request declares no charset or UTF-8
      * (the converter then hands the raw bytes to Jackson, which detects the
      * encoding itself; any other declared charset is decoded by the
      * converter), the bytes hold no NUL (no UTF-16 or UTF-32 body Jackson
      * would auto-detect), and they are well-formed UTF-8 (no overlong or
      * otherwise malformed sequence a lenient decoder reads differently). */
    private[datris] def readableBytes(request: HttpServletRequest, bytes: Array[Byte]): Boolean =
        ai.datris.config.PolicyInterceptor.charsetAbsentOrUtf8(request) && requestEncodingReadsAlike(request, bytes) &&
            !bytes.contains(0.toByte) && strictUtf8(bytes)

    /** Spring's ServletServerHttpRequest gives the converter the request's
      * character encoding as the charset when the Content-Type declares none
      * (Boot's CharacterEncodingFilter forces UTF-8; without it,
      * ContentCachingRequestWrapper reports ISO-8859-1 and the converter
      * decodes the bytes as that). Readable when it is unset or UTF-8, or
      * when it is ISO-8859-1 or US-ASCII and every byte is ASCII (the same
      * text in either). */
    private def requestEncodingReadsAlike(request: HttpServletRequest, bytes: Array[Byte]): Boolean =
        try
            Option(request.getCharacterEncoding).map(_.trim).filter(_.nonEmpty).forall { enc =>
                val cs = java.nio.charset.Charset.forName(enc)
                cs == StandardCharsets.UTF_8 ||
                ((cs == StandardCharsets.ISO_8859_1 || cs == StandardCharsets.US_ASCII) && bytes.forall(_ >= 0))
            }
        catch { case _: Exception => false }

    private def strictUtf8(bytes: Array[Byte]): Boolean =
        try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
            true
        } catch { case _: CharacterCodingException => false }

    /** The string value of top-level `field` in a JSON-object body, read with
      * [[bodyMapper]] from the bytes as sent: None (unreadable) for a body
      * the gate cannot read as the handler does ([[readableBytes]]), one
      * that is not a single JSON object (trailing content included), a
      * missing or non-string value, and a repeated key unless `lastWins`. */
    private def bodyField(request: HttpServletRequest, body: Option[Array[Byte]], uncached: Boolean, field: String, lastWins: Boolean): Option[String] = {
        val mapper = bodyMapper
        if (uncached || mapper == null) return None
        body.filter(b => b.nonEmpty && readableBytes(request, b)).flatMap { bytes =>
            var parser: JsonParser = null
            try {
                parser = mapper.createParser(bytes)
                val first = parser.nextToken()
                var seen = 0
                var value: Option[String] = None
                var t = if (first == JsonToken.START_OBJECT) parser.nextToken() else null
                while (t == JsonToken.FIELD_NAME) {
                    val key = parser.currentName()
                    val v = parser.nextToken()
                    if (key == field) {
                        seen += 1
                        value = if (v == JsonToken.VALUE_STRING) Option(parser.getText) else None
                    }
                    parser.skipChildren()
                    t = parser.nextToken()
                }
                if (first != JsonToken.START_OBJECT || t != JsonToken.END_OBJECT || parser.nextToken() != null) None
                else if (seen == 0 || (seen > 1 && !lastWins)) None
                else value
            } catch {
                case _: Exception => None
            } finally if (parser != null) parser.close()
        }
    }

    /** The name a target carries, for the refusal, the approval and the audit row. */
    def nameOf(target: Target): Option[String] = target match {
        case Named(_, n) => Some(n)
        case Catalog(n) => Some(n)
        case _ => None
    }

    // ------------------------------------------------------------------
    // Display names for routes with no pipeline or tap target

    private val DisplayPathVars = Seq("name", "username", "label")
    private val DisplayBodyFields = Seq("name", "username", "label", "tapName", "pipelineName")

    /** The name shown on the audit row of a route with no pipeline or tap
      * target (a secret, a user, a key, a tap prompt): its path variable,
      * else `?name=`, else a body `name` (or `username`, `label`, `tapName`,
      * `pipelineName`). Never used to look up an override. */
    def displayName(request: HttpServletRequest, body: Option[String]): Option[String] = {
        val fromPath = Option(request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE))
            .collect { case m: java.util.Map[_, _] => m.asInstanceOf[java.util.Map[String, String]].asScala }
            .flatMap(vars => DisplayPathVars.flatMap(vars.get).headOption)
        fromPath
            .orElse(single(request, "name"))
            .orElse(body.flatMap { s =>
                try {
                    val el = com.google.gson.JsonParser.parseString(s)
                    if (!el.isJsonObject) None
                    else {
                        val obj = el.getAsJsonObject
                        DisplayBodyFields.collectFirst {
                            case f if obj.has(f) && obj.get(f).isJsonPrimitive => obj.get(f).getAsString
                        }
                    }
                } catch { case _: Exception => None }
            })
            .map(_.trim)
            .filter(_.nonEmpty)
            .map(_.take(256))
    }

    /** The name an audit row records: the route's target for a route with a
      * pipeline, tap or catalog target (None when unreadable: a decoy never
      * names the row); the display name otherwise. `body`: the request body
      * as the audit filter or the policy filter holds it. The target the
      * gate already resolved is reused. */
    def auditName(request: HttpServletRequest, body: Option[Array[Byte]]): Option[String] = {
        val row = rowFor(RequestPaths.method(request), RequestPaths.path(request))
        row match {
            case Some(r) if r.kind != KindNone =>
                val target = Option(request.getAttribute(ResolvedAttr)).collect { case t: Target => t }
                    .getOrElse(resolveWith(request, PolicyGate.bodyBytes(request).orElse(body), uncached = false))
                nameOf(target).map(_.take(256))
            case _ =>
                displayName(request, PolicyGate.bodyString(request).orElse(body.map(b => new String(b, StandardCharsets.UTF_8))))
        }
    }

    // ------------------------------------------------------------------
    // What a route of each kind carries (for inert override entries)

    /** What a catalog route does to each member: rename and detach update,
      * cascade deletes, ordered enable runs taps, restore creates. */
    val CatalogMemberActions: Seq[(String, String)] = Seq(
        KindPipeline -> "pipeline:update",
        KindTap -> "tap:update",
        KindPipeline -> "pipeline:delete",
        KindTap -> "tap:delete",
        KindTap -> "tap:run:enable-ordered",
        KindPipeline -> "pipeline:create",
        KindTap -> "tap:create"
    )

    private def concrete(pattern: String): String =
        pattern.replace("/**", "/example").replaceAll("\\{[^}]+\\}", "example").replace("*", "example")

    /** Every (target kind, action key) a route carries: the action of every
      * pipeline or tap row, the update a re-save is also judged by, and what
      * catalog routes do to their members. */
    lazy val carried: Set[(String, String)] = {
        val direct = rows.filter(r => r.kind == KindPipeline || r.kind == KindTap).flatMap { r =>
            PolicyRoutes.actionKey(r.method, concrete(r.pattern)).map(r.kind -> _)
        }
        (direct ++ CatalogMemberActions ++ Seq(KindPipeline -> "pipeline:update", KindTap -> "tap:update")).toSet
    }

    /** Can an override entry `actionKey` on a resource of `kind` ever apply?
      * True when some carried action of that kind is looked up through it
      * (itself, a parent, or `resource:*`). */
    def applies(kind: String, actionKey: String): Boolean =
        carried.exists { case (k, c) =>
            k == kind && (c == actionKey || c.startsWith(actionKey + ":") ||
                (actionKey.endsWith(":*") && c.split(":")(0) == actionKey.dropRight(2)))
        }
}
