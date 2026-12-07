"""plans/stories/approval-restricted-approver-enforced.md (owner ruling 2026-12-07:
D1 build the chat fold now; D2-D5 as recommended): a user limited to some catalogs
cannot approve an agent key's request; `approvals.restricted_approver` becomes
informational (D3: `ok`, warns only when the users cannot be read under log-only).

Pins (pass before and after; `mcp-server/doctor.py` needs no change):
- an `ok` row from the server passes through merge_report byte for byte;
- an install whose only finding was this row now exits 0, not 1.

Docs (Step 6; fail until written):
- docs/doctor.mdx has exactly one row for the id, still a server check, with no
  "next release" / "changes nothing in this release" and no stored-approvals arm;
  the exit-code paragraph no longer lists this row's warning;
- docs/agent-policy.mdx: the "Coming in the next release" paragraph is an upgrade
  note; it names the row and says the approval stays pending;
- docs/api-keys.mdx: the log-only paragraph says log-only does not let a restricted
  user approve an agent key's request, and announces no next release for it;
- docs/openapi.yaml: the approve operation documents the 403 `approver_restricted`;
- docs/audit-log.mdx: the `approval` row names the denied approve.
"""
import json
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import doctor as doc  # noqa: E402

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DOCS = os.path.join(REPO_ROOT, "docs")
ROW_ID = "approvals.restricted_approver"

OK_ROW = doc.result(
    ROW_ID, "ok",
    "CAPABILITY_ENFORCEMENT=log-only lets 1 editor(s) limited to specific catalogs open approvals: bob; "
    "their approval of a request made with an agent's API key is refused and stays pending",
    "",
    surface="server", ms=2,
)


def _server_report(*rows):
    return {"doctorVersion": 1, "surface": {"server": "1.66.0"}, "checks": list(rows)}


def _read(name):
    with open(os.path.join(DOCS, name), encoding="utf-8") as f:
        return f.read()


def _paragraphs(text):
    return [p for p in text.split("\n\n") if p.strip()]


# ------------------------------------------------------------------ pins


def test_an_ok_restricted_approver_row_passes_through_merge_report_unchanged():
    before = json.dumps(OK_ROW, sort_keys=True)
    report = doc.merge_report(_server_report(OK_ROW), [doc.result("volumes.anonymous", "ok", "named")], "1.66.0")
    rows = [c for c in report["checks"] if c["id"] == ROW_ID]
    assert len(rows) == 1
    assert json.dumps(rows[0], sort_keys=True) == before


def test_an_install_whose_only_finding_was_this_row_exits_0():
    report = doc.merge_report(_server_report(OK_ROW), [doc.result("volumes.anonymous", "ok", "named")], "1.66.0")
    assert report["summary"]["warn"] == 0 and report["summary"]["error"] == 0
    assert doc.exit_code(report) == 0


# ------------------------------------------------------------------ docs


def _doctor_row():
    lines = _read("doctor.mdx").splitlines()
    rows = [line for line in lines if line.startswith("| `" + ROW_ID + "`")]
    assert len(rows) == 1, "docs/doctor.mdx 'The checks' table needs exactly one %s row" % ROW_ID
    return lines, rows[0]


def test_docs_doctor_mdx_has_exactly_one_enforced_row_among_the_server_checks():
    lines, row = _doctor_row()
    lower = row.lower()
    assert "next release" not in lower, "the row no longer announces the next release: " + row
    assert "changes nothing in this release" not in lower, row
    assert "log-only" in lower, "still names the CAPABILITY_ENFORCEMENT=log-only case: " + row
    assert "stored approvals" not in lower, "doctor no longer reads the stored approvals: " + row
    cli_only = next(i for i, line in enumerate(lines) if line.startswith("| `volumes.anonymous`"))
    assert lines.index(row) < cli_only, "a server check; it belongs above the CLI-only rows"


def test_docs_doctor_exit_code_paragraph_no_longer_lists_this_row_as_a_warning():
    text = _read("doctor.mdx")
    exit_paragraphs = [p for p in _paragraphs(text) if "exits `1`" in p]
    assert exit_paragraphs, "docs/doctor.mdx keeps its exit-code paragraph"
    for p in exit_paragraphs:
        assert "`" + ROW_ID + "` warns" not in p, (
            "the exit-code paragraph must not say this row's warning makes doctor exit 1: " + p
        )


def test_docs_agent_policy_turns_the_next_release_note_into_an_upgrade_note():
    text = _read("agent-policy.mdx")
    assert "Coming in the next release (approvals by a user limited to some catalogs)" not in text
    assert ROW_ID in text, "docs/agent-policy.mdx still names the doctor row"
    paragraph = next((p for p in _paragraphs(text) if ROW_ID in p), "")
    lower = paragraph.lower()
    assert "next release" not in lower, "the note is enforced now: " + paragraph
    assert "pending" in lower, "says the refused approval stays pending: " + paragraph


def test_docs_api_keys_log_only_paragraph_says_a_restricted_user_cannot_approve_an_agent_keys_request():
    text = _read("api-keys.mdx")
    paragraph = next((p for p in _paragraphs(text) if "CAPABILITY_ENFORCEMENT=log-only" in p and "approve" in p), "")
    assert paragraph, "docs/api-keys.mdx log-only paragraph mentions approving"
    lower = paragraph.lower()
    assert "the next release refuses their approval" not in lower, paragraph
    assert "limited to specific catalogs" in lower and "api key" in lower, paragraph


def test_docs_openapi_approve_documents_the_403_approver_restricted():
    text = _read("openapi.yaml")
    start = text.index("  /api/v1/approvals/{id}/approve:")
    nxt = text.find("\n  /api/", start + 10)
    block = text[start:nxt if nxt != -1 else len(text)]
    assert "approver_restricted" in block, "the approve operation documents the 403 approver_restricted"


def test_docs_audit_log_names_the_denied_approve_row():
    text = _read("audit-log.mdx")
    row = next((line for line in text.splitlines() if line.startswith("| `approval` |")), "")
    assert row, "docs/audit-log.mdx keeps its `approval` category row"
    assert "denied" in row.lower(), "names the denied approve row (outcome denied, 403): " + row
