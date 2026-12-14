package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.DatrisException
import org.apache.commons.csv.{CSVFormat, CSVParser}

import java.io.{InputStream, InputStreamReader, PushbackInputStream, StringWriter, Writer}
import scala.collection.JavaConverters._

class CSVReader {
    def readFromStream(
        inputStream: InputStream,
        header: Boolean,
        delimiter: String,
        columnList: List[String],
        columnFilter: List[String],
        trimColumns: Boolean = false,
        removeHeader: Boolean = false
    ): String = {
        val out = new StringWriter
        readToWriter(inputStream, header, delimiter, columnList, columnFilter, trimColumns, removeHeader, out)
        out.toString
    }

    /** Streaming form of [[readFromStream]]: the same parsing and the same
      * output bytes (rows joined by "\n", no trailing newline), written to
      * `out` one record at a time instead of accumulated. Returns the number
      * of rows written — the header line counts as a row unless
      * `header && removeHeader`. Takes ownership of `inputStream`: closing the
      * parser closes the reader chain (and with it the stream). `out` is not
      * closed. A UTF-8 byte order mark at the start of `inputStream` is not
      * read: it is neither part of the header's first name nor, in a file
      * without a header, of the first value. */
    def readToWriter(
        inputStream: InputStream,
        header: Boolean,
        delimiter: String,
        columnList: List[String],
        columnFilter: List[String],
        trimColumns: Boolean = false,
        removeHeader: Boolean = false,
        out: Writer
    ): Long = readToWriterReporting(inputStream, header, delimiter, columnList, columnFilter, trimColumns, removeHeader, out).rows

    /** [[readToWriter]], also reporting whether the last row written was
      * empty (a one-column row with no value). No terminator is written here
      * for such a row: a caller joining several files owns the one after the
      * last file (plans/stories/csv-empty-cells-row-loss.md). */
    def readToWriterReporting(
        inputStream: InputStream,
        header: Boolean,
        delimiter: String,
        columnList: List[String],
        columnFilter: List[String],
        trimColumns: Boolean = false,
        removeHeader: Boolean = false,
        out: Writer
    ): CSVReader.Written = {
        val columnNumbers = columnFilter.flatMap(filteredColumn => {
            columnList.zipWithIndex.flatMap { case (column, index) =>
                if (filteredColumn.equalsIgnoreCase(column)) Some(index) else None
            }
        })
        // A filter that names columns none of which the source has would stage
        // one blank row per record — a count that disagrees with what the rows
        // hold. Fail the run and name both sides instead.
        if (columnFilter.nonEmpty && columnNumbers.isEmpty) {
            inputStream.close()
            throw new DatrisException(
                "None of the columns to read [" + columnFilter.mkString(", ") + "] exist in the source header [" +
                    columnList.mkString(", ") + "]. Check the pipeline's source schema against the file's header row."
            )
        }

        // The byte order mark check reads ahead of the parser; a failure there
        // still closes the stream, as the parser would have.
        val in =
            try CSVReader.withoutByteOrderMark(inputStream)
            catch { case e: Throwable => inputStream.close(); throw e }
        Loan.withResource(
            new CSVParser(
                new InputStreamReader(in),
                CSVFormat.RFC4180.builder().setDelimiter(delimiter).setIgnoreEmptyLines(true).setTrim(trimColumns).build()
            )
        ) { parser =>
            var written = 0L
            var lastEmpty = false
            var skipHeader = header && removeHeader
            val records = parser.iterator()
            while (records.hasNext) {
                val record = records.next()
                if (skipHeader)
                    skipHeader = false
                else {
                    val line = columnNumbers.map(colNumber => {
                        val value = record.get(colNumber)
                        // A lone "\r" must be quoted too: the staged file is read
                        // back record by record (StagedRows), and an unquoted CR
                        // would be taken as a line terminator.
                        if (value != null && (value.contains(delimiter) || value.contains("\"") || value.contains("\n") || value.contains("\r")))
                            "\"" + value.replace("\"", "\"\"") + "\""
                        else
                            value
                    }).mkString(delimiter)
                    if (written > 0) out.write("\n")
                    out.write(line)
                    lastEmpty = line.isEmpty
                    written += 1
                }
            }
            CSVReader.Written(written, lastEmpty)
        }
    }

    def readFile(
        url: String,
        header: Boolean,
        delimiter: String,
        columnList: List[String],
        columnFilter: List[String],
        trimColumns: Boolean = false,
        removeHeader: Boolean = false
    ): String = {
        // Determine the column #'s to read
        val columnNumbers = columnFilter.flatMap(filteredColumn => {
            columnList.zipWithIndex.flatMap { case (column, index) =>
                if (filteredColumn.equalsIgnoreCase(column))
                    Some(index)
                else
                    None
            }
        })

        // Read the file using Apache commons-csv. The parser owns the reader
        // chain down to the object-store stream; closing it releases the
        // connection (previously leaked — the reader was never closed).
        val bufferedReader = ObjectStoreUtil.getBufferedReader(ObjectStoreUtil.getBucket(url), ObjectStoreUtil.getKey(url))
        val rows = Loan.withResource(
            new CSVParser(bufferedReader, CSVFormat.RFC4180.builder().setDelimiter(delimiter).setIgnoreEmptyLines(true).setTrim(trimColumns).build())
        ) { parser =>
            // Get only the columns in the column filter
            parser.getRecords.asScala.map(record => {
                columnNumbers.map(colNumber => {
                    val value = record.get(colNumber)
                    if (value != null && (value.contains(delimiter) || value.contains("\"") || value.contains("\n")))
                        "\"" + value.replace("\"", "\"\"") + "\""
                    else
                        value
                }).mkString(delimiter)
            }).toList
        }

        if (header && removeHeader)
            rows.tail.mkString("\n")
        else
            rows.mkString("\n")
    }
}

object CSVReader {

    /** What [[CSVReader.readToWriter]] wrote: the row count, and whether the
      * last row was empty (so the staged file needs a closing "\n"). */
    case class Written(rows: Long, lastRowEmpty: Boolean)

    /** `in` without a leading UTF-8 byte order mark (EF BB BF); any other
      * first bytes are read back unchanged. */
    def withoutByteOrderMark(in: InputStream): InputStream = {
        val pushback = new PushbackInputStream(in, 3)
        val head = new Array[Byte](3)
        var n = 0
        var eof = false
        while (n < 3 && !eof) {
            val r = pushback.read(head, n, 3 - n)
            if (r < 0) eof = true else n += r
        }
        val bom = n == 3 && head(0) == 0xef.toByte && head(1) == 0xbb.toByte && head(2) == 0xbf.toByte
        if (!bom && n > 0) pushback.unread(head, 0, n)
        pushback
    }
}
