package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.DestinationAvailabilityUtil
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

/** Story: The Assistant's destination question also shows the supported
  * destinations that are not set up on this install
  * (plans/stories/assistant-destination-card-not-set-up.md), Acceptance
  * bullet "Server: after PUT /api/v1/secrets/{name} the next
  * availableStructuredDestinations() call recomputes" (D6: the cache is
  * cleared on every secret write and delete).
  *
  * The 60 s cache is primed with a fresh sentinel answer (the private
  * `cached` field, set by reflection), then a secret is written through the
  * controller over [[ai.datris.util.KeyStoreFake]] ([[KeyStoreWorld]]). The
  * next call must not return the sentinel. The original cache value is put
  * back afterwards so no other suite sees this one's answer. */
class SecretsAvailabilityCacheSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var w: KeyStoreWorld = _
    private val Sentinel: Seq[String] = Seq("sentinel-not-a-destination")

    private lazy val cacheField = {
        val f = DestinationAvailabilityUtil.getClass.getDeclaredFields
            .find(f => f.getName == "cached" || f.getName.endsWith("$$cached"))
            .getOrElse(fail("DestinationAvailabilityUtil has no cached field to prime"))
        f.setAccessible(true)
        f
    }

    private var savedCache: AnyRef = _

    override def beforeEach(): Unit = {
        savedCache = cacheField.get(DestinationAvailabilityUtil)
        w = new KeyStoreWorld
        w.open()
    }

    override def afterEach(): Unit =
        try w.close()
        finally cacheField.set(DestinationAvailabilityUtil, savedCache)

    private def prime(): Unit = {
        cacheField.set(DestinationAvailabilityUtil, (System.currentTimeMillis(), Sentinel))
        assert(DestinationAvailabilityUtil.availableStructuredDestinations() == Sentinel, "the primed cache must answer first")
    }

    test("after PUT /api/v1/secrets/{name} the next availableStructuredDestinations() call recomputes") {
        w.install()
        prime()
        val r = w.put("e2e-dest-sf", "{\"account\":\"acct\",\"user\":\"u\",\"password\":\"p-0000000000\"}")
        assert(w.status(r) == 200, r.getBody)
        val next = DestinationAvailabilityUtil.availableStructuredDestinations()
        assert(next != Sentinel, "the cache survived a secret write: the next call returned the cached answer")
    }

    test("after DELETE /api/v1/secrets/{name} the next availableStructuredDestinations() call recomputes") {
        w.fake.seed("test/e2e-dest-sf", Map("account" -> "acct", "user" -> "u", "password" -> "p-0000000000"))
        w.install()
        prime()
        val r = w.delete("e2e-dest-sf")
        assert(w.status(r) == 200, r.getBody)
        val next = DestinationAvailabilityUtil.availableStructuredDestinations()
        assert(next != Sentinel, "the cache survived a secret delete: the next call returned the cached answer")
    }

    test("pin: without a secret write the primed cache still answers (the cache itself is unchanged)") {
        w.install()
        prime()
        assert(DestinationAvailabilityUtil.availableStructuredDestinations() == Sentinel)
    }
}
