/**
 * Destination types dialog, ineligible answers.
 *
 * Story: Destination types: applying types to a pipeline that also writes an
 * object store is refused with a reason
 * (plans/stories/dest-types-apply-with-object-store.md). GET
 * /pipeline/dest-types answers `eligible: false` with reason
 * `shared-with-object-store` for a pipeline that writes a database table and
 * an object store. The dialog shows the server's message and offers no type
 * grid and no Apply button.
 */
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { FormsModule } from '@angular/forms';
import { of } from 'rxjs';

import { DestTypesDialogComponent } from './dest-types-dialog.component';
import { PipelineService } from '../pipeline.service';
import { AuthService } from '../auth.service';

const SHARED_MESSAGE =
  'This pipeline also writes an object store, whose files cannot be retyped in place. ' +
  "Destination types can be applied only when the database table is the pipeline's one typed destination.";

describe('DestTypesDialogComponent', () => {
  let fixture: ComponentFixture<DestTypesDialogComponent>;

  function render(proposal: any): HTMLElement {
    TestBed.configureTestingModule({
      declarations: [DestTypesDialogComponent],
      imports: [FormsModule],
      providers: [
        { provide: PipelineService, useValue: { getDestTypes: () => of(proposal), applyDestTypes: () => of({}) } },
        { provide: AuthService, useValue: { canWrite: () => true } }
      ]
    });
    fixture = TestBed.createComponent(DestTypesDialogComponent);
    fixture.componentInstance.pipeline = 'dt_two';
    fixture.detectChanges();
    return fixture.nativeElement as HTMLElement;
  }

  it('the shared-with-object-store reason shows its message and no type grid', () => {
    const el = render({
      pipeline: 'dt_two',
      eligible: false,
      reason: 'shared-with-object-store',
      message: SHARED_MESSAGE,
      fields: null,
      sampleRowCount: 0
    });
    const box = el.querySelector('.ineligible-box');
    expect(box).withContext('ineligible box').not.toBeNull();
    expect((box!.textContent || '').replace(/\s+/g, ' ')).toContain(SHARED_MESSAGE);
    expect(el.querySelector('.types-table')).withContext('type grid').toBeNull();
    expect(el.querySelector('select.type-select')).withContext('type selects').toBeNull();
    expect(el.querySelector('.modal-footer .primary-btn')).withContext('Apply button').toBeNull();
  });
});
