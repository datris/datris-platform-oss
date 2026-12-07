package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.TapConfig
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.mutable

/** Review of 87381b69, finding 3 (lead ruling): NO lane may change a stored
  * tap's script reference, HTTP definition or packages without minting a
  * version authored by the caller; otherwise the next version's author would
  * be credited with that change ([[TapLastEditor]]). Behaviour: every delta a
  * plain (unversioned) tap write applies leaves the code fields as they were.
  * Tripwire: the plain-write call sites in the server are exactly the ones
  * listed here, each with what it writes; a new one must be reviewed and
  * added. Finding 7: the version collection's (entityName, version desc)
  * index. */
class TapCodeChangeVersionedSpec extends AnyFunSuite {

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](java.util.Arrays.asList(xs: _*))

    private val stored = TapConfig(
        name = "t",
        description = "d",
        scriptPath = "tap-scripts/t_aaaa1111.py",
        targetPipeline = "p",
        packages = jl("requests"),
        createdByKeyLabel = "rag-k",
        lastRunStatus = "success"
    )

    /** A source whose code fields all differ from `stored`. */
    private val other = stored.copy(
        scriptPath = "tap-scripts/t_bbbb2222.py",
        scriptStorage = "github",
        scriptRepoPath = "datris-taps/t.py",
        scriptCommitSha = "abc",
        scriptKind = "http",
        endpointUrl = "https://x.example.org",
        packages = jl("pandas"),
        lastRunStatus = "failure",
        lastTestRunStatus = "success",
        createdByKeyLabel = "session:ada"
    )

    test("the plain-write deltas (run status, test status, owner change) never change the code fields") {
        val deltas: Seq[(String, TapConfig => TapConfig)] = Seq(
            "run status" -> TapConfigIO.runFieldsOf(other),
            "test status" -> TapConfigIO.testFieldsOf(other),
            "run and test status (writeRunState)" -> (TapConfigIO.runFieldsOf(other) andThen TapConfigIO.testFieldsOf(other)),
            "owner change" -> ((t: TapConfig) => t.copy(createdByKeyLabel = other.createdByKeyLabel)),
            "dependency stamp" -> ((t: TapConfig) => t.copy(inferredDependsOn = jl("x")))
        )
        for ((what, d) <- deltas) assert(TapLastEditor.sameCode(stored, d(stored)), what)
        assert(!TapLastEditor.sameCode(stored, other), "sameCode sees a code change")
        assert(!TapLastEditor.sameCode(stored, stored.copy(packages = jl("pandas"))), "a package change is a code change")
    }

    private def source(rel: String): String = {
        val file = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel))
            .find(java.nio.file.Files.isRegularFile(_)).getOrElse(fail(rel + " not found"))
        new String(java.nio.file.Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8)
    }

    /** Plain tap writes per file: TapConfigIO.write / updateStored /
      * updateRunState / writeRunState, and io.write. Each is listed with what
      * it may change; none changes a code field. */
    private val Allowed: Map[String, Int] = Map(
        // run status (runFieldsOf), test stamps (testFieldsOf), via Effects
        "src/main/scala/ai/datris/util/TapRunner.scala" -> 2,
        // catalog restore's dependency re-stamp (inferredDependsOn, same reference only); ordered enable's test stamp (testFieldsOf)
        "src/main/scala/ai/datris/api/CatalogAPIController.scala" -> 2,
        // incident rehearsal test stamp (testFieldsOf) and its stamp write (lastTestRun* only)
        "src/main/scala/ai/datris/incident/IncidentRunner.scala" -> 2,
        // IO seams (3), dependency stamp (inferredDependsOn, same reference only), AI repoint and upload when the
        // code is the same (guarded by TapLastEditor.sameCode), owner change (createdByKeyLabel), test stamp (testFieldsOf)
        "src/main/scala/ai/datris/api/TapAPIController.scala" -> 8,
        // stuck-at-running reset: the live-store write seam (1) and one updateStored that changes only
        // lastRunStatus, lastRunError, lastRunRetrySafe, lastRunInstance on the tap re-read under its lock
        "src/main/scala/ai/datris/util/TapRunningReset.scala" -> 2,
        // script-author backfill: one updateStored in three forms (the live startup pass and its two seam
        // forms); it changes only scriptAuthor and scriptAuthorKind on the tap re-read under its lock
        "src/main/scala/ai/datris/util/TapScriptAuthor.scala" -> 3,
        "src/main/scala/ai/datris/api/CodeRepoAPIController.scala" -> 0,
        "src/main/scala/ai/datris/api/PipelineAPIController.scala" -> 0,
        "src/main/scala/ai/datris/api/EntityVersionAPIController.scala" -> 0
    )

    private val PlainWrite = """TapConfigIO\.write\(|TapConfigIO\.updateStored\(|TapConfigIO\.updateRunState\(|TapConfigIO\.writeRunState\(|\bio\.write\(""".r

    test("tripwire: the plain tap-write call sites in ALL of src/main/scala (but TapConfigIO) are exactly the reviewed ones") {
        val root = Seq(java.nio.file.Paths.get("src/main/scala"), java.nio.file.Paths.get("datrisserver/src/main/scala"))
            .find(java.nio.file.Files.isDirectory(_)).getOrElse(fail("src/main/scala not found")).toAbsolutePath
        val base = root.getParent.getParent.getParent
        val files = scala.collection.JavaConverters.asScalaIterator(java.nio.file.Files.walk(root).iterator()).toList
            .filter(p => p.toString.endsWith(".scala") && !p.toString.endsWith("util/TapConfigIO.scala"))
        val found = files.flatMap { p =>
            val n = PlainWrite.findAllIn(new String(java.nio.file.Files.readAllBytes(p), java.nio.charset.StandardCharsets.UTF_8)).size
            if (n == 0) None else Some(base.relativize(p).toString.replace('\\', '/') -> n)
        }.toMap
        assert(found == Allowed.filter(_._2 > 0), "plain tap writes changed; review each new one against the rule, then update this list: " + found)
    }

    test("the AI repoint and the upload write a same-code tap only through the sameCode guard (source)") {
        val c = source("src/main/scala/ai/datris/api/TapAPIController.scala")
        assert(c.split("TapLastEditor.sameCode").length - 1 >= 2, "the plain repoint writes are not guarded")
    }

    // ---------------------------------------------------------------- finding 7: the version index

    private def uniqueTable(tag: String): String = "vidx-" + tag + "-" + java.util.UUID.randomUUID()

    test("version index: one build per table, keys (entityName asc, version desc); a failed build is retried; nothing reaches the caller") {
        val table = uniqueTable("once")
        val builds = mutable.Buffer[(String, Seq[(String, Int)])]()
        TapLastEditor.ensureVersionIndex(table, (t, k) => builds += ((t, k)), _.run())
        TapLastEditor.ensureVersionIndex(table, (t, k) => builds += ((t, k)), _.run())
        assert(builds.toList == List((table, Seq("entityName" -> 1, "version" -> -1))))
        val failing = uniqueTable("retry")
        var attempts = 0
        def boom(t: String, k: Seq[(String, Int)]): Unit = { attempts += 1; throw new RuntimeException("mongo down") }
        TapLastEditor.ensureVersionIndex(failing, boom, _.run())
        TapLastEditor.ensureVersionIndex(failing, boom, _.run())
        assert(attempts == 2)
    }

    test("version index: requested at start and on first use of the live lookup (source)") {
        assert(source("src/main/scala/ai/datris/StartupRunner.scala").contains("TapLastEditor.ensureVersionIndex("))
        assert(source("src/main/scala/ai/datris/util/TapLastEditor.scala").contains("ensureVersionIndex(table)"))
    }
}
