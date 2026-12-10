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
    override def tryGetSecretMap(secretName: String): scala.util.Try[Option[java.util.Map[String, String]]] =
        read(secretName, keyCheck = false)

    /** As [[tryGetSecretMap]], for the per-request API key check: a failed
      * read is logged through [[KeyCheckReadLog]] (no stack trace, the first
      * failure at once, then at most one line a minute with a count), so a
      * Vault outage does not log a stack trace for every request. */
    override def tryGetSecretMapForKeyCheck(secretName: String): scala.util.Try[Option[java.util.Map[String, String]]] =
        read(secretName, keyCheck = true)

    private def read(secretName: String, keyCheck: Boolean): scala.util.Try[Option[java.util.Map[String, String]]] = {
        if (!SecretNames.isSafePath(secretName)) return scala.util.Failure(new ai.datris.model.DatrisException(SecretNames.InvalidMessage))
        try {
            val response = vault.logical().read(s"secret/$secretName")
            // A missing RestResponse is unknown, not success: -1 fails closed.
            val status = VaultSecretsUtil.statusOf(response)
            val result = VaultSecretsUtil.readResult(status, response.getData)
            result match {
                case scala.util.Failure(e) =>
                    if (keyCheck) KeyCheckReadLog.failed(secretName, e)
                    else logger.error("Vault read failed for secret path: secret/" + secretName + ": " + e.getMessage)
                case scala.util.Success(_) => if (keyCheck) KeyCheckReadLog.succeeded(secretName)
            }
            result
        } catch {
            case e: Exception =>
                if (keyCheck) KeyCheckReadLog.failed(secretName, e)
                else logger.error("Vault read failed for secret path: secret/" + secretName, e)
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

/** Failed secret-store reads of the per-request API key check
  * (`oss/api-keys`, `oss/api-key-metadata`), logged without flooding. Per
  * path, at most one ERROR and one INFO per [[IntervalMs]]:
  *  - the first failure logs one ERROR naming the path and the cause (the
  *    root cause's class, or the status line for an HTTP answer), never a
  *    stack trace (that goes to DEBUG);
  *  - further failures within the interval of the last ERROR are counted,
  *    not logged; the first one after it logs one ERROR with the count;
  *  - the first success after an ERROR logs one INFO with the count still
  *    unlogged. The path is kept, marked recovered, until the interval has
  *    passed, so a Vault that fails every other read does not log a line per
  *    request: a failure inside the window is counted again, and no second
  *    INFO is logged until a new ERROR has been;
  *  - a success after the interval forgets the path (logging one INFO when
  *    failures were counted since the last line); a failure after it, with
  *    failures counted since the recovery, logs the count as still failing.
  * Every request still gets its 503 and its own rejection line; only these
  * lines are limited. At most [[MaxPaths]] paths are kept (the key check
  * reads two); a new path beyond that drops the one logged longest ago.
  *
  * Process-wide state, so the test fixtures snapshot and restore [[state]]
  * (an immutable map). Updates are serialised on this object; the log calls
  * are made outside the lock. */
object KeyCheckReadLog {

    private val logger: Logger = LoggerFactory.getLogger(classOf[VaultSecretsUtil])

    /** At most one ERROR (and one INFO) a path this often. */
    val IntervalMs: Long = 60000L

    /** Paths kept at most. */
    val MaxPaths: Int = 16

    /** One path: when it started failing, when its last ERROR was logged,
      * how many failures since then were not logged, and whether the
      * recovery INFO was logged since that ERROR. */
    final case class Entry(sinceMs: Long, loggedAtMs: Long, unlogged: Long, recovered: Boolean = false)

    /** The paths failing, or recovered within the interval of their last ERROR. */
    @volatile private[datris] var state: Map[String, Entry] = Map.empty

    def failed(path: String, e: Throwable): Unit = {
        val line = synchronized {
            val (next, l) = onFailure(state, path, causeOf(e), System.currentTimeMillis())
            state = next
            l
        }
        line.foreach(l => logger.error(l))
        logger.debug("key-check Vault read fault", e)
    }

    def succeeded(path: String): Unit =
        if (state.contains(path)) {
            val line = synchronized {
                val (next, l) = onSuccess(state, path, System.currentTimeMillis())
                state = next
                l
            }
            line.foreach(l => logger.info(l))
        }

    /** The cause named in the line: the status text of an HTTP answer (our
      * own text, `Vault read returned HTTP 403`), else the root cause's class
      * name; never a driver message (it may carry the address). */
    private[datris] def causeOf(e: Throwable): String =
        e match {
            case null => "unknown"
            case d: ai.datris.model.DatrisException if d.getCause == null => Option(d.getMessage).getOrElse(d.getClass.getName)
            case other =>
                try com.google.common.base.Throwables.getRootCause(other).getClass.getName
                catch { case _: Throwable => other.getClass.getName }
        }

    private def firstLine(path: String, cause: String): String =
        "Vault read failed for secret path: secret/" + path + " (" + cause + ") during an API key check; " +
            "API key checks answer 503 until it can be read. Further failures of this read are logged at most once a minute"

    /** `state` with `path` added, dropping the entry logged longest ago when
      * [[MaxPaths]] are already kept. */
    private def bounded(state: Map[String, Entry], path: String, e: Entry): Map[String, Entry] = {
        val room =
            if (state.contains(path) || state.size < MaxPaths) state
            else state - state.minBy(_._2.loggedAtMs)._1
        room.updated(path, e)
    }

    /** Pure: the next state and the ERROR to log, if any. */
    private[datris] def onFailure(state: Map[String, Entry], path: String, cause: String, nowMs: Long): (Map[String, Entry], Option[String]) =
        state.get(path) match {
            case Some(e) if nowMs - e.loggedAtMs < IntervalMs => (state.updated(path, e.copy(unlogged = e.unlogged + 1)), None)
            // Still failing, or recovered but failing again meanwhile: the count.
            case Some(e) if !e.recovered || e.unlogged > 0 =>
                (
                    state.updated(path, e.copy(loggedAtMs = nowMs, unlogged = 0L, recovered = false)),
                    Some(
                        "Vault read failed for secret path: secret/" + path + " (" + cause + ") during an API key check; failing for " +
                            ((nowMs - e.sinceMs) / 1000L) + " s, " + (e.unlogged + 1) + " failed reads since the last line"
                    )
                )
            // New, or recovered and quiet for the interval: a first failure again.
            case _ => (bounded(state, path, Entry(nowMs, nowMs, 0L)), Some(firstLine(path, cause)))
        }

    /** Pure: the next state and the INFO to log, if any. */
    private[datris] def onSuccess(state: Map[String, Entry], path: String, nowMs: Long): (Map[String, Entry], Option[String]) =
        state.get(path) match {
            case None => (state, None)
            case Some(e) =>
                val windowOver = nowMs - e.loggedAtMs >= IntervalMs
                // Once after an ERROR; and once more when the path is forgotten
                // with failures counted since the last line, so none goes unreported.
                val line =
                    if (!e.recovered || (windowOver && e.unlogged > 0))
                        Some(
                            "Vault read for secret path: secret/" + path + " succeeded again during an API key check after failing for " +
                                ((nowMs - e.sinceMs) / 1000L) + " s (" + e.unlogged + " failed reads since the last line)"
                        )
                    else None
                val next =
                    if (windowOver) state - path
                    else if (line.isDefined) state.updated(path, e.copy(unlogged = 0L, recovered = true))
                    else state
                (next, line)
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

    private val logger: Logger = LoggerFactory.getLogger(getClass)

    /** The timeouts every Vault call of this server uses, read from the
      * environment once ([[VaultTimeouts.fromEnvironment]]), so a bad value
      * is warned about once. */
    lazy val timeouts: VaultTimeouts = VaultTimeouts.fromEnvironment()

    def build(): SecretsManagerUtility = {
        val t = timeouts
        logger.info(
            "Vault client: connect timeout " + t.openSeconds + " s (" + VaultTimeouts.OpenEnv + "), read timeout " + t.readSeconds +
                " s (" + VaultTimeouts.ReadEnv + ")"
        )
        clientFor(vaultAddress, resolveToken(), t)
    }

    /** The driver configuration for `address`: KV v2, and the connect and
      * read timeouts applied to every call (read, list, write, delete). */
    private[datris] def config(address: String, token: String, t: VaultTimeouts): VaultConfig =
        new VaultConfig()
            .address(address)
            .token(token)
            .engineVersion(2)
            .openTimeout(Integer.valueOf(t.openSeconds))
            .readTimeout(Integer.valueOf(t.readSeconds))
            .build()

    private[datris] def clientFor(address: String, token: String, t: VaultTimeouts): VaultSecretsUtil =
        new VaultSecretsUtil(Vault.create(config(address, token, t)))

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

/** Connect and read timeouts, in seconds, for every call this server makes
  * to Vault. A Vault that accepts a connection and never answers fails the
  * call after the read timeout, as an unreachable Vault fails it. */
final case class VaultTimeouts(openSeconds: Int, readSeconds: Int)

object VaultTimeouts {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    /** The names the Vault driver itself reads (seconds), beside VAULT_ADDR. */
    val OpenEnv = "VAULT_OPEN_TIMEOUT"
    val ReadEnv = "VAULT_READ_TIMEOUT"

    val DefaultOpenSeconds = 5
    val DefaultReadSeconds = 30

    val Defaults: VaultTimeouts = VaultTimeouts(DefaultOpenSeconds, DefaultReadSeconds)

    /** Largest accepted value (one hour), so a value in milliseconds never
      * overflows an Int wherever it is used. */
    val MaxSeconds = 3600

    /** Pure: the timeouts from `lookup` (an environment), and one warning per
      * value that is set but not a whole number of seconds from 1 to
      * [[MaxSeconds]] (that value falls back to its default). Unset or blank: the default. */
    def parse(lookup: String => Option[String]): (VaultTimeouts, List[String]) = {
        def one(name: String, default: Int): (Int, Option[String]) =
            lookup(name).map(_.trim).filter(_.nonEmpty) match {
                case None => (default, None)
                case Some(raw) =>
                    scala.util.Try(raw.toInt).toOption.filter(v => v > 0 && v <= MaxSeconds) match {
                        case Some(v) => (v, None)
                        case None =>
                            (
                                default,
                                Some(
                                    name + "='" + raw.take(32) + "' is not a whole number of seconds from 1 to " + MaxSeconds + "; using the default of " +
                                        default + " s"
                                )
                            )
                    }
            }
        val (open, w1) = one(OpenEnv, DefaultOpenSeconds)
        val (read, w2) = one(ReadEnv, DefaultReadSeconds)
        (VaultTimeouts(open, read), w1.toList ++ w2.toList)
    }

    /** [[parse]] over the process environment; each warning logged once at WARN. */
    def fromEnvironment(): VaultTimeouts = {
        val (t, warnings) = parse(sys.env.get)
        warnings.foreach(w => logger.warn(w))
        t
    }
}
