/**
 * Story: Pipeline editor: uploading a validation schema file works for the
 * people who may edit the pipeline, and a failed upload is shown.
 *
 * The creation wizard's data-quality step (Decision 3, "same in the
 * wizard"): a refused upload keeps showing the server's message and leaves
 * the schema name it had before the file was chosen (none on a new
 * pipeline), so the wizard never saves a pipeline naming a file the server
 * refused. A successful upload names the file the server returned, as today.
 */
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, convertToParamMap, provideRouter } from '@angular/router';
import { HttpErrorResponse, provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting } from '@angular/common/http/testing';
import { Observable, of, throwError } from 'rxjs';

import { PipelineCreateComponent } from './pipeline-create.component';
import { PipelineService } from '../pipeline.service';
import { SearchService } from '../search.service';
import { HealthService } from '../health.service';
import { TapService } from '../tap.service';

const IN_USE = "A validation schema named 'orders.json' is already in use. Choose another schema name.";

function inUse(): HttpErrorResponse {
  return new HttpErrorResponse({ error: { error: IN_USE }, status: 409, statusText: 'Conflict' });
}

describe('PipelineCreateComponent data-quality step: validation schema file upload', () => {
  let fixture: ComponentFixture<PipelineCreateComponent>;
  let component: PipelineCreateComponent;
  let respond: () => Observable<any>;
  let alertSpy: jasmine.Spy;

  beforeEach(async () => {
    respond = () => of({ filename: 'orders.json' });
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

    alertSpy = spyOn(window, 'alert');
    fixture = TestBed.createComponent(PipelineCreateComponent);
    component = fixture.componentInstance;
    fixture.detectChanges();
    component.sourceType = 'json';
  });

  function selectEvent(name: string): Event {
    const file = new File(['{"type":"array"}'], name, { type: 'application/json' });
    return { target: { files: [file], value: 'C:\\fakepath\\' + name } } as unknown as Event;
  }

  it('a refused upload leaves no schema name set', () => {
    expect(component.dqValidationSchema).toBe('');
    respond = () => throwError(() => inUse());

    component.onSchemaFileSelected(selectEvent('orders.json'));

    expect(component.dqValidationSchema).toBe('');
    expect(component.error).toContain(IN_USE);
    expect(alertSpy).not.toHaveBeenCalled();
  });

  it('a refused upload keeps the schema name chosen before', () => {
    component.dqValidationSchema = 'earlier.json';
    respond = () => throwError(() => inUse());

    component.onSchemaFileSelected(selectEvent('orders.json'));

    expect(component.dqValidationSchema).toBe('earlier.json');
    expect(component.error).toContain(IN_USE);
  });

  it("a successful upload names the server's file, as today", () => {
    respond = () => of({ filename: 'orders_clean.json' });

    component.onSchemaFileSelected(selectEvent('orders.json'));

    expect(component.dqValidationSchema).toBe('orders_clean.json');
    expect(component.error).toBe('');
  });
});
