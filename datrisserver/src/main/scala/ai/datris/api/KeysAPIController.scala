package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.common.base.Throwables
import com.google.gson.{Gson, JsonArray, JsonObject, JsonParser}
import ai.datris.auth.CapabilityScopes
import ai.datris.config.RequiresRole
import ai.datris.model.{Capability, DatrisEnvironment, DatrisException, UserContext}
import ai.datris.util.{APIKeyValidator, SecretMapStore, SecretWriteConflict, StoreUnreadableException, StoreWriteException, UserStore}
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.{Logger, LoggerFactory}
import org.springframework.http.{HttpStatus, MediaType, ResponseEntity}
import org.springframework.web.bind.annotation._

import java.security.SecureRandom
import scala.collection.JavaConverters._

/** Admin-only endpoints for managing API keys: list, issue, edit owner and
  * team, revoke, rotate.
  * Keys are the unit of identity for programmatic callers (UI, CLI, MCP
  * agents). Each key carries:
  *
  *  - a label — operator-chosen name (`ui`, `claude-desktop`, `support-rag`)
  *  - a value — the random secret the caller sends as `x-api-key`
  *  - a capability list — what operations the key can perform
  *  - optionally an owner (the person the key works for) and a team; labels
  *    for records only (the access ledger's `keyOwner` / `keyTeam`), never
  *    read by any access decision
  *
  * Storage is split across two Vault secrets:
  *  - `{env}/api-keys` — `{label: value}` map, the authoritative source for
  *    `APIKeyValidator.resolveKey()`. Values stay here; this endpoint never
  *    returns them in list responses (only on issue/rotate, one-shot).
  *  - `{env}/api-key-metadata` — `{label: jsonBlob}` map carrying the
  *    capability list, audit fields (createdAt/By, revokedAt/By), and the
  *    revoked flag. A label without an entry here gets legacy full access
  *    (`*:*`) — that's the backward-compat backstop for keys seeded before
  *    this management surface existed.
  *
  * Gated by `@RequiresRole(Array("admin"))` so only logged-in admins reach
  * these endpoints. Programmatic callers do not manage their own keys. */
@RestController
@RequestMapping(Array("/api/v1/keys"))
@RequiresRole(Array("admin"))
class KeysAPIController {
    private val logger: Logger = LoggerFactory.getLogger(classOf[KeysAPIController])

    // `def`, not `val` — DatrisEnvironment.current isn't initialized yet when
    // Spring constructs this bean; eager evaluation here NPEs at startup.
    private def apiKeysSecretName: String = DatrisEnvironment.current.environment + "/api-keys"
    private def metadataSecretName: String = DatrisEnvironment.current.environment + "/api-key-metadata"

    private val secureRandom = new SecureRandom()

    // ------------------------------------------------------------------
    // GET /api/v1/keys — list all keys (without values)
    // ------------------------------------------------------------------

    @GetMapping(produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def listKeys(): ResponseEntity[String] = {
        try {
            logger.info("API endpoint GET /keys called")

            // Display only (no write follows), so no lock; a read that could
            // not be completed answers 503, never an empty list.
            val apiKeys = SecretMapStore.readPlain(apiKeysSecretName, KeyStore).getOrElse(Map.empty[String, String])
            val metadata = SecretMapStore.readPlain(metadataSecretName, KeyStore).getOrElse(Map.empty[String, String])

            val rows = new JsonArray()
            apiKeys.keys.toSeq.sorted.foreach { label =>
                rows.add(KeysAPIController.buildListRow(label, metadata.get(label)))
            }

            val response = new JsonObject()
            response.add("keys", rows)
            new ResponseEntity[String](new Gson().toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception => failure("listing keys", e)
        }
    }

    // ------------------------------------------------------------------
    // POST /api/v1/keys — issue a new key
    // Body: {label: string, capabilities: string[], owner?: string, team?: string}
    // Returns: {label, value, capabilities, createdAt, createdBy, owner?, team?}
    //          value is shown ONCE and disappears.
    // ------------------------------------------------------------------

    @PostMapping(consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def issueKey(@RequestBody body: String): ResponseEntity[String] = {
        try {
            val req = JsonParser.parseString(body).getAsJsonObject
            val label = readString(req, "label")
            val capStrings = readStringArray(req, "capabilities")

            KeysAPIController.labelProblem(label).foreach(m => return badRequest(m))

            // Parse + validate capabilities up front; reject before any write.
            // Beyond parsing, every scope must be one the platform applies on
            // that capability (CapabilityScopes): a key never looks limited
            // without being limited.
            KeysAPIController.capabilitiesProblem(capStrings).foreach(m => return badRequest(m))
            val capabilities: Seq[Capability] =
                try Capability.parseList(capStrings)
                catch { case e: DatrisException => return badRequest(e.getMessage) }

            // Optional owner and team: labels for records, validated before
            // any store read or write. Blank is the same as absent.
            val ownerField = KeysAPIController.textField(req, "owner") match {
                case Left(m) => return badRequest(m)
                case Right(v) => v
            }
            val teamField = KeysAPIController.textField(req, "team") match {
                case Left(m) => return badRequest(m)
                case Right(v) => v
            }
            val owner = ownerField.flatten
            val team = teamField.flatten
            if ((owner.isDefined || team.isDefined) && KeysAPIController.isReservedForOwnerTeam(label))
                return badRequest(KeysAPIController.reservedOwnerTeamMessage(label))
            KeysAPIController.ownerTeamProblem(owner, team, userExists).foreach(m => return badRequest(m))
            val storedOwner = owner.map(canonicalOwner)

            logger.info("API endpoint POST /keys called for label=" + label + ", capabilities=" + capStrings.size)

            val value = generateKeyValue()
            val now = nowTimestamp()
            val createdBy = currentAdminUsername()
            // Stable per-issue id. Survives rotate (same label, new secret);
            // a revoke + re-issue under the same label mints a new one, so
            // the audit log can tell the two keys apart.
            val keyId = generateKeyId()
            val metaJson = buildMetadataJson(capabilities.map(_.raw), now, createdBy, revoked = false, None, None, Some(keyId), storedOwner, team)

            // Both secrets are locked and read before any write; the label
            // check is decided on the map read under the lock. Metadata is
            // written first, then the key: a failure in between leaves an
            // unused metadata entry, never a live key without metadata
            // (which would be legacy full access).
            val keysPath = apiKeysSecretName
            val metaPath = metadataSecretName
            var wrote = false
            val duplicate =
                try
                    SecretMapStore.withLocks(keysPath, metaPath) {
                        val keys = SecretMapStore.read(keysPath, KeyStore)
                        val meta = SecretMapStore.read(metaPath, KeyStore)
                        if (keys.data.contains(label)) true
                        else {
                            // From here a write may land (even one whose answer
                            // is lost): the validator cache is invalidated
                            // whatever follows. Each write that reports a
                            // failure is read back (writeChecked): one that
                            // landed counts as done, so the key is never left
                            // stored with its value unreturned behind a 409.
                            wrote = true
                            writeChecked(meta, meta.data + (label -> metaJson), label, metaJson)
                            writeChecked(keys, keys.data + (label -> value), label, value)
                            false
                        }
                    }
                finally if (wrote) APIKeyValidator.invalidateCache()
            if (duplicate)
                return ResponseEntity.status(HttpStatus.CONFLICT).body[String](errorJson("key with label '" + label + "' already exists"))

            val response = new JsonObject()
            response.addProperty("label", label)
            response.addProperty("value", value)
            response.addProperty("keyId", keyId)
            response.add("capabilities", stringArray(capabilities.map(_.raw)))
            response.addProperty("createdAt", now)
            response.addProperty("createdBy", createdBy)
            storedOwner.foreach(v => response.addProperty("owner", v))
            team.foreach(v => response.addProperty("team", v))

            new ResponseEntity[String](new Gson().toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception => failure("issuing key", e)
        }
    }

    // ------------------------------------------------------------------
    // DELETE /api/v1/keys/{label} — revoke
    // Marks the key revoked; value stays in oss/api-keys so failed auth
    // attempts can be logged as "revoked key" instead of "unknown key".
    // ------------------------------------------------------------------

    @DeleteMapping(path = Array("/{label}"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def revokeKey(@PathVariable label: String): ResponseEntity[String] = {
        try {
            logger.info("API endpoint DELETE /keys/" + label + " called")

            val now = nowTimestamp()
            val revokedBy = currentAdminUsername()
            val keysPath = apiKeysSecretName
            val metaPath = metadataSecretName
            var wrote = false
            val found =
                try
                    SecretMapStore.withLocks(keysPath, metaPath) {
                        val keys = SecretMapStore.read(keysPath, KeyStore)
                        if (!keys.data.contains(label)) false
                        else {
                            val meta = SecretMapStore.read(metaPath, KeyStore)
                            val existingMeta = parseMetadata(label, meta.data.get(label))
                            val newMeta = buildMetadataJson(
                                capabilities = existingMeta.flatMap(parseCapabilities).getOrElse(Seq.empty),
                                createdAt = existingMeta.flatMap(m => Option(m.get("createdAt")).filterNot(_.isJsonNull).map(_.getAsString)).getOrElse(now),
                                createdBy = existingMeta.flatMap(m => Option(m.get("createdBy")).filterNot(_.isJsonNull).map(_.getAsString)).getOrElse(""),
                                revoked = true,
                                revokedAt = Some(now),
                                revokedBy = Some(revokedBy),
                                keyId = existingMeta.flatMap(m => Option(m.get("keyId")).filterNot(_.isJsonNull).map(_.getAsString)),
                                // Owner and team survive the revoke: the record
                                // of whom the key worked for stays.
                                owner = existingMeta.flatMap(KeysAPIController.storedText(_, "owner")),
                                team = existingMeta.flatMap(KeysAPIController.storedText(_, "team"))
                            )
                            // A write whose answer is lost may have landed:
                            // invalidate the validator cache either way, and
                            // read it back (writeChecked).
                            wrote = true
                            writeChecked(meta, meta.data + (label -> newMeta), label, newMeta)
                            true
                        }
                    }
                finally if (wrote) APIKeyValidator.invalidateCache()
            if (!found)
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body[String](errorJson("key with label '" + label + "' not found"))

            new ResponseEntity[String]("{\"status\":\"revoked\",\"label\":\"" + escape(label) + "\"}", HttpStatus.OK)
        } catch {
            case e: Exception => failure("revoking key", e)
        }
    }

    // ------------------------------------------------------------------
    // PATCH /api/v1/keys/{label} — set, change or clear owner and team
    // Body: {owner?: string|null, team?: string|null}. An absent field is
    // left alone; "" or null clears it. Nothing else about the key changes
    // (capabilities, keyId, value, created/revoked fields). Returns the
    // key's list row.
    // ------------------------------------------------------------------

    @PatchMapping(
        path = Array("/{label}"),
        consumes = Array(MediaType.APPLICATION_JSON_VALUE),
        produces = Array(MediaType.APPLICATION_JSON_VALUE)
    )
    def updateKey(@PathVariable label: String, @RequestBody body: String, request: HttpServletRequest): ResponseEntity[String] = {
        try {
            logger.info("API endpoint PATCH /keys/" + label + " called")

            // Everything that needs no store read is decided first.
            if (KeysAPIController.isReservedForOwnerTeam(label)) return badRequest(KeysAPIController.reservedOwnerTeamMessage(label))
            val req =
                try JsonParser.parseString(if (body == null) "" else body)
                catch { case _: Exception => return badRequest("body must be a JSON object with owner and/or team") }
            if (req == null || !req.isJsonObject) return badRequest("body must be a JSON object with owner and/or team")
            val obj = req.getAsJsonObject
            KeysAPIController.patchFieldsProblem(obj).foreach(m => return badRequest(m))
            val ownerField = KeysAPIController.textField(obj, "owner") match {
                case Left(m) => return badRequest(m)
                case Right(v) => v
            }
            val teamField = KeysAPIController.textField(obj, "team") match {
                case Left(m) => return badRequest(m)
                case Right(v) => v
            }
            KeysAPIController.ownerTeamProblem(ownerField.flatten, teamField.flatten, userExists).foreach(m => return badRequest(m))
            val ownerChange = ownerField.map(_.map(canonicalOwner))
            val teamChange = teamField

            val keysPath = apiKeysSecretName
            val metaPath = metadataSecretName
            var wrote = false
            val outcome: Either[ResponseEntity[String], (String, Option[String], Option[String], Option[String], Option[String])] =
                try
                    SecretMapStore.withLocks(keysPath, metaPath) {
                        val keys = SecretMapStore.read(keysPath, KeyStore)
                        if (!keys.data.contains(label))
                            Left(ResponseEntity.status(HttpStatus.NOT_FOUND).body[String](errorJson("key with label '" + label + "' not found")))
                        else {
                            val meta = SecretMapStore.read(metaPath, KeyStore)
                            meta.data.get(label) match {
                                case None =>
                                    Left(conflict(KeysAPIController.noMetadataMessage(label)))
                                case Some(json) =>
                                    parseMetadata(label, Some(json)) match {
                                        case None => Left(conflict(KeysAPIController.noMetadataMessage(label)))
                                        case Some(o) if o.has("revoked") && !o.get("revoked").isJsonNull && o.get("revoked").getAsBoolean =>
                                            Left(conflict("key with label '" + label + "' is revoked; its owner and team cannot be changed"))
                                        case Some(o) =>
                                            val previousOwner = KeysAPIController.storedText(o, "owner")
                                            val previousTeam = KeysAPIController.storedText(o, "team")
                                            // The parsed blob is edited in place: every
                                            // other field, known or not, is kept as stored.
                                            KeysAPIController.applyChange(o, "owner", ownerChange)
                                            KeysAPIController.applyChange(o, "team", teamChange)
                                            val newMeta = new Gson().toJson(o)
                                            if (newMeta != json) {
                                                // A write whose answer is lost may have
                                                // landed: invalidate the validator cache
                                                // either way, and read it back.
                                                wrote = true
                                                writeChecked(meta, meta.data + (label -> newMeta), label, newMeta)
                                            }
                                            Right(
                                                (
                                                    newMeta,
                                                    KeysAPIController.storedText(o, "owner"),
                                                    KeysAPIController.storedText(o, "team"),
                                                    previousOwner,
                                                    previousTeam
                                                )
                                            )
                                    }
                            }
                        }
                    }
                finally if (wrote) APIKeyValidator.invalidateCache()

            outcome match {
                case Left(refused) => refused
                case Right((newMeta, owner, team, previousOwner, previousTeam)) =>
                    if (request != null)
                        request.setAttribute(
                            ai.datris.audit.AuditLog.MetadataAttr,
                            TapAPIController.mergedAuditMetadata(
                                request.getAttribute(ai.datris.audit.AuditLog.MetadataAttr),
                                KeysAPIController.updateAuditMetadata(owner, team, previousOwner, previousTeam)
                            )
                        )
                    new ResponseEntity[String](new Gson().toJson(KeysAPIController.buildListRow(label, Some(newMeta))), HttpStatus.OK)
            }
        } catch {
            case e: Exception => failure("updating key", e)
        }
    }

    // ------------------------------------------------------------------
    // POST /api/v1/keys/{label}/rotate — generate a new value
    // Capabilities preserved; the previous value is no longer valid after
    // this returns. Caller must update wherever they had the old value.
    // ------------------------------------------------------------------

    @PostMapping(path = Array("/{label}/rotate"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def rotateKey(@PathVariable label: String): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /keys/" + label + "/rotate called")

            val newValue = generateKeyValue()
            val keysPath = apiKeysSecretName
            val wellKnown = wellKnownPath(label)
            var wrote = false
            val found =
                try
                    SecretMapStore.withLocks((keysPath +: wellKnown.toSeq): _*) {
                        val keys = SecretMapStore.read(keysPath, KeyStore)
                        if (!keys.data.contains(label)) false
                        else {
                            // Read the mirror before any write.
                            val mirror = wellKnown.map(p => SecretMapStore.read(p, KeyStore))
                            // From here a write may land (even one whose answer
                            // is lost): the validator cache is invalidated
                            // whatever follows. A key write that reports a
                            // failure but landed is a rotate that happened
                            // (writeChecked), so its new value is answered.
                            wrote = true
                            writeChecked(keys, keys.data + (label -> newValue), label, newValue)
                            mirror.foreach { m =>
                                try {
                                    SecretMapStore.write(m, m.data + ("apiKey" -> newValue), KeyStore)
                                    logger.info("Rotate '" + label + "': mirrored new value into " + m.path)
                                } catch {
                                    case e: Exception =>
                                        // Did the copy's write land all the same (its answer
                                        // lost)? Then the rotate succeeded. If that cannot be
                                        // told, undo nothing: say the copies may disagree.
                                        // Otherwise put the old key back so the key and its
                                        // well-known copy never disagree.
                                        SecretMapStore.holds(m.path, "apiKey", newValue) match {
                                            case Some(true) =>
                                                logger.warn("Rotate '" + label + "': the write of " + m.path + " reported a failure but was applied")
                                            case None =>
                                                throw new StoreWriteException(KeyStore, KeysAPIController.RotateCopyUnknown, e)
                                            case Some(false) =>
                                                if (!restore(keys)) throw new StoreWriteException(KeyStore, KeysAPIController.RotateCopyNotUpdated, e)
                                                throw e
                                        }
                                }
                            }
                            true
                        }
                    }
                finally if (wrote) APIKeyValidator.invalidateCache()
            if (!found)
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body[String](errorJson("key with label '" + label + "' not found"))

            val response = new JsonObject()
            response.addProperty("label", label)
            response.addProperty("value", newValue)
            response.addProperty("rotatedAt", nowTimestamp())
            new ResponseEntity[String](new Gson().toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception => failure("rotating key", e)
        }
    }

    // ------------------------------------------------------------------
    // GET /api/v1/keys/capabilities/catalog
    // The data the Keys-UI capability editor uses for autocomplete:
    // every resource, every action per resource, the allowed scope keys.
    // ------------------------------------------------------------------

    @GetMapping(path = Array("/capabilities/catalog"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def capabilitiesCatalog(): ResponseEntity[String] = {
        try {
            val resources = new JsonArray()
            KeysAPIController.CapabilitiesCatalog.foreach { case (resource, actions, scopeKeys) =>
                val r = new JsonObject()
                r.addProperty("resource", resource)
                r.add("actions", stringArray(actions))
                r.add("scopeKeys", stringArray(scopeKeys))
                resources.add(r)
            }
            val response = new JsonObject()
            response.add("resources", resources)
            new ResponseEntity[String](new Gson().toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error returning capabilities catalog: " + Throwables.getStackTraceAsString(e))
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](errorJson(e.getMessage))
        }
    }

    // ------------------------------------------------------------------
    // GET /api/v1/keys/templates
    // Common starting points the Keys-UI wizard offers as templates.
    // Operators pick a template and tweak from there.
    // ------------------------------------------------------------------

    @GetMapping(path = Array("/templates"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def listTemplates(): ResponseEntity[String] = {
        try {
            val templates = new JsonArray()
            KeysAPIController.Templates.foreach { case (name, description, caps) =>
                val t = new JsonObject()
                t.addProperty("name", name)
                t.addProperty("description", description)
                t.add("capabilities", stringArray(caps))
                templates.add(t)
            }
            val response = new JsonObject()
            response.add("templates", templates)
            new ResponseEntity[String](new Gson().toJson(response), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error returning templates: " + Throwables.getStackTraceAsString(e))
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](errorJson(e.getMessage))
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** The store name in key-route answers ("Could not read the key store; ..."). */
    private val KeyStore = "key"

    /** A store failure answers ApiErrors' 503 (unreadable), 409 (changed
      * while in progress) or 500 (write failed or refused), with the store's
      * own text kept out of the answer and the log; anything else keeps the
      * 500 with its message. */
    private def failure(what: String, e: Exception): ResponseEntity[String] = e match {
        case _: StoreUnreadableException | _: SecretWriteConflict | _: StoreWriteException =>
            logger.error("Error " + what + ": " + e.getMessage)
            ApiErrors.internal(e)
        case _ =>
            logger.error("Error " + what + ": " + Throwables.getStackTraceAsString(e))
            ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](errorJson(e.getMessage))
    }

    /** Write `data` over `read`'s path. When the write reports a failure, the
      * path is read back under the lock already held
      * ([[SecretMapStore.holds]]): if it holds `value` at `field` the write
      * landed with its answer lost, and the change carries on as written; if
      * it does not, the failure stands (unless the write timed out: Vault may
      * still apply it, so the answer is that the store may have changed); if
      * the re-read cannot be completed
      * either, the answer says the key store may have changed
      * ([[KeysAPIController.KeyStoreMayHaveChanged]]). A check-and-set
      * conflict wrote nothing and is passed on as is. */
    private def writeChecked(read: SecretMapStore.Read, data: Map[String, String], field: String, value: String): Unit =
        try SecretMapStore.write(read, data, KeyStore)
        catch {
            case e: StoreWriteException =>
                SecretMapStore.holds(read.path, field, value) match {
                    case Some(true) =>
                        logger.warn("The write of " + read.path + " reported a failure but was applied")
                    // A write that timed out may still be applied by Vault
                    // after this re-read: not landed YET is not "not written".
                    case Some(false) if KeysAPIController.timedOut(e) =>
                        throw new StoreWriteException(KeyStore, KeysAPIController.KeyStoreMayHaveChanged, e)
                    case Some(false) => throw e
                    case None => throw new StoreWriteException(KeyStore, KeysAPIController.KeyStoreMayHaveChanged, e)
                }
        }

    /** Write `before`'s map back over its path after a later write of the
      * same change failed (the lock is still held, so the version is the one
      * this change wrote). True when restored. */
    private def restore(before: SecretMapStore.Read): Boolean =
        try {
            SecretMapStore.write(before.copy(version = before.version.map(_ + 1)), before.data, KeyStore)
            logger.warn("Restored " + before.path + " after a failed write of the same change")
            true
        } catch {
            case e: Exception =>
                logger.error("Could not restore " + before.path + " after a failed write: " + e.getClass.getSimpleName)
                false
        }

    private def parseMetadata(label: String, json: Option[String]): Option[JsonObject] =
        json.flatMap { j =>
            try Some(JsonParser.parseString(j).getAsJsonObject)
            catch {
                case e: Exception =>
                    logger.warn("Malformed API key metadata JSON for label '" + label + "'", e)
                    None
            }
        }

    private def parseCapabilities(meta: JsonObject): Option[Seq[String]] = {
        if (!meta.has("capabilities")) return None
        val arr = meta.getAsJsonArray("capabilities")
        val builder = Seq.newBuilder[String]
        val it = arr.iterator()
        while (it.hasNext) builder += it.next().getAsString
        Some(builder.result())
    }

    private def buildMetadataJson(
        capabilities: Seq[String],
        createdAt: String,
        createdBy: String,
        revoked: Boolean,
        revokedAt: Option[String],
        revokedBy: Option[String],
        keyId: Option[String],
        owner: Option[String] = None,
        team: Option[String] = None
    ): String = {
        val obj = new JsonObject()
        obj.add("capabilities", stringArray(capabilities))
        obj.addProperty("createdAt", createdAt)
        obj.addProperty("createdBy", createdBy)
        obj.addProperty("revoked", java.lang.Boolean.valueOf(revoked))
        revokedAt.foreach(v => obj.addProperty("revokedAt", v))
        revokedBy.foreach(v => obj.addProperty("revokedBy", v))
        keyId.foreach(v => obj.addProperty("keyId", v))
        // Only when set: a key with neither has today's blob, byte for byte.
        owner.foreach(v => obj.addProperty("owner", v))
        team.foreach(v => obj.addProperty("team", v))
        new Gson().toJson(obj)
    }

    /** Some labels have a parallel "well-known" secret used by other parts of
      * the platform — e.g. `ui` is mirrored to `oss/ui-api-key` so the UI's
      * `/api/v1/auth/ui-key` endpoint can hand the value to the browser.
      * Without this mirror, a rotate from the Keys tab updates the validation
      * source but leaves the well-known record stale, and the next browser
      * request 401s. Rotate writes the key, then its `apiKey` here (every
      * other field kept).
      *
      * This is the rotate-side counterpart to the auto-mirror in
      * `SecretsAPIController.putSecret` which fires when the operator edits
      * the well-known secret directly. Both paths now keep the two records
      * in sync. */
    private def wellKnownPath(label: String): Option[String] = label match {
        case "ui" => Some(DatrisEnvironment.current.environment + "/ui-api-key")
        // Add future well-known labels here: cli, external-mcp, etc.
        case _ => None
    }

    /** 32 random bytes hex-encoded — 64 character lowercase string. Strong
      * enough that brute-force isn't a concern at any realistic rate limit. */
    private def generateKeyValue(): String = {
        val bytes = new Array[Byte](32)
        secureRandom.nextBytes(bytes)
        bytes.map(b => f"${b & 0xff}%02x").mkString
    }

    /** `k_` + 12 hex chars — enough to be unique per install, short enough to
      * read in an audit-log detail panel. Not a secret. */
    private def generateKeyId(): String = {
        val bytes = new Array[Byte](6)
        secureRandom.nextBytes(bytes)
        "k_" + bytes.map(b => f"${b & 0xff}%02x").mkString
    }

    private def nowTimestamp(): String = {
        val sdf = new java.text.SimpleDateFormat(DatrisEnvironment.current.dateFormat)
        sdf.setTimeZone(java.util.TimeZone.getTimeZone(DatrisEnvironment.current.dateTimezone))
        sdf.format(new java.util.Date())
    }

    /** Whether `owner` names a user: with user sign-in on, an existing user
      * (`UserStore.find`); with it off there are no users to check against,
      * so any value passes. */
    private def userExists: String => Boolean =
        if (DatrisEnvironment.current.useUserAuth) (u: String) => UserStore.find(u).isDefined
        else (_: String) => true

    /** With user sign-in on, the owner as the user store spells it (so a
      * ledger record's keyOwner matches the user's username); else as given. */
    private def canonicalOwner(owner: String): String =
        if (DatrisEnvironment.current.useUserAuth) UserStore.find(owner).map(_.username).filter(_ != null).getOrElse(owner)
        else owner

    private def conflict(msg: String): ResponseEntity[String] =
        ResponseEntity.status(HttpStatus.CONFLICT).body[String](errorJson(msg))

    private def currentAdminUsername(): String = {
        UserContext.get().map(_.username).getOrElse("system")
    }

    private def readString(obj: JsonObject, key: String): String =
        if (obj.has(key) && !obj.get(key).isJsonNull) obj.get(key).getAsString else null

    private def readStringArray(obj: JsonObject, key: String): Seq[String] = {
        if (!obj.has(key) || !obj.get(key).isJsonArray) return Seq.empty
        val arr = obj.getAsJsonArray(key)
        val builder = Seq.newBuilder[String]
        val it = arr.iterator()
        while (it.hasNext) builder += it.next().getAsString
        builder.result()
    }

    private def stringArray(xs: Seq[String]): JsonArray = {
        val arr = new JsonArray()
        xs.foreach(arr.add)
        arr
    }

    private def badRequest(msg: String): ResponseEntity[String] =
        ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](errorJson(msg))

    private def errorJson(msg: String): String =
        "{\"error\":\"" + escape(msg) + "\"}"

    private def escape(s: String): String =
        if (s == null) "" else s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")
}

object KeysAPIController {

    /** Rotate of a label with a well-known copy: the key was rotated, the copy
      * was not written and the old key could not be put back. */
    val RotateCopyNotUpdated =
        "Could not write the key store; the key was rotated but its copy for the UI was not updated: rotate it again"

    /** The copy's write failed and it could not be read back to tell whether
      * it landed; nothing was undone. */
    val RotateCopyUnknown =
        "Could not write the key store; the key was rotated but its copy for the UI may not match it: rotate it again"

    /** A key write reported a failure and could not be read back to tell
      * whether it landed: the key store may hold the change. */
    val KeyStoreMayHaveChanged =
        "Could not write the key store; the key store may have changed: check the key list before retrying"

    /** Whether `e` (or a cause) is a timeout of the call to the store: the
      * request may have reached it and may still be applied. Decided on the
      * exception type, never its message. */
    private[api] def timedOut(e: Throwable): Boolean =
        Iterator.iterate(e)(_.getCause).takeWhile(_ != null).take(16).exists {
            // the Vault driver's java.net.http client (connect and request
            // timeouts), or a socket read timeout
            case _: java.net.http.HttpTimeoutException | _: java.net.SocketTimeoutException => true
            case _ => false
        }

    /** Label rules: lowercase alphanumerics, dash, underscore, 1-64 chars.
      * Matches the convention of `ui`, `claude-desktop`, `support-rag-builder`. */
    private def isValidLabel(s: String): Boolean = s != null && s.matches("[a-z0-9_-]{1,64}")

    /** Why `label` cannot be issued, or None: missing, not 1-64 chars of
      * `[a-z0-9_-]`, or a label the platform keeps for its own identities and
      * the version actors' fallbacks ([[ai.datris.util.TapOwnerChange.ReservedLabels]]:
      * `anonymous`, `recovery-agent`, `system`, `agent`), which a tap owner or
      * editor label would otherwise be mistaken for
      * (plans/stories/tap-runs-hold-owner-scope-enforced.md, E7 b). Keys
      * already issued under such a label are untouched. `issueKey` answers
      * 400 with it before any store read. */
    private[api] def labelProblem(label: String): Option[String] =
        if (label == null || label.isEmpty) Some("label is required")
        else if (!isValidLabel(label)) Some("label must be 1-64 chars of [a-z0-9_-] (lowercase, no whitespace)")
        else if (ai.datris.util.TapOwnerChange.ReservedLabels.contains(label))
            Some("label '" + label + "' is reserved for the platform's own identities; choose another label")
        else None

    private val logger: Logger = LoggerFactory.getLogger(classOf[KeysAPIController])

    /** Capability autocomplete catalog the Keys UI uses. Each entry is
      * (resource, [actions], [scope keys]), derived from
      * [[CapabilityScopes]]: the scope keys are the ones the platform applies
      * on at least one of the resource's actions, so the catalogue never
      * offers a scope `POST /keys` refuses. Notes per resource:
      *   - `policy:update` exists for the UI's own key; PolicyInterceptor
      *     refuses it from agents regardless.
      *   - `approval`: agents read/poll what they queued (`owner=self`, on
      *     `approval:read` only); deciding is a person's job.
      *   - `incident`: abandon and proceed are a person's call (role-gated).
      *   - `protect`: reveal decrypts `encrypt` ciphertext, admin rotates the
      *     encryption key. Never in a template or role bundle.
      *   - `search:vector` and `document:upload` take `collection=<name>`
      *     (pgvector: `<table>` in `public`, `<schema>.<table>` elsewhere). */
    private val CapabilitiesCatalog: Seq[(String, Seq[String], Seq[String])] =
        CapabilityScopes.Vocabulary.map { case (resource, actions) =>
            (resource, actions, CapabilityScopes.supportedOnResource(resource))
        }

    /** The first capability of a `POST /keys` body that may not be issued,
      * with why (CapabilityScopes.issueProblem), or None. */
    private[api] def capabilitiesProblem(caps: Seq[String]): Option[String] =
        caps.iterator.map(CapabilityScopes.issueProblem).collectFirst { case Some(m) => m }

    /** Capability templates the Keys-UI wizard offers as starting points.
      * Each is (name, description, capability list). Operators pick a
      * template and edit from there.
      *
      * No template lists `protect:reveal` or `protect:admin` (field
      * protection reveal / key rotation): reading PHI back must be granted
      * explicitly, key by key. `full-access` (`*:*`) is admin-equivalent and
      * holds them through the wildcard (ProtectCapabilityTemplatesSpec). */
    private[api] val Templates: Seq[(String, String, Seq[String])] = Seq(
        (
            "read-only",
            "Pure observer: every read-only action across pipelines, taps, jobs, metadata, configuration, plus data queries and vector search. Cannot create, edit, delete, run, or kill anything.",
            Seq(
                "pipeline:read",
                "tap:read",
                "job:read",
                "metadata:read",
                "config:read",
                "query:postgres",
                "query:mongodb",
                "query:objectstore",
                "query:snowflake",
                "query:databricks",
                "query:sqlserver",
                "search:vector"
            )
        ),
        (
            "rag-builder",
            "Build and search a vector knowledge base. Creates pipelines and taps in any catalog, reads every pipeline and tap, uploads documents into, and feeds by its taps, only the pipelines it created, runs vector search across all collections, runs the taps it created, and reads and writes only tap secrets.",
            Seq(
                "pipeline:create",
                "pipeline:read",
                "pipeline:run:owner=self",
                "tap:create",
                "tap:read",
                "tap:run:owner=self",
                "document:upload",
                "search:vector",
                // Read stays scoped to tap-typed secrets: the canonical
                // workflow (list secrets → create tap secret → create tap)
                // does GET pre-reads, and SecretsAPIController filters reads
                // per-secret by scope, so platform/AI keys stay invisible.
                "secret:read:_type=tap",
                "secret:write:_type=tap",
                "job:read"
            )
        ),
        (
            "reporting",
            "Read-only access for analyst agents: query data, search vectors, read schema and run status. No writes.",
            Seq(
                "pipeline:read",
                "tap:read",
                "query:postgres",
                "query:mongodb",
                "query:objectstore",
                "query:snowflake",
                "query:databricks",
                "query:sqlserver",
                "search:vector",
                "metadata:read",
                "job:read"
            )
        ),
        (
            "ops",
            "Operations agent: run any tap, monitor jobs, kill stuck runs, and read pipelines and taps. Does not upload files or edit configurations.",
            Seq(
                "pipeline:read",
                "pipeline:run",
                "tap:read",
                "tap:run",
                "job:read",
                "job:kill"
            )
        ),
        (
            "full-access",
            "Legacy / power-user shape: every action on every resource. Equivalent to a pre-scoped master key. Avoid for agents.",
            Seq("*:*")
        )
    )

    /** Longest owner or team, in characters, after trimming. */
    val MaxOwnerTeamLength = 128

    /** Why (owner, team) cannot be stored, or None. Each set value must be
      * 1-128 printable characters (no control, format or line/paragraph
      * separator character); an owner for which `userExists` answers false
      * is refused with a message naming it. The team is free text and never
      * checked against users. Pure: the controller passes
      * `UserStore.find(_).isDefined` when user sign-in is on, `_ => true`
      * when it is off. Neither value is ever used for an access decision. */
    private[api] def ownerTeamProblem(owner: Option[String], team: Option[String], userExists: String => Boolean): Option[String] = {
        def textProblem(field: String, v: String): Option[String] = {
            val t = APIKeyValidator.cleanKeyText(v)
            if (t.isEmpty) Some(field + " must not be blank")
            else if (t.codePointCount(0, t.length) > MaxOwnerTeamLength) Some(field + " must be at most " + MaxOwnerTeamLength + " characters")
            else if (t.codePoints().anyMatch(cp => !isPrintable(cp))) Some(field + " must contain only printable characters")
            else None
        }
        owner
            .flatMap(textProblem("owner", _))
            .orElse(team.flatMap(textProblem("team", _)))
            .orElse(
                owner.map(APIKeyValidator.cleanKeyText).filterNot(userExists).map(o =>
                    "owner '" + o + "' is not a user; the owner must be the username of an existing user"
                )
            )
    }

    private val NotPrintable: Set[Int] = Set(
        Character.CONTROL,
        Character.FORMAT,
        Character.LINE_SEPARATOR,
        Character.PARAGRAPH_SEPARATOR,
        Character.UNASSIGNED,
        Character.SURROGATE,
        Character.PRIVATE_USE
    ).map(_.toInt)

    private def isPrintable(cp: Int): Boolean = !NotPrintable.contains(Character.getType(cp))

    /** Keys that refuse an owner or team: the `ui` key acts for whoever is in
      * the chat (its records name that person), the recovery agent's key for
      * the platform. */
    private[api] def isReservedForOwnerTeam(label: String): Boolean =
        label == "ui" || label == ai.datris.incident.RecoveryKey.Label

    private[api] def reservedOwnerTeamMessage(label: String): String =
        "key '" + label + "' cannot have an owner or team: it acts for " +
            (if (label == "ui") "whoever is signed in" else "the platform")

    /** The 409 for a key with no (readable) metadata blob: a legacy
      * full-access key, which this route does not give a blob. */
    private[api] def noMetadataMessage(label: String): String =
        "key with label '" + label + "' has no metadata (a legacy full-access key); re-issue it as a scoped key to give it an owner or team"

    /** A `PATCH /keys/{label}` body names only owner and team: any other
      * field (capabilities, keyId, value...) is refused, never ignored, so a
      * caller is not led to think it changed. */
    private[api] def patchFieldsProblem(body: JsonObject): Option[String] = {
        val other = body.keySet().asScala.toSeq.sorted.filterNot(k => k == "owner" || k == "team")
        if (other.nonEmpty) Some("only owner and team can be changed here; not: " + other.mkString(", "))
        else if (!body.has("owner") && !body.has("team")) Some("send owner, team or both")
        else None
    }

    /** One optional text field of a request body: None when absent;
      * Some(None) when null or blank (clear); Some(Some(value)) when set, the
      * value in NFC with Unicode edge spaces stripped ([[APIKeyValidator.cleanKeyText]]).
      * Left when it is not a string. */
    private[api] def textField(body: JsonObject, field: String): Either[String, Option[Option[String]]] =
        if (!body.has(field)) Right(None)
        else {
            val e = body.get(field)
            if (e.isJsonNull) Right(Some(None))
            else if (e.isJsonPrimitive && e.getAsJsonPrimitive.isString) Right(Some(Option(APIKeyValidator.cleanKeyText(e.getAsString)).filter(_.nonEmpty)))
            else Left(field + " must be a string")
        }

    /** A stored blob's `owner` / `team` when it is a non-blank string. */
    private[api] def storedText(blob: JsonObject, field: String): Option[String] =
        Option(blob.get(field)).filter(e => e.isJsonPrimitive && e.getAsJsonPrimitive.isString).map(e => APIKeyValidator.stripKeyText(e.getAsString)).filter(
            _.nonEmpty
        )

    /** Apply one PATCH field to the parsed blob: absent leaves it, a clear
      * removes it, a value sets it. */
    private[api] def applyChange(blob: JsonObject, field: String, change: Option[Option[String]]): Unit = change match {
        case None => ()
        case Some(None) => blob.remove(field)
        case Some(Some(v)) => blob.addProperty(field, v)
    }

    /** The `key / update` audit entry's metadata: the values after the
      * change and before it (JSON null when unset). */
    private[api] def updateAuditMetadata(
        owner: Option[String],
        team: Option[String],
        previousOwner: Option[String],
        previousTeam: Option[String]
    ): JsonObject = {
        val md = new JsonObject()
        def put(k: String, v: Option[String]): Unit = v match {
            case Some(s) => md.addProperty(k, s)
            case None => md.add(k, com.google.gson.JsonNull.INSTANCE)
        }
        put("owner", owner)
        put("team", team)
        put("previousOwner", previousOwner)
        put("previousTeam", previousTeam)
        md
    }

    /** One `GET /keys` row: label, capabilities as stored, revoked, audit
      * fields, owner and team when set, `isLegacyFullAccess`, and `inertCapabilities` (the stored
      * capabilities carrying a scope the platform does not apply; an empty
      * array when none). No secret-store access. */
    private[api] def buildListRow(label: String, metaJsonOpt: Option[String]): JsonObject = {
        val row = new JsonObject()
        row.addProperty("label", label)
        metaJsonOpt match {
            case Some(json) =>
                try {
                    val obj = JsonParser.parseString(json).getAsJsonObject
                    val caps = if (obj.has("capabilities") && obj.get("capabilities").isJsonArray) obj.getAsJsonArray("capabilities") else new JsonArray()
                    row.add("capabilities", caps)
                    val raw = caps.asScala.filter(e => e.isJsonPrimitive).map(_.getAsString).toList
                    val inert = new JsonArray()
                    CapabilityScopes.inertOf(raw).foreach(inert.add)
                    row.add("inertCapabilities", inert)
                    row.addProperty("revoked", obj.has("revoked") && !obj.get("revoked").isJsonNull && obj.get("revoked").getAsBoolean)
                    if (obj.has("createdAt") && !obj.get("createdAt").isJsonNull) row.addProperty("createdAt", obj.get("createdAt").getAsString)
                    if (obj.has("createdBy") && !obj.get("createdBy").isJsonNull) row.addProperty("createdBy", obj.get("createdBy").getAsString)
                    if (obj.has("revokedAt") && !obj.get("revokedAt").isJsonNull) row.addProperty("revokedAt", obj.get("revokedAt").getAsString)
                    if (obj.has("revokedBy") && !obj.get("revokedBy").isJsonNull) row.addProperty("revokedBy", obj.get("revokedBy").getAsString)
                    if (obj.has("keyId") && !obj.get("keyId").isJsonNull) row.addProperty("keyId", obj.get("keyId").getAsString)
                    storedText(obj, "owner").foreach(v => row.addProperty("owner", v))
                    storedText(obj, "team").foreach(v => row.addProperty("team", v))
                    row.addProperty("isLegacyFullAccess", false)
                } catch {
                    case e: Exception =>
                        logger.warn("Malformed API key metadata for label '" + label + "'; listing as legacy full-access key", e)
                        row.add("capabilities", new JsonArray())
                        row.add("inertCapabilities", new JsonArray())
                        row.addProperty("isLegacyFullAccess", true)
                        row.addProperty("revoked", false)
                }
            case None =>
                // No metadata entry — legacy key, full access via the backstop.
                row.add("capabilities", new JsonArray())
                row.add("inertCapabilities", new JsonArray())
                row.addProperty("isLegacyFullAccess", true)
                row.addProperty("revoked", false)
        }
        row
    }
}
