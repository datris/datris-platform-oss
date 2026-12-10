package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.VersionApproval
import ai.datris.model.{PipelineStatusRollup, TapConfig}
import ai.datris.testsupport.GlobalStateFixture
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.JavaConverters._

/** Story plans/stories/approved-request-version-author.md (lead ruling): the
  * ordered catalog enable runs on its own worker thread, so the approval
  * stamp of the approved request that started it is carried into that
  * thread with the scoped form (`VersionApproval.within`): its enable
  * versions record `approvedBy`, and the stamp is gone when the job ends,
  * also when the job's body throws. */
class CatalogEnableJobApprovalSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    override def beforeEach(): Unit = {
        VersionApproval.end()
        GlobalStateFixture.installEnv(CatalogEnableJobSpec.env)
    }

    override def afterEach(): Unit = VersionApproval.end()

    private def tap(name: String, catalog: String): TapConfig =
        TapConfig(
            name = name,
            description = "d",
            targetPipeline = null,
            catalog = catalog,
            enabled = false,
            scriptKind = "http",
            endpointUrl = "https://source.example/" + name
        )

    /** One tap; records, inside the job, the approver its enable would write, and the stamp the thread holds after the job's work. */
    private class Deps(t: TapConfig) extends CatalogEnableJob.Deps {
        @volatile var stored: TapConfig = t
        val seen = new ConcurrentLinkedQueue[(String, String)]()
        @volatile var workerThread: Thread = _
        override def read(name: String): TapConfig = stored
        override def test(tap: TapConfig): TapScriptResult = {
            stored = tap.copy(lastTestRunStatus = "success", lastTestRunScriptId = TapScriptIdentity.of(tap, _ => None).orNull)
            TapScriptResult(staged = null, recordCount = 1, error = null, publisherToken = null)
        }
        override def enable(tap: TapConfig, note: String, actor: String): Unit = {
            workerThread = Thread.currentThread()
            seen.add((actor, VersionApproval.approvedByFor(actor)))
            stored = tap
        }
        override def run(tap: TapConfig): TapScriptResult = TapScriptResult(staged = null, recordCount = 1, error = null, publisherToken = null)
        override def rollup(publisherToken: String): PipelineStatusRollup =
            PipelineStatusRollup(allDone = true, status = "processed", jobs = new java.util.ArrayList())
        override def pollIntervalMs: Long = 10L
        override def waitTimeoutMs: Long = 30000L
    }

    private def awaitFinished(catalog: String): CatalogEnableJob.Job = {
        val deadline = System.currentTimeMillis() + 30000L
        while (true) {
            val j = CatalogEnableJob.status(catalog)
            if (j.exists(_.finishedAt.isDefined)) return j.get
            if (System.currentTimeMillis() > deadline) fail("job for " + catalog + " did not finish: " + j)
            Thread.sleep(10)
        }
        throw new IllegalStateException
    }

    private def startWith(catalog: String, actor: String): Deps = {
        val deps = new Deps(tap("t-" + catalog, catalog))
        val started = CatalogEnableJob.start(catalog, actor, TapDependencies.order(Seq(deps.stored)), deps)
        assert(started.isRight, started.toString)
        awaitFinished(catalog)
        deps
    }

    test("a job started inside an approved request's stamp records the approver on its enable versions") {
        val deps = VersionApproval.within(Some(VersionApproval.Stamp("k1", "root")))(startWith("cej-approval-1-" + System.nanoTime(), "k1"))
        assert(deps.seen.asScala.toList == List(("k1", "root")), deps.seen.toString)
        assert(deps.workerThread != null && (deps.workerThread ne Thread.currentThread()), "the enable ran on the job's own thread")
    }

    test("a job started outside a replay, or for another actor than the stamp's, records no approver") {
        val plain = startWith("cej-approval-2-" + System.nanoTime(), "k1")
        assert(plain.seen.asScala.toList == List(("k1", null)), plain.seen.toString)
        val other = VersionApproval.within(Some(VersionApproval.Stamp("k1", "root")))(startWith("cej-approval-3-" + System.nanoTime(), "system"))
        assert(other.seen.asScala.toList == List(("system", null)), other.seen.toString)
    }

    test("the stamp is visible inside the job's body and gone after it, on the same thread") {
        val stamp = Some(VersionApproval.Stamp("k1", "root"))
        var inside: Option[VersionApproval.Stamp] = None
        CatalogEnableJob.inJobThread(None, stamp)(inside = VersionApproval.stamp)
        assert(inside == stamp)
        assert(VersionApproval.stamp.isEmpty, "the stamp outlived the job on its thread")
    }

    test("the stamp is gone after a job body that throws, and a thread's earlier stamp is restored") {
        intercept[IllegalStateException] {
            CatalogEnableJob.inJobThread(None, Some(VersionApproval.Stamp("k1", "root")))(throw new IllegalStateException("job failed"))
        }
        assert(VersionApproval.stamp.isEmpty, "the stamp outlived a job that threw")
        VersionApproval.within(Some(VersionApproval.Stamp("earlier", "ed"))) {
            intercept[IllegalStateException] {
                CatalogEnableJob.inJobThread(None, Some(VersionApproval.Stamp("k1", "root")))(throw new IllegalStateException("job failed"))
            }
            assert(VersionApproval.stamp.contains(VersionApproval.Stamp("earlier", "ed")))
        }
    }

    test("the job's worker thread holds no stamp after the job ends") {
        val catalog = "cej-approval-4-" + System.nanoTime()
        val after = new ConcurrentLinkedQueue[Option[VersionApproval.Stamp]]()
        val deps = new Deps(tap("t-" + catalog, catalog)) {
            override def enable(tap: TapConfig, note: String, actor: String): Unit = {
                super.enable(tap, note, actor)
                // what this worker thread will hold once the job body ends, checked from the same thread
                val t = Thread.currentThread()
                after.add(VersionApproval.stamp)
                assert(t eq workerThread)
            }
        }
        VersionApproval.within(Some(VersionApproval.Stamp("k1", "root"))) {
            assert(CatalogEnableJob.start(catalog, "k1", TapDependencies.order(Seq(deps.stored)), deps).isRight)
        }
        awaitFinished(catalog)
        assert(after.asScala.toList == List(Some(VersionApproval.Stamp("k1", "root"))), "visible inside the job")
        deps.workerThread.join(5000)
        assert(!deps.workerThread.isAlive, "the job's thread ends with the job: no pool thread carries the stamp into a next task")
    }
}
