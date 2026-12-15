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

    // Review round 2, finding 2. Every validator refuses `--` and `/*` today, but the
    // validators are a separate layer and are NOT the guard here: tablesRead must be right
    // on its own, so these are checked without the validator.
    test("a /*+ hint and a -- comment ended by \\r: Spark and the engine disagree, so unresolved (validators not the guard)") {
        val hint = "SELECT /*+ h(' */ id FROM secret -- ') */ 1"
        val crPg = "SELECT 1 -- c\r , 'a" + B + "' FROM secret --'"
        val crMs = "SELECT id -- c\r [ '], name FROM hr.salaries AS [ ' ]"
        for (engine <- Seq("sqlserver", "postgres", "snowflake")) {
            assert(SqlTables.tablesRead(hint, engine) == Unrecognised, engine + ": " + hint)
        }
        assert(SqlTables.tablesRead(crPg, "postgres") == Unrecognised, crPg)
        assert(SqlTables.tablesRead(crMs, "sqlserver") == Unrecognised, crMs)
        // Databricks runs Spark itself: a hint stays a hint.
        assert(SqlTables.tablesRead(hint, "databricks") == SqlTables.tablesRead(hint))
        // An ordinary comment ended by \r still reads as before.
        assert(SqlTables.tablesRead("SELECT a -- note\rFROM t", "postgres") == Right(Seq(Seq("t"))))
    }

    // Review round 2, finding 3.
    test("time travel inside a CTE that names itself is unresolved on SQL Server, as a plain self-reference is") {
        val sql = "WITH t AS (SELECT * FROM t FOR SYSTEM_TIME AS OF '2024-01-01') SELECT * FROM t"
        assert(SqlTables.tablesRead(sql, "sqlserver") == Unrecognised, sql)
    }

    // Review round 2, finding 4 (lead ruling: only identifiers whose case mapping is odd).
    test("an identifier that case-folds to a different ASCII name is unresolved; an ordinary non-ASCII name resolves") {
        for (c <- Seq("\u017f", "\u0131", "\u212a"); engine <- Seq("sqlserver", "postgres", "snowflake", "databricks")) {
            val sql = "SELECT 1 FROM hr." + c + "alaries"
            val r = SqlTables.tablesRead(sql, engine)
            // ſ and ı lex as letters and reach the folding check; Spark's lexer refuses the Kelvin sign
            // outright (parse-failed). Either way the read is unresolved, never a clean table name.
            if (c == "\u212a") assert(r.isLeft, engine + ": U+212a " + r)
            else assert(r == Unrecognised, engine + ": U+" + Integer.toHexString(c.charAt(0).toInt))
        }
        // An ordinary non-ASCII name is not refused by this rule. Spark's lexer takes only ASCII letters
        // in a bare name (it upper-cases the stream, which is how ſ and ı get through as S and I), so a
        // bare `données` was parse-failed on every engine before this rule and still is; quoted, on
        // Databricks (backticks are Spark's own quotes there), it resolves.
        assert(SqlTables.tablesRead("SELECT 1 FROM ventes.`donn\u00e9es`", "databricks") == Right(Seq(Seq("ventes", "donn\u00e9es"))))
        assert(SqlTables.tablesRead("SELECT 1 FROM ventes.donn\u00e9es", "postgres") == Left("parse-failed"), "unchanged by this rule")
        assert(!SqlTables.foldsOddly("donn\u00e9es") && !SqlTables.foldsOddly("orders"))
        assert(SqlTables.foldsOddly("\u017fecret") && SqlTables.foldsOddly("\u0131d") && SqlTables.foldsOddly("\u212aey"))
    }

    // Review round 3, finding 1: Spark does not nest a `/*+`; PostgreSQL and SQL Server do.
    test("a /*+ inside a block comment is unresolved on the engines that nest comments") {
        val sql = "SELECT 1 /* /*+ */ , ' */ FROM secret -- '"
        for (engine <- Seq("postgres", "sqlserver", "snowflake")) assert(SqlTables.tablesRead(sql, engine) == Unrecognised, engine + ": " + sql)
        // A nested ordinary comment on PostgreSQL still reads as before.
        assert(SqlTables.tablesRead("SELECT 1 /* a /* b */ c */ FROM t", "postgres") == Right(Seq(Seq("t"))))
    }

    // Review round 3, finding 2: ſ, ı and the Kelvin sign can turn a word into a keyword.
    test("text holding a character Spark folds to an ASCII letter is unresolved on every engine") {
        for (c <- Seq("\u017f", "\u0131", "\u212a"); engine <- Seq(null, "sqlserver", "postgres", "snowflake", "databricks")) {
            val sql = "SELECT * FROM value" + c + " (1)"
            assert(SqlTables.tablesRead(sql, engine) == Unrecognised, engine + ": U+" + Integer.toHexString(c.charAt(0).toInt))
            assert(SqlTables.tablesRead("SELECT 'a" + c + "' FROM t", engine) == Unrecognised, "anywhere in the text: " + engine)
        }
        assert(SqlTables.tablesRead("SELECT * FROM values (1)", "postgres") == Right(Nil), "the plain keyword is unchanged")
    }

    // Review round 3, finding 3: CTE names are checked, and before a reference is skipped as a CTE.
    test("a CTE name that folds oddly is unresolved") {
        val longS = "WITH `\u017f` AS (SELECT 1) SELECT * FROM s"
        val kelvin = "WITH k AS (SELECT 1) SELECT * FROM `\u212a`"
        val sharpS = "WITH `\u00df` AS (SELECT 1) SELECT * FROM ss"
        for (sql <- Seq(longS, kelvin, sharpS)) assert(SqlTables.tablesRead(sql, "databricks") == Unrecognised, sql)
        assert(SqlTables.tablesRead("WITH `donn\u00e9es` AS (SELECT 1) SELECT * FROM `donn\u00e9es`", "databricks") == Right(Nil))
    }
}
