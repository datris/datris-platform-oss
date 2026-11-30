package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import scala.collection.JavaConverters._

/** Story: Overlapping runs of one pipeline: a schema change one run stores is
  * never lost to the other (plans/stories/run-time-schema-writes-serialised.md),
  * Decision 1.
  *
  * `PipelineConfigIO.updateStored` takes a per-pipeline-name lock, reads the
  * stored config fresh, applies `f` and writes only when the result differs.
  * The store is a seam whose defaults are the real read and write:
  * {{{
  * def updateStored(
  *     pipelineName: String,
  *     read: String => PipelineConfig = n => PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, n),
  *     write: PipelineConfig => Unit = c => PipelineConfigIO.write(c)
  * )(f: PipelineConfig => PipelineConfig): Unit
  * }}}
  * A missing stored config (read returns null) is left missing: nothing is
  * written. */
class PipelineConfigUpdateSpec extends AnyFunSuite {

    private def fields(names: String*): java.util.List[SchemaField] =
        new java.util.ArrayList[SchemaField](names.map(n => SchemaField(n, "string")).asJava)

    private def pipeline(name: String, dest: String*): PipelineConfig =
        PipelineConfig(
            name = name,
            source =
                Source(schemaProperties = SchemaProperties("db", fields("id", "amount")), fileAttributes = FileAttributes(csvAttributes = CsvAttributes())),
            destination = Destination(schemaProperties = SchemaProperties("db", fields(dest: _*)))
        )

    private def destNames(c: PipelineConfig): List[String] = c.destination.schemaProperties.fields.asScala.map(_.name).toList

    /** `c` with `column` appended to its destination schema (a new list; the
      * stored copy is never mutated in place). */
    private def withColumn(column: String): PipelineConfig => PipelineConfig = c => {
        val sp = c.destination.schemaProperties
        val merged = new java.util.ArrayList[SchemaField](sp.fields)
        merged.add(SchemaField(column, "string"))
        c.copy(destination = c.destination.copy(schemaProperties = sp.copy(fields = merged)))
    }

    /** An in-memory config store. When `rendezvous` is set, each read counts
      * it down and then waits (up to `wait` ms) for the other reader: two
      * unserialised updates therefore both read the same stored config, the
      * interleaving this story is about. A serialised update's read times out
      * waiting and carries on alone. */
    private class Store(initial: PipelineConfig*) {
        val docs = new ConcurrentHashMap[String, PipelineConfig]()
        initial.foreach(c => docs.put(c.name, c))
        val writes = new CopyOnWriteArrayList[PipelineConfig]()
        @volatile var rendezvous: CountDownLatch = null
        @volatile var waitMs: Long = 0L
        val read: String => PipelineConfig = n => {
            val r = rendezvous
            if (r != null) {
                r.countDown()
                r.await(waitMs, TimeUnit.MILLISECONDS)
            }
            docs.get(n)
        }
        val write: PipelineConfig => Unit = c => { writes.add(c); docs.put(c.name, c) }
    }

    private def runTogether(bodies: (() => Unit)*): List[Throwable] = {
        val start = new CountDownLatch(1)
        val errors = new CopyOnWriteArrayList[Throwable]()
        val threads = bodies.map { b =>
            val t = new Thread(() =>
                try {
                    start.await()
                    b()
                } catch { case e: Throwable => errors.add(e) }
            )
            t.start()
            t
        }
        start.countDown()
        threads.foreach(_.join(20000))
        assert(threads.forall(!_.isAlive), "an update did not finish")
        errors.asScala.toList
    }

    test("two updates that each add a different column, started from the same stored config, leave both columns stored") {
        val name = "update-spec-overlap"
        val store = new Store(pipeline(name, "id", "amount"))
        store.waitMs = 750L
        store.rendezvous = new CountDownLatch(2)
        val errors = runTogether(
            () => PipelineConfigIO.updateStored(name, store.read, store.write)(withColumn("temp_f")),
            () => PipelineConfigIO.updateStored(name, store.read, store.write)(withColumn("label"))
        )
        assert(errors.isEmpty, errors.toString)
        val stored = destNames(store.docs.get(name))
        assert(stored.take(2) == List("id", "amount"), stored)
        assert(stored.toSet == Set("id", "amount", "temp_f", "label"), "both added columns are stored: " + stored)
        assert(stored.size == 4, stored)
        assert(store.writes.size == 2, store.writes.toString)
    }

    test("an update whose function returns the config unchanged writes nothing") {
        val name = "update-spec-unchanged"
        val stored = pipeline(name, "id", "amount")
        val store = new Store(stored)
        val seen = new CopyOnWriteArrayList[PipelineConfig]()
        PipelineConfigIO.updateStored(name, store.read, store.write) { c => seen.add(c); c }
        assert(seen.size == 1, "the function is applied to the stored config once")
        assert(seen.get(0) == stored, "the function sees the stored config")
        assert(store.writes.isEmpty, "nothing changed, nothing written: " + store.writes)
        assert(store.docs.get(name) eq stored)

        // a change is written, once
        PipelineConfigIO.updateStored(name, store.read, store.write)(withColumn("score"))
        assert(store.writes.size == 1)
        assert(destNames(store.docs.get(name)) == List("id", "amount", "score"))
    }

    test("updates of two different pipelines do not wait on each other") {
        val store = new Store(pipeline("update-spec-a", "id"), pipeline("update-spec-b", "id"))
        val aInside = new CountDownLatch(1)
        val bDone = new CountDownLatch(1)
        @volatile var aSawB = false
        val a = new Thread(() =>
            PipelineConfigIO.updateStored("update-spec-a", store.read, store.write) { c =>
                aInside.countDown()
                // While pipeline a's update is in progress, pipeline b's completes.
                aSawB = bDone.await(5, TimeUnit.SECONDS)
                withColumn("a_col")(c)
            }
        )
        a.start()
        assert(aInside.await(10, TimeUnit.SECONDS), "pipeline a's update started")
        val b = new Thread(() => {
            PipelineConfigIO.updateStored("update-spec-b", store.read, store.write)(withColumn("b_col"))
            bDone.countDown()
        })
        b.start()
        b.join(10000)
        a.join(10000)
        assert(!a.isAlive && !b.isAlive)
        assert(aSawB, "pipeline b's update finished while pipeline a's was in progress")
        assert(destNames(store.docs.get("update-spec-a")) == List("id", "a_col"))
        assert(destNames(store.docs.get("update-spec-b")) == List("id", "b_col"))
    }

    test("a missing stored config is not created by an update") {
        val store = new Store()
        val name = "update-spec-missing"
        PipelineConfigIO.updateStored(name, store.read, store.write) { c =>
            // a function that would make a pipeline out of nothing
            if (c == null) pipeline(name, "id") else withColumn("score")(c)
        }
        assert(store.writes.isEmpty, "nothing written for a pipeline that is not stored: " + store.writes)
        assert(!store.docs.containsKey(name))
    }

    test("updateStored and withPipelineLock share one lock per pipeline name") {
        val name = "update-spec-shared"
        val store = new Store(pipeline(name, "id"))
        val inside = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        @volatile var otherRan = false
        val a = new Thread(() =>
            PipelineConfigIO.updateStored(name, store.read, store.write) { c =>
                inside.countDown()
                release.await(10, TimeUnit.SECONDS)
                withColumn("a_col")(c)
            }
        )
        a.start()
        assert(inside.await(10, TimeUnit.SECONDS), "the update started")
        val b = new Thread(() => PipelineConfigIO.withPipelineLock(name) { otherRan = true })
        b.start()
        b.join(400)
        assert(!otherRan, "a holder of the pipeline's lock ran while an update of the same pipeline was in progress")
        release.countDown()
        a.join(10000)
        b.join(10000)
        assert(!a.isAlive && !b.isAlive)
        assert(otherRan, "the lock holder ran once the update finished")

        // reentrant: an update inside the pipeline's lock does not deadlock
        PipelineConfigIO.withPipelineLock(name) {
            PipelineConfigIO.updateStored(name, store.read, store.write)(withColumn("b_col"))
        }
        assert(destNames(store.docs.get(name)) == List("id", "a_col", "b_col"))
    }
}
