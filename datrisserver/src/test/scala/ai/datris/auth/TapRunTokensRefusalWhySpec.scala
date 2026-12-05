package ai.datris.auth

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.config.CapabilityInterceptor
import org.scalatest.funsuite.AnyFunSuite

/** Docker end-to-end oddity B (round 3): under CAPABILITY_ENFORCEMENT=log-only
  * a missing capability is logged and answered, so a callback read that was
  * refused was refused by a limit (catalog or ownership), and the run log
  * must say so, not "does not hold metadata:read". */
class TapRunTokensRefusalWhySpec extends AnyFunSuite {

    private val salesKey = ScopeDenialFixtures.key("sales-k", "pipeline:read:catalog=Sales", "tap:read:catalog=Sales", "query:*")
    private val held = TapRunTokens.HeldTo(reads = Seq(salesKey), kinds = Map("sales-k" -> "owner"))

    test("log-only: a refused metadata read of a catalog-scoped key is reported as outside its limits") {
        CapabilityInterceptor.enforceOverride = Some(false)
        try {
            val why = TapRunTokens.refusalWhy(held, Some("metadata" -> "read"), hidden = false)
            assert(!why.contains("does not hold"), why)
            assert(why.contains("limited to catalogs"), why)
        } finally CapabilityInterceptor.enforceOverride = None
    }

    test("enforce (pin): the same refusal names the missing capability") {
        CapabilityInterceptor.enforceOverride = Some(true)
        try assert(TapRunTokens.refusalWhy(held, Some("metadata" -> "read"), hidden = false).contains("does not hold metadata:read"))
        finally CapabilityInterceptor.enforceOverride = None
    }
}
