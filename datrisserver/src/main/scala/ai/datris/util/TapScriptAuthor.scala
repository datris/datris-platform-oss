package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.TapPrincipal
import ai.datris.model.{DatrisEnvironment, ResolvedKey, TapConfig, User}

/** Who last changed the code a tap runs, recorded on the tap itself
  * (plans/stories/tap-script-author-field.md): `scriptAuthor` and
  * `scriptAuthorKind` ([[TapConfig]]). A tap's callback reads are held to that
  * identity beside its owner for as long as the tap exists, however many
  * later versions are written or pruned.
  *
  *  - Kinds: `user` (`session:<username>`), `key` (an API key label),
  *    `history` (a version author's bare name, recorded by the startup
  *    [[backfill]] or by [[settle]] for a writer that did not stamp it, read
  *    by the one editor rule, [[TapPrincipal.editorWith]]: a bare name that
  *    is both a user and a live key is both),
  *    `none` (no person or key changed the code; the author is null). Null:
  *    not recorded yet; such a tap is derived from its version history as on
  *    v1.65.0 ([[TapLastEditor]], the fallback).
  *  - Set only by [[settle]], which `TapConfigIO.writeVersionedWith` calls on
  *    every versioned write with the tap it re-reads under the tap's lock,
  *    and by [[backfill]]. Nobody sets it by hand: a save body naming either
  *    field is ignored (`TapConfigIO.serverOwnedOf`). */
object TapScriptAuthor {

    private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

    val KindUser = "user"
    val KindKey = "key"
    val KindHistory = "history"
    val KindNone = "none"

    /** The kinds a recorded tap may carry. */
    val Kinds: Set[String] = Set(KindUser, KindKey, KindHistory, KindNone)

    private val SessionPrefix = "session:"

    /** True when `t` carries a recorded author (a known kind). */
    def recorded(t: TapConfig): Boolean = t != null && t.scriptAuthorKind != null && Kinds.contains(t.scriptAuthorKind)

    /** True only when `tap` is recorded, its kind is `user` or `key`, and both
      * its label and its kind equal `author` (the pair
      * `ai.datris.auth.VersionActor.author` names for the request, the one the
      * versioned writer would record). A repeated take-over by that identity
      * writes nothing (plans/stories/tap-small-leftovers-v1-66.md, Part A).
      * Pure. */
    def sameAuthor(tap: TapConfig, author: (String, String)): Boolean =
        recorded(tap) && author != null && author._1 != null && author._2 != null &&
            (tap.scriptAuthorKind == KindUser || tap.scriptAuthorKind == KindKey) &&
            tap.scriptAuthor == author._1 && tap.scriptAuthorKind == author._2

    /** The (label, kind) a request lane names for the versioned writes it
      * makes on this thread (`ai.datris.auth.VersionActor.author`); null when
      * none. Read by [[requestStamped]] inside `TapConfigIO.writeVersionedWith`.
      * On the verified replay of an approved request that runs with (or is
      * held to) the requester's access, that is the REQUESTER, the same
      * identity the version's `createdBy` names
      * (plans/stories/approved-request-version-author.md); the approver is
      * recorded on the version row only (`approvedBy`). */
    private val requestAuthor = new ThreadLocal[(String, String)]()

    /** Run `body` (a lane's versioned write) with `author`, the request's
      * caller, named for [[settle]]: the writer's incoming tap carries it, and
      * settle takes it only when it names the version's actor and the code
      * changed. The tap the lane hands the writer is not changed, so a writer
      * other than `TapConfigIO.writeVersionedWith` stores the stored pair as
      * it is. */
    def by[T](author: (String, String))(body: => T): T = {
        val previous = requestAuthor.get
        requestAuthor.set(author)
        try body
        finally if (previous == null) requestAuthor.remove() else requestAuthor.set(previous)
    }

    /** `incoming` carrying the request author named by [[by]] on this thread,
      * when one with a kind is named; otherwise `incoming` as it is. */
    def requestStamped(incoming: TapConfig): TapConfig =
        Option(requestAuthor.get) match {
            case Some((label, kind)) if incoming != null && label != null && kind != null => incoming.copy(scriptAuthor = label, scriptAuthorKind = kind)
            case _ => incoming
        }

    // ---------------------------------------------------------------- the code

    private def packages(t: TapConfig): List[String] =
        Option(t.packages).map(p => scala.collection.JavaConverters.asScalaBuffer(p).toList).getOrElse(Nil)

    private def storage(t: TapConfig): String = Option(t.scriptStorage).filter(s => s.nonEmpty && s != "minio").getOrElse("minio")

    /** True when `after` runs other code than `before`, written with version
      * note `note`: the script kind, the HTTP endpoint, the storage, the stored
      * object, the repository path, the commit or the package list (null and
      * empty are the same) changed. A create (`before` null) and an explicit
      * take-over ([[TapLastEditor.TakeOverNote]]) count; a storage move of the
      * same bytes (the server's own note [[TapLastEditor.StorageMoveNotePrefix]]
      * on a write whose storage changed) does not. Pure. */
    def codeChanged(before: TapConfig, after: TapConfig, note: String): Boolean =
        if (note == TapLastEditor.TakeOverNote) true
        else if (before == null || after == null) true
        else if (after.isHttp != before.isHttp) true
        else if (after.isHttp) after.endpointUrl != before.endpointUrl
        else if (packages(after) != packages(before)) true
        else {
            val moved = storage(after) != storage(before)
            val refChanged =
                moved || after.scriptPath != before.scriptPath || after.scriptRepoPath != before.scriptRepoPath || after.scriptCommitSha != before.scriptCommitSha
            if (!refChanged) false
            else !(moved && note != null && note.startsWith(TapLastEditor.StorageMoveNotePrefix))
        }

    // ---------------------------------------------------------------- the rule

    private def withPair(t: TapConfig, author: String, kind: String): TapConfig =
        if (t.scriptAuthor == author && t.scriptAuthorKind == kind) t else t.copy(scriptAuthor = author, scriptAuthorKind = kind)

    /** True when `incoming`'s pair names `actor` (the version's `createdBy`,
      * `VersionActor.resolve`): kind `user` with `session:<actor>` (or the
      * actor itself when it is already `session:<user>`), or kind `key` with
      * the actor's label. */
    private def namesActor(incoming: TapConfig, actor: String): Boolean =
        incoming.scriptAuthor != null && (incoming.scriptAuthorKind match {
            case KindUser => incoming.scriptAuthor == SessionPrefix + actor || (actor.startsWith(SessionPrefix) && incoming.scriptAuthor == actor)
            case KindKey => !actor.startsWith(SessionPrefix) && incoming.scriptAuthor == actor
            case _ => false
        })

    /** `incoming` with its settled (`scriptAuthor`, `scriptAuthorKind`)
      * pair; nothing else changes. `stored` is the tap the versioned writer
      * re-read under the tap's lock (null: a create); `note` the version's
      * change note; `actor` its author (`createdBy`).
      *  - A platform actor ([[TapLastEditor.platform]]: the recovery agent, the
      *    platform's own key, `system`, `agent`, `anonymous`): the stored pair,
      *    whatever `incoming` carries (an unrecorded tap stays unrecorded); a
      *    create records `none`.
      *  - The code did not change ([[codeChanged]]: not a create, not a
      *    take-over, or a storage move of the same bytes): the stored pair.
      *  - Otherwise `incoming`'s pair when it names the actor (the request
      *    lanes stamp it from `VersionActor.author`); else the actor itself:
      *    `session:<user>` as kind `user`, a bare name as kind `history` (read
      *    by the one editor rule, TapPrincipal.editorWith). Never the previous author.
      * Pure. */
    def settle(stored: TapConfig, incoming: TapConfig, note: String, actor: String): TapConfig =
        if (incoming == null) incoming
        else {
            val kept: TapConfig =
                if (stored == null) withPair(incoming, null, KindNone) else withPair(incoming, stored.scriptAuthor, stored.scriptAuthorKind)
            if (TapLastEditor.platform(actor)) kept
            else if (stored != null && !codeChanged(stored, incoming, note)) kept
            else if (namesActor(incoming, actor)) incoming
            else if (actor.startsWith(SessionPrefix)) withPair(incoming, actor, KindUser)
            else withPair(incoming, actor, KindHistory)
        }

    // ---------------------------------------------------------------- the lookup

    /** The outcome a recorded tap stands for, with no version read: its one
      * author (established), or, for kind `none`, no editor with no person or
      * key on record (`NoEditor(unrecorded = true)`, as v1.65.0 answered a tap
      * created by the platform, so the owner change still warns that only the
      * owner holds its reads). */
    def recordedOutcome(t: TapConfig): TapLastEditor.Outcome =
        if (t.scriptAuthorKind == KindNone || t.scriptAuthor == null || t.scriptAuthor.trim.isEmpty) TapLastEditor.NoEditor(unrecorded = true)
        else TapLastEditor.Authors(List(t.scriptAuthor), established = true)

    /** The author of a recorded tap in the form version authors take (the
      * value form of `lastScriptEditors` and the doctor's names): a user's bare
      * username, a key's label, the raw history name; None for `none`. */
    def displayName(t: TapConfig): Option[String] =
        if (!recorded(t) || t.scriptAuthorKind == KindNone) scala.None
        else
            Option(t.scriptAuthor).map(_.trim).filter(_.nonEmpty).map { a =>
                if (t.scriptAuthorKind == KindUser && a.startsWith(SessionPrefix)) a.substring(SessionPrefix.length) else a
            }

    /** The owner-style label (`session:<user>` or a key label) of a recorded
      * tap's author, as the doctor scan resolves labels; `history` names are
      * read by v1.65.0's rule (`userExists`); None for `none`. */
    def ownerStyleLabel(t: TapConfig, userExists: String => Boolean): Option[String] =
        if (!recorded(t) || t.scriptAuthorKind == KindNone) scala.None
        else
            Option(t.scriptAuthor).map(_.trim).filter(_.nonEmpty).flatMap { a =>
                t.scriptAuthorKind match {
                    case KindUser => Some(if (a.startsWith(SessionPrefix)) a else SessionPrefix + a)
                    case KindKey => Some(a)
                    case _ => Option(TapOwnerScopeScan.editorLabel(a, userExists))
                }
            }

    /** The identities a recorded tap's author stands for
      * ([[TapPrincipal.authorWith]]); Nil for `none`. No version read. */
    def identitiesOf(t: TapConfig, findUser: String => Option[User], keyByLabel: String => Option[ResolvedKey]): List[TapPrincipal.Resolution] =
        TapPrincipal.authorWith(t.scriptAuthor, t.scriptAuthorKind, findUser, keyByLabel)

    /** Who last changed a tap's code, for every reader (runs, the owner
      * change, the doctor scan): the recorded pair, with zero version reads;
      * an unrecorded tap through the fallbacks (v1.65.0's derivation over the
      * version history), by tap name:
      *  - `fallbackOutcome`: what the derivation found;
      *  - `fallbackAuthors`: the raw version authors the run is held to (by
      *    default the outcome's authors);
      *  - `fallbackIdentities`: when given, the identities those authors stand
      *    for (a run's `Effects.resolveLastEditor`); otherwise each author is
      *    read by the one editor rule ([[TapPrincipal.editorWith]]).
      * A fallback is called only for an unrecorded tap, and may throw. */
    class Lookup(
        fallbackOutcome: String => TapLastEditor.Outcome,
        fallbackAuthors: String => List[String] = null,
        fallbackIdentities: String => List[TapPrincipal.Resolution] = null
    ) {

        /** Over v1.65.0's lookup `fallback`. */
        def this(fallback: TapLastEditor.Lookup) = this(n => fallback.outcome(n), n => fallback.lastScriptAuthors(n))

        private def unrecordedAuthors(name: String): List[String] =
            if (fallbackAuthors != null) Option(fallbackAuthors(name)).getOrElse(Nil)
            else Option(fallbackOutcome(name)).map(_.authors).getOrElse(Nil)

        def outcome(tap: TapConfig): TapLastEditor.Outcome =
            if (recorded(tap)) recordedOutcome(tap) else fallbackOutcome(tap.name)

        /** The raw authors the tap's runs are held to, in the form version
          * authors take ([[displayName]] for a recorded tap). */
        def authors(tap: TapConfig): List[String] =
            if (recorded(tap)) displayName(tap).toList else unrecordedAuthors(tap.name)

        def identitiesWith(
            tap: TapConfig,
            findUser: String => Option[User],
            keyByLabel: String => Option[ResolvedKey]
        ): List[TapPrincipal.Resolution] =
            if (recorded(tap)) identitiesOf(tap, findUser, keyByLabel)
            else if (fallbackIdentities != null) Option(fallbackIdentities(tap.name)).getOrElse(Nil)
            else unrecordedAuthors(tap.name).flatMap(a => TapPrincipal.editorWith(a, findUser, keyByLabel))

        /** Each author ([[authors]]) with the identities it stands for, as the
          * owner change reports them (`lastScriptEditors`). */
        def editorsWith(
            tap: TapConfig,
            findUser: String => Option[User],
            keyByLabel: String => Option[ResolvedKey]
        ): List[(String, List[TapPrincipal.Resolution])] =
            if (recorded(tap)) displayName(tap).toList.map(a => (a, identitiesOf(tap, findUser, keyByLabel)))
            else unrecordedAuthors(tap.name).map(a => (a, TapPrincipal.editorWith(a, findUser, keyByLabel)))

        /** The owner-style labels (`session:<user>` or a key label) of the
          * authors, as the doctor scan resolves labels ([[ownerStyleLabel]];
          * an unrecorded tap's authors through `TapOwnerScopeScan.editorLabel`). */
        def labels(tap: TapConfig, userExists: String => Boolean): List[String] =
            if (recorded(tap)) ownerStyleLabel(tap, userExists).toList
            else unrecordedAuthors(tap.name).map(a => TapOwnerScopeScan.editorLabel(a, userExists)).filter(_ != null)

        /** Live [[identitiesWith]]. */
        def identities(tap: TapConfig): List[TapPrincipal.Resolution] = identitiesWith(tap, UserStore.find, APIKeyValidator.resolveByLabel)
    }

    object Lookup {

        /** A run's lookup: an unrecorded tap's identities come from
          * `lastEditor` (`Effects.resolveLastEditor`); only identities are read. */
        def forRun(lastEditor: String => List[TapPrincipal.Resolution]): Lookup =
            new Lookup(
                n => throw new IllegalStateException("a run reads no last-editor outcome (" + n + ")"),
                n => throw new IllegalStateException("a run reads no raw last-editor authors (" + n + ")"),
                lastEditor
            )
    }

    /** The lookup over the live version store. */
    lazy val live: Lookup = new Lookup(TapLastEditor.live)

    // ---------------------------------------------------------------- the backfill

    /** The pair an unrecorded tap's v1.65.0 outcome records (Decision 3): an
      * established author as `history`, no editor as `none`; None (left
      * unrecorded, still derived) for `Unknown` and not-established authors. */
    private[util] def backfilledPair(o: TapLastEditor.Outcome): Option[(String, String)] =
        o match {
            case TapLastEditor.Authors(List(a), true) if a != null && a.trim.nonEmpty => Some((a, KindHistory))
            case TapLastEditor.NoEditor(_) => Some((null, KindNone))
            case _ => scala.None
        }

    /** One pass over tap names. For each name, under the tap's lock: the
      * tap is read (`update`; a read that fails skips this tap only), and when
      * it is still unrecorded its v1.65.0 outcome is derived (`outcome`,
      * version rows only) and the pair it stands for written; a tap recorded
      * meanwhile, or missing, is left as it is. One tap's failure is logged
      * and skipped (it is retried on the next start). Answers how many taps
      * were recorded. */
    private def pass(
        names: Seq[String],
        outcome: String => TapLastEditor.Outcome,
        update: (String, TapConfig => TapConfig) => Unit
    ): Int = {
        var recordedNow = 0
        Option(names).getOrElse(Nil).filter(_ != null).distinct.foreach { name =>
            try
                update(
                    name,
                    fresh =>
                        if (fresh == null || recorded(fresh)) fresh
                        else
                            backfilledPair(outcome(fresh.name)) match {
                                case Some((author, kind)) =>
                                    recordedNow += 1
                                    fresh.copy(scriptAuthor = author, scriptAuthorKind = kind)
                                case scala.None => fresh
                            }
                )
            catch {
                case scala.util.control.NonFatal(e) =>
                    logger.warn("Tap '" + LogSafe.text(name) + "': its script author was not recorded (retried on the next start): " + e.getMessage)
            }
        }
        recordedNow
    }

    /** [[pass]] over seams, from a listing of taps (`taps`): the unrecorded
      * ones are visited. `read` and `write` are the stored-tap read and blind
      * write the read-modify-write under the tap's lock uses. */
    def backfillWith(
        taps: () => Seq[TapConfig],
        outcome: String => TapLastEditor.Outcome,
        read: String => TapConfig,
        write: TapConfig => Unit
    ): Int =
        pass(
            Option(taps()).getOrElse(Nil).filter(t => t != null && t.name != null && !recorded(t)).map(_.name),
            outcome,
            (n, f) => TapConfigIO.updateStored(n, read, write)(f)
        )

    /** [[pass]] over seams, from tap NAMES (what the live pass lists): each
      * tap is read inside its own try, so one unreadable tap is skipped and
      * the pass goes on. */
    def backfillNamesWith(
        names: () => Seq[String],
        outcome: String => TapLastEditor.Outcome,
        read: String => TapConfig,
        write: TapConfig => Unit
    ): Int = pass(names(), outcome, (n, f) => TapConfigIO.updateStored(n, read, write)(f))

    private lazy val executor = java.util.concurrent.Executors.newSingleThreadExecutor((r: Runnable) => {
        val t = new Thread(r, "tap-script-author-backfill")
        t.setDaemon(true)
        t
    })

    /** The live pass on a background thread (started after
      * `VersionBackfill.run()`): every stored tap, v1.65.0's derivation
      * ([[TapLastEditor.live]]), the stored-tap read-modify-write. Never
      * blocks or fails startup; a failure is logged. */
    def backfill(): Unit =
        try
            executor.submit(new Runnable {
                def run(): Unit =
                    try {
                        val names = NoSQLDbUtil.getItemsKeysByKeyName(DatrisEnvironment.current.tapTableName, "name")
                        val n = pass(names, n => TapLastEditor.live.outcome(n), (name, f) => TapConfigIO.updateStored(name)(f))
                        if (n > 0) logger.info("Recorded the script author of " + n + " tap(s) from their version history")
                    } catch {
                        case scala.util.control.NonFatal(e) =>
                            logger.warn("Tap script author backfill did not run (retried on the next start): " + e.getMessage)
                    }
            })
        catch {
            case scala.util.control.NonFatal(e) => logger.warn("Tap script author backfill not scheduled (continuing): " + e.getMessage)
        }
}
