package ai.datris.audit

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisEnvironment, MongoDBConfig}
import ai.datris.testsupport.GlobalStateFixture

/** Test helper (strict evidence mode): closes the AUDIT_LOG_STRICT gate
  * through the `AuditLog.acceptingWritesOverride` seam, without the shared
  * audit writer thread (plans/stories/server-tests-order-dependent.md,
  * Decision 1). The webhook and the scheduler read only
  * `AuditLog.acceptingWrites`; the real queue filling to its high-water mark is
  * covered by AuditStrictSpec and AuditInterceptorStrictSpec.
  *
  * [[StrictAuditGate.closed]] is a loan: the strict environment, the tenant
  * context, a discarding audit sink and the override are installed inside
  * [[GlobalStateFixture.around]], so all of it is put back when the body
  * returns or throws, and nothing is ever queued for the writer. */
object StrictAuditGate {

    def env(strict: Boolean): DatrisEnvironment = DatrisEnvironment(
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
        useAuditLog = true,
        auditLogTableName = "test-audit-log",
        auditLogEmitLogLine = false,
        auditLogStrict = strict
    )

    /** Runs `body` with the strict environment installed and the gate closed
      * (`AuditLog.acceptingWrites` false); restores everything after. */
    def closed[A](body: => A): A = GlobalStateFixture.around {
        GlobalStateFixture.installEnv(env(strict = true))
        AuditLog.acceptingWritesOverride = java.lang.Boolean.FALSE
        assert(!AuditLog.acceptingWrites, "the gate is closed")
        body
    }

    /** Runs `body` with the strict environment installed and the override
      * removed, so `AuditLog.acceptingWrites` gives its real answer (open while
      * the queue has room), as on the first tick after the audit log recovers;
      * restores everything after. */
    def open[A](body: => A): A = GlobalStateFixture.around {
        GlobalStateFixture.installEnv(env(strict = true))
        AuditLog.acceptingWritesOverride = null
        assert(AuditLog.acceptingWrites, "the gate is open (queue depth " + AuditLog.queueDepth + ")")
        body
    }
}
