package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.context.request.{RequestContextHolder, ServletRequestAttributes}

import scala.util.control.NonFatal

/** How a read handler records its read (plans/stories/access-ledger-store-exact-reads.md,
  * Decision 5): wrap the store call, and only the store call, in [[read]].
  * Every check that refuses a request (missing parameter, scope refusal)
  * stays before it, so a refusal is never recorded. The handler's result,
  * response body and status are untouched, and nothing here throws into the
  * handler: the read's own exception is rethrown as it was. */
object AccessLedgerCall {

    /** Runs `body` (the store read). With the ledger not enabled: `body` and
      * nothing else (`access` is not even evaluated, so no config list is
      * read). Otherwise `access` is resolved first on the request thread
      * (a throw there becomes [[AccessLedgerRoutes.unresolved]]), then:
      *   - `body` returns: one `success` record of `complete(access, result)`
      *     (the row count, or for find the hits' datasets) with the duration;
      *   - `body` throws: one `failure` record of `access`, unless
      *     `notARead(e)` (a refusal the store utility makes before it reads
      *     anything) or `access` names no dataset
      *     ([[AccessLedgerRoutes.NoDataset]]: the utility refuses an unknown
      *     pipeline before reading); then the exception is rethrown. */
    def read[T](
        request: HttpServletRequest,
        access: => ResolvedAccess,
        notARead: Throwable => Boolean = _ => false
    )(complete: (ResolvedAccess, T) => ResolvedAccess)(body: => T): T = {
        if (request == null || !AccessLedger.enabled) return body
        val resolved =
            try Option(access).getOrElse(AccessLedgerRoutes.unresolved())
            catch { case NonFatal(_) => AccessLedgerRoutes.unresolved() }
        val t0 = System.nanoTime()
        def ms: Option[Long] = Some((System.nanoTime() - t0) / 1000000L)
        val result =
            try body
            catch {
                case NonFatal(e) =>
                    val skip =
                        try notARead(e) || resolved.unresolvedReason.contains(AccessLedgerRoutes.NoDataset)
                        catch { case NonFatal(_) => false }
                    if (!skip) AccessLedger.record(request, resolved, "failure", ms)
                    throw e
            }
        val done =
            try Option(complete(resolved, result)).getOrElse(resolved)
            catch { case NonFatal(_) => resolved }
        AccessLedger.record(request, done, "success", ms)
        result
    }

    /** `notARead` for the SQL and search utilities: their own refusals are
      * [[ai.datris.model.DatrisException]]s thrown before anything is read
      * (query validation, an unknown pipeline or destination, a blocked
      * operator, a vector-dimension pre-check). A driver failure
      * ([[java.sql.SQLException]] anywhere in the cause chain) is the store's
      * and is recorded. */
    val PlatformRefusal: Throwable => Boolean = {
        case e: ai.datris.model.DatrisException =>
            !Iterator.iterate[Throwable](e)(_.getCause).takeWhile(_ != null).take(32).exists(_.isInstanceOf[java.sql.SQLException])
        case _ => false
    }

    /** `notARead` for `POST /query/mongodb`: [[PlatformRefusal]], except the
      * two bounds (time limit, result size), which the store hit while reading. */
    val MongoRefusal: Throwable => Boolean = {
        case _: ai.datris.util.MongoDBQueryUtil.QueryTimeLimitException => false
        case _: ai.datris.util.MongoDBQueryUtil.ResultTooLargeException => false
        case e => PlatformRefusal(e)
    }

    /** `complete` for a rows read: the number of rows the caller got. */
    def rows[T](count: T => Int): (ResolvedAccess, T) => ResolvedAccess =
        (a, r) => a.copy(rowCount = Some(count(r).toLong))

    /** The request the current handler serves (Spring's request context), for
      * handlers that do not take it as a parameter; null outside a request. */
    def currentRequest: HttpServletRequest =
        try RequestContextHolder.getRequestAttributes match {
                case s: ServletRequestAttributes => s.getRequest
                case _ => null
            }
        catch { case NonFatal(_) => null }

    /** The pipeline configs dataset resolution reads: the cached list
      * (`LineageService.pipelines()`), so a read does not read every config. */
    def configs(): Seq[ai.datris.model.PipelineConfig] = ai.datris.util.LineageService.pipelines()
}
