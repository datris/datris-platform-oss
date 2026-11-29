"""Story: job status by pipeline name returns that pipeline's jobs
(plans/stories/status-pipelinename-filter.md).

The server now honours `pipelinename` on GET /api/v1/pipeline/status. The MCP
tool `get_job_status` must keep sending the name under that parameter, and a
name query must not ask for the rollup shape (that is for token queries)."""
import json
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import server  # noqa: E402


def _calls(monkeypatch, args):
    calls = []

    def fake_call(method, path, timeout=300, **kwargs):
        calls.append((method, path, kwargs))
        return json.dumps([{"status": "success", "pipelineToken": "t", "pipeline": "p"}])

    monkeypatch.setattr(server, "_call", fake_call)
    server._dispatch("get_job_status", args)
    return calls


def test_get_job_status_with_pipeline_name_sends_pipelinename_and_no_rollup_flag(monkeypatch):
    calls = _calls(monkeypatch, {"pipeline_name": "some_pipeline"})
    assert len(calls) == 1
    method, path, kwargs = calls[0]
    assert method == "get"
    assert path == "/api/v1/pipeline/status"
    params = kwargs.get("params") or {}
    assert params.get("pipelinename") == "some_pipeline"
    assert "withrollup" not in params
    assert "pipelinetoken" not in params


def test_get_job_status_with_pipeline_name_and_page_sends_both(monkeypatch):
    calls = _calls(monkeypatch, {"pipeline_name": "some_pipeline", "page": 2})
    params = calls[0][2].get("params") or {}
    assert params == {"pipelinename": "some_pipeline", "page": 2}
