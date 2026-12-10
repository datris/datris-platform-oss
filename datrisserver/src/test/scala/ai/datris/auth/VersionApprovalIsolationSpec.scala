package ai.datris.auth

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.config.PolicyInterceptor
import ai.datris.config.ReplayScopeFixtures.{call, handler, Resp}
import ai.datris.model.{EntityVersion, TapConfig}
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{InMemoryUserDb, TapScriptAuthorWorld}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

/** Story plans/stories/approved-request-version-author.md: the approver the
  * versioned writers record (`approvedBy`) travels on a thread-confined
  * [[VersionApproval]]. It must never reach another request or thread
  * (this codebase has had a per-request identity leak across async
  * requests): cleared after a throw, nested blocks restored, invisible to
  * another thread, never recorded for another actor, and cleared by
  * PolicyInterceptor at the start of every request, on completion and when
  * the request goes async. */
class VersionApprovalIsolationSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    override def beforeEach(): Unit = {
        VersionApproval.end()
        GlobalStateFixture.installEnv(InMemoryUserDb.env())
    }
    override def afterEach(): Unit = VersionApproval.end()

    private val k1Root = Some(VersionApproval.Stamp("k1", "root"))

    private def jl(xs: String*): java.util.List[String] = new java.util.ArrayList[String](java.util.Arrays.asList(xs: _*))

    private val base = TapConfig(
        name = "iso-tap",
        description = "d",
        scriptPath = "tap-scripts/iso-tap_aaaa1111.py",
        targetPipeline = "sales-orders",
        catalog = "Sales",
        createdByKeyLabel = "session:root",
        createdAt = "2026-01-01 00:00:00",
        packages = jl("requests"),
        scriptAuthor = "session:root",
        scriptAuthorKind = "user"
    )

    private def world(): TapScriptAuthorWorld = {
        val w = new TapScriptAuthorWorld
        w.put(base)
        w
    }

    private def edit(t: TapConfig): TapConfig = t.copy(scriptPath = "tap-scripts/iso-tap_" + System.nanoTime() + ".py")
    private def approvedByOf(v: EntityVersion): String = v.approvedBy

    test("a version written inside the block records the approver; one written after it does not") {
        val w = world()
        VersionApproval.within(k1Root)(w.versioned(edit(w.tap(base.name)), "updated", "k1"))
        assert(approvedByOf(w.versionsOf(base.name).last) == "root")
        w.versioned(edit(w.tap(base.name)), "updated", "k1")
        assert(approvedByOf(w.versionsOf(base.name).last) == null)
    }

    test("a block that threw leaves no approver behind") {
        intercept[IllegalStateException] {
            VersionApproval.within(k1Root)(throw new IllegalStateException("lane failed"))
        }
        assert(VersionApproval.stamp.isEmpty)
        assert(VersionApproval.approvedByFor("k1") == null)
    }

    test("a nested block is restored to the outer one when it ends, and the outer one to none") {
        VersionApproval.within(k1Root) {
            VersionApproval.within(Some(VersionApproval.Stamp("session:bob", "olga"))) {
                assert(VersionApproval.approvedByFor("session:bob") == "olga")
                assert(VersionApproval.approvedByFor("k1") == null)
            }
            assert(VersionApproval.approvedByFor("k1") == "root")
            VersionApproval.within(None)(assert(VersionApproval.stamp.isEmpty, "an inner block naming none still sees the outer approver"))
            assert(VersionApproval.approvedByFor("k1") == "root")
        }
        assert(VersionApproval.stamp.isEmpty)
    }

    test("a write on another thread inside the block does not see the approver") {
        val w = world()
        VersionApproval.within(k1Root) {
            var failure: Throwable = null
            val t = new Thread(() =>
                try { w.versioned(edit(w.tap(base.name)), "updated", "k1"); () }
                catch { case e: Throwable => failure = e }
            )
            t.start()
            t.join()
            if (failure != null) throw failure
        }
        assert(approvedByOf(w.versionsOf(base.name).last) == null)
    }

    test("a write by another actor inside the block (a platform write, a seed row) records no approver") {
        val w = world()
        VersionApproval.within(k1Root)(w.versioned(edit(w.tap(base.name)), "updated", "system"))
        assert(approvedByOf(w.versionsOf(base.name).last) == null)
        assert(VersionApproval.approvedByFor(null) == null)
    }

    test("a stamp missing its actor or approver names nothing") {
        VersionApproval.within(Some(VersionApproval.Stamp("k1", null)))(assert(VersionApproval.stamp.isEmpty))
        VersionApproval.within(Some(VersionApproval.Stamp(null, "root")))(assert(VersionApproval.stamp.isEmpty))
    }

    // ------------------------------------------------------------ PolicyInterceptor

    private def request() = call("POST", "/api/v1/tap/script", body = Some("{}"))._1

    test("PolicyInterceptor clears a stale approver at the start of every request, agent policy on or off") {
        for (policyOn <- Seq(false, true)) {
            GlobalStateFixture.installEnv(InMemoryUserDb.env().copy(useAgentPolicy = policyOn))
            VersionApproval.begin(k1Root)
            new PolicyInterceptor().preHandle(request(), new Resp().response, handler)
            assert(VersionApproval.stamp.isEmpty, "policy on: " + policyOn)
        }
    }

    test("PolicyInterceptor clears the approver when the request completes, also after a failure") {
        VersionApproval.begin(k1Root)
        new PolicyInterceptor().afterCompletion(request(), new Resp().response, handler, new RuntimeException("handler failed"))
        assert(VersionApproval.stamp.isEmpty)
    }

    test("PolicyInterceptor clears the approver when the request goes async (afterCompletion is not called on this thread)") {
        VersionApproval.begin(k1Root)
        new PolicyInterceptor().afterConcurrentHandlingStarted(request(), new Resp().response, handler)
        assert(VersionApproval.stamp.isEmpty)
    }

    test("a request that is not a verified replay has no approval stamp (VersionActor.approvalStamp)") {
        GlobalStateFixture.installEnv(InMemoryUserDb.env())
        val r = request()
        assert(VersionActor.approvedBy(r).isEmpty)
        assert(VersionActor.approvalStamp(r).isEmpty)
        assert(VersionActor.approvedBy(null).isEmpty)
    }
}
