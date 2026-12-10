/**
 * Story: Assistant structured question cards (plans/stories/assistant-question-cards.md),
 * Steps 5-8, Acceptance bullet 2.
 *
 * The server emits `ask_user {type,id,questions}` when the agent calls the
 * UI-only `ask_user` tool. AssistantStateService attaches
 * `askUser = { questions, selections, other, submitted, skipped, summary }`
 * to the matching tool card (synthesizing the card if no tool_use arrived),
 * `formatAskUserAnswers(card)` renders `Header: answer` lines, and
 * AssistantComponent.submitAskUser posts them through the same resume path
 * as the credentials form (`state.send`). While a card is pending the generic
 * tool body (input/result JSON) is hidden, like the secret form.
 *
 * New symbols are read loosely (`as any`) so a missing export fails these
 * specs at runtime instead of breaking compilation of every other spec.
 */
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { provideRouter, Router, RouterModule } from '@angular/router';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { of, Subject } from 'rxjs';

import * as stateModule from './assistant-state.service';
import { AssistantComponent } from './assistant.component';
import { AssistantStateService, askUserForHistory } from './assistant-state.service';
import { AssistantService } from '../assistant.service';
import { SecretsService } from '../secrets.service';
import { TapService } from '../tap.service';
import { ApprovalsService } from '../approvals.service';
import { AuthService } from '../auth.service';
import { PipelineService } from '../pipeline.service';
import { ConfigAssistantStateService } from '../config-chat/config-assistant-state.service';
import { saveChatState } from '../shared/chat-persistence';

const QUESTIONS = [
  {
    header: 'Source', question: 'Which weather API should the tap call?', multiSelect: false,
    options: [
      { label: 'Open-Meteo', description: 'Free, no key needed' },
      { label: 'NWS', description: 'US only' }
    ]
  },
  {
    header: 'Schedule', question: 'Which runs do you want?', multiSelect: true,
    options: [
      { label: 'Hourly', description: 'Every hour' },
      { label: 'Daily', description: 'Once a day' }
    ]
  }
];

const INIT = {
  toolCount: 0, toolNames: [], workflowReference: '',
  provider: 'anthropic', model: 'claude-opus-5-5', extendedThinking: false
};

function formatAskUserAnswers(card: any): string {
  // Computed key: a static `.formatAskUserAnswers` is a webpack load error while the export is missing.
  const exportName = 'formatAskUserAnswers';
  const fn = (stateModule as any)[exportName];
  expect(typeof fn).withContext('formatAskUserAnswers must be exported from assistant-state.service').toBe('function');
  return fn(card);
}

describe('Assistant question cards (ask_user)', () => {
  let fixture: ComponentFixture<AssistantComponent>;
  let el: HTMLElement;
  let state: AssistantStateService;
  let stream: Subject<any>;
  let chatSpy: jasmine.Spy;

  beforeEach(() => {
    sessionStorage.removeItem('assistant.chat.transcript');
    stream = new Subject<any>();
    chatSpy = jasmine.createSpy('chat').and.callFake(() => stream.asObservable());
    TestBed.configureTestingModule({
      declarations: [AssistantComponent],
      imports: [FormsModule],
      schemas: [CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA],
      providers: [
        provideRouter([]),
        AssistantStateService,
        { provide: AssistantService, useValue: { init: () => of(INIT), chat: chatSpy } },
        { provide: SecretsService, useValue: { listSecrets: () => of([]) } },
        { provide: TapService, useValue: { generateStatus: () => of({ active: false }) } },
        { provide: ApprovalsService, useValue: {} }
      ]
    });
    state = TestBed.inject(AssistantStateService);
  });

  afterEach(() => {
    fixture?.destroy();
    sessionStorage.removeItem('assistant.chat.transcript');
  });

  function mount(): void {
    fixture = TestBed.createComponent(AssistantComponent);
    el = fixture.nativeElement as HTMLElement;
    fixture.detectChanges();
  }

  function card(id: string): any {
    const turn: any = state.turns[state.turns.length - 1];
    return turn.segments.find((s: any) => s.kind === 'tool' && s.id === id);
  }

  /** Start a turn and end it on an ask_user card (the server stops the loop). */
  function askAndFinish(id = 'toolu_ask', withToolUse = false): any {
    state.send('I want a tap that pulls weather data');
    if (withToolUse) {
      stream.next({ type: 'tool_use_start', id, name: 'ask_user' });
      stream.next({ type: 'tool_use', id, name: 'ask_user', input: { questions: QUESTIONS } });
    }
    stream.next({ type: 'ask_user', id, questions: QUESTIONS });
    stream.next({ type: 'done' });
    stream.complete();
    return card(id);
  }

  // ------------------------------------------------------------ state ---

  it('an ask_user event with no prior tool_use synthesizes a tool card with askUser', () => {
    const c = askAndFinish('toolu_ask', false);
    expect(c).withContext('a tool card must be synthesized for the ask_user id').toBeTruthy();
    expect(c.name).toBe('ask_user');
    expect(c.status).not.toBe('running');
    expect(c.askUser).withContext('askUser must be set on the card').toBeTruthy();
    expect(c.askUser.questions).toEqual(QUESTIONS);
    expect(c.askUser.submitted).toBeFalse();
    expect(c.askUser.skipped).toBeFalse();
    expect(state.streaming).toBeFalse();
  });

  it('an ask_user event after tool_use attaches askUser to the existing card (no duplicate)', () => {
    askAndFinish('toolu_ask2', true);
    const turn: any = state.turns[state.turns.length - 1];
    const cards = turn.segments.filter((s: any) => s.kind === 'tool' && s.id === 'toolu_ask2');
    expect(cards.length).toBe(1);
    expect(cards[0].askUser?.questions).toEqual(QUESTIONS);
  });

  it('a card-only turn is sent in history as an assistant message carrying the card as data, never as prose', () => {
    const c = askAndFinish('toolu_hist', true);
    c.askUser.submitted = true; // as submitAskUser does before sending
    state.send('Source: NWS\nSchedule: Hourly');
    const history: any[] = chatSpy.calls.mostRecent().args[0];
    expect(history.map((m: any) => m.role)).toEqual(['user', 'assistant', 'user']);
    expect(history[1].askUser).toEqual({ questions: QUESTIONS, submitted: true });
    // The model copied the old bracketed text record back as prose on later
    // turns; the card must not appear in the assistant text at all.
    expect(history[1].content).not.toContain('ask_user');
    expect(history[1].content).not.toContain('Tool call');
    for (const q of QUESTIONS) expect(history[1].content).not.toContain(q.question);
    expect(history[2].content).toBe('Source: NWS\nSchedule: Hourly');
  });

  it('a skipped card is recorded in history with submitted false', () => {
    const c = askAndFinish('toolu_hist_skip', true);
    state.send('actually skip the tap, just do a live read');
    expect(c.askUser.skipped).toBeTrue();
    const history: any[] = chatSpy.calls.mostRecent().args[0];
    expect(history.map((m: any) => m.role)).toEqual(['user', 'assistant', 'user']);
    expect(history[1].askUser).toEqual({ questions: QUESTIONS, submitted: false });
    expect(history[1].content).not.toContain('ask_user');
  });

  // ------------------------------------------------------- formatting ---

  function formCard(selections: Record<number, Set<string>>, other: Record<number, string> = {}): any {
    return {
      kind: 'tool', id: 'x', name: 'ask_user', input: {}, result: '', isError: false, status: 'ok', expanded: false,
      askUser: { questions: QUESTIONS, selections, other, submitted: false, skipped: false, summary: '' }
    };
  }

  it('formatAskUserAnswers: single select gives one Header: label line per question', () => {
    const text = formatAskUserAnswers(formCard({ 0: new Set(['NWS']), 1: new Set(['Daily']) }));
    expect(text.split('\n').map(l => l.trim()).filter(l => l)).toEqual(['Source: NWS', 'Schedule: Daily']);
  });

  it('formatAskUserAnswers: multi-select joins labels with ", "', () => {
    const text = formatAskUserAnswers(formCard({ 0: new Set(['Open-Meteo']), 1: new Set(['Hourly', 'Daily']) }));
    expect(text.split('\n').map(l => l.trim()).filter(l => l)).toEqual(['Source: Open-Meteo', 'Schedule: Hourly, Daily']);
  });

  it('formatAskUserAnswers: Other text is the answer, and is combined with labels when both are used', () => {
    const text = formatAskUserAnswers(formCard(
      { 0: new Set<string>(), 1: new Set(['Hourly']) },
      { 0: 'Tomorrow.io', 1: 'every 15 minutes' }
    ));
    const lines = text.split('\n').map(l => l.trim()).filter(l => l);
    expect(lines.length).toBe(2);
    expect(lines[0]).toBe('Source: Tomorrow.io');
    expect(lines[1].startsWith('Schedule: ')).toBeTrue();
    expect(lines[1]).toContain('Hourly');
    expect(lines[1]).toContain('every 15 minutes');
  });

  // --------------------------------------------------------- component ---

  it('submitAskUser sends the formatted answers through state.send and marks the card submitted', () => {
    mount();
    const c = askAndFinish();
    expect(c?.askUser).toBeTruthy();
    c.askUser.selections = { 0: new Set(['NWS']), 1: new Set(['Hourly', 'Daily']) };
    c.askUser.other = {};
    const expected = formatAskUserAnswers(c);
    const sendSpy = spyOn(state, 'send').and.callThrough();

    const comp: any = fixture.componentInstance;
    expect(typeof comp.submitAskUser).withContext('AssistantComponent.submitAskUser').toBe('function');
    comp.submitAskUser(c);

    expect(sendSpy).toHaveBeenCalledTimes(1);
    expect(sendSpy.calls.mostRecent().args[0]).toBe(expected);
    expect(c.askUser.submitted).toBeTrue();
    const lastUser: any = [...state.turns].reverse().find((t: any) => t.role === 'user');
    expect(lastUser.text).toContain('Source: NWS');
    expect(lastUser.text).toContain('Schedule: Hourly, Daily');
  });

  it('skipAskUser marks the card skipped and sends nothing', () => {
    mount();
    const c = askAndFinish();
    const sendSpy = spyOn(state, 'send');
    const comp: any = fixture.componentInstance;
    expect(typeof comp.skipAskUser).withContext('AssistantComponent.skipAskUser').toBe('function');
    comp.skipAskUser(c);
    expect(c.askUser.skipped).toBeTrue();
    expect(c.askUser.submitted).toBeFalse();
    expect(sendSpy).not.toHaveBeenCalled();
  });

  it('a typed reply while a card is pending sends normally and marks the card skipped', () => {
    mount();
    const c = askAndFinish();
    expect(c?.askUser).toBeTruthy();
    state.draft = 'Use Open-Meteo, hourly, into Postgres';
    fixture.componentInstance.send();
    const lastUser: any = [...state.turns].reverse().find((t: any) => t.role === 'user');
    expect(lastUser.text).toBe('Use Open-Meteo, hourly, into Postgres');
    expect(c.askUser.skipped).toBeTrue();
    expect(c.askUser.submitted).toBeFalse();
  });

  it('a pending card renders its questions and hides the generic tool body', () => {
    mount();
    const c = askAndFinish();
    expect(c?.askUser).toBeTruthy();
    c.expanded = true;
    fixture.detectChanges();
    const text = (el.textContent || '').replace(/\s+/g, ' ');
    expect(text).toContain('Which weather API should the tap call?');
    expect(text).toContain('Open-Meteo');
    expect(text).toContain('Free, no key needed');
    expect(el.querySelector('.tool-body')).withContext('generic tool body must be hidden for an ask_user card').toBeNull();
  });

  it('a multi-question card shows one tab at a time; picking a single-select answer advances', () => {
    mount();
    const c = askAndFinish('toolu_tabs');
    c.expanded = true;
    fixture.detectChanges();
    const tabs = Array.from(el.querySelectorAll('.ask-tab')).map(t => (t.textContent || '').replace(/\s+/g, ' ').trim());
    expect(tabs).toEqual(['1Source', '2Schedule']);
    let text = (el.textContent || '').replace(/\s+/g, ' ');
    expect(text).toContain('Which weather API should the tap call?');
    expect(text).not.toContain('Which runs do you want?');
    expect(el.querySelector('.ask-actions .secret-btn-save')?.textContent?.trim()).toBe('Next');

    fixture.componentInstance.toggleAskUserOption(c, 0, 'Open-Meteo');
    fixture.detectChanges();
    expect(fixture.componentInstance.askUserActive(c)).toBe(1);
    text = (el.textContent || '').replace(/\s+/g, ' ');
    expect(text).toContain('Which runs do you want?');
    expect(text).not.toContain('Which weather API should the tap call?');
    const first = el.querySelector('.ask-tab') as HTMLElement;
    expect(first.classList).toContain('ask-tab-answered');
    expect(first.querySelector('.ask-tab-mark')?.textContent?.trim()).toBe('✓');

    const submit = Array.from(el.querySelectorAll('.ask-actions button')).find(b => b.textContent?.trim() === 'Submit') as HTMLButtonElement;
    expect(submit).withContext('Submit shows on the last tab').toBeTruthy();
    expect(submit.disabled).withContext('Submit stays disabled until every tab is answered').toBeTrue();

    fixture.componentInstance.toggleAskUserOption(c, 1, 'Daily');
    fixture.detectChanges();
    expect(fixture.componentInstance.askUserActive(c)).withContext('multi-select does not auto-advance').toBe(1);
    expect((Array.from(el.querySelectorAll('.ask-actions button')).find(b => b.textContent?.trim() === 'Submit') as HTMLButtonElement).disabled).toBeFalse();

    (el.querySelector('.ask-tab') as HTMLElement).click();
    fixture.detectChanges();
    expect(fixture.componentInstance.askUserActive(c)).withContext('clicking a chip returns to that tab').toBe(0);
  });

  it('askUserActive clamps a stale persisted index', () => {
    mount();
    const c = askAndFinish('toolu_clamp');
    c.askUser.active = 99;
    expect(fixture.componentInstance.askUserActive(c)).toBe(1);
    c.askUser.active = -3;
    expect(fixture.componentInstance.askUserActive(c)).toBe(0);
  });

  it('a question without options renders only a text box and is answered by typing', () => {
    mount();
    const qs = [
      QUESTIONS[0],
      { header: 'Locations', question: 'Which places should it cover?', multiSelect: false, options: [] }
    ];
    state.send('I want a tap that pulls weather data');
    stream.next({ type: 'ask_user', id: 'toolu_free', questions: qs });
    stream.next({ type: 'done' });
    stream.complete();
    const c = card('toolu_free');
    c.expanded = true;
    fixture.componentInstance.setAskUserActive(c, 1);
    fixture.detectChanges();
    expect(el.querySelector('.ask-options')).withContext('no option buttons for a free-text question').toBeNull();
    const box = el.querySelector('.ask-other') as HTMLInputElement;
    expect(box.placeholder).toBe('Type your answer');
    expect(fixture.componentInstance.askUserAnswered(c, 1)).toBeFalse();
    c.askUser.other[1] = 'Boston, MA; Denver, CO';
    expect(fixture.componentInstance.askUserAnswered(c, 1)).toBeTrue();
    c.askUser.selections[0] = new Set(['NWS']);
    expect(formatAskUserAnswers(c)).toBe('Source: NWS\nLocations: Boston, MA; Denver, CO');
    expect(askUserForHistory(c.askUser)).toEqual({ questions: qs, submitted: false });
  });

  it('a seven-option question renders seven option rows plus the Other input', () => {
    mount();
    const labels = ['MongoDB', 'PostgreSQL', 'Object store', 'Snowflake', 'Databricks', 'SQL Server', 'Live Read'];
    const qs = [{
      header: 'Destination', question: 'Where should the rows land?', multiSelect: false,
      options: labels.map(label => ({ label, description: 'd' }))
    }];
    state.send('I want a pipeline from a CSV');
    stream.next({ type: 'ask_user', id: 'toolu_seven', questions: qs });
    stream.next({ type: 'done' });
    stream.complete();
    const c = card('toolu_seven');
    c.expanded = true;
    fixture.detectChanges();
    const rows = Array.from(el.querySelectorAll('.ask-options .ask-option'));
    expect(rows.length).withContext('every option is its own row').toBe(7);
    expect(rows.map(r => (r.querySelector('.ask-option-label')?.textContent || '').trim())).toEqual(labels);
    expect(el.querySelectorAll('.ask-other').length).withContext('the Other input is still shown').toBe(1);
  });

  // -------------------------------------------------------------------
  // Story: Assistant cards: Clear all on rule proposals, exclusive "None" on
  // multi-select questions (plans/stories/assistant-card-clear-all-exclusive-option.md),
  // Acceptance bullets 2-3. On a multiSelect question an option flagged
  // `exclusive: true` (or, without the flag, a label matching the narrow
  // None/Skip/No change regex) clears the others when ticked and is cleared
  // when another is ticked. `isExclusiveAskOption(question, option)` is an
  // exported pure helper in assistant-state.service.

  function extrasQuestion(multiSelect: boolean, flag: boolean, firstLabel = 'None'): any {
    const first: any = { label: firstLabel, description: 'Nothing extra' };
    if (flag) first.exclusive = true;
    return {
      header: 'Extras', question: 'Which extras do you want?', multiSelect,
      options: [first, { label: 'A', description: 'a' }, { label: 'B', description: 'b' }, { label: 'C', description: 'c' }]
    };
  }

  function askWith(id: string, qs: any[]): any {
    state.send('I want a pipeline from a CSV');
    stream.next({ type: 'ask_user', id, questions: qs });
    stream.next({ type: 'done' });
    stream.complete();
    return card(id);
  }

  function selectedOf(c: any, index = 0): string[] {
    return Array.from(stateModule.askUserSelected(c.askUser, index)).sort();
  }

  function pick(c: any, index: number, ...labels: string[]): void {
    for (const l of labels) fixture.componentInstance.toggleAskUserOption(c, index, l);
  }

  it('exclusive: A then None (flagged) leaves only None', () => {
    mount();
    const c = askWith('toolu_ex1', [extrasQuestion(true, true)]);
    pick(c, 0, 'A', 'None');
    expect(selectedOf(c)).toEqual(['None']);
  });

  it('exclusive: None (flagged) then B leaves only B', () => {
    mount();
    const c = askWith('toolu_ex2', [extrasQuestion(true, true)]);
    pick(c, 0, 'None', 'B');
    expect(selectedOf(c)).toEqual(['B']);
  });

  it('exclusive: A then B still combine', () => {
    mount();
    const c = askWith('toolu_ex3', [extrasQuestion(true, true)]);
    pick(c, 0, 'A', 'B');
    expect(selectedOf(c)).toEqual(['A', 'B']);
  });

  it('exclusive: label "None" without the flag behaves the same (label fallback)', () => {
    mount();
    const c = askWith('toolu_ex4', [extrasQuestion(true, false)]);
    pick(c, 0, 'A', 'None');
    expect(selectedOf(c)).withContext('A then None').toEqual(['None']);
    pick(c, 0, 'B');
    expect(selectedOf(c)).withContext('None then B').toEqual(['B']);
    pick(c, 0, 'C');
    expect(selectedOf(c)).withContext('B then C combine').toEqual(['B', 'C']);
  });

  it('exclusive: a label "No schedule" without the flag is not exclusive', () => {
    mount();
    const c = askWith('toolu_ex5', [extrasQuestion(true, false, 'No schedule')]);
    pick(c, 0, 'A', 'No schedule');
    expect(selectedOf(c)).toEqual(['A', 'No schedule']);
    pick(c, 0, 'B');
    expect(selectedOf(c)).toEqual(['A', 'B', 'No schedule']);
  });

  it('exclusive: the same options on a single-select question keep radio behaviour (one selection, auto-advance)', () => {
    mount();
    const c = askWith('toolu_ex6', [extrasQuestion(false, true), QUESTIONS[1]]);
    pick(c, 0, 'A');
    expect(selectedOf(c)).toEqual(['A']);
    expect(fixture.componentInstance.askUserActive(c)).withContext('a single-select pick advances').toBe(1);
    pick(c, 0, 'None');
    expect(selectedOf(c)).toEqual(['None']);
    pick(c, 0, 'B');
    expect(selectedOf(c)).toEqual(['B']);
  });

  it('exclusive: the submitted answer line after A then None is "Extras: None"', () => {
    mount();
    const c = askWith('toolu_ex7', [extrasQuestion(true, true)]);
    pick(c, 0, 'A', 'None');
    const sendSpy = spyOn(state, 'send');
    (fixture.componentInstance as any).submitAskUser(c);
    expect(sendSpy).toHaveBeenCalledTimes(1);
    expect(sendSpy.calls.mostRecent().args[0]).toBe('Extras: None');
  });

  function isExclusiveAskOption(q: any, o: any): boolean {
    const exportName = 'isExclusiveAskOption';
    const fn = (stateModule as any)[exportName];
    expect(typeof fn).withContext('isExclusiveAskOption must be exported from assistant-state.service').toBe('function');
    return typeof fn === 'function' ? fn(q, o) : (undefined as any);
  }

  it('isExclusiveAskOption: flag true is exclusive on multiSelect only', () => {
    const multi = { header: 'H', question: 'Q?', multiSelect: true, options: [] };
    const single = { header: 'H', question: 'Q?', multiSelect: false, options: [] };
    expect(isExclusiveAskOption(multi, { label: 'Leave it', description: '', exclusive: true })).toBe(true);
    expect(isExclusiveAskOption(single, { label: 'Leave it', description: '', exclusive: true })).toBe(false);
    expect(isExclusiveAskOption(single, { label: 'None', description: '' })).withContext('label fallback is multi-select only').toBe(false);
  });

  it('isExclusiveAskOption: label fallback matches the narrow none/skip/no change set only', () => {
    const multi = { header: 'H', question: 'Q?', multiSelect: true, options: [] };
    for (const label of ['none', 'None of the above', 'Skip', 'No change', 'no thanks', '  None  ']) {
      expect(isExclusiveAskOption(multi, { label, description: '' })).withContext(`"${label}" is exclusive`).toBe(true);
    }
    for (const label of ['No schedule', 'Nonexistent', 'Skip weekends']) {
      expect(isExclusiveAskOption(multi, { label, description: '' })).withContext(`"${label}" is not exclusive`).toBe(false);
    }
  });
});

/**
 * Story: The Assistant's destination question also shows the supported
 * destinations that are not set up on this install
 * (plans/stories/assistant-destination-card-not-set-up.md), UI Acceptance
 * bullets 8-15, Decisions D4-D7.
 *
 * The server attaches `notSetUp: [{name, label, needs}]` to the one question
 * that kept `kind: "destination"`. Under the options the card shows a muted
 * row "Also supported, not set up here:" with one chip per entry. A chip is
 * not an option. Its hover title and its clicked line are the D4 sentences.
 * "Set up a destination" shows when `canSeeConfig` and a `secret` chip
 * exists; it routes to /configuration?tab=secrets and seeds the
 * Configuration chat draft. On return (init / window focus) a pending card
 * with chips re-reads GET /api/v1/destinations/available through HttpClient;
 * a chip now listed becomes an option appended after the model's options.
 *
 * The specs find the row and chips by their text, not by class names, so
 * the markup is the implementer's choice. Chips must not be inside
 * `.ask-options` and must not be `.ask-option` rows.
 */
describe('Assistant destination card: supported but not set up', () => {
  const ROW_TEXT = 'Also supported, not set up here:';
  const SECRET_LINE = 'Needs a connection secret. Set it up under Configuration > Secrets.';
  const SERVICE_LINE = 'Not running on this install. Your administrator can enable it; see the installation guide.';
  const LINK_TEXT = 'Set up a destination';
  const AVAILABLE_URL = '/api/v1/destinations/available';

  const SECRET_CHIPS = [
    { name: 'snowflake', label: 'Snowflake', needs: 'secret' },
    { name: 'databricks', label: 'Databricks', needs: 'secret' },
    { name: 'sqlserver', label: 'SQL Server', needs: 'secret' }
  ];
  const SERVICE_CHIPS = [
    { name: 'mongodb', label: 'MongoDB', needs: 'service' },
    { name: 'objectstore', label: 'object store', needs: 'service' }
  ];
  const MODEL_OPTIONS = [
    { label: 'MongoDB', description: 'Flexible schema' },
    { label: 'PostgreSQL', description: 'Tables' }
  ];

  function destQuestion(extra: any = {}): any {
    return {
      header: 'Destination', question: 'Where should the rows land?', multiSelect: false,
      kind: 'destination', options: MODEL_OPTIONS.map(o => ({ ...o })), notSetUp: SECRET_CHIPS.map(c => ({ ...c })),
      ...extra
    };
  }

  let fixture: ComponentFixture<AssistantComponent>;
  let el: HTMLElement;
  let state: AssistantStateService;
  let stream: Subject<any>;
  let chatSpy: jasmine.Spy;
  let httpMock: HttpTestingController;
  let seedDraftSpy: jasmine.Spy;
  let configSendSpy: jasmine.Spy;
  let authStub: any;

  beforeEach(() => sessionStorage.removeItem('assistant.chat.transcript'));

  function configure(auth: { userAuthEnabled: boolean; role: 'admin' | 'editor' | 'viewer' | null }): void {
    stream = new Subject<any>();
    chatSpy = jasmine.createSpy('chat').and.callFake(() => stream.asObservable());
    seedDraftSpy = jasmine.createSpy('seedDraft');
    configSendSpy = jasmine.createSpy('configSend');
    const user = auth.role ? { username: 'u', role: auth.role, mustSetPassword: false } : null;
    authStub = {
      userAuthEnabled: auth.userAuthEnabled,
      current: () => user,
      user: () => of(user),
      isAdmin: () => !!user && user.role === 'admin',
      isViewer: () => auth.userAuthEnabled && !!user && user.role === 'viewer',
      canWrite: () => !auth.userAuthEnabled || (!!user && user.role !== 'viewer'),
      isRestricted: () => false
    };
    TestBed.configureTestingModule({
      declarations: [AssistantComponent],
      imports: [FormsModule, RouterModule],
      schemas: [CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA],
      providers: [
        provideRouter([]),
        provideHttpClient(),
        provideHttpClientTesting(),
        AssistantStateService,
        PipelineService,
        { provide: AssistantService, useValue: { init: () => of(INIT), chat: chatSpy } },
        { provide: SecretsService, useValue: { listSecrets: () => of([]) } },
        { provide: TapService, useValue: { generateStatus: () => of({ active: false }) } },
        { provide: ApprovalsService, useValue: {} },
        { provide: AuthService, useValue: authStub },
        { provide: ConfigAssistantStateService, useValue: { seedDraft: seedDraftSpy, send: configSendSpy, draft: '' } }
      ]
    });
    state = TestBed.inject(AssistantStateService);
    httpMock = TestBed.inject(HttpTestingController);
  }

  /** Chips are docs links opening a new tab. No real tab is opened in the
   *  test run: a capture-phase listener cancels the default action of any
   *  new-tab link click and records where it would have gone. */
  let openedTabs: string[] = [];
  const blockNewTabs = (e: Event) => {
    const a = (e.target as HTMLElement | null)?.closest?.('a[target="_blank"]') as HTMLAnchorElement | null;
    if (a) { openedTabs.push(a.href); e.preventDefault(); }
  };
  beforeEach(() => { openedTabs = []; document.addEventListener('click', blockNewTabs, true); });

  afterEach(() => {
    document.removeEventListener('click', blockNewTabs, true);
    fixture?.destroy();
    sessionStorage.removeItem('assistant.chat.transcript');
  });

  function mount(): void {
    fixture = TestBed.createComponent(AssistantComponent);
    el = fixture.nativeElement as HTMLElement;
    fixture.detectChanges();
  }

  function card(id: string): any {
    const turn: any = state.turns[state.turns.length - 1];
    return turn.segments.find((s: any) => s.kind === 'tool' && s.id === id);
  }

  function askWith(id: string, qs: any[]): any {
    state.send('Load this CSV every night');
    stream.next({ type: 'ask_user', id, questions: qs });
    stream.next({ type: 'done' });
    stream.complete();
    const c = card(id);
    c.expanded = true;
    fixture?.detectChanges();
    return c;
  }

  const norm = (s: string | null | undefined) => (s || '').replace(/\s+/g, ' ').trim();

  function askCard(): HTMLElement | null {
    return el.querySelector('.ask-card');
  }

  function rowShown(): boolean {
    return norm(askCard()?.textContent).includes(ROW_TEXT);
  }

  /** The outermost element in the card whose whole text is `label` and that is not an option row. */
  function chips(label: string): HTMLElement[] {
    const root = askCard();
    if (!root) return [];
    return (Array.from(root.querySelectorAll('*')) as HTMLElement[]).filter(e =>
      norm(e.textContent) === label &&
      norm(e.parentElement?.textContent) !== label &&
      !e.closest('.ask-options') && !e.closest('.ask-option') && !e.closest('.ask-tab')
    );
  }

  function chip(label: string): HTMLElement {
    const found = chips(label);
    expect(found.length).withContext(`exactly one chip for ${label}`).toBe(1);
    // A detached stand-in keeps a missing chip a failed expectation, not a TypeError.
    return found[0] || document.createElement('span');
  }

  function optionLabels(): string[] {
    return Array.from(el.querySelectorAll('.ask-options .ask-option'))
      .map(r => norm(r.querySelector('.ask-option-label')?.textContent));
  }

  function submitButton(): HTMLButtonElement | undefined {
    return Array.from(el.querySelectorAll('.ask-actions button')).find(b => norm(b.textContent) === 'Submit') as HTMLButtonElement | undefined;
  }

  function link(): HTMLElement | undefined {
    const root = askCard();
    if (!root) return undefined;
    return (Array.from(root.querySelectorAll('a, button')) as HTMLElement[]).find(e => norm(e.textContent) === LINK_TEXT);
  }

  function availableRequests(): any[] {
    return httpMock.match(r => r.url.endsWith(AVAILABLE_URL));
  }

  // ----------------------------------------------------------- bullet 8 ---

  it('a question with notSetUp renders the row text and one chip per entry under the options; chips are not options', () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    askWith('toolu_dest_row', [destQuestion()]);
    expect(rowShown()).withContext('the muted row text').toBeTrue();
    const options = el.querySelector('.ask-options') as HTMLElement;
    expect(optionLabels()).withContext('chips are not in the option list').toEqual(['MongoDB', 'PostgreSQL']);
    for (const c of SECRET_CHIPS) {
      const ch = chip(c.label);
      expect(options.compareDocumentPosition(ch) & Node.DOCUMENT_POSITION_FOLLOWING).withContext(`${c.label} chip is under the options`).toBeTruthy();
      for (let n: HTMLElement | null = ch; n && n !== askCard(); n = n.parentElement) {
        const role = n.getAttribute('role');
        expect(role === 'radio' || role === 'checkbox').withContext(`${c.label} chip has no radio/checkbox role`).toBeFalse();
      }
    }
  });

  // ----------------------------------------------------------- bullet 9 ---

  it('clicking a chip selects nothing, the question stays unanswered and Submit stays disabled', () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    const c = askWith('toolu_dest_click', [destQuestion()]);
    chip('Snowflake').click();
    fixture.detectChanges();
    expect(Array.from(stateModule.askUserSelected(c.askUser, 0))).toEqual([]);
    expect(fixture.componentInstance.askUserAnswered(c, 0)).toBeFalse();
    expect(fixture.componentInstance.askUserComplete(c)).toBeFalse();
    expect(submitButton()?.disabled).withContext('Submit stays disabled').toBeTrue();
  });

  it('with a chip clicked and a real option picked, the posted line is that option only', () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    const c = askWith('toolu_dest_post', [destQuestion()]);
    chip('Snowflake').click();
    fixture.detectChanges();
    const pg = Array.from(el.querySelectorAll('.ask-options .ask-option')).find(r => norm(r.querySelector('.ask-option-label')?.textContent) === 'PostgreSQL') as HTMLElement;
    pg.click();
    fixture.detectChanges();
    chip('Databricks').click();
    fixture.detectChanges();
    const sendSpy = spyOn(state, 'send');
    fixture.componentInstance.submitAskUser(c);
    expect(sendSpy).toHaveBeenCalledTimes(1);
    expect(sendSpy.calls.mostRecent().args[0]).toBe('Destination: PostgreSQL');
  });

  // ---------------------------------------------------------- bullet 10 ---

  function titleOf(ch: HTMLElement): string {
    const own = ch.getAttribute('title') || ch.querySelector('[title]')?.getAttribute('title');
    if (own) return own;
    const up = ch.closest('[title]');
    return up && askCard()?.contains(up) ? up.getAttribute('title') || '' : '';
  }

  it('a secret chip says the secret sentence on hover; a service chip says the service sentence; clicking opens docs, not a line', () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    askWith('toolu_dest_lines', [destQuestion({ options: [{ label: 'PostgreSQL', description: 'Tables' }, { label: 'Live Read', description: 'Now' }], notSetUp: [...SERVICE_CHIPS, SECRET_CHIPS[0]] })]);
    expect(titleOf(chip('Snowflake'))).withContext('secret chip title').toBe(SECRET_LINE);
    expect(titleOf(chip('MongoDB'))).withContext('service chip title').toBe(SERVICE_LINE);

    // Owner change: a click opens the destination's docs page in a new tab
    // instead of revealing the sentence under the row.
    chip('Snowflake').click();
    fixture.detectChanges();
    expect(norm(askCard()?.textContent)).withContext('no click-revealed secret line').not.toContain(SECRET_LINE);

    chip('MongoDB').click();
    fixture.detectChanges();
    expect(norm(askCard()?.textContent)).withContext('no click-revealed service line').not.toContain(SERVICE_LINE);
    expect(openedTabs).toEqual(['https://docs.datris.ai/destinations/snowflake', 'https://docs.datris.ai/destinations/mongodb']);
  });

  // ---------------------------------------------------------- bullet 11 ---

  it('no row when notSetUp is absent or empty, or on a question without kind (the first question is the control)', () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    const c = askWith('toolu_dest_none', [
      destQuestion({ header: 'Dest' }),
      destQuestion({ header: 'Empty', notSetUp: [] }),
      destQuestion({ header: 'NoKind', kind: undefined }),
      destQuestion({ header: 'Absent', notSetUp: undefined })
    ]);
    expect(rowShown()).withContext('control: the row shows on the kind question with chips').toBeTrue();
    for (const [i, why] of [[1, 'notSetUp empty'], [2, 'no kind'], [3, 'notSetUp absent']] as [number, string][]) {
      fixture.componentInstance.setAskUserActive(c, i);
      fixture.detectChanges();
      expect(rowShown()).withContext(`no row: ${why}`).toBeFalse();
      expect(chips('Snowflake').length).withContext(`no chips: ${why}`).toBe(0);
    }
  });

  it('no row once the card is submitted or skipped', () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    const c = askWith('toolu_dest_skip', [destQuestion()]);
    expect(rowShown()).withContext('control: row shown while pending').toBeTrue();
    fixture.componentInstance.skipAskUser(c);
    fixture.detectChanges();
    expect(norm(el.textContent)).withContext('skipped').not.toContain(ROW_TEXT);

    stream = new Subject<any>();
    const c2 = askWith('toolu_dest_submit', [destQuestion()]);
    expect(rowShown()).withContext('control: row shown while pending').toBeTrue();
    fixture.componentInstance.toggleAskUserOption(c2, 0, 'MongoDB');
    spyOn(state, 'send');
    fixture.componentInstance.submitAskUser(c2);
    fixture.detectChanges();
    expect(norm(el.textContent)).withContext('submitted').not.toContain(ROW_TEXT);
  });

  // ---------------------------------------------------------- bullet 12 ---

  it('the link shows when canSeeConfig is true and a secret chip exists (no user auth)', () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    askWith('toolu_dest_link', [destQuestion()]);
    expect(rowShown()).toBeTrue();
    expect(link()).withContext(LINK_TEXT).toBeTruthy();
  });

  it('the link shows for an admin with user auth on', () => {
    configure({ userAuthEnabled: true, role: 'admin' });
    mount();
    askWith('toolu_dest_link_admin', [destQuestion()]);
    expect(link()).withContext(LINK_TEXT).toBeTruthy();
  });

  it('a non-admin session with user auth on sees the chips but no link', () => {
    configure({ userAuthEnabled: true, role: 'editor' });
    mount();
    askWith('toolu_dest_editor', [destQuestion()]);
    expect(rowShown()).withContext('chips are shown to everyone (D7)').toBeTrue();
    chip('Snowflake');
    expect(link()).withContext('no link for a non-admin').toBeUndefined();
  });

  it('no link when every chip is service', () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    askWith('toolu_dest_service', [destQuestion({ options: [{ label: 'PostgreSQL', description: 'T' }, { label: 'Live Read', description: 'N' }], notSetUp: SERVICE_CHIPS })]);
    expect(rowShown()).withContext('control: row shown').toBeTrue();
    expect(link()).withContext('no link with only service chips').toBeUndefined();
  });

  // ---------------------------------------------------------- bullet 13 ---

  it('the link goes to /configuration?tab=secrets, seeds the Configuration chat draft once, sends nothing, card stays pending', async () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    const router = TestBed.inject(Router);
    const byUrl = spyOn(router, 'navigateByUrl').and.returnValue(Promise.resolve(true));
    const byCommands = spyOn(router, 'navigate').and.returnValue(Promise.resolve(true));
    const c = askWith('toolu_dest_go', [destQuestion(), QUESTIONS[1]]);
    fixture.componentInstance.toggleAskUserOption(c, 0, 'MongoDB');
    fixture.componentInstance.setAskUserActive(c, 0);
    fixture.detectChanges();
    const sendSpy = spyOn(state, 'send');
    const before = chatSpy.calls.count();

    const a = link();
    expect(a).withContext(LINK_TEXT).toBeTruthy();
    a?.click();
    await fixture.whenStable();
    fixture.detectChanges();

    let target: any = null;
    if (byUrl.calls.count() > 0) {
      const u = byUrl.calls.mostRecent().args[0];
      target = typeof u === 'string' ? router.parseUrl(u) : u;
    } else if (byCommands.calls.count() > 0) {
      const args = byCommands.calls.mostRecent().args;
      target = router.createUrlTree(args[0] as any[], args[1] as any);
    }
    expect(target).withContext('the link navigates').toBeTruthy();
    if (target) {
      const path = router.serializeUrl(target).split('?')[0];
      expect(path).toBe('/configuration');
      expect(target.queryParams?.tab).toBe('secrets');
    }

    expect(seedDraftSpy).toHaveBeenCalledTimes(1);
    const seed = String(seedDraftSpy.calls.mostRecent()?.args[0] || '');
    for (const c2 of SECRET_CHIPS) expect(seed).withContext('seed names the listed destinations').toContain(c2.label);
    expect(configSendSpy).not.toHaveBeenCalled();
    expect(sendSpy).not.toHaveBeenCalled();
    expect(chatSpy.calls.count()).toBe(before);
    expect(c.askUser.submitted).toBeFalse();
    expect(c.askUser.skipped).toBeFalse();
    expect(Array.from(stateModule.askUserSelected(c.askUser, 0))).toEqual(['MongoDB']);
  });

  // ---------------------------------------------------------- bullet 14 ---

  it('on return (init) a refresh that lists a chip destination turns it into an option after the model options', () => {
    configure({ userAuthEnabled: false, role: null });
    const qs = [destQuestion()];
    const original = JSON.parse(JSON.stringify(qs));
    // The card is pending before the Assistant view is shown again.
    state.send('Load this CSV every night');
    stream.next({ type: 'ask_user', id: 'toolu_dest_back', questions: qs });
    stream.next({ type: 'done' });
    stream.complete();
    const c = card('toolu_dest_back');
    c.expanded = true;
    mount();

    const reqs = availableRequests();
    expect(reqs.length).withContext('init re-reads GET /api/v1/destinations/available').toBeGreaterThan(0);
    reqs.forEach(r => r.flush(['mongodb', 'postgres', 'objectstore', 'snowflake']));
    fixture.detectChanges();

    expect(optionLabels()).toEqual(['MongoDB', 'PostgreSQL', 'Snowflake']);
    const added = Array.from(el.querySelectorAll('.ask-options .ask-option')).find(r => norm(r.querySelector('.ask-option-label')?.textContent) === 'Snowflake') as HTMLElement;
    expect(norm(added?.querySelector('.ask-option-desc')?.textContent)).toBe('Set up just now');
    expect(chips('Snowflake').length).withContext('the Snowflake chip is gone').toBe(0);
    chip('Databricks');
    chip('SQL Server');

    added?.click();
    fixture.detectChanges();
    const sendSpy = spyOn(state, 'send');
    fixture.componentInstance.submitAskUser(c);
    expect(sendSpy.calls.mostRecent()?.args[0]).toBe('Destination: Snowflake');

    const hist = askUserForHistory(c.askUser);
    expect(hist.questions.map((q: any) => q.options)).withContext("the replayed call keeps the model's options").toEqual(original.map((q: any) => q.options));
  });

  it('on window focus a pending card with chips re-reads availability', () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    availableRequests().forEach(r => r.flush([]));
    askWith('toolu_dest_focus', [destQuestion()]);
    availableRequests().forEach(r => r.flush([]));
    window.dispatchEvent(new Event('focus'));
    const reqs = availableRequests();
    expect(reqs.length).withContext('focus re-reads GET /api/v1/destinations/available').toBeGreaterThan(0);
    reqs.forEach(r => r.flush(['mongodb', 'postgres', 'objectstore', 'databricks']));
    fixture.detectChanges();
    expect(optionLabels()).toEqual(['MongoDB', 'PostgreSQL', 'Databricks']);
  });

  it('a refresh that errors or returns [] changes nothing', () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    const c = askWith('toolu_dest_err', [destQuestion()]);
    const snapshot = JSON.stringify(c.askUser.questions);
    window.dispatchEvent(new Event('focus'));
    const reqs = availableRequests();
    expect(reqs.length).withContext('focus re-reads availability').toBeGreaterThan(0);
    reqs.forEach(r => r.flush({ error: 'boom' }, { status: 500, statusText: 'Server Error' }));
    fixture.detectChanges();
    expect(optionLabels()).toEqual(['MongoDB', 'PostgreSQL']);
    for (const ch of SECRET_CHIPS) chip(ch.label);

    window.dispatchEvent(new Event('focus'));
    availableRequests().forEach(r => r.flush([]));
    fixture.detectChanges();
    expect(optionLabels()).toEqual(['MongoDB', 'PostgreSQL']);
    for (const ch of SECRET_CHIPS) chip(ch.label);
    expect(JSON.stringify(c.askUser.questions)).toBe(snapshot);
  });

  // ---------------------------------------------------------- bullet 15 ---

  it('pin: a card loaded from a transcript saved before this change renders and submits as before', () => {
    const legacyQuestions = [{
      header: 'Destination', question: 'Where should the rows land?', multiSelect: false,
      options: [{ label: 'MongoDB', description: 'Flexible schema' }, { label: 'PostgreSQL', description: 'Tables' }]
    }];
    sessionStorage.setItem('assistant.chat.transcript', JSON.stringify({
      draft: '',
      turns: [
        { role: 'user', text: 'Load this CSV' },
        {
          role: 'assistant', thinking: '', thinkingExpanded: false, done: true, errorMessage: '',
          segments: [{
            kind: 'tool', id: 'toolu_legacy', name: 'ask_user', input: { questions: legacyQuestions }, result: '',
            isError: false, status: 'ok', expanded: true,
            askUser: { questions: legacyQuestions, selections: {}, other: {}, submitted: false, skipped: false, summary: '' }
          }]
        }
      ]
    }));
    configure({ userAuthEnabled: false, role: null });
    mount();
    availableRequests().forEach(r => r.flush(['mongodb', 'postgres', 'objectstore', 'snowflake']));
    fixture.detectChanges();
    const c = card('toolu_legacy');
    expect(c?.askUser).toBeTruthy();
    expect(optionLabels()).toEqual(['MongoDB', 'PostgreSQL']);
    expect(rowShown()).toBeFalse();
    fixture.componentInstance.toggleAskUserOption(c, 0, 'PostgreSQL');
    const sendSpy = spyOn(state, 'send');
    fixture.componentInstance.submitAskUser(c);
    expect(sendSpy.calls.mostRecent()?.args[0]).toBe('Destination: PostgreSQL');
    expect(askUserForHistory(c.askUser)).toEqual({ questions: legacyQuestions as any, submitted: true });
  });

  // ------------------------------------------- review follow-ups (guards) ---

  it('no availability request when no pending card has chips (init or focus)', () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    askWith('toolu_plain', [QUESTIONS[0]]);
    window.dispatchEvent(new Event('focus'));
    expect(availableRequests().length).toBe(0);
    stream = new Subject<any>();
    const c = askWith('toolu_dest_submitted', [destQuestion()]);
    availableRequests().forEach(r => r.flush([]));
    c.askUser.skipped = true;
    fixture.componentInstance.refreshDestinationChips();
    expect(availableRequests().length).withContext('a skipped card is not pending').toBe(0);
  });

  it('only one availability request while one is in flight', () => {
    jasmine.clock().install();
    try {
      jasmine.clock().mockDate(new Date(2026, 0, 1, 12, 0, 0));
      configure({ userAuthEnabled: false, role: null });
      mount();
      askWith('toolu_dest_inflight', [destQuestion()]);
      fixture.componentInstance.refreshDestinationChips();
      jasmine.clock().tick(60000);
      window.dispatchEvent(new Event('focus'));
      fixture.componentInstance.refreshDestinationChips();
      const reqs = availableRequests();
      expect(reqs.length).withContext('one request in flight').toBe(1);
      reqs.forEach(r => r.flush([]));
      fixture.componentInstance.refreshDestinationChips();
      expect(availableRequests().length).withContext('a new read once the first settled').toBe(1);
    } finally {
      jasmine.clock().uninstall();
    }
  });

  it('window focus refreshes at most once per interval; an empty answer changes nothing', () => {
    jasmine.clock().install();
    try {
      jasmine.clock().mockDate(new Date(2026, 0, 1, 12, 0, 0));
      configure({ userAuthEnabled: false, role: null });
      mount();
      const c = askWith('toolu_dest_throttle', [destQuestion()]);
      const snapshot = JSON.stringify(c.askUser.questions);
      window.dispatchEvent(new Event('focus'));
      let reqs = availableRequests();
      expect(reqs.length).toBe(1);
      reqs.forEach(r => r.flush([]));
      fixture.detectChanges();
      expect(optionLabels()).toEqual(['MongoDB', 'PostgreSQL']);
      expect(JSON.stringify(c.askUser.questions)).toBe(snapshot);

      jasmine.clock().tick(3000);
      window.dispatchEvent(new Event('focus'));
      expect(availableRequests().length).withContext('a quick second focus is throttled').toBe(0);

      jasmine.clock().tick(AssistantComponent.CHIP_FOCUS_REFRESH_MS);
      window.dispatchEvent(new Event('focus'));
      reqs = availableRequests();
      expect(reqs.length).withContext('after the interval focus refreshes again').toBe(1);
      reqs.forEach(r => r.flush(['snowflake']));
      fixture.detectChanges();
      expect(optionLabels()).toEqual(['MongoDB', 'PostgreSQL', 'Snowflake']);
    } finally {
      jasmine.clock().uninstall();
    }
  });

  it('the throttle never delays the return from setup: the link resets it and a remount refreshes at once', () => {
    jasmine.clock().install();
    try {
      jasmine.clock().mockDate(new Date(2026, 0, 1, 12, 0, 0));
      configure({ userAuthEnabled: false, role: null });
      mount();
      const router = TestBed.inject(Router);
      spyOn(router, 'navigate').and.returnValue(Promise.resolve(true));
      askWith('toolu_dest_return', [destQuestion()]);
      window.dispatchEvent(new Event('focus'));
      availableRequests().forEach(r => r.flush([]));

      link()?.click();
      jasmine.clock().tick(1000);
      window.dispatchEvent(new Event('focus'));
      const reqs = availableRequests();
      expect(reqs.length).withContext('first focus after the link refreshes').toBe(1);
      reqs.forEach(r => r.flush([]));

      // In-app return: the Assistant view mounts again and refreshes at once.
      fixture.destroy();
      jasmine.clock().tick(1000);
      mount();
      expect(availableRequests().length).withContext('init refresh on return').toBe(1);
    } finally {
      jasmine.clock().uninstall();
    }
  });

  it('with a Configuration chat draft already typed, the link navigates but does not overwrite it', () => {
    configure({ userAuthEnabled: false, role: null });
    (TestBed.inject(ConfigAssistantStateService) as any).draft = 'something I was typing';
    mount();
    const router = TestBed.inject(Router);
    const nav = spyOn(router, 'navigate').and.returnValue(Promise.resolve(true));
    askWith('toolu_dest_draft', [destQuestion()]);
    link()?.click();
    expect(seedDraftSpy).not.toHaveBeenCalled();
    expect(nav).toHaveBeenCalledTimes(1);
    const args = nav.calls.mostRecent().args;
    expect(router.serializeUrl(router.createUrlTree(args[0] as any[], args[1] as any))).toBe('/configuration?tab=secrets');
  });

  it('an added option survives a sessionStorage reload and still posts its line', () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    askWith('toolu_dest_reload', [destQuestion()]);
    availableRequests().forEach(r => r.flush([]));
    fixture.componentInstance.refreshDestinationChips();
    availableRequests().forEach(r => r.flush(['snowflake']));
    fixture.detectChanges();
    expect(optionLabels()).toEqual(['MongoDB', 'PostgreSQL', 'Snowflake']);
    saveChatState('assistant.chat.transcript', state.turns, state.draft);

    fixture.destroy();
    TestBed.resetTestingModule();
    configure({ userAuthEnabled: false, role: null });
    mount();
    availableRequests().forEach(r => r.flush([]));
    const c = card('toolu_dest_reload');
    c.expanded = true;
    fixture.detectChanges();
    expect(optionLabels()).withContext('restored card keeps the added option').toEqual(['MongoDB', 'PostgreSQL', 'Snowflake']);
    expect(chips('Snowflake').length).toBe(0);
    fixture.componentInstance.toggleAskUserOption(c, 0, 'Snowflake');
    const sendSpy = spyOn(state, 'send');
    fixture.componentInstance.submitAskUser(c);
    expect(sendSpy.calls.mostRecent()?.args[0]).toBe('Destination: Snowflake');
    expect(askUserForHistory(c.askUser).questions[0].options!.map(o => o.label)).toEqual(['MongoDB', 'PostgreSQL']);
  });

  it('each of the six destinations links to its docs page in a new tab', () => {
    const all = [
      { name: 'snowflake', label: 'Snowflake', needs: 'secret', url: 'https://docs.datris.ai/destinations/snowflake' },
      { name: 'databricks', label: 'Databricks', needs: 'secret', url: 'https://docs.datris.ai/destinations/databricks' },
      { name: 'sqlserver', label: 'SQL Server', needs: 'secret', url: 'https://docs.datris.ai/destinations/sql-server' },
      { name: 'mongodb', label: 'MongoDB', needs: 'service', url: 'https://docs.datris.ai/destinations/mongodb' },
      { name: 'postgres', label: 'PostgreSQL', needs: 'service', url: 'https://docs.datris.ai/destinations/postgres' },
      { name: 'objectstore', label: 'object store', needs: 'service', url: 'https://docs.datris.ai/destinations/object-store' }
    ];
    configure({ userAuthEnabled: false, role: null });
    mount();
    askWith('toolu_dest_docs', [destQuestion({
      options: [{ label: 'Live Read', description: 'N' }, { label: 'Other place', description: 'O' }],
      notSetUp: all.map(({ url, ...c }) => c)
    })]);
    for (const c of all) {
      const a = chip(c.label).closest('a') as HTMLAnchorElement | null;
      expect(a).withContext(`${c.label} is a link`).toBeTruthy();
      expect(a?.getAttribute('href')).withContext(`${c.label} href`).toBe(c.url);
      expect(a?.getAttribute('target')).withContext(`${c.label} target`).toBe('_blank');
      expect(a?.getAttribute('rel')).withContext(`${c.label} rel`).toBe('noopener');
      expect(a?.closest('.ask-options')).toBeNull();
      expect(a?.getAttribute('role')).toBeNull();
      const reason = c.needs === 'secret' ? SECRET_LINE : SERVICE_LINE;
      expect(a?.getAttribute('title')).toBe(reason);
      expect(a?.getAttribute('aria-label')).toBe(`${c.label}, not set up. ${reason} Opens the documentation in a new tab.`);
    }
  });

  it('a chip whose name the UI does not know renders without a link, with its title', () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    askWith('toolu_dest_unknown', [destQuestion({ notSetUp: [{ name: 'futuredb', label: 'FutureDB', needs: 'secret' }, SECRET_CHIPS[0]] })]);
    const unknown = chip('FutureDB');
    expect(unknown.closest('a')).withContext('no link for an unknown name').toBeNull();
    expect(unknown.querySelector('a')).toBeNull();
    expect(titleOf(unknown)).toBe(SECRET_LINE);
    expect(chip('Snowflake').closest('a')).withContext('control: a known name is a link').toBeTruthy();
    unknown.click();
    expect(openedTabs).toEqual([]);
  });

  it('clicking or pressing Enter on a chip opens only a new tab: nothing selected, nothing sent, the app does not navigate', () => {
    configure({ userAuthEnabled: false, role: null });
    mount();
    const router = TestBed.inject(Router);
    const byUrl = spyOn(router, 'navigateByUrl').and.returnValue(Promise.resolve(true));
    const byCommands = spyOn(router, 'navigate').and.returnValue(Promise.resolve(true));
    const c = askWith('toolu_dest_open', [destQuestion()]);
    const sendSpy = spyOn(state, 'send');
    const before = chatSpy.calls.count();

    chip('Snowflake').click();
    chip('Databricks').dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true }));
    fixture.detectChanges();

    expect(openedTabs).toEqual(['https://docs.datris.ai/destinations/snowflake']);
    expect(Array.from(stateModule.askUserSelected(c.askUser, 0))).toEqual([]);
    expect(fixture.componentInstance.askUserAnswered(c, 0)).toBeFalse();
    expect(fixture.componentInstance.askUserComplete(c)).toBeFalse();
    expect(submitButton()?.disabled).withContext('Submit unchanged (still disabled)').toBeTrue();
    expect(sendSpy).not.toHaveBeenCalled();
    expect(chatSpy.calls.count()).toBe(before);
    expect(byUrl).not.toHaveBeenCalled();
    expect(byCommands).not.toHaveBeenCalled();
    expect(c.askUser.submitted).toBeFalse();
    expect(c.askUser.skipped).toBeFalse();
    expect(askCard()?.querySelector('[aria-live]')).withContext('the click-revealed line region is gone').toBeNull();
  });
});
