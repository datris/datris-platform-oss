package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.{ScopeDenialFixtures, TapPrincipal}
import ai.datris.model._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.mutable

/** Story: A tap remembers who wrote its script
  * (plans/stories/tap-script-author-field.md), Decision 3 and Acceptance
  * block `TapScriptAuthorBackfillSpec`: after `VersionBackfill.run()` a
  * background pass records, for each tap with no `scriptAuthorKind`, an
  * established v1.65.0 author (`Authors(one, established = true)`) as kind
  * `history` (the raw version author) and `NoEditor` as kind `none`, through
  * `TapConfigIO.updateStored` (no version, `updatedAt` kept), deriving on the
  * tap re-read under the lock. `Unknown` and not-established authors are left
  * unrecorded. A tap whose history read fails is logged and skipped.
  *
  * Seam (does not exist at ddbc7c96):
  * {{{
  * object TapScriptAuthor {
  *   /** One pass over `taps()`: for each unrecorded tap, `outcome(name)` (v1.65.0's
  *     * derivation) decided on the tap `read` under the tap's lock, written with `write`.
  *     * Never throws for one tap's failure. The return value is the implementer's. */
  *   def backfillWith(taps: () => Seq[TapConfig], outcome: String => TapLastEditor.Outcome,
  *                    read: String => TapConfig, write: TapConfig => Unit): Any
  *   def backfill(): Any   // live: TapConfigIO listing, TapLastEditor.live, TapConfigIO.updateStored
  * }
  * }}}
  */
class TapScriptAuthorBackfillSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var savedValues: DatrisEnvironment = _
    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv())
    }
    override def afterEach(): Unit = GlobalStateFixture.installEnv(savedValues)

    private def tap(name: String): TapConfig = TapConfig(
        name = name,
        description = "d",
        scriptPath = "tap-scripts/" + name + "_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "session:ada",
        createdAt = "2026-01-01 00:00:00",
        updatedAt = "2026-11-20 12:00:00",
        version = 7,
        lastRunUsedCallback = true
    )

    private class Store(initial: TapConfig*) {
        val taps: mutable.Map[String, TapConfig] = mutable.LinkedHashMap(initial.map(t => t.name -> t): _*)
        val writes: mutable.Buffer[TapConfig] = mutable.Buffer.empty
        val outcomeReads: mutable.Buffer[String] = mutable.Buffer.empty

        /** What `read` answers instead of the listed tap (a write made after the listing). */
        val freshOverride: mutable.Map[String, TapConfig] = mutable.Map.empty
        def run(outcomes: Map[String, TapLastEditor.Outcome], failing: Set[String] = Set.empty): Unit =
            TapScriptAuthor.backfillWith(
                taps = () => taps.synchronized(taps.values.toList),
                outcome = n => {
                    outcomeReads += n
                    if (failing(n)) throw new IllegalStateException("version store down for " + n)
                    outcomes.getOrElse(n, fail("no outcome for " + n))
                },
                read = n => freshOverride.getOrElse(n, taps.synchronized(taps.get(n).orNull)),
                write = t => { writes += t; taps.synchronized(taps(t.name) = t); () }
            )
        def pair(n: String): (String, String) = (taps(n).scriptAuthor, taps(n).scriptAuthorKind)
    }

    private val established = TapLastEditor.Authors(List("shared"), established = true)

    // ---------------------------------------------------------------- identities (v1.65.0's bare-name rule)

    private val sharedUser = User("shared", "h", User.RoleEditor, null, null, null)
    private val sharedKey = ScopeDenialFixtures.key("shared", "tap:read", "tap:update", "pipeline:read")
    private def findUser(n: String): Option[User] = if (n == "shared") Some(sharedUser) else None
    private def keyByLabel(l: String): Option[ResolvedKey] = if (l == "shared") Some(sharedKey) else None

    /** A version store that fails any read: the recorded pair must answer alone. */
    private val noHistory = new TapScriptAuthor.Lookup(new TapLastEditor.Lookup(new TapLastEditor.Store {
        def head(tapName: String): Option[TapLastEditor.Head] = throw new IllegalStateException("version history read for a recorded tap")
        def newest(tapName: String, limit: Int): List[TapLastEditor.Snapshot] = throw new IllegalStateException("version history read")
    }))

    // ================================================================ Acceptance

    test("an established history author is recorded as history and resolves by the one editor rule (user and key of that name)") {
        val s = new Store(tap("a"))
        s.run(Map("a" -> established))
        assert(s.pair("a") == ("shared", "history"), s.pair("a").toString)
        // Re-pinned by plans/stories/tap-run-warned-rules-enforced.md (E6 b enforced for kind history):
        // v1.65.0 read a bare name as the stored user of that name only; a name that is both a user and a
        // live key now stands for both.
        val both = TapPrincipal.editorWith("shared", findUser, keyByLabel)
        assert(both == List(TapPrincipal.Resolved(ai.datris.util.APIKeyValidator.resolveFromSession(sharedUser)), TapPrincipal.Resolved(sharedKey)))
        assert(noHistory.identitiesWith(s.taps("a"), findUser, keyByLabel) == both)
    }

    test("a tap with no person or key author is recorded none") {
        val s = new Store(tap("seeded"), tap("platform-created"))
        s.run(Map("seeded" -> TapLastEditor.NoEditor(unrecorded = true), "platform-created" -> TapLastEditor.NoEditor(unrecorded = false)))
        assert(s.taps("seeded").scriptAuthorKind == "none" && s.taps("platform-created").scriptAuthorKind == "none", s.taps.values.toString)
        assert(noHistory.identitiesWith(s.taps("seeded"), findUser, keyByLabel) == Nil)
    }

    test("an unknown or not-established author is left unrecorded and resolves as on v1.65.0") {
        val s = new Store(tap("unknown"), tap("several"))
        s.run(Map("unknown" -> TapLastEditor.Unknown, "several" -> TapLastEditor.Authors(List("shared", "rag-k"), established = false)))
        assert(s.writes.isEmpty, "written: " + s.writes)
        assert(s.pair("unknown") == ((null, null)) && s.pair("several") == ((null, null)))
        // still derived through the v1.65.0 lookup
        val w = new TapScriptAuthorWorld
        val t = w.put(tap("several"))
        w.versions += EntityVersion(
            EntityVersionIO.docKey("several", 30),
            "several",
            30,
            new com.google.gson.Gson().toJson(t),
            t.scriptPath,
            "updated",
            "2026-11-01 10:00:00",
            "rag-k"
        )
        assert(w.lookup.outcome(s.taps("several")) == w.fallback.outcome("several"))
        assert(w.versionReads > 0, "an unrecorded tap is derived from its history")
    }

    test("the backfill writes no version and keeps updatedAt") {
        val s = new Store(tap("a"))
        s.run(Map("a" -> established))
        assert(s.writes.size == 1)
        val written = s.writes.head
        assert(written.copy(scriptAuthor = null, scriptAuthorKind = null) == tap("a"), "only the pair changed: " + written)
        assert(written.version == 7 && written.updatedAt == "2026-11-20 12:00:00")
        // the pass writes through updateStored (no version table) only
        val src = source("src/main/scala/ai/datris/util/TapScriptAuthor.scala")
        val pass = src.substring(math.max(0, src.indexOf("def backfill")))
        assert(!pass.contains("writeVersioned"), "the backfill mints versions")
    }

    test("a second pass writes nothing") {
        val s = new Store(tap("a"), tap("b"), tap("recorded").copy(scriptAuthor = "rag-k", scriptAuthorKind = "key"))
        val outcomes = Map("a" -> established, "b" -> TapLastEditor.NoEditor(unrecorded = false), "recorded" -> TapLastEditor.Unknown)
        s.run(outcomes)
        assert(s.writes.size == 2, s.writes.toString)
        assert(s.pair("recorded") == ("rag-k", "key"), "a recorded tap is never touched")
        assert(!s.outcomeReads.contains("recorded"), "a recorded tap's history was read")
        s.writes.clear()
        s.outcomeReads.clear()
        s.run(outcomes)
        assert(s.writes.isEmpty, "the second pass wrote: " + s.writes)
        assert(s.outcomeReads.isEmpty, "the second pass read history: " + s.outcomeReads)
    }

    test("a tap whose history read fails is skipped and the pass goes on") {
        val s = new Store(tap("first"), tap("flaky"), tap("last"))
        s.run(Map("first" -> established, "last" -> TapLastEditor.NoEditor(unrecorded = false)), failing = Set("flaky"))
        assert(s.pair("first") == ("shared", "history"))
        assert(s.pair("flaky") == ((null, null)), "the failing tap is left unrecorded")
        assert(s.taps("last").scriptAuthorKind == "none", "the pass stopped at the failing tap")
    }

    test("a tap recorded by a code change after the listing is decided on the fresh tap and not overwritten") {
        val s = new Store(tap("a"))
        s.freshOverride("a") = tap("a").copy(scriptAuthor = "session:ed", scriptAuthorKind = "user", version = 8)
        s.run(Map("a" -> established))
        assert(s.writes.isEmpty, "the backfill overwrote an author recorded meanwhile: " + s.writes)
    }

    test("wiring: startup runs the backfill (source)") {
        assert(source("src/main/scala/ai/datris/StartupRunner.scala").contains("TapScriptAuthor.backfill("))
    }

    private def source(rel: String): String = {
        val file = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel))
            .find(java.nio.file.Files.isRegularFile(_)).getOrElse(fail(rel + " not found"))
        new String(java.nio.file.Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8)
    }
}
