/**
 * Story: Data access ledger 4: read it over REST, an agent tool, a UI view and
 * CSV; incident evidence uses it (plans/stories/access-ledger-api-mcp-ui.md),
 * Part B step 6, Acceptance "UI spec": filters are sent as query parameters;
 * Export CSV calls the export route with the current filter; ledger off shows
 * how to turn it on. Plus the owner's adversarial cases: flagged and
 * unresolved rows are told apart in text (not by colour alone), and the empty
 * and error states.
 *
 * Contract pinned here (the story names the files; keep these or update
 * this spec):
 *  - `DataAccessComponent` (data-access.component.ts), selector
 *    `app-data-access`, declared in AppModule. It is found through AppModule's
 *    declarations at runtime, so this spec builds before the component exists
 *    and fails at runtime for the missing behaviour.
 *  - It reads over HttpClient (a root-provided service, data-access.service.ts):
 *    GET /api/v1/access-ledger/status on init; when `enabled`, the page
 *    GET /api/v1/access-ledger (and optionally /facets).
 *  - `filter` holds the active filters under the REST parameter names
 *    (actor, actorType, keyOwner, keyTeam, dataset, pipeline, resolution,
 *    flagged, accessType, outcome; blank = any); `reload()` re-reads page one.
 *  - A button labelled "Export CSV" downloads
 *    GET /api/v1/access-ledger/export with the same filter parameters, as a blob.
 *  - Disabled (`enabled: false`): the pane names USE_ACCESS_LEDGER.
 */
import { TestBed, ComponentFixture } from '@angular/core/testing';
import { NO_ERRORS_SCHEMA, Type } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting, TestRequest } from '@angular/common/http/testing';
import { Subject } from 'rxjs';

import { AppModule } from '../../app.module';
import { ConfigAssistantStateService } from '../../config-chat/config-assistant-state.service';

const BASE = '/api/v1/access-ledger';

/** The AppModule declaration whose selector is `app-data-access` (JIT keeps
 *  the decorator arguments on the class). */
function dataAccessComponent(): Type<any> | null {
  const mod: any = (AppModule as any).__annotations__?.[0] ?? {};
  const decls: any[] = typeof mod.declarations === 'function' ? mod.declarations() : (mod.declarations || []);
  for (const d of decls.flat()) {
    const ann: any[] = (d as any)?.__annotations__ || [];
    if (ann.some(a => a && a.selector === 'app-data-access')) return d as Type<any>;
  }
  return null;
}

const ENTRY_EXACT = {
  id: 'e1', ts: '2026-12-10T10:00:00Z',
  actor: { type: 'api-key', label: 'agent-one', keyLabel: 'agent-one' },
  keyOwner: 'ann', keyTeam: 'risk',
  route: 'POST /api/v1/query/objectstore', access: 'query:objectstore', accessType: 'rows',
  pipeline: 'sales_orders',
  datasets: [{ datasetId: 'dataset:objectstore:datris.sales_orders', kind: 'objectstore', pipelines: ['sales_orders'], resolution: 'exact' }],
  resolution: 'exact', flagged: false, rowCount: 10, outcome: 'success'
};
const ENTRY_NOT_DATRIS = {
  id: 'e2', ts: '2026-12-10T10:01:00Z',
  actor: { type: 'api-key', label: 'agent-two', keyLabel: 'agent-two' },
  route: 'POST /api/v1/query/postgres', access: 'query:postgres', accessType: 'rows',
  datasets: [{ kind: 'postgres', pipelines: [], resolution: 'not-datris', table: 'datris.public.salaries' }],
  resolution: 'not-datris', flagged: true, rowCount: 3, outcome: 'success'
};
const ENTRY_UNRESOLVED = {
  id: 'e3', ts: '2026-12-10T10:02:00Z',
  actor: { type: 'api-key', label: 'agent-three', keyLabel: 'agent-three' },
  route: 'POST /api/v1/query/postgres', access: 'query:postgres', accessType: 'rows',
  datasets: [], resolution: 'unresolved', unresolvedReason: 'parse-failed', flagged: true, outcome: 'failure'
};

describe('DataAccessComponent — the Data Access sub-tab', () => {
  let httpMock: HttpTestingController;
  let fixture: ComponentFixture<any>;
  let component: any;
  let el: HTMLElement;

  function setup(): void {
    const cls = dataAccessComponent();
    if (!cls) fail('no AppModule declaration with selector app-data-access (data-access.component.ts)');
    TestBed.configureTestingModule({
      declarations: [cls!],
      imports: [FormsModule],
      schemas: [NO_ERRORS_SCHEMA],
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: ConfigAssistantStateService, useValue: { changed$: new Subject<any>(), showMe$: new Subject<string>() } }
      ]
    });
    httpMock = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(cls!);
    component = fixture.componentInstance;
    el = fixture.nativeElement as HTMLElement;
  }

  function pageRequests(): TestRequest[] {
    return httpMock.match(r => r.method === 'GET' && r.url === BASE);
  }

  /** Init with the given status, answer facets, and answer the first page with `entries`. */
  function init(status: any, entries: any[] = []): void {
    fixture.detectChanges();
    httpMock.expectOne(r => r.url === BASE + '/status').flush(status);
    httpMock.match(r => r.url === BASE + '/facets').forEach(f =>
      f.flush({ enabled: true, actors: [], actorTypes: [], keyOwners: [], keyTeams: [], pipelines: [], windowDays: 30 }));
    if (status.enabled) {
      const reqs = pageRequests();
      expect(reqs.length).withContext('one page read after status says enabled').toBe(1);
      reqs.forEach(r => r.flush({ enabled: true, entries }));
    }
    fixture.detectChanges();
  }

  function text(): string {
    return (el.textContent || '').replace(/\s+/g, ' ');
  }

  /** The table row that names `label`, with its title / aria-label texts, lower-cased. */
  function rowText(label: string): string {
    const rows = Array.from(el.querySelectorAll('tbody tr')) as HTMLElement[];
    const tr = rows.find(r => (r.textContent || '').includes(label));
    expect(tr).withContext('a row for ' + label).toBeTruthy();
    const nodes = [tr!, ...Array.from(tr!.querySelectorAll('*'))] as HTMLElement[];
    const attrs = nodes.map(n => (n.getAttribute('title') || '') + ' ' + (n.getAttribute('aria-label') || ''));
    return ((tr!.textContent || '') + ' ' + attrs.join(' ')).replace(/\s+/g, ' ').toLowerCase();
  }

  const FILTER = {
    actor: 'agent-one',
    actorType: 'api-key',
    keyOwner: 'ann',
    keyTeam: 'risk',
    dataset: 'sales_orders',
    pipeline: 'sales_orders',
    resolution: 'not-datris',
    flagged: true,
    accessType: 'rows',
    outcome: 'success'
  };

  it('filters are sent as query parameters', () => {
    setup();
    init({ enabled: true, dropped: 0, queueDepth: 0 }, [ENTRY_EXACT]);

    component.filter = { ...FILTER };
    component.reload();
    const reqs = pageRequests();
    expect(reqs.length).toBe(1);
    const p = reqs[0].request.params;
    for (const [k, v] of Object.entries(FILTER)) {
      expect(p.get(k)).withContext(k).toBe(String(v));
    }
    reqs[0].flush({ enabled: true, entries: [] });

    // blank filters are not sent
    component.filter = { actor: '', keyTeam: '  ', dataset: 'docs' };
    component.reload();
    const again = pageRequests();
    expect(again.length).toBe(1);
    expect(again[0].request.params.has('actor')).toBeFalse();
    expect(again[0].request.params.has('keyTeam')).toBeFalse();
    expect(again[0].request.params.get('dataset')).toBe('docs');
    again[0].flush({ enabled: true, entries: [] });
  });

  it('Export CSV calls the export route with the current filter', () => {
    setup();
    init({ enabled: true, dropped: 0, queueDepth: 0 }, [ENTRY_EXACT]);
    spyOn(URL, 'createObjectURL').and.returnValue('blob:test');
    spyOn(URL, 'revokeObjectURL');
    spyOn(HTMLAnchorElement.prototype, 'click');

    component.filter = { ...FILTER };
    fixture.detectChanges();
    const button = (Array.from(el.querySelectorAll('button')) as HTMLButtonElement[]).find(b => /export csv/i.test(b.textContent || ''));
    expect(button).withContext('an Export CSV button').toBeTruthy();
    button!.click();

    const reqs = httpMock.match(r => r.method === 'GET' && r.url === BASE + '/export');
    expect(reqs.length).withContext('one export read').toBe(1);
    const req = reqs[0];
    expect(req.request.responseType).toBe('blob');
    for (const [k, v] of Object.entries(FILTER)) {
      expect(req.request.params.get(k)).withContext(k).toBe(String(v));
    }
    expect(req.request.params.has('limit')).withContext('the export is not paged').toBeFalse();
    expect(req.request.params.has('cursor')).toBeFalse();
    req.flush(new Blob(['ts,actorType\n'], { type: 'text/csv' }));
    pageRequests().forEach(r => r.flush({ enabled: true, entries: [] }));
  });

  it('ledger off shows how to turn it on, and reads no page', () => {
    setup();
    init({ enabled: false, dropped: 0, queueDepth: 0 });
    expect(text()).toContain('USE_ACCESS_LEDGER');
    expect(pageRequests().length).toBe(0);
    expect(httpMock.match(r => r.url === BASE + '/export').length).toBe(0);
  });

  it('flagged and unresolved rows say so in text, not by colour alone', () => {
    setup();
    init({ enabled: true, dropped: 0, queueDepth: 0 }, [ENTRY_UNRESOLVED, ENTRY_NOT_DATRIS, ENTRY_EXACT]);
    const notDatris = rowText('agent-two');
    const unresolved = rowText('agent-three');
    const exact = rowText('agent-one');
    expect(notDatris).toMatch(/not-datris|not datris|flagged/);
    expect(unresolved).toMatch(/unresolved/);
    expect(exact).not.toMatch(/not-datris|not datris|unresolved|flagged/);
  });

  it('shows an empty state when nothing matches', () => {
    setup();
    init({ enabled: true, dropped: 0, queueDepth: 0 }, []);
    expect(text()).toMatch(/no (reads|records|entries|data access)/i);
  });

  it('shows the server error when the page cannot be read', () => {
    setup();
    fixture.detectChanges();
    httpMock.expectOne(r => r.url === BASE + '/status').flush({ enabled: true, dropped: 0, queueDepth: 0 });
    httpMock.match(r => r.url === BASE + '/facets').forEach(f => f.flush({}));
    const reqs = pageRequests();
    expect(reqs.length).toBe(1);
    reqs.forEach(r => r.flush({ error: 'ledger store unreachable' }, { status: 500, statusText: 'Server Error' }));
    fixture.detectChanges();
    expect(text()).toContain('ledger store unreachable');
  });
});
