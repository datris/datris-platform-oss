"""plans/stories/approval-token-bound-to-request.md (owner ruling 2026-12-09:
decisions as recommended): the one-time value the platform uses to carry out
an approved request is good for that request only (same method, route, query
string and body, presented by the platform itself); presented on anything
else, or by anyone else, it is refused, nothing runs, and the approval stays
usable.

Docs (Files; fail until written):
- docs/agent-policy.mdx, "Approvals": one sentence saying an approval is used
  only for the exact request that was approved, and that anything else is
  refused; plus a short upgrade note in outcome words.

Pins (pass before and after): no change to docs/openapi.yaml or
skills/datris-platform/SKILL.md (the approval header and the
`policy_replay_rejected` kind are not documented there); the docs stay in
outcome words (no header name); the existing sentence on the stored hash of
the one-time value is kept.
"""
import os
import re

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DOCS = os.path.join(REPO_ROOT, "docs")
POLICY = os.path.join(DOCS, "agent-policy.mdx")
OPENAPI = os.path.join(DOCS, "openapi.yaml")
SKILL = os.path.join(REPO_ROOT, "skills", "datris-platform", "SKILL.md")

EXACT = r"(exact(ly)? (the |that )?(approved )?(request|one)|the request (that was|you) approved|only (ever )?(be )?used for)"


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def _section(text, heading, level="##"):
    m = re.search(r"^" + re.escape(level) + r" " + re.escape(heading) + r"\s*$", text, re.MULTILINE)
    assert m, "no section " + heading
    rest = text[m.end():]
    nxt = re.search(r"^#{1," + str(len(level)) + r"} ", rest, re.MULTILINE)
    return rest[: nxt.start()] if nxt else rest


def _flat(s):
    return re.sub(r"\s+", " ", s)


def _sentences(text):
    return re.split(r"(?<=[.!?])\s+", _flat(text))


def _approvals():
    return _section(_read(POLICY), "Approvals")


def _upgrade_notes():
    return re.findall(r"\*\*Upgrade note \(([^)]*)\)\.\*\*(.*?)(?=\*\*Upgrade note|\Z)", _flat(_approvals()))


# ---------------------------------------------------------------- the sentence


def test_approvals_say_an_approval_is_used_only_for_the_exact_request():
    hits = [s for s in _sentences(_approvals()) if re.search(EXACT, s, re.IGNORECASE) and re.search(r"approv", s, re.IGNORECASE)]
    # "see exactly what will run" and "exactly as if the requester" are older sentences; they do not count
    hits = [s for s in hits if "exactly what will run" not in s and "exactly as if" not in s]
    assert hits, "no sentence says an approval is used only for the exact request that was approved"


def test_approvals_say_anything_else_is_refused():
    text = _flat(_approvals())
    assert re.search(EXACT + r"[^.]*\. [^.]*refused|refused[^.]*" + EXACT + "|" + EXACT + r"[^.]*refused", text, re.IGNORECASE), (
        "the approvals section does not say a different request (or another caller) is refused"
    )


def test_approvals_name_what_must_match_in_outcome_words():
    text = _flat(_approvals())
    # Decision 1: method, path, query string and body
    for word in (r"query", r"body"):
        assert re.search(EXACT + r"[^.]*" + word + "|" + word + r"[^.]*" + EXACT, text, re.IGNORECASE), word + " is not named as part of the request"


# ---------------------------------------------------------------- the upgrade note


def test_upgrade_note_on_the_approved_request_only():
    notes = [(title, body) for title, body in _upgrade_notes() if re.search(EXACT, body, re.IGNORECASE) or re.search(r"exact", title, re.IGNORECASE)]
    assert notes, "no upgrade note on approvals covering only the exact request: " + str([t for t, _ in _upgrade_notes()])
    title, body = notes[0]
    assert re.search(r"refused", body, re.IGNORECASE), body


# ---------------------------------------------------------------- pins


def test_pin_docs_stay_in_outcome_words():
    assert "X-Datris-Approval" not in _read(POLICY)


def test_pin_openapi_and_skill_do_not_document_the_header_or_the_refusal_kind():
    for path in (OPENAPI, SKILL):
        text = _read(path)
        assert "X-Datris-Approval" not in text, path
        assert "policy_replay_rejected" not in text, path


def test_pin_the_stored_hash_sentence_is_kept():
    assert "holds only a hash of the one-time value" in _flat(_approvals())
