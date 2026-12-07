package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisEnvironment, TapConfig}
import org.slf4j.{Logger, LoggerFactory}

import scala.util.control.NonFatal

/** Clears a tap left marked running by a run that cannot finish any more
  * (plans/stories/tap-definition-writes-serialised.md, N8, Decisions 5 (a)
  * and 6). The scheduler skips a tap whose `lastRunStatus` is "running";
  * before this, a tap left so by a server restart, or by a run whose final
  * status write failed, was never scheduled again until someone ran it.
  *
  * Two rules, over the mark's `lastRunInstance` ([[TapRunInstance]]):
  *  - startup ([[atStartup]], once): a mark carrying another process's id,
  *    or none (stored by v1.65.0), is reset;
  *  - every scheduler tick ([[onTick]]): a mark carrying this process's id
  *    with no run of that tap live here ([[TapRunner.isLive]]) is reset. A
  *    mark of another process is never touched by a tick.
  * A reset is one [[TapConfigIO.updateStored]]: under the tap's lock the
  * tap is read again and written only when its mark is still the one seen
  * (same tap, status, `lastRunTime` and instance) and, for the tick rule,
  * no run is live; so a run that ends while the reset waits keeps its real
  * outcome. It writes `lastRunStatus = "failure"`, [[RestartMessage]] (the
  * startup rule) or [[TickMessage]] (the tick rule: nothing restarted, the
  * run's final status write failed),
  * `lastRunRetrySafe = false` and clears the instance; the retry count, the
  * cron anchor (`lastRunTime`) and everything else are kept. One WARN per
  * tap; no run-log row, incident or retry. The reset tap fires at its next
  * cron slot (the tick that reset it still saw it running). */
object TapRunningReset {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    val RestartMessage = "The server restarted while this run was in progress; its outcome was not recorded"

    /** The tick rule's error: this process is still up, but the run's final
      * status could not be written. */
    val TickMessage = "This run's final status could not be recorded; its outcome is unknown"

    private def realRead: String => TapConfig = n => TapConfigIO.read(DatrisEnvironment.current.tapTableName, n)
    private def realWrite: TapConfig => Unit = t => TapConfigIO.write(t)

    /** The startup rule over every stored tap. Never fails startup. */
    def atStartup(): Unit =
        try {
            val reset = atStartupWith(TapConfigIO.listing(), realRead, realWrite)
            if (reset.nonEmpty) logger.info("Startup: " + reset.size + " tap(s) left marked running by an earlier server process were reset")
        } catch {
            case NonFatal(e) => logger.warn("Startup: taps left marked running could not be checked (continuing): " + e.getMessage)
        }

    /** The tick rule over the taps the scheduler just read. Never fails the tick. */
    def onTick(taps: Seq[TapConfig]): Unit =
        try { onTickWith(taps, realRead, realWrite); () }
        catch { case NonFatal(e) => logger.warn("TapScheduler: taps left marked running could not be checked: " + e.getMessage) }

    private def running(t: TapConfig): Boolean = t != null && t.lastRunStatus == "running"

    /** The startup rule over seams: names of the taps reset. */
    private[util] def atStartupWith(taps: Seq[TapConfig], read: String => TapConfig, write: TapConfig => Unit): Seq[String] =
        taps.filter(t => running(t) && t.lastRunInstance != TapRunInstance.id).flatMap(t => resetIfStill(t, read, write, tick = false))

    /** The tick rule over seams: names of the taps reset. */
    private[util] def onTickWith(taps: Seq[TapConfig], read: String => TapConfig, write: TapConfig => Unit): Seq[String] =
        taps
            .filter(t => running(t) && t.lastRunInstance == TapRunInstance.id && !TapRunner.isLive(t.name))
            .flatMap(t => resetIfStill(t, read, write, tick = true))

    private def sameMark(seen: TapConfig, stored: TapConfig): Boolean =
        running(stored) && TapConfigIO.sameTap(seen, stored) && stored.lastRunTime == seen.lastRunTime && stored.lastRunInstance == seen.lastRunInstance

    private def resetIfStill(seen: TapConfig, read: String => TapConfig, write: TapConfig => Unit, tick: Boolean): Option[String] = {
        var reset = false
        try
            TapConfigIO.updateStored(seen.name, read, write) { stored =>
                if (sameMark(seen, stored) && !(tick && TapRunner.isLive(seen.name))) {
                    reset = true
                    stored.copy(
                        lastRunStatus = "failure",
                        lastRunError = if (tick) TickMessage else RestartMessage,
                        lastRunRetrySafe = false,
                        lastRunInstance = null
                    )
                } else stored
            }
        catch {
            case NonFatal(e) =>
                reset = false
                logger.warn("Tap '" + seen.name + "' is marked running with no run in progress, but could not be reset: " + e.getMessage)
        }
        if (!reset) None
        else {
            logger.warn(
                "Tap '" + seen.name + "' was marked running (since " + seen.lastRunTime + ") with no run in progress " +
                    (if (tick) "in this server" else "after a server restart") + ": stored as failed, not retry-safe; it runs at its next scheduled time"
            )
            Some(seen.name)
        }
    }
}
