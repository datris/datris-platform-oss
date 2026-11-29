/**
 * Story: Pipeline save: changing a destination says that the earlier table,
 * collection or prefix stays behind
 * (plans/stories/pipeline-destination-change-leaves-old-data.md), UI spec.
 *
 * A save from the pipeline editor lands on the catalog with its warnings in
 * the navigation state (`savedPipeline`, `saveWarnings`; see
 * pipeline-create/pipeline-create-save-warnings.spec.ts). The catalog shows
 * them once in the existing warnings banner, as it does a delete's.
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

describe('DataCatalogComponent — save warnings from the pipeline editor', () => {
  let fixture: ComponentFixture<DataCatalogComponent>;
  let component: any;

  const line = 'This pipeline no longer writes to postgres table datris.public.dc_old. The data already there is kept ' +
    'and will not be removed when this pipeline is deleted; remove it yourself if it is no longer needed.';

  beforeEach(async () => {
    sessionStorage.removeItem('catalog.expanded');
    await TestBed.configureTestingModule({
      declarations: [DataCatalogComponent],
      imports: [FormsModule],
      schemas: [CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA],
      providers: [
        provideRouter([]),
        { provide: TapService, useValue: { getTaps: () => of([]), deleteTap: () => of({}), createOrUpdateTap: () => of({}) } },
        { provide: PipelineService, useValue: { getPipelines: () => of([]) } },
        { provide: AuthService, useValue: { canWrite: () => true } },
        { provide: CatalogAssistantStateService, useValue: { changed$: new Subject<void>(), seedDraft: () => {} } }
      ]
    }).compileComponents();
  });

  afterEach(() => history.replaceState({}, ''));

  function fa(body: () => void) {
    return fakeAsync(() => { body(); fixture.destroy(); discardPeriodicTasks(); flush(); });
  }

  function open(): void {
    fixture = TestBed.createComponent(DataCatalogComponent);
    component = fixture.componentInstance as any;
    fixture.detectChanges(); tick(); fixture.detectChanges();
  }

  it('warnings returned by a save are shown after it, once', fa(() => {
    history.replaceState({ savedPipeline: 'dc_pg', saveWarnings: [line] }, '');
    open();
    expect(component.opWarnings.map((w: any) => w.message)).toEqual([line]);
    expect(component.opWarningsLabel).toBe("Saving pipeline 'dc_pg'");
    const banner = (fixture.nativeElement as HTMLElement).querySelector('.op-failures-banner.warn');
    expect(banner).withContext('the warnings banner is shown').toBeTruthy();
    expect(history.state && history.state.saveWarnings).toBeUndefined();
    expect(history.state && history.state.savedPipeline).toBeUndefined();
  }));

  it('a save without warnings shows none', fa(() => {
    history.replaceState({ savedPipeline: 'dc_pg', saveWarnings: [] }, '');
    open();
    expect(component.opWarnings.length).toBe(0);
    expect((fixture.nativeElement as HTMLElement).querySelector('.op-failures-banner.warn')).toBeNull();
  }));
});
