"""plans/stories/tap-placeholder-name-and-small-gaps.md: the docs half.

Owner rulings 2026-12-07: A and B as recommended; C1 (b) reword then, enforce
next. plans/stories/tap-repository-script-guard-enforced.md (owner ruling
2026-12-08) enforced it: a scheduled run of a code-repository tap whose script
sits outside the tap script area now fails, and the docs say so in the present
tense (pinned in test_tap_repository_guard_docs.py).

- Part A: the docs say a tap name may not start with `__catalog__` (reserved
  for catalog placeholders), and openapi's 400 of `POST /tap`, `POST
  /tap/script` and `POST /tap/generate` names the prefix.
- Part B: the secret rule of `POST /tap/generate` no longer applies only "with
  a `tapName`" (api-keys.mdx row 206, taps-api.mdx, openapi's 403).
- Part C (C1 (b)): docs/doctor.mdx (`tap.references`), docs/api-keys.mdx and
  docs/taps.mdx no longer say a code-repository schedule keeps running until
  its script is moved; the doctor row says such a scheduled run fails.
The MCP server itself has no change (it never references the prefix).
"""
import os
import re

import yaml

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DOCS = os.path.join(REPO_ROOT, "docs")


def _read(*parts):
    with open(os.path.join(DOCS, *parts), encoding="utf-8") as f:
        return f.read()


def _doctor_row(check_id):
    rows = [line for line in _read("doctor.mdx").splitlines() if line.startswith("| `" + check_id + "`")]
    assert len(rows) == 1, rows
    return rows[0]


def _openapi_post(path):
    with open(os.path.join(DOCS, "openapi.yaml"), encoding="utf-8") as f:
        return yaml.safe_load(f)["paths"][path]["post"]


# ------------------------------------------------------------------ Part C (C1 (b))

KEEPS_RUNNING = re.compile(r"schedule keeps running until (the|its) script is moved")


def test_doctor_row_no_longer_says_a_repository_schedule_keeps_running():
    assert not KEEPS_RUNNING.search(_doctor_row("tap.references"))


def test_doctor_row_says_a_repository_scheduled_run_fails_with_no_next_release():
    row = _doctor_row("tap.references").lower()
    # one clause names the code repository and says the scheduled run fails; none announces the next release
    clauses = re.split(r"[;.()]", row)
    assert any(
        "code repository" in c and re.search(r"scheduled run[^;.()]*\bfail", c) for c in clauses
    ), "no clause saying a scheduled run of a code-repository tap fails"
    assert "next release" not in row


def test_api_keys_and_taps_pages_no_longer_say_a_repository_schedule_keeps_running():
    for page in ("api-keys.mdx", "taps.mdx"):
        assert not KEEPS_RUNNING.search(_read(page)), page


# ------------------------------------------------------------------ Part B

def test_generate_secret_rule_is_no_longer_limited_to_requests_with_a_tap_name():
    assert "(`POST /api/v1/tap/generate`, with a `tapName`)" not in _read("api-keys.mdx")
    assert "(`POST /api/v1/tap/generate` with a `tapName`, before the model is called)" not in _read(
        "api-reference", "taps-api.mdx"
    )
    forbidden = _openapi_post("/api/v1/tap/generate")["responses"]["403"]["description"]
    assert "A request with no `tapName` is not checked for the secret" not in forbidden
    assert not forbidden.startswith("With a `tapName`")


# ------------------------------------------------------------------ Part A

def test_docs_say_the_placeholder_prefix_is_reserved():
    text = _read("data-catalog.mdx") + _read("taps.mdx") + _read("api-reference", "taps-api.mdx")
    assert re.search(r"`__catalog__`[^|\n]{0,200}reserved|reserved[^|\n]{0,200}`__catalog__`", text), (
        "no sentence saying a tap name may not start with the reserved `__catalog__` prefix"
    )


def test_openapi_400s_name_the_reserved_prefix():
    for path in ("/api/v1/tap", "/api/v1/tap/script", "/api/v1/tap/generate"):
        bad = _openapi_post(path)["responses"]["400"]["description"]
        assert "__catalog__" in bad, path
