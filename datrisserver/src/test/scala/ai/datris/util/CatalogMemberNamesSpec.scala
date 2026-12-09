package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.QueryAPIController
import ai.datris.model.{PipelineConfig, TapConfig}
import ai.datris.policy.PolicyTargets
import ai.datris.testsupport.GlobalStateFixture
import org.scalatest.funsuite.AnyFunSuite

/** The production member listing the agent policy gate uses for catalog
  * operations (CatalogOps.memberNames through PolicyTargets.StoreLookups),
  * over in-memory listing and read functions
  * (plans/stories/pipeline-delete-policy-override-applies.md). */
class CatalogMemberNamesSpec extends AnyFunSuite with GlobalStateFixture {

    private def tap(name: String, catalog: String): TapConfig =
        TapConfig(name = name, description = "d", targetPipeline = null, catalog = catalog)
    private def pipeline(name: String, catalog: String): PipelineConfig = PipelineConfig(name = name, catalog = catalog)

    private val taps = Map(
        "tap_t" -> tap("tap_t", "cat_one"),
        "tap_other" -> tap("tap_other", "cat_two"),
        CatalogOps.Placeholder.name("cat_one") -> tap(CatalogOps.Placeholder.name("cat_one"), "cat_one")
    )
    private val pipelines = Map(
        "orders_x" -> pipeline("orders_x", "cat_one"),
        // named like the catalog, in another one
        "cat_one" -> pipeline("cat_one", "cat_two"),
        "orders_case" -> pipeline("orders_case", "Cat_One"),
        "orders_space" -> pipeline("orders_space", " cat_one")
    )

    private def names(
        catalog: String,
        readTap: String => TapConfig = taps.apply,
        readPipeline: String => PipelineConfig = pipelines.apply,
        tapNames: () => Seq[String] = () => taps.keys.toSeq,
        pipelineNames: () => Seq[String] = () => pipelines.keys.toSeq
    ): Option[Seq[(String, String)]] =
        CatalogOps.memberNamesFrom(catalog, tapNames, readTap, pipelineNames, readPipeline)

    test("members are matched by exact catalog value and tagged with their kind; a pipeline named like the catalog but outside it is no member") {
        assert(names("cat_one").map(_.toSet).contains(Set("tap" -> "tap_t", "pipeline" -> "orders_x")))
        assert(names("cat_two").map(_.toSet).contains(Set("tap" -> "tap_other", "pipeline" -> "cat_one")))
        assert(names("Cat_One").map(_.toSet).contains(Set("pipeline" -> "orders_case")))
        assert(names(" cat_one").map(_.toSet).contains(Set("pipeline" -> "orders_space")))
        assert(names("cat_none").contains(Nil))
    }

    test("an item gone between listing and read (null) is no member") {
        val gone = (n: String) => if (n == "orders_x") null else pipelines(n)
        assert(names("cat_one", readPipeline = gone).map(_.toSet).contains(Set("tap" -> "tap_t")))
    }

    test("any item whose read throws (transient or a document that does not parse) makes the whole listing unreadable") {
        val transient = (n: String) => if (n == "orders_x") throw new RuntimeException("mongo timeout") else pipelines(n)
        assert(names("cat_one", readPipeline = transient).isEmpty)
        // even an item that would not be a member of this catalog
        val badOther = (n: String) => if (n == "tap_other") throw new com.google.gson.JsonSyntaxException("bad doc") else taps(n)
        assert(names("cat_one", readTap = badOther).isEmpty)
        // a listing that throws
        assert(names("cat_one", tapNames = () => throw new RuntimeException("list failed")).isEmpty)
    }

    test("StoreLookups: a run token of no known run, or none, names no pipeline (in memory, no store read)") {
        assert(PolicyTargets.StoreLookups.pipelineOfRun("tok-no-such-run-" + System.nanoTime()).isEmpty)
        assert(PolicyTargets.StoreLookups.pipelineOfRun(null).isEmpty)
        assert(QueryAPIController.pipelineOfRun("tok-no-such-run").isEmpty)
    }
}
