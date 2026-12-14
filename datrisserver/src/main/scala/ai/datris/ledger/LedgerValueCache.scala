package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import java.util.concurrent.ConcurrentHashMap
import scala.util.{Failure, Success, Try}

/** A value the access ledger needs from the secret store (the pgvector
  * database, the Postgres logins), cached per key (environment and secret
  * name) so resolving a record never reads the store per record (Docker E2E
  * finding A2; review round 1, finding 2). Never blocks a caller on another
  * caller's read:
  *   - a value younger than `ttlMs` is answered at once;
  *   - otherwise one caller per key reads (an in-flight marker); a caller that
  *     finds a read in flight answers at once with the value held, however
  *     old, or [[LedgerValueCache.Unknown]] when none is;
  *   - a read that fails keeps the value held, if any, and serves it for
  *     another `retryAfterMs`; with none held it stores a failed entry that
  *     answers Unknown for `retryAfterMs`. So an unhealthy store costs at most
  *     one read per key per `retryAfterMs`;
  *   - a value last read successfully more than `maxStaleMs` ago is never
  *     served (Unknown instead), so a store that keeps failing cannot keep an
  *     old value alive indefinitely. */
final class LedgerValueCache[V](
    ttlMs: Long = 60000L,
    retryAfterMs: Long = 5000L,
    now: () => Long = () => System.currentTimeMillis(),
    maxStaleMs: Long = -1L
) {
    import LedgerValueCache._

    /** `value` None: a failed read with nothing held. `untilMs`: when a re-read
      * is due. `readAtMs`: when `value` was read successfully (kept through a
      * failed re-read). */
    private final case class Entry(value: Option[V], untilMs: Long, readAtMs: Long)

    /** 5 × `ttlMs` unless given. */
    private val staleLimitMs: Long = if (maxStaleMs > 0) maxStaleMs else ttlMs * 5

    private def usable(e: Entry): Option[V] = if (e == null) None else e.value.filter(_ => now() - e.readAtMs <= staleLimitMs)

    private val entries = new ConcurrentHashMap[String, Entry]()
    private val inflight = ConcurrentHashMap.newKeySet[String]()

    /** Keys with an entry or a read in flight (for the specs' leak guard). */
    def size: Int = entries.size + inflight.size

    def clear(): Unit = {
        entries.clear()
        inflight.clear()
    }

    private def answer(e: Entry): Lookup[V] = usable(e).fold[Lookup[V]](Unknown)(Known(_))

    def get(key: String)(read: => Try[V]): Lookup[V] = {
        val held = entries.get(key)
        if (held != null && now() < held.untilMs) answer(held)
        else if (!inflight.add(key)) answer(held)
        else
            try {
                val again = entries.get(key)
                if (again != null && now() < again.untilMs) answer(again)
                else
                    Try(read).flatten match {
                        case Success(v) =>
                            val t = now()
                            entries.put(key, Entry(Some(v), t + ttlMs, t))
                            Known(v)
                        case Failure(_) =>
                            val kept = usable(again)
                            entries.put(key, Entry(kept, now() + retryAfterMs, if (kept.isDefined) again.readAtMs else 0L))
                            kept.fold[Lookup[V]](Unknown)(Known(_))
                    }
            } finally inflight.remove(key)
    }
}

object LedgerValueCache {
    sealed trait Lookup[+V] { def toOption: Option[V] }
    final case class Known[V](value: V) extends Lookup[V] { def toOption: Option[V] = Some(value) }
    case object Unknown extends Lookup[Nothing] { def toOption: Option[Nothing] = None }
}
