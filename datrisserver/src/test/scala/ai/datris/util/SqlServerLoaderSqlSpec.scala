package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{Database, SchemaField}
import org.scalatest.funsuite.AnyFunSuite

/** Story: Microsoft SQL Server destination (plans/stories/mssql-destination.md),
  * Acceptance bullet 3 and Step 4. Pure string assertions, no server.
  *
  * API the story names: `SqlServerConnectionUtil.ident` (bracket-quote
  * non-simple names) and `SqlServerConnectionUtil.qualifiedTable(db)`
  * (`schema.table`, dbName goes in the URL, not the table reference).
  *
  * The loader's statement builders are private in SnowflakeLoader; for SQL
  * Server the spec pins them on the companion so they can be read offline:
  *
  * {{{
  * object SqlServerLoader {
  *     def createTableSql(db: Database, fields: Seq[SchemaField]): String
  *     def mergeSql(targetRef: String, stagingRef: String, columns: Seq[String], keyFields: Seq[String]): String
  * }
  * }}}
  *
  * Type map (Step 4, mirrors PostgresLoader.createTableIfUndefined):
  * `_json` -> NVARCHAR(MAX) + CHECK (ISJSON(...) = 1), `_xml` -> XML,
  * string -> NVARCHAR(MAX), int/smallint/tinyint -> INT, bigint -> BIGINT,
  * float/double -> FLOAT, boolean -> BIT, date -> DATE,
  * timestamp -> DATETIME2, unknown passes through.
  */
class SqlServerLoaderSqlSpec extends AnyFunSuite {

    private val db = Database(dbName = "datris", schema = "dbo", table = "orders", useTransaction = true)

    /** `name TYPE` in the DDL, name optionally bracket-quoted. */
    private def colDef(ddl: String, name: String, sqlType: String): Boolean = {
        val n = java.util.regex.Pattern.quote(name)
        val t = java.util.regex.Pattern.quote(sqlType)
        ("""(?is)(^|[\s(,])\[?""" + n + """\]?\s+""" + t + """(?![A-Za-z0-9_])""").r.findFirstIn(ddl).isDefined
    }

    // ---- ident / qualifiedTable --------------------------------------------

    test("ident leaves simple names unquoted and bracket-quotes the rest") {
        assert(SqlServerConnectionUtil.ident("orders") == "orders")
        assert(SqlServerConnectionUtil.ident("_json") == "_json")
        assert(SqlServerConnectionUtil.ident("my-table") == "[my-table]")
        assert(SqlServerConnectionUtil.ident("order details") == "[order details]")
        assert(SqlServerConnectionUtil.ident("a]b") == "[a]]b]", "a closing bracket is escaped by doubling")
    }

    test("qualifiedTable is schema.table with dbName left to the URL") {
        assert(SqlServerConnectionUtil.qualifiedTable(db) == "dbo.orders")
        assert(SqlServerConnectionUtil.qualifiedTable(db.copy(table = "my-table")) == "dbo.[my-table]")
        assert(!SqlServerConnectionUtil.qualifiedTable(db).contains("datris"))
    }

    // ---- DDL ---------------------------------------------------------------

    test("DDL maps every platform type as listed in Step 4") {
        val fields = Seq(
            SchemaField("s", "string"),
            SchemaField("i", "int"),
            SchemaField("si", "smallint"),
            SchemaField("ti", "tinyint"),
            SchemaField("bi", "bigint"),
            SchemaField("f", "float"),
            SchemaField("d", "double"),
            SchemaField("b", "boolean"),
            SchemaField("dt", "date"),
            SchemaField("ts", "timestamp"),
            SchemaField("amt", "decimal(10,2)")
        )
        val ddl = SqlServerLoader.createTableSql(db, fields)
        val expected = Seq(
            "s" -> "NVARCHAR(MAX)",
            "i" -> "INT",
            "si" -> "INT",
            "ti" -> "INT",
            "bi" -> "BIGINT",
            "f" -> "FLOAT",
            "d" -> "FLOAT",
            "b" -> "BIT",
            "dt" -> "DATE",
            "ts" -> "DATETIME2",
            "amt" -> "decimal(10,2)"
        )
        expected.foreach { case (n, t) => assert(colDef(ddl, n, t), s"expected column '$n $t' in:\n$ddl") }
        assert(ddl.contains("dbo.orders"), ddl)
    }

    test("DDL creates the table only when undefined, via sys.tables") {
        val ddl = SqlServerLoader.createTableSql(db, Seq(SchemaField("id", "string")))
        assert("""(?is)IF\s+NOT\s+EXISTS\s*\(\s*SELECT\s+1\s+FROM\s+sys\.tables""".r.findFirstIn(ddl).isDefined, ddl)
        assert("""(?is)CREATE\s+TABLE\s+dbo\.orders""".r.findFirstIn(ddl).isDefined, ddl)
    }

    test("DDL: _json is NVARCHAR(MAX) with an ISJSON check") {
        val ddl = SqlServerLoader.createTableSql(db, Seq(SchemaField("_json", "string")))
        assert(colDef(ddl, "_json", "NVARCHAR(MAX)"), ddl)
        assert("""(?is)CHECK\s*\(\s*ISJSON\s*\(\s*\[?_json\]?\s*\)\s*=\s*1\s*\)""".r.findFirstIn(ddl).isDefined, s"ISJSON check missing:\n$ddl")
    }

    test("DDL: _xml is XML") {
        val ddl = SqlServerLoader.createTableSql(db, Seq(SchemaField("_xml", "string")))
        assert(colDef(ddl, "_xml", "XML"), ddl)
        assert(!colDef(ddl, "_xml", "NVARCHAR(MAX)"), ddl)
        assert(!ddl.toUpperCase.contains("ISJSON"), ddl)
    }

    test("DDL bracket-quotes a hyphenated table name") {
        val ddl = SqlServerLoader.createTableSql(db.copy(table = "my-table"), Seq(SchemaField("id", "string")))
        assert(ddl.contains("[my-table]"), ddl)
    }

    // ---- MERGE -------------------------------------------------------------

    private def updateSetClause(merge: String): String = {
        val m = """(?is)WHEN\s+MATCHED\s+THEN\s+UPDATE\s+SET\s+(.*?)\s+WHEN\s+NOT\s+MATCHED""".r
        m.findFirstMatchIn(merge).map(_.group(1)).getOrElse(fail(s"no UPDATE SET clause before WHEN NOT MATCHED:\n$merge"))
    }

    test("MERGE names only non-key columns in UPDATE SET and inserts every column") {
        val merge = SqlServerLoader.mergeSql("dbo.orders", "#DATRIS_STG_x", Seq("id", "name", "amount"), Seq("id"))
        assert("""(?is)^\s*MERGE\s+(INTO\s+)?dbo\.orders\b""".r.findFirstIn(merge).isDefined, merge)
        assert(merge.contains("#DATRIS_STG_x"), merge)
        val set = updateSetClause(merge)
        assert("""\bname\b""".r.findFirstIn(set).isDefined, set)
        assert("""\bamount\b""".r.findFirstIn(set).isDefined, set)
        assert("""\bid\b""".r.findFirstIn(set).isEmpty, s"key column in UPDATE SET: $set")
        val insert = """(?is)WHEN\s+NOT\s+MATCHED\s+(BY\s+TARGET\s+)?THEN\s+INSERT\s*\((.*?)\)""".r
            .findFirstMatchIn(merge).map(_.group(2)).getOrElse(fail(s"no INSERT clause:\n$merge"))
        Seq("id", "name", "amount").foreach(c => assert(("""\b""" + c + """\b""").r.findFirstIn(insert).isDefined, s"$c missing from INSERT: $insert"))
        assert(merge.trim.endsWith(";"), "SQL Server requires MERGE to be terminated by a semicolon")
    }

    test("MERGE key match is case-insensitive and composite keys are ANDed") {
        val merge = SqlServerLoader.mergeSql("dbo.orders", "#s", Seq("Region", "ID", "qty"), Seq("id", "region"))
        val set = updateSetClause(merge)
        assert("""\bqty\b""".r.findFirstIn(set).isDefined, set)
        assert("""(?i)\b(id|region)\b""".r.findFirstIn(set).isEmpty, s"key column in UPDATE SET: $set")
        assert("""(?is)\bON\b.*\bAND\b""".r.findFirstIn(merge).isDefined, merge)
    }

    test("MERGE with only key columns has no UPDATE SET") {
        val merge = SqlServerLoader.mergeSql("dbo.orders", "#s", Seq("id"), Seq("id"))
        assert(!merge.toUpperCase.contains("UPDATE SET"), merge)
        assert("""(?is)WHEN\s+NOT\s+MATCHED""".r.findFirstIn(merge).isDefined, merge)
    }

    test("MERGE bracket-quotes non-simple column names") {
        val merge = SqlServerLoader.mergeSql("dbo.[my-table]", "#s", Seq("id", "unit price"), Seq("id"))
        assert(updateSetClause(merge).contains("[unit price]"), merge)
    }

    // ---- e2e fixes: reserved keywords as names, Postgres-style booleans ----

    test("ident bracket-quotes T-SQL reserved keywords, case-insensitively, and leaves other simple names alone") {
        Seq("order", "ORDER", "Order", "key", "user", "group", "table", "index", "file", "percent", "plan", "select", "within", "label").foreach { k =>
            assert(SqlServerConnectionUtil.ident(k) == "[" + k + "]", k)
        }
        Seq("orders", "keys", "username", "datris", "_json", "id").foreach { n =>
            assert(SqlServerConnectionUtil.ident(n) == n, n)
        }
    }

    test("the reserved keyword set is Microsoft's documented T-SQL list") {
        val kw = SqlServerConnectionUtil.ReservedKeywords
        assert(kw.size == 186, kw.size)
        Seq("ADD", "AUTHORIZATION", "CURRENT_TIMESTAMP", "IDENTITY_INSERT", "OPENDATASOURCE", "SEMANTICSIMILARITYDETAILSTABLE", "TRY_CONVERT", "WRITETEXT")
            .foreach(k => assert(kw.contains(k), k))
        // ODBC / future keywords are not reserved by the parser
        Seq("ABSOLUTE", "ACTION", "DATE", "NAME").foreach(k => assert(!kw.contains(k), k))
    }

    test("a reserved-word table and column are bracketed in DDL, qualifiedTable and MERGE") {
        val kdb = db.copy(schema = "e2e_schema", table = "order")
        assert(SqlServerConnectionUtil.qualifiedTable(kdb) == "e2e_schema.[order]")
        val ddl = SqlServerLoader.createTableSql(kdb, Seq(SchemaField("id", "string"), SchemaField("key", "string")))
        assert("""(?is)CREATE\s+TABLE\s+e2e_schema\.\[order\]""".r.findFirstIn(ddl).isDefined, ddl)
        assert(ddl.contains("[key] NVARCHAR(MAX)"), ddl)
        assert(ddl.contains("t.name = N'order'"), ddl)
        val merge = SqlServerLoader.mergeSql("e2e_schema.[order]", "#s", Seq("id", "key", "user"), Seq("key"))
        assert(merge.contains("t.[key] = s.[key]"), merge)
        assert(updateSetClause(merge).contains("t.[user] = s.[user]"), merge)
        assert("""INSERT \(id, \[key\], \[user\]\)""".r.findFirstIn(merge).isDefined, merge)
    }

    test("normalizeBoolean maps the Postgres boolean spellings to 1/0") {
        Seq("t", "T", "true", "TRUE", "y", "Y", "yes", "Yes", "on", "ON", "1", " y ").foreach(v =>
            assert(SqlServerLoader.normalizeBoolean(v, "flag") == "1", v)
        )
        Seq("f", "F", "false", "False", "n", "N", "no", "NO", "off", "Off", "0").foreach(v => assert(SqlServerLoader.normalizeBoolean(v, "flag") == "0", v))
    }

    test("normalizeBoolean rejects an unknown spelling with an error naming the column and value") {
        Seq("maybe", "2", "", " ", "yess").foreach { v =>
            val e = intercept[ai.datris.model.DatrisException](SqlServerLoader.normalizeBoolean(v, "flag", 2L))
            assert(e.getMessage.contains("'" + v + "'"), e.getMessage)
            assert(e.getMessage.contains("column 'flag'"), e.getMessage)
            assert(e.getMessage.contains("data row 2"), e.getMessage)
            assert(e.getMessage.contains("true/false") && e.getMessage.contains("y/n") && e.getMessage.contains("1/0"), e.getMessage)
        }
        val noRow = intercept[ai.datris.model.DatrisException](SqlServerLoader.normalizeBoolean("maybe", "flag"))
        assert(!noRow.getMessage.contains("data row"), noRow.getMessage)
    }

    // ---- plans/stories/ingest-column-name-escaping.md, Step 6 ---------------

    test("for plain names every statement equals the text the v1.60.0 code built") {
        val keyed = db.copy(keyFields = java.util.Arrays.asList("id"))
        assert(
            SqlServerLoader.createTableSql(keyed, Seq(SchemaField("id", "string"), SchemaField("amount", "int"))) ==
                "IF NOT EXISTS (SELECT 1 FROM sys.tables t JOIN sys.schemas s ON t.schema_id = s.schema_id WHERE s.name = N'dbo' AND t.name = N'orders')" +
                " CREATE TABLE dbo.orders (id NVARCHAR(450) NOT NULL, amount INT, PRIMARY KEY (id))"
        )
        assert(
            SqlServerLoader.createTableSql(db, Seq(SchemaField("id", "string"), SchemaField("_json", "string"))) ==
                "IF NOT EXISTS (SELECT 1 FROM sys.tables t JOIN sys.schemas s ON t.schema_id = s.schema_id WHERE s.name = N'dbo' AND t.name = N'orders')" +
                " CREATE TABLE dbo.orders (id NVARCHAR(MAX), _json NVARCHAR(MAX) CHECK (ISJSON(_json) = 1))"
        )
        assert(SqlServerLoader.columnDef(SchemaField("note", "string"), isKey = false) == "note NVARCHAR(MAX)")
        assert(
            SqlServerLoader.mergeSql("dbo.orders", "#DATRIS_STG_x", Seq("id", "amount", "price"), Seq("id")) ==
                "MERGE INTO dbo.orders AS t USING #DATRIS_STG_x AS s ON t.id = s.id " +
                "WHEN MATCHED THEN UPDATE SET t.amount = s.amount, t.price = s.price " +
                "WHEN NOT MATCHED BY TARGET THEN INSERT (id, amount, price) VALUES (s.id, s.amount, s.price);"
        )
    }

    test(
        "a column, key-field or merge-key name holding that engine's delimiter and a semicolon yields one statement whose only unescaped delimiters bound identifiers"
    ) {
        val evil = "x]; DROP TABLE canary; --"
        val evil2 = "a]]b;]c"
        for (n <- Seq(evil, evil2)) {
            val allowed = Set(n)
            val keyed = db.copy(keyFields = java.util.Arrays.asList("id", n))
            val fs = Seq(SchemaField("id", "string"), SchemaField(n, "string"), SchemaField("_json", "string"))
            SqlIdentifierScan.assertOneStatement(SqlServerLoader.createTableSql(keyed, fs), '[', ']', allowed, Seq(n), "createTable")
            SqlIdentifierScan.assertOneStatement(SqlServerLoader.columnDef(SchemaField(n, "string"), isKey = true), '[', ']', allowed, Seq(n), "columnDef")
            val keyMerge = SqlIdentifierScan.assertOneStatement(
                SqlServerLoader.mergeSql("dbo.orders", "#s", Seq("id", n, "amount"), Seq(n)),
                '[',
                ']',
                allowed,
                Seq(n),
                "merge on key",
                trailingSemicolon = true
            )
            assert(keyMerge.identifiers.size == 4, "ON t.k = s.k + INSERT (k) + VALUES (s.k): " + keyMerge)
            val colMerge = SqlIdentifierScan.assertOneStatement(
                SqlServerLoader.mergeSql("dbo.orders", "#s", Seq("id", n), Seq("id")),
                '[',
                ']',
                allowed,
                Seq(n),
                "merge column",
                trailingSemicolon = true
            )
            assert(colMerge.identifiers.size == 4, "SET t.c = s.c + INSERT (c) + VALUES (s.c): " + colMerge)
        }
    }

    // ---- plans/stories/csv-empty-cells-row-loss.md: csvFormat keeps empty rows ----
    // `csvFormat` uses DestSchemaProjector's predicate (payload marked
    // emptyRecordsAreRows, or the projection loads exactly one column): then an
    // empty line is a row of one null value. Any wider body parses as before.

    private def emptyCellsCtx(source: Seq[String], dest: Seq[String], header: List[String], stagedText: String): ai.datris.model.JobContext = {
        import ai.datris.model._
        import scala.collection.JavaConverters._
        def fs(ns: Seq[String]) = new java.util.ArrayList[SchemaField](ns.map(n => SchemaField(n, "string")).asJava)
        val cfg = PipelineConfig(
            name = "mssql_empty_cells",
            source = Source(schemaProperties = SchemaProperties("db", fs(source)), fileAttributes = FileAttributes(csvAttributes = CsvAttributes())),
            destination = Destination(schemaProperties = SchemaProperties("db", fs(dest)), database = db)
        )
        val f = java.nio.file.Files.createTempFile("mssql-empty-cells-", ".csv")
        f.toFile.deleteOnExit()
        java.nio.file.Files.write(f, stagedText.getBytes(java.nio.charset.StandardCharsets.UTF_8))
        val staged = StagedPayload(f.toString, StagedFormat.Delimited(","), 3L, java.nio.file.Files.size(f))
        val quiet = new ai.datris.util.StatusUtil {
            override def overrideProcessName(processName: String): Unit = ()
            override def info(state: String, description: String): Unit = ()
            override def warn(state: String, description: String): Unit = ()
            override def error(state: String, description: String): Unit = ()
        }
        JobContext("mssql-token", null, Data(0L, header, fs(source).asScala.toList, staged, null), cfg, null, null, null, quiet)
    }

    private def parse(jc: ai.datris.model.JobContext, body: String): List[List[String]] = {
        import scala.collection.JavaConverters._
        SqlServerLoader.csvFormat(jc).parse(new java.io.StringReader(body)).getRecords.asScala.toList.map(_.asScala.toList)
    }

    test("csv-empty-cells: a one-column payload's body of three empty lines parses into 3 records holding null") {
        val jc = emptyCellsCtx(Seq("c1"), Seq("c1"), List("c1"), "\n\n\n")
        assert(parse(jc, "\n\n\n") == List(List(null), List(null), List(null)))
    }

    test("csv-empty-cells: two columns projected to one, kept cell empty x3: the body parses into 3 records holding null") {
        val jc = emptyCellsCtx(Seq("a", "b"), Seq("b"), List("a", "b"), "x,\ny,\nz,")
        assert(parse(jc, "\n\n\n") == List(List(null), List(null), List(null)))
    }

    test("csv-empty-cells: a multi-column body skips the empty line it skipped before, and keeps a row of empty cells") {
        val jc = emptyCellsCtx(Seq("a", "b"), Seq("a", "b"), List("a", "b"), "1,a\n2,b\n,")
        assert(parse(jc, "1,a\n\n2,b\n,") == List(List("1", "a"), List("2", "b"), List(null, null)))
    }
}
