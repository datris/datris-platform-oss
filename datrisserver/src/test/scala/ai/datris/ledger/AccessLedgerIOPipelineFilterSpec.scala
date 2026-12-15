package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import org.bson.Document
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.time.Instant

/** Lead ruling on plans/stories/access-ledger-api-mcp-ui.md: the `pipeline`
  * filter matches a record whose top-level `pipeline` equals it OR one of
  * whose datasets lists it in `datasets[].pipelines`, both by equality.
  * AccessLedgerIOSpec covers the top-level half; this covers the other. */
class AccessLedgerIOPipelineFilterSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    import LedgerReadFake._

    private var store: LedgerReadFake = _

    override def beforeEach(): Unit = {
        GlobalStateFixture.installEnv(LedgerFixtures.env(on = true))
        store = new LedgerReadFake
        AccessLedger.collectionOverride = (_: String) => store.collection
        AccessLedger.active = true
    }

    private val T0 = Instant.parse("2026-12-10T10:00:00Z")
    private def at(min: Int): Instant = T0.plusSeconds(60L * min)

    private def labels(q: AccessLedgerIO.Query): List[String] =
        AccessLedgerIO.query(q).entries.map(_.get("actor", classOf[Document]).getString("label"))

    private def seed(): Unit = {
        // named the pipeline itself
        store.add(record(at(0), keyActor("by-name"), Seq(exact("dataset:objectstore:datris.orders", "orders")), pipeline = Some("orders")))
        // raw SQL over a table the pipeline writes: no top-level pipeline
        store.add(
            record(
                at(1),
                keyActor("by-dataset"),
                Seq(exact("dataset:postgres:datris.public.orders", "orders", "orders_backfill")),
                route = "POST /api/v1/query/postgres",
                access = "query:postgres"
            )
        )
        // a different pipeline whose name contains the filter
        store.add(record(at(2), keyActor("other"), Seq(exact("dataset:objectstore:datris.orders_v2", "orders_v2")), pipeline = Some("orders_v2")))
        // no pipeline anywhere
        store.add(record(at(3), keyActor("none"), Nil, route = "POST /api/v1/query/postgres", access = "query:postgres"))
    }

    test("pipeline matches the record's pipeline or a pipeline that writes one of its datasets") {
        seed()
        assert(labels(AccessLedgerIO.Query(pipeline = Some("orders"))) == List("by-dataset", "by-name"))
        assert(labels(AccessLedgerIO.Query(pipeline = Some("orders_backfill"))) == List("by-dataset"))
        assert(labels(AccessLedgerIO.Query(pipeline = Some("orders_v2"))) == List("other"))
    }

    test("both halves compare for equality, never by pattern or prefix") {
        seed()
        Seq("order", "orders.*", "^orders", "ORDERS").foreach(v => assert(labels(AccessLedgerIO.Query(pipeline = Some(v))).isEmpty, v))
    }

    test("the pipeline filter combines with the others by AND") {
        seed()
        assert(labels(AccessLedgerIO.Query(pipeline = Some("orders"), actor = Some("by-dataset"))) == List("by-dataset"))
        assert(labels(AccessLedgerIO.Query(pipeline = Some("orders"), accessType = Some("search"))).isEmpty)
    }
}
