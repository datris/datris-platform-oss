package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import org.scalatest.funsuite.AnyFunSuite

/** plans/stories/access-ledger-sql-tables.md, the lead's rulings on
  * `SqlTables`' plan walk: a positive allowlist (ruling 2), `FROM ONLY`
  * (ruling 3), statements that are not queries (ruling 4), and the nesting
  * pre-check that keeps deep statements away from Catalyst's recursive
  * descent. Pure. */
class SqlTablesAllowlistSpec extends AnyFunSuite {

    private def read(sql: String) = SqlTables.tablesRead(sql)

    // ------------------------------------------------------------ ruling 2

    test("a table function not on the fixed list is unrecognised-source, never 'no table'") {
        // SQL Server's old hint form: Catalyst parses `orders (NOLOCK)` as a
        // call of a table function named orders.
        assert(read("SELECT * FROM orders (NOLOCK)") == Left("unrecognised-source"))
        // A reader function.
        assert(read("SELECT * FROM read_files('s3://bucket/path')") == Left("unrecognised-source"))
        assert(read("SELECT * FROM orders JOIN my_reader(1) r ON true") == Left("unrecognised-source"))
        // TABLE(f(...)) with f not on the list.
        assert(read("SELECT * FROM TABLE(my_reader(1))") == Left("unrecognised-source"))
    }

    test("every table function on the fixed list reads no table") {
        for (f <- Seq("range(3)", "explode(array(1))", "explode_outer(array(1))", "posexplode(array(1))", "inline(array(struct(1)))", "stack(1, 1)"))
            assert(read("SELECT * FROM " + f) == Right(Nil), f)
        assert(read("SELECT * FROM generate_series(1, 3)") == Right(Nil))
        assert(read("SELECT * FROM json_tuple('{}', 'a')") == Right(Nil))
        assert(read("SELECT * FROM RANGE(3)") == Right(Nil), "case-insensitive")
        // LATERAL VIEW of a listed generator over a real table: the table.
        assert(read("SELECT x FROM events LATERAL VIEW explode(tags) t AS x") == Right(Seq(Seq("events"))))
        assert(read("SELECT x FROM events LATERAL VIEW my_gen(tags) t AS x") == Left("unrecognised-source"))
    }

    test("a query on files (format.`path`) is unrecognised-source, not a table") {
        assert(read("SELECT * FROM delta.`/mnt/data/trades`") == Left("unrecognised-source"))
        assert(read("SELECT * FROM parquet.`s3://bucket/p`") == Left("unrecognised-source"))
        // A schema that happens to be named like a format is still a schema.
        assert(read("SELECT * FROM json.events") == Right(Seq(Seq("json", "events"))))
    }

    test("IDENTIFIER('...') is unrecognised-source") {
        assert(read("SELECT * FROM IDENTIFIER('main.default.orders')") == Left("unrecognised-source"))
    }

    test("a subquery in a table function's argument or an inline row is walked") {
        assert(read("SELECT * FROM explode((SELECT collect_list(id) FROM secret))") == Right(Seq(Seq("secret"))))
        assert(read("SELECT * FROM VALUES ((SELECT max(id) FROM secret)) AS v(x)") == Right(Seq(Seq("secret"))))
    }

    test("the operators the walk passes through keep their tables") {
        assert(read("SELECT a, count(*) FROM t GROUP BY a HAVING count(*) > (SELECT 1 FROM h)") == Right(Seq(Seq("t"), Seq("h"))))
        assert(read("SELECT /*+ BROADCAST(b) */ * FROM a JOIN b ON true") == Right(Seq(Seq("a"), Seq("b"))))
        assert(read("SELECT sum(x) OVER w FROM t WINDOW w AS (PARTITION BY y)") == Right(Seq(Seq("t"))))
        assert(read("SELECT * FROM t PIVOT (sum(v) FOR k IN ('a', 'b'))") == Right(Seq(Seq("t"))))
        assert(read("SELECT * FROM t TABLESAMPLE (10 PERCENT)") == Right(Seq(Seq("t"))))
        assert(read("SELECT DISTINCT a FROM t ORDER BY a LIMIT 5 OFFSET 2") == Right(Seq(Seq("t"))))
    }

    test("TRANSFORM (a script) is not a query the walk understands") {
        assert(read("SELECT TRANSFORM(a) USING 'cat' AS (b) FROM t").isLeft)
    }

    // ------------------------------------------------------------ ruling 3

    test("PostgreSQL FROM ONLY is unrecognised-source (it parses as a table named only)") {
        assert(read("SELECT * FROM ONLY orders") == Left("unrecognised-source"))
        assert(read("SELECT * FROM only orders WHERE id = 1") == Left("unrecognised-source"))
        assert(read("SELECT * FROM a JOIN ONLY orders ON true") == Left("unrecognised-source"))
        // A table really named `only` with no alias is just a table.
        assert(read("SELECT * FROM only") == Right(Seq(Seq("only"))))
        assert(read("SELECT * FROM s.only o") == Right(Seq(Seq("s", "only"))))
    }

    // ------------------------------------------------------------ ruling 4

    test("a statement that is not a query is not-a-query") {
        for (
            sql <- Seq(
                "DESCRIBE TABLE orders",
                "SHOW TABLES",
                "USE analytics",
                "INSERT INTO x SELECT * FROM y",
                "CREATE TABLE x AS SELECT * FROM y",
                "DROP TABLE orders",
                "DELETE FROM orders WHERE id = 1",
                "UPDATE orders SET a = 1",
                "MERGE INTO x USING y ON x.id = y.id WHEN MATCHED THEN DELETE",
                "WITH s AS (SELECT * FROM y) INSERT INTO x SELECT * FROM s",
                "CACHE TABLE orders"
            )
        ) {
            val r = read(sql)
            assert(r == Left("not-a-query") || r == Left("parse-failed"), sql + ": " + r)
        }
        assert(read("DESCRIBE TABLE orders") == Left("not-a-query"))
        assert(read("INSERT INTO x SELECT * FROM y") == Left("not-a-query"))
        // EXPLAIN and SET do not parse in Spark 3.5's parsePlan.
        assert(read("EXPLAIN SELECT * FROM orders").isLeft)
        assert(read("SET search_path = finance").isLeft)
    }

    // ------------------------------------------------------------ nesting

    test("nesting deeper than the cap is too-deep without reaching the parser; brackets in strings and comments do not count") {
        val over = "SELECT " + ("(" * (SqlTables.MaxNesting + 1)) + "1" + (")" * (SqlTables.MaxNesting + 1)) + " FROM t"
        assert(read(over) == Left("too-deep"))
        val at = "SELECT " + ("(" * 20) + "1" + (")" * 20) + " FROM t"
        assert(read(at) == Right(Seq(Seq("t"))))
        val quoted = "SELECT '" + ("(" * 500) + "' AS s, `" + ("(" * 500) + "` FROM t /* " + ("(" * 500) + " */ -- " + ("(" * 500) + "\n"
        assert(SqlTables.nesting(quoted) == 0)
        assert(read(quoted) == Right(Seq(Seq("t"))))
        assert(SqlTables.nesting("SELECT 'it\\'s (' , (1) FROM t") == 1)
    }

    test("a long chain that overflows without brackets still answers Left, and the parser works afterwards") {
        // No brackets, so the pre-check passes it; Catalyst's own recursion
        // may or may not overflow on this thread. Either way: an answer.
        val chain = "SELECT * FROM t" + (" UNION ALL SELECT * FROM t" * 3000)
        assert(chain.length < SqlTables.MaxLength)
        val out =
            try read(chain)
            catch { case t: Throwable => fail("tablesRead threw " + t) }
        assert(out == Right(Seq(Seq("t"))) || out.isLeft, out)
        assert(read("SELECT * FROM after") == Right(Seq(Seq("after"))))
    }

    // ------------------------------------------------------------ review round 1

    test("a subquery in a named WINDOW clause is walked (ORDER BY and PARTITION BY)") {
        assert(read("SELECT sum(x) OVER w FROM a WINDOW w AS (ORDER BY (SELECT max(y) FROM secret))") == Right(Seq(Seq("a"), Seq("secret"))))
        assert(read("SELECT sum(x) OVER w FROM a WINDOW w AS (PARTITION BY (SELECT max(y) FROM secret))") == Right(Seq(Seq("a"), Seq("secret"))))
        // the inline form, as before
        assert(read("SELECT sum(x) OVER (ORDER BY (SELECT max(y) FROM secret)) FROM a") == Right(Seq(Seq("a"), Seq("secret"))))
    }

    test("no allowlisted operator holds expressions in a container the walk does not open") {
        // QueryPlan.expressions opens Seq and Option only; SqlTables.expressionsOf
        // also opens Maps and tuples. Every constructor field of an allowlisted
        // node whose type holds a Map, a tuple or an untyped value is listed
        // here, so a Spark upgrade that adds one fails this case until the walk
        // is checked against it.
        def mentions(t: java.lang.reflect.Type): Boolean = t match {
            case p: java.lang.reflect.ParameterizedType => mentions(p.getRawType) || p.getActualTypeArguments.exists(mentions)
            case c: Class[_] =>
                classOf[scala.collection.Map[_, _]].isAssignableFrom(c) || c.getName.startsWith("scala.Tuple") || c == classOf[Object]
            case _: java.lang.reflect.WildcardType | _: java.lang.reflect.TypeVariable[_] => true
            case _ => false
        }
        val found = (SqlTables.Operators ++ SqlTables.Sources).flatMap { c =>
            val ctor = c.getConstructors.maxBy(_.getParameterCount)
            ctor.getGenericParameterTypes.zipWithIndex.collect { case (t, i) if mentions(t) => c.getSimpleName + "#" + i }
        }.toSet
        assert(
            found == Set(
                "WithWindowDefinition#0", // Map[String, WindowSpecDefinition]: opened by expressionsOf
                "UnresolvedWith#1", // Seq[(String, SubqueryAlias)]: the CTE bodies, walked as plans
                "UnresolvedHint#1", // Seq[Any] hint parameters: opened by expressionsOf
                "Generate#1", // Seq[Int] unrequiredChildIndex: no expression
                "RepartitionByExpression#2", // Option[Int] optNumPartitions: no expression
                "RepartitionByExpression#3" // Option[Long] optAdvisoryPartitionSize: no expression
            ),
            "fields to check against expressionsOf: " + found
        )
        // and expressionsOf reaches into each of them
        val w = org.apache.spark.sql.catalyst.parser.CatalystSqlParser
            .parsePlan("SELECT sum(x) OVER w FROM a WINDOW w AS (ORDER BY (SELECT 1 FROM s))")
            .collectFirst { case n: org.apache.spark.sql.catalyst.plans.logical.WithWindowDefinition => n }
            .get
        assert(w.expressions.isEmpty || !w.expressions.exists(_.exists(_.isInstanceOf[org.apache.spark.sql.catalyst.expressions.SubqueryExpression])))
        assert(SqlTables.expressionsOf(w).exists(_.exists(_.isInstanceOf[org.apache.spark.sql.catalyst.expressions.SubqueryExpression])))
    }

    test("SQL Server and Snowflake: a CTE whose body names itself is unrecognised-source; PostgreSQL and Spark read the table") {
        val sql = "WITH orders AS (SELECT 1 AS n UNION ALL SELECT n+1 FROM orders WHERE n<5) SELECT * FROM orders"
        assert(SqlTables.tablesRead(sql, "sqlserver") == Left("unrecognised-source"))
        assert(SqlTables.tablesRead(sql, "snowflake") == Left("unrecognised-source"))
        assert(SqlTables.tablesRead(sql, "postgres") == Right(Seq(Seq("orders"))))
        assert(SqlTables.tablesRead(sql, "databricks") == Right(Seq(Seq("orders"))))
        // Case-insensitive, and only the CTE's own name: an earlier CTE is still a CTE.
        assert(SqlTables.tablesRead("WITH a AS (SELECT * FROM t), b AS (SELECT * FROM a) SELECT * FROM b", "sqlserver") == Right(Seq(Seq("t"))))
        assert(SqlTables.tablesRead("WITH Orders AS (SELECT * FROM ORDERS) SELECT * FROM orders", "sqlserver") == Left("unrecognised-source"))
        // A qualified name in the body is a table.
        assert(SqlTables.tablesRead("WITH orders AS (SELECT * FROM dbo.orders) SELECT * FROM orders", "sqlserver") == Right(Seq(Seq("dbo", "orders"))))
    }

    test("Databricks FROM STREAM is unrecognised-source (it parses as a table named stream)") {
        assert(read("SELECT * FROM STREAM orders") == Left("unrecognised-source"))
        assert(read("SELECT * FROM stream") == Right(Seq(Seq("stream"))))
    }

    test("time travel on a CTE name is not a table") {
        assert(read("WITH t AS (SELECT 1) SELECT * FROM t VERSION AS OF 1") == Right(Nil))
        assert(read("SELECT * FROM t VERSION AS OF 1") == Right(Seq(Seq("t"))))
    }
}
