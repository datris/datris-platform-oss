package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.CapabilityCheck
import ai.datris.model.{DatrisEnvironment, PipelineConfig, TapConfig}
import ai.datris.util.{CatalogFind, PipelineConfigIO, TapConfigIO, UnityCatalogDiscovery, UnityCatalogResults, UcHit}
import ai.datris.ledger.{AccessLedgerCall, AccessLedgerRoutes, ResolvedAccess}
import com.google.common.base.Throwables
import com.google.gson.Gson
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.{Logger, LoggerFactory}
import org.springframework.http.{HttpStatus, MediaType, ResponseEntity}
import org.springframework.web.bind.annotation._

/** Dataset discovery (`find_data`): rank the pipelines this caller may read by
  * relevance to a query and return location, freshness, provenance handles and
  * a pre-filled `howToQuery` hint. Discovery only — nothing is executed on the
  * caller's behalf; the query call is the agent's own, under its own
  * capabilities. */
@RestController
@RequestMapping(Array("/api/v1/catalog"))
class CatalogFindAPIController {
    private val logger: Logger = LoggerFactory.getLogger(classOf[CatalogFindAPIController])
    private val gson = new Gson()

    @GetMapping(path = Array("/find"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def find(
        @RequestParam(name = "query") query: String,
        @RequestParam(name = "limit", required = false) limit: java.lang.Integer,
        @RequestParam(name = "ai", required = false) ai: java.lang.Boolean,
        @RequestParam(name = "includeUnityCatalog", required = false) includeUnityCatalog: java.lang.Boolean,
        request: HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            if (query == null || query.trim.isEmpty)
                return ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String]("{\"error\":\"query is required\"}")

            val env = DatrisEnvironment.current
            val pipelines =
                try PipelineConfigIO.readAll(env.pipelineTableName)
                catch { case _: Exception => Nil }
            val taps =
                try TapConfigIO.readAll(env.tapTableName)
                catch { case _: Exception => Nil }

            // Per-item capability filter: a hit is visible only when the key
            // could read that pipeline (catalog/owner scopes included).
            val visible = pipelines.filter(p => p != null && CapabilityCheck.grants(request, "pipeline", "read", scopeContext(p)))

            val unityCatalog = CatalogFindAPIController.unityCatalogSearch(
                request,
                includeUnityCatalog != null && includeUnityCatalog.booleanValue(),
                () => searchUnityCatalog(query.trim, pipelines, request)
            )

            // Access ledger: one discovery record listing each returned
            // Datris hit's datasets; rowCount is the hit count.
            val result = AccessLedgerCall.read(request, ResolvedAccess(AccessLedgerRoutes.Discovery, Nil))((_, r: com.google.gson.JsonObject) =>
                AccessLedgerRoutes.find(r, pipelines)
            ) {
                CatalogFind.find(
                    query.trim,
                    if (limit != null) limit.intValue() else CatalogFind.DefaultLimit,
                    ai != null && ai.booleanValue(),
                    visible,
                    taps.filter(t => t != null && CapabilityCheck.grants(request, "tap", "read", tapScopeContext(t))),
                    unityCatalog,
                    CatalogFindAPIController.recordsShown(request, pipelines, visible)
                )
            }
            new ResponseEntity[String](gson.toJson(result), HttpStatus.OK)
        } catch {
            case e: Exception =>
                logger.error("Error in catalog find: " + Throwables.getStackTraceAsString(e))
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body[String]("{\"error\":\"" + Option(e.getMessage).getOrElse("").replace("\"", "'") + "\"}")
        }
    }

    /** Federated Unity Catalog search over every Databricks Platform secret
      * this caller could read. Each secret is independent: an unresolvable
      * warehouse or a connection/SQL failure lands in `skipped` with the
      * reason — never an error for the whole call. */
    private def searchUnityCatalog(query: String, pipelines: List[PipelineConfig], request: HttpServletRequest): UnityCatalogResults = {
        val secrets =
            try UnityCatalogAPIController.visibleDatabricksSecrets(request)
            catch {
                case e: Exception =>
                    logger.warn("find_data: could not list Platform secrets for Unity Catalog search: " + e.getMessage)
                    Nil
            }
        val tokens = CatalogFind.tokenize(query)
        val searched = List.newBuilder[String]
        val skipped = List.newBuilder[(String, String)]
        val hits = List.newBuilder[UcHit]
        val timeoutSeconds = UnityCatalogDiscovery.searchTimeoutSeconds
        secrets.foreach { case (name, fields) =>
            UnityCatalogDiscovery.resolveWarehouse(name, fields, None, pipelines) match {
                case Left(reason) => skipped += (name -> reason)
                case Right(warehouse) =>
                    // Per-secret deadline: a slow (e.g. cold classic) warehouse
                    // is skipped instead of holding the whole call.
                    try {
                        UnityCatalogDiscovery.withDeadline(timeoutSeconds)(UnityCatalogDiscovery.search(name, warehouse, tokens, CatalogFind.MaxLimit)) match {
                            case Right(found) =>
                                hits ++= found
                                searched += name
                            case Left(reason) =>
                                logger.info("find_data: Unity Catalog search skipped for secret '" + name + "': " + reason)
                                skipped += (name -> reason)
                        }
                    } catch {
                        case e: Exception =>
                            val reason = UnityCatalogDiscovery.translateWarehouseError(e)._2
                            logger.info("find_data: Unity Catalog search skipped for secret '" + name + "': " + reason)
                            skipped += (name -> reason)
                    }
            }
        }
        UnityCatalogResults(searched.result(), skipped.result(), hits.result())
    }

    private def scopeContext(p: PipelineConfig): Map[String, String] = {
        var ctx = Map.empty[String, String]
        if (p.catalog != null && p.catalog.nonEmpty) ctx += ("catalog" -> p.catalog)
        if (p.createdByKeyLabel != null && p.createdByKeyLabel.nonEmpty) ctx += ("owner" -> p.createdByKeyLabel)
        ctx
    }

    private def tapScopeContext(t: TapConfig): Map[String, String] = {
        var ctx = Map.empty[String, String]
        if (t.catalog != null && t.catalog.nonEmpty) ctx += ("catalog" -> t.catalog)
        if (t.createdByKeyLabel != null && t.createdByKeyLabel.nonEmpty) ctx += ("owner" -> t.createdByKeyLabel)
        ctx
    }
}

object CatalogFindAPIController {

    /** What `includeUnityCatalog` yields for this caller. Not requested: None
      * (the Datris-only shape). Requested by a caller limited to a catalog or
      * to what it created ([[CapabilityCheck.isLimited]]): the metastore-wide
      * search is skipped (Unity Catalog tables carry no Datris catalog, and
      * browse is refused to the same callers; plans/stories/scoped-key-read-routes.md,
      * Part C) and the answer is the one a caller with no readable Databricks
      * secret gets (nothing searched, nothing skipped, no hits), so it
      * reveals nothing; `search` is never called, so no secret is read and no
      * warehouse is contacted. Everyone else: `search()` as today. */
    def unityCatalogSearch(request: HttpServletRequest, requested: Boolean, search: () => UnityCatalogResults): Option[UnityCatalogResults] =
        if (!requested) None
        else if (CapabilityCheck.isLimited(request)) Some(UnityCatalogResults(Nil, Nil, Nil))
        else Some(search())

    /** GET /catalog/find for a limited caller ([[CapabilityCheck.isLimited]]:
      * a restricted session, or a catalog- / owner-scoped API key): whether a
      * hit's stored runs (freshness, provenance run id, location evidence) are
      * shown, by [[ai.datris.util.PipelineAliases.recordShown]] with
      * `visible` (the pipelines the caller can read) as what it can see: a
      * name reused after a hidden pipeline's rename reads as if it had no
      * runs. Null (shown, no extra work) for everyone else. */
    def recordsShown(request: HttpServletRequest, pipelines: Seq[PipelineConfig], visible: Seq[PipelineConfig]): String => Boolean =
        if (!CapabilityCheck.isLimited(request)) null
        else {
            val all = Option(pipelines).getOrElse(Nil).filter(_ != null)
            val seen = Option(visible).getOrElse(Nil).filter(_ != null).map(_.name).toSet
            name => ai.datris.util.PipelineAliases.recordShown(name, all, c => seen.contains(c.name))
        }
}
