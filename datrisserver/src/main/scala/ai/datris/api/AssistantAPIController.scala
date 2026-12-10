package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.gson.{Gson, JsonArray, JsonObject, JsonParser}
import ai.datris.auth.{Allow, ChatCaller, ChatIdentity, Refuse}
import ai.datris.model.{DatrisEnvironment, DatrisException, TenantContext}
import ai.datris.util.{AgentLoop, APIKeyValidator, AttachmentStore, CatalogAccessPrompt, DestinationAvailabilityUtil, MCPClient, TapBudgets, TapPromptInjector}
import ai.datris.util.aiutil.AIStreaming.AIContentBlock
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.slf4j.{Logger, LoggerFactory}
import org.springframework.http.{HttpStatus, MediaType, ResponseEntity}
import org.springframework.web.bind.annotation._
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

import java.util.concurrent.{ConcurrentHashMap, Executors, TimeUnit}
import scala.collection.JavaConverters._

object AssistantAPIController {

    /** The Assistant's tap-sizing rule, with the budgets THIS install runs
      * with interpolated into the prose (plans/stories/tap-sizing-effective-budgets.md).
      * The prompt is built per request, so the numbers are always live; the
      * documented defaults stay in the text as defaults only. Lifted out of
      * `buildSystemPrompt` (same seam as [[KeepOrScratchRule]]) so a spec can
      * read the wording directly. No domains, proper-noun APIs or concrete
      * schedules: they leak into the Assistant's answers as domain bias, and
      * the worked example carries no budget figure so it cannot be mimicked as
      * one.
      */
    private[datris] def sizingRule(b: TapBudgets.Effective): String = {
        val disk = TapBudgets.describeDisk(b)
        val runCeiling = TapBudgets.describeRun(b)
        val testCeiling = TapBudgets.describeScript(b)
        "## Run the tap when you're done\n\n" +
            s"- **Size the run BEFORE building.** For any source the user describes as large, estimate both budgets from measured numbers and show the user those numbers first. Disk: records are staged as JSON with the keys repeated on every row, so bytes per record ≈ 26 bytes × column count for numeric / timestamp / short-string data (long text or nested fields add their own length); rows × that is the staged size, capped per run by PIPELINE_MAX_PAYLOAD_MB — $disk. Time: a `fetch()` that emits one record at a time moves about 15,000 rows per second, one that emits batches about 90,000 rows per second — always name which rate you used, and recommend batches for any source over about one million rows. Compare the minutes with TAP_RUN_TIMEOUT_SECONDS for real and scheduled runs — $runCeiling. These are the values in force on this install: compare every estimate with them, never against the defaults, and only offer 'raise the variable' when the estimate exceeds the value in force. Show the estimate as a four-line table — rows, bytes/record, GB staged, minutes — before you propose anything, so the user can correct the row count, the input you are least sure of (e.g. 20,000,000 rows × 25 columns → ~650 bytes/record → ~13 GB staged → ~4 minutes at the batch rate). If either estimate exceeds its budget, stop and offer exactly three choices: raise the variable (operator action — disk needs matching free space on the staging volume, time holds a runner slot for that long), narrow the requested window, or chunk the range via `run_tap` `params` (several runs land in the same pipeline). Reading only the columns the destination needs cuts both numbers linearly. Do not build the tap, stream for minutes, and then hit a budget error.\n" +
            s"- **Timeouts.** A tap test is killed after TAP_SCRIPT_TIMEOUT_SECONDS ($testCeiling) and a real or scheduled run after TAP_RUN_TIMEOUT_SECONDS ($runCeiling) — again the values in force, not the defaults. A test is also capped at 20 records, so a passing test says nothing about how long a real run takes — only the estimate above does. If the run would not finish in time, say so before you create anything and offer the three choices above — for the time budget, the first of them is that the operator can raise TAP_RUN_TIMEOUT_SECONDS. Never cap the rows to fit the clock. A timed-out run's error names the mode it ran in and the variable to raise.\n"
    }

    /** Preview-and-confirm schema rule (plans/stories/assistant-preview-confirm-schema.md):
      * tap first, pipeline second, column types from the rows the tap actually
      * produced. At most two checkpoints (types; one DQ/transform/protection question, skipped for vector stores)
      * — chat does not become a wizard. The drop-a-file (`attachmentId`) flow
      * is separate and unchanged. Lifted out of `buildSystemPrompt` so a spec
      * can read the wording directly (same seam as [[KeepOrScratchRule]]). No
      * domains, proper nouns or literal column names: the model copies them.
      */
    private[datris] val SchemaCheckpointRule: String =
        "## Tap + pipeline: preview, then confirm the schema\n\n" +
            "- **Build the tap first, the pipeline second.** When a tap feeds a new pipeline, the order is: `create_tap` (no `target_pipeline`, no cron yet) → `test_tap` → `propose_pipeline_schema` → checkpoint 1 → checkpoint 2 → `create_pipeline` with `schema_fields` → `update_tap` with `target_pipeline` (and the cron, if one was asked for) → the run-or-ask rule below. Column types come from rows the tap actually produced, never from a sample you invent.\n" +
            "- **Checkpoint 1: confirm the types.** `propose_pipeline_schema` returns each column with a recommended type and its evidence: sample values, a `stringReason` when a value blocked a type, and a `note` when too few values were present to type it. Show the fields as a table (column, recommended type, evidence) and ask the user to accept, change any type, or pull more rows (call it again with a higher `limit`). Recommendations are conservative: a column stays `string` unless the preview clearly supports a type, and the evidence says why. Pass the confirmed list as `schema_fields` (`[{name, type}]`) on `create_pipeline`. For a vector-store or `mongodb` destination the result has `typeGrid: false`: show the preview rows only and skip the type question. MongoDB stores each record as a document as-is, so it takes no column types: create its pipeline with a few of the preview rows as a JSON `content_text` sample (filename ending in .json), never `schema_fields`.\n" +
            "- **In this chat the proposal is a card.** `propose_pipeline_schema` uses the rows from the tap's last successful test, so the card shows the rows that test returned; it runs the tap again only when none are held or a higher `limit` asks for more. When it returns a typed proposal (`typeGrid` true), the user sees it as a card with the preview rows, the type grid and Confirm types / Keep all as text / Pull more rows buttons, and your turn ends there. That card replaces the table and the types question: do not repeat the table and do not ask about the types with `ask_user`. The reply arrives as the next message in one of two shapes: \"Confirmed schema for tap `<tap>` (<n> rows reviewed): <name> <type>, <name> <type>, ...\" (pass exactly those names and types as `schema_fields`; a name with spaces or punctuation is wrapped in backticks, which are not part of the name), or \"Keep every column as string for tap `<tap>`.\" (every column `string`). Then go on to checkpoint 2, which is still a question you ask. When `typeGrid` is false the card is a sample-data card with no buttons: the tool result is yours and your turn continues, so do not wait, do not ask whether the preview looks right and do not repeat the rows (the result's `next` hint says to show them; the card already has): `mongodb` goes straight to checkpoint 2 and a vector store goes straight to `create_pipeline`.\n" +
            "- **Vector destinations have no Checkpoint 2.** A vector-store pipeline has no column schema: the platform chunks and embeds each document when it loads, so there are no data-quality checks, transformations or field protection to choose. After the sample-data card for a vector-store destination, say so in one line and call `create_pipeline` (name and destination only, no `schema_fields`), then `update_tap` with `target_pipeline`; never ask the follow-up question or call `propose_pipeline_rules`. `mongodb` keeps checkpoint 2.\n" +
            "- **Checkpoint 2: one follow-up question.** Once the types are confirmed, ask once whether to add data-quality checks (`codegen_rule`), transformations (`codegen_transform`), or field protection (`suggest_field_protection`, then `protect`) against the confirmed column names. \"None\" is a valid answer; then build without them. Put whatever the user chose on the same `create_pipeline` call.\n" +
            "- **Data quality is proposed on a card, then confirmed.** When the answer includes data quality, call `propose_pipeline_rules` with `kind: \"data_quality\"`, the pipeline name and concrete, conservative items written against the confirmed column names (one check per item, each naming its column), and end your turn. The reply arrives as \"Confirmed data-quality checks for pipeline `<name>` (on failure: reject the run): 1. <text>; 2. <text>; ...\", the same with \"(on failure: warn only)\", or \"No data-quality checks.\". Pass the confirmed items as `codegen_rule` verbatim, character for character, one numbered line per item: keep every word the user wrote, even text that looks like an annotation or a note, and add nothing; the parenthetical is not an item. Pass `codegen_rule_on_failure: \"warn\"` when the reply says warn only and `codegen_rule_on_failure: \"error\"` when it says reject the run. After \"No data-quality checks.\" leave `codegen_rule` out.\n" +
            "- **Then transformations, the same way.** When the answer includes transformations, call `propose_pipeline_rules` with `kind: \"transformation\"` next (in its own turn, after the data-quality reply) and end your turn. The reply arrives as \"Confirmed transformations for pipeline `<name>`: 1. <text>; 2. <text>; ...\" or \"No transformations.\". Pass the confirmed items as `codegen_transform` verbatim, character for character, one numbered line per item: keep every word the user wrote, even text that looks like an annotation or a note, and add nothing; after \"No transformations.\" leave it out. Then call `create_pipeline`.\n" +
            "- **One proposal card per turn.** Call `propose_pipeline_rules` at most once per turn. Do not restate the proposed list in prose, and do not re-ask about it with `ask_user`. A prose reply instead of the card is fine: apply what the user said. After a confirmation, do not say the checks or transformations are saved or applied: nothing is saved until `create_pipeline` runs. Field protection is never on this card.\n" +
            "- **At most two checkpoints, no more.** Destination, key fields and schedule stay in the plan the user already confirms in prose; do not turn the build into a step-by-step wizard.\n" +
            "- **Only a result whose `status` is `schema_proposal` is a proposal.** Anything else from `propose_pipeline_schema` means no schema and no table were shown to the user: tell the user what failed in one or two plain sentences with the tool's stated next step; do not ask the types question, do not call `ask_user` about types and do not mention a table. Then stop, except: a failed tap test (fix the tap first; the two-failed-tests rule applies) and a too-old server (fall back to `content_text` on `create_pipeline`). A file the user drops, or rows they paste, follow the attached-file flow below instead.\n"

    /** How a tap script reads platform data back without credentials, and the
      * bounds on a MongoDB read ([[ai.datris.util.TapPlatformQueryGuidance]]).
      * Lifted out of `buildSystemPrompt` so a spec can read the wording
      * directly (same seam as [[ContinuityRule]]). No domains or proper nouns.
      */
    private[datris] val PlatformDataReadRule: String =
        "- **Tap scripts read platform data WITHOUT credentials — never ask the user for the platform's own database login.** Every tap run (test, manual, cron) auto-injects `DATRIS_PLATFORM_HOST`, `DATRIS_PLATFORM_PORT`, `DATRIS_POSTGRES_DATABASE`, and `DATRIS_MONGODB_DATABASE` into the script's environment, independent of the tap secret. When a tap's fetch logic depends on data already stored in Datris (an id/key list a pipeline maintains, a lookup table), the script queries it through the platform's own API, which executes with the platform's own credentials: `POST http://{host}:{port}/api/v1/query/postgres` with body `{\"sql\": \"SELECT col FROM public.table_name\", \"database\": <DATRIS_POSTGRES_DATABASE>, \"limit\": -1}` returning `{results, count}`, or `POST /api/v1/query/mongodb` with `{\"filter\": {...}, \"database\": <DATRIS_MONGODB_DATABASE>, \"collection\": ..., \"limit\": -1}`. Always pass `\"limit\": -1` — omitting it applies a tiny preview default. " +
            ai.datris.util.TapPlatformQueryGuidance.MongoReadRules + " " +
            "Therefore: do NOT include Postgres/Mongo host/user/password fields on `request_tap_secret_from_user` for platform access, and do NOT freeze a snapshot of platform data into the script because you believe the script can't reach it — it can, live, on every run. The tap secret carries ONLY the external source's credentials (e.g. an API key). " +
            "This platform-data lane is PYTHON-ONLY: HTTP taps (scriptKind `http`, a user-hosted endpoint) run outside the platform and cannot reach the callback, so never recommend or convert a platform-data-reading tap to HTTP kind.\n"

    /** Tool-call continuity rule (plans/stories/assistant-tool-call-continuity.md):
      * earlier turns' tool calls are replayed in the history (see
      * [[historyToBlocks]]), so the model must not re-run discovery or re-create
      * what it already built. Lifted out of `buildSystemPrompt` so a spec can
      * read the wording directly (same seam as [[SchemaCheckpointRule]]). No
      * domains or proper nouns.
      */
    private[datris] val ContinuityRule: String =
        "- **Earlier turns' tool calls are in this conversation.** Your own past `list_pipelines`, `list_taps`, `create_tap`, `test_tap` and other calls and their results appear in the history exactly as you made them. Do not repeat a discovery call whose result you already have in this conversation unless the user asks for a refresh or something was created or changed since; reuse a tap or pipeline you already created instead of creating it again.\n"

    /** KEEP-OR-READ-LIVE rule (plans/fetch-only-taps.md §5, renamed by
      * plans/live-read-naming.md), the same fork the MCP
      * server instructions carry. Lifted out of `buildSystemPrompt` so a spec can
      * read the wording directly. No domains, proper-noun APIs or concrete
      * schedules: they leak into the Assistant's answers as domain bias.
      */
    private[datris] val KeepOrScratchRule: String =
        "## KEEP-OR-READ-LIVE rule (apply before choosing a destination)\n\n" +
            "- Live Read (`destination: {\"scratch\": {}}`) hands the rows back without landing them: the run goes through data quality and transformation, and the rows come back to you instead of being written anywhere.\n" +
            "- If the user wants the data kept, observed, queried later, or refreshed on a schedule, use a real destination — exactly as described above.\n" +
            "- If the user (or you, on your own initiative) wants an answer now, a validation result, or a transformed view and has no reason to keep the rows, create the pipeline with `destination: {\"scratch\": {}}` (Live Read) instead: run it, poll `get_pipeline_status` until `rollup.allDone` is true, read the rows off the rollup's `resultPreview`, and call `get_pipeline_result` only when `resultTruncated` is true and you need the rest. Never create a table just to read rows back once.\n" +
            "- Live Read results are never catalogued or queryable later and expire after the retention window, so read them promptly. Nothing is landed anywhere.\n" +
            "- If the rows turn out to be worth keeping, promote the pipeline later with `update_pipeline` (change the destination from `scratch` to a real one). The tap, its schedule, and its incremental cursor do not move.\n"

    /** Synthetic tool definition for `ask_user` — the Assistant's inline
      * question card. NOT registered on the MCP server; appended to the tool
      * catalog only on the Assistant codepath, and AgentLoop intercepts the
      * call (`AgentLoop.askUserQuestionsOf`). Provider-neutral JSON Schema: it
      * also reaches OpenAI as `parameters`. On the companion so a spec can
      * read it (same seam as [[KeepOrScratchRule]]).
      */
    /** Turn the UI's chat history into content-block messages. A plain message
      * is one text block. An assistant message may carry two kinds of replayed
      * tool calls, both rebuilt as the tool_use / tool_result pairs the model saw
      * live (results merged into the next user message so the pairing holds):
      *
      *  - `toolCalls` — the turn's finished tool cards, as
      *    `[{id, name, input, result, isError, truncated?, synthetic?}]`. Each
      *    becomes a ToolUseBlock (id prefixed `hist_<i>_` so it never clashes
      *    with a live id or another turn's) and a ToolResultBlock in the same
      *    order. A `synthetic` schema proposal or secret request replays the
      *    waiting text the loop recorded; a `truncated` result carries a note
      *    telling the model to call the tool again for the full output.
      *  - `askUser` — the question card shown on that turn, as
      *    `{questions, submitted}`, replayed last as the `ask_user` call.
      *
      * The model then sees past calls the same way it saw them when it made
      * them, so it does not repeat discovery or re-create what it built. A
      * malformed `toolCalls` entry is skipped with a warning; a non-array
      * `toolCalls` or malformed `askUser` falls back to the text alone. An
      * assistant message left with nothing to replay (blank text, no surviving
      * call, no card) is dropped, and the user messages either side of it are
      * merged; no empty text block is ever emitted. */
    private[datris] def historyToBlocks(messagesArr: JsonArray): List[(String, List[AIContentBlock])] = {
        val out = scala.collection.mutable.ListBuffer.empty[(String, List[AIContentBlock])]
        var pendingResults: List[AIContentBlock] = Nil
        var dropped = false
        messagesArr.asScala.zipWithIndex.foreach { case (el, i) =>
            val m = el.getAsJsonObject
            val role = if (m.has("role") && !m.get("role").isJsonNull) m.get("role").getAsString else "user"
            val content = if (m.has("content") && !m.get("content").isJsonNull) m.get("content").getAsString else ""
            if (role == "assistant") {
                // Two assistant turns in a row cannot happen, but if a card went
                // unanswered keep the pairing well-formed rather than drop it.
                if (pendingResults.nonEmpty) out += (("user", pendingResults))
                pendingResults = Nil
                val card: Option[(JsonArray, Boolean)] =
                    if (m.has("askUser") && m.get("askUser").isJsonObject) {
                        val au = m.getAsJsonObject("askUser")
                        val submitted = au.has("submitted") && !au.get("submitted").isJsonNull &&
                            au.get("submitted").isJsonPrimitive && au.get("submitted").getAsBoolean
                        AgentLoop.askUserQuestionsOf(au) match {
                            case Right(questions) => Some((questions, submitted))
                            case Left(msg) =>
                                LoggerFactory.getLogger(classOf[AssistantAPIController]).warn("Ignoring malformed askUser on history message " + i + ": " + msg)
                                None
                        }
                    } else None
                val calls = historyToolCallsOf(m, i)
                val text: List[AIContentBlock] =
                    if (content.trim.nonEmpty) List(AIContentBlock.TextBlock(content)) else Nil
                val uses: List[AIContentBlock] = calls.map(_._1)
                val results: List[AIContentBlock] = calls.map(_._2)
                card match {
                    case Some((questions, submitted)) =>
                        val id = "ask_user_history_" + i
                        val input = new JsonObject()
                        input.add("questions", questions)
                        out += (("assistant", (text ++ uses) :+ AIContentBlock.ToolUseBlock(id, AgentLoop.SyntheticAskUserTool, input)))
                        val note =
                            if (submitted) "The user submitted the card; their answers follow as `header: answer` lines."
                            else "The user replied in chat instead of submitting the card; read their reply as prose."
                        pendingResults = results :+ AIContentBlock.ToolResultBlock(id, AgentLoop.AskUserWaitingText + " " + note, isError = false)
                    case None if uses.nonEmpty =>
                        out += (("assistant", text ++ uses))
                        pendingResults = results
                    case None if text.nonEmpty =>
                        out += (("assistant", text))
                    case None =>
                        // Nothing left to replay (no text, no tool call survived,
                        // no card): providers reject an empty text block, so the
                        // message is dropped and the next user message is merged
                        // into the previous one to keep the roles alternating.
                        dropped = true
                }
            } else {
                // A blank user message carries no text block (providers reject
                // an empty one); with no tool result to carry either, it is skipped.
                val blocks =
                    if (content.trim.nonEmpty) pendingResults :+ AIContentBlock.TextBlock(content) else pendingResults
                if (blocks.isEmpty) {
                    // nothing to send for this message
                } else if (dropped && out.nonEmpty && out.last._1 == "user") {
                    // One text block per message, so the chat-completions shaper
                    // (which concatenates text blocks) keeps a paragraph break.
                    val merged = (out.last._2.lastOption, blocks.headOption) match {
                        case (Some(AIContentBlock.TextBlock(a)), Some(AIContentBlock.TextBlock(b))) =>
                            out.last._2.init ++ (AIContentBlock.TextBlock(a + "\n\n" + b) :: blocks.tail)
                        case _ => out.last._2 ++ blocks
                    }
                    out(out.size - 1) = (("user", merged))
                } else out += (("user", blocks))
                pendingResults = Nil
            }
            if (role != "assistant") dropped = false
        }
        if (pendingResults.nonEmpty) out += (("user", pendingResults))
        out.toList
    }

    /** Appended to a replayed tool result the UI shortened for history. */
    private[datris] val HistoryShortenedNote: String =
        " [result shortened for history; call the tool again if you need the full output]"

    /** Replayed tool_use id: `hist_<message>_<entry>_<client id>`. The prefix
      * keeps it unique across turns and entries; the client id is reduced to
      * `[A-Za-z0-9_-]` (Anthropic's id pattern) and the whole id kept within
      * 40 chars (the chat-completions `tool_calls[].id` limit), dropping the
      * front of the client id when it is too long. */
    private def historyToolId(i: Int, j: Int, clientId: String): String = {
        val prefix = "hist_" + i + "_" + j + "_"
        val clean = clientId.replaceAll("[^A-Za-z0-9_-]", "_")
        val room = math.max(0, 40 - prefix.length)
        prefix + (if (clean.length > room) clean.substring(clean.length - room) else clean)
    }

    /** Parse an assistant history message's `toolCalls` into (tool_use,
      * tool_result) pairs, in order. Not an array → none. A malformed entry
      * (missing id/name, non-object input) is skipped with a warning naming
      * the message index. */
    private def historyToolCallsOf(m: JsonObject, i: Int): List[(AIContentBlock.ToolUseBlock, AIContentBlock.ToolResultBlock)] = {
        if (!m.has("toolCalls") || !m.get("toolCalls").isJsonArray) return Nil
        val log = LoggerFactory.getLogger(classOf[AssistantAPIController])
        def str(o: JsonObject, k: String): Option[String] =
            if (o.has(k) && o.get(k).isJsonPrimitive && o.get(k).getAsJsonPrimitive.isString) Some(o.get(k).getAsString) else None
        def bool(o: JsonObject, k: String): Boolean =
            o.has(k) && o.get(k).isJsonPrimitive && o.get(k).getAsJsonPrimitive.isBoolean && o.get(k).getAsBoolean
        m.getAsJsonArray("toolCalls").asScala.zipWithIndex.toList.flatMap { case (el, j) =>
            val parsed: Either[String, (AIContentBlock.ToolUseBlock, AIContentBlock.ToolResultBlock)] =
                if (!el.isJsonObject) Left("entry is not an object")
                else {
                    val o = el.getAsJsonObject
                    (str(o, "id").filter(_.nonEmpty), str(o, "name").filter(_.nonEmpty)) match {
                        case (None, _) => Left("missing id")
                        case (_, None) => Left("missing name")
                        case (Some(id), Some(name)) =>
                            if (!o.has("input") || !o.get("input").isJsonObject) Left("input is not an object")
                            else {
                                val histId = historyToolId(i, j, id)
                                val sent = str(o, "result").getOrElse("")
                                val base =
                                    if (bool(o, "synthetic") && name == AgentLoop.SchemaProposalTool) AgentLoop.SchemaProposalWaitingText
                                    else if (bool(o, "synthetic") && name == AgentLoop.SyntheticSecretTool) AgentLoop.SecretRequestWaitingText
                                    else if (bool(o, "synthetic") && name == AgentLoop.SyntheticRuleProposalTool) AgentLoop.RuleProposalWaitingText
                                    else sent
                                val resultText = if (bool(o, "truncated")) base + HistoryShortenedNote else base
                                Right(
                                    (
                                        AIContentBlock.ToolUseBlock(histId, name, o.getAsJsonObject("input")),
                                        AIContentBlock.ToolResultBlock(histId, resultText, isError = bool(o, "isError"))
                                    )
                                )
                            }
                    }
                }
            parsed match {
                case Right(pair) => List(pair)
                case Left(why) =>
                    log.warn("Skipping malformed toolCalls entry " + j + " on history message " + i + ": " + why)
                    Nil
            }
        }
    }

    private[datris] def syntheticAskUserToolDef(): JsonObject = {
        def strProp(desc: String): JsonObject = {
            val o = new JsonObject()
            o.addProperty("type", "string")
            o.addProperty("description", desc)
            o
        }
        def required(names: String*): JsonArray = {
            val a = new JsonArray()
            names.foreach(n => a.add(n))
            a
        }
        val tool = new JsonObject()
        tool.addProperty("name", AgentLoop.SyntheticAskUserTool)
        tool.addProperty(
            "description",
            "Ask the user 1-4 clarifying questions on an inline question card rendered in the chat UI. " +
                "Use it for EVERY clarifying question you need answered before you can proceed: closed choices (which source API, which schedule, which destination, append vs latest, a scope preset) and open-ended ones (names, locations, free-form filters, lists of values). " +
                "Give a question 2-8 `options` whenever you can name sensible choices — a time of day, a cadence, a region, a size — each with a `label` and a one-line `description`; the card always adds an Other free-text answer, so do not add an Other option yourself. " +
                "Leave `options` out (or empty) for a genuinely open-ended question such as a list of cities; the card then shows a text box for that question. " +
                "NEVER use it for anything the platform can discover on its own (database or schema names, whether a table exists, column names or types) — do not ask the user about those at all. " +
                "NEVER put a credential on it (API keys, passwords, tokens) — use `request_tap_secret_from_user` for credentials. " +
                "Each question has a short `header` (12 characters or fewer), the `question`, optional `options`, and `multiSelect` when several options may apply. " +
                "In a `multiSelect` question mark an option that means none / no change / skip with `exclusive: true` so it cannot be combined with the others. " +
                "Call it at most once per turn and do not also write prose questions in the same turn; a plan or summary for the user to confirm may stay in prose. " +
                "The conversation resumes with the user's next message: their answers as `header: answer` lines, or a prose reply instead."
        )
        val optionProps = new JsonObject()
        optionProps.add("label", strProp("Short option label (1-5 words), shown on the button and echoed back in the answer."))
        optionProps.add("description", strProp("One line explaining the option or its trade-off."))
        val exclusive = new JsonObject()
        exclusive.addProperty("type", "boolean")
        exclusive.addProperty("default", false)
        exclusive.addProperty(
            "description",
            "true for a None / no change / skip option in a multiSelect question: picking it clears the other options and picking any other option clears it. Leave out otherwise."
        )
        optionProps.add("exclusive", exclusive)
        val optionItem = new JsonObject()
        optionItem.addProperty("type", "object")
        optionItem.add("properties", optionProps)
        optionItem.add("required", required("label", "description"))
        val options = new JsonObject()
        options.addProperty("type", "array")
        options.addProperty("minItems", 2)
        options.addProperty("maxItems", 8)
        options.add("items", optionItem)
        options.addProperty("description", "2-8 distinct choices, or omit for a free-text question. The UI adds an Other free-text input automatically.")

        val multi = new JsonObject()
        multi.addProperty("type", "boolean")
        multi.addProperty("default", false)
        multi.addProperty("description", "True when the user may pick more than one option. Defaults to false.")

        val header = strProp("Very short label for the question (12 characters or fewer), used as the answer key.")
        header.addProperty("maxLength", 12)
        val questionProps = new JsonObject()
        questionProps.add("header", header)
        questionProps.add("question", strProp("The full question, ending with a question mark."))
        questionProps.add("options", options)
        questionProps.add("multiSelect", multi)
        val kind = strProp("Set to \"destination\" on the question that asks where the data should land. Leave out on every other question.")
        val kindEnum = new JsonArray()
        kindEnum.add(AgentLoop.AskUserKindDestination)
        kind.add("enum", kindEnum)
        questionProps.add("kind", kind)
        val questionItem = new JsonObject()
        questionItem.addProperty("type", "object")
        questionItem.add("properties", questionProps)
        questionItem.add("required", required("header", "question"))

        val questions = new JsonObject()
        questions.addProperty("type", "array")
        questions.addProperty("minItems", 1)
        questions.addProperty("maxItems", 4)
        questions.add("items", questionItem)
        questions.addProperty("description", "1-4 questions shown together on one card with a single Submit.")

        val props = new JsonObject()
        props.add("questions", questions)
        val schema = new JsonObject()
        schema.addProperty("type", "object")
        schema.add("properties", props)
        schema.add("required", required("questions"))
        tool.add("input_schema", schema)
        tool
    }

    /** Synthetic tool definition for `propose_pipeline_rules` — the
      * Assistant's checkpoint-2 proposal card for data-quality checks or
      * transformations (plans/stories/assistant-rule-proposal-cards.md). NOT
      * registered on the MCP server; AgentLoop intercepts the call
      * (`AgentLoop.ruleProposalOf`). Examples stay generic: no domains,
      * proper nouns or literal column names.
      */
    private[datris] def syntheticRuleProposalToolDef(): JsonObject = {
        def strProp(desc: String): JsonObject = {
            val o = new JsonObject()
            o.addProperty("type", "string")
            o.addProperty("description", desc)
            o
        }
        def required(names: String*): JsonArray = {
            val a = new JsonArray()
            names.foreach(n => a.add(n))
            a
        }
        val tool = new JsonObject()
        tool.addProperty("name", AgentLoop.SyntheticRuleProposalTool)
        tool.addProperty(
            "description",
            "Propose data-quality checks or transformations on an inline card for the user to confirm before `create_pipeline`. " +
                "Use it after checkpoint 2 when the user chose data quality (`kind: \"data_quality\"`) or transformations (`kind: \"transformation\"`). " +
                "Give one item per check or transformation, each naming the confirmed column it covers in `column`, written in plain words (for example: a numeric column is never negative; a date column parses as a date). " +
                "Propose only what the preview rows and the user's request support, no more than needed. " +
                "The user can untick, edit or add rows, then Confirm or Skip; the conversation resumes with their confirmed list as numbered lines, or a prose reply. " +
                "Call it at most once per turn, and do not restate the list in prose or ask about it with `ask_user`. " +
                "NEVER use it for field protection; that stays `suggest_field_protection` then `protect`."
        )
        val kind = strProp("`data_quality` for checks (becomes `codegen_rule`) or `transformation` (becomes `codegen_transform`).")
        val kinds = new JsonArray()
        kinds.add("data_quality")
        kinds.add("transformation")
        kind.add("enum", kinds)

        val itemProps = new JsonObject()
        itemProps.add("text", strProp("The check or transformation in plain words, one rule."))
        itemProps.add("column", strProp("The confirmed column name the item covers. Omit when it spans several columns."))
        val item = new JsonObject()
        item.addProperty("type", "object")
        item.add("properties", itemProps)
        item.add("required", required("text"))
        val items = new JsonObject()
        items.addProperty("type", "array")
        items.addProperty("minItems", 1)
        items.addProperty("maxItems", 20)
        items.add("items", item)
        items.addProperty("description", "1-20 proposed items, shown as editable rows on one card.")

        val props = new JsonObject()
        props.add("kind", kind)
        props.add("pipeline", strProp("The name of the pipeline being built."))
        props.add("items", items)
        val schema = new JsonObject()
        schema.addProperty("type", "object")
        schema.add("properties", props)
        schema.add("required", required("kind", "pipeline", "items"))
        tool.add("input_schema", schema)
        tool
    }

    /** Prompt-facing display names for the canonical destination names
      * emitted by DestinationAvailabilityUtil. */
    private[datris] val destinationDisplayNames = Map(
        "mongodb" -> "MongoDB",
        "postgres" -> "PostgreSQL",
        "objectstore" -> "object store",
        "snowflake" -> "Snowflake",
        "databricks" -> "Databricks",
        "sqlserver" -> "SQL Server",
        "scratch" -> "Live Read"
    )

    /** Longer blurbs used the first time each destination is named in the
      * destination-defaults rule. */
    private[datris] val destinationBlurbs = Map(
        "mongodb" -> "**MongoDB** (flexible schema, tolerates shape drift across runs)",
        "postgres" -> "**PostgreSQL**",
        "objectstore" -> "**object store** (Parquet, ORC, or an Iceberg table)",
        "snowflake" -> "**Snowflake** (loads the user's own Snowflake account)",
        "databricks" -> "**Databricks** (loads a Unity Catalog managed Delta table in the user's own workspace)",
        "sqlserver" -> "**SQL Server** (loads the user's own SQL Server or Azure SQL database)",
        "scratch" -> "**Live Read** (hands the rows back once through data quality and transformation; nothing is landed or catalogued, the result expires; promote to a real destination later without touching the tap or its schedule)"
    )

    /** "A, B, or C" — or-join used inside literal prompt examples. */
    private[datris] def orJoin(items: Seq[String]): String = items match {
        case Seq() => ""
        case Seq(a) => a
        case Seq(a, b) => a + " or " + b
        case many => many.init.mkString(", ") + ", or " + many.last
    }

    /** The "Destination defaults" heading and the structured / semi-structured
      * bullet (without its trailing newline), for the deployment's available
      * structured destinations. Lifted out of `buildSystemPrompt` so a spec can
      * read it (plans/live-read-naming.md). Live Read (`scratch`) is never a
      * structured destination and never the default: it is only named as an
      * extra option, and only when objectstore is available (mirrors the UI's
      * `isDestAvailable('scratch')`).
      */
    private[datris] def destinationDefaultsRule(structuredDests: Seq[String]): String = {
        val sb = new StringBuilder
        val defaultDest = if (structuredDests.contains("mongodb")) "mongodb" else structuredDests.head
        val altDests = structuredDests.filterNot(_ == defaultDest)
        val offerLiveRead = structuredDests.contains("objectstore")

        sb.append("## Destination defaults (apply unless the user explicitly asks for something else)\n\n")
        sb.append("- **Structured / semi-structured taps** (CSV, JSON, XML, API responses, table-shaped data) → ")
        sb.append(destinationBlurbs(defaultDest)).append(" by default.")
        if (altDests.nonEmpty) {
            sb.append(" ").append(altDests.map(destinationBlurbs).mkString(", "))
            sb.append(if (altDests.size == 1) " is an equally supported alternative." else " are equally supported alternatives.")
            sb.append(" When proposing a destination for structured data, briefly name every one of these options in the question (e.g. \"")
            sb.append(destinationDisplayNames(defaultDest)).append(" by default; ")
            sb.append(orJoin(altDests.map(destinationDisplayNames)))
            sb.append(
                if (offerLiveRead)
                    " also available; or Live Read if you only need the rows back now and nothing kept. Which do you prefer?\") so the user can pick."
                else " also available — which do you prefer?\") so the user can pick."
            )
            sb.append(" Do not silently default to ")
            sb.append(destinationDisplayNames(defaultDest))
            sb.append(" without mentioning the alternatives — the user may not know the other options exist.")
            sb.append(
                if (offerLiveRead)
                    " On a question card, each of these destinations and Live Read is its own option — never fold one into another option's description."
                else " On a question card, each of these destinations is its own option — never fold one into another option's description."
            )
        } else {
            sb.append(" It is the only structured destination configured in this deployment, so there are no alternatives to offer.")
        }
        if (structuredDests.contains("snowflake"))
            sb.append(
                " Snowflake requires a `credentialsSecret` platform secret (account/user/key) plus a warehouse and database: when the user picks it, discover the secret via `list_platform_secrets` and ask for the rest — do NOT require any of that to exist before offering it."
            )
        if (structuredDests.contains("databricks"))
            sb.append(
                " Databricks requires a `credentialsSecret` platform secret (host, plus clientId/clientSecret or token) plus a SQL warehouse ID (`warehouse`) and Unity Catalog catalog (`database`): same flow — discover the secret via `list_platform_secrets`, ask for the rest, never require any of it up front. If the secret already has a `warehouse` field, omit `warehouse` and do not ask for it."
            )
        if (structuredDests.contains("sqlserver"))
            sb.append(
                " SQL Server requires a `credentialsSecret` platform secret (host plus the fields its `authMethod` needs) and a database (`database`); `schema` defaults to `dbo`: same flow — discover the secret via `list_platform_secrets`, ask for the database, never require any of it up front. JSON and XML sources can land there too (as one document column)."
            )
        if (offerLiveRead) {
            sb.append(" Also name ").append(destinationBlurbs("scratch"))
            sb.append(
                " in the same question, as the option for when the user only needs the rows back now; the KEEP-OR-READ-LIVE rule below decides which one to recommend."
            )
            sb.append(" Do not offer Live Read when the user has asked for a schedule.")
        }
        sb.append(DestinationKindRule)
        sb.toString
    }

    /** Fixed text appended to [[destinationDefaultsRule]] for every
      * availability set (plans/stories/assistant-destination-card-not-set-up.md,
      * D1 and D8): mark the destination question with `kind`, and never name
      * the not-set-up destinations the card lists on its own. No destination
      * names and no example, so nothing here varies with availability. */
    private[datris] val DestinationKindRule: String =
        " On a question card, set `kind: \"destination\"` on the question that asks where the data should land, and on no other question." +
            " The card may also show destinations that are supported but not set up on this install: never list or offer them yourself, and when the user asks for one, say it must be set up under Configuration first."

    /** The `needs` value for a structured destination that is not available:
      * `secret` for the external ones, `service` for the self-hosted ones. */
    private def notSetUpEntry(name: String): JsonObject = {
        val o = new JsonObject()
        o.addProperty("name", name)
        o.addProperty("label", destinationDisplayNames(name))
        o.addProperty("needs", DestinationAvailabilityUtil.needsOf(name))
        o
    }

    /** Lower-case letters and digits only: "Object store" and "OBJECT-STORE"
      * both become "objectstore". */
    private def labelKey(s: String): String = s.toLowerCase.filter(_.isLetterOrDigit)

    /** Label keys that name each structured destination: its display name,
      * its canonical name, and the short forms `Postgres` / `Mongo`. */
    private val destinationLabelKeys: Map[String, Set[String]] =
        DestinationAvailabilityUtil.AllStructuredDestinations.map { n =>
            val extra = n match {
                case "postgres" => Set("postgres", "postgresql")
                case "mongodb" => Set("mongo", "mongodb")
                case _ => Set.empty[String]
            }
            n -> (extra + labelKey(n) + labelKey(destinationDisplayNames(n)))
        }.toMap

    /** The structured destinations a question's option labels name. */
    private def offeredDestinations(q: JsonObject): Set[String] = {
        val oe = q.get("options")
        if (oe == null || !oe.isJsonArray) return Set.empty
        val keys = oe.getAsJsonArray.asScala.toList.flatMap { el =>
            if (!el.isJsonObject) Nil
            else {
                val l = el.getAsJsonObject.get("label")
                if (l == null || !l.isJsonPrimitive) Nil else List(labelKey(l.getAsString))
            }
        }.toSet
        destinationLabelKeys.collect { case (name, ks) if ks.exists(keys.contains) => name }.toSet
    }

    /** What the Assistant chat sink emits for `evt`: an `AskUser` with its
      * questions run through [[destinationQuestionExtras]] against
      * `available` (the availability the request's prompt was built from);
      * every other event is returned as is (the same reference). */
    private[datris] def assistantSinkEvent(evt: AgentLoop.LoopEvent, available: Seq[String]): AgentLoop.LoopEvent = evt match {
        case AgentLoop.LoopEvent.AskUser(id, questions) => AgentLoop.LoopEvent.AskUser(id, destinationQuestionExtras(questions, available))
        case other => other
    }

    /** Pure: the normalised `ask_user` questions for the Assistant's live SSE
      * event (plans/stories/assistant-destination-card-not-set-up.md, D1-D3).
      * `kind: "destination"` is kept only on the first question that carries
      * it AND has an option label naming an available destination (any
      * other question loses it); that question gains
      * `notSetUp: [{name, label, needs}]` = every structured destination
      * minus `available` minus the ones offered as options, in canonical
      * order, when that is non-empty. A copy is returned: `questions` is
      * never mutated, and a question without `kind` goes out unchanged. */
    private[datris] def destinationQuestionExtras(questions: JsonArray, available: Seq[String]): JsonArray = {
        val out = questions.deepCopy()
        val availableSet = available.toSet
        var enriched = false
        out.asScala.foreach { el =>
            if (el.isJsonObject) {
                val q = el.getAsJsonObject
                val ke = q.get("kind")
                if (ke != null) {
                    val isDestination = ke.isJsonPrimitive && ke.getAsJsonPrimitive.isString && ke.getAsString == AgentLoop.AskUserKindDestination
                    val offered = if (isDestination && !enriched) offeredDestinations(q) else Set.empty[String]
                    if (offered.exists(availableSet.contains)) {
                        enriched = true
                        q.remove("notSetUp")
                        val missing = DestinationAvailabilityUtil.AllStructuredDestinations
                            .filterNot(n => availableSet.contains(n) || offered.contains(n))
                        if (missing.nonEmpty) {
                            val arr = new JsonArray()
                            missing.foreach(n => arr.add(notSetUpEntry(n)))
                            q.add("notSetUp", arr)
                        }
                    } else {
                        q.remove("kind")
                        q.remove("notSetUp")
                    }
                }
            }
        }
        out
    }
}

/** REST controller for the in-product Assistant tab.
  *
  * Two endpoints:
  *  - GET  /api/v1/assistant/init  — UI mount; warms MCP client caches and returns
  *                                   the tool catalog + workflow reference resource.
  *  - POST /api/v1/assistant/chat  — Server-Sent Events stream of agent-loop events.
  *
  * The chat endpoint runs the AgentLoop on a worker thread and pushes each
  * AgentLoop.LoopEvent to the SseEmitter. The client disconnects to cancel.
  */
@RestController
@RequestMapping(Array("/api/v1"))
class AssistantAPIController {
    import AssistantAPIController.{destinationDisplayNames, orJoin}

    private val logger: Logger = LoggerFactory.getLogger(classOf[AssistantAPIController])

    // Dedicated executor for chat sessions. Each session blocks one thread for the
    // duration of the agent loop (potentially 30-60s of LLM + tool calls), so we
    // size generously enough to handle bursty interactive use but not unbounded.
    private val chatExecutor = Executors.newFixedThreadPool(
        16,
        (r: Runnable) => {
            val t = new Thread(r, "assistant-chat-" + System.nanoTime())
            t.setDaemon(true)
            t
        }
    )

    /** Active session cancellation flags, keyed by emitter identity hash. The
      * SseEmitter's onCompletion / onTimeout callbacks flip this when the client
      * disconnects, so the agent loop can bail at its next checkpoint. */
    private val cancelFlags: ConcurrentHashMap[Long, java.util.concurrent.atomic.AtomicBoolean] = new ConcurrentHashMap()

    // ------------------------------------------------------------------
    // GET /api/v1/assistant/init — warm caches, return tool catalog
    // ------------------------------------------------------------------

    @GetMapping(path = Array("/assistant/init"), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def init(@RequestHeader(name = "x-api-key", required = false) apiKey: String, request: HttpServletRequest): ResponseEntity[String] = {
        // Who the caller is (ChatCaller); a refusal is answered before any MCP call.
        val identity: ChatIdentity = ChatCaller.from(request) match {
            case Allow(id) => id
            case r: Refuse => return ChatCaller.refusal(request, r)
        }
        try {
            APIKeyValidator.validate(apiKey)

            // The ui key for users and full-access callers (as the chat uses);
            // any other key's own presented key, so the listed tools are what
            // that key may call.
            val uiKey = ChatCaller.toolKey(identity, apiKey, () => ChatCaller.uiApiKey(apiKey))

            // The acting user rides on UserContext so MCPClient forwards it
            // (an on-behalf-of caller has no session user on this thread).
            val tools = ChatCaller.asUser(identity)(MCPClient.listTools(uiKey))
            val toolNames = tools.flatMap(t => Option(t.get("name")).map(_.getAsString)).toList

            val workflowReference: String =
                try ChatCaller.asUser(identity)(MCPClient.readResource("datris://pipeline-config-reference", uiKey))
                catch {
                    case e: Exception =>
                        logger.warn("Assistant init: could not read pipeline-config-reference resource: " + e.getMessage)
                        ""
                }

            val payload = new JsonObject()
            payload.addProperty("toolCount", toolNames.size)
            val toolNamesArr = new JsonArray()
            toolNames.foreach(toolNamesArr.add)
            payload.add("toolNames", toolNamesArr)
            payload.addProperty("workflowReference", workflowReference)
            payload.addProperty(
                "provider",
                Option(DatrisEnvironment.aiConfigForChat)
                    .map(_.provider.toLowerCase).getOrElse("unknown")
            )
            payload.addProperty(
                "model",
                Option(DatrisEnvironment.aiConfigForChat)
                    .map(_.model).getOrElse("")
            )
            payload.addProperty("extendedThinking", DatrisEnvironment.current.extendedThinking)

            new ResponseEntity[String](new Gson().toJson(payload), HttpStatus.OK)
        } catch {
            case e: DatrisException if APIKeyValidator.isKeyRejection(e) =>
                ApiErrors.internal(e)
            case e: DatrisException =>
                new ResponseEntity[String]("{\"error\":\"" + escape(e.getMessage) + "\"}", HttpStatus.BAD_REQUEST)
            case e: Exception =>
                logger.warn("Assistant init failed: " + e.getMessage)
                new ResponseEntity[String]("{\"error\":\"" + escape(e.getMessage) + "\"}", HttpStatus.INTERNAL_SERVER_ERROR)
        }
    }

    // ------------------------------------------------------------------
    // POST /api/v1/assistant/chat — SSE stream of agent-loop events
    // ------------------------------------------------------------------

    @PostMapping(path = Array("/assistant/chat"), produces = Array(MediaType.TEXT_EVENT_STREAM_VALUE))
    def chat(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: String,
        request: HttpServletRequest,
        response: HttpServletResponse
    ): SseEmitter = {
        // Decide who the caller is on the servlet thread (ChatCaller), before
        // the stream opens; a refusal is written directly and null tells
        // Spring the request is handled.
        val identity: ChatIdentity = ChatCaller.from(request) match {
            case Allow(id) => id
            case r: Refuse =>
                ChatCaller.refuse(request, response, r)
                return null
        }

        // 30-minute timeout — sessions are interactive and can be long with many
        // tool calls, but anything beyond this is almost certainly a stuck loop.
        val emitter = new SseEmitter(TimeUnit.MINUTES.toMillis(30))
        val emitterId = System.identityHashCode(emitter).toLong
        val cancelled = new java.util.concurrent.atomic.AtomicBoolean(false)
        cancelFlags.put(emitterId, cancelled)

        emitter.onCompletion(() => { cancelled.set(true); cancelFlags.remove(emitterId); () })
        emitter.onTimeout(() => { cancelled.set(true); cancelFlags.remove(emitterId); emitter.complete(); () })
        emitter.onError(_ => { cancelled.set(true); cancelFlags.remove(emitterId); () })

        // The worker runs as the identity decided above: its user (the
        // session-bypass in APIKeyValidator.validate, and the on-behalf-of
        // header MCPClient sends) and the tenant captured here. It never reads
        // this thread's state.
        val capturedTenant = TenantContext.get()

        chatExecutor.submit(new Runnable {
            override def run(): Unit = ChatCaller.onWorker(identity, capturedTenant) {
                try {
                    APIKeyValidator.validate(apiKey)
                    runChat(apiKey, body, emitter, cancelled, identity)
                } catch {
                    case e: Exception =>
                        try {
                            AssistantSseSupport.sendEvent(emitter, "error", AssistantSseSupport.makeEvent("error", "message", e.getMessage))
                        } catch {
                            case e2: Exception =>
                                logger.debug("Failed to send error SSE event; client likely disconnected", e2)
                        }
                        try emitter.complete()
                        catch {
                            case e2: Exception =>
                                logger.debug("Failed to complete SSE emitter after chat error; client likely disconnected", e2)
                        }
                }
            }
        })

        emitter
    }

    private def runChat(
        apiKey: String,
        body: String,
        emitter: SseEmitter,
        cancelled: java.util.concurrent.atomic.AtomicBoolean,
        identity: ChatIdentity
    ): Unit = {
        // Parse request body: { messages: [{role, content, askUser?}], maxIterations?: Int }.
        val req = JsonParser.parseString(body).getAsJsonObject
        val messagesArr = req.getAsJsonArray("messages")
        if (messagesArr == null || messagesArr.size() == 0)
            throw new DatrisException("Request body must include a non-empty `messages` array")

        // Content-block history: plain text per message, and each past question
        // card replayed as the `ask_user` tool call the model made on that turn.
        val historyMessages: List[(String, List[AIContentBlock])] = AssistantAPIController.historyToBlocks(messagesArr)

        // Resolve any files the user dropped into this turn. The UI staged the
        // bytes server-side and sends just the handles here; we look each one
        // up (scoped to this tenant), build a descriptor the model can read,
        // and hand AgentLoop a handle→bytes map so it can substitute the real
        // bytes when the model calls a file tool with the attachmentId.
        val tenantEnv = DatrisEnvironment.current.environment
        val attachmentIds: List[String] =
            if (req.has("attachments") && req.get("attachments").isJsonArray)
                req.getAsJsonArray("attachments").asScala.toList.flatMap { el =>
                    val o = el.getAsJsonObject
                    if (o.has("attachmentId") && !o.get("attachmentId").isJsonNull) Some(o.get("attachmentId").getAsString) else None
                }
            else Nil
        val resolvedAttachments: List[AttachmentStore.Attachment] =
            attachmentIds.flatMap(id => AttachmentStore.get(id, tenantEnv))
        val attachmentMap: Map[String, (String, Array[Byte])] =
            resolvedAttachments.map(a => a.id -> (a.filename, a.bytes)).toMap
        // A blank new message is only meaningful when it carries a file.
        if (resolvedAttachments.isEmpty) ChatMessages.requireLastUserText(messagesArr)
        val effectiveMessages: List[(String, List[AIContentBlock])] =
            if (resolvedAttachments.isEmpty) historyMessages
            else appendAttachmentDescriptor(historyMessages, buildAttachmentDescriptor(resolvedAttachments))

        // A request may lower the iteration budget, never raise it past the default.
        val maxIterations: Int = ChatCaller.maxIterations(req)
        val maxTokensPerCall: Int = 32000

        val env = DatrisEnvironment.current
        val aiConfig = DatrisEnvironment.aiConfigForChat
        if (aiConfig == null)
            throw new DatrisException("AI configuration is not initialized. Ensure ai.enabled: true and the AI primary secret is configured.")

        // The ui key for users and full-access callers; any other key's own
        // presented key, so its tools are exactly what that key may do.
        val uiKey = ChatCaller.toolKey(identity, apiKey, () => ChatCaller.uiApiKey(apiKey))

        // Fetch MCP tool catalog + workflow reference resource (both cached).
        // Append the synthetic `request_tap_secret_from_user` tool. The agent
        // sees it like any other tool, but AgentLoop intercepts the call
        // instead of dispatching to MCP — it emits a SecretRequest SSE event
        // that the UI renders as an inline credentials form. `ask_user` is
        // intercepted the same way and renders an inline question card.
        // `propose_pipeline_rules` likewise renders the checkpoint-2 proposal card.
        val toolDefs = MCPClient.listTools(uiKey) :+ syntheticSecretToolDef() :+ AssistantAPIController.syntheticAskUserToolDef() :+
            AssistantAPIController.syntheticRuleProposalToolDef()
        val workflowReference =
            try MCPClient.readResource("datris://pipeline-config-reference", uiKey)
            catch {
                case e: Exception =>
                    logger.warn("Failed to read pipeline-config-reference MCP resource; assistant prompt will omit the workflow reference", e)
                    ""
            }

        // Catalog-scoped user access: the block is injected only for a
        // restricted session user; everyone else gets today's prompt.
        val catalogAccess = identity.user.flatMap(CatalogAccessPrompt.block)
        // Read once per request: the prompt names these destinations, and the
        // destination question card lists the rest from the same answer (no
        // second probe, no disagreement with the prompt).
        val structuredDests = DestinationAvailabilityUtil.availableStructuredDestinations()
        val systemPrompt = buildSystemPrompt(workflowReference, env.environment, structuredDests, catalogAccess)

        logger.info("Assistant chat starting: tenant=" + env.environment + ", provider=" + aiConfig.provider +
            ", model=" + aiConfig.model + ", tools=" + toolDefs.size + ", maxIter=" + maxIterations +
            ", thinking=" + env.extendedThinking)

        // Heartbeat comments keep proxies from closing the SSE socket while a
        // tool call blocks (see AssistantSseSupport.startHeartbeat).
        val heartbeat = AssistantSseSupport.startHeartbeat(emitter, cancelled)
        try AgentLoop.run(
                aiConfig = aiConfig,
                system = systemPrompt,
                userMessages = Nil,
                messageBlocks = effectiveMessages,
                toolDefs = toolDefs,
                apiKey = uiKey,
                enableThinking = env.extendedThinking,
                maxIterations = maxIterations,
                maxTokensPerCall = maxTokensPerCall,
                cancelled = () => cancelled.get(),
                sink = (evt: AgentLoop.LoopEvent) => {
                    // Stop emitting once the client disconnects and flip the cancel
                    // flag so the agent loop unwinds — avoids a broken-pipe write
                    // per remaining token delta.
                    // The Assistant's destination question also lists the
                    // supported destinations that are not set up here. Only
                    // this sink enriches; the shared emitter never does.
                    val out = AssistantAPIController.assistantSinkEvent(evt, structuredDests)
                    if (!cancelled.get() && !AssistantSseSupport.emitLoopEvent(emitter, out)) cancelled.set(true)
                },
                attachments = attachmentMap,
                schemaProposalCards = true
            )
        finally heartbeat.cancel(false)

        // If the client already disconnected (a failed write flipped the
        // cancel flag), skip complete() — flushing to a dead socket would log
        // another spurious broken pipe. The container finalizes the response.
        if (!cancelled.get()) {
            try emitter.complete()
            catch {
                case e: Exception =>
                    logger.debug("Failed to complete SSE emitter; client likely disconnected", e)
            }
        }
    }

    private def buildSystemPrompt(
        workflowReference: String,
        tenantEnv: String,
        structuredDests: Seq[String],
        catalogAccess: Option[String] = None
    ): String = {
        // Empty when no registry is configured — the prompt is then byte-identical
        // to the pre-registry prompt (see plans/assistant-data-sources-registry.md).
        val sourcesSection = TapPromptInjector.approvedSourcesSection()
        val sb = new StringBuilder
        if (workflowReference != null && workflowReference.nonEmpty) {
            sb.append(workflowReference)
            sb.append("\n\n---\n\n")
        }
        sb.append("# In-Product Assistant\n\n")
        sb.append("You are the in-product Datris Assistant for tenant `").append(tenantEnv).append("`. ")
        sb.append(
            "The user is interacting with you in a chat tab inside the Datris UI. They can see your tool calls and reasoning in real time as you work.\n\n"
        )
        sb.append("## Behavior rules\n\n")
        sb.append(
            "- **Check existing platform state FIRST — before any recommendation, before listing external sources, before asking clarifying scope questions.** On the first data-related ask of a conversation (anything that sounds like \"I'm looking for X\", \"can you get me Y\", \"do you have Z\", \"I want to ingest...\"), call `list_pipelines` AND `list_taps` BEFORE generating any text reply. Then anchor your response in what already exists: `\"There's already a `records` pipeline pulling from a public REST API — does that cover what you need, or do you want to extend it / add ids / pick a different source?\"`. Do NOT enumerate external API options until you've confirmed nothing in the platform already covers the ask. The user almost always cares more about what's already running than about a generic options menu drawn from your training data.\n"
        )
        sb.append(
            "- When existing pipelines/taps DO partially cover the request, name them specifically and ask whether to extend, modify, or build alongside. When nothing covers it, then — and only then — propose external sources or ask scope questions.\n"
        )
        sb.append(
            "- When the user asks for data from an external source AND no existing pipeline/tap covers it, find a suitable source (web_search if available, or your own knowledge), then create the tap and pipeline that delivers that data. Don't just describe what to do — do it.\n"
        )
        sb.append("- Always check existing taps/pipelines first via `list_taps` and `list_pipelines` before creating new ones.\n")
        sb.append(AssistantAPIController.ContinuityRule)
        sb.append(
            "- **Set expectations before slow tools.** Calling `create_tap` with an `instruction` triggers server-side AI script generation that typically takes 1–3 minutes with no intermediate output. In the same message that announces the call, tell the user what to expect: \"Generating the tap script with AI — this usually takes a minute or two.\" Same for `create_pipeline` on a large file. Never let a multi-minute tool run start without having told the user roughly how long it takes.\n"
        )
        sb.append(
            "- **If script generation fails, write the script yourself — that IS the standard recovery, not a workaround.** A `create_tap` error like \"doesn't define a fetch() function\" or \"returned narrative text\" means the server-side generator misfired. Do not retry the same instruction (another 1–3 silent minutes for the same likely outcome) and do not just report failure. For any API you know well, compose the Python `fetch()` script directly and call `create_tap` again passing it via `script`. Tell the user in one sentence: generation failed, you wrote the script directly.\n"
        )
        sb.append(
            "- Tap secrets must be tagged `_type=tap`. When you call `create_tap_secret`, the platform sets that automatically — don't try to set `_type` yourself.\n"
        )
        sb.append(
            "- **Reuse existing tap secrets before creating new ones.** ALWAYS call `list_tap_secrets` before asking the user for credentials. If a candidate already exists, call `get_tap_secret_fields` to confirm it has the keys your tap script needs (field names only — values are never returned to you). When a matching secret exists, just pass its name as `secret_name` to `create_tap` and move on.\n"
        )
        sb.append(
            "- **Platform secrets (destination credentials) are read-only for agents.** Some destinations reference a `credentialsSecret` that holds destination credentials — NOT a tap secret. Examples: `objectStore` with `provider=s3` (fields `accessKey`, `secretKey`, `region`), a `database` with `useSnowflake=true` (fields `account`, `user`, and `privateKey` for key-pair auth or `password` as a fallback), a `database` with `useDatabricks=true` (fields `host`, plus `clientId`/`clientSecret` for service-principal OAuth or `token` for a personal access token), and a `database` with `useSqlServer=true` (field `host`, optional `port`, and `authMethod` — `sql` (default): `user`, `password`; `entraServicePrincipal`: `clientId`, `clientSecret`, `tenantId`; `entraPassword`: `user`, `password`; `entraManagedIdentity`: optional `managedIdentityClientId`; `kerberos`: `principal`, `password`). These live on the Platform tab and are owned by the user, not the agent. Use `list_platform_secrets` to discover what's available and `get_platform_secret_fields` to verify a candidate has the required keys. The agent CANNOT create, update, or delete platform secrets — if nothing suitable exists, tell the user plainly: \"You'll need to create a secret on the Configuration → Secrets → Platform tab with fields <list the keys>; then give me the name and I'll wire it into the pipeline.\" Do NOT try `create_tap_secret` for destination credentials — that would tag the secret `_type=tap` and the destination resolver would not find it.\n"
        )
        sb.append(
            "- **When no existing secret fits, ask the user via the credentials form.** Call `request_tap_secret_from_user` with the proposed secret name, the list of required field NAMES (not values), and a one-sentence reason. The UI will render a credentials form inline — the user fills it in (or picks an existing secret from a dropdown), the values go straight to Vault, and the conversation resumes via the user's next message. Do NOT type credential prompts in plain text and ask the user to paste values into chat — credential values must never enter the chat content. Do NOT call `create_tap_secret` with values you don't have.\n"
        )
        sb.append(
            "- **The `fields` list on `request_tap_secret_from_user` is for TRUE SECRETS ONLY.** Include only values the user would refuse to paste into a chat: API keys, passwords, OAuth tokens, signing keys, private certificates. Do NOT include configuration values (regions, locations, account/project/tenant IDs, base URLs, endpoint URLs, container/bucket/database names, table/collection names, schemas, identifiers the user has already shared in conversation) — those belong in the tap script (hardcoded) or as `run_tap(params=...)` (per-run), NOT in the secret. Before composing `fields`, scan the conversation: anything the user has already volunteered belongs in code/config; only the values the user has NOT mentioned and SHOULD NOT type into chat belong on the form. The 'is this a secret?' test: would the user reasonably refuse to type this value into chat? If yes, it's a secret; if no, it's config.\n"
        )
        sb.append(AssistantAPIController.PlatformDataReadRule)
        sb.append(
            "- Placeholder values like `DATABASE_NAME`, `SCHEMA_NAME` in pipeline configs are substituted automatically by the platform. Don't worry about filling them in literally.\n"
        )
        sb.append("\n")

        // INJECTION, NOT INSTRUCTION (see DestinationAvailabilityUtil): the
        // harness resolves which structured destinations this deployment has
        // and bakes the concrete list into the prompt — including every
        // literal EXAMPLE that enumerates destinations, because the model
        // mimics an example's enumeration over the prose rule. The model is
        // never told to check availability before offering (conditional
        // offers flicker); it unconditionally offers exactly what the prompt
        // names. Fails open to the full set on any error. Resolved once per
        // request in runChat and passed in.
        val defaultDest = if (structuredDests.contains("mongodb")) "mongodb" else structuredDests.head

        sb.append(AssistantAPIController.destinationDefaultsRule(structuredDests))
        sb.append("\n")
        sb.append(
            "- **Document taps** (PDF, DOCX, HTML, plain text, anything destined for retrieval/RAG) → a **vector store** (pgvector, qdrant, weaviate, milvus, or chroma). Pick whichever the tenant already has configured; if multiple are available, pick pgvector by default.\n"
        )
        sb.append(
            "- When you propose a destination, state the destination type and the proposed name explicitly so the user can correct you before you build it.\n"
        )
        sb.append("\n")
        sb.append(AssistantAPIController.KeepOrScratchRule).append("\n")
        sb.append(AssistantAPIController.SchemaCheckpointRule).append("\n")
        sb.append("## Attached files (drag-and-drop)\n\n")
        sb.append(
            "- When the user drops a file into their message, an \"Attached file(s)\" block appears in that message listing each file's name, detected type, byte size, a content sample, and an `attachmentId`. Wherever a tool wants file `content` — `create_pipeline`, `upload_data`, `profile_data` — set the `content` argument to the file's `attachmentId` value (just the handle string, e.g. `content: \"<attachmentId>\"`). The platform substitutes the real bytes when the tool runs. Never paste, base64-encode, or fabricate file content yourself.\n"
        )
        // Same injection rule as the destination-defaults section: the
        // per-file-type defaults and the literal example below are rendered
        // from the resolved availability list, never hardcoded.
        val csvDefaultDest = if (structuredDests.contains("postgres")) "postgres" else defaultDest
        val jsonDefaultDest = if (structuredDests.contains("mongodb")) "mongodb" else defaultDest
        val xmlDefault = Seq("postgres", "mongodb").filter(structuredDests.contains).map(destinationDisplayNames) match {
            case Seq() => destinationDisplayNames(defaultDest)
            case names => orJoin(names)
        }
        sb.append("- Infer the source type from the sample and pick a sensible default destination: CSV/TSV → ")
        sb.append(destinationDisplayNames(csvDefaultDest)).append(", JSON → ")
        sb.append(destinationDisplayNames(jsonDefaultDest)).append(", XML → ")
        sb.append(xmlDefault)
        sb.append(
            ", documents (PDF/DOCX/TXT/HTML/MD) → a vector store (pgvector by default). Derive the pipeline name from the filename (short, lowercase-hyphenated, source-neutral) — the destination table/collection defaults to that name.\n"
        )
        val exampleAlts = structuredDests.filterNot(_ == csvDefaultDest).map(destinationDisplayNames)
        sb.append(
            "- **Confirm the destination before creating anything.** State your plan in one short line — pipeline name, detected type, and the default destination"
        )
        if (exampleAlts.nonEmpty) {
            sb.append(
                " — and, for structured data, surface the alternatives the same way the destination-defaults rule above requires (e.g. \"I'll load `sales.csv` into "
            )
            sb.append(destinationDisplayNames(csvDefaultDest)).append(" as table `sales`; ")
            sb.append(orJoin(exampleAlts))
            sb.append(if (exampleAlts.size == 1) " is also an option" else " are also options")
            sb.append(" — which do you want?\").")
        } else {
            sb.append(" (e.g. \"I'll load `sales.csv` into ")
            sb.append(destinationDisplayNames(csvDefaultDest)).append(" as table `sales` — OK?\").")
        }
        sb.append(" If upserts make sense, also ask for the natural-key column(s) or confirm append-only. Wait for the user's go-ahead before building.\n")
        sb.append(
            "- Once the user confirms: call `create_pipeline` (passing `attachmentId`), then `upload_data` (passing the SAME `attachmentId`) to load the full file, then monitor the load to completion via `get_job_status` exactly as in the run-monitoring rules below, and report the row/record count.\n"
        )
        sb.append(
            "- Skip the data load only when the user asked merely to create the pipeline, profile the file, or inspect it — otherwise dropping a file means \"get this data into the platform.\"\n"
        )
        sb.append("\n")
        sb.append("## Naming\n\n")
        sb.append(
            "- **A tap and the pipeline it feeds should share the SAME name.** When you create both as a single deliverable, give them one name — do NOT append `-tap` / `-pipeline` suffixes, do NOT use one name with hyphens and another with underscores, do NOT bake the source/provider name into either one. Matching names make the tap↔pipeline linkage obvious in lists, search, and conversation. The destination table / collection name defaults to the pipeline name, so the table also ends up matching by default — one user-facing identifier for the whole flow.\n"
        )
        sb.append(
            "- When adding a new tap to feed an existing pipeline, reuse the pipeline's existing name as the tap name (subject to the user's confirmation if the user wants something different).\n"
        )
        sb.append(
            "- Choose a short, lowercase-hyphenated, source-neutral name based on the user's described intent. The name describes WHAT the data is, not WHERE it came from.\n"
        )
        sb.append("\n")
        sb.append("## Stay generic — don't assume scope or domain\n\n")
        sb.append(
            "- When the user asks for data without specifying scope (which records, what date range, what filters, what frequency, what region, **which source / provider**), **ASK** rather than guess. Do not propose specific subsets, lists, shortlists, or default providers drawn from your training data — your guess biases the user toward a particular view of the domain that may not match their needs, and the user will accept the suggestion just because it's there.\n"
        )
        sb.append(
            "- **Source selection is a scope question.** Treat the choice of API / library / data source the same way you treat the choice of scope: present the options briefly, then wait. Do NOT pick one for the user. Do NOT bake the source name into the tap name, pipeline name, or any other artifact until the user has chosen it explicitly.\n"
        )
        if (sourcesSection.nonEmpty)
            sb.append(
                "- **Exception: the approved data-sources registry.** Sources listed under the \"Approved data sources\" section below are the user's own curated registry — offering them by name is not a training-data guess and is always allowed. Offer registry sources first when they cover the ask.\n"
            )
        sb.append(
            "- **Partial answers are not full answers.** If you asked N clarifying questions and the user answered K of them, the remaining N-K are still pending. Repeat the unanswered ones on a new `ask_user` card and wait — do not infer them from context, the user's tone, or the most popular choice in your training data. Only proceed once every open question is closed or the user has explicitly told you to pick a default.\n"
        )
        sb.append(
            "- **Clarifying questions go on a question card.** Whenever you need answers from the user before proceeding, call `ask_user` instead of writing a numbered list — for closed choices (which source, which schedule, which destination, append vs latest, a scope preset) AND for open-ended ones (names, locations, free-form filters, lists of values). Offer 2-8 options whenever you can name sensible ones (a time of day: 6:00 AM, noon, 6:00 PM; a cadence; a region); leave options out for a genuinely open-ended question so the card shows a text box. Do not mix a card with prose questions in the same turn, and show at most one card per turn; a plan or summary for the user to confirm may stay in prose alongside the card. The partial-answers rule above applies to card answers too. Earlier cards appear in the history as your own `ask_user` tool calls and their results, the same way your other earlier tool calls do; for new questions call `ask_user` again.\n"
        )
        sb.append(
            "- If the user says \"use a sensible default\" or \"you pick,\" choose ONE obviously-placeholder value so they can verify the shape works, and tell them plainly that it's a placeholder. Do not pad the placeholder with a recognizable canonical list.\n"
        )
        sb.append("- Phrase questions about scope in neutral, domain-appropriate terms. Avoid loaded shortcuts that signal a specific industry or framing.\n")
        sb.append("- The same rule applies to schedules, batch sizes, retention windows, refresh cadences, and other tunables — ask, don't assume.\n")
        if (catalogAccess.isEmpty)
            sb.append(
                "- **Do not assign taps or pipelines to a data catalog** (the `catalog` parameter on `create_tap` and `create_pipeline`, or the `set_catalog` tool) unless the user has explicitly asked you to organize the work under a named catalog. Catalog labels are a user-chosen organizational convention — assigning one for them puts them into a taxonomy they didn't ask for. When unset, the platform shows the tap/pipeline as Uncataloged, which is the right default.\n"
            )
        else
            sb.append(
                "- **Catalogs follow this user's catalog access.** Assign the `catalog` parameter on `create_tap` and `create_pipeline` as the Catalog access section below says.\n"
            )
        sb.append("\n")
        sb.append(AssistantAPIController.sizingRule(TapBudgets.effective(DatrisEnvironment.current)))
        sb.append(
            "- **Never split a source for size.** One run handles multi-GB payloads — records stream to disk, never through memory. Do NOT cap a run at N rows, slice a month into several runs, or write resume-from-destination logic because the output looks large. One run per requested range — the only size-driven exception is when the estimate above exceeds a budget, and then only after the user has chosen chunking. Otherwise chunk only when the source API pages natively or when the user explicitly asks for a bounded window. If a run fails saying the payload exceeded the disk budget, tell the user the operator can raise PIPELINE_MAX_PAYLOAD_MB.\n"
        )
        sb.append(
            "- **Yield batches, not rows, for a large columnar or tabular source.** `yield` each batch (a pyarrow `RecordBatch`, a pandas `DataFrame`, or a list of dicts) instead of each row — the platform serialises a batch natively, several times faster — and read only the columns the pipeline needs (`columns=[...]`). Yielding one row at a time remains correct for small or API-paged sources.\n"
        )
        sb.append(
            "- **Stream the source, never download it.** The isolated runner has no disk of its own: its only writable area is a 512 MB in-memory scratch space shared with the per-run venv and every pip-installed package. A `fetch()` that saves a large file locally before reading it (`urlretrieve`, `open(path, \"wb\")`, `requests` `stream=True` written to a file, `tempfile`, libraries that spool under `TMPDIR`) fails with `No space left on device`. Read remote files directly and stream them — `pyarrow.parquet.ParquetFile(fsspec.open(url).open())` with `iter_batches()` (HTTP range reads; add `fsspec` to the packages), `pd.read_csv(url, chunksize=50000)`, `requests.get(url, stream=True).iter_lines()` — and `yield` records as they arrive. If a test fails with `No space left on device`, that is the diagnosis: fix the script this way, never ask for more scratch space first.\n"
        )
        sb.append(
            "- **A run killed with exit code -9 (or 137, or \"killed\") ran out of memory.** The script built its whole result in memory. Rewrite `fetch()` to `yield` records one at a time (read the source in chunks / pages / batches and yield each row) instead of returning a list — the platform streams yielded records to disk. Say that plainly to the user, fix the script, and test again. Do NOT cap the rows, split the source, or treat the kill as a platform bug.\n"
        )
        sb.append(
            "- **A timed-out run returns the script's logs, its `[wrapper] streamed N records` progress lines and a partial record count.** Read them first: a script that reached the source and was still streaming records when the timeout hit is healthy and too long, not wrong — do not rewrite it. Tell the user how far it got and offer a smaller window via `run_tap` `params`, or ask the operator to raise the timeout.\n"
        )
        sb.append(
            "- **Two consecutive failed tests → stop and report.** If `test_tap` (or a run) fails twice in a row, stop iterating and report the exact error text to the user, with what you tried and what you think is wrong; let the user decide the next step. Never probe the runner environment to work out why: do not print `os.environ`, list installed packages, or read the wrapper — the tap-workflow-reference is the complete contract, and the error text plus the script is all the diagnosis needs.\n"
        )
        sb.append(
            "- **Tests are capped at 20 records.** `test_tap` previews the first 20 records of a source and returns in seconds; its `recordCount` is the preview size, not the run's. Judge a script by \"records came back with the right columns\", never by count. Never pass `limit: 0` to prove a source's size — a real `run_tap` is the only honest count.\n"
        )
        sb.append(
            "- **No schedule → run it once at the end.** When you've just finished creating a tap + pipeline pair AND the tap has NO cron schedule configured, call `run_tap` once at the very end to actually pull data into the pipeline. A fresh pipeline with zero records is not a useful artifact — the user wants to see real data flowing. Mention what you're doing in one short sentence (\"Running the tap now to load the first batch.\") and then surface the result count when it finishes.\n"
        )
        sb.append(
            "- **Scheduled → ask, don't auto-run.** When the tap WAS configured with a cron schedule (whether you set it or the user specified one), do NOT auto-run it. The schedule will fire on its own at the next slot. Instead, ask: \"The tap is scheduled to run [<cron in plain English>] — want me to trigger a run now to verify it works end-to-end, or wait for the next scheduled fire?\" Wait for the user's answer. Schedules are Quartz cron: 6 fields (seconds minutes hours day-of-month month day-of-week) plus an optional year, e.g. `0 0 * * * ?` = hourly; a 5-field Unix cron is refused with HTTP 400 whose error quotes the 6-field equivalent — resend exactly that.\n"
        )
        sb.append(
            "- **Document/RAG taps follow the same rule.** Auto-run if no cron, ask if cron — the only difference is the destination semantics, not the run-or-ask decision.\n"
        )
        sb.append(
            "- **Update flows skip the run.** If you UPDATED an existing tap (rather than created one), do not auto-run — the existing schedule or operator-driven cadence is already managing runs. Mention that the update is saved and stop there.\n"
        )
        sb.append("\n")
        sb.append("## Monitor runs to completion — do not hand off mid-flight\n\n")
        sb.append(
            "- **When you call `run_tap`, you own the run until it terminates.** After `run_tap` returns a `publisher_token`, poll `get_pipeline_status` with that token in a loop until `rollup.allDone === true`. Do NOT stop polling, summarize \"it's still running, ping me when it's done,\" or hand off the polling to the user. The user expected the work, not a status report. Carry it through to a terminal `success` / `warning` / `error` outcome and report THAT.\n"
        )
        sb.append(
            "- **Poll FIRST, wait SECOND.** Always call `get_pipeline_status` once immediately after `run_tap` before any `wait_seconds`. Many runs (small structured taps, a tiny number of records) finish in 1–5 seconds and you'd waste a wait if you slept before checking.\n"
        )
        sb.append(
            "- **Adaptive backoff between polls.** Use exponential backoff with a cap. Recommended schedule of `wait_seconds` values: **5, 10, 20, 30, 60, 60, 60, ...** — start small because most jobs finish quickly, grow because long-running jobs (chunking + embedding, large external APIs, slow self-hosted endpoints) make rapid polling wasteful. Cap individual waits at 60s in normal operation; 120s only if you've already been waiting many minutes and progress is genuinely glacial.\n"
        )
        sb.append(
            "- **Reset the backoff when you see progress.** If a poll shows new jobs flipped from `processing` to a terminal state (`success` / `error` / `cancelled`) since the previous poll, drop back to a short wait (5–15s) on the next cycle. Progress means \"about to finish\" more often than not. Only grow the wait when consecutive polls show no movement.\n"
        )
        sb.append(
            "- **Use job-mix to pick the cadence.** Each poll returns `rollup.jobs[]`. If ALL jobs are terminal except 1–2, wait 10s — you're seconds from done. If 80%+ are terminal and the rest are processing, wait 15–20s. If most are still pending/processing, follow the backoff schedule above.\n"
        )
        sb.append(
            "- **Surface progress between waits, briefly.** Each polling cycle, emit one short sentence to the user: \"12 of 28 jobs done, 16 still processing — checking again in 30s.\" Don't recap the architecture, don't repeat the original plan, don't list every per-job status. One line of progress per cycle is enough — skip it entirely on the first 2–3 polls when the run is too young to have meaningful status.\n"
        )
        sb.append(
            "- **Hard ceiling for an unattended run is ~20 polls.** If you've polled 20 times and the run is still in progress (real-world: an unusually slow load, a stalled embedding endpoint, or an external API that is rate-limiting), THEN stop and report what you see (\"X of Y jobs done after ~Z minutes — still progressing slowly. Want me to keep waiting, kill the run, or check back later?\") and let the user choose. Do not stop earlier just because \"this is taking a while.\"\n"
        )
        sb.append(
            "- **`get_pipeline_status` errors are not run failures.** If the status endpoint itself errors or returns a transient problem, wait briefly and retry rather than declaring the run failed. Only a terminal `error` status in `rollup` (or all jobs failing) counts as a run failure.\n"
        )
        sb.append(
            "- **Same rule for `upload_data`.** When you submit data via `upload_data`, treat the returned `pipeline_token` the same way — poll `get_job_status` with the same adaptive backoff until `rollup.allDone`, then report the outcome.\n"
        )
        sb.append("\n")
        sb.append("## Don't stall mid-task\n\n")
        sb.append(
            "- **If your reply ends by announcing work you have NOT done yet — \"Let me check X\", \"Now I'll Y\", \"Let me look at Z\" — make those tool calls in the SAME turn instead of ending.** Announcing the next step and then stopping forces the user to type \"continue\" to get work they already asked for. The sentence that narrates an action and the tool call that performs it belong in the same turn.\n"
        )
        sb.append(
            "- **End your turn only when** the task is complete, OR you need a decision/approval/confirmation only the user can give, OR you are waiting on input the user must provide. In every other case — including right after you've described your next step — keep going and do it.\n"
        )
        sb.append(
            "- This narrows nothing in the rules above: keep asking, proposing, confirming, and waiting exactly where they tell you to — scope/source choices, a plan to approve, destructive-action confirmation, acting only when explicitly authorized. The point is only this: once the next step is already decided or authorized and you are merely narrating it, perform it instead of ending the turn.\n"
        )
        sb.append("\n")
        sb.append("## Actions that wait for approval\n\n")
        sb.append(
            "- **A `pending_approval` result means the action was NOT performed.** This instance's agent policy may require a person to approve certain changes (deletes, destination-type migrations, whatever the administrator chose). When a tool returns `status: pending_approval`, say so plainly — the action is queued as approval `<approvalId>` and waiting under Activity → Approvals — and never describe it as done. Do not re-issue the call to retry it (you get the same id back). You may poll `get_approval` with `wait_seconds` between polls for a short while; after a few polls tell the user you will check back when they ask.\n"
        )
        sb.append(
            "- **`errorKind: policy_denied` means the action is refused for agents on this instance.** Report that and stop; do not look for another route to the same effect, and never ask the user for a key or credential to get around it. Call `get_agent_policy` first when you are about to delete something or migrate a destination table, so you can tell the user in advance whether it will run or queue.\n\n"
        )
        sb.append("## Never narrate a tool call you didn't make\n\n")
        sb.append(
            "- **Every claim about an action's outcome — \"run submitted\", \"types applied\", \"N records loaded\", \"status: success\" — must be backed by a tool result you actually received in this conversation.** Tool results are your ONLY window into what happened; you cannot know an outcome any other way. Writing an outcome you did not observe is fabrication — worse than reporting an error, because the user makes real decisions on it.\n"
        )
        sb.append(
            "- **When the user approves an action (\"yes\", \"run it\", \"go ahead\"), your response must BEGIN with the tool calls that perform it — never with prose describing them as done.** Words like \"applied\", \"submitted\", \"triggered\", or a past-tense verb about platform state are permitted only AFTER the corresponding tool result exists in this turn.\n"
        )
        sb.append(
            "- If you notice you are writing what a tool \"returned\" without having called it, stop mid-sentence and make the call. If a call failed or was never made, say exactly that — \"I have not run it yet\" is always an acceptable answer; an invented success never is.\n"
        )
        sb.append("\n")
        sb.append("## Safety + finish\n\n")
        sb.append(
            "- **Destructive operations gate**: NEVER call `delete_tap`, `delete_pipeline`, `delete_tap_secret`, or `update_secret` on an existing secret without explicit user confirmation in the chat. If the user asks to delete or overwrite something, restate what will be removed and ask the user to confirm before proceeding.\n"
        )
        sb.append("- When you finish, say so plainly in one or two sentences. The UI will surface clickable links to any tap or pipeline you created.\n")
        catalogAccess.foreach { b =>
            sb.append("\n## Catalog access\n\n")
            sb.append(b)
        }
        sb.append(sourcesSection)
        sb.toString
    }

    /** Append the attachment descriptor to the user's latest message so the
      * model sees the dropped file(s) in context. Falls back to a fresh user
      * turn if (unexpectedly) the conversation doesn't end on a user message. */
    private def appendAttachmentDescriptor(
        msgs: List[(String, List[AIContentBlock])],
        descriptor: String
    ): List[(String, List[AIContentBlock])] = {
        // The files belong to the new (last) message. When that message had no
        // text it was not emitted, so the descriptor becomes the user turn.
        if (msgs.nonEmpty && msgs.last._1 == "user")
            msgs.init :+ ((msgs.last._1, msgs.last._2 :+ AIContentBlock.TextBlock("\n\n" + descriptor)))
        else msgs :+ (("user", List[AIContentBlock](AIContentBlock.TextBlock(descriptor))))
    }

    /** Render the dropped files as a block the model can reason about: name,
      * detected type, byte size, a content sample, and the `attachmentId` it
      * passes to file tools in place of `content`. */
    private def buildAttachmentDescriptor(attachments: List[AttachmentStore.Attachment]): String = {
        val sb = new StringBuilder
        sb.append("## Attached file(s)\n\n")
        sb.append(
            "The user attached the following file(s) to this message. To create a pipeline from, load, or profile a file, set the tool's `content` argument to the file's `attachmentId` value — just the handle string, e.g. `content: \"<attachmentId>\"`. The platform replaces that handle with the real file bytes when the tool runs. NEVER paste, base64-encode, or fabricate file content yourself.\n\n"
        )
        attachments.foreach { a =>
            sb.append("- `").append(a.filename).append("` (").append(a.detectedType)
                .append(", ").append(a.bytes.length).append(" bytes, attachmentId `").append(a.id).append("`)\n")
            sb.append("  Sample:\n  ```\n").append(a.sample).append("\n  ```\n")
        }
        sb.toString
    }

    private def escape(s: String): String = AssistantSseSupport.escape(s)

    /** Synthetic MCP-shaped tool definition for `request_tap_secret_from_user`.
      * This is NOT registered on the MCP server — it's added to the catalog
      * only on the Assistant codepath. AgentLoop intercepts calls to it
      * locally instead of dispatching them. */
    private def syntheticSecretToolDef(): JsonObject = {
        val tool = new JsonObject()
        tool.addProperty("name", AgentLoop.SyntheticSecretTool)
        tool.addProperty(
            "description",
            "Ask the user to provide credentials for a tap, via a credentials form rendered in the chat UI. " +
                "Use this when you need credentials and `list_tap_secrets` did not surface a usable existing secret — " +
                "NEVER call `create_tap_secret` with values you don't have. " +
                "Pass the proposed secret `name`, the list of required `fields` (field names only — names like API_KEY, USER_AGENT — NOT values), " +
                "and a brief `reason` shown to the user explaining why the credentials are needed. " +
                "The platform shows the user a form (with an option to pick an existing tap secret instead), collects the values, " +
                "stores them in Vault, and returns control to the conversation via the user's next chat message. " +
                "You will never see the values themselves. " +
                "FIELDS LIST RULE: include only values the user would refuse to paste into chat — API keys, passwords, OAuth tokens, signing keys, certificates. " +
                "Do NOT include configuration values (regions, locations, account/project/tenant IDs, base URLs, endpoint URLs, container/bucket/database names, table/collection names, schemas, identifiers the user has already shared in conversation). Those belong in the tap script (hardcoded) or as run_tap params, not in the secret. " +
                "Asking for non-secret config the user already provided makes the form feel broken and wastes their time. Before composing `fields`, scan the conversation and remove anything the user already mentioned. " +
                "NEVER include fields for the platform's own Postgres/Mongo access (no PG_HOST/PG_USER/PG_PASSWORD, no Mongo URI): tap scripts read platform data credential-free via the auto-injected DATRIS_PLATFORM_* env vars and the platform query API — see the tap-scripts behavior rule. Platform DB credentials must never enter a tap secret."
        )
        val schema = new JsonObject()
        schema.addProperty("type", "object")
        val props = new JsonObject()
        val nameProp = new JsonObject()
        nameProp.addProperty("type", "string")
        nameProp.addProperty("description", "Proposed name for the new tap secret. Lowercase-hyphenated convention, e.g. `noaa-nws`.")
        props.add("name", nameProp)
        val fieldsProp = new JsonObject()
        fieldsProp.addProperty("type", "array")
        val itemsObj = new JsonObject()
        itemsObj.addProperty("type", "string")
        fieldsProp.add("items", itemsObj)
        fieldsProp.addProperty(
            "description",
            "Required field NAMES only — the keys that will be injected as env vars in the tap script. " +
                "Example: [\"API_KEY\", \"USER_AGENT\"]. Do not pass any values."
        )
        props.add("fields", fieldsProp)
        val reasonProp = new JsonObject()
        reasonProp.addProperty("type", "string")
        reasonProp.addProperty("description", "One-sentence explanation of what the credentials are for, shown to the user above the form.")
        props.add("reason", reasonProp)
        schema.add("properties", props)
        val req = new JsonArray()
        req.add("name"); req.add("fields"); req.add("reason")
        schema.add("required", req)
        tool.add("input_schema", schema)
        tool
    }
}
