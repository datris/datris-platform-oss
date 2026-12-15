package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import org.apache.spark.sql.catalyst.analysis._
import org.apache.spark.sql.catalyst.expressions.{Expression, SubqueryExpression}
import org.apache.spark.sql.catalyst.parser.CatalystSqlParser
import org.apache.spark.sql.catalyst.plans.logical._

import java.util.Locale
import scala.util.control.NonFatal

/** The tables a caller's SQL reads (plans/stories/access-ledger-sql-tables.md,
  * Decisions 1, 2, 4 and 5), from Spark Catalyst's
  * `CatalystSqlParser.parsePlan`: an unresolved logical plan, no
  * SparkSession, no catalog, no connection. Pure; never throws.
  *
  * The walk is a positive allowlist. Every plan node must be one this object
  * understands: a query operator it walks through (projection, filter, join,
  * set operation, sort, limit, alias, ...), a table reference
  * (`UnresolvedRelation`, also inside time travel), or a source that reads no
  * table (`VALUES`, a one-row `SELECT`, or a table function on the fixed list
  * [[NoTableFunctions]]). Any other source is `unrecognised-source`, never "no
  * table": a statement the walk does not understand is unresolved, not
  * recorded as reading nothing. A statement whose top is not a query (a
  * write, DESCRIBE, SHOW, USE, any command) is `not-a-query`.
  *
  * Names are returned as written (case kept, backticks removed), each
  * distinct name once, in first-seen order. A CTE name is not a table: a
  * one-part reference to a CTE in scope is left out (case-insensitively); a
  * CTE body sees the CTEs defined before it, not itself, so `WITH orders AS
  * (SELECT * FROM orders)` reads the table `orders` (PostgreSQL, Spark). On
  * SQL Server and Snowflake a CTE may refer to itself without RECURSIVE, so
  * there such a reference is `unrecognised-source`.
  *
  * The parser reads Spark's lexical rules; each store has its own. Where the
  * two could split the text differently, so that a FROM clause the store
  * reads sits inside what Catalyst takes for a string, a quoted name or a
  * comment, [[tablesRead]] with an engine checks the raw text first
  * ([[lexicalMismatch]]) and answers `unrecognised-source`.
  *
  * PostgreSQL double-quoted names (`"public"."Orders"`, what the UI's
  * Search tab writes): Spark reads `"..."` as a string, so on the
  * `postgres` engine a small scanner that knows strings, quoted names and
  * comments first turns each quoted name into a Spark backquoted name
  * ([[pgQuotedNames]]), marked so the walk and [[tablesReadParts]] know it
  * was quoted: a quoted name is taken exactly as written (case kept, `""`
  * is one `"`), an unquoted one is the store's to fold. A quoted name the
  * two lexers could carry differently is not resolved. */
object SqlTables {

    /** Longest statement parsed, in characters as received. */
    val MaxLength: Int = 100000

    /** Most distinct tables one statement may read and still be resolved. */
    val MaxTables: Int = 50

    /** Deepest bracket nesting parsed. Catalyst's recursive descent
      * overflows the stack at a few hundred levels; a statement deeper than
      * this is not handed to it at all. */
    val MaxNesting: Int = 128

    val ParseFailed = "parse-failed"
    val TooLong = "too-long"
    val TooManyTables = "too-many-tables"
    val TooDeep = "too-deep"
    val UnrecognisedSource = "unrecognised-source"
    val NotAQuery = "not-a-query"

    /** Table functions that read no table (Spark generators and Snowflake's
      * FLATTEN). Any other table function is `unrecognised-source`: it may be
      * a reader (`read_files`) or a mis-parse of dialect syntax (SQL Server's
      * `orders (NOLOCK)` parses as a call of a function named `orders`). */
    val NoTableFunctions: Set[String] =
        Set("range", "explode", "explode_outer", "posexplode", "inline", "stack", "generate_series", "flatten", "json_tuple")

    /** Engines whose SQL this object is asked about (the ledger's query routes). */
    val Postgres = "postgres"
    val Snowflake = "snowflake"
    val SqlServer = "sqlserver"
    val Databricks = "databricks"

    /** Engines on which a CTE may refer to itself without RECURSIVE. */
    private val SelfReferencingCtes: Set[String] = Set(SqlServer, Snowflake)

    private final class Abort(val reason: String) extends RuntimeException(reason, null, false, false)

    private def abort(reason: String): Nothing = throw new Abort(reason)

    /** Left(reason) or the distinct multi-part names `sql` reads. Reasons:
      * [[ParseFailed]] (also null, blank, several statements), [[TooLong]],
      * [[TooDeep]], [[TooManyTables]], [[UnrecognisedSource]], [[NotAQuery]]. */
    def tablesRead(sql: String): Either[String, Seq[Seq[String]]] = tablesRead(sql, null)

    /** [[tablesRead]] for SQL a given store runs (`postgres`, `snowflake`,
      * `sqlserver`, `databricks`; null = Spark's own rules): the raw text is
      * first checked for constructs the store and Catalyst tokenise
      * differently ([[lexicalMismatch]]), and the store's CTE scoping is
      * applied. */
    def tablesRead(sql: String, engine: String): Either[String, Seq[Seq[String]]] =
        tablesReadParts(sql, engine).map(_.map(_.map(_.name)))

    /** One part of a table name read: the name (case kept; a quoted one
      * exactly as PostgreSQL keeps it, `""` undoubled) and whether it was a
      * PostgreSQL double-quoted name. Only the `postgres` engine has quoted
      * parts; on every other engine `quoted` is false. */
    final case class Part(name: String, quoted: Boolean)

    /** [[tablesRead]] with each part's quoting. */
    def tablesReadParts(sql: String, engine: String): Either[String, Seq[Seq[Part]]] =
        try {
            if (sql == null || sql.trim.isEmpty) Left(ParseFailed)
            else if (sql.length > MaxLength) Left(TooLong)
            else if (foldsToKeyword(sql)) Left(UnrecognisedSource)
            else if (lexicalMismatch(sql, engine)) Left(UnrecognisedSource)
            else {
                val text = if (engine == Postgres) pgQuotedNames(sql) else Right(sql)
                text.flatMap { t =>
                    if (nesting(t) > MaxNesting) Left(TooDeep)
                    else {
                        val plan =
                            try Right(CatalystSqlParser.parsePlan(t))
                            catch {
                                case _: StackOverflowError => Left(TooDeep)
                                case NonFatal(_) => Left(ParseFailed)
                            }
                        plan.flatMap(walkStatement(_, engine)).map(_.map(_.map(partOf(_, engine))))
                    }
                }
            }
        } catch {
            case _: StackOverflowError => Left(TooDeep)
            case t: Throwable => Left(UnrecognisedSource + ": " + t.getClass.getSimpleName)
        }

    /** Starts the backquoted name [[pgQuotedNames]] writes for a PostgreSQL
      * quoted name (a private-use character; text holding one is refused). */
    private[ledger] val QuotedMarker: Char = 0xe000.toChar

    private def isMarked(s: String): Boolean = s != null && s.nonEmpty && s.charAt(0) == QuotedMarker

    private def partOf(s: String, engine: String): Part =
        if (engine == Postgres && isMarked(s)) Part(s.substring(1), quoted = true) else Part(s, quoted = false)

    // ------------------------------------------------------------ the walk

    /** An identifier with a non-ASCII character whose case mapping changes
      * its length or lands on an ASCII character (`ſ` -> `S`, `ı` -> `I`, the
      * Kelvin sign -> `k`, `ß` -> `SS`): an engine or a collation may fold
      * it to a different, ASCII name than the one recorded (review round 2,
      * finding 4, lead ruling). Ordinary non-ASCII names (`données`) pass. */
    private[datris] def foldsOddly(identifier: String): Boolean =
        identifier != null && identifier.codePoints().anyMatch { cp =>
            cp > 0x7f && {
                val ch = new String(Character.toChars(cp))
                Seq(ch.toUpperCase(Locale.ROOT), ch.toLowerCase(Locale.ROOT)).exists(m =>
                    m.codePointCount(0, m.length) != 1 || m.codePoints().anyMatch(_ <= 0x7f)
                )
            }
        }

    /** Characters Spark's upper-casing lexer reads as ASCII letters (`ſ` ->
      * `S`, `ı` -> `I`, the Kelvin sign -> `K`): they can turn an ordinary
      * word into a keyword (`valueſ` is `VALUES`), so text holding one
      * anywhere is not resolved, on every engine (review round 3, finding 2). */
    private[datris] val KeywordFolders: Set[Char] = Set('\u017f', '\u0131', '\u212a')

    private[datris] def foldsToKeyword(sql: String): Boolean = {
        var i = 0
        while (i < sql.length) {
            if (KeywordFolders.contains(sql.charAt(i))) return true
            i += 1
        }
        false
    }

    private final class Acc(val engine: String) {
        val seen = new java.util.LinkedHashSet[Seq[String]]()

        /** CTE names whose own body is being walked (SQL Server, Snowflake). */
        var selfNames: Set[String] = Set.empty
        def add(parts: Seq[String]): Unit = {
            if (parts.exists(foldsOddly)) abort(UnrecognisedSource)
            if (seen.add(parts) && seen.size > MaxTables) abort(TooManyTables)
        }
        def result: Seq[Seq[String]] = {
            val b = Seq.newBuilder[Seq[String]]
            val it = seen.iterator()
            while (it.hasNext) b += it.next()
            b.result()
        }
    }

    private def walkStatement(plan: LogicalPlan, engine: String): Either[String, Seq[Seq[String]]] =
        try {
            if (!isQuery(plan)) Left(NotAQuery)
            else {
                val acc = new Acc(engine)
                walk(plan, Set.empty, acc)
                Right(acc.result)
            }
        } catch { case a: Abort => Left(a.reason) }

    /** The top of a read: a query operator or source (a CTE list over one). */
    private def isQuery(plan: LogicalPlan): Boolean = plan match {
        case w: UnresolvedWith => isQuery(w.child)
        case p => isOperator(p) || isSource(p)
    }

    /** Operators the walk passes through: their children and the subqueries
      * in their expressions are walked. */
    private def isOperator(p: LogicalPlan): Boolean = Operators.exists(_.isInstance(p))

    /** The operator classes the walk passes through. */
    private[ledger] val Operators: Seq[Class[_ <: LogicalPlan]] = Seq(
        classOf[Project],
        classOf[Filter],
        classOf[Aggregate],
        classOf[Join],
        classOf[Union],
        classOf[Intersect],
        classOf[Except],
        classOf[Distinct],
        classOf[Sort],
        classOf[GlobalLimit],
        classOf[LocalLimit],
        classOf[Offset],
        classOf[Tail],
        classOf[SubqueryAlias],
        classOf[UnresolvedHint],
        classOf[WithWindowDefinition],
        classOf[UnresolvedHaving],
        classOf[Pivot],
        classOf[Unpivot],
        classOf[Sample],
        classOf[LateralJoin],
        classOf[Deduplicate],
        classOf[RepartitionByExpression],
        classOf[Repartition],
        classOf[UnresolvedSubqueryColumnAliases],
        classOf[UnresolvedTVFAliases],
        classOf[Generate],
        classOf[UnresolvedWith]
    )

    /** The source classes (leaves) the walk understands. */
    private[ledger] val Sources: Seq[Class[_ <: LogicalPlan]] = Seq(
        classOf[UnresolvedRelation],
        classOf[RelationTimeTravel],
        classOf[UnresolvedInlineTable],
        classOf[OneRowRelation],
        classOf[LocalRelation],
        classOf[UnresolvedTableValuedFunction]
    )

    private def isSource(p: LogicalPlan): Boolean = Sources.exists(_.isInstance(p))

    private def lower(s: String): String = s.toLowerCase(Locale.ROOT)

    /** How a CTE name and a one-part reference are compared: case-folded, as
      * before; on PostgreSQL a quoted name exactly (`WITH "Orders" AS (...)`
      * is not what an unquoted `orders` refers to), both cut to the 63 bytes
      * PostgreSQL keeps, as it compares them. */
    private def nameKey(s: String, engine: String): String =
        if (engine == Postgres) ai.datris.util.PgIdentifier.kept(if (isMarked(s)) s.substring(1) else lower(s))
        else lower(s)

    private def walk(node: LogicalPlan, ctes: Set[String], acc: Acc): Unit = node match {
        case w: UnresolvedWith =>
            // Each CTE body sees the CTEs defined before it (not itself); the
            // statement under the list sees them all.
            var visible = ctes
            w.cteRelations.foreach { case (name, body) =>
                // A CTE name that folds oddly may not be the name a reference
                // matches (review round 3, finding 3).
                if (foldsOddly(name)) abort(UnrecognisedSource)
                val saved = acc.selfNames
                if (SelfReferencingCtes.contains(acc.engine)) acc.selfNames = saved + nameKey(name, acc.engine)
                try walk(body, visible, acc)
                finally acc.selfNames = saved
                visible = visible + nameKey(name, acc.engine)
            }
            walk(w.child, visible, acc)
        case r: UnresolvedRelation =>
            val parts = r.multipartIdentifier
            if (parts.isEmpty || isFilePath(parts)) abort(UnrecognisedSource)
            // SQL Server and Snowflake: a CTE's body naming the CTE itself
            // refers to the CTE (recursion), not to a table.
            if (parts.exists(foldsOddly)) abort(UnrecognisedSource)
            if (parts.size == 1 && acc.selfNames.contains(nameKey(parts.head, acc.engine))) abort(UnrecognisedSource)
            if (!(parts.size == 1 && ctes.contains(nameKey(parts.head, acc.engine)))) acc.add(parts)
        case t: RelationTimeTravel =>
            t.relation match {
                case r: UnresolvedRelation if r.multipartIdentifier.nonEmpty =>
                    val parts = r.multipartIdentifier
                    // A CTE body naming itself, as for a plain relation (review round 2, finding 3).
                    if (parts.exists(foldsOddly)) abort(UnrecognisedSource)
                    if (parts.size == 1 && acc.selfNames.contains(nameKey(parts.head, acc.engine))) abort(UnrecognisedSource)
                    if (!(parts.size == 1 && ctes.contains(nameKey(parts.head, acc.engine)))) acc.add(parts)
                case _ => abort(UnrecognisedSource)
            }
            expressions(node, ctes, acc)
        case _: UnresolvedInlineTable | _: OneRowRelation | _: LocalRelation =>
            expressions(node, ctes, acc)
        case f: UnresolvedTableValuedFunction =>
            if (!noTableFunction(f)) abort(UnrecognisedSource)
            expressions(node, ctes, acc)
        case g: Generate =>
            g.generator match {
                case u: UnresolvedGenerator if u.name.database.isEmpty && NoTableFunctions.contains(lower(u.name.funcName)) => ()
                case _ => abort(UnrecognisedSource)
            }
            children(node, ctes, acc)
        case a: SubqueryAlias =>
            // PostgreSQL's `FROM ONLY orders` and Databricks' `FROM STREAM
            // orders` parse as a table named `only` / `stream` aliased
            // `orders`: the wrong table, so not resolved.
            a.child match {
                case r: UnresolvedRelation if r.multipartIdentifier.size == 1 && AliasedKeywords.contains(lower(r.multipartIdentifier.head)) =>
                    abort(UnrecognisedSource)
                case _ => ()
            }
            children(node, ctes, acc)
        case p if isOperator(p) => children(node, ctes, acc)
        case _ => abort(UnrecognisedSource)
    }

    /** A one-part relation with an alias that is really a keyword before the table. */
    private val AliasedKeywords: Set[String] = Set("only", "stream")

    private def children(node: LogicalPlan, ctes: Set[String], acc: Acc): Unit = {
        node.children.foreach(walk(_, ctes, acc))
        expressions(node, ctes, acc)
    }

    /** Subqueries anywhere in the node's expressions (WHERE, select list,
      * LATERAL, a table function's arguments, inline rows, a named WINDOW). */
    private def expressions(node: LogicalPlan, ctes: Set[String], acc: Acc): Unit =
        expressionsOf(node).foreach((e: Expression) =>
            e.foreach {
                case s: SubqueryExpression => walk(s.plan, ctes, acc)
                case _ => ()
            }
        )

    /** Every expression held in the node's fields, through any container:
      * `QueryPlan.expressions` looks into Seq and Option but not into a Map
      * (`WithWindowDefinition.windowDefinitions`) or a tuple, so a subquery
      * there would be missed. Child plans are walked separately. */
    private[ledger] def expressionsOf(node: LogicalPlan): Seq[Expression] = {
        val out = Seq.newBuilder[Expression]
        def visit(v: Any): Unit = v match {
            case e: Expression => out += e
            case _: LogicalPlan => ()
            case m: scala.collection.Map[_, _] => m.foreach { case (k, x) => visit(k); visit(x) }
            case o: Option[_] => o.foreach(visit)
            case i: Iterable[_] => i.foreach(visit)
            case a: Array[_] => a.foreach(visit)
            case p: Product if p.getClass.getName.startsWith("scala.Tuple") => p.productIterator.foreach(visit)
            case _ => ()
        }
        node.productIterator.foreach(visit)
        out.result()
    }

    /** Spark's query-on-files form, `` format.`path` `` (`` delta.`/mnt/x` ``,
      * `` parquet.`s3://b/p` ``): files, not a table. */
    private def isFilePath(parts: Seq[String]): Boolean =
        parts.size == 2 && FileFormats.contains(lower(parts.head)) && (parts(1).contains("/") || parts(1).contains(":"))

    private val FileFormats: Set[String] = Set("delta", "parquet", "csv", "json", "orc", "text", "avro", "binaryfile", "iceberg")

    /** A one-part function on [[NoTableFunctions]], or Snowflake's
      * `TABLE(f(...))` with `f` on it. */
    private def noTableFunction(f: UnresolvedTableValuedFunction): Boolean =
        f.name match {
            case Seq(n) if NoTableFunctions.contains(lower(n)) => true
            case Seq(n) if lower(n) == "table" =>
                f.functionArgs match {
                    case Seq(u: UnresolvedFunction) =>
                        u.nameParts.size == 1 && NoTableFunctions.contains(lower(u.nameParts.head))
                    case _ => false
                }
            case _ => false
        }

    // ------------------------------------------------------------ lexical mismatch

    /** True when `engine` may split `sql` into strings, quoted names and
      * comments differently from Spark's lexer, so that text the store reads
      * as SQL (a FROM clause) could be inside what Catalyst takes for a
      * string, a quoted name or a comment, or the reverse. Scanned with
      * Spark's rules (`'...'` and `"..."` strings with backslash escapes,
      * `r'...'` raw strings, `` `...` `` names, `--` comments continued by a
      * backslash before the newline, nested `/* */`):
      *   - SQL Server: a `[` outside strings and comments (a bracketed name
      *     may hold a quote); a backslash escaping a quote in `'...'` or
      *     `"..."` (T-SQL has no backslash escape); a backtick.
      *   - PostgreSQL: a backslash escaping a quote in `'...'` or `"..."`
      *     (standard strings and quoted names have no backslash escape); a
      *     `$` outside strings (dollar quoting); a backtick.
      *   - Snowflake: a backslash escaping `"` in `"..."` (a quoted name has
      *     no backslash escape) or a quote in a raw `r'...'` (Snowflake reads
      *     `r` as a name and escapes the quote); a `$` outside strings (`$$`
      *     strings); `//` outside strings (a line comment); a comment opened inside a comment
      *     (Snowflake comments do not nest); a backtick.
      *   - Every store but Databricks: a line comment continued by a
      *     backslash before the newline (only Spark continues it).
      * Databricks runs Spark SQL: nothing. Over-refusing is the safe
      * direction: the record is unresolved, never a wrong exact. */
    private[ledger] def lexicalMismatch(sql: String, engine: String): Boolean = {
        if (engine == null || engine == Databricks) return false
        val tsql = engine == SqlServer
        val pg = engine == Postgres
        val sf = engine == Snowflake
        val n = sql.length
        def identChar(c: Char): Boolean = Character.isLetterOrDigit(c) || c == '_'
        var i = 0
        while (i < n) {
            val c = sql.charAt(i)
            val raw = (c == 'r' || c == 'R') && i + 1 < n && (sql.charAt(i + 1) == '\'' || sql.charAt(i + 1) == '"') &&
                (i == 0 || !identChar(sql.charAt(i - 1)))
            if (raw) {
                val q = sql.charAt(i + 1)
                i += 2
                while (i < n && sql.charAt(i) != q) {
                    if (sf && q == '\'' && sql.charAt(i) == '\\') return true
                    i += 1
                }
                i += 1
            } else if (c == '\'' || c == '"') {
                i += 1
                while (i < n && sql.charAt(i) != c) {
                    if (sql.charAt(i) == '\\') {
                        val next = if (i + 1 < n) sql.charAt(i + 1) else ' '
                        if (next == c && (tsql || pg || (sf && c == '"'))) return true
                        i += 1
                    }
                    i += 1
                }
                i += 1
            } else if (c == '`') {
                return true
            } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                // Spark ends a `--` comment at `\r` or `\n` (review round 2, finding 2).
                while (i < n && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    if (sql.charAt(i) == '\\' && i + 1 < n && (sql.charAt(i + 1) == '\n' || sql.charAt(i + 1) == '\r')) return true
                    i += 1
                }
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                // `/*+` is a hint to Spark, its body tokenised; to the engine it is a
                // comment (review round 2, finding 2).
                if (i + 2 < n && sql.charAt(i + 2) == '+') return true
                var open = 1
                i += 2
                while (i < n && open > 0) {
                    if (sql.charAt(i) == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                        // Spark does not nest a `/*+` (it closes at the first `*/`);
                        // PostgreSQL and SQL Server do (review round 3, finding 1).
                        if (sf || (i + 2 < n && sql.charAt(i + 2) == '+')) return true
                        open += 1
                        i += 2
                    } else if (sql.charAt(i) == '*' && i + 1 < n && sql.charAt(i + 1) == '/') { open -= 1; i += 2 }
                    else i += 1
                }
            } else {
                if (tsql && c == '[') return true
                if ((pg || sf) && c == '$') return true
                if (sf && c == '/' && i + 1 < n && sql.charAt(i + 1) == '/') return true
                i += 1
            }
        }
        false
    }

    // ------------------------------------------------------------ PostgreSQL quoted names

    /** `sql` with each PostgreSQL double-quoted name written as a Spark
      * backquoted name starting with [[QuotedMarker]] (`"a""b"` ->
      * `` `<marker>a"b` ``), everything else copied unchanged. Called after
      * [[lexicalMismatch]] (no backtick, no `$` outside strings, no
      * backslash before a quote, no hint comment, no continued `--`), so strings and
      * comments end where both lexers end them. A scanner, not a replace:
      *   - `'...'` (also `E'...'`) is a string, `''` inside it two adjacent
      *     quotes; copied as is, a `"` inside it stays in the string;
      *   - `--` to the end of the line and nested `/* */` are comments,
      *     copied as is;
      *   - `"..."` is one name: case kept, `""` is one `"`, a `.` is part of
      *     the name.
      * Left (never a guess) for: an unterminated quoted name or an empty one
      * (`parse-failed`, as PostgreSQL refuses them); `U&"..."` or `U&'...'`
      * (Unicode escapes the parser cannot apply), a quoted name holding a
      * backtick, a control character (NUL, newline, tab, ...), a Unicode
      * line or paragraph separator, a quoted name of only spaces, a number
      * with a name character straight after it (`1FROM`, which PostgreSQL 15+
      * refuses and Spark reads as one name), a number with `_` separators
      * (`1_000`: a name to Spark, a number to PostgreSQL 16), or text holding [[QuotedMarker]]
      * (`unrecognised-source`). */
    private val LineSeparator: Char = 0x2028.toChar
    private val ParagraphSeparator: Char = 0x2029.toChar

    private[ledger] def pgQuotedNames(sql: String): Either[String, String] = {
        val n = sql.length
        val out = new java.lang.StringBuilder(n + 16)
        def identChar(c: Char): Boolean = Character.isLetterOrDigit(c) || c == '_' || c == '$'
        var i = 0
        while (i < n) {
            val c = sql.charAt(i)
            if (c == QuotedMarker) return Left(UnrecognisedSource)
            if (
                (c == 'u' || c == 'U') && i + 2 < n && sql.charAt(i + 1) == '&' && (sql.charAt(i + 2) == '"' || sql.charAt(i + 2) == '\'') &&
                (i == 0 || !identChar(sql.charAt(i - 1)))
            )
                return Left(UnrecognisedSource)
            if (c == '\'') {
                val close = sql.indexOf('\'', i + 1)
                val end = if (close < 0) n else close + 1
                out.append(sql, i, end)
                i = end
            } else if (c == '"') {
                val name = new java.lang.StringBuilder()
                var j = i + 1
                var closed = false
                while (j < n && !closed) {
                    val d = sql.charAt(j)
                    if (d == '"') {
                        if (j + 1 < n && sql.charAt(j + 1) == '"') { name.append('"'); j += 2 }
                        else { closed = true; j += 1 }
                    } else {
                        if (d == '`' || d == QuotedMarker || Character.isISOControl(d) || d == LineSeparator || d == ParagraphSeparator)
                            return Left(UnrecognisedSource)
                        name.append(d)
                        j += 1
                    }
                }
                if (!closed || name.length == 0) return Left(ParseFailed)
                // Only spaces: PostgreSQL's name of spaces, which a blank check downstream
                // would take for "no name" (a schema of spaces became `public`).
                if (name.toString.trim.isEmpty) return Left(UnrecognisedSource)
                out.append('`').append(QuotedMarker).append(name).append('`')
                i = j
            } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                var j = i
                while (j < n && sql.charAt(j) != '\n' && sql.charAt(j) != '\r') j += 1
                out.append(sql, i, j)
                i = j
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                var open = 1
                var j = i + 2
                while (j < n && open > 0) {
                    if (sql.charAt(j) == '/' && j + 1 < n && sql.charAt(j + 1) == '*') { open += 1; j += 2 }
                    else if (sql.charAt(j) == '*' && j + 1 < n && sql.charAt(j + 1) == '/') { open -= 1; j += 2 }
                    else j += 1
                }
                out.append(sql, i, j)
                i = j
            } else if (Character.isLetter(c) || c == '_') {
                // A whole name, so a digit inside it (`t1`, `a1b`) is never taken for a number.
                var j = i + 1
                while (j < n && identChar(sql.charAt(j))) j += 1
                out.append(sql, i, j)
                i = j
            } else if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(sql.charAt(i + 1)) && (i == 0 || !identChar(sql.charAt(i - 1))))) {
                // PostgreSQL 15+ refuses a number with a name character straight after it
                // ("trailing junk after numeric literal"); Spark reads `1FROM` as one name and
                // the next word as its alias, hiding the table (`SELECT 1FROM secret`).
                val j = numericEnd(sql, i)
                if (j < n && identChar(sql.charAt(j))) return Left(UnrecognisedSource)
                // A number with `_` separators (`1_000`, `0x1_F`, `1.0_5`, `1e1_0`): Spark reads
                // the digits-and-underscores as a name, PostgreSQL 16 as a number, so the two never
                // agree on it (`SELECT 1_000. FROM secret` hides the table from Spark).
                if (sql.substring(i, j).indexOf('_') >= 0) return Left(UnrecognisedSource)
                out.append(sql, i, j)
                i = j
            } else {
                out.append(c)
                i += 1
            }
        }
        Right(out.toString)
    }

    /** Where the PostgreSQL numeric literal starting at `i` ends: `0x`/`0o`/`0b`
      * integers, else digits with an optional fraction and exponent (`1`,
      * `1.5`, `.5`, `1.`, `1e5`, `1.5e-3`), `_` separators allowed. An `e`
      * with no digits after it is not part of the number. */
    private def numericEnd(sql: String, i: Int): Int = {
        val n = sql.length
        def digits(from: Int, ok: Char => Boolean): Int = {
            var j = from
            while (j < n && (ok(sql.charAt(j)) || sql.charAt(j) == '_')) j += 1
            j
        }
        val c = sql.charAt(i)
        if (c == '0' && i + 1 < n && "xXoObB".indexOf(sql.charAt(i + 1).toInt) >= 0) {
            val radix = Character.toLowerCase(sql.charAt(i + 1)) match {
                case 'x' => 16
                case 'o' => 8
                case _ => 2
            }
            digits(i + 2, d => Character.digit(d, radix) >= 0 && d < 0x80)
        } else {
            val dec = (d: Char) => d >= '0' && d <= '9'
            var j = digits(i, dec)
            if (j < n && sql.charAt(j) == '.' && !(j + 1 < n && sql.charAt(j + 1) == '.')) j = digits(j + 1, dec)
            if (j < n && (sql.charAt(j) == 'e' || sql.charAt(j) == 'E')) {
                var k = j + 1
                if (k < n && (sql.charAt(k) == '+' || sql.charAt(k) == '-')) k += 1
                if (k < n && dec(sql.charAt(k))) j = digits(k, dec)
            }
            j
        }
    }

    // ------------------------------------------------------------ nesting pre-check

    /** The deepest `(` nesting outside string literals, quoted names and
      * comments (Spark's lexical rules: `'...'` and `"..."` with backslash
      * escapes, `` `...` `` with doubled backticks, `--` to the end of the
      * line, nested `/* */`). An approximation is safe: it only decides
      * whether a statement is too deep to hand to the parser. */
    private[ledger] def nesting(sql: String): Int = {
        var depth = 0
        var max = 0
        var i = 0
        val n = sql.length
        while (i < n) {
            val c = sql.charAt(i)
            if (c == '\'' || c == '"') {
                i += 1
                while (i < n && sql.charAt(i) != c) {
                    if (sql.charAt(i) == '\\') i += 1
                    i += 1
                }
                i += 1
            } else if (c == '`') {
                i += 1
                while (i < n && sql.charAt(i) != '`') i += 1
                i += 1
            } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                while (i < n && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') i += 1
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                var open = 1
                i += 2
                while (i < n && open > 0) {
                    if (sql.charAt(i) == '/' && i + 1 < n && sql.charAt(i + 1) == '*') { open += 1; i += 2 }
                    else if (sql.charAt(i) == '*' && i + 1 < n && sql.charAt(i + 1) == '/') { open -= 1; i += 2 }
                    else i += 1
                }
            } else {
                if (c == '(') {
                    depth += 1
                    if (depth > max) max = depth
                } else if (c == ')' && depth > 0) depth -= 1
                i += 1
            }
        }
        max
    }
}
