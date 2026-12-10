package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.KeyStoreWorld._
import ai.datris.util.{KeyStoreFake, RevokedKeyException}
import ai.datris.util.KeyStoreFake._
import com.google.gson.JsonParser
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import scala.collection.JavaConverters._

/** Story: Key and secret writes refuse to proceed when the store could not be
  * read (plans/stories/api-key-store-write-after-failed-read.md), Acceptance
  * bullets 4 and 5 (`KeyStoreUnreadableSpec`), rows 1-6 and 12 of the
  * writer table, Decision 2.
  *
  * Table: writer x the key secrets that writer reads x failure. A writer is
  * only paired with the stores it touches (issue: api-keys + metadata; rotate:
  * api-keys; revoke: api-keys + metadata; rotate of `ui`: api-keys +
  * ui-api-key; `PUT /secrets/ui-api-key`: ui-api-key + api-keys). Every cell:
  * 503, `error` is the story's text, zero write calls to any path, every
  * stored map identical, no stored value and no store detail in the body.
  *
  * For `PUT /secrets/ui-api-key` the story gives two texts (Acceptance:
  * "key store"; Step 4: "secret store" for putSecret); either is accepted.
  *
  * Seams: `SecretMapStore.backendOverride` (see [[ai.datris.util.KeyStoreReflect]]);
  * every read and write of these routes goes through it. */
class KeyStoreUnreadableSpec extends AnyFunSuite with BeforeAndAfterEach {

    private var w: KeyStoreWorld = _

    override def beforeEach(): Unit = { w = new KeyStoreWorld; w.open() }
    override def afterEach(): Unit = w.close()

    private case class Writer(name: String, stores: Seq[String], run: KeyStoreWorld => ResponseEntity[String], texts: Seq[String])

    private val keyText = Seq(KeyStoreUnreadable)
    private val ApiKeysPath = "test/api-keys"
    private val MetadataPath = "test/api-key-metadata"
    private val UiKeyPath = "test/ui-api-key"

    private val writers = Seq(
        Writer("issue", Seq(ApiKeysPath, MetadataPath), _.issue("new-key", "pipeline:read"), keyText),
        Writer("rotate", Seq(ApiKeysPath), _.rotate("scoped"), keyText),
        Writer("revoke", Seq(ApiKeysPath, MetadataPath), _.revoke("scoped"), keyText),
        Writer("rotate of ui", Seq(ApiKeysPath, UiKeyPath), _.rotate("ui"), keyText),
        Writer(
            "PUT /secrets/ui-api-key",
            Seq(UiKeyPath, ApiKeysPath),
            x => x.put("ui-api-key", "{\"apiKey\":\"fresh-ui-value-0000000000000000000000000000000000000000000000000\",\"note\":\"kept-field-value\"}"),
            Seq(KeyStoreUnreadable, SecretStoreUnreadable)
        )
    )

    private def assertRefused(r: ResponseEntity[String], before: Map[String, Map[String, String]], texts: Seq[String], what: String): Unit = {
        assert(w.status(r) == 503, what + ": " + w.status(r) + " " + r.getBody)
        assert(texts.contains(w.error(r)), what + ": " + r.getBody)
        assert(w.fake.attempts.isEmpty, what + ": wrote " + w.fake.attempts)
        assert(w.fake.snapshot == before, what + ": the store changed")
        w.fake.allValues.foreach(v => assert(!r.getBody.contains(v), what + ": a stored value is in the body"))
        LeakMarkers.foreach(m => assert(!r.getBody.contains(m), what + ": store detail in the body: " + r.getBody))
    }

    // ================================================================ bullet 4: the table

    for (wr <- writers; path <- wr.stores; f <- Failures) {
        test(s"${wr.name}, $path unreadable ($f): 503, nothing written, every stored map unchanged") {
            w.seedKeys()
            w.install()
            w.fake.failRead(path, f)
            val before = w.fake.snapshot
            assertRefused(wr.run(w), before, wr.texts, wr.name + " / " + path + " / " + f)
        }
    }

    test("pin: fresh store ('not found' everywhere): issue answers 200 and writes one entry to each of the two secrets") {
        w.install()
        val r = w.issue("first-key", "pipeline:read")
        assert(w.status(r) == 200, r.getBody)
        val value = w.field(r, "value")
        assert(w.fake.get(w.ApiKeys).contains(Map("first-key" -> value)))
        val meta = w.fake.get(w.Metadata).getOrElse(fail("no metadata written"))
        assert(meta.keySet == Set("first-key"), meta)
        assert(w.fake.writesTo(w.ApiKeys).size == 1 && w.fake.writesTo(w.Metadata).size == 1, w.fake.writes)
        val caps = JsonParser.parseString(meta("first-key")).getAsJsonObject.getAsJsonArray("capabilities").asScala.map(_.getAsString).toList
        assert(caps == List("pipeline:read"))
    }

    // ================================================================ bullet 5

    test("issue with api-keys readable and api-key-metadata unreadable writes neither secret") {
        w.seedKeys()
        w.install()
        w.fake.failRead(w.Metadata, Error)
        val before = w.fake.snapshot
        assertRefused(w.issue("new-key", "pipeline:read"), before, keyText, "issue")
    }

    for (f <- Failures) {
        test(s"revoke and rotate of an existing label never answer 404 for an unreadable store ($f)") {
            w.seedKeys()
            w.install()
            w.fake.failRead(w.ApiKeys, f)
            Seq("revoke" -> w.revoke("scoped"), "rotate" -> w.rotate("scoped")).foreach { case (n, r) =>
                assert(w.status(r) != 404, n + ": " + r.getBody)
                assert(w.status(r) == 503, n + ": " + r.getBody)
            }
        }
    }

    for (f <- Failures; which <- Seq("api-keys", "api-key-metadata")) {
        test(s"GET /api/v1/keys answers 503, not an empty list, when $which is unreadable ($f)") {
            w.seedKeys()
            w.install()
            w.fake.failRead(if (which == "api-keys") w.ApiKeys else w.Metadata, f)
            val r = w.list()
            assert(w.status(r) == 503, r.getBody)
            assert(w.error(r) == KeyStoreUnreadable, r.getBody)
            assert(!r.getBody.contains("\"keys\""), r.getBody)
        }
    }

    // ================================================================ the metadata secret through the real validator

    private def assertAccessUnchanged(what: String): Unit = {
        val keys = w.fake.get(w.ApiKeys).get
        val meta = w.fake.get(w.Metadata).get
        val scoped = KeyStoreFake.resolve(w.scopedValue, keys, meta)
        assert(!scoped.isLegacyFullAccess, what + ": the scoped key became legacy full access")
        assert(scoped.capabilities.map(_.raw) == Seq("pipeline:read"), what + ": " + scoped.capabilities)
        intercept[RevokedKeyException](KeyStoreFake.resolve(w.revokedValue, keys, meta))
        assert(KeyStoreFake.resolve(w.uiValue, keys, meta).isFullAccess, what)
        assert(KeyStoreFake.resolve(w.legacyValue, keys, meta).isLegacyFullAccess, what)
    }

    for (f <- Failures) {
        test(s"a failed metadata read never rewrites it: after issue and revoke ($f) the scoped key keeps its capabilities and the revoked key stays revoked") {
            w.seedKeys()
            w.install()
            w.fake.failRead(w.Metadata, f)
            w.issue("new-key", "pipeline:read")
            w.revoke("legacy")
            w.fake.healRead(w.Metadata)
            assertAccessUnchanged(f.toString)
            assert(!w.fake.get(w.Metadata).get.contains("legacy"), "revoke wrote metadata for the label from an unread map")
        }
    }

    // ================================================================ Decision 2: issue order

    test("issue writes the metadata first, then the key") {
        w.seedKeys()
        w.install()
        val r = w.issue("new-key", "pipeline:read")
        assert(w.status(r) == 200, r.getBody)
        val order = w.fake.writes.asScala.toList.map(_.path).filter(p => p == w.ApiKeys || p == w.Metadata)
        assert(order == List(w.Metadata, w.ApiKeys), order)
    }

    test("pin: issue: the key write refused after the metadata write answers a failure, never 200, and leaves no live key") {
        w.seedKeys()
        w.install()
        w.fake.refuseWrites(w.ApiKeys, 403)
        val r = w.issue("new-key", "pipeline:read")
        assert(w.status(r) != 200, r.getBody)
        assert(!r.getBody.contains("\"value\""), r.getBody)
        assert(!w.fake.get(w.ApiKeys).get.contains("new-key"))
        assertAccessUnchanged("refused key write")
    }

    // ================================================================ healthy store (pins: pass once the seam exists)

    test("pin: healthy issue keeps every earlier key and metadata entry") {
        w.seedKeys()
        w.install()
        val before = w.fake.snapshot
        val r = w.issue("new-key", "pipeline:read")
        assert(w.status(r) == 200, r.getBody)
        val keys = w.fake.get(w.ApiKeys).get
        assert(keys - "new-key" == before(w.ApiKeys))
        assert(keys("new-key") == w.field(r, "value"))
        assert(w.fake.get(w.Metadata).get - "new-key" == before(w.Metadata))
        assertAccessUnchanged("healthy issue")
    }

    test("pin: healthy duplicate label still answers 409 'already exists' and writes nothing") {
        w.seedKeys()
        w.install()
        val r = w.issue("scoped", "pipeline:read")
        assert(w.status(r) == 409, r.getBody)
        assert(w.error(r).contains("already exists"), r.getBody)
        assert(w.fake.attempts.isEmpty, w.fake.attempts)
    }

    test("pin: healthy revoke keeps capabilities and marks revoked; other entries unchanged") {
        w.seedKeys()
        w.install()
        val before = w.fake.snapshot
        val r = w.revoke("scoped")
        assert(w.status(r) == 200, r.getBody)
        val meta = w.fake.get(w.Metadata).get
        assert(meta - "scoped" == before(w.Metadata) - "scoped")
        val o = JsonParser.parseString(meta("scoped")).getAsJsonObject
        assert(o.get("revoked").getAsBoolean)
        assert(o.getAsJsonArray("capabilities").asScala.map(_.getAsString).toList == List("pipeline:read"))
        assert(w.fake.get(w.ApiKeys) == before.get(w.ApiKeys), "revoke keeps the value in api-keys")
    }

    test("pin: healthy rotate replaces one value and keeps the rest; rotate of ui keeps the other ui-api-key fields") {
        w.seedKeys()
        w.install()
        val before = w.fake.snapshot
        val r = w.rotate("ui")
        assert(w.status(r) == 200, r.getBody)
        val v = w.field(r, "value")
        assert(w.fake.get(w.ApiKeys).get == before(w.ApiKeys) + ("ui" -> v))
        assert(w.fake.get(w.UiKey).get == Map("apiKey" -> v, "note" -> "kept-field-value"))
        assert(w.fake.get(w.Metadata) == before.get(w.Metadata))
    }

    test("pin: healthy revoke or rotate of an unknown label still answers 404") {
        w.seedKeys()
        w.install()
        assert(w.status(w.revoke("nobody")) == 404)
        assert(w.status(w.rotate("nobody")) == 404)
        assert(w.fake.attempts.isEmpty, w.fake.attempts)
    }

    test("pin: healthy list answers 200 with every label; a fresh store lists no keys") {
        w.install()
        val empty = w.list()
        assert(w.status(empty) == 200, empty.getBody)
        assert(JsonParser.parseString(empty.getBody).getAsJsonObject.getAsJsonArray("keys").size == 0)
        w.seedKeys()
        val r = w.list()
        assert(w.status(r) == 200, r.getBody)
        val labels = JsonParser.parseString(r.getBody).getAsJsonObject.getAsJsonArray("keys").asScala.map(_.getAsJsonObject.get("label").getAsString).toSet
        assert(labels == Set("ui", "scoped", "revoked", "legacy"))
        w.fake.allValues.filter(_.contains("-value-")).foreach(v => assert(!r.getBody.contains(v)))
    }

    test("pin: healthy PUT /secrets/ui-api-key mirrors into api-keys keeping every other label") {
        w.seedKeys()
        w.install()
        val before = w.fake.snapshot
        val fresh = "fresh-ui-value-0000000000000000000000000000000000000000000000000"
        val r = w.put("ui-api-key", "{\"apiKey\":\"" + fresh + "\",\"note\":\"kept-field-value\"}")
        assert(w.status(r) == 200, r.getBody)
        assert(w.fake.get(w.ApiKeys).get == before(w.ApiKeys) + ("ui" -> fresh))
        assert(w.fake.get(w.Metadata) == before.get(w.Metadata))
    }

    // ================================================================ review follow-up: second write of a two-secret change fails
    // (rotate of `ui` writes api-keys then ui-api-key; PUT /secrets/ui-api-key
    // writes ui-api-key then api-keys). A refused second write puts the first
    // secret back; a second write that landed with its answer lost is a
    // success; when the re-read cannot tell, nothing is undone and the answer
    // says the two copies may disagree.

    private val FreshUi = "fresh-ui-value-0000000000000000000000000000000000000000000000000"
    private def putUi(): ResponseEntity[String] = w.put("ui-api-key", "{\"apiKey\":\"" + FreshUi + "\",\"note\":\"kept-field-value\"}")

    /** Runs `f` on the `n`th read of `path` (afterReadHook), once. */
    private def onRead(path: String, n: Int)(f: => Unit): Unit = {
        val count = new java.util.concurrent.atomic.AtomicInteger
        ai.datris.util.KeyStoreReflect.setAfterReadHook(p => if (p == path && count.incrementAndGet() == n) f)
    }

    private def assertNoLeak(r: ResponseEntity[String]): Unit = {
        assert(!r.getBody.contains("\"value\""), r.getBody)
        LeakMarkers.foreach(m => assert(!r.getBody.contains(m), r.getBody))
    }

    test("rotate of ui with the ui-api-key write refused: non-200, the old key is put back, ui-api-key unchanged") {
        w.seedKeys()
        w.install()
        val before = w.fake.snapshot
        w.fake.refuseWrites(w.UiKey, 403)
        val r = w.rotate("ui")
        assert(w.status(r) != 200, r.getBody)
        assertNoLeak(r)
        assert(w.fake.get(w.ApiKeys) == before.get(w.ApiKeys), "api-keys ui was not put back")
        assert(w.fake.get(w.UiKey) == before.get(w.UiKey))
    }

    test("rotate of ui: ui-api-key refused and api-keys changed from outside before the put-back: 'rotated but its copy for the UI was not updated'") {
        w.seedKeys()
        w.install()
        w.fake.refuseWrites(w.UiKey, 403)
        val outside = w.fake.get(w.ApiKeys).get + ("cli-key" -> "written-by-the-vault-cli-0000000000000")
        onRead(w.UiKey, 2)(w.fake.outsideWrite(w.ApiKeys, outside)) // the re-read after the refused write
        val r = w.rotate("ui")
        assert(w.status(r) == 500, r.getBody)
        assert(w.error(r) == KeysAPIController.RotateCopyNotUpdated, r.getBody)
        assert(w.error(r).contains("rotated but its copy for the UI was not updated"))
        assert(w.fake.get(w.ApiKeys).contains(outside), "the outside value must be kept")
        assertNoLeak(r)
    }

    test("rotate of ui: the ui-api-key write lands but its answer is lost: 200, both copies hold the new value") {
        w.seedKeys()
        w.install()
        val before = w.fake.snapshot
        w.fake.loseWriteResponses(w.UiKey)
        val r = w.rotate("ui")
        assert(w.status(r) == 200, r.getBody)
        val v = w.field(r, "value")
        assert(w.fake.get(w.ApiKeys).get == before(w.ApiKeys) + ("ui" -> v))
        assert(w.fake.get(w.UiKey).get == Map("apiKey" -> v, "note" -> "kept-field-value"))
    }

    test("rotate of ui: ui-api-key refused and it cannot be read back: nothing undone, the answer says the copies may not match") {
        w.seedKeys()
        w.install()
        val before = w.fake.snapshot
        w.fake.refuseWrites(w.UiKey, 403)
        onRead(w.UiKey, 1)(w.fake.failRead(w.UiKey, Error))
        val r = w.rotate("ui")
        assert(w.status(r) == 500, r.getBody)
        assert(w.error(r) == KeysAPIController.RotateCopyUnknown, r.getBody)
        assert(w.fake.get(w.ApiKeys).get("ui") != before(w.ApiKeys)("ui"), "api-keys must not be rolled back when the copy could not be read")
        assert(w.fake.get(w.UiKey) == before.get(w.UiKey))
        assertNoLeak(r)
    }

    test("PUT /secrets/ui-api-key with the api-keys write refused: non-200, ui-api-key and api-keys as before") {
        w.seedKeys()
        w.install()
        val before = w.fake.snapshot
        w.fake.refuseWrites(w.ApiKeys, 403)
        val r = putUi()
        assert(w.status(r) != 200, r.getBody)
        assert(w.fake.get(w.UiKey) == before.get(w.UiKey), "ui-api-key was not put back")
        assert(w.fake.get(w.ApiKeys) == before.get(w.ApiKeys))
        assertNoLeak(r)
    }

    test("PUT /secrets/ui-api-key creating it, with the api-keys write refused: non-200 and ui-api-key absent again") {
        w.fake.seed(w.ApiKeys, Map("ui" -> w.uiValue, "scoped" -> w.scopedValue))
        w.install()
        w.fake.refuseWrites(w.ApiKeys, 403)
        val r = putUi()
        assert(w.status(r) != 200, r.getBody)
        assert(w.fake.get(w.UiKey).isEmpty, "the ui-api-key created by this save was not removed")
    }

    test("PUT /secrets/ui-api-key: api-keys refused and the put-back of ui-api-key refused too: an answer saying the key store was not updated") {
        w.seedKeys()
        w.install()
        w.fake.refuseWrites(w.ApiKeys, 403)
        onRead(w.ApiKeys, 2)(w.fake.refuseWrites(w.UiKey, 403)) // the re-read after the refused write
        val r = putUi()
        assert(w.status(r) == 500, r.getBody)
        assert(w.error(r) == SecretsAPIController.UiMirrorNotUpdated, r.getBody)
        assertNoLeak(r)
    }

    test("PUT /secrets/ui-api-key: the api-keys write lands but its answer is lost: 200, both hold the new value") {
        w.seedKeys()
        w.install()
        val before = w.fake.snapshot
        w.fake.loseWriteResponses(w.ApiKeys)
        val r = putUi()
        assert(w.status(r) == 200, r.getBody)
        assert(w.fake.get(w.ApiKeys).get == before(w.ApiKeys) + ("ui" -> FreshUi))
        assert(w.fake.get(w.UiKey).get("apiKey") == FreshUi)
    }

    test("PUT /secrets/ui-api-key: api-keys refused and it cannot be read back: nothing undone, the answer says they may not match") {
        w.seedKeys()
        w.install()
        val before = w.fake.snapshot
        w.fake.refuseWrites(w.ApiKeys, 403)
        onRead(w.ApiKeys, 1)(w.fake.failRead(w.ApiKeys, Error))
        val r = putUi()
        assert(w.status(r) == 500, r.getBody)
        assert(w.error(r) == SecretsAPIController.UiMirrorUnknown, r.getBody)
        assert(w.fake.get(w.UiKey).get("apiKey") == FreshUi, "ui-api-key must not be rolled back when api-keys could not be read")
        assert(w.fake.get(w.ApiKeys) == before.get(w.ApiKeys))
        assertNoLeak(r)
    }

    test("PUT /secrets/ui-api-key: api-keys changed from outside between read and write: 409 with the key store's text, ui-api-key put back") {
        w.seedKeys()
        w.install()
        val before = w.fake.snapshot
        val outside = w.fake.get(w.ApiKeys).get + ("cli-key" -> "written-by-the-vault-cli-0000000000000")
        onRead(w.ApiKeys, 1)(w.fake.outsideWrite(w.ApiKeys, outside))
        val r = putUi()
        assert(w.status(r) == 409, r.getBody)
        assert(w.error(r) == KeyStoreChanged, r.getBody)
        assert(w.fake.get(w.ApiKeys).contains(outside))
        assert(w.fake.get(w.UiKey) == before.get(w.UiKey))
    }

    for (f <- Failures) {
        test(s"PUT /secrets/ui-api-key with api-keys unreadable ($f) answers the key store's text exactly") {
            w.seedKeys()
            w.install()
            w.fake.failRead(w.ApiKeys, f)
            val r = putUi()
            assert(w.status(r) == 503, r.getBody)
            assert(w.error(r) == KeyStoreUnreadable, r.getBody)
            assert(w.fake.attempts.isEmpty, w.fake.attempts)
        }
    }

    test("PUT /secrets/ui-api-key with ui-api-key unreadable answers the secret store's text") {
        w.seedKeys()
        w.install()
        w.fake.failRead(w.UiKey, Error)
        val r = putUi()
        assert(w.status(r) == 503, r.getBody)
        assert(w.error(r) == SecretStoreUnreadable, r.getBody)
    }
}
