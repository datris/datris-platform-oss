package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisException, GraphConfig, GraphRelationship, SchemaField}
import org.scalatest.funsuite.AnyFunSuite

import java.time.{LocalDate, LocalDateTime}
import scala.collection.JavaConverters._

/** Story: Neo4j graph destination, write path (plans/stories/neo4j-destination.md),
  * Acceptance bullet 3 and Step 6. Values only, no server.
  *
  * The story fixes the row parameter shape (`{key: {..}, props: {..}, rels:
  * {r0: .., r1: ..}}`, Step 3) and `Neo4jLoader.BatchSize`, but no method
  * name; the spec pins one pure function on the companion:
  *
  * {{{
  * object Neo4jLoader {
  *     val BatchSize = 1000
  *     /** One CSV row as its `$rows` element. `fields` are the loaded columns
  *       * and `values` their cells, in the same order; an empty cell is null
  *       * or "". `rowNumber` is the 1-based data row, for errors. */
  *     def rowParams(graph: GraphConfig, fields: Seq[SchemaField], values: Seq[String], rowNumber: Long): java.util.Map[String, AnyRef]
  * }
  * }}}
  *
  * Left open on purpose: whether `props` repeats the key columns on an upsert
  * (both give the same node), and whether an empty cell is a missing `props`
  * entry or a null one (the story says both "omitted" and "null"). */
class Neo4jLoaderRowsSpec extends AnyFunSuite {

    private def jl[T](xs: T*): java.util.List[T] = new java.util.ArrayList[T](xs.asJava)

    private def graph(keys: Seq[String] = Nil, rels: Seq[GraphRelationship] = Nil): GraphConfig =
        GraphConfig(
            credentialsSecret = "graphdb",
            database = null,
            label = "Order",
            keyFields = if (keys.isEmpty) null else jl(keys: _*),
            truncateBeforeWrite = false,
            relationships = if (rels.isEmpty) null else jl(rels: _*),
            ownerId = "0b7e4c1e-5b0f-4b52-9a44-0d4b8f7f2c11"
        )

    private def section(row: java.util.Map[String, AnyRef], name: String): Map[String, AnyRef] =
        Option(row.get(name)).map(_.asInstanceOf[java.util.Map[String, AnyRef]].asScala.toMap).getOrElse(Map.empty)

    /** One column of a keyless row, converted. */
    private def convert(t: String, value: String): AnyRef =
        section(Neo4jLoader.rowParams(graph(), Seq(SchemaField("c", t)), Seq(value), 1L), "props").getOrElse("c", null)

    private def failure(g: GraphConfig, fields: Seq[SchemaField], values: Seq[String], row: Long): String =
        intercept[DatrisException](Neo4jLoader.rowParams(g, fields, values, row)).getMessage

    private def names(message: String, row: Long, column: String): Unit = {
        assert(("(?i)\\brow " + row + "\\b").r.findFirstIn(message).isDefined, "names the row: " + message)
        assert(message.contains(column), "names the column: " + message)
    }

    // ---- type conversion ---------------------------------------------------

    // Class and value: Scala's == calls a boxed Integer 5 and Long 5 equal.
    private def is(actual: AnyRef, expected: AnyRef, clue: String): Unit =
        assert(actual != null && actual.getClass == expected.getClass && actual == expected, s"$clue -> $actual (${Option(actual).map(_.getClass)})")

    test("a string is taken as is") {
        for (v <- Seq("abc", "  padded  ", "007", "true", "it's a `quoted` \"value\"")) is(convert("string", v), v, v)
        is(convert("varchar(20)", "007"), "007", "varchar")
    }

    test("int, smallint, tinyint and bigint become Long") {
        for (t <- Seq("int", "smallint", "tinyint", "bigint")) {
            is(convert(t, "42"), java.lang.Long.valueOf(42L), t)
            is(convert(t, "-7"), java.lang.Long.valueOf(-7L), t)
        }
        is(convert("bigint", "9007199254740993"), java.lang.Long.valueOf(9007199254740993L), "bigint keeps every digit")
    }

    test("float, double and decimal become Double") {
        for (t <- Seq("float", "double", "decimal(10,2)")) {
            is(convert(t, "7.25"), java.lang.Double.valueOf(7.25), t)
            is(convert(t, "3"), java.lang.Double.valueOf(3.0), t)
        }
    }

    test("boolean becomes Boolean") {
        is(convert("boolean", "true"), java.lang.Boolean.TRUE, "true")
        is(convert("boolean", "false"), java.lang.Boolean.FALSE, "false")
    }

    test("date becomes LocalDate and timestamp becomes LocalDateTime") {
        is(convert("date", "2026-12-29"), LocalDate.of(2026, 12, 29), "date")
        val expected = LocalDateTime.of(2026, 12, 29, 10, 15, 30)
        for (v <- Seq("2026-12-29T10:15:30", "2026-12-29 10:15:30")) is(convert("timestamp", v), expected, v)
    }

    // ---- shape -------------------------------------------------------------

    private val fields = Seq(SchemaField("order_id", "int"), SchemaField("customer_id", "int"), SchemaField("amount", "double"))
    private val placedBy = GraphRelationship("PLACED_BY", "customer_id", "Customer", "customer_id", "out")
    private val keyed = graph(Seq("order_id"), Seq(placedBy))

    test("a keyed row carries the typed key, the relationship value and every other column as a property") {
        val row = Neo4jLoader.rowParams(keyed, fields, Seq("1", "10", "5.5"), 1L)
        val key = section(row, "key")
        assert(key.keySet == Set("order_id"))
        is(key("order_id"), java.lang.Long.valueOf(1L), "key")
        val props = section(row, "props")
        is(props("customer_id"), java.lang.Long.valueOf(10L), "the source column is a property too")
        is(props("amount"), java.lang.Double.valueOf(5.5), "amount")
        // Typed as the column is, so the stub's key equals the key a load of the target writes.
        is(section(row, "rels")("r0"), java.lang.Long.valueOf(10L), "r0")
        assert((props.keySet ++ key.keySet) == Set("order_id", "customer_id", "amount"), props.toString)
    }

    test("with no key fields every column is a property") {
        val props = section(Neo4jLoader.rowParams(graph(), fields, Seq("1", "10", "5.5"), 1L), "props")
        assert(props.keySet == Set("order_id", "customer_id", "amount"), props.toString)
        is(props("order_id"), java.lang.Long.valueOf(1L), "order_id")
    }

    // ---- empty cells -------------------------------------------------------

    test("an empty cell sets no property, whatever its type") {
        for (t <- Seq("string", "int", "bigint", "double", "decimal(10,2)", "boolean", "date", "timestamp"); v <- Seq(null, ""))
            assert(convert(t, v) == null, s"$t [$v]")
    }

    test("an empty relationship source cell gives no relationship value and does not fail the row") {
        for (v <- Seq(null, "")) {
            val row = Neo4jLoader.rowParams(keyed, fields, Seq("3", v, "1.0"), 3L)
            assert(section(row, "rels").getOrElse("r0", null) == null, row.toString)
            assert(section(row, "props").getOrElse("customer_id", null) == null, row.toString)
        }
    }

    // ---- failures name the row and the column ------------------------------

    test("an empty key fails naming the row and the column") {
        for (v <- Seq(null, "")) names(failure(keyed, fields, Seq(v, "10", "5.5"), 7L), 7L, "order_id")
        // A composite key with one empty part.
        names(failure(graph(Seq("order_id", "customer_id")), fields, Seq("1", "", "5.5"), 12L), 12L, "customer_id")
    }

    test("abc in an int column fails naming the row and the column") {
        names(failure(keyed, fields, Seq("1", "abc", "5.5"), 4L), 4L, "customer_id")
        names(failure(keyed, fields, Seq("abc", "10", "5.5"), 5L), 5L, "order_id")
    }

    test("an unparseable double, boolean, date or timestamp fails naming the row and the column") {
        for (t <- Seq("double", "decimal(10,2)", "boolean", "date", "timestamp"))
            withClue(t + ": ")(names(failure(graph(), Seq(SchemaField("bad_col", t)), Seq("maybe"), 9L), 9L, "bad_col"))
    }

    test("a batch is 1000 rows") {
        assert(Neo4jLoader.BatchSize == 1000)
    }
}
