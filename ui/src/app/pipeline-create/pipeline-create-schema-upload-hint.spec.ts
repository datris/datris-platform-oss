/**
 * Story: Pipeline editor: uploading a validation schema file works for the
 * people who may edit the pipeline, and a failed upload is shown (review
 * round 1, findings 4 and 5).
 *
 * The creation wizard's data-quality step shows the green "Uploaded:" hint
 * only for a file the server stored in this session and only while it is the
 * pipeline's schema; a schema the pipeline already named (or one set by
 * Generate) is shown as the current schema file. An answer to an earlier
 * upload request never overrides a later one, and choosing a new file clears
 * the previous refusal.
 */
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, convertToParamMap, provideRouter } from '@angular/router';
import { HttpErrorResponse, provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting } from '@angular/common/http/testing';
import { Observable, Subject, of, throwError } from 'rxjs';

import { PipelineCreateComponent } from './pipeline-create.component';
import { PipelineService } from '../pipeline.service';
import { SearchService } from '../search.service';
import { HealthService } from '../health.service';
import { TapService } from '../tap.service';

const IN_USE = "A validation schema named 'new.json' is already in use. Choose another schema name.";

function inUse(): HttpErrorResponse {
  return new HttpErrorResponse({ error: { error: IN_USE }, status: 409, statusText: 'Conflict' });
}

describe('PipelineCreateComponent data-quality step: the Uploaded hint and overlapping uploads', () => {
  let fixture: ComponentFixture<PipelineCreateComponent>;
  let component: PipelineCreateComponent;
  let respond: () => Observable<any>;

  beforeEach(async () => {
    respond = () => of({ filename: 'new.json' });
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
            generateValidationSchema: () => of({}),
            uploadConfigFile: (_file: File, _type: string) => respond()
        } },
        { provide: SearchService, useValue: { getPipelines: () => of([]) } },
        { provide: HealthService, useValue: { isAvailable: () => true, refresh: () => Promise.resolve() } },
        { provide: TapService, useValue: { getTaps: () => of([]) } },
        { provide: ActivatedRoute, useValue: { snapshot: { queryParamMap: convertToParamMap({}), paramMap: convertToParamMap({}) } } }
      ]
    }).compileComponents();

    spyOn(window, 'alert');
    fixture = TestBed.createComponent(PipelineCreateComponent);
    component = fixture.componentInstance;
    fixture.detectChanges();
  });

  /** The data-quality step of a JSON pipeline, schema upload chosen. */
  function onDataQualityStep(schema: string): void {
    component.sourceType = 'json';
    component.step = 5;
    component.dqValidateHeader = true;
    component.dqSchemaMode = 'upload';
    component.dqValidationSchema = schema;
    fixture.detectChanges();
  }

  function selectEvent(name: string): Event {
    const file = new File(['{"type":"array"}'], name, { type: 'application/json' });
    return { target: { files: [file], value: 'C:\\fakepath\\' + name } } as unknown as Event;
  }

  function text(): string {
    return (fixture.nativeElement as HTMLElement).textContent || '';
  }

  it('a refused upload on a pipeline that names a schema shows no Uploaded hint for that schema', () => {
    onDataQualityStep('old.json');
    expect(text()).toContain('Current schema file: old.json');
    expect(text()).not.toContain('Uploaded:');

    respond = () => throwError(() => inUse());
    component.onSchemaFileSelected(selectEvent('new.json'));
    fixture.detectChanges();

    expect(component.dqValidationSchema).toBe('old.json');
    expect(component.error).toContain(IN_USE);
    expect(text()).not.toContain('Uploaded:');
    expect(text()).toContain('Current schema file: old.json');
  });

  it('a name set by Generate is shown as the current schema file, not as Uploaded', () => {
    onDataQualityStep('generated.json');
    expect(text()).not.toContain('Uploaded:');
    expect(text()).toContain('Current schema file: generated.json');
  });

  it('a stored upload shows the Uploaded hint with the server name', () => {
    onDataQualityStep('');
    respond = () => of({ filename: 'orders_clean.json' });
    component.onSchemaFileSelected(selectEvent('orders.json'));
    fixture.detectChanges();
    expect(text()).toContain('Uploaded: orders_clean.json');
  });

  it('nothing claims Uploaded while a request is in flight', () => {
    onDataQualityStep('old.json');
    const pending = new Subject<any>();
    respond = () => pending;
    component.onSchemaFileSelected(selectEvent('new.json'));
    fixture.detectChanges();
    expect(text()).not.toContain('Uploaded:');
    expect(text()).toContain('Uploading...');
  });

  it("an earlier request's answer is ignored once a later file is chosen", () => {
    onDataQualityStep('old.json');
    const first = new Subject<any>();
    const second = new Subject<any>();
    const answers = [first, second];
    respond = () => answers.shift()!;

    component.onSchemaFileSelected(selectEvent('a.json'));
    component.onSchemaFileSelected(selectEvent('b.json'));
    second.next({ filename: 'b.json' });
    second.complete();
    first.error(inUse());
    fixture.detectChanges();

    expect(component.dqValidationSchema).toBe('b.json');
    expect(component.error).toBe('');
    expect(text()).toContain('Uploaded: b.json');
    expect(text()).not.toContain('Uploading...');
  });

  it('choosing a new file clears the previous refusal while the new request is in flight', () => {
    onDataQualityStep('old.json');
    respond = () => throwError(() => inUse());
    component.onSchemaFileSelected(selectEvent('new.json'));
    expect(component.error).toContain(IN_USE);

    respond = () => new Subject<any>();
    component.onSchemaFileSelected(selectEvent('other.json'));
    expect(component.error).toBe('');
  });
});
