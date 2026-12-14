#!/usr/bin/env python3
"""
Datris MCP Server

MCP server for AI-driven data platform operations — ingest, validate, transform,
analyze, and query data from enterprise sources. Nearly 90 tools covering ETL orchestration,
AI-generated data quality rules (Python codegen via LLM), vector database search,
and secrets-managed connectivity. Supports PostgreSQL, MongoDB, Snowflake, Databricks,
Microsoft SQL Server, Kafka, S3/MinIO, HashiCorp Vault, and vector stores (Qdrant, Weaviate, Milvus, Chroma,
pgvector).

Usage:
    pip install -r requirements.txt

    # stdio mode (for Claude Desktop / Claude Code)
    python server.py

    # SSE mode (for Docker / remote agents)
    python server.py --sse --port 3000

    # Streamable HTTP mode (for Smithery / remote clients)
    python server.py --streamable-http --port 3000
"""

import argparse
import asyncio
import contextvars
import json
import os
import re
import sys
import threading
import time
import urllib.parse
import uuid
from collections import deque
from typing import Any

import anyio
import jsonschema
import requests
from dotenv import load_dotenv
from mcp.server import Server
from mcp.server.context import ServerRequestContext
from mcp.types import (
    CallToolRequestParams,
    CallToolResult,
    ListResourcesResult,
    ListToolsResult,
    PaginatedRequestParams,
    ReadResourceRequestParams,
    ReadResourceResult,
    Resource,
    TextContent,
    TextResourceContents,
    Tool,
)

load_dotenv()

DATRIS_API_URL = os.getenv("DATRIS_API_URL", "http://localhost:8080")
REQUIRE_API_KEY = os.getenv("REQUIRE_API_KEY", "").lower() in ("true", "1", "yes")
WEBSITE_URL = os.getenv("WEBSITE_URL", "https://datris.ai")

# Per-session API key for SSE/HTTP connections
_session_api_key: contextvars.ContextVar[str] = contextvars.ContextVar("_session_api_key", default="")
# The human an in-platform chat (Assistant / Ops / Catalog) is acting for,
# relayed from the `X-Datris-On-Behalf-Of` header the Datris server sends on
# its /mcp calls. Forwarded verbatim on every REST hop so the platform's audit
# log and version history attribute the action to the person, not to the
# shared `ui` key. The server only honors it from the `ui` key; any other
# caller sending it is ignored (and logged) there.
_session_on_behalf_of: contextvars.ContextVar[str] = contextvars.ContextVar("_session_on_behalf_of", default="")
# Per-session id used for agent-monitor attribution
_session_id: contextvars.ContextVar[str] = contextvars.ContextVar("_session_id", default="")

# The optional `reason` argument of the current mutating tool call, forwarded
# to the platform as X-Datris-Reason (audit metadata + approval cards).
_call_reason: contextvars.ContextVar[str] = contextvars.ContextVar("_call_reason", default="")

# Incident id forwarded by the platform's recovery agent (its MCP calls carry
# X-Datris-Incident) so the REST hop lands in the audit log under the incident.
_session_incident: contextvars.ContextVar[str] = contextvars.ContextVar("_session_incident", default="")

# Agent-monitor: in-process activity buffer + session tracker.
# Ephemeral; cleared on restart. Safe to read via a plain lock.
_activity_buffer: deque = deque(maxlen=200)
_activity_sessions: dict[str, dict[str, Any]] = {}
_activity_lock = threading.Lock()
# Zombie-session reaper threshold. _activity_session_open/close already track
# the real SSE/HTTP connection lifecycle, so this is just a safety net for
# sessions whose close handler never fires (server crash, stdio bridge oddities).
# Keep it well above any realistic gap between tool calls — an agent thinking
# between user prompts should not disappear from the monitor.
SESSION_IDLE_SECS = 600


_PREVIEW_ARG_KEYS = [
    "pipeline", "tap", "name", "collection", "query", "question",
    "text", "limit", "top_k", "page", "file", "filename",
]
_PREVIEW_VALUE_MAX = 40
_PREVIEW_MAX = 140


def _build_args_preview(args: Any) -> str:
    if not isinstance(args, dict):
        return ""
    parts: list[str] = []
    for key in _PREVIEW_ARG_KEYS:
        if key not in args:
            continue
        val = args[key]
        if isinstance(val, (dict, list)):
            s = "…"
        else:
            s = str(val).replace("\n", " ").strip()
            if len(s) > _PREVIEW_VALUE_MAX:
                s = s[:_PREVIEW_VALUE_MAX - 1] + "…"
        parts.append(f"{key}={s}")
        if len(parts) == 3:
            break
    preview = ", ".join(parts)
    if len(preview) > _PREVIEW_MAX:
        preview = preview[:_PREVIEW_MAX - 1] + "…"
    return preview


def _pretty_json(value: Any, max_chars: int | None = None) -> str:
    """Pretty-print a Python object as indented JSON. When max_chars is set,
    truncate with an ellipsis; pass None to keep the full string."""
    try:
        s = json.dumps(value, indent=2, default=str)
    except Exception:
        s = str(value)
    if max_chars is not None and len(s) > max_chars:
        s = s[:max_chars] + "\n…"
    return s


def _pretty_json_text(text: str, max_chars: int | None = None) -> str:
    """Pretty-print a string that may or may not already be JSON.
    Falls back to the raw string if parsing fails. When max_chars is set,
    truncate with an ellipsis; pass None to keep the full string."""
    if not text:
        return ""
    try:
        parsed = json.loads(text)
        s = json.dumps(parsed, indent=2, default=str)
    except Exception:
        s = text
    if max_chars is not None and len(s) > max_chars:
        s = s[:max_chars] + "\n…"
    return s


def _record_count_from_result(result_text: str) -> int | None:
    try:
        parsed = json.loads(result_text)
    except Exception:
        return None
    if isinstance(parsed, list):
        return len(parsed)
    if isinstance(parsed, dict):
        for key in ("pipelines", "taps", "results", "items", "records", "data", "rows"):
            val = parsed.get(key)
            if isinstance(val, list):
                return len(val)
    return None


def _read_client_info(ctx: Any) -> tuple[str, str]:
    """Read MCP client info (name, version) from the request context the SDK
    hands each handler. SDK 2.x exposes `client_info` on
    InitializeRequestParams; `clientInfo` is the legacy attribute name.
    Returns ("", "") when unavailable (no context, or no initialize params)."""
    try:
        if ctx is None:
            return ("", "")
        session = getattr(ctx, "session", None)
        if session is None:
            return ("", "")
        params = getattr(session, "client_params", None)
        if params is None:
            return ("", "")
        ci = getattr(params, "client_info", None) or getattr(params, "clientInfo", None)
        if ci is None:
            return ("", "")
        name = getattr(ci, "name", "") or ""
        version = getattr(ci, "version", "") or ""
        return (name, version)
    except Exception:
        return ("", "")


def _activity_record(session_id: str, tool: str, status: str, latency_ms: int, api_key: str,
                     args: Any, result_text: str, error_msg: str, ctx: Any = None) -> None:
    now = time.time()
    api_key_hint = api_key[:6] if api_key else ""
    client_name, client_version = _read_client_info(ctx)
    args_preview = _build_args_preview(args)
    args_full = _pretty_json(args) if args else ""
    response_preview = ""
    response_size = 0
    if result_text:
        response_size = len(result_text)
        response_preview = _pretty_json_text(result_text)
    record_count = _record_count_from_result(result_text) if status == "ok" else None
    error = ""
    if error_msg:
        error = error_msg if len(error_msg) <= 300 else error_msg[:300] + "…"

    with _activity_lock:
        _activity_buffer.append({
            "ts": now,
            "session_id": session_id,
            "tool": tool,
            "status": status,
            "latency_ms": latency_ms,
            "api_key_hint": api_key_hint,
            "client_name": client_name,
            "client_version": client_version,
            "args_preview": args_preview,
            "args_full": args_full,
            "response_preview": response_preview,
            "response_size": response_size,
            "record_count": record_count,
            "error": error,
        })
        sess = _activity_sessions.get(session_id)
        if sess is None:
            _activity_sessions[session_id] = {
                "session_id": session_id,
                "first_seen": now,
                "last_seen": now,
                "call_count": 1,
                "api_key_hint": api_key_hint,
                "client_name": client_name,
                "client_version": client_version,
            }
        else:
            sess["last_seen"] = now
            sess["call_count"] += 1
            if api_key_hint:
                sess["api_key_hint"] = api_key_hint
            if client_name and not sess.get("client_name"):
                sess["client_name"] = client_name
                sess["client_version"] = client_version


def _activity_session_open(session_id: str, api_key: str) -> None:
    now = time.time()
    api_key_hint = api_key[:6] if api_key else ""
    with _activity_lock:
        _activity_sessions[session_id] = {
            "session_id": session_id,
            "first_seen": now,
            "last_seen": now,
            "call_count": 0,
            "api_key_hint": api_key_hint,
        }


def _activity_session_close(session_id: str) -> None:
    with _activity_lock:
        _activity_sessions.pop(session_id, None)


def _activity_clear() -> None:
    """Wipe the activity buffer. Live session rows are left untouched —
    those represent currently-connected MCP clients, not historical events."""
    with _activity_lock:
        _activity_buffer.clear()


def _activity_snapshot(since: float) -> dict[str, Any]:
    now = time.time()
    with _activity_lock:
        active_sessions = [
            s for s in _activity_sessions.values()
            if (now - s["last_seen"]) < SESSION_IDLE_SECS
        ]
        calls = [c for c in _activity_buffer if c["ts"] > since]
        return {
            "server_time": now,
            "sessions": sorted(active_sessions, key=lambda s: s["first_seen"]),
            "calls": calls,
        }

# ---------------------------------------------------------------------------
# Destination availability — INJECTION, NOT INSTRUCTION
#
# Install-time selection can disable bundled services (e.g. run without
# Postgres) and Snowflake/Databricks/SQL Server are configured optionally, so the set of
# structured destinations worth OFFERING varies per deployment. The rule:
# never tell the model "check availability before offering" — a conditional
# offer flickers, because at question-time the model hasn't checked and the
# options silently vanish. Instead the harness resolves availability HERE and
# bakes the concrete list into the instruction text; the model unconditionally
# offers everything its instructions name. Any literal example enumerating
# destinations must be rendered from this same list — the model mimics an
# example's enumeration over the prose rule.
#
# FAIL-OPEN: on any error/timeout fetching availability, use the FULL
# six-destination set. A blip must never hide destinations.
# ---------------------------------------------------------------------------

ALL_STRUCTURED_DESTINATIONS = ("postgres", "mongodb", "objectstore", "snowflake", "databricks", "sqlserver")
# The subset that create_pipeline treats as the STRUCTURED (database) category —
# objectstore is its own category in the instruction texts.
_STRUCTURED_DB_DESTINATIONS = ("postgres", "mongodb", "snowflake", "databricks", "sqlserver")

DESTINATIONS_CACHE_TTL_SECS = 60
DESTINATIONS_FETCH_TIMEOUT_SECS = 3

_dest_cache: dict[str, Any] = {"names": None, "fetched_at": 0.0}
_dest_cache_lock = threading.Lock()


def _available_structured_destinations() -> list[str]:
    """Structured destinations available in this deployment, per
    GET /api/v1/destinations/available. Cached in-process for
    DESTINATIONS_CACHE_TTL_SECS. Never raises and never returns an empty
    list — any fetch/parse problem fails open to ALL_STRUCTURED_DESTINATIONS."""
    now = time.time()
    with _dest_cache_lock:
        cached = _dest_cache["names"]
        if cached is not None and (now - _dest_cache["fetched_at"]) < DESTINATIONS_CACHE_TTL_SECS:
            return cached

    names = None
    try:
        resp = requests.get(
            f"{DATRIS_API_URL}/api/v1/destinations/available",
            headers=_headers(),
            timeout=DESTINATIONS_FETCH_TIMEOUT_SECS,
        )
        if resp.status_code == 200:
            parsed = json.loads(resp.text)
            if isinstance(parsed, list):
                filtered = [n for n in ALL_STRUCTURED_DESTINATIONS if n in parsed]
                if filtered:
                    names = filtered
    except Exception:
        names = None
    if names is None:
        # Fail open — a blip must never hide destinations.
        names = list(ALL_STRUCTURED_DESTINATIONS)

    with _dest_cache_lock:
        _dest_cache["names"] = names
        _dest_cache["fetched_at"] = time.time()
    return names


_env_label_cache: dict[str, Any] = {"label": None, "fetched_at": None}
_env_label_cache_lock = threading.Lock()


def _environment_label() -> str | None:
    """The operator's environment label (DATRIS_ENV on the server), per the
    `environmentLabel` field of GET /api/v1/version. Cached in-process for
    DESTINATIONS_CACHE_TTL_SECS, like the destinations cache. Never raises:
    a missing key (older server), an HTTP error, a connection failure or a
    non-JSON body all yield None, so a /version problem never blocks a
    session or a tool call."""
    now = time.time()
    with _env_label_cache_lock:
        fetched_at = _env_label_cache["fetched_at"]
        if fetched_at is not None and (now - fetched_at) < DESTINATIONS_CACHE_TTL_SECS:
            return _env_label_cache["label"]

    label = None
    try:
        resp = requests.get(
            f"{DATRIS_API_URL}/api/v1/version",
            headers=_headers(),
            timeout=DESTINATIONS_FETCH_TIMEOUT_SECS,
        )
        if resp.status_code == 200:
            parsed = json.loads(resp.text)
            if isinstance(parsed, dict):
                value = parsed.get("environmentLabel")
                if isinstance(value, str) and value.strip():
                    label = value.strip()
    except Exception:
        label = None

    with _env_label_cache_lock:
        _env_label_cache["label"] = label
        _env_label_cache["fetched_at"] = time.time()
    return label


def _environment_prefix(label: str | None) -> str:
    """The opening instructions paragraph naming the environment, or "" when
    no label is set. Generic wording only: no domains, no proper nouns."""
    if not label:
        return ""
    text = f"You are connected to the **{label}** environment. Name it when you report a change."
    if label.lower() == "production":
        text += (
            " Every create, update, delete, run or restore here changes production;"
            " confirm with the user before calling a mutating tool."
        )
    return text + "\n\n"


def _structured_db_destinations_text(names: list[str]) -> str:
    """Comma-joined database-category subset, e.g. 'postgres, mongodb'.
    Falls back to the full subset rather than rendering an empty list."""
    subset = [n for n in _STRUCTURED_DB_DESTINATIONS if n in names]
    return ", ".join(subset or _STRUCTURED_DB_DESTINATIONS)


def _structured_offer_destinations_text(names: list[str]) -> str:
    """Comma-joined full offer set (all six names), canonical order."""
    subset = [n for n in ALL_STRUCTURED_DESTINATIONS if n in names]
    return ", ".join(subset or ALL_STRUCTURED_DESTINATIONS)


_LIVE_READ_OFFER = (
    " Also name Live Read (the `scratch` destination) in the same question, with one line: "
    "it hands the rows back once and lands nothing; skip it when the user asked for a schedule."
)


def _live_read_offer_text(names: list[str]) -> str:
    """The Live Read sentence for the DESTINATION OFFERING RULE. Live Read
    (scratch) writes its result to the object store, so it is only offered
    when objectstore is available (mirrors the UI's isDestAvailable('scratch'))."""
    return _LIVE_READ_OFFER if "objectstore" in names else ""


def _render_destination_templates(text: str, names: list[str] | None = None) -> str:
    """Substitute the destination-list placeholders in an instruction text.
    With names=None, resolves availability (cached, fail-open)."""
    if names is None:
        names = _available_structured_destinations()
    return (
        text
        .replace("{{STRUCTURED_DB_DESTINATIONS}}", _structured_db_destinations_text(names))
        .replace("{{STRUCTURED_OFFER_DESTINATIONS}}", _structured_offer_destinations_text(names))
        .replace("{{LIVE_READ_OFFER}}", _live_read_offer_text(names))
    )


def _render_instructions() -> str:
    return _environment_prefix(_environment_label()) + _render_destination_templates(_INSTRUCTIONS_TEMPLATE)


# Mutating / restoring tools whose JSON-object responses name the environment
# they just changed (multi-env story 2b). Read tools and run_* are left alone.
_ECHO_ENVIRONMENT_TOOLS = frozenset({
    "restore_catalog",
    "delete_catalog",
    "delete_pipeline",
    "delete_tap",
    "delete_tap_secret",
    "update_tap",
    "update_secret",
    "restore_tap_version",
    "restore_pipeline_version",
    "restore_script_version",
})


def _echo_environment(result_text: str, label: str | None) -> str:
    """Add "environment": label to a JSON-object, non-error result. Anything
    else (no label, non-JSON, non-object, an error body) is returned verbatim."""
    if not label:
        return result_text
    try:
        parsed = json.loads(result_text)
    except (TypeError, ValueError):
        return result_text
    if not isinstance(parsed, dict) or "error" in parsed:
        return result_text
    parsed["environment"] = label
    return json.dumps(parsed)


_INSTRUCTIONS_TEMPLATE = """\
Datris is the data control plane for AI agents. It ingests, validates, transforms, and routes data to databases, message queues, object stores, and vector stores — all driven by configurations you create and manage programmatically. You don't just move data: you build the pipelines and taps, run and verify them, query the results back, manage credentials, and can view, diff, and roll definitions back to any prior version. Pipelines define how data is processed and where it lands; taps pull data into a pipeline from external APIs, websites, files, or databases, on demand or on a schedule.

FIRST-RESPONSE RULE (read this before anything else):
When the user makes ANY data-related ask — "I'm looking for X", "can you get me Y", "do you have Z", "I need data about W", "help me ingest...", or anything similar — on the first data-related ask of a conversation your FIRST tool call MUST be `list_pipelines` AND `list_taps`. If this conversation already contains those results, reuse them; only re-list after something was created or changed. Do this BEFORE generating any text reply. Do this BEFORE suggesting external sources or APIs. Do this BEFORE asking clarifying scope questions. The user is connected to a Datris environment that likely already has the data they want — assume YES until your tool calls prove otherwise.

After those calls return, anchor your reply in what exists: "There's already a `<name>` pipeline doing X — does that cover your need, or do you want to extend it / add Y / pick a different source?" Only enumerate external API options after you've confirmed nothing in the platform already covers the ask. A generic options menu drawn from training data wastes the user's time when the answer is sitting in their own environment.

If the user is asking to SEE / LIST / SHOW data ("list the X for all Y", "what's in the X table", "show me the rows / documents") and a relevant pipeline already exists in the list response, go straight to the query tools that match its destination — `query_mongodb`, `query_postgres`, `query_natural`, `query_objectstore` (columnar files or Iceberg tables in MinIO or AWS S3), `query_snowflake` (Snowflake destinations), `query_databricks` (Databricks destinations), `query_sqlserver` (SQL Server destinations), or the vector `search_*` tools — and answer with actual data. Do NOT re-run setup tools (`list_pipelines`, `create_pipeline`, `test_tap`, `run_tap`) when the user's ask is "read existing data" — that's read-from-destination, not re-do setup.

How to find a "relevant pipeline" in the list response: the response begins with a `names` array — scan EVERY entry (the match may be at the end of a long list) for any name whose substring matches a keyword from the user's request. Hyphens, underscores, and case are interchangeable for matching. If any name matches, the pipeline EXISTS — do not announce "I don't see any …" or ask the user to clarify scope, provider, schedule, or data shape. Call the destination's query tool. Only when zero names match should you treat the resource as missing. When the user's data is already in the platform, query it and show what's there — do not collect setup parameters for a pipeline that already exists.

SCHEDULING RULE (read this before suggesting any recurring/timely workflow):
If the user mentions ANY recurrence cue — "nightly", "daily", "hourly", "every morning", "weekly", "at market open", "on a schedule", "recurring", "on a timely basis", "keep this up to date", "refresh this every X" — set a `cron_expression` on the relevant tap via `create_tap` (when first creating) or `update_tap` (when wiring an existing tap). The Datris platform runs the scheduler — once you set `cron_expression`, the tap fires automatically on that cadence, with the same publisherToken + get_tap_logs verification path as manual runs.
DO NOT respond with shell snippets, cron jobs, Airflow DAGs, or any other external scheduler that just invokes the CLI or the API on a timer. That defeats the platform: the user delegated both "what data" and "when it refreshes" to Datris. Handing back a "run this every night at 9pm" command pushes operational burden the user already chose to offload. The schedule lives on the tap.
A Datris cron is Quartz: 6 fields — seconds minutes hours day-of-month month day-of-week, plus an optional year (`0 0 * * * ?` = hourly). The 5-field Unix cron every online cron reference shows (`*/1 * * * *`) is refused with HTTP 400 whose `error` quotes the 6-field equivalent — resend that exact expression, do not invent another one.
After setting the schedule, tell the user what you set — name the tap, give the cron expression, and translate it to plain English (e.g. "runs daily at 5:30am") — then offer to adjust the cadence or chain related taps.

VALIDATION RULE (read this before the first run of any new or updated tap):
Before calling `run_tap` AND before setting `cron_expression` on a tap whose script has not yet been validated, you MUST call `test_tap`. This applies to:
  - Any tap just created via `create_tap` (whether AI-generated from `instruction` or user-supplied via `script`)
  - Any tap whose script was just replaced (call `create_tap` again with the same name and a new `script` or `instruction` — create_tap upserts by name)
If `test_tap` fails, fix the script (call `create_tap` again with a corrected `instruction` or revised `script`) and re-test until it succeeds. ONLY THEN call `run_tap` or set `cron_expression`. Setting a cron on an untested script ships a guaranteed-bad nightly run; the user delegated the schedule to Datris, not the validation to luck.
The platform ENFORCES this: saving a tap with a `cron_expression` whose current script (or HTTP endpoint) has not passed `test_tap` is refused with HTTP 409 and an `error` naming the tap. Remedy, in order: save the tap without `cron_expression` (`create_tap` with no cron), call `test_tap` until it succeeds, then `update_tap` with the `cron_expression`. Changing the script under an existing cron is refused the same way until the new script is re-tested. To replace the script of a SCHEDULED tap, clear the cron via `update_tap` (empty `cron_expression`) FIRST, then `create_tap` with the new script, `test_tap`, then `update_tap` with the cron — re-calling `create_tap` without a cron does not help, because the STORED tap still has its cron.
Existing taps that have run successfully do NOT need a fresh `test_tap` for cadence-only changes (`cron_expression`, `target_pipeline`, `enabled` toggle) — only when the script itself just changed.

KEEP-OR-READ-LIVE RULE (read this before choosing a destination):
Live Read (`destination: {"scratch": {}}`) hands the rows back without landing them: the run goes through data quality and transformation, and the rows come back to you instead of being written anywhere. If the user wants the data kept, observed, queried later, or refreshed on a schedule, use a real destination — exactly as today, offering the structured set the way the destination-offering rule below describes. If the user (or you, on your own initiative) wants an answer now, a validation result, or a transformed view and has no reason to keep the rows, create a Live Read pipeline (`destination: {"scratch": {}}`) instead: run it, poll `get_pipeline_status` until `rollup.allDone` is true, then read the rows straight off the rollup's `resultPreview`; call `get_pipeline_result` only when `resultTruncated` is true and you need the rest. An answer with no jobs (`rollup.jobs` empty) means the token has no runs available to you, so stop polling and report that. NEVER create a table just to read rows back once. Live Read results are never catalogued or queryable later and expire after the retention window, so read them promptly. If the rows turn out to be worth keeping, promote the pipeline later with `update_pipeline` (change the destination from `scratch` to a real one) — the tap, its schedule, and its incremental cursor do not move.

EVIDENCE RULE (read this before summarizing what you did):
NEVER narrate a create / update / delete / run operation as completed unless the corresponding tool call appears in THIS turn. The collapsed tool-call blocks in your message are the ONLY evidence that work actually happened — your prose must match them. Specifically:
  - If you intended to set up a pipeline + tap but only called `create_tap`, do NOT write "pipeline and tap are live." Write what's true: "tap created; pipeline still needs to be created" and then call `create_pipeline`.
  - If a tool call returned an error or unexpected response, do NOT paper it over with confident success language. Surface the actual response shape (error string, persistedReason, etc.) and decide the next step from that.
  - After multi-step setups (e.g., create tap → test → create pipeline → run), enumerate explicitly what completed and what didn't BEFORE summarizing. "Pipeline X: created ✓. Tap Y: created ✓, tested ✓ (7 records). Tap not yet run — say the word."
  - When in doubt — when you intended to do N steps and you can't enumerate the N tool calls in this turn — STOP and verify. Call `list_pipelines` / `list_taps` / `get_tap` to ground yourself in actual platform state before claiming anything is done.
  - "Run it again" means CALL THE TOOL AGAIN. A repeated request ("run it again", "try once more", "re-test it") is a new operation: make the fresh `run_tap`/`test_tap` call and report THAT call's result. NEVER answer from the previous run's outcome — a run that returned 0 records five minutes ago says nothing about what a run NOW would return (sources refresh continuously; that's the entire premise of incremental taps). If the call wasn't made, the only honest report is "I didn't run it" — not a forecast dressed as a result.
  - When the verification call FINDS the resource (the pipeline / tap / collection / table is present in the list response), it exists — full stop. Do NOT retract a previous-turn claim that it was created, do NOT apologize for confabulating, and do NOT re-create it. Skim the response for the name you're looking for; if it's there, treat it as real and move on to the user's current ask. The EVIDENCE RULE prevents fake claims of success — it does NOT require retracting true claims just because they happened in a previous turn.
The user trusts your narrative as a proxy for the platform state. Confabulating "done" when only some of it is done corrupts that trust and creates failure modes (a cron set on a tap whose pipeline doesn't exist; a "run now" call against a pipeline that was never created). Be honest about what happened in THIS turn, even if it's less than the user asked for — they can redirect, but only if your report is true.

APPROVAL RULE (agent policy):
Some actions on this instance may be gated by the platform's agent policy. When a mutating tool returns `status: pending_approval`, the action was NOT performed — it is queued for a person to approve. Tell the user plainly that it is waiting for approval in Datris (Activity → Approvals), quote the `approvalId`, and either poll `get_approval` (with `wait_seconds` between polls) or offer to check back later. Never re-issue the action to "retry" it (you get the same id back), never describe it as done, and never ask the user for an API key or credential to get around the gate. `status: 403` with `errorKind: policy_denied` means the action is refused for agents on this instance — report that and stop. Call `get_agent_policy` before a delete or destination-schema change if you want to know in advance whether it will queue.

DESTINATION OFFERING RULE (structured data):
The structured destinations available in this deployment are: {{STRUCTURED_OFFER_DESTINATIONS}}. When the user wants to ingest structured/tabular data and has not named a destination, offer exactly this set — name every one of them in your question, with no silent defaults and no destinations outside this list. This list was resolved by the platform and baked into this text at session start — do NOT probe or re-check availability before offering, and do NOT drop an option just because you haven't seen it used yet. (If the user explicitly asks about a destination that is not in the list, you may still explain how it works and what configuring it requires.){{LIVE_READ_OFFER}}

A pipeline config has two required sections: source and destination. Keep configs simple: source + destination only.

NEVER rules:
  - NEVER respond to the first data-related ask of a conversation without first calling list_pipelines and list_taps (see FIRST-RESPONSE RULE above); if this conversation already contains those results, reuse them
  - NEVER respond to a recurrence/timely ask with shell commands, external cron, or off-platform schedulers — set a `cron_expression` on the tap (see SCHEDULING RULE above)
  - NEVER call `run_tap` or set `cron_expression` on a tap whose current script hasn't been validated by a successful `test_tap` (see VALIDATION RULE above)
  - NEVER retry a 409 from `create_tap`/`update_tap` with the same cron — it means the script is untested; save without the cron, `test_tap`, then `update_tap` with the cron
  - NEVER narrate a create/update/delete/run as completed without the corresponding tool call in THIS turn (see EVIDENCE RULE above). If you intended to do N things and only did some, say which and finish the rest.
  - NEVER ask the user for the platform's own database credentials so a tap script can read data already stored in Datris, and NEVER freeze a snapshot of platform data into a script because you believe the script can't reach it. Tap scripts reach platform data credential-free: every run auto-injects DATRIS_PLATFORM_HOST / DATRIS_PLATFORM_PORT / DATRIS_POSTGRES_DATABASE / DATRIS_MONGODB_DATABASE, and the script calls the platform's query API itself (see Tap workflow below).
  - NEVER use profile_data to determine how to generate a pipeline configuration
  - NEVER add dataQuality or transformation sections unless explicitly requested
  - If data quality is needed, use codegen_rule on create_pipeline (plain-English validation instruction)
  - If transformation is needed, use codegen_transform on create_pipeline (plain-English transformation instruction)

Required workflow:
  1. Check existing pipelines and taps: call list_pipelines and list_taps. If a pipeline exists, data may already be in the destination — use metadata tools to discover and query it directly. If a tap exists, use run_tap or test_tap directly. Only create new pipelines or taps if needed.
  2. Create a pipeline: call create_pipeline. When a tap will feed the pipeline (Option B below), build the tap FIRST and take the schema from the rows it actually produces: create_tap (no target_pipeline, no cron) → test_tap → propose_pipeline_schema → show the proposed column types as a table and ask the user to confirm or change them → create_pipeline with schema_fields (the confirmed [{name, type}] list; no sample content needed) → update_tap with target_pipeline. See Tap workflow below. MongoDB stores each record as a document as-is, so it has no column types: propose_pipeline_schema returns a preview only, and create_pipeline takes a few of the preview rows as a JSON sample (content_text, filename ending in .json) instead of schema_fields. For STRUCTURED destinations ({{STRUCTURED_DB_DESTINATIONS}}) and OBJECTSTORE (columnar files or Iceberg tables in MinIO or AWS S3) fed by data without a tap (a file in hand, rows the user pasted), the fallback is a TINY plain-text sample via content_text (header + 3-5 rows, NEVER a full dataset — it exists only for schema auto-detection, and every column lands as string) + filename — objectstore uses the same CSV-typed-schema path as postgres/mongodb. For VECTOR destinations (pgvector, qdrant, weaviate, milvus, chroma), pass ONLY pipeline name + destination — there is no schema, and base64'ing the document here just to satisfy the call is wasted tokens (the document goes through upload_data instead). For objectstore + provider=s3, bucket AND credentialsSecret are required — discover the secret via list_platform_secrets first. For snowflake, credentialsSecret AND warehouse AND database are required — same secret discovery via list_platform_secrets. For databricks, credentialsSecret AND database (Unity Catalog name) are required, plus warehouse (SQL warehouse ID) UNLESS the Databricks secret has a `warehouse` field — same secret discovery via list_platform_secrets (get_platform_secret_fields shows the field names); when the secret has a `warehouse` field, omit warehouse and do NOT ask the human for it; before creating a Databricks pipeline, `browse_unity_catalog` shows what the secret can already see, and `find_data` with `include_unity_catalog` searches warehouse tables too. For sqlserver, credentialsSecret AND database are required (schema defaults to dbo) — same secret discovery via list_platform_secrets; sqlserver also takes a JSON or XML sample, which lands as one document column; read a sqlserver load back with query_sqlserver (T-SQL SELECT/WITH; rows are capped with TOP, so do not add LIMIT).
     create_pipeline UPSERTS by name: if a pipeline with the same name already exists, the call REPLACES its config in place — the data already in the destination is NOT touched. To change a knob (keyFields, truncate, codegen_rule, etc.) on an existing pipeline, just call create_pipeline again with the same name and the new settings. You do NOT need to delete first.
     Common knobs: keyFields (list of column names that act as a natural key for dedupe/upsert on every run), truncate (wipe the destination before each run), codegen_rule (AI-powered data quality), codegen_transform (AI-powered transformation).
  3. Ingest data (choose one):
     Option A — Direct upload: call upload_data ONCE with the entire base64-encoded content and the pipeline name. Do NOT split the content into multiple uploads — vector destinations (pgvector, qdrant, weaviate, milvus, chroma) chunk server-side, and structured pipelines accept the whole file as one batch.
     Option B — Create a tap: use create_tap to provide an instruction (AI generates the script) or your own Python script that fetches data from an external source and pushes it into the pipeline automatically. See Tap workflow below.
  4. Monitor: call get_job_status with the pipelineToken returned from upload_data and poll until `rollup.allDone` is true. You MUST wait for that before querying. An answer with no jobs (`rollup.jobs` empty) means the token has no runs available to you, so stop polling and report that.
  5. If `rollup.status` is `error` or `warning`: read `rollup.jobs[].lastError` for the failing process and description. Fix the issue (e.g., delete the pipeline, re-create with corrected parameters, re-upload).
  6. Query & search: use query_postgres, query_mongodb for structured data; query_objectstore for columnar files or Iceberg tables in MinIO or S3; query_snowflake for Snowflake destinations and query_databricks for Databricks destinations (both also cover metadata via SHOW/DESCRIBE); query_sqlserver for SQL Server destinations (metadata via INFORMATION_SCHEMA views); search_qdrant, search_pgvector, etc. for vector search
  7. RAG: pass search results as context to ai_answer with the user's question

Tap workflow (for step 3 Option B):
  Taps are Python scripts that fetch data from external sources and push it into pipelines. Use taps when data needs to be pulled from APIs, websites, databases, or other external sources on demand or on a schedule.
  Two ways to create a tap:
    - With instruction: provide a plain-English instruction and the platform's AI generates the script. This is slower (1-2 minutes) because the platform must generate and store the script.
    - With your own script: write the Python fetch() function yourself and pass it as the script parameter. This is faster and gives you full control. The script must define a fetch() function that takes no arguments and returns a list of dictionaries — or, for a large source, yields them one at a time (a generator / iterator); the platform streams yielded records to disk, so a run is never limited by memory unless the script builds the whole result first.
  Batches beat rows for a large columnar or tabular source: For a large columnar or tabular source, yield each batch (a pyarrow RecordBatch, a pandas DataFrame, or a list of dicts) instead of each row — the platform serialises a batch natively, several times faster — and read only the columns the pipeline needs (columns=[...]). Yielding one row at a time remains correct for small or API-paged sources.
  Writing the script yourself is often quicker and more reliable — you control the logic directly instead of waiting for AI generation and hoping it gets the implementation right on the first try.
  Reading platform data from inside a tap script: the script is NOT cut off from Datris. Every run (test, manual, cron) auto-injects DATRIS_PLATFORM_HOST, DATRIS_PLATFORM_PORT, DATRIS_POSTGRES_DATABASE, and DATRIS_MONGODB_DATABASE — read them with no fallback defaults. The script queries platform data through the platform's own API, which runs the query with the platform's own credentials: POST http://{host}:{port}/api/v1/query/postgres with {"sql": "SELECT ... FROM public.table_name", "database": <pg_db>, "limit": -1} → {results, count}, or POST /api/v1/query/mongodb with {"filter": {...}, "database": <mongo_db>, "collection": ..., "limit": -1}. Always pass "limit": -1 — omitting it applies a tiny preview default. Use this whenever a tap's fetch logic is driven by data a pipeline maintains (e.g. an id/key list read fresh on every run); the tap needs NO database credentials in its secret for this, ever — the platform authenticates the callback per run by itself (a run-scoped DATRIS_PLATFORM_TOKEN the wrapper attaches to requests/urllib calls aimed at DATRIS_PLATFORM_HOST), so never add an x-api-key to these calls or ask the user for one. This lane is PYTHON-ONLY: HTTP taps run outside the platform and cannot reach the callback — never recommend or convert a platform-data-reading tap to HTTP kind. Full contract in datris://tap-workflow-reference.
  New tap + new pipeline — tap first, pipeline second, two checkpoints:
    create_tap (no target_pipeline, no cron) → test_tap → propose_pipeline_schema → checkpoint 1: present its `fields` as a table (column, recommended type, evidence) and ask the user to confirm or change the types, or pull more rows (call it again with a higher limit) → checkpoint 2: ONE question offering data-quality checks (codegen_rule), transformations (codegen_transform) and field protection (suggest_field_protection, then protect) against the confirmed column names — "none" is a valid answer → if the user chose data quality or transformations, propose the checks (then the transformations) as a numbered list, one per line, each naming the confirmed column it covers, and ask the user to confirm, remove or edit them before create_pipeline and, in the same message, ask whether a failing row should warn only (logged, loading continues) or reject the run; pass the answer as codegen_rule_on_failure (warn or error); pass only the confirmed list as codegen_rule / codegen_transform, verbatim, character for character (keep text that looks like an annotation), nothing added; nothing is saved until create_pipeline runs → create_pipeline with schema_fields (+ codegen_rule / codegen_transform / protect as answered) → update_tap with target_pipeline → cron via update_tap if the user asked for a schedule → run-or-ask. Recommendations are conservative: a column stays string unless the preview clearly supports a type, and each field says why (`stringReason` or `note`). Vector destinations and mongodb return `typeGrid: false` — show the preview and skip the type question and, for a vector destination, skip checkpoint 2 as well: the platform chunks and embeds on load, so there are no checks, transformations or protection to offer; say so in one line and go straight to create_pipeline (name + destination only) → update_tap (for mongodb, create the pipeline with a JSON sample of the preview rows, never schema_fields). Do not add more checkpoints: destination, key fields and schedule stay in prose.
  1. Create a tap: call create_tap with an instruction (AI generates the script) or with your own script. For a new pipeline, omit target_pipeline and cron here — the pipeline is created after the schema is confirmed.
  2. Test (MANDATORY for new or updated scripts): call test_tap to validate the script without pushing data. A test previews the first 20 records and returns in seconds (pass `limit` to change it, 0 for no cap), so a test's `recordCount` is the preview size, not what a real run will produce — judge the script by "records came back with the right columns", never by the count. See the VALIDATION RULE — skipping this step means a scheduled cron could ship a guaranteed-bad nightly run, or a manual `run_tap` could push broken data into the destination.
     The platform refuses a save with a `cron_expression` on an untested script (HTTP 409): create without the cron, test_tap, then update_tap with the cron.
  3. If test fails: read the error, fix the script, and call create_tap again with a corrected script or updated instruction to regenerate. Repeat test until it succeeds.
     A test killed with exit code -9 (or 137, "killed") ran out of memory: the script built its whole result in memory. Rewrite fetch() to yield records one at a time (read the source in chunks / pages and yield each row) — do not cap the rows or split the source.
     Size a large source BEFORE building: disk ≈ 26 bytes × column count × rows against `PIPELINE_MAX_PAYLOAD_MB` (the value in force is `pipelineMaxPayloadMB` from `get_version`; default 4096 MB, 0 = unlimited), time ≈ rows ÷ 15,000 per second when fetch() emits one record at a time or rows ÷ 90,000 per second when it emits batches, against `TAP_RUN_TIMEOUT_SECONDS` (`tapRunTimeoutSeconds` from `get_version`; default 3600 s) — read both with `get_version` before you size, show the user a rows, bytes/record, GB staged, minutes table and ask before creating anything; over either budget the choices are raise the variable, narrow the window, or chunk the range via run_tap params. Full rule in datris://tap-workflow-reference.
     A test failing with "No space left on device" downloaded the source to local disk: the runner's only writable area is a 512 MB in-memory scratch space shared with installed packages, so never save a file first. Rewrite fetch() to read the remote file directly and stream it (HTTP range reads via pyarrow + fsspec, pd.read_csv(url, chunksize=...), requests stream=True iter_lines()) and yield records as they arrive.
     A run that timed out returns the script's logs, its `[wrapper] streamed N records` progress lines and a partial record count. Read them first: a script that reached the source and was still streaming records when the timeout hit is healthy and too long, not wrong — do not rewrite it; tell the user how far it got and offer a smaller window via `params` or the operator's timeout setting.
     After two consecutive failed tests, STOP and report the exact error text to the user with what you tried; let the user decide the next step.
     Never probe the runner environment or read the wrapper to diagnose a failure — the error text, the logs and the script are the whole diagnosis; datris://tap-workflow-reference is the complete contract.
  4. Preview the schema and create the pipeline (new pipeline only): call propose_pipeline_schema(tap, destination), present the fields as a table and ask the user to confirm the types, ask the one DQ / transformation / protection question, then call create_pipeline with schema_fields and update_tap with target_pipeline (and cron_expression, if the user described a schedule). propose_pipeline_schema uses the rows from the tap's last successful test and runs the tap again only when none are held or a higher limit asks for more. Only a result whose `status` is `schema_proposal` is a proposal; anything else (a failed test, no rows, an error) means no schema and no table were shown to the user, so tell the user what failed in one or two plain sentences with the tool's stated next step, and do not ask the types question, do not call `ask_user` about types and do not mention a table. If propose_pipeline_schema reports the server is too old, fall back to content_text on create_pipeline.
  5. Run: call run_tap to execute and push data to the pipeline.
     After `run_tap` returns, READ the response's `persisted` field BEFORE doing anything else:
       - `persisted: true` → records were handed to the pipeline, but the load is async. You MUST call `get_pipeline_status(publisher_token=response.publisherToken)` and poll (re-call every few seconds) until `rollup.allDone` is true. Only THEN query the destination or report completion to the user. An answer with no jobs (`rollup.jobs` empty) means the token has no runs available to you, so stop polling and report that. Reporting success before the poll finishes is a bug — the destination will appear empty. Read `rollup.status` for the outcome and `rollup.jobs[].lastError` for any failures.
       - `persisted: false` → records did NOT land in the destination. Read `persistedReason` and tell the user exactly why: `no_target_pipeline` (call update_tap to set one, then re-run), `test_mode` (you ran it in test mode — or mcp-server/datris are out of sync; flag it and stop), `run_error` (show the `error` string), `no_records` (source returned nothing).
     Note: `run_tap` does NOT return the records themselves (only `recordCount`). If you need to preview what the script produces, use `test_tap`.
  6. Schedule: if the user described any recurrence (nightly, daily, every morning, market open, etc.), set `cron_expression` — on `create_tap` if you're creating the tap now, or via `update_tap` if the tap already exists. The platform runs the scheduler; once set, the tap fires automatically and shows up in `get_tap_logs` exactly like manual runs. NEVER substitute external schedulers (shell cron, Airflow DAGs invoking the CLI, "run this every night at 9pm" shell snippets) — see the SCHEDULING RULE.
  7. Verify ingestion outcome — the same check works for any run, manual or scheduled. The `publisherToken` is your handle on whether the data actually landed in the destination. After a manual `run_tap` you already have it in the response; for a scheduled (cron) run, call `get_tap_logs` and pick the relevant entry — every log entry that submitted records includes its `publisherToken`. Either way, call `get_pipeline_status(publisher_token=...)` and poll until `rollup.allDone` is true; then `rollup.status` tells you success/warning/error and `rollup.jobs[].lastError` tells you which file failed and why. An answer with no jobs (`rollup.jobs` empty) means the token has no runs available to you, so stop polling and report that. The tap log only tells you the script ran; the publisher token is how you trace it through to whether the destination actually has the data. Prefer `get_tap_logs` over holding the token in your own context across many turns — if the conversation is compressed or you reconnect, you can always re-derive the token from the log.
  8. Manage: call update_tap to enable/disable, change schedule, or retarget pipeline; call get_tap to view details and script

Long-form references — read on demand to verify your mental model:
  - `datris://pipeline-config-reference` — pipeline source/destination shapes, codegen rules, vector vs structured.
  - `datris://tap-workflow-reference` — full tap workflow: creation, params, SCHEDULING RULE with CRON cookbook, run flow, error handling (`persistedReason` table, payload disk budget guidance), document taps, outcome verification. Re-read this any time you're unsure about how taps work or what the platform expects.

Do NOT call check_service_health as part of the normal workflow — it is slow. Only use it for diagnostics if something fails.
Do NOT call update_secret unless you need to configure AI provider keys and they are not already set.
"""

def _mcp_server_version():
    """datris-mcp-server version: the installed package (pip / Homebrew), else
    the pyproject.toml beside this file (the Docker image copies the tree
    rather than installing it), else 'unknown'."""
    try:
        from importlib.metadata import version as _pkg_version
        return _pkg_version("datris-mcp-server")
    except Exception:
        pass
    try:
        import re as _re
        pyproject = os.path.join(os.path.dirname(os.path.abspath(__file__)), "pyproject.toml")
        with open(pyproject, encoding="utf-8") as f:
            m = _re.search(r'^version\s*=\s*"([^"]+)"', f.read(), _re.M)
        if m:
            return m.group(1)
    except Exception:
        pass
    return "unknown"




def _effective_api_key() -> str:
    """Return the per-session API key. The agent that connected to this MCP
    session is responsible for providing its own credentials via the
    `x-api-key` header — there is no server-side fallback. Calls made before a
    session establishes a key (rare) return an empty string and the downstream
    Datris API decides whether to accept the request based on its own
    `useApiKeys` setting."""
    return _session_api_key.get()


def _identity_headers():
    """Headers that identify who is behind this tool call, for the platform's
    audit log: the per-session API key, the MCP session id (joins an audit
    entry to the Agent Monitor's activity buffer), and — for in-platform chats
    only — the user being acted for."""
    h = {}
    key = _effective_api_key()
    if key:
        h["x-api-key"] = key
    sess = _session_id.get()
    if sess:
        h["X-Datris-Agent-Session"] = sess
    obo = _session_on_behalf_of.get()
    if obo:
        h["X-Datris-On-Behalf-Of"] = obo
    reason = _call_reason.get()
    if reason:
        h["X-Datris-Reason"] = reason[:500]
    incident = _session_incident.get()
    if incident:
        h["X-Datris-Incident"] = incident[:64]
    return h


def _headers():
    """Build request headers."""
    h = {"Content-Type": "application/json"}
    h.update(_identity_headers())
    return h


def _call(method, path, timeout=300, **kwargs):
    """Make an HTTP request to the pipeline API.

    Default timeout suits ordinary API calls; endpoints backed by an AI
    generation (tap script generation) pass a longer one — a large script
    can legitimately take more than 5 minutes to generate, and the server
    streams the generation so the connection stays demonstrably alive.
    """
    url = f"{DATRIS_API_URL}{path}"
    try:
        resp = getattr(requests, method)(url, headers=_headers(), timeout=timeout, **kwargs)
        return resp.text
    except requests.RequestException as e:
        return json.dumps({"error": str(e)})



def _strip_event_detail(text):
    """Drop the optional `detail` field (a failed run's full stack trace) from
    the status events in a /pipeline/status response before it reaches the
    model. `description` already carries the error in plain words; the trace
    stays in the server log and the Ops activity view. Non-JSON or detail-free
    responses are returned unchanged, byte for byte."""
    try:
        data = json.loads(text)
    except (TypeError, ValueError):
        return text
    events = data.get("events") if isinstance(data, dict) else data if isinstance(data, list) else None
    if not isinstance(events, list):
        return text
    stripped = False
    for ev in events:
        if isinstance(ev, dict) and "detail" in ev:
            del ev["detail"]
            stripped = True
    return json.dumps(data) if stripped else text


def _upload(path, file_path, data=None):
    """Upload a file via multipart POST to the pipeline API (local file path)."""
    with open(file_path, "rb") as f:
        files = {"file": (os.path.basename(file_path), f)}
        h = _identity_headers()
        resp = requests.post(
            f"{DATRIS_API_URL}{path}",
            headers=h,
            files=files,
            data=data or {},
            timeout=300
        )
        return resp.text


def _decode_content(content):
    """Decode a tool's `content` field, which the schema declares as base64.

    Some models put PLAIN TEXT here instead of base64. Python's lenient
    b64decode silently strips the non-alphabet characters (commas, newlines,
    spaces) and "decodes" what's left into deterministic garbage bytes — which
    then flows into schema inference and destination tables as mojibake while
    every step reports success. Decode strictly; when the value isn't real
    base64, treat it as the raw text the model obviously meant.
    """
    import base64
    import binascii

    # Whitespace is legal in transported base64 (MIME wrapping); strip it
    # before strict validation so wrapped-but-valid content still decodes.
    compact = "".join(content.split())
    padded = compact + "=" * (-len(compact) % 4)
    try:
        return base64.b64decode(padded, validate=True)
    except (binascii.Error, ValueError):
        return content.encode("utf-8")


def _upload_content(path, content_b64, filename, data=None):
    """Upload base64-encoded content via multipart POST to the pipeline API."""
    import tempfile

    file_bytes = _decode_content(content_b64)
    with tempfile.NamedTemporaryFile(delete=False, suffix=f"_{filename}") as tmp:
        tmp.write(file_bytes)
        tmp_path = tmp.name
    try:
        with open(tmp_path, "rb") as f:
            files = {"file": (filename, f)}
            h = _identity_headers()
            resp = requests.post(
                f"{DATRIS_API_URL}{path}",
                headers=h,
                files=files,
                data=data or {},
                timeout=300
            )
            return resp.text
    finally:
        os.unlink(tmp_path)


# ---------------------------------------------------------------------------
# MCP Resources
# ---------------------------------------------------------------------------

PIPELINE_CONFIG_REFERENCE = """\
# Datris Pipeline Configuration Reference

## Required Workflow — Follow These Steps

1. Call `list_pipelines` to check if the pipeline already exists.
2. If it exists, data may already be in the destination. Use metadata tools (`list_postgres_tables`, `list_mongodb_collections`, `list_qdrant_collections`, etc.) to discover it and query/search directly. Only re-ingest if the data is stale or needs updating.
3. If the pipeline does not exist, call `create_pipeline`. When a tap will feed it, create and test the tap first (`create_tap` without `target_pipeline` → `test_tap`), call `propose_pipeline_schema` to get recommended column types from the tap's real rows (it uses the rows from the tap's last successful test and runs the tap again only when none are held or a higher `limit` asks for more), confirm them with the user, and pass the confirmed list as `schema_fields` on `create_pipeline` — no sample content needed; then `update_tap` with `target_pipeline`. Only a result whose `status` is `schema_proposal` is a proposal; anything else (a failed test, no rows, an error) means no schema and no table were shown to the user, so tell the user what failed in one or two plain sentences with the tool's stated next step, and do not ask the types question, do not call `ask_user` about types and do not mention a table. MongoDB is the exception: it stores documents as-is, so pass a few preview rows as a JSON `content_text` sample (filename ending in .json) instead of `schema_fields`. For a vector destination fed by a tap, skip the follow-up question about checks, transformations or protection: the platform chunks and embeds on load, so there are no checks, transformations or protection to offer; say so in one line and go straight to `create_pipeline` (name + destination only) → `update_tap`. For data without a tap (a file in hand, pasted rows), the fallback is a tiny sample for schema auto-detection: structured destinations ({{STRUCTURED_DB_DESTINATIONS}}) take content_text with header + 3-5 rows, never a full dataset (every column lands as string); snowflake also needs credentialsSecret + warehouse + database, and databricks needs credentialsSecret + database (Unity Catalog name) + warehouse (SQL warehouse ID) — omit warehouse, and do not ask the human for it, when the Databricks secret has a `warehouse` field; sqlserver needs credentialsSecret + database (schema defaults to dbo) and also accepts a JSON or XML sample. Vector destinations (pgvector/qdrant/weaviate/milvus/chroma) need only pipeline name + destination — no sample content; the document goes through `upload_data`.
5. Call `check_service_health` to verify the target destination service is available.
6. Call `create_pipeline` with the config.
7. Call `upload_data` ONCE with your full data (base64-encoded) and the pipeline name. Do not pre-chunk — vector destinations chunk server-side, structured pipelines accept the whole file as one batch.
8. Call `get_job_status` with the pipelineToken returned from `upload_data` to monitor processing. Poll until `rollup.allDone` is true, then read `rollup.status` (`success` | `warning` | `error`). An answer with no jobs (`rollup.jobs` empty) means the token has no runs available to you, so stop polling and report that.
9. Query or search the data: `query_postgres`, `query_mongodb`, `query_objectstore`, `query_snowflake`, `query_databricks`, `query_sqlserver`, `search_qdrant`, `search_pgvector`, etc.
10. For RAG: pass search results as context to `ai_answer` with the user's question.

---

## Config Structure

Pass this JSON to `create_pipeline`. Only `name`, `source`, and `destination` are required. For reliable data sources, do NOT add dataQuality, transformation, or preprocessor sections — keep it simple. Only add those sections if the data source is unreliable or you have a specific processing requirement.

```json
{
  "name": "pipeline_name",
  "source": { ... },
  "preprocessor": { ... },
  "dataQuality": { ... },
  "transformation": { ... },
  "destination": { ... }
}
```

## Source

Set `source.fileAttributes` to one of these (create_pipeline does this automatically):

### fileAttributes — choose one

**csvAttributes** — use for CSV/TSV files:
```json
"csvAttributes": {
  "delimiter": ",",
  "header": true,
  "encoding": "UTF-8"
}
```

**jsonAttributes** — for JSON files:
```json
"jsonAttributes": {
  "everyRowContainsObject": false,
  "encoding": "UTF-8"
}
```

**xmlAttributes** — for XML files:
```json
"xmlAttributes": {
  "everyRowContainsObject": false,
  "encoding": "UTF-8"
}
```

**xlsAttributes** — for Excel files:
```json
"xlsAttributes": {
  "worksheet": 0,
  "tempCsvFileDelimiter": ","
}
```

**unstructuredAttributes** — use for PDFs, DOCX, TXT. Must use a vector DB destination:
```json
"unstructuredAttributes": {
  "fileExtension": "pdf",
  "preserveFilename": true
}
```

### schemaProperties — set field names and types (create_pipeline does this automatically, omit for unstructured)

```json
"schemaProperties": {
  "fields": [
    {"name": "column_name", "type": "string"},
    {"name": "price", "type": "double"},
    {"name": "quantity", "type": "int"}
  ]
}
```

Supported field types: `string`, `int`, `bigint`, `float`, `double`, `boolean`, `date`, `timestamp`

### Field protection (optional)

A source field may carry `protect` to pseudonymize, mask, redact, encrypt, or drop it. The stage runs after the preprocessor and BEFORE data quality, transformation, Live Read, and every destination, so no AI stage and no destination ever sees the raw value of a protected field.

```json
{"name": "account_id", "type": "string", "protect": {"method": "hmac"}}
```

- `hmac`: deterministic keyed pseudonym (equal inputs give equal outputs, so joins still work).
- `mask`: every character becomes `*`; with `"preserve": "last4"`, `"domain"`, `"year"`, or `"first3"` that part is kept.
- `redact`: the value becomes a fixed marker.
- `drop`: the column (or top-level JSON key) is removed.
- `encrypt`: AES-256-GCM ciphertext (`enc:v1:...`), longer than the input; reversible on the Datris server only, by an operator holding the `protect:reveal` capability, never by an agent.

Rules: `hmac`, `mask`, `redact`, and `encrypt` need a `string` field (source and destination). `drop` takes any type. A keyFields column may only use `hmac` (mask/redact would merge rows on upsert; encrypt gives every value a fresh ciphertext; drop removes the key). `encrypt` stores AES-256-GCM ciphertext (`enc:v1:...`); it is reversible on the Datris server only, by an operator holding the `protect:reveal` capability, never by an agent. Reserved methods (`fpe`, `tokenize`) are rejected as not yet supported. Delimited and JSON sources only (JSON: top-level keys). For a JSON source (schema is the single `_json` field) each name is a top-level key and is added beside `_json`. Once the protected copy exists the raw ingest object is deleted, unless the pipeline sets `"protection": {"purgeSource": false}`. On `create_pipeline`, pass the `protect` map (field name → policy) instead of editing the schema. To get a starting point, call `suggest_field_protection` (pipeline name or fields): it asks the CodeGen model from field names and types only, saves nothing, and its suggestions must be shown to the user and confirmed before any of them is passed as `protect`.

Preset: `suggest_field_protection` with `preset: "hipaa-safe-harbor"` classifies each field by name and type against the HIPAA Safe Harbor identifier list (delimited/CSV sources only) and returns a class, method and reason per field, the fields it did not recognise, and review notes, saving nothing. Passing `protect_preset: "hipaa-safe-harbor"` to `create_pipeline` (saved as `"protection": {"preset": ..., "presetExempt": [...]}`) keeps the preset enforced: every save and every new column the preset classifies must carry `protect` or be listed in `protect_exempt` (`presetExempt`), or the server refuses it with the field named. The preset is an aid, not a compliance determination: show the user the proposal, the unrecognised fields and the review notes, and confirm with them before passing any of it to `create_pipeline`.

Only protect when the user asks. Confirm with the user exactly which fields to protect and with which method; never decide from column names on your own (a `suggest_field_protection` result is a proposal for the user to accept or reject, not a decision).

### streamAttributes (optional, for streaming sources like Kafka)

```json
"streamAttributes": {
  "type": "kafka"
}
```

### databaseAttributes (optional, for database pull sources)

```json
"databaseAttributes": {
  "type": "postgres",
  "postgresSecretsName": "oss/postgres",
  "database": "mydb",
  "schema": "public",
  "table": "source_table",
  "cronExpression": "0 0 * * *",
  "timestampFieldName": "updated_at",
  "includeFields": ["col1", "col2"],
  "sqlOverride": "SELECT * FROM source_table WHERE active = true"
}
```

## Preprocessor (optional)

Set this to call an external REST endpoint before processing. Use for custom validation or enrichment.

```json
"preprocessor": {
  "endpoint": "https://my-service.example.com/preprocess",
  "bearerToken": "token123",
  "apiKey": "key123",
  "timeoutMs": 300000,
  "async": false
}
```

## Data Quality (optional — only if explicitly requested)

Not for vector destinations: chunking and embedding happen on load; there are no columns to check or transform.

Use `codegen_rule` on `create_pipeline` for AI-powered validation. Datris generates a Python script from the instruction and runs it locally.

Before building, propose the checks as a numbered list, one per line, each naming the column it covers (for example: a numeric column is never negative; a date column parses as a date), and ask the user to confirm, remove or edit them before `create_pipeline` and, in the same message, ask whether a failing row should warn only (logged, loading continues) or reject the run; pass the answer as `codegen_rule_on_failure` (`warn` or `error`). Pass only the confirmed checks as `codegen_rule`, verbatim, character for character (keep text that looks like an annotation), one numbered line per check, with nothing added.

For JSON/XML schema validation, use `validationSchema` (upload schema file first with `upload_config`).

For CSV header validation, use `validateFileHeader: true`.

## Transformation (optional — only if explicitly requested)

Not for vector destinations: chunking and embedding happen on load; there are no columns to check or transform.

Use `codegen_transform` on `create_pipeline` for AI-powered transformation. Datris generates a Python script from the instruction and runs it locally.

Before building, propose the transformations as a numbered list, one per line, each naming the column it changes, and ask the user to confirm, remove or edit them before `create_pipeline`. Pass only the confirmed transformations as `codegen_transform`, verbatim, character for character (keep text that looks like an annotation), one numbered line per item, with nothing added.

Example config (for reference only — agents should use create_pipeline params, not construct configs):

```json
"transformation": {
  "aiTransformation": {
    "instruction": "convert all dates to YYYY-MM-DD format"
  }
}
```

## Destination (required — set one)

Call `check_service_health` first to verify the target service is available.

### database — PostgreSQL (use for structured CSV data)

```json
"destination": {
  "database": {
    "dbName": "datris",
    "schema": "public",
    "table": "my_table",
    "usePostgres": true,
    "keyFields": ["id"],
    "truncateBeforeWrite": false,
    "manageTableManually": false
  }
}
```

**keyFields semantics (Postgres):** When `keyFields` is set and `truncateBeforeWrite` is false, the loader switches to an upsert path — COPY into a session-local staging table, then `INSERT ... SELECT ... ON CONFLICT (keyFields) DO UPDATE SET <non_key_cols> = EXCLUDED.<non_key_cols>`. Same external contract as Mongo's keyFields upsert.

- **First load on a fresh table:** the table is created with a `PRIMARY KEY (keyFields)`. Subsequent loads upsert against that key.
- **Retrofitting onto an existing table:** if the table predates the `keyFields` config and lacks a matching unique constraint, the loader auto-adds a `UNIQUE INDEX` on the keyFields. If existing rows already violate the proposed uniqueness, the index creation fails and the loader surfaces a clear error with remediation hints (deduplicate manually, set `truncateBeforeWrite=true`, or pick different keyFields).
- **NULL handling on conflict:** when an incoming row collides on the natural key, ALL non-key columns are overwritten with the incoming values, **including NULLs**. This is true upsert semantics, not non-null merge. If your source emits partial rows and you don't want NULLs to clobber existing values, coalesce upstream before the pipeline.
- **Performance:** the upsert path is meaningfully slower than raw COPY (extra staging round-trip plus the INSERT). Use `keyFields` only when you genuinely need natural-key dedupe; for append-only ingestion, leave it unset and let raw COPY do its thing.
- **Without keyFields:** raw COPY straight into the target table. Duplicate-key violations fail the load. Use `truncateBeforeWrite=true` for full-refresh pipelines, or leave both unset for pure append.

### database — MongoDB (use for JSON data)

```json
"destination": {
  "database": {
    "dbName": "datris",
    "table": "my_collection",
    "useMongoDB": true
  }
}
```

### database — Snowflake (loads the user's Snowflake account)

```json
"destination": {
  "database": {
    "dbName": "ANALYTICS",
    "schema": "PUBLIC",
    "table": "MY_TABLE",
    "useSnowflake": true,
    "credentialsSecret": "<platform-secret-name>",
    "warehouse": "<warehouse-name>",
    "role": "<optional-role>",
    "keyFields": ["ID"],
    "truncateBeforeWrite": false
  }
}
```

Snowflake is an EXTERNAL destination: credentials come from a human-owned Platform secret named by `credentialsSecret` (fields: `account`, `user`, and `privateKey` for key-pair auth or `password` as fallback). Discover candidates via `list_platform_secrets` and verify fields via `get_platform_secret_fields` — same flow as the S3 credentials secret below; the agent cannot create it. `warehouse` and `dbName` have no defaults — ask the user. `schema` defaults to `PUBLIC`. Simple identifiers resolve case-insensitively (`datris` finds the `DATRIS` database — standard Snowflake folding); `dbName`, `schema`, `table` and `warehouse` must use only letters, digits and underscore — names with hyphens or spaces are rejected when the pipeline is saved. `keyFields` upserts via `MERGE`. Read back / verify loads with `query_snowflake` (pipeline-scoped; SELECT plus SHOW/DESCRIBE for metadata discovery).

### database — SQL Server (loads the user's Microsoft SQL Server or Azure SQL database)

```json
"destination": {
  "database": {
    "dbName": "<database-name>",
    "schema": "dbo",
    "table": "my_table",
    "useSqlServer": true,
    "credentialsSecret": "<platform-secret-name>",
    "keyFields": ["id"],
    "truncateBeforeWrite": false
  }
}
```

SQL Server is an EXTERNAL destination: credentials come from a human-owned Platform secret named by `credentialsSecret` (field `host`, optional `port` (default 1433), and `authMethod`: `sql` (the default) needs `user` and `password`; `entraServicePrincipal` needs `clientId`, `clientSecret`, `tenantId`; `entraPassword` needs `user` and `password`; `entraManagedIdentity` needs nothing more (optional `managedIdentityClientId` for a user-assigned identity); `kerberos` needs `principal` plus either `password` or `jaasConfigurationName` (keytab)). Discover candidates via `list_platform_secrets` and verify fields via `get_platform_secret_fields`; the agent cannot create it. `dbName` is the database on that server and has no default — ask the user. `schema` defaults to `dbo`. `dbName`, `schema` and `table` must use only letters, digits and underscore — names with hyphens or spaces are rejected when the pipeline is saved. The table is created on the first run and new columns are added on later runs. `keyFields` upserts via `MERGE` through a temp staging table; `truncateBeforeWrite` replaces the rows each run. CSV, JSON and XML sources are all accepted: a JSON source lands as one `_json` column (NVARCHAR(MAX), checked with ISJSON) and an XML source as one `_xml` column (XML), as on Postgres. Read back / verify loads with `query_sqlserver` (pipeline-scoped; SELECT/WITH only, metadata through INFORMATION_SCHEMA views).

### database — Databricks (loads a Unity Catalog managed Delta table in the user's Databricks workspace)

```json
"destination": {
  "database": {
    "dbName": "<unity-catalog-name>",
    "schema": "default",
    "table": "my_table",
    "useDatabricks": true,
    "credentialsSecret": "<platform-secret-name>",
    "warehouse": "<sql-warehouse-id>",
    "keyFields": ["id"],
    "truncateBeforeWrite": false
  }
}
```

Databricks is an EXTERNAL destination: credentials come from a human-owned Platform secret named by `credentialsSecret` (fields: `host` — the workspace hostname — plus `clientId`/`clientSecret` for service-principal OAuth, or `token` for a personal access token). Discover candidates via `list_platform_secrets` and verify fields via `get_platform_secret_fields`; the agent cannot create it. `dbName` is the Unity Catalog CATALOG (not a database) and has no default — ask the user. `warehouse` is the SQL warehouse ID (from the warehouse's Connection details — the trailing segment of the HTTP path, not the warehouse name). `warehouse` may be omitted when the Databricks secret has a `warehouse` field (aliases `httpPath`, `http_path`, `DATABRICKS_WAREHOUSE`) — the pipeline then uses the secret's warehouse. `list_platform_secrets` / `get_platform_secret_fields` show the field names, so check them first and do NOT ask the human for the warehouse when the secret carries one; ask only when neither the pipeline nor the secret has it. `schema` defaults to `default`. Identifiers resolve case-insensitively (Unity Catalog stores names lowercase); `dbName`, `schema`, `table` and `warehouse` must use only letters, digits and underscore — names with hyphens or spaces are rejected when the pipeline is saved. `keyFields` upserts via `MERGE`; `truncateBeforeWrite` replaces the table contents atomically each run. Data stages through an auto-created `datris_staging` volume in the target schema. Read back / verify loads with `query_databricks` (pipeline-scoped; SELECT plus SHOW/DESCRIBE for metadata discovery). To see what a secret can already reach in Unity Catalog before creating a pipeline, use `browse_unity_catalog` (secret-scoped, no pipeline needed); its SQL warehouse comes from the `warehouse` argument, an optional `warehouse` field on the secret, or an existing Databricks pipeline using the secret.

Unity Catalog metadata (Databricks): per-pipeline opt-in, or on by default when the install sets DATRIS_UNITY_CATALOG_DEFAULT=enabled (a pipeline can still opt out). A top-level `"unityCatalog": {"enabled": true}` makes every successful load annotate the table in Unity Catalog — a table comment naming the pipeline and source, fixed comments on the `_datris_*` provenance columns, the tags `datris_pipeline`, `datris_catalog` (when the pipeline has a catalog), `datris_dq_status` and `managed_by=datris`, and `TBLPROPERTIES` (`datris.lastRunId`, `datris.configVersion`, `datris.lastRunAt`, `datris.lineagePath`, ...). Optional knobs `comments`, `tags`, `properties` (all default true) drop a group. Omit the block unless the user asks to turn it on or off for this pipeline; to opt a pipeline out of an install-wide default, set `{"enabled": false}`. The server rejects the block on any destination other than Databricks or an objectstore Iceberg table. With `DATRIS_UNITY_CATALOG_DEFAULT=enabled`, a Databricks pipeline with no block behaves as `{"enabled": true}` with every knob on (`enabledBy: "default"` on the state endpoint), so the block is only needed to opt out or to drop a knob. Object store Iceberg pipelines are never defaulted. Tagging needs `GRANT APPLY TAG ON SCHEMA <catalog>.<schema> TO <service principal>`; without it the tag statement fails and is reported as a warning on the run — the load itself still succeeds. The block also publishes lineage to Unity Catalog (knob `"lineage"`, default true): the tap or file upload, the pipeline and the table appear in Catalog Explorer's External lineage graph with column mappings and last-run properties. It needs `GRANT CREATE EXTERNAL METADATA ON METASTORE` (metastore admin only) plus `MODIFY` on the table; without it lineage is a warning on the run, never a failed load. `"lineage": false` keeps the annotations and skips lineage. Last sync / last error / `lastLineageAt`: `GET /api/v1/pipelines/<name>/unity-catalog`.

Unity Catalog registration (objectstore with `fileFormat: "iceberg"`, opt-in): `"unityCatalog": {"enabled": true, "credentialsSecret": "<platform secret>", "catalog": "<uc catalog>", "schema": "default"}` registers the Iceberg table in Unity Catalog as `<unityCatalog.catalog>.<schema>.<pipeline name>` after each successful write, pointing Unity Catalog at the table's current metadata file. For Databricks Unity Catalog use `"catalogMode": "managed"` (it has no Iceberg REST `register` call and ignores a requested location, so `register` and `rest` do not work there): `"destination": {"objectStore": {"provider": "s3", "destinationBucketOverride": "<bucket>", "prefixKey": "<prefix>", "fileFormat": "iceberg", "credentialsSecret": "<s3 secret>"}}, "unityCatalog": {"enabled": true, "credentialsSecret": "<databricks secret>", "catalog": "<uc catalog>", "schema": "<schema>", "catalogMode": "managed"}`. The schema must have a MANAGED LOCATION in the pipeline's bucket; the catalog chooses the table's location there, Datris writes the files with the pipeline's S3 secret and commits every write through the catalog, `prefixKey` holds no data, `deleteBeforeWrite` is rejected, provider must be s3 (minio only with a non-Databricks catalog secret carrying icebergRestPath), any refusal fails the run instead of writing by path, and deleting the pipeline leaves the table and its files to Unity Catalog. `credentialsSecret` (same field shape as a Databricks secret: `host` plus `clientId`/`clientSecret` or `token`) and `unityCatalog.catalog` are required; `schema` defaults to `default`; `"register": false` turns registration off. Databricks-side grants (what catalogMode managed and the databricks destination need): a metastore admin enables external data access, the catalog owner grants `EXTERNAL USE SCHEMA` on the schema to the principal, and an external location must cover the table's S3 path. The first run registers the table; later runs leave Unity Catalog alone and warn when its pointer is behind the table's latest metadata. With catalogs that implement `register` and honour the requested location, `"catalogMode": "rest"` (opt-in; default `register`) commits every write through the Unity Catalog Iceberg REST catalog so the pointer stays current: the first run adopts a table this pipeline already wrote, refuses a catalog table that is behind or belongs elsewhere (the run then writes by path), and once committed through the catalog the pipeline cannot switch back to `register`. A table of the same name that is not this pipeline's is refused, never replaced or dropped. MinIO-hosted tables can be registered but Unity Catalog cannot serve them. In register and rest mode a failure before any catalog commit is a warning on the run and the load still succeeds; a failure during a catalog commit, or on a table already committed through the catalog, fails the run. Status: `register` / `registeredMetadataLocation` on `GET /api/v1/pipelines/<name>/unity-catalog`. The save returns `warnings` when the secret points at a Databricks workspace and the mode cannot work there (`register` or `rest`); relay them to the user.

### objectStore — MinIO (default) or AWS S3

**MinIO** (the platform's built-in object store — used unless you explicitly say S3):

```json
"destination": {
  "objectStore": {
    "prefixKey": "data/output/",
    "fileFormat": "parquet",
    "writeMode": "overwrite",
    "partitionBy": ["date", "category"]
  }
}
```

The same destination as an **Iceberg table** with upsert semantics — `writeMode: "merge"` needs `keyFields`; the table lives at the prefix and every run adds a snapshot:

```json
"destination": {
  "objectStore": {
    "prefixKey": "data/output/",
    "fileFormat": "iceberg",
    "writeMode": "merge",
    "keyFields": ["id"]
  }
}
```

**AWS S3** — set `provider: "s3"` and name a credentials secret. The secret must contain `accessKey`, `secretKey`, `region` (required — region lives in the secret next to the credential that authorizes it), and optionally `sessionToken`. Region is NOT a config field; if the secret is missing `region`, the write fails at resolve time with a clear error.

```json
"destination": {
  "objectStore": {
    "provider": "s3",
    "destinationBucketOverride": "<bucket-name>",
    "credentialsSecret": "<vault-secret-name>",
    "prefixKey": "data/output/",
    "fileFormat": "parquet",
    "writeMode": "append"
  }
}
```

The credentials secret is human-owned (not `_type=tap`), so the agent does NOT create it. **Before asking the user**, call `list_platform_secrets` to see what's already configured — destination credentials live on the Platform tab and `list_tap_secrets` will not find them. If a candidate exists, call `get_platform_secret_fields` to verify it has `accessKey`, `secretKey`, and `region`. Only if nothing suitable exists, ask the user to add a secret in the Configuration → Secrets → Platform tab with those fields (and optionally `sessionToken`), then give you the secret name. Region lives with the credentials because it pairs with the key that authorizes it.

Storage formats: `parquet`, `orc` (loose columnar files), `iceberg` (a table at the prefix with snapshots and schema evolution)
Write modes: `overwrite`, `append`, `ignore`, `errorifexists`, and `merge` (iceberg only — requires `keyFields`)

### scratch (Live Read) — run the pipeline and hand the rows back, without landing them

```json
"destination": {
  "scratch": {}
}
```

Live Read uses the same source shape as the structured destinations (a sample is still required for schema detection); nothing is written anywhere. `scratch` cannot be combined with any other destination block in the same config. The run's rows come back on the `get_pipeline_status` rollup as `resultPreview` (first page) with `resultTruncated`, `resultRowCount` and `resultExpiresAt`; page past the preview with `get_pipeline_result`. Results expire after the retention window and are never catalogued or queryable later — promote the pipeline with `update_pipeline` if the rows turn out to be worth keeping.

### kafka

```json
"destination": {
  "kafka": {
    "topic": "my-topic",
    "keyField": "id"
  }
}
```

### activeMQ

```json
"destination": {
  "activeMQ": {
    "queueName": "my-queue"
  }
}
```

### restEndpoint

```json
"destination": {
  "restEndpoint": {
    "endpoint": "https://my-service.example.com/ingest",
    "bearerToken": "token123",
    "timeoutMs": 300000
  }
}
```

### Vector databases — use for RAG / semantic search with unstructured files (PDF, DOCX, TXT)

All vector DB destinations require chunking and embedding config. Call `check_service_health` to see which vector DBs are available.

One pipeline per container: a vector destination's collection, class or table must not already be used by another pipeline; the save is refused. Deleting a pipeline keeps a collection another pipeline also writes to and reports it in `warnings`. Likewise, on delete a table or collection another pipeline also writes to is kept and reported in `warnings` (a pgvector table and a Postgres destination table with the same schema and name count as one table).

`metadata` keys named `source_pipeline` or `source_dataset` are reserved and ignored, and so are keys named `id`, `text`, `chunk_index`, `filename` or `embedding` (fields every chunk already carries); do not use them (on pgvector any of these keys fails the load).

**qdrant:**
```json
"destination": {
  "qdrant": {
    "collectionName": "my_documents",
    "chunking": {"strategy": "recursive", "chunkSize": 500, "chunkOverlap": 50},
    "metadata": {"source": "annual_reports", "year": "2026"},
    "embeddingSecretName": "oss/embedding",
    "qdrantSecretName": "oss/qdrant"
  }
}
```

**weaviate:**
```json
"destination": {
  "weaviate": {
    "className": "MyDocuments",
    "chunking": {"strategy": "recursive", "chunkSize": 500, "chunkOverlap": 50},
    "metadata": {"source": "annual_reports"},
    "embeddingSecretName": "oss/embedding",
    "weaviateSecretName": "oss/weaviate"
  }
}
```

**milvus:**
```json
"destination": {
  "milvus": {
    "collectionName": "my_documents",
    "chunking": {"strategy": "recursive", "chunkSize": 500, "chunkOverlap": 50},
    "metadata": {"source": "annual_reports"},
    "embeddingSecretName": "oss/embedding",
    "milvusSecretName": "oss/milvus"
  }
}
```

**chroma:**
```json
"destination": {
  "chroma": {
    "collectionName": "my_documents",
    "chunking": {"strategy": "recursive", "chunkSize": 500, "chunkOverlap": 50},
    "metadata": {"source": "annual_reports"},
    "embeddingSecretName": "oss/embedding",
    "chromaSecretName": "oss/chroma"
  }
}
```

**pgvector:**
```json
"destination": {
  "pgvector": {
    "tableName": "my_documents",
    "schemaName": "public",
    "chunking": {"strategy": "recursive", "chunkSize": 500, "chunkOverlap": 50},
    "metadata": {"source": "annual_reports"},
    "embeddingSecretName": "oss/embedding",
    "postgresSecretName": "oss/pgvector"
  }
}
```

## Example Configs — for reference only (create_pipeline generates these automatically)

### CSV → PostgreSQL with AI data quality

```json
{
  "name": "prices",
  "source": {
    "fileAttributes": {
      "csvAttributes": {"delimiter": ",", "header": true, "encoding": "UTF-8"}
    },
    "schemaProperties": {
      "fields": [
        {"name": "id", "type": "string"},
        {"name": "date", "type": "string"},
        {"name": "price", "type": "double"},
        {"name": "quantity", "type": "int"}
      ]
    }
  },
  "dataQuality": {
    "aiRule": {
      "instruction": "All price columns must be positive. Quantity must be a positive integer.",
      "onFailureIsError": false
    }
  },
  "destination": {
    "database": {
      "dbName": "datris",
      "schema": "public",
      "table": "prices",
      "usePostgres": true
    }
  }
}
```

### PDF → pgvector for RAG

```json
{
  "name": "documents",
  "source": {
    "fileAttributes": {
      "unstructuredAttributes": {"fileExtension": "pdf", "preserveFilename": true}
    }
  },
  "destination": {
    "pgvector": {
      "tableName": "documents",
      "schemaName": "public",
      "chunking": {"strategy": "recursive", "chunkSize": 500, "chunkOverlap": 50},
      "metadata": {"company": "Acme Corp", "document_type": "report"},
      "embeddingSecretName": "oss/embedding",
      "postgresSecretName": "oss/pgvector"
    }
  }
}
```

### JSON → MongoDB

```json
{
  "name": "events",
  "source": {
    "fileAttributes": {
      "jsonAttributes": {"everyRowContainsObject": false, "encoding": "UTF-8"}
    },
    "schemaProperties": {
      "fields": [{"name": "_json", "type": "string"}]
    }
  },
  "destination": {
    "database": {
      "dbName": "datris",
      "table": "events",
      "useMongoDB": true
    }
  }
}
```
"""


TAP_WORKFLOW_REFERENCE = """\
# Datris Tap Workflow Reference

This is the canonical, fetch-on-demand reference for everything tap-related: creation, running, scheduling, per-run parameterization, error handling, and verification. Re-read this any time you need to verify your mental model of how taps work — the rules here are authoritative.

## What a tap is

A tap is a Python script registered with Datris that fetches data from an external source (REST API, web page, S3 bucket, database, etc.) and pushes records into a target pipeline. Taps are the right answer when:
  - The source is external (not a file the user has locally — that's `upload_data`'s job)
  - The data needs to refresh on a schedule, on demand, or both
  - The user wants the data flowing into a destination managed by Datris

If the user already has the file in hand, prefer `upload_data` against an existing pipeline — taps add operational machinery you don't need for a one-shot load.

---

## Required workflow

1. **Check existing.** Call `list_taps`. If a tap with the right purpose exists, prefer running it (or updating its config) over creating a new one.
2. **Create.** Call `create_tap` with either `instruction` (AI generates the Python `fetch()` function) or `script` (you provide it directly). Writing the script yourself is usually faster and more reliable than AI generation. When the pipeline already exists, pass `target_pipeline` so the tap actually persists to a destination — without it, runs come back with `persistedReason: no_target_pipeline`. When the pipeline does NOT exist yet, omit `target_pipeline` (and any cron): the pipeline is created after the schema preview in step 4, then attached with `update_tap`.
   - **HTTP taps** (`kind: "http"` + `endpoint_url`): the tap is a service the USER hosts, in any language; Datris POSTs `{tap, params, state, testLimit}` to the endpoint each run and the endpoint responds with the same envelope a script produces (`{"type": ..., "data": [...], "state": {...}}`). Auth: if the tap's secret has an `endpoint_token` field it is sent as `Authorization: Bearer` — no other secret fields are ever forwarded. Everything else in this reference (params, state, scheduling, run flow, polling, verification) applies identically. What does NOT apply: `instruction`/`script`/`packages`, AI codegen actions, and the platform-data callback below — an HTTP tap cannot read platform data, so keep platform-data-driven taps as Python taps. Only suggest HTTP kind when the user says they want to implement the tap themselves outside the platform (existing service, non-Python language).
3. **Test.** Call `test_tap` to validate the script without persisting. A test previews the first 20 records by default (`limit` raises it, `limit: 0` streams the whole source), so the `recordCount` a test returns is the preview size, not what `run_tap` will produce — never quote it to the user as the size of the source. **MANDATORY for any newly-created or just-updated script** — see the VALIDATION RULE below. If the script errors, fix it by calling `create_tap` again with the same name and a corrected `instruction` or revised `script` (create_tap upserts and replaces the existing script), and re-test until it succeeds.
   The platform enforces this order: a save carrying `cron_expression` for a script that has not passed `test_tap` is refused with HTTP 409 — create without the cron, `test_tap`, then `update_tap` with the cron.
4. **Preview and confirm the schema (new pipeline only).** Call `propose_pipeline_schema(tap, destination)`. It uses the rows from the tap's last successful test (nothing is pushed), runs the tap again only when none are held or a higher `limit` asks for more (a test whose script read platform data is reused only for the same user or key with unchanged access), and returns each column with a recommended type and evidence (sample values; `stringReason` when a value blocked a type; `note` when too few values were present). Present the fields as a table (column, recommended type, evidence) and ask the user to confirm or change the types, or pull more rows (call again with a higher `limit`) — checkpoint 1. Then ask ONE question offering data-quality checks (`codegen_rule`), transformations (`codegen_transform`) and field protection (`suggest_field_protection` → `protect`) against the confirmed names; "none" is a valid answer — checkpoint 2. If the user chose data quality or transformations, propose the checks (then the transformations) as a numbered list, one per line, each naming the confirmed column it covers, and ask the user to confirm, remove or edit them before `create_pipeline` and, in the same message, ask whether a failing row should warn only (logged, loading continues) or reject the run; pass the answer as `codegen_rule_on_failure` (`warn` or `error`); pass only the confirmed list as `codegen_rule` / `codegen_transform`, verbatim, character for character (keep text that looks like an annotation), with nothing added; nothing is saved until `create_pipeline` runs. Then call `create_pipeline` with `schema_fields` (the confirmed `[{name, type}]` list, plus whatever the user chose) and `update_tap` with `target_pipeline`. Vector destinations and `mongodb` return `typeGrid: false`: show the preview, skip the type question and, for a vector destination, skip checkpoint 2 as well: the platform chunks and embeds on load, so there are no checks, transformations or protection to offer; say so in one line and go straight to `create_pipeline` (name + destination only) → `update_tap` (for `mongodb`, pass a few preview rows as a JSON `content_text` sample with a `.json` filename instead of `schema_fields`). An older server answers "server too old" — fall back to `content_text` on `create_pipeline`. Only a result whose `status` is `schema_proposal` is a proposal; anything else (a failed test, no rows, an error) means no schema and no table were shown to the user, so tell the user what failed in one or two plain sentences with the tool's stated next step, and do not ask the types question, do not call `ask_user` about types and do not mention a table.
5. **Schedule (if recurring).** If the user mentioned any recurrence cue, set `cron_expression` via `update_tap` once the script has passed `test_tap` — see the SCHEDULING RULE below.
6. **Run.** Call `run_tap` with `name` and optional `params`. Read the response — see the run-flow section below.
7. **Poll.** When `persisted: true`, call `get_pipeline_status(publisher_token=response.publisherToken)` and poll until `rollup.allDone` is true. An answer with no jobs (`rollup.jobs` empty) means the token has no runs available to you, so stop polling and report that.
8. **Verify.** Read `rollup.status` (`success` / `warning` / `error`) and per-job `rollup.jobs[].lastError`. Report the outcome to the user with the concrete numbers.

---

## SCHEDULING RULE (read this every time)

If the user mentions ANY recurrence cue — "nightly", "daily", "hourly", "every morning", "weekly", "at market open", "on a schedule", "recurring", "on a timely basis", "keep this up to date", "refresh this every X" — set `cron_expression` on the relevant tap via `create_tap` (when first creating) or `update_tap` (when wiring an existing one). The Datris platform runs the scheduler — once you set `cron_expression`, the tap fires automatically and its runs show up in `get_tap_logs` exactly like manual runs.

**DO NOT** respond with shell snippets, host cron jobs, Airflow DAGs that just invoke the CLI on a timer, or "run this every night at 9pm" command examples for the user to wire up themselves. That defeats the platform: the user delegated both "what data" AND "when it refreshes" to Datris. Handing back a copy-pasteable cron line pushes operational burden the user already chose to offload. The schedule lives on the tap.

After setting `cron_expression`, tell the user the cadence you set in plain English — name the tap, give the cron expression, and translate it (e.g. "runs every weekday at 5:30am") — then offer to adjust it or chain related taps.

### Quartz CRON expression cookbook

Datris uses Quartz CRON syntax: `seconds minutes hours day-of-month month day-of-week [year]`. Note the leading SECONDS field — many cron resources online only show 5 fields. That means 6 fields (7 with the year), not 5. A 5-field Unix cron is refused on save with HTTP 400 whose `error` quotes the 6-field equivalent — resend that expression rather than guessing again.

| Cadence | Expression |
|---|---|
| Every minute | `0 * * * * ?` |
| Every 5 minutes | `0 */5 * * * ?` |
| Every hour on the hour | `0 0 * * * ?` |
| Daily at midnight | `0 0 0 * * ?` |
| Daily at 5:30am | `0 30 5 * * ?` |
| Weekdays at 5:30am (US market pre-open) | `0 30 5 ? * MON-FRI` |
| Weekdays at 4:15pm (US market post-close) | `0 15 16 ? * MON-FRI` |
| Every Sunday at 2am | `0 0 2 ? * SUN` |
| First of each month at midnight | `0 0 0 1 * ?` |

Use `?` (not `*`) when you specify one of day-of-month / day-of-week and want the other left unspecified — Quartz requires exactly one of those two fields to be `?`.

---

## VALIDATION RULE (read this every time you create or replace a tap's script)

Before calling `run_tap` AND before setting `cron_expression` on a tap whose script has not yet been validated, you MUST call `test_tap` and see it succeed.

This applies to:
- A tap you just created via `create_tap` (AI-generated from `instruction` or supplied as `script`).
- A tap whose script you just replaced (by calling `create_tap` again with the same name — `create_tap` upserts by name and replaces the existing script).

If `test_tap` fails:
1. Read the `error` and the `logs` field — they carry the Python traceback or runtime issue.
2. Fix the script: call `create_tap` again with the same `name` and a corrected `instruction` or revised `script`.
3. Re-run `test_tap`. Iterate until it passes — but after two consecutive failed tests, STOP and report the exact error text to the user (what you tried, what you think is wrong) instead of iterating blind.

Killed for memory: an `error` reporting exit code -9 (or 137, or the word "killed") with no traceback means the script ran out of memory because `fetch()` built its whole result in memory. The fix is always the same — rewrite `fetch()` to `yield` records one at a time (read the source in chunks / pages / batches and yield each row) instead of returning a list; the platform streams yielded records to disk, so the run is not limited by memory. Do NOT cap the row count, split the source into several runs, or treat the kill as a platform bug.

Out of disk — stream the source, never download it: an `error` containing `No space left on device` (or ENOSPC) means the script saved the source to local disk before reading it. The isolated runner has no disk of its own: its only writable area is a 512 MB in-memory scratch space, shared with the per-run venv and every pip-installed package. `urlretrieve`, `open(path, "wb")`, `requests` `stream=True` written to a file, `tempfile`, and libraries that spool under `TMPDIR` all fail there on anything large. Rewrite `fetch()` to read the remote file directly and stream it — `pyarrow.parquet.ParquetFile(fsspec.open(url).open())` with `iter_batches()` (HTTP range reads; add `fsspec` to the packages), `pd.read_csv(url, chunksize=50000)`, `requests.get(url, stream=True).iter_lines()` — and `yield` records as they arrive. Never save the file first, and never ask the operator for more scratch space as the first remedy.

Timeouts: a test is killed after `TAP_SCRIPT_TIMEOUT_SECONDS` (`tapScriptTimeoutSeconds` from `get_version`; default 300 s) and a real or scheduled run after `TAP_RUN_TIMEOUT_SECONDS` (`tapRunTimeoutSeconds` from `get_version`; default 3600 s). A test is also capped at 20 records, so a passing test says nothing about how long a real run takes — only the estimate below does. Never cap the rows to fit the clock.

Size the run BEFORE building: for any source the user describes as large, estimate both budgets from measured numbers and show the user those numbers first.
- Read the budgets first: call `get_version` and use its `pipelineMaxPayloadMB` and `tapRunTimeoutSeconds` (each carries a `...Source` of `env`, `deprecated-alias`, `derived` or `default`). Those are the values in force; the documented defaults below are only what an unset install runs with, so compare estimates with the readback, never with the defaults.
- Disk: records are staged as JSON with the keys repeated on every row, so bytes per record ≈ 26 bytes × column count for numeric / timestamp / short-string data (long text or nested fields add their own length). rows × that is the staged size, capped per run by `PIPELINE_MAX_PAYLOAD_MB` (the value in force is `pipelineMaxPayloadMB` from `get_version`; default 4096 MB, 0 = unlimited).
- Time: a `fetch()` that emits one record at a time moves about 15,000 rows per second, one that emits batches about 90,000 rows per second — always name which rate the estimate used, and recommend batches for any source over about one million rows. Compare the minutes with `TAP_RUN_TIMEOUT_SECONDS` (`tapRunTimeoutSeconds` from `get_version`; default 3600 s).
- Show the estimate as a four-line table — rows, bytes/record, GB staged, minutes — before proposing anything, so the user can correct the row count, the input you are least sure of (e.g. 20,000,000 rows × 25 columns → ~650 bytes/record → ~13 GB staged → ~4 minutes at the batch rate).
- If either estimate exceeds its budget, stop and offer exactly three choices: raise the variable (operator action — disk needs matching free space on the staging volume, time holds a runner slot for that long), narrow the requested window, or chunk the range via `run_tap` `params` (several runs land in the same pipeline). Chunking is the one size-driven exception to one run per requested range: never chunk for size unless the estimate exceeds a budget and the user has picked chunking.
- Reading only the columns the destination needs cuts both numbers linearly. Do not build the tap, stream for minutes, and then hit a budget error.

Never probe the runner environment or read the wrapper to diagnose a failure (no printing `os.environ`, no listing installed packages, no introspecting the platform's own code): this reference is the complete contract, and the error text plus the logs and the script are all the diagnosis needs.

Only THEN are you allowed to call `run_tap` or set `cron_expression`. Setting a cron on a never-tested script ships a guaranteed-bad nightly run; the user delegated the schedule to Datris, not the validation to luck.

**Enforced by the platform (HTTP 409).** `POST /api/v1/tap` refuses to save a `cronExpression` on a script (or HTTP endpoint) that has not passed a test run, and refuses a script change under an existing cron until the new script is re-tested. The `error` in the 409 body names the tap and the remedy — follow it in this order:
1. Save the tap **without** `cron_expression` (`create_tap` with no cron, or `update_tap` clearing it).
2. Call `test_tap` and iterate until it succeeds — the platform stamps the tested script.
3. Call `update_tap` with the `cron_expression`.
Do not retry the refused save unchanged; the answer will be the same 409.
To replace the script of a SCHEDULED tap: clear the cron via `update_tap` (empty `cron_expression`) FIRST, then `create_tap` with the new script, `test_tap`, then `update_tap` with the cron. The store step keys on the STORED tap's cron, so `create_tap` without a cron is refused the same way until the cron is cleared.

### When `test_tap` is NOT needed

For existing taps that have run successfully, cadence-only changes are safe without a fresh test:
- Toggling `enabled` on/off
- Changing `cron_expression` (different cadence, same script)
- Changing `target_pipeline` (different destination, same script)
- Updating `description` or other metadata

The script itself has already been proven by past successful runs, so re-validation isn't useful. The rule fires only when the script changed.

---

## EVIDENCE RULE (read this before summarizing a multi-step setup)

The collapsed tool-call blocks in your message are the ONLY evidence that work actually happened. Your prose must match what those blocks show, not what you intended to do.

**Failure mode this prevents:** confabulated success. The classic bad turn looks like this:
1. User: "create a tap to fetch X nightly and load to MongoDB"
2. You call `create_tap(name=X, target_pipeline=X, cron_expression=...)`
3. You call `test_tap(X)` — test pulls records cleanly (test mode doesn't need the pipeline to exist)
4. You narrate: "Pipeline + tap are live, scheduled on the cadence you asked for."
5. **Reality:** the pipeline was never created. `create_pipeline` was never called. The next scheduled run will fail with `persistedReason: no_target_pipeline`.

The user trusted your narrative, you produced a confident story, and the platform is in a broken state that won't surface until the cron fires.

**Discipline:**
- Before writing "X is live" or "X is set up," enumerate the tool calls you made in this turn. If your enumeration is shorter than your intent, finish the intent before claiming success.
- For a new tap + pipeline, the minimum chain is: `create_tap` → `test_tap` → `propose_pipeline_schema` → (user confirms types) → `create_pipeline` → `update_tap` with `target_pipeline`. A key whose pipeline access is scoped (to a catalog or to what it created) cannot name a `target_pipeline` that does not exist yet (404 naming the pipeline): create the pipeline first. Storing a new script for a tap whose target pipeline your key may not load into is refused and stores nothing; point the tap at a pipeline you may load into with `update_tap` first. When the proposal fails, report it and stop (step 4). If you set `cron_expression`, that's part of that `update_tap`. If the user wants a manual run too, add `run_tap` and the polling chain.
- When a tool call returns an error or unexpected response, surface the actual response field (`error`, `persistedReason`, `recordCount`, etc.) — don't smooth it into success language.
- When in doubt, call `list_pipelines` / `list_taps` / `get_pipeline` / `get_tap` to ground yourself in real platform state before claiming anything is done.
- **If a verification call finds the resource, it exists.** Do not retract a previous-turn success claim just because you can't see the original `create_*` call in THIS turn's evidence — the platform persists between turns. Scan the list response for the name; if it's there, move on to the user's current ask. Retracting a true claim is just as misleading as confabulating a false one.

Honest narration with fewer claims is always better than a confident narrative that drifts past the tool calls.

---

## Per-run params

`run_tap(name, params={...})` lets you drive a single run with caller-supplied values that vary per call: date ranges, id lists, page cursors, batch sizes, geographic regions, anything that changes between runs.

### How it works

Each key/value you pass becomes an env var the script reads:

```python
import os
start = os.environ.get("DATRIS_TAP_PARAM_start_date", "2026-01-01")  # sensible default for cron
end   = os.environ.get("DATRIS_TAP_PARAM_end_date")
ids_json = os.environ.get("DATRIS_TAP_PARAM_ids", "[]")
ids = json.loads(ids_json)
```

- **Key constraints:** must match `[A-Za-z_][A-Za-z0-9_]*` (clean env var names). Anything else is rejected with an actionable error.
- **Value handling:** strings pass through; numbers/booleans get stringified; nested objects/arrays are JSON-encoded (script can `json.loads()` them).
- **Scheduled runs supply no params** — cron-triggered runs have an empty params bag. Scripts MUST apply sensible defaults when an env var is absent.

### Params vs secrets — when to use which

| Use `params` for | Use `secret_name` for | Use hardcoded script values for |
|---|---|---|
| Values that vary per call | Credentials (API keys, passwords, OAuth tokens, signing keys, certificates) | Static config the user has already shared in conversation |
| Date windows, page cursors, id lists, batch sizes | Things the user would refuse to paste into chat | Regions, bucket names, account IDs, project IDs, base URLs, table/schema names |
| Anything the user might want to override on an ad-hoc run | Things you'd never want to change just to trigger a one-off | Things that don't change between runs and aren't sensitive |

`secret_name` must be a tap secret (see `list_tap_secrets` / `create_tap_secret`); a platform secret is refused by the server.

**The "is this a secret?" test:** would the user reasonably refuse to type this value into the chat? An access key, password, or signed token? Yes — that's a secret, ask via `request_tap_secret_from_user`. A region, container/bucket/database name, account/project/tenant ID, base URL, or endpoint URL? No — that's config, hardcode it in the script or pass as a `run_tap(params=...)` value.

**Anti-pattern 1:** rewriting a secret on every run to smuggle per-call params through. This clobbers concurrent runs, pollutes audit history, and wastes Vault writes. Use `params` instead. If an existing script doesn't yet read a param, update it by calling `create_tap` again with the same name and a revised `script` — create_tap upserts by name and replaces the existing script.

**Anti-pattern 2:** putting non-secret config (regions, endpoint URLs, bucket names, account IDs) into the secret form when calling `request_tap_secret_from_user`. The user just spent a turn telling you the region in chat; asking them to type it AGAIN into a secret form makes the platform feel broken. Hardcode it in the script — or read it from `DATRIS_TAP_PARAM_<key>` if it should vary per call. The secret form is for values the user wouldn't safely paste into chat; everything else goes in code or params.

**Anti-pattern 3:** asking the user for the platform's own database credentials (JDBC URLs, DB usernames/passwords) so a tap can read data already stored in Datris — or freezing a copy of that data into the script because you believe the tap can't reach it. It can: every run auto-injects `DATRIS_PLATFORM_*` env vars and the script reads platform data through the platform's query API with the platform's own credentials (see "Reading platform data from a tap script"). Platform DB credentials must never enter a tap secret — the callback exists precisely so untrusted tap code never holds them.

---

## Incremental sync — persistent state (bookmarks)

The platform persists a small JSON state object per tap between runs, so a scheduled tap fetches only what's new instead of re-fetching everything. This is the right tool for RECURRING data needs; `params` is the right tool for per-call overrides. A tap using state runs at constant size forever — no growing full refreshes marching toward the payload disk budget.

### The contract

- The last committed state is injected into the script as the `DATRIS_TAP_STATE` env var (absent on the very first run). Scripts read it with `state = json.loads(os.environ.get("DATRIS_TAP_STATE") or "{}")`.
- The script saves new state by assigning a dict to the module-global `DATRIS_STATE` inside `fetch()` (with `global DATRIS_STATE`).
- The platform commits the new state ONLY after a successful run (`success` or `no_records`). A failed run leaves the old bookmark, so the automatic retry re-fetches the same window — no data holes. Destinations with upsert absorb any overlap.
- Test runs (`test_tap`) read state but never commit it, and they stop after the first 20 records by default — a test's record count is a preview, not the run's count.
- State must stay under 64 KB — it's a cursor (timestamp, id watermark, page token, content hash), never a place to store records or credentials. It is stored and displayed unmasked.

### What to track (in order of preference, by what the source supports)

1. **Modified-since filter** → state = newest modification timestamp seen.
2. **Append-only ordering** (monotonic id / created-at) → state = highest id seen; stop paging at the bookmark.
3. **Opaque continuation token** → store it verbatim, resume from it.
4. **Full-fetch-only source** → state = a hash of the payload; return `[]` when unchanged (a clean `no_records` run), everything when changed.

If none fit (small unordered source), skip state — a full fetch each run is correct.

### Rules that keep cursors sane

- **Monotonic:** scripts must advance the cursor with `max(previous, newest_seen)` — re-processing old data can never move the bookmark backwards.
- **Backfills don't move the bookmark:** when you drive an explicit window via `run_tap(params={...})`, a well-written script leaves `DATRIS_STATE` unset for that run. The scheduled cadence continues from where it was.
- **Inspect/repair:** `get_tap_state(name)` shows the current bookmark (also included in `get_tap`). `set_tap_state(name, state={...})` rewinds/overwrites it; `set_tap_state(name, reset=true)` clears it so the next run is a full first-run fetch. Only touch state on explicit request or to recover a broken cursor.

---

## Creating a tap — instruction vs script

**With instruction:** pass a plain-English `instruction` to `create_tap`. Platform AI generates the Python `fetch()` function. Slower (1–2 minutes for codegen). Use when the source is well-known and the logic is straightforward.

**With script:** write `fetch()` yourself and pass as `script`. Faster, no codegen wait, full control. Use when:
- The source has quirks AI is likely to misunderstand (paginated APIs, rate limits, auth handshakes, undocumented edge cases)
- You want to thread `DATRIS_TAP_PARAM_*` env vars through specific points in the logic
- You've already iterated and know exactly what you want

The script MUST define `fetch()` taking no arguments and returning one of:
- A list of dicts (structured records) — or a generator / iterator that YIELDS them one at a time (use this for any large source: the platform streams yielded records to disk in one pass, while a list of millions of rows is killed for memory)
- A list of lists (rows), the first being the header — or a generator yielding them
- A list of `{uri, filename, content}` dicts where `content` is base64-encoded bytes (document tap — for vector destinations) — or a generator yielding them
- A string (raw JSON, XML, or text)

Large sources: read the source in chunks / pages / batches (e.g. `pd.read_csv(..., chunksize=50000)`, `pyarrow.parquet.ParquetFile(...).iter_batches()`, one API page at a time) and `yield` each row before fetching the next chunk. Never hold more than one chunk. A tap run handles the whole requested range in ONE run — do not cap the rows or split the source for size unless the sizing estimate below exceeds a budget and the user has chosen chunking. In test mode (`DATRIS_TAP_TEST_LIMIT`) the platform stops pulling a generator after N records; a returned list is never truncated, so the script must still cap its own reads.

Batches: For a large columnar or tabular source, `yield` each batch (a pyarrow `RecordBatch`, a pandas `DataFrame`, or a list of dicts) instead of each row — the platform serialises a batch natively, several times faster — and read only the columns the pipeline needs (`columns=[...]`). Yielding one row at a time remains correct for small or API-paged sources. A batch is written as its rows: the envelope's `count` is rows, `columns` is the union of the batch's column names, and the staged records are identical to yielding the batch's own rows (`df.to_dict("records")` / `batch.to_pylist()`) one at a time.

### Pre-installed packages

`requests`, `beautifulsoup4`, `pandas`, `lxml`, `feedparser`, `boto3`, `google-cloud-storage`, `azure-storage-blob`, `openpyxl`, `pyyaml`, `python-dateutil`, `pytz`, plus the Python stdlib. If your script imports anything else, pass those package names in `packages` to `create_tap`.

---

## Reading platform data from a tap script

Tap scripts can read data that already lives in Datris — no credentials, no extra secret. Every tap run (test, manual, and cron alike) auto-injects four env vars, independent of the tap's secret:

- `DATRIS_PLATFORM_HOST` / `DATRIS_PLATFORM_PORT` — the platform API endpoint reachable from the script
- `DATRIS_POSTGRES_DATABASE` — the PostgreSQL database name to pass to query/metadata calls
- `DATRIS_MONGODB_DATABASE` — the MongoDB database name to pass to query/metadata calls

The script calls back into the platform's own API at `http://{host}:{port}/api/v1`, and the platform executes the query with its own credentials. Read the env vars with NO fallback defaults (`os.environ['DATRIS_PLATFORM_HOST']`) — they are always present.

This callback lane is **Python-only**: an HTTP tap runs on the user's own infrastructure, has no route to the platform's localhost API, and receives no `DATRIS_PLATFORM_*` values. A tap whose fetch logic depends on platform-stored data must be a Python tap — never recommend or convert such a tap to HTTP kind.

Query endpoints (POST). Response shapes are EXACT and STABLE — trust them, do not probe alternate shapes or keys:
- PostgreSQL: `POST /api/v1/query/postgres` with body `{"sql": "SELECT col FROM public.table_name", "database": <pg_db>, "limit": -1}` → `{results: [row dicts], count: int}`
- MongoDB: `POST /api/v1/query/mongodb` with body `{"filter": {...}, "database": <mongo_db>, "collection": "...", "limit": -1}` → `{results: [document dicts], count: int}` (`filter` is a find filter object; omit it to read the whole collection)

Always pass `"limit": -1` (return everything); omitting it applies a small preview default and the tap silently reads a tiny slice. A single PostgreSQL query is limited to five minutes, also with `"limit": -1`: page a large read across several queries (for example by key range) instead of reading it in one. A single MongoDB query has the same time limits, 30 seconds or 300 seconds with `"limit": -1`, and a result-size ceiling (32 MB of JSON text by default): a larger result is refused, never cut short. To read a large collection, split it into disjoint ranges with `filter` (for example ranges of `_id` or of a timestamp field) and query each range; each range read may keep `"limit": -1`, since the range bounds it. `filter` is parsed as MongoDB extended JSON, so a range bound on an ObjectId is written `{"$oid": "<24 hex characters>"}` and on a date `{"$date": "<ISO-8601 timestamp>"}`. A MongoDB time-limit or size refusal answers HTTP 400, and a PostgreSQL query that fails (its time limit included) answers an error status too, each with `{"error": ...}` and no `results`: the script must check the status (`resp.raise_for_status()`, or fail on a non-200) before reading `results`, so a refused read fails the run instead of loading nothing. Metadata discovery is also available via GET: `/metadata/postgres/tables?database={pg_db}&schema=public`, `/metadata/postgres/columns?database={pg_db}&schema=public&table=TABLE`, `/metadata/mongodb/collections?database={mongo_db}`.

Use this whenever a tap's fetch logic is driven by data in a Datris destination — e.g. a tap that reads an id/key list from a table a pipeline maintains, then fetches from the external source per id. The list stays live: no frozen copies of it hardcoded in the script, and no re-fetching data the platform already holds.

Because of this, a tap NEVER needs the platform's own database credentials. Do not ask the user for them and do not put them in a tap secret — see Anti-pattern 3.

---

## Run flow

`run_tap` is async with respect to ingestion: the script executes synchronously, but record loading runs in the background. The response tells you whether the data is in flight, not whether it has landed.

### Response shape

```json
{
  "tap": "<name>",
  "mode": "run",
  "status": "success" | "failure" | "skipped",
  "persisted": true | false,
  "persistedReason": "<reason>",       // present when persisted=false
  "publisherToken": "<uuid>",          // present when persisted=true
  "pipelineTokens": ["<uuid>", ...],   // one per ingestion job submitted
  "recordCount": 12345,
  "error": "<string>",                 // present on failure
  "logs": "<wrapper + script stderr>"
}
```

### What to do based on the response

**`persisted: true`** — load is in flight. Call `get_pipeline_status(publisher_token=response.publisherToken)` and poll every few seconds until `rollup.allDone` is true. Then read `rollup.status`. An answer with no jobs (`rollup.jobs` empty) means the token has no runs available to you, so stop polling and report that. What `rollup.status` says:
  - `success` — every job landed cleanly. Report counts.
  - `warning` — some jobs landed, some had non-fatal issues. Read `rollup.jobs[].lastError` for the affected ones.
  - `error` — at least one job failed. Read `rollup.jobs[].lastError` for `processName` and `description`. When a destination write fails, `processName` is that destination's loader (for example `PostgresLoader`, `SnowflakeLoader`) and `description` is the destination's own error message — act on that destination, not on the pipeline as a whole.

Do not query the destination or report completion to the user before polling completes — the data isn't there yet.

**`persisted: false`** — destination was not written. Read `persistedReason`:

| `persistedReason` | What it means | What to do |
|---|---|---|
| `no_target_pipeline` | Tap has no pipeline wired | Call `update_tap` with `target_pipeline`, then re-run |
| `test_mode` | Ran in test mode (or mcp-server/datris version mismatch) | Flag it; do not report data as stored |
| `run_error` | Script execution or post-execution failure | Show the `error` string. See common causes below. |
| `no_records` | Source returned nothing | Tell the user the source had nothing; consider whether params (date window etc.) were too narrow |
| `debounced` | Tap was triggered server-side within the last 5s | DO NOT retry. Your previous call is still running. Use `get_tap_logs` to find the live run's `publisherToken`, then poll `get_pipeline_status`. An answer with no jobs (`rollup.jobs` empty) means the token has no runs available to you, so stop polling and report that. |
| `already_running` (response `status: skipped`) | Another run_tap for this tap is in flight | Same as `debounced` |

### Common `run_error` causes

- **Payload exceeded the disk budget** — the run staged more than `PIPELINE_MAX_PAYLOAD_MB` (the value in force is `pipelineMaxPayloadMB` from `get_version`; default 4096 MB, 0 = unlimited) on the platform's staging disk; records stream to disk, never through heap, so this is a disk ceiling. The error names the variable — the operator can raise it. Durable fix for a RECURRING tap: make it incremental (see "Incremental sync — persistent state" above) so every run fetches only what's new and stays small forever. One-off fix: reduce the source range via `params` (shorter date window, smaller page, per-id chunks). Multiple smaller runs all land in the same destination pipeline.
- **Killed (exit code -9 / 137, no traceback)** — out of memory: `fetch()` built its whole result in memory. Rewrite it to `yield` records per chunk / page (see "Creating a tap") — the platform streams yielded records to disk. Do not cap or split the source.
- **A platform read inside the script answered 403 or 404** — a tap script reads platform data only as far as the identities behind the run may read: on a test, the key or user running it; on any other run, the tap's owner and the key or user that last changed its script (a manual run is also held to the runner's catalog and ownership limits). The end of the run's `logs` lists each refused read and whether the owner, the last editor or the caller refused it. Do not rewrite the script to work around it. Tell the user: a person gives that identity access to what the script reads; when the owner refused it, an administrator can change the tap's owner to a user or key that holds those reads; when the last editor refused it, changing the owner does not help: a person or key that holds those reads must change the script or explicitly take it over, which is a person's decision, not an agent's (saving the tap unchanged does not count; see the Taps documentation).
- **`Tap '<name>' was not run: its owner ...`** — the tap's owner (the user or API key that created it) may not load into the target pipeline (this includes a key that may load only into what it created), or no longer exists. The run was refused before the script ran and nothing was fed; every later run is refused the same way. Do not retry or rewrite the script. Tell the user: a person gives the owner access to the target pipeline, points the tap at a pipeline the owner may load into (`update_tap` with `target_pipeline`), or has an administrator change the tap's owner. Agents cannot change a tap's owner.
- **Script raised an exception** — read the `logs` field for the Python traceback. Common: 403/404 from the source API (auth, entitlements), timeout, JSON parse error on malformed response.
- **Subprocess timed out** — the script ran past the wall-clock ceiling for its mode: a test gets `TAP_SCRIPT_TIMEOUT_SECONDS` (`tapScriptTimeoutSeconds` from `get_version`; default 300 s), a real or scheduled run gets `TAP_RUN_TIMEOUT_SECONDS` (`tapRunTimeoutSeconds` from `get_version`; default 3600 s). The error names the mode and the variable. A test that times out while a run would have finished is expected on a large source — run it instead of shrinking it. For a real run: either the source is genuinely slower than the ceiling (the operator can raise `TAP_RUN_TIMEOUT_SECONDS`, or chunk the range via params) or the script has a bug (infinite loop, missing pagination break). A run that timed out returns the script's logs, its `[wrapper] streamed N records` progress lines and a partial record count. Read them first: a script that reached the source and was still streaming records when the timeout hit is healthy and too long, not wrong — do not rewrite it; tell the user how far it got and offer a smaller window via `params` or the operator's timeout setting.

---

## Verifying outcomes

The `publisherToken` is your handle on whether the data actually landed in the destination. It works the same for manual and scheduled runs:

- **Manual run:** the token is in the `run_tap` response.
- **Scheduled (cron) run:** call `get_tap_logs(name)` and pick the relevant entry — every log entry that submitted records includes its `publisherToken`.

Then call `get_pipeline_status(publisher_token=...)` and poll until `rollup.allDone` is true. An answer with no jobs (`rollup.jobs` empty) means the token has no runs available to you, so stop polling and report that.

The tap log only tells you the script ran. The publisher token is how you trace a run through to whether the destination has the data. Prefer `get_tap_logs` over holding the token in your own context across many turns — if the conversation is compressed or you reconnect, you can always re-derive the token from the log.

One `get_pipeline_status` call with the publisherToken sees every ingestion job this run submitted (structured taps = 1 job; document taps = N jobs, one per document).

---

## Document taps (special case)

For ingesting files (PDFs, DOCX, etc.) into vector destinations, return a list of `{uri, filename, content}` dicts where `content` is base64-encoded bytes. Set `tap_type="document"` on `create_tap`. The target_pipeline MUST have:
  - Source: `unstructuredAttributes`
  - Destination: a vector store (`qdrant`, `pgvector`, `weaviate`, `milvus`, `chroma`)

The platform maintains a per-tap ledger of processed documents (URI + content hash). On each run, documents already in the ledger are skipped — re-running a document tap is safe and only processes new or changed files. To force re-processing, call `get_tap_ledger` with `clear_uri` (one file) or `clear_all=true` (everything).

---

## Tool quick-reference

| Tool | Use for |
|---|---|
| `list_taps` | Discover what taps exist. Call before suggesting new ones. |
| `get_tap` | Read a tap's config + script. NOT for run status — use `get_pipeline_status`. |
| `create_tap` | Create or replace a tap (upserts by name). Pass `cron_expression` here when recurrence is known up-front. |
| `update_tap` | Change `enabled`, `cron_expression`, `target_pipeline`, or `description` without touching the script. |
| `create_tap` (upsert) | Replacing an existing tap's script: call `create_tap` again with the same `name` and the new `script` or `instruction`. It upserts by name. There is no separate script-only update tool. |
| `test_tap` | Validate the script without persisting. Previews the first 20 records (`limit` to change, 0 = no cap); the count is a preview, not the run's. Always run before the first real `run_tap`. |
| `run_tap` | Execute now. Pass `params` for per-call values. |
| `get_tap_logs` | Run history for a tap (manual + scheduled). Use to recover `publisherToken` for any past run. |
| `get_tap_ledger` | Document-tap-only: see/clear the dedupe ledger. |
| `get_pipeline_status` | Authoritative source for whether ingestion landed. Pass the `publisherToken` from `run_tap` or `get_tap_logs`. |
| `delete_tap` | Remove a tap and its script. |
"""


async def list_resources(ctx: ServerRequestContext | None,
                         params: PaginatedRequestParams | None) -> ListResourcesResult:
    return ListResourcesResult(resources=[
        Resource(
            uri="datris://pipeline-config-reference",
            name="Pipeline Configuration Reference",
            description="Complete reference for building Datris pipeline configurations. Covers all source types (CSV, JSON, XML, PDF), AI-powered data quality (CodeGen), AI transformations (CodeGen), and all destination types (PostgreSQL, MongoDB, Kafka, vector databases). Read this before using create_pipeline.",
            mimeType="text/plain",
        ),
        Resource(
            uri="datris://tap-workflow-reference",
            name="Tap Workflow Reference",
            description="Canonical reference for everything tap-related: creation (instruction vs script), reading platform data from a tap script (auto-injected DATRIS_PLATFORM_* env vars + query API callback — no credentials needed), per-run params, incremental sync via persistent state (DATRIS_TAP_STATE bookmarks), scheduling (with CRON cookbook), run flow + polling, error handling (persistedReason table, payload disk budget guidance), document taps, and outcome verification via publisherToken + get_tap_logs. Re-read this any time you need to verify your understanding of how taps work — including the SCHEDULING RULE for recurring data needs.",
            mimeType="text/plain",
        ),
    ])


def _text_resource(uri: str, text: str) -> ReadResourceResult:
    return ReadResourceResult(contents=[TextResourceContents(uri=uri, mimeType="text/plain", text=text)])


async def read_resource(ctx: ServerRequestContext | None,
                        params: ReadResourceRequestParams) -> ReadResourceResult:
    uri = str(params.uri)
    if uri == "datris://pipeline-config-reference":
        # Rendered per read (not at import) so the destination list tracks the
        # availability cache. to_thread keeps the availability fetch's blocking
        # `requests` call off the event loop (same rationale as call_tool).
        text = await asyncio.to_thread(_render_destination_templates, PIPELINE_CONFIG_REFERENCE)
        return _text_resource(uri, text)
    if uri == "datris://tap-workflow-reference":
        return _text_resource(uri, TAP_WORKFLOW_REFERENCE)
    raise ValueError(f"Unknown resource: {uri}")


# ---------------------------------------------------------------------------
# MCP Tools
# ---------------------------------------------------------------------------

# Profile filter: ask the Scala server which tools this session's key may
# see, so list_tools matches what the REST capability layer would actually
# allow. The tool→route mapping lives ONLY on the server (MCPToolRoutes) —
# never copy it here, it would drift. Cached per key and on-behalf-of user.
#
# What is listed, by what the platform answered:
#   - the list (`filtered: true` + `tools`)    -> exactly that list;
#   - unfiltered (`filtered: false`)            -> the full catalog;
#   - 404 (a platform older than the endpoint) -> the full catalog when the
#     platform has not answered for the key/user in this process or its last
#     answer was "no filtering"; otherwise it is treated as could not be asked,
#     so a 404 never widens a narrowed list or a refusal;
#   - refused (401, 403)                        -> no tools; this replaces the
#                                                  last good list for the key/user;
#   - could not be asked (connection error, timeout, 5xx, any other status,
#     a body that is not the expected JSON, a `tools` that is not a list of
#     strings)                                  -> what the platform last said
#     for the key/user however old (never wider than that), or the full
#     catalog when it has not answered for the key/user in this process.
# Visibility is UX; the REST layer decides every call. An answer is reused
# for 60 seconds; a refusal or a failure to ask is re-asked after 10 seconds,
# counted from when the request returned.
_allowed_tools_cache: dict[tuple[str, str], dict] = {}
_allowed_tools_lock = threading.Lock()
_ALLOWED_TOOLS_TTL = 60.0
_ALLOWED_TOOLS_FAILURE_TTL = 10.0
_ALLOWED_TOOLS_PATH = "/api/v1/mcp/tools"

# Sentinel for "the platform has not answered yet" in a cache entry's `last_good`.
_NO_GOOD_ANSWER = object()


def _allowed_tools_cache_key(api_key: str | None, on_behalf_of: str | None) -> tuple[str, str]:
    """Cache key for the tool listing: the key AND the on-behalf-of user,
    because /api/v1/mcp/tools answers per user for the `ui` key (a restricted
    user's listing is narrower than an admin's)."""
    return (api_key or "", on_behalf_of or "")


def _fetch_allowed_tools() -> tuple[int | None, str]:
    """GET the tools endpoint with this session's identity headers. Returns
    (HTTP status, body), or (None, reason) when the platform could not be
    reached at all. Never raises: any failure building or sending the
    request (headers, URL, the HTTP library) counts as could not be asked."""
    try:
        resp = requests.get(f"{DATRIS_API_URL}{_ALLOWED_TOOLS_PATH}", headers=_headers(), timeout=15)
        return resp.status_code, resp.text
    except Exception as e:  # noqa: BLE001 - any failure to ask is "could not be asked"
        return None, (str(e) or type(e).__name__)[:120]


def _error_detail(body: str) -> str:
    try:
        data = json.loads(body)
        if isinstance(data, dict) and "error" in data:
            return str(data["error"])[:120]
    except (ValueError, TypeError):
        pass
    return (body or "")[:120]


def _classify_allowed_tools_unchecked(status: int | None, body: str):
    if status is None:
        return "unreachable", str(body)[:120]
    if status == 404:
        return "not_found", None
    if status in (401, 403):
        return "refused", f"HTTP {status}: {_error_detail(body)}"
    if status != 200:
        return "unreachable", f"HTTP {status}: {_error_detail(body)}"
    try:
        data = json.loads(body)
    except (ValueError, TypeError) as e:
        return "unreachable", f"unreadable answer: {e}"[:120]
    if isinstance(data, dict) and data.get("filtered") is True:
        tools = data.get("tools")
        if isinstance(tools, list) and all(isinstance(t, str) for t in tools):
            return "answer", set(tools)
        return "unreachable", "unexpected answer shape"
    if isinstance(data, dict) and data.get("filtered") is False:
        return "answer", None
    return "unreachable", "unexpected answer shape"


def _classify_allowed_tools(status: int | None, body: str):
    """('answer', set|None) for a usable answer (None: no filtering),
    ('not_found', None) for a 404, ('refused', detail) or
    ('unreachable', detail). Never raises, whatever the body."""
    try:
        return _classify_allowed_tools_unchecked(status, body)
    except Exception as e:  # noqa: BLE001 - any body shape is "could not be asked"
        return "unreachable", f"unexpected answer shape: {type(e).__name__}"[:120]


def _allowed_tool_names() -> set | None:
    """Return the set of tool names this session's key may see, or None for
    'no filtering' (the full catalog). See the table above for each answer."""
    key = _allowed_tools_cache_key(_effective_api_key(), _session_on_behalf_of.get())
    with _allowed_tools_lock:
        cached = _allowed_tools_cache.get(key)
        if cached and time.time() - cached["checked_at"] < cached["ttl"]:
            return cached["served"]
    kind, value = _classify_allowed_tools(*_fetch_allowed_tools())
    message = None
    with _allowed_tools_lock:
        # Re-read under the lock: another listing for this key/user may have
        # written while this request was in flight, and its answer is newer
        # than the one read above.
        now = time.time()
        cached = _allowed_tools_cache.get(key)
        last_good = cached["last_good"] if cached else _NO_GOOD_ANSWER
        if kind == "not_found":
            if last_good is _NO_GOOD_ANSWER or last_good is None:
                kind = "answer"
            else:
                kind, value = "unreachable", "HTTP 404 after an earlier answer"
        if kind == "answer":
            served, ttl, last_good = value, _ALLOWED_TOOLS_TTL, value
        elif kind == "refused":
            # The refusal is now the last thing the platform said: a later
            # failure to ask must not widen it back to an older list.
            served, ttl, last_good = set(), _ALLOWED_TOOLS_FAILURE_TTL, set()
            message = f"mcp/tools: the platform refused this key ({value}); no tools are offered"
        elif last_good is not _NO_GOOD_ANSWER:
            served, ttl = last_good, _ALLOWED_TOOLS_FAILURE_TTL
            if last_good is not None and not last_good:
                message = (f"mcp/tools: could not ask the platform which tools to offer ({value}); "
                           "no tools are offered: its last answer for this key allowed none")
            else:
                message = (f"mcp/tools: could not ask the platform which tools to offer ({value}); "
                           "serving the last list it gave")
        else:
            served, ttl = None, _ALLOWED_TOOLS_FAILURE_TTL
            message = (f"mcp/tools: could not ask the platform which tools to offer ({value}) and it has not answered yet; "
                       "serving the full catalog until it does (every call is still checked by the platform)")
        _allowed_tools_cache[key] = {"checked_at": now, "ttl": ttl, "served": served, "last_good": last_good}
    if message:
        print(message, file=sys.stderr)
    return served


async def list_tools(ctx: ServerRequestContext | None,
                     params: PaginatedRequestParams | None) -> ListToolsResult:
    allowed = await asyncio.to_thread(_allowed_tool_names)
    tools = _all_tools()
    if allowed is None:
        return ListToolsResult(tools=tools)
    return ListToolsResult(tools=[t for t in tools if t.name in allowed])


# Tools that change platform state. Each gets an optional `reason` argument
# (recorded in the audit log and shown on approval cards) and a note on the
# agent-policy approval flow. Kept as a name list so the schema decoration
# never drifts from the catalog by accident: a new mutating tool that is not
# listed here simply lacks the optional argument.
_MUTATING_TOOLS = {
    "create_pipeline", "set_catalog", "rename_catalog", "delete_catalog", "restore_catalog", "enable_catalog_ordered",
    "delete_pipeline", "upload_data", "kill_job",
    "apply_dest_types", "upload_config", "update_secret", "create_tap_secret",
    "delete_tap_secret", "create_tap", "run_tap", "delete_tap", "set_tap_state",
    "test_tap", "propose_pipeline_schema", "update_tap", "restore_tap_version", "restore_pipeline_version",
    "restore_script_version",
}

_APPROVAL_NOTE = (
    " If this Datris instance's agent policy requires a person to approve this action, the call does NOT perform it: "
    "it returns status `pending_approval` with an `approvalId`. Tell the user it is waiting for approval in Datris, "
    "then poll `get_approval` with that id (pause with `wait_seconds` between polls) — do not re-issue the action."
)


def _depends_on_list(value):
    """`depends_on` as a list of tap names. A list is sent as given (an empty
    list is an explicit "none"); a comma-separated string (the UI playground
    sends text) is split."""
    if isinstance(value, str):
        return [p.strip() for p in value.split(",") if p.strip()]
    return [str(d).strip() for d in value if str(d).strip()]


# Catalog-scoped user access: a user an admin has limited to specific data
# catalogs sees only those catalogs' taps and pipelines; everything else
# answers 404 as if it did not exist. These notes go on every tool whose
# results or lookups are narrowed that way (see _CATALOG_ACCESS_TOOLS).
_CATALOG_ACCESS_NOTE = (
    " Results reflect the caller's catalog access: a 404 for a tap, pipeline or catalog name you were given "
    "means it is not available to this user, so say it is not available and do not retry other spellings or guess a similar name."
)

_CATALOG_ACCESS_CREATE_NOTE = (
    " Results reflect the caller's catalog access: a 404 for a name you were given means it is not available to this user. "
    "For a user limited to specific catalogs, a create without `catalog` is filled in with their only editable catalog, "
    "or refused with a message listing the allowed catalogs; relay that message and ask which one to use."
)

# Pipeline saves: for a catalog-limited user a new or changed table,
# collection or object-store prefix must not exist yet (the server checks it).
_CATALOG_ACCESS_PIPELINE_CREATE_NOTE = _CATALOG_ACCESS_CREATE_NOTE + (
    " For a user limited to specific catalogs, a new destination (a table, collection or object-store prefix) must not exist yet: "
    "the server refuses a save whose new destination already exists; relay that message, then choose a table or prefix name "
    "that does not exist yet or ask a user with install-wide access to save it."
)

_CATALOG_ACCESS_RAW_QUERY_NOTE = (
    " A user limited to specific catalogs cannot run free-form queries: the server refuses this tool for them, so relay "
    "the refusal and use a tool that takes a `pipeline` name instead. Otherwise results reflect the caller's catalog access, "
    "and a 404 for a name you were given means it is not available to this user."
)

_CATALOG_ACCESS_LISTING_NOTE = (
    " A user limited to specific catalogs cannot list tables or collections: the server refuses this tool for them; "
    "use `find_data` or `get_pipeline` instead."
)

# Warehouse query tools: for a catalog-limited user the server runs only its
# own preview of the pipeline's table and drops the tap-identity provenance
# columns; a caller `sql` is refused. The object-store preview takes no SQL.
_CATALOG_ACCESS_PREVIEW_NOTE = _CATALOG_ACCESS_NOTE + (
    " For a user limited to specific catalogs this tool only previews the pipeline's own table: the server refuses "
    "a `sql` argument for them, so omit it, and their rows leave out the provenance fields that identify the feeding tap."
)

_CATALOG_ACCESS_OBJECTSTORE_NOTE = _CATALOG_ACCESS_NOTE + (
    " For a user limited to specific catalogs, rows leave out the provenance fields that identify the feeding tap."
)

_CATALOG_ACCESS_TOOLS = frozenset({
    "list_pipelines", "list_taps", "find_data", "get_pipeline", "get_tap",
    "set_catalog", "rename_catalog", "get_lineage", "get_provenance",
})
# Raw table/collection and warehouse listings: they cannot be narrowed to a
# catalog, so the server refuses them for catalog-limited users.
_CATALOG_ACCESS_LISTING_TOOLS = frozenset({
    "list_postgres_databases", "list_postgres_schemas", "list_postgres_tables", "list_postgres_columns",
    "list_mongodb_databases", "list_mongodb_collections",
    "list_qdrant_collections", "list_weaviate_classes", "list_milvus_collections",
    "list_chroma_collections", "list_pgvector_collections", "browse_unity_catalog",
})
_CATALOG_ACCESS_CREATE_TOOLS = frozenset({"create_pipeline", "create_tap"})
_CATALOG_ACCESS_RAW_QUERY_TOOLS = frozenset({"query_postgres", "query_mongodb", "query_natural"})
_CATALOG_ACCESS_PREVIEW_TOOLS = frozenset({"query_snowflake", "query_sqlserver", "query_databricks"})


def _catalog_access_note(name):
    if name == "create_pipeline":
        return _CATALOG_ACCESS_PIPELINE_CREATE_NOTE
    if name in _CATALOG_ACCESS_CREATE_TOOLS:
        return _CATALOG_ACCESS_CREATE_NOTE
    if name in _CATALOG_ACCESS_RAW_QUERY_TOOLS:
        return _CATALOG_ACCESS_RAW_QUERY_NOTE
    if name in _CATALOG_ACCESS_LISTING_TOOLS:
        return _CATALOG_ACCESS_LISTING_NOTE
    if name in _CATALOG_ACCESS_PREVIEW_TOOLS:
        return _CATALOG_ACCESS_PREVIEW_NOTE
    if name == "query_objectstore":
        return _CATALOG_ACCESS_OBJECTSTORE_NOTE
    if name in _CATALOG_ACCESS_TOOLS or name.startswith("search_") or name.startswith("query_"):
        return _CATALOG_ACCESS_NOTE
    return ""


def _all_tools():
    tools = _base_tools()
    for t in tools:
        note = _catalog_access_note(t.name)
        marker = "limited to specific catalogs" if note == _CATALOG_ACCESS_LISTING_NOTE else "catalog access"
        if note and marker not in (t.description or ""):
            t.description = (t.description or "") + note
        if t.name in _MUTATING_TOOLS:
            props = t.input_schema.setdefault("properties", {})
            if "reason" not in props:
                props["reason"] = {
                    "type": "string",
                    "description": "Optional one-line reason for this change, recorded in the platform's audit log and shown to anyone asked to approve it.",
                }
            if "pending_approval" not in (t.description or ""):
                t.description = (t.description or "") + _APPROVAL_NOTE
    return tools


# Secret field names the server reads as a Databricks SQL warehouse
# (DatabricksWarehouse.SecretFieldNames); matched case-insensitively.
_DATABRICKS_WAREHOUSE_FIELDS = ("warehouse", "httpPath", "http_path", "DATABRICKS_WAREHOUSE")


def _databricks_secret_has_warehouse(secret_name):
    """True/False when the secret's fields can be read; None when they can't
    (lookup failed) — the caller then defers to the server, which resolves
    the warehouse at connection time. Uses only field presence; values are
    discarded."""
    try:
        data = json.loads(_call("get", f"/api/v1/secrets/{secret_name}"))
    except (json.JSONDecodeError, TypeError, ValueError):
        return None
    if not isinstance(data, dict) or "error" in data or not isinstance(data.get("fields"), dict):
        return None
    wanted = {n.lower() for n in _DATABRICKS_WAREHOUSE_FIELDS}
    return any(k.lower() in wanted and str(v or "").strip() for k, v in data["fields"].items())


def _base_tools():
    return [
        # --- Pipeline Management ---
        Tool(
            name="list_pipelines",
            description="List all registered pipeline configurations. Each pipeline defines a complete data processing flow: source format and schema, AI-powered data quality and transformations, and destination (database, message queue, or vector store). CALL THIS FIRST on any data-related user request — before suggesting external sources, before asking scope questions. The user almost always cares more about what's already in their Datris environment than about a generic options menu.",
            inputSchema={
                "type": "object",
                "properties": {},
            }
        ),
        Tool(
            name="get_pipeline",
            description="Get a specific pipeline configuration by name. Returns the full JSON config including source, dataQuality, transformation, preprocessor, and destination sections.",
            inputSchema={
                "type": "object",
                "properties": {
                    "pipeline": {
                        "type": "string",
                        "description": "Pipeline name"
                    }
                },
                "required": ["pipeline"]
            }
        ),
        Tool(
            name="create_pipeline",
            description="Create a pipeline. TAP-FED PIPELINES: when a tap will feed the pipeline, create and test the tap first, call propose_pipeline_schema, confirm the column types with the user, and pass the confirmed list as schema_fields — no sample content is needed and the destination gets typed columns on the first run (not mongodb: it stores documents as-is, so pass a few preview rows as JSON via content_text with a .json filename instead). FOUR destination categories: STRUCTURED (postgres, mongodb, snowflake, databricks, sqlserver) — send schema_fields (tap-fed; not mongodb) or a TINY sample (via content_text) and the schema is auto-detected; snowflake additionally REQUIRES credentialsSecret (a Platform secret with account/user/privateKey or password — discover via list_platform_secrets), warehouse, and database; databricks additionally REQUIRES credentialsSecret (a Platform secret with host plus clientId/clientSecret or token) and database (the Unity Catalog name), plus warehouse (the SQL warehouse ID) unless the Databricks secret has a `warehouse` field — in that case omit warehouse and do NOT ask the human for it (list_platform_secrets / get_platform_secret_fields show the field names); sqlserver additionally REQUIRES credentialsSecret (a Platform secret with host plus the fields its authMethod needs) and database, schema defaults to dbo, and it takes a CSV, JSON or XML sample. OBJECTSTORE (objectstore — writes Parquet files, ORC files, or an Iceberg table to MinIO or AWS S3) — same shape as structured (CSV-only, sample required for schema detection), plus objectStore-specific knobs (bucket, prefix, fileFormat, partitionBy, writeMode; keyFields for iceberg+merge; provider+credentialsSecret for S3). VECTOR (pgvector, qdrant, weaviate, milvus, chroma) — no schema; pass ONLY pipeline + destination (and optionally filename for the file-extension hint), no sample at all; a vector destination's collection, class or table must not already be used by another pipeline; the save is refused. LIVE READ (a Live Read pipeline, destination `scratch`) — same sample-required shape as structured, nothing is landed; the run's rows come back on the status rollup (`resultPreview`) and via get_pipeline_result; results expire — use it when the user wants an answer now, a validation result, or a transformed view with no reason to keep the rows (see the KEEP-OR-READ-LIVE RULE). SAMPLE-SIZE RULE: content_text is the fallback for data without a tap (a file in hand, pasted rows); the sample exists ONLY for schema detection and every column lands as string — send the header row plus 3-5 representative rows, NEVER a full dataset. Composing hundreds of rows here wastes minutes of generation time; the real data arrives later via the tap or upload_data. Prefer content_text (plain text) over content (base64) — the server encodes it for you. FIELD PROTECTION: when the user asks to protect sensitive fields, pass `protect` (field name → {method: hmac|mask|redact|drop|encrypt}) so those fields are protected before any AI stage or destination sees them; confirm the fields with the user, never guess. CODEGEN SCRIPTS: an AI rule or AI transformation is turned into a Python script when the pipeline is saved and every run executes that stored script; the result's `codegenScripts` says per kind whether it is ready or pending (pending: the first run generates it) — relay a pending reason to the user. With a code repository configured the script is committed there; an entry's `warning` means the file was edited in the repository and was not overwritten — relay it as written. CHANGING A DESTINATION: calling this for an existing pipeline saves over it; a changed destination leaves the earlier data in place, and the response says so in `warnings`, one line per table, collection, prefix, topic or vector collection left (kept, no longer written, and not removed when the pipeline is deleted) — relay those lines to the user.",
            inputSchema={
                "type": "object",
                "properties": {
                    "content": {
                        "type": "string",
                        "description": "Base64-encoded sample data. Prefer content_text instead — it's the same thing without you having to base64-encode. Only use this form when you already have base64 in hand (e.g. relaying an attachment). OMIT for vector destinations — the file goes through upload_data after this call returns."
                    },
                    "content_text": {
                        "type": "string",
                        "description": "Plain-text sample data (the server base64-encodes it for you) — the fallback for data without a tap (a file in hand, pasted rows) for structured destinations (postgres, mongodb, snowflake, databricks, sqlserver) and objectstore; tap-fed pipelines pass schema_fields instead. For sqlserver a CSV, JSON or XML sample all work. Header row + 3-5 representative rows ONLY; never a full dataset (the sample is used solely for schema auto-detection). Ignored if content is also set. OMIT for vector destinations."
                    },
                    "filename": {
                        "type": "string",
                        "description": "Filename (e.g., data.csv, report.json, orders.xml). REQUIRED for structured destinations and objectstore. Optional for vector destinations — only used as a fileExtension hint (defaults to txt)."
                    },
                    "pipeline": {
                        "type": "string",
                        "description": "Pipeline name"
                    },
                    "destination": {
                        "type": "string",
                        "enum": ["postgres", "mongodb", "snowflake", "databricks", "sqlserver", "objectstore", "qdrant", "weaviate", "milvus", "chroma", "pgvector", "scratch"],
                        "description": "Destination type (default: postgres for CSV, mongodb for JSON/XML). 'scratch' = Live Read: hand the rows back, land nothing. Use it when nothing should be landed and the rows should come back to the caller (status rollup resultPreview + get_pipeline_result); table/database/keyFields are ignored for it. Use 'objectstore' for Parquet files, ORC files, or an Iceberg table (fileFormat=iceberg) in MinIO (default provider) or AWS S3 (set provider=s3). Use 'snowflake' to load the user's Snowflake account — requires credentialsSecret, warehouse, and database. Use 'databricks' to load a Unity Catalog managed Delta table in the user's Databricks workspace — requires credentialsSecret and database (Unity Catalog name), plus warehouse (SQL warehouse ID) unless the secret has a `warehouse` field. Use 'sqlserver' to load the user's Microsoft SQL Server or Azure SQL database — requires credentialsSecret and database; accepts CSV, JSON or XML samples (JSON/XML land as one document column)."
                    },
                    "table": {
                        "type": "string",
                        "description": "Destination table or collection name (default: pipeline name). Ignored for objectstore (the destination is bucket+prefix, not a table)."
                    },
                    "database": {
                        "type": "string",
                        "description": "Destination database name (default: datris). Ignored for objectstore. REQUIRED for snowflake — there is no default Snowflake database; ask the user which one to load. REQUIRED for databricks — it names the Unity Catalog CATALOG; there is no default, ask the user. REQUIRED for sqlserver — the database on the user's server; there is no default, ask the user."
                    },
                    "schema": {
                        "type": "string",
                        "description": "Destination schema. Applies to destination=snowflake (default: PUBLIC), destination=databricks (default: default) and destination=sqlserver (default: dbo). Simple identifiers resolve case-insensitively; names with hyphens/spaces are quoted (double quotes on Snowflake, backticks on Databricks, brackets on SQL Server)."
                    },
                    "warehouse": {
                        "type": "string",
                        "description": "Compute that runs the load. For destination=snowflake: the virtual warehouse NAME (e.g. DATRIS_WH). For destination=databricks: the SQL warehouse ID from the warehouse's Connection details — the trailing segment of the HTTP path /sql/1.0/warehouses/<id> — NOT the warehouse name. REQUIRED for snowflake. For databricks, optional when the Databricks secret has a `warehouse` field (the pipeline then uses it — do not ask the human); otherwise required. Ignored for other destinations."
                    },
                    "role": {
                        "type": "string",
                        "description": "Optional Snowflake role to assume (e.g. DATRIS_LOADER). Only applies to destination=snowflake; omit to use the service user's default role."
                    },
                    "delimiter": {
                        "type": "string",
                        "description": "CSV delimiter (default: comma)"
                    },
                    "header": {
                        "type": "boolean",
                        "description": "Whether CSV has a header row (default: true)"
                    },
                    "keyFields": {
                        "type": "array",
                        "items": {"type": "string"},
                        "description": "Optional natural-key columns used to dedupe / upsert rows on every run. Applies to postgres, mongodb, snowflake, databricks, and sqlserver destinations, and to objectstore when fileFormat=iceberg and writeMode=merge (required there; for objectstore it is DROPPED unless fileFormat=iceberg and writeMode=merge). Example: ['user_id', 'event_date'] — rows with the same (user_id, event_date) will replace the existing row instead of appending. On Postgres this triggers a staging + INSERT…ON CONFLICT path; on Mongo it uses upsertJSON; on Snowflake it uses MERGE via a temp staging table; on Databricks it uses MERGE directly from the staged file; on SQL Server it uses MERGE via a temp staging table; on an Iceberg table it is a MERGE INTO keyed on those columns. NOTE: on conflict, ALL non-key columns from the incoming row overwrite the existing row, including NULLs (true upsert semantics, not non-null merge). If your source emits partial rows, coalesce upstream. Omit to append on every run (default behavior)."
                    },
                    "truncate": {
                        "type": "boolean",
                        "description": "Optional. When true, the destination table/collection is truncated before each run, so only the latest run's data is kept. Only applies to postgres, mongodb, snowflake, databricks, and sqlserver destinations (on Databricks the replace is a single atomic Delta commit). Default false (append). Mutually useful with — but distinct from — keyFields: truncate wipes everything each run, keyFields upserts per natural key."
                    },
                    "bucket": {
                        "type": "string",
                        "description": "Object-store bucket name. Only applies to destination=objectstore. For MinIO this is optional (default: {environment}-data). For S3 (provider=s3) this is REQUIRED — there is no global default S3 bucket."
                    },
                    "prefix": {
                        "type": "string",
                        "description": "Object-store key prefix under the bucket (e.g. 'sales/daily'). REQUIRED for destination=objectstore."
                    },
                    "fileFormat": {
                        "type": "string",
                        "enum": ["parquet", "orc", "iceberg"],
                        "description": "Object-store storage format. Only applies to destination=objectstore. 'parquet' and 'orc' write loose columnar files under the prefix; 'iceberg' writes a table at the prefix (snapshots, schema evolution, and writeMode=merge with keyFields). Default: parquet."
                    },
                    "partitionBy": {
                        "type": "array",
                        "items": {"type": "string"},
                        "description": "Optional partition columns for objectstore writes. Spark creates a directory structure based on the distinct values of these columns. Field names must be in the destination schema. Example: ['dt', 'region']."
                    },
                    "writeMode": {
                        "type": "string",
                        "enum": ["append", "overwrite", "ignore", "errorifexists", "merge"],
                        "description": "Object-store write mode. Only applies to destination=objectstore. Default: append. 'merge' is only valid with fileFormat=iceberg and requires keyFields — rows whose key matches an existing row replace it, the rest are inserted."
                    },
                    "deleteBeforeWrite": {
                        "type": "boolean",
                        "description": "When true, delete existing objects under the prefix before writing. Only applies to destination=objectstore. Default: false. Distinct from writeMode=overwrite (which is Spark-level)."
                    },
                    "provider": {
                        "type": "string",
                        "enum": ["minio", "s3"],
                        "description": "Object-store provider. Only applies to destination=objectstore. Default 'minio' (the platform's built-in store). Set to 's3' to write to AWS S3 — that requires bucket AND credentialsSecret."
                    },
                    "endpoint": {
                        "type": "string",
                        "description": "S3 endpoint URL override. Only applies to destination=objectstore + provider=s3. Must use https://. Leave unset for the AWS regional default. Ignored for provider=minio."
                    },
                    "credentialsSecret": {
                        "type": "string",
                        "description": "Name of an existing PLATFORM secret holding destination credentials. For objectstore + provider=s3: fields accessKey, secretKey, region (optionally sessionToken); REQUIRED unless Datris runs in AWS with an instance role. For snowflake: fields account, user, and privateKey (key-pair auth) or password; ALWAYS required. For databricks: fields host, plus clientId/clientSecret (service-principal OAuth) or token (personal access token); ALWAYS required. For sqlserver: field host (optional port), plus by authMethod — sql (default): user, password; entraServicePrincipal: clientId, clientSecret, tenantId; entraPassword: user, password; entraManagedIdentity: optional managedIdentityClientId; kerberos: principal, password; ALWAYS required. Discover candidates via list_platform_secrets and verify field shape via get_platform_secret_fields. The agent cannot create this secret — if none exists, ask the user to create one on Configuration → Secrets → Platform."
                    },
                    "codegen_rule": {
                        "type": "string",
                        "description": "Optional data quality validation rule as a plain-English instruction. Only add when the user explicitly requests validation. Datris will generate a Python validation script from this instruction and run it locally against all data. Pass the checks the user confirmed verbatim, character for character, as a numbered list, one check per line, each naming the column it covers; add nothing they did not confirm. Pair with `codegen_rule_on_failure` (`warn` | `error`) as the user chose."
                    },
                    "codegen_rule_on_failure": {
                        "type": "string",
                        "enum": ["error", "warn"],
                        "description": "Optional. What a row that fails the data-quality rule does: `error` (default) fails the run; `warn` logs the failing row and keeps loading. Only read together with `codegen_rule`. Pass what the user chose when confirming the checks."
                    },
                    "schema_fields": {
                        "type": "array",
                        "items": {
                            "type": "object",
                            "properties": {
                                "name": {"type": "string"},
                                "type": {"type": "string", "enum": ["string", "boolean", "int", "bigint", "float", "double", "date", "timestamp"]}
                            },
                            "required": ["name", "type"]
                        },
                        "description": "The column types the user confirmed from propose_pipeline_schema, as [{name, type}]. Pass it for a tap-fed pipeline INSTEAD of content/content_text: the server builds the schema from these names and applies these types, so the destination gets typed columns on the first run. Names match the generated columns case-insensitively; every name must be a column. Types: string, boolean, int, bigint, float, double, date, timestamp. Composes with protect, protect_preset, codegen_rule and codegen_transform. Accepted for postgres, snowflake, databricks, sqlserver, objectstore and scratch; rejected for mongodb (documents are stored as-is — pass a JSON content_text sample) and vector destinations (no column schema)."
                    },
                    "protect": {
                        "type": "object",
                        "additionalProperties": {
                            "type": "object",
                            "properties": {
                                "method": {"type": "string", "enum": ["hmac", "mask", "redact", "drop", "encrypt"]},
                                "preserve": {"type": "string", "enum": ["last4", "domain", "year", "first3"]}
                            },
                            "required": ["method"]
                        },
                        "description": "OMIT BY DEFAULT. Field name → protection policy, e.g. {\"account_id\": {\"method\": \"hmac\"}, \"contact_email\": {\"method\": \"mask\", \"preserve\": \"domain\"}}. Each policy is set as `protect` on the matching schema field (case-insensitive name match); a name not in the detected schema is an error and nothing is saved. For a JSON source (schema is the single `_json` field) each name is a top-level key and is added beside `_json`. Protected fields are rewritten before data quality, transformation, and every destination, so no AI stage sees their raw values. hmac = deterministic pseudonym, mask = asterisks (preserve last4/domain/year/first3 keeps that part), redact = fixed marker, drop = remove the column, encrypt = ciphertext reversible on the Datris server only, by an operator holding the protect:reveal capability, never by an agent. hmac/mask/redact/encrypt need string fields; a keyFields column may only use hmac. The raw ingest object is deleted once the protected copy exists. Only set this when the user asked to protect fields, and confirm with them which fields and methods — never decide from column names yourself. suggest_field_protection can propose policies; pass only the ones the user accepted."
                    },
                    "protect_preset": {
                        "type": "string",
                        "enum": ["hipaa-safe-harbor"],
                        "description": "OMIT BY DEFAULT. Keep a field-protection preset enforced on this pipeline (saved as protection.preset; delimited/CSV sources only). Every field the preset classifies, now and in later saves or new columns, must carry `protect` or be listed in protect_exempt, otherwise the server refuses the save naming the field. Pass the protect map the user confirmed from suggest_field_protection with the same preset. Only set this when the user asked for the preset."
                    },
                    "protect_exempt": {
                        "type": "array",
                        "items": {"type": "string"},
                        "description": "OMIT BY DEFAULT. Field names the user chose to leave unprotected under protect_preset (saved as protection.presetExempt). Only with protect_preset, and only names the user confirmed."
                    },
                    "codegen_transform": {
                        "type": "string",
                        "description": "Optional transformation instruction as a plain-English description. Only add when the user explicitly requests transformation. Datris will generate a Python script from this instruction and run it locally to transform all data. Pass the transformations the user confirmed verbatim, character for character, as a numbered list, one per line, each naming the column it changes; add nothing they did not confirm."
                    },
                    "catalog": {
                        "type": "string",
                        "description": "OMIT BY DEFAULT. Catalogs are a user-chosen organizational convention — do NOT set a catalog unless the user has explicitly asked to group this pipeline under a named catalog. Assigning one for them puts the pipeline into a taxonomy they didn't ask for. When unset, the platform shows the pipeline as Uncataloged, which is the correct default. Uncataloged and All (any case) are reserved and cannot be used as a catalog name; the server refuses them with 400."
                    },
                    "authoritative": {
                        "type": "boolean",
                        "description": "OMIT BY DEFAULT. Pass false only when the user says this pipeline lands a derived copy (a rollup, a replica, an index built from another dataset) rather than the system of record. A pipeline's single destination is the authoritative copy by default; lineage and find_data mark derived copies so agents cite the right one. Setting it does not allow writing to a destination used by a pipeline you cannot see; that save is refused."
                    },
                    "unity_catalog": {
                        "type": "boolean",
                        "description": "OMIT BY DEFAULT. Pass true only when the user asks for Unity Catalog. Supported for destination=databricks and for destination=objectstore with fileFormat=iceberg; the server rejects it elsewhere. Object store + iceberg: after each successful write the table is registered in Unity Catalog as <catalog>.<schema>.<pipeline> — also pass unity_catalog_secret and unity_catalog_catalog (for Databricks Unity Catalog also pass unity_catalog_mode=managed with provider s3) (unity_catalog_schema optional, default \"default\"); the metastore needs external data access enabled, the principal EXTERNAL USE SCHEMA on the schema, and an external location covering the S3 path; a failed registration is a warning on the run, not a failed load. Databricks: after each successful load, pushes a table comment, provenance column comments, tags (datris_pipeline, datris_catalog, datris_dq_status, managed_by) and table properties (last run id, config version, lineage path) to Unity Catalog. The service principal needs GRANT APPLY TAG ON SCHEMA on the target schema, or tagging is reported as a warning on the run (the load still succeeds). Also publishes External Lineage (tap/upload → pipeline → table, the config key `lineage`, default on), which needs CREATE EXTERNAL METADATA on the metastore; a missing grant is a warning, not a failed load. The install may already turn this on by default for Databricks pipelines (DATRIS_UNITY_CATALOG_DEFAULT=enabled), so a Databricks pipeline created without it can still sync; GET /api/v1/pipelines/<name>/unity-catalog shows enabledBy (pipeline or default). Opting one pipeline out takes \"unityCatalog\": {\"enabled\": false} in its config."
                    },
                    "unity_catalog_secret": {
                        "type": "string",
                        "description": "Only with unity_catalog=true on destination=objectstore + fileFormat=iceberg (ignored otherwise). Name of an existing PLATFORM secret for the Unity Catalog workspace: field host, plus clientId/clientSecret (service-principal OAuth) or token. Usually the same secret a Databricks pipeline uses. Discover via list_platform_secrets; the agent cannot create it."
                    },
                    "unity_catalog_catalog": {
                        "type": "string",
                        "description": "Only with unity_catalog=true on destination=objectstore + fileFormat=iceberg (ignored otherwise). The Unity Catalog catalog the table is registered under. No default — ask the user."
                    },
                    "unity_catalog_schema": {
                        "type": "string",
                        "description": "Only with unity_catalog=true on destination=objectstore + fileFormat=iceberg (ignored otherwise). The Unity Catalog schema the table is registered under. Default: default."
                    },
                    "unity_catalog_mode": {
                        "type": "string",
                        "enum": ["register", "rest", "managed"],
                        "description": "Absent means register. Only with unity_catalog=true on destination=objectstore + fileFormat=iceberg (ignored otherwise). managed is the mode for Databricks Unity Catalog: the catalog chooses the table's location in the pipeline's bucket (the schema needs a MANAGED LOCATION there), every write commits through the catalog, provider must be s3 (minio only with a non-Databricks catalog secret carrying icebergRestPath), deleteBeforeWrite is rejected, and any refusal fails the run. rest commits every write through the Unity Catalog Iceberg REST catalog at the pipeline's prefix (catalogs that honour a requested location, not Databricks). Once a table is committed through the catalog the pipeline cannot switch to another mode. Pass rest only when the user asks to keep a non-Databricks catalog current."
                    }
                },
                "required": ["pipeline"]
            }
        ),
        Tool(
            name="set_catalog",
            description=(
                "Set or clear the catalog grouping label on an existing pipeline or tap. "
                "ONLY call this when the user has explicitly asked to organize work under a named catalog. "
                "Do NOT call it proactively — catalogs are a user-chosen organizational convention; "
                "assigning one for them puts the pipeline/tap into a taxonomy they didn't ask for. "
                "Pass exactly one of `pipeline` or `tap` to identify the target. Pass `catalog` to set the label, or omit it (or pass an empty string) to clear it. "
                "Survives subsequent re-ingests — `datris ingest` no longer rewrites an existing pipeline's config."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "pipeline": {
                        "type": "string",
                        "description": "Pipeline name to update. Mutually exclusive with `tap`."
                    },
                    "tap": {
                        "type": "string",
                        "description": "Tap name to update. Mutually exclusive with `pipeline`."
                    },
                    "catalog": {
                        "type": "string",
                        "description": "Catalog label. Omit or pass an empty string to clear the label. Uncataloged and All (any case) are reserved and cannot be used as a catalog name; the server refuses them with 400. An item that already carries such a name keeps it when saved, but no other item can be moved into it; relay the server's message to the user."
                    },
                },
                "required": []
            }
        ),
        Tool(
            name="rename_catalog",
            description=(
                "Rename a catalog: every tap and pipeline labelled with `catalog` is relabelled to `new_name` in one server-side operation, "
                "and the empty-catalog placeholder moves with it. Call this ONLY when the user has explicitly asked to rename that catalog — "
                "never to emulate a rename by calling set_catalog on each item. "
                "`new_name` must not already exist: a rename never merges catalogs and is refused if the target exists. To combine two "
                "catalogs, move their items with set_catalog. Uncataloged cannot be renamed, and `new_name` must use letters, digits, "
                "'_' and '-' only. If the caller may not move every item, or (for an API key) may not write them under `new_name`, the rename "
                "is refused with 403 and nothing changes; a key limited to one catalog cannot rename it. Items that could not be moved for "
                "another reason come back under `failed` (the rest still move); report them to the user. "
                "API keys whose capabilities are scoped to the old catalog name are listed under `affectedKeys` — they keep the old scope and "
                "no longer match the renamed items, so tell the user an administrator may need to update those keys."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "catalog": {
                        "type": "string",
                        "description": "Current catalog name."
                    },
                    "new_name": {
                        "type": "string",
                        "description": "New catalog name (letters, digits, '_' and '-'). Uncataloged and All (any case) are reserved and cannot be used as a catalog name; the server refuses them with 400. A catalog named All can still be renamed to another name."
                    },
                },
                "required": ["catalog", "new_name"]
            }
        ),
        Tool(
            name="delete_catalog",
            description=(
                "Delete a catalog by moving every tap and pipeline in it to Uncataloged and removing the catalog. "
                "No tap, pipeline or data is deleted. Call this ONLY when the user has explicitly asked to delete that catalog. "
                "Uncataloged itself cannot be deleted. If the caller may not move every item, or (for an API key) may not write them in "
                "Uncataloged, the delete is refused with 403 and nothing changes; a key limited to one catalog cannot delete it while it holds "
                "taps or pipelines (a catalog with no items still deletes). Items that "
                "could not be moved for another reason come back under `failed` (the rest still move); report them to the user. Deleting a catalog together with its items and their data is available via the API or UI, "
                "not through this tool."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "catalog": {
                        "type": "string",
                        "description": "Catalog name to delete."
                    },
                },
                "required": ["catalog"]
            }
        ),
        Tool(
            name="export_catalog",
            description=(
                "Back up a catalog: returns one zip archive of every tap and pipeline in it (definitions, each tap's script and "
                "incremental state, referenced validation schemas). Read-only. Secret values are never included; the manifest lists "
                "the secret names the catalog needs. Returns `manifest` (catalog, taps, pipelines, requiredSecrets, warnings) first, "
                "then `archiveBase64` and `sizeBytes`. Answer questions about the archive from `manifest`; pass `archiveBase64` "
                "unchanged to restore_catalog. Uncataloged cannot be exported."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "catalog": {
                        "type": "string",
                        "description": "Catalog name to export."
                    },
                },
                "required": ["catalog"]
            }
        ),
        Tool(
            name="catalog_enable_order",
            description=(
                "Read-only. The order to enable a catalog's taps in: taps grouped into levels, level 1 first (taps that read no "
                "other tap's tables), then the taps that read tables produced by level 1, and so on. A tap's dependencies are its "
                "declared `dependsOn` or, when it declares none, the taps the platform inferred from the tables its script queries. "
                "Per tap: `hasPassingTest` (last test run succeeded on the tap's current script; a test of an older script does not count), `lastRealRunLanded` (last real run landed records), "
                "`blockedBy` (dependencies that have not landed data yet) and `ready`. A tap whose sources have not landed data "
                "fails its test, so run the sources first. Taps on a dependency cycle are listed under `cycles`. Use it to answer "
                "\"what order do I enable these in\", e.g. after restore_catalog, where every tap is disabled with no data landed."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "catalog": {
                        "type": "string",
                        "description": "Catalog name."
                    },
                },
                "required": ["catalog"]
            }
        ),
        Tool(
            name="restore_catalog",
            description=(
                "Restore a catalog archive produced by export_catalog as catalog `catalog` (the same or a new name). "
                "Call this ONLY when the user has explicitly asked to restore and named the archive to use. "
                "A restore never merges: it is refused (with the clashing names) when the catalog already exists or any archived "
                "tap or pipeline name exists anywhere on this install. mode=overwrite replaces only items already in `catalog` and "
                "needs `confirm` equal to the catalog name. It never writes secrets: missing ones come back under `missingSecrets` "
                "for the user to create. Restored taps are left disabled; tell the user to test and enable them. "
                "Items that could not be restored come back under `failed`; report them. "
                "Archived AI scripts are restored as-is unless `regenerate_scripts` is set; `scriptsImported`, "
                "`scriptsRegenerated` and `scriptsKept` (a live script left in place; both with the reason) say which were which. "
                "The response carries `sourceEnvironment` (where the archive was exported) and `targetEnvironment` (this install), "
                "plus a warning when they differ; tell the user."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "catalog": {
                        "type": "string",
                        "description": "Catalog name to restore into (letters, digits, '_' and '-'). Uncataloged and All (any case) are reserved and cannot be used as a catalog name; the server refuses them with 400."
                    },
                    "archive_base64": {
                        "type": "string",
                        "description": "The archive as base64 (the `archiveBase64` value export_catalog returned)."
                    },
                    "mode": {
                        "type": "string",
                        "enum": ["new", "overwrite"],
                        "description": "new (default): the catalog and every archived name must not exist yet. overwrite: replace items already in this catalog; needs confirm."
                    },
                    "confirm": {
                        "type": "string",
                        "description": "Required for mode=overwrite: the catalog name, repeated."
                    },
                    "restore_state": {
                        "type": "boolean",
                        "description": "Optional, default true. false skips each tap's incremental state (for a copy that should start from scratch)."
                    },
                    "regenerate_scripts": {
                        "type": "boolean",
                        "default": False,
                        "description": "Optional, default false. true regenerates each pipeline's AI scripts on this install instead of restoring the archived ones."
                    },
                },
                "required": ["catalog", "archive_base64"]
            }
        ),
        Tool(
            name="enable_catalog_ordered",
            description=(
                "Start one server-side job that enables a catalog's taps in their enable order (see catalog_enable_order): "
                "level by level, each tap is tested if it has no passing test, enabled, given one real run, and the job waits "
                "until that run's data has landed before moving on. A tap whose source did not land data is skipped with the "
                "reason; every tap's outcome is reported. Call this ONLY when the user has asked to enable the catalog's taps. "
                "It returns at once with the job id and the plan; follow progress with catalog_enable_order (its `job` block), "
                "pausing with `wait_seconds` between polls, until `job.active` is false, then report each tap's phase and reason. "
                "While the job runs, do not call run_tap, test_tap or update_tap on that catalog's taps: the job is already "
                "running them. Refused while another enable job for the catalog is running, or when its taps have a dependency "
                "cycle (the `cycles` are returned). Cancelling is done by the user in Datris."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "catalog": {
                        "type": "string",
                        "description": "Catalog name."
                    },
                },
                "required": ["catalog"]
            }
        ),
        Tool(
            name="delete_pipeline",
            description=(
                "Delete a pipeline. This is DESTRUCTIVE: by default it removes BOTH the "
                "pipeline configuration AND the data at the destinations it writes to now "
                "(tables, collections, object-store files, vector collections). "
                "It never removes a Kafka topic, an ActiveMQ queue or a REST endpoint, and data at a "
                "destination the pipeline wrote to before a save changed it is kept; anything else kept "
                "is named in `warnings`. "
                "It also wipes document-tap ledgers and staged files for any tap that "
                "targets this pipeline, so a recreate gets a clean re-ingest. "
                "Default (no flags): deletes both config and data. "
                "keep_data=true removes the config and leaves the table, collection or files where they are; "
                "the response lists what was left in `kept`. It is refused for a vector destination "
                "(nothing is deleted), and the kept data is no longer managed by any pipeline. "
                "keep_data and keep_config cannot be combined. "
                "If you want to keep the config but wipe the destination data (\"reset\"), "
                "pass keep_config=true; the config survives, the data does not. "
                "A vector collection another pipeline also writes to is kept and reported in `warnings`; "
                "a keep_config=true reset then leaves that shared collection and the document-tap ledgers as they are. "
                "Likewise, a table or collection another pipeline also writes to is kept and reported in `warnings`. "
                "A table, collection, files or a vector collection the store could not remove is reported in `warnings`; "
                "the configuration is deleted regardless, so relay the warning (it names what to remove in the store; after a "
                "keep_config=true reset, the reset can be run again once the store is available, and a reset whose data "
                "could not be removed keeps the document-tap ledgers). "
                "ALWAYS confirm with the user before calling this tool."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "pipeline": {
                        "type": "string",
                        "description": "Pipeline name to delete"
                    },
                    "keep_config": {
                        "type": "boolean",
                        "description": "If true, delete only the destination data but keep the pipeline config (useful for a clean reset). Default false (full delete of both config and data).",
                        "default": False
                    },
                    "keep_data": {
                        "type": "boolean",
                        "description": "If true, delete only the pipeline config and leave the destination table, collection or files in place (listed in `kept`; no pipeline manages them afterwards). Refused for a vector destination. Cannot be combined with keep_config. Default false (full delete of both config and data).",
                        "default": False
                    }
                },
                "required": ["pipeline"]
            }
        ),
        Tool(
            name="upload_data",
            description="Upload data to a registered pipeline for processing. Send the ENTIRE file content as a single base64-encoded string in ONE call — do not pre-split or chunk the content client-side. Vector destinations (pgvector, qdrant, weaviate, milvus, chroma) apply recursive chunking server-side using the pipeline's configured chunkSize/chunkOverlap; for those, one upload_data call yields many embedded chunks automatically. The pipeline's rules are applied: schema validation, data quality checks, transformations, then routing to the configured destination. A Live Read (`scratch`) pipeline validates or transforms the file and hands the rows back (status rollup `resultPreview`, then get_pipeline_result) instead of landing them. Returns a pipelineToken for tracking job status via get_job_status.",
            inputSchema={
                "type": "object",
                "properties": {
                    "content": {
                        "type": "string",
                        "description": "Base64-encoded file content"
                    },
                    "filename": {
                        "type": "string",
                        "description": "Filename (e.g., data.csv, report.json, orders.xml)"
                    },
                    "pipeline": {
                        "type": "string",
                        "description": "Pipeline name to process the data with"
                    }
                },
                "required": ["content", "filename", "pipeline"]
            }
        ),
        Tool(
            name="get_job_status",
            description=(
                "Get job status for an upload_data submission. Pass `pipeline_token` (returned from upload_data) for the recommended path. "
                "Pass `pipeline_name` instead for a paginated summary of recent jobs for that pipeline. "
                "When queried by `pipeline_token`, the response is `{rollup: {allDone, status, jobs: [...]}, events: [...]}` — "
                "poll every few seconds until `rollup.allDone` is true, then read `rollup.status` (`success` | `warning` | `error`) for the outcome. "
                "An answer with no jobs (`rollup.jobs` empty) means the token has no runs available to you, so stop polling and report that. "
                "Per-job detail is in `rollup.jobs[]` with `pipelineToken`, `pipeline`, `filename`, `status`, `startedAt`, `lastEventAt`, `elapsed`, and `lastError` (populated on failure with `processName` and `description`). "
                "`events[]` is the raw begin/info/end audit trail; the rollup is the source of truth for completion. "
                "A failed run's `description` gives the error and its causes in plain words; the full stack trace is not included here (it is in the server log under the run's token and in the Ops activity view). "
                "When queried by `pipeline_name`, the response is a paginated array (20 per page, newest first) of that pipeline's summary rows only; the most recent job is index 0 and its `status` field is `success` | `warning` | `processing` | `error`. "
                "The name must match the pipeline's name exactly, including letter case (surrounding spaces are ignored); runs recorded under an earlier name of a renamed pipeline are not included, and a name that matches no runs you can see returns an empty array. "
                "Do NOT proceed to query/search until the job is in a terminal state."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "pipeline_token": {
                        "type": "string",
                        "description": "Pipeline token returned from upload_data"
                    },
                    "pipeline_name": {
                        "type": "string",
                        "description": "Exact pipeline name (case-sensitive) to get a paginated summary of that pipeline's recent jobs"
                    },
                    "page": {
                        "type": "integer",
                        "description": "Page number for paginated results (default: 1)"
                    }
                }
            }
        ),
        Tool(
            name="kill_job",
            description="Kill a running pipeline job by its pipeline token. The job thread will be interrupted and the job marked as cancelled.",
            inputSchema={
                "type": "object",
                "properties": {
                    "pipeline_token": {
                        "type": "string",
                        "description": "Pipeline token of the running job to kill"
                    }
                },
                "required": ["pipeline_token"]
            }
        ),
        Tool(
            name="profile_data",
            description="Send data and use AI to generate a comprehensive data profile: summary statistics per column, data quality issues detected, and suggested validation rules. Use the suggested aiRule when building a pipeline's dataQuality section. The server may withhold row values from the model (DATRIS_AI_SAMPLE_VALUES=false): the profile is then built from column statistics or structure only, sampleValues are empty, and the result carries valuesWithheld: true. If the AI model declines the request (a provider safety decline), the result carries aiDeclined: true and holds the server's column statistics only, with empty qualityIssues and recommendations: read that as no AI review, not as a clean file.",
            inputSchema={
                "type": "object",
                "properties": {
                    "content": {
                        "type": "string",
                        "description": "Base64-encoded file content"
                    },
                    "filename": {
                        "type": "string",
                        "description": "Filename (e.g., sample.csv)"
                    },
                    "delimiter": {
                        "type": "string",
                        "description": "CSV delimiter (default: comma)"
                    },
                    "header": {
                        "type": "boolean",
                        "description": "Whether CSV has a header row (default: true)"
                    },
                    "sample_size": {
                        "type": "integer",
                        "description": "Number of rows to sample for profiling (default: 200)"
                    }
                },
                "required": ["content", "filename"]
            }
        ),
        Tool(
            name="get_dest_types",
            description="Propose real column types for a pipeline whose destination columns are all stored as text (the default for agent-created pipelines). Stateless: samples up to 1000 rows that already landed in the destination, infers types deterministically, and returns per-column evidence — a few sample values, plus (for columns kept as string by a dirty value) the offending value and the type it blocked. Only for postgres, snowflake, databricks, and sqlserver destinations (on sqlserver, `_json`/`_xml` document columns are never retyped). Not available when the pipeline also writes an object store (its files share the destination field types and cannot be retyped in place). Otherwise `eligible: false` with a `reason` of destination-not-supported, shared-with-object-store, already-typed, or no-landed-rows (run the pipeline once first). Nothing is stored or changed by this call.",
            inputSchema={
                "type": "object",
                "properties": {
                    "pipeline": {
                        "type": "string",
                        "description": "Pipeline name"
                    },
                },
                "required": ["pipeline"]
            }
        ),
        Tool(
            name="suggest_field_protection",
            description="Suggest per-field protection (hmac, mask with an optional preserve, redact, drop, or none, each with a one-line reason) for a pipeline's source fields, computed by the configured CodeGen model from field NAMES and TYPES ONLY: no row value is sent to the model. Stateless: nothing is saved or changed. Pass `pipeline` (an existing pipeline name; its stored source schema is used) or `fields` (an array of {name, type}, e.g. the schema you are about to create). A field that already carries `protect` shows it as `current` next to the suggestion. Show the suggestions to the user and ask which to accept before passing any of them as the `protect` map to `create_pipeline`; never apply them on your own. With `preset` (delimited sources only) the server's rule-based preset classifier is used instead of the model: each field gets an identifier class, a method and a reason, and the result lists the fields it did not recognise and review notes; show all of it, including the review notes, to the user.",
            inputSchema={
                "type": "object",
                "properties": {
                    "preset": {
                        "type": "string",
                        "enum": ["hipaa-safe-harbor"],
                        "description": "Optional preset to classify against instead of the model (delimited/CSV sources only). The result can be enforced on create_pipeline with protect_preset."
                    },
                    "pipeline": {
                        "type": "string",
                        "description": "Existing pipeline name (use this OR fields)"
                    },
                    "fields": {
                        "type": "array",
                        "description": "Fields to classify (use this OR pipeline): [{\"name\": ..., \"type\": ...}]",
                        "items": {
                            "type": "object",
                            "properties": {
                                "name": {"type": "string"},
                                "type": {"type": "string"}
                            },
                            "required": ["name", "type"]
                        }
                    },
                },
            }
        ),
        Tool(
            name="apply_dest_types",
            description="Apply destination column types to an all-string pipeline. Not available when the pipeline also writes an object store (refused with the reason; nothing changes). REQUIRES explicit user approval first. Landed data is migrated before the config changes (postgres retypes in place; sqlserver validates with TRY_CONVERT then retypes in place with ALTER COLUMN in one transaction, leaving `_json`/`_xml` document columns as they are; snowflake/databricks validate then swap the table) — the migration locks or replaces the table, so do NOT apply while a run is in flight. Any landed value that will not cast fails the whole apply with the column named and NOTHING changed — then either re-apply with that field set back to string, or fix the data. `fields` must list EVERY destination column (same names as get_dest_types returned) with its intended type; keep a column as-is by passing type string.",
            inputSchema={
                "type": "object",
                "properties": {
                    "pipeline": {
                        "type": "string",
                        "description": "Pipeline name"
                    },
                    "fields": {
                        "type": "array",
                        "description": "Every destination column with its intended type. Types: string, boolean, int, bigint, float, double, date, timestamp.",
                        "items": {
                            "type": "object",
                            "properties": {
                                "name": {"type": "string"},
                                "type": {"type": "string"}
                            },
                            "required": ["name", "type"]
                        }
                    },
                },
                "required": ["pipeline", "fields"]
            }
        ),
        Tool(
            name="get_version",
            description=(
                "Get the Datris server version and the tap budgets in force on this install: `pipelineMaxPayloadMB` (MB, 0 = unlimited), "
                "`tapScriptTimeoutSeconds` and `tapRunTimeoutSeconds`, each with a `...Source` field (`env`, `deprecated-alias`, `derived` "
                "or `default`). Cheap to call: call it before sizing a large source and compare the estimates with these values, not with "
                "the documented defaults (the budget fields are absent on a server older than this feature; then the documented defaults "
                "apply). It also returns `environmentLabel` when the operator set `DATRIS_ENV` on the server (absent otherwise)."
            ),
            inputSchema={
                "type": "object",
                "properties": {},
            }
        ),
        Tool(
            name="check_service_health",
            description="Check which backend services are up, down, or not configured. Returns the health status of PostgreSQL, MongoDB, MinIO, ActiveMQ, Kafka, and any configured vector databases (Qdrant, Weaviate, Milvus, Chroma, pgvector). Call this before attempting search or query operations to know which services are available.",
            inputSchema={
                "type": "object",
                "properties": {},
            }
        ),
        Tool(
            name="run_doctor",
            description=(
                "Run the platform's operational self-check and return a report: Vault token expiry, AI slot secrets complete, "
                "embedding model actually loaded, disk usage, the payload staging area (writable, room for one run, no orphaned "
                "run directories), component version skew, and (opt-in) whether each AI model answers. "
                "Each non-ok check carries a remediation command for the operator; nothing is changed. "
                "Do NOT call run_doctor as part of the normal workflow — it is slow. Only use it for diagnostics when something fails "
                "or the user asks about the deployment's health. Host-level checks (Docker volumes, container env drift) need "
                "`datris doctor` on the machine running Docker and are not included here."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "include_ai_probes": {
                        "type": "boolean",
                        "description": "Also send a minimal request through each configured AI slot to confirm the key and model work (spends a few tokens). Default false."
                    },
                    "mode": {
                        "type": "string",
                        "description": "`full` (default) or `quick` (only the cheap startup-safe subset)."
                    }
                },
            }
        ),
        # --- Vector Database Search Tools ---
        Tool(
            name="search_qdrant",
            description="Semantic search across a Qdrant vector database collection. Takes a natural language query, generates an embedding, and returns the most similar document chunks with similarity scores. For RAG: pass the returned text to ai_answer with the user's question.",
            inputSchema={
                "type": "object",
                "properties": {
                    "query": {"type": "string", "description": "Natural language search query"},
                    "collection": {"type": "string", "description": "Qdrant collection name (default: documents)"},
                    "top_k": {"type": "integer", "description": "Number of results to return (default: 5)"},
                },
                "required": ["query"]
            }
        ),
        Tool(
            name="search_weaviate",
            description="Semantic search across a Weaviate vector database class. Takes a natural language query, generates an embedding, and returns the most similar document chunks with similarity scores. For RAG: pass the returned text to ai_answer with the user's question.",
            inputSchema={
                "type": "object",
                "properties": {
                    "query": {"type": "string", "description": "Natural language search query"},
                    "class_name": {"type": "string", "description": "Weaviate class name (default: Documents)"},
                    "top_k": {"type": "integer", "description": "Number of results to return (default: 5)"},
                },
                "required": ["query"]
            }
        ),
        Tool(
            name="search_milvus",
            description="Semantic search across a Milvus vector database collection. Takes a natural language query, generates an embedding, and returns the most similar document chunks with similarity scores. For RAG: pass the returned text to ai_answer with the user's question.",
            inputSchema={
                "type": "object",
                "properties": {
                    "query": {"type": "string", "description": "Natural language search query"},
                    "collection": {"type": "string", "description": "Milvus collection name (default: documents)"},
                    "top_k": {"type": "integer", "description": "Number of results to return (default: 5)"},
                },
                "required": ["query"]
            }
        ),
        Tool(
            name="search_pgvector",
            description="Semantic search across a PostgreSQL pgvector table using cosine distance. Takes a natural language query, generates an embedding, and returns the most similar document chunks with similarity scores. Use list_postgres_tables with vector_only=true to discover available pgvector tables. For RAG: pass the returned text to ai_answer.",
            inputSchema={
                "type": "object",
                "properties": {
                    "query": {"type": "string", "description": "Natural language search query"},
                    "table": {"type": "string", "description": "Table name (default: documents)"},
                    "schema": {"type": "string", "description": "PostgreSQL schema (default: public)"},
                    "top_k": {"type": "integer", "description": "Number of results to return (default: 5)"},
                },
                "required": ["query"]
            }
        ),
        Tool(
            name="search_chroma",
            description="Semantic search across a Chroma vector database collection. Takes a natural language query, generates an embedding, and returns the most similar document chunks with similarity scores. For RAG: pass the returned text to ai_answer with the user's question.",
            inputSchema={
                "type": "object",
                "properties": {
                    "query": {"type": "string", "description": "Natural language search query"},
                    "collection": {"type": "string", "description": "Chroma collection name (default: documents)"},
                    "top_k": {"type": "integer", "description": "Number of results to return (default: 5)"},
                },
                "required": ["query"]
            }
        ),
        # --- Database Query Tools ---
        Tool(
            name="query_postgres",
            description="Execute a read-only SQL SELECT query against PostgreSQL. Use the metadata discovery tools (list_postgres_databases, list_postgres_schemas, list_postgres_tables, list_postgres_columns) first to explore available data before constructing queries. Only SELECT is allowed; LIMIT is auto-appended if missing. Queries are cancelled if they run too long, so avoid full-table scans. For approximate row counts — \"how many rows / records does table X have\", overviews, or summarizing several tables — do NOT run exact `SELECT COUNT(*)` (it scans the whole table and can take many seconds on a large one). Instead read the planner estimate, which is effectively instant regardless of table size: `SELECT reltuples::bigint AS estimate FROM pg_class WHERE relname = '<table>'`. Use exact `COUNT(*)` only when the user explicitly needs an exact count of a known-small or filtered result.",
            inputSchema={
                "type": "object",
                "properties": {
                    "sql": {"type": "string", "description": "SQL SELECT query to execute"},
                    "limit": {"type": "integer", "description": "Maximum rows to return (default: 100). Pass -1 for unlimited — no cap, returns every matching row."},
                },
                "required": ["sql"]
            }
        ),
        Tool(
            name="query_objectstore",
            description=(
                "Read rows from a pipeline's objectStore destination (Parquet files, ORC files, or an Iceberg table in MinIO or AWS S3). "
                "Pass the pipeline name; the server resolves the bucket, prefix, format, and credentials from "
                "the pipeline config — same code path the writer uses, so MinIO and S3 destinations both work. "
                "Returns up to `limit` rows as JSON objects keyed by column name, plus the resolved s3a:// path "
                "and format for transparency. For an Iceberg table the response also carries snapshotId (a decimal "
                "string, not a number) and snapshotTimestamp (ISO-8601) of the snapshot read; both are null for "
                "other formats. When the response has skippedFiles (a number), some files at the location "
                "could not be read as the pipeline's format and were left out, so the rows do not cover every "
                "file there; say so when reporting the result. Returns 0 rows (not an error) when the pipeline has no successful "
                "runs yet. This is the right tool when list_pipelines shows objectStore as the destination — "
                "query_postgres / query_mongodb / search_* will not work against objectStore data."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "pipeline": {"type": "string", "description": "Pipeline name (from list_pipelines)."},
                    "limit": {"type": "integer", "description": "Maximum rows to return (default: 100, hard cap: 10000)."}
                },
                "required": ["pipeline"]
            }
        ),
        Tool(
            name="query_snowflake",
            description=(
                "Run a read-only query against the Snowflake account a pipeline loads into. "
                "Pass the pipeline name; the server resolves the account, credentials, warehouse, and role from "
                "the pipeline's config — same connection the loader uses, credentials never leave the server. "
                "Only works for pipelines whose destination is Snowflake (database with useSnowflake=true). "
                "Allowed statements: SELECT (WITH/CTE), SHOW, and DESCRIBE — LIMIT is auto-appended to SELECTs. "
                "One statement per query: semicolons and the ->> operator are refused (string literals included); "
                "to filter SHOW output, query information_schema instead. "
                "Omit `sql` to preview the pipeline's destination table (the 'did my load land?' check). "
                "Metadata discovery uses the same tool — there are no separate list_snowflake_* tools: "
                "`SHOW DATABASES`, `SHOW SCHEMAS IN DATABASE <db>`, `SHOW TABLES IN SCHEMA <db>.<schema>`, "
                "`DESCRIBE TABLE <db>.<schema>.<table>`, or query <db>.information_schema.columns. "
                "Queries run on the customer's configured warehouse (which costs them compute) — keep them "
                "targeted and let the default LIMIT stand unless the user asks for more. "
                "SYSTEM$ functions (except SYSTEM$TYPEOF and the clustering functions), NEXTVAL, GETNEXTVAL and "
                "IDENTIFIER(...) calls are refused. "
                "Calls to a model or a search or agent service are refused too: AI_* functions, the SNOWFLAKE.CORTEX "
                "schema, CORTEX_SEARCH_BATCH, EXECUTE_AI_EVALUATION and name!METHOD(...). "
                "The check is on the text, so such a name followed by ( is refused wherever it stands, literals, "
                "quoted names and // comments included; rename an ai_ CTE or alias, or split the literal with ||. "
                "Every query has a time limit: 30 seconds, or 300 seconds with limit -1; a cancelled query returns an error."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "pipeline": {"type": "string", "description": "Pipeline name (from list_pipelines). Must have a Snowflake destination."},
                    "sql": {"type": "string", "description": "Read-only statement: SELECT/WITH, SHOW, or DESCRIBE. Omit to preview the pipeline's destination table."},
                    "limit": {"type": "integer", "description": "Maximum rows to return (default: 100). Pass -1 for unlimited (300-second time limit)."}
                },
                "required": ["pipeline"]
            }
        ),
        Tool(
            name="query_sqlserver",
            description=(
                "Run a read-only query against the SQL Server or Azure SQL database a pipeline loads into. "
                "Pass the pipeline name; the server resolves the host, database, and credentials (any authMethod) from "
                "the pipeline's config — same connection the loader uses, credentials never leave the server. "
                "Only works for pipelines whose destination is SQL Server (database with useSqlServer=true). "
                "Allowed statements: SELECT and WITH (CTE) only, written in T-SQL. Rows are capped automatically: "
                "a statement with a top-level ORDER BY gets OFFSET 0 ROWS FETCH NEXT <limit> ROWS ONLY, any other is "
                "wrapped in SELECT TOP (<limit>) — do not add LIMIT (not T-SQL). "
                "Omit `sql` to preview the pipeline's destination table (the 'did my load land?' check). "
                "Metadata discovery uses the same tool through INFORMATION_SCHEMA views — there are no separate "
                "list_sqlserver_* tools: `SELECT TABLE_SCHEMA, TABLE_NAME FROM INFORMATION_SCHEMA.TABLES`, "
                "`SELECT COLUMN_NAME, DATA_TYPE FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = 'dbo' AND TABLE_NAME = '<table>'`. "
                "Queries run on the customer's server — keep them targeted and let the default limit stand unless "
                "the user asks for more. A second statement is refused where it can be recognised: a second SELECT outside "
                "UNION/EXCEPT/INTERSECT, unbalanced parentheses, a number joined to a word, control-flow or transaction words "
                "(SET, BEGIN, WHILE, IF, PRINT and others) and NEXT VALUE FOR; the query is always rolled back. "
                "Brace escapes such as {d '...'} and {fn ...} are refused; write the date as a string and use the T-SQL function. "
                "The text {limit ...} is not allowed anywhere, even inside a string or a quoted name; use the limit parameter. "
                "Every query has a time limit: 30 seconds, or 300 seconds with limit -1; a cancelled query returns an error."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "pipeline": {"type": "string", "description": "Pipeline name (from list_pipelines). Must have a SQL Server destination."},
                    "sql": {"type": "string", "description": "Read-only T-SQL statement: SELECT or WITH. Omit to preview the pipeline's destination table."},
                    "limit": {"type": "integer", "description": "Maximum rows to return (default: 100). Pass -1 for unlimited (300-second time limit)."}
                },
                "required": ["pipeline"]
            }
        ),
        Tool(
            name="query_databricks",
            description=(
                "Run a read-only query against the Databricks workspace a pipeline loads into. "
                "Pass the pipeline name; the server resolves the workspace, credentials, SQL warehouse, and catalog from "
                "the pipeline's config — same connection the loader uses, credentials never leave the server. "
                "Only works for pipelines whose destination is Databricks (database with useDatabricks=true). "
                "Allowed statements: SELECT (WITH/CTE), SHOW, and DESCRIBE — LIMIT is auto-appended to SELECTs. "
                "Omit `sql` to preview the pipeline's destination table (the 'did my load land?' check). "
                "Metadata discovery uses the same tool — there are no separate list_databricks_* tools: "
                "`SHOW CATALOGS`, `SHOW SCHEMAS IN <catalog>`, `SHOW TABLES IN <catalog>.<schema>`, "
                "`DESCRIBE TABLE <catalog>.<schema>.<table>`, or query <catalog>.information_schema.columns. "
                "Queries run on the customer's SQL warehouse (which costs them compute) — keep them "
                "targeted and let the default LIMIT stand unless the user asks for more. If the warehouse is "
                "stopped, the first query auto-starts it and may take longer. "
                "Calls to http_request, remote_query, any ai_* function, vector_search, secret/try_secret, read_files, "
                "the streaming readers, read_statestore, read_state_metadata, cloud_files_state, list_secrets, table_changes_by_path, "
                "java_method/reflect/try_reflect and IDENTIFIER(...) are refused. "
                "A read from a file path in place of a table (a format word or any qualifier before a backticked "
                "location, such as json.`<path>`) is refused; name the table instead. "
                "Every query has a time limit: 30 seconds, or 300 seconds with limit -1; a cancelled query returns an error."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "pipeline": {"type": "string", "description": "Pipeline name (from list_pipelines). Must have a Databricks destination."},
                    "sql": {"type": "string", "description": "Read-only statement: SELECT/WITH, SHOW, or DESCRIBE. Omit to preview the pipeline's destination table."},
                    "limit": {"type": "integer", "description": "Maximum rows to return (default: 100). Pass -1 for unlimited (300-second time limit)."}
                },
                "required": ["pipeline"]
            }
        ),
        Tool(
            name="query_mongodb",
            description="Query a MongoDB collection with optional filter and projection. Use list_mongodb_databases and list_mongodb_collections first to discover available data. Returns matching documents as JSON. Every query has a time limit: 30 seconds, or 300 seconds with limit -1; a query past it is stopped and returns an error and no documents. A result larger than the server's size ceiling (32 MB of JSON text by default) is refused with an error, never cut short, whatever the limit. To read a large collection, split the read into disjoint ranges with a filter (for example ranges of _id or of a timestamp) and query each range separately. The query has no sort, so a positive limit is a guard on each call, not a way to page.",
            inputSchema={
                "type": "object",
                "properties": {
                    "collection": {"type": "string", "description": "MongoDB collection name"},
                    "filter": {"type": "object", "description": "MongoDB query filter (default: {})"},
                    "projection": {"type": "object", "description": "Fields to include/exclude (default: all fields)"},
                    "limit": {"type": "integer", "description": "Maximum documents to return (default: 20). Pass -1 for every matching document (no document-count cap); the query then runs under a 300-second time limit instead of 30 seconds, and the result-size ceiling still applies: a result past it is refused, so split the read into disjoint ranges with a filter."},
                },
                "required": ["collection"]
            }
        ),
        Tool(
            name="query_natural",
            description="Ask a question in natural language about data in a PostgreSQL table. The AI generates a SQL query from the question and table schema, executes it, and returns the results. Use this instead of writing SQL manually.",
            inputSchema={
                "type": "object",
                "properties": {
                    "question": {"type": "string", "description": "Natural language question about the data"},
                    "table": {"type": "string", "description": "PostgreSQL table name to query"},
                    "schema": {"type": "string", "description": "PostgreSQL schema (default: public)"},
                    "database": {"type": "string", "description": "Database name (default: datris)"},
                    "limit": {"type": "integer", "description": "Maximum rows to return (default: 100). Pass -1 for unlimited — no cap, returns every matching row."},
                },
                "required": ["question", "table"]
            }
        ),
        # --- Metadata Discovery Tools ---
        Tool(
            name="list_postgres_databases",
            description="List all PostgreSQL databases available in the Datris platform. Use this as the first step when exploring what data has been ingested into PostgreSQL destinations.",
            inputSchema={
                "type": "object",
                "properties": {},
            }
        ),
        Tool(
            name="list_postgres_schemas",
            description="List all schemas in a PostgreSQL database. Schemas organize tables within a database (e.g., 'public', 'analytics'). Use after list_postgres_databases to drill into a specific database.",
            inputSchema={
                "type": "object",
                "properties": {
                    "database": {"type": "string", "description": "Database name (default: datris)"},
                },
            }
        ),
        Tool(
            name="list_postgres_tables",
            description="List all tables in a PostgreSQL schema. Set vector_only=true to show only pgvector embedding tables, or false (default) to show regular data tables. Use after list_postgres_schemas.",
            inputSchema={
                "type": "object",
                "properties": {
                    "database": {"type": "string", "description": "Database name (default: datris)"},
                    "schema": {"type": "string", "description": "Schema name (default: public)"},
                    "vector_only": {"type": "boolean", "description": "If true, only return tables with an embedding column (pgvector tables). Default: false"},
                },
            }
        ),
        Tool(
            name="list_postgres_columns",
            description="List all columns and their data types for a specific PostgreSQL table. Use this to understand table structure before writing a query_postgres SQL query.",
            inputSchema={
                "type": "object",
                "properties": {
                    "database": {"type": "string", "description": "Database name (default: datris)"},
                    "schema": {"type": "string", "description": "Schema name (default: public)"},
                    "table": {"type": "string", "description": "Table name"},
                },
                "required": ["table"]
            }
        ),
        Tool(
            name="list_mongodb_databases",
            description="List all MongoDB databases available in the Datris platform. Use this as the first step when exploring what data has been ingested into MongoDB destinations.",
            inputSchema={
                "type": "object",
                "properties": {},
            }
        ),
        Tool(
            name="list_mongodb_collections",
            description="List MongoDB collections. If database is specified, lists collections in that database. If omitted, lists all collections across all databases in 'db.collection' format.",
            inputSchema={
                "type": "object",
                "properties": {
                    "database": {"type": "string", "description": "Database name (optional; omit to list from all databases)"},
                },
            }
        ),
        # --- Vector Store Metadata ---
        Tool(
            name="list_qdrant_collections",
            description="List all collections in the Qdrant vector database. Use this to discover available collections before running search_qdrant.",
            inputSchema={
                "type": "object",
                "properties": {},
            }
        ),
        Tool(
            name="list_weaviate_classes",
            description="List all classes in the Weaviate vector database. Use this to discover available classes before running search_weaviate.",
            inputSchema={
                "type": "object",
                "properties": {},
            }
        ),
        Tool(
            name="list_milvus_collections",
            description="List all collections in the Milvus vector database. Use this to discover available collections before running search_milvus.",
            inputSchema={
                "type": "object",
                "properties": {},
            }
        ),
        Tool(
            name="list_chroma_collections",
            description="List all collections in the Chroma vector database. Use this to discover available collections before running search_chroma.",
            inputSchema={
                "type": "object",
                "properties": {},
            }
        ),
        Tool(
            name="list_pgvector_collections",
            description="List all pgvector tables (tables with an embedding column) in PostgreSQL. Use this to discover available collections before running search_pgvector.",
            inputSchema={
                "type": "object",
                "properties": {},
            }
        ),
        # --- AI Tools ---
        Tool(
            name="ai_answer",
            description="Ask the Datris AI to answer a question based on provided context. Ideal for RAG workflows: first retrieve relevant chunks using a search tool (search_qdrant, search_pgvector, etc.), then pass the retrieved text as context along with the user's question to get a synthesized answer.",
            inputSchema={
                "type": "object",
                "properties": {
                    "query": {"type": "string", "description": "The question to answer"},
                    "context": {"type": "string", "description": "Context text to base the answer on (e.g., retrieved document chunks)"},
                    "sources": {
                        "type": "array",
                        "items": {"type": "object"},
                        "description": "Optional provenance handles for the context (e.g. find_data results or _datris_* fields from search hits). Echoed back unchanged on the response so the answer and its provenance travel together.",
                    },
                },
                "required": ["query", "context"]
            }
        ),
        # --- Configuration Tools ---
        Tool(
            name="upload_config",
            description="Upload a validation schema file (JSON Schema or XSD) that a pipeline names in dataQuality.validationSchema. Send the file content as base64. Needs pipeline:update or config:write. Replacing a schema file that is already named by a pipeline you may not update is refused (409, the pipeline is not named): choose another file name. The response's filename is the name to put on the pipeline.",
            inputSchema={
                "type": "object",
                "properties": {
                    "content": {"type": "string", "description": "Base64-encoded file content"},
                    "filename": {"type": "string", "description": "Filename (letters, digits, . _ -; e.g. schema.json or schema.xsd). A path is reduced to its last segment."},
                    "type": {"type": "string", "enum": ["validation-schema"], "description": "Config file type: 'validation-schema' for a JSON Schema or XSD file"},
                },
                "required": ["content", "filename", "type"]
            }
        ),
        # --- Secrets ---
        Tool(
            name="update_secret",
            description="Update an AI provider secret in the Datris platform. Use this to configure your AI API keys so Datris can use AI features (data profiling, schema generation, AI transformations, RAG). Only AI-related secrets can be updated: anthropic, openai, azure, grok, ollama, embedding.",
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "enum": ["anthropic", "openai", "azure", "grok", "ollama", "embedding"],
                        "description": "Secret name: anthropic, openai, azure, grok, ollama, or embedding"
                    },
                    "fields": {
                        "type": "object",
                        "description": "Key-value fields to set. Typical fields: endpoint (API URL), model (model name), apiKey (API key)"
                    },
                },
                "required": ["name", "fields"]
            }
        ),
        Tool(
            name="list_tap_secrets",
            description=(
                "List the names of tap secrets that already exist (secrets tagged _type=tap "
                "— both agent-created and human-owned ones surfaced via the UI's Tap Secrets "
                "section). ALWAYS call this before create_tap_secret: if a suitable secret "
                "already exists, prefer reusing it by passing its name as secret_name to "
                "create_tap. Only ask the user to provide credentials when no existing "
                "secret covers the need."
            ),
            inputSchema={
                "type": "object",
                "properties": {},
                "required": []
            }
        ),
        Tool(
            name="get_tap_secret_fields",
            description=(
                "Return the FIELD NAMES (keys only — never values) of an existing tap "
                "secret. Use this after list_tap_secrets to verify a candidate secret has "
                "the keys your tap script will need (e.g. API_KEY, USER_AGENT). Secret "
                "values are intentionally NOT returned and are never visible to the agent."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "Tap secret name (from list_tap_secrets)."
                    }
                },
                "required": ["name"]
            }
        ),
        Tool(
            name="list_platform_secrets",
            description=(
                "List the names of PLATFORM secrets (all secrets NOT tagged _type=tap — the "
                "Platform tab in the UI's Secrets section). These are human-owned credentials "
                "for destinations and infrastructure (e.g. S3 destination credentials, "
                "Postgres connection, MongoDB connection, embedding/vector-store endpoints). "
                "The agent can READ these (to look up their names and field shape via "
                "get_platform_secret_fields and reference them in pipeline configs) but "
                "cannot create, update, or delete them — those operations are the user's "
                "responsibility via the Secrets tab. Use this whenever a pipeline's "
                "destination needs a credentialsSecret reference (e.g. objectStore with "
                "provider=s3) and you need to discover which secrets the user already has."
            ),
            inputSchema={
                "type": "object",
                "properties": {},
                "required": []
            }
        ),
        Tool(
            name="get_platform_secret_fields",
            description=(
                "Return the FIELD NAMES (keys only — never values) of an existing platform "
                "secret. Use this after list_platform_secrets to verify a candidate secret "
                "has the keys a destination config requires (e.g. an S3 credentialsSecret "
                "must contain accessKey, secretKey, region). Secret values are intentionally "
                "NOT returned. If the named secret is tap-tagged, this tool refuses — use "
                "get_tap_secret_fields for those."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "Platform secret name (from list_platform_secrets)."
                    }
                },
                "required": ["name"]
            }
        ),
        Tool(
            name="create_tap_secret",
            description=(
                "Create or update a secret for a tap to use. The secret's fields are "
                "injected as environment variables into the tap's Python script at runtime. "
                "Use this before create_tap when the tap needs credentials (API key, DB "
                "password, etc.). FIRST call list_tap_secrets to check whether a suitable "
                "secret already exists — if so, reuse it instead of creating a duplicate. "
                "By default, fails if a secret with this name already exists — "
                "pass overwrite=true to replace it (ask the user first). Agents can only "
                "overwrite secrets that were also created by an agent (tagged _type=tap); "
                "secrets owned by a human user must be updated via the UI."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "Secret name. Must not use reserved AI-slot names (anthropic, openai, azure, grok, ollama, embedding, ai-primary, codegen). Convention: lowercase, hyphenated, e.g. 'stripe-api-key'."
                    },
                    "fields": {
                        "type": "object",
                        "description": "Key-value fields. Each key becomes an env var name in the tap script; e.g., {\"apiKey\": \"sk_...\"} is read as os.environ['apiKey']."
                    },
                    "overwrite": {
                        "type": "boolean",
                        "description": "If true, replace an existing secret with the same name. Default false (fails on collision). Only tap-typed secrets can be overwritten by an agent.",
                        "default": False
                    },
                },
                "required": ["name", "fields"]
            }
        ),
        Tool(
            name="delete_tap_secret",
            description=(
                "Delete a tap secret. Only secrets created by an agent (tagged _type=tap) "
                "can be deleted via this tool; secrets owned by a human user must be "
                "removed from the Secrets tab. Use this to clean up after a tap is no "
                "longer needed."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "Name of the tap secret to delete."
                    },
                },
                "required": ["name"]
            }
        ),

        # --- Taps ---
        Tool(
            name="create_tap",
            description=(
                "Create a tap — a fetcher that pulls data from an external source and pushes it into a pipeline. Two kinds: a Python script the platform executes (default — provide a plain-English `instruction` to have AI generate the script, or supply your own `script` directly), or `kind: \"http\"` — a user-hosted HTTP endpoint (any language) that Datris POSTs the run context to on each run and which responds with the tap envelope; pass `endpoint_url` and see the tap-http-contract doc. HTTP taps run no code on the platform; AI script generation and the DATRIS_PLATFORM_* platform-data callback do NOT apply to them, so keep any tap whose fetch logic reads platform data as a Python tap. "
                "For a large columnar or tabular source, `yield` each batch (a pyarrow `RecordBatch`, a pandas `DataFrame`, or a list of dicts) instead of each row — the platform serialises a batch natively, several times faster — and read only the columns the pipeline needs (`columns=[...]`). Yielding one row at a time remains correct for small or API-paged sources. "
                "If the user wants the tap to feed a pipeline, pass `target_pipeline` now. Without it, `run_tap` will fetch but not persist (response will show `persisted: false, persistedReason: \"no_target_pipeline\"`) — you'd then need to call update_tap to wire a pipeline. For a fetch-only tap (the user wants the rows back, not landed), target a Live Read (`scratch`) pipeline — see the KEEP-OR-READ-LIVE RULE in the server instructions. "
                "If the user mentioned ANY recurrence (nightly, daily, hourly, every morning, market open, etc.), pass `cron_expression` NOW — the platform's scheduler will run the tap on that cadence automatically. This is the canonical way to make a tap recurring; do NOT respond with shell commands or external schedulers for the user to run themselves. See the SCHEDULING RULE in the server instructions. "
                "AFTER creating, call `test_tap` to validate the script BEFORE any `run_tap` or before relying on a scheduled cron run — see the VALIDATION RULE. Setting a cron on a never-tested script is a guaranteed-bad nightly run waiting to happen. "
                "The platform enforces this: passing `cron_expression` for a script (or endpoint) that has not passed `test_tap` returns HTTP 409 with the remedy — create the tap without `cron_expression`, call `test_tap` until it succeeds, then `update_tap` with the cron. Replacing the script of a scheduled tap is refused the same way until re-tested — to replace the script of a SCHEDULED tap, clear the cron via `update_tap` (empty `cron_expression`) first, then call `create_tap` with the new script, `test_tap`, then `update_tap` with the cron. "
                "Scripts can read data already stored in Datris WITHOUT credentials: every run auto-injects DATRIS_PLATFORM_HOST, DATRIS_PLATFORM_PORT, DATRIS_POSTGRES_DATABASE, and DATRIS_MONGODB_DATABASE, and the script queries via POST http://{host}:{port}/api/v1/query/postgres with {\"sql\": ..., \"database\": <pg_db>, \"limit\": -1} (or /query/mongodb with filter/database/collection/limit; check the HTTP status before reading results: a refused or failed read answers an error status with {\"error\": ...}) — the platform executes it with its own credentials and returns {results, count}. NEVER request the platform's own DB credentials in a tap secret and NEVER hardcode a snapshot of platform data into the script — read it live. The tap secret carries only the external source's credentials. "
                "Large sources: `fetch()` may `yield` records (a generator / iterator) instead of returning a list — the platform streams yielded records to disk one at a time, so the run is not limited by memory; a script that builds millions of rows into a list is killed for memory (exit code -9). Read the source in chunks / pages and yield each row; never cap the rows or split the source for size unless the estimate below exceeds a budget and the user has chosen chunking. "
                "Stream the source, never download it: the runner's only writable area is a 512 MB in-memory scratch space shared with installed packages, so a script that saves a large file locally fails with `No space left on device` — read remote files directly (HTTP range reads via pyarrow + fsspec, `pd.read_csv(url, chunksize=...)`, `requests` `stream=True`) and yield as you go. "
                "Size a large source BEFORE creating anything: staged bytes per record ≈ 26 bytes × column count (JSON keys repeat on every row) against `PIPELINE_MAX_PAYLOAD_MB` (the value in force is `pipelineMaxPayloadMB` from `get_version`; default 4096 MB, 0 = unlimited), and script time ≈ rows ÷ 15,000 per second emitting one record at a time or rows ÷ 90,000 per second emitting batches against `TAP_RUN_TIMEOUT_SECONDS` (`tapRunTimeoutSeconds` from `get_version`; default 3600 s) — call `get_version` for both values in force before you size, name the rate you used, show the user a rows, bytes/record, GB staged, minutes table, and if either estimate is over its budget let the user choose first: raise the variable, narrow the window, or chunk the range via `run_tap` `params`. Reading only the columns the destination needs cuts both numbers linearly."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "Unique tap name."
                    },
                    "instruction": {
                        "type": "string",
                        "description": "Plain-English instruction for AI script generation. Describe the source and the data to fetch, in one or two sentences. If provided, AI generates the Python script."
                    },
                    "script": {
                        "type": "string",
                        "description": "Raw Python source code with a fetch() function. Use this to provide your own script instead of AI generation."
                    },
                    "target_pipeline": {
                        "type": "string",
                        "description": "Name of the pipeline to push fetched data into"
                    },
                    "cron_expression": {
                        "type": "string",
                        "description": "Quartz CRON expression for recurring runs: 6 fields — seconds minutes hours day-of-month month day-of-week, plus an optional year (e.g., '0 0 * * * ?' for hourly, '0 30 5 ? * MON-FRI' for weekdays 5:30am). A 5-field Unix cron such as '*/1 * * * *' is NOT a Datris schedule: the save is refused with HTTP 400 whose `error` quotes the 6-field equivalent to resend. SET THIS whenever the user describes a recurrence — nightly, daily, hourly, market open, etc. The platform's scheduler fires the tap on this cadence automatically; do not propose external schedulers or shell cron for the user to run themselves."
                    },
                    "secret_name": {
                        "type": "string",
                        "description": "Vault secret name containing API keys/credentials the script needs for the EXTERNAL source. Never for the platform's own databases — scripts reach platform data credential-free via the auto-injected DATRIS_PLATFORM_* env vars and the /api/v1/query/* callback. Must be a tap secret (see list_tap_secrets / create_tap_secret); a platform secret is refused by the server. A key limited to a catalog or to what it created may name only a tap secret its tap access covers (for a key limited to what it created, one it created): another identity's secret is refused with 403 naming `tap:read` on create, generate, test and run, and nothing is written."
                    },
                    "tap_type": {
                        "type": "string",
                        "enum": ["structured", "document"],
                        "description": "Tap type. 'structured' (default) returns rows of records. 'document' returns a list of {uri, filename, content (base64)} dicts; the platform stages each document and uses a ledger to skip files it has already processed. A document tap's target_pipeline MUST have an unstructuredAttributes source and a vector-store destination (qdrant, pgvector, weaviate, milvus, or chroma) — the server rejects save attempts that violate this."
                    },
                    "packages": {
                        "type": "array",
                        "items": {"type": "string"},
                        "description": "Extra pip packages the script imports that aren't pre-installed. Required when `script` imports non-stdlib modules beyond the pre-installed set (requests, beautifulsoup4, pandas, lxml, feedparser, boto3, google-cloud-storage, azure-storage-blob, openpyxl, pyyaml, python-dateutil, pytz). Pass the PyPI package names as a list of strings. When `instruction` is used instead of `script`, the AI populates this automatically — if you pass it anyway, your value wins."
                    },
                    "kind": {
                        "type": "string",
                        "enum": ["python", "http"],
                        "description": "Tap implementation kind. 'python' (default): a script the platform executes. 'http': a user-hosted endpoint speaking the tap HTTP contract — requires `endpoint_url`; `instruction`, `script`, and `packages` do not apply and are rejected."
                    },
                    "endpoint_url": {
                        "type": "string",
                        "description": "For kind 'http' only: absolute http(s) URL Datris POSTs {tap, params, state, testLimit} to on each run. The endpoint responds with the tap envelope {type, data, state?, logs?}. If the tap's secret has an `endpoint_token` field, it is sent as an Authorization: Bearer header — no other secret fields are ever forwarded."
                    },
                    "source": {
                        "type": "string",
                        "description": "Where the data really comes from, as a short provider name or host, for lineage and provenance. Optional: when omitted it is derived from the endpoint host or the host the script references most. Never put credentials here."
                    },
                    "depends_on": {
                        "type": "array",
                        "items": {"type": "string"},
                        "description": "Optional: names of other taps in the same catalog whose destination tables this tap reads. Omit to let the platform infer them from the script's queries; pass an empty list to declare that it has none. Used only to order and explain the catalog's enable order (catalog_enable_order); never enforced."
                    },
                },
                "required": ["name"]
            }
        ),
        Tool(
            name="list_taps",
            description="List all taps with their status, target pipeline, schedule, and last run info. CALL THIS FIRST (alongside list_pipelines) on any data-related user request — the user's existing taps often reveal what's already being pulled and where, which short-circuits the entire 'should I suggest an external API?' conversation.",
            inputSchema={
                "type": "object",
                "properties": {},
            }
        ),
        Tool(
            name="run_tap",
            description=(
                "Manually trigger a tap. Executes the script; when a target pipeline is configured, hands records to the pipeline async. "
                "The response carries `recordCount`, `publisherToken`, `pipelineTokens`, `persisted`, `persistedReason`, and the script's `logs` — but NOT the records themselves. "
                "If you need to preview what the script produces, call `test_tap` instead. "
                "A tap whose stored script sits outside the tap script area is refused (400 naming `tap-scripts/`): store its script again with `create_tap` (same name) and retry. A key limited to a catalog or to what it created is refused (403 naming `tap:read`) a run of a tap whose secret its tap access does not cover. "
                "BEFORE the first run of a newly-created or newly-updated tap, you MUST have called `test_tap` and seen it succeed. See the VALIDATION RULE in the server instructions. Skipping the test on a fresh script pushes potentially-broken data into the destination — and `run_tap` doesn't return records, so you won't see the breakage from the response. "
                "\n\n"
                "PER-RUN PARAMS — pass a `params` object to drive this run with caller-supplied values (date range, id list, page cursor, etc.). "
                "Each key/value becomes an env var the script reads via `os.environ.get('DATRIS_TAP_PARAM_<key>')`. "
                "Keys must match `[A-Za-z_][A-Za-z0-9_]*` so they map cleanly onto env var names. Values are stringified; nested objects/arrays are JSON-encoded (script can `json.loads()` them back). "
                "Use this for anything that varies per-call — date windows, id lists, page cursors, batch sizes. "
                "Do NOT rewrite the tap secret to pass per-run params: secrets are for credentials (API keys, DB passwords); rewriting them on every call clobbers concurrent runs, pollutes audit history, and wastes Vault writes. "
                "If the tap script doesn't yet read a particular param, update the script by calling `create_tap` again with the same `name` and a revised `script` (create_tap upserts and replaces the existing script). That's the right shape for parameterized runs.\n"
                "\n"
                "REQUIRED next steps based on the response:\n"
                "  • `persisted: true` → load is still running. Call `get_pipeline_status(publisher_token=response.publisherToken)` and poll until `rollup.allDone` is true. Then read `rollup.status` (`success`/`warning`/`error`) and `rollup.jobs[].lastError`. An answer with no jobs (`rollup.jobs` empty) means the token has no runs available to you, so stop polling and report that. Do not report completion or query the destination before that. For a Live Read (`scratch`) pipeline (nothing landed), read the rows off the rollup's `resultPreview` and `resultTruncated`; call `get_pipeline_result` only when `resultTruncated` is true.\n"
                "  • `persisted: false` → the destination was NOT written. Read `persistedReason`:\n"
                "      - `no_target_pipeline`: tap has no pipeline wired. Tell the user; offer to call update_tap.\n"
                "      - `test_mode`: ran in test mode (or mcp-server/datris version mismatch). Flag it; do not report data as stored.\n"
                "      - `run_error`: show the `error` string. If the error says the payload exceeded the disk budget (it names PIPELINE_MAX_PAYLOAD_MB), tell the user the operator can raise that variable; as a one-off alternative, reduce the source range via `params` and call run_tap again — multiple runs all land in the same destination pipeline. If the error says the run timed out (it names TAP_RUN_TIMEOUT_SECONDS), tell the user the operator can raise that variable; as a one-off alternative, chunk the source range via `params`. A run that timed out returns the script's logs, its [wrapper] streamed N records progress lines and a partial record count. Read them first: a script that reached the source and was still streaming records when the timeout hit is healthy and too long, not wrong — do not rewrite it; tell the user how far it got and offer a smaller window via params or the operator's timeout setting. For a recurring tap, the durable fix is making the script incremental via DATRIS_TAP_STATE (see the tap-workflow-reference resource).\n"
                "VOLUME RULE: one run handles multi-GB payloads — records stream to disk, never through memory. Do NOT split a source into several runs, cap a run at N rows, or build resume-from-destination logic because you think the output is too big. Fetch the whole requested range in one run, unless the estimate below exceeds a budget and the user has chosen chunking — that is the one size-driven exception. Chunk otherwise only when the source API pages natively or when the user explicitly asks for a bounded window.\n"
                "SIZING RULE: before a first run on a large source, call `get_version` for the budgets in force, then estimate staged disk as ≈ 26 bytes × column count per record × rows against `PIPELINE_MAX_PAYLOAD_MB` (the value in force is `pipelineMaxPayloadMB` from `get_version`; default 4096 MB, 0 = unlimited), and script time as rows ÷ 15,000 per second when `fetch()` emits one record at a time or rows ÷ 90,000 per second when it emits batches against `TAP_RUN_TIMEOUT_SECONDS` (`tapRunTimeoutSeconds` from `get_version`; default 3600 s). Name the rate used, recommend batches above about a million rows, show the user the rows, bytes/record, GB staged, minutes table, and ask before running when either estimate is over budget.\n"
                "      - `no_records`: source returned nothing.\n"
                "      - `debounced`: this tap was triggered server-side within the last 5 seconds. Do NOT retry — your previous call is still running. Use `get_tap_logs` to find the live run's `publisherToken`, then poll `get_pipeline_status`. An answer with no jobs (`rollup.jobs` empty) means the token has no runs available to you, so stop polling and report that.\n"
                "      - `already_running` (response `status: skipped`): another run_tap for this tap is already in flight in this agent session. Same handling as `debounced`: wait, then look up the live run in `get_tap_logs`.\n"
                "The response's `publisherToken` covers every ingestion job this run submitted (structured taps = 1, document taps = N). One `get_pipeline_status` call with the publisherToken sees them all."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "Name of the tap to run"
                    },
                    "params": {
                        "type": "object",
                        "description": (
                            "Optional per-run parameters injected into the script as DATRIS_TAP_PARAM_<key> env vars. "
                            "Use for values that vary per call (date ranges, id lists, page cursors, batch sizes) — "
                            "NOT for credentials (those belong in the tap secret). "
                            "Keys must match [A-Za-z_][A-Za-z0-9_]*. Values are stringified; nested objects/arrays are JSON-encoded. "
                            "Scheduled cron runs supply no params, so scripts must apply sensible defaults when the env var is absent. "
                            "Example: {\"start_date\": \"2026-05-01\", \"end_date\": \"2026-05-31\", \"ids\": [\"A001\", \"B002\"]}"
                        ),
                        "additionalProperties": True
                    }
                },
                "required": ["name"]
            }
        ),
        Tool(
            name="get_pipeline_status",
            description=(
                "Read pipeline ingestion status. Use this after `run_tap` to watch a tap-submitted load progress. "
                "Pass `publisher_token` to see every job the tap run submitted (the recommended option — works for both structured and document taps). "
                "Pass `pipeline_token` for a single ingestion job. Exactly one of the two must be supplied. "
                "Response shape: `{rollup: {allDone, status, jobs: [...]}, events: [...]}`. "
                "Poll every few seconds until `rollup.allDone` is true, then read `rollup.status` (`success` | `warning` | `error`) for the outcome. "
                "An answer with no jobs (`rollup.jobs` empty) means the token has no runs available to you, so stop polling and report that. "
                "Per-job detail is in `rollup.jobs[]` — each entry has `pipelineToken`, `pipeline`, `filename`, `status`, `startedAt`, `lastEventAt`, `elapsed`, and `lastError` (populated on failure with `processName` and `description`). "
                "`events[]` is the raw begin/info/end audit trail if you need it; the rollup is the source of truth for completion. "
                "A failed run's `description` gives the error and its causes in plain words; the full stack trace is not included here (it is in the server log under the run's token and in the Ops activity view)."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "publisher_token": {
                        "type": "string",
                        "description": "UUID returned from run_tap response. Returns status rows for ALL jobs this tap run submitted."
                    },
                    "pipeline_token": {
                        "type": "string",
                        "description": "UUID for a single ingestion job. Returns status rows for that one job."
                    },
                },
                "required": []
            }
        ),
        Tool(
            name="get_pipeline_result",
            description=(
                "Read the rows a Live Read (`scratch`) pipeline produced. Only Live Read pipelines (destination scratch) have a result — anything else is a 404 "
                "(an error body of `Not Found` / `status: 404` — rather than the endpoint's own `Only Live Read (scratch) pipelines have a result` message, or `Only scratch pipelines have a result` on older servers — for a pipeline you know is Live Read means the server predates Live Read results: report the version mismatch and stop, do not retry). "
                "The first rows are already on the `get_pipeline_status` rollup as `resultPreview`, so call this ONLY when the rollup's `resultTruncated` is true and you need the rest. "
                "Paging with `offset`/`limit` never re-runs the source — it reads the stored result. `limit` is clamped server-side, so the next offset is always `offset + returnedCount`, never `offset + limit`. "
                "Results expire after the retention window, so read them promptly; a 410 means the result is gone and the pipeline must be run again. "
                "Pass `publisher_token` (from run_tap) or `pipeline_token` (a single ingestion job); exactly one of the two must be supplied. "
                "Response shape: `{records: [...], rowCount, returnedCount, offset, truncated, resultUri, resultExpiresAt}` — `rowCount` is the whole result, `returnedCount` this page."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "publisher_token": {
                        "type": "string",
                        "description": "UUID returned from run_tap. Reads the result of the Live Read (`scratch`) pipeline job that run submitted."
                    },
                    "pipeline_token": {
                        "type": "string",
                        "description": "UUID of a single ingestion job (from upload_data or rollup.jobs[].pipelineToken)."
                    },
                    "offset": {
                        "type": "integer",
                        "description": "Row offset to start from (default 0). Use the previous page's offset + returnedCount (not + limit — limit is clamped server-side)."
                    },
                    "limit": {
                        "type": "integer",
                        "description": "Requested rows for this page. The server clamps it to its inline cap; read returnedCount for what actually came back."
                    },
                },
                "required": []
            }
        ),
        Tool(
            name="delete_tap",
            description="Delete a tap and its stored script.",
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "Name of the tap to delete"
                    },
                },
                "required": ["name"]
            }
        ),
        Tool(
            name="get_tap",
            description=(
                "Get a tap's static definition: configuration, schedule, target pipeline, and the generated Python script content. "
                "This is config-only — it returns the SAME data on every call and tells you NOTHING about run state. "
                "Do NOT call this to check whether a run is finished or to poll for completion — repeatedly calling get_tap after run_tap is a bug, the response will never change to reflect ingestion progress. "
                "For run status: call `get_pipeline_status(publisher_token=...)` (token comes from the run_tap response or from a get_tap_logs entry). "
                "For run history: call `get_tap_logs`."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "Name of the tap to retrieve"
                    },
                },
                "required": ["name"]
            }
        ),
        Tool(
            name="get_tap_logs",
            description=(
                "Get the run history for a tap. Returns the last 50 run log entries sorted by most recent first, including status, record count, duration, errors, logs, and `publisherToken` for each run that submitted records to a pipeline. "
                "Works for both manual runs (triggered by `run_tap`) and scheduled runs (triggered by the platform's cron scheduler) — they share the same log. "
                "Use this to verify whether a scheduled run fired, whether any recent run's script succeeded, and to recover the `publisherToken` for any run if you didn't keep the original `run_tap` response in context. "
                "To verify the actual destination ingestion outcome — not just that the script ran — pick the relevant entry and call `get_pipeline_status(publisher_token=entry.publisherToken)`. The tap log only records what the script did; the publisher token is how you trace a run through to whether the data actually landed in the destination."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "Name of the tap to get logs for"
                    },
                },
                "required": ["name"]
            }
        ),
        Tool(
            name="get_tap_ledger",
            description="For a document tap: return the ledger of discovered documents (URI, filename, status, hashes, first/last seen timestamps). The ledger is what tells the platform which documents have already been processed so re-runs skip unchanged files. Pass 'clear_uri' to delete one entry (forces that document to be re-processed on the next run) or 'clear_all=true' to wipe the entire ledger (forces a full re-scan).",
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "Name of the document tap"
                    },
                    "clear_uri": {
                        "type": "string",
                        "description": "Optional. If set, deletes the ledger entry for this URI so the document is re-processed on the next run."
                    },
                    "clear_all": {
                        "type": "boolean",
                        "description": "Optional. If true, deletes the entire ledger for this tap, forcing every document to be re-processed on the next run."
                    }
                },
                "required": ["name"]
            }
        ),
        Tool(
            name="get_tap_state",
            description=(
                "Get a tap's incremental-sync state — the bookmark/cursor its script saved after the last successful run "
                "(injected into the next run as the DATRIS_TAP_STATE env var). Returns `{tap, state, updatedAt, updatedBy}`; "
                "`state` is null when the tap has never committed state (non-incremental tap, or no successful run yet). "
                "Use this to see where an incremental tap will resume from, or to debug why a scheduled tap is re-fetching "
                "or skipping a window."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "Name of the tap"
                    },
                },
                "required": ["name"]
            }
        ),
        Tool(
            name="set_tap_state",
            description=(
                "Overwrite or reset a tap's incremental-sync state. Pass `state` (a JSON object) to set the bookmark the "
                "next run receives via DATRIS_TAP_STATE — e.g. rewind a cursor so a window is re-fetched. Pass `reset: true` "
                "to delete the state entirely: the next run sees no DATRIS_TAP_STATE and does a full first-run fetch. "
                "The state shape is defined by the tap's own script (read its code via get_tap to see what keys it expects). "
                "Only use this on explicit request or to recover a broken cursor — normal runs manage state themselves, "
                "committing it only after a successful run."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "Name of the tap"
                    },
                    "state": {
                        "type": "object",
                        "description": "The state object the next run should receive. Must match the keys the tap's script reads from DATRIS_TAP_STATE.",
                        "additionalProperties": True
                    },
                    "reset": {
                        "type": "boolean",
                        "description": "If true, delete the stored state entirely (next run = full first-run fetch). Ignores `state`."
                    }
                },
                "required": ["name"]
            }
        ),
        Tool(
            name="test_tap",
            description=(
                "Test-run a tap without pushing data to the pipeline. Executes the tap's script and returns results, record count, and any errors. Use this to validate a script before running it for real. "
                "By default a test pulls the first 20 records and returns; `recordCount` from a test is the preview size, not what `run_tap` will produce. "
                "If the error reports exit code -9 (or 137, or \"killed\") with no traceback, the script ran out of memory because fetch() built its whole result in memory: rewrite fetch() to yield records one at a time (read the source in chunks / pages) instead of returning a list, then test again. "
                "For a large columnar or tabular source, `yield` each batch (a pyarrow `RecordBatch`, a pandas `DataFrame`, or a list of dicts) instead of each row — the platform serialises a batch natively, several times faster — and read only the columns the pipeline needs (`columns=[...]`). Yielding one row at a time remains correct for small or API-paged sources. "
                "A test is bounded by `TAP_SCRIPT_TIMEOUT_SECONDS` (default 300 s), which is deliberately shorter than the ceiling a real run gets — a test that times out on a large source does not mean `run_tap` will. "
                "A run that timed out returns the script's logs, its `[wrapper] streamed N records` progress lines and a partial record count. Read them first: a script that reached the source and was still streaming records when the timeout hit is healthy and too long, not wrong — do not rewrite it; tell the user how far it got and offer a smaller window via `params` or the operator's timeout setting. "
                "After two consecutive failed tests, stop and report the exact error text to the user instead of iterating further; never probe the runner environment or read the wrapper to diagnose. "
                "A 400 naming `tap-scripts/` means the tap's stored script sits outside the tap script area: store it again with `create_tap` (same name), then test. A 403 naming `tap:read` can also mean the tap's secret is one your key may not use: ask the user for a tap secret your key may read."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "Name of the tap to test"
                    },
                    "limit": {
                        "type": "integer",
                        "default": 20,
                        "description": "Max records to pull for the preview (default 20). 0 = no cap: streams the whole source — only when the user explicitly asks for a full test."
                    },
                },
                "required": ["name"]
            }
        ),
        Tool(
            name="propose_pipeline_schema",
            description=(
                "Preview a tested tap's rows and recommend a destination column type for each column, BEFORE the pipeline exists. "
                "Uses the rows from the tap's last successful test (nothing is pushed) and runs the tap again only when none are held or a higher `limit` asks for more (a test whose script read platform data is reused only for the same user or key with unchanged access), then infers a type per column from the rows the tap actually produced. "
                "Recommendations are conservative: a column is typed only on strong evidence; otherwise it stays `string` with a visible reason — `stringReason` when a value blocked a type, `note` when too few non-null values were present (all-null or a thin sample). "
                "Call it after `test_tap` succeeds and before `create_pipeline`. Present the returned `fields` to the user as a table (column, recommended type, evidence) and ask them to confirm or change the types, or to pull more rows (call again with a higher `limit`). "
                "Then pass the confirmed list as `schema_fields` on `create_pipeline` — no sample content needed — and attach the tap with `update_tap` (`target_pipeline`). "
                "A failed test comes back verbatim (fix the tap first). Vector destinations (pgvector, qdrant, weaviate, milvus, chroma) and mongodb return `typeGrid: false` with a preview only — they have no column schema — for a vector destination go straight to `create_pipeline` with name and destination only; no checks, transformations or protection question (MongoDB stores documents as-is; create it with a few preview rows as a JSON content_text sample, filename ending in .json, never schema_fields). "
                "An older Datris server answers with a \"server too old\" error; then fall back to `content_text` on `create_pipeline`. "
                "Only a result whose `status` is `schema_proposal` is a proposal; anything else (a failed test, no rows, an error) means no schema and no table were shown to the user, so tell the user what failed in one or two plain sentences with the tool's stated next step, and do not ask the types question, do not call `ask_user` about types and do not mention a table."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "tap": {
                        "type": "string",
                        "description": "Name of the tap whose rows define the schema (create and test it first)"
                    },
                    "destination": {
                        "type": "string",
                        "enum": ["postgres", "mongodb", "snowflake", "databricks", "sqlserver", "objectstore", "scratch", "qdrant", "weaviate", "milvus", "chroma", "pgvector"],
                        "description": "The destination the pipeline will use. Vector destinations and mongodb get a preview only (no type grid)."
                    },
                    "limit": {
                        "type": "integer",
                        "default": 20,
                        "description": "Rows to preview and infer from (default 20). Raise it when the user wants more evidence."
                    },
                },
                "required": ["tap", "destination"]
            }
        ),
        Tool(
            name="update_tap",
            description=(
                "Update an existing tap's CONFIG without regenerating the script. Change the enabled state, CRON schedule, target pipeline, or description. "
                "USE THIS to set or adjust a tap's schedule (`cron_expression`) whenever the user describes a recurrence (nightly, daily, every morning, market open, etc.). "
                "The platform's scheduler runs the tap on the cadence you set — no external cron, Airflow DAG, or shell loop is needed (or wanted). See the SCHEDULING RULE in the server instructions. "
                "VALIDATION RULE: if you're enabling a `cron_expression` on a tap whose script has NEVER been validated, call `test_tap` FIRST and confirm it succeeds. The cadence-change path is safe for taps that have already run successfully; it is not safe to set a cron on a never-tested script. "
                "The platform enforces this: setting `cron_expression` on an untested script returns HTTP 409 with the remedy — save the tap without the cron, call `test_tap` until it succeeds, then call `update_tap` again with the cron. Cadence-only changes on a tap whose current script has passed `test_tap` are accepted. "
                "To change the SCRIPT itself, call `create_tap` again with the same `name` and the new `script` or `instruction` — create_tap upserts by name and replaces the existing script. There is no separate script-only update tool. "
                "A tap whose stored script sits outside the tap script area cannot be updated (400 naming `tap-scripts/`) until its script is stored again with `create_tap`; a key limited to a catalog or to what it created cannot update a tap whose secret its tap access does not cover (403 naming `tap:read`)."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {
                        "type": "string",
                        "description": "Name of the tap to update"
                    },
                    "enabled": {
                        "type": "boolean",
                        "description": "Enable or disable the tap"
                    },
                    "cron_expression": {
                        "type": "string",
                        "description": "Quartz CRON expression for recurring runs: 6 fields — seconds minutes hours day-of-month month day-of-week, plus an optional year (e.g., '0 0 * * * ?' for hourly, '0 30 5 ? * MON-FRI' for weekdays 5:30am). A 5-field Unix cron such as '*/1 * * * *' is NOT a Datris schedule: the save is refused with HTTP 400 whose `error` quotes the 6-field equivalent to resend. SET THIS whenever the user describes a recurrence — nightly, daily, hourly, market open, etc. The platform's scheduler fires the tap on this cadence automatically; do not propose external schedulers or shell cron for the user to run themselves."
                    },
                    "target_pipeline": {
                        "type": "string",
                        "description": "New target pipeline name"
                    },
                    "description": {
                        "type": "string",
                        "description": "New plain-English description"
                    },
                    "endpoint_url": {
                        "type": "string",
                        "description": "For HTTP taps only: new endpoint URL Datris POSTs the run context to. Rejected on Python taps."
                    },
                    "source": {
                        "type": "string",
                        "description": "Declared source identity for lineage/provenance (provider name or host). Pass an empty string to clear it and fall back to derivation."
                    },
                    "depends_on": {
                        "type": "array",
                        "items": {"type": "string"},
                        "description": "Names of other taps in the same catalog whose destination tables this tap reads. Replaces the declared list; pass an empty list to declare that it has none (overrides the platform's inference from the script). Omit to leave it unchanged. Orders and explains catalog_enable_order only; never enforced."
                    },
                },
                "required": ["name"]
            }
        ),
        Tool(
            name="list_tap_versions",
            description=(
                "List the change HISTORY of a tap's definition, newest first. Each entry has `version`, `createdAt`, "
                "`createdBy`, and `changeNote`. The platform snapshots a tap's config + script every time it is "
                "created or updated. Read-only. "
                "IMPORTANT: an EMPTY result does NOT mean the tap has no version — it means the tap has not been "
                "edited since versioning was enabled, so no change snapshots exist yet. The tap's CURRENT version "
                "number is the `version` field on the tap itself (from `list_taps` or `get_tap`), which is at least 1 "
                "for every tap. Use this tool for 'what changed and when'; use `list_taps`/`get_tap` for 'what version "
                "is it on now'. "
                "See also `get_tap_version`, `diff_tap_versions`, `restore_tap_version`."
            ),
            inputSchema={
                "type": "object",
                "properties": {"name": {"type": "string", "description": "Name of the tap"}},
                "required": ["name"]
            }
        ),
        Tool(
            name="get_tap_version",
            description=(
                "View one historical snapshot of a tap's definition: the full config and the pinned Python script "
                "as they were at that version. Read-only; does not change the live tap. Get version numbers from "
                "`list_tap_versions`."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {"type": "string", "description": "Name of the tap"},
                    "version": {"type": "integer", "description": "Version number to view"}
                },
                "required": ["name", "version"]
            }
        ),
        Tool(
            name="diff_tap_versions",
            description=(
                "Compare two versions of a tap's definition. Returns a server-computed field-by-field config diff "
                "and a line-level diff of the script. Read-only. `version` is the newer/selected snapshot; `against` "
                "is the baseline to compare it to."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {"type": "string", "description": "Name of the tap"},
                    "version": {"type": "integer", "description": "Selected version"},
                    "against": {"type": "integer", "description": "Baseline version to compare against"}
                },
                "required": ["name", "version", "against"]
            }
        ),
        Tool(
            name="restore_tap_version",
            description=(
                "Roll a tap back (or forward) to a prior definition version. This is APPEND-ONLY and SIDE-EFFECTING: "
                "it reads snapshot `version` and writes it as a NEW latest version (config + that version's script), "
                "preserving the full history — nothing is overwritten or lost. 'Rolling forward' is the same call with "
                "a higher version number. "
                "The restore is checked like a save of that version: a version that would not be accepted on save "
                "today is refused with the reason and nothing is written; the tap keeps its current catalog, owner, "
                "enabled state and run and test state. "
                "The version's script must be in the tap script area (a version whose script sits elsewhere is refused with 400 naming `tap-scripts/`), and for a key limited to a catalog or to what it created it must be this tap's own script or that of a tap the key may read. "
                "Only call this when the operator has explicitly asked to restore/roll back this specific tap to a "
                "specific version. It does NOT run the tap — after restoring, report the new version and stop; do not "
                "chain into `run_tap` unless separately and explicitly asked."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {"type": "string", "description": "Name of the tap"},
                    "version": {"type": "integer", "description": "Version to restore (becomes a new latest version)"}
                },
                "required": ["name", "version"]
            }
        ),
        Tool(
            name="list_pipeline_versions",
            description=(
                "List the change HISTORY of a pipeline's definition, newest first. Each entry has `version`, "
                "`createdAt`, `createdBy`, and `changeNote`. The platform snapshots a pipeline's full config every "
                "time it is created or updated. Read-only. "
                "IMPORTANT: an EMPTY result does NOT mean the pipeline has no version — it means it has not been "
                "edited since versioning was enabled. The CURRENT version number is the `version` field on the "
                "pipeline itself (from `list_pipelines` or `get_pipeline`), at least 1 for every pipeline. Use this "
                "tool for 'what changed and when'; use `list_pipelines`/`get_pipeline` for 'what version is it on now'. "
                "See also `get_pipeline_version`, `diff_pipeline_versions`, `restore_pipeline_version`."
            ),
            inputSchema={
                "type": "object",
                "properties": {"name": {"type": "string", "description": "Name of the pipeline"}},
                "required": ["name"]
            }
        ),
        Tool(
            name="get_pipeline_version",
            description=(
                "View one historical snapshot of a pipeline's definition: the full config as it was at that version. "
                "Read-only; does not change the live pipeline. Get version numbers from `list_pipeline_versions`."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {"type": "string", "description": "Name of the pipeline"},
                    "version": {"type": "integer", "description": "Version number to view"}
                },
                "required": ["name", "version"]
            }
        ),
        Tool(
            name="diff_pipeline_versions",
            description=(
                "Compare two versions of a pipeline's definition. Returns a server-computed field-by-field config "
                "diff. Read-only. `version` is the newer/selected snapshot; `against` is the baseline."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {"type": "string", "description": "Name of the pipeline"},
                    "version": {"type": "integer", "description": "Selected version"},
                    "against": {"type": "integer", "description": "Baseline version to compare against"}
                },
                "required": ["name", "version", "against"]
            }
        ),
        Tool(
            name="restore_pipeline_version",
            description=(
                "Roll a pipeline back (or forward) to a prior definition version. APPEND-ONLY and SIDE-EFFECTING: "
                "reads snapshot `version` and writes it as a NEW latest version, preserving full history. 'Rolling "
                "forward' is the same call with a higher version number. "
                "The restore is checked like a save of that version: a version that would not be accepted on save "
                "today is refused with the reason and nothing is written; the pipeline keeps its current name, "
                "catalog and owner. "
                "Only call this when the operator has explicitly asked to restore/roll back this specific pipeline to "
                "a specific version. Report the new version and stop. "
                "A version that names another table, collection, prefix, topic or vector collection than the current "
                "definition leaves the data at the current one in place: it is kept and not removed when the pipeline is deleted."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {"type": "string", "description": "Name of the pipeline"},
                    "version": {"type": "integer", "description": "Version to restore (becomes a new latest version)"}
                },
                "required": ["name", "version"]
            }
        ),
        Tool(
            name="list_script_versions",
            description=(
                "List the version HISTORY of the script the pipeline runs for its AI data-quality rule or AI "
                "transformation (`kind`), newest first. Each entry has `version`, `createdAt`, `createdBy`, "
                "`changeNote`, `origin` (save, regenerate, run, restore-version, restore, repository), `model`, "
                "`commitSha` (repository-backed scripts), `fingerprintMatchesCurrent` (written for the pipeline's "
                "current instruction and source schema) and `isLive` (the script runs now use). Every change to the "
                "script is kept; the pipeline's definition version does not change when its script does. Read-only. "
                "See also `get_script_version`, `diff_script_versions`, `restore_script_version`."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {"type": "string", "description": "Name of the pipeline"},
                    "kind": {"type": "string", "enum": ["dataQuality", "transformation"],
                             "description": "Which script: the AI data-quality rule or the AI transformation"}
                },
                "required": ["name", "kind"]
            }
        ),
        Tool(
            name="get_script_version",
            description=(
                "View one version of a pipeline's AI data-quality rule or AI transformation script: the list fields "
                "plus the full `script` text, `fingerprint`, `generatedAt` and `contractVersion`. Read-only; does not "
                "change what the pipeline runs. Get version numbers from `list_script_versions`."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {"type": "string", "description": "Name of the pipeline"},
                    "kind": {"type": "string", "enum": ["dataQuality", "transformation"],
                             "description": "Which script: the AI data-quality rule or the AI transformation"},
                    "version": {"type": "integer", "description": "Script version number to view"}
                },
                "required": ["name", "kind", "version"]
            }
        ),
        Tool(
            name="diff_script_versions",
            description=(
                "Compare two versions of a pipeline's AI data-quality rule or AI transformation script. Returns a "
                "server-computed line diff: `script.lines` entries typed `ctx`, `add` or `del`. Read-only. "
                "`version` is the newer/selected version; `against` is the baseline."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {"type": "string", "description": "Name of the pipeline"},
                    "kind": {"type": "string", "enum": ["dataQuality", "transformation"],
                             "description": "Which script: the AI data-quality rule or the AI transformation"},
                    "version": {"type": "integer", "description": "Selected version"},
                    "against": {"type": "integer", "description": "Baseline version to compare against"}
                },
                "required": ["name", "kind", "version", "against"]
            }
        ),
        Tool(
            name="restore_script_version",
            description=(
                "Make an earlier version of a pipeline's AI data-quality rule or AI transformation script the one "
                "the pipeline runs. APPEND-ONLY and SIDE-EFFECTING: the restore writes the chosen text back as a NEW "
                "latest version (no model call); the pipeline's definition version does not change. If that text is "
                "already the live script, nothing is written and the response carries `noop: true`. Refused when the "
                "pipeline's instruction or source schema no longer matches the version (HTTP 422 with the reason; "
                "nothing is changed), and refused with HTTP 409 when a repository-backed script file was edited since "
                "its recorded commit. Only call this when the operator has explicitly asked to restore this specific "
                "script version. Report the new version and stop."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "name": {"type": "string", "description": "Name of the pipeline"},
                    "kind": {"type": "string", "enum": ["dataQuality", "transformation"],
                             "description": "Which script: the AI data-quality rule or the AI transformation"},
                    "version": {"type": "integer", "description": "Script version to restore (becomes a new latest version)"}
                },
                "required": ["name", "kind", "version"]
            }
        ),
        Tool(
            name="wait_seconds",
            description=(
                "Sleep for a fixed number of seconds, then return. Use this to pace polling against long-running "
                "platform work (most often `get_pipeline_status` after `run_tap`, or `get_job_status` after `upload_data`) "
                "so you do not burn tool calls hammering an endpoint that is still in progress. "
                "ALWAYS poll once BEFORE the first wait — many runs finish in 1–5 seconds. "
                "Then use exponential backoff between polls: 5s, 10s, 20s, 30s, 60s, 60s, ... (cap at 60s normally, 120s only if the run is genuinely glacial). "
                "Reset to a short wait (5–15s) on the next cycle whenever a poll shows new jobs flipped to a terminal state — that means you're close to done. "
                "If 80%+ of jobs are terminal, wait ~15s; if only 1–2 jobs remain, wait ~10s. "
                "Hard upper bound is 120 seconds per call — for longer waits, call this tool in a loop interleaved with a status check."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "seconds": {
                        "type": "integer",
                        "description": "How long to sleep, in seconds. Range: 1–120. Values outside this range are clamped."
                    }
                },
                "required": ["seconds"]
            }
        ),
        # --- Agent policy / approvals ---
        Tool(
            name="get_agent_policy",
            description="Read this Datris instance's agent policy: for each action (e.g. tap:delete, pipeline:update:dest-types) whether an agent may do it on its own (auto), must wait for a person to approve it (approve), or is refused (deny). Call this before a delete, schema migration, or other consequential change to know whether it will run immediately or queue for approval, and tell the user accordingly. Returns {enabled, policy:{actions, overrides, limits}, actions:[all policy-able action keys], pendingCount}. When enabled is false, every action is auto.",
            inputSchema={
                "type": "object",
                "properties": {},
            }
        ),
        Tool(
            name="list_pending_approvals",
            description="List the actions this agent queued for human approval under the agent policy, newest first. Each entry has id, action, resource, state (pending | approved | rejected | expired | executed | failed), createdAt, expiresAt and — once decided — decidedBy and the result. Use `state` to filter (default: all).",
            inputSchema={
                "type": "object",
                "properties": {
                    "state": {
                        "type": "string",
                        "description": "Filter by state: pending, approved, rejected, expired, executed, failed. Omit for all.",
                    },
                    "limit": {
                        "type": "integer",
                        "description": "Maximum entries to return (default 100).",
                    },
                },
            }
        ),
        Tool(
            name="get_approval",
            description="Poll one queued approval by the `approvalId` a mutating tool returned with status pending_approval. Returns its current state: pending (still waiting for a person), executed (approved and performed — `resultStatus` / `resultBody` carry the outcome of the original call), failed (approved but the replay failed), rejected, or expired. Poll with `wait_seconds` between calls, backing off to 30-60s; a decision can take minutes or hours, so after a few polls tell the user you will check back and stop polling unless they ask you to wait.",
            inputSchema={
                "type": "object",
                "properties": {
                    "approval_id": {
                        "type": "string",
                        "description": "The approvalId returned with pending_approval.",
                    },
                },
                "required": ["approval_id"],
            }
        ),
        # --- Recovery-agent incidents (read-only; the platform opens them) ---
        Tool(
            name="list_incidents",
            description="List the platform's recovery-agent incidents, newest first. An incident is opened by the platform itself when a scheduled tap finally fails, a pipeline job errors, a tap goes stale, a pipeline's volume swings, or a source changed its columns after a successful run (schema drift); the recovery agent diagnoses it and — within the agent policy's recovery mode — repairs and verifies it (for taps, re-running or fixing the tap; for pipelines, regenerating the stored AI script; the evidence names the script versions before and after). Each entry carries kind, resource, state (open | diagnosing | proposed | awaiting_approval | executing | verifying | resolved | failed | abandoned), classification, a step-by-step narrative, and — when the platform computed evidence for it — a verdict (pending | pass | fail | needs-human). Use state=open for what is being worked right now. Returns {enabled:false, incidents:[]} when the recovery agent is off.",
            inputSchema={
                "type": "object",
                "properties": {
                    "state": {
                        "type": "string",
                        "description": "Filter: open (any active state) or a specific state name. Omit for all.",
                    },
                    "limit": {
                        "type": "integer",
                        "description": "Maximum incidents to return (default 50).",
                    },
                },
            }
        ),
        Tool(
            name="get_incident",
            description="Read one recovery-agent incident by id — its trigger, classification, proposal, step-by-step narrative, approvals it is waiting on, outcome, and its evidence (before/after profile, diff, blast radius, thresholds, verdict). A pipeline incident's repair is regenerating the stored AI script; the evidence names the script versions before and after (scriptVersions), and revertToScriptVersions is what a failed verification restores. The one-line evidence summary of this evidence (numbers and column names, never values) is also what the incident webhook sends (evidenceSummary). When the operator asks about a failure the platform is already working, explain THIS record instead of re-diagnosing from scratch.",
            inputSchema={
                "type": "object",
                "properties": {
                    "incident_id": {
                        "type": "string",
                        "description": "The incident id (inc_…).",
                    },
                },
                "required": ["incident_id"],
            }
        ),
        Tool(
            name="get_incident_evidence",
            description="Read the deterministic evidence the platform computed for one recovery-agent incident: the baseline profile of the last successful run before it broke, the profile of the real run after the fix, the diff between them (columns added or removed, type changes, record-count delta, null-rate deltas, distribution shift), the blast radius (downstream pipelines, datasets and catalog tables, and which agent identities read them in the last 7 days: from the access ledger when it is on, else from the audit log when reads are audited, or both merged while the ledger is younger than the 7-day window and reads are audited; `readersSource` names which: access-ledger, audit-log or access-ledger+audit-log; when the readers are unknown the list is absent, and `readersUnknown` is access-ledger-unreadable if the ledger could not be read), the thresholds in force, each threshold check, and the verdict (pending | pass | fail | needs-human). Computed by platform code, never by a model; values from protected or sensitive-looking columns are never included. Returns an error when the incident has no evidence.",
            inputSchema={
                "type": "object",
                "properties": {
                    "incident_id": {
                        "type": "string",
                        "description": "The incident id (inc_…).",
                    },
                },
                "required": ["incident_id"],
            }
        ),
        # --- Data access ledger (read-only; the platform records reads) ---
        Tool(
            name="list_data_access",
            description=(
                "List who read which data, newest first, from the platform's data access ledger: one record per read of "
                "pipeline data (queries, vector searches, discovery), naming the caller (an API key, an in-platform chat and "
                "the person it acted for, or a tap), the key's owner and team, the route, the datasets the read touched and "
                "how each was resolved (exact | not-datris | unresolved, with the reason when unresolved), the row count, "
                "the outcome, and whether the read was flagged (any read not resolved exact: a table no pipeline writes, or one that could not be determined). "
                "Every filter is optional and compared as data. Pages are at most `limit` records (default 100, max 1000); "
                "pass the returned `nextCursor` as `cursor` for the next page. Reading the ledger is not itself a ledger record. "
                "Needs the access-ledger:read capability (administrators); a key limited to a catalog or to what it created "
                "is refused. Returns {enabled:false, entries:[]} when the ledger is off."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "since": {"type": "string", "description": "Only reads at or after this instant (ISO-8601, e.g. 2026-12-01T00:00:00Z, or epoch millis)."},
                    "until": {"type": "string", "description": "Only reads at or before this instant (ISO-8601 or epoch millis)."},
                    "actor": {"type": "string", "description": "The caller's label exactly as the records show it (a key label, session:<user> for a chat or a signed-in person, the tap name for a tap)."},
                    "actor_type": {"type": "string", "description": "The caller kind: api-key, assistant, user or tap."},
                    "key_owner": {"type": "string", "description": "The owner set on the calling key, exactly."},
                    "key_team": {"type": "string", "description": "The team set on the calling key, exactly."},
                    "dataset": {"type": "string", "description": "A dataset id (dataset:<kind>:<coordinates>) for an exact match, or any other text to match dataset ids and table names containing it (case-insensitive, taken literally)."},
                    "pipeline": {"type": "string", "description": "A pipeline name, exactly: reads that named it, or that touched a dataset it writes."},
                    "resolution": {"type": "string", "enum": ["exact", "not-datris", "unresolved"], "description": "How the read's datasets were resolved: exact (a known dataset), not-datris (a table no pipeline writes) or unresolved (could not be determined)."},
                    "flagged": {"type": "boolean", "description": "true for flagged reads only (resolution not-datris or unresolved), false for exact reads only. Omit for both."},
                    "access_type": {"type": "string", "description": "rows (a query), search (a vector search) or discovery (a listing or find)."},
                    "outcome": {"type": "string", "description": "success or failure."},
                    "limit": {"type": "integer", "description": "Records per page (default 100, max 1000)."},
                    "cursor": {"type": "string", "description": "The nextCursor of the previous page."},
                },
            }
        ),
        # --- Discovery + provenance (read-only) ---
        Tool(
            name="find_data",
            description=(
                "Find datasets by meaning: ranks the pipelines your key can read against a natural-language "
                "query over their names, descriptions, tags, catalogs, destination field names, and source hosts. "
                "Each hit returns where the data lives, how fresh it is, provenance handles (latest run id, config "
                "version, script sha), lineage, and a `howToQuery` hint naming the existing query/search tool with "
                "pre-filled arguments. Discovery only — nothing is executed for you: make the query call yourself, "
                "then pass its provenance handles to ai_answer as `sources` so the answer carries them."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "query": {"type": "string", "description": "Natural-language description of the data you need."},
                    "limit": {"type": "integer", "description": "Maximum results to return (default: 5, max: 25)."},
                    "ai": {
                        "type": "boolean",
                        "description": "Rerank the top candidates with the platform's primary AI model (default: false — ranking is deterministic).",
                    },
                    "include_unity_catalog": {
                        "type": "boolean",
                        "description": (
                            "Also search the Unity Catalog tables visible to every Databricks Platform secret your key can read "
                            "(default: false). Warehouse hits follow the Datris hits, marked `source: \"unity-catalog\"`; "
                            "`howToQuery` points at query_databricks only when a Datris pipeline owns the table, otherwise it is "
                            "a plain SQL hint to run in your warehouse. Secrets without a known SQL warehouse are listed under "
                            "`unityCatalog.skipped`. A stopped warehouse auto-starts on first use, which can add 5-20 s; a warehouse "
                            "that does not answer within the per-secret time limit (45 s by default) is skipped rather than "
                            "blocking the call. Up to `limit` warehouse hits are added on top of the Datris hits."
                        ),
                    },
                },
                "required": ["query"],
            }
        ),
        Tool(
            name="get_provenance",
            description=(
                "Resolve a stamped `_datris_run_id` value back to its origin: the pipeline run, the tap run that fed "
                "it, the script commit, the pipeline config version, and the declared source. Use it when rows or "
                "search results carry `_datris_*` provenance fields (pipelines with provenance stamping enabled). "
                "Returns one document walking the whole chain."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "run_id": {"type": "string", "description": "The `_datris_run_id` value from the data (the pipeline run token)."},
                    "pipeline": {"type": "string", "description": "Pipeline name, if known (speeds resolution)."},
                    "tap_run": {"type": "string", "description": "The `_datris_tap_run` value from the data, if present."},
                    "config_version": {"type": "integer", "description": "The `_datris_config_version` value from the data, if present."},
                },
                "required": ["run_id"],
            }
        ),
        Tool(
            name="get_lineage",
            description=(
                "Traverse the lineage graph from one node: everything upstream (what feeds it) and/or downstream "
                "(what depends on it) of a source, tap, pipeline, dataset, or catalog, with the edges between them, "
                "freshness for the pipeline involved, and optionally the most recent recorded runs (what each run "
                "read and wrote, per destination). Datasets a pipeline used to land into under an earlier "
                "configuration are marked `historical`. Use it for impact analysis before changing or deleting "
                "something — 'what is downstream of this tap?' — or to see which datasets a pipeline actually wrote. "
                "Node names: a tap or pipeline name; a dataset's `kind:coordinates` id as returned by find_data or "
                "list_pipelines lineage; a source host; a catalog name."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "node_type": {
                        "type": "string",
                        "enum": ["source", "tap", "pipeline", "dataset", "catalog"],
                        "description": "The kind of node to start from.",
                    },
                    "name": {"type": "string", "description": "The node's name (the part after `type:` in a lineage id)."},
                    "direction": {
                        "type": "string",
                        "enum": ["up", "down", "both"],
                        "description": "Which way to traverse (default: both).",
                    },
                    "depth": {"type": "integer", "description": "Maximum hops from the node (default: unbounded)."},
                    "runs": {"type": "integer", "description": "Include this many most-recent recorded runs for the node (default: 0, max: 50)."},
                    "columns": {
                        "type": "boolean",
                        "description": "For pipeline and dataset nodes, include column-level lineage: which destination columns pass through from which source fields (exact), which the platform adds (system), and any cached AI-inferred mappings for the transformation. Default: false.",
                    },
                },
                "required": ["node_type", "name"],
            }
        ),
        Tool(
            name="browse_unity_catalog",
            description=(
                "Browse what a Databricks Platform secret can already see in Unity Catalog, one level per call: "
                "no `catalog` lists catalogs; `catalog` lists its schemas; `catalog` + `schema` lists tables; adding "
                "`table` returns its columns (name, type, comment) and tags. Use it before creating a Databricks "
                "pipeline to check whether the data already exists. Discover the secret name with "
                "list_platform_secrets. Tables carrying the `datris_pipeline` tag were loaded by that Datris "
                "pipeline (query them with query_databricks and that pipeline). If tag lookups are not permitted "
                "for the secret, `tagsAvailable` is false and browsing still works. The SQL warehouse comes from "
                "the `warehouse` argument, else the secret's optional `warehouse` field, else an existing Databricks "
                "pipeline using the secret. A stopped SQL warehouse auto-starts on the first call, which can take "
                "5-20 seconds (longer for classic warehouses). Read-only; catalog and schema listings are cached "
                "for 5 minutes."
            ),
            inputSchema={
                "type": "object",
                "properties": {
                    "secret": {"type": "string", "description": "Name of the Databricks Platform secret (from list_platform_secrets)."},
                    "warehouse": {"type": "string", "description": "SQL warehouse ID to run the metadata queries on (optional; see description for the fallback order)."},
                    "catalog": {"type": "string", "description": "Unity Catalog catalog to list schemas of (optional)."},
                    "schema": {"type": "string", "description": "Schema within `catalog` to list tables of (optional; requires catalog)."},
                    "table": {"type": "string", "description": "Table within `catalog`.`schema` to describe (optional; requires catalog and schema)."},
                },
                "required": ["secret"],
            }
        ),
    ]


def _protect_label(policy):
    """`hmac`, `mask:domain`, ... for one {"method","preserve"} dict; "none" when absent."""
    if not isinstance(policy, dict):
        return "none"
    method = policy.get("method")
    if not method or method == "none":
        return "none"
    preserve = policy.get("preserve")
    return f"{method}:{preserve}" if method == "mask" and preserve else method


def _render_protect_suggestions(raw):
    """One line per field: `mrn (string): hmac — stable identifier`.
    Errors and anything unparseable pass through unchanged."""
    if _is_error_payload(raw):
        return raw
    try:
        data = json.loads(raw)
    except (TypeError, ValueError):
        return raw
    if not isinstance(data, dict) or not isinstance(data.get("fields"), list):
        return raw
    lines = []
    for f in data["fields"]:
        if not isinstance(f, dict):
            continue
        line = f"{f.get('name')} ({f.get('type')}): {_protect_label(f.get('suggested'))}"
        if f.get("reason"):
            line += f" — {f['reason']}"
        if isinstance(f.get("current"), dict) and f["current"].get("method"):
            line += f" [current: {_protect_label(f['current'])}]"
        lines.append(line)
    header = "Suggested field protection"
    if data.get("model"):
        header += f" (model: {data['model']}; names and types only, nothing saved)"
    else:
        header += " (names and types only, nothing saved)"
    footer = ("Show these to the user and ask which to accept; pass only the accepted ones "
              "as the `protect` map to create_pipeline.")
    return "\n".join([header + ":"] + lines + ["", footer])


def _render_protect_preset(raw):
    """Preset proposal: one line per classified field
    (`zip: geographic -> mask (first3) — reason`), then the unclassified
    names, the review notes, and the confirm-with-the-user footer last.
    Errors and anything unparseable pass through unchanged."""
    if _is_error_payload(raw):
        return raw
    try:
        data = json.loads(raw)
    except (TypeError, ValueError):
        return raw
    if not isinstance(data, dict) or not isinstance(data.get("fields"), list):
        return raw
    preset = data.get("preset") or "preset"
    lines = [f"Preset {preset} proposal (names and types only, nothing saved):"]
    for f in data["fields"]:
        if not isinstance(f, dict):
            continue
        method = f.get("method") or "none"
        label = f"{method} ({f['preserve']})" if method == "mask" and f.get("preserve") else method
        line = f"- {f.get('name')}: {f.get('class') or 'unknown'} → {label}"
        if f.get("reason"):
            line += f" — {f['reason']}"
        if isinstance(f.get("current"), dict) and f["current"].get("method"):
            line += f" [current: {_protect_label(f['current'])}]"
        lines.append(line)
    unclassified = [str(n) for n in (data.get("unclassified") or [])]
    lines += ["", "Unclassified (not recognised by the preset; ask the user): " + (", ".join(unclassified) if unclassified else "none")]
    review = [str(n) for n in (data.get("review") or [])]
    if review:
        lines += ["", "Review notes:"] + [f"- {n}" for n in review]
    lines += ["", ("The preset is an aid, not a compliance determination: show the user every proposal above, "
                   "the unclassified fields and the review notes, and pass only what they confirm as the `protect` "
                   "map to create_pipeline (protect_preset keeps the preset enforced; protect_exempt lists fields "
                   "they chose to leave unprotected).")]
    return "\n".join(lines)


def _is_error_payload(text):
    """True when a tool result is a REST error body rather than data.

    The platform answers failures with ``{"error": ...}`` (plus ``errorKind``
    and friends for capability denials). Results that carry data AND an
    ``error`` field (partial results) are not errors. A refusal body may
    carry detail alongside ``error``: ``errorKind`` (capability denials) or
    ``clashes`` (the catalog restore 409 naming the items in the way)."""
    if not text or text[0] != "{":
        return False
    try:
        obj = json.loads(text)
    except ValueError:
        return False
    if not isinstance(obj, dict) or "error" not in obj:
        return False
    return len(obj) == 1 or "errorKind" in obj or "clashes" in obj


def _tool_input_schema(name: str) -> dict | None:
    """The input schema call_tool validates arguments against (None for an
    unknown tool, which keeps _dispatch's own "Unknown tool" path)."""
    for t in _all_tools():
        if t.name == name:
            return t.input_schema
    return None


async def call_tool(ctx: ServerRequestContext | None, params: CallToolRequestParams) -> CallToolResult:
    # Exceptions are caught below and returned as isError results: SDK 2.x
    # would otherwise turn them into JSON-RPC errors.
    name = params.name
    arguments = params.arguments or {}
    started = time.time()
    session_id = _session_id.get() or "stdio"
    api_key = _session_api_key.get()
    status = "ok"
    result_text = ""
    error_msg = ""
    try:
        # _dispatch (and the _call/_upload helpers it invokes) uses synchronous
        # `requests` with a 300s timeout. Running it directly in this async
        # handler would block the asyncio event loop for the duration of every
        # tool call — starving /activity, /sse, /mcp, and any concurrent
        # tool calls from other sessions. asyncio.to_thread moves it to a
        # worker thread so the event loop stays responsive. Contextvars
        # (_session_api_key, _session_id) are copied automatically — see
        # asyncio.to_thread docs.
        dispatch_args = dict(arguments or {})
        reason = dispatch_args.pop("reason", None)
        reason_token = _call_reason.set(str(reason).strip() if reason else "")
        try:
            result_text = await asyncio.to_thread(_dispatch, name, dispatch_args)
        finally:
            _call_reason.reset(reason_token)
        if name in _ECHO_ENVIRONMENT_TOOLS and not _is_error_payload(result_text):
            try:
                label = await asyncio.to_thread(_environment_label)
            except Exception:
                label = None
            result_text = _echo_environment(result_text, label)
        # A REST error body is a failed call: flag it so MCP clients see
        # isError instead of a successful-looking text result.
        is_error = _is_error_payload(result_text)
        if is_error:
            status = "error"
            try:
                error_msg = str(json.loads(result_text).get("error", ""))
            except ValueError:
                error_msg = result_text[:200]
        return CallToolResult(content=[TextContent(type="text", text=result_text)], isError=is_error)
    except Exception as e:
        status = "error"
        error_msg = str(e)
        result_text = json.dumps({"error": error_msg})
        return CallToolResult(content=[TextContent(type="text", text=result_text)], isError=True)
    finally:
        latency_ms = int((time.time() - started) * 1000)
        _activity_record(session_id, name, status, latency_ms, api_key,
                         arguments, result_text, error_msg, ctx=ctx)


# Instructions are delivered per session via create_initialization_options(),
# which reads server.instructions at session start. The import-time value uses
# the fail-open full set (no network call during import); every transport
# entry point (stdio, /sse, /mcp) refreshes server.instructions from the
# cached availability fetch just before the session initializes, so a cache
# refresh reaches new sessions.
# version= makes initialize report serverInfo.version as the datris-mcp-server
# version; without it the SDK falls back to the `mcp` package version.
async def validated_call_tool(ctx: ServerRequestContext | None, params: CallToolRequestParams) -> CallToolResult:
    """The registered tools/call handler. SDK 1.x validated arguments against
    the tool's inputSchema before call_tool ran; 2.x does not, so this does it
    first, with the same "Input validation error: " text agents saw on 1.x.
    The full arguments are validated (`reason` is declared in the mutating
    tools' schemas). A refused call is recorded in the activity feed as an
    error and never reaches the Datris API."""
    started = time.time()
    arguments = params.arguments or {}
    try:
        schema = _tool_input_schema(params.name)
        if schema is not None:
            jsonschema.validate(instance=arguments, schema=schema)
    except jsonschema.ValidationError as e:
        error_msg = f"Input validation error: {e.message}"
        latency_ms = int((time.time() - started) * 1000)
        _activity_record(_session_id.get() or "stdio", params.name, "error", latency_ms, _session_api_key.get(),
                         arguments, error_msg, error_msg, ctx=ctx)
        return CallToolResult(content=[TextContent(type="text", text=error_msg)], isError=True)
    return await call_tool(ctx, params)


server = Server(
    "datris",
    version=_mcp_server_version(),
    instructions=_render_destination_templates(_INSTRUCTIONS_TEMPLATE, list(ALL_STRUCTURED_DESTINATIONS)),
    on_list_resources=list_resources,
    on_read_resource=read_resource,
    on_list_tools=list_tools,
    on_call_tool=validated_call_tool,
)


def _max_request_body_bytes() -> int:
    """HTTP request-body cap for the /sse and /mcp transports. SDK 2.x
    defaults to 4 MiB, which would reject inline upload content and catalog
    archives. Derived from the documented upload ceiling DATRIS_MAX_UPLOAD_MB
    (default 1024, same as the Datris server), scaled 4/3 for base64 plus
    1 MiB of JSON-RPC envelope."""
    return int(os.getenv("DATRIS_MAX_UPLOAD_MB", "1024")) * 1024 * 1024 * 4 // 3 + 1024 * 1024


# Types create_pipeline's schema_fields accepts — the set every loader maps.
_SCHEMA_FIELD_TYPES = ("string", "boolean", "int", "bigint", "float", "double", "date", "timestamp")

# Vector destinations have no column schema: propose_pipeline_schema returns a
# preview only, and create_pipeline rejects schema_fields for them.
_VECTOR_DESTINATIONS = ("pgvector", "qdrant", "weaviate", "milvus", "chroma")

# Destinations that take schema_fields on create_pipeline. MongoDB is not one:
# a tap's JSON records land as documents (the `_json` schema), so it gets a
# preview only, like the vector destinations.
_SCHEMA_FIELDS_DESTINATIONS = ("postgres", "snowflake", "databricks", "sqlserver", "objectstore", "scratch")

_MONGODB_PREVIEW_NEXT = (
    "MongoDB stores each record as a document as-is, so there are no column types to confirm. Show "
    "the preview rows, ask the one question about data-quality checks, transformations or field "
    "protection, then call create_pipeline with destination mongodb and content_text set to a few of "
    "these rows as JSON (filename ending in .json). Do not pass schema_fields."
)

_VECTOR_PREVIEW_NEXT = (
    "A vector-store pipeline has no column schema: the platform chunks and embeds each document on "
    "load. Show the preview rows only, then call create_pipeline with the pipeline name and destination "
    "(no schema_fields) and update_tap with target_pipeline. Do not ask about data-quality checks, "
    "transformations or field protection."
)


def _csv_delimiter_char(delimiter):
    """The literal delimiter character /pipeline/generate splits on."""
    d = delimiter or ","
    return "\t" if d == "\\t" else d


def _validate_schema_fields(value, delimiter=","):
    """(normalised [{name, type}], None) or (None, error). Types are matched
    case-insensitively against _SCHEMA_FIELD_TYPES. A name holding the
    delimiter, a quote or a line break is refused: /pipeline/generate reads
    the header by splitting on the raw delimiter and stripping quotes
    (AISchemaUtil.buildCsvConfigAllStrings), so such a name could never match
    a generated column."""
    supported = ", ".join(_SCHEMA_FIELD_TYPES)
    delim = _csv_delimiter_char(delimiter)
    if not isinstance(value, list):
        return None, "schema_fields must be an array of {name, type} objects"
    out = []
    for item in value:
        if not isinstance(item, dict) or not isinstance(item.get("name"), str) or not item["name"].strip():
            return None, "schema_fields entries must be objects with a non-empty 'name' and a 'type'"
        bad_chars = [c for c in (delim, '"', "'", "\n", "\r") if c and c in item["name"]]
        if bad_chars:
            shown = ", ".join(repr(c) for c in bad_chars)
            return None, f"schema_fields: column name {item['name']!r} contains {shown}; names may not contain the delimiter, quotes or line breaks (rename the column in the tap's output)"
        raw_type = item.get("type")
        t = raw_type.strip().lower() if isinstance(raw_type, str) else ""
        if t not in _SCHEMA_FIELD_TYPES:
            return None, f"schema_fields: unsupported type '{raw_type if raw_type is not None else ''}' for column '{item['name']}'. Supported types: {supported}"
        out.append({"name": item["name"].strip(), "type": t})
    return out, None


def _csv_header_line(names, delimiter=","):
    """One header line for /pipeline/generate. Names were validated by
    _validate_schema_fields (no delimiter, quotes or line breaks), so a plain
    join is exactly what the server's header split reads back."""
    return _csv_delimiter_char(delimiter).join(names) + "\n"


_PROPOSE_SCHEMA_NEXT = (
    "Show fields as a table (column, recommended type, evidence), ask the user to confirm or "
    "change types or pull more rows (re-call with a higher limit); pass the confirmed list as "
    "schema_fields on create_pipeline."
)


# Closing clause on every propose_pipeline_schema failure that is not a failed
# tap test (those come back verbatim). It lives INSIDE the `error` string so the
# result stays a single-key error payload (`_is_error_payload`).
_PROPOSE_FAILED_NEXT = (
    "No schema was proposed and nothing was shown to the user. Report this to the user as written; "
    "do not ask about column types and do not mention a table."
)


def _propose_pipeline_schema(args):
    """Rows from the tap's last successful test (the server answers
    `reuseLastTest` from its held preview, else it runs the capped test), then
    (structured destinations) a typed proposal from POST
    /api/v1/pipeline/propose-schema. A failed test is returned verbatim; a 404
    from propose-schema means an older server. An older server ignores
    `reuseLastTest` and always runs the test."""
    tap = args["tap"]
    destination = (args.get("destination") or "").strip().lower()
    raw = _call(
        "post",
        "/api/v1/tap/run",
        json={"name": tap, "mode": "test", "testLimit": _test_limit(args.get("limit")), "reuseLastTest": True},
    )
    try:
        test = json.loads(raw)
    except (json.JSONDecodeError, TypeError):
        return raw
    if not isinstance(test, dict) or test.get("status") != "success":
        return raw

    records = test.get("records")
    if not isinstance(records, list):
        records = []
    preview = records[:5]
    # Where the rows came from: the server's held last test, or a test it just ran.
    origin = {"rowsFrom": "last_test" if test.get("reused") is True else "new_test"}
    if test.get("testedAt"):
        origin["testedAt"] = test.get("testedAt")

    if destination in _VECTOR_DESTINATIONS or destination == "mongodb":
        out = {
            "status": "schema_proposal",
            "typeGrid": False,
            "tap": tap,
            "destination": destination,
            "preview": preview,
            "sampleRowCount": len(records),
        }
        if destination == "mongodb":
            out["next"] = _MONGODB_PREVIEW_NEXT
        else:
            out["next"] = _VECTOR_PREVIEW_NEXT
        out.update(origin)
        return json.dumps(out)

    rows = [r for r in records if isinstance(r, dict)]
    if not rows:
        return json.dumps({"error": (
            f"No schema was proposed for tap '{tap}' and nothing was shown to the user: its test returned no rows "
            "to infer column types from. Report this to the user as written; do not ask about column types and do "
            "not mention a table. Re-test the tap (test_tap), and call propose_pipeline_schema again once a test returns rows."
        )})
    body = {"records": rows}
    columns = test.get("columns")
    if isinstance(columns, list) and columns and all(isinstance(c, str) for c in columns):
        body["columns"] = columns

    url = f"{DATRIS_API_URL}/api/v1/pipeline/propose-schema"
    try:
        resp = requests.post(url, headers=_headers(), timeout=120, json=body)
    except requests.RequestException as e:
        return json.dumps({"error": f"propose-schema failed: {e}. {_PROPOSE_FAILED_NEXT}"})
    if resp.status_code == 404:
        return json.dumps({"error": "propose-schema is not available: Datris server too old for propose_pipeline_schema; use content_text on create_pipeline instead (header plus a few rows of the test output). No schema was proposed: do not ask about column types and do not mention a table."})
    try:
        proposal = json.loads(resp.text)
    except (json.JSONDecodeError, TypeError):
        return json.dumps({"error": f"propose-schema failed (HTTP {resp.status_code}): {resp.text[:500]} {_PROPOSE_FAILED_NEXT}"})
    if resp.status_code != 200 or not isinstance(proposal, dict):
        if isinstance(proposal, dict) and proposal.get("error"):
            return json.dumps({"error": f"{proposal['error']} {_PROPOSE_FAILED_NEXT}"})
        return json.dumps({"error": f"propose-schema failed (HTTP {resp.status_code}): {resp.text[:500]} {_PROPOSE_FAILED_NEXT}"})

    fields = []
    for f in proposal.get("fields") or []:
        if not isinstance(f, dict):
            continue
        fields.append({
            "name": f.get("name"),
            "type": f.get("type"),
            "samples": f.get("samples") or [],
            "stringReason": f.get("stringReason"),
            "note": f.get("note"),
        })
    out = {
        "status": "schema_proposal",
        "typeGrid": True,
        "tap": tap,
        "destination": destination,
        "sampleRowCount": proposal.get("sampleRowCount", len(rows)),
        "recordsTruncated": bool(test.get("recordsTruncated")),
        "fields": fields,
        "preview": preview,
        "next": _PROPOSE_SCHEMA_NEXT,
    }
    out.update(origin)
    return json.dumps(out)


def _test_limit(value) -> int:
    """Preview size for `test_tap`. Absent/null = the 20-record default; 0 (or a
    negative value) is the deliberate unlimited opt-out the server honours.

    A non-integer `limit` is an error, never a silent fall back to 20: an agent
    that sends `limit: "all"` meaning "full source" must hear about it instead of
    getting a 20-record preview it reports as the whole run. This mirrors the
    server's own TapAPIController.resolveTestLimit, which rejects the same input.
    """
    if value is None:
        return 20
    if isinstance(value, bool):
        raise ValueError(f"limit must be an integer, got {value!r}")
    try:
        return int(value)
    except (TypeError, ValueError):
        raise ValueError(f"limit must be an integer, got {value!r}")


def _save_warnings(body):
    """Advisory `warnings` from a POST /api/v1/pipeline body. An older server
    answers with an empty or non-JSON body; that yields no warnings."""
    try:
        parsed = json.loads(body) if body else None
    except (json.JSONDecodeError, TypeError, ValueError):
        return []
    if not isinstance(parsed, dict):
        return []
    warnings = parsed.get("warnings") or []
    return [w for w in warnings if isinstance(w, str)] if isinstance(warnings, list) else []


def _save_codegen_scripts(body):
    """`codegenScripts` from a POST /api/v1/pipeline body: per AI kind
    (dataQuality, transformation) whether its script is ready or pending. An
    older server sends none; that yields an empty list."""
    try:
        parsed = json.loads(body) if body else None
    except (json.JSONDecodeError, TypeError, ValueError):
        return []
    if not isinstance(parsed, dict):
        return []
    scripts = parsed.get("codegenScripts") or []
    return [e for e in scripts if isinstance(e, dict)] if isinstance(scripts, list) else []


def _save_failed(body):
    """Whether a POST /api/v1/pipeline body reports a failure. A JSON object
    carrying a `warnings` list is the success shape (200 + advisories), so it
    is never substring-checked: a hint may quote a host or name containing
    "error". Anything else keeps the legacy Exception/error substring check."""
    if not body:
        return False
    try:
        parsed = json.loads(body)
    except (json.JSONDecodeError, TypeError, ValueError):
        parsed = None
    if isinstance(parsed, dict) and isinstance(parsed.get("warnings"), list):
        return False
    return "Exception" in body or "error" in body.lower()


def _dispatch(name: str, args: dict) -> str:
    # --- Pipeline Management ---
    if name == "list_pipelines":
        result = _call("get", "/api/v1/pipelines")
        try:
            pipelines = json.loads(result)
            if not pipelines or (isinstance(pipelines, list) and len(pipelines) == 0):
                # Destination list is injected from resolved availability —
                # see the "INJECTION, NOT INSTRUCTION" block up top.
                db_dests = _structured_db_destinations_text(_available_structured_destinations())
                return json.dumps({"pipelines": [], "message": f"No pipelines exist. You MUST create a pipeline before you can ingest or query data. Call create_pipeline. If a tap will feed it, create and test the tap first, call propose_pipeline_schema, confirm the types with the user, then pass them as schema_fields. Without a tap (a file in hand, pasted rows), the fallback for structured destinations ({db_dests}) and objectstore (columnar files or an Iceberg table in MinIO or S3) is a tiny plain-text sample via content_text (header + 3-5 rows) + filename; for vector destinations (pgvector, qdrant, weaviate, milvus, chroma) pass only pipeline name + destination."})
            if isinstance(pipelines, list):
                # Summarize each pipeline to (name, destination kind, table/collection,
                # catalog). Returning the FULL nested config for every pipeline pushes
                # the response past ~20KB on chatty tenants and biases the agent toward
                # only "seeing" the first few entries — it has been observed declaring
                # a pipeline missing while its entry sat near the bottom of a long
                # list. The summary keeps every name on its own short row so a
                # substring scan for the user's keyword is reliable.
                summary = []
                for p in pipelines:
                    dest = p.get("destination") or {}
                    dest_kind = next(iter(dest.keys()), None) if isinstance(dest, dict) else None
                    target = None
                    if isinstance(dest, dict) and dest_kind and isinstance(dest.get(dest_kind), dict):
                        d = dest[dest_kind]
                        target = d.get("tableName") or d.get("collectionName") or d.get("topic") or d.get("bucket") or d.get("indexName")
                        # "database" is ambiguous — resolve the sub-type so the agent
                        # picks the matching query tool without a get_pipeline call.
                        if dest_kind == "database":
                            if d.get("useSnowflake"):
                                dest_kind = "snowflake"
                            elif d.get("useDatabricks"):
                                dest_kind = "databricks"
                            elif d.get("useSqlServer"):
                                dest_kind = "sqlserver"
                            elif d.get("useMongoDB"):
                                dest_kind = "mongodb"
                            elif d.get("usePostgres"):
                                dest_kind = "postgres"
                            target = target or d.get("table")
                    summary.append({
                        "name": p.get("name"),
                        "destination": dest_kind,
                        "target": target,
                        "catalog": p.get("catalog"),
                        "tags": p.get("tags"),
                        "version": p.get("version"),
                    })
                return json.dumps({"count": len(summary), "names": [s["name"] for s in summary], "pipelines": summary}, indent=2)
        except (json.JSONDecodeError, TypeError):
            pass
        return result

    elif name == "get_pipeline":
        return _call("get", "/api/v1/pipeline", params={"pipeline": args["pipeline"]})

    elif name == "create_pipeline":
        pipeline_name = args["pipeline"]
        table_name = args.get("table", pipeline_name)
        db_name = args.get("database", "datris")
        dest_type = args.get("destination", "")
        filename = args.get("filename", "")

        # Auto-detect destination if not specified
        if not dest_type:
            fn_lower = filename.lower()
            if fn_lower.endswith(".json"):
                dest_type = "mongodb"
            elif fn_lower.endswith(".xml"):
                dest_type = "postgres"
            elif fn_lower.endswith(".pdf") or fn_lower.endswith(".docx") or fn_lower.endswith(".txt"):
                dest_type = "pgvector"
            else:
                dest_type = "postgres"

        is_vector = dest_type in ("pgvector", "qdrant", "weaviate", "milvus", "chroma")
        is_objectstore = dest_type == "objectstore"

        # Confirmed column types from propose_pipeline_schema. Validated before
        # any HTTP call so a bad list never reaches /generate or the save.
        schema_fields = args.get("schema_fields")
        if schema_fields is not None:
            schema_fields, sf_err = _validate_schema_fields(schema_fields, args.get("delimiter") or ",")
            if sf_err:
                return json.dumps({"error": sf_err})
            if is_vector and schema_fields:
                return json.dumps({"error": "schema_fields does not apply to vector destinations (pgvector, qdrant, weaviate, milvus, chroma) — they have no column schema; omit it."})
            if str(dest_type).lower() == "mongodb" and schema_fields:
                return json.dumps({"error": "schema_fields does not apply to mongodb — MongoDB stores each record as a document as-is, so there are no column types. Omit schema_fields and pass a few of the tap's preview rows as JSON in content_text with a filename ending in .json. schema_fields is accepted for: " + ", ".join(_SCHEMA_FIELDS_DESTINATIONS) + "."})

        # Validate snowflake-specific params before doing any work.
        if dest_type == "snowflake":
            if not args.get("credentialsSecret"):
                return json.dumps({"error": "destination=snowflake requires 'credentialsSecret' — a Platform secret with fields account, user, and privateKey (or password). Discover candidates via list_platform_secrets; if none exists, ask the user to create one on Configuration → Secrets → Platform."})
            if not args.get("warehouse"):
                return json.dumps({"error": "destination=snowflake requires 'warehouse' — the Snowflake virtual warehouse that runs the load. Ask the user which warehouse to use."})
            if not args.get("database"):
                return json.dumps({"error": "destination=snowflake requires 'database' — there is no default Snowflake database. Ask the user which database to load into."})

        # Validate databricks-specific params before doing any work.
        if dest_type == "databricks":
            if not args.get("credentialsSecret"):
                return json.dumps({"error": "destination=databricks requires 'credentialsSecret' — a Platform secret with fields host, plus clientId/clientSecret (service-principal OAuth) or token (personal access token). Discover candidates via list_platform_secrets; if none exists, ask the user to create one on Configuration → Secrets → Platform."})
            if not args.get("warehouse") and _databricks_secret_has_warehouse(args["credentialsSecret"]) is False:
                return json.dumps({"error": f"destination=databricks needs a SQL warehouse: the Databricks secret '{args['credentialsSecret']}' has no 'warehouse' field, so pass 'warehouse' — the SQL warehouse ID (SQL Warehouses → Connection details, the trailing segment of the HTTP path), not the warehouse name. Ask the user which warehouse to use, or ask them to add a 'warehouse' field to the secret."})
            if not args.get("database"):
                return json.dumps({"error": "destination=databricks requires 'database' — the Unity Catalog name to load into. There is no default; ask the user."})

        # Validate sqlserver-specific params before doing any work.
        if dest_type == "sqlserver":
            if not args.get("credentialsSecret"):
                return json.dumps({"error": "destination=sqlserver requires 'credentialsSecret' — a Platform secret with field host plus the fields its authMethod needs (sql, the default: user and password). Discover candidates via list_platform_secrets; if none exists, ask the user to create one on Configuration → Secrets → Platform."})
            if not args.get("database"):
                return json.dumps({"error": "destination=sqlserver requires 'database' — the database on the user's SQL Server to load into. There is no default; ask the user."})

        # Validate objectstore-specific params before doing any work.
        if is_objectstore:
            if not args.get("prefix"):
                return json.dumps({"error": "destination=objectstore requires the 'prefix' parameter (key prefix under the bucket)"})
            provider = (args.get("provider") or "minio").lower()
            if provider not in ("minio", "s3"):
                return json.dumps({"error": "objectstore 'provider' must be 'minio' or 's3'"})
            if provider == "s3":
                if not args.get("bucket"):
                    return json.dumps({"error": "destination=objectstore with provider=s3 requires 'bucket' — there is no global default S3 bucket"})
                if args.get("endpoint") and args["endpoint"].lower().startswith("http://"):
                    return json.dumps({"error": "S3 'endpoint' must use https://"})

        if is_vector:
            # Vector destinations have no schema to detect — synthesize the config
            # directly and skip the /generate round-trip. Saves ~90K tokens of
            # base64'd sample content for typical PDF/DOCX uploads.
            file_ext = filename.rsplit(".", 1)[-1].lower() if "." in filename else "txt"
            config = {
                "name": pipeline_name,
                "source": {
                    "fileAttributes": {
                        "unstructuredAttributes": {"fileExtension": file_ext}
                    }
                }
            }
        else:
            # Structured destinations AND objectstore: send sample to /generate for
            # schema detection. ObjectStore is CSV-only at the validator level and
            # writes a typed columnar/Iceberg schema, so it needs the same schema-detection
            # round-trip as postgres/mongodb.
            # content_text lets the model write the sample as plain text; encoding
            # it here saves ~33% of the model's output tokens vs. emitting base64.
            content_b64 = args.get("content")
            if not content_b64 and args.get("content_text"):
                import base64
                content_b64 = base64.b64encode(args["content_text"].encode("utf-8")).decode("ascii")
            if not content_b64 and schema_fields:
                # Tap-fed pipeline: no sample needed. A header-only CSV built
                # from the confirmed names is all /generate reads
                # (AISchemaUtil.buildCsvConfigAllStrings uses the first line);
                # the confirmed types are applied to the result below.
                import base64
                delim = args.get("delimiter") or ","
                header_line = _csv_header_line([f["name"] for f in schema_fields], delim)
                content_b64 = base64.b64encode(header_line.encode("utf-8")).decode("ascii")
                if not filename.lower().endswith(".csv"):
                    filename = f"{pipeline_name}.csv"
            if not content_b64 or not filename:
                return json.dumps({"error": "content (base64) or content_text (plain), plus filename, are required for non-vector destinations (used for schema auto-detection). A header row plus 3-5 sample rows is enough."})
            gen_data = {"pipeline": pipeline_name, "allStrings": "true"}
            if args.get("delimiter"):
                gen_data["delimiter"] = args["delimiter"]
            header = args.get("header", True)
            gen_data["header"] = str(header).lower()
            gen_result = _upload_content("/api/v1/pipeline/generate", content_b64, filename, gen_data)
            try:
                config = json.loads(gen_result)
            except json.JSONDecodeError:
                return json.dumps({"error": "Failed to generate schema: " + gen_result})

        # Build destination
        dest = {}
        key_fields = args.get("keyFields") or None
        truncate = bool(args.get("truncate", False))
        if dest_type == "postgres":
            db_cfg = {"dbName": db_name, "schema": "public", "table": table_name, "usePostgres": True}
            if key_fields: db_cfg["keyFields"] = key_fields
            if truncate:   db_cfg["truncateBeforeWrite"] = True
            dest["database"] = db_cfg
        elif dest_type == "mongodb":
            db_cfg = {"dbName": db_name, "table": table_name, "useMongoDB": True}
            if key_fields: db_cfg["keyFields"] = key_fields
            if truncate:   db_cfg["truncateBeforeWrite"] = True
            dest["database"] = db_cfg
        elif dest_type == "snowflake":
            db_cfg = {
                "dbName": db_name,
                "schema": args.get("schema") or "PUBLIC",
                "table": table_name,
                "useSnowflake": True,
                "credentialsSecret": args["credentialsSecret"],
                "warehouse": args["warehouse"],
            }
            if args.get("role"): db_cfg["role"] = args["role"]
            if key_fields: db_cfg["keyFields"] = key_fields
            if truncate:   db_cfg["truncateBeforeWrite"] = True
            dest["database"] = db_cfg
        elif dest_type == "databricks":
            db_cfg = {
                "dbName": db_name,
                "schema": args.get("schema") or "default",
                "table": table_name,
                "useDatabricks": True,
                "credentialsSecret": args["credentialsSecret"],
            }
            # Omitted → the server resolves it from the secret's 'warehouse' field.
            if args.get("warehouse"): db_cfg["warehouse"] = args["warehouse"]
            if key_fields: db_cfg["keyFields"] = key_fields
            if truncate:   db_cfg["truncateBeforeWrite"] = True
            dest["database"] = db_cfg
        elif dest_type == "sqlserver":
            db_cfg = {
                "dbName": db_name,
                "schema": args.get("schema") or "dbo",
                "table": table_name,
                "useSqlServer": True,
                "credentialsSecret": args["credentialsSecret"],
            }
            if key_fields: db_cfg["keyFields"] = key_fields
            if truncate:   db_cfg["truncateBeforeWrite"] = True
            dest["database"] = db_cfg
        elif dest_type == "qdrant":
            dest["qdrant"] = {"collectionName": table_name, "embeddingSecretName": "oss/embedding", "qdrantSecretName": "oss/qdrant", "chunking": {"strategy": "recursive", "chunkSize": 500, "chunkOverlap": 50}}
        elif dest_type == "weaviate":
            dest["weaviate"] = {"className": table_name, "embeddingSecretName": "oss/embedding", "weaviateSecretName": "oss/weaviate", "chunking": {"strategy": "recursive", "chunkSize": 500, "chunkOverlap": 50}}
        elif dest_type == "milvus":
            dest["milvus"] = {"collectionName": table_name, "embeddingSecretName": "oss/embedding", "milvusSecretName": "oss/milvus", "chunking": {"strategy": "recursive", "chunkSize": 500, "chunkOverlap": 50}}
        elif dest_type == "chroma":
            dest["chroma"] = {"collectionName": table_name, "embeddingSecretName": "oss/embedding", "chromaSecretName": "oss/chroma", "chunking": {"strategy": "recursive", "chunkSize": 500, "chunkOverlap": 50}}
        elif dest_type == "pgvector":
            dest["pgvector"] = {"tableName": table_name, "schemaName": "public", "embeddingSecretName": "oss/embedding", "postgresSecretName": "oss/pgvector", "chunking": {"strategy": "recursive", "chunkSize": 500, "chunkOverlap": 50}}
        elif dest_type == "objectstore":
            provider = (args.get("provider") or "minio").lower()
            obj_cfg = {
                "prefixKey": args["prefix"],
                "fileFormat": (args.get("fileFormat") or "parquet").strip().lower(),
                "writeMode": (args.get("writeMode") or "append").strip().lower(),
                "deleteBeforeWrite": bool(args.get("deleteBeforeWrite", False)),
                "provider": provider,
            }
            if args.get("bucket"):
                obj_cfg["destinationBucketOverride"] = args["bucket"]
            if args.get("partitionBy"):
                obj_cfg["partitionBy"] = args["partitionBy"]
            # The validator rejects objectStore.keyFields unless the write is an
            # Iceberg merge, so drop it otherwise instead of failing the save.
            if key_fields and obj_cfg["fileFormat"] == "iceberg" and obj_cfg["writeMode"] == "merge":
                obj_cfg["keyFields"] = key_fields
            if provider == "s3":
                if args.get("endpoint"):
                    obj_cfg["endpoint"] = args["endpoint"]
                if args.get("credentialsSecret"):
                    obj_cfg["credentialsSecret"] = args["credentialsSecret"]
            dest["objectStore"] = obj_cfg
        elif dest_type == "scratch":
            # Nothing is landed: the rows ride back on the status rollup and
            # /api/v1/pipeline/result. table / database / keyFields don't apply.
            dest["scratch"] = {}
        else:
            dest["database"] = {"dbName": db_name, "schema": "public", "table": table_name, "usePostgres": True}

        config["destination"] = dest

        # Step 1b: apply the confirmed types from schema_fields to the
        # generated fields (case-insensitive; the generated spelling is kept).
        # An unknown name is an error and nothing is posted.
        if schema_fields:
            fields = ((config.get("source") or {}).get("schemaProperties") or {}).get("fields")
            if not isinstance(fields, list) or not fields:
                return json.dumps({"error": "schema_fields needs a structured source schema; the generated config has no schema fields"})
            by_name = {}
            for f in fields:
                if isinstance(f, dict) and isinstance(f.get("name"), str):
                    by_name.setdefault(f["name"].lower(), f)
            unknown = [sf["name"] for sf in schema_fields if sf["name"].lower() not in by_name]
            if unknown:
                known = [f.get("name") for f in fields if isinstance(f, dict)]
                return json.dumps({"error": "schema_fields names a column the schema does not have: " + ", ".join(unknown) + ". Schema fields: " + ", ".join(str(n) for n in known)})
            for sf in schema_fields:
                by_name[sf["name"].lower()]["type"] = sf["type"]

        # Step 2a: Optional field protection. Each policy is set verbatim as
        # `protect` on the schema field whose name matches case-insensitively;
        # an unmatched name is an error and nothing is posted. A JSON source's
        # schema is the single `_json` field, so there an unmatched name is a
        # top-level key and gets its own entry beside `_json`.
        protect = args.get("protect")
        if protect:
            if not isinstance(protect, dict) or not all(isinstance(v, dict) for v in protect.values()):
                return json.dumps({"error": "protect must be an object mapping field name to a policy object such as {\"method\": \"hmac\"}"})
            source = config.get("source") or {}
            fields = (source.get("schemaProperties") or {}).get("fields")
            is_json = "jsonAttributes" in (source.get("fileAttributes") or {})
            if not isinstance(fields, list) or not fields:
                return json.dumps({"error": "protect needs a structured source schema; this destination has no schema fields to protect: " + ", ".join(protect)})
            by_name = {}
            for f in fields:
                if isinstance(f, dict) and isinstance(f.get("name"), str):
                    by_name.setdefault(f["name"].lower(), f)
            reserved = [n for n in protect if n.lower() in ("_json", "_xml")]
            if reserved:
                return json.dumps({"error": "protect names top-level keys, not the `_json` document field: " + ", ".join(reserved)})
            unknown = [n for n in protect if n.lower() not in by_name]
            if unknown and not is_json:
                known = ", ".join(f.get("name") for f in fields if isinstance(f, dict))
                return json.dumps({"error": "protect names field(s) not in the detected schema: " + ", ".join(unknown) + ". Schema fields: " + known})
            for n, policy in protect.items():
                f = by_name.get(n.lower())
                if f is None:
                    f = {"name": n, "type": "string"}
                    fields.append(f)
                    by_name[n.lower()] = f
                f["protect"] = policy

        # Step 2a': Optional enforced preset. protect_exempt only with a preset;
        # the server checks coverage and refuses a save naming the field.
        protect_preset = args.get("protect_preset")
        protect_exempt = args.get("protect_exempt")
        if isinstance(protect_exempt, str):
            # The MCP tab's playground sends array params as text.
            text = protect_exempt.strip()
            try:
                protect_exempt = json.loads(text) if text.startswith("[") else [n.strip() for n in text.split(",") if n.strip()]
            except ValueError:
                return json.dumps({"error": "protect_exempt must be an array of field names"})
        if protect_exempt and not protect_preset:
            return json.dumps({"error": "protect_exempt needs protect_preset"})
        if protect_preset:
            if protect_exempt is not None and (not isinstance(protect_exempt, list)
                                               or not all(isinstance(n, str) for n in protect_exempt)):
                return json.dumps({"error": "protect_exempt must be an array of field names"})
            # Strip once, then validate and store the same names.
            protect_exempt = [n.strip() for n in (protect_exempt or []) if n.strip()]
            if protect_exempt:
                schema_fields = ((config.get("source") or {}).get("schemaProperties") or {}).get("fields") or []
                known_names = [f.get("name") for f in schema_fields if isinstance(f, dict) and isinstance(f.get("name"), str)]
                lower = {n.lower() for n in known_names}
                unknown_ex = [n for n in protect_exempt if n.lower() not in lower]
                if unknown_ex:
                    return json.dumps({"error": "protect_exempt names field(s) not in the detected schema: "
                                       + ", ".join(unknown_ex) + ". Schema fields: " + ", ".join(known_names)})
            config["protection"] = {"preset": protect_preset, "presetExempt": protect_exempt}

        # Step 2b: Add optional CodeGen data quality rule
        on_failure = args.get("codegen_rule_on_failure")
        if on_failure not in (None, "error", "warn"):
            return json.dumps({"error": "codegen_rule_on_failure must be \"error\" or \"warn\""})
        if args.get("codegen_rule"):
            config["dataQuality"] = {"aiRule": {"instruction": args["codegen_rule"],
                                                "onFailureIsError": on_failure != "warn"}}

        # Step 2c: Add optional CodeGen transformation
        if args.get("codegen_transform"):
            config["transformation"] = {"aiTransformation": {"instruction": args["codegen_transform"]}}

        # Step 2d: Add optional catalog grouping label
        if args.get("catalog"):
            config["catalog"] = args["catalog"]
        # Step 2e: Source-of-authority declaration (only when explicitly given)
        if "authoritative" in args and args["authoritative"] is not None:
            config["authoritative"] = bool(args["authoritative"])
        # Step 2f: Unity Catalog opt-in (key absent unless true). Databricks
        # takes {"enabled": true}; an objectstore Iceberg table is registered
        # in Unity Catalog and needs the secret + UC catalog (schema optional).
        if args.get("unity_catalog") is True:
            if dest_type == "objectstore":
                uc = {"enabled": True}
                if args.get("unity_catalog_secret"):
                    uc["credentialsSecret"] = args["unity_catalog_secret"]
                if args.get("unity_catalog_catalog"):
                    uc["catalog"] = args["unity_catalog_catalog"]
                if args.get("unity_catalog_schema"):
                    uc["schema"] = args["unity_catalog_schema"]
                if args.get("unity_catalog_mode"):
                    uc["catalogMode"] = args["unity_catalog_mode"]
                config["unityCatalog"] = uc
            else:
                config["unityCatalog"] = {"enabled": True}

        # Step 3: Register the pipeline
        create_result = _call("post", "/api/v1/pipeline", json=config)

        # Check if registration failed
        if _save_failed(create_result):
            return json.dumps({"error": "Failed to register pipeline: " + create_result[:500]})

        # Verify the pipeline was actually created by reading it back
        verify = _call("get", "/api/v1/pipeline", params={"pipeline": pipeline_name})
        if verify and "not configured" in verify.lower():
            return json.dumps({"error": "Pipeline registration failed silently. Generated config may be invalid.", "config": str(config)[:500]})

        actual_name = config.get("name", pipeline_name)
        response = {"status": "Pipeline created", "pipeline": actual_name, "destination": dest_type, "table": table_name}
        warnings = _save_warnings(create_result)
        if warnings:
            response["warnings"] = warnings
        codegen_scripts = _save_codegen_scripts(create_result)
        if codegen_scripts:
            response["codegenScripts"] = codegen_scripts
        if dest_type in ("pgvector", "qdrant", "weaviate", "milvus", "chroma"):
            response["nextStep"] = (
                "Vector destination — call upload_data ONCE with the entire document content. "
                "The server chunks it server-side (chunkSize 500, overlap 50) and embeds each chunk."
            )
        return json.dumps(response)

    elif name == "delete_pipeline":
        params = {"pipeline": args["pipeline"]}
        if args.get("keep_data", False) and args.get("keep_config", False):
            return json.dumps({"error": "keep_data and keep_config cannot both be true: "
                                        "keep_data deletes only the config, keep_config deletes only the data. "
                                        "Nothing was deleted."})
        if args.get("keep_data", False):
            # Keep-data mode: delete the config, leave the destination data
            # (the server lists it in `kept`; a vector destination is refused).
            params["deleteData"] = "false"
        elif args.get("keep_config", False):
            # Reset mode: wipe destination data but keep the pipeline config.
            params["deleteConfig"] = "false"
            params["deleteData"] = "true"
        return _call("delete", "/api/v1/pipeline", params=params)

    elif name == "upload_data":
        data = {"pipeline": args["pipeline"]}
        result = _upload_content("/api/v1/pipeline/upload", args["content"], args["filename"], data)
        token = result.strip() if result else ""
        if token and not token.startswith("{"):
            return json.dumps({"pipelineToken": token, "message": "Upload successful. Pass this pipelineToken to get_job_status and poll until rollup.allDone is true. An answer with no jobs (`rollup.jobs` empty) means the token has no runs available to you, so stop polling and report that."})
        return result

    elif name == "get_job_status":
        # Token queries opt into the rollup shape ({rollup, events}) so callers
        # have a single boolean (rollup.allDone) and aggregate status to poll on
        # instead of having to replay begin/info/end/error rules over raw events.
        # Name queries hit the paginated summary path, which already carries a
        # status field per row.
        params = {}
        if args.get("pipeline_token"):
            params["pipelinetoken"] = args["pipeline_token"]
            params["withrollup"] = "true"
        if args.get("pipeline_name"):
            params["pipelinename"] = args["pipeline_name"]
        if args.get("page"):
            params["page"] = args["page"]
        return _strip_event_detail(_call("get", "/api/v1/pipeline/status", params=params))

    elif name == "kill_job":
        payload = {"pipelineToken": args["pipeline_token"]}
        return _call("post", "/api/v1/job/kill", json=payload)

    elif name == "profile_data":
        data = {}
        if args.get("delimiter"):
            data["delimiter"] = args["delimiter"]
        if args.get("header") is not None:
            data["header"] = str(args["header"]).lower()
        if args.get("sample_size"):
            data["sampleSize"] = str(args["sample_size"])
        return _upload_content("/api/v1/pipeline/profile", args["content"], args["filename"], data)

    elif name == "get_dest_types":
        return _call("get", "/api/v1/pipeline/dest-types", params={"pipeline": args["pipeline"]})

    elif name == "suggest_field_protection":
        pipeline = args.get("pipeline")
        fields = args.get("fields")
        if isinstance(fields, str) and fields.strip():
            # The MCP tab's playground sends array params as text.
            try:
                fields = json.loads(fields)
            except ValueError:
                fields = None
        if isinstance(pipeline, str) and pipeline.strip():
            body = {"pipeline": pipeline.strip()}
        elif isinstance(fields, list) and fields:
            body = {"fields": fields}
        else:
            return json.dumps({"error": "suggest_field_protection needs either 'pipeline' (a pipeline name) or 'fields' (an array of {name, type})"})
        preset = args.get("preset")
        if isinstance(preset, str) and preset.strip():
            raw = _call("post", "/api/v1/pipeline/protect/preset", json={"preset": preset.strip(), **body})
            return _render_protect_preset(raw)
        raw = _call("post", "/api/v1/pipeline/protect/suggest", json=body)
        return _render_protect_suggestions(raw)

    elif name == "apply_dest_types":
        return _call("post", "/api/v1/pipeline/dest-types",
                     json={"pipeline": args["pipeline"], "fields": args["fields"]})

    elif name == "get_version":
        raw = _call("get", "/api/v1/version")
        try:
            data = json.loads(raw)
            if isinstance(data, dict):
                data["mcpServerVersion"] = _mcp_server_version()
                return json.dumps(data)
        except (json.JSONDecodeError, TypeError):
            pass
        return raw

    elif name == "run_doctor":
        params = {"mcp": _mcp_server_version()}
        if args.get("include_ai_probes"):
            params["probes"] = "ai"
        if args.get("mode") in ("quick", "full"):
            params["mode"] = args["mode"]
        return _call("get", "/api/v1/doctor", params=params)

    elif name == "check_service_health":
        return _call("get", "/api/v1/health/services")

    # --- Vector Database Search (via REST API) ---
    elif name == "search_qdrant":
        payload = {"query": args["query"]}
        if args.get("collection"):
            payload["collection"] = args["collection"]
        if args.get("top_k"):
            payload["topK"] = args["top_k"]
        return _call("post", "/api/v1/search/qdrant", json=payload)

    elif name == "search_weaviate":
        payload = {"query": args["query"]}
        if args.get("class_name"):
            payload["className"] = args["class_name"]
        if args.get("top_k"):
            payload["topK"] = args["top_k"]
        return _call("post", "/api/v1/search/weaviate", json=payload)

    elif name == "search_milvus":
        payload = {"query": args["query"]}
        if args.get("collection"):
            payload["collection"] = args["collection"]
        if args.get("top_k"):
            payload["topK"] = args["top_k"]
        return _call("post", "/api/v1/search/milvus", json=payload)

    elif name == "search_pgvector":
        payload = {"query": args["query"]}
        if args.get("table"):
            payload["table"] = args["table"]
        if args.get("schema"):
            payload["schema"] = args["schema"]
        if args.get("top_k"):
            payload["topK"] = args["top_k"]
        return _call("post", "/api/v1/search/pgvector", json=payload)

    elif name == "search_chroma":
        payload = {"query": args["query"]}
        if args.get("collection"):
            payload["collection"] = args["collection"]
        if args.get("top_k"):
            payload["topK"] = args["top_k"]
        return _call("post", "/api/v1/search/chroma", json=payload)

    # --- Database Queries (via REST API) ---
    elif name == "query_objectstore":
        payload = {"pipeline": args["pipeline"]}
        if args.get("limit") is not None:
            payload["limit"] = args["limit"]
        return _call("post", "/api/v1/query/objectstore", json=payload)

    elif name == "query_postgres":
        payload = {"sql": args["sql"]}
        if args.get("limit"):
            payload["limit"] = args["limit"]
        return _call("post", "/api/v1/query/postgres", json=payload)

    elif name == "query_snowflake":
        payload = {"pipeline": args["pipeline"]}
        if args.get("sql"):
            payload["sql"] = args["sql"]
        if args.get("limit") is not None:
            payload["limit"] = args["limit"]
        return _call("post", "/api/v1/query/snowflake", json=payload)

    elif name == "query_sqlserver":
        payload = {"pipeline": args["pipeline"]}
        if args.get("sql"):
            payload["sql"] = args["sql"]
        if args.get("limit") is not None:
            payload["limit"] = args["limit"]
        return _call("post", "/api/v1/query/sqlserver", json=payload)

    elif name == "query_databricks":
        payload = {"pipeline": args["pipeline"]}
        if args.get("sql"):
            payload["sql"] = args["sql"]
        if args.get("limit") is not None:
            payload["limit"] = args["limit"]
        return _call("post", "/api/v1/query/databricks", json=payload)

    elif name == "query_mongodb":
        payload = {"collection": args["collection"]}
        if args.get("filter"):
            payload["filter"] = args["filter"]
        if args.get("projection"):
            payload["projection"] = args["projection"]
        if args.get("limit"):
            payload["limit"] = args["limit"]
        return _call("post", "/api/v1/query/mongodb", json=payload)

    elif name == "query_natural":
        payload = {"question": args["question"], "table": args["table"]}
        if args.get("schema"):
            payload["schema"] = args["schema"]
        if args.get("database"):
            payload["database"] = args["database"]
        if args.get("limit"):
            payload["limit"] = args["limit"]
        return _call("post", "/api/v1/query/natural", json=payload)

    # --- Metadata Discovery (via REST API) ---
    elif name == "list_postgres_databases":
        return _call("get", "/api/v1/metadata/postgres/databases")

    elif name == "list_postgres_schemas":
        params = {}
        if args.get("database"):
            params["database"] = args["database"]
        return _call("get", "/api/v1/metadata/postgres/schemas", params=params)

    elif name == "list_postgres_tables":
        params = {}
        if args.get("database"):
            params["database"] = args["database"]
        if args.get("schema"):
            params["schema"] = args["schema"]
        if args.get("vector_only") is not None:
            params["vectorOnly"] = str(args["vector_only"]).lower()
        return _call("get", "/api/v1/metadata/postgres/tables", params=params)

    elif name == "list_postgres_columns":
        params = {"table": args["table"]}
        if args.get("database"):
            params["database"] = args["database"]
        if args.get("schema"):
            params["schema"] = args["schema"]
        return _call("get", "/api/v1/metadata/postgres/columns", params=params)

    elif name == "list_mongodb_databases":
        return _call("get", "/api/v1/metadata/mongodb/databases")

    elif name == "list_mongodb_collections":
        params = {}
        if args.get("database"):
            params["database"] = args["database"]
        return _call("get", "/api/v1/metadata/mongodb/collections", params=params)

    # --- Vector Store Metadata ---
    elif name == "list_qdrant_collections":
        return _call("get", "/api/v1/metadata/qdrant/collections")

    elif name == "list_weaviate_classes":
        return _call("get", "/api/v1/metadata/weaviate/classes")

    elif name == "list_milvus_collections":
        return _call("get", "/api/v1/metadata/milvus/collections")

    elif name == "list_chroma_collections":
        return _call("get", "/api/v1/metadata/chroma/collections")

    elif name == "list_pgvector_collections":
        return _call("get", "/api/v1/metadata/postgres/tables", params={"vectorOnly": "true"})

    # --- AI ---
    elif name == "ai_answer":
        payload = {"query": args["query"], "context": args["context"]}
        if args.get("sources"):
            payload["sources"] = args["sources"]
        return _call("post", "/api/v1/ai/answer", json=payload)

    # --- Config ---
    elif name == "upload_config":
        data = {"type": args["type"]}
        return _upload_content("/api/v1/config/upload", args["content"], args["filename"], data)

    # --- Secrets ---
    elif name == "update_secret":
        allowed = {"anthropic", "openai", "azure", "grok", "ollama", "embedding"}
        secret_name = args["name"]
        if secret_name not in allowed:
            return json.dumps({"error": f"Only these secrets can be updated: {', '.join(sorted(allowed))}"})
        return _call("put", f"/api/v1/secrets/{secret_name}", json=args["fields"])

    elif name == "list_tap_secrets":
        # GET /api/v1/secrets?type=tap returns the names of all secrets tagged _type=tap.
        # No values are returned — name discovery only.
        return _call("get", "/api/v1/secrets", params={"type": "tap"})

    elif name == "get_tap_secret_fields":
        secret_name = args["name"]
        try:
            data = json.loads(_call("get", f"/api/v1/secrets/{secret_name}"))
        except (json.JSONDecodeError, TypeError):
            return json.dumps({"error": f"Could not look up secret '{secret_name}'."})
        if not isinstance(data, dict) or "error" in data:
            return json.dumps({"error": f"Secret '{secret_name}' not found."})
        fields = data.get("fields") or {}
        # Strip the _type marker — it's a platform tag, not a user-facing field. Return
        # NAMES ONLY (no values) so the agent never sees secret material.
        field_names = [k for k in fields.keys() if k != "_type"]
        return json.dumps({"name": secret_name, "fieldNames": field_names, "_type": fields.get("_type")})

    elif name == "list_platform_secrets":
        # Server-side filter for secrets NOT tagged _type=tap (the UI's Platform tab).
        # These are human-owned (destination credentials, infrastructure connections).
        # Names only — no values, no field shape; use get_platform_secret_fields next.
        return _call("get", "/api/v1/secrets", params={"type": "platform"})

    elif name == "get_platform_secret_fields":
        secret_name = args["name"]
        try:
            data = json.loads(_call("get", f"/api/v1/secrets/{secret_name}"))
        except (json.JSONDecodeError, TypeError):
            return json.dumps({"error": f"Could not look up secret '{secret_name}'."})
        if not isinstance(data, dict) or "error" in data:
            return json.dumps({"error": f"Secret '{secret_name}' not found."})
        fields = data.get("fields") or {}
        # Refuse tap-tagged secrets — agent should use get_tap_secret_fields for those.
        if fields.get("_type") == "tap":
            return json.dumps({"error": f"Secret '{secret_name}' is a tap secret (_type=tap). Use get_tap_secret_fields instead."})
        # Strip the _type marker and the createdByKeyLabel bookkeeping field — return
        # only the user-meaningful field NAMES (no values). The agent never sees secret material.
        field_names = [k for k in fields.keys() if k not in ("_type", "createdByKeyLabel")]
        return json.dumps({"name": secret_name, "fieldNames": field_names, "_type": fields.get("_type")})

    elif name == "create_tap_secret":
        reserved = {"anthropic", "openai", "azure", "grok", "ollama", "embedding", "ai-primary", "codegen"}
        secret_name = args["name"]
        if secret_name in reserved:
            return json.dumps({"error": f"'{secret_name}' is a reserved AI-provider slot. Use update_secret for those, or pick a different name for your tap secret."})
        overwrite = args.get("overwrite", False)
        existing_fields = None
        try:
            existing_data = json.loads(_call("get", f"/api/v1/secrets/{secret_name}"))
            if isinstance(existing_data, dict) and "error" not in existing_data:
                existing_fields = existing_data.get("fields") or {}
        except (json.JSONDecodeError, TypeError):
            existing_fields = None
        if existing_fields is not None:
            if not overwrite:
                return json.dumps({"error": f"Secret '{secret_name}' already exists. Pass overwrite=true to replace it (confirm with the user first)."})
            if existing_fields.get("_type") != "tap":
                return json.dumps({"error": f"Secret '{secret_name}' is not a tap secret and was not created by an agent. Agents can only modify tap secrets — have the user update this one in the Secrets tab."})
        fields = dict(args["fields"])
        fields.setdefault("_type", "tap")
        return _call("put", f"/api/v1/secrets/{secret_name}", json=fields)

    elif name == "delete_tap_secret":
        secret_name = args["name"]
        try:
            existing_data = json.loads(_call("get", f"/api/v1/secrets/{secret_name}"))
        except (json.JSONDecodeError, TypeError):
            return json.dumps({"error": f"Could not look up secret '{secret_name}'."})
        if not isinstance(existing_data, dict) or "error" in existing_data:
            return json.dumps({"error": f"Secret '{secret_name}' not found."})
        existing_fields = existing_data.get("fields") or {}
        if existing_fields.get("_type") != "tap":
            return json.dumps({"error": f"Secret '{secret_name}' is not a tap secret. Agents can only delete tap secrets."})
        return _call("delete", f"/api/v1/secrets/{secret_name}")

    # --- Taps ---
    elif name == "create_tap":
        tap_name = args["name"]
        instruction = args.get("instruction")
        script = args.get("script")
        target_pipeline = args.get("target_pipeline")
        cron_expression = args.get("cron_expression")
        secret_name = args.get("secret_name")
        tap_type = args.get("tap_type", "structured")
        caller_packages = args.get("packages")
        kind = args.get("kind")
        endpoint_url = args.get("endpoint_url")

        # HTTP taps: user-hosted endpoint, no code on the platform. The whole
        # script lane (AI generation included) does not apply.
        if endpoint_url and kind != "http":
            return json.dumps({"error": "endpoint_url is only valid with kind 'http'."})
        if kind == "http":
            if instruction:
                return json.dumps({"error": (
                    "AI script generation does not apply to HTTP taps — the tap's code is a "
                    "service you host, in any language. Drop `instruction` and pass `endpoint_url`, "
                    "or omit `kind` to create an AI-generated Python tap instead."
                )})
            if script or caller_packages:
                return json.dumps({"error": (
                    "HTTP taps run no code on the platform, so `script` and `packages` do not apply. "
                    "Pass `endpoint_url` only, or omit `kind` to create a Python tap."
                )})
            if not endpoint_url:
                return json.dumps({"error": "endpoint_url is required for kind 'http'."})
            tap_config = {
                "name": tap_name,
                "enabled": True,
                "tapType": tap_type,
                "scriptKind": "http",
                "endpointUrl": endpoint_url,
            }
            if target_pipeline:
                tap_config["targetPipeline"] = target_pipeline
            if cron_expression:
                tap_config["cronExpression"] = cron_expression
            if secret_name:
                tap_config["secretName"] = secret_name
            if args.get("source"):
                tap_config["source"] = str(args["source"]).strip()
            if args.get("depends_on") is not None:
                tap_config["dependsOn"] = _depends_on_list(args["depends_on"])
            save_result = _call("post", "/api/v1/tap", json=tap_config)
            try:
                saved = json.loads(save_result)
                if "error" in saved:
                    return save_result
                return json.dumps({"message": f"HTTP tap '{tap_name}' created successfully", "tap": saved})
            except (json.JSONDecodeError, TypeError):
                return json.dumps({"message": f"HTTP tap '{tap_name}' created"})

        # Regenerating over an existing HTTP tap with `instruction` would silently
        # convert it to a Python tap — refuse; converting is an explicit `script`
        # (or UI) act, and codegen never applies to HTTP taps.
        if instruction and not script:
            try:
                existing = json.loads(_call("get", f"/api/v1/tap?name={tap_name}"))
                if isinstance(existing, dict) and (existing.get("scriptKind") or "").lower() == "http":
                    return json.dumps({"error": (
                        f"Tap '{tap_name}' is an HTTP tap (a user-hosted endpoint) — AI script "
                        "generation and the other codegen actions do not apply to it. Update its "
                        "endpoint_url via update_tap, or supply an explicit `script` to convert "
                        "it to a Python tap."
                    )})
            except (json.JSONDecodeError, TypeError):
                pass  # tap doesn't exist yet — normal create path

        script_path = None
        script_storage = None
        script_repo_path = None
        script_commit_sha = None
        generated_with = None  # {provider, model} of the CodeGen config that wrote the script
        packages = caller_packages

        # Mode 1: User-provided script — store directly. The server resolves the
        # storage backend (built-in object store, or the tenant's code repository
        # when one is configured); carry whichever reference it reports into the
        # tap config below or the saved tap would have no script pointer.
        if script:
            store_result = _call("post", "/api/v1/tap/script", json={"tapName": tap_name, "script": script})
            try:
                store_data = json.loads(store_result)
                if "error" in store_data:
                    return store_result
                script_path = store_data.get("scriptPath")
                script_storage = store_data.get("storage")
                script_repo_path = store_data.get("scriptRepoPath")
                script_commit_sha = store_data.get("scriptCommitSha")
            except (json.JSONDecodeError, TypeError):
                return json.dumps({"error": f"Script storage failed: {store_result[:200]}"})

        # Mode 2: AI-generated script from instruction
        elif instruction:
            gen_payload = {"description": instruction, "tapName": tap_name, "tapType": tap_type}
            if secret_name:
                gen_payload["secretName"] = secret_name
            # AI generation: opus-class models routinely need >5 minutes for a
            # large tap script, so this call gets triple the default budget.
            gen_result = _call("post", "/api/v1/tap/generate", json=gen_payload, timeout=900)
            try:
                gen_data = json.loads(gen_result)
                if "error" in gen_data:
                    return gen_result
                script_path = gen_data.get("scriptPath")
                if caller_packages is None:
                    packages = gen_data.get("packages")
                # Newer servers report the CodeGen provider/model that wrote the
                # script; older servers omit them, so carry nothing then.
                if gen_data.get("provider") and gen_data.get("model"):
                    generated_with = {"provider": gen_data["provider"], "model": gen_data["model"]}
            except (json.JSONDecodeError, TypeError):
                return json.dumps({"error": f"Script generation failed: {gen_result[:200]}"})

            # /tap/generate always writes to built-in storage. When the tenant
            # has a code repository enabled, the generated script is final (not
            # a wizard iteration), so re-store it through /tap/script — which
            # resolves to the repository — and carry that reference instead.
            gen_script = gen_data.get("script")
            if gen_script:
                try:
                    repo_cfg = json.loads(_call("get", "/api/v1/code-repo"))
                except (json.JSONDecodeError, TypeError):
                    repo_cfg = {}
                if repo_cfg.get("enabled") and repo_cfg.get("repo"):
                    store_result = _call("post", "/api/v1/tap/script", json={"tapName": tap_name, "script": gen_script})
                    try:
                        store_data = json.loads(store_result)
                        if "cannot be scheduled" in str(store_data.get("error", "")):
                            # Test-before-cron gate: the tap is scheduled and these
                            # are new bytes. Never fall back to the built-in copy —
                            # that would silently convert a scheduled repo tap into
                            # an unscheduled MinIO tap. Hand the remedy to the agent.
                            return store_result
                        if "error" not in store_data:
                            script_path = store_data.get("scriptPath")
                            script_storage = store_data.get("storage")
                            script_repo_path = store_data.get("scriptRepoPath")
                            script_commit_sha = store_data.get("scriptCommitSha")
                    except (json.JSONDecodeError, TypeError):
                        pass  # fall back to the built-in copy from /tap/generate

        # Mode 3: No script — config only (script added later)

        # Save the tap config
        tap_config = {
            "name": tap_name,
            "enabled": True,
            "tapType": tap_type,
        }
        if instruction:
            tap_config["description"] = instruction
        if script_path:
            tap_config["scriptPath"] = script_path
        if script_storage:
            tap_config["scriptStorage"] = script_storage
        if script_repo_path:
            tap_config["scriptRepoPath"] = script_repo_path
        if script_commit_sha:
            tap_config["scriptCommitSha"] = script_commit_sha
        if packages:
            tap_config["packages"] = packages
        if target_pipeline:
            tap_config["targetPipeline"] = target_pipeline
        if cron_expression:
            tap_config["cronExpression"] = cron_expression
        if secret_name:
            tap_config["secretName"] = secret_name
        if args.get("source"):
            tap_config["source"] = str(args["source"]).strip()
        if args.get("depends_on") is not None:
            tap_config["dependsOn"] = _depends_on_list(args["depends_on"])

        save_result = _call("post", "/api/v1/tap", json=tap_config)
        try:
            saved = json.loads(save_result)
            if "error" in saved:
                return save_result
            created = {"message": f"Tap '{tap_name}' created successfully", "tap": saved}
            if generated_with:
                created["generatedWith"] = generated_with
            return json.dumps(created)
        except (json.JSONDecodeError, TypeError):
            return json.dumps({"message": f"Tap '{tap_name}' created"})

    elif name == "list_taps":
        result = _call("get", "/api/v1/taps")
        try:
            taps = json.loads(result)
            if isinstance(taps, list):
                summary = []
                for t in taps:
                    summary.append({
                        "name": t.get("name"),
                        "description": t.get("description"),
                        "tapType": t.get("tapType") or "structured",
                        "kind": "http" if (t.get("scriptKind") or "").lower() == "http" else "python",
                        "endpointUrl": t.get("endpointUrl"),
                        "targetPipeline": t.get("targetPipeline"),
                        "cronExpression": t.get("cronExpression"),
                        "enabled": t.get("enabled"),
                        "lastRunStatus": t.get("lastRunStatus"),
                        "lastRunTime": t.get("lastRunTime"),
                        "lastRunRecordCount": t.get("lastRunRecordCount"),
                        "lastTestRunStatus": t.get("lastTestRunStatus"),
                        "lastTestRunTime": t.get("lastTestRunTime"),
                        "lastTestRunRecordCount": t.get("lastTestRunRecordCount"),
                        "version": t.get("version"),
                    })
                # Flat names array at the top — see comment on list_pipelines above.
                # A 15-tap response that buries the user's tap at the bottom of a
                # nested-config blob has been observed slipping past the model's scan.
                return json.dumps({"count": len(summary), "names": [s["name"] for s in summary], "taps": summary}, indent=2)
        except (json.JSONDecodeError, TypeError):
            pass
        return result

    elif name == "run_tap":
        payload = {"name": args["name"], "mode": "run"}
        if "params" in args and args["params"]:
            payload["params"] = args["params"]
        return _call("post", "/api/v1/tap/run", json=payload)

    elif name == "get_pipeline_status":
        publisher = args.get("publisher_token")
        pipeline = args.get("pipeline_token")
        if not publisher and not pipeline:
            return json.dumps({"error": "Pass publisher_token (preferred) or pipeline_token."})
        params = {"withrollup": "true"}
        if publisher:
            params["publishertoken"] = publisher
        elif pipeline:
            params["pipelinetoken"] = pipeline
        return _strip_event_detail(_call("get", "/api/v1/pipeline/status", params=params))

    elif name == "get_pipeline_result":
        publisher = args.get("publisher_token")
        pipeline = args.get("pipeline_token")
        if not publisher and not pipeline:
            return json.dumps({"error": "Pass publisher_token (from run_tap) or pipeline_token — exactly one is required."})
        params = {}
        if publisher:
            params["publishertoken"] = publisher
        else:
            params["pipelinetoken"] = pipeline
        if args.get("offset") is not None:
            params["offset"] = int(args["offset"])
        if args.get("limit") is not None:
            params["limit"] = int(args["limit"])
        return _call("get", "/api/v1/pipeline/result", params=params)

    elif name == "delete_tap":
        # One percent-encoded name: a raw `&` would split it and `#` cut it off.
        return _call("delete", f"/api/v1/tap?name={urllib.parse.quote(str(args['name']), safe='')}")

    elif name == "get_tap":
        return _call("get", f"/api/v1/tap?name={args['name']}")

    elif name == "get_tap_logs":
        return _call("get", f"/api/v1/tap/logs?name={args['name']}")

    elif name == "get_tap_ledger":
        tap_name = args["name"]
        clear_uri = args.get("clear_uri")
        clear_all = args.get("clear_all")
        if clear_uri:
            from urllib.parse import quote
            return _call("delete", f"/api/v1/tap/ledger?name={quote(tap_name)}&uri={quote(clear_uri)}")
        if clear_all:
            return _call("delete", f"/api/v1/tap/ledger?name={urllib.parse.quote(str(tap_name), safe='')}")
        return _call("get", f"/api/v1/tap/ledger?name={tap_name}")

    elif name == "get_tap_state":
        return _call("get", f"/api/v1/tap/state?name={args['name']}")

    elif name == "set_tap_state":
        if args.get("reset"):
            return _call("delete", f"/api/v1/tap/state?name={urllib.parse.quote(str(args['name']), safe='')}")
        state = args.get("state")
        if not isinstance(state, dict):
            return json.dumps({"error": "Pass a `state` object, or `reset: true` to clear the stored state."})
        return _call("post", "/api/v1/tap/state", json={"name": args["name"], "state": state})

    elif name == "test_tap":
        return _call(
            "post",
            "/api/v1/tap/run",
            json={"name": args["name"], "mode": "test", "testLimit": _test_limit(args.get("limit"))},
        )

    elif name == "propose_pipeline_schema":
        return _propose_pipeline_schema(args)

    elif name == "set_catalog":
        # Read-modify-write: there is no PATCH endpoint for either entity. The
        # tap POST path strips a `script` field that GET adds for convenience;
        # the pipeline POST path round-trips its own config cleanly.
        pipeline_name = args.get("pipeline")
        tap_name = args.get("tap")
        if bool(pipeline_name) == bool(tap_name):
            return json.dumps({"error": "Pass exactly one of `pipeline` or `tap`."})
        new_catalog = args.get("catalog") or ""

        if pipeline_name:
            existing = _call("get", "/api/v1/pipeline", params={"pipeline": pipeline_name})
            try:
                config = json.loads(existing)
            except (json.JSONDecodeError, TypeError):
                return json.dumps({"error": f"Pipeline '{pipeline_name}' not found"})
            if not isinstance(config, dict) or config.get("name") != pipeline_name:
                return json.dumps({"error": f"Pipeline '{pipeline_name}' not found"})
            config["catalog"] = new_catalog if new_catalog else None
            save_result = _call("post", "/api/v1/pipeline", json=config)
            if _save_failed(save_result):
                return json.dumps({"error": "Failed to update pipeline: " + save_result[:500]})
            response = {
                "message": f"Pipeline '{pipeline_name}' catalog " + ("cleared" if not new_catalog else f"set to '{new_catalog}'"),
                "pipeline": pipeline_name,
                "catalog": new_catalog or None,
            }
            warnings = _save_warnings(save_result)
            if warnings:
                response["warnings"] = warnings
            return json.dumps(response)

        # tap path
        existing = _call("get", f"/api/v1/tap?name={tap_name}")
        try:
            tap_config = json.loads(existing)
            if "error" in tap_config:
                return existing
        except (json.JSONDecodeError, TypeError):
            return json.dumps({"error": f"Tap '{tap_name}' not found"})
        tap_config["catalog"] = new_catalog if new_catalog else None
        # GET /tap injects these for UI use; POST /tap doesn't expect them.
        tap_config.pop("script", None)
        tap_config.pop("scriptMissing", None)
        save_result = _call("post", "/api/v1/tap", json=tap_config)
        try:
            saved = json.loads(save_result)
            if "error" in saved:
                return save_result
        except (json.JSONDecodeError, TypeError):
            pass
        return json.dumps({
            "message": f"Tap '{tap_name}' catalog " + ("cleared" if not new_catalog else f"set to '{new_catalog}'"),
            "tap": tap_name,
            "catalog": new_catalog or None,
        })

    elif name == "rename_catalog":
        # Server-side rename; the body (including a 207 partial failure with
        # `failed` and `affectedKeys`) is returned verbatim.
        catalog = urllib.parse.quote(str(args.get("catalog") or ""), safe="")
        return _call("put", f"/api/v1/catalog/{catalog}", json={"newName": args.get("new_name")})

    elif name == "delete_catalog":
        # Detach only: cascade (delete items and data) is not offered by this tool, so any
        # mode/confirm an agent passes is ignored.
        catalog = urllib.parse.quote(str(args.get("catalog") or ""), safe="")
        return _call("delete", f"/api/v1/catalog/{catalog}", params={"mode": "detach"})

    elif name == "catalog_enable_order":
        catalog = urllib.parse.quote(str(args.get("catalog") or ""), safe="")
        return _call("get", f"/api/v1/catalog/{catalog}/enable-order")

    elif name == "export_catalog":
        # The zip is binary: fetched directly (not via _call, which decodes
        # text) and returned base64 with its manifest first.
        catalog = urllib.parse.quote(str(args.get("catalog") or ""), safe="")
        try:
            resp = requests.get(f"{DATRIS_API_URL}/api/v1/catalog/{catalog}/export", headers=_identity_headers(), timeout=300)
        except requests.RequestException as e:
            return json.dumps({"error": str(e)})
        if resp.status_code != 200:
            return resp.text
        data = resp.content
        import base64
        import io
        import zipfile
        try:
            with zipfile.ZipFile(io.BytesIO(data)) as z:
                manifest = json.loads(z.read("manifest.json").decode("utf-8"))
        except (zipfile.BadZipFile, KeyError, ValueError) as e:
            return json.dumps({"error": f"export did not return a valid catalog archive: {e}"})
        return json.dumps({
            "manifest": manifest,
            "archiveBase64": base64.b64encode(data).decode("ascii"),
            "sizeBytes": len(data),
        })

    elif name == "restore_catalog":
        # Multipart upload; the server body (including 207 partial failures,
        # 409 clashes) is returned verbatim.
        raw_catalog = str(args.get("catalog") or "")
        mode = str(args.get("mode") or "new").strip().lower()
        confirm = args.get("confirm")
        if mode == "overwrite" and not confirm:
            return json.dumps({
                "error": "mode=overwrite replaces items in the catalog and needs confirm=<catalog name>. "
                         "Ask the user to confirm, then call again with confirm set."
            })
        data = {"mode": mode}
        if mode == "overwrite":
            data["confirm"] = str(confirm)
        if args.get("restore_state") is False:
            data["restoreState"] = "false"
        # Sent only when true, so an older server sees no new parameter.
        if args.get("regenerate_scripts") is True:
            data["regenerateScripts"] = "true"
        catalog = urllib.parse.quote(raw_catalog, safe="")
        try:
            return _upload_content(
                f"/api/v1/catalog/{catalog}/restore",
                str(args.get("archive_base64") or ""),
                f"{raw_catalog or 'catalog'}.zip".replace("/", "_"),
                data=data,
            )
        except requests.RequestException as e:
            return json.dumps({"error": str(e)})

    elif name == "enable_catalog_ordered":
        # No body: the empty POST is what the agent policy queues and replays
        # for approval. The 202 (or refusal) body is returned verbatim.
        catalog = urllib.parse.quote(str(args.get("catalog") or ""), safe="")
        return _call("post", f"/api/v1/catalog/{catalog}/enable-ordered")

    elif name == "update_tap":
        # Fetch existing config
        tap_result = _call("get", f"/api/v1/tap?name={args['name']}")
        try:
            tap_config = json.loads(tap_result)
            if "error" in tap_config:
                return tap_result
        except (json.JSONDecodeError, TypeError):
            return json.dumps({"error": f"Tap '{args['name']}' not found"})

        # Merge provided fields
        if "enabled" in args:
            tap_config["enabled"] = args["enabled"]
        if "cron_expression" in args:
            tap_config["cronExpression"] = args["cron_expression"]
        if "source" in args:
            tap_config["source"] = str(args["source"]).strip()
        if "target_pipeline" in args:
            tap_config["targetPipeline"] = args["target_pipeline"]
        if "description" in args:
            tap_config["description"] = args["description"]
        if args.get("depends_on") is not None:
            tap_config["dependsOn"] = _depends_on_list(args["depends_on"])
        if "endpoint_url" in args and args["endpoint_url"]:
            if (tap_config.get("scriptKind") or "").lower() != "http":
                return json.dumps({"error": (
                    f"Tap '{args['name']}' is a Python tap — endpoint_url only applies to HTTP taps "
                    "(scriptKind 'http'). To change the script, call create_tap with the same name."
                )})
            tap_config["endpointUrl"] = args["endpoint_url"]

        # Remove the script content field (GET /tap adds it but POST /tap doesn't expect it)
        tap_config.pop("script", None)

        # Save via upsert
        save_result = _call("post", "/api/v1/tap", json=tap_config)
        try:
            saved = json.loads(save_result)
            if "error" in saved:
                return save_result
            return json.dumps({"message": f"Tap '{args['name']}' updated", "tap": saved})
        except (json.JSONDecodeError, TypeError):
            return json.dumps({"message": f"Tap '{args['name']}' updated"})

    elif name == "list_tap_versions":
        from urllib.parse import quote
        return _call("get", f"/api/v1/tap/versions?name={quote(args['name'])}")

    elif name == "get_tap_version":
        from urllib.parse import quote
        return _call("get", f"/api/v1/tap/version?name={quote(args['name'])}&version={int(args['version'])}")

    elif name == "diff_tap_versions":
        from urllib.parse import quote
        return _call("get", f"/api/v1/tap/version/diff?name={quote(args['name'])}"
                            f"&version={int(args['version'])}&against={int(args['against'])}")

    elif name == "restore_tap_version":
        from urllib.parse import quote
        return _call("post", f"/api/v1/tap/version/restore?name={quote(args['name'])}&version={int(args['version'])}")

    elif name == "list_pipeline_versions":
        from urllib.parse import quote
        return _call("get", f"/api/v1/pipeline/versions?name={quote(args['name'])}")

    elif name == "get_pipeline_version":
        from urllib.parse import quote
        return _call("get", f"/api/v1/pipeline/version?name={quote(args['name'])}&version={int(args['version'])}")

    elif name == "diff_pipeline_versions":
        from urllib.parse import quote
        return _call("get", f"/api/v1/pipeline/version/diff?name={quote(args['name'])}"
                            f"&version={int(args['version'])}&against={int(args['against'])}")

    elif name == "restore_pipeline_version":
        from urllib.parse import quote
        return _call("post", f"/api/v1/pipeline/version/restore?name={quote(args['name'])}&version={int(args['version'])}")

    elif name in ("list_script_versions", "get_script_version", "diff_script_versions", "restore_script_version"):
        from urllib.parse import quote
        base = f"/api/v1/pipelines/{quote(args['name'], safe='')}/codegen-scripts/{quote(args['kind'], safe='')}/versions"
        if name == "list_script_versions":
            return _call("get", base)
        if name == "get_script_version":
            return _call("get", f"{base}/{int(args['version'])}")
        if name == "diff_script_versions":
            return _call("get", f"{base}/{int(args['version'])}/diff?against={int(args['against'])}")
        return _call("post", f"{base}/{int(args['version'])}/restore")

    elif name == "wait_seconds":
        # Clamp to a safe range; the LLM occasionally asks for absurd values.
        # Upper bound matches the description so the agent learns the limit.
        # _dispatch is sync (every other tool branch calls blocking `requests`),
        # so plain time.sleep is correct here.
        try:
            requested = int(args.get("seconds", 0))
        except (TypeError, ValueError):
            return json.dumps({"error": "seconds must be an integer"})
        seconds = max(1, min(120, requested))
        time.sleep(seconds)
        return json.dumps({"slept": seconds, "requested": requested})

    # --- Agent policy / approvals ---
    elif name == "get_agent_policy":
        return _call("get", "/api/v1/policy")

    elif name == "list_pending_approvals":
        params = {}
        if args.get("state"):
            params["state"] = args["state"]
        if args.get("limit"):
            params["limit"] = args["limit"]
        return _call("get", "/api/v1/approvals", params=params)

    elif name == "get_approval":
        approval_id = str(args.get("approval_id", "")).strip()
        if not approval_id:
            return json.dumps({"error": "approval_id is required"})
        return _call("get", f"/api/v1/approvals/{approval_id}")

    elif name == "list_incidents":
        params = {}
        if args.get("state"):
            params["state"] = args["state"]
        if args.get("limit"):
            params["limit"] = args["limit"]
        return _call("get", "/api/v1/incidents", params=params)

    elif name == "get_incident":
        incident_id = str(args.get("incident_id", "")).strip()
        if not incident_id:
            return json.dumps({"error": "incident_id is required"})
        return _call("get", f"/api/v1/incidents/{urllib.parse.quote(incident_id, safe='')}")

    elif name == "get_incident_evidence":
        incident_id = str(args.get("incident_id", "")).strip()
        if not incident_id:
            return json.dumps({"error": "incident_id is required"})
        return _call("get", f"/api/v1/incidents/{urllib.parse.quote(incident_id, safe='')}/evidence")

    elif name == "list_data_access":
        params = {}
        for arg, param in (
            ("since", "since"),
            ("until", "until"),
            ("actor", "actor"),
            ("actor_type", "actorType"),
            ("key_owner", "keyOwner"),
            ("key_team", "keyTeam"),
            ("dataset", "dataset"),
            ("pipeline", "pipeline"),
            ("resolution", "resolution"),
            ("access_type", "accessType"),
            ("outcome", "outcome"),
            ("cursor", "cursor"),
        ):
            v = args.get(arg)
            if v is not None and str(v).strip():
                params[param] = str(v)
        if isinstance(args.get("flagged"), bool):
            params["flagged"] = "true" if args["flagged"] else "false"
        if args.get("limit") is not None and str(args.get("limit")).strip():
            params["limit"] = args["limit"]
        return _call("get", "/api/v1/access-ledger", params=params)

    elif name == "find_data":
        query = str(args.get("query", "")).strip()
        if not query:
            return json.dumps({"error": "query is required"})
        params = {"query": query}
        if args.get("limit"):
            params["limit"] = args["limit"]
        if args.get("ai"):
            params["ai"] = "true"
        if args.get("include_unity_catalog"):
            params["includeUnityCatalog"] = "true"
        return _call("get", "/api/v1/catalog/find", params=params)

    elif name == "browse_unity_catalog":
        secret = str(args.get("secret") or "").strip()
        if not secret:
            return json.dumps({"error": "secret is required — the name of a Databricks Platform secret (see list_platform_secrets)"})
        params = {"secret": secret}
        for arg in ("warehouse", "catalog", "schema", "table"):
            value = str(args.get(arg) or "").strip()
            if value:
                params[arg] = value
        return _call("get", "/api/v1/unity-catalog/browse", params=params)

    elif name == "get_provenance":
        run_id = str(args.get("run_id", "")).strip()
        if not run_id:
            return json.dumps({"error": "run_id is required"})
        params = {"runId": run_id}
        if args.get("pipeline"):
            params["pipeline"] = args["pipeline"]
        if args.get("tap_run"):
            params["tapRun"] = args["tap_run"]
        if args.get("config_version"):
            params["configVersion"] = args["config_version"]
        return _call("get", "/api/v1/provenance", params=params)

    elif name == "get_lineage":
        node_type = str(args.get("node_type", "")).strip().lower()
        node_name = str(args.get("name", "")).strip()
        if node_type not in ("source", "tap", "pipeline", "dataset", "catalog"):
            return json.dumps({"error": "node_type must be one of source, tap, pipeline, dataset, catalog"})
        if not node_name:
            return json.dumps({"error": "name is required"})
        params = {}
        if args.get("direction"):
            params["direction"] = str(args["direction"]).strip().lower()
        if args.get("depth"):
            params["depth"] = args["depth"]
        if args.get("runs"):
            params["runs"] = args["runs"]
        if args.get("columns"):
            params["columns"] = "true"
        from urllib.parse import quote
        return _call("get", f"/api/v1/lineage/{node_type}/{quote(node_name, safe='')}", params=params or None)

    else:
        return json.dumps({"error": f"Unknown tool: {name}"})


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

async def run_stdio():
    from mcp.server.stdio import stdio_server
    # stdio has no headers — the key comes from the environment. Same
    # REQUIRE_API_KEY contract as the SSE/HTTP transports: keys-on installs
    # must not fall back to an unkeyed (full-catalog) session.
    stdio_key = os.getenv("DATRIS_API_KEY", "")
    if REQUIRE_API_KEY and not stdio_key:
        print("REQUIRE_API_KEY is set but DATRIS_API_KEY is empty — set DATRIS_API_KEY "
              "to this agent's API key in the MCP client config.", file=sys.stderr)
        sys.exit(1)
    _session_api_key.set(stdio_key)
    async with stdio_server() as (read_stream, write_stream):
        # Refresh the instructions' baked-in destination list for this session
        # (create_initialization_options reads server.instructions). to_thread
        # keeps the availability fetch's blocking `requests` call off the loop.
        server.instructions = await asyncio.to_thread(_render_instructions)
        await server.run(read_stream, write_stream, server.create_initialization_options())


def _extract_header(scope, name: bytes) -> str:
    """Return one request header from the ASGI scope, or "" when absent."""
    for header_name, header_value in scope.get("headers", []):
        if header_name == name:
            return header_value.decode("utf-8", errors="replace").strip()
    return ""


def _extract_api_key(scope) -> str:
    """Extract x-api-key from ASGI scope headers or query string."""
    # Check headers first
    for header_name, header_value in scope.get("headers", []):
        if header_name == b"x-api-key":
            return header_value.decode("utf-8")
    # Fall back to query string (?api_key=...)
    qs = scope.get("query_string", b"").decode("utf-8")
    for part in qs.split("&"):
        if part.startswith("api_key="):
            return part[8:]
    return ""


async def _handle_activity(scope, send) -> None:
    method = scope.get("method", "GET").upper()
    if method == "DELETE":
        _activity_clear()
        await send({"type": "http.response.start", "status": 204, "headers": []})
        await send({"type": "http.response.body", "body": b""})
        return
    qs = scope.get("query_string", b"").decode("utf-8")
    since = 0.0
    for part in qs.split("&"):
        if part.startswith("since="):
            try:
                since = float(part[6:])
            except ValueError:
                since = 0.0
    body = json.dumps(_activity_snapshot(since)).encode("utf-8")
    await send({"type": "http.response.start", "status": 200,
                "headers": [[b"content-type", b"application/json"]]})
    await send({"type": "http.response.body", "body": body})


# SDK 2.x runs each request handler in the contextvars of the task that
# delivered the message. On SSE that is the `/messages` POST, not the `/sse`
# GET where the session's API key, on-behalf-of, incident and activity id are
# set. Remember those per SSE transport session id (sniffed from the endpoint
# event the transport writes on the stream) and re-apply them on each POST.
_sse_session_vars: dict[str, tuple[str, str, str, str]] = {}
_SSE_SESSION_ID_RE = re.compile(rb"session_id=([0-9a-f]{32})")


def _sse_send_capturing_session(send, session_vars: tuple[str, str, str, str], captured: list):
    async def wrapped(message):
        if not captured and message.get("type") == "http.response.body":
            m = _SSE_SESSION_ID_RE.search(message.get("body", b"") or b"")
            if m:
                sid = m.group(1).decode("ascii")
                captured.append(sid)
                _sse_session_vars[sid] = session_vars
        await send(message)
    return wrapped


def _apply_sse_session_vars(scope) -> None:
    qs = urllib.parse.parse_qs(scope.get("query_string", b"").decode("utf-8", "replace"))
    sid = (qs.get("session_id") or [""])[0]
    session_vars = _sse_session_vars.get(sid)
    if session_vars is None:
        return
    api_key, on_behalf_of, incident, sess_id = session_vars
    _session_api_key.set(api_key)
    _session_on_behalf_of.set(on_behalf_of)
    _session_incident.set(incident)
    _session_id.set(sess_id)


async def run_sse(port: int):
    # Dual transport: serves SSE (/sse + /messages) for Claude Desktop / Cursor
    # AND Streamable HTTP (/mcp) for the in-product Datris Assistant. Both
    # surface the same tool catalog because they wrap the same `server`
    # instance. The streamable HTTP transport runs in stateless mode so each
    # POST is independent — no session ID needed.
    from mcp.server.sse import SseServerTransport
    from mcp.server.streamable_http_manager import StreamableHTTPSessionManager
    from starlette.applications import Starlette
    import contextlib
    import uvicorn

    sse = SseServerTransport("/messages", max_request_body_size=_max_request_body_bytes())
    streamable_mgr = StreamableHTTPSessionManager(
        app=server, json_response=False, stateless=True, max_request_body_size=_max_request_body_bytes())

    @contextlib.asynccontextmanager
    async def lifespan(_app):
        # StreamableHTTPSessionManager needs its run() context active for the
        # lifetime of the process. SSE has no equivalent lifecycle hook.
        async with streamable_mgr.run():
            yield

    starlette_app = Starlette(lifespan=lifespan)

    async def app(scope, receive, send):
        if scope["type"] == "lifespan":
            await starlette_app(scope, receive, send)
            return
        if scope["type"] == "http":
            path = scope.get("path", "")
            if path == "/sse":
                api_key = _extract_api_key(scope)
                if REQUIRE_API_KEY and not api_key:
                    await send({"type": "http.response.start", "status": 401,
                                "headers": [[b"content-type", b"application/json"]]})
                    await send({"type": "http.response.body",
                                "body": b'{"error":"x-api-key header required. Sign up at datris.ai to get an API key."}'})
                    return
                _session_api_key.set(api_key)
                _session_on_behalf_of.set(_extract_header(scope, b"x-datris-on-behalf-of"))
                _session_incident.set(_extract_header(scope, b"x-datris-incident"))
                sess_id = uuid.uuid4().hex
                _session_id.set(sess_id)
                _activity_session_open(sess_id, api_key)
                captured: list = []
                sse_send = _sse_send_capturing_session(
                    send, (api_key, _session_on_behalf_of.get(), _session_incident.get(), sess_id), captured)
                try:
                    # Refresh the instructions' baked-in destination list for
                    # this session (create_initialization_options reads
                    # server.instructions at session start).
                    server.instructions = await asyncio.to_thread(_render_instructions)
                    async with sse.connect_sse(scope, receive, sse_send) as streams:
                        await server.run(streams[0], streams[1], server.create_initialization_options())
                finally:
                    for sid in captured:
                        _sse_session_vars.pop(sid, None)
                    _activity_session_close(sess_id)
                return
            elif path == "/messages":
                # If the client's SSE stream has already closed (it dropped the
                # connection, reconnected with a new session, or its agent loop
                # finished) the write into the per-session memory stream raises
                # ClosedResourceError/BrokenResourceError. That's a benign "client
                # already gone" race, not a server fault — swallow it so it doesn't
                # surface as an unhandled ASGI exception traceback on every drop.
                _apply_sse_session_vars(scope)
                try:
                    await sse.handle_post_message(scope, receive, send)
                except (anyio.ClosedResourceError, anyio.BrokenResourceError):
                    pass
                return
            elif path == "/mcp":
                api_key = _extract_api_key(scope)
                if REQUIRE_API_KEY and not api_key:
                    await send({"type": "http.response.start", "status": 401,
                                "headers": [[b"content-type", b"application/json"]]})
                    await send({"type": "http.response.body",
                                "body": b'{"error":"x-api-key header required."}'})
                    return
                _session_api_key.set(api_key)
                _session_on_behalf_of.set(_extract_header(scope, b"x-datris-on-behalf-of"))
                _session_incident.set(_extract_header(scope, b"x-datris-incident"))
                sess_id = uuid.uuid4().hex
                _session_id.set(sess_id)
                _activity_session_open(sess_id, api_key)
                try:
                    # Stateless streamable HTTP builds a fresh session per POST
                    # and reads server.instructions via
                    # create_initialization_options — refresh it first so the
                    # baked-in destination list tracks availability.
                    server.instructions = await asyncio.to_thread(_render_instructions)
                    await streamable_mgr.handle_request(scope, receive, send)
                finally:
                    _activity_session_close(sess_id)
                return
            elif path == "/activity":
                await _handle_activity(scope, send)
                return
        # 404 for anything else
        await send({"type": "http.response.start", "status": 404, "headers": []})
        await send({"type": "http.response.body", "body": b"Not Found"})

    config = uvicorn.Config(app, host="0.0.0.0", port=port, lifespan="on")
    srv = uvicorn.Server(config)
    await srv.serve()


async def run_streamable_http(port: int):
    from mcp.server.streamable_http_manager import StreamableHTTPSessionManager
    import contextlib
    import uvicorn

    session_manager = StreamableHTTPSessionManager(
        app=server, json_response=False, stateless=True, max_request_body_size=_max_request_body_bytes())

    @contextlib.asynccontextmanager
    async def lifespan(app):
        async with session_manager.run():
            yield

    async def app(scope, receive, send):
        if scope["type"] == "lifespan":
            from starlette.applications import Starlette
            starlette_app = Starlette(lifespan=lifespan)
            await starlette_app(scope, receive, send)
            return
        if scope["type"] == "http":
            path = scope.get("path", "")
            if path == "/mcp":
                api_key = _extract_api_key(scope)
                if REQUIRE_API_KEY and not api_key:
                    await send({"type": "http.response.start", "status": 401,
                                "headers": [[b"content-type", b"application/json"]]})
                    await send({"type": "http.response.body",
                                "body": b'{"error":"x-api-key header required. Sign up at datris.ai to get an API key."}'})
                    return
                _session_api_key.set(api_key)
                _session_on_behalf_of.set(_extract_header(scope, b"x-datris-on-behalf-of"))
                _session_incident.set(_extract_header(scope, b"x-datris-incident"))
                sess_id = uuid.uuid4().hex
                _session_id.set(sess_id)
                _activity_session_open(sess_id, api_key)
                try:
                    # Same instructions refresh as run_sse's /mcp branch — the
                    # stateless manager reads server.instructions per session.
                    server.instructions = await asyncio.to_thread(_render_instructions)
                    await session_manager.handle_request(scope, receive, send)
                finally:
                    _activity_session_close(sess_id)
                return
            elif path == "/activity":
                await _handle_activity(scope, send)
                return
        await send({"type": "http.response.start", "status": 404, "headers": []})
        await send({"type": "http.response.body", "body": b"Not Found"})

    config = uvicorn.Config(app, host="0.0.0.0", port=port, lifespan="on")
    srv = uvicorn.Server(config)
    await srv.serve()


def main():
    import asyncio

    parser = argparse.ArgumentParser(description="Datris MCP Server")
    parser.add_argument("--sse", action="store_true", help="Run in SSE mode (default: stdio)")
    parser.add_argument("--streamable-http", action="store_true", help="Run in Streamable HTTP mode")
    parser.add_argument("--port", type=int, default=3000, help="Server port (default: 3000)")
    args = parser.parse_args()

    if args.streamable_http:
        asyncio.run(run_streamable_http(args.port))
    elif args.sse:
        asyncio.run(run_sse(args.port))
    else:
        asyncio.run(run_stdio())


if __name__ == "__main__":
    main()
