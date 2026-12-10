"""Story: MongoDB destination: load, delete and the guards agree on which
database a pipeline uses (plans/stories/mongo-database-name-delete-vs-load.md),
Acceptance (doctor bullet), Decision 4 and Files (docs/doctor.mdx new row;
mcp-server only if server rows need a client entry): the server row
`mongo.destination_database`.

The row is a server check (DoctorService); the CLI only merges it. Pins (pass
before and after; `mcp-server/doctor.py` needs no change):
- a `warn` row naming pipelines passes through merge_report byte for byte and
  makes doctor exit 1;
- an `ok` row (none found, or only the informational split-install group)
  leaves the exit code at 0.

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
ROW_ID = "mongo.destination_database"

WARN_ROW = doc.result(
    ROW_ID, "warn",
    "2 MongoDB pipeline(s) have no usable database name or the placeholder: legacy_orders (no name), feed_x (DATABASE_NAME)",
    "Save each pipeline with a database name; a blank name on save becomes mongodb.database.",
    surface="server", ms=1,
)
OK_ROW = doc.result(ROW_ID, "ok", "every MongoDB pipeline names a usable database", "", surface="server", ms=1)
INFO_ROW = doc.result(
    ROW_ID, "ok",
    "1 MongoDB pipeline is stored under postgres.database, not mongodb.database: old_feed",
    "", surface="server", ms=1,
)


def _server_report(*rows):
    return {"doctorVersion": 1, "surface": {"server": "1.67.0"}, "checks": list(rows)}


def _merged(row):
    return doc.merge_report(_server_report(row), [doc.result("volumes.anonymous", "ok", "named")], "1.67.0")


# ------------------------------------------------------------------ pins


def test_a_warn_mongo_destination_row_passes_through_merge_report_unchanged():
    before = json.dumps(WARN_ROW, sort_keys=True)
    rows = [c for c in _merged(WARN_ROW)["checks"] if c["id"] == ROW_ID]
    assert len(rows) == 1
    assert json.dumps(rows[0], sort_keys=True) == before
    assert "legacy_orders" in rows[0]["detail"]


def test_a_warn_mongo_destination_row_makes_doctor_exit_1():
    report = _merged(WARN_ROW)
    assert report["summary"]["warn"] == 1
    assert doc.exit_code(report) == 1


def test_an_ok_or_informational_mongo_destination_row_exits_0():
    for row in (OK_ROW, INFO_ROW):
        report = _merged(row)
        assert report["summary"]["warn"] == 0 and report["summary"]["error"] == 0
        assert doc.exit_code(report) == 0


# ------------------------------------------------------------------ docs


def test_docs_doctor_mdx_has_exactly_one_mongo_destination_row_among_the_server_checks():
    with open(os.path.join(DOCS, "doctor.mdx"), encoding="utf-8") as f:
        lines = f.read().splitlines()
    rows = [line for line in lines if line.startswith("| `" + ROW_ID + "`")]
    assert len(rows) == 1, "docs/doctor.mdx 'The checks' table needs exactly one %s row" % ROW_ID
    cli_only = next(i for i, line in enumerate(lines) if line.startswith("| `volumes.anonymous`"))
    assert lines.index(rows[0]) < cli_only, "a server check; it belongs above the CLI-only rows"
    assert "warn" in rows[0].lower(), "says when it warns: " + rows[0]
