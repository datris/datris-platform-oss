package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import io.github.jopenlibs.vault.{Vault, VaultException}
import io.github.jopenlibs.vault.api.{Logical, WriteOptions}
import io.github.jopenlibs.vault.response.{DataMetadata, LogicalResponse}
import io.github.jopenlibs.vault.rest.RestResponse
import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.{mock, when}
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.CopyOnWriteArrayList
import scala.collection.JavaConverters._

/** Story: Key and secret writes refuse to proceed when the store could not be
  * read (plans/stories/api-key-store-write-after-failed-read.md), Acceptance
  * bullet 3 (`VaultWriteResultSpec`), Decision 3 and Step 1.
  *
  * `VaultSecretsUtil.writeResult(status)` (pure, beside `readResult`) and the
  * three backend members over a mocked vault-java-driver: the driver does not
  * throw on 400/403/404, so `writeSecret` must decide on the status. Members
  * the story adds are reached through [[KeyStoreReflect]]. */
class VaultWriteResultSpec extends AnyFunSuite {

    // ================================================================ writeResult (pure)

    test("writeResult: 200 and 204 succeed") {
        Seq(200, 204).foreach(st => assert(KeyStoreReflect.writeSucceeds(st), st))
    }

    test("writeResult: 400, 403, 404, 412 and 500 do not succeed") {
        Seq(400, 403, 404, 412, 500, 503).foreach(st => assert(!KeyStoreReflect.writeSucceeds(st), st))
    }

    // ================================================================ over the driver

    private def response(status: Int, body: String = "", data: Map[String, String] = Map.empty, version: Option[Long] = None): LogicalResponse = {
        val r = mock(classOf[LogicalResponse])
        when(r.getRestResponse).thenReturn(new RestResponse(status, "application/json", body.getBytes("UTF-8")))
        when(r.getData).thenReturn(new java.util.LinkedHashMap[String, String](data.asJava))
        val md = version.map(v => new DataMetadata(new java.util.HashMap[String, String](Map(DataMetadata.VERSION_KEY -> v.toString).asJava)))
            .getOrElse(new DataMetadata(new java.util.HashMap[String, String]()))
        when(r.getDataMetadata).thenReturn(md)
        r
    }

    /** A VaultSecretsUtil whose every write overload answers `writeAnswer`; `options` collects the WriteOptions passed. */
    private def util(
        writeAnswer: () => LogicalResponse,
        readAnswer: () => LogicalResponse = () => response(404)
    ): (VaultSecretsUtil, CopyOnWriteArrayList[WriteOptions]) = {
        val vault = mock(classOf[Vault])
        val logical = mock(classOf[Logical])
        val options = new CopyOnWriteArrayList[WriteOptions]()
        when(vault.logical()).thenReturn(logical)
        when(logical.write(anyString(), any[java.util.Map[String, Object]]())).thenAnswer(_ => writeAnswer())
        when(logical.write(anyString(), any[java.util.Map[String, Object]](), any[Integer]())).thenAnswer(_ => writeAnswer())
        when(logical.write(anyString(), any[java.util.Map[String, Object]](), any[Integer](), any[WriteOptions]())).thenAnswer { i =>
            Option(i.getArgument[WriteOptions](3)).foreach(options.add)
            writeAnswer()
        }
        when(logical.read(anyString())).thenAnswer(_ => readAnswer())
        when(logical.read(anyString(), any[java.lang.Boolean](), any[Integer]())).thenAnswer(_ => readAnswer())
        (new VaultSecretsUtil(vault), options)
    }

    private def data(kv: (String, String)*): java.util.Map[String, Object] = {
        val m = new java.util.LinkedHashMap[String, Object]()
        kv.foreach { case (k, v) => m.put(k, v) }
        m
    }

    test("pin (passes today and after): writeSecret returns normally when Vault answers 200 or 204") {
        Seq(200, 204).foreach { st =>
            val (u, _) = util(() => response(st))
            u.writeSecret("test/api-keys", data("ui" -> "v"))
        }
    }

    test("writeSecret throws when Vault answers 400, 403 or 404 (the driver does not), never a false success") {
        Seq(400, 403, 404).foreach { st =>
            val (u, _) = util(() => response(st, "{\"errors\":[\"permission denied\"]}"))
            val e = intercept[Throwable](u.writeSecret("test/api-keys", data("ui" -> "v")))
            assert(!e.isInstanceOf[AssertionError], st + ": " + e)
        }
    }

    test("pin (passes today and after): writeSecret throws when the driver throws (5xx, 412)") {
        val (u, _) = util(() => throw new VaultException("Vault responded with HTTP status code: 500", 500))
        intercept[Throwable](u.writeSecret("test/api-keys", data("ui" -> "v")))
    }

    test("writeSecretCas passes the version as check-and-set and succeeds on 200") {
        val (u, options) = util(() => response(200))
        KeyStoreReflect.writeSecretCas(u, "test/api-keys", Map("ui" -> "v"), 7L)
        assert(options.size == 1, "writeSecretCas must write with WriteOptions().checkAndSet(version)")
        val cas = options.get(0).getOptionsMap.get(WriteOptions.CHECK_AND_SET_KEY)
        assert(cas != null && cas.toString == "7", options.get(0).getOptionsMap)
    }

    test("writeSecretCas: a KV v2 check-and-set mismatch surfaces SecretWriteConflict") {
        val body = "{\"errors\":[\"check-and-set parameter did not match the current version\"]}"
        val (u, _) = util(() => response(400, body))
        val e = intercept[Throwable](KeyStoreReflect.writeSecretCas(u, "test/api-keys", Map("ui" -> "v"), 7L))
        assert(KeyStoreReflect.isNamed(e, "SecretWriteConflict"), e.getClass.getName + ": " + e.getMessage)
    }

    test("writeSecretCas: any other refusal throws") {
        Seq(403, 404, 500).foreach { st =>
            val (u, _) = util(() => response(st, "{\"errors\":[\"permission denied\"]}"))
            val e = intercept[Throwable](KeyStoreReflect.writeSecretCas(u, "test/api-keys", Map("ui" -> "v"), 7L))
            assert(!e.isInstanceOf[AssertionError], st + ": " + e)
        }
    }

    test("tryGetSecretMapVersioned: 200 -> the map and the version from the data metadata") {
        val (u, _) = util(() => response(200), () => response(200, data = Map("ui" -> "v1"), version = Some(7L)))
        assert(KeyStoreReflect.tryGetSecretMapVersioned(u, "test/api-keys").get.contains((Map("ui" -> "v1"), 7L)))
    }

    test("tryGetSecretMapVersioned: 404 -> Success(None); 403, 500, 503 and a thrown error -> Failure") {
        val (absent, _) = util(() => response(200), () => response(404))
        assert(KeyStoreReflect.tryGetSecretMapVersioned(absent, "test/api-keys").get.isEmpty)
        Seq(403, 500, 503).foreach { st =>
            val (u, _) = util(() => response(200), () => response(st))
            assert(KeyStoreReflect.tryGetSecretMapVersioned(u, "test/api-keys").isFailure, st)
        }
        val (thrown, _) = util(() => response(200), () => throw new VaultException("connection refused"))
        assert(KeyStoreReflect.tryGetSecretMapVersioned(thrown, "test/api-keys").isFailure)
    }
}
