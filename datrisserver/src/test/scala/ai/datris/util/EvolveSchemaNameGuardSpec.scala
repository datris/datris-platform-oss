package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Files, Path}
import scala.collection.JavaConverters._
import scala.collection.mutable.ListBuffer

/** Story: Column names from ingested data: checked once at ingest, quoted at
  * every destination, never able to change what a load does
  * (plans/stories/ingest-column-name-escaping.md), Decisions 2 and 3.
  *
  * `DataUtil.evolveSchema` calls `IngestColumnNames.problem` on the new
  * columns first, before the "Schema evolved" log line, before any status
  * line and before `persist`, and throws a `DatrisException` with its text.
  * The `persist` parameter (default `PipelineConfigIO.write`) is the seam:
  * {{{
  * def evolveSchema(sourceColumns: List[String], storedConfig: PipelineConfig, statusUtil: StatusUtil,
  *                  persist: PipelineConfig => Unit = PipelineConfigIO.write)
  *     : (PipelineConfig, List[String], List[String], List[String])
  * }}}
  * Header cells already in the stored schema are never examined. */
class EvolveSchemaNameGuardSpec extends AnyFunSuite with BeforeAndAfterAll {

    private val root: Path = Files.createTempDirectory("evolve-schema-name-guard-spec")

    private def testEnv: DatrisEnvironment = DatrisEnvironment(
        initialized = true,
        environment = "test",
        fileNotifierQueue = null,
        ttlFileNotifierQueueMessages = 0,
        pipelineTopic = null,
        pipelineTableName = null,
        archivedMetadataTableName = null,
        pipelineStatusTableName = null,
        fileNotifierMessageTableName = null,
        dataPullTableName = null,
        useApiKeys = false,
        apiKeysSecretName = null,
        postgresSecretName = null,
        mongoDbSecretName = null,
        kafkaProducerSecretName = null,
        kafkaConsumerConfig = null,
        mongoDbConfig = null,
        minIOConfig = null,
        activeMQConfig = null,
        aiConfig = null,
        aiEnabled = false,
        embeddingSecretName = null,
        qdrantSecretName = null,
        weaviateSecretName = null,
        milvusSecretName = null,
        chromaSecretName = null,
        pgvectorSecretName = null,
        multiTenant = false,
        tempDir = root.toString
    )

    override def beforeAll(): Unit = TenantContext.set(testEnv)
    override def afterAll(): Unit = TenantContext.clear()

    private class LevelStatusUtil extends StatusUtil {
        val events: ListBuffer[(String, String)] = ListBuffer[(String, String)]()
        override def info(state: String, description: String): Unit = events += (("info", description))
        override def warn(state: String, description: String): Unit = events += (("warn", description))
        override def error(state: String, description: String): Unit = events += (("error", description))
    }

    private def fields(names: String*): java.util.List[SchemaField] =
        new java.util.ArrayList[SchemaField](names.map(n => SchemaField(n, "string")).asJava)

    private def postgresConfig(names: String*): PipelineConfig =
        PipelineConfig(
            name = "col_pg",
            source = Source(schemaProperties = SchemaProperties("db", fields(names: _*)), fileAttributes = FileAttributes(csvAttributes = CsvAttributes())),
            destination = Destination(
                schemaProperties = SchemaProperties("db", fields(names: _*)),
                database = Database(dbName = "datris", schema = "public", table = "col_pg", usePostgres = true)
            )
        )

    test("a refused new column throws before persist is called and before any status line") {
        val refused = Seq("bad\tname", "nul\u0000name", "x" * 64, " amount", "dup")
        refused.foreach { cell =>
            val header = if (cell == "dup") List("id", "amount", "dup", "DUP") else List("id", "amount", cell)
            val su = new LevelStatusUtil
            val persisted = ListBuffer[PipelineConfig]()
            val cfg = postgresConfig("id", "amount")
            val e = intercept[DatrisException](DataUtil.evolveSchema(header, cfg, su, c => persisted += c))
            assert(e.getMessage != null && e.getMessage.nonEmpty)
            assert(persisted.isEmpty, "persist must not be called for " + header + ": " + persisted)
            assert(su.events.isEmpty, "no status line before the refusal for " + header + ": " + su.events)
            // the stored config object is untouched
            assert(cfg.source.schemaProperties.fields.asScala.map(_.name).toList == List("id", "amount"))
            assert(cfg.source.schemaProperties.schemaVersion == 1)
        }
    }

    test("a header made only of stored names, one of them 80 bytes long, evolves nothing and does not throw") {
        val long = "l" * 80
        val su = new LevelStatusUtil
        val persisted = ListBuffer[PipelineConfig]()
        val cfg = postgresConfig("id", long, "amount")
        val (evolved, schemaColumns, _, _) = DataUtil.evolveSchema(List("id", long, "amount"), cfg, su, c => persisted += c)
        assert(schemaColumns == List("id", long, "amount"))
        assert(evolved.source.schemaProperties.fields.asScala.map(_.name).toList == List("id", long, "amount"))
        assert(evolved.source.schemaProperties.schemaVersion == cfg.source.schemaProperties.schemaVersion)
        assert(persisted.isEmpty, "nothing evolved, nothing written")
        // and a NEW plain column beside the stored 80-byte one still evolves
        val (evolved2, _, _, _) = DataUtil.evolveSchema(List("id", long, "amount", "note"), cfg, new LevelStatusUtil, c => persisted += c)
        assert(evolved2.source.schemaProperties.fields.asScala.map(_.name).toList == List("id", long, "amount", "note"))
        assert(persisted.size == 1)
    }

    test("a new column with a space and a double quote is added as a string field and persisted once") {
        val odd = "unit \"price\""
        val su = new LevelStatusUtil
        val persisted = ListBuffer[PipelineConfig]()
        val cfg = postgresConfig("id", "amount")
        val (evolved, schemaColumns, _, _) = DataUtil.evolveSchema(List("id", "amount", odd), cfg, su, c => persisted += c)
        assert(schemaColumns == List("id", "amount", odd))
        assert(evolved.source.schemaProperties.fields.asScala.toList.last == SchemaField(odd, "string"))
        assert(evolved.destination.schemaProperties.fields.asScala.toList.last == SchemaField(odd, "string"))
        assert(persisted.size == 1, "one write, got " + persisted.size)
        assert(persisted.head.source.schemaProperties.fields.asScala.exists(_.name == odd))
    }

    test("the error names the pipeline's offending header cell") {
        val cfg = postgresConfig("id", "amount")
        val tab = intercept[DatrisException](DataUtil.evolveSchema(List("id", "amount", "bad\tname"), cfg, new LevelStatusUtil, _ => ()))
        assert(tab.getMessage.contains("col_pg"), "names the pipeline: " + tab.getMessage)
        assert(tab.getMessage.toLowerCase.contains("bad\\u0009name"), "names the cell, escaped: " + tab.getMessage)
        assert(!tab.getMessage.contains("\t"), tab.getMessage)

        val tooLong = "x" * 64
        val len = intercept[DatrisException](DataUtil.evolveSchema(List("id", "amount", tooLong), cfg, new LevelStatusUtil, _ => ()))
        assert(len.getMessage.contains("col_pg"), len.getMessage)
        assert(len.getMessage.contains(tooLong), "names the cell: " + len.getMessage)
    }

    test("an ORC object store refuses a new backticked column before persist; a dotted one is added") {
        val fs = fields("id", "amount")
        val cfg = PipelineConfig(
            name = "col_orc",
            source = Source(schemaProperties = SchemaProperties("db", fs), fileAttributes = FileAttributes(csvAttributes = CsvAttributes())),
            destination =
                Destination(schemaProperties = SchemaProperties("db", fields("id", "amount")), objectStore = ObjectStore(prefixKey = "col", fileFormat = "orc"))
        )
        val su = new LevelStatusUtil
        val persisted = ListBuffer[PipelineConfig]()
        val e = intercept[DatrisException](DataUtil.evolveSchema(List("id", "amount", "x`y"), cfg, su, c => persisted += c))
        assert(e.getMessage.contains("col_orc") && e.getMessage.contains("x`y"), e.getMessage)
        assert(persisted.isEmpty && su.events.isEmpty)

        val (evolved, _, _, _) = DataUtil.evolveSchema(List("id", "amount", "a.b"), cfg, new LevelStatusUtil, c => persisted += c)
        assert(evolved.source.schemaProperties.fields.asScala.map(_.name).toList == List("id", "amount", "a.b"))
        assert(persisted.size == 1)
    }

    // ---- plans/stories/object-store-load-missing-columns.md, Decisions 2, 3, 5 ----
    //  A file that lacks an ordinary schema column loads (the column is null).
    //  A file that lacks an Iceberg merge key (`destination.objectStore.keyFields`)
    //  or a `partitionBy` column fails here, before staging, naming the column.

    private def objectStoreConfig(objectStore: ObjectStore, names: String*): PipelineConfig =
        PipelineConfig(
            name = "os_cols",
            source = Source(schemaProperties = SchemaProperties("db", fields(names: _*)), fileAttributes = FileAttributes(csvAttributes = CsvAttributes())),
            destination = Destination(schemaProperties = SchemaProperties("db", fields(names: _*)), objectStore = objectStore)
        )

    private def keyList(ks: String*): java.util.List[String] = new java.util.ArrayList[String](ks.asJava)

    private def mergeOn(keys: String*): ObjectStore =
        ObjectStore(prefixKey = "os_cols", fileFormat = "iceberg", writeMode = "merge", keyFields = keyList(keys: _*))

    private val nullLine = "CSV is missing columns (will be NULL in destination): "

    test("a missing object-store merge key fails with the missing required key message and persists nothing") {
        // stored lower-case as the validator persists them, and a caller-cased one
        for (keys <- Seq(Seq("id"), Seq("ID"))) {
            val su = new LevelStatusUtil
            val persisted = ListBuffer[PipelineConfig]()
            val cfg = objectStoreConfig(mergeOn(keys: _*), "id", "name", "city")
            val e = intercept[DatrisException](DataUtil.evolveSchema(List("name", "city"), cfg, su, c => persisted += c))
            assert(e.getMessage.contains("CSV is missing required key field(s): id"), keys + ": " + e.getMessage)
            assert(persisted.isEmpty, keys + ": " + persisted)
            assert(!su.events.exists(_._2.contains("will be NULL")), keys + ": no will-be-NULL line for a refused file: " + su.events)
            assert(cfg.source.schemaProperties.fields.asScala.map(_.name).toList == List("id", "name", "city"))
        }
    }

    test("a missing partition column fails naming it and persists nothing") {
        for (fmt <- Seq("parquet", "orc", "iceberg")) {
            val su = new LevelStatusUtil
            val persisted = ListBuffer[PipelineConfig]()
            val cfg = objectStoreConfig(ObjectStore(prefixKey = "os_cols", fileFormat = fmt, partitionBy = keyList("City")), "id", "name", "city")
            val e = intercept[DatrisException](DataUtil.evolveSchema(List("id", "name"), cfg, su, c => persisted += c))
            assert(e.getMessage.toLowerCase.contains("partition column"), fmt + ": names the kind: " + e.getMessage)
            assert(e.getMessage.toLowerCase.contains("city"), fmt + ": names the column: " + e.getMessage)
            assert(persisted.isEmpty, fmt + ": " + persisted)
            assert(!su.events.exists(_._2.contains("will be NULL")), fmt + ": " + su.events)
        }
    }

    test("a missing ordinary column on an object-store pipeline is returned in missingColumns with the will-be-NULL line") {
        // merge key and partition column both present; only `note` is missing
        val stores = Seq(
            ObjectStore(prefixKey = "os_cols", fileFormat = "parquet"),
            ObjectStore(prefixKey = "os_cols", fileFormat = "orc", partitionBy = keyList("city")),
            ObjectStore(prefixKey = "os_cols", fileFormat = "iceberg", writeMode = "merge", keyFields = keyList("id"), partitionBy = keyList("city"))
        )
        stores.foreach { os =>
            val su = new LevelStatusUtil
            val persisted = ListBuffer[PipelineConfig]()
            val cfg = objectStoreConfig(os, "id", "name", "city", "note")
            val (evolved, schemaColumns, presentColumns, missingColumns) =
                DataUtil.evolveSchema(List("ID", "city", "name"), cfg, su, c => persisted += c)
            assert(schemaColumns == List("id", "name", "city", "note"), os.toString)
            assert(presentColumns == List("id", "name", "city"), os.toString)
            assert(missingColumns == List("note"), os.toString)
            assert(su.events.toList == List(("info", nullLine + "note")), os + ": " + su.events)
            assert(persisted.isEmpty && (evolved eq cfg), os.toString)
        }
    }

    test("pin: an object-store file with every column, key and partition column evolves nothing and reports nothing") {
        val cfg = objectStoreConfig(
            ObjectStore(prefixKey = "os_cols", fileFormat = "iceberg", writeMode = "merge", keyFields = keyList("id"), partitionBy = keyList("city")),
            "id",
            "name",
            "city"
        )
        val su = new LevelStatusUtil
        val persisted = ListBuffer[PipelineConfig]()
        val (_, schemaColumns, presentColumns, missingColumns) = DataUtil.evolveSchema(List("id", "name", "city"), cfg, su, c => persisted += c)
        assert(schemaColumns == List("id", "name", "city") && presentColumns == schemaColumns && missingColumns.isEmpty)
        assert(su.events.isEmpty && persisted.isEmpty)
    }

    test("a database pipeline's missing-key and missing-column behaviour is unchanged") {
        def pg(keys: String*): PipelineConfig = {
            val base = postgresConfig("id", "name", "city")
            base.copy(destination = base.destination.copy(database = base.destination.database.copy(keyFields = keyList(keys: _*))))
        }
        val e = intercept[DatrisException](DataUtil.evolveSchema(List("name", "city"), pg("id"), new LevelStatusUtil, _ => ()))
        assert(
            e.getMessage == "CSV is missing required key field(s): id. CSV columns: name, city. Expected columns: id, name, city",
            e.getMessage
        )
        val su = new LevelStatusUtil
        val (_, _, present, missing) = DataUtil.evolveSchema(List("id", "name"), pg("id"), su, _ => ())
        assert(present == List("id", "name") && missing == List("city"))
        assert(su.events.toList == List(("info", nullLine + "city")), su.events.toString)
        // no keys at all: a missing column is only reported
        val (_, _, _, missing2) = DataUtil.evolveSchema(List("name"), postgresConfig("id", "name"), new LevelStatusUtil, _ => ())
        assert(missing2 == List("id"))
    }

    test("object-store keyFields refuse a file only on an Iceberg merge; stray keys elsewhere load the column as null") {
        val stores = Seq(
            ObjectStore(prefixKey = "os_cols", fileFormat = "iceberg", writeMode = "append", keyFields = keyList("id")),
            ObjectStore(prefixKey = "os_cols", fileFormat = "iceberg", keyFields = keyList("id")),
            ObjectStore(prefixKey = "os_cols", fileFormat = "parquet", writeMode = "merge", keyFields = keyList("id")),
            ObjectStore(prefixKey = "os_cols", fileFormat = "orc", keyFields = keyList("id")),
            ObjectStore(prefixKey = "os_cols", keyFields = keyList("id"))
        )
        stores.foreach { os =>
            val su = new LevelStatusUtil
            val persisted = ListBuffer[PipelineConfig]()
            val (_, _, present, missing) = DataUtil.evolveSchema(List("name", "city"), objectStoreConfig(os, "id", "name", "city"), su, c => persisted += c)
            assert(present == List("name", "city") && missing == List("id"), os.toString)
            assert(su.events.toList == List(("info", nullLine + "id")), os + ": " + su.events)
            assert(persisted.isEmpty, os.toString)
        }
        // a new column in the same refused file is not persisted either
        val persisted = ListBuffer[PipelineConfig]()
        val e = intercept[DatrisException](
            DataUtil.evolveSchema(
                List("name", "city", "extra"),
                objectStoreConfig(mergeOn("id"), "id", "name", "city"),
                new LevelStatusUtil,
                c => persisted += c
            )
        )
        assert(
            e.getMessage == "CSV is missing required key field(s): id. CSV columns: name, city, extra. Expected columns: id, name, city, extra",
            e.getMessage
        )
        assert(persisted.isEmpty, persisted.toString)
    }

    test("writeMode ignore without deleteBeforeWrite: a missing partition column is left to the loader, which writes nothing when the target exists") {
        for (fmt <- Seq("parquet", "orc", "iceberg"); mode <- Seq("ignore", " IGNORE ")) {
            val su = new LevelStatusUtil
            val persisted = ListBuffer[PipelineConfig]()
            val os = ObjectStore(prefixKey = "os_cols", fileFormat = fmt, writeMode = mode, partitionBy = keyList("city"))
            val (_, _, present, missing) = DataUtil.evolveSchema(List("id", "name"), objectStoreConfig(os, "id", "name", "city"), su, c => persisted += c)
            assert(present == List("id", "name") && missing == List("city"), fmt + "/" + mode)
            assert(su.events.toList == List(("info", nullLine + "city")), fmt + "/" + mode + ": " + su.events)
            assert(persisted.isEmpty)
        }
        // with deleteBeforeWrite the target is emptied first: still refused here
        for (fmt <- Seq("parquet", "orc", "iceberg")) {
            val os = ObjectStore(prefixKey = "os_cols", fileFormat = fmt, writeMode = "ignore", partitionBy = keyList("city"), deleteBeforeWrite = true)
            val e =
                intercept[DatrisException](DataUtil.evolveSchema(List("id", "name"), objectStoreConfig(os, "id", "name", "city"), new LevelStatusUtil, _ => ()))
            assert(e.getMessage.contains("partition column(s): city"), fmt + ": " + e.getMessage)
        }
        // other modes are unchanged
        for (mode <- Seq("append", "overwrite", "errorifexists", null)) {
            val os = ObjectStore(prefixKey = "os_cols", fileFormat = "parquet", writeMode = mode, partitionBy = keyList("city"))
            intercept[DatrisException](DataUtil.evolveSchema(List("id", "name"), objectStoreConfig(os, "id", "name", "city"), new LevelStatusUtil, _ => ()))
        }
    }

    // ---- plans/stories/run-time-schema-writes-serialised.md, Decision 3 ----
    //  evolveSchema's default persist no longer writes the run's whole copy: it
    //  applies the run's change to the config stored now, through
    //  PipelineConfigIO.updateStored. The seam, with the real store as default:
    //  {{{
    //  private[datris] def persistEvolved(
    //      evolved: PipelineConfig,
    //      read: String => PipelineConfig = n => PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, n),
    //      write: PipelineConfig => Unit = c => PipelineConfigIO.write(c)
    //  ): Unit
    //  }}}
    //  evolveSchema's `persist` default becomes `c => DataUtil.persistEvolved(c)`
    //  and StreamNotifier.schemaPersist(true) returns the same.

    private def names(fs: java.util.List[SchemaField]): List[String] = fs.asScala.map(_.name).toList

    private class Store(initial: PipelineConfig) {
        var doc: PipelineConfig = initial
        val writes: ListBuffer[PipelineConfig] = ListBuffer[PipelineConfig]()
        val read: String => PipelineConfig = n => if (doc != null && doc.name == n) doc else null
        val write: PipelineConfig => Unit = c => { writes += c; doc = c }
    }

    test("a run that adds a column keeps a destination field another writer stored after the run began") {
        // The run started from [id, amount]; meanwhile a transformation run
        // stored temp_f in the destination schema.
        val runCopy = postgresConfig("id", "amount")
        val store = new Store(TransformedColumns.withDestFields(postgresConfig("id", "amount"), List(SchemaField("temp_f", "string"))))
        val (evolved, schemaColumns, _, _) =
            DataUtil.evolveSchema(List("id", "amount", "note"), runCopy, new LevelStatusUtil, c => DataUtil.persistEvolved(c, store.read, store.write))

        assert(store.writes.size == 1, store.writes.toString)
        assert(names(store.doc.destination.schemaProperties.fields) == List("id", "amount", "temp_f", "note"), "the other writer's column is kept")
        assert(names(store.doc.source.schemaProperties.fields) == List("id", "amount", "note"))
        assert(store.doc.destination.schemaProperties.fields.asScala.last == SchemaField("note", "string"))

        // the run's own config is built from its copy, as before
        assert(schemaColumns == List("id", "amount", "note"))
        assert(names(evolved.destination.schemaProperties.fields) == List("id", "amount", "note"))
        assert(evolved.source.schemaProperties.schemaVersion == 2)
    }

    test("the stored schema version rises by one from the stored value, not from the run's copy") {
        def versioned(v: Int, cols: String*): PipelineConfig = {
            val c = postgresConfig(cols: _*)
            c.copy(
                source = c.source.copy(schemaProperties = c.source.schemaProperties.copy(schemaVersion = v)),
                destination = c.destination.copy(schemaProperties = c.destination.schemaProperties.copy(schemaVersion = v))
            )
        }
        // The run's copy is at version 3; another run since stored `region` at version 5.
        val runCopy = versioned(3, "id", "amount")
        val store = new Store(versioned(5, "id", "amount", "region"))
        val (evolved, _, _, _) =
            DataUtil.evolveSchema(List("id", "amount", "note"), runCopy, new LevelStatusUtil, c => DataUtil.persistEvolved(c, store.read, store.write))

        assert(store.writes.size == 1)
        assert(store.doc.source.schemaProperties.schemaVersion == 6, "stored source version: " + store.doc.source.schemaProperties.schemaVersion)
        assert(store.doc.destination.schemaProperties.schemaVersion == 6, "stored destination version: " + store.doc.destination.schemaProperties.schemaVersion)
        assert(names(store.doc.source.schemaProperties.fields) == List("id", "amount", "region", "note"))
        assert(names(store.doc.destination.schemaProperties.fields) == List("id", "amount", "region", "note"))

        // the run's returned config still steps from its own copy
        assert(evolved.source.schemaProperties.schemaVersion == 4)
        assert(names(evolved.source.schemaProperties.fields) == List("id", "amount", "note"))
    }

    // ---- review follow-ups: persistEvolved / mergeEvolved ----

    private def json(c: PipelineConfig): String = new com.google.gson.Gson().toJson(c)

    test("a single run with nobody else writing stores what v1.63.0 stored when the destination schema lists no fields") {
        def noDestFields(): PipelineConfig = {
            val c = postgresConfig("id")
            c.copy(destination = c.destination.copy(schemaProperties = SchemaProperties("db", null)))
        }
        val store = new Store(noDestFields())
        val (evolved, _, _, _) =
            DataUtil.evolveSchema(List("id", "note"), noDestFields(), new LevelStatusUtil, c => DataUtil.persistEvolved(c, store.read, store.write))

        assert(store.writes.size == 1, store.writes.toString)
        // v1.63.0 wrote the evolved config itself
        assert(names(store.doc.destination.schemaProperties.fields) == List("note"))
        assert(store.doc.destination.schemaProperties.schemaVersion == 2)
        assert(names(store.doc.source.schemaProperties.fields) == List("id", "note"))
        assert(store.doc.source.schemaProperties.schemaVersion == 2)
        assert(json(store.doc) == json(evolved), "stored and the run's config agree")
    }

    test("a single run that adds a column, nobody else writing, stores exactly the run's evolved config") {
        val store = new Store(postgresConfig("id", "amount"))
        val (evolved, _, _, _) =
            DataUtil.evolveSchema(
                List("id", "amount", "note"),
                postgresConfig("id", "amount"),
                new LevelStatusUtil,
                c => DataUtil.persistEvolved(c, store.read, store.write)
            )
        assert(store.writes.size == 1)
        assert(json(store.doc) == json(evolved))
    }

    test("a duplicate-repair-only run stores the deduplicated destination with versions unchanged, in one write") {
        def dup(): PipelineConfig = {
            val c = postgresConfig("id", "amount")
            c.copy(destination = c.destination.copy(schemaProperties = SchemaProperties("db", fields("id", "amount", "AMOUNT "))))
        }
        val store = new Store(dup())
        val (evolved, _, _, _) =
            DataUtil.evolveSchema(List("id", "amount"), dup(), new LevelStatusUtil, c => DataUtil.persistEvolved(c, store.read, store.write))

        assert(store.writes.size == 1, store.writes.toString)
        assert(names(store.doc.destination.schemaProperties.fields) == List("id", "amount"))
        assert(names(store.doc.source.schemaProperties.fields) == List("id", "amount"))
        assert(store.doc.source.schemaProperties.schemaVersion == 1)
        assert(store.doc.destination.schemaProperties.schemaVersion == 1)
        assert(json(store.doc) == json(evolved))
    }

    test("a preset-protected new column reaches the stored source with its protect") {
        def preset(): PipelineConfig = {
            val c = postgresConfig("mrn", "visit_count")
            c.copy(protection = ProtectionConfig(preset = "hipaa-safe-harbor"))
        }
        val store = new Store(preset())
        val (evolved, _, _, _) =
            DataUtil.evolveSchema(
                List("mrn", "visit_count", "patient_phone"),
                preset(),
                new LevelStatusUtil,
                c => DataUtil.persistEvolved(c, store.read, store.write)
            )

        assert(store.writes.size == 1)
        val stored = store.doc.source.schemaProperties.fields.asScala.find(_.name == "patient_phone")
        assert(stored.exists(f => f.protect != null && f.protect.method == "redact"), "stored: " + stored)
        assert(stored == evolved.source.schemaProperties.fields.asScala.find(_.name == "patient_phone"))
        assert(store.doc.protection != null && store.doc.protection.preset == "hipaa-safe-harbor")
    }

    test("a second run adding a column the stored config already has writes nothing and does not step the version") {
        val store = new Store(postgresConfig("id", "amount"))
        val runCopy = postgresConfig("id", "amount")
        DataUtil.evolveSchema(List("id", "amount", "note"), runCopy, new LevelStatusUtil, c => DataUtil.persistEvolved(c, store.read, store.write))
        assert(store.writes.size == 1)
        assert(store.doc.source.schemaProperties.schemaVersion == 2)

        // the overlapping run started from the same old copy and adds the same column
        DataUtil.evolveSchema(
            List("id", "amount", "NOTE"),
            postgresConfig("id", "amount"),
            new LevelStatusUtil,
            c => DataUtil.persistEvolved(c, store.read, store.write)
        )
        assert(store.writes.size == 1, "nothing new, nothing written: " + store.writes)
        assert(store.doc.source.schemaProperties.schemaVersion == 2)
        assert(store.doc.destination.schemaProperties.schemaVersion == 2)
        assert(names(store.doc.source.schemaProperties.fields) == List("id", "amount", "note"))
    }

    // ---- plans/stories/missing-required-column-refusal-all-or-nothing.md, Decision 1 ----
    //  Both missing-column checks run before `persist` and before the
    //  "Schema evolution" status line; the database key check runs first, so
    //  v1.60.0's "key field(s)" text wins when a column is both a database key
    //  and an object-store partition column.

    private def pgKeyed(keys: String*)(names: String*): PipelineConfig = {
        val base = postgresConfig(names: _*)
        base.copy(destination = base.destination.copy(database = base.destination.database.copy(keyFields = keyList(keys: _*))))
    }

    test("a file that adds a column and lacks a database key fails with the key field message and persists nothing") {
        val su = new LevelStatusUtil
        val persisted = ListBuffer[PipelineConfig]()
        val cfg = pgKeyed("id")("id", "name", "city")
        val e = intercept[DatrisException](DataUtil.evolveSchema(List("name", "city", "extra"), cfg, su, c => persisted += c))
        assert(
            e.getMessage == "CSV is missing required key field(s): id. CSV columns: name, city, extra. Expected columns: id, name, city, extra",
            e.getMessage
        )
        assert(persisted.isEmpty, "a refused file must not store its new column: " + persisted)
        assert(!su.events.exists(_._2.startsWith("Schema evolution")), "no Schema evolution line for a refused file: " + su.events)
        assert(cfg.source.schemaProperties.fields.asScala.map(_.name).toList == List("id", "name", "city"))
        assert(cfg.source.schemaProperties.schemaVersion == 1)

        // through the default store path as well: the stored config is not written
        val store = new Store(pgKeyed("id")("id", "name", "city"))
        intercept[DatrisException](
            DataUtil.evolveSchema(
                List("name", "city", "extra"),
                pgKeyed("id")("id", "name", "city"),
                new LevelStatusUtil,
                c => DataUtil.persistEvolved(c, store.read, store.write)
            )
        )
        assert(store.writes.isEmpty, store.writes.toString)
        assert(names(store.doc.source.schemaProperties.fields) == List("id", "name", "city"))
    }

    test("a missing column that is a database key and a partition column is reported as key field(s)") {
        for (fmt <- Seq("parquet", "orc", "iceberg")) {
            val base = pgKeyed("city")("id", "name", "city")
            val cfg =
                base.copy(destination = base.destination.copy(objectStore = ObjectStore(prefixKey = "col_pg", fileFormat = fmt, partitionBy = keyList("city"))))
            val persisted = ListBuffer[PipelineConfig]()
            val e = intercept[DatrisException](DataUtil.evolveSchema(List("id", "name"), cfg, new LevelStatusUtil, c => persisted += c))
            assert(
                e.getMessage == "CSV is missing required key field(s): city. CSV columns: id, name. Expected columns: id, name, city",
                fmt + ": v1.60.0's wording for a database key: " + e.getMessage
            )
            assert(persisted.isEmpty, fmt + ": " + persisted)

            // with a new column in the same file: still the key text, still nothing stored
            val e2 = intercept[DatrisException](DataUtil.evolveSchema(List("id", "name", "extra"), cfg, new LevelStatusUtil, c => persisted += c))
            assert(
                e2.getMessage == "CSV is missing required key field(s): city. CSV columns: id, name, extra. Expected columns: id, name, city, extra",
                fmt + ": " + e2.getMessage
            )
            assert(persisted.isEmpty, fmt + ": " + persisted)
        }
    }

    test("a file that adds a column and lacks a partition column persists nothing") {
        for (fmt <- Seq("parquet", "orc", "iceberg")) {
            val su = new LevelStatusUtil
            val persisted = ListBuffer[PipelineConfig]()
            val cfg = objectStoreConfig(ObjectStore(prefixKey = "os_cols", fileFormat = fmt, partitionBy = keyList("city")), "id", "name", "city")
            val e = intercept[DatrisException](DataUtil.evolveSchema(List("id", "name", "extra"), cfg, su, c => persisted += c))
            assert(e.getMessage.contains("partition column(s): city"), fmt + ": " + e.getMessage)
            assert(persisted.isEmpty, fmt + ": " + persisted)
            assert(!su.events.exists(_._2.startsWith("Schema evolution")), fmt + ": " + su.events)
            assert(cfg.source.schemaProperties.fields.asScala.map(_.name).toList == List("id", "name", "city"))
        }
    }

    test("a missing stored config is not created by persistEvolved") {
        val store = new Store(null)
        val (evolved, _, _, _) =
            DataUtil.evolveSchema(
                List("id", "amount", "note"),
                postgresConfig("id", "amount"),
                new LevelStatusUtil,
                c => DataUtil.persistEvolved(c, store.read, store.write)
            )
        assert(store.writes.isEmpty, store.writes.toString)
        assert(store.doc == null)
        assert(names(evolved.source.schemaProperties.fields) == List("id", "amount", "note"), "the run still evolves its own copy")
    }
}
