package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{
    DestinationDrop,
    LineageService,
    MongoDBLoader,
    MongoDBQueryUtil,
    MongoReservedNames,
    PipelineValidatorUtil,
    PlatformCollectionFixtures,
    SharedDatasets,
    StatusUtil
}
import com.google.gson.JsonParser
import com.mongodb.client.{MongoClient, MongoCollection, MongoDatabase}
import org.bson.Document
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.{mock, when}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.mutable.ArrayBuffer

/** Story: MongoDB destination: load, delete and the guards agree on which
  * database a pipeline uses (plans/stories/mongo-database-name-delete-vs-load.md;
  * owner ruling 2026-12-08: Decisions 1-4 as recommended), Acceptance,
  * `MongoDestinationDatabaseSpec`.
  *
  * One table of stored names, run against every caller, with
  * `postgres.database = "pgdb"`, `mongodb.database = "lake"` and
  * `mongodb.internalDatabase = "oss"`, so no two defaults coincide:
  *   - save: blank (null, "") and the placeholder become `mongodb.database`
  *     (Decision 1); every other name is stored as given; reserved names are
  *     refused with [[MongoReservedNames.DestinationRefusal]];
  *   - load, delete/reset/catalog cascade, shared key and lineage all name the
  *     stored name, or nothing when it is unusable (null, blank,
  *     whitespace-only, padded): Decision 2, never defaulted after the save;
  *   - the placeholder is an ordinary name in MongoDB (Decision 3).
  *
  * No MongoDB is reached: the drop client (`mongoDropClientOverride`) and the
  * loader's client are fakes that record each client built and each database
  * opened.
  *
  * Seams this spec needs (missing at 3c04477c; reached by reflection so the
  * spec compiles before they exist):
  * {{{
  * object MongoDBLoader {
  *     // Test seam: when set, the loader takes its client from here instead of
  *     // reading the MongoDB secret and building one (the secret is not read),
  *     // and opens client.getDatabase(<stored name>) on it, on both the
  *     // transaction and the non-transaction path.
  *     @volatile private[datris] var clientFactoryOverride: () => com.mongodb.client.MongoClient = null
  * }
  * object PipelineAPIController {
  *     // DELETE /pipeline with data, reset, catalog cascade: the one warning
  *     // line for a MongoDB destination whose stored config has no usable
  *     // database name (MongoReservedNames.storedDatabase is None): its drop is
  *     // skipped, no client is created. None for every other config. Added to
  *     // the warnings in deletePipelineOutcome's data-delete block, beside
  *     // mongoReservedDeleteWarning.
  *     def mongoNoDatabaseDeleteWarning(config: PipelineConfig): Option[String]
  * }
  * }}}
  */
class MongoDestinationDatabaseSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val Internal = "oss"
    private val PgDefault = "pgdb"
    private val DataDefault = "lake"

    private var saved: DatrisEnvironment = _
    private val clients = ArrayBuffer[String]() // one entry per client built
    private val opened = ArrayBuffer[String]() // database names opened, in order
    private val dropped = ArrayBuffer[String]() // db.collection dropped

    private def env(pg: String = PgDefault): DatrisEnvironment =
        PlatformCollectionFixtures.named(
            ScopeDenialFixtures
                .auditEnv()
                .copy(
                    environment = "oss",
                    useApiKeys = false,
                    useAuditLog = false,
                    postgresDatabase = pg,
                    mongoDbConfig = MongoDBConfig("mongodb://unused/?serverSelectionTimeoutMS=200&connectTimeoutMS=200", DataDefault, Internal)
                )
        )

    private def fakeClient(): MongoClient = {
        clients += "client"
        val client = mock(classOf[MongoClient])
        when(client.getDatabase(anyString())).thenAnswer { i =>
            val name = i.getArgument[String](0)
            opened += name
            val db = mock(classOf[MongoDatabase])
            when(db.getCollection(anyString())).thenAnswer { j =>
                val coll = mock(classOf[MongoCollection[Document]])
                val cn = j.getArgument[String](0)
                org.mockito.Mockito.doAnswer(_ => { dropped += name + "." + cn; null }).when(coll).drop()
                coll
            }
            db
        }
        client
    }

    private def clear(): Unit = { clients.clear(); opened.clear(); dropped.clear() }

    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        clear()
        PipelineAPIController.mongoDropClientOverride = () => fakeClient()
        MongoDBQueryUtil.clientFactoryOverride = () => fakeClient()
        GlobalStateFixture.installEnv(env())
    }

    override def afterEach(): Unit = {
        PipelineAPIController.mongoDropClientOverride = null
        MongoDBQueryUtil.clientFactoryOverride = null
        loaderSeamSetter.foreach(_.invoke(loaderModule, Array[AnyRef](null): _*))
        GlobalStateFixture.installEnv(saved)
    }

    // ------------------------------------------------------------ seams (reflection)

    private lazy val loaderModule: AnyRef = Class.forName("ai.datris.util.MongoDBLoader$").getField("MODULE$").get(null)
    private lazy val loaderSeamSetter: Option[java.lang.reflect.Method] =
        loaderModule.getClass.getMethods.find(_.getName == "clientFactoryOverride_$eq")

    private def installLoaderClient(): Unit = {
        val m = loaderSeamSetter.getOrElse(
            fail(
                "seam missing: object MongoDBLoader { @volatile private[datris] var clientFactoryOverride: () => com.mongodb.client.MongoClient } " +
                    "(the loader has no client factory seam, so the database it opens cannot be observed)"
            )
        )
        m.invoke(loaderModule, (() => fakeClient()): Function0[MongoClient])
    }

    private def noDatabaseWarning(cfg: PipelineConfig): Option[String] = {
        val module = PipelineAPIController.asInstanceOf[AnyRef]
        val m = module.getClass.getMethods
            .find(m => m.getName == "mongoNoDatabaseDeleteWarning" && m.getParameterCount == 1)
            .getOrElse(fail("seam missing: object PipelineAPIController { def mongoNoDatabaseDeleteWarning(config: PipelineConfig): Option[String] }"))
        m.invoke(module, cfg).asInstanceOf[Option[String]]
    }

    // ------------------------------------------------------------ the table

    /** One stored name. `usable`: the stored name is a database name as is
      * (not null, blank, whitespace-only or padded). `opens`: the database
      * the load and the drop open, None when neither opens one (unusable or
      * protected). `save`: the stored dbName after a new save, and whether
      * that save is refused with DestinationRefusal (Some(true)), refused
      * with another 400 (Some(false)) or accepted (None). */
    private case class Row(label: String, dbName: String, table: String, usable: Boolean, opens: Option[String], saved: String, refusal: Option[Boolean])

    private val rows: Seq[Row] = Seq(
        Row("null", null, "orders", usable = false, opens = None, saved = DataDefault, refusal = None),
        Row("empty", "", "orders", usable = false, opens = None, saved = DataDefault, refusal = None),
        Row("whitespace", "  ", "orders", usable = false, opens = None, saved = "  ", refusal = Some(false)),
        Row("padded", " crm ", "orders", usable = false, opens = None, saved = " crm ", refusal = Some(false)),
        // review round 1, finding 3: characters the driver refuses inside a name
        Row("inner space", "my db", "orders", usable = false, opens = None, saved = "my db", refusal = Some(false)),
        Row("dotted", "a.b", "orders", usable = false, opens = None, saved = "a.b", refusal = Some(false)),
        Row("placeholder", "DATABASE_NAME", "orders", usable = true, opens = Some("DATABASE_NAME"), saved = DataDefault, refusal = None),
        Row("admin", "admin", "orders", usable = true, opens = None, saved = "admin", refusal = Some(true)),
        Row("Local", "Local", "orders", usable = true, opens = None, saved = "Local", refusal = Some(true)),
        Row("padded config", " config ", "orders", usable = false, opens = None, saved = " config ", refusal = Some(true)),
        Row("internal platform", Internal, "oss-pipeline", usable = true, opens = None, saved = Internal, refusal = Some(true)),
        Row("internal data", Internal, "legacy_orders", usable = true, opens = Some(Internal), saved = Internal, refusal = Some(true)),
        Row("crm", "crm", "orders", usable = true, opens = Some("crm"), saved = "crm", refusal = None)
    )

    private def mongoDb(dbName: String, table: String, tx: Boolean = true): Database =
        Database(dbName = dbName, table = table, useMongoDB = true, useTransaction = tx)

    private def structured(db: Database, name: String = "docs_in"): PipelineConfig =
        PipelineConfig(
            name = name,
            catalog = "Sales",
            createdByKeyLabel = "someone",
            source = Source(
                schemaProperties = SchemaProperties(null, java.util.Arrays.asList(SchemaField("_json", "string"))),
                fileAttributes = FileAttributes(jsonAttributes = JsonAttributes(everyRowContainsObject = true))
            ),
            destination = Destination(schemaProperties = SchemaProperties(null, java.util.Arrays.asList(SchemaField("_json", "string"))), database = db)
        )

    private def cfgOf(r: Row, name: String = "docs_in"): PipelineConfig = structured(mongoDb(r.dbName, r.table), name)

    private def errorOf(r: ResponseEntity[String]): String = JsonParser.parseString(r.getBody).getAsJsonObject.get("error").getAsString

    /** A status writer that writes nothing. */
    private def quietStatus(): StatusUtil = new StatusUtil {
        override def info(state: String, description: String): Unit = ()
        override def warn(state: String, description: String): Unit = ()
        override def error(state: String, description: String): Unit = ()
    }

    /** Runs the loader on `db` with the fake client: the databases it opened,
      * the number of clients it built, and what it threw (the fakes stop it
      * after it opens its database). */
    private def load(db: Database): (List[String], Int, Option[Throwable]) = {
        installLoaderClient()
        clear()
        val ctx = JobContext(null, null, null, structured(db), null, null, null, quietStatus())
        val thrown =
            try { new MongoDBLoader(ctx).process(); None }
            catch { case t: Throwable => Some(t) }
        val out = (opened.toList, clients.size, thrown)
        clear()
        out
    }

    /** Runs the delete's cleanup (the one path delete with data, reset and the
      * catalog cascade share) on `cfg`: the databases the drop opened. */
    private def dropOpens(cfg: PipelineConfig, keep: Set[SharedDatasets.Key] = Set.empty): (List[String], PipelineAPIController.DestinationCleanup) = {
        clear()
        val cleanup = new PipelineAPIController().cleanupDestinationData(cfg, Set.empty, keep)
        val out = (opened.toList, cleanup)
        out
    }

    // ------------------------------------------------------------ Step 1 pin: the driver

    test("driver pin (Step 1): getDatabase refuses null, empty, whitespace-only and padded names without a server") {
        val client = com.mongodb.client.MongoClients.create("mongodb://unused/?serverSelectionTimeoutMS=200&connectTimeoutMS=200")
        try {
            for (n <- Seq(null, "", " ", " crm ", "my db", "a.b", "a/b", "a\\b", "a\"b", "a\u0000b")) {
                val t = scala.util.Try(client.getDatabase(n))
                assert(t.isFailure && t.failed.get.isInstanceOf[IllegalArgumentException], s"'$n': $t")
            }
            for (n <- Seq(null, "", " ", " crm ", "my db", "a.b", "a/b", "a\\b", "a\"b", "a\u0000b"))
                assert(!MongoReservedNames.usableName(n), "usableName agrees with the driver: '" + n + "'")
            // review round 2: a tab or newline is accepted by the driver, so usable (it may hold data)
            for (n <- Seq("DATABASE_NAME", "crm", "data-lake", "a$b", "crm\n", "\tcrm"))
                assert(MongoReservedNames.usableName(n) && scala.util.Try(client.getDatabase(n)).isSuccess, n)
            assert(client.getDatabase("DATABASE_NAME").getName == "DATABASE_NAME")
            assert(client.getDatabase("crm").getName == "crm")
        } finally client.close()
    }

    // ------------------------------------------------------------ save

    test("save: blank and placeholder become the Decision 1 default; every other name is stored as given; reserved names are refused with DestinationRefusal") {
        for (r <- rows) {
            val after = PipelineValidatorUtil.applyDefaults(cfgOf(r))
            assert(after.destination.database.dbName == r.saved, s"${r.label}: stored '${after.destination.database.dbName}', expected '${r.saved}'")
            val refused = PipelineAPIController.databaseNameRefusal(after, null)
            r.refusal match {
                case None => assert(refused.isEmpty, s"${r.label}: refused: ${refused.map(errorOf)}")
                case Some(reserved) =>
                    assert(refused.isDefined && refused.get.getStatusCode.value == 400, s"${r.label}: not refused")
                    if (reserved) assert(errorOf(refused.get) == MongoReservedNames.DestinationRefusal, s"${r.label}: ${errorOf(refused.get)}")
                    else assert(errorOf(refused.get) != MongoReservedNames.DestinationRefusal, s"${r.label}: ${errorOf(refused.get)}")
            }
        }
    }

    test("save: other engines keep postgres.database as their default (out of scope, untouched)") {
        val pg = PipelineConfig(name = "p", destination = Destination(database = Database(dbName = "", schema = "public", table = "t", usePostgres = true)))
        assert(PipelineValidatorUtil.applyDefaults(pg).destination.database.dbName == PgDefault)
        val ph = pg.copy(destination = pg.destination.copy(database = pg.destination.database.copy(dbName = "DATABASE_NAME")))
        assert(PipelineValidatorUtil.applyDefaults(ph).destination.database.dbName == PgDefault)
    }

    test("save (review round 1, finding 1): mongodb.database that fails the naming rule is not the default; postgres.database is") {
        // review round 2: a system database or the placeholder is no default either
        for (data <- Seq("data-lake", "my.lake", " lake ", " ", "", null, "admin", "Local", "config", "DATABASE_NAME")) {
            GlobalStateFixture.installEnv(env().copy(mongoDbConfig = MongoDBConfig("mongodb://unused/", data, Internal)))
            assert(MongoReservedNames.defaultSaveDatabase(DatrisEnvironment.current) == PgDefault, "'" + data + "'")
            for (blank <- Seq(null, "", "DATABASE_NAME")) {
                val after = PipelineValidatorUtil.applyDefaults(structured(mongoDb(blank, "orders")))
                assert(after.destination.database.dbName == PgDefault, s"'$data' / '$blank'")
                assert(PipelineAPIController.databaseNameRefusal(after, null).isEmpty, s"'$data' / '$blank': refused")
            }
        }
        GlobalStateFixture.installEnv(env())
        assert(MongoReservedNames.defaultSaveDatabase(DatrisEnvironment.current) == DataDefault)
    }

    test("save (review round 1, finding 2): a blank or placeholder re-save keeps the stored MongoDB database; nothing is left behind") {
        val stored = structured(mongoDb(PgDefault, "orders"))
        for (blank <- Seq(null, "", "DATABASE_NAME")) {
            val after = PipelineValidatorUtil.applyDefaults(structured(mongoDb(blank, "orders")), stored)
            assert(after.destination.database.dbName == PgDefault, "'" + blank + "'")
            assert(PipelineAPIController.destinationsLeft(after, stored, Nil, PipelineAPIController.keepDatasetEnv()).isEmpty, "'" + blank + "'")
            assert(PipelineAPIController.databaseNameRefusal(after, stored).isEmpty)
        }
        // an explicit name is kept as sent (a real move, reported as before)
        assert(PipelineValidatorUtil.applyDefaults(structured(mongoDb("crm", "orders")), stored).destination.database.dbName == "crm")
        // the stored config is not MongoDB, has no usable name, or there is none: the default
        val notMongo = structured(Database(dbName = PgDefault, schema = "public", table = "orders", usePostgres = true))
        for (other <- Seq(notMongo, structured(mongoDb(null, "orders")), structured(mongoDb(" crm ", "orders")), null))
            assert(
                PipelineValidatorUtil.applyDefaults(structured(mongoDb("", "orders")), other).destination.database.dbName == DataDefault,
                String.valueOf(other)
            )
        // the stored config is read only for a name that needs replacing
        PipelineValidatorUtil.applyDefaults(structured(mongoDb("crm", "orders")), fail("stored config read for an explicit name"))
        // every save path (POST, version restore, catalog restore) passes the stored config of this name
        val pc = source("ai/datris/api/PipelineAPIController.scala")
        assert(pc.contains("PipelineValidatorUtil.applyDefaults(scoped, storedOfName)"))
        assert("PipelineValidatorUtil\\.applyDefaults\\(".r.findAllMatchIn(pc).size == 1)
    }

    // ------------------------------------------------------------ the save path (review round 2)

    private case class Captured(c: PipelineConfig) extends RuntimeException("captured")

    private def plainRequest(): jakarta.servlet.http.HttpServletRequest = {
        val r = mock(classOf[jakarta.servlet.http.HttpServletRequest])
        when(r.getMethod).thenReturn("POST")
        when(r.getRequestURI).thenReturn("/api/v1/pipeline")
        when(r.getRemoteAddr).thenReturn("127.0.0.1")
        r
    }

    /** Runs `save` with the stored config of every name being `stored` and
      * the defaults observed: the config after applyDefaults (the observer
      * stops the save there), and the names read. */
    private def savedThrough(stored: PipelineConfig)(save: => Any): (PipelineConfig, List[String]) = {
        val reads = ArrayBuffer[String]()
        PipelineAPIController.saveStoredReadOverride = n => { reads += n; stored }
        PipelineAPIController.saveDefaultsObserver = c => throw Captured(c)
        try {
            try { save; fail("the save went past the defaults") }
            catch { case Captured(c) => (c, reads.toList) }
        } finally {
            PipelineAPIController.saveStoredReadOverride = null
            PipelineAPIController.saveDefaultsObserver = null
        }
    }

    test("save path: POST /pipeline and version restore keep the stored MongoDB database for a blank or placeholder name") {
        val stored = structured(mongoDb(PgDefault, "orders"))
        val ctl = new PipelineAPIController()
        for (blank <- Seq(null, "", "DATABASE_NAME")) {
            val (posted, reads) = savedThrough(stored)(ctl.savePipelineWithBody(structured(mongoDb(blank, "orders")), null, plainRequest()))
            assert(posted.destination.database.dbName == PgDefault, "POST '" + blank + "'")
            assert(reads == List("docs_in"), "POST reads the stored config of this name once: " + reads)
            val (restored, rreads) = savedThrough(null)(
                ctl.restorePipelineInternal(structured(mongoDb(blank, "orders")), stored, 2, fail("hidden"), plainRequest())
            )
            assert(restored.destination.database.dbName == PgDefault, "restore '" + blank + "'")
            assert(rreads.isEmpty, "a restore decides on the live config it has: " + rreads)
        }
        // a new pipeline (nothing stored) gets the default; an explicit name reads nothing
        assert(
            savedThrough(null)(ctl.savePipelineWithBody(structured(mongoDb("", "orders")), null, plainRequest()))._1.destination.database.dbName == DataDefault
        )
        val (explicit, reads) = savedThrough(stored)(ctl.savePipelineWithBody(structured(mongoDb("crm", "orders")), null, plainRequest()))
        assert(explicit.destination.database.dbName == "crm" && reads.isEmpty, reads.toString)
    }

    test("save path: a body with no name reads no stored config and keeps its 400 (review round 2)") {
        val ctl = new PipelineAPIController()
        for (name <- Seq[String](null)) {
            PipelineAPIController.saveStoredReadOverride = n => fail("stored config read for name '" + n + "'")
            try {
                val cfg = structured(mongoDb("", "orders"), name)
                val e = intercept[DatrisException](ctl.savePipelineWithBody(cfg, null, plainRequest()))
                assert(e.getMessage == "pipeline 'name' is not defined in the JSON", e.getMessage)
            } finally PipelineAPIController.saveStoredReadOverride = null
        }
    }

    // ------------------------------------------------------------ load

    test("load: the database the loader opens is the stored name; no usable name fails the run before a client is created") {
        for (r <- rows; tx <- Seq(true, false)) {
            val (dbs, built, thrown) = load(mongoDb(r.dbName, r.table, tx))
            val clue = s"${r.label} tx=$tx: opened=$dbs clients=$built thrown=$thrown"
            r.opens match {
                case Some(name) => assert(dbs == List(name), clue)
                case None =>
                    assert(dbs.isEmpty && built == 0, clue)
                    assert(thrown.exists(_.isInstanceOf[DatrisException]), clue)
                    if (!r.usable)
                        assert(!thrown.get.isInstanceOf[IllegalArgumentException], "a platform message, not the driver's: " + clue)
            }
        }
    }

    // ------------------------------------------------------------ delete, reset, catalog cascade

    test(
        "delete, reset and catalog cascade: the database the drop opens equals the database the load opens, for every row; no usable name opens none and adds one warning"
    ) {
        for (r <- rows) {
            val cfg = cfgOf(r)
            val (dropDbs, cleanup) = dropOpens(cfg)
            assert(dropDbs == r.opens.toList, s"${r.label}: the drop opened $dropDbs, expected ${r.opens}")
            assert(
                !cleanup.steps.exists(_._2.isInstanceOf[DestinationDrop.Failed]),
                s"${r.label}: a failed cleanup step: ${cleanup.steps.map(_._2)}"
            )
            assert(PipelineAPIController.cleanupWarnings(cleanup, configDeleted = true).isEmpty, r.label)
            val lines = PipelineAPIController.mongoReservedDeleteWarning(cfg).toList ++ noDatabaseWarning(cfg).toList
            if (r.opens.isEmpty) {
                assert(lines.size == 1, s"${r.label}: warnings $lines")
                assert(!lines.head.contains("\n"), r.label)
            } else assert(lines.isEmpty, s"${r.label}: warnings $lines")
        }
        // and the load opens the same database, row for row
        for (r <- rows) {
            val (loadDbs, _, _) = load(mongoDb(r.dbName, r.table))
            val (dropDbs, _) = dropOpens(cfgOf(r))
            assert(loadDbs == dropDbs, s"${r.label}: load opened $loadDbs, drop opened $dropDbs")
        }
    }

    test("delete, reset and catalog cascade share the one cleanup path; the skip warning is added in the data-delete block (source pin)") {
        val pc = source("ai/datris/api/PipelineAPIController.scala")
        val calls = "cleanupDestinationData\\(config,".r.findAllMatchIn(pc).size
        assert(calls == 1, "cleanupDestinationData has one caller: " + calls)
        val outcome = pc.indexOf("def deletePipelineOutcome(")
        val block = pc.indexOf("if (deleteDataBool && config.destination != null) {", outcome)
        val end = pc.indexOf("cleanupDocumentTapLedgers(pipeline)", block)
        val w = pc.indexOf("PipelineAPIController.mongoNoDatabaseDeleteWarning(config)", block)
        assert(outcome > 0 && block > outcome && w > block && w < end, s"outcome=$outcome block=$block warning=$w end=$end")
        assert(pc.indexOf("deletePipelineOutcome(config, request, deleteData, deleteConfig, checkScope)") > 0)
        val cat = source("ai/datris/api/CatalogAPIController.scala")
        assert(cat.contains("pipelineController.deletePipelineInternal(live, request, checkScope = false)"))
    }

    test("delete of a stored null-name pipeline does not touch datris.<table>, with and without another pipeline at (datris, table)") {
        val nullName = structured(mongoDb(null, "orders"), "legacy_null")
        val other = structured(mongoDb("datris", "orders"), "datris_orders")
        val keepEnv = PipelineAPIController.keepDatasetEnv()
        for ((what, others) <- Seq("alone" -> Seq(nullName), "with another pipeline" -> Seq(nullName, other))) {
            val shared = SharedDatasets.sharedOnDelete(nullName, others, keepEnv)
            assert(shared.isEmpty, s"$what: the null-name pipeline is said to share ${shared.map(_._1)}")
            val (dbs, _) = dropOpens(nullName, shared.map(_._1).toSet)
            assert(dbs.isEmpty && dropped.isEmpty && clients.isEmpty, s"$what: opened=$dbs dropped=$dropped clients=$clients")
        }
        // the kept-when-shared rule: the other pipeline's own delete is not held back by the null-name one
        assert(SharedDatasets.sharedOnDelete(other, Seq(nullName, other), keepEnv).isEmpty)
        val (dbs, _) = dropOpens(other)
        assert(dbs == List("datris") && dropped == Seq("datris.orders"), s"opened=$dbs dropped=$dropped")
    }

    test("no system database, system. collection or platform collection is ever opened for a drop, for any row, any case or padding") {
        def variants(n: String): Seq[String] =
            Seq(n, n.toUpperCase, n.capitalize, " " + n, n + " ", " " + n.toUpperCase + " ", "\t" + n)
        val e = env()
        val platform = e.platformCollectionNames ++ e.legacyPlatformCollectionNames
        val blocks: Seq[Database] =
            Seq("admin", "local", "config").flatMap(variants).map(mongoDb(_, "orders")) ++
                (for (d <- Seq(null, "", "  ", "crm", "DATABASE_NAME", Internal); c <- Seq("system.js", "System.Views", " system.profile"))
                    yield mongoDb(d, c)) ++
                (for (d <- variants(Internal); c <- platform) yield mongoDb(d, c)) ++
                platform.map(mongoDb(null, _))
        for (db <- blocks) {
            dropOpens(structured(db))
            assert(!PipelineAPIController.dropMongoDestination(db), db.toString)
            assert(clients.isEmpty && opened.isEmpty && dropped.isEmpty, s"$db: opened=$opened dropped=$dropped")
        }
    }

    // ------------------------------------------------------------ shared key and lineage

    test("shared key and lineage name the same database as the load, and none for an unusable name") {
        val keepEnv = PipelineAPIController.keepDatasetEnv()
        for (r <- rows) {
            val cfg = cfgOf(r)
            val keys = SharedDatasets.keysOf(cfg, keepEnv).filter(_.kind == "mongodb")
            val refs = LineageService.datasets(cfg).filter(_.kind == "mongodb")
            if (!r.usable) {
                assert(keys.isEmpty, s"${r.label}: shared key $keys")
                assert(refs.isEmpty, s"${r.label}: lineage $refs")
            } else {
                assert(keys.map(_.parts) == Seq(Seq(r.dbName, r.table)), s"${r.label}: $keys")
                assert(refs.size == 1 && refs.head.coords.toMap.get("database").contains(r.dbName), s"${r.label}: $refs")
                r.opens.foreach(o => assert(o == r.dbName, r.label))
            }
        }
    }

    // ------------------------------------------------------------ guards

    test("the guards check the database the load opens (the placeholder row: DATABASE_NAME, not pgdb)") {
        val e = DatrisEnvironment.current
        // the placeholder and the Postgres default are two databases, not one
        assert(!MongoReservedNames.sameMongoDestination(mongoDb("DATABASE_NAME", "orders"), mongoDb(PgDefault, "orders"), e))
        assert(MongoReservedNames.sameMongoDestination(mongoDb("DATABASE_NAME", "orders"), mongoDb("DATABASE_NAME", "orders"), e))
        // a blank name is no database: not the same destination as the Postgres default
        assert(!MongoReservedNames.sameMongoDestination(mongoDb("", "orders"), mongoDb(PgDefault, "orders"), e))
        assert(!MongoReservedNames.sameMongoDestination(mongoDb(null, "orders"), mongoDb(PgDefault, "orders"), e))

        // An install whose postgres.database is the internal database: the
        // placeholder still writes to DATABASE_NAME, so a collection named like
        // a platform one there is a data collection; it loads and is dropped there.
        GlobalStateFixture.installEnv(env(pg = Internal))
        val ph = mongoDb("DATABASE_NAME", "oss-pipeline")
        assert(MongoReservedNames.protectedProblem(ph, DatrisEnvironment.current).isEmpty)
        assert(load(ph)._1 == List("DATABASE_NAME"))
        assert(dropOpens(structured(ph))._1 == List("DATABASE_NAME"))
        // and one named "admin": same
        GlobalStateFixture.installEnv(env(pg = "admin"))
        assert(MongoReservedNames.protectedProblem(mongoDb("DATABASE_NAME", "orders"), DatrisEnvironment.current).isEmpty)
        assert(dropOpens(structured(mongoDb("DATABASE_NAME", "orders")))._1 == List("DATABASE_NAME"))
    }

    // ------------------------------------------------------------ read-back

    test("read-back: the default query database is mongodb.database and equals the Decision 1 default") {
        val e = DatrisEnvironment.current
        assert(MongoDBQueryUtil.resolveQueryDatabase(null, e) == DataDefault)
        assert(MongoDBQueryUtil.resolveQueryDatabase("", e) == DataDefault)
        for (blank <- Seq(null, "", "DATABASE_NAME"))
            assert(
                PipelineValidatorUtil.applyDefaults(structured(mongoDb(blank, "orders"))).destination.database.dbName ==
                    MongoDBQueryUtil.resolveQueryDatabase(null, e),
                "'" + blank + "'"
            )
    }

    // ------------------------------------------------------------ helpers

    private def source(rel: String): String =
        new String(
            java.nio.file.Files.readAllBytes(
                Seq(java.nio.file.Paths.get("src/main/scala/" + rel), java.nio.file.Paths.get("datrisserver/src/main/scala/" + rel))
                    .find(java.nio.file.Files.exists(_))
                    .get
            ),
            java.nio.charset.StandardCharsets.UTF_8
        )
}
