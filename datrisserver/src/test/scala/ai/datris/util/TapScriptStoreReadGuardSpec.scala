package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model.DatrisEnvironment
import org.mockito.ArgumentMatchers.{anyString, eq => eqTo}
import org.mockito.Mockito.{mock, never, verify, when}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

/** Story: A tap's script reference and secret are used only by a caller
  * entitled to them, and review needs update permission (enforcement)
  * (plans/stories/tap-save-references-in-scope-enforced.md), rule 6's store
  * half: `MinioScriptStore.readScript` refuses a key outside its own prefix
  * (defence in depth, as its delete guard does), so a stored tap whose
  * script sits outside `tap-scripts/` is no longer read. Pipeline script
  * stores, built with their own prefix, still read.
  *
  * Acceptance: "The script store returns nothing for a key outside its own
  * prefix; pipeline script reads are unaffected."
  */
class TapScriptStoreReadGuardSpec extends AnyFunSuite with BeforeAndAfterEach {

    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv()
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        DatrisEnvironment.init(env)
        ScopeDenialFixtures.install(env)
    }

    override def afterEach(): Unit = ScopeDenialFixtures.install(savedValues)

    private val Bucket = env.environment + "-config"
    private val Script = Some("def fetch():\n    return []")

    private def objects(): ObjectStoreUtility = {
        val o = mock(classOf[ObjectStoreUtility])
        when(o.readBucketObject(eqTo(Bucket), anyString())).thenReturn(Script)
        o
    }

    private val outside = Seq(
        "uploads/legacy/sales-legacy.py",
        "pipeline-scripts/sales-orders/transformation_1a2b3c4d.py",
        "TAP-SCRIPTS/sales-tap_1.py",
        "/tap-scripts/sales-tap_1.py",
        "validation-schemas/sales-orders.json"
    )

    test("the tap script store returns nothing for a key outside tap-scripts/, and does not ask the object store") {
        for (p <- outside) {
            val o = objects()
            val store = MinioCodeStore.tapStore(o)
            assert(store.readScript(ScriptRef("sales-legacy", "minio", p)).isEmpty, p)
            assert(!store.scriptExists(ScriptRef("sales-legacy", "minio", p)), p)
            verify(o, never()).readBucketObject(anyString(), eqTo(p))
        }
    }

    test("a store built with any prefix reads nothing outside that prefix") {
        val o = objects()
        val store = new MinioScriptStore("tap-scripts/", o)
        assert(store.readScript(ScriptRef("sales-legacy", "minio", "uploads/legacy/sales-legacy.py")).isEmpty)
    }

    test("pin: the tap script store still reads a key inside tap-scripts/") {
        val o = objects()
        assert(MinioCodeStore.tapStore(o).readScript(ScriptRef("sales-tap", "minio", "tap-scripts/sales-tap_11111111.py")) == Script)
    }

    test("pin: a pipeline's script store, built with its own prefix, still reads its scripts") {
        val o = objects()
        val store = MinioCodeStore.forPipeline("sales-orders", o)
        assert(store.readScript(ScriptRef("transformation", "minio", "pipeline-scripts/sales-orders/transformation_1a2b3c4d.py")) == Script)
        assert(store.readScript(ScriptRef("dataQuality", "minio", "pipeline-scripts/sales-orders/dataQuality_5e6f7a8b.py")) == Script)
    }
}
