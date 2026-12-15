package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.time.Instant

/** plans/stories/access-ledger-api-mcp-ui.md, review round 1, finding 4:
  * facets are cached 60 seconds per tenant environment and collection, as
  * the audit log's are; a failed read is not cached. */
class AccessLedgerFacetsCacheSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {
    import LedgerReadFake._

    private var store: LedgerReadFake = _

    override def beforeEach(): Unit = {
        GlobalStateFixture.installEnv(LedgerFixtures.env(on = true))
        store = new LedgerReadFake
        AccessLedger.collectionOverride = (_: String) => store.collection
        AccessLedger.active = true
    }

    private def distincts: Int = store.calls.count(_.startsWith("distinct"))

    test("a second facets read within the window does not read the store, and returns the same lists") {
        store.add(record(Instant.now().minusSeconds(60), keyActor("agent-one"), Nil, keyOwner = Some("ann")))
        val first = AccessLedgerIO.facets()
        val reads = distincts
        assert(reads >= 5, store.calls)
        val second = AccessLedgerIO.facets()
        assert(distincts == reads, "served from the cache: " + store.calls)
        assert(second == first)
        // a caller changing the answer does not change the cache
        second.remove("actors")
        assert(AccessLedgerIO.facets().has("actors"))
    }

    test("another environment's ledger is a separate entry") {
        AccessLedgerIO.facets()
        val reads = distincts
        GlobalStateFixture.installEnv(LedgerFixtures.env(on = true).copy(environment = "other-tenant"))
        AccessLedgerIO.facets()
        assert(distincts > reads, "a different tenant reads its own collection")
        assert(AccessLedgerIO.facetCache.size == 2)
    }

    test("a failed read is not cached") {
        val failing = java.lang.reflect.Proxy
            .newProxyInstance(
                getClass.getClassLoader,
                Array(classOf[com.mongodb.client.MongoCollection[_]]),
                (_: Any, m: java.lang.reflect.Method, _: Array[AnyRef]) =>
                    if (m.getName == "toString") "failing" else throw new com.mongodb.MongoExecutionTimeoutException(50, "operation exceeded time limit")
            )
            .asInstanceOf[com.mongodb.client.MongoCollection[org.bson.Document]]
        AccessLedger.collectionOverride = (_: String) => failing
        intercept[Exception](AccessLedgerIO.facets())
        assert(AccessLedgerIO.facetCache.isEmpty)
    }
}
