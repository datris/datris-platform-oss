package ai.datris.policy

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.{CapabilityRoutes, RouteCheck}
import ai.datris.model.ResolvedKey
import org.springframework.util.AntPathMatcher

/** Turns a request into the policy action key it is judged by.
  *
  * The vocabulary IS the capability table: an action key is the
  * `resource:action` [[CapabilityRoutes]] already assigns the route, so a
  * policy can only name something the capability layer classifies. The
  * small sub-action table below refines one route where a single
  * capability covers materially different operations — the first is the
  * destination-type migration, which shares `pipeline:update` with an
  * ordinary config save but rewrites a landed table. */
object PolicyRoutes {

    private val matcher = new AntPathMatcher()

    /** (method, path pattern, action key). The parent `resource:action`
      * must still be what CapabilityRoutes returns for the same route. */
    private val subActions: Seq[(String, String, String)] = Seq(
        ("POST", "/api/v1/pipeline/dest-types", "pipeline:update:dest-types"),
        // Replacing the CodeGen script a pipeline runs (regenerate, or restore
        // an earlier version) without changing its definition.
        ("POST", "/api/v1/pipelines/*/codegen-scripts/*/regenerate", "pipeline:update:codegen-scripts"),
        ("POST", "/api/v1/pipelines/*/codegen-scripts/*/versions/*/restore", "pipeline:update:codegen-scripts"),
        // Renaming a pipeline (needs own, as a delete does) without deleting
        // anything: a policy can gate it apart from a real delete.
        ("POST", "/api/v1/pipelines/*/rename", "pipeline:delete:rename"),
        // Ordered enable of a whole catalog (tests, enables and runs every
        // tap in dependency order): one approval for the job, not one per tap.
        ("POST", "/api/v1/catalog/*/enable-ordered", "tap:run:enable-ordered")
    )

    /** Every key a policy may name. */
    val knownActionKeys: Set[String] = CapabilityRoutes.allActionKeys ++ subActions.map(_._3)

    private val knownResources: Set[String] = knownActionKeys.map(_.split(":")(0))

    def isKnownActionKey(key: String): Boolean =
        knownActionKeys.contains(key) || (key.endsWith(":*") && knownResources.contains(key.dropRight(2)))

    /** The action key for a request, or None when the route is skip-class or
      * unmapped (policy never applies there — capability enforcement is the
      * only gate on unmapped routes, as today). */
    def actionKey(method: String, path: String): Option[String] = {
        subActions.find { case (m, p, _) => m.equalsIgnoreCase(method) && matcher.`match`(p, path) } match {
            case Some((_, _, key)) => Some(key)
            case None =>
                CapabilityRoutes.lookup(method, path) match {
                    case RouteCheck.Require(resource, action) => Some(resource + ":" + action)
                    // The primary alternative, when no caller is in hand.
                    case any: RouteCheck.RequireAny => Some(any.primary._1 + ":" + any.primary._2)
                    case _ => None
                }
        }
    }

    /** The action key for a request by `caller`: [[actionKey]] for every
      * route except a [[RouteCheck.RequireAny]] one, which is judged by the
      * capability that admits the caller: the primary when the caller holds
      * it (or there is no caller), otherwise the first other alternative it
      * holds (POST /config/upload by a `pipeline:update`-only key is
      * `pipeline:update`, as generate-schema is). A caller holding none is
      * refused by the capability gate before the policy runs; it gets the
      * primary. Holding is decided as the gate decides it
      * ([[ResolvedKey.matchesResourceAction]]). */
    def actionKey(method: String, path: String, caller: Option[ResolvedKey]): Option[String] =
        if (subActions.exists { case (m, p, _) => m.equalsIgnoreCase(method) && matcher.`match`(p, path) }) actionKey(method, path)
        else
            CapabilityRoutes.lookup(method, path) match {
                case any: RouteCheck.RequireAny =>
                    val chosen = caller match {
                        case Some(rk) if !rk.matchesResourceAction(any.primary._1, any.primary._2) =>
                            any.alternatives.find { case (r, a) => rk.matchesResourceAction(r, a) }.getOrElse(any.primary)
                        case _ => any.primary
                    }
                    Some(chosen._1 + ":" + chosen._2)
                case _ => actionKey(method, path)
            }

    def resourceType(actionKey: String): String = actionKey.split(":")(0)

    /** Actions whose path name is a catalog, not a tap or pipeline: they
      * have no definition version, so a queued approval records none (looking
      * the catalog name up as a tap would make an unrelated tap of the same
      * name's edits mark the approval stale). */
    private val catalogActions: Set[String] = Set("tap:run:enable-ordered")

    def targetsCatalog(actionKey: String): Boolean = catalogActions.contains(actionKey)

    private val ReadActions = Set("read")
    private val ReadResources = Set("query", "search", "metadata", "mcp")

    /** Reads are never policy-gated: pausing a listing for approval is
      * meaningless and capabilities already scope what can be read. Policy
      * management and approval decisions are governed by the hard rules in
      * PolicyActor (agents may never do either), not by the policy itself. */
    def isGateable(actionKey: String): Boolean = {
        val parts = actionKey.split(":")
        val resource = parts(0)
        val action = if (parts.length > 1) parts(1) else ""
        !ReadActions.contains(action) && !ReadResources.contains(resource) &&
        resource != "policy" && resource != "approval"
    }

    /** Sorted list for the UI / GET /policy, grouped by resource. */
    def catalog: Seq[String] = knownActionKeys.filter(isGateable).toSeq.sorted
}
