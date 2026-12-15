package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

/** The positive "the read reached the store" signal the access ledger uses
  * to tell a store failure from a refusal (plans/stories/access-ledger-store-exact-reads.md,
  * Decision 5). Each query and search utility calls [[reached]] just before
  * its first call to the data store (connection, HTTP or gRPC request, Spark
  * read), after every check that refuses a request without touching it
  * (validation, unknown pipeline or destination, missing secret, embedding).
  * [[AccessLedgerCall.read]] records a failure only when the body got that
  * far. A utility that contacted the store but then refuses before reading
  * any data (the pgvector dimension pre-check) calls [[refused]].
  *
  * Thread-confined: the flag exists only while [[AccessLedgerCall.read]] is
  * running a body on this thread; elsewhere both calls do nothing. Neither
  * call changes what the utility returns or throws. */
object StoreTouch {

    private val current = new ThreadLocal[Array[Boolean]]()

    /** The read is about to reach the store. */
    def reached(): Unit = {
        val f = current.get()
        if (f != null) f(0) = true
    }

    /** The store was contacted but the platform refuses before reading data. */
    def refused(): Unit = {
        val f = current.get()
        if (f != null) f(0) = false
    }

    /** Runs `body` with `flag(0)` as this thread's signal (set by
      * [[reached]], cleared by [[refused]]); the previous signal is put back
      * after. */
    private[ledger] def watching[T](flag: Array[Boolean])(body: => T): T = {
        val prev = current.get()
        current.set(flag)
        try body
        finally if (prev == null) current.remove() else current.set(prev)
    }
}
