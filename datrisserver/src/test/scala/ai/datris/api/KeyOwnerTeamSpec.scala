package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.ScopeDenialFixtures
import ai.datris.incident.RecoveryKey
import ai.datris.model.User
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{APIKeyValidator, InMemoryUserDb, UserStore}
import com.google.gson.{JsonObject, JsonParser}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.JavaConverters._

/** Story: Data access ledger 2, every API key can name the person and team it
  * works for (plans/stories/api-key-owner-team.md), Acceptance,
  * `KeyOwnerTeamSpec`. Owner rulings 2026-12-14: every Decision stands as the
  * story recommends.
  *
  * The controller runs over [[KeyStoreWorld]] (an in-memory key store behind
  * `SecretMapStore.backendOverride`; no Vault). Users come from an
  * [[InMemoryUserDb]] behind `UserStore.dbOverride` (no Mongo).
  *
  * Seam these tests are written against (none of it exists at 43c38872):
  * {{{
  * class KeysAPIController {
  *   // POST /api/v1/keys: body gains optional "owner" and "team" (strings);
  *   // the answer carries them when set; the stored blob carries them only when set.
  *   def issueKey(@RequestBody body: String): ResponseEntity[String]          // unchanged signature
  *
  *   // PATCH /api/v1/keys/{label}, body {owner?, team?}. Absent field: left alone;
  *   // "" or null: cleared (removed from the blob). 404 unknown label; 409 revoked
  *   // key or key with no metadata blob (message says to re-issue); 400 for the
  *   // `ui` key and RecoveryKey.Label, and for an owner that is not a user when
  *   // useUserAuth is on. Never changes capabilities, keyId or the key value.
  *   @PatchMapping(path = Array("/{label}"), ...)
  *   def updateKey(@PathVariable label: String, @RequestBody body: String, request: HttpServletRequest): ResponseEntity[String]
  * }
  * object KeysAPIController {
  *   // Why (owner, team) cannot be stored, or None. Each set value must be 1-128
  *   // printable characters (after trim); an owner for which `userExists` answers
  *   // false is refused with a message naming it. The controller passes
  *   // `UserStore.find(_).isDefined` when useUserAuth is on, `_ => true` when off.
  *   private[api] def ownerTeamProblem(owner: Option[String], team: Option[String], userExists: String => Boolean): Option[String]
  *   // buildListRow adds "owner" / "team" when the blob has them.
  * }
  * }}}
  */
class KeyOwnerTeamSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var w: KeyStoreWorld = _
    private var users: InMemoryUserDb = _

    /** An invented user that exists when sign-in is on. */
    private val Dana = User("dana-quant", "h", User.RoleEditor, "2026-12-01", "2026-12-01", null)
    private val Lee = User("lee-research", "h", User.RoleViewer, "2026-12-01", "2026-12-01", null)

    override def beforeEach(): Unit = {
        super.beforeEach()
        w = new KeyStoreWorld
        w.open()
        users = new InMemoryUserDb
        users.put(Dana)
        users.put(Lee)
        UserStore.dbOverride = users
        APIKeyValidator.invalidateCache()
    }

    override def afterEach(): Unit =
        try {
            w.close()
            UserStore.dbOverride = null
            APIKeyValidator.invalidateCache()
        } finally super.afterEach()

    // ---------------------------------------------------------------- helpers

    private val RecoveryValue = "recovery-value-000000000000000000000000000000000000000000000005"
    private val RecoveryMeta =
        """{"capabilities":["incident:read"],"createdAt":"2026-12-01","createdBy":"system","revoked":false,"keyId":"k_000000000005"}"""

    /** seedKeys plus the recovery agent's key with its own blob. */
    private def seed(): Unit = {
        w.seedKeys()
        w.fake.seed(w.ApiKeys, w.fake.get(w.ApiKeys).get + (RecoveryKey.Label -> RecoveryValue))
        w.fake.seed(w.Metadata, w.fake.get(w.Metadata).get + (RecoveryKey.Label -> RecoveryMeta))
        w.install()
    }

    private def signInOn(): Unit = ScopeDenialFixtures.install(w.env.copy(useUserAuth = true, userTableName = "test-user"))

    private def q(s: String): String = "\"" + s + "\""

    private def issueBody(label: String, caps: Seq[String], extra: String = ""): String =
        "{\"label\":" + q(label) + ",\"capabilities\":[" + caps.map(q).mkString(",") + "]" + extra + "}"

    private def issue(label: String, extra: String, caps: Seq[String] = Seq("pipeline:read")): ResponseEntity[String] = {
        w.install()
        w.keys.issueKey(issueBody(label, caps, extra))
    }

    private def patch(label: String, body: String): ResponseEntity[String] = {
        w.install()
        w.keys.updateKey(label, body, ScopeDenialFixtures.request(null, "PATCH", "/api/v1/keys/" + label)._1)
    }

    private def blob(label: String): JsonObject =
        JsonParser.parseString(w.fake.get(w.Metadata).get(label)).getAsJsonObject

    private def str(o: JsonObject, k: String): Option[String] =
        if (o.has(k) && !o.get(k).isJsonNull) Some(o.get(k).getAsString) else None

    private def caps(o: JsonObject): List[String] = o.getAsJsonArray("capabilities").asScala.map(_.getAsString).toList

    private def body(r: ResponseEntity[String]): JsonObject = JsonParser.parseString(r.getBody).getAsJsonObject

    private def listRow(label: String): JsonObject = {
        w.install()
        val r = w.list()
        assert(w.status(r) == 200, r.getBody)
        body(r).getAsJsonArray("keys").asScala.map(_.getAsJsonObject).find(o => str(o, "label").contains(label))
            .getOrElse(fail("no list row for " + label + ": " + r.getBody))
    }

    // ------------------------------------------------------------ bullet 1

    test("issue with owner and team stores both and returns both") {
        seed()
        val r = issue("ledger-agent", ",\"owner\":\"dana-quant\",\"team\":\"research\"")
        assert(w.status(r) == 200, r.getBody)
        val answer = body(r)
        assert(str(answer, "owner").contains("dana-quant"), r.getBody)
        assert(str(answer, "team").contains("research"), r.getBody)

        val stored = blob("ledger-agent")
        assert(str(stored, "owner").contains("dana-quant"), stored)
        assert(str(stored, "team").contains("research"), stored)
        assert(caps(stored) == List("pipeline:read"), stored)
        assert(str(stored, "keyId") == str(answer, "keyId"), "the blob and the answer name the same key")

        // Both show in the Keys list.
        val row = listRow("ledger-agent")
        assert(str(row, "owner").contains("dana-quant"), row)
        assert(str(row, "team").contains("research"), row)
        val pure = KeysAPIController.buildListRow("ledger-agent", Some(w.fake.get(w.Metadata).get("ledger-agent")))
        assert(str(pure, "owner").contains("dana-quant") && str(pure, "team").contains("research"), pure)
    }

    test("issue with only a team stores the team and no owner field") {
        seed()
        val r = issue("team-only", ",\"team\":\"risk\"")
        assert(w.status(r) == 200, r.getBody)
        val stored = blob("team-only")
        assert(str(stored, "team").contains("risk"), stored)
        assert(!stored.has("owner"), stored)
    }

    // ------------------------------------------------------------ bullet 2

    test("issue with neither stores a blob without the fields (byte-compatible with today's)") {
        seed()
        val r = issue("plain-agent", "")
        assert(w.status(r) == 200, r.getBody)
        val raw = w.fake.get(w.Metadata).get("plain-agent")
        val o = JsonParser.parseString(raw).getAsJsonObject
        assert(o.keySet().asScala.toSet == Set("capabilities", "createdAt", "createdBy", "revoked", "keyId"), raw)
        // Today's exact serialisation (buildMetadataJson field order, Gson, no spaces).
        val expected = "{\"capabilities\":[\"pipeline:read\"],\"createdAt\":" + q(o.get("createdAt").getAsString) +
            ",\"createdBy\":" + q(o.get("createdBy").getAsString) + ",\"revoked\":false,\"keyId\":" + q(o.get("keyId").getAsString) + "}"
        assert(raw == expected)
        val answer = body(r)
        assert(!answer.has("owner") && !answer.has("team"), r.getBody)
        val row = listRow("plain-agent")
        assert(!row.has("owner") && !row.has("team"), row)
    }

    // ------------------------------------------------------------ bullet 3

    test("owner that is not a user is refused when user sign-in is on, accepted when it is off") {
        // On: refused before any write, with a message naming the value.
        seed()
        signInOn()
        val before = w.fake.snapshot
        val refused = issue("ghost-owned", ",\"owner\":\"no-such-person\",\"team\":\"research\"")
        assert(w.status(refused) == 400, refused.getBody)
        assert(Option(w.error(refused)).exists(_.contains("no-such-person")), refused.getBody)
        assert(w.fake.snapshot == before, "a refused issue writes nothing")

        // On: an existing user is accepted.
        val ok = issue("dana-owned", ",\"owner\":\"dana-quant\"")
        assert(w.status(ok) == 200, ok.getBody)
        assert(str(blob("dana-owned"), "owner").contains("dana-quant"))

        // On: PATCH holds to the same rule.
        val beforePatch = w.fake.snapshot
        val p = patch("scoped", "{\"owner\":\"no-such-person\"}")
        assert(w.status(p) == 400, p.getBody)
        assert(Option(w.error(p)).exists(_.contains("no-such-person")), p.getBody)
        assert(w.fake.snapshot == beforePatch, "a refused patch writes nothing")
        assert(w.status(patch("scoped", "{\"owner\":\"lee-research\"}")) == 200)
        assert(str(blob("scoped"), "owner").contains("lee-research"))

        // Off: any 1-128 printable characters are accepted as the owner.
        ScopeDenialFixtures.install(w.env)
        val off = issue("free-owned", ",\"owner\":\"no-such-person\"")
        assert(w.status(off) == 200, off.getBody)
        assert(str(blob("free-owned"), "owner").contains("no-such-person"))
    }

    test("ownerTeamProblem: lengths, printable characters, and the user check") {
        val anyone: String => Boolean = _ => true
        val nobody: String => Boolean = _ => false
        assert(KeysAPIController.ownerTeamProblem(None, None, nobody).isEmpty, "neither set: nothing to check")
        assert(KeysAPIController.ownerTeamProblem(Some("dana-quant"), Some("research"), anyone).isEmpty)
        assert(KeysAPIController.ownerTeamProblem(Some("x" * 128), Some("y" * 128), anyone).isEmpty, "128 characters is allowed")
        assert(KeysAPIController.ownerTeamProblem(Some("x" * 129), None, anyone).isDefined, "owner over 128")
        assert(KeysAPIController.ownerTeamProblem(None, Some("y" * 129), anyone).isDefined, "team over 128")
        assert(KeysAPIController.ownerTeamProblem(Some("bad\u0007owner"), None, anyone).isDefined, "a control character in the owner")
        assert(KeysAPIController.ownerTeamProblem(None, Some("bad\nteam"), anyone).isDefined, "a newline in the team")
        val p = KeysAPIController.ownerTeamProblem(Some("no-such-person"), None, nobody)
        assert(p.exists(_.contains("no-such-person")), p)
        assert(KeysAPIController.ownerTeamProblem(None, Some("Risk Desk"), nobody).isEmpty, "team is free text: never checked against users")
    }

    // ------------------------------------------------------------ bullet 4

    test("patch sets, changes and clears each field independently and leaves capabilities and keyId alone") {
        seed()
        val original = blob("scoped")
        val value = w.fake.get(w.ApiKeys).get("scoped")

        def unchanged(step: String): JsonObject = {
            val b = blob("scoped")
            assert(caps(b) == caps(original), step + ": capabilities changed: " + b)
            assert(str(b, "keyId") == str(original, "keyId"), step + ": keyId changed: " + b)
            assert(str(b, "createdAt") == str(original, "createdAt") && str(b, "createdBy") == str(original, "createdBy"), step + ": " + b)
            assert(!b.get("revoked").getAsBoolean, step + ": revoked")
            assert(w.fake.get(w.ApiKeys).get("scoped") == value, step + ": the key value changed")
            b
        }

        assert(w.status(patch("scoped", "{\"owner\":\"dana-quant\"}")) == 200)
        var b = unchanged("set owner")
        assert(str(b, "owner").contains("dana-quant") && !b.has("team"), b)

        assert(w.status(patch("scoped", "{\"team\":\"research\"}")) == 200)
        b = unchanged("set team")
        assert(str(b, "owner").contains("dana-quant"), "an absent owner is left alone: " + b)
        assert(str(b, "team").contains("research"), b)

        assert(w.status(patch("scoped", "{\"team\":\"  risk  \"}")) == 200)
        b = unchanged("change team")
        assert(str(b, "team").contains("risk"), "team is trimmed: " + b)
        assert(str(b, "owner").contains("dana-quant"), b)

        assert(w.status(patch("scoped", "{\"owner\":\"\"}")) == 200)
        b = unchanged("clear owner with empty string")
        assert(!b.has("owner"), b)
        assert(str(b, "team").contains("risk"), b)

        assert(w.status(patch("scoped", "{\"owner\":\"lee-research\"}")) == 200)
        assert(w.status(patch("scoped", "{\"team\":null}")) == 200)
        b = unchanged("clear team with null")
        assert(!b.has("team"), b)
        assert(str(b, "owner").contains("lee-research"), b)

        // A body that also names capabilities never changes them.
        patch("scoped", "{\"team\":\"ops\",\"capabilities\":[\"*:*\"]}")
        unchanged("capabilities in the body")

        // The list shows the current values.
        val row = listRow("scoped")
        assert(str(row, "owner").contains("lee-research"), row)
    }

    // ------------------------------------------------------------ bullet 5

    test("patch of an unknown label is 404; of a revoked key or a key with no metadata is 409") {
        seed()
        val before = w.fake.snapshot

        val unknown = patch("never-issued", "{\"team\":\"research\"}")
        assert(w.status(unknown) == 404, unknown.getBody)

        val revoked = patch("revoked", "{\"team\":\"research\"}")
        assert(w.status(revoked) == 409, revoked.getBody)

        val legacy = patch("legacy", "{\"team\":\"research\"}")
        assert(w.status(legacy) == 409, legacy.getBody)
        assert(Option(w.error(legacy)).exists(m => m.toLowerCase.matches("(?s).*re-?issue.*")), "the 409 says to re-issue: " + legacy.getBody)

        assert(w.fake.snapshot == before, "none of them wrote anything")
        assert(!w.fake.get(w.Metadata).get.contains("legacy"), "a legacy key is not given a blob")
    }

    // ------------------------------------------------------------ bullet 6

    test("revoke keeps owner and team in the blob") {
        seed()
        val owned =
            """{"capabilities":["pipeline:read"],"createdAt":"2026-12-01","createdBy":"ops-lead","revoked":false,"keyId":"k_000000000009","owner":"dana-quant","team":"research"}"""
        w.fake.seed(w.ApiKeys, w.fake.get(w.ApiKeys).get + ("owned" -> "owned-value-000000000000000000000000000000000000000000000000009"))
        w.fake.seed(w.Metadata, w.fake.get(w.Metadata).get + ("owned" -> owned))
        w.install()
        val r = w.revoke("owned")
        assert(w.status(r) == 200, r.getBody)
        val b = blob("owned")
        assert(b.get("revoked").getAsBoolean, b)
        assert(str(b, "owner").contains("dana-quant"), "revoke dropped the owner: " + b)
        assert(str(b, "team").contains("research"), "revoke dropped the team: " + b)
        assert(str(b, "keyId").contains("k_000000000009") && caps(b) == List("pipeline:read"), b)

        // Issued through the controller, then revoked.
        assert(w.status(issue("short-lived", ",\"owner\":\"lee-research\",\"team\":\"risk\"")) == 200)
        w.install()
        assert(w.status(w.revoke("short-lived")) == 200)
        val s = blob("short-lived")
        assert(s.get("revoked").getAsBoolean && str(s, "owner").contains("lee-research") && str(s, "team").contains("risk"), s)
    }

    // ------------------------------------------------------------ bullet 7

    test("the ui key and the recovery key refuse an owner") {
        seed()
        val before = w.fake.snapshot
        for (label <- Seq("ui", RecoveryKey.Label); field <- Seq("owner", "team")) {
            val value = if (field == "owner") "dana-quant" else "research"
            val r = patch(label, "{" + q(field) + ":" + q(value) + "}")
            assert(w.status(r) == 400, label + " " + field + ": " + r.getBody)
            assert(Option(w.error(r)).exists(_.nonEmpty), r.getBody)
        }
        assert(w.fake.snapshot == before, "nothing written for a reserved key")
        assert(!blob("ui").has("owner") && !blob(RecoveryKey.Label).has("owner"))
    }
}
