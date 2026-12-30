package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import scala.collection.mutable

/** The admission gate between a pipeline rename and the uploads and feeds
  * into that pipeline (plans/stories/pipeline-rename-during-tap-run.md,
  * Part 2). In memory, one JVM; no store, no lock held across I/O.
  *
  * An ingest lane counts the pipeline name in ([[admit]]) from before its
  * config read until its job is listed in `GlobalJobContext`. A rename marks
  * the name ([[beginRename]]) only while nothing is counted in, so the window
  * in which a feed has read the old config but has no listed job (where a
  * schema change could be lost from the renamed pipeline) cannot overlap a
  * rename. An admission that arrives on a marked name waits until the rename
  * ends ([[endRename]]), bounded by [[waitDeadlineMs]], and then runs: its
  * body reads the config again, so it follows the rename or fails in plain
  * words.
  *
  * Lock order: a rename marks under the catalog lock and never waits here
  * ([[beginRename]] answers at once). An admission may wait, so it must not
  * be taken under a tap lock, a pipeline lock or the catalog lock; its wait
  * is bounded either way. The monitor below is held only around the map
  * updates, never while `body` runs. */
object PipelineIngestGate {

    /** How long an admission waits on a marked name before it proceeds. */
    @volatile var waitDeadlineMs: Long = 60000L

    /** Spec seam: called with the pipeline name as an admission is entered,
      * on the admitting thread (the lock-order specs check what it holds). */
    @volatile private[datris] var enterProbe: String => Unit = null

    private val monitor = new Object
    // Guarded by `monitor`.
    private val open = mutable.HashMap.empty[String, Int]
    private val marked = mutable.HashSet.empty[String]

    /** Run `body` counted in on `pipeline`. Waits first, bounded, while a
      * rename of the name is under way. The count is released in a finally,
      * whatever `body` does. A null name is not counted. */
    def admit[T](pipeline: String)(body: => T): T = {
        val probe = enterProbe
        if (probe != null) probe(pipeline)
        if (pipeline == null) return body
        enter(pipeline)
        try body
        finally leave(pipeline)
    }

    /** Mark `name` for a rename: true when no admission is open on it (and
      * no other rename holds it), false otherwise; never waits. */
    def beginRename(name: String): Boolean = monitor.synchronized {
        if (name == null || marked.contains(name) || open.getOrElse(name, 0) > 0) false
        else {
            marked += name
            true
        }
    }

    /** Whether an upload or feed is counted in on `name` now. Read-only;
      * never waits. An admission closes after its job is listed, so a caller
      * that also reads the job list asks here first. */
    def isAdmitting(name: String): Boolean = monitor.synchronized(name != null && open.contains(name))

    /** Clear the mark of `name` and wake the admissions waiting on it. */
    def endRename(name: String): Unit = monitor.synchronized {
        if (name != null) marked -= name
        monitor.notifyAll()
    }

    private def enter(pipeline: String): Unit = monitor.synchronized {
        val deadline = System.nanoTime() + math.max(0L, waitDeadlineMs) * 1000000L
        var left = deadline - System.nanoTime()
        while (marked.contains(pipeline) && left > 0) {
            val ms = math.max(1L, left / 1000000L)
            monitor.wait(ms)
            left = deadline - System.nanoTime()
        }
        open.update(pipeline, open.getOrElse(pipeline, 0) + 1)
    }

    private def leave(pipeline: String): Unit = monitor.synchronized {
        open.getOrElse(pipeline, 0) match {
            case n if n <= 1 => open -= pipeline
            case n => open.update(pipeline, n - 1)
        }
        monitor.notifyAll()
    }
}
