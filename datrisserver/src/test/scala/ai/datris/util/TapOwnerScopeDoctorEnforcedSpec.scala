package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.auth.TapPrincipal.{Full, Resolution, Resolved, Unresolved}
import ai.datris.model._
import ai.datris.util.DoctorService._
import ai.datris.util.InMemoryUserDb.grants
import ai.datris.util.TapOwnerScopeScan._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

/** Story: A tap run reads and feeds only what the people behind the tap may
  * read and feed (enforcement), plans/stories/tap-runs-hold-owner-scope-enforced.md,
  * Step 4 and Acceptance bullet 11 (`DoctorServiceSpec`; kept in its own file
  * so the report-only cases the implementer flips in DoctorServiceSpec stay
  * readable), plus every "report change" the ruling of 2026-12-01 names:
  *
  *  - `tap.owner_scope` is `error` for taps now refused: a limited owner that
  *    may not load into the target (feed refused on every push run, E9 b), an
  *    owner that no longer exists (E10), callback reads held to the owner's
  *    and last editor's access (E1 a);
  *  - `warn` for what it cannot check or what is not enforced yet: taps it
  *    could not check, a load-checked owner that is not limited (E9: listed
  *    one release before it is refused), callback reads while API keys are
  *    off (E3 a: "not applied while API keys are off"), and capability
  *    narrowing under `CAPABILITY_ENFORCEMENT=log-only` (E2 a; in
  *    TapOwnerScopeDoctorLogOnlySpec);
  *  - E10 wording: a disabled or unscheduled tap whose owner no longer exists
  *    "will not feed when run"; a targetless one: "callback reads stay in its
  *    own catalog";
  *  - E6 (d): a new group for a last editor that no longer exists;
  *  - the refused groups no longer say a later or the next release.
  *
  * Uses only seams that exist at 24ce3e09 (scan results go through the real
  * scan where the case is about what the scan lists).
  */
class TapOwnerScopeDoctorEnforcedSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var saved: DatrisEnvironment = _
    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv()) // API keys on
    }
    override def afterEach(): Unit = GlobalStateFixture.installEnv(saved)

    private val doctorSpec = new DoctorServiceSpec
    private val slots = Slots("oss/ai-primary", "oss/codegen", "oss/embedding")
    private val KeysOn: Map[String, Boolean] = Map("USE_USER_AUTH" -> true, "USE_API_KEYS" -> true, "USE_AUDIT_LOG" -> true, "USE_AGENT_POLICY" -> true)

    private def probes(r: => TapOwnerScopeScan.Result, controls: Map[String, Boolean]): Probes =
        new doctorSpec.FakeProbes(governance = controls) {
            override def tapOwnerScopeScan(): TapOwnerScopeScan.Result = r
        }

    private def row(r: => TapOwnerScopeScan.Result, controls: Map[String, Boolean] = KeysOn): CheckResult = {
        val all = DoctorService.checks(probes(r, controls), slots, "1.65.0", Map.empty)
        DoctorService.runOne(all.find(_.id == "tap.owner_scope").getOrElse(fail("no tap.owner_scope check in " + all.map(_.id))))
    }

    private def f(group: String, tap: String, pipeline: String, owner: String, reason: String = null) = Finding(group, tap, pipeline, owner, reason)

    private val feed = f(FeedOutsideOwner, "rita-finance", "finance-ledger", "session:rita")
    private val orphan = f(OwnerUnresolved, "orphan", "sales-orders", "gone-agent")
    private val reads = f(ReadsNarrowed, "rag-reads", "rag-docs", "rag-builder", "its owner cannot query data, cannot read metadata")

    private def isError(r: CheckResult) = r.status == "error" && r.severity == "error"

    // ================================================================ severity

    test("tap.owner_scope is an error for a tap whose owner may not load into its target, naming it") {
        val r = row(Result(List(feed), Nil))
        assert(isError(r), r.toString)
        assert(r.detail.contains("rita-finance -> finance-ledger (session:rita)"), r.detail)
    }

    test("tap.owner_scope is an error for a tap whose owner no longer exists") {
        val r = row(Result(List(orphan), Nil))
        assert(isError(r), r.toString)
        assert(r.detail.contains("orphan"), r.detail)
    }

    test("tap.owner_scope is an error for a tap whose callback reads are now held to its owner's access (API keys on, enforce mode)") {
        val r = row(Result(List(reads), Nil))
        assert(isError(r), r.toString)
        assert(r.detail.contains("rag-reads") && r.detail.contains("cannot query data"), r.detail)
    }

    test("tap.owner_scope stays an error when refused taps are listed alongside taps it could not check, and names both") {
        val r = row(Result(List(feed), List("t-flaky")))
        assert(isError(r), r.toString)
        assert(r.detail.contains("t-flaky") && r.detail.contains("could not"), r.detail)
    }

    test("tap.owner_scope warns only for what it cannot check: some taps unreadable, or the scan failing") {
        val partial = row(Result(Nil, List("t-flaky")))
        assert(partial.status == "warn" && partial.detail.contains("could not"), partial.toString)
        val thrown = row(throw new RuntimeException("mongo down"))
        assert(thrown.status == "warn" && thrown.detail.contains("could not"), thrown.toString)
    }

    test("pin: tap.owner_scope is ok with nothing to report, and startup-safe") {
        assert(row(Result(Nil, Nil)).status == "ok")
        val all = DoctorService.checks(probes(Result.empty, KeysOn), slots, "1.65.0", Map.empty)
        assert(all.find(_.id == "tap.owner_scope").exists(_.startupSafe))
    }

    // ================================================================ wording of the refused groups

    test("the refused groups no longer say the next or a later release, nor that nothing changes, in the named or counts-only detail") {
        for (finding <- Seq(feed, orphan, reads)) {
            val r = row(Result(List(finding), Nil))
            for (stale <- Seq("next release", "a later release", "nothing changes in this release", "will stop", "will read or feed less"))
                assert(!r.detail.contains(stale) && !r.namelessDetail.contains(stale), finding.group + ": '" + stale + "' in " + r.detail)
            val text = TapOwnerScopeCheck.Groups.toMap.apply(finding.group)
            assert(!text.contains("next release") && !text.contains("scheduled runs will"), finding.group + ": " + text)
        }
    }

    test("pin: the fix names the change-owner action and never tells the operator to delete and recreate the tap") {
        val r = row(Result(List(feed, orphan, reads), Nil))
        assert(r.remediation.contains("POST /api/v1/tap/owner"), r.remediation)
        assert(!r.remediation.toLowerCase.contains("recreate"), r.remediation)
    }

    // ================================================================ E3: API keys off

    private val KeysOff = KeysOn + ("USE_API_KEYS" -> false)

    test("E3: with API keys off, callback reads are not applied: the reads group is not an error and says it is not applied while keys are off") {
        val r = row(Result(List(reads), Nil), KeysOff)
        assert(!isError(r), r.toString)
        assert(!r.detail.contains("rag-reads") || r.detail.contains("not applied while API keys are off"), r.detail)
    }

    test("E3: with API keys off, the feed and owner rules still apply (error), and the row says so") {
        val r = row(Result(List(feed, orphan, reads), Nil), KeysOff)
        assert(isError(r), r.toString)
        assert(r.detail.contains("rita-finance") && r.detail.contains("orphan"), r.detail)
    }

    // ================================================================ E10 wording, from the scan

    private val rita: ResolvedKey = APIKeyValidator.resolveFromSession(
        User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))
    )
    private val ragBuilder: ResolvedKey = ScopeDenialFixtures.key(
        "rag-builder",
        "pipeline:create",
        "pipeline:read",
        "pipeline:run:owner=self",
        "tap:create",
        "tap:read",
        "tap:run:owner=self",
        "search:vector",
        "job:read"
    )
    private val owners: String => Resolution = {
        case "session:rita" => Resolved(rita)
        case "rag-builder" => Resolved(ragBuilder)
        case "gone-agent" => Unresolved
        case _ => Full
    }
    private val pipelines: Map[String, PipelineConfig] = Seq(
        PipelineConfig(name = "finance-ledger", catalog = "Finance", createdByKeyLabel = "session:ada"),
        PipelineConfig(name = "sales-orders", catalog = "Sales", createdByKeyLabel = "session:ada"),
        PipelineConfig(name = "rag-docs", catalog = "Docs", createdByKeyLabel = "rag-builder")
    ).map(p => p.name -> p).toMap

    private def tap(name: String, owner: String, target: String, enabled: Boolean = true, cron: String = "0 0 * * * ?", used: Boolean = false) =
        TapConfig(
            name = name,
            description = "d",
            targetPipeline = target,
            catalog = "Sales",
            createdByKeyLabel = owner,
            enabled = enabled,
            cronExpression = cron,
            lastRunUsedCallback = used
        )

    private def scanned(taps: TapConfig*): Result = TapOwnerScopeScan.scan(taps.toList, n => pipelines.get(n).orNull, owners, _ => null)

    test("E10: a disabled or unscheduled tap whose owner no longer exists is listed, worded 'will not feed when run'") {
        for (
            t <-
                Seq(tap("orphan-disabled", "gone-agent", "sales-orders", enabled = false), tap("orphan-unscheduled", "gone-agent", "sales-orders", cron = null))
        ) {
            val r = row(scanned(t))
            assert(r.detail.contains(t.name), r.detail)
            assert(r.detail.contains("will not feed when run"), t.name + ": " + r.detail)
            assert(isError(r), r.toString)
        }
    }

    test("E10: a tap with no target whose owner no longer exists is listed, worded 'callback reads stay in its own catalog'") {
        val r = row(scanned(tap("orphan-fetch-only", "gone-agent", null)))
        assert(r.detail.contains("orphan-fetch-only") && r.detail.contains("callback reads stay in its own catalog"), r.detail)
    }

    // ================================================================ E9: the scan widened for a load-checked owner that is not limited

    // Re-pinned by plans/stories/tap-run-warned-rules-enforced.md (E9 enforced); was: "... is listed,
    // as a warning (not refused yet)".
    test("E9: a tap whose load-checked owner is not limited (rag-builder shape) and may not load into its target is listed, as an error") {
        val res = scanned(tap("rag-into-finance", "rag-builder", "finance-ledger"))
        val mine = res.findings.filter(_.tap == "rag-into-finance")
        assert(mine.exists(_.group == FeedOutsideLoadChecked), "listed in its own group: " + res)
        assert(!mine.exists(_.group == FeedOutsideOwner), "not in the limited owner's feed group: " + mine)
        val r = row(res)
        assert(isError(r) && r.detail.contains("rag-into-finance"), r.toString)
    }

    test("pin (E9): the same owner feeding a pipeline it created is not listed") {
        assert(scanned(tap("rag-own", "rag-builder", "rag-docs")).findings.isEmpty)
    }

    // ================================================================ E6 (d), E6 (b), E7 through the live scan wiring

    private class Stores(tapList: List[TapConfig], userList: List[User], keyList: List[ResolvedKey], authors: Map[String, String])
        extends TapOwnerScopeScan.Stores {
        def taps(): List[TapConfig] = tapList
        def users(): List[User] = userList
        def keys(): APIKeyValidator.KeyDirectory = new APIKeyValidator.KeyDirectory {
            def byLabel(label: String): Option[ResolvedKey] = keyList.find(_.label == label)
            def all(): List[ResolvedKey] = keyList
        }
        def readPipeline(name: String): PipelineConfig = pipelines.get(name).orNull
        def latestAuthor(tapName: String): Option[String] = authors.get(tapName)
    }

    private val ada = User("ada", "h", User.RoleAdmin, null, null, null)

    test("E6 (d): a tap whose last editor no longer exists is listed under its own group, even on an install where nothing else narrows") {
        val t = tap("edited-by-gone", "session:ada", "sales-orders", used = true)
        val res = TapOwnerScopeScan.scanWith(new Stores(List(t), List(ada), Nil, Map(t.name -> "gone-agent")))
        val mine = res.findings.filter(_.tap == t.name)
        assert(mine.size == 1, res.toString)
        val text = TapOwnerScopeCheck.Groups.toMap.getOrElse(mine.head.group, fail("group " + mine.head.group + " has no doctor text"))
        assert(mine.head.group != ReadsNarrowed && text.contains("last script editor") && text.contains("no longer exist"), mine.head.group + ": " + text)
        assert(row(res).detail.contains(t.name))
    }

    // Re-pinned by plans/stories/tap-run-warned-rules-enforced.md (E6 b enforced); was: "... is
    // listed, as a warning for the next release (both must allow each read)".
    test(
        "E6 (b): a last editor whose bare name is both an unrestricted user and a key lacking a query is listed, as an error (both must allow each read)"
    ) {
        val shared = User("shared", "h", User.RoleEditor, null, null, null)
        val sharedKey = ScopeDenialFixtures.key("shared", "pipeline:read", "tap:read", "tap:update")
        val t = tap("edited-by-shared", "session:ada", "sales-orders", used = true)
        val res = TapOwnerScopeScan.scanWith(new Stores(List(t), List(ada, shared), List(sharedKey), Map(t.name -> "shared")))
        // The tap is listed in its own group (now refused), not under the reads group.
        val mine = res.findings.filter(f => f.tap == t.name && f.group == EditorSharedName)
        assert(mine.size == 1 && mine.head.reason.contains("cannot query data"), res.toString)
        assert(!res.findings.exists(f => f.tap == t.name && f.group == ReadsNarrowed), res.toString)
        val r = row(res)
        assert(isError(r) && !r.detail.contains("next release"), r.toString)
    }

    // Re-pinned by plans/stories/tap-run-warned-rules-enforced.md (E7 enforced); was: "... is listed,
    // as a warning for the next release".
    test("E7 (b): with API keys on, a tap owned by 'anonymous' while a key of that name lacks a query is listed, as an error") {
        val anonKey = ScopeDenialFixtures.key("anonymous", "pipeline:read", "tap:read", "tap:create")
        val t = tap("anon-owned", "anonymous", "sales-orders", used = true)
        val res = TapOwnerScopeScan.scanWith(new Stores(List(t), List(ada), List(anonKey), Map.empty))
        // The tap is listed in its own group (now refused), not under the reads group.
        assert(res.findings.exists(f => f.tap == t.name && f.group == ReservedLabelKey), res.toString)
        assert(!res.findings.exists(f => f.tap == t.name && f.group == ReadsNarrowed), res.toString)
        val r = row(res)
        assert(isError(r) && !r.detail.contains("next release"), r.toString)
    }

    test("pin (E7): with API keys off, a tap owned by 'anonymous' is not listed") {
        GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv().copy(useApiKeys = false))
        val anonKey = ScopeDenialFixtures.key("anonymous", "pipeline:read", "tap:read", "tap:create")
        val t = tap("anon-owned", "anonymous", "sales-orders", used = true)
        assert(TapOwnerScopeScan.scanWith(new Stores(List(t), List(ada), List(anonKey), Map.empty)).findings.isEmpty)
    }

    // ================================================================ whole-branch review A1: the remedy is true

    test(
        "A1: the fix names a remedy for each identity: change the owner for the owner, change the script for the last script editor, and an unchanged save does not count"
    ) {
        val both = f(ReadsNarrowed, "rag-reads", "rag-docs", "session:ada", "its owner cannot query data; its last script editor 'rag-k' cannot query data")
        val r = row(Result(List(both), Nil))
        assert(isError(r), r.toString)
        assert(r.detail.contains("its last script editor 'rag-k'"), r.detail)
        assert(r.remediation.contains("last script editor"), r.remediation)
        assert(
            r.remediation.contains("does not lift") || r.remediation.contains("does not change"),
            "says an owner change does not lift the editor's hold: " + r.remediation
        )
        assert(r.remediation.contains("POST /api/v1/tap/script"), r.remediation)
        assert(r.remediation.contains("unchanged does not"), r.remediation)
        assert(!r.remediation.contains("saves the tap again"), "a save is not a remedy: " + r.remediation)
    }

    // ================================================================ round 3: the script's author is no longer in the history

    test("round 3: a tap whose script's last author was pruned from its history is listed as a warning with the take-over remedy") {
        val t = tap("pruned-author", "session:ada", "sales-orders", used = true)
        val stores = new Stores(List(t), List(ada), Nil, Map.empty) {
            override def scriptAuthorOutcome(tapName: String): TapLastEditor.Outcome = TapLastEditor.Unknown
        }
        val res = TapOwnerScopeScan.scanWith(stores)
        assert(res.findings.map(f => (f.tap, f.group)) == List(("pruned-author", ScriptAuthorUnknown)), res.toString)
        val text = TapOwnerScopeCheck.Groups.toMap.getOrElse(ScriptAuthorUnknown, fail("no doctor text"))
        // reworded in round 4 (finding 1): what is true, not "pruned"
        assert(text.contains("no version naming a person or key"), text)
        val r = row(res)
        assert(r.status == "warn" && r.detail.contains("pruned-author"), r.toString)
        assert(r.remediation.contains("takeOverScript") || r.remediation.contains("Take over the script"), r.remediation)
    }

    // ================================================================ round 4, finding 1: keys off reads no history and warns of nothing

    test("round 4: with API keys off, an 'unknown' script author gives no finding, an ok row, and no version-history read") {
        GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv().copy(useApiKeys = false))
        val t = tap("keys-off-busy", "session:ada", "sales-orders", used = true)
        var historyReads = 0
        val stores = new Stores(List(t), List(ada), Nil, Map.empty) {
            override def latestAuthor(tapName: String): Option[String] = { historyReads += 1; None }
            override def lastScriptAuthors(tapName: String): List[String] = { historyReads += 1; Nil }
            override def scriptAuthorOutcome(tapName: String): TapLastEditor.Outcome = { historyReads += 1; TapLastEditor.Unknown }
        }
        val res = TapOwnerScopeScan.scanWith(stores)
        assert(res.findings.isEmpty && res.unreadable.isEmpty, res.toString)
        assert(historyReads == 0, "version history read with API keys off: " + historyReads)
        assert(row(res, Map("USE_USER_AUTH" -> false, "USE_API_KEYS" -> false)).status == "ok")
    }

    test("round 4: the 'unknown author' group says what is true: no person or key version in the kept history, and the API-key take-over") {
        val text = TapOwnerScopeCheck.Groups.toMap.apply(ScriptAuthorUnknown)
        assert(text.contains("no version naming a person or key is in the tap's kept history"), text)
        assert(text.contains("the platform's own identity"), text)
        assert(text.contains("API key"), text)
        assert(!text.contains("was pruned"), text)
    }

    // ================================================================ plans/stories/tap-script-author-field.md

    // Story: A tap remembers who wrote its script. The scan answers a tap
    // carrying a recorded author (`scriptAuthor` + `scriptAuthorKind`) from
    // the tap (TapScriptAuthor / TapPrincipal.authorWith), never from the
    // Stores' history reads (`latestAuthor`, `lastScriptAuthors`,
    // `scriptAuthorOutcome`, kept as the fallback for unrecorded taps).
    // Decision 4: `scriptAuthorUnknown` is narrowed to unrecorded taps.

    /** Stores whose every history read is counted and answers `Unknown`. */
    private class CountingStores(tapList: List[TapConfig], userList: List[User], keyList: List[ResolvedKey])
        extends Stores(tapList, userList, keyList, Map.empty) {
        var historyReads = 0
        override def latestAuthor(tapName: String): Option[String] = { historyReads += 1; None }
        override def lastScriptAuthors(tapName: String): List[String] = { historyReads += 1; Nil }
        override def scriptAuthorOutcome(tapName: String): TapLastEditor.Outcome = { historyReads += 1; TapLastEditor.Unknown }
    }

    private def recorded(name: String, author: String, kind: String): TapConfig =
        tap(name, "session:ada", "sales-orders", used = true).copy(scriptAuthor = author, scriptAuthorKind = kind)

    test("a recorded tap is never listed as scriptAuthorUnknown") {
        val taps = List(
            recorded("rec-user", "session:ada", "user"),
            recorded("rec-key", "mcp-agent", "key"),
            recorded("rec-history", "ada", "history"),
            recorded("rec-none", null, "none")
        )
        val stores = new CountingStores(taps, List(ada), List(ScopeDenialFixtures.key("mcp-agent", "*:*")))
        val res = TapOwnerScopeScan.scanWith(stores)
        assert(!res.findings.exists(_.group == ScriptAuthorUnknown), res.toString)
        assert(stores.historyReads == 0, "version history read for recorded taps: " + stores.historyReads)
        // pin (passes today and after): an unrecorded tap deriving Unknown is still listed
        val unrecorded = new CountingStores(List(tap("unrec", "session:ada", "sales-orders", used = true)), List(ada), Nil)
        assert(TapOwnerScopeScan.scanWith(unrecorded).findings.map(f => (f.tap, f.group)) == List(("unrec", ScriptAuthorUnknown)))
    }

    test("a recorded key author that narrows reads is reported under readsNarrowed, with no version read") {
        val ragK = ScopeDenialFixtures.key("rag-k", "pipeline:read", "tap:read", "tap:update", "search:vector")
        val stores = new CountingStores(List(recorded("rec-rag", "rag-k", "key")), List(ada), List(ragK))
        val res = TapOwnerScopeScan.scanWith(stores)
        val mine = res.findings.filter(f => f.tap == "rec-rag" && f.group == ReadsNarrowed)
        assert(mine.size == 1 && String.valueOf(mine.head.reason).contains("rag-k"), res.toString)
        assert(stores.historyReads == 0, stores.historyReads.toString)
    }

    test("a recorded key whose label is also a username is read as the key (a user of that name does not stand in)") {
        val shared = User("shared", "h", User.RoleEditor, null, null, null)
        val sharedKey = ScopeDenialFixtures.key("shared", "pipeline:read", "tap:read", "tap:update")
        val stores = new CountingStores(List(recorded("rec-shared", "shared", "key")), List(ada, shared), List(sharedKey))
        val res = TapOwnerScopeScan.scanWith(stores)
        assert(res.findings.exists(f => f.tap == "rec-shared" && f.group == ReadsNarrowed), res.toString)
        assert(!res.findings.exists(f => f.tap == "rec-shared" && f.group == EditorSharedName), "kind key is not ambiguous: " + res)
    }

    test("API keys off: no version rows are read") {
        GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv().copy(useApiKeys = false))
        val taps = List(recorded("off-rec", "mcp-agent", "key"), tap("off-unrec", "session:ada", "sales-orders", used = true))
        val stores = new CountingStores(taps, List(ada), Nil)
        val res = TapOwnerScopeScan.scanWith(stores)
        assert(stores.historyReads == 0, stores.historyReads.toString)
        assert(!res.findings.exists(_.group == ScriptAuthorUnknown), res.toString)
    }

    test("Decision 4: the scriptAuthorUnknown text covers taps changed before the upgrade and names the take-over; no kept-version cap as a cause") {
        val text = TapOwnerScopeCheck.Groups.toMap.apply(ScriptAuthorUnknown)
        assert(text.contains("take the script over to record one author"), text)
        assert(!text.contains("kept-version cap"), text)
    }

    // ================================================================ plans/stories/tap-run-warned-rules-enforced.md

    // Story: the four tap-run rules `datris doctor` warned about in v1.65.0 are
    // enforced. The groups `feedOutsideLoadChecked` (E9), `editorUnresolved`
    // (E6 d), `editorSharedName` (E6 b) and `reservedLabelKey` (E7) join
    // `TapOwnerScopeCheck.Refused`: each alone makes the row an error (API
    // keys on, enforce mode), with no "next release" wording in the named or
    // counts-only detail; `fix` carries each remedy; `scriptAuthorUnknown`
    // stays a warning. D1 (a): the `system` / `agent` last-editor half of E7
    // is removed from the row. D2 (a): the scan no longer skips taps already
    // listed under readsNarrowed / ownerUnresolved, so the row lists every
    // reason. The scan sets `byLimits` on the shared-name and anonymous-key
    // findings. Flipping here (v1.65.0 pins the implementer re-pins): "E9: ...
    // as a warning (not refused yet)", "E6 (b): ... as a warning for the next
    // release", "E7 (b): ... as a warning for the next release".

    private val e9 = f(FeedOutsideLoadChecked, "rag-into-finance", "finance-ledger", "rag-builder")
    private val goneEditor = f(EditorUnresolved, "edited-by-gone", "sales-orders", "session:ada", "its last script editor 'gone-agent' no longer exists")
    private val sharedName = f(
        EditorSharedName,
        "edited-by-shared",
        "sales-orders",
        "session:ada",
        "its last script editor 'shared' is both a user and an API key, and the key cannot query data"
    )
    private val anonKeyOwner =
        f(ReservedLabelKey, "anon-owned", "sales-orders", "anonymous", "its owner 'anonymous' is also an API key label; that key cannot query data")
    private val warnedFour = Seq(e9, goneEditor, sharedName, anonKeyOwner)

    private val Stale = Seq("next release", "they run as before", "in this release", "still feed it")

    for (finding <- warnedFour) {
        test("warned rules enforced: " + finding.group + " alone makes tap.owner_scope an error, naming the tap") {
            val r = row(Result(List(finding), Nil))
            assert(isError(r), r.toString)
            assert(r.detail.contains(finding.tap), r.detail)
            assert(!r.namelessDetail.contains(finding.tap), r.namelessDetail)
        }

        test("warned rules enforced: " + finding.group + " says no 'next release' in the named or counts-only detail, nor in its group words") {
            val r = row(Result(List(finding), Nil))
            for (stale <- Stale) {
                assert(!r.detail.contains(stale), finding.group + ": '" + stale + "' in " + r.detail)
                assert(!r.namelessDetail.contains(stale), finding.group + ": '" + stale + "' in " + r.namelessDetail)
            }
            val text = TapOwnerScopeCheck.Groups.toMap.getOrElse(finding.group, fail("no doctor text for " + finding.group))
            for (stale <- Stale) assert(!text.contains(stale), finding.group + ": '" + stale + "' in " + text)
        }
    }

    // Owner ruling 2026-12-07; was (detail words): "their callback reads stay in the tap's own catalog".
    test(
        "editorUnresolved: the detail and fix say the tap is still scheduled but its script reads no pipelines or taps until taken over, never 'own catalog'"
    ) {
        val r = row(Result(List(goneEditor), Nil))
        assert(isError(r), r.toString)
        val text = TapOwnerScopeCheck.Groups.toMap.apply(EditorUnresolved)
        for (s <- Seq(text, r.detail, r.namelessDetail)) {
            assert(s.contains("still scheduled") && s.contains("read no pipelines or taps"), s)
            assert(!s.contains("own catalog"), s)
        }
        assert(r.remediation.contains("reads no pipelines or taps") && r.remediation.contains("takeOverScript"), r.remediation)
        assert(!r.remediation.contains("reads stay in the tap's own catalog"), r.remediation)
    }

    test("warned rules enforced: the four groups are in TapOwnerScopeCheck.Refused and nothing is left as next-release") {
        for (g <- Seq(FeedOutsideLoadChecked, EditorUnresolved, EditorSharedName, ReservedLabelKey))
            assert(TapOwnerScopeCheck.Refused.contains(g), g)
        assert(!TapOwnerScopeCheck.Refused.contains(ScriptAuthorUnknown), "scriptAuthorUnknown stays a warning")
    }

    test("warned rules enforced: with API keys off the E9 feed rule still applies (error), as the v1.65.0 feed rule does") {
        val r = row(Result(List(e9), Nil), KeysOff)
        assert(isError(r), r.toString)
    }

    test("pin (passes today and after): with API keys off a gone or shared-name last editor is not an error (nothing is read-narrowed)") {
        for (finding <- Seq(goneEditor, sharedName)) {
            val r = row(Result(List(finding), Nil), KeysOff)
            assert(!isError(r), finding.group + ": " + r)
        }
    }

    test("warned rules enforced: the fix carries each remedy") {
        val r = row(Result(warnedFour.toList, Nil))
        val fix = r.remediation
        // E9 and E7: an administrator changes the owner
        assert(fix.contains("POST /api/v1/tap/owner"), fix)
        // E6 (d) and (b): a current user or key that holds the reads takes the script over
        assert(fix.contains("takeOverScript: true") && fix.contains("Take over the script"), fix)
        // E6 (b): or revoke the key of that name
        assert(fix.contains("revoke the key"), "the shared-name remedy (revoke the key of that name) is missing: " + fix)
        // lock-out: with sign-in off and keys on, the UI cannot lift the hold; the API with a key that holds the reads can
        assert(fix.contains("with an API key that holds the reads"), fix)
        for (stale <- Stale) assert(!fix.contains(stale), "'" + stale + "' in " + fix)
    }

    test("pin (passes today and after): scriptAuthorUnknown alone is still a warning") {
        val unknown = f(ScriptAuthorUnknown, "pruned-author", "sales-orders", "session:ada", "no version naming a person or key is in its kept or read history")
        val r = row(Result(List(unknown), Nil))
        assert(r.status == "warn", r.toString)
    }

    test("D1 (a): the reservedLabelKey group words name only the owner 'anonymous', not a 'system' or 'agent' last editor") {
        val text = TapOwnerScopeCheck.Groups.toMap.apply(ReservedLabelKey)
        assert(text.contains("anonymous"), text)
        assert(!text.contains("'system'") && !text.contains("'agent'"), text)
    }

    // ---------------------------------------------------------------- the scan

    private val shared = User("shared", "h", User.RoleEditor, null, null, null)

    test("byLimits: a shared-name finding whose key is limited to a catalog is by limits; one whose key only lacks a query is not") {
        val limitedKey = ScopeDenialFixtures.key("shared", "pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "tap:update:catalog=Sales", "query:*")
        val lacksQuery = ScopeDenialFixtures.key("shared", "pipeline:read", "tap:read", "tap:update")
        val t = tap("warned-shared", "session:ada", "sales-orders", used = true)
        def finding(k: ResolvedKey): Finding = {
            val res = TapOwnerScopeScan.scanWith(new Stores(List(t), List(ada, shared), List(k), Map(t.name -> "shared")))
            res.findings.find(x => x.tap == t.name && x.group == EditorSharedName).getOrElse(fail("not listed: " + res))
        }
        assert(finding(limitedKey).byLimits, "a catalog-limited key narrows by limits")
        assert(!finding(lacksQuery).byLimits, "a key that only lacks a capability does not")
    }

    test("byLimits: an anonymous-key finding whose key is limited to a catalog is by limits; one whose key only lacks a query is not") {
        val limitedKey = ScopeDenialFixtures.key("anonymous", "pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "tap:create:catalog=Sales", "query:*")
        val lacksQuery = ScopeDenialFixtures.key("anonymous", "pipeline:read", "tap:read", "tap:create")
        val t = tap("warned-anon", "anonymous", null, used = true)
        def finding(k: ResolvedKey): Finding = {
            val res = TapOwnerScopeScan.scanWith(new Stores(List(t), List(ada), List(k), Map.empty))
            res.findings.find(x => x.tap == t.name && x.group == ReservedLabelKey).getOrElse(fail("not listed: " + res))
        }
        assert(finding(limitedKey).byLimits, "a catalog-limited key narrows by limits")
        assert(!finding(lacksQuery).byLimits, "a key that only lacks a capability does not")
    }

    test("D2 (a): a tap already listed under readsNarrowed whose last editor no longer exists is also listed under editorUnresolved") {
        val ragK = ScopeDenialFixtures.key("rag-k", "pipeline:read", "tap:read", "tap:create", "search:vector")
        val t = tap("warned-d2-gone", "rag-k", null, used = true)
        val res = TapOwnerScopeScan.scanWith(new Stores(List(t), List(ada), List(ragK), Map(t.name -> "gone-agent")))
        val groups = res.findings.filter(_.tap == t.name).map(_.group).toSet
        assert(groups.contains(ReadsNarrowed), "the owner narrows: " + res)
        assert(groups.contains(EditorUnresolved), "the skip hides the gone last editor: " + res)
        assert(row(res).detail.contains("gone-agent"), row(res).detail)
    }

    test("D2 (a): a tap already listed under readsNarrowed whose owner 'anonymous' is a key that may not load is also listed under reservedLabelKey") {
        val ragK = ScopeDenialFixtures.key("rag-k", "pipeline:read", "tap:read", "tap:update", "search:vector")
        val anonKey = ScopeDenialFixtures.key("anonymous", "pipeline:read:catalog=Sales", "pipeline:run:catalog=Sales", "tap:read:catalog=Sales", "query:*")
        val t = tap("warned-d2-anon", "anonymous", "finance-ledger", used = true)
        val res = TapOwnerScopeScan.scanWith(new Stores(List(t), List(ada), List(ragK, anonKey), Map(t.name -> "rag-k")))
        val groups = res.findings.filter(_.tap == t.name).map(_.group).toSet
        assert(groups.contains(ReadsNarrowed), "the last editor narrows: " + res)
        // the story keeps the anonymous-key reason in its own group; a scan that names it as the feed refusal also lists the reason
        assert(groups.contains(ReservedLabelKey) || groups.contains(FeedOutsideOwner), "the skip hides the anonymous key that may not load: " + res)
    }

    test("pin (passes today and after): a recorded key author named like a user is never listed under editorSharedName (lead ruling)") {
        val sharedKey = ScopeDenialFixtures.key("shared", "pipeline:read", "tap:read", "tap:update")
        val t = tap("warned-rec-key", "session:ada", "sales-orders", used = true).copy(scriptAuthor = "shared", scriptAuthorKind = "key")
        val u = tap("warned-rec-user", "session:ada", "sales-orders", used = true).copy(scriptAuthor = "session:shared", scriptAuthorKind = "user")
        val res = TapOwnerScopeScan.scanWith(new Stores(List(t, u), List(ada, shared), List(sharedKey), Map.empty))
        assert(!res.findings.exists(_.group == EditorSharedName), res.toString)
    }

    test("a recorded key or user author that no longer exists is listed under editorUnresolved (every kind)") {
        val taps = List(
            tap("warned-rec-revoked", "session:ada", "sales-orders", used = true).copy(scriptAuthor = "revoked-agent", scriptAuthorKind = "key"),
            tap("warned-rec-deleted", "session:ada", "sales-orders", used = true).copy(scriptAuthor = "session:departed", scriptAuthorKind = "user"),
            tap("warned-rec-history", "session:ada", "sales-orders", used = true).copy(scriptAuthor = "departed", scriptAuthorKind = "history")
        )
        val res = TapOwnerScopeScan.scanWith(new Stores(taps, List(ada), Nil, Map.empty))
        for (t <- taps) assert(res.findings.exists(x => x.tap == t.name && x.group == EditorUnresolved), t.name + ": " + res)
        assert(isError(row(res)), row(res).toString)
    }
}
