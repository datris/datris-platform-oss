/**
 * Story: Three small tap access gaps, Part A
 * (plans/stories/tap-placeholder-name-and-small-gaps.md), Acceptance: "UI: a
 * real prefix-named tap appears in the Taps list ...; a genuine placeholder
 * still does not." The Taps tab filters with `isCatalogPlaceholder(tap)`
 * instead of the name alone (`taps.component.ts` loadTaps).
 */
import { ComponentFixture, TestBed, fakeAsync, tick, flush, discardPeriodicTasks } from '@angular/core/testing';
import { CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { provideRouter } from '@angular/router';
import { of } from 'rxjs';

import { TapsComponent } from './taps.component';
import { TapService } from '../tap.service';
import { PipelineService } from '../pipeline.service';
import { AuthService } from '../auth.service';
import { CodeRepoService } from '../configuration/code-repo/code-repo.service';

describe('TapsComponent — taps named like a catalog placeholder', () => {
  let fixture: ComponentFixture<TapsComponent>;

  beforeEach(async () => {
    const tapSvc = {
      getTaps: () => of([
        { name: '__catalog__grp', catalog: 'grp', description: 'Catalog placeholder', enabled: false },
        { name: '__catalog__legacy', catalog: 'grp', scriptPath: 'tap-scripts/__catalog__legacy_1a2b3c4d.py', targetPipeline: 'orders' },
        { name: '__catalog__hook', catalog: 'grp', scriptKind: 'http', endpointUrl: 'https://tap.example/run' },
        { name: 'tap_one', catalog: 'grp' }
      ]),
      getPipelines: () => of([]),
      deleteTap: () => of({}),
      runTap: () => of({})
    };
    await TestBed.configureTestingModule({
      declarations: [TapsComponent],
      imports: [FormsModule],
      schemas: [CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA],
      providers: [
        provideRouter([]),
        { provide: TapService, useValue: tapSvc },
        { provide: PipelineService, useValue: { getPipelines: () => of([]), deleteCatalog: () => of({}) } },
        { provide: AuthService, useValue: { canWrite: () => true } },
        { provide: CodeRepoService, useValue: { get: () => of({ enabled: false }) } }
      ]
    }).compileComponents();
    fixture = TestBed.createComponent(TapsComponent);
  });

  function fa(body: () => void) {
    return fakeAsync(() => { body(); fixture.destroy(); discardPeriodicTasks(); flush(); });
  }

  function settle(): void { fixture.detectChanges(); tick(); fixture.detectChanges(); }

  it('lists a real tap named with the prefix (script or endpoint) and hides the genuine placeholder', fa(() => {
    settle();
    const names: string[] = ((fixture.componentInstance as any).taps || []).map((t: any) => t.name);
    expect(names).withContext('a real tap with a script').toContain('__catalog__legacy');
    expect(names).withContext('a real HTTP tap').toContain('__catalog__hook');
    expect(names).toContain('tap_one');
    expect(names).withContext('the genuine placeholder stays hidden').not.toContain('__catalog__grp');
  }));
});
