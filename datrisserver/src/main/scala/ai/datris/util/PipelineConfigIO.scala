package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.gson.Gson
import ai.datris.model.{PipelineConfig, DatrisEnvironment, DatrisException, EntityVersion}

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

object PipelineConfigIO {

    /** Test seam: when set, the pipeline config table is read and written
      * through it instead of the platform store. */
    @volatile private[datris] var dbOverride: NoSQLDbUtility = null

    private def db: NoSQLDbUtility = {
        val o = dbOverride
        if (o != null) o else NoSQLDbUtil
    }

    /** Every change to the stored pipeline configs goes through [[write]] or
      * [[delete]], which call this after the store call: the access ledger's
      * held pipeline list for `tableName` is dropped, so the next record
      * resolves on a fresh list (a pipeline saved or deleted through this
      * server is seen by the next record). Cheap; never throws; a no-op with
      * the ledger off. A change made by another server process or directly
      * in the store is seen through the list's own refresh (up to 60 s). */
    private[datris] def configsChanged(tableName: String): Unit =
        try ai.datris.ledger.AccessLedgerCall.pipelineConfigsChanged(tableName)
        catch { case scala.util.control.NonFatal(_) => () }

    /** One lock per pipeline name, for writes of that pipeline's stored config
      * within this JVM (runs of one pipeline can overlap). As with
      * `SparkObjectStoreLoader.writeLocks`, entries are never removed: one
      * small lock per distinct pipeline name this process has written, which
      * stays small; removing an entry another thread may be about to lock is
      * not safe without more bookkeeping. Keyed by name only, so same-named
      * pipelines of two tenants share a lock (they only wait on each other). */
    private val pipelineLocks = new ConcurrentHashMap[String, ReentrantLock]()

    /** Run `body` holding the lock of pipeline `pipelineName`. Reentrant. Hold
      * it only around a config read, an in-memory change and the config write:
      * never around a destination load, a table migration or another network
      * call. Never take a second pipeline's lock inside it. */
    def withPipelineLock[T](pipelineName: String)(body: => T): T = {
        val lock = pipelineLocks.computeIfAbsent(String.valueOf(pipelineName), _ => new ReentrantLock())
        lock.lock()
        try body
        finally lock.unlock()
    }

    /** Read-modify-write of one stored pipeline config, serialised per
      * pipeline name (plans/stories/run-time-schema-writes-serialised.md):
      * under [[withPipelineLock]] the stored config is read fresh, `f` is
      * applied to it and the result is written only when its content (the
      * serialised JSON) differs. A missing stored config (`read` returns null)
      * is left missing and `f` is not called; a null result writes nothing.
      * `read` and `write` default to the real store. */
    def updateStored(
        pipelineName: String,
        read: String => PipelineConfig = n => PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, n),
        write: PipelineConfig => Unit = c => PipelineConfigIO.write(c)
    )(f: PipelineConfig => PipelineConfig): Unit =
        withPipelineLock(pipelineName) {
            val stored = read(pipelineName)
            if (stored != null) {
                val updated = f(stored)
                if (updated != null && (updated ne stored)) {
                    val gson = new Gson
                    if (gson.toJson(updated) != gson.toJson(stored)) write(updated)
                }
            }
        }
    def readAll(tableName: String): List[PipelineConfig] = {
        val pipelineNames = db.getItemsKeysByKeyName(tableName, "name")
        pipelineNames.map(name => {
            read(DatrisEnvironment.current.pipelineTableName, name)
        })
    }

    def read(tableName: String, pipelineName: String): PipelineConfig = {
        val json = db.getItemJSON(tableName, "name", pipelineName, "value").orNull
        if (json != null) {
            val gson = new Gson
            val parsed = gson.fromJson(json, classOf[PipelineConfig])
            // Gson ignores Scala case-class default values, so a pre-versioning doc
            // with no `version` field deserializes to 0, not the `= 1` default.
            // Normalize to 1 so untouched pipelines read consistently with history.
            val config = if (parsed != null && parsed.version <= 0) parsed.copy(version = 1) else parsed

            // If there are no destination schema properties, use the source schema as the destination schema
            if (config.destination.schemaProperties == null) {
                val destination = config.destination.copy(schemaProperties = config.source.schemaProperties)
                config.copy(destination = destination)
            } else
                config
        } else
            null
    }

    /** Blind replace of the stored document, under the pipeline's lock so it
      * never lands in the middle of an [[updateStored]]. */
    def write(datasetConfig: PipelineConfig): Unit = {
        val table = DatrisEnvironment.current.pipelineTableName
        try
            withPipelineLock(datasetConfig.name) {
                val gson = new Gson
                val json = gson.toJson(datasetConfig)
                db.putItemJSON(table, "name", datasetConfig.name, "value", json)
            }
        finally configsChanged(table)
    }

    /** Removes the stored config of `pipelineName` from `tableName`, under
      * the pipeline's lock (a run's schema change cannot write the row back
      * after it is deleted). The only delete of a pipeline config row. */
    def delete(tableName: String, pipelineName: String): Unit =
        try withPipelineLock(pipelineName)(db.deleteItemJSON(tableName, "name", pipelineName))
        finally configsChanged(tableName)

    /** Definition-edit write: persists the live config AND appends an immutable
      * snapshot to `<env>-pipeline-version`. Pipelines have no script to pin, so
      * `scriptPath` is null on every snapshot. Lazily seeds the pre-edit config
      * as version 1 on first versioned write. Returns the config with its new
      * `version`. See [[TapConfigIO.writeVersioned]] for the tap analogue.
      * Held under the pipeline's lock ([[withPipelineLock]]): a run's schema
      * change ([[updateStored]]) never interleaves with a save. Only config-DB
      * reads and writes happen inside. */
    def writeVersioned(config: PipelineConfig, changeNote: String, actor: String): PipelineConfig =
        withPipelineLock(config.name)(writeVersionedLocked(config, changeNote, actor))

    private def writeVersionedLocked(config: PipelineConfig, changeNote: String, actor: String): PipelineConfig = {
        val env = DatrisEnvironment.current
        val versionTable = env.pipelineVersionTableName
        val gson = new Gson
        val now = timestamp(env)

        val existing = read(env.pipelineTableName, config.name)
        var baseVersion = EntityVersionIO.latestVersion(versionTable, config.name)

        if (baseVersion == 0 && existing != null) {
            val seedVersion = if (existing.version > 0) existing.version else 1
            EntityVersionIO.append(
                versionTable,
                EntityVersion(
                    key = EntityVersionIO.docKey(config.name, seedVersion),
                    entityName = config.name,
                    version = seedVersion,
                    config = gson.toJson(existing),
                    scriptPath = null,
                    changeNote = "(seeded from pre-versioning state)",
                    createdAt = now,
                    createdBy = "system"
                )
            )
            baseVersion = seedVersion
        }

        val nextVersion = baseVersion + 1
        val versioned = config.copy(version = nextVersion)
        write(versioned)
        EntityVersionIO.append(
            versionTable,
            EntityVersion(
                key = EntityVersionIO.docKey(config.name, nextVersion),
                entityName = config.name,
                version = nextVersion,
                config = gson.toJson(versioned),
                scriptPath = null,
                changeNote = changeNote,
                createdAt = now,
                createdBy = actor,
                // The approver of the replayed request this version names as
                // author (ai.datris.auth.VersionApproval); null outside one.
                approvedBy = ai.datris.auth.VersionApproval.approvedByFor(actor)
            )
        )

        EntityVersionIO.prune(versionTable, config.name, env.versionCap)
        versioned
    }

    private def timestamp(env: DatrisEnvironment): String = {
        val sdf = new java.text.SimpleDateFormat(env.dateFormat)
        sdf.setTimeZone(java.util.TimeZone.getTimeZone(env.dateTimezone))
        sdf.format(new java.util.Date())
    }

    def getSourceFileExtension(config: PipelineConfig): String = {
        val fileAttributes = config.source.fileAttributes
        if (fileAttributes.csvAttributes != null)
            "csv"
        else if (fileAttributes.jsonAttributes != null)
            "json"
        else if (fileAttributes.xmlAttributes != null)
            "xml"
        else if (fileAttributes.unstructuredAttributes != null)
            fileAttributes.unstructuredAttributes.fileExtension
        else
            throw new DatrisException("The pipeline configuration fileAttributes are not configured properly")
    }
}
