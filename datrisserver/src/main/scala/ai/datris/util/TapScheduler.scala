package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisEnvironment, TapConfig, TapRunLog}
import com.google.gson.Gson
import org.quartz.CronExpression
import org.slf4j.{Logger, LoggerFactory}

import java.text.SimpleDateFormat
import java.util.{Date, TimeZone}

object TapScheduler {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    /** tap name -> the last unparseable cron value already logged for it. Taps
      * stored with a bad cron before save-time validation (story
      * plans/stories/tap-cron-validation.md) would otherwise log an ERROR on
      * every 30 s tick forever. A changed bad value is news again; an entry is
      * dropped when the tap's cron parses or the tap leaves the tick. */
    private val invalidCronWarned = new java.util.concurrent.ConcurrentHashMap[String, String]()

    /** One warning per period in which the strict audit gate is closed. */
    private val auditGateLogged = new java.util.concurrent.atomic.AtomicBoolean(false)

    /** Test seam: replaces the background cron run (null = TapRunner). */
    @volatile private[util] var fireOverride: TapConfig => Unit = null

    /** Test seam: forget which bad crons have already been logged. */
    private[util] def resetInvalidCronWarnings(): Unit = invalidCronWarned.clear()

    def checkSchedules(): Unit =
        checkSchedules(TapConfigIO.readAll(DatrisEnvironment.current.tapTableName), new Date())

    /** One scheduler tick over the given taps. A null / blank cron is
      * "unscheduled" and skipped silently (taps stored with "" before blank
      * normalisation at save time must not log an error every tick). */
    private[util] def checkSchedules(taps: Seq[TapConfig], now: Date): Unit = {
        // A tap this process marked running with no run of it live here (its
        // final status write failed) is stored as failed; this tick still sees
        // it running and skips it, the next one schedules it
        // (plans/stories/tap-definition-writes-serialised.md, Decision 5).
        TapRunningReset.onTick(taps)
        // Strict evidence mode: a scheduled run is an audited action, so no
        // tap fires while the audit log cannot take entries. Due taps fire on
        // the first tick after it recovers (the anchor is the last run).
        if (!ai.datris.audit.AuditLog.acceptingWrites) {
            if (auditGateLogged.compareAndSet(false, true))
                logger.warn("TapScheduler: skipping scheduled and retry runs while the audit log is not accepting entries (AUDIT_LOG_STRICT)")
            return
        }
        if (auditGateLogged.compareAndSet(true, false))
            logger.info("TapScheduler: audit log accepting entries again; scheduled runs resume")
        taps.foreach(tap => {
            val scheduled = tap.cronExpression != null && tap.cronExpression.trim.nonEmpty
            if (scheduled && tap.enabled && tap.lastRunStatus != "running") {
                try {
                    val cron = new CronExpression(tap.cronExpression)
                    // Parsed: any earlier complaint about this tap is stale, so a
                    // later breakage logs again.
                    invalidCronWarned.remove(tap.name)
                    cron.setTimeZone(TimeZone.getTimeZone(DatrisEnvironment.current.dateTimezone))
                    val sdf = new SimpleDateFormat(DatrisEnvironment.current.dateFormat)
                    sdf.setTimeZone(TimeZone.getTimeZone(DatrisEnvironment.current.dateTimezone))
                    // Anchor for "next valid cron time". Prefer lastRunTime; fall back to
                    // updatedAt then createdAt so a tap with a cron but no prior run still
                    // fires on its next scheduled slot after creation. Epoch as a final
                    // fallback means "fire on the next valid cron time from now".
                    val anchor: Date = {
                        def parseOpt(s: String): Option[Date] =
                            Option(s).filter(_.nonEmpty).flatMap(v =>
                                try Some(sdf.parse(v))
                                catch {
                                    case e: Exception =>
                                        logger.debug("TapScheduler: unparseable anchor date '" + v + "' for tap: " + tap.name + ", trying next fallback", e)
                                        None
                                }
                            )
                        parseOpt(tap.lastRunTime)
                            .orElse(parseOpt(tap.updatedAt))
                            .orElse(parseOpt(tap.createdAt))
                            .getOrElse(new Date(0L))
                    }
                    val nextRun = cron.getNextValidTimeAfter(anchor)
                    val shouldRun = nextRun != null && now.after(nextRun)

                    if (shouldRun) {
                        logger.info("TapScheduler: triggering scheduled tap: " + tap.name)
                        fireCronRun(tap)
                    } else if (shouldRetry(tap, now, sdf)) {
                        logger.info(
                            "TapScheduler: retrying failed tap: " + tap.name +
                                " (attempt " + (tap.retryCount + 1) + "/" + DatrisEnvironment.current.cronRetryCap + ")"
                        )
                        fireCronRun(tap.copy(retryCount = tap.retryCount + 1))
                    }
                } catch {
                    case e: Exception =>
                        // Once per tap per distinct bad value, not once per tick.
                        if (invalidCronWarned.put(tap.name, tap.cronExpression) != tap.cronExpression)
                            logger.error("TapScheduler: invalid cron expression for tap: " + tap.name + ", cron: " + tap.cronExpression, e)
                }
            }
        })
        // Taps absent from this tick (deleted, renamed) drop their dedup entry.
        val present = taps.map(_.name).toSet
        val names = invalidCronWarned.keySet().iterator()
        while (names.hasNext) if (!present.contains(names.next())) names.remove()
    }

    /** `text` cut to at most `max` UTF-16 units, never ending in half a surrogate pair. */
    private[util] def bounded(text: String, max: Int): String = {
        val cut = text.take(max)
        if (cut.nonEmpty && cut.length < text.length && Character.isHighSurrogate(cut.last)) cut.dropRight(1) else cut
    }

    /** The run a cron tick makes (a seam for specs). */
    @volatile private[util] var cronRunner: TapConfig => TapScriptResult = t => TapRunner.run(t, mode = "run", trigger = "cron", actingAs = None)

    /** One cron run of `tap` and its `tap` / `run` audit row (actor: the
      * system). Returns the run's result (None when the run threw). */
    private[util] def cronRunAudited(tap: TapConfig): Option[TapScriptResult] = {
        val md = new com.google.gson.JsonObject()
        md.addProperty("trigger", "cron")
        md.addProperty("cron", tap.cronExpression)
        if (tap.retryCount > 0) md.addProperty("retryAttempt", tap.retryCount)
        try {
            // Unattended: held to the tap's owner and last editor.
            val result = cronRunner(tap)
            // A run that failed or was refused is not audited as a success.
            // The error text is the one stored on the tap as its last-run error
            // (secret values already masked by the script runner), bounded.
            val failed =
                if (result == null) Some("the run returned no result")
                else if (result.readsHeldByGoneAuthor && result.scriptError != null) Some(TapRunner.goneAuthorAuditText(result.scriptError))
                else Option(result.error)
            if (failed.isEmpty) ai.datris.audit.AuditLog.system("tap", "run", "tap", tap.name, md)
            else
                ai.datris.audit.AuditLog.system(
                    "tap",
                    "run",
                    "tap",
                    tap.name,
                    md,
                    outcome = "failure",
                    errorMessage = TapScheduler.bounded(Option(failed.get).filter(_.nonEmpty).getOrElse("the run failed"), 500)
                )
            Option(result)
        } catch {
            case e: Exception =>
                logger.error("TapScheduler: error running tap: " + tap.name, e)
                ai.datris.audit.AuditLog.system(
                    "tap",
                    "run",
                    "tap",
                    tap.name,
                    md,
                    outcome = "failure",
                    errorMessage = Option(e.getMessage).map(TapScheduler.bounded(_, 500)).orNull
                )
                None
        }
    }

    /** Test seam: the re-read of a tap after its cron run (schema drift). */
    @volatile private[util] var freshTap: String => TapConfig = name => TapConfigIO.read(DatrisEnvironment.current.tapTableName, name)

    /** Test seam: the AI fix suggestion and recovery incident after a cron run. */
    @volatile private[util] var fixSuggester: String => Unit = name => maybeSuggestFix(name)

    /** False for a run held by the gone-script-author rule whose reads were
      * refused ([[TapScriptResult.readsHeldByGoneAuthor]]), and for a run
      * refused because its code repository script is outside the tap script
      * area ([[TapScriptResult.scriptOutsideArea]]), and for a run whose
      * target pipeline no longer exists ([[TapScriptResult.targetGone]]):
      * none is retried, and
      * no AI fix suggestion is asked and no incident opened for it, as for a
      * feed refusal (only taking the script over, or moving the script /
      * recording its prefix, lifts it). Decided from the typed flags. */
    private[util] def suggestsFix(result: Option[TapScriptResult]): Boolean =
        !result.exists(r => r.readsHeldByGoneAuthor || r.scriptOutsideArea || r.targetGone)

    /** Why [[suggestsFix]] said no, for the log line. */
    private def noFixReason(result: Option[TapScriptResult]): String =
        if (result.exists(_.targetGone)) "its target pipeline no longer exists; point the tap at a pipeline"
        else if (result.exists(_.scriptOutsideArea))
            "its script in the code repository is outside the tap script area; move the script to built-in storage and back, or record its prefix"
        else "its script author no longer exists; take the script over"

    /** Run a tap on a background thread with trigger = "cron"; after the run
      * settles, generate a fix suggestion if the failure is final (no retries
      * left, or not safe to retry). */
    private def fireCronRun(tap: TapConfig): Unit = {
        val o = fireOverride
        if (o != null) {
            o(tap)
            return
        }
        val thread = new Thread(() => settleCronRun(tap))
        thread.setDaemon(true)
        thread.start()
    }

    /** One cron run and what follows it: the schema-drift check, then the
      * fix suggestion unless [[suggestsFix]] says otherwise. */
    private[util] def settleCronRun(tap: TapConfig): Unit = {
        val result = cronRunAudited(tap)
        // Schema drift: only the cron path checks (a person watches a
        // manual run). The re-read tap carries this run's columns.
        try {
            val fresh = freshTap(tap.name)
            if (fresh != null) driftAfterCronRun(tap, fresh)
        } catch {
            case e: Exception =>
                logger.warn("TapScheduler: schema-drift check failed for tap: " + tap.name + " (best-effort, continuing)", e)
        }
        if (!suggestsFix(result)) {
            logger.info("TapScheduler: no fix suggestion for tap: " + tap.name + " (" + noFixReason(result) + ")")
            return
        }
        try {
            fixSuggester(tap.name)
        } catch {
            case e: Exception =>
                logger.warn("TapScheduler: fix suggestion failed for tap: " + tap.name + " (best-effort, continuing)", e)
        }
    }

    /** After a cron run: when the re-read tap's run succeeded and its column
      * set differs from the run before (`before` = the tap as fired), open a
      * diagnosis-first `schema_drift` incident naming the diff. Returns what
      * IncidentRunner.open returned (None when nothing opened). */
    private[util] def driftAfterCronRun(before: TapConfig, fresh: TapConfig): Option[String] = {
        if (before == null || fresh == null || fresh.lastRunStatus != "success") return None
        SchemaDrift.detect(before.lastRunColumns, fresh.lastRunColumns).flatMap { diff =>
            def arr(xs: Iterable[String]): com.google.gson.JsonArray = {
                val a = new com.google.gson.JsonArray()
                xs.foreach(a.add(_))
                a
            }
            import scala.collection.JavaConverters._
            val trigger = new com.google.gson.JsonObject()
            trigger.add("added", arr(diff.added))
            trigger.add("removed", arr(diff.removed))
            trigger.add("previousColumns", arr(before.lastRunColumns.asScala))
            trigger.add("currentColumns", arr(fresh.lastRunColumns.asScala))
            trigger.addProperty("runTime", fresh.lastRunTime)
            logger.info(
                "TapScheduler: schema drift on tap " + fresh.name + " — added " + diff.added.mkString(",") + "; removed " + diff.removed.mkString(",")
            )
            ai.datris.incident.IncidentRunner.open(ai.datris.incident.Incident.KindSchemaDrift, "tap", fresh.name, trigger)
        }
    }

    /** A failed cron run is retried while: retries are enabled, the run
      * provably fed nothing downstream (retry-safe), attempts remain, and the
      * backoff for the current attempt has elapsed. Manual runs never retry —
      * a manual run stamps lastRunTrigger and stops the ladder. */
    private def shouldRetry(tap: TapConfig, now: Date, sdf: SimpleDateFormat): Boolean = {
        val env = DatrisEnvironment.current
        if (!env.cronRetryEnabled) return false
        if (tap.lastRunStatus != "failure" || tap.lastRunTrigger != "cron") return false
        if (!tap.lastRunRetrySafe || tap.retryCount >= env.cronRetryCap) return false

        val lastRun =
            try sdf.parse(tap.lastRunTime)
            catch { case _: Exception => return false }
        now.getTime - lastRun.getTime >= backoffMs(tap.retryCount)
    }

    private def backoffMs(retryCount: Int): Long = {
        val minutes = DatrisEnvironment.current.cronRetryBackoffMinutes
            .split(",").toList.flatMap(s =>
                try Some(s.trim.toInt)
                catch { case _: Exception => None }
            )
        val effective = if (minutes.isEmpty) List(5, 15) else minutes
        effective(Math.min(retryCount, effective.length - 1)).toLong * 60000L
    }

    /** After a cron run ends in a *final* failure — not retry-safe, or retries
      * exhausted/disabled — diagnose it once and stamp the suggestion onto the
      * run's log row so the Run History UI can surface it. Each failed run
      * writes a fresh log row, so a row with no aiSummary is exactly a failure
      * that hasn't been diagnosed yet; no extra bookkeeping needed. */
    private def maybeSuggestFix(tapName: String): Unit = {
        val env = DatrisEnvironment.current
        val tap = TapConfigIO.read(env.tapTableName, tapName)
        if (tap == null || tap.lastRunStatus != "failure" || tap.lastRunTrigger != "cron") return

        val retriesPending = env.cronRetryEnabled && tap.lastRunRetrySafe && tap.retryCount < env.cronRetryCap
        if (retriesPending) return
        // A run refused by the feed rule already says what a person must
        // change and repeats on every tick: no AI suggestion, no incident.
        if (TapOwnerScopeReport.isFeedRefusal(tap.name, tap.lastRunError)) return

        val key = tap.name + "|" + tap.lastRunTime
        val gson = new Gson
        val logJson = NoSQLDbUtil.getItemJSON(env.tapLogTableName, "key", key, "value").orNull
        val runLog = if (logJson != null) gson.fromJson(logJson, classOf[TapRunLog]) else null
        if (runLog == null || runLog.aiSummary != null) return

        // Tap config carries no secret values (only the secret *name*), so it is
        // safe prompt context as-is.
        val fix = FixSuggestionUtil.suggest("tap", gson.toJson(tap), tap.lastRunError, runLog.logs)
        if (fix == null) return

        val enriched = runLog.copy(aiSummary = fix.summary, aiDiagnosis = fix.diagnosis, aiSuggestion = fix.suggestion)
        NoSQLDbUtil.putItemJSON(env.tapLogTableName, "key", key, "value", gson.toJson(enriched), "created_at", System.currentTimeMillis(): java.lang.Long)
        logger.info("TapScheduler: fix suggestion recorded for tap: " + tap.name + " — " + fix.summary)

        // Recovery agent: the ladder is exhausted and the failure is final —
        // this is the platform's cue to open an incident (no-op unless
        // RECOVERY_AGENT_ENABLED and the recovery mode allows it).
        val trigger = new com.google.gson.JsonObject()
        trigger.addProperty("runTime", tap.lastRunTime)
        Option(tap.lastRunError).foreach(e => trigger.addProperty("error", TapScheduler.bounded(e, 500)))
        trigger.addProperty("aiSummary", fix.summary)
        trigger.addProperty("retryCount", tap.retryCount)
        ai.datris.incident.IncidentRunner.open(ai.datris.incident.Incident.KindTapFailure, "tap", tap.name, trigger)
    }
}
