"""plans/stories/approval-by-restricted-approver-holds-requester-scope.md, PART R
(owner ruling 2026-12-01: D1 (b); the warning only in this release, nothing is
refused): the server's new `approvals.restricted_approver` row and its docs.

Pins (pass before and after the server change; the story needs no Python change):
- the row passes through merge_report byte for byte;
- a warn from it makes a full `datris doctor` exit 1 (warn), never 2 (error).

Docs (Step 4; re-pinned for plans/stories/approval-restricted-approver-enforced.md,
where the next release's change is enforced):
- docs/doctor.mdx "The checks" table has exactly one `approvals.restricted_approver`
  row among the server checks, saying it never errors and naming the log-only case,
  and no longer announcing a next release;
- docs/agent-policy.mdx names the row, and announces no next release for it.
"""
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import doctor as doc  # noqa: E402

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DOCS = os.path.join(REPO_ROOT, "docs")
ROW_ID = "approvals.restricted_approver"

ROW = doc.result(
    ROW_ID, "warn",
    "9 approval(s) of agent API key requests were decided by users limited to specific catalogs (olga 7, pia 2); "
    "the next release refuses such approvals and leaves them pending",
    "Have a user who is not limited to specific catalogs approve agent requests.",
    surface="server", ms=2,
)


def _server_report(*rows):
    return {"doctorVersion": 1, "surface": {"server": "1.65.0"}, "checks": list(rows)}


def _read(name):
    with open(os.path.join(DOCS, name), encoding="utf-8") as f:
        return f.read()


def test_server_restricted_approver_row_passes_through_merge_report_unchanged():
    import json
    before = json.dumps(ROW, sort_keys=True)
    report = doc.merge_report(_server_report(ROW), [doc.result("volumes.anonymous", "ok", "named")], "1.65.0")
    rows = [c for c in report["checks"] if c["id"] == ROW_ID]
    assert len(rows) == 1
    assert json.dumps(rows[0], sort_keys=True) == before
    assert report["summary"]["warn"] == 1 and report["summary"]["error"] == 0


def test_a_restricted_approver_warning_is_exit_1_never_2():
    report = doc.merge_report(_server_report(ROW), [doc.result("volumes.anonymous", "ok", "named")], "1.65.0")
    assert doc.exit_code(report) == 1
    assert "! " + ROW_ID in doc.render_human(report)


def test_docs_doctor_mdx_has_one_restricted_approver_row_among_the_server_checks():
    text = _read("doctor.mdx")
    lines = text.splitlines()
    rows = [line for line in lines if line.startswith("| `" + ROW_ID + "`")]
    assert len(rows) == 1, "docs/doctor.mdx 'The checks' table needs exactly one %s row" % ROW_ID
    row = rows[0]
    lower = row.lower()
    assert "never errors" in lower, row
    assert "log-only" in lower, "names the CAPABILITY_ENFORCEMENT=log-only case: " + row
    assert "limited to specific catalogs" in lower or "restricted" in lower, row
    assert "next release" not in lower, "enforced now; announces no next release: " + row
    cli_only = next(i for i, line in enumerate(lines) if line.startswith("| `volumes.anonymous`"))
    assert lines.index(row) < cli_only, "a server check; it belongs above the CLI-only rows"


def test_docs_agent_policy_no_longer_announces_the_next_release_and_names_the_doctor_row():
    text = _read("agent-policy.mdx")
    assert ROW_ID in text, "docs/agent-policy.mdx names the doctor row"
    paragraph = next((p for p in text.split("\n\n") if ROW_ID in p), "")
    assert paragraph, "a paragraph names the doctor row"
    assert "next release" not in paragraph.lower(), "enforced now; the note announces no next release: " + paragraph
