package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{Destination, ObjectStore, PipelineConfig}
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

/** Story: iceberg-partition-spec-is-the-guard (Decision 2a). A save that
  * changes which columns `partitionBy` names on an existing object-store
  * pipeline is accepted, and `warnings` gains one line saying what the
  * change will and will not do. The line comes from the pure helper
  * `PipelineAPIController.partitionChangeNote(stored, candidate)`, which
  * `savePipelineCore` adds where `warnings` is assembled; None leaves the
  * save body as it is today. */
class PipelinePartitionChangeNoteSpec extends AnyFunSuite {

    private val prefix = "orders_lake"

    private def os(fileFormat: String, partitionBy: Seq[String]): PipelineConfig =
        PipelineConfig(
            name = "orders",
            destination = Destination(objectStore =
                ObjectStore(
                    prefixKey = prefix,
                    fileFormat = fileFormat,
                    partitionBy = if (partitionBy == null) null else new java.util.ArrayList[String](partitionBy.asJava)
                )
            )
        )

    private def note(stored: PipelineConfig, candidate: PipelineConfig): Option[String] =
        PipelineAPIController.partitionChangeNote(stored, candidate)

    private val icebergEdit = () => note(os("iceberg", Seq("region")), os("iceberg", Seq("year")))
    private val parquetEdit = () => note(os("parquet", Seq("region")), os("parquet", Seq("year")))
    private val orcEdit = () => note(os("orc", Seq("region")), os("orc", Seq("region", "year")))

    test("an edited partitionBy on a stored iceberg pipeline is accepted with the iceberg line") {
        val line = icebergEdit()
        assert(line.isDefined, "an iceberg partitionBy edit must produce a save warning")
        val l = line.get
        assert(l.contains("The Iceberg table at"), l)
        assert(l.contains(prefix), "names the table's prefix: " + l)
        assert(l.matches("(?s).*keeps the partitioning it was created with \\(\\W*region\\W*\\).*"), "names the table's old list: " + l)
        assert(l.contains("the new partitionBy takes effect only if the table is rebuilt"), l)
        assert(l.contains("deleteBeforeWrite"), l)
        assert(!l.contains("New files will be partitioned by"), "not the Parquet and ORC line: " + l)
    }

    test("on parquet with the layout line") {
        for ((label, line, newList) <- Seq(("parquet", parquetEdit(), "year"), ("orc", orcEdit(), "region\\W+year"))) {
            assert(line.isDefined, label + ": a partitionBy edit must produce a save warning")
            val l = line.get
            assert(l.matches(s"(?s).*New files will be partitioned by\\W*$newList\\W*;.*"), label + ": names the new list: " + l)
            assert(l.matches(s"(?s).*files already at .*$prefix.* keep\\W*region\\b.*"), label + ": names the prefix and the old list: " + l)
            assert(l.contains("readers may not read both layouts together"), label + ": " + l)
            assert(!l.contains("Iceberg"), label + ": not the iceberg line: " + l)
        }
        // A parquet pipeline with no fileFormat is parquet (the default).
        assert(note(os(null, Seq("region")), os(null, Seq("year"))).exists(_.contains("New files will be partitioned by")))
    }

    test("on parquet and orc a reordered list changes the directory nesting and gets the layout line, both lists in their own order") {
        for (format <- Seq("parquet", "orc", null)) {
            val line = note(os(format, Seq("region", "year")), os(format, Seq("year", "region")))
            assert(line.isDefined, s"$format: a reorder must produce the layout line")
            val l = line.get
            assert(l.matches("(?s).*New files will be partitioned by\\W*year\\W+region\\W*;.*"), s"$format: the new list in its order: " + l)
            assert(l.matches(s"(?s).*files already at .*$prefix.* keep\\W*region\\W+year\\b.*"), s"$format: the old list in its order: " + l)
            assert(l.contains("readers may not read both layouts together"), s"$format: " + l)
        }
    }

    test("on iceberg a reordered list yields no line") {
        assert(note(os("iceberg", Seq("region", "year")), os("iceberg", Seq("year", "region"))).isEmpty)
        assert(note(os("iceberg", Seq("region", "year")), os("iceberg", Seq("Year", "REGION"))).isEmpty, "reordered and case")
    }

    test("an unchanged partitionBy, a case-only difference in the same order and a create yield no line") {
        for (format <- Seq("iceberg", "parquet", "orc", null)) {
            assert(note(os(format, Seq("region", "year")), os(format, Seq("region", "year"))).isEmpty, s"$format: unchanged")
            assert(note(os(format, Seq("region", "year")), os(format, Seq("REGION", "Year"))).isEmpty, s"$format: case only, same order")
            assert(note(null, os(format, Seq("region", "year"))).isEmpty, s"$format: a create (nothing stored)")
            assert(note(os(format, null), os(format, null)).isEmpty, s"$format: unpartitioned both sides")
        }
        // Not an object-store pipeline on either side: nothing to say.
        val noObjectStore = PipelineConfig(name = "orders", destination = Destination())
        assert(note(noObjectStore, noObjectStore).isEmpty)
    }

    test("a save that changes something else but not partitionBy yields no partition line") {
        for (format <- Seq("iceberg", "parquet", "orc", null)) {
            val stored = os(format, Seq("region", "year"))
            val movedPrefix = stored.copy(destination =
                stored.destination.copy(objectStore = stored.destination.objectStore.copy(prefixKey = "orders_lake_v2"))
            )
            assert(note(stored, movedPrefix).isEmpty, s"$format: prefix changed")
            val otherFields = stored.copy(
                catalog = "sales",
                destination = stored.destination.copy(objectStore = stored.destination.objectStore.copy(writeMode = "overwrite"))
            )
            assert(note(stored, otherFields).isEmpty, s"$format: catalog and writeMode changed")
        }
    }

    // A non-empty list to or from [] stays accepted (only null on one side is
    // refused by the validator), so the save says what it does.
    private val toEmpty = (format: String) => note(os(format, Seq("region", "year")), os(format, Nil))
    private val fromEmpty = (format: String) => note(os(format, Nil), os(format, Seq("region", "year")))

    test("on parquet and orc a list to an empty list gets the not-partitioned layout line") {
        for (format <- Seq("parquet", "orc", null)) {
            val line = toEmpty(format)
            assert(line.isDefined, s"$format: list -> [] must produce a save warning")
            val l = line.get
            assert(l.contains("New files will not be partitioned;"), s"$format: " + l)
            assert(l.matches(s"(?s).*files already at .*$prefix.* keep\\W*region\\W+year\\b.*"), s"$format: names the prefix and the old list: " + l)
            assert(l.contains("readers may not read both layouts together"), s"$format: " + l)
            assert(!l.contains("Iceberg"), s"$format: not the iceberg line: " + l)
        }
    }

    test("on parquet and orc an empty list to a list gets the layout line saying existing files are not partitioned") {
        for (format <- Seq("parquet", "orc", null)) {
            val line = fromEmpty(format)
            assert(line.isDefined, s"$format: [] -> list must produce a save warning")
            val l = line.get
            assert(l.matches("(?s).*New files will be partitioned by\\W*region\\W+year\\W*;.*"), s"$format: names the new list: " + l)
            assert(l.matches(s"(?s).*files already at .*$prefix.* are not partitioned\\b.*"), s"$format: names the prefix, not partitioned: " + l)
            assert(l.contains("readers may not read both layouts together"), s"$format: " + l)
            assert(!l.contains("Iceberg"), s"$format: not the iceberg line: " + l)
        }
    }

    test("on iceberg a list to an empty list gets the iceberg line naming the table's partitioning") {
        val line = toEmpty("iceberg")
        assert(line.isDefined, "iceberg list -> [] must produce a save warning")
        val l = line.get
        assert(l.contains("The Iceberg table at") && l.contains(prefix), l)
        assert(l.matches("(?s).*keeps the partitioning it was created with \\(\\W*region\\W+year\\W*\\).*"), "names the old list: " + l)
        assert(l.contains("the new partitionBy takes effect only if the table is rebuilt (deleteBeforeWrite, or delete the data and re-register)"), l)
    }

    test("on iceberg an empty list to a list says the table was created without partitioning and stays that way") {
        val line = fromEmpty("iceberg")
        assert(line.isDefined, "iceberg [] -> list must produce a save warning")
        val l = line.get
        assert(l.contains("The Iceberg table at") && l.contains(prefix), l)
        assert(l.contains("was created without partitioning and stays that way;"), l)
        assert(l.contains("the new partitionBy takes effect only if the table is rebuilt (deleteBeforeWrite, or delete the data and re-register)"), l)
        assert(!l.contains("keeps the partitioning it was created with"), l)
    }

    test("null to an empty list, an empty list to null and empty to empty yield no line") {
        for (format <- Seq("iceberg", "parquet", "orc", null)) {
            assert(note(os(format, null), os(format, Nil)).isEmpty, s"$format: null -> []")
            assert(note(os(format, Nil), os(format, null)).isEmpty, s"$format: [] -> null")
            assert(note(os(format, Nil), os(format, Nil)).isEmpty, s"$format: [] -> []")
        }
    }

    test("no line contains error or exception") {
        val lines = Seq(icebergEdit(), parquetEdit(), orcEdit()) ++
            Seq("iceberg", "parquet", "orc", null).flatMap(f => Seq(toEmpty(f), fromEmpty(f)))
        assert(lines.forall(_.isDefined), lines.toString)
        lines.flatten.foreach { l =>
            assert(!l.toLowerCase.contains("error"), l)
            assert(!l.toLowerCase.contains("exception"), l)
        }
    }

    // Implementer's cases (lead's ruling on a moved location and
    // deleteBeforeWrite): no partition line when the stored location is not
    // kept as it is.
    private def edited(c: PipelineConfig, f: ObjectStore => ObjectStore): PipelineConfig =
        c.copy(destination = c.destination.copy(objectStore = f(c.destination.objectStore)))
    private def withList(c: PipelineConfig, cols: Seq[String]): PipelineConfig =
        edited(c, _.copy(partitionBy = new java.util.ArrayList[String](cols.asJava)))

    test("a partitionBy edit that also moves the prefix or the bucket yields no line") {
        for (format <- Seq("iceberg", "parquet", "orc", null); (from, to) <- Seq(Seq("region") -> Seq("year"), Seq("region") -> Nil, Nil -> Seq("year"))) {
            val stored = os(format, from)
            val candidate = withList(stored, to)
            assert(note(stored, candidate).isDefined, s"$format $from -> $to: the edit alone gets a line")
            assert(note(stored, edited(candidate, _.copy(prefixKey = "orders_lake_v2"))).isEmpty, s"$format $from -> $to: prefix moved")
            assert(note(stored, edited(candidate, _.copy(destinationBucketOverride = "other-bucket"))).isEmpty, s"$format $from -> $to: bucket moved")
            assert(note(stored, edited(candidate, _.copy(prefixKey = "/" + prefix + "/"))).isDefined, s"$format $from -> $to: same prefix, slashes only")
        }
    }

    test("a partitionBy edit with deleteBeforeWrite yields no line, except on an iceberg table Unity Catalog may hold") {
        for (format <- Seq("iceberg", "parquet", "orc", null); (from, to) <- Seq(Seq("region") -> Seq("year"), Seq("region") -> Nil, Nil -> Seq("year"))) {
            val stored = os(format, from)
            val candidate = edited(withList(stored, to), _.copy(deleteBeforeWrite = true))
            assert(note(stored, candidate).isEmpty, s"$format $from -> $to: the prefix is cleared before the next write")
        }
        val uc = ai.datris.model.UnityCatalogSync(enabled = true)
        val stored = os("iceberg", Seq("region")).copy(unityCatalog = uc)
        val candidate = edited(withList(stored, Seq("year")), _.copy(deleteBeforeWrite = true))
        assert(note(stored, candidate).exists(_.contains("keeps the partitioning it was created with")), "catalog block on both sides")
        assert(note(stored, candidate.copy(unityCatalog = null)).isDefined, "catalog block on the stored side only")
        val parquetStored = os("parquet", Seq("region")).copy(unityCatalog = uc)
        assert(note(parquetStored, edited(withList(parquetStored, Seq("year")), _.copy(deleteBeforeWrite = true))).isEmpty, "parquet: cleared")
    }
}
