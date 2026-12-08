package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import org.slf4j.{Logger, LoggerFactory}

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import scala.collection.JavaConverters._
import scala.util.{Failure, Success}

/** The one read-modify-write path for whole-map secrets whose every write
  * replaces the stored map (plans/stories/api-key-store-write-after-failed-read.md).
  *
  *  - Per-path, in-process lock: two changes of one secret in this server run
  *    one after the other. Locks are only ever taken through [[withLocks]],
  *    which takes every path a change needs at once, in sorted path order,
  *    so two callers can never wait on each other (no deadlock). Never call
  *    [[withLocks]] from inside another [[withLocks]] for a different path.
  *    Nothing but secret store calls happens under a lock.
  *  - The read tells "not found" from "could not read": a read that could
  *    not be completed throws [[StoreUnreadableException]] before anything is
  *    written; only a definite "not found" counts as empty.
  *  - Check-and-set: a map that was read is written back with the version
  *    read, so a writer outside this process between the read and the write
  *    surfaces [[SecretWriteConflict]] (never retried). A path that was "not
  *    found" is written without check-and-set (cas=0 fails forever on a
  *    soft-deleted KV v2 secret).
  *  - Drop guard: a change may not drop an entry it read unless the caller
  *    named it in `removes`; the write is refused by throwing.
  *
  * The same rules as [[FieldProtectionKey]], which already fails closed. */
object SecretMapStore {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    /** Test seam: the backend every read and write here goes through; null
      * means the production [[SecretsUtil]]. */
    @volatile private[datris] var backendOverride: SecretsManagerUtility = null

    /** Test seam: called with the path after each read, inside that path's lock. */
    @volatile private[datris] var afterReadHook: String => Unit = (_: String) => ()

    def backend: SecretsManagerUtility = {
        val o = backendOverride
        if (o != null) o else SecretsUtil
    }

    private val locks = new ConcurrentHashMap[String, ReentrantLock]()

    private def lockOf(path: String): ReentrantLock = locks.computeIfAbsent(path, _ => new ReentrantLock())

    /** Run `body` holding the lock of every path in `paths`, taken in sorted
      * order (the one lock order in the server, so no two callers deadlock). */
    def withLocks[T](paths: String*)(body: => T): T = {
        val ordered = paths.distinct.sorted
        val taken = scala.collection.mutable.ListBuffer[ReentrantLock]()
        try {
            ordered.foreach { p =>
                val l = lockOf(p)
                l.lock()
                taken += l
            }
            body
        } finally taken.reverse.foreach(_.unlock())
    }

    /** A map as read: `version` is None when the path was "not found". */
    final case class Read(path: String, data: Map[String, String], version: Option[Long]) {
        def found: Boolean = version.isDefined
    }

    /** Read `path` (the caller holds its lock through [[withLocks]]). A read
      * that could not be completed throws [[StoreUnreadableException]] with
      * `kind` ("key" or "secret") and no store detail. */
    def read(path: String, kind: String): Read = {
        val result = backend.tryGetSecretMapVersioned(path)
        val r = result match {
            case Success(Some((m, v))) => Read(path, m.asScala.toMap, Some(v))
            case Success(None) => Read(path, Map.empty, None)
            case Failure(e) =>
                logger.error("Secret store read failed for '" + path + "'; nothing was changed: " + e.getClass.getSimpleName)
                throw new StoreUnreadableException(kind)
        }
        afterReadHook(path)
        r
    }

    /** After a write of `path` failed, whether the store holds `value` at
      * `field` all the same (a write Vault applied but whose answer was lost):
      * Some(true) / Some(false), or None when this re-read could not be
      * completed either (the caller then cannot tell, and must not undo the
      * other half of its change). Under the caller's lock. */
    def holds(path: String, field: String, value: String): Option[Boolean] =
        try Some(readPlain(path, "key").flatMap(_.get(field)).contains(value))
        catch { case _: StoreUnreadableException => None }

    /** Plain read for a path with replace semantics (no version needed). */
    def readPlain(path: String, kind: String): Option[Map[String, String]] = {
        val r = backend.tryGetSecretMap(path) match {
            case Success(m) => m.map(_.asScala.toMap)
            case Failure(e) =>
                logger.error("Secret store read failed for '" + path + "'; nothing was changed: " + e.getClass.getSimpleName)
                throw new StoreUnreadableException(kind)
        }
        afterReadHook(path)
        r
    }

    /** Write `data` over `read`'s path: drop guard, then check-and-set with
      * the version read (a plain write when it was "not found"). A conflict
      * throws [[SecretWriteConflict]]; any other failure, or the drop guard,
      * throws [[StoreWriteException]]. */
    def write(read: Read, data: Map[String, String], kind: String, removes: Set[String] = Set.empty): Unit = {
        val dropped = read.data.keySet -- data.keySet -- removes
        if (dropped.nonEmpty) {
            logger.error(
                "Refused to write '" + read.path + "': the change would drop " + dropped.size + " stored entr" +
                    (if (dropped.size == 1) "y" else "ies") + " it did not name"
            )
            throw new StoreWriteException(kind, "Refused to write the " + kind + " store: the change would drop stored entries; nothing was changed", null)
        }
        val j = new java.util.LinkedHashMap[String, Object]()
        data.foreach { case (k, v) => j.put(k, v) }
        try read.version match {
                case Some(v) => backend.writeSecretCas(read.path, j, v)
                case None => backend.writeSecret(read.path, j)
            }
        catch {
            case _: SecretWriteConflict =>
                logger.warn("Check-and-set write of '" + read.path + "' refused: the secret changed after it was read; nothing was written")
                throw new SecretWriteConflict("The " + kind + " store changed while this request was in progress; nothing was changed")
            case e: StoreUnreadableException => throw e
            case e: Exception =>
                writeFailed(read.path, e)
                throw new StoreWriteException(kind, e)
        }
    }

    /** Plain replace write for a path with replace semantics (no CAS, no drop guard). */
    def writePlain(path: String, data: java.util.Map[String, Object], kind: String): Unit =
        try backend.writeSecret(path, data)
        catch {
            case e: Exception =>
                writeFailed(path, e)
                throw new StoreWriteException(kind, e)
        }

    /** The class name at ERROR; the store's own text (which can carry its
      * address) only at DEBUG. */
    private def writeFailed(path: String, e: Throwable): Unit = {
        logger.error("Secret store write failed for '" + path + "': " + e.getClass.getSimpleName)
        logger.debug("Secret store write failure detail for '" + path + "'", e)
    }

    /** Read-modify-write of one path under its lock. `change` sees the map
      * read (empty when "not found") and answers the map to store, or None to
      * write nothing. Answers what was written (None when nothing was). */
    def update(path: String, removes: Set[String] = Set.empty)(
        change: Map[String, String] => Option[Map[String, String]]
    ): Option[Map[String, String]] = updateKind(path, "key", removes)(change)

    def updateKind(path: String, kind: String, removes: Set[String] = Set.empty)(
        change: Map[String, String] => Option[Map[String, String]]
    ): Option[Map[String, String]] =
        withLocks(path) {
            val r = read(path, kind)
            change(r.data).map { d =>
                write(r, d, kind, removes)
                d
            }
        }
}
