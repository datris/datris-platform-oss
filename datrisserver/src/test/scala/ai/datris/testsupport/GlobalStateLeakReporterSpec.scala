package ai.datris.testsupport

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditEntry, AuditLog}
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.DatrisEnvironment
import org.scalatest.{ConfigMap, Reporter}
import org.scalatest.events.{Ordinal, RunStarting, SuiteAborted, SuiteCompleted, SuiteStarting}
import org.scalatest.funsuite.AnyFunSuite

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

/** plans/stories/server-tests-order-dependent.md, Decision 5 (report only).
  *
  * Seam this spec is written against (reflection, so the tree compiles before
  * it exists):
  * {{{
  * class ai.datris.testsupport.GlobalStateLeakReporter(out: java.io.File) extends org.scalatest.Reporter {
  *   def this() = this(new java.io.File("target/global-state-leaks.txt"))   // what -C instantiates
  * }
  * }}}
  * It empties `out` when the run starts, takes the `datris.*` system
  * properties at that point as the baseline, and after each SuiteCompleted or
  * SuiteAborted appends one line per offending piece of state, naming the suite
  * and the state: `DatrisEnvironment.values` not null, an `AuditLog` override
  * set (by its field name), `AuditLog.queueDepth` above 0, a `datris.*` system
  * property that differs from the start (by its key). The events here are
  * delivered directly, on this thread. */
class GlobalStateLeakReporterSpec extends AnyFunSuite {

    private val ReporterClass = "ai.datris.testsupport.GlobalStateLeakReporter"

    private def newReporter(out: File): Reporter = {
        val cls =
            try Class.forName(ReporterClass)
            catch { case _: ClassNotFoundException => fail(ReporterClass + " does not exist yet") }
        val ctor =
            try cls.getConstructor(classOf[File])
            catch { case _: NoSuchMethodException => fail(ReporterClass + "(out: java.io.File) does not exist") }
        ctor.newInstance(out).asInstanceOf[Reporter]
    }

    private var ordinal = new Ordinal(1)
    private def next(): Ordinal = { ordinal = ordinal.next; ordinal }

    private def tempFile(): File = {
        val f = Files.createTempFile("global-state-leaks", ".txt").toFile
        f.delete()
        f.deleteOnExit()
        f
    }

    private def lines(f: File): List[String] =
        if (!f.exists()) Nil
        else new String(Files.readAllBytes(f.toPath), StandardCharsets.UTF_8).split("\n").map(_.trim).filter(_.nonEmpty).toList

    /** Starts a run, runs one fake suite whose "tests" are `leave`, ends the
      * suite (completed or aborted), then puts every piece of state back. */
    private def runSuite(suiteName: String, aborted: Boolean = false)(leave: => Unit): List[String] = {
        val out = tempFile()
        val saved = GlobalStateSnapshot.take()
        try {
            val r = newReporter(out)
            r(RunStarting(next(), 1, ConfigMap.empty))
            r(SuiteStarting(next(), suiteName, "ai.datris.fake." + suiteName, Some("ai.datris.fake." + suiteName)))
            leave
            if (aborted) r(SuiteAborted(next(), "aborted", suiteName, "ai.datris.fake." + suiteName, Some("ai.datris.fake." + suiteName)))
            else r(SuiteCompleted(next(), suiteName, "ai.datris.fake." + suiteName, Some("ai.datris.fake." + suiteName)))
        } finally {
            GlobalStateSnapshot.restore(saved)
            System.clearProperty("datris.test.leak.added")
        }
        lines(out)
    }

    /** The state every case starts from: nothing installed. */
    private def clean(f: => Unit): Unit = {
        val saved = GlobalStateSnapshot.take()
        try {
            GlobalStateSnapshot.restore(GlobalStateSnapshot(null, None, null, null, null, -1L, -1L, GlobalStateSnapshot.datrisProperties()))
            f
        } finally GlobalStateSnapshot.restore(saved)
    }

    private def assertNamed(report: List[String], suite: String, state: String): Unit =
        assert(report.exists(l => l.contains(suite) && l.contains(state)), "no line names " + suite + " and " + state + ": " + report)

    test("a clean suite reports nothing") {
        clean {
            val report = runSuite("CleanSuite") { () }
            assert(report.isEmpty, report)
        }
    }

    test("a suite that leaves DatrisEnvironment.values set is named with that state") {
        clean {
            val report = runSuite("LeavesValuesSuite") { DatrisEnvironment.values = ScopeDenialFixtures.auditEnv().copy(useAuditLog = false) }
            assertNamed(report, "LeavesValuesSuite", "DatrisEnvironment.values")
        }
    }

    test("a suite that leaves any of the five AuditLog overrides set is named with that override") {
        clean {
            val cases: Seq[(String, () => Unit)] = Seq(
                "sinkOverride" -> (() => AuditLog.sinkOverride = (_: AuditEntry) => ()),
                "persistOverride" -> (() => AuditLog.persistOverride = (_: AuditEntry) => ()),
                "acceptingWritesOverride" -> (() => AuditLog.acceptingWritesOverride = java.lang.Boolean.FALSE),
                "retryDelayMsOverride" -> (() => AuditLog.retryDelayMsOverride = 5L),
                "strictOfferTimeoutMsOverride" -> (() => AuditLog.strictOfferTimeoutMsOverride = 5L)
            )
            for ((field, set) <- cases) {
                val suite = "Leaves_" + field + "_Suite"
                val report = runSuite(suite)(set())
                assertNamed(report, suite, field)
            }
        }
    }

    test("a suite that leaves a failing key-check read in KeyCheckReadLog is named with that state") {
        clean {
            val report = runSuite("LeavesKeyCheckReadLogSuite") {
                ai.datris.util.KeyCheckReadLog.state = Map("leak/api-keys" -> ai.datris.util.KeyCheckReadLog.Entry(1L, 1L, 0L))
            }
            assertNamed(report, "LeavesKeyCheckReadLogSuite", "KeyCheckReadLog has failing paths: leak/api-keys")
        }
    }

    test("a suite that leaves the access ledger's facets cache filled is named with that state; restore empties it") {
        clean {
            val report = runSuite("LeavesLedgerFacetsSuite") {
                ai.datris.ledger.AccessLedgerIO.facetCache
                    .put("test|leak", ai.datris.ledger.AccessLedgerIO.CachedFacets(new com.google.gson.JsonObject(), Long.MaxValue))
            }
            assertNamed(report, "LeavesLedgerFacetsSuite", "AccessLedgerIO.facetCache holds 1")
            val empty = GlobalStateSnapshot.take()
            ai.datris.ledger.AccessLedgerIO.facetCache
                .put("test|leak", ai.datris.ledger.AccessLedgerIO.CachedFacets(new com.google.gson.JsonObject(), Long.MaxValue))
            assert(GlobalStateSnapshot.take().differencesFrom(empty).exists(_.startsWith("AccessLedgerIO.facetCache")))
            GlobalStateSnapshot.restore(empty)
            assert(ai.datris.ledger.AccessLedgerIO.facetCache.isEmpty)
        }
    }

    test("a suite that leaves the ledger's pgvector-database cache filled or its secret seam set is named with that state; restore empties it") {
        clean {
            val cache = ai.datris.ledger.AccessLedgerCall.pgvectorDatabases
            val report = runSuite("LeavesLedgerPgvectorCacheSuite") {
                ai.datris.ledger.AccessLedgerCall.pgvectorSecretReadOverride =
                    (_: String) => scala.util.Success(Some(java.util.Collections.singletonMap("jdbcUrl", "jdbc:postgresql://pg:5432/vectors")))
                cache.get("test|leak")(scala.util.Success(Some("vectors")))
            }
            assertNamed(report, "LeavesLedgerPgvectorCacheSuite", "AccessLedgerCall.pgvectorDatabases holds")
            assertNamed(report, "LeavesLedgerPgvectorCacheSuite", "AccessLedgerCall.pgvectorSecretReadOverride is set")
            val empty = GlobalStateSnapshot.take()
            ai.datris.ledger.AccessLedgerCall.pgvectorSecretReadOverride = (_: String) => scala.util.Success(None)
            cache.get("test|leak")(scala.util.Success(None))
            assert(GlobalStateSnapshot.take().differencesFrom(empty).exists(_.startsWith("AccessLedgerCall.pgvectorDatabases")))
            GlobalStateSnapshot.restore(empty)
            assert(cache.size == 0 && ai.datris.ledger.AccessLedgerCall.pgvectorSecretReadOverride == null)
        }
    }

    test("a suite that leaves the ledger's Postgres-login cache filled or its seam set is named with that state; restore empties it") {
        clean {
            val cache = ai.datris.ledger.AccessLedgerCall.postgresLogins
            val report = runSuite("LeavesLedgerPostgresLoginsSuite") {
                ai.datris.ledger.AccessLedgerCall.postgresLoginReadOverride = (_: String) => scala.util.Success(Set("loader"))
                cache.get("test|leak")(scala.util.Success(Set("loader")))
            }
            assertNamed(report, "LeavesLedgerPostgresLoginsSuite", "AccessLedgerCall.postgresLogins holds")
            assertNamed(report, "LeavesLedgerPostgresLoginsSuite", "AccessLedgerCall.postgresLoginReadOverride is set")
            val empty = GlobalStateSnapshot.take()
            cache.get("test|leak")(scala.util.Success(Set("loader")))
            assert(GlobalStateSnapshot.take().differencesFrom(empty).exists(_.startsWith("AccessLedgerCall.postgresLogins")))
            GlobalStateSnapshot.restore(empty)
            assert(cache.size == 0 && ai.datris.ledger.AccessLedgerCall.postgresLoginReadOverride == null)
        }
    }

    test("a suite that leaves the ledger's list-wait seam set is named with that seam") {
        clean {
            val report = runSuite("LeavesListAwaitOverrideSuite") {
                ai.datris.ledger.AccessLedgerCall.listAwaitOverride =
                    (_: java.util.concurrent.CompletableFuture[Either[String, Seq[ai.datris.model.PipelineConfig]]], _: Long) => None
            }
            assertNamed(report, "LeavesListAwaitOverrideSuite", "AccessLedgerCall.listAwaitOverride is set")
        }
    }

    test("a suite that leaves the pipeline config table seam set is named with that seam") {
        clean {
            val report = runSuite("LeavesPipelineConfigDbSuite") {
                ai.datris.util.PipelineConfigIO.dbOverride = new ai.datris.util.InMemoryUserDb
            }
            assertNamed(report, "LeavesPipelineConfigDbSuite", "PipelineConfigIO.dbOverride is set")
        }
    }

    test("a suite that leaves the MongoDB loader's client seam set is named with that seam") {
        clean {
            val report = runSuite("LeavesMongoLoaderClientSuite") {
                ai.datris.util.MongoDBLoader.clientFactoryOverride = () => throw new IllegalStateException("never called")
            }
            assertNamed(report, "LeavesMongoLoaderClientSuite", "MongoDBLoader.clientFactoryOverride is set")
            assert(ai.datris.util.MongoDBLoader.clientFactoryOverride == null)
        }
    }

    test("a suite that leaves either save-path seam set is named with that seam") {
        clean {
            val cases: Seq[(String, () => Unit)] = Seq(
                "saveStoredReadOverride" -> (() => ai.datris.api.PipelineAPIController.saveStoredReadOverride = (_: String) => null),
                "saveDefaultsObserver" -> (() => ai.datris.api.PipelineAPIController.saveDefaultsObserver = (_: ai.datris.model.PipelineConfig) => ())
            )
            for ((field, set) <- cases) {
                val suite = "Leaves_" + field + "_Suite"
                assertNamed(runSuite(suite)(set()), suite, "PipelineAPIController." + field + " is set")
            }
            assert(ai.datris.api.PipelineAPIController.saveStoredReadOverride == null && ai.datris.api.PipelineAPIController.saveDefaultsObserver == null)
        }
    }

    test("a suite that leaves entries in the audit queue is named with queueDepth") {
        clean {
            var report: List[String] = Nil
            val held = HeldAuditWriter.hold()
            try {
                // values is the held writer's environment; only the queue is checked here
                report = runSuite("LeavesQueueSuite")(assert(AuditLog.queueDepth >= 1))
            } finally held.release()
            assertNamed(report, "LeavesQueueSuite", "queueDepth")
        }
    }

    test("a suite that adds, changes or removes a datris.* system property is named with the property") {
        clean {
            val added = runSuite("AddsPropertySuite")(System.setProperty("datris.test.leak.added", "x"))
            assertNamed(added, "AddsPropertySuite", "datris.test.leak.added")
        }
        val saved = GlobalStateSnapshot.datrisProperties()
        System.setProperty("datris.test.leak.existing", "start")
        try clean {
                val changed = runSuite("ChangesPropertySuite")(System.setProperty("datris.test.leak.existing", "changed"))
                assertNamed(changed, "ChangesPropertySuite", "datris.test.leak.existing")
                System.setProperty("datris.test.leak.existing", "start")
                val removed = runSuite("RemovesPropertySuite")(System.clearProperty("datris.test.leak.existing"))
                assertNamed(removed, "RemovesPropertySuite", "datris.test.leak.existing")
            }
        finally { System.clearProperty("datris.test.leak.existing"); assert(GlobalStateSnapshot.datrisProperties() == saved) }
    }

    test("a suite that aborts is checked too") {
        clean {
            val report = runSuite("AbortedSuite", aborted = true) { DatrisEnvironment.values = ScopeDenialFixtures.auditEnv().copy(useAuditLog = false) }
            assertNamed(report, "AbortedSuite", "DatrisEnvironment.values")
        }
    }

    test("a leak file left by an earlier run is emptied when the run starts") {
        clean {
            val out = tempFile()
            Files.write(out.toPath, "StaleSuite DatrisEnvironment.values\n".getBytes(StandardCharsets.UTF_8))
            val r = newReporter(out)
            r(RunStarting(next(), 1, ConfigMap.empty))
            r(SuiteStarting(next(), "CleanSuite", "ai.datris.fake.CleanSuite", None))
            r(SuiteCompleted(next(), "CleanSuite", "ai.datris.fake.CleanSuite", None))
            assert(lines(out).isEmpty, lines(out))
        }
    }

    test("the reporter has the no-argument constructor ScalaTest's -C needs") {
        val cls =
            try Class.forName(ReporterClass)
            catch { case _: ClassNotFoundException => fail(ReporterClass + " does not exist yet") }
        assert(cls.getConstructors.exists(_.getParameterCount == 0), "no public no-argument constructor")
    }

    test("build.sbt registers the reporter for the test run") {
        val build = Seq(Paths.get("build.sbt"), Paths.get("../build.sbt")).find(Files.exists(_)).get
        val text = new String(Files.readAllBytes(build), StandardCharsets.UTF_8)
        val registered = """Tests\.Argument\(\s*TestFrameworks\.ScalaTest\s*,\s*"-C"\s*,\s*"ai\.datris\.testsupport\.GlobalStateLeakReporter"\s*\)""".r
        assert(registered.findFirstIn(text).isDefined, "build.sbt has no Test / testOptions -C ai.datris.testsupport.GlobalStateLeakReporter")
    }
}
