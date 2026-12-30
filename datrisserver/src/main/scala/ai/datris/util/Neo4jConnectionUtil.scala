package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisException, GraphConfig}
import org.neo4j.driver.exceptions.{
    AuthenticationException,
    DiscoveryException,
    Neo4jException,
    ServiceUnavailableException,
    SessionExpiredException,
    SecurityException => DriverSecurityException
}
import org.neo4j.driver.{
    AuthToken,
    AuthTokens,
    Config,
    Driver,
    GraphDatabase,
    Logging,
    Session,
    SessionConfig,
    TransactionCallback,
    TransactionConfig,
    TransactionContext
}
import org.slf4j.{Logger, LoggerFactory}

import java.net.UnknownHostException
import java.time.Duration
import java.util.concurrent.TimeUnit
import scala.util.Try

/** Opens Bolt sessions on the graph database a pipeline's `destination.graph`
  * points at. The user name and password travel as an auth token, never in the
  * URI, and are never logged. */
object Neo4jConnectionUtil {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    /** Connection timeout when the caller gives none. */
    val DefaultConnectTimeoutSeconds = 30

    /** A [[connectError]] failure while `f` ran on an open session: statements
      * may already have been sent, and earlier transactions committed. */
    class SessionFailure(message: String) extends DatrisException(message)

    /** Resolve `graph.credentialsSecret`, open a session on `graph.database`
      * (blank: the server's default, and no database is named, which servers
      * without named databases need), run `f`, and close the session and the
      * driver. `timeoutSeconds` bounds connecting and how long a failed
      * transaction is retried (None: 30 seconds to connect, driver defaults
      * otherwise). `onInfo` mirrors progress into the caller's status log.
      * Every failure before `f` runs, and a lost connection while it runs, is
      * thrown as [[connectError]] text (a [[SessionFailure]] in the second case); a `uri` the driver refuses as
      * [[openDriver]]'s. Any other failure of `f` is thrown as it is. */
    def withSession[T](graph: GraphConfig, timeoutSeconds: Option[Int] = None, onInfo: String => Unit = _ => ())(f: Session => T): T =
        withSession(CredentialResolver.resolveGraph(graph.credentialsSecret), graph, timeoutSeconds, onInfo)(f)

    private[util] def withSession[T](creds: ResolvedGraphCredentials, graph: GraphConfig, timeoutSeconds: Option[Int], onInfo: String => Unit)(
        f: Session => T
    ): T = {
        val database = databaseOf(graph)
        val where = displayUri(creds.uri) + database.map(", database " + _).getOrElse("")
        logger.info("Graph database: " + where)
        onInfo("Connecting to " + where)

        val auth = (creds.user, creds.password) match {
            case (Some(user), Some(password)) => AuthTokens.basic(user, password)
            case _ => AuthTokens.none()
        }
        val driver = openDriver(graph.credentialsSecret, creds.uri, auth, timeoutSeconds)
        var session: Session = null
        var connected = false
        try {
            driver.verifyConnectivity()
            session = driver.session(database.map(SessionConfig.forDatabase).getOrElse(SessionConfig.defaultConfig()))
            // verifyConnectivity does not open the named database: a wrong name shows here, before the load starts.
            session.run("RETURN 1").consume()
            connected = true
            onInfo("Graph database connection acquired")
            f(session)
        } catch {
            case e: Exception => throw connectError(e, graph.credentialsSecret, creds.uri, database, connecting = !connected).getOrElse(e)
        } finally {
            if (session != null) Try(session.close())
            Try(driver.close())
        }
    }

    /** Delete the nodes of the label that carry `graph.ownerId`, one
      * [[GraphCypher.truncate]] batch per transaction until none is left, and
      * return how many. `timeoutSeconds` bounds each batch, not the whole:
      * the server stops a batch that outlasts it and undoes that batch, and the
      * batches before it stay deleted. */
    private[datris] def deleteOwned(session: Session, graph: GraphConfig, timeoutSeconds: Option[Int] = None): Long = {
        val statement = GraphCypher.truncate(graph)
        val batch: TransactionCallback[java.lang.Long] =
            (tx: TransactionContext) => java.lang.Long.valueOf(tx.run(statement, owner(graph)).single().get("deleted").asLong())
        var total = 0L
        var deleted = 0L
        do {
            deleted = (timeoutSeconds match {
                case Some(s) => session.executeWrite(batch, within(s))
                case None => session.executeWrite(batch)
            }).longValue
            total += deleted
        } while (deleted > 0)
        total
    }

    /** Whether the label holds a node this pipeline does not own
      * ([[GraphCypher.foreignNode]]). */
    private[datris] def holdsForeignNode(session: Session, graph: GraphConfig, timeoutSeconds: Int): Boolean =
        session.run(GraphCypher.foreignNode(graph), owner(graph), within(timeoutSeconds)).hasNext

    private def owner(graph: GraphConfig): java.util.Map[String, AnyRef] = java.util.Collections.singletonMap("owner", graph.ownerId)

    private def within(seconds: Int): TransactionConfig = TransactionConfig.builder().withTimeout(Duration.ofSeconds(seconds.toLong)).build()

    /** The driver for `uri`; opens no connection. The driver refuses a
      * malformed uri with a message (and a cause) that quotes it whole, and a
      * uri can hold a password, so neither is passed on. */
    private[util] def openDriver(secretName: String, uri: String, auth: AuthToken, timeoutSeconds: Option[Int]): Driver =
        try GraphDatabase.driver(uri, auth, driverConfig(timeoutSeconds))
        catch {
            case _: Exception =>
                throw new DatrisException(
                    "The graph credentialsSecret '" + secretName + "' has a 'uri' the driver cannot use. It must be a scheme, a host name (no underscore) and " +
                        "an optional port, such as bolt://graph.example.com:7687, with the login in 'user' and 'password'. " +
                        "Correct it on Configuration → Secrets → Platform."
                )
        }

    private val PlainUri = "[a-z0-9+]+://" + CredentialResolver.GraphHostPort

    /** `uri` for a log line, status or error: as it is when it holds a host and
      * port only, else its scheme alone. An allow-list, because a password in a
      * uri may hold any character and a pattern that masks it can miss. */
    private[util] def displayUri(uri: String): String = if (uri.matches(PlainUri)) uri else uri.takeWhile(_ != ':') + "://***"

    private def causes(e: Throwable): Seq[Throwable] = Iterator.iterate(e)(_.getCause).takeWhile(_ != null).take(20).toList

    /** `e`, its causes and what they suppress: on the routing schemes the driver
      * keeps the reason each server failed only as a suppressed exception. */
    private def related(e: Throwable, depth: Int = 0): Seq[Throwable] =
        causes(e).flatMap(c => c +: (if (depth < 5) c.getSuppressed.toSeq.flatMap(related(_, depth + 1)) else Nil))

    /** True when `e` or a failure it carries quotes `uri` and `uri` holds more
      * than [[displayUri]] shows. */
    private def quotesHiddenUri(e: Throwable, uri: String): Boolean =
        displayUri(uri) != uri && related(e).exists(c => c.getMessage != null && c.getMessage.contains(uri))

    /** The configured database name; None for the server's default. */
    def databaseOf(graph: GraphConfig): Option[String] = Option(graph.database).map(_.trim).filter(_.nonEmpty)

    private def driverConfig(timeoutSeconds: Option[Int]): Config = {
        val builder = Config.builder()
            .withLogging(Logging.slf4j())
            .withUserAgent("Datris")
            .withConnectionTimeout(timeoutSeconds.getOrElse(DefaultConnectTimeoutSeconds).toLong, TimeUnit.SECONDS)
        timeoutSeconds.foreach { s =>
            builder.withConnectionAcquisitionTimeout(s.toLong, TimeUnit.SECONDS)
            builder.withMaxTransactionRetryTime(s.toLong, TimeUnit.SECONDS)
        }
        builder.build()
    }

    /** A driver failure as text that names the secret and the fix, the driver's
      * own message after it. `connecting`: no load has started, so a failure of
      * any other kind is about the connection too. None for a failure that is
      * not about connecting, and for a DatrisException, whose text is Datris's
      * own and never holds the uri: it is thrown as it is. Any other failure
      * that quotes a uri with more than a host and port in it is replaced,
      * without its message or cause. So is a missing right, whose message
      * names the secret's user. */
    private[util] def connectError(
        e: Throwable,
        secretName: String,
        uri: String,
        database: Option[String],
        connecting: Boolean = false
    ): Option[DatrisException] = {
        val at = "at " + displayUri(uri) + " (credentialsSecret '" + secretName + "')"
        val code = e match {
            case n: Neo4jException => Option(n.code()).getOrElse("")
            case _ => ""
        }
        val forbidden = code == "Neo.ClientError.Security.Forbidden"
        val unknownHost = causes(e).collectFirst { case u: UnknownHostException => u }
        val answeredHttp = related(e).find(c => c.getMessage != null && c.getMessage.startsWith("Server responded HTTP"))
        val text = e match {
            case _: DatrisException => None
            case _ if code.endsWith(".DatabaseNotFound") =>
                Some(
                    "The graph database " + at + " has no database '" + database.getOrElse("") +
                        "'. Correct 'destination.graph.database', or leave it blank for the server's default database (Neo4j Community has a single one)."
                )
            case _ if forbidden =>
                Some("The graph database " + at + " refused the operation: the secret's 'user' needs the right to write to the database.")
            case _: AuthenticationException =>
                Some("The graph database " + at + " rejected the login. Check the secret's 'user' and 'password' on Configuration → Secrets → Platform.")
            case _ if code == "Neo.ClientError.Security.AuthenticationRateLimit" || code == "Neo.ClientError.Security.CredentialsExpired" =>
                Some("The graph database " + at + " refused the login. Check the secret's 'user' and 'password' on Configuration → Secrets → Platform.")
            case _: DriverSecurityException =>
                Some(
                    "Could not open a secure connection to the graph database " + at + ". Check that the secret's 'uri' scheme matches the server: " +
                        "'+s' needs a certificate this host trusts, '+ssc' accepts a self-signed one, and no suffix means no encryption."
                )
            case _: Neo4jException if unknownHost.isDefined =>
                Some("Cannot find the graph database " + at + ": the Datris server cannot resolve the host name. Check the host in the secret's 'uri'.")
            case _: Neo4jException if answeredHttp.isDefined =>
                Some(
                    "The server " + at + " answered with HTTP, not Bolt: the secret's 'uri' points at the HTTP port. " +
                        "Use the Bolt port, usually 7687 (7474 is the HTTP port)."
                )
            case _: ServiceUnavailableException | _: SessionExpiredException | _: DiscoveryException =>
                Some(
                    "Cannot reach the graph database " + at + ". Check the secret's 'uri': the host and Bolt port (7687 by default) must be reachable from " +
                        "the Datris server, a server with TLS needs a '+s' or '+ssc' scheme, and a single server without routing needs a 'bolt' scheme."
                )
            case _ if connecting =>
                Some(
                    "Could not open a connection to the graph database " + at + ". Check that the secret's 'uri' names the Bolt port (7687 by default) of a " +
                        "running Neo4j server."
                )
            case _ if quotesHiddenUri(e, uri) => Some("The graph database " + at + " failed.")
            case _ => None
        }
        def failure(t: String): DatrisException = if (connecting) new DatrisException(t) else new SessionFailure(t)
        if (forbidden || quotesHiddenUri(e, uri)) text.map(failure)
        else text.map { t =>
            // For these two the driver's own message can be as little as "Driver execution failed".
            val reason = unknownHost.map(u => "unknown host " + u.getMessage).orElse(answeredHttp.map(_.getMessage)).orElse(Option(e.getMessage))
            val out = failure(t + " Driver error: " + reason.getOrElse(e.getClass.getSimpleName))
            out.initCause(e)
            out
        }
    }
}
