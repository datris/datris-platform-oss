package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.DatrisException
import ai.datris.util.PipelineIngestGateReflect._
import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.{CountDownLatch, TimeUnit}

/** Story: A pipeline renamed while a tap run or upload is in flight
  * (plans/stories/pipeline-rename-during-tap-run.md), PART 2, Acceptance
  * bullet 4 (`PipelineIngestGateSpec`), Step 6: the in-memory admission gate.
  * An upload or feed is counted in from before its config read until its
  * job is listed; a rename marks the name only when nothing is counted in;
  * an admission arriving on a marked name waits (bounded, 60 s) and then
  * runs, re-reading the config and so following or failing per Part 1.
  *
  * The gate is reached by reflection ([[PipelineIngestGateReflect]]), so this
  * file compiles before it exists. Interleavings by latches; "is waiting" is
  * read off the thread state (no sleeps).
  */
class PipelineIngestGateSpec extends AnyFunSuite {

    test("beginRename is false while an admission is open and true after it closes") {
        requireGate()
        val inside = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val a = daemon(admit("gate_p") { inside.countDown(); release.await(10, TimeUnit.SECONDS) })
        try {
            assert(inside.await(10, TimeUnit.SECONDS), "the admission is open")
            assert(!beginRename("gate_p"), "a rename may not start while an upload or feed of the name is being staged")
            assert(beginRename("gate_other"), "another pipeline's name is free")
            endRename("gate_other")
        } finally release.countDown()
        a.join(10000)
        assert(!a.isAlive)
        assert(beginRename("gate_p"), "free once the admission closed")
        endRename("gate_p")
    }

    test("two admissions of one name both run at once; the name is free only when both closed") {
        requireGate()
        val inside = new CountDownLatch(2)
        val release = new CountDownLatch(1)
        val first = new CountDownLatch(1)
        val a = daemon(admit("gate_two") { inside.countDown(); release.await(10, TimeUnit.SECONDS) })
        val b = daemon(admit("gate_two") { inside.countDown(); first.await(10, TimeUnit.SECONDS) })
        try {
            assert(inside.await(10, TimeUnit.SECONDS), "admissions of one name do not wait on each other")
            first.countDown()
            b.join(10000)
            assert(!b.isAlive)
            assert(!beginRename("gate_two"), "one admission still open")
        } finally { first.countDown(); release.countDown() }
        a.join(10000)
        assert(beginRename("gate_two"))
        endRename("gate_two")
    }

    test("an admission that arrives during a rename starts only after endRename") {
        requireGate()
        val marked = new CountDownLatch(1)
        val endGo = new CountDownLatch(1)
        val arrived = new CountDownLatch(1)
        val ran = new CountDownLatch(1)
        val renameOk = new AtomicReference[java.lang.Boolean]()
        // The rename side: marks, holds, ends on the latch.
        val r = daemon {
            renameOk.set(beginRename("gate_wait"))
            marked.countDown()
            endGo.await(10, TimeUnit.SECONDS)
            endRename("gate_wait")
        }
        assert(marked.await(10, TimeUnit.SECONDS))
        assert(renameOk.get, "the rename marked a free name")
        // The admission side: arrives while the name is marked.
        val a = daemon { arrived.countDown(); admit("gate_wait")(ran.countDown()) }
        try {
            assert(arrived.await(10, TimeUnit.SECONDS))
            assert(awaitParked(a), "the admission waits on the gate")
            assert(ran.getCount == 1, "the admission's body did not start during the rename")
        } finally endGo.countDown()
        assert(ran.await(10, TimeUnit.SECONDS), "the admission ran once the rename ended")
        r.join(10000)
        a.join(10000)
        assert(!r.isAlive && !a.isAlive)
        assert(beginRename("gate_wait"), "no mark and no admission left behind")
        endRename("gate_wait")
    }

    test("a wait past the deadline proceeds and fails per Part 1 rather than hanging") {
        requireGate()
        assert(waitDeadlineMs == 60000L, "the bounded wait is 60 s")
        val notStored = new DatrisException("Pipeline: gate_late is not configured in the NoSQL database")
        val thrown = new AtomicReference[Throwable]()
        val bodyRan = new CountDownLatch(1)
        assert(beginRename("gate_late"))
        PipelineIngestGateReflect.waitDeadlineMs = 100L
        try {
            // The body is what re-reads the config: here it finds the name gone.
            val a = daemon {
                try admit[Unit]("gate_late") { bodyRan.countDown(); throw notStored }
                catch { case e: Throwable => thrown.set(e) }
            }
            a.join(10000)
            assert(!a.isAlive, "the admission did not hang on a rename that never ended")
            assert(bodyRan.getCount == 0, "the body ran after the deadline")
            assert(thrown.get eq notStored, "the body's own failure is what the caller sees, not a gate error: " + thrown.get)
        } finally {
            PipelineIngestGateReflect.waitDeadlineMs = 60000L
            endRename("gate_late")
        }
        assert(beginRename("gate_late"), "the failed admission released its count")
        endRename("gate_late")
    }

    test("the gate is in memory only: no store, no lock, no sleep (scan; Step 8)") {
        val rel = "src/main/scala/ai/datris/util/PipelineIngestGate.scala"
        val file = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel))
            .find(java.nio.file.Files.isRegularFile(_)).getOrElse(fail(Missing + " (" + rel + " not found)"))
        val src = new String(java.nio.file.Files.readAllBytes(file), StandardCharsets.UTF_8)
        for (banned <- Seq("withTapLock", "withPipelineLock", "withCatalogLock", "NoSQLDbUtil", "PipelineConfigIO", "TapConfigIO", "Thread.sleep"))
            assert(!src.contains(banned), "PipelineIngestGate must not use " + banned)
    }
}
