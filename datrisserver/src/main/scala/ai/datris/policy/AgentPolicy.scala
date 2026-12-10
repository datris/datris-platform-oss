package ai.datris.policy

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.gson.{JsonObject, JsonParser}

import scala.collection.JavaConverters._

/** What the policy says about an agent-initiated action. Ordered: a
  * resource-level override may only move an action to the right. */
sealed abstract class PolicyMode(val name: String, val rank: Int)
object PolicyMode {
    case object Auto extends PolicyMode("auto", 0)
    case object Approve extends PolicyMode("approve", 1)
    case object Deny extends PolicyMode("deny", 2)

    val All: Seq[PolicyMode] = Seq(Auto, Approve, Deny)

    def parse(s: String): Option[PolicyMode] = All.find(_.name == Option(s).map(_.trim.toLowerCase).orNull)

    def stricter(a: PolicyMode, b: PolicyMode): PolicyMode = if (b.rank > a.rank) b else a
}

case class PolicyLimits(pendingTtlHours: Int = 24, maxPendingPerActor: Int = 50)

/** The recovery agent's dial: off (suggestions only, exactly as before),
  * propose (open incidents, diagnose, queue every action for approval),
  * autopilot (actions follow the action matrix). Limits are enforced by the
  * runner's code, never by its prompt. */
case class RecoverySettings(
    mode: String = RecoverySettings.Off,
    maxAiCallsPerIncident: Int = 12,
    maxActionsPerIncident: Int = 3,
    maxRuntimeMinutes: Int = 15,
    maxOpenIncidents: Int = 10,
    cooldownHours: Int = 6,
    // Verification thresholds (incident evidence). Record delta is a
    // percentage; rates are fractions. minDqPassRate None = baseline - 0.01.
    maxRecordDeltaPct: Int = 25,
    allowColumnRemoval: Boolean = false,
    allowTypeChange: Boolean = false,
    minDqPassRate: Option[Double] = None,
    maxNullRateIncrease: Double = 0.10,
    // How a proposed fix is verified: `scratch-first` rehearses the candidate
    // into the scratch destination and judges it before the real run;
    // `real` goes straight to the real run (the pre-scratch behaviour).
    verifyMode: String = RecoverySettings.ScratchFirst,
    // A schema_drift incident is diagnosis-only (one AI diagnosis, resolved
    // as triaged) unless this is on AND the resource's recovery mode is
    // autopilot, in which case a tap script fix may be proposed and run.
    allowSchemaDriftActions: Boolean = false
) {

    /** The thresholds the incident evidence is judged against. */
    def thresholds: ai.datris.incident.Thresholds =
        ai.datris.incident.Thresholds(
            maxRecordDeltaPct = maxRecordDeltaPct.toDouble,
            allowColumnRemoval = allowColumnRemoval,
            allowTypeChange = allowTypeChange,
            minDqPassRate = minDqPassRate,
            maxNullRateIncrease = maxNullRateIncrease
        )
}

object RecoverySettings {
    val Off = "off"
    val Propose = "propose"
    val Autopilot = "autopilot"
    val Modes: Set[String] = Set(Off, Propose, Autopilot)

    val ScratchFirst = "scratch-first"
    val Real = "real"
    val VerifyModes: Set[String] = Set(ScratchFirst, Real)

    private def isDev(label: Option[String]): Boolean = label.exists(_.trim.equalsIgnoreCase("dev"))

    /** The per-field default [[AgentPolicy.fromJson]] uses for threshold
      * fields absent from stored JSON: loose on a `dev` install (50 % rows,
      * column removal and type changes allowed), strict everywhere else —
      * an unlabelled install is treated as production. */
    def thresholdDefaultsFor(label: Option[String]): ai.datris.incident.Thresholds =
        if (isDev(label))
            ai.datris.incident.Thresholds(
                maxRecordDeltaPct = 50.0,
                allowColumnRemoval = true,
                allowTypeChange = true,
                minDqPassRate = None,
                maxNullRateIncrease = 0.10
            )
        else RecoverySettings().thresholds

    /** The recovery block recommended for an install with this environment
      * label: autopilot with loose thresholds on `dev`; propose with the
      * strict defaults on `qa`, `production`, any other label and none.
      * Offered, never applied silently — `mode` still defaults to off. */
    def recommendedFor(label: Option[String]): RecoverySettings = {
        val t = thresholdDefaultsFor(label)
        RecoverySettings(
            mode = if (isDev(label)) Autopilot else Propose,
            maxRecordDeltaPct = t.maxRecordDeltaPct.toInt,
            allowColumnRemoval = t.allowColumnRemoval,
            allowTypeChange = t.allowTypeChange,
            minDqPassRate = t.minDqPassRate,
            maxNullRateIncrease = t.maxNullRateIncrease
        )
    }

    /** The JSON form of a recovery block (the `recovery` object of [[AgentPolicy.toJson]]). */
    def toJson(recovery: RecoverySettings): JsonObject = {
        val r = new JsonObject
        r.addProperty("mode", recovery.mode)
        r.addProperty("maxAiCallsPerIncident", recovery.maxAiCallsPerIncident)
        r.addProperty("maxActionsPerIncident", recovery.maxActionsPerIncident)
        r.addProperty("maxRuntimeMinutes", recovery.maxRuntimeMinutes)
        r.addProperty("maxOpenIncidents", recovery.maxOpenIncidents)
        r.addProperty("cooldownHours", recovery.cooldownHours)
        r.addProperty("maxRecordDeltaPct", recovery.maxRecordDeltaPct)
        r.addProperty("allowColumnRemoval", recovery.allowColumnRemoval)
        r.addProperty("allowTypeChange", recovery.allowTypeChange)
        r.addProperty("allowSchemaDriftActions", recovery.allowSchemaDriftActions)
        recovery.minDqPassRate.foreach(v => r.addProperty("minDqPassRate", v))
        r.addProperty("maxNullRateIncrease", recovery.maxNullRateIncrease)
        r.addProperty("verifyMode", recovery.verifyMode)
        r
    }
}

/** The agent policy: for every `resource:action[:sub]` key the capability
  * layer already classifies, whether an agent-initiated request runs
  * (`auto`), is parked for a human (`approve`), or is refused (`deny`).
  *
  * Keys are matched most-specific first: `pipeline:update:dest-types` →
  * `pipeline:update` → `pipeline:*`. Anything unmatched is `auto`, so an
  * empty policy changes nothing.
  *
  * `overrides` are keyed by the target resource (`pipeline:<name>` /
  * `tap:<name>`) and hold the same action map; an override can only
  * tighten the default for that resource, never loosen it. */
case class AgentPolicy(
    version: Int = 0,
    actions: Map[String, PolicyMode] = Map.empty,
    overrides: Map[String, Map[String, PolicyMode]] = Map.empty,
    limits: PolicyLimits = PolicyLimits(),
    recovery: RecoverySettings = RecoverySettings(),
    /** Per-resource recovery mode, keyed `pipeline:<name>` / `tap:<name>` —
      * the per-resource autopilot toggle. Unlike action overrides this may
      * move in either direction: one tap on autopilot while the environment
      * proposes, or one on propose while the environment is on autopilot. */
    recoveryOverrides: Map[String, String] = Map.empty,
    updatedAt: Option[String] = None,
    updatedBy: Option[String] = None
) {

    def effectiveRecoveryMode(resourceType: String, resourceName: String): String =
        recoveryOverrides.getOrElse(resourceType + ":" + resourceName, recovery.mode)

    def isEmpty: Boolean = actions.isEmpty && overrides.isEmpty

    /** The mode for `actionKey` against a specific resource. */
    def decide(actionKey: String, resourceType: Option[String], resourceName: Option[String]): PolicyMode = {
        val base = AgentPolicy.lookup(actions, actionKey).getOrElse(PolicyMode.Auto)
        val override_ = for {
            t <- resourceType
            n <- resourceName
            m <- overrides.get(t + ":" + n)
            mode <- AgentPolicy.lookup(m, actionKey)
        } yield mode
        override_.map(PolicyMode.stricter(base, _)).getOrElse(base)
    }

    /** The instance-wide mode for `actionKey`, no override consulted. */
    def instanceMode(actionKey: String): PolicyMode = AgentPolicy.lookup(actions, actionKey).getOrElse(PolicyMode.Auto)

    /** The mode the override on `kind:name` alone sets for `actionKey`
      * (most-specific first); None when it sets none. */
    def overrideMode(actionKey: String, kind: String, name: String): Option[PolicyMode] =
        overrides.get(kind + ":" + name).flatMap(AgentPolicy.lookup(_, actionKey))

    /** The strictest mode any stored override of `kind` sets for
      * `actionKey` (each read most-specific first, as [[decide]] reads it);
      * None when no override of that kind sets it. */
    def strictestOverride(actionKey: String, kind: String): Option[PolicyMode] = {
        val prefix = kind + ":"
        val modes = overrides.toSeq.collect { case (k, m) if k.startsWith(prefix) => AgentPolicy.lookup(m, actionKey) }.flatten
        if (modes.isEmpty) None else Some(modes.reduce(PolicyMode.stricter))
    }

    /** Ruling 1: the mode for `actionKey` when the request's target of
      * `kind` cannot be read: the strictest of the instance-wide mode and
      * every stored override of that kind that sets the action. */
    def decideUnreadable(actionKey: String, kind: String): PolicyMode = {
        val base = instanceMode(actionKey)
        strictestOverride(actionKey, kind).map(PolicyMode.stricter(base, _)).getOrElse(base)
    }

    /** Ruling 2: a catalog-wide request whose own action is `actionKey`:
      * the strictest of the instance-wide mode for it and each member's
      * override for what the request does to that member, given as
      * (kind, name, member action). */
    def decideMembers(actionKey: String, members: Seq[(String, String, String)]): PolicyMode =
        members.flatMap { case (k, n, a) => overrideMode(a, k, n) }.foldLeft(instanceMode(actionKey))(PolicyMode.stricter)

    /** Ruling 1, recovery: the strictest (`off` over `propose` over
      * `autopilot`) of the instance recovery mode and every recovery
      * override of `kind`. */
    def strictestRecoveryMode(kind: String): String = {
        val prefix = kind + ":"
        (recovery.mode +: recoveryOverrides.toSeq.collect { case (k, m) if k.startsWith(prefix) => m })
            .reduce(AgentPolicy.stricterRecovery)
    }

    /** Ruling 3: the stored override entries whose action no route of the
      * entry's target kind carries ([[PolicyTargets.applies]]), as
      * (overrideKey, actionKey). They are accepted and never apply. */
    def inertOverrides: Seq[(String, String)] =
        overrides.toSeq.sortBy(_._1).flatMap { case (key, m) =>
            val kind = key.takeWhile(_ != ':')
            m.keys.toSeq.sorted.filterNot(a => PolicyTargets.applies(kind, a)).map(key -> _)
        }

    def toJson: JsonObject = {
        val o = new JsonObject()
        o.addProperty("version", version)
        val a = new JsonObject()
        actions.toSeq.sortBy(_._1).foreach { case (k, v) => a.addProperty(k, v.name) }
        o.add("actions", a)
        val ov = new JsonObject()
        val overrideKeys = (overrides.keySet ++ recoveryOverrides.keySet).toSeq.sorted
        overrideKeys.foreach { res =>
            val inner = new JsonObject()
            overrides.getOrElse(res, Map.empty).toSeq.sortBy(_._1).foreach { case (k, v) => inner.addProperty(k, v.name) }
            recoveryOverrides.get(res).foreach(inner.addProperty("recovery", _))
            ov.add(res, inner)
        }
        o.add("overrides", ov)
        val l = new JsonObject()
        l.addProperty("pendingTtlHours", limits.pendingTtlHours)
        l.addProperty("maxPendingPerActor", limits.maxPendingPerActor)
        o.add("limits", l)
        val r = RecoverySettings.toJson(recovery)
        o.add("recovery", r)
        updatedAt.foreach(o.addProperty("updatedAt", _))
        updatedBy.foreach(o.addProperty("updatedBy", _))
        o
    }
}

object AgentPolicy {

    val Empty: AgentPolicy = AgentPolicy()

    /** The policy in force when none is stored: [[Empty]] with the recovery
      * threshold defaults of this install's environment label, exactly what
      * `fromJson("{}")` yields (mode stays off). */
    def emptyForCurrentLabel: AgentPolicy = {
        val t = RecoverySettings.thresholdDefaultsFor(ai.datris.util.EnvironmentLabel.current)
        Empty.copy(recovery =
            Empty.recovery.copy(
                maxRecordDeltaPct = t.maxRecordDeltaPct.toInt,
                allowColumnRemoval = t.allowColumnRemoval,
                allowTypeChange = t.allowTypeChange,
                minDqPassRate = t.minDqPassRate,
                maxNullRateIncrease = t.maxNullRateIncrease
            )
        )
    }

    /** One-click starting point the UI offers: pause before anything
      * destructive or table-rewriting, refuse secret writes outright. */
    val Recommended: AgentPolicy = AgentPolicy(
        actions = Map(
            "pipeline:delete" -> PolicyMode.Approve,
            "tap:delete" -> PolicyMode.Approve,
            "job:kill" -> PolicyMode.Approve,
            "pipeline:update:dest-types" -> PolicyMode.Approve,
            "pipeline:update:codegen-scripts" -> PolicyMode.Approve,
            "secret:write" -> PolicyMode.Deny,
            "code-repo:write" -> PolicyMode.Deny,
            "config:write" -> PolicyMode.Deny
        )
    )

    /** `pipeline:update:dest-types` → `pipeline:update` → `pipeline:*`. */
    private[policy] def lookup(m: Map[String, PolicyMode], actionKey: String): Option[PolicyMode] = {
        if (m.isEmpty) return None
        val parts = actionKey.split(":").toList
        val candidates = (parts.length to 2 by -1).map(n => parts.take(n).mkString(":")) :+ (parts.head + ":*")
        candidates.iterator.map(m.get).collectFirst { case Some(v) => v }
    }

    private def recoveryRank(mode: String): Int = mode match {
        case RecoverySettings.Off => 2
        case RecoverySettings.Propose => 1
        case _ => 0
    }

    /** The stricter of two recovery modes: `off` over `propose` over `autopilot`. */
    def stricterRecovery(a: String, b: String): String = if (recoveryRank(b) > recoveryRank(a)) b else a

    private val OverrideKey = "^(pipeline|tap):[A-Za-z0-9_.-]{1,128}$".r

    /** Parse + validate. Every action key must be one the capability layer
      * knows (or `resource:*` for a known resource), every mode one of
      * auto/approve/deny, every override key `pipeline:<name>` / `tap:<name>`. */
    def fromJson(json: String): Either[String, AgentPolicy] = {
        val root =
            try {
                val el = JsonParser.parseString(json)
                if (!el.isJsonObject) return Left("policy must be a JSON object")
                el.getAsJsonObject
            } catch {
                case e: Exception => return Left("policy is not valid JSON: " + e.getMessage)
            }
        val errors = List.newBuilder[String]

        def parseActions(obj: JsonObject, where: String): Map[String, PolicyMode] =
            obj.entrySet().asScala.flatMap { e =>
                val key = e.getKey.trim
                if (!PolicyRoutes.isKnownActionKey(key)) {
                    errors += where + ": unknown action '" + key + "'"
                    None
                } else if (!e.getValue.isJsonPrimitive) {
                    errors += where + ": mode for '" + key + "' must be a string"
                    None
                } else PolicyMode.parse(e.getValue.getAsString) match {
                    case Some(mode) => Some(key -> mode)
                    case None =>
                        errors += where + ": mode for '" + key + "' must be auto, approve or deny (was '" + e.getValue.getAsString + "')"
                        None
                }
            }.toMap

        val actions =
            if (!root.has("actions") || root.get("actions").isJsonNull) Map.empty[String, PolicyMode]
            else if (!root.get("actions").isJsonObject) { errors += "actions must be an object"; Map.empty[String, PolicyMode] }
            else parseActions(root.getAsJsonObject("actions"), "actions")

        val recoveryOverridesB = scala.collection.mutable.Map.empty[String, String]

        val overrides =
            if (!root.has("overrides") || root.get("overrides").isJsonNull) Map.empty[String, Map[String, PolicyMode]]
            else if (!root.get("overrides").isJsonObject) { errors += "overrides must be an object"; Map.empty[String, Map[String, PolicyMode]] }
            else root.getAsJsonObject("overrides").entrySet().asScala.flatMap { e =>
                val key = e.getKey.trim
                if (OverrideKey.findFirstIn(key).isEmpty) {
                    errors += "overrides: key '" + key + "' must be pipeline:<name> or tap:<name>"
                    None
                } else if (!e.getValue.isJsonObject) {
                    errors += "overrides: value for '" + key + "' must be an object"
                    None
                } else {
                    // "recovery" is not an action key: it sets the recovery
                    // agent's mode for this one resource. Split it out before
                    // the action-key validation sees it.
                    val obj = e.getValue.getAsJsonObject.deepCopy()
                    if (obj.has("recovery")) {
                        val v = obj.get("recovery")
                        if (!v.isJsonPrimitive || !RecoverySettings.Modes.contains(v.getAsString.trim.toLowerCase))
                            errors += "overrides." + key + ": recovery must be off, propose or autopilot"
                        else recoveryOverridesB += (key -> v.getAsString.trim.toLowerCase)
                        obj.remove("recovery")
                    }
                    Some(key -> parseActions(obj, "overrides." + key))
                }
            }.toMap

        var limits = PolicyLimits()
        if (root.has("limits") && root.get("limits").isJsonObject) {
            val l = root.getAsJsonObject("limits")
            def intField(name: String, default: Int, min: Int, max: Int): Int =
                if (!l.has(name) || l.get(name).isJsonNull) default
                else
                    try {
                        val v = l.get(name).getAsInt
                        if (v < min || v > max) { errors += "limits." + name + " must be between " + min + " and " + max; default }
                        else v
                    } catch {
                        case _: Exception => errors += "limits." + name + " must be an integer"; default
                    }
            limits = PolicyLimits(
                pendingTtlHours = intField("pendingTtlHours", 24, 1, 24 * 30),
                maxPendingPerActor = intField("maxPendingPerActor", 50, 1, 1000)
            )
        }

        // Threshold fields absent from the stored JSON default by environment
        // label; mode still defaults to off on every label.
        val labelDefaults = RecoverySettings.thresholdDefaultsFor(ai.datris.util.EnvironmentLabel.current)
        val r =
            if (root.has("recovery") && root.get("recovery").isJsonObject) root.getAsJsonObject("recovery")
            else new JsonObject
        val recovery = {
            def rInt(name: String, default: Int, min: Int, max: Int): Int =
                if (!r.has(name) || r.get(name).isJsonNull) default
                else
                    try {
                        val v = r.get(name).getAsInt
                        if (v < min || v > max) { errors += "recovery." + name + " must be between " + min + " and " + max; default }
                        else v
                    } catch {
                        case _: Exception => errors += "recovery." + name + " must be an integer"; default
                    }
            def rBool(name: String, default: Boolean): Boolean =
                if (!r.has(name) || r.get(name).isJsonNull) default
                else {
                    val e = r.get(name)
                    if (e.isJsonPrimitive && e.getAsJsonPrimitive.isBoolean) e.getAsBoolean
                    else { errors += "recovery." + name + " must be true or false"; default }
                }
            def rFraction(name: String): Option[Double] =
                if (!r.has(name) || r.get(name).isJsonNull) None
                else
                    try {
                        val v = r.get(name).getAsDouble
                        if (v.isNaN || v < 0.0 || v > 1.0) { errors += "recovery." + name + " must be between 0.0 and 1.0"; None }
                        else Some(v)
                    } catch {
                        case _: Exception => errors += "recovery." + name + " must be a number"; None
                    }
            val mode =
                if (!r.has("mode") || r.get("mode").isJsonNull) RecoverySettings.Off
                else {
                    val m = r.get("mode").getAsString.trim.toLowerCase
                    if (!RecoverySettings.Modes.contains(m)) { errors += "recovery.mode must be off, propose or autopilot"; RecoverySettings.Off }
                    else m
                }
            val verifyMode =
                if (!r.has("verifyMode") || r.get("verifyMode").isJsonNull) RecoverySettings.ScratchFirst
                else {
                    val e = r.get("verifyMode")
                    val m = if (e.isJsonPrimitive) e.getAsString.trim.toLowerCase else ""
                    if (!RecoverySettings.VerifyModes.contains(m)) {
                        errors += "recovery.verifyMode must be scratch-first or real"; RecoverySettings.ScratchFirst
                    } else m
                }
            RecoverySettings(
                mode = mode,
                maxAiCallsPerIncident = rInt("maxAiCallsPerIncident", 12, 1, 100),
                maxActionsPerIncident = rInt("maxActionsPerIncident", 3, 1, 20),
                maxRuntimeMinutes = rInt("maxRuntimeMinutes", 15, 1, 240),
                maxOpenIncidents = rInt("maxOpenIncidents", 10, 1, 100),
                cooldownHours = rInt("cooldownHours", 6, 1, 24 * 14),
                maxRecordDeltaPct = rInt("maxRecordDeltaPct", labelDefaults.maxRecordDeltaPct.toInt, 0, 100),
                allowColumnRemoval = rBool("allowColumnRemoval", labelDefaults.allowColumnRemoval),
                allowTypeChange = rBool("allowTypeChange", labelDefaults.allowTypeChange),
                minDqPassRate = rFraction("minDqPassRate").orElse(labelDefaults.minDqPassRate),
                maxNullRateIncrease = rFraction("maxNullRateIncrease").getOrElse(labelDefaults.maxNullRateIncrease),
                verifyMode = verifyMode,
                allowSchemaDriftActions = rBool("allowSchemaDriftActions", false)
            )
        }

        val version =
            if (root.has("version") && root.get("version").isJsonPrimitive)
                try root.get("version").getAsInt
                catch { case _: Exception => 0 }
            else 0

        val errs = errors.result()
        if (errs.nonEmpty) Left(errs.mkString("; "))
        else Right(AgentPolicy(
            version = version,
            actions = actions,
            overrides = overrides,
            limits = limits,
            recovery = recovery,
            recoveryOverrides = recoveryOverridesB.toMap
        ))
    }
}
