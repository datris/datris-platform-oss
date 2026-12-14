package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{InMemoryUserDb, PipelineConfigIO}
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Files, Path}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._
import scala.util.Success

/** Live smoke finding 4 (lead ruling): a pipeline saved or deleted through
  * this server is seen by the next caller-SQL record. The config write layer
  * (`PipelineConfigIO.write` / `delete`) drops the ledger's held pipeline
  * list; the 60 s TTL and the 5 s not-datris refresh stay for changes made
  * elsewhere. No sleeps and no clock: the held list would be reused (the
  * read counter proves it) were it not dropped. */
class AccessLedgerConfigWriteSpec extends AnyFunSuite with GlobalStateFixture {
    import LedgerFixtures._

    /** The `{env}-pipeline` table: rows keyed on `name`, value the config JSON. */
    private final class PipelineTable extends InMemoryUserDb {
        val listReads = new AtomicInteger(0)
        override def putItemJSON(
            tableName: String,
            keyName: String,
            key: String,
            valueName: String,
            value: String,
            sortKeyName: String,
            sortKeyValue: Number,
            extraFields: java.util.Map[String, AnyRef]
        ): Unit = { rows.put(key, value); () }
        override def getItemsKeysByKeyName(tableName: String, keyName: String): List[String] = {
            listReads.incrementAndGet()
            super.getItemsKeysByKeyName(tableName, keyName)
        }
    }

    private val Table = "test-pipeline"

    private def pg(name: String, table: String, schema: String = "public"): PipelineConfig =
        PipelineConfig(
            name = name,
            source = Source(),
            catalog = "Sales",
            destination = Destination(database = Database(dbName = "datris", schema = schema, table = table, usePostgres = true))
        )

    /** What the resolver thread runs for `/query/postgres` caller SQL. */
    private def record(sql: String): ResolvedAccess =
        AccessLedgerCall.forCallerSql(cs =>
            AccessLedgerRoutes.postgres(sql, "datris", cs, AccessLedgerCall.postgresDatasetEnv(cs), AccessLedgerCall.postgresSearchPathUsers(cs))
        )

    private def setUp(ledgerOn: Boolean): PipelineTable = {
        val e = env(on = ledgerOn).copy(pipelineTableName = Table, postgresSecretName = "oss/postgres")
        if (ledgerOn) activate(e) else GlobalStateFixture.installEnv(e)
        val db = new PipelineTable
        PipelineConfigIO.dbOverride = db
        AccessLedgerCall.postgresLoginReadOverride = (_: String) => Success(Set("postgres"))
        db
    }

    test("a saved pipeline with a login-named schema makes the very next record schema-unknown; deleting it makes the next exact again") {
        val db = setUp(ledgerOn = true)
        PipelineConfigIO.write(pg("led3_pub", "led3_pg"))
        val first = record("SELECT * FROM led3_pg")
        assert(first.unresolvedReason.isEmpty && first.datasets.map(_.resolution) == Seq(ResolvedAccess.Exact), first)
        assert(first.datasets.head.pipelines == Seq("led3_pub"))
        val readsHeld = db.listReads.get
        // Held: another record does not read the list.
        assert(record("SELECT * FROM led3_pg").resolution == ResolvedAccess.Exact && db.listReads.get == readsHeld)

        // Saved through the write layer: the next record, no clock advance.
        PipelineConfigIO.write(pg("led3_pgs", "led3_pg", schema = "postgres"))
        val shadowed = record("SELECT * FROM led3_pg")
        assert(shadowed.unresolvedReason.contains(DatasetResolver.SchemaUnknown), shadowed)
        assert(shadowed.flagged && shadowed.datasets.isEmpty, shadowed)
        assert(db.listReads.get == readsHeld + 1, "one fresh list read after the save")

        // Deleted through the write layer: the next record is exact again.
        PipelineConfigIO.delete(Table, "led3_pgs")
        val again = record("SELECT * FROM led3_pg")
        assert(again.unresolvedReason.isEmpty && again.resolution == ResolvedAccess.Exact && again.datasets.head.pipelines == Seq("led3_pub"), again)
        assert(db.listReads.get == readsHeld + 2)
    }

    test("updateStored and writeVersioned go through the same write, so they invalidate too") {
        val db = setUp(ledgerOn = true)
        PipelineConfigIO.write(pg("led3_pub", "led3_pg"))
        assert(record("SELECT * FROM led3_pg").resolution == ResolvedAccess.Exact)
        val held = db.listReads.get
        PipelineConfigIO.updateStored("led3_pub")(c => c.copy(destination = c.destination.copy(database = c.destination.database.copy(schema = "postgres"))))
        assert(record("SELECT * FROM led3_pg").unresolvedReason.contains(DatasetResolver.SchemaUnknown))
        assert(db.listReads.get == held + 1)
    }

    test("with the ledger off, a write is a no-op for the ledger and never fails") {
        val db = setUp(ledgerOn = false)
        assert(!AccessLedger.enabled)
        PipelineConfigIO.write(pg("led3_pub", "led3_pg"))
        // Fill the list as a record would (the cache does not depend on the ledger being on).
        assert(record("SELECT * FROM led3_pg").resolution == ResolvedAccess.Exact)
        assert(AccessLedgerCall.pipelineLists.size == 1)
        PipelineConfigIO.write(pg("led3_pgs", "led3_pg", schema = "postgres"))
        PipelineConfigIO.delete(Table, "led3_pgs")
        assert(AccessLedgerCall.pipelineLists.size == 1, "nothing dropped with the ledger off")
        assert(db.rows.keySet == Set("led3_pub"))
        AccessLedgerCall.pipelineLists.clear()
    }

    test("a list read already in flight when a config changes is answered to its caller but not kept") {
        val entered = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val reads = new AtomicInteger(0)
        val cache = new PipelineListCache(_ => {
            if (reads.incrementAndGet() == 1) { entered.countDown(); release.await(60, TimeUnit.SECONDS) }
            Seq(pg("old", "t"))
        })
        val th = new Thread(() => { cache.get("t", _ => true); () })
        th.start()
        assert(entered.await(60, TimeUnit.SECONDS))
        cache.invalidate("t")
        release.countDown()
        th.join(60000L)
        assert(cache.size == 0, "the in-flight read was not kept")
        assert(cache.get("t", _ => true).isRight && reads.get == 2 && cache.size == 1)
        cache.invalidate("t")
        assert(cache.size == 0)
    }

    // Lead ruling: a writer added later must not bypass the hook.
    test("source: only PipelineConfigIO writes the pipeline config table, and its write and delete call the hook") {
        val root = mainScala
        val files = Files.walk(root).iterator().asScala.filter(_.toString.endsWith(".scala")).toList
        val writeCall =
            """(?:NoSQLDbUtil|NoSQLDbUtility|db|dbUtil|mongoUtil|other)\s*\.\s*(putItemJSON|updateItemJSON|deleteItemJSON|insertJSON|deleteAll|upsertJSON|setItemNameValue)\s*\(\s*([^,)]+)""".r
        val offenders = files.filterNot(_.getFileName.toString == "PipelineConfigIO.scala").flatMap { f =>
            val src = read(f)
            // Names bound to the pipeline table in this file (not the version table).
            val bound = """val\s+(\w+)\s*=\s*[^\n]*\bpipelineTableName\b""".r.findAllMatchIn(src).map(_.group(1)).toSet
            val calls = writeCall.findAllMatchIn(src).map(_.group(2).trim).filter(a => a.contains("pipelineTableName") || bound.contains(a)).toList
            val collections = """getCollection\([^)]*pipelineTableName""".r.findAllMatchIn(src).map(_.matched).toList
            (calls ++ collections).map(c => root.relativize(f).toString + ": " + c)
        }
        assert(offenders.isEmpty, "pipeline config table written outside PipelineConfigIO: " + offenders.mkString("; "))
        val io = read(root.resolve("util/PipelineConfigIO.scala"))
        def body(name: String): String = {
            val i = io.indexOf("    def " + name + "(")
            assert(i >= 0, name)
            io.substring(i, io.indexOf("\n    def ", i + 1) match { case -1 => io.length; case j => j })
        }
        assert(body("write").contains("configsChanged(table)"), body("write"))
        assert(body("delete").contains("configsChanged(tableName)"), body("delete"))
        // Every store write in PipelineConfigIO is one of those two.
        val ioWrites = writeCall.findAllMatchIn(io).toList
        assert(ioWrites.size == 2 && ioWrites.map(_.group(1)).toSet == Set("putItemJSON", "deleteItemJSON"), ioWrites.map(_.matched))
    }
}
