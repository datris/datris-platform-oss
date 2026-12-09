package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.{CodeRepoConfig, DatrisEnvironment}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._

/** Story: Repository tap scripts outside the tap script area: scheduled runs
  * stop (plans/stories/tap-repository-script-guard-enforced.md), Acceptance
  * bullet 7 and the D1 (a) pins: the guard sits on the RUN only, so the code
  * repository store is unchanged. It still reads a tap script outside the
  * area (the editor display `GET /tap`, the storage move, version history,
  * drift pull and export depend on it) and writes no WARN for it any more
  * (D4: `warnIfOutsideArea`, `OutsideAreaWarnKey`, `outsideAreaWarning`
  * removed). A pipeline's repository store reads as before. Built-in storage
  * is untouched (D3 a).
  *
  * Kept beside [[TapScriptStoreReadGuardSpec]], whose Part C tests pin the
  * v1.66.0 WARN and are rewritten by the implementer. The repository store
  * here is a `GithubScriptStore` over a fake configuration and file reader;
  * no repository request is made. */
class TapRepositoryGuardStoreReadSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        DatrisEnvironment.init(env)
        GlobalStateFixture.installEnv(env)
    }

    override def afterEach(): Unit = GlobalStateFixture.installEnv(savedValues)

    private val RepoCfg = CodeRepoConfig(
        repo = "acme/scripts",
        branch = "main",
        authSecretName = "repo-token",
        enabled = true,
        pathPrefix = "datris-taps/",
        earlierPathPrefixes = new java.util.ArrayList[String](Seq("old-taps/").asJava)
    )

    private val Content = "def fetch():\n    return []"

    private def freshSha(): String = {
        val r = new java.util.Random()
        (1 to 40).map(_ => "0123456789abcdef".charAt(r.nextInt(16))).mkString
    }

    /** A repository store over a fake reader that counts its file reads; the head moves on every lookup. */
    private class Repo(family: String => ScriptFamily = n => ScriptFamily.Tap(n), headContent: String = Content) {
        val reads = new AtomicInteger(0)
        val head: String = freshSha()
        val store = new GithubScriptStore(
            family,
            null,
            () => Some(RepoCfg),
            _ => head,
            (_, _, ref) => {
                reads.incrementAndGet()
                Some(RepoFile(if (ref == head) headContent else Content, if (ref == head) "blob-head" else "blob-pinned", ref))
            }
        )
        val tapStore: TapCodeStore = new TapCodeStore { protected val underlying: CodeStore = store }
    }

    private def withCache[T](f: => T): T = {
        val dir = java.nio.file.Files.createTempDirectory("tap-repo-guard-cache")
        val old = sys.props.get("datris.tap.cache.dir")
        sys.props("datris.tap.cache.dir") = dir.toString
        try f
        finally old match { case Some(v) => sys.props("datris.tap.cache.dir") = v; case None => sys.props.remove("datris.tap.cache.dir") }
    }

    private def warnsOf[T](f: => T): (T, List[String]) = {
        val root = org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[ch.qos.logback.classic.Logger]
        val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]()
        appender.start()
        root.addAppender(appender)
        try {
            val r = f
            (r, appender.list.asScala.toList.filter(_.getLevel == ch.qos.logback.classic.Level.WARN).map(_.getFormattedMessage))
        } finally root.detachAppender(appender)
    }

    private val outsideRepo = Seq("elsewhere/x.py", "datris-taps/pipelines/orders/transformation.py", "old-taps/pipelines/orders/x.py", "datris-taps/pipelines")

    private def repoTap(name: String, path: String) =
        ai.datris.model.TapConfig(
            name = name,
            description = "d",
            targetPipeline = "ledger",
            scriptStorage = "github",
            scriptRepoPath = path,
            scriptCommitSha = freshSha()
        )

    test("reading a tap script outside the area writes no WARN (the daily warning is removed)") {
        withCache {
            for (p <- outsideRepo) {
                val tap = "no-warn-" + System.nanoTime()
                val (read, warns) = warnsOf(new Repo().store.readScript(ScriptRef(tap, "github", scriptRepoPath = p, scriptCommitSha = freshSha())))
                assert(read.isDefined, p)
                assert(!warns.exists(_.contains(tap)), p + ": " + warns.mkString("\n"))
                assert(!warns.exists(_.toLowerCase.contains("next release")), p + ": " + warns.mkString("\n"))
            }
        }
    }

    test("the WARN helpers are gone: GithubScriptStore has no outsideAreaWarning and no OutsideAreaWarnKey") {
        val members = GithubScriptStore.getClass.getMethods.map(_.getName).toSet ++ GithubScriptStore.getClass.getDeclaredMethods.map(_.getName).toSet
        for (gone <- Seq("outsideAreaWarning", "OutsideAreaWarnKey", "warnIfOutsideArea"))
            assert(!members.exists(m => m == gone || m.endsWith("$$" + gone)), gone + " is still a member of GithubScriptStore")
        val cls = classOf[GithubScriptStore].getDeclaredMethods.map(_.getName)
        assert(!cls.exists(m => m == "warnIfOutsideArea" || m.endsWith("$$warnIfOutsideArea")), cls.mkString(", "))
    }

    test("pin (passes today and after): the repository store still reads, and finds, a tap script outside the area, from the repository") {
        withCache {
            for (p <- outsideRepo) {
                val repo = new Repo()
                val tap = repoTap("outside-" + System.nanoTime(), p)
                assert(repo.tapStore.readScript(tap).contains(Content), p + ": the run's read and version history")
                assert(repo.tapStore.scriptExists(tap), p + ": the exists check")
                assert(repo.reads.get >= 1, p + ": read from the repository")
            }
        }
    }

    test("pin (passes today and after): the editor display read (GET /tap) shows a repository tap script outside the area") {
        withCache {
            val repo = new Repo()
            val tap = repoTap("display-" + System.nanoTime(), "elsewhere/x.py")
            assert(repo.tapStore.readScriptForDisplay(tap).contains(Content))
        }
    }

    test("pin (passes today and after): drift pull reads a repository tap script outside the area at branch head") {
        withCache {
            val repo = new Repo(headContent = "def fetch():\n    return [1]")
            val tap = repoTap("drift-" + System.nanoTime(), "elsewhere/x.py")
            val pulled = repo.store.pullLatest(ScriptRef.of(tap))
            assert(pulled.contains(("def fetch():\n    return [1]", repo.head)), pulled.toString)
            assert(repo.store.driftHead(ScriptRef.of(tap)).contains(repo.head), "drift is still detected for it")
        }
    }

    test("pin (passes today and after): a pipeline's repository store reads its scripts as before, with no WARN") {
        withCache {
            val repo = new Repo(family = k => ScriptFamily.Pipeline("orders", k))
            val (read, warns) = warnsOf(
                repo.store.readScript(ScriptRef(
                    "transformation",
                    "github",
                    scriptRepoPath = "datris-taps/pipelines/orders/transformation.py",
                    scriptCommitSha = freshSha()
                ))
            )
            assert(read.contains(Content) && repo.reads.get == 1)
            assert(!warns.exists(_.contains("transformation")), warns.mkString("\n"))
        }
    }

    test("pin (passes today and after): built-in storage is unchanged: run read refused outside tap-scripts/, display read still shows it") {
        val o = org.mockito.Mockito.mock(classOf[ObjectStoreUtility])
        org.mockito.Mockito
            .when(o.readBucketObject(org.mockito.ArgumentMatchers.eq(env.environment + "-config"), org.mockito.ArgumentMatchers.anyString()))
            .thenReturn(Some(Content))
        val store = MinioCodeStore.tapStore(o).asInstanceOf[MinioScriptStore]
        val outside = ScriptRef("legacy", "minio", "uploads/legacy/legacy.py")
        assert(store.readScript(outside).isEmpty, "the built-in run read still refuses outside tap-scripts/")
        assert(store.readForDisplay(outside).contains(Content), "the built-in display read still shows it")
        assert(store.readScript(ScriptRef("ok", "minio", "tap-scripts/ok_1a2b3c4d.py")).contains(Content))
    }
}
