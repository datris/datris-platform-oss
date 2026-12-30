package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.DatrisException
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

/** Story: Neo4j graph destination, write path (plans/stories/neo4j-destination.md),
  * Acceptance bullet 2 and Step 4.
  *
  * API the story names:
  *   - `CredentialResolver.hasGraphCredentials(fields: java.util.Map[String, String]): Boolean`
  *   - `CredentialResolver.resolveGraph(secretName: String): ResolvedGraphCredentials`
  *   - `ResolvedGraphCredentials(uri: String, user: Option[String], password: Option[String])`
  *
  * `resolveGraph` reads Vault, which a unit spec cannot reach, so the spec
  * pins the pure half, as [[SqlServerCredentialsSpec]] does for SQL Server
  * (resolveGraph = Vault read + this):
  *
  * {{{
  * object CredentialResolver {
  *     def resolveGraphFromSecret(secretName: String, secret: java.util.Map[String, String]): ResolvedGraphCredentials
  * }
  * }}}
  *
  * Every value here is a placeholder; none is a credential. */
class GraphCredentialsSpec extends AnyFunSuite {

    private def m(kv: (String, String)*): java.util.Map[String, String] =
        new java.util.HashMap[String, String](kv.toMap.asJava)

    private val Schemes = Seq("bolt", "bolt+s", "bolt+ssc", "neo4j", "neo4j+s", "neo4j+ssc")
    private val Uri = "bolt://graph.example.com:7687"
    private val Password = "placeholder-pw"

    private def resolve(kv: (String, String)*): ResolvedGraphCredentials = CredentialResolver.resolveGraphFromSecret("graphdb", m(kv: _*))

    private def refused(kv: (String, String)*): String = {
        val e = intercept[DatrisException](resolve(kv: _*))
        assert(e.getMessage.contains("graphdb"), "the secret is named: " + e.getMessage)
        assert(!e.getMessage.contains(Password), "the password is never in the text: " + e.getMessage)
        e.getMessage
    }

    test("each of the six Bolt schemes is accepted") {
        for (s <- Schemes) {
            val uri = s + "://graph.example.com:7687"
            assert(CredentialResolver.hasGraphCredentials(m("uri" -> uri, "user" -> "loader", "password" -> Password)), uri)
            val c = resolve("uri" -> uri, "user" -> "loader", "password" -> Password)
            assert(c.uri == uri && c.user.contains("loader") && c.password.contains(Password), uri)
        }
    }

    test("http:// and any other scheme is not accepted, and the refusal names the uri field") {
        for (
            uri <- Seq(
                "http://graph.example.com:7474",
                "https://graph.example.com",
                "mongodb://h/db",
                "jdbc:neo4j:bolt://h",
                "graph.example.com:7687",
                "boltx://h"
            )
        ) {
            assert(!CredentialResolver.hasGraphCredentials(m("uri" -> uri, "user" -> "loader", "password" -> Password)), uri)
            assert(refused("uri" -> uri, "user" -> "loader", "password" -> Password).contains("uri"), uri)
        }
    }

    test("a missing or blank uri is not accepted, and the refusal names the uri field") {
        val base = Seq("user" -> "loader", "password" -> Password)
        for (fields <- Seq(base, base :+ ("uri" -> ""), base :+ ("uri" -> "  "))) {
            assert(!CredentialResolver.hasGraphCredentials(m(fields: _*)), fields.map(_._1).toString)
            assert(refused(fields: _*).contains("'uri'"))
        }
        assert(!CredentialResolver.hasGraphCredentials(m()))
        // Other destinations' secrets are not graph secrets.
        assert(!CredentialResolver.hasGraphCredentials(m("host" -> "sql.example.com", "user" -> "u", "password" -> Password)))
        assert(!CredentialResolver.hasGraphCredentials(m("account" -> "xy12345", "user" -> "u", "password" -> Password)))
    }

    test("user without password is rejected naming password; password without user is rejected naming user") {
        assert(refused("uri" -> Uri, "user" -> "loader").contains("'password'"))
        assert(refused("uri" -> Uri, "user" -> "loader", "password" -> " ").contains("'password'"))
        assert(refused("uri" -> Uri, "password" -> Password).contains("'user'"))
    }

    test("a no-auth secret (uri only) resolves with neither user nor password") {
        assert(CredentialResolver.hasGraphCredentials(m("uri" -> Uri)))
        assert(resolve("uri" -> Uri) == ResolvedGraphCredentials(Uri, None, None))
        assert(resolve("uri" -> Uri, "user" -> "", "password" -> "") == ResolvedGraphCredentials(Uri, None, None), "blank fields are absent fields")
    }

    test("the documented aliases resolve") {
        assert(resolve("url" -> Uri, "username" -> "loader", "password" -> Password) == ResolvedGraphCredentials(Uri, Some("loader"), Some(Password)))
        val env = Seq("NEO4J_URI" -> Uri, "NEO4J_USER" -> "loader", "NEO4J_PASSWORD" -> Password)
        assert(CredentialResolver.hasGraphCredentials(m(env: _*)))
        assert(resolve(env: _*) == ResolvedGraphCredentials(Uri, Some("loader"), Some(Password)))
    }

    test("a uri with a login, a path or a parameter in it is refused without quoting it, and such a secret is not graph credentials") {
        val after = Seq(
            "someuser:placeholder-pw@h:7687",
            "someuser:12/placeholder-pw@h:7687",
            "someuser:12?placeholder-pw@h:7687",
            "someuser:12#placeholder-pw@h:7687",
            "someuser:12/placeholder-pw%40h:7687",
            "someuser:placeholder pw@h:7687",
            "someuser:placeholder@pw@h:7687",
            "placeholder-pw@h",
            "h:7687?password=placeholder-pw",
            "h:7687?policy=eu&password=placeholder-pw",
            "h:7687?policy=placeholder:pw@h",
            "h:7687/placeholder-pw",
            "h:7687#placeholder-pw",
            "h:placeholder-pw"
        )
        for (s <- Schemes; uri <- after.map(s + "://" + _)) {
            for (login <- Seq(Nil, Seq("user" -> "loader", "password" -> Password))) {
                val fields = ("uri" -> uri) +: login
                assert(!CredentialResolver.hasGraphCredentials(m(fields: _*)), uri)
                val text = refused(fields: _*)
                assert(text.contains("'uri'") && text.contains("'user'") && text.contains("'password'"), text)
                assert(!text.contains("placeholder") && !text.contains("someuser") && !text.contains(":12"), uri + " -> " + text)
            }
        }
    }

    test("a uri that is only an address is accepted; a routing policy only with a neo4j scheme") {
        val plain = Seq("h", "h:7687", "h:7687/", "10.0.0.5:7687", "[::1]:7687", "my-host.example.com")
        val accepted = Schemes.flatMap(s => plain.map(s + "://" + _)) ++ Schemes.filter(_.startsWith("neo4j")).map(_ + "://h:7687?policy=eu-west_1")
        for (uri <- accepted) {
            assert(CredentialResolver.hasGraphCredentials(m("uri" -> uri)), uri)
            assert(resolve("uri" -> uri).uri == uri)
        }
        assert(refused("uri" -> "bolt://h:7687?policy=eu").contains("'uri'"))
    }

    test("resolveGraph without a secret name points at Configuration → Secrets → Platform") {
        for (name <- Seq(null, "", "  ")) {
            val e = intercept[DatrisException](CredentialResolver.resolveGraph(name))
            assert(e.getMessage.contains("Configuration → Secrets → Platform"), e.getMessage)
        }
    }
}
