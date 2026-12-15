/**
 * Story: Data access ledger 4 (plans/stories/access-ledger-api-mcp-ui.md),
 * review round 1, finding 3: the MCP tab playground runs list_data_access
 * as the MCP server does: GET /api/v1/access-ledger with each snake_case
 * argument as its camelCase query parameter, blanks left out.
 */
import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';

import { McpService } from './mcp.service';

describe('McpService — list_data_access playground', () => {
  let service: McpService;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting()]
    });
    service = TestBed.inject(McpService);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('sends every argument under its REST name', () => {
    const args: Record<string, any> = {
      since: '2026-12-01T00:00:00Z', until: '2026-12-08T00:00:00Z', actor: 'agent-one', actor_type: 'api-key',
      key_owner: 'ann', key_team: 'risk', dataset: 'orders', pipeline: 'orders', resolution: 'not-datris',
      flagged: 'true', access_type: 'rows', outcome: 'success', limit: 25, cursor: '65ef'
    };
    service.executeTool('list_data_access', args).subscribe();
    const req = http.expectOne(r => r.url === '/api/v1/access-ledger');
    expect(req.request.method).toBe('GET');
    const p = req.request.params;
    const want: Record<string, string> = {
      since: '2026-12-01T00:00:00Z', until: '2026-12-08T00:00:00Z', actor: 'agent-one', actorType: 'api-key',
      keyOwner: 'ann', keyTeam: 'risk', dataset: 'orders', pipeline: 'orders', resolution: 'not-datris',
      flagged: 'true', accessType: 'rows', outcome: 'success', limit: '25', cursor: '65ef'
    };
    expect(p.keys().sort()).toEqual(Object.keys(want).sort());
    for (const [k, v] of Object.entries(want)) expect(p.get(k)).withContext(k).toBe(v);
    req.flush({ enabled: true, entries: [] });
  });

  it('leaves out blank arguments and keeps flagged=false', () => {
    service.executeTool('list_data_access', { actor: '', key_team: '  ', flagged: false }).subscribe();
    const req = http.expectOne(r => r.url === '/api/v1/access-ledger');
    expect(req.request.params.keys()).toEqual(['flagged']);
    expect(req.request.params.get('flagged')).toBe('false');
    req.flush({ enabled: true, entries: [] });
  });
});
