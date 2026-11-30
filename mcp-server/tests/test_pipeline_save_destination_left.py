"""Story: Pipeline save: changing a destination says that the earlier table,
collection or prefix stays behind
(plans/stories/pipeline-destination-change-leaves-old-data.md), Acceptance (pytest).

A save that points a pipeline at a different table, collection, prefix, topic
or vector container is accepted (HTTP 200) and the body's `warnings` holds one
line per destination left. The MCP save sites must return that save as a
success and pass the line through (the line names a table or prefix the user
chose, which may itself spell a failure word), and the create_pipeline
description says a changed destination leaves the earlier data in place."""
import json
import os
import re
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import server  # noqa: E402


def _left(label):
    # The story's Decision 2 text, filled in.
    return ("This pipeline no longer writes to " + label + ". The data already there is kept and will not be "
            "removed when this pipeline is deleted; remove it yourself if it is no longer needed.")


PG_LINE = _left("postgres table datris.public.dc_old")
PREFIX_LINE = _left("object-store prefix dev-data.orders_lake")
# A table the user named may itself spell one of the failure words.
USER_NAMED_LINE = _left("postgres table datris.public.error_log_exception")


class _Server:
    def __init__(self, save_body):
        self.save_body = save_body
        self.posted = None

    def upload_content(self, path, content_b64, filename, data=None):
        assert path == "/api/v1/pipeline/generate"
        return json.dumps({
            "name": data["pipeline"],
            "source": {"fileAttributes": {"csvAttributes": {"delimiter": ","}}},
        })

    def call(self, method, path, timeout=300, **kwargs):
        if method == "post" and path == "/api/v1/pipeline":
            self.posted = kwargs.get("json")
            return self.save_body
        if method == "get" and path == "/api/v1/pipeline":
            name = kwargs.get("params", {}).get("pipeline")
            return json.dumps({
                "name": name,
                "destination": {"database": {"dbName": "datris", "schema": "public", "table": "dc_new", "usePostgres": True}},
            })
        return ""


def _install(monkeypatch, save_body):
    s = _Server(save_body)
    monkeypatch.setattr(server, "_upload_content", s.upload_content)
    monkeypatch.setattr(server, "_call", s.call)
    return s


@pytest.mark.parametrize("line", [PG_LINE, PREFIX_LINE, USER_NAMED_LINE])
def test_a_save_body_whose_warnings_hold_the_destination_left_line_is_returned_as_a_success(monkeypatch, line):
    body = json.dumps({"warnings": [line], "codegenScripts": []})
    assert not server._save_failed(body), body

    s = _install(monkeypatch, body)
    out = json.loads(server._dispatch("create_pipeline", {
        "pipeline": "dc_pg",
        "destination": "postgres",
        "table": "dc_new",
        "filename": "orders.csv",
        "content_text": "id,region\n1,east\n2,west\n",
    }))
    assert s.posted is not None, "pipeline config was never POSTed"
    assert "error" not in out, out
    assert out.get("status") == "Pipeline created", out
    assert out.get("warnings") == [line], out

    _install(monkeypatch, body)
    out = json.loads(server._dispatch("set_catalog", {"pipeline": "dc_pg", "catalog": "sales"}))
    assert "error" not in out, out
    assert out.get("warnings") == [line], out


def test_the_destination_left_line_wording_contains_no_error_or_exception():
    fixed = _left("")
    assert "error" not in fixed.lower(), fixed
    assert "exception" not in fixed.lower(), fixed


def _tool(name):
    for t in server._base_tools():
        if t.name == name:
            return t
    raise AssertionError(f"tool {name} not in _base_tools()")


def _norm(text):
    return re.sub(r"\s+", " ", text or "").replace("`", "").lower()


def test_the_pipeline_save_tool_description_says_a_changed_destination_leaves_the_earlier_data():
    desc = _norm(_tool("create_pipeline").description)
    sentence = "a changed destination leaves the earlier data in place"
    assert sentence in desc, "create_pipeline description lacks: " + sentence
    tail = desc[desc.index(sentence):]
    assert "warnings" in tail[:120], "the sentence must say the response reports it in warnings: " + tail[:120]
