package ai.datris.auth

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{Capability, ResolvedKey, User}
import ai.datris.util.APIKeyValidator
import ai.datris.util.InMemoryUserDb.grants
import org.scalatest.funsuite.AnyFunSuite

class MCPToolRoutesSpec extends AnyFunSuite {

    private def key(caps: String*): ResolvedKey =
        ResolvedKey(None, "test-key", Capability.parseList(caps), isLegacyFullAccess = false)

    private val legacyKey =
        ResolvedKey(None, "legacy", Seq(Capability.FullAccess), isLegacyFullAccess = true)

    // Mirrors the rag-builder template in KeysAPIController — if the template
    // changes, this test states what the MCP catalog consequences are.
    private val ragBuilder = key(
        "pipeline:create",
        "pipeline:read",
        "pipeline:run:owner=self",
        "tap:create",
        "tap:read",
        "tap:run:owner=self",
        "document:upload",
        "search:vector",
        "secret:read:_type=tap",
        "secret:write:_type=tap",
        "job:read"
    )

    test("catalog has one row per MCP tool, no duplicates") {
        assert(
            MCPToolRoutes.allToolNames.size == 91
        ) // +propose_pipeline_schema (assistant-preview-confirm-schema.md), +list_data_access (access-ledger-api-mcp-ui.md)
        assert(MCPToolRoutes.allToolNames.distinct.size == MCPToolRoutes.allToolNames.size)
    }

    // Story: Incident evidence model (plans/stories/self-healing-1-evidence-model.md),
    // Acceptance bullet 6. A read-only incident tool: visible with incident:read,
    // hidden from a tap:read-only key, mapped to GET /api/v1/incidents/{id}/evidence.
    test("get_incident_evidence is an incident:read tool mapped to GET /api/v1/incidents/{id}/evidence") {
        assert(
            MCPToolRoutes.tools.toMap.get("get_incident_evidence") ==
                Some(MCPToolRoutes.Mapped("GET", "/api/v1/incidents/example/evidence"))
        )
        assert(CapabilityRoutes.lookup("GET", "/api/v1/incidents/inc_x/evidence") == RouteCheck.Require("incident", "read"))
        assert(MCPToolRoutes.allowedTools(key("incident:read")).contains("get_incident_evidence"))
        assert(!MCPToolRoutes.allowedTools(key("tap:read")).contains("get_incident_evidence"))
        assert(MCPToolRoutes.allowedTools(legacyKey).contains("get_incident_evidence"))
        // The neighbouring tool is untouched.
        assert(MCPToolRoutes.tools.toMap.get("get_incident") == Some(MCPToolRoutes.Mapped("GET", "/api/v1/incidents/example")))
    }

    // Story: Catalog backup and restore (plans/stories/catalog-backup-restore.md).
    // export is a pipeline read, restore a pipeline create; both fail closed for
    // keys without the mapped capability.
    test("export_catalog and restore_catalog are mapped to the catalog export/restore routes") {
        val tools = MCPToolRoutes.tools.toMap
        assert(tools.get("export_catalog") == Some(MCPToolRoutes.Mapped("GET", "/api/v1/catalog/example/export")))
        assert(tools.get("restore_catalog") == Some(MCPToolRoutes.Mapped("POST", "/api/v1/catalog/example/restore")))
        assert(CapabilityRoutes.lookup("GET", "/api/v1/catalog/sales/export") == RouteCheck.Require("pipeline", "read"))
        assert(CapabilityRoutes.lookup("POST", "/api/v1/catalog/sales/restore") == RouteCheck.Require("pipeline", "create"))
        assert(MCPToolRoutes.allowedTools(key("pipeline:read")).contains("export_catalog"))
        assert(!MCPToolRoutes.allowedTools(key("pipeline:read")).contains("restore_catalog"))
        assert(MCPToolRoutes.allowedTools(key("pipeline:create")).contains("restore_catalog"))
        assert(!MCPToolRoutes.allowedTools(key("job:read")).contains("export_catalog"))
        assert(MCPToolRoutes.allowedTools(legacyKey).contains("export_catalog"))
        assert(MCPToolRoutes.allowedTools(legacyKey).contains("restore_catalog"))
    }

    // Story: Tap dependencies (plans/stories/tap-dependency-order.md). The
    // enable order is a read-only tap read: visible to scoped keys only with
    // tap:read, mapped to GET /api/v1/catalog/{name}/enable-order.
    test("catalog_enable_order is a tap:read tool mapped to GET /api/v1/catalog/{name}/enable-order") {
        assert(
            MCPToolRoutes.tools.toMap.get("catalog_enable_order") ==
                Some(MCPToolRoutes.Mapped("GET", "/api/v1/catalog/example/enable-order"))
        )
        assert(CapabilityRoutes.lookup("GET", "/api/v1/catalog/sales/enable-order") == RouteCheck.Require("tap", "read"))
        assert(MCPToolRoutes.allowedTools(key("tap:read")).contains("catalog_enable_order"))
        assert(!MCPToolRoutes.allowedTools(key("pipeline:read")).contains("catalog_enable_order"))
        assert(!MCPToolRoutes.allowedTools(key("job:read")).contains("catalog_enable_order"))
        assert(MCPToolRoutes.allowedTools(legacyKey).contains("catalog_enable_order"))
        // The export route next to it is untouched.
        assert(CapabilityRoutes.lookup("GET", "/api/v1/catalog/sales/export") == RouteCheck.Require("pipeline", "read"))
    }

    // Story: Enable a catalog's taps in dependency order
    // (plans/stories/tap-dependency-order-enable.md). One mutating tool that
    // starts the job (tap:run); progress is read through catalog_enable_order;
    // there is no MCP cancel tool (cancel is REST + UI only).
    test("enable_catalog_ordered is a tap:run tool mapped to POST /api/v1/catalog/{name}/enable-ordered") {
        assert(
            MCPToolRoutes.tools.toMap.get("enable_catalog_ordered") ==
                Some(MCPToolRoutes.Mapped("POST", "/api/v1/catalog/example/enable-ordered"))
        )
        assert(CapabilityRoutes.lookup("POST", "/api/v1/catalog/sales/enable-ordered") == RouteCheck.Require("tap", "run"))
        assert(MCPToolRoutes.allowedTools(key("tap:run")).contains("enable_catalog_ordered"))
        assert(MCPToolRoutes.allowedTools(key("tap:run:owner=self")).contains("enable_catalog_ordered"))
        assert(!MCPToolRoutes.allowedTools(key("tap:read")).contains("enable_catalog_ordered"))
        assert(!MCPToolRoutes.allowedTools(key("pipeline:create")).contains("enable_catalog_ordered"))
        assert(MCPToolRoutes.allowedTools(legacyKey).contains("enable_catalog_ordered"))
        assert(!MCPToolRoutes.tools.exists { case (_, m) => m == MCPToolRoutes.Mapped("DELETE", "/api/v1/catalog/example/enable-ordered") })
    }

    test("discovery + provenance routes are capability-mapped as metadata reads") {
        assert(CapabilityRoutes.lookup("GET", "/api/v1/provenance") == RouteCheck.Require("metadata", "read"))
        assert(CapabilityRoutes.lookup("GET", "/api/v1/lineage") == RouteCheck.Require("metadata", "read"))
        assert(CapabilityRoutes.lookup("GET", "/api/v1/lineage/pipeline/example") == RouteCheck.Require("metadata", "read"))
        assert(CapabilityRoutes.lookup("GET", "/api/v1/catalog/find") == RouteCheck.Require("metadata", "read"))
        // Story: Unity Catalog 2: discovery (plans/stories/unity-catalog-2-discovery.md).
        assert(CapabilityRoutes.lookup("GET", "/api/v1/unity-catalog/browse") == RouteCheck.Require("metadata", "read"))
    }

    // Story: Unity Catalog 2: discovery. browse_unity_catalog is a metadata read,
    // mapped like find_data, and hidden from keys without metadata:read (fail-closed).
    test("browse_unity_catalog is a metadata:read tool mapped to GET /api/v1/unity-catalog/browse") {
        assert(MCPToolRoutes.tools.toMap.get("browse_unity_catalog") == Some(MCPToolRoutes.Mapped("GET", "/api/v1/unity-catalog/browse")))
        assert(MCPToolRoutes.allowedTools(key("metadata:read")).contains("browse_unity_catalog"))
        assert(!MCPToolRoutes.allowedTools(key("secret:read")).contains("browse_unity_catalog"))
        assert(!MCPToolRoutes.allowedTools(key("pipeline:read")).contains("browse_unity_catalog"))
        assert(MCPToolRoutes.allowedTools(legacyKey).contains("browse_unity_catalog"))
    }

    test("doctor route is capability-mapped as config:read, not public") {
        assert(CapabilityRoutes.lookup("GET", "/api/v1/doctor") == RouteCheck.Require("config", "read"))
        assert(MCPToolRoutes.allowedTools(key("config:read")).contains("run_doctor"))
        assert(!MCPToolRoutes.allowedTools(ragBuilder).contains("run_doctor"))
    }

    // Story: Scratch results over MCP and the CLI (plans/stories/scratch-mcp-cli-prompts.md).
    // get_pipeline_result is a job read, classified exactly like get_pipeline_status.
    // Story: Field protection 3 (plans/stories/field-protection-3-classifier.md).
    test("suggest_field_protection is a pipeline:read tool mapped to POST /api/v1/pipeline/protect/suggest") {
        assert(
            MCPToolRoutes.tools.toMap.get("suggest_field_protection") == Some(MCPToolRoutes.Mapped("POST", "/api/v1/pipeline/protect/suggest"))
        )
        assert(CapabilityRoutes.lookup("POST", "/api/v1/pipeline/protect/suggest") == RouteCheck.Require("pipeline", "read"))
        assert(MCPToolRoutes.allowedTools(key("pipeline:read")).contains("suggest_field_protection"))
        assert(!MCPToolRoutes.allowedTools(key("job:read")).contains("suggest_field_protection"))
    }

    // Story: Assistant preview-and-confirm schema (plans/stories/assistant-preview-confirm-schema.md).
    // Primary route is the capped test run; the secondary propose-schema call is a pipeline read.
    test("propose_pipeline_schema is mapped to the test run; propose-schema is a pipeline:read route") {
        assert(MCPToolRoutes.tools.toMap.get("propose_pipeline_schema") == Some(MCPToolRoutes.Mapped("POST", "/api/v1/tap/run")))
        assert(CapabilityRoutes.lookup("POST", "/api/v1/pipeline/propose-schema") == RouteCheck.Require("pipeline", "read"))
        assert(MCPToolRoutes.allowedTools(key("tap:run")).contains("propose_pipeline_schema"))
        assert(!MCPToolRoutes.allowedTools(key("pipeline:read")).contains("propose_pipeline_schema"))
    }

    test("get_pipeline_result is a job:read tool mapped to GET /api/v1/pipeline/result") {
        assert(MCPToolRoutes.tools.toMap.get("get_pipeline_result") == Some(MCPToolRoutes.Mapped("GET", "/api/v1/pipeline/result")))
        assert(CapabilityRoutes.lookup("GET", "/api/v1/pipeline/result") == RouteCheck.Require("job", "read"))
        assert(MCPToolRoutes.allowedTools(key("job:read")).contains("get_pipeline_result"))
        assert(MCPToolRoutes.allowedTools(ragBuilder).contains("get_pipeline_result"))
        assert(!MCPToolRoutes.allowedTools(key("nonexistent:nothing")).contains("get_pipeline_result"))
        assert(!MCPToolRoutes.allowedTools(key("pipeline:read")).contains("get_pipeline_result"))
    }

    // Story: Catalog rename and delete (plans/stories/catalog-ops-server-mcp.md).
    test("rename_catalog and delete_catalog are mapped to the catalog PUT/DELETE routes, not Unmapped") {
        val rows = MCPToolRoutes.tools.toMap
        assert(rows.get("rename_catalog") == Some(MCPToolRoutes.Mapped("PUT", "/api/v1/catalog/example")))
        assert(rows.get("delete_catalog") == Some(MCPToolRoutes.Mapped("DELETE", "/api/v1/catalog/example")))
        assert(CapabilityRoutes.lookup("PUT", "/api/v1/catalog/example") == RouteCheck.Require("pipeline", "update"))
        assert(CapabilityRoutes.lookup("DELETE", "/api/v1/catalog/example") == RouteCheck.Require("pipeline", "delete"))
        // The existing discovery read is untouched.
        assert(CapabilityRoutes.lookup("GET", "/api/v1/catalog/find") == RouteCheck.Require("metadata", "read"))
    }

    test("catalog tools are visible only with the mapped capability (fail-closed)") {
        assert(MCPToolRoutes.allowedTools(key("pipeline:update")).contains("rename_catalog"))
        assert(!MCPToolRoutes.allowedTools(key("pipeline:update")).contains("delete_catalog"))
        assert(MCPToolRoutes.allowedTools(key("pipeline:delete")).contains("delete_catalog"))
        assert(!MCPToolRoutes.allowedTools(key("pipeline:read")).contains("rename_catalog"))
        assert(!MCPToolRoutes.allowedTools(ragBuilder).contains("rename_catalog"))
        assert(!MCPToolRoutes.allowedTools(ragBuilder).contains("delete_catalog"))
        assert(Set("rename_catalog", "delete_catalog").subsetOf(MCPToolRoutes.allowedTools(legacyKey).toSet))
    }

    test("drift guard: every Mapped row resolves in CapabilityRoutes") {
        val unmapped = MCPToolRoutes.tools.collect {
            case (name, MCPToolRoutes.Mapped(method, path))
                if CapabilityRoutes.lookup(method, path) == RouteCheck.Unmapped =>
                s"$name -> $method $path"
        }
        assert(unmapped.isEmpty, s"tools mapped to routes CapabilityRoutes does not know: $unmapped")
    }

    test("tap sync state routes are capability-mapped (was a live unmapped hole)") {
        assert(CapabilityRoutes.lookup("GET", "/api/v1/tap/state") == RouteCheck.Require("tap", "read"))
        assert(CapabilityRoutes.lookup("POST", "/api/v1/tap/state") == RouteCheck.Require("tap", "update"))
        assert(CapabilityRoutes.lookup("DELETE", "/api/v1/tap/state") == RouteCheck.Require("tap", "update"))
    }

    test("the mcp/tools endpoint itself is skip-class") {
        assert(CapabilityRoutes.lookup("GET", "/api/v1/mcp/tools") == RouteCheck.Skip)
    }

    // plans/stories/chat-endpoints-caller-identity.md: every chat route is classified alike.
    test("the search chat route is skip-class like its sibling chat routes") {
        assert(CapabilityRoutes.lookup("POST", "/api/v1/search-chat/chat") == RouteCheck.Skip)
        Seq("/api/v1/ops-chat/chat", "/api/v1/assistant/chat", "/api/v1/catalog-chat/chat", "/api/v1/config-chat/chat").foreach { p =>
            assert(CapabilityRoutes.lookup("POST", p) == RouteCheck.Skip, p)
        }
    }

    test("legacy full-access key sees the entire catalog") {
        assert(MCPToolRoutes.allowedTools(legacyKey) == MCPToolRoutes.allToolNames)
    }

    test("rag-builder sees its workflow and never the destructive tools") {
        val allowed = MCPToolRoutes.allowedTools(ragBuilder).toSet

        // The canonical workflow: list secrets → create tap secret →
        // create tap → test → run → poll.
        val expected = Seq(
            "list_pipelines",
            "get_pipeline",
            "create_pipeline",
            "upload_data",
            "list_taps",
            "get_tap",
            "create_tap",
            "update_tap",
            "run_tap",
            "test_tap",
            "get_tap_ledger",
            "get_tap_state",
            "get_tap_logs",
            "list_tap_secrets",
            "get_tap_secret_fields",
            "create_tap_secret",
            "delete_tap_secret",
            "update_secret",
            "search_qdrant",
            "search_pgvector",
            "get_pipeline_status",
            "get_pipeline_result",
            "get_job_status",
            "wait_seconds",
            "get_version",
            "check_service_health"
        )
        val missing = expected.filterNot(allowed.contains)
        assert(missing.isEmpty, s"rag-builder should see: $missing")

        // Invisible: no delete/update/kill grants, no query/metadata/config.
        val forbidden = Seq(
            "delete_pipeline",
            "delete_tap",
            "kill_job",
            "set_tap_state",
            "restore_tap_version",
            "restore_pipeline_version",
            "query_postgres",
            "query_mongodb",
            "query_natural",
            "ai_answer",
            "list_postgres_databases",
            "list_mongodb_databases",
            "profile_data",
            "upload_config"
        )
        val leaked = forbidden.filter(allowed.contains)
        assert(leaked.isEmpty, s"rag-builder must not see: $leaked")
    }

    test("scope suffixes do not hide tools — scoped grants match on resource:action") {
        // tap:run:owner=self must still surface run_tap; owner is call-time.
        assert(MCPToolRoutes.allowedTools(key("tap:run:owner=self")).contains("run_tap"))
        assert(MCPToolRoutes.allowedTools(key("secret:write:_type=tap")).contains("update_secret"))
    }

    test("read-only-shaped key gets reads plus local tools, nothing mutating") {
        val readOnly = key(
            "pipeline:read",
            "tap:read",
            "job:read",
            "metadata:read",
            "config:read",
            "query:postgres",
            "query:mongodb",
            "search:vector"
        )
        val allowed = MCPToolRoutes.allowedTools(readOnly).toSet
        assert(allowed.contains("list_pipelines"))
        assert(allowed.contains("query_postgres"))
        assert(allowed.contains("list_postgres_databases"))
        assert(allowed.contains("wait_seconds"))
        // No secret capabilities at all → every secret tool hidden.
        assert(!allowed.exists(_.contains("secret")))
        Seq("create_pipeline", "delete_pipeline", "run_tap", "kill_job", "set_tap_state", "upload_config")
            .foreach(t => assert(!allowed.contains(t), s"read-only must not see $t"))
    }

    test("a key with no capabilities still sees the local tools") {
        val none = key("nonexistent:nothing")
        assert(MCPToolRoutes.allowedTools(none) == Seq("get_version", "check_service_health", "wait_seconds"))
    }

    // Story: Field protection 5 (plans/stories/field-protection-5-encrypt-reveal.md).
    // Calls CapabilityRoutes.lookup, MCPToolRoutes.tools / allowedTools only.
    test("POST /api/v1/protect/reveal requires protect:reveal") {
        assert(CapabilityRoutes.lookup("POST", "/api/v1/protect/reveal") == RouteCheck.Require("protect", "reveal"))
        // Reveal is REST only: no MCP tool maps to it, so no agent key ever sees one.
        assert(!MCPToolRoutes.tools.exists { case (_, m) => m == MCPToolRoutes.Mapped("POST", "/api/v1/protect/reveal") })
        assert(!MCPToolRoutes.allToolNames.exists(_.toLowerCase.contains("reveal")))
        assert(!ragBuilder.matchesResourceAction("protect", "reveal"), "the rag-builder template does not carry reveal")
        assert(key("protect:reveal").matchesResourceAction("protect", "reveal"))
    }

    test("POST /api/v1/protect/keys/rotate requires protect:admin") {
        assert(CapabilityRoutes.lookup("POST", "/api/v1/protect/keys/rotate") == RouteCheck.Require("protect", "admin"))
        assert(!MCPToolRoutes.tools.exists { case (_, m) => m == MCPToolRoutes.Mapped("POST", "/api/v1/protect/keys/rotate") })
        // reveal does not imply admin, and the reverse.
        assert(!key("protect:reveal").matchesResourceAction("protect", "admin"))
        assert(!key("protect:admin").matchesResourceAction("protect", "reveal"))
    }

    // Story: Field protection 10 (plans/stories/field-protection-10-safe-harbor-preset-server.md).
    // Stateless proposal from field names; reads nothing sensitive. The MCP
    // tool is story 11, so only the REST route is pinned here.
    test("POST /api/v1/pipeline/protect/preset requires pipeline:read") {
        assert(CapabilityRoutes.lookup("POST", "/api/v1/pipeline/protect/preset") == RouteCheck.Require("pipeline", "read"))
        assert(key("pipeline:read").matchesResourceAction("pipeline", "read"))
        assert(!key("job:read").matchesResourceAction("pipeline", "read"))
    }

    // Story: Version history for stored CodeGen scripts
    // (plans/stories/self-healing-5a-script-versions.md), Acceptance bullet 4.
    test("script version tools map to the codegen-scripts versions routes; restore needs pipeline:update") {
        val tools = MCPToolRoutes.tools.toMap
        val base = "/api/v1/pipelines/example/codegen-scripts/transformation/versions"
        assert(tools.get("list_script_versions") == Some(MCPToolRoutes.Mapped("GET", base)))
        assert(tools.get("get_script_version") == Some(MCPToolRoutes.Mapped("GET", base + "/1")))
        assert(tools.get("diff_script_versions") == Some(MCPToolRoutes.Mapped("GET", base + "/2/diff")))
        assert(tools.get("restore_script_version") == Some(MCPToolRoutes.Mapped("POST", base + "/1/restore")))

        val reader = MCPToolRoutes.allowedTools(key("pipeline:read")).toSet
        Seq("list_script_versions", "get_script_version", "diff_script_versions").foreach(t => assert(reader.contains(t), t))
        assert(!reader.contains("restore_script_version"))
        assert(MCPToolRoutes.allowedTools(key("pipeline:update")).contains("restore_script_version"))
        assert(!MCPToolRoutes.allowedTools(ragBuilder).contains("restore_script_version"), "rag-builder has no pipeline:update")
        assert(MCPToolRoutes.allowedTools(legacyKey).contains("restore_script_version"))
        // The pipeline-definition restore next to it is untouched.
        assert(tools.get("restore_pipeline_version") == Some(MCPToolRoutes.Mapped("POST", "/api/v1/pipeline/version/restore")))
    }

    // Story: Catalog-scoped user access, part 3
    // (plans/stories/catalog-scoped-user-access-metadata-read.md), Acceptance bullet 5.
    test(
        "metadata listing tools and browse_unity_catalog are hidden from a restricted session but find_data, get_lineage, get_provenance and profile_data stay"
    ) {
        val listing = Seq(
            "list_postgres_databases",
            "list_postgres_schemas",
            "list_postgres_tables",
            "list_postgres_columns",
            "list_mongodb_databases",
            "list_mongodb_collections",
            "list_qdrant_collections",
            "list_weaviate_classes",
            "list_milvus_collections",
            "list_chroma_collections",
            "list_pgvector_collections",
            "browse_unity_catalog"
        )
        val kept = Seq("find_data", "get_lineage", "get_provenance", "profile_data")
        val bob = APIKeyValidator.resolveFromSession(
            User("bob", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))
        )
        assert(bob.restrictedSession)
        val seen = MCPToolRoutes.allowedTools(bob)
        listing.foreach(t => assert(!seen.contains(t), s"$t must be hidden from a restricted session"))
        kept.foreach(t => assert(seen.contains(t), s"$t must stay visible to a restricted session"))

        // Unrestricted sessions are unchanged.
        val ed = APIKeyValidator.resolveFromSession(User("ed", "h", User.RoleEditor, null, null, null))
        val edSeen = MCPToolRoutes.allowedTools(ed)
        (listing ++ kept).foreach(t => assert(edSeen.contains(t), s"unrestricted editor sees $t"))
        // A catalog-scoped API key holding metadata:read is held like the session (scoped-key-read-routes, Part C).
        val metaKey = key("metadata:read", "pipeline:read:catalog=Sales")
        val keySeen = MCPToolRoutes.allowedTools(metaKey)
        listing.foreach(t => assert(!keySeen.contains(t), s"$t must be hidden from a catalog-scoped API key"))
        kept.foreach(t => assert(keySeen.contains(t), s"catalog-scoped API key sees $t"))
    }

    // Story: Pipeline editor: uploading a validation schema file works for the
    // people who may edit the pipeline (plans/stories/editor-schema-file-upload.md).
    // Lead ruling A: POST /api/v1/config/upload is RequireAny(config:write,
    // pipeline:update), config:write first (the primary). Ruling D: the
    // upload_config tool follows the gate.
    test("upload_config is visible to a key holding config:write or pipeline:update, and hidden from one holding neither") {
        assert(
            CapabilityRoutes.lookup("POST", "/api/v1/config/upload") ==
                RouteCheck.RequireAny(Seq(("config", "write"), ("pipeline", "update")))
        )
        Seq(
            key("config:write"),
            key("pipeline:update"),
            key("pipeline:read", "pipeline:update"),
            key("pipeline:read:catalog=Sales", "pipeline:update:catalog=Sales"),
            key("pipeline:read:owner=self", "pipeline:update:owner=self"),
            key("config:write", "pipeline:update")
        ).foreach(k => assert(MCPToolRoutes.allowedTools(k).contains("upload_config"), k.capabilities.map(_.raw)))
        Seq(
            key("pipeline:read"),
            key("pipeline:read", "pipeline:create", "metadata:read", "config:read"),
            key("config:read"),
            ragBuilder
        ).foreach(k => assert(!MCPToolRoutes.allowedTools(k).contains("upload_config"), k.capabilities.map(_.raw)))
        assert(MCPToolRoutes.allowedTools(legacyKey).contains("upload_config"))
    }

    // Story: Data access ledger 4 (plans/stories/access-ledger-api-mcp-ui.md),
    // Decision 5 and owner ruling 2026-12-14 on Decision 3: list_data_access
    // relays GET /api/v1/access-ledger (access-ledger:read); every caller the
    // gate refuses (no capability, or limited to a catalog or to what it
    // created, or a restricted user) does not see it.
    test("list_data_access is visible to a key holding access-ledger:read, hidden from a limited key and from a key without it") {
        assert(MCPToolRoutes.tools.toMap.get("list_data_access") == Some(MCPToolRoutes.Mapped("GET", "/api/v1/access-ledger")))
        assert(CapabilityRoutes.lookup("GET", "/api/v1/access-ledger") == RouteCheck.Require("access-ledger", "read"))

        def stored(label: String, raw: String*): ResolvedKey = {
            val (kept, inert) = CapabilityScopes.partition(Capability.parseList(raw))
            ResolvedKey(None, label, kept, isLegacyFullAccess = false, inertCapabilities = inert)
        }
        // visible
        Seq(
            key("access-ledger:read"),
            key("access-ledger:read", "pipeline:read"),
            stored("star-agent", "*:*"),
            legacyKey,
            APIKeyValidator.resolveFromSession(User("rhea", "h", User.RoleAdmin, null, null, null))
        ).foreach(k => assert(MCPToolRoutes.allowedTools(k).contains("list_data_access"), k.label))
        // hidden: no capability
        Seq(
            key("audit:read"),
            key("pipeline:read", "metadata:read", "query:postgres", "config:read"),
            ragBuilder,
            APIKeyValidator.resolveFromSession(User("ed", "h", User.RoleEditor, null, null, null)),
            APIKeyValidator.resolveFromSession(User("vic", "h", User.RoleViewer, null, null, null))
        ).foreach(k => assert(!MCPToolRoutes.allowedTools(k).contains("list_data_access"), k.label))
        // hidden: limited callers that hold it (install-wide refusal)
        val bob = APIKeyValidator.resolveFromSession(
            User("bob", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))
        )
        Seq(
            stored("cat-sales-reader", "pipeline:read:catalog=Sales", "access-ledger:read"),
            stored("own-self-reader", "tap:read:owner=self", "access-ledger:read"),
            stored("wide-sales-reader", "*:*:catalog=Sales", "access-ledger:read"),
            bob,
            bob.copy(capabilities = bob.capabilities :+ Capability.parse("access-ledger:read"))
        ).foreach { k =>
            assert(!MCPToolRoutes.allowedTools(k).contains("list_data_access"), k.label)
            assert(CapabilityRoutes.scopeRefusal(k, "GET", "/api/v1/access-ledger").isDefined, k.label)
        }
        // the ui key acting for a restricted user
        val ui = ResolvedKey(None, "ui", Seq(Capability.FullAccess), isLegacyFullAccess = true)
        val forBob = ai.datris.config.TenantInterceptor.onBehalfOfIdentity(
            ui,
            User("bob", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))
        )
        assert(!MCPToolRoutes.allowedTools(forBob).contains("list_data_access"))
    }
}
