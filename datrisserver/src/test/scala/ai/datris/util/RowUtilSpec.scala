package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._
import scala.collection.mutable.ListBuffer

/** `RowUtil.getRowAsMap`, the cells a row function receives
  * (plans/stories/csv-empty-cells-row-loss.md, Part A, Decisions 3-5).
  *
  * The row is split on the delimiter literally (`Pattern.quote`) with limit
  * -1: a trailing empty cell is `""` (as an empty middle cell already is), a
  * regex-special delimiter splits where it stands, and a row that is
  * genuinely short still fails with "refers to position". Quote-aware
  * splitting is NOT in this story (Decision 5): the pin below holds today's
  * result for a quoted cell holding the delimiter until the follow-up story
  * changes it. */
class RowUtilSpec extends AnyFunSuite {

    private def config(names: Seq[String], delimiter: String): PipelineConfig = {
        val fields = new java.util.ArrayList[SchemaField](names.map(n => SchemaField(n, "string")).asJava)
        PipelineConfig(
            name = "rowutil",
            source = Source(
                schemaProperties = SchemaProperties("db", fields),
                fileAttributes = FileAttributes(csvAttributes = CsvAttributes(delimiter = delimiter))
            ),
            destination = Destination(schemaProperties = SchemaProperties("db", fields))
        )
    }

    private val header3 = List("c1", "c2", "c3")

    /** The cells by column name (the map's iteration order is not under test). */
    private def cells(row: String, delimiter: String, header: List[String] = header3): Map[String, Any] =
        RowUtil.getRowAsMap(row, config(header, delimiter), header).toMap

    private def show(d: String): String = if (d == "\t") "tab" else d

    /** Table rows: (row with `D` for the delimiter, expected c1, c2, c3). */
    private val trailingEmpty: Seq[(String, List[String])] = Seq(
        "aDbD" -> List("a", "b", ""),
        "aDD" -> List("a", "", ""),
        "DD" -> List("", "", "")
    )

    test("trailing empty cells are \"\" for the comma, tab and | delimiters (a,b, / a,, / ,,)") {
        val problems = ListBuffer[String]()
        for (d <- Seq(",", "\t", "|"); (template, expected) <- trailingEmpty) {
            val row = template.replace("D", d)
            val label = show(d) + " " + row.replace("\t", "<tab>")
            try {
                val got = cells(row, d)
                val want = header3.zip(expected).toMap
                if (got != want) problems += label + ": " + got + ", expected " + want
            } catch { case e: Exception => problems += label + ": threw " + e.getMessage }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("a genuinely short row (a,b against c1,c2,c3) still fails with \"refers to position\", for the comma, tab and | delimiters") {
        val problems = ListBuffer[String]()
        for (d <- Seq(",", "\t", "|")) {
            val row = "a" + d + "b"
            try problems += show(d) + ": no error, got " + cells(row, d)
            catch {
                case e: DatrisException =>
                    if (!e.getMessage.contains("Column 'c3' refers to position 2 but row only has 2 column(s)"))
                        problems += show(d) + ": " + e.getMessage
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("a|b|c with the | delimiter gives a, b, c (the delimiter is not a regex)") {
        assert(cells("a|b|c", "|") == Map("c1" -> "a", "c2" -> "b", "c3" -> "c"))
    }

    test("every other regex-special delimiter (. * + ? ^ $) splits literally") {
        val problems = ListBuffer[String]()
        for (d <- Seq(".", "*", "+", "?", "^", "$")) {
            val row = "a" + d + "b" + d + "c"
            try {
                val got = cells(row, d)
                if (got != Map("c1" -> "a", "c2" -> "b", "c3" -> "c")) problems += d + ": " + got
            } catch { case e: Exception => problems += d + ": threw " + e.getMessage }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
    }

    test("a one-column row that is one empty value gives \"\"") {
        assert(cells("", ",", List("c1")) == Map("c1" -> ""))
    }

    test("an empty middle cell is \"\" as before (a,,c)") {
        assert(cells("a,,c", ",") == Map("c1" -> "a", "c2" -> "", "c3" -> "c"))
    }

    // Decision 5: quote-aware splitting is a follow-up story. This pin holds
    // today's (wrong) result so that story finds it and changes it on purpose.
    test("PINNED for the quote-aware RowUtil follow-up story: a quoted cell holding the delimiter is split inside the quotes today") {
        assert(cells("\"x,y\",b,c", ",") == Map("c1" -> "\"x", "c2" -> "y\"", "c3" -> "b"))
    }
}
