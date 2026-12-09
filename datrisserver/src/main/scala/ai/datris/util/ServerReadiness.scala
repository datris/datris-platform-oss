package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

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
  * False by default, so nothing outside a real startup (every test) is gated.
  * Plain volatile flags, read without any lock: the request path must never
  * wait on a monitor. */
object ServerReadiness {

    @volatile private var startingFlag: Boolean = false

    @volatile private var failedFlag: Boolean = false

    /** Startup has begun: gate `/api/` requests until [[ready]]. */
    def begin(): Unit = {
        failedFlag = false
        startingFlag = true
    }

    /** Startup has finished: open the gate. */
    def ready(): Unit = {
        failedFlag = false
        startingFlag = false
    }

    /** Startup threw. The gate stays shut and says so. */
    def failed(): Unit = failedFlag = true

    /** True from [[begin]] until [[ready]]. */
    def starting: Boolean = startingFlag

    /** True when startup threw after [[begin]] (only meaningful while [[starting]]). */
    def startFailed: Boolean = failedFlag
}
