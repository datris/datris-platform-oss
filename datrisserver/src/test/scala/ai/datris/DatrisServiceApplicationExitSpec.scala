package ai.datris

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.DatrisException
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{MultiTenantRetired, ServerReadiness}
import ch.qos.logback.classic.{Level, Logger => LogbackLogger}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.collection.JavaConverters._
import scala.collection.mutable.ArrayBuffer

/** A server that fails to start exits non-zero
  * (plans/stories/server-exits-nonzero-on-failed-startup.md).
  *
  * Every startup failure that throws out of `main` ends the process with exit
  * status 1 and a plain last ERROR line naming the root-cause class and the
  * step in progress (never the exception's message). The multi-tenant refusal
  * keeps its own status and message. A startup that returns normally (or
  * stalls) never exits. Everything goes through `runOrExit(start, exit)` with
  * a recording `exit`, so the test JVM never exits; the halt guard is tested
  * with an injected halt function and a short delay. */
class DatrisServiceApplicationExitSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    override def afterEach(): Unit = ServerReadiness.ready()

    private def refusal: DatrisException = intercept[DatrisException](MultiTenantRetired.refuseIfOn(true))

    /** Runs `runOrExit` with `start`, recording every `exit` status and every
      * ERROR event logged on this thread. */
    private def run(start: () => Unit): (Seq[Int], List[ILoggingEvent]) = {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[LogbackLogger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        root.addAppender(appender)
        val exits = ArrayBuffer.empty[Int]
        val me = Thread.currentThread().getName
        try {
            DatrisServiceApplication.runOrExit(start, (s: Int) => exits += s)
            (exits.toList, appender.list.asScala.toList.filter(e => e.getLevel == Level.ERROR && e.getThreadName == me))
        } finally root.detachAppender(appender)
    }

    /** A start that begins startup, names a step and then throws `t`. */
    private def failing(t: Throwable, step: String = "x"): () => Unit = () => {
        ServerReadiness.begin()
        ServerReadiness.step(step)
        throw t
    }

    private val MinioMessage = "MinIO secret not found, secret name: x"
    private val TapRunnerMessage = "USE_TAP_RUNNER=true but TAP_RUNNER_TOKEN is empty or the changeme default."

    // ------------------------------------------------------------ kept from the multi-tenant story

    test("the setting off does not stop startup") {
        MultiTenantRetired.refuseIfOn(false)
    }

    test("the refusal ends the process with a non-zero status and the plain message") {
        val exit = DatrisServiceApplication.startupExit(refusal)
        assert(exit == ((MultiTenantRetired.ExitStatus, MultiTenantRetired.Message)))
        assert(MultiTenantRetired.ExitStatus != 0)
    }

    test("the refusal is recognised when Spring wraps the runner's exception") {
        val wrapped = new IllegalStateException("Failed to execute ApplicationRunner", refusal)
        assert(DatrisServiceApplication.startupExit(wrapped) == ((MultiTenantRetired.ExitStatus, MultiTenantRetired.Message)))
        val twice = new RuntimeException("outer", wrapped)
        assert(DatrisServiceApplication.startupExit(twice)._1 == MultiTenantRetired.ExitStatus)
    }

    // ------------------------------------------------------------ replaces "every other startup failure is handled as before"

    test("every other startup failure gives exit status 1 and a Startup failed line, not the multi-tenant message") {
        val tapRunner = new DatrisException(TapRunnerMessage)
        for (
            e <- Seq[Throwable](
                tapRunner,
                new IllegalStateException("Failed to execute ApplicationRunner", tapRunner),
                new RuntimeException("boom"),
                new RuntimeException(MultiTenantRetired.Message),
                new NoClassDefFoundError("x")
            )
        ) {
            val (status, line) = DatrisServiceApplication.startupExit(e)
            assert(status == 1, e)
            assert(line != MultiTenantRetired.Message, e)
            assert(line.contains("Startup failed ("), line)
            assert(line.contains("exit status 1"), line)
        }
        assert(DatrisServiceApplication.startupExit(null)._1 != 0)
    }

    // ------------------------------------------------------------ Acceptance: runOrExit with a recording exit

    test("a missing secret at startup exits once with status 1") {
        val (exits, _) = run(failing(new DatrisException(MinioMessage)))
        assert(exits == Seq(1))
    }

    test("the missing secret wrapped by Spring's ApplicationRunner failure exits once with status 1") {
        val (exits, _) = run(failing(new IllegalStateException("Failed to execute ApplicationRunner", new DatrisException(MinioMessage))))
        assert(exits == Seq(1))
    }

    test("a bad tap runner isolation setting exits once with status 1") {
        val (exits, _) = run(failing(new DatrisException(TapRunnerMessage)))
        assert(exits == Seq(1))
    }

    test("a port already in use exits once with status 1") {
        val (exits, _) = run(failing(new org.springframework.boot.web.server.PortInUseException(8080)))
        assert(exits == Seq(1))
    }

    test("a JVM Error during startup (NoClassDefFoundError) exits once with status 1") {
        val (exits, _) = run(failing(new NoClassDefFoundError("x")))
        assert(exits == Seq(1))
    }

    test("the multi-tenant refusal exits with its own status and logs its plain message last") {
        val (exits, errors) = run(failing(new IllegalStateException("Failed to execute ApplicationRunner", refusal)))
        assert(exits == Seq(MultiTenantRetired.ExitStatus))
        assert(errors.nonEmpty)
        assert(errors.last.getFormattedMessage == MultiTenantRetired.Message, errors.last.getFormattedMessage)
    }

    test("a start that returns normally never calls exit") {
        val (exits, _) = run(() => {
            ServerReadiness.begin()
            ServerReadiness.step("x")
        })
        assert(exits.isEmpty)
    }

    test("after any failure the gate is shut and marked failed") {
        for (
            t <- Seq[Throwable](
                new DatrisException(MinioMessage),
                new IllegalStateException("Failed to execute ApplicationRunner", new DatrisException(MinioMessage)),
                new DatrisException(TapRunnerMessage),
                new org.springframework.boot.web.server.PortInUseException(8080),
                new NoClassDefFoundError("x"),
                refusal
            )
        ) {
            ServerReadiness.ready()
            run(failing(t))
            assert(ServerReadiness.starting && ServerReadiness.startFailed, t)
        }
        assert(DatrisServiceApplication.startupExit(null)._1 != 0)
    }

    // ------------------------------------------------------------ Acceptance: the last ERROR line

    test("the last ERROR line names the failure, the step and exit status 1, never the exception's message") {
        val secretText = "secret/oss/minio-detail-q"
        for (
            t <- Seq[Throwable](
                new DatrisException("MinIO secret not found, secret name: " + secretText),
                new IllegalStateException("Failed to execute ApplicationRunner", new DatrisException("MinIO secret not found, secret name: " + secretText)),
                new NoClassDefFoundError(secretText)
            )
        ) {
            val (exits, errors) = run(failing(t, "secret store setup"))
            assert(exits == Seq(1), t)
            assert(errors.nonEmpty, t)
            val last = errors.last.getFormattedMessage
            assert(last.contains("Startup failed ("), last)
            assert(last.contains("secret store setup"), last)
            assert(last.contains("exit status 1"), last)
            assert(!last.contains(secretText), "the last line must not carry the exception message: " + last)
            assert(!last.contains("MinIO secret not found"), "the last line must not carry the exception message: " + last)
            // The old stack-trace line is kept, before the last line.
            assert(errors.init.exists(_.getFormattedMessage.contains("DatrisServiceApplication startup error")), errors.map(_.getFormattedMessage))
        }
    }

    // ------------------------------------------------------------ Acceptance: a stall never exits

    private def mainRoot: Path = Seq(Paths.get("src/main/scala"), Paths.get("datrisserver/src/main/scala")).find(Files.exists(_)).get

    test("a stalled startup never calls exit: the stall watcher only warns") {
        val (exits, _) = run(() => {
            ServerReadiness.begin()
            ServerReadiness.step("version history backfill")
            Thread.sleep(100)
        })
        assert(exits.isEmpty)
        assert(ServerReadiness.starting && !ServerReadiness.startFailed)
        val built = 1000000L
        val w = ServerReadiness.stallWarning(starting = true, failed = false, built, built + ServerReadiness.StallWarnMs, "version history backfill")
        assert(w.exists(_.startsWith("Startup has not finished 60 s after the environment was built")), w)
        val src = new String(Files.readAllBytes(mainRoot.resolve("ai/datris/util/ServerReadiness.scala")), StandardCharsets.UTF_8)
        for (s <- Seq("System.exit", ".halt(", "exitJvm", "runOrExit"))
            assert(!src.contains(s), "ServerReadiness must not end the process on a stall: found " + s)
    }

    // ------------------------------------------------------------ e2e follow-up: the secret-store step is named

    test(
        "StartupRunner.run names the configuration checks right after the multi-tenant refusal and the secret store / environment step before building the environment"
    ) {
        val src = new String(Files.readAllBytes(mainRoot.resolve("ai/datris/StartupRunner.scala")), StandardCharsets.UTF_8)
        val runAt = src.indexOf("def run(args: ApplicationArguments)")
        assert(runAt > 0, "no run")
        val run = src.substring(runAt, src.indexOf("ServerReadiness.environmentBuilt()", runAt))
        val checksAt = run.indexOf("ServerReadiness.step(ai.datris.util.ServerReadiness.ConfigChecksStep)")
        val refuseAt = run.indexOf("MultiTenantRetired.refuseIfOn(")
        val envStepAt = run.indexOf("ServerReadiness.step(ai.datris.util.ServerReadiness.EnvironmentStep)")
        val initAt = run.indexOf("initDatrisEnvironment()")
        // the multi-tenant refusal stays the first statement (MultiTenantRetiredSpec)
        assert(refuseAt > 0 && checksAt > refuseAt, "the configuration checks step must be named right after the multi-tenant refusal: " + run)
        assert(run.substring(refuseAt, checksAt).count(_ == '\n') <= 1, "nothing may run between the refusal and naming the step: " + run)
        assert(envStepAt > checksAt && envStepAt < initAt, "the environment step must be named right before initDatrisEnvironment(): " + run)
        assert(run.substring(envStepAt, initAt).count(_ == '\n') <= 2, "nothing may run between naming the step and building the environment: " + run)
        assert(ServerReadiness.ConfigChecksStep == "startup configuration checks")
        assert(ServerReadiness.EnvironmentStep == "secret store / environment")
    }

    test("a secret store failure while the environment is built names the step in the last line, never the message") {
        val (exits, errors) =
            run(failing(new DatrisException("Vault read failed for secret path: secret/oss/minio http://vault:8200"), ServerReadiness.EnvironmentStep))
        assert(exits == List(1))
        val last = errors.last.getFormattedMessage
        assert(last.startsWith("Startup failed (ai.datris.model.DatrisException) during step: secret store / environment. The server has stopped"), last)
        for (s <- Seq("secret/oss", "vault:8200", "minio")) assert(!last.contains(s), last)
    }

    // ------------------------------------------------------------ decision 4: the halt guard

    test("the halt guard waits 20 s by default") {
        assert(DatrisServiceApplication.HaltGuardDelayMs == 20000L)
    }

    test("the halt guard is a daemon thread that halts with the status once its delay has passed") {
        val halted = new CountDownLatch(1)
        val statuses = new java.util.concurrent.ConcurrentLinkedQueue[Int]()
        val t = DatrisServiceApplication.startHaltGuard(1, 50L, (s: Int) => { statuses.add(s); halted.countDown() })
        assert(t.isDaemon)
        assert(halted.await(5, TimeUnit.SECONDS), "the guard never halted")
        t.join(5000)
        assert(statuses.asScala.toList == List(1))
    }

    // ------------------------------------------------------------ review follow-up: the production wiring

    test("main runs startup through runOrExit with exitJvm; exitJvm starts the halt guard before System.exit; nothing else exits") {
        val file = mainRoot.resolve("ai/datris/DatrisServiceApplication.scala")
        val app = new String(Files.readAllBytes(file), StandardCharsets.UTF_8)
        val mainStart = app.indexOf("def main(")
        val main = app.substring(mainStart, app.indexOf("private[datris] def runOrExit", mainStart))
        assert(main.contains("runOrExit("), main)
        assert(main.contains("exitJvm"), main)
        val exitStart = app.indexOf("private def exitJvm(")
        assert(exitStart > 0, "no exitJvm")
        val exitBody = app.substring(exitStart, app.indexOf("\n    }", exitStart))
        val guardAt = exitBody.indexOf("startHaltGuard(")
        val exitAt = exitBody.indexOf("System.exit(status)")
        assert(guardAt > 0 && exitAt > guardAt, "exitJvm must start the halt guard before System.exit(status): " + exitBody)
        assert(exitBody.contains("Runtime.getRuntime.halt("), exitBody)
        // System.exit / .halt( nowhere else under src/main.
        val outside = app.substring(0, exitStart) + app.substring(exitStart + exitBody.length)
        for (s <- Seq("System.exit", ".halt(")) assert(!outside.contains(s), "found " + s + " outside exitJvm")
        val others = Files
            .walk(mainRoot)
            .iterator()
            .asScala
            .filter(p => Files.isRegularFile(p) && p.toString.endsWith(".scala") && p.toAbsolutePath != file.toAbsolutePath)
            .filter { p =>
                val src = new String(Files.readAllBytes(p), StandardCharsets.UTF_8)
                src.contains("System.exit") || src.contains(".halt(")
            }
            .toList
        assert(others.isEmpty, "System.exit or .halt( outside DatrisServiceApplication.exitJvm: " + others)
    }

    test("runOrExit still exits with 1 when logging the failure throws") {
        // The application's own logger, so no other thread's logging can
        // reach the throwing appender.
        val appLogger =
            LoggerFactory.getLogger(DatrisServiceApplication.getClass.getSimpleName).asInstanceOf[LogbackLogger]
        assert(appLogger.getName == "DatrisServiceApplication$")
        val throwing = new ch.qos.logback.core.AppenderBase[ILoggingEvent] {
            override def append(e: ILoggingEvent): Unit = throw new OutOfMemoryError("unable to create native thread")
        }
        throwing.start()
        appLogger.addAppender(throwing)
        val exits = ArrayBuffer.empty[Int]
        try DatrisServiceApplication.runOrExit(failing(new DatrisException(MinioMessage)), (s: Int) => exits += s)
        finally appLogger.detachAppender(throwing)
        assert(exits.toList == List(1))
        assert(ServerReadiness.starting && ServerReadiness.startFailed)
    }

    test("runOrExit exits once with 1 and logs a fallback last line when classifying the failure throws") {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[LogbackLogger]
        val appender = new ListAppender[ILoggingEvent]()
        appender.start()
        root.addAppender(appender)
        val exits = ArrayBuffer.empty[Int]
        val me = Thread.currentThread().getName
        val errors =
            try {
                DatrisServiceApplication.runOrExit(
                    failing(new DatrisException(MinioMessage), "Vault"),
                    (s: Int) => exits += s,
                    (_: Throwable) => throw new OutOfMemoryError("classify")
                )
                appender.list.asScala.toList.filter(e => e.getLevel == Level.ERROR && e.getThreadName == me)
            } finally root.detachAppender(appender)
        assert(exits.toList == List(1))
        val last = errors.last.getFormattedMessage
        assert(last.startsWith("Startup failed (ai.datris.model.DatrisException) during step: unknown."), last)
        assert(last.contains("exit status 1"), last)
        assert(!last.contains(MinioMessage), last)
        assert(ServerReadiness.startFailed)
    }

    test("the fallback last line is the plain line without the step: the failure's own class when its cause cannot be read, unknown for null") {
        val broken = new RuntimeException("secret") { override def getCause: Throwable = throw new IllegalStateException() }
        val line = DatrisServiceApplication.fallbackLastLine(broken)
        assert(line.startsWith("Startup failed (" + broken.getClass.getName + ") during step: unknown."), line)
        assert(!line.contains("secret"), line)
        val nul = DatrisServiceApplication.fallbackLastLine(null)
        assert(nul.startsWith("Startup failed (unknown) during step: unknown."), nul)
    }

    test("the halt guard does not halt before its delay") {
        val statuses = new java.util.concurrent.ConcurrentLinkedQueue[Int]()
        val t = DatrisServiceApplication.startHaltGuard(1, 2000L, (s: Int) => { statuses.add(s); () })
        try {
            Thread.sleep(200)
            assert(statuses.isEmpty, "halted before the delay")
        } finally {
            t.join(5000)
        }
        assert(statuses.asScala.toList == List(1))
    }
}
