package ai.datris.testsupport

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditLog
import ai.datris.model.DatrisEnvironment
import org.scalatest.Reporter
import org.scalatest.events.{Event, RunStarting, SuiteAborted, SuiteCompleted}

import java.io.{File, FileOutputStream, OutputStreamWriter}
import java.nio.charset.StandardCharsets

/** Report-only leak detector (plans/stories/server-tests-order-dependent.md,
  * Decision 5), registered in build.sbt with ScalaTest's `-C`.
  *
  * When the run starts it empties `out` and takes the `datris.*` system
  * properties as the baseline. After each suite (completed or aborted) it
  * appends one line per piece of process-wide state the suite left behind:
  * `DatrisEnvironment.values` not null, an `AuditLog` test seam set,
  * `AuditLog.queueDepth` above 0, a failing path left in `KeyCheckReadLog`, an `AccessLedger` test seam set
  * or the ledger left active, `AccessLedger.queueDepth` or
  * `AccessLedger.pendingSqlResolutions` above 0, `AccessLedgerIO.facetCache` left filled,
  * a `datris.*` system property that differs from the baseline.
  *
  * ScalaTest delivers events on its own dispatch thread, so this cannot see
  * the test thread's `TenantContext` and checks only process-wide state. It
  * never throws: a reporter failure must not fail the run. */
class GlobalStateLeakReporter(out: File) extends Reporter {

    /** What `-C` instantiates: `datrisserver/target/global-state-leaks.txt`.
      * The forked test JVM runs in the repository root (sbt's default working
      * directory for a fork), so the server module's target is chosen when
      * it is there, and `target/` otherwise (a run from inside the module). */
    def this() = this(GlobalStateLeakReporter.defaultFile)

    @volatile private var baseline: Map[String, String] = GlobalStateSnapshot.datrisProperties()

    def apply(event: Event): Unit =
        try event match {
                case _: RunStarting =>
                    baseline = GlobalStateSnapshot.datrisProperties()
                    write(Nil, append = false)
                case e: SuiteCompleted => check(e.suiteClassName.getOrElse(e.suiteName))
                case e: SuiteAborted => check(e.suiteClassName.getOrElse(e.suiteName))
                case _ => ()
            }
        catch { case _: Throwable => () }

    private def check(suite: String): Unit = {
        val found = leaks()
        if (found.nonEmpty) write(found.map(suite + ": " + _), append = true)
    }

    private def leaks(): Seq[String] = {
        val props = GlobalStateSnapshot.datrisProperties()
        val changedProps = (props.keySet ++ baseline.keySet).toSeq.sorted.filter(k => props.get(k) != baseline.get(k))
        Seq(
            if (DatrisEnvironment.values != null) Some("DatrisEnvironment.values is set") else None,
            if (AuditLog.sinkOverride != null) Some("AuditLog.sinkOverride is set") else None,
            if (AuditLog.persistOverride != null) Some("AuditLog.persistOverride is set") else None,
            if (AuditLog.acceptingWritesOverride != null) Some("AuditLog.acceptingWritesOverride is set") else None,
            if (AuditLog.retryDelayMsOverride != -1L) Some("AuditLog.retryDelayMsOverride is set") else None,
            if (AuditLog.strictOfferTimeoutMsOverride != -1L) Some("AuditLog.strictOfferTimeoutMsOverride is set") else None,
            Some(AuditLog.queueDepth).filter(_ > 0).map(d => "AuditLog.queueDepth is " + d),
            if (ai.datris.util.MongoDBLoader.clientFactoryOverride != null) Some("MongoDBLoader.clientFactoryOverride is set") else None,
            if (ai.datris.api.PipelineAPIController.saveStoredReadOverride != null) Some("PipelineAPIController.saveStoredReadOverride is set") else None,
            if (ai.datris.api.PipelineAPIController.saveDefaultsObserver != null) Some("PipelineAPIController.saveDefaultsObserver is set") else None,
            if (ai.datris.ledger.AccessLedger.sinkOverride != null) Some("AccessLedger.sinkOverride is set") else None,
            if (ai.datris.ledger.AccessLedger.persistOverride != null) Some("AccessLedger.persistOverride is set") else None,
            if (ai.datris.ledger.AccessLedger.acceptingWritesOverride != null) Some("AccessLedger.acceptingWritesOverride is set") else None,
            if (ai.datris.ledger.AccessLedger.retryDelayMsOverride != -1L) Some("AccessLedger.retryDelayMsOverride is set") else None,
            if (ai.datris.ledger.AccessLedger.collectionOverride != null) Some("AccessLedger.collectionOverride is set") else None,
            if (ai.datris.ledger.AccessLedger.sqlResolveTimeoutMsOverride != -1L) Some("AccessLedger.sqlResolveTimeoutMsOverride is set") else None,
            if (ai.datris.ledger.AccessLedger.active) Some("AccessLedger.active is true (start() ran and was not put back)") else None,
            if (ai.datris.ledger.AccessLedgerCall.configListOverride != null) Some("AccessLedgerCall.configListOverride is set") else None,
            if (ai.datris.ledger.AccessLedgerCall.pipelineLists.size > 0)
                Some("AccessLedgerCall.pipelineLists holds " + ai.datris.ledger.AccessLedgerCall.pipelineLists.size + " list(s)")
            else None,
            if (ai.datris.ledger.AccessLedgerIO.facetCache.size > 0)
                Some("AccessLedgerIO.facetCache holds " + ai.datris.ledger.AccessLedgerIO.facetCache.size + " entr(ies)")
            else None,
            if (ai.datris.ledger.AccessLedgerCall.pgvectorDatabases.size > 0)
                Some("AccessLedgerCall.pgvectorDatabases holds " + ai.datris.ledger.AccessLedgerCall.pgvectorDatabases.size + " entr(ies)")
            else None,
            if (ai.datris.ledger.AccessLedgerCall.pgvectorSecretReadOverride != null) Some("AccessLedgerCall.pgvectorSecretReadOverride is set") else None,
            if (ai.datris.ledger.AccessLedgerCall.postgresLogins.size > 0)
                Some("AccessLedgerCall.postgresLogins holds " + ai.datris.ledger.AccessLedgerCall.postgresLogins.size + " entr(ies)")
            else None,
            if (ai.datris.ledger.AccessLedgerCall.postgresLoginReadOverride != null) Some("AccessLedgerCall.postgresLoginReadOverride is set") else None,
            if (ai.datris.util.PipelineConfigIO.dbOverride != null) Some("PipelineConfigIO.dbOverride is set") else None,
            if (ai.datris.ledger.AccessLedgerCall.listAwaitOverride != null) Some("AccessLedgerCall.listAwaitOverride is set") else None,
            Some(ai.datris.ledger.AccessLedger.queueDepth).filter(_ > 0).map(d => "AccessLedger.queueDepth is " + d),
            Some(ai.datris.ledger.AccessLedger.pendingSqlResolutions).filter(_ > 0).map(d => "AccessLedger.pendingSqlResolutions is " + d),
            if (ai.datris.util.ServerReadiness.starting) Some("ServerReadiness is starting (the /api/ gate is shut)") else None,
            Some(ai.datris.util.KeyCheckReadLog.state.keys.toSeq.sorted).filter(_.nonEmpty).map(p => "KeyCheckReadLog has failing paths: " + p.mkString(", "))
        ).flatten ++ changedProps.map(k => "system property " + k + " changed: " + baseline.get(k) + " -> " + props.get(k))
    }

    private def write(lines: Seq[String], append: Boolean): Unit = synchronized {
        Option(out.getAbsoluteFile.getParentFile).foreach(_.mkdirs())
        val w = new OutputStreamWriter(new FileOutputStream(out, append), StandardCharsets.UTF_8)
        try lines.foreach(l => w.write(l + "\n"))
        finally w.close()
    }
}

object GlobalStateLeakReporter {
    def defaultFile: File = {
        val module = new File("datrisserver")
        if (new File(module, "src/test/scala").isDirectory) new File(module, "target/global-state-leaks.txt")
        else new File("target/global-state-leaks.txt")
    }
}
