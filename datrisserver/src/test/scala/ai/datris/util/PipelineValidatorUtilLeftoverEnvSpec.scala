package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisEnvironment, MongoDBConfig, TenantContext}
import ai.datris.testsupport.{GlobalStateSnapshot, NestedRun}
import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

/** Guard for plans/stories/server-tests-order-dependent.md (Acceptance 3):
  * the six PipelineValidatorUtilSpec tests that prove "validation got past a
  * rule" must not depend on what the environment is. On the v1.65.0 release
  * commit an earlier suite left an environment whose `pipelineTableName` is
  * null installed, the existing-pipeline lookup then threw
  * IllegalArgumentException instead of the NullPointerException those tests
  * demand, and all six failed. This spec installs that leftover itself and
  * runs the six tests unedited in this thread, so the defect shows in any
  * order. */
class PipelineValidatorUtilLeftoverEnvSpec extends AnyFunSuite {

    private val sixTests = Seq(
        "provider=s3 with a loopback endpoint is accepted when datris.allowPrivateEgress=true",
        "provider=minio is unaffected by the S3 endpoint guard, whatever the endpoint",
        "provider=s3 with a normal AWS endpoint still validates",
        "bucket allowlist unset: a provider=minio destinationBucketOverride validates (unchanged behaviour)",
        "bucket allowlist set and the minio override is listed: validates",
        "bucket allowlist set: a provider=s3 destinationBucketOverride validates whether or not it is listed"
    )

    /** What StrictAuditGate's environment looks like: no pipeline table. The
      * Mongo URL gives up in 200 ms, so a lookup that reaches the store costs
      * nothing even when this spec is the first to touch the shared client. */
    private val leftover: DatrisEnvironment = InMemoryUserDb.env().copy(
        pipelineTableName = null,
        mongoDbConfig = MongoDBConfig("mongodb://unused/?serverSelectionTimeoutMS=200&connectTimeoutMS=200", "datris", "datris")
    )

    private def runSix(): Seq[(String, NestedRun.Outcome)] =
        sixTests.map(name => name -> NestedRun(new PipelineValidatorUtilSpec, Some(name)))

    private def assertAllPass(results: Seq[(String, NestedRun.Outcome)], state: String): Unit = {
        val bad = results.filterNot { case (name, o) => o.failed.isEmpty && o.succeeded == Seq(name) }
        assert(bad.isEmpty, state + ": " + bad.map { case (n, o) => n + " -> " + o.summary }.mkString("\n"))
    }

    test("the six tests pass with an environment whose pipelineTableName is null left in values and the tenant context") {
        val saved = GlobalStateSnapshot.take()
        try {
            DatrisEnvironment.values = leftover
            TenantContext.set(leftover)
            assertAllPass(runSix(), "leftover environment installed")
        } finally GlobalStateSnapshot.restore(saved)
    }

    test("the six tests pass with an environment whose pipelineTableName is null left in the tenant context only") {
        val saved = GlobalStateSnapshot.take()
        try {
            DatrisEnvironment.values = null
            TenantContext.set(leftover)
            assertAllPass(runSix(), "leftover tenant context, values null")
        } finally GlobalStateSnapshot.restore(saved)
    }

    test("the six tests pass with no environment and no tenant context (pin: passes before and after the story)") {
        val saved = GlobalStateSnapshot.take()
        try {
            DatrisEnvironment.values = null
            TenantContext.clear()
            assertAllPass(runSix(), "no environment")
        } finally GlobalStateSnapshot.restore(saved)
    }

    test("PipelineValidatorUtilSpec has no NPE sentinel and the six tests do not mention NullPointerException") {
        val path = Seq(Paths.get("src/test/scala"), Paths.get("datrisserver/src/test/scala"))
            .map(_.resolve("ai/datris/util/PipelineValidatorUtilSpec.scala"))
            .find(Files.exists(_))
            .get
        val text = new String(Files.readAllBytes(path), StandardCharsets.UTF_8)
        assert("NPE sentinel".r.findAllMatchIn(text).isEmpty, "grep -c \"NPE sentinel\" PipelineValidatorUtilSpec.scala must be 0")
        assert(!text.contains("assertReachedExistingPipelineLookup"), "the NPE sentinel helper is still there")
        for (name <- sixTests) {
            val start = text.indexOf("test(\"" + name + "\")")
            assert(start >= 0, "test not found: " + name)
            val next = text.indexOf("\n    test(", start + 1)
            val body = text.substring(start, if (next < 0) text.length else next)
            assert(!body.contains("NullPointerException"), name + " still mentions NullPointerException")
        }
    }
}
