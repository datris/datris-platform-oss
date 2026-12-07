package ai.datris.auth

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisEnvironment, ResolvedKey, User}
import ai.datris.util.{APIKeyValidator, UserStore}

/** Who stands behind a tap: the identity its owner label (`createdByKeyLabel`)
  * stands for today (plans/stories/tap-runs-hold-owner-scope.md, Design).
  *
  * Label forms: `session:<username>` (a signed-in user) resolves to that
  * user's session identity ([[APIKeyValidator.resolveFromSession]]); any
  * other label is an API key label and resolves to that key's current
  * capabilities ([[APIKeyValidator.resolveByLabel]]). The platform's own key
  * (`ui`), the recovery key, `anonymous` (API keys off), null and blank are
  * [[Full]] with no store read. A revoked or unknown key and a deleted user
  * are [[Unresolved]]. A store failure throws: it is never [[Full]] and never
  * [[Unresolved]].
  *
  * The feed rule of plans/stories/tap-runs-hold-owner-scope-enforced.md
  * decides on [[resolve]] (v1.64.0's rule, [[resolveEnforcedWith]]). The
  * key-store-first lookup of reserved-looking labels (E7) and the last
  * editor's resolution ([[editorWith]], E6) are reported by the
  * `tap.owner_scope` doctor row in this release and decide nothing yet. */
object TapPrincipal {

    sealed trait Resolution

    /** Install-wide: nothing to hold the tap to. */
    case object Full extends Resolution

    /** The identity the label stands for today. */
    final case class Resolved(key: ResolvedKey) extends Resolution

    /** A revoked or unknown key, or a deleted user. */
    case object Unresolved extends Resolution

    /** The platform's own labels: full access, never looked up. */
    val PlatformLabels: Set[String] = Set(ai.datris.audit.AuditActor.UiKeyLabel, ai.datris.incident.RecoveryKey.Label, "anonymous")

    /** Labels that look like the platform's own but may also be the label of
      * an API key issued before such labels were refused (E7): `anonymous`
      * (a tap saved while API keys were off) and the version actors'
      * fallbacks `system` and `agent`. */
    val ReservedLooking: Set[String] = Set("anonymous", "system", "agent")

    /** Version authors that name no identity (VersionActor's fallbacks and
      * the pre-versioning seed), unless E7 finds a key of that name. */
    val NoIdentityAuthors: Set[String] = Set("system", "agent")

    private val SessionPrefix = "session:"

    private def keysOn: Boolean = Option(DatrisEnvironment.values).exists(_.useApiKeys)

    private def blank(s: String): Boolean = s == null || s.trim.isEmpty

    /** v1.64.0's rule, the one a run is decided on in this release. Pure core.
      * `findUser(username)` and `keyByLabel(label)` are the store reads;
      * either may throw, and the throw propagates. */
    def resolveEnforcedWith(label: String, findUser: String => Option[User], keyByLabel: String => Option[ResolvedKey]): Resolution =
        if (blank(label) || PlatformLabels.contains(label)) Full
        else if (label.startsWith(SessionPrefix)) {
            val username = label.substring(SessionPrefix.length)
            if (username.trim.isEmpty) Unresolved
            else findUser(username).map(u => Resolved(APIKeyValidator.resolveFromSession(u))).getOrElse(Unresolved)
        } else keyByLabel(label).map(Resolved(_)).getOrElse(Unresolved)

    /** The owner rule with E7 (b)'s lookup: with API keys on, a reserved-looking
      * label ([[ReservedLooking]]) resolves to the non-revoked key of that name
      * when one exists, falling back to [[resolveEnforcedWith]]. With API keys
      * off nothing more is looked up. Reported only in this release (the
      * doctor row lists the taps it would change). */
    def resolveWith(label: String, findUser: String => Option[User], keyByLabel: String => Option[ResolvedKey]): Resolution =
        if (label != null && ReservedLooking.contains(label) && keysOn)
            keyByLabel(label).map(Resolved(_)).getOrElse(resolveEnforcedWith(label, findUser, keyByLabel))
        else resolveEnforcedWith(label, findUser, keyByLabel)

    /** The identities a version author (the last editor of a tap) stands for
      * today, with E6 (b) and (d) and E7 (b). Pure; either read may throw, and
      * the throw propagates (never "no identity", never unresolved).
      *  - null, blank: Nil (no identity), no read.
      *  - `system`, `agent`: with API keys on, the non-revoked key of that name
      *    when one exists; otherwise Nil. With API keys off, no read.
      *  - the platform's own labels: [[Full]] (`anonymous` with E7 as in
      *    [[resolveWith]]).
      *  - `session:<user>`: that user, or [[Unresolved]] for a deleted user.
      *  - a bare name: the user of that name and the non-revoked key of that
      *    label, both when both exist (E6 b); [[Unresolved]] when neither
      *    does (E6 d). */
    def editorWith(author: String, findUser: String => Option[User], keyByLabel: String => Option[ResolvedKey]): List[Resolution] =
        if (blank(author)) Nil
        else if (NoIdentityAuthors.contains(author)) {
            if (keysOn) keyByLabel(author).map(k => Resolved(k): Resolution).toList else Nil
        } else if (PlatformLabels.contains(author)) List(resolveWith(author, findUser, keyByLabel))
        else if (author.startsWith(SessionPrefix)) List(resolveEnforcedWith(author, findUser, keyByLabel))
        else {
            val user = findUser(author).map(u => Resolved(APIKeyValidator.resolveFromSession(u)): Resolution).toList
            val key = keyByLabel(author).map(k => Resolved(k): Resolution).toList
            if (user.isEmpty && key.isEmpty) List(Unresolved) else user ++ key
        }

    /** The last editor as the run is held to it in this release (lead
      * rulings 1 and 2 on E6 b / d and E7): v1.64.0's reading of a version
      * author. Null, blank, `system`, `agent`: Nil (no identity, no read). A
      * `session:<user>` label, or a bare name of a stored user (VersionActor
      * stamps the signed-in username), is that user; any other bare name is a
      * key label ([[resolveEnforcedWith]]; a revoked or unknown key is
      * [[Unresolved]], which the run does not narrow by in this release). A
      * read that fails throws. */
    def editorEnforcedWith(author: String, findUser: String => Option[User], keyByLabel: String => Option[ResolvedKey]): List[Resolution] =
        if (blank(author) || NoIdentityAuthors.contains(author)) Nil
        else if (author.startsWith(SessionPrefix) || PlatformLabels.contains(author)) List(resolveEnforcedWith(author, findUser, keyByLabel))
        else
            findUser(author) match {
                case Some(u) => List(Resolved(APIKeyValidator.resolveFromSession(u)))
                case None => List(resolveEnforcedWith(author, findUser, keyByLabel))
            }

    /** The identities a tap's RECORDED script author stands for
      * (plans/stories/tap-script-author-field.md): `user` is that one user
      * (`session:<username>`; a deleted user is [[Unresolved]]), `key` is that
      * one key and never a user of the same name (a revoked or unknown key is
      * [[Unresolved]]), `history` (a version author the backfill copied) is
      * read as v1.65.0 reads it ([[editorEnforcedWith]]), `none` and a blank
      * author are nobody (Nil, no read). Any other kind is read as `history`.
      * A read that fails throws. */
    def authorWith(label: String, kind: String, findUser: String => Option[User], keyByLabel: String => Option[ResolvedKey]): List[Resolution] =
        kind match {
            case "none" => Nil
            case _ if blank(label) => Nil
            case "user" =>
                val username = if (label.startsWith(SessionPrefix)) label.substring(SessionPrefix.length) else label
                if (username.trim.isEmpty) List(Unresolved)
                else List(findUser(username).map(u => Resolved(APIKeyValidator.resolveFromSession(u)): Resolution).getOrElse(Unresolved))
            case "key" => List(keyByLabel(label).map(k => Resolved(k): Resolution).getOrElse(Unresolved))
            case _ => editorEnforcedWith(label, findUser, keyByLabel)
        }

    /** Live [[authorWith]]. */
    def author(label: String, kind: String): List[Resolution] = authorWith(label, kind, UserStore.find, APIKeyValidator.resolveByLabel)

    /** Live [[editorEnforcedWith]]. */
    def editorEnforced(author: String): List[Resolution] = editorEnforcedWith(author, UserStore.find, APIKeyValidator.resolveByLabel)

    /** Live: users through [[UserStore.find]], keys through
      * [[APIKeyValidator.resolveByLabel]]; v1.64.0's rule
      * ([[resolveEnforcedWith]]), which the feed rule decides on. */
    def resolve(label: String): Resolution = resolveEnforcedWith(label, UserStore.find, APIKeyValidator.resolveByLabel)

    /** Live [[editorWith]]. */
    def editor(author: String): List[Resolution] = editorWith(author, UserStore.find, APIKeyValidator.resolveByLabel)
}
