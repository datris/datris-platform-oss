package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.KeyStoreWorld._
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.{APIKeyValidator, KeyStoreFake}
import ai.datris.util.KeyStoreFake._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

/** Review follow-up to plans/stories/api-key-store-write-after-failed-read.md:
  * the FIRST write of a key change whose answer is lost (Vault applied it,
  * the connection dropped). Rotate writes api-keys (then the `ui` copy);
  * issue writes the metadata, then the key. A write that reports a failure
  * is read back under the lock: if it landed, the change carries on as a
  * success (the new value is answered); if the re-read cannot be completed
  * either, the answer says the key store may have changed and to check the
  * key list. The validator cache is invalidated whenever a write may have
  * landed (observed by a cache entry seeded before the call). */
class KeyStoreLostWriteAnswerSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var w: KeyStoreWorld = _

    override def beforeEach(): Unit = {
        super.beforeEach()
        w = new KeyStoreWorld
        w.open()
        APIKeyValidator.invalidateCache()
    }

    override def afterEach(): Unit =
        try { w.close(); APIKeyValidator.invalidateCache() }
        finally super.afterEach()

    /** The validator's resolution cache (a Guava cache), read by reflection. */
    private def cacheSize: Long = {
        val o = APIKeyValidator
        val f = o.getClass.getDeclaredFields.find(f => classOf[com.google.common.cache.Cache[_, _]].isAssignableFrom(f.getType))
            .getOrElse(fail("APIKeyValidator has no cache field"))
        f.setAccessible(true)
        f.get(o).asInstanceOf[com.google.common.cache.Cache[_, _]].size()
    }

    /** One entry in the validator cache (keys off: resolved anonymously, no store read). */
    private def seedCache(): Unit = {
        APIKeyValidator.resolveKey("probe-value")
        assert(cacheSize == 1)
    }

    private def assertCacheInvalidated(what: String): Unit = assert(cacheSize == 0, what + ": the validator cache was not invalidated")

    /** Runs `f` on the `n`th read of `path` (afterReadHook), once. */
    private def onRead(path: String, n: Int)(f: => Unit): Unit = {
        val count = new java.util.concurrent.atomic.AtomicInteger
        ai.datris.util.KeyStoreReflect.setAfterReadHook(p => if (p == path && count.incrementAndGet() == n) f)
    }

    private def assertNoLeak(r: ResponseEntity[String]): Unit = {
        assert(!r.getBody.contains("\"value\""), r.getBody)
        LeakMarkers.foreach(m => assert(!r.getBody.contains(m), r.getBody))
    }

    // ================================================================ rotate

    for (label <- Seq("scoped", "ui"))
        test(s"rotate of $label: the api-keys write lands but its answer is lost: 200 with the stored value, the cache invalidated") {
            w.seedKeys()
            w.install()
            val before = w.fake.snapshot
            w.fake.loseWriteResponses(w.ApiKeys)
            seedCache()
            val r = w.rotate(label)
            assert(w.status(r) == 200, r.getBody)
            val v = w.field(r, "value")
            assert(w.fake.get(w.ApiKeys).get == before(w.ApiKeys) + (label -> v), "the answered value is the stored one")
            if (label == "ui") assert(w.fake.get(w.UiKey).get == Map("apiKey" -> v, "note" -> "kept-field-value"))
            else assert(w.fake.get(w.UiKey) == before.get(w.UiKey))
            assertCacheInvalidated("rotate, answer lost")
        }

    test("rotate: the api-keys write lost and it cannot be read back: 500 'may have changed: check the key list', the cache invalidated") {
        w.seedKeys()
        w.install()
        w.fake.loseWriteResponses(w.ApiKeys)
        onRead(w.ApiKeys, 1)(w.fake.failRead(w.ApiKeys, Error)) // the re-read after the lost answer
        seedCache()
        val r = w.rotate("scoped")
        assert(w.status(r) == 500, r.getBody)
        assert(w.error(r) == KeysAPIController.KeyStoreMayHaveChanged, r.getBody)
        assert(w.error(r).contains("check the key list"), r.getBody)
        assertNoLeak(r)
        assertCacheInvalidated("rotate, cannot tell")
    }

    test("rotate: the api-keys write refused (not applied): the failure stands, the store unchanged, the cache invalidated") {
        w.seedKeys()
        w.install()
        val before = w.fake.snapshot
        w.fake.refuseWrites(w.ApiKeys, 403)
        seedCache()
        val r = w.rotate("scoped")
        assert(w.status(r) == 500, r.getBody)
        assert(w.error(r) == "Could not write the key store", r.getBody)
        assert(w.fake.snapshot == before)
        assertNoLeak(r)
        assertCacheInvalidated("rotate, refused")
    }

    // ================================================================ issue

    test("issue: the metadata write (first) lands but its answer is lost: 200, the key and its metadata both stored, the cache invalidated") {
        w.seedKeys()
        w.install()
        w.fake.loseWriteResponses(w.Metadata)
        seedCache()
        val r = w.issue("new-key", "pipeline:read")
        assert(w.status(r) == 200, r.getBody)
        val v = w.field(r, "value")
        assert(w.fake.get(w.ApiKeys).get("new-key") == v)
        assert(w.fake.get(w.Metadata).get.contains("new-key"))
        val rk = KeyStoreFake.resolve(v, w.fake.get(w.ApiKeys).get, w.fake.get(w.Metadata).get)
        assert(!rk.isLegacyFullAccess && rk.capabilities.map(_.raw) == Seq("pipeline:read"), rk.toString)
        assertCacheInvalidated("issue, metadata answer lost")
    }

    test("issue: the key write (second) lands but its answer is lost: 200 with the stored value (a retry would have answered 409), the cache invalidated") {
        w.seedKeys()
        w.install()
        w.fake.loseWriteResponses(w.ApiKeys)
        seedCache()
        val r = w.issue("new-key", "pipeline:read")
        assert(w.status(r) == 200, r.getBody)
        assert(w.fake.get(w.ApiKeys).get("new-key") == w.field(r, "value"))
        assertCacheInvalidated("issue, key answer lost")
    }

    test("issue: the metadata write lost and it cannot be read back: 500 'may have changed', no key written") {
        w.seedKeys()
        w.install()
        w.fake.loseWriteResponses(w.Metadata)
        onRead(w.Metadata, 1)(w.fake.failRead(w.Metadata, Error))
        seedCache()
        val r = w.issue("new-key", "pipeline:read")
        assert(w.status(r) == 500, r.getBody)
        assert(w.error(r) == KeysAPIController.KeyStoreMayHaveChanged, r.getBody)
        assert(!w.fake.get(w.ApiKeys).get.contains("new-key"), "a key was written after an unconfirmed metadata write")
        assertNoLeak(r)
        assertCacheInvalidated("issue, metadata cannot tell")
    }

    test("issue: the key write lost and it cannot be read back: 500 'may have changed: check the key list', the cache invalidated") {
        w.seedKeys()
        w.install()
        w.fake.loseWriteResponses(w.ApiKeys)
        onRead(w.ApiKeys, 1)(w.fake.failRead(w.ApiKeys, Error))
        seedCache()
        val r = w.issue("new-key", "pipeline:read")
        assert(w.status(r) == 500, r.getBody)
        assert(w.error(r) == KeysAPIController.KeyStoreMayHaveChanged, r.getBody)
        assertNoLeak(r)
        assertCacheInvalidated("issue, key cannot tell")
    }

    test("issue: the metadata write refused (not applied): the failure stands, nothing stored") {
        w.seedKeys()
        w.install()
        val before = w.fake.snapshot
        w.fake.refuseWrites(w.Metadata, 403)
        val r = w.issue("new-key", "pipeline:read")
        assert(w.status(r) == 500, r.getBody)
        assert(w.error(r) == "Could not write the key store", r.getBody)
        assert(w.fake.snapshot == before)
    }

    // ================================================================ revoke

    test("revoke: the metadata write lands but its answer is lost: 200, revoked, the cache invalidated (the revoked key stops validating at once)") {
        w.seedKeys()
        w.install()
        w.fake.loseWriteResponses(w.Metadata)
        seedCache()
        val r = w.revoke("scoped")
        assert(w.status(r) == 200, r.getBody)
        intercept[ai.datris.util.RevokedKeyException](KeyStoreFake.resolve(w.scopedValue, w.fake.get(w.ApiKeys).get, w.fake.get(w.Metadata).get))
        assertCacheInvalidated("revoke, answer lost")
    }

    test("a timeout is told from the exception type anywhere in the cause chain, never from its message") {
        val timeout = new java.net.SocketTimeoutException("Read timed out")
        assert(KeysAPIController.timedOut(new ai.datris.util.StoreWriteException("key", new RuntimeException(new RuntimeException(timeout)))))
        assert(KeysAPIController.timedOut(timeout))
        assert(KeysAPIController.timedOut(new RuntimeException(new java.net.http.HttpTimeoutException("request timed out"))))
        assert(KeysAPIController.timedOut(new RuntimeException(new java.net.http.HttpConnectTimeoutException("connect timed out"))))
        assert(!KeysAPIController.timedOut(new ai.datris.util.StoreWriteException("key", new java.io.IOException("Read timed out"))))
        assert(!KeysAPIController.timedOut(new ai.datris.util.StoreWriteException("key", null)))
    }

    test("a refused key write that did not land keeps the plain write failure (not a timeout)") {
        w.seedKeys()
        w.install()
        w.fake.refuseWrites(w.ApiKeys, 403)
        val r = w.rotate("scoped")
        assert(w.status(r) == 500 && w.error(r) == "Could not write the key store", r.getBody)
    }
}
