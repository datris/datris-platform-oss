package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import org.slf4j.{Logger, LoggerFactory}

import java.util.concurrent.{CountDownLatch, TimeUnit}

/** Whether the server is still starting (plans/stories/api-key-rejected-at-startup.md).
  *
  * `DatrisServiceApplication.main` calls [[begin]] before Spring starts Tomcat;
  * `StartupRunner.run` calls [[ready]] as its last step. In between, Tomcat
  * already accepts connections while the environment is still being built, so
  * [[ai.datris.config.StartupGateInterceptor]] answers every `/api/` request
  * `503 Server is starting`, and the scheduler starts no background work.
  *
  * When startup throws, [[failed]] is set as well: Spring then closes the
  * context (Tomcat stops), and until it has, the gate answers `503 Server
  * failed to start` instead of claiming the server is still on its way up.
  * The gate never opens on a failed startup.
  *
  * A stalled startup is diagnosable: `StartupRunner.run` names each step it
  * starts ([[step]]) and calls [[environmentBuilt]] once the environment is
  * built; from then on a daemon watcher logs one WARN a minute naming the
  * step in progress while the gate is still shut. The watcher ends as soon
  * as startup finishes or fails.
  *
  * False by default, so nothing outside a real startup (every test) is gated.
  * Plain volatile flags, read without any lock: the request path must never
  * wait on a monitor. */
object ServerReadiness {

    private val logger: Logger = LoggerFactory.getLogger("ai.datris.util.ServerReadiness")

    /** How long after the environment is built before a still-shut gate is
      * reported, and how often it is reported again. */
    val StallWarnMs: Long = 60000L

    @volatile private var startingFlag: Boolean = false

    @volatile private var failedFlag: Boolean = false

    @volatile private var stepLabel: String = null

    @volatile private var environmentBuiltAtMs: Long = 0L

    /** Released by [[ready]] and [[failed]]: ends the stall watcher. */
    @volatile private var finished: CountDownLatch = new CountDownLatch(0)

    /** Startup has begun: gate `/api/` requests until [[ready]]. */
    def begin(): Unit = {
        finished.countDown()
        finished = new CountDownLatch(1)
        stepLabel = null
        environmentBuiltAtMs = 0L
        failedFlag = false
        startingFlag = true
        logger.info(StartedLine)
    }

    /** Startup has finished: open the gate. Logs once, on the transition. */
    def ready(): Unit = {
        val was = startingFlag
        failedFlag = false
        startingFlag = false
        stepLabel = null
        finished.countDown()
        if (was) logger.info(FinishedLine)
    }

    /** Startup threw. The gate stays shut and says so. */
    def failed(): Unit = {
        failedFlag = true
        finished.countDown()
    }

    /** True from [[begin]] until [[ready]]. */
    def starting: Boolean = startingFlag

    /** True when startup threw after [[begin]] (only meaningful while [[starting]]). */
    def startFailed: Boolean = failedFlag

    /** Names the startup step now in progress (for the stall warning). */
    def step(label: String): Unit = stepLabel = label

    /** The first step `StartupRunner.run` names: the configuration checks
      * made before any store is read. */
    val ConfigChecksStep: String = "startup configuration checks"

    /** The step that builds the environment and first reads the secret
      * store; an unreachable or sealed secret store fails here. */
    val EnvironmentStep: String = "secret store / environment"

    /** The step last named by [[step]], or None. */
    def currentStep: Option[String] = Option(stepLabel)

    /** The environment is built: start the stall watcher (a daemon thread
      * that ends when startup finishes or fails). Does nothing when not
      * starting. */
    def environmentBuilt(): Unit =
        if (startingFlag && !failedFlag) {
            environmentBuiltAtMs = System.currentTimeMillis()
            val done = finished
            val t = new Thread(() => watch(done), WatcherThreadName)
            t.setDaemon(true)
            t.start()
        }

    private[datris] val WatcherThreadName = "startup-stall-watch"

    private def watch(done: CountDownLatch): Unit =
        try {
            var over = false
            while (!over) {
                over = done.await(StallWarnMs, TimeUnit.MILLISECONDS)
                if (!over) {
                    stallWarning(startingFlag, failedFlag, environmentBuiltAtMs, System.currentTimeMillis(), stepLabel).foreach(w => logger.warn(w))
                    over = !startingFlag || failedFlag
                }
            }
        } catch { case _: InterruptedException => () }

    private[datris] val StartedLine: String =
        "Startup began: every /api/ request answers 503 Server is starting until startup finishes"

    private[datris] val FinishedLine: String = "Startup finished: /api/ is open, scheduled work may start"

    /** The WARN for a startup still in progress `thresholdMs` or more after
      * the environment was built, naming the step in progress; None when not
      * starting, failed, the environment is not built yet, or it is too
      * early. Pure. */
    private[datris] def stallWarning(
        starting: Boolean,
        failed: Boolean,
        environmentBuiltAtMs: Long,
        nowMs: Long,
        step: String,
        thresholdMs: Long = StallWarnMs
    ): Option[String] =
        if (!starting || failed || environmentBuiltAtMs <= 0L || nowMs - environmentBuiltAtMs < thresholdMs) None
        else
            Some(
                "Startup has not finished " + ((nowMs - environmentBuiltAtMs) / 1000L) +
                    " s after the environment was built: every /api/ request still answers 503 Server is starting and no scheduled work runs. Step in progress: " +
                    Option(step).filter(_.nonEmpty).map(LogSafe.text).getOrElse("unknown")
            )
}
