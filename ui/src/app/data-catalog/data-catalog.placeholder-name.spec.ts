/**
 * Story: Three small tap access gaps, Part A
 * (plans/stories/tap-placeholder-name-and-small-gaps.md), Acceptance: "UI: a
 * real prefix-named tap appears in ... its catalog's count; a genuine
 * placeholder still does not." The Catalog tab decides with
 * `isCatalogPlaceholder(tap)` instead of the name alone (loadCatalogs,
 * publishChatSnapshot, canEnableOrdered, ...): a real tap named
 * `__catalog__...` is a member of its catalog, counted and listed, never
 * recorded as one of the catalog's placeholders (which "Move all contents"
 * removes).
 */
import { ComponentFixture, TestBed, fakeAsync, tick, flush, discardPeriodicTasks } from '@angular/core/testing';
import { CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { provideRouter } from '@angular/router';
import { of, Subject } from 'rxjs';

import { DataCatalogComponent } from './data-catalog.component';
import { TapService } from '../tap.service';
import { PipelineService } from '../pipeline.service';
import { AuthService } from '../auth.service';
import { CatalogAssistantStateService } from '../catalog-chat/catalog-assistant-state.service';

describe('DataCatalogComponent — taps named like a catalog placeholder', () => {
  let fixture: ComponentFixture<DataCatalogComponent>;
  let component: any;

  beforeEach(async () => {
    sessionStorage.removeItem('catalog.expanded');
    const taps = [
      { name: '__catalog__e2e_a', catalog: 'e2e_a', description: 'Catalog placeholder', enabled: false },
      { name: '__catalog__real', catalog: 'e2e_a', scriptPath: 'tap-scripts/__catalog__real_1a2b3c4d.py', enabled: false },
      { name: 't_a', catalog: 'e2e_a', enabled: true },
      { name: '__catalog__only', catalog: 'e2e_b', description: 'Catalog placeholder', enabled: false }
    ];
    await TestBed.configureTestingModule({
      declarations: [DataCatalogComponent],
      imports: [FormsModule],
      schemas: [CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA],
      providers: [
        provideRouter([]),
        { provide: TapService, useValue: { getTaps: () => of(taps), deleteTap: () => of({}), createOrUpdateTap: () => of({}) } },
        { provide: PipelineService, useValue: { getPipelines: () => of([]), enableOrder: () => of({ levels: [], cycles: [] }) } },
        { provide: AuthService, useValue: { canWrite: () => true, current: () => null } },
        { provide: CatalogAssistantStateService, useValue: { changed$: new Subject<void>(), seedDraft: () => {} } }
      ]
    }).compileComponents();
    fixture = TestBed.createComponent(DataCatalogComponent);
    component = fixture.componentInstance as any;
  });

  function fa(body: () => void) {
    return fakeAsync(() => { body(); fixture.destroy(); discardPeriodicTasks(); flush(); });
  }

  function settle(): void { fixture.detectChanges(); tick(); fixture.detectChanges(); }

  function cat(name: string): any {
    const c = (component.catalogs || []).find((x: any) => x.name === name);
    expect(c).withContext('catalog ' + name).toBeDefined();
    return c || { taps: [], placeholders: [] };
  }

  it('counts and lists a real __catalog__ tap as a member of its catalog; the genuine placeholder is not a member', fa(() => {
    settle();
    const a = cat('e2e_a');
    expect(a.taps.map((t: any) => t.name)).toContain('__catalog__real');
    expect(a.taps.map((t: any) => t.name)).not.toContain('__catalog__e2e_a');
    expect(a.tapCount).toBe(2);
    expect(a.placeholders || []).withContext('only the genuine placeholder is recorded as one').toEqual(['__catalog__e2e_a']);
  }));

  it('pin: a catalog holding only a genuine placeholder is shown, empty', fa(() => {
    settle();
    const b = cat('e2e_b');
    expect(b.tapCount).toBe(0);
    expect(b.taps.length).toBe(0);
    expect(b.placeholders || []).toEqual(['__catalog__only']);
  }));

  it('offers "Enable in order" for a catalog whose only disabled tap is a real __catalog__ tap', fa(() => {
    settle();
    expect(component.canEnableOrdered(cat('e2e_a'))).toBeTrue();
  }));
});
