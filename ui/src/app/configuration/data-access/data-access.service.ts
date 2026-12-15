import { Injectable } from '@angular/core';
import { HttpClient, HttpParams } from '@angular/common/http';
import { Observable } from 'rxjs';

/** One dataset a read touched. */
export interface AccessDataset {
  datasetId?: string;
  kind?: string;
  pipelines?: string[];
  resolution: 'exact' | 'not-datris' | 'unresolved';
  table?: string;
  catalogTable?: string;
  unresolvedReason?: string;
}

/** One record of GET /api/v1/access-ledger. */
export interface AccessEntry {
  id: string;
  ts: string;
  actor: {
    type: 'user' | 'api-key' | 'assistant' | 'tap' | 'system';
    label: string;
    keyLabel?: string;
    keyId?: string | null;
    username?: string;
    role?: string;
  };
  agentSession?: string;
  reason?: string;
  incident?: string;
  route: string;
  access: string;
  accessType: string;
  pipeline?: string;
  catalog?: string;
  keyOwner?: string;
  keyTeam?: string;
  datasets: AccessDataset[];
  resolution: 'exact' | 'not-datris' | 'unresolved';
  flagged: boolean;
  unresolvedReason?: string;
  rowCount?: number;
  sqlSha256?: string;
  sqlLength?: number;
  outcome: string;
  durationMs?: number;
}

export interface AccessPage {
  enabled: boolean;
  entries: AccessEntry[];
  nextCursor?: string;
  message?: string;
}

export interface AccessFacets {
  actors?: string[];
  actorTypes?: string[];
  keyOwners?: string[];
  keyTeams?: string[];
  pipelines?: string[];
  windowDays?: number;
}

export interface AccessStatus {
  enabled: boolean;
  retentionDays?: number;
  strict?: boolean;
  dropped: number;
  unrecorded?: number;
  queueDepth: number;
  message?: string;
}

/** Filter state shared by the page and the export, under the REST parameter
 *  names. Blank means any. */
export interface AccessFilter {
  since?: string;
  until?: string;
  actor?: string;
  actorType?: string;
  keyOwner?: string;
  keyTeam?: string;
  dataset?: string;
  pipeline?: string;
  resolution?: string;
  flagged?: boolean | string;
  accessType?: string;
  outcome?: string;
}

const BASE = '/api/v1/access-ledger';

@Injectable({ providedIn: 'root' })
export class DataAccessService {
  constructor(private http: HttpClient) {}

  private params(filter: AccessFilter, extra: Record<string, string | number | undefined> = {}): HttpParams {
    let p = new HttpParams();
    const all: Record<string, unknown> = { ...filter, ...extra };
    for (const [k, v] of Object.entries(all)) {
      if (v !== undefined && v !== null && String(v).trim() !== '') p = p.set(k, String(v));
    }
    return p;
  }

  list(filter: AccessFilter, limit: number, cursor?: string): Observable<AccessPage> {
    return this.http.get<AccessPage>(BASE, { params: this.params(filter, { limit, cursor }) });
  }

  facets(): Observable<AccessFacets> {
    return this.http.get<AccessFacets>(BASE + '/facets');
  }

  status(): Observable<AccessStatus> {
    return this.http.get<AccessStatus>(BASE + '/status');
  }

  /** Fetched as a blob so the session cookie / x-api-key the interceptor adds
   *  goes with it. Not paged: the server caps it at 50,000 rows. */
  exportCsv(filter: AccessFilter): Observable<Blob> {
    return this.http.get(BASE + '/export', { params: this.params(filter), responseType: 'blob' });
  }
}
