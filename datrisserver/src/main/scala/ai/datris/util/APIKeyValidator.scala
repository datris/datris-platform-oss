package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.{CapabilityScopes, TapRunTokens}
import ai.datris.model.{Capability, DatrisEnvironment, DatrisException, ResolvedKey, User, UserContext}
import com.google.common.cache.CacheBuilder
import com.google.gson.JsonParser

import java.util.concurrent.TimeUnit
import scala.collection.JavaConverters._
import scala.util.{Failure, Success, Try}

/** A presented key value that matches a known key whose metadata is flagged
  * revoked. Carries the label (never the value) so the audit log can name
  * which revoked key was used. */
class RevokedKeyException(val label: String) extends KeyCheckException(s"API key '$label' is revoked")

/** A failure of a request's own key check, as [[APIKeyValidator.validate]]
  * raises it: a missing, unknown or revoked key, a key-store or metadata
  * outage, or anything else the check failed on (the message then is the
  * interceptor's answer for it, never a secret path or a key label; the
  * original is the cause). `ApiErrors.classify` answers it by its type, so an
  * application error with the same text is never taken for one. */
class KeyCheckException(message: String, cause: Throwable = null) extends DatrisException(message) {
    if (cause != null) initCause(cause)
}

/** The key store (`oss/api-keys`) or its metadata could not be read: a
  * secret-store outage, answered 503 with its message. Raised by every read
  * of the store (a request's key check, wrapped by `validate` in a
  * [[KeyCheckException]]; a lookup of another key by label). */
class KeyStoreUnavailableException(message: String) extends DatrisException(message)

object APIKeyValidator {

    /** Companion secret to `oss/api-keys` (single-tenant). Holds per-key
      * metadata: capabilities, label timestamps, revoked flag. Values are
      * JSON strings; the secret as a whole is `{label -> jsonBlob}`. If
      * absent or a label has no entry, the key falls back to legacy full
      * access for backward compatibility. */
    private val apiKeyMetadataSecretName = "oss/api-key-metadata"

    /** Short-lived cache so capability resolution doesn't hit the secret
      * store on every request. 60s TTL strikes a balance between revocation
      * latency and read pressure; the cache is invalidated explicitly when
      * the Keys UI modifies a key. */
    private val resolvedKeyCache = CacheBuilder.newBuilder()
        .expireAfterWrite(60, TimeUnit.SECONDS)
        .maximumSize(1000)
        .build[String, ResolvedKey]()

    /** The request's own key check. Every failure is a [[KeyCheckException]]
      * whose message is the reason the interceptor would record for it
      * (TenantInterceptor.rejectionReason), so a controller answers exactly
      * what the interceptor answers: an absent key secret or unparseable
      * metadata is a rejected key (401), any throwable that is not the
      * check's own answer is [[KeyCheckFailedMessage]] (503), a
      * [[LinkageError]] from a half-built environment included (the
      * interceptor catches every throwable; fatal errors and interrupts are
      * not caught here). The original is the cause; those two kinds are
      * logged by [[logWrapped]] (the interceptor logs its own path, which
      * calls `resolveKey`, never this). */
    def validate(apiKey: String): Unit =
        try checkKey(apiKey)
        catch {
            case k: KeyCheckException => throw k
            case o: KeyStoreUnavailableException => throw new KeyCheckException(o.getMessage, o)
            case d: DatrisException => throw logWrapped(new KeyCheckException(RejectedKeyMessage, d))
            case scala.util.control.NonFatal(e) => throw logWrapped(new KeyCheckException(KeyCheckFailedMessage, e))
            case e: LinkageError => throw logWrapped(new KeyCheckException(KeyCheckFailedMessage, e))
        }

    private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

    /** One WARN line for a key check a controller made that failed for a
      * cause other than the key's own answer: the fixed reason and the
      * cause's class, never its message (it may name a secret path or a key
      * label) and never the key; the stack trace at DEBUG. */
    private[util] def logWrapped(k: KeyCheckException): KeyCheckException = {
        logger.warn(
            "Rejected presented x-api-key in a controller check: " + LogSafe.text(k.getMessage) + " [" + k.getCause.getClass.getName + "]"
        )
        logger.debug("x-api-key check fault", k.getCause)
        k
    }

    private def checkKey(apiKey: String): Unit = {
        if (DatrisEnvironment.values.useApiKeys) {
            // Session-cookie auth bypass: if SessionAuthenticator already
            // established UserContext on this request, the caller is an
            // authenticated browser user — no x-api-key required. API keys
            // remain mandatory for programmatic clients (CLI, MCP, external
            // agents) that don't carry a session cookie.
            if (UserContext.get().isDefined) return

            // A running tap calling back into the platform presents the
            // per-run token TapScriptRunner minted for it (see TapRunTokens).
            if (TapRunTokens.lookup(apiKey).isDefined) return

            if (apiKey == null)
                throw new KeyCheckException(MissingKeyMessage)

            validateAgainst(apiKey, readKeysMap(keyCheck = true), readMetadataMap(keyCheck = true))
        }
    }

    /** Pure core of [[validate]] for a presented key value: the value must be
      * a known key AND its metadata (if any) must not be revoked. Revocation
      * only flags metadata — the value stays in `oss/api-keys` for listing and
      * audit — so checking membership alone would let a revoked key through.
      * Keys with no metadata entry are legacy full-access and stay valid.
      * `metadata` is by-name: it is only read once the value is known. */
    private[util] def validateAgainst(apiKey: String, keys: Map[String, String], metadata: => Map[String, String]): Unit = {
        val label = labelForValue(keys, apiKey)
            .getOrElse(throw new KeyCheckException(InvalidKeyMessage))
        metadata.get(label).foreach { json =>
            if (parseMetadata(label, json).revoked) throw new RevokedKeyException(label)
        }
    }

    private def labelForValue(keys: Map[String, String], apiKey: String): Option[String] =
        keys.find { case (_, v) => v == apiKey }.map(_._1)

    /** Error message when `oss/api-key-metadata` cannot be read. The
      * interceptor maps a rejection with this reason to 503. */
    val MetadataUnavailableMessage: String = "API key metadata unavailable"

    /** Error message when the key store (`oss/api-keys`) itself cannot be
      * read — a secret-store outage, not a bad key. Also mapped to 503. */
    val KeyStoreUnavailableMessage: String = "API key store unavailable"

    /** Rejection reason recorded when the key check failed for a fault in
      * the server rather than an answer about the key (any throwable that is
      * not a DatrisException, e.g. the half-built environment of a starting
      * server). Mapped to 503, never 401. */
    val KeyCheckFailedMessage: String = "API key could not be checked"

    /** True when the rejection reason is a secret-store outage or a server
      * fault in the key check rather than a bad key, i.e. the caller should
      * see 503 instead of 401. */
    def isStoreOutage(reason: String): Boolean =
        reason == MetadataUnavailableMessage || reason == KeyStoreUnavailableMessage || reason == KeyCheckFailedMessage

    /** Thrown when a key is required and none was presented. */
    val MissingKeyMessage: String = "x-api-key does not exist or is invalid"

    /** Thrown when the presented value matches no known key. Never echoes the value. */
    val InvalidKeyMessage: String = "Invalid x-api-key"

    /** The reason recorded for a key the check rejected for a cause other
      * than missing, unknown, revoked or an outage (an absent key secret,
      * unparseable metadata): the text of the interceptor's 401 body. */
    val RejectedKeyMessage: String = "API key is revoked or invalid"

    /** True when `e` is a failure of the key check ([[KeyCheckException]]:
      * missing, unknown, revoked, store outage, could not be checked) or a
      * key-store outage ([[KeyStoreUnavailableException]]): answered by
      * `ApiErrors.classify` with 401/503, never a 500. By type only: an
      * application error with the same message is not one. */
    def isKeyRejection(e: Throwable): Boolean = e match {
        case _: KeyCheckException | _: KeyStoreUnavailableException => true
        case _ => false
    }

    /** True when `e` is a key-store outage, or a key check that failed for
      * one or for a fault in the server: answered 503, never 401. */
    def isKeyStoreOutage(e: Throwable): Boolean = e match {
        case _: KeyStoreUnavailableException => true
        case k: KeyCheckException => isStoreOutage(k.getMessage)
        case _ => false
    }

    /** `oss/api-keys` read that fails closed: absent → "not found" (no key
      * can be valid), read failure → store outage. `keyCheck`: the
      * per-request key check ([[checkKey]], [[resolveKey]]), whose failed
      * reads are logged without a stack trace and rate-limited
      * ([[KeyCheckReadLog]]); every other reader ([[keyDirectory]]: tap runs,
      * scope scans, owner lookups) keeps the full error. */
    private def readKeysMap(keyCheck: Boolean): Map[String, String] =
        // SecretMapStore.backend: the server's secret store (SecretsUtil),
        // or a spec's stand-in.
        read(DatrisEnvironment.values.apiKeysSecretName, keyCheck) match {
            case Success(Some(m)) => m.asScala.toMap
            case Success(None) =>
                throw new DatrisException(
                    "The Secrets Manager entry for value: " + DatrisEnvironment.values.apiKeysSecretName + " was not found"
                )
            case Failure(_) => throw new KeyStoreUnavailableException(KeyStoreUnavailableMessage)
        }

    private def readMetadataMap(keyCheck: Boolean): Map[String, String] =
        metadataFrom(read(apiKeyMetadataSecretName, keyCheck))

    private def read(path: String, keyCheck: Boolean): Try[Option[java.util.Map[String, String]]] =
        if (keyCheck) SecretMapStore.backend.tryGetSecretMapForKeyCheck(path) else SecretMapStore.backend.tryGetSecretMap(path)

    /** An ABSENT metadata secret (fresh install, legacy keys only) means no
      * key has metadata → legacy full access, as before. A read FAILURE must
      * fail closed: treating it as absent would turn every revoked or scoped
      * key into a full-access legacy key. */
    private[util] def metadataFrom(result: Try[Option[java.util.Map[String, String]]]): Map[String, String] =
        result match {
            case Success(Some(m)) => m.asScala.toMap
            case Success(None) => Map.empty[String, String]
            case Failure(_) => throw new KeyStoreUnavailableException(MetadataUnavailableMessage)
        }

    /** Resolves an x-api-key into a `ResolvedKey` carrying its label,
      * tenant routing, and capability bundle. Looks up the api-key-metadata
      * secret; if a key has no metadata entry, it gets full-access legacy
      * capabilities so existing deployments keep working unchanged.
      *
      * When `useApiKeys=false` (the OSS default), the key value is irrelevant
      * — every request is anonymous full-access. The caller can pass null/
      * empty in that mode and still get a valid ResolvedKey back, so the
      * capability framework can run uniformly without special-casing the
      * anonymous path at the interceptor level.
      *
      * Throws DatrisException only when a key IS required (useApiKeys=true)
      * and the value is missing or unknown. */
    def resolveKey(apiKey: String): ResolvedKey = {
        // Per-run tap token → read-only `tap:<name>` identity. Checked before
        // the cache: tokens are minted and revoked per run, so a 60s cache
        // entry could outlive the run.
        TapRunTokens.resolve(apiKey).foreach(rk => return rk)

        val cacheKey = if (apiKey == null) "" else apiKey
        val cached = resolvedKeyCache.getIfPresent(cacheKey)
        if (cached != null) return cached

        val resolved = doResolve(apiKey)
        resolvedKeyCache.put(cacheKey, resolved)
        resolved
    }

    private def doResolve(apiKey: String): ResolvedKey = {
        if (!DatrisEnvironment.values.useApiKeys) {
            // Auth disabled — anonymous full-access. Same shape as legacy.
            // We return this regardless of whether a key was presented; the
            // value is ignored when keys aren't being checked.
            return ResolvedKey(None, "anonymous", Seq(Capability.FullAccess), isLegacyFullAccess = true)
        }

        if (apiKey == null || apiKey.isEmpty)
            throw new KeyCheckException(MissingKeyMessage)

        // API keys enabled: find the label by value.
        resolveAgainst(apiKey, readKeysMap(keyCheck = true), readMetadataMap(keyCheck = true))
    }

    /** Pure core of the single-tenant, keys-enabled branch of [[resolveKey]]:
      * unknown value → "Invalid x-api-key"; revoked metadata → "is revoked";
      * no metadata → legacy full access. A metadata key's capabilities are
      * split by [[CapabilityScopes.partition]]: inert ones go to
      * `ResolvedKey.inertCapabilities`. */
    private[util] def resolveAgainst(apiKey: String, keys: Map[String, String], metadata: => Map[String, String]): ResolvedKey = {
        val label = labelForValue(keys, apiKey)
            .getOrElse(throw new KeyCheckException(InvalidKeyMessage))

        // Look up per-key metadata. Absence = legacy full-access.
        metadata.get(label) match {
            case Some(json) =>
                val m = parseMetadata(label, json)
                if (m.revoked) throw new RevokedKeyException(label)
                // A capability whose scope the platform does not apply on it
                // grants nothing (CapabilityScopes; DATRIS_KEY_INERT_SCOPES=allow
                // restores it at call time, so the opt-out is not cached here).
                val (applied, inert) = CapabilityScopes.partition(m.capabilities)
                ResolvedKey(None, label, applied, isLegacyFullAccess = false, keyId = m.keyId, inertCapabilities = inert, owner = m.owner, team = m.team)
            case None =>
                ResolvedKey(None, label, Seq(Capability.FullAccess), isLegacyFullAccess = true)
        }
    }

    /** What key resolution reads from one metadata blob. `owner` and `team`
      * are labels for records only (never an access decision). */
    private case class KeyMetadata(revoked: Boolean, capabilities: Seq[Capability], keyId: Option[String], owner: Option[String], team: Option[String])

    /** A key's owner or team as stored and compared: leading and trailing
      * code points that are whitespace or a space character
      * (`Character.isWhitespace || Character.isSpaceChar`: U+3000, U+2003,
      * no-break spaces as well as ASCII) removed. `String.trim` alone keeps
      * the Unicode spaces, so a value made of them would look unset. */
    private[datris] def stripKeyText(s: String): String = {
        if (s == null) return null
        def edge(cp: Int): Boolean = Character.isWhitespace(cp) || Character.isSpaceChar(cp)
        var start = 0
        while (start < s.length && edge(s.codePointAt(start))) start += Character.charCount(s.codePointAt(start))
        var end = s.length
        while (end > start && edge(s.codePointBefore(end))) end -= Character.charCount(s.codePointBefore(end))
        s.substring(start, end)
    }

    /** [[stripKeyText]] of the NFC form: what an owner or team is stored as,
      * so composed and decomposed spellings of one name are one value. */
    private[datris] def cleanKeyText(s: String): String =
        if (s == null) null else stripKeyText(java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFC))

    /** The blob's optional `owner` / `team`: a non-blank string, stripped ([[stripKeyText]]);
      * anything else (absent, null, not a string) is None and never fails
      * the key check. */
    private def optionalText(obj: com.google.gson.JsonObject, field: String): Option[String] =
        Option(obj.get(field))
            .filter(e => e.isJsonPrimitive && e.getAsJsonPrimitive.isString)
            .map(e => stripKeyText(e.getAsString))
            .filter(_.nonEmpty)

    private def parseMetadata(label: String, json: String): KeyMetadata = {
        try {
            val obj = JsonParser.parseString(json).getAsJsonObject
            val revoked =
                if (obj.has("revoked") && !obj.get("revoked").isJsonNull) obj.get("revoked").getAsBoolean
                else false
            val keyId =
                if (obj.has("keyId") && !obj.get("keyId").isJsonNull) Option(obj.get("keyId").getAsString).filter(_.nonEmpty)
                else None
            val caps: Seq[Capability] =
                if (obj.has("capabilities") && obj.get("capabilities").isJsonArray) {
                    val arr = obj.getAsJsonArray("capabilities")
                    val builder = Seq.newBuilder[Capability]
                    val iter = arr.iterator()
                    while (iter.hasNext) {
                        builder += Capability.parse(iter.next().getAsString)
                    }
                    builder.result()
                } else Seq.empty
            KeyMetadata(revoked, caps, keyId, optionalText(obj, "owner"), optionalText(obj, "team"))
        } catch {
            case e: DatrisException => throw e
            case e: Exception =>
                throw new DatrisException(s"Failed to parse metadata for API key '$label': ${e.getMessage}")
        }
    }

    /** Test seam for [[resolveByLabel]]: when set, answers in place of the
      * secret store (None = unknown or revoked; a throw = store unavailable). */
    @volatile private[datris] var resolveByLabelOverride: String => Option[ResolvedKey] = null

    /** The key currently issued under `label`, as [[resolveKey]] would
      * resolve its value: None when no key has that label or it is revoked;
      * a key with no metadata is legacy full access. Throws when the key
      * store or its metadata cannot be read (never answers None for an
      * outage). Not cached: callers use it for one decision, not per request. */
    def resolveByLabel(label: String): Option[ResolvedKey] = labelResolver()(label)

    /** [[resolveByLabel]] for several labels from one read of the key store
      * and one of its metadata, each made on first need and kept for the
      * function's life (a failed read is kept too: every later call throws
      * it, never answering None for an outage). For one scan, not to be
      * held across requests. */
    def labelResolver(): String => Option[ResolvedKey] = {
        val o = resolveByLabelOverride
        if (o != null) return o
        val d = keyDirectory()
        label => d.byLabel(label)
    }

    /** The issued keys for one scan: [[byLabel]] is [[resolveByLabel]];
      * [[all]] is every key that resolves (not revoked), sorted by label. */
    trait KeyDirectory {
        def byLabel(label: String): Option[ResolvedKey]
        def all(): List[ResolvedKey]
    }

    /** [[KeyDirectory]] over one read of the key store and one of its
      * metadata (each on first need, a failed read kept, as
      * [[labelResolver]]). With [[resolveByLabelOverride]] set, `byLabel` is
      * the override and `all` throws (the keys cannot be listed). */
    def keyDirectory(): KeyDirectory = {
        val o = resolveByLabelOverride
        if (o != null)
            return new KeyDirectory {
                def byLabel(label: String): Option[ResolvedKey] = o(label)
                def all(): List[ResolvedKey] = throw new IllegalStateException("the keys cannot be listed")
            }
        directoryOver(() => readKeysMap(keyCheck = false), () => readMetadataMap(keyCheck = false))
    }

    /** Pure core of [[keyDirectory]]: `readKeys` and `readMetadata` are each
      * called at most once, on first need; a failure is kept, so every later
      * call throws it again and a store failure is never answered as an
      * unknown key. */
    private[util] def directoryOver(readKeys: () => Map[String, String], readMetadata: () => Map[String, String]): KeyDirectory = {
        lazy val keys: Try[Map[String, String]] = Try(readKeys())
        lazy val metadata: Try[Map[String, String]] = Try(readMetadata())
        new KeyDirectory {
            def byLabel(label: String): Option[ResolvedKey] =
                if (label == null || label.isEmpty) None
                else resolveLabelAgainst(label, keys.get, metadata.get)
            def all(): List[ResolvedKey] = {
                val k = keys.get
                k.keys.toList.sorted.flatMap(l => resolveLabelAgainst(l, k, metadata.get))
            }
        }
    }

    /** Pure core of [[resolveByLabel]]: the same answer [[resolveAgainst]]
      * gives for the value stored under `label`. */
    private[util] def resolveLabelAgainst(label: String, keys: Map[String, String], metadata: => Map[String, String]): Option[ResolvedKey] =
        if (!keys.contains(label)) None
        else
            metadata.get(label) match {
                case Some(json) =>
                    val m = parseMetadata(label, json)
                    if (m.revoked) None
                    else {
                        val (applied, inert) = CapabilityScopes.partition(m.capabilities)
                        Some(
                            ResolvedKey(
                                None,
                                label,
                                applied,
                                isLegacyFullAccess = false,
                                keyId = m.keyId,
                                inertCapabilities = inert,
                                owner = m.owner,
                                team = m.team
                            )
                        )
                    }
                case None => Some(ResolvedKey(None, label, Seq(Capability.FullAccess), isLegacyFullAccess = true))
            }

    /** Clear the resolution cache. Call after a key's metadata changes or
      * it is revoked so the next request picks up the new state immediately
      * rather than waiting for the TTL. */
    def invalidateCache(): Unit = resolvedKeyCache.invalidateAll()

    /** Build a ResolvedKey from an authenticated session user. Used by
      * TenantInterceptor when a request has a valid session cookie but no
      * x-api-key — so the capability framework sees a first-class identity
      * for browser flows too, not just programmatic clients.
      *
      * Capability bundles are derived from the user's role. This is the
      * Phase 2 "Option 3" mapping — admin gets full access, editor gets
      * write capabilities on data resources, viewer gets read-only. */
    def resolveFromSession(user: User): ResolvedKey = {
        // A restricted (non-admin) user gets the role bundle narrowed to its
        // catalog grants; everyone else keeps the role bundle unchanged.
        if (user.isRestricted)
            return ResolvedKey(
                tenantEnvironment = None,
                label = "session:" + user.username,
                capabilities = ai.datris.auth.CatalogGrants.capabilitiesFor(user.role, user.catalogGrants),
                isLegacyFullAccess = false,
                restrictedSession = true
            )
        val capabilities = roleToCapabilities(user.role)
        ResolvedKey(
            tenantEnvironment = None,
            label = "session:" + user.username,
            capabilities = capabilities,
            isLegacyFullAccess = user.role == User.RoleAdmin
        )
    }

    /** Maps a user role to the capability bundle the role grants. Kept
      * conservative — admins are functionally legacy `*:*`, editors can
      * create and modify but not edit secrets or platform config, viewers
      * can read everything but write nothing.
      *
      * Neither the editor nor the viewer bundle carries `protect:*`: reveal
      * returns the original value of an `encrypt` field (PHI/PII) and admin
      * rotates its key, so both are granted explicitly on a key or held by
      * admins through FullAccess. Do not add them here. */
    private[datris] def roleToCapabilities(role: String): Seq[Capability] = role match {
        case User.RoleAdmin =>
            Seq(Capability.FullAccess)
        case User.RoleEditor =>
            Seq(
                "pipeline:read",
                "pipeline:create",
                "pipeline:update",
                "pipeline:delete",
                "pipeline:run",
                "tap:read",
                "tap:create",
                "tap:update",
                "tap:delete",
                "tap:run",
                "document:upload",
                "search:vector",
                "query:postgres",
                "query:mongodb",
                "query:objectstore",
                "query:snowflake",
                "query:databricks",
                "query:sqlserver",
                "query:natural",
                "job:read",
                "job:kill",
                "metadata:read",
                "config:read",
                "mcp:tool"
            ).map(Capability.parse)
        case User.RoleViewer =>
            Seq(
                "pipeline:read",
                "tap:read",
                "search:vector",
                "query:postgres",
                "query:mongodb",
                "query:objectstore",
                "query:snowflake",
                "query:databricks",
                "query:sqlserver",
                "query:natural",
                "job:read",
                "metadata:read",
                "config:read"
            ).map(Capability.parse)
        case _ =>
            Seq.empty
    }
}
