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
    private[datris] val pipelineLists = new PipelineListCache(
        table => ai.datris.util.PipelineConfigIO.readAll(table),
        await = (f, waitMs) => {
            val o = listAwaitOverride
            if (o != null) o(f, waitMs) else PipelineListCache.awaitFor(f, waitMs)
        }
    )

    /** How long a caller waits for another caller's pipeline-list read when
      * no list is held (after a config change, or at start): a request thread
      * at most 250 ms (the ledger never adds noticeable latency to a read), a
      * resolver thread at most 2 s (inside the 5 s resolve bound). A wait that
      * runs out records `config-list-unreadable`, flagged (the named pipeline
      * still carried on pipeline-bound routes). */
    val RequestListWaitMs: Long = 250L
    val ResolverListWaitMs: Long = 2000L

    /** Test seam: when set, does every wait for another caller's list read
      * (given the read's answer and the wait's bound) instead of waiting. */
    @volatile private[datris] var listAwaitOverride: (
        java.util.concurrent.CompletableFuture[Either[String, Seq[PipelineConfig]]],
        Long
    ) => Option[Either[String, Seq[PipelineConfig]]] = null

    /** A pipeline config was saved or deleted through this server
      * (`PipelineConfigIO.write` / `delete`): the list held for `table` is
      * dropped and a read already in flight reads once more, so the next
      * record resolves on a fresh list. A no-op with the ledger off. */
    def pipelineConfigsChanged(table: String): Unit =
        if (AccessLedger.enabled) pipelineLists.invalidate(table)

    /** Test seam: when set, the config list is read through it on every call
      * (no cache is filled); a throw is a list that could not be read. */
    @volatile private[datris] var configListOverride: String => Seq[PipelineConfig] = null

    /** The config list, as a request thread waits for it ([[RequestListWaitMs]]). */
    private def configs(satisfied: Seq[PipelineConfig] => Boolean): Either[String, Seq[PipelineConfig]] =
        configsWaiting(RequestListWaitMs)(satisfied)

    /** The config list, as a resolver thread waits for it ([[ResolverListWaitMs]]). */
    private def resolverConfigs(satisfied: Seq[PipelineConfig] => Boolean): Either[String, Seq[PipelineConfig]] =
        configsWaiting(ResolverListWaitMs)(satisfied)

    private def configsWaiting(waitMs: Long)(satisfied: Seq[PipelineConfig] => Boolean): Either[String, Seq[PipelineConfig]] = {
        val table = DatrisEnvironment.current.pipelineTableName
        val o = configListOverride
        if (o != null)
            try Right(Option(o(table)).getOrElse(Nil).filter(_ != null))
            catch { case NonFatal(e) => Left(e.getClass.getSimpleName) }
        else pipelineLists.get(table, satisfied, waitMs)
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

    /** A route that names no pipeline (a MongoDB collection): `f` on the
      * config list; unresolved ([[AccessLedgerRoutes.ConfigListUnreadable]])
      * when it cannot be read. */
    def forConfigs(f: Seq[PipelineConfig] => ResolvedAccess): ResolvedAccess =
        configs(_ => true) match {
            case Right(c) => f(c)
            case Left(_) => AccessLedgerRoutes.configListUnreadable(AccessLedgerRoutes.Rows, None)
        }

    /** Caller SQL on `/query/postgres` and `/query/natural`: [[forConfigs]],
      * except that an answer naming a table no pipeline writes (not-datris)
      * takes the list's single-flight re-read when the list is a few seconds
      * old, and is resolved again on the fresh list, so a pipeline saved a
      * moment ago is seen (Docker E2E finding A3). Runs on the resolver
      * thread. At most one list read per refresh interval in total, however
      * many such records arrive ([[PipelineListCache]]). */
    def forCallerSql(f: Seq[PipelineConfig] => ResolvedAccess): ResolvedAccess =
        resolveUntilMatched(resolverConfigs, f, _ => true, AccessLedgerRoutes.configListUnreadable(AccessLedgerRoutes.Rows, None))

    /** Caller SQL on a warehouse route: [[forPipeline]], re-read as
      * [[forCallerSql]] says when a table the SQL reads matches no pipeline. */
    def forPipelineSql(pipeline: String)(f: Seq[PipelineConfig] => ResolvedAccess): ResolvedAccess =
        resolveUntilMatched(
            resolverConfigs,
            f,
            _.exists(c => c.name == pipeline),
            AccessLedgerRoutes.configListUnreadable(AccessLedgerRoutes.Rows, Option(pipeline))
        )

    /** Whether `a` names no table outside Datris (nothing a fresher list could match). */
    private[ledger] def allMatched(a: ResolvedAccess): Boolean =
        a == null || !a.datasets.exists(d => d.datasetId.isEmpty && d.resolution == ResolvedAccess.NotDatris)

    /** `f` on the list `get` answers, where the list counts as satisfying the
      * caller only when it satisfies `base` and `f`'s answer on it is
      * [[allMatched]]; `f` runs at most once per list `get` hands over. */
    private[ledger] def resolveUntilMatched(
        get: (Seq[PipelineConfig] => Boolean) => Either[String, Seq[PipelineConfig]],
        f: Seq[PipelineConfig] => ResolvedAccess,
        base: Seq[PipelineConfig] => Boolean,
        unreadable: => ResolvedAccess
    ): ResolvedAccess = {
        var memo: (Seq[PipelineConfig], ResolvedAccess) = null
        def on(c: Seq[PipelineConfig]): ResolvedAccess =
            if (memo != null && (memo._1 eq c)) memo._2
            else {
                val r = f(c)
                memo = (c, r)
                r
            }
        get(c => base(c) && allMatched(on(c))) match {
            case Right(c) => on(c)
            case Left(_) => unreadable
        }
    }

    // ------------------------------------------------------------ values from secrets

    /** The pgvector secret's database (None: the secret is absent or names
      * none), per environment and secret name ([[LedgerValueCache]]: 60 s,
      * never a read per record, never a wait on another caller's read). */
    private[datris] val pgvectorDatabases = new LedgerValueCache[Option[String]]()

    /** Test seam: when set, the pgvector secret is read through it (still cached). */
    @volatile private[datris] var pgvectorSecretReadOverride: String => scala.util.Try[Option[java.util.Map[String, String]]] = null

    private def readPgvectorDatabase(name: String): scala.util.Try[Option[String]] = {
        val o = pgvectorSecretReadOverride
        val m = if (o != null) o(name) else scala.util.Try(ai.datris.util.SecretsUtil).flatMap(_.tryGetSecretMap(name))
        m.map(_.flatMap(x => Option(x.get("jdbcUrl"))).flatMap(ai.datris.util.SharedDatasets.databaseOfJdbcUrl))
    }

    /** The PostgreSQL users `/query/postgres` and `/query/natural` may run as
      * (the platform secret's loading `username` and its `queryUsername`),
      * lower-cased: the `"$user"` entry of PostgreSQL's default search path
      * (review round 1, finding 3). Cached as [[pgvectorDatabases]]. */
    private[datris] val postgresLogins = new LedgerValueCache[Set[String]]()

    /** Test seam: when set, the Postgres logins are read through it (still cached). */
    @volatile private[datris] var postgresLoginReadOverride: String => scala.util.Try[Set[String]] = null

    private def readPostgresLogins(name: String): scala.util.Try[Set[String]] = {
        val o = postgresLoginReadOverride
        if (o != null) o(name)
        else
            // tryGetSecretMap: a failed read is a Failure without a stack trace in the log. An
            // absent secret, or one with no username, is not an answer: Unknown (the fallback rule).
            scala.util.Try(ai.datris.util.SecretsUtil).flatMap(_.tryGetSecretMap(name)).flatMap {
                case Some(m) =>
                    val users =
                        Seq(m.get("username"), m.get("queryUsername")).filter(u => u != null && u.trim.nonEmpty).map(_.toLowerCase(java.util.Locale.ROOT))
                    if (Option(m.get("username")).exists(_.trim.nonEmpty)) scala.util.Success(users.toSet)
                    else scala.util.Failure(new IllegalStateException("the Postgres secret has no username"))
                case None => scala.util.Failure(new IllegalStateException("the Postgres secret is absent"))
            }
    }

    private def isPostgresFamily(c: PipelineConfig): Boolean =
        c != null && c.destination != null && (c.destination.pgvector != null || (c.destination.database != null && c.destination.database.usePostgres))

    /** The logins for the Postgres routes' `schema-unknown` rule:
      * Known(users) or Unknown (not read yet, or the read failed with none
      * held). Looked up only when some Postgres or pgvector pipeline writes a
      * schema other than `public` (otherwise no rule can apply). Runs on the
      * resolver thread. */
    def postgresSearchPathUsers(configs: Seq[PipelineConfig]): LedgerValueCache.Lookup[Set[String]] = {
        val nonPublic = Option(configs).getOrElse(Nil).filter(isPostgresFamily).exists(c => DatasetResolver.postgresSchemaOf(c).exists(_ != "public"))
        if (!nonPublic) LedgerValueCache.Known(Set.empty)
        else
            scala.util.Try(DatrisEnvironment.current).toOption.filter(e => e != null && e.postgresSecretName != null) match {
                case Some(e) => postgresLogins.get(String.valueOf(e.environment) + "|" + e.postgresSecretName)(readPostgresLogins(e.postgresSecretName))
                case None => LedgerValueCache.Unknown
            }
    }

    /** The key inputs a Postgres table match needs: the pgvector secret's
      * database, looked up only when a pgvector pipeline is among `configs`,
      * from [[pgvectorDatabases]]. None when it is not known (not read yet,
      * unreadable, or absent): a pgvector match is then recorded unresolved
      * (`DatasetResolver.PgvectorDatabaseUnknown`), never exact. Runs on the
      * resolver thread, never on the request thread. */
    def postgresDatasetEnv(configs: Seq[PipelineConfig]): ai.datris.util.SharedDatasets.Env = {
        val anyPgvector = Option(configs).getOrElse(Nil).exists(c => c != null && c.destination != null && c.destination.pgvector != null)
        val pgvectorDatabase =
            if (!anyPgvector) None
            else
                scala.util
                    .Try(DatrisEnvironment.current)
                    .toOption
                    .filter(e => e != null && e.pgvectorSecretName != null)
                    .flatMap(e =>
                        pgvectorDatabases.get(String.valueOf(e.environment) + "|" + e.pgvectorSecretName)(readPgvectorDatabase(e.pgvectorSecretName)).toOption.flatten
                    )
        ai.datris.util.SharedDatasets.Env("", pgvectorDatabase)
    }
}
