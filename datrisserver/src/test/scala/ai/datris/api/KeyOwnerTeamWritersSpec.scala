package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditLog
import ai.datris.auth.{CapabilityRoutes, MCPToolRoutes, RouteCheck, ScopeDenialFixtures}
import ai.datris.incident.RecoveryKey
import ai.datris.model.User
import ai.datris.policy.PolicyRoutes
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{APIKeyValidator, CatalogOps, InMemoryUserDb, UserStore}
import com.google.gson.{JsonObject, JsonParser}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.JavaConverters._

/** Story: Data access ledger 2, every API key can name the person and team it
  * works for (plans/stories/api-key-owner-team.md). The implementer's own
  * cases beside the tester's KeyOwnerTeamSpec:
  *
  *  - the `key / update` audit metadata `{owner, team, previousOwner, previousTeam}`;
  *  - every other writer of `{env}/api-key-metadata` keeps the two fields
  *    (rotate does not touch the blob; the recovery key's capability grant
  *    edits the parsed blob; catalog rename only reads it);
  *  - the PATCH route is classified like DELETE and rotate (skip-class for
  *    the capability table and policy, reachable by no MCP tool);
  *  - (owner and team never change what a key may do: APIKeyValidatorSpec
  *    and RoleGateSpec);
  *  - the PATCH body rules (only owner and team, strings only, unchanged
  *    patch writes nothing, owner spelt as the user store spells it). */
class KeyOwnerTeamWritersSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var w: KeyStoreWorld = _
    private var users: InMemoryUserDb = _

    override def beforeEach(): Unit = {
        super.beforeEach()
        w = new KeyStoreWorld
        w.open()
        users = new InMemoryUserDb
        users.put(User("dana-quant", "h", User.RoleEditor, "2026-12-01", "2026-12-01", null))
        users.put(User("lee-research", "h", User.RoleViewer, "2026-12-01", "2026-12-01", null))
        UserStore.dbOverride = users
        APIKeyValidator.invalidateCache()
    }

    override def afterEach(): Unit =
        try {
            w.close()
            UserStore.dbOverride = null
            APIKeyValidator.invalidateCache()
        } finally super.afterEach()

    private val OwnedValue = "owned-value-000000000000000000000000000000000000000000000000009"
    private val OwnedMeta =
        """{"capabilities":["pipeline:read"],"createdAt":"2026-12-01","createdBy":"ops-lead","revoked":false,"keyId":"k_000000000009","owner":"dana-quant","team":"research"}"""

    private def seedOwned(): Unit = {
        w.seedKeys()
        w.fake.seed(w.ApiKeys, w.fake.get(w.ApiKeys).get + ("owned" -> OwnedValue))
        w.fake.seed(w.Metadata, w.fake.get(w.Metadata).get + ("owned" -> OwnedMeta))
        w.install()
    }

    private def patchWith(label: String, body: String): (ResponseEntity[String], scala.collection.mutable.Map[String, AnyRef]) = {
        w.install()
        val (req, attrs) = ScopeDenialFixtures.request(null, "PATCH", "/api/v1/keys/" + label)
        (w.keys.updateKey(label, body, req), attrs)
    }

    private def blob(label: String): JsonObject = JsonParser.parseString(w.fake.get(w.Metadata).get(label)).getAsJsonObject

    private def str(o: JsonObject, k: String): Option[String] =
        if (o.has(k) && !o.get(k).isJsonNull) Some(o.get(k).getAsString) else None

    // ------------------------------------------------------------- audit

    test("the PATCH audit metadata carries owner, team, previousOwner and previousTeam") {
        seedOwned()
        val (r, attrs) = patchWith("owned", "{\"team\":\"risk\",\"owner\":\"\"}")
        assert(w.status(r) == 200, r.getBody)
        val md = attrs.get(AuditLog.MetadataAttr).collect { case o: JsonObject => o }.getOrElse(fail("no audit metadata: " + attrs))
        assert(md.keySet().asScala.toSet == Set("owner", "team", "previousOwner", "previousTeam"), md)
        assert(md.get("owner").isJsonNull, "a cleared owner is null: " + md)
        assert(md.get("team").getAsString == "risk", md)
        assert(md.get("previousOwner").getAsString == "dana-quant", md)
        assert(md.get("previousTeam").getAsString == "research", md)
        // The redaction the audit log applies keeps all four.
        assert(AuditLog.redact(md) == md)

        // A first owner on a key that had neither: the previous values are null.
        val (r2, attrs2) = patchWith("scoped", "{\"owner\":\"lee-research\"}")
        assert(w.status(r2) == 200, r2.getBody)
        val md2 = attrs2(AuditLog.MetadataAttr).asInstanceOf[JsonObject]
        assert(md2.get("owner").getAsString == "lee-research" && md2.get("team").isJsonNull, md2)
        assert(md2.get("previousOwner").isJsonNull && md2.get("previousTeam").isJsonNull, md2)

        // A refused patch leaves no metadata to record.
        val (refused, attrs3) = patchWith("revoked", "{\"team\":\"risk\"}")
        assert(w.status(refused) == 409, refused.getBody)
        assert(!attrs3.contains(AuditLog.MetadataAttr), attrs3)
    }

    // ------------------------------------------------- the other writers

    test("rotate keeps the blob, owner and team included") {
        seedOwned()
        val before = w.fake.get(w.Metadata).get("owned")
        val r = w.rotate("owned")
        assert(w.status(r) == 200, r.getBody)
        assert(w.fake.get(w.Metadata).get("owned") == before)
        assert(w.fake.get(w.ApiKeys).get("owned") != OwnedValue, "the value was rotated")
    }

    test("the recovery key's capability grant keeps owner and team on its blob") {
        // keys on, so RecoveryKey.ensure() acts; the stored blob lacks one of
        // RecoveryKey.Capabilities and carries owner/team (written by hand).
        ScopeDenialFixtures.install(w.env.copy(useApiKeys = true))
        w.seedKeys()
        val partial = RecoveryKey.Capabilities.dropRight(1)
        val meta =
            "{\"capabilities\":[" + partial.map("\"" + _ + "\"").mkString(",") +
                "],\"createdAt\":\"2026-12-01\",\"createdBy\":\"system:recovery-agent\",\"revoked\":false,\"keyId\":\"k_000000000005\",\"owner\":\"dana-quant\",\"team\":\"research\"}"
        w.fake.seed(w.ApiKeys, w.fake.get(w.ApiKeys).get + (RecoveryKey.Label -> "recovery-value-0000000000000000000000000000000000000000000005"))
        w.fake.seed(w.Metadata, w.fake.get(w.Metadata).get + (RecoveryKey.Label -> meta))
        w.install()
        RecoveryKey.ensure()
        val b = blob(RecoveryKey.Label)
        assert(b.getAsJsonArray("capabilities").asScala.map(_.getAsString).toList == RecoveryKey.Capabilities.toList, b)
        assert(str(b, "owner").contains("dana-quant") && str(b, "team").contains("research"), "the grant dropped a field: " + b)
        assert(str(b, "keyId").contains("k_000000000005"), b)
    }

    test("catalog rename only reads the blob: a key with owner and team is still listed as affected") {
        val metadata = Map(
            "owned" -> """{"capabilities":["pipeline:read:catalog=Sales"],"revoked":false,"keyId":"k_1","owner":"dana-quant","team":"research"}""",
            "plain" -> """{"capabilities":["pipeline:read:catalog=Sales"],"revoked":false,"keyId":"k_2"}"""
        )
        assert(CatalogOps.affectedKeys(metadata, "Sales") == Seq("owned", "plain"))
        val text = ai.datris.ledger.LedgerFixtures.read(ai.datris.ledger.LedgerFixtures.mainScala.resolve("api/CatalogAPIController.scala"))
        // The only use of the metadata secret there is the affectedKeys read.
        assert("api-key-metadata".r.findAllMatchIn(text).size == 1, "CatalogAPIController gained another api-key-metadata use")
        assert(!text.contains("SecretMapStore.write"), "CatalogAPIController writes a key secret")
    }

    // ------------------------------------------------ route classification

    test("PATCH /keys/{label} is classified like DELETE and rotate: skip-class, no policy action, no MCP tool") {
        val patch = CapabilityRoutes.lookup("PATCH", "/api/v1/keys/sample")
        assert(patch == RouteCheck.Skip, patch)
        assert(patch == CapabilityRoutes.lookup("DELETE", "/api/v1/keys/sample"))
        assert(patch == CapabilityRoutes.lookup("POST", "/api/v1/keys/sample/rotate"))
        assert(PolicyRoutes.actionKey("PATCH", "/api/v1/keys/sample").isEmpty)
        assert(PolicyRoutes.actionKey("DELETE", "/api/v1/keys/sample").isEmpty)
        val keyTools = MCPToolRoutes.tools.collect { case (n, MCPToolRoutes.Mapped(_, p)) if p.startsWith("/api/v1/keys") => n }
        assert(keyTools.isEmpty, keyTools)
        // The controller-level role gate covers the new method.
        val gate = classOf[KeysAPIController].getAnnotation(classOf[ai.datris.config.RequiresRole])
        assert(gate != null && gate.value().toSeq == Seq("admin"))
        val m = classOf[KeysAPIController].getMethods.find(_.getName == "updateKey").get
        assert(m.getAnnotation(classOf[ai.datris.config.RequiresRole]) == null, "no method-level override loosens the class gate")
    }

    // ------------------------------------------------------ body rules

    test("PATCH refuses fields other than owner and team, non-string values and a body with neither, writing nothing") {
        seedOwned()
        val before = w.fake.snapshot
        for (
            body <- Seq(
                "{\"team\":\"ops\",\"capabilities\":[\"*:*\"]}",
                "{\"keyId\":\"k_x\"}",
                "{\"owner\":42}",
                "{\"team\":[\"a\"]}",
                "{}",
                "[]",
                "not json",
                "",
                "{\"owner\":\"bad\u0007owner\"}",
                "{\"team\":\"" + ("t" * 129) + "\"}"
            )
        ) {
            val (r, _) = patchWith("owned", body)
            assert(w.status(r) == 400, body + " -> " + r.getBody)
            assert(Option(w.error(r)).exists(_.nonEmpty), r.getBody)
        }
        assert(w.fake.snapshot == before)
    }

    test("a patch that changes nothing writes nothing and answers the row") {
        seedOwned()
        val (r, _) = patchWith("owned", "{\"owner\":\"dana-quant\",\"team\":\" research \"}")
        assert(w.status(r) == 200, r.getBody)
        assert(w.fake.attemptsTo(w.Metadata).isEmpty, "unchanged blob rewritten")
        val row = JsonParser.parseString(r.getBody).getAsJsonObject
        assert(str(row, "owner").contains("dana-quant") && str(row, "team").contains("research") && str(row, "keyId").contains("k_000000000009"), row)
        assert(!row.has("value"), "the key value is never answered")
    }

    test("with user sign-in on, the owner is stored as the user store spells the username") {
        seedOwned()
        ScopeDenialFixtures.install(w.env.copy(useUserAuth = true, userTableName = "test-user"))
        val (r, _) = patchWith("scoped", "{\"owner\":\"Dana-Quant\"}")
        assert(w.status(r) == 200, r.getBody)
        assert(str(blob("scoped"), "owner").contains("dana-quant"), blob("scoped"))
    }

    test("issue refuses a non-string owner and an owner or team on the ui key") {
        seedOwned()
        val before = w.fake.snapshot
        val r1 = w.keys.issueKey("{\"label\":\"num-owner\",\"capabilities\":[\"pipeline:read\"],\"owner\":7}")
        assert(w.status(r1) == 400, r1.getBody)
        w.install()
        val r2 = w.keys.issueKey("{\"label\":\"ui\",\"capabilities\":[\"pipeline:read\"],\"team\":\"research\"}")
        assert(w.status(r2) == 400, r2.getBody)
        assert(w.fake.snapshot == before)
        // Blank owner and team on issue are the same as absent.
        w.install()
        val r3 = w.keys.issueKey("{\"label\":\"blank-owner\",\"capabilities\":[\"pipeline:read\"],\"owner\":\"  \",\"team\":null}")
        assert(w.status(r3) == 200, r3.getBody)
        assert(!blob("blank-owner").has("owner") && !blob("blank-owner").has("team"))
    }

    // Review round 1 (story 2): Unicode spaces at the edges are stripped and
    // the value is stored in NFC, so an all-space value clears and a name
    // spelt composed or decomposed is one value.
    test("Unicode spaces at the edges are stripped and values are stored in NFC") {
        seedOwned()
        for (blank <- Seq("\u3000", "\u2003", "\u00a0", " \u3000 \t")) {
            val (r, _) = patchWith("owned", "{\"team\":\"" + blank + "\"}")
            assert(w.status(r) == 200, r.getBody)
            assert(!blob("owned").has("team"), "an all-space team is a clear, never an invisible value: " + blob("owned"))
            w.fake.seed(w.Metadata, w.fake.get(w.Metadata).get + ("owned" -> OwnedMeta))
        }
        val (r1, _) = patchWith("owned", "{\"team\":\"research\u3000\"}")
        assert(w.status(r1) == 200 && str(blob("owned"), "team").contains("research"), blob("owned"))
        // decomposed e + combining acute -> composed U+00E9
        val (r2, _) = patchWith("owned", "{\"team\":\"Cafe\u0301 desk\u2003\"}")
        assert(w.status(r2) == 200, r2.getBody)
        assert(str(blob("owned"), "team").contains("Caf\u00e9 desk"), blob("owned"))
        // the pure check agrees
        assert(KeysAPIController.ownerTeamProblem(None, Some("\u3000"), _ => true).contains("team must not be blank"))
        // a blob written with edge spaces (by hand or an older server) reads stripped
        val row = KeysAPIController.buildListRow("x", Some("""{"capabilities":[],"revoked":false,"team":"\u3000risk\u3000","owner":"\u2003"}"""))
        assert(str(row, "team").contains("risk") && !row.has("owner"), row)
    }
}
