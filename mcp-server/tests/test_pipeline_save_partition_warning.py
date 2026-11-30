"""Story: object store partitions (plans/stories/iceberg-partition-spec-is-the-guard.md).

A save that changes which columns `partitionBy` names on an existing
object-store pipeline is accepted (HTTP 200) and the body's `warnings` holds
one line saying what the change will and will not do. The MCP save sites must
return that save as a success and pass the line through: the line names
user-chosen columns and prefixes, so the body must not be judged by the
legacy `error`/`exception` substring check."""
import json
import os
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import server  # noqa: E402

# The server's texts (story Decision 2(a), reworded after the Docker e2e: no
# partition list is named), filled in.
ICEBERG_LINE = (
    "The Iceberg table at datris/orders_lake keeps the partitioning it already has; this edit does "
    "not repartition it, and the new partitionBy takes effect only if the table is rebuilt "
    "(deleteBeforeWrite, or delete the data and re-register)."
)
PARQUET_LINE = (
    "Files already at datris/orders_lake keep the partitioning they already have; this edit does not "
    "repartition them. New files are written with the new partitionBy, and readers may not read both "
    "layouts together."
)
# A prefix the user named may itself spell one of the failure words.
USER_NAMED_LINE = (
    "Files already at datris/error_exception_log keep the partitioning they already have; this edit "
    "does not repartition them. New files are written with the new partitionBy, and readers may not "
    "read both layouts together."
)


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
                "destination": {"objectStore": {"prefixKey": "orders_lake", "fileFormat": "iceberg", "partitionBy": ["region"]}},
            })
        return ""


def _install(monkeypatch, save_body):
    s = _Server(save_body)
    monkeypatch.setattr(server, "_upload_content", s.upload_content)
    monkeypatch.setattr(server, "_call", s.call)
    return s


@pytest.mark.parametrize("line", [ICEBERG_LINE, PARQUET_LINE, USER_NAMED_LINE])
def test_a_save_body_whose_warnings_hold_the_partition_line_is_returned_as_a_success(monkeypatch, line):
    body = json.dumps({"warnings": [line], "codegenScripts": []})
    assert not server._save_failed(body), body

    s = _install(monkeypatch, body)
    out = json.loads(server._dispatch("create_pipeline", {
        "pipeline": "orders",
        "destination": "objectstore",
        "prefix": "orders_lake",
        "fileFormat": "iceberg",
        "partitionBy": ["year"],
        "filename": "orders.csv",
        "content_text": "id,region,year\n1,east,2026\n2,west,2026\n",
    }))
    assert s.posted is not None, "pipeline config was never POSTed"
    assert "error" not in out, out
    assert out.get("status") == "Pipeline created", out
    assert out.get("warnings") == [line], out

    _install(monkeypatch, body)
    out = json.loads(server._dispatch("set_catalog", {"pipeline": "orders", "catalog": "sales"}))
    assert "error" not in out, out
    assert out.get("warnings") == [line], out


@pytest.mark.parametrize("line", [ICEBERG_LINE, PARQUET_LINE])
def test_the_partition_line_wording_contains_no_error_or_exception(line):
    assert "error" not in line.lower(), line
    assert "exception" not in line.lower(), line
