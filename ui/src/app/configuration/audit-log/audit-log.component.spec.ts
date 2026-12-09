/**
 * Story: Audit rows of an approved request say who asked, who approved and
 * whose access ran (plans/stories/approval-replay-audit-actor.md),
 * Acceptance bullet "UI" and owner Decision 5: the detail pane of an
 * approved action shows three lines (Requested by, Approved by, Ran with the
 * access of), the actor tooltip shows the same three, and the list marks the
 * row as an approved request. A row without `approval` renders as before.
 *
 * The entries are given the story's row shape
 * (`approval: {id, requestedBy: {type, label, keyLabel?, keyId?, username?},
 * approvedBy?, ranAs?, access?}`); they are cast so this spec compiles
 * before the `AuditEntry` type gains the field.
 */
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { NO_ERRORS_SCHEMA } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { of, Subject } from 'rxjs';

import { AuditLogComponent } from './audit-log.component';
import { AuditEntry, AuditLogService } from './audit-log.service';
import { ConfigAssistantStateService } from '../../config-chat/config-assistant-state.service';

describe('AuditLogComponent — approved request rows', () => {
  let fixture: ComponentFixture<AuditLogComponent>;
  let component: AuditLogComponent;
  let el: HTMLElement;

  const plain: AuditEntry = {
    id: 'a1',
    ts: '2026-12-02T10:00:00Z',
    actor: { type: 'api-key', label: 'sales-deleter', keyLabel: 'sales-deleter', keyId: 'k_sales', legacyFullAccess: false },
    category: 'pipeline',
    action: 'update',
    resource: { type: 'pipeline', name: 'sales_orders' },
    outcome: 'success',
    httpStatus: 200
  };

  const approved: AuditEntry = {
    id: 'a2',
    ts: '2026-12-03T10:05:01Z',
    actor: { type: 'user', label: 'session:ed', keyId: null, username: 'ed', role: 'editor', legacyFullAccess: false },
    category: 'pipeline',
    action: 'delete',
    resource: { type: 'pipeline', name: 'sales_orders' },
    outcome: 'success',
    httpStatus: 200,
    metadata: { approvalId: 'pa_1', originalActor: 'sales-deleter', originalActorType: 'api-key', approvedBy: 'ed' },
    approval: {
      id: 'pa_1',
      requestedBy: { type: 'api-key', label: 'sales-deleter', keyLabel: 'sales-deleter', keyId: 'k_sales' },
      approvedBy: 'ed',
      ranAs: 'sales-deleter',
      access: 'requester'
    }
  } as any;

  const heldChat: AuditEntry = {
    id: 'a3',
    ts: '2026-12-04T10:00:00Z',
    actor: { type: 'user', label: 'session:olga', keyId: null, username: 'olga', role: 'editor', legacyFullAccess: false },
    category: 'pipeline',
    action: 'delete',
    resource: { type: 'pipeline', name: 'sales_orders' },
    outcome: 'success',
    httpStatus: 200,
    approval: {
      id: 'pa_2',
      requestedBy: { type: 'assistant', label: 'session:vic', keyLabel: 'ui', username: 'vic' },
      approvedBy: 'olga',
      ranAs: 'session:olga',
      access: 'approver-held-to-requester'
    }
  } as any;

  const queued: AuditEntry = {
    id: 'a4',
    ts: '2026-12-03T10:00:00Z',
    actor: { type: 'api-key', label: 'sales-deleter', keyLabel: 'sales-deleter', keyId: 'k_sales', legacyFullAccess: false },
    category: 'policy',
    action: 'queued',
    resource: { type: 'pipeline' },
    outcome: 'success',
    httpStatus: 202,
    approval: { id: 'pa_3', requestedBy: { type: 'api-key', label: 'sales-deleter', keyLabel: 'sales-deleter', keyId: 'k_sales' } }
  };

  const rejected: AuditEntry = {
    id: 'a5',
    ts: '2026-12-03T10:06:00Z',
    actor: { type: 'user', label: 'session:root', keyId: null, username: 'root', role: 'admin', legacyFullAccess: true },
    category: 'approval',
    action: 'reject',
    resource: { type: 'approval', name: 'pa_3' },
    outcome: 'success',
    httpStatus: 200,
    approval: { id: 'pa_3', requestedBy: { type: 'api-key', label: 'sales-deleter', keyLabel: 'sales-deleter', keyId: 'k_sales' } }
  };

  beforeEach(async () => {
    const svc = {
      status: () => of({ enabled: true, dropped: 0, queueDepth: 0 }),
      facets: () => of({ categories: [], actions: [], actors: [], actorTypes: [], windowDays: 30 }),
      list: () => of({ entries: [plain, approved, heldChat, queued, rejected], enabled: true }),
      exportCsv: () => of(new Blob())
    };
    await TestBed.configureTestingModule({
      declarations: [AuditLogComponent],
      imports: [FormsModule],
      schemas: [NO_ERRORS_SCHEMA],
      providers: [
        { provide: AuditLogService, useValue: svc },
        { provide: ConfigAssistantStateService, useValue: { changed$: new Subject<void>() } }
      ]
    }).compileComponents();

    fixture = TestBed.createComponent(AuditLogComponent);
    component = fixture.componentInstance;
    el = fixture.nativeElement as HTMLElement;
    fixture.detectChanges();
  });

  /** Whitespace-collapsed text of the detail pane, without the raw JSON block. */
  function detailText(e: AuditEntry): string {
    component.selected = e;
    fixture.detectChanges();
    const aside = el.querySelector('aside.detail') as HTMLElement | null;
    expect(aside).withContext('the detail pane is open').not.toBeNull();
    const copy = aside!.cloneNode(true) as HTMLElement;
    copy.querySelectorAll('pre').forEach(p => p.remove());
    return (copy.textContent || '').replace(/\s+/g, ' ').trim();
  }

  /** The list row of an entry: its text plus every title attribute in it, lower-cased. */
  function rowText(e: AuditEntry): string {
    const rows = Array.from(el.querySelectorAll('table.audit-table tbody tr')) as HTMLElement[];
    const idx = component.entries.findIndex(x => x.id === e.id);
    expect(idx).toBeGreaterThanOrEqual(0);
    const tr = rows[idx];
    const titles = [tr, ...Array.from(tr.querySelectorAll('*'))].map(n => (n as HTMLElement).getAttribute('title') || '');
    return ((tr.textContent || '') + ' ' + titles.join(' ')).replace(/\s+/g, ' ').toLowerCase();
  }

  it('the detail pane of an approved action shows Requested by, Approved by and Ran with the access of', () => {
    const text = detailText(approved);
    expect(text).toMatch(/Requested by:?\s*sales-deleter/);
    expect(text).toMatch(/Approved by:?\s*ed\b/);
    expect(text).toMatch(/Ran with the access of:?\s*sales-deleter/);
  });

  it('a chat approved by a restricted user: Ran with the access of names the approver', () => {
    const text = detailText(heldChat);
    expect(text).toMatch(/Requested by:?\s*(session:)?vic/);
    expect(text).toMatch(/Approved by:?\s*olga\b/);
    expect(text).toMatch(/Ran with the access of:?\s*(session:)?olga/);
  });

  it('the actor tooltip of an approved action carries the same three lines', () => {
    const title = component.actorTitle(approved);
    expect(title).toMatch(/Requested by:?\s*sales-deleter/);
    expect(title).toMatch(/Approved by:?\s*ed\b/);
    expect(title).toMatch(/Ran with the access of:?\s*sales-deleter/);
    // the actor lines are still first, unchanged
    expect(title.startsWith('type: user\nlabel: session:ed')).withContext(title).toBeTrue();
  });

  it('the list marks an approved request row, and only that row', () => {
    expect(rowText(approved)).toContain('approved request');
    expect(rowText(plain)).not.toContain('approved request');
    expect(rowText(plain)).not.toContain('approval request');
  });

  it('a queued row and a rejected row are marked "approval request", not "approved request"', () => {
    expect(rowText(queued)).toContain('approval request');
    expect(rowText(queued)).not.toContain('approved request');
    expect(rowText(rejected)).toContain('approval request');
    expect(rowText(rejected)).not.toContain('approved request');
  });

  it('passes today and after: a row without approval keeps its tooltip exactly', () => {
    expect(component.actorTitle(plain)).toBe('type: api-key\nlabel: sales-deleter\nkey: sales-deleter\nkeyId: k_sales');
  });

  it('passes today and after: a row without approval has no approval lines in its detail pane', () => {
    const text = detailText(plain);
    expect(text).not.toContain('Requested by');
    expect(text).not.toContain('Approved by');
    expect(text).not.toContain('Ran with the access of');
    expect(text).toContain('Actor');
    expect(text).toContain('sales-deleter');
  });

  it('passes today and after: the actor cell of an approved action still names the approver', () => {
    expect(component.actorDisplay(approved)).toBe('ed');
  });
});
