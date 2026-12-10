import { Component, OnInit, OnDestroy, ViewChild, ElementRef, AfterViewInit, AfterViewChecked, NgZone, HostListener, Injector } from '@angular/core';
import { ActivatedRoute, Router } from '@angular/router';
import { AssistantStateService, AssistantTurn, ToolCard, TextSegment, askUserAnswer, askUserSelected, askUserOptions, askUserNotSetUp, askUserApplyAvailable, isExclusiveAskOption, formatAskUserAnswers, schemaProposalRows, schemaReplyName, SchemaProposalState, SCHEMA_PREVIEW_RENDER_CAP, RuleProposalState, ruleReplyItems, ruleReplyText, ruleSkipText } from './assistant-state.service';
import { SecretsService } from '../secrets.service';
import { TapService } from '../tap.service';
import { PipelineService } from '../pipeline.service';
import { ApprovalsService, PolicyToolOutcome } from '../approvals.service';
import { httpErrorText } from '../shared/http-error';
import { providerDisplayName } from '../shared/provider-label';
import { AuthService } from '../auth.service';
import { NotSetUpDestination } from '../assistant.service';
import { ConfigAssistantStateService } from '../config-chat/config-assistant-state.service';

interface StarterPrompt {
  label: string;
  prompt: string;
}

@Component({
    selector: 'app-assistant',
    templateUrl: './assistant.component.html',
    styleUrls: ['./assistant.component.css'],
    standalone: false
})
export class AssistantComponent implements OnInit, OnDestroy, AfterViewInit, AfterViewChecked {
  // Static UI config — fine to keep in the component.
  starterPrompts: StarterPrompt[] = [
    { label: 'SEC filings',  prompt: 'Find a source of US public-company SEC filings and build a tap and pipeline.' },
    { label: 'Weather data', prompt: 'Pull current weather data from a public API and create a pipeline for it.' },
    { label: 'Taxi trips',   prompt: 'Ingest the most recent NYC taxi trip data into a pipeline.' },
    { label: 'GitHub repos', prompt: 'Find a way to pull the most-starred GitHub repos of the past week and pipe them into Datris.' }
  ];

  @ViewChild('composerEl') composerEl?: ElementRef<HTMLTextAreaElement>;
  @ViewChild('scrollContainer') scrollContainer?: ElementRef<HTMLDivElement>;

  private scrollPending = false;
  private lastTurnCount = 0;
  private wasStreaming = false;

  /** Names of existing tap secrets — used by the credentials form's
   *  "Use existing secret" dropdown. Loaded lazily the first time a form
   *  shows up. */
  existingTapSecrets: string[] = [];
  private existingTapSecretsLoaded = false;

  /** 1s heartbeat driving the live elapsed counter on running tool cards.
   *  The interval runs outside Angular and only re-enters the zone while a
   *  stream is active, so an idle tab pays nothing for it. */
  nowTick = Date.now();
  private tickHandle?: ReturnType<typeof setInterval>;

  constructor(
    public state: AssistantStateService,
    private secretsService: SecretsService,
    private tapService: TapService,
    private pipelineService: PipelineService,
    private route: ActivatedRoute,
    private router: Router,
    private zone: NgZone,
    private auth: AuthService,
    private injector: Injector
  ) { }

  ngOnInit(): void {
    this.state.ensureInit();
    this.refreshDestinationChips();
    this.scrollPending = true;
    this.zone.runOutsideAngular(() => {
      this.tickHandle = setInterval(() => {
        if (this.state.streaming) {
          this.zone.run(() => { this.nowTick = Date.now(); });
          this.pollTapGeneration();
        }
      }, 1000);
    });

    // When the user navigated in from a specific catalog (e.g. clicked
    // "Describe to Assistant" inside a catalog card), start a fresh chat so
    // the new request isn't grafted onto an unrelated prior conversation.
    // Seed the composer with an instruction that names the catalog so the
    // model assigns it on the create_tap / create_pipeline calls it makes.
    const catalogParam = this.route.snapshot.queryParamMap.get('catalog');
    if (catalogParam) {
      this.state.newChat();
      // Named catalog: short context prefix that names the catalog so the
      // model carries it onto the create_tap / create_pipeline calls. For
      // Uncataloged there's nothing to anchor, so leave the composer empty.
      const seed = catalogParam === 'Uncataloged'
        ? ''
        : `In the "${catalogParam}" catalog: `;
      this.state.draft = seed;
      requestAnimationFrame(() => {
        const el = this.composerEl?.nativeElement;
        if (el) {
          el.focus();
          el.setSelectionRange(seed.length, seed.length);
          this.autoGrowComposer();
        }
      });
    }
  }

  ngOnDestroy(): void {
    if (this.tickHandle) clearInterval(this.tickHandle);
  }

  /** Seconds a running tool card has been going, anchored to execution start
   *  when known (input fully streamed) else card creation. 0 when not running. */
  toolElapsedSeconds(seg: ToolCard): number {
    if (seg.status !== 'running') return 0;
    const base = seg.executingSince || seg.startedAt;
    if (!base) return 0;
    return Math.max(0, Math.floor((this.nowTick - base) / 1000));
  }

  /** "42s" under a minute, "3m 07s" beyond. Shown once a call stops being
   *  instant (≥5s) so quick tools stay visually quiet. */
  toolElapsedLabel(seg: ToolCard): string {
    const s = this.toolElapsedSeconds(seg);
    if (s < 60) return s + 's';
    return Math.floor(s / 60) + 'm ' + String(s % 60).padStart(2, '0') + 's';
  }

  /** After 45s of actual execution, explain WHY it's slow instead of letting
   *  the spinner read as a hang — long AI generations and the server's
   *  transient-error retry ladder both live inside a single tool call. */
  toolSlowHint(seg: ToolCard): boolean {
    return seg.status === 'running' && !!seg.executingSince &&
      (this.nowTick - seg.executingSince) >= 45000;
  }

  /** Elapsed label for a silent streaming stretch — long adaptive-thinking
   *  runs stream nothing visible, and bare dots read as a hang after a
   *  while. Empty until 10s of no visible progress, then "thinking — 45s". */
  streamingElapsedLabel(turn: AssistantTurn): string {
    if (turn.done || !turn.lastVisibleProgressAt) return '';
    const s = Math.floor((this.nowTick - turn.lastVisibleProgressAt) / 1000);
    if (s < 10) return '';
    const label = s < 60 ? s + 's' : Math.floor(s / 60) + 'm ' + String(s % 60).padStart(2, '0') + 's';
    return 'thinking — ' + label;
  }

  /** Live thinking tail for the streaming dots. The turn's full reasoning
   *  renders in one block at the TOP of the turn, so mid-turn thinking
   *  (between tool calls) would otherwise scroll in far above the reading
   *  position. Shown only while summaries are actively arriving (a delta in
   *  the last 8s) — a stale tail during a non-thinking wait would mislead. */
  streamingThinkingTail(turn: AssistantTurn): string {
    if (turn.done || !turn.thinking || !turn.lastThinkingDeltaAt) return '';
    if (this.nowTick - turn.lastThinkingDeltaAt > 8000) return '';
    return this.thinkingTicker(turn);
  }

  /** Per-card last-poll timestamps for the tap-generation progress poll. */
  private genPollLast = new Map<string, number>();

  /** While a `create_tap` with an `instruction` is executing, poll the
   *  server's generation-progress endpoint (every ~3s per card, starting a
   *  few seconds in) so the card can say what the 1–3 minute call is doing.
   *  Best-effort: a failed poll just leaves the generic hint in place. */
  private pollTapGeneration(): void {
    const turn = this.state.turns[this.state.turns.length - 1];
    if (!turn || turn.role !== 'assistant') return;
    for (const seg of turn.segments) {
      if (seg.kind !== 'tool' || seg.status !== 'running' || seg.name !== 'create_tap') continue;
      const tapName = seg.input && seg.input.name;
      if (!tapName || !seg.input.instruction || !seg.executingSince) continue;
      if (this.nowTick - seg.executingSince < 4000) continue;
      const last = this.genPollLast.get(seg.id) || 0;
      if (this.nowTick - last < 3000) continue;
      this.genPollLast.set(seg.id, this.nowTick);
      this.tapService.generateStatus(tapName).subscribe({
        next: (s) => this.zone.run(() => { seg.genProgress = s && s.active ? s : undefined; }),
        error: () => { /* keep the generic hint */ }
      });
    }
  }

  /** Phase-specific text for a running create_tap generation; empty when no
   *  live progress is known (the generic slow hint covers that case). */
  toolGenHint(seg: ToolCard): string {
    const p = seg.genProgress;
    if (seg.status !== 'running' || !p || !p.active) return '';
    const s = p.elapsedSeconds || 0;
    const elapsed = s < 60 ? s + 's' : Math.floor(s / 60) + 'm ' + String(s % 60).padStart(2, '0') + 's';
    switch (p.phase) {
      case 'retrying-format':
        return 'Model output needed reformatting — running a second attempt (' + elapsed + ' total).';
      case 'storing':
        return 'Storing the generated script…';
      default:
        return 'Generating the tap script with AI — ' + elapsed + ' so far (typically 1–3 minutes).';
    }
  }

  /** Ensure the existing tap secrets list is loaded for the form dropdown.
   *  Idempotent — first call fetches, subsequent calls no-op. */
  private ensureTapSecretsLoaded(): void {
    if (this.existingTapSecretsLoaded) return;
    this.existingTapSecretsLoaded = true;
    this.secretsService.listSecrets('tap').subscribe({
      next: (names) => { this.existingTapSecrets = names || []; },
      error: () => { this.existingTapSecrets = []; }
    });
  }

  ngAfterViewInit(): void {
    // First paint after navigating to (or back to) the tab: jump to the bottom
    // of any existing conversation so the user sees the latest state, and
    // resize the composer in case the user had draft text in progress before
    // they navigated away.
    this.scrollToBottom();
    requestAnimationFrame(() => this.autoGrowComposer());
  }

  ngAfterViewChecked(): void {
    // Two reasons to auto-scroll:
    //   1. We just navigated in and there's an existing conversation.
    //   2. A new turn arrived since the last check.
    const turnCount = this.state.turns.length;
    if (this.scrollPending || turnCount !== this.lastTurnCount || this.state.streaming) {
      this.scrollPending = false;
      this.lastTurnCount = turnCount;
      this.scrollToBottom();
    }
    // When a stream finishes, drop focus back into the composer so the user
    // can immediately type a follow-up. Skip if they've already moved focus
    // into another field (e.g., a credentials form rendered inside a turn).
    if (this.wasStreaming && !this.state.streaming) {
      this.wasStreaming = false;
      const active = document.activeElement as HTMLElement | null;
      const tag = active?.tagName;
      const inField = tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || !!active?.isContentEditable;
      if (!inField) {
        requestAnimationFrame(() => this.composerEl?.nativeElement.focus());
      }
    } else if (this.state.streaming) {
      this.wasStreaming = true;
    }
  }

  private scrollToBottom(): void {
    const el = this.scrollContainer?.nativeElement;
    if (el) el.scrollTop = el.scrollHeight;
  }

  // -------- Empty-state / state accessors --------

  get isEmptyState(): boolean {
    return !this.state.loadingInit && !this.state.initError && this.state.turns.length === 0;
  }

  /** Chat provider and model from /assistant/init (aiConfigForChat), e.g.
   *  "Anthropic · claude-fable-5-1 · extended thinking on". Empty when the
   *  server reports no model (older server / not configured). */
  get modelLine(): string {
    const info = this.state.initInfo;
    if (!info || !info.model) return '';
    return providerDisplayName(info.provider) + ' · ' + info.model +
      (info.extendedThinking ? ' · extended thinking on' : '');
  }

  /** Whether the current user can navigate to /configuration (mirrors the
   *  top-nav gate) so the model line never offers a link that bounces. */
  get canSeeConfig(): boolean {
    return !this.auth.userAuthEnabled || this.auth.current()?.role === 'admin';
  }

  get reasoningLabel(): string {
    return (this.state.initInfo?.provider || '').toLowerCase() === 'openai' ? '💭 Reasoning' : '💭 Thinking';
  }

  // -------- Composer actions --------

  fillFromStarter(p: StarterPrompt): void {
    this.state.draft = p.prompt;
    requestAnimationFrame(() => {
      this.composerEl?.nativeElement.focus();
      this.autoGrowComposer();
    });
  }

  onComposerKeydown(e: KeyboardEvent): void {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      if (this.state.streaming) return;
      this.send();
    }
  }

  /** Resize the composer textarea to fit its content. Called on every input
   *  event. Caps at max-height (CSS) — the textarea scrolls beyond that.
   *  Resets to single-line when the draft is empty. */
  autoGrowComposer(): void {
    const el = this.composerEl?.nativeElement;
    if (!el) return;
    // Setting to 'auto' first lets scrollHeight reflect the actual content
    // height; otherwise the previous explicit height clamps the measurement.
    el.style.height = 'auto';
    el.style.height = el.scrollHeight + 'px';
  }

  send(): void {
    this.state.send(this.state.draft);
    requestAnimationFrame(() => {
      this.composerEl?.nativeElement.focus();
      // Snap back to single-line after sending.
      this.autoGrowComposer();
    });
  }

  stop(): void {
    this.state.stop();
  }

  // -------- File attachment (drag-drop + picker) --------

  /** Highlight state for the composer drop zone. */
  dragOver = false;

  onFileSelected(e: Event): void {
    const input = e.target as HTMLInputElement;
    const file = input.files && input.files[0];
    if (file) this.state.stageFile(file);
    // Reset so re-selecting the same file fires `change` again.
    input.value = '';
  }

  onDragOver(e: DragEvent): void {
    if (this.state.streaming) return;
    e.preventDefault();
    this.dragOver = true;
  }

  onDragLeave(e: DragEvent): void {
    e.preventDefault();
    this.dragOver = false;
  }

  onDrop(e: DragEvent): void {
    e.preventDefault();
    this.dragOver = false;
    if (this.state.streaming) return;
    const file = e.dataTransfer?.files && e.dataTransfer.files[0];
    if (file) this.state.stageFile(file);
  }

  newChat(): void {
    this.state.newChat();
    requestAnimationFrame(() => this.composerEl?.nativeElement.focus());
  }

  // -------- Friendly labels for tool cards --------

  toolLabel(card: ToolCard): { icon: string; label: string } {
    const name = card.name;
    const input = card.input || {};
    const arg = (k: string): string => {
      const v = input[k];
      return typeof v === 'string' && v.length > 0 ? v : '';
    };

    switch (name) {
      case 'ask_user':              return { icon: '❓', label: 'Asking you a few questions' };
      case 'web_search':            return { icon: '🔍', label: 'Searching the web' + (arg('query') ? ` for ${arg('query')}` : '') };
      case 'create_tap':            return { icon: '🛠',  label: 'Creating tap' + (arg('name') ? ` ${arg('name')}` : '') };
      case 'update_tap':            return { icon: '✏️', label: 'Updating tap' + (arg('name') ? ` ${arg('name')}` : '') };
      case 'propose_pipeline_schema':
        // A preview-only proposal (typeGrid false) is a sample-data card.
        if (card.schemaProposal?.typeGrid === false) {
          return { icon: '🧮', label: 'Sampling data' + (arg('tap') ? ` for ${arg('tap')}` : '') };
        }
        return { icon: '🧮', label: 'Proposing column types' + (arg('tap') ? ` for ${arg('tap')}` : '') };
      case 'test_tap':              return { icon: '▶️', label: 'Testing tap' + (arg('name') ? ` ${arg('name')}` : '') };
      case 'run_tap':               return { icon: '▶️', label: 'Running tap' + (arg('name') ? ` ${arg('name')}` : '') };
      case 'create_pipeline':       return { icon: '🛠',  label: 'Creating pipeline' + (arg('name') ? ` ${arg('name')}` : '') };
      case 'get_pipeline':          return { icon: '🔎', label: 'Inspecting pipeline' + (arg('name') ? ` ${arg('name')}` : '') };
      case 'create_tap_secret':     return { icon: '🔐', label: 'Creating secret' + (arg('name') ? ` ${arg('name')}` : '') };
      case 'update_secret':         return { icon: '🔐', label: 'Updating secret' + (arg('name') ? ` ${arg('name')}` : '') };
      case 'list_taps':             return { icon: '📋', label: 'Listing existing taps' };
      case 'list_pipelines':        return { icon: '📋', label: 'Listing existing pipelines' };
      case 'list_tap_secrets':      return { icon: '🔐', label: 'Checking existing tap secrets' };
      case 'get_tap_secret_fields': return { icon: '🔐', label: 'Inspecting secret' + (arg('name') ? ` ${arg('name')}` : '') };
      case 'query_postgres':        return { icon: '🔎', label: 'Querying Postgres' };
      case 'query_mongodb':         return { icon: '🔎', label: 'Querying MongoDB' };
      case 'query_natural':         return { icon: '🔎', label: 'Answering with RAG' };
    }
    if (name.startsWith('list_postgres_')) {
      return { icon: '📋', label: 'Listing Postgres ' + name.substring('list_postgres_'.length) };
    }
    if (name.startsWith('list_mongodb_')) {
      return { icon: '📋', label: 'Listing MongoDB ' + name.substring('list_mongodb_'.length) };
    }
    if (name.startsWith('search_')) {
      return { icon: '🔎', label: 'Searching ' + name.substring('search_'.length) };
    }
    if (name.startsWith('delete_')) {
      return { icon: '🗑',  label: 'Deleting ' + (arg('name') || name.substring('delete_'.length)) };
    }
    return { icon: '▸', label: 'Called ' + name };
  }

  /** Agent-policy outcome carried in a tool result: the call is queued for a
   *  person ("pending_approval") or was refused ("policy_denied"). Parsed
   *  once per result string and memoized — this runs from the template. */
  private policyOutcomes = new Map<string, PolicyToolOutcome | null>();

  policyOutcome(card: ToolCard): PolicyToolOutcome | null {
    if (card.status === 'running' || !card.result) return null;
    const key = card.id + '\u0000' + card.result;
    if (!this.policyOutcomes.has(key)) {
      this.policyOutcomes.set(key, ApprovalsService.parseToolOutcome(card.result));
    }
    return this.policyOutcomes.get(key) || null;
  }

  openApprovals(): void {
    this.router.navigate(['/ops', 'activity'], { fragment: 'approvals' });
  }

  toolStatusIcon(card: ToolCard): string {
    if (card.status === 'running') return '…';
    if (card.status === 'ok') return '✓';
    return '✕';
  }

  toggleToolCard(card: ToolCard): void {
    card.expanded = !card.expanded;
  }

  toggleThinking(turn: AssistantTurn): void {
    turn.thinkingExpanded = !turn.thinkingExpanded;
  }

  /** True while any tool card in the turn is still running — its own dots
   *  cover the activity, so the turn-level streaming indicator hides. */
  hasRunningTool(turn: AssistantTurn): boolean {
    return turn.segments.some(s => s.kind === 'tool' && s.status === 'running');
  }

  /** Live tail of the streaming reasoning, flattened to one line for the
   *  collapsed thinking row — shows WHAT the model is working through. */
  thinkingTicker(turn: AssistantTurn): string {
    const flat = turn.thinking.replace(/\s+/g, ' ').trim();
    return flat.length > 90 ? '…' + flat.slice(-90) : flat;
  }

  /** Human-readable size of the tool input streamed so far. */
  inputSize(card: ToolCard): string {
    const n = card.inputChars || 0;
    return n < 1024 ? n + ' B' : (n / 1024).toFixed(1) + ' KB';
  }

  formatJson(value: any): string {
    if (value === null || value === undefined) return '';
    try {
      const str = typeof value === 'string' ? value : JSON.stringify(value, null, 2);
      const MAX = 8000;
      if (str.length > MAX) return str.substring(0, MAX) + '\n…[truncated]';
      return str;
    } catch {
      return String(value);
    }
  }

  // -------- "Open tap / pipeline" links at end of turn --------

  createdTaps(turn: AssistantTurn): string[] {
    return this.collectSuccessNames(turn, 'create_tap');
  }

  createdPipelines(turn: AssistantTurn): string[] {
    return this.collectSuccessNames(turn, 'create_pipeline');
  }

  private collectSuccessNames(turn: AssistantTurn, toolName: string): string[] {
    const names: string[] = [];
    for (const s of turn.segments) {
      if (s.kind === 'tool' && s.name === toolName && s.status === 'ok') {
        const n = s.input?.name;
        if (typeof n === 'string' && n.length > 0 && !names.includes(n)) names.push(n);
      }
    }
    return names;
  }

  trackByIndex(index: number): number {
    return index;
  }

  // -------- Credentials form on `request_tap_secret_from_user` cards --------

  /** Called when the template needs the dropdown list — kicks off the secrets
   *  fetch on first render of any secret form. */
  onSecretFormVisible(): void {
    this.ensureTapSecretsLoaded();
  }

  /** Submit the credentials form on a tool card. Stores the secret via the
   *  existing /api/v1/secrets endpoint (values go straight to Vault — never
   *  through chat), then auto-sends a follow-up user message so the agent
   *  knows to resume. */
  submitSecretForm(card: ToolCard): void {
    const sr = card.secretRequest;
    if (!sr || sr.submitting || sr.submitted) return;
    sr.errorMessage = '';

    if (sr.mode === 'existing') {
      if (!sr.selectedExisting) {
        sr.errorMessage = 'Pick a secret to continue.';
        return;
      }
      sr.submitted = true;
      this.state.draft = '';
      // Resume the conversation. The agent reads this as a normal user reply.
      this.sendSystemReply(`Use the existing tap secret \`${sr.selectedExisting}\` for this — its values are already in Vault.`);
      return;
    }

    // mode === 'new'
    const name = (sr.secretName || '').trim();
    if (!name) {
      sr.errorMessage = 'Missing secret name.';
      return;
    }
    const fields: Record<string, string> = {};
    for (const key of sr.fieldNames) {
      const value = (sr.fieldValues[key] || '').trim();
      if (!value) {
        sr.errorMessage = `Field \`${key}\` is required.`;
        return;
      }
      fields[key] = value;
    }
    // Auto-tag as tap secret so the platform's ownership rules apply.
    fields['_type'] = 'tap';

    sr.submitting = true;
    this.secretsService.putSecret(name, fields).subscribe({
      next: () => {
        sr.submitting = false;
        sr.submitted = true;
        // Wipe in-memory values so they aren't lurking in component state.
        for (const k of Object.keys(sr.fieldValues)) sr.fieldValues[k] = '';
        // Refresh the dropdown cache so the new secret shows up in any
        // subsequent credentials form.
        this.existingTapSecretsLoaded = false;
        this.sendSystemReply(`I saved the tap secret \`${name}\` with fields ${sr.fieldNames.map(f => '`' + f + '`').join(', ')}. The values are stored in Vault — use this secret name when creating the tap.`);
      },
      error: (err) => {
        sr.submitting = false;
        sr.errorMessage = 'Save failed: ' + httpErrorText(err, 'unknown');
      }
    });
  }

  /** Whether a credentials-form field should be masked (rendered as
   *  type="password") by default. Heuristic on the field NAME — not on the
   *  value.
   *
   *  Default-mask policy: anything the agent put in a credentials form is
   *  likely sensitive. Even fields that "look like identifiers" (e.g.
   *  AWS_ACCESS_KEY_ID) are half of a credential pair and shouldn't be
   *  shoulder-readable. Only allow-list truly non-sensitive operational
   *  details: regions, hostnames, ports, endpoints, user-agents, database
   *  names. Everything else stays masked. */
  isSecretField(name: string): boolean {
    const n = (name || '').toLowerCase();
    // Non-sensitive identifier shapes — operational details, not secrets.
    if (n === 'region' || n.endsWith('_region')) return false;
    if (n === 'host' || n.endsWith('_host') || n === 'hostname' || n.endsWith('_hostname')) return false;
    if (n === 'port' || n.endsWith('_port')) return false;
    if (n.includes('endpoint') || n.includes('url')) return false;
    if (n.includes('user_agent') || n.includes('useragent')) return false;
    if (n === 'database' || n.endsWith('_database') || n === 'db_name' || n === 'dbname') return false;
    if (n === 'schema' || n.endsWith('_schema')) return false;
    if (n === 'bucket' || n.endsWith('_bucket')) return false;
    if (n === 'project' || n.endsWith('_project') || n === 'project_id') return false;
    if (n === 'account' || n.endsWith('_account_id')) return false;
    // Default: mask. AWS_ACCESS_KEY_ID, USERNAME, EMAIL, anything else — all
    // treated as potentially sensitive until the user reveals.
    return true;
  }

  cancelSecretForm(card: ToolCard): void {
    const sr = card.secretRequest;
    if (!sr || sr.submitted) return;
    sr.cancelled = true;
    for (const k of Object.keys(sr.fieldValues)) sr.fieldValues[k] = '';
    this.sendSystemReply(`I'd rather not provide credentials right now — stop here.`);
  }

  // -------- Inline question card (ask_user) --------

  isAskUserSelected(card: ToolCard, index: number, label: string): boolean {
    return !!card.askUser && askUserSelected(card.askUser, index).has(label);
  }

  /** The open question tab, clamped so a persisted or stale index is safe. */
  askUserActive(card: ToolCard): number {
    const au = card.askUser;
    if (!au || au.questions.length === 0) return 0;
    const i = au.active ?? 0;
    return Math.min(Math.max(0, i), au.questions.length - 1);
  }

  setAskUserActive(card: ToolCard, index: number): void {
    const au = card.askUser;
    if (!au || au.submitted || au.skipped) return;
    au.active = Math.min(Math.max(0, index), au.questions.length - 1);
  }

  /** One question has a selected option or Other text. */
  askUserAnswered(card: ToolCard, index: number): boolean {
    const au = card.askUser;
    return !!au && askUserAnswer(au, index).length > 0;
  }

  /** Radio behaviour for single-select questions, checkbox for multi-select.
   *  A single-select pick moves to the next tab, as the Claude Code dialog
   *  does; multi-select stays put so more boxes can be ticked. */
  toggleAskUserOption(card: ToolCard, index: number, label: string): void {
    const au = card.askUser;
    if (!au || au.submitted || au.skipped) return;
    const selected = askUserSelected(au, index);
    if (au.questions[index]?.multiSelect) {
      if (selected.has(label)) {
        selected.delete(label);
      } else {
        // An exclusive option (None / no change / skip) cannot be combined:
        // ticking it clears the others, ticking another clears it.
        const q = au.questions[index];
        const opts = q.options || [];
        const exclusive = (l: string) => {
          const o = opts.find(x => x.label === l);
          return !!o && isExclusiveAskOption(q, o);
        };
        if (exclusive(label)) {
          selected.clear();
        } else {
          for (const l of Array.from(selected)) if (exclusive(l)) selected.delete(l);
        }
        selected.add(label);
      }
    } else {
      const wasOnly = selected.has(label) && selected.size === 1;
      selected.clear();
      if (!wasOnly) {
        selected.add(label);
        if (index < au.questions.length - 1) this.setAskUserActive(card, index + 1);
      }
    }
  }

  /** Submit is enabled once every question has a selected option or Other text. */
  askUserComplete(card: ToolCard): boolean {
    const au = card.askUser;
    if (!au || au.questions.length === 0) return false;
    return au.questions.every((_, i) => askUserAnswer(au, i).length > 0);
  }

  /** Post the answers as the user's next message — the same resume path as
   *  the credentials form. */
  submitAskUser(card: ToolCard): void {
    const au = card.askUser;
    if (!au || au.submitted || au.skipped || this.state.streaming) return;
    const text = formatAskUserAnswers(card);
    au.summary = text;
    au.submitted = true;
    this.sendSystemReply(text);
  }

  /** "Answer in chat instead": collapse the card and hand focus to the composer. */
  skipAskUser(card: ToolCard): void {
    const au = card.askUser;
    if (!au || au.submitted || au.skipped) return;
    au.skipped = true;
    requestAnimationFrame(() => this.composerEl?.nativeElement.focus());
  }

  // -------- Destination question: supported but not set up --------

  /** The line a chip shows on hover (D4). */
  static readonly CHIP_SECRET_LINE = 'Needs a connection secret. Set it up under Configuration > Secrets.';
  static readonly CHIP_SERVICE_LINE = 'Not running on this install. Your administrator can enable it; see the installation guide.';

  /** Each structured destination's page on the docs site. The UI owns this
   *  mapping (the server sends only the canonical name); a name not listed
   *  here renders as a plain, non-link chip. */
  static readonly DESTINATION_DOCS: Readonly<Record<string, string>> = {
    snowflake: 'https://docs.datris.ai/destinations/snowflake',
    databricks: 'https://docs.datris.ai/destinations/databricks',
    sqlserver: 'https://docs.datris.ai/destinations/sql-server',
    mongodb: 'https://docs.datris.ai/destinations/mongodb',
    postgres: 'https://docs.datris.ai/destinations/postgres',
    objectstore: 'https://docs.datris.ai/destinations/object-store'
  };

  private chipRefreshInFlight = false;
  /** When the last availability read was issued (0: none yet, or the
   *  "Set up a destination" link was used since). */
  private chipRefreshAt = 0;
  /** Least time between two window-focus refreshes: each read runs live
   *  probes server-side. Mount always refreshes. */
  static readonly CHIP_FOCUS_REFRESH_MS = 12000;

  /** The model's options plus any the card added on return. */
  askOptions(card: ToolCard, index: number): { label: string; description: string; exclusive?: boolean }[] {
    return card.askUser ? askUserOptions(card.askUser, index) : [];
  }

  /** "Also supported, not set up here" chips for one question. */
  askChips(card: ToolCard, index: number): NotSetUpDestination[] {
    return card.askUser ? askUserNotSetUp(card.askUser, index) : [];
  }

  askChipReason(c: NotSetUpDestination): string {
    return c.needs === 'secret' ? AssistantComponent.CHIP_SECRET_LINE : AssistantComponent.CHIP_SERVICE_LINE;
  }

  /** The chip's docs page, or null for a name the UI does not know. */
  askChipDocsUrl(c: NotSetUpDestination): string | null {
    return Object.prototype.hasOwnProperty.call(AssistantComponent.DESTINATION_DOCS, c.name)
      ? AssistantComponent.DESTINATION_DOCS[c.name]
      : null;
  }

  /** Accessible name of a linked chip: what it is, what is missing, and
   *  that it opens the documentation in a new tab. */
  askChipLinkLabel(c: NotSetUpDestination): string {
    return c.label + ', not set up. ' + this.askChipReason(c) + ' Opens the documentation in a new tab.';
  }

  /** "Set up a destination": for someone who may open Configuration, when a
   *  chip needs a connection secret (D5). */
  showAskChipLink(card: ToolCard, index: number): boolean {
    return this.canSeeConfig && this.askChips(card, index).some(c => c.needs === 'secret');
  }

  /** Go to Configuration > Secrets and leave a draft in the Configuration
   *  chat naming the destinations; nothing is sent, the card stays open. */
  openDestinationSetup(card: ToolCard, index: number): void {
    const labels = this.askChips(card, index).filter(c => c.needs === 'secret').map(c => c.label);
    if (labels.length === 0) return;
    // Coming back from setting it up must refresh at once, whatever the
    // focus throttle says.
    this.chipRefreshAt = 0;
    const configChat = this.injector.get(ConfigAssistantStateService, null);
    if (configChat && !(configChat.draft || '').trim()) {
      configChat.seedDraft('Help me add a connection secret so I can load data into ' + AssistantComponent.orJoin(labels) + '.');
    }
    this.router.navigate(['/configuration'], { queryParams: { tab: 'secrets' } });
  }

  private static orJoin(items: string[]): string {
    if (items.length <= 1) return items.join('');
    if (items.length === 2) return items[0] + ' or ' + items[1];
    return items.slice(0, -1).join(', ') + ', or ' + items[items.length - 1];
  }

  /** On return (init, window focus): when a pending card shows chips,
   *  re-read which destinations are available and turn any now listed into
   *  options on the same card (D6). A failed or empty read changes nothing. */
  @HostListener('window:focus')
  onWindowFocus(): void {
    if (Date.now() - this.chipRefreshAt < AssistantComponent.CHIP_FOCUS_REFRESH_MS) return;
    this.refreshDestinationChips();
  }

  refreshDestinationChips(): void {
    if (this.chipRefreshInFlight) return;
    const pending = this.pendingChipCards();
    if (pending.length === 0) return;
    const svc: any = this.pipelineService;
    if (!svc || typeof svc.getAvailableDestinations !== 'function') return;
    this.chipRefreshInFlight = true;
    this.chipRefreshAt = Date.now();
    svc.getAvailableDestinations().subscribe({
      next: (available: string[]) => {
        this.chipRefreshInFlight = false;
        for (const card of this.pendingChipCards()) askUserApplyAvailable(card.askUser!, available);
      },
      error: () => { this.chipRefreshInFlight = false; }
    });
  }

  private pendingChipCards(): ToolCard[] {
    const out: ToolCard[] = [];
    for (const t of this.state.turns) {
      if (t.role !== 'assistant') continue;
      for (const s of (t as AssistantTurn).segments) {
        if (s.kind !== 'tool') continue;
        const au = (s as ToolCard).askUser;
        if (!au || au.submitted || au.skipped) continue;
        if (au.questions.some((_, i) => askUserNotSetUp(au, i).length > 0)) out.push(s as ToolCard);
      }
    }
    return out;
  }

  askUserSummaryLines(card: ToolCard): string[] {
    return (card.askUser?.summary || '').split('\n').filter(l => l.trim().length > 0);
  }

  // -------- Schema-proposal card (propose_pipeline_schema) --------

  /** Destination types offered in the grid dropdown. Copied from
   *  DestTypesDialogComponent.types (the source of truth); keep in sync. */
  readonly schemaTypes = ['string', 'boolean', 'int', 'bigint', 'float', 'double', 'date', 'timestamp'];

  /** Preview cell text is clipped like DestTypeInference.maxSampleLength. */
  private static readonly SCHEMA_CELL_MAX = 80;
  /** "Pull more rows" multiplies the limit by this, up to SCHEMA_LIMIT_CAP
   *  (the server's maxTestPreviewRecords). */
  private static readonly SCHEMA_LIMIT_STEP = 5;
  private static readonly SCHEMA_LIMIT_CAP = 500;

  /** Preview columns: the union of the preview rows' keys, in first-seen order. */
  schemaPreviewColumns(card: ToolCard): string[] {
    const cols: string[] = [];
    for (const row of card.schemaProposal?.preview || []) {
      if (!row || typeof row !== 'object') continue;
      for (const k of Object.keys(row)) if (!cols.includes(k)) cols.push(k);
    }
    return cols;
  }

  schemaPreviewRows(card: ToolCard): any[] {
    return (card.schemaProposal?.preview || []).slice(0, SCHEMA_PREVIEW_RENDER_CAP);
  }

  /** Footer under the preview: how many of the reviewed rows are on screen. */
  schemaPreviewFooter(card: ToolCard): string {
    const sp = card.schemaProposal;
    if (!sp) return '';
    const shown = this.schemaPreviewRows(card).length;
    const total = Math.max(sp.sampleRowCount || 0, shown);
    if (total === 0) return '';
    return shown < total ? `Showing ${shown} of ${total} rows` : `${total} ${total === 1 ? 'row' : 'rows'}`;
  }

  /** Why "Pull more rows" is disabled, or '' when it is usable. Never
   *  disabled silently: the card shows this next to the button. */
  schemaPullBlocked(sp: SchemaProposalState): string {
    if (sp.loading) return '';
    if (sp.exhausted) return `All ${sp.sampleRowCount} ${sp.sampleRowCount === 1 ? 'row' : 'rows'} pulled`;
    if ((sp.limit || 0) >= AssistantComponent.SCHEMA_LIMIT_CAP) return `Maximum ${AssistantComponent.SCHEMA_LIMIT_CAP} rows`;
    if (this.state.streaming) return 'Wait for the Assistant to finish';
    return '';
  }

  /** The row limit the next "Pull more rows" asks for. */
  schemaNextLimit(sp: SchemaProposalState): number {
    return Math.min((sp.limit || 20) * AssistantComponent.SCHEMA_LIMIT_STEP, AssistantComponent.SCHEMA_LIMIT_CAP);
  }

  /** One preview / sample value as clipped display text. */
  schemaCell(value: any): string {
    if (value === null || value === undefined) return '';
    const s = typeof value === 'object' ? JSON.stringify(value) : String(value);
    const max = AssistantComponent.SCHEMA_CELL_MAX;
    return s.length <= max ? s : s.substring(0, max) + '…';
  }

  /** The grid's reason cell: why the column stayed text (`stringReason` is
   *  `{value, blocked}` from the server), else the thin-evidence `note`. */
  schemaReason(f: { stringReason?: any; note?: string | null }): string {
    const r = f.stringReason;
    if (r && typeof r === 'object') {
      const value = this.schemaCell(r.value);
      return r.blocked ? `stayed text — found '${value}', would be ${r.blocked}` : `stayed text — found '${value}'`;
    }
    if (typeof r === 'string' && r.trim()) return r;
    return f.note || '';
  }

  schemaSamples(f: { samples?: any[] }): string {
    return (f.samples || []).map(v => this.schemaCell(v)).join(', ');
  }

  /** Confirm types: post the grid as the next user message in the fixed shape
   *  the prompt rule expects. A preview-only card (typeGrid false) is
   *  informational and sends nothing. */
  confirmSchemaGrid(card: ToolCard): void {
    const sp = card.schemaProposal;
    if (!sp || !sp.typeGrid || sp.submitted || sp.skipped || sp.loading || this.state.streaming) return;
    const text =
      `Confirmed schema for tap \`${sp.tap}\` (${sp.sampleRowCount} rows reviewed): ` +
      sp.fields.map(f => `${schemaReplyName(f.name)} ${f.type}`).join(', ');
    this.submitSchemaReply(card, text);
  }

  /** Keep all as text: every column stays `string`. */
  keepAllStrings(card: ToolCard): void {
    const sp = card.schemaProposal;
    if (!sp || !sp.typeGrid || sp.submitted || sp.skipped || sp.loading || this.state.streaming) return;
    this.submitSchemaReply(card, `Keep every column as string for tap \`${sp.tap}\`.`);
  }

  private submitSchemaReply(card: ToolCard, text: string): void {
    const sp = card.schemaProposal!;
    sp.submitted = true;
    sp.errorMessage = '';
    sp.summary = text;
    this.sendSystemReply(text);
  }

  /** Pull more rows: re-run the tap test at a higher limit and re-propose from
   *  those rows, refreshing the card in place. No model turn. A type the user
   *  already changed is kept; untouched columns take the new recommendation. */
  pullMoreRows(card: ToolCard): void {
    const sp = card.schemaProposal;
    if (!sp || sp.submitted || sp.skipped || sp.loading || !sp.typeGrid || sp.exhausted) return;
    if ((sp.limit || 0) >= AssistantComponent.SCHEMA_LIMIT_CAP) return;
    const limit = this.schemaNextLimit(sp);
    sp.loading = true;
    sp.errorMessage = '';
    sp.statusMessage = '';
    const fail = (msg: string) => {
      sp.loading = false;
      sp.errorMessage = msg;
    };
    this.tapService.runTap(sp.tap, 'test', limit).subscribe({
      next: (res: any) => {
        if (!res || res.status !== 'success') {
          fail('Tap test failed: ' + (res?.error || res?.message || 'no rows returned'));
          return;
        }
        if (sp.skipped || sp.submitted) return;
        const records: any[] = Array.isArray(res.records) ? res.records : [];
        this.pipelineService.proposeSchema(records, res.columns).subscribe({
          next: (proposal: any) => {
            if (sp.skipped || sp.submitted) return;
            const userTypes = new Map<string, string>();
            for (const f of sp.fields) if (f.type !== f.recommended) userTypes.set(f.name, f.type);
            const rows = schemaProposalRows(proposal?.fields);
            for (const r of rows) {
              const kept = userTypes.get(r.name);
              if (kept) r.type = kept;
            }
            sp.fields = rows;
            // The preview shows every pulled record (render-capped; the box scrolls).
            sp.preview = records.slice(0, SCHEMA_PREVIEW_RENDER_CAP);
            sp.sampleRowCount = typeof proposal?.sampleRowCount === 'number' ? proposal.sampleRowCount : records.length;
            sp.limit = limit;
            // Fewer rows than asked for, none cut off: the tap has no more.
            const produced = typeof res.recordCount === 'number' ? res.recordCount : records.length;
            sp.exhausted = !res.recordsTruncated && produced < limit;
            const n = sp.sampleRowCount;
            sp.statusMessage = `Pulled ${n} ${n === 1 ? 'row' : 'rows'}` +
              (sp.exhausted ? ' (all the tap returned)' : '') + '; types re-checked.';
            sp.loading = false;
          },
          error: (err) => fail('Could not re-propose types: ' + httpErrorText(err, 'unknown'))
        });
      },
      error: (err) => fail('Tap test failed: ' + httpErrorText(err, 'unknown'))
    });
  }

  /** Rule-proposal card is still open for edits (not answered, no turn running). */
  private ruleCardOpen(card: ToolCard): RuleProposalState | null {
    const rp = card.ruleProposal;
    if (!rp || rp.submitted || rp.skipped || this.state.streaming) return null;
    return rp;
  }

  ruleCardTitle(rp: RuleProposalState): string {
    return rp.kind === 'transformation' ? 'Proposed transformations for' : 'Proposed data-quality checks for';
  }

  /** At least one ticked row has text, so Confirm has something to send. */
  hasRuleText(rp: RuleProposalState): boolean {
    return ruleReplyItems(rp).length > 0;
  }

  /** At least one row is ticked: the toggle button reads Clear all. */
  anyRuleTicked(rp: RuleProposalState): boolean {
    return !!rp && rp.items.some(i => i.enabled);
  }

  /** Clear all / Select all: untick every row when any is ticked, else tick
   *  every row. Rows are never removed or reordered. */
  toggleAllRules(card: ToolCard): void {
    const rp = this.ruleCardOpen(card);
    if (!rp) return;
    const enabled = !this.anyRuleTicked(rp);
    for (const item of rp.items) item.enabled = enabled;
  }

  toggleRule(card: ToolCard, index: number): void {
    const rp = this.ruleCardOpen(card);
    if (!rp || !rp.items[index]) return;
    rp.items[index].enabled = !rp.items[index].enabled;
  }

  /** Data-quality card: what a failing row does ('error' rejects the run,
   *  'warn' logs it and keeps loading). Ignored once answered or mid-turn. */
  setRuleOnFailure(card: ToolCard, value: 'error' | 'warn'): void {
    const rp = this.ruleCardOpen(card);
    if (!rp || rp.kind !== 'data_quality') return;
    if (value !== 'error' && value !== 'warn') return;
    rp.onFailure = value;
  }

  /** Add rule: append an enabled empty row for the user to type into. */
  addRule(card: ToolCard): void {
    const rp = this.ruleCardOpen(card);
    if (!rp) return;
    rp.items.push({ text: '', column: '', enabled: true });
  }

  removeRule(card: ToolCard, index: number): void {
    const rp = this.ruleCardOpen(card);
    if (!rp) return;
    rp.items.splice(index, 1);
  }

  /** Confirm: post the ticked, non-blank rows renumbered 1..n in the fixed
   *  shape the prompt rule expects. */
  confirmRules(card: ToolCard): void {
    const rp = this.ruleCardOpen(card);
    if (!rp || !this.hasRuleText(rp)) return;
    this.submitRuleReply(rp, ruleReplyText(rp));
  }

  /** Skip: no checks (or no transformations) for this pipeline. */
  skipRules(card: ToolCard): void {
    const rp = this.ruleCardOpen(card);
    if (!rp) return;
    this.submitRuleReply(rp, ruleSkipText(rp));
  }

  private submitRuleReply(rp: RuleProposalState, text: string): void {
    rp.submitted = true;
    rp.summary = text;
    this.sendSystemReply(text);
  }

  /** Send a follow-up message on the user's behalf to resume the agent loop.
   *  Bypasses the composer so it shows up as a normal user turn in the chat. */
  private sendSystemReply(text: string): void {
    this.state.draft = text;
    this.state.send(text);
  }
}
