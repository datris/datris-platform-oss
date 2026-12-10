package ai.datris.auth

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{Capability, ResolvedKey}

import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import scala.collection.JavaConverters._

/** Short-lived, per-run credentials for the tap → platform callback.
  *
  * Python taps read platform data through `DATRIS_PLATFORM_HOST` with no
  * credential of their own — the isolation model exists so untrusted tap code
  * never holds a platform secret. When API keys are required, that callback
  * still has to authenticate, so `TapScriptRunner` mints one of these per run,
  * hands it to the script as `DATRIS_PLATFORM_TOKEN`, and revokes it when the
  * run ends. `APIKeyValidator` accepts a live token wherever it accepts a key,
  * resolving it to a read-only identity labeled `tap:<name>` — which is how
  * the audit log knows the caller was the tap itself. */
object TapRunTokens {

    /** Label prefix that marks a tap-run identity, parallel to `session:`. */
    val LabelPrefix = "tap:"

    /** What a tap may do on the callback: read. Taps return records; the
      * platform writes them. Query on every store, vector search, metadata,
      * and reading its own / other definitions. No writes, ever. */
    val Capabilities: Seq[Capability] = Seq(
        "query:*",
        "search:vector",
        "metadata:read",
        "pipeline:read",
        "tap:read"
    ).map(Capability.parse)

    /** Who a run's callback reads are held to
      * (plans/stories/tap-runs-hold-owner-scope-enforced.md, Part A; set by
      * `TapRunner.heldTo`).
      *  - `reads`: identities each read must be allowed by, by capability and
      *    by catalog / ownership limits (the owner and last editor of a stored
      *    tap; the caller of a test).
      *  - `limits`: identities whose catalog and ownership limits apply but
      *    not their missing capabilities (the caller of a manual run; the
      *    tap's own catalog when its owner no longer exists; [[NoReads]] when
      *    its script author no longer exists).
      *  - `kinds`: label -> the plain word the run log uses for that identity
      *    ("owner", "last editor", "caller", ...); never shown to anyone as a
      *    name.
      * An identity that does not narrow (an administrator, an unrestricted
      * editor or viewer, a full-access key: [[ai.datris.util.TapOwnerScopeScan.narrowsReads]]
      * false; for `limits`, one that is not limited) contributes nothing, so
      * with none left the token is today's bundle exactly (E4). */
    final case class HeldTo(reads: Seq[ResolvedKey] = Nil, limits: Seq[ResolvedKey] = Nil, kinds: Map[String, String] = Map.empty) {

        /** The identities that narrow, with their kind. */
        private[auth] def narrowingReads: Seq[ResolvedKey] =
            Option(reads).getOrElse(Nil).filter(rk => rk != null && ai.datris.util.TapOwnerScopeScan.narrowsReads(rk))

        private[auth] def narrowingLimits: Seq[ResolvedKey] =
            Option(limits).getOrElse(Nil).filter(rk => rk != null && CallerVisibility.limited(rk))

        /** True when the token is narrower than today's bundle. */
        def narrows: Boolean = narrowingReads.nonEmpty || narrowingLimits.nonEmpty

        def kindOf(rk: ResolvedKey): String = Option(kinds).flatMap(_.get(rk.label)).getOrElse("identity behind the run")
    }

    /** An identity that stands for a tap's own catalog: pipeline and tap read
      * there only (E10, an owner that no longer exists). Used as a `limits`
      * identity. A tap with no catalog reads no pipeline or tap: it holds only
      * the [[LimitMarker]], which grants nothing and keeps it limited. */
    def ownCatalog(catalog: String): ResolvedKey = {
        val c = Option(catalog).map(_.trim).filter(_.nonEmpty)
        val caps = c match {
            case Some(cat) => Seq("pipeline:read:catalog=" + cat, "tap:read:catalog=" + cat).map(Capability.parse)
            case None => Seq(LimitMarker)
        }
        ResolvedKey(None, OwnCatalogLabelPrefix + c.getOrElse(""), caps, isLegacyFullAccess = false)
    }

    /** Label prefix of [[ownCatalog]] identities. */
    val OwnCatalogLabelPrefix = "own-catalog:"

    /** An identity that reads no pipeline and no tap, whatever the tap's
      * catalog: it holds only the [[LimitMarker]] (grants nothing, keeps the
      * token limited), the same mechanism as [[ownCatalog]] of a tap with no
      * catalog. Used as a `limits` identity for a script author that no longer
      * exists (owner ruling 2026-12-07): its script reads no pipeline or tap
      * through the platform until someone takes the script over. Intersected
      * with anything, pipeline and tap read are empty. */
    lazy val NoReads: ResolvedKey = ResolvedKey(None, NoReadsLabel, Seq(LimitMarker), isLegacyFullAccess = false)

    /** Label of [[NoReads]]; distinct from every [[ownCatalog]] label. */
    val NoReadsLabel = "no-reads:script-author"

    /** The action of the [[LimitMarker]]: no route requires it, the capability
      * vocabulary has no such action, and it is not `*`, so the marker never
      * matches a required (resource, action) and never grants. */
    val LimitMarkerAction = "held-run-limit"

    /** Marks a run token (or an [[ownCatalog]] or [[NoReads]] identity) as limited for
      * pipelines and taps without granting anything (review round 2,
      * finding 1). `CallerVisibility.limitedFor` reads only a capability's
      * resource and scope KEY (`catalog=` / `owner=` on `pipeline` or `tap`)
      * to tell a limited identity, then whether it holds an unscoped read; so
      * with the marker, the token is limited for a resource exactly when it
      * holds no unscoped read of it, which is never less strict than a source
      * limited for it. Its action matches no required action
      * ([[ai.datris.model.Capability.matchesResourceAction]]: neither equal
      * nor `*`), so it passes no route gate and `grants` nothing in any
      * context, whatever the catalog is named. Not built through
      * `Capability.parse` and never stored on a key. */
    val LimitMarker: Capability = Capability("tap", LimitMarkerAction, Map("catalog" -> "*"), "tap:" + LimitMarkerAction + ":catalog=*")

    def isLimitMarker(c: Capability): Boolean = c != null && c.action == LimitMarkerAction

    /** The [[LimitMarker]] a run token held by the gone-script-author rule
      * ([[NoReads]] among its limits) carries instead: the same resource,
      * action and scope, so it grants nothing and passes no gate exactly as
      * [[LimitMarker]] does ([[isLimitMarker]] is true for it); only its raw
      * text differs, so the refusal texts can say why ([[heldByGoneAuthor]]
      * on the identity). */
    val GoneAuthorLimitMarker: Capability = LimitMarker.copy(raw = LimitMarker.raw + ";script-author-gone")

    /** True when `h` holds the run to the gone-script-author rule. */
    def heldByGoneAuthor(h: HeldTo): Boolean =
        h != null && Option(h.limits).getOrElse(Nil).exists(rk => rk != null && rk.label == NoReadsLabel)

    /** True when `rk` is the identity of a run token held by the
      * gone-script-author rule: it carries [[GoneAuthorLimitMarker]]. */
    def heldByGoneAuthor(rk: ResolvedKey): Boolean =
        rk != null && isTapLabel(rk.label) && Option(rk.capabilities).exists(_.contains(GoneAuthorLimitMarker))

    /** Why a read is refused to a run held by the gone-script-author rule. */
    val GoneAuthorWhy: String =
        "the user or key that last changed the tap's script no longer exists; the script reads no pipelines or taps until it is taken over"

    /** One refused callback answer, kept on the live token for the run log
      * (lead ruling 5). `route` is the route pattern (no item names), `why`
      * names the identity kind and what it lacks. `byLimit` is true only for
      * a refused READ that no identity the run is held to lacks the
      * capability for, so a catalog or ownership limit (or the
      * [[NoReads]] hold) refused it; false for a write, a chat or unmapped
      * route, and a read some identity lacks the capability for.
      * `byGoneAuthor` is true only for such a read on a run held by the
      * gone-script-author rule ([[NoReads]]) that the hold refused: not one
      * whose only recorded failed checks are on capabilities other than
      * `pipeline:read` / `tap:read` (the owner's own scope refused it;
      * plans/stories/tap-small-leftovers-v1-66.md, Part C). */
    final case class Refusal(method: String, route: String, status: Int, why: String, byLimit: Boolean = false, byGoneAuthor: Boolean = false) {
        def line: String = method + " " + route + " answered " + status + ": " + why
    }

    /** Refusals kept per token before further ones are dropped. */
    val MaxRefusals = 20

    case class TapRunToken(tapName: String, tenantEnvironment: Option[String], expiresAtMs: Long, heldTo: HeldTo = HeldTo()) {

        /** Set when a request presented this token while it was live
          * ([[lookup]]). Read once, by [[revoke]], when the run ends. It
          * changes nothing about the identity the token resolves to. */
        @volatile private[auth] var used: Boolean = false

        /** Set when the held token refused a read by a limit
          * ([[Refusal.byLimit]]), whether or not that refusal still fit in
          * the kept list ([[MaxRefusals]]). Read by [[revokeWithLimitRead]]. */
        @volatile private[auth] var limitRefusedRead: Boolean = false

        /** Set when the token refused a read held by the gone-script-author
          * rule ([[Refusal.byGoneAuthor]]), whether or not that refusal still
          * fit in the kept list ([[MaxRefusals]]). Read by
          * [[revokeWithReadFlags]]. */
        @volatile private[auth] var goneAuthorRefusedRead: Boolean = false

        /** The identity the callback gets: today's bundle, or the bundle held
          * to [[heldTo]] ([[bundle]]). Computed once, at issue. */
        lazy val identity: ResolvedKey = bundle(tapName, tenantEnvironment, heldTo)

        private[auth] val refusals = new java.util.concurrent.ConcurrentLinkedQueue[Refusal]()
    }

    private val tokens = new ConcurrentHashMap[String, TapRunToken]()
    private val random = new SecureRandom()

    /** Mint a token for one run. `ttlSeconds` should cover the script timeout
      * plus a margin — a token that outlives its run is only a window for the
      * (already isolated) script that received it. `heldTo` (default: nobody,
      * today's bundle) is who the run's callback reads are held to. */
    def issue(tapName: String, tenantEnvironment: Option[String], ttlSeconds: Int, heldTo: HeldTo = HeldTo()): String = {
        sweep()
        val bytes = new Array[Byte](32)
        random.nextBytes(bytes)
        val token = "trt_" + bytes.map(b => f"${b & 0xff}%02x").mkString
        val t = TapRunToken(tapName, tenantEnvironment, System.currentTimeMillis() + ttlSeconds.toLong * 1000L, Option(heldTo).getOrElse(HeldTo()))
        t.identity
        tokens.put(token, t)
        token
    }

    /** Remove the token. True when a request presented it on the callback
      * while it was live (the run read platform data); false for null, an
      * unknown, expired or already revoked token. */
    def revoke(token: String): Boolean = revokeWithRefusals(token)._1

    /** [[revoke]], also answering the callback answers the held token
      * refused during the run (in order, at most [[MaxRefusals]]). */
    def revokeWithRefusals(token: String): (Boolean, List[Refusal]) = {
        val (used, refused, _) = revokeWithLimitRead(token)
        (used, refused)
    }

    /** [[revokeWithRefusals]], also answering whether the held token refused
      * any read by a limit during the run (even past [[MaxRefusals]]). */
    def revokeWithLimitRead(token: String): (Boolean, List[Refusal], Boolean) = {
        val (used, refused, limitRead, _) = revokeWithReadFlags(token)
        (used, refused, limitRead)
    }

    /** [[revokeWithLimitRead]], also answering whether the held token
      * refused a read held by the gone-script-author rule
      * ([[Refusal.byGoneAuthor]]) during the run (even past [[MaxRefusals]]). */
    def revokeWithReadFlags(token: String): (Boolean, List[Refusal], Boolean, Boolean) =
        if (token == null) (false, Nil, false, false)
        else
            Option(tokens.remove(token)) match {
                case Some(t) => (t.used, t.refusals.asScala.toList, t.limitRefusedRead, t.goneAuthorRefusedRead)
                case None => (false, Nil, false, false)
            }

    /** The run behind a token, if it is live. Every callback request reaches
      * the token here (APIKeyValidator.validate, resolveKey through
      * [[resolve]]), so a live hit marks it used. */
    def lookup(token: String): Option[TapRunToken] = {
        if (token == null || !token.startsWith("trt_")) return None
        Option(tokens.get(token)).filter { t =>
            val live = t.expiresAtMs > System.currentTimeMillis()
            if (!live) tokens.remove(token)
            else t.used = true
            live
        }
    }

    /** The identity a live token stands for: label `tap:<name>`, the run's
      * tenant, and today's bundle or the bundle held to its [[HeldTo]]. */
    def resolve(token: String): Option[ResolvedKey] = lookup(token).map(_.identity)

    // ------------------------------------------------------------ the held bundle

    /** Every read the token may carry, one (resource, action) at a time:
      * [[Capabilities]] with `query:*` expanded to the query vocabulary. */
    private[auth] def reads: Seq[(String, String)] = {
        val vocab = CapabilityScopes.Vocabulary.toMap
        Capabilities.flatMap(c => if (c.action == "*") vocab.getOrElse(c.resource, Nil).map(c.resource -> _) else Seq(c.resource -> c.action))
    }

    /** The scopes under which `rk` grants (resource, action): Seq(empty) for
      * full access or an unscoped grant; `owner=self` becomes the identity's
      * own label, so a token held to an `owner=self` key reads what the KEY
      * created. Empty when nothing grants. */
    private def scopesOf(rk: ResolvedKey, resource: String, action: String): Seq[Map[String, String]] =
        if (rk.isFullAccess) Seq(Map.empty)
        else
            rk.effectiveCapabilities
                .filter(c => c.matchesResourceAction(resource, action) && !(resource == "protect" && c.scope.nonEmpty))
                .map(_.scope.map { case (k, v) => if (k == "owner" && v == "self") k -> rk.label else k -> v })
                .distinct

    /** Both scopes at once, or None when they cannot both hold. */
    private def both(a: Map[String, String], b: Map[String, String]): Option[Map[String, String]] = {
        val keys = a.keySet ++ b.keySet
        val merged = keys.toSeq.map { k =>
            (a.get(k), b.get(k)) match {
                case (Some(x), Some(y)) if x == y => Some(k -> x)
                case (Some("*"), Some(y)) => Some(k -> y)
                case (Some(x), Some("*")) => Some(k -> x)
                case (Some(_), Some(_)) => None
                case (Some(x), None) => Some(k -> x)
                case (None, Some(y)) => Some(k -> y)
                case (None, None) => None
            }
        }
        if (merged.contains(None)) None else Some(merged.flatten.toMap)
    }

    private def intersect(alts: Seq[Map[String, String]], with_ : Seq[Map[String, String]]): Seq[Map[String, String]] =
        (for (a <- alts; b <- with_; m <- both(a, b)) yield m).distinct

    private def capability(resource: String, action: String, scope: Map[String, String]): Capability = {
        val raw = resource + ":" + action + (if (scope.isEmpty) "" else ":" + scope.toSeq.sortBy(_._1).map { case (k, v) => k + "=" + v }.mkString(","))
        Capability(resource, action, scope, raw)
    }

    /** The callback identity of a run held to `h`. Nobody that narrows: today's
      * bundle, byte for byte (E4). Otherwise each read the token carries,
      * kept where every `reads` identity grants it (by capability, scopes
      * kept) and, for pipeline and tap read, where every limited `limits`
      * identity reads too; never a write. The token is a restricted session
      * when one of the identities is (so refusals answer as that user's own
      * session does). */
    private[auth] def bundle(tapName: String, tenant: Option[String], h: HeldTo): ResolvedKey = {
        val label = LabelPrefix + tapName
        if (h == null || !h.narrows) return ResolvedKey(tenant, label, Capabilities, isLegacyFullAccess = false)
        val held = h.narrowingReads
        val limits = h.narrowingLimits
        val caps = reads.flatMap { case (resource, action) =>
            val byReads = held.foldLeft(Seq(Map.empty[String, String]))((alts, rk) => intersect(alts, scopesOf(rk, resource, action)))
            val byLimits =
                if (resource != "pipeline" && resource != "tap") byReads
                else
                    limits.foldLeft(byReads) { (alts, rk) =>
                        if (CallerVisibility.limitedFor(rk, resource)) intersect(alts, scopesOf(rk, resource, "read")) else alts
                    }
            byLimits.map(scope => capability(resource, action, scope))
        }
        // The token is limited wherever a source is (review rounds 1 and 2,
        // finding 1): a source limited through a scope on another capability
        // (`tap:create:catalog=`, `tap:run:owner=self`, an inert scope) keeps no
        // scoped read of its own in `caps`, so the token would read as not
        // limited and the install-wide refusal, the container and tap-stamp
        // rules and every limited-caller filter would pass it by. The
        // LimitMarker marks it limited and grants nothing, passes no gate.
        val sources = held ++ limits
        val plain = ResolvedKey(tenant, label, caps, isLegacyFullAccess = false)
        // Known over-restriction (review round 3, finding 3; accepted): the one
        // marker limits the token for BOTH resources wherever it holds no
        // unscoped read, so with two sources it can be limited for pipelines
        // when neither source is, e.g. owner {tap:read, search:vector} (no
        // pipeline read, not limited) and last editor {pipeline:read,
        // tap:run:owner=self} (limited for taps): the token holds no
        // pipeline:read, is limited for pipelines, and its vector search is
        // filtered to nothing. Never looser than a source.
        val needsMark = Seq("pipeline", "tap").exists(r => sources.exists(CallerVisibility.limitedFor(_, r)) && !CallerVisibility.limitedFor(plain, r))
        val gone = heldByGoneAuthor(h)
        val all = if (gone) caps :+ GoneAuthorLimitMarker else if (needsMark) caps :+ LimitMarker else caps
        ResolvedKey(tenant, label, all, isLegacyFullAccess = false, restrictedSession = sources.exists(_.restrictedSession))
    }

    // ------------------------------------------------------------ refused callback answers

    /** A callback request that presented `token` was answered `status`. For
      * a held token ([[HeldTo.narrows]]), a 403, or a 404 for a token that
      * answers as a restricted session (its hidden items are 404), is kept
      * for the run log with the identity kind that refuses it. `route` is
      * the route pattern (no item names); `required` the route's capability;
      * `failedChecks` the (resource, action) of every scope check that
      * refused the request ([[CapabilityCheck.failedChecks]]; empty when
      * none was recorded). Never throws. */
    def noteAnswer(
        token: String,
        method: String,
        route: String,
        status: Int,
        required: Option[(String, String)],
        failedChecks: Seq[(String, String)] = Nil
    ): Unit =
        try {
            if (token == null || !token.startsWith("trt_")) return
            val t = tokens.get(token)
            if (t == null || !t.heldTo.narrows) return
            val hidden = status == 404 && t.identity.restrictedSession
            if (status != 403 && !hidden) return
            // Only a refused callback READ is described by who the run is held
            // to; anything else (a write, a chat endpoint, an unmapped route) is
            // something no run token allows (review round 1, finding 7).
            val isRead = required.exists(reads.contains)
            val byLimit = isRead && lackingOf(t.heldTo, required).isEmpty
            // Before the cap: the retry decision must see a limit-refused read
            // even when earlier refusals filled the kept list.
            if (byLimit) t.limitRefusedRead = true
            // On a gone-held run, a read refused only by recorded scope checks
            // on capabilities other than pipeline or tap read is the owner's
            // own limit (the hold changes no other capability), not the hold.
            val ownScope = ownScopeOnly(failedChecks)
            val byGoneAuthor = byLimit && heldByGoneAuthor(t.heldTo) && !ownScope
            if (byGoneAuthor) t.goneAuthorRefusedRead = true
            if (t.refusals.size >= MaxRefusals) return
            val routeText = String.valueOf(method) + " " + Option(route).filter(_.nonEmpty).getOrElse("(route)")
            val why = if (isRead) refusalWhy(t.heldTo, required, hidden, ownScope, failedChecks) else "the run token does not allow " + routeText
            val r = Refusal(String.valueOf(method), Option(route).filter(_.nonEmpty).getOrElse("(route)"), status, why, byLimit, byGoneAuthor)
            if (!t.refusals.contains(r)) t.refusals.add(r)
        } catch { case e: Throwable if scala.util.control.NonFatal(e) => () }

    /** Which identity kinds refuse a read: those that lack the route's
      * capability; otherwise those limited to catalogs or to what they
      * created. Plain words, no names. */
    private[auth] def refusalWhy(
        h: HeldTo,
        required: Option[(String, String)],
        hidden: Boolean,
        ownScope: Boolean = false,
        failedChecks: Seq[(String, String)] = Nil
    ): String = {
        val lacking = lackingOf(h, required)
        lazy val scoped = if (ownScope) ownScopeWhy(h, failedChecks) else None
        if (lacking.nonEmpty)
            lacking.map { case (rk, cap) => "the tap's " + h.kindOf(rk) + " does not hold " + cap }.distinct.mkString("; ")
        else if (heldByGoneAuthor(h) && !ownScope) (if (hidden) "not found: " else "") + GoneAuthorWhy
        else if (heldByGoneAuthor(h) && scoped.isDefined) (if (hidden) "not found: " else "") + scoped.get
        else {
            // The NoReads hold is not among the kinds named: it did not refuse this read.
            val limited = (h.narrowingReads.filter(CallerVisibility.limited) ++ h.narrowingLimits)
                .filterNot(rk => rk != null && rk.label == NoReadsLabel)
                .map(h.kindOf)
                .distinct
            val who =
                if (limited.isEmpty) "the identities behind the run"
                else limited.map("the tap's " + _).mkString(" and ")
            (if (hidden) "not found, or outside what " else "outside what ") + who + " may read (limited to catalogs or to what it created)"
        }
    }

    /** The narrowing identities that lack the route's capability, with it.
      * Under CAPABILITY_ENFORCEMENT=log-only a missing capability is logged
      * and answered, so a refused read was refused by a limit (round 3, B):
      * none. */
    private def lackingOf(h: HeldTo, required: Option[(String, String)]): Seq[(ResolvedKey, String)] =
        if (!ai.datris.config.CapabilityInterceptor.enforcing) Nil
        else
            required.toSeq.flatMap { case (r, a) =>
                h.narrowingReads.filterNot(rk => CallerVisibility.holdsAny(rk, r, a)).map(rk => (rk, r + ":" + a))
            }

    /** On a gone-held run, the reason for a read refused only by recorded
      * scope checks on capabilities other than pipeline or tap read: for each
      * recorded (resource, action), the identities the run is held to whose
      * grant of it is scoped, by kind, and what the scope did not cover, e.g.
      * "the tap's owner's search:vector access does not cover this
      * collection". Built from the recorded checks and the held identities,
      * never from the request. None when no held identity's scoped grant
      * explains a check. */
    private[datris] def ownScopeWhy(h: HeldTo, failedChecks: Seq[(String, String)]): Option[String] = {
        val sources = h.narrowingReads.filterNot(rk => rk == null || rk.label == NoReadsLabel || rk.isFullAccess)
        val parts = failedChecks.distinct.flatMap { case (r, a) =>
            sources.flatMap { rk =>
                val caps = rk.effectiveCapabilities.filter(_.matchesResourceAction(r, a))
                if (caps.isEmpty || caps.exists(_.scope.isEmpty)) None
                else {
                    val keys = caps.flatMap(_.scope.keys).toSet
                    val what =
                        if (keys == Set("collection")) "this collection"
                        else if (keys == Set("catalog")) "this catalog"
                        else if (keys == Set("owner")) "this item's owner"
                        else "what this request reaches"
                    Some("the tap's " + h.kindOf(rk) + "'s " + r + ":" + a + " access does not cover " + what)
                }
            }
        }.distinct
        if (parts.isEmpty) None else Some(parts.mkString("; "))
    }

    /** True when at least one failed scope check was recorded and every one
      * is on a capability other than `pipeline:read` / `tap:read`: a refusal
      * the gone-script-author hold cannot have caused (it changes only those
      * two). Decided from the typed checks only, never from message text. */
    private[auth] def ownScopeOnly(failedChecks: Seq[(String, String)]): Boolean =
        failedChecks != null && failedChecks.nonEmpty && failedChecks.forall(c => c != (("pipeline", "read")) && c != (("tap", "read")))

    def isTapLabel(label: String): Boolean = label != null && label.startsWith(LabelPrefix)

    def tapName(label: String): String = if (isTapLabel(label)) label.substring(LabelPrefix.length) else label

    /** Number of live tokens — for tests and diagnostics. */
    def liveCount: Int = { sweep(); tokens.size() }

    private def sweep(): Unit = {
        val now = System.currentTimeMillis()
        tokens.entrySet().asScala.filter(_.getValue.expiresAtMs <= now).map(_.getKey).foreach(tokens.remove)
    }
}
