package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.api.PipelineAPIController
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.config.TenantInterceptor
import ai.datris.model._
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.mockito.Mockito.{mock, when}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

/** Story: remove the multi-tenant code paths left behind by the retired
  * setting (plans/stories/retire-multi-tenant-dead-code.md). Pins, not new
  * behaviour: every test here passes before the story and must pass,
  * unedited, after it. Each pins the single-tenant arm of a branch the story
  * deletes, where no existing spec already pins it (the existing safety net
  * is listed in the story's tester report). Only entry points whose
  * signatures the story keeps are called, and the environment comes from a
  * shared fixture, so neither Part 1 nor Part 2 has a reason to touch this
  * file.
  *
  * The environment's name ("acme") differs from every database name used,
  * so a test fails if the name of the environment ever stands in for a
  * database the way the removed multi-tenant arm did. */
class SingleTenantPathsPinSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var saved: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        APIKeyValidator.invalidateCache()
    }

    override def afterEach(): Unit = {
        TenantContext.clear()
        UserContext.clear()
        DatrisEnvironment.values = saved
        APIKeyValidator.invalidateCache()
    }

    /** A single-tenant install named "acme": data database "lakehouse",
      * internal database "platform", Postgres default "warehouse". */
    private def env(useApiKeys: Boolean = false): DatrisEnvironment =
        ScopeDenialFixtures
            .auditEnv()
            .copy(
                environment = "acme",
                useApiKeys = useApiKeys,
                useAuditLog = false,
                mongoDbConfig = MongoDBConfig("mongodb://unused/?serverSelectionTimeoutMS=200&connectTimeoutMS=200", "lakehouse", "platform"),
                postgresDatabase = "warehouse"
            )

    private def install(e: DatrisEnvironment): DatrisEnvironment = {
        DatrisEnvironment.values = e
        TenantContext.clear()
        e
    }

    // ------------------------------------------------- MongoDB database naming

    test("MongoReservedNames.dataDatabase is mongodb.database, never the environment name") {
        val e = env()
        assert(MongoReservedNames.dataDatabase(e) == "lakehouse")
        assert(!MongoReservedNames.dataDatabaseIsInternal(e))
        assert(MongoReservedNames.dataDatabase(e.copy(mongoDbConfig =
            MongoDBConfig("mongodb://unused/?serverSelectionTimeoutMS=200&connectTimeoutMS=200", "platform", "platform")
        )) == "platform")
        assert(MongoReservedNames.dataDatabaseIsInternal(e.copy(mongoDbConfig =
            MongoDBConfig("mongodb://unused/?serverSelectionTimeoutMS=200&connectTimeoutMS=200", "platform", "platform")
        )))
        assert(MongoReservedNames.dataDatabase(null) == null)
    }

    // plans/stories/mongo-database-name-delete-vs-load.md moved this pin:
    // deleteDatabase is gone, and a null dbName is no database (no drop, no
    // shared key) instead of the literal "datris". The delete database is
    // the shared key's database (SharedDatasets.keysOf), checked here.
    test("a MongoDB pipeline's delete database is its dbName, none when null, never the environment name") {
        install(env())
        val keepEnv = PipelineAPIController.keepDatasetEnv()
        def mongoKeys(dbName: String): Seq[SharedDatasets.Key] =
            SharedDatasets.keysOf(
                PipelineConfig(name = "p", destination = Destination(database = Database(dbName = dbName, table = "orders", useMongoDB = true))),
                keepEnv
            )
        assert(mongoKeys("crm") == Seq(SharedDatasets.Key("mongodb", "mongodb", Seq("crm", "orders"))))
        assert(mongoKeys(null).isEmpty)
        assert(!mongoKeys("crm").exists(_.parts.contains("acme")))
    }

    // ------------------------------------- dataset identity on pipeline delete

    test("PipelineAPIController.keepDatasetEnv keys Postgres and MongoDB by the pipeline's own database, objects by <environment>-data") {
        install(env())
        val keepEnv = PipelineAPIController.keepDatasetEnv()
        def keys(d: Destination): Seq[SharedDatasets.Key] = SharedDatasets.keysOf(PipelineConfig(name = "p", destination = d), keepEnv)

        assert(
            keys(Destination(database = Database(dbName = "sales", schema = "public", table = "orders", usePostgres = true))) ==
                Seq(SharedDatasets.Key("pgtable", "postgres", Seq("sales", "public", "orders")))
        )
        assert(
            keys(Destination(database = Database(dbName = "crm", table = "orders", useMongoDB = true))) ==
                Seq(SharedDatasets.Key("mongodb", "mongodb", Seq("crm", "orders")))
        )
        // a null dbName is no database (plans/stories/mongo-database-name-delete-vs-load.md moved this pin from "datris")
        assert(keys(Destination(database = Database(dbName = null, table = "orders", useMongoDB = true))).isEmpty)
        val obj = keys(Destination(objectStore = ObjectStore(prefixKey = "landing/orders")))
        assert(obj.size == 1 && obj.head.family == "objectstore" && obj.head.parts.head == "acme-data", obj)
        assert(keepEnv.defaultBucket == "acme-data")
        assert(keepEnv.pgvectorDatabase.isEmpty, "the kept-data env never reads the pgvector secret")
    }

    // ------------------------------------------------ request-time resolution

    private def request(apiKey: String): HttpServletRequest = {
        val r = mock(classOf[HttpServletRequest])
        when(r.getCookies).thenReturn(null)
        when(r.getHeader("x-api-key")).thenReturn(apiKey)
        r
    }

    test("TenantInterceptor routes every request to the one environment, whatever x-api-key is presented") {
        val e = install(env())
        for (k <- Seq(null, "", "acme", "some-other-env", "pin-" + java.util.UUID.randomUUID())) {
            val proceed = new TenantInterceptor().preHandle(request(k), mock(classOf[HttpServletResponse]), null)
            assert(proceed, "key " + k)
            assert(TenantContext.get().isEmpty, "no per-request environment for key " + k)
            assert(DatrisEnvironment.current eq e, "the request runs on the install's environment for key " + k)
            TenantContext.clear()
        }
    }

    // ------------------------------------------------- API key validation

    test("keys off: validate accepts no key and any key, and resolveKey is anonymous full access") {
        install(env(useApiKeys = false))
        APIKeyValidator.validate(null)
        APIKeyValidator.validate("")
        APIKeyValidator.validate("anything")
        for (k <- Seq(null, "", "pin-" + java.util.UUID.randomUUID())) {
            val rk = APIKeyValidator.resolveKey(k)
            assert(rk.label == "anonymous", rk)
            assert(rk.capabilities == Seq(Capability.FullAccess), rk)
            assert(rk.isLegacyFullAccess, rk)
        }
    }

    test("keys on: no key is refused with the missing-key message, by validate and by resolveKey, before any store is read") {
        install(env(useApiKeys = true))
        val v = intercept[DatrisException](APIKeyValidator.validate(null))
        assert(v.getMessage == APIKeyValidator.MissingKeyMessage)
        for (k <- Seq(null, "")) {
            val r = intercept[DatrisException](APIKeyValidator.resolveKey(k))
            assert(r.getMessage == APIKeyValidator.MissingKeyMessage, "key [" + k + "]: " + r.getMessage)
        }
    }

    test("keys on: a signed-in browser user needs no key") {
        install(env(useApiKeys = true))
        UserContext.set(User("alice", "hash", User.RoleAdmin, "", "", ""))
        APIKeyValidator.validate(null)
    }
}
