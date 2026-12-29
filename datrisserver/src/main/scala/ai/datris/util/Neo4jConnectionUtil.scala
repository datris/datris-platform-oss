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
import org.neo4j.driver.{AuthTokens, Config, Driver, GraphDatabase, Logging, Session, SessionConfig}
import org.slf4j.{Logger, LoggerFactory}

import java.util.concurrent.TimeUnit
import scala.util.Try

/** Opens Bolt sessions on the graph database a pipeline's `destination.graph`
  * points at. The user name and password travel as an auth token, never in the
  * URI, and are never logged. */
object Neo4jConnectionUtil {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    /** Connection timeout when the caller gives none. */
    val DefaultConnectTimeoutSeconds = 30

    /** Resolve `graph.credentialsSecret`, open a session on `graph.database`
      * (blank: the server's default, and no database is named, which servers
      * without named databases need), run `f`, and close the session and the
      * driver. `timeoutSeconds` bounds connecting and how long a failed
      * transaction is retried (None: 30 seconds to connect, driver defaults
      * otherwise). `onInfo` mirrors progress into the caller's status log.
      * Connection failures, here or while `f` runs, are thrown as
      * [[connectError]] text. */
    def withSession[T](graph: GraphConfig, timeoutSeconds: Option[Int] = None, onInfo: String => Unit = _ => ())(f: Session => T): T = {
        val creds = CredentialResolver.resolveGraph(graph.credentialsSecret)
        val database = databaseOf(graph)
        val where = LogRedactUtil.redactJdbcUrl(creds.uri) + database.map(", database " + _).getOrElse("")
        logger.info("Graph database: " + where)
        onInfo("Connecting to " + where)

        val auth = (creds.user, creds.password) match {
            case (Some(user), Some(password)) => AuthTokens.basic(user, password)
            case _ => AuthTokens.none()
        }
        var driver: Driver = null
        var session: Session = null
        try {
            driver = GraphDatabase.driver(creds.uri, auth, driverConfig(timeoutSeconds))
            driver.verifyConnectivity()
            session = driver.session(database.map(SessionConfig.forDatabase).getOrElse(SessionConfig.defaultConfig()))
            // verifyConnectivity does not open the named database: a wrong name shows here, before the load starts.
            session.run("RETURN 1").consume()
            onInfo("Graph database connection acquired")
            f(session)
        } catch {
            case e: Exception => throw connectError(e, graph.credentialsSecret, creds.uri, database).getOrElse(e)
        } finally {
            if (session != null) Try(session.close())
            if (driver != null) Try(driver.close())
        }
    }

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
      * own message after it. None for a failure that is not about connecting:
      * it is thrown as it is. */
    private[util] def connectError(e: Throwable, secretName: String, uri: String, database: Option[String]): Option[DatrisException] = {
        val at = "at " + LogRedactUtil.redactJdbcUrl(uri) + " (credentialsSecret '" + secretName + "')"
        val code = e match {
            case n: Neo4jException => Option(n.code()).getOrElse("")
            case _ => ""
        }
        val text = e match {
            case _: DatrisException => None
            case _ if code.endsWith(".DatabaseNotFound") =>
                Some(
                    "The graph database " + at + " has no database '" + database.getOrElse("") +
                        "'. Correct 'destination.graph.database', or leave it blank for the server's default database (Neo4j Community has a single one)."
                )
            case _ if code == "Neo.ClientError.Security.Forbidden" =>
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
            case _: ServiceUnavailableException | _: SessionExpiredException | _: DiscoveryException =>
                Some(
                    "Cannot reach the graph database " + at + ". Check the secret's 'uri': the host and Bolt port (7687 by default) must be reachable from " +
                        "the Datris server, a server with TLS needs a '+s' or '+ssc' scheme, and a single server without routing needs a 'bolt' scheme."
                )
            case _: IllegalArgumentException =>
                Some("The graph credentialsSecret '" + secretName + "' has a 'uri' the driver cannot use. Correct it on Configuration → Secrets → Platform.")
            case _ => None
        }
        text.map { t =>
            val out = new DatrisException(t + " Driver error: " + Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
            out.initCause(e)
            out
        }
    }
}
