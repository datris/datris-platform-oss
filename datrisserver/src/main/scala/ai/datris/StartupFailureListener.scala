package ai.datris

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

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
    override def onApplicationEvent(event: ApplicationFailedEvent): Unit =
        ai.datris.util.ServerReadiness.failed()
}
