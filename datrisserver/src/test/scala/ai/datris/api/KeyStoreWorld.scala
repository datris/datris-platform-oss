package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.{DatrisEnvironment, ResolvedKey}
import ai.datris.util.{KeyStoreFake, KeyStoreReflect}
import com.google.gson.JsonParser
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity

import java.util.concurrent.CopyOnWriteArrayList

/** Story: Key and secret writes refuse to proceed when the store could not be
  * read (plans/stories/api-key-store-write-after-failed-read.md).
  *
  * The key and secret controllers over [[KeyStoreFake]], installed as
  * `SecretMapStore.backendOverride` before any controller call (so no call
  * here ever reaches the real Vault: the install fails first while the seam
  * is missing). Environment "test", API keys off for the request check (the
  * secrets controller's `APIKeyValidator.validate` is then a no-op; the scope
  * check still runs on the request's resolved key), audit log on with a
  * capturing sink. */
final class KeyStoreWorld {

    val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv().copy(useApiKeys = false)
    val fake = new KeyStoreFake
    val audits = new CopyOnWriteArrayList[AuditEntry]()

    val ApiKeys = "test/api-keys"
    val Metadata = "test/api-key-metadata"
    val UiKey = "test/ui-api-key"

    val uiValue = "ui-value-0000000000000000000000000000000000000000000000000000001"
    val scopedValue = "scoped-value-00000000000000000000000000000000000000000000000002"
    val revokedValue = "revoked-value-0000000000000000000000000000000000000000000000003"
    val legacyValue = "legacy-value-00000000000000000000000000000000000000000000000004"

    val scopedMeta = """{"capabilities":["pipeline:read"],"createdAt":"2026-12-01","createdBy":"admin","revoked":false,"keyId":"k_000000000002"}"""
    val revokedMeta =
        """{"capabilities":["pipeline:read"],"createdAt":"2026-12-01","createdBy":"admin","revoked":true,"revokedAt":"2026-12-02","revokedBy":"admin","keyId":"k_000000000003"}"""
    val uiMeta = """{"capabilities":["*:*"],"createdAt":"2026-12-01","createdBy":"system","revoked":false,"keyId":"k_000000000001"}"""

    /** An install with keys in use: a scoped key, a revoked key, a legacy key (no metadata) and the UI key. */
    def seedKeys(): Unit = {
        fake.seed(ApiKeys, Map("ui" -> uiValue, "scoped" -> scopedValue, "revoked" -> revokedValue, "legacy" -> legacyValue))
        fake.seed(Metadata, Map("ui" -> uiMeta, "scoped" -> scopedMeta, "revoked" -> revokedMeta))
        fake.seed(UiKey, Map("apiKey" -> uiValue, "note" -> "kept-field-value"))
    }

    private var saved: DatrisEnvironment = _

    def open(): Unit = {
        saved = DatrisEnvironment.values
        ScopeDenialFixtures.install(env)
        AuditLog.sinkOverride = (e: AuditEntry) => { audits.add(e); () }
    }

    /** Point SecretMapStore at the fake. Call before every controller call. */
    def install(): Unit = KeyStoreReflect.setBackend(fake.backend)

    def close(): Unit = {
        KeyStoreReflect.reset()
        AuditLog.sinkOverride = null
        ScopeDenialFixtures.install(saved)
    }

    def keys: KeysAPIController = new KeysAPIController
    def secrets: SecretsAPIController = new SecretsAPIController

    def issue(label: String, caps: String*): ResponseEntity[String] =
        keys.issueKey("{\"label\":\"" + label + "\",\"capabilities\":[" + caps.map("\"" + _ + "\"").mkString(",") + "]}")

    def rotate(label: String): ResponseEntity[String] = keys.rotateKey(label)
    def revoke(label: String): ResponseEntity[String] = keys.revokeKey(label)
    def list(): ResponseEntity[String] = keys.listKeys()

    val admin: ResolvedKey = ScopeDenialFixtures.key("ops-admin", "secret:read", "secret:write")
    val tapAgent: ResolvedKey = ScopeDenialFixtures.key("tap-agent", "secret:read:_type=tap", "secret:write:_type=tap")

    def request(rk: ResolvedKey, method: String, name: String): HttpServletRequest =
        ScopeDenialFixtures.request(rk, method, "/api/v1/secrets/" + name)._1

    def put(name: String, body: String, rk: ResolvedKey = admin): ResponseEntity[String] =
        secrets.putSecret(null, name, body, request(rk, "PUT", name))

    def delete(name: String, rk: ResolvedKey = admin): ResponseEntity[String] =
        secrets.deleteSecret(null, name, request(rk, "DELETE", name))

    def status(r: ResponseEntity[String]): Int = r.getStatusCode.value

    def error(r: ResponseEntity[String]): String =
        try {
            val o = JsonParser.parseString(r.getBody).getAsJsonObject
            if (o.has("error") && !o.get("error").isJsonNull) o.get("error").getAsString else null
        } catch { case _: Exception => null }

    def field(r: ResponseEntity[String], name: String): String =
        JsonParser.parseString(r.getBody).getAsJsonObject.get(name).getAsString
}

object KeyStoreWorld {
    val KeyStoreUnreadable = "Could not read the key store; nothing was changed"
    val SecretStoreUnreadable = "Could not read the secret store; nothing was changed"
    val KeyStoreChanged = "The key store changed while this request was in progress; nothing was changed"
}
