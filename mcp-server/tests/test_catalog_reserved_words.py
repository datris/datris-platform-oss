"""plans/stories/tap-small-leftovers-v1-66.md (owner ruling 2026-12-08:
decisions as recommended), the MCP-server, CLI and docs half.

Part B: `Uncataloged` and `All` (any case) can no longer be saved as a catalog
name on a tap or a pipeline by any route; the server answers 400 with
"<value> is reserved and cannot be used as a catalog name. Leave catalog empty
for no catalog, or choose another name." The MCP tools and CLI options that
set a catalog say so (Files: server.py tool descriptions of create_pipeline,
set_catalog, rename_catalog, restore_catalog; cli.py `ingest --catalog` and
`catalog restore --as`), and docs/data-catalog.mdx, docs/doctor.mdx
(`catalog.reserved_names`) and docs/openapi.yaml (tap and pipeline save 400s)
describe it.

Part A: a repeated take-over by the recorded author answers 200 with
`changed: false` and writes nothing (docs/taps.mdx, docs/openapi.yaml
`POST /api/v1/tap/script`, docs/audit-log.mdx).

All parts: skills/datris-platform/SKILL.md version bumped past 1.7.43.

Pins (pass before and after, marked "pin"): set_catalog relays the server's
400 text for a tap and a pipeline, and sends a mixed-case name such as
`Sales_Q3` exactly as given.

Modelled on test_catalog_tools.py: `server._all_tools()` plus a stubbed
`_call`; docs read from the repository."""
import json
import os
import re
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import cli  # noqa: E402
import server  # noqa: E402

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DOCS = os.path.join(REPO_ROOT, "docs")
SKILL = os.path.join(REPO_ROOT, "skills", "datris-platform", "SKILL.md")
SKILL_VERSION_BEFORE = (1, 7, 43)

REFUSAL = ("'All' is reserved and cannot be used as a catalog name. "
           "Leave catalog empty for no catalog, or choose another name.")


def _read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def _tool(name):
    for t in server._all_tools():
        if t.name == name:
            return t
    raise AssertionError(f"tool {name} not in _all_tools()")


def _prop(tool_name, prop):
    return _tool(tool_name).input_schema["properties"][prop].get("description", "")


def _says_all_reserved(text):
    """The text names `All` (as the word, not inside another) and says it is reserved."""
    return bool(re.search(r"\bAll\b", text)) and "reserved" in text.lower()


# ------------------------------------------------ Part B: tool and CLI wording ---

@pytest.mark.parametrize("tool, prop", [
    ("create_pipeline", "catalog"),
    ("set_catalog", "catalog"),
    ("rename_catalog", "new_name"),
    ("restore_catalog", "catalog"),
])
def test_catalog_arguments_say_all_and_uncataloged_are_reserved(tool, prop):
    text = _prop(tool, prop) + " " + _tool(tool).description
    assert _says_all_reserved(text), f"{tool}.{prop} does not say `All` is reserved: {text[:400]}"
    assert "Uncataloged" in text, f"{tool}.{prop} does not name Uncataloged"


def _option_help(command, name):
    for p in command.params:
        if p.name == name:
            return p.help or ""
    raise AssertionError(f"no option {name} on {command.name}")


def test_cli_ingest_catalog_help_says_all_and_uncataloged_are_reserved():
    text = _option_help(cli.ingest, "catalog")
    assert _says_all_reserved(text) and "Uncataloged" in text, text


def test_cli_catalog_restore_as_help_says_all_and_uncataloged_are_reserved():
    text = _option_help(cli.catalog.commands["restore"], "target")
    assert _says_all_reserved(text) and "Uncataloged" in text, text


# ------------------------------------------------ Part B: relays (pins) ---

class _Server:
    """Answers GET with a stored config and POST with `post_body`."""

    def __init__(self, stored, post_body):
        self.stored = stored
        self.post_body = post_body
        self.posts = []

    def call(self, method, path, timeout=300, **kwargs):
        if method == "get":
            return json.dumps(self.stored)
        self.posts.append((path, kwargs.get("json")))
        return self.post_body


def _handler_text(monkeypatch, fake, args):
    monkeypatch.setattr(server, "_call", fake.call)
    return server._dispatch("set_catalog", args)


def test_pin_set_catalog_on_a_tap_relays_the_servers_400_text(monkeypatch):
    fake = _Server({"name": "t1", "catalog": "Sales"}, json.dumps({"error": REFUSAL}))
    out = _handler_text(monkeypatch, fake, {"tap": "t1", "catalog": "All"})
    assert "is reserved and cannot be used as a catalog name" in out, out
    assert fake.posts and fake.posts[0][1]["catalog"] == "All"


def test_pin_set_catalog_on_a_pipeline_relays_the_servers_400_text(monkeypatch):
    fake = _Server({"name": "p1", "catalog": "Sales"}, json.dumps({"error": REFUSAL}))
    out = _handler_text(monkeypatch, fake, {"pipeline": "p1", "catalog": "All"})
    assert "is reserved and cannot be used as a catalog name" in out, out


def test_pin_set_catalog_sends_a_mixed_case_name_exactly(monkeypatch):
    for target in ({"tap": "t1"}, {"pipeline": "p1"}):
        fake = _Server({"name": list(target.values())[0], "catalog": None}, json.dumps({"ok": True}))
        _handler_text(monkeypatch, fake, dict(target, catalog="Sales_Q3"))
        assert fake.posts and fake.posts[0][1]["catalog"] == "Sales_Q3", fake.posts


# ------------------------------------------------ docs ---

def test_data_catalog_doc_says_all_is_reserved():
    text = _read(os.path.join(DOCS, "data-catalog.mdx"))
    assert re.search(r"`All`[^.]*reserved|reserved[^.]*`All`", text), "data-catalog.mdx does not say `All` is reserved"


def test_doctor_doc_lists_catalog_reserved_names():
    assert "catalog.reserved_names" in _read(os.path.join(DOCS, "doctor.mdx"))


def test_openapi_tap_and_pipeline_saves_document_the_reserved_word_400():
    text = _read(os.path.join(DOCS, "openapi.yaml"))
    assert len(re.findall(r"reserved and cannot be used as a catalog name|`All`[^\n]*reserved|reserved[^\n]*`All`", text)) >= 2, (
        "openapi.yaml does not document the reserved-word 400 on POST /api/v1/tap and POST /api/v1/pipeline")


def test_openapi_script_store_documents_changed():
    text = _read(os.path.join(DOCS, "openapi.yaml"))
    start = text.index("/api/v1/tap/script:")
    block = text[start:start + 12000]
    assert re.search(r"\n\s+changed:\s*\n", block), "POST /api/v1/tap/script's answer does not list `changed`"


def test_taps_doc_says_a_repeated_take_over_changes_nothing():
    text = _read(os.path.join(DOCS, "taps.mdx"))
    assert re.search(r"changed:\s*false", text), "taps.mdx does not describe the changed: false answer"


def test_audit_log_doc_describes_the_take_over_no_op_metadata():
    text = _read(os.path.join(DOCS, "audit-log.mdx"))
    assert "takeOver" in text and re.search(r"changed", text), "audit-log.mdx does not describe takeOver / changed"


def test_skill_version_bumped():
    text = _read(SKILL)
    m = re.search(r"^version:\s*(\d+)\.(\d+)\.(\d+)", text, re.MULTILINE)
    assert m, "no version in SKILL.md"
    assert tuple(int(x) for x in m.groups()) > SKILL_VERSION_BEFORE, m.group(0)
