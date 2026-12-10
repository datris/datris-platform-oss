package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.gson.{JsonArray, JsonObject, JsonParser}
import ai.datris.config.TenantInterceptor
import ai.datris.model.{AIConfig, DatrisException}
import ai.datris.util.AIUtil.{AIContentBlock, AIStreamEvent, AIToolResponse}
import org.slf4j.{Logger, LoggerFactory}

/** Drives the in-product Assistant's tool-use loop.
  *
  * One call to `run` corresponds to one user turn. Internally we may iterate
  * many times: each iteration is an LLM call that may emit text + thinking +
  * tool_use blocks. If any tool_use blocks are present we execute them via
  * MCPClient, append the assistant turn (verbatim — including thinking blocks
  * for reasoning continuity) and a tool_result user turn, and recurse. We stop
  * when the model returns only text/thinking (no more tools to call) or we hit
  * `maxIterations`.
  *
  * Events from each iteration are pushed to `sink` as they happen so the UI
  * can render thinking, tool calls, and prose in real time.
  */
object AgentLoop {
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    /** Per-iteration / per-loop events surfaced to the UI as SSE. AIStreamEvent
      * deltas are forwarded directly; this trait wraps loop-level signals
      * (tool-result, done, error) that AIStreamEvent doesn't model. */
    sealed trait LoopEvent
    object LoopEvent {
        case object IterationStart extends LoopEvent
        case class ThinkingDelta(text: String) extends LoopEvent
        case class TextDelta(text: String) extends LoopEvent
        case class ToolUseStart(id: String, name: String) extends LoopEvent

        /** Progress while the model composes a tool call's input — the UI shows
          * a live size counter on the running tool card. */
        case class InputDelta(id: String, chars: Int) extends LoopEvent
        case class ToolUseComplete(id: String, name: String, input: JsonObject) extends LoopEvent
        case class ToolResult(id: String, name: String, result: String, isError: Boolean) extends LoopEvent

        /** Synthetic tool: agent is asking the user to provide a tap secret via a UI
          * form. The UI renders an inline credentials form on the matching tool card.
          * The loop ends after this so the user can submit; their next chat message
          * resumes the conversation. */
        case class SecretRequest(id: String, secretName: String, fieldNames: List[String], reason: String) extends LoopEvent

        /** Synthetic tool: agent is asking the user 1-4 closed-choice questions.
          * The UI renders an inline question card on the matching tool card. The
          * loop ends after this so the user can answer; their next chat message
          * (`header: answer` lines, or prose) resumes the conversation.
          * `questions` is already validated and normalised by `askUserQuestionsOf`. */
        case class AskUser(id: String, questions: JsonArray) extends LoopEvent

        /** Synthetic tool: the Assistant proposes data-quality checks or
          * transformations for the user to confirm before `create_pipeline`.
          * The UI renders an editable list card on the matching tool card. The
          * loop ends after this so the user can confirm; their confirmed list
          * (numbered lines, or prose) arrives as the next chat message.
          * `kind` is `data_quality` or `transformation`; `items` is already
          * validated and normalised by `ruleProposalOf` (`{text, column?}`). */
        case class RuleProposal(id: String, kind: String, pipeline: String, items: JsonArray) extends LoopEvent

        /** `propose_pipeline_schema` returned a schema proposal. The Assistant UI
          * renders it as an inline card (preview rows, then a type grid unless
          * `typeGrid` is false) on the matching tool card. Only when `typeGrid`
          * is true does the loop end so the user can confirm (their confirmation
          * arrives as the next chat message); a preview-only card
          * (`typeGrid` false) is informational and the turn continues with the
          * raw result. `fields` is empty for a vector-store proposal and
          * `preview` carries at most [[SchemaProposalPreviewRows]] rows.
          * `recordsTruncated`: the tap produced more rows than the test
          * returned, so the card's "Pull more rows" has more to fetch. */
        case class SchemaProposal(
            id: String,
            tap: String,
            typeGrid: Boolean,
            sampleRowCount: Int,
            fields: JsonArray,
            preview: JsonArray,
            recordsTruncated: Boolean = false
        ) extends LoopEvent

        /** Transient system message — surfaced to the user as a small inline note,
          * not as part of the assistant's textual response. Currently used to tell
          * the user when the model was downgraded mid-request (e.g., Opus → Sonnet
          * after sustained `overloaded_error` from Anthropic). */
        case class Notice(message: String) extends LoopEvent

        /** A mutating Configuration-chat tool was called without a confirmation
          * token. The executor answered `needs_confirmation` with a one-shot
          * token bound to the exact input; the UI renders Confirm / Cancel on
          * the matching tool card. Emitted before that call's ToolResult. */
        case class ConfirmRequest(id: String, tool: String, summary: String, token: String) extends LoopEvent

        /** The model call failed and is being retried (`attempt` of `max`).
          * Whatever the failed attempt streamed this iteration — text,
          * thinking, tool_use cards — is void: the UI drops it back to the
          * iteration's start and shows a transient "retrying" status that the
          * retried stream replaces. No tool from the failed attempt ran (tools
          * only execute after a complete response; see `run`). */
        case class Retrying(attempt: Int, max: Int, reason: String) extends LoopEvent
        case object Done extends LoopEvent
        case class Error(message: String) extends LoopEvent
    }

    /** The synthetic tool name the agent calls to ask the user for credentials.
      * Handled by AgentLoop directly — NOT dispatched to the MCP server. */
    val SyntheticSecretTool: String = "request_tap_secret_from_user"

    /** The synthetic tool name the Assistant calls to show a question card.
      * Handled by AgentLoop directly — NOT dispatched to the MCP server. Only
      * the Assistant registers it. */
    val SyntheticAskUserTool: String = "ask_user"

    /** What the model sees after a question card is shown; the loop then ends
      * so the user can answer. */
    private[datris] val AskUserWaitingText: String =
        "Question card displayed to the user. Their answers arrive as the next user message as `header: answer` lines; they may also reply in prose. Wait for their reply."

    /** The synthetic tool name the Assistant calls to show a data-quality /
      * transformation proposal card. Handled by AgentLoop directly — NOT
      * dispatched to the MCP server. Only the Assistant registers it. */
    val SyntheticRuleProposalTool: String = "propose_pipeline_rules"

    /** What the model sees after a rule-proposal card is shown; the loop then
      * ends so the user can confirm. */
    private[datris] val RuleProposalWaitingText: String =
        "Proposal card displayed to the user. Their confirmed list arrives as the next user message as numbered lines, or they may reply in prose. Wait for their reply."

    private val RuleProposalKinds: Set[String] = Set("data_quality", "transformation")
    private val RuleProposalMaxItems: Int = 20

    /** The MCP tool whose `schema_proposal` result the Assistant shows as an
      * inline type-grid card. */
    val SchemaProposalTool: String = "propose_pipeline_schema"

    /** Most preview rows a schema-proposal card carries. */
    val SchemaProposalPreviewRows: Int = 5

    /** What the model sees after a type-grid schema-proposal card
      * (`typeGrid` true) is shown; the loop then ends so the user can confirm.
      * A preview-only card feeds the model the trimmed raw result instead. */
    private[datris] val SchemaProposalWaitingText: String =
        "The proposal is shown to the user as a type grid; their confirmation arrives as the next message. Wait for their reply."

    private val AskUserMaxQuestions: Int = 4
    private val AskUserMinOptions: Int = 2
    private val AskUserMaxOptions: Int = 8
    private val AskUserMaxHeader: Int = 12

    /** The only `kind` an `ask_user` question may carry: marks the question
      * that asks where data should land
      * (plans/stories/assistant-destination-card-not-set-up.md). */
    private[datris] val AskUserKindDestination: String = "destination"

    /** What the model sees after a secret form is shown; the loop then ends so
      * the user can act. */
    private[datris] val SecretRequestWaitingText: String =
        "Credentials request displayed to the user. The user's next message will tell you whether they provided a new secret, picked an existing one, or declined. Wait for their reply before continuing."

    /** Tools whose `content` (base64 file bytes) we resolve from a staged
      * attachment when the model passes an `attachmentId` instead. The model
      * can't emit a real file's bytes, so it references the staged handle and
      * we substitute the bytes here, right before dispatching to MCP. */
    private val AttachmentTools: Set[String] = Set("create_pipeline", "upload_data", "profile_data", "upload_config")

    /** Max consecutive auto-continues after a max_tokens cutoff before yielding to
      * the user, so a genuinely unbounded answer can't loop indefinitely. */
    private val MaxAutoContinues: Int = 3

    /** Strip thinking blocks that lack a signature before replaying the assistant
      * turn back to Anthropic. A complete thinking block always carries a
      * signature; an unsigned one only appears when max_tokens truncated the turn
      * mid-reasoning, and Anthropic rejects unsigned thinking blocks with a 400.
      * If stripping leaves the turn empty, substitute a minimal text block so the
      * assistant turn stays well-formed. */
    private def sanitizeForReplay(content: List[AIContentBlock]): List[AIContentBlock] = {
        val filtered = content.filter {
            case t: AIContentBlock.ThinkingBlock => t.signature != null && t.signature.trim.nonEmpty
            case _ => true
        }
        if (filtered.isEmpty) List(AIContentBlock.TextBlock("…")) else filtered
    }

    /** Run the agent loop until completion. Blocks until done; emits events to
      * `sink` along the way. */
    def run(
        aiConfig: AIConfig,
        system: String,
        userMessages: Seq[(String, String)],
        toolDefs: List[JsonObject],
        apiKey: String,
        enableThinking: Boolean,
        maxIterations: Int,
        maxTokensPerCall: Int,
        cancelled: () => Boolean,
        sink: LoopEvent => Unit,
        attachments: Map[String, (String, Array[Byte])] = Map.empty,
        execute: (String, JsonObject) => String = null,
        messageBlocks: List[(String, List[AIContentBlock])] = null,
        schemaProposalCards: Boolean = false,
        callModel: (List[(String, List[AIContentBlock])], AIStreamEvent => Unit) => AIToolResponse = null
    ): Unit = {
        // Tool dispatch. Defaults to the MCP catalog; the Configuration chat
        // passes its own executor (Datris-defined tools, confirmation tokens).
        val dispatch: (String, JsonObject) => String =
            if (execute != null) execute else (n: String, i: JsonObject) => MCPClient.callTool(n, i, apiKey)

        // Materialize the initial message list as content-block messages. We
        // grow it as iterations produce assistant turns + tool_result user turns.
        // A caller that already has content blocks (the Assistant replays past
        // question cards as tool_use/tool_result pairs) passes `messageBlocks`
        // and they are used as-is.
        var messages: List[(String, List[AIContentBlock])] =
            if (messageBlocks != null) messageBlocks
            else userMessages.toList.map {
                case (role, text) => (role, List(AIContentBlock.TextBlock(text)))
            }

        // Convert MCP tool definitions to Anthropic's {name, description, input_schema}
        // shape. MCP already uses inputSchema (camelCase) — we just rename to input_schema
        // and pick the fields Anthropic accepts.
        val anthropicTools: List[JsonObject] = toolDefs.map(mcpToAnthropicTool)

        try {
            var iter = 0
            var continue = true
            // Consecutive auto-continues triggered by max_tokens cutoffs. Bounded so a
            // pathologically long answer can't loop forever; reset whenever the model
            // makes real progress (emits a tool call).
            var autoContinues = 0
            // Model iterations in a row whose tool calls failed because the
            // user store could not be read to check the acting user, with no
            // successful tool call since. Several such failures in one batch
            // count once; a successful tool call resets it.
            var userStoreStreak = 0
            while (continue && iter < maxIterations && !cancelled()) {
                iter += 1
                var userStoreCountedThisIteration = false
                sink(LoopEvent.IterationStart)

                // Tools execute only below, after this call has returned a
                // COMPLETE response. A call that fails mid-stream (and is
                // retried inside callWithRetryAndFallback) has run no tool:
                // its streamed tool_use blocks were only shown, never
                // dispatched, so a retry cannot run a tool twice.
                val response: AIToolResponse =
                    if (callModel != null) callModel(messages, streamSinkAdapter(sink))
                    else callWithRetryAndFallback(
                        aiConfig = aiConfig,
                        system = system,
                        messages = messages,
                        tools = anthropicTools,
                        enableThinking = enableThinking,
                        maxTokens = maxTokensPerCall,
                        sink = streamSinkAdapter(sink),
                        cancelled = cancelled,
                        notice = (msg: String) => sink(LoopEvent.Notice(msg)),
                        retrying = (a: Int, m: Int, r: String) => sink(LoopEvent.Retrying(a, m, r))
                    )

                if (cancelled()) {
                    sink(LoopEvent.Error("Cancelled by user"))
                    return
                }

                // Append the assistant turn (preserves thinking signatures for
                // Anthropic reasoning continuity). On Anthropic, drop any thinking
                // block missing a signature — a turn cut off mid-reasoning by
                // max_tokens yields an unsigned thinking block, which the next
                // request would reject with a 400.
                val assistantContent =
                    if (aiConfig.provider != null && aiConfig.provider.toLowerCase == "anthropic")
                        sanitizeForReplay(response.content)
                    else response.content
                messages = messages :+ ("assistant", assistantContent)

                // If the model wants to use tools, execute each one and append a
                // user turn with tool_result blocks. Otherwise we're done — UNLESS
                // the turn was cut off at the output-length limit, in which case we
                // auto-continue (bounded) instead of silently returning control to
                // the user, who would otherwise have to type "continue".
                val toolUses = response.content.collect { case t: AIContentBlock.ToolUseBlock => t }
                if (toolUses.isEmpty) {
                    if (response.stopReason == "max_tokens" && autoContinues < MaxAutoContinues) {
                        autoContinues += 1
                        sink(LoopEvent.Notice("Response reached the length limit — continuing automatically…"))
                        messages = messages :+ (
                            "user",
                            List[AIContentBlock](AIContentBlock.TextBlock(
                                "Your previous response was cut off at the output length limit. " +
                                    "Continue exactly where you left off — do not repeat what you already said."
                            ))
                        )
                    } else {
                        continue = false
                    }
                } else {
                    autoContinues = 0
                    var stopAfterBatch = false
                    // Set when a tool failure means the run cannot go on for
                    // its user: the remaining tools of the batch are not
                    // dispatched and the model is not called again.
                    var endRun: Option[String] = None
                    // Lazy: each tool is dispatched only after the previous one's
                    // outcome is known, so nothing runs once `endRun` is set.
                    val resultBlocks = toolUses.iterator.takeWhile(_ => endRun.isEmpty).map { t =>
                        if (cancelled()) {
                            AIContentBlock.ToolResultBlock(t.id, "Cancelled by user", isError = true)
                        } else if (t.name == SyntheticSecretTool) {
                            // Synthetic tool — intercept rather than dispatch to MCP.
                            // Emit a SecretRequest event so the UI can render an inline
                            // form; record a synthetic tool_result so the message
                            // history stays well-formed for Anthropic's pairing rule;
                            // end the loop after this batch so the user can act.
                            val secretName = if (t.input.has("name")) t.input.get("name").getAsString else ""
                            val reason = if (t.input.has("reason")) t.input.get("reason").getAsString else ""
                            val fieldNames: List[String] =
                                if (t.input.has("fields") && t.input.get("fields").isJsonArray) {
                                    val arr = t.input.getAsJsonArray("fields")
                                    val buf = scala.collection.mutable.ListBuffer.empty[String]
                                    val it = arr.iterator()
                                    while (it.hasNext) buf += it.next().getAsString
                                    buf.toList
                                } else Nil
                            sink(LoopEvent.SecretRequest(t.id, secretName, fieldNames, reason))
                            stopAfterBatch = true
                            AIContentBlock.ToolResultBlock(t.id, SecretRequestWaitingText, isError = false)
                        } else if (t.name == SyntheticAskUserTool) {
                            // Synthetic tool — intercept. A valid call shows the
                            // question card and ends the loop after this batch; a
                            // malformed call is an error tool result (no card) and
                            // the loop continues so the model can fix it.
                            askUserQuestionsOf(t.input) match {
                                case Right(questions) =>
                                    sink(LoopEvent.AskUser(t.id, questions))
                                    // Close the tool card for UIs that predate the
                                    // ask_user event (they would otherwise show it as
                                    // still composing); the current UI keeps the card's
                                    // question state and only takes the ✓.
                                    sink(LoopEvent.ToolResult(t.id, t.name, AskUserWaitingText, isError = false))
                                    stopAfterBatch = true
                                    AIContentBlock.ToolResultBlock(t.id, AskUserWaitingText, isError = false)
                                case Left(msg) =>
                                    val err = s"Invalid ask_user call: $msg"
                                    sink(LoopEvent.ToolResult(t.id, t.name, err, isError = true))
                                    AIContentBlock.ToolResultBlock(t.id, err, isError = true)
                            }
                        } else if (t.name == SyntheticRuleProposalTool) {
                            // Synthetic tool — intercept, same shape as ask_user:
                            // a valid call shows the proposal card and ends the
                            // loop after this batch; a malformed call is an error
                            // tool result and the loop continues.
                            ruleProposalOf(t.input) match {
                                case Right(proposal) =>
                                    sink(proposal.copy(id = t.id))
                                    sink(LoopEvent.ToolResult(t.id, t.name, RuleProposalWaitingText, isError = false))
                                    stopAfterBatch = true
                                    AIContentBlock.ToolResultBlock(t.id, RuleProposalWaitingText, isError = false)
                                case Left(msg) =>
                                    val err = s"Invalid propose_pipeline_rules call: $msg"
                                    sink(LoopEvent.ToolResult(t.id, t.name, err, isError = true))
                                    AIContentBlock.ToolResultBlock(t.id, err, isError = true)
                            }
                        } else {
                            try {
                                // Substitute staged file bytes for an attachmentId before
                                // dispatching — the model never carries base64 in its tool
                                // input, only the short handle. The SSE tool_use event shows
                                // the model's original input (with attachmentId), so the
                                // bytes never reach the UI transcript either.
                                val toolInput = resolveAttachment(t.name, t.input, attachments)
                                val raw = dispatch(t.name, toolInput)
                                // Only a caller-supplied executor issues confirmation
                                // tokens or secret forms; MCP results pass through
                                // unexamined.
                                val secretRequest = if (execute != null) secretRequestOf(t.id, t.name, raw) else None
                                // A schema proposal becomes an inline type-grid
                                // card, only for a caller whose UI renders it
                                // (the Assistant); other chats see the raw result.
                                val schemaProposal =
                                    if (schemaProposalCards && secretRequest.isEmpty) schemaProposalOf(t.id, t.name, raw) else None
                                val result = if (schemaProposal.isDefined) {
                                    sink(schemaProposal.get)
                                    // Close the tool card with the raw proposal for
                                    // UIs that predate the schema_proposal event
                                    // (they keep the JSON tool card); the current
                                    // UI keeps the card's proposal state.
                                    sink(LoopEvent.ToolResult(t.id, t.name, raw, isError = false))
                                    // Only a type-grid card waits for the user; a
                                    // preview-only card continues the turn.
                                    val (modelText, stop) = schemaProposalResult(schemaProposal.get, t.name, raw)
                                    if (stop) stopAfterBatch = true
                                    AIContentBlock.ToolResultBlock(t.id, modelText, isError = false)
                                } else secretRequest match {
                                    case Some(req) =>
                                        // Same as the synthetic secret tool: show the
                                        // form and end the loop after this batch.
                                        sink(req)
                                        stopAfterBatch = true
                                        AIContentBlock.ToolResultBlock(t.id, SecretRequestWaitingText, isError = false)
                                    case None =>
                                        if (execute != null) confirmRequestOf(t.id, t.name, raw).foreach(sink)
                                        sink(LoopEvent.ToolResult(t.id, t.name, raw, isError = false))
                                        AIContentBlock.ToolResultBlock(t.id, ToolResultTrim.trim(t.name, raw), isError = false)
                                }
                                // A successful tool call shows the acting user was checked.
                                userStoreStreak = 0
                                userStoreCountedThisIteration = false
                                result
                            } catch {
                                case e: Exception =>
                                    val msg = "Tool '" + t.name + "' failed: " + e.getMessage
                                    logger.warn("AgentLoop tool failure: " + msg)
                                    sink(LoopEvent.ToolResult(t.id, t.name, msg, isError = true))
                                    FatalToolErrors.kindOf(t.name, e) match {
                                        case Some(FatalToolErrors.UnverifiedUser) =>
                                            endRun = Some(FatalToolErrors.UnverifiedUserMessage)
                                        case Some(FatalToolErrors.UserStoreUnavailable) =>
                                            if (!userStoreCountedThisIteration) {
                                                userStoreStreak += 1
                                                userStoreCountedThisIteration = true
                                            }
                                            if (userStoreStreak >= FatalToolErrors.UserStoreUnavailableLimit)
                                                endRun = Some(FatalToolErrors.UserStoreUnavailableMessage)
                                        case None => ()
                                    }
                                    AIContentBlock.ToolResultBlock(t.id, ToolResultTrim.trim(t.name, msg), isError = true)
                            }
                        }
                    }.toList
                    if (endRun.isDefined) {
                        logger.warn("AgentLoop run ended: the acting user could not be checked")
                        sink(LoopEvent.Error(endRun.get))
                        return
                    }
                    messages = messages :+ ("user", resultBlocks)
                    if (stopAfterBatch) continue = false
                }
            }

            if (cancelled()) {
                sink(LoopEvent.Error("Cancelled by user"))
            } else if (iter >= maxIterations) {
                sink(LoopEvent.Error(
                    "I've used " + maxIterations + " iterations on this turn and need to pause so I don't run away on cost. " +
                        "I haven't failed — I just hit the per-turn iteration cap. " +
                        "Send a follow-up (\"keep going\", \"continue\", or specific next-step instructions) and I'll pick up where I left off."
                ))
                sink(LoopEvent.Done)
            } else {
                sink(LoopEvent.Done)
            }
        } catch {
            case e: DatrisException =>
                logger.warn("AgentLoop error: " + e.getMessage)
                sink(LoopEvent.Error(e.getMessage))
            case e: Exception =>
                logger.warn("AgentLoop unexpected error: " + e.getClass.getSimpleName + ": " + e.getMessage)
                sink(LoopEvent.Error(e.getClass.getSimpleName + ": " + e.getMessage))
        }
    }

    /** Validate and normalise an `ask_user` tool input: 1-4 questions, each
      * with a non-empty header (clipped to 12 chars, then trimmed), a non-empty question,
      * 2-8 options with non-empty labels (description defaults to ""), and
      * `multiSelect` defaulting to false. Left carries the validation message. */
    private[datris] def askUserQuestionsOf(input: JsonObject): Either[String, JsonArray] = {
        def str(o: JsonObject, key: String): String = {
            val e = o.get(key)
            if (e == null || e.isJsonNull || !e.isJsonPrimitive) "" else e.getAsString.trim
        }
        val qe = if (input == null) null else input.get("questions")
        if (qe == null || !qe.isJsonArray) return Left("`questions` must be an array of 1-4 questions")
        val qs = qe.getAsJsonArray
        if (qs.size < 1 || qs.size > AskUserMaxQuestions)
            return Left(s"`questions` must have 1-$AskUserMaxQuestions items (got ${qs.size})")
        val out = new JsonArray()
        var i = 0
        while (i < qs.size) {
            val n = i + 1
            val qEl = qs.get(i)
            if (!qEl.isJsonObject) return Left(s"question $n must be an object")
            val q = qEl.getAsJsonObject
            val header = str(q, "header")
            if (header.isEmpty) return Left(s"question $n is missing a non-empty `header`")
            val question = str(q, "question")
            if (question.isEmpty) return Left(s"question $n is missing a non-empty `question`")
            // Options are optional: none means a free-text question (the card
            // shows only the text box). When present there must be 2-8 —
            // a single option is not a choice.
            val oe = q.get("options")
            if (oe != null && !oe.isJsonNull && !oe.isJsonArray) return Left(s"question $n `options` must be an array")
            val opts = if (oe == null || oe.isJsonNull) new JsonArray() else oe.getAsJsonArray
            if (opts.size != 0 && (opts.size < AskUserMinOptions || opts.size > AskUserMaxOptions))
                return Left(s"question $n must have $AskUserMinOptions-$AskUserMaxOptions options, or none for a free-text answer (got ${opts.size})")
            val outOpts = new JsonArray()
            var j = 0
            while (j < opts.size) {
                val oEl = opts.get(j)
                if (!oEl.isJsonObject) return Left(s"question $n option ${j + 1} must be an object")
                val o = oEl.getAsJsonObject
                val label = str(o, "label")
                if (label.isEmpty) return Left(s"question $n option ${j + 1} is missing a non-empty `label`")
                val no = new JsonObject()
                no.addProperty("label", label)
                no.addProperty("description", str(o, "description"))
                val ex = o.get("exclusive")
                if (ex != null && ex.isJsonPrimitive && ex.getAsJsonPrimitive.isBoolean && ex.getAsBoolean)
                    no.addProperty("exclusive", true)
                outOpts.add(no)
                j += 1
            }
            val ms = q.get("multiSelect")
            val multi = ms != null && ms.isJsonPrimitive && ms.getAsJsonPrimitive.isBoolean && ms.getAsBoolean
            val nq = new JsonObject()
            nq.addProperty("header", header.take(AskUserMaxHeader).trim)
            nq.addProperty("question", question)
            nq.add("options", outOpts)
            nq.addProperty("multiSelect", multi)
            // Optional `kind`: only the string "destination" is kept; any other
            // value or type is dropped without failing the call. Anything else
            // on the question (a server-attached `notSetUp`, UI-held options)
            // never reaches the model.
            val ke = q.get("kind")
            if (ke != null && ke.isJsonPrimitive && ke.getAsJsonPrimitive.isString && ke.getAsString == AskUserKindDestination)
                nq.addProperty("kind", AskUserKindDestination)
            out.add(nq)
            i += 1
        }
        Right(out)
    }

    /** Validate and normalise a `propose_pipeline_rules` tool input: `kind`
      * in {data_quality, transformation}, a non-empty `pipeline`, and `items`
      * of 1-20 objects each with a non-empty `text` and an optional string
      * `column`. Left carries the validation message, naming the bad field.
      * The returned event's `id` is empty; the loop fills in the tool_use id. */
    private[datris] def ruleProposalOf(input: JsonObject): Either[String, LoopEvent.RuleProposal] = {
        def str(o: JsonObject, key: String): String = {
            val e = if (o == null) null else o.get(key)
            if (e == null || e.isJsonNull || !e.isJsonPrimitive) "" else e.getAsString.trim
        }
        val kind = str(input, "kind")
        if (!RuleProposalKinds.contains(kind))
            return Left(s"`kind` must be one of data_quality, transformation (got '${kind}')")
        val pipeline = str(input, "pipeline")
        if (pipeline.isEmpty) return Left("`pipeline` must be a non-empty pipeline name")
        val ie = if (input == null) null else input.get("items")
        if (ie == null || !ie.isJsonArray) return Left(s"`items` must be an array of 1-$RuleProposalMaxItems items")
        val items = ie.getAsJsonArray
        if (items.size < 1 || items.size > RuleProposalMaxItems)
            return Left(s"`items` must have 1-$RuleProposalMaxItems items (got ${items.size})")
        val out = new JsonArray()
        var i = 0
        while (i < items.size) {
            val n = i + 1
            val el = items.get(i)
            if (!el.isJsonObject) return Left(s"`items` entry $n must be an object")
            val o = el.getAsJsonObject
            val text = str(o, "text")
            if (text.isEmpty) return Left(s"`items` entry $n is missing a non-empty `text`")
            val ce = o.get("column")
            if (ce != null && !ce.isJsonNull && !(ce.isJsonPrimitive && ce.getAsJsonPrimitive.isString))
                return Left(s"`items` entry $n `column` must be a string")
            val column = str(o, "column")
            val no = new JsonObject()
            no.addProperty("text", text)
            if (column.nonEmpty) no.addProperty("column", column)
            out.add(no)
            i += 1
        }
        Right(LoopEvent.RuleProposal("", kind, pipeline, out))
    }

    /** A `{"status":"secret_request","secretName":…,"fieldNames":[…],"reason":…}`
      * tool result becomes a SecretRequest event. Non-JSON and other results:
      * None. */
    private[util] def secretRequestOf(id: String, tool: String, raw: String): Option[LoopEvent.SecretRequest] = {
        if (raw == null || !raw.trim.startsWith("{") || !raw.contains("secret_request")) return None
        try {
            val el = JsonParser.parseString(raw)
            if (!el.isJsonObject) None
            else {
                val o = el.getAsJsonObject
                def s(k: String): Option[String] =
                    if (o.has(k) && o.get(k).isJsonPrimitive) Some(o.get(k).getAsString) else None
                if (!s("status").contains("secret_request")) None
                else
                    s("secretName").map { name =>
                        val fields: List[String] =
                            if (o.has("fieldNames") && o.get("fieldNames").isJsonArray) {
                                val buf = scala.collection.mutable.ListBuffer.empty[String]
                                val it = o.getAsJsonArray("fieldNames").iterator()
                                while (it.hasNext) {
                                    val f = it.next()
                                    if (f.isJsonPrimitive) buf += f.getAsString
                                }
                                buf.toList
                            } else Nil
                        LoopEvent.SecretRequest(id, name, fields, s("reason").getOrElse(""))
                    }
            }
        } catch {
            case _: Exception => None
        }
    }

    /** A `{"status":"schema_proposal", ...}` result from `propose_pipeline_schema`
      * becomes a SchemaProposal event (preview clipped to
      * [[SchemaProposalPreviewRows]] rows; `fields` empty when absent, as for a
      * vector-store proposal). Any other tool, an error result, another status
      * or malformed JSON: None. */
    private[datris] def schemaProposalOf(id: String, tool: String, raw: String): Option[LoopEvent.SchemaProposal] = {
        if (tool != SchemaProposalTool) return None
        if (raw == null || !raw.trim.startsWith("{") || !raw.contains("schema_proposal")) return None
        try {
            val el = JsonParser.parseString(raw)
            if (!el.isJsonObject) None
            else {
                val o = el.getAsJsonObject
                def prim(k: String): Option[com.google.gson.JsonPrimitive] =
                    if (o.has(k) && o.get(k).isJsonPrimitive) Some(o.getAsJsonPrimitive(k)) else None
                def arr(k: String): JsonArray =
                    if (o.has(k) && o.get(k).isJsonArray) o.getAsJsonArray(k) else new JsonArray()
                if (!prim("status").map(_.getAsString).contains("schema_proposal")) None
                else {
                    val fields = arr("fields")
                    val allRows = arr("preview")
                    val preview = new JsonArray()
                    var i = 0
                    while (i < allRows.size && i < SchemaProposalPreviewRows) {
                        preview.add(allRows.get(i))
                        i += 1
                    }
                    val typeGrid = prim("typeGrid").filter(_.isBoolean).map(_.getAsBoolean).getOrElse(fields.size > 0)
                    val sampleRowCount = prim("sampleRowCount").filter(_.isNumber).map(_.getAsInt).getOrElse(allRows.size)
                    val tap = prim("tap").map(_.getAsString).getOrElse("")
                    val truncated = prim("recordsTruncated").filter(_.isBoolean).exists(_.getAsBoolean)
                    Some(LoopEvent.SchemaProposal(id, tap, typeGrid, sampleRowCount, fields, preview, truncated))
                }
            }
        } catch {
            case _: Exception => None
        }
    }

    /** What the model is fed for a schema proposal and whether the loop stops:
      * a type-grid proposal waits for the user ([[SchemaProposalWaitingText]],
      * stop); a preview-only proposal (`typeGrid` false) is informational, so
      * the model gets the trimmed raw result (with its `next` hint) and the turn
      * continues. */
    private[datris] def schemaProposalResult(p: LoopEvent.SchemaProposal, tool: String, raw: String): (String, Boolean) =
        if (p.typeGrid) (SchemaProposalWaitingText, true)
        else (ToolResultTrim.trim(tool, raw), false)

    /** A `{"status":"needs_confirmation","summary":…,"token":…}` tool result
      * becomes a ConfirmRequest event. Non-JSON and other results: None. */
    private[util] def confirmRequestOf(id: String, tool: String, raw: String): Option[LoopEvent.ConfirmRequest] = {
        if (raw == null || !raw.trim.startsWith("{") || !raw.contains("needs_confirmation")) return None
        try {
            val el = JsonParser.parseString(raw)
            if (!el.isJsonObject) None
            else {
                val o = el.getAsJsonObject
                def s(k: String): Option[String] =
                    if (o.has(k) && o.get(k).isJsonPrimitive) Some(o.get(k).getAsString) else None
                if (s("status").contains("needs_confirmation"))
                    s("token").map(tok => LoopEvent.ConfirmRequest(id, tool, s("summary").getOrElse(tool), tok))
                else None
            }
        } catch {
            case _: Exception => None
        }
    }

    /** Adapt AIUtil's stream events to the agent-loop's event vocabulary. They
      * overlap mostly 1:1 — the loop adds tool_result, done, error. */
    private def streamSinkAdapter(out: LoopEvent => Unit): AIStreamEvent => Unit = {
        case AIStreamEvent.IterationStart => // already emitted at iteration top
        case AIStreamEvent.ThinkingDelta(t) => out(LoopEvent.ThinkingDelta(t))
        case AIStreamEvent.TextDelta(t) => out(LoopEvent.TextDelta(t))
        case AIStreamEvent.ToolUseStart(id, name) => out(LoopEvent.ToolUseStart(id, name))
        case AIStreamEvent.InputDelta(id, chars) => out(LoopEvent.InputDelta(id, chars))
        case AIStreamEvent.ToolUseComplete(id, name, in) => out(LoopEvent.ToolUseComplete(id, name, in))
        case AIStreamEvent.Error(msg) => out(LoopEvent.Error(msg))
    }

    /** Substitute a staged file's real base64 `content` (and `filename` if
      * absent) before dispatching a file tool to MCP.
      *
      * The model references a staged file by its short `attachmentId` handle.
      * It can land in the tool input two ways: as an explicit `attachmentId`
      * field, or — far more common, since the MCP schema only advertises
      * `content` — as the `content` value set to the handle string (raw, or
      * base64-wrapped). We recognize all three so a literal "put the id where
      * content goes" never reaches the schema endpoint as garbage bytes.
      *
      * Returns the input unchanged when there's nothing to resolve, so non-file
      * tools and genuine direct-content calls pass straight through. */
    private def resolveAttachment(
        toolName: String,
        input: JsonObject,
        attachments: Map[String, (String, Array[Byte])]
    ): JsonObject = {
        if (attachments.isEmpty || !AttachmentTools.contains(toolName)) return input

        val id: Option[String] = attachmentIdFrom(input, attachments)
        id.flatMap(i => attachments.get(i).map(i -> _)) match {
            case Some((_, (filename, bytes))) =>
                val out = input.deepCopy()
                out.remove("attachmentId")
                out.addProperty("content", java.util.Base64.getEncoder.encodeToString(bytes))
                val hasFilename = out.has("filename") && !out.get("filename").isJsonNull && out.get("filename").getAsString.nonEmpty
                if (!hasFilename) out.addProperty("filename", filename)
                out
            case None =>
                // The model named an explicit attachmentId we don't hold — warn.
                // (A `content` that simply isn't a handle is the normal
                //  direct-content path and is silently left alone.)
                if (input.has("attachmentId") && !input.get("attachmentId").isJsonNull)
                    logger.warn("AgentLoop: tool '" + toolName + "' referenced unknown attachmentId '" +
                        input.get("attachmentId").getAsString + "'")
                input
        }
    }

    /** Find a staged-attachment handle in a tool input. Checks the explicit
      * `attachmentId` field first, then a `content` value that is itself a
      * known handle (raw or base64-wrapped). Returns the matched key. */
    private def attachmentIdFrom(input: JsonObject, attachments: Map[String, (String, Array[Byte])]): Option[String] = {
        if (input.has("attachmentId") && !input.get("attachmentId").isJsonNull) {
            val a = input.get("attachmentId").getAsString.trim
            if (attachments.contains(a)) return Some(a)
        }
        if (input.has("content") && !input.get("content").isJsonNull) {
            val c = input.get("content").getAsString.trim
            if (attachments.contains(c)) return Some(c)
            // Tolerate a model that base64-wrapped the handle before placing it
            // in `content` (the schema says content is base64, so some will).
            try {
                val decoded = new String(java.util.Base64.getDecoder.decode(c), "UTF-8").trim
                if (attachments.contains(decoded)) return Some(decoded)
            } catch {
                case e: Exception =>
                    logger.debug("AgentLoop: tool input content was not a base64-wrapped attachment handle, leaving it as direct content", e)
                    ()
            }
        }
        None
    }

    /** Map an MCP tool definition to Anthropic's tool shape.
      * MCP uses `inputSchema`; Anthropic uses `input_schema`. Everything else
      * (name, description, JSON Schema) is identical. */
    private def mcpToAnthropicTool(mcp: JsonObject): JsonObject = {
        val out = new JsonObject()
        if (mcp.has("name")) out.addProperty("name", mcp.get("name").getAsString)
        if (mcp.has("description")) out.addProperty("description", mcp.get("description").getAsString)
        val schema =
            if (mcp.has("inputSchema") && !mcp.get("inputSchema").isJsonNull) mcp.get("inputSchema")
            else if (mcp.has("input_schema") && !mcp.get("input_schema").isJsonNull) mcp.get("input_schema")
            else JsonParser.parseString("""{"type":"object","properties":{}}""")
        out.add("input_schema", schema)
        out
    }

    /** Backoff schedule for `overloaded_error` retries. Anthropic's load-shedding
      * typically clears within a few seconds, and the heaviest shapes (Opus +
      * extended thinking + many tools + streaming) sit in the most-shed lane. */
    private val OverloadBackoffMs: List[Long] = List(1000L, 3000L)

    /** Calls the AI streaming API with retry-and-fallback.
      *
      *  - `overloaded_error`: retries the same model on the [[OverloadBackoffMs]]
      *    schedule; if still overloaded, one final call on a lighter sibling
      *    model (Opus → Sonnet) with a `Notice` so the UI can show "running on
      *    X — Y was overloaded".
      *  - Transient transport / provider-side errors ([[isTransientTransportError]]:
      *    TLS faults, connection resets and timeouts, HTTP 5xx): retried on the
      *    same schedule, also after partial output — `retrying` fires before
      *    each retry so the UI drops the failed attempt's output. No model
      *    fallback; once retries are exhausted the last error propagates.
      *
      * Error events from failed attempts are swallowed — the user only sees the
      * successful attempt's stream. Other errors propagate immediately (no
      * retry). Cancellation is honored between attempts and during backoff
      * sleeps. */
    private def callWithRetryAndFallback(
        aiConfig: AIConfig,
        system: String,
        messages: List[(String, List[AIContentBlock])],
        tools: List[JsonObject],
        enableThinking: Boolean,
        maxTokens: Int,
        sink: AIStreamEvent => Unit,
        cancelled: () => Boolean,
        notice: String => Unit,
        retrying: (Int, Int, String) => Unit
    ): AIToolResponse =
        callWithRetry(
            call = (cfg: AIConfig, s: AIStreamEvent => Unit) =>
                AIUtil.callAIWithToolsStreaming(
                    aiConfig = cfg,
                    system = system,
                    messages = messages,
                    tools = tools,
                    enableThinking = enableThinking && AIUtil.supportsExtendedThinking(cfg),
                    maxTokens = maxTokens,
                    sink = s,
                    cancelled = cancelled
                ),
            aiConfig = aiConfig,
            sink = sink,
            cancelled = cancelled,
            notice = notice,
            retrying = retrying
        )

    /** The retry policy of [[callWithRetryAndFallback]], with the provider call
      * and the backoff sleep injected so a spec can drive it. */
    private[util] def callWithRetry(
        call: (AIConfig, AIStreamEvent => Unit) => AIToolResponse,
        aiConfig: AIConfig,
        sink: AIStreamEvent => Unit,
        cancelled: () => Boolean,
        notice: String => Unit,
        retrying: (Int, Int, String) => Unit = (_: Int, _: Int, _: String) => (),
        sleep: Long => Unit = (ms: Long) => Thread.sleep(ms)
    ): AIToolResponse = {
        var emitStreamErrors = false
        val gatedSink: AIStreamEvent => Unit = {
            case AIStreamEvent.Error(_) if !emitStreamErrors => ()
            case other => sink(other)
        }
        val maxRetries = OverloadBackoffMs.length

        var lastOverloadError: Throwable = null

        // Separate budgets: overload retries and transient retries each get
        // the full OverloadBackoffMs schedule, so a transient fault does not
        // eat into the overload retries before the Sonnet fallback.
        var overloadAttempts = 0
        var transientAttempts = 0
        // The retry about to run: (attempt number, log reason, UI reason).
        var pending: Option[(Int, String, String)] = None
        while (overloadAttempts <= maxRetries) {
            if (cancelled()) throw new DatrisException("Cancelled by user")
            pending.foreach {
                case (attempt, reason, shortReason) =>
                    val sleepMs = OverloadBackoffMs(attempt - 1)
                    logger.warn(
                        "AgentLoop: " + reason + "; retrying in " + sleepMs +
                            "ms (retry " + attempt + " of " + maxRetries + ")"
                    )
                    // Tell the UI first: it discards what the failed attempt
                    // streamed and shows a "retrying" status until the retry streams.
                    retrying(attempt, maxRetries, shortReason)
                    try sleep(sleepMs)
                    catch { case _: InterruptedException => throw new DatrisException("Cancelled by user") }
                    if (cancelled()) throw new DatrisException("Cancelled by user")
            }
            pending = None
            try {
                return call(aiConfig, gatedSink)
            } catch {
                case e: DatrisException if isOverloadedError(e) =>
                    lastOverloadError = e
                    overloadAttempts += 1
                    if (overloadAttempts <= maxRetries)
                        pending = Some((overloadAttempts, "Anthropic overloaded", "provider overloaded"))
                // Transient errors are retried even when the attempt already
                // streamed output: no tool from it ran (see `run`), and the
                // `retrying` callback tells the UI to drop that output.
                case e: Exception
                    if !cancelled() && isTransientTransportError(e) && transientAttempts < maxRetries =>
                    transientAttempts += 1
                    pending = Some((
                        transientAttempts,
                        "transient AI provider error " + e.getClass.getName + ": " + e.getMessage,
                        "connection problem"
                    ))
                // Anything else, and a transient error once its retries are
                // spent, propagates.
            }
        }

        // All in-model retries exhausted. One more attempt on a lighter model.
        sonnetFallbackFor(aiConfig) match {
            case Some(fallbackModel) =>
                val fallbackCfg = aiConfig.copy(model = fallbackModel)
                logger.warn(
                    "AgentLoop: Anthropic overloaded after " + OverloadBackoffMs.length +
                        " retries on " + aiConfig.model + "; falling back to " + fallbackModel + " for this request"
                )
                notice("Running on " + fallbackModel + " — " + aiConfig.model + " is currently overloaded.")
                emitStreamErrors = true
                call(fallbackCfg, gatedSink)
            case None =>
                // No lighter model to fall back to. Surface the original error.
                val msg = if (lastOverloadError != null && lastOverloadError.getMessage != null)
                    lastOverloadError.getMessage
                else "Anthropic overloaded"
                sink(AIStreamEvent.Error(msg))
                throw (if (lastOverloadError != null) lastOverloadError else new DatrisException(msg))
        }
    }

    /** HTTP status in a provider error message: the streaming paths throw
      * "AI API returned error status: N, ..." or "<provider> ... returned status N". */
    private val ProviderStatusPattern = """(?:error status|returned status):?\s*(\d{3})""".r

    private val TransientHttpStatuses: Set[Int] = Set(500, 502, 503, 504, 529)

    /** A failure worth retrying unchanged: the request never reached a model
      * that answered it. TLS faults (e.g. `bad_record_mac`), connection
      * resets/refusals/timeouts, a truncated stream, provider HTTP
      * 500/502/503/504/529, or an Anthropic `api_error` stream event. Checks
      * the cause chain. NOT transient: 4xx (credentials, bad request, and 429
      * — the streaming path does not retry rate limits and a few seconds'
      * backoff would not clear one), cancellation, and anything else. */
    private[util] def isTransientTransportError(e: Throwable): Boolean = {
        var t: Throwable = e
        var depth = 0
        while (t != null && depth < 8) {
            val msg = if (t.getMessage == null) "" else t.getMessage
            val lower = msg.toLowerCase
            if (lower.contains("cancelled by user")) return false
            t match {
                case _: javax.net.ssl.SSLException => return true
                case _: java.net.SocketException => return true // incl. ConnectException
                case _: java.net.SocketTimeoutException => return true
                case _: java.io.EOFException => return true
                case _: org.apache.http.NoHttpResponseException => return true
                case _: org.apache.http.ConnectionClosedException => return true
                case _ =>
            }
            if (lower.contains("connection reset")) return true
            ProviderStatusPattern.findFirstMatchIn(msg) match {
                case Some(m) => return TransientHttpStatuses.contains(m.group(1).toInt)
                case None =>
            }
            if (msg.startsWith("Anthropic streaming error") && lower.contains("api_error")) return true
            t = t.getCause
            depth += 1
        }
        false
    }

    private def isOverloadedError(e: Throwable): Boolean = {
        val msg = if (e == null || e.getMessage == null) "" else e.getMessage
        msg.contains("overloaded_error")
    }

    /** Lighter sibling model to fall back to under sustained overload.
      * Defined for Anthropic's top-tier models (Opus, Fable, Mythos) today —
      * OpenAI and other providers return None and the caller surfaces the
      * original error.
      *
      * The Anthropic default (`claude-sonnet-5`) is only consulted on this
      * Anthropic top-tier path, so an OpenAI-only deployment never carries a
      * Claude string in its config surface. Operator-overridable via
      * `ANTHROPIC_OVERLOAD_FALLBACK_MODEL` so the fallback can be bumped
      * when a newer Sonnet ships without a recompile.
      *
      * Returns None when the override equals the current model (avoids a
      * no-op retry if someone misconfigures it to the same model). */
    private def sonnetFallbackFor(cfg: AIConfig): Option[String] = {
        val provider = if (cfg.provider == null) "" else cfg.provider.toLowerCase
        val model = if (cfg.model == null) "" else cfg.model.toLowerCase
        val isTopTier = model.contains("opus") || model.contains("fable") || model.contains("mythos")
        if (provider == "anthropic" && isTopTier) {
            val fallback = sys.env.getOrElse("ANTHROPIC_OVERLOAD_FALLBACK_MODEL", "claude-sonnet-5").trim
            if (fallback.nonEmpty && fallback != cfg.model) Some(fallback) else None
        } else None
    }
}

/** Tool failures that mean a chat cannot go on for the user it acts for.
  * Pure. A failure is recognised only from the failure's own body, the
  * `errorKind` of the REST refusal a tool call ended with (the text
  * `MCPClient.callTool` throws as `MCP tool '<name>' returned error: <body>`),
  * never from text inside a successful result. */
object FatalToolErrors {

    sealed trait Kind
    case object UnverifiedUser extends Kind
    case object UserStoreUnavailable extends Kind

    /** Shown when the acting user could not be verified (unknown or deleted). */
    val UnverifiedUserMessage: String =
        "This chat was stopped: the user it was acting for could not be verified. Sign in again to continue."

    /** Shown when the user store could not be read to check the acting user
      * for [[UserStoreUnavailableLimit]] model iterations in a row. */
    val UserStoreUnavailableMessage: String =
        "This chat was stopped: the platform could not check the user it was acting for because its user store is unavailable. Try again in a few minutes."

    /** Model iterations in a row whose tool calls failed with an unavailable
      * user store (and none succeeded) that end the run. */
    val UserStoreUnavailableLimit: Int = 2

    private def failurePrefix(toolName: String): String = "MCP tool '" + toolName + "' returned error: "

    /** The kind of a tool failure, or None for every failure that is not
      * about checking the acting user. */
    def kindOf(toolName: String, failure: Throwable): Option[Kind] = failure match {
        case e: DatrisException if e.getMessage != null && e.getMessage.startsWith(failurePrefix(toolName)) =>
            errorKindOf(e.getMessage.substring(failurePrefix(toolName).length)) match {
                case Some(k) if k == TenantInterceptor.UnverifiedUserErrorKind => Some(UnverifiedUser)
                case Some(k) if k == TenantInterceptor.UserStoreUnavailableErrorKind => Some(UserStoreUnavailable)
                case _ => None
            }
        case _ => None
    }

    /** `errorKind` of a REST error body: a JSON object with an `error` and a
      * string `errorKind`. */
    private def errorKindOf(body: String): Option[String] =
        try {
            val el = JsonParser.parseString(body.trim)
            if (!el.isJsonObject) None
            else {
                val o = el.getAsJsonObject
                val k = o.get("errorKind")
                if (o.has("error") && k != null && k.isJsonPrimitive && k.getAsJsonPrimitive.isString) Some(k.getAsString)
                else None
            }
        } catch {
            case _: Exception => None
        }
}
