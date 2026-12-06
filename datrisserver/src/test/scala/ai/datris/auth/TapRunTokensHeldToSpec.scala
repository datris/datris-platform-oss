package ai.datris.auth

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{Capability, ResolvedKey, User}
import ai.datris.util.{APIKeyValidator, CatalogOps}
import ai.datris.util.InMemoryUserDb.grants
import org.scalatest.funsuite.AnyFunSuite

/** Story: A tap run reads and feeds only what the people behind the tap may
  * read and feed (enforcement), plans/stories/tap-runs-hold-owner-scope-enforced.md,
  * Part A, Acceptance bullet 1 (`TapRunTokensSpec`; kept in its own file so
  * the report-only pins in TapRunTokensSpec stay readable and unedited):
  *  - a token for an identity limited to one catalog grants pipeline and tap
  *    read there and not elsewhere, and holds only the query kinds that
  *    identity holds;
  *  - a token never holds a write;
  *  - a token for an administrator, an unrestricted editor, an unrestricted
  *    viewer and a full-access key equals today's bundle exactly (E4 a);
  *  - revoke, expiry and the used mark are unchanged.
  *
  * Keys-on behaviour (API keys on is the case the bundle matters in; E2 and
  * E3 are covered at the run level in util.TapRunHeldToSpec).
  *
  * Pinned seam (does not exist at 24ce3e09):
  * {{{
  * object TapRunTokens {
  *   final case class HeldTo(reads: Seq[ResolvedKey] = Nil /* further fields with defaults are the implementer's */)
  *   def issue(tapName: String, tenantEnvironment: Option[String], ttlSeconds: Int, heldTo: HeldTo = HeldTo()): String
  *   // `Capabilities` stays the ceiling; `resolve` returns the stored bundle, label `tap:<name>`.
  * }
  * }}}
  */
class TapRunTokensHeldToSpec extends AnyFunSuite {

    private def key(label: String, caps: String*): ResolvedKey = ResolvedKey(None, label, Capability.parseList(caps), isLegacyFullAccess = false)
    private def session(u: User): ResolvedKey = APIKeyValidator.resolveFromSession(u)

    private def tokenFor(tapName: String, rks: ResolvedKey*): ResolvedKey = {
        val t = TapRunTokens.issue(tapName, None, 60, TapRunTokens.HeldTo(reads = rks))
        try TapRunTokens.resolve(t).getOrElse(fail("token does not resolve"))
        finally TapRunTokens.revoke(t)
    }

    private def todays(tapName: String): ResolvedKey =
        ResolvedKey(None, TapRunTokens.LabelPrefix + tapName, TapRunTokens.Capabilities, isLegacyFullAccess = false)

    private def ctx(catalog: String, owner: String = "session:ada") = CatalogOps.scopeContext(catalog, owner)

    private val QueryKinds: Seq[String] = CapabilityScopes.Vocabulary.toMap.apply("query")

    /** Limited to Sales; holds postgres and mongodb queries only; also holds writes there. */
    private val salesKey = key(
        "sales-agent",
        "pipeline:read:catalog=Sales",
        "pipeline:create:catalog=Sales",
        "pipeline:run:catalog=Sales",
        "tap:read:catalog=Sales",
        "tap:create:catalog=Sales",
        "tap:update:catalog=Sales",
        "query:postgres",
        "query:mongodb",
        "metadata:read",
        "secret:read:_type=tap"
    )

    test("a token for an identity limited to one catalog grants pipeline and tap read there and not elsewhere") {
        val rk = tokenFor("sales-tap", salesKey)
        assert(rk.label == "tap:sales-tap")
        assert(rk.grants("pipeline", "read", ctx("Sales")) && rk.grants("tap", "read", ctx("Sales")))
        assert(!rk.grants("pipeline", "read", ctx("Finance")) && !rk.grants("tap", "read", ctx("Finance")))
        assert(CallerVisibility.limited(rk), "limited wherever the source identity is, so the per-item filters apply")
    }

    test("a token for a limited identity holds only the query kinds that identity holds") {
        val rk = tokenFor("sales-tap", salesKey)
        assert(CallerVisibility.holdsAny(rk, "query", "postgres") && CallerVisibility.holdsAny(rk, "query", "mongodb"))
        for (k <- QueryKinds.filterNot(Set("postgres", "mongodb"))) assert(!CallerVisibility.holdsAny(rk, "query", k), k)
        assert(CallerVisibility.holdsAny(rk, "metadata", "read"))
        assert(!CallerVisibility.holdsAny(rk, "search", "vector"), "the identity holds no vector search")
    }

    test("a restricted user's token is held to that user's catalog grants") {
        val rita = session(User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit")))
        val rk = tokenFor("rita-tap", rita)
        assert(CallerVisibility.limited(rk))
        assert(rk.grants("pipeline", "read", ctx("Sales")) && !rk.grants("pipeline", "read", ctx("Finance")))
    }

    test("a token for a key limited to what it created reads what that key created, not what the tap's own label created") {
        val own = key("own-agent", "pipeline:read:owner=self", "tap:read:owner=self", "tap:create", "query:postgres")
        val rk = tokenFor("own-tap", own)
        assert(rk.grants("pipeline", "read", ctx("Sales", owner = "own-agent")), "the key's own pipelines")
        assert(!rk.grants("pipeline", "read", ctx("Sales", owner = "session:ada")), "nobody else's")
        assert(!rk.grants("pipeline", "read", ctx("Sales", owner = "tap:own-tap")), "owner=self is the key, not the token's own label")
        assert(CallerVisibility.limited(rk))
    }

    test("a token never holds a write, whatever the identity holds") {
        val writer = key("writer", "*:*:catalog=Sales", "pipeline:create", "tap:update", "secret:write", "document:upload", "job:kill")
        for (rk <- Seq(tokenFor("w1", salesKey), tokenFor("w2", writer), tokenFor("w3", salesKey, writer))) {
            for (
                (r, a) <- Seq(
                    "pipeline" -> "create",
                    "pipeline" -> "update",
                    "pipeline" -> "delete",
                    "pipeline" -> "run",
                    "tap" -> "create",
                    "tap" -> "update",
                    "tap" -> "run",
                    "secret" -> "read",
                    "secret" -> "write",
                    "document" -> "upload",
                    "job" -> "kill",
                    "config" -> "write"
                )
            ) assert(!CallerVisibility.holdsAny(rk, r, a), rk.label + " holds " + r + ":" + a)
            assert(!rk.isFullAccess && !rk.isLegacyFullAccess)
        }
    }

    test("a token for an administrator, an unrestricted editor, an unrestricted viewer and a full-access key equals today's bundle exactly") {
        val identities = Seq(
            "admin" -> session(User("ada", "h", User.RoleAdmin, null, null, null)),
            "editor" -> session(User("ed", "h", User.RoleEditor, null, null, null)),
            "viewer" -> session(User("vi", "h", User.RoleViewer, null, null, null)),
            "full-access key" -> key("full-agent", "*:*"),
            "legacy key" -> ResolvedKey(None, "old-agent", Seq(Capability.FullAccess), isLegacyFullAccess = true)
        )
        for ((who, rk) <- identities) assert(tokenFor("t-" + who.replace(' ', '-'), rk) == todays("t-" + who.replace(' ', '-')), who)
        assert(tokenFor("all-four", identities.map(_._2): _*) == todays("all-four"))
    }

    test("pin: a token issued with nobody to hold it to (the default) is today's bundle, unlimited") {
        val t = TapRunTokens.issue("nobody", None, 60)
        val rk = TapRunTokens.resolve(t).get
        TapRunTokens.revoke(t)
        assert(rk == todays("nobody") && !CallerVisibility.limited(rk))
    }

    test("revoke, expiry and the used mark are unchanged for a held token") {
        val unused = TapRunTokens.issue("held", None, 60, TapRunTokens.HeldTo(reads = Seq(salesKey)))
        assert(!TapRunTokens.revoke(unused), "not presented: revokes as unused")
        assert(TapRunTokens.lookup(unused).isEmpty, "revoked")

        val used = TapRunTokens.issue("held", None, 60, TapRunTokens.HeldTo(reads = Seq(salesKey)))
        assert(TapRunTokens.resolve(used).isDefined)
        assert(TapRunTokens.revoke(used), "presented: revokes as used")
        assert(TapRunTokens.resolve(used).isEmpty)

        val expired = TapRunTokens.issue("held", None, 0, TapRunTokens.HeldTo(reads = Seq(salesKey)))
        Thread.sleep(5)
        assert(TapRunTokens.resolve(expired).isEmpty && !TapRunTokens.revoke(expired))
    }

    test("the tenant environment still travels with a held token") {
        val t = TapRunTokens.issue("x", Some("tenant-a"), 60, TapRunTokens.HeldTo(reads = Seq(salesKey)))
        assert(TapRunTokens.resolve(t).get.tenantEnvironment.contains("tenant-a"))
        TapRunTokens.revoke(t)
    }
}
