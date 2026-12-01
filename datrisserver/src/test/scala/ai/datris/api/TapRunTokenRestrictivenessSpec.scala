package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.{CallerVisibility, CapabilityRoutes, CapabilityScopes, TapRunTokens}
import ai.datris.model.{Capability, ResolvedKey, User}
import ai.datris.util.{APIKeyValidator, CatalogOps}
import ai.datris.util.InMemoryUserDb.grants
import org.scalatest.funsuite.AnyFunSuite

/** Review round 1, finding 1 (plans/stories/tap-runs-hold-owner-scope-enforced.md),
  * stated as a property: a held run token is at least as restrictive as the
  * most restrictive of the identities it is held to, on every check the
  * platform applies to a caller.
  *
  *  - `CallerVisibility.limitedFor(_, "pipeline" | "tap")` and `limited` (which
  *    back `CapabilityCheck.isLimited` / `isLimitedFor`, so the install-wide
  *    refusal, `SearchAPIController.containerVisible`, `QueryAPIController.dropsTapStamps`,
  *    the lineage, provenance, activity, status and log filters, the hidden
  *    tap scrub): true for the token whenever it is true for a source;
  *  - `restrictedSession`: true whenever a source is one;
  *  - `CapabilityRoutes.scopeRefusal` on every route of the install-wide and
  *    restricted-listing lists: refused for the token whenever refused for a
  *    source;
  *  - `grants` on every read the token carries, over a spread of catalog and
  *    owner contexts: the token grants only what every `reads` source grants,
  *    and pipeline and tap read only where every `limits` source reads.
  *
  * Shapes: every shipped key template; sessions of each role, unrestricted and
  * restricted (view, edit, own, several catalogs); keys scoped by catalog and
  * by `owner=self`, unscoped, inert-scoped and mixed; the four shapes of the
  * review probe and its control; then every pair as owner and last editor,
  * and every shape as a manual run's caller over an administrator owner and
  * over every other shape. */
class TapRunTokenRestrictivenessSpec extends AnyFunSuite {

    private def key(label: String, caps: String*): ResolvedKey = {
        val (applied, inert) = CapabilityScopes.partition(Capability.parseList(caps))
        ResolvedKey(None, label, applied, isLegacyFullAccess = false, inertCapabilities = inert)
    }

    private def session(name: String, role: String, g: (String, String)*): ResolvedKey =
        APIKeyValidator.resolveFromSession(
            User(name, "h", role, null, null, null, restricted = g.nonEmpty, catalogGrants = if (g.isEmpty) null else grants(g: _*))
        )

    private val templates: Seq[ResolvedKey] =
        KeysAPIController.Templates.map { case (name, _, caps) => ResolvedKey(None, "tpl-" + name, Capability.parseList(caps), isLegacyFullAccess = false) }

    private val sessions: Seq[ResolvedKey] = Seq(
        session("ada", User.RoleAdmin),
        session("ed", User.RoleEditor),
        session("vi", User.RoleViewer),
        session("rita", User.RoleEditor, "Sales" -> "edit"),
        session("vera", User.RoleViewer, "Sales" -> "view", "Finance" -> "view"),
        session("owen", User.RoleEditor, "Sales" -> "own")
    )

    private val keys: Seq[ResolvedKey] = Seq(
        // the review probe (i)-(iv) and its control
        key("probe-1", "tap:create:catalog=Sales", "tap:read", "tap:run", "query:postgres", "search:vector"),
        key("probe-2", "pipeline:read", "tap:create", "tap:run:owner=self", "query:postgres"),
        key("probe-3", "query:postgres", "tap:read", "tap:create", "pipeline:read:catalog=Sales,collection=docs"),
        key("probe-4", "tap:run:catalog=Sales"),
        key("control", "pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "tap:create:catalog=Sales", "query:postgres"),
        // scoped, unscoped, inert, mixed, owner=self
        key("sales-reader", "pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "query:*", "metadata:read", "search:vector"),
        key("two-catalogs", "pipeline:read:catalog=Sales", "pipeline:read:catalog=Finance", "tap:read:catalog=Sales", "query:snowflake"),
        key("own-agent", "pipeline:read:owner=self", "tap:read:owner=self", "tap:create", "query:postgres"),
        key("own-pipelines", "pipeline:read:owner=self", "pipeline:run:owner=self", "tap:read", "query:*", "metadata:read"),
        key("unscoped", "pipeline:read", "tap:read", "query:mongodb", "metadata:read"),
        key("monitor", "job:read", "metadata:read"),
        key("inert-only", "pipeline:read:catalog=Sales,collection=docs", "tap:read:catalog=Sales,collection=docs", "query:*"),
        key("wild-sales", "*:*:catalog=Sales"),
        key("docs-search", "pipeline:read", "tap:read", "search:vector:collection=docs", "query:*", "metadata:read"),
        key("tap-only-scoped", "tap:read:catalog=Sales", "tap:update:catalog=Sales", "pipeline:read", "query:*"),
        key("full", "*:*"),
        ResolvedKey(None, "legacy", Seq(Capability.FullAccess), isLegacyFullAccess = true)
    )

    private val shapes: Seq[ResolvedKey] = templates ++ sessions ++ keys

    private val readsOfToken: Seq[(String, String)] = {
        val vocab = CapabilityScopes.Vocabulary.toMap
        TapRunTokens.Capabilities.flatMap(c => if (c.action == "*") vocab(c.resource).map(c.resource -> _) else Seq(c.resource -> c.action))
    }

    private val routes: Seq[(String, String)] =
        (CapabilityRoutes.InstallWideForLimited ++ CapabilityRoutes.UnfilterableForRestricted).map { case (m, p) => m -> p.replace("/**", "/x") } ++ Seq(
            "POST" -> "/api/v1/query/snowflake",
            "GET" -> "/api/v1/pipeline",
            "POST" -> "/api/v1/search"
        )

    private def contexts(sources: Seq[ResolvedKey]): Seq[Map[String, String]] = {
        val owners = Seq(null, "session:ada", "tap:t") ++ sources.map(_.label)
        for (c <- Seq(null, "Sales", "Finance", "Docs"); o <- owners) yield CatalogOps.scopeContext(c, o)
    }

    private def token(h: TapRunTokens.HeldTo): ResolvedKey = {
        val t = TapRunTokens.issue("t", None, 60, h)
        try TapRunTokens.resolve(t).get
        finally TapRunTokens.revoke(t)
    }

    /** Every check, for one held token; returns the violations. */
    private def violations(h: TapRunTokens.HeldTo): Seq[String] = {
        val tok = token(h)
        val reads = h.reads
        val limits = h.limits
        val sources = reads ++ limits
        val out = Seq.newBuilder[String]
        def who(rk: ResolvedKey) = rk.label + " [" + rk.capabilities.map(_.raw).mkString(", ") + "]"
        for (src <- sources) {
            for (r <- Seq("pipeline", "tap"))
                if (CallerVisibility.limitedFor(src, r) && !CallerVisibility.limitedFor(tok, r)) out += "limitedFor(" + r + ") of " + who(src)
            if (CallerVisibility.limited(src) && !CallerVisibility.limited(tok)) out += "limited of " + who(src)
            if (src.restrictedSession && !tok.restrictedSession) out += "restrictedSession of " + who(src)
            for ((m, p) <- routes)
                if (CapabilityRoutes.scopeRefusal(src, m, p).isDefined && CapabilityRoutes.scopeRefusal(tok, m, p).isEmpty)
                    out += "scopeRefusal " + m + " " + p + " of " + who(src)
        }
        val ctxs = contexts(sources)
        for ((r, a) <- readsOfToken; ctx <- ctxs if tok.grants(r, a, ctx)) {
            for (src <- reads if !src.grants(r, a, ctx)) out += "grants " + r + ":" + a + " " + ctx + " beyond " + who(src)
            if (r == "pipeline" || r == "tap")
                for (src <- limits if CallerVisibility.limitedFor(src, r) && !src.grants(r, "read", ctx))
                    out += "grants " + r + ":read " + ctx + " beyond the limits of " + who(src)
        }
        out.result().distinct
    }

    private def check(cases: Seq[(String, TapRunTokens.HeldTo)]): Unit = {
        val bad = cases.flatMap { case (name, h) => violations(h).map(name + ": " + _) }
        assert(bad.isEmpty, bad.size + " violation(s):\n" + bad.take(40).mkString("\n"))
    }

    test("the review probe: each shape's token is limited exactly where its source is, and raw SQL is refused install-wide") {
        for (k <- keys.take(5)) {
            val tok = token(TapRunTokens.HeldTo(reads = Seq(k)))
            for (r <- Seq("pipeline", "tap"))
                assert(CallerVisibility.limitedFor(tok, r) == CallerVisibility.limitedFor(k, r), k.label + " " + r)
            assert(CapabilityRoutes.scopeRefusal(tok, "POST", "/api/v1/query/postgres").contains(CapabilityRoutes.InstallWide), k.label)
        }
        val manual = token(TapRunTokens.HeldTo(reads = Seq(sessions.head), limits = Seq(keys(3))))
        assert(CallerVisibility.limited(manual), "a manual run by a key limited to Sales is limited")
        assert(CapabilityRoutes.scopeRefusal(manual, "POST", "/api/v1/query/postgres").contains(CapabilityRoutes.InstallWide))
    }

    test("property: one identity (test caller, or owner with no last editor)") {
        check(shapes.map(s => s.label -> TapRunTokens.HeldTo(reads = Seq(s))))
    }

    test("property: every pair as owner and last editor") {
        check(for (a <- shapes; b <- shapes) yield (a.label + " + " + b.label) -> TapRunTokens.HeldTo(reads = Seq(a, b)))
    }

    test("property: every shape as a manual run's caller, over an administrator owner and over every other shape") {
        check(for (owner <- shapes; caller <- shapes)
            yield (owner.label + " run by " + caller.label) -> TapRunTokens.HeldTo(reads = Seq(owner), limits = Seq(caller)))
    }

    test("property: an owner that no longer exists (own catalog) with each shape as last editor and caller") {
        val gone = TapRunTokens.ownCatalog("Sales")
        check(for (s <- shapes) yield s.label -> TapRunTokens.HeldTo(reads = Seq(s), limits = Seq(gone, s)))
    }
}
