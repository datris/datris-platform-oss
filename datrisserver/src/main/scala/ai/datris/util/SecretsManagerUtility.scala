package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

trait SecretsManagerUtility {
    def getSecretMap(secretName: String): Option[java.util.Map[String, String]]

    /** Like [[getSecretMap]] but keeps "absent" (Success(None)) apart from
      * "read failed" (Failure) — for security-sensitive callers that must
      * fail closed when the secret store errors. The default delegates to
      * getSecretMap and so cannot tell the two apart; backends override. */
    def tryGetSecretMap(secretName: String): scala.util.Try[Option[java.util.Map[String, String]]] =
        scala.util.Try(getSecretMap(secretName))

    /** [[tryGetSecretMap]] for the per-request API key check. A backend
      * whose failures log loudly (Vault) logs them here without a stack
      * trace and at most once a minute ([[KeyCheckReadLog]]); the answer is
      * the same. The default is [[tryGetSecretMap]]. */
    def tryGetSecretMapForKeyCheck(secretName: String): scala.util.Try[Option[java.util.Map[String, String]]] =
        tryGetSecretMap(secretName)

    /** Like [[tryGetSecretMap]], with the stored version (KV v2
      * `metadata.version`) beside the map, for a check-and-set write
      * ([[writeSecretCas]]). Absent → Success(None); a read that could not be
      * completed → Failure. The default has no versions: it answers version 0
      * (which [[writeSecretCas]]'s default ignores). */
    def tryGetSecretMapVersioned(secretName: String): scala.util.Try[Option[(java.util.Map[String, String], Long)]] =
        tryGetSecretMap(secretName).map(_.map(m => (m, 0L)))

    def listSecrets(path: String): List[String]
    def writeSecret(secretName: String, data: java.util.Map[String, Object]): Unit

    /** Write only if the stored version is still `version` (KV v2
      * check-and-set); a mismatch throws [[SecretWriteConflict]]. The default
      * (a backend without versions) is a plain [[writeSecret]]. */
    def writeSecretCas(secretName: String, data: java.util.Map[String, Object], version: Long): Unit =
        writeSecret(secretName, data)

    def deleteSecret(secretName: String): Unit
}

/** A secret store read that could not be completed (connection error,
  * timeout, 403, sealed/5xx) on a path about to be changed. Nothing was
  * written. `kind` names the store in the answer ("key" or "secret"); the
  * message never carries the store address or the underlying error. */
class StoreUnreadableException(val kind: String) extends Exception(StoreUnreadableException.message(kind)) {
    def this() = this("secret")
}

object StoreUnreadableException {
    def message(kind: String): String = "Could not read the " + kind + " store; nothing was changed"
}

/** A check-and-set write refused because the secret changed after it was
  * read (another writer, such as the vault CLI). Nothing was written by the
  * refused call; it is never retried automatically. */
class SecretWriteConflict(message: String) extends Exception(message) {
    def this() = this(SecretWriteConflict.KeyStoreMessage)
}

object SecretWriteConflict {
    val KeyStoreMessage = "The key store changed while this request was in progress; nothing was changed"
}

/** A write to the secret store that failed or was refused (any answer but
  * 200/204, other than a check-and-set conflict), or that the drop guard
  * refused before sending. The message names the store only; the detail is
  * in the server log. */
class StoreWriteException(val kind: String, message: String, cause: Throwable) extends Exception(message, cause) {
    def this(kind: String, cause: Throwable) = this(kind, "Could not write the " + kind + " store", cause)
}
