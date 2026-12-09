package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.TapConfig
import org.scalatest.funsuite.AnyFunSuite

/** Story plans/stories/tap-small-leftovers-v1-66.md, Part A, Step 2: the pure
  * rule behind a repeated take-over.
  *
  * Seam (does not exist at 0677ec8b; reached by reflection so the test tree
  * compiles before it does):
  * {{{
  * object TapScriptAuthor {
  *   /** True only when `tap` is recorded, its kind is `user` or `key`, and both
  *     * its label and its kind equal `author` (the pair `VersionActor.author`
  *     * names for the request). Pure. */
  *   def sameAuthor(tap: TapConfig, author: (String, String)): Boolean
  * }
  * }}} */
class TapScriptSameAuthorSpec extends AnyFunSuite {

    private def sameAuthor(t: TapConfig, author: (String, String)): Boolean = {
        val m = scala.util.Try(TapScriptAuthor.getClass.getMethod("sameAuthor", classOf[TapConfig], classOf[Tuple2[_, _]])).getOrElse(
            fail("seam missing: TapScriptAuthor.sameAuthor(tap: TapConfig, author: (String, String)): Boolean")
        )
        m.invoke(TapScriptAuthor, t, author).asInstanceOf[Boolean]
    }

    private val base = TapConfig(
        name = "orders-feed",
        description = "d",
        targetPipeline = "sales-orders",
        scriptPath = "tap-scripts/orders-feed_aaaa1111.py",
        catalog = "Sales",
        createdByKeyLabel = "session:ada"
    )
    private def rec(author: String, kind: String): TapConfig = base.copy(scriptAuthor = author, scriptAuthorKind = kind)

    test("true for the recorded user asking as that user, and for the recorded key asking as that key") {
        assert(sameAuthor(rec("session:ada", "user"), ("session:ada", "user")))
        assert(sameAuthor(rec("mcp-agent", "key"), ("mcp-agent", "key")))
    }

    test("false for another identity, and for the same name of another kind") {
        assert(!sameAuthor(rec("session:ada", "user"), ("session:bob", "user")))
        assert(!sameAuthor(rec("mcp-agent", "key"), ("rag-k", "key")))
        assert(!sameAuthor(rec("session:shared", "user"), ("shared", "key")), "a key named like the recorded user")
        assert(!sameAuthor(rec("shared", "key"), ("session:shared", "user")), "a user named like the recorded key")
    }

    test("false for kinds history and none, for an unrecorded tap, and for a request naming nobody") {
        assert(!sameAuthor(rec("ada", "history"), ("ada", "history")))
        assert(!sameAuthor(rec("ada", "history"), ("session:ada", "user")))
        assert(!sameAuthor(rec(null, "none"), (null, "none")))
        assert(!sameAuthor(rec(null, null), ("session:ada", "user")))
        assert(!sameAuthor(rec("session:ada", null), ("session:ada", "user")), "an author with no kind is not recorded")
        assert(!sameAuthor(rec("session:ada", "user"), (null, null)), "a request that names no author (VersionActor.author answers (null, null))")
    }
}
