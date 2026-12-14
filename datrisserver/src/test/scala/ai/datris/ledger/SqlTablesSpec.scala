package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import org.scalatest.funsuite.AnyFunSuite

/** plans/stories/access-ledger-sql-tables.md, Acceptance, `SqlTablesSpec`:
  * the tables a caller's SQL reads, from Spark Catalyst's
  * `CatalystSqlParser.parsePlan` (Decision 1). Pure: no SparkSession, no
  * catalog, no connection.
  *
  * Seam (does not exist at ddbcefb0; the implementation adds it):
  * {{{
  * // ai.datris.ledger.SqlTables (new, pure)
  * object SqlTables {
  *     // Left(reason) or the distinct multi-part names read, each as written
  *     // (Catalyst keeps the case; backticks are removed). Never throws, not
  *     // even StackOverflowError. Reasons: "parse-failed", "too-long" (over
  *     // 100,000 characters), "too-many-tables" (over 50 distinct tables).
  *     def tablesRead(sql: String): Either[String, Seq[Seq[String]]]
  * }
  * }}}
  *
  * What Step 1's spike found with Spark 3.5.9 (recorded per Decision 2 item
  * below): parsePlan needs no active SparkSession; the first call costs about
  * 250 ms (parser and lexer set-up), later ones under 1 ms. */
class SqlTablesSpec extends AnyFunSuite {

    private def read(sql: String): Either[String, Seq[Seq[String]]] = SqlTables.tablesRead(sql)

    private def tables(sql: String): Seq[Seq[String]] = read(sql) match {
        case Right(t) => t
        case Left(reason) => fail("expected the tables of: " + sql + ", got Left(" + reason + ")")
    }

    private def tableSet(sql: String): Set[Seq[String]] = {
        val t = tables(sql)
        assert(t.distinct.size == t.size, "each table once: " + t)
        t.toSet
    }

    private def parseFailed(sql: String): Unit = assert(read(sql) == Left("parse-failed"), sql)

    // ------------------------------------------------------------ the named cases

    test("one table") {
        assert(tables("SELECT * FROM orders") == Seq(Seq("orders")))
        assert(tables("SELECT id, total FROM public.orders WHERE total > 10") == Seq(Seq("public", "orders")))
        // One trailing semicolon is one statement.
        assert(tables("SELECT * FROM orders;") == Seq(Seq("orders")))
        // A statement that reads nothing.
        assert(tables("SELECT 1") == Nil)
    }

    test("a three-part name keeps its parts") {
        assert(tables("SELECT * FROM analytics.public.trades") == Seq(Seq("analytics", "public", "trades")))
        // Case and backtick quoting as written; Catalyst drops the backticks.
        assert(tables("SELECT * FROM `Main`.`Default`.`My Table`") == Seq(Seq("Main", "Default", "My Table")))
        assert(tables("SELECT * FROM ANALYTICS.Public.Trades") == Seq(Seq("ANALYTICS", "Public", "Trades")))
    }

    test("joins and unions list every table once") {
        assert(
            tableSet("SELECT * FROM a JOIN b ON a.id = b.id LEFT JOIN s.c ON c.id = a.id UNION SELECT * FROM d UNION ALL SELECT * FROM a") ==
                Set(Seq("a"), Seq("b"), Seq("s", "c"), Seq("d"))
        )
        assert(tableSet("SELECT * FROM a, b, a") == Set(Seq("a"), Seq("b")))
        assert(tableSet("SELECT * FROM t1 NATURAL JOIN t2 FULL OUTER JOIN t3 USING (id)") == Set(Seq("t1"), Seq("t2"), Seq("t3")))
        // The same table read twice, under two aliases, is one entry.
        assert(tables("SELECT * FROM orders x JOIN orders y ON x.id = y.parent") == Seq(Seq("orders")))
        assert(tableSet("SELECT * FROM a INTERSECT SELECT * FROM b EXCEPT SELECT * FROM c") == Set(Seq("a"), Seq("b"), Seq("c")))
    }

    test("a CTE name is not a table, the tables inside it are") {
        assert(tables("WITH recent AS (SELECT * FROM raw.orders WHERE ts > 0) SELECT * FROM recent") == Seq(Seq("raw", "orders")))
        assert(
            tableSet("WITH a1 AS (SELECT * FROM x), b1 AS (SELECT * FROM a1 JOIN y ON true) SELECT * FROM b1 JOIN z ON true") ==
                Set(Seq("x"), Seq("y"), Seq("z"))
        )
        // CTE names compare case-insensitively (Spark, PostgreSQL, Snowflake and
        // SQL Server all treat an unquoted CTE name so).
        assert(tables("WITH Recent AS (SELECT * FROM raw.o) SELECT * FROM recent") == Seq(Seq("raw", "o")))
    }

    test("a CTE that shadows a real table name: the body's reference is the real table") {
        // A non-recursive CTE's body cannot see the CTE itself: `orders` inside
        // it is the table. Subtracting every CTE name from every reference would
        // record nothing for a statement that read orders.
        assert(tables("WITH orders AS (SELECT * FROM orders WHERE total > 10) SELECT * FROM orders") == Seq(Seq("orders")))
        // A qualified name is never the CTE.
        assert(tables("WITH orders AS (SELECT 1 AS id) SELECT * FROM orders JOIN public.orders p ON p.id = orders.id") == Seq(Seq("public", "orders")))
        // A CTE defined inside a subquery does not hide a same-named table outside it.
        read("SELECT * FROM (WITH c AS (SELECT * FROM a) SELECT * FROM c) z JOIN c ON true") match {
            case Left(_) => () // unresolved is a safe answer
            case Right(t) => assert(t.toSet == Set(Seq("a"), Seq("c")), "the outer c is the table c: " + t)
        }
    }

    test("a table in a WHERE subquery is found") {
        assert(
            tableSet("SELECT * FROM a WHERE x IN (SELECT y FROM b) AND EXISTS (SELECT 1 FROM c WHERE c.k = a.k)") ==
                Set(Seq("a"), Seq("b"), Seq("c"))
        )
        // scalar subqueries in the select list, nested derived tables, LATERAL
        assert(tableSet("SELECT (SELECT max(z) FROM d) AS m FROM a") == Set(Seq("a"), Seq("d")))
        assert(
            tableSet("SELECT * FROM public.orders o WHERE o.id IN (SELECT id FROM (SELECT id FROM inner_t) z)") ==
                Set(Seq("public", "orders"), Seq("inner_t"))
        )
        assert(tableSet("SELECT * FROM orders o, LATERAL (SELECT * FROM items i WHERE i.o = o.id) x") == Set(Seq("orders"), Seq("items")))
        // a subquery inside a CTE body
        assert(
            tableSet("WITH w AS (SELECT * FROM a WHERE k IN (SELECT k FROM b)) SELECT * FROM w") == Set(Seq("a"), Seq("b"))
        )
    }

    test("VALUES and table functions read no table") {
        assert(tables("SELECT * FROM VALUES (1), (2) AS v(x)") == Nil)
        assert(tables("SELECT * FROM range(10)") == Nil)
        assert(tables("SELECT * FROM explode(array(1, 2))") == Nil)
        assert(tables("SELECT * FROM generate_series(1, 10)") == Nil)
        // a table beside a table function: the table only
        assert(tables("SELECT * FROM orders JOIN range(3) r ON true") == Seq(Seq("orders")))
    }

    test("unparseable text is Left(parse-failed), never an exception") {
        parseFailed("SELEC * FORM orders")
        parseFailed("this is not sql")
        parseFailed("SELECT * FROM orders WHERE (")
        parseFailed("")
        parseFailed("   ")
        assert(read(null).isLeft, "null is unparseable, not an exception")
    }

    test("over 100,000 characters is Left(too-long)") {
        def ofLength(n: Int): String = {
            val head = "SELECT * FROM t WHERE a = '"
            val s = head + ("x" * (n - head.length - 1)) + "'"
            assert(s.length == n)
            s
        }
        // At the cap the statement is parsed.
        assert(tables(ofLength(100000)) == Seq(Seq("t")))
        // One character over is not parsed at all.
        assert(read(ofLength(100001)) == Left("too-long"))
        assert(read("SELECT * FROM t" + (" " * 200000)) == Left("too-long"), "whitespace counts: the text as received")
    }

    test("over 50 tables is Left(too-many-tables)") {
        def from(n: Int): String = "SELECT * FROM " + (1 to n).map("t" + _).mkString(", ")
        assert(tables(from(50)).size == 50)
        assert(read(from(51)) == Left("too-many-tables"))
        // Distinct tables are counted: one table named 60 times is one table.
        assert(tables("SELECT * FROM " + Seq.fill(60)("t").zipWithIndex.map { case (t, i) => t + " a" + i }.mkString(", ")) == Seq(Seq("t")))
        // Tables in subqueries and CTE bodies count too.
        val spread = "WITH c AS (SELECT * FROM " + (1 to 20).map("c" + _).mkString(", ") + ") SELECT * FROM c, " +
            (1 to 20).map("m" + _).mkString(", ") + " WHERE k IN (SELECT k FROM " + (1 to 11).map("s" + _).mkString(", ") + ")"
        assert(read(spread) == Left("too-many-tables"))
    }

    // ------------------------------------------------------------ adversarial

    test("deeply nested SQL under the cap: no exception escapes (a StackOverflowError included)") {
        // 4,000 nested derived tables: about 72,000 characters, under the cap.
        // Catalyst's recursive descent overflows the stack well before this
        // depth (Step 1's spike: from about 500 levels on a test thread).
        val n = 4000
        val deep = "SELECT * FROM " + ("(SELECT * FROM " * n) + "t" + (") x" * n)
        assert(deep.length < 100000)
        val out =
            try read(deep)
            catch { case t: Throwable => fail("tablesRead threw " + t.getClass.getName + "; it must answer Left instead") }
        out match {
            case Left(reason) => assert(reason.nonEmpty)
            case Right(t) => assert(t == Seq(Seq("t")), "if it does parse, the one table: " + t)
        }
        // And the parser still works afterwards.
        assert(tables("SELECT * FROM after_overflow") == Seq(Seq("after_overflow")))
    }

    test("several statements separated by ; are Left(parse-failed)") {
        parseFailed("SELECT * FROM a; SELECT * FROM b")
        parseFailed("SELECT * FROM a; DROP TABLE b")
    }

    test("comments do not hide or invent a table") {
        assert(tables("SELECT * FROM a -- , secret_table\n") == Seq(Seq("a")))
        assert(tables("SELECT * FROM a /* JOIN secret_table ON true */") == Seq(Seq("a")))
        // A comment between FROM and the name hides nothing.
        assert(tables("SELECT * FROM/**/hidden_by_comment") == Seq(Seq("hidden_by_comment")))
        // A line comment ends at the newline: the next line is read.
        assert(tableSet("SELECT * FROM a --\n, b") == Set(Seq("a"), Seq("b")))
    }

    test("time travel names the table it reads") {
        // Spark 3.5 (and Databricks) syntax: the relation sits inside a
        // RelationTimeTravel node, not as a plain child.
        assert(tables("SELECT * FROM t VERSION AS OF 3") == Seq(Seq("t")))
        assert(tables("SELECT * FROM main.default.t TIMESTAMP AS OF '2024-01-01'") == Seq(Seq("main", "default", "t")))
    }

    test("a write statement never reads as 'no table'") {
        // The four validators refuse these before the store (they start with
        // neither SELECT nor WITH, or hold a blocked keyword), so the routes do
        // not record them; tablesRead must still never call one a read of nothing.
        for (
            (sql, source) <- Seq(
                "INSERT INTO x SELECT * FROM y" -> Seq("y"),
                "CREATE TABLE x AS SELECT * FROM y" -> Seq("y"),
                "MERGE INTO x USING y ON x.id = y.id WHEN MATCHED THEN DELETE" -> Seq("y"),
                "WITH s AS (SELECT * FROM y) INSERT INTO x SELECT * FROM s" -> Seq("y")
            )
        )
            read(sql) match {
                case Left(_) => ()
                case Right(t) => assert(t.contains(source), sql + " reads " + source + ": " + t)
            }
    }

    // ------------------------------------------------------------ Decision 2, one case per listed limit

    // SQL Server

    test("dialect: SQL Server bracketed names are Left(parse-failed)") {
        parseFailed("SELECT * FROM [dbo].[orders]")
        parseFailed("SELECT [id] FROM [sales].[dbo].[orders]")
    }

    test("dialect: SQL Server TOP n is Left(parse-failed); TOP (n) parses and names the right table") {
        parseFailed("SELECT TOP 10 * FROM dbo.orders")
        parseFailed("SELECT TOP 10 id FROM dbo.orders")
        // Found by Step 1: Catalyst reads TOP (10) as a function call aliased
        // to the next name; the table is still the one SQL Server reads.
        assert(tables("SELECT TOP (10) id FROM dbo.orders") == Seq(Seq("dbo", "orders")))
    }

    test("dialect: SQL Server WITH (NOLOCK) parses and names the right table; the alias form is Left(parse-failed)") {
        // Found by Step 1: Catalyst reads `WITH (NOLOCK)` after a name as a
        // table alias `WITH` with a column alias list. The table is right.
        assert(tables("SELECT * FROM dbo.orders WITH (NOLOCK)") == Seq(Seq("dbo", "orders")))
        assert(tables("SELECT * FROM orders WITH (NOLOCK) WHERE id = 1") == Seq(Seq("orders")))
        parseFailed("SELECT * FROM orders AS o WITH (NOLOCK)")
        parseFailed("SELECT * FROM dbo.orders (NOLOCK)")
        // NOT pinned: `SELECT * FROM orders (NOLOCK)` (one-part name, old hint
        // form) parses as a table-valued function call `orders(NOLOCK)` and so
        // reads no table: a finding reported to the owner.
    }

    test("dialect: SQL Server #temp tables are Left(parse-failed)") {
        parseFailed("SELECT * FROM #staging")
        parseFailed("SELECT * FROM ##global_staging")
    }

    // PostgreSQL

    test("dialect: PostgreSQL :: casts are Left(parse-failed)") {
        parseFailed("SELECT 1::int")
        parseFailed("SELECT id::text FROM public.orders")
    }

    test("dialect: PostgreSQL double-quoted table names are Left(parse-failed)") {
        parseFailed("SELECT * FROM \"Orders\"")
        parseFailed("SELECT * FROM public.\"Orders\"")
        // Found by Step 1: in a column position Catalyst reads "id" as a string
        // literal; the table is still the right one.
        assert(tables("SELECT \"id\" FROM orders") == Seq(Seq("orders")))
    }

    test("dialect: PostgreSQL DISTINCT ON parses and names the right table") {
        // Found by Step 1: not unresolved. Catalyst reads `ON (a)` as a function
        // call aliased `a`; the table read is right.
        assert(tables("SELECT DISTINCT ON (customer_id) customer_id, total FROM public.orders") == Seq(Seq("public", "orders")))
    }

    test("dialect: PostgreSQL dollar quoting is Left(parse-failed)") {
        parseFailed("SELECT $$hello$$ FROM orders")
        parseFailed("SELECT $tag$hello$tag$ FROM orders")
    }

    // Snowflake

    test("dialect: Snowflake QUALIFY is Left(parse-failed)") {
        parseFailed("SELECT a FROM t QUALIFY row_number() OVER (PARTITION BY a ORDER BY b) = 1")
        parseFailed("SELECT a, row_number() OVER (ORDER BY a) rn FROM t QUALIFY rn = 1")
    }

    test("dialect: Snowflake : path access is Left(parse-failed)") {
        parseFailed("SELECT v:customer.name FROM raw.events")
        parseFailed("SELECT v:id FROM raw.events")
    }

    test("dialect: Snowflake FLATTEN parses; the table beside it is found, FLATTEN reads none") {
        // Found by Step 1: not unresolved. LATERAL FLATTEN(input => ...) is a
        // table-valued function call (reads no table) beside a real table.
        assert(tables("SELECT f.value FROM raw.events e, LATERAL FLATTEN(input => e.v) f") == Seq(Seq("raw", "events")))
        assert(tables("SELECT * FROM TABLE(FLATTEN(input => parse_json('[1, 2]')))") == Nil)
    }

    test("dialect: Snowflake $1 columns are Left(parse-failed)") {
        parseFailed("SELECT $1, $2 FROM raw.events")
        parseFailed("SELECT $1 FROM @my_stage")
    }

    // Databricks

    test("dialect: Databricks syntax newer than Spark 3.5 (pipe syntax) is Left(parse-failed)") {
        parseFailed("FROM main.default.orders |> SELECT id")
        // NOT pinned: `SELECT * FROM IDENTIFIER('main.default.orders')` parses
        // (Spark 3.5 has the IDENTIFIER clause) into PlanWithUnresolvedIdentifier,
        // which holds no UnresolvedRelation, so a plain walk reads no table: a
        // finding reported to the owner.
    }
}
