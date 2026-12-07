package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditActorInfo
import ai.datris.config.{ChatAuthorityFixtures, ReplayScopeFixtures}
import ai.datris.model.{AIConfig, User}
import ai.datris.policy.{PendingAction, PendingActionIO}
import ai.datris.util.DoctorService._
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

/** Each doctor check against a fake probe: the rule that fires, the status it
  * fires at, and the remediation text an operator will actually see. */
class DoctorServiceSpec extends AnyFunSuite {

    private val slots = Slots("oss/ai-primary", "oss/codegen", "oss/embedding")

    private val GB: Long = 1024L * 1024L * 1024L
    private val MB: Long = 1024L * 1024L

    private val goodPrimary =
        Map("provider" -> "anthropic", "endpoint" -> "https://api.anthropic.com/v1/messages", "model" -> "claude-fable-5-1", "apiKey" -> "sk-ant")
    private val goodCodegen =
        Map("provider" -> "anthropic", "endpoint" -> "https://api.anthropic.com/v1/messages", "model" -> "claude-opus-5", "apiKey" -> "sk-ant")
    private val teiEmbedding = Map("provider" -> "tei", "endpoint" -> "http://tei:80/v1/embeddings", "model" -> "bge-m3")

    /** A probe where everything is healthy; tests override one field. */
    class FakeProbes(
        var lookup: Option[Map[String, String]] = Some(Map("ttl" -> "315000000", "period" -> "315360000")),
        var secrets: Map[String, Map[String, String]] = Map("oss/ai-primary" -> goodPrimary, "oss/codegen" -> goodCodegen, "oss/embedding" -> teiEmbedding),
        var classes: Set[String] = Set.empty,
        var pipelines: List[(String, String)] = Nil,
        var http: Map[String, (Int, String)] = Map(
            "http://tei:80/health" -> (200, "{}"),
            "http://tei:80/info" -> (200, "{\"model_id\":\"BAAI/bge-m3\"}")
        ),
        var disk: Map[String, (Long, Long)] = Map("/srv" -> (100L, 50L)),
        var chat: Seq[(String, AIConfig)] = Nil,
        var chatResponses: Map[String, (Int, String)] = Map.empty,
        var keyStoreResolves: Boolean = false,
        var overrides: List[(String, String, String)] = Nil,
        // Phase 5 (plans/stories/streaming-pipeline-phase5.md): the staging area.
        var staging: StagingAreaState = StagingAreaState("/tmp/datris-staging", exists = true, writable = true, usableBytes = 10L * GB),
        var orphans: (List[String], Long) = (Nil, 0L),
        // Field protection 8: (tap, secret, stored _type) for taps with a secret.
        var tapRefs: List[(String, String, Option[String])] = Nil,
        // Field protection 9: any source field in any pipeline carries `protect`.
        var protects: Boolean = false,
        // Governance controls (plans/stories/governance-controls-production-preset.md):
        // the four flags keyed by their .env variable names.
        var governance: Map[String, Boolean] = Map(
            "USE_USER_AUTH" -> true,
            "USE_API_KEYS" -> true,
            "USE_AUDIT_LOG" -> true,
            "USE_AGENT_POLICY" -> true
        ),
        // CodeGen script isolation (plans/stories/codegen-script-isolation.md):
        // USE_CODEGEN_RUNNER, and CodeGenRunner.health() when it is on.
        var codegenEnabled: Boolean = true,
        var codegenHealth: Either[String, Unit] = Right(()),
        // Runner overload protection (plans/stories/runner-overload-protection.md):
        // USE_TAP_RUNNER, GET TAP_RUNNER_URL/health as (active, maxConcurrent), and
        // (waited, rejected, maxQueuedMs) over the last `hours` of TapRunLog rows.
        var tapRunnerOn: Boolean = true,
        var tapHealth: Either[String, (Int, Int)] = Right((0, 4)),
        var runnerWaits: (Int, Int, Long) = (0, 0, 0L)
    ) extends Probes {
        override def tapRunnerEnabled(): Boolean = tapRunnerOn
        override def tapRunnerHealth(): Either[String, (Int, Int)] = tapHealth
        override def recentRunnerWaits(hours: Int): (Int, Int, Long) = runnerWaits
        override def codegenRunnerEnabled(): Boolean = codegenEnabled
        override def codegenRunnerHealth(): Either[String, Unit] = codegenHealth
        override def anyPipelineProtects(): Boolean = protects
        override def governanceControls(): Map[String, Boolean] = governance
        def tapSecretRefs(): List[(String, String, Option[String])] = tapRefs
        def stagingArea(): StagingAreaState = staging
        def stagingOrphans(): (List[String], Long) = orphans
        def vaultLookupSelf(): Option[Map[String, String]] = lookup
        def secret(name: String): Option[Map[String, String]] = secrets.get(name)
        def apiKeyResolves(provider: String, rawKey: String): Boolean = keyStoreResolves
        def classPresent(className: String): Boolean = classes.contains(className)
        def pipelineSources(): List[(String, String)] = pipelines

        /** (pipelineName, provider, destinationBucketOverride) for objectStore pipelines with an override. */
        def objectStoreBucketOverrides(): List[(String, String, String)] = overrides
        def httpGet(url: String, timeoutMs: Int): (Int, String) =
            http.getOrElse(url, throw new java.net.ConnectException("Connection refused: " + url))
        def diskUsage(path: String): Option[(Long, Long)] = disk.get(path)
        def envSeen(names: Seq[String]): Map[String, Boolean] = names.map(n => n -> (n == "DATRIS_ENV")).toMap
        def chatSlots(): Seq[(String, AIConfig)] = chat
        def probeChat(config: AIConfig, timeoutMs: Int): (Int, String) =
            chatResponses.getOrElse(config.model, throw new java.net.SocketTimeoutException("read timed out"))
        def probeEmbedding(provider: String, endpoint: String, model: String, apiKey: String, timeoutMs: Int): (Int, String) = (200, "{}")
    }

    // 1. vault.token_ttl
    test("vault.token_ttl: 10y period with 28d ttl is the clamp — warn") {
        val r = new VaultTokenTtlCheck(new FakeProbes(lookup = Some(Map("ttl" -> "2419200", "period" -> "315360000")))).run()
        assert(r.status == "warn")
        assert(r.detail.contains("clamped"))
        assert(r.remediation.contains("max_lease_ttl"))
        assert(r.remediation.contains("--force-recreate vault"))
    }

    test("vault.token_ttl: a token freshly clamped to Vault's 768h default ceiling is a warn") {
        val r = new VaultTokenTtlCheck(new FakeProbes(lookup = Some(Map("ttl" -> "2764800", "period" -> "315360000")))).run()
        assert(r.status == "warn")
        assert(r.detail.contains("clamped"))
    }

    test("vault.token_ttl: under seven days is an error") {
        val r = new VaultTokenTtlCheck(new FakeProbes(lookup = Some(Map("ttl" -> "300000", "period" -> "315360000")))).run()
        assert(r.status == "error")
        assert(r.detail.contains("expires in 3d"))
    }

    test("vault.token_ttl: ttl spanning the period is ok; no lookup is a skip; root token has no expiry") {
        assert(new VaultTokenTtlCheck(new FakeProbes()).run().status == "ok")
        assert(new VaultTokenTtlCheck(new FakeProbes(lookup = None)).run().status == "skip")
        val root = new VaultTokenTtlCheck(new FakeProbes(lookup = Some(Map("ttl" -> "0", "period" -> "0")))).run()
        assert(root.status == "ok" && root.detail.contains("no expiry"))
    }

    // 2. vault.ai_slots
    test("vault.ai_slots: missing oss/codegen is an error naming the vault kv put fix") {
        val p = new FakeProbes()
        p.secrets = p.secrets - "oss/codegen"
        val r = new VaultAiSlotsCheck(p, slots).run()
        assert(r.status == "error")
        assert(r.detail.contains("oss/codegen"))
        assert(r.remediation.contains("vault kv put secret/oss/codegen"))
    }

    test("vault.ai_slots: present but empty model names the field") {
        val p = new FakeProbes()
        p.secrets = p.secrets + ("oss/codegen" -> (goodCodegen + ("model" -> "")))
        val r = new VaultAiSlotsCheck(p, slots).run()
        assert(r.status == "error")
        assert(r.detail.contains("'model'"))
        assert(r.detail.contains("oss/codegen"))
    }

    test("vault.ai_slots: keyless providers and a key resolved from the shared store are fine") {
        val p = new FakeProbes()
        p.secrets = p.secrets + ("oss/ai-primary" -> (goodPrimary - "apiKey"))
        assert(new VaultAiSlotsCheck(p, slots).run().status == "error")
        p.keyStoreResolves = true
        val r = new VaultAiSlotsCheck(p, slots).run()
        assert(r.status == "ok", r.detail)
        assert(r.detail.contains("embedding (tei/bge-m3)"))
    }

    // 3. jdbc.mssql_driver
    test("jdbc.mssql_driver: absent driver is ok until a pipeline uses type: mssql") {
        val p = new FakeProbes()
        assert(new JdbcMssqlDriverCheck(p).run().status == "ok")
        p.pipelines = List(("orders", "postgres"), ("legacy_erp", "mssql"))
        val r = new JdbcMssqlDriverCheck(p).run()
        assert(r.status == "error")
        assert(r.detail.contains("legacy_erp"))
        assert(!r.detail.contains("orders"))
        p.classes = Set("com.microsoft.sqlserver.jdbc.SQLServerDriver")
        assert(new JdbcMssqlDriverCheck(p).run().status == "ok")
    }

    // 3b. objectstore.bucket_overrides (story: objectstore-bucket-allowlist)
    // Seams pinned: Probes.objectStoreBucketOverrides(): List[(pipeline, provider, bucket)],
    // class ObjectStoreBucketOverrideCheck(probes) with id "objectstore.bucket_overrides"
    // and startupSafe = true, reading the same allowlist as the validator via the
    // `datris.objectStoreBucketAllowlist` system property (twin of
    // DATRIS_OBJECTSTORE_BUCKET_ALLOWLIST), set/cleared here with try/finally.

    private val allowlistVariable = "DATRIS_OBJECTSTORE_BUCKET_ALLOWLIST"

    private def withBucketAllowlist[A](value: Option[String])(body: => A): A = {
        val key = "datris.objectStoreBucketAllowlist"
        val previous = sys.props.get(key)
        value match {
            case Some(v) => sys.props(key) = v
            case None => sys.props -= key
        }
        try body
        finally previous match {
                case Some(v) => sys.props(key) = v
                case None => sys.props -= key
            }
    }

    test("objectstore.bucket_overrides: id and startupSafe are pinned") {
        val c = new ObjectStoreBucketOverrideCheck(new FakeProbes())
        assert(c.id == "objectstore.bucket_overrides")
        assert(c.startupSafe)
    }

    test("objectstore.bucket_overrides: no minio overrides is a skip, allowlist set or not") {
        withBucketAllowlist(None) {
            assert(new ObjectStoreBucketOverrideCheck(new FakeProbes()).run().status == "skip")
            val s3Only = new FakeProbes(overrides = List(("customer", "s3", "customer-owned-bucket")))
            assert(new ObjectStoreBucketOverrideCheck(s3Only).run().status == "skip", "provider=s3 overrides are exempt")
        }
        withBucketAllowlist(Some("team-a")) {
            assert(new ObjectStoreBucketOverrideCheck(new FakeProbes()).run().status == "skip")
        }
    }

    test("objectstore.bucket_overrides: allowlist unset with minio overrides warns, naming the pipelines and the variable") {
        withBucketAllowlist(None) {
            val p = new FakeProbes(overrides = List(("orders", "minio", "team-a"), ("events", "minio", "team-b"), ("customer", "s3", "customer-owned-bucket")))
            val r = new ObjectStoreBucketOverrideCheck(p).run()
            assert(r.status == "warn", r.detail)
            assert(r.detail.contains("orders") && r.detail.contains("events"), r.detail)
            assert(!r.detail.contains("customer"), "provider=s3 pipelines must not be listed: " + r.detail)
            assert(r.remediation.contains(allowlistVariable), r.remediation)
        }
    }

    test("objectstore.bucket_overrides: allowlist set and every minio override listed is ok") {
        withBucketAllowlist(Some("team-a,team-b")) {
            val p = new FakeProbes(overrides = List(("orders", "minio", "team-a"), ("events", "minio", "team-b"), ("customer", "s3", "not-listed")))
            val r = new ObjectStoreBucketOverrideCheck(p).run()
            assert(r.status == "ok", r.detail)
        }
    }

    test("objectstore.bucket_overrides: allowlist set and a stored minio override outside it is an error naming the pipeline and bucket") {
        withBucketAllowlist(Some("team-a")) {
            val p = new FakeProbes(overrides = List(("orders", "minio", "team-a"), ("rogue", "minio", "other-env-data")))
            val r = new ObjectStoreBucketOverrideCheck(p).run()
            assert(r.status == "error", r.detail)
            assert(r.detail.contains("rogue") && r.detail.contains("other-env-data"), r.detail)
            assert(!r.detail.contains("orders"), "compliant pipelines must not be flagged: " + r.detail)
            assert(r.remediation.contains(allowlistVariable), r.remediation)
        }
    }

    // 4. ai.embedding_model
    test("ai.embedding_model: TEI serving the configured model is ok; a different model is an error") {
        val p = new FakeProbes()
        assert(new AiEmbeddingModelCheck(p, slots).run().status == "ok")
        p.http = p.http + ("http://tei:80/info" -> (200, "{\"model_id\":\"BAAI/bge-large-en\"}"))
        val r = new AiEmbeddingModelCheck(p, slots).run()
        assert(r.status == "error")
        assert(r.detail.contains("serving `BAAI/bge-large-en`"))
        assert(r.detail.contains("`bge-m3`"))
    }

    test("ai.embedding_model: Ollama without the model pulled is an error with the pull command") {
        val p = new FakeProbes()
        p.secrets = p.secrets + ("oss/embedding" -> Map("provider" -> "ollama", "endpoint" -> "http://ollama:11434/v1/embeddings", "model" -> "bge-m3"))
        p.http = Map("http://ollama:11434/api/tags" -> (200, "{\"models\":[{\"name\":\"llama3:latest\"}]}"))
        val r = new AiEmbeddingModelCheck(p, slots).run()
        assert(r.status == "error")
        assert(r.remediation == "docker compose exec ollama ollama pull bge-m3")
        p.http = Map("http://ollama:11434/api/tags" -> (200, "{\"models\":[{\"name\":\"bge-m3:latest\"}]}"))
        assert(new AiEmbeddingModelCheck(p, slots).run().status == "ok")
    }

    test("ai.embedding_model: unreachable service is an error on demand but a skip at startup") {
        val p = new FakeProbes(http = Map.empty)
        assert(new AiEmbeddingModelCheck(p, slots).run().status == "error")
        assert(new AiEmbeddingModelCheck(p, slots, startup = true).run().status == "skip")
    }

    // 5. disk.usage
    test("disk.usage: 84% ok, 85% warn, 95% error") {
        def at(pct: Long) = new DiskUsageCheck(new FakeProbes(disk = Map("/srv" -> (100L, 100L - pct))), Seq("/srv")).run()
        assert(at(84).status == "ok")
        assert(at(85).status == "warn")
        assert(at(95).status == "error")
        assert(at(85).detail.contains("85% used"))
    }

    // 5b. staging.area / staging.orphans (plans/stories/streaming-pipeline-phase5.md, Steps 7-8)
    //
    // Seams pinned:
    //   case class StagingAreaState(root: String, exists: Boolean, writable: Boolean, usableBytes: Long)   // in object DoctorService
    //   Probes.stagingArea(): StagingAreaState        — root exists? write+delete probe ok? usable bytes on its file store
    //   Probes.stagingOrphans(): (List[String], Long) — run-dir names older than StagingArea.SweepAge (not _multipart/_unscoped), total bytes
    //   class StagingAreaCheck(probes, budgetMB: Int) extends Check   id "staging.area",    startupSafe = true
    //       error: root missing / unwritable / < 1 GB free; warn: free < budgetMB (0 = unlimited never warns); else ok
    //       remediation names DATRIS_TEMP_DIR, the datris-staging volume and PIPELINE_MAX_PAYLOAD_MB
    //   class StagingOrphansCheck(probes) extends Check                id "staging.orphans", startupSafe = true
    //       ok at 0 dirs; warn when any; error when bytes >= 1 GB; detail carries the count; remediation = restart (boot sweep) or remove
    //   StagingArea.MultipartDir = "_multipart"; ensureRoot() creates it; sweepOlderThan skips it; orphanScan(maxAge): (List[Path], Long)

    test("staging.area: ids and startupSafe are pinned") {
        val p = new FakeProbes()
        assert(new StagingAreaCheck(p, 4096).id == "staging.area")
        assert(new StagingAreaCheck(p, 4096).startupSafe)
        assert(new StagingOrphansCheck(p).id == "staging.orphans")
        assert(new StagingOrphansCheck(p).startupSafe)
    }

    test("staging.area: writable with room for one run is ok and reports the free space") {
        val r = new StagingAreaCheck(new FakeProbes(), 4096).run()
        assert(r.status == "ok", r.detail)
        assert(r.detail.contains("/tmp/datris-staging"))
        assert(r.detail.contains("10.0 GB"), "free space is reported: " + r.detail)
    }

    test("staging.area: free space under the resolved payload budget is a warn naming both") {
        val p = new FakeProbes(staging = StagingAreaState("/tmp/datris-staging", exists = true, writable = true, usableBytes = 3L * GB))
        val r = new StagingAreaCheck(p, 4096).run()
        assert(r.status == "warn", r.detail)
        assert(r.detail.contains("4096"), "the budget the run may need: " + r.detail)
        assert(r.remediation.contains("PIPELINE_MAX_PAYLOAD_MB"), r.remediation)
        assert(r.remediation.contains("DATRIS_TEMP_DIR"), r.remediation)
        assert(r.remediation.contains("datris-staging"), r.remediation)
        // An unlimited budget (0) cannot be "under" the free space.
        assert(new StagingAreaCheck(p, 0).run().status == "ok")
        // Exactly the budget is not under it.
        p.staging = p.staging.copy(usableBytes = 4096L * MB)
        assert(new StagingAreaCheck(p, 4096).run().status == "ok")
    }

    test("staging.area: less than 1 GB free is an error even when the budget is small") {
        val p = new FakeProbes(staging = StagingAreaState("/tmp/datris-staging", exists = true, writable = true, usableBytes = 900L * MB))
        val r = new StagingAreaCheck(p, 100).run()
        assert(r.status == "error", r.detail)
        assert(r.remediation.contains("DATRIS_TEMP_DIR"), r.remediation)
    }

    test("staging.area: a missing root or a failed write probe is an error whose remediation names DATRIS_TEMP_DIR and the volume") {
        val missing = new FakeProbes(staging = StagingAreaState("/srv/staging", exists = false, writable = false, usableBytes = 0L))
        val m = new StagingAreaCheck(missing, 4096).run()
        assert(m.status == "error", m.detail)
        assert(m.detail.contains("/srv/staging"), m.detail)
        assert(m.remediation.contains("DATRIS_TEMP_DIR"), m.remediation)
        assert(m.remediation.contains("datris-staging"), m.remediation)

        val readOnly = new FakeProbes(staging = StagingAreaState("/srv/staging", exists = true, writable = false, usableBytes = 50L * GB))
        val u = new StagingAreaCheck(readOnly, 4096).run()
        assert(u.status == "error", "unwritable with plenty of space is still an error: " + u.detail)
        assert(u.remediation.contains("DATRIS_TEMP_DIR"), u.remediation)
    }

    test("staging.orphans: ok at 0, warn at 2 dirs with the count, error at >= 1 GB") {
        assert(new StagingOrphansCheck(new FakeProbes()).run().status == "ok")

        val two = new FakeProbes(orphans = (List("a1b2c3d4-run", "e5f6a7b8-run"), 12L * MB))
        val w = new StagingOrphansCheck(two).run()
        assert(w.status == "warn", w.detail)
        assert(w.detail.contains("2"), "count in detail: " + w.detail)
        assert(w.detail.contains("a1b2c3d4-run"), "the directories are named so an operator can find them: " + w.detail)
        assert(w.remediation.nonEmpty)
        assert(w.remediation.toLowerCase.contains("restart") || w.remediation.toLowerCase.contains("remove"), w.remediation)

        val big = new FakeProbes(orphans = (List("a1b2c3d4-run"), 1L * GB))
        assert(new StagingOrphansCheck(big).run().status == "error")
        val justUnder = new FakeProbes(orphans = (List("a1b2c3d4-run"), 1L * GB - 1L))
        assert(new StagingOrphansCheck(justUnder).run().status == "warn")
    }

    /** A per-thread environment whose staging root is a private temp dir, for the live StagingArea seams. */
    private def stagingEnv(root: java.nio.file.Path): ai.datris.model.DatrisEnvironment = ai.datris.model.DatrisEnvironment(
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
        tempDir = root.toString
    )

    private def touchOld(p: java.nio.file.Path, ageHours: Long): Unit = {
        java.nio.file.Files.createDirectories(p.getParent)
        java.nio.file.Files.write(p, Array.fill[Byte](1024)(1))
        val old = java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - ageHours * 3600L * 1000L)
        java.nio.file.Files.setLastModifiedTime(p, old)
        java.nio.file.Files.setLastModifiedTime(p.getParent, old)
    }

    test("staging.orphans: orphanScan finds run dirs older than the sweep age with their bytes and skips _multipart and _unscoped") {
        import java.nio.file.Files
        val root = Files.createTempDirectory("doctor-staging-orphans")
        ai.datris.model.TenantContext.set(stagingEnv(root))
        try {
            assert(StagingArea.MultipartDir == "_multipart")
            StagingArea.ensureRoot()
            assert(Files.isDirectory(root.resolve("_multipart")), "ensureRoot creates the multipart spool dir at boot")

            touchOld(root.resolve("_multipart").resolve("upload_123.tmp"), 48)
            touchOld(root.resolve("_unscoped").resolve("data-1.csv"), 48)
            touchOld(root.resolve("old-run-1").resolve("notifier-1.csv"), 48)
            touchOld(root.resolve("old-run-2").resolve("notifier-2.csv"), 30)
            touchOld(root.resolve("fresh-run").resolve("notifier-3.csv"), 1)

            val (dirs, bytes) = StagingArea.orphanScan(StagingArea.SweepAge)
            assert(dirs.map(_.getFileName.toString).sorted == List("old-run-1", "old-run-2"), s"got $dirs")
            assert(bytes == 2048L, s"total bytes of the orphaned run dirs, got $bytes")

            // The boot sweep still reclaims the old run dirs but never touches the multipart spool.
            StagingArea.sweepOlderThan(StagingArea.SweepAge)
            assert(Files.exists(root.resolve("_multipart").resolve("upload_123.tmp")), "the sweep skips _multipart")
            assert(!Files.exists(root.resolve("old-run-1")), "old run dirs are swept")
            assert(Files.exists(root.resolve("fresh-run").resolve("notifier-3.csv")))
            val (after, afterBytes) = StagingArea.orphanScan(StagingArea.SweepAge)
            assert(after.isEmpty && afterBytes == 0L)
        } finally ai.datris.model.TenantContext.clear()
    }

    // version.skew
    test("version.skew: same major.minor ok, patch drift ok, minor drift warn, unknown warn") {
        assert(new VersionSkewCheck("1.28.2", Map.empty).run().status == "ok")
        assert(new VersionSkewCheck("1.28.2", Map("cli" -> "1.28.1")).run().status == "ok")
        val r = new VersionSkewCheck("1.28.2", Map("cli" -> "1.28.2", "mcp" -> "1.27.0")).run()
        assert(r.status == "warn")
        assert(r.detail.contains("mcp differ"))
        val u = new VersionSkewCheck("1.28.2", Map("ui" -> "unknown")).run()
        assert(u.status == "warn")
        assert(u.detail.contains("ui version unknown"))
    }

    // ai.model_reachable (opt-in)
    test("ai.model_reachable: 404 is a model error, 401 a key error, timeout a warn, 200 ok") {
        val cfg = AIConfig("anthropic", "https://api.anthropic.com/v1/messages", "claude-fable-5-1", "k")
        val p = new FakeProbes(chat = Seq(("ai-primary", cfg)), chatResponses = Map("claude-fable-5-1" -> (404, "model not found")))
        val notFound = new AiModelReachableCheck(p, slots).run()
        assert(notFound.status == "error")
        assert(notFound.detail.contains("model not found"))
        p.chatResponses = Map("claude-fable-5-1" -> (401, "invalid x-api-key"))
        assert(new AiModelReachableCheck(p, slots).run().detail.contains("rejected the API key"))
        p.chatResponses = Map.empty
        val timeout = new AiModelReachableCheck(p, slots).run()
        assert(timeout.status == "warn")
        assert(timeout.detail.contains("no response within 10s"))
        p.chatResponses = Map("claude-fable-5-1" -> (200, "{}"))
        assert(new AiModelReachableCheck(p, slots).run().status == "ok")
    }

    // 6. runStartup with a throwing check
    test("runOne: a check that throws becomes an error row, not a failed report") {
        val boom = new Check {
            val id = "test.boom"
            val startupSafe = true
            def run(): CheckResult = throw new IllegalStateException("kaboom")
        }
        val r = DoctorService.runOne(boom)
        assert(r.status == "error")
        assert(r.detail.contains("kaboom"))
    }

    test("runStartup: never runs the opt-in AI probe and survives a probe that throws") {
        val p = new FakeProbes(chat = Seq(("ai-primary", AIConfig("anthropic", "e", "m", "k")))) {
            override def diskUsage(path: String): Option[(Long, Long)] = throw new RuntimeException("disk exploded")
        }
        val results = DoctorService.runStartup(p, slots, "1.28.2")
        assert(results.nonEmpty)
        assert(!results.exists(_.id == "ai.model_reachable"))
        assert(results.find(_.id == "disk.usage").exists(_.status == "error"))
    }

    // 7. report shape
    test("run: full mode includes every non-opt-in check, quick mode only the startup subset, ?probes=ai adds the AI probe") {
        val p = new FakeProbes()
        val full = DoctorService.run("full", Set.empty, Map("cli" -> "1.28.2"), p, slots, "1.28.2")
        // Phase 5: both staging checks are registered (position not pinned) and
        // run at boot; the pre-existing order is unchanged around them.
        assert(full.checks.map(_.id).contains("staging.area"), full.checks.map(_.id).toString)
        assert(full.checks.map(_.id).contains("staging.orphans"), full.checks.map(_.id).toString)
        val quickIds = DoctorService.run("quick", Set.empty, Map.empty, p, slots, "1.28.2").checks.map(_.id)
        assert(quickIds.contains("staging.area") && quickIds.contains("staging.orphans"), "startup-safe: " + quickIds)
        // codegen-script-isolation: registered and startup-safe; position not pinned.
        assert(full.checks.map(_.id).contains("codegen.isolation"), full.checks.map(_.id).toString)
        assert(quickIds.contains("codegen.isolation"), "startup-safe: " + quickIds)
        // strict-evidence-mode: registered and startup-safe; position not pinned.
        assert(quickIds.contains("audit.strict") && quickIds.contains("provenance.strict"), "startup-safe: " + quickIds)
        assert(full.checks.map(_.id).filterNot(Set(
            "staging.area",
            "staging.orphans",
            "tap.secret_scope",
            // plans/stories/tap-runs-hold-owner-scope.md: position pinned by the tap.owner_scope tests below.
            "tap.owner_scope",
            // plans/stories/tap-save-references-in-scope.md: position pinned in TapReferenceScanSpec.
            "tap.references",
            "keys.inert_scopes",
            // plans/stories/approval-by-restricted-approver-holds-requester-scope.md: position pinned by the approvals.restricted_approver tests below.
            "approvals.restricted_approver",
            "ai.sample_values",
            "codegen.isolation",
            "runner.concurrency",
            "audit.strict",
            "provenance.strict",
            "env.label"
        )) == Seq(
            "vault.token_ttl",
            "vault.ai_slots",
            "jdbc.mssql_driver",
            "objectstore.bucket_overrides",
            "ai.embedding_model",
            "disk.usage",
            "governance.controls",
            "version.skew",
            "env.seen"
        ))
        val withAi = DoctorService.run("full", Set("ai"), Map.empty, p, slots, "1.28.2")
        assert(withAi.checks.map(_.id).contains("ai.model_reachable"))
        val quick = DoctorService.run("quick", Set.empty, Map.empty, p, slots, "1.28.2")
        assert(quick.mode == "quick")
        assert(quick.checks.forall(_.id != "ai.model_reachable"))
        val json = full.toJson
        assert(json.contains("\"doctorVersion\":1"))
        assert(json.contains("\"surface\":{\"server\":\"1.28.2\",\"cli\":\"1.28.2\"}"))
        assert(json.contains("\"summary\":{\"ok\":"))
        assert(!json.contains("sk-ant"), "secret values must never appear in the report")
    }

    // env.seen — plans/stories/tap-run-timeout.md: both tap timeout knobs are
    // .env-settable, so doctor has to show whether they reached the container.
    test("env.seen: both tap timeout variables are probed and reported as seen when set") {
        val probes = new FakeProbes() {
            override def envSeen(names: Seq[String]): Map[String, Boolean] =
                names.map(n => n -> (n == "DATRIS_ENV" || n.startsWith("TAP_"))).toMap
        }
        val check = new EnvSeenCheck(probes)
        assert(check.names.contains("TAP_SCRIPT_TIMEOUT_SECONDS"), "doctor must probe the test ceiling variable")
        assert(check.names.contains("TAP_RUN_TIMEOUT_SECONDS"), "doctor must probe the run ceiling variable")
        val r = check.run()
        assert(r.status == "ok")
        assert(r.detail.contains("TAP_SCRIPT_TIMEOUT_SECONDS"), r.detail)
        assert(r.detail.contains("TAP_RUN_TIMEOUT_SECONDS"), r.detail)
        assert(!r.detail.contains("unset: TAP_"), "both were set: " + r.detail)
    }

    // tap.secret_scope — plans/stories/field-protection-8-tap-secret-scope.md.
    // Pinned: check id "tap.secret_scope", startupSafe = true, registered in
    // DoctorService.checks (position not pinned; found by id so the class name
    // is free), reading Probes.tapSecretRefs(): List[(tap, secret, Option[_type])]
    // and SecretNames.tapScopeEnforced (system property `datris.tapSecretScope`,
    // set/cleared here with try/finally).

    private def withTapScope[A](value: Option[String])(body: => A): A = {
        val key = "datris.tapSecretScope"
        val previous = sys.props.get(key)
        value match {
            case Some(v) => sys.props(key) = v
            case None => sys.props -= key
        }
        try body
        finally previous match {
                case Some(v) => sys.props(key) = v
                case None => sys.props -= key
            }
    }

    private def tapScopeCheck(p: FakeProbes): Check = {
        val all = DoctorService.checks(p, slots, "1.28.2", Map.empty)
        all.find(_.id == "tap.secret_scope").getOrElse(fail("no tap.secret_scope check in " + all.map(_.id)))
    }

    private val offendingRefs = List(
        ("weather", "weather-api", Some("tap")),
        ("leaky", "ai-primary", Some("ai-provider")),
        ("legacy", "databricks", None)
    )

    test("tap-secret-scope is ok with no offenders") {
        withTapScope(Some("tap")) {
            val c = tapScopeCheck(new FakeProbes())
            assert(c.startupSafe)
            assert(c.run().status == "ok")
            val onlyTap = new FakeProbes(tapRefs = List(("weather", "weather-api", Some("tap"))))
            assert(tapScopeCheck(onlyTap).run().status == "ok")
            val quickIds = DoctorService.run("quick", Set.empty, Map.empty, new FakeProbes(), slots, "1.28.2").checks.map(_.id)
            assert(quickIds.contains("tap.secret_scope"), "startup-safe: " + quickIds)
        }
    }

    test("tap-secret-scope is an error listing offenders when enforced") {
        withTapScope(Some("tap")) {
            val r = tapScopeCheck(new FakeProbes(tapRefs = offendingRefs)).run()
            assert(r.status == "error", r.detail)
            assert(r.detail.contains("leaky") && r.detail.contains("ai-primary"), r.detail)
            assert(r.detail.contains("legacy") && r.detail.contains("databricks"), r.detail)
            assert(!r.detail.contains("weather"), "a tap on a tap secret is not an offender: " + r.detail)
            assert(r.remediation.contains("tap secret"), r.remediation)
            assert(r.remediation.contains("DATRIS_TAP_SECRET_SCOPE=any"), r.remediation)
        }
    }

    test("tap-secret-scope is a warning when the opt-out is on") {
        withTapScope(Some("any")) {
            val r = tapScopeCheck(new FakeProbes(tapRefs = offendingRefs)).run()
            assert(r.status == "warn", r.detail)
            assert(r.detail.contains("leaky") && r.detail.contains("legacy"), r.detail)
            assert((r.detail + " " + r.remediation).contains("DATRIS_TAP_SECRET_SCOPE=any"), r.detail + " | " + r.remediation)
            assert(tapScopeCheck(new FakeProbes()).run().status == "ok", "no offenders with the opt-out is still ok")
        }
    }

    // ---- review follow-ups: "could not check" is never reported as ok

    private def withScan(refs: List[(String, String, Option[String])], unreadable: List[String]): FakeProbes =
        new FakeProbes(tapRefs = refs) {
            override def tapSecretScan(): TapSecretScopeScan.Result = TapSecretScopeScan.Result(refs, unreadable)
        }

    test("tap.secret_scope warns when secrets could not be read") {
        withTapScope(Some("tap")) {
            val r = tapScopeCheck(withScan(List(("weather", "weather-api", Some("tap"))), List("vault-down"))).run()
            assert(r.status == "warn", r.detail)
            assert(r.detail.contains("could not read 1 secret(s): vault-down"), r.detail)
            assert(r.remediation.contains("Vault"), r.remediation)
        }
    }

    test("tap.secret_scope: confirmed offenders stay an error when some reads also failed") {
        withTapScope(Some("tap")) {
            val r = tapScopeCheck(withScan(offendingRefs, List("vault-down"))).run()
            assert(r.status == "error", r.detail)
            assert(r.detail.contains("leaky") && r.detail.contains("vault-down"), r.detail)
        }
    }

    test("tap.secret_scope is an error row when the taps cannot be listed") {
        val p = new FakeProbes() {
            override def tapSecretScan(): TapSecretScopeScan.Result = throw new RuntimeException("mongo down")
        }
        val r = DoctorService.runOne(tapScopeCheck(p))
        assert(r.id == "tap.secret_scope" && r.status == "error", r.toString)
        assert(r.detail.contains("mongo down"), r.detail)
    }

    // ai.sample_values — plans/stories/field-protection-9-ai-values-switch.md.
    // Pinned: check id "ai.sample_values", startupSafe = true, registered in
    // DoctorService.checks (position not pinned; found by id), reading
    // AiSampleValues.enabled (system property `datris.aiSampleValues`, set and
    // restored here) and Probes.anyPipelineProtects(): Boolean.

    private def withSampleValues[A](value: Option[String])(body: => A): A = {
        val key = "datris.aiSampleValues"
        val previous = sys.props.get(key)
        value match {
            case Some(v) => sys.props(key) = v
            case None => sys.props -= key
        }
        try body
        finally previous match {
                case Some(v) => sys.props(key) = v
                case None => sys.props -= key
            }
    }

    private def sampleValuesCheck(p: FakeProbes): Check = {
        val all = DoctorService.checks(p, slots, "1.28.2", Map.empty)
        all.find(_.id == "ai.sample_values").getOrElse(fail("no ai.sample_values check in " + all.map(_.id)))
    }

    test("ai.sample_values reports the effective value") {
        withSampleValues(Some("true")) {
            val c = sampleValuesCheck(new FakeProbes())
            assert(c.startupSafe)
            val on = c.run()
            assert(on.status == "ok", on.detail)
            assert(on.detail.contains("sent to the model") && on.detail.contains("(default)"), on.detail)
            val quickIds = DoctorService.run("quick", Set.empty, Map.empty, new FakeProbes(), slots, "1.28.2").checks.map(_.id)
            assert(quickIds.contains("ai.sample_values"), "startup-safe: " + quickIds)
        }
        withSampleValues(Some("maybe")) {
            val r = sampleValuesCheck(new FakeProbes()).run()
            assert(r.status == "ok" && r.detail.contains("(default)"), "an unknown value is on: " + r.detail)
        }
        withSampleValues(Some("false")) {
            val off = sampleValuesCheck(new FakeProbes()).run()
            assert(off.status == "ok", off.detail)
            assert(off.detail.contains("withheld"), off.detail)
            assert(!off.detail.contains("(default)"), off.detail)
        }
        if (sys.env.get("DATRIS_AI_SAMPLE_VALUES").isEmpty) withSampleValues(None) {
            val r = sampleValuesCheck(new FakeProbes()).run()
            assert(r.status == "ok" && r.detail.contains("(default)"), "unset is the default: " + r.detail)
        }
    }

    test("warns when fields are protected and values are still sampled") {
        withSampleValues(Some("true")) {
            val r = sampleValuesCheck(new FakeProbes(protects = true)).run()
            assert(r.status == "warn", r.detail)
            assert(r.detail.contains("protects fields"), r.detail)
            assert((r.detail + " " + r.remediation).contains("DATRIS_AI_SAMPLE_VALUES=false"), r.detail + " | " + r.remediation)
        }
        withSampleValues(Some("false")) {
            val r = sampleValuesCheck(new FakeProbes(protects = true)).run()
            assert(r.status == "ok" && r.detail.contains("withheld"), "protected and withheld is fine: " + r.detail)
        }
        withSampleValues(Some("true")) {
            assert(sampleValuesCheck(new FakeProbes(protects = false)).run().status == "ok", "nothing protected: no warning")
        }
    }

    test("ai.sample_values warns 'could not read pipeline configs' when the probe fails") {
        val failing = new FakeProbes() {
            override def anyPipelineProtects(): Boolean = throw new RuntimeException("mongo down")
        }
        withSampleValues(Some("true")) {
            val r = sampleValuesCheck(failing).run()
            assert(r.status == "warn", r.detail)
            assert(r.detail.contains("could not read pipeline configs") && r.detail.contains("mongo down"), r.detail)
        }
        withSampleValues(Some("false")) {
            val r = sampleValuesCheck(failing).run()
            assert(r.status == "ok" && r.detail.contains("withheld"), "no read needed when values are withheld: " + r.detail)
        }
    }

    test("ai.sample_values (off) warns naming up to five pipelines whose stored field names are not column names") {
        val odd = new FakeProbes() {
            override def pipelinesWithNonIdentifierFields(): List[String] = (1 to 7).map("p" + _).toList
        }
        withSampleValues(Some("false")) {
            val r = sampleValuesCheck(odd).run()
            assert(r.status == "warn", r.detail)
            assert(r.detail.contains("withheld") && r.detail.contains("p1, p2, p3, p4, p5 and 2 more") && !r.detail.contains("p6"), r.detail)
            val failing = new FakeProbes() { override def pipelinesWithNonIdentifierFields(): List[String] = throw new RuntimeException("mongo down") }
            val f = sampleValuesCheck(failing).run()
            assert(f.status == "warn" && f.detail.contains("could not read pipeline configs"), f.detail)
        }
        withSampleValues(Some("true")) {
            assert(sampleValuesCheck(odd).run().status == "ok", "only checked when values are withheld")
        }
    }

    // governance.controls — plans/stories/governance-controls-production-preset.md.
    // Pinned: check id "governance.controls", startupSafe = false, registered in
    // DoctorService.checks after ai.sample_values (found by id here), reading
    // Probes.governanceControls(): Map[String, Boolean] keyed by the .env
    // variable names USE_USER_AUTH, USE_API_KEYS, USE_AUDIT_LOG, USE_AGENT_POLICY
    // (LiveProbes fills it from DatrisEnvironment.values). Never errors.

    private val governanceVars = Seq("USE_USER_AUTH", "USE_API_KEYS", "USE_AUDIT_LOG", "USE_AGENT_POLICY")

    private def governanceState(off: Set[String]): Map[String, Boolean] = governanceVars.map(v => v -> !off.contains(v)).toMap

    private def governanceCheck(p: FakeProbes): Check = {
        val all = DoctorService.checks(p, slots, "1.28.2", Map.empty)
        all.find(_.id == "governance.controls").getOrElse(fail("no governance.controls check in " + all.map(_.id)))
    }

    test("governance.controls is ok when user auth, API keys, audit log and agent policy are all on") {
        val r = governanceCheck(new FakeProbes(governance = governanceState(Set.empty))).run()
        assert(r.id == "governance.controls")
        assert(r.status == "ok", r.detail)
        governanceVars.foreach(v => assert(r.detail.contains(v), "ok lists every control that is on (" + v + "): " + r.detail))
        assert(r.remediation.isEmpty, r.remediation)
    }

    test("governance.controls warns and names each control that is off") {
        governanceVars.foreach { off =>
            val r = governanceCheck(new FakeProbes(governance = governanceState(Set(off)))).run()
            assert(r.status == "warn", off + " off: " + r.detail)
            assert(r.detail.contains(off), "detail names the control that is off (" + off + "): " + r.detail)
            governanceVars.filterNot(_ == off).foreach(on => assert(r.detail.contains(on), "detail also names those that are on (" + on + "): " + r.detail))
            // The detail must not claim a control that is on is off.
            val offPart = r.detail.substring(0, r.detail.indexOf("; on:"))
            governanceVars.filterNot(_ == off).foreach(on => assert(!offPart.contains(on), on + " is on but listed as off: " + r.detail))
            val summary = r.detail.substring(r.detail.indexOf(" — ") + 3)
            Map(
                "USE_USER_AUTH" -> "user login",
                "USE_API_KEYS" -> "API keys",
                "USE_AUDIT_LOG" -> "audit log",
                "USE_AGENT_POLICY" -> "agent policy"
            ).foreach { case (v, label) =>
                if (v == off) assert(summary.contains(label), "summary names the control that is off (" + label + "): " + r.detail)
                else assert(!summary.contains(label), "summary claims " + label + " is off though " + v + " is on: " + r.detail)
            }
        }
        val twoOff = governanceCheck(new FakeProbes(governance = governanceState(Set("USE_USER_AUTH", "USE_API_KEYS")))).run()
        assert(twoOff.detail.contains("user login and API keys are off"), twoOff.detail)
        assert(!twoOff.detail.contains("audit log") && !twoOff.detail.contains("agent policy"), twoOff.detail)
        val allOff = governanceCheck(new FakeProbes(governance = governanceState(governanceVars.toSet))).run()
        assert(allOff.status == "warn", allOff.detail)
        governanceVars.foreach(v => assert(allOff.detail.contains(v), "default install names all four (" + v + "): " + allOff.detail))
    }

    test("governance.controls remediation lists only the variables that are off") {
        val off = Set("USE_API_KEYS", "USE_AGENT_POLICY")
        val r = governanceCheck(new FakeProbes(governance = governanceState(off))).run()
        assert(r.status == "warn", r.detail)
        off.foreach(v => assert(r.remediation.contains(v + "=true"), "the exact .env line for " + v + ": " + r.remediation))
        governanceVars.filterNot(off.contains).foreach(on =>
            assert(!r.remediation.contains(on), on + " is already on and must not be in the fix: " + r.remediation)
        )
        assert(r.remediation.contains("docker compose up -d --force-recreate datris mcp-server"), r.remediation)
        val all = governanceCheck(new FakeProbes(governance = governanceState(governanceVars.toSet))).run()
        governanceVars.foreach(v => assert(all.remediation.contains(v + "=true"), v + ": " + all.remediation))
    }

    test("governance.controls never errors and is not in the startup subset") {
        val combos = governanceVars.toSet.subsets().toList
        assert(combos.size == 16)
        combos.foreach { off =>
            val r = governanceCheck(new FakeProbes(governance = governanceState(off))).run()
            assert(r.status == "ok" || r.status == "warn", "off=" + off + " gave " + r.status + ": " + r.detail)
            assert(r.status != "error")
        }
        val c = governanceCheck(new FakeProbes())
        assert(!c.startupSafe, "governance.controls must not run at boot")
        assert(c.optInGroup.isEmpty, "it runs in every full report, not behind ?probes=")
        val offProbes = new FakeProbes(governance = governanceState(governanceVars.toSet))
        val quickIds = DoctorService.run("quick", Set.empty, Map.empty, offProbes, slots, "1.28.2").checks.map(_.id)
        assert(!quickIds.contains("governance.controls"), "not startup-safe: " + quickIds)
        val fullIds = DoctorService.run("full", Set.empty, Map.empty, offProbes, slots, "1.28.2").checks.map(_.id)
        assert(fullIds.contains("governance.controls"), fullIds.toString)
        assert(fullIds.indexOf("governance.controls") == fullIds.indexOf("ai.sample_values") + 1, "registered after ai.sample_values: " + fullIds)
        val startupIds = DoctorService.runStartup(offProbes, slots, "1.28.2").map(_.id)
        assert(!startupIds.contains("governance.controls"), "boot log has no DOCTOR governance.controls line: " + startupIds)
    }

    // codegen.isolation (plans/stories/codegen-script-isolation.md)
    //
    // Pinned seam:
    //   trait Probes {
    //       def codegenRunnerEnabled(): Boolean                 // CodeGenRunner.enabled (USE_CODEGEN_RUNNER)
    //       def codegenRunnerHealth(): Either[String, Unit]     // CodeGenRunner.health(); Left = why it failed
    //   }
    //   class CodeGenIsolationCheck(probes: Probes) extends Check   // id "codegen.isolation", startupSafe = true
    // The check must not call codegenRunnerHealth() when the runner is not enabled.

    test("codegen.isolation is ok when the runner answers") {
        val c = new CodeGenIsolationCheck(new FakeProbes(codegenEnabled = true, codegenHealth = Right(())))
        assert(c.id == "codegen.isolation")
        assert(c.startupSafe)
        val r = c.run()
        assert(r.status == "ok", r)
        assert(r.detail.contains("datris-codegen-runner"), r.detail)
        val all = DoctorService.checks(new FakeProbes(), slots, "1.0.0", Map.empty)
        assert(all.exists(_.id == "codegen.isolation"), "codegen.isolation is part of the report")
    }

    test("warns when the runner is not enabled") {
        var probed = false
        val probes = new FakeProbes(codegenEnabled = false) {
            override def codegenRunnerHealth(): Either[String, Unit] = { probed = true; Left("should not be probed") }
        }
        val r = new CodeGenIsolationCheck(probes).run()
        assert(r.status == "warn", r)
        assert(!probed, "no runner probe when USE_CODEGEN_RUNNER is off")
        assert(r.detail.toLowerCase.contains("in-process") || r.detail.contains("USE_CODEGEN_RUNNER"), r.detail)
        assert(r.remediation.toLowerCase.contains("compose"), "remediation tells the operator to refresh the compose file: " + r.remediation)
        assert(r.remediation.contains("sbt"), "remediation says it is expected under sbt: " + r.remediation)
    }

    test("errors when enabled and the runner is unreachable") {
        val r = new CodeGenIsolationCheck(
            new FakeProbes(codegenEnabled = true, codegenHealth = Left("Connection refused: http://datris-codegen-runner:8090"))
        ).run()
        assert(r.status == "error", r)
        assert(r.detail.contains("Connection refused"), "the probe's reason is shown: " + r.detail)
        assert(r.detail.contains("datris-codegen-runner") || r.remediation.contains("datris-codegen-runner"), r)
        assert(r.remediation.nonEmpty)
    }

    test("codegen.isolation: unreachable runner is a skip at startup, an error on demand") {
        val p = new FakeProbes(codegenEnabled = true, codegenHealth = Left("Connection refused: http://datris-codegen-runner:8090"))
        assert(new CodeGenIsolationCheck(p).run().status == "error")
        val boot = new CodeGenIsolationCheck(p, startup = true).run()
        assert(boot.status == "skip", boot)
        assert(boot.detail.contains("not reachable yet"), boot.detail)
        // Anything other than "not up yet" (old image, token, disk) stays an error at boot.
        val old = new FakeProbes(codegenEnabled = true, codegenHealth = Left("CodeGen runner ... does not support /execute-file (404)"))
        assert(new CodeGenIsolationCheck(old, startup = true).run().status == "error")
    }

    // audit.strict / provenance.strict (plans/stories/strict-evidence-mode.md)
    //
    // Pinned seam (does not exist on main at 3de8be3; the implementation adds it):
    //   trait Probes {
    //       def auditLogStrict(): Boolean = false          // DatrisEnvironment.values.auditLogStrict (AUDIT_LOG_STRICT)
    //       def auditAcceptingWrites(): Boolean = true     // AuditLog.acceptingWrites
    //       def provenanceStrict(): Boolean = false        // DatrisEnvironment.values.provenanceStrict (PROVENANCE_STRICT)
    //       /** Names of pipelines with provenance.stamp on and an XML source.
    //         * Throws when the pipeline configs cannot be read. */
    //       def xmlStampingPipelines(): List[String] = Nil
    //   }
    // USE_AUDIT_LOG is read from the existing governanceControls() map.
    // Check ids "audit.strict" and "provenance.strict", both startupSafe,
    // registered in DoctorService.checks (found by id here).
    // provenance.strict never errors.

    private def strictCheck(id: String, p: Probes): Check = {
        val all = DoctorService.checks(p, slots, "1.28.2", Map.empty)
        all.find(_.id == id).getOrElse(fail("no " + id + " check in " + all.map(_.id)))
    }

    test("audit.strict warns when strict is set and the audit log is off") {
        val off = new FakeProbes(governance =
            Map(
                "USE_USER_AUTH" -> true,
                "USE_API_KEYS" -> true,
                "USE_AUDIT_LOG" -> false,
                "USE_AGENT_POLICY" -> true
            )
        ) {
            override def auditLogStrict(): Boolean = true
        }
        val c = strictCheck("audit.strict", off)
        assert(c.startupSafe)
        val r = c.run()
        assert(r.status == "warn", r.detail)
        assert((r.detail + " " + r.remediation).contains("USE_AUDIT_LOG"), r.detail + " | " + r.remediation)
        assert((r.detail + " " + r.remediation).contains("AUDIT_LOG_STRICT"), r.detail + " | " + r.remediation)

        // Effective mode is ok: strict on with the log on, or strict off.
        val on = new FakeProbes() { override def auditLogStrict(): Boolean = true }
        assert(strictCheck("audit.strict", on).run().status == "ok")
        assert(strictCheck("audit.strict", new FakeProbes()).run().status == "ok")
        // Strict, on, and the queue is past the high-water mark: error.
        val full = new FakeProbes() {
            override def auditLogStrict(): Boolean = true
            override def auditAcceptingWrites(): Boolean = false
        }
        assert(strictCheck("audit.strict", full).run().status == "error")
    }

    test("provenance.strict warns and names stamping pipelines with an XML source as exempt") {
        val p = new FakeProbes() {
            override def provenanceStrict(): Boolean = true
            override def xmlStampingPipelines(): List[String] = List("xml-orders", "xml-feed")
        }
        val c = strictCheck("provenance.strict", p)
        assert(c.startupSafe)
        val r = c.run()
        assert(r.status == "warn", r.detail)
        assert(r.detail.contains("xml-orders") && r.detail.contains("xml-feed"), r.detail)
        assert(r.detail.toLowerCase.contains("exempt"), r.detail)
        val failing = new FakeProbes() {
            override def provenanceStrict(): Boolean = true
            override def xmlStampingPipelines(): List[String] = throw new RuntimeException("mongo down")
        }
        assert(strictCheck("provenance.strict", failing).run().status != "error", "provenance.strict never errors")
    }

    test("provenance.strict is ok when strict is on and no stamping pipeline has an XML source") {
        val p = new FakeProbes() { override def provenanceStrict(): Boolean = true }
        val r = strictCheck("provenance.strict", p).run()
        assert(r.status == "ok", r.detail)
        // Strict off: ok whatever the pipelines are (the XML exemption only matters under strict).
        val offWithXml = new FakeProbes() { override def xmlStampingPipelines(): List[String] = List("xml-orders") }
        assert(strictCheck("provenance.strict", offWithXml).run().status == "ok")
    }

    // runner.concurrency (plans/stories/runner-overload-protection.md)
    //
    // Pinned seam:
    //   trait Probes {
    //       def tapRunnerEnabled(): Boolean                              // TapScriptRunner.useTapRunner (USE_TAP_RUNNER)
    //       def tapRunnerHealth(): Either[String, (Int, Int)]            // GET TAP_RUNNER_URL/health -> (active, maxConcurrent)
    //       def recentRunnerWaits(hours: Int = 24): (Int, Int, Long)     // (waited, rejected, maxQueuedMs) from TapRunLog
    //   }
    //   class RunnerConcurrencyCheck(probes: Probes) extends Check      // id "runner.concurrency", startupSafe = false
    // Registered right after CodeGenIsolationCheck. Neither probe runs when the tap runner is off.

    test("runner.concurrency: skip when the tap runner is off, without probing") {
        var probed = false
        val p = new FakeProbes(tapRunnerOn = false) {
            override def tapRunnerHealth(): Either[String, (Int, Int)] = { probed = true; Left("should not be probed") }
            override def recentRunnerWaits(hours: Int): (Int, Int, Long) = { probed = true; (0, 0, 0L) }
        }
        val c = new RunnerConcurrencyCheck(p)
        assert(c.id == "runner.concurrency")
        assert(!c.startupSafe, "runner.concurrency must not run at boot")
        val r = c.run()
        assert(r.status == "skip", r)
        assert(!probed, "no runner probe when USE_TAP_RUNNER is off")
    }

    test("runner.concurrency: ok names the setting and slot use when no run waited") {
        val r = new RunnerConcurrencyCheck(new FakeProbes(tapHealth = Right((0, 4)), runnerWaits = (0, 0, 0L))).run()
        assert(r.status == "ok", r)
        assert(r.detail.contains("TAP_RUNNER_MAX_CONCURRENT=4"), r.detail)
        assert(r.detail.contains("0 of 4"), r.detail)
        assert(r.detail.contains("24 h"), r.detail)
    }

    test("runner.concurrency: warn names the waits and the longest one") {
        val r = new RunnerConcurrencyCheck(new FakeProbes(tapHealth = Right((1, 4)), runnerWaits = (3, 0, 42000L))).run()
        assert(r.status == "warn", r)
        assert(r.detail.contains("3 runs waited (longest 42 s)"), r.detail)
        assert(r.remediation.contains("TAP_RUNNER_MAX_CONCURRENT"), r.remediation)
    }

    test("runner.concurrency: error when a run was turned away") {
        val r = new RunnerConcurrencyCheck(new FakeProbes(tapHealth = Right((4, 4)), runnerWaits = (3, 1, 42000L))).run()
        assert(r.status == "error", r)
        assert(r.remediation.contains("TAP_RUNNER_MAX_CONCURRENT"), r.remediation)
    }

    test("runner.concurrency: in the full report after codegen.isolation, not in the startup-safe set") {
        val p = new FakeProbes()
        val fullIds = DoctorService.run("full", Set.empty, Map.empty, p, slots, "1.49.0").checks.map(_.id)
        assert(fullIds.contains("runner.concurrency"), fullIds.toString)
        assert(fullIds.indexOf("runner.concurrency") == fullIds.indexOf("codegen.isolation") + 1, "registered after codegen.isolation: " + fullIds)
        val quickIds = DoctorService.run("quick", Set.empty, Map.empty, p, slots, "1.49.0").checks.map(_.id)
        assert(!quickIds.contains("runner.concurrency"), "not startup-safe: " + quickIds)
        val startupIds = DoctorService.runStartup(p, slots, "1.49.0").map(_.id)
        assert(!startupIds.contains("runner.concurrency"), "boot log has no DOCTOR runner.concurrency line: " + startupIds)
    }

    // env.label — plans/stories/multi-env-2a-environment-label-server-ui.md,
    // Acceptance bullet 3. Pinned: id "env.label", startupSafe = true,
    // registered next to env.seen, always ok; detail
    // "environment label: <label> (DATRIS_ENV)" or "environment label: unset".
    // The label is read through EnvironmentLabel.current, so the test sets its
    // system-property twin `datris.env`.
    private def withDatrisEnv[A](value: Option[String])(body: => A): A = {
        val key = "datris.env"
        val previous = sys.props.get(key)
        value match {
            case Some(v) => sys.props(key) = v
            case None => sys.props -= key
        }
        try body
        finally previous match {
                case Some(v) => sys.props(key) = v
                case None => sys.props -= key
            }
    }

    private def envLabelRow(mode: String): CheckResult =
        DoctorService.run(mode, Set.empty, Map.empty, new FakeProbes(), slots, "1.50.0").checks
            .find(_.id == "env.label")
            .getOrElse(fail("env.label is not registered in the " + mode + " report"))

    test("env.label reports the label when set and unset otherwise") {
        withDatrisEnv(Some("qa")) {
            val r = envLabelRow("full")
            assert(r.status == "ok", r)
            assert(r.detail.contains("environment label: qa"), r.detail)
            assert(r.detail.contains("DATRIS_ENV"), r.detail)
            assert(envLabelRow("quick").status == "ok", "startup-safe, so it is in the quick report too")
        }
        withDatrisEnv(Some("production")) {
            val r = envLabelRow("full")
            assert(r.status == "ok", "always ok, even for production: " + r)
            assert(r.detail.contains("environment label: production"), r.detail)
        }
        withDatrisEnv(None) {
            assume(sys.env.get("DATRIS_ENV").forall(_.trim.isEmpty), "DATRIS_ENV is set in this JVM's environment")
            val r = envLabelRow("full")
            assert(r.status == "ok", r)
            assert(r.detail == "environment label: unset", r.detail)
        }
        val p = new FakeProbes()
        val c = DoctorService.checks(p, slots, "1.50.0", Map.empty).find(_.id == "env.label").getOrElse(fail("not registered"))
        assert(c.startupSafe)
        val ids = DoctorService.run("full", Set.empty, Map.empty, p, slots, "1.50.0").checks.map(_.id)
        assert(math.abs(ids.indexOf("env.label") - ids.indexOf("env.seen")) == 1, "registered next to env.seen: " + ids)
        assert(DoctorService.runStartup(p, slots, "1.50.0").map(_.id).contains("env.label"))
    }

    // keys.inert_scopes: plans/stories/api-key-inert-scopes.md, Acceptance,
    // DoctorServiceSpec. Pinned: check id "keys.inert_scopes", startupSafe =
    // true, registered in DoctorService.checks (found by id), reading
    // Probes.apiKeyCapabilities() (label -> raw capability strings of the
    // non-revoked keys; Nil by default), CapabilityScopes.inertOf and
    // CapabilityScopes.refuseInert (system property
    // CapabilityScopes.InertScopesProperty, set and restored here). The
    // LiveProbes filter is the pure
    //   DoctorService.nonRevokedKeyCapabilities(metadata: Map[String, String]): List[(String, Seq[String])]
    // over the {env}/api-key-metadata map (label -> metadata JSON).

    private def withInertScopes[A](value: Option[String])(body: => A): A = {
        val key = ai.datris.auth.CapabilityScopes.InertScopesProperty
        val previous = sys.props.get(key)
        value match {
            case Some(v) => sys.props(key) = v
            case None => sys.props -= key
        }
        try body
        finally previous match {
                case Some(v) => sys.props(key) = v
                case None => sys.props -= key
            }
    }

    private def keyProbes(keys: List[(String, Seq[String])]): FakeProbes =
        new FakeProbes() {
            override def apiKeyCapabilities(): List[(String, Seq[String])] = keys
        }

    private def inertCheck(p: FakeProbes): Check =
        DoctorService.checks(p, slots, "1.60.0", Map.empty).find(_.id == "keys.inert_scopes")
            .getOrElse(fail("no keys.inert_scopes check in " + DoctorService.checks(p, slots, "1.60.0", Map.empty).map(_.id)))

    private val inertKeys = List(
        "ik_old" -> Seq("job:read:owner=self", "pipeline:read"),
        "rag" -> Seq("pipeline:read", "pipeline:run:owner=self", "search:vector:collection=docs", "secret:read:_type=tap")
    )

    test("keys.inert_scopes: ok with none; error naming label and capability in refuse mode; warn in allow mode; revoked keys ignored; startup-safe") {
        withInertScopes(None) {
            assume(sys.env.get("DATRIS_KEY_INERT_SCOPES").isEmpty, "DATRIS_KEY_INERT_SCOPES is set in this environment")
            // ok with none: no keys at all (the default probe), and only supported scopes
            val none = inertCheck(new FakeProbes())
            assert(none.startupSafe)
            assert(none.run().status == "ok", none.run())
            assert(inertCheck(keyProbes(inertKeys.filter(_._1 == "rag"))).run().status == "ok")

            // refuse mode (default): error naming the label and the capability
            val r = inertCheck(keyProbes(inertKeys)).run()
            assert(r.status == "error", r)
            assert(r.detail.contains("ik_old") && r.detail.contains("job:read:owner=self"), r.detail)
            assert(!r.detail.contains("rag"), "a key with only supported scopes is not listed: " + r.detail)
            assert((r.detail + " " + r.remediation).contains("DATRIS_KEY_INERT_SCOPES"), r.detail + " | " + r.remediation)

            // startup-safe: in the quick report and the startup run
            val quickIds = DoctorService.run("quick", Set.empty, Map.empty, keyProbes(inertKeys), slots, "1.60.0").checks.map(_.id)
            assert(quickIds.contains("keys.inert_scopes"), quickIds)
            assert(DoctorService.runStartup(keyProbes(inertKeys), slots, "1.60.0").map(_.id).contains("keys.inert_scopes"))
        }
        withInertScopes(Some("allow")) {
            val w = inertCheck(keyProbes(inertKeys)).run()
            assert(w.status == "warn", w)
            assert(w.detail.contains("ik_old") && w.detail.contains("job:read:owner=self"), w.detail)
            assert(inertCheck(new FakeProbes()).run().status == "ok", "no inert scopes with the opt-out is still ok")
        }
        withInertScopes(Some("yes")) {
            assert(inertCheck(keyProbes(inertKeys)).run().status == "error", "an unknown value refuses")
        }

        // revoked keys ignored (the LiveProbes filter)
        val md = Map(
            "ik_old" -> """{"capabilities":["job:read:owner=self","pipeline:read"],"revoked":false}""",
            "ik_gone" -> """{"capabilities":["query:postgres:database=x"],"revoked":true}""",
            "ik_nometa_flag" -> """{"capabilities":["pipeline:read"]}"""
        )
        val active = DoctorService.nonRevokedKeyCapabilities(md).toMap
        assert(active.keySet == Set("ik_old", "ik_nometa_flag"), active)
        assert(active("ik_old") == Seq("job:read:owner=self", "pipeline:read"))
        withInertScopes(None) {
            val r = inertCheck(keyProbes(DoctorService.nonRevokedKeyCapabilities(md))).run()
            assert(!r.detail.contains("ik_gone") && !r.detail.contains("query:postgres:database=x"), r.detail)
            val onlyRevoked = DoctorService.nonRevokedKeyCapabilities(md.filter(_._1 == "ik_gone"))
            assert(onlyRevoked.isEmpty)
            assert(inertCheck(keyProbes(onlyRevoked)).run().status == "ok")
        }
    }

    test("keys.inert_scopes is an error row when the key metadata cannot be read") {
        val p = new FakeProbes() {
            override def apiKeyCapabilities(): List[(String, Seq[String])] = throw new RuntimeException("vault down")
        }
        val r = DoctorService.runOne(inertCheck(p))
        assert(r.id == "keys.inert_scopes" && r.status == "error", r.toString)
        assert(r.detail.contains("vault down"), r.detail)
    }
    // tap.owner_scope — plans/stories/tap-runs-hold-owner-scope.md, Acceptance
    // bullet 3 (`DoctorServiceSpec`), rewritten for the enforcing release
    // (plans/stories/tap-runs-hold-owner-scope-enforced.md, lead ruling e): the
    // row is an `error` (exit 2 from `datris doctor`) when a refused group has a
    // finding, and a `warn` for what is listed but not refused.
    // Pinned (does not exist at 4f38ae31): `class TapOwnerScopeCheck(probes)`,
    // id "tap.owner_scope", startupSafe = true, registered in
    // DoctorService.checks immediately after tap.secret_scope, reading
    // `Probes.tapOwnerScopeScan(): TapOwnerScopeScan.Result` (default
    // TapOwnerScopeScan.Result.empty; LiveProbes overrides it with liveScan()).
    // Detail per finding: `tap -> pipeline (owner label)`.

    private def ownerScopeProbes(scan: => TapOwnerScopeScan.Result): FakeProbes =
        new FakeProbes() {
            override def tapOwnerScopeScan(): TapOwnerScopeScan.Result = scan
        }

    private def ownerScopeCheck(p: FakeProbes): Check = {
        val all = DoctorService.checks(p, slots, "1.62.0", Map.empty)
        all.find(_.id == "tap.owner_scope").getOrElse(fail("no tap.owner_scope check in " + all.map(_.id)))
    }

    private def ownerFinding(group: String, tap: String, pipeline: String, owner: String) =
        TapOwnerScopeScan.Finding(group, tap, pipeline, owner)

    private val ownerFindings = List(
        ownerFinding(TapOwnerScopeScan.FeedOutsideOwner, "rita-finance", "finance-ledger", "session:rita"),
        ownerFinding(TapOwnerScopeScan.FeedOutsideOwner, "key-finance", "finance-ledger", "sales-agent"),
        ownerFinding(TapOwnerScopeScan.TargetMissing, "rita-early", "not-created-yet", "session:rita"),
        ownerFinding(TapOwnerScopeScan.OwnerUnresolved, "orphan", "sales-orders", "gone-agent"),
        ownerFinding(TapOwnerScopeScan.ReadsNarrowed, "rita-reads", "sales-orders", "session:rita")
    )

    test("tap.owner_scope is ok with nothing to report") {
        val byDefault = ownerScopeCheck(new FakeProbes()).run()
        assert(byDefault.status == "ok", "the Probes default has nothing to report: " + byDefault)
        val empty = ownerScopeCheck(ownerScopeProbes(TapOwnerScopeScan.Result(Nil, Nil))).run()
        assert(empty.status == "ok", empty.toString)
        assert(empty.remediation.isEmpty, empty.toString)
    }

    test("tap.owner_scope is an error naming each tap and what is refused") {
        val r = ownerScopeCheck(ownerScopeProbes(TapOwnerScopeScan.Result(ownerFindings, Nil))).run()
        assert(r.status == "error" && r.severity == "error", r.toString)
        for (f <- ownerFindings)
            assert(r.detail.contains(f.tap + " -> " + f.pipeline + " (" + f.owner + ")"), "names " + f + ": " + r.detail)
        val text = r.detail + " " + r.remediation
        assert(text.contains("refused"), "says what is refused: " + text)
        assert(r.detail.contains("to look at"), "the missing target is listed to look at, not refused: " + r.detail)
        assert(text.contains("since the upgrade"), "says reads are known only for taps run since the upgrade: " + text)
        assert(r.remediation.nonEmpty, r.toString)
        // a tap that is fine is not named
        assert(!r.detail.contains("rita-sales"), r.detail)
    }

    test("tap.owner_scope reports error only when a refused group has a finding") {
        val errors = Seq(
            TapOwnerScopeScan.Result(ownerFindings, Nil),
            TapOwnerScopeScan.Result(ownerFindings, List("t-flaky")),
            TapOwnerScopeScan.Result((1 to 300).toList.map(i => ownerFinding(TapOwnerScopeScan.FeedOutsideOwner, "t" + i, "p" + i, "session:u" + i)), Nil),
            // Re-pinned by plans/stories/tap-run-warned-rules-enforced.md: the four groups v1.65.0 listed for
            // the next release (was in `notRefused`) are refused or held now.
            TapOwnerScopeScan.Result(
                List(
                    TapOwnerScopeScan.FeedOutsideLoadChecked,
                    TapOwnerScopeScan.EditorUnresolved,
                    TapOwnerScopeScan.EditorSharedName,
                    TapOwnerScopeScan.ReservedLabelKey
                ).map(g => ownerFinding(g, "t-" + g, "p", "rag-builder")),
                Nil
            )
        )
        for (in <- errors) {
            val r = DoctorService.runOne(ownerScopeCheck(ownerScopeProbes(in)))
            assert(r.status == "error" && r.severity == "error", in.toString + " -> " + r)
        }
        val notRefused = Seq(
            TapOwnerScopeScan.Result(Nil, Nil),
            TapOwnerScopeScan.Result(Nil, List("t-flaky")),
            TapOwnerScopeScan.Result(List(ownerFinding(TapOwnerScopeScan.TargetMissing, "rita-early", "not-created-yet", "session:rita")), Nil)
        )
        for (in <- notRefused) {
            val r = DoctorService.runOne(ownerScopeCheck(ownerScopeProbes(in)))
            assert(r.status != "error" && r.severity != "error", in.toString + " -> " + r)
        }
        val failing = DoctorService.runOne(ownerScopeCheck(ownerScopeProbes(throw new RuntimeException("mongo down"))))
        assert(failing.status != "error" && failing.severity != "error", "a failed scan is not an error row: " + failing)
    }

    test("tap.owner_scope warns that it could not check when a store read fails") {
        // the scan itself throws (taps cannot be listed): warn, never "nothing to report", never an error row
        val thrown = DoctorService.runOne(ownerScopeCheck(ownerScopeProbes(throw new RuntimeException("mongo down"))))
        assert(thrown.status == "warn", thrown.toString)
        assert(thrown.detail.contains("could not"), thrown.detail)
        // some taps could not be checked (an owner or pipeline read failed)
        val partial = ownerScopeCheck(ownerScopeProbes(TapOwnerScopeScan.Result(Nil, List("t-flaky", "t-broken")))).run()
        assert(partial.status == "warn", partial.toString)
        assert(partial.detail.contains("could not") && partial.detail.contains("t-flaky") && partial.detail.contains("t-broken"), partial.detail)
        // findings and unreadable taps together: both are named
        val both = ownerScopeCheck(ownerScopeProbes(TapOwnerScopeScan.Result(ownerFindings.take(1), List("t-flaky")))).run()
        assert(both.status == "error", "a refused tap keeps the row an error: " + both)
        assert(both.detail.contains("rita-finance") && both.detail.contains("t-flaky"), both.detail)
    }

    test("tap.owner_scope is startup-safe and in the full report") {
        val p = ownerScopeProbes(TapOwnerScopeScan.Result(ownerFindings, Nil))
        assert(ownerScopeCheck(p).startupSafe)
        val fullIds = DoctorService.run("full", Set.empty, Map.empty, p, slots, "1.62.0").checks.map(_.id)
        assert(fullIds.contains("tap.owner_scope"), fullIds.toString)
        assert(fullIds.indexOf("tap.owner_scope") == fullIds.indexOf("tap.secret_scope") + 1, "registered right after tap.secret_scope: " + fullIds)
        val quickIds = DoctorService.run("quick", Set.empty, Map.empty, p, slots, "1.62.0").checks.map(_.id)
        assert(quickIds.contains("tap.owner_scope"), quickIds.toString)
        val startup = DoctorService.runStartup(p, slots, "1.62.0")
        assert(startup.find(_.id == "tap.owner_scope").exists(_.status == "error"), "one DOCTOR tap.owner_scope line at start: " + startup)
        // the other checks keep their order around it
        assert(fullIds.filterNot(_ == "tap.owner_scope") == DoctorService.run("full", Set.empty, Map.empty, new FakeProbes(), slots, "1.62.0").checks.map(_.id)
            .filterNot(_ == "tap.owner_scope"))
    }

    // PROPOSED, for the lead to confirm: the story does not bound the detail.
    // Modelled on ai.sample_values ("naming up to five pipelines"): the row
    // stays readable when many taps are affected and still gives the total.
    test("tap.owner_scope (proposed bound): many affected taps give a bounded detail that still states how many") {
        val many = (1 to 500).toList.map(i => ownerFinding(TapOwnerScopeScan.FeedOutsideOwner, "tap-number-" + i, "pipeline-number-" + i, "session:user-" + i))
        val r = ownerScopeCheck(ownerScopeProbes(TapOwnerScopeScan.Result(many, Nil))).run()
        assert(r.status == "error", r.toString)
        assert(r.detail.length < 4000, "detail is " + r.detail.length + " chars")
        assert(r.detail.contains("500"), "states the total: " + r.detail.take(300))
        assert(r.detail.contains("tap-number-1 -> pipeline-number-1 (session:user-1)"), "names the first ones: " + r.detail.take(300))
    }

    // tap.owner_scope review follow-ups: what the row shows a caller that does not
    // see the whole installation, the reason words, and the shared in-flight scan.

    test("tap.owner_scope carries a counts-only detail naming no tap, pipeline, user or key") {
        val r = ownerScopeCheck(ownerScopeProbes(TapOwnerScopeScan.Result(ownerFindings, List("t-flaky")))).run()
        assert(r.namelessDetail != null, r.toString)
        for (f <- ownerFindings; name <- Seq(f.tap, f.pipeline, f.owner)) assert(!r.namelessDetail.contains(name), name + " in " + r.namelessDetail)
        assert(!r.namelessDetail.contains("t-flaky"), r.namelessDetail)
        assert(r.namelessDetail.contains("(2)") && r.namelessDetail.contains("(1)"), "counts per group: " + r.namelessDetail)
        assert(r.namelessDetail.contains("could not check 1 tap(s)"), r.namelessDetail)
        assert(r.namelessDetail.contains("refused"), r.namelessDetail)
        val onlyUnreadable = ownerScopeCheck(ownerScopeProbes(TapOwnerScopeScan.Result(Nil, List("t-flaky")))).run()
        assert(onlyUnreadable.namelessDetail != null && !onlyUnreadable.namelessDetail.contains("t-flaky"), onlyUnreadable.toString)
        // the report keeps the named detail unless asked for the nameless one
        val report = Report("full", Map.empty, Seq(r, CheckResult("other.check", "warn", "warn", "names other things", "")))
        assert(report.checks.head.detail.contains("rita-finance"))
        val nameless = report.withoutNames
        assert(nameless.checks.head.detail == r.namelessDetail && nameless.checks.head.status == r.status && nameless.checks.head.remediation == r.remediation)
        assert(nameless.checks(1).detail == "names other things", "a row without a nameless detail is unchanged")
        assert(!nameless.toJson.contains("namelessDetail") && !report.toJson.contains("namelessDetail"), "never serialized")
    }

    test("tap.owner_scope names why a tap's reads narrow") {
        val f = TapOwnerScopeScan.Finding(TapOwnerScopeScan.ReadsNarrowed, "monitor-reads", "sales-orders", "monitor", "its owner cannot query data")
        val r = ownerScopeCheck(ownerScopeProbes(TapOwnerScopeScan.Result(List(f), Nil))).run()
        assert(r.detail.contains("monitor-reads -> sales-orders (monitor) its owner cannot query data"), r.detail)
        assert(!r.namelessDetail.contains("cannot query data"), "the reason names no identity but stays with the names: " + r.namelessDetail)
    }

    private def latch() = new java.util.concurrent.CountDownLatch(1)
    private def await(l: java.util.concurrent.CountDownLatch): Boolean = l.await(10, java.util.concurrent.TimeUnit.SECONDS)

    test("SharedRun: two overlapping calls share one run and get the same result") {
        val waiting = new java.util.concurrent.CountDownLatch(2)
        val release = latch()
        val runs = new java.util.concurrent.atomic.AtomicInteger(0)
        val shared = new SharedRun[TapOwnerScopeScan.Result]("spec-shared-run", 10000L, () => waiting.countDown())
        val result = TapOwnerScopeScan.Result(ownerFindings, Nil)
        val body = () => { runs.incrementAndGet(); await(release); result }
        val answers = new java.util.concurrent.ConcurrentLinkedQueue[AnyRef]()
        val callers = (1 to 2).map(_ =>
            new Thread(() =>
                answers.add(try shared.get("env", body)
                catch { case e: Exception => e })
            )
        )
        callers.foreach(_.start())
        assert(await(waiting), "both callers are waiting")
        release.countDown()
        callers.foreach(_.join(10000))
        assert(runs.get == 1, "one scan for both: " + runs.get)
        assert(answers.size == 2 && answers.asScala.forall(_ eq result), answers.toString)
        // the run has ended, so the next call starts a new one
        assert(shared.get("env", () => { runs.incrementAndGet(); TapOwnerScopeScan.Result.empty }) == TapOwnerScopeScan.Result.empty)
        assert(runs.get == 2)
    }

    test("SharedRun: a caller waits at most the time limit, and a caller joining a running scan has the same limit") {
        val release = latch()
        val started = latch()
        val shared = new SharedRun[String]("spec-shared-run-limit", 20L)
        val slow = () => { started.countDown(); await(release); "late" }
        val first = intercept[IllegalStateException](shared.get("env", slow))
        assert(first.getMessage == "the scan did not finish within 20 ms", first.getMessage)
        assert(await(started))
        val second = intercept[IllegalStateException](shared.get("env", () => "never runs: the slow scan is still in flight"))
        assert(second.getMessage == "the scan did not finish within 20 ms", second.getMessage)
        release.countDown()
    }

    test("SharedRun: a failing run is rethrown to its caller with its message, and the next call runs again") {
        val shared = new SharedRun[String]("spec-shared-run-fail", 10000L)
        val e = intercept[IllegalStateException](shared.get("env", () => throw new RuntimeException("mongo down")))
        assert(e.getMessage == "mongo down")
        assert(shared.get("env", () => "ok") == "ok")
        assert(SharedRun.limitText(15000L) == "15 s" && SharedRun.limitText(20L) == "20 ms")
    }

    test("LiveProbes waits 15 s at most for the tap owner scan") {
        assert(LiveProbes.TapOwnerScanTimeoutMs == 15000L)
    }

    // Story: Change a tap's owner (plans/stories/tap-change-owner.md),
    // Acceptance bullet 6 (`DoctorServiceSpec`): both tap rows name the
    // administrator's owner change as the remedy instead of recreating the
    // tap. Widening the owner stays a remedy. Row ids, statuses and details
    // do not change.

    private val ChangeOwnerAction = "POST /api/v1/tap/owner"

    private def assertNamesOwnerChange(fix: String): Unit = {
        assert(fix.contains("change the tap's owner"), "names the change-owner action: " + fix)
        assert(fix.contains(ChangeOwnerAction), "names the route: " + fix)
        assert(fix.contains("administrator"), "says an administrator does it: " + fix)
        assert(!fix.toLowerCase.contains("recreate"), "no longer says recreate: " + fix)
        assert(!fix.contains("delete it and save it again"), "no longer says delete and save again: " + fix)
    }

    test("tap.owner_scope: the fix names the owner change, not recreating the tap; id, error status and detail") {
        val f = ownerFinding(TapOwnerScopeScan.FeedOutsideOwner, "rita-finance", "finance-ledger", "session:rita")
        val r = ownerScopeCheck(ownerScopeProbes(TapOwnerScopeScan.Result(List(f), Nil))).run()
        assert(r.id == "tap.owner_scope" && r.status == "error" && r.severity == "error", r.toString)
        assert(
            r.detail == "1 tap(s) refused or held to the access of the people behind them: " +
                TapOwnerScopeCheck.Groups.toMap.apply(TapOwnerScopeScan.FeedOutsideOwner) + " (1): rita-finance -> finance-ledger (session:rita)",
            r.detail
        )
        assertNamesOwnerChange(r.remediation)
        // widening the owner stays a remedy
        assert(r.remediation.contains("grant the owning user edit on the target pipeline's catalog"), r.remediation)
        assert(r.remediation.contains("point the tap at a pipeline its owner may load into"), r.remediation)
        // every finding group gets the same fix text
        val all = ownerScopeCheck(ownerScopeProbes(TapOwnerScopeScan.Result(ownerFindings, Nil))).run()
        assertNamesOwnerChange(all.remediation)
        assert(all.status == "error")
    }

    test("tap.references: the fix names the owner change, not recreating the tap; the secret group is an error row (enforced)") {
        val p = new FakeProbes() {
            override def tapReferenceScan(): TapReferenceScan.Result =
                TapReferenceScan.Result(List(TapReferenceScan.Finding(TapReferenceScan.SecretOutsideOwner, "builder-weather")), Nil)
        }
        val all = DoctorService.checks(p, slots, "1.62.0", Map.empty)
        val r = all.find(_.id == "tap.references").getOrElse(fail("no tap.references check in " + all.map(_.id))).run()
        // since tap-save-references-in-scope-enforced: the secret group is refused, so the row is an error
        assert(r.id == "tap.references" && r.status == "error" && r.severity == "error", r.toString)
        assert(
            r.detail == "1 tap(s) refused on their next save, test or run: " +
                TapReferencesCheck.Groups.toMap.apply(TapReferenceScan.SecretOutsideOwner) + " (1): builder-weather",
            r.detail
        )
        assertNamesOwnerChange(r.remediation)
        // using a secret the owner may read stays a remedy
        assert(r.remediation.contains("use a tap secret the owner may read"), r.remediation)
    }

    // Story: Change a tap's owner from the UI (plans/stories/tap-change-owner-ui.md),
    // decision U6 (b), Acceptance "DoctorServiceSpec: both fix texts name the
    // Catalog action and the route". Every place the fix names the owner
    // change reads "(Catalog, the tap's Change owner action, or POST
    // /api/v1/tap/owner)"; the route alone in parentheses is gone. The pinned
    // substrings above still hold (assertNamesOwnerChange).

    private val UiOwnerChange = "(Catalog, the tap's Change owner action, or POST /api/v1/tap/owner)"

    private def assertNamesUiAndRoute(fix: String): Unit = {
        assert(fix.contains(UiOwnerChange), "names the Catalog action and the route: " + fix)
        assert(!fix.contains("(POST /api/v1/tap/owner)"), "no remedy names only the route: " + fix)
        assertNamesOwnerChange(fix)
    }

    test("tap.owner_scope: every owner-change remedy in the fix names the Catalog's Change owner action and the route") {
        val all = ownerScopeCheck(ownerScopeProbes(TapOwnerScopeScan.Result(ownerFindings, Nil))).run()
        assert(all.id == "tap.owner_scope" && all.status == "error", all.toString)
        assertNamesUiAndRoute(all.remediation)
        assert(all.remediation.split(java.util.regex.Pattern.quote(UiOwnerChange), -1).length - 1 == 3, "all three remedies: " + all.remediation)
    }

    test("tap.references: the secret remedy in the fix names the Catalog's Change owner action and the route") {
        val p = new FakeProbes() {
            override def tapReferenceScan(): TapReferenceScan.Result =
                TapReferenceScan.Result(List(TapReferenceScan.Finding(TapReferenceScan.SecretOutsideOwner, "builder-weather")), Nil)
        }
        val all = DoctorService.checks(p, slots, "1.62.0", Map.empty)
        val r = all.find(_.id == "tap.references").getOrElse(fail("no tap.references check in " + all.map(_.id))).run()
        assert(r.id == "tap.references" && r.status == "error", r.toString)
        assertNamesUiAndRoute(r.remediation)
    }
    // Story: A tap's script upload and delete act only on that tap's own
    // script file (plans/stories/tap-script-store-writes-and-deletes-in-scope.md),
    // the not-own group of tap.references: its text says what happens now
    // (a delete leaves the file; an upload by a user or key limited to a
    // catalog or to what it created is refused) and what the next release
    // changes, the detail says which refusal this release already makes, and
    // the remedy records the earlier prefix or moves the script to built-in
    // storage and back, never "store the script again" for such a tap.

    private def referencesRow(findings: List[TapReferenceScan.Finding]): CheckResult = {
        val p = new FakeProbes() {
            override def tapReferenceScan(): TapReferenceScan.Result = TapReferenceScan.Result(findings, Nil)
        }
        val all = DoctorService.checks(p, slots, "1.62.0", Map.empty)
        all.find(_.id == "tap.references").getOrElse(fail("no tap.references check in " + all.map(_.id))).run()
    }

    test("tap.references: the not-own group says a delete leaves the file, a limited upload is refused now, and what the next release changes") {
        val text = TapReferencesCheck.Groups.toMap.apply(TapReferenceScan.NotOwnScript)
        assert(text.contains("deleting such a tap now leaves the file in place"), text)
        assert(text.contains("a script upload for it by a user or key limited to a catalog or to what it created is now refused"), text)
        assert(text.contains("in the next release the tap's next script upload is stored at its own path"), text)
        val r = referencesRow(List(TapReferenceScan.Finding(TapReferenceScan.NotOwnScript, "hand-placed-tap")))
        assert(r.id == "tap.references" && r.status == "warn" && r.severity == "warn", r.toString)
        assert(
            r.detail == "1 finding(s) that the next release refuses or changes (in this release only a script upload by a user or key limited to a " +
                "catalog or to what it created, for a tap whose script file is not its own, is refused): " + text + " (1): hand-placed-tap",
            r.detail
        )
        assert(!r.namelessDetail.contains("hand-placed-tap"), r.namelessDetail)
    }

    test("tap.references: a tap outside the tap script area is listed as refused on its next save, test or run, never as 'nothing is refused'") {
        val r = referencesRow(List(TapReferenceScan.Finding(TapReferenceScan.OutsideArea, "outside-tap")))
        assert(r.status == "error", r.toString)
        assert(r.detail.startsWith("1 tap(s) refused on their next save, test or run: "), r.detail)
        assert(!r.detail.contains("nothing is refused in this release"), r.detail)
        // a shared script alone is not refused: the row stays a warn, with the group's wording unchanged
        val shared = referencesRow(List(TapReferenceScan.Finding(TapReferenceScan.SharedScript, "copy-tap")))
        assert(shared.status == "warn", shared.toString)
        assert(
            shared.detail == "1 finding(s) to look at: " + TapReferencesCheck.Groups.toMap.apply(
                TapReferenceScan.SharedScript
            ) + " (1): copy-tap",
            shared.detail
        )
    }

    test("tap.references: the not-own remedy records the earlier prefix or moves the script to built-in storage and back") {
        val r = referencesRow(List(TapReferenceScan.Finding(TapReferenceScan.NotOwnScript, "hand-placed-tap")))
        val fix = r.remediation
        val start = fix.indexOf("Script file not the tap's own:")
        assert(start >= 0, fix)
        val sentence = fix.substring(start, fix.indexOf("Script shared", start))
        assert(sentence.contains("record that earlier prefix on the code repository settings (earlierPathPrefixes)"), sentence)
        assert(sentence.contains("otherwise move the tap's script to built-in storage and back"), sentence)
        assert(!sentence.contains("store the script again"), sentence)
    }

    // ------------------------------------------------------------------
    // Postgres query login (plans/stories/postgres-query-role.md, Decision 6):
    // when the Postgres secret carries queryUsername/queryPassword, one check
    // says whether the query login connects and is not a superuser
    // (rolsuper false); nothing at all when the keys are absent.
    //
    // The probe it reads is pinned here, as a member of Probes with a default
    // so the existing fakes keep compiling:
    //   def postgresQueryLogin(): Option[Either[String, (String, Boolean)]] = None
    // None: the secret names no query login. Some(Left(why)): keys present but
    // the login could not be checked (or is half-configured). Some(Right((user,
    // superuser))): it connected, and whether that role has rolsuper. The
    // member is reached through a proxy so this compiles before it exists.
    // ------------------------------------------------------------------

    private def withQueryLogin(answer: Option[Either[String, (String, Boolean)]]): Probes = {
        val probe = classOf[Probes].getMethods.find(m => m.getName == "postgresQueryLogin" && m.getParameterCount == 0)
        if (probe.isEmpty)
            fail("DoctorService.Probes has no postgresQueryLogin(): Option[Either[String, (String, Boolean)]] (added by the story)")
        val base = new FakeProbes()
        java.lang.reflect.Proxy.newProxyInstance(
            getClass.getClassLoader,
            Array[Class[_]](classOf[Probes]),
            new java.lang.reflect.InvocationHandler {
                def invoke(p: Any, m: java.lang.reflect.Method, args: Array[AnyRef]): AnyRef =
                    if (m.getName == "postgresQueryLogin" && m.getParameterCount == 0) answer
                    else
                        try m.invoke(base, Option(args).getOrElse(Array.empty[AnyRef]): _*)
                        catch { case e: java.lang.reflect.InvocationTargetException => throw e.getCause }
            }
        ).asInstanceOf[Probes]
    }

    private def fullRows(p: Probes): Seq[(String, String, String, String, String)] =
        DoctorService.run("full", Set.empty, Map.empty, p, slots, "1.62.0").checks.map(c => (c.id, c.status, c.severity, c.detail, c.remediation))

    /** The rows a query login adds to the full report of the healthy fake. */
    private def queryLoginRows(answer: Option[Either[String, (String, Boolean)]]): Seq[(String, String, String, String, String)] = {
        val baseline = fullRows(new FakeProbes()).map(_._1).toSet
        fullRows(withQueryLogin(answer)).filterNot(r => baseline.contains(r._1))
    }

    test("postgres query login: with query keys set and a superuser query login the check warns; without the keys the check is absent") {
        val added = queryLoginRows(Some(Right(("reader-user-2b6d", true))))
        assert(added.size == 1, "one row for the query login: " + added)
        val (id, status, severity, detail, _) = added.head
        assert(status == "warn" && severity == "warn", added.head.toString)
        assert(detail.toLowerCase.contains("superuser") || detail.contains("rolsuper"), "says the query login is a superuser: " + detail)

        // Without the keys: no row, and every other row as it was.
        val absent = fullRows(withQueryLogin(None))
        assert(!absent.exists(_._1 == id), "no " + id + " row without the keys: " + absent.map(_._1))
        assert(absent == fullRows(new FakeProbes()), "nothing else changes without the keys")
    }

    test("postgres query login: a query login that connects and is not a superuser is ok") {
        val added = queryLoginRows(Some(Right(("reader-user-2b6d", false))))
        assert(added.size == 1, "one row for the query login: " + added)
        assert(added.head._2 == "ok", added.head.toString)
    }

    test("postgres query login: a query login that could not be checked warns, and the counts-only detail drops the reason") {
        val reason = "could not connect as the query login: Connection to pg-host-5d8e:5432 refused"
        val added = queryLoginRows(Some(Left(reason)))
        assert(added.size == 1, "one row for the query login: " + added)
        val (id, status, severity, detail, remediation) = added.head
        assert(status == "warn" && severity == "warn", added.head.toString)
        assert(detail.contains(reason), detail)
        assert(remediation.contains("queryUsername") && remediation.contains("queryPassword"), remediation)
        val row = DoctorService.run("full", Set.empty, Map.empty, withQueryLogin(Some(Left(reason))), slots, "1.62.0").checks.find(_.id == id).get
        assert(row.namelessDetail != null && !row.namelessDetail.contains(reason) && !row.namelessDetail.contains("pg-host"), row.namelessDetail)
    }

    test("postgres query login: not part of the boot lines or the quick report") {
        val probes = withQueryLogin(Some(Right(("reader-user-2b6d", true))))
        assert(!DoctorService.runStartup(probes, slots, "1.62.0").exists(_.id == "postgres.query_login"))
        assert(!DoctorService.run("quick", Set.empty, Map.empty, probes, slots, "1.62.0").checks.exists(_.id == "postgres.query_login"))
    }

    // ================================================================ approvals.restricted_approver
    // plans/stories/approval-by-restricted-approver-holds-requester-scope.md,
    // PART R (owner ruling 2026-12-01: D1 (b), the warning only in this
    // release), Step 3 and Acceptance bullet 3 (`DoctorServiceSpec`).
    // `warn` when stored approvals in state executed or failed were decided by
    // a user who is restricted now, for an API key requester other than the
    // platform's own `ui` key (count and approver names), or when
    // CAPABILITY_ENFORCEMENT is log-only with the agent policy, API keys and
    // user sign-in on and a restricted editor exists; `ok` otherwise; `error`
    // never. The fix says to have a user not limited to specific catalogs
    // approve agent requests. Counts-only detail for a caller that does not see
    // the whole installation; startup-safe.
    //
    // Pinned seams (do not exist at dad6405e), on `DoctorService.Probes`, both
    // with an empty default so every Probes implementation keeps compiling and
    // the row is `ok` until LiveProbes overrides them (as apiKeyCapabilities):
    //   /** Every stored user. Throws when the user store cannot be read. */
    //   def users(): List[User] = Nil
    //   /** Stored approvals in state executed or failed. Throws when the
    //     * approval store cannot be read. */
    //   def decidedApprovals(): List[PendingAction] = Nil
    // plus the existing capabilityLogOnly() and governanceControls(). The check
    // is found by id; its class name is not pinned.

    private object Approvers {
        val olga: User = ReplayScopeFixtures.olga // restricted editor, owns Sales
        val pia: User = User("pia", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = InMemoryUserDb.grants("Finance" -> "own"))
        val bob: User = ChatAuthorityFixtures.bob // restricted editor, edits Sales
        val rita: User = ChatAuthorityFixtures.rita // restricted viewer
        val ed: User = ChatAuthorityFixtures.ed // unrestricted editor
        val vic: User = ChatAuthorityFixtures.vic // unrestricted viewer
        val root: User = ChatAuthorityFixtures.root // admin
        val rootFlagged: User = ChatAuthorityFixtures.rootFlagged // admin carrying the restricted flag: never restricted
        val unrestricted: List[User] = List(root, ed, vic, rootFlagged)
        val opsKey: AuditActorInfo = ReplayScopeFixtures.keyActor(ReplayScopeFixtures.opsAgent)
        val salesKey: AuditActorInfo = ReplayScopeFixtures.keyActor(ReplayScopeFixtures.salesDeleter)
        val uiKey: AuditActorInfo = ReplayScopeFixtures.keyActor(ChatAuthorityFixtures.uiLegacy)
    }
    import Approvers._

    private val RestrictedApproverId = "approvals.restricted_approver"

    private def decidedAction(id: String, actor: AuditActorInfo, by: String, state: String = PendingAction.Executed): PendingAction = {
        val now = java.time.Instant.now()
        PendingAction(
            id = id,
            action = "pipeline:delete",
            resourceType = Some("pipeline"),
            resourceName = Some("sales_orders"),
            resourceVersion = None,
            actor = actor,
            reason = Some("cleanup"),
            agentSession = None,
            method = "DELETE",
            path = "/api/v1/pipeline",
            query = Some("pipeline=sales_orders"),
            contentType = None,
            body = None,
            bodyHash = "h-" + id,
            createdAt = now.minusSeconds(600),
            expiresAt = now.plusSeconds(3000),
            state = state,
            decidedBy = Some(by),
            decidedAt = Some(now.minusSeconds(300))
        )
    }

    private def approverProbes(
        people: => List[User],
        approvals: => List[PendingAction],
        logOnly: Boolean = false,
        controls: Map[String, Boolean] = Map("USE_USER_AUTH" -> true, "USE_API_KEYS" -> true, "USE_AUDIT_LOG" -> true, "USE_AGENT_POLICY" -> true)
    ): FakeProbes =
        new FakeProbes(governance = controls) {
            override def users(): List[User] = people
            override def decidedApprovals(): List[PendingAction] = approvals
            override def capabilityLogOnly(): Boolean = logOnly
        }

    private def restrictedApproverCheck(p: FakeProbes): Check = {
        val all = DoctorService.checks(p, slots, "1.65.0", Map.empty)
        all.find(_.id == RestrictedApproverId).getOrElse(fail("no " + RestrictedApproverId + " check in " + all.map(_.id)))
    }

    private def restrictedApproverRow(p: FakeProbes): CheckResult = DoctorService.runOne(restrictedApproverCheck(p))

    /** 7 approvals by olga and 2 by pia for agent keys (executed or failed), plus decisions the row does not count. */
    private val storedByRestricted: List[PendingAction] =
        (1 to 7).toList.map(i =>
            decidedAction("pa_o" + i, if (i % 2 == 0) opsKey else salesKey, "olga", if (i == 7) PendingAction.Failed else PendingAction.Executed)
        ) ++
            List(decidedAction("pa_p1", opsKey, "pia"), decidedAction("pa_p2", opsKey, "pia", PendingAction.Failed)) ++
            List(
                decidedAction("pa_rej", opsKey, "olga", PendingAction.Rejected),
                decidedAction("pa_ui", uiKey, "olga"),
                decidedAction("pa_own_chat", ReplayScopeFixtures.chatActor(olga), "olga"),
                decidedAction("pa_ed", opsKey, "ed"),
                decidedAction("pa_rootf", opsKey, "rootf"),
                decidedAction("pa_gone", opsKey, "someone-deleted")
            )

    private val everyone: List[User] = unrestricted ++ List(olga, pia, rita)

    test("approvals.restricted_approver is ok when no restricted user can decide approvals") {
        val byDefault = restrictedApproverRow(new FakeProbes())
        assert(byDefault.status == "ok" && byDefault.severity == "ok", "the Probes defaults have nothing to report: " + byDefault)
        assert(byDefault.remediation.isEmpty, byDefault.toString)
        // unrestricted users only, approvals by them, even under log-only
        val unrestrictedOnly = restrictedApproverRow(
            approverProbes(
                unrestricted,
                List(decidedAction("pa_e", opsKey, "ed"), decidedAction("pa_r", opsKey, "root"), decidedAction("pa_f", opsKey, "rootf")),
                logOnly = true
            )
        )
        assert(unrestrictedOnly.status == "ok", unrestrictedOnly.toString)
        // a restricted viewer cannot pass the approve route's role gate
        assert(restrictedApproverRow(approverProbes(unrestricted :+ rita, Nil, logOnly = true)).status == "ok")
        // a restricted editor in the default (enforce) mode with no stored approval decided by one
        assert(restrictedApproverRow(approverProbes(everyone :+ bob, Nil)).status == "ok")
    }

    test("approvals.restricted_approver: a stored approval decided by a restricted user for an agent key warns, naming the approver and the count") {
        val r = restrictedApproverRow(approverProbes(everyone, storedByRestricted))
        assert(r.status == "warn" && r.severity == "warn", r.toString)
        assert(r.detail.contains("olga") && r.detail.contains("pia"), "names each approver: " + r.detail)
        assert(r.detail.contains("9"), "counts the 9 approvals decided by restricted users for agent keys: " + r.detail)
        assert(!r.detail.contains("rootf") && !r.detail.contains("someone-deleted"), "an admin and a deleted user are not restricted now: " + r.detail)
        val text = (r.detail + " " + r.remediation).toLowerCase
        assert(text.contains("next release"), "says what the next release does: " + text)
        val fix = r.remediation.toLowerCase
        assert(fix.contains("approve"), r.remediation)
        assert(
            fix.contains("not limited to specific catalogs") || fix.contains("unrestricted"),
            "have a user not limited to specific catalogs approve agent requests: " + r.remediation
        )
    }

    test("approvals.restricted_approver: one stored approval is enough; only executed or failed approvals for keys other than the platform's own count") {
        val one = restrictedApproverRow(approverProbes(everyone, List(decidedAction("pa_one", opsKey, "olga"))))
        assert(one.status == "warn" && one.detail.contains("olga"), one.toString)
        val failed = restrictedApproverRow(approverProbes(everyone, List(decidedAction("pa_failed", salesKey, "olga", PendingAction.Failed))))
        assert(failed.status == "warn", failed.toString)
        // not counted: rejected, pending, approved (in flight) and expired; the ui key; the approver's own chat
        val notCounted = List(
            decidedAction("pa_n1", opsKey, "olga", PendingAction.Rejected),
            decidedAction("pa_n2", opsKey, "olga", PendingAction.Pending),
            decidedAction("pa_n3", opsKey, "olga", PendingAction.Approved),
            decidedAction("pa_n4", opsKey, "olga", PendingAction.Expired),
            decidedAction("pa_n5", uiKey, "olga"),
            decidedAction("pa_n6", ReplayScopeFixtures.chatActor(olga), "olga")
        )
        val r = restrictedApproverRow(approverProbes(everyone, notCounted))
        assert(r.status == "ok", r.toString)
    }

    test("approvals.restricted_approver: an approver who is not restricted now (unrestricted since, an admin, deleted) is not counted") {
        val oldOlga = olga.copy(restricted = false, catalogGrants = null)
        val r = restrictedApproverRow(
            approverProbes(
                unrestricted :+ oldOlga,
                List(decidedAction("pa_was", opsKey, "olga"), decidedAction("pa_adm", opsKey, "rootf"), decidedAction("pa_del", opsKey, "pia"))
            )
        )
        assert(r.status == "ok", r.toString)
    }

    test("approvals.restricted_approver: log-only with the agent policy, API keys and user sign-in on and a restricted editor warns") {
        val r = restrictedApproverRow(approverProbes(unrestricted :+ bob, Nil, logOnly = true))
        assert(r.status == "warn" && r.severity == "warn", r.toString)
        assert(r.detail.toLowerCase.contains("log-only"), "says why: CAPABILITY_ENFORCEMENT=log-only: " + r.detail)
        val fix = r.remediation.toLowerCase
        assert(fix.contains("not limited to specific catalogs") || fix.contains("unrestricted"), r.remediation)
        // each of the three controls off, or enforce mode: nothing to report
        val on = Map("USE_USER_AUTH" -> true, "USE_API_KEYS" -> true, "USE_AUDIT_LOG" -> true, "USE_AGENT_POLICY" -> true)
        for (off <- Seq("USE_AGENT_POLICY", "USE_API_KEYS", "USE_USER_AUTH")) {
            val row = restrictedApproverRow(approverProbes(unrestricted :+ bob, Nil, logOnly = true, controls = on + (off -> false)))
            assert(row.status == "ok", off + " off: " + row)
        }
        assert(restrictedApproverRow(approverProbes(unrestricted :+ bob, Nil, logOnly = false)).status == "ok", "enforce mode")
        // the audit log is not one of the conditions
        assert(restrictedApproverRow(approverProbes(unrestricted :+ bob, Nil, logOnly = true, controls = on + ("USE_AUDIT_LOG" -> false))).status == "warn")
    }

    test("approvals.restricted_approver warns with the reason, never throws, when the user or approval store cannot be read") {
        val usersDown = restrictedApproverRow(approverProbes(throw new RuntimeException("user store down"), storedByRestricted))
        assert(usersDown.status == "warn" && usersDown.severity == "warn", usersDown.toString)
        assert(usersDown.detail.contains("could not") && usersDown.detail.contains("user store down"), usersDown.detail)
        assert(usersDown.remediation.nonEmpty, usersDown.toString)
        val approvalsDown = restrictedApproverRow(approverProbes(everyone, throw new RuntimeException("approval store down")))
        assert(approvalsDown.status == "warn" && approvalsDown.severity == "warn", approvalsDown.toString)
        assert(approvalsDown.detail.contains("could not") && approvalsDown.detail.contains("approval store down"), approvalsDown.detail)
        // run directly too: the check itself catches, it does not rely on runOne's error row
        val direct = restrictedApproverCheck(approverProbes(throw new RuntimeException("user store down"), Nil)).run()
        assert(direct.status == "warn", direct.toString)
    }

    test("approvals.restricted_approver is never an error") {
        val cases: Seq[FakeProbes] = Seq(
            new FakeProbes(),
            approverProbes(everyone, storedByRestricted),
            approverProbes(everyone :+ bob, storedByRestricted, logOnly = true),
            approverProbes(unrestricted :+ bob, Nil, logOnly = true),
            approverProbes(throw new RuntimeException("down"), throw new RuntimeException("down")),
            approverProbes(everyone, throw new RuntimeException("down"), logOnly = true)
        )
        for (p <- cases) {
            val r = restrictedApproverRow(p)
            assert(r.status != "error" && r.severity != "error", r.toString)
        }
    }

    test("approvals.restricted_approver carries a counts-only detail naming no user") {
        val r = restrictedApproverRow(approverProbes(everyone :+ bob, storedByRestricted, logOnly = true))
        assert(r.status == "warn", r.toString)
        assert(r.namelessDetail != null, "a caller that does not see the whole installation gets counts only: " + r)
        for (name <- Seq("olga", "pia", "bob")) assert(!r.namelessDetail.contains(name), name + " in " + r.namelessDetail)
        assert(r.namelessDetail.contains("9"), "still states how many approvals: " + r.namelessDetail)
        val nameless = Report("full", Map.empty, Seq(r)).withoutNames
        assert(nameless.checks.head.detail == r.namelessDetail && nameless.checks.head.status == r.status && nameless.checks.head.remediation == r.remediation)
        for (name <- Seq("olga", "pia", "bob")) assert(!r.remediation.contains(name), "the fix names no user: " + r.remediation)
        // the log-only arm alone names no editor in the counts-only detail
        val logOnly = restrictedApproverRow(approverProbes(unrestricted :+ bob, Nil, logOnly = true))
        assert(logOnly.namelessDetail != null && !logOnly.namelessDetail.contains("bob"), logOnly.toString)
    }

    test("approvals.restricted_approver is startup-safe, in the quick and full reports, and a failing store does not hold boot") {
        val p = approverProbes(everyone, storedByRestricted)
        assert(restrictedApproverCheck(p).startupSafe)
        assert(restrictedApproverCheck(p).optInGroup.isEmpty)
        val fullIds = DoctorService.run("full", Set.empty, Map.empty, p, slots, "1.65.0").checks.map(_.id)
        assert(fullIds.count(_ == RestrictedApproverId) == 1, fullIds.toString)
        assert(fullIds.indexOf(RestrictedApproverId) == fullIds.indexOf("keys.inert_scopes") + 1, "right after keys.inert_scopes: " + fullIds)
        val quickIds = DoctorService.run("quick", Set.empty, Map.empty, p, slots, "1.65.0").checks.map(_.id)
        assert(quickIds.contains(RestrictedApproverId), quickIds.toString)
        val startup = DoctorService.runStartup(p, slots, "1.65.0")
        assert(startup.find(_.id == RestrictedApproverId).exists(_.status == "warn"), "one DOCTOR line at start: " + startup)
        val down = DoctorService.runStartup(approverProbes(throw new RuntimeException("mongo down"), throw new RuntimeException("mongo down")), slots, "1.65.0")
        assert(down.find(_.id == RestrictedApproverId).exists(_.status == "warn"), down.toString)
        // the other checks keep their order around it
        val before = DoctorService.run("full", Set.empty, Map.empty, new FakeProbes(), slots, "1.65.0").checks.map(_.id).filterNot(_ == RestrictedApproverId)
        assert(fullIds.filterNot(_ == RestrictedApproverId) == before)
    }

    // PROPOSED, for the lead to confirm: the story does not bound the detail.
    // As tap.owner_scope: readable with many approvers, still states the totals.
    test("approvals.restricted_approver (proposed bound): many restricted approvers give a bounded detail that still states how many") {
        val many = (1 to 300).toList.map(i =>
            User("restricted-approver-" + i, "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = InMemoryUserDb.grants("Sales" -> "own"))
        )
        val stored = many.map(u => decidedAction("pa_" + u.username, opsKey, u.username))
        val r = restrictedApproverRow(approverProbes(unrestricted ++ many, stored))
        assert(r.status == "warn", r.toString)
        assert(r.detail.length < 4000, "detail is " + r.detail.length + " chars")
        assert(r.detail.contains("300"), "states the total: " + r.detail.take(300))
        assert(r.detail.contains("restricted-approver-1"), "names the first ones: " + r.detail.take(300))
    }

    // Review follow-ups (13caef33): approvers matched under UserStore.normalize,
    // the query filter receives both forms, the window is stated, a full read is
    // stated as a lower bound, and the stored-approvals wording claims only what is true.

    test("approvals.restricted_approver matches approvers by username regardless of case and surrounding whitespace") {
        val olgaUpper = olga.copy(username = "Olga")
        var asked: Set[String] = Set.empty
        val p = new FakeProbes() {
            override def users(): List[User] = unrestricted :+ olgaUpper
            override def decidedApprovalsBy(deciders: Set[String]): List[PendingAction] = {
                asked = deciders
                List(decidedAction("pa_case1", opsKey, " olga "), decidedAction("pa_case2", opsKey, "OLGA"), decidedAction("pa_case3", opsKey, "Olga"))
            }
        }
        val r = restrictedApproverRow(p)
        assert(r.status == "warn", r.toString)
        assert(r.detail.startsWith("3 stored approval(s)"), r.detail)
        assert(r.detail.contains("Olga (3)"), "one approver, named as stored: " + r.detail)
        assert(asked.contains("Olga") && asked.contains("olga"), "the query gets the stored and the normalized name: " + asked)
    }

    test("approvals.restricted_approver states the retention window, and the ok text does not claim more than it read") {
        val p = new FakeProbes() {
            override def users(): List[User] = everyone
            override def approvalRetentionHours(): Option[Int] = Some(72)
        }
        val okRow = restrictedApproverRow(p)
        assert(okRow.status == "ok", okRow.toString)
        assert(okRow.detail.contains("no stored approval") && okRow.detail.contains("72 hours"), okRow.detail)
        val dflt = restrictedApproverRow(approverProbes(everyone, Nil))
        assert(dflt.detail.contains("24 hours by default"), dflt.detail)
        val warnRow = restrictedApproverRow(approverProbes(everyone, storedByRestricted))
        assert(warnRow.detail.contains("24 hours by default") && warnRow.detail.contains("WARN"), warnRow.detail)
        assert(warnRow.detail.contains("limited to specific catalogs now"), warnRow.detail)
        assert(!warnRow.detail.contains("ran with"), "a failed row never ran; the approver may have been restricted since: " + warnRow.detail)
    }

    test("approvals.restricted_approver states a lower bound when a state returned the whole read limit") {
        val full = (1 to PendingActionIO.MaxListLimit).toList.map(i => decidedAction("pa_cap" + i, opsKey, "olga"))
        val r = restrictedApproverRow(approverProbes(everyone, full))
        assert(r.status == "warn", r.toString)
        assert(r.detail.startsWith(PendingActionIO.MaxListLimit + " or more stored approval(s)"), r.detail.take(200))
        val under = restrictedApproverRow(approverProbes(everyone, full.tail))
        assert(!under.detail.contains("or more"), under.detail.take(200))
    }
}
