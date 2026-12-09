package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{Capability, PipelineConfig, TapConfig}
import com.google.gson.JsonParser

import scala.collection.JavaConverters._
import scala.util.matching.Regex

/** Pure planning and execution helpers for catalog rename/delete
  * (`CatalogAPIController`). A catalog is not an entity: it is the nullable
  * `catalog` string on every tap and pipeline, plus an optional hidden
  * placeholder tap `__catalog__<name>` that keeps an empty catalog visible.
  * Nothing here touches Mongo; the controller supplies the data and the
  * write function, so the logic is testable in isolation. */
object CatalogOps {

    object Placeholder {
        val prefix: String = "__catalog__"

        def name(catalog: String): String = prefix + catalog

        /** The name has the placeholder prefix. A name alone never decides
          * that a tap is a placeholder: a real tap may carry the prefix
          * (created before the prefix was refused); use [[genuine]] on the tap. */
        def is(itemName: String): Boolean = itemName != null && itemName.startsWith(prefix)

        private def blank(s: String): Boolean = s == null || s.trim.isEmpty

        /** A catalog placeholder as stored: a `__catalog__` name, not an HTTP
          * tap, no `scriptPath`, no `scriptRepoPath`, no (non-blank) secret.
          * Any other tap whose name carries the prefix is a real tap
          * everywhere (members, export, dependencies, the reference rules).
          * `enabled` and the target are not part of the test (legacy
          * placeholders may carry either). */
        def genuine(t: TapConfig): Boolean =
            t != null && is(t.name) && !t.isHttp && blank(t.scriptPath) && blank(t.scriptRepoPath) && blank(t.secretName)

        /** The shape a new placeholder must have to be saved: [[genuine]],
          * and no target pipeline and no schedule (what the UI and the
          * catalog routes create). */
        def shaped(t: TapConfig): Boolean = genuine(t) && blank(t.targetPipeline) && blank(t.cronExpression)

        /** The 400 text for a tap name with the placeholder prefix. */
        val NameRefusal: String =
            "A tap name may not start with `" + prefix + "`: that prefix is reserved for catalog placeholders. Choose another name."

        /** The name rule of a tap save: `candidate` (the body) over `stored`
          * (the stored tap of that name, or null). None when the name has no
          * prefix, when a real tap of that name is stored (it keeps saving),
          * when nothing is stored and the body is placeholder-[[shaped]], and
          * when a stored genuine placeholder stays genuine (no target or
          * schedule added); else the refusal text. */
        def nameRefusal(candidate: TapConfig, stored: TapConfig): Option[String] =
            if (candidate == null || !is(candidate.name)) None
            else if (stored != null && !genuine(stored)) None
            else if (stored == null) { if (shaped(candidate)) None else Some(NameRefusal) }
            else {
                def keeps(sent: String, was: String): Boolean = blank(sent) || (!blank(was) && sent.trim == was.trim)
                if (genuine(candidate) && keeps(candidate.targetPipeline, stored.targetPipeline) && keeps(candidate.cronExpression, stored.cronExpression))
                    None
                else Some(NameRefusal)
            }

        /** The name rule of a script upload or a named script generation for
          * `name`: refused unless a real tap of that name is stored
          * (`stored`, read only for a prefix name). */
        def scriptNameRefusal(name: String, stored: => TapConfig): Option[String] =
            if (!is(name)) None
            else {
                val s = stored
                if (s != null && !genuine(s)) None else Some(NameRefusal)
            }

        /** Does placeholder tap `t` keep `catalog` alive? Only a [[genuine]]
          * placeholder does. The UI groups a
          * placeholder by its `catalog` field, so that field wins; the name
          * suffix is only a fallback when the field is empty. Legacy
          * placeholders can carry a name that differs from their catalog. */
        def belongsTo(t: TapConfig, catalog: String): Boolean =
            genuine(t) && catalog != null && {
                if (t.catalog != null && t.catalog.nonEmpty) t.catalog == catalog
                else t.name.substring(prefix.length) == catalog
            }

        /** Every placeholder of `catalog` (there may be more than one). */
        def of(taps: Seq[TapConfig], catalog: String): Seq[TapConfig] = taps.filter(belongsTo(_, catalog))

        /** Name for a new placeholder of `catalog`: `__catalog__<catalog>`,
          * or with a numeric suffix when that tap name is already taken (by a
          * legacy placeholder of another catalog). */
        def freshName(catalog: String, takenTapNames: Set[String]): String = {
            val base = name(catalog)
            if (!takenTapNames.contains(base)) base
            else Iterator.from(2).map(i => base + "-" + i).find(n => !takenTapNames.contains(n)).get
        }
    }

    /** Catalog name rule, matching the UI's `sanitizeCatalogName`
      * (`ui/src/app/shared/sanitize.ts`): letters of either case, digits, `_`
      * and `-`. Catalog names are display groupings, so case is kept; all
      * matching stays case-sensitive. */
    val LabelRule: Regex = "^[A-Za-z0-9_-]+$".r

    val Uncataloged: String = "Uncataloged"

    /** Uncataloged is a client-side pseudo-catalog (items with no catalog);
      * it cannot be renamed or deleted. Blank names are refused too. */
    def isReserved(name: String): Boolean =
        name == null || name.trim.isEmpty || name.trim.equalsIgnoreCase(Uncataloged)

    def isValidLabel(name: String): Boolean =
        name != null && LabelRule.pattern.matcher(name).matches()

    /** The search chat's "no scope" word (any case): a catalog of this name
      * could not be scoped there, so it is reserved for new assignments
      * (plans/stories/tap-small-leftovers-v1-66.md, Part B). [[isReserved]]
      * does not include it, so grants on an existing `All` keep working. */
    val AllScopes: String = "All"

    /** True when `name`, trimmed, is `Uncataloged` or `All` in any case. */
    def isReservedWord(name: String): Boolean =
        name != null && {
            val t = name.trim
            t.equalsIgnoreCase(Uncataloged) || t.equalsIgnoreCase(AllScopes)
        }

    /** The message refusing `name` (trimmed) as a catalog name. */
    def reservedMessage(name: String): String =
        "'" + Option(name).map(_.trim).getOrElse("") + "' is reserved and cannot be used as a catalog name. " +
            "Leave catalog empty for no catalog, or choose another name."

    /** The message for a save whose blank catalog the caller's one editable
      * catalog would fill in, when that catalog carries a reserved name. */
    def filledReservedMessage(name: String): String =
        "Your only catalog '" + Option(name).map(_.trim).getOrElse("") +
            "' has a reserved name and cannot take new items; ask an administrator to rename it."

    /** The refusal of assigning `sent` as an item's catalog when the item
      * stores `stored` (null: a new item): Some(message) when `sent`,
      * trimmed, is `Uncataloged` or `All` in any case; None when `sent` is
      * blank, when it keeps the stored value (equal after trimming, exact
      * case: a differently-cased reserved form is a change), and for every
      * other name. The shape rule ([[isValidLabel]]) is not applied here. */
    def assignRefusal(sent: String, stored: String): Option[String] =
        if (sent == null || sent.trim.isEmpty) None
        else if (stored != null && sent.trim == stored.trim) None
        else if (isReservedWord(sent)) Some(reservedMessage(sent))
        else None

    case class Members(taps: Seq[TapConfig], pipelines: Seq[PipelineConfig]) {
        def names: Seq[String] = taps.map(_.name) ++ pipelines.map(_.name)
        def isEmpty: Boolean = taps.isEmpty && pipelines.isEmpty
    }

    /** Taps and pipelines whose `catalog` equals `catalog` exactly (the UI
      * groups by exact value). Genuine placeholders are never members; a
      * real tap whose name carries the placeholder prefix is. */
    def members(taps: Seq[TapConfig], pipelines: Seq[PipelineConfig], catalog: String): Members =
        Members(
            taps = taps.filter(t => t != null && t.catalog == catalog && !Placeholder.genuine(t)),
            pipelines = pipelines.filter(p => p != null && p.catalog == catalog)
        )

    /** The members of `catalog` as (kind, name), for the agent policy gate
      * (PolicyTargets.StoreLookups): every stored tap and pipeline read from
      * the store, matched as [[members]] matches. */
    def memberNames(catalog: String): Option[Seq[(String, String)]] =
        try {
            val env = ai.datris.model.DatrisEnvironment.current
            memberNamesFrom(
                catalog,
                () => NoSQLDbUtil.getItemsKeysByKeyName(env.tapTableName, "name"),
                n => TapConfigIO.read(env.tapTableName, n),
                () => NoSQLDbUtil.getItemsKeysByKeyName(env.pipelineTableName, "name"),
                n => PipelineConfigIO.read(env.pipelineTableName, n)
            )
        } catch { case _: Exception => None }

    /** [[memberNames]] over the given listing and read functions. None when
      * the items cannot be listed or ANY item's read throws: the gate cannot
      * tell a document that never parses (which the catalog routes skip)
      * from a transient read failure (after which the route's own read may
      * succeed and act on the item), so a member that cannot be read gives
      * the unreadable rule. An item gone between listing and read (null) is
      * no member. */
    private[datris] def memberNamesFrom(
        catalog: String,
        tapNames: () => Seq[String],
        readTap: String => TapConfig,
        pipelineNames: () => Seq[String],
        readPipeline: String => PipelineConfig
    ): Option[Seq[(String, String)]] =
        try {
            val taps = tapNames().flatMap(n => Option(readTap(n)))
            val pipelines = pipelineNames().flatMap(n => Option(readPipeline(n)))
            val m = members(taps, pipelines, catalog)
            Some(m.taps.map(t => "tap" -> t.name) ++ m.pipelines.map(p => "pipeline" -> p.name))
        } catch {
            case _: Exception => None
        }

    /** Does `catalog` exist: any member tap/pipeline with exactly this
      * `catalog` value, or any placeholder of it. Case-sensitive, like the
      * UI's grouping: a different-case name is a different catalog. */
    def catalogExists(taps: Seq[TapConfig], pipelines: Seq[PipelineConfig], catalog: String): Boolean =
        !members(taps, pipelines, catalog).isEmpty || Placeholder.of(taps, catalog).nonEmpty

    /** Labels of non-revoked API keys holding any capability scoped
      * `catalog=<old>`. `metadata` is the `{env}/api-key-metadata` map
      * (label -> metadata JSON). Malformed entries are skipped. */
    def affectedKeys(metadata: Map[String, String], old: String): Seq[String] =
        metadata.toSeq.sortBy(_._1).flatMap { case (label, json) =>
            val hit =
                try {
                    val meta = JsonParser.parseString(json).getAsJsonObject
                    val revoked = meta.has("revoked") && !meta.get("revoked").isJsonNull && meta.get("revoked").getAsBoolean
                    !revoked && meta.has("capabilities") && meta.get("capabilities").isJsonArray &&
                    meta.getAsJsonArray("capabilities").asScala.exists { el =>
                        try Capability.parse(el.getAsString).scope.get("catalog").contains(old)
                        catch { case _: Exception => false }
                    }
                } catch { case _: Exception => false }
            if (hit) Some(label) else None
        }.distinct

    /** Capability scope context for one member: its catalog and owner, as
      * `CatalogFindAPIController` builds it, so keys scoped `catalog=<name>`
      * as well as `owner=self` keys are evaluated correctly. Blank values
      * are omitted (an absent key never satisfies a scoped grant). */
    def scopeContext(catalog: String, owner: String): Map[String, String] = {
        var ctx = Map.empty[String, String]
        if (catalog != null && catalog.nonEmpty) ctx += ("catalog" -> catalog)
        if (owner != null && owner.nonEmpty) ctx += ("owner" -> owner)
        ctx
    }

    /** What to do with the `__catalog__` placeholder(s) after the member phase. */
    sealed trait PlaceholderAction
    object PlaceholderAction {

        /** Members moved (or failed for non-scope reasons): proceed. */
        case object Proceed extends PlaceholderAction

        /** Placeholder-only catalog: the placeholder itself must pass the
          * caller's scope check before it is touched. */
        case object CheckPlaceholderScope extends PlaceholderAction

        /** A member was refused by the caller's scope: leave placeholders
          * alone so an owner-scoped key cannot rename/delete a catalog it
          * does not own. */
        case object Skip extends PlaceholderAction
    }

    /** `anyOk` is false when the catalog had members and none of them was
      * moved (e.g. all were moved away concurrently): placeholders are then
      * left alone so no empty target catalog is conjured. */
    def placeholderAction(membersEmpty: Boolean, denied: Seq[String], anyOk: Boolean = true): PlaceholderAction =
        if (membersEmpty) PlaceholderAction.CheckPlaceholderScope
        else if (denied.nonEmpty || !anyOk) PlaceholderAction.Skip
        else PlaceholderAction.Proceed

    /** Guard for the per-member write: the member is re-read just before
      * writing, and must still be in the catalog being operated on. A
      * concurrent rename or `set_catalog` may have moved it; it must not be
      * moved again. Throws so `execute` lists it under `failed`. */
    def requireInCatalog(itemName: String, itemCatalog: String, catalog: String): Unit =
        if (itemCatalog != catalog)
            throw new ai.datris.model.DatrisException(
                "no longer in catalog " + catalog +
                    (if (itemCatalog == null || itemCatalog.isEmpty) " (now Uncataloged)" else " (now in " + itemCatalog + ")")
            )

    /** One process-wide lock for every catalog operation (rename, detach,
      * cascade). Held from the member snapshot through the placeholder step
      * so a concurrent operation sees the finished result (and gets 404/207)
      * instead of re-moving the same items. Catalog operations are rare admin
      * actions on a single server instance; a single lock avoids the lock
      * ordering a per-name scheme would need (rename touches two names). */
    private val catalogLock = new java.util.concurrent.locks.ReentrantLock(true)

    def withCatalogLock[T](body: => T): T = {
        catalogLock.lock()
        try body
        finally catalogLock.unlock()
    }

    /** [[withCatalogLock]] waiting at most `waitMs` for the lock: `body` gets
      * true when it runs holding the lock, false when the lock was not
      * obtained in time (or the wait was interrupted) and it runs without
      * it. For a caller that must act even while a catalog operation runs
      * (the recovery agent's tap revert). */
    def withCatalogLockWithin[T](waitMs: Long)(body: Boolean => T): T = {
        val held =
            try catalogLock.tryLock(math.max(0L, waitMs), java.util.concurrent.TimeUnit.MILLISECONDS)
            catch {
                case _: InterruptedException =>
                    Thread.currentThread().interrupt()
                    false
            }
        if (!held) body(false)
        else
            try body(true)
            finally catalogLock.unlock()
    }

    /** `warnings` are follow-up notes per item (name -> message) from a write
      * that succeeded, e.g. a Unity Catalog table Datris could not drop. */
    case class Result(ok: Seq[String], failed: Seq[(String, String)], warnings: Seq[(String, String)] = Nil)

    /** 403 body for a scope denial, in the same shape as CapabilityInterceptor
      * and SecretsAPIController, so clients branching on `errorKind` see a
      * permission boundary rather than a generic error. */
    def capabilityDeniedBody(message: String): String = {
        val o = new com.google.gson.JsonObject
        o.addProperty("error", "capability denied")
        o.addProperty("errorKind", "capability_denied")
        o.addProperty("message", Option(message).getOrElse(""))
        o.toString
    }

    /** Report `names` as failed without attempting them (e.g. cascade skips
      * pipeline deletes when a tap delete in the same catalog failed, so no
      * surviving tap is left pointing at a deleted pipeline). */
    def skipped(names: Seq[String], reason: String): Result = Result(Nil, names.map(_ -> reason))

    /** Apply `write` to every name, continuing past failures. Not
      * transactional: the caller reports `failed` back to the user. */
    def execute(names: Seq[String])(write: String => Unit): Result =
        executeCollecting(names) { n =>
            write(n)
            Nil
        }

    /** Like `execute`, but every string `write` returns becomes a
      * `(name, message)` warning, in order. A throw marks the name failed
      * and keeps any warnings it would have returned out of the result. */
    def executeCollecting(names: Seq[String])(write: String => Seq[String]): Result = {
        val ok = Seq.newBuilder[String]
        val failed = Seq.newBuilder[(String, String)]
        val warnings = Seq.newBuilder[(String, String)]
        names.foreach { n =>
            try {
                val notes = Option(write(n)).getOrElse(Nil)
                ok += n
                notes.foreach(m => warnings += (n -> m))
            } catch {
                case e: Exception =>
                    failed += (n -> Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
            }
        }
        Result(ok.result(), failed.result(), warnings.result())
    }
}
