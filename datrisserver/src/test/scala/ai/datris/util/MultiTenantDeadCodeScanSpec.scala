package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.collection.JavaConverters._

/** Story: remove the multi-tenant code paths left behind by the retired
  * setting (plans/stories/retire-multi-tenant-dead-code.md), Steps 3 and 4.
  *
  * Source scans over `datrisserver/src/main` (Scala and resources), in the
  * style of the repo's other wording sweeps. They fail until the story is
  * done. Part 1 and Part 2 are separate tests so Part 2 can ship in its own
  * story: the Part 2 test is expected to fail after Part 1 alone.
  *
  * What may remain after Part 1:
  *   - `StartupRunner`: the `@Value("${multiTenant:false}") var multiTenant`
  *     declaration, the refusal (`MultiTenantRetired.refuseIfOn(multiTenant)`)
  *     and, until Part 2, the field passed to `DatrisEnvironment(...)`.
  *   - `model/DatrisEnvironment.scala`: the `multiTenant: Boolean` field only
  *     (until Part 2).
  *   - `api/VersionAPIController.scala`: the constant `"multiTenant" -> "false"`
  *     and its deprecation comment.
  *   - `util/MultiTenantRetired.scala` and `DatrisServiceApplication.scala`:
  *     the refusal message and its handling (words only).
  *   - `resources/application.yaml`: the retired key and its comment.
  *   - `util/TapScriptGenerator.scala`: the tap-generation prompt mentions
  *     multi-tenant mode in words. Changing prompt text changes what the AI
  *     sees on every install, which the story's Out of scope forbids, so the
  *     words may stay here (reported to the owner; not this story's call).
  * Everything else: no `multiTenant`, `isMultiTenant`, `tenantDatabase` or
  * `api-key-mappings`, and no "multi-tenant" in code or comments.
  *
  * After Part 2: the same, except `DatrisEnvironment` has no `multiTenant`
  * and `StartupRunner` keeps only its own `@Value` field and the refusal. */
class MultiTenantDeadCodeScanSpec extends AnyFunSuite {

    private def mainRoot: Path = Seq(Paths.get("src/main"), Paths.get("datrisserver/src/main")).find(Files.exists(_)).get
    private def read(p: Path): String = new String(Files.readAllBytes(p), StandardCharsets.UTF_8)
    private def rel(p: Path): String = mainRoot.relativize(p).toString.replace('\\', '/')

    private def sources: Seq[Path] =
        Files
            .walk(mainRoot)
            .iterator()
            .asScala
            .filter(p => Files.isRegularFile(p) && Seq(".scala", ".yaml", ".yml", ".properties", ".conf").exists(p.toString.endsWith))
            .toSeq

    private val StartupRunner = "scala/ai/datris/StartupRunner.scala"
    private val Environment = "scala/ai/datris/model/DatrisEnvironment.scala"
    private val Version = "scala/ai/datris/api/VersionAPIController.scala"
    private val Retired = "scala/ai/datris/util/MultiTenantRetired.scala"
    private val Application = "scala/ai/datris/DatrisServiceApplication.scala"
    private val AppYaml = "resources/application.yaml"
    private val TapPrompt = "scala/ai/datris/util/TapScriptGenerator.scala"

    /** Code identifiers of the mode (case-sensitive; `MultiTenantRetired`
      * does not match `\bmultiTenant\b`). */
    private val identifiers = """\bmultiTenant\b|\bisMultiTenant\b|\btenantDatabase\b|api-key-mappings""".r

    /** The mode in words, any case. */
    private val words = """(?i)multi-tenant""".r

    /** `file:line: text` for every line of `files` matching `re`. */
    private def hits(re: scala.util.matching.Regex, files: Seq[Path]): Seq[String] =
        for {
            p <- files
            (line, i) <- read(p).linesIterator.zipWithIndex.toSeq
            if re.findFirstIn(line).isDefined
        } yield rel(p) + ":" + (i + 1) + ": " + line.trim

    private def outside(allowed: Set[String]): Seq[Path] = sources.filterNot(p => allowed.contains(rel(p)))

    private def linesOf(file: String, re: scala.util.matching.Regex): Seq[String] =
        read(mainRoot.resolve(file)).linesIterator.map(_.trim).filter(l => re.findFirstIn(l).isDefined).toSeq

    private def isComment(l: String): Boolean = l.startsWith("//") || l.startsWith("*") || l.startsWith("/*") || l.startsWith("#")

    // ---------------------------------------------------------------- Part 1

    test("Part 1: no multiTenant, isMultiTenant, tenantDatabase or api-key-mappings outside StartupRunner, DatrisEnvironment and VersionAPIController") {
        val found = hits(identifiers, outside(Set(StartupRunner, Environment, Version, AppYaml)))
        assert(found.isEmpty, "multi-tenant code left behind:\n" + found.mkString("\n"))
    }

    test("Part 1: no \"multi-tenant\" in code or comments outside the refusal, the version constant and the retired setting") {
        val found = hits(words, outside(Set(StartupRunner, Environment, Version, Retired, Application, AppYaml, TapPrompt)))
        assert(found.isEmpty, "multi-tenant wording left behind:\n" + found.mkString("\n"))
    }

    test("Part 1: no code reads the flag: `.multiTenant` is read nowhere in the server") {
        val read = """\.multiTenant\b""".r
        val found = hits(read, sources).filterNot(h => isComment(h.split(": ", 2).last))
        assert(found.isEmpty, "the flag is still read:\n" + found.mkString("\n"))
    }

    test("Part 1: StartupRunner names multiTenant only for its own setting, the refusal and the field it still passes") {
        val left = linesOf(StartupRunner, identifiers).filterNot(isComment)
        val allowed: String => Boolean = l =>
            l == "@Value(\"${multiTenant:false}\")" ||
                l == "var multiTenant: Boolean = _" ||
                l.contains("MultiTenantRetired.refuseIfOn(multiTenant)") ||
                l == "multiTenant," || l == "multiTenant = multiTenant," // the DatrisEnvironment(...) argument, until Part 2
        val other = left.filterNot(allowed)
        assert(other.isEmpty, "StartupRunner still uses the flag:\n" + other.mkString("\n"))
    }

    test("Part 1: DatrisEnvironment keeps the field only; forEnvironment and request-time tenant resolution are gone") {
        val env = linesOf(Environment, identifiers).filterNot(isComment)
        assert(env.forall(_ == "multiTenant: Boolean,"), "DatrisEnvironment still uses the flag:\n" + env.mkString("\n"))
        val forEnv = hits("""\bforEnvironment\b""".r, sources)
        assert(forEnv.isEmpty, "forEnvironment (per-tenant environment) is still defined or called:\n" + forEnv.mkString("\n"))
    }

    test("Part 1: VersionAPIController keeps only the constant \"multiTenant\" -> \"false\"") {
        val v = linesOf(Version, identifiers).filterNot(isComment)
        assert(v == Seq("\"multiTenant\" -> \"false\","), "VersionAPIController: " + v.mkString("\n"))
    }

    // ---------------------------------------------------------------- Part 2

    test("Part 2: the DatrisEnvironment field is gone; only StartupRunner's own setting and the version constant remain") {
        val found = hits(identifiers, outside(Set(StartupRunner, Version, AppYaml)))
        assert(found.isEmpty, "multi-tenant code left behind:\n" + found.mkString("\n"))
        val runner = linesOf(StartupRunner, identifiers).filterNot(isComment)
        val other = runner.filterNot(l =>
            l == "@Value(\"${multiTenant:false}\")" || l == "var multiTenant: Boolean = _" || l.contains("MultiTenantRetired.refuseIfOn(multiTenant)")
        )
        assert(other.isEmpty, "StartupRunner still passes or reads the flag:\n" + other.mkString("\n"))
        val wordsLeft = hits(words, outside(Set(StartupRunner, Version, Retired, Application, AppYaml, TapPrompt)))
        assert(wordsLeft.isEmpty, "multi-tenant wording left behind:\n" + wordsLeft.mkString("\n"))
    }
}
