package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditActor
import ai.datris.config.TenantInterceptor
import ai.datris.model._
import ai.datris.testsupport.GlobalStateFixture
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.mockito.Mockito.{mock, when}
import org.scalatest.Assertions._

import java.io.{PrintWriter, StringWriter}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.collection.JavaConverters._

/** Shared fixtures for the access ledger specs
  * (plans/stories/access-ledger-store-exact-reads.md, story 1 of the access
  * ledger set). No Mongo, no Vault, no Docker: the ledger's collection is a
  * [[FakeIndexCollection]] handed over through `AccessLedger.collectionOverride`,
  * and records go to `AccessLedger.sinkOverride` or `AccessLedger.persistOverride`.
  *
  * Every spec using these mixes in GlobalStateFixture LAST, so the
  * environment, the tenant context and every AccessLedger seam (including
  * the `active` flag `start()` sets) are put back after each test.
  *
  * The seam the specs are written against (none of it exists at 266f7ee3):
  * {{{
  * // ai.datris.model.DatrisEnvironment
  * useAccessLedger: Boolean = true            // USE_ACCESS_LEDGER, on by default (Decision 11)
  * accessLedgerTableName: String = null       // StartupRunner: environment + "-access-ledger"
  * accessLedgerRetentionDays: Int = 0         // ACCESS_LEDGER_RETENTION_DAYS, 0 = never expire
  * accessLedgerStrict: Boolean = false        // ACCESS_LEDGER_STRICT
  *
  * // ai.datris.ledger.AccessLedger
  * def start(): Boolean          // startup: flag off -> false, no collection asked for; else the
  *                               // collection + indexes; any failure -> WARN on a logger under
  *                               // ai.datris.ledger, false, ledger disabled; never throws
  * def enabled: Boolean          // values.useAccessLedger && active
  * def strict: Boolean           // enabled && values.accessLedgerStrict
  * def acceptingWrites: Boolean  // false only under strict at the queue's high-water mark
  * def queueDepth: Int
  * def droppedCount: Long
  * def record(request: HttpServletRequest, access: ResolvedAccess, outcome: String,
  *            durationMs: Option[Long] = None): Boolean   // never throws
  * private[datris] def ensureIndexes(coll: MongoCollection[Document], retentionDays: Int): Unit  // throws on failure
  * @volatile private[datris] var active: Boolean                              // set by start()
  * @volatile private[datris] var collectionOverride: String => MongoCollection[Document] = null
  * @volatile private[datris] var sinkOverride: AccessRecord => Unit = null
  * @volatile private[datris] var persistOverride: AccessRecord => Unit = null
  * @volatile private[datris] var acceptingWritesOverride: java.lang.Boolean = null
  * @volatile private[datris] var retryDelayMsOverride: Long = -1L
  * writer thread name: "access-ledger-writer"
  * }}}
  */
object LedgerFixtures {

    val Table = "test-access-ledger"
    val WriterThread = "access-ledger-writer"

    /** The environment as a unit spec builds it: no access-ledger field
      * passed, so every ledger setting is its default. */
    def baseEnv(auditOn: Boolean = false, auditStrict: Boolean = false): DatrisEnvironment = DatrisEnvironment(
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
        mongoDbConfig = MongoDBConfig("mongodb://unused/?serverSelectionTimeoutMS=200&connectTimeoutMS=200", "datris", "datris"),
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
        useAuditLog = auditOn,
        auditLogTableName = "test-audit-log",
        auditLogEmitLogLine = false,
        auditLogStrict = auditStrict
    )

    def env(on: Boolean = true, strict: Boolean = false, retentionDays: Int = 0, auditOn: Boolean = false, auditStrict: Boolean = false): DatrisEnvironment =
        baseEnv(auditOn, auditStrict).copy(
            useAccessLedger = on,
            accessLedgerTableName = Table,
            accessLedgerStrict = strict,
            accessLedgerRetentionDays = retentionDays
        )

    /** Installs `e` and starts the ledger on a fake collection that accepts
      * its indexes. Call inside a GlobalStateFixture suite. */
    def activate(e: DatrisEnvironment, coll: FakeIndexCollection = new FakeIndexCollection(Table)): FakeIndexCollection = {
        GlobalStateFixture.installEnv(e)
        AccessLedger.collectionOverride = (_: String) => coll.collection
        assert(AccessLedger.start(), "the ledger starts on a store that accepts its collection and indexes")
        assert(AccessLedger.enabled)
        coll
    }

    def key(label: String, keyId: String = null): ResolvedKey =
        ResolvedKey(None, label, Nil, isLegacyFullAccess = false, keyId = Option(keyId))

    /** A request the way the controllers see it: method, URI, the identity
      * headers the MCP server sends, and the ResolvedKey TenantInterceptor
      * attaches. Anything not stubbed answers null. */
    def request(
        method: String,
        uri: String,
        headers: Map[String, String] = Map.empty,
        key: ResolvedKey = null
    ): HttpServletRequest = {
        val r = mock(classOf[HttpServletRequest])
        when(r.getMethod).thenReturn(method)
        when(r.getRequestURI).thenReturn(uri)
        when(r.getContextPath).thenReturn("")
        headers.foreach { case (k, v) => when(r.getHeader(k)).thenReturn(v) }
        if (key != null) when(r.getAttribute(TenantInterceptor.ResolvedKeyAttr)).thenAnswer((_: org.mockito.invocation.InvocationOnMock) => key)
        r
    }

    def objectStoreRequest(headers: Map[String, String] = Map.empty, key: ResolvedKey = LedgerFixtures.key("agent-one", "kid-1")): HttpServletRequest =
        request("POST", "/api/v1/query/objectstore", headers, key)

    val IdentityHeaders: Map[String, String] = Map(AuditActor.HeaderAgentSession -> "session-42", AuditActor.HeaderReason -> "weekly check")

    def response(): (HttpServletResponse, StringWriter) = {
        val body = new StringWriter()
        val r = mock(classOf[HttpServletResponse])
        when(r.getWriter).thenReturn(new PrintWriter(body, true))
        (r, body)
    }

    // ---------------------------------------------------------------- configs

    private val chunking = ChunkingConfig()

    def objectStorePipeline(name: String, catalog: String = "Sales", prefix: String = null): PipelineConfig =
        PipelineConfig(name = name, catalog = catalog, destination = Destination(objectStore = ObjectStore(prefixKey = prefix, fileFormat = "parquet")))

    def warehousePipeline(name: String, engine: String, catalog: String = "Sales"): PipelineConfig = {
        val db = engine match {
            case "snowflake" => Database(dbName = "ANALYTICS", schema = "PUBLIC", table = name.toUpperCase, useSnowflake = true, credentialsSecret = "sf")
            case "sqlserver" => Database(dbName = "sales", schema = "dbo", table = name, useSqlServer = true, credentialsSecret = "ms")
            case "databricks" => Database(dbName = "main", schema = "default", table = name, useDatabricks = true, credentialsSecret = "dbx")
        }
        PipelineConfig(name = name, catalog = catalog, destination = Destination(database = db))
    }

    def qdrantPipeline(name: String, collection: String, catalog: String = "Sales"): PipelineConfig =
        PipelineConfig(name = name, catalog = catalog, destination = Destination(qdrant = QdrantConfig(collection, chunking, null, null, null)))

    def pgvectorPipeline(name: String, table: String, schema: String, catalog: String = "Sales"): PipelineConfig =
        PipelineConfig(name = name, catalog = catalog, destination = Destination(pgvector = PGVectorConfig(table, schema, chunking, null, null, null)))

    def postgresPipeline(name: String, catalog: String = "Sales"): PipelineConfig =
        PipelineConfig(
            name = name,
            catalog = catalog,
            destination = Destination(database = Database(dbName = "datris", schema = "public", table = name, usePostgres = true))
        )

    // ---------------------------------------------------------------- sources

    def repoRoot: Path = {
        var p = Paths.get("").toAbsolutePath
        while (p != null && !Files.isRegularFile(p.resolve("docker-compose.yml"))) p = p.getParent
        assert(p != null, "could not locate the repository root from " + Paths.get("").toAbsolutePath)
        p
    }

    def mainScala: Path = repoRoot.resolve("datrisserver/src/main/scala/ai/datris")

    def read(p: Path): String = new String(Files.readAllBytes(p), StandardCharsets.UTF_8)

    def jsonKeys(o: com.google.gson.JsonObject): Set[String] = o.keySet().asScala.toSet
}
