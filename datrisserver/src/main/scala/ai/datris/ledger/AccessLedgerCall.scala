package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisEnvironment, PipelineConfig}
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.context.request.{RequestContextHolder, ServletRequestAttributes}

import scala.util.control.NonFatal

/** How a read handler records its read (plans/stories/access-ledger-store-exact-reads.md,
  * Decision 5): wrap the store call in [[read]]. Every check that refuses a
  * request (missing parameter, scope refusal) stays before it, so a refusal
  * is never recorded. The handler's result, response body and status are
  * untouched, and nothing here throws into the handler: the read's own
  * exception is rethrown as it was. */
object AccessLedgerCall {

    /** Runs `body` (the store read). With the ledger not enabled: `body` and
      * nothing else (`access` is not even evaluated, so no config list is
      * read). Otherwise `access` is resolved first on the request thread
      * (a throw there becomes [[AccessLedgerRoutes.unresolved]]), then:
      *   - `body` returns: one `success` record of `complete(access, result)`
      *     (the row count, or for find the hits' datasets) with the duration;
      *   - `body` throws after the utility signalled [[StoreTouch.reached]]:
      *     one `failure` record of `access`. A throw before that signal (a
      *     refusal the utility makes without touching the store: validation,
      *     an unknown pipeline, a missing secret, the embedding call) or after
      *     [[StoreTouch.refused]] is not a read and is not recorded.
      * Either way the exception is rethrown unchanged. */
    def read[T](request: HttpServletRequest, access: => ResolvedAccess)(complete: (ResolvedAccess, T) => ResolvedAccess)(body: => T): T = {
        if (request == null || !AccessLedger.enabled) return body
        val resolved =
            try Option(access).getOrElse(AccessLedgerRoutes.unresolved())
            catch { case NonFatal(_) => AccessLedgerRoutes.unresolved() }
        val t0 = System.nanoTime()
        def ms: Option[Long] = Some((System.nanoTime() - t0) / 1000000L)
        val reached = Array(false)
        val result =
            try StoreTouch.watching(reached)(body)
            catch {
                case NonFatal(e) =>
                    if (reached(0)) AccessLedger.record(request, resolved, "failure", ms)
                    throw e
            }
        val done =
            try Option(complete(resolved, result)).getOrElse(resolved)
            catch { case NonFatal(_) => resolved }
        AccessLedger.record(request, done, "success", ms)
        result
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

    // ------------------------------------------------------------ config list

    /** The pipeline configs dataset resolution reads: a pipelines-only cached
      * list per environment ([[PipelineListCache]]), so a read does not read
      * every config and a read error is never cached as "no pipelines". */
    private[datris] val pipelineLists = new PipelineListCache(table => ai.datris.util.PipelineConfigIO.readAll(table))

    /** Test seam: when set, the config list is read through it on every call
      * (no cache is filled); a throw is a list that could not be read. */
    @volatile private[datris] var configListOverride: String => Seq[PipelineConfig] = null

    private def configs(satisfied: Seq[PipelineConfig] => Boolean): Either[String, Seq[PipelineConfig]] = {
        val table = DatrisEnvironment.current.pipelineTableName
        val o = configListOverride
        if (o != null)
            try Right(Option(o(table)).getOrElse(Nil).filter(_ != null))
            catch { case NonFatal(e) => Left(e.getClass.getSimpleName) }
        else pipelineLists.get(table, satisfied)
    }

    /** A route that names `pipeline`: `f` on the config list (re-read when it
      * does not name the pipeline and is a few seconds old); unresolved
      * ([[AccessLedgerRoutes.ConfigListUnreadable]]) when the list cannot be read. */
    def forPipeline(pipeline: String)(f: Seq[PipelineConfig] => ResolvedAccess): ResolvedAccess =
        configs(_.exists(c => c.name == pipeline)) match {
            case Right(c) => f(c)
            case Left(_) => AccessLedgerRoutes.configListUnreadable(AccessLedgerRoutes.Rows, Option(pipeline))
        }

    /** `POST /search/{store}`: [[AccessLedgerRoutes.search]] on the config
      * list (re-read when no pipeline names the container and it is a few
      * seconds old); unresolved when the list cannot be read. */
    def forSearch(store: String, container: String, schema: Option[String]): ResolvedAccess =
        configs(c => ai.datris.util.VectorSearchRegistry.pipelinesForContainer(store, container, c, schema).nonEmpty) match {
            case Right(c) => AccessLedgerRoutes.search(store, container, schema, c)
            case Left(_) => AccessLedgerRoutes.configListUnreadable(AccessLedgerRoutes.Search, None)
        }
}
