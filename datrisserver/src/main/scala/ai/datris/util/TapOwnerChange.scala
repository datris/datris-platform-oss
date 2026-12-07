package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.TapAPIController
import ai.datris.auth.{CallerVisibility, TapPrincipal}
import ai.datris.auth.TapPrincipal.{Full, Resolved, Unresolved}
import ai.datris.model.{PipelineConfig, ResolvedKey, TapConfig, User}
import ai.datris.util.DoctorService.{TapOwnerScopeCheck, TapReferencesCheck}

/** The rules behind `POST /api/v1/tap/owner`: an administrator hands an
  * existing tap to another user or API key (plans/stories/tap-change-owner.md).
  * Pure: every store read is passed in, and a read that throws propagates.
  *
  * Who may become the owner: a stored user (label `session:<stored
  * username>`) or an API key that resolves today. The platform's own labels
  * other than `ui` may not be named, and `ui` only when it is a stored key.
  *
  * Whether a tap may be handed to that owner: an administrator or full-access
  * key always may. Any other owner is refused when it could not write the
  * tap where it is stored, or may not load into the stored target pipeline.
  * What the `datris doctor` tap rows cannot be exact about (a missing target,
  * narrowed callback reads, a secret outside the owner's tap access) is
  * allowed and returned as warnings in those rows' words. */
object TapOwnerChange {

    sealed trait Decision

    /** The tap may be handed to the new owner; `warnings` in the doctor rows' words. */
    final case class Accepted(warnings: List[String]) extends Decision

    /** The tap may not be handed to the new owner; nothing is written. */
    final case class Refused(reason: String) extends Decision

    private val SessionPrefix = "session:"

    /** Key labels that name no API key a tap may be handed to: the platform's
      * own identities and the version actors' fallbacks. */
    val ReservedLabels: Set[String] = Set("anonymous", ai.datris.incident.RecoveryKey.Label, "system", "agent")

    /** Label prefixes that are not API key labels. */
    val ReservedPrefixes: Seq[String] = Seq(SessionPrefix, "tap:")

    private def given(v: String): Option[String] = Option(v).filter(_.trim.nonEmpty)

    /** The new owner a body names: exactly one of `user`, `key` (null or blank
      * when absent). Left(reason) is a 400. Right((owner label, its
      * resolution)). `findUser` and `keyByLabel` are the store reads; a throw
      * propagates (never an owner). */
    def newOwner(
        user: String,
        key: String,
        findUser: String => Option[User],
        keyByLabel: String => Option[ResolvedKey]
    ): Either[String, (String, TapPrincipal.Resolution)] =
        (given(user), given(key)) match {
            case (Some(_), Some(_)) => Left("Name the new owner with exactly one of 'user' or 'key', not both.")
            case (None, None) => Left("Name the new owner with 'user' (a username) or 'key' (an API key label).")
            case (Some(u), None) =>
                findUser(u.trim) match {
                    case Some(found) if found != null && found.username != null =>
                        Right((SessionPrefix + found.username, Resolved(APIKeyValidator.resolveFromSession(found))))
                    case _ => Left("No user named '" + u.trim + "'.")
                }
            case (None, Some(raw)) =>
                val k = raw.trim
                if (ReservedLabels.contains(k) || ReservedPrefixes.exists(k.startsWith))
                    Left("'" + k + "' is not an API key a tap can be handed to; name a user with 'user', or an issued API key with 'key'.")
                else
                    keyByLabel(k) match {
                        case Some(rk) if rk != null =>
                            // The platform's own key stands for the whole installation, as
                            // TapPrincipal resolves the stored label.
                            if (TapPrincipal.PlatformLabels.contains(k)) Right((k, Full)) else Right((k, Resolved(rk)))
                        case _ => Left("No API key labelled '" + k + "' (unknown or revoked).")
                    }
        }

    private def hasTarget(t: TapConfig): Boolean = t.targetPipeline != null && t.targetPipeline.trim.nonEmpty

    /** Whether `tap` may be handed to `newLabel` (resolved as `resolution`).
      * `storedTarget`: the tap's stored target pipeline (null: none or not
      * stored). `secretOwner`: a secret's owner as the `tap.references` scan
      * reads it (outer None: no such secret); may throw, and the throw
      * propagates. */
    def decide(
        tap: TapConfig,
        newLabel: String,
        resolution: TapPrincipal.Resolution,
        storedTarget: PipelineConfig,
        secretOwner: String => Option[Option[String]],
        lastEditor: () => List[(String, List[TapPrincipal.Resolution])] = () => Nil,
        authorOutcome: () => TapLastEditor.Outcome = () => null
    ): Decision =
        resolution match {
            case Full => Accepted(editorWarnings(tap, newLabel, lastEditor) ++ authorWarnings(tap, authorOutcome))
            case Resolved(rk) if rk == null || rk.isFullAccess => Accepted(editorWarnings(tap, newLabel, lastEditor) ++ authorWarnings(tap, authorOutcome))
            case Unresolved => Refused("The new owner does not exist (an unknown or revoked key, or a deleted user); pick another owner.")
            case Resolved(rk) =>
                val asOwned = tap.copy(createdByKeyLabel = newLabel)
                if (!TapAPIController.identityMayWriteStoredTap(rk, asOwned))
                    Refused(
                        "The new owner could not edit this tap where it is (catalog '" + String.valueOf(tap.catalog) + "'): it cannot see that " +
                            "catalog's taps or may not change taps. Grant it edit on the catalog, or pick another owner; an administrator " +
                            "or a full-access key can always own a tap."
                    )
                // A run of the tap would be refused (the feed rule: a limited owner, or
                // one whose loads are checked, E9), so the tap is not handed to it.
                else if (TapOwnerScopeScan.feedOutsideOwner(resolution, storedTarget) || TapOwnerScopeScan.feedOutsideLoadChecked(resolution, storedTarget))
                    Refused(
                        "The new owner may not load into the tap's target pipeline '" + String.valueOf(tap.targetPipeline) + "'. Grant it " +
                            "edit on that pipeline's catalog, point the tap at a pipeline it may load into, or pick another owner; an " +
                            "administrator or a full-access key can always own a tap."
                    )
                else
                    Accepted(scopeWarnings(asOwned, resolution, storedTarget) ++ editorWarnings(tap, newLabel, lastEditor) ++ authorWarnings(
                        tap,
                        authorOutcome
                    ) ++ secretWarnings(
                        asOwned,
                        rk,
                        secretOwner
                    ))
        }

    /** The last script editors that narrow the tap's callback reads whoever
      * owns it (lead ruling 2 on the whole-branch review, finding A1; one,
      * or every examined author when the script's author is not established,
      * finding 2): (author, the identity that narrows, or None for an author
      * that no longer exists, which leaves the script no pipeline or tap read),
      * in the lookup's order. Only while API keys are on, for a tap whose last
      * run read through the callback (as the doctor row), and not the new
      * owner. `lastEditor` is read only then; a throw propagates. */
    def heldBy(
        tap: TapConfig,
        newLabel: String,
        lastEditor: () => List[(String, List[TapPrincipal.Resolution])]
    ): List[(String, Option[ResolvedKey])] = {
        val keysOn = Option(ai.datris.model.DatrisEnvironment.values).exists(_.useApiKeys)
        if (!keysOn || tap == null || !tap.lastRunUsedCallback) Nil
        else
            Option(lastEditor()).getOrElse(Nil).flatMap { case (author, identities) =>
                if (identities.contains(Unresolved)) List((author, None))
                else
                    identities.collectFirst {
                        case Resolved(rk) if rk != null && rk.label != newLabel && TapOwnerScopeScan.narrowsReads(rk) => (author, Some(rk))
                    }
            }
    }

    /** The warnings a change to `newLabel` gives whatever the owner may do:
      * last script editors that still hold the tap's reads (or no longer
      * exist), and a script author not recorded or no longer in history.
      * Also given when `newLabel` is the owner the tap already has, so the
      * answer still names who holds the reads. A throw propagates. */
    def heldWarnings(
        tap: TapConfig,
        newLabel: String,
        lastEditor: () => List[(String, List[TapPrincipal.Resolution])],
        authorOutcome: () => TapLastEditor.Outcome
    ): List[String] = editorWarnings(tap, newLabel, lastEditor) ++ authorWarnings(tap, authorOutcome)

    /** Authors named in the warning before "and N more". */
    private val Named = TapOwnerScopeScan.EditorsNamed

    private def editorWarnings(
        tap: TapConfig,
        newLabel: String,
        lastEditor: () => List[(String, List[TapPrincipal.Resolution])]
    ): List[String] = {
        val all = heldBy(tap, newLabel, lastEditor)
        val gone = all.collect { case (a, None) => a }
        val held = all.collect { case (a, Some(rk)) => (a, rk) }
        val goneWarning =
            if (gone.isEmpty) Nil
            else {
                val names = gone.take(Named).map("'" + _ + "'").mkString(", ") + (if (gone.size > Named) " and " + (gone.size - Named) + " more" else "")
                List(
                    "The tap's last script editor " + names + " no longer exists (a deleted user or a revoked key), so its script reads no pipelines or taps " +
                        "through the platform whoever owns the tap: changing the owner does not change that. " + Remedy
                )
            }
        goneWarning ++ {
            if (held.isEmpty) Nil
            else {
                // Under CAPABILITY_ENFORCEMENT=log-only a missing capability is
                // logged, not applied; only catalog and ownership limits apply (E2).
                val logOnly = !ai.datris.config.CapabilityInterceptor.enforcing
                val (applied, logged) = held.partition { case (_, rk) => !logOnly || CallerVisibility.limited(rk) }
                def names(xs: List[(String, ResolvedKey)]): String =
                    xs.take(Named).map { case (a, rk) => "'" + a + "' (it " + TapOwnerScopeScan.narrowingWords(rk).getOrElse("") + ")" }.mkString(", ") +
                        (if (xs.size > Named) " and " + (xs.size - Named) + " more" else "")
                val who = if (held.size == 1) "the tap's last script editor " else "each possible last script editor of the tap "
                (if (applied.isEmpty) Nil else List(TapOwnerChange.heldToLastEditor(who + names(applied)))) ++
                    (if (logged.isEmpty) Nil
                     else
                         List(
                             "Callback reads would be held to " + who + names(logged) + ", but CAPABILITY_ENFORCEMENT=log-only logs a missing " +
                                 "capability rather than applying it; once it is enforced, changing the owner does not change that. " + Remedy
                         ))
            }
        }
    }

    /** Who may take a script over, and what it means. */
    val TakeOverNote: String =
        "Any user or key that may update the tap can take its script over; doing so replaces the previous last script editor's " +
            "limits with yours, so read the script first."

    private val TakeOverHow: String =
        "Take the script over to record who vouches for it: Take over the script in the Change owner dialog with user sign-in on, " +
            "or POST /api/v1/tap/script with the tap's name and takeOverScript: true. " + TakeOverNote

    /** Warnings for a tap with no last script editor to hold its reads (round
      * 3): its last author is no longer in its history, or it was never
      * recorded (a seed or platform creation). A tap carrying a recorded
      * script author (TapScriptAuthor) is never "no longer in its history". Only while API keys are on, for
      * a tap whose last run read through the callback. A throw propagates. */
    private def authorWarnings(tap: TapConfig, authorOutcome: () => TapLastEditor.Outcome): List[String] = {
        val keysOn = Option(ai.datris.model.DatrisEnvironment.values).exists(_.useApiKeys)
        if (!keysOn || tap == null || !tap.lastRunUsedCallback) Nil
        else
            Option(authorOutcome()) match {
                case Some(TapLastEditor.Unknown) =>
                    List(
                        "The script was last changed before the upgrade that records a tap's script author, and its last author is no longer in the " +
                            "tap's history as kept or read (no version naming a person or key is in it: older versions were removed or not read, or " +
                            "every change was made as the platform's own identity, such as the UI with user sign-in off), so its " +
                            "callback reads are held to its owner only. " + TakeOverHow
                    )
                case Some(TapLastEditor.NoEditor(true)) =>
                    List(
                        "The script's author is not recorded (the tap predates version history, or was created by the platform), so its " +
                            "callback reads are held to its owner only. " + TakeOverHow
                    )
                case _ => Nil
            }
    }

    /** What lifts a last script editor's hold. */
    val Remedy: String =
        "To lift it, a user or key that holds those reads takes the script over: as a signed-in administrator, Take over the script " +
            "in the Change owner dialog; otherwise POST /api/v1/tap/script with the tap's name and takeOverScript: true, with an API key " +
            "that holds the reads (a take-over writes one version of the unchanged tap; nothing is stored). A real change of the script or its packages by such a user or key also lifts it. Saving the tap unchanged does not. " + TakeOverNote

    /** The owner-change warning for last script editors that narrow reads
      * (`who`: the subject with the authors and why). */
    def heldToLastEditor(who: String): String =
        "Callback reads are still held to " + who + ": changing the owner does not change that. " + Remedy

    /** The `tap.owner_scope` findings the doctor would list for `asOwned`
      * (the tap with its new owner) other than a refusal: a missing target
      * and narrowed callback reads, judged on the new owner alone. */
    private def scopeWarnings(asOwned: TapConfig, resolution: TapPrincipal.Resolution, storedTarget: PipelineConfig): List[String] = {
        val words = TapOwnerScopeCheck.Groups.toMap
        val result = TapOwnerScopeScan.scan(
            List(asOwned),
            n => if (hasTarget(asOwned) && n == asOwned.targetPipeline) storedTarget else null,
            _ => resolution,
            _ => null,
            () => false
        )
        result.findings.collect {
            case f if f.group == TapOwnerScopeScan.TargetMissing => words(TapOwnerScopeScan.TargetMissing)
            case f if f.group == TapOwnerScopeScan.ReadsNarrowed =>
                words(TapOwnerScopeScan.ReadsNarrowed) + Option(f.reason).filter(_.nonEmpty).map(" (" + _ + ")").getOrElse("")
        }
    }

    /** The `tap.references` secret finding for `asOwned`: the new owner's
      * tap read is scoped and does not cover the tap's secret. */
    private def secretWarnings(asOwned: TapConfig, rk: ResolvedKey, secretOwner: String => Option[Option[String]]): List[String] =
        Option(asOwned.secretName).map(_.trim).filter(_.nonEmpty) match {
            case Some(secret) if TapReferenceScan.secretOutsideOwner(rk, asOwned.catalog, () => secretOwner(secret)) =>
                List(TapReferencesCheck.Groups.toMap.apply(TapReferenceScan.SecretOutsideOwner))
            case _ => Nil
        }
}
