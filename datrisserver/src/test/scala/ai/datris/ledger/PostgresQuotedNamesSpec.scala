package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import ai.datris.util.SharedDatasets
import org.scalatest.funsuite.AnyFunSuite

/** PostgreSQL double-quoted names on `/query/postgres` and `/query/natural`
  * (the UI's Search tab writes `SELECT * FROM "public"."orders"`). A quoted
  * name is taken exactly as written (case kept, `""` is one `"`) and matches
  * only the table stored under that exact name: the loader quotes the
  * configured name, so a pipeline's table `T` is `"T"` in the store and its
  * table `t` is `t` (or `"t"`). An unquoted name folds to lower case. Where
  * PostgreSQL and the parser could read the text differently, the read stays
  * unresolved. */
class PostgresQuotedNamesSpec extends AnyFunSuite {

    private val env = SharedDatasets.Env("datris-bucket", Some("datris"))
    private val noLogins = LedgerValueCache.Known(Set("postgres"))

    private def pg(name: String, table: String, schema: String = "public"): PipelineConfig =
        PipelineConfig(
            name = name,
            catalog = "Sales",
            destination = Destination(database = Database(dbName = "datris", schema = schema, table = table, usePostgres = true))
        )

    private def record(sql: String, configs: PipelineConfig*): ResolvedAccess =
        AccessLedgerRoutes.postgres(sql, "datris", configs, env, noLogins)

    /** The pipelines of each exact entry, and the tables of the not-datris ones. */
    private def exact(r: ResolvedAccess): Seq[Seq[String]] = r.datasets.filter(_.resolution == ResolvedAccess.Exact).map(_.pipelines)
    private def notDatris(r: ResolvedAccess): Seq[String] = r.datasets.filter(_.resolution == ResolvedAccess.NotDatris).flatMap(_.table)

    private def parts(sql: String): Seq[Seq[SqlTables.Part]] = SqlTables.tablesReadParts(sql, SqlTables.Postgres) match {
        case Right(t) => t
        case Left(reason) => fail("expected the tables of: " + sql + ", got Left(" + reason + ")")
    }
    private def q(name: String): SqlTables.Part = SqlTables.Part(name, quoted = true)
    private def u(name: String): SqlTables.Part = SqlTables.Part(name, quoted = false)

    private val Unrecognised = Left(SqlTables.UnrecognisedSource)

    // ------------------------------------------------------------ names

    test("SELECT * FROM \"public\".\"t\" is an exact read of the pipeline writing public.t") {
        val sql = "SELECT * FROM \"public\".\"t\""
        assert(parts(sql) == Seq(Seq(q("public"), q("t"))))
        val r = record(sql, pg("p_t", "t"))
        assert(r.unresolvedReason.isEmpty && exact(r) == Seq(Seq("p_t")) && r.resolution == ResolvedAccess.Exact, r)
    }

    test("a quoted name keeps its case: \"T\" is only the table stored as T, an unquoted T is the table t") {
        val lower = pg("p_lower", "t")
        val upper = pg("p_upper", "T") // the loader creates it as "T"
        val quotedUpper = record("SELECT * FROM \"public\".\"T\"", lower, upper)
        assert(exact(quotedUpper) == Seq(Seq("p_upper")), quotedUpper)
        val unquotedUpper = record("SELECT * FROM public.T", lower, upper)
        assert(exact(unquotedUpper) == Seq(Seq("p_lower")), unquotedUpper)
        // With only the lower-case pipeline, "T" is another table: not-datris, never a wrong exact.
        val onlyLower = record("SELECT * FROM \"public\".\"T\"", lower)
        assert(exact(onlyLower).isEmpty && notDatris(onlyLower) == Seq("datris.public.T"), onlyLower)
        // A quoted lower-case name is the same table as the unquoted one.
        assert(exact(record("SELECT * FROM \"t\"", lower, upper)) == Seq(Seq("p_lower")))
        // A quoted schema keeps its case too.
        val schemaCase = record("SELECT * FROM \"Public\".\"t\"", lower)
        assert(exact(schemaCase).isEmpty && notDatris(schemaCase) == Seq("datris.Public.t"), schemaCase)
    }

    test("\"\" inside a quoted name is one double quote") {
        val sql = "SELECT * FROM \"a\"\"b\""
        assert(parts(sql) == Seq(Seq(q("a\"b"))))
        assert(exact(record(sql, pg("p_q", "a\"b"))) == Seq(Seq("p_q")))
    }

    test("a quoted name holding a dot is one name, not schema.table") {
        val sql = "SELECT * FROM \"a.b\""
        assert(parts(sql) == Seq(Seq(q("a.b"))))
        val schemaA = record(sql, pg("p_ab", "b", schema = "a"))
        assert(exact(schemaA).isEmpty && notDatris(schemaA) == Seq("datris.public.a.b"), schemaA)
        assert(exact(record(sql, pg("p_dot", "a.b"))) == Seq(Seq("p_dot")))
        assert(parts("SELECT * FROM \"s.x\".\"a.b\"") == Seq(Seq(q("s.x"), q("a.b"))))
    }

    test("quoted and unquoted parts mixed in one name") {
        assert(parts("SELECT * FROM public.\"Orders\"") == Seq(Seq(u("public"), q("Orders"))))
        assert(parts("SELECT * FROM \"public\".Orders") == Seq(Seq(q("public"), u("Orders"))))
        val orders = pg("p_orders", "orders")
        val upper = pg("p_Orders", "Orders")
        assert(exact(record("SELECT * FROM \"public\".Orders", orders, upper)) == Seq(Seq("p_orders")))
        assert(exact(record("SELECT * FROM public.\"Orders\"", orders, upper)) == Seq(Seq("p_Orders")))
        assert(exact(record("SELECT * FROM \"datris\".public.\"orders\"", orders, upper)) == Seq(Seq("p_orders")))
    }

    test("quoted aliases and quoted column names are not taken for tables") {
        val sql =
            "SELECT \"o\".\"id\", \"x\" AS \"y\", count(\"z\") FROM \"public\".\"t\" AS \"o\" WHERE \"o\".\"id\" = 1 GROUP BY \"o\".\"id\", \"x\" ORDER BY \"y\""
        assert(parts(sql) == Seq(Seq(q("public"), q("t"))))
        assert(exact(record(sql, pg("p_t", "t"))) == Seq(Seq("p_t")))
        assert(parts("SELECT * FROM \"public\".\"t\" \"o\"") == Seq(Seq(q("public"), q("t"))))
    }

    test("quoted names in joins, subqueries and CTEs") {
        val join = "SELECT * FROM \"public\".\"t\" a JOIN \"s\".\"U\" b ON a.\"id\" = b.\"id\" LEFT JOIN v ON true"
        assert(parts(join) == Seq(Seq(q("public"), q("t")), Seq(q("s"), q("U")), Seq(u("v"))))
        val sub = "SELECT * FROM (SELECT * FROM \"public\".\"t\") \"s\" WHERE \"id\" IN (SELECT \"id\" FROM \"public\".\"u\")"
        assert(parts(sub).toSet == Set(Seq(q("public"), q("t")), Seq(q("public"), q("u"))))
        // A CTE is not a table; a quoted CTE name is compared exactly.
        assert(parts("WITH \"c\" AS (SELECT * FROM \"public\".\"t\") SELECT * FROM \"c\"") == Seq(Seq(q("public"), q("t"))))
        assert(parts("WITH c AS (SELECT * FROM \"public\".\"t\") SELECT * FROM \"c\"") == Seq(Seq(q("public"), q("t"))))
        assert(parts("WITH \"c\" AS (SELECT 1) SELECT * FROM C") == Nil, "unquoted C folds to c, the CTE")
        // "C" is not the CTE c: PostgreSQL reads the table "C".
        assert(parts("WITH \"C\" AS (SELECT 1) SELECT * FROM c") == Seq(Seq(u("c"))))
        assert(parts("WITH c AS (SELECT 1) SELECT * FROM \"C\"") == Seq(Seq(q("C"))))
        // A CTE body sees the CTEs before it, not itself.
        assert(parts("WITH \"t\" AS (SELECT * FROM \"t\") SELECT * FROM \"t\"") == Seq(Seq(q("t"))))
        val r = record(join, pg("p_t", "t"), pg("p_U", "U", schema = "s"))
        assert(exact(r) == Seq(Seq("p_t"), Seq("p_U")) && notDatris(r) == Seq("datris.public.v"), r)
    }

    test("a string literal holding double quotes stays a string") {
        val sql = "SELECT * FROM \"public\".\"t\" WHERE note = 'say \"hi\" FROM \"secret\"' OR n = 'it''s \"x\"'"
        assert(parts(sql) == Seq(Seq(q("public"), q("t"))))
        // And quotes inside comments are comment text.
        assert(parts("SELECT * FROM t -- \"secret\"\n") == Seq(Seq(u("t"))))
        assert(parts("SELECT * FROM t /* \"secret\" /* \" */ */") == Seq(Seq(u("t"))))
        assert(parts("SELECT 'a\"' AS x, \"b'\" FROM \"t\"") == Seq(Seq(q("t"))))
    }

    test("the two statements the UI's Search tab writes are exact reads of the pipeline's table") {
        val loaded = pg("orders_pipeline", "orders")
        // retrieveAllPostgres
        val all = "SELECT * FROM \"public\".\"orders\""
        // onPgTableSelect: every identifier quoted, embedded quotes doubled.
        val cols = "SELECT \"id\", \"eps estimate\", \"surprise(%)\", \"a\"\"b\" FROM \"public\".\"orders\""
        for (sql <- Seq(all, cols)) {
            val r = record(sql, loaded)
            assert(r.unresolvedReason.isEmpty && !r.flagged, sql + ": " + r)
            assert(exact(r) == Seq(Seq("orders_pipeline")) && r.datasets.size == 1, sql + ": " + r)
        }
        // A mixed-case table the UI lists is quoted the same way.
        assert(exact(record("SELECT * FROM \"public\".\"Trades2024\"", pg("trades", "Trades2024"))) == Seq(Seq("trades")))
    }

    // ------------------------------------------------------------ refused

    test("refused: Unicode-escape names and strings, unsafe characters in a quoted name, the marker") {
        for (
            sql <- Seq(
                "SELECT * FROM U&\"d\\0061ta\"",
                "SELECT * FROM u&\"t\"",
                "SELECT U&'\\0041' FROM t",
                "SELECT * FROM \"a`b\"",
                "SELECT * FROM \"a" + 0.toChar + "b\"",
                "SELECT * FROM \"a\nb\"",
                "SELECT * FROM \"a\rb\"",
                "SELECT * FROM \"a\tb\"",
                "SELECT * FROM \"a" + 0x2028.toChar + "b\"",
                "SELECT * FROM \"" + SqlTables.QuotedMarker + "t\"",
                "SELECT * FROM t" + SqlTables.QuotedMarker
            )
        ) assert(SqlTables.tablesRead(sql, SqlTables.Postgres) == Unrecognised, sql)
        // `U&` must start a token: a name ending in u before & is an operator.
        assert(parts("SELECT colu&\"x\" FROM t").contains(Seq(u("t"))))
    }

    test("refused: an unterminated or empty quoted name is parse-failed") {
        for (sql <- Seq("SELECT * FROM \"public\".\"t", "SELECT * FROM \"a\"\"b", "SELECT * FROM \"\"", "SELECT * FROM public.\"\""))
            assert(SqlTables.tablesRead(sql, SqlTables.Postgres) == Left(SqlTables.ParseFailed), sql)
    }

    test("refused as before: dollar quoting, backslash before a quote, E strings with escapes, hints, continued comments") {
        val B = "\\"
        for (
            sql <- Seq(
                "SELECT $$\"$$ AS a, n FROM \"secret\"",
                "SELECT \"a" + B + "\" AS c FROM \"t\"",
                "SELECT E'a" + B + "'\"b' FROM \"t\"",
                "SELECT /*+ h(' */ id FROM \"secret\" -- ') */ 1",
                "SELECT 1 -- note " + B + "\n, x FROM \"secret\""
            )
        ) assert(SqlTables.tablesRead(sql, SqlTables.Postgres) == Unrecognised, sql)
    }

    // ------------------------------------------------------------ special cases on the resolved name

    test("the pg_ prefix, the \"$user\" schema and an unknown pgvector database still apply to quoted names") {
        val r1 = record("SELECT * FROM \"pg_class\"", pg("p_t", "t"))
        assert(r1.unresolvedReason.contains(DatasetResolver.SchemaUnknown) && r1.datasets.isEmpty, r1)
        // A pipeline writes a schema named like the login: a short quoted name may be in it.
        val inLoginSchema = pg("p_login", "t", schema = "postgres")
        val r2 = record("SELECT * FROM \"t\"", pg("p_t", "t"), inLoginSchema)
        assert(r2.unresolvedReason.contains(DatasetResolver.SchemaUnknown), r2)
        // Qualified, it is matched as usual.
        assert(exact(record("SELECT * FROM \"postgres\".\"t\"", pg("p_t", "t"), inLoginSchema)) == Seq(Seq("p_login")))
        // pgvector with the database unknown: not claimed exact.
        val kb = LedgerFixtures.pgvectorPipeline("kb", "kb_chunks", "rag")
        val unknownDb =
            AccessLedgerRoutes.postgres("SELECT * FROM \"rag\".\"kb_chunks\"", "datris", Seq(kb), SharedDatasets.Env("datris-bucket", None), noLogins)
        assert(unknownDb.unresolvedReason.contains(DatasetResolver.PgvectorDatabaseUnknown) && exact(unknownDb).isEmpty, unknownDb)
        val knownDb = record("SELECT * FROM \"rag\".\"kb_chunks\"", kb)
        assert(knownDb.unresolvedReason.isEmpty && exact(knownDb) == Seq(Seq("kb")), knownDb)
    }

    test("/query/natural resolves quoted generated SQL the same way") {
        val r =
            AccessLedgerRoutes.natural("orders", "public", "SELECT \"id\" FROM \"public\".\"orders\" LIMIT 5", "datris", Seq(pg("p", "orders")), env, noLogins)
        assert(exact(r) == Seq(Seq("p")), r)
    }

    // ------------------------------------------------------------ other engines unchanged

    test("other engines: double quotes are read as before, and no part is marked quoted") {
        for (
            engine <- Seq(null, SqlTables.Snowflake, SqlTables.SqlServer, SqlTables.Databricks);
            sql <- Seq("SELECT * FROM \"public\".\"t\"", "SELECT \"id\" FROM orders", "SELECT * FROM `a.b`")
        ) {
            val before = SqlTables.tablesRead(sql, engine)
            val withParts = SqlTables.tablesReadParts(sql, engine)
            assert(withParts.map(_.map(_.map(_.name))) == before, engine + ": " + sql)
            assert(withParts.forall(_.forall(_.forall(!_.quoted))), engine + ": " + sql)
        }
        assert(SqlTables.tablesRead("SELECT * FROM \"public\".\"t\"", SqlTables.Databricks) == Left(SqlTables.ParseFailed))
        assert(SqlTables.tablesRead("SELECT * FROM \"public\".\"t\"") == Left(SqlTables.ParseFailed), "Spark's own rules unchanged")
    }
}
