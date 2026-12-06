package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.TapConfig

/** Test-before-cron gate (plans/stories/test-before-cron.md).
  *
  * A tap may only carry a schedule once the exact script (or HTTP endpoint)
  * that will run on it has passed a `mode=test` run. Pure: all branching lives
  * here so it is unit-testable without Spring, Mongo or MinIO.
  *
  * Rules:
  *  - the incoming cron is null (never scheduled / being cleared) → allow;
  *  - the cron is unchanged and the script identity matches what the stored
  *    tap was tested with (or, for an unstamped legacy tap, the stored script
  *    is unchanged) → allow — unrelated edits never need a test;
  *  - the cron changes (incl. null → set) → allow only when the stored tap has
  *    a successful test stamped for the incoming identity, or is a legacy
  *    unstamped tap with a prior successful test or real run;
  *  - the cron is unchanged but the identity differs from the stamp → refuse
  *    (script edit on a scheduled tap).
  *
  * Test state is read from `existing` ONLY. Clients (UI save, taps-list cron
  * edit) post stale or forged `lastTestRun*` fields in the body; they are ignored.
  */
object TapCronGate {

    val Remedy = "save the tap without `cronExpression`, call `test_tap`, then `update_tap` with the cron"

    /** Remedy for the STORE lane (`POST /tap/script`, AI script endpoints): the
      * stored tap still carries its cron, so re-saving without a cron would hit
      * the same gate. The cron has to be cleared on the stored tap first. */
    val StoreRemedy =
        "clear its cronExpression first (update_tap with an empty cron_expression), store the script, call test_tap, then update_tap with the cron"

    /** `existing` is the STORED tap (null when the name is new); `incoming` is
      * the request body after script-reference preservation. Returns the 409
      * refusal message, or None to allow the save. */
    def check(existing: TapConfig, incoming: TapConfig): Option[String] = checkWith(existing, incoming, t => TapScriptIdentity.of(t))

    /** [[check]] with the script identities taken from `idOf` (production:
      * `TapScriptIdentity.of`, which reads a built-in tap's script). A writer
      * that re-checks under a tap's lock passes identities computed before it
      * took the lock ([[TapScriptIdentities]]); the decision is otherwise
      * the same. */
    def checkWith(existing: TapConfig, incoming: TapConfig, idOf: TapConfig => Option[String]): Option[String] = {
        val incomingCron = blankToNull(incoming.cronExpression)
        if (incomingCron == null) return None

        val name = incoming.name
        val existingCron = if (existing == null) null else blankToNull(existing.cronExpression)
        val cronChanged = existingCron != incomingCron

        if (existing == null)
            return Some(refusal(name, "its script has never passed a test run"))

        val incomingId = idOf(incoming)
        val stamp = blankToNull(existing.lastTestRunScriptId)
        val testedGreen = "success".equalsIgnoreCase(existing.lastTestRunStatus)

        if (stamp != null) {
            // Stamped tap: the stamp names the exact bytes that passed the test.
            val identityMatches = stampMatches(stamp, incomingId)
            if (identityMatches && testedGreen) None
            else if (!identityMatches)
                Some(refusal(name, ScriptChangedReason))
            else Some(refusal(name, "its script has never passed a test run"))
        } else {
            // Legacy / unstamped tap (pre-upgrade or never tested).
            val existingId = idOf(existing)
            val scriptUnchanged = incomingId.isDefined && incomingId == existingId
            // Unrelated edit (cron untouched) on a legacy tap whose script the
            // store cannot read right now: the reference itself is unchanged, so
            // nothing new is being scheduled. No identity is minted either way.
            val sameUnreadableRef = incomingId.isEmpty && existingId.isEmpty && sameScriptRef(existing, incoming)
            if (!cronChanged && (scriptUnchanged || sameUnreadableRef)) None
            else if (!cronChanged)
                Some(refusal(name, ScriptChangedReason))
            else {
                val ranGreen = "success".equalsIgnoreCase(existing.lastRunStatus)
                if (scriptUnchanged && (testedGreen || ranGreen)) None
                else if (!scriptUnchanged)
                    Some(refusal(name, ScriptChangedReason))
                else Some(refusal(name, "its script has never passed a test run"))
            }
        }
    }

    /** The refusal reason when the stamp no longer names the script; the
      * ordered catalog enable keys on it to test once and retry. */
    val ScriptChangedReason = "its script changed since it last passed a test run"

    /** Does `tap` (the STORED tap) carry a passing test that this gate would
      * honour for its current script? Stamped taps: last test green AND the
      * stamp equals `currentId` (the same comparison `check` makes). Legacy
      * unstamped taps: last test green (`check` then only needs the stored
      * script unchanged, which holds when scheduling the stored tap as is).
      * `currentId` is evaluated only for a green, stamped tap. */
    def hasPassingTestFor(tap: TapConfig, currentId: => Option[String]): Boolean =
        tap != null && "success".equalsIgnoreCase(tap.lastTestRunStatus) && {
            val stamp = blankToNull(tap.lastTestRunScriptId)
            stamp == null || stampMatches(stamp, currentId)
        }

    private def stampMatches(stamp: String, id: Option[String]): Boolean = id.contains(stamp)

    /** Up-front gate for `POST /tap/script`: may `script` replace the stored
      * bytes of `existing`? Evaluated BEFORE anything is written, so a refused
      * edit under a cron never commits to the repo or MinIO (a commit that the
      * tap is not repointed at would leave the repo head ahead of the pin and
      * every later store would fail the drift check).
      *
      * Rule: nothing to gate when the tap is new or unscheduled; identical
      * bytes are a no-op; different (or unreadable stored) bytes under a cron
      * are the "script changed" refusal — the remedy clears the cron first.
      * `readScript` reads the CURRENT stored bytes of `existing`. */
    def checkScriptStore(existing: TapConfig, script: String, readScript: TapConfig => Option[String]): Option[String] = {
        if (existing == null || blankToNull(existing.cronExpression) == null) return None
        // These exact bytes passed a scratch rehearsal (an incident's candidate
        // fix): that counts as their test run, so they may replace the script.
        if (rehearsed(existing, script)) return None
        val stored = scala.util.Try(readScript(existing)).toOption.flatten
        // Exact equality on normalised text: the object-store reader joins
        // lines and drops the trailing newline, and editors differ on CRLF /
        // final newline — none of that is a script change.
        if (stored.exists(normalise(_) == normalise(script))) None
        else Some(storeRefusal(existing.name))
    }

    /** Does the STORED tap carry a passing test stamped for exactly `script`
      * as text (`TapScriptIdentity.ofText`)? Written by the incident runner
      * when a scratch rehearsal of a candidate script passes, before the fix
      * is stored. For a built-in tap a regular `mode=test` stamp has the same
      * form, so a match there also means these bytes passed. Never true for
      * HTTP taps (no script). */
    def rehearsed(existing: TapConfig, script: String): Boolean =
        existing != null && !existing.isHttp && script != null &&
            "success".equalsIgnoreCase(existing.lastTestRunStatus) &&
            Option(blankToNull(existing.lastTestRunScriptId)).contains(TapScriptIdentity.ofText(script))

    /** The store lane (`POST /tap/script`) after it wrote `script`: when the
      * stored tap's stamp is a rehearsal of exactly these bytes, the stamp
      * moves with them onto the new reference (`idOf(repointed)` — the same
      * hash on built-in storage, the new commit pin on a code repository).
      * Returns `repointed` with the carried stamp, or None when no rehearsal
      * applies or the new reference yields no identity. */
    def carryRehearsedStamp(existing: TapConfig, script: String, repointed: TapConfig, idOf: TapConfig => Option[String]): Option[TapConfig] =
        if (!rehearsed(existing, script)) None
        else scala.util.Try(idOf(repointed)).toOption.flatten.map(id => repointed.copy(lastTestRunScriptId = id))

    /** Up-front gate for the AI script endpoints (`/tap/generate|fix|review|optimize`),
      * which always write NEW bytes: a SCHEDULED tap must never be repointed at
      * them, regardless of storage lane (for a repo-backed tap the identity is
      * the pinned commit, so `check` alone would let a scriptPath swap through).
      * None when the tap is new, unscheduled, or the path is unchanged. */
    def checkAiRepoint(existing: TapConfig, newScriptPath: String): Option[String] = {
        if (existing == null || blankToNull(existing.cronExpression) == null) return None
        if (blankToNull(newScriptPath) == blankToNull(existing.scriptPath)) None
        else Some(storeRefusal(existing.name))
    }

    private def normalise(text: String): String =
        if (text == null) "" else text.replace("\r\n", "\n").replaceAll("\\s+$", "")

    /** The store-lane refusal: same "cannot be scheduled: " prefix (the wizard
      * keys on it), store-lane remedy. Also used by the AI script endpoints
      * when they decline to repoint a scheduled tap. */
    def storeRefusal(name: String): String =
        "Tap '" + name + "' cannot be scheduled: " + ScriptChangedReason + ". Remedy: " + StoreRemedy + "."

    private def sameScriptRef(a: TapConfig, b: TapConfig): Boolean =
        a.isHttp == b.isHttp &&
            blankToNull(a.endpointUrl) == blankToNull(b.endpointUrl) &&
            blankToNull(a.scriptStorage) == blankToNull(b.scriptStorage) &&
            blankToNull(a.scriptPath) == blankToNull(b.scriptPath) &&
            blankToNull(a.scriptRepoPath) == blankToNull(b.scriptRepoPath) &&
            blankToNull(a.scriptCommitSha) == blankToNull(b.scriptCommitSha)

    private def refusal(name: String, reason: String): String =
        "Tap '" + name + "' cannot be scheduled: " + reason + ". Remedy: " + Remedy + "."

    /** Blank / whitespace-only `cronExpression` → null on the config about to be
      * stored (save and version-restore both call this before `check`). A blank
      * cron means "unscheduled"; stored verbatim it would throw in the scheduler
      * on every tick. */
    def normalizeCron(tap: TapConfig): TapConfig =
        if (tap != null && tap.cronExpression != null && tap.cronExpression.trim.isEmpty) tap.copy(cronExpression = null) else tap

    private def blankToNull(s: String): String = if (s == null || s.trim.isEmpty) null else s
}
