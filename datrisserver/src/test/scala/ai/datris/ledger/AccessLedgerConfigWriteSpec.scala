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
    private class PipelineTable extends InMemoryUserDb {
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

    test("a list read already in flight when a config changes is not kept: the owner reads once more and keeps that") {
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
        assert(reads.get == 2, "the owner read once more after the change")
        assert(cache.size == 1 && cache.get("t", _ => true).isRight && reads.get == 2, "the second read was kept")
        cache.invalidate("t")
        assert(cache.size == 0)
    }

    // ------------------------------------------------------------ single-flight after a change

    private def list(names: String*): Seq[PipelineConfig] = names.map(n => pg(n, n))

    test("K callers right after an invalidation cause one read; they wait for it and get the fresh list") {
        val K = 16
        val reads = new AtomicInteger(0)
        val readEntered = new CountDownLatch(1)
        val releaseRead = new CountDownLatch(1)
        @volatile var gate = false
        val waiting = new CountDownLatch(K - 1)
        val cache = new PipelineListCache(
            _ => {
                reads.incrementAndGet()
                if (gate) { readEntered.countDown(); releaseRead.await(60, TimeUnit.SECONDS) }
                list("fresh")
            },
            await = (f, ms) => { waiting.countDown(); PipelineListCache.awaitFor(f, ms) }
        )
        assert(cache.get("t", _ => true).isRight && reads.get == 1)
        cache.invalidate("t")
        gate = true
        val results = new java.util.concurrent.ConcurrentLinkedQueue[Either[String, Seq[PipelineConfig]]]()
        val owner = new Thread(() => { results.add(cache.get("t", _ => true, 60000L)); () })
        owner.start()
        assert(readEntered.await(60, TimeUnit.SECONDS))
        val others = (1 until K).map(_ => new Thread(() => { results.add(cache.get("t", _ => true, 60000L)); () }))
        others.foreach(_.start())
        assert(waiting.await(60, TimeUnit.SECONDS), "the other callers did not wait on the read in flight")
        releaseRead.countDown()
        (owner +: others).foreach(_.join(60000L))
        assert(reads.get == 2, "one read after the invalidation, not one per caller: " + reads.get)
        assert(results.size == K && results.asScala.forall(_.map(_.map(_.name)) == Right(Seq("fresh"))), results)
    }

    test("a write during the owner's read causes exactly one more read, and the fresh list wins") {
        val reads = new AtomicInteger(0)
        val inFirst = new CountDownLatch(1)
        val releaseFirst = new CountDownLatch(1)
        @volatile var stored = list("before")
        val cache = new PipelineListCache(_ => {
            val n = reads.incrementAndGet()
            val snapshot = stored
            if (n == 1) { inFirst.countDown(); releaseFirst.await(60, TimeUnit.SECONDS) }
            snapshot
        })
        val owner = new Thread(() => { cache.get("t", _ => true); () })
        owner.start()
        assert(inFirst.await(60, TimeUnit.SECONDS))
        stored = list("after")
        cache.invalidate("t") // a config write while the read is in flight
        releaseFirst.countDown()
        owner.join(60000L)
        assert(reads.get == 2, reads.get)
        assert(cache.peek("t").map(_.map(_.name)).contains(Seq("after")), cache.peek("t"))
        assert(cache.get("t", _ => true).map(_.map(_.name)) == Right(Seq("after")) && reads.get == 2)
    }

    test("writes during both of the owner's reads: the answer goes to the caller but is not kept") {
        val reads = new AtomicInteger(0)
        var cache: PipelineListCache = null
        cache = new PipelineListCache(_ => { reads.incrementAndGet(); cache.invalidate("t"); list("moving") })
        assert(cache.get("t", _ => true).map(_.map(_.name)) == Right(Seq("moving")))
        assert(reads.get == 2 && cache.size == 0, "two reads at most, nothing kept")
    }

    test("nothing from before an invalidation is served: a waiter that runs out records unreadable, and so does a failed read") {
        val inRead = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        @volatile var block = false
        @volatile var fail = false
        val cache = new PipelineListCache(
            _ => {
                if (block) { inRead.countDown(); release.await(60, TimeUnit.SECONDS) }
                if (fail) throw new IllegalStateException("config store down")
                list("old")
            },
            await = (_, _) => None // the bound runs out at once
        )
        assert(cache.get("t", _ => true).isRight)
        cache.invalidate("t")
        block = true
        val owner = new Thread(() => { cache.get("t", _ => true); () })
        owner.start()
        assert(inRead.await(60, TimeUnit.SECONDS))
        assert(cache.get("t", _ => true) == Left(PipelineListCache.WaitedOut), "the list from before the invalidation was served")
        release.countDown()
        owner.join(60000L)
        block = false
        cache.invalidate("t")
        fail = true
        assert(cache.get("t", _ => true).isLeft, "a failed read after an invalidation served the old list")
    }

    test("a blocked read: a request-thread caller records unreadable after 250 ms, a resolver-thread caller after 2 s") {
        setUp(ledgerOn = true)
        val entered = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val blocking = new PipelineTable {
            override def getItemsKeysByKeyName(tableName: String, keyName: String): List[String] = {
                entered.countDown()
                release.await(60, TimeUnit.SECONDS)
                super.getItemsKeysByKeyName(tableName, keyName)
            }
        }
        blocking.rows.put("orders", new com.google.gson.Gson().toJson(pg("orders", "orders")))
        PipelineConfigIO.dbOverride = blocking
        val bounds = new java.util.concurrent.ConcurrentLinkedQueue[Long]()
        AccessLedgerCall.listWaitObserver = (ms: Long) => { bounds.add(ms); () }
        val owner = new Thread(() => { record("SELECT * FROM orders"); () })
        owner.start()
        try {
            assert(entered.await(60, TimeUnit.SECONDS))
            val rows = AccessLedgerCall.forPipeline("orders")(AccessLedgerRoutes.objectStore("orders", _))
            assert(rows.unresolvedReason.contains(AccessLedgerRoutes.ConfigListUnreadable) && rows.pipeline.contains("orders") && rows.flagged, rows)
            val sql = record("SELECT * FROM orders")
            assert(sql.unresolvedReason.contains(AccessLedgerRoutes.ConfigListUnreadable) && sql.flagged, sql)
            assert(bounds.asScala.toList == List(AccessLedgerCall.RequestListWaitMs, AccessLedgerCall.ResolverListWaitMs), bounds)
            assert(AccessLedgerCall.RequestListWaitMs == 250L && AccessLedgerCall.ResolverListWaitMs == 2000L)
        } finally {
            release.countDown()
            owner.join(60000L)
        }
    }

    // ------------------------------------------------------------ runtime guard under the write layer

    test("runtime guard: every MongoDBUtil write to the pipeline config table drops the held list; other tables do not") {
        activate(env().copy(pipelineTableName = Table))
        import org.mockito.Mockito.{mock, when, RETURNS_DEEP_STUBS}
        val database = mock(classOf[com.mongodb.client.MongoDatabase], RETURNS_DEEP_STUBS)
        val util = new ai.datris.util.MongoDBUtil(database)
        val session = mock(classOf[com.mongodb.client.ClientSession])
        val json = "{\"name\":\"x\"}"
        val keys = java.util.Collections.singletonList("name")
        val writes: Seq[(String, String => Unit)] = Seq(
            "putItemJSON" -> (t => util.putItemJSON(t, "name", "x", "value", json)),
            "updateItemJSON" -> (t => util.updateItemJSON(t, "name", "x", "value", json)),
            "deleteItemJSON" -> (t => util.deleteItemJSON(t, "name", "x")),
            "insertJSON" -> (t => util.insertJSON(t, json)),
            "insertJSON(session)" -> (t => util.insertJSON(t, json, session)),
            "deleteAll" -> (t => { util.deleteAll(t); () }),
            "deleteAll(session)" -> (t => { util.deleteAll(t, session); () }),
            "upsertJSON" -> (t => util.upsertJSON(t, keys, json)),
            "upsertJSON(session)" -> (t => util.upsertJSON(t, keys, json, session)),
            "setItemNameValue" -> (t => util.setItemNameValue(t, "name", "x", "value", "v")),
            "insertWithDateField" -> (t => util.insertWithDateField(t, json, "at", 0L)),
            "replaceWithDateField" -> (t => { util.replaceWithDateField(t, "name", "x", json, "at", 0L); () })
        )
        val lists = AccessLedgerCall.pipelineLists
        writes.foreach { case (name, w) =>
            val before = lists.invalidations
            try w(Table)
            catch { case scala.util.control.NonFatal(_) => () } // a mock result; the guard runs either way
            assert(lists.invalidations > before, name + " on the pipeline table did not drop the held list")
            val other = lists.invalidations
            try w("test-pipeline-version")
            catch { case scala.util.control.NonFatal(_) => () }
            assert(lists.invalidations == other, name + " on another table dropped the held list")
        }
    }

    // Lead ruling: a writer added later must not bypass the hook.
    test("source: only PipelineConfigIO writes the pipeline config table, and its write and delete call the hook") {
        val root = mainScala
        val files = Files.walk(root).iterator().asScala.filter(_.toString.endsWith(".scala")).toList
        // Any receiver: `x.putItemJSON(table, ...)`, and the raw collection handles.
        val writeCall =
            """\.\s*(putItemJSON|updateItemJSON|deleteItemJSON|insertJSON|deleteAll|upsertJSON|setItemNameValue|insertWithDateField|replaceWithDateField|getCollection|collection)\s*\(\s*([^,)]+)""".r
        val offenders = files.filterNot(f => Set("PipelineConfigIO.scala", "MongoDBUtil.scala").contains(f.getFileName.toString)).flatMap { f =>
            val src = read(f)
            // Names bound to the pipeline table in this file (not the version table), and the name built by hand.
            val bound = """val\s+(\w+)\s*=\s*[^\n]*(?:\bpipelineTableName\b|"-pipeline")""".r.findAllMatchIn(src).map(_.group(1)).toSet
            writeCall
                .findAllMatchIn(src)
                .map(_.group(2).trim)
                .filter(a => a.contains("pipelineTableName") || a.contains("\"-pipeline\"") || bound.contains(a))
                .map(c => root.relativize(f).toString + ": " + c)
                .toList
        }
        assert(offenders.isEmpty, "pipeline config table written outside PipelineConfigIO: " + offenders.mkString("; "))
        val io = read(root.resolve("util/PipelineConfigIO.scala"))
        // Format-tolerant: each of write and delete reaches configsChanged before the next def.
        for (name <- Seq("write", "delete"))
            assert(
                ("""(?s)def\s+""" + name + """\s*\((?:(?!\bdef\s).)*configsChanged\s*\(""").r.findFirstIn(io).isDefined,
                name + " does not call configsChanged"
            )
        val ioWrites = writeCall.findAllMatchIn(io).map(_.group(1)).toList
        assert(ioWrites.sorted == List("deleteItemJSON", "putItemJSON"), ioWrites)
    }
}
