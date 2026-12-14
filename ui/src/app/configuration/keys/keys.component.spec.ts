/**
 * Story: API keys, a scope the server does not apply can no longer be put on a
 * key, and stored ones stop granting (plans/stories/api-key-inert-scopes.md),
 * Acceptance, keys.component.spec.ts.
 *
 * DOM contract pinned here (the story leaves names open; keep them or update
 * this spec):
 *  - `KeyRow.inertCapabilities?: string[]` from GET /keys.
 *  - A capability chip whose string is in the row's `inertCapabilities` carries
 *    the class `cap-inert` (beside `cap-chip`) and a non-empty `title`
 *    explaining why it grants nothing. Other chips do not carry `cap-inert`.
 *  - `.inert-banner` renders (beside `.legacy-banner`) when any non-revoked row
 *    has a non-empty `inertCapabilities`, and not when every list is empty.
 *  - A 400 from POST /keys shows the server's `error` text in `.wizard-error`.
 */
import { ComponentFixture, TestBed, fakeAsync, tick } from '@angular/core/testing';
import { CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { HttpErrorResponse, provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { of, Subject, throwError } from 'rxjs';

import { KeysComponent } from './keys.component';
import { KeysService } from './keys.service';
import { ConfigAssistantStateService } from '../../config-chat/config-assistant-state.service';

describe('KeysComponent — scopes the platform does not apply', () => {
  let fixture: ComponentFixture<KeysComponent>;
  let component: KeysComponent;
  let el: HTMLElement;
  let rows: any[];
  let keysService: any;

  const issueMessage =
    "Invalid capability 'job:read:owner=self': scope 'owner' is not applied on job:read. " +
    "Supported scopes for job:read: none. Grant 'job:read' unscoped or leave it out.";

  beforeEach(async () => {
    rows = [];
    keysService = {
      list: jasmine.createSpy('list').and.callFake(() => of({ keys: rows })),
      issue: jasmine.createSpy('issue').and.callFake(() =>
        throwError(() => new HttpErrorResponse({ status: 400, error: { error: issueMessage } }))),
      revoke: jasmine.createSpy('revoke').and.returnValue(of({ status: 'revoked' })),
      rotate: jasmine.createSpy('rotate').and.returnValue(of({ label: 'x', value: 'v', rotatedAt: '' })),
      capabilities: () => of({ resources: [] }),
      templates: () => of({ templates: [] })
    };

    await TestBed.configureTestingModule({
      declarations: [KeysComponent],
      imports: [FormsModule],
      schemas: [CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA],
      providers: [
        { provide: KeysService, useValue: keysService },
        { provide: ConfigAssistantStateService, useValue: { changed$: new Subject<any>() } }
      ]
    }).compileComponents();
  });

  function create(): void {
    fixture = TestBed.createComponent(KeysComponent);
    component = fixture.componentInstance;
    el = fixture.nativeElement as HTMLElement;
    fixture.detectChanges();
    tick();
    fixture.detectChanges();
  }

  function rowEl(label: string): HTMLElement {
    const trs = Array.from(el.querySelectorAll('tbody tr')) as HTMLElement[];
    const r = trs.find(x => ((x.querySelector('td')?.textContent) || '').trim() === label);
    expect(r).withContext('row for ' + label).toBeDefined();
    return r!;
  }

  function chip(label: string, cap: string): HTMLElement {
    const chips = Array.from(rowEl(label).querySelectorAll('.cap-chip')) as HTMLElement[];
    const c = chips.find(x => (x.textContent || '').trim() === cap);
    expect(c).withContext(`chip ${cap} on ${label}`).toBeDefined();
    return c!;
  }

  it('a row with inertCapabilities marks those chips and shows the banner', fakeAsync(() => {
    rows = [
      { label: 'ik_old', capabilities: ['job:read:owner=self', 'pipeline:read'],
        inertCapabilities: ['job:read:owner=self'], isLegacyFullAccess: false, revoked: false },
      { label: 'rag', capabilities: ['search:vector:collection=docs'],
        inertCapabilities: [], isLegacyFullAccess: false, revoked: false }
    ];
    create();

    const inert = chip('ik_old', 'job:read:owner=self');
    expect(inert.classList.contains('cap-inert')).withContext('inert chip is marked').toBeTrue();
    expect((inert.getAttribute('title') || '').trim().length).withContext('marked chip has a title').toBeGreaterThan(0);

    expect(chip('ik_old', 'pipeline:read').classList.contains('cap-inert')).withContext('applied chip is not marked').toBeFalse();
    expect(chip('rag', 'search:vector:collection=docs').classList.contains('cap-inert')).toBeFalse();

    expect(el.querySelector('.inert-banner')).withContext('banner shown').not.toBeNull();
  }));

  it("no banner when every row's list is empty", fakeAsync(() => {
    rows = [
      { label: 'rag', capabilities: ['pipeline:read', 'search:vector:collection=docs'],
        inertCapabilities: [], isLegacyFullAccess: false, revoked: false },
      { label: 'legacy', capabilities: [], inertCapabilities: [], isLegacyFullAccess: true, revoked: false }
    ];
    create();
    expect(el.querySelector('.inert-banner')).withContext('no banner').toBeNull();
    expect(el.querySelector('.cap-inert')).withContext('no marked chip').toBeNull();
  }));

  it('a 400 from issue shows the server\'s message in the wizard', fakeAsync(() => {
    create();
    component.openWizard();
    component.wizardLabel = 'ik_bad';
    component.wizardCapabilities = ['job:read:owner=self'];
    component.goToReview();
    fixture.detectChanges();
    expect(component.wizardStep).toBe(2);

    component.submitIssue();
    tick();
    fixture.detectChanges();

    expect(keysService.issue).toHaveBeenCalledWith('ik_bad', ['job:read:owner=self']);
    expect(component.showWizard).withContext('the wizard stays open').toBeTrue();
    const err = el.querySelector('.wizard-error') as HTMLElement | null;
    expect(err).withContext('wizard error shown').not.toBeNull();
    expect((err?.textContent || '').trim()).toBe(issueMessage);
  }));
});

/**
 * Story: Data access ledger 2, every API key can name the person and team it
 * works for (plans/stories/api-key-owner-team.md), Acceptance,
 * keys.component.spec.ts.
 *
 * Contract pinned here (members are reached through `any` so this file
 * compiles before they exist; keep the names or update this spec):
 *  - `KeyRow.owner?: string`, `KeyRow.team?: string` from GET /keys;
 *    `IssueKeyResponse.owner?` / `team?`.
 *  - `KeysService.issue(label, capabilities, ownerTeam?: { owner?: string; team?: string })`
 *    POSTs `{label, capabilities}` plus `owner` / `team` only when given.
 *  - `KeysService.update(label, body: { owner?: string; team?: string })`
 *    PATCHes `/api/v1/keys/{encodeURIComponent(label)}` with `body` as is
 *    (`''` clears a field, an absent field is left alone).
 *  - Issue dialog, step 1: `input.wizard-owner` and `input.wizard-team`
 *    (ngModel on `wizardOwner` / `wizardTeam`, both reset by `openWizard()`).
 *    `submitIssue()` calls `issue(label, caps)` with exactly two arguments
 *    when both are blank after trim, else a third argument holding only the
 *    filled ones, trimmed.
 *  - Table: `td.cell-owner` and `td.cell-team` per row, showing the values.
 *  - Edit: `button.btn-edit` in each row (disabled for revoked and legacy
 *    rows, which the server answers 409). Clicking it runs `openEdit(row)`:
 *    `editTarget = row`, `editOwner = row.owner ?? ''`,
 *    `editTeam = row.team ?? ''`, and a modal with `input.edit-owner` and
 *    `input.edit-team`. `saveEdit()` calls `update(label, changes)` with only
 *    the fields whose trimmed value changed (a cleared field sends `''`),
 *    then closes the modal (`editTarget = null`) and reloads the list.
 */
describe('KeysComponent — owner and team', () => {
  let fixture: ComponentFixture<KeysComponent>;
  let component: any;
  let el: HTMLElement;
  let rows: any[];
  let keysService: any;

  beforeEach(async () => {
    rows = [];
    keysService = {
      list: jasmine.createSpy('list').and.callFake(() => of({ keys: rows })),
      issue: jasmine.createSpy('issue').and.callFake((label: string, capabilities: string[]) =>
        of({ label, value: 'v'.repeat(64), keyId: 'k_1', capabilities, createdAt: '', createdBy: 'ops-lead' })),
      update: jasmine.createSpy('update').and.callFake(() => of({})),
      revoke: jasmine.createSpy('revoke').and.returnValue(of({ status: 'revoked' })),
      rotate: jasmine.createSpy('rotate').and.returnValue(of({ label: 'x', value: 'v', rotatedAt: '' })),
      capabilities: () => of({ resources: [] }),
      templates: () => of({ templates: [] })
    };

    await TestBed.configureTestingModule({
      declarations: [KeysComponent],
      imports: [FormsModule],
      schemas: [CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA],
      providers: [
        { provide: KeysService, useValue: keysService },
        { provide: ConfigAssistantStateService, useValue: { changed$: new Subject<any>() } }
      ]
    }).compileComponents();
  });

  function create(): void {
    fixture = TestBed.createComponent(KeysComponent);
    component = fixture.componentInstance;
    el = fixture.nativeElement as HTMLElement;
    fixture.detectChanges();
    tick();
    fixture.detectChanges();
  }

  function rowEl(label: string): HTMLElement {
    const trs = Array.from(el.querySelectorAll('tbody tr')) as HTMLElement[];
    const r = trs.find(x => ((x.querySelector('td')?.textContent) || '').trim() === label);
    expect(r).withContext('row for ' + label).toBeDefined();
    return r!;
  }

  function type(selector: string, value: string): void {
    const input = el.querySelector(selector) as HTMLInputElement | null;
    expect(input).withContext(selector + ' is rendered').not.toBeNull();
    input!.value = value;
    input!.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    tick();
  }

  function issueWith(label: string, owner: string, team: string): void {
    component.openWizard();
    fixture.detectChanges();
    tick();
    component.wizardLabel = label;
    type('input.wizard-owner', owner);
    type('input.wizard-team', team);
    component.wizardCapabilities = ['pipeline:read'];
    component.goToReview();
    fixture.detectChanges();
    expect(component.wizardStep).toBe(2);
    component.submitIssue();
    tick();
    fixture.detectChanges();
  }

  it('the issue dialog sends owner and team only when filled', fakeAsync(() => {
    create();

    issueWith('both-set', 'dana-quant', '  research ');
    expect(component.wizardOwner).toBeDefined();
    expect(keysService.issue.calls.mostRecent().args)
      .toEqual(['both-set', ['pipeline:read'], { owner: 'dana-quant', team: 'research' }]);
    component.dismissShownKey();

    issueWith('team-only', '   ', 'risk');
    expect(keysService.issue.calls.mostRecent().args).toEqual(['team-only', ['pipeline:read'], { team: 'risk' }]);
    component.dismissShownKey();

    issueWith('neither-set', '', '');
    expect(keysService.issue.calls.mostRecent().args)
      .withContext('neither filled: the call is exactly as before the story')
      .toEqual(['neither-set', ['pipeline:read']]);

    component.openWizard();
    expect(component.wizardOwner).withContext('openWizard resets the owner').toBe('');
    expect(component.wizardTeam).withContext('openWizard resets the team').toBe('');
  }));

  it('the table shows them and an edit saves through PATCH', fakeAsync(() => {
    rows = [
      { label: 'quant-agent', capabilities: ['pipeline:read'], inertCapabilities: [], isLegacyFullAccess: false,
        revoked: false, owner: 'dana-quant', team: 'research' },
      { label: 'plain-agent', capabilities: ['pipeline:read'], inertCapabilities: [], isLegacyFullAccess: false, revoked: false },
      { label: 'gone-agent', capabilities: ['pipeline:read'], inertCapabilities: [], isLegacyFullAccess: false, revoked: true },
      { label: 'legacy', capabilities: [], inertCapabilities: [], isLegacyFullAccess: true, revoked: false }
    ];
    create();

    const quant = rowEl('quant-agent');
    expect((quant.querySelector('td.cell-owner')?.textContent || '').trim()).toBe('dana-quant');
    expect((quant.querySelector('td.cell-team')?.textContent || '').trim()).toBe('research');
    const plain = rowEl('plain-agent');
    expect(plain.querySelector('td.cell-owner')).withContext('owner cell on every row').not.toBeNull();
    expect((plain.querySelector('td.cell-owner')?.textContent || '')).not.toContain('dana-quant');

    const disabled = (label: string) => (rowEl(label).querySelector('button.btn-edit') as HTMLButtonElement | null)?.disabled;
    expect(disabled('gone-agent')).withContext('revoked row: edit disabled').toBeTrue();
    expect(disabled('legacy')).withContext('legacy row: edit disabled').toBeTrue();

    const edit = quant.querySelector('button.btn-edit') as HTMLButtonElement | null;
    expect(edit).withContext('edit action on the row').not.toBeNull();
    expect(edit!.disabled).toBeFalse();
    edit!.click();
    fixture.detectChanges();
    tick();
    expect(component.editTarget?.label).toBe('quant-agent');
    expect(component.editOwner).toBe('dana-quant');
    expect(component.editTeam).toBe('research');
    expect(el.querySelector('input.edit-owner')).withContext('edit modal owner input').not.toBeNull();

    type('input.edit-team', 'risk');
    const listCalls = keysService.list.calls.count();
    component.saveEdit();
    tick();
    fixture.detectChanges();
    expect(keysService.update).toHaveBeenCalledWith('quant-agent', { team: 'risk' });
    expect(component.editTarget).withContext('the modal closes').toBeNull();
    expect(keysService.list.calls.count()).withContext('the list reloads').toBeGreaterThan(listCalls);

    // Clearing a field sends '' for it.
    component.openEdit(rows[0]);
    fixture.detectChanges();
    tick();
    type('input.edit-owner', '');
    component.saveEdit();
    tick();
    expect(keysService.update.calls.mostRecent().args).toEqual(['quant-agent', { owner: '' }]);
  }));
});

describe('KeysService — owner and team', () => {
  let service: any;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
    service = TestBed.inject(KeysService);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('issue sends owner and team only when given', () => {
    service.issue('both-set', ['pipeline:read'], { owner: 'dana-quant', team: 'research' }).subscribe();
    const a = http.expectOne('/api/v1/keys');
    expect(a.request.method).toBe('POST');
    expect(a.request.body).toEqual({ label: 'both-set', capabilities: ['pipeline:read'], owner: 'dana-quant', team: 'research' });
    a.flush({});

    service.issue('neither-set', ['pipeline:read']).subscribe();
    const b = http.expectOne('/api/v1/keys');
    expect(b.request.body).toEqual({ label: 'neither-set', capabilities: ['pipeline:read'] });
    b.flush({});
  });

  it('update PATCHes /api/v1/keys/{label} with the changes', () => {
    expect(typeof service.update).withContext('KeysService.update exists').toBe('function');
    service.update('quant agent', { team: 'risk', owner: '' }).subscribe();
    const r = http.expectOne('/api/v1/keys/quant%20agent');
    expect(r.request.method).toBe('PATCH');
    expect(r.request.body).toEqual({ team: 'risk', owner: '' });
    r.flush({});
  });
});

// Implementer's cases (plans/stories/api-key-owner-team.md): an edit that
// changes nothing sends nothing, and a refused edit keeps the modal open
// with the server's message.
describe('KeysComponent — owner and team edit edges', () => {
  let component: any;
  let keysService: any;

  beforeEach(async () => {
    keysService = {
      list: jasmine.createSpy('list').and.returnValue(of({ keys: [] })),
      issue: jasmine.createSpy('issue'),
      update: jasmine.createSpy('update'),
      revoke: jasmine.createSpy('revoke'),
      rotate: jasmine.createSpy('rotate'),
      capabilities: () => of({ resources: [] }),
      templates: () => of({ templates: [] })
    };
    await TestBed.configureTestingModule({
      declarations: [KeysComponent],
      imports: [FormsModule],
      schemas: [CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA],
      providers: [
        { provide: KeysService, useValue: keysService },
        { provide: ConfigAssistantStateService, useValue: { changed$: new Subject<any>() } }
      ]
    }).compileComponents();
    component = TestBed.createComponent(KeysComponent).componentInstance;
  });

  const row = { label: 'quant-agent', capabilities: ['pipeline:read'], isLegacyFullAccess: false, revoked: false, owner: 'dana-quant' };

  it('an unchanged edit (whitespace only) sends nothing and closes', () => {
    component.openEdit(row);
    component.editOwner = ' dana-quant ';
    component.editTeam = '  ';
    component.saveEdit();
    expect(keysService.update).not.toHaveBeenCalled();
    expect(component.editTarget).toBeNull();
  });

  it('a refused edit keeps the modal open with the server message', () => {
    keysService.update.and.returnValue(throwError(() => new HttpErrorResponse({ status: 400, error: { error: "owner 'nobody-here' is not a user" } })));
    component.openEdit(row);
    component.editOwner = 'nobody-here';
    component.saveEdit();
    expect(component.editTarget?.label).toBe('quant-agent');
    expect(component.editError).toContain('nobody-here');
  });

  it('revoked and legacy rows cannot be edited', () => {
    expect(component.canEdit(row)).toBeTrue();
    expect(component.canEdit({ ...row, revoked: true })).toBeFalse();
    expect(component.canEdit({ ...row, isLegacyFullAccess: true })).toBeFalse();
  });

  // Review round 1 (story 2).
  it('the ui key and the recovery key cannot be edited, with a title saying whom they act for', () => {
    for (const label of ['ui', 'recovery-agent']) {
      const r = { ...row, label, owner: undefined };
      expect(component.canEdit(r)).withContext(label).toBeFalse();
      expect(component.editDisabledTitle(r)).withContext(label).toContain('This key acts for');
    }
    expect(component.editDisabledTitle(row)).toBeNull();
  });

  // Review of stories 1-2: a label that names an Object.prototype member is an ordinary key.
  it('keys labelled constructor, __proto__ or toString can be edited', () => {
    for (const label of ['constructor', '__proto__', 'tostring', 'hasownproperty']) {
      const r = { ...row, label };
      expect(component.canEdit(r)).withContext(label).toBeTrue();
      expect(component.editDisabledTitle(r)).withContext(label).toBeNull();
    }
  });

  it('closing the dialog is ignored while a save is in flight; a late answer does not close another key\'s dialog', () => {
    const answer = new Subject<any>();
    keysService.update.and.returnValue(answer);
    component.openEdit(row);
    component.editTeam = 'risk';
    component.saveEdit();
    expect(component.editBusy).toBeTrue();
    component.cancelEdit();
    expect(component.editTarget?.label).withContext('backdrop / X ignored while saving').toBe('quant-agent');
    // Another dialog opened programmatically before the answer arrives.
    const other = { ...row, label: 'other-agent', owner: undefined };
    component.openEdit(other);
    answer.next({});
    answer.complete();
    expect(component.editTarget?.label).withContext('the second dialog stays open').toBe('other-agent');
  });

  it('owner and team are compared and sent as the server stores them (NFC, Unicode edge spaces removed)', () => {
    keysService.update.and.returnValue(of({}));
    component.openEdit(row);
    component.editOwner = '\u3000dana-quant\u2003';
    component.editTeam = 'Cafe\u0301\u3000';
    component.saveEdit();
    expect(keysService.update).toHaveBeenCalledWith('quant-agent', { team: 'Caf\u00e9' });
  });
});
