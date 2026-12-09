package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisException, ResolvedKey}
import ai.datris.testsupport.GlobalStateFixture
import com.google.common.cache.Cache
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import scala.util.{Failure, Success}

/** plans/stories/api-key-rejected-at-startup.md, Acceptance 2 (owner ruling
  * 2026-12-08). Key store unavailable, then available: the key check answers
  * the outage first and resolves the same key next, with nothing remembered
  * from the failure (`resolveKey` caches successes only). Every test here is
  * a pin: it passes before the story and must pass after it. */
class APIKeyValidatorOutageRecoverySpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val keys = Map("ci" -> "val-ci", "reader" -> "val-reader")
    private val metadata = Map("reader" -> """{"capabilities":["pipeline:read"],"revoked":false,"keyId":"k1"}""")

    override def beforeEach(): Unit = APIKeyValidator.invalidateCache()
    override def afterEach(): Unit = APIKeyValidator.invalidateCache()

    private def cache: Cache[String, ResolvedKey] = {
        val f = APIKeyValidator.getClass.getDeclaredField("resolvedKeyCache")
        f.setAccessible(true)
        f.get(APIKeyValidator).asInstanceOf[Cache[String, ResolvedKey]]
    }

    test("pin: directoryOver fed a failing key-store read answers the outage; a new one fed a good read resolves the same key") {
        val down = APIKeyValidator.directoryOver(() => throw new DatrisException(APIKeyValidator.KeyStoreUnavailableMessage), () => metadata)
        val e = intercept[DatrisException](down.byLabel("reader"))
        assert(e.getMessage == APIKeyValidator.KeyStoreUnavailableMessage)
        assert(APIKeyValidator.isStoreOutage(e.getMessage))

        val up = APIKeyValidator.directoryOver(() => keys, () => metadata)
        val rk = up.byLabel("reader").getOrElse(fail("the key did not resolve once the store was readable"))
        assert(rk.label == "reader" && rk.keyId.contains("k1"))
    }

    test("pin: validateAgainst fed a failing metadata read answers the outage; fed a good read it accepts the same key") {
        val e = intercept[DatrisException](APIKeyValidator.validateAgainst(
            "val-reader",
            keys,
            APIKeyValidator.metadataFrom(Failure(new RuntimeException("vault sealed")))
        ))
        assert(e.getMessage == APIKeyValidator.MetadataUnavailableMessage)
        val m = new java.util.HashMap[String, String]()
        metadata.foreach { case (k, v) => m.put(k, v) }
        APIKeyValidator.validateAgainst("val-reader", keys, APIKeyValidator.metadataFrom(Success(Some(m))))
        assert(APIKeyValidator.resolveAgainst("val-reader", keys, APIKeyValidator.metadataFrom(Success(Some(m)))).label == "reader")
    }

    test("pin: an unknown value and a value rotated away are 'Invalid x-api-key'; a revoked one is 'is revoked'") {
        val before = Map("ci" -> "val-old")
        val afterRotate = Map("ci" -> "val-new")
        APIKeyValidator.validateAgainst("val-old", before, Map.empty)
        val rotated = intercept[DatrisException](APIKeyValidator.validateAgainst("val-old", afterRotate, Map.empty))
        assert(rotated.getMessage == APIKeyValidator.InvalidKeyMessage)
        val unknown = intercept[DatrisException](APIKeyValidator.resolveAgainst("never-issued", afterRotate, Map.empty))
        assert(unknown.getMessage == APIKeyValidator.InvalidKeyMessage)
        val revoked = intercept[RevokedKeyException](
            APIKeyValidator.resolveAgainst("val-r", Map("r" -> "val-r"), Map("r" -> """{"capabilities":["pipeline:read"],"revoked":true}"""))
        )
        assert(revoked.getMessage == "API key 'r' is revoked")
        for (e <- Seq(rotated, unknown, revoked)) assert(!APIKeyValidator.isStoreOutage(e.getMessage))
    }

    test("pin: a metadata read failure inside the key check is the outage message (503), not a bad key") {
        val e =
            intercept[DatrisException](APIKeyValidator.resolveAgainst("val-ci", keys, APIKeyValidator.metadataFrom(Failure(new RuntimeException("vault 503")))))
        assert(e.getMessage == APIKeyValidator.MetadataUnavailableMessage && APIKeyValidator.isStoreOutage(e.getMessage))
    }

    test("pin: resolveKey remembers nothing from a throw (no cache entry), then resolves the same key") {
        // A key check that throws (the half-built environment of a starting
        // server: DatrisEnvironment.values is null).
        GlobalStateFixture.installEnv(null)
        intercept[Throwable](APIKeyValidator.resolveKey("val-ci"))
        assert(cache.getIfPresent("val-ci") == null, "a failed check left a cache entry")
        assert(cache.size == 0)

        // Keys on, no key: the missing-key refusal is not cached either.
        GlobalStateFixture.installEnv(ScopeDenialFixturesForUtil.keysOnEnv)
        intercept[DatrisException](APIKeyValidator.resolveKey(null))
        assert(cache.size == 0)

        // The store answers again: the same value resolves (seeded as a
        // successful read would leave it) and only then is cached.
        val ok = ResolvedKey(None, "ci", Seq(ai.datris.model.Capability.FullAccess), isLegacyFullAccess = true)
        cache.put("val-ci", ok)
        assert(APIKeyValidator.resolveKey("val-ci") eq ok)
    }
}

/** A keys-on environment for this spec without reaching any store. */
private object ScopeDenialFixturesForUtil {
    def keysOnEnv: ai.datris.model.DatrisEnvironment =
        ai.datris.auth.ScopeDenialFixtures.auditEnv().copy(useApiKeys = true, useAuditLog = false)
}
