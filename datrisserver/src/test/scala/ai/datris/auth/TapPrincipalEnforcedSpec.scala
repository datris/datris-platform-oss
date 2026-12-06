package ai.datris.auth

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{Capability, DatrisEnvironment, ResolvedKey, User}
import ai.datris.util.APIKeyValidator
import ai.datris.util.InMemoryUserDb.grants
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

/** Story: A tap run reads and feeds only what the people behind the tap may
  * read and feed (enforcement), plans/stories/tap-runs-hold-owner-scope-enforced.md,
  * Step 4, Acceptance bullet 8 (`TapPrincipalSpec`; kept in its own file so
  * R's pins in TapPrincipalSpec stay unedited): the bare-name, shared-name,
  * deleted-author and reserved-label cases resolve as decided (owner ruling
  * 2026-12-01: E6 b and d, E7 b).
  *
  * NOTE for the lead: E6 (d) and the lookup half of E7 (b) are marked
  * "report change" in the story, and the story's own precondition says such
  * a rule waits a further release unless the report change shipped first.
  * None of them is in v1.62.0-v1.64.0 (TapOwnerScopeScan and TapPrincipal
  * are byte-identical to v1.62.0). These specs encode the ruling as given;
  * drop the marked tests if the lead defers those rules.
  *
  * Last editor (a version author, as `VersionActor` stamps it): `session:<u>`
  * is that user; a bare name is a user if one exists, a key label if a
  * non-revoked key has it, BOTH when both exist (E6 b: both must allow each
  * read); `system`, `agent`, null and blank name no identity (Nil); a name
  * that is neither a user nor a current key, and `session:<deleted user>`,
  * is [[TapPrincipal.Unresolved]] (E6 d: reads held to the tap's own catalog).
  *
  * Reserved labels (E7 b, lookup half): with API keys on, an owner or editor
  * label `anonymous`, `system` or `agent` resolves through the key store
  * first when a non-revoked key of that name exists, falling back to what it
  * resolves to today. With API keys off nothing is looked up.
  *
  * Pinned seam (does not exist at 24ce3e09):
  * {{{
  * object TapPrincipal {
  *   /** The identities a version author stands for today. Pure; either read may throw, and the throw propagates.
  *     * Keys on/off is read from DatrisEnvironment.values.useApiKeys, as resolveWith does for E7. */
  *   def editorWith(author: String, findUser: String => Option[User], keyByLabel: String => Option[ResolvedKey]): List[Resolution]
  * }
  * }}}
  * `resolveWith` keeps its signature; E7 reads `DatrisEnvironment.values.useApiKeys`.
  */
class TapPrincipalEnforcedSpec extends AnyFunSuite with BeforeAndAfterEach {

    import TapPrincipal.{Full, Resolved, Unresolved}

    private var saved: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        ScopeDenialFixtures.install(ScopeDenialFixtures.auditEnv()) // useApiKeys = true
    }

    override def afterEach(): Unit = ScopeDenialFixtures.install(saved)

    private def keysOff(): Unit = ScopeDenialFixtures.install(ScopeDenialFixtures.auditEnv().copy(useApiKeys = false))

    private def key(label: String, caps: String*): ResolvedKey =
        ResolvedKey(None, label, Capability.parseList(caps), isLegacyFullAccess = false, keyId = Some("k_" + label))

    private val shared = User("shared", "h", User.RoleEditor, null, null, null)
    private val sharedKey = key("shared", "pipeline:read", "tap:read", "tap:update") // lacks every query
    private val rita = User("rita", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))
    private val builder = key("builder", "pipeline:read", "tap:read", "tap:update")
    private val anonymousKey = key("anonymous", "pipeline:read", "tap:read", "tap:create")
    private val systemKey = key("system", "pipeline:read", "tap:read", "tap:update")

    private val users: Map[String, User] = Seq(shared, rita).map(u => u.username -> u).toMap
    private val keys: Map[String, ResolvedKey] = Seq(sharedKey, builder, anonymousKey, systemKey).map(k => k.label -> k).toMap
    private val noKeys: Map[String, ResolvedKey] = Map("shared" -> sharedKey, "builder" -> builder)

    private val findUser: String => Option[User] = n => users.get(n)
    private def keyIn(ks: Map[String, ResolvedKey]): String => Option[ResolvedKey] = l => ks.get(l)

    private def editor(author: String, ks: Map[String, ResolvedKey] = keys) = TapPrincipal.editorWith(author, findUser, keyIn(ks))

    private val noUserRead: String => Option[User] = n => throw new AssertionError("no user read expected for " + n)
    private val noKeyRead: String => Option[ResolvedKey] = n => throw new AssertionError("no key read expected for " + n)

    // ================================================================ E6: last editor

    test("a session author resolves to that user; a bare name of a user only, to that user; of a key only, to that key") {
        assert(editor("session:rita") == List(Resolved(APIKeyValidator.resolveFromSession(rita))))
        assert(editor("rita") == List(Resolved(APIKeyValidator.resolveFromSession(rita))))
        assert(editor("builder") == List(Resolved(builder)))
    }

    test("E6 (b): a bare name shared by a user and a non-revoked key resolves to both") {
        val r = editor("shared")
        assert(r.toSet == Set(Resolved(APIKeyValidator.resolveFromSession(shared)), Resolved(sharedKey)), r.toString)
    }

    test("E6 (b): when the key of that name is revoked or unknown, the bare name is the user only") {
        assert(editor("shared", keys - "shared") == List(Resolved(APIKeyValidator.resolveFromSession(shared))))
    }

    test("E6 (d): a deleted author (no user, no current key of that name) and a deleted session user are unresolved") {
        assert(editor("gone-agent") == List(Unresolved))
        assert(editor("session:gone-user") == List(Unresolved))
    }

    test("pin: system, agent, null and blank name no identity, with no store read") {
        for (a <- Seq("system", "agent", null, "", "  ")) {
            keysOff()
            assert(TapPrincipal.editorWith(a, noUserRead, noKeyRead) == Nil, String.valueOf(a))
        }
    }

    test("a store failure while resolving an author throws, never 'no identity' and never unresolved") {
        intercept[Exception](TapPrincipal.editorWith("builder", findUser, _ => throw new IllegalStateException("vault down")))
        intercept[Exception](TapPrincipal.editorWith("rita", _ => throw new IllegalStateException("mongo down"), keyIn(keys)))
    }

    // ================================================================ E7: reserved labels, keys on

    test("E7 (b): with API keys on, an owner labelled anonymous resolves to the non-revoked key of that name when one exists") {
        assert(TapPrincipal.resolveWith("anonymous", findUser, keyIn(keys)) == Resolved(anonymousKey))
    }

    test("E7 (b): with API keys on and no key of that name, anonymous falls back to full access") {
        assert(TapPrincipal.resolveWith("anonymous", findUser, keyIn(noKeys)) == Full)
    }

    test("E7 (b): with API keys on, an editor labelled system or agent resolves to the key of that name when one exists") {
        assert(editor("system") == List(Resolved(systemKey)))
        assert(editor("agent") == Nil, "no key named agent: no identity, as today")
    }

    test("pin (E7): with API keys off, anonymous is full access and system or agent name no identity, with no key read") {
        keysOff()
        assert(TapPrincipal.resolveWith("anonymous", noUserRead, noKeyRead) == Full)
        assert(TapPrincipal.editorWith("system", noUserRead, noKeyRead) == Nil)
    }

    test("pin: the platform's own key and the recovery key stay full access with no store read (not touched by E7)") {
        for (l <- Seq(ai.datris.audit.AuditActor.UiKeyLabel, ai.datris.incident.RecoveryKey.Label))
            assert(TapPrincipal.resolveWith(l, noUserRead, noKeyRead) == Full, l)
    }
}
