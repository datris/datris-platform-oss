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
  * (SELECT * FROM orders)` reads the table `orders`. */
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

    private final class Abort(val reason: String) extends RuntimeException(reason, null, false, false)

    private def abort(reason: String): Nothing = throw new Abort(reason)

    /** Left(reason) or the distinct multi-part names `sql` reads. Reasons:
      * [[ParseFailed]] (also null, blank, several statements), [[TooLong]],
      * [[TooDeep]], [[TooManyTables]], [[UnrecognisedSource]], [[NotAQuery]]. */
    def tablesRead(sql: String): Either[String, Seq[Seq[String]]] =
        try {
            if (sql == null || sql.trim.isEmpty) Left(ParseFailed)
            else if (sql.length > MaxLength) Left(TooLong)
            else if (nesting(sql) > MaxNesting) Left(TooDeep)
            else {
                val plan =
                    try Right(CatalystSqlParser.parsePlan(sql))
                    catch {
                        case _: StackOverflowError => Left(TooDeep)
                        case NonFatal(_) => Left(ParseFailed)
                    }
                plan.flatMap(walkStatement)
            }
        } catch {
            case _: StackOverflowError => Left(TooDeep)
            case t: Throwable => Left(UnrecognisedSource + ": " + t.getClass.getSimpleName)
        }

    // ------------------------------------------------------------ the walk

    private final class Acc {
        val seen = new java.util.LinkedHashSet[Seq[String]]()
        def add(parts: Seq[String]): Unit =
            if (seen.add(parts) && seen.size > MaxTables) abort(TooManyTables)
        def result: Seq[Seq[String]] = {
            val b = Seq.newBuilder[Seq[String]]
            val it = seen.iterator()
            while (it.hasNext) b += it.next()
            b.result()
        }
    }

    private def walkStatement(plan: LogicalPlan): Either[String, Seq[Seq[String]]] =
        try {
            if (!isQuery(plan)) Left(NotAQuery)
            else {
                val acc = new Acc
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
    private def isOperator(p: LogicalPlan): Boolean = p match {
        case _: Project | _: Filter | _: Aggregate | _: Join | _: Union | _: Intersect | _: Except | _: Distinct | _: Sort | _: GlobalLimit |
            _: LocalLimit | _: Offset | _: Tail | _: SubqueryAlias | _: UnresolvedHint | _: WithWindowDefinition | _: UnresolvedHaving | _: Pivot |
            _: Unpivot | _: Sample | _: LateralJoin | _: Deduplicate | _: RepartitionByExpression | _: Repartition |
            _: UnresolvedSubqueryColumnAliases | _: UnresolvedTVFAliases | _: Generate | _: UnresolvedWith =>
            true
        case _ => false
    }

    private def isSource(p: LogicalPlan): Boolean = p match {
        case _: UnresolvedRelation | _: RelationTimeTravel | _: UnresolvedInlineTable | _: OneRowRelation | _: LocalRelation |
            _: UnresolvedTableValuedFunction =>
            true
        case _ => false
    }

    private def lower(s: String): String = s.toLowerCase(Locale.ROOT)

    private def walk(node: LogicalPlan, ctes: Set[String], acc: Acc): Unit = node match {
        case w: UnresolvedWith =>
            // Each CTE body sees the CTEs defined before it (not itself); the
            // statement under the list sees them all.
            var visible = ctes
            w.cteRelations.foreach { case (name, body) =>
                walk(body, visible, acc)
                visible = visible + lower(name)
            }
            walk(w.child, visible, acc)
        case r: UnresolvedRelation =>
            val parts = r.multipartIdentifier
            if (parts.isEmpty || isFilePath(parts)) abort(UnrecognisedSource)
            if (!(parts.size == 1 && ctes.contains(lower(parts.head)))) acc.add(parts)
        case t: RelationTimeTravel =>
            t.relation match {
                case r: UnresolvedRelation if r.multipartIdentifier.nonEmpty => acc.add(r.multipartIdentifier)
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
            // PostgreSQL's `FROM ONLY orders` parses as a table named `only`
            // aliased `orders`: the wrong table, so not resolved.
            a.child match {
                case r: UnresolvedRelation if r.multipartIdentifier.size == 1 && lower(r.multipartIdentifier.head) == "only" =>
                    abort(UnrecognisedSource)
                case _ => ()
            }
            children(node, ctes, acc)
        case p if isOperator(p) => children(node, ctes, acc)
        case _ => abort(UnrecognisedSource)
    }

    private def children(node: LogicalPlan, ctes: Set[String], acc: Acc): Unit = {
        node.children.foreach(walk(_, ctes, acc))
        expressions(node, ctes, acc)
    }

    /** Subqueries anywhere in the node's expressions (WHERE, select list,
      * LATERAL, a table function's arguments, inline rows). */
    private def expressions(node: LogicalPlan, ctes: Set[String], acc: Acc): Unit =
        node.expressions.foreach((e: Expression) =>
            e.foreach {
                case s: SubqueryExpression => walk(s.plan, ctes, acc)
                case _ => ()
            }
        )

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
                while (i < n && sql.charAt(i) != '\n') i += 1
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
