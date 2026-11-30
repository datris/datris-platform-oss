package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{Database, DatrisException, Destination, PipelineConfig, SchemaField, SchemaProperties}
import com.google.gson.Gson
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

/** Pure guards of destination-side typing: which destinations are in scope,
  * and what an apply request may change (types only — never the column set).
  * The database-touching paths (sampling, migration) are covered by live E2E,
  * not unit tests. */
class DestSchemaApplySpec extends AnyFunSuite {

    private def config(db: Database, fields: List[SchemaField] = List(SchemaField("a", "string"), SchemaField("b", "string"))): PipelineConfig =
        PipelineConfig(
            name = "p",
            destination = Destination(
                schemaProperties = SchemaProperties(dbName = null, fields = fields.asJava),
                database = db
            )
        )

    // ---- inScopeDest ----

    test("postgres, snowflake, and databricks destinations are in scope") {
        assert(DestSchemaApply.inScopeDest(config(Database(usePostgres = true))) == Some("postgres"))
        assert(DestSchemaApply.inScopeDest(config(Database(useSnowflake = true))) == Some("snowflake"))
        assert(DestSchemaApply.inScopeDest(config(Database(useDatabricks = true))) == Some("databricks"))
    }

    // Story: SQL Server read-back and on-demand typing
    // (plans/stories/mssql-query-and-typing.md), Acceptance bullet 2.
    test("sqlserver destinations are in scope") {
        assert(DestSchemaApply.inScopeDest(config(Database(useSqlServer = true))) == Some("sqlserver"))
    }

    test("mongo, destination-less, and null configs are out of scope") {
        assert(DestSchemaApply.inScopeDest(config(Database(useMongoDB = true))) == None)
        assert(DestSchemaApply.inScopeDest(PipelineConfig(name = "p")) == None)
        assert(DestSchemaApply.inScopeDest(null) == None)
    }

    // ---- validateFields ----

    private val pg = config(Database(usePostgres = true))

    test("validateFields accepts a full rename-free retype") {
        val fields = List(SchemaField("a", "int"), SchemaField("b", "string")).asJava
        assert(DestSchemaApply.validateFields(pg, fields) == fields)
    }

    test("validateFields matches names case-insensitively") {
        val fields = List(SchemaField("A", "int"), SchemaField("B", "double")).asJava
        assert(DestSchemaApply.validateFields(pg, fields) == fields)
    }

    test("validateFields requires fields") {
        assertThrows[DatrisException](DestSchemaApply.validateFields(pg, null))
        assertThrows[DatrisException](DestSchemaApply.validateFields(pg, new java.util.ArrayList[SchemaField]()))
    }

    test("validateFields rejects a missing, extra, or renamed column") {
        assertThrows[DatrisException](DestSchemaApply.validateFields(pg, List(SchemaField("a", "int")).asJava))
        assertThrows[DatrisException](DestSchemaApply.validateFields(
            pg,
            List(SchemaField("a", "int"), SchemaField("b", "int"), SchemaField("c", "int")).asJava
        ))
        assertThrows[DatrisException](DestSchemaApply.validateFields(pg, List(SchemaField("a", "int"), SchemaField("renamed", "int")).asJava))
    }

    test("validateFields rejects unsupported types") {
        assertThrows[DatrisException](DestSchemaApply.validateFields(pg, List(SchemaField("a", "uuid"), SchemaField("b", "string")).asJava))
        assertThrows[DatrisException](DestSchemaApply.validateFields(pg, List(SchemaField("a", null), SchemaField("b", "string")).asJava))
    }

    // ------------------------------------------------------------------
    // Story: Destination types: applying types to a pipeline that also writes
    // an object store is refused with a reason
    // (plans/stories/dest-types-apply-with-object-store.md).
    //
    // One destination.schemaProperties is shared by every destination, and the
    // object-store loader builds its Spark schema from it, so retyping the
    // database table on a pipeline that also writes an object store leaves the
    // files under a second type (Iceberg then refuses every later run).
    //
    // propose/apply are driven through their own entry points with the config
    // read, the landed-row sampler, the migration and the versioned config
    // write passed in (defaults: PipelineConfigIO.read, sampleLanded, the
    // per-engine migrate, PipelineConfigIO.writeVersioned), so nothing here
    // needs a config DB or a destination.
    // ------------------------------------------------------------------

    private val gson = new Gson()

    private val SharedMessage =
        "This pipeline also writes an object store, whose files cannot be retyped in place. " +
            "Destination types can be applied only when the database table is the pipeline's one typed destination."

    /** (destination.database flag, inScopeDest kind) for the four engines. */
    private val engines = Seq(
        "usePostgres" -> "postgres",
        "useSnowflake" -> "snowflake",
        "useDatabricks" -> "databricks",
        "useSqlServer" -> "sqlserver"
    )

    /** A database destination of `engineFlag` with an all-string schema, plus
      * `others` (comma-led JSON members of `destination`), parsed the way a
      * stored config is (Gson). */
    private def withDestinations(engineFlag: String, others: String = ""): PipelineConfig =
        gson.fromJson(
            s"""{"name":"p",
               |"source":{"fileAttributes":{"csvAttributes":{}},"schemaProperties":{"fields":[{"name":"a","type":"string"},{"name":"b","type":"string"}]}},
               |"destination":{
               |  "schemaProperties":{"fields":[{"name":"a","type":"string"},{"name":"b","type":"string"}]},
               |  "database":{"dbName":"db","schema":"public","table":"t","$engineFlag":true}$others}}""".stripMargin,
            classOf[PipelineConfig]
        )

    private def objectStore(fileFormat: String): String =
        if (fileFormat == null) ""","objectStore":{"prefixKey":"p"}"""
        else s""","objectStore":{"prefixKey":"p","fileFormat":"$fileFormat"}"""

    private val objectStoreFormats = Seq("parquet", "orc", "iceberg")

    private val nonObjectStoreDestinations = Seq(
        "pgvector" -> ""","pgvector":{"tableName":"v","schemaName":"public"}""",
        "qdrant" -> ""","qdrant":{"collectionName":"c"}""",
        "weaviate" -> ""","weaviate":{"className":"C"}""",
        "milvus" -> ""","milvus":{"collectionName":"c"}""",
        "chroma" -> ""","chroma":{"collectionName":"c"}""",
        "kafka" -> ""","kafka":{"topic":"t"}""",
        "activemq" -> ""","activeMQ":{"queueName":"q"}""",
        "rest" -> ""","restEndpoint":{"endpoint":"https://example.com/hook"}"""
    )

    private val typedFields = List(SchemaField("a", "int"), SchemaField("b", "string")).asJava

    private val landedRows: Seq[Map[String, Any]] = Seq(Map("a" -> "1", "b" -> "x"), Map("a" -> "2", "b" -> "y"))

    // Acceptance bullet 1
    test("sharedSchemaProblem is None for a database-only pipeline of each of the four engines") {
        engines.foreach { case (flag, kind) =>
            val cfg = withDestinations(flag)
            assert(DestSchemaApply.inScopeDest(cfg) == Some(kind))
            assert(DestSchemaApply.sharedSchemaProblem(cfg) == None, s"$kind alone must stay eligible")
        }
    }

    // Acceptance bullet 2
    test("sharedSchemaProblem is Some for each engine beside a parquet, an orc and an iceberg object store") {
        engines.foreach { case (flag, kind) =>
            (objectStoreFormats :+ null).foreach { fmt =>
                val problem = DestSchemaApply.sharedSchemaProblem(withDestinations(flag, objectStore(fmt)))
                assert(problem == Some(SharedMessage), s"$kind beside objectStore fileFormat=$fmt: $problem")
            }
        }
    }

    // Acceptance bullet 3
    test("sharedSchemaProblem is None for a database beside a vector store, kafka, activemq or rest destination") {
        engines.foreach { case (flag, kind) =>
            nonObjectStoreDestinations.foreach { case (other, json) =>
                val problem = DestSchemaApply.sharedSchemaProblem(withDestinations(flag, json))
                assert(problem == None, s"$kind beside $other: $problem")
            }
        }
    }

    // Acceptance bullet 4
    test("propose answers eligible false with reason shared-with-object-store and never samples the table") {
        engines.foreach { case (flag, kind) =>
            objectStoreFormats.foreach { fmt =>
                val cfg = withDestinations(flag, objectStore(fmt))
                var sampled = 0
                val proposal = DestSchemaApply.propose(
                    "p",
                    read = (_: String) => cfg,
                    sample = (_: PipelineConfig, _: String) => { sampled += 1; Some(landedRows) }
                )
                val where = s"$kind + $fmt"
                assert(!proposal.eligible, where)
                assert(proposal.reason == "shared-with-object-store", where)
                assert(proposal.message == SharedMessage, where)
                assert(proposal.fields == null, where)
                assert(sampled == 0, s"$where: the landed table must not be sampled")
            }
        }
    }

    // Acceptance bullet 5
    test("apply throws before any connection is opened and writes no config version") {
        engines.foreach { case (flag, kind) =>
            objectStoreFormats.foreach { fmt =>
                val cfg = withDestinations(flag, objectStore(fmt))
                var migrations = 0
                var writes = 0
                val e = intercept[DatrisException] {
                    DestSchemaApply.apply(
                        "p",
                        typedFields,
                        "tester",
                        read = (_: String) => cfg,
                        migrate = (_: PipelineConfig, _: String, _: java.util.List[SchemaField]) => { migrations += 1; true },
                        persist = (c: PipelineConfig, _: String, _: String) => { writes += 1; c.copy(version = c.version + 1) }
                    )
                }
                val where = s"$kind + $fmt"
                assert(e.getMessage.contains(SharedMessage), s"$where: ${e.getMessage}")
                assert(migrations == 0, s"$where: no destination connection or migration")
                assert(writes == 0, s"$where: no config version written")
            }
        }
    }

    // Acceptance bullet 6 (backward compat): a database-only pipeline still
    // samples, still migrates and still writes a version.
    test("propose on a database-only all-string pipeline still samples and is eligible") {
        engines.foreach { case (flag, kind) =>
            val cfg = withDestinations(flag)
            var sampledKind: String = null
            val proposal = DestSchemaApply.propose(
                "p",
                read = (_: String) => cfg,
                sample = (_: PipelineConfig, k: String) => { sampledKind = k; Some(landedRows) }
            )
            assert(proposal.eligible, kind)
            assert(proposal.reason == null, kind)
            assert(sampledKind == kind, kind)
            assert(proposal.fields.asScala.map(_.name) == Seq("a", "b"), kind)
            assert(proposal.sampleRowCount == landedRows.size, kind)
        }
    }

    test("apply on a database-only pipeline still migrates the table, then writes a version") {
        engines.foreach { case (flag, kind) =>
            val cfg = withDestinations(flag)
            val order = scala.collection.mutable.ArrayBuffer[String]()
            var written: PipelineConfig = null
            val applied = DestSchemaApply.apply(
                "p",
                typedFields,
                "tester",
                read = (_: String) => cfg,
                migrate = (_: PipelineConfig, k: String, _: java.util.List[SchemaField]) => { order += ("migrate:" + k); true },
                persist = (c: PipelineConfig, _: String, actor: String) => {
                    order += ("persist:" + actor)
                    written = c
                    c.copy(version = 7)
                }
            )
            assert(order == Seq("migrate:" + kind, "persist:tester"), s"$kind: $order")
            assert(applied.migrated, kind)
            assert(applied.version == 7, kind)
            assert(written.destination.schemaProperties.fields.asScala.map(f => f.name -> f.`type`) == Seq("a" -> "int", "b" -> "string"), kind)
        }
    }
}
