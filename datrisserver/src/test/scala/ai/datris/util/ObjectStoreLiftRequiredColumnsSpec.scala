package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._
import scala.collection.mutable.ListBuffer

/** The column-order lift (plans/stories/object-store-column-order-refusal-text.md)
  * and the missing-required-column rule: a file the lift lets through leaves
  * every destination column it does not carry null-filled, so such a column
  * that is an Iceberg merge key or a partition column refuses the file at
  * ingest, before anything is stored or reported, exactly as a source column
  * the file lacks does (`DataUtil.objectStoreMissingRequired`, same
  * exemptions). These files were refused on v1.63.0 by the order check. */
class ObjectStoreLiftRequiredColumnsSpec extends AnyFunSuite {

    private class Status extends StatusUtil {
        val lines: ListBuffer[String] = ListBuffer[String]()
        override def overrideProcessName(processName: String): Unit = ()
        override def info(state: String, description: String): Unit = lines += description
        override def warn(state: String, description: String): Unit = lines += description
        override def error(state: String, description: String): Unit = lines += description
    }

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](java.util.Arrays.asList(xs: _*))
    private def fields(ns: String*): java.util.List[SchemaField] = new java.util.ArrayList[SchemaField](ns.map(SchemaField(_, "string")).asJava)

    /** Source `[id]`, destination `[id, admit_date, region]`. */
    private def config(os: ObjectStore, database: Database = null): PipelineConfig =
        PipelineConfig(
            name = "lift_required",
            source = Source(schemaProperties = SchemaProperties("db", fields("id")), fileAttributes = FileAttributes(csvAttributes = CsvAttributes())),
            destination = Destination(schemaProperties = SchemaProperties("db", fields("id", "admit_date", "region")), objectStore = os, database = database)
        )

    private val file = List("id", "admit_date")

    private def refusedBeforeStore(label: String, cfg: PipelineConfig, kind: String): Unit = {
        val persisted = ListBuffer[PipelineConfig]()
        val su = new Status
        val e = intercept[DatrisException](DataUtil.evolveSchema(file, cfg, su, c => persisted += c))
        assert(e.getMessage.startsWith("CSV is missing required " + kind + ": region."), label + ": " + e.getMessage)
        assert(persisted.isEmpty, label + ": stored " + persisted)
        assert(!su.lines.exists(_.contains("Schema evolution")), label + ": " + su.lines)
        assert(!su.lines.exists(_.contains("values are matched by name")), label + ": " + su.lines)
    }

    test("parquet and orc partitionBy on a destination-only column: refused at ingest, nothing stored") {
        Seq("parquet", "orc").foreach { fmt =>
            refusedBeforeStore(fmt, config(ObjectStore(prefixKey = "p", fileFormat = fmt, partitionBy = jl("region"))), "partition column(s)")
        }
    }

    test("Iceberg merge key on a destination-only column: refused at ingest, nothing stored") {
        refusedBeforeStore(
            "iceberg merge",
            config(ObjectStore(prefixKey = "p", fileFormat = "iceberg", writeMode = "merge", keyFields = jl("region"))),
            "key field(s)"
        )
    }

    test("Iceberg partitionBy on a destination-only column, no deleteBeforeWrite, beside a Postgres destination: refused at ingest, nothing stored") {
        refusedBeforeStore(
            "iceberg partitionBy",
            config(
                ObjectStore(prefixKey = "p", fileFormat = "iceberg", partitionBy = jl("region")),
                Database(dbName = "db", schema = "public", table = "lift_required", usePostgres = true)
            ),
            "partition column(s)"
        )
    }

    test("pin: a destination-only column that is not a key or partition column still loads (null-filled)") {
        val persisted = ListBuffer[PipelineConfig]()
        val su = new Status
        val cfg = config(ObjectStore(prefixKey = "p", fileFormat = "parquet", partitionBy = jl("id")))
        val (evolved, schemaColumns, _, _) = DataUtil.evolveSchema(file, cfg, su, c => persisted += c)
        assert(schemaColumns == List("id", "admit_date"))
        assert(evolved.destination.schemaProperties.fields.asScala.map(_.name).toList == List("id", "admit_date", "region"))
        assert(persisted.size == 1)
    }

    test("pin: writeMode ignore without deleteBeforeWrite keeps its exemption (checked under the write lock instead)") {
        val persisted = ListBuffer[PipelineConfig]()
        val cfg = config(ObjectStore(prefixKey = "p", fileFormat = "parquet", writeMode = "ignore", partitionBy = jl("region")))
        DataUtil.evolveSchema(file, cfg, new Status, c => persisted += c)
        assert(persisted.size == 1)
    }

    test("pin: a file v1.63.0 loaded is not newly refused (declared column in the destination's order, destination lists the same columns)") {
        val cfg = config(ObjectStore(prefixKey = "p", fileFormat = "parquet", partitionBy = jl("region")))
        DataUtil.evolveSchema(List("id", "admit_date", "region"), cfg, new Status, _ => ())
    }
}
