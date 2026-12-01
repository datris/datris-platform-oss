package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import org.scalatest.funsuite.AnyFunSuite

/** Story: A tap run reads and feeds only what the people behind the tap may
  * read and feed (enforcement), plans/stories/tap-runs-hold-owner-scope-enforced.md,
  * decision E7 (b), refusal half: `POST /api/v1/keys` refuses to issue a key
  * labelled `anonymous`, `system` or `agent` (a 400 on new keys; existing
  * keys untouched). `ui` and `recovery-agent` are left as they are until
  * Step 1 has checked how they are stored (the story says so).
  *
  * `issueKey` reads and writes the key secrets through the Vault-backed
  * `SecretsUtil`, so it is not driven here (KeyIssueScopeSpec does the same).
  * The check runs before any store read.
  *
  * Pinned seam (does not exist at 24ce3e09):
  * {{{
  * object KeysAPIController {
  *   /** Why `label` cannot be issued (format, or a reserved label), or None. issueKey answers 400 with it
  *     * before any store read. */
  *   private[api] def labelProblem(label: String): Option[String]
  * }
  * }}}
  */
class KeyReservedLabelSpec extends AnyFunSuite {

    test("the reserved-looking labels are refused on new keys, with a message naming the label") {
        for (l <- Seq("anonymous", "system", "agent")) {
            val p = KeysAPIController.labelProblem(l)
            assert(p.isDefined, l)
            assert(p.get.contains(l), p.get)
        }
    }

    test("pin: ordinary labels are accepted, including ones that only contain a reserved word") {
        for (l <- Seq("ops-agent", "my-system", "anonymous-reader", "builder", "a", "x" * 64))
            assert(KeysAPIController.labelProblem(l).isEmpty, l)
    }

    test("pin: the format rule is unchanged (1-64 chars of [a-z0-9_-])") {
        for (l <- Seq(null, "", "Upper", "has space", "x" * 65, "dot.label"))
            assert(KeysAPIController.labelProblem(l).isDefined, String.valueOf(l))
    }
}
