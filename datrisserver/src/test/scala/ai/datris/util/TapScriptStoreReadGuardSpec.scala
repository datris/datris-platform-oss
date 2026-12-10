package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.DatrisEnvironment
import org.mockito.ArgumentMatchers.{anyString, eq => eqTo}
import org.mockito.Mockito.{mock, never, verify, when}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

/** Story: A tap's script reference and secret are used only by a caller
  * entitled to them, and review needs update permission (enforcement)
  * (plans/stories/tap-save-references-in-scope-enforced.md), rule 6's store
  * half: `MinioScriptStore.readScript` refuses a key outside its own prefix
  * (defence in depth, as its delete guard does), so a stored tap whose
  * script sits outside `tap-scripts/` is no longer read. Pipeline script
  * stores, built with their own prefix, still read.
  *
  * Acceptance: "The script store returns nothing for a key outside its own
  * prefix; pipeline script reads are unaffected."
  */
class TapScriptStoreReadGuardSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        DatrisEnvironment.init(env)
        GlobalStateFixture.installEnv(env)
    }

    override def afterEach(): Unit = GlobalStateFixture.installEnv(savedValues)

    private val Bucket = env.environment + "-config"
    private val Script = Some("def fetch():\n    return []")

    private def objects(): ObjectStoreUtility = {
        val o = mock(classOf[ObjectStoreUtility])
        when(o.readBucketObject(eqTo(Bucket), anyString())).thenReturn(Script)
        o
    }

    private val outside = Seq(
        "uploads/legacy/sales-legacy.py",
        "pipeline-scripts/sales-orders/transformation_1a2b3c4d.py",
        "TAP-SCRIPTS/sales-tap_1.py",
        "/tap-scripts/sales-tap_1.py",
        "validation-schemas/sales-orders.json"
    )

    test("the tap script store returns nothing for a key outside tap-scripts/, and does not ask the object store") {
        for (p <- outside) {
            val o = objects()
            val store = MinioCodeStore.tapStore(o)
            assert(store.readScript(ScriptRef("sales-legacy", "minio", p)).isEmpty, p)
            assert(!store.scriptExists(ScriptRef("sales-legacy", "minio", p)), p)
            verify(o, never()).readBucketObject(anyString(), eqTo(p))
        }
    }

    test("a store built with any prefix reads nothing outside that prefix") {
        val o = objects()
        val store = new MinioScriptStore("tap-scripts/", o)
        assert(store.readScript(ScriptRef("sales-legacy", "minio", "uploads/legacy/sales-legacy.py")).isEmpty)
    }

    test("pin: the tap script store still reads a key inside tap-scripts/") {
        val o = objects()
        assert(MinioCodeStore.tapStore(o).readScript(ScriptRef("sales-tap", "minio", "tap-scripts/sales-tap_11111111.py")) == Script)
    }

    test("pin: a pipeline's script store, built with its own prefix, still reads its scripts") {
        val o = objects()
        val store = MinioCodeStore.forPipeline("sales-orders", o)
        assert(store.readScript(ScriptRef("transformation", "minio", "pipeline-scripts/sales-orders/transformation_1a2b3c4d.py")) == Script)
        assert(store.readScript(ScriptRef("dataQuality", "minio", "pipeline-scripts/sales-orders/dataQuality_5e6f7a8b.py")) == Script)
    }

    // ================================================================ story: tap-placeholder-name-and-small-gaps, Part C
    //
    // Owner ruling 2026-12-07, C1 (b), then
    // plans/stories/tap-repository-script-guard-enforced.md (owner ruling
    // 2026-12-08, D1 a and D4): the code repository store does NOT refuse a
    // tap path outside the tap script area. The guard sits on the RUN
    // (`TapRunner.scriptAreaRefusal`, pinned in
    // TapRepositoryScriptGuardRunSpec), so the store still reads such a
    // script for the editor display, the storage move, drift pull, export and
    // version history, and the daily WARN of v1.66.0 is removed (pinned in
    // TapRepositoryGuardStoreReadSpec). "Inside" (C2 (a)): under the current
    // prefix or a recorded earlier one, plain segments after it, not in its
    // `pipelines/` folder; with no prefix configured, everything outside
    // `pipelines/`. A pipeline's repository store is untouched.

    private val RepoCfg = ai.datris.model.CodeRepoConfig(
        repo = "acme/scripts",
        branch = "main",
        pathPrefix = "datris-taps/",
        earlierPathPrefixes = new java.util.ArrayList[String](java.util.Arrays.asList("old-taps/"))
    )

    private def freshSha(): String = {
        val r = new java.util.Random()
        (1 to 40).map(_ => "0123456789abcdef".charAt(r.nextInt(16))).mkString
    }

    /** A repository store over a fake client that counts its file reads. */
    private class Repo(cfg: ai.datris.model.CodeRepoConfig = RepoCfg, family: String => ScriptFamily = n => ScriptFamily.Tap(n)) {
        val reads = new java.util.concurrent.atomic.AtomicInteger(0)
        val store = new GithubScriptStore(
            family,
            null,
            () => Some(cfg),
            _ => freshSha(),
            (_, _, ref) => { reads.incrementAndGet(); Some(RepoFile("def fetch():\n    return []", "blob", ref)) }
        )
    }

    private def withCache[T](f: => T): T = {
        val dir = java.nio.file.Files.createTempDirectory("tap-read-guard-cache")
        val old = sys.props.get("datris.tap.cache.dir")
        sys.props("datris.tap.cache.dir") = dir.toString
        try f
        finally old match { case Some(v) => sys.props("datris.tap.cache.dir") = v; case None => sys.props.remove("datris.tap.cache.dir") }
    }

    private def warnsOf[T](f: => T): (T, List[String]) = {
        import scala.collection.JavaConverters._
        val root = org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[ch.qos.logback.classic.Logger]
        val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]()
        appender.start()
        root.addAppender(appender)
        try {
            val r = f
            (r, appender.list.asScala.toList.filter(_.getLevel == ch.qos.logback.classic.Level.WARN).map(_.getFormattedMessage))
        } finally root.detachAppender(appender)
    }

    private def repoRef(tap: String, path: String): ScriptRef = ScriptRef(tap, "github", scriptRepoPath = path, scriptCommitSha = freshSha())

    private val outsideRepo = Seq("elsewhere/x.py", "datris-taps/pipelines/orders/transformation.py", "old-taps/pipelines/orders/x.py", "datris-taps/pipelines")

    test(
        "C1 (b), pin (passes today and after): the repository store still reads a tap script outside the area, with a repository request (the guard sits on the run, not the store)"
    ) {
        withCache {
            for (p <- outsideRepo) {
                val repo = new Repo()
                val tap = "outside-" + System.nanoTime()
                assert(repo.store.readScript(repoRef(tap, p)).isDefined, p)
                assert(repo.store.scriptExists(repoRef(tap, p)), p)
                assert(repo.reads.get >= 1, p + ": read from the repository")
            }
        }
    }

    test(
        "C1 (b), pin (passes today and after): no WARN for a tap under the current prefix, under a recorded earlier prefix (C2), or anywhere outside pipelines/ with no prefix"
    ) {
        withCache {
            val cases = Seq(
                RepoCfg -> "datris-taps/inside.py",
                RepoCfg -> "old-taps/inside.py",
                RepoCfg.copy(pathPrefix = "", earlierPathPrefixes = new java.util.ArrayList[String]()) -> "anywhere/inside.py"
            )
            for ((cfg, p) <- cases) {
                val tap = "quiet-" + System.nanoTime()
                val repo = new Repo(cfg)
                val (read, warns) = warnsOf(repo.store.readScript(repoRef(tap, p)))
                assert(read.isDefined, p)
                assert(!warns.exists(_.contains(tap)), p + ": " + warns.mkString("\n"))
            }
        }
    }

    test("C1 (b), pin (passes today and after): a pipeline's repository store reads its scripts as before, with no WARN") {
        withCache {
            val repo = new Repo(family = k => ScriptFamily.Pipeline("orders", k))
            val (read, warns) = warnsOf(repo.store.readScript(repoRef("transformation", "datris-taps/pipelines/orders/transformation.py")))
            assert(read.isDefined && repo.reads.get == 1)
            assert(!warns.exists(_.contains("transformation")), warns.mkString("\n"))
        }
    }
}
