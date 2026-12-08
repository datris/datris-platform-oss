package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.{CallerVisibility, CapabilityRoutes, CapabilityScopes, CatalogGrants, TapRunTokens}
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
        session("owen", User.RoleEditor, "Sales" -> "own"),
        // a restricted user with no grants at all (review round 2)
        APIKeyValidator.resolveFromSession(
            User("nora", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = new java.util.HashMap[String, String]())
        )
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
        // review round 2: shapes that hold no read on a resource they are limited for, and the
        // owner-scoped key that mixes with a restricted session
        key("own-runner", "tap:run:owner=self", "tap:create"),
        key("pipelines-and-sales-runs", "pipeline:*", "tap:run:catalog=Sales", "query:*"),
        key("agent", "pipeline:read:owner=self", "tap:read", "tap:update", "tap:run", "metadata:read"),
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
        // "__none__" and "*" are legal catalog names: no marker may grant there (review round 2)
        for (c <- Seq(null, "Sales", "Finance", "Docs", "__none__", "*"); o <- owners) yield CatalogOps.scopeContext(c, o)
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
        // the route gate (CapabilityInterceptor asks matchesResourceAction, which ignores scope):
        // the token passes a route's capability only when every `reads` source does
        for ((r, a) <- gateKeys if tok.matchesResourceAction(r, a); src <- reads if !src.matchesResourceAction(r, a))
            out += "passes the " + r + ":" + a + " gate beyond " + who(src)
        out.result().distinct
    }

    /** Every (resource, action) a route of the table requires, and the wildcards. */
    private val gateKeys: Seq[(String, String)] =
        (CapabilityRoutes.allActionKeys.toSeq.map { k =>
            val i = k.indexOf(':'); k.substring(0, i) -> k.substring(i + 1)
        } ++
            Seq("pipeline" -> "*", "tap" -> "*", "*" -> "*")).distinct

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

    test("an owner that no longer exists, on a tap with no catalog: the token reads no pipeline or tap anywhere and is limited") {
        for (blank <- Seq(null, "", "  ")) {
            val gone = TapRunTokens.ownCatalog(blank)
            assert(CallerVisibility.limitedFor(gone, "pipeline") && CallerVisibility.limitedFor(gone, "tap"))
            val tok = token(TapRunTokens.HeldTo(reads = Seq(sessions.head), limits = Seq(gone)))
            assert(CallerVisibility.limitedFor(tok, "pipeline") && CallerVisibility.limitedFor(tok, "tap"), tok.capabilities.map(_.raw).toString)
            for (ctx <- contexts(Nil); r <- Seq("pipeline", "tap")) assert(!tok.grants(r, "read", ctx), r + " " + ctx)
            for (r <- Seq("pipeline", "tap")) assert(!tok.matchesResourceAction(r, "read"), "no " + r + ":read gate passes")
        }
    }

    // Owner ruling 2026-12-07: a script author that no longer exists contributes TapRunTokens.NoReads
    // (the no-catalog mechanism, whatever the tap's catalog), so no pipeline or tap is read.

    test("property: a script author that no longer exists (NoReads) with each shape as owner, other editor and caller") {
        val gone = TapRunTokens.NoReads
        check(for (s <- shapes) yield s.label -> TapRunTokens.HeldTo(reads = Seq(s), limits = Seq(gone, s)))
        check(for (a <- shapes; b <- shapes) yield (a.label + " + " + b.label + " + gone") -> TapRunTokens.HeldTo(reads = Seq(a, b), limits = Seq(gone)))
        check(for (s <- shapes) yield (s.label + " + gone owner + gone editor") -> TapRunTokens.HeldTo(
            reads = Seq(s),
            limits = Seq(TapRunTokens.ownCatalog("Sales"), gone)
        ))
    }

    test("a script author that no longer exists: for every owner shape, the token reads no pipeline or tap anywhere, passes no read gate, and is limited") {
        val gone = TapRunTokens.NoReads
        assert(gone.capabilities == Seq(TapRunTokens.LimitMarker), gone.capabilities.map(_.raw).toString)
        assert(CallerVisibility.limitedFor(gone, "pipeline") && CallerVisibility.limitedFor(gone, "tap"))
        for (owner <- shapes; extra <- Seq(Nil, Seq(TapRunTokens.ownCatalog("Sales")))) {
            val tok = token(TapRunTokens.HeldTo(reads = Seq(owner), limits = extra :+ gone))
            withClue(owner.label + " " + extra.map(_.label) + ": " + tok.capabilities.map(_.raw) + " ") {
                assert(CallerVisibility.limitedFor(tok, "pipeline") && CallerVisibility.limitedFor(tok, "tap"))
                for (ctx <- contexts(Seq(owner)); r <- Seq("pipeline", "tap")) assert(!tok.grants(r, "read", ctx), r + " " + ctx)
                for (r <- Seq("pipeline", "tap")) assert(!tok.matchesResourceAction(r, "read"), "no " + r + ":read gate passes")
                assert(CapabilityRoutes.scopeRefusal(tok, "POST", "/api/v1/query/postgres").contains(CapabilityRoutes.InstallWide))
            }
        }
    }

    test("a script author that no longer exists is never wider than v1.65.0 (held to the owner only), for every owner and caller shape") {
        val gone = TapRunTokens.NoReads
        val bad = for {
            owner <- shapes
            caller <- None +: shapes.map(Some(_))
            v165 = token(TapRunTokens.HeldTo(reads = Seq(owner), limits = caller.toSeq))
            now = token(TapRunTokens.HeldTo(reads = Seq(owner), limits = gone +: caller.toSeq))
            why <- {
                val out = Seq.newBuilder[String]
                for (r <- Seq("pipeline", "tap")) if (CallerVisibility.limitedFor(v165, r) && !CallerVisibility.limitedFor(now, r)) out += "limitedFor " + r
                if (v165.restrictedSession && !now.restrictedSession) out += "restrictedSession"
                for ((m, p) <- routes)
                    if (CapabilityRoutes.scopeRefusal(v165, m, p).isDefined && CapabilityRoutes.scopeRefusal(now, m, p).isEmpty) out += m + " " + p
                for ((r, a) <- readsOfToken; ctx <- contexts(Seq(owner) ++ caller.toSeq) if now.grants(r, a, ctx) && !v165.grants(r, a, ctx))
                    out += "grants " + r + ":" + a + " " + ctx
                for ((r, a) <- gateKeys if now.matchesResourceAction(r, a) && !v165.matchesResourceAction(r, a)) out += "gate " + r + ":" + a
                out.result()
            }
        } yield owner.label + " run by " + caller.map(_.label).getOrElse("(schedule)") + ": " + why
        assert(bad.isEmpty, bad.size + " widening(s):\n" + bad.distinct.take(40).mkString("\n"))
    }

    test("the limit marker satisfies no required capability and no grant, for any resource, action or context") {
        val tok = token(TapRunTokens.HeldTo(reads = Seq(keys(3)))) // tap:run:catalog=Sales: limited, holds no read
        val marks = tok.capabilities.filter(TapRunTokens.isLimitMarker)
        assert(marks.nonEmpty, tok.capabilities.map(_.raw).toString)
        assert(tok.capabilities.forall(c => TapRunTokens.isLimitMarker(c) || c.action != "*"), "everything else is a concrete read")
        val actions = (gateKeys.map(_._2) ++ CapabilityScopes.Vocabulary.flatMap(_._2) ++ Seq("read", "*")).distinct
        val resources = (gateKeys.map(_._1) ++ CapabilityScopes.Vocabulary.map(_._1) ++ Seq("*")).distinct
        // follow-up review: the gone-author marker is checked the same way
        for (m <- (marks :+ TapRunTokens.GoneAuthorLimitMarker).distinct; r <- resources; a <- actions) {
            assert(!m.matchesResourceAction(r, a), m.raw + " matches " + r + ":" + a)
            for (ctx <- contexts(Seq(tok))) assert(!m.grants(r, a, ctx, tok.label), m.raw + " grants " + r + ":" + a + " " + ctx)
        }
        assert(CatalogGrants.visibleCatalogs(tok).isEmpty && CatalogGrants.editableCatalogs(tok).isEmpty)
    }

    /** The gate-only routes of review round 2: no per-item check behind the gate. */
    private val gateOnly: Seq[(String, String)] = Seq(
        "GET" -> "/api/v1/tap-prompts",
        "GET" -> "/api/v1/tap-prompts/some-key",
        "POST" -> "/api/v1/tap/brainstorm",
        "POST" -> "/api/v1/tap-prompts/suggest",
        "POST" -> "/api/v1/pipeline/propose-schema",
        "POST" -> "/api/v1/pipeline/protect/suggest",
        "POST" -> "/api/v1/pipeline/protect/preset",
        "GET" -> "/api/v1/pipelines",
        "GET" -> "/api/v1/taps"
    )

    test("the gate-only routes answer a single-source token exactly as they answer its source") {
        for (src <- shapes; (m, p) <- gateOnly) {
            val tok = token(TapRunTokens.HeldTo(reads = Seq(src)))
            CapabilityRoutes.lookup(m, p) match {
                case ai.datris.auth.RouteCheck.Require(r, a) =>
                    assert(tok.matchesResourceAction(r, a) == src.matchesResourceAction(r, a), src.label + " " + m + " " + p)
                    assert(CapabilityRoutes.scopeRefusal(tok, m, p).isDefined == CapabilityRoutes.scopeRefusal(src, m, p).isDefined, src.label + " " + p)
                case other => fail(m + " " + p + " is not a plain capability route: " + other)
            }
        }
    }

    test("a restricted user mixed with an owner-scoped key sees in lineage only what the key sees") {
        val rita = sessions.find(_.label == "session:rita").get
        val agent = keys.find(_.label == "agent").get
        import ai.datris.util.LineageService.{Edge, Graph, Node}
        val g = Graph(
            List(
                Node("catalog:Sales", "catalog", "Sales"),
                Node("pipeline:mine", "pipeline", "mine", Some("Sales"), owner = Some("agent")),
                Node("pipeline:payroll", "pipeline", "payroll", Some("Sales"), owner = Some("session:ada")),
                Node("dataset:mine_tbl", "dataset", "mine_tbl", Some("Sales")),
                Node("dataset:payroll_tbl", "dataset", "payroll_tbl", Some("Sales"))
            ),
            List(
                Edge("pipeline:mine", "dataset:mine_tbl"),
                Edge("pipeline:payroll", "dataset:payroll_tbl"),
                Edge("dataset:mine_tbl", "catalog:Sales"),
                Edge("dataset:payroll_tbl", "catalog:Sales")
            )
        )
        def seen(rk: ResolvedKey): Set[String] =
            LineageAPIController.visibleGraph(ai.datris.auth.ScopeDenialFixtures.request(rk, "GET", "/api/v1/lineage")._1, g).nodes.map(_.id).toSet
        for (h <- Seq(TapRunTokens.HeldTo(reads = Seq(rita, agent)), TapRunTokens.HeldTo(reads = Seq(agent), limits = Seq(rita)))) {
            val tok = token(h)
            val byToken = seen(tok)
            assert(
                byToken.subsetOf(seen(agent)) && byToken.subsetOf(seen(rita)),
                byToken.toString + " vs key " + seen(agent).toString + " / user " + seen(rita).toString
            )
            assert(!byToken.contains("dataset:payroll_tbl"), byToken.toString)
        }
    }

    test("a restricted user mixed with an owner-scoped key: every restricted-session read branch refuses the token wherever the user or the key is refused") {
        val rita = sessions.find(_.label == "session:rita").get
        val agent = keys.find(_.label == "agent").get
        val pipelines = for (c <- Seq("Sales", "Finance", null); o <- Seq("agent", "session:ada", null))
            yield ai.datris.model.PipelineConfig(name = "p-" + c + "-" + o, catalog = c, createdByKeyLabel = o)
        val taps = for (c <- Seq("Sales", "Finance", null); o <- Seq("agent", "session:ada", null))
            yield ai.datris.model.TapConfig(name = "t-" + c + "-" + o, description = "d", targetPipeline = null, catalog = c, createdByKeyLabel = o)
        def req(rk: ResolvedKey, uri: String) = ai.datris.auth.ScopeDenialFixtures.request(rk, "GET", uri)._1
        for (h <- Seq(TapRunTokens.HeldTo(reads = Seq(rita, agent)), TapRunTokens.HeldTo(reads = Seq(agent), limits = Seq(rita)))) {
            val tok = token(h)
            assert(tok.restrictedSession, "answers as the user's own session")
            for (who <- Seq(rita, agent)) {
                for (p <- pipelines) {
                    val read: String => ai.datris.model.PipelineConfig = _ => p
                    if (PipelineAPIController.refusalFor(req(who, "/api/v1/pipeline"), p.name, p, "read").isDefined)
                        assert(
                            PipelineAPIController.refusalFor(req(tok, "/api/v1/pipeline"), p.name, p, "read").isDefined,
                            "pipeline GET " + p + " / " + who.label
                        )
                    if (!PipelineAPIController.mayRead(req(who, "/api/v1/pipelines"), p))
                        assert(!PipelineAPIController.mayRead(req(tok, "/api/v1/pipelines"), p), "pipeline list " + p + " / " + who.label)
                    if (QueryAPIController.restrictedPipelineRefusal(req(who, "/api/v1/query/snowflake"), p.name, read).isDefined)
                        assert(
                            QueryAPIController.restrictedPipelineRefusal(req(tok, "/api/v1/query/snowflake"), p.name, read).isDefined,
                            "query " + p + " / " + who.label
                        )
                    if (LineageAPIController.columnsRefusal(req(who, "/api/v1/lineage/columns"), p.name, read).isDefined)
                        assert(
                            LineageAPIController.columnsRefusal(req(tok, "/api/v1/lineage/columns"), p.name, read).isDefined,
                            "lineage columns " + p + " / " + who.label
                        )
                    if (!CallerVisibility.mayReadStored(Some(who), "pipeline", p.catalog, p.createdByKeyLabel))
                        assert(!CallerVisibility.mayReadStored(Some(tok), "pipeline", p.catalog, p.createdByKeyLabel), "stored read " + p + " / " + who.label)
                }
                // version history and restore answers (EntityVersionAPIController session branch)
                for (r <- Seq("pipeline", "tap"); c <- Seq("Sales", "Finance", null); o <- Seq("agent", "session:ada", null)) {
                    val live = Some((c, o))
                    def refused(rk: ResolvedKey) =
                        EntityVersionAPIController.versionRefusal(
                            req(rk, "/api/v1/" + r + "/version"),
                            r,
                            "read",
                            live,
                            PipelineAPIController.pipelineNotFound("x")
                        ).isDefined
                    if (refused(who)) assert(refused(tok), "version " + r + " " + live + " / " + who.label)
                }
                for (t <- taps)
                    if (!TapAPIController.mayRead(req(who, "/api/v1/taps"), t))
                        assert(!TapAPIController.mayRead(req(tok, "/api/v1/taps"), t), "tap list " + t.name + " / " + who.label)
                for (c <- Seq("Sales", "Finance", "__none__"))
                    if (RestrictedCatalogRules.catalogRefusal(req(who, "/api/v1/catalog/" + c), c, "read").isDefined || !who.restrictedSession)
                        if (!who.grants("pipeline", "read", Map("catalog" -> c)))
                            assert(
                                RestrictedCatalogRules.catalogRefusal(req(tok, "/api/v1/catalog/" + c), c, "read").isDefined,
                                "catalog " + c + " / " + who.label
                            )
            }
            assert(CatalogGrants.visibleCatalogs(tok).toSet.subsetOf(CatalogGrants.visibleCatalogs(rita).toSet))
        }
    }
}
