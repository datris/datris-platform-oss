/**
 * Story: Pipeline save: changing a destination says that the earlier table,
 * collection or prefix stays behind
 * (plans/stories/pipeline-destination-change-leaves-old-data.md), UI spec for
 * the editor.
 *
 * POST /api/v1/pipeline answers a save with {"warnings": [...], "codegenScripts": [...]}.
 * The editor (PipelineCreateComponent, also the /pipelines/:name/edit route)
 * navigates away on success, so the lines travel to the catalog page in the
 * navigation state, as a delete from the pipeline page already does with
 * `deletedPipeline` / `deleteWarnings`. Contract pinned here: the success
 * navigation carries `state: { savedPipeline: <name>, saveWarnings: <non-empty strings> }`
 * when the save returned warnings, and no `saveWarnings` when it returned
 * none. The catalog side is pinned in
 * data-catalog/data-catalog-save-warnings.spec.ts.
 */
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router, convertToParamMap, provideRouter } from '@angular/router';
import { provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting } from '@angular/common/http/testing';
import { of } from 'rxjs';

import { PipelineCreateComponent } from './pipeline-create.component';
import { PipelineService } from '../pipeline.service';
import { SearchService } from '../search.service';
import { HealthService } from '../health.service';
import { TapService } from '../tap.service';

describe('PipelineCreateComponent — save warnings are shown after the save', () => {
  const LINE = 'This pipeline no longer writes to postgres table datris.public.dc_old. The data already there is kept ' +
    'and will not be removed when this pipeline is deleted; remove it yourself if it is no longer needed.';

  let fixture: ComponentFixture<PipelineCreateComponent>;
  let component: PipelineCreateComponent;
  let saveBody: string;
  let navigate: jasmine.Spy;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      declarations: [PipelineCreateComponent],
      imports: [FormsModule],
      schemas: [CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA],
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
        { provide: PipelineService, useValue: {
            getAvailableDestinations: () => of(['postgres', 'mongodb', 'objectstore']),
            getPipelines: () => of([]),
            getPipeline: () => of({}),
            generateSchema: () => of({}),
            createPipeline: () => of(saveBody)
        } },
        { provide: SearchService, useValue: { getPipelines: () => of([]) } },
        { provide: HealthService, useValue: { isAvailable: () => true, refresh: () => Promise.resolve() } },
        { provide: TapService, useValue: { getTaps: () => of([]) } },
        { provide: ActivatedRoute, useValue: { snapshot: { queryParamMap: convertToParamMap({}), paramMap: convertToParamMap({}) } } }
      ]
    }).compileComponents();

    navigate = spyOn(TestBed.inject(Router), 'navigate').and.returnValue(Promise.resolve(true));
    fixture = TestBed.createComponent(PipelineCreateComponent);
    component = fixture.componentInstance;
    fixture.detectChanges();
  });

  function save(body: string): any {
    saveBody = body;
    component.pipelineName = 'dc_pg';
    component.sourceType = 'csv';
    component.create();
    fixture.detectChanges();
    expect(component.error).withContext('the save succeeded').toBe('');
    expect(navigate).withContext('a successful save navigates on').toHaveBeenCalled();
    const extras = navigate.calls.mostRecent().args[1];
    return (extras && extras.state) || {};
  }

  it('warnings returned by a save are shown after it', () => {
    const state = save(JSON.stringify({ warnings: [LINE], codegenScripts: [] }));
    expect(state.savedPipeline).toBe('dc_pg');
    expect(state.saveWarnings).toEqual([LINE]);
  });

  it('every warning is carried, in order, and blank entries are dropped', () => {
    const other = 'Unity Catalog hint';
    const state = save(JSON.stringify({ warnings: [other, '', LINE], codegenScripts: [] }));
    expect(state.saveWarnings).toEqual([other, LINE]);
  });

  it('a save without warnings shows none', () => {
    const state = save(JSON.stringify({ warnings: [], codegenScripts: [] }));
    expect(state.saveWarnings === undefined || (Array.isArray(state.saveWarnings) && state.saveWarnings.length === 0))
      .withContext(JSON.stringify(state)).toBeTrue();
  });

  it('an empty or non-JSON save body (older server) shows none and still navigates', () => {
    for (const body of ['', 'ok']) {
      navigate.calls.reset();
      const state = save(body);
      expect(state.saveWarnings === undefined || (Array.isArray(state.saveWarnings) && state.saveWarnings.length === 0))
        .withContext(body + ': ' + JSON.stringify(state)).toBeTrue();
    }
  });
});
