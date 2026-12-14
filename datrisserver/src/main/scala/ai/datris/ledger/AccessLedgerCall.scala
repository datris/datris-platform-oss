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

    /** [[read]] for a route that runs caller SQL
      * (plans/stories/access-ledger-sql-tables.md, Decision 3): nothing about
      * the SQL is worked out before or while the read runs. With the ledger
      * not enabled (or no request): `body` and nothing else, `resolve` never
      * called. Otherwise the request's part of the record is taken on this
      * thread after `body` (and `complete`, for the row count) and the record
      * is completed later, off this thread: `resolve(sql)` on a parse thread
      * under the time bound (over it: unresolved / `parse-timeout`; a throw of
      * any kind: unresolved / `resolve-failed: <exception class>`), the SQL
      * kept only as its fingerprint. Exactly one record per read, `success`
      * or (the store reached, [[StoreTouch]]) `failure`, as [[read]]. `body`'s
      * result or exception is returned as it is, at once. Only the row count
      * is taken from `complete`.
      *
      * `fallback` (defaulted; story 3 review round 2): what the route knows
      * on the request thread, the named pipeline at least. Every unresolved
      * record of this read that is not the resolver's own answer (too-long,
      * parse-timeout, parse-busy, resolve-failed, expired at shutdown) is built
      * from it, and an answer without a pipeline takes its pipeline, so a
      * pipeline-bound read is always found by its pipeline. */
    def readSql[T](request: HttpServletRequest, sql: String, resolve: String => ResolvedAccess, fallback: ResolvedAccess = null)(
        complete: (ResolvedAccess, T) => ResolvedAccess
    )(body: => T): T = {
        if (request == null || !AccessLedger.enabled) return body
        val t0 = System.nanoTime()
        def ms: Option[Long] = Some((System.nanoTime() - t0) / 1000000L)
        val reached = Array(false)
        val result =
            try StoreTouch.watching(reached)(body)
            catch {
                case NonFatal(e) =>
                    if (reached(0)) AccessLedger.recordSql(request, sql, resolve, None, "failure", ms, fallback)
                    throw e
            }
        val rowCount =
            try Option(complete(AccessLedgerRoutes.unresolved(), result)).flatMap(_.rowCount)
            catch { case NonFatal(_) => None }
        AccessLedger.recordSql(request, sql, resolve, rowCount, "success", ms, fallback)
        result
    }

    /** The `fallback` of a pipeline-bound caller-SQL read: the pipeline it
      * names, and its catalog when the config list is already held in memory
      * (never a store read on the request thread; with no list held the
      * catalog is left empty). */
    def pipelineFallback(pipeline: String): ResolvedAccess = {
        val name = Option(pipeline).map(_.trim).filter(_.nonEmpty)
        val catalog = name.flatMap { n =>
            val held =
                try {
                    val o = configListOverride
                    if (o != null) Option(o(DatrisEnvironment.current.pipelineTableName)).map(_.filter(_ != null))
                    else pipelineLists.peek(DatrisEnvironment.current.pipelineTableName)
                } catch { case NonFatal(_) => None }
            held.flatMap(_.find(_.name == n)).flatMap(c => Option(c.catalog)).map(_.trim).filter(_.nonEmpty)
        }
        ResolvedAccess(AccessLedgerRoutes.Rows, Nil, pipeline = name, catalog = catalog)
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

    /** A route that names no pipeline (caller SQL on `/query/postgres` and
      * `/query/natural`, a MongoDB collection): `f` on the config list;
      * unresolved ([[AccessLedgerRoutes.ConfigListUnreadable]]) when it
      * cannot be read. */
    def forConfigs(f: Seq[PipelineConfig] => ResolvedAccess): ResolvedAccess =
        configs(_ => true) match {
            case Right(c) => f(c)
            case Left(_) => AccessLedgerRoutes.configListUnreadable(AccessLedgerRoutes.Rows, None)
        }

    /** The key inputs a Postgres table match needs: the pgvector secret's
      * database, read only when a pgvector pipeline is among `configs`
      * (unknown, the over-matching direction, when it cannot be read). Runs
      * on the resolver thread, never on the request thread. */
    def postgresDatasetEnv(configs: Seq[PipelineConfig]): ai.datris.util.SharedDatasets.Env = {
        val anyPgvector = Option(configs).getOrElse(Nil).exists(c => c != null && c.destination != null && c.destination.pgvector != null)
        val pgvectorDatabase =
            if (!anyPgvector) None
            else
                scala.util
                    .Try(DatrisEnvironment.current.pgvectorSecretName)
                    .toOption
                    .filter(_ != null)
                    .flatMap(name => scala.util.Try(ai.datris.util.SecretsUtil.getSecretMap(name)).toOption.flatten)
                    .flatMap(m => Option(m.get("jdbcUrl")))
                    .flatMap(ai.datris.util.SharedDatasets.databaseOfJdbcUrl)
        ai.datris.util.SharedDatasets.Env("", pgvectorDatabase)
    }
}
