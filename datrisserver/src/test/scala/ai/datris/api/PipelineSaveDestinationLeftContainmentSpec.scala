package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model._
import ai.datris.util.SharedDatasets
import org.scalatest.funsuite.AnyFunSuite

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
        assert(left(os(""), os("orders/v2")) == Nil, "the whole bucket contains every prefix")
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
    }
}
