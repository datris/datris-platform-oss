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

    // The texts (Docker e2e FAIL 2, lead's direction): the stored config's
    // previous list need not be the table's or the files' real partitioning
    // (a second edit), so no line names a partition list or says how the
    // table was created; each says the existing data keeps the partitioning
    // it already has and the edit does not repartition it.
    private val IcebergLead = "The Iceberg table at " + prefix + " keeps the partitioning it already has; this edit does not repartition it, and "
    private val RebuildTail = "the new partitionBy takes effect only if the table is rebuilt (deleteBeforeWrite, or delete the data and re-register)."
    private val CatalogTail =
        "deleteBeforeWrite does not rebuild a table held by Unity Catalog, so the new partitionBy takes effect only if the table is dropped there and re-registered."
    private val FilesLead = "Files already at " + prefix + " keep the partitioning they already have; this edit does not repartition them. "
    private val LayoutTail = "New files are written with the new partitionBy, and readers may not read both layouts together."
    private val EmptyPrefixTail = "With this writeMode nothing is written while the prefix holds files, so the new partitionBy applies only once it is empty."

    private val icebergEdit = () => note(os("iceberg", Seq("region")), os("iceberg", Seq("year")))
    private val parquetEdit = () => note(os("parquet", Seq("region")), os("parquet", Seq("year")))
    private val orcEdit = () => note(os("orc", Seq("region")), os("orc", Seq("region", "year")))

    test("an edited partitionBy on a stored iceberg pipeline is accepted with the iceberg line") {
        val line = icebergEdit()
        assert(line.isDefined, "an iceberg partitionBy edit must produce a save warning")
        val l = line.get
        assert(l == IcebergLead + RebuildTail, l)
        assert(!l.contains("New files"), "not the Parquet and ORC line: " + l)
    }

    test("on parquet with the layout line") {
        for ((label, line) <- Seq(("parquet", parquetEdit()), ("orc", orcEdit()))) {
            assert(line.isDefined, label + ": a partitionBy edit must produce a save warning")
            val l = line.get
            assert(l == FilesLead + LayoutTail, label + ": " + l)
            assert(!l.contains("Iceberg"), label + ": not the iceberg line: " + l)
        }
        // A parquet pipeline with no fileFormat is parquet (the default).
        assert(note(os(null, Seq("region")), os(null, Seq("year"))).contains(FilesLead + LayoutTail))
    }

    test("on parquet and orc a reordered list changes the directory nesting and gets the layout line") {
        for (format <- Seq("parquet", "orc", null)) {
            val line = note(os(format, Seq("region", "year")), os(format, Seq("year", "region")))
            assert(line.contains(FilesLead + LayoutTail), s"$format: a reorder must produce the layout line: " + line)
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

    test("on parquet and orc a list to an empty list gets the layout line") {
        for (format <- Seq("parquet", "orc", null)) {
            val line = toEmpty(format)
            assert(line.contains(FilesLead + LayoutTail), s"$format: list -> [] must produce the layout line: " + line)
        }
    }

    test("on parquet and orc an empty list to a list gets the layout line") {
        for (format <- Seq("parquet", "orc", null)) {
            val line = fromEmpty(format)
            assert(line.contains(FilesLead + LayoutTail), s"$format: [] -> list must produce the layout line: " + line)
        }
    }

    test("on iceberg a list to an empty list and an empty list to a list get the same iceberg line") {
        assert(toEmpty("iceberg").contains(IcebergLead + RebuildTail), toEmpty("iceberg"))
        assert(fromEmpty("iceberg").contains(IcebergLead + RebuildTail), fromEmpty("iceberg"))
    }

    test("e2e FAIL 2: no line names a partition list or says how the table was created (the stored list need not be the real one)") {
        // e2e: a table partitioned by region, saved [] then [region], was
        // described as "created without partitioning"; saved [year] then
        // [region], as "created with (year)". Parquet: [year] -> [region]
        // said the files "keep [year]" when none was written under year.
        val columns = Seq("region", "year", "country")
        val problems = scala.collection.mutable.ListBuffer[String]()
        for (
            format <- Seq("iceberg", "parquet", "orc", null);
            mode <- Seq(null, "append", "merge", "ignore", "errorifexists", "overwrite");
            (from, to) <- Seq(Nil -> Seq("region"), Seq("year") -> Seq("region"), Seq("region") -> Nil, Seq("region", "year") -> Seq("country"))
        ) {
            val stored = os(format, from)
            for (block <- Seq(null, uc("rest")); dbw <- Seq(false, true)) {
                val candidate = edited(withList(stored, to), _.copy(writeMode = mode, deleteBeforeWrite = dbw)).copy(unityCatalog = block)
                note(stored.copy(unityCatalog = block), candidate).foreach { l =>
                    val label = s"$format $mode $from -> $to uc=$block dbw=$dbw: "
                    columns.filter(c => l.toLowerCase.contains(c)).foreach(c => problems += label + "names column " + c + ": " + l)
                    if (l.contains("[") || l.contains("(" + from.mkString(", ") + ")")) problems += label + "names a list: " + l
                    if (l.toLowerCase.contains("created")) problems += label + "says how the table was created: " + l
                    if (!l.contains("already ha")) problems += label + "does not say the existing data keeps its partitioning: " + l
                    if (!l.contains("does not repartition")) problems += label + "does not say the edit does not repartition: " + l
                    if (l.toLowerCase.contains("error") || l.toLowerCase.contains("exception")) problems += label + "failure word: " + l
                }
            }
        }
        assert(problems.isEmpty, problems.mkString("\n"))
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

    private val edits = Seq(Seq("region") -> Seq("year"), Seq("region") -> Nil, Nil -> Seq("year"))
    private def noBadWords(l: String): Unit = {
        assert(!l.toLowerCase.contains("error"), l)
        assert(!l.toLowerCase.contains("exception"), l)
    }
    private def uc(mode: String, enabled: Boolean = true) = ai.datris.model.UnityCatalogSync(enabled = enabled, catalogMode = mode)

    test("a partitionBy edit with deleteBeforeWrite yields no line where the run deletes and recreates the location") {
        for (format <- Seq("iceberg", "parquet", "orc", null); (from, to) <- edits) {
            val stored = os(format, from)
            val candidate = edited(withList(stored, to), _.copy(deleteBeforeWrite = true))
            assert(note(stored, candidate).isEmpty, s"$format $from -> $to: the prefix is cleared before the next write")
            // Unity Catalog register mode (the default) and a disabled block: the path table is deleted and recreated.
            for (block <- Seq(uc(null), uc("register"), uc("rest", enabled = false))) {
                val s2 = stored.copy(unityCatalog = block)
                assert(note(s2, candidate.copy(unityCatalog = block)).isEmpty, s"$format $from -> $to with $block")
            }
        }
        // Parquet with a rest block: the prefix is still cleared.
        val parquetStored = os("parquet", Seq("region")).copy(unityCatalog = uc("rest"))
        assert(note(parquetStored, edited(withList(parquetStored, Seq("year")), _.copy(deleteBeforeWrite = true))).isEmpty, "parquet: cleared")
    }

    test("on iceberg committed through Unity Catalog (rest) deleteBeforeWrite does not rebuild, and the line does not offer it") {
        for ((from, to) <- edits.filter(_._1.nonEmpty) ++ Seq(Nil -> Seq("year"))) {
            val stored = os("iceberg", from).copy(unityCatalog = uc("rest"))
            val candidate = edited(withList(stored, to), _.copy(deleteBeforeWrite = true))
            for ((label, c) <- Seq("rest on both sides" -> candidate, "rest on the stored side only" -> candidate.copy(unityCatalog = null))) {
                val line = note(stored, c)
                assert(line.isDefined, s"$from -> $to, $label")
                val l = line.get
                assert(l == IcebergLead + CatalogTail, l)
                assert(!l.contains("(deleteBeforeWrite, or delete the data"), l)
                noBadWords(l)
            }
        }
        // Without deleteBeforeWrite the usual iceberg line is kept.
        val stored = os("iceberg", Seq("region")).copy(unityCatalog = uc("rest"))
        assert(note(stored, withList(stored, Seq("year"))).contains(IcebergLead + RebuildTail))
    }

    test("on parquet and orc writeMode overwrite replaces every file at the prefix, so no line") {
        for (format <- Seq("parquet", "orc", null); (from, to) <- edits; m <- Seq("overwrite", " OVERWRITE ")) {
            val stored = os(format, from)
            assert(note(stored, edited(withList(stored, to), _.copy(writeMode = m))).isEmpty, s"$format $from -> $to, writeMode '$m'")
        }
        // An iceberg overwrite keeps the table and its spec: the line stays.
        val ice = os("iceberg", Seq("region"))
        assert(note(ice, edited(withList(ice, Seq("year")), _.copy(writeMode = "overwrite"))).contains(IcebergLead + RebuildTail))
    }

    test("on parquet and orc writeMode ignore and errorifexists say the new layout appears only once the prefix is empty") {
        for (format <- Seq("parquet", "orc", null); m <- Seq("ignore", "errorifexists", "Ignore")) {
            def line(from: Seq[String], to: Seq[String]) = {
                val stored = os(format, from)
                note(stored, edited(withList(stored, to), _.copy(writeMode = m)))
            }
            val lines = Seq(line(Seq("region"), Seq("year")), line(Seq("region"), Nil), line(Nil, Seq("year")))
            lines.foreach(l => assert(l.contains(FilesLead + EmptyPrefixTail), s"$format $m: $l"))
            lines.flatten.foreach { l =>
                assert(!l.contains("New files"), l)
                noBadWords(l)
            }
        }
    }
}
