package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisException, GraphConfig}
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

    test("an unreachable server, a TLS failure and an unusable uri name the secret's uri") {
        for (
            e <- Seq(
                new ServiceUnavailableException("Unable to connect"),
                new SecurityException("Failed to establish secured connection", new RuntimeException("PKIX")),
                new IllegalArgumentException("Invalid address format")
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

    test("a password inside the uri is masked") {
        val m = text(new ServiceUnavailableException("down"), uri = "bolt://u:placeholder-pw@h:7687").get
        assert(!m.contains("placeholder-pw"), m)
    }

    test("a blank database is the server's default") {
        def of(d: String) = Neo4jConnectionUtil.databaseOf(GraphConfig("s", d, "L", null, relationships = null))
        assert(of(null).isEmpty && of(" ").isEmpty && of(" sales ").contains("sales"))
    }
}
