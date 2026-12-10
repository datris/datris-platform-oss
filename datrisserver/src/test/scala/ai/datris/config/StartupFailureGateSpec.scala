package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.{ScheduledBatchTasks, StartupFailureListener}
import ai.datris.config.StartupGateReflect._
import ai.datris.model.DatrisException
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{APIKeyValidator, RevokedKeyException, ServerReadiness, StoreUnreadableException}
import ch.qos.logback.classic.{Level, Logger => LogbackLogger}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.boot.SpringApplication
import org.springframework.boot.context.event.ApplicationFailedEvent

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.collection.JavaConverters._

/** plans/stories/api-key-rejected-at-startup.md, implementer specs for the
  * lead's rulings:
  *
  *  1. A startup that throws: Spring publishes ApplicationFailedEvent, then
  *     closes the context (Tomcat stops: connection refused) and main logs
  *     the error, as at v1.66.0. The gate never opens and, until Tomcat has
  *     stopped, says `503 Server failed to start` (no Retry-After) instead of
  *     `Server is starting`.
  *  2. Scheduled work (tap runs, the recovery agent, which call the
  *     platform's own API) starts only once the gate is open.
  *  3. A server fault in the key check is logged at WARN with the exception's
  *     class name; the key check's own answers stay one INFO line. */
class StartupFailureGateSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    override def afterEach(): Unit = ServerReadiness.ready()

    // ------------------------------------------------------------ ruling 1

    test("startup failed: the gate stays shut and answers 503 Server failed to start, without Retry-After") {
        ServerReadiness.begin()
        ServerReadiness.failed()
        assert(ServerReadiness.starting && ServerReadiness.startFailed)
        val (req, _) = request("GET", "/api/v1/pipelines", "172.20.0.1", "x-api-key" -> "k")
        val c = new Captured
        assert(!new StartupGateInterceptor().preHandle(req, c.response, new Object))
        assert(c.status.contains(503))
        assert(c.body == "{\"error\":\"Server failed to start\"}", c.body)
        assert(!c.headers.contains("retry-after"), c.headers)
        assert(c.contentTypeSeen.exists(_.startsWith("application/json")))
    }

    test("a new begin() clears an earlier failure; ready() is the only way the gate opens") {
        ServerReadiness.begin()
        ServerReadiness.failed()
        ServerReadiness.begin()
        assert(ServerReadiness.starting && !ServerReadiness.startFailed)
        val (req, _) = request("GET", "/api/v1/version", "127.0.0.1")
        val c = new Captured
        assert(!new StartupGateInterceptor().preHandle(req, c.response, new Object))
        assert(c.body == "{\"error\":\"Server is starting\"}")
        ServerReadiness.failed()
        assert(ServerReadiness.starting, "failed() must not open the gate")
    }

    test("the ApplicationFailedEvent listener marks the startup failed and leaves the gate shut") {
        ServerReadiness.begin()
        val event = new ApplicationFailedEvent(new SpringApplication(), Array.empty[String], null, new DatrisException("boom"))
        new StartupFailureListener().onApplicationEvent(event)
        assert(ServerReadiness.starting && ServerReadiness.startFailed)
        assert(classOf[StartupFailureListener].isAnnotationPresent(classOf[org.springframework.stereotype.Component]))
    }

    private def mainRoot: Path = Seq(Paths.get("src/main/scala"), Paths.get("datrisserver/src/main/scala")).find(Files.exists(_)).get
    private def read(p: Path): String = new String(Files.readAllBytes(p), StandardCharsets.UTF_8)

    test("main marks the startup failed in its catch; StartupRunner.run has no finally or catch that could open the gate") {
        val app = read(mainRoot.resolve("ai/datris/DatrisServiceApplication.scala"))
        val main = app.substring(app.indexOf("def main("), app.indexOf("private[datris] def startupExit"))
        val catchAt = main.indexOf("catch")
        assert(catchAt > 0 && main.indexOf("ServerReadiness.failed()") > catchAt, "main's catch must call ServerReadiness.failed()")
        val runner = read(mainRoot.resolve("ai/datris/StartupRunner.scala"))
        val start = runner.indexOf("def run(args: ApplicationArguments)")
        val body = runner.substring(start, runner.indexOf("private def auditServerStart", start))
        assert(!body.contains("finally"), "a finally in run could open the gate on a failed startup")
    }

    // ------------------------------------------------------------ ruling 2

    test("scheduled work waits until the environment is initialized AND the server is no longer starting") {
        assert(!ScheduledBatchTasks.appInitialized(environmentInitialized = false, serverStarting = false))
        assert(!ScheduledBatchTasks.appInitialized(environmentInitialized = true, serverStarting = true))
        assert(!ScheduledBatchTasks.appInitialized(environmentInitialized = false, serverStarting = true))
        assert(ScheduledBatchTasks.appInitialized(environmentInitialized = true, serverStarting = false))
    }

    // ------------------------------------------------------------ ruling 3

    private def logged(e: Throwable): (String, List[ILoggingEvent]) = {
        val logger = org.slf4j.LoggerFactory.getLogger("ai.datris.test.StartupFailureGateSpec").asInstanceOf[LogbackLogger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        logger.addAppender(appender)
        val saved = logger.getLevel
        logger.setLevel(Level.DEBUG)
        try {
            val (req, _) = request("POST", "/api/v1/pipeline", "10.0.0.7", "x-api-key" -> "sk-secret-value")
            val reason = TenantInterceptor.logRejection(logger, e, req)
            (reason, appender.list.asScala.toList)
        } finally {
            logger.detachAppender(appender)
            logger.setLevel(saved)
        }
    }

    private def rejection(events: List[ILoggingEvent]): List[ILoggingEvent] =
        events.filter(_.getFormattedMessage.startsWith("Rejected presented x-api-key: "))

    test("a non-DatrisException in the key check is one WARN line naming the exception class, the route and the address") {
        for (e <- Seq(new NullPointerException("npe-detail-q"), new IllegalStateException("ise-detail-q"), new StoreUnreadableException("key"))) {
            val (reason, events) = logged(e)
            assert(reason == APIKeyValidator.KeyCheckFailedMessage)
            val lines = rejection(events)
            assert(lines.size == 1, lines)
            val l = lines.head
            assert(l.getLevel == Level.WARN, l)
            assert(l.getFormattedMessage.contains(e.getClass.getName), l.getFormattedMessage)
            assert(l.getFormattedMessage.contains("route=POST /api/v1/pipeline"), l.getFormattedMessage)
            assert(l.getFormattedMessage.contains("from=10.0.0.7"), l.getFormattedMessage)
            assert(!l.getFormattedMessage.contains(e.getMessage), "the WARN line must not carry the exception message: " + l.getFormattedMessage)
            assert(events.forall(ev => !ev.getFormattedMessage.contains("sk-secret-value")))
        }
    }

    test("the key check's own answers stay one INFO line with no exception class") {
        for (
            e <- Seq(
                new DatrisException(APIKeyValidator.InvalidKeyMessage),
                new RevokedKeyException("old"),
                new DatrisException(APIKeyValidator.KeyStoreUnavailableMessage)
            )
        ) {
            val (reason, events) = logged(e)
            assert(reason == e.getMessage)
            val lines = rejection(events)
            assert(lines.size == 1, lines)
            assert(lines.head.getLevel == Level.INFO, lines.head)
            assert(!lines.head.getFormattedMessage.contains("Exception"), lines.head.getFormattedMessage)
            assert(lines.head.getFormattedMessage == "Rejected presented x-api-key: " + e.getMessage + " (route=POST /api/v1/pipeline, from=10.0.0.7)")
        }
    }

    // ------------------------------------------------------------ review follow-ups: startup is visible in the log

    private def capture[A](name: String)(body: => A): (A, List[ILoggingEvent]) = {
        val logger = org.slf4j.LoggerFactory.getLogger(name).asInstanceOf[LogbackLogger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        logger.addAppender(appender)
        val saved = logger.getLevel
        logger.setLevel(Level.DEBUG)
        try {
            val r = body
            (r, appender.list.asScala.toList)
        } finally {
            logger.detachAppender(appender)
            logger.setLevel(saved)
        }
    }

    test("begin() logs that the gate is shut; ready() logs once that /api/ is open, only on the transition") {
        val (_, began) = capture("ai.datris.util.ServerReadiness")(ServerReadiness.begin())
        assert(began.map(e => (e.getLevel, e.getFormattedMessage)) == List((Level.INFO, ServerReadiness.StartedLine)))
        assert(ServerReadiness.StartedLine.contains("Server is starting"))
        val (_, opened) = capture("ai.datris.util.ServerReadiness")(ServerReadiness.ready())
        assert(opened.map(e => (e.getLevel, e.getFormattedMessage)) == List((Level.INFO, "Startup finished: /api/ is open, scheduled work may start")))
        val (_, again) = capture("ai.datris.util.ServerReadiness")(ServerReadiness.ready())
        assert(again.isEmpty, "ready() when already open must log nothing: " + again)
    }

    test("a failed startup logs one ERROR naming the root cause class and the step in progress, never the message") {
        ServerReadiness.begin()
        ServerReadiness.step("version history backfill")
        val cause = new IllegalStateException("Failed to execute ApplicationRunner", new DatrisException("mongo-detail-q"))
        val event = new ApplicationFailedEvent(new SpringApplication(), Array.empty[String], null, cause)
        val (_, events) = capture(classOf[StartupFailureListener].getName)(new StartupFailureListener().onApplicationEvent(event))
        assert(events.size == 1, events)
        val l = events.head
        assert(l.getLevel == Level.ERROR)
        assert(
            l.getFormattedMessage.startsWith("Startup failed (ai.datris.model.DatrisException) during step: version history backfill"),
            l.getFormattedMessage
        )
        assert(l.getFormattedMessage.contains("503 Server failed to start"))
        assert(!l.getFormattedMessage.contains("mongo-detail-q"))
        assert(
            StartupFailureListener.failureLine(new RuntimeException("x"), None) ==
                "Startup failed (java.lang.RuntimeException): every /api/ request answers 503 Server failed to start until the server stops; the startup error follows"
        )
    }

    test("stallWarning: nothing before 60 s after the environment was built, then a WARN naming the step") {
        val built = 1000000L
        val S = ServerReadiness.StallWarnMs
        assert(S == 60000L)
        assert(ServerReadiness.stallWarning(starting = true, failed = false, built, built + S - 1, "version history backfill").isEmpty)
        val w = ServerReadiness.stallWarning(starting = true, failed = false, built, built + S, "version history backfill")
        assert(
            w.contains(
                "Startup has not finished 60 s after the environment was built: every /api/ request still answers 503 Server is starting and no scheduled work runs. Step in progress: version history backfill"
            ),
            w
        )
        assert(ServerReadiness.stallWarning(starting = true, failed = false, built, built + 3 * S, null).exists(_.endsWith("Step in progress: unknown")))
        assert(ServerReadiness.stallWarning(starting = true, failed = false, built, built + S, "a\nb").exists(!_.contains("\n")))
        // Open, failed, or the environment not built yet: no warning.
        assert(ServerReadiness.stallWarning(starting = false, failed = false, built, built + 10 * S, "x").isEmpty)
        assert(ServerReadiness.stallWarning(starting = true, failed = true, built, built + 10 * S, "x").isEmpty)
        assert(ServerReadiness.stallWarning(starting = true, failed = false, 0L, built + 10 * S, "x").isEmpty)
    }

    test("step labels are read back; ready() clears the label; environmentBuilt starts no watcher when not starting") {
        ServerReadiness.begin()
        assert(ServerReadiness.currentStep.isEmpty)
        ServerReadiness.step("OIDC setup")
        assert(ServerReadiness.currentStep.contains("OIDC setup"))
        ServerReadiness.ready()
        assert(ServerReadiness.currentStep.isEmpty)
        def watchers = Thread.getAllStackTraces.keySet.asScala.count(t => t.getName == ServerReadiness.WatcherThreadName && t.isAlive)
        val before = watchers
        ServerReadiness.environmentBuilt()
        assert(watchers == before, "a watcher was started while not starting")
    }

    test("the stall watcher is a daemon thread that ends when startup finishes") {
        ServerReadiness.begin()
        def live = Thread.getAllStackTraces.keySet.asScala.filter(t => t.getName == ServerReadiness.WatcherThreadName && t.isAlive)
        ServerReadiness.environmentBuilt()
        val started = live
        assert(started.nonEmpty && started.forall(_.isDaemon))
        ServerReadiness.ready()
        started.foreach(_.join(5000))
        assert(started.forall(!_.isAlive), "the watcher outlived startup")
    }

    test("StartupRunner.run starts the watcher after the environment is built, names each tail step, and ends with ready()") {
        val runner = read(mainRoot.resolve("ai/datris/StartupRunner.scala"))
        val start = runner.indexOf("def run(args: ApplicationArguments)")
        val body = runner.substring(start, runner.indexOf("private def auditServerStart", start))
        val built = body.indexOf("ServerReadiness.environmentBuilt()")
        assert(built > body.indexOf("initDatrisEnvironment()") && body.indexOf("initDatrisEnvironment()") > 0)
        for (
            call <- Seq(
                "TapSecretScopeScan.logAtStartup()",
                "removeClearReplayTokens()",
                "initUserAuth()",
                "initOidc()",
                "VersionBackfill.run()",
                "TapRunningReset.atStartup()",
                "TapScriptAuthor.backfill()",
                "UnityCatalogStaleState.cleanupOrphans()",
                "initKafkaConsumerRunner()",
                "auditServerStart()"
            )
        ) {
            val at = body.indexOf(call)
            assert(at > built, call)
            val stepAt = body.lastIndexOf("ServerReadiness.step(", at)
            assert(stepAt > built, "no step label before " + call)
        }
        val statements = body.linesIterator.map(_.trim).filter(l => l.nonEmpty && !l.startsWith("//")).toVector
        assert(statements(statements.length - 2) == "ai.datris.util.ServerReadiness.ready()", "ready() is not the last statement: " + statements.takeRight(3))
    }

    // ------------------------------------------------------------ review follow-up: the logged route is capped

    test("the route in the rejection line is cut at 200 characters of path") {
        val long = "/api/v1/" + ("p" * 5000)
        val (req, _) = request("GET", long, "10.0.0.7", "x-api-key" -> "k")
        val line = TenantInterceptor.rejectionLogLine(APIKeyValidator.InvalidKeyMessage, req)
        assert(line == "Rejected presented x-api-key: Invalid x-api-key (route=GET " + long.take(200) + "..., from=10.0.0.7)", line.take(400))
        val (short, _) = request("GET", "/api/v1/" + ("p" * 192), "10.0.0.7")
        assert(!TenantInterceptor.rejectionLogLine("r", short).contains("..."))
    }
}
