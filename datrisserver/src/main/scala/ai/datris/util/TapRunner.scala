package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{
    CodeRepoConfig,
    CsvAttributes,
    DatrisEnvironment,
    DatrisException,
    Destination,
    GlobalJobContext,
    PipelineConfig,
    ScratchConfig,
    StagedFormat,
    StagedPayload,
    TapConfig,
    TapDocumentLedger,
    TapFeedInfo,
    TapRunLog
}
import ai.datris.controller.{JobRunner, StreamNotifier}
import com.google.gson.{Gson, JsonArray, JsonElement, JsonParser, JsonPrimitive}
import org.slf4j.{Logger, LoggerFactory}

import java.io.{BufferedInputStream, ByteArrayInputStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.{Date, TimeZone, UUID}

object TapRunner {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    /** The run mode that rehearses a tap into the scratch destination: the
      * script runs (optionally an unsaved candidate), its output goes through
      * the real pipeline with the destination swapped for `scratch`, and
      * nothing is stamped on the tap nor committed to its cursor. */
    val ScratchMode = "scratch"

    /** Every persistent side effect of a run, so specs can drive the runner
      * without Mongo / MinIO / a pipeline. Production wiring below. */
    trait Effects {
        def writeTap(tap: TapConfig): Unit
        def readState(tapName: String): String
        def commitState(state: TapState): Unit

        /** A run's status write: `delta` sets the run's own fields
          * ([[TapConfigIO.runFieldsOf]] of the run's copy) on the stored tap.
          * Production: [[TapConfigIO.updateRunState]] (edits made during the
          * run are kept; a deleted or recreated tap is not written). The
          * default hands the run's whole copy to [[writeTap]], so a fake that
          * overrides only `writeTap` sees exactly what it saw before. */
        def updateRunState(tap: TapConfig, delta: TapConfig => TapConfig): Unit = writeTap(delta(tap))

        /** The state row read once at run start; its `state` is the blob the
          * run injects. Default over [[readState]] (no time or author). */
        def readStateRow(tapName: String): TapState = {
            val s = readState(tapName)
            if (s == null) null else TapState(tapName, s)
        }

        /** Commit `next` only when the stored row is still `expected` and the
          * tap is still `tap`; true when committed. Production:
          * [[TapStateIO.commitIfUnchanged]]. Default: a blind [[commitState]]. */
        def commitStateIfUnchanged(expected: TapState, next: TapState, tap: TapConfig): Boolean = { commitState(next); true }
        def writeRunLog(log: TapRunLog): Unit
        def readPipeline(name: String): PipelineConfig

        /** Every stored pipeline, to follow a target renamed while the run
          * was under way ([[feedTarget]]). Read on the run thread, outside
          * every lock, and only when the target is not stored at feed time.
          * May throw: the run then fails, retry-safe, nothing fed. */
        def readAllPipelines(): Seq[PipelineConfig] = PipelineConfigIO.readAll(DatrisEnvironment.current.pipelineTableName)

        /** The stored tap, as evidence that a rename of the run's target was
          * of this tap's target (its re-point landed): read on the run thread,
          * outside every lock, only when the target is not stored and another
          * pipeline lists it as an earlier name. Null when not stored. */
        def readTap(name: String): TapConfig = TapConfigIO.read(DatrisEnvironment.current.tapTableName, name)

        /** The document ledger of a document tap: uri -> content hash. */
        def knownDocumentHashes(tapName: String): Map[String, String] =
            TapDocumentLedgerIO.getKnownHashes(DatrisEnvironment.current.tapLedgerTableName, tapName)

        def readDocument(tapName: String, uri: String): TapDocumentLedger =
            TapDocumentLedgerIO.read(DatrisEnvironment.current.tapLedgerTableName, tapName, uri)

        def writeDocument(entry: TapDocumentLedger): Unit = TapDocumentLedgerIO.write(DatrisEnvironment.current.tapLedgerTableName, entry)

        def deleteDocument(tapName: String, uri: String): Unit =
            TapDocumentLedgerIO.delete(DatrisEnvironment.current.tapLedgerTableName, tapName, uri)

        /** Stage one document's bytes in the config bucket under `key`. */
        def stageDocument(key: String, bytes: Array[Byte]): Unit =
            ObjectStoreUtil.writeBucketObjectFromStream(
                DatrisEnvironment.current.environment + "-config",
                key,
                new ByteArrayInputStream(bytes),
                bytes.length.toLong
            )

        /** Hand one document to a pipeline run; returns the job's pipeline
          * token. A pipeline that is not stored throws
          * [[ai.datris.controller.PipelineNotStoredException]]. */
        def submitDocument(bytes: Array[Byte], filename: String, pipeline: String, publisherToken: String, tapFeed: TapFeedInfo): String =
            PipelineIngestGate.admit(pipeline) {
                val jc = new StreamNotifier().process(bytes, filename, pipeline, publisherToken, tapFeed)
                GlobalJobContext.addJobContext(jc)
                jc.pipelineToken
            }

        /** Hand a staged payload to one pipeline run; returns the job's
          * pipeline token. `configOverride` null = the stored config. */
        def submit(
            staged: StagedPayload,
            sizeHint: Long,
            filename: String,
            pipeline: String,
            publisherToken: String,
            tapFeed: TapFeedInfo,
            configOverride: PipelineConfig
        ): String

        /** The tap owner's identity, for the feed rule ([[feedRefusal]])
          * and for who the run's callback reads are held to ([[heldTo]]): read
          * on the run thread, at most once per run, before the script runs. A
          * null owner is full access with no store read. May throw: the run
          * then fails before anything runs or is fed. */
        def resolveOwner(label: String): ai.datris.auth.TapPrincipal.Resolution = ai.datris.auth.TapPrincipal.resolve(label)

        /** The identities the tap's last script editor stands for, as a run
          * is held to it ([[ai.datris.auth.TapPrincipal.editorWith]] over the
          * author of the newest version that changed the script, platform
          * authors skipped: [[TapLastEditor]]; a name that is both a user and a
          * live key is both; an author that no longer exists is `Unresolved`;
          * Nil when there is none). May throw. */
        def resolveLastEditor(tapName: String): List[ai.datris.auth.TapPrincipal.Resolution] =
            TapLastEditor.live.identities(tapName)

        /** Who last changed the tap's code, as the run is held to it
          * (plans/stories/tap-script-author-field.md): a tap carrying a
          * recorded author is that identity, with no version read
          * ([[ai.datris.auth.TapPrincipal.authorWith]] over the live user and
          * key stores; `none` is nobody); a tap not recorded yet is v1.65.0's
          * derivation, [[resolveLastEditor]]. May throw. */
        def resolveScriptAuthor(tap: TapConfig): List[ai.datris.auth.TapPrincipal.Resolution] =
            TapScriptAuthor.Lookup.forRun(n => resolveLastEditor(n)).identitiesWith(tap, n => UserStore.find(n), l => APIKeyValidator.resolveByLabel(l))

        /** The enabled code repository configuration, for the script area
          * guard ([[scriptAreaRefusal]]): read on the run thread, outside any
          * tap lock, at most once per run and only for a tap stored in a code
          * repository with a path ([[ai.datris.api.TapReferenceRules.effectiveRepo]]).
          * None when no repository is enabled. May throw: the run then fails,
          * retry-safe, as any store failure. */
        def enabledRepo(): Option[CodeRepoConfig] = CodeRepoConfigIO.readEnabled()
    }

    /** The run error of a run refused by the script area guard: what was
      * refused (tap, path, prefix) first, then the remedy. `onlyMove`: the
      * path is in a `pipelines` folder (or is an earlier prefix's pipeline
      * CodeGen script), which no recorded prefix brings inside the area, so
      * only the storage move is offered. */
    private[util] def scriptOutsideAreaError(tap: TapConfig, path: String, prefix: String, onlyMove: Boolean = false): String =
        "Tap '" + tap.name + "' was not run: its script '" + path + "' in the code repository is outside the tap script area (path prefix '" +
            prefix + "' or a recorded earlier prefix, not in a pipelines/ folder). " +
            (if (onlyMove)
                 "A script in a pipelines/ folder is never inside the area, so recording a prefix does not help: move the tap's script to " +
                     "built-in storage and back, which stores it at the tap's own path under the current path prefix."
             else
                 "Move the tap's script to built-in storage and back, which stores it at the tap's own path under the current path prefix, " +
                     "or record the prefix it sits under in the code repository's earlierPathPrefixes.")

    /** The script area guard of a run (plans/stories/tap-repository-script-guard-enforced.md,
      * D1 a, D2, D5): Some(run error) when the run would read the stored
      * script (`scriptOverride` null) of a tap stored in the enabled code
      * repository outside the tap script area
      * ([[ai.datris.api.TapReferenceRules.repoOutsideArea]], the predicate the
      * doctor scan's `outsideArea` group and rule 6 use). None, without
      * calling `enabledRepo`, for a run of a candidate script, an HTTP tap, a
      * built-in tap, a genuine catalog placeholder and a repository tap with
      * no path; None for a disabled repository (`enabledRepo` None: the
      * repository store answers [[GithubScriptStore.TapDisabledMessage]]). A
      * configuration read that throws is thrown. */
    private[util] def scriptAreaRefusal(tap: TapConfig, enabledRepo: () => Option[CodeRepoConfig], scriptOverride: String = null): Option[String] = {
        if (scriptOverride != null || tap == null || ai.datris.api.TapReferenceRules.genuinePlaceholder(tap)) return None
        ai.datris.api.TapReferenceRules.effectiveRepo(tap).flatMap { path =>
            Option(enabledRepo()).flatten.collect {
                case cfg if ai.datris.api.TapReferenceRules.repoOutsideArea(path, cfg) =>
                    scriptOutsideAreaError(
                        tap,
                        path,
                        ai.datris.api.TapReferenceRules.normalizePrefix(cfg.pathPrefix),
                        onlyMove = ai.datris.api.TapReferenceRules.repoOutsideOnlyMovable(path, cfg)
                    )
            }
        }
    }

    /** The run error of a run whose target pipeline is not stored and cannot
      * be followed (plans/stories/pipeline-rename-during-tap-run.md, D3). */
    private[util] def targetGoneError(pipeline: String): String =
        "Target pipeline " + pipeline + " no longer exists (it was deleted, or renamed and the new name could not be determined); nothing was loaded. " +
            "Point the tap at a pipeline and run it again."

    /** A failure decided before anything (more) is fed: the run is stored
      * failed (retry-safe only as `retrySafe` says), the cursor not
      * committed. `targetGone` marks the D3 case
      * ([[TapScriptResult.targetGone]]). */
    private[util] final class UnfedFailure(
        message: String,
        val targetGone: Boolean,
        val retrySafe: Boolean = false,
        // The text when `n` documents were loaded before this failure (a
        // document run); null when the text does not depend on it.
        val afterLoaded: Int => String = null,
        // A feed refusal on a followed target: audited by the run with the
        // final text ((tap as fed, audit action, reason)).
        val refusal: Option[(TapConfig, String, String)] = None
    ) extends DatrisException(message) {

        /** This failure in a document run that loaded `n` documents first:
          * the text says so, and it is never retry-safe. */
        def withLoaded(n: Int): UnfedFailure =
            if (n <= 0) this
            else
                new UnfedFailure(
                    if (afterLoaded != null) afterLoaded(n) else message + " (" + n + " document(s) were loaded before this failure; the rest were not.)",
                    targetGone,
                    retrySafe = false,
                    afterLoaded = afterLoaded,
                    refusal = refusal
                )
    }

    /** A store failure while resolving the target again at a hand-off: the
      * run fails, retry-safe when nothing was handed over (`retrySafe`). */
    private[util] def refollowStoreFailure(e: Exception, retrySafe: Boolean): UnfedFailure =
        new UnfedFailure(Option(e.getMessage).filter(_.nonEmpty).getOrElse(e.getClass.getSimpleName), targetGone = false, retrySafe = retrySafe)

    /** D3 for a document run that loaded some documents before its target
      * disappeared. */
    private[util] def targetGonePartialError(pipeline: String, loaded: Int): String =
        "Target pipeline " + pipeline + " no longer exists (it was deleted, or renamed and the new name could not be determined); " +
            loaded + " document(s) were loaded before that and the rest were not. Point the tap at a pipeline and run it again."

    /** The run-log line of a run that followed its target's rename (D2). */
    private[util] def followedLine(from: String, to: String): String =
        "target pipeline " + from + " was renamed to " + to + " during this run; loaded into " + to

    /** Where a run whose target is `name` feeds (D2, D3). Pure. `stored` is
      * the stored config of `name` (null when not stored), `all` every stored
      * pipeline. A stored target is itself; otherwise only a rename is
      * followed: the single live pipeline listing `name` in `previousNames`
      * ([[PipelineAliases.ownerOf]]; a chain resolves to the last name).
      * Deleted, or listed by several pipelines: Left(the D3 text). A name
      * freed by a rename and reused by a new pipeline is that pipeline. */
    private[util] def feedTarget(name: String, stored: PipelineConfig, all: Seq[PipelineConfig]): Either[String, String] =
        if (stored != null) Right(name)
        else
            Option(PipelineAliases.ownerOf(name, Option(all).getOrElse(Nil))).map(_.name).filter(n => n != null && n.nonEmpty) match {
                case Some(q) => Right(q)
                case None => Left(targetGoneError(name))
            }

    private def ownerUncheckable(tap: TapConfig, why: String): DatrisException =
        new DatrisException("Tap '" + tap.name + "' was not run: its owner could not be checked (" + why + ")")

    /** The owner through `fx`, or a [[DatrisException]] naming the tap: a
      * store failure, or a lookup that answers nothing. */
    private def ownerOf(tap: TapConfig, fx: Effects): ai.datris.auth.TapPrincipal.Resolution = {
        val owner =
            try fx.resolveOwner(tap.createdByKeyLabel)
            catch { case e: Exception => throw ownerUncheckable(tap, e.getMessage) }
        if (owner == null) throw ownerUncheckable(tap, "the lookup answered nothing")
        owner
    }

    /** The feed rule for a push run of the stored `tap`, decided before its
      * script runs: Some((audit action, run error)) when the run is refused,
      * None when it may go on. Only a tap with a target is checked; a catalog
      * placeholder tap never is. The owner is resolved once
      * ([[Effects.resolveOwner]]: with API keys on, an owner `anonymous` that
      * is also a live key's label is that key, E7); the target is read once,
      * and only for an owner whose loads are checked. Refused: an owner that
      * no longer exists ([[TapOwnerScopeScan.ownerUnresolved]], E10), and an
      * owner whose loads are checked that may not load into the stored target
      * ([[TapOwnerScopeScan.feedOutsideOwner]] for a limited owner,
      * [[TapOwnerScopeScan.feedOutsideLoadChecked]] for one that is not, E9:
      * the predicates the doctor row uses). A target not stored is left to the
      * feed, which follows a rename or fails the run ([[feedTarget]]; the rule
      * is evaluated again on a followed target). A store failure, or a lookup
      * that answers nothing, throws. */
    private[util] def feedRefusal(tap: TapConfig, fx: Effects): Option[(String, String)] =
        feedRefusalWith(tap, () => ownerOf(tap, fx), fx).map(r => (r.action, r.message))

    /** A feed refusal: the audit action, the run error, and the audit
      * `reason` metadata (null when the action says it all). */
    private final case class FeedRefusal(action: String, message: String, reason: String)

    /** Audit `reason` of an E9 refusal: the owner's loads are checked but it is not limited. */
    val OwnerLoadCheckedReason = "owner-load-checked"

    /** Audit `reason` of an E7 refusal: the owner label `anonymous` is a live key's label. */
    val OwnerLabelIsKeyReason = "owner-label-is-key"

    private def feedRefusalWith(tap: TapConfig, owner: () => ai.datris.auth.TapPrincipal.Resolution, fx: Effects): Option[FeedRefusal] = {
        if (tap == null || tap.targetPipeline == null || tap.targetPipeline.trim.isEmpty || TapOwnerScopeScan.placeholder(tap)) return None
        owner() match {
            case o if TapOwnerScopeScan.ownerUnresolved(o) =>
                Some(FeedRefusal(TapOwnerScopeReport.OwnerUnresolvedAction, TapOwnerScopeReport.ownerUnresolvedError(tap), null))
            case o @ ai.datris.auth.TapPrincipal.Resolved(rk) if rk != null && ai.datris.auth.CallerVisibility.loadChecked(rk) =>
                val target = fx.readPipeline(tap.targetPipeline)
                val limitedOwner = TapOwnerScopeScan.feedOutsideOwner(o, target)
                if (limitedOwner || TapOwnerScopeScan.feedOutsideLoadChecked(o, target)) {
                    // An owner `anonymous` is full access unless the key store
                    // answered for that label (E7): it resolved to that key.
                    val reason =
                        if (tap.createdByKeyLabel == "anonymous") OwnerLabelIsKeyReason
                        else if (!limitedOwner) OwnerLoadCheckedReason
                        else null
                    Some(FeedRefusal(TapOwnerScopeReport.FeedOutsideOwnerAction, TapOwnerScopeReport.feedOutsideOwnerError(tap), reason))
                } else None
            case _ => None
        }
    }

    /** Kind words the run log and the refusal record use. */
    val OwnerKind = "owner"
    val EditorKind = "last editor"
    val CallerKind = "caller"
    val GoneOwnerKind = "owner (it no longer exists, so reads stay in the tap's own catalog)"
    val GoneEditorKind = "last editor (it no longer exists, so the script reads no pipelines or taps until the script is taken over)"

    /** Who a run of `tap` in `mode` is held to on the callback
      * (plans/stories/tap-runs-hold-owner-scope-enforced.md, E1 a, E1b, E2-E5,
      * E10; lead rulings 1 and 2). `actingAs` None = unattended (scheduler,
      * retry, recovery rehearsal).
      *  - API keys off (E3), or a genuine catalog placeholder
      *    ([[ai.datris.api.TapReferenceRules.genuinePlaceholder]], E5): today's
      *    bundle, nothing read.
      *  - test: the caller only (capabilities and limits); owner and last
      *    editor are not read.
      *  - any other run of a stored tap: the owner and the last editor
      *    ([[Effects.resolveScriptAuthor]]: the recorded script author, else
      *    [[Effects.resolveLastEditor]]); an owner that no longer exists
      *    holds reads to the tap's own catalog (E10); a last editor that no
      *    longer exists holds the run to no pipeline and no tap read
      *    ([[ai.datris.auth.TapRunTokens.NoReads]], E6 d, owner ruling
      *    2026-12-07) until the script is taken over, whatever else holds it; a
      *    name that is both a user and a live key holds reads to both (E6 b);
      *    a manual run adds the caller's catalog and ownership limits, never
      *    its missing capabilities.
      * Capability narrowing under `CAPABILITY_ENFORCEMENT=log-only` (E2) is
      * decided by the route gate, which lets it through as would-deny.
      * A store failure throws. */
    def heldTo(tap: TapConfig, mode: String, actingAs: Option[ai.datris.model.ResolvedKey], fx: Effects): ai.datris.auth.TapRunTokens.HeldTo =
        heldToWith(tap, mode, actingAs, () => ownerOf(tap, fx), () => fx.resolveScriptAuthor(tap))

    private def heldToWith(
        tap: TapConfig,
        mode: String,
        actingAs: Option[ai.datris.model.ResolvedKey],
        owner: () => ai.datris.auth.TapPrincipal.Resolution,
        editor: () => List[ai.datris.auth.TapPrincipal.Resolution]
    ): ai.datris.auth.TapRunTokens.HeldTo = {
        import ai.datris.auth.TapPrincipal.{Resolved, Unresolved}
        import ai.datris.auth.TapRunTokens.HeldTo
        val keysOn = Option(DatrisEnvironment.values).exists(_.useApiKeys)
        if (!keysOn || tap == null || ai.datris.api.TapReferenceRules.genuinePlaceholder(tap)) return HeldTo()
        val caller = actingAs.filter(_ != null)
        if (mode == "test") return HeldTo(reads = caller.toSeq, kinds = caller.map(_.label -> CallerKind).toMap)
        val o = owner()
        val ownerKey = o match { case Resolved(rk) if rk != null => Seq(rk); case _ => Nil }
        val gone = if (o == Unresolved) Seq(ai.datris.auth.TapRunTokens.ownCatalog(tap.catalog)) else Nil
        val identities =
            try Option(editor()).getOrElse(Nil)
            catch {
                case e: Exception =>
                    throw new DatrisException("Tap '" + tap.name + "' was not run: its last editor could not be checked (" + e.getMessage + ")")
            }
        val editors = identities.collect { case Resolved(rk) if rk != null => rk }
        // A last editor that no longer exists reads no pipeline and no tap
        // (E6 d, owner ruling 2026-12-07), whatever the tap's catalog: revoking
        // a key or deleting a user never widens what its script reads. Beside
        // an owner that no longer exists or an editor that still exists, the
        // intersection is still nothing readable.
        val goneEditor = if (identities.contains(Unresolved)) Seq(ai.datris.auth.TapRunTokens.NoReads) else Nil
        // A label held in two roles keeps the first kind named.
        val kinds = (caller.toSeq.map(_.label -> CallerKind) ++ gone.map(_.label -> GoneOwnerKind) ++ goneEditor.map(_.label -> GoneEditorKind) ++
            editors.map(_.label -> EditorKind) ++ ownerKey.map(_.label -> OwnerKind)).toMap
        HeldTo(reads = ownerKey ++ editors, limits = gone ++ goneEditor ++ caller.toSeq, kinds = kinds)
    }

    object ProductionEffects extends Effects {
        // A run's status writes are deltas of its own fields (updateRunState);
        // writeTap stays for callers that hand a whole status copy.
        override def writeTap(tap: TapConfig): Unit = TapConfigIO.writeRunState(tap)
        override def readState(tapName: String): String = TapStateIO.readStateJson(tapName)
        override def commitState(state: TapState): Unit = TapStateIO.write(state)
        override def updateRunState(tap: TapConfig, delta: TapConfig => TapConfig): Unit = TapConfigIO.updateRunState(tap)(delta)
        override def readStateRow(tapName: String): TapState = TapStateIO.read(tapName)
        override def commitStateIfUnchanged(expected: TapState, next: TapState, tap: TapConfig): Boolean =
            TapStateIO.commitIfUnchanged(expected, next, tap)
        override def writeRunLog(log: TapRunLog): Unit = {
            val key = log.tapName + "|" + log.runTime
            // Stamp top-level created_at so the Ops activity dashboard can do an
            // indexed time-range scan across all taps without per-tap fan-out.
            // Old rows without created_at are simply absent from the new endpoint;
            // they'll roll off the dashboard window naturally.
            val nowMs: java.lang.Long = System.currentTimeMillis()
            NoSQLDbUtil.putItemJSON(DatrisEnvironment.current.tapLogTableName, "key", key, "value", new Gson().toJson(log), "created_at", nowMs)
        }
        override def readPipeline(name: String): PipelineConfig = PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, name)
        override def submit(
            staged: StagedPayload,
            sizeHint: Long,
            filename: String,
            pipeline: String,
            publisherToken: String,
            tapFeed: TapFeedInfo,
            configOverride: PipelineConfig
        ): String =
            // Counted in on the pipeline from the notifier's config read until
            // the job is listed (PipelineIngestGate); no lock is held here.
            PipelineIngestGate.admit(pipeline) {
                val jobContext = staged.format match {
                    // A CSV projection goes through the InputStream overload so schema
                    // evolution and the CSV parser run exactly as for an upload.
                    case StagedFormat.Delimited(_) =>
                        val source = new BufferedInputStream(Files.newInputStream(Paths.get(staged.path)))
                        new StreamNotifier().process(source, sizeHint, filename, pipeline, publisherToken, tapFeed, configOverride)
                    case _ =>
                        new StreamNotifier().process(staged, sizeHint, filename, pipeline, publisherToken, tapFeed, configOverride)
                }
                GlobalJobContext.addJobContext(jobContext)
                jobContext.pipelineToken
            }
    }

    @volatile private[util] var effects: Effects = ProductionEffects

    /**
     * Execute a tap: run the script, feed results to the target pipeline.
     *
     * @param tapConfig the tap to run
     * @param mode "run" persists to the pipeline and updates tap status; "test" just executes and returns without persisting
     * @param params per-run params injected as DATRIS_TAP_PARAM_<key> env vars (date range, id list, etc.)
     * @param trigger what initiated the run: "cron" (TapScheduler) or "manual" (UI/API/MCP).
     *                Persisted on the tap so the scheduler only auto-retries cron failures.
     * @return TapScriptResult with fetched records
     */
    def run(
        tapConfig: TapConfig,
        mode: String = "run",
        testLimit: Int = 0,
        params: Map[String, String] = Map.empty,
        trigger: String = "manual",
        scriptOverride: String = null,
        actingAs: Option[ai.datris.model.ResolvedKey] = None
    ): TapScriptResult = {
        val push = mode == "run"
        // Scratch never stamps or commits (push stays false) but does feed the
        // pipeline — into the scratch destination — so it gets a publisher token.
        val scratch = mode == ScratchMode
        val fx = effects
        val publisherToken = if (push || scratch) UUID.randomUUID().toString else null
        val sdf = new SimpleDateFormat(DatrisEnvironment.current.dateFormat)
        sdf.setTimeZone(TimeZone.getTimeZone(DatrisEnvironment.current.dateTimezone))
        val now = sdf.format(new Date())
        val startMs = System.currentTimeMillis()
        // Flipped immediately before the first pipeline submission (records or
        // the first document). A failure with this still false provably fed
        // nothing downstream, so an automatic re-run cannot double-write (the
        // retry-safety gate).
        var feedStarted = false
        val markFed: () => Unit = () => feedStarted = true
        // The script result, so the finally can drop the tap run's own staging
        // directory once the last StreamNotifier hand-off is done (real runs).
        // Test runs keep it: the API layer previews the staged file, then releases.
        var scriptResult: TapScriptResult = null

        // Only update status in DB for real runs, not tests.
        // The running mark carries this process's id, and the run is live in
        // this process from just before the mark until after its last status
        // write (the finally below), so a mark no run is behind any more is
        // cleared by TapRunningReset (plans/stories/tap-definition-writes-serialised.md).
        // Every final status write clears the id.
        if (push) {
            registerLiveRun(tapConfig.name)
            try {
                val runningConfig = tapConfig.copy(
                    lastRunStatus = "running",
                    lastRunTime = now,
                    lastRunError = null,
                    lastRunTrigger = trigger,
                    lastRunInstance = TapRunInstance.id
                )
                fx.updateRunState(tapConfig, TapConfigIO.runFieldsOf(runningConfig))
            } catch {
                case e: Throwable =>
                    unregisterLiveRun(tapConfig.name)
                    throw e
            }
        }

        try {
            // The feed rule (plans/stories/tap-runs-hold-owner-scope-enforced.md,
            // E9 b, E10): a push run of a stored tap whose owner no longer
            // exists, or whose limited owner may not load into the target, is
            // refused before its script runs. A store failure throws (the run
            // fails, retry-safe, nothing fed).
            // The owner is read at most once per run, shared by the feed rule
            // and by who the callback reads are held to.
            var ownerRead: Option[ai.datris.auth.TapPrincipal.Resolution] = None
            val owner = () => { if (ownerRead.isEmpty) ownerRead = Some(ownerOf(tapConfig, fx)); ownerRead.get }
            val refused = if (push) feedRefusalWith(tapConfig, owner, fx) else None
            if (refused.isDefined) {
                val FeedRefusal(action, msg, reason) = refused.get
                val durationMs = System.currentTimeMillis() - startMs
                // Structural: a retry hits the same wall, so it is not retry-safe.
                fx.updateRunState(
                    tapConfig,
                    TapConfigIO.runFieldsOf(
                        tapConfig.copy(
                            lastRunStatus = "failure",
                            lastRunTime = now,
                            lastRunRecordCount = 0,
                            lastRunError = msg,
                            lastRunTrigger = trigger,
                            lastRunInstance = null,
                            // the script did not run: the last run's callback mark is kept
                            lastRunRetrySafe = false
                        )
                    )
                )
                writeRunLog(tapConfig.name, now, "failure", 0, null, null, msg, mode, durationMs, scriptCommitSha = tapConfig.scriptCommitSha)
                TapOwnerScopeReport.feedRefused(tapConfig, action, trigger, msg, actingAs, reason)
                return TapScriptResult(null, 0, msg)
            }

            // The script area guard (plans/stories/tap-repository-script-guard-enforced.md):
            // a run that would read a code repository script outside the tap
            // script area is refused before the script is read, in every mode
            // and trigger. The enabled configuration is read here, on the run
            // thread and outside any tap lock, at most once, and only for a
            // repository tap; a read that throws goes to the catch below
            // (failure, retry-safe). Structural: not retry-safe, and the typed
            // flag tells the scheduler to ask no AI fix and open no incident.
            val outsideArea = scriptAreaRefusal(tapConfig, () => fx.enabledRepo(), scriptOverride)
            if (outsideArea.isDefined) {
                val msg = outsideArea.get
                val durationMs = System.currentTimeMillis() - startMs
                if (push)
                    fx.updateRunState(
                        tapConfig,
                        TapConfigIO.runFieldsOf(
                            tapConfig.copy(
                                lastRunStatus = "failure",
                                lastRunTime = now,
                                lastRunRecordCount = 0,
                                lastRunError = msg,
                                lastRunTrigger = trigger,
                                lastRunInstance = null,
                                // the script did not run: the last run's callback mark is kept
                                lastRunRetrySafe = false
                            )
                        )
                    )
                writeRunLog(tapConfig.name, now, "failure", 0, null, null, msg, mode, durationMs, scriptCommitSha = tapConfig.scriptCommitSha)
                return TapScriptResult(null, 0, msg, scriptOutsideArea = true)
            }

            // Who the callback reads are held to (E1 a, E1b): decided before the
            // script runs; a failed lookup fails the run here.
            val held = heldToWith(tapConfig, mode, actingAs, owner, () => fx.resolveScriptAuthor(tapConfig))

            // Incremental-sync state from the last committed run (null on first run /
            // non-incremental taps). Read for test runs too — a test should exercise
            // the same window a real run would — but only real successful runs commit.
            // The row is kept: the commit below writes only when the stored row
            // is still this one (a manual edit or reset made during the run wins).
            val stateRow: Option[TapState] =
                try Some(fx.readStateRow(tapConfig.name))
                catch {
                    case e: Exception =>
                        logger.warn("TapRunner: state read failed for tap: " + tapConfig.name + " — running without state: " + e.getMessage)
                        None
                }
            val previousState: String = stateRow.flatMap(Option(_)).map(_.state).orNull

            // `mode` (not testLimit) picks the wall-clock ceiling: a UI test with
            // the sample checkbox off has testLimit = 0, and MCP test_tap sends none.
            val result = withRefusalNote(tapConfig, TapScriptRunner.run(tapConfig, testLimit, params, previousState, mode, scriptOverride, held))
            scriptResult = result
            if (result.callbackRefusals.nonEmpty) TapOwnerScopeReport.callbackRefused(tapConfig, mode, trigger, actingAs, result.callbackRefusals)
            val durationMs = System.currentTimeMillis() - startMs

            if (result.error != null) {
                // Script errored. This is a real failure — write it as such.
                // Script failures happen before any pipeline submission → retry-safe.
                // A timeout arrives here with the script's logs and a PARTIAL record
                // count (the rows that reached the staging file before the kill); both
                // go on the run log below. lastRunRecordCount stays 0 — nothing landed.
                // A run held by the gone-script-author rule whose reads were
                // refused fails the same way on every retry, and an agent fix is
                // platform-authored and cannot lift the hold: not retry-safe, and
                // the error names the remedy (the scheduler then asks no AI fix
                // and opens no incident, as for a feed refusal).
                val goneAuthor = readsHeldByGoneAuthor(held, result)
                val error = if (goneAuthor) goneAuthorError(tapConfig, result.error) else result.error
                if (push) {
                    val failedConfig = tapConfig.copy(
                        lastRunStatus = "failure",
                        lastRunTime = now,
                        lastRunRecordCount = 0,
                        lastRunError = error,
                        lastRunTrigger = trigger,
                        lastRunInstance = null,
                        lastRunRetrySafe = !goneAuthor,
                        lastRunUsedCallback = result.usedCallback
                    )
                    fx.updateRunState(tapConfig, TapConfigIO.runFieldsOf(failedConfig))
                }
                writeRunLog(
                    tapConfig.name,
                    now,
                    "failure",
                    result.recordCount,
                    result.dataType,
                    result.logs,
                    error,
                    mode,
                    durationMs,
                    scriptCommitSha = tapConfig.scriptCommitSha,
                    queuedMs = result.queuedMs
                )
                return if (goneAuthor) result.copy(error = error, readsHeldByGoneAuthor = true, scriptError = result.error) else result
            }

            if (result.recordCount == 0) {
                // 0 records can be legitimate (nothing new since last run) OR it can be
                // a silent misconfiguration: the secret exists but is missing a field the
                // script reads, so the script ran unauthenticated and returned nothing.
                // We only treat the latter as a failure — i.e. when the script requires a
                // credential field the secret does not provide. A run that produced records
                // never reaches here, so this can't second-guess a working tap.
                if (result.missingSecretFields.nonEmpty) {
                    val missingMsg =
                        "Tap returned 0 records: its script reads credential field(s) that secret '" +
                            tapConfig.secretName + "' does not provide — " + result.missingSecretFields.mkString(", ") +
                            ". The script ran without those credentials and returned no data. Add the missing field(s) to " +
                            "the secret (Configuration → Secrets), or update the script to match the secret."
                    if (push) {
                        // Structural (secret/script mismatch) — a retry hits the
                        // same wall, so it is not marked retry-safe.
                        val failedConfig = tapConfig.copy(
                            lastRunStatus = "failure",
                            lastRunTime = now,
                            lastRunRecordCount = 0,
                            lastRunError = missingMsg,
                            lastRunTrigger = trigger,
                            lastRunInstance = null,
                            lastRunRetrySafe = false,
                            lastRunUsedCallback = result.usedCallback
                        )
                        fx.updateRunState(tapConfig, TapConfigIO.runFieldsOf(failedConfig))
                    }
                    writeRunLog(
                        tapConfig.name,
                        now,
                        "failure",
                        0,
                        result.dataType,
                        result.logs,
                        missingMsg,
                        mode,
                        durationMs,
                        scriptCommitSha = tapConfig.scriptCommitSha,
                        queuedMs = result.queuedMs
                    )
                    return result.copy(error = missingMsg)
                }
                // Script ran cleanly but returned nothing. This is a legitimate
                // outcome for polling taps (no new data since last run), incremental
                // taps that have caught up, weekend/holiday market data, filters
                // that found nothing today. Treating it as a failure inflates the
                // Failures tile in Ops Activity, fires bogus "recovered" badges,
                // and trains agents to interpret "no new data" as "platform broken."
                // Record it as `no_records` instead — distinct status, not counted
                // as a failure, agent-visible via get_tap_logs.
                if (push) {
                    val noRecordsConfig = tapConfig.copy(
                        lastRunStatus = "no_records",
                        lastRunTime = now,
                        lastRunRecordCount = 0,
                        lastRunError = null,
                        lastRunTrigger = trigger,
                        lastRunInstance = null,
                        lastRunRetrySafe = false,
                        lastRunUsedCallback = result.usedCallback,
                        retryCount = 0
                    )
                    fx.updateRunState(tapConfig, TapConfigIO.runFieldsOf(noRecordsConfig))
                    // "Caught up, nothing new" is a legitimate cursor advance (e.g. a
                    // checked-through timestamp). A script that emitted no state simply
                    // leaves the bookmark where it was.
                    commitState(fx, tapConfig, stateRow, result, now)
                }
                writeRunLog(
                    tapConfig.name,
                    now,
                    "no_records",
                    0,
                    result.dataType,
                    result.logs,
                    null,
                    mode,
                    durationMs,
                    scriptCommitSha = tapConfig.scriptCommitSha,
                    queuedMs = result.queuedMs
                )
                return result
            }

            // A failure decided before anything (more) is fed: the target cannot
            // be followed, the followed target is refused by the feed rule
            // (audited here, with the final text), or a store read failed
            // while resolving the target again at a hand-off. Stored retry-safe
            // only as `u.retrySafe` says (nothing handed over and a retry can
            // pass); the cursor not committed. `targetGone`: the D3 case, for
            // which the scheduler asks no AI fix and opens no incident.
            def unfed(u: UnfedFailure): TapScriptResult = {
                u.refusal.foreach { case (fedTap, action, reason) =>
                    TapOwnerScopeReport.feedRefused(fedTap, action, trigger, u.getMessage, actingAs, reason)
                }
                if (push) {
                    val failedConfig = tapConfig.copy(
                        lastRunStatus = "failure",
                        lastRunTime = now,
                        lastRunRecordCount = 0,
                        lastRunError = u.getMessage,
                        lastRunTrigger = trigger,
                        lastRunInstance = null,
                        lastRunRetrySafe = u.retrySafe,
                        lastRunUsedCallback = result.usedCallback
                    )
                    fx.updateRunState(tapConfig, TapConfigIO.runFieldsOf(failedConfig))
                }
                writeRunLog(
                    tapConfig.name,
                    now,
                    "failure",
                    0,
                    result.dataType,
                    result.logs,
                    u.getMessage,
                    mode,
                    System.currentTimeMillis() - startMs,
                    scriptCommitSha = tapConfig.scriptCommitSha,
                    queuedMs = result.queuedMs
                )
                result.copy(error = u.getMessage, targetGone = u.targetGone)
            }

            // Where the run feeds (plans/stories/pipeline-rename-during-tap-run.md,
            // D2/D3 with the lead's evidence rule): `name` when it is stored;
            // otherwise the single pipeline that lists `name` as an earlier
            // name ([[feedTarget]]), and only when the stored tap now points
            // at it (the rename's re-point landed: the rename was of this
            // tap's target). Anything else fails the run with the D3 text.
            // The feed rule is checked again on a followed target. Every read
            // is on the run thread, outside every lock; a read that throws is
            // a store failure (retry-safe, nothing fed).
            var followed: Option[String] = None
            // The pipeline the run fed (before any follow during the feed).
            var fedInto: String = null
            // The pipeline the last target resolution answered: where the
            // rows went, also after a rename there and back during the feed
            // (where `followed` is cleared again).
            var loadedName: String = null
            def resolveTarget(name: String): (String, PipelineConfig) = {
                val original = tapConfig.targetPipeline
                val gone = new UnfedFailure(targetGoneError(original), targetGone = true, afterLoaded = n => targetGonePartialError(original, n))
                val stored = fx.readPipeline(name)
                if (stored != null) {
                    loadedName = name
                    return (name, stored)
                }
                val q = feedTarget(name, null, fx.readAllPipelines()) match {
                    case Left(_) => throw gone
                    case Right(n) => n
                }
                if (q != name) {
                    val storedTap = fx.readTap(tapConfig.name)
                    if (storedTap == null || !TapConfigIO.sameTap(tapConfig, storedTap) || storedTap.targetPipeline != q) throw gone
                }
                val qc = fx.readPipeline(q)
                if (qc == null) throw gone
                if (q != original) {
                    val fedTap = tapConfig.copy(targetPipeline = q)
                    // The feed rule, again, on the followed target (the owner
                    // already read at run start).
                    val refusedNow = if (push) feedRefusalWith(fedTap, owner, fx) else None
                    if (refusedNow.isDefined) {
                        val FeedRefusal(action, refusal, reason) = refusedNow.get
                        val renamed = refusal + " (Target pipeline '" + original + "' was renamed to '" + q + "' during this run; "
                        throw new UnfedFailure(
                            renamed + "nothing was loaded.)",
                            targetGone = false,
                            afterLoaded = n => renamed + n + " document(s) were loaded before that and the rest were not.)",
                            refusal = Some((fedTap, action, reason))
                        )
                    }
                    followed = Some(q)
                    logger.info("TapRunner: tap '" + tapConfig.name + "': " + followedLine(original, q))
                } else followed = None
                loadedName = q
                (q, qc)
            }

            // Push to pipeline if requested, records exist, and a target pipeline is configured
            val (processedCount, pipelineTokens) =
                if (
                    (push || scratch) && result.staged != null && !result.staged.isEmpty && result.recordCount > 0 &&
                    tapConfig.targetPipeline != null && tapConfig.targetPipeline.nonEmpty
                ) {
                    val feed = TapFeedInfo(tapConfig.name, now, tapConfig.scriptCommitSha, declaredSource(tapConfig))
                    // The scratch destination holds records, not documents:
                    // a document tap's rehearsal feeds nothing and returns
                    // no tokens (the caller verifies it with the real run).
                    if (scratch && result.dataType == "document") (result.recordCount, new java.util.ArrayList[String]())
                    else
                        try {
                            val (name, targetConfig) = resolveTarget(tapConfig.targetPipeline)
                            fedInto = name
                            // From here on a failure may follow a hand-off, or
                            // fails the same way on a retry (a CSV projection, a
                            // document target that is not compatible), so it
                            // is not retry-safe; only the reads above were.
                            markFed()
                            val fedTap = if (name == tapConfig.targetPipeline) tapConfig else tapConfig.copy(targetPipeline = name)
                            if (scratch) feedScratch(fedTap, result, publisherToken, feed, targetConfig)
                            else feedPipeline(fedTap, result, publisherToken, feed, targetConfig, tapConfig.targetPipeline, resolveTarget)
                        } catch {
                            case u: UnfedFailure => return unfed(u)
                        }
                } else (result.recordCount, new java.util.ArrayList[String]())

            if (push) {
                val successConfig = tapConfig.copy(
                    lastRunStatus = "success",
                    lastRunTime = now,
                    lastRunRecordCount = processedCount,
                    lastRunError = null,
                    lastRunDataType = result.dataType,
                    lastRunColumns = result.columns,
                    lastRunTrigger = trigger,
                    lastRunInstance = null,
                    lastRunRetrySafe = false,
                    lastRunUsedCallback = result.usedCallback,
                    retryCount = 0
                )
                fx.updateRunState(tapConfig, TapConfigIO.runFieldsOf(successConfig))
                // Commit point for incremental state: the feed was accepted. Failure
                // paths never reach here, so a failed run leaves the old cursor and
                // the retry ladder re-fetches the same window (at-least-once; upsert
                // destinations absorb the overlap).
                commitState(fx, tapConfig, stateRow, result, now)
            }

            val tokensOut = if (pipelineTokens.isEmpty) null else pipelineTokens
            val pubOut = if (tokensOut == null) null else publisherToken
            val runLogs = followed match {
                case Some(q) =>
                    val line = "[datris] " + followedLine(tapConfig.targetPipeline, q)
                    Option(result.logs).filter(_.nonEmpty).map(_ + "\n" + line).getOrElse(line)
                case None => result.logs
            }
            writeRunLog(
                tapConfig.name,
                now,
                "success",
                processedCount,
                result.dataType,
                runLogs,
                null,
                mode,
                durationMs,
                pubOut,
                scriptCommitSha = tapConfig.scriptCommitSha,
                queuedMs = result.queuedMs
            )
            // The answer names the pipeline the rows were loaded into: the
            // renamed one when the run followed a rename of its target.
            val loadedInto = if (fedInto == null) null else loadedName
            result.copy(publisherToken = pubOut, pipelineTokens = tokensOut, loadedInto = loadedInto)
        } catch {
            case e: Exception =>
                val durationMs = System.currentTimeMillis() - startMs
                logger.error("TapRunner failed for tap: " + tapConfig.name, e)
                // An exception with no message still names what failed (round 4).
                val failure = Option(e.getMessage).filter(_.nonEmpty).getOrElse(e.getClass.getSimpleName)
                if (push) {
                    // Retry-safe only if the exception fired before the first
                    // pipeline submission; a mid-feed failure (e.g. a document
                    // batch that partially fed) must not be re-run blindly.
                    val failedConfig = tapConfig.copy(
                        lastRunStatus = "failure",
                        lastRunTime = now,
                        lastRunRecordCount = 0,
                        lastRunError = failure,
                        lastRunTrigger = trigger,
                        lastRunInstance = null,
                        lastRunRetrySafe = !feedStarted,
                        lastRunUsedCallback = scriptResult != null && scriptResult.usedCallback
                    )
                    fx.updateRunState(tapConfig, TapConfigIO.runFieldsOf(failedConfig))
                }
                writeRunLog(
                    tapConfig.name,
                    now,
                    "failure",
                    0,
                    null,
                    null,
                    failure,
                    mode,
                    durationMs,
                    scriptCommitSha = tapConfig.scriptCommitSha,
                    queuedMs = Option(scriptResult).map(_.queuedMs).getOrElse(0L)
                )
                TapScriptResult(null, 0, failure)
        } finally {
            // After the last status write, whether it landed or threw.
            if (push) unregisterLiveRun(tapConfig.name)
            // Real and scratch runs: every StreamNotifier hand-off has adopted
            // (moved) what it needs out of the tap's staging directory, so drop
            // the directory now.
            if (push || scratch) TapScriptRunner.release(scriptResult)
        }
    }

    /** This process's runs in progress, a count per tap name (two runs of
      * one tap may overlap). Read by the tick rule of [[TapRunningReset]]. */
    private val liveRuns = new java.util.concurrent.ConcurrentHashMap[String, Integer]()

    private[util] def registerLiveRun(tapName: String): Unit = { liveRuns.merge(tapName, 1, (a: Integer, b: Integer) => a + b); () }

    private[util] def unregisterLiveRun(tapName: String): Unit = {
        liveRuns.computeIfPresent(tapName, (_: String, n: Integer) => if (n <= 1) null else Integer.valueOf(n - 1))
        ()
    }

    private[util] def isLive(tapName: String): Boolean = liveRuns.containsKey(tapName)

    /** True when the run was held by the gone-script-author rule (its token
      * carries [[ai.datris.auth.TapRunTokens.NoReads]]) and the callback
      * refused at least one of its reads by that hold
      * ([[TapScriptResult.goneAuthorRefusedReads]]: a read no identity behind
      * the run lacks the capability for, and not one refused only by the
      * owner's own scope on a capability other than pipeline or tap read).
      * Decided from the run's own held identities and refusals, never from
      * the script's error text. */
    private[util] def readsHeldByGoneAuthor(held: ai.datris.auth.TapRunTokens.HeldTo, result: TapScriptResult): Boolean =
        held != null && result != null && result.goneAuthorRefusedReads &&
            Option(held.limits).getOrElse(Nil).exists(rk => rk != null && rk.label == ai.datris.auth.TapRunTokens.NoReadsLabel)

    /** The run error of a failed run held by the gone-script-author rule whose
      * reads were refused: one sentence saying what holds it and naming the
      * remedy (true whether or not the refused read is why the script
      * failed), then the script's own error. */
    private[util] def goneAuthorError(tap: TapConfig, scriptError: String): String =
        "Tap '" + tap.name + "': its script's reads of pipelines and taps are refused because the user or key that last changed its script " +
            "no longer exists, and a failed run is not retried automatically until a current user or key that holds the reads takes the script " +
            "over (Take over the script in the tap's Change owner dialog, or POST /api/v1/tap/script with takeOverScript: true). Script error: " +
            scriptError

    /** The audit text of such a run: the script's own error first, so the
      * bounded audit row keeps most of it, then a short reason. */
    private[util] def goneAuthorAuditText(scriptError: String): String =
        "Script error: " + scriptError + " (pipeline and tap reads refused: the script's last editor no longer exists; take the script over)"

    /** The script's logs with the callback reads its held token refused
      * appended (lead ruling 5): method, route pattern, status, and which
      * identity kind refused it; no item names. */
    private[util] def withRefusalNote(tap: TapConfig, result: TapScriptResult): TapScriptResult =
        if (result == null || result.callbackRefusals.isEmpty) result
        else {
            val note = "[datris] Platform reads refused for this run (its reads are held to the access of the tap's owner, last editor or caller):\n" +
                result.callbackRefusals.map("  - " + _).mkString("\n")
            result.copy(logs = Option(result.logs).filter(_.nonEmpty).map(_ + "\n" + note).getOrElse(note))
        }

    /** Release the tap run's staging directory (test-mode callers, after the preview). */
    def release(result: TapScriptResult): Unit = TapScriptRunner.release(result)

    /** A preview of a test run's records read off the staged file: the first
      * `limit` records of an NDJSON record list as a JSON array (with a
      * truncated flag when there were more), the single value of a one-object
      * payload, or the verbatim text of an xml / text payload (capped at 1 MB).
      * Returns (null, false) when there is nothing staged. */
    def preview(staged: StagedPayload, limit: Int): (JsonElement, Boolean) = {
        if (staged == null || staged.isEmpty) return (null, false)
        staged.format match {
            case StagedFormat.NdJson =>
                val it = StagedRows.lines(staged.path)
                try {
                    if (!staged.arraySource) {
                        (if (it.hasNext) JsonParser.parseString(it.next()) else null, false)
                    } else {
                        val arr = new JsonArray()
                        var n = 0
                        while (it.hasNext && n < limit) { arr.add(JsonParser.parseString(it.next())); n += 1 }
                        (arr, it.hasNext)
                    }
                } finally it.close()
            case StagedFormat.Xml | StagedFormat.Text =>
                val cap = 1024L * 1024L
                val in = Files.newInputStream(Paths.get(staged.path))
                try {
                    val bytes = in.readNBytes(cap.toInt)
                    (new JsonPrimitive(new String(bytes, StandardCharsets.UTF_8)), staged.bytes > cap)
                } finally in.close()
            case _ => (null, false)
        }
    }

    /** Persist the state blob a run emitted. Only called from the success and
      * no_records paths of real runs (push) — the commit-on-success rule that
      * makes incremental sync hole-free. Committed only when the stored row is
      * still the one the run read at its start (`startRow`) and the tap is
      * still the same tap ([[Effects.commitStateIfUnchanged]]): a manual edit
      * or reset made during the run is kept, and a run ending after its tap
      * was deleted leaves no row. When the start read failed (`startRow`
      * None) the commit is a plain put, as before. Best-effort: the data
      * already fed, so a failed commit must not fail the run; the next run
      * just re-fetches. */
    private def commitState(fx: Effects, tapConfig: TapConfig, startRow: Option[TapState], result: TapScriptResult, runTime: String): Unit = {
        if (result.newState == null) return
        try {
            val next = TapState(tapConfig.name, result.newState, runTime, tapConfig.name + "|" + runTime)
            val committed = startRow match {
                case Some(expected) => fx.commitStateIfUnchanged(expected, next, tapConfig)
                case None => fx.commitState(next); true
            }
            if (committed) logger.info("TapRunner: committed incremental state for tap: " + tapConfig.name)
            else logger.info("TapRunner: incremental state of this run not committed for tap: " + tapConfig.name + " (see the line above)")
        } catch {
            case e: Exception =>
                logger.warn("TapRunner: state commit failed for tap: " + tapConfig.name +
                    " — next run re-fetches the same window: " + e.getMessage)
        }
    }

    private def writeRunLog(
        tapName: String,
        runTime: String,
        status: String,
        recordCount: Int,
        dataType: String,
        logs: String,
        error: String,
        mode: String,
        durationMs: Long,
        publisherToken: String = null,
        scriptCommitSha: String = null,
        queuedMs: Long = 0L
    ): Unit = {
        try {
            val log =
                TapRunLog(
                    tapName,
                    runTime,
                    status,
                    recordCount,
                    dataType,
                    logs,
                    error,
                    mode,
                    durationMs,
                    publisherToken,
                    scriptCommitSha = scriptCommitSha,
                    queuedMs = queuedMs
                )
            effects.writeRunLog(log)
        } catch {
            case e: Exception =>
                logger.warn("Failed to write tap run log: " + e.getMessage)
        }
    }

    /** The tap's source identity for provenance: declared `source`, else the
      * endpoint host (HTTP taps), else the host its script references most,
      * else `tap:<name>`. See [[TapSourceResolver]]. Never credentials. */
    private[util] def declaredSource(tapConfig: TapConfig): String = TapSourceResolver.resolve(tapConfig)

    /** [[feedPipeline]] with the pipeline's destination replaced by `scratch`
      * (every other destination null): the rows go through the real source
      * parsing, DQ and transformation and land only under `_scratch/`. */
    private def feedScratch(
        tapConfig: TapConfig,
        result: TapScriptResult,
        publisherToken: String,
        tapFeed: TapFeedInfo,
        stored: PipelineConfig
    ): (Int, java.util.List[String]) = {
        if (result.dataType == "document")
            throw new DatrisException("Scratch verification is not supported for document taps (the scratch destination holds records, not documents)")
        if (stored == null)
            throw new DatrisException("Pipeline: " + tapConfig.targetPipeline + " is not configured in the NoSQL database")
        // Keep the destination schema (transformations / row functions read
        // it); every destination kind is replaced by scratch.
        val storedSchema = Option(stored.destination).map(_.schemaProperties).orNull
        val scratchConfig = stored.copy(destination = Destination(schemaProperties = storedSchema, scratch = ScratchConfig()))
        // A config override is never read from the store, so it cannot meet a rename.
        feedRecords(
            tapConfig,
            result,
            publisherToken,
            tapFeed,
            scratchConfig,
            scratchConfig,
            tapConfig.targetPipeline,
            _ => throw new UnfedFailure(targetGoneError(tapConfig.targetPipeline), targetGone = true)
        )
    }

    /** Feed the run's output to `tapConfig.targetPipeline`, whose stored
      * config (read by the caller) is `stored`. `refollow(name)` resolves the
      * target again when the hand-off finds `name` not stored (a rename that
      * landed after the run's target read): the target to feed now, or an
      * [[UnfedFailure]]. */
    private def feedPipeline(
        tapConfig: TapConfig,
        result: TapScriptResult,
        publisherToken: String,
        tapFeed: TapFeedInfo,
        stored: PipelineConfig,
        original: String,
        refollow: String => (String, PipelineConfig)
    ): (Int, java.util.List[String]) =
        if (result.dataType == "document") feedDocumentPipeline(tapConfig, result, publisherToken, tapFeed, stored, original, refollow)
        else feedRecords(tapConfig, result, publisherToken, tapFeed, stored, null, original, refollow)

    private def feedRecords(
        tapConfig: TapConfig,
        result: TapScriptResult,
        publisherToken: String,
        tapFeed: TapFeedInfo,
        pipelineConfig: PipelineConfig,
        configOverride: PipelineConfig,
        original: String,
        refollow: String => (String, PipelineConfig)
    ): (Int, java.util.List[String]) = {
        logger.info("TapRunner: feeding " + result.recordCount + " records to pipeline: " + tapConfig.targetPipeline +
            (if (configOverride != null) " (scratch destination)" else ""))

        // CSV pipelines get a streamed projection of the records into a delimited
        // staged file, fed through the InputStream overload so schema evolution
        // and the CSV parser run exactly as for an upload. JSON / XML / text
        // pipelines adopt the staged file as-is — no bytes through the heap.
        def submitTo(name: String, config: PipelineConfig): String = {
            val pipelineExpectsCsv = config != null && config.source != null && config.source.fileAttributes != null &&
                config.source.fileAttributes.csvAttributes != null
            if (pipelineExpectsCsv) {
                val delimiter = CsvAttributes.delimiterOf(config)
                val (feed, filename) = projectForCsv(result, delimiter, "tap-" + tapConfig.name)
                effects.submit(feed, feed.bytes, filename, name, publisherToken, tapFeed, configOverride)
            } else
                effects.submit(result.staged, result.staged.bytes, "tap-" + tapConfig.name + ".json", name, publisherToken, tapFeed, configOverride)
        }

        // A target renamed after the run's target read is refused by the
        // notifier (it reads the config again, after any rename in progress
        // ended) before anything is staged for it: the target is resolved
        // once more and fed, or the run fails with the D3 text, nothing fed.
        val pipelineToken =
            try submitTo(tapConfig.targetPipeline, pipelineConfig)
            catch {
                case _: ai.datris.controller.PipelineNotStoredException =>
                    // Nothing was handed over (the typed answer proves it): a
                    // store failure while resolving again is retry-safe.
                    val (q, qc) =
                        try refollow(tapConfig.targetPipeline)
                        catch {
                            case u: UnfedFailure => throw u
                            case e: Exception => throw refollowStoreFailure(e, retrySafe = true)
                        }
                    try submitTo(q, qc)
                    catch {
                        case _: ai.datris.controller.PipelineNotStoredException =>
                            throw new UnfedFailure(targetGoneError(original), targetGone = true)
                    }
            }
        logger.info("TapRunner: submitted job for pipeline: " + tapConfig.targetPipeline + ", token: " + pipelineToken)
        val tokens = new java.util.ArrayList[String]()
        tokens.add(pipelineToken)
        (result.recordCount, tokens)
    }

    /**
     * Route a document-tap result through the unstructured pipeline path.
     *
     * Each record is a document dict with {uri, filename, content (base64), content_hash?, metadata?}.
     * For each document we:
     *   1. Decode base64 → raw bytes
     *   2. Compute SHA-256 when the script didn't provide a content_hash
     *   3. Skip if the ledger already has this uri at the same hash (already processed)
     *   4. Stage the bytes to MinIO under {env}-config/tap-docs/{tapName}/{uuid}_{filename}
     *   5. Record a "staged" ledger entry
     *   6. Submit bytes to the target pipeline (routes through StreamNotifier's
     *      unstructuredAttributes branch into the vector store loader)
     *   7. Mark the ledger entry "processed" (or "failed" with the error)
     *
     * A submission refused because the target is not stored (renamed after
     * the run's target read) is never recorded as a failed document: the
     * target is resolved again and that document and the rest go to it; when
     * it cannot be followed, the document's "staged" ledger row is removed and
     * the run fails with the D3 text.
     *
     * Every ledger, object-store and pipeline call goes through [[Effects]].
     * Returns the number of documents actually submitted to the pipeline (skipped docs
     * and failed docs are not counted).
     */
    private def feedDocumentPipeline(
        tapConfig: TapConfig,
        result: TapScriptResult,
        publisherToken: String,
        tapFeed: TapFeedInfo,
        initialConfig: PipelineConfig,
        original: String,
        refollow: String => (String, PipelineConfig)
    ): (Int, java.util.List[String]) = {
        import scala.collection.JavaConverters._
        val fx = effects
        logger.info("TapRunner: document tap '" + tapConfig.name + "' returned " + result.recordCount + " documents")
        val tokens = new java.util.ArrayList[String]()

        val env = DatrisEnvironment.current
        var target = tapConfig.targetPipeline

        // Belt-and-suspenders compatibility check: the save-time guard in TapAPIController
        // already rejects incompatible combinations, but the pipeline config could have
        // been reshaped after the tap was saved. Re-check before feeding.
        def checkCompatible(name: String, config: PipelineConfig): Unit =
            DocumentTapValidator.incompatibilityReason(config) match {
                case Some(reason) =>
                    val msg = "Target pipeline '" + name + "' is not compatible with document tap: " + reason
                    logger.error("TapRunner: " + msg)
                    throw new DatrisException(msg)
                case None => // compatible, proceed
            }
        checkCompatible(target, initialConfig)

        val known = fx.knownDocumentHashes(tapConfig.name)

        val sdf = new SimpleDateFormat(env.dateFormat)
        sdf.setTimeZone(TimeZone.getTimeZone(env.dateTimezone))

        var processed = 0
        var skipped = 0
        var failed = 0

        // One document per NDJSON line off the staged file; each document still
        // materializes on its own (base64 decode) — that is per-document, not per-run.
        val it = StagedRows.lines(result.staged.path)
        try while (it.hasNext) {
                val obj = JsonParser.parseString(it.next()).getAsJsonObject
                val uri = Option(obj.get("uri")).filter(!_.isJsonNull).map(_.getAsString).getOrElse("")
                val filename = Option(obj.get("filename")).filter(!_.isJsonNull).map(_.getAsString).getOrElse("document.bin")
                val contentB64 = Option(obj.get("content")).filter(!_.isJsonNull).map(_.getAsString).getOrElse("")

                if (uri.isEmpty || contentB64.isEmpty) {
                    logger.warn("TapRunner: document missing uri or content, skipping")
                    failed += 1
                } else {
                    try {
                        val rawBytes = java.util.Base64.getDecoder.decode(contentB64)
                        val providedHash = Option(obj.get("content_hash")).filter(!_.isJsonNull).map(_.getAsString).orNull
                        val contentHash = if (providedHash != null && providedHash.nonEmpty) providedHash else sha256(rawBytes)

                        val metadata: java.util.Map[String, String] = Option(obj.get("metadata"))
                            .filter(e => !e.isJsonNull && e.isJsonObject)
                            .map { elem =>
                                val m = new java.util.LinkedHashMap[String, String]()
                                elem.getAsJsonObject.entrySet().asScala.foreach { e =>
                                    val v = e.getValue
                                    m.put(e.getKey, if (v.isJsonNull) null else if (v.isJsonPrimitive) v.getAsString else v.toString)
                                }
                                m
                            }.orNull

                        val now = sdf.format(new Date())

                        if (known.get(uri).contains(contentHash)) {
                            skipped += 1
                            // Refresh lastSeenAt so operators can see the tap is still finding the doc
                            val existing = fx.readDocument(tapConfig.name, uri)
                            if (existing != null) {
                                fx.writeDocument(existing.copy(lastSeenAt = now))
                            }
                        } else {
                            val stagedKey = "tap-docs/" + tapConfig.name + "/" +
                                UUID.randomUUID().toString.substring(0, 8) + "_" + filename
                            fx.stageDocument(stagedKey, rawBytes)

                            val firstSeen = fx.readDocument(tapConfig.name, uri) match {
                                case null => now
                                case prev => prev.firstSeenAt
                            }

                            def entry(status: String): TapDocumentLedger =
                                TapDocumentLedger(
                                    uri = uri,
                                    tapName = tapConfig.name,
                                    stagedPath = stagedKey,
                                    filename = filename,
                                    contentHash = contentHash,
                                    firstSeenAt = firstSeen,
                                    lastSeenAt = now,
                                    status = status,
                                    metadata = metadata
                                )

                            fx.writeDocument(entry("staged"))

                            // The target not stored (renamed after the run's
                            // target read): resolve it again once for this
                            // document and the rest; unfollowable -> no
                            // "staged" row is left behind and the run fails D3.
                            def submitDoc(): String =
                                try fx.submitDocument(rawBytes, filename, target, publisherToken, tapFeed)
                                catch {
                                    case _: ai.datris.controller.PipelineNotStoredException =>
                                        // Every way out of here fails the run: the
                                        // staged row is removed (no "failed" row,
                                        // which would hide the document from later
                                        // runs) and the cursor is not committed.
                                        val gone = (u: UnfedFailure) => {
                                            try fx.deleteDocument(tapConfig.name, uri)
                                            catch {
                                                case e: Exception =>
                                                    logger.warn("TapRunner: could not remove staged ledger row for uri=" + uri + ": " + e.getMessage)
                                            }
                                            u.withLoaded(processed)
                                        }
                                        val (q, qc) =
                                            try {
                                                val (q, qc) = refollow(target)
                                                try checkCompatible(q, qc)
                                                catch {
                                                    // Structural: a retry meets the same pipeline.
                                                    case e: Exception => throw new UnfedFailure(e.getMessage, targetGone = false)
                                                }
                                                (q, qc)
                                            } catch {
                                                case u: UnfedFailure => throw gone(u)
                                                case e: Exception => throw gone(refollowStoreFailure(e, retrySafe = processed == 0))
                                            }
                                        target = q
                                        try fx.submitDocument(rawBytes, filename, target, publisherToken, tapFeed)
                                        catch {
                                            case _: ai.datris.controller.PipelineNotStoredException =>
                                                throw gone(
                                                    new UnfedFailure(
                                                        targetGoneError(original),
                                                        targetGone = true,
                                                        afterLoaded = n => targetGonePartialError(original, n)
                                                    )
                                                )
                                        }
                                }

                            try {
                                val token = submitDoc()
                                tokens.add(token)
                                fx.writeDocument(entry("processed"))
                                processed += 1
                            } catch {
                                case u: UnfedFailure => throw u
                                case e: Exception =>
                                    logger.warn("TapRunner: pipeline submission failed for uri=" + uri + ": " + e.getMessage)
                                    fx.writeDocument(entry("failed"))
                                    failed += 1
                            }
                        }
                    } catch {
                        case u: UnfedFailure => throw u
                        case e: Exception =>
                            logger.warn("TapRunner: document handling failed for uri=" + uri + ": " + e.getMessage)
                            failed += 1
                    }
                }
            }
        finally it.close()

        logger.info("TapRunner: document tap '" + tapConfig.name + "' processed=" + processed +
            ", skipped=" + skipped + ", failed=" + failed)
        (processed, tokens)
    }

    private def sha256(bytes: Array[Byte]): String = {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        digest.map("%02x".format(_)).mkString
    }

    /** The CSV projection a CSV pipeline is fed, written INSIDE the tap run's own
      * staging directory (feedPipeline runs after TapScriptRunner.run has left its
      * token scope, so an unbound `newWriter` would land in `_unscoped/` and
      * outlive the run — the InputStream overload copies rather than moves). It
      * is reclaimed with the tap token dir by `release`. Every payload either
      * projects to `<baseName>.csv` or throws a `DatrisException` naming the
      * shape and the reason — the raw NDJSON is never fed to the CSV lane (that
      * is what put garbage columns on a pipeline schema in the field). */
    private[util] def projectForCsv(result: TapScriptResult, delimiter: String, baseName: String): (StagedPayload, String) =
        StagingArea.withToken(TapScriptRunner.stagingTokenOf(result.staged)) {
            try { (jsonToCsv(result.staged, delimiter), baseName + ".csv") }
            catch {
                case e: Exception =>
                    val shape = "a " + String.valueOf(result.dataType) + " payload of " + result.recordCount + " record(s)"
                    val msg = "tap returned " + shape + ", which cannot be projected into CSV pipeline " + baseName + ": " + e.getMessage
                    logger.error("TapRunner: " + msg)
                    throw new DatrisException(msg)
            }
        }

    /** Streaming projection of a staged NDJSON record list into a Delimited
      * staged file. Keyed on the SHAPE of line 1, not the tap's dataType label:
      *  - JSON objects: header = union of keys across ALL records (first-seen
      *    order — variable-shape sources would otherwise lose later-only
      *    columns), then one row per record.
      *  - JSON arrays (a list of lists): line 1 is the header, each cell through
      *    `TapScriptRunner.normalizeColumnName`; the remaining arrays are rows —
      *    short rows pad with empty, a long row is an error. rowCount excludes
      *    the header.
      * Same quoting either way (a value holding the delimiter, a quote or a line
      * break is quoted, quotes doubled); null / absent → empty. Mixed shapes,
      * scalars throw; an empty list yields a 0-byte file. */
    private[util] def jsonToCsv(staged: StagedPayload, delimiter: String = ","): StagedPayload = {
        import scala.collection.JavaConverters._
        val format = StagedFormat.Delimited(delimiter)
        if (staged == null || staged.isEmpty || staged.format != StagedFormat.NdJson)
            throw new DatrisException("the tap payload is not a JSON record list")

        // One CSV cell: wrapped in quotes (inner quotes doubled) when it holds
        // the delimiter, a quote or a line break. Header cells and value cells
        // share it, so a record key is always exactly one header cell.
        def quoted(s: String): String =
            if (s.contains(delimiter) || s.contains("\"") || s.contains("\n") || s.contains("\r"))
                "\"" + s.replace("\"", "\"\"") + "\""
            else s
        def cell(elem: JsonElement): String =
            if (elem == null || elem.isJsonNull) ""
            else quoted(if (elem.isJsonPrimitive) elem.getAsJsonPrimitive.getAsString // raw number string: "1782800", "254.2"
            else elem.toString)
        def kind(e: JsonElement): String =
            if (e.isJsonObject) "a JSON object" else if (e.isJsonArray) "a JSON array" else if (e.isJsonNull) "null" else "a JSON scalar"

        val first = {
            val it = StagedRows.lines(staged.path)
            try if (it.hasNext) JsonParser.parseString(it.next()) else null
            finally it.close()
        }
        val (path, writer) = StagingArea.newWriter("tap-csv", format)
        var rowCount = staged.rowCount
        try {
            if (first == null) {
                // An empty record list projects to an empty file, as before.
            } else if (first.isJsonObject) {
                // Pass 1: the key union.
                val seen = scala.collection.mutable.LinkedHashSet[String]()
                val pass1 = StagedRows.lines(staged.path)
                var n = 0L
                try while (pass1.hasNext) {
                        n += 1
                        val e = JsonParser.parseString(pass1.next())
                        if (!e.isJsonObject) throw new DatrisException("line " + n + " is " + kind(e) + ", not a JSON object like line 1")
                        e.getAsJsonObject.keySet().asScala.foreach(seen.add)
                    }
                finally pass1.close()
                val columns = seen.toList
                if (columns.nonEmpty) {
                    writer.write(columns.map(quoted).mkString(delimiter))
                    val pass2 = StagedRows.lines(staged.path)
                    try while (pass2.hasNext) {
                            val obj = JsonParser.parseString(pass2.next()).getAsJsonObject
                            writer.write("\n")
                            writer.write(columns.map(col => cell(obj.get(col))).mkString(delimiter))
                        }
                    finally pass2.close()
                }
            } else if (first.isJsonArray) {
                val header = first.getAsJsonArray.asScala.map(h => TapScriptRunner.normalizeColumnName(cell(h))).toList
                if (header.isEmpty) throw new DatrisException("line 1 (the header row) is an empty array")
                if (header.distinct.size != header.size)
                    throw new DatrisException(
                        "the header row has duplicate column names after normalization: " +
                            header.groupBy(identity).collect { case (k, v) if v.size > 1 => k }.mkString(", ")
                    )
                writer.write(header.mkString(delimiter))
                val width = header.size
                val it = StagedRows.lines(staged.path)
                var n = 1L
                var dataRows = 0L
                try {
                    it.next() // the header
                    while (it.hasNext) {
                        n += 1
                        val e = JsonParser.parseString(it.next())
                        if (!e.isJsonArray) throw new DatrisException("line " + n + " is " + kind(e) + ", not a JSON array like the header row")
                        val arr = e.getAsJsonArray
                        if (arr.size() > width)
                            throw new DatrisException("row " + n + " has " + arr.size() + " cells but the header row has " + width)
                        val cells = arr.asScala.map(cell).toList ++ List.fill(width - arr.size())("")
                        writer.write("\n")
                        writer.write(cells.mkString(delimiter))
                        dataRows += 1
                    }
                } finally it.close()
                rowCount = dataRows
            } else
                throw new DatrisException("line 1 is " + kind(first) + "; a CSV pipeline needs JSON objects or arrays (rows)")
        } catch {
            case e: Exception =>
                writer.close()
                Files.deleteIfExists(path)
                throw e
        } finally writer.close()
        StagedPayload(path.toString, format, rowCount, Files.size(path))
    }
}
