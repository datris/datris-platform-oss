package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

/** Story: The Assistant's destination question also shows the supported
  * destinations that are not set up on this install
  * (plans/stories/assistant-destination-card-not-set-up.md), review
  * follow-up: an `invalidate()` that lands while a compute is in flight
  * (a secret written during the probes) must not be overwritten by that
  * compute's older answer. Drives the cache through its `resolve(computeFn)`
  * seam; the private `cached` field is saved and put back around each test. */
class DestinationAvailabilityResolveSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private lazy val cacheField = {
        val f = DestinationAvailabilityUtil.getClass.getDeclaredFields
            .find(f => f.getName == "cached" || f.getName.endsWith("$$cached"))
            .getOrElse(fail("DestinationAvailabilityUtil has no cached field"))
        f.setAccessible(true)
        f
    }

    private var saved: AnyRef = _

    override def beforeEach(): Unit = {
        saved = cacheField.get(DestinationAvailabilityUtil)
        DestinationAvailabilityUtil.invalidate()
    }

    override def afterEach(): Unit = cacheField.set(DestinationAvailabilityUtil, saved)

    test("an invalidate during a compute: the compute's answer is returned but not cached") {
        val first = DestinationAvailabilityUtil.resolve { () =>
            DestinationAvailabilityUtil.invalidate() // a secret PUT lands mid-probe
            Seq("before-write")
        }
        assert(first == Seq("before-write"), "the caller still gets its answer")
        val next = DestinationAvailabilityUtil.resolve(() => Seq("after-write"))
        assert(next == Seq("after-write"), "the pre-write answer must not have been cached")
    }

    test("pin: without an invalidate the computed answer is cached for the next call") {
        assert(DestinationAvailabilityUtil.resolve(() => Seq("one")) == Seq("one"))
        assert(DestinationAvailabilityUtil.resolve(() => Seq("two")) == Seq("one"))
    }

    test("an invalidate after the compute finished clears the cached answer") {
        assert(DestinationAvailabilityUtil.resolve(() => Seq("one")) == Seq("one"))
        DestinationAvailabilityUtil.invalidate()
        assert(DestinationAvailabilityUtil.resolve(() => Seq("two")) == Seq("two"))
    }
}
