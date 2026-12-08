package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.TapReferenceRules
import ai.datris.auth.TapPrincipal
import ai.datris.model.{CodeRepoConfig, TapConfig}
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

/** Story: Repository tap scripts outside the tap script area: scheduled runs
  * stop (plans/stories/tap-repository-script-guard-enforced.md), Acceptance
  * bullet 6 (pattern: [[TapWarnedRulesScanRunAgreeSpec]]).
  *
  * Over one table of taps and ENABLED repository configurations, three
  * sides agree both ways:
  *  - the doctor scan ([[TapReferenceScan.scan]], wired as `liveScan` wires
  *    it: the normalised current prefix and `TapScriptOwnership.earlierOf`)
  *    lists the tap under `outsideArea` with a repository script;
  *  - the run guard (`TapRunner.scriptAreaRefusal(tap, enabledRepo)`) is
  *    defined;
  *  - rule 6 at the run site ([[TapReferenceRules.judge]] with `Run`, wired
  *    as `TapAPIController.liveRepoPathPrefix` / `liveRepoEarlierPrefixes`
  *    wire it) gives a finding with `inRepository`.
  * A disabled repository is outside the agreement (the story: doctor lists
  * nothing and the run fails with TapDisabledMessage as before). */
class TapRepositoryGuardScanRunAgreeSpec extends AnyFunSuite {

    private def cfg(prefix: String, earlier: String*): CodeRepoConfig =
        CodeRepoConfig(
            repo = "acme/scripts",
            authSecretName = "repo-token",
            enabled = true,
            pathPrefix = prefix,
            earlierPathPrefixes = new java.util.ArrayList[String](earlier.asJava)
        )

    private def repoTap(name: String, path: String): TapConfig =
        TapConfig(
            name = name,
            description = "d",
            targetPipeline = "ledger",
            catalog = "Sales",
            createdByKeyLabel = "session:ada",
            scriptStorage = "github",
            scriptRepoPath = path,
            scriptCommitSha = "abc1234"
        )

    private val PipelineFile = ScriptPaths.PipelineScriptFiles.head

    /** (row label, tap, enabled configuration). Names are unique per row. */
    private val table: Seq[(String, TapConfig, CodeRepoConfig)] = {
        val taps = cfg("taps/", "old/")
        val dotted = cfg("./taps") // one prefix, two spellings: "./taps/" as written, "taps/" normalised
        val rootEarlier = cfg("taps/", "") // an earlier prefix of "" (scripts stored before a prefix was set)
        val noPrefix = cfg("")
        val noPrefixEarlier = cfg("", "taps/")
        Seq(
            ("current prefix", repoTap("t-current", "taps/a.py"), taps),
            ("earlier prefix", repoTap("t-earlier", "old/a.py"), taps),
            ("outside every prefix", repoTap("t-outside", "elsewhere/a.py"), taps),
            ("current pipelines/ folder", repoTap("t-cur-pipelines", "taps/pipelines/orders/a.py"), taps),
            ("current pipelines folder name", repoTap("t-cur-pipelines-name", "taps/pipelines"), taps),
            ("earlier pipelines/ folder", repoTap("t-old-pipelines", "old/pipelines/orders/a.py"), taps),
            ("earlier pipeline CodeGen script", repoTap("t-old-codegen", "old/pipelines/orders/" + PipelineFile), taps),
            ("dot segment after the prefix", repoTap("t-dot", "taps/../a.py"), taps),
            ("doubled slash after the prefix", repoTap("t-double", "taps//a.py"), taps),
            ("spelling 1 of ./taps", repoTap("t-spell-written", "./taps/a.py"), dotted),
            ("spelling 2 of ./taps", repoTap("t-spell-normal", "taps/a.py"), dotted),
            ("other folder under ./taps", repoTap("t-spell-out", "other/a.py"), dotted),
            ("prefix written without a slash", repoTap("t-noslash", "taps/a.py"), cfg("taps")),
            ("earlier \"\": a root file", repoTap("t-root-earlier", "a.py"), rootEarlier),
            ("earlier \"\": a nested file", repoTap("t-root-nested", "nested/a.py"), rootEarlier),
            ("earlier \"\": the root pipelines/ folder", repoTap("t-root-pipelines", "pipelines/orders/a.py"), rootEarlier),
            ("earlier \"\": current pipelines/ folder", repoTap("t-root-cur-pipelines", "taps/pipelines/a.py"), rootEarlier),
            ("no prefix: anywhere", repoTap("t-any", "anywhere/a.py"), noPrefix),
            ("no prefix: pipelines/", repoTap("t-any-pipelines", "pipelines/a.py"), noPrefix),
            ("current \"\": taps/pipelines/x.py under earlier taps/", repoTap("t-cur-root-old-pipelines", "taps/pipelines/x.py"), noPrefixEarlier),
            ("current \"\": earlier taps/ CodeGen script", repoTap("t-cur-root-old-codegen", "taps/pipelines/orders/" + PipelineFile), noPrefixEarlier),
            ("current \"\": taps/pipelines/x.py with no earlier", repoTap("t-cur-root-plain", "taps/pipelines/x.py"), noPrefix),
            // not judged as repository scripts
            ("built-in outside tap-scripts/", repoTap("t-builtin-out", null).copy(scriptStorage = null, scriptPath = "uploads/a.py"), taps),
            ("built-in inside", repoTap("t-builtin-in", null).copy(scriptStorage = null, scriptPath = "tap-scripts/t_1a2b3c4d.py"), taps),
            ("HTTP tap with a stale repository path", repoTap("t-http", "elsewhere/a.py").copy(scriptKind = "http", endpointUrl = "https://x.invalid"), taps),
            ("repository tap with no path", repoTap("t-empty", ""), taps)
        )
    }

    // ---------------------------------------------------------------- the three sides

    /** The doctor scan over one tap and one enabled configuration, wired as `liveScan`. */
    private def scanListsRepo(t: TapConfig, c: CodeRepoConfig): Boolean = {
        val res = TapReferenceScan.scan(
            List(t),
            _ => TapPrincipal.Full,
            _ => None,
            () => TapReferenceRules.normalizePrefix(c.pathPrefix),
            () => TapScriptOwnership.earlierOf(c)
        )
        assert(res.unreadable.isEmpty, res.toString)
        res.findings.exists(f => f.group == TapReferenceScan.OutsideArea && f.name == t.name) && TapReferenceRules.effectiveRepo(t).isDefined
    }

    private def runRefuses(t: TapConfig, c: CodeRepoConfig): Boolean =
        TapRepositoryGuardReflect.scriptAreaRefusal(t, () => Some(c)).isDefined

    /** Rule 6 at the run site, wired as the live prefix lookups wire it. */
    private def ruleSixInRepository(t: TapConfig, c: CodeRepoConfig): Boolean =
        TapReferenceRules
            .judge(
                None,
                TapReferenceRules.Run,
                t,
                t,
                TapReferenceRules.Lookups(() => Nil, _ => None, () => TapReferenceRules.normalizePrefix(c.pathPrefix), () => TapScriptOwnership.earlierOf(c))
            )
            .exists(f => f.rule == 6 && f.inRepository)

    // ================================================================ the agreement

    test("every tap the scan lists under outsideArea with a repository script is refused by the run guard") {
        for ((label, t, c) <- table if scanListsRepo(t, c))
            assert(runRefuses(t, c), label + " (" + t.scriptRepoPath + ", prefix '" + c.pathPrefix + "'): listed by doctor but the run guard lets it run")
    }

    test("every tap the run guard refuses is listed by the scan under outsideArea with a repository script") {
        for ((label, t, c) <- table if runRefuses(t, c))
            assert(
                scanListsRepo(t, c),
                label + " (" + t.scriptRepoPath + ", prefix '" + c.pathPrefix + "'): the run guard refuses it but doctor does not list it"
            )
    }

    test("the run guard refuses exactly the taps rule 6 refuses at the run site with a repository finding, both ways") {
        for ((label, t, c) <- table) {
            val guard = runRefuses(t, c)
            val rule6 = ruleSixInRepository(t, c)
            assert(guard == rule6, label + " (" + t.scriptRepoPath + ", prefix '" + c.pathPrefix + "'): guard " + guard + ", rule 6 " + rule6)
        }
    }

    // ================================================================ review follow-up 2: a DISABLED repository
    //
    // Outside the agreement, pinned as it is today (no behaviour change):
    // with the repository disabled, liveScan judges against prefix "" and no
    // earlier prefixes (CodeRepoConfigIO.readEnabled() is None), so a path in
    // pipelines/ is listed under outsideArea; the run guard is not defined
    // (enabledRepo None) and the run fails with TapDisabledMessage, unflagged.

    private def scanListsDisabled(t: TapConfig): Boolean = {
        val res = TapReferenceScan.scan(List(t), _ => TapPrincipal.Full, _ => None, () => "", () => Nil)
        assert(res.unreadable.isEmpty, res.toString)
        res.findings.exists(f => f.group == TapReferenceScan.OutsideArea && f.name == t.name)
    }

    test("pin: with the repository disabled the scan lists pipelines/ paths while the run guard refuses nothing") {
        val disabledRows = Seq(
            (repoTap("d-pipelines", "pipelines/x.py"), true),
            (repoTap("d-pipelines-codegen", "pipelines/orders/" + PipelineFile), true),
            (repoTap("d-plain", "taps/a.py"), false),
            (repoTap("d-elsewhere", "elsewhere/a.py"), false)
        )
        for ((t, listed) <- disabledRows) {
            assert(scanListsDisabled(t) == listed, t.scriptRepoPath + ": scan lists " + !listed)
            assert(TapRepositoryGuardReflect.scriptAreaRefusal(t, () => None).isEmpty, t.scriptRepoPath + ": the guard refuses with the repository disabled")
        }
    }

    test("pin (passes today and after): the scan and rule 6 agree over the table, and the table holds both outcomes") {
        val listed = table.filter { case (_, t, c) => scanListsRepo(t, c) }.map(_._1)
        for ((label, t, c) <- table) assert(scanListsRepo(t, c) == ruleSixInRepository(t, c), label)
        val expectedListed = Set(
            "outside every prefix",
            "current pipelines/ folder",
            "current pipelines folder name",
            "earlier pipelines/ folder",
            "earlier pipeline CodeGen script",
            "dot segment after the prefix",
            "doubled slash after the prefix",
            "other folder under ./taps",
            "earlier \"\": the root pipelines/ folder",
            "earlier \"\": current pipelines/ folder", // in the current prefix's pipelines/ folder: no earlier prefix rescues it
            "no prefix: pipelines/",
            "current \"\": earlier taps/ CodeGen script"
        )
        assert(listed.toSet == expectedListed, "listed: " + listed + "\nexpected: " + expectedListed)
    }
}
