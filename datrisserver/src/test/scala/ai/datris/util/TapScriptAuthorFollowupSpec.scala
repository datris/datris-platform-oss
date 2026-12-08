package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.{ScopeDenialFixtures, TapPrincipal, TapRunTokens}
import ai.datris.auth.TapPrincipal.{Full, Resolution}
import ai.datris.model._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

/** plans/stories/tap-script-author-field.md, review follow-ups 3, 4 and 9:
  * the real run path holds a recorded tap to its author with no
  * last-editor read; the request-author carrier (`TapScriptAuthor.by`) is
  * scoped to its block and thread; one unreadable tap does not stop the
  * backfill. */
class TapScriptAuthorFollowupSpec extends AnyFunSuite with BeforeAndAfterEach {

    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        ScopeDenialFixtures.install(ScopeDenialFixtures.auditEnv()) // API keys on
        AuditLog.sinkOverride = (_: AuditEntry) => ()
    }

    override def afterEach(): Unit = {
        AuditLog.sinkOverride = null
        APIKeyValidator.resolveByLabelOverride = null
        ScopeDenialFixtures.install(savedValues)
    }

    private val base = TapConfig(
        name = "follow-orders",
        description = "orders",
        scriptPath = "tap-scripts/follow-orders_aaaa1111.py",
        targetPipeline = null,
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        createdAt = "2026-01-01 00:00:00"
    )

    private def pair(t: TapConfig): (String, String) = (t.scriptAuthor, t.scriptAuthorKind)

    // ================================================================ 3: the real run path

    test("a run of a tap with a recorded key author is held to that key, with no last-editor read (TapRunner.run)") {
        val salesReader = ScopeDenialFixtures.key("sales-reader", "pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "query:*")
        APIKeyValidator.resolveByLabelOverride = l => if (l == "sales-reader") Some(salesReader) else None
        val editorReads = new AtomicInteger(0)
        val fx = new TapRunner.Effects {
            override def writeTap(t: TapConfig): Unit = ()
            override def readState(tapName: String): String = null
            override def commitState(state: TapState): Unit = ()
            override def writeRunLog(log: TapRunLog): Unit = ()
            override def readPipeline(name: String): PipelineConfig = null
            override def submit(s: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = "pt"
            override def resolveOwner(label: String): Resolution = Full
            override def resolveLastEditor(tapName: String): List[Resolution] = { editorReads.incrementAndGet(); Nil }
        }
        var held: TapRunTokens.HeldTo = null
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        val savedObserver = TapScriptRunner.heldToObserver
        TapRunner.effects = fx
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => TapScriptResult(null, 0, null)
        TapScriptRunner.heldToObserver = h => held = h
        try TapRunner.run(base.copy(scriptAuthor = "sales-reader", scriptAuthorKind = "key"), mode = "run", trigger = "manual", scriptOverride = "# spec\n")
        finally {
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
            TapScriptRunner.heldToObserver = savedObserver
        }
        assert(held != null, "the run did not reach the script")
        assert(held.reads.map(_.label).contains("sales-reader"), held.reads.map(_.label).toString)
        assert(editorReads.get == 0, "the last-editor derivation was read for a recorded tap")
    }

    // ================================================================ 4: the request-author carrier

    private val edit = (t: TapConfig) => t.copy(scriptPath = "tap-scripts/follow-orders_" + "%08x".format(t.version + 0xe0) + ".py")

    private def worldWithAda(): TapScriptAuthorWorld = {
        val w = new TapScriptAuthorWorld
        w.put(base.copy(scriptAuthor = "session:ada", scriptAuthorKind = "user"))
        w
    }

    test("a block that threw leaves no request author behind: a following unnamed write records the actor as history") {
        val w = worldWithAda()
        intercept[IllegalStateException] {
            TapScriptAuthor.by(("rag-k", "key")) { throw new IllegalStateException("lane failed") }
        }
        w.versioned(edit(w.tap(base.name)), "updated", "rag-k")
        assert(pair(w.tap(base.name)) == ("rag-k", "history"), pair(w.tap(base.name)).toString)
        assert(TapScriptAuthor.requestStamped(base) eq base, "a request author is still named on this thread")
    }

    test("a nested request author is restored to the outer one when the inner block ends") {
        val w = worldWithAda()
        TapScriptAuthor.by(("outer", "key")) {
            TapScriptAuthor.by(("inner", "key")) {
                assert(pair(TapScriptAuthor.requestStamped(base)) == ("inner", "key"))
            }
            assert(pair(TapScriptAuthor.requestStamped(base)) == ("outer", "key"))
            w.versioned(edit(w.tap(base.name)), "updated", "outer")
        }
        assert(pair(w.tap(base.name)) == ("outer", "key"), pair(w.tap(base.name)).toString)
        assert(TapScriptAuthor.requestStamped(base) eq base)
    }

    test("a write on another thread inside the block does not see the request author") {
        val w = worldWithAda()
        TapScriptAuthor.by(("rag-k", "key")) {
            var failure: Throwable = null
            val t = new Thread(() =>
                try { w.versioned(edit(w.tap(base.name)), "updated", "rag-k"); () }
                catch { case e: Throwable => failure = e }
            )
            t.start()
            t.join()
            if (failure != null) throw failure
        }
        assert(pair(w.tap(base.name)) == ("rag-k", "history"), pair(w.tap(base.name)).toString)
    }

    // ================================================================ 9: one unreadable tap

    test("a tap that cannot be read is skipped and the backfill goes on (names listed, each read in its own try)") {
        val taps = mutable.LinkedHashMap("first" -> base.copy(name = "first"), "last" -> base.copy(name = "last"))
        val established = TapLastEditor.Authors(List("rag-k"), established = true)
        val n = TapScriptAuthor.backfillNamesWith(
            names = () => Seq("first", "broken", "last"),
            outcome = _ => established,
            read = name => if (name == "broken") throw new IllegalStateException("unreadable document") else taps.get(name).orNull,
            write = t => { taps(t.name) = t; () }
        )
        assert(n == 2)
        assert(pair(taps("first")) == ("rag-k", "history") && pair(taps("last")) == ("rag-k", "history"), taps.toString)
    }

    test("the live backfill lists tap names and reads each tap inside the per-tap try (source)") {
        val file = Seq(
            java.nio.file.Paths.get("src/main/scala/ai/datris/util/TapScriptAuthor.scala"),
            java.nio.file.Paths.get("datrisserver/src/main/scala/ai/datris/util/TapScriptAuthor.scala")
        ).find(java.nio.file.Files.isRegularFile(_)).getOrElse(fail("TapScriptAuthor.scala not found"))
        val src = new String(java.nio.file.Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8)
        val live = src.substring(src.indexOf("def backfill(): Unit"))
        assert(live.contains("getItemsKeysByKeyName"), "the live pass lists whole taps")
        assert(!live.contains("TapConfigIO.listing()"), "the live pass reads every tap before the per-tap try")
    }

    // keeps the import of TapPrincipal used (a recorded user resolves through authorWith)
    test("a run's lookup resolves a recorded user through authorWith") {
        val ada = User("ada", "h", User.RoleAdmin, null, null, null)
        val l = TapScriptAuthor.Lookup.forRun(_ => fail("the last-editor derivation was read"))
        val r = l.identitiesWith(base.copy(scriptAuthor = "session:ada", scriptAuthorKind = "user"), n => if (n == "ada") Some(ada) else None, _ => None)
        assert(r == List(TapPrincipal.Resolved(APIKeyValidator.resolveFromSession(ada))))
    }
}
