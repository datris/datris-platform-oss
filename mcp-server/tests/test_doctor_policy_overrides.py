"""Story: a per-pipeline or per-tap policy override applies on every route that
acts on it (plans/stories/pipeline-delete-policy-override-applies.md),
Acceptance "Doctor" and Backward compat ("Doctor: new warning row, so the exit
code goes 0 to 1 on installs storing an entry that can never apply"): the
server row `policy.inert_overrides`.

The row is a server check (DoctorService); the CLI only merges it. Pins (pass
before and after; `mcp-server/doctor.py` needs no change):
- a `warn` row naming the entry passes through merge_report byte for byte and
  makes doctor exit 1;
- an `ok` row leaves the exit code at 0.

Docs (Files: docs/doctor.mdx; fails until written):
- docs/doctor.mdx has exactly one row for the id, a server check (above the
  CLI-only rows), that says it warns.
"""
import json
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import doctor as doc  # noqa: E402

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DOCS = os.path.join(REPO_ROOT, "docs")
ROW_ID = "policy.inert_overrides"

WARN_ROW = doc.result(
    ROW_ID, "warn",
    "1 agent policy override entry can never apply: tap:orders_tap -> pipeline:delete",
    "Remove the entry under Configuration -> Agent Policy, or move the rule to the pipeline it was meant for.",
    surface="server", ms=1,
)
OK_ROW = doc.result(ROW_ID, "ok", "every agent policy override entry applies to a route", "", surface="server", ms=1)


def _server_report(*rows):
    return {"doctorVersion": 1, "surface": {"server": "1.66.0"}, "checks": list(rows)}


def _merged(row):
    return doc.merge_report(_server_report(row), [doc.result("volumes.anonymous", "ok", "named")], "1.66.0")


# ------------------------------------------------------------------ pins


def test_a_warn_inert_overrides_row_passes_through_merge_report_unchanged():
    before = json.dumps(WARN_ROW, sort_keys=True)
    rows = [c for c in _merged(WARN_ROW)["checks"] if c["id"] == ROW_ID]
    assert len(rows) == 1
    assert json.dumps(rows[0], sort_keys=True) == before
    assert "tap:orders_tap -> pipeline:delete" in rows[0]["detail"]


def test_a_warn_inert_overrides_row_makes_doctor_exit_1():
    report = _merged(WARN_ROW)
    assert report["summary"]["warn"] == 1
    assert doc.exit_code(report) == 1


def test_an_ok_inert_overrides_row_exits_0():
    report = _merged(OK_ROW)
    assert report["summary"]["warn"] == 0 and report["summary"]["error"] == 0
    assert doc.exit_code(report) == 0


# ------------------------------------------------------------------ docs


def test_docs_doctor_mdx_has_exactly_one_inert_overrides_row_among_the_server_checks():
    with open(os.path.join(DOCS, "doctor.mdx"), encoding="utf-8") as f:
        lines = f.read().splitlines()
    rows = [line for line in lines if line.startswith("| `" + ROW_ID + "`")]
    assert len(rows) == 1, "docs/doctor.mdx 'The checks' table needs exactly one %s row" % ROW_ID
    cli_only = next(i for i, line in enumerate(lines) if line.startswith("| `volumes.anonymous`"))
    assert lines.index(rows[0]) < cli_only, "a server check; it belongs above the CLI-only rows"
    assert "warn" in rows[0].lower(), "says when it warns: " + rows[0]
