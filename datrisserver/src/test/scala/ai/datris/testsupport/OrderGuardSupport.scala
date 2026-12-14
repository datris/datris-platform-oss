package ai.datris.testsupport

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActorInfo, AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.{DatrisEnvironment, TenantContext}
import org.scalatest.{Args, Reporter, Suite}
import org.scalatest.events.{Event, TestCanceled, TestFailed, TestSucceeded}

import java.time.Instant
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import scala.collection.JavaConverters._

/** The process-wide state one suite can leave for the next in the single
  * forked test JVM (plans/stories/server-tests-order-dependent.md): the
  * environment, the tenant thread-local of the calling thread, the five
  * AuditLog test seams, the `datris.*` system properties and the agent
  * policy gate's lookups and body mapper, and the key check's failing
  * secret-store reads ([[ai.datris.util.KeyCheckReadLog]]), and the MongoDB
  * loader's client seam and the save path's two seams. Compared by
  * reference, so "restored" means the very object that was there before. */
final case class GlobalStateSnapshot(
    values: DatrisEnvironment,
    tenant: Option[DatrisEnvironment],
    sink: AnyRef,
    persist: AnyRef,
    acceptingWrites: java.lang.Boolean,
    retryDelayMs: Long,
    strictOfferTimeoutMs: Long,
    datrisProperties: Map[String, String],
    // The agent policy gate's lookups and body mapper
    // (plans/stories/pipeline-delete-policy-override-applies.md).
    policyLookups: AnyRef = ai.datris.policy.PolicyTargets.lookups,
    policyBodyMapper: AnyRef = ai.datris.policy.PolicyTargets.bodyMapper,
    // The key check's failing secret-store reads (an immutable map).
    keyCheckReadLog: Map[String, ai.datris.util.KeyCheckReadLog.Entry] = ai.datris.util.KeyCheckReadLog.state,
    // The MongoDB loader's client seam
    // (plans/stories/mongo-database-name-delete-vs-load.md).
    mongoLoaderClient: AnyRef = ai.datris.util.MongoDBLoader.clientFactoryOverride,
    // The save path's stored-config read and defaults observer (same story, review round 2).
    saveStoredRead: AnyRef = ai.datris.api.PipelineAPIController.saveStoredReadOverride,
    saveDefaultsObserver: AnyRef = ai.datris.api.PipelineAPIController.saveDefaultsObserver,
    // The access ledger's five test seams and the `active` flag start() sets
    // (plans/stories/access-ledger-store-exact-reads.md, Decision 11).
    ledgerSink: AnyRef = ai.datris.ledger.AccessLedger.sinkOverride,
    ledgerPersist: AnyRef = ai.datris.ledger.AccessLedger.persistOverride,
    ledgerAcceptingWrites: java.lang.Boolean = ai.datris.ledger.AccessLedger.acceptingWritesOverride,
    ledgerRetryDelayMs: Long = ai.datris.ledger.AccessLedger.retryDelayMsOverride,
    ledgerCollection: AnyRef = ai.datris.ledger.AccessLedger.collectionOverride,
    ledgerActive: Boolean = ai.datris.ledger.AccessLedger.active,
    // The caller-SQL resolution's time bound (plans/stories/access-ledger-sql-tables.md).
    ledgerSqlResolveTimeoutMs: Long = ai.datris.ledger.AccessLedger.sqlResolveTimeoutMsOverride,
    // The ledger's config-list seam and how many pipeline lists it holds
    // (story 1 review follow-up).
    ledgerConfigList: AnyRef = ai.datris.ledger.AccessLedgerCall.configListOverride,
    ledgerCachedLists: Int = ai.datris.ledger.AccessLedgerCall.pipelineLists.size,
    // The ledger's facets cache (plans/stories/access-ledger-api-mcp-ui.md, review round 1).
    ledgerCachedFacets: Int = ai.datris.ledger.AccessLedgerIO.facetCache.size,
    // The ledger's pgvector-database cache and its secret-read seam (Docker E2E finding A2).
    ledgerPgvectorDatabases: Int = ai.datris.ledger.AccessLedgerCall.pgvectorDatabases.size,
    ledgerPgvectorSecretRead: AnyRef = ai.datris.ledger.AccessLedgerCall.pgvectorSecretReadOverride,
    // The ledger's Postgres-login cache and its seam (review round 1, finding 3).
    ledgerPostgresLogins: Int = ai.datris.ledger.AccessLedgerCall.postgresLogins.size,
    ledgerPostgresLoginRead: AnyRef = ai.datris.ledger.AccessLedgerCall.postgresLoginReadOverride,
    // The pipeline config table seam (a saved or deleted pipeline is seen by the next record).
    pipelineConfigDb: AnyRef = ai.datris.util.PipelineConfigIO.dbOverride,
    // The ledger's list-wait seam (single-flight list reads).
    ledgerListAwait: AnyRef = ai.datris.ledger.AccessLedgerCall.listAwaitOverride
) {

    /** Human-readable differences from `other`, empty when none. */
    def differencesFrom(other: GlobalStateSnapshot): Seq[String] = {
        def same(a: AnyRef, b: AnyRef): Boolean = a eq b
        Seq(
            if (!same(values, other.values)) Some("DatrisEnvironment.values") else None,
            if (tenant.orNull ne other.tenant.orNull) Some("TenantContext") else None,
            if (!same(sink, other.sink)) Some("AuditLog.sinkOverride") else None,
            if (!same(persist, other.persist)) Some("AuditLog.persistOverride") else None,
            if (acceptingWrites != other.acceptingWrites) Some("AuditLog.acceptingWritesOverride") else None,
            if (retryDelayMs != other.retryDelayMs) Some("AuditLog.retryDelayMsOverride") else None,
            if (strictOfferTimeoutMs != other.strictOfferTimeoutMs) Some("AuditLog.strictOfferTimeoutMsOverride") else None,
            if (!same(policyLookups, other.policyLookups)) Some("PolicyTargets.lookups") else None,
            if (!same(policyBodyMapper, other.policyBodyMapper)) Some("PolicyTargets.bodyMapper") else None,
            if (keyCheckReadLog != other.keyCheckReadLog) Some("KeyCheckReadLog.state") else None,
            if (!same(mongoLoaderClient, other.mongoLoaderClient)) Some("MongoDBLoader.clientFactoryOverride") else None,
            if (!same(saveStoredRead, other.saveStoredRead)) Some("PipelineAPIController.saveStoredReadOverride") else None,
            if (!same(saveDefaultsObserver, other.saveDefaultsObserver)) Some("PipelineAPIController.saveDefaultsObserver") else None,
            if (!same(ledgerSink, other.ledgerSink)) Some("AccessLedger.sinkOverride") else None,
            if (!same(ledgerPersist, other.ledgerPersist)) Some("AccessLedger.persistOverride") else None,
            if (ledgerAcceptingWrites != other.ledgerAcceptingWrites) Some("AccessLedger.acceptingWritesOverride") else None,
            if (ledgerRetryDelayMs != other.ledgerRetryDelayMs) Some("AccessLedger.retryDelayMsOverride") else None,
            if (!same(ledgerCollection, other.ledgerCollection)) Some("AccessLedger.collectionOverride") else None,
            if (ledgerActive != other.ledgerActive) Some("AccessLedger.active") else None,
            if (ledgerSqlResolveTimeoutMs != other.ledgerSqlResolveTimeoutMs) Some("AccessLedger.sqlResolveTimeoutMsOverride") else None,
            if (!same(ledgerConfigList, other.ledgerConfigList)) Some("AccessLedgerCall.configListOverride") else None,
            if (ledgerCachedLists != other.ledgerCachedLists)
                Some("AccessLedgerCall.pipelineLists (" + ledgerCachedLists + " vs " + other.ledgerCachedLists + " held)")
            else None,
            if (ledgerCachedFacets != other.ledgerCachedFacets)
                Some("AccessLedgerIO.facetCache (" + ledgerCachedFacets + " vs " + other.ledgerCachedFacets + " held)")
            else None,
            if (ledgerPgvectorDatabases != other.ledgerPgvectorDatabases)
                Some("AccessLedgerCall.pgvectorDatabases (" + ledgerPgvectorDatabases + " vs " + other.ledgerPgvectorDatabases + " held)")
            else None,
            if (!same(ledgerPgvectorSecretRead, other.ledgerPgvectorSecretRead)) Some("AccessLedgerCall.pgvectorSecretReadOverride") else None,
            if (ledgerPostgresLogins != other.ledgerPostgresLogins)
                Some("AccessLedgerCall.postgresLogins (" + ledgerPostgresLogins + " vs " + other.ledgerPostgresLogins + " held)")
            else None,
            if (!same(ledgerPostgresLoginRead, other.ledgerPostgresLoginRead)) Some("AccessLedgerCall.postgresLoginReadOverride") else None,
            if (!same(pipelineConfigDb, other.pipelineConfigDb)) Some("PipelineConfigIO.dbOverride") else None,
            if (!same(ledgerListAwait, other.ledgerListAwait)) Some("AccessLedgerCall.listAwaitOverride") else None,
            if (datrisProperties != other.datrisProperties) Some("datris.* system properties " + datrisProperties + " vs " + other.datrisProperties) else None
        ).flatten
    }
}

object GlobalStateSnapshot {
    def take(): GlobalStateSnapshot = GlobalStateSnapshot(
        DatrisEnvironment.values,
        TenantContext.get(),
        AuditLog.sinkOverride,
        AuditLog.persistOverride,
        AuditLog.acceptingWritesOverride,
        AuditLog.retryDelayMsOverride,
        AuditLog.strictOfferTimeoutMsOverride,
        datrisProperties(),
        ai.datris.policy.PolicyTargets.lookups,
        ai.datris.policy.PolicyTargets.bodyMapper,
        ai.datris.util.KeyCheckReadLog.state,
        ai.datris.util.MongoDBLoader.clientFactoryOverride,
        ai.datris.api.PipelineAPIController.saveStoredReadOverride,
        ai.datris.api.PipelineAPIController.saveDefaultsObserver,
        ai.datris.ledger.AccessLedger.sinkOverride,
        ai.datris.ledger.AccessLedger.persistOverride,
        ai.datris.ledger.AccessLedger.acceptingWritesOverride,
        ai.datris.ledger.AccessLedger.retryDelayMsOverride,
        ai.datris.ledger.AccessLedger.collectionOverride,
        ai.datris.ledger.AccessLedger.active,
        ai.datris.ledger.AccessLedger.sqlResolveTimeoutMsOverride,
        ai.datris.ledger.AccessLedgerCall.configListOverride,
        ai.datris.ledger.AccessLedgerCall.pipelineLists.size,
        ai.datris.ledger.AccessLedgerIO.facetCache.size,
        ai.datris.ledger.AccessLedgerCall.pgvectorDatabases.size,
        ai.datris.ledger.AccessLedgerCall.pgvectorSecretReadOverride,
        ai.datris.ledger.AccessLedgerCall.postgresLogins.size,
        ai.datris.ledger.AccessLedgerCall.postgresLoginReadOverride,
        ai.datris.util.PipelineConfigIO.dbOverride,
        ai.datris.ledger.AccessLedgerCall.listAwaitOverride
    )

    def datrisProperties(): Map[String, String] =
        System.getProperties.stringPropertyNames().asScala.filter(_.startsWith("datris.")).map(k => k -> System.getProperty(k)).toMap

    /** Puts `s` back (the guard specs' own cleanup; not the fixture under test). */
    def restore(s: GlobalStateSnapshot): Unit = {
        DatrisEnvironment.values = s.values
        s.tenant match {
            case Some(t) => TenantContext.set(t)
            case None => TenantContext.clear()
        }
        AuditLog.sinkOverride = s.sink.asInstanceOf[AuditEntry => Unit]
        AuditLog.persistOverride = s.persist.asInstanceOf[AuditEntry => Unit]
        AuditLog.acceptingWritesOverride = s.acceptingWrites
        AuditLog.retryDelayMsOverride = s.retryDelayMs
        AuditLog.strictOfferTimeoutMsOverride = s.strictOfferTimeoutMs
        ai.datris.policy.PolicyTargets.lookups = s.policyLookups.asInstanceOf[ai.datris.policy.PolicyTargets.Lookups]
        ai.datris.policy.PolicyTargets.bodyMapper = s.policyBodyMapper.asInstanceOf[com.fasterxml.jackson.databind.ObjectMapper]
        ai.datris.util.KeyCheckReadLog.state = s.keyCheckReadLog
        ai.datris.util.MongoDBLoader.clientFactoryOverride = s.mongoLoaderClient.asInstanceOf[() => com.mongodb.client.MongoClient]
        ai.datris.api.PipelineAPIController.saveStoredReadOverride = s.saveStoredRead.asInstanceOf[String => ai.datris.model.PipelineConfig]
        ai.datris.api.PipelineAPIController.saveDefaultsObserver = s.saveDefaultsObserver.asInstanceOf[ai.datris.model.PipelineConfig => Unit]
        ai.datris.ledger.AccessLedger.sinkOverride = s.ledgerSink.asInstanceOf[ai.datris.ledger.AccessRecord => Unit]
        ai.datris.ledger.AccessLedger.persistOverride = s.ledgerPersist.asInstanceOf[ai.datris.ledger.AccessRecord => Unit]
        ai.datris.ledger.AccessLedger.acceptingWritesOverride = s.ledgerAcceptingWrites
        ai.datris.ledger.AccessLedger.retryDelayMsOverride = s.ledgerRetryDelayMs
        ai.datris.ledger.AccessLedger.collectionOverride = s.ledgerCollection.asInstanceOf[String => com.mongodb.client.MongoCollection[org.bson.Document]]
        ai.datris.ledger.AccessLedger.active = s.ledgerActive
        ai.datris.ledger.AccessLedger.sqlResolveTimeoutMsOverride = s.ledgerSqlResolveTimeoutMs
        ai.datris.ledger.AccessLedgerCall.configListOverride = s.ledgerConfigList.asInstanceOf[String => Seq[ai.datris.model.PipelineConfig]]
        if (s.ledgerCachedLists == 0) ai.datris.ledger.AccessLedgerCall.pipelineLists.clear()
        if (s.ledgerCachedFacets == 0) ai.datris.ledger.AccessLedgerIO.facetCache.clear()
        if (s.ledgerPgvectorDatabases == 0) ai.datris.ledger.AccessLedgerCall.pgvectorDatabases.clear()
        ai.datris.ledger.AccessLedgerCall.pgvectorSecretReadOverride =
            s.ledgerPgvectorSecretRead.asInstanceOf[String => scala.util.Try[Option[java.util.Map[String, String]]]]
        if (s.ledgerPostgresLogins == 0) ai.datris.ledger.AccessLedgerCall.postgresLogins.clear()
        ai.datris.ledger.AccessLedgerCall.postgresLoginReadOverride = s.ledgerPostgresLoginRead.asInstanceOf[String => scala.util.Try[Set[String]]]
        ai.datris.util.PipelineConfigIO.dbOverride = s.pipelineConfigDb.asInstanceOf[ai.datris.util.NoSQLDbUtility]
        ai.datris.ledger.AccessLedgerCall.listAwaitOverride = s.ledgerListAwait.asInstanceOf[
            (java.util.concurrent.CompletableFuture[Either[String, Seq[ai.datris.model.PipelineConfig]]], Long) => Option[
                Either[String, Seq[ai.datris.model.PipelineConfig]]
            ]
        ]
        val now = datrisProperties()
        (now.keySet -- s.datrisProperties.keySet).foreach(System.clearProperty)
        s.datrisProperties.foreach { case (k, v) => System.setProperty(k, v) }
    }
}

/** Runs one named test of `suite` in this thread and collects its outcome. */
object NestedRun {
    final case class Outcome(succeeded: Seq[String], failed: Seq[String], canceled: Seq[String], elapsedMs: Long) {
        def summary: String = "succeeded=" + succeeded + " failed=" + failed + " canceled=" + canceled + " in " + elapsedMs + " ms"
    }

    def apply(suite: Suite, testName: Option[String]): Outcome = {
        val events = new ConcurrentLinkedQueue[Event]()
        val reporter = new Reporter { def apply(e: Event): Unit = events.add(e) }
        val t0 = System.nanoTime()
        suite.run(testName, Args(reporter))
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        val all = events.asScala.toList
        Outcome(
            all.collect { case e: TestSucceeded => e.testName },
            all.collect { case e: TestFailed => e.testName + ": " + e.message },
            all.collect { case e: TestCanceled => e.testName + ": " + e.message },
            ms
        )
    }
}

/** Holds the process-wide audit writer thread inside one persist call, the
  * way a sink-less entry leaked by an earlier suite holds it for 30-60 s on
  * the fixtures' dead Mongo URL, and leaves one more entry queued behind it.
  * While held, `AuditLog.queueDepth` moves only when something submits.
  * [[release]] lets the writer go, drains the queue and puts back every piece
  * of global state it found. */
final class HeldAuditWriter private () {
    private val before = GlobalStateSnapshot.take()
    private val entered = new CountDownLatch(1)
    private val released = new CountDownLatch(1)

    /** Audit on, not strict: a failed persist is dropped, never retried. */
    val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv().copy(useApiKeys = false)

    private val hold: AuditEntry => Unit = (e: AuditEntry) =>
        if (e.action == HeldAuditWriter.HoldAction) {
            entered.countDown()
            released.await(120, TimeUnit.SECONDS)
            ()
        }

    private def submit(action: String): Boolean =
        AuditLog.submit(AuditEntry(Instant.now(), AuditActorInfo.System, "test", action, None, None, "success", tableName = "test-audit-log"))

    private def start(): Unit = {
        DatrisEnvironment.values = env
        TenantContext.clear()
        AuditLog.sinkOverride = null
        AuditLog.acceptingWritesOverride = null
        AuditLog.persistOverride = hold
        if (!submit(HeldAuditWriter.HoldAction)) throw new AssertionError("the audit log refused the hold entry (shutdown flush already ran in this JVM?)")
        if (!entered.await(10, TimeUnit.SECONDS))
            throw new AssertionError(
                "the audit writer did not reach the hold entry within 10 s (queue depth " + AuditLog.queueDepth + "): entries leaked by an earlier suite are ahead of it"
            )
        if (!submit(HeldAuditWriter.QueuedAction)) throw new AssertionError("the audit log refused the queued entry")
        assert(AuditLog.queueDepth >= 1, "an entry is queued behind the held one")
    }

    /** Lets the writer go, drains what is queued (persisted nowhere) and
      * restores the state found at [[HeldAuditWriter.hold]]. */
    def release(): Unit = {
        try {
            AuditLog.persistOverride = (_: AuditEntry) => ()
            AuditLog.retryDelayMsOverride = 1L
            DatrisEnvironment.values = env
            released.countDown()
            val deadline = System.currentTimeMillis() + 10000L
            while (AuditLog.queueDepth > 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
            Thread.sleep(50) // the writer finishes the entry it took last
        } finally GlobalStateSnapshot.restore(before)
    }
}

object HeldAuditWriter {
    val HoldAction = "order-guard-hold"
    val QueuedAction = "order-guard-queued"

    /** Installs an audit-on environment, holds the writer, queues one entry. */
    def hold(): HeldAuditWriter = {
        val h = new HeldAuditWriter()
        try h.start()
        catch { case t: Throwable => h.release(); throw t }
        h
    }
}
