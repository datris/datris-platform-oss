import { Injectable } from '@angular/core';
import { Subscription } from 'rxjs';
import { AssistantService, AssistantEvent, AssistantInit, AskUserQuestion, NotSetUpDestination, ChatMessage, HistoryToolCall, RuleProposalItem, SchemaProposalField, StagedAttachment } from '../assistant.service';
import { loadChatState, saveChatState, clearChatState } from '../shared/chat-persistence';
import { handleRetryEvent, AttemptMark } from '../shared/chat-retry';
import { settleUnrunToolCards } from '../shared/chat-stream-end';

/** Tool invocation inside an assistant turn. */
export interface ToolCard {
  kind: 'tool';
  id: string;
  name: string;
  input: any;
  result: string;
  isError: boolean;
  status: 'running' | 'ok' | 'error';
  expanded: boolean;
  /** Cumulative size of the tool input streamed so far. Only meaningful while
   *  status is 'running' — drives the live "composing (N KB)" counter. */
  inputChars?: number;
  /** When the card appeared (tool_use_start) and when the server actually
   *  began executing the tool (tool_use = input fully streamed). Drive the
   *  live elapsed counter and the "still working" hint, so a slow tool call —
   *  an AI generation, or a provider retrying transient errors server-side —
   *  reads as visible progress instead of a frozen spinner. */
  startedAt?: number;
  executingSince?: number;
  /** Live server-side phase for a running `create_tap` script generation,
   *  polled from /tap/generate/status — replaces the generic "still working"
   *  hint with what the generation is actually doing. */
  genProgress?: { active: boolean; phase?: string; attempt?: number; elapsedSeconds?: number };
  /** Populated when the agent called `request_tap_secret_from_user`. The UI
   *  renders an inline credentials form using these fields. */
  secretRequest?: {
    secretName: string;
    fieldNames: string[];
    reason: string;
    // Form state. Form starts in "new" mode by default; user can flip to
    // "existing" via the dropdown.
    mode: 'new' | 'existing';
    selectedExisting: string;
    fieldValues: Record<string, string>;
    submitting: boolean;
    submitted: boolean;
    cancelled: boolean;
    errorMessage: string;
  };
  /** Populated when the agent called `ask_user`. The UI renders an inline
   *  question card; Submit posts `formatAskUserAnswers` as the next user
   *  message. `selections` are Sets in memory; after a reload (JSON) they
   *  come back as plain objects, so read them through `askUserSelected`. */
  askUser?: AskUserState;
  /** Populated when `propose_pipeline_schema` returned a proposal. The UI
   *  renders the preview rows and an editable type grid; Confirm posts the
   *  grid as the next user message (same resume path as the credentials form). */
  schemaProposal?: SchemaProposalState;
  /** Populated when the agent called `propose_pipeline_rules`. The UI renders
   *  one editable row per proposed check or transformation; Confirm posts
   *  `ruleReplyText` as the next user message. */
  ruleProposal?: RuleProposalState;
}

/** One editable row on a rule-proposal card. */
export interface RuleProposalRow {
  text: string;
  column: string;
  enabled: boolean;
}

export interface RuleProposalState {
  kind: 'data_quality' | 'transformation';
  pipeline: string;
  /** Editable copies; never the event payload itself. */
  items: RuleProposalRow[];
  submitted: boolean;
  /** The user typed a reply instead of using the card. */
  skipped?: boolean;
  /** The reply that was posted, shown as a one-line summary once submitted. */
  summary?: string;
  /** data_quality only: what a failing row does, 'error' (reject the run,
   *  the default) or 'warn' (log it, keep loading). Missing reads as 'error'
   *  (a card persisted before this field existed). */
  onFailure?: 'error' | 'warn';
}

/** Editable copies of proposed items, every row ticked. */
export function ruleProposalRows(items: RuleProposalItem[] | null | undefined): RuleProposalRow[] {
  return (items || []).map(i => ({
    text: typeof i?.text === 'string' ? i.text : '',
    column: typeof i?.column === 'string' ? i.column : '',
    enabled: true
  }));
}

/** The ticked, non-blank rows of a rule-proposal card, each prefixed with
 *  its column ("<column>: ") unless the text already names it as a whole
 *  token (case-insensitive; a substring of another word does not count). */
export function ruleReplyItems(state: RuleProposalState): string[] {
  return (state.items || [])
    .filter(r => r.enabled && (r.text || '').trim())
    .map(r => {
      const text = r.text.trim();
      const column = (r.column || '').trim();
      if (!column) return text;
      // Whole-token match: a short column (`id`) must not count as named
      // because it appears inside another word ("valIDate").
      const escaped = column.toLowerCase().replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
      const named = new RegExp('(^|[^a-z0-9_])' + escaped + '($|[^a-z0-9_])').test(text.toLowerCase());
      return named ? text : `${column}: ${text}`;
    });
}

/** The reply a rule-proposal card's Confirm posts, in the fixed shape the
 *  prompt rule expects: "Confirmed data-quality checks for pipeline `<p>`
 *  (on failure: reject the run|warn only): 1. <text>; 2. <text>" (or
 *  "Confirmed transformations for pipeline `<p>`: ..."). */
export function ruleReplyText(state: RuleProposalState): string {
  const items = ruleReplyItems(state).map((t, i) => `${i + 1}. ${t}`).join('; ');
  if (state.kind === 'transformation') {
    return `Confirmed transformations for pipeline \`${state.pipeline}\`: ${items}`;
  }
  const onFailure = state.onFailure === 'warn' ? 'warn only' : 'reject the run';
  return `Confirmed data-quality checks for pipeline \`${state.pipeline}\` (on failure: ${onFailure}): ${items}`;
}

/** The reply a rule-proposal card's Skip posts. */
export function ruleSkipText(state: RuleProposalState): string {
  return state.kind === 'transformation' ? 'No transformations.' : 'No data-quality checks.';
}

/** One editable grid row: the proposed field plus the type the server
 *  recommended, so a refresh can tell a user-changed type from an untouched one. */
export interface SchemaProposalRow extends SchemaProposalField {
  recommended: string;
}

export interface SchemaProposalState {
  tap: string;
  typeGrid: boolean;
  sampleRowCount: number;
  /** Rows from the latest tap test, at most SCHEMA_PREVIEW_RENDER_CAP: the
   *  event's preview rows at first, every pulled record after a pull. */
  preview: any[];
  /** Every row the latest test returned has been pulled: the tap has no more,
   *  so "Pull more rows" is disabled and says so. */
  exhausted?: boolean;
  /** One-line result of the last "Pull more rows" ("Pulled 100 rows; ..."). */
  statusMessage?: string;
  /** Editable copies; never the event payload itself. */
  fields: SchemaProposalRow[];
  /** Tap-test row limit the proposal came from; "Pull more rows" multiplies it. */
  limit: number;
  loading: boolean;
  submitted: boolean;
  /** The user typed a reply instead of using the card: it collapses and its
   *  buttons stop working, so a late click can't post out of context. */
  skipped?: boolean;
  /** The reply that was posted, shown as a one-line summary once submitted. */
  summary?: string;
  errorMessage: string;
}

/** A column name as it appears in a schema reply: bare when it is a plain
 *  identifier, else in backticks so a name with spaces can't be misread. */
export function schemaReplyName(name: string): string {
  return /^[A-Za-z_][A-Za-z0-9_]*$/.test(name) ? name : '`' + name + '`';
}

/** Most preview rows a schema-proposal card renders; the box scrolls. */
export const SCHEMA_PREVIEW_RENDER_CAP = 200;

/** Rows a tap test returns when the agent passed no `limit`. */
export const SCHEMA_DEFAULT_TEST_ROWS = 20;

/** Editable copies of proposed fields (samples copied too). */
export function schemaProposalRows(fields: SchemaProposalField[] | null | undefined): SchemaProposalRow[] {
  return (fields || []).map(f => ({
    ...f,
    samples: Array.isArray(f.samples) ? [...f.samples] : [],
    recommended: f.type
  }));
}

export interface AskUserState {
  questions: AskUserQuestion[];
  /** Selected option labels per question index. */
  selections: Record<number, Set<string>>;
  /** "Other" free text per question index. */
  other: Record<number, string>;
  submitted: boolean;
  skipped: boolean;
  /** The posted `header: answer` lines, shown read-only once submitted. */
  summary: string;
  /** Which question tab is showing. Optional so cards persisted before tabs
   *  existed still load; undefined means the first. */
  active?: number;
  /** Options the card added after the model's, per question index: a
   *  not-set-up destination that became available while the card was open.
   *  Held here, never written into `questions`, so the replayed tool call is
   *  exactly what the model wrote. */
  added?: Record<number, AskUserAddedOption[]>;
}

/** A destination option the card added (see `AskUserState.added`). */
export interface AskUserAddedOption {
  name: string;
  label: string;
  description: string;
}

/** Description of an option the card added on return. */
export const ASK_ADDED_DESCRIPTION = 'Set up just now';

/** Options the card added for one question (tolerates older cards). */
export function askUserAdded(au: AskUserState, index: number): AskUserAddedOption[] {
  const v = au && au.added ? au.added[index] : undefined;
  return Array.isArray(v) ? v : [];
}

/** The model's options followed by the ones the card added. */
export function askUserOptions(au: AskUserState, index: number): { label: string; description: string; exclusive?: boolean }[] {
  const q = au?.questions?.[index];
  return [...(q?.options || []), ...askUserAdded(au, index)];
}

/** The "Also supported, not set up here" chips for one question: only on a
 *  question the server kept `kind: "destination"` on, minus any that became
 *  an option since. Empty for every other question and older cards. */
export function askUserNotSetUp(au: AskUserState, index: number): NotSetUpDestination[] {
  const q = au?.questions?.[index];
  if (!q || q.kind !== 'destination' || !Array.isArray(q.notSetUp)) return [];
  const added = new Set(askUserAdded(au, index).map(a => a.name));
  return q.notSetUp.filter(c => !!c && typeof c.name === 'string' && typeof c.label === 'string' && !added.has(c.name));
}

/** Turn every chip whose destination is in `available` into an added option
 *  after the model's. Returns whether anything changed. An empty list
 *  changes nothing. */
export function askUserApplyAvailable(au: AskUserState, available: string[]): boolean {
  if (!au || au.submitted || au.skipped || !Array.isArray(available) || available.length === 0) return false;
  const now = new Set(available);
  let changed = false;
  au.questions.forEach((_, i) => {
    const turnedOn = askUserNotSetUp(au, i).filter(c => now.has(c.name));
    if (turnedOn.length === 0) return;
    if (!au.added) au.added = {};
    au.added[i] = [...askUserAdded(au, i), ...turnedOn.map(c => ({ name: c.name, label: c.label, description: ASK_ADDED_DESCRIPTION }))];
    changed = true;
  });
  return changed;
}

/** Selected labels for one question, tolerating the shape a reload leaves
 *  behind (a Set serialises to `{}`; an array is accepted too). */
export function askUserSelected(au: AskUserState, index: number): Set<string> {
  const v: any = au.selections ? au.selections[index] : undefined;
  if (v instanceof Set) return v;
  const s = new Set<string>(Array.isArray(v) ? v : []);
  if (au.selections) au.selections[index] = s;
  return s;
}

/** Labels that mean "nothing" on a pick-any question when the model sent no
 *  `exclusive` flag. Narrow on purpose: "No schedule" is a real choice. */
const EXCLUSIVE_ASK_LABEL = /^(none|nothing|skip|no|no (change|changes|thanks)|none of (these|those|the above))$/i;

/** An option that cannot be combined with the others on a multiSelect
 *  question: the `exclusive` flag first, then the label fallback. Always
 *  false on single-select questions (radio behaviour already applies). */
export function isExclusiveAskOption(q: AskUserQuestion, o: { label: string; exclusive?: boolean }): boolean {
  if (!q || !q.multiSelect || !o) return false;
  return o.exclusive === true || EXCLUSIVE_ASK_LABEL.test((o.label || '').trim());
}

/** The answer for one question: selected labels in option order, then the
 *  "Other" text when non-empty, joined with ", ". Empty when unanswered. */
export function askUserAnswer(au: AskUserState, index: number): string {
  const q = au.questions[index];
  const selected = askUserSelected(au, index);
  const parts: string[] = [];
  for (const o of askUserOptions(au, index)) if (selected.has(o.label)) parts.push(o.label);
  for (const l of selected) if (!parts.includes(l)) parts.push(l);
  const other = ((au.other || {})[index] || '').trim();
  if (other) parts.push(other);
  return parts.join(', ');
}

/** How a question card travels in the outbound chat history: as data on the
 *  assistant message (`ChatMessage.askUser`), which the server replays as the
 *  `ask_user` tool call and result the model saw live. A card-only turn has
 *  no text, and without this the model never sees what it asked when the
 *  answers arrive. It used to be a bracketed text record; the model copied
 *  that record back as prose on later turns instead of calling the tool, so
 *  the card is never shown to the model as text. Not shown in the UI. */
export function askUserForHistory(au: AskUserState): { questions: AskUserQuestion[]; submitted: boolean } {
  return { questions: au.questions, submitted: !!au.submitted };
}

/** Shown on a turn the model ended with no text and no tool call. */
export const EMPTY_REPLY_MESSAGE = 'The model returned an empty reply. Send your message again or rephrase it.';

/** Most chars of one tool result sent in the outbound history. */
export const HISTORY_RESULT_CAP = 1024;
/** Result cap for the discovery listings: their pretty-printed JSON runs to
 *  a few hundred chars per entry, and a listing cut short invites the model
 *  to list again, which is what the replay exists to stop. */
export const HISTORY_LIST_RESULT_CAP = 4096;
/** Tools whose results get HISTORY_LIST_RESULT_CAP instead. */
export const HISTORY_LIST_TOOLS: ReadonlySet<string> = new Set(['list_pipelines', 'list_taps']);
/** Most chars of one tool input (as JSON) sent in the outbound history. */
export const HISTORY_INPUT_CAP = 2048;
/** Most result chars sent for all of one turn's tool calls together. */
export const HISTORY_TURN_CAP = 8192;
/** Most input chars (as JSON) sent for all of one turn's tool calls
 *  together; later inputs go as `{ _inputOmitted: true }`. */
export const HISTORY_TURN_INPUT_CAP = 8192;
/** Most result + input chars sent for every prior turn's tool calls
 *  together, spent newest turn first. Older turns past it keep only the
 *  call's id and name (`input: {}`, `result: ''`, `truncated: true`), so the
 *  pairing and what was done survive but the bytes do not. */
export const HISTORY_TOTAL_CAP = 32768;

/** Input keys whose values are never replayed: a credential the model passed
 *  live is not re-sent on every later turn. Keys naming something
 *  (`name`, `secret_name`, `field_names`) and the reference keys in
 *  HISTORY_REF_KEY are kept. */
const HISTORY_REDACT_KEY = /secret|password|passwd|token|api[_-]?key|private[_-]?key|credential/i;
const HISTORY_NAME_KEY = /(^|_)names?$|[a-z]Names?$/;
/** Keys that match HISTORY_REDACT_KEY but hold a reference, not a value:
 *  the name of a platform secret (`credentialsSecret` in destination and
 *  `unityCatalog` blocks, `unity_catalog_secret` on create_pipeline, `secret`
 *  on browse_unity_catalog) or a job handle the model polls with
 *  (`pipeline_token` / `publisher_token` and their camelCase forms). Listed
 *  one by one: a `*Secret` suffix rule would also keep values such as
 *  `clientSecret`. */
const HISTORY_REF_KEY = /^(secret|credentialsSecret|unity_catalog_secret|pipeline_token|publisher_token|pipelineToken|publisherToken)$/;
export const HISTORY_REDACTED = '[redacted]';

/** A deep copy of a tool input with credential-like keys' values replaced by
 *  HISTORY_REDACTED, at any depth (objects and arrays). */
export function redactForHistory(v: any): any {
  if (Array.isArray(v)) return v.map(redactForHistory);
  if (v && typeof v === 'object') {
    const out: any = {};
    for (const k of Object.keys(v)) {
      out[k] = HISTORY_REDACT_KEY.test(k) && !HISTORY_NAME_KEY.test(k) && !HISTORY_REF_KEY.test(k) && v[k] !== null && v[k] !== undefined
        ? HISTORY_REDACTED
        : redactForHistory(v[k]);
    }
    return out;
  }
  return v;
}

/** `full` cut to `room` chars, ending at the last line break when one falls
 *  in the window's last 20%, so a pretty-printed JSON prefix ends on a whole
 *  line instead of mid-value. */
function cutForHistory(full: string, room: number): string {
  const cut = full.slice(0, room);
  const nl = cut.lastIndexOf('\n');
  return room > 0 && nl >= Math.ceil(room * 0.8) ? cut.slice(0, nl) : cut;
}

/** How a turn's tool cards travel in the outbound history
 *  (`ChatMessage.toolCalls`), which the server replays as the tool calls the
 *  model made, so a later turn does not repeat discovery or re-create what it
 *  built. Finished cards with an input only, in segment order; `ask_user`
 *  cards travel as `askUser` instead. Inputs have credential-like keys
 *  redacted and are cut to HISTORY_INPUT_CAP (and omitted once the turn has
 *  used HISTORY_TURN_INPUT_CAP). Results are cut to HISTORY_RESULT_CAP
 *  (HISTORY_LIST_RESULT_CAP for the listings) and, once the turn has used
 *  HISTORY_TURN_CAP, sent empty; either way they are marked `truncated`. A
 *  typed schema-proposal, secret-request or rule-proposal card is sent as `synthetic` with no
 *  result: the model saw waiting text live, not the payload. A preview-only
 *  schema card (typeGrid false) did not stop the loop, so its real result
 *  travels like any other tool's. Undefined when
 *  nothing qualifies. The cross-turn HISTORY_TOTAL_CAP is applied by
 *  `capHistoryToolCalls`. */
export function toolCallsForHistory(turn: AssistantTurn): HistoryToolCall[] | undefined {
  const calls: HistoryToolCall[] = [];
  let used = 0;
  let inputUsed = 0;
  for (const s of turn.segments || []) {
    if (s.kind !== 'tool') continue;
    const c = s as ToolCard;
    if (c.status === 'running' || c.input === undefined || c.input === null || c.askUser) continue;
    let input: any = redactForHistory(c.input);
    let json = JSON.stringify(input) ?? '';
    if (json.length > HISTORY_INPUT_CAP) {
      input = { _truncatedInput: json.slice(0, HISTORY_INPUT_CAP) };
      json = JSON.stringify(input);
    }
    if (inputUsed + json.length > HISTORY_TURN_INPUT_CAP) {
      input = { _inputOmitted: true };
      json = JSON.stringify(input);
    }
    inputUsed += json.length;
    const call: HistoryToolCall = { id: c.id, name: c.name, input, result: '', isError: !!c.isError };
    if ((c.schemaProposal && c.schemaProposal.typeGrid !== false) || c.secretRequest || c.ruleProposal) {
      call.synthetic = true;
    } else {
      const full = typeof c.result === 'string' ? c.result : (c.result == null ? '' : String(c.result));
      const cap = HISTORY_LIST_TOOLS.has(c.name) ? HISTORY_LIST_RESULT_CAP : HISTORY_RESULT_CAP;
      const room = Math.max(0, Math.min(cap, HISTORY_TURN_CAP - used));
      if (full.length > room) {
        call.result = cutForHistory(full, room);
        call.truncated = true;
      } else {
        call.result = full;
      }
      used += call.result.length;
    }
    calls.push(call);
  }
  return calls.length ? calls : undefined;
}

/** Apply HISTORY_TOTAL_CAP across turns, newest first: each turn's calls
 *  (result + input JSON chars) are kept while they fit; from the first turn
 *  that does not fit, it and every older turn keep only id, name, isError
 *  and `synthetic` (`input: {}`, `result: ''`, `truncated: true`). `perTurn`
 *  is oldest first; it is changed in place. */
export function capHistoryToolCalls(perTurn: (HistoryToolCall[] | undefined)[]): void {
  let used = 0;
  let over = false;
  for (let i = perTurn.length - 1; i >= 0; i--) {
    const calls = perTurn[i];
    if (!calls) continue;
    const size = calls.reduce((n, c) => n + c.result.length + (JSON.stringify(c.input) ?? '').length, 0);
    if (!over && used + size <= HISTORY_TOTAL_CAP) {
      used += size;
      continue;
    }
    over = true;
    perTurn[i] = calls.map(c => {
      const d: HistoryToolCall = { id: c.id, name: c.name, input: {}, result: '', isError: c.isError, truncated: true };
      if (c.synthetic) d.synthetic = true;
      return d;
    });
  }
}

/** One `Header: answer` line per question — the text posted as the user's
 *  next message when a question card is submitted. */
export function formatAskUserAnswers(card: ToolCard): string {
  const au = card.askUser;
  if (!au) return '';
  return au.questions.map((q, i) => `${q.header}: ${askUserAnswer(au, i)}`).join('\n');
}

export interface TextSegment {
  kind: 'text';
  text: string;
}

/** Transient system message rendered as a small inline pill — not part of
 *  the assistant's textual response. Emitted by the server when something
 *  about the system behavior changes mid-stream (e.g., model fallback). */
export interface NoticeSegment {
  kind: 'notice';
  message: string;
}

export type AssistantSegment = TextSegment | ToolCard | NoticeSegment;

export interface UserTurn {
  role: 'user';
  text: string;
  /** Files that rode along with this message (for transcript display). The
   *  bytes live server-side keyed by `attachmentId`; this is metadata only. */
  attachments?: StagedAttachment[];
}

export interface AssistantTurn {
  role: 'assistant';
  thinking: string;
  thinkingExpanded: boolean;
  segments: AssistantSegment[];
  done: boolean;
  errorMessage: string;
  /** Where the current model call's output starts (set on iteration_start);
   *  a `retrying` event drops the turn back to it. Absent in transcripts
   *  persisted before automatic retries; nothing reads it after the turn. */
  attemptMark?: AttemptMark;
  /** Last moment the user could SEE progress — turn start, a text delta, a
   *  tool card appearing, or a tool result. Drives the "thinking — 45s"
   *  elapsed on the streaming dots, so a long adaptive-thinking stretch
   *  (which streams nothing visible) doesn't read as a hang. */
  lastVisibleProgressAt?: number;
  /** When the last thinking_delta arrived. The turn's thinking renders as one
   *  block at the TOP of the turn, so mid-turn reasoning (between tool calls)
   *  lands far above where the user is reading — the streaming dots use this
   *  to show the live thinking tail inline while summaries are arriving. */
  lastThinkingDeltaAt?: number;
}

export type Turn = UserTurn | AssistantTurn;

/** Singleton state for the Assistant tab. Lives for the lifetime of the
 *  browser session — survives route changes so navigating away from the
 *  Assistant tab does not destroy the conversation or interrupt an in-flight
 *  stream. The component is a thin view layer; everything stateful lives here.
 *
 *  We deliberately do NOT use BehaviorSubjects / observables for the state
 *  fields. Angular change detection re-reads the fields on each tick, so plain
 *  properties work fine and the template stays readable. */
@Injectable({ providedIn: 'root' })
export class AssistantStateService {
  // /init payload — fetched on first mount, refreshed in the background on
  // later mounts and on New chat (the chat model can change on Configuration).
  loadingInit = false;
  initError = '';
  initInfo: AssistantInit | null = null;
  toolNamesSet = new Set<string>();
  private initLoaded = false;
  private refreshingInit = false;

  // Conversation state.
  turns: Turn[] = [];
  draft = '';
  streaming = false;

  /** Files staged for the next message. Persist across turns (the agent may
   *  ask a clarifying question before using the file), then auto-clear once a
   *  create_pipeline / upload_data succeeds. Bytes live server-side; this is
   *  metadata only. */
  activeAttachments: StagedAttachment[] = [];
  /** Transient staging state for the composer's drop zone. */
  attachmentUploading = false;
  attachmentError = '';

  // Active SSE subscription. Held by the service so route changes don't
  // unsubscribe and cancel the server-side agent loop.
  private activeSub: Subscription | null = null;

  /** sessionStorage key for this tab's transcript (see chat-persistence). */
  private static readonly STORAGE_KEY = 'assistant.chat.transcript';

  constructor(private api: AssistantService) {
    const restored = loadChatState(AssistantStateService.STORAGE_KEY);
    if (restored) {
      this.turns = restored.turns;
      this.draft = restored.draft;
      this.resetInterruptedSchemaPulls();
    }
    // Catch a mid-stream refresh: snapshot whatever's on screen so it survives
    // the reload. Terminal transitions persist explicitly too.
    window.addEventListener('beforeunload', () => this.persist());
  }

  private persist(): void {
    saveChatState(AssistantStateService.STORAGE_KEY, this.turns, this.draft);
  }

  /** Fetches /init the first time (with the loading state). Later calls —
   *  every re-mount of the tab — refresh it in the background so the model
   *  line follows a Configuration → AI Providers change. */
  ensureInit(): void {
    if (this.initLoaded) { this.refreshInit(); return; }
    if (this.loadingInit) return;
    this.loadingInit = true;
    this.initError = '';
    this.api.init().subscribe({
      next: (info) => {
        this.initInfo = info;
        this.toolNamesSet = new Set(info.toolNames || []);
        this.loadingInit = false;
        this.initLoaded = true;
      },
      error: (err) => {
        this.initError = 'Could not initialize assistant: ' + (err?.error?.error || err?.message || 'unknown');
        this.loadingInit = false;
      }
    });
  }

  /** Background re-fetch of /init once the first load succeeded: never
   *  touches loadingInit/initError (no "Connecting…" flash); on error keeps
   *  the previous payload. One request at a time. */
  refreshInit(): void {
    if (!this.initLoaded || this.refreshingInit) return;
    this.refreshingInit = true;
    this.api.init().subscribe({
      next: (info) => {
        this.initInfo = info;
        this.toolNamesSet = new Set(info.toolNames || []);
        this.refreshingInit = false;
      },
      error: (err) => {
        console.warn('Assistant: could not refresh /init; keeping the previous model info', err);
        this.refreshingInit = false;
      }
    });
  }

  /** Send a new user message. Pushes a user turn + an empty assistant turn,
   *  opens the SSE stream, and dispatches events to mutate the assistant turn
   *  as they arrive. The subscription is held by the service so navigating
   *  away from the tab does NOT cancel it. */
  /** Stage a dropped/selected file. Resolves to the handle; the caller may
   *  ignore it (state is updated here). Rejects surface via `attachmentError`. */
  stageFile(file: File): void {
    this.attachmentError = '';
    this.attachmentUploading = true;
    this.api.stageAttachment(file).subscribe({
      next: (att) => {
        this.attachmentUploading = false;
        // De-dupe by filename — re-dropping the same file replaces the prior stage.
        this.activeAttachments = this.activeAttachments.filter(a => a.filename !== att.filename).concat(att);
      },
      error: (err) => {
        this.attachmentUploading = false;
        this.attachmentError = 'Could not attach file: ' +
          (err?.error?.error || err?.message || 'unknown');
      }
    });
  }

  removeAttachment(attachmentId: string): void {
    this.activeAttachments = this.activeAttachments.filter(a => a.attachmentId !== attachmentId);
  }

  clearAttachments(): void {
    this.activeAttachments = [];
    this.attachmentError = '';
  }

  /** A "Pull more rows" in flight when the page reloaded never returns:
   *  clear `loading` so the restored card's buttons work again. */
  private resetInterruptedSchemaPulls(): void {
    for (const t of this.turns) {
      if (t.role !== 'assistant') continue;
      for (const s of t.segments) {
        if (s.kind === 'tool' && s.schemaProposal?.loading) {
          s.schemaProposal.loading = false;
          s.schemaProposal.errorMessage = 'The page reloaded before more rows arrived. Pull again.';
        }
      }
    }
  }

  /** Mark every pending typed schema-proposal card skipped (the user typed a
   *  reply instead). A card's own buttons mark it submitted before sending. A
   *  preview-only card (typeGrid false) is informational and never skipped. */
  private skipPendingSchemaProposals(): void {
    for (const t of this.turns) {
      if (t.role !== 'assistant') continue;
      for (const s of t.segments) {
        if (s.kind === 'tool' && s.schemaProposal && s.schemaProposal.typeGrid !== false &&
            !s.schemaProposal.submitted && !s.schemaProposal.skipped) {
          s.schemaProposal.skipped = true;
          s.schemaProposal.loading = false;
        }
      }
    }
  }

  /** Mark every pending rule-proposal card skipped (the user typed a reply
   *  instead). A card's own buttons mark it submitted before sending. */
  private skipPendingRuleProposals(): void {
    for (const t of this.turns) {
      if (t.role !== 'assistant') continue;
      for (const s of t.segments) {
        if (s.kind === 'tool' && s.ruleProposal && !s.ruleProposal.submitted && !s.ruleProposal.skipped) {
          s.ruleProposal.skipped = true;
        }
      }
    }
  }

  /** Mark every pending `ask_user` card skipped. A card's own Submit marks it
   *  submitted before sending, so it is not affected. */
  private skipPendingAskUser(): void {
    for (const t of this.turns) {
      if (t.role !== 'assistant') continue;
      for (const s of t.segments) {
        if (s.kind === 'tool' && s.askUser && !s.askUser.submitted && !s.askUser.skipped) {
          s.askUser.skipped = true;
        }
      }
    }
  }

  send(text: string): void {
    const trimmed = text.trim();
    // Allow sending a bare file with no text — the attachment carries the intent.
    if (this.streaming) return;
    if (!trimmed && this.activeAttachments.length === 0) return;

    // A question card still waiting for answers is superseded by whatever
    // the user sends now (a typed reply, or another form's reply): collapse it.
    this.skipPendingAskUser();
    this.skipPendingSchemaProposals();
    this.skipPendingRuleProposals();

    const sentAttachments = this.activeAttachments.slice();
    this.turns.push({ role: 'user', text: trimmed, attachments: sentAttachments.length ? sentAttachments : undefined });
    const assistantTurn: AssistantTurn = {
      role: 'assistant',
      thinking: '',
      thinkingExpanded: false,
      segments: [],
      done: false,
      errorMessage: '',
      lastVisibleProgressAt: Date.now()
    };
    this.turns.push(assistantTurn);
    this.draft = '';
    this.streaming = true;
    this.persist();

    // Build outbound history. Skip the in-progress assistant turn; flatten
    // each prior assistant turn's text segments into one string and send its
    // finished tool calls (`toolCalls`) and question card (`askUser`) as
    // data. The server replays both as the tool_use / tool_result pairs the
    // model saw live, so a later turn remembers what it already listed,
    // created and tested.
    const priorToolCalls = this.turns.map(t =>
      t.role === 'assistant' && t !== assistantTurn ? toolCallsForHistory(t as AssistantTurn) : undefined);
    capHistoryToolCalls(priorToolCalls);
    const messages: ChatMessage[] = [];
    for (const [ti, t] of this.turns.entries()) {
      if (t.role === 'user') {
        // An attachment-only turn has empty text; send a short non-empty
        // placeholder so the wire content is never an empty string (which can
        // 400 on replay). The server appends the file descriptor to the
        // current turn regardless.
        const content = t.text || (t.attachments?.length ? '(see attached file)' : '');
        messages.push({ role: 'user', content });
      } else if (t === assistantTurn) {
        continue;
      } else {
        // Text segments, plus the turn's tool calls and any question card as
        // structured data: a tool-only or card-only turn has no text, and
        // without this the model never sees what it already did or asked.
        const content = t.segments
          .map(s => s.kind === 'text' ? (s as TextSegment).text : '')
          .join('');
        const card = t.segments.find(s => s.kind === 'tool' && !!(s as ToolCard).askUser) as ToolCard | undefined;
        const toolCalls = priorToolCalls[ti];
        if (content.trim().length > 0 || card?.askUser || toolCalls) {
          const m: ChatMessage = { role: 'assistant', content };
          if (card?.askUser) m.askUser = askUserForHistory(card.askUser);
          if (toolCalls) m.toolCalls = toolCalls;
          messages.push(m);
        }
      }
    }

    const outboundAttachments = sentAttachments.map(a => ({ attachmentId: a.attachmentId }));
    this.activeSub = this.api.chat(messages, outboundAttachments).subscribe({
      next: (evt) => this.handleEvent(evt, assistantTurn),
      error: (err) => {
        assistantTurn.errorMessage = err?.message || 'Connection error';
        assistantTurn.done = true;
        this.streaming = false;
        this.persist();
      },
      complete: () => {
        // The server always sends `done` (or `error`) before closing. A stream
        // that ends without either was cut by something in between — a proxy
        // idle timeout, a dropped network — so say so instead of ending silently.
        if (!assistantTurn.done && !assistantTurn.errorMessage) {
          assistantTurn.errorMessage = 'The connection closed before the reply finished. A tool call that was running may still complete on the server — check the Ops tab for its outcome, then continue the chat.';
        }
        assistantTurn.done = true;
        this.streaming = false;
        this.activeSub = null;
        this.persist();
      }
    });
  }

  /** Cancel the in-flight stream. The component's Stop button calls this. */
  stop(): void {
    if (!this.streaming) return;
    this.activeSub?.unsubscribe();
    this.activeSub = null;
    this.streaming = false;
    const last = this.turns[this.turns.length - 1];
    if (last && last.role === 'assistant') {
      last.done = true;
      if (!last.errorMessage && last.segments.length === 0 && !last.thinking) {
        last.errorMessage = 'Stopped.';
      }
    }
    this.persist();
  }

  /** Clear the conversation. Called by the New chat button and the catalog
   *  deep-link; also refreshes /init. */
  newChat(): void {
    this.stop();
    this.turns = [];
    this.draft = '';
    this.clearAttachments();
    clearChatState(AssistantStateService.STORAGE_KEY);
    // Reflect the current chat model (it may have changed on Configuration).
    this.refreshInit();
  }

  private handleEvent(evt: AssistantEvent, turn: AssistantTurn): void {
    // Automatic retry of a failed model call (shared/chat-retry.ts).
    if (handleRetryEvent(evt, turn)) return;
    // Anything the user can see counts as visible progress: streamed text, a
    // tool card appearing, a result landing, a thinking ticker updating.
    // Only iteration boundaries don't (nothing on screen changes).
    if (evt.type !== 'iteration_start') turn.lastVisibleProgressAt = Date.now();
    switch (evt.type) {
      case 'iteration_start':
        break;
      case 'thinking_delta':
        turn.thinking += evt.text;
        turn.lastThinkingDeltaAt = Date.now();
        break;
      case 'text_delta': {
        const tail = turn.segments[turn.segments.length - 1];
        if (tail && tail.kind === 'text') {
          tail.text += evt.text;
        } else {
          turn.segments.push({ kind: 'text', text: evt.text });
        }
        break;
      }
      case 'tool_use_start':
        turn.segments.push({
          kind: 'tool',
          id: evt.id,
          name: evt.name,
          input: null,
          result: '',
          isError: false,
          status: 'running',
          expanded: false,
          startedAt: Date.now()
        });
        break;
      case 'input_delta': {
        const card = this.findToolCard(turn, evt.id);
        if (card) card.inputChars = (card.inputChars || 0) + evt.chars;
        break;
      }
      case 'tool_use': {
        const card = this.findToolCard(turn, evt.id);
        if (card) {
          card.input = evt.input;
          // Input fully streamed — the server is now executing the tool.
          card.executingSince = Date.now();
        }
        break;
      }
      case 'tool_result': {
        const card = this.findToolCard(turn, evt.id);
        if (card) {
          card.result = evt.result;
          card.isError = evt.isError;
          card.status = evt.isError ? 'error' : 'ok';
          // Drop the staged attachment only once the data has actually been
          // LOADED (upload_data) — not after create_pipeline. The load step
          // needs the same attachment, and create_pipeline can report ok at the
          // tool level while still needing a retry, so clearing there would
          // strip the file out from under the very next call.
          if (!evt.isError && evt.name === 'upload_data' && this.activeAttachments.length) {
            this.activeAttachments = [];
          }
        }
        break;
      }
      case 'secret_request': {
        // No corresponding tool_use card may exist yet — synthesize one if
        // necessary. Either way, attach the form metadata so the template
        // renders the inline credentials form on this card.
        let card = this.findToolCard(turn, evt.id);
        if (!card) {
          card = {
            kind: 'tool',
            id: evt.id,
            name: 'request_tap_secret_from_user',
            input: { name: evt.secretName, fields: evt.fieldNames, reason: evt.reason },
            result: '',
            isError: false,
            status: 'ok',
            expanded: false
          };
          turn.segments.push(card);
        }
        card.status = 'ok';
        const initialFieldValues: Record<string, string> = {};
        for (const f of evt.fieldNames) initialFieldValues[f] = '';
        card.secretRequest = {
          secretName: evt.secretName,
          fieldNames: evt.fieldNames,
          reason: evt.reason,
          mode: 'new',
          selectedExisting: '',
          fieldValues: initialFieldValues,
          submitting: false,
          submitted: false,
          cancelled: false,
          errorMessage: ''
        };
        break;
      }
      case 'ask_user': {
        // Same shape as secret_request: synthesize the card if no tool_use
        // arrived, then attach the question-card state.
        let card = this.findToolCard(turn, evt.id);
        if (!card) {
          card = {
            kind: 'tool',
            id: evt.id,
            name: 'ask_user',
            input: { questions: evt.questions },
            result: '',
            isError: false,
            status: 'ok',
            expanded: false
          };
          turn.segments.push(card);
        }
        card.status = 'ok';
        card.askUser = {
          questions: evt.questions || [],
          selections: {},
          other: {},
          submitted: false,
          skipped: false,
          summary: ''
        };
        break;
      }
      case 'schema_proposal': {
        // Same shape as secret_request: synthesize the card if no tool_use
        // arrived, then attach the proposal state. A later tool_result only
        // closes the card; the proposal state stays.
        let card = this.findToolCard(turn, evt.id);
        if (!card) {
          card = {
            kind: 'tool',
            id: evt.id,
            name: 'propose_pipeline_schema',
            input: { tap: evt.tap },
            result: '',
            isError: false,
            status: 'ok',
            expanded: false
          };
          turn.segments.push(card);
        }
        card.status = 'ok';
        card.schemaProposal = {
          tap: evt.tap,
          typeGrid: evt.typeGrid !== false,
          sampleRowCount: evt.sampleRowCount || 0,
          preview: (evt.preview || []).slice(0, SCHEMA_PREVIEW_RENDER_CAP).map(r => ({ ...r })),
          // Fewer rows than even the default test size, and none cut off:
          // the tap has nothing more to pull.
          exhausted: !evt.recordsTruncated && (evt.sampleRowCount || 0) < SCHEMA_DEFAULT_TEST_ROWS,
          statusMessage: '',
          fields: schemaProposalRows(evt.fields),
          // The agent may have proposed from more than the default 20 rows.
          limit: Math.max(SCHEMA_DEFAULT_TEST_ROWS, evt.sampleRowCount || 0),
          loading: false,
          submitted: false,
          errorMessage: ''
        };
        break;
      }
      case 'rule_proposal': {
        // Same shape as ask_user: synthesize the card if no tool_use arrived,
        // then attach the proposal state. A later tool_result only closes the
        // card; the proposal state stays.
        let card = this.findToolCard(turn, evt.id);
        if (!card) {
          card = {
            kind: 'tool',
            id: evt.id,
            name: 'propose_pipeline_rules',
            input: { kind: evt.kind, pipeline: evt.pipeline, items: (evt.items || []).map(i => ({ ...i })) },
            result: '',
            isError: false,
            status: 'ok',
            expanded: false
          };
          turn.segments.push(card);
        }
        card.status = 'ok';
        const ruleKind: RuleProposalState['kind'] = evt.kind === 'transformation' ? 'transformation' : 'data_quality';
        card.ruleProposal = {
          kind: ruleKind,
          pipeline: evt.pipeline || '',
          items: ruleProposalRows(evt.items),
          submitted: false,
          skipped: false,
          summary: '',
          ...(ruleKind === 'data_quality' ? { onFailure: 'error' as const } : {})
        };
        break;
      }
      case 'notice':
        turn.segments.push({ kind: 'notice', message: evt.message });
        break;
      case 'done':
        turn.done = true;
        // A turn that ends with no text, no tool call and no error would
        // otherwise show as a blank bubble; say what happened instead.
        if (!turn.errorMessage && !turn.segments.some(s =>
          s.kind === 'tool' || (s.kind === 'text' && (s as TextSegment).text.trim().length > 0))) {
          turn.errorMessage = EMPTY_REPLY_MESSAGE;
        }
        break;
      case 'error':
        turn.errorMessage = evt.message;
        turn.done = true;
        settleUnrunToolCards(turn.segments);
        break;
    }
  }

  private findToolCard(turn: AssistantTurn, id: string): ToolCard | undefined {
    for (let i = turn.segments.length - 1; i >= 0; i--) {
      const s = turn.segments[i];
      if (s.kind === 'tool' && s.id === id) return s as ToolCard;
    }
    return undefined;
  }
}
