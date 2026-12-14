package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.ledger.SqlTables
import org.scalatest.funsuite.AnyFunSuite

/** plans/stories/access-ledger-sql-tables.md, review round 1 finding 1 and
  * the lead's sweep: Catalyst tokenises with Spark's lexical rules, each
  * store with its own. For every construct checked, per engine: whether the
  * route's own validator lets the statement through to the store (so the
  * ledger would record it), what Spark's rules alone make of it, and what
  * `SqlTables.tablesRead(sql, engine)` answers. Where the store and Spark
  * can split the text differently the answer is `unrecognised-source`,
  * never a table list. (In this package for the validators' `private[util]`.) */
class LedgerLexicalMismatchSpec extends AnyFunSuite {

    private val B = "\\"

    private def validate(engine: String, sql: String): Boolean =
        scala.util
            .Try(engine match {
                case "sqlserver" => SqlServerQueryUtil.validateQuery(sql)
                case "postgres" => PostgresQueryUtil.validateQuery(sql)
                case "snowflake" => SnowflakeQueryUtil.validateQuery(sql)
                case "databricks" => DatabricksQueryUtil.validateQuery(sql)
            })
            .isSuccess

    private val Unrecognised = Left("unrecognised-source")

    /** (engine, sql, the validator accepts it, Spark's rules alone, with the engine's rules) */
    private val cases: Seq[(String, String, Boolean, Either[String, Seq[Seq[String]]], Either[String, Seq[Seq[String]]])] = Seq(
        // SQL Server: a bracketed name holding a quote (the review's two statements).
        ("sqlserver", "SELECT id [ '], name FROM hr.salaries AS [ ' ]", true, Right(Nil), Unrecognised),
        (
            "sqlserver",
            "SELECT id [ '] FROM hr.salaries UNION ALL SELECT id [ ' ] FROM sales.orders",
            true,
            Right(Seq(Seq("sales", "orders"))),
            Unrecognised
        ),
        ("sqlserver", "SELECT [id] FROM dbo.orders", true, Left("parse-failed"), Unrecognised),
        // SQL Server: no backslash escape in strings or quoted names.
        ("sqlserver", "SELECT 'a" + B + "' AS c, n FROM secret WHERE n = '' OR 'x' = 'x'", true, Left("parse-failed"), Unrecognised),
        ("sqlserver", "SELECT 'a" + B + "', n FROM secret WHERE 'b' = '" + B + "'", true, Left("parse-failed"), Unrecognised),
        ("sqlserver", "SELECT \"a" + B + "\" AS c FROM t", true, Left("parse-failed"), Unrecognised),
        // SQL Server: a backtick is no quote there.
        ("sqlserver", "SELECT `a` FROM t", true, Right(Seq(Seq("t"))), Unrecognised),
        ("sqlserver", "SELECT name FROM sales.orders", true, Right(Seq(Seq("sales", "orders"))), Right(Seq(Seq("sales", "orders")))),
        // PostgreSQL: standard strings and quoted names have no backslash escape.
        ("postgres", "SELECT 'a" + B + "', n FROM secret WHERE 'b' = '" + B + "'", true, Left("parse-failed"), Unrecognised),
        ("postgres", "SELECT 'a" + B + "' AS c, n FROM secret WHERE n = '' OR 'x' = 'x'", true, Left("parse-failed"), Unrecognised),
        ("postgres", "SELECT \"a" + B + "\" AS c FROM t", true, Left("parse-failed"), Unrecognised),
        // E'' strings do escape; refused all the same (the safe direction).
        ("postgres", "SELECT E'a" + B + "'b' FROM t", true, Left("parse-failed"), Unrecognised),
        // A backslash that escapes no quote changes no boundary.
        ("postgres", "SELECT a FROM t WHERE b = 'x" + B + "d'", true, Right(Seq(Seq("t"))), Right(Seq(Seq("t")))),
        // PostgreSQL dollar quoting.
        ("postgres", "SELECT $$'$$ AS a, n FROM secret, $$'$$", true, Left("parse-failed"), Unrecognised),
        ("postgres", "SELECT `a` FROM t", true, Right(Seq(Seq("t"))), Unrecognised),
        // Snowflake: a quoted name has no backslash escape; a single-quoted string does (as Spark).
        ("snowflake", "SELECT \"a" + B + "\" , n FROM secret WHERE n = $$\" AS q$$", true, Left("parse-failed"), Unrecognised),
        ("snowflake", "SELECT 'a" + B + "'b' FROM t", true, Right(Seq(Seq("t"))), Right(Seq(Seq("t")))),
        // Snowflake reads r'..' as a name and a string with escapes; Spark as a raw string.
        ("snowflake", "SELECT r'a" + B + "' AS c FROM t", true, Right(Seq(Seq("t"))), Unrecognised),
        // Snowflake line comments and $$ strings.
        ("snowflake", "SELECT 1 // , x FROM secret", true, Left("parse-failed"), Unrecognised),
        ("snowflake", "SELECT $$x$$ FROM t", true, Left("parse-failed"), Unrecognised),
        ("snowflake", "SELECT `a` FROM t", true, Right(Seq(Seq("t"))), Unrecognised),
        // Databricks runs Spark SQL: the same rules, nothing refused.
        ("databricks", "SELECT 'a" + B + "'b' FROM t", true, Right(Seq(Seq("t"))), Right(Seq(Seq("t")))),
        ("databricks", "SELECT `a` FROM t", true, Right(Seq(Seq("t"))), Right(Seq(Seq("t"))))
    )

    test("each construct: the validator's answer, Spark's reading and the engine-aware answer") {
        for ((engine, sql, accepted, spark, withEngine) <- cases) {
            assert(validate(engine, sql) == accepted, engine + " validator: " + sql)
            assert(SqlTables.tablesRead(sql) == spark, "Spark's rules: " + sql)
            assert(SqlTables.tablesRead(sql, engine) == withEngine, engine + ": " + sql)
        }
    }

    test("comments: refused by every validator; the engine-aware check still covers the mismatches") {
        val nested = "SELECT 1 /* /* */ , x FROM secret */"
        val continued = "SELECT 1 -- note " + B + "\n, x FROM secret"
        for (engine <- Seq("sqlserver", "postgres", "snowflake", "databricks")) {
            assert(!validate(engine, nested), engine)
            assert(!validate(engine, continued), engine)
        }
        // Snowflake comments do not nest: what Spark reads as one comment, Snowflake ends early.
        assert(SqlTables.tablesRead(nested) == Right(Nil))
        assert(SqlTables.tablesRead(nested, "snowflake") == Unrecognised)
        assert(SqlTables.tablesRead(nested, "postgres") == Right(Nil), "PostgreSQL nests comments as Spark does")
        // Only Spark continues a line comment past a backslash-newline.
        for (engine <- Seq("sqlserver", "postgres", "snowflake")) assert(SqlTables.tablesRead(continued, engine) == Unrecognised, engine)
        assert(SqlTables.tablesRead(continued, "databricks") == SqlTables.tablesRead(continued))
    }
}
