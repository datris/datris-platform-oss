"""plans/stories/approval-replay-audit-actor.md (owner ruling 2026-12-08: every
decision as recommended): audit rows of an approved request carry one `approval`
block (who asked, who approved, whose access ran); `actor` keeps naming the
approver; refusal rows during a replay name the approver; the API gains
`requester=` and `approvalId=`; the CSV appends seven columns.

Docs (Files / Step 8; fail until written):
- docs/audit-log.mdx: "Who is recorded" describes the `approval` block and its
  fields and the three `access` values; the `approval` category row says the
  executed request carries it; "Reading it" lists `requester` and `approvalId`
  and the seven CSV columns.
- docs/agent-policy.mdx: the Approvals paragraph on what the audit log holds
  says the rows carry the `approval` block naming whose access the action ran
  with.
- docs/openapi.yaml: GET /api/v1/audit-log and /export take `requester` and
  `approvalId`; the export's CSV header ends with the seven columns.
- skills/datris-platform/SKILL.md: one line on reading an approved request's
  rows (`approvalId`).

Pins (pass before and after):
- the CSV header in openapi.yaml still starts with the seventeen existing
  columns in order;
- "Reading it" still lists every existing filter parameter.
"""
import os
import re

import yaml

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DOCS = os.path.join(REPO_ROOT, "docs")
AUDIT = os.path.join(DOCS, "audit-log.mdx")
POLICY = os.path.join(DOCS, "agent-policy.mdx")
OPENAPI = os.path.join(DOCS, "openapi.yaml")
SKILL = os.path.join(REPO_ROOT, "skills", "datris-platform", "SKILL.md")

OLD_COLUMNS = (
    "ts,actorType,actor,keyLabel,keyId,username,category,action,resourceType,"
    "resource,outcome,httpStatus,durationMs,ip,method,path,errorMessage"
)
NEW_COLUMNS = ["approvalId", "requestedBy", "requestedByType", "requestedByKeyId", "approvedBy", "ranAs", "access"]
ACCESS_VALUES = ["requester", "approver-held-to-requester", "approver"]


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def _section(text, heading):
    """The body of a `## heading` section, up to the next `## `."""
    m = re.search(r"^## " + re.escape(heading) + r"\s*$", text, re.MULTILINE)
    assert m, "no section " + heading
    rest = text[m.end():]
    nxt = re.search(r"^## ", rest, re.MULTILINE)
    return rest[: nxt.start()] if nxt else rest


def _openapi():
    return yaml.safe_load(_read(OPENAPI))


def _param_names(op):
    return [p.get("name") for p in op.get("parameters", []) if isinstance(p, dict)]


# ------------------------------------------------------------------ audit-log.mdx


def test_who_is_recorded_describes_the_approval_block():
    who = _section(_read(AUDIT), "Who is recorded")
    assert "`approval`" in who, "the approval block is described under Who is recorded"
    for field in ["requestedBy", "approvedBy", "ranAs", "access"]:
        assert "`" + field + "`" in who, field
    for value in ACCESS_VALUES:
        assert "`" + value + "`" in who, value


def test_who_is_recorded_keeps_actor_as_the_approver():
    who = _section(_read(AUDIT), "Who is recorded")
    assert re.search(r"approver", who, re.IGNORECASE), "actor on an approved action is still the approver"


def test_approval_category_row_names_the_block():
    rows = [ln for ln in _read(AUDIT).splitlines() if ln.startswith("| `approval` |")]
    assert len(rows) == 1
    assert "`approval`" in rows[0].split("|", 2)[2], rows[0]


def test_reading_it_lists_the_new_filters_and_columns():
    reading = _section(_read(AUDIT), "Reading it")
    assert "`requester`" in reading
    assert "`approvalId`" in reading
    for col in NEW_COLUMNS:
        assert col in reading, col


def test_reading_it_still_lists_every_existing_filter():
    # passes today and after
    reading = _section(_read(AUDIT), "Reading it")
    for p in ["since", "until", "category", "action", "actor", "actorType", "outcome", "resource", "limit", "cursor"]:
        assert "`" + p + "`" in reading, p


# ------------------------------------------------------------------ agent-policy.mdx


def test_agent_policy_approvals_paragraph_names_whose_access_ran():
    lines = [ln for ln in _read(POLICY).splitlines() if ln.startswith("Approve, and the platform performs the original request")]
    assert len(lines) == 1
    ln = lines[0]
    assert "`approval`" in ln, ln
    assert re.search(r"whose access|ran with", ln, re.IGNORECASE), ln


# ------------------------------------------------------------------ openapi.yaml


def test_openapi_list_and_export_take_requester_and_approval_id():
    paths = _openapi()["paths"]
    for p in ["/api/v1/audit-log", "/api/v1/audit-log/export"]:
        names = _param_names(paths[p]["get"])
        assert "requester" in names, p
        assert "approvalId" in names, p


def _csv_header_text():
    export = _openapi()["paths"]["/api/v1/audit-log/export"]["get"]
    return yaml.safe_dump(export["responses"], width=10**6)


def test_openapi_export_header_appends_the_seven_columns():
    text = _csv_header_text()
    assert OLD_COLUMNS + "," + ",".join(NEW_COLUMNS) in text, text


def test_openapi_export_header_keeps_the_existing_columns_first():
    # passes today and after
    assert OLD_COLUMNS in _csv_header_text()


def test_openapi_list_entry_documents_the_approval_field():
    raw = _read(OPENAPI)
    start = raw.index("  /api/v1/audit-log:")
    end = raw.index("  /api/v1/audit-log/facets:")
    block = raw[start:end]
    assert "approval" in block and "ranAs" in block, "the list answer documents the approval block"


# ------------------------------------------------------------------ SKILL.md


def test_skill_mentions_reading_an_approved_requests_rows():
    assert "approvalId=" in _read(SKILL)
