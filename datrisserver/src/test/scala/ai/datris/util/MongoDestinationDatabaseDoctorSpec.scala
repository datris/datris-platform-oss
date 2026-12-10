package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.{DatrisEnvironment, MongoDBConfig}
import ai.datris.util.DoctorService.{Check, CheckResult, Probes, Report, Slots}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.lang.reflect.{InvocationHandler, Method, Proxy}

/** Story plans/stories/mongo-database-name-delete-vs-load.md (owner ruling
  * 2026-12-08: decisions as recommended), Acceptance, the `DoctorServiceSpec`
  * bullet: a new doctor row `mongo.destination_database` lists stored
  * MongoDB pipelines whose `dbName` is unusable (null, blank,
  * whitespace-only, padded) or the placeholder `DATABASE_NAME` (warn,
  * Decision 4), and on a split install (`postgres.database` !=
  * `mongodb.database`) those stored under the Postgres name (informational:
  * status `ok`, never warn, it may be deliberate). `ok` when none. Never
  * `error`, never a drop. A caller that does not see the whole installation
  * gets counts without names ([[Report.withoutNames]]).
  *
  * Seam (missing at 3c04477c; pinned here):
  * {{{
  * trait DoctorService.Probes {
  *   /** Every stored pipeline whose destination.database has useMongoDB:
  *     * (pipeline name, dbName as stored, null when absent). LiveProbes
  *     * reads PipelineConfigIO.readAll. */
  *   def mongoDestinationDatabases(): List[(String, String)] = Nil
  * }
  * }}}
  * The check reads `postgres.database` and `mongodb.database` from
  * `DatrisEnvironment.current`. The probes here are a java.lang.reflect.Proxy
  * over Probes: `mongoDestinationDatabases` answers the spec's list, default
  * methods run as written, anything else fails the test (so the check reads
  * nothing else and writes nothing), and the MongoDB query client is replaced by a factory that fails the test if called. */
class MongoDestinationDatabaseDoctorSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val slots = Slots("oss/ai-primary", "oss/codegen", "oss/embedding")
    private val Id = "mongo.destination_database"
    private var saved: DatrisEnvironment = _
    private var clientsBuilt = 0

    private def env(pg: String = "pgdb", data: String = "lake"): DatrisEnvironment =
        ScopeDenialFixtures
            .auditEnv()
            .copy(
                environment = "oss",
                useApiKeys = false,
                useAuditLog = false,
                postgresDatabase = pg,
                mongoDbConfig = MongoDBConfig("mongodb://unused/?serverSelectionTimeoutMS=200&connectTimeoutMS=200", data, "oss")
            )

    override def beforeEach(): Unit = {
        saved = DatrisEnvironment.values
        clientsBuilt = 0
        MongoDBQueryUtil.clientFactoryOverride = () => { clientsBuilt += 1; throw new AssertionError("doctor built a query client") }
        GlobalStateFixture.installEnv(env())
    }

    override def afterEach(): Unit = {
        MongoDBQueryUtil.clientFactoryOverride = null
        GlobalStateFixture.installEnv(saved)
    }

    private def probes(rows: => List[(String, String)]): Probes =
        Proxy
            .newProxyInstance(
                classOf[Probes].getClassLoader,
                Array[Class[_]](classOf[Probes]),
                new InvocationHandler {
                    def invoke(proxy: AnyRef, m: Method, args: Array[AnyRef]): AnyRef =
                        m.getName match {
                            case "mongoDestinationDatabases" => rows
                            case "toString" => "mongo-destination probes"
                            case "hashCode" => Integer.valueOf(System.identityHashCode(proxy))
                            case "equals" => java.lang.Boolean.valueOf(proxy eq args(0))
                            case _ if m.isDefault => InvocationHandler.invokeDefault(proxy, m, (if (args == null) Array.empty[AnyRef] else args): _*)
                            case other => throw new UnsupportedOperationException("the " + Id + " check read probe " + other)
                        }
                }
            )
            .asInstanceOf[Probes]

    private def check(p: Probes): Check = {
        val all = DoctorService.checks(p, slots, "1.67.0", Map.empty)
        all.find(_.id == Id).getOrElse(fail("no " + Id + " check in " + all.map(_.id)))
    }

    private def run(rows: (String, String)*): CheckResult = {
        val r = DoctorService.runOne(check(probes(rows.toList)))
        assert(r.status != "error", "never an error: " + r)
        assert(clientsBuilt == 0, "the check built a MongoDB client")
        r
    }

    private val unusable = Seq("p_null" -> null, "p_empty" -> "", "p_spaces" -> "   ", "p_padded" -> " crm ")
    private val ordinary = Seq("p_crm" -> "crm", "p_lake" -> "lake")

    test("lists pipelines with an unusable name (null, blank, whitespace-only, padded) as a warning") {
        val r = run((unusable ++ ordinary): _*)
        assert(r.status == "warn", r.toString)
        for ((n, _) <- unusable) assert(r.detail.contains(n), n + " not named: " + r.detail)
        for ((n, _) <- ordinary) assert(!r.detail.contains(n), n + " named: " + r.detail)
        assert(r.remediation.nonEmpty, r.toString)
    }

    test("lists pipelines with the placeholder DATABASE_NAME as a warning") {
        val r = run("p_placeholder" -> "DATABASE_NAME", "p_crm" -> "crm")
        assert(r.status == "warn", r.toString)
        assert(r.detail.contains("p_placeholder") && !r.detail.contains("p_crm"), r.detail)
    }

    test("split install: pipelines stored under the Postgres name are listed, informational (ok, never warn)") {
        val r = run("p_pg" -> "pgdb", "p_crm" -> "crm")
        assert(r.status == "ok", "informational, may be deliberate: " + r)
        assert(r.detail.contains("p_pg") && !r.detail.contains("p_crm"), r.detail)
        // with a warning group too, the row warns and still names the informational one
        val both = run("p_pg" -> "pgdb", "p_null" -> null)
        assert(both.status == "warn", both.toString)
        assert(both.detail.contains("p_pg") && both.detail.contains("p_null"), both.detail)
    }

    test("not a split install: a pipeline stored under postgres.database = mongodb.database is ordinary") {
        GlobalStateFixture.installEnv(env(pg = "lake", data = "lake"))
        val r = run("p_lake" -> "lake", "p_crm" -> "crm")
        assert(r.status == "ok" && !r.detail.contains("p_lake") && !r.detail.contains("p_crm"), r.toString)
    }

    test("review rounds 1-2: mongodb.database that cannot be the save default is stated, informational (ok), saying blank saves use postgres.database") {
        for (data <- Seq("data-lake", "my.lake", " lake ", "admin", "Local", "config", "DATABASE_NAME")) {
            GlobalStateFixture.installEnv(env(data = data))
            val r = run(ordinary: _*)
            assert(r.status == "ok", "informational, a working install does not exit 1 for its setting: " + data + ": " + r)
            assert(r.detail.contains("mongodb.database (" + data + ")") && r.detail.contains("postgres.database (pgdb)"), r.detail)
            assert(r.namelessDetail != null && r.namelessDetail.contains("mongodb.database"), r.toString)
            // with a warning group the row warns and still states the setting
            val w = run("p_null" -> null)
            assert(w.status == "warn" && w.detail.contains("mongodb.database (" + data + ")"), w.toString)
        }
        // postgres.database unset: stated as unset, never "null"
        GlobalStateFixture.installEnv(env(pg = null, data = "data-lake"))
        val u = run(ordinary: _*)
        assert(u.detail.contains("postgres.database (unset)") && !u.detail.contains("null"), u.detail)
        GlobalStateFixture.installEnv(env())
        // unset: nothing to say about the setting
        for (data <- Seq(null, "")) {
            GlobalStateFixture.installEnv(env(data = data))
            assert(run(ordinary: _*).status == "ok", "'" + data + "'")
        }
    }

    test("a name with a character MongoDB refuses inside it is unusable (review round 1, finding 3); one the driver accepts is not (round 2)") {
        val r = run("p_space" -> "my db", "p_dot" -> "a.b", "p_crm" -> "crm", "p_tab" -> "\tcrm", "p_nl" -> "crm\n")
        assert(r.status == "warn" && r.detail.contains("p_space") && r.detail.contains("p_dot") && !r.detail.contains("p_crm"), r.toString)
        assert(!r.detail.contains("p_tab") && !r.detail.contains("p_nl"), r.detail)
        assert(run("p_tab" -> "\tcrm", "p_nl" -> "crm\n").status == "ok")
    }

    test("remediation per group (review round 2): an explicit name for the placeholder group, which a blank re-save keeps") {
        val ph = run("p_placeholder" -> "DATABASE_NAME")
        assert(ph.remediation.contains("explicit database name") && ph.remediation.contains("keeps DATABASE_NAME"), ph.remediation)
        assert(!ph.remediation.contains("becomes mongodb.database"), ph.remediation)
        val un = run("p_null" -> null)
        assert(un.remediation.contains("explicit database name") && !un.remediation.contains("DATABASE_NAME"), un.remediation)
    }

    test("ok when none") {
        val r = run(ordinary: _*)
        assert(r.status == "ok", r.toString)
        assert(!r.detail.contains("p_crm") && !r.detail.contains("p_lake"), r.detail)
        assert(run().status == "ok")
    }

    test("a limited caller gets counts without names") {
        val r = run(("p_pg" -> "pgdb") +: ("p_placeholder" -> "DATABASE_NAME") +: unusable: _*)
        assert(r.namelessDetail != null, "no counts-only detail: " + r)
        val shown = Report("full", Map("server" -> "1.67.0"), Seq(r)).withoutNames.checks.head
        val names = Seq("p_pg", "p_placeholder") ++ unusable.map(_._1)
        for (n <- names) assert(!shown.detail.contains(n), n + " shown to a limited caller: " + shown.detail)
        assert(shown.detail.exists(_.isDigit), "no count: " + shown.detail)
        assert(shown.status == r.status && shown.remediation == r.remediation)
        val okShown = Report("full", Map.empty, Seq(run("p_pg" -> "pgdb"))).withoutNames.checks.head
        assert(!okShown.detail.contains("p_pg"), okShown.detail)
    }

    test("nothing is written or dropped: the check reads only its probe and builds no client") {
        // the proxy fails any other probe call; the client factories fail if called
        run((unusable ++ ordinary :+ ("p_placeholder" -> "DATABASE_NAME") :+ ("p_pg" -> "pgdb")): _*)
        val failing = probesFailing()
        val r = DoctorService.runOne(check(failing))
        assert(r.status == "warn" && r.detail.toLowerCase.contains("could not"), "a failed read is a warning saying the check could not run: " + r)
        assert(clientsBuilt == 0)
    }

    private def probesFailing(): Probes = probes(throw new RuntimeException("config store down"))
}
