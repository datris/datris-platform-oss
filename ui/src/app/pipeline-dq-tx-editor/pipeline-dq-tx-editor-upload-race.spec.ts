/**
 * Story: Pipeline editor: uploading a validation schema file works for the
 * people who may edit the pipeline, and a failed upload is shown (review
 * round 1, finding 5).
 *
 * Overlapping uploads: an answer to an earlier request is ignored once a
 * later file is chosen, so it can neither undo a later success nor clear the
 * in-flight state; choosing a new file clears the previous refusal.
 */
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { FormsModule } from '@angular/forms';
import { HttpErrorResponse } from '@angular/common/http';
import { Observable, Subject, of } from 'rxjs';

import { DqTxValue, PipelineDqTxEditorComponent } from './pipeline-dq-tx-editor.component';
import { PipelineService } from '../pipeline.service';

const IN_USE = "A validation schema named 'a.json' is already in use. Choose another schema name.";

function inUse(): HttpErrorResponse {
  return new HttpErrorResponse({ error: { error: IN_USE }, status: 409, statusText: 'Conflict' });
}

describe('PipelineDqTxEditorComponent: overlapping schema uploads', () => {
  let fixture: ComponentFixture<PipelineDqTxEditorComponent>;
  let component: PipelineDqTxEditorComponent;
  let respond: () => Observable<any>;
  let emitted: DqTxValue[];

  beforeEach(async () => {
    respond = () => of({ filename: 'x.json' });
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
    spyOn(window, 'alert');
    fixture = TestBed.createComponent(PipelineDqTxEditorComponent);
    component = fixture.componentInstance;
    component.sourceType = 'json';
    component.dataQuality = { validationSchema: 'old.json' };
    component.ngOnChanges({});
    component.dqSchemaMode = 'upload';
    emitted = [];
    component.change.subscribe(v => emitted.push(v));
    fixture.detectChanges();
  });

  function selectEvent(name: string): Event {
    const file = new File(['{"type":"array"}'], name, { type: 'application/json' });
    return { target: { files: [file], value: 'C:\\fakepath\\' + name } } as unknown as Event;
  }

  function text(): string {
    return (fixture.nativeElement as HTMLElement).textContent || '';
  }

  it("a later success is not undone by an earlier request's failure", () => {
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
    expect(emitted[emitted.length - 1].dataQuality?.validationSchema).toBe('b.json');
    expect(component.dqUploadError).toBe('');
    expect(component.dqUploading).toBeFalse();
    expect(text()).toContain('Uploaded: b.json');
  });

  it("an earlier request's success does not end a later request's in-flight state", () => {
    const first = new Subject<any>();
    const second = new Subject<any>();
    const answers = [first, second];
    respond = () => answers.shift()!;

    component.onSchemaFileSelected(selectEvent('a.json'));
    component.onSchemaFileSelected(selectEvent('b.json'));
    first.next({ filename: 'a.json' });
    fixture.detectChanges();

    expect(component.dqUploading).toBeTrue();
    expect(component.dqValidationSchema).toBe('old.json');
    expect(text()).not.toContain('Uploaded');
    expect(emitted.length).toBe(0);
  });

  it('choosing a new file clears the previous refusal while the new request is in flight', () => {
    respond = () => new Observable(s => s.error(inUse()));
    component.onSchemaFileSelected(selectEvent('a.json'));
    expect(component.dqUploadError).toContain(IN_USE);

    respond = () => new Subject<any>();
    component.onSchemaFileSelected(selectEvent('c.json'));
    fixture.detectChanges();
    expect(component.dqUploadError).toBe('');
    expect(text()).not.toContain(IN_USE);
  });
});
