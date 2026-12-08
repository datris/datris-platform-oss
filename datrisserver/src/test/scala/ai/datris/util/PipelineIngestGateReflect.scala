package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import java.lang.reflect.{InvocationTargetException, Method}

/** Calls the Part 2 admission gate of plans/stories/pipeline-rename-during-tap-run.md
  * by reflection, so the specs compile before it exists. Pinned shape
  * (Step 6; the deadline is a var so a spec can shorten it):
  * {{{
  * object PipelineIngestGate {        // ai.datris.util, in-memory, no I/O
  *   def admit[T](pipeline: String)(body: => T): T  // counts `pipeline` in for `body` (finally); waits, bounded, while it is marked
  *   def beginRename(name: String): Boolean        // marks `name` only when no admission is open on it
  *   def endRename(name: String): Unit
  *   @volatile var waitDeadlineMs: Long = 60000L   // how long an admission waits on a marked name, then proceeds
  * }
  * }}}
  */
object PipelineIngestGateReflect {

    val Missing: String =
        "seam missing (Part 2): object ai.datris.util.PipelineIngestGate (admit[T](pipeline)(body: => T): T, " +
            "beginRename(name): Boolean, endRename(name): Unit, var waitDeadlineMs: Long)"

    private def module: AnyRef =
        try Class.forName("ai.datris.util.PipelineIngestGate$").getField("MODULE$").get(null)
        catch { case _: ClassNotFoundException => throw new AssertionError(Missing) }

    private def method(name: String, params: Int): Method =
        module.getClass.getMethods
            .find(m => m.getName == name && m.getParameterCount == params)
            .getOrElse(throw new AssertionError(Missing + ": no " + name))

    private def call(m: Method, args: AnyRef*): AnyRef =
        try m.invoke(module, args: _*)
        catch { case e: InvocationTargetException => throw e.getCause }

    /** Fails at once, naming the seam, while the gate does not exist. */
    def requireGate(): Unit = { module; () }

    def admit[T](pipeline: String)(body: => T): T = {
        val f: Function0[T] = () => body
        call(method("admit", 2), pipeline, f).asInstanceOf[T]
    }

    def beginRename(name: String): Boolean = call(method("beginRename", 1), name).asInstanceOf[java.lang.Boolean].booleanValue()

    def endRename(name: String): Unit = { call(method("endRename", 1), name); () }

    def waitDeadlineMs: Long = call(method("waitDeadlineMs", 0)).asInstanceOf[java.lang.Long].longValue()

    def waitDeadlineMs_=(ms: Long): Unit = { call(method("waitDeadlineMs_$eq", 1), java.lang.Long.valueOf(ms)); () }

    /** Spin (no sleep) until `t` is parked or blocked, or has ended; false when it ended or 10 s passed. */
    def awaitParked(t: Thread): Boolean = {
        val deadline = System.nanoTime() + 10L * 1000 * 1000 * 1000
        while (System.nanoTime() < deadline) {
            if (!t.isAlive) return false
            t.getState match {
                case Thread.State.WAITING | Thread.State.TIMED_WAITING | Thread.State.BLOCKED => return true
                case _ => Thread.onSpinWait()
            }
        }
        false
    }

    def daemon(body: => Unit): Thread = {
        val t = new Thread(() => body)
        t.setDaemon(true)
        t.start()
        t
    }
}
