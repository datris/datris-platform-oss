/**
 * Story: Change a tap's owner from the UI (plans/stories/tap-change-owner-ui.md),
 * Step 3, Acceptance "taps.component.owner.spec.ts" (decisions U1, U4, U5).
 *
 * Contract pinned here (names the story left open are chosen here; keep them
 * or update this spec):
 *  - Each tap row, in the embedded (Catalog card, `embedCatalog` set) and
 *    the table layout, has a "Change owner" button: a `<button>` whose
 *    `title` is "Change owner" (icon `manage_accounts`). It is shown when
 *    `!auth.userAuthEnabled || auth.isAdmin()`, never otherwise; catalog
 *    placeholder taps are not listed.
 *  - Clicking it renders one `<app-tap-owner-dialog>` bound to the tap
 *    (`[name]`, `[currentOwner]` = the tap's `createdByKeyLabel`), listening
 *    to `(closed)` and `(changed)`.
 *  - `(closed)` without a preceding `(changed)` removes the dialog and does
 *    not reload the list; `(changed)` then `(closed)` reloads it (getTaps).
 *  - The 5 s refresh does not close an open dialog (Step 3).
 *
 * The dialog component is not declared here (CUSTOM_ELEMENTS_SCHEMA), so its
 * outputs are driven with DebugElement.triggerEventHandler on the template's
 * bindings.
 */
import { ComponentFixture, TestBed, fakeAsync, tick, flush, discardPeriodicTasks } from '@angular/core/testing';
import { CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA, DebugElement } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { By } from '@angular/platform-browser';
import { provideRouter } from '@angular/router';
import { of } from 'rxjs';

import { TapsComponent } from './taps.component';
import { TapService } from '../tap.service';
import { PipelineService } from '../pipeline.service';
import { AuthService } from '../auth.service';
import { CodeRepoService } from '../configuration/code-repo/code-repo.service';

type Who = 'admin' | 'editor' | 'viewer' | 'restricted';

describe('TapsComponent — Change owner control', () => {
  let fixture: ComponentFixture<TapsComponent>;
  let el: HTMLElement;
  let tapSvc: any;
  /** Who is signed in, read by the AuthService stand-in on every call. */
  let who: Who;
  let userAuthEnabled: boolean;

  function me(): any {
    const role = who === 'restricted' ? 'editor' : who;
    const restricted = who === 'restricted';
    return { username: 'me-' + who, role, mustSetPassword: false, restricted, catalogGrants: restricted ? { grp: 'own' } : {} };
  }

  const auth: any = {
    get userAuthEnabled() { return userAuthEnabled; },
    current: () => me(),
    isAdmin: () => me().role === 'admin',
    canWrite: () => !userAuthEnabled || me().role === 'admin' || me().role === 'editor',
    isViewer: () => userAuthEnabled && me().role === 'viewer',
    isRestricted: () => me().restricted,
    catalogGrants: () => me().catalogGrants,
    catalogLevel: (c: string) => me().catalogGrants[c] || null,
    editableCatalogs: () => Object.keys(me().catalogGrants)
  };

  beforeEach(async () => {
    who = 'admin';
    userAuthEnabled = true;
    tapSvc = {
      getTaps: jasmine.createSpy('getTaps').and.callFake(() => of([
        { name: '__catalog__grp', catalog: 'grp' },
        { name: 'tap_one', catalog: 'grp', createdByKeyLabel: 'session:ed' },
        { name: 'tap_two', catalog: 'grp', createdByKeyLabel: 'ci-bot' }
      ])),
      getPipelines: () => of([]),
      runTap: () => of({})
    };
    await TestBed.configureTestingModule({
      declarations: [TapsComponent],
      imports: [FormsModule],
      schemas: [CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA],
      providers: [
        provideRouter([]),
        { provide: TapService, useValue: tapSvc },
        { provide: PipelineService, useValue: { getPipelines: () => of([]), enableOrder: () => of({ catalog: 'grp', levels: [], cycles: [], warnings: [] }) } },
        { provide: AuthService, useValue: auth },
        { provide: CodeRepoService, useValue: { get: () => of({ enabled: false }) } }
      ]
    }).compileComponents();
  });

  function create(embedded: boolean): void {
    fixture = TestBed.createComponent(TapsComponent);
    if (embedded) fixture.componentInstance.embedCatalog = 'grp';
    el = fixture.nativeElement as HTMLElement;
    settle();
    if (!embedded) {
      // table layout: catalog groups start collapsed; open each one
      for (const h of Array.from(el.querySelectorAll('.catalog-group-header')) as HTMLElement[]) {
        if ((h.querySelector('.catalog-expand-icon')?.textContent || '').trim() === 'chevron_right') h.click();
      }
      settle();
    }
  }

  function settle(): void { fixture.detectChanges(); tick(); fixture.detectChanges(); }

  function done(): void { fixture.destroy(); discardPeriodicTasks(); flush(); }

  function ownerButtons(): HTMLButtonElement[] {
    return (Array.from(el.querySelectorAll('button')) as HTMLButtonElement[])
      .filter(b => /change owner/i.test(b.getAttribute('title') || ''));
  }

  function ownerButtonFor(tapName: string): HTMLButtonElement | undefined {
    return ownerButtons().find(b => {
      const tr = b.closest('tr');
      return !!tr && (tr.textContent || '').includes(tapName);
    });
  }

  function dialog(): DebugElement | null {
    return fixture.debugElement.query(By.css('app-tap-owner-dialog'));
  }

  it('an administrator sees Change owner on a tap row in both layouts', fakeAsync(() => {
    for (const embedded of [true, false]) {
      const layout = embedded ? 'embedded (Catalog card)' : 'table';
      create(embedded);
      expect(ownerButtonFor('tap_one')).withContext('Change owner on tap_one, ' + layout).toBeDefined();
      expect(ownerButtonFor('tap_two')).withContext('Change owner on tap_two, ' + layout).toBeDefined();
      expect(ownerButtons().length).withContext('one per listed tap, none for the placeholder, ' + layout).toBe(2);
      const icon = ownerButtonFor('tap_one')?.querySelector('.material-icons');
      expect((icon?.textContent || '').trim()).withContext('icon, ' + layout).toBe('manage_accounts');
      done();
    }
  }));

  it('an editor, a viewer and a restricted user do not see Change owner', fakeAsync(() => {
    for (const w of ['editor', 'viewer', 'restricted'] as Who[]) {
      for (const embedded of [true, false]) {
        who = w;
        const layout = embedded ? 'embedded' : 'table';
        create(embedded);
        expect(el.textContent || '').withContext('rows render for ' + w + ', ' + layout).toContain('tap_one');
        expect(ownerButtons().length).withContext(w + ', ' + layout).toBe(0);
        done();
      }
    }
  }));

  it('with user sign-in off the control is shown', fakeAsync(() => {
    userAuthEnabled = false;
    who = 'editor';
    for (const embedded of [true, false]) {
      create(embedded);
      expect(ownerButtons().length).withContext('sign-in off, ' + (embedded ? 'embedded' : 'table')).toBe(2);
      done();
    }
  }));

  it('the tap list is reloaded after an owner change and not after a cancel', fakeAsync(() => {
    create(true);
    expect(dialog()).withContext('no dialog before a click').toBeNull();
    const btn = ownerButtonFor('tap_one');
    expect(btn).withContext('Change owner on tap_one').toBeDefined();
    if (!btn) { done(); return; }

    // cancel: no reload
    btn.click();
    settle();
    let d = dialog();
    expect(d).withContext('dialog opened').not.toBeNull();
    if (!d) { done(); return; }
    expect((d.nativeElement as any).name).toBe('tap_one');
    expect((d.nativeElement as any).currentOwner).toBe('session:ed');
    let before = tapSvc.getTaps.calls.count();
    d.triggerEventHandler('closed', undefined);
    settle();
    expect(dialog()).withContext('dialog closed').toBeNull();
    expect(tapSvc.getTaps.calls.count()).withContext('no reload after a cancel').toBe(before);

    // change, then close: reload
    ownerButtonFor('tap_one')!.click();
    settle();
    d = dialog();
    expect(d).withContext('dialog reopened').not.toBeNull();
    if (!d) { done(); return; }
    before = tapSvc.getTaps.calls.count();
    d.triggerEventHandler('changed', { name: 'tap_one', owner: 'ci-bot', previousOwner: 'session:ed', changed: true, warnings: [] });
    settle();
    dialog()?.triggerEventHandler('closed', undefined);
    settle();
    expect(dialog()).withContext('dialog closed').toBeNull();
    expect(tapSvc.getTaps.calls.count()).withContext('reloaded after a change').toBeGreaterThan(before);
    done();
  }));

  it('the 5 s refresh does not close an open owner dialog (Step 3)', fakeAsync(() => {
    create(true);
    const btn = ownerButtonFor('tap_one');
    expect(btn).withContext('Change owner on tap_one').toBeDefined();
    if (!btn) { done(); return; }
    btn.click();
    settle();
    expect(dialog()).not.toBeNull();
    tick(5000);
    fixture.detectChanges();
    tick(5000);
    fixture.detectChanges();
    expect(dialog()).withContext('still open after two refresh ticks').not.toBeNull();
    done();
  }));
});
