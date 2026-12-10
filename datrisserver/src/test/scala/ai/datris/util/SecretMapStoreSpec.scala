package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.ApiErrors
import ai.datris.util.KeyStoreFake._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

/** Story: Key and secret writes refuse to proceed when the store could not be
  * read (plans/stories/api-key-store-write-after-failed-read.md), Acceptance
  * bullets 1 and 2 (`SecretMapStoreSpec`), Decisions 1 and 5, Step 2.
  *
  * Drives `SecretMapStore.update` by reflection ([[KeyStoreReflect]]) over
  * [[KeyStoreFake]] installed as `SecretMapStore.backendOverride`. */
class SecretMapStoreSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val Path = "test/api-keys"
    private val Stored = Map("ui" -> "ui-value-000001", "agent" -> "agent-value-0002")

    private var fake: KeyStoreFake = _

    override def beforeEach(): Unit = fake = new KeyStoreFake

    override def afterEach(): Unit = KeyStoreReflect.reset()

    private def install(): Unit = KeyStoreReflect.setBackend(fake.backend)

    /** What `f` threw; a missing seam (java.lang.AssertionError from the reflection) is rethrown, never counted as a refusal. */
    private def refusal(f: => Unit): Throwable = {
        val e = intercept[Throwable](f)
        if (e.isInstanceOf[AssertionError]) throw e
        e
    }

    private def addNew(m: Map[String, String]): Option[Map[String, String]] = Some(m + ("new" -> "new-value-0003"))

    // ================================================================ bullet 1: the read-outcome table

    for (f <- Failures) {
        test(s"read $f: update throws StoreUnreadableException and records zero writes; the stored map is unchanged") {
            fake.seed(Path, Stored)
            install()
            fake.failRead(Path, f)
            val before = fake.snapshot
            val calls = new AtomicInteger
            val e = refusal(KeyStoreReflect.update(Path, Set.empty) { m => calls.incrementAndGet(); addNew(m) })
            assert(KeyStoreReflect.isNamed(e, "StoreUnreadableException"), e.getClass.getName + ": " + e.getMessage)
            assert(fake.attempts.isEmpty, fake.attempts)
            assert(fake.snapshot == before)
            assert(calls.get == 0, "change must not run on a map that was never read")
            KeyStoreFake.LeakMarkers.foreach(m => assert(!String.valueOf(e.getMessage).contains(m), e.getMessage))
        }
    }

    test("read not found: the change sees an empty map and exactly the new entry is written, without check-and-set") {
        install()
        var seen: Map[String, String] = null
        KeyStoreReflect.update(Path, Set.empty) { m => seen = m; addNew(m) }
        assert(seen == Map.empty)
        val w = fake.writesTo(Path)
        assert(w.size == 1, w)
        assert(w.head.data == Map("new" -> "new-value-0003"))
        assert(w.head.cas.isEmpty, "a not-found read writes without CAS (Decision 1): " + w.head)
    }

    test("read ok: every entry read plus the change is written, with the version read") {
        fake.seed(Path, Stored)
        fake.outsideWrite(Path, Stored) // version 2
        install()
        KeyStoreReflect.update(Path, Set.empty)(addNew)
        val w = fake.writesTo(Path)
        assert(w.size == 1, w)
        assert(w.head.data == Stored + ("new" -> "new-value-0003"))
        assert(w.head.cas.contains(2L), "the write carries the version read: " + w.head)
        assert(fake.get(Path).contains(Stored + ("new" -> "new-value-0003")))
    }

    test("a change that answers None writes nothing") {
        fake.seed(Path, Stored)
        install()
        KeyStoreReflect.update(Path, Set.empty)(_ => None)
        assert(fake.attempts.isEmpty, fake.attempts)
    }

    // ================================================================ bullet 2: drop guard and CAS

    test("drop guard: a change that omits an entry it read, not named in removes, is refused with zero writes") {
        fake.seed(Path, Stored)
        install()
        val before = fake.snapshot
        refusal(KeyStoreReflect.update(Path, Set.empty)(m => Some(m - "agent" + ("new" -> "new-value-0003"))))
        assert(fake.attempts.isEmpty, fake.attempts)
        assert(fake.snapshot == before)
    }

    test("drop guard: an empty map written over a stored one is refused") {
        fake.seed(Path, Stored)
        install()
        refusal(KeyStoreReflect.update(Path, Set.empty)(_ => Some(Map.empty)))
        assert(fake.attempts.isEmpty, fake.attempts)
    }

    test("drop guard: an entry named in removes may be dropped") {
        fake.seed(Path, Stored)
        install()
        KeyStoreReflect.update(Path, Set("agent"))(m => Some(m - "agent"))
        assert(fake.get(Path).contains(Map("ui" -> "ui-value-000001")))
    }

    test("CAS: an outside write between read and write surfaces SecretWriteConflict, is not retried, and leaves the outside value") {
        fake.seed(Path, Stored)
        install()
        val outside = Stored + ("cli" -> "written-by-vault-cli")
        val hooked = new AtomicInteger
        KeyStoreReflect.setAfterReadHook(p => if (p == Path && hooked.incrementAndGet() == 1) fake.outsideWrite(Path, outside))
        val calls = new AtomicInteger
        val e = refusal(KeyStoreReflect.update(Path, Set.empty) { m => calls.incrementAndGet(); addNew(m) })
        assert(KeyStoreReflect.isNamed(e, "SecretWriteConflict"), e.getClass.getName + ": " + e.getMessage)
        assert(calls.get == 1, "no automatic retry (Decision 1): change ran " + calls.get + " times")
        assert(fake.attemptsTo(Path).size == 1, fake.attempts)
        assert(fake.writes.isEmpty, fake.writes)
        assert(fake.get(Path).contains(outside))
    }

    test("a write the store refuses is a failure to the caller, never a success") {
        fake.seed(Path, Stored)
        fake.refuseWrites(Path, 403)
        install()
        refusal(KeyStoreReflect.update(Path, Set.empty)(addNew))
        assert(fake.get(Path).contains(Stored))
    }

    // ================================================================ per-path lock (Step 2)

    private def awaitBlockedOrRead(t: Thread, read: CountDownLatch): Unit = {
        val deadline = System.nanoTime + TimeUnit.SECONDS.toNanos(10)
        def parked = Set(Thread.State.BLOCKED, Thread.State.WAITING, Thread.State.TIMED_WAITING).contains(t.getState)
        while (read.getCount > 0 && !parked && t.isAlive && System.nanoTime < deadline) Thread.onSpinWait()
    }

    test("two updates of one path are serialised: the second reads only after the first has written, and both entries survive") {
        fake.seed(Path, Stored)
        install()
        val aRead = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val bRead = new CountDownLatch(1)
        @volatile var aThread: Thread = null
        @volatile var bThread: Thread = null
        KeyStoreReflect.setAfterReadHook { _ =>
            val me = Thread.currentThread()
            if (me eq aThread) { aRead.countDown(); assert(release.await(10, TimeUnit.SECONDS)) }
            else if (me eq bThread) bRead.countDown()
        }
        val errors = new java.util.concurrent.CopyOnWriteArrayList[Throwable]()
        val a = new Thread(() =>
            try KeyStoreReflect.update(Path, Set.empty)(m => Some(m + ("a" -> "aaaaaaaa")))
            catch { case e: Throwable => errors.add(e) }
        )
        val b = new Thread(() =>
            try KeyStoreReflect.update(Path, Set.empty)(m => Some(m + ("b" -> "bbbbbbbb")))
            catch { case e: Throwable => errors.add(e) }
        )
        aThread = a; bThread = b
        a.start()
        assert(aRead.await(10, TimeUnit.SECONDS), "the first update never read")
        try {
            b.start()
            awaitBlockedOrRead(b, bRead)
            assert(bRead.getCount == 1, "the second update read the path while the first held it")
        } finally {
            release.countDown()
            a.join(10000); b.join(10000)
        }
        assert(errors.isEmpty, errors)
        assert(fake.get(Path).contains(Stored + ("a" -> "aaaaaaaa") + ("b" -> "bbbbbbbb")))
    }

    test("the lock is per path: an update of another path is not held up") {
        fake.seed(Path, Stored)
        install()
        val aRead = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        @volatile var aThread: Thread = null
        KeyStoreReflect.setAfterReadHook(_ => if (Thread.currentThread() eq aThread) { aRead.countDown(); assert(release.await(10, TimeUnit.SECONDS)) })
        val a = new Thread(() =>
            try KeyStoreReflect.update(Path, Set.empty)(addNew)
            catch { case _: Throwable => () }
        )
        aThread = a
        a.start()
        try {
            assert(aRead.await(10, TimeUnit.SECONDS))
            val done = new CountDownLatch(1)
            val c = new Thread(() =>
                try { KeyStoreReflect.update("test/api-key-metadata", Set.empty)(m => Some(m + ("x" -> "{}"))); done.countDown() }
                catch { case _: Throwable => () }
            )
            c.start()
            // Bounded only so a single global lock fails this test instead of hanging the run.
            assert(done.await(10, TimeUnit.SECONDS), "an update of another path waited for the held one")
            assert(fake.get("test/api-key-metadata").contains(Map("x" -> "{}")))
        } finally { release.countDown(); a.join(10000) }
    }

    // ================================================================ Step 6: ApiErrors.classify

    test("ApiErrors.classify answers 503 for StoreUnreadableException and 409 for SecretWriteConflict, with no store detail") {
        fake.seed(Path, Stored)
        install()
        fake.failRead(Path, Error)
        val unreadable = refusal(KeyStoreReflect.update(Path, Set.empty)(addNew))
        val (s1, b1) = ApiErrors.classify(unreadable)
        assert(s1 == 503, b1)
        val (s2, b2) = ApiErrors.classify(KeyStoreReflect.newConflict("The key store changed while this request was in progress; nothing was changed"))
        assert(s2 == 409, b2)
        KeyStoreFake.LeakMarkers.foreach(m => assert(!b1.contains(m), b1))
    }
}
