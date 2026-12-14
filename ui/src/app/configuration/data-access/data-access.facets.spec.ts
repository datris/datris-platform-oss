/**
 * Story: Data access ledger 4 (plans/stories/access-ledger-api-mcp-ui.md),
 * review round 1, finding 4: when /facets cannot be read, the caller type,
 * caller, key owner, key team and pipeline filters stay usable as free text;
 * typing into one re-reads page one with that parameter.
 */
import { TestBed, ComponentFixture, fakeAsync, tick } from '@angular/core/testing';
import { NO_ERRORS_SCHEMA } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';

import { DataAccessComponent, truncatedMarker } from './data-access.component';

const BASE = '/api/v1/access-ledger';

describe('DataAccessComponent — filters without facets', () => {
  let http: HttpTestingController;
  let fixture: ComponentFixture<DataAccessComponent>;
  let el: HTMLElement;

  beforeEach(() => {
    TestBed.configureTestingModule({
      declarations: [DataAccessComponent],
      imports: [FormsModule],
      schemas: [NO_ERRORS_SCHEMA],
      providers: [provideHttpClient(), provideHttpClientTesting()]
    });
    http = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(DataAccessComponent);
    el = fixture.nativeElement as HTMLElement;
  });

  it('keeps five free-text filters when facets fail, and a typed value is sent', fakeAsync(() => {
    fixture.detectChanges();
    http.expectOne(BASE + '/status').flush({ enabled: true, dropped: 0, queueDepth: 0 });
    http.expectOne(BASE + '/facets').flush({ error: 'slow' }, { status: 503, statusText: 'Unavailable' });
    http.match(r => r.url === BASE).forEach(r => r.flush({ enabled: true, entries: [] }));
    fixture.detectChanges();
    tick();
    fixture.detectChanges();

    for (const name of ['actorType', 'actor', 'keyOwner', 'keyTeam', 'pipeline']) {
      const input = el.querySelector(`input[name="${name}"]`) as HTMLInputElement;
      expect(input).withContext(name + ' is a text input').toBeTruthy();
      expect(input.type).toBe('text');
      expect(input.getAttribute('aria-label')).withContext(name).toBeTruthy();
    }

    const team = el.querySelector('input[name="keyTeam"]') as HTMLInputElement;
    team.value = 'risk';
    team.dispatchEvent(new Event('input'));
    tick(400);
    const reqs = http.match(r => r.url === BASE);
    expect(reqs.length).toBe(1);
    expect(reqs[0].request.params.get('keyTeam')).toBe('risk');
    reqs[0].flush({ enabled: true, entries: [] });
  }));

  it('says beside the button when the downloaded export was cut short', async () => {
    fixture.detectChanges();
    http.expectOne(BASE + '/status').flush({ enabled: true, dropped: 0, queueDepth: 0 });
    http.match(r => r.url === BASE + '/facets').forEach(f => f.flush({}));
    http.match(r => r.url === BASE).forEach(r => r.flush({ enabled: true, entries: [] }));
    spyOn(URL, 'createObjectURL').and.returnValue('blob:test');
    spyOn(URL, 'revokeObjectURL');
    spyOn(HTMLAnchorElement.prototype, 'click');
    fixture.componentInstance.exportCsv();
    http.expectOne(r => r.url === BASE + '/export').flush(
      new Blob(['ts,actorType\nx,y\n# truncated: more records match than the 50,000-row export limit; narrow the filter\n'], { type: 'text/csv' }));
    await new Promise(r => setTimeout(r, 50));
    fixture.detectChanges();
    expect(fixture.componentInstance.exportNotice).toContain('50,000-row export limit');
    expect(el.textContent || '').toContain('cut short');
  });

  // Review round 2, finding 1: only the server's own last line counts.
  it('does not take a "# truncated:" phrase inside a data cell for the marker', () => {
    const header = 'ts,actorType,actor,keyOwner,keyTeam,onBehalfOf,agentSession,reason,route\n';
    // In an unquoted cell, mid-line.
    expect(truncatedMarker(header + '2026-12-01T00:00:00Z,agent,a,,,,,x # truncated: nothing else matched,/api/v1/query,success\n')).toBeNull();
    // A quoted cell holding a line break, then the phrase, at the very end of the file:
    // the cell's closing quote and the outcome cell follow on the same last line.
    expect(truncatedMarker(header + '2026-12-01T00:00:00Z,agent,a,,,,,"x\n# truncated: nothing else matched",/api/v1/query,success\n')).toBeNull();
    expect(truncatedMarker(header + '2026-12-01T00:00:00Z,agent,a,,,,,"x\n# truncated: nothing else matched"\n')).toBeNull();
    // A slice that may start mid-line: a line start inside the slice is required.
    expect(truncatedMarker('# truncated: z,/api/v1/query,success\n', false)).toBeNull();
    // The server's marker is recognised.
    expect(truncatedMarker(header + 'x,y\n# truncated: more records match than the 50,000-row export limit; narrow the filter\n'))
      .toBe('more records match than the 50,000-row export limit; narrow the filter');
    expect(truncatedMarker('tail of a row\n# truncated: the export stopped early\n', false)).toBe('the export stopped early');
  });

  it('a complete export whose last cell holds the phrase shows no notice', async () => {
    fixture.detectChanges();
    http.expectOne(BASE + '/status').flush({ enabled: true, dropped: 0, queueDepth: 0 });
    http.match(r => r.url === BASE + '/facets').forEach(f => f.flush({}));
    http.match(r => r.url === BASE).forEach(r => r.flush({ enabled: true, entries: [] }));
    spyOn(URL, 'createObjectURL').and.returnValue('blob:test');
    spyOn(URL, 'revokeObjectURL');
    spyOn(HTMLAnchorElement.prototype, 'click');
    fixture.componentInstance.exportCsv();
    http.expectOne(r => r.url === BASE + '/export').flush(
      new Blob(['ts,reason,outcome\nx,"a\n# truncated: nothing else matched",success\n'], { type: 'text/csv' }));
    await new Promise(r => setTimeout(r, 50));
    fixture.detectChanges();
    expect(fixture.componentInstance.exportNotice).toBe('');
    expect(el.textContent || '').not.toContain('cut short');
  });
});
