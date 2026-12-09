/**
 * Review follow-up: after a run that followed a rename of the tap's target,
 * the run page names the pipeline the rows were loaded into (the run
 * response's `targetPipeline`), not the tap's target as read when the page
 * opened. Before a run answers, and when the answer names none, the tap's
 * target is shown.
 */
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, provideRouter } from '@angular/router';
import { of } from 'rxjs';

import { TapRunComponent } from './tap-run.component';
import { TapService } from '../tap.service';

describe('TapRunComponent — the pipeline the run loaded into', () => {
  let fixture: ComponentFixture<TapRunComponent>;
  let component: TapRunComponent;
  let runAnswer: any;

  beforeEach(async () => {
    runAnswer = {};
    const tapSvc = {
      getTap: () => of({ name: 't1', description: 'd', targetPipeline: 'orders' }),
      runTap: () => of(runAnswer)
    };
    await TestBed.configureTestingModule({
      declarations: [TapRunComponent],
      imports: [FormsModule],
      schemas: [CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA],
      providers: [
        provideRouter([]),
        { provide: ActivatedRoute, useValue: { snapshot: { paramMap: { get: () => 't1' } } } },
        { provide: TapService, useValue: tapSvc }
      ]
    }).compileComponents();
    fixture = TestBed.createComponent(TapRunComponent);
    component = fixture.componentInstance;
    fixture.detectChanges();
  });

  function sentToText(): string {
    const el = (fixture.nativeElement as HTMLElement).querySelector('.sent-to');
    return el ? (el.textContent || '').trim() : '';
  }

  it('shows the renamed pipeline the run answered, not the target read when the page opened', () => {
    runAnswer = { status: 'success', recordCount: 3, persisted: true, targetPipeline: 'orders_v2' };
    component.mode = 'run';
    component.runTap();
    fixture.detectChanges();
    expect(sentToText()).toBe('sent to pipeline: orders_v2');
    expect(component.targetPipeline).toBe('orders');
  });

  it("falls back to the tap's target before a run answers and when the answer names none", () => {
    expect(component.sentTo).toBe('orders');
    runAnswer = { status: 'success', recordCount: 3, persisted: true };
    component.mode = 'run';
    component.runTap();
    fixture.detectChanges();
    expect(sentToText()).toBe('sent to pipeline: orders');
  });

  it('a second run starts from the tap target again', () => {
    runAnswer = { status: 'success', recordCount: 3, persisted: true, targetPipeline: 'orders_v2' };
    component.runTap();
    expect(component.sentTo).toBe('orders_v2');
    // The second answer names no pipeline: the first run's answer must not linger.
    runAnswer = { status: 'success', recordCount: 1, persisted: true };
    component.runTap();
    fixture.detectChanges();
    expect(component.sentTo).toBe('orders');
    expect(sentToText()).toBe('sent to pipeline: orders');
  });
});
