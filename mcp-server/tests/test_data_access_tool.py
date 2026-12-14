"""Story: Data access ledger 4: read it over REST, an agent tool, a UI view and
CSV; incident evidence uses it (plans/stories/access-ledger-api-mcp-ui.md) --
the MCP-server half: Decision 5 and the pytest Acceptance bullet
("list_data_access is in the catalog, sends each argument as the matching
query parameter, and its description names no proper nouns").

Contract pinned here (the story names the tool and the route; argument names
follow the existing snake_case -> camelCase convention, e.g. find_data's
include_unity_catalog -> includeUnityCatalog):

  list_data_access(since, until, actor, actor_type, key_owner, key_team,
                   dataset, pipeline, resolution, flagged, access_type,
                   outcome, limit, cursor)   -- every argument optional
  -> GET /api/v1/access-ledger with
     since, until, actor, actorType, keyOwner, keyTeam, dataset, pipeline,
     resolution, flagged ("true" / "false"), accessType, outcome, limit, cursor

The tool only relays: an argument that is absent or blank is not sent, and the
server's answer comes back unchanged (all logic stays in the server route).
Visibility (who may see the tool) is the server's MCPToolRoutes row, pinned in
MCPToolRoutesSpec; here only that the three catalog surfaces agree.

Modelled on test_incident_evidence_tools.py (`_tool` helper, stubbed `_call`)."""
import importlib.util
import json
import os
import re
import subprocess
import sys
from pathlib import Path

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import server  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
TOOL = "list_data_access"
ROUTE = "/api/v1/access-ledger"

# argument -> query parameter
ARGS = {
    "since": "since",
    "until": "until",
    "actor": "actor",
    "actor_type": "actorType",
    "key_owner": "keyOwner",
    "key_team": "keyTeam",
    "dataset": "dataset",
    "pipeline": "pipeline",
    "resolution": "resolution",
    "flagged": "flagged",
    "access_type": "accessType",
    "outcome": "outcome",
    "limit": "limit",
    "cursor": "cursor",
}


def _tool(name):
    for t in server._base_tools():
        if t.name == name:
            return t
    raise AssertionError(f"tool {name} not in _base_tools()")


SERVER_ANSWER = json.dumps({
    "enabled": True,
    "entries": [{"id": "65f0", "actor": {"type": "api-key", "label": "agent-one"}, "flagged": True}],
    "nextCursor": "65ef",
})


class _Captured:
    def __init__(self):
        self.calls = []

    def call(self, method, path, timeout=300, **kwargs):
        self.calls.append((method, path, kwargs))
        return SERVER_ANSWER


@pytest.fixture
def captured(monkeypatch):
    c = _Captured()
    monkeypatch.setattr(server, "_call", c.call)
    return c


def _params(captured):
    assert len(captured.calls) == 1, captured.calls
    method, path, kwargs = captured.calls[0]
    assert (method, path) == ("get", ROUTE), (method, path)
    return {k: str(v) for k, v in (kwargs.get("params") or {}).items()}


# ------------------------------------------------------------------ catalog

def test_list_data_access_is_in_the_catalog_with_every_filter_optional():
    t = _tool(TOOL)
    props = t.input_schema["properties"]
    assert set(ARGS) <= set(props), sorted(set(ARGS) - set(props))
    assert not t.input_schema.get("required"), t.input_schema.get("required")
    assert props["flagged"]["type"] == "boolean"
    assert props["limit"]["type"] == "integer"
    for a in set(ARGS) - {"flagged", "limit"}:
        assert props[a]["type"] == "string", (a, props[a])


def test_resolution_argument_lists_the_three_resolutions():
    p = _tool(TOOL).input_schema["properties"]["resolution"]
    allowed = set(p.get("enum") or []) or set(re.findall(r"exact|not-datris|unresolved", p.get("description", "")))
    assert {"exact", "not-datris", "unresolved"} <= allowed, p


# ------------------------------------------------------------------ dispatch

def test_list_data_access_sends_each_argument_as_the_matching_query_parameter(captured):
    args = {
        "since": "2026-12-01T00:00:00Z",
        "until": "2026-12-08T00:00:00Z",
        "actor": "agent-one",
        "actor_type": "api-key",
        "key_owner": "ann",
        "key_team": "risk",
        "dataset": "sales_orders",
        "pipeline": "sales_orders",
        "resolution": "not-datris",
        "flagged": True,
        "access_type": "rows",
        "outcome": "success",
        "limit": 25,
        "cursor": "65ef00000000000000000000",
    }
    out = server._dispatch(TOOL, args)
    got = _params(captured)
    want = {ARGS[k]: ("true" if v is True else str(v)) for k, v in args.items()}
    assert got == want, got
    assert out == SERVER_ANSWER, "the server's answer is relayed unchanged"


@pytest.mark.parametrize("arg", sorted(ARGS))
def test_each_argument_alone_is_its_one_query_parameter(captured, arg):
    value = {"flagged": True, "limit": 7}.get(arg, "v-" + arg)
    server._dispatch(TOOL, {arg: value})
    assert _params(captured) == {ARGS[arg]: "true" if value is True else str(value)}


def test_no_arguments_reads_the_first_page_with_no_filter(captured):
    server._dispatch(TOOL, {})
    assert _params(captured) == {}


def test_flagged_false_is_sent_as_false_not_dropped(captured):
    server._dispatch(TOOL, {"flagged": False})
    assert _params(captured) == {"flagged": "false"}


def test_blank_arguments_are_not_sent(captured):
    server._dispatch(TOOL, {"actor": "", "dataset": "   ", "key_team": None, "outcome": "failure"})
    assert _params(captured) == {"outcome": "failure"}


def test_values_are_passed_through_as_data(captured):
    # Filtering is the server's: the tool neither interprets nor rewrites a value.
    hostile = '{"$ne": null}'
    server._dispatch(TOOL, {"actor": hostile, "dataset": ".*(a+)+$"})
    assert _params(captured) == {"actor": hostile, "dataset": ".*(a+)+$"}


def test_the_tool_makes_one_read_and_no_other_call(captured):
    server._dispatch(TOOL, {"pipeline": "orders"})
    assert [(m, p) for (m, p, _) in captured.calls] == [("get", ROUTE)]


# ------------------------------------------------------------------ wording

_PROPER_NOUNS = re.compile(
    r"\b(datris|snowflake|databricks|bigquery|redshift|postgres(ql)?|mongo(db)?|qdrant|weaviate|milvus|chroma|pgvector|"
    r"sql\s*server|minio|s3|iceberg|unity\s*catalog|salesforce|stripe|shopify|github|twitter|reddit|"
    r"nasdaq|bloomberg|weather|crypto|bitcoin|stock|claude|openai|anthropic|polygon|yahoo|"
    r"alpha\s*vantage|google|slack|jira|hubspot|zendesk|hr|payroll|patient|finance|trading)\b",
    re.IGNORECASE,
)


def test_list_data_access_description_names_no_proper_nouns():
    t = _tool(TOOL)
    texts = [t.description] + [p.get("description", "") for p in t.input_schema.get("properties", {}).values()]
    # `not-datris` is a resolution value of the records, not a product name
    texts = [txt.replace("not-datris", "") for txt in texts]
    hits = [h if isinstance(h, str) else h[0] for txt in texts for h in _PROPER_NOUNS.findall(txt)]
    assert hits == [], hits


def test_list_data_access_description_says_what_it_reads():
    d = _tool(TOOL).description.lower()
    for word in ("read", "dataset", "newest first", "cursor"):
        assert word in d, (word, d)
    assert "flagged" in d or "not-datris" in d, d


def test_get_incident_evidence_no_longer_says_readers_need_audited_reads():
    # Story: "Grep mcp-server/server.py ... for text telling an agent that reads
    # are not recorded ... and correct any found". The blast radius readers now
    # come from the access ledger when it is on.
    d = _tool("get_incident_evidence").description.lower()
    assert "access ledger" in d, d


# ------------------------------------------------------------------ catalog surfaces

def _load_drift_script():
    spec = importlib.util.spec_from_file_location("check_mcp_tool_catalog", ROOT / "scripts" / "check-mcp-tool-catalog.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_tool_catalog_surfaces_list_list_data_access_and_drift_check_passes():
    mod = _load_drift_script()
    for surface in (mod.server_tools(), mod.routes_tools(), mod.ui_tools()):
        assert TOOL in surface
    r = subprocess.run([sys.executable, str(ROOT / "scripts" / "check-mcp-tool-catalog.py")], capture_output=True, text=True)
    assert r.returncode == 0, r.stdout + r.stderr


def test_routes_row_maps_the_tool_to_the_ledger_route():
    text = (ROOT / "datrisserver" / "src" / "main" / "scala" / "ai" / "datris" / "auth" / "MCPToolRoutes.scala").read_text()
    assert re.search(r'"list_data_access"\s*->\s*Mapped\("GET",\s*"/api/v1/access-ledger"\)', text), "MCPToolRoutes row"
