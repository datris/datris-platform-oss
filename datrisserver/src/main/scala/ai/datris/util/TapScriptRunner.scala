package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisEnvironment, DatrisException, StagedFormat, StagedPayload, TapConfig}
import org.slf4j.{Logger, LoggerFactory}
import com.google.gson.stream.{JsonReader, JsonToken}
import com.google.gson.{GsonBuilder, JsonArray, JsonElement, JsonObject, JsonParser}
import org.apache.http.HttpHeaders
import org.apache.http.client.config.RequestConfig
import org.apache.http.client.methods.HttpPost
import org.apache.http.entity.StringEntity
import org.apache.http.impl.client.HttpClients
import org.apache.http.util.EntityUtils

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.collection.JavaConverters._

/** What a tap run produced. `staged` is the payload on disk (plans/stories/
  * streaming-pipeline-phase4.md): NDJSON with `arraySource = true` for a record
  * list, one line for a single object, XML / text verbatim with rowCount 1;
  * null on error. The file lives in the tap run's own StagingArea token
  * directory until TapRunner hands it to StreamNotifier (which adopts it into
  * the pipeline run) or releases it. */
case class TapScriptResult(
    staged: StagedPayload,
    recordCount: Int,
    error: String,
    logs: String = null,
    dataType: String = "json",
    columns: java.util.List[String] = null,
    publisherToken: String = null,
    pipelineTokens: java.util.List[String] = null,
    missingSecretFields: Seq[String] = Nil,
    // Incremental-sync state the script emitted (raw JSON), or null. Committed by
    // TapRunner only after a successful real run — never on failure or test mode.
    newState: String = null,
    // Milliseconds this run waited for a free datris-tap-runner slot (the runner
    // answered busy). 0 when it never waited, and always 0 in-process.
    queuedMs: Long = 0,
    // True when the script presented its per-run platform token on the
    // callback during the run (TapRunTokens.revoke). Stamped on the tap as
    // lastRunUsedCallback by real runs; changes nothing else.
    usedCallback: Boolean = false,
    // Callback answers the run's held token refused (TapRunTokens.Refusal
    // lines: method, route pattern, status, the identity kind that refused;
    // no item names). Appended to the run log by TapRunner.
    callbackRefusals: List[String] = Nil,
    // True when at least one of those refusals is a read refused by a
    // catalog or ownership limit (TapRunTokens.Refusal.byLimit), not a
    // write, a chat route or a capability an identity behind the run lacks.
    limitRefusedReads: Boolean = false,
    // True when at least one of the run's refused reads was refused by the
    // gone-script-author hold (TapRunTokens.Refusal.byGoneAuthor, carried from
    // the token's flag, so also past the kept refusals): not a read refused
    // only by the owner's own scope on another capability. Read by
    // TapRunner.readsHeldByGoneAuthor.
    goneAuthorRefusedReads: Boolean = false,
    // Set by TapRunner on a failed run held by the gone-script-author rule
    // (TapRunTokens.NoReads on its token) in which the callback refused at
    // least one read: stored not retry-safe, and the scheduler asks no AI
    // fix suggestion and opens no incident for it (a retry or an agent fix
    // cannot lift the hold; only taking the script over does).
    readsHeldByGoneAuthor: Boolean = false,
    // The script's own error of such a run (its `error` carries the reason
    // first); null otherwise. The scheduler's audit row leads with it.
    scriptError: String = null,
    // Set by TapRunner on a run refused before its script was read because
    // the script is stored in the enabled code repository outside the tap
    // script area (TapRunner.scriptAreaRefusal): stored not retry-safe, and
    // the scheduler asks no AI fix suggestion and opens no incident for it
    // (a retry or an agent fix cannot move the script; the storage move or a
    // recorded earlier prefix does). Never decided from the error text.
    scriptOutsideArea: Boolean = false,
    // Set by TapRunner on a run whose target pipeline is not stored and was
    // not renamed to a pipeline the tap now points at
    // (plans/stories/pipeline-rename-during-tap-run.md, D3): nothing loaded,
    // stored not retry-safe, and the scheduler asks no AI fix suggestion and
    // opens no incident for it (only pointing the tap at a pipeline helps).
    targetGone: Boolean = false,
    // Set by TapRunner on a run that fed a pipeline: the pipeline the rows
    // were loaded into (the renamed pipeline when the run followed a rename
    // of its target); null when nothing was fed.
    loadedInto: String = null
)

object TapScriptRunner {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    /** Field protection 8: a tap may only use a secret tagged `_type=tap`
      * unless DATRIS_TAP_SECRET_SCOPE=any. Throws before any field becomes an
      * env var or token. A missing secret (None) is left to the existing
      * "missing or empty" error. */
    private[util] def requireTapScopedSecret(tapConfig: TapConfig, secretMap: Option[java.util.Map[String, String]]): Unit =
        secretMap.foreach { m =>
            SecretNames.tapSecretProblem(tapConfig.name, tapConfig.secretName, Option(m.get("_type")), SecretNames.tapScopeEnforced)
                .foreach(msg => throw new DatrisException(msg))
        }

    /** The wall-clock ceiling in force for one execution, plus the knob that
      * raises it. A tap TEST is bounded by tapScriptTimeoutSeconds
      * (TAP_SCRIPT_TIMEOUT_SECONDS, default 300) so a bad script fails fast; a
      * real or cron run gets tapRunTimeoutSeconds (TAP_RUN_TIMEOUT_SECONDS,
      * default 3600) so a big streaming source can actually finish. */
    case class TapTimeout(seconds: Int, envVar: String, label: String)

    /** Only mode == "test" is bounded by the short test ceiling. Cron runs
      * arrive as mode = "run" from TapScheduler, and anything a caller has not
      * thought of (null, "", "manual") lands on the run ceiling too — never
      * silently on the short one. */
    private[util] def timeoutFor(mode: String): TapTimeout = {
        val env = DatrisEnvironment.current
        if (mode != null && mode.trim.equalsIgnoreCase("test"))
            TapTimeout(env.tapScriptTimeoutSeconds, "TAP_SCRIPT_TIMEOUT_SECONDS", "test")
        else
            TapTimeout(env.tapRunTimeoutSeconds, "TAP_RUN_TIMEOUT_SECONDS", "run")
    }

    /** The one place both timeout throws (the sidecar's `timedOut` trailer and
      * the in-process deadline) get their text from, so an isolated deployment
      * and a local run say exactly the same thing. */
    private[util] def timedOutMessage(t: TapTimeout): String =
        if (t.label == "test")
            s"Tap script timed out after ${t.seconds} seconds (${t.label} mode; raise ${t.envVar})"
        else
            s"Tap script timed out after ${t.seconds} seconds (${t.label} mode; raise ${t.envVar}, " +
                "or chunk the source range via run_tap params)"

    /** A timed-out run, carrying what the script had already produced when it
      * was killed: `logs` is the masked output a successful run would have
      * reported (stderr first, then stdout when non-empty) and `partialRecords`
      * is the number of records that had reached the staging file. Nothing
      * landed — the count is diagnostic only. */
    class TapTimeoutException(message: String, val logs: String, val partialRecords: Long) extends DatrisException(message)

    /** How many log lines the timeout message itself carries. The full output is
      * on `TapTimeoutException.logs` (and in the tap run log). */
    private val TimeoutTailLines = 20

    /** Build the failure for a timeout once the partial output has been read.
      * The text is `timedOutMessage(t)` — the prefix the UI matches on plus the
      * mode/env-var clause — with the partial record count and the last
      * [[TimeoutTailLines]] log lines appended. Never restate the prefix here.
      */
    private[util] def timeoutFailure(
        timeout: TapTimeout,
        stdout: String,
        stderr: String,
        partialRecords: Long,
        secretValues: Seq[String]
    ): TapTimeoutException = {
        val combined = Seq(stderr, stdout).filter(s => s != null && s.trim.nonEmpty).map(_.stripLineEnd).mkString("\n")
        val logs = if (secretValues.nonEmpty) maskSecrets(combined, secretValues) else combined
        val tail = logs.linesIterator.toList.takeRight(TimeoutTailLines).mkString("\n")
        val counted =
            if (partialRecords > 0) partialRecords + " records were streamed before the kill (partial, nothing landed)"
            else "no records had been streamed yet (the partial count is 0)"
        val message =
            timedOutMessage(timeout) + "; " + counted + "." +
                (if (tail.nonEmpty) " Last output:\n" + tail else " The script printed nothing.")
        new TapTimeoutException(message, logs, partialRecords)
    }

    /** Records that reached the staging file before the kill: the number of
      * newline-terminated lines in the file the wrapper was writing. Counted by
      * scanning bytes — the file is never loaded — so a half-written last line
      * left by a SIGKILL is ignored. 0 when there is no file (yet). */
    private[util] def stagedLineCount(outputPath: Path): Long =
        if (outputPath == null || !Files.exists(outputPath)) 0L
        else
            try {
                val in = new java.io.BufferedInputStream(Files.newInputStream(outputPath), 64 * 1024)
                try {
                    val buf = new Array[Byte](64 * 1024)
                    var count = 0L
                    var n = in.read(buf)
                    while (n > 0) {
                        var i = 0
                        while (i < n) { if (buf(i) == '\n'.toByte) count += 1; i += 1 }
                        n = in.read(buf)
                    }
                    count
                } finally in.close()
            } catch { case _: Exception => 0L }

    /** Lenient parse of a boot-time timeout property. Returns -1 ("unset") for a
      * blank value, a value that is not a whole number ("5m"), and a value that
      * is zero or negative — a 0 s ceiling would time out every run instantly,
      * so it is treated as unset (and warned about) rather than obeyed. The
      * caller decides what unset falls back to. */
    def timeoutSecondsOrUnset(raw: String): Int =
        Option(raw)
            .map(_.trim)
            .filter(_.nonEmpty)
            .flatMap(v => scala.util.Try(v.toInt).toOption)
            .filter(_ > 0)
            .getOrElse(-1)

    /** Boot-time resolution of the run ceiling. `rawRunTimeoutSeconds` is -1
      * when TAP_RUN_TIMEOUT_SECONDS / tapRunTimeoutSeconds is blank
      * (TapScriptRunner.timeoutSecondsOrUnset); an unset run ceiling is
      * max(3600, tapScriptTimeoutSeconds), so an install that raised the old
      * single knob to make long real runs work never gets a SHORTER one. */
    def resolveRunTimeoutSeconds(rawRunTimeoutSeconds: Int, scriptTimeoutSeconds: Int): Int =
        if (rawRunTimeoutSeconds > 0) rawRunTimeoutSeconds else math.max(3600, scriptTimeoutSeconds)

    // private[util] so TapWrapperStateSpec can execute the real wrapper against
    // fixture scripts — the wrapper is the wire format, and a drift here breaks
    // every tap shape at once.
    private[util] val WRAPPER_TEMPLATE =
        """import json, sys, os, time, itertools, importlib.util
          |# Redirect script's print() output to stderr so only JSON goes to stdout.
          |# Wrapper-emitted lifecycle lines (prefixed [wrapper]) also go to stderr so
          |# every run has some log content even when the user's script is silent.
          |_real_stdout = sys.stdout
          |sys.stdout = sys.stderr
          |# Platform-callback auth. The platform mints a per-run token (DATRIS_PLATFORM_TOKEN)
          |# so a script can read platform data through DATRIS_PLATFORM_HOST with no credential
          |# of its own even when API keys are required. Attach it transparently to requests /
          |# urllib calls aimed at the platform host — and ONLY that host — so existing scripts
          |# keep working unchanged and the token never travels to a third-party API.
          |_dp_token = os.environ.get("DATRIS_PLATFORM_TOKEN", "")
          |_dp_host = os.environ.get("DATRIS_PLATFORM_HOST", "")
          |if _dp_token and _dp_host:
          |    from urllib.parse import urlsplit as _dp_urlsplit
          |    def _dp_is_platform(url):
          |        try:
          |            return (_dp_urlsplit(str(url)).hostname or "").lower() == _dp_host.lower()
          |        except Exception:
          |            return False
          |    try:
          |        import requests as _dp_requests
          |        _dp_orig_request = _dp_requests.Session.request
          |        def _dp_request(self, method, url, *args, **kwargs):
          |            if _dp_is_platform(url):
          |                headers = dict(kwargs.get("headers") or {})
          |                if not any(k.lower() == "x-api-key" for k in headers):
          |                    headers["x-api-key"] = _dp_token
          |                kwargs["headers"] = headers
          |            return _dp_orig_request(self, method, url, *args, **kwargs)
          |        _dp_requests.Session.request = _dp_request
          |    except ImportError:
          |        pass
          |    try:
          |        import urllib.request as _dp_urllib
          |        import socket as _dp_socket
          |        _dp_orig_open = _dp_urllib.OpenerDirector.open
          |        def _dp_open(self, fullurl, data=None, timeout=_dp_socket._GLOBAL_DEFAULT_TIMEOUT):
          |            req = fullurl if isinstance(fullurl, _dp_urllib.Request) else _dp_urllib.Request(fullurl)
          |            if _dp_is_platform(req.full_url) and not req.has_header("X-api-key"):
          |                req.add_unredirected_header("x-api-key", _dp_token)
          |            return _dp_orig_open(self, req, data, timeout)
          |        _dp_urllib.OpenerDirector.open = _dp_open
          |    except Exception:
          |        pass
          |print("[wrapper] loading tap script", flush=True)
          |spec = importlib.util.spec_from_file_location("tap", sys.argv[1])
          |mod = importlib.util.module_from_spec(spec)
          |spec.loader.exec_module(mod)
          |print("[wrapper] calling fetch()", flush=True)
          |_t0 = time.time()
          |result = mod.fetch()
          |_elapsed = time.time() - _t0
          |# stdout stays redirected for the WHOLE run: a generator's body (and its
          |# print() calls) executes during the lookahead and the write loop below,
          |# not inside mod.fetch(). Only the envelope goes to the real stdout.
          |# Normalize the {"records": [...], "state": {...}} shape. The documented
          |# contract is "return the record list, set global DATRIS_STATE" — but code
          |# generators naturally produce this envelope instead, and without this
          |# normalization it silently counts as 0 records (a dict is "1 json
          |# payload"). Accept it, honor its state, and nudge toward the canonical
          |# form on stderr.
          |if isinstance(result, dict) and isinstance(result.get("records"), list):
          |    print("[wrapper] fetch() returned {'records': ..., 'state': ...} — normalized. Prefer returning the list and setting the DATRIS_STATE global.", file=sys.stderr, flush=True)
          |    if isinstance(result.get("state"), dict) and getattr(mod, "DATRIS_STATE", None) is None:
          |        mod.DATRIS_STATE = result["state"]
          |    result = result["records"]
          |# Detect data type from result. _records is the record sequence to serialize
          |# record-at-a-time on the file path (None for a single value / string).
          |# _dict_lane: the first record was a plain dict, so non-dict rows are
          |# dropped (today's list behaviour) and keys are stringified per row.
          |_records = None
          |_dict_lane = False
          |_iter_src = None
          |_remaining = None
          |_batches_seen = 0
          |# Batch lane (plans/stories/tap-batch-yield.md): fetch() may `yield` a whole
          |# BATCH as well as a row — a pandas DataFrame, a pyarrow RecordBatch / Table,
          |# or a list whose first element is a dict (rows) or a list/tuple (cells) — and
          |# the wrapper writes it as N NDJSON rows in one vectorised call instead of one
          |# json.dumps per row. Everything downstream is unchanged: `count` is ROWS,
          |# `columns` is the first-seen union, and a value serialises exactly as it does
          |# when yielded as a row. pandas is imported lazily (only when the first frame
          |# appears) and pyarrow is never imported — arrow objects are duck-typed.
          |# Sentinels for the non-finite floats pandas would otherwise write as null.
          |# They ride through to_json as JSON strings and are restored as the bare
          |# NaN / Infinity / -Infinity tokens json.dumps writes on the per-row path.
          |# Arrow types to_pandas() round-trips faithfully; everything else is taken
          |# from to_pylist() (see _write_batch).
          |_ARROW_PLAIN = ("int", "uint", "float", "double", "half", "bool", "string", "large_string", "timestamp")
          |# The arrow *_view types: they answer to _ARROW_PLAIN's "string" prefix but
          |# have no filter kernel, so they always take the per-value tolist() route.
          |_ARROW_VIEW = ("string_view", "binary_view")
          |# Arrow-BACKED (pd.ArrowDtype) columns seen this run: how many took the
          |# vectorised fast path and how many stayed on the per-value encoder.
          |# Counted per column PER WRITE CHUNK; stderr diagnostics only.
          |_ARROW_FAST = [0]
          |_ARROW_SLOW = [0]
          |_NAN_SENT = "\x00DTNaN\x00"
          |_INF_SENT = "\x00DTInf\x00"
          |_NINF_SENT = "\x00DT-Inf\x00"
          |def _batch_kind(_x):
          |    # str / bytes / dict / tuple are NEVER batches, and neither is [] or a
          |    # list of scalars: every shape a tap yields today keeps its meaning.
          |    if isinstance(_x, (str, bytes, dict, tuple)):
          |        return None
          |    if isinstance(_x, list):
          |        if not _x:
          |            return None
          |        if isinstance(_x[0], dict):
          |            return "rows"
          |        if isinstance(_x[0], (list, tuple)):
          |            return "cells"
          |        return None
          |    _m = type(_x).__module__ or ""
          |    if _m.startswith("pandas") and hasattr(_x, "to_json") and hasattr(_x, "columns"):
          |        return "frame"
          |    if _m.startswith("pyarrow") and hasattr(_x, "to_pandas") and hasattr(_x, "num_rows"):
          |        return "arrow"
          |    return None
          |def _batch_first_row(_kind, _b):
          |    # The first row of a batch, or None when it is empty. Used only to sniff
          |    # the data type — the batch itself is not consumed.
          |    if _kind in ("rows", "cells"):
          |        return _b[0]
          |    if _kind == "frame":
          |        return None if len(_b.index) == 0 else _b.head(1).to_dict("records")[0]
          |    return None if _b.num_rows == 0 else _b.slice(0, 1).to_pylist()[0]
          |_MASK_HIT = [False]
          |# Filled in when pandas is first imported (see _normalise_frame) so
          |# _json_native can recognise pandas / numpy scalars without importing
          |# anything itself — a row-only script still pays nothing.
          |_PD = [None]
          |_NP = [None]
          |_NA = [None]
          |_NPGEN = [None]
          |def _json_native(_v):
          |    # `default=str` semantics, per value: anything json.dumps cannot encode
          |    # becomes str(...), dicts / lists recurse, and a non-finite float becomes
          |    # its sentinel (json.dumps writes the bare NaN / Infinity tokens, to_json
          |    # would write null). This is what keeps an object column (Decimal, bytes,
          |    # date, numpy scalar, nested dict) byte-identical to the per-row encoder.
          |    if _v is None or (_NA[0] is not None and _v is _NA[0]):
          |        # pandas NA is a missing value, not the string "<NA>".
          |        return None
          |    if _v is True or _v is False or isinstance(_v, str):
          |        return _v
          |    if _NPGEN[0] is not None and isinstance(_v, _NPGEN[0]):
          |        # A numpy SCALAR in an object column: to_dict("records") boxes it to
          |        # its Python equivalent before the row encoder sees it, so a batch
          |        # must too (numpy.bool_ -> true, not "True"). numpy.ndarray is not a
          |        # numpy generic, so an array cell still stringifies as it does on the
          |        # row path.
          |        if isinstance(_v, _NP[0].datetime64):
          |            return str(_PD[0].Timestamp(_v))
          |        if isinstance(_v, _NP[0].timedelta64):
          |            return str(_PD[0].Timedelta(_v))
          |        return _json_native(_v.item())
          |    if isinstance(_v, float):
          |        if _v != _v:
          |            _MASK_HIT[0] = True
          |            return _NAN_SENT
          |        if _v == float("inf"):
          |            _MASK_HIT[0] = True
          |            return _INF_SENT
          |        if _v == float("-inf"):
          |            _MASK_HIT[0] = True
          |            return _NINF_SENT
          |        return _v
          |    if isinstance(_v, int):
          |        return _v
          |    if isinstance(_v, dict):
          |        return {str(_k): _json_native(_x) for _k, _x in _v.items()}
          |    if isinstance(_v, (list, tuple)):
          |        return [_json_native(_x) for _x in _v]
          |    return str(_v)
          |def _boxed_na(_s, _na):
          |    # What DataFrame.to_dict("records") puts in a missing cell of THIS column
          |    # (NaN for a float / str column, None for a nullable extension dtype, NaT
          |    # for a datetime) — the per-row path json.dumps()es exactly that value, so
          |    # the batch lane has to write the same thing.
          |    try:
          |        return next(iter(_s[_na].head(1).to_dict().values()))
          |    except Exception:
          |        return None
          |def _dt_part(_s, _attr):
          |    # A datetime part as int64, or None when the dtype has no such part.
          |    try:
          |        return _s.dt.__getattribute__(_attr).fillna(0).astype("int64")
          |    except Exception:
          |        return None
          |def _fmt_datetimes(_s, _na_txt):
          |    # str(Timestamp): "%Y-%m-%d %H:%M:%S", ".%f" only where microseconds are
          |    # non-zero, "+HH:MM" (with the colon) when tz-aware, "NaT" for NaT.
          |    _txt = _s.dt.strftime("%Y-%m-%d %H:%M:%S")
          |    _us = _dt_part(_s, "microsecond")
          |    _has_us = None if _us is None else (_us != 0)
          |    if _has_us is not None and bool(_has_us.any()):
          |        _txt = _txt.where(~_has_us, _s.dt.strftime("%Y-%m-%d %H:%M:%S.%f"))
          |    if getattr(_s.dt, "tz", None) is not None:
          |        _off = _s.dt.strftime("%z")
          |        _txt = _txt + _off.str[:3] + ":" + _off.str[3:]
          |    # strftime's %f cannot carry nanoseconds, so a sub-microsecond timestamp
          |    # would silently lose its fraction. Those cells (rare) fall back to the
          |    # row path's own form, str(Timestamp), which already carries the tz.
          |    _ns = _dt_part(_s, "nanosecond")
          |    _has_ns = None if _ns is None else (_ns != 0)
          |    if _has_ns is not None and bool(_has_ns.any()):
          |        _txt = _txt.where(~_has_ns, _s[_has_ns].map(str))
          |    # strftime does not zero-pad a year below 1000 ("1-01-01"), so those
          |    # cells fall back to str(Timestamp) too. NaT reads as year 0 here and is
          |    # overwritten by the missing-value line below either way.
          |    _yr = _dt_part(_s, "year")
          |    if _yr is not None:
          |        _low = (_yr < 1000)
          |        if bool(_low.any()):
          |            _txt = _txt.where(~_low, _s[_low].map(str))
          |    return _txt.where(_s.notna(), _na_txt)
          |def _normalise_frame(_df, _arrow, _nulls):
          |    # Per column, by dtype, vectorised. Returns (frame, masked) where `masked`
          |    # says a non-finite float sentinel needs restoring in the serialised text.
          |    # `_arrow` says the frame came from a RecordBatch / Table: an arrow null is
          |    # a true null (its row equivalent, to_pylist(), yields None), where a pandas
          |    # missing value is whatever to_dict("records") boxes it as (often NaN).
          |    import pandas as _pd
          |    import numpy as _np
          |    if _PD[0] is None:
          |        _PD[0] = _pd
          |        _NP[0] = _np
          |        _NA[0] = _pd.NA
          |        _NPGEN[0] = _np.generic
          |    _t = _pd.api.types
          |    # A duplicated index (pd.concat without ignore_index) breaks every
          |    # subset-aligned assignment below; nothing here depends on the labels.
          |    _df = _df.reset_index(drop=True)
          |    _cols = {}
          |    _masked = False
          |    _arrow_dtype = getattr(_pd, "ArrowDtype", None)
          |    for _c in _df.columns:
          |        _s = _df[_c]
          |        # True when this column came from an arrow-BACKED dtype: like a
          |        # RecordBatch column, its missing value is a TRUE null (the row path,
          |        # to_dict("records"), boxes an ArrowDtype null as None), never what
          |        # _boxed_na would report for the numpy/extension dtype it was cast to.
          |        _from_arrow = False
          |        # Cells that were arrow nulls in a float column cast below: after the
          |        # NaN / Infinity sentinel step they become None, so an arrow null
          |        # writes null while a real NaN value keeps its NaN token.
          |        _fast_null = None
          |        if _arrow_dtype is not None and isinstance(_s.dtype, _arrow_dtype):
          |            # An arrow-BACKED pandas column (pd.read_parquet/read_csv with
          |            # dtype_backend="pyarrow", or to_pandas(types_mapper=pd.ArrowDtype)).
          |            # The plain types that make up almost every columnar file — int /
          |            # uint / float / bool / string / NAIVE timestamp — are cast to
          |            # their numpy equivalent here and take the vectorised paths below
          |            # (plans/stories/tap-batch-arrow-backend-fast-path.md). Every other
          |            # arrow type (tz-aware timestamp, date32, time, duration, decimal,
          |            # binary, list, struct, map, dictionary, null) answers pandas' dtype
          |            # predicates but writes garbage through the vectorised .dt / to_json
          |            # paths, so it keeps the per-value encoding, which is correct by
          |            # construction. pyarrow is never imported: the type is read as text.
          |            _at = str(_s.dtype.pyarrow_dtype)
          |            _view = _at.startswith(_ARROW_VIEW)
          |            _plain = (
          |                _at.startswith(_ARROW_PLAIN)
          |                and not _view
          |                and not (_at.startswith("timestamp") and "tz=" in _at)
          |            )
          |            if not _plain:
          |                _ARROW_SLOW[0] += 1
          |                _MASK_HIT[0] = False
          |                # to_numpy(na_value=...) filters the array, and arrow has no
          |                # filter kernel for the *_view types: a null in a string_view /
          |                # binary_view column would raise. tolist() has no such gap (it
          |                # yields pd.NA for a null, which _json_native reads as None,
          |                # the same value to_dict("records") hands the row encoder).
          |                _vals = _s.tolist() if _view else _s.to_numpy(dtype=object, na_value=None)
          |                _cols[_c] = _pd.Series(
          |                    [_json_native(_x.tolist() if isinstance(_x, _np.ndarray) else _x) for _x in _vals],
          |                    index=_df.index,
          |                    dtype=object,
          |                )
          |                _masked = _masked or _MASK_HIT[0]
          |                continue
          |            _ARROW_FAST[0] += 1
          |            _from_arrow = True
          |            # ArrowExtensionArray.isna() is arrow-null only: a NaN VALUE in a
          |            # double column is not marked, which is what keeps the two apart.
          |            _anull = _s.isna()
          |            _has_null = bool(_anull.any())
          |            if _at.startswith("timestamp"):
          |                # datetime64[s|ms|us|ns], NaT for null; _fmt_datetimes writes
          |                # NaT as null below because _from_arrow is set.
          |                _s = _s.astype(_s.dtype.numpy_dtype)
          |            elif _at.startswith(("float", "double", "half")):
          |                # Plain float64: nulls fold into NaN and are restored as None
          |                # after the sentinel step (the RecordBatch _nulls treatment).
          |                _s = _pd.Series(_s.to_numpy(dtype="float64", na_value=_np.nan), index=_df.index)
          |                if _has_null:
          |                    _fast_null = _anull.to_numpy()
          |            elif _has_null or _at.startswith(("string", "large_string")):
          |                # Python int / bool / str / None are all JSON-native, so this
          |                # object Series serialises exactly as the row path does: an int
          |                # stays an int (never 1.0) and a null stays null (never "<NA>",
          |                # which is what a nullable EXTENSION dtype would box it as).
          |                # Strings always take this route: numpy_dtype is "<U0" and
          |                # astype(object) would box the null as pd.NA.
          |                _cols[_c] = _pd.Series(_s.to_numpy(dtype=object, na_value=None), index=_df.index, dtype=object)
          |                continue
          |            else:
          |                # int / uint / bool with no nulls -> plain numpy dtype.
          |                _s = _s.astype(_s.dtype.numpy_dtype)
          |        if _nulls and _c in _nulls and _t.is_float_dtype(_s) and isinstance(_s.dtype, _np.dtype):
          |            # An arrow null in a numeric column is a true null, but
          |            # to_pandas() has already folded it into NaN (and promoted an
          |            # int column to float). Restore the nulls as None — a real NaN
          |            # value in the same column keeps its NaN token.
          |            _s = _s.astype(object)
          |            _s[_nulls[_c]] = None
          |        if _t.is_datetime64_any_dtype(_s):
          |            # NaT is handled inside _fmt_datetimes (str(NaT) == "NaT").
          |            _cols[_c] = _fmt_datetimes(_s, None if (_arrow or _from_arrow) else "NaT")
          |            continue
          |        if _t.is_object_dtype(_s):
          |            # Per value, like the row encoder. The all-strings fast path is
          |            # only safe when the column has no missing value to box.
          |            if not bool(_s.isna().any()) and _t.infer_dtype(_s, skipna=True) in ("string", "empty"):
          |                _cols[_c] = _s
          |            else:
          |                _MASK_HIT[0] = False
          |                # A list comprehension into an explicit object Series, NOT
          |                # Series.map: map re-infers the result dtype, so a column of
          |                # Python ints with a None in it would come back float64 and
          |                # write 1.0 where the row path writes 1.
          |                _cols[_c] = _pd.Series([_json_native(_x) for _x in _s], index=_s.index, dtype=object)
          |                _masked = _masked or _MASK_HIT[0]
          |            continue
          |        if isinstance(_s.dtype, _pd.CategoricalDtype) or not (
          |            _t.is_bool_dtype(_s) or _t.is_float_dtype(_s) or _t.is_integer_dtype(_s) or _t.is_string_dtype(_s)
          |        ):
          |            # GENERIC FALLBACK. The fast to_json path is only trusted for the
          |            # dtypes whitelisted below (bool / int / float / string, plus
          |            # datetime and object above); EVERY other dtype — timedelta,
          |            # period, interval, categorical, and whatever pandas adds next —
          |            # is encoded per value from its own scalars, which is exactly
          |            # what to_dict("records") hands the row encoder. New dtypes are
          |            # therefore correct-but-slower by default, never wrong.
          |            _MASK_HIT[0] = False
          |            _cols[_c] = _pd.Series([_json_native(_x) for _x in _s.astype(object)], index=_s.index, dtype=object)
          |            _masked = _masked or _MASK_HIT[0]
          |            continue
          |        _na = _s.isna()
          |        _any_na = bool(_na.any())
          |        _na_done = False
          |        if _t.is_bool_dtype(_s):
          |            # A bool column stays a JSON boolean: the row equivalent of a
          |            # frame is df.to_dict("records"), which boxes numpy bools to
          |            # Python bools, so a script that switches from rows to batches
          |            # must not turn a boolean column into a string one. (A raw
          |            # numpy.bool_ yielded as a single ROW still writes "True" — the
          |            # per-row encoder is untouched.) A nullable NA falls through to
          |            # the missing-value fixup below and stays null.
          |            _v = _s
          |        elif _t.is_float_dtype(_s):
          |            try:
          |                _arr = _s.to_numpy(dtype="float64", na_value=_np.nan)
          |            except TypeError:
          |                _arr = _s.to_numpy(dtype="float64")
          |            _nan = _np.isnan(_arr)
          |            if not isinstance(_s.dtype, _np.dtype):
          |                _nan = _nan & ~_na.to_numpy()
          |            _inf = _np.isinf(_arr)
          |            if bool(_nan.any()) or bool(_inf.any()):
          |                _masked = True
          |                _v = _s.astype(object)
          |                _v[_nan] = _NAN_SENT
          |                _v[_inf & (_arr > 0)] = _INF_SENT
          |                _v[_inf & (_arr < 0)] = _NINF_SENT
          |                _na_done = isinstance(_s.dtype, _np.dtype)
          |            else:
          |                _v = _s
          |        else:
          |            _v = _s
          |        if _fast_null is not None:
          |            # An arrow null in a cast float column is a true null, not NaN.
          |            _v = _v.astype(object)
          |            _v[_fast_null] = None
          |        if _any_na and not _na_done:
          |            _mv = None if (_arrow or _from_arrow) else _boxed_na(_s, _na)
          |            if _mv is None:
          |                pass
          |            elif isinstance(_mv, float) and _mv != _mv:
          |                _masked = True
          |                _v = _v.astype(object)
          |                _v[_na] = _NAN_SENT
          |            else:
          |                _v = _v.astype(object)
          |                _v[_na] = str(_mv)
          |        _cols[_c] = _v
          |    return _pd.DataFrame(_cols, index=_df.index, copy=False), _masked
          |class _TailWriter(object):
          |    # to_json(lines=True) does not promise a trailing newline across pandas
          |    # versions; remember the last character written so one can be added.
          |    __slots__ = ("f", "last")
          |    def __init__(self, _f):
          |        self.f = _f
          |        self.last = ""
          |    def write(self, _s):
          |        if _s:
          |            self.last = _s[-1]
          |        return self.f.write(_s)
          |# Rows per to_json call. A batch is serialised in slices so the JSON text
          |# (and the normalised copy behind it) never scales with the batch size:
          |# a 100,000-row frame costs the same transient memory as a 10,000-row one.
          |_WRITE_CHUNK = 10000
          |def _write_frame(_df, _f, _arrow=False, _nulls=None):
          |    _rows = len(_df.index)
          |    if _rows > _WRITE_CHUNK:
          |        for _i in range(0, _rows, _WRITE_CHUNK):
          |            _slice = None if not _nulls else {_k: _m[_i:_i + _WRITE_CHUNK] for _k, _m in _nulls.items()}
          |            _write_chunk(_df.iloc[_i:_i + _WRITE_CHUNK], _f, _arrow, _slice)
          |        return
          |    _write_chunk(_df, _f, _arrow, _nulls)
          |def _write_chunk(_df, _f, _arrow, _nulls):
          |    _n, _masked = _normalise_frame(_df, _arrow, _nulls)
          |    if _masked:
          |        _txt = _n.to_json(None, orient="records", lines=True, double_precision=15, force_ascii=True)
          |        _txt = _txt.replace('"\\u0000DTNaN\\u0000"', "NaN")
          |        _txt = _txt.replace('"\\u0000DTInf\\u0000"', "Infinity")
          |        _txt = _txt.replace('"\\u0000DT-Inf\\u0000"', "-Infinity")
          |        if not _txt.endswith("\n"):
          |            _txt += "\n"
          |        _f.write(_txt)
          |    else:
          |        _w = _TailWriter(_f)
          |        _n.to_json(_w, orient="records", lines=True, double_precision=15, force_ascii=True)
          |        if _w.last != "\n":
          |            _f.write("\n")
          |def _write_batch(_kind, _b, _limit, _f):
          |    # Writes one batch as its rows and returns the number of rows written.
          |    # `_limit` is the remaining test-mode row budget (None = no limit).
          |    global _dicts
          |    _arrow = _kind == "arrow"
          |    _nulls = None
          |    if _kind == "arrow":
          |        if _limit is not None and _b.num_rows > _limit:
          |            _b = _b.slice(0, _limit)
          |        if _b.num_rows == 0:
          |            return 0
          |        # Which cells of a NUMERIC column are arrow nulls (not NaN). to_pandas
          |        # loses that distinction — and promotes an int column with nulls to
          |        # float64 — so the masks are taken from the arrow object itself.
          |        _nulls = {}
          |        for _ci, _cn in enumerate(_b.schema.names):
          |            try:
          |                _col = _b.column(_ci)
          |                if _col.null_count and str(_col.type).startswith(("int", "uint", "float", "double", "half")):
          |                    _nulls[str(_cn)] = _col.is_null().to_numpy(zero_copy_only=False)
          |            except Exception:
          |                pass
          |        # integer_object_nulls keeps an int column with nulls as Python ints
          |        # (object dtype) instead of floats, so 1 does not become 1.0.
          |        _src = _b
          |        try:
          |            _b = _b.to_pandas(integer_object_nulls=True)
          |        except TypeError:
          |            _b = _b.to_pandas()
          |        # to_pandas only round-trips plain numeric / bool / string / timestamp
          |        # types faithfully: it boxes a list cell as a numpy array, a duration
          |        # as timedelta64, a dictionary as a Categorical, and so on, none of
          |        # which encode like the row path's to_pylist(). Every other arrow type
          |        # is therefore taken straight from to_pylist() as object cells — the
          |        # values the row path itself yields — and encoded per value.
          |        import pandas as _pd
          |        for _ci, _cn in enumerate(_src.schema.names):
          |            try:
          |                _col = _src.column(_ci)
          |                if not str(_col.type).startswith(_ARROW_PLAIN):
          |                    _b[str(_cn)] = _pd.Series(_col.to_pylist(), index=_b.index, dtype=object)
          |            except Exception:
          |                pass
          |        _kind = "frame"
          |    if _kind == "frame":
          |        if _limit is not None and len(_b.index) > _limit:
          |            _b = _b.iloc[:_limit]
          |        _n = len(_b.index)
          |        if _n == 0:
          |            return 0
          |        _b = _b.copy(deep=False)
          |        _b.columns = _b.columns.map(str)
          |        if not _b.columns.is_unique:
          |            _dupes = sorted({_c for _c in _b.columns if list(_b.columns).count(_c) > 1})
          |            raise ValueError("batch has duplicate column names: " + ", ".join(_dupes))
          |        if _dicts:
          |            for _c in _b.columns:
          |                if _c not in _columns:
          |                    _columns[_c] = True
          |        _write_frame(_b, _f, _arrow, _nulls)
          |        return _n
          |    # rows / cells: the existing per-row encoder, so a list[dict] batch is
          |    # byte-identical to yielding its rows one at a time.
          |    _n = 0
          |    for _row in _b:
          |        if _limit is not None and _n >= _limit:
          |            break
          |        if isinstance(_row, dict):
          |            _row = {str(_k): _v for _k, _v in _row.items()}
          |            if _dicts:
          |                for _k in _row:
          |                    if _k not in _columns:
          |                        _columns[_k] = True
          |        elif _dict_lane:
          |            continue
          |        else:
          |            _dicts = False
          |        _f.write(json.dumps(_row, default=str, separators=(",", ":")))
          |        _f.write("\n")
          |        _n += 1
          |    return _n
          |# Iterator lane (taps survive large sources): fetch() may `yield` records or
          |# return any iterator. A one-item lookahead sniffs the type exactly like the
          |# list branch; the rest streams in one pass. str / bytes / dict / list /
          |# tuple keep their own branches below — only real iterators come here.
          |if not isinstance(result, (list, tuple, str, bytes, dict)) and hasattr(result, "__next__"):
          |    _iter_src = result
          |    try:
          |        _first = next(_iter_src)
          |    except StopIteration:
          |        data_type = "json"
          |        _records = iter(())
          |        _dict_lane = True
          |    else:
          |        # A BATCH first item types the run from its first ROW, exactly as a
          |        # row does; an empty first batch types json (dict lane) and the
          |        # wrapper keeps pulling.
          |        _fk = _batch_kind(_first)
          |        _sniff = _batch_first_row(_fk, _first) if _fk is not None else _first
          |        if _fk is not None and _sniff is None:
          |            data_type = "json"
          |            _dict_lane = True
          |        elif isinstance(_sniff, dict) and 'uri' in _sniff and 'content' in _sniff:
          |            data_type = "document"
          |        elif isinstance(_sniff, dict):
          |            data_type = "json"
          |            _dict_lane = True
          |        elif isinstance(_sniff, (list, tuple)):
          |            data_type = "csv"
          |        else:
          |            data_type = "json"
          |        _records = itertools.chain((_first,), _iter_src)
          |    # Test mode caps the ITERATOR lane at N ROWS (exactly enough items pulled
          |    # to fill it, then the generator is closed so its finally runs) — a batch
          |    # is sliced to the remaining budget, so a 10,000-row batch under limit 20
          |    # writes 20 rows and costs ONE pull. A list is never truncated.
          |    _tl = os.environ.get("DATRIS_TAP_TEST_LIMIT", "").strip()
          |    if _tl.isdigit() and int(_tl) > 0:
          |        _remaining = int(_tl)
          |elif isinstance(result, list) and len(result) > 0 and isinstance(result[0], dict) and 'uri' in result[0] and 'content' in result[0]:
          |    # Document tap: list of {uri, filename, content (base64), ...}
          |    data_type = "document"
          |    _records = result
          |elif isinstance(result, list) and len(result) > 0 and isinstance(result[0], dict):
          |    data_type = "json"
          |    _records = result
          |    _dict_lane = True
          |elif isinstance(result, list) and len(result) > 0 and isinstance(result[0], (list, tuple)):
          |    data_type = "csv"
          |    _records = result
          |elif isinstance(result, str):
          |    trimmed = result.strip()
          |    if trimmed.startswith("<?xml") or trimmed.startswith("<"):
          |        data_type = "xml"
          |    elif trimmed.startswith("{") or trimmed.startswith("["):
          |        data_type = "json"
          |    else:
          |        data_type = "text"
          |elif isinstance(result, list):
          |    data_type = "json"
          |    _records = result
          |else:
          |    data_type = "json"
          |_out_path = os.environ.get("DATRIS_TAP_OUTPUT")
          |if _out_path:
          |    # File path (streaming-pipeline Phase 4): the records go to the file the
          |    # platform named, one compact JSON value per line, and stdout carries only
          |    # a small envelope {type, count, columns, state}. The whole-payload JSON
          |    # string is never built. The file is created even for 0 records. It is
          |    # opened for write only (a FIFO in the sidecar) and never removed here.
          |    # `columns` is the union of record keys in first-seen order for a list of
          |    # dicts, [] for any other list, and null for a single value — so the
          |    # platform can tell a record list from one object without re-reading.
          |    _count = 0
          |    _columns = None
          |    # Progress reporting for the iterator lane: a long stream says how far it
          |    # got, so a timed-out run reads as "healthy, too long" rather than silent.
          |    # Gated at every 100,000 records or 30 s, and the clock is only read every
          |    # 1,000 rows, so the per-row cost is one modulo. The list lane prints none.
          |    _next_prog = 100000
          |    _last_prog = _t0
          |    with open(_out_path, "w", encoding="utf-8", newline="") as _f:
          |        if _records is not None:
          |            # One pass, whether _records is a list or a streaming iterator:
          |            # write the row, count it, grow the columns union, stringify
          |            # dict keys per row (Timestamp / numpy keys). The whole result
          |            # is never held here.
          |            _columns = {}
          |            _dicts = True
          |            for _row in _records:
          |                # Batches come from the ITERATOR lane only: a returned list keeps
          |                # every shape it has today, and a row-only stream pays one
          |                # isinstance check.
          |                _bk = None if (_iter_src is None or isinstance(_row, dict)) else _batch_kind(_row)
          |                if _bk is not None:
          |                    # A batch is written as its ROWS: _count stays exact per
          |                    # row, so the progress line and the test limit are blind
          |                    # to how the script chose to group them.
          |                    _batches_seen += 1
          |                    _wrote = _write_batch(_bk, _row, _remaining, _f)
          |                    _count += _wrote
          |                    if _iter_src is not None and _wrote > 0:
          |                        _now = time.time()
          |                        if _count >= _next_prog or _now - _last_prog >= 30:
          |                            print(f"[wrapper] streamed {_count} records ({_now - _t0:.0f} s)", file=sys.stderr, flush=True)
          |                            _next_prog = _count + 100000
          |                            _last_prog = _now
          |                    if _remaining is not None:
          |                        _remaining -= _wrote
          |                        if _remaining <= 0:
          |                            break
          |                    continue
          |                # A non-batch item consumes exactly one row of the budget,
          |                # dropped or not — what itertools.islice did before.
          |                if _remaining is not None:
          |                    _remaining -= 1
          |                _skip = False
          |                if isinstance(_row, dict):
          |                    _row = {str(_k): _v for _k, _v in _row.items()}
          |                    if _dicts:
          |                        for _k in _row:
          |                            if _k not in _columns:
          |                                _columns[_k] = True
          |                elif _dict_lane:
          |                    _skip = True
          |                else:
          |                    _dicts = False
          |                if not _skip:
          |                    _f.write(json.dumps(_row, default=str, separators=(",", ":")))
          |                    _f.write("\n")
          |                    _count += 1
          |                    if _iter_src is not None and _count % 1000 == 0:
          |                        _now = time.time()
          |                        if _count >= _next_prog or _now - _last_prog >= 30:
          |                            print(f"[wrapper] streamed {_count} records ({_now - _t0:.0f} s)", file=sys.stderr, flush=True)
          |                            _next_prog = _count + 100000
          |                            _last_prog = _now
          |                if _remaining is not None and _remaining <= 0:
          |                    break
          |            _columns = list(_columns) if _dicts else []
          |            if _iter_src is not None:
          |                if hasattr(_iter_src, "close"):
          |                    _iter_src.close()
          |                _elapsed = time.time() - _t0
          |        elif data_type in ("xml", "text"):
          |            # Verbatim, not JSON-quoted. A raw 0x1E byte is stripped: it is the
          |            # sidecar's record/trailer separator and can never be payload.
          |            _f.write(result.replace("\x1e", ""))
          |            _count = 1
          |        else:
          |            # A single JSON value (dict, scalar) is one line, count 1. A string
          |            # that merely looks like JSON stays a string, as on the inline path,
          |            # where it counts as 0 records.
          |            _f.write(json.dumps(result, default=str, separators=(",", ":")))
          |            _f.write("\n")
          |            _count = 0 if isinstance(result, str) else 1
          |    if isinstance(_columns, list):
          |        print(f"[wrapper] fetch() returned {_count} {data_type} record(s) in {_elapsed:.2f}s", file=sys.stderr, flush=True)
          |    else:
          |        print(f"[wrapper] fetch() returned 1 {data_type} payload in {_elapsed:.2f}s", file=sys.stderr, flush=True)
          |    if _batches_seen:
          |        _bl = f"[wrapper] batch lane: {_batches_seen} batch(es)"
          |        if _ARROW_FAST[0] or _ARROW_SLOW[0]:
          |            # Diagnostics only (never parsed): how many arrow-BACKED columns
          |            # took the vectorised path, counted per column per write chunk.
          |            _bl += f"; arrow-backed columns: {_ARROW_FAST[0]} fast / {_ARROW_SLOW[0]} per-value"
          |        print(_bl, file=sys.stderr, flush=True)
          |    envelope = {"type": data_type, "count": _count, "columns": _columns}
          |else:
          |    # Inline path (no DATRIS_TAP_OUTPUT): the whole payload rides on stdout as
          |    # `data`, exactly as before the file path existed. It is heap-bound by
          |    # construction, so an iterator is materialised here (only the file path
          |    # streams); the stderr note says why.
          |    if _iter_src is not None:
          |        print("[wrapper] DATRIS_TAP_OUTPUT is not set: fetch() returned an iterator, materializing it in memory (set DATRIS_TAP_OUTPUT to stream it to a file)", file=sys.stderr, flush=True)
          |        result = list(itertools.islice(_records, _remaining)) if _remaining is not None else list(_records)
          |        if hasattr(_iter_src, "close"):
          |            _iter_src.close()
          |        # Batches are materialised into dict rows here, exactly as the
          |        # iterator itself is: the inline envelope shape never changes.
          |        _flat = []
          |        for _item in result:
          |            _bk = None if isinstance(_item, dict) else _batch_kind(_item)
          |            if _bk is None:
          |                _flat.append(_item)
          |                continue
          |            _batches_seen += 1
          |            if _bk == "frame":
          |                _flat.extend(_item.to_dict("records"))
          |            elif _bk == "arrow":
          |                _flat.extend(_item.to_pylist())
          |            else:
          |                _flat.extend(_item)
          |        result = _flat[:_remaining] if _remaining is not None else _flat
          |        _records = result
          |        _elapsed = time.time() - _t0
          |    if _dict_lane:
          |        # Normalize dict keys to strings for the whole-payload json.dumps
          |        # (handles Timestamp, numpy keys); non-dict rows are dropped as before.
          |        result = [{str(k): v for k, v in row.items()} for row in result if isinstance(row, dict)]
          |        _records = result
          |    if data_type == "document":
          |        data = json.dumps(result, default=str)
          |    elif data_type == "json" and _records is not None and len(_records) > 0 and isinstance(_records[0], dict):
          |        data = json.dumps(result, default=str)
          |    else:
          |        data = json.dumps(result)
          |    # Lifecycle summary on stderr - visible in tap-run logs whether the script
          |    # printed anything or not.
          |    if data_type in ("json", "csv", "document") and isinstance(json.loads(data), list):
          |        _count = len(json.loads(data))
          |        print(f"[wrapper] fetch() returned {_count} {data_type} record(s) in {_elapsed:.2f}s", file=sys.stderr, flush=True)
          |    else:
          |        print(f"[wrapper] fetch() returned 1 {data_type} payload in {_elapsed:.2f}s", file=sys.stderr, flush=True)
          |    if _batches_seen:
          |        # No arrow-column counters here: the inline path flattens a batch with
          |        # to_dict("records") / to_pylist() and never reaches _normalise_frame.
          |        print(f"[wrapper] batch lane: {_batches_seen} batch(es)", file=sys.stderr, flush=True)
          |    envelope = {"type": data_type, "data": json.loads(data) if data_type in ("json", "csv", "document") else data}
          |# Incremental-sync state: a script that wants the platform to remember its
          |# position sets a module-global dict DATRIS_STATE inside fetch(). Absent or
          |# non-dict -> no state key, and the previously committed state stays put.
          |_new_state = getattr(mod, "DATRIS_STATE", None)
          |if _new_state is not None and not isinstance(_new_state, dict):
          |    print(f"[wrapper] DATRIS_STATE ignored: expected dict, got {type(_new_state).__name__}", file=sys.stderr, flush=True)
          |    _new_state = None
          |if _new_state is not None:
          |    envelope["state"] = json.loads(json.dumps(_new_state, default=str))
          |    print("[wrapper] fetch() emitted state: " + json.dumps(envelope["state"], default=str)[:200], file=sys.stderr, flush=True)
          |print(json.dumps(envelope), file=_real_stdout, flush=True)
          |""".stripMargin

    // State blobs are cursors, not data stores. Anything near this size is a
    // script bug (e.g. stuffing records into DATRIS_STATE) — fail loudly rather
    // than silently persisting an ever-growing document to Mongo.
    private val MaxStateBytes: Int = 64 * 1024

    // Per-run params are validated against this pattern so they cleanly map onto
    // env var names (DATRIS_TAP_PARAM_<key>). Reject anything else so we never
    // silently drop a param or generate an invalid env var.
    private val ParamKeyPattern = "^[A-Za-z_][A-Za-z0-9_]*$".r

    def run(
        tapConfig: TapConfig,
        testLimit: Int = 0,
        params: Map[String, String] = Map.empty,
        previousState: String = null,
        mode: String = "run",
        scriptOverride: String = null,
        heldTo: ai.datris.auth.TapRunTokens.HeldTo = ai.datris.auth.TapRunTokens.HeldTo()
    ): TapScriptResult = {
        // HTTP taps run zero code on the platform: the "script" is a user-hosted
        // endpoint speaking the same envelope contract, so the entire Python lane
        // (storage read, wrapper, venv/pip, sidecar, secret-field inference) is
        // skipped and everything downstream of the envelope is shared.
        if (tapConfig.isHttp) return runHttp(tapConfig, testLimit, params, previousState, mode)

        logger.info("TapScriptRunner: executing tap: " + tapConfig.name)

        // Step 1: Read script from its storage backend (MinIO or code repo) —
        // unless the caller supplies the text (an unsaved candidate script the
        // recovery agent's scratch lane rehearses). Same wrapper, venv, sidecar
        // and cap either way.
        val scriptContent = Option(scriptOverride).orElse(TapCodeStore.forTap(tapConfig).readScript(tapConfig)).getOrElse(
            throw new DatrisException(
                if (
                    tapConfig.scriptStorage != "github" && tapConfig.scriptPath != null && tapConfig.scriptPath.nonEmpty &&
                    !ai.datris.api.TapReferenceRules.builtInInArea(tapConfig.scriptPath)
                )
                    // The built-in store reads only the tap script area (rule 6).
                    "Tap script is outside the tap script area (" + ai.datris.api.TapReferenceRules.TapArea + "; path: " + tapConfig.scriptPath +
                        "), so it is not read. Open Edit Tap and store the script again, then save the tap."
                else
                    "Tap script is missing from " +
                        (if (tapConfig.scriptStorage == "github") "the code repository (path: " + tapConfig.scriptRepoPath + ")"
                         else "object storage (path: " + tapConfig.scriptPath + ")") +
                        ". Open Edit Tap and regenerate the script, or paste a new one."
            )
        )
        runScript(tapConfig, scriptContent, testLimit, params, previousState, mode, heldTo)
    }

    /** Spec seam for the sidecar hand-off: when non-null, [[runScript]] calls
      * it with (tap, the exact script text about to execute, mode) instead of
      * the wrapper / venv / sidecar. Production leaves it null. */
    @volatile private[util] var executeOverride: (TapConfig, String, String) => TapScriptResult = null

    /** Spec seam: when non-null, [[runScript]] hands it who the run's callback
      * token is held to before the script executes. Production leaves it null. */
    @volatile private[util] var heldToObserver: ai.datris.auth.TapRunTokens.HeldTo => Unit = null

    /** Element-at-a-time re-serialization must not alter the data (same
      * settings as PayloadStager): keep nulls, keep `<`/`>`/`&` unescaped. */
    private val stagingGson = new GsonBuilder().serializeNulls().disableHtmlEscaping().create()

    /** Token-directory name of a staged tap payload, or null. */
    private[util] def stagingTokenOf(staged: StagedPayload): String =
        if (staged == null || staged.path == null) null
        else Option(Paths.get(staged.path).getParent).map(_.getFileName.toString).orNull

    /** Drop the tap run's own staging directory (the one `runScript` / `runHttp`
      * bound). Called by TapRunner after the last StreamNotifier hand-off, and by
      * the API layer after a test-mode preview. Never throws. */
    def release(result: TapScriptResult): Unit =
        if (result != null) StagingArea.delete(stagingTokenOf(result.staged))

    /** The body of [[run]] after the storage read: secret/env assembly, execution
      * (sidecar or in-process), envelope parsing and staging. Binds its own
      * StagingArea token — a failed run leaves nothing under the staging root. */
    private[util] def runScript(
        tapConfig: TapConfig,
        scriptContent: String,
        testLimit: Int = 0,
        params: Map[String, String] = Map.empty,
        previousState: String = null,
        mode: String = "run",
        heldTo: ai.datris.auth.TapRunTokens.HeldTo = ai.datris.auth.TapRunTokens.HeldTo()
    ): TapScriptResult = {
        val observer = heldToObserver
        if (observer != null) observer(heldTo)
        val hook = executeOverride
        if (hook != null) return hook(tapConfig, scriptContent, mode)
        val tapToken = "tap-" + java.util.UUID.randomUUID().toString
        // What revoking the run's platform token answered: whether the script
        // presented it on the callback during the run, and what it refused.
        var usedCallback = false
        var refusals: List[ai.datris.auth.TapRunTokens.Refusal] = Nil
        var limitRead = false
        var goneRead = false
        val result =
            StagingArea.withToken(tapToken)(runScriptStaged(
                tapConfig,
                scriptContent,
                testLimit,
                params,
                previousState,
                mode,
                (used, refused, byLimit, byGone) => { usedCallback = used; refusals = refused; limitRead = byLimit; goneRead = byGone },
                heldTo
            ))
        if (result.error != null) StagingArea.delete(tapToken)
        val marked = if (usedCallback) result.copy(usedCallback = true) else result
        val withRefusals = if (refusals.nonEmpty) marked.copy(callbackRefusals = refusals.map(_.line)) else marked
        val withLimit = if (limitRead || refusals.exists(_.byLimit)) withRefusals.copy(limitRefusedReads = true) else withRefusals
        if (goneRead || refusals.exists(_.byGoneAuthor)) withLimit.copy(goneAuthorRefusedReads = true) else withLimit
    }

    private def runScriptStaged(
        tapConfig: TapConfig,
        scriptContent: String,
        testLimit: Int,
        params: Map[String, String],
        previousState: String,
        mode: String,
        usedCallback: (Boolean, List[ai.datris.auth.TapRunTokens.Refusal], Boolean, Boolean) => Unit,
        heldTo: ai.datris.auth.TapRunTokens.HeldTo
    ): TapScriptResult = {
        // Which ceiling this execution runs under, and the knob that raises it.
        val timeout = timeoutFor(mode)
        // Step 2: Write script and wrapper to temp files
        val scriptFile: Path = Files.createTempFile("tap_script_", ".py")
        val wrapperFile: Path = Files.createTempFile("tap_wrapper_", ".py")

        // Tracks secret values across the try block so the catch handler can mask
        // them out of any exception message before storing it on TapScriptResult.
        // Populated once secretEnvVars is computed inside the try.
        var secretValuesForMasking: Seq[String] = Seq.empty

        // venv holding any tap-declared extra packages (Phase 5); cleaned up in finally.
        // None when the tap declares no extras and the run uses the system python3.
        var venvDir: Option[Path] = None

        // Per-run credential for the platform callback (see TapRunTokens). Minted
        // here, revoked in finally — it must not outlive the run.
        var platformToken: String = null

        // Secret field(s) the script requires (reads from the env with no fallback)
        // that the referenced secret does NOT provide. Carried out on TapScriptResult
        // so TapRunner can turn an otherwise-graceful 0-record run into a failure with
        // a precise cause. We do NOT fail before running on this — a successful run
        // proves the script had what it needed, so the signal is only acted on when
        // the run also produced no records (see TapRunner).
        var detectedMissingSecretFields: Seq[String] = Nil

        // Time spent waiting for a free sidecar slot (runner answered busy). Set by
        // executeViaRunner, carried on success and failure results alike.
        var queuedMs: Long = 0L

        // Where the wrapper writes its records (DATRIS_TAP_OUTPUT): a file in the
        // tap run's staging directory. The sidecar streams into it; in-process the
        // wrapper writes it directly.
        val outputPath: Path = StagingArea.newFile("tap", StagedFormat.NdJson)

        try {
            // Step 4: Load secrets as env vars if configured.
            // A tap that DECLARES a secret but whose secret is missing or empty is a
            // misconfiguration, not a no-op: the script would run unauthenticated and
            // typically returns 0 rows and exits cleanly, which would otherwise be
            // recorded as a graceful `no_records` success — hiding the real cause (a
            // deleted/empty credential). Fail loudly instead, mirroring how every other
            // subsystem (StartupRunner, the vector loaders, etc.) treats a missing secret.
            // Only the secret NAME appears in the message — never a value.
            val secretEnvVars: Seq[(String, String)] = if (tapConfig.secretName != null && tapConfig.secretName.nonEmpty) {
                SecretNames.requireNotServerManaged(tapConfig.secretName)
                val secretPath = DatrisEnvironment.current.environment + "/" + tapConfig.secretName
                logger.info("TapScriptRunner: loading secrets from: " + secretPath)
                val secretMap = SecretsUtil.getSecretMap(secretPath)
                TapScriptRunner.requireTapScopedSecret(tapConfig, secretMap)
                val fields = secretMap
                    .map(_.asScala.filterNot(_._1 == "_type").toSeq)
                    .getOrElse(Seq.empty)
                if (fields.isEmpty)
                    throw new DatrisException(
                        "Tap references secret '" + tapConfig.secretName + "' but no credentials were injected — " +
                            "the secret is missing or empty in the vault. The script would run unauthenticated and silently " +
                            "return no data. Recreate the secret under Configuration → Secrets with the field(s) the tap " +
                            "expects, or update the tap to reference an existing secret."
                    )
                // The secret exists but may be missing a SPECIFIC field the script reads
                // (e.g. it has FOO but the script needs POLYGON_API_KEY). We can't know
                // per-tap required fields from a schema, so we infer them from the script's
                // own no-fallback env reads. To stay false-positive-free we only flag when
                // the secret provides NONE of those fields — an unambiguous wrong/stale
                // secret. If it provides at least one, the rest are likely optional, so we
                // stay quiet rather than risk failing a legitimate no-data run. Recorded
                // here, acted on by TapRunner only if the run also returns 0 records.
                val required = requiredSecretFields(scriptContent)
                if (required.nonEmpty && required.intersect(fields.map(_._1).toSet).isEmpty)
                    detectedMissingSecretFields = required.toSeq.sorted
                fields
            } else Seq.empty

            // Always inject Datris platform env vars so scripts can call back into the platform.
            // The install's MongoDB data database.
            val mongoDatabase = DatrisEnvironment.current.mongoDbConfig.database
            // Platform callback host: in-process the tap runs in the datris container, so
            // localhost reaches the server. In the sidecar runner the tap is in a different
            // container, so localhost is the runner itself — use the datris service name
            // (reachable on tap-net), overridable via TAP_RUNNER_CALLBACK_HOST.
            val platformHost = if (useTapRunner) tapRunnerCallbackHost else "localhost"
            // Per-run token so the callback authenticates when API keys are on.
            // The wrapper attaches it to platform-host requests automatically;
            // it resolves server-side to a read-only `tap:<name>` identity.
            platformToken = ai.datris.auth.TapRunTokens.issue(
                tapConfig.name,
                None,
                timeout.seconds + 60,
                heldTo
            )
            val platformEnvVars = Seq(
                "DATRIS_POSTGRES_DATABASE" -> DatrisEnvironment.current.postgresDatabase,
                "DATRIS_MONGODB_DATABASE" -> mongoDatabase,
                "DATRIS_PLATFORM_HOST" -> platformHost,
                "DATRIS_PLATFORM_PORT" -> "8080",
                "DATRIS_PLATFORM_TOKEN" -> platformToken
            )
            // Test-only sample cap. Only set when the UI Test Script checkbox is
            // enabled. Cron/manual runs never get this env var, so the script's
            // fetch() reads everything.
            val testLimitEnvVars: Seq[(String, String)] =
                if (testLimit > 0) Seq("DATRIS_TAP_TEST_LIMIT" -> testLimit.toString) else Seq.empty

            // Per-run params from run_tap(params={...}). Surfaced to the script
            // as DATRIS_TAP_PARAM_<key> env vars — agent can drive parameterized
            // runs (date range, id list, page cursor) without rewriting the
            // tap secret on every call. Scheduled cron runs supply no params, so
            // scripts must apply sensible defaults when the env var is absent.
            val paramEnvVars: Seq[(String, String)] = params.toSeq.flatMap { case (k, v) =>
                val key = if (k == null) "" else k.trim
                if (key.isEmpty) None
                else if (ParamKeyPattern.findFirstIn(key).isEmpty)
                    throw new DatrisException(
                        "Invalid tap param key '" + key + "'. Keys must match [A-Za-z_][A-Za-z0-9_]* " +
                            "so they map cleanly onto env var names. Got: " + key
                    )
                else Some("DATRIS_TAP_PARAM_" + key -> (if (v == null) "" else v))
            }
            // Incremental-sync state committed by the last successful run. Injected in
            // test mode too (a test should exercise the same window a real run would),
            // but only real runs ever COMMIT new state (TapRunner gates on push).
            val stateEnvVars: Seq[(String, String)] =
                if (previousState != null && previousState.nonEmpty) Seq("DATRIS_TAP_STATE" -> previousState)
                else Seq.empty
            val allEnvVars = platformEnvVars ++ testLimitEnvVars ++ paramEnvVars ++ stateEnvVars ++ secretEnvVars

            // Step 5: Execute the wrapper — isolated sidecar (compose/prod default) or
            // in-process (sbt/IDE, or USE_TAP_RUNNER=false). Same allEnvVars and envelope.
            // The platform token is masked like any other secret so it never
            // surfaces in run logs or error messages.
            val secretValues = secretEnvVars.map(_._2) :+ platformToken
            secretValuesForMasking = secretValues
            val (rawOutput, rawLogs) =
                if (useTapRunner) {
                    executeViaRunner(scriptContent, allEnvVars, tapConfig.packages, timeout, secretValues, outputPath, ms => queuedMs = ms)
                } else {
                    warnInProcess("tap " + tapConfig.name)
                    // In-process path: materialize the script/wrapper, install any extra
                    // packages into a throwaway venv, and run with the chosen interpreter.
                    Files.write(scriptFile, scriptContent.getBytes("UTF-8"))
                    Files.write(wrapperFile, WRAPPER_TEMPLATE.getBytes("UTF-8"))
                    venvDir = installPackages(tapConfig)
                    val python = venvDir.map(_.resolve("bin").resolve("python3").toString).getOrElse("python3")
                    executeWithTimeout(
                        python,
                        wrapperFile.toString,
                        scriptFile.toString,
                        timeout,
                        allEnvVars :+ ("DATRIS_TAP_OUTPUT" -> outputPath.toString),
                        secretValues,
                        outputPath
                    )
                }
            // Mask secret values in logs before they're persisted (TapRunLog), surfaced via
            // get_tap_logs / the run-history UI, or echoed to the platform's own logger.
            // A script's print() that incidentally includes an API key would otherwise leak
            // through the run history to anyone with tap access.
            val logs = if (rawLogs.nonEmpty) maskSecrets(rawLogs, secretValues) else rawLogs
            logger.info("TapScriptRunner: script executed, envelope length: " + rawOutput.length + " chars")
            if (logs.nonEmpty) logger.info("TapScriptRunner: script logs:\n" + logs)

            // Disk budget on what the wrapper wrote (the sidecar and in-process paths
            // already stop a run mid-write; this covers the final size).
            val writtenBytes = if (Files.exists(outputPath)) Files.size(outputPath) else 0L
            if (StagingArea.overBudget(writtenBytes)) throw new DatrisException(StagingArea.budgetExceededMessage(writtenBytes))

            // Step 5: Parse the envelope — only {type, count, columns, state} (the
            // records are in outputPath). An older runner still answers with the
            // inline `data` envelope, which is staged from the string instead.
            val envelope: JsonObject =
                try JsonParser.parseString(rawOutput).getAsJsonObject
                catch {
                    case _: Exception =>
                        throw new DatrisException(
                            "Tap script produced no result envelope on stdout (the wrapper exited before it could report). " +
                                "stdout: " + maskSecrets(rawOutput.take(300), secretValues)
                        )
                }
            val dataType = Option(envelope.get("type")).filter(e => e.isJsonPrimitive).map(_.getAsString).getOrElse("json")

            // Optional incremental-sync state emitted by the script (wrapper puts it on
            // the envelope only when the script set a dict DATRIS_STATE). Extracted with
            // JsonParser — NOT via a gson Map — so number literals survive verbatim: a
            // Map path turns every JSON number into a Double and would re-serialize an
            // integer cursor 1785850779844 as 1785850779844.0, which a script
            // interpolating it into a source URL would send malformed. Oversized state
            // is a script bug — a cursor should be bytes, not a payload.
            val newStateJson: String = extractStateJson(rawOutput)
            if (newStateJson != null && newStateJson.length > MaxStateBytes) {
                throw new DatrisException(
                    "Tap script emitted a DATRIS_STATE blob of ~" + (newStateJson.length / 1024) +
                        " KB (limit " + (MaxStateBytes / 1024) + " KB). State is a cursor for the next run — " +
                        "a timestamp, an id watermark, a page token — not a place to store records. " +
                        "Reduce DATRIS_STATE to the minimal position marker the next run needs."
                )
            }

            val (staged, columnsHint): (StagedPayload, Option[List[String]]) =
                if (envelope.has("data")) {
                    // Legacy inline envelope (older datris-tap-runner): stage the data element.
                    Files.deleteIfExists(outputPath)
                    (stageInlineData(envelope.get("data"), dataType), None)
                } else {
                    if (!Files.exists(outputPath))
                        throw new DatrisException("Tap script reported a result but wrote no output file (" + outputPath.getFileName + ")")
                    val count = Option(envelope.get("count")).filter(_.isJsonPrimitive).map(_.getAsLong).getOrElse(0L)
                    val columns: Option[List[String]] = Option(envelope.get("columns"))
                        .filter(_.isJsonArray)
                        .map(_.getAsJsonArray.asScala.map(_.getAsString).toList)
                    (describeStagedOutput(outputPath, dataType, count, isList = columns.isDefined), columns)
                }
            val recordCount = if (dataType == "json" || dataType == "csv" || dataType == "document") staged.rowCount.toInt else 1

            // For CSV-shaped data: normalize column names so they pass PipelineValidatorUtil
            // (which only allows [A-Za-z0-9_]+) and so downstream SQL doesn't need quoting.
            // Rewrites BOTH the records (key by key) and the extracted columns array.
            // No-op for json/xml/text — those go to mongo destinations as raw blobs.
            val (normalizedStaged, columns): (StagedPayload, java.util.List[String]) =
                if (dataType == "csv" && recordCount > 0) normalizeCsvColumns(staged, columnsHint)
                else (staged, null)

            logger.info("TapScriptRunner: dataType=" + dataType + ", fetched " + recordCount + " records" +
                (if (columns != null) ", columns=" + columns else ""))

            TapScriptResult(
                normalizedStaged,
                recordCount,
                null,
                if (logs.nonEmpty) logs else null,
                dataType,
                columns,
                missingSecretFields = detectedMissingSecretFields,
                newState = newStateJson,
                queuedMs = queuedMs
            )
        } catch {
            case e: TapTimeoutException =>
                // A timeout keeps what the script produced: the masked logs a successful
                // run would have reported, and the records that reached the staging file
                // before the kill (partial — nothing landed, TapRunner leaves
                // lastRunRecordCount at 0). Must come before the generic DatrisException
                // case below, which drops both.
                val masked = if (secretValuesForMasking.nonEmpty) maskSecrets(e.getMessage, secretValuesForMasking) else e.getMessage
                val maskedLogs = if (secretValuesForMasking.nonEmpty) maskSecrets(e.logs, secretValuesForMasking) else e.logs
                logger.error("TapScriptRunner failed: " + masked)
                if (maskedLogs != null && maskedLogs.nonEmpty) logger.info("TapScriptRunner: script logs:\n" + maskedLogs)
                TapScriptResult(
                    null,
                    e.partialRecords.toInt,
                    masked,
                    if (maskedLogs != null && maskedLogs.nonEmpty) maskedLogs else null,
                    queuedMs = queuedMs
                )
            case e: DatrisException =>
                // DatrisException messages constructed inside this method are already
                // masked at throw time (executeWithTimeout). Re-mask defensively in case a
                // future code path forgets — maskSecrets is a no-op when the input has no
                // secret substrings.
                val masked = failureText(e, secretValuesForMasking)
                logger.error("TapScriptRunner failed: " + masked)
                TapScriptResult(null, 0, masked, queuedMs = queuedMs)
            case e: Exception =>
                logger.error("TapScriptRunner failed", e)
                val masked = failureText(e, secretValuesForMasking)
                TapScriptResult(null, 0, masked, queuedMs = queuedMs)
        } finally {
            val (used, refused, limitRead, goneRead) = ai.datris.auth.TapRunTokens.revokeWithReadFlags(platformToken)
            usedCallback(used, refused, limitRead, goneRead)
            Files.deleteIfExists(scriptFile)
            Files.deleteIfExists(wrapperFile)
            venvDir.foreach(deleteRecursively)
        }
    }

    /** Describe the file the wrapper wrote as a staged payload. Record lists are
      * NDJSON with `arraySource`; a single JSON value is one NDJSON line without
      * it; xml / text are verbatim with rowCount 1. The file is renamed to the
      * format's extension. */
    private def describeStagedOutput(outputPath: Path, dataType: String, count: Long, isList: Boolean): StagedPayload = {
        val bytes = Files.size(outputPath)
        val format: StagedFormat = dataType match {
            case "xml" => StagedFormat.Xml
            case "text" => StagedFormat.Text
            case _ => StagedFormat.NdJson
        }
        val path =
            if (format == StagedFormat.NdJson) outputPath
            else {
                val renamed = outputPath.resolveSibling(outputPath.getFileName.toString.stripSuffix(".ndjson") + "." + format.extension)
                Files.move(outputPath, renamed, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                renamed
            }
        format match {
            case StagedFormat.NdJson => StagedPayload(path.toString, format, count, bytes, arraySource = isList)
            case _ => StagedPayload(path.toString, format, if (bytes > 0) 1L else 0L, bytes)
        }
    }

    /** Stage the `data` element of a legacy inline envelope (older tap runner or
      * HTTP endpoint that answered with everything in one JSON body). */
    private def stageInlineData(data: JsonElement, dataType: String): StagedPayload = {
        if (data == null || data.isJsonNull) return StagedPayload.empty
        if (data.isJsonPrimitive && data.getAsJsonPrimitive.isString && (dataType == "xml" || dataType == "text"))
            PayloadStager.stageText("tap", if (dataType == "xml") StagedFormat.Xml else StagedFormat.Text, data.getAsString)
        else if (data.isJsonPrimitive && data.getAsJsonPrimitive.isString)
            // A string under a json/csv/document type counted as 0 records before (not an array).
            PayloadStager.stageJson("tap", new java.io.StringReader(data.toString)).copy(rowCount = 0L)
        else PayloadStager.stageJson("tap", new java.io.StringReader(data.toString))
    }

    /** For CSV-shaped data: normalize column names so they pass PipelineValidatorUtil
      * (which only allows [A-Za-z0-9_]+) and so downstream SQL doesn't need quoting.
      * Rewrites BOTH the records (key by key) and the extracted columns array, as a
      * streaming pass over the staged NDJSON file: the key union comes from the
      * wrapper envelope's `columns` when present, else from a first pass over the
      * lines. Every rewritten record carries every union key, in union order, JSON
      * null when absent; numbers are re-serialized verbatim. Shared by the script
      * and HTTP paths; no-op fallback (original file, null columns) on any parse
      * trouble — e.g. a csv payload whose rows are arrays, not objects. */
    private def normalizeCsvColumns(staged: StagedPayload, columnsHint: Option[List[String]]): (StagedPayload, java.util.List[String]) = {
        if (staged == null || staged.isEmpty || staged.rowCount == 0 || staged.format != StagedFormat.NdJson) return (staged, null)
        var rewrittenPath: Path = null
        try {
            // Compute the union of keys across ALL records (first-seen order).
            // Some sources emit variable-shape rows; using only the first
            // record's keys silently drops columns that appear in later records and
            // breaks downstream pipeline schemas built from this list.
            val allKeys: List[String] = columnsHint.getOrElse {
                val seen = scala.collection.mutable.LinkedHashSet[String]()
                val it = StagedRows.lines(staged.path)
                try while (it.hasNext) JsonParser.parseString(it.next()).getAsJsonObject.keySet().asScala.foreach(seen.add)
                finally it.close()
                seen.toList
            }
            if (allKeys.isEmpty) return (staged, null)
            val keyMap: Map[String, String] = allKeys.map(k => k -> normalizeColumnName(k)).toMap
            val normalizedCols = new java.util.ArrayList[String](allKeys.map(keyMap).asJava)

            val (path, writer) = StagingArea.newWriter("tap", StagedFormat.NdJson)
            rewrittenPath = path
            var count = 0L
            val it = StagedRows.lines(staged.path)
            try {
                while (it.hasNext) {
                    val row = JsonParser.parseString(it.next()).getAsJsonObject
                    val newRow = new JsonObject()
                    // Insert in union order so every record has the same key order;
                    // missing keys become null.
                    allKeys.foreach { k =>
                        val normalized = keyMap(k)
                        if (row.has(k)) newRow.add(normalized, row.get(k))
                        else newRow.add(normalized, com.google.gson.JsonNull.INSTANCE)
                    }
                    if (count > 0) writer.write("\n")
                    writer.write(stagingGson.toJson(newRow))
                    count += 1
                }
            } finally {
                it.close()
                writer.close()
            }
            Files.deleteIfExists(Paths.get(staged.path))
            (StagedPayload(path.toString, StagedFormat.NdJson, count, Files.size(path), arraySource = true), normalizedCols)
        } catch {
            case e: Exception =>
                logger.warn("Column-name normalization of tap output failed — passing data through unnormalized", e)
                if (rewrittenPath != null) Files.deleteIfExists(rewrittenPath)
                (staged, null)
        }
    }

    // ---- HTTP taps: user-hosted endpoint speaking the tap envelope contract -------------------

    /** Envelope `type` values a tap may declare. The Python wrapper's type-sniffing
      * doesn't exist for HTTP taps — the endpoint declares its type explicitly. */
    private val HttpEnvelopeTypes: Set[String] = Set("json", "csv", "xml", "text", "document")

    /** The one secret field forwarded to an HTTP tap endpoint (as a Bearer token).
      * Upstream source credentials belong to the endpoint, never to Datris. */
    private[util] val EndpointTokenField = "endpoint_token"

    private val ContractPointer =
        "See the tap HTTP contract (docs.datris.ai → Taps → HTTP tap contract)."

    /** Execute an HTTP tap: POST the run context to the tap's endpoint and feed the
      * response through the same envelope handling as script taps. No retries at
      * this layer — the cron retry ladder owns retry semantics, and a failed HTTP
      * call provably fed nothing downstream (TapRunner marks script-phase failures
      * retry-safe). */
    private def runHttp(
        tapConfig: TapConfig,
        testLimit: Int,
        params: Map[String, String],
        previousState: String,
        mode: String
    ): TapScriptResult = {
        // Own staging token, like runScript: a failed call leaves nothing on disk.
        val tapToken = "tap-" + java.util.UUID.randomUUID().toString
        val result = StagingArea.withToken(tapToken)(runHttpStaged(tapConfig, testLimit, params, previousState, mode))
        if (result.error != null) StagingArea.delete(tapToken)
        result
    }

    /** An InputStream that remembers its first bytes (so an error message can
      * quote an excerpt of a response that was otherwise streamed to disk) and
      * counts what it hands out against a bound: the response body is untrusted,
      * and whatever is NOT streamed element-by-element (a single-document `data`
      * string, `logs`, `state`) is materialized in heap by the JSON reader, so it
      * must never be unbounded. `bound` is the per-run materialization cap until
      * the caller sees `data` is an array and raises it to the disk budget. */
    private class BoundedPrefixInputStream(in: java.io.InputStream, prefixLimit: Int, onOverflow: Long => DatrisException)
        extends java.io.FilterInputStream(in) {
        private val prefix = new java.io.ByteArrayOutputStream()
        @volatile var bound: Long = Long.MaxValue
        private var count: Long = 0L
        private def account(n: Int): Unit = {
            count += n
            if (count > bound) throw onOverflow(count)
        }
        private def remember(b: Array[Byte], off: Int, len: Int): Unit =
            if (prefix.size() < prefixLimit) prefix.write(b, off, math.min(len, prefixLimit - prefix.size()))
        override def read(): Int = {
            val b = in.read()
            if (b >= 0) {
                if (prefix.size() < prefixLimit) prefix.write(b)
                account(1)
            }
            b
        }
        override def read(b: Array[Byte], off: Int, len: Int): Int = {
            val n = in.read(b, off, len)
            if (n > 0) {
                remember(b, off, n)
                account(n)
            }
            n
        }
        def excerpt: String = new String(prefix.toByteArray, StandardCharsets.UTF_8)
    }

    private def runHttpStaged(
        tapConfig: TapConfig,
        testLimit: Int,
        params: Map[String, String],
        previousState: String,
        mode: String
    ): TapScriptResult = {
        // Same two ceilings as the script lane: a test fails fast, a real run
        // gets the hour.
        val timeout = timeoutFor(mode)
        logger.info("TapScriptRunner: executing HTTP tap: " + tapConfig.name + " → " + tapConfig.endpointUrl)
        // The endpoint auth token is the only secret in play; used for masking below.
        var tokenForMasking: Seq[String] = Seq.empty
        try {
            // Endpoint auth. Mirrors the script-tap rule: a tap that DECLARES a secret
            // whose credentials can't be injected is a loud misconfiguration, not a
            // silent unauthenticated call. Only endpoint_token is ever forwarded.
            val endpointToken: Option[String] = if (tapConfig.secretName != null && tapConfig.secretName.nonEmpty) {
                SecretNames.requireNotServerManaged(tapConfig.secretName)
                val secretPath = DatrisEnvironment.current.environment + "/" + tapConfig.secretName
                val secretMap = SecretsUtil.getSecretMap(secretPath)
                TapScriptRunner.requireTapScopedSecret(tapConfig, secretMap)
                val fields = secretMap
                    .map(_.asScala.filterNot(_._1 == "_type").toMap)
                    .getOrElse(Map.empty[String, String])
                if (fields.isEmpty)
                    throw new DatrisException(
                        "Tap references secret '" + tapConfig.secretName + "' but no credentials were injected — " +
                            "the secret is missing or empty in the vault. Recreate the secret under Configuration → Secrets, " +
                            "or update the tap to reference an existing secret."
                    )
                val token = fields.get(EndpointTokenField).map(_.trim).filter(_.nonEmpty)
                if (token.isEmpty)
                    throw new DatrisException(
                        "Tap references secret '" + tapConfig.secretName + "' but it has no '" + EndpointTokenField +
                            "' field. HTTP taps send exactly one credential — the secret's '" + EndpointTokenField +
                            "' value, as an Authorization: Bearer header. Add that field to the secret, or remove the " +
                            "secret from the tap if the endpoint needs no auth."
                    )
                token
            } else None
            tokenForMasking = endpointToken.toSeq

            // Request body: the same run context script taps get via env vars.
            val body = new JsonObject()
            body.addProperty("tap", tapConfig.name)
            val paramsObj = new JsonObject()
            params.foreach { case (k, v) =>
                val key = if (k == null) "" else k.trim
                if (key.nonEmpty) {
                    if (ParamKeyPattern.findFirstIn(key).isEmpty)
                        throw new DatrisException(
                            "Invalid tap param key '" + key + "'. Keys must match [A-Za-z_][A-Za-z0-9_]* " +
                                "so they map cleanly onto env var names. Got: " + key
                        )
                    paramsObj.addProperty(key, if (v == null) "" else v)
                }
            }
            body.add("params", paramsObj)
            val stateElem: com.google.gson.JsonElement =
                if (previousState != null && previousState.nonEmpty)
                    try JsonParser.parseString(previousState)
                    catch { case _: Exception => com.google.gson.JsonNull.INSTANCE }
                else com.google.gson.JsonNull.INSTANCE
            body.add("state", stateElem)
            if (testLimit > 0) body.addProperty("testLimit", Integer.valueOf(testLimit))
            else body.add("testLimit", com.google.gson.JsonNull.INSTANCE)

            // SECURITY: reject endpoints that resolve to internal/metadata
            // addresses before connecting, so a tap can't be used to read cloud
            // metadata (169.254.169.254) or internal services. followRedirects
            // is already NEVER, so a redirect can't bypass this check.
            SsrfGuard.assertAllowed(tapConfig.endpointUrl)

            val client = java.net.http.HttpClient.newBuilder()
                .connectTimeout(java.time.Duration.ofSeconds(10))
                .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                .build()
            val requestBuilder = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(tapConfig.endpointUrl))
                .timeout(java.time.Duration.ofSeconds(timeout.seconds.toLong))
                .header("Content-Type", "application/json")
                .header("X-Datris-Tap", tapConfig.name)
                .header("User-Agent", "datris-tap/1")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body.toString, java.nio.charset.StandardCharsets.UTF_8))
            endpointToken.foreach(t => requestBuilder.header("Authorization", "Bearer " + t))

            val response =
                try client.send(requestBuilder.build(), java.net.http.HttpResponse.BodyHandlers.ofInputStream())
                catch {
                    case _: java.net.http.HttpTimeoutException =>
                        throw new DatrisException(
                            "Tap endpoint did not respond within " + timeout.seconds + " seconds (" +
                                timeout.label + " mode; raise " + timeout.envVar + "). " +
                                "Long fetches should be chunked: return one page plus a state cursor and let " +
                                "the next run continue. " + ContractPointer
                        )
                    case e: java.net.ConnectException =>
                        // ConnectException frequently carries a null message; and the
                        // most common cause on a fresh setup is "localhost" meaning
                        // the datris container rather than the user's machine.
                        val host =
                            try java.net.URI.create(tapConfig.endpointUrl).getHost
                            catch { case _: Exception => null }
                        val localhostHint =
                            if (host == "localhost" || host == "127.0.0.1")
                                " Note: Datris runs inside a container, where localhost is the container itself — " +
                                    "if your endpoint runs on the machine hosting Docker, use " +
                                    "http://host.docker.internal:<port>/... instead."
                            else ""
                        val reason = Option(e.getMessage).getOrElse("connection refused")
                        throw new DatrisException(
                            "Could not connect to tap endpoint " + tapConfig.endpointUrl + ": " + reason + "." + localhostHint
                        )
                }

            if (response.statusCode() != 200) {
                // Read a bounded excerpt only — the body is untrusted and unbounded.
                val excerpt = {
                    val in = response.body()
                    try {
                        val buf = new Array[Byte](1024)
                        var total = 0
                        var n = in.read(buf, 0, buf.length)
                        while (n > 0 && total < buf.length) {
                            total += n
                            n = if (total < buf.length) in.read(buf, total, buf.length - total) else 0
                        }
                        new String(buf, 0, total, StandardCharsets.UTF_8)
                    } finally in.close()
                }
                // 405 almost always means a GET-only route — the single most
                // common first-contact mistake. Lead with the fix, not the
                // endpoint's HTML error page.
                val methodHint =
                    if (response.statusCode() == 405)
                        "Datris sends the run context as a POST — make sure your endpoint route accepts " +
                            "POST requests (e.g. methods=[\"POST\"] in Flask, @app.post in FastAPI). "
                    else ""
                throw new DatrisException(
                    "Tap endpoint returned HTTP " + response.statusCode() + ". " + methodHint +
                        "Response: " + maskSecrets(excerpt.take(1000), tokenForMasking)
                )
            }

            // Walk the envelope with a JsonReader: the `data` array is written to a
            // staged NDJSON file element by element (never held whole), a `data`
            // string is staged verbatim, `state` is captured with JsonParser so
            // number literals survive verbatim (same rationale as extractStateJson),
            // `type` / `logs` as before. The disk budget is enforced on bytes written.
            // Bound: the materialization cap while the body may be a single document
            // (PIPELINE_MATERIALIZE_MAX_MB, as any whole-payload read); raised to the
            // disk budget once `data` is seen to be an array, which streams.
            val materializeBytes: Long = StagingArea.materializeMaxMB.toLong * 1024L * 1024L
            var dataIsArray = false
            var dataSeen = false
            val responseBody = new BoundedPrefixInputStream(
                response.body(),
                512,
                bytes =>
                    if (dataIsArray) new DatrisException(StagingArea.budgetExceededMessage(bytes))
                    else
                        new DatrisException(
                            "Tap endpoint response " + (if (dataSeen) "is a single document" else "prefix before \"data\" is") + " of more than " + StagingArea.materializeMaxMB +
                                " MB, which is read whole into memory (" + StagingArea.MaterializeCapEnvVar + " = " +
                                StagingArea.materializeMaxMB + " MB). Raise it for this install, or return the payload as a " +
                                "\"data\" array of records, which streams to disk under " + StagingArea.PayloadBudgetEnvVar + "."
                        )
            )
            responseBody.bound = materializeBytes
            var dataType = ""
            var logs: String = null
            var newStateJson: String = null
            var dataNull = false
            var dataString: String = null
            var arrayStaged: StagedPayload = null
            def notAnEnvelope(): DatrisException =
                new DatrisException(
                    "Tap endpoint response is not a JSON envelope. Expected " +
                        "{\"type\": \"json|csv|xml|text|document\", \"data\": ...}. Got: " +
                        maskSecrets(responseBody.excerpt.take(500), tokenForMasking) + " " + ContractPointer
                )
            try {
                val reader = new JsonReader(new java.io.InputStreamReader(responseBody, StandardCharsets.UTF_8))
                reader.setLenient(true)
                try {
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) throw notAnEnvelope()
                    reader.beginObject()
                    while (reader.hasNext) {
                        reader.nextName() match {
                            case "type" =>
                                if (reader.peek() == JsonToken.STRING) dataType = reader.nextString() else reader.skipValue()
                            case "logs" =>
                                if (reader.peek() == JsonToken.STRING) logs = maskSecrets(reader.nextString(), tokenForMasking) else reader.skipValue()
                            case "state" =>
                                val st = JsonParser.parseReader(reader)
                                newStateJson = if (st.isJsonObject) st.toString else null
                            case "data" =>
                                dataSeen = true
                                reader.peek() match {
                                    case JsonToken.NULL =>
                                        reader.nextNull()
                                        dataNull = true
                                    case JsonToken.BEGIN_ARRAY =>
                                        dataIsArray = true
                                        responseBody.bound = if (StagingArea.payloadBudgetBytes > 0) StagingArea.payloadBudgetBytes else Long.MaxValue
                                        arrayStaged = stageJsonArray(reader)
                                    case JsonToken.STRING =>
                                        dataString = reader.nextString()
                                    case _ =>
                                        // A single object / number / boolean: one NDJSON line.
                                        val element = JsonParser.parseReader(reader)
                                        arrayStaged = PayloadStager.stageJson("tap", new java.io.StringReader(stagingGson.toJson(element)))
                                }
                            case _ => reader.skipValue()
                        }
                    }
                    reader.endObject()
                } finally reader.close()
            } catch {
                case e: DatrisException => throw e
                case _: com.google.gson.JsonParseException | _: java.io.IOException | _: IllegalStateException | _: NumberFormatException =>
                    throw notAnEnvelope()
            }

            if (!HttpEnvelopeTypes.contains(dataType))
                throw new DatrisException(
                    "Tap endpoint envelope is missing a valid \"type\" field (got: " +
                        (if (dataType.isEmpty) "absent" else "'" + dataType + "'") +
                        "). HTTP taps must declare one of json|csv|xml|text|document — there is no " +
                        "type-sniffing on this path. " + ContractPointer
                )
            if (!dataSeen || dataNull)
                throw new DatrisException(
                    "Tap endpoint envelope has no \"data\" field. Return {\"type\": \"" + dataType +
                        "\", \"data\": [...]} — an empty array is the correct way to report no records. " +
                        ContractPointer
                )

            // Optional logs — the endpoint's stderr equivalent, carried into the run
            // log and masked exactly like script stderr.
            if (logs != null && logs.nonEmpty) logger.info("TapScriptRunner: HTTP tap logs:\n" + logs)

            val staged: StagedPayload =
                if (arrayStaged != null) arrayStaged
                else if (dataType == "xml" || dataType == "text")
                    PayloadStager.stageText("tap", if (dataType == "xml") StagedFormat.Xml else StagedFormat.Text, dataString)
                else
                    // A string under a json/csv/document type is not a record list: 0
                    // records, exactly as the wrapper and legacy lanes count it (and as
                    // countRecords did on main) — a double-encoded array is not parsed.
                    PayloadStager.stageJson("tap", new java.io.StringReader(stagingGson.toJson(dataString))).copy(rowCount = 0L)
            if (StagingArea.overBudget(staged.bytes)) throw new DatrisException(StagingArea.budgetExceededMessage(staged.bytes))
            val recordCount =
                if (dataType == "json" || dataType == "csv" || dataType == "document") staged.rowCount.toInt else 1

            if (newStateJson != null && newStateJson.length > MaxStateBytes)
                throw new DatrisException(
                    "Tap endpoint emitted a state blob of ~" + (newStateJson.length / 1024) +
                        " KB (limit " + (MaxStateBytes / 1024) + " KB). State is a cursor for the next run — " +
                        "a timestamp, an id watermark, a page token — not a place to store records. " +
                        "Reduce the envelope's \"state\" to the minimal position marker the next run needs."
                )

            val (normalizedStaged, columns): (StagedPayload, java.util.List[String]) =
                if (dataType == "csv" && recordCount > 0) normalizeCsvColumns(staged, None)
                else (staged, null)

            logger.info("TapScriptRunner: HTTP tap dataType=" + dataType + ", fetched " + recordCount + " records" +
                (if (columns != null) ", columns=" + columns else ""))

            TapScriptResult(
                normalizedStaged,
                recordCount,
                null,
                logs,
                dataType,
                columns,
                newState = newStateJson
            )
        } catch {
            case e: DatrisException =>
                val masked = maskSecrets(e.getMessage, tokenForMasking)
                logger.error("TapScriptRunner (HTTP tap) failed: " + masked)
                TapScriptResult(null, 0, masked)
            case e: Exception =>
                logger.error("TapScriptRunner (HTTP tap) failed", e)
                val reason = Option(e.getMessage).getOrElse(e.getClass.getSimpleName)
                TapScriptResult(null, 0, maskSecrets("Tap endpoint request failed: " + reason, tokenForMasking))
        }
    }

    /** Stream the JSON array the reader is positioned on into a staged NDJSON
      * file, one compact element per line, stopping the run when the bytes
      * written pass the disk budget. */
    private def stageJsonArray(reader: JsonReader): StagedPayload = {
        val (path, writer) = StagingArea.newWriter("tap", StagedFormat.NdJson)
        var count = 0L
        var written = 0L
        try {
            reader.beginArray()
            while (reader.hasNext) {
                val line = stagingGson.toJson(JsonParser.parseReader(reader))
                if (count > 0) { writer.write("\n"); written += 1 }
                writer.write(line)
                written += line.getBytes(StandardCharsets.UTF_8).length
                count += 1
                if (StagingArea.overBudget(written)) throw new DatrisException(StagingArea.budgetExceededMessage(written))
            }
            reader.endArray()
        } finally writer.close()
        StagedPayload(path.toString, StagedFormat.NdJson, count, Files.size(path), arraySource = true)
    }

    /** Pull the optional `state` object out of the wrapper envelope, preserving the
      * exact JSON representation the script emitted (integer cursors stay integers).
      * Returns null when absent or not an object. private[util] for direct testing. */
    private[util] def extractStateJson(rawOutput: String): String = {
        try {
            val obj = JsonParser.parseString(rawOutput).getAsJsonObject
            if (obj.has("state") && obj.get("state").isJsonObject) obj.get("state").toString else null
        } catch {
            case _: Exception => null
        }
    }

    /** Host/system environment variables a tap script might legitimately read that
      * are NOT meant to come from its secret — never flagged as missing secret
      * fields. Datris-injected vars (DATRIS_* prefix) are excluded separately. */
    private val NonSecretEnvVars: Set[String] = Set(
        "PATH",
        "HOME",
        "USER",
        "LOGNAME",
        "SHELL",
        "PWD",
        "OLDPWD",
        "LANG",
        "TERM",
        "TZ",
        "TMPDIR",
        "TMP",
        "TEMP",
        "HOSTNAME",
        "PYTHONPATH",
        "PYTHONHOME",
        "PYTHONUNBUFFERED",
        "VIRTUAL_ENV",
        "LD_LIBRARY_PATH",
        "SSL_CERT_FILE",
        "SSL_CERT_DIR",
        "REQUESTS_CA_BUNDLE",
        "CURL_CA_BUNDLE"
    )

    // A read is "required" only when the script provides no fallback: a subscript
    // `os.environ["X"]` (raises KeyError if absent) or a single-argument
    // `os.environ.get("X")` / `os.getenv("X")` (returns None — no default). A
    // two-argument `.get("X", default)` supplies its own fallback and is treated
    // as optional (the trailing `\s*\)` won't match a call that has a comma).
    // Only literal string keys are detected; dynamically built names are left alone.
    private val EnvSubscriptPattern = """os\.environ\[\s*["']([A-Za-z_][A-Za-z0-9_]*)["']\s*\]""".r
    private val EnvGetPattern = """os\.(?:environ\.get|getenv)\(\s*["']([A-Za-z_][A-Za-z0-9_]*)["']\s*\)""".r

    /** Secret field names a tap script requires: every no-fallback env read in the
      * script, minus Datris-injected (DATRIS_*) and host/system variables. Used to
      * catch a secret that EXISTS but lacks a field the script depends on, which
      * would otherwise let the script run and return no data silently. Conservative
      * by design — anything it can't see (computed names, defaulted reads) is not
      * flagged, so it never invents a requirement. */
    private[util] def requiredSecretFields(scriptContent: String): Set[String] = {
        if (scriptContent == null) return Set.empty
        val names =
            EnvSubscriptPattern.findAllMatchIn(scriptContent).map(_.group(1)).toSet ++
                EnvGetPattern.findAllMatchIn(scriptContent).map(_.group(1)).toSet
        names.filterNot(n => n.startsWith("DATRIS_") || NonSecretEnvVars.contains(n))
    }

    /** Install any tap-declared extra packages into a throwaway venv and return its
      * directory (the interpreter is <dir>/bin/python3). Returns None when the tap declares
      * no extra packages — the run then uses the system python3, which already carries the
      * pre-baked package set (see Dockerfile).
      *
      * SECURITY (tap-execution-isolation Phase 5): never `pip install --break-system-packages`
      * into the shared, externally-managed system environment. The runtime user is non-root
      * (USER datris) and cannot write system site-packages anyway; a venv is writable, isolates
      * one tap's dependencies from the system and from other taps, and needs no
      * --break-system-packages (a venv is not externally-managed). --system-site-packages keeps
      * the pre-baked packages importable without reinstalling them. The venv-create and pip steps
      * run with a SCRUBBED environment (runScrubbed) because a package's setup.py is third-party
      * code that must not see platform secrets either. */
    private def installPackages(tapConfig: TapConfig): Option[Path] = {
        if (tapConfig.packages == null || tapConfig.packages.isEmpty) return None

        val packages = tapConfig.packages.asScala.toSeq
        logger.info("TapScriptRunner: installing packages into venv: " + packages.mkString(" "))

        val venvDir = Files.createTempDirectory("tap_venv_")
        try {
            val (venvCode, venvOut) = runScrubbed(Seq("python3", "-m", "venv", "--system-site-packages", venvDir.toString))
            if (venvCode != 0)
                throw new DatrisException("Failed to create package venv: " + venvOut.take(500))

            val pip = venvDir.resolve("bin").resolve("pip").toString
            val (pipCode, pipOut) = runScrubbed(Seq(pip, "install", "--quiet") ++ packages)
            if (pipCode != 0)
                throw new DatrisException("Failed to install pip packages: " + pipOut.take(500))

            Some(venvDir)
        } catch {
            case e: Throwable =>
                deleteRecursively(venvDir)
                throw e
        }
    }

    /** Run a build helper (venv create, pip install) with the SAME scrubbed environment a tap
      * gets — start from empty, restore only the benign system-var allowlist (NonSecretEnvVars),
      * inject no platform secrets. Returns (exitCode, combined stdout+stderr). */
    private def runScrubbed(cmd: Seq[String]): (Int, String) = {
        val pb = new java.lang.ProcessBuilder(cmd: _*)
        val childEnv = pb.environment()
        childEnv.clear()
        NonSecretEnvVars.foreach { k => sys.env.get(k).foreach(v => childEnv.put(k, v)) }
        pb.redirectErrorStream(true)
        val proc = pb.start()
        proc.getOutputStream.close()
        val out = new String(proc.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
        val code = proc.waitFor()
        (code, out)
    }

    /** Recursively delete a directory tree (venv), best-effort. */
    private def deleteRecursively(dir: Path): Unit = {
        try {
            if (dir != null && Files.exists(dir)) {
                Files.walk(dir).sorted(java.util.Comparator.reverseOrder[Path]())
                    .forEach(p => { Files.deleteIfExists(p); () })
            }
        } catch {
            case e: Exception =>
                logger.debug("Best-effort cleanup of venv directory " + dir + " failed", e)
                ()
        }
    }

    // ---- Phase 3: isolated sidecar execution -------------------------------------------------
    // When USE_TAP_RUNNER is set, tap code runs in the datris-tap-runner container, which holds
    // no platform secrets and has no route to Vault. Compose/prod defaults the flag on;
    // sbt/IDE without the sidecar leaves it unset (in-process).
    private val WeakTapRunnerTokens = Set("", "changeme-tap-runner-token", "change-me-to-a-long-random-string")
    private val TapRunnerTokenFile = sys.env.getOrElse("TAP_RUNNER_TOKEN_FILE", "/tap-runner-token/token")

    private[datris] def useTapRunner: Boolean =
        sys.env.getOrElse("USE_TAP_RUNNER", "false").equalsIgnoreCase("true")
    private[datris] def tapRunnerUrl: String =
        sys.env.getOrElse("TAP_RUNNER_URL", "http://datris-tap-runner:8090")
    private def envTapRunnerToken: String = sys.env.getOrElse("TAP_RUNNER_TOKEN", "")
    private[util] def isWeakTapRunnerToken(t: String): Boolean =
        t == null || WeakTapRunnerTokens.contains(t.trim)
    private def readMintedTapRunnerToken(): Option[String] = {
        try {
            val p = java.nio.file.Paths.get(TapRunnerTokenFile)
            if (!java.nio.file.Files.isRegularFile(p)) None
            else {
                val s = new String(java.nio.file.Files.readAllBytes(p), java.nio.charset.StandardCharsets.UTF_8).trim
                if (s.isEmpty) None else Some(s)
            }
        } catch { case _: Exception => None }
    }

    /** Env token if it is a real minted value; otherwise the vault-init file. */
    private[datris] def resolvedTapRunnerToken: String = {
        val envTok = envTapRunnerToken
        if (!isWeakTapRunnerToken(envTok)) envTok
        else readMintedTapRunnerToken().filterNot(isWeakTapRunnerToken).getOrElse(envTok)
    }
    private def tapRunnerToken: String = resolvedTapRunnerToken
    private[datris] def assertIsolationConfig(): Unit = {
        if (useTapRunner && isWeakTapRunnerToken(resolvedTapRunnerToken))
            throw new DatrisException(
                "USE_TAP_RUNNER=true but TAP_RUNNER_TOKEN is empty or the changeme default. " +
                    "scripts/install.sh and docker/vault-init.sh mint a token on first boot."
            )
    }
    private[datris] def warnInProcess(where: String): Unit = {
        logger.warn(
            "************************************************************************\n" +
                "TAP EXECUTION IS IN-PROCESS (" + where + "; USE_TAP_RUNNER is not true).\n" +
                "fetch() shares this JVM network and can reach DB / MinIO / Vault directly.\n" +
                "Compose/prod should isolate (USE_TAP_RUNNER=true). sbt/IDE without a sidecar is expected.\n" +
                "************************************************************************"
        )
    }
    // Host a tap should use to call back into the platform when running in the sidecar
    // (the datris server's name on tap-net). Replaces "localhost", which in the runner
    // would point at the runner itself.
    private def tapRunnerCallbackHost: String = sys.env.getOrElse("TAP_RUNNER_CALLBACK_HOST", "datris")

    /** Record/trailer separator of the sidecar's streaming response (see tap-runner/app.py). */
    private val RecordTrailerSentinel: Byte = 0x1e

    /** Execute a tap in the datris-tap-runner sidecar instead of in-process. Sends the script,
      * wrapper, per-run env (allEnvVars: platform DATRIS_*, params, the tap's own secret) and any
      * declared packages with `recordsStream: true`; the runner points DATRIS_TAP_OUTPUT at a FIFO
      * and streams the record bytes back in a chunked response followed by a 0x1E-prefixed trailer
      * {stdout, stderr, exitCode, timedOut}. The bytes are written to `outputPath` as they arrive
      * (disk budget enforced on the way); returns (stdout, stderr) with the same contract as
      * executeWithTimeout. An older runner answers `application/json` with everything inline —
      * that legacy body is returned as-is (its `data` envelope is staged by the caller). */
    private def executeViaRunner(
        script: String,
        envVars: Seq[(String, String)],
        packages: java.util.List[String],
        timeout: TapTimeout,
        secretValues: Seq[String],
        outputPath: Path,
        onQueued: Long => Unit = _ => ()
    ): (String, String) = {
        val timeoutSec = timeout.seconds
        val payload = new JsonObject()
        payload.addProperty("script", script)
        payload.addProperty("wrapper", WRAPPER_TEMPLATE)
        payload.addProperty("timeoutSec", Integer.valueOf(timeoutSec))
        payload.addProperty("recordsStream", java.lang.Boolean.TRUE)
        val envObj = new JsonObject()
        envVars.foreach { case (k, v) => envObj.addProperty(k, if (v == null) "" else v) }
        payload.add("env", envObj)
        val pkgArr = new JsonArray()
        if (packages != null) packages.asScala.foreach(p => pkgArr.add(p))
        payload.add("packages", pkgArr)

        // Give the HTTP call headroom beyond the tap's wall-clock timeout so the runner's own
        // timeout (not the socket) is what fires on a slow tap.
        val requestConfig = RequestConfig.custom()
            .setConnectTimeout(10000)
            .setConnectionRequestTimeout(10000)
            .setSocketTimeout((timeoutSec + 30) * 1000)
            .build()
        val httpClient = HttpClients.custom().setDefaultRequestConfig(requestConfig).build()
        try {
            def newPost(): HttpPost = {
                val p = new HttpPost(tapRunnerUrl + "/execute")
                p.addHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                if (tapRunnerToken.nonEmpty) p.addHeader("Authorization", "Bearer " + tapRunnerToken)
                p.setEntity(new StringEntity(payload.toString, StandardCharsets.UTF_8))
                p
            }
            // Overload protection: the runner answers 503 "runner busy" when all of its
            // TAP_RUNNER_MAX_CONCURRENT slots are taken, before spawning anything. Wait our
            // turn (bounded by TAP_RUNNER_QUEUE_TIMEOUT_SECONDS), then send the run again.
            val queueStart = System.currentTimeMillis()
            val queueTimeoutMs = tapRunnerQueueTimeoutSeconds * 1000L
            var attempt = 0
            var post = newPost()
            var response = httpClient.execute(post)
            while (response.getStatusLine.getStatusCode == 503) {
                val busy =
                    try parseBusy(response)
                    finally response.close()
                val waited = System.currentTimeMillis() - queueStart
                onQueued(waited)
                if (waited >= queueTimeoutMs) throw new TapRunnerBusyException(tapRunnerBusyMessage(waited, busy.maxConcurrent))
                val sleepMs = math.max(1L, math.min(busyWait(attempt, busy.retryAfterSec), queueTimeoutMs - waited))
                logger.info(
                    "TapScriptRunner: tap runner busy (" + busy.active.getOrElse("?") + "/" + busy.maxConcurrent.getOrElse("?") +
                        " slots in use); retrying in " + sleepMs + " ms"
                )
                try Thread.sleep(sleepMs)
                catch {
                    case _: InterruptedException =>
                        Thread.currentThread().interrupt()
                        throw new DatrisException("Tap run was interrupted while waiting for a free tap runner slot")
                }
                attempt += 1
                post = newPost()
                response = httpClient.execute(post)
            }
            if (attempt > 0) {
                val queued = System.currentTimeMillis() - queueStart
                onQueued(queued)
                logger.info("TapScriptRunner: got a tap runner slot after waiting " + queued + " ms")
            }
            try {
                val status = response.getStatusLine.getStatusCode
                val contentType = Option(response.getEntity).flatMap(e => Option(e.getContentType)).map(_.getValue.toLowerCase).getOrElse("")
                val streamed = status == 200 && !contentType.contains("application/json")
                val obj: JsonObject =
                    if (!streamed) {
                        val raw = EntityUtils.toString(response.getEntity, StandardCharsets.UTF_8)
                        if (status != 200)
                            throw new DatrisException("Tap runner returned " + status + ": " + maskSecrets(raw.take(500), secretValues))
                        JsonParser.parseString(raw).getAsJsonObject
                    } else {
                        // Streamed: record bytes up to the first 0x1E go to the staged file;
                        // the rest is the trailer.
                        val trailer = new java.io.ByteArrayOutputStream()
                        val in = response.getEntity.getContent
                        val out = new java.io.BufferedOutputStream(Files.newOutputStream(outputPath))
                        var written = 0L
                        try {
                            try streamRecords(
                                    in,
                                    out,
                                    trailer,
                                    b => {
                                        written += b; if (StagingArea.overBudget(written)) throw new DatrisException(StagingArea.budgetExceededMessage(written))
                                    }
                                )
                            catch {
                                case e: Exception =>
                                    // Drop the socket without draining what the runner is still
                                    // sending (in.close() would read the rest to EOF); the runner's
                                    // write then fails and it kills the tap process.
                                    post.abort()
                                    throw e
                            }
                        } finally {
                            out.close()
                            try in.close()
                            catch { case _: Exception => () }
                        }
                        JsonParser.parseString(new String(trailer.toByteArray, StandardCharsets.UTF_8).trim).getAsJsonObject
                    }
                def str(k: String) = if (obj.has(k) && !obj.get(k).isJsonNull) obj.get(k).getAsString else ""
                // Read the partial stdout/stderr the runner returns in its trailer BEFORE
                // throwing: they are what the script managed to print before the kill, and
                // without them a timed-out run's log entry is an error and nothing else.
                if (obj.has("timedOut") && obj.get("timedOut").getAsBoolean)
                    throw timeoutFailure(timeout, str("stdout"), str("stderr"), stagedLineCount(outputPath), secretValues)
                val exitCode = if (obj.has("exitCode")) obj.get("exitCode").getAsInt else -1
                val stdout = str("stdout")
                val stderr = str("stderr")
                if (exitCode != 0) {
                    val errOutput = maskSecrets(stderr.take(1000), secretValues)
                    logger.error("Tap script (runner) exited with code " + exitCode + ": " + errOutput)
                    throw new DatrisException(scriptFailureMessage(exitCode, errOutput))
                }
                (stdout.trim, stderr.trim)
            } finally response.close()
        } catch {
            case e: DatrisException => throw e
            case e: Exception =>
                throw new DatrisException("Tap runner request failed: " + maskSecrets(e.getMessage, secretValues))
        } finally {
            httpClient.close()
        }
    }

    /** A run that could not get a datris-tap-runner slot within
      * TAP_RUNNER_QUEUE_TIMEOUT_SECONDS. The message is one sentence naming the knob. */
    class TapRunnerBusyException(message: String) extends DatrisException(message)

    /** What a 503 "runner busy" answer said. Every field is optional: a proxy's 503
      * carries none of them. */
    private[util] case class RunnerBusy(retryAfterSec: Int, active: Option[Int], maxConcurrent: Option[Int])

    /** Default wait when the busy answer names none (neither body nor Retry-After). */
    private val DefaultRetryAfterSec = 5

    /** Longest single wait between attempts. */
    private val MaxBusyWaitMs = 30000L

    private[util] def tapRunnerQueueTimeoutSeconds: Int =
        sys.env.get("TAP_RUNNER_QUEUE_TIMEOUT_SECONDS").flatMap(v => scala.util.Try(v.trim.toInt).toOption).filter(_ >= 0).getOrElse(600)

    /** Milliseconds to sleep before retry `attempt` (0-based) after a busy answer:
      * the runner's retryAfterSec, growing linearly with each attempt, plus up to
      * 10% jitter so runs waiting together do not retry in lockstep. Always above 0,
      * never above 30 s. */
    private[util] def busyWait(attempt: Int, retryAfterSec: Int): Long = {
        val baseMs = math.max(1, retryAfterSec).toLong * 1000L
        val grown = math.min(MaxBusyWaitMs, baseMs * (1L + math.max(0, math.min(attempt, 30))))
        val jitter = (grown * 0.1 * scala.util.Random.nextDouble()).toLong
        math.max(1L, math.min(MaxBusyWaitMs, grown + jitter))
    }

    private[util] def tapRunnerBusyMessage(waitedMs: Long, maxConcurrent: Option[Int]): String =
        "Tap runner busy for " + math.max(0L, waitedMs / 1000L) + " s (TAP_RUNNER_MAX_CONCURRENT" +
            maxConcurrent.map("=" + _).getOrElse("") +
            " on datris-tap-runner); raise TAP_RUNNER_MAX_CONCURRENT or stagger schedules"

    /** Read a 503 answer: retryAfterSec from the JSON body, else the Retry-After header, else 5 s. */
    private def parseBusy(response: org.apache.http.client.methods.CloseableHttpResponse): RunnerBusy = {
        val raw =
            try Option(response.getEntity).map(e => EntityUtils.toString(e, StandardCharsets.UTF_8)).getOrElse("")
            catch { case _: Exception => "" }
        val body: Option[JsonObject] =
            scala.util.Try(JsonParser.parseString(raw)).toOption.filter(_.isJsonObject).map(_.getAsJsonObject)
        def intField(k: String): Option[Int] =
            body.flatMap(o => Option(o.get(k))).filter(_.isJsonPrimitive).flatMap(e => scala.util.Try(e.getAsInt).toOption)
        val header = Option(response.getFirstHeader("Retry-After")).flatMap(h => scala.util.Try(h.getValue.trim.toInt).toOption)
        RunnerBusy(
            intField("retryAfterSec").orElse(header).filter(_ > 0).getOrElse(DefaultRetryAfterSec),
            intField("active"),
            intField("maxConcurrent")
        )
    }

    /** Copy the streamed sidecar response: bytes before the first 0x1E go to
      * `out` (reporting each written count to `onWritten`), the rest to `trailer`. */
    private def streamRecords(in: java.io.InputStream, out: java.io.OutputStream, trailer: java.io.ByteArrayOutputStream, onWritten: Int => Unit): Unit = {
        val buf = new Array[Byte](64 * 1024)
        var inTrailer = false
        var n = in.read(buf)
        while (n >= 0) {
            var off = 0
            if (!inTrailer) {
                var i = 0
                while (i < n && buf(i) != RecordTrailerSentinel) i += 1
                if (i > 0) {
                    out.write(buf, 0, i)
                    onWritten(i)
                }
                if (i < n) { inTrailer = true; off = i + 1 }
                else off = n
            }
            if (inTrailer && off < n) trailer.write(buf, off, n - off)
            n = in.read(buf)
        }
        if (!inTrailer)
            throw new DatrisException("Tap runner response ended without a result trailer (the runner may have died mid-run)")
    }

    private def executeWithTimeout(
        python: String,
        wrapperPath: String,
        scriptPath: String,
        timeout: TapTimeout,
        envVars: Seq[(String, String)] = Seq.empty,
        secretValues: Seq[String] = Seq.empty,
        outputPath: Path = null
    ): (String, String) = {
        val timeoutSec = timeout.seconds
        val stdout = new StringBuilder
        val stderr = new StringBuilder

        // SECURITY (tap-execution-isolation Phase 1): run the tap with java.lang.ProcessBuilder
        // rather than scala.sys.process.Process. scala.sys.process ADDS its extra env onto the
        // inherited JVM environment, so a tap's os.environ would otherwise contain every var the
        // server container holds — VAULT_TOKEN, ANTHROPIC_API_KEY / OPENAI_API_KEY, DB passwords,
        // etc. ProcessBuilder lets us start from an empty environment and add back only:
        //   (a) a minimal allowlist of benign system vars the Python runtime + TLS need
        //       (PATH, HOME, LANG, SSL cert paths, PYTHON*, … — reusing NonSecretEnvVars), and
        //   (b) the explicitly-built per-run vars (platform DATRIS_*, tap params, the tap's own
        //       secret) passed in as envVars.
        // Anything not on those two lists — every platform secret — is absent from os.environ.
        // Back-compat: a tap that (incorrectly) relied on an ambient host var outside the
        // allowlist will no longer see it; that is exactly the surface being closed, and
        // requiredSecretFields() already steers such reads toward the tap's secret instead.
        val pb = new java.lang.ProcessBuilder(python, wrapperPath, scriptPath)
        val childEnv = pb.environment()
        childEnv.clear()
        NonSecretEnvVars.foreach { k => sys.env.get(k).foreach(v => childEnv.put(k, v)) }
        envVars.foreach { case (k, v) => if (k != null && v != null) childEnv.put(k, v) }

        val process = pb.start()
        process.getOutputStream.close() // tap reads no stdin; signal EOF

        // Drain stdout and stderr on separate threads — a full pipe buffer would otherwise
        // deadlock the child. Each thread owns its own buffer; the main thread reads them only
        // after join(), which establishes the happens-before, so no extra synchronization.
        def pump(in: java.io.InputStream, sb: StringBuilder): Thread = {
            val t = new Thread(new Runnable {
                override def run(): Unit = {
                    val reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(in, StandardCharsets.UTF_8)
                    )
                    try {
                        var line = reader.readLine()
                        while (line != null) { sb.append(line).append("\n"); line = reader.readLine() }
                    } catch { case _: java.io.IOException => () }
                    finally reader.close()
                }
            })
            t.setDaemon(true)
            t.start()
            t
        }
        val outThread = pump(process.getInputStream, stdout)
        val errThread = pump(process.getErrorStream, stderr)

        try {
            // Wait in short steps so the run can be stopped as soon as the file the
            // wrapper is writing (DATRIS_TAP_OUTPUT) passes the disk budget, not
            // only when it exits.
            val deadline = System.currentTimeMillis() + timeoutSec.toLong * 1000L
            var exitCode: Option[Int] = None
            while (exitCode.isEmpty) {
                if (process.waitFor(250, java.util.concurrent.TimeUnit.MILLISECONDS)) exitCode = Some(process.exitValue())
                else if (System.currentTimeMillis() > deadline) {
                    process.destroyForcibly()
                    // Join the pumps first: everything the script printed before the kill
                    // is still in flight on those threads, and it is exactly what makes a
                    // timeout diagnosable.
                    outThread.join(5000)
                    errThread.join(5000)
                    throw timeoutFailure(timeout, stdout.toString, stderr.toString, stagedLineCount(outputPath), secretValues)
                } else if (outputPath != null && Files.exists(outputPath)) {
                    val written = Files.size(outputPath)
                    if (StagingArea.overBudget(written)) {
                        process.destroyForcibly()
                        throw new DatrisException(StagingArea.budgetExceededMessage(written))
                    }
                }
            }
            outThread.join(5000)
            errThread.join(5000)
            if (exitCode.get != 0) {
                val errOutput = maskSecrets(stderr.toString.take(1000), secretValues)
                logger.error("Tap script exited with code " + exitCode.get + ": " + errOutput)
                throw new DatrisException(scriptFailureMessage(exitCode.get, errOutput))
            }
            (stdout.toString.trim, stderr.toString.trim)
        } catch {
            case e: DatrisException => throw e
            case e: Exception =>
                process.destroyForcibly()
                throw new DatrisException("Tap script execution error: " + maskSecrets(e.getMessage, secretValues))
        }
    }

    /** The failure message for a non-zero exit that did not time out — one helper
      * for both lanes so the wording is identical. A SIGKILLed child arrives as
      * -9 from the sidecar (Python's negative signal number) or 137 from the
      * in-process ProcessBuilder lane (128 + 9); neither is a script traceback,
      * and with timeouts and the disk budget already handled upstream it is, in
      * practice, the kernel OOM killer taking a script that materialised its
      * whole result. Say so and name the fix, keeping the code and the stderr
      * tail visible. */
    private[util] def scriptFailureMessage(exitCode: Int, errOutput: String): String =
        if (exitCode == -9 || exitCode == 137)
            "Tap script was killed (exit code " + exitCode + "), almost certainly out of memory: fetch() must not build the whole " +
                "result in memory — yield records instead (see tap-workflow-reference). Last output: " + errOutput
        else "Tap script failed (exit code " + exitCode + "): " + errOutput

    /** Spell-out mapping for special characters that have semantic meaning in
      * column names. Each spell-out is wrapped in underscores so word
      * boundaries are preserved regardless of surrounding context (e.g.
      * `Surprise%` and `Surprise(%)` both yield `surprise_percent`). The
      * collapse + strip steps in `normalizeColumnName` clean up duplicates.
      *
      * Order doesn't matter functionally, but is grouped here by semantic theme.
      */
    private val SPELL_OUT_CHARS: Seq[(String, String)] = Seq(
        // Math / comparison
        "%" -> "_percent_",
        "+" -> "_plus_",
        "*" -> "_star_",
        "^" -> "_pow_",
        "=" -> "_equals_",
        "<" -> "_lt_",
        ">" -> "_gt_",
        "/" -> "_per_",
        // Currency / units
        "$" -> "_dollars_",
        "#" -> "_num_",
        // Logical / connector
        "&" -> "_and_",
        "@" -> "_at_",
        "~" -> "_approx_",
        "!" -> "_bang_"
    )

    /** Convert a source column name into a SQL-safe identifier matching
      * PipelineValidatorUtil's `[A-Za-z0-9_]+` regex.
      *
      * Steps:
      *   1. Spell out semantically meaningful special characters (see
      *      SPELL_OUT_CHARS) into `_word_` tokens.
      *   2. Replace any remaining run of non-`[A-Za-z0-9_]` characters with `_`.
      *   3. Collapse runs of `_` into a single `_`.
      *   4. Strip leading/trailing `_`.
      *   5. Lowercase.
      *   6. Fall back to `"col"` if the result is empty (e.g. input was `___`).
      *
      * Examples:
      *   "EPS Estimate"  -> "eps_estimate"
      *   "Reported EPS"  -> "reported_eps"
      *   "Surprise(%)"   -> "surprise_percent"
      *   "Surprise%"     -> "surprise_percent"   (no-paren form)
      *   "Order#"        -> "order_num"
      *   "miles/hour"    -> "miles_per_hour"
      *   "R&D Spending"  -> "r_and_d_spending"
      *   "id"            -> "id"                 (no-op for already-clean names)
      */
    private[util] def normalizeColumnName(name: String): String = {
        if (name == null || name.isEmpty) return name
        var s = name
        SPELL_OUT_CHARS.foreach { case (ch, word) => s = s.replace(ch, word) }
        s = s.replaceAll("[^A-Za-z0-9_]+", "_")
        s = s.replaceAll("_+", "_")
        s = s.stripPrefix("_").stripSuffix("_")
        s = s.toLowerCase
        if (s.isEmpty) "col" else s
    }

    /** A failed run's error text: the exception's message masked against the
      * tap's secret values. */
    private[util] def failureText(e: Throwable, secretValues: Seq[String]): String = {
        // An exception with no message is named by its class, as in TapRunner.
        val text = Option(e.getMessage).filter(_.nonEmpty).getOrElse(e.getClass.getSimpleName)
        if (secretValues.nonEmpty) maskSecrets(text, secretValues) else text
    }

    private def maskSecrets(text: String, secretValues: Seq[String]): String = {
        if (text == null || text.isEmpty) return text
        secretValues.foldLeft(text) { (acc, secret) =>
            if (secret == null || secret.length < 4) acc
            else acc.replace(secret, "••••••••")
        }
    }
}
