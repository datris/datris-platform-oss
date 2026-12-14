package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import java.util.concurrent.ConcurrentHashMap
import scala.util.{Failure, Success, Try}

/** The database a secret's `jdbcUrl` names, cached per key (environment and
  * secret name) for `ttlMs`, so resolving a caller-SQL record never reads the
  * secret store per record (Docker E2E finding A2).
  *
  *   - Single-flight: one read per key at a time; callers for the same key
  *     wait for it and take its answer.
  *   - A secret that was read is cached, found or not (`None` when it is
  *     absent or names no database).
  *   - A read that failed is not cached: the caller gets `None` (unknown,
  *     the over-matching direction) and the next call reads again. */
final class SecretDatabaseCache(
    read: String => Try[Option[java.util.Map[String, String]]],
    ttlMs: Long = 60000L,
    now: () => Long = () => System.currentTimeMillis()
) {

    private val entries = new ConcurrentHashMap[String, (Long, Option[String])]()
    private val locks = new ConcurrentHashMap[String, AnyRef]()

    /** Keys with an answer or a lock held (for the specs' leak guard). */
    def size: Int = entries.size + locks.size

    def clear(): Unit = {
        entries.clear()
        locks.clear()
    }

    private def fresh(key: String): Option[Option[String]] = {
        val e = entries.get(key)
        if (e != null && now() - e._1 < ttlMs) Some(e._2) else None
    }

    def get(key: String, secretName: String): Option[String] =
        fresh(key).getOrElse {
            val lock = locks.computeIfAbsent(key, _ => new AnyRef)
            lock.synchronized {
                fresh(key).getOrElse {
                    Try(read(secretName)).flatten match {
                        case Success(m) =>
                            val db = m.flatMap(x => Option(x.get("jdbcUrl"))).flatMap(ai.datris.util.SharedDatasets.databaseOfJdbcUrl)
                            entries.put(key, (now(), db))
                            db
                        case Failure(_) => None
                    }
                }
            }
        }
}
