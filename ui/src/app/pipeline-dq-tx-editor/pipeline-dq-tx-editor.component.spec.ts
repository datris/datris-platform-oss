/**
 * Story: Pipeline editor: uploading a validation schema file works for the
 * people who may edit the pipeline, and a failed upload is shown.
 *
 * Decision 3: after a refused upload the editor's data-quality panel clears
 * the pending file, restores the schema name the pipeline had before, shows
 * the server's message in the section's error box (no alert()), and emits the
 * restored value. The "Uploaded:" hint appears only after the server stored
 * the file, with the name the server returned.
 */
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { FormsModule } from '@angular/forms';
import { HttpErrorResponse } from '@angular/common/http';
import { Observable, Subject, of, throwError } from 'rxjs';

import { DqTxValue, PipelineDqTxEditorComponent } from './pipeline-dq-tx-editor.component';
import { PipelineService } from '../pipeline.service';

const IN_USE = "A validation schema named 'new.json' is already in use. Choose another schema name.";
const DENIED_MESSAGE =
  "Session 'ed' does not hold capability 'pipeline:update'. This is a permission boundary on the API key, not a problem with the upstream service.";

function inUse(): HttpErrorResponse {
  return new HttpErrorResponse({ error: { error: IN_USE }, status: 409, statusText: 'Conflict' });
}

function denied(): HttpErrorResponse {
  return new HttpErrorResponse({
    error: { error: 'capability denied', errorKind: 'capability_denied', key: 'ed', required: 'pipeline:update', message: DENIED_MESSAGE },
    status: 403,
    statusText: 'Forbidden'
  });
}

describe('PipelineDqTxEditorComponent: validation schema file upload', () => {
  let fixture: ComponentFixture<PipelineDqTxEditorComponent>;
  let component: PipelineDqTxEditorComponent;
  let respond: () => Observable<any>;
  let emitted: DqTxValue[];
  let alertSpy: jasmine.Spy;

  beforeEach(async () => {
    respond = () => of({ filename: 'new.json', path: 's3://test-config/validation-schema/new.json' });
    await TestBed.configureTestingModule({
      declarations: [PipelineDqTxEditorComponent],
      imports: [FormsModule],
      providers: [
        { provide: PipelineService, useValue: {
            uploadConfigFile: (_file: File, _type: string) => respond(),
            generateValidationSchema: () => of({})
        } }
      ]
    }).compileComponents();
    alertSpy = spyOn(window, 'alert');
  });

  /** The editor opened on a JSON pipeline whose data quality names `schema` (or none). */
  async function open(schema: string | null): Promise<void> {
    fixture = TestBed.createComponent(PipelineDqTxEditorComponent);
    component = fixture.componentInstance;
    component.sourceType = 'json';
    component.dataQuality = schema ? { validationSchema: schema } : null;
    component.ngOnChanges({});
    component.dqValidateHeader = true;
    component.dqSchemaMode = 'upload';
    emitted = [];
    component.change.subscribe(v => emitted.push(v));
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
  }

  function fileInput(): HTMLInputElement {
    const input = fixture.nativeElement.querySelector('input[type=file]') as HTMLInputElement;
    expect(input).withContext('the upload file chooser is shown').toBeTruthy();
    return input;
  }

  /** Choose a file in the panel's file chooser, as the browser does. */
  function choose(name: string): HTMLInputElement {
    const input = fileInput();
    const dt = new DataTransfer();
    dt.items.add(new File(['{"type":"array"}'], name, { type: 'application/json' }));
    input.files = dt.files;
    input.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    return input;
  }

  function text(): string {
    return (fixture.nativeElement as HTMLElement).textContent || '';
  }

  function errorBoxText(): string {
    return Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('.error-box'))
      .map(e => e.textContent || '')
      .join('\n');
  }

  function lastSchema(): string | undefined {
    expect(emitted.length).withContext('a value is emitted').toBeGreaterThan(0);
    return emitted[emitted.length - 1].dataQuality?.validationSchema;
  }

  it('a refused upload shows the message, shows no Uploaded hint and emits the schema name the pipeline had', async () => {
    await open('old.json');
    const pending = new Subject<any>();
    respond = () => pending;

    const input = choose('new.json');
    // While the server has not answered, nothing claims the file was stored.
    expect(text()).not.toContain('Uploaded: new.json');

    pending.error(inUse());
    fixture.detectChanges();

    expect(component.dqValidationSchema).toBe('old.json');
    expect(lastSchema()).toBe('old.json');
    expect(text()).not.toContain('Uploaded');
    expect(errorBoxText()).toContain(IN_USE);
    // The file chooser no longer holds the refused file.
    expect(input.value).toBe('');
    expect(alertSpy).not.toHaveBeenCalled();
  });

  it('a refused upload on a pipeline with no schema leaves no schema name set', async () => {
    await open(null);
    respond = () => throwError(() => inUse());

    choose('new.json');
    fixture.detectChanges();

    expect(component.dqValidationSchema).toBe('');
    expect(lastSchema()).toBeUndefined();
    expect(text()).not.toContain('Uploaded');
    expect(errorBoxText()).toContain(IN_USE);
    expect(alertSpy).not.toHaveBeenCalled();
  });

  it('a capability refusal shows the server explanation, not only "capability denied"', async () => {
    await open('old.json');
    respond = () => throwError(() => denied());

    choose('new.json');
    fixture.detectChanges();

    expect(errorBoxText()).toContain(DENIED_MESSAGE);
    expect(component.dqValidationSchema).toBe('old.json');
    expect(lastSchema()).toBe('old.json');
    expect(text()).not.toContain('Uploaded');
  });

  it("a successful upload shows the hint with the server's file name and emits it", async () => {
    await open('old.json');
    respond = () => of({ filename: 'orders_clean.json', path: 's3://test-config/validation-schema/orders_clean.json' });

    choose('orders.json');
    fixture.detectChanges();

    expect(component.dqValidationSchema).toBe('orders_clean.json');
    expect(lastSchema()).toBe('orders_clean.json');
    expect(text()).toContain('Uploaded: orders_clean.json');
    expect(errorBoxText()).toBe('');
    expect(alertSpy).not.toHaveBeenCalled();
  });

  it('a successful upload after a refused one clears the message', async () => {
    await open('old.json');
    respond = () => throwError(() => inUse());
    choose('new.json');
    fixture.detectChanges();
    expect(errorBoxText()).toContain(IN_USE);

    respond = () => of({ filename: 'fresh.json', path: 's3://test-config/validation-schema/fresh.json' });
    choose('fresh.json');
    fixture.detectChanges();

    expect(errorBoxText()).not.toContain(IN_USE);
    expect(text()).toContain('Uploaded: fresh.json');
    expect(lastSchema()).toBe('fresh.json');
  });
});
