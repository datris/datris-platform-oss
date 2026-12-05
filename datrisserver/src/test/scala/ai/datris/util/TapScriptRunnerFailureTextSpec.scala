package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import org.scalatest.funsuite.AnyFunSuite

/** Round-4 follow-up 1: the script runner's own failure text is never null or
  * empty (an exception with no message is named by its class), so a failed
  * run is never stamped "no records" nor audited as a success; secret values
  * are still masked. */
class TapScriptRunnerFailureTextSpec extends AnyFunSuite {

    test("an exception with no message, or an empty one, gives its class name") {
        assert(TapScriptRunner.failureText(new java.io.EOFException(), Nil) == "EOFException")
        assert(TapScriptRunner.failureText(new RuntimeException(""), Seq("s3cr3t")) == "RuntimeException")
    }

    test("a message is kept, with secret values masked (pin)") {
        val t = TapScriptRunner.failureText(new RuntimeException("call failed with key s3cr3t"), Seq("s3cr3t"))
        assert(t != null && t.startsWith("call failed with key") && !t.contains("s3cr3t"), t)
    }
}
