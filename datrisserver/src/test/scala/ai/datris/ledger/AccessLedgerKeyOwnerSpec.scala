package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditActor
import ai.datris.model.{ResolvedKey, User, UserContext}
import ai.datris.testsupport.GlobalStateFixture
import org.mockito.Mockito.when
import org.mockito.invocation.InvocationOnMock
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.mutable

/** Story: Data access ledger 2, every API key can name the person and team it
  * works for (plans/stories/api-key-owner-team.md), Acceptance, the two
  * `AccessLedgerSpec` cases and the Observable line. Kept in its own file so
  * later fixes to story 1's AccessLedgerSpec cannot conflict with it.
  *
  * Decisions 1, 7 and 8: a record of a read by an `api-key` actor carries
  * `keyOwner` / `keyTeam` from the request's ResolvedKey
  * (`ResolvedKeyAccess.fromRequest`) as it was at read time; an `assistant`
  * read carries neither (the person is `actor.username`). The audit actor
  * shape is unchanged.
  *
  * Seam (none of it exists at 43c38872):
  * {{{
  * // ai.datris.model.ResolvedKey
  * owner: Option[String] = None, team: Option[String] = None
  * // ai.datris.ledger.AccessRecord
  * keyOwner: Option[String] = None, keyTeam: Option[String] = None
  * // AccessRecord.toJson: "keyOwner" / "keyTeam" when set, left out when None
  * }}}
  */
class AccessLedgerKeyOwnerSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {
    import LedgerFixtures._

    private val sunk = mutable.ArrayBuffer[AccessRecord]()

    override def beforeEach(): Unit = {
        super.beforeEach()
        UserContext.clear()
        activate(env())
        sunk.clear()
        AccessLedger.sinkOverride = (r: AccessRecord) => sunk.synchronized { sunk += r; () }
    }

    override def afterEach(): Unit =
        try UserContext.clear()
        finally super.afterEach()

    private def captured: List[AccessRecord] = sunk.synchronized(sunk.toList)

    private val configs = Seq(objectStorePipeline("orders", catalog = "Sales"))
    private def ordersRead: ResolvedAccess = AccessLedgerRoutes.objectStore("orders", configs).copy(rowCount = Some(3L))

    private def ownedKey(owner: Option[String], team: Option[String]): ResolvedKey =
        ResolvedKey(None, "quant-agent", Nil, isLegacyFullAccess = false, keyId = Some("k_quant"), owner = owner, team = team)

    test("an api-key read carries keyOwner and keyTeam from the key at read time") {
        val before = ownedKey(Some("dana-quant"), Some("research"))
        assert(AccessLedger.record(objectStoreRequest(key = before), ordersRead, "success"))

        // The key's team is changed (PATCH); the next read carries the new team.
        val after = before.copy(team = Some("risk"))
        assert(AccessLedger.record(objectStoreRequest(key = after), ordersRead, "success"))

        val recs = captured
        assert(recs.size == 2, recs)
        val (first, second) = (recs.head, recs(1))
        assert(first.actor.actorType == "api-key", first.actor)
        assert(first.keyOwner.contains("dana-quant") && first.keyTeam.contains("research"), first)
        assert(second.keyOwner.contains("dana-quant") && second.keyTeam.contains("risk"), second)
        assert(first.keyTeam.contains("research"), "the record written before the change keeps the old team")

        val json = first.toJson
        assert(json.get("keyOwner").getAsString == "dana-quant", json)
        assert(json.get("keyTeam").getAsString == "research", json)
        assert(first.toDocument.getString("keyTeam") == "research")
        // The audit actor shape is not changed (Decision 7).
        val actor = json.getAsJsonObject("actor")
        assert(!actor.has("owner") && !actor.has("team") && !actor.has("keyOwner") && !actor.has("keyTeam"), actor)

        // A key with neither: the record has neither, and the JSON leaves them out.
        assert(AccessLedger.record(objectStoreRequest(key = ownedKey(None, None)), ordersRead, "success"))
        val plain = captured.last
        assert(plain.keyOwner.isEmpty && plain.keyTeam.isEmpty, plain)
        assert(!plain.toJson.has("keyOwner") && !plain.toJson.has("keyTeam"), plain.toJson)

        // Only a team set: only keyTeam.
        assert(AccessLedger.record(objectStoreRequest(key = ownedKey(None, Some("risk"))), ordersRead, "success"))
        val teamOnly = captured.last
        assert(teamOnly.keyOwner.isEmpty && teamOnly.keyTeam.contains("risk"), teamOnly)
    }

    test("an assistant read carries neither keyOwner nor keyTeam") {
        val person = User("lee-research", "h", User.RoleEditor, null, null, null)
        // Even a carrier key that somehow names an owner and team does not lend them to the Assistant's record.
        val carrier = ResolvedKey(None, "ui", Nil, isLegacyFullAccess = false, keyId = Some("k_ui"), owner = Some("dana-quant"), team = Some("research"))
        val r = objectStoreRequest(headers = Map(AuditActor.HeaderOnBehalfOf -> person.username), key = carrier)
        when(r.getAttribute(AuditActor.OnBehalfOfAttr)).thenAnswer((_: InvocationOnMock) => person)
        when(r.getAttribute(AuditActor.CarrierKeyLabelAttr)).thenAnswer((_: InvocationOnMock) => "ui")

        assert(AccessLedger.record(r, ordersRead, "success"))
        val rec = captured.last
        assert(rec.actor.actorType == "assistant", rec.actor)
        assert(rec.actor.username.contains("lee-research"), rec.actor)
        assert(rec.keyOwner.isEmpty && rec.keyTeam.isEmpty, rec)
        assert(!rec.toJson.has("keyOwner") && !rec.toJson.has("keyTeam"), rec.toJson)
    }
}
