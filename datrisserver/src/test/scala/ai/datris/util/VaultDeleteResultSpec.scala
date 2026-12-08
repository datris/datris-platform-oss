package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import io.github.jopenlibs.vault.Vault
import io.github.jopenlibs.vault.api.Logical
import io.github.jopenlibs.vault.response.LogicalResponse
import io.github.jopenlibs.vault.rest.RestResponse
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.{mock, when}
import org.scalatest.funsuite.AnyFunSuite

/** Review follow-up to plans/stories/api-key-store-write-after-failed-read.md
  * (finding 5): `VaultSecretsUtil.deleteSecret` decides on the HTTP status
  * like `writeSecret`. The driver does not throw on a 403, which used to
  * answer DELETE /secrets/{name} with 200 and nothing deleted. A 404 (nothing
  * there) stays a success: deleting a missing secret answers as before. */
class VaultDeleteResultSpec extends AnyFunSuite {

    private def util(status: Int): VaultSecretsUtil = {
        val vault = mock(classOf[Vault])
        val logical = mock(classOf[Logical])
        val r = mock(classOf[LogicalResponse])
        when(r.getRestResponse).thenReturn(new RestResponse(status, "application/json", "{\"errors\":[\"permission denied\"]}".getBytes("UTF-8")))
        when(vault.logical()).thenReturn(logical)
        when(logical.delete(anyString())).thenReturn(r)
        new VaultSecretsUtil(vault)
    }

    test("deleteResult: 200, 204 and 404 succeed; 400, 403, 412, 500 and 503 do not") {
        Seq(200, 204, 404).foreach(st => assert(VaultSecretsUtil.deleteResult(st).isSuccess, st))
        Seq(400, 403, 412, 500, 503, -1).foreach(st => assert(VaultSecretsUtil.deleteResult(st).isFailure, st))
    }

    test("deleteSecret returns normally on 204, and on 404 (already absent)") {
        util(204).deleteSecret("test/tap-s3")
        util(404).deleteSecret("test/tap-s3")
    }

    test("deleteSecret throws on 403 and 500, never a false success") {
        Seq(403, 500).foreach { st =>
            val e = intercept[Throwable](util(st).deleteSecret("test/tap-s3"))
            assert(!e.isInstanceOf[AssertionError], st + ": " + e)
        }
    }
}
