package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.{CallerVisibility, CapabilityScopes, TapPrincipal, TapRunTokens}
import ai.datris.auth.TapPrincipal.{Resolution, Resolved, Unresolved}
import ai.datris.model.{DatrisEnvironment, PipelineConfig, ResolvedKey, TapConfig, User}

import scala.collection.mutable
import scala.util.{Failure, Success, Try}

/** Which stored taps are held to the access of the people behind them
  * (plans/stories/tap-runs-hold-owner-scope.md, the report;
  * plans/stories/tap-runs-hold-owner-scope-enforced.md, the rules). Backs the
  * `tap.owner_scope` doctor check; the feed rule
  * ([[TapRunner]]), the save-time target rule and the script upload
  * (`TapAPIController.targetPipelineRefusal`) decide on the same predicates
  * ([[feedOutsideOwner]], [[ownerUnresolved]], [[saveTargetMissing]],
  * [[scriptTargetRefused]]), so a refusal and a doctor line cannot disagree.
  *
  * The owner of a tap is its `createdByKeyLabel` ([[TapPrincipal]]); the last
  * editor is the actor of the tap's latest version. "Limited" is
  * [[CallerVisibility.limited]]; a load into a stored pipeline is decided by
  * [[CallerVisibility.loadChecked]] and [[CallerVisibility.loadDenial]], the
  * rule `TapAPIController.targetPipelineRefusal` applies to a caller.
  * An identity "narrows reads" ([[narrowsReads]]) when it is limited or when
  * it lacks some read the run token carries ([[TapRunTokens.Capabilities]]).
  * Some groups are reported one release before they are enforced
  * ([[NextRelease]]). Catalog placeholder taps ([[CatalogOps.Placeholder]])
  * are never reported. */
object TapOwnerScopeScan {

    /** The owner is limited and may not load into the stored target (rule 3). */
    val FeedOutsideOwner = "feedOutsideOwner"

    /** The owner is limited and the target pipeline is not stored (rule 5's case). */
    val TargetMissing = "targetMissing"

    /** The owner no longer resolves: a revoked or unknown key, a deleted user (rule 4). */
    val OwnerUnresolved = "ownerUnresolved"

    /** The owner or the last editor narrows reads and the tap's last run read
      * platform data through the callback (rule 2). */
    val ReadsNarrowed = "readsNarrowed"

    /** Reported one release before it is enforced: the owner is an API key
      * whose loads are checked but which is not limited (it may load only
      * into what it created, with unscoped read), and it may not load into the
      * stored target (E9). Runs still feed in this release. */
    val FeedOutsideLoadChecked = "feedOutsideLoadChecked"

    /** Reported one release before it is enforced: the tap's last run read
      * through the callback and its last editor no longer exists (a deleted
      * user, a revoked or unknown key; E6 d). */
    val EditorUnresolved = "editorUnresolved"

    /** Reported one release before it is enforced: the last editor's bare
      * name is both a user and a non-revoked API key, and the key narrows
      * reads where the user does not (E6 b). */
    val EditorSharedName = "editorSharedName"

    /** Reported one release before it is enforced: with API keys on, the
      * owner `anonymous` or the last editor `system` / `agent` is also the
      * label of a non-revoked API key, which narrows reads or may not load
      * into the target (E7 b, the key-store-first lookup). */
    val ReservedLabelKey = "reservedLabelKey"

    /** Warned only: a tap with no recorded script author (changed before the
      * upgrade that records one, [[TapScriptAuthor]]) whose last author is no
      * longer in its kept history, so its reads are held to nobody but the
      * owner. A tap carrying a recorded author is never listed. */
    val ScriptAuthorUnknown = "scriptAuthorUnknown"

    /** The groups this release reports and does not enforce yet. */
    val NextRelease: Set[String] = Set(FeedOutsideLoadChecked, EditorUnresolved, EditorSharedName, ReservedLabelKey)

    /** `owner` is the tap's `createdByKeyLabel` as stored (may be null);
      * `pipeline` its `targetPipeline` (may be null). `reason` says in plain
      * words why the tap is listed ("its owner cannot query data", "its last
      * editor 'x' is limited to catalog Sales", "is disabled or unscheduled
      * and will not feed when run"); null when the group says it all.
      * `byLimits`, on a [[ReadsNarrowed]] finding: the narrowing comes from
      * catalog or ownership limits (applied in every capability mode), not
      * only from a missing capability. */
    case class Finding(group: String, tap: String, pipeline: String, owner: String, reason: String = null, byLimits: Boolean = false)

    /** `unreadable`: names of taps that could not be checked (an owner,
      * last-editor or pipeline read failed), so "could not check" is never
      * "nothing to report". */
    case class Result(findings: List[Finding], unreadable: List[String])

    object Result {
        val empty: Result = Result(Nil, Nil)
    }

    // ------------------------------------------------------------ what an identity lacks

    /** Per resource of the run token: what an identity that holds none of it
      * cannot do, and what one that holds part of it can do. */
    private val ShortfallWords: Map[String, (String, String)] = Map(
        "query" -> ("cannot query data", "cannot run every kind of query"),
        "search" -> ("cannot run vector search", "can run vector search only on some collections"),
        "metadata" -> ("cannot read metadata", "can read only some metadata"),
        "pipeline" -> ("cannot read pipelines", "can read only some pipelines"),
        "tap" -> ("cannot read taps", "can read only some taps")
    )

    private def actionsOf(resource: String, action: String): Seq[String] =
        if (action == "*") CapabilityScopes.Vocabulary.toMap.getOrElse(resource, Nil) else Seq(action)

    /** Plain-word phrases for each read the run token carries
      * ([[TapRunTokens.Capabilities]]) that `rk` does not hold unscoped, in
      * token order; empty for full access and for an identity holding every
      * one. A partly held query names the kinds it lacks. */
    def tokenShortfall(rk: ResolvedKey): List[String] =
        if (rk == null || rk.isFullAccess) Nil
        else
            TapRunTokens.Capabilities.toList.flatMap { c =>
                val actions = actionsOf(c.resource, c.action)
                val missing = actions.filterNot(a => CallerVisibility.holdsUnscoped(rk, c.resource, a))
                if (missing.isEmpty) None
                else {
                    val (none, some) = ShortfallWords.getOrElse(c.resource, ("cannot " + c.raw, "holds only part of " + c.raw))
                    val heldAny = actions.exists(a => CallerVisibility.holdsAny(rk, c.resource, a))
                    if (!heldAny) Some(none)
                    else if (c.action == "*") Some(some + " (" + missing.mkString(", ") + ")")
                    else Some(some)
                }
            }

    /** How `rk` is limited, in plain words, or None when it is not limited. */
    def limitedWords(rk: ResolvedKey): Option[String] =
        if (rk == null || !CallerVisibility.limited(rk)) None
        else if (rk.restrictedSession) Some("is limited to the catalogs it is granted")
        else {
            val scoped =
                (rk.capabilities ++ rk.inertCapabilities).filter(c => (c.resource == "pipeline" || c.resource == "tap") && !TapRunTokens.isLimitMarker(c))
            val catalogs = scoped.flatMap(_.scope.get("catalog")).distinct.sorted
            val own = scoped.exists(_.scope.get("owner").contains("self"))
            val inCatalogs =
                if (catalogs.isEmpty) None
                else Some((if (catalogs.size == 1) "catalog " else "catalogs ") + catalogs.mkString(", "))
            val parts = inCatalogs.toList ++ (if (own) List("what it created") else Nil)
            Some("is limited to " + (if (parts.isEmpty) "part of the installation" else parts.mkString(" and to ")))
        }

    /** True when a run token held to `rk` would read less than today's
      * token: `rk` is limited, or lacks some read the token carries. */
    def narrowsReads(rk: ResolvedKey): Boolean = rk != null && (CallerVisibility.limited(rk) || tokenShortfall(rk).nonEmpty)

    /** Why `rk` narrows reads, in plain words without the subject ("is
      * limited to catalog Sales", "cannot query data, cannot read
      * metadata"), or None. The limited case wins. */
    def narrowingWords(rk: ResolvedKey): Option[String] =
        limitedWords(rk).orElse {
            val s = tokenShortfall(rk)
            if (s.isEmpty) None else Some(s.mkString(", "))
        }

    // ------------------------------------------------------------ the rules

    private def limited(r: Resolution): Boolean = r match {
        case Resolved(rk) => rk != null && CallerVisibility.limited(rk)
        case _ => false
    }

    private def narrows(r: Resolution): Boolean = r match {
        case Resolved(rk) => narrowsReads(rk)
        case _ => false
    }

    private def loadCheckedOnly(r: Resolution): Boolean = r match {
        case Resolved(rk) => rk != null && !CallerVisibility.limited(rk) && CallerVisibility.loadChecked(rk)
        case _ => false
    }

    /** E10's wording for a tap whose owner no longer exists, by what the tap
      * does: no target, nothing to feed; disabled or unscheduled, it feeds
      * nothing when it is run; otherwise the group says it all (null). */
    private def orphanWords(t: TapConfig): String =
        if (!hasTarget(t)) "has no target; its callback reads stay in its own catalog"
        else if (!t.enabled || t.cronExpression == null || t.cronExpression.trim.isEmpty) "is disabled or unscheduled and will not feed when run"
        else null

    private def hasTarget(t: TapConfig): Boolean = t != null && t.targetPipeline != null && t.targetPipeline.trim.nonEmpty

    private def contextOf(p: PipelineConfig): Map[String, String] = CatalogOps.scopeContext(p.catalog, p.createdByKeyLabel)

    /** True for a GENUINE catalog placeholder tap
      * ([[ai.datris.api.TapReferenceRules.genuinePlaceholder]]: the placeholder
      * name, no script, no repository path, no secret, not HTTP), which is
      * never refused or reported. A tap merely named like one is judged like
      * any tap (review round 1, finding 4). Used by the feed rule, the script
      * upload rule, the scan and the refusal records. */
    def placeholder(t: TapConfig): Boolean = ai.datris.api.TapReferenceRules.genuinePlaceholder(t)

    /** Rule 1 (test and manual run): the caller narrows reads
      * ([[narrowsReads]]) and the script read platform data through the
      * callback. */
    def callerReadsNarrowed(caller: Option[ResolvedKey], usedCallback: Boolean): Boolean =
        usedCallback && caller.exists(narrowsReads)

    /** Rule 2 (unattended run): the owner or the last editor narrows reads
      * and the last run read platform data through the callback. */
    def unattendedReadsNarrowed(owner: Resolution, lastEditor: Resolution, usedCallback: Boolean): Boolean =
        usedCallback && (narrows(owner) || narrows(lastEditor))

    /** Rule 3 (unattended feed): the owner is limited and may not load into
      * the stored target. A target not stored (null) is not this rule. */
    def feedOutsideOwner(owner: Resolution, target: PipelineConfig): Boolean =
        owner match {
            case Resolved(rk) if rk != null && target != null && CallerVisibility.limited(rk) && CallerVisibility.loadChecked(rk) =>
                CallerVisibility.loadDenial(rk, contextOf(target)).isDefined
            case _ => false
        }

    /** E9, reported only in this release: the owner is load-checked but not
      * limited (the shipped "builds what it creates" key shape) and may not
      * load into the stored target. Disjoint from [[feedOutsideOwner]]. */
    def feedOutsideLoadChecked(owner: Resolution, target: PipelineConfig): Boolean =
        owner match {
            case Resolved(rk) if rk != null && target != null && !CallerVisibility.limited(rk) && CallerVisibility.loadChecked(rk) =>
                CallerVisibility.loadDenial(rk, contextOf(target)).isDefined
            case _ => false
        }

    /** Rule 4: the owner no longer resolves. */
    def ownerUnresolved(owner: Resolution): Boolean = owner == Unresolved

    /** Rule 5 (save, refused): an API key whose loads are checked saves a
      * tap whose target is named but not stored (`target` null). A
      * restricted session is refused that save by its own rule, so it is
      * not this rule. */
    def saveTargetMissing(caller: Option[ResolvedKey], tap: TapConfig, target: PipelineConfig): Boolean =
        hasTarget(tap) && target == null && caller.exists(rk => rk != null && !rk.restrictedSession && CallerVisibility.loadChecked(rk))

    /** Rule 6 (script upload, refused): the save-time target rule
      * (`TapAPIController.targetPipelineRefusal`) refuses the stored target
      * for this caller. Pure: no request, no audit note. A restricted
      * session: the target is missing or its grants do not allow pipeline read
      * and run on it. An API key whose loads are checked: the stored target
      * is refused by [[CallerVisibility.loadDenial]]; a target not stored is
      * left to the save (rule 5). */
    def scriptTargetRefused(caller: Option[ResolvedKey], tap: TapConfig, target: PipelineConfig): Boolean =
        hasTarget(tap) && caller.exists { rk =>
            if (rk == null) false
            else if (rk.restrictedSession)
                target == null || !rk.grants("pipeline", "read", contextOf(target)) || !rk.grants("pipeline", "run", contextOf(target))
            else target != null && CallerVisibility.loadChecked(rk) && CallerVisibility.loadDenial(rk, contextOf(target)).isDefined
        }

    // ------------------------------------------------------------ the scan

    /** Authors named in a reads finding before "and N more". */
    val EditorsNamed = 5

    private def notNull[T](what: String, v: T): Try[T] =
        if (v == null) Failure(new IllegalStateException(what + " read answered nothing")) else Success(v)

    private def q(s: String): String = "'" + s + "'"

    /** Pure. `readPipeline`: null = not stored (may throw); `resolveOwner`: an
      * owner or last-editor label to its [[TapPrincipal.Resolution]] (may
      * throw); `lastEditor`: tap name to the label of the tap's last script
      * editor ([[TapLastEditor]]), or null (may throw); `narrowingPossible`:
      * whether any identity of the install narrows reads, asked at most once
      * and only when a last editor would be looked up (a throw counts as
      * true). Each distinct label is resolved and each distinct pipeline read
      * at most once per scan; a pipeline is read only for a tap whose owner is
      * limited or load-checked, and the last script editor only for a tap
      * whose last run used the callback, when its owner narrows reads or
      * `narrowingPossible` is true (otherwise no last editor can narrow
      * anything). A reads finding names the owner, the last script editor or
      * both (each has its own remedy); a last script editor that cannot be
      * read leaves an owner's finding as it is, and otherwise lists the tap
      * as unreadable. An owner that no longer exists carries E10's wording
      * (`reason`) for a tap with no target or one disabled or unscheduled.
      * Catalog placeholder taps are skipped. Findings in tap order; a tap with a failed read is listed under `unreadable` and in no
      * group. */
    def scan(
        taps: List[TapConfig],
        readPipeline: String => PipelineConfig,
        resolveOwner: String => TapPrincipal.Resolution,
        lastEditor: String => String,
        narrowingPossible: () => Boolean = () => true,
        lastEditors: String => List[String] = null
    ): Result = {
        // Several labels: the script's author was not established and the run
        // is held to each ([[TapLastEditor.pick]]).
        val editorsOf: String => List[String] =
            if (lastEditors != null) lastEditors else (n: String) => Option(lastEditor(n)).toList
        val labels = mutable.HashMap[Option[String], Try[Resolution]]()
        val pipelines = mutable.HashMap[String, Try[Option[PipelineConfig]]]()
        lazy val anyNarrowing: Boolean = Try(narrowingPossible()).getOrElse(true)
        def principal(label: String): Try[Resolution] =
            if (label == null || label.trim.isEmpty) Success(TapPrincipal.Full)
            else labels.getOrElseUpdate(Some(label), Try(resolveOwner(label)).flatMap(r => notNull("owner", r)))
        def pipeline(name: String): Try[Option[PipelineConfig]] =
            pipelines.getOrElseUpdate(name, Try(Option(readPipeline(name))))

        val findings = mutable.ListBuffer[Finding]()
        val unreadable = mutable.ListBuffer[String]()
        Option(taps).getOrElse(Nil).filter(t => t != null && !placeholder(t)).foreach { t =>
            def finding(group: String, reason: String = null, byLimits: Boolean = false) =
                Finding(group, t.name, t.targetPipeline, t.createdByKeyLabel, reason, byLimits)
            val checked: Try[List[Finding]] = principal(t.createdByKeyLabel).flatMap {
                case Unresolved => Success(List(finding(OwnerUnresolved, orphanWords(t))))
                case owner =>
                    val feed: Try[List[Finding]] =
                        if (!hasTarget(t) || !(limited(owner) || loadCheckedOnly(owner))) Success(Nil)
                        else
                            pipeline(t.targetPipeline).map {
                                case None => if (limited(owner)) List(finding(TargetMissing)) else Nil
                                case Some(p) =>
                                    if (feedOutsideOwner(owner, p)) List(finding(FeedOutsideOwner))
                                    else if (feedOutsideLoadChecked(owner, p)) List(finding(FeedOutsideLoadChecked))
                                    else Nil
                            }
                    val ownerWords = owner match {
                        case Resolved(rk) => narrowingWords(rk)
                        case _ => None
                    }
                    // Which identity narrows: the owner, the last script editor,
                    // or both; each is named, as each has its own remedy.
                    val ownerPart = ownerWords.map(w => ("its owner " + w, limited(owner)))
                    val editorPart: Try[Option[(String, Boolean)]] =
                        if (!t.lastRunUsedCallback || !(ownerWords.isDefined || anyNarrowing)) Success(None)
                        else
                            Try(Option(editorsOf(t.name)).getOrElse(Nil).filter(_ != null)).flatMap { labels =>
                                val resolved = labels.map(l => principal(l).map(r => (l, r)))
                                resolved.collectFirst { case Failure(e) => e } match {
                                    case Some(e) => Failure(e)
                                    case None =>
                                        val narrowing = resolved.collect { case Success((l, r @ Resolved(rk))) if narrowsReads(rk) => (l, rk, limited(r)) }
                                        if (narrowing.isEmpty) Success(None)
                                        else if (labels.size == 1)
                                            Success(Some((
                                                "its last script editor " + q(narrowing.head._1) + " " + narrowingWords(narrowing.head._2).getOrElse(""),
                                                narrowing.head._3
                                            )))
                                        else {
                                            val named = narrowing.take(EditorsNamed).map { case (l, rk, _) => q(l) + " " + narrowingWords(rk).getOrElse("") }
                                            val more = if (narrowing.size > EditorsNamed) " and " + (narrowing.size - EditorsNamed) + " more" else ""
                                            Success(
                                                Some(
                                                    (
                                                        "who last changed its script could not be established from its last " + TapLastEditor.Window +
                                                            " versions, so its reads are held to each author of them: " + named.mkString("; ") + more,
                                                        narrowing.exists(_._3)
                                                    )
                                                )
                                            )
                                        }
                                }
                            }
                    val reads: Try[List[Finding]] =
                        if (!t.lastRunUsedCallback) Success(Nil)
                        else
                            // An editor that could not be read leaves the owner's finding.
                            editorPart.recover { case _ if ownerPart.isDefined => None }.map { e =>
                                val parts = ownerPart.toList ++ e.toList
                                if (parts.isEmpty) Nil else List(finding(ReadsNarrowed, parts.map(_._1).mkString("; "), parts.exists(_._2)))
                            }
                    for (f <- feed; r <- reads) yield f ++ r
            }
            checked match {
                case Success(fs) => findings ++= fs
                case Failure(_) => unreadable += t.name
            }
        }
        Result(findings.toList, unreadable.toList)
    }

    // ------------------------------------------------------------ live wiring

    /** Version actors that name no identity (VersionActor's fallbacks and the
      * pre-versioning seed). */
    private val NoActor = Set("system", "agent")

    /** The owner-style label of a version actor: `session:<user>` stays; a
      * bare username of a stored user (VersionActor stamps the signed-in
      * username) becomes `session:<user>`; the fallbacks are null; anything
      * else is an API key label. */
    private[util] def editorLabel(actor: String, userExists: String => Boolean): String =
        if (actor == null || actor.trim.isEmpty || NoActor.contains(actor)) null
        else if (actor.startsWith("session:")) actor
        else if (userExists(actor)) "session:" + actor
        else actor

    /** The stores a scan reads, so specs can count the reads. */
    trait Stores {
        def taps(): List[TapConfig]
        def users(): List[User]
        def keys(): APIKeyValidator.KeyDirectory
        def readPipeline(name: String): PipelineConfig

        /** The author (`createdBy`) of the tap's last script change, platform
          * authors skipped ([[TapLastEditor]], the lookup runs use); None: no
          * such version. */
        def latestAuthor(tapName: String): Option[String]

        /** Every author the run is held to ([[TapLastEditor.pick]]); by
          * default the one [[latestAuthor]]. */
        def lastScriptAuthors(tapName: String): List[String] = latestAuthor(tapName).toList

        /** What the last-script-editor lookup found ([[TapLastEditor.Outcome]]). */
        def scriptAuthorOutcome(tapName: String): TapLastEditor.Outcome = {
            val a = lastScriptAuthors(tapName)
            if (a.isEmpty) TapLastEditor.NoEditor(false) else TapLastEditor.Authors(a, a.size == 1)
        }
    }

    object LiveStores extends Stores {
        private def env = DatrisEnvironment.current
        def taps(): List[TapConfig] = TapConfigIO.readAll(env.tapTableName)
        def users(): List[User] = UserStore.list()
        def keys(): APIKeyValidator.KeyDirectory = APIKeyValidator.keyDirectory()
        def readPipeline(name: String): PipelineConfig = PipelineConfigIO.read(env.pipelineTableName, name)
        def latestAuthor(tapName: String): Option[String] = lastScriptAuthors(tapName).headOption
        override def lastScriptAuthors(tapName: String): List[String] = TapLastEditor.live.lastScriptAuthors(tapName)
        override def scriptAuthorOutcome(tapName: String): TapLastEditor.Outcome = TapLastEditor.live.outcome(tapName)
    }

    /** Scan every stored tap. Listing the taps throws (the doctor check turns
      * that into a "could not check" warning). Store reads, each at most once
      * per scan and only when a tap needs it: the tap list; the user list (one
      * read, on the first `session:` label or the first last-editor lookup);
      * the API key store and its metadata (one read each, on the first key
      * label or the first last-editor lookup, [[APIKeyValidator.keyDirectory]]);
      * each distinct target of a tap whose owner is limited or load-checked;
      * and, only while API keys are on, the last script editor
      * ([[TapLastEditor]]: the newest version, one document, plus at most
      * `MaxRead + 1` versions when that newest version changed since it was
      * last asked) of each tap whose last run used the callback. With API
      * keys off no version history is read. The next-release groups
      * ([[NextRelease]]) are added by [[nextReleaseFindings]]. */
    def liveScan(): Result = scanWith(LiveStores)

    private[util] def scanWith(stores: Stores): Result = {
        val taps = stores.taps()
        // One user-list read on first use; a failure is kept (not retried per label).
        lazy val userList: Try[Map[String, User]] =
            Try(stores.users().filter(_ != null).map(u => UserStore.normalize(u.username) -> u).toMap)
        def users: Map[String, User] = userList.get
        val keys = stores.keys()
        val findUser: String => Option[User] = n => users.get(UserStore.normalize(n))
        def narrowingPossible(): Boolean =
            users.values.exists(u => narrowsReads(APIKeyValidator.resolveFromSession(u))) || keys.all().exists(narrowsReads)
        // The newest author of each tap, read at most once per scan (a failure is kept).
        val outcomes = mutable.HashMap[String, Try[TapLastEditor.Outcome]]()
        // With API keys off no run is held to a script editor: no history is read (round 4).
        val keysOn = Option(DatrisEnvironment.values).exists(_.useApiKeys)
        // A tap carrying a recorded script author (TapScriptAuthor) is answered
        // from the tap: none of the Stores' history reads is made for it.
        val recordedTaps: Map[String, TapConfig] =
            Option(taps).getOrElse(Nil).filter(t => t != null && TapScriptAuthor.recorded(t)).map(t => t.name -> t).toMap
        def outcome(name: String): TapLastEditor.Outcome =
            if (!keysOn) TapLastEditor.NoEditor(unrecorded = false)
            else
                recordedTaps.get(name) match {
                    case Some(t) => TapScriptAuthor.recordedOutcome(t)
                    case None => outcomes.getOrElseUpdate(name, Try(stores.scriptAuthorOutcome(name))).get
                }
        def author(name: String): List[String] =
            recordedTaps.get(name) match {
                case Some(t) => if (!keysOn) Nil else TapScriptAuthor.displayName(t).toList
                case None => Option(outcome(name)).map(_.authors).getOrElse(Nil)
            }
        def userExists(n: String): Boolean = users.contains(UserStore.normalize(n))
        def labels(name: String): List[String] =
            recordedTaps.get(name) match {
                case Some(t) => if (!keysOn) Nil else TapScriptAuthor.ownerStyleLabel(t, userExists).toList
                case None => author(name).map(a => editorLabel(a, userExists)).filter(_ != null)
            }
        // How the next-release groups read an author: a recorded user or key
        // is that one identity (never ambiguous); history and unrecorded taps
        // as v1.65.0 reads a version author.
        def editorOf(tapName: String, a: String): List[Resolution] =
            recordedTaps.get(tapName) match {
                case Some(t) if t.scriptAuthorKind == TapScriptAuthor.KindUser || t.scriptAuthorKind == TapScriptAuthor.KindKey =>
                    TapScriptAuthor.identitiesOf(t, findUser, keys.byLabel)
                case _ => TapPrincipal.editorWith(a, findUser, keys.byLabel)
            }
        val enforced = scan(
            taps,
            stores.readPipeline,
            label => TapPrincipal.resolveEnforcedWith(label, findUser, keys.byLabel),
            name => labels(name).headOption.orNull,
            () => narrowingPossible(),
            name => labels(name)
        )
        val later0 = nextReleaseFindings(taps, enforced, stores.readPipeline, findUser, keys.byLabel, author, editorOf)
        // Round 3: a callback tap whose script's last author is no longer in
        // its kept history (warned; narrows nothing this release).
        val skip = (enforced.unreadable ++ later0.unreadable).toSet
        val unknownTry =
            Option(taps).getOrElse(Nil).filter(t => keysOn && t != null && !placeholder(t) && t.lastRunUsedCallback && !skip.contains(t.name)).map { t =>
                t -> Try(outcome(t.name))
            }
        val unknown = unknownTry.collect { case (t, scala.util.Success(TapLastEditor.Unknown)) =>
            Finding(ScriptAuthorUnknown, t.name, t.targetPipeline, t.createdByKeyLabel, "no version naming a person or key is in its kept or read history")
        }
        val later = Result(later0.findings ++ unknown, later0.unreadable ++ unknownTry.collect { case (t, scala.util.Failure(_)) => t.name })
        val order = Option(taps).getOrElse(Nil).filter(_ != null).map(_.name).zipWithIndex.toMap
        Result(
            (enforced.findings ++ later.findings).zipWithIndex.sortBy { case (f, i) => (order.getOrElse(f.tap, Int.MaxValue), i) }.map(_._1),
            (enforced.unreadable ++ later.unreadable).distinct
        )
    }

    /** The groups reported one release before they are enforced
      * ([[NextRelease]]), for the taps `enforced` listed as neither
      * unreadable nor already held (owner no longer exists; reads narrowed):
      *  - E7 (b): with API keys on, an owner `anonymous` that is also the
      *    label of a non-revoked key, which narrows reads (the last run used
      *    the callback) or may not load into the stored target;
      *  - for a tap whose last run used the callback, its last editor
      *    ([[TapPrincipal.editorWith]] over the newest author): E6 (d) no
      *    longer exists; E6 (b) a bare name that is also a key which narrows
      *    reads; E7 (b) `system` / `agent` that is also a key which narrows
      *    reads.
      * A failed read lists the tap as unreadable. Pure over the reads given. */
    private[util] def nextReleaseFindings(
        taps: List[TapConfig],
        enforced: Result,
        readPipeline: String => PipelineConfig,
        findUser: String => Option[User],
        keyByLabel: String => Option[ResolvedKey],
        authors: String => List[String],
        editorOf: (String, String) => List[Resolution] = null
    ): Result = {
        val held = enforced.findings.filter(f => f.group == OwnerUnresolved || f.group == ReadsNarrowed).map(_.tap).toSet
        val skip = enforced.unreadable.toSet ++ held
        val findings = mutable.ListBuffer[Finding]()
        val unreadable = mutable.ListBuffer[String]()
        val keysOn = Option(DatrisEnvironment.values).exists(_.useApiKeys)
        Option(taps).getOrElse(Nil).filter(t => t != null && !placeholder(t) && !skip.contains(t.name)).foreach { t =>
            def finding(group: String, reason: String) = Finding(group, t.name, t.targetPipeline, t.createdByKeyLabel, reason)
            val checked: Try[List[Finding]] = Try {
                val owner: List[Finding] =
                    if (!keysOn || t.createdByKeyLabel != "anonymous") Nil
                    else
                        keyByLabel(t.createdByKeyLabel) match {
                            case Some(rk) if rk != null =>
                                val reads = if (t.lastRunUsedCallback) narrowingWords(rk) else None
                                val feed =
                                    hasTarget(t) && Option(readPipeline(t.targetPipeline)).exists { p =>
                                        CallerVisibility.loadChecked(rk) && CallerVisibility.loadDenial(rk, contextOf(p)).isDefined
                                    }
                                val what = reads.toList ++ (if (feed) List("may not load into the target") else Nil)
                                if (what.isEmpty) Nil
                                else List(finding(ReservedLabelKey, "its owner 'anonymous' is also an API key label; that key " + what.mkString(" and ")))
                            case _ => Nil
                        }
                val editor: List[Finding] =
                    if (!t.lastRunUsedCallback) Nil
                    else {
                        // Each author the run is held to; one finding per group.
                        val per = Option(authors(t.name)).getOrElse(Nil).flatMap { a =>
                            val rs = if (editorOf != null) editorOf(t.name, a) else TapPrincipal.editorWith(a, findUser, keyByLabel)
                            if (rs.contains(Unresolved))
                                List(finding(EditorUnresolved, "its last script editor " + q(a) + " no longer exists"))
                            else if (rs.size > 1)
                                rs.collectFirst { case Resolved(rk) if rk.label == a && narrowsReads(rk) => rk }.toList.map { rk =>
                                    finding(
                                        EditorSharedName,
                                        "its last script editor " + q(a) + " is both a user and an API key, and the key " + narrowingWords(rk).getOrElse("")
                                    )
                                }
                            else if (a != null && TapPrincipal.NoIdentityAuthors.contains(a))
                                rs.collectFirst { case Resolved(rk) if narrowsReads(rk) => rk }.toList.map { rk =>
                                    finding(
                                        ReservedLabelKey,
                                        "its last editor " + q(a) + " is also an API key label; that key " + narrowingWords(rk).getOrElse("")
                                    )
                                }
                            else Nil
                        }
                        per.groupBy(_.group).toList.sortBy { case (g, _) => per.indexWhere(_.group == g) }.map { case (_, fs) =>
                            if (fs.size == 1) fs.head else fs.head.copy(reason = fs.map(_.reason).mkString("; "))
                        }
                    }
                owner ++ editor
            }
            checked match {
                case Success(fs) => findings ++= fs
                case Failure(_) => unreadable += t.name
            }
        }
        Result(findings.toList, unreadable.toList)
    }
}
