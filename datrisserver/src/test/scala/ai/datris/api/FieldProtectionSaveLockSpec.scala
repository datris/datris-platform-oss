package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.util.{FieldProtectionKey, KeyStoreReflect}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.{CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._

/** Review follow-up to plans/stories/api-key-store-write-after-failed-read.md
  * (finding 4): FieldProtectionKey writes `<env>/field-protection` under the
  * same SecretMapStore path lock that `PUT /secrets/field-protection` takes.
  *
  * Interleaving: an admin save reads the secret and holds (afterReadHook);
  * the first protected run then issues `enc.v1`. Without the shared lock the
  * issue lands first and the save writes back its earlier copy without
  * `enc.v1` (every ciphertext unreadable after a restart). With it, the issue
  * waits for the save and reads what the save wrote. The save holds until the
  * issue is parked or has finished, so the outcome is decided by the code. */
class FieldProtectionSaveLockSpec extends AnyFunSuite with BeforeAndAfterEach {

    private var w: KeyStoreWorld = _
    private val Path = "test/field-protection"
    private val Hmac = "a" * 64
    private val Parked = Set(Thread.State.BLOCKED, Thread.State.WAITING, Thread.State.TIMED_WAITING)

    override def beforeEach(): Unit = { w = new KeyStoreWorld; w.open(); FieldProtectionKey.clearCache() }
    override def afterEach(): Unit = { w.close(); FieldProtectionKey.clearCache() }

    test("an admin save of field-protection and a first encryption-key issue never lose enc.v1") {
        w.fake.seed(Path, Map("key" -> Hmac))
        w.install()
        val read = (name: String) => w.fake.backend.tryGetSecretMap(name).map(_.map(_.asScala.toMap))
        val write = (name: String, data: java.util.Map[String, Object]) => w.fake.backend.writeSecret(name, data)

        val saveRead = new CountDownLatch(1)
        val issueStarted = new CountDownLatch(1)
        val issueDone = new CountDownLatch(1)
        @volatile var saver: Thread = null
        @volatile var issuer: Thread = null
        val held = new AtomicInteger
        KeyStoreReflect.setAfterReadHook { p =>
            if (p == Path && (Thread.currentThread() eq saver) && held.incrementAndGet() == 1) {
                saveRead.countDown()
                assert(issueStarted.await(10, TimeUnit.SECONDS))
                val deadline = System.nanoTime + TimeUnit.SECONDS.toNanos(10)
                while (issueDone.getCount > 0 && !Parked.contains(issuer.getState) && issuer.isAlive && System.nanoTime < deadline) Thread.onSpinWait()
            }
        }
        val errors = new CopyOnWriteArrayList[Throwable]()
        @volatile var status = 0
        saver = new Thread(() =>
            try status = w.status(w.put("field-protection", "{\"key\":\"••••••••\"}"))
            catch { case e: Throwable => errors.add(e) }
        )
        issuer = new Thread(() =>
            try {
                issueStarted.countDown()
                FieldProtectionKey.encryptionKey("test", read, write, (_: String, _: String) => ())
                issueDone.countDown()
            } catch { case e: Throwable => errors.add(e) }
        )
        saver.start()
        assert(saveRead.await(10, TimeUnit.SECONDS), "the save never read the secret")
        issuer.start()
        saver.join(20000); issuer.join(20000)
        assert(errors.isEmpty, errors.asScala.mkString("; "))
        assert(status == 200, status)
        val stored = w.fake.get(Path).get
        assert(stored.get("key").contains(Hmac), stored.keySet)
        assert(stored.contains("enc.v1") && stored.get("encCurrent").contains("1"), "enc.v1 was lost: " + stored.keySet)
    }
}
