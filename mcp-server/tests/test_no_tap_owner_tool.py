"""Story: Change a tap's owner from the UI (plans/stories/tap-change-owner-ui.md),
decision U7 and Acceptance "test_no_tap_owner_tool.py".

Changing a tap's owner is an administrator's action in the Catalog (and the
REST route); agents cannot do it. No MCP tool, no `datris` CLI command, no
MCP tool-route mapping and no agent skill text names the owner-change route
`/api/v1/tap/owner`. This passes today and pins that it stays so.
"""
import os
import re

HERE = os.path.dirname(os.path.abspath(__file__))
MCP_DIR = os.path.normpath(os.path.join(HERE, ".."))
REPO = os.path.normpath(os.path.join(MCP_DIR, ".."))

# "tap/owner" in any spelling a caller could build the path from:
# "/api/v1/tap/owner", "/tap/owner", "tap/owner?...".
ROUTE = re.compile(r"tap/owner\b")


def _hits(path):
    with open(path, encoding="utf-8") as f:
        return [(i + 1, line.rstrip()) for i, line in enumerate(f) if ROUTE.search(line)]


def _agent_facing_files():
    files = [
        os.path.join(MCP_DIR, "server.py"),
        os.path.join(MCP_DIR, "cli.py"),
        os.path.join(REPO, "datrisserver", "src", "main", "scala", "ai", "datris", "auth", "MCPToolRoutes.scala"),
    ]
    for root, _dirs, names in os.walk(os.path.join(REPO, "skills")):
        files.extend(os.path.join(root, n) for n in names if n.endswith((".md", ".mdx", ".py", ".json", ".txt")))
    return files


def test_no_mcp_tool_and_no_cli_command_references_tap_owner_route():
    files = _agent_facing_files()
    for required in files[:3]:
        assert os.path.isfile(required), "expected agent-facing file is missing: " + required
    found = {}
    for path in files:
        hits = _hits(path)
        if hits:
            found[os.path.relpath(path, REPO)] = hits
    assert found == {}, "agent-facing code names the owner-change route: %r" % found


def test_no_mcp_tool_is_named_for_changing_an_owner():
    with open(os.path.join(MCP_DIR, "server.py"), encoding="utf-8") as f:
        text = f.read()
    names = re.findall(r"def\s+([a-z_]*owner[a-z_]*)\s*\(", text)
    assert not [n for n in names if "tap" in n or "change" in n or "set" in n], names
