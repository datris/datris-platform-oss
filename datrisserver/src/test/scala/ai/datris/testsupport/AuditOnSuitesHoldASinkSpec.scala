package ai.datris.testsupport

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.collection.JavaConverters._

/** plans/stories/server-tests-order-dependent.md, Acceptance 5 (source scan,
  * like PlatformCollectionsSpec's): a suite that turns the audit log on must
  * not send entries to the real process-wide queue and writer thread. Every
  * test file that names `auditEnv(` or `useAuditLog = true` also uses
  * GlobalStateFixture, or sets `AuditLog.sinkOverride` or
  * `AuditLog.persistOverride` itself. The line that defines `auditEnv` does
  * not count as naming it. */
class AuditOnSuitesHoldASinkSpec extends AnyFunSuite {

    private def testRoot: Path = Seq(Paths.get("src/test/scala"), Paths.get("datrisserver/src/test/scala")).find(Files.exists(_)).get
    private def read(p: Path): String = new String(Files.readAllBytes(p), StandardCharsets.UTF_8)

    private val auditOn = """auditEnv\(|useAuditLog\s*=\s*true""".r
    private val holdsASink = """GlobalStateFixture|AuditLog\.sinkOverride\s*=|AuditLog\.persistOverride\s*=""".r
    private val self = "AuditOnSuitesHoldASinkSpec.scala"
    // Defines auditEnv (its body says useAuditLog = true) and installs nothing.
    private val definesTheFixture = "ScopeDenialWording.scala"

    private def namesAuditOn(text: String): Boolean =
        text.split("\n").exists(line => !line.contains("def auditEnv(") && auditOn.findFirstIn(line).isDefined)

    test("every test file that turns the audit log on holds a sink, a persist override or GlobalStateFixture") {
        val files = Files.walk(testRoot).iterator().asScala.filter(p =>
            p.toString.endsWith(".scala") && !Set(self, definesTheFixture).contains(p.getFileName.toString)
        ).toList
        val auditOnFiles = files.filter(p => namesAuditOn(read(p)))
        assert(auditOnFiles.size >= 30, "the scan found " + auditOnFiles.size + " audit-on files; is the pattern still right?")
        val offenders = auditOnFiles.filter(p => holdsASink.findFirstIn(read(p)).isEmpty).map(p => testRoot.relativize(p).toString).sorted
        assert(offenders.isEmpty, offenders.size + " audit-on test files with no sink:\n" + offenders.mkString("\n"))
    }
}
