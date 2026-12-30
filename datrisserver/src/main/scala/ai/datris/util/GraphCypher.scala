package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisException, GraphConfig}

import scala.collection.JavaConverters._

/** Cypher text for a `destination.graph` block: pure strings, no driver. Only
  * names that pass [[GraphIdentifiers]] reach the text; every value, and every
  * non-key column name, travels in the parameters:
  *   - `$rows`: a list of `{key: {..}, props: {..}, rels: {r0: .., r1: ..}}`
  *     ([[Neo4jLoader.rowParams]])
  *   - `$owner`: `graph.ownerId`
  *   - `$ownerName`: the pipeline's name
  *
  * The stamp is set, never matched, on a write: a node with the same key is
  * taken over whoever wrote it. It is the only thing [[truncate]] and
  * [[foreignNode]] go by. */
object GraphCypher {
    import GraphIdentifiers.{NameProperty, StampProperty, quote}

    /** Nodes one [[truncate]] statement deletes at most. */
    val TruncateBatch = 10000

    private val Stamp = "n." + quote(StampProperty)

    /** The key columns, in order; Nil when none are set. */
    def keysOf(graph: GraphConfig): List[String] = Option(graph.keyFields).map(_.asScala.toList).getOrElse(Nil)

    /** Create or update the node of each row's key. */
    def upsert(graph: GraphConfig): String = {
        requireOwner(graph)
        "UNWIND $rows AS row MERGE " + keyedNode(graph) + " SET n += row.props, " + stamps
    }

    /** Create one node per row. */
    def append(graph: GraphConfig): String = {
        requireOwner(graph)
        "UNWIND $rows AS row CREATE (n:" + quote(graph.label) + ") SET n = row.props, " + stamps
    }

    /** The statement that writes a batch's nodes: [[upsert]] whenever there are
      * key fields, also after a truncate, so a node the truncate left alone (a
      * stub, or one another writer owns) is taken over rather than colliding
      * with the uniqueness constraint; [[append]] without key fields. */
    def writeNodes(graph: GraphConfig): String = if (keysOf(graph).nonEmpty) upsert(graph) else append(graph)

    /** Link the nodes of a batch to relationship `index`'s targets, creating a
      * target that does not exist yet as a stub holding only its key. Neither
      * the stub nor the relationship is stamped. */
    def relationship(graph: GraphConfig, index: Int): String = {
        val r = graph.relationships.get(index)
        val value = "row.rels.r" + index
        val rel = "[:" + quote(r.`type`) + "]"
        // Gson and Jackson skip Scala defaults: an omitted direction is null.
        val arrow = Option(r.direction).getOrElse("out") match {
            case "out" => "-" + rel + "->"
            case "in" => "<-" + rel + "-"
            case other => throw new DatrisException("Unsupported relationship direction '" + other + "' (out or in)")
        }
        "UNWIND $rows AS row WITH row WHERE " + value + " IS NOT NULL MATCH " + keyedNode(graph) +
            " MERGE (m:" + quote(r.targetLabel) + " {" + quote(r.targetKeyField) + ": " + value + "})" +
            " MERGE (n)" + arrow + "(m)"
    }

    /** Delete up to [[TruncateBatch]] nodes of the label that carry this
      * pipeline's stamp; run it until `deleted` is 0. */
    def truncate(graph: GraphConfig): String = {
        requireOwner(graph)
        "MATCH (n:" + quote(graph.label) + ") WHERE " + Stamp + " = $owner WITH n LIMIT " + TruncateBatch + " DETACH DELETE n RETURN count(*) AS deleted"
    }

    /** One row when the label holds a node this pipeline does not own: one
      * without a stamp, or with another pipeline's. `$owner` must be set: a
      * comparison with null is never true in Cypher, so without it every
      * other pipeline's node would be missed. */
    def foreignNode(graph: GraphConfig): String = {
        requireOwner(graph)
        "MATCH (n:" + quote(graph.label) + ") WHERE " + Stamp + " IS NULL OR " + Stamp + " <> $owner RETURN 1 LIMIT 1"
    }

    /** Uniqueness of the label's own key; none without key fields. Never of a
      * relationship target's: that label's data is not this pipeline's to
      * constrain, and another pipeline's load would fail on it. */
    def constraints(graph: GraphConfig): Seq[String] = {
        val label = quote(graph.label)
        keysOf(graph).map(k => "n." + quote(k)) match {
            case Nil => Nil
            case one :: Nil => Seq(constraint(label, one))
            case many => Seq(constraint(label, many.mkString("(", ", ", ")")))
        }
    }

    /** The plain index [[relationship]] finds a target by, and the statement
      * that removes it, by the name only Datris gives. */
    case class LinkIndex(create: String, drop: String)

    private def linkIndex(label: String, property: String): LinkIndex = {
        val name = quote(linkIndexName(label, property))
        LinkIndex(
            create = "CREATE INDEX " + name + " IF NOT EXISTS FOR (n:" + quote(label) + ") ON (n." + quote(property) + ")",
            drop = "DROP INDEX " + name + " IF EXISTS"
        )
    }

    /** One index per target label and key. A server creates none, and says
      * nothing, where any index or uniqueness constraint already covers the
      * property. */
    def linkIndexes(graph: GraphConfig): Seq[String] =
        Option(graph.relationships).map(_.asScala.toList).getOrElse(Nil).map(r => linkIndex(r.targetLabel, r.targetKeyField).create).distinct

    /** The index another pipeline's relationship to this label's own key made,
      * if any did: a server refuses a uniqueness constraint where there is an
      * index on the same property. None without a single key field: a composite
      * key does not collide. */
    def ownLinkIndex(graph: GraphConfig): Option[LinkIndex] = keysOf(graph) match {
        case one :: Nil => Some(linkIndex(graph.label, one))
        case _ => None
    }

    /** `datris_link_<label>_<property>_<hash>`, the two names cut to 40
      * characters. The hash (of both in full; `.` is in neither) keeps apart
      * what the readable part does not, such as `A_B`.`C` and `A`.`B_C`. At
      * most 110 characters, so it is itself an identifier [[quote]] accepts. */
    def linkIndexName(label: String, property: String): String = {
        GraphIdentifiers.require(label, "label")
        GraphIdentifiers.require(property, "property")
        "datris_link_" + label.take(40) + "_" + property.take(40) + "_" + TokenHash.sha256Hex(label + "." + property).take(16)
    }

    /** The index [[truncate]] finds this pipeline's nodes with. */
    def stampIndex(graph: GraphConfig): String =
        "CREATE INDEX IF NOT EXISTS FOR (n:" + quote(graph.label) + ") ON (" + Stamp + ")"

    private def constraint(label: String, properties: String): String =
        "CREATE CONSTRAINT IF NOT EXISTS FOR (n:" + label + ") REQUIRE " + properties + " IS UNIQUE"

    private def stamps: String = Stamp + " = $owner, n." + quote(NameProperty) + " = $ownerName"

    /** ``(n:`Label` {`key`: row.key.`key`, ..})``. Without keys the pattern
      * would match every node of the label, so that is refused. */
    private def keyedNode(graph: GraphConfig): String = {
        val keys = keysOf(graph)
        if (keys.isEmpty) throw new DatrisException("A graph statement that matches on the key needs 'destination.graph.keyFields'")
        "(n:" + quote(graph.label) + " {" + keys.map(quote).map(k => k + ": row.key." + k).mkString(", ") + "})"
    }

    private def requireOwner(graph: GraphConfig): Unit =
        if (graph.ownerId == null || graph.ownerId.trim.isEmpty)
            throw new DatrisException("The pipeline's 'destination.graph.ownerId' is missing. Save the pipeline again; the server sets it")
}
