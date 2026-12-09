#!/usr/bin/env python3
"""Check that DATRIS_TEST_ORDER is honoured by the server test run.

plans/stories/server-tests-order-dependent.md, Decision 6:
  DATRIS_TEST_ORDER=reverse | shuffle:<seed> reorders `Test / definedTests` in
  build.sbt (sorted by name first, so a seed means the same order everywhere);
  unset, the order is today's.

What this checks (exit 0 = all hold):
  1. unset: the defined suites, in sbt's order (the baseline).
  2. reverse, shuffle:1, shuffle:2, shuffle:3: the same set of suites as the
     baseline, each order different from the baseline and from each other, and
     each starts with a different first suite (the story's Verify reads the
     first suite from each run's log).
  3. reverse is the baseline reversed, or the name-sorted list reversed.
  4. shuffle:1 asked twice gives the same order (a seed is reproducible).
  5. With --full: the full `datrisserver/test` run for each order (unset,
     reverse, shuffle:1..3) starts with the first suite `definedTests` lists
     for that order, passes, and leaves datrisserver/target/global-state-leaks.txt
     empty. (`testOnly` runs suites in argument order, so it cannot show the
     knob; only a full run can.)

Usage (repo root):
  JAVA_HOME=/opt/homebrew/opt/openjdk@17 python3 scripts/check-test-order.py          # ~7 sbt starts, minutes
  JAVA_HOME=/opt/homebrew/opt/openjdk@17 python3 scripts/check-test-order.py --full   # + 5 full test runs
"""

import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFINED = re.compile(r"Test\s+(ai\.datris\.[\w.$]+)\s*:")
# ScalaTest's stdout reporter prints "<SuiteName>:" when a suite starts.
SUITE_START = re.compile(r"^\[info\]\s+(\w+Spec):\s*$")
LEAKS = os.path.join(ROOT, "datrisserver", "target", "global-state-leaks.txt")


def sbt(order, command):
    env = dict(os.environ)
    env.pop("DATRIS_TEST_ORDER", None)
    if order is not None:
        env["DATRIS_TEST_ORDER"] = order
    proc = subprocess.run(
        ["sbt", "-batch", "-no-colors", command],
        cwd=ROOT,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
    )
    return proc.returncode, proc.stdout


def defined(order):
    code, out = sbt(order, "show datrisserver/Test/definedTests")
    if code != 0:
        raise SystemExit("sbt show definedTests failed for DATRIS_TEST_ORDER=%s:\n%s" % (order, out[-3000:]))
    names = []
    for m in DEFINED.finditer(out):
        if m.group(1) not in names:
            names.append(m.group(1))
    if len(names) < 100:
        raise SystemExit("only %d suites parsed for DATRIS_TEST_ORDER=%s; output format changed?\n%s" % (len(names), order, out[-3000:]))
    return names


def first_run_suite(order):
    code, out = sbt(order, "datrisserver/test")
    for line in out.splitlines():
        m = SUITE_START.match(line)
        if m:
            return code, m.group(1)
    return code, None


def main():
    failures = []

    def check(cond, msg):
        print(("PASS " if cond else "FAIL ") + msg)
        if not cond:
            failures.append(msg)

    base = defined(None)
    orders = {o: defined(o) for o in ["reverse", "shuffle:1", "shuffle:2", "shuffle:3"]}

    for o, names in orders.items():
        check(sorted(names) == sorted(base), "%s lists the same %d suites as the default order" % (o, len(base)))
        check(names != base, "%s differs from the default order" % o)
    seqs = [base] + list(orders.values())
    check(len({tuple(s) for s in seqs}) == len(seqs), "the five orders are pairwise different")
    firsts = [s[0] for s in seqs]
    check(len(set(firsts)) == len(firsts), "each order starts with a different first suite: %s" % firsts)
    check(orders["reverse"] in (list(reversed(base)), list(reversed(sorted(base)))), "reverse is the default or the name-sorted order reversed")
    check(defined("shuffle:1") == orders["shuffle:1"], "shuffle:1 gives the same order when asked again")

    if "--full" in sys.argv[1:]:
        for o, names in [(None, base)] + list(orders.items()):
            code, first = first_run_suite(o)
            want = names[0].rsplit(".", 1)[1]
            check(first == want, "DATRIS_TEST_ORDER=%s: the run started with %s, definedTests lists %s first" % (o, first, want))
            check(code == 0, "DATRIS_TEST_ORDER=%s: the full run passed (sbt exit %d)" % (o, code))
            leaks = open(LEAKS).read().strip() if os.path.exists(LEAKS) else ""
            check(os.path.exists(LEAKS) and not leaks, "DATRIS_TEST_ORDER=%s: global-state-leaks.txt exists and is empty: %r" % (o, leaks[:500]))

    if failures:
        print("\n%d check(s) failed" % len(failures))
        return 1
    print("\nall order checks passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
