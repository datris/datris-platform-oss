package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.CallerVisibility
import ai.datris.model.{CodeRepoConfig, ResolvedKey, TapConfig}
import ai.datris.util.{CatalogOps, MinioCodeStore, TapScriptOwnership}

/** The script reference and secret rules of a tap save, test, version
  * restore, run and script generation
  * (plans/stories/tap-save-references-in-scope.md, made refusals by
  * plans/stories/tap-save-references-in-scope-enforced.md). Pure: every
  * store read comes through [[Lookups]], each made at most once per [[judge]]
  * call and only when a rule needs it. Every finding refuses; a lookup a rule
  * needs that fails is thrown (the request fails as a failed store read
  * does).
  *
  * A "limited caller" is a restricted user's session or an API key limited
  * for taps ([[CallerVisibility.limitedTaps]]). A reference is "new or
  * changed" when the candidate carries a `scriptPath` or `scriptRepoPath`
  * that differs from the stored tap's; a candidate that carries neither keeps
  * the stored one (the save carries it over) and is unchanged.
  *
  * The tap script area: on built-in storage an object key under
  * `tap-scripts/` exactly (same case, not the area itself), with no empty,
  * `.` or `..` segment (split keeping trailing empties, so a leading,
  * trailing or doubled `/` is an empty segment). In a code repository a
  * path that starts with the repository's path prefix, written as
  * configured or in [[normalizedRef]] form (the prefix is the operator's
  * setting and is not judged), whose part after the prefix has no empty,
  * `.` or `..` segment and is not under (or the name of) the `pipelines`
  * folder. Both
  * store clients send a `%` in a reference escaped (`%25`), so a percent
  * sequence names a file of that literal name and is judged as written
  * ([[TapReferenceRulesSpec]] pins the encoders).
  *
  * A candidate is compared with other taps' current scripts in
  * [[normalizedRef]] form, for both storage kinds, so two spellings of one
  * file compare equal.
  *
  * Rules and where they apply (rule 4, review needs tap update, is the route
  * gate and `TapAPIController.reviewRefusal`):
  *  - 3: a limited caller's new or changed reference must be in the tap
  *    script area and must not be the current script of a tap the caller may
  *    not read (save, test, version restore).
  *  - 5: a limited caller's new or changed built-in reference must be this
  *    tap's own script as the store writes it (`tap-scripts/<tap>_<8 hex>.py`)
  *    or that of a tap it may read, or be the current
  *    script of a tap it may read (cloning) (save, test, version restore).
  *  - 6: any caller: the reference used (the candidate's, or the stored one
  *    it keeps) must be inside the tap script area (save, test, version
  *    restore, run). A repository reference is judged against the enabled
  *    code repository's path prefix, read only for a tap stored in a
  *    repository, or any recorded earlier path prefix
  *    ([[repoInAnyArea]]).
  *  - 7: save, test and generate naming a secret that the caller's tap read
  *    does not cover (`tap:read` on the tap's catalog with the secret's owner
  *    as owner), for a caller whose tap read is scoped.
  *  - 8: a limited caller's run of a stored tap whose secret its tap read
  *    does not cover. */
object TapReferenceRules {

    /** How a finding acts. Every finding refuses since the enforcement
      * release; the mode is kept so a finding states it. */
    sealed trait Mode
    case object Enforced extends Mode

    /** One rule that refuses: `reason` names nothing of another tap. `area`,
      * for rule 6 only: where the reference had to sit (`tap-scripts/`, or
      * the code repository's path prefix for a repository reference). */
    case class Finding(rule: Int, mode: Mode, reason: String, area: String = null) {
        def inRepository: Boolean = rule == 6 && area != TapArea
    }

    /** `allTaps`: every stored tap (read only for a limited caller with a new
      * or changed reference). `secretOwner`: outer None = no such secret,
      * inner = its `createdByKeyLabel`. `repoPathPrefix`: the enabled code
      * repository's path prefix, "" for none. `repoEarlierPrefixes`: its
      * recorded earlier path prefixes (`TapScriptOwnership.earlierOf`), read
      * only when rule 6 judges a repository path that is not under the
      * current prefix. */
    case class Lookups(
        allTaps: () => Seq[TapConfig],
        secretOwner: String => Option[Option[String]],
        repoPathPrefix: () => String,
        repoEarlierPrefixes: () => Seq[String]
    )

    val Save = "save"
    val Test = "test"
    val Restore = "restore"
    val Run = "run"
    val Generate = "generate"

    /** The built-in tap script area. */
    val TapArea: String = MinioCodeStore.TapPrefix

    private def nonEmpty(s: String): Option[String] = Option(s).filter(_.nonEmpty)

    /** True when every `/`-separated segment of `p` (trailing empties kept)
      * is non-empty and neither `.` nor `..`. */
    private[api] def plainSegments(p: String): Boolean =
        p != null && p.nonEmpty && p.split("/", -1).forall(seg => seg.nonEmpty && seg != "." && seg != "..")

    /** `p` as the stores' clients resolve it: empty and `.` segments
      * dropped, each `..` removing the segment before it, the rest joined
      * with single slashes (no leading or trailing slash). Null for null. */
    def normalizedRef(p: String): String =
        if (p == null) null
        else {
            val out = scala.collection.mutable.ArrayBuffer[String]()
            p.split("/", -1).foreach {
                case "" | "." => ()
                case ".." => if (out.nonEmpty) out.remove(out.size - 1)
                case seg => out += seg
            }
            out.mkString("/")
        }

    /** True when `p` is an object key inside the built-in tap script area. */
    def builtInInArea(p: String): Boolean =
        p != null && p.startsWith(TapArea) && p.length > TapArea.length && plainSegments(p)

    /** `prefix` as the repository store writes it: "" or ending in `/`. */
    def normalizePrefix(prefix: String): String = {
        val p = Option(prefix).getOrElse("")
        if (p.isEmpty || p.endsWith("/")) p else p + "/"
    }

    /** The spellings of the path prefix `prefix` a repository path may
      * start with: as the repository store writes it ("" or ending in `/`)
      * and in [[normalizedRef]] form. */
    private def prefixForms(prefix: String): Seq[String] = {
        val canonical = normalizedRef(Option(prefix).getOrElse(""))
        Seq(normalizePrefix(prefix), if (canonical.isEmpty) "" else canonical + "/").distinct
    }

    /** True when `p` is a repository path inside the tap script area for
      * the path prefix `prefix`: it starts with a form of the prefix
      * ([[prefixForms]]), and the part after it has plain segments, is not
      * under the `pipelines/` folder and is not the folder name itself. */
    def repoInArea(p: String, prefix: String): Boolean =
        p != null && prefixForms(prefix).exists { f =>
            p.startsWith(f) && {
                val rest = p.substring(f.length)
                plainSegments(rest) && !rest.startsWith("pipelines/") && rest != "pipelines"
            }
        }

    /** True when `p` is in, or is, the `pipelines` folder of the path prefix
      * `prefix` (any of its [[prefixForms]]). */
    def inPipelinesOf(p: String, prefix: String): Boolean =
        p != null && prefixForms(prefix).exists { f =>
            p.startsWith(f) && {
                val rest = p.substring(f.length)
                rest.startsWith("pipelines/") || rest == "pipelines"
            }
        }

    /** True when `p` is a repository path inside the tap script area for
      * the current path prefix `prefix` or any of the recorded earlier
      * prefixes `earlier`: inside the current prefix's area ([[repoInArea]],
      * which leaves out its own `pipelines` folder), or inside an earlier
      * prefix's area while not in the `pipelines` folder of ANY of those
      * prefixes (as [[ai.datris.util.TapScriptOwnership.ownRepo]] judges).
      * So a path inside the current area is inside even when it lies in an
      * earlier prefix's `pipelines` folder (earlier "" and current
      * `pipelines/taps/`, or current "" and earlier `taps/` with
      * `taps/pipelines/x.py`), as rules 3 and 5 judge it; v1.65.0 accepted
      * it. A pipeline CodeGen script of an earlier prefix
      * (`<earlier>pipelines/<pipeline>/data-quality.py` or
      * `transformation.py`, [[ai.datris.util.ScriptPaths.isPipelineScript]])
      * is never inside. An earlier prefix of "" or "/" means the repository root was the
      * script area (scripts stored before a prefix was set). The area rule
      * 6, the doctor scan's outside-area group and the run guard
      * ([[ai.datris.util.TapRunner.scriptAreaRefusal]], through
      * [[repoOutsideArea]]) judge a script already stored by this. Rules 3
      * and 5 (a new or changed reference) use the current prefix only
      * ([[repoInArea]]). */
    def repoInAnyArea(p: String, prefix: String, earlier: Seq[String]): Boolean = {
        val before = Option(earlier).getOrElse(Nil).filter(_ != null)
        val all = prefix +: before
        p != null && !earlierPipelineScript(p, before) && (repoInArea(p, prefix) || (!all.exists(inPipelinesOf(p, _)) && before.exists(repoInArea(p, _))))
    }

    /** True when `p` is a pipeline CodeGen script of one of the earlier
      * prefixes `before` (never inside, [[repoInAnyArea]]). */
    private def earlierPipelineScript(p: String, before: Seq[String]): Boolean =
        before.exists(e => prefixForms(e).exists(f => p != null && p.startsWith(f) && ai.datris.util.ScriptPaths.isPipelineScript(p.substring(f.length))))

    /** True when `p` is in (or is) the `pipelines` folder of the current
      * prefix or of a recorded earlier one, or is a pipeline CodeGen script
      * of an earlier prefix: the parts of [[repoInAnyArea]] that keep a path
      * outside the area whatever earlier prefix is recorded, so only moving
      * the script brings it inside. */
    def repoInPipelinesFolder(p: String, prefix: String, earlier: Seq[String]): Boolean = {
        val before = Option(earlier).getOrElse(Nil).filter(_ != null)
        p != null && (earlierPipelineScript(p, before) || (prefix +: before).exists(inPipelinesOf(p, _)))
    }

    /** True when the repository path `p` is outside the tap script area of
      * the enabled code repository configuration `cfg`: exactly when
      * [[repoInAnyArea]] over its normalised current prefix and its recorded
      * earlier prefixes ([[TapScriptOwnership.earlierOf]]) is false, as the
      * doctor scan and rule 6 judge it. */
    def repoOutsideArea(p: String, cfg: CodeRepoConfig): Boolean =
        !repoInAnyArea(p, normalizePrefix(cfg.pathPrefix), TapScriptOwnership.earlierOf(cfg))

    /** True when the repository path `p`, judged against `cfg` as
      * [[repoOutsideArea]] judges it, is in a `pipelines` folder of the
      * current or a recorded earlier prefix or is an earlier prefix's
      * pipeline CodeGen script ([[repoInPipelinesFolder]]): recording a
      * further earlier prefix cannot bring it inside the area. */
    def repoOutsideOnlyMovable(p: String, cfg: CodeRepoConfig): Boolean =
        repoInPipelinesFolder(p, normalizePrefix(cfg.pathPrefix), TapScriptOwnership.earlierOf(cfg))

    /** True when the repository paths `a` and `b` are one script: the same
      * file once normalised. */
    def sameRepoScript(a: String, b: String): Boolean =
        a != null && b != null && normalizedRef(a) == normalizedRef(b)

    /** The built-in script a tap runs: its `scriptPath` unless it is an HTTP
      * tap or stored in a code repository. */
    def effectiveBuiltIn(t: TapConfig): Option[String] =
        if (t == null || t.isHttp || t.scriptStorage == "github") None else nonEmpty(t.scriptPath)

    /** The repository script a tap runs, when it is stored in a code repository. */
    def effectiveRepo(t: TapConfig): Option[String] =
        if (t == null || t.isHttp || t.scriptStorage != "github") None else nonEmpty(t.scriptRepoPath)

    /** A restricted session, or an API key limited for taps. */
    def limited(rk: ResolvedKey): Boolean = rk != null && (rk.restrictedSession || CallerVisibility.limitedTaps(rk))

    /** A caller whose tap read is scoped (the callers a secret is checked
      * for): a restricted session, or an API key whose scope can refuse a tap
      * read. */
    def scopedTapRead(rk: ResolvedKey): Boolean =
        rk != null && (rk.restrictedSession || CallerVisibility.keyScopeApplies(rk, "tap", "read"))

    private def mayRead(rk: ResolvedKey, t: TapConfig): Boolean =
        CallerVisibility.mayReadStored(Option(rk), "tap", t.catalog, t.createdByKeyLabel)

    /** True when the built-in reference `p` is the tap `name`'s own script
      * as the tap script store writes it: exactly `tap-scripts/<name>_` +
      * eight hexadecimal characters + `.py`
      * ([[ai.datris.util.TapScriptOwnership.ownBuiltIn]]), so neither a tap
      * whose name extends `name` nor a file merely named after it matches. */
    private def namesTap(p: String, name: String): Boolean =
        name != null && name.nonEmpty && ai.datris.util.TapScriptOwnership.ownBuiltIn(name, p)

    /** Whether `rk`'s tap read covers a secret created by `owner` for a tap
      * in `catalog`. With no catalog (a tap not saved yet, none given) an API
      * key is judged on the owner alone: covered when some catalog its tap
      * read names, or none, grants it, but only when `ownerOnly` (a generate
      * or test of a tap not saved yet with no usable catalog); a save or run
      * of an uncataloged tap is judged strictly. A restricted session always
      * gets a catalog from the caller (the one its save would assign). */
    private def readCoversSecret(rk: ResolvedKey, catalog: String, owner: String, ownerOnly: Boolean): Boolean =
        if (!ownerOnly || catalog != null || rk.restrictedSession) rk.grants("tap", "read", CatalogOps.scopeContext(catalog, owner))
        else {
            val catalogs = rk.effectiveCapabilities.filter(_.matchesResourceAction("tap", "read")).flatMap(_.scope.get("catalog")).distinct
            (null +: catalogs).exists(c => rk.grants("tap", "read", CatalogOps.scopeContext(c, owner)))
        }

    /** A catalog placeholder: a `__catalog__` name with no script reference,
      * no secret and not an HTTP tap. Only such a tap is exempt from the
      * rules; any other tap whose name starts with `__catalog__` is judged
      * as any tap. */
    def genuinePlaceholder(t: TapConfig): Boolean = CatalogOps.Placeholder.genuine(t)

    /** The finding for `candidate` (the tap as sent, after the save's catalog
      * rules) over `stored` (the stored tap of that name, or null) at `site`:
      * at most one, the first rule that refuses. Genuine catalog placeholders
      * ([[genuinePlaceholder]]) have none. `ownerOnly`: see [[readCoversSecret]].
      * A lookup a rule needs that fails is thrown. */
    def judge(
        caller: Option[ResolvedKey],
        site: String,
        candidate: TapConfig,
        stored: TapConfig,
        lookups: Lookups,
        ownerOnly: Boolean = false
    ): Seq[Finding] = {
        if (candidate == null || genuinePlaceholder(candidate)) return Nil
        val rk = caller.orNull
        val isLimited = limited(rk)
        val sets = site == Save || site == Test || site == Restore
        val carries = nonEmpty(candidate.scriptPath).isEmpty && nonEmpty(candidate.scriptRepoPath).isEmpty
        lazy val taps: Seq[TapConfig] =
            Option(lookups.allTaps()).getOrElse(Nil).filter(t => t != null && !genuinePlaceholder(t))
        lazy val prefix: String = Option(lookups.repoPathPrefix()).getOrElse("")

        // Rules 3 and 5: a limited caller's new or changed reference.
        if (isLimited && sets && !candidate.isHttp && !carries) {
            val changedPath = nonEmpty(candidate.scriptPath).filter(p => stored == null || !nonEmpty(stored.scriptPath).contains(p))
            val changedRepo = nonEmpty(candidate.scriptRepoPath).filter(p => stored == null || !nonEmpty(stored.scriptRepoPath).contains(p))
            if (changedPath.isDefined || changedRepo.isDefined) {
                if (changedPath.exists(p => !builtInInArea(p)) || changedRepo.exists(p => !repoInArea(p, prefix)))
                    return Seq(Finding(
                        3,
                        Enforced,
                        "a new script reference outside the tap script area, by a caller limited to a catalog or to what it created"
                    ))
                def sameRef(s: String, p: String): Boolean = nonEmpty(s).exists(x => normalizedRef(x) == normalizedRef(p))
                def sameRepo(s: String, p: String): Boolean = nonEmpty(s).exists(x => sameRepoScript(x, p))
                val hidden = taps.exists { t =>
                    !mayRead(rk, t) &&
                    (changedPath.exists(p => sameRef(t.scriptPath, p)) || changedRepo.exists(p => sameRepo(t.scriptRepoPath, p)))
                }
                if (hidden) return Seq(Finding(3, Enforced, "a new script reference to the current script of a tap the caller may not read"))
                val unknown = changedPath.exists { p =>
                    !(namesTap(p, candidate.name) ||
                        taps.exists(t => mayRead(rk, t) && (namesTap(p, t.name) || nonEmpty(t.scriptPath).contains(p))))
                }
                if (unknown) return Seq(Finding(5, Enforced, "a new script reference that names neither this tap nor a tap the caller may read"))
            }
        }

        // Rule 6: the script used is outside the tap script area.
        if (sets || site == Run) {
            val source = if (carries && site != Restore) stored else candidate
            if (effectiveBuiltIn(source).exists(p => !builtInInArea(p)))
                return Seq(Finding(6, Enforced, "a script outside the tap script area", TapArea))
            if (effectiveRepo(source).exists(p => !repoInAnyArea(p, prefix, lookups.repoEarlierPrefixes())))
                return Seq(Finding(6, Enforced, "a script outside the tap script area", prefix))
        }

        // Rules 7 and 8: a secret the caller's tap read does not cover.
        val secret = Option(candidate.secretName).map(_.trim).filter(_.nonEmpty)
        val secretSite = site == Save || site == Generate || site == Test || (site == Run && isLimited)
        if (secret.isDefined && secretSite && scopedTapRead(rk)) {
            val catalog = nonEmpty(candidate.catalog).orElse(Option(stored).flatMap(s => nonEmpty(s.catalog))).orNull
            lookups.secretOwner(secret.get).foreach { owner =>
                if (!readCoversSecret(rk, catalog, owner.orNull, ownerOnly && stored == null && (site == Generate || site == Test)))
                    return Seq(
                        if (site == Run) Finding(8, Enforced, "a run with a secret the caller's tap access does not cover")
                        else Finding(7, Enforced, "a secret the caller's tap access does not cover")
                    )
            }
        }
        Nil
    }
}
