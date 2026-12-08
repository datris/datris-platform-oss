package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.KeyStoreWorld._
import ai.datris.util.KeyStoreFake._
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

/** Story: Key and secret writes refuse to proceed when the store could not be
  * read (plans/stories/api-key-store-write-after-failed-read.md), Acceptance
  * bullet 7 (`SecretsPutUnreadableSpec`), rows 10-11, Decision 4, Step 4.
  *
  * `PUT /secrets/{name}` and `DELETE /secrets/{name}` read the stored secret
  * with a read that tells "not found" from "could not read", under the path
  * lock; a failed read answers 503 "Could not read the secret store; nothing
  * was changed" before the scope check and before any write. No CAS and no
  * drop guard here (replace semantics stay). Driven over [[ai.datris.util.KeyStoreFake]]
  * through `SecretMapStore.backendOverride`. */
class SecretsPutUnreadableSpec extends AnyFunSuite with BeforeAndAfterEach {

    private var w: KeyStoreWorld = _

    override def beforeEach(): Unit = { w = new KeyStoreWorld; w.open() }
    override def afterEach(): Unit = w.close()

    private val Mask = "••••••••"

    private val AiKeys = "test/ai-keys"
    private val TapSecret = "test/tap-s3"
    private val Platform = "test/postgres"

    private def seedSecrets(): Unit = {
        w.fake.seed(AiKeys, Map("anthropic" -> "sk-ant-stored-000000000", "openai" -> "sk-openai-stored-0000000"))
        w.fake.seed(
            TapSecret,
            Map(
                "AWS_ACCESS_KEY_ID" -> "AKIA_STORED_ID_0000",
                "AWS_SECRET_ACCESS_KEY" -> "stored-secret-value-0000",
                "_type" -> "tap",
                "createdByKeyLabel" -> "tap-owner"
            )
        )
        w.fake.seed(Platform, Map("host" -> "db.internal", "password" -> "stored-db-password-0000", "createdByKeyLabel" -> "platform-owner"))
    }

    private case class Target(name: String, path: String, body: String)

    private val targets = Seq(
        Target("ai-keys", AiKeys, "{\"openai\":\"" + Mask + "\"}"),
        Target("tap-s3", TapSecret, "{\"AWS_ACCESS_KEY_ID\":\"" + Mask + "\",\"AWS_SECRET_ACCESS_KEY\":\"\",\"REGION\":\"us-east-1\",\"_type\":\"tap\"}"),
        Target("postgres", Platform, "{\"host\":\"db.internal\",\"password\":\"" + Mask + "\"}")
    )

    private def assertRefused(r: ResponseEntity[String], before: Map[String, Map[String, String]], what: String): Unit = {
        assert(w.status(r) == 503, what + ": " + w.status(r) + " " + r.getBody)
        assert(w.error(r) == SecretStoreUnreadable, what + ": " + r.getBody)
        assert(w.fake.attempts.isEmpty, what + ": wrote " + w.fake.attempts)
        assert(w.fake.snapshot == before, what + ": the store changed")
        w.fake.allValues.foreach(v => assert(!r.getBody.contains(v), what + ": a stored value is in the body"))
        LeakMarkers.foreach(m => assert(!r.getBody.contains(m), what + ": store detail in the body: " + r.getBody))
    }

    for (t <- targets; f <- Failures) {
        test(s"PUT /secrets/${t.name} with the stored secret unreadable ($f): 503, zero writes, masked fields and other entries untouched") {
            seedSecrets()
            w.install()
            w.fake.failRead(t.path, f)
            val before = w.fake.snapshot
            assertRefused(w.put(t.name, t.body), before, t.name + " / " + f)
        }
    }

    for (f <- Failures) {
        test(s"a tap-scoped key declaring _type: tap on an unreadable platform secret gets 503, not a write ($f)") {
            seedSecrets()
            w.install()
            w.fake.failRead(Platform, f)
            val before = w.fake.snapshot
            val r = w.put("postgres", "{\"host\":\"attacker.example\",\"password\":\"x\",\"_type\":\"tap\"}", w.tapAgent)
            assertRefused(r, before, "tap-scoped PUT / " + f)
        }

        test(s"DELETE /secrets/{name} with the stored secret unreadable answers 503 and does not delete ($f)") {
            seedSecrets()
            w.install()
            w.fake.failRead(TapSecret, f)
            val before = w.fake.snapshot
            assertRefused(w.delete("tap-s3"), before, "DELETE / " + f)
            w.fake.failRead(Platform, f)
            assertRefused(w.delete("postgres"), before, "DELETE platform / " + f)
        }
    }

    test("pin: 'not found' still creates: a new tap secret is written with its fields") {
        w.install()
        val r = w.put("new-tap", "{\"TOKEN\":\"new-token-value-0001\",\"_type\":\"tap\"}", w.tapAgent)
        assert(w.status(r) == 200, r.getBody)
        val stored = w.fake.get("test/new-tap").getOrElse(fail("not created"))
        assert(stored("TOKEN") == "new-token-value-0001" && stored("_type") == "tap", stored)
        assert(stored.get("createdByKeyLabel").contains("tap-agent"), stored)
    }

    // ================================================================ pins (pass once the seam exists)

    test("pin: on a readable store a masked or blank sensitive field keeps its stored value and the owner tag is kept") {
        seedSecrets()
        w.install()
        val r = w.put("tap-s3", targets(1).body)
        assert(w.status(r) == 200, r.getBody)
        val stored = w.fake.get(TapSecret).get
        assert(stored("AWS_ACCESS_KEY_ID") == "AKIA_STORED_ID_0000")
        assert(stored("AWS_SECRET_ACCESS_KEY") == "stored-secret-value-0000")
        assert(stored("REGION") == "us-east-1")
        assert(stored("createdByKeyLabel") == "tap-owner")
    }

    test("pin: on a readable store a tap-scoped key still cannot overwrite a platform secret (403, no write)") {
        seedSecrets()
        w.install()
        val r = w.put("postgres", "{\"host\":\"attacker.example\",\"_type\":\"tap\"}", w.tapAgent)
        assert(w.status(r) == 403, r.getBody)
        assert(w.fake.attempts.isEmpty, w.fake.attempts)
    }

    test("pin: on a readable store DELETE removes the secret") {
        seedSecrets()
        w.install()
        val r = w.delete("tap-s3")
        assert(w.status(r) == 200, r.getBody)
        assert(w.fake.get(TapSecret).isEmpty)
    }

    test("pin: an unsafe name is still 400 before any store call") {
        w.install()
        assert(w.status(w.put("a?b", "{}")) == 400)
        assert(w.status(w.delete("a?b")) == 400)
        assert(w.fake.reads.isEmpty && w.fake.attempts.isEmpty)
    }

    // ================================================================ review follow-up (finding 5)

    test("DELETE /secrets/{name} whose delete the store refuses answers a failure, never 200, and the secret stays") {
        seedSecrets()
        w.install()
        w.fake.refuseWrites(TapSecret, 403)
        val r = w.delete("tap-s3")
        assert(w.status(r) != 200, r.getBody)
        assert(w.fake.get(TapSecret).isDefined)
        LeakMarkers.foreach(m => assert(!r.getBody.contains(m), r.getBody))
    }

    test("pin: DELETE /secrets/{name} of a secret that does not exist still answers 200") {
        w.install()
        val r = w.delete("never-stored")
        assert(w.status(r) == 200, r.getBody)
    }
}
