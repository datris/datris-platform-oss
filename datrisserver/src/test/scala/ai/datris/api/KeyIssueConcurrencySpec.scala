package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.KeyStoreWorld._
import ai.datris.util.KeyStoreReflect
import com.google.gson.JsonParser
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._

/** Story: Key and secret writes refuse to proceed when the store could not be
  * read (plans/stories/api-key-store-write-after-failed-read.md), Acceptance
  * bullet 6 (`KeyIssueConcurrencySpec`), Decision 1, Concurrency paragraph.
  *
  * Latches on `SecretMapStore.afterReadHook` (style of TapCreateIfAbsentSpec;
  * no sleeps). The first request holds after its first read until the second
  * request has either read too (no lock: the race the story fixes) or is
  * parked (blocked on the path lock), whichever comes first; the outcome is
  * then decided by the code, not by timing. */
class KeyIssueConcurrencySpec extends AnyFunSuite with BeforeAndAfterEach {

    private var w: KeyStoreWorld = _

    override def beforeEach(): Unit = { w = new KeyStoreWorld; w.open() }
    override def afterEach(): Unit = w.close()

    private val Parked = Set(Thread.State.BLOCKED, Thread.State.WAITING, Thread.State.TIMED_WAITING)

    /** Runs `first` and `second` on two threads: `first` holds after its first
      * read until `second` has read or is parked. Answers (first, second). */
    private def race(first: () => ResponseEntity[String], second: () => ResponseEntity[String]): (ResponseEntity[String], ResponseEntity[String]) = {
        val firstRead = new CountDownLatch(1)
        val secondRead = new CountDownLatch(1)
        val secondStarted = new CountDownLatch(1)
        @volatile var t1: Thread = null
        @volatile var t2: Thread = null
        val held = new AtomicInteger
        KeyStoreReflect.setAfterReadHook { _ =>
            val me = Thread.currentThread()
            if ((me eq t1) && held.incrementAndGet() == 1) {
                firstRead.countDown()
                assert(secondStarted.await(10, TimeUnit.SECONDS))
                val deadline = System.nanoTime + TimeUnit.SECONDS.toNanos(10)
                while (secondRead.getCount > 0 && !Parked.contains(t2.getState) && t2.isAlive && System.nanoTime < deadline) Thread.onSpinWait()
            } else if (me eq t2) secondRead.countDown()
        }
        val results = new ConcurrentHashMap[Int, ResponseEntity[String]]()
        val errors = new CopyOnWriteArrayList[Throwable]()
        t1 = new Thread(() =>
            try results.put(1, first())
            catch { case e: Throwable => errors.add(e) }
        )
        t2 = new Thread(() =>
            try { secondStarted.countDown(); results.put(2, second()) }
            catch { case e: Throwable => errors.add(e) }
        )
        t1.start()
        assert(firstRead.await(10, TimeUnit.SECONDS), "the first request never read the store")
        t2.start()
        t1.join(20000); t2.join(20000)
        assert(errors.isEmpty, errors.asScala.map(e => e.toString).mkString("; "))
        (results.get(1), results.get(2))
    }

    private def labels(path: String): Set[String] = w.fake.get(path).map(_.keySet).getOrElse(Set.empty)

    test("two issues of different labels started together both answer 200; both keys and both metadata entries survive with every earlier one") {
        w.seedKeys()
        w.install()
        val earlierKeys = labels(w.ApiKeys)
        val earlierMeta = labels(w.Metadata)
        val (a, b) = race(() => w.issue("agent-a", "pipeline:read"), () => w.issue("agent-b", "job:read"))
        assert(w.status(a) == 200, a.getBody)
        assert(w.status(b) == 200, b.getBody)
        val keys = w.fake.get(w.ApiKeys).get
        assert(keys.keySet == earlierKeys ++ Set("agent-a", "agent-b"), keys.keySet)
        assert(keys("agent-a") == w.field(a, "value") && keys("agent-b") == w.field(b, "value"), "a 200 answered a value that is not stored")
        assert(labels(w.Metadata) == earlierMeta ++ Set("agent-a", "agent-b"), labels(w.Metadata))
        val bCaps = JsonParser.parseString(w.fake.get(w.Metadata).get("agent-b")).getAsJsonObject.getAsJsonArray("capabilities")
        assert(bCaps.asScala.map(_.getAsString).toList == List("job:read"), "agent-b lost the scopes it was issued with")
    }

    test("two issues of the same label: one 200, one 409, one stored value (the 200's)") {
        w.seedKeys()
        w.install()
        val (a, b) = race(() => w.issue("twin", "pipeline:read"), () => w.issue("twin", "pipeline:read"))
        val statuses = Seq(w.status(a), w.status(b)).sorted
        assert(statuses == Seq(200, 409), a.getBody + " / " + b.getBody)
        val winner = if (w.status(a) == 200) a else b
        val loser = if (w.status(a) == 200) b else a
        assert(w.error(loser).contains("already exists"), loser.getBody)
        assert(w.fake.get(w.ApiKeys).get("twin") == w.field(winner, "value"))
        assert(w.fake.writesTo(w.ApiKeys).size == 1, w.fake.writes)
    }

    test("an issue racing a revoke: the new key is stored and the revoked key is marked revoked; nothing else changes") {
        w.seedKeys()
        w.install()
        val before = w.fake.snapshot
        val (a, b) = race(() => w.issue("agent-a", "pipeline:read"), () => w.revoke("scoped"))
        assert(w.status(a) == 200, a.getBody)
        assert(w.status(b) == 200, b.getBody)
        assert(w.fake.get(w.ApiKeys).get == before(w.ApiKeys) + ("agent-a" -> w.field(a, "value")))
        val meta = w.fake.get(w.Metadata).get
        assert(meta.keySet == before(w.Metadata).keySet + "agent-a", meta.keySet)
        assert(JsonParser.parseString(meta("scoped")).getAsJsonObject.get("revoked").getAsBoolean, "the revoke was lost")
        assert(meta("revoked") == before(w.Metadata)("revoked") && meta("ui") == before(w.Metadata)("ui"))
    }

    test("an outside write to the metadata between read and write: 409 with the story's text, nothing written, the outside value kept") {
        w.seedKeys()
        w.install()
        val outside = w.fake.get(w.Metadata).get + ("cli-key" -> "{\"capabilities\":[\"job:read\"],\"revoked\":false}")
        val done = new AtomicInteger
        KeyStoreReflect.setAfterReadHook(p => if (p == w.Metadata && done.incrementAndGet() == 1) w.fake.outsideWrite(w.Metadata, outside))
        val before = w.fake.snapshot
        val r = w.issue("new-key", "pipeline:read")
        assert(w.status(r) == 409, r.getBody)
        assert(w.error(r) == KeyStoreChanged, r.getBody)
        assert(!r.getBody.contains("\"value\""), r.getBody)
        assert(w.fake.writes.isEmpty, w.fake.writes)
        assert(w.fake.get(w.Metadata).contains(outside))
        assert(w.fake.get(w.ApiKeys) == before.get(w.ApiKeys))
    }

    test("an outside write to api-keys between read and write: 409, the outside value kept, and no live key for the label") {
        w.seedKeys()
        w.install()
        val outside = w.fake.get(w.ApiKeys).get + ("cli-key" -> "written-by-the-vault-cli-0000000000000")
        val done = new AtomicInteger
        KeyStoreReflect.setAfterReadHook(p => if (p == w.ApiKeys && done.incrementAndGet() == 1) w.fake.outsideWrite(w.ApiKeys, outside))
        val r = w.issue("new-key", "pipeline:read")
        assert(w.status(r) == 409, r.getBody)
        assert(w.error(r) == KeyStoreChanged, r.getBody)
        assert(w.fake.get(w.ApiKeys).contains(outside))
        assert(w.fake.writesTo(w.ApiKeys).isEmpty, w.fake.writes)
        assert(w.fake.attemptsTo(w.ApiKeys).size == 1, "no automatic retry: " + w.fake.attempts)
    }

    test("pin: a key write the store answers with a 4xx or 5xx is reported as a failure, never as success") {
        Seq(400, 403, 404, 500, 503).foreach { st =>
            val x = new KeyStoreWorld
            x.seedKeys()
            KeyStoreReflect.setBackend(x.fake.backend)
            x.fake.refuseWrites(x.ApiKeys, st)
            x.fake.refuseWrites(x.Metadata, st)
            Seq("issue" -> x.issue("new-key", "pipeline:read"), "rotate" -> x.rotate("scoped"), "revoke" -> x.revoke("scoped")).foreach { case (n, r) =>
                assert(x.status(r) != 200, n + " " + st + ": " + r.getBody)
                assert(!r.getBody.contains("\"value\""), n + " " + st + ": " + r.getBody)
            }
        }
    }
}
