"""plans/stories/approved-request-version-author.md (owner ruling 2026-12-08:
decisions as recommended): when a person approves a change an agent key or a
chat asked for, the version it writes and the tap script it stores name the
requester as author (`createdBy`, `scriptAuthor` / `scriptAuthorKind`), the
version row records the approver in a new optional `approvedBy`, and a tap's
later runs are held to the requester. With user sign-in off the key is named
(Decision 3); API keys off and the `ui` key as requester are unchanged
(Decision 5); existing taps are not rewritten and the docs say how to find
them (Decision 6).

Docs (Files; fail until written):
- docs/agent-policy.mdx, "Approvals": the version and the tap's script author
  name the requester, the version records who approved it (`approvedBy`); an
  upgrade note says taps changed through an approval before the upgrade keep
  the approver as script author, how to find them (audit entries of tap
  changes carrying an `approvalId`) and the remedy (a take-over by the
  requester, or storing the script again).
- docs/taps.mdx, "Who a tap runs as": an approved request's script is its
  requester's.
- docs/audit-log.mdx, "Approved requests": one clause on the version history
  naming the requester (the audit `actor` stays the approver).
- docs/openapi.yaml: `EntityVersionSummary.approvedBy`; the `createdBy` and
  `scriptAuthor` descriptions name the requester of an approved request.
- skills/datris-platform/SKILL.md: version bumped past 1.7.41; one line.

Pins (pass before and after): the audit actor of an approved request is still
the approver (audit-log.mdx); EntityVersionSummary keeps its four fields;
the take-over instructions in taps.mdx are still there.
"""
import os
import re

import yaml

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DOCS = os.path.join(REPO_ROOT, "docs")
POLICY = os.path.join(DOCS, "agent-policy.mdx")
TAPS = os.path.join(DOCS, "taps.mdx")
AUDIT = os.path.join(DOCS, "audit-log.mdx")
OPENAPI = os.path.join(DOCS, "openapi.yaml")
SKILL = os.path.join(REPO_ROOT, "skills", "datris-platform", "SKILL.md")

SKILL_VERSION_BEFORE = (1, 7, 41)


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def _section(text, heading, level="##"):
    """The body of a `<level> heading` section, up to the next heading of that level or higher."""
    m = re.search(r"^" + re.escape(level) + r" " + re.escape(heading) + r"\s*$", text, re.MULTILINE)
    assert m, "no section " + heading
    rest = text[m.end():]
    stop = r"^#{1," + str(len(level)) + r"} "
    nxt = re.search(stop, rest, re.MULTILINE)
    return rest[: nxt.start()] if nxt else rest


def _schemas():
    return yaml.safe_load(_read(OPENAPI))["components"]["schemas"]


def _flat(s):
    return re.sub(r"\s+", " ", s)


# ---------------------------------------------------------------- agent-policy.mdx


def test_policy_approvals_say_the_version_and_script_author_name_the_requester():
    approvals = _flat(_section(_read(POLICY), "Approvals"))
    assert "`approvedBy`" in approvals, "the version's approvedBy is not described"
    assert re.search(r"script author", approvals, re.IGNORECASE), "the tap's script author is not named"
    assert re.search(r"version[^.]*requester|requester[^.]*version", approvals, re.IGNORECASE), (
        "no sentence says the version names the requester"
    )


def test_policy_approvals_upgrade_note_finds_and_fixes_existing_taps():
    approvals = _flat(_section(_read(POLICY), "Approvals"))
    # Decision 6: no backfill; tell operators how to find them and the remedy
    assert re.search(r"before (the|this) upgrade|earlier (release|version)s?", approvals, re.IGNORECASE), "no upgrade note"
    assert re.search(r"approvalId", approvals) and re.search(r"tap", approvals), "how to find them (audit rows with approvalId)"
    assert re.search(r"take[s]? (the script )?over|take-over|takeOverScript", approvals, re.IGNORECASE), "the remedy (a take-over)"


def test_pin_policy_approvals_still_say_the_action_is_attributed_to_the_approver():
    approvals = _flat(_section(_read(POLICY), "Approvals"))
    assert "attributed to you" in approvals


# ---------------------------------------------------------------- taps.mdx


def test_taps_who_a_tap_runs_as_says_an_approved_requests_script_is_the_requesters():
    who = _flat(_section(_read(TAPS), "Who a tap runs as", level="####"))
    assert re.search(r"approv", who, re.IGNORECASE), "an approved request is not mentioned"
    assert re.search(r"approv[^.]*requester|requester[^.]*approv", who, re.IGNORECASE), (
        "no sentence says an approved request's script is its requester's"
    )


def test_pin_taps_take_over_instructions_are_kept():
    who = _flat(_section(_read(TAPS), "Who a tap runs as", level="####"))
    assert "takeOverScript: true" in who


# ---------------------------------------------------------------- audit-log.mdx


def test_audit_approved_requests_has_the_version_history_clause():
    approved = _flat(_section(_read(AUDIT), "Approved requests", level="###"))
    clause = re.search(r"version history|`createdBy`|version author", approved, re.IGNORECASE)
    assert clause, "no clause on the version history"
    assert re.search(r"(version history|`createdBy`|version author)[^.]*requester|requester[^.]*(version history|`createdBy`|version author)",
                     approved, re.IGNORECASE), "the clause does not name the requester"


def test_pin_audit_actor_of_an_approved_request_is_still_the_approver():
    approved = _flat(_section(_read(AUDIT), "Approved requests", level="###"))
    assert "recorded with the approver as its actor" in approved


# ---------------------------------------------------------------- openapi.yaml


def test_openapi_version_summary_has_approved_by():
    props = _schemas()["EntityVersionSummary"]["properties"]
    assert "approvedBy" in props, "EntityVersionSummary.approvedBy is missing"
    assert props["approvedBy"].get("type") == "string"
    assert props["approvedBy"].get("nullable") is True or "absent" in props["approvedBy"].get("description", "").lower()


def test_openapi_created_by_and_script_author_name_the_requester_of_an_approved_request():
    s = _schemas()
    created = s["EntityVersionSummary"]["properties"]["createdBy"].get("description", "")
    assert re.search(r"approv", created, re.IGNORECASE) and re.search(r"request", created, re.IGNORECASE), created
    author = s["TapConfig"]["properties"]["scriptAuthor"].get("description", "")
    assert re.search(r"approv", author, re.IGNORECASE), author


def test_pin_openapi_version_summary_keeps_its_fields():
    props = _schemas()["EntityVersionSummary"]["properties"]
    for f in ("version", "createdAt", "createdBy", "changeNote"):
        assert f in props


# ---------------------------------------------------------------- SKILL.md


def test_skill_version_bumped_and_names_the_requester_as_author():
    text = _read(SKILL)
    m = re.search(r"^version:\s*([0-9]+)\.([0-9]+)\.([0-9]+)", text, re.MULTILINE)
    assert m, "no version line"
    assert tuple(int(x) for x in m.groups()) > SKILL_VERSION_BEFORE, "SKILL.md version not bumped"
    assert "approvedBy" in text, "no line on an approved change's version author"


# ---------------------------------------------------------------- review round 1 (2026-12-09)


def _upgrade_note():
    approvals = _flat(_section(_read(POLICY), "Approvals"))
    m = re.search(r"\*\*Upgrade note \(the author of an approved change\)\.\*\*(.*?)(\*\*Upgrade note|$)", approvals)
    assert m, "no upgrade note on the author of an approved change"
    return m.group(1)


def test_upgrade_note_finds_pre_upgrade_taps_through_metadata_not_the_approval_filters():
    note = _upgrade_note()
    # pre-upgrade audit rows carry the approval only in metadata; approvalId=/requester= filter on approval.*
    assert "`metadata`" in note and "`originalActor`" in note and "`approvalId`" in note, note
    assert re.search(r"`approvalId=` and `requester=` filters do not match", note), note
    assert "resource=" in note and "metadata.originalActor" in note, note
    assert "GET /api/v1/audit-log?approvalId=" not in note, "the approvalId filter finds no pre-upgrade tap"
    # round 2: the criterion, and why the search can miss taps
    assert "`metadata.approvedBy`" in note and re.search(r"`scriptAuthor` is `session:` followed by", note), note
    assert re.search(r"not `ui`, `anonymous` or `recovery-agent`", note), note
    assert re.search(r"`AUDIT_LOG_RETENTION_DAYS` \(default 90\) are gone", note), note
    assert "can miss taps" in note, note


def test_upgrade_note_remedy_covers_chat_requesters_and_platform_named_keys():
    note = _upgrade_note()
    assert "signed in as the requesting user" in note, note
    assert re.search(r"labelled like a platform identity[^.]*keeps the tap's previous script author", note), note


def test_upgrade_note_remedy_is_a_take_over_or_a_changed_script():
    note = _upgrade_note()
    assert "takeOverScript: true" in note
    assert "store a changed script" in note
    assert "store its script again" not in note, "re-storing the same script keeps the stored author"


def test_upgrade_note_lists_three_deliberate_changes_including_the_limited_approver_of_a_chat():
    note = _upgrade_note()
    assert "Three changes are deliberate" in note
    assert re.search(r"user limited to some catalogs approves another user's chat change to a tap the approver does not own", note), note
    assert re.search(r"held to the requester and the tap's owner, no longer to the approver", note), note


def test_upgrade_note_names_revoked_requesters_and_recovery_agent_proposals():
    note = _upgrade_note()
    assert re.search(r"revoked[^.]*deleted[^.]*no pipelines or taps", note), note
    assert re.search(r"recovery-agent[^.]*keeps the tap's previous script author|keeps the tap's previous script author[^.]*recovery", note), note


def test_policy_approvals_name_the_recovery_agent_exception():
    approvals = _flat(_section(_read(POLICY), "Approvals"))
    assert "the recovery agent's changes keep the stored author" in approvals
