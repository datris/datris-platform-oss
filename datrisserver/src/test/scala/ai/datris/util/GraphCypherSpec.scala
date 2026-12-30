package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisException, GraphConfig, GraphRelationship}
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

/** Story: Neo4j graph destination, write path (plans/stories/neo4j-destination.md),
  * Acceptance bullet 1, Steps 2 and 3. Pure string assertions, no server.
  *
  * API the story names: `GraphIdentifiers.require(value, path)`,
  * `GraphIdentifiers.quote(value)`, `GraphIdentifiers.StampProperty` /
  * `NameProperty`, and the object `GraphCypher`. The story does not name the
  * builder's methods; the spec pins them on the pipeline's own config block,
  * which already carries the label, keys, relationships and `ownerId`:
  *
  * {{{
  * object GraphCypher {
  *     def upsert(graph: GraphConfig): String
  *     def append(graph: GraphConfig): String
  *     def relationship(graph: GraphConfig, index: Int): String // graph.relationships(index), parameter row.rels.r<index>
  *     def truncate(graph: GraphConfig): String
  *     def constraints(graph: GraphConfig): Seq[String] // the label's own key
  *     def linkIndexes(graph: GraphConfig): Seq[String] // each relationship target's key, not unique (ruling of 2026-12-30)
  *     def stampIndex(graph: GraphConfig): String
  * }
  * }}}
  *
  * upsert, append and truncate throw on a null or blank `graph.ownerId`: a
  * statement that would stamp or delete without an owner is never built. */
class GraphCypherSpec extends AnyFunSuite {

    private val Owner = "0b7e4c1e-5b0f-4b52-9a44-0d4b8f7f2c11"

    private val placedBy =
        GraphRelationship(`type` = "PLACED_BY", sourceField = "buyer_ref", targetLabel = "Customer", targetKeyField = "customer_id", direction = "out")

    private def jl[T](xs: T*): java.util.List[T] = new java.util.ArrayList[T](xs.asJava)

    private def graph(
        label: String = "Order",
        keys: Seq[String] = Seq("order_id"),
        rels: Seq[GraphRelationship] = Seq(placedBy),
        owner: String = Owner
    ): GraphConfig =
        GraphConfig(
            credentialsSecret = "graphdb_secret",
            database = "salesgraph",
            label = label,
            keyFields = if (keys == null) null else jl(keys: _*),
            truncateBeforeWrite = false,
            relationships = if (rels == null) null else jl(rels: _*),
            ownerId = owner
        )

    // ---- exact text --------------------------------------------------------

    test("upsert merges on the key and sets the props, the stamp from $owner and the name from $ownerName") {
        assert(
            GraphCypher.upsert(graph()) ==
                "UNWIND $rows AS row MERGE (n:`Order` {`order_id`: row.key.`order_id`}) " +
                "SET n += row.props, n.`_datris_pipeline` = $owner, n.`_datris_pipeline_name` = $ownerName"
        )
    }

    test("upsert on a composite key merges on every key field, in keyFields order") {
        assert(
            GraphCypher.upsert(graph(keys = Seq("region", "order_id"))) ==
                "UNWIND $rows AS row MERGE (n:`Order` {`region`: row.key.`region`, `order_id`: row.key.`order_id`}) " +
                "SET n += row.props, n.`_datris_pipeline` = $owner, n.`_datris_pipeline_name` = $ownerName"
        )
    }

    test("append creates the node and sets the props, the stamp from $owner and the name from $ownerName") {
        assert(
            GraphCypher.append(graph(keys = null, rels = null)) ==
                "UNWIND $rows AS row CREATE (n:`Order`) " +
                "SET n = row.props, n.`_datris_pipeline` = $owner, n.`_datris_pipeline_name` = $ownerName"
        )
    }

    test("relationship out: matches the node, merges the target stub, merges the arrow from the node to the target") {
        assert(
            GraphCypher.relationship(graph(), 0) ==
                "UNWIND $rows AS row WITH row WHERE row.rels.r0 IS NOT NULL " +
                "MATCH (n:`Order` {`order_id`: row.key.`order_id`}) " +
                "MERGE (m:`Customer` {`customer_id`: row.rels.r0}) " +
                "MERGE (n)-[:`PLACED_BY`]->(m)"
        )
    }

    test("relationship in: the arrow is reversed; each relationship reads its own row parameter") {
        val contains = GraphRelationship(`type` = "CONTAINS", sourceField = "box_ref", targetLabel = "Box", targetKeyField = "box_id", direction = "in")
        assert(
            GraphCypher.relationship(graph(rels = Seq(placedBy, contains)), 1) ==
                "UNWIND $rows AS row WITH row WHERE row.rels.r1 IS NOT NULL " +
                "MATCH (n:`Order` {`order_id`: row.key.`order_id`}) " +
                "MERGE (m:`Box` {`box_id`: row.rels.r1}) " +
                "MERGE (n)<-[:`CONTAINS`]-(m)"
        )
    }

    // Gson and Spring's Jackson mapper skip Scala default arguments, so a body
    // that omits `direction` arrives as null, not "out".
    test("a relationship whose direction was omitted (null) is out") {
        assert(GraphCypher.relationship(graph(rels = Seq(placedBy.copy(direction = null))), 0) == GraphCypher.relationship(graph(), 0))
    }

    test("truncate deletes only the nodes of the label that carry this pipeline's stamp, never the bare label") {
        val text = GraphCypher.truncate(graph())
        assert(
            text ==
                "MATCH (n:`Order`) WHERE n.`_datris_pipeline` = $owner WITH n LIMIT 10000 DETACH DELETE n RETURN count(*) AS deleted"
        )
        assert(!text.contains(Owner), "the owner travels as a parameter: " + text)
    }

    test("a single-key constraint and a composite-key constraint") {
        assert(
            GraphCypher.constraints(graph(rels = null)) ==
                Seq("CREATE CONSTRAINT IF NOT EXISTS FOR (n:`Order`) REQUIRE n.`order_id` IS UNIQUE")
        )
        assert(
            GraphCypher.constraints(graph(keys = Seq("region", "order_id"), rels = null)) ==
                Seq("CREATE CONSTRAINT IF NOT EXISTS FOR (n:`Order`) REQUIRE (n.`region`, n.`order_id`) IS UNIQUE")
        )
    }

    test("each relationship target gets a plain index on its key, never a constraint; an append with no keys gets no constraint") {
        assert(GraphCypher.constraints(graph()) == Seq("CREATE CONSTRAINT IF NOT EXISTS FOR (n:`Order`) REQUIRE n.`order_id` IS UNIQUE"))
        assert(
            GraphCypher.linkIndexes(graph()) ==
                Seq("CREATE INDEX `datris_link_Customer_customer_id_1889538cd5c23ed0` IF NOT EXISTS FOR (n:`Customer`) ON (n.`customer_id`)")
        )
        assert(GraphCypher.linkIndexes(graph(rels = Seq(placedBy, placedBy.copy(`type` = "BILLED_TO", direction = "in")))).size == 1)
        assert(GraphCypher.linkIndexes(graph(rels = null)).isEmpty && GraphCypher.linkIndexes(graph(rels = Nil)).isEmpty)
        assert(GraphCypher.constraints(graph(keys = null, rels = null)).isEmpty)
        assert(GraphCypher.constraints(graph(keys = Nil, rels = Nil)).isEmpty)
    }

    test("the owner drops exactly the index a link to its key has, by name; a composite key and no key drop nothing") {
        val linkToOrder = graph(label = "Shipment", keys = Seq("shipment_id"), rels = Seq(placedBy.copy(targetLabel = "Order", targetKeyField = "order_id")))
        assert(GraphCypher.linkIndexes(linkToOrder) == GraphCypher.ownLinkIndex(graph()).map(_.create).toSeq)
        assert(GraphCypher.linkIndexes(linkToOrder).head.startsWith("CREATE INDEX `datris_link_Order_order_id_624e07318f398b1e` IF NOT EXISTS"))
        assert(GraphCypher.ownLinkIndex(graph()).map(_.drop).contains("DROP INDEX `datris_link_Order_order_id_624e07318f398b1e` IF EXISTS"))
        for (none <- Seq(null, Nil, Seq("region", "order_id"))) assert(GraphCypher.ownLinkIndex(graph(keys = none, rels = null)).isEmpty)
    }

    test("a link index name is an identifier whatever the length, and differs wherever the label or the property does") {
        val name = GraphCypher.linkIndexName _
        val long = "x" * 127
        val pairs = Seq(
            "A_B" -> "C",
            "A" -> "B_C",
            "Order" -> "id",
            "order" -> "id",
            "Order" -> "ID",
            (long + "a") -> "k",
            (long + "b") -> "k",
            "L" -> (long + "a"),
            "L" -> (long + "b"),
            (long + "a") -> (long + "b")
        )
        val names = pairs.map { case (l, p) => name(l, p) }
        assert(names.distinct.size == pairs.size, names)
        names.foreach { n =>
            assert(n.startsWith("datris_link_") && n.length <= 110, n)
            assert(GraphIdentifiers.quote(n) == "`" + n + "`")
        }
        assert(name("A_B", "C") == name("A_B", "C"))
        assert(name(long + "a", long + "b").startsWith("datris_link_" + "x" * 40 + "_" + "x" * 40 + "_"))
        for (bad <- badIdentifiers) {
            intercept[DatrisException](name(bad, "k"))
            intercept[DatrisException](name("L", bad))
        }
    }

    test("the stamp index covers the stamp property of the label") {
        assert(GraphCypher.stampIndex(graph()) == "CREATE INDEX IF NOT EXISTS FOR (n:`Order`) ON (n.`_datris_pipeline`)")
    }

    // ---- where the stamp and the name may appear ---------------------------

    private val Stamp = "_datris_pipeline"
    private val Name = "_datris_pipeline_name"

    /** (clause keyword, clause text) in order. */
    private def clauses(cypher: String): Seq[(String, String)] = {
        val kw = """\b(UNWIND|WITH|WHERE|MATCH|MERGE|CREATE|SET|DETACH DELETE|RETURN)\b""".r
        val starts = kw.findAllMatchIn(cypher).map(m => (m.start, m.matched)).toList
        starts.zip(starts.drop(1).map(_._1) :+ cypher.length).map { case ((s, k), e) => k -> cypher.substring(s, e) }
    }

    /** Every data statement for a config with two relationships (one each way). */
    private def dataStatements: Seq[String] = {
        val g = graph(rels = Seq(placedBy, placedBy.copy(direction = "in")))
        Seq(GraphCypher.upsert(g), GraphCypher.append(g), GraphCypher.relationship(g, 0), GraphCypher.relationship(g, 1), GraphCypher.truncate(g))
    }

    test("the constants are the two reserved property names") {
        assert(GraphIdentifiers.StampProperty == Stamp)
        assert(GraphIdentifiers.NameProperty == Name)
    }

    test("the stamp is in no MERGE pattern; the stub and the relationship get neither property") {
        for (s <- dataStatements; (k, text) <- clauses(s) if k == "MERGE") assert(!text.contains(Stamp), s)
        val g = graph()
        assert(!GraphCypher.relationship(g, 0).contains(Stamp), "neither the stub nor the relationship is stamped")
        assert(!GraphCypher.relationship(graph(rels = Seq(placedBy.copy(direction = "in"))), 0).contains(Stamp))
    }

    test("_datris_pipeline_name appears in no WHERE, MATCH or MERGE, and in no truncate, constraint or index") {
        for (s <- dataStatements; (k, text) <- clauses(s) if Set("WHERE", "MATCH", "MERGE").contains(k)) assert(!text.contains(Name), s)
        val g = graph()
        (GraphCypher.truncate(g) +: GraphCypher.stampIndex(g) +: (GraphCypher.constraints(g) ++ GraphCypher.linkIndexes(g)))
            .foreach(s => assert(!s.contains(Name), s))
    }

    test("a null or blank owner throws: nothing is stamped or deleted without one") {
        for (owner <- Seq(null, "", "   ", "\t")) {
            val g = graph(owner = owner)
            intercept[DatrisException](GraphCypher.truncate(g))
            intercept[DatrisException](GraphCypher.upsert(g))
            intercept[DatrisException](GraphCypher.append(g))
        }
    }

    // ---- identifiers -------------------------------------------------------

    private val badIdentifiers: Seq[String] = Seq("a`b", "a b", "a-b", "", "x" * 129, null, "1abc", "a\n", "a``b", "a\\u0060b", "caf\u00e9")

    test("GraphIdentifiers.require allow-lists plain identifiers up to 128 characters and names the path") {
        for (good <- Seq("Order", "_x", "PLACED_BY", "a1", "x" * 128)) assert(GraphIdentifiers.quote(good) == "`" + good + "`")
        for (bad <- badIdentifiers) {
            val e = intercept[DatrisException](GraphIdentifiers.require(bad, "destination.graph.label"))
            assert(e.getMessage.contains("destination.graph.label"), s"[$bad] -> ${e.getMessage}")
            intercept[DatrisException](GraphIdentifiers.quote(bad))
        }
    }

    test("a bad label throws in every statement that names it") {
        for (bad <- badIdentifiers) {
            val g = graph(label = bad)
            Seq[(String, () => Any)](
                "upsert" -> (() => GraphCypher.upsert(g)),
                "append" -> (() => GraphCypher.append(g)),
                "relationship" -> (() => GraphCypher.relationship(g, 0)),
                "truncate" -> (() => GraphCypher.truncate(g)),
                "constraints" -> (() => GraphCypher.constraints(g)),
                "ownLinkIndex" -> (() => GraphCypher.ownLinkIndex(g)),
                "stampIndex" -> (() => GraphCypher.stampIndex(g))
            ).foreach { case (what, f) => withClue(s"$what, label [$bad]: ")(intercept[DatrisException](f())) }
        }
    }

    test("a bad relationship type, target label, target key or key field throws") {
        for (bad <- badIdentifiers) {
            for (r <- Seq(placedBy.copy(`type` = bad), placedBy.copy(targetLabel = bad), placedBy.copy(targetKeyField = bad)))
                withClue(s"relationship [$r]: ")(intercept[DatrisException](GraphCypher.relationship(graph(rels = Seq(r)), 0)))
            for (r <- Seq(placedBy.copy(targetLabel = bad), placedBy.copy(targetKeyField = bad)))
                withClue(s"link index [$r]: ")(intercept[DatrisException](GraphCypher.linkIndexes(graph(rels = Seq(r)))))
            val g = graph(keys = Seq("order_id", bad))
            withClue(s"key field [$bad]: ") {
                intercept[DatrisException](GraphCypher.upsert(g))
                intercept[DatrisException](GraphCypher.relationship(g, 0))
                intercept[DatrisException](GraphCypher.constraints(g))
            }
        }
    }

    // ---- values and non-key columns stay in the parameters -----------------

    // The builder is never given the rows or the schema, so a value cannot
    // reach it; what it is given that is not an identifier of the pattern (the
    // relationship's source column, the owner id, the secret and database
    // names) must not be in the text either.
    test("no column value and no non-key column name appears in any statement text") {
        val g = graph(rels = Seq(placedBy, placedBy.copy(sourceField = "gift_ref", direction = "in")))
        val all = dataStatements ++ GraphCypher.constraints(g) ++ GraphCypher.linkIndexes(g) ++ GraphCypher.ownLinkIndex(g).toSeq.flatMap(i =>
            Seq(i.create, i.drop)
        ) ++
            Seq(GraphCypher.upsert(g), GraphCypher.relationship(g, 0), GraphCypher.relationship(g, 1), GraphCypher.stampIndex(g))
        for (s <- all; hidden <- Seq("buyer_ref", "gift_ref", Owner, "graphdb_secret", "salesgraph"))
            assert(!s.contains(hidden), s"'$hidden' in: $s")
        // The only quoted names are the label, keys, relationship type, target, the two reserved properties and the link index names.
        val allowed = Set("Order", "order_id", "Customer", "customer_id", "PLACED_BY", Stamp, Name) ++
            Seq("Customer" -> "customer_id", "Order" -> "order_id").map { case (l, p) => GraphCypher.linkIndexName(l, p) }
        for (s <- all; m <- "`([^`]*)`".r.findAllMatchIn(s)) assert(allowed.contains(m.group(1)), s"'${m.group(1)}' in: $s")
    }

    // The lead's routing decision: a surviving node with the same key (a stub,
    // an unstamped or another pipeline's node) is taken over after a truncate.
    test("nodes are merged whenever there are key fields, also after a truncate, and created only without them") {
        for (truncate <- Seq(false, true)) {
            val keyed = graph().copy(truncateBeforeWrite = truncate)
            assert(GraphCypher.writeNodes(keyed) == GraphCypher.upsert(keyed))
            for (none <- Seq[Seq[String]](null, Nil)) {
                val unkeyed = graph(keys = none, rels = null).copy(truncateBeforeWrite = truncate)
                assert(GraphCypher.writeNodes(unkeyed) == GraphCypher.append(unkeyed))
            }
        }
    }

    test("a statement that matches on the key is never built without key fields: it would match the whole label") {
        for (none <- Seq[Seq[String]](null, Nil)) {
            intercept[DatrisException](GraphCypher.upsert(graph(keys = none)))
            intercept[DatrisException](GraphCypher.relationship(graph(keys = none), 0))
        }
    }

    // ------------------------------------------------------------------------
    // Story: Neo4j graph destination: delete, shared labels, restricted saves
    // (plans/stories/neo4j-destination-lifecycle.md), Acceptance bullet 1.
    // The story gives the probe's text, not its name. Pinned:
    // {{{
    //     // One row when the label holds a node this pipeline does not own.
    //     // Throws on a null or blank ownerId, as truncate does.
    //     def foreignNode(graph: GraphConfig): String
    // }}}
    // Reached by reflection so that the test module compiles, and every other
    // spec runs, before the method exists.

    private def foreignNode(g: GraphConfig): String = {
        val method = GraphCypher.getClass.getMethods.find(_.getName == "foreignNode").getOrElse(fail("GraphCypher.foreignNode does not exist yet"))
        try method.invoke(GraphCypher, g).asInstanceOf[String]
        catch { case e: java.lang.reflect.InvocationTargetException => throw e.getCause }
    }

    test("the probe finds one node of the label that is unstamped or stamped by another owner; the owner travels as $owner") {
        val text = foreignNode(graph())
        assert(text == "MATCH (n:`Order`) WHERE n.`_datris_pipeline` IS NULL OR n.`_datris_pipeline` <> $owner RETURN 1 LIMIT 1")
        assert(!text.contains(Owner), text)
    }

    test("_datris_pipeline_name appears in neither the probe nor the delete text") {
        for (s <- Seq(foreignNode(graph()), GraphCypher.truncate(graph()))) assert(!s.contains(Name), s)
    }

    // `n._datris_pipeline <> null` is never true in Cypher: a probe without an
    // owner would miss every node another pipeline wrote and let the save through.
    test("the probe is never built without an owner, nor for a label that is not a plain identifier") {
        foreignNode(graph())
        for (owner <- Seq(null, "", "   ")) intercept[DatrisException](foreignNode(graph(owner = owner)))
        for (bad <- badIdentifiers) withClue(s"label [$bad]: ")(intercept[DatrisException](foreignNode(graph(label = bad))))
    }
}
