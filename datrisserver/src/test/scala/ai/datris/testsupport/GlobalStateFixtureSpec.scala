package ai.datris.testsupport

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditActorInfo, AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.{DatrisEnvironment, TenantContext}
import com.mongodb.ConnectionString
import org.scalatest.funsuite.AnyFunSuite

import java.lang.reflect.InvocationTargetException
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.JavaConverters._

/** plans/stories/server-tests-order-dependent.md, Decision 3 and Acceptance 4.
  *
  * Seam this spec is written against (reflection, so the tree compiles before
  * it exists):
  * {{{
  * package ai.datris.testsupport
  * trait GlobalStateFixture extends org.scalatest.TestSuiteMixin { ... }   // wraps each test in GlobalStateFixture.around
  * object GlobalStateFixture {
  *   def around[A](body: => A): A                 // snapshot, run, restore in finally
  *   def installEnv(e: DatrisEnvironment): Unit    // values + TenantContext; audit on => a sink unless one is set
  * }
  * }}}
  * `around` snapshots and restores `DatrisEnvironment.values`, the calling
  * thread's `TenantContext`, the five `AuditLog` overrides and every `datris.*`
  * system property (set, changed or removed inside the body). */
class GlobalStateFixtureSpec extends AnyFunSuite {

    private val FixtureClass = "ai.datris.testsupport.GlobalStateFixture"

    private def companion: AnyRef = {
        val cls =
            try Class.forName(FixtureClass + "$")
            catch { case _: ClassNotFoundException => fail(FixtureClass + " (object) does not exist yet") }
        cls.getField("MODULE$").get(null)
    }

    private def method(name: String, paramType: Class[_]) =
        try companion.getClass.getMethod(name, paramType)
        catch { case _: NoSuchMethodException => fail(FixtureClass + "." + name + "(" + paramType.getSimpleName + ") does not exist") }

    /** GlobalStateFixture.around(body); rethrows what the body threw. */
    private def around[A](body: => A): A = {
        val m = method("around", classOf[Function0[_]])
        try m.invoke(companion, (() => body): Function0[A]).asInstanceOf[A]
        catch { case e: InvocationTargetException => throw e.getCause }
    }

    private def installEnv(e: DatrisEnvironment): Unit = {
        val m = method("installEnv", classOf[DatrisEnvironment])
        try { m.invoke(companion, e); () }
        catch { case ex: InvocationTargetException => throw ex.getCause }
    }

    private def entry(action: String): AuditEntry =
        AuditEntry(Instant.now(), AuditActorInfo.System, "test", action, None, None, "success", tableName = "test-audit-log")

    private val envA = ScopeDenialFixtures.auditEnv().copy(environment = "gsf-before-values", useAuditLog = false)
    private val envB = ScopeDenialFixtures.auditEnv().copy(environment = "gsf-before-tenant", useAuditLog = false)
    private val envInside = ScopeDenialFixtures.auditEnv().copy(environment = "gsf-inside", useAuditLog = false)

    private val sinkBefore: AuditEntry => Unit = (_: AuditEntry) => ()
    private val persistBefore: AuditEntry => Unit = (_: AuditEntry) => ()

    /** Puts a distinct, non-default value in every piece of global state. */
    private def installBefore(): Unit = {
        DatrisEnvironment.values = envA
        TenantContext.set(envB)
        AuditLog.sinkOverride = sinkBefore
        AuditLog.persistOverride = persistBefore
        AuditLog.acceptingWritesOverride = java.lang.Boolean.TRUE
        AuditLog.retryDelayMsOverride = 7L
        AuditLog.strictOfferTimeoutMsOverride = 11L
        System.setProperty("datris.test.gsf.changed", "before")
        System.setProperty("datris.test.gsf.removed", "before")
        System.clearProperty("datris.test.gsf.added")
    }

    /** Changes every piece of global state inside the body. */
    private def changeEverything(): Unit = {
        DatrisEnvironment.values = envInside
        TenantContext.set(envInside)
        AuditLog.sinkOverride = (_: AuditEntry) => ()
        AuditLog.persistOverride = (_: AuditEntry) => ()
        AuditLog.acceptingWritesOverride = java.lang.Boolean.FALSE
        AuditLog.retryDelayMsOverride = 5L
        AuditLog.strictOfferTimeoutMsOverride = 3L
        ai.datris.util.KeyCheckReadLog.state = Map("gsf/api-keys" -> ai.datris.util.KeyCheckReadLog.Entry(1L, 1L, 0L))
        System.setProperty("datris.test.gsf.changed", "inside")
        System.clearProperty("datris.test.gsf.removed")
        System.setProperty("datris.test.gsf.added", "inside")
    }

    private def withOwnCleanup(f: => Unit): Unit = {
        val saved = GlobalStateSnapshot.take()
        try f
        finally {
            GlobalStateSnapshot.restore(saved)
            Seq("datris.test.gsf.changed", "datris.test.gsf.removed", "datris.test.gsf.added").foreach(System.clearProperty)
        }
    }

    test("GlobalStateFixture is a ScalaTest suite mixin") {
        val cls =
            try Class.forName(FixtureClass)
            catch { case _: ClassNotFoundException => fail(FixtureClass + " (trait) does not exist yet") }
        assert(cls.isInterface, FixtureClass + " is a trait")
        assert(classOf[org.scalatest.SuiteMixin].isAssignableFrom(cls), FixtureClass + " mixes into a suite")
    }

    test("restores values, the tenant context, the audit overrides and system properties when the test throws") {
        withOwnCleanup {
            method("around", classOf[Function0[_]]) // fail on a missing seam before intercept can swallow it
            installBefore()
            val before = GlobalStateSnapshot.take()
            val boom = new RuntimeException("body failed")
            val thrown = intercept[RuntimeException](around[Unit] { changeEverything(); throw boom })
            assert(thrown eq boom, "around rethrows what the body threw")
            val diff = GlobalStateSnapshot.take().differencesFrom(before)
            assert(diff.isEmpty, "not restored: " + diff.mkString(", "))
        }
    }

    test("restores the same state when the test returns normally, and passes its result through") {
        withOwnCleanup {
            installBefore()
            val before = GlobalStateSnapshot.take()
            val r = around { changeEverything(); 42 }
            assert(r == 42)
            val diff = GlobalStateSnapshot.take().differencesFrom(before)
            assert(diff.isEmpty, "not restored: " + diff.mkString(", "))
        }
    }

    test("restores an all-default state: no environment, no tenant context, no overrides") {
        withOwnCleanup {
            GlobalStateSnapshot.restore(GlobalStateSnapshot(null, None, null, null, null, -1L, -1L, GlobalStateSnapshot.datrisProperties()))
            val before = GlobalStateSnapshot.take()
            around { changeEverything() }
            val diff = GlobalStateSnapshot.take().differencesFrom(before)
            assert(diff.isEmpty, "not restored: " + diff.mkString(", "))
        }
    }

    test("installEnv installs the environment in values and the tenant context") {
        withOwnCleanup {
            around {
                installEnv(envInside)
                assert(DatrisEnvironment.values eq envInside)
                assert(TenantContext.get().exists(_ eq envInside))
            }
        }
    }

    test("an audit-on environment installed through the fixture queues nothing (AuditLog.queueDepth stays 0)") {
        withOwnCleanup {
            AuditLog.sinkOverride = null
            val reachedWriter = new ConcurrentLinkedQueue[AuditEntry]()
            around {
                // Anything that got past the sink would reach this persist step.
                AuditLog.persistOverride = (e: AuditEntry) => { if (e.action.startsWith("gsf-")) reachedWriter.add(e); () }
                installEnv(ScopeDenialFixtures.auditEnv())
                assert(AuditLog.enabled, "the environment has the audit log on")
                assert(AuditLog.sinkOverride != null, "an audit-on environment came with no sink")
                val depthBefore = AuditLog.queueDepth
                (1 to 20).foreach { i =>
                    assert(AuditLog.submit(entry("gsf-" + i)))
                    assert(AuditLog.queueDepth <= depthBefore, "entry " + i + " was queued for the real writer")
                }
                AuditLog.system("test", "gsf-system")
                Thread.sleep(300)
                assert(reachedWriter.isEmpty, "entries reached the real audit writer: " + reachedWriter.asScala.map(_.action).toList)
            }
            assert(AuditLog.sinkOverride == null, "the fixture's sink is removed with the rest of the state")
        }
    }

    test("an audit-on environment installed through the fixture keeps a sink the test already installed") {
        withOwnCleanup {
            val mine = new ConcurrentLinkedQueue[AuditEntry]()
            around {
                AuditLog.sinkOverride = (e: AuditEntry) => { mine.add(e); () }
                installEnv(ScopeDenialFixtures.auditEnv())
                assert(AuditLog.submit(entry("gsf-collected")))
            }
            assert(mine.asScala.map(_.action).toList == List("gsf-collected"), "the test's own collecting sink was replaced")
        }
    }

    private def assertGivesUpFast(label: String, url: String): Unit = {
        val cs = new ConnectionString(url)
        assert(
            cs.getServerSelectionTimeout != null && cs.getServerSelectionTimeout.intValue() <= 200,
            label + " serverSelectionTimeoutMS: " + cs.getServerSelectionTimeout
        )
        assert(cs.getConnectTimeout != null && cs.getConnectTimeout.intValue() <= 200, label + " connectTimeoutMS: " + cs.getConnectTimeout)
    }

    test("the shared audit fixture's Mongo URL gives up within 200 ms (a missed suite costs under a second, not 60 s)") {
        assertGivesUpFast("ScopeDenialFixtures.auditEnv", ScopeDenialFixtures.auditEnv().mongoDbConfig.connectionString)
    }

    test("the user-db fixture's Mongo URL gives up within 200 ms (at this head it is the URL the shared client is bound to)") {
        // AuditApprovalRowSpec reaches PolicyGate.currentVersion -> PipelineConfigIO.read
        // through ApprovalsAPIController with InMemoryUserDb.env installed, which
        // builds the process-wide lazy NoSQLDbUtil on this URL for the rest of the run.
        assertGivesUpFast("InMemoryUserDb.env", ai.datris.util.InMemoryUserDb.env(useAuditLog = true).mongoDbConfig.connectionString)
    }
}
