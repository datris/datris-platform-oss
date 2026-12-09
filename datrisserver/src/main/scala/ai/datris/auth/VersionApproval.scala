package ai.datris.auth

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

/** Who approved the request whose versioned writes run on this thread
  * (plans/stories/approved-request-version-author.md, Decision 2): the
  * version rows those writes append carry it as `approvedBy`
  * (`TapConfigIO.writeVersionedWith`, `PipelineConfigIO.writeVersioned`),
  * so no writer signature changes.
  *
  *  - Set only from a request the server verified as the replay of an
  *    approval ([[VersionActor.approvalStamp]], derived from the stored
  *    approval record, never from a header or the body): by
  *    `PolicyInterceptor` once it uses the replay's token
  *    ([[begin]]), cleared at the start of every request it sees and when
  *    the request completes or goes async ([[end]]); or for a block of code
  *    with [[within]], restored in a `finally`.
  *  - A stamp names the version actor it was made for (the requester,
  *    [[VersionActor.resolve]]): a write whose actor differs (a seed row,
  *    the platform's own writes) records no approver.
  *  - Thread-confined: another thread never sees it. */
object VersionApproval {

    /** The version actor of an approved request, and who approved it. */
    final case class Stamp(actor: String, approvedBy: String)

    private val current = new ThreadLocal[Stamp]()

    /** Run `body` with `stamp` named on this thread; the previous value
      * (or none) is restored afterwards, also when `body` throws. */
    def within[T](stamp: Option[Stamp])(body: => T): T = {
        val previous = current.get
        set(stamp)
        try body
        finally if (previous == null) current.remove() else current.set(previous)
    }

    /** The approver to record on a version written by `actor` on this
      * thread; null when none is named or the stamp is another actor's. */
    def approvedByFor(actor: String): String =
        Option(current.get).filter(s => actor != null && s.actor == actor).map(_.approvedBy).orNull

    /** The stamp named on this thread, if any. */
    def stamp: Option[Stamp] = Option(current.get)

    /** Name `stamp` on this thread until [[end]] (PolicyInterceptor, for
      * the rest of the verified replay it lets through). */
    private[datris] def begin(stamp: Option[Stamp]): Unit = set(stamp)

    /** Clear whatever is named on this thread. */
    private[datris] def end(): Unit = current.remove()

    private def set(stamp: Option[Stamp]): Unit =
        stamp.filter(s => s.actor != null && s.approvedBy != null) match {
            case Some(s) => current.set(s)
            case None => current.remove()
        }
}
