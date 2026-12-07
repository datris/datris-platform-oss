package ai.datris.model

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

case class TapConfig(
    name: String,
    description: String,
    scriptPath: String = null,
    targetPipeline: String,
    packages: java.util.List[String] = null,
    secretName: String = null,
    cronExpression: String = null,
    enabled: Boolean = true,
    tapType: String = "structured",
    lastRunStatus: String = null,
    lastRunTime: String = null,
    lastRunRecordCount: Int = 0,
    lastRunError: String = null,
    lastRunDataType: String = null,
    lastRunColumns: java.util.List[String] = null,
    lastTestRunStatus: String = null,
    lastTestRunTime: String = null,
    lastTestRunRecordCount: Int = 0,
    lastTestRunError: String = null,
    lastTestRunDataType: String = null,
    lastTestRunColumns: java.util.List[String] = null,
    createdAt: String = null,
    updatedAt: String = null,
    catalog: String = null,
    createdByKeyLabel: String = null,
    // Monotonic definition version. The live document is always the latest
    // version N; immutable snapshots 1..N live in <env>-tap-version. Defaults
    // to 1 so pre-versioning taps deserialize cleanly (absent field → 1).
    version: Int = 1,
    // What initiated the last real run: "cron" | "manual". Only cron-triggered
    // failures are auto-retried; a manual run stamps this and stops the retry
    // ladder (the user is at the wheel). Absent on pre-existing docs → null →
    // never auto-retried until their next run stamps it.
    lastRunTrigger: String = null,
    // True only when the failed run provably fed nothing downstream (script
    // errored before any pipeline submission), so a re-run cannot double-write.
    lastRunRetrySafe: Boolean = false,
    // Consecutive automatic retries since the last successful run. Reset to 0
    // on success/no_records; capped by cronRetryCap.
    retryCount: Int = 0,
    // Script storage backend: null/"minio" ⇒ built-in object store (scriptPath
    // is authoritative); "github" ⇒ the tenant's configured code repository
    // (scriptRepoPath + scriptCommitSha are authoritative, scriptPath unused).
    // Flat strings rather than a sealed ref type because Gson round-trips this
    // document and its EntityVersion snapshots.
    scriptStorage: String = null,
    // Repo-relative path of the script when scriptStorage == "github".
    scriptRepoPath: String = null,
    // Commit SHA the script is pinned to. Runs read exactly this commit; the
    // drift-pull endpoint advances it when the user accepts external edits.
    scriptCommitSha: String = null,
    // Tap implementation kind: null/"python" ⇒ Python script executed by the
    // platform (current behavior); "http" ⇒ user-hosted endpoint speaking the
    // tap HTTP contract (endpointUrl is authoritative; script/packages fields
    // unused). Flat string for the same Gson round-trip reason as scriptStorage.
    scriptKind: String = null,
    // Endpoint POSTed to on each run when scriptKind == "http".
    endpointUrl: String = null,
    // Free-form discovery labels ranked by /catalog/find. java.util.List
    // because Gson round-trips this document and its EntityVersion snapshots.
    tags: java.util.List[String] = null,
    // Declared source identity for provenance/lineage — where the data really
    // comes from (e.g. "SEC EDGAR", "financialmodelingprep.com"). Optional:
    // when absent, TapSourceResolver derives it from the endpoint host (HTTP
    // taps) or the host the script references most. Never credentials.
    source: String = null,
    // Server-stamped identity of the exact script (or endpoint) that last
    // passed a `mode=test` run — see TapScriptIdentity ("gh:<sha>",
    // "http:<url>", or sha256 of the MinIO script bytes). TapCronGate compares
    // it against the incoming save so a cron can only be set on tested bytes.
    // Gson gives absent → null on pre-upgrade docs, which means "unstamped /
    // legacy" and is grandfathered by TapCronGate.
    lastTestRunScriptId: String = null,
    // Taps of the same catalog this tap reads from (their destination tables),
    // set by the user. Non-null wins over inference; [] means "none, ignore
    // inference". Absent → null (Gson), like `tags`. Orders and explains the
    // enable order only; never enforced on save, test, run or cron.
    dependsOn: java.util.List[String] = null,
    // Server-stamped from the stored script (TapDependencies.infer): the
    // same-catalog taps whose pipelines' tables the script queries. Incoming
    // bodies are ignored, like `lastTestRun*`.
    inferredDependsOn: java.util.List[String] = null,
    // Server-stamped by each real run (TapRunner, beside lastRunRetrySafe):
    // true when that run's script presented its per-run token on the platform
    // callback (TapRunTokens). Read by the tap.owner_scope doctor check only;
    // changes nothing about a run. Kept as stored on a save (bodies are
    // ignored, like `lastTestRun*`), kept on a version restore, cleared on
    // catalog export. Absent on taps not run since the upgrade → false.
    lastRunUsedCallback: Boolean = false,
    // Server-owned: who last changed the code this tap runs (TapScriptAuthor),
    // the identity its callback reads are held to beside the owner.
    // `scriptAuthorKind`: "user" (`scriptAuthor` = session:<username>), "key"
    // (an API key label), "history" (a version author's bare name, recorded
    // by the startup backfill or by TapScriptAuthor.settle for a writer that
    // did not stamp the request author; read as a version author: the user of
    // that name and the live key of that label, both when both exist; when
    // neither exists the script reads no pipelines or taps) or "none" (no person or key
    // changed the code; `scriptAuthor` null). Absent (null) = not recorded
    // yet: derived from the version history (TapLastEditor). Set only by
    // TapScriptAuthor.settle inside TapConfigIO.writeVersionedWith and by the
    // backfill; a save body naming either is ignored, like `createdByKeyLabel`;
    // cleared on catalog export. Flat strings for the Gson round-trip.
    scriptAuthor: String = null,
    scriptAuthorKind: String = null,
    // Server-stamped by a real run beside `lastRunStatus = "running"`: the id
    // of the server process running it (TapRunInstance), cleared with the
    // run's final status. Lets a restart, or this process's scheduler tick,
    // clear a "running" mark no run is behind any more (TapRunningReset,
    // plans/stories/tap-definition-writes-serialised.md). A run field: kept as
    // stored on a save and a version restore, cleared on catalog export.
    // Absent (null) on taps stored by v1.65.0 or not running.
    lastRunInstance: String = null
) {

    /** True when this tap is a user-hosted HTTP endpoint rather than a
      * platform-executed Python script. Gson serializes fields only, so this
      * derived accessor never appears in stored documents. */
    def isHttp: Boolean = "http".equalsIgnoreCase(scriptKind)
}
