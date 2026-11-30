package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import ai.datris.util.SharedDatasets
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

/** `PipelineAPIController.destinationsLeft` for object-store locations that
  * contain one another: a line only when the stored location is not inside
  * the candidate's (or another pipeline's) location. */
class PipelineSaveDestinationLeftContainmentSpec extends AnyFunSuite {
    private val env = SharedDatasets.Env(defaultBucket = "dev-data", tenantDatabase = None, pgvectorDatabase = None)

    private def os(prefix: String, name: String = "orders", bucket: String = null): PipelineConfig =
        PipelineConfig(
            name = name,
            destination = Destination(objectStore = ObjectStore(prefixKey = prefix, destinationBucketOverride = bucket)),
            catalog = "sales",
            createdByKeyLabel = "someone"
        )

    private def left(c: PipelineConfig, s: PipelineConfig, others: Seq[PipelineConfig] = Nil) =
        PipelineAPIController.destinationsLeft(c, s, others, env)

    private def line(label: String) = SharedDatasets.leftOnSaveMessage(label)

    test("moving up to a containing prefix leaves nothing; moving down into a sub-prefix leaves the old prefix") {
        assert(left(os("orders"), os("orders/v2")) == Nil, "orders contains orders/v2")
        assert(
            left(os(""), os("orders/v2")) == Seq(line("object-store prefix dev-data.orders/v2")),
            "an empty prefix is never removed by a delete, so it does not cover the old prefix"
        )
        assert(left(os(""), os("")) == Nil, "empty to empty is the same location")
        assert(left(os("orders/v2"), os("orders")) == Seq(line("object-store prefix dev-data.orders")))
        assert(left(os("orders/v3"), os("orders/v2")) == Seq(line("object-store prefix dev-data.orders/v2")), "sideways")
        assert(left(os("orders_v2"), os("orders")) == Seq(line("object-store prefix dev-data.orders")), "not a segment boundary")
        assert(left(os("orders", bucket = "other"), os("orders/v2")) == Seq(line("object-store prefix dev-data.orders/v2")), "other bucket")
    }

    test("another pipeline hides the line only when its location equals or contains the stored one") {
        assert(left(os("new"), os("orders/v2"), Seq(os("orders", name = "lake_writer"))) == Nil, "another pipeline writes a containing prefix")
        assert(left(os("new"), os("orders/v2"), Seq(os("orders/v2", name = "lake_writer"))) == Nil, "another pipeline writes the same prefix")
        assert(
            left(os("new"), os("orders"), Seq(os("orders/v2", name = "lake_writer"))) == Seq(line("object-store prefix dev-data.orders")),
            "another pipeline writes only a sub-prefix: the rest of the old prefix is left"
        )
        assert(
            left(os("new"), os("orders"), Seq(os("orders", name = "orders"))) == Seq(line("object-store prefix dev-data.orders")),
            "same name is not another"
        )
        assert(
            left(os("new"), os("orders"), Seq(os("", name = "lake_writer"))) == Seq(line("object-store prefix dev-data.orders")),
            "another pipeline with an empty prefix does not hide the line"
        )
    }

    private val pgEnv = env.copy(pgvectorDatabase = Some("datris"))
    private def cfg(d: Destination, name: String = "orders"): PipelineConfig =
        PipelineConfig(name = name, destination = d, catalog = "sales", createdByKeyLabel = "someone")
    private def pgvector(table: String): PipelineConfig =
        cfg(Destination(pgvector = PGVectorConfig(table, null, null, null, "e", "p")))
    private def pgTable(table: String, name: String = "orders"): PipelineConfig =
        cfg(Destination(database = Database(dbName = "datris", schema = "public", table = table, usePostgres = true)), name)

    test("a pgvector table a Postgres destination still writes is not left") {
        val l = (c: PipelineConfig, s: PipelineConfig, o: Seq[PipelineConfig]) => PipelineAPIController.destinationsLeft(c, s, o, pgEnv)
        assert(l(pgTable("docs"), pgvector("docs"), Nil) == Nil, "the candidate's Postgres destination is the same table")
        assert(l(pgvector("docs2"), pgvector("docs"), Seq(pgTable("docs", name = "pg_writer"))) == Nil, "another pipeline's Postgres destination")
        assert(l(pgvector("docs2"), pgvector("docs"), Seq(pgTable("other", name = "pg_writer"))) == Seq(line("pgvector table public.docs")))
        assert(l(pgTable("docs2"), pgvector("docs"), Nil) == Seq(line("pgvector table public.docs")), "another table")
    }

    test("an identical re-save of every kind yields no line") {
        val configs = Seq(
            cfg(Destination(kafka = Kafka(topic = "t", keyField = "id", overrideBootstrapServers = null))),
            cfg(Destination(activeMQ = ActiveMQ("q"))),
            cfg(Destination(qdrant = QdrantConfig("c", null, null, "e", "s"))),
            cfg(Destination(milvus = MilvusConfig("c", null, null, "e", "s"))),
            cfg(Destination(chroma = ChromaConfig("c", null, null, "e", "s"))),
            cfg(Destination(weaviate = WeaviateConfig("C", null, null, "e", "s"))),
            pgvector("docs"),
            pgTable("t"),
            os("orders")
        )
        configs.foreach(c => assert(left(c, c) == Nil, c.destination.toString))
        configs.foreach(c => assert(left(c.copy(), c) == Nil, c.destination.toString))
    }

    // partitionChangeNote and destinationsLeft are never both silent on a real change.
    private def part(prefix: String, cols: Seq[String], bucket: String = null): PipelineConfig =
        cfg(Destination(objectStore =
            ObjectStore(prefixKey = prefix, destinationBucketOverride = bucket, partitionBy = new java.util.ArrayList[String](cols.asJava))
        ))
    private def note(s: PipelineConfig, c: PipelineConfig) = PipelineAPIController.partitionChangeNote(s, c, Some("dev-data"))

    test("the default bucket named explicitly with a partitionBy edit gets the partition line") {
        val stored = part("orders", Seq("region"))
        val candidate = part("orders", Seq("year"), bucket = "dev-data")
        assert(note(stored, candidate).isDefined)
        assert(left(candidate, stored) == Nil)
    }

    test("a move up with a partitionBy edit gets the partition line; a move down, sideways or to another bucket the left line only") {
        val stored = part("orders/v2", Seq("region"))
        val up = part("orders", Seq("year"))
        assert(note(stored, up).isDefined, "old files are under the new prefix")
        assert(left(up, stored) == Nil)
        for (
            (c, what) <- Seq(
                part("orders/v2/x", Seq("year")) -> "down",
                part("orders/v3", Seq("year")) -> "sideways",
                part("orders/v2", Seq("year"), "other") -> "bucket"
            )
        ) {
            assert(note(stored, c).isEmpty, what)
            assert(left(c, stored) == Seq(line("object-store prefix dev-data.orders/v2")), what)
        }
    }
}
