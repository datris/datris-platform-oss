package ai.datris

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.util.{LogSafe, MultiTenantRetired, ServerReadiness}
import com.google.common.base.Throwables
import org.slf4j.{Logger, LoggerFactory}
import org.springframework.boot.SpringApplication
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.scheduling.annotation.EnableScheduling

object DatrisServiceApplication {
    private val logger: Logger = LoggerFactory.getLogger(this.getClass.getSimpleName)

    def main(args: Array[String]): Unit =
        runOrExit(
            () => {
                // Gate every /api/ request (503 Server is starting) until
                // StartupRunner.run has finished: Tomcat accepts connections
                // before the environment is built.
                ServerReadiness.begin()
                initializeApplication()
                SpringApplication.run(classOf[Application], args: _*)
                ()
            },
            exitJvm
        )

    /** Runs `start`; when it throws anything (an `Error` too), the startup
      * failed: the gate is marked failed (it never opens), the error and a
      * plain last line are logged, and `exit` is called once with the status
      * (plans/stories/server-exits-nonzero-on-failed-startup.md). A start that
      * returns normally, or stalls, never calls `exit`. A failure to log
      * still exits. */
    private[datris] def runOrExit(start: () => Unit, exit: Int => Unit): Unit =
        try start()
        catch {
            case e: Throwable =>
                // Whatever happens below (even an Error while classifying or
                // logging), exit is called once, with 1 unless the failure
                // was classified otherwise.
                var status = StartupFailedExitStatus
                try {
                    // Spring has already closed the context (Tomcat stopped);
                    // the gate never opens on a failed startup.
                    try ServerReadiness.failed()
                    catch { case _: Throwable => () }
                    val (s, lastLine) = startupExit(e)
                    status = s
                    try {
                        if (MultiTenantRetired.refusal(e).isEmpty)
                            logger.error("DatrisServiceApplication startup error: " + Throwables.getStackTraceAsString(e))
                    } catch { case _: Throwable => () }
                    logger.error(lastLine)
                } catch { case _: Throwable => () }
                finally exit(status)
        }

    /** Exit status of every startup failure other than the multi-tenant
      * refusal (which has its own, [[MultiTenantRetired.ExitStatus]]). */
    val StartupFailedExitStatus: Int = 1

    /** The exit status and the last line to log for a startup failure. The
      * multi-tenant refusal ends with [[MultiTenantRetired.ExitStatus]] and
      * its plain message; every other failure with [[StartupFailedExitStatus]]
      * and [[startupFailedLine]] for the step in progress. */
    private[datris] def startupExit(e: Throwable): (Int, String) =
        MultiTenantRetired.refusal(e) match {
            case Some(m) => (MultiTenantRetired.ExitStatus, m)
            case None => (StartupFailedExitStatus, startupFailedLine(e, ServerReadiness.currentStep))
        }

    /** The last line of a failed startup: the root cause's class and the step
      * in progress, never the exception's message (it may hold a secret path
      * or an address; the full error is logged just before). */
    private[datris] def startupFailedLine(e: Throwable, step: Option[String]): String = {
        val root =
            try Option(e).map(Throwables.getRootCause).map(_.getClass.getName).getOrElse("unknown")
            catch { case _: Throwable => Option(e).map(_.getClass.getName).getOrElse("unknown") }
        "Startup failed (" + root + ") during step: " + step.filter(_.nonEmpty).map(LogSafe.text).getOrElse("unknown") +
            ". The server has stopped with exit status " + StartupFailedExitStatus + ". The error is above. " +
            "Fix it and start the server again; a container restart policy will keep restarting it until then."
    }

    /** How long after exit begins the JVM is halted if a shutdown hook hangs. */
    val HaltGuardDelayMs: Long = 20000L

    /** Starts a daemon thread that calls `halt(status)` once, `delayMs` after
      * it starts: if the JVM has not ended by then (a shutdown hook hangs),
      * it is forced down with the same status. */
    private[datris] def startHaltGuard(status: Int, delayMs: Long, halt: Int => Unit): Thread = {
        val t = new Thread(
            () =>
                try {
                    Thread.sleep(delayMs)
                    halt(status)
                } catch { case _: InterruptedException => () },
            "startup-exit-halt-guard"
        )
        t.setDaemon(true)
        t.start()
        t
    }

    /** Ends the JVM with `status`, halting it after [[HaltGuardDelayMs]] if a
      * shutdown hook keeps it up. A guard that cannot be started (no thread
      * can be created) does not stop the exit. */
    private def exitJvm(status: Int): Unit = {
        try startHaltGuard(status, HaltGuardDelayMs, s => Runtime.getRuntime.halt(s))
        catch { case _: Throwable => () }
        System.exit(status)
    }

    def initializeApplication(): Unit = {}
}

@SpringBootApplication
@EnableScheduling
class Application {}
