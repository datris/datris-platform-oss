"""Story: a per-pipeline or per-tap policy override applies on every route that
acts on it (plans/stories/pipeline-delete-policy-override-applies.md),
Acceptance "MCP":

- `delete_pipeline` sends `pipeline` as a query parameter and returns the
  server's 403 and 202 bodies unchanged (pins: pass before and after);
- `upload_data` sends the `pipeline` form field (pin);
- `delete_tap`, the ledger clears and the tap-state reset send ONE
  percent-encoded `name` for a name containing `&`, `#` or a space (fails today
  for `delete_tap`, the clear-all ledger call and the state reset: the name is
  pasted into the URL raw, so `&` splits it and `#` cuts it into a fragment).

The HTTP layer is stubbed at `requests` (no network); the URL the server would
receive is computed with `requests.Request(...).prepare()`, so a name sent
either quoted into the path or through `params=` is judged the same way."""
import json
import os
import sys
from urllib.parse import parse_qs, urlsplit

import pytest
import requests

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import server  # noqa: E402

DENIED = json.dumps({
    "error": "denied by agent policy",
    "errorKind": "policy_denied",
    "action": "pipeline:delete",
    "resource": "orders",
    "message": "The agent policy on this Datris instance does not allow agents to perform 'pipeline:delete'.",
})
HELD = json.dumps({
    "status": "pending_approval",
    "approvalId": "pa_1",
    "action": "pipeline:delete",
    "resourceType": "pipeline",
    "resource": "orders",
    "expiresAt": "2026-12-10T00:00:00Z",
    "duplicate": False,
    "message": "This action was NOT performed.",
})


class _Resp:
    def __init__(self, text, status=200):
        self.text = text
        self.status_code = status


class _Http:
    """Records every request the tool makes through `requests`."""

    def __init__(self, text="{}", status=200):
        self.calls = []
        self.text = text
        self.status = status

    def handler(self, method):
        def _send(url, **kwargs):
            self.calls.append((method, url, kwargs))
            return _Resp(self.text, self.status)
        return _send

    def install(self, monkeypatch):
        for m in ("get", "post", "put", "delete", "patch"):
            monkeypatch.setattr(requests, m, self.handler(m))
        return self


def _sent_url(method, url, kwargs):
    """The URL as it goes on the wire (path + query merged with params)."""
    return requests.Request(method.upper(), url, params=kwargs.get("params")).prepare().url


def _query(method, url, kwargs):
    parts = urlsplit(_sent_url(method, url, kwargs))
    return parts, parse_qs(parts.query, keep_blank_values=True)


@pytest.fixture
def http(monkeypatch):
    return _Http().install(monkeypatch)


# ------------------------------------------------------------------ delete_pipeline


def test_delete_pipeline_sends_pipeline_as_a_query_parameter(http):
    server._dispatch("delete_pipeline", {"pipeline": "orders"})
    assert len(http.calls) == 1, http.calls
    method, url, kwargs = http.calls[0]
    assert method == "delete"
    parts, q = _query(method, url, kwargs)
    assert parts.path.endswith("/api/v1/pipeline"), parts
    assert q.get("pipeline") == ["orders"], q
    assert not kwargs.get("data") and not kwargs.get("json"), "no body: " + repr(kwargs)


@pytest.mark.parametrize("status,body", [(403, DENIED), (202, HELD)])
def test_delete_pipeline_returns_the_servers_403_and_202_bodies_unchanged(monkeypatch, status, body):
    _Http(text=body, status=status).install(monkeypatch)
    out = server._dispatch("delete_pipeline", {"pipeline": "orders"})
    assert out == body


# ------------------------------------------------------------------ upload_data


def test_upload_data_sends_the_pipeline_form_field(http):
    import base64
    content = base64.b64encode(b"a,b\n1,2\n").decode()
    server._dispatch("upload_data", {"pipeline": "orders", "content": content, "filename": "orders.csv"})
    posts = [c for c in http.calls if c[0] == "post"]
    assert len(posts) == 1, http.calls
    _, url, kwargs = posts[0]
    assert urlsplit(url).path.endswith("/api/v1/pipeline/upload"), url
    assert (kwargs.get("data") or {}).get("pipeline") == "orders", kwargs.get("data")
    assert "file" in (kwargs.get("files") or {}), kwargs


# ------------------------------------------------------------------ one encoded `name`

NAMES = ["tap&x=1", "tap#frag", "tap name", "a&b #c d"]


def _one_name(http, expected_path, name):
    deletes = [c for c in http.calls if c[0] == "delete"]
    assert len(deletes) == 1, http.calls
    method, url, kwargs = deletes[0]
    parts, q = _query(method, url, kwargs)
    assert parts.path.endswith(expected_path), parts
    assert parts.fragment == "", "the name was cut into a URL fragment: " + _sent_url(method, url, kwargs)
    assert q.get("name") == [name], "expected exactly one name=%r, got %r from %s" % (name, q, _sent_url(method, url, kwargs))
    return q


@pytest.mark.parametrize("name", NAMES)
def test_delete_tap_sends_one_percent_encoded_name(http, name):
    server._dispatch("delete_tap", {"name": name})
    q = _one_name(http, "/api/v1/tap", name)
    assert set(q) == {"name"}, q


@pytest.mark.parametrize("name", NAMES)
def test_clear_all_ledger_sends_one_percent_encoded_name(http, name):
    server._dispatch("get_tap_ledger", {"name": name, "clear_all": True})
    q = _one_name(http, "/api/v1/tap/ledger", name)
    assert set(q) == {"name"}, q


@pytest.mark.parametrize("name", NAMES)
def test_clear_one_ledger_entry_sends_one_percent_encoded_name(http, name):
    server._dispatch("get_tap_ledger", {"name": name, "clear_uri": "s3://bucket/a&b.pdf"})
    q = _one_name(http, "/api/v1/tap/ledger", name)
    assert q.get("uri") == ["s3://bucket/a&b.pdf"], q


@pytest.mark.parametrize("name", NAMES)
def test_tap_state_reset_sends_one_percent_encoded_name(http, name):
    server._dispatch("set_tap_state", {"name": name, "reset": True})
    q = _one_name(http, "/api/v1/tap/state", name)
    assert set(q) == {"name"}, q
