package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisException, GraphConfig}
import org.neo4j.driver.AuthTokens
import org.neo4j.driver.exceptions._
import org.scalatest.funsuite.AnyFunSuite

/** Story: Neo4j graph destination, write path (plans/stories/neo4j-destination.md),
  * Step 5: connection failures as text naming the secret and the fix. */
class Neo4jConnectionUtilSpec extends AnyFunSuite {

    private def text(e: Throwable, uri: String = "bolt://graph.example.com:7687", database: Option[String] = None): Option[String] =
        Neo4jConnectionUtil.connectError(e, "graphdb", uri, database).map { d =>
            assert(d.getCause eq e)
            assert(d.getMessage.contains("graphdb") && d.getMessage.contains(e.getMessage), d.getMessage)
            d.getMessage
        }

    test("a rejected login names the secret's user and password") {
        for (
            e <- Seq(
                new AuthenticationException("Neo.ClientError.Security.Unauthorized", "The client is unauthorized"),
                new ClientException("Neo.ClientError.Security.AuthenticationRateLimit", "too many attempts")
            )
        ) assert(text(e).exists(m => m.contains("'user'") && m.contains("'password'")), text(e))
    }

    test("an unreachable server and a TLS failure name the secret's uri") {
        for (
            e <- Seq(
                new ServiceUnavailableException("Unable to connect"),
                new SecurityException("Failed to establish secured connection", new RuntimeException("PKIX"))
            )
        ) assert(text(e).exists(_.contains("'uri'")), text(e))
    }

    test("an unknown database names it and the config field, whichever driver exception carries the code") {
        val code = "Neo.ClientError.Database.DatabaseNotFound"
        for (e <- Seq(new ClientException(code, "not found"), new FatalDiscoveryException(code, "not found")))
            assert(text(e, database = Some("sales")).exists(m => m.contains("'sales'") && m.contains("destination.graph.database")), text(e))
    }

    test("a missing write right is named; any other failure is left as it is") {
        assert(text(new ClientException("Neo.ClientError.Security.Forbidden", "Write not allowed")).exists(_.contains("right to write")))
        assert(text(new ClientException("Neo.ClientError.Schema.ConstraintValidationFailed", "exists")).isEmpty)
        assert(text(new DatrisException("Row 1")).isEmpty)
    }

    // ---- a password inside the uri (undocumented, but nothing stops it) ----

    /** Everything a log, status line or stack trace can print of `e`. */
    private def printed(e: Throwable): String = com.google.common.base.Throwables.getStackTraceAsString(e) + ErrorText.messageChain(e)

    // Every "pw" piece is placeholder text. The last ones are uris the driver
    // accepts, or refuses without a password in them.
    private val urisWithPassword = Seq(
        "bolt://u:placeholder-pw@h:x",
        "bolt://u:placeholder pw@h:7687",
        "bolt://u:placeholder/pw@h:7687",
        "bolt://u:placeholder@pw@h:7687",
        "bolt://u:placeholder-pw@my_host:7687",
        "bolt://h:7687?password=placeholder-pw",
        "neo4j://h:7687?password=placeholder-pw",
        "neo4j://u:placeholder-pw@h:7687"
    )
    private def hidesPassword(s: String, clue: String): Unit = assert(!s.contains("placeholder") && !s.contains("pw@"), clue + " -> " + s)

    test("a uri the driver refuses is reported without quoting it, in the text, the cause chain or the stack trace") {
        val refused = urisWithPassword.filterNot(_.startsWith("neo4j://")) :+ "bolt://my_host:7687"
        for (uri <- refused) {
            val e = intercept[DatrisException](Neo4jConnectionUtil.openDriver("graphdb", uri, AuthTokens.none(), None).close())
            assert(e.getMessage.contains("graphdb") && e.getMessage.contains("'uri'"), e.getMessage)
            assert(e.getCause == null, uri)
            hidesPassword(printed(e), uri)
        }
    }

    test("the uri is shown as it is only when it holds a host and port; otherwise its scheme alone") {
        for (uri <- Seq("bolt://graph.example.com:7687", "neo4j+s://x.databases.neo4j.io", "bolt://10.0.0.5", "bolt+ssc://[::1]:7687", "bolt://my_host:7687/"))
            assert(Neo4jConnectionUtil.displayUri(uri) == uri)
        for (uri <- urisWithPassword) assert(Neo4jConnectionUtil.displayUri(uri) == uri.takeWhile(_ != ':') + "://***", uri)
    }

    test("no connection failure passes on a uri with a password in it, whichever exception quotes it") {
        for (uri <- urisWithPassword) {
            val quoting = "failed for `" + uri + "`"
            val failures = Seq(
                new AuthenticationException("Neo.ClientError.Security.Unauthorized", quoting),
                new ClientException("Neo.ClientError.Security.Forbidden", quoting),
                new ClientException("Neo.ClientError.Security.CredentialsExpired", quoting),
                new ClientException("Neo.ClientError.Database.DatabaseNotFound", quoting),
                new SecurityException("TLS", new RuntimeException(quoting)),
                new ServiceUnavailableException("down", new RuntimeException("wrapped", new RuntimeException(quoting))),
                new SessionExpiredException(quoting),
                new IllegalArgumentException(quoting),
                new Neo4jException("other", new RuntimeException(quoting))
            )
            for (e <- failures) {
                val d = Neo4jConnectionUtil.connectError(e, "graphdb", uri, None).getOrElse(fail("passed on as it is: " + e))
                hidesPassword(printed(d), e.getClass.getSimpleName + " " + uri)
            }
            // One that does not quote it keeps the driver's message, and still hides the uri.
            hidesPassword(printed(Neo4jConnectionUtil.connectError(new ServiceUnavailableException("down"), "graphdb", uri, None).get), uri)
        }
    }

    test("an IllegalArgumentException raised during the load is not blamed on the secret's uri") {
        assert(text(new IllegalArgumentException("bad argument in the load")).isEmpty)
    }

    test("a blank database is the server's default") {
        def of(d: String) = Neo4jConnectionUtil.databaseOf(GraphConfig("s", d, "L", null, relationships = null))
        assert(of(null).isEmpty && of(" ").isEmpty && of(" sales ").contains("sales"))
    }
}
