"""Story: a tap's script reference and secret are used only by a caller
entitled to them, and review needs update permission (enforcement)
(plans/stories/tap-save-references-in-scope-enforced.md), the MCP text half.

The server now refuses a tap whose script sits outside the tap script area
(400 naming `tap-scripts/`) on save, test, version restore and run, and
refuses a key limited to a catalog or to what it created a save, test,
generate or run with a tap secret its tap access does not cover (403 naming
`tap:read`). The MCP server adds no client-side check; the tools that reach
these paths tell the agent what the refusal means and what to do. No tool
maps to the review route.

Pinned: `server._base_tools()` returns the tool list (same seam as
test_tap_secret_scope_text.py)."""
import os
import re
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import server  # noqa: E402


def _tool(name):
    for t in server._base_tools():
        if t.name == name:
            return t
    raise AssertionError(f"tool {name} not in _base_tools()")


@pytest.mark.parametrize("tool_name", ["run_tap", "test_tap", "update_tap", "restore_tap_version"])
def test_tool_names_the_tap_script_area_refusal(tool_name):
    d = _tool(tool_name).description
    assert "tap-scripts/" in d, d
    assert re.search(r"\b400\b", d), d


@pytest.mark.parametrize("tool_name", ["run_tap", "test_tap", "update_tap"])
def test_tool_says_a_limited_key_is_refused_an_uncovered_secret(tool_name):
    d = _tool(tool_name).description
    assert re.search(r"\b403\b", d) and "tap:read" in d, d
    assert re.search(r"secret", d, re.IGNORECASE), d


def test_create_tap_secret_name_says_a_limited_key_names_only_a_covered_tap_secret():
    d = _tool("create_tap").input_schema["properties"]["secret_name"]["description"]
    assert re.search(r"limited to a catalog or to what it created", d), d
    assert "403" in d and "tap:read" in d, d


def test_restore_tap_version_says_a_limited_key_restores_only_its_own_or_a_readable_tap_script():
    d = _tool("restore_tap_version").description
    assert re.search(r"this tap's own script or that of a tap the key may read", d), d


def test_no_tool_text_names_the_review_route():
    for t in server._base_tools():
        assert "/tap/review" not in (t.description or ""), t.name
