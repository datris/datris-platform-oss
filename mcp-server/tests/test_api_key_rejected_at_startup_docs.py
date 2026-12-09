"""plans/stories/api-key-rejected-at-startup.md (owner ruling 2026-12-08:
decisions as recommended).

Docs (Files; fail until written):
- docs/api-keys.mdx, the rejection answers (near "Revoking a key"): a request
  that arrives before the server has finished starting answers
  `503 {"error":"Server is starting"}` with `Retry-After: 1`; a key check that
  fails for a reason that is not about the key answers
  `503 {"error":"API key could not be checked"}`.
- docs/mcp-server.mdx: a client holding a stale key, and what the server's
  rejection log line shows (`Rejected presented x-api-key: ...` with
  `route=` and `from=`).
- docs/openapi.yaml: the two 503 bodies.
- skills/datris-platform/SKILL.md: retry a 503 `Server is starting`; version
  bumped past 1.7.42.

Pins (pass before and after): the revoked/unknown key 401 body and the key
store 503 body stay documented; openapi.yaml still parses.
"""
import os
import re

import yaml

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DOCS = os.path.join(REPO_ROOT, "docs")
API_KEYS = os.path.join(DOCS, "api-keys.mdx")
MCP = os.path.join(DOCS, "mcp-server.mdx")
OPENAPI = os.path.join(DOCS, "openapi.yaml")
SKILL = os.path.join(REPO_ROOT, "skills", "datris-platform", "SKILL.md")

SKILL_VERSION_BEFORE = (1, 7, 42)

STARTING_BODY = '{"error":"Server is starting"}'
CHECK_FAILED_BODY = '{"error":"API key could not be checked"}'


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def _near(text, needle, other, window=600):
    """True when `other` appears within `window` characters of some `needle`."""
    for m in re.finditer(re.escape(needle), text):
        if other in text[max(0, m.start() - window): m.end() + window]:
            return True
    return False


# --- docs/api-keys.mdx ----------------------------------------------------------

def test_api_keys_doc_gives_the_starting_answer_with_retry_after():
    text = _read(API_KEYS)
    assert "503 " + STARTING_BODY in text or ("503" in text and STARTING_BODY in text), "no Server is starting answer"
    assert _near(text, STARTING_BODY, "Retry-After: 1"), "Retry-After: 1 is not named with the starting answer"
    assert _near(text, STARTING_BODY, "503"), "the starting answer is not named as a 503"


def test_api_keys_doc_gives_the_key_could_not_be_checked_answer():
    text = _read(API_KEYS)
    assert CHECK_FAILED_BODY in text
    assert _near(text, CHECK_FAILED_BODY, "503")


def test_api_keys_doc_still_gives_the_401_and_key_store_answers():
    # pin
    text = _read(API_KEYS)
    assert '401 {"error":"API key is revoked or invalid"}' in text
    assert '503 {"error":"Could not read the key store; nothing was changed"}' in text


# --- docs/mcp-server.mdx --------------------------------------------------------

def test_mcp_doc_explains_a_stale_key_and_the_rejection_log_line():
    text = _read(MCP)
    assert "Rejected presented x-api-key" in text, "the rejection log line is not shown"
    assert _near(text, "Rejected presented x-api-key", "route=", 300)
    assert _near(text, "Rejected presented x-api-key", "from=", 300)
    lowered = text.lower()
    assert re.search(r"\b(stale|old|rotated|revoked)\b[^.]{0,80}\bkey\b", lowered), "no mention of a client holding a stale key"


def test_mcp_doc_shows_no_key_value_in_the_log_line_example():
    text = _read(MCP)
    for m in re.finditer(r"Rejected presented x-api-key[^\n`]*", text):
        line = m.group(0)
        assert not re.search(r"[0-9a-fA-F]{16,}", line), line
        assert "fingerprint" not in line.lower(), line


# --- docs/openapi.yaml ----------------------------------------------------------

def test_openapi_still_parses():
    # pin
    with open(OPENAPI, encoding="utf-8") as f:
        assert yaml.safe_load(f)["openapi"].startswith("3.")


def test_openapi_documents_both_503_bodies():
    text = _read(OPENAPI)
    assert "Server is starting" in text
    assert "API key could not be checked" in text
    assert _near(text, "Server is starting", "Retry-After", 800), "Retry-After is not documented with the starting answer"
    assert _near(text, "Server is starting", "503", 800)
    assert _near(text, "API key could not be checked", "503", 800)


# --- skills/datris-platform/SKILL.md --------------------------------------------

def _skill_version(text):
    m = re.search(r"^version:\s*([0-9]+)\.([0-9]+)\.([0-9]+)\s*$", text, re.MULTILINE)
    assert m, "no version in SKILL.md front matter"
    return tuple(int(x) for x in m.groups())


def test_skill_says_retry_a_503_server_is_starting_and_is_bumped():
    text = _read(SKILL)
    assert "Server is starting" in text
    assert _near(text, "Server is starting", "503", 300)
    assert re.search(r"retr(y|ies)", text[max(0, text.find("Server is starting") - 300): text.find("Server is starting") + 300], re.IGNORECASE)
    assert _skill_version(text) > SKILL_VERSION_BEFORE
