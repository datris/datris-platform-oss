package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{Capability, ResolvedKey, TapConfig, TenantContext, User}
import ai.datris.util.{AiSampleValuesMarkers, APIKeyValidator, TapScriptResult, TapTestPreviewCache}
import com.google.gson.{JsonArray, JsonObject}
import org.scalatest.funsuite.AnyFunSuite

/** Review round 1, finding 2 (plans/stories/tap-runs-hold-owner-scope-enforced.md):
  * `reuseLastTest` must not hand one caller the rows another caller's test
  * read through the callback. A held preview records who ran the test (kind,
  * label and key id, so a user and a key sharing a name differ) and whether
  * the script read through the callback; it is reused for a caller only when
  * the test did not use the callback or the caller is that same identity.
  * Otherwise reuse is declined and the request runs a fresh test under the
  * caller's own token (the `/tap/run` reuse branch treats a declined reuse as
  * a miss). */
class TapTestPreviewReuseIdentitySpec extends AnyFunSuite {

    private object Env extends AiSampleValuesMarkers

    private def asTenant[T](body: => T): T = {
        TenantContext.set(Env.testEnv.copy(environment = "tenant_a"))
        try body
        finally TenantContext.clear()
    }

    private val Url = "https://feed.example.org/v1/items"
    private val Id = Some("http:" + Url)
    private val tap = TapConfig(name = "src", description = "d", targetPipeline = "p1", scriptKind = "http", endpointUrl = Url)
    private val Columns = java.util.Arrays.asList("id")

    private def rows(n: Int): JsonArray = {
        val arr = new JsonArray()
        (0 until n).foreach { i =>
            val o = new JsonObject(); o.addProperty("id", i.toString); arr.add(o)
        }
        arr
    }

    private val admin = APIKeyValidator.resolveFromSession(User("ada", "h", User.RoleAdmin, null, null, null))
    private val edUser = APIKeyValidator.resolveFromSession(User("ed", "h", User.RoleEditor, null, null, null))
    private val edKey = ResolvedKey(None, "ed", Capability.parseList(Seq("tap:read", "tap:run")), isLegacyFullAccess = false, keyId = Some("k_ed1"))
    private val edKeyReissued = edKey.copy(keyId = Some("k_ed2"))
    private val ops = ResolvedKey(None, "ops", Capability.parseList(Seq("tap:read", "tap:run")), isLegacyFullAccess = false, keyId = Some("k_ops"))

    private def ok(used: Boolean) = TapScriptResult(staged = null, recordCount = 5, error = null, columns = Columns, usedCallback = used)

    private def heldBy(cache: TapTestPreviewCache, tester: ResolvedKey, used: Boolean): Unit =
        TapAPIController.holdTestPreview(
            cache,
            tap,
            ok(used),
            rows(5),
            previewTruncated = false,
            20,
            paramsSent = false,
            scriptId = Id,
            tester = Option(tester)
        )

    test("a test that read through the callback is reused only for the identity that ran it") {
        val cache = new TapTestPreviewCache()
        asTenant {
            heldBy(cache, admin, used = true)
            assert(cache.getFor(tap, 20, Some(admin)).isDefined, "the same caller")
            for (other <- Seq(ops, edUser, edKey, null))
                assert(cache.getFor(tap, 20, Option(other)).isEmpty, String.valueOf(other))
        }
    }

    test("a user and a key that share a name are different identities, and so are two issues of one key label") {
        val cache = new TapTestPreviewCache()
        asTenant {
            heldBy(cache, edKey, used = true)
            assert(cache.getFor(tap, 20, Some(edKey)).isDefined)
            assert(cache.getFor(tap, 20, Some(edUser)).isEmpty, "the user ed is not the key ed")
            assert(cache.getFor(tap, 20, Some(edKeyReissued)).isEmpty, "a revoked and re-issued key is a new key")
        }
    }

    test("the same identity whose access changed since its test (capabilities cut, or now restricted) is not reused (review round 2, finding 3)") {
        val cache = new TapTestPreviewCache()
        asTenant {
            heldBy(cache, edKey, used = true)
            val cut = edKey.copy(capabilities = Capability.parseList(Seq("tap:read")))
            assert(cache.getFor(tap, 20, Some(cut)).isEmpty, "capabilities cut")
            assert(cache.getFor(tap, 20, Some(edKey.copy(restrictedSession = true))).isEmpty, "now answers as a restricted session")
            assert(cache.getFor(tap, 20, Some(edKey)).isDefined, "unchanged access still reuses")
            heldBy(cache, edUser, used = true)
            val restrictedEd = APIKeyValidator.resolveFromSession(
                User("ed", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = ai.datris.util.InMemoryUserDb.grants("Sales" -> "view"))
            )
            assert(cache.getFor(tap, 20, Some(restrictedEd)).isEmpty, "a user whose grants were cut")
        }
    }

    test("a test that did not read through the callback is reused for any caller, as before") {
        val cache = new TapTestPreviewCache()
        asTenant {
            heldBy(cache, admin, used = false)
            for (other <- Seq(admin, ops, edUser, edKey)) assert(cache.getFor(tap, 20, Some(other)).isDefined, other.label)
        }
    }

    test("a held preview with no recorded tester that used the callback is reused by nobody") {
        val cache = new TapTestPreviewCache()
        asTenant {
            heldBy(cache, null, used = true)
            assert(cache.getFor(tap, 20, Some(admin)).isEmpty && cache.getFor(tap, 20, None).isEmpty)
        }
    }

    test("the /tap/run reuse branch reads the cache for the request's caller") {
        val src = scala.io.Source.fromFile("src/main/scala/ai/datris/api/TapAPIController.scala")
        val text =
            try src.mkString
            finally src.close()
        assert(text.contains("TapTestPreviewCache.getFor(tapConfig, effectiveTestLimit, CapabilityCheck.resolvedKey(request))"), "reuse is keyed by the caller")
        assert(text.contains("tester = CapabilityCheck.resolvedKey(request)"), "the hold records the tester")
    }
}
