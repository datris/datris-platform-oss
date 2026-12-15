package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import com.google.gson.JsonObject
import org.bson.Document
import org.bson.types.ObjectId
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.time.Instant
import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: Data access ledger 4: read it over REST, an agent tool, a UI view
  * and CSV; incident evidence uses it (plans/stories/access-ledger-api-mcp-ui.md),
  * Acceptance `AccessLedgerIOSpec`: one case per filter of Decision 2, the
  * dataset id / text rule, `flagged`, paging, `agentsThatRead`; plus the
  * adversarial filter cases the owner asked for (every value is data, never
  * a query operator or an unescaped pattern) and the filter indexes.
  *
  * Read side assumed (names from the story's Files; modelled on AuditLogIO):
  * {{{
  * object AccessLedgerIO {
  *   val DefaultLimit = 100
  *   val MaxLimit = 1000
  *   val ExportMaxRows = 50000
  *   case class Query(
  *     since: Option[Instant] = None, until: Option[Instant] = None,
  *     actor: Option[String] = None,        // actor.label, exact
  *     actorType: Option[String] = None,    // actor.type, exact
  *     keyOwner: Option[String] = None, keyTeam: Option[String] = None,   // exact
  *     dataset: Option[String] = None,      // "dataset:..." exact on datasets.datasetId, else case-insensitive literal substring
  *     pipeline: Option[String] = None,     // the record's `pipeline`, exact
  *     resolution: Option[String] = None,   // exact | not-datris | unresolved
  *     flagged: Option[Boolean] = None,
  *     accessType: Option[String] = None, outcome: Option[String] = None,
  *     limit: Int = DefaultLimit,           // clamped to 1..MaxLimit
  *     cursor: Option[String] = None)       // from Page.nextCursor
  *   case class Page(entries: List[Document], nextCursor: Option[String])
  *   def query(q: Query): Page                                         // newest first
  *   def foreachMatching(q: Query, max: Int)(f: Document => Unit): Int // newest first, at most max records
  *   def facets(): JsonObject
  *   def toPublicJson(doc: Document): JsonObject                       // `_id` as `id`, no `tsDate`
  *   def agentsThatRead(datasetIds: Seq[String], pipelines: Seq[String], since: Instant): List[String]
  * }
  * }}}
  * It reads the collection through the existing `AccessLedger.collectionOverride`
  * (see [[LedgerReadFake]]), and only with find / distinct / countDocuments. */
class AccessLedgerIOSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    import LedgerReadFake._

    private var store: LedgerReadFake = _
    private val written = mutable.ArrayBuffer[AccessRecord]()

    override def beforeEach(): Unit = {
        GlobalStateFixture.installEnv(LedgerFixtures.env(on = true))
        store = new LedgerReadFake
        AccessLedger.collectionOverride = (_: String) => store.collection
        AccessLedger.active = true
        written.clear()
        AccessLedger.sinkOverride = (r: AccessRecord) => { written.synchronized(written += r); () }
    }

    // ------------------------------------------------------------ stored records

    private val T0 = Instant.parse("2026-12-10T10:00:00Z")
    private def at(min: Int): Instant = T0.plusSeconds(60L * min)

    private val SalesOrders = "dataset:objectstore:datris.sales_orders"
    private val SalesOrdersV2 = "dataset:objectstore:datris.sales_orders_v2"
    private val Lookalike = "dataset:objectstore:datrisXsales_orders" // matches "datris.sales" only if the dot is a pattern
    private val Docs = "dataset:qdrant:docs"
    private val Customers = "dataset:objectstore:datris.customers"
    private val PgOrders = "dataset:postgres:datris.public.orders"

    /** Oldest first; the label of each is its own name in the assertions. */
    private def seed(): Unit = {
        store.add(
            record(
                at(0),
                keyActor("agent-one"),
                Seq(exact(SalesOrders, "sales_orders")),
                pipeline = Some("sales_orders"),
                keyOwner = Some("ann"),
                keyTeam = Some("risk"),
                agentSession = Some("s-1"),
                reason = Some("weekly check")
            )
        ) // r1
        store.add(
            record(
                at(1),
                keyActor("agent-two"),
                Seq(exact(SalesOrdersV2, "sales_orders_v2")),
                pipeline = Some("sales_orders_v2"),
                keyOwner = Some("raj"),
                keyTeam = Some("ops")
            )
        ) // r2
        store.add(record(
            at(2),
            assistantActor("ed"),
            Seq(exact(Docs, "docs_index")),
            route = "POST /api/v1/search/qdrant",
            access = "search:vector",
            accessType = "search"
        )) // r3
        store.add(
            record(
                at(3),
                keyActor("agent-one"),
                Seq(notDatris("postgres", "datris.public.hr_salaries")),
                route = "POST /api/v1/query/postgres",
                access = "query:postgres",
                keyOwner = Some("ann"),
                keyTeam = Some("risk")
            )
        ) // r4
        store.add(
            record(
                at(4),
                keyActor("agent-three"),
                Nil,
                route = "POST /api/v1/query/postgres",
                access = "query:postgres",
                outcome = "failure",
                unresolvedReason = Some("parse-failed")
            )
        ) // r5
        store.add(record(
            at(5),
            userActor("rhea"),
            Seq(exact(Customers, "customers"), exact(PgOrders, "orders")),
            route = "GET /api/v1/catalog/find",
            access = "metadata:read",
            accessType = "discovery"
        )) // r6
        store.add(record(at(6), keyActor("agent-two"), Seq(exact(Lookalike, "lookalike")), keyOwner = Some("raj"), keyTeam = Some("ops"))) // r7
    }

    private val Order = List("r1", "r2", "r3", "r4", "r5", "r6", "r7")

    /** The record name of a stored document, from its minute. */
    private def nameOf(d: Document): String = {
        val ts = Instant.parse(d.getString("ts"))
        "r" + ((ts.getEpochSecond - T0.getEpochSecond) / 60 + 1)
    }

    private def run(q: AccessLedgerIO.Query): List[String] = AccessLedgerIO.query(q).entries.map(nameOf)

    private def newestFirst(names: String*): List[String] = Order.filter(names.contains).reverse

    // ================================================================ one case per filter

    test("since: only records at or after it, newest first") {
        seed()
        assert(run(AccessLedgerIO.Query(since = Some(at(3)))) == newestFirst("r4", "r5", "r6", "r7"))
    }

    test("until: only records at or before it, newest first") {
        seed()
        assert(run(AccessLedgerIO.Query(until = Some(at(2)))) == newestFirst("r1", "r2", "r3"))
    }

    test("actor: the actor label, exactly (a prefix of a label matches nothing)") {
        seed()
        assert(run(AccessLedgerIO.Query(actor = Some("agent-one"))) == newestFirst("r1", "r4"))
        assert(run(AccessLedgerIO.Query(actor = Some("agent"))).isEmpty)
        assert(run(AccessLedgerIO.Query(actor = Some("AGENT-ONE"))).isEmpty)
    }

    test("actorType: the actor type") {
        seed()
        assert(run(AccessLedgerIO.Query(actorType = Some("assistant"))) == newestFirst("r3"))
        assert(run(AccessLedgerIO.Query(actorType = Some("user"))) == newestFirst("r6"))
    }

    test("keyOwner: the key owner, exactly") {
        seed()
        assert(run(AccessLedgerIO.Query(keyOwner = Some("ann"))) == newestFirst("r1", "r4"))
        assert(run(AccessLedgerIO.Query(keyOwner = Some("an"))).isEmpty)
    }

    test("keyTeam: the key team, exactly") {
        seed()
        assert(run(AccessLedgerIO.Query(keyTeam = Some("ops"))) == newestFirst("r2", "r7"))
    }

    test("dataset given as an id matches exactly, as text matches by substring") {
        seed()
        // an id: only that dataset, not the one whose id it is a prefix of
        assert(run(AccessLedgerIO.Query(dataset = Some(SalesOrders))) == newestFirst("r1"))
        // any dataset of a multi-dataset record matches it
        assert(run(AccessLedgerIO.Query(dataset = Some(PgOrders))) == newestFirst("r6"))
        // text: a case-insensitive substring of any datasetId
        assert(run(AccessLedgerIO.Query(dataset = Some("SALES_ORDERS"))) == newestFirst("r1", "r2", "r7"))
        assert(run(AccessLedgerIO.Query(dataset = Some("qdrant:docs"))) == newestFirst("r3"))
    }

    test("dataset text is a literal: a dot in it is a dot, not any character") {
        seed()
        assert(run(AccessLedgerIO.Query(dataset = Some("datris.sales"))) == newestFirst("r1", "r2"))
        assert(run(AccessLedgerIO.Query(dataset = Some(".*"))).isEmpty)
    }

    // Review round 1, finding 1: a not-datris entry has a table and no datasetId.
    test("text matches a not-datris table name") {
        seed()
        assert(run(AccessLedgerIO.Query(dataset = Some("hr_salaries"))) == newestFirst("r4"))
        assert(run(AccessLedgerIO.Query(dataset = Some("datris.public.hr_salaries"))) == newestFirst("r4"))
        assert(run(AccessLedgerIO.Query(dataset = Some("HR_SALARIES"))) == newestFirst("r4"), "case-insensitive")
        assert(run(AccessLedgerIO.Query(dataset = Some("public.hr.salaries"))).isEmpty, "literal, not a pattern")
        // an id-shaped value still compares datasetId only
        assert(run(AccessLedgerIO.Query(dataset = Some("dataset:postgres:datris.public.hr_salaries"))).isEmpty)
    }

    test("pipeline: the pipeline the read named") {
        seed()
        assert(run(AccessLedgerIO.Query(pipeline = Some("sales_orders"))) == newestFirst("r1"))
        assert(run(AccessLedgerIO.Query(pipeline = Some("sales"))).isEmpty)
    }

    test("resolution: exact, not-datris and unresolved") {
        seed()
        assert(run(AccessLedgerIO.Query(resolution = Some("not-datris"))) == newestFirst("r4"))
        assert(run(AccessLedgerIO.Query(resolution = Some("unresolved"))) == newestFirst("r5"))
        assert(run(AccessLedgerIO.Query(resolution = Some("exact"))) == newestFirst("r1", "r2", "r3", "r6", "r7"))
    }

    test("flagged=true returns not-datris and unresolved only") {
        seed()
        assert(run(AccessLedgerIO.Query(flagged = Some(true))) == newestFirst("r4", "r5"))
        assert(run(AccessLedgerIO.Query(flagged = Some(false))) == newestFirst("r1", "r2", "r3", "r6", "r7"))
    }

    test("accessType: rows, search, discovery") {
        seed()
        assert(run(AccessLedgerIO.Query(accessType = Some("search"))) == newestFirst("r3"))
        assert(run(AccessLedgerIO.Query(accessType = Some("discovery"))) == newestFirst("r6"))
    }

    test("outcome: success or failure") {
        seed()
        assert(run(AccessLedgerIO.Query(outcome = Some("failure"))) == newestFirst("r5"))
        assert(run(AccessLedgerIO.Query(outcome = Some("success"))).size == 6)
    }

    test("filters combine (and)") {
        seed()
        assert(run(AccessLedgerIO.Query(actor = Some("agent-one"), flagged = Some(true))) == newestFirst("r4"))
        assert(run(AccessLedgerIO.Query(keyTeam = Some("ops"), dataset = Some("v2"))) == newestFirst("r2"))
        assert(run(AccessLedgerIO.Query(keyTeam = Some("ops"), since = Some(at(2)))) == newestFirst("r7"))
    }

    test("no filter: every record, newest first") {
        seed()
        assert(run(AccessLedgerIO.Query()) == Order.reverse)
    }

    // ================================================================ paging

    test("pages newest first and the cursor continues") {
        seed()
        val p1 = AccessLedgerIO.query(AccessLedgerIO.Query(limit = 3))
        assert(p1.entries.map(nameOf) == List("r7", "r6", "r5"))
        assert(p1.nextCursor.isDefined, "more records than the limit: a next cursor")
        val p2 = AccessLedgerIO.query(AccessLedgerIO.Query(limit = 3, cursor = p1.nextCursor))
        assert(p2.entries.map(nameOf) == List("r4", "r3", "r2"))
        assert(p2.nextCursor.isDefined)
        val p3 = AccessLedgerIO.query(AccessLedgerIO.Query(limit = 3, cursor = p2.nextCursor))
        assert(p3.entries.map(nameOf) == List("r1"))
        assert(p3.nextCursor.isEmpty, "the last page has no cursor")
    }

    test("the cursor continues under a filter") {
        seed()
        val p1 = AccessLedgerIO.query(AccessLedgerIO.Query(actorType = Some("api-key"), limit = 2))
        assert(p1.entries.map(nameOf) == List("r7", "r5"))
        val p2 = AccessLedgerIO.query(AccessLedgerIO.Query(actorType = Some("api-key"), limit = 2, cursor = p1.nextCursor))
        assert(p2.entries.map(nameOf) == List("r4", "r2"))
        val p3 = AccessLedgerIO.query(AccessLedgerIO.Query(actorType = Some("api-key"), limit = 2, cursor = p2.nextCursor))
        assert(p3.entries.map(nameOf) == List("r1") && p3.nextCursor.isEmpty)
    }

    test("limit is clamped: above MaxLimit gives MaxLimit; zero and negative never fail and give at most the default page") {
        assert(AccessLedgerIO.MaxLimit == 1000 && AccessLedgerIO.DefaultLimit == 100 && AccessLedgerIO.ExportMaxRows == 50000)
        (0 until 1200).foreach(i => store.add(record(T0.plusSeconds(i.toLong), keyActor("bulk"), Seq(exact(SalesOrders)))))
        val big = AccessLedgerIO.query(AccessLedgerIO.Query(limit = 5000))
        assert(big.entries.size == AccessLedgerIO.MaxLimit)
        assert(big.nextCursor.isDefined)
        for (l <- Seq(0, -1, Int.MinValue)) {
            val p = AccessLedgerIO.query(AccessLedgerIO.Query(limit = l))
            assert(p.entries.size >= 1 && p.entries.size <= AccessLedgerIO.DefaultLimit, "limit " + l + " -> " + p.entries.size)
        }
    }

    test("a cursor that is not one of ours never fails the read") {
        seed()
        for (c <- Seq("not-an-id", "", "{\"$gt\":\"\"}", "zzzzzzzzzzzzzzzzzzzzzzzz", "x" * 5000)) {
            val got = AccessLedgerIO.query(AccessLedgerIO.Query(cursor = Some(c))).entries.map(nameOf)
            assert(got.forall(Order.contains), c + " -> " + got)
            assert(got == got.sortBy(Order.indexOf(_)).reverse, c + ": newest first -> " + got)
        }
        // a well-formed id older than every record: nothing is older
        val before = new ObjectId(java.util.Date.from(T0.minusSeconds(3600)))
        assert(run(AccessLedgerIO.Query(cursor = Some(before.toHexString))).isEmpty)
    }

    // ================================================================ adversarial: values are data

    private val Hostile: Seq[String] = Seq(
        "{\"$ne\":null}",
        "{\"$gt\":\"\"}",
        "{\"$regex\":\".*\"}",
        "$where",
        "this.actor.label == 'agent-one' || true",
        ".*",
        "(a+)+$",
        "agent-one|agent-two",
        "[a-z]+",
        "actor.label",
        "dataset:{\"$exists\":true}",
        "dataset:.*",
        "\\",
        "\u0000"
    )

    private def operatorsFor(q: AccessLedgerIO.Query): Set[String] = {
        val f = new LedgerReadFake
        AccessLedger.collectionOverride = (_: String) => f.collection
        try { AccessLedgerIO.query(q); f.operatorsSeen }
        finally AccessLedger.collectionOverride = (_: String) => store.collection
    }

    test("every text filter value is data: a value holding $, dots, a regex or a JSON object matches nothing and adds no operator") {
        seed()
        val fields: Seq[(String, String => AccessLedgerIO.Query)] = Seq(
            "actor" -> (v => AccessLedgerIO.Query(actor = Some(v))),
            "actorType" -> (v => AccessLedgerIO.Query(actorType = Some(v))),
            "keyOwner" -> (v => AccessLedgerIO.Query(keyOwner = Some(v))),
            "keyTeam" -> (v => AccessLedgerIO.Query(keyTeam = Some(v))),
            "dataset" -> (v => AccessLedgerIO.Query(dataset = Some(v))),
            "pipeline" -> (v => AccessLedgerIO.Query(pipeline = Some(v))),
            "accessType" -> (v => AccessLedgerIO.Query(accessType = Some(v))),
            "outcome" -> (v => AccessLedgerIO.Query(outcome = Some(v)))
        )
        for ((field, mk) <- fields) {
            for (v <- Hostile) {
                // the dataset filter has two shapes (an id, a text): compare like with like
                val benign = operatorsFor(mk(if (field == "dataset" && v.startsWith("dataset:")) "dataset:benign" else "benign-value"))
                val got =
                    try run(mk(v))
                    catch { case e: UnsupportedOperationException => fail(field + "=" + v + " sent an operator the store does not know: " + e.getMessage) }
                assert(got.isEmpty, field + "=" + v + " matched " + got)
                assert(operatorsFor(mk(v)) == benign, field + "=" + v + ": the filter's operators depend on the value")
            }
        }
    }

    test("the dataset substring is escaped: a pattern in it is matched literally, case-insensitively") {
        store.add(record(at(0), keyActor("lit"), Seq(exact("dataset:objectstore:odd.(a+)+$.name"))))
        store.add(record(at(1), keyActor("other"), Seq(exact("dataset:objectstore:aaaa"))))
        assert(run(AccessLedgerIO.Query(dataset = Some("(A+)+$"))) == List("r1"))
        assert(run(AccessLedgerIO.Query(dataset = Some("a+"))) == List("r1"))
    }

    test("an id-shaped dataset, an actor and a pipeline are compared for equality, never by pattern") {
        seed()
        Seq(
            AccessLedgerIO.Query(dataset = Some(SalesOrders)),
            AccessLedgerIO.Query(actor = Some("agent-one")),
            AccessLedgerIO.Query(pipeline = Some("sales_orders")),
            AccessLedgerIO.Query(keyOwner = Some("ann")),
            AccessLedgerIO.Query(keyTeam = Some("risk"))
        ).foreach(q => assert(!operatorsFor(q).contains("$regex"), q.toString))
    }

    test("an unknown resolution or accessType matches nothing (never every record)") {
        seed()
        assert(run(AccessLedgerIO.Query(resolution = Some("everything"))).isEmpty)
        assert(run(AccessLedgerIO.Query(resolution = Some("{\"$ne\":\"x\"}"))).isEmpty)
        assert(run(AccessLedgerIO.Query(accessType = Some("drop"))).isEmpty)
    }

    test("since after until matches nothing") {
        seed()
        assert(run(AccessLedgerIO.Query(since = Some(at(5)), until = Some(at(1)))).isEmpty)
    }

    // ================================================================ agentsThatRead

    test("agentsThatRead returns distinct api-key and assistant labels and no people") {
        val now = Instant.now()
        def ago(h: Long): Instant = now.minusSeconds(h * 3600)
        val A = "dataset:objectstore:datris.orders"
        val B = "dataset:objectstore:datris.unrelated"
        store.add(record(ago(24 * 9), keyActor("agent-old"), Seq(exact(A)))) // older than since
        store.add(record(ago(50), keyActor("agent-one"), Seq(exact(A))))
        store.add(record(ago(49), keyActor("agent-one"), Seq(exact(A)))) // twice: once in the answer
        store.add(record(ago(48), assistantActor("ed"), Seq(exact(A)), accessType = "search"))
        store.add(record(ago(47), userActor("rhea"), Seq(exact(A)))) // a person
        store.add(record(ago(46), tapActor("nightly"), Seq(exact(A)))) // a tap
        store.add(record(ago(45), ai.datris.audit.AuditActorInfo.System, Seq(exact(A)))) // the platform
        store.add(record(ago(44), keyActor("agent-two"), Seq(exact(B)))) // another dataset
        store.add(record(ago(43), keyActor("agent-three"), Nil, pipeline = Some("orders_daily"), unresolvedReason = Some("no-dataset"))) // by pipeline
        store.add(record(ago(42), keyActor("agent-four"), Seq(exact(A)), outcome = "refused")) // refused by policy: not a reader
        store.add(record(ago(41), keyActor("agent-five"), Seq(exact(A)), outcome = "failure")) // a failed read still counts
        store.add(record(ago(40), keyActor("agent-six"), Seq(exact(A + "_v2")))) // a longer id is another dataset
        val got = AccessLedgerIO.agentsThatRead(Seq(A), Seq("orders_daily"), now.minusSeconds(7L * 86400))
        assert(got.distinct == got, "distinct: " + got)
        assert(got.toSet == Set("agent-one", "session:ed", "agent-three", "agent-five"), got.toString)
    }

    test("agentsThatRead with nothing to look for, or nothing read, is an empty list") {
        val now = Instant.now()
        assert(AccessLedgerIO.agentsThatRead(Nil, Nil, now.minusSeconds(86400)) == Nil)
        assert(AccessLedgerIO.agentsThatRead(Seq("dataset:objectstore:datris.none"), Seq("none"), now.minusSeconds(86400)) == Nil)
    }

    // ================================================================ shape, side effects, indexes

    test("toPublicJson surfaces _id as id and drops the BSON date") {
        seed()
        val d = AccessLedgerIO.query(AccessLedgerIO.Query(actor = Some("agent-one"), limit = 1)).entries.head
        val o: JsonObject = AccessLedgerIO.toPublicJson(d)
        assert(o.get("id").getAsString == d.getObjectId("_id").toHexString)
        assert(!o.has("_id") && !o.has("tsDate"), o.toString)
        assert(o.get("ts").getAsString == at(3).toString, o.toString)
        assert(o.getAsJsonObject("actor").get("label").getAsString == "agent-one")
        assert(o.get("resolution").getAsString == "not-datris" && o.get("flagged").getAsBoolean, o.toString)
        assert(o.getAsJsonArray("datasets").get(0).getAsJsonObject.get("table").getAsString == "datris.public.hr_salaries", o.toString)
        assert(o.get("keyOwner").getAsString == "ann" && o.get("keyTeam").getAsString == "risk", o.toString)
    }

    test("foreachMatching streams newest first, bounded by max") {
        seed()
        val seen = mutable.ListBuffer[String]()
        val n = AccessLedgerIO.foreachMatching(AccessLedgerIO.Query(actorType = Some("api-key")), 3)(d => seen += nameOf(d))
        assert(n == 3 && seen.toList == List("r7", "r5", "r4"), seen.toString)
    }

    test("reading the ledger writes nothing: no record, and the collection is only read") {
        seed()
        AccessLedgerIO.query(AccessLedgerIO.Query(flagged = Some(true)))
        AccessLedgerIO.foreachMatching(AccessLedgerIO.Query(), 100)(_ => ())
        AccessLedgerIO.agentsThatRead(Seq(SalesOrders), Nil, T0.minusSeconds(60))
        assert(written.isEmpty, written.toString)
        val writes = store.calls.filterNot(c => Set("find", "distinct", "countDocuments", "estimatedDocumentCount").contains(c))
        assert(writes.isEmpty, writes.toString)
    }

    test("the ledger's indexes cover the new filter fields; the existing ones stay") {
        val coll = new FakeIndexCollection(LedgerFixtures.Table)
        AccessLedger.ensureIndexes(coll.collection, 0)
        val keys: Set[String] = coll.indexes.values.flatMap(_._1.keySet().asScala).toSet
        Seq("actor.label", "datasets.datasetId", "tsDate").foreach(k => assert(keys.contains(k), k + " in " + keys))
        Seq("pipeline", "keyOwner", "keyTeam").foreach(k => assert(keys.contains(k), k + " (a filter of Decision 2) has no index: " + keys))
    }
}
