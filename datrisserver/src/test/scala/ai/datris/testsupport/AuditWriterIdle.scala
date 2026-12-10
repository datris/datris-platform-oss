package ai.datris.testsupport

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditLog
import org.scalatest.Assertions._
import org.scalatest.concurrent.Eventually
import org.scalatest.exceptions.TestFailedDueToTimeoutException
import org.scalatest.time.{Millis, Seconds, Span}

import scala.collection.JavaConverters._

/** Precondition for the specs that drive the real process-wide audit queue
  * and writer thread (AuditStrictSpec, AuditInterceptorStrictSpec): before a
  * test starts, the queue is empty and the writer is idle, waiting for the
  * next entry (plans/stories/server-tests-order-dependent.md, Step 6). When an
  * earlier suite left entries behind, the test fails naming the queue depth
  * and the writer's stack, instead of failing later on a count that is off by
  * what the leftover added. */
object AuditWriterIdle extends Eventually {

    private val WriterThread = "audit-log-writer"

    private def writer: Option[Thread] = Thread.getAllStackTraces.keySet.asScala.find(_.getName == WriterThread)

    /** The writer has not started, or it is waiting on the queue and not
      * inside a write or persist. */
    private def idle(t: Option[Thread]): Boolean = t.forall { w =>
        val frames = w.getStackTrace.toSeq.filter(_.getClassName.startsWith("ai.datris.audit."))
        val polling = frames.exists(_.getMethodName == "poll")
        val writing = frames.exists(f => f.getMethodName == "write" || f.getMethodName.startsWith("persist"))
        polling && !writing
    }

    private def describe(t: Option[Thread]): String =
        t.map(w => w.getState + "\n  " + w.getStackTrace.take(25).mkString("\n  ")).getOrElse("not started")

    /** Waits up to `timeoutSeconds` for an empty queue and an idle writer, then
      * fails with the depth and the writer's stack. */
    def await(timeoutSeconds: Int = 30): Unit =
        try eventually(timeout(Span(timeoutSeconds.toLong, Seconds)), interval(Span(20, Millis))) {
                assert(AuditLog.queueDepth == 0 && idle(writer))
            }
        catch {
            case _: TestFailedDueToTimeoutException =>
                throw new AssertionError(
                    "the audit queue is not empty and idle at the start of the test (an earlier suite left entries behind): queue depth " +
                        AuditLog.queueDepth + ", writer " + describe(writer)
                )
        }
}
