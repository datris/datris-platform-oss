package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.{CallerVisibility, ScopeDenialFixtures, TapRunTokens}
import ai.datris.auth.TapPrincipal.{Full, Resolution, Resolved}
import ai.datris.model._
import ai.datris.util.{TapRunner, TapState}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

/** Story: plans/stories/tap-runs-hold-owner-scope-enforced.md, Acceptance
  * bullet 2 (`TapOwnerKeyTemplatesSpec`; kept in its own file so R's report
  * pins there stay unedited): for each shipped template
  * (KeysAPIController.Templates), the callback token of a tap it owns holds
  * exactly the callback reads the template holds, and nothing else; a
  * full-access owner's token is today's bundle (E4). API keys on.
  *
  * Pinned seams: `TapRunTokens.HeldTo` / 4-argument `issue`, and
  * `TapRunner.heldTo(tap, mode, actingAs, fx)` (private[datris] or wider)
  * with `Effects.resolveLastEditor`; see util.TapRunHeldToSpec.
  */
class TapOwnerKeyTemplatesEnforcedSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var saved: DatrisEnvironment = _
    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv())
    }
    override def afterEach(): Unit = GlobalStateFixture.installEnv(saved)

    private class Fx(owner: ResolvedKey) extends TapRunner.Effects {
        override def writeTap(tap: TapConfig): Unit = ()
        override def readState(tapName: String): String = null
        override def commitState(state: TapState): Unit = ()
        override def writeRunLog(log: TapRunLog): Unit = ()
        override def readPipeline(name: String): PipelineConfig = null
        override def submit(s: StagedPayload, h: Long, f: String, p: String, pt: String, feed: TapFeedInfo, o: PipelineConfig): String = "pt"
        override def resolveOwner(label: String): Resolution = if (label == owner.label) Resolved(owner) else Full
        override def resolveLastEditor(tapName: String): List[Resolution] = Nil
    }

    private val reads: Seq[(String, String)] = {
        val vocab = ai.datris.auth.CapabilityScopes.Vocabulary.toMap
        TapRunTokens.Capabilities.flatMap(c => if (c.action == "*") vocab(c.resource).map(c.resource -> _) else Seq(c.resource -> c.action))
    }

    test("every shipped template is covered") {
        assert(KeysAPIController.Templates.map(_._1).toSet == Set("read-only", "rag-builder", "reporting", "ops", "full-access"))
    }

    for ((name, _, caps) <- KeysAPIController.Templates) {
        test("template " + name + ": the token of a tap it owns holds exactly the callback reads the template holds, and no write") {
            val owner = ResolvedKey(None, name, Capability.parseList(caps), isLegacyFullAccess = false)
            val tap = TapConfig(name = "t-" + name, description = "d", targetPipeline = null, catalog = "Sales", createdByKeyLabel = name)
            val token = TapRunTokens.issue(tap.name, None, 60, TapRunner.heldTo(tap, "run", None, new Fx(owner)))
            val cb =
                try TapRunTokens.resolve(token).get
                finally TapRunTokens.revoke(token)
            for ((r, a) <- reads)
                assert(CallerVisibility.holdsAny(cb, r, a) == CallerVisibility.holdsAny(owner, r, a), r + ":" + a)
            for (
                (r, a) <- Seq(
                    "pipeline" -> "create",
                    "pipeline" -> "run",
                    "tap" -> "create",
                    "tap" -> "run",
                    "secret" -> "read",
                    "document" -> "upload",
                    "job" -> "kill"
                )
            )
                assert(!CallerVisibility.holdsAny(cb, r, a), "beyond a read: " + r + ":" + a)
            if (name == "full-access") assert(cb == ResolvedKey(None, "tap:" + tap.name, TapRunTokens.Capabilities, isLegacyFullAccess = false))
        }
    }
}
