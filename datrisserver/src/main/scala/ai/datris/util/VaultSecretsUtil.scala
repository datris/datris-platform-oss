package ai.datris.util

import io.github.jopenlibs.vault.{Vault, VaultConfig}
import io.github.jopenlibs.vault.api.WriteOptions
import io.github.jopenlibs.vault.response.LogicalResponse
import org.slf4j.{Logger, LoggerFactory}

class VaultSecretsUtil(val vault: Vault) extends SecretsManagerUtility {

    private val logger: Logger = LoggerFactory.getLogger(getClass)

    // Every method checks the path with SecretNames.requireSafePath before
    // touching Vault: the driver puts the path into a URI unencoded, so a `?`
    // or `#` would address a different secret than the name says. The check
    // runs outside the try blocks so it throws (or fails) rather than reading
    // as "absent".

    override def getSecretMap(secretName: String): Option[java.util.Map[String, String]] = {
        SecretNames.requireSafePath(secretName)
        try {
            val response = vault.logical().read(s"secret/$secretName")
            val data = response.getData
            if (data == null || data.isEmpty) None
            else Some(data)
        } catch {
            case e: Exception =>
                logger.error("Vault read failed for secret path: secret/" + secretName, e)
                None
        }
    }

    /** Absent path (Vault 404, or no data) → Success(None); any other read
      * error → Failure, so callers can fail closed.
      *
      * The vault-java-driver does NOT throw for 4xx statuses (other than
      * 412): a 403 from an expired server token comes back as a response
      * with empty data, indistinguishable from an absent secret unless the
      * HTTP status is inspected. So the decision is made on the status, not
      * on exceptions. */
    override def tryGetSecretMap(secretName: String): scala.util.Try[Option[java.util.Map[String, String]]] = {
        if (!SecretNames.isSafePath(secretName)) return scala.util.Failure(new ai.datris.model.DatrisException(SecretNames.InvalidMessage))
        try {
            val response = vault.logical().read(s"secret/$secretName")
            // A missing RestResponse is unknown, not success: -1 fails closed.
            val status = VaultSecretsUtil.statusOf(response)
            val result = VaultSecretsUtil.readResult(status, response.getData)
            result.failed.foreach(e => logger.error("Vault read failed for secret path: secret/" + secretName + ": " + e.getMessage))
            result
        } catch {
            case e: Exception =>
                logger.error("Vault read failed for secret path: secret/" + secretName, e)
                scala.util.Failure(e)
        }
    }

    def getSecretField(secretName: String, field: String): Option[String] = {
        SecretNames.requireSafePath(secretName)
        getSecretMap(secretName).flatMap(map => Option(map.get(field)))
    }

    override def listSecrets(path: String): List[String] = {
        SecretNames.requireSafePath(path)
        try {
            val response = vault.logical().list(s"secret/$path")
            val keys = response.getListData
            if (keys == null || keys.isEmpty) List.empty
            else {
                import scala.collection.JavaConverters._
                keys.asScala.toList.sorted
            }
        } catch {
            case e: Exception =>
                logger.error("Vault list failed for path: secret/" + path, e)
                List.empty
        }
    }

    /** Decision on the HTTP status, never on exceptions alone: the driver
      * throws for 5xx and 412 but answers 400/403/404 as an ordinary
      * response, which used to read as a successful write. Anything but
      * 200/204 now throws. */
    override def writeSecret(secretName: String, data: java.util.Map[String, Object]): Unit = {
        SecretNames.requireSafePath(secretName)
        val response = vault.logical().write(s"secret/$secretName", data)
        VaultSecretsUtil.writeResult(VaultSecretsUtil.statusOf(response)).get
    }

    /** As [[tryGetSecretMap]], with the KV v2 version from the read's data
      * metadata. A 200 carrying data but no version fails closed: a
      * check-and-set write needs it. */
    override def tryGetSecretMapVersioned(secretName: String): scala.util.Try[Option[(java.util.Map[String, String], Long)]] = {
        if (!SecretNames.isSafePath(secretName)) return scala.util.Failure(new ai.datris.model.DatrisException(SecretNames.InvalidMessage))
        try {
            val response = vault.logical().read(s"secret/$secretName")
            val status = VaultSecretsUtil.statusOf(response)
            val result = VaultSecretsUtil.readResult(status, response.getData).flatMap {
                case None => scala.util.Success(None)
                case Some(m) =>
                    val version = Option(response.getDataMetadata).flatMap(md => Option(md.getVersion)).map(_.longValue)
                    version match {
                        case Some(v) => scala.util.Success(Some((m, v)))
                        case None => scala.util.Failure(new ai.datris.model.DatrisException("Vault read returned no version"))
                    }
            }
            result.failed.foreach(e => logger.error("Vault read failed for secret path: secret/" + secretName + ": " + e.getMessage))
            result
        } catch {
            case e: Exception =>
                logger.error("Vault read failed for secret path: secret/" + secretName, e)
                scala.util.Failure(e)
        }
    }

    /** KV v2 check-and-set write: stored only when the secret's current
      * version is `version`. A mismatch (KV v2 answers 400 "check-and-set
      * parameter did not match the current version") throws
      * [[SecretWriteConflict]]; any other answer but 200/204 throws. */
    override def writeSecretCas(secretName: String, data: java.util.Map[String, Object], version: Long): Unit = {
        SecretNames.requireSafePath(secretName)
        val response = vault.logical().write(s"secret/$secretName", data, null, new WriteOptions().checkAndSet(java.lang.Long.valueOf(version)))
        val status = VaultSecretsUtil.statusOf(response)
        VaultSecretsUtil.writeResult(status) match {
            case scala.util.Success(_) => ()
            case scala.util.Failure(e) =>
                if (VaultSecretsUtil.isCasMismatch(status, VaultSecretsUtil.bodyOf(response))) throw new SecretWriteConflict()
                throw e
        }
    }

    /** Decided on the status like [[writeSecret]]: a 403 or 5xx is a failure,
      * never a false success. A 404 (nothing there to delete) is success: the
      * secret is absent, as a delete of a missing secret always answered. */
    override def deleteSecret(secretName: String): Unit = {
        SecretNames.requireSafePath(secretName)
        val response = vault.logical().delete(s"secret/$secretName")
        VaultSecretsUtil.deleteResult(VaultSecretsUtil.statusOf(response)).get
    }
}

object VaultSecretsUtil {

    /** Pure classification of a Vault KV read: 200 with data → Some, 200
      * without data or 404 → None (absent), anything else → Failure. */
    def readResult(status: Int, data: java.util.Map[String, String]): scala.util.Try[Option[java.util.Map[String, String]]] =
        status match {
            case 200 => scala.util.Success(if (data == null || data.isEmpty) None else Some(data))
            case 404 => scala.util.Success(None)
            case other => scala.util.Failure(new ai.datris.model.DatrisException(s"Vault read returned HTTP $other"))
        }

    /** Pure classification of a Vault KV write: 200 and 204 succeed,
      * anything else (400, 403, 404, 412, 5xx, unknown) is a failure. */
    def writeResult(status: Int): scala.util.Try[Unit] =
        status match {
            case 200 | 204 => scala.util.Success(())
            case other => scala.util.Failure(new ai.datris.model.DatrisException(s"Vault write returned HTTP $other"))
        }

    /** Pure classification of a Vault KV delete: 200, 204 and 404 (already
      * absent) succeed; anything else is a failure. */
    def deleteResult(status: Int): scala.util.Try[Unit] =
        if (status == 404) scala.util.Success(()) else writeResult(status)

    /** A KV v2 check-and-set refusal: a 400 whose body names check-and-set. */
    private[util] def isCasMismatch(status: Int, body: String): Boolean =
        status == 400 && body != null && body.toLowerCase.contains("check-and-set")

    /** The HTTP status of a driver response; -1 (fails closed) when unknown. */
    private[util] def statusOf(response: LogicalResponse): Int =
        Option(response).flatMap(r => Option(r.getRestResponse)).map(_.getStatus).getOrElse(-1)

    private[util] def bodyOf(response: LogicalResponse): String =
        Option(response).flatMap(r => Option(r.getRestResponse)).flatMap(r => Option(r.getBody))
            .map(b => new String(b, java.nio.charset.StandardCharsets.UTF_8)).getOrElse("")
}

object VaultSecretsUtilBuilder {

    /** Vault base URL the server talks to (also used by the doctor's raw
      * `lookup-self` probe, which the KV-v2 client can't express). */
    def vaultAddress: String = sys.env.getOrElse("VAULT_ADDR", "http://127.0.0.1:8200")

    def build(): SecretsManagerUtility = {
        val address = vaultAddress
        val token = resolveToken()

        val config = new VaultConfig()
            .address(address)
            .token(token)
            .engineVersion(2)
            .build()

        new VaultSecretsUtil(Vault.create(config))
    }

    /** Resolve the Vault token. Prefer VAULT_TOKEN_FILE (a path to a file
      * holding the token) so the bootstrap can hand the server a RANDOM,
      * per-install token instead of the old well-known `root-token` — the
      * file never appears in `docker inspect`/process env the way a value does.
      * Falls back to the VAULT_TOKEN env var for setups that still pass it
      * directly (local dev, existing deployments). */
    private[util] def resolveToken(): String = {
        val fromFile = sys.env.get("VAULT_TOKEN_FILE")
            .map(_.trim)
            .filter(_.nonEmpty)
            .flatMap { path =>
                try {
                    val t = new String(
                        java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path)),
                        java.nio.charset.StandardCharsets.UTF_8
                    ).trim
                    if (t.nonEmpty) Some(t) else None
                } catch {
                    case _: Exception => None
                }
            }
        fromFile.orElse(sys.env.get("VAULT_TOKEN")).getOrElse {
            val hint = sys.env
                .get("VAULT_TOKEN_FILE")
                .map(p =>
                    " VAULT_TOKEN_FILE=" + p + " is set but the file was missing, empty, or unreadable" +
                        " (the server runs as a non-root user — ensure the token file is world-readable)."
                )
                .getOrElse("")
            throw new IllegalStateException(
                "No Vault token available: neither VAULT_TOKEN_FILE nor VAULT_TOKEN provided one." + hint
            )
        }
    }
}
