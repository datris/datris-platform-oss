package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActor, AuditActorInfo, AuditEntry, AuditLog}
import ai.datris.auth.CapabilityCheck
import ai.datris.model.{ResolvedKey, TapConfig}
import com.google.gson.JsonObject
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.{Logger, LoggerFactory}

import java.time.{Instant, LocalDate, ZoneOffset}
import java.util.concurrent.ConcurrentHashMap

/** The run-time lines of plans/stories/tap-runs-hold-owner-scope.md and
  * plans/stories/tap-runs-hold-owner-scope-enforced.md, naming the tap, the
  * pipeline and the identity.
  *
  * Refusals (the feed rule at a push run, a load-checked key's save of a tap
  * whose target does not exist, a script upload whose stored target the
  * caller may not load into): one WARN line and one audit row with outcome
  * `denied` (metadata `enforced: true`) for every refusal made on a
  * request; a scheduled run or retry (`trigger` "cron") refused on every
  * tick is recorded at most once per tap, rule and owner a UTC day. Callback
  * reads a run's held token refused (rules 1 and 2): one WARN line and one
  * `tap/reads-narrowed` row (outcome `denied`), once per tap and refused read
  * a UTC day for scheduled runs, every time otherwise. Nothing here changes an
  * outcome: every entry point catches everything, never throws, never marks
  * a request as audited and adds no store read. Catalog placeholder taps are
  * never reported.
  *
  * The once-a-day map is bounded ([[MaxEntries]]); a restart or an overflow
  * resets it, which costs at most one extra line. */
object TapOwnerScopeReport {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    val FeedOutsideOwnerAction = "feed-outside-owner-scope"
    val OwnerUnresolvedAction = "owner-unresolved"
    val ReadsNarrowedAction = "reads-narrowed"

    /** A load-checked API key named a target pipeline that does not exist (save, restore, run, ordered enable). */
    val TargetMissingAction = "target-missing"

    /** A script upload whose stored target the caller may not load into. */
    val ScriptTargetRefusedAction = "script-target-refused"

    /** Entries the de-duplication keeps before it drops earlier days, then everything. */
    val MaxEntries = 10000

    private val seen = new ConcurrentHashMap[String, java.lang.Long]()

    /** The current UTC day (epoch day). A spec seam. */
    @volatile private[util] var today: () => Long = () => LocalDate.now(ZoneOffset.UTC).toEpochDay

    /** True the first time `key` is marked on the current UTC day. Past
      * [[MaxEntries]] entries, the entries of earlier days are dropped, then,
      * if still over, every entry but `key`. */
    private[util] def firstToday(key: String): Boolean = {
        val d = today()
        val prev = seen.put(key, d)
        if (seen.size > MaxEntries) {
            seen.entrySet().removeIf(e => e.getValue.longValue != d)
            if (seen.size > MaxEntries) { seen.clear(); seen.put(key, d) }
        }
        prev == null || prev.longValue != d
    }

    /** Entries in the de-duplication map (specs). */
    private[util] def seenSize: Int = seen.size

    /** Specs written against the report thread of the report-only release:
      * every line and row is now written on the calling thread, so there is
      * nothing to wait for. Always true. */
    private[util] def awaitIdle(timeoutMs: Long = 10000L): Boolean = true

    private def safe(what: String)(body: => Unit): Unit =
        try body
        catch {
            case e: Throwable if scala.util.control.NonFatal(e) =>
                logger.debug("Tap owner access line skipped (" + what + "): " + e.getMessage)
        }

    private def metadata(rule: String, pipeline: String, identity: (String, String), enforced: Boolean = false): JsonObject = {
        val md = new JsonObject()
        md.addProperty("rule", rule)
        md.addProperty("pipeline", pipeline)
        md.addProperty(identity._1, identity._2)
        md.addProperty("enforced", enforced)
        md
    }

    private def q(s: String): String = "'" + s + "'"

    /** The current environment, so two tenants' once-a-day entries never share a key. */
    private def envKey: String = Option(ai.datris.model.DatrisEnvironment.current).map(e => String.valueOf(e.environment)).getOrElse("null")

    private val OwnerChange = "(Catalog, the tap's Change owner action, or POST /api/v1/tap/owner)"

    // ------------------------------------------------------------ rules 3 and 4: the feed rule

    private def notRun(tap: TapConfig): String = "Tap " + q(tap.name) + " was not run: its owner "

    /** True when `error` is the run error of a feed refusal of the tap named
      * `tapName` ([[feedOutsideOwnerError]], [[ownerUnresolvedError]]). The
      * scheduler asks no AI fix suggestion and opens no incident for it:
      * the error already says what a person must change, and the refusal
      * repeats on every run until then. */
    def isFeedRefusal(tapName: String, error: String): Boolean =
        tapName != null && error != null && error.startsWith("Tap " + q(tapName) + " was not run: its owner ") &&
            !error.contains("could not be checked")

    /** The run error of a push run refused because the owner may not load
      * into the stored target (rule 3). */
    def feedOutsideOwnerError(tap: TapConfig): String =
        notRun(tap) + "may not load into the target pipeline " + q(tap.targetPipeline) +
            ". Give the owner load access to that pipeline, point the tap at a pipeline its owner may load into, or have an administrator " +
            "change the tap's owner " + OwnerChange + " to a user or key that may load into it."

    /** The run error of a push run refused because the owner no longer
      * exists (rule 4). */
    def ownerUnresolvedError(tap: TapConfig): String =
        notRun(tap) + q(String.valueOf(tap.createdByKeyLabel)) +
            " no longer exists (a revoked key or a deleted user), so it may not feed the target pipeline " + q(tap.targetPipeline) +
            ". Have an administrator change the tap's owner " + OwnerChange + " to a current user or key."

    /** The audit actor of a refusal on a run: the caller of a manual run or
      * test (lead ruling 4), the system for an unattended run. */
    private[util] def actorOf(trigger: String, actingAs: Option[ResolvedKey]): AuditActorInfo =
        actingAs.filter(rk => rk != null && trigger != "cron") match {
            case Some(rk) => AuditActor.from(Some(rk), None, None, None)
            case None => AuditActorInfo.System
        }

    /** The feed rule refused a push run of `tap` before its script ran
      * (`action` [[FeedOutsideOwnerAction]] or [[OwnerUnresolvedAction]];
      * `message` the run's error). One WARN line and one `tap/<action>`
      * audit row (outcome `denied`, metadata `rule`, `pipeline`, `owner`,
      * `trigger`, `enforced: true`, and `reason` when given: `owner-load-checked`
      * for an owner whose loads are checked but which is not limited, E9;
      * `owner-label-is-key` for an owner `anonymous` that is a live key's
      * label, E7; actor: the caller of a manual run, the system otherwise):
      * for a scheduled run or retry (`trigger` "cron") at most once per tap,
      * rule and owner a UTC day; for any other run every time. Never throws. */
    def feedRefused(
        tap: TapConfig,
        action: String,
        trigger: String,
        message: String,
        actingAs: Option[ResolvedKey] = None,
        reason: String = null
    ): Unit =
        safe("feed refused") {
            if (tap == null) return
            val scheduled = trigger == "cron"
            if (scheduled && !firstToday(action + "|refused|" + envKey + "|" + tap.name + "|" + tap.createdByKeyLabel)) return
            logger.warn(
                LogSafe.text(message) + " (owner " + q(LogSafe.text(String.valueOf(tap.createdByKeyLabel))) + "; " +
                    (if (scheduled) "scheduled run, recorded once a day for this tap and owner" else String.valueOf(trigger) + " run") + ")"
            )
            val md = metadata(action, tap.targetPipeline, "owner" -> tap.createdByKeyLabel, enforced = true)
            md.addProperty("trigger", trigger)
            if (reason != null) md.addProperty("reason", reason)
            submitDenied(tap, action, actorOf(trigger, actingAs), md)
        }

    private def submitDenied(tap: TapConfig, action: String, actor: AuditActorInfo, md: JsonObject): Unit =
        if (AuditLog.enabled)
            AuditLog.submit(
                AuditEntry(
                    ts = Instant.now(),
                    actor = actor,
                    category = "tap",
                    action = action,
                    resourceType = Some("tap"),
                    resourceName = Option(tap.name),
                    outcome = "denied",
                    metadata = Some(md)
                )
            )

    // ------------------------------------------------------------ rules 1 and 2: callback reads

    /** The run's held token refused the callback reads `refusals`
      * (TapRunTokens.Refusal lines: method, route pattern, status, the
      * identity kind; no item names). One WARN line and one
      * `tap/reads-narrowed` audit row (outcome `denied`, metadata `mode`,
      * `trigger`, `refused`, `enforced: true`; actor the caller of a test or
      * manual run, the system otherwise): for a scheduled run or retry at
      * most once per tap and refused read a UTC day; for any other run every
      * time. Catalog placeholders are never recorded. Never throws. */
    def callbackRefused(tap: TapConfig, mode: String, trigger: String, actingAs: Option[ResolvedKey], refusals: List[String]): Unit =
        safe("callback refused") {
            if (tap == null || refusals == null || refusals.isEmpty || TapOwnerScopeScan.placeholder(tap)) return
            val scheduled = trigger == "cron" && mode != "test"
            val lines = if (scheduled) refusals.filter(r => firstToday(ReadsNarrowedAction + "|" + envKey + "|" + tap.name + "|" + r)) else refusals
            if (lines.isEmpty) return
            logger.warn(
                "Tap " + q(LogSafe.text(tap.name)) + ": platform reads refused on a " + (if (mode == "test") "test" else String.valueOf(trigger) + " run") +
                    " (its reads are held to the access of its owner, last editor or caller): " + lines.map(LogSafe.text).mkString("; ") +
                    (if (scheduled) " (recorded once a day per refused read)" else "")
            )
            val md = new JsonObject()
            md.addProperty("rule", "reads-narrowed")
            md.addProperty("mode", mode)
            md.addProperty("trigger", trigger)
            val arr = new com.google.gson.JsonArray()
            lines.foreach(arr.add)
            md.add("refused", arr)
            md.addProperty("enforced", true)
            submitDenied(tap, ReadsNarrowedAction, actorOf(if (mode == "test") "manual" else trigger, actingAs), md)
        }

    // ------------------------------------------------------------ rules 5 and 6: save and script upload

    /** One WARN line and one `tap/<action>` audit row (outcome `denied`,
      * the request's actor, metadata `rule`, `pipeline`, `caller`,
      * `enforced: true`) for a refusal made on `request`. */
    private def refusedOnRequest(request: HttpServletRequest, tap: TapConfig, action: String, line: String): Unit = {
        val label = CapabilityCheck.resolvedKey(request).map(_.label).orNull
        logger.warn(LogSafe.text(line) + " (" + (if (request == null) "no request" else request.getMethod + " " + request.getRequestURI) + " by " + q(
            LogSafe.text(label)
        ) + ")")
        if (AuditLog.enabled)
            AuditLog.submit(
                AuditEntry(
                    ts = Instant.now(),
                    actor = AuditActor.resolve(request),
                    category = "tap",
                    action = action,
                    resourceType = Some("tap"),
                    resourceName = Option(tap.name),
                    outcome = "denied",
                    request = Option(request).map(AuditLog.requestInfo),
                    metadata = Some(metadata(action, tap.targetPipeline, "caller" -> label, enforced = true)),
                    approval = AuditActor.approvalOf(request)
                )
            )
    }

    /** Rule 5 refused: an API key whose loads are checked named a target
      * pipeline that does not exist (`TapAPIController.targetPipelineRefusal`:
      * a save, a version or catalog restore, a manual run, an ordered
      * enable). One WARN line and one `tap/target-missing` audit row, every
      * time. Never throws. */
    def targetMissingRefused(request: HttpServletRequest, tap: TapConfig): Unit =
        safe("target missing") {
            if (tap == null) return
            refusedOnRequest(
                request,
                tap,
                TargetMissingAction,
                "Tap " + q(tap.name) + " was refused: its target pipeline " + q(tap.targetPipeline) +
                    " does not exist, and an API key whose loads are checked may not name a pipeline that does not exist; create the pipeline before the tap"
            )
        }

    // ------------------------------------------------------------ script references and secrets
    // plans/stories/tap-save-references-in-scope.md rules 3 and 5-8, refused since
    // plans/stories/tap-save-references-in-scope-enforced.md.

    val ReferenceWouldBeRefusedAction = "reference-would-be-refused"

    /** A script reference or secret rule refused this `site` (save, test,
      * restore, run, generate) of `tapName` for the request's caller
      * (plans/stories/tap-save-references-in-scope-enforced.md): one WARN
      * line and one `tap/reference-would-be-refused` audit row (outcome
      * `denied`, metadata `rule`, `site`, `enforced: true`) for every
      * refusal. `reason` names nothing of another tap. Never marks the
      * request as audited; never throws. */
    def referenceRefused(request: HttpServletRequest, tapName: String, rule: Int, site: String, reason: String): Unit =
        safe("reference refused") {
            reportReference(
                request,
                tapName,
                rule.toString,
                site,
                reason,
                "The request was refused (script reference and secret rule " + rule + ").",
                enforced = true
            )
        }

    /** Rule 7 refused a `POST /tap/generate` that names no tap
      * (plans/stories/tap-placeholder-name-and-small-gaps.md, Gap B): as
      * [[referenceRefused]], but the line and the row name no tap (the
      * request's tap name is made up), so the audit row has no resource
      * name. Never marks the request as audited; never throws. */
    def unnamedReferenceRefused(request: HttpServletRequest, rule: Int, site: String, reason: String): Unit =
        safe("reference refused") {
            reportReference(
                request,
                null,
                rule.toString,
                site,
                reason,
                "The request was refused (script reference and secret rule " + rule + ").",
                enforced = true,
                unnamed = true
            )
        }

    /** Rules S4 and S5 of plans/stories/tap-script-store-writes-and-deletes-in-scope.md
      * at the script upload (`site` "script"): the upload went ahead as
      * before, and a later release changes it as `later` says (the whole
      * closing text of the line). One WARN line
      * and one `tap/reference-would-be-refused` audit row (metadata `rule`
      * S4 or S5, `site`, `enforced: false`), at most once per environment,
      * tap and rule a UTC day. `reason` names nothing of another tap. Never
      * marks the request as audited; never throws. */
    def scriptStoreWouldChange(request: HttpServletRequest, tapName: String, rule: String, site: String, reason: String, later: String): Unit =
        safe("script store") {
            reportReference(request, tapName, rule, site, reason, later)
        }

    /** Rule S4 enforced for a caller held to its own tap's script file, at
      * the script upload (`site` "script") or the catalog restore (`site`
      * "catalog-restore"): the upload or restore was refused and nothing was
      * written (`later` says which). One WARN line and one
      * `tap/reference-would-be-refused` audit row (outcome `denied`, metadata
      * `rule`, `site`, `enforced: true`) for every refusal. `reason` names
      * nothing of another tap. Never marks the request as audited; never
      * throws. */
    def scriptStoreRefused(
        request: HttpServletRequest,
        tapName: String,
        rule: String,
        site: String,
        reason: String,
        later: String = "The upload was refused and nothing was written."
    ): Unit =
        safe("script store refused") {
            reportReference(request, tapName, rule, site, reason, later, enforced = true)
        }

    private def reportReference(
        request: HttpServletRequest,
        tapName: String,
        rule: String,
        site: String,
        reason: String,
        later: String,
        enforced: Boolean = false,
        unnamed: Boolean = false
    ): Unit = {
        // No name, nothing to report. A catalog placeholder never reaches a
        // report: the only reports (script uploads) are refused for a
        // placeholder name before anything runs (CatalogOps.Placeholder.
        // scriptNameRefusal), so a tap named with the prefix that gets here
        // is a real tap and is reported like any other.
        if ((tapName == null || tapName.isEmpty) && !unnamed) return
        val env = Option(ai.datris.model.DatrisEnvironment.current).map(e => String.valueOf(e.environment)).getOrElse("null")
        if (!enforced && !firstToday(ReferenceWouldBeRefusedAction + "|" + env + "|" + rule + "|" + tapName)) return
        val label = CapabilityCheck.resolvedKey(request).map(_.label).orNull
        val subject = if (unnamed) "A tap request naming no tap" else "Tap " + q(LogSafe.text(tapName))
        logger.warn(subject + ": " + reason + " (" + site + " by " + q(LogSafe.text(label)) + "). " + later)
        if (AuditLog.enabled) {
            val md = new JsonObject()
            md.addProperty("rule", rule)
            md.addProperty("site", site)
            md.addProperty("enforced", enforced)
            AuditLog.submit(
                AuditEntry(
                    ts = Instant.now(),
                    actor = AuditActor.resolve(request),
                    category = "tap",
                    action = ReferenceWouldBeRefusedAction,
                    resourceType = Some("tap"),
                    resourceName = Option(tapName),
                    outcome = if (enforced) "denied" else "warning",
                    request = Option(request).map(AuditLog.requestInfo),
                    metadata = Some(md),
                    approval = AuditActor.approvalOf(request)
                )
            )
        }
    }

    /** Rule 6 refused: `POST /tap/script` for the stored `tap`, whose stored
      * target the caller may not load into (the save-time target rule). One
      * WARN line and one `tap/script-target-refused` audit row, every time;
      * nothing was stored. Never throws. */
    def scriptTargetRefused(request: HttpServletRequest, tap: TapConfig): Unit =
        safe("script target") {
            if (tap == null) return
            refusedOnRequest(
                request,
                tap,
                ScriptTargetRefusedAction,
                "A script upload for tap " + q(tap.name) + " was refused and nothing was stored: the caller may not load into its target pipeline " +
                    q(tap.targetPipeline) + "; point the tap at a pipeline the caller may load into and save it first, or store the script as a user or key that may load into this one"
            )
        }
}
