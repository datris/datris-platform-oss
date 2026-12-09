package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.common.base.Throwables
import com.google.gson.{Gson, GsonBuilder, JsonElement, JsonNull, JsonParser}
import ai.datris.auth.{CapabilityCheck, CapabilityDeniedException, ResolvedKeyAccess, ResourceHiddenException, VersionActor}
import ai.datris.model.{TapConfig, DatrisEnvironment, DatrisException, EntityVersion, PipelineConfig, ValidationException}
import ai.datris.util._
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.{Logger, LoggerFactory}
import org.springframework.http.{HttpStatus, MediaType, ResponseEntity}
import org.springframework.web.bind.annotation._

import java.time.Instant
import scala.collection.JavaConverters._

object TapAPIController {
    private val companionLogger: Logger = LoggerFactory.getLogger(classOf[TapAPIController])

    /** 404 for a tap name with no config (GET and DELETE /tap), with the
      * "Tap: <name> not found" error body. */
    def tapNotFound(name: String): ResponseEntity[String] =
        ResponseEntity
            .status(HttpStatus.NOT_FOUND)
            .contentType(MediaType.APPLICATION_JSON)
            .body[String](ApiErrors.errorBody("Tap: " + name + " not found"))

    /** The modes `POST /tap/run` accepts. `scratch` (TapRunner.ScratchMode)
      * is internal to the recovery agent's rehearsal and is not one of them. */
    val RunModes: Seq[String] = Seq("run", "test")

    /** The `mode` of a `POST /tap/run` body: lower-cased; missing, null or
      * empty means `test`, as before. Not trimmed, so `"run "` is not a run. */
    def requestedRunMode(raw: Any): String =
        Option(raw).map(_.toString.toLowerCase).filter(_.nonEmpty).getOrElse("test")

    /** `POST /tap/run`: 400 for a `mode` (already lower-cased) other than
      * [[RunModes]]; None otherwise. */
    def runModeRefusal(mode: String): Option[ResponseEntity[String]] =
        if (RunModes.contains(mode)) None
        else
            Some(
                ResponseEntity
                    .status(HttpStatus.BAD_REQUEST)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body[String](ApiErrors.errorBody("Unknown mode '" + mode + "'. Valid values: run, test (default)."))
            )

    /** Tap lookup for POST /tap/run and POST /tap/state: Left(tapNotFound(name))
      * when no config was read for `name`, Right(config) otherwise. */
    def tapOr404(name: String, config: Option[TapConfig]): Either[ResponseEntity[String], TapConfig] =
        config.toRight(tapNotFound(name))

    /** GET /taps: the taps the caller may read (per-item scope check on
      * catalog + owner: owner=self keys, catalog-scoped keys and restricted
      * users' catalog grants); nulls dropped. */
    def visibleTaps(request: HttpServletRequest, taps: Seq[TapConfig]): Seq[TapConfig] =
        taps.filter(t => mayRead(request, t))

    /** The one per-item read rule for a STORED tap: `tap:read` on its
      * catalog and owner (`createdByKeyLabel`). False for null. */
    def mayRead(request: HttpServletRequest, t: TapConfig): Boolean =
        t != null && ai.datris.auth.CallerVisibility.mayReadStored(CapabilityCheck.resolvedKey(request), "tap", t.catalog, t.createdByKeyLabel)

    /** GET /tap/logs: the pipeline rollup embedded in one run log (`response`
      * is the run's publisher-token status with rollup). None (the route
      * embeds JSON null) when there is no rollup or it has no jobs. A caller
      * that is not limited ([[CapabilityCheck.isLimited]]) gets
      * `response.rollup` itself and no reader is called. A limited caller
      * (restricted session, catalog- or owner-scoped key) gets what
      * `GET /pipeline/status` with that token shows it
      * ([[PipelineStatusAPIController.restrictedViewWith]]): the jobs of
      * pipelines it may read, the rollup recomputed from them when a job
      * was dropped, and scrubbed (hidden tap names `[hidden]`, preview rows
      * stripped); None when no job of the run is on a pipeline it may read. */
    def shownRollup(
        request: HttpServletRequest,
        response: ai.datris.model.PipelineStatusResponse,
        pipelines: () => Seq[PipelineConfig],
        taps: () => Seq[TapConfig],
        run: String => Option[ai.datris.model.RunLineage]
    ): Option[ai.datris.model.PipelineStatusRollup] =
        if (response == null || response.rollup == null || response.rollup.jobs == null || response.rollup.jobs.isEmpty) None
        else if (!CapabilityCheck.isLimited(request)) Some(response.rollup)
        else
            PipelineStatusAPIController.restrictedViewWith(request, response, pipelines(), taps(), run) match {
                case Right(r: ai.datris.model.PipelineStatusResponse) =>
                    Option(r.rollup).filter(ro => ro.jobs != null && !ro.jobs.isEmpty)
                case _ => None
            }

    /** GET /tap/logs/all: the run-log values (each `{tapName, ...}`) the
      * caller sees. A limited caller ([[CapabilityCheck.isLimited]]: a
      * restricted session, or an API key limited by a `catalog=` / `owner=`
      * scope): one `readAll`, then only logs whose `tapName` names a stored
      * tap it may read ([[mayRead]]); a log with a null or missing
      * `tapName`, or naming a tap no longer stored, is hidden. Everyone
      * else: `logs` itself, `readAll` not called. The response carries no
      * count; the route reads through [[visibleTapLogsPage]]. */
    def visibleTapLogs(request: HttpServletRequest, logs: Seq[JsonElement], readAll: () => Seq[TapConfig]): Seq[JsonElement] =
        if (!CapabilityCheck.isLimited(request)) logs
        else {
            val names = visibleTaps(request, Option(readAll()).getOrElse(Nil)).map(_.name).filter(_ != null).toSet
            logs.filter { l =>
                l != null && l.isJsonObject && {
                    val o = l.getAsJsonObject
                    o.has("tapName") && o.get("tapName").isJsonPrimitive && names.contains(o.get("tapName").getAsString)
                }
            }
        }

    /** Most run-log rows GET /tap/logs/all reads in one request. */
    val MaxTapLogRows = 5000

    /** GET /tap/logs/all: the newest `maxItems` run logs the caller sees,
      * `read(n)` reading the `n` newest run-log values in the window. A
      * caller that is not limited: `read(maxItems)` itself, `readAll` not
      * called. A limited caller ([[CapabilityCheck.isLimited]]): one read of
      * up to five times `maxItems` (at most [[MaxTapLogRows]]), then
      * [[visibleTapLogs]], cut to `maxItems`; past that bound the list is
      * short. */
    def visibleTapLogsPage(
        request: HttpServletRequest,
        maxItems: Int,
        read: Int => Seq[JsonElement],
        readAll: () => Seq[TapConfig]
    ): Seq[JsonElement] =
        if (!CapabilityCheck.isLimited(request)) read(maxItems)
        else {
            val n = math.min(5L * math.max(0, maxItems), MaxTapLogRows.toLong).toInt
            visibleTapLogs(request, read(math.max(n, maxItems)), readAll).take(math.max(0, maxItems))
        }

    /** Scope check on a loaded tap, mapped to a response: None when allowed,
      * the tap's 404 when hidden from a restricted user, 403 for an API
      * key's scope miss. */
    def scopeRefusal(request: HttpServletRequest, config: TapConfig, action: String): Option[ResponseEntity[String]] =
        try {
            CapabilityCheck.assertVisibleToWrite(request, "tap", action, CatalogOps.scopeContext(config.catalog, config.createdByKeyLabel))
            None
        } catch {
            case _: ResourceHiddenException => Some(tapNotFound(config.name))
            case e: CapabilityDeniedException => Some(PipelineAPIController.capabilityDenied(e))
        }

    private def readTap(name: String): TapConfig = TapConfigIO.read(DatrisEnvironment.current.tapTableName, name)

    /** The refusal for a tap named in a request: a restricted user's session
      * gets 404 when it is missing or outside the grants and 403 when visible
      * but `action` is not granted; an API key whose scope refuses `action`
      * on the stored tap gets the capability-denied 403
      * (plans/stories/scoped-key-read-routes.md). The tap is read only for
      * those callers. None for everyone else and for a key naming a missing
      * tap (the route answers as today). */
    def restrictedRefusal(request: HttpServletRequest, name: String, action: String): Option[ResponseEntity[String]] =
        restrictedRefusal(request, name, action, readTap)

    /** [[restrictedRefusal]] with the tap read given. */
    def restrictedRefusal(request: HttpServletRequest, name: String, action: String, read: String => TapConfig): Option[ResponseEntity[String]] =
        if (CapabilityCheck.isRestrictedSession(request))
            Option(read(name)) match {
                case None => Some(tapNotFound(name))
                case Some(t) => scopeRefusal(request, t, action)
            }
        else if (!keyCheckNeeded(request, action)) None
        else Option(read(name)).flatMap(t => keyRefusalOn(request, t, action))

    /** [[restrictedRefusal]] for routes that also serve a tap not saved yet
      * (generate / fix from the wizard): only an EXISTING tap is checked. */
    def restrictedRefusalIfExists(request: HttpServletRequest, name: String, action: String): Option[ResponseEntity[String]] =
        restrictedRefusalIfExists(request, name, action, readTap)

    /** [[restrictedRefusalIfExists]] with the tap read given. */
    def restrictedRefusalIfExists(
        request: HttpServletRequest,
        name: String,
        action: String,
        read: String => TapConfig
    ): Option[ResponseEntity[String]] =
        if (name == null || name.isEmpty) None
        else if (CapabilityCheck.isRestrictedSession(request)) Option(read(name)).flatMap(t => scopeRefusal(request, t, action))
        else if (!keyCheckNeeded(request, action)) None
        else Option(read(name)).flatMap(t => keyRefusalOn(request, t, action))

    /** Whether an API key's scope can refuse `action` on a stored tap, so
      * the tap is read only then: `read` needs a scoped read; a write is
      * decided by [[storedTapWriteRefusal]], which can refuse when the key's
      * create, update or read is scoped. */
    private def keyCheckNeeded(request: HttpServletRequest, action: String): Boolean =
        if (action == "read") CapabilityCheck.keyScopeApplies(request, "tap", "read")
        else (ai.datris.auth.CallerVisibility.TapWriteActions :+ "read").exists(a => CapabilityCheck.keyScopeApplies(request, "tap", a))

    /** An API key's scope refusal for `action` on a loaded tap (403), or
      * None. `read` checks tap read; any other action is a write and is
      * decided by the one stored-tap write rule `POST /tap` uses
      * ([[storedTapWriteRefusal]]). */
    private def keyRefusalOn(request: HttpServletRequest, t: TapConfig, action: String): Option[ResponseEntity[String]] =
        if (action == "read") PipelineAPIController.keyRefusal(request, "tap", "read", CatalogOps.scopeContext(t.catalog, t.createdByKeyLabel))
        else storedTapWriteRefusal(request, t.catalog, t.createdByKeyLabel)

    /** The one rule for an API key writing a stored tap with scope
      * (`catalog`, `owner`): [[ai.datris.auth.CallerVisibility.storedWriteDenial]]
      * with `tap:create` or `tap:update` accepted, the refusal naming
      * `update`, then `tap:read`. Used by `POST /tap` ([[saveGuardDecision]]),
      * every tap write sub-route ([[restrictedRefusal]] /
      * [[restrictedRefusalIfExists]] with a write action) and tap version
      * restore, so they cannot drift apart. */
    def storedTapWriteRefusal(request: HttpServletRequest, catalog: String, owner: String): Option[ResponseEntity[String]] =
        PipelineAPIController.storedWriteRefusal(
            request,
            "tap",
            CatalogOps.scopeContext(catalog, owner),
            ai.datris.auth.CallerVisibility.TapWriteActions,
            "update"
        )

    /** Refusal when the tap's `targetPipeline` is outside the caller's
      * scope. A restricted session: missing or outside the grants (pipeline
      * 404), visible but not runnable (403). An API key checked on loads
      * ([[ai.datris.auth.CallerVisibility.loadChecked]]: it holds a
      * `pipeline:run` capability or is limited for pipelines, the same keys
      * as upload and kill_job; owner decisions), whether or not it holds a
      * pipeline capability: 403
      * when its scope does not grant, on the stored target, `pipeline:run`
      * (when it holds any `pipeline:run`) and `pipeline:read`
      * ([[ai.datris.auth.CallerVisibility.loadDenial]]), so a key holding
      * only tap capabilities feeds no stored pipeline; a target that does
      * not exist is refused for such a key too, with a 404 naming it
      * (plans/stories/tap-runs-hold-owner-scope-enforced.md, rule 5; one WARN
      * line and one `tap/target-missing` audit row). None when no target and
      * for everyone else (keys with no `pipeline:run` that are not limited
      * for pipelines; no request), who read nothing here. */
    def targetPipelineRefusal(
        request: HttpServletRequest,
        tap: TapConfig,
        readPipeline: String => PipelineConfig = n => PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, n)
    ): Option[ResponseEntity[String]] = targetRefusal(request, tap, readPipeline, recordMissing = true)

    /** [[targetPipelineRefusal]]; `recordMissing` false leaves the record of a
      * missing target to the caller (the script upload records its own). */
    private def targetRefusal(
        request: HttpServletRequest,
        tap: TapConfig,
        readPipeline: String => PipelineConfig,
        recordMissing: Boolean
    ): Option[ResponseEntity[String]] =
        if (tap == null || tap.targetPipeline == null || tap.targetPipeline.trim.isEmpty) None
        else if (CapabilityCheck.isRestrictedSession(request))
            PipelineAPIController.refusalFor(request, tap.targetPipeline, readPipeline(tap.targetPipeline), "run")
        else
            CapabilityCheck.resolvedKey(request) match {
                case Some(rk) if ai.datris.auth.CallerVisibility.loadChecked(rk) =>
                    readPipeline(tap.targetPipeline) match {
                        case null =>
                            if (recordMissing) TapOwnerScopeReport.targetMissingRefused(request, tap)
                            Some(targetMissing(tap.targetPipeline))
                        case p =>
                            val ctx = CatalogOps.scopeContext(p.catalog, p.createdByKeyLabel)
                            ai.datris.auth.CallerVisibility.loadDenial(rk, ctx).map { action =>
                                try {
                                    CapabilityCheck.assertScope(request, "pipeline", action, ctx)
                                    PipelineAPIController.capabilityDenied(new CapabilityDeniedException("capability denied"))
                                } catch {
                                    case e: CapabilityDeniedException => PipelineAPIController.capabilityDenied(e)
                                }
                            }
                    }
                case _ => None
            }

    /** The 404 for a load-checked API key naming a target pipeline that does
      * not exist (rule 5 of plans/stories/tap-runs-hold-owner-scope-enforced.md). */
    private[api] def targetMissing(name: String): ResponseEntity[String] =
        ResponseEntity
            .status(HttpStatus.NOT_FOUND)
            .body[String](
                QueryAPIController.errorBody(
                    new DatrisException(
                        "Target pipeline '" + name + "' does not exist. An API key whose loads are checked may not name a pipeline that does not exist; " +
                            "create the pipeline before the tap."
                    )
                )
            )

    /** Rule 6 (plans/stories/tap-runs-hold-owner-scope-enforced.md): `POST
      * /tap/script` for the stored `tap`, when
      * [[TapOwnerScopeScan.scriptTargetRefused]] holds for the caller,
      * answers what the save-time target rule ([[targetPipelineRefusal]])
      * answers for its stored target, before anything is stored, and records
      * the refusal (one WARN line, one `tap/script-target-refused` audit row).
      * The target is read only for a restricted session or a key whose loads
      * are checked; a read that fails throws. A tap with no target, no stored
      * tap, and a key's target that does not exist (left to the save, rule 5)
      * are not refused here. To repoint such a tap, save it with a target in
      * scope first, then upload. */
    /** The machine field of the rule-6 answer (`"code"` in the error body):
      * the tap editor saves a changed target first only on this answer
      * (review round 1, finding 3). */
    val ScriptTargetRefusedCode = "tap_script_target_refused"

    /** `r` with `"code": ScriptTargetRefusedCode` added to its JSON body
      * (status, headers and every other field kept). */
    private def withScriptTargetCode(r: ResponseEntity[String]): ResponseEntity[String] =
        try {
            val o = com.google.gson.JsonParser.parseString(r.getBody).getAsJsonObject
            o.addProperty("code", ScriptTargetRefusedCode)
            ResponseEntity.status(r.getStatusCode).headers(r.getHeaders).body[String](o.toString)
        } catch {
            case _: Exception =>
                val o = new com.google.gson.JsonObject()
                o.addProperty("error", String.valueOf(r.getBody))
                o.addProperty("code", ScriptTargetRefusedCode)
                ResponseEntity.status(r.getStatusCode).headers(r.getHeaders).body[String](o.toString)
        }

    def scriptTargetRefusal(request: HttpServletRequest, tap: TapConfig, readPipeline: String => PipelineConfig): Option[ResponseEntity[String]] =
        if (tap == null || tap.targetPipeline == null || tap.targetPipeline.trim.isEmpty || TapOwnerScopeScan.placeholder(tap)) None
        else {
            val caller = CapabilityCheck.resolvedKey(request)
            if (!caller.exists(rk => rk != null && (rk.restrictedSession || ai.datris.auth.CallerVisibility.loadChecked(rk)))) None
            else {
                val read = readOnce(readPipeline)
                if (!TapOwnerScopeScan.scriptTargetRefused(caller, tap, read(tap.targetPipeline))) None
                else {
                    val r = targetRefusal(request, tap, read, recordMissing = false).map(withScriptTargetCode)
                    if (r.isDefined) TapOwnerScopeReport.scriptTargetRefused(request, tap)
                    r
                }
            }
        }

    /** `read` answering each name from at most one call (a throw is not kept). */
    private[api] def readOnce(read: String => PipelineConfig): String => PipelineConfig = {
        val held = new java.util.concurrent.ConcurrentHashMap[String, Option[PipelineConfig]]()
        n =>
            if (n == null) read(n)
            else {
                val hit = held.get(n)
                if (hit != null) hit.orNull
                else {
                    val p = Option(read(n))
                    held.put(n, p)
                    p.orNull
                }
            }
    }

    /** POST /tap (`saveTapInternal`), every caller, decided on `stored` (the
      * tap of that name, or null). A restricted session: the catalog rules
      * ([[catalogForSave]]) as before. An API key
      * (plans/stories/scoped-key-read-routes.md, Design 4): a stored tap is
      * written only under [[storedTapWriteRefusal]] (the rule every tap
      * write sub-route uses: 403 on `update` when the key holds neither
      * `tap:create` nor `tap:update` on it, else 403 on `tap:read` when it
      * cannot read it, naming nothing of it), and the tap as it would be
      * saved (the body's catalog, the stored owner or the caller's label)
      * must be in scope: `tap:create` for a new name (403 on `create`),
      * `tap:create` or `tap:update` over a stored one (403 on `update`).
      * Right is the config to save; keys get no catalog defaulting. Reads
      * nothing. */
    def saveGuardDecision(request: HttpServletRequest, config: TapConfig, stored: TapConfig): Either[ResponseEntity[String], TapConfig] = {
        // Every caller: a reserved catalog word is never newly assigned
        // (after a restricted session's hidden-item 404); a save keeping the
        // stored value is accepted. A catalog the rules below fill in is held
        // to the same rule.
        if (config != null) {
            RestrictedCatalogRules
                .reservedWordRefusal(
                    request,
                    "tap",
                    config.catalog,
                    stored != null,
                    if (stored == null) null else stored.catalog,
                    if (stored == null) null else stored.createdByKeyLabel
                )
                .foreach(r => return Left(r))
        }
        saveGuardDecisionScoped(request, config, stored) match {
            case Right(c) if config != null && c != null && c.catalog != config.catalog =>
                RestrictedCatalogRules.resolvedCatalogRefusal(config.catalog, c.catalog, if (stored == null) null else stored.catalog) match {
                    case Some(r) => Left(r)
                    case None => Right(c)
                }
            case other => other
        }
    }

    private def saveGuardDecisionScoped(request: HttpServletRequest, config: TapConfig, stored: TapConfig): Either[ResponseEntity[String], TapConfig] =
        if (CapabilityCheck.isRestrictedSession(request)) catalogForSave(request, config, stored)
        else
            CapabilityCheck.resolvedKey(request) match {
                case Some(rk) if config != null =>
                    import ai.datris.auth.CallerVisibility.keyOutOfScope
                    def denied(action: String, ctx: Map[String, String]): Left[ResponseEntity[String], TapConfig] =
                        try {
                            CapabilityCheck.assertScope(request, "tap", action, ctx)
                            Left(PipelineAPIController.capabilityDenied(new CapabilityDeniedException("capability denied")))
                        } catch {
                            case e: CapabilityDeniedException => Left(PipelineAPIController.capabilityDenied(e))
                        }
                    val overwrite = ai.datris.auth.CallerVisibility.TapWriteActions
                    if (stored != null) storedTapWriteRefusal(request, stored.catalog, stored.createdByKeyLabel).foreach(r => return Left(r))
                    val owner = if (stored != null) stored.createdByKeyLabel else rk.label
                    val ctx = CatalogOps.scopeContext(config.catalog, owner)
                    val acceptable = if (stored != null) overwrite else Seq("create")
                    if (acceptable.exists(a => keyOutOfScope(rk, "tap", a, ctx)) && !acceptable.exists(a => rk.grants("tap", a, ctx)))
                        denied(if (stored != null) "update" else "create", ctx)
                    else Right(config)
                case _ => Right(config)
            }

    /** Tap version restore of a DELETED tap (owner decision): the restore
      * re-creates the tap, so the caller needs what `POST /tap` needs to
      * create that tap: `tap:create` held at all (the capability `POST /tap`'s
      * route gate requires; the restore route requires only `tap:update`), and
      * in scope on the tap as re-created, its catalog with the caller as owner
      * ([[saveGuardDecision]] with no stored tap). A key is refused 403 on
      * `create` through `CapabilityCheck.assertScope` (shared wording). None
      * for full access, unrestricted sessions holding `tap:create` (every
      * role bundle that holds `tap:update`), no identity and a null request;
      * a restricted session is answered by [[saveGuardDecision]] (its catalog
      * rules), though the restore hides a deleted tap's history from it
      * first. Reads nothing. */
    def recreateRefusal(request: HttpServletRequest, config: TapConfig): Option[ResponseEntity[String]] =
        CapabilityCheck.resolvedKey(request) match {
            case Some(rk) if config != null && !rk.restrictedSession && !ai.datris.auth.CallerVisibility.holdsAny(rk, "tap", "create") =>
                val ctx = CatalogOps.scopeContext(config.catalog, rk.label)
                try {
                    CapabilityCheck.assertScope(request, "tap", "create", ctx)
                    Some(PipelineAPIController.capabilityDenied(new CapabilityDeniedException("capability denied")))
                } catch {
                    case e: CapabilityDeniedException => Some(PipelineAPIController.capabilityDenied(e))
                }
            case _ => saveGuardDecision(request, config, null).left.toOption
        }

    /** POST /tap/test (plans/stories/scoped-key-read-routes.md, rows 10 and
      * D4), before anything runs: for a restricted session and for an API key
      * whose tap read is scoped, a stored tap of the body's name must be one
      * the caller may read (a restricted session gets the tap's 404, a key
      * the capability-denied 403 on `tap:read`). The body's secret is judged
      * by the one secret rule of save, test, generate and run
      * ([[referenceRefusal]], rule 7 at site Test), which gives the same
      * answers. `secretOwner` is no longer read here and is kept for the
      * callers' signature. Nothing is read for anyone else. */
    def testRefusal(
        request: HttpServletRequest,
        body: TapConfig,
        read: String => TapConfig,
        secretOwner: String => Option[Option[String]]
    ): Option[ResponseEntity[String]] = {
        val session = CapabilityCheck.isRestrictedSession(request)
        if (body == null || !session && !CapabilityCheck.keyScopeApplies(request, "tap", "read")) return None
        val name = Option(body.name).filter(_.nonEmpty).orNull
        val stored = if (name == null) null else read(name)
        if (stored == null) None
        else if (session) scopeRefusal(request, stored, "read")
        else keyRefusalOn(request, stored, "read")
    }

    /** The owner tag of a secret of the current environment, for the
      * secret rule ([[TapReferenceRules.judge]], rules 7 and 8): None when it does not exist or its name is not a
      * safe path (the run refuses it), else its `createdByKeyLabel`. A
      * failed secret-store read throws, so the test is refused (500) rather
      * than run as if the secret did not exist. */
    private[datris] def liveSecretOwner(name: String): Option[Option[String]] = {
        val path = DatrisEnvironment.current.environment + "/" + name
        if (!SecretNames.isSafePath(path)) None
        else SecretsUtil.tryGetSecretMap(path).get.map(m => Option(m.get("createdByKeyLabel")).filter(_.nonEmpty))
    }

    /** Whether POST /tap must read the stored tap before deciding: a
      * restricted session, or an API key whose scope can refuse a tap read
      * or create ([[saveGuardDecision]]). */
    def saveGuardNeeded(request: HttpServletRequest): Boolean =
        CapabilityCheck.isRestrictedSession(request) ||
            CapabilityCheck.keyScopeApplies(request, "tap", "read") ||
            CapabilityCheck.keyScopeApplies(request, "tap", "create") ||
            CapabilityCheck.keyScopeApplies(request, "tap", "update")

    /** The stored pipeline of a name, as [[targetPipelineRefusal]] reads it
      * by default; tap version restore passes it to its guard explicitly. */
    private[api] val readPipelineForSave: String => PipelineConfig = n => PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, n)

    /** The store reads and the versioned write the tap save path
      * (`saveTapCore`) makes, so specs can drive every save check on a save
      * and on a version restore without Mongo, Vault or a script store.
      * [[ProductionSaveIO]] is what `POST /tap`, the catalog restore and the
      * version restore use; the recovery agent's tap revert uses it too.
      * `scriptExists` and `readScript` may throw; the core handles that as
      * before. `secretOwner`, `repoPathPrefix` and `repoEarlierPrefixes` serve the script
      * reference and secret rules ([[referenceRefusal]]) only. */
    private[datris] case class TapSaveIO(
        readTap: String => TapConfig,
        readPipeline: String => PipelineConfig,
        secretType: String => Option[Option[String]],
        scriptExists: TapConfig => Boolean,
        readScript: TapConfig => Option[String],
        loadAll: () => (Seq[TapConfig], Seq[PipelineConfig]),
        writeVersioned: (TapConfig, String, String) => TapConfig,
        secretOwner: String => Option[Option[String]] = n => TapAPIController.liveSecretOwner(n),
        repoPathPrefix: () => String = () => TapAPIController.liveRepoPathPrefix(),
        // The enabled repository's recorded earlier path prefixes, which rule
        // 6 counts as inside the tap script area. ProductionSaveIO passes the
        // live ones; a hand-built io (specs) that supplies its own prefix
        // counts none unless it says so, as on v1.65.0.
        repoEarlierPrefixes: () => Seq[String] = () => Nil
    )

    /** The enabled code repository's path prefix as the repository store
      * writes it ("" or ending in `/`); "" when none is enabled. */
    private[datris] def liveRepoPathPrefix(): String =
        CodeRepoConfigIO.readEnabled().map(c => TapReferenceRules.normalizePrefix(c.pathPrefix)).getOrElse("")

    /** The enabled code repository's recorded earlier path prefixes
      * ([[TapScriptOwnership.earlierOf]]); none when no repository is
      * enabled. Rule 6 counts them as inside the tap script area. */
    private[datris] def liveRepoEarlierPrefixes(): Seq[String] =
        CodeRepoConfigIO.readEnabled().map(TapScriptOwnership.earlierOf).getOrElse(Nil)

    /** `f` answering from at most one call; a throw is not kept. */
    private[api] def once[T](f: () => T): () => T = {
        val held = new java.util.concurrent.atomic.AtomicReference[Option[T]](None)
        () =>
            held.get match {
                case Some(v) => v
                case None =>
                    val v = f()
                    held.set(Some(v))
                    v
            }
    }

    /** The script reference and secret rules at `site`
      * ([[TapReferenceRules.judge]] for the request's caller): Some(refusal)
      * for the finding, else None. Every refusal under rules 5-8, and under
      * rule 3 at a version restore (what the first release reported), writes
      * one WARN line and one audit row (outcome `denied`, `enforced: true`,
      * [[TapOwnerScopeReport.referenceRefused]]). The answer is the one
      * `POST /tap/test` gives a tap the caller may not use (a restricted
      * session: the 404 of the tap named in `candidate`; an API key: the
      * shared 403 on `tap:read` through `CapabilityCheck.assertScope`), the
      * same for every reason and naming nothing of another tap, except rule 6
      * (a script outside the tap script area) for a caller that holds tap
      * read, or has no identity: a 400 naming the area
      * ([[outsideAreaRefused]]). For a limited caller the 400 is given only
      * when it may read the tap judged (the stored one, else the candidate),
      * so a hidden tap keeps the 404 / 403. A lookup a rule needs that fails
      * is thrown. */
    def referenceRefusal(
        request: HttpServletRequest,
        site: String,
        candidate: TapConfig,
        stored: TapConfig,
        lookups: TapReferenceRules.Lookups,
        ownerOnly: Boolean = false
    ): Option[ResponseEntity[String]] = {
        val caller = CapabilityCheck.resolvedKey(request)
        // Fail closed with a clear answer when a lookup the rules need fails.
        val findings =
            try TapReferenceRules.judge(caller, site, candidate, stored, lookups, ownerOnly)
            catch {
                case e: Exception =>
                    LoggerFactory
                        .getLogger(classOf[TapAPIController])
                        .warn(
                            "Tap '" + LogSafe.text(Option(candidate).map(_.name).orNull) + "': script reference and secret check failed (" +
                                e.getClass.getName + "): " + LogSafe.text(e.getMessage) + "; refused with 503"
                        )
                    return Some(referenceCheckUnavailable(Option(candidate).map(_.name).orNull))
            }
        findings.headOption.map { f =>
            // The first release logged and audited rules 5-8 and rule 3 at a
            // version restore; those rows are now the refusal's. Rule 3 at
            // save and test was refused without a row then and still is.
            if (f.rule != 3 || site == TapReferenceRules.Restore)
                TapOwnerScopeReport.referenceRefused(request, candidate.name, f.rule, site, f.reason)
            val judged = Option(stored).getOrElse(candidate)
            val plainAnswer = caller.forall(rk =>
                ai.datris.auth.CallerVisibility.holdsAny(rk, "tap", "read") &&
                    (!TapReferenceRules.limited(rk) ||
                        ai.datris.auth.CallerVisibility.mayReadStored(Some(rk), "tap", judged.catalog, judged.createdByKeyLabel))
            )
            if (f.rule == 6 && plainAnswer) outsideAreaRefused(candidate.name, f)
            else referenceRefused(request, candidate)
        }
    }

    /** Rule 7 for a `POST /tap/generate` naming no tap: `candidate` carries
      * the made-up name, the secret and the catalog
      * [[secretCatalog]] gives (no stored tap). The refusal names no tap:
      * one WARN line and one audit row with no resource name
      * ([[TapOwnerScopeReport.unnamedReferenceRefused]]); an API key gets the
      * shared 403 on `tap:read`, a restricted session the 404 of the secret
      * it may not use. A lookup that fails is the 503, naming no tap. */
    private[api] def unnamedGenerateRefusal(
        request: HttpServletRequest,
        candidate: TapConfig,
        lookups: TapReferenceRules.Lookups,
        ownerOnly: Boolean
    ): Option[ResponseEntity[String]] = {
        val caller = CapabilityCheck.resolvedKey(request)
        val findings =
            try TapReferenceRules.judge(caller, TapReferenceRules.Generate, candidate, null, lookups, ownerOnly)
            catch {
                case e: Exception =>
                    LoggerFactory
                        .getLogger(classOf[TapAPIController])
                        .warn(
                            "Tap script generation naming no tap: secret check failed (" + e.getClass.getName + "): " +
                                LogSafe.text(e.getMessage) + "; refused with 503"
                        )
                    return Some(
                        ResponseEntity
                            .status(HttpStatus.SERVICE_UNAVAILABLE)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body[String](ApiErrors.errorBody(UnnamedGenerateUnavailableMessage))
                    )
            }
        findings.headOption.map { f =>
            TapOwnerScopeReport.unnamedReferenceRefused(request, f.rule, TapReferenceRules.Generate, f.reason)
            if (CapabilityCheck.isRestrictedSession(request))
                ResponseEntity
                    .status(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body[String](ApiErrors.errorBody("Secret: " + Option(candidate.secretName).map(_.trim).getOrElse("") + " not found"))
            else referenceRefused(request, candidate)
        }
    }

    /** The 503 text of [[unnamedGenerateRefusal]]. */
    val UnnamedGenerateUnavailableMessage: String =
        "The secret check for this script generation could not be completed (a store read failed), so nothing was generated. Try again later."

    /** The catalog the secret rule (rule 7) judges a test or a script
      * generation of the tap `name` in, as a save of that tap would place it:
      * a body `catalog` the caller may not use widens nothing. No identity:
      * the body's catalog, else the stored tap's. A restricted session: the
      * catalog its save would assign ([[catalogForSave]] over `stored`), else
      * the stored tap's, else its default catalog. An API key: the body's
      * catalog when it may create or update the tap there (owner: the stored
      * tap's, else the key), else the stored tap's; null for a new tap
      * without one (the rule then judges the secret's owner alone). */
    def secretCatalog(request: HttpServletRequest, name: String, bodyCatalog: String, stored: TapConfig): String = {
        val body = Option(bodyCatalog).map(_.trim).filter(_.nonEmpty)
        val storedCatalog = Option(stored).map(_.catalog).filter(c => c != null && c.nonEmpty)
        CapabilityCheck.resolvedKey(request) match {
            case None => body.orElse(storedCatalog).orNull
            case Some(rk) if rk.restrictedSession =>
                catalogForSave(request, TapConfig(name = name, description = "", targetPipeline = null, catalog = body.orNull), stored) match {
                    case Right(c) if c.catalog != null && c.catalog.nonEmpty => c.catalog
                    case _ =>
                        storedCatalog.orElse(
                            if (stored != null) None
                            else
                                catalogForSave(request, TapConfig(name = name, description = "", targetPipeline = null), null).toOption
                                    .flatMap(c => Option(c.catalog))
                        ).orNull
                }
            case Some(rk) =>
                val owner = Option(stored).map(_.createdByKeyLabel).getOrElse(rk.label)
                body
                    .filter(c => ai.datris.auth.CallerVisibility.TapWriteActions.exists(a => rk.grants("tap", a, CatalogOps.scopeContext(c, owner))))
                    .orElse(storedCatalog)
                    .orNull
        }
    }

    /** The 503 when a store read the script reference and secret rules need
      * fails: the request is refused, nothing was run or written. */
    def referenceCheckUnavailable(tapName: String): ResponseEntity[String] =
        ResponseEntity
            .status(HttpStatus.SERVICE_UNAVAILABLE)
            .contentType(MediaType.APPLICATION_JSON)
            .body[String](ApiErrors.errorBody(referenceCheckUnavailableMessage(tapName)))

    /** The text of [[referenceCheckUnavailable]]. */
    def referenceCheckUnavailableMessage(tapName: String): String =
        "The script reference and secret check for tap '" + Option(tapName).getOrElse("") +
            "' could not be completed (a store read failed), so nothing was run or written. Try again later."

    /** The answer `POST /tap/test` gives a tap the caller may not use: a
      * restricted session the 404 of the tap named in `candidate`, an API key
      * the shared 403 on `tap:read` through `CapabilityCheck.assertScope`. */
    private[api] def referenceRefused(request: HttpServletRequest, candidate: TapConfig): ResponseEntity[String] =
        if (CapabilityCheck.isRestrictedSession(request)) tapNotFound(Option(candidate.name).getOrElse(""))
        else
            try {
                CapabilityCheck.assertScope(request, "tap", "read", Map.empty)
                PipelineAPIController.capabilityDenied(
                    new CapabilityDeniedException(
                        CapabilityCheck.resolvedKey(request).map(rk => CapabilityCheck.scopeDenialMessage(rk, "tap", "read")).getOrElse("capability denied")
                    )
                )
            } catch {
                case e: CapabilityDeniedException => PipelineAPIController.capabilityDenied(e)
            }

    /** The 400 for rule 6 given to a caller entitled to know why: the tap's
      * script is outside the tap script area (`tap-scripts/`; for a
      * repository reference, under the code repository's path prefix). */
    private[api] def outsideAreaRefused(tapName: String, f: TapReferenceRules.Finding): ResponseEntity[String] =
        ResponseEntity
            .status(HttpStatus.BAD_REQUEST)
            .contentType(MediaType.APPLICATION_JSON)
            .body[String](ApiErrors.errorBody(outsideAreaMessage(tapName, if (f.inRepository) Some(f.area) else None)))

    /** The text of [[outsideAreaRefused]]. `repoPrefix`: the code
      * repository's path prefix, for a repository reference. */
    def outsideAreaMessage(tapName: String, repoPrefix: Option[String]): String =
        repoPrefix match {
            case None =>
                "The script of tap '" + tapName + "' is outside the tap script area (" + TapReferenceRules.TapArea + "). " +
                    "Store the script again from the tap editor or through POST /api/v1/tap/script, which writes it under " +
                    TapReferenceRules.TapArea + ", then save the tap with the scriptPath it returns."
            case Some(prefix) =>
                "The script of tap '" + tapName + "' is outside the tap script area: in the code repository a tap script must sit under the path prefix '" +
                    prefix + "' or a recorded earlier path prefix (not in its pipelines/ folder), as " + TapReferenceRules.TapArea +
                    " does on built-in storage. " +
                    "Store the script again through POST /api/v1/tap/script, which writes it at the tap's own path, then save the tap."
        }

    /** Rule 2 of plans/stories/tap-save-references-in-scope.md: a request
      * names a tap only with a `tapName` that is not missing, null or blank. */
    private[api] def namesTap(tapName: String): Boolean = tapName != null && tapName.trim.nonEmpty

    /** The 400 text of a `POST /tap/review` naming no tap. */
    val ReviewNeedsTapName = "tapName is required: review applies to one named tap"

    /** Rule 4 of plans/stories/tap-save-references-in-scope.md, enforced
      * (owner ruling 2026-12-01: tap update only, tap create does not admit
      * review): the 403 for a caller of `POST /tap/review` that may not
      * update the tap `tapName` (read through `read` for an identity that is
      * not full access). A stored tap: the caller's `tap:update` must grant
      * on its catalog and owner; a tap not saved yet: the caller must hold
      * `tap:update` somewhere. The answer is the shared capability-denied
      * 403 on `update` through `CapabilityCheck.assertScope`, naming nothing
      * of the tap. None with no identity, for full access, and for a caller
      * that may update it. A restricted session's grants are checked first
      * by [[restrictedRefusalIfExists]] (its 404 for a hidden tap). */
    def reviewRefusal(request: HttpServletRequest, tapName: String, read: String => TapConfig): Option[ResponseEntity[String]] =
        CapabilityCheck.resolvedKey(request) match {
            case Some(rk) if !rk.isFullAccess =>
                val stored = if (ai.datris.auth.CallerVisibility.holdsAny(rk, "tap", "update")) read(tapName) else null
                val ctx = if (stored == null) Map.empty[String, String] else CatalogOps.scopeContext(stored.catalog, stored.createdByKeyLabel)
                val allowed =
                    if (stored == null) ai.datris.auth.CallerVisibility.holdsAny(rk, "tap", "update")
                    else rk.grants("tap", "update", ctx)
                if (allowed) None
                else
                    try {
                        CapabilityCheck.assertScope(request, "tap", "update", ctx)
                        Some(PipelineAPIController.capabilityDenied(new CapabilityDeniedException(CapabilityCheck.scopeDenialMessage(rk, "tap", "update"))))
                    } catch {
                        case e: CapabilityDeniedException => Some(PipelineAPIController.capabilityDenied(e))
                    }
            case _ => None
        }

    /** The `error` a review, generate, fix or optimize response carries when
      * the caller may not update the stored tap, which is left unchanged. */
    val StoredTapLeftUnchanged = "The stored tap was left unchanged: this caller may not update it"

    /** Whether the review, generate, fix and optimize routes may change the
      * stored `tap`: no identity, yes; a restricted session, when its grants
      * allow `tap:update` on the tap (what [[scopeRefusal]] with `update`
      * checks); any other identity, when it holds `tap:create` or
      * `tap:update` granting on the tap's catalog and owner and the stored
      * tap write rule ([[storedTapWriteRefusal]]) does not refuse it. Pure:
      * notes no denial. */
    def mayWriteStoredTap(request: HttpServletRequest, tap: TapConfig): Boolean =
        CapabilityCheck.resolvedKey(request) match {
            case None => true
            case Some(rk) => identityMayWriteStoredTap(rk, tap)
        }

    /** The identity core of [[mayWriteStoredTap]]: whether `rk` may write
      * `tap` as stored (its catalog and owner). Also decides whether a tap may
      * be handed to `rk` as its new owner ([[TapOwnerChange.decide]], with
      * `tap` carrying the new owner). Pure. */
    def identityMayWriteStoredTap(rk: ai.datris.model.ResolvedKey, tap: TapConfig): Boolean = {
        val ctx = CatalogOps.scopeContext(tap.catalog, tap.createdByKeyLabel)
        if (rk.restrictedSession) rk.grants("tap", "update", ctx)
        else
            ai.datris.auth.CallerVisibility.TapWriteActions.exists(a => rk.grants("tap", a, ctx)) &&
            ai.datris.auth.CallerVisibility.storedWriteDenial(rk, "tap", ctx, ai.datris.auth.CallerVisibility.TapWriteActions, "update").isEmpty
    }

    /** True when the route gate let `request` through only because
      * `CAPABILITY_ENFORCEMENT=log-only` (it noted a would-deny,
      * [[ai.datris.config.CapabilityInterceptor.LogOnlyWouldDenyAttr]]).
      * Log-only refuses nothing, so generate, fix and optimize then change
      * the stored tap as v1.61.0 did instead of applying
      * [[mayWriteStoredTap]], and review skips its tap update check
      * ([[reviewRefusal]]) and is answered as on v1.64.0
      * ([[reviewPassedGateOnlyInLogOnlyBefore]]). A caller that holds the
      * route's capability is not marked, so rule 1 holds for it in both
      * modes. */
    private[api] def passedGateOnlyInLogOnly(request: HttpServletRequest): Boolean =
        request != null && request.getAttribute(ai.datris.config.CapabilityInterceptor.LogOnlyWouldDenyAttr) != null

    /** For review under log-only: whether v1.64.0's gate (tap read) would
      * have passed the request only because of log-only, so the review
      * changes the stored tap as v1.61.0 did. A caller marked by today's gate
      * (tap update) that holds tap read was answered by rule 1 on v1.64.0 and
      * still is. */
    private[api] def reviewPassedGateOnlyInLogOnlyBefore(request: HttpServletRequest): Boolean =
        passedGateOnlyInLogOnly(request) && !CapabilityCheck.resolvedKey(request).exists(rk => ai.datris.auth.CallerVisibility.holdsAny(rk, "tap", "read"))

    /** `existing` (the request's audit metadata attribute: a JsonObject, or
      * anything else = none) with every key of `added` set; other keys are
      * kept, as `PipelineAPIController.renameAuditMetadata` does. */
    private[api] def mergedAuditMetadata(existing: Any, added: com.google.gson.JsonObject): com.google.gson.JsonObject = {
        val m = existing match {
            case o: com.google.gson.JsonObject => o
            case _ => new com.google.gson.JsonObject
        }
        added.entrySet().forEach(e => m.add(e.getKey, e.getValue))
        m
    }

    /** Whether the caller of `request` is held to its own tap's script file
      * (rule S4 enforced at the script upload and the catalog restore):
      * [[ai.datris.auth.CallerVisibility.heldToOwnTapScriptFile]] on the
      * request's identity. False with no identity (auth off) and for a null
      * request. The log-only exemption ([[passedGateOnlyInLogOnly]]) is
      * applied by each site on top of this. */
    private[api] def heldToOwnScriptFile(request: HttpServletRequest): Boolean =
        request != null && CapabilityCheck.resolvedKey(request).exists(ai.datris.auth.CallerVisibility.heldToOwnTapScriptFile)

    /** The 503 a held caller ([[heldToOwnScriptFile]]) gets when the stored
      * tap is a repository tap and the code repository settings cannot be
      * read, so whether its stored file is its own cannot be decided: nothing
      * is written. Names only the caller's own tap. */
    private[api] def ownScriptFileUndecided(tapName: String): ResponseEntity[String] =
        ResponseEntity
            .status(HttpStatus.SERVICE_UNAVAILABLE)
            .contentType(MediaType.APPLICATION_JSON)
            .body[String](ApiErrors.errorBody(ownScriptFileUndecidedMessage(tapName)))

    /** The answer of [[ownScriptFileUndecided]]. */
    def ownScriptFileUndecidedMessage(tapName: String): String =
        "The code repository settings could not be read, so the script of tap '" + tapName + "' was not written. Try again later."

    /** The store reads, writes, secret reads and model calls of the review,
      * generate, fix and optimize routes, so specs can drive them without
      * Mongo, Vault, a script store or a model. [[ProductionAiIO]] makes the
      * same calls the routes made inline. */
    private[api] case class TapAiIO(
        readTap: String => TapConfig,
        readScript: TapConfig => Option[String],
        write: TapConfig => Unit,
        writeVersioned: (TapConfig, String, String) => TapConfig,
        secretType: String => Option[Option[String]],
        secretOwner: String => Option[Option[String]],
        generate: (String, String, String, String, String) => TapGenerateResult,
        fix: (String, String, String, String, String, String, List[ai.datris.model.IterationRecord]) => TapFixResult,
        review: (String, String, Int, Long, String, String, List[ai.datris.model.IterationRecord]) => TapReviewResult,
        optimize: (String, String, Int, Long, String, String, List[ai.datris.model.IterationRecord]) => TapOptimizeResult
    )

    private[api] lazy val ProductionAiIO: TapAiIO = TapAiIO(
        readTap = n => TapConfigIO.read(DatrisEnvironment.current.tapTableName, n),
        readScript = t => TapCodeStore.forTap(t).readScript(t),
        write = t => { TapConfigIO.write(t); () },
        writeVersioned = (t, note, actor) => TapConfigIO.writeVersioned(t, note, actor),
        secretType = n => liveSecretType(n),
        secretOwner = n => liveSecretOwner(n),
        generate = (description, tapName, oldScriptPath, secretName, tapType) =>
            TapScriptGenerator.generate(description, tapName, oldScriptPath, secretName, tapType),
        fix = (tapName, script, diagnosis, logs, error, oldScriptPath, prior) =>
            TapScriptFixer.fix(tapName, script, diagnosis, logs, error, oldScriptPath, prior),
        review = (tapName, script, recordCount, durationMs, logs, oldScriptPath, prior) =>
            TapScriptReviewer.review(tapName, script, recordCount, durationMs, logs, oldScriptPath, prior),
        optimize = (tapName, script, recordCount, durationMs, logs, oldScriptPath, prior) =>
            TapScriptOptimizer.optimize(tapName, script, recordCount, durationMs, logs, oldScriptPath, prior)
    )

    /** The production store wiring of [[TapSaveIO]]: the same calls the save
      * path made inline. */
    private[datris] lazy val ProductionSaveIO: TapSaveIO = TapSaveIO(
        readTap = n => TapConfigIO.read(DatrisEnvironment.current.tapTableName, n),
        readPipeline = readPipelineForSave,
        secretType = n => liveSecretType(n),
        scriptExists = t => TapCodeStore.forTap(t).scriptExists(t),
        readScript = t => TapCodeStore.forTap(t).readScript(t),
        loadAll = () => loadAllForDependencies(),
        writeVersioned = (t, note, actor) => TapConfigIO.writeVersioned(t, note, actor),
        secretOwner = n => liveSecretOwner(n),
        repoPathPrefix = () => liveRepoPathPrefix(),
        repoEarlierPrefixes = () => liveRepoEarlierPrefixes()
    )

    /** The store reads and writes of the script upload (`POST /tap/script`)
      * and the storage move (`POST /tap/migrate-storage`), so specs can drive
      * them without Mongo or a script store. `storeFor(requested storage or
      * null, stored tap or null)` is the store written, resolved as the routes
      * always have: the requested storage, else the stored tap's, else the
      * tenant default. `allTaps` and `repoConfig` (the enabled code repository
      * configuration) serve the script ownership rules
      * ([[TapScriptOwnership]]) only. [[ProductionUploadIO]] makes the calls
      * the routes made inline. */
    private[datris] case class TapScriptUploadIO(
        readTap: String => TapConfig,
        allTaps: () => Seq[TapConfig],
        repoConfig: () => Option[ai.datris.model.CodeRepoConfig],
        storeFor: (String, TapConfig) => TapCodeStore,
        write: TapConfig => Unit,
        writeVersioned: (TapConfig, String, String) => TapConfig,
        loadAll: () => (Seq[TapConfig], Seq[PipelineConfig]),
        readPipeline: String => PipelineConfig
    ) {

        /** This IO with `allTaps` and `repoConfig` each read at most once. */
        def memoised: TapScriptUploadIO = copy(allTaps = once(allTaps), repoConfig = once(repoConfig))

        /** The script of a stored tap, from the store it records. */
        def readScript(t: TapConfig): Option[String] = storeFor(null, t).readScript(t)
    }

    private[datris] lazy val ProductionUploadIO: TapScriptUploadIO = TapScriptUploadIO(
        readTap = n => TapConfigIO.read(DatrisEnvironment.current.tapTableName, n),
        allTaps = () => readableTaps("Script upload target check"),
        repoConfig = () => CodeRepoConfigIO.readEnabled(),
        storeFor = (storage, existing) =>
            if (storage != null && storage.nonEmpty) TapCodeStore.forStorage(storage)
            else if (existing != null) TapCodeStore.forTap(existing)
            else TapCodeStore.forStorage(null),
        write = t => { TapConfigIO.write(t); () },
        writeVersioned = (t, note, actor) => TapConfigIO.writeVersioned(t, note, actor),
        loadAll = () => loadAllForDependencies(),
        readPipeline = readPipelineForSave
    )

    /** The refusal of rule S2 (plans/stories/tap-script-store-writes-and-deletes-in-scope.md):
      * Some when writing `tapName`'s script with `store` would put it, with
      * no repository reference of this tap to write over (`prior` null or not
      * a repository reference), at a repository path that a stored tap of
      * another name currently runs from. Then nothing may be written: 409 for
      * an unrestricted caller; for a limited caller the answer the script
      * reference rule gives ([[referenceRefused]]), naming nothing of the
      * other tap. Reads the repository configuration and the tap listing only
      * for such a write. A write over this tap's own repository reference is
      * judged here for no caller; for a caller held to its own tap's script
      * file see [[sharedFileUploadRefusal]]. */
    private[api] def uploadTargetRefusal(
        request: HttpServletRequest,
        tapName: String,
        store: TapCodeStore,
        prior: TapConfig,
        io: TapScriptUploadIO
    ): Option[ResponseEntity[String]] = {
        val writesOverOwnReference =
            prior != null && prior.scriptStorage == "github" && prior.scriptRepoPath != null && prior.scriptRepoPath.nonEmpty
        if (store == null || store.storage != "github" || writesOverOwnReference) None
        else {
            val target = io.repoConfig().flatMap(cfg => scala.util.Try(GithubCodeStore.scriptRepoPath(tapName, cfg)).toOption)
            target.filter(p => TapScriptOwnership.uploadTargetTaken(tapName, p, io.allTaps())).map(_ => targetTakenAnswer(request, tapName))
        }
    }

    /** The answer of a rule S2 refusal: for a limited caller the answer the
      * script reference rule gives ([[referenceRefused]]), naming nothing of
      * the other tap; for any other caller (one that may read every tap) a
      * 409 saying another tap runs its script from the file. */
    private def targetTakenAnswer(request: HttpServletRequest, tapName: String): ResponseEntity[String] =
        if (CapabilityCheck.isLimited(request))
            referenceRefused(request, TapConfig(name = tapName, description = null, targetPipeline = null))
        else
            ResponseEntity
                .status(HttpStatus.CONFLICT)
                .contentType(MediaType.APPLICATION_JSON)
                .body[String](
                    ApiErrors.errorBody(
                        "The script of tap '" + tapName + "' cannot be stored at its code repository path: another tap runs its script " +
                            "from that file, and storing it would replace that script. Use another tap name."
                    )
                )

    /** Rule S2 for a caller held to its own tap's script file
      * ([[heldToOwnScriptFile]]) when the stored repository tap `existing`
      * already has a repository reference that `store` writes over: Some when
      * that stored path (the file the store writes), normalised, is also the
      * current repository script of a stored tap of another name
      * ([[TapScriptOwnership.uploadTargetTaken]]). Then nothing may be
      * written: the answer [[uploadTargetRefusal]] gives the same caller,
      * with one log line and one audit row
      * ([[TapOwnerScopeReport.scriptStoreRefused]], rule S2, site "script").
      * When the tap listing cannot be read, the 503 of [[tapListingUndecided]]
      * and nothing is written. Never for any other caller, and never when the
      * route gate passed the request only under log-only capability mode
      * ([[passedGateOnlyInLogOnly]]). Reads the tap listing only for such a
      * write. */
    private[api] def sharedFileUploadRefusal(
        request: HttpServletRequest,
        tapName: String,
        store: TapCodeStore,
        existing: TapConfig,
        io: TapScriptUploadIO
    ): Option[ResponseEntity[String]] = {
        val writesAtStoredPath = store != null && store.storage == "github" && existing != null && existing.scriptStorage == "github" &&
            existing.scriptRepoPath != null && existing.scriptRepoPath.nonEmpty
        if (!writesAtStoredPath || !heldToOwnScriptFile(request) || passedGateOnlyInLogOnly(request)) None
        else {
            val taps = scala.util.Try(io.allTaps()) match {
                case scala.util.Success(t) => t
                case scala.util.Failure(e) =>
                    uploadLogger.warn(
                        "Script upload for tap '" + LogSafe.text(tapName) + "' not written: the tap list could not be read (" +
                            LogSafe.text(e.getClass.getSimpleName) + ")"
                    )
                    return Some(tapListingUndecided(tapName))
            }
            if (!TapScriptOwnership.uploadTargetTaken(tapName, existing.scriptRepoPath, taps)) None
            else {
                TapOwnerScopeReport.scriptStoreRefused(
                    request,
                    tapName,
                    "S2",
                    "script",
                    "a script upload by a caller whose tap access is limited to a catalog or to what it created was refused: the tap's code repository " +
                        "script file is also the current script of another tap"
                )
                Some(targetTakenAnswer(request, tapName))
            }
        }
    }

    /** The 503 a held caller ([[heldToOwnScriptFile]]) gets when the tap
      * listing cannot be read, so whether another tap runs from the file
      * cannot be decided: nothing is written. Names only the caller's own tap. */
    private[api] def tapListingUndecided(tapName: String): ResponseEntity[String] =
        ResponseEntity
            .status(HttpStatus.SERVICE_UNAVAILABLE)
            .contentType(MediaType.APPLICATION_JSON)
            .body[String](ApiErrors.errorBody(tapListingUndecidedMessage(tapName)))

    /** The answer of [[tapListingUndecided]]. */
    def tapListingUndecidedMessage(tapName: String): String =
        "The list of taps could not be read, so the script of tap '" + tapName + "' was not written. Try again later."

    /** Rule S4 for a caller held to its own tap's script file
      * ([[heldToOwnScriptFile]]): Some when `store` would write the script of
      * the stored repository tap `existing` at its stored path and that path
      * is not the tap's own file ([[TapScriptOwnership.ownRepo]] under the
      * current or a recorded earlier prefix). Then nothing may be written:
      * 409 telling the caller to ask an administrator to move the script to
      * the tap's own path, naming no path and no other tap, with one log line
      * and one audit row ([[TapOwnerScopeReport.scriptStoreRefused]]). When
      * the repository configuration cannot be read, the answer is the 503 of
      * [[ownScriptFileUndecided]] and nothing is written. Never for any other
      * caller (reported after the write, as before), and never when the route
      * gate passed the request only under log-only capability mode
      * ([[passedGateOnlyInLogOnly]]), which refuses nothing. Reads the
      * repository configuration only for such a write. */
    private[api] def notOwnUploadRefusal(
        request: HttpServletRequest,
        tapName: String,
        store: TapCodeStore,
        existing: TapConfig,
        io: TapScriptUploadIO
    ): Option[ResponseEntity[String]] = {
        val writesAtStoredPath = store != null && store.storage == "github" && existing != null && existing.scriptStorage == "github" &&
            existing.scriptRepoPath != null && existing.scriptRepoPath.nonEmpty
        if (!writesAtStoredPath || !heldToOwnScriptFile(request) || passedGateOnlyInLogOnly(request)) None
        else {
            val cfg = scala.util.Try(io.repoConfig()) match {
                case scala.util.Success(c) => c
                case scala.util.Failure(e) =>
                    uploadLogger.warn(
                        "Script upload for tap '" + LogSafe.text(tapName) + "' not written: the code repository settings could not be read (" +
                            LogSafe.text(e.getClass.getSimpleName) + ")"
                    )
                    return Some(ownScriptFileUndecided(tapName))
            }
            val notOwn = cfg.exists(c => !TapScriptOwnership.ownRepo(tapName, existing.scriptRepoPath, TapScriptOwnership.prefixesOf(c)))
            if (!notOwn) None
            else {
                TapOwnerScopeReport.scriptStoreRefused(
                    request,
                    tapName,
                    "S4",
                    "script",
                    "a script upload by a caller whose tap access is limited to a catalog or to what it created was refused: the tap's stored code repository path " +
                        "is not the tap's own script file"
                )
                Some(
                    ResponseEntity
                        .status(HttpStatus.CONFLICT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body[String](ApiErrors.errorBody(notOwnUploadMessage(tapName)))
                )
            }
        }
    }

    /** The answer of [[notOwnUploadRefusal]]: names only the caller's own tap. */
    def notOwnUploadMessage(tapName: String): String =
        "The script of tap '" + tapName + "' is stored in the code repository at a file that is not this tap's own script file, " +
            "so it cannot be updated by a user or key whose tap access is limited to a catalog or to what it created; nothing was written. " +
            "Ask an administrator to move the script to the tap's own path (for example by moving it to built-in storage and back)."

    /** Rules S4 and S5, reported only: after the script upload stored a
      * script for `tapName`. S4: a stored repository tap whose stored path is
      * not its own file was written at that path (`existing` the stored tap).
      * S5: a script stored under a name with no stored tap by an API key
      * holding no tap create. Never throws; reads the repository
      * configuration only for S4. */
    private[api] def reportScriptStore(
        request: HttpServletRequest,
        tapName: String,
        existing: TapConfig,
        stored: StoredScript,
        io: TapScriptUploadIO
    ): Unit =
        try {
            if (existing != null) {
                val repoWrite = stored != null && stored.storage == "github" && existing.scriptStorage == "github" &&
                    existing.scriptRepoPath != null && existing.scriptRepoPath.nonEmpty && stored.scriptRepoPath == existing.scriptRepoPath
                if (repoWrite) {
                    val own = io.repoConfig().exists(cfg => TapScriptOwnership.ownRepo(tapName, existing.scriptRepoPath, TapScriptOwnership.prefixesOf(cfg)))
                    if (!own)
                        TapOwnerScopeReport.scriptStoreWouldChange(
                            request,
                            tapName,
                            "S4",
                            "script",
                            "a script was stored at the tap's stored code repository path, which is not the tap's own script file",
                            "A later release stores this tap's next script upload at its own path and points the tap at it; the earlier file is " +
                                "left in place. In this release such an upload goes ahead for an unrestricted caller and is refused for a user or key " +
                                "limited to a catalog or to what it created; `datris doctor` lists such taps under tap.references (reported once a day)."
                        )
                }
            } else
                CapabilityCheck.resolvedKey(request).foreach { rk =>
                    if (!rk.restrictedSession && !ai.datris.auth.CallerVisibility.holdsAny(rk, "tap", "create"))
                        TapOwnerScopeReport.scriptStoreWouldChange(
                            request,
                            tapName,
                            "S5",
                            "script",
                            "a script was stored under a name with no stored tap by a caller that holds no tap create",
                            "A later release refuses this for such a caller; store scripts as a user or key that may create the tap. " +
                                "Nothing is refused in this release (reported once a day)."
                        )
                }
        } catch {
            case e: Exception if scala.util.control.NonFatal(e) =>
                uploadLogger.debug("Script store report skipped for '" + LogSafe.text(tapName) + "': " + e.getMessage)
        }

    private val uploadLogger: Logger = LoggerFactory.getLogger("ai.datris.api.TapAPIController")

    /** The script step of a tap delete (rule S1): the tap's script file is
      * deleted, unless it was hand-edited (`deleteUnlessEdited`), only when
      * it is the tap's own file, or a built-in script written under a name no
      * stored tap has, and no other stored tap uses it
      * ([[TapScriptOwnership.deletePlan]]); otherwise it is left in place and
      * the one warning [[TapScriptOwnership.KeptWarning]] is returned. A tap
      * with no script reference deletes nothing and warns nothing. */
    private[datris] def deleteTapScript(existing: TapConfig, store: TapCodeStore, lookups: TapScriptOwnership.Lookups): Seq[String] =
        if (existing == null) Nil
        else {
            val ref = ScriptRef.of(existing)
            val path = if (ref.storage == "github") ref.scriptRepoPath else ref.scriptPath
            if (path == null || path.isEmpty) Nil
            else
                TapScriptOwnership.deletePlan(ref, lookups) match {
                    case TapScriptOwnership.Keep => Seq(TapScriptOwnership.KeptWarning)
                    case TapScriptOwnership.Delete => store.deleteUnlessEdited(existing).toSeq
                }
        }

    /** A tap version restore through the save path: the live tap the
      * restore decided on (null when deleted) and the version restored. */
    case class RestoreOf(live: TapConfig, version: Int)

    /** 409 when the tap changed while a version restore was being checked:
      * nothing was restored. */
    def restoreConflict(name: String): ResponseEntity[String] =
        ResponseEntity
            .status(HttpStatus.CONFLICT)
            .contentType(MediaType.APPLICATION_JSON)
            .body[String](ApiErrors.errorBody("Tap '" + name + "' changed while it was being restored; nothing was restored. Try again."))

    /** The store reads and the write of `POST /tap/owner`, so specs can drive
      * the route without Mongo or Vault. `writeVersioned` is never called by
      * this route: changing a tap's owner writes no tap version.
      * [[ProductionOwnerChangeIO]] makes the live calls. */
    private[datris] case class TapOwnerChangeIO(
        readTap: String => TapConfig,
        write: TapConfig => Unit,
        findUser: String => Option[ai.datris.model.User],
        keyByLabel: String => Option[ai.datris.model.ResolvedKey],
        readPipeline: String => PipelineConfig,
        secretOwner: String => Option[Option[String]],
        writeVersioned: (TapConfig, String, String) => TapConfig,
        // The author of the tap's last script change ([[TapLastEditor]]);
        // None: none. May throw. Read only for a tap whose last run used the
        // callback, while API keys are on, and only for a tap with no recorded
        // script author (a recorded one is read from the tap, TapScriptAuthor).
        lastEditor: String => List[String] = _ => Nil,
        // What the last-script-editor lookup found; null: derived from `lastEditor`.
        authorOutcome: String => TapLastEditor.Outcome = null
    )

    private[datris] lazy val ProductionOwnerChangeIO: TapOwnerChangeIO = TapOwnerChangeIO(
        readTap = n => TapConfigIO.read(DatrisEnvironment.current.tapTableName, n),
        write = t => { TapConfigIO.write(t); () },
        findUser = n => UserStore.find(n),
        keyByLabel = l => APIKeyValidator.resolveByLabel(l),
        readPipeline = readPipelineForSave,
        secretOwner = n => liveSecretOwner(n),
        writeVersioned = (t, note, actor) => TapConfigIO.writeVersioned(t, note, actor),
        lastEditor = n => TapLastEditor.live.lastScriptAuthors(n),
        authorOutcome = n => TapLastEditor.live.outcome(n)
    )

    /** The one refusal of `POST /tap/owner` for a caller that is neither an
      * administrator session nor a full-access API key. Names nothing. */
    val OwnerChangeRefusal = "Changing a tap's owner needs an administrator or a full-access API key"

    /** Whether the caller of `POST /tap/owner` may change a tap's owner: an
      * administrator session or a full-access key (a scoped wildcard is
      * not), or no identity at all (user sign-in and API keys both off, as on
      * every route of such an install). Reads nothing. */
    def mayChangeTapOwner(request: HttpServletRequest): Boolean =
        CapabilityCheck.resolvedKey(request).forall(_.isFullAccess)

    /** 409 when the tap moved to another catalog or was pointed at another
      * pipeline while its owner was being changed: nothing was changed. */
    def ownerChangeConflict(name: String): ResponseEntity[String] =
        ResponseEntity
            .status(HttpStatus.CONFLICT)
            .contentType(MediaType.APPLICATION_JSON)
            .body[String](ApiErrors.errorBody("Tap '" + name + "' changed while its owner was being changed; nothing was changed. Try again."))

    /** The 409 of a save of an existing tap that finds, under the tap's lock
      * just before it writes, that the tap it read was deleted (or deleted and
      * created again) meanwhile: nothing is written
      * (plans/stories/tap-writes-serialised.md, lead ruling 4). */
    def tapReplacedDuringSave(name: String): ResponseEntity[String] =
        ResponseEntity
            .status(HttpStatus.CONFLICT)
            .contentType(MediaType.APPLICATION_JSON)
            .body[String](
                ApiErrors.errorBody(
                    "Tap '" + name + "' was deleted or replaced while the save was in progress; nothing was saved. Reload the tap and save again."
                )
            )

    /** The rows `DELETE /tap` removes under the tap's lock (plans/stories/tap-definition-writes-serialised.md,
      * N6), in one locked block: the definition versions, the incremental
      * state row and the document. A save or a run status write of the same
      * tap waits for all three, then finds the tap gone; no version row
      * survives a delete. Takes the tap's lock itself (reentrant, so the
      * route's own lock around it is the same lock). A failing version or
      * state delete is logged and the rest goes ahead; a failing document
      * delete throws. Some(the script paths the deleted versions pinned, for
      * the cleanup the caller runs after the lock), None when the versions
      * could not be deleted. */
    def deleteTapRows(
        name: String,
        deleteVersions: String => Seq[String],
        deleteState: String => Unit,
        deleteDoc: String => Unit
    ): Option[Seq[String]] =
        TapConfigIO.withTapLock(name) {
            val paths =
                try Some(deleteVersions(name))
                catch { case ex: Exception => companionLogger.warn("Tap version cleanup failed for " + name + ": " + ex.getMessage); None }
            try deleteState(name)
            catch { case ex: Exception => companionLogger.warn("Tap state cleanup failed for " + name + ": " + ex.getMessage) }
            deleteDoc(name)
            paths
        }

    /** The 409 of a create that finds, under the tap's lock just before it
      * writes, a tap of that name stored meanwhile (another create won):
      * nothing is written (plans/stories/tap-definition-writes-serialised.md,
      * Decision 4). */
    def tapCreatedDuringSave(name: String): ResponseEntity[String] =
        ResponseEntity
            .status(HttpStatus.CONFLICT)
            .contentType(MediaType.APPLICATION_JSON)
            .body[String](
                ApiErrors.errorBody(
                    "Tap '" + name + "' could not be created: a tap named " + name +
                        " was created while this save was in progress; nothing was saved. Reload the tap and save again."
                )
            )

    /** True when the tap re-read under its lock (`fresh`) is in another
      * catalog or has another owner than the copy a writer decided its access
      * rules on (`decidedOn`): the writer must not write it (whole-branch
      * review A2). Pure; no read. */
    def accessChanged(decidedOn: TapConfig, fresh: TapConfig): Boolean =
        decidedOn != null && fresh != null && (fresh.catalog != decidedOn.catalog || fresh.createdByKeyLabel != decidedOn.createdByKeyLabel)

    /** True when `a` and `b` run the same script reference: kind, endpoint,
      * storage, object path, repository path and commit. Pure. */
    def sameScriptReference(a: TapConfig, b: TapConfig): Boolean =
        a != null && b != null && a.isHttp == b.isHttp && a.endpointUrl == b.endpointUrl && a.scriptStorage == b.scriptStorage &&
            a.scriptPath == b.scriptPath && a.scriptRepoPath == b.scriptRepoPath && a.scriptCommitSha == b.scriptCommitSha

    /** The 409 of a write that, under the tap's lock, kept finding the tap's
      * script changed by another writer and gave up, or found it moved to another catalog or given another owner
      * (whole-branch review A2): nothing is written. */
    def tapChangedDuringWrite(name: String): ResponseEntity[String] =
        ResponseEntity
            .status(HttpStatus.CONFLICT)
            .contentType(MediaType.APPLICATION_JSON)
            .body[String](ApiErrors.errorBody("Tap '" + name + "' kept changing while it was being saved; nothing was saved. Try again."))

    /** POST /tap catalog rules for a restricted user's session (no-op for
      * everyone else); see [[RestrictedCatalogRules.catalogForSave]]. */
    def catalogForSave(request: HttpServletRequest, config: TapConfig, existing: TapConfig): Either[ResponseEntity[String], TapConfig] =
        RestrictedCatalogRules.catalogForSave(
            request,
            "tap",
            config.catalog,
            existing != null,
            if (existing == null) null else existing.catalog,
            if (existing == null) null else existing.createdByKeyLabel,
            tapNotFound(config.name)
        ).right.map {
            case Some(c) if c != config.catalog => config.copy(catalog = c)
            case _ => config
        }

    /** Some(message) when the tap's secretName names a server-managed secret
      * (SecretNames.ServerManaged); checked on save. TapScriptRunner refuses
      * the same at run time for taps saved before this check. */
    private[api] def serverManagedSecretProblem(tap: TapConfig): Option[String] =
        Option(tap.secretName).flatMap(SecretNames.referenceProblem)

    /** Some(message) when the tap may not be saved with its secretName: a
      * server-managed or unsafe name (always, whatever the scope), or — when
      * `enforced` — a secret not tagged `_type=tap`. `typeOf(secretName)`:
      * outer None = the secret does not exist (left to the run-time
      * missing-secret error), inner Option = its stored `_type`. Applies to
      * script and HTTP taps alike (endpoint_token lives in the same secret). */
    def tapSecretSaveProblem(tap: TapConfig, typeOf: String => Option[Option[String]], enforced: Boolean): Option[String] =
        serverManagedSecretProblem(tap).orElse {
            val name = tap.secretName
            if (name == null || name.trim.isEmpty) None
            else typeOf(name).flatMap(storedType => SecretNames.tapSecretProblem(tap.name, name, storedType, enforced))
        }

    /** The stored `_type` of a secret in the current environment: None when
      * it does not exist, Some(None) when it has no `_type`. A failed read
      * throws (the save fails closed) rather than passing as "absent". */
    private[datris] def liveSecretType(name: String): Option[Option[String]] =
        SecretsUtil.tryGetSecretMap(DatrisEnvironment.current.environment + "/" + name).get.map(m => Option(m.get("_type")))

    /** The refusal `POST /tap` returns for the tap's `dependsOn`, or None.
      * `catalogTaps` = the stored taps of the tap's catalog; a stored copy of
      * the incoming tap is replaced by it before the cycle check. 400 for a
      * name that is not a tap of the catalog (or the tap itself); 409 with
      * `cycle` when the declared list closes a dependency cycle. An absent or
      * empty `dependsOn` always passes. */
    def dependencySaveProblem(tap: TapConfig, catalogTaps: Seq[TapConfig]): Option[ResponseEntity[String]] = {
        if (tap.dependsOn == null || tap.dependsOn.isEmpty) return None
        if (tap.dependsOn.asScala.exists(n => n == null || n.trim.isEmpty)) {
            val o = new com.google.gson.JsonObject
            o.addProperty("error", "dependsOn may not contain blank tap names; send [] to declare that the tap reads no other tap")
            return Some(ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON).body[String](o.toString))
        }
        val others = catalogTaps.filter(t => t != null && t.name != tap.name)
        TapDependencies.validate(tap, others) match {
            case Left(msg) =>
                val o = new com.google.gson.JsonObject
                o.addProperty("error", msg)
                return Some(ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON).body[String](o.toString))
            case Right(_) =>
        }
        TapDependencies.cycles(others :+ tap).find(_.contains(tap.name)).map { cyc =>
            val o = new com.google.gson.JsonObject
            o.addProperty(
                "error",
                "dependsOn of tap '" + tap.name + "' closes a dependency cycle: " + cyc.mkString(", ") +
                    ". Remove one of these dependencies (an explicit dependsOn of [] overrides the inferred list)."
            )
            val arr = new com.google.gson.JsonArray
            cyc.foreach(n => arr.add(n))
            o.add("cycle", arr)
            ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON).body[String](o.toString)
        }
    }

    /** The tap as stored: any incoming `inferredDependsOn` is discarded and
      * replaced by `TapDependencies.infer` over `script` (None, e.g. an HTTP
      * tap or no script yet -> null; nothing inferred -> null). The explicit
      * `dependsOn` is left as sent. */
    def stampInferredDependsOn(
        tap: TapConfig,
        script: Option[String],
        pipelines: Seq[PipelineConfig],
        taps: Seq[TapConfig]
    ): TapConfig = {
        val inferred = script.map(s => TapDependencies.infer(s, pipelines, taps, tap))
        // A script that was read but reads no other tap stamps [] (analysed,
        // nothing found), so it is not re-analysed by the lazy backfill.
        tap.copy(inferredDependsOn = inferred.map(l => new java.util.ArrayList[String](l.asJava): java.util.List[String]).orNull)
    }

    private val depLogger: Logger = LoggerFactory.getLogger("ai.datris.api.TapDependencies")

    /** Every tap and pipeline for dependency validation and inference,
      * skipping any document that fails to parse so one bad config cannot
      * block a tap save. */
    private[datris] def loadAllForDependencies(): (Seq[TapConfig], Seq[PipelineConfig]) = {
        val env = DatrisEnvironment.current
        val taps = readableTaps("Dependency check")
        val pipelines = NoSQLDbUtil.getItemsKeysByKeyName(env.pipelineTableName, "name").flatMap { n =>
            try Option(PipelineConfigIO.read(env.pipelineTableName, n))
            catch { case e: Exception => depLogger.warn("Dependency check: skipping unreadable pipeline '" + n + "': " + e.getMessage); None }
        }
        (taps, pipelines)
    }

    /** Every stored tap of the current environment, skipping (with a WARN
      * line naming `what`) any document that fails to parse. */
    private[datris] def readableTaps(what: String): Seq[TapConfig] = {
        val env = DatrisEnvironment.current
        NoSQLDbUtil.getItemsKeysByKeyName(env.tapTableName, "name").flatMap { n =>
            try Option(TapConfigIO.read(env.tapTableName, n))
            catch { case e: Exception => depLogger.warn(what + ": skipping unreadable tap '" + n + "': " + e.getMessage); None }
        }
    }

    /** Lazy backfill for taps saved before dependencies existed: when
      * `TapDependencies.needsBackfill(t)`, infer from `script` (read by the
      * caller; None = unreadable, left unstamped and retried next time) and
      * persist only `inferredDependsOn` on a fresh read of the tap. Returns
      * the tap as it should be shown. Never throws. */
    private[datris] def backfillInferred(
        t: TapConfig,
        script: Option[String],
        taps: Seq[TapConfig],
        pipelines: Seq[PipelineConfig]
    ): TapConfig = {
        if (!TapDependencies.needsBackfill(t) || script.isEmpty) return t
        try {
            val stamped = stampInferredDependsOn(t, script, pipelines, taps)
            // No version bump (like run-status writes): only the stamp is
            // copied onto the tap read under its lock, and only while the
            // script reference is the one that was analysed.
            TapConfigIO.updateStored(t.name) { fresh =>
                if (
                    fresh.inferredDependsOn == null && fresh.scriptPath == t.scriptPath &&
                    fresh.scriptRepoPath == t.scriptRepoPath && fresh.scriptCommitSha == t.scriptCommitSha
                ) fresh.copy(inferredDependsOn = stamped.inferredDependsOn)
                else fresh
            }
            stamped
        } catch {
            case e: Exception =>
                depLogger.warn("Dependency backfill failed for tap '" + t.name + "': " + e.getMessage)
                t
        }
    }

    /** Script text for the backfill; None (logged) when it cannot be read. */
    private[datris] def readScriptForBackfill(t: TapConfig): Option[String] =
        try TapCodeStore.forTap(t).readScript(t)
        catch {
            case e: Exception =>
                depLogger.warn("Dependency backfill: script of tap '" + t.name + "' unreadable: " + e.getMessage)
                None
        }

    // mode=test response caps `records` to this many rows. The UI's preview already
    // slices to 20 (tap-run.component.ts), so this matches without losing display
    // fidelity, and prevents large taps from bloating agent context.
    private val testRecordSampleSize = 20

    /** Ceiling on the `records` a test response carries when the caller asks
      * for a larger preview (a higher `limit` on propose_pipeline_schema, or
      * the Assistant card's "Pull more rows"): keeps the body bounded however
      * high `testLimit` goes. */
    private[datris] val maxTestPreviewRecords = 500

    /** The `/tap/run` body for a `reuseLastTest` request answered from `held`:
      * the usual test response (records cut to `testPreviewSize(testLimit)`)
      * plus `reused: true` and `testedAt`. No logs, no tokens: nothing ran. */
    /** The `targetPipeline` a run's answer reports: the pipeline its rows
      * were loaded into ([[TapScriptResult.loadedInto]], the renamed pipeline
      * when the run followed a rename of its target), else the tap's target. */
    private[api] def reportedTarget(tap: TapConfig, result: TapScriptResult): String =
        Option(result).flatMap(r => Option(r.loadedInto)).getOrElse(tap.targetPipeline)

    private[api] def reusedTestResponse(tap: TapConfig, held: TapTestPreviewCache.Held, testLimit: Int): java.util.Map[String, Any] = {
        val size = testPreviewSize(testLimit)
        val cut = held.records.size() > size
        val records = new com.google.gson.JsonArray()
        (0 until math.min(size, held.records.size())).foreach(i => records.add(held.records.get(i).deepCopy()))
        val response = new java.util.HashMap[String, Any]()
        response.put("tap", tap.name)
        response.put("description", tap.description)
        response.put("status", "success")
        response.put("mode", "test")
        response.put("targetPipeline", tap.targetPipeline)
        response.put("persisted", java.lang.Boolean.FALSE)
        response.put("persistedReason", "test_mode")
        response.put("records", records)
        if (cut || held.recordsTruncated) response.put("recordsTruncated", java.lang.Boolean.TRUE)
        response.put("recordCount", Integer.valueOf(held.recordCount))
        response.put("dataType", held.dataType)
        response.put("columns", held.columns)
        response.put("reused", java.lang.Boolean.TRUE)
        response.put("testedAt", java.time.Instant.ofEpochMilli(held.capturedAtMs).toString)
        response
    }

    /** After a `mode=test` run: hold its preview for a later `reuseLastTest`
      * request only when it passed with a non-empty array preview and no
      * `params` were sent. Anything else drops the held entry: a failed test no
      * longer vouches for the stored script, an empty test must not be
      * answered with older rows, and a parameterised test's rows must never
      * feed a later plain proposal. `scriptId` is the identity captured before
      * the run; None (unreadable script) holds nothing. */
    private[api] def holdTestPreview(
        cache: TapTestPreviewCache,
        tap: TapConfig,
        result: TapScriptResult,
        preview: JsonElement,
        previewTruncated: Boolean,
        testLimit: Int,
        paramsSent: Boolean,
        scriptId: Option[String],
        tester: Option[ai.datris.model.ResolvedKey] = None
    ): Unit =
        preview match {
            case arr: com.google.gson.JsonArray if result.error == null && !paramsSent && arr.size() > 0 && scriptId.isDefined =>
                cache.put(
                    tap,
                    records = arr,
                    columns = result.columns,
                    recordCount = result.recordCount,
                    recordsTruncated = previewTruncated,
                    testLimit = testLimit,
                    dataType = result.dataType,
                    scriptId = scriptId,
                    tester = tester,
                    usedCallback = result.usedCallback
                )
            case _ => cache.drop(tap.name)
        }

    /** Whether a `/tap/run` request may answer from the tap's held last test
      * preview ([[ai.datris.util.TapTestPreviewCache]]). Only `mode=test`
      * honours it — a production run always runs the tap. `bodyReuseLastTest`
      * is `body.get("reuseLastTest")`: Boolean true or the string "true". */
    private[api] def resolveReuseLastTest(mode: String, bodyReuseLastTest: Any): Boolean = {
        if (mode == null || mode.toLowerCase != "test") return false
        bodyReuseLastTest match {
            case b: java.lang.Boolean => b.booleanValue()
            case s: String => s.trim.equalsIgnoreCase("true")
            case _ => false
        }
    }

    /** The reuse gate of `POST /tap/run`: the request asks for reuse
      * ([[resolveReuseLastTest]]) and sends no `params` (held rows come from an
      * unparameterised test, so a parameterised request always runs the tap). */
    private[api] def reuseCandidate(mode: String, bodyReuseLastTest: Any, params: Map[String, String]): Boolean =
        resolveReuseLastTest(mode, bodyReuseLastTest) && (params == null || params.isEmpty)

    /** How many staged records a test response returns: the requested
      * `testLimit` when positive (clamped to [[maxTestPreviewRecords]]),
      * else the default [[testRecordSampleSize]] — an unlimited test
      * (`testLimit` 0) still previews only the default 20. */
    private[datris] def testPreviewSize(testLimit: Int): Int =
        if (testLimit > 0) math.min(testLimit, maxTestPreviewRecords) else testRecordSampleSize

    // Server-side debounce for /tap/run with mode=run. Prevents duplicate pushes when
    // an agent emits parallel tool_use blocks, when a UI button is rapidly clicked,
    // or when MCP transport retries fire concurrent requests. Keyed by tenant + tap
    // name; mode=test bypasses the debounce since previewing has no side-effects.
    private val runDebounceWindowMs: Long = 5000L
    private val recentRunStarts: java.util.concurrent.ConcurrentHashMap[String, java.lang.Long] =
        new java.util.concurrent.ConcurrentHashMap[String, java.lang.Long]()

    /** Body of `GET /tap/generate/status`. Inactive is exactly `{active: false}`;
      * active carries phase/attempt/elapsed plus the CodeGen `provider`/`model`. */
    private[api] def generateStatusBody(
        p: Option[TapGenerationProgress.Progress],
        nowMs: Long
    ): java.util.Map[String, Any] = {
        val response = new java.util.LinkedHashMap[String, Any]()
        p match {
            case Some(p) =>
                response.put("active", java.lang.Boolean.TRUE)
                response.put("phase", p.phase)
                response.put("attempt", Integer.valueOf(p.attempt))
                response.put("elapsedSeconds", java.lang.Long.valueOf((nowMs - p.startedAtMs) / 1000))
                response.put("phaseElapsedSeconds", java.lang.Long.valueOf((nowMs - p.phaseStartedAtMs) / 1000))
                response.put("provider", p.provider)
                response.put("model", p.model)
            case None =>
                response.put("active", java.lang.Boolean.FALSE)
        }
        response
    }

    /** The current time in the configured date format and timezone (the
      * format every `last*RunTime` field is stored in). */
    private[datris] def nowStamp(): String = {
        val sdf = new java.text.SimpleDateFormat(DatrisEnvironment.current.dateFormat)
        sdf.setTimeZone(java.util.TimeZone.getTimeZone(DatrisEnvironment.current.dateTimezone))
        sdf.format(new java.util.Date())
    }

    /** `tap` with the outcome of a `mode=test` run stamped on its
      * `lastTestRun*` fields. Shared by `POST /tap/run` and the ordered
      * catalog enable so a tap tested by either is indistinguishable. */
    private[datris] def stampTestResult(tap: TapConfig, result: TapScriptResult, now: String): TapConfig = {
        val passed = result.error == null
        tap.copy(
            lastTestRunStatus = if (passed) "success" else "failure",
            lastTestRunTime = now,
            lastTestRunRecordCount = result.recordCount,
            lastTestRunError = result.error,
            lastTestRunDataType = result.dataType,
            lastTestRunColumns = result.columns,
            // Stamp the identity of the exact script/endpoint that just
            // passed, so TapCronGate can tie a later cron to these bytes.
            // A failed test clears the stamp: the previous green no longer
            // vouches for what is stored now.
            lastTestRunScriptId = if (passed) TapScriptIdentity.of(tap).orNull else null
        )
    }

    /** Effective `testLimit` for a `/tap/run` request.
      *
      *  `bodyTestLimit` is `body.get("testLimit")` straight off the Jackson-parsed
      *  `@RequestBody` map: null when absent, Integer for `20`, Double for `20.0`,
      *  String for `"20"`.
      *
      *  Only `mode=test` caps at all — a `testLimit` sent with `mode=run` is ignored,
      *  not an error, because production runs must read every row. Absent/null means
      *  the default preview size (`testRecordSampleSize`); an explicit 0 or negative
      *  value is the deliberate unlimited opt-out.
      */
    private[datris] def resolveTestLimit(mode: String, bodyTestLimit: Any): Int = {
        if (mode == null || mode.toLowerCase != "test") return 0

        val requested: Option[Int] = bodyTestLimit match {
            case null => None
            case n: java.lang.Number =>
                val d = n.doubleValue()
                if (d.isNaN || d.isInfinite)
                    throw new DatrisException("testLimit must be an integer, got: " + n)
                Some(n.intValue())
            case s: String =>
                val t = s.trim
                if (t.isEmpty) None
                else {
                    val d =
                        try java.lang.Double.parseDouble(t)
                        catch {
                            case _: NumberFormatException =>
                                throw new DatrisException("testLimit must be an integer, got: " + s)
                        }
                    // "NaN" / "Infinity" parse as doubles but are not limits:
                    // NaN.toInt is 0 (= unlimited) and Infinity.toInt is Int.MaxValue.
                    if (d.isNaN || d.isInfinite)
                        throw new DatrisException("testLimit must be an integer, got: " + s)
                    Some(d.toInt)
                }
            case b: java.lang.Boolean => throw new DatrisException("testLimit must be an integer, got: " + b)
            case other => throw new DatrisException("testLimit must be an integer, got: " + other)
        }

        requested match {
            case None => testRecordSampleSize
            case Some(v) if v > 0 => v
            case Some(_) => 0
        }
    }
}

@RestController
@RequestMapping(Array("/api/v1"))
class TapAPIController {
    private val logger: Logger = LoggerFactory.getLogger(classOf[TapAPIController])

    @GetMapping(path = Array("/taps"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def getTaps(@RequestHeader(name = "x-api-key", required = false) apiKey: String, request: HttpServletRequest): ResponseEntity[String] = {
        try {
            logger.info("API endpoint GET /taps called")
            APIKeyValidator.validate(apiKey)

            val allTaps = TapConfigIO.readAll(DatrisEnvironment.current.tapTableName)
            // Per-item scope filter (owner=self keys, catalog-scoped keys and
            // restricted users' catalog grants), same as /pipelines.
            val filteredTaps = TapAPIController.visibleTaps(request, allTaps)
            val gson = new Gson
            val json = gson.toJson(filteredTaps.asJava)
            new ResponseEntity[String](json, HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @GetMapping(path = Array("/tap"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def getTap(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestParam name: String,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint GET /tap called with name: " + name)
            APIKeyValidator.validate(apiKey)

            val config = TapConfigIO.read(DatrisEnvironment.current.tapTableName, name)
            if (config == null)
                return TapAPIController.tapNotFound(name)
            TapAPIController.scopeRefusal(request, config, "read").foreach(return _)
            val gson = new Gson
            // Include script content from MinIO. Track "missing" separately from
            // "never generated" so the UI can tell the user the script was deleted
            // vs. not yet created.
            var scriptMissing = false
            val hasScriptRef =
                (config.scriptPath != null && config.scriptPath.nonEmpty) ||
                    (config.scriptRepoPath != null && config.scriptRepoPath.nonEmpty)
            val scriptContent: String = if (hasScriptRef) {
                try {
                    // Display read: also shows a script outside the tap script
                    // area, so it can be stored again from the editor.
                    TapCodeStore.forTap(config).readScriptForDisplay(config) match {
                        case Some(content) => content
                        case None =>
                            scriptMissing = true
                            logger.warn("Tap '" + name + "' has a script reference but the object is missing from its storage backend")
                            null
                    }
                } catch {
                    case e: Exception =>
                        scriptMissing = true
                        logger.warn("Tap '" + name + "' script read failed: " + e.getMessage)
                        null
                }
            } else null
            // Taps saved before dependencies existed are analysed once, here.
            val shown =
                if (scriptContent != null && TapDependencies.needsBackfill(config)) {
                    val (taps, pipelines) = TapAPIController.loadAllForDependencies()
                    TapAPIController.backfillInferred(config, Some(scriptContent), taps, pipelines)
                } else config
            val response = gson.fromJson(gson.toJson(shown), classOf[java.util.Map[String, Any]])
            response.put("script", scriptContent)
            if (scriptMissing) response.put("scriptMissing", java.lang.Boolean.TRUE)
            // Incremental-sync state, when the tap has committed any — lets agents see
            // the current cursor from get_tap without an extra call.
            try {
                val stateRow = TapStateIO.read(name)
                if (stateRow != null && stateRow.state != null) {
                    response.put("state", gson.fromJson(stateRow.state, classOf[java.util.Map[String, Any]]))
                    response.put("stateUpdatedAt", stateRow.updatedAt)
                }
            } catch {
                case e: Exception => logger.warn("Tap state read failed for '" + name + "': " + e.getMessage)
            }
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @GetMapping(path = Array("/tap/logs/all"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def getAllTapLogs(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestParam(required = false) since: java.lang.Long,
        @RequestParam(required = false) limit: java.lang.Integer,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            APIKeyValidator.validate(apiKey)
            // Default: last 30 days, capped at 2000 rows. Both bounds protect the
            // dashboard from a runaway scan on a very chatty tenant.
            val sinceMs: Long = if (since != null) since.longValue() else System.currentTimeMillis() - 30L * 86400000L
            val maxItems: Int = {
                val raw = if (limit != null) limit.intValue() else 2000
                if (raw <= 0) 2000 else math.min(raw, TapAPIController.MaxTapLogRows)
            }
            logger.info("API endpoint GET /tap/logs/all called since=" + sinceMs + " limit=" + maxItems)

            // Mongo rows have shape {"key": ..., "value": {...TapRunLog...}, "created_at": ...}.
            // Unwrap to just the embedded TapRunLog values so the response is a flat
            // array of run logs the UI can iterate. No pipeline-rollup enrichment
            // here — that's only needed by the per-tap detail view; this endpoint
            // exists to feed the Ops activity dashboard's tile/chart aggregation.
            def read(n: Int): Seq[JsonElement] = {
                val rows = NoSQLDbUtil.getItemsSinceAsJSON(
                    DatrisEnvironment.current.tapLogTableName,
                    "created_at",
                    sinceMs,
                    n
                )
                val parser = new JsonParser()
                rows.flatMap { json =>
                    try {
                        val el = parser.parse(json)
                        if (el.isJsonObject && el.getAsJsonObject.has("value")) Some(el.getAsJsonObject.get("value")) else None
                    } catch {
                        case e: Exception =>
                            // skip malformed row, don't fail the whole request
                            logger.debug("Skipping malformed tap run log row", e)
                            None
                    }
                }
            }
            // A limited caller (restricted user, catalog- or owner-scoped key)
            // sees run logs of the taps it may read only, read further back
            // (bounded) so its list is filled.
            val out = new com.google.gson.JsonArray()
            TapAPIController
                .visibleTapLogsPage(request, maxItems, read, () => TapConfigIO.readAll(DatrisEnvironment.current.tapTableName))
                .foreach(out.add)
            new ResponseEntity[String](out.toString, HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @GetMapping(path = Array("/tap/logs"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def getTapLogs(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestParam name: String,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint GET /tap/logs called for tap: " + name)
            APIKeyValidator.validate(apiKey)
            TapAPIController.restrictedRefusal(request, name, "read").foreach(return _)

            val allKeys = NoSQLDbUtil.getItemsKeysByKeyName(DatrisEnvironment.current.tapLogTableName, "key")
            val tapKeys = allKeys.filter(_.startsWith(name + "|")).sorted.reverse.take(50)

            val gson = new Gson
            val logs = tapKeys.flatMap(key => {
                val json = NoSQLDbUtil.getItemJSON(DatrisEnvironment.current.tapLogTableName, "key", key, "value").orNull
                if (json != null) {
                    Some(gson.fromJson(json, classOf[ai.datris.model.TapRunLog]))
                } else None
            })

            // Enrich each run with its downstream pipeline rollup so the Run History
            // modal can show per-document job outcomes — not just the tap-script
            // fetch summary. Without this, a tap run that fetched 28 docs but had
            // 1 chunking/embedding failure shows up as "SUCCESS 28 records" with
            // no hint of the failure. Only runs that actually fed a pipeline
            // (mode=run with a publisherToken) get a rollup.
            // A limited caller gets each rollup exactly as GET /pipeline/status
            // would show it (filtered, hidden tap names [hidden], previews
            // stripped; null when it may not read the run): the stores are read
            // once per request, and only for a limited caller.
            lazy val pipelines = PipelineConfigIO.readAll(DatrisEnvironment.current.pipelineTableName)
            lazy val taps = TapConfigIO.readAll(DatrisEnvironment.current.tapTableName)
            val enriched = logs.map { log =>
                val rollupJson: JsonElement =
                    if (log.publisherToken != null && log.publisherToken.nonEmpty) {
                        try {
                            val response = PipelineStatusUtil.getPipelineStatusByPublisherWithRollup(log.publisherToken)
                            TapAPIController
                                .shownRollup(request, response, () => pipelines, () => taps, ai.datris.util.RunLineageIO.read)
                                .map(r => gson.toJsonTree(r))
                                .getOrElse(JsonNull.INSTANCE)
                        } catch {
                            case e: Exception =>
                                logger.warn("Could not load rollup for publisher token " + log.publisherToken + ": " + e.getMessage)
                                JsonNull.INSTANCE
                        }
                    } else JsonNull.INSTANCE
                val obj = gson.toJsonTree(log).getAsJsonObject
                obj.add("pipelineRollup", rollupJson)
                obj
            }

            val arr = new com.google.gson.JsonArray()
            enriched.foreach(arr.add)
            new ResponseEntity[String](arr.toString, HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @PostMapping(path = Array("/tap"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def createOrUpdateTap(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestParam(name = "changeNote", required = false) changeNote: String,
        @RequestBody tapConfig: TapConfig,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /tap called with name: " + tapConfig.name)
            APIKeyValidator.validate(apiKey)

            saveTapInternal(tapConfig, changeNote, request) match {
                case Left(refused) => refused
                case Right(saved) => new ResponseEntity[String](new Gson().toJson(saved), HttpStatus.OK)
            }
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    /** Body of `POST /tap` after key validation: secret-scope check
      * (`tapSecretSaveProblem`), HTTP-tap validation, document-tap
      * compatibility, script-existence guard, kind/script/tag preservation,
      * ownership stamp, cron validation, test-before-cron gate and the
      * versioned write. Shared with the catalog restore (`CatalogAPIController`).
      * Left is the refusal response (400/409); other failures are thrown.
      *
      * `restored = true` is only for a catalog restore, both for a new tap and
      * for overwriting an existing member of the target catalog. In both
      * cases the test-before-cron gate is skipped when the tap is saved with
      * `enabled = false` (restore always does); the gate applies again on the
      * save that re-enables it. For a NEW tap the archived
      * `lastTestRunScriptId` is also kept (it names the same bytes on built-in
      * storage); an existing tap keeps its stored, server-owned test fields as
      * on any save.
      *
      * Tap version restore saves through the same path
      * ([[restoreTapInternal]]); `restored` is still the catalog restore
      * only. */
    def saveTapInternal(
        tapConfig: TapConfig,
        changeNote: String,
        request: HttpServletRequest,
        restored: Boolean = false
    ): Either[ResponseEntity[String], TapConfig] =
        saveTapCore(tapConfig, changeNote, request, restored, None, () => null, TapAPIController.ProductionSaveIO)

    /** [[saveTapInternal]] with the store reads and the write given (specs). */
    private[api] def saveTapInternalWith(
        tapConfig: TapConfig,
        changeNote: String,
        request: HttpServletRequest,
        restored: Boolean,
        io: TapAPIController.TapSaveIO
    ): Either[ResponseEntity[String], TapConfig] =
        saveTapCore(tapConfig, changeNote, request, restored, None, () => null, io)

    /** `POST /api/v1/tap/version/restore` after the version lookup:
      * `candidate` ([[EntityVersionAPIController.tapRestoreCandidate]]) is
      * saved through the same path as `POST /tap`, so a version the platform
      * would refuse on save today is refused with the same answer and nothing
      * is written. `live` is the ONE stored-tap read the restore decision
      * uses (null when the tap was deleted); `hidden` is the version 404 a
      * hidden history answers. Left is the refusal; other failures are
      * thrown. */
    private[api] def restoreTapInternal(
        candidate: TapConfig,
        live: TapConfig,
        version: Int,
        hidden: => ResponseEntity[String],
        request: HttpServletRequest,
        io: TapAPIController.TapSaveIO = TapAPIController.ProductionSaveIO
    ): Either[ResponseEntity[String], TapConfig] =
        saveTapCore(candidate, null, request, restored = false, Some(TapAPIController.RestoreOf(live, version)), () => hidden, io)

    /** The recovery agent's tap revert (`IncidentRunner`), checked like a
      * version restore of `version` over `live` (the stored tap the revert
      * decided on, never null): every save check of [[restoreTapInternal]]
      * runs on `candidate` with no caller identity, except the
      * test-before-cron gate (the pre-agent script is the one that was
      * scheduled before the agent acted). Nothing is written: Right is the
      * config the save path would write (`updatedAt` and `inferredDependsOn`
      * stamped; the live tap's test state and stamp, which the caller
      * replaces); Left is the refusal a save of it gets. Store failures are
      * thrown. The caller writes, under the catalog lock, through the same
      * `io`. */
    private[datris] def checkTapRevert(
        candidate: TapConfig,
        live: TapConfig,
        version: Int,
        io: TapAPIController.TapSaveIO
    ): Either[ResponseEntity[String], TapConfig] = {
        if (live == null) throw new DatrisException("tap " + candidate.name + " no longer exists")
        saveTapCore(candidate, null, null, restored = false, Some(TapAPIController.RestoreOf(live, version)), () => null, io, revertCheck = true)
    }

    /** The save path. `versionRestore` None is `POST /tap` and the catalog
      * restore (`restored`), unchanged. Some is a tap version restore, which
      * differs in four places only: (a) the guard is always taken, decided on
      * `versionRestore.live` (no read) by
      * [[EntityVersionAPIController.tapRestoreGuardDecision]], which also
      * holds the target-pipeline rule; (b) `existing` is that live tap and no
      * omitted field is carried over from it (the candidate is complete);
      * (c) no no-change shortcut, and the version note is `restored from
      * version N`; (d) the re-read, the re-check
      * ([[EntityVersionAPIController.tapRestoreRecheck]]) and the write run
      * under `CatalogOps.withCatalogLock`. `hidden` is used only when
      * `versionRestore` is Some. Every store read and the write go through
      * `io` ([[TapAPIController.ProductionSaveIO]] outside specs).
      * `revertCheck` ([[checkTapRevert]], with `versionRestore` Some): no
      * caller identity, so no scope guard; no test-before-cron gate; a script
      * that cannot be read for dependency inference keeps the candidate's
      * `inferredDependsOn`; nothing is written and the checked config is
      * returned. */
    private def saveTapCore(
        body: TapConfig,
        changeNote: String,
        request: HttpServletRequest,
        restored: Boolean,
        versionRestore: Option[TapAPIController.RestoreOf],
        hidden: () => ResponseEntity[String],
        io: TapAPIController.TapSaveIO,
        revertCheck: Boolean = false
    ): Either[ResponseEntity[String], TapConfig] = {
        if (body.name == null || body.name.isEmpty)
            throw new DatrisException("Tap name is required")
        // The script author is server-owned (plans/stories/tap-script-author-field.md):
        // whatever the body (or an imported archive) names is dropped before
        // anything else; the write takes the stored pair, names the caller
        // (TapScriptAuthor.by), and TapScriptAuthor.settle decides on the tap
        // the writer re-reads.
        val tapConfig = body.copy(scriptAuthor = null, scriptAuthorKind = null)

        // The stored tap as the guard reads it, shared with the script
        // reference rule below (one read for both); and the tap and pipeline
        // listing, shared by that rule and the dependency step.
        val storedOnce = TapAPIController.once(() => io.readTap(tapConfig.name))
        val loadOnce = TapAPIController.once(io.loadAll)
        val coreIO = io.copy(loadAll = loadOnce)
        val lookups = TapReferenceRules.Lookups(() => loadOnce()._1, io.secretOwner, io.repoPathPrefix, io.repoEarlierPrefixes)
        // Script reference and secret rules (TapReferenceRules): refused
        // before anything is validated or read. The stored tap is read for a
        // limited caller sending a reference (the guard already read it for
        // every such caller) and for a scoped caller naming a secret (the
        // stored catalog). A body that keeps the stored reference is judged
        // on that reference where the save carries it over
        // (saveTapScoped), with the stored tap the save reads anyway.
        def referenceCheck(site: String, candidate: TapConfig, stored: => TapConfig): Option[ResponseEntity[String]] = {
            val rk = CapabilityCheck.resolvedKey(request).orNull
            val sendsRef =
                (candidate.scriptPath != null && candidate.scriptPath.nonEmpty) || (candidate.scriptRepoPath != null && candidate.scriptRepoPath.nonEmpty)
            val sendsSecret = candidate.secretName != null && candidate.secretName.trim.nonEmpty
            val needsStored = (TapReferenceRules.limited(rk) && sendsRef) || (sendsSecret && TapReferenceRules.scopedTapRead(rk))
            TapAPIController.referenceRefusal(request, site, candidate, if (needsStored) stored else null, lookups)
        }

        // Restricted users: default a blank catalog and refuse targets
        // outside their grants; scoped API keys: no overwrite of a tap outside
        // the scope and no save outside it (TapAPIController.saveGuardDecision).
        // Both before anything is validated or written.
        // A version restore is always guarded, on the live tap it has already
        // read (it reads nothing more here); its guard holds the target
        // pipeline rule too. The recovery agent's revert has no caller.
        val scoped =
            if (revertCheck) tapConfig
            else if (versionRestore.isDefined)
                EntityVersionAPIController.tapRestoreGuardDecision(
                    request,
                    tapConfig,
                    versionRestore.get.live,
                    io.readPipeline,
                    hidden()
                ) match {
                    case Left(refused) => return Left(refused)
                    case Right(c) => c
                }
            else if (!TapAPIController.saveGuardNeeded(request)) {
                // Callers the guard does not decide (administrators, full
                // access, API keys off): the reserved-word rule of
                // saveGuardDecision, against the stored tap of this name (read
                // only when the sent catalog is a reserved word).
                if (CatalogOps.isReservedWord(tapConfig.catalog)) {
                    val stored = storedOnce()
                    CatalogOps
                        .assignRefusal(tapConfig.catalog, if (stored == null) null else stored.catalog)
                        .foreach(m => return Left(RestrictedCatalogRules.badRequest(m)))
                }
                tapConfig
            } else
                TapAPIController.saveGuardDecision(request, tapConfig, storedOnce()) match {
                    case Left(refused) => return Left(refused)
                    case Right(c) => c
                }
        // The placeholder name rule, after the scope guard (so a caller
        // refused a hidden tap gets that answer, not one that tells whether a
        // real tap of the name exists) and before anything is validated or
        // read: a tap name with the `__catalog__` prefix is reserved for
        // catalog placeholders. A new tap with it must be placeholder-shaped;
        // a stored genuine placeholder may not be made real; a stored real tap
        // with it keeps saving. Only the stored tap is read (a version restore
        // decides on the live tap it holds).
        if (CatalogOps.Placeholder.is(scoped.name)) {
            val stored = versionRestore.map(_.live).getOrElse(storedOnce())
            CatalogOps.Placeholder.nameRefusal(scoped, stored).foreach { msg =>
                return Left(
                    ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON).body[String](ApiErrors.errorBody(msg))
                )
            }
        }
        // The tap feeds its target pipeline: that pipeline must be one the
        // caller may load into (restricted session: hidden/missing -> pipeline
        // 404; pipeline-limited key: 403).
        if (versionRestore.isEmpty) {
            // The save's own pipeline read. A key whose loads are checked may
            // not name a target that does not exist (rule 5).
            val readTarget = TapAPIController.readOnce(io.readPipeline)
            TapAPIController.targetPipelineRefusal(request, scoped, readTarget).foreach(r => return Left(r))
            if (!revertCheck) referenceCheck(TapReferenceRules.Save, scoped, storedOnce()).foreach(r => return Left(r))
            saveTapScoped(scoped, changeNote, request, restored, versionRestore, hidden, coreIO, revertCheck)
        } else {
            // A version restore is held to the script reference rules (the
            // version's reference over the live tap's); the recovery agent's
            // revert, which has no caller, is not.
            if (!revertCheck) referenceCheck(TapReferenceRules.Restore, scoped, versionRestore.get.live).foreach(r => return Left(r))
            saveTapScoped(scoped, changeNote, request, restored, versionRestore, hidden, coreIO, revertCheck)
        }
    }

    private def saveTapScoped(
        tapConfig: TapConfig,
        changeNote: String,
        request: HttpServletRequest,
        restored: Boolean,
        versionRestore: Option[TapAPIController.RestoreOf],
        hidden: () => ResponseEntity[String],
        io: TapAPIController.TapSaveIO,
        revertCheck: Boolean
    ): Either[ResponseEntity[String], TapConfig] = {
        // A tap may never reference a server-managed secret (field-protection
        // keys, API-key stores): its fields would be injected into the script.
        // Field protection 8: and only a tap-typed secret unless
        // DATRIS_TAP_SECRET_SCOPE=any.
        TapAPIController.tapSecretSaveProblem(tapConfig, io.secretType, SecretNames.tapScopeEnforced) match {
            case Some(msg) =>
                return Left(ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
                    .body[String]("{\"error\": " + new Gson().toJson(msg) + "}"))
            case None =>
        }

        // Tap-kind validation. null/"python" is the script lane; "http" is a
        // user-hosted endpoint speaking the tap HTTP contract. Anything else is
        // a typo we reject rather than silently treating as a script tap.
        val isHttpTap = tapConfig.isHttp
        if (
            tapConfig.scriptKind != null && tapConfig.scriptKind.nonEmpty &&
            !isHttpTap && !tapConfig.scriptKind.equalsIgnoreCase("python")
        )
            return Left(ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](
                "{\"error\": \"Unknown scriptKind '" + tapConfig.scriptKind + "'. Valid values: python (default), http.\"}"
            ))
        if (isHttpTap) {
            val urlProblem: Option[String] =
                if (tapConfig.endpointUrl == null || tapConfig.endpointUrl.trim.isEmpty)
                    Some("endpointUrl is required for HTTP taps")
                else
                    try {
                        val u = new java.net.URI(tapConfig.endpointUrl.trim)
                        if (!u.isAbsolute || u.getHost == null) Some("endpointUrl must be an absolute http:// or https:// URL")
                        else if (u.getScheme != "http" && u.getScheme != "https")
                            Some("endpointUrl scheme must be http or https (got: " + u.getScheme + ")")
                        else {
                            // Plain http to a non-local host sends the bearer token in
                            // the clear. Operator-configured on a self-hosted instance,
                            // so warn rather than fail.
                            if (u.getScheme == "http" && u.getHost != "localhost" && u.getHost != "127.0.0.1" && u.getHost != "host.docker.internal")
                                logger.warn("HTTP tap '" + tapConfig.name + "' uses plain http:// to a non-local host — " +
                                    "the endpoint token (if any) is sent unencrypted: " + tapConfig.endpointUrl)
                            None
                        }
                    } catch {
                        case _: Exception => Some("endpointUrl is not a valid URL: " + tapConfig.endpointUrl)
                    }
            urlProblem match {
                case Some(p) =>
                    return Left(ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](
                        "{\"error\": \"" + p.replace("\"", "'") + "\"}"
                    ))
                case None => // valid
            }
            // Script-lane fields have no meaning for an HTTP tap. Reject rather
            // than silently ignore, naming the conflict so the client can fix it.
            val conflicting = Seq(
                "scriptPath" -> tapConfig.scriptPath,
                "scriptStorage" -> tapConfig.scriptStorage,
                "scriptRepoPath" -> tapConfig.scriptRepoPath,
                "scriptCommitSha" -> tapConfig.scriptCommitSha
            ).collect {
                case (n, v) if v != null && v.nonEmpty => n
            } ++
                (if (tapConfig.packages != null && !tapConfig.packages.isEmpty) Seq("packages") else Nil)
            if (conflicting.nonEmpty)
                return Left(ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](
                    "{\"error\": \"HTTP taps run no code on the platform, so these field(s) do not apply: " +
                        conflicting.mkString(", ") + ". Remove them, or set scriptKind to python.\"}"
                ))
        } else if (tapConfig.endpointUrl != null && tapConfig.endpointUrl.nonEmpty) {
            return Left(ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](
                "{\"error\": \"endpointUrl is only valid when scriptKind is 'http'.\"}"
            ))
        }

        // Document-tap pipeline compatibility guard: document taps push raw bytes,
        // so the target pipeline must be unstructured + vector-store or the bytes
        // will crash the destination loader (e.g. PDF into MongoDBLoader).
        if (tapConfig.tapType == "document" && tapConfig.targetPipeline != null && tapConfig.targetPipeline.nonEmpty) {
            val pipeline = io.readPipeline(tapConfig.targetPipeline)
            DocumentTapValidator.incompatibilityReason(pipeline) match {
                case Some(reason) =>
                    return Left(ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](
                        "{\"error\": \"Document tap '" + tapConfig.name + "' cannot target pipeline '" +
                            tapConfig.targetPipeline + "': " + reason.replace("\"", "'") + "\"}"
                    ))
                case None => // compatible
            }
        }

        // Script-existence guard: a tap save with a script reference that points
        // at a missing file (MinIO object or repo path) would silently succeed
        // here and then fail at run_tap with "scriptMissing". Reject the save
        // with a clear error so the UI can prompt the user to push the script
        // before retrying.
        val hasScriptRef =
            (tapConfig.scriptPath != null && tapConfig.scriptPath.nonEmpty) ||
                (tapConfig.scriptRepoPath != null && tapConfig.scriptRepoPath.nonEmpty)
        if (hasScriptRef) {
            val exists =
                try {
                    io.scriptExists(tapConfig)
                } catch {
                    case e: Exception =>
                        logger.warn("Tap script existence check failed for tap '" + tapConfig.name + "'", e)
                        false
                }
            if (!exists) {
                return Left(ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](
                    "{\"error\": \"Tap script not found in its storage backend. " +
                        "The script must be uploaded (via the tap wizard's script-store endpoints) before saving the tap config.\"}"
                ))
            }
        }

        // Script-reference preservation: clients (UI save, MCP create_tap)
        // rebuild the config body from scratch and may omit the script
        // fields entirely. If the body carries NO script reference but the
        // stored tap has one, carry it over — otherwise an unrelated edit
        // (description, cron) would silently orphan the script.
        // A version restore: the live tap its guard decided on, and no
        // omitted field is carried over (the candidate is complete).
        val existing =
            if (versionRestore.isDefined) versionRestore.get.live
            else io.readTap(tapConfig.name)
        val bodyHasScriptRef =
            (tapConfig.scriptPath != null && tapConfig.scriptPath.nonEmpty) ||
                (tapConfig.scriptRepoPath != null && tapConfig.scriptRepoPath.nonEmpty)
        // Kind preservation, mirroring script-reference preservation below: a
        // partial update that omits scriptKind must not silently convert an HTTP
        // tap into a script tap with no script. Sending a script reference (or an
        // explicit scriptKind) is the deliberate way to convert back to python.
        val tapConfigWithKind =
            if (
                versionRestore.isEmpty &&
                (tapConfig.scriptKind == null || tapConfig.scriptKind.isEmpty) &&
                existing != null && existing.isHttp && !bodyHasScriptRef
            )
                tapConfig.copy(
                    scriptKind = existing.scriptKind,
                    endpointUrl =
                        if (tapConfig.endpointUrl != null && tapConfig.endpointUrl.nonEmpty) tapConfig.endpointUrl
                        else existing.endpointUrl
                )
            else tapConfig
        // Script-reference preservation is a script-lane concern: an HTTP tap save
        // (including a python→http conversion) must NOT re-attach the old script.
        val tapConfigWithScript =
            if (versionRestore.isEmpty && !bodyHasScriptRef && existing != null && !tapConfigWithKind.isHttp)
                tapConfigWithKind.copy(
                    scriptStorage = existing.scriptStorage,
                    scriptPath = existing.scriptPath,
                    scriptRepoPath = existing.scriptRepoPath,
                    scriptCommitSha = existing.scriptCommitSha
                )
            else tapConfigWithKind
        // Script reference rule 6 on the stored reference this save keeps
        // (the body carried none): a stored tap whose script sits outside the
        // tap script area is refused its next save. Judged without the
        // secret, which the check before validation already judged.
        if (!revertCheck && (tapConfigWithScript ne tapConfigWithKind))
            TapAPIController
                .referenceRefusal(
                    request,
                    TapReferenceRules.Save,
                    tapConfigWithScript.copy(secretName = null),
                    existing,
                    TapReferenceRules.Lookups(() => Nil, io.secretOwner, io.repoPathPrefix, io.repoEarlierPrefixes)
                )
                .foreach(r => return Left(r))

        // Set timestamps and stamp the issuing key's label on first create.
        // On update we preserve the original `createdByKeyLabel` — ownership
        // is a property of creation, not the last edit (otherwise an editor
        // key would silently claim ownership and `owner=self` would drift).
        val sdf2 = new java.text.SimpleDateFormat(DatrisEnvironment.current.dateFormat)
        sdf2.setTimeZone(java.util.TimeZone.getTimeZone(DatrisEnvironment.current.dateTimezone))
        val now = sdf2.format(new java.util.Date())
        // A blank cron means unscheduled: stored as null, never "".
        val configToSave = TapCronGate.normalizeCron(if (existing != null)
            tapConfigWithScript.copy(
                createdAt = existing.createdAt,
                updatedAt = now,
                createdByKeyLabel = existing.createdByKeyLabel,
                // Tags preservation: a body that omits tags entirely must not
                // wipe them on an unrelated edit; an explicit empty list clears.
                // A version restore takes the snapshot's, nulls included.
                tags = if (versionRestore.isEmpty && tapConfigWithScript.tags == null) existing.tags else tapConfigWithScript.tags,
                // Same rule for the declared source: omitted ⇒ keep; "" ⇒ clear.
                source = if (versionRestore.isEmpty && tapConfigWithScript.source == null) existing.source else tapConfigWithScript.source,
                // Same rule for declared dependencies: omitted ⇒ keep; [] is an
                // explicit "none" (it overrides inference).
                dependsOn =
                    if (versionRestore.isEmpty && tapConfigWithScript.dependsOn == null) existing.dependsOn else tapConfigWithScript.dependsOn,
                // Test outcome + script stamp are server-owned (written only by
                // the run endpoint in mode=test). Clients echo stale copies in the
                // save body; never let a body promote a tap to "tested".
                lastTestRunStatus = existing.lastTestRunStatus,
                lastTestRunScriptId = existing.lastTestRunScriptId,
                // Run-stamped by TapRunner; a body never sets or clears it.
                lastRunUsedCallback = existing.lastRunUsedCallback
            )
        else {
            // A new tap is never stored marked running with no run behind it
            // (plans/stories/tap-definition-writes-serialised.md, review 5).
            // A create (POST /tap, a catalog restore) has not run: every run
            // field and the retry count are cleared, whatever the body
            // carried. A version restore of a deleted tap keeps the version's
            // recorded run details, except a "running" mark (a snapshot
            // taken mid-run), which is cleared.
            val runCleared =
                if (versionRestore.isEmpty)
                    tapConfigWithScript.copy(
                        lastRunStatus = null,
                        lastRunTime = null,
                        lastRunRecordCount = 0,
                        lastRunError = null,
                        lastRunDataType = null,
                        lastRunColumns = null,
                        lastRunTrigger = null,
                        lastRunRetrySafe = false,
                        retryCount = 0
                    )
                else if (tapConfigWithScript.lastRunStatus == "running") tapConfigWithScript.copy(lastRunStatus = null)
                else tapConfigWithScript
            runCleared.copy(
                createdAt = now,
                updatedAt = now,
                createdByKeyLabel = ResolvedKeyAccess.keyLabel(request).orNull,
                lastTestRunStatus = null,
                // A new tap has not run.
                lastRunUsedCallback = false,
                lastRunInstance = null,
                // A restored tap keeps its archived stamp (bytes-identical on
                // built-in storage, null otherwise); the status stays null so
                // the gate still wants a fresh test before a schedule runs.
                lastTestRunScriptId = if (restored) tapConfigWithScript.lastTestRunScriptId else null
            )
        })

        // Tap dependencies: a changed explicit dependsOn must name taps of the
        // same catalog and must not close a cycle (400 / 409). A catalog
        // restore skips this (its producers may not be written yet) and
        // re-stamps after every tap is in. `inferredDependsOn` is always
        // re-derived from the stored script, whatever the body said.
        val (allTaps, allPipelines) = io.loadAll()
        val dependsOnChanged = existing == null || existing.dependsOn != configToSave.dependsOn
        if (!restored && dependsOnChanged) {
            val catalogTaps = allTaps.filter(t => t.catalog == configToSave.catalog && !CatalogOps.Placeholder.genuine(t))
            TapAPIController.dependencySaveProblem(configToSave, catalogTaps).foreach(r => return Left(r))
        }
        // A failed read (e.g. the code repository briefly unreachable) keeps
        // the stored stamp rather than clearing it.
        val deduped = TapDependencies.dedupeDependsOn(configToSave)
        val readFailed = new java.util.concurrent.atomic.AtomicBoolean(false)
        val script: Option[String] =
            if (configToSave.isHttp) None
            else if (
                (configToSave.scriptPath == null || configToSave.scriptPath.isEmpty) &&
                (configToSave.scriptRepoPath == null || configToSave.scriptRepoPath.isEmpty)
            ) None
            else
                try io.readScript(configToSave)
                catch {
                    case e: Exception =>
                        logger.warn("Tap '" + configToSave.name + "': script unreadable for dependency inference: " + e.getMessage)
                        readFailed.set(true)
                        None
                }
        val stamped =
            if (readFailed.get && revertCheck) deduped
            else if (readFailed.get) deduped.copy(inferredDependsOn = if (existing != null) existing.inferredDependsOn else null)
            else
                TapAPIController.stampInferredDependsOn(
                    deduped,
                    script,
                    allPipelines,
                    allTaps.filter(_.name != configToSave.name) :+ configToSave
                )

        // Cron validation: a schedule the scheduler cannot parse is refused
        // here (400) rather than stored to log an error on every tick. Runs
        // after blank normalisation (blank = unscheduled, never validated)
        // and before the test-before-cron gate, whose 409 text is unchanged.
        TapCronValidation.check(configToSave.name, configToSave.cronExpression) match {
            case Some(msg) =>
                return Left(ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](TapCronValidation.errorBody(msg)))
            case None =>
        }

        // Test-before-cron gate: a schedule may only be set on a script (or
        // endpoint) that has passed a mode=test run. Reads test state from
        // the STORED tap only. Refused saves persist nothing and mint no version.
        // A catalog restore writes the tap disabled, so nothing can fire; the
        // gate applies on the save that enables it.
        // The recovery agent's revert puts back the script that was
        // scheduled before the agent acted: never refused by the gate.
        // Identities are remembered by script reference, so the re-check
        // under the tap's lock below reads no script.
        val gateIds = new TapScriptIdentities(t => TapScriptIdentity.of(t))
        val gated = !(revertCheck || (restored && !configToSave.enabled))
        val gate = if (!gated) None else TapCronGate.checkWith(existing, configToSave, gateIds(_))
        gate match {
            case Some(msg) =>
                return Left(ResponseEntity.status(HttpStatus.CONFLICT).body[String]("{\"error\": \"" + msg.replace("\"", "'") + "\"}"))
            case None =>
        }

        // Definition-edit write → mints a new immutable version snapshot.
        // (Status churn from TapRunner stays on plain TapConfigIO.write.)
        // A save that changes nothing (e.g. the config write that follows a
        // script store, which already versioned the new script) mints no
        // version and leaves the stored tap as it is.
        // A version restore always mints a version. The revert's check writes
        // nothing: its caller writes the checked config.
        if (revertCheck) return Right(stamped)
        if (versionRestore.isEmpty && existing != null && TapScriptStoreVersioning.sameDefinition(existing, stamped)) return Right(existing)
        val note = if (versionRestore.isDefined) "restored from version " + versionRestore.get.version
        // A save never carries the storage move's own note, which tells the
        // last-script-editor rule that the code did not change (TapLastEditor).
        else if (changeNote != null && changeNote.nonEmpty) TapLastEditor.userNote(changeNote)
        else if (existing != null) "updated" else "created"
        // A version restore re-reads, re-checks and writes under the lock a
        // rename, a catalog restore and the enable-in-order job hold, so a
        // change since its decision is seen before anything is written; the
        // live run, retry and test state written are the tap's under the
        // lock. Only the re-read, re-check and write are held.
        val saved =
            if (versionRestore.isEmpty && existing == null) {
                // A create is create-if-absent (plans/stories/tap-definition-writes-serialised.md,
                // Decision 4): `existing == null` was decided before the
                // checks above; under the tap's lock the name is read again
                // and a tap stored meanwhile (another create won) is not
                // replaced: 409, nothing written.
                val author = VersionActor.author(request)
                val actor = VersionActor.resolve(request)
                TapConfigIO.withTapLock(tapConfig.name) {
                    if (io.readTap(tapConfig.name) != null) None
                    else Some(TapScriptAuthor.by(author) { io.writeVersioned(stamped, note, actor) })
                } match {
                    case None =>
                        logger.info("Create of tap " + LogSafe.text(tapConfig.name) + " not written: a tap of that name was created meanwhile")
                        return Left(TapAPIController.tapCreatedDuringSave(tapConfig.name))
                    case Some(t) => t
                }
            } else if (versionRestore.isEmpty) {
                // An update (plans/stories/tap-writes-serialised.md, Decision 3):
                // under the tap's lock, just before the write, the tap is read
                // again and every server-owned field (run and test status, the
                // retry count, owner, creation time) is taken from it, whatever
                // the body said; the body's definition is written. A tap
                // deleted or replaced since it was read is not written (409).
                // The test-before-cron gate is decided again on that tap.
                val actor = VersionActor.resolve(request)
                // What this save carried over from `existing` because its body
                // omitted it (whole-branch review A3): taken from the tap read
                // under the lock instead. A carried script reference or kind
                // that changed meanwhile would need rule 6 and the script
                // reads again, which may not run under the lock: 409.
                val scriptCarried = (tapConfigWithScript ne tapConfigWithKind) || (tapConfigWithKind ne tapConfig)
                val tagsCarried = tapConfigWithScript.tags == null
                val sourceCarried = tapConfigWithScript.source == null
                val dependsOnCarried = tapConfigWithScript.dependsOn == null
                TapScriptIdentities.underTapLock(tapConfig.name) {
                    val fresh = io.readTap(tapConfig.name)
                    if (fresh == null || !TapConfigIO.sameTap(existing, fresh)) Left(TapAPIController.tapReplacedDuringSave(tapConfig.name))
                    // The access rules were decided on `existing` (review A2):
                    // a tap moved to another catalog or handed to another
                    // owner meanwhile is not written.
                    else if (TapAPIController.accessChanged(existing, fresh)) Left(TapAPIController.tapChangedDuringWrite(tapConfig.name))
                    else if (scriptCarried && !TapAPIController.sameScriptReference(existing, fresh))
                        Left(TapAPIController.tapChangedDuringWrite(tapConfig.name))
                    else {
                        val carried = stamped.copy(
                            tags = if (tagsCarried) fresh.tags else stamped.tags,
                            source = if (sourceCarried) fresh.source else stamped.source,
                            dependsOn = if (dependsOnCarried) fresh.dependsOn else stamped.dependsOn
                        )
                        // The stored script author too (server-owned): a code
                        // change names the caller through TapScriptAuthor.by below.
                        val toWrite = TapConfigIO.serverOwnedOf(fresh)(carried)
                        val freshGate = if (gated) TapCronGate.checkWith(fresh, configToSave, gateIds.known) else None
                        freshGate match {
                            case Some(msg) =>
                                Left(ResponseEntity.status(HttpStatus.CONFLICT).body[String]("{\"error\": \"" + msg.replace("\"", "'") + "\"}"))
                            case None =>
                                if (TapScriptStoreVersioning.sameDefinition(fresh, toWrite)) Right(fresh)
                                else Right(TapScriptAuthor.by(VersionActor.author(request)) { io.writeVersioned(toWrite, note, actor) })
                        }
                    }
                } match {
                    case None => return Left(TapAPIController.tapChangedDuringWrite(tapConfig.name))
                    case Some(Left(refused)) =>
                        logger.info("Save of tap " + LogSafe.text(tapConfig.name) + " not written: HTTP " + refused.getStatusCode.value)
                        return Left(refused)
                    case Some(Right(t)) => t
                }
            } else {
                val written = CatalogOps.withCatalogLock {
                    val fresh = io.readTap(tapConfig.name)
                    EntityVersionAPIController
                        .tapRestoreRecheck(request, tapConfig, existing, fresh, io.readPipeline, hidden())
                        .foreach { refused =>
                            logger.warn("Restore of tap " + LogSafe.text(tapConfig.name) + " rejected at write: HTTP " + refused.getStatusCode.value)
                            return Left(refused)
                        }
                    val author = VersionActor.author(request)
                    val actor = VersionActor.resolve(request)
                    // plans/stories/tap-definition-writes-serialised.md, Decision 1:
                    // the re-check above (pipeline, grants) ran on `fresh`;
                    // under the tap's lock the tap is read again and written
                    // only when it is still the tap that was checked (same
                    // tap, catalog, owner, enabled state and target pipeline),
                    // so a run status, save or create landing in between is
                    // neither lost nor overwritten. Otherwise 409, nothing written.
                    TapConfigIO.withTapLock(tapConfig.name) {
                        val locked = io.readTap(tapConfig.name)
                        if (!EntityVersionAPIController.sameRestoreTarget(fresh, locked)) None
                        // The live author (tapRestoreCandidate); the restorer when the
                        // restored code differs from the live code (settle decides).
                        else Some(TapScriptAuthor.by(author) {
                            io.writeVersioned(EntityVersionAPIController.tapRestoreWriteConfig(stamped, locked), note, actor)
                        })
                    }
                }
                written match {
                    case None =>
                        logger.warn("Restore of tap " + LogSafe.text(tapConfig.name) + " not written: the tap changed between its check and its write")
                        return Left(TapAPIController.restoreConflict(tapConfig.name))
                    case Some(t) => t
                }
            }
        Right(saved)
    }

    @DeleteMapping(path = Array("/tap"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def deleteTap(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestParam name: String,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint DELETE /tap called with name: " + name)
            APIKeyValidator.validate(apiKey)

            val warnings = deleteTapInternal(name, request) match {
                case None => return TapAPIController.tapNotFound(name)
                case Some(w) => w
            }
            val out = new com.google.gson.JsonObject
            out.addProperty("message", "Tap deleted: " + name)
            val arr = new com.google.gson.JsonArray
            warnings.foreach(arr.add(_))
            out.add("warnings", arr)
            ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(out.toString)
        } catch {
            case _: ResourceHiddenException => TapAPIController.tapNotFound(name)
            case e: CapabilityDeniedException => PipelineAPIController.capabilityDenied(e)
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    /** Body of DELETE /tap after key validation: owner-scope check, script,
      * document ledger + staged files, run log, versions, sync state, config.
      * Shared with the catalog cascade delete and placeholder cleanup
      * (`CatalogAPIController`). Throws on a scope denial. `checkScope=false`
      * is only for `__catalog__` placeholders, which are catalog bookkeeping
      * already authorised by the catalog route's capability gate. Returns
      * warnings for the caller: a repository script file kept because it was
      * hand-edited since its recorded commit (or could not be checked), or a
      * script file kept because it is not a file this tap alone owns
      * ([[TapAPIController.deleteTapScript]]). `allTaps` is the tap listing
      * the script ownership rules read (null: the live listing, read at
      * most once and only when needed); the catalog cascade passes one
      * listing to every call. A listing that cannot be read keeps the file,
      * with the warning; the tap is still deleted.
      * None when no tap of that name exists (the leftover run log, versions
      * and sync state are still cleaned up, as before); the route maps it to
      * 404, the catalog callers tolerate it. */
    def deleteTapInternal(
        name: String,
        request: HttpServletRequest,
        checkScope: Boolean = true,
        allTaps: () => Seq[TapConfig] = null
    ): Option[Seq[String]] = {
        val warnings = Seq.newBuilder[String]
        val listing: () => Seq[TapConfig] = TapAPIController.once(Option(allTaps).getOrElse(() => TapConfigIO.listing()))
        val lookups = TapScriptOwnership.Lookups(listing, TapAPIController.once(() => CodeRepoConfigIO.readEnabled()))
        // Delete script from MinIO if it exists
        val existing = TapConfigIO.read(DatrisEnvironment.current.tapTableName, name)
        if (existing != null) {
            // Scope check: `tap:delete:owner=self` keys may only delete
            // taps they created. Loaded resource carries createdByKeyLabel.
            if (checkScope)
                CapabilityCheck.assertVisibleToWrite(request, "tap", "delete", CatalogOps.scopeContext(existing.catalog, existing.createdByKeyLabel))
            // Only the tap's own script file (or a built-in script written
            // under a name no stored tap has), used by no other stored tap, is
            // deleted; any other file is left in place with a warning. For
            // repo-backed taps the delete commits a file removal (history is
            // preserved — that's the point of the repo), unless the file was
            // hand-edited at branch head since the recorded commit: then it is
            // kept and named in a warning. Non-fatal: a dead repo connection
            // must not block deleting the tap itself.
            try warnings ++= TapAPIController.deleteTapScript(existing, TapCodeStore.forTap(existing), lookups)
            catch { case e: Exception => logger.warn("Tap script cleanup failed for '" + name + "': " + e.getMessage) }
        }

        // Document taps: also clean up staged files and ledger entries
        if (existing != null && existing.tapType == "document") {
            try {
                val ledgerTable = DatrisEnvironment.current.tapLedgerTableName
                val bucket = DatrisEnvironment.current.environment + "-config"
                val entries = TapDocumentLedgerIO.readByTap(ledgerTable, name)
                entries.foreach { e =>
                    if (e.stagedPath != null && e.stagedPath.nonEmpty) {
                        try { ObjectStoreUtil.deleteBucketObject(bucket, e.stagedPath) }
                        catch { case ex: Exception => logger.warn("Failed to delete staged doc " + e.stagedPath + ": " + ex.getMessage) }
                    }
                }
                TapDocumentLedgerIO.deleteByTap(ledgerTable, name)
            } catch {
                case ex: Exception => logger.warn("Tap ledger cleanup failed for " + name + ": " + ex.getMessage)
            }
        }

        // Run history: every TapRunner.writeRunLog inserts a row keyed by
        // "<tapName>|<runTime>" into {env}-tap-log. Without this cleanup, deleting
        // and recreating a tap with the same name would silently surface the old
        // tap's run history under the new tap.
        try {
            val tapLogTable = DatrisEnvironment.current.tapLogTableName
            val prefix = name + "|"
            val allKeys = NoSQLDbUtil.getItemsKeysByKeyName(tapLogTable, "key")
            allKeys.filter(_.startsWith(prefix)).foreach { k =>
                NoSQLDbUtil.deleteItemJSON(tapLogTable, "key", k)
            }
        } catch {
            case ex: Exception => logger.warn("Tap run-log cleanup failed for " + name + ": " + ex.getMessage)
        }

        // Definition versions, incremental-sync state and the document go
        // under the tap's lock together (plans/stories/tap-definition-writes-serialised.md,
        // N6): a save or a run finishing now either lands before the delete
        // (and its version row is deleted with the rest) or finds the tap
        // gone. A recreated tap with the same name starts from scratch: no
        // inherited history, no inherited cursor.
        val versionPaths: Option[Seq[String]] = TapConfigIO.withTapLock(name) {
            TapAPIController.deleteTapRows(
                name,
                n => EntityVersionIO.deleteAllForEntity(DatrisEnvironment.current.tapVersionTableName, n),
                n => TapStateIO.delete(n),
                n => TapConfigIO.delete(DatrisEnvironment.current.tapTableName, n)
            )
        }
        // Then, with no tap lock held (object-store reads, the tap listing):
        // GC the script objects the deleted versions pinned. Only script
        // objects no stored tap references that are the tap's own, or were
        // written under a name no stored tap has, are deleted (the same
        // listing as above); any other reference is left in place.
        versionPaths.foreach { paths =>
            try {
                TapScriptGenerator.deleteTapScripts(
                    name,
                    paths,
                    // the script step above already answered for the current reference
                    alreadyReported = Option(existing).filter(e => TapCodeStore.forTap(e) == MinioCodeStore).flatMap(e => Option(e.scriptPath)).toSet,
                    allTaps = listing
                )
            } catch {
                case ex: Exception => logger.warn("Tap version cleanup failed for " + name + ": " + ex.getMessage)
            }
        }
        TapTestPreviewCache.drop(name)
        if (existing == null) None else Some(warnings.result())
    }

    /** Repoint an existing tap at freshly written MinIO bytes unless the
      * test-before-cron gate refuses (scheduled tap, untested bytes): then the
      * stored tap stays on its tested script and the gate message is returned
      * so the caller can surface it. The new script and reference are still
      * returned to the caller either way (the wizard needs the bytes to show).
      * Callers put the message under `error` in an otherwise-200 body: the
      * wizard reads only script/scriptPath/packages/changes from these
      * responses, and MCP create_tap hands any body with `error` to the agent.
      * A caller who may not update the stored tap
      * ([[TapAPIController.mayWriteStoredTap]], asked first) never changes it:
      * [[TapAPIController.StoredTapLeftUnchanged]] is returned instead,
      * except when `logOnlyAsBefore` (review, generate, fix and optimize, for
      * a request the route gate passed only under log-only): then the tap is
      * changed as on v1.61.0. */
    private def repointUnlessGated(
        existing: TapConfig,
        newScriptPath: String,
        request: HttpServletRequest,
        note: String,
        io: TapAPIController.TapAiIO,
        logOnlyAsBefore: Boolean = false,
        kept: java.util.concurrent.atomic.AtomicReference[String] = null
    ): Option[String] =
        if (!logOnlyAsBefore && !TapAPIController.mayWriteStoredTap(request, existing)) {
            logger.info("Not repointing tap '" + LogSafe.text(existing.name) + "': the caller may not update it")
            Some(TapAPIController.StoredTapLeftUnchanged)
        } else TapCronGate.checkAiRepoint(existing, newScriptPath) match {
            case None =>
                // Same rule as the store lane: new bytes on an existing tap are a
                // definition edit and land as a new version.
                val identities = new TapScriptIdentities(t => TapScriptIdentity.of(t, io.readScript))
                def plan(base: TapConfig, idOf: TapConfig => Option[String]): (TapConfig, Option[String]) = {
                    val repointed = base.copy(scriptPath = newScriptPath)
                    // A tap that does not run its own file gets its own copy, with a
                    // version naming the caller, even for the same content.
                    val own = TapScriptOwnership.ownBuiltIn(base.name, base.scriptPath)
                    (repointed, TapScriptStoreVersioning.decide(base, repointed, incidentHeader(request), idOf, note, storedAgainCounts = !own))
                }
                // Decided on the tap as read (its script read here, outside the
                // tap's lock), then applied to the tap read again under its lock:
                // only the script reference changes, an edit made meanwhile is
                // kept, and the gate is asked again of that tap.
                plan(existing, identities(_))
                val actor = VersionActor.resolve(request)
                val author = VersionActor.author(request)
                TapScriptIdentities.underTapLock(existing.name) {
                    val fresh = io.readTap(existing.name)
                    if (fresh == null || !TapConfigIO.sameTap(existing, fresh))
                        Some("Tap '" + existing.name + "' was deleted or replaced meanwhile; it was not repointed at the new script.")
                    // Who may write it was decided on `existing` (review A2).
                    else if (TapAPIController.accessChanged(existing, fresh))
                        Some(
                            "Tap '" + existing.name + "' changed meanwhile (it was moved to another catalog or given another owner); " +
                                "it was not repointed at the new script. Try again."
                        )
                    else
                        TapCronGate.checkAiRepoint(fresh, newScriptPath) match {
                            case Some(msg) => Some(msg)
                            case None =>
                                plan(fresh, identities.known) match {
                                    case (repointed, Some(n)) => TapScriptAuthor.by(author) { io.writeVersioned(repointed, n, actor) }; None
                                    // A plain write may not move the tap to another
                                    // reference (review of 87381b69, finding 3): the same
                                    // bytes at a new path leave the tap where it is.
                                    case (repointed, None) if TapLastEditor.sameCode(fresh, repointed) => io.write(repointed); None
                                    case _ =>
                                        // The same content: the tap stays on its own script, and
                                        // the answer names that reference, not the new object.
                                        logger.info("Tap '" + existing.name + "': the new script has the same content; the tap stays on its script")
                                        if (kept != null) kept.set(fresh.scriptPath)
                                        None
                                }
                        }
                } match {
                    case Some(None) => None
                    case Some(Some(msg)) =>
                        logger.info("Not repointing tap '" + existing.name + "': " + msg)
                        Some(msg)
                    case None => Some("Tap '" + existing.name + "' kept changing; it was not repointed at the new script. Try again.")
                }
            case Some(msg) =>
                logger.info("Not repointing scheduled tap '" + existing.name + "' at untested script: " + msg)
                Some(msg)
        }

    @PostMapping(path = Array("/tap/script"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def storeScript(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, String],
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /tap/script called, tapName: " + body.get("tapName"))
            APIKeyValidator.validate(apiKey)
            storeScriptWith(body, request, TapAPIController.ProductionUploadIO)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    /** The script upload after key validation, over `io`'s store reads and
      * writes. Rule S2 ([[TapAPIController.uploadTargetRefusal]]) and, for a
      * caller held to its own tap's script file, rule S4 ([[TapAPIController.notOwnUploadRefusal]])
      * and rule S2 over its own reference ([[TapAPIController.sharedFileUploadRefusal]]) are
      * decided before anything is written; otherwise rules S4 and S5 are
      * reported after the script was stored ([[TapAPIController.reportScriptStore]]). */
    private[datris] def storeScriptWith(
        body: java.util.Map[String, String],
        request: HttpServletRequest,
        uploadIO: TapAPIController.TapScriptUploadIO
    ): ResponseEntity[String] = {
        val io = uploadIO.memoised
        try {
            val tapName = body.get("tapName")
            val script = body.get("script")
            val requestedStorage = body.get("storage")
            val baseCommitSha = body.get("baseCommitSha")
            // The explicit take-over: the caller becomes the tap's last script
            // editor. With the same content (or no script), one version of
            // the unchanged tap and nothing stored; with other content, an
            // ordinary replacement. Never implied by an ordinary store.
            val takeOver = "true".equalsIgnoreCase(String.valueOf(body.get("takeOverScript")).trim)
            val noScript = script == null || script.isEmpty

            if (tapName == null || tapName.isEmpty)
                throw new DatrisException("tapName is required")
            if (noScript && !takeOver)
                throw new DatrisException("script is required")
            // Every caller, before anything is read or written: a name whose
            // script path would have an empty, `.` or `..` segment is a 400.
            ScriptPaths.tapNameRefusal(tapName).foreach(m => throw new ValidationException(m))
            TapAPIController.restrictedRefusal(request, tapName, "update", io.readTap).foreach(return _)
            // The placeholder name rule, after a restricted session's 404 for a
            // hidden tap (so the answer says nothing of a tap it may not see):
            // a `__catalog__` name is refused unless a real tap of that name is stored.
            CatalogOps.Placeholder.scriptNameRefusal(tapName, io.readTap(tapName)).foreach(m => throw new ValidationException(m))
            val existing = io.readTap(tapName)
            // A take-over needs a stored tap: 404 as for any missing tap (a
            // tap hidden from a restricted session was answered above).
            if (takeOver && existing == null) return TapAPIController.tapNotFound(tapName)

            // Backend resolution: explicit request > the tap's current backend
            // (existing taps never switch silently) > tenant default.
            val store = io.storeFor(requestedStorage, existing)

            // Whether `script` is the content the store already holds for the
            // stored tap, by the store's own notion of the same bytes (review
            // round 2, finding 1): built-in storage reads back with lines joined
            // by "\n" and no final newline, so its identity (TapScriptIdentity.ofText)
            // decides; a repository holds the exact text. Read at most once.
            lazy val storeSame: Boolean =
                existing != null && !existing.isHttp && !noScript && store.storage == io.storeFor(null, existing).storage && {
                    val current =
                        try io.readScript(existing)
                        catch { case scala.util.control.NonFatal(_) => None }
                    current.exists(c =>
                        if (store.storage == "github") c == script else TapScriptIdentity.ofText(c) == TapScriptIdentity.ofText(script)
                    )
                }
            // A take-over of the content the tap already runs (or with no
            // script; an HTTP tap has none): one version, nothing stored.
            lazy val takeOverSame: Boolean = takeOver && existing != null && (existing.isHttp || noScript || storeSame)
            // The stored reference is the tap's own file (review round 2,
            // finding 2): only then is the same content left where it is.
            lazy val ownFile: Boolean =
                existing != null && !existing.isHttp && (
                    // Settings that cannot be read: not known to be its own
                    // file, so it is stored as before.
                    if (store.storage == "github")
                        scala.util.Try(
                            TapScriptOwnership.ownRepo(tapName, existing.scriptRepoPath, TapScriptOwnership.prefixesOf(io.repoConfig().orNull))
                        ).getOrElse(false)
                    else TapScriptOwnership.ownBuiltIn(tapName, existing.scriptPath)
                )

            // Test-before-cron, evaluated BEFORE any bytes are written: a script
            // edit on a SCHEDULED tap is refused up front, so nothing is committed
            // to the repo (or MinIO) that the tap will not be repointed at. The
            // remedy clears the cron first, after which the store is allowed. A
            // take-over of the same content changes no code and is not gated.
            if (!takeOverSame)
                TapCronGate.checkScriptStore(existing, script, t => io.readScript(t)) match {
                    case Some(msg) =>
                        return ResponseEntity.status(HttpStatus.CONFLICT).body[String]("{\"error\": \"" + msg.replace("\"", "'") + "\"}")
                    case None =>
                }

            // Rule S2: a write with no repository reference of this tap behind
            // it never replaces the file another stored tap runs from.
            TapAPIController.uploadTargetRefusal(request, tapName, store, existing, io).foreach(return _)
            // Rule S4 for a caller held to its own tap's script file: a stored repository tap whose
            // stored path is not its own file is not written through.
            TapAPIController.notOwnUploadRefusal(request, tapName, store, existing, io).foreach(return _)
            // Rule S2 for a caller held to its own tap's script file: its own
            // repository reference is not written while another stored tap
            // runs from the same file.
            TapAPIController.sharedFileUploadRefusal(request, tapName, store, existing, io).foreach(return _)
            // Rule 6: the stored target must be one the caller may load into.
            TapAPIController.scriptTargetRefusal(request, existing, io.readPipeline).foreach(return _)

            // A take-over must name a person or a key: the platform's own
            // identities never become a script editor (TapLastEditor).
            if (takeOver && existing != null && TapLastEditor.platform(VersionActor.resolve(request)))
                return ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON).body[String](
                    ApiErrors.errorBody(
                        "takeOverScript needs a signed-in user or an API key: this request is made as the platform's own identity ('" +
                            VersionActor.resolve(request) + "'), which is never a tap's script editor. Nothing was stored."
                    )
                )

            def existingReference(extra: (String, String)*): ResponseEntity[String] = referenceOf(existing, extra: _*)
            def referenceOf(t: TapConfig, extra: (String, String)*): ResponseEntity[String] = referenceWith(t, None, extra: _*)
            // `changed` (a JSON boolean) is answered by a take-over only.
            def referenceWith(t: TapConfig, changed: Option[Boolean], extra: (String, String)*): ResponseEntity[String] = {
                val same = new java.util.LinkedHashMap[String, Any]()
                same.put("scriptPath", t.scriptPath)
                same.put("storage", if (t.scriptStorage == "github") "github" else store.storage)
                same.put("scriptRepoPath", t.scriptRepoPath)
                same.put("scriptCommitSha", t.scriptCommitSha)
                extra.foreach { case (k, v) => same.put(k, v) }
                changed.foreach(c => same.put("changed", java.lang.Boolean.valueOf(c)))
                new ResponseEntity[String](new Gson().toJson(same), HttpStatus.OK)
            }

            // The take-over of the same content: one version of the unchanged
            // tap naming the caller, under the tap's lock; nothing stored, no
            // commit, no repoint, no gate, no test stamp change. A repeat by
            // the identity already recorded as the script author (the pair
            // the writer would record: on a verified approval replay, the
            // requester) writes nothing and answers `changed: false`; the
            // request's ordinary audit row carries `takeOver: true, changed:
            // false` (no row of its own).
            if (takeOverSame) {
                val actor = VersionActor.resolve(request)
                val author = VersionActor.author(request)
                // Right(Some(written)): a take-over was recorded; Right(None): the caller already holds it.
                val outcome: Either[ResponseEntity[String], Option[TapConfig]] = TapConfigIO.withTapLock(tapName) {
                    val fresh = io.readTap(tapName)
                    if (fresh == null || !TapConfigIO.sameTap(existing, fresh)) Left(TapAPIController.tapReplacedDuringSave(tapName))
                    else if (TapAPIController.accessChanged(existing, fresh) || !TapLastEditor.sameCode(existing, fresh))
                        Left(TapAPIController.tapChangedDuringWrite(tapName))
                    else if (TapScriptAuthor.sameAuthor(fresh, author)) Right(None)
                    else Right(Some(TapScriptAuthor.by(author) { io.writeVersioned(fresh, TapLastEditor.TakeOverNote, actor) }))
                }
                outcome match {
                    case Left(refused) => return refused
                    case Right(None) =>
                        val md = new com.google.gson.JsonObject
                        md.addProperty("takeOver", true)
                        md.addProperty("changed", false)
                        request.setAttribute(
                            ai.datris.audit.AuditLog.MetadataAttr,
                            TapAPIController.mergedAuditMetadata(request.getAttribute(ai.datris.audit.AuditLog.MetadataAttr), md)
                        )
                        return referenceWith(
                            existing,
                            Some(false),
                            "scriptEditor" -> actor,
                            "scriptAuthor" -> author._1,
                            "scriptAuthorKind" -> author._2
                        )
                    // The recorded script author too, so the dialog can show it.
                    case Right(Some(written)) =>
                        val recordedAs =
                            if (written != null && written.scriptAuthorKind != null)
                                Seq("scriptAuthor" -> written.scriptAuthor, "scriptAuthorKind" -> written.scriptAuthorKind)
                            else Nil
                        return referenceWith(existing, Some(true), Seq("scriptEditor" -> actor) ++ recordedAs: _*)
                }
            }

            // The same content as the tap's own stored file, and no take-over:
            // nothing is stored or written (no version; the existing reference
            // is returned), as on v1.64.0's version history. A tap that runs
            // another file, or a script the store does not read (outside the
            // tap script area), is stored again as before.
            if (!takeOver && storeSame && ownFile) return existingReference()

            // The editor sends the commit sha it opened against so a concurrent
            // external commit to the same file is a conflict, not an overwrite.
            val prior =
                if (existing != null && baseCommitSha != null && baseCommitSha.nonEmpty)
                    existing.copy(scriptCommitSha = baseCommitSha)
                else existing
            val stored = store.storeScript(tapName, script, prior, actorLabel(request))
            TapAPIController.reportScriptStore(request, tapName, existing, stored, io)

            var notRepointed: Option[String] = None
            var versionedBy: Option[String] = None
            if (existing != null) {
                val identities = new TapScriptIdentities(t => TapScriptIdentity.of(t, x => io.readScript(x)))
                val gateIds = new TapScriptIdentities(t => TapScriptIdentity.of(t))
                // The repoint of `base` (the stored tap) at the stored script:
                // Left(gate message) when a scheduled tap would be repointed at
                // untested bytes, else the tap to write and its version note.
                def repoint(
                    base: TapConfig,
                    idOf: TapConfig => Option[String],
                    gateIdOf: TapConfig => Option[String],
                    inferred: TapConfig => TapConfig
                ): Either[String, (TapConfig, Option[String])] = {
                    val repointed = base.copy(
                        scriptStorage = stored.storage,
                        scriptPath = stored.scriptPath,
                        scriptRepoPath = stored.scriptRepoPath,
                        scriptCommitSha = stored.scriptCommitSha
                    )
                    // Belt and braces behind checkScriptStore above: never repoint a
                    // SCHEDULED tap at untested bytes (the scheduler would fire them
                    // before the gated save ever runs). The new reference is still
                    // returned so the caller can test against it.
                    // A passing scratch rehearsal of exactly these bytes stamped the
                    // tap; the stamp moves onto the new reference so the scheduled
                    // tap is repointed and stays green.
                    val (gateBase, toStore) =
                        TapCronGate.carryRehearsedStamp(base, script, repointed, idOf) match {
                            case Some(carried) => (base.copy(lastTestRunScriptId = carried.lastTestRunScriptId), carried)
                            case None => (base, repointed)
                        }
                    TapCronGate.checkWith(gateBase, toStore, gateIdOf) match {
                        case Some(msg) => Left(msg)
                        case None =>
                            val stamped = inferred(toStore)
                            // Replacing an existing tap's script is a definition
                            // edit: it lands as a new version naming who made it
                            // (and the incident, when the recovery agent did).
                            // With takeOverScript, the same bytes stored again
                            // at a new reference are a version too, naming who
                            // stored them: the tap's last script editor
                            // (TapLastEditor). A stamp-only move stays a plain write.
                            Right((
                                stamped,
                                TapScriptStoreVersioning.decide(base, stamped, incidentHeader(request), idOf, storedAgainCounts = storeSame && !ownFile)
                            ))
                    }
                }
                // Decided first on the tap as read (the identities and the
                // dependency stamp are read here, outside the tap's lock) ...
                repoint(existing, identities(_), gateIds(_), identity) match {
                    case Left(msg) =>
                        notRepointed = Some(msg)
                        logger.info("POST /tap/script: not repointing scheduled tap '" + tapName + "' at untested script: " + msg)
                    case Right((planned, _)) =>
                        // Re-derive the dependency stamp from the new bytes.
                        val inferredDependsOn =
                            try {
                                val (taps, pipelines) = io.loadAll()
                                TapAPIController.stampInferredDependsOn(planned, Some(script), pipelines, taps).inferredDependsOn
                            } catch {
                                case e: Exception =>
                                    logger.warn("POST /tap/script: dependency inference failed for '" + tapName + "': " + e.getMessage)
                                    planned.inferredDependsOn
                            }
                        // ... then again on the tap read under its lock, so an edit
                        // made while the script was stored is kept: only the script
                        // reference, its test stamp and the dependency stamp change.
                        val actor = VersionActor.resolve(request)
                        val accessMoved = new java.util.concurrent.atomic.AtomicBoolean(false)
                        val written = new java.util.concurrent.atomic.AtomicBoolean(false)
                        val sameKept = new java.util.concurrent.atomic.AtomicBoolean(false)
                        val freshSeen = new java.util.concurrent.atomic.AtomicReference[TapConfig]()
                        TapScriptIdentities.underTapLock(tapName) {
                            val fresh = io.readTap(tapName)
                            if (fresh == null || !TapConfigIO.sameTap(existing, fresh)) Some("the tap was deleted or replaced while its script was stored")
                            // Rules S2-S5 and 6 were decided on `existing` (review A2).
                            else if (TapAPIController.accessChanged(existing, fresh) || fresh.targetPipeline != existing.targetPipeline) {
                                accessMoved.set(true)
                                Some("the tap was moved to another catalog, given another owner or pointed at another target while its script was stored")
                            } else
                                repoint(fresh, identities.known, gateIds.known, _.copy(inferredDependsOn = inferredDependsOn)) match {
                                    case Left(msg) => Some(msg)
                                    case Right((toWrite, Some(note))) =>
                                        TapScriptAuthor.by(VersionActor.author(request)) { io.writeVersioned(toWrite, note, actor) }; written.set(true); None
                                    // A plain write only when the code is the same (a
                                    // stamp); never another reference without a version.
                                    case Right((toWrite, None)) if TapLastEditor.sameCode(fresh, toWrite) => io.write(toWrite); None
                                    case Right(_) =>
                                        sameKept.set(true)
                                        freshSeen.set(fresh)
                                        Some("the new script has the same content as the tap's; the tap stays on its script")
                                }
                        } match {
                            case None =>
                                notRepointed = Some("Tap '" + tapName + "' kept changing; it was not repointed at the stored script. Try again.")
                                logger.info("POST /tap/script: tap '" + tapName + "' kept changing; it was not repointed")
                            case Some(Some(why)) =>
                                notRepointed = Some("Tap '" + tapName + "' was not repointed at the stored script: " + why + ".")
                                logger.info("POST /tap/script: not repointing tap '" + tapName + "': " + why)
                                if (accessMoved.get) return TapAPIController.tapChangedDuringWrite(tapName)
                                // The same content kept the tap on its script: answer its
                                // reference and drop the duplicate object just stored.
                                if (sameKept.get) {
                                    val kept = Option(freshSeen.get).getOrElse(existing)
                                    if (stored.storage != "github" && stored.scriptPath != null && stored.scriptPath != kept.scriptPath)
                                        try store.deleteScript(kept.copy(scriptStorage = stored.storage, scriptPath = stored.scriptPath))
                                        catch {
                                            case scala.util.control.NonFatal(e) =>
                                                logger.warn("POST /tap/script: duplicate script not removed: " + e.getMessage)
                                        }
                                    return referenceOf(kept)
                                }
                            case Some(None) => if (written.get) versionedBy = Some(actor)
                        }
                }
            }

            val gson = new Gson
            val response = new java.util.HashMap[String, String]()
            response.put("scriptPath", stored.scriptPath)
            response.put("storage", stored.storage)
            response.put("scriptRepoPath", stored.scriptRepoPath)
            response.put("scriptCommitSha", stored.scriptCommitSha)
            // A take-over says who the tap's last script editor now is, or why
            // the tap was not repointed.
            if (takeOver && existing != null) {
                versionedBy.foreach(a => response.put("scriptEditor", a))
                if (versionedBy.isEmpty) response.put("error", notRepointed.getOrElse("Tap '" + tapName + "' was not taken over: no new version was written."))
            }
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            case e: CodeRepoConflictException =>
                ResponseEntity.status(HttpStatus.CONFLICT).body[String]("{\"error\": \"" + e.getMessage.replace("\"", "'") + "\"}")
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    /** The incident id the recovery executor tags its calls with, if any
      * (only from the platform's own callers: AuditActor.incidentOf). */
    private def incidentHeader(request: HttpServletRequest): Option[String] =
        ai.datris.audit.AuditActor.incidentOf(request)

    private def actorLabel(request: HttpServletRequest): String =
        ResolvedKeyAccess.keyLabel(request).orNull

    /** Hand an existing tap to another user or API key, keeping its versions,
      * incremental state, ledger, run history, schedule and script. Body
      * `{"name": "<tap>", "user": "<username>"}` or `{"name": "<tap>", "key":
      * "<key label>"}`. Administrators and full-access API keys only. Only
      * the tap's owner changes: no tap version is written and the tap's
      * update time is left as it was. A run in progress finishes as it
      * started; the next run reads the new owner. */
    @PostMapping(path = Array("/tap/owner"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    @ai.datris.config.RequiresRole(Array("admin"))
    def changeTapOwner(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, String],
        request: HttpServletRequest
    ): ResponseEntity[String] =
        try {
            APIKeyValidator.validate(apiKey)
            changeTapOwnerWith(body, request, TapAPIController.ProductionOwnerChangeIO)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }

    /** `POST /tap/owner` after key validation, over `io`. The caller check
      * comes first and reads nothing; then the tap and the new owner are read
      * and the change decided ([[TapOwnerChange]]); then, under the catalog
      * lock, the tap is read again and written with only its owner changed. A
      * store failure is an error and writes nothing. */
    private[datris] def changeTapOwnerWith(
        body: java.util.Map[String, String],
        request: HttpServletRequest,
        io: TapAPIController.TapOwnerChangeIO
    ): ResponseEntity[String] = {
        def answer(status: HttpStatus, message: String): ResponseEntity[String] =
            ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body[String](ApiErrors.errorBody(message))

        if (!TapAPIController.mayChangeTapOwner(request)) {
            ai.datris.audit.AuditLog.denied(request, TapAPIController.OwnerChangeRefusal, HttpStatus.FORBIDDEN.value)
            return answer(HttpStatus.FORBIDDEN, TapAPIController.OwnerChangeRefusal)
        }
        try {
            def field(k: String): String = if (body == null) null else body.get(k)
            val name = Option(field("name")).filter(_.trim.nonEmpty).orNull
            if (name == null) return answer(HttpStatus.BAD_REQUEST, "name is required: the tap whose owner to change")

            val tap = io.readTap(name)
            if (tap == null) return TapAPIController.tapNotFound(name)
            if (TapOwnerScopeScan.placeholder(tap))
                return answer(HttpStatus.BAD_REQUEST, "'" + name + "' holds a catalog's place and has no owner to change")

            val (newLabel, resolution) = TapOwnerChange.newOwner(field("user"), field("key"), io.findUser, io.keyByLabel) match {
                case Left(reason) => return answer(HttpStatus.BAD_REQUEST, reason)
                case Right(owner) => owner
            }

            // Only a change writes the owner-change audit row. Asking for the
            // owner the tap already has writes no row of its own: the
            // request's ordinary audit entry carries `changed: false`, merged
            // into the metadata already on the request (an approved replay's
            // approval trail is kept), so it never reads as a change.
            var heldByNow: List[String] = Nil
            def done(previous: String, changed: Boolean, warnings: List[String]): ResponseEntity[String] = {
                val md = new com.google.gson.JsonObject
                md.addProperty("from", previous)
                md.addProperty("to", newLabel)
                md.addProperty("changed", changed)
                if (changed) ai.datris.audit.AuditLog.record(request, "tap", "owner-change", "tap", name, metadata = md)
                else
                    request.setAttribute(
                        ai.datris.audit.AuditLog.MetadataAttr,
                        TapAPIController.mergedAuditMetadata(request.getAttribute(ai.datris.audit.AuditLog.MetadataAttr), md)
                    )
                val out = new com.google.gson.JsonObject
                out.addProperty("name", name)
                out.addProperty("owner", newLabel)
                out.addProperty("previousOwner", previous)
                out.addProperty("changed", changed)
                val ws = new com.google.gson.JsonArray
                warnings.foreach(w => ws.add(w))
                out.add("warnings", ws)
                // The last script editors that still hold the tap's reads
                // (the dialog offers the take-over for them).
                val hb = new com.google.gson.JsonArray
                heldByNow.foreach(h => hb.add(h))
                out.add("lastScriptEditors", hb)
                ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body[String](out.toString)
            }

            // The last script editor holds the tap's callback reads whoever
            // owns it: the answer says so (whole-branch review A1), also when
            // the owner asked for is the one the tap already has, so the dialog
            // still offers the take-over.
            // A tap carrying a recorded script author is answered from the tap
            // (TapScriptAuthor.Lookup): no version history is read for it; an
            // unrecorded tap through the IO's history reads.
            val authorLookup = new TapScriptAuthor.Lookup(n => if (io.authorOutcome != null) io.authorOutcome(n) else null, n => io.lastEditor(n))
            var editorsRead: Option[List[(String, List[ai.datris.auth.TapPrincipal.Resolution])]] = None
            val lastEditor = () => {
                if (editorsRead.isEmpty) editorsRead = Some(authorLookup.editorsWith(tap, io.findUser, io.keyByLabel))
                editorsRead.get
            }
            heldByNow = TapOwnerChange.heldBy(tap, newLabel, lastEditor).map(_._1)
            val authorOutcome = () => authorLookup.outcome(tap)

            if (tap.createdByKeyLabel == newLabel)
                return done(tap.createdByKeyLabel, changed = false, TapOwnerChange.heldWarnings(tap, newLabel, lastEditor, authorOutcome))

            val decidesOnTarget = resolution match {
                case ai.datris.auth.TapPrincipal.Resolved(rk) => rk != null && !rk.isFullAccess
                case _ => false
            }
            val storedTarget =
                if (decidesOnTarget && tap.targetPipeline != null && tap.targetPipeline.trim.nonEmpty) io.readPipeline(tap.targetPipeline)
                else null
            val warnings = TapOwnerChange.decide(tap, newLabel, resolution, storedTarget, io.secretOwner, lastEditor, authorOutcome) match {
                case TapOwnerChange.Refused(reason) => return answer(HttpStatus.CONFLICT, reason)
                case TapOwnerChange.Accepted(w) => w
            }

            // Re-read and write under the lock a rename, a catalog restore and
            // a version restore hold, so a move or repoint since the decision
            // is seen before anything is written; and under the tap's lock,
            // taken inside it (catalog lock, then one tap lock), so no run or
            // test status write lands between the re-read and the write. Only
            // the owner changes.
            val previous: Either[ResponseEntity[String], Option[String]] = CatalogOps.withCatalogLock {
                TapConfigIO.withTapLock(name) {
                    val fresh = io.readTap(name)
                    if (fresh == null) Left(TapAPIController.tapNotFound(name))
                    else if (fresh.catalog != tap.catalog || fresh.targetPipeline != tap.targetPipeline) Left(TapAPIController.ownerChangeConflict(name))
                    else if (fresh.createdByKeyLabel == newLabel) Right(None)
                    else {
                        io.write(fresh.copy(createdByKeyLabel = newLabel))
                        Right(Some(fresh.createdByKeyLabel))
                    }
                }
            }
            previous match {
                case Left(refused) => refused
                case Right(None) => done(newLabel, changed = false, warnings)
                case Right(Some(from)) =>
                    logger.info(
                        "Tap owner changed: tap " + LogSafe.text(name) + " from " + LogSafe.text(String.valueOf(from)) + " to " +
                            LogSafe.text(newLabel) + " by " + LogSafe.text(String.valueOf(ai.datris.audit.AuditActor.resolve(request).label))
                    )
                    done(from, changed = true, warnings)
            }
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @PostMapping(path = Array("/tap/cron"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def generateCron(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, String]
    ): ResponseEntity[String] = {
        try {
            val description = body.get("description")
            logger.info("API endpoint POST /tap/cron called: " + description)
            APIKeyValidator.validate(apiKey)

            if (description == null || description.isEmpty)
                throw new DatrisException("Description is required")

            val prompt =
                s"""Convert this schedule description to a Quartz CRON expression (6 fields: second minute hour day-of-month month day-of-week).
                   |Return ONLY the CRON expression string, nothing else. No explanation, no quotes, no markdown.
                   |
                   |Examples:
                   |  "every hour" → 0 0 * * * ?
                   |  "every weekday at 4pm" → 0 0 16 ? * MON-FRI
                   |  "every 15 minutes" → 0 */15 * * * ?
                   |  "daily at midnight" → 0 0 0 * * ?
                   |  "twice a day at 8am and 6pm" → 0 0 8,18 * * ?
                   |
                   |Schedule: "$description"""".stripMargin

            val responseText = AIUtil.callAI(prompt)
            // LLMs occasionally wrap the cron in quotes, backticks, brackets, or
            // markdown fences. Strip them all before handing the value back.
            val cron = AIUtil.extractText(responseText).trim
                .replaceAll("(?s)^```(?:\\w+)?\\s*", "")
                .replaceAll("(?s)\\s*```$", "")
                .replaceAll("[\"'`\\[\\]]", "")
                .trim

            val gson = new Gson
            val response = new java.util.HashMap[String, String]()
            response.put("cronExpression", cron)
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @PostMapping(path = Array("/tap/brainstorm"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def brainstorm(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, Any]
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /tap/brainstorm called")
            APIKeyValidator.validate(apiKey)

            val messagesRaw = body.get("messages").asInstanceOf[java.util.List[java.util.Map[String, String]]]
            val currentDescription = Option(body.get("currentDescription")).map(_.toString).getOrElse("")
            val tapType = Option(body.get("tapType")).map(_.toString).getOrElse("structured")

            if (messagesRaw == null || messagesRaw.isEmpty)
                throw new DatrisException("messages array is required")

            val messages = messagesRaw.asScala.map { m =>
                (m.get("role"), m.get("content"))
            }.toSeq

            val response = TapBrainstormer.brainstorm(messages, currentDescription, tapType)

            val gson = new Gson
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @PostMapping(path = Array("/tap/generate"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def generateScript(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, String],
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            // The name a missing tapName stands for, made once per request so
            // the logged name is the one used.
            val fallbackName = "tap-" + System.currentTimeMillis()
            val tapName = Option(body.get("tapName")).getOrElse(fallbackName)
            val tapType = Option(body.get("tapType")).getOrElse("structured")
            logger.info("API endpoint POST /tap/generate called, tapName: " + tapName + ", tapType: " + tapType)
            APIKeyValidator.validate(apiKey)
            generateScriptWith(body, request, TapAPIController.ProductionAiIO, fallbackName)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    /** `POST /tap/generate` after key validation, every store, secret and
      * model call through `io`. A request naming no tap (missing or blank
      * `tapName`) reads and writes no stored tap and is not reported; the
      * model still gets the name a missing one stands for (`fallbackName`,
      * `tap-<millis>` made here when not given). A named tap whose script
      * path would have an empty, `.` or `..` segment
      * ([[ScriptPaths.tapNameRefusal]]) is a `400`, before any model or store
      * call. */
    private[api] def generateScriptWith(
        body: java.util.Map[String, String],
        request: HttpServletRequest,
        io: TapAPIController.TapAiIO,
        fallbackName: String = null
    ): ResponseEntity[String] = {
        try {
            val description = body.get("description")
            val named = TapAPIController.namesTap(body.get("tapName"))
            val tapName = Option(body.get("tapName")).getOrElse(Option(fallbackName).getOrElse("tap-" + System.currentTimeMillis()))
            val oldScriptPath = body.get("oldScriptPath")
            val secretName = body.get("secretName")
            val tapType = Option(body.get("tapType")).getOrElse("structured")
            // Generating for an existing tap repoints it: same visibility as an update.
            if (named) TapAPIController.restrictedRefusalIfExists(request, tapName, "update", io.readTap).foreach(return _)
            // The tap-name rule of `POST /tap/script`, before any model or store call.
            if (named) ScriptPaths.tapNameRefusal(tapName).foreach(m => throw new ValidationException(m))
            // The placeholder name rule, before any model, store or secret
            // read: a `__catalog__` name is refused unless a real tap of that
            // name is stored (a generate would repoint a placeholder, making
            // it a real tap).
            if (named) CatalogOps.Placeholder.scriptNameRefusal(tapName, io.readTap(tapName)).foreach(m => throw new ValidationException(m))

            if (description == null || description.isEmpty)
                throw new DatrisException("Description is required")

            // Field protection 8: the generator lists the secret's field names
            // in the prompt, so the same secret rule as the save path applies
            // here — a platform secret's field names are not disclosed.
            if (secretName != null && secretName.trim.nonEmpty) {
                val probe = TapConfig(name = tapName, description = "", targetPipeline = "", secretName = secretName)
                TapAPIController.tapSecretSaveProblem(probe, io.secretType, SecretNames.tapScopeEnforced) match {
                    case Some(msg) =>
                        return ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
                            .body[String]("{\"error\": " + new Gson().toJson(msg) + "}")
                    case None =>
                }
            }

            // Rule 7: a secret the caller's tap read does not cover is refused
            // with the answer a test gives, before the model. A request naming
            // no tap is judged as a tap not saved yet (no stored tap is read;
            // B1 of plans/stories/tap-placeholder-name-and-small-gaps.md), and
            // its refusal names no tap (its name is made up).
            if (secretName != null && secretName.trim.nonEmpty && TapReferenceRules.scopedTapRead(CapabilityCheck.resolvedKey(request).orNull)) {
                val stored = if (named) io.readTap(tapName) else null
                val candidate = TapConfig(
                    name = tapName,
                    description = "",
                    targetPipeline = "",
                    secretName = secretName,
                    catalog = TapAPIController.secretCatalog(request, tapName, body.get("catalog"), stored)
                )
                // A tap not saved yet with no usable catalog: the secret's owner alone is judged.
                val ownerOnly = stored == null && candidate.catalog == null
                val lookups = TapReferenceRules.Lookups(() => Nil, io.secretOwner, () => "", () => Nil)
                if (named)
                    TapAPIController
                        .referenceRefusal(request, TapReferenceRules.Generate, candidate, stored, lookups, ownerOnly)
                        .foreach(return _)
                else TapAPIController.unnamedGenerateRefusal(request, candidate, lookups, ownerOnly).foreach(return _)
            }

            val result = io.generate(description, tapName, oldScriptPath, secretName, tapType)

            // Update scriptPath in MongoDB if tap already exists
            val existing = if (named) io.readTap(tapName) else null
            val kept = new java.util.concurrent.atomic.AtomicReference[String]()
            val gateMsg =
                if (existing != null)
                    repointUnlessGated(
                        existing,
                        result.scriptPath,
                        request,
                        TapScriptStoreVersioning.ScriptGenerated,
                        io,
                        TapAPIController.passedGateOnlyInLogOnly(request),
                        kept
                    )
                else None

            val gson = new Gson
            val response = new java.util.HashMap[String, Any]()
            response.put("script", result.script)
            response.put("packages", result.packages)
            response.put("scriptPath", Option(kept.get).getOrElse(result.scriptPath))
            response.put("injectedPrompts", result.injectedPrompts)
            response.put("provider", result.provider)
            response.put("model", result.model)
            gateMsg.foreach(response.put("error", _))
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    /** Live progress of an in-flight `/tap/generate` for this tap, so a client
      * can show what the 1–3 minute blocking call is doing. `active: false`
      * means no generation is running — either it finished (the blocking call
      * carries the outcome) or none was started. Deliberately not logged per
      * call: clients poll this every couple of seconds. */
    @GetMapping(path = Array("/tap/generate/status"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def generateStatus(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestParam tap: String,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            APIKeyValidator.validate(apiKey)
            val gson = new Gson
            // A hidden tap's generation reads as "none running" for a restricted user.
            val progress =
                if (TapAPIController.restrictedRefusalIfExists(request, tap, "read").isDefined) None
                else TapGenerationProgress.get(tap)
            val response = TapAPIController.generateStatusBody(progress, System.currentTimeMillis())
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @PostMapping(path = Array("/tap/fix"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def fixScript(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, String],
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            // Parsed as before key validation, so a malformed body fails as before.
            val tapName = body.get("tapName")
            val priorIterationsJson = Option(body.get("priorIterations")).getOrElse("[]")
            val priorIterations = IterationHistoryPromptBuilder.parseFromJson(priorIterationsJson)
            logger.info("API endpoint POST /tap/fix called, tapName: " + tapName +
                ", priorIterations: " + priorIterations.size)
            APIKeyValidator.validate(apiKey)
            fixScriptWith(body, request, TapAPIController.ProductionAiIO)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    /** `POST /tap/fix` after key validation, every store and model call
      * through `io`. A request naming no tap reads and writes no stored tap.
      * A named tap whose script path would have an empty, `.` or `..` segment
      * ([[ScriptPaths.tapNameRefusal]]) is a `400`, before any model or store
      * call. */
    private[api] def fixScriptWith(
        body: java.util.Map[String, String],
        request: HttpServletRequest,
        io: TapAPIController.TapAiIO
    ): ResponseEntity[String] = {
        try {
            val tapName = body.get("tapName")
            val named = TapAPIController.namesTap(tapName)
            val script = body.get("script")
            val diagnosis = body.get("diagnosis")
            val logs = Option(body.get("logs")).getOrElse("")
            val error = Option(body.get("error")).getOrElse("")
            val oldScriptPath = body.get("oldScriptPath")
            val priorIterationsJson = Option(body.get("priorIterations")).getOrElse("[]")
            val priorIterations = IterationHistoryPromptBuilder.parseFromJson(priorIterationsJson)
            // Fixing an existing tap repoints it: same visibility as an update.
            if (named) TapAPIController.restrictedRefusalIfExists(request, tapName, "update", io.readTap).foreach(return _)
            // The tap-name rule of `POST /tap/script`, before any model or store call.
            if (named) ScriptPaths.tapNameRefusal(tapName).foreach(m => throw new ValidationException(m))
            // The placeholder name rule: fixing a script repoints the tap, so a
            // `__catalog__` name is refused unless a real tap of that name is stored.
            if (named) CatalogOps.Placeholder.scriptNameRefusal(tapName, io.readTap(tapName)).foreach(m => throw new ValidationException(m))

            if (script == null || script.isEmpty)
                throw new DatrisException("Script is required")
            if (diagnosis == null || diagnosis.isEmpty)
                throw new DatrisException("Diagnosis is required")

            val result = io.fix(tapName, script, diagnosis, logs, error, oldScriptPath, priorIterations)

            // Update scriptPath in MongoDB if tap already exists
            val existingTap = if (named) io.readTap(tapName) else null
            val kept = new java.util.concurrent.atomic.AtomicReference[String]()
            val gateMsg =
                if (existingTap != null)
                    repointUnlessGated(
                        existingTap,
                        result.scriptPath,
                        request,
                        TapScriptStoreVersioning.ScriptFixed,
                        io,
                        TapAPIController.passedGateOnlyInLogOnly(request),
                        kept
                    )
                else None

            val gson = new Gson
            val response = new java.util.HashMap[String, Any]()
            response.put("script", result.script)
            response.put("packages", result.packages)
            response.put("scriptPath", Option(kept.get).getOrElse(result.scriptPath))
            gateMsg.foreach(response.put("error", _))
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @PostMapping(path = Array("/tap/review"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def reviewScript(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, Object],
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            // Parsed as before key validation, so a malformed body fails as before.
            val tapName = Option(body.get("tapName")).map(_.toString).getOrElse("tap")
            val recordCount = Option(body.get("recordCount")).map(_.toString.toDouble.toInt).getOrElse(0)
            Option(body.get("durationMs")).map(_.toString.toDouble.toLong)
            val priorIterations = IterationHistoryPromptBuilder.parseFromJson(Option(body.get("priorIterations")).map(_.toString).getOrElse("[]"))
            logger.info(s"API endpoint POST /tap/review called, tapName: $tapName, recordCount: $recordCount, " +
                s"priorIterations: ${priorIterations.size}")
            APIKeyValidator.validate(apiKey)
            reviewScriptWith(body, request, TapAPIController.ProductionAiIO)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    /** `POST /tap/review` after key validation, every store and model call
      * through `io`. A request naming no tap (missing or blank `tapName`) is
      * a `400`, before any model or store call. A named tap whose script
      * path would have an empty, `.` or `..` segment
      * ([[ScriptPaths.tapNameRefusal]]) is a `400`, before any model or store
      * call, whether or not the model would change the script. Rule 4
      * (plans/stories/tap-save-references-in-scope-enforced.md): a caller
      * that may not update the named tap ([[TapAPIController.reviewRefusal]])
      * gets 403 before the model is called, except a request the route gate
      * passed only under log-only, which is answered as on v1.64.0. */
    private[api] def reviewScriptWith(
        body: java.util.Map[String, Object],
        request: HttpServletRequest,
        io: TapAPIController.TapAiIO
    ): ResponseEntity[String] = {
        try {
            val bodyName = Option(body.get("tapName")).map(_.toString)
            if (!bodyName.exists(TapAPIController.namesTap)) throw new ValidationException(TapAPIController.ReviewNeedsTapName)
            val tapName = bodyName.get
            val script = Option(body.get("script")).map(_.toString).getOrElse("")
            val recordCount = Option(body.get("recordCount")).map(_.toString.toDouble.toInt).getOrElse(0)
            val durationMs = Option(body.get("durationMs")).map(_.toString.toDouble.toLong).getOrElse(0L)
            val logs = Option(body.get("logs")).map(_.toString).getOrElse("")
            val oldScriptPath = Option(body.get("oldScriptPath")).map(_.toString).orNull
            val priorIterationsJson = Option(body.get("priorIterations")).map(_.toString).getOrElse("[]")
            val priorIterations = IterationHistoryPromptBuilder.parseFromJson(priorIterationsJson)
            TapAPIController.restrictedRefusalIfExists(request, tapName, "update", io.readTap).foreach(return _)
            // The tap-name rule of `POST /tap/script`, before any model or store call.
            ScriptPaths.tapNameRefusal(tapName).foreach(m => throw new ValidationException(m))
            // The placeholder name rule: a review repoints the tap, so a
            // `__catalog__` name is refused unless a real tap of that name is stored.
            CatalogOps.Placeholder.scriptNameRefusal(tapName, io.readTap(tapName)).foreach(m => throw new ValidationException(m))
            // Rule 4: review needs tap update on the named tap (not tap create).
            if (!TapAPIController.passedGateOnlyInLogOnly(request))
                TapAPIController.reviewRefusal(request, tapName, io.readTap).foreach(return _)

            if (script.isEmpty)
                throw new DatrisException("Script is required")

            val result = io.review(tapName, script, recordCount, durationMs, logs, oldScriptPath, priorIterations)

            // Persist the new scriptPath onto the TapConfig if the tap already exists.
            val kept = new java.util.concurrent.atomic.AtomicReference[String]()
            val gateMsg =
                if (result.rewritten) {
                    val existingTap = io.readTap(tapName)
                    if (existingTap != null && result.scriptPath != null && result.scriptPath != oldScriptPath)
                        repointUnlessGated(
                            existingTap,
                            result.scriptPath,
                            request,
                            TapScriptStoreVersioning.ScriptReviewed,
                            io,
                            TapAPIController.reviewPassedGateOnlyInLogOnlyBefore(request),
                            kept
                        )
                    else None
                } else None

            val gson = new Gson
            val response = new java.util.HashMap[String, Any]()
            response.put("script", result.script)
            response.put("packages", result.packages)
            response.put("scriptPath", Option(kept.get).getOrElse(result.scriptPath))
            response.put("changes", result.changes)
            response.put("rewritten", Boolean.box(result.rewritten))
            gateMsg.foreach(response.put("error", _))
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @PostMapping(path = Array("/tap/optimize"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def optimizeScript(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, Object],
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            // Parsed as before key validation, so a malformed body fails as before.
            val tapName = Option(body.get("tapName")).map(_.toString).getOrElse("tap")
            val recordCount = Option(body.get("recordCount")).map(_.toString.toDouble.toInt).getOrElse(0)
            val durationMs = Option(body.get("durationMs")).map(_.toString.toDouble.toLong).getOrElse(0L)
            val priorIterations = IterationHistoryPromptBuilder.parseFromJson(Option(body.get("priorIterations")).map(_.toString).getOrElse("[]"))
            logger.info(s"API endpoint POST /tap/optimize called, tapName: $tapName, recordCount: $recordCount, " +
                s"durationMs: $durationMs, priorIterations: ${priorIterations.size}")
            APIKeyValidator.validate(apiKey)
            optimizeScriptWith(body, request, TapAPIController.ProductionAiIO)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    /** `POST /tap/optimize` after key validation, every store and model call
      * through `io`. A request naming no tap reads and writes no stored tap;
      * the model still gets the name `tap` a missing one stands for. A named
      * tap whose script path would have an empty, `.` or `..` segment
      * ([[ScriptPaths.tapNameRefusal]]) is a `400`, before any model or store
      * call, whether or not the model would change the script. */
    private[api] def optimizeScriptWith(
        body: java.util.Map[String, Object],
        request: HttpServletRequest,
        io: TapAPIController.TapAiIO
    ): ResponseEntity[String] = {
        try {
            val bodyName = Option(body.get("tapName")).map(_.toString)
            val named = bodyName.exists(TapAPIController.namesTap)
            val tapName = bodyName.getOrElse("tap")
            val script = Option(body.get("script")).map(_.toString).getOrElse("")
            val recordCount = Option(body.get("recordCount")).map(_.toString.toDouble.toInt).getOrElse(0)
            val durationMs = Option(body.get("durationMs")).map(_.toString.toDouble.toLong).getOrElse(0L)
            val logs = Option(body.get("logs")).map(_.toString).getOrElse("")
            val oldScriptPath = Option(body.get("oldScriptPath")).map(_.toString).orNull
            val priorIterationsJson = Option(body.get("priorIterations")).map(_.toString).getOrElse("[]")
            val priorIterations = IterationHistoryPromptBuilder.parseFromJson(priorIterationsJson)
            if (named) TapAPIController.restrictedRefusalIfExists(request, tapName, "update", io.readTap).foreach(return _)
            // The tap-name rule of `POST /tap/script`, before any model or store call.
            if (named) ScriptPaths.tapNameRefusal(tapName).foreach(m => throw new ValidationException(m))
            // The placeholder name rule: an optimize repoints the tap, so a
            // `__catalog__` name is refused unless a real tap of that name is stored.
            if (named) CatalogOps.Placeholder.scriptNameRefusal(tapName, io.readTap(tapName)).foreach(m => throw new ValidationException(m))

            if (script.isEmpty)
                throw new DatrisException("Script is required")

            val opt = io.optimize(tapName, script, recordCount, durationMs, logs, oldScriptPath, priorIterations)

            val existingTap = if (named) io.readTap(tapName) else null
            val kept = new java.util.concurrent.atomic.AtomicReference[String]()
            val gateMsg =
                if (existingTap != null && opt.scriptPath != null && opt.scriptPath != oldScriptPath)
                    repointUnlessGated(
                        existingTap,
                        opt.scriptPath,
                        request,
                        TapScriptStoreVersioning.ScriptOptimized,
                        io,
                        TapAPIController.passedGateOnlyInLogOnly(request),
                        kept
                    )
                else None

            val gson = new Gson
            val response = new java.util.HashMap[String, Any]()
            response.put("script", opt.script)
            response.put("packages", opt.packages)
            response.put("scriptPath", Option(kept.get).getOrElse(opt.scriptPath))
            response.put("changes", opt.changes)
            gateMsg.foreach(response.put("error", _))
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @PostMapping(path = Array("/tap/test"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def testTap(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestParam(required = false) testLimit: Integer,
        @RequestBody tapConfig: TapConfig,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /tap/test called for tap: " + tapConfig.name + (if (testLimit != null) s" (testLimit=$testLimit)" else ""))
            APIKeyValidator.validate(apiKey)
            // A tap outside the caller's scope, or a secret it may not use,
            // is refused before anything runs.
            // One read of the stored tap, shared by the test check and the
            // script reference rule.
            val readStored: String => TapConfig = {
                val held = scala.collection.mutable.HashMap[String, Option[TapConfig]]()
                n => held.getOrElseUpdate(n, Option(TapConfigIO.read(DatrisEnvironment.current.tapTableName, n))).orNull
            }
            TapAPIController.testRefusal(request, tapConfig, readStored, TapAPIController.liveSecretOwner)
                .foreach(return _)
            // Script reference and secret rules (TapReferenceRules): refused
            // with the answer above (a script outside the tap script area: a
            // 400 naming it for a caller that holds tap read).
            if (tapConfig != null) {
                val rk = CapabilityCheck.resolvedKey(request).orNull
                val hasRef = (tapConfig.scriptPath != null && tapConfig.scriptPath.nonEmpty) ||
                    (tapConfig.scriptRepoPath != null && tapConfig.scriptRepoPath.nonEmpty)
                val hasSecret = tapConfig.secretName != null && tapConfig.secretName.trim.nonEmpty
                val stored =
                    if (
                        tapConfig.name != null && tapConfig.name.nonEmpty &&
                        ((hasRef && TapReferenceRules.limited(rk)) || (hasSecret && TapReferenceRules.scopedTapRead(rk)))
                    )
                        readStored(tapConfig.name)
                    else null
                val lookups = TapReferenceRules.Lookups(
                    TapAPIController.once(() => TapConfigIO.readAll(DatrisEnvironment.current.tapTableName)),
                    TapAPIController.liveSecretOwner,
                    TapAPIController.once(() => TapAPIController.liveRepoPathPrefix()),
                    TapAPIController.once(() => TapAPIController.liveRepoEarlierPrefixes())
                )
                // The secret is judged in the catalog the save would give the tap.
                val judged =
                    if (hasSecret && TapReferenceRules.scopedTapRead(rk))
                        tapConfig.copy(catalog = TapAPIController.secretCatalog(request, tapConfig.name, tapConfig.catalog, stored))
                    else tapConfig
                val ownerOnly = stored == null && (judged.catalog == null || judged.catalog.isEmpty)
                TapAPIController.referenceRefusal(request, TapReferenceRules.Test, judged, stored, lookups, ownerOnly).foreach(return _)
            }

            // HTTP taps have no script — a test run is just a call with testLimit set.
            val hasTestScriptRef =
                (tapConfig.scriptPath != null && tapConfig.scriptPath.nonEmpty) ||
                    (tapConfig.scriptRepoPath != null && tapConfig.scriptRepoPath.nonEmpty)
            if (!tapConfig.isHttp && !hasTestScriptRef)
                throw new DatrisException("Script path is required for testing")
            if (tapConfig.isHttp && (tapConfig.endpointUrl == null || tapConfig.endpointUrl.trim.isEmpty))
                throw new DatrisException("endpointUrl is required for testing an HTTP tap")

            // Run in test mode (no push to pipeline). testLimit > 0 tells the
            // runner to inject DATRIS_TAP_TEST_LIMIT into the script env so a
            // well-written tap script caps its source reads. Cron/manual runs
            // never set this.
            val testLimitInt: Int = if (testLimit != null && testLimit.intValue() > 0) testLimit.intValue() else 0
            val testStartMs = System.currentTimeMillis()
            // A test is held to the caller's own reads (E1b; plans/stories/tap-runs-hold-owner-scope-enforced.md).
            val result = TapRunner.run(tapConfig, mode = "test", testLimit = testLimitInt, actingAs = CapabilityCheck.resolvedKey(request))
            val testDurationMs = System.currentTimeMillis() - testStartMs
            val gson = new Gson
            // Preview off the staged file (Phase 4): the first testPreviewSize(testLimit)
            // records plus `recordsTruncated` when there were more. The staged
            // file is released once the preview is built.
            val (recordsJson, recordsTruncated) =
                try TapRunner.preview(result.staged, TapAPIController.testPreviewSize(testLimitInt))
                finally TapRunner.release(result)
            val response = new java.util.HashMap[String, Any]()
            response.put("records", recordsJson)
            if (recordsTruncated) response.put("recordsTruncated", java.lang.Boolean.TRUE)
            response.put("recordCount", Integer.valueOf(result.recordCount))
            response.put("error", result.error)
            response.put("logs", result.logs)
            response.put("dataType", result.dataType)
            response.put("columns", result.columns)
            response.put("durationMs", java.lang.Long.valueOf(testDurationMs))

            // AI explanation if there's an error, 0 records, or logs contain notable indicators.
            // "deprecat" and "warning" catch cases where the script "succeeded" but the runtime
            // output is trying to tell us something (e.g. DeprecationWarning, urllib3
            // warnings, pandas FutureWarning) — the user shouldn't have to manually ask for a
            // review when the logs are already shouting.
            val logsHaveIssues = result.logs != null && result.logs.nonEmpty && {
                val lower = result.logs.toLowerCase
                lower.contains("error") || lower.contains("exception") ||
                lower.contains("failed") || lower.contains("forbidden") ||
                lower.contains("traceback") || lower.contains("deprecat") ||
                lower.contains("warning")
            }
            // AI diagnosis reads the tap's script — HTTP taps have none, and their
            // code lives outside the platform, so Fix/Review/Optimize/Diagnose AI
            // actions don't apply to them.
            val needsExplanation = (result.error != null || result.recordCount == 0 || logsHaveIssues) && !tapConfig.isHttp
            if (needsExplanation) {
                // Read via TapCodeStore so repo-backed taps (scriptStorage == "github",
                // empty scriptPath) resolve too — a direct MinIO read throws
                // "object name must be a non-empty string" for those and the
                // diagnosis would run against an empty script.
                val script =
                    try {
                        TapCodeStore.forTap(tapConfig).readScript(tapConfig).getOrElse("")
                    } catch {
                        case e: Exception =>
                            logger.warn("Failed to read tap script for AI run explanation (tap: " + tapConfig.name + ")", e)
                            ""
                    }
                val aiExplanation = TapRunDiagnoser.explain(tapConfig.description, script, result)
                // Swallow the "all clear" response so the UI doesn't show an empty diagnosis
                // panel just because the heuristic fired on a benign warning.
                val isAllClear = aiExplanation != null &&
                    aiExplanation.trim.toLowerCase.stripSuffix(".").stripSuffix("!") == "no issues detected"
                if (aiExplanation != null && !isAllClear)
                    response.put("aiExplanation", aiExplanation)
            }

            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @PostMapping(path = Array("/tap/run"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def runTap(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, Any],
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            val name = Option(body.get("name")).map(_.toString).orNull
            val requestedMode = TapAPIController.requestedRunMode(body.get("mode"))
            logger.info("API endpoint POST /tap/run called for tap: " + name + s" (mode=$requestedMode)")
            APIKeyValidator.validate(apiKey)

            // mode=test previews the first `testLimit` records (default 20, like the UI's
            // Test button); mode=run always reads every row.
            val effectiveTestLimit = TapAPIController.resolveTestLimit(requestedMode, body.get("testLimit"))
            logger.info("POST /tap/run for tap: " + name + s" (mode=$requestedMode, testLimit=$effectiveTestLimit)")

            if (name == null || name.isEmpty)
                throw new DatrisException("Tap name is required")
            // Only run and test are modes of this route; anything else (a
            // typo, or the recovery agent's internal scratch rehearsal) is
            // refused before anything is read or run.
            TapAPIController.runModeRefusal(requestedMode).foreach(return _)

            val tapConfig = TapAPIController.tapOr404(name, Option(TapConfigIO.read(DatrisEnvironment.current.tapTableName, name))) match {
                case Left(notFound) => return notFound
                case Right(c) => c
            }

            // Scope check: `tap:run:owner=self` keys (e.g. rag-builder) may
            // only run taps they created. The loaded tap's createdByKeyLabel
            // is matched against the caller's label.
            TapAPIController.scopeRefusal(request, tapConfig, "run").foreach(return _)

            val mode = requestedMode
            // A run feeds the target pipeline: refuse one outside a restricted user's grants.
            // Every mode other than test feeds the target pipeline.
            if (mode != "test") TapAPIController.targetPipelineRefusal(request, tapConfig).foreach(return _)

            // Script reference and secret rules: a script outside the tap
            // script area (every caller) and, for a limited caller, a secret
            // its tap read does not cover refuse the run before anything runs.
            TapAPIController
                .referenceRefusal(
                    request,
                    TapReferenceRules.Run,
                    tapConfig,
                    tapConfig,
                    TapReferenceRules.Lookups(
                        () => Nil,
                        TapAPIController.liveSecretOwner,
                        () => TapAPIController.liveRepoPathPrefix(),
                        () => TapAPIController.liveRepoEarlierPrefixes()
                    )
                )
                .foreach(return _)

            // Optional per-run params. Stringify each value so the script sees
            // env vars regardless of whether the agent sent {start_date: "2026-05-01"}
            // or {limit: 1000}. Nested objects/arrays get JSON-encoded so a script
            // that wants structured params can json.loads() them back.
            val params: Map[String, String] = Option(body.get("params")) match {
                case Some(m: java.util.Map[_, _]) =>
                    val gson = new Gson
                    m.asInstanceOf[java.util.Map[String, Any]].asScala.toMap.map { case (k, v) =>
                        val sv = v match {
                            case null => ""
                            case s: String => s
                            case n: java.lang.Number => n.toString
                            case b: java.lang.Boolean => b.toString
                            case other => gson.toJson(other)
                        }
                        k -> sv
                    }
                case _ => Map.empty[String, String]
            }

            // Debounce push runs to suppress accidental duplicates (parallel tool calls,
            // double-clicks, transport retries). mode=test is read-only, no need to debounce.
            // checkAndAcceptRunDebounce returns Some(ageMs) when the request should be
            // rejected (a recent run is still inside the window), or None to proceed.
            val debouncedAgeMs: Option[Long] =
                if (mode == "run") checkAndAcceptRunDebounce(name) else None

            // mode=test with `reuseLastTest` (propose_pipeline_schema): answer from the
            // rows the tap's last successful test returned when they are still held
            // and valid, so a slow or non-deterministic source is not run twice. No
            // TapRunner.run, no lastTestRun* re-stamp. On a miss, fall through.
            val reuseHit: Option[TapTestPreviewCache.Held] =
                if (TapAPIController.reuseCandidate(mode, body.get("reuseLastTest"), params))
                    // Reused only for the identity that ran the held test when its
                    // script read through the callback; otherwise a fresh test runs.
                    TapTestPreviewCache.getFor(tapConfig, effectiveTestLimit, CapabilityCheck.resolvedKey(request))
                else None

            if (reuseHit.isDefined) {
                val response = TapAPIController.reusedTestResponse(tapConfig, reuseHit.get, effectiveTestLimit)
                logger.info(
                    "POST /tap/run for tap: " + name + " answered from the last successful test (" +
                        response.get("records").asInstanceOf[com.google.gson.JsonArray].size() + " of " +
                        reuseHit.get.recordCount + " records)"
                )
                new ResponseEntity[String](new Gson().toJson(response), HttpStatus.OK)
            } else if (debouncedAgeMs.isDefined) {
                val ageMs = debouncedAgeMs.get
                logger.info(
                    "Debounced /tap/run for tap: " + name + " — last run started " + ageMs + "ms ago (window=" + TapAPIController.runDebounceWindowMs + "ms)"
                )
                val gson = new Gson
                val response = new java.util.HashMap[String, Any]()
                response.put("tap", name)
                response.put("description", tapConfig.description)
                response.put("status", "skipped")
                response.put("mode", mode)
                response.put("targetPipeline", tapConfig.targetPipeline)
                response.put("persisted", java.lang.Boolean.FALSE)
                response.put("persistedReason", "debounced")
                response.put(
                    "error",
                    "Tap '" + name + "' was triggered " + ageMs + " ms ago; ignoring this duplicate request " +
                        "(debounce window: " + TapAPIController.runDebounceWindowMs + " ms). Wait for the in-flight " +
                        "run to finish, then check `get_pipeline_status` or `get_tap_logs` for the outcome."
                )
                response.put("recordCount", Integer.valueOf(0))
                new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
            } else {

                // Identity of the script this test runs, captured BEFORE the run so a
                // script replaced mid-test never has the old script's rows held under it.
                val testedScriptId: Option[String] = if (mode != "run") TapScriptIdentity.of(tapConfig) else None

                // A test is held to the caller; a run to the owner and last editor,
                // plus the caller's catalog and ownership limits (E1b).
                val result =
                    TapRunner.run(tapConfig, mode = mode, testLimit = effectiveTestLimit, params = params, actingAs = CapabilityCheck.resolvedKey(request))

                // Save test run status when not pushing to pipeline
                if (mode != "run") {
                    // Status churn: no version minted. Only the lastTestRun*
                    // fields are applied to the stored tap (an edit, owner change
                    // or delete made during the test is kept). The stamp (its
                    // script identity read) is computed before the tap's lock.
                    val stamped = TapAPIController.stampTestResult(tapConfig, result, TapAPIController.nowStamp())
                    TapConfigIO.updateRunState(tapConfig)(TapConfigIO.testFieldsOf(stamped))
                }

                val gson = new Gson

                // Records policy:
                //   - mode=run: omit records entirely. They are in transit to the destination;
                //     the agent must verify via get_pipeline_status, not from this body.
                //     `recordCount` is enough to summarize what was submitted. (TapRunner
                //     already released the tap's staging directory.)
                //   - mode=test: include records as a preview read off the staged file,
                //     capped at TapAPIController.testPreviewSize(testLimit) (the requested
                //     limit up to 500, else 20); `recordsTruncated=true`
                //     when we trimmed it. The staged file is released after the preview.
                val (recordsToReturn, recordsTruncated): (com.google.gson.JsonElement, Boolean) =
                    if (mode == "run") (null, false)
                    else
                        try TapRunner.preview(result.staged, TapAPIController.testPreviewSize(effectiveTestLimit))
                        finally TapRunner.release(result)

                if (mode != "run")
                    TapAPIController.holdTestPreview(
                        TapTestPreviewCache,
                        tapConfig,
                        result,
                        recordsToReturn,
                        recordsTruncated,
                        effectiveTestLimit,
                        paramsSent = params.nonEmpty,
                        scriptId = testedScriptId,
                        tester = CapabilityCheck.resolvedKey(request)
                    )

                val hasTargetPipeline = tapConfig.targetPipeline != null && tapConfig.targetPipeline.nonEmpty
                val persisted = mode == "run" && hasTargetPipeline && result.error == null && result.recordCount > 0
                val persistedReason: String =
                    if (persisted) null
                    else if (mode != "run") "test_mode"
                    else if (result.error != null) "run_error"
                    else if (result.recordCount == 0) "no_records"
                    else if (!hasTargetPipeline) "no_target_pipeline"
                    else "unknown"
                val response = new java.util.HashMap[String, Any]()
                response.put("tap", name)
                response.put("description", tapConfig.description)
                response.put("status", if (result.error == null) "success" else "failure")
                response.put("mode", mode)
                // The pipeline the rows were loaded into (a rename of the
                // target during the run is followed); else the tap's target.
                response.put("targetPipeline", TapAPIController.reportedTarget(tapConfig, result))
                response.put("persisted", java.lang.Boolean.valueOf(persisted))
                if (persistedReason != null) response.put("persistedReason", persistedReason)
                if (result.publisherToken != null) response.put("publisherToken", result.publisherToken)
                if (result.pipelineTokens != null && !result.pipelineTokens.isEmpty) response.put("pipelineTokens", result.pipelineTokens)
                if (recordsToReturn != null) response.put("records", recordsToReturn)
                if (recordsTruncated) response.put("recordsTruncated", java.lang.Boolean.TRUE)
                response.put("recordCount", Integer.valueOf(result.recordCount))
                response.put("error", result.error)
                response.put("logs", result.logs)
                response.put("dataType", result.dataType)
                response.put("columns", result.columns)
                new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
            } // end else (non-debounced path)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    /** Atomically check + accept the run-debounce window for a tap. Returns Some(ageMs)
     *  when a recent run is still inside the window (caller should reject), or None when
     *  the slot is now reserved for the caller to proceed. */
    private def checkAndAcceptRunDebounce(tapName: String): Option[Long] = {
        val dedupKey = "global::" + tapName
        val now = System.currentTimeMillis()
        val accepted = new java.util.concurrent.atomic.AtomicBoolean(false)
        TapAPIController.recentRunStarts.compute(
            dedupKey,
            (_, existing) => {
                if (existing != null && (now - existing.longValue()) < TapAPIController.runDebounceWindowMs)
                    existing
                else {
                    accepted.set(true)
                    java.lang.Long.valueOf(now)
                }
            }
        )
        if (accepted.get()) None
        else Some(now - TapAPIController.recentRunStarts.get(dedupKey).longValue())
    }

    @GetMapping(path = Array("/tap/state"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def getTapState(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestParam name: String,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint GET /tap/state called for tap: " + name)
            APIKeyValidator.validate(apiKey)
            TapAPIController.restrictedRefusal(request, name, "read").foreach(return _)

            val row = TapStateIO.read(name)
            val gson = new Gson
            val response = new java.util.HashMap[String, Any]()
            response.put("tap", name)
            // Parse the stored blob back to an object so the response nests it as JSON
            // rather than a double-encoded string.
            response.put("state", if (row != null && row.state != null) JsonParser.parseString(row.state) else JsonNull.INSTANCE)
            if (row != null) {
                response.put("updatedAt", row.updatedAt)
                response.put("updatedBy", row.updatedBy)
            }
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @PostMapping(path = Array("/tap/state"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def setTapState(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, Any],
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            val name = Option(body.get("name")).map(_.toString).orNull
            logger.info("API endpoint POST /tap/state called for tap: " + name)
            APIKeyValidator.validate(apiKey)

            if (name == null || name.isEmpty)
                throw new DatrisException("Tap name is required")
            TapAPIController.restrictedRefusal(request, name, "update").foreach(return _)
            TapAPIController.tapOr404(name, Option(TapConfigIO.read(DatrisEnvironment.current.tapTableName, name))) match {
                case Left(notFound) => return notFound
                case Right(_) =>
            }

            val gson = new Gson
            // `state` must be a JSON object (the same shape the wrapper accepts from
            // DATRIS_STATE). An empty object {} is a valid "reset to first-run" value.
            val stateJson: String = body.get("state") match {
                case m: java.util.Map[_, _] => gson.toJson(m)
                case null => throw new DatrisException("state object is required (use {} to reset, or DELETE /tap/state)")
                case other => throw new DatrisException("state must be a JSON object, got: " + other.getClass.getSimpleName)
            }

            val sdf = new java.text.SimpleDateFormat(DatrisEnvironment.current.dateFormat)
            sdf.setTimeZone(java.util.TimeZone.getTimeZone(DatrisEnvironment.current.dateTimezone))
            TapStateIO.write(TapState(name, stateJson, sdf.format(new java.util.Date()), "manual"))

            val response = new java.util.HashMap[String, Any]()
            response.put("tap", name)
            response.put("state", JsonParser.parseString(stateJson))
            response.put("message", "State saved. The next run receives it via DATRIS_TAP_STATE.")
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @DeleteMapping(path = Array("/tap/state"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def deleteTapState(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestParam name: String,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint DELETE /tap/state called for tap: " + name)
            APIKeyValidator.validate(apiKey)
            TapAPIController.restrictedRefusal(request, name, "update").foreach(return _)

            TapStateIO.delete(name)
            new ResponseEntity[String](
                "{\"message\": \"State reset for tap: " + name + ". The next run starts from scratch (full fetch).\"}",
                HttpStatus.OK
            )
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @GetMapping(path = Array("/tap/ledger"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def getTapLedger(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestParam name: String,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint GET /tap/ledger called for tap: " + name)
            APIKeyValidator.validate(apiKey)
            TapAPIController.restrictedRefusal(request, name, "read").foreach(return _)

            val entries = TapDocumentLedgerIO.readByTap(DatrisEnvironment.current.tapLedgerTableName, name).asJava
            val gson = new Gson
            new ResponseEntity[String](gson.toJson(entries), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }

    @DeleteMapping(path = Array("/tap/ledger"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def deleteTapLedger(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestParam name: String,
        @RequestParam(required = false) uri: String,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint DELETE /tap/ledger called for tap: " + name + (if (uri != null) ", uri: " + uri else ""))
            APIKeyValidator.validate(apiKey)
            TapAPIController.restrictedRefusal(request, name, "update").foreach(return _)

            val ledgerTable = DatrisEnvironment.current.tapLedgerTableName
            val bucket = DatrisEnvironment.current.environment + "-config"

            if (uri != null && uri.nonEmpty) {
                // Delete one entry, plus its staged file
                val entry = TapDocumentLedgerIO.read(ledgerTable, name, uri)
                if (entry != null && entry.stagedPath != null && entry.stagedPath.nonEmpty) {
                    try { ObjectStoreUtil.deleteBucketObject(bucket, entry.stagedPath) }
                    catch { case ex: Exception => logger.warn("Failed to delete staged doc " + entry.stagedPath + ": " + ex.getMessage) }
                }
                TapDocumentLedgerIO.delete(ledgerTable, name, uri)
                new ResponseEntity[String]("{\"message\": \"Ledger entry deleted\"}", HttpStatus.OK)
            } else {
                // Clear the entire ledger for this tap + all staged files
                val entries = TapDocumentLedgerIO.readByTap(ledgerTable, name)
                entries.foreach { e =>
                    if (e.stagedPath != null && e.stagedPath.nonEmpty) {
                        try { ObjectStoreUtil.deleteBucketObject(bucket, e.stagedPath) }
                        catch { case ex: Exception => logger.warn("Failed to delete staged doc " + e.stagedPath + ": " + ex.getMessage) }
                    }
                }
                TapDocumentLedgerIO.deleteByTap(ledgerTable, name)
                new ResponseEntity[String]("{\"message\": \"Ledger cleared: " + entries.size + " entries\"}", HttpStatus.OK)
            }
        } catch {
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ApiErrors.internal(e)
        }
    }
}
