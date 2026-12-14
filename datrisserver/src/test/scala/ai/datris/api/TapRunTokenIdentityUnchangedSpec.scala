package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.{CapabilityScopes, TapRunTokens}
import ai.datris.model.{Capability, ResolvedKey, User}
import ai.datris.util.APIKeyValidator
import ai.datris.util.InMemoryUserDb.grants
import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** Story plans/stories/tap-small-leftovers-v1-66.md, Part C, Acceptance
  * "no token, capability or access decision changes" (and Out of scope: no
  * change to `bundle` or the markers). Passes today and after.
  *
  * In the manner of [[TapRunTokenRestrictivenessSpec]] (a spread of identity
  * shapes, every one as owner, with a last script editor, with the
  * gone-script-author hold `NoReads`, with an owner that no longer exists,
  * and as a manual run's caller), the run token's identity is resolved
  * through the real `issue` / `resolve` and rendered as its full case-class
  * text (label, tenant, every capability with its scope and raw text, the
  * markers, flags). The SHA-256 of that rendering was taken at 0677ec8b;
  * any change to what a token grants, how it is marked, or how it reads
  * fails here. */
class TapRunTokenIdentityUnchangedSpec extends AnyFunSuite {

    private def key(label: String, caps: String*): ResolvedKey = {
        val (applied, inert) = CapabilityScopes.partition(Capability.parseList(caps))
        ResolvedKey(None, label, applied, isLegacyFullAccess = false, inertCapabilities = inert)
    }

    private def session(name: String, role: String, g: (String, String)*): ResolvedKey =
        APIKeyValidator.resolveFromSession(
            User(name, "h", role, null, null, null, restricted = g.nonEmpty, catalogGrants = if (g.isEmpty) null else grants(g: _*))
        )

    private val shapes: Seq[ResolvedKey] = Seq(
        session("ada", User.RoleAdmin),
        session("ed", User.RoleEditor),
        session("vi", User.RoleViewer),
        session("rita", User.RoleEditor, "Sales" -> "edit"),
        session("vera", User.RoleViewer, "Sales" -> "view", "Finance" -> "view"),
        key("full", "*:*"),
        key("vec-owner", "pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "search:vector:collection=a", "query:*", "metadata:read"),
        key("sales-reader", "pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "query:*", "metadata:read", "search:vector"),
        key("own-agent", "pipeline:read:owner=self", "tap:read:owner=self", "tap:create", "query:postgres"),
        key("unscoped", "pipeline:read", "tap:read", "query:mongodb", "metadata:read"),
        key("monitor", "job:read", "metadata:read"),
        key("inert-only", "pipeline:read:catalog=Sales,collection=docs", "tap:read:catalog=Sales,collection=docs", "query:*"),
        ResolvedKey(None, "legacy", Seq(Capability.FullAccess), isLegacyFullAccess = true)
    )

    private def helds: Seq[(String, TapRunTokens.HeldTo)] = {
        val one = shapes.map(o => ("owner " + o.label, TapRunTokens.HeldTo(reads = Seq(o), kinds = Map(o.label -> "owner"))))
        val gone = shapes.map(o => ("owner " + o.label + " + gone author", TapRunTokens.HeldTo(reads = Seq(o), limits = Seq(TapRunTokens.NoReads))))
        val goneOwner = shapes.map(e => ("gone owner + editor " + e.label, TapRunTokens.HeldTo(reads = Seq(e), limits = Seq(TapRunTokens.ownCatalog("Sales")))))
        val goneOwnerNoCatalog = Seq(("gone owner, no catalog", TapRunTokens.HeldTo(limits = Seq(TapRunTokens.ownCatalog(null)))))
        val pairs = for (o <- shapes; e <- shapes) yield ("owner " + o.label + " + editor " + e.label, TapRunTokens.HeldTo(reads = Seq(o, e)))
        val callers = for (o <- shapes; c <- shapes)
            yield ("owner " + o.label + " + caller " + c.label + " + gone author", TapRunTokens.HeldTo(reads = Seq(o), limits = Seq(TapRunTokens.NoReads, c)))
        Seq(("nobody", TapRunTokens.HeldTo())) ++ one ++ gone ++ goneOwner ++ goneOwnerNoCatalog ++ pairs ++ callers
    }

    private def identity(h: TapRunTokens.HeldTo): ResolvedKey = {
        val t = TapRunTokens.issue("identity-pin", None, 60, h)
        try TapRunTokens.resolve(t).getOrElse(fail("the token does not resolve"))
        finally TapRunTokens.revoke(t)
    }

    private def sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)).map(b => f"${b & 0xff}%02x").mkString

    private val Golden = "6ae475108fba59cf33cb99e126c11c4855b2ea683af9f838860452d16b7c42b9"

    test("passes today and after: every run token's identity is byte-for-byte what it was at 0677ec8b") {
        // ResolvedKey gained `owner` and `team` (plans/stories/api-key-owner-team.md):
        // labels for records only. A run token never carries them, so they are
        // checked to be unset and left out, keeping the rendering of every field
        // that existed at 0677ec8b exactly as pinned.
        val rendering = helds.map { case (name, h) =>
            val rk = identity(h)
            assert(rk.owner.isEmpty && rk.team.isEmpty, name + ": a run token carries an owner or team: " + rk)
            name + " => " + rk.copy(owner = None, team = None).toString.stripSuffix(",None,None)") + ")"
        }.mkString("\n")
        assert(sha256(rendering) == Golden, "a run token's identity changed; rendering:\n" + rendering.take(4000))
    }

    test("passes today and after: the gone-author marker and NoReads are as they were") {
        assert(
            TapRunTokens.NoReads.label == "no-reads:script-author" && TapRunTokens.NoReads.capabilities == Seq(TapRunTokens.LimitMarker),
            TapRunTokens.NoReads.toString
        )
        assert(TapRunTokens.GoneAuthorLimitMarker.raw == "tap:held-run-limit:catalog=*;script-author-gone")
        assert(TapRunTokens.LimitMarker.raw == "tap:held-run-limit:catalog=*")
    }
}
