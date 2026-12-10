package ai.datris

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.common.base.Throwables
import org.slf4j.{Logger, LoggerFactory}
import org.springframework.boot.context.event.ApplicationFailedEvent
import org.springframework.context.ApplicationListener
import org.springframework.stereotype.Component

/** When startup throws (StartupRunner.run or anything else after the context
  * is active), Spring publishes ApplicationFailedEvent and then closes the
  * context, which stops Tomcat. Between the two the /api/ gate answers
  * `503 Server failed to start` instead of `Server is starting`
  * (plans/stories/api-key-rejected-at-startup.md). The gate never opens. */
@Component
class StartupFailureListener extends ApplicationListener[ApplicationFailedEvent] {
    override def onApplicationEvent(event: ApplicationFailedEvent): Unit = {
        ai.datris.util.ServerReadiness.failed()
        StartupFailureListener.logger.error(StartupFailureListener.failureLine(event.getException, ai.datris.util.ServerReadiness.currentStep))
    }
}

object StartupFailureListener {
    private val logger: Logger = LoggerFactory.getLogger(classOf[StartupFailureListener])

    /** One ERROR line: the root cause's class (never its message; Spring
      * logs the full error next) and the startup step that was in progress. */
    private[datris] def failureLine(e: Throwable, step: Option[String]): String = {
        val root = Option(e).map(Throwables.getRootCause).map(_.getClass.getName).getOrElse("unknown")
        "Startup failed (" + root + ")" + step.map(s => " during step: " + ai.datris.util.LogSafe.text(s)).getOrElse("") +
            ": every /api/ request answers 503 Server failed to start until the server stops; the startup error follows"
    }
}
