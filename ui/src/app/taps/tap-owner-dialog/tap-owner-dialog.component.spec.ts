/**
 * Story: Change a tap's owner from the UI (plans/stories/tap-change-owner-ui.md),
 * Step 2, Acceptance "tap-owner-dialog.component.spec.ts" (decisions U2-U5).
 *
 * Contract pinned here (the story left these names open; keep them or update
 * this spec):
 *  - `<app-tap-owner-dialog>`: inputs `name` (tap) and `currentOwner` (the
 *    tap's raw `createdByKeyLabel`); outputs `closed` and `changed` (emitted
 *    once after a 200 with `changed: true`).
 *  - Exported pure helpers `ownerLabel(raw)` ("session:ed" -> "ed (user)",
 *    a key label -> "<label> (API key)", null or "anonymous" ->
 *    "none (not limited)") and `eligibleKeys(rows)` (KeyRow[] -> the rows,
 *    or labels, an owner may be picked from: no revoked key, no reserved
 *    label `anonymous`, `recovery-agent`, `system`, `agent`, no `session:` or
 *    `tap:` prefix).
 *  - The dialog shows `ownerLabel(currentOwner)`.
 *  - The "User / API key" switch is `input[type=radio][value=user]` and
 *    `input[type=radio][value=key]`; the user side exists only when
 *    `auth.userAuthEnabled`, and `AuthService.listUsers()` is then the only
 *    way users are listed (never called with sign-in off).
 *  - The side's choices are a `<select>`; each option's text starts with the
 *    username or key label, followed by what limits it (user: role and
 *    "restricted"; key: "full access" or "scoped").
 *  - When a list fails to load, that side shows an `input[type=text]` and a
 *    sentence saying the list could not be loaded.
 *  - `.owner-next` moves from the picker to the confirmation; `.owner-confirm`
 *    accepts it and is the only thing that calls
 *    `TapService.changeTapOwner(name, {user}|{key})`.
 *  - The confirmation reads "Hand tap <name> from <current owner> to <new
 *    owner>?" plus the U3 rule sentences.
 *  - Results and server errors are shown as text in the dialog, verbatim
 *    (no HTML rendering of server text). After a 4xx the dialog stays open
 *    (no `closed`, no `changed`) with the picker visible, so another owner
 *    can be picked and confirmed.
 *
 * The component is reached through `as any`, and the helpers through the
 * module namespace, so this spec compiles against the empty scaffold and
 * fails at runtime for the missing behaviour.
 */
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { HttpErrorResponse } from '@angular/common/http';
import { of, Subject, throwError } from 'rxjs';

import * as dialogModule from './tap-owner-dialog.component';
import { TapOwnerDialogComponent } from './tap-owner-dialog.component';
import { TapService } from '../../tap.service';
import { AuthService } from '../../auth.service';
import { KeysService } from '../../configuration/keys/keys.service';

const USERS = [
  { username: 'admin', role: 'admin', createdAt: '', lastLoginAt: null, mustSetPassword: false },
  { username: 'ed', role: 'editor', createdAt: '', lastLoginAt: null, mustSetPassword: false },
  { username: 'ann', role: 'editor', createdAt: '', lastLoginAt: null, mustSetPassword: false, restricted: true, catalogGrants: { Sales: 'edit' } },
  { username: 'vic', role: 'viewer', createdAt: '', lastLoginAt: null, mustSetPassword: false }
];

const KEYS = [
  { label: 'ci-bot', capabilities: ['*:*'], isLegacyFullAccess: false, revoked: false },
  { label: 'legacy', capabilities: [], isLegacyFullAccess: true, revoked: false },
  { label: 'sales-agent', capabilities: ['tap:read:catalog=Sales', 'pipeline:read:catalog=Sales'], isLegacyFullAccess: false, revoked: false },
  { label: 'old-key', capabilities: ['*:*'], isLegacyFullAccess: false, revoked: true },
  { label: 'recovery-agent', capabilities: ['*:*'], isLegacyFullAccess: false, revoked: false },
  { label: 'system', capabilities: ['*:*'], isLegacyFullAccess: false, revoked: false },
  { label: 'agent', capabilities: ['*:*'], isLegacyFullAccess: false, revoked: false },
  { label: 'anonymous', capabilities: ['*:*'], isLegacyFullAccess: false, revoked: false },
  { label: 'session:ed', capabilities: ['*:*'], isLegacyFullAccess: false, revoked: false },
  { label: 'tap:foo', capabilities: ['*:*'], isLegacyFullAccess: false, revoked: false }
];
/** The module as a plain object: its helpers are looked up at runtime, so the
 *  spec builds before they are exported. */
const helpers: any = dialogModule;

const ELIGIBLE = ['ci-bot', 'legacy', 'sales-agent'];
const LEFT_OUT = ['old-key', 'recovery-agent', 'system', 'agent', 'anonymous', 'session:ed', 'tap:foo'];

describe('TapOwnerDialogComponent', () => {
  let tapSvc: any;
  let auth: any;
  let keysSvc: any;
  let fixture: ComponentFixture<TapOwnerDialogComponent>;
  let comp: any;
  let el: HTMLElement;
  let closedSpy: jasmine.Spy;
  let changedSpy: jasmine.Spy;

  beforeEach(async () => {
    tapSvc = {
      changeTapOwner: jasmine.createSpy('changeTapOwner').and.returnValue(of({
        name: 'tap_one', owner: 'ci-bot', previousOwner: 'session:ed', changed: true, warnings: []
      }))
    };
    auth = {
      userAuthEnabled: false,
      current: () => ({ username: 'admin', role: 'admin', mustSetPassword: false }),
      isAdmin: () => true,
      canWrite: () => true,
      isRestricted: () => false,
      listUsers: jasmine.createSpy('listUsers').and.returnValue(of(USERS))
    };
    keysSvc = { list: jasmine.createSpy('list').and.returnValue(of({ keys: KEYS })) };
    await TestBed.configureTestingModule({
      declarations: [TapOwnerDialogComponent],
      imports: [FormsModule],
      schemas: [CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA],
      providers: [
        { provide: TapService, useValue: tapSvc },
        { provide: AuthService, useValue: auth },
        { provide: KeysService, useValue: keysSvc }
      ]
    }).compileComponents();
  });

  function open(currentOwner: string | null = 'session:ed', name = 'tap_one'): void {
    fixture = TestBed.createComponent(TapOwnerDialogComponent);
    comp = fixture.componentInstance as any;
    comp.name = name;
    comp.currentOwner = currentOwner;
    closedSpy = jasmine.createSpy('closed');
    changedSpy = jasmine.createSpy('changed');
    comp.closed?.subscribe?.(closedSpy);
    comp.changed?.subscribe?.(changedSpy);
    el = fixture.nativeElement as HTMLElement;
    settle();
  }

  function settle(): void { fixture.detectChanges(); fixture.detectChanges(); }

  function text(): string { return (el.textContent || '').replace(/\s+/g, ' ').trim(); }

  function radio(side: 'user' | 'key'): HTMLInputElement | null {
    return el.querySelector('input[type=radio][value=' + side + ']') as HTMLInputElement | null;
  }

  function pickSide(side: 'user' | 'key'): void {
    const r = radio(side);
    expect(r).withContext('switch for ' + side).not.toBeNull();
    if (!r) return;
    r.click();
    settle();
  }

  function firstToken(o: HTMLOptionElement): string {
    return (o.textContent || '').trim().split(/\s+/)[0] || '';
  }

  function optionTokens(): string[] {
    const sel = el.querySelector('select') as HTMLSelectElement | null;
    if (!sel) return [];
    return Array.from(sel.options).map(firstToken);
  }

  function optionText(token: string): string {
    const sel = el.querySelector('select') as HTMLSelectElement | null;
    const o = sel ? Array.from(sel.options).find(x => firstToken(x) === token) : undefined;
    return (o?.textContent || '').trim();
  }

  function choose(token: string): void {
    const sel = el.querySelector('select') as HTMLSelectElement | null;
    expect(sel).withContext('owner picker').not.toBeNull();
    if (!sel) return;
    const i = Array.from(sel.options).findIndex(x => firstToken(x) === token);
    expect(i).withContext('option ' + token + ' in ' + optionTokens().join(',')).toBeGreaterThanOrEqual(0);
    sel.selectedIndex = i;
    sel.dispatchEvent(new Event('change'));
    settle();
  }

  function click(selector: string): void {
    const b = el.querySelector(selector) as HTMLButtonElement | null;
    expect(b).withContext(selector).not.toBeNull();
    if (!b) return;
    b.click();
    settle();
  }

  function wire(x: any): any { return JSON.parse(JSON.stringify(x)); }

  /** Pick key `label`, go to the confirmation and accept it. */
  function changeTo(label: string): void {
    choose(label);
    click('.owner-next');
    click('.owner-confirm');
  }

  it('shows the current owner as a user, an API key, or none', () => {
    const ownerLabel = helpers['ownerLabel'];
    expect(typeof ownerLabel).withContext('exported ownerLabel helper').toBe('function');
    if (typeof ownerLabel === 'function') {
      expect(ownerLabel('session:ed')).toBe('ed (user)');
      expect(ownerLabel('ci-bot')).toBe('ci-bot (API key)');
      expect(ownerLabel(null)).toBe('none (not limited)');
      expect(ownerLabel(undefined)).toBe('none (not limited)');
      expect(ownerLabel('anonymous')).toBe('none (not limited)');
    }
    open('session:ed');
    expect(text()).toContain('ed (user)');
    open('ci-bot');
    expect(text()).toContain('ci-bot (API key)');
    open(null);
    expect(text()).toContain('none (not limited)');
    open('anonymous');
    expect(text()).toContain('none (not limited)');
  });

  it('lists users only when user sign-in is on', () => {
    auth.userAuthEnabled = true;
    open();
    expect(auth.listUsers).toHaveBeenCalled();
    pickSide('user');
    const users = optionTokens();
    for (const u of ['admin', 'ed', 'ann', 'vic']) expect(users).withContext('user options').toContain(u);
    expect(optionText('ed')).toContain('editor');
    expect(optionText('ann')).toContain('restricted');
    expect(optionText('ed')).not.toContain('restricted');
    pickSide('key');
    expect(optionTokens()).toContain('ci-bot');
    expect(optionTokens()).not.toContain('ed');

    auth.listUsers.calls.reset();
    auth.userAuthEnabled = false;
    open();
    expect(auth.listUsers).withContext('no user list with sign-in off').not.toHaveBeenCalled();
    expect(radio('user')).withContext('no User side with sign-in off').toBeNull();
    const tokens = optionTokens();
    expect(tokens).withContext('keys are listed').toContain('ci-bot');
    for (const u of ['ed', 'ann', 'vic']) expect(tokens).not.toContain(u);
  });

  it('leaves revoked keys and reserved labels out of the key list', () => {
    const eligibleKeys = helpers['eligibleKeys'];
    expect(typeof eligibleKeys).withContext('exported eligibleKeys helper').toBe('function');
    if (typeof eligibleKeys === 'function') {
      const labels = (eligibleKeys(KEYS) as any[]).map(r => typeof r === 'string' ? r : r.label).sort();
      expect(labels).toEqual([...ELIGIBLE].sort());
    }
    open();
    const tokens = optionTokens();
    for (const k of ELIGIBLE) expect(tokens).withContext('eligible key ' + k).toContain(k);
    for (const k of LEFT_OUT) expect(tokens).withContext('left out ' + k).not.toContain(k);
    expect(optionText('ci-bot')).toContain('full access');
    expect(optionText('legacy')).toContain('full access');
    expect(optionText('sales-agent')).toContain('scoped');
  });

  it('falls back to a text field when the key list cannot be loaded', () => {
    keysSvc.list.and.returnValue(throwError(() => new HttpErrorResponse({ status: 500, error: { error: 'boom' } })));
    open();
    const input = el.querySelector('input[type=text]') as HTMLInputElement | null;
    expect(input).withContext('text field in place of the key list').not.toBeNull();
    expect(text()).toMatch(/(could not|couldn't|cannot|failed to|unable to) (be )?load/i);
    if (!input) return;
    input.value = 'typed-key';
    input.dispatchEvent(new Event('input'));
    settle();
    click('.owner-next');
    click('.owner-confirm');
    expect(tapSvc.changeTapOwner).toHaveBeenCalledTimes(1);
    const args = tapSvc.changeTapOwner.calls.mostRecent()?.args || [];
    expect(args[0]).toBe('tap_one');
    expect(wire(args[1])).toEqual({ key: 'typed-key' });
  });

  it('sends nothing until the confirmation is accepted', () => {
    open();
    choose('ci-bot');
    expect(tapSvc.changeTapOwner).not.toHaveBeenCalled();
    click('.owner-next');
    expect(tapSvc.changeTapOwner).withContext('the confirmation is showing, nothing sent').not.toHaveBeenCalled();
    expect(el.querySelector('.owner-confirm')).withContext('confirm button').not.toBeNull();
    click('.owner-confirm');
    expect(tapSvc.changeTapOwner).toHaveBeenCalledTimes(1);
    const args = tapSvc.changeTapOwner.calls.mostRecent()?.args || [];
    expect(args[0]).toBe('tap_one');
    expect(wire(args[1])).toEqual({ key: 'ci-bot' });
  });

  it('the confirmation names the tap, the current owner and the new owner', () => {
    open('session:ed');
    choose('ci-bot');
    click('.owner-next');
    const t = text();
    expect(t).toMatch(/Hand tap tap_one from ed \(user\) to ci-bot( \(API key\))?\?/);
    expect(t).toContain('Its versions, schedule, sync state and run history are kept.');
    expect(t).toContain('A run in progress finishes as it started; the next run uses the new owner.');
    expect(t).toContain('Keys limited to their own taps gain or lose this tap immediately.');
  });

  it('after a change shows previous and new owner and each warning verbatim', () => {
    const w1 = 'taps of a limited owner whose target pipeline does not exist; their runs fail when they feed, a save by an API key whose loads are checked is refused until the pipeline exists, and once it exists runs feed it only if the owner may load into it';
    const w2 = "secret <b>weather-key</b> & 'other' is outside the owner's access";
    tapSvc.changeTapOwner.and.returnValue(of({
      name: 'tap_one', owner: 'ci-bot', previousOwner: 'session:ed', changed: true, warnings: [w1, w2]
    }));
    open('session:ed');
    changeTo('ci-bot');
    const t = text();
    expect(t).toMatch(/Owner changed from (session:ed|ed \(user\)) to ci-bot( \(API key\))?\./);
    expect(t).toContain('The tap self-check will report:');
    expect(t).toContain(w1);
    expect(t).toContain(w2);
    expect(t).not.toContain('nothing to report');
    expect(changedSpy).toHaveBeenCalledTimes(1);
  });

  it('the note says reads are held to the owner and to whoever last changed the script, which an owner change does not lift (review A1)', () => {
    open('session:ed');
    const t = text();
    expect(t).not.toContain("held to its owner's access.");
    expect(t).toContain('whoever last changed its script');
    expect(t).toContain('Changing the owner does not change who last changed the script.');
  });

  // Review of 87381b69, findings 1 and 4: the take-over is an explicit, named
  // action offered only where it can work (user sign-in on).
  const HELD = 'Callback reads are still held to the tap\'s last script editor \'rag-k\' (it cannot query data).';

  function heldAnswer(): void {
    tapSvc.changeTapOwner.and.returnValue(of({
      name: 'tap_one', owner: 'session:admin', previousOwner: 'rag-k', changed: true, warnings: [HELD], lastScriptEditors: ['rag-k']
    }));
  }

  it('with sign-in on and reads still held to the last script editor, offers "Take over the script as <user>"', () => {
    auth.userAuthEnabled = true;
    heldAnswer();
    tapSvc.getTap = jasmine.createSpy('getTap');
    tapSvc.takeOverScript = jasmine.createSpy('takeOverScript').and.returnValue(of({ scriptPath: 'p1', storage: 'minio', scriptEditor: 'session:admin' }));
    open('rag-k');
    pickSide('key');
    changeTo('ci-bot');
    const b = el.querySelector('.owner-takeover') as HTMLButtonElement | null;
    expect(b).withContext('take-over button').not.toBeNull();
    expect((b?.textContent || '').trim()).toBe('Take over the script as admin');
    // round 3, finding 2: the button says what a take-over means
    expect(text()).toContain('replaces the previous last script editor\'s limits with yours, so read the script first');
    expect(tapSvc.takeOverScript).not.toHaveBeenCalled();
    click('.owner-takeover');
    // round 2, finding 3: the take-over sends the field alone; the script is not re-read or re-sent
    expect(tapSvc.getTap).not.toHaveBeenCalled();
    expect(tapSvc.takeOverScript).toHaveBeenCalledWith('tap_one');
    expect(text()).toContain('The last script editor is now admin (user).');
  });

  it('shows the server\'s refusal of the take-over verbatim', () => {
    auth.userAuthEnabled = true;
    heldAnswer();
    tapSvc.takeOverScript = jasmine.createSpy('takeOverScript').and.returnValue(
      throwError(() => new HttpErrorResponse({ status: 409, error: { error: 'Tap \'tap_one\' kept changing while it was being saved; nothing was saved. Try again.' } })));
    open('rag-k');
    pickSide('key');
    changeTo('ci-bot');
    click('.owner-takeover');
    expect(text()).toContain("Tap 'tap_one' kept changing while it was being saved; nothing was saved. Try again.");
  });

  it('with sign-in off, offers no take-over button and says how to take the script over through the API', () => {
    heldAnswer();
    tapSvc.takeOverScript = jasmine.createSpy('takeOverScript');
    open('rag-k');
    changeTo('ci-bot');
    expect(el.querySelector('.owner-takeover')).toBeNull();
    expect(text()).toContain('takeOverScript');
    expect(text()).toContain('API key that holds');
  });

  it('offers no take-over when the answer names no last script editor', () => {
    auth.userAuthEnabled = true;
    open('session:ed');
    pickSide('key');
    changeTo('ci-bot');
    expect(el.querySelector('.owner-takeover')).toBeNull();
  });

  it('after a change with no warnings says the self-check has nothing to report', () => {
    open('session:ed');
    changeTo('ci-bot');
    const t = text();
    expect(t).toMatch(/Owner changed from (session:ed|ed \(user\)) to ci-bot( \(API key\))?\./);
    expect(t).toContain('The tap self-check has nothing to report for this owner.');
    expect(t).not.toContain('will report:');
    expect(changedSpy).toHaveBeenCalledTimes(1);
  });

  it('a same-owner answer says nothing was changed', () => {
    tapSvc.changeTapOwner.and.returnValue(of({
      name: 'tap_one', owner: 'ci-bot', previousOwner: 'ci-bot', changed: false, warnings: []
    }));
    open('ci-bot');
    changeTo('ci-bot');
    const t = text();
    expect(t).toMatch(/ci-bot( \(API key\))? already owns this tap; nothing was changed\./);
    expect(t).not.toContain('Owner changed from');
  });

  it('a same-owner answer naming a last script editor that no longer exists shows its warning and offers the take-over', () => {
    auth.userAuthEnabled = true;
    const warning = "The tap's last script editor 'gone-agent' no longer exists (a deleted user or a revoked key), so its script reads no pipelines or taps through the platform whoever owns the tap: changing the owner does not change that.";
    tapSvc.changeTapOwner.and.returnValue(of({
      name: 'tap_one', owner: 'ci-bot', previousOwner: 'ci-bot', changed: false, warnings: [warning], lastScriptEditors: ['gone-agent']
    }));
    open('ci-bot');
    pickSide('key');
    changeTo('ci-bot');
    const t = text();
    expect(t).toMatch(/ci-bot( \(API key\))? already owns this tap; nothing was changed\./);
    expect(t).toContain(warning);
    expect(t).not.toContain('nothing to report for this owner');
    expect(el.querySelector('.owner-takeover')).withContext('take-over offered for an unchanged owner').not.toBeNull();
  });

  it("a 409 shows the server's text and keeps the dialog open", () => {
    const msg = "Key 'sales-agent' could not edit this tap where it is (catalog 'Finance'); pick an owner that may edit the tap's catalog.";
    tapSvc.changeTapOwner.and.returnValue(throwError(() => new HttpErrorResponse({ status: 409, error: { error: msg } })));
    open('session:ed');
    changeTo('sales-agent');
    expect(text()).toContain(msg);
    expect(closedSpy).withContext('dialog stays open').not.toHaveBeenCalled();
    expect(changedSpy).withContext('nothing changed').not.toHaveBeenCalled();
    // another owner can be picked and confirmed from here
    expect(el.querySelector('select')).withContext('picker still shown').not.toBeNull();
    tapSvc.changeTapOwner.and.returnValue(of({
      name: 'tap_one', owner: 'ci-bot', previousOwner: 'session:ed', changed: true, warnings: []
    }));
    changeTo('ci-bot');
    expect(tapSvc.changeTapOwner).toHaveBeenCalledTimes(2);
    expect(wire(tapSvc.changeTapOwner.calls.mostRecent()?.args[1])).toEqual({ key: 'ci-bot' });
    expect(changedSpy).toHaveBeenCalledTimes(1);
  });

  it("a 403 shows the server's text and emits no change", () => {
    const msg = "Changing a tap's owner needs an administrator or a full-access API key";
    tapSvc.changeTapOwner.and.returnValue(throwError(() => new HttpErrorResponse({ status: 403, error: { error: msg } })));
    open('session:ed');
    changeTo('ci-bot');
    expect(text()).toContain(msg);
    expect(changedSpy).not.toHaveBeenCalled();
    expect(closedSpy).not.toHaveBeenCalled();

    tapSvc.changeTapOwner.and.returnValue(throwError(() => new HttpErrorResponse({ status: 403, error: { error: 'Insufficient role' } })));
    open('session:ed');
    changeTo('ci-bot');
    expect(text()).toContain('Insufficient role');
    expect(changedSpy).not.toHaveBeenCalled();
  });
  // Review follow-ups on f723a5a6 (findings 2 and 3).

  it('after a change the Owner line shows the new owner and the pick prompt is gone', () => {
    open('session:ed');
    changeTo('ci-bot');
    const cur = el.querySelector('.owner-current');
    expect((cur?.textContent || '').replace(/\s+/g, ' ').trim()).toBe('Owner: ci-bot (API key)');
    expect(text()).not.toContain('Pick the user or API key that should own this tap');
    expect(text()).toContain('Owner changed from ed (user) to ci-bot (API key).');
  });

  it('while the change is in flight a second confirm, Escape and the overlay do nothing', () => {
    const pending = new Subject<any>();
    tapSvc.changeTapOwner.and.returnValue(pending.asObservable());
    open('session:ed');
    choose('ci-bot');
    click('.owner-next');
    const confirm = el.querySelector('.owner-confirm') as HTMLButtonElement;
    confirm.click();
    settle();
    comp.confirm();
    confirm.click();
    settle();
    expect(tapSvc.changeTapOwner).toHaveBeenCalledTimes(1);
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }));
    (el.querySelector('.modal-overlay') as HTMLElement).click();
    settle();
    expect(closedSpy).withContext('no close while in flight').not.toHaveBeenCalled();
    pending.next({ name: 'tap_one', owner: 'ci-bot', previousOwner: 'session:ed', changed: true, warnings: [] });
    pending.complete();
    settle();
    expect(changedSpy).toHaveBeenCalledTimes(1);
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }));
    expect(closedSpy).withContext('closes once the answer is in').toHaveBeenCalledTimes(1);
  });

  it('falls back to a text field when the user list cannot be loaded and sends {user}', () => {
    auth.userAuthEnabled = true;
    auth.listUsers.and.returnValue(throwError(() => new HttpErrorResponse({ status: 500, error: { error: 'boom' } })));
    open();
    pickSide('user');
    const input = el.querySelector('input[type=text]') as HTMLInputElement | null;
    expect(input).withContext('text field in place of the user list').not.toBeNull();
    expect(text()).toMatch(/user list could not be loaded/i);
    if (!input) return;
    input.value = 'ed';
    input.dispatchEvent(new Event('input'));
    settle();
    click('.owner-next');
    click('.owner-confirm');
    expect(tapSvc.changeTapOwner).toHaveBeenCalledTimes(1);
    expect(wire(tapSvc.changeTapOwner.calls.mostRecent()?.args[1])).toEqual({ user: 'ed' });
  });

  it('sends {user} after switching from the key side to the user side', () => {
    auth.userAuthEnabled = true;
    open('ci-bot');
    pickSide('key');
    choose('ci-bot');
    pickSide('user');
    choose('ed');
    click('.owner-next');
    expect(text()).toMatch(/Hand tap tap_one from ci-bot \(API key\) to ed \(user\)\?/);
    click('.owner-confirm');
    expect(tapSvc.changeTapOwner).toHaveBeenCalledTimes(1);
    expect(wire(tapSvc.changeTapOwner.calls.mostRecent()?.args[1])).toEqual({ user: 'ed' });
  });

  // plans/stories/tap-script-author-field.md, Decision 8: one read-only line,
  // "Script author: <ownerLabel(scriptAuthor)>", when the tap carries a
  // user, key or history author. New inputs (names pinned here):
  // `scriptAuthor` (raw) and `scriptAuthorKind` ('user' | 'key' | 'history' |
  // 'none' | absent).
  function openWithAuthor(author: string | null, kind: string | null): void {
    fixture = TestBed.createComponent(TapOwnerDialogComponent);
    comp = fixture.componentInstance as any;
    comp.name = 'tap_one';
    comp.currentOwner = 'session:ed';
    comp.scriptAuthor = author;
    comp.scriptAuthorKind = kind;
    el = fixture.nativeElement as HTMLElement;
    settle();
  }

  it('shows the recorded script author of kind user or key as a read-only line', () => {
    openWithAuthor('session:ada', 'user');
    expect(text()).toContain('Script author: ada (user)');
    openWithAuthor('rag-k', 'key');
    expect(text()).toContain('Script author: rag-k (API key)');
  });

  it('shows a backfilled (history) author', () => {
    openWithAuthor('rag-k', 'history');
    expect(text()).toContain('Script author: rag-k');
  });

  it('shows no script author line for kind none or a tap not recorded yet', () => {
    openWithAuthor(null, 'none');
    expect(text()).not.toContain('Script author');
    openWithAuthor(null, null);
    expect(text()).not.toContain('Script author');
  });

  it('the script author line is not editable', () => {
    openWithAuthor('rag-k', 'key');
    const inputs = Array.from(el.querySelectorAll('input[type=text]')) as HTMLInputElement[];
    expect(inputs.some(i => (i.value || '').includes('rag-k'))).toBeFalse();
  });

  // Review follow-up 6: after a take-over the line names the new author, not the old one.
  function openHeldWithAuthor(author: string, kind: string): void {
    auth.userAuthEnabled = true;
    heldAnswer();
    open('rag-k');
    comp.scriptAuthor = author;
    comp.scriptAuthorKind = kind;
    settle();
  }

  it('after a take-over the script author line names the taker as the server recorded it', () => {
    tapSvc.takeOverScript = jasmine.createSpy('takeOverScript').and.returnValue(
      of({ scriptPath: 'p1', storage: 'minio', scriptEditor: 'admin', scriptAuthor: 'session:admin', scriptAuthorKind: 'user' }));
    openHeldWithAuthor('rag-k', 'key');
    expect(text()).toContain('Script author: rag-k (API key)');
    pickSide('key');
    changeTo('ci-bot');
    click('.owner-takeover');
    expect(text()).toContain('Script author: admin (user)');
    expect(text()).not.toContain('Script author: rag-k');
  });

  it('after a take-over whose answer carries no recorded author, the line names the signed-in taker as a user', () => {
    tapSvc.takeOverScript = jasmine.createSpy('takeOverScript').and.returnValue(of({ scriptPath: 'p1', storage: 'minio' }));
    openHeldWithAuthor('rag-k', 'key');
    pickSide('key');
    changeTo('ci-bot');
    click('.owner-takeover');
    expect(text()).toContain('Script author: admin (user)');
  });


  // plans/stories/tap-small-leftovers-v1-66.md, Part A, Step 4: a repeated
  // take-over by the recorded author answers 200 with `changed: false`; the
  // dialog says nothing was changed instead of announcing a new editor.
  it('a take-over answered changed:false says "You already hold this script. Nothing was changed."', () => {
    tapSvc.takeOverScript = jasmine.createSpy('takeOverScript').and.returnValue(of({
      scriptPath: 'p1', storage: 'minio', scriptEditor: 'admin', scriptAuthor: 'session:admin', scriptAuthorKind: 'user', changed: false
    }));
    openHeldWithAuthor('session:admin', 'user');
    pickSide('key');
    changeTo('ci-bot');
    click('.owner-takeover');
    expect(text()).toContain('You already hold this script. Nothing was changed.');
    expect(text()).not.toContain('The last script editor is now');
    expect(text()).toContain('Script author: admin (user)');
  });

  it('passes today and after: a take-over answered changed:true still names the new last script editor', () => {
    tapSvc.takeOverScript = jasmine.createSpy('takeOverScript').and.returnValue(of({
      scriptPath: 'p1', storage: 'minio', scriptEditor: 'session:admin', scriptAuthor: 'session:admin', scriptAuthorKind: 'user', changed: true
    }));
    openHeldWithAuthor('rag-k', 'key');
    pickSide('key');
    changeTo('ci-bot');
    click('.owner-takeover');
    expect(text()).toContain('The last script editor is now admin (user).');
    expect(text()).not.toContain('You already hold this script.');
  });
});
