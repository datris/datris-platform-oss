package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.{DatrisEnvironment, EntityVersion, TapConfig}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList}

/** Review follow-up 2 of plans/stories/tap-definition-writes-serialised.md:
  * the startup seed re-reads each tap under its lock and seeds from that
  * read, so a tap deleted after the listing gets no version row. */
class VersionSeedRereadSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        GlobalStateFixture.installEnv(ScopeDenialFixtures.auditEnv())
    }

    override def afterEach(): Unit = GlobalStateFixture.installEnv(savedValues)

    private def tap(name: String): TapConfig =
        TapConfig(name = name, description = "listed", targetPipeline = null, createdAt = "2026-01-01 00:00:00", version = 1, updatedAt = "2026-11-01 00:00:00")

    test("a tap deleted after the listing gets no version row; the others are seeded from the tap as read under the lock") {
        val docs = new ConcurrentHashMap[String, TapConfig]()
        val listed = Seq(tap("seed-deleted"), tap("seed-edited"), tap("seed-plain"))
        listed.foreach(t => docs.put(t.name, t))
        // After the listing: one tap is deleted, one is edited.
        docs.remove("seed-deleted")
        docs.put("seed-edited", tap("seed-edited").copy(description = "edited", version = 3))
        val heldAtRead = new CopyOnWriteArrayList[java.lang.Boolean]()
        val appended = new CopyOnWriteArrayList[EntityVersion]()
        val seeded = VersionBackfill.seedTapsWith(
            listed,
            _ => 0,
            v => { appended.add(v); () },
            n => { heldAtRead.add(TapLockProbe.tapHeld(n)); docs.get(n) }
        )
        import scala.collection.JavaConverters._
        val rows = appended.asScala.toList
        assert(seeded == 2, seeded.toString)
        assert(!rows.exists(_.entityName == "seed-deleted"), "no row for a deleted tap: " + rows.map(_.key))
        val edited = rows.find(_.entityName == "seed-edited").get
        assert(edited.version == 3 && edited.config.contains("\"description\":\"edited\""), "seeded from the read under the lock: " + edited)
        assert(heldAtRead.asScala.forall(_.booleanValue()) && heldAtRead.size == 3, "every re-read ran under the tap's lock: " + heldAtRead)
    }
}
