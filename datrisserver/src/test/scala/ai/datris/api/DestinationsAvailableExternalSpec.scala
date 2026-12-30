package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

/** `GET /destinations/available`: which external destinations the Platform
  * secrets make usable. Placeholder values only. */
class DestinationsAvailableExternalSpec extends AnyFunSuite {

    private def names(secrets: Map[String, String]*): Seq[String] =
        HealthCheckAPIController.externalDestinations(secrets.map(_.asJava))

    test("neo4j is listed only when a secret holds a Bolt uri") {
        assert(names().isEmpty)
        assert(names(Map("uri" -> "bolt://graph.example.com:7687")) == Seq("neo4j"), "no login is needed")
        assert(names(Map("uri" -> "neo4j+s://x.example.com", "user" -> "u", "password" -> "p")) == Seq("neo4j"))
        assert(names(Map("uri" -> "https://graph.example.com"), Map("user" -> "u", "password" -> "p"), Map("apiKey" -> "k")).isEmpty)
    }

    test("the other external destinations are listed as before, in the same order, neo4j last") {
        val snowflake = Map("account" -> "a", "user" -> "u", "password" -> "p")
        val databricks = Map("host" -> "h", "token" -> "t")
        val sqlserver = Map("host" -> "h", "user" -> "u", "password" -> "p")
        assert(names(snowflake) == Seq("snowflake"))
        assert(names(databricks) == Seq("databricks"))
        assert(names(sqlserver) == Seq("sqlserver"))
        assert(names(Map("uri" -> "bolt://h"), sqlserver, databricks, snowflake) == Seq("snowflake", "databricks", "sqlserver", "neo4j"))
    }
}
