package ai.datris.incident

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.DatrisEnvironment
import ai.datris.util.{APIKeyValidator, SecretMapStore, SecretsUtil, StoreUnreadableException}
import com.google.gson.{Gson, JsonArray, JsonObject}
import org.slf4j.LoggerFactory

import java.security.SecureRandom
import scala.collection.JavaConverters._

/** The recovery agent's own identity: an ordinary labeled API key issued by
  * the platform at startup when the feature is on. Every action the runner
  * takes is attributable to this label, scoped by its capability bundle,
  * policy-gated like any other agent, and revocable — revoke the key and
  * the runner is dead, independent of any flag.
  *
  * Deliberately minimal bundle (open decision #2 in the plan, resolved to
  * the recommendation): reads, tap run/update, job read, approvals it
  * queued, regenerate a pipeline's stored AI script. No deletes, no secrets,
  * no pipeline definition changes — schema
  * changes are always proposed to a human via the approval queue. */
object RecoveryKey {

    val Label = "recovery-agent"

    val Capabilities: Seq[String] = Seq(
        "tap:read",
        "tap:run",
        "tap:update",
        // The MCP `update_tap` tool writes through the upsert route
        // (POST /api/v1/tap), which the capability table classifies as
        // tap:create — without it, script repairs are refused at the gate.
        "tap:create",
        // pipeline:read also covers list_pipeline_versions / diff_pipeline_versions;
        // metadata:read covers get_lineage, find_data and get_provenance
        // (there is no lineage:* or provenance:* capability). RecoveryKeySpec
        // checks every DiagnosisTools / ExecutableTools entry maps to one of these.
        "pipeline:read",
        "job:read",
        "metadata:read",
        "query:postgres",
        "query:mongodb",
        "query:snowflake",
        "query:databricks",
        "query:sqlserver",
        "query:objectstore",
        "policy:read",
        "approval:read:owner=self",
        // run_doctor (GET /api/v1/doctor) during diagnosis — read-only.
        "config:read",
        // regenerate_pipeline_scripts (POST /pipelines/*/codegen-scripts/*/regenerate,
        // story 5a classification) — pipeline incidents regenerate their stored AI
        // script. Never the pipeline definition: no pipeline:create / delete.
        "pipeline:update"
        // `protect:*` is deliberately absent: an agent never reveals an
        // encrypted field value or rotates its key (ProtectCapabilityTemplatesSpec).
    )

    private val logger = LoggerFactory.getLogger(getClass)
    private val random = new SecureRandom()

    private def apiKeysSecretName: String = DatrisEnvironment.current.environment + "/api-keys"
    private def metadataSecretName: String = DatrisEnvironment.current.environment + "/api-key-metadata"

    /** Capabilities in `Capabilities` that a stored metadata record lacks.
      * Empty for a revoked record: revocation is the operator's off switch
      * and nothing here touches it. Malformed metadata → empty (leave it). */
    private[incident] def missingCapabilities(metaJson: String): Seq[String] =
        try {
            val o = com.google.gson.JsonParser.parseString(metaJson).getAsJsonObject
            val revoked = o.has("revoked") && !o.get("revoked").isJsonNull && o.get("revoked").getAsBoolean
            if (revoked) Nil
            else {
                val have =
                    if (o.has("capabilities") && o.get("capabilities").isJsonArray)
                        o.getAsJsonArray("capabilities").asScala.map(_.getAsString).toSet
                    else Set.empty[String]
                Capabilities.filterNot(have.contains)
            }
        } catch { case _: Exception => Nil }

    /** Issue the key if it does not exist. No-op when API keys are off (the
      * runner then calls anonymously, like every other client). Never
      * rotates or repairs an existing key — an operator who revoked it has
      * turned the runner off on purpose. The one thing it does to an existing
      * live key is widen its capability list when a release adds to
      * `Capabilities` (doctor Phase 3: `config:read` for run_doctor), audited as a
      * system grant, so an upgraded install's agent is not silently missing a
      * tool. */
    def ensure(): Unit = {
        val env = DatrisEnvironment.values
        if (env == null || !env.useApiKeys) return
        try {
            val keysPath = apiKeysSecretName
            val metaPath = metadataSecretName
            // Both key secrets are locked (SecretMapStore's one lock order) and
            // read before any write; a read that could not be completed skips
            // the whole step (StoreUnreadableException below), writing nothing.
            val outcome: Option[(String, Option[String])] = SecretMapStore.withLocks(keysPath, metaPath) {
                val keys = SecretMapStore.read(keysPath, "key")
                val meta = SecretMapStore.read(metaPath, "key")
                if (keys.data.contains(Label)) grantMissingCapabilities(meta).map(m => ("grant", Some(m)))
                else {
                    val value = randomHex(32)
                    val keyId = "k_" + randomHex(6)
                    val sdf = new java.text.SimpleDateFormat(DatrisEnvironment.current.dateFormat)
                    sdf.setTimeZone(java.util.TimeZone.getTimeZone(DatrisEnvironment.current.dateTimezone))
                    val now = sdf.format(new java.util.Date())

                    val metaJson = new JsonObject()
                    val caps = new JsonArray()
                    Capabilities.foreach(caps.add)
                    metaJson.add("capabilities", caps)
                    metaJson.addProperty("createdAt", now)
                    metaJson.addProperty("createdBy", "system:recovery-agent")
                    metaJson.addProperty("revoked", false)
                    metaJson.addProperty("keyId", keyId)

                    // Metadata first, then the key (as POST /keys): a failure in
                    // between never leaves a live key without its capabilities.
                    try {
                        SecretMapStore.write(meta, meta.data + (Label -> new Gson().toJson(metaJson)), "key")
                        SecretMapStore.write(keys, keys.data + (Label -> value), "key")
                    } finally APIKeyValidator.invalidateCache()
                    Some(("issue", Some(keyId)))
                }
            }
            outcome.foreach {
                case ("issue", keyId) =>
                    ai.datris.audit.AuditLog.system("key", "issue", "key", Label)
                    logger.info("Issued the recovery-agent API key (keyId=" + keyId.getOrElse("") + ")")
                case (_, granted) =>
                    val md = new JsonObject()
                    md.addProperty("granted", granted.getOrElse(""))
                    ai.datris.audit.AuditLog.system("key", "grant", "key", Label, md)
                    logger.info("Granted the recovery-agent API key new capabilities: " + granted.getOrElse(""))
            }
        } catch {
            case _: StoreUnreadableException =>
                // No retry loop: the runner refuses to act without its key
                // (value() below) and the next restart issues it.
                logger.error("Recovery agent: could not read the key store; the recovery-agent key was not issued and nothing was changed")
            case e: Exception =>
                logger.error("Could not ensure the recovery-agent key: " + e.getClass.getSimpleName + ": " + e.getMessage)
        }
    }

    /** Widen the stored capability list of the live key (caller holds both
      * key-secret locks and read `meta`). Answers the granted capabilities,
      * comma-separated, or None when nothing was written. */
    private def grantMissingCapabilities(meta: SecretMapStore.Read): Option[String] = {
        val json = meta.data.getOrElse(Label, "")
        val missing = if (json.isEmpty) Nil else missingCapabilities(json)
        if (missing.isEmpty) return None
        val o = com.google.gson.JsonParser.parseString(json).getAsJsonObject
        val caps = new JsonArray()
        val have = if (o.has("capabilities") && o.get("capabilities").isJsonArray) o.getAsJsonArray("capabilities").asScala.map(_.getAsString).toList else Nil
        (have ++ missing).foreach(caps.add)
        o.add("capabilities", caps)
        try SecretMapStore.write(meta, meta.data + (Label -> new Gson().toJson(o)), "key")
        finally APIKeyValidator.invalidateCache()
        Some(missing.mkString(","))
    }

    /** The key's secret value, for the runner's MCP calls. None when keys are
      * off (call anonymously) or the key is missing/revoked (runner refuses
      * to act and says why). */
    def value(): Option[String] = {
        val env = DatrisEnvironment.values
        if (env == null || !env.useApiKeys) return None
        SecretsUtil.getSecretMap(apiKeysSecretName).flatMap(m => Option(m.get(Label))).filter(_.nonEmpty)
    }

    def isRevoked: Boolean =
        SecretsUtil.getSecretMap(metadataSecretName).flatMap(m => Option(m.get(Label))).exists { json =>
            try {
                val o = com.google.gson.JsonParser.parseString(json).getAsJsonObject
                o.has("revoked") && !o.get("revoked").isJsonNull && o.get("revoked").getAsBoolean
            } catch { case _: Exception => false }
        }

    private def randomHex(bytes: Int): String = {
        val b = new Array[Byte](bytes)
        random.nextBytes(b)
        b.map(x => f"${x & 0xff}%02x").mkString
    }
}
