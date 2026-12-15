import { Injectable } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable } from 'rxjs';

/** A single API-key row returned by GET /keys. Never contains the value — that
 *  is only returned at issue/rotate time and discarded server-side after the
 *  response. */
export interface KeyRow {
  label: string;
  /** Stable per-issue id (audit-log identity). Absent on keys seeded before ids existed. */
  keyId?: string;
  capabilities: string[];
  /** Stored capabilities carrying a scope the platform does not apply on
   *  them: they grant nothing (unless DATRIS_KEY_INERT_SCOPES=allow). */
  inertCapabilities?: string[];
  isLegacyFullAccess: boolean;
  revoked: boolean;
  createdAt?: string;
  createdBy?: string;
  revokedAt?: string;
  revokedBy?: string;
  /** The person the key works for (a username when user sign-in is on).
   *  A label for records only; never an access decision. */
  owner?: string;
  /** The team the key works for, free text. */
  team?: string;
}

/** Owner and team for POST /keys and PATCH /keys/{label}. On PATCH an
 *  absent field is left alone and '' clears it. */
export interface KeyOwnerTeam {
  owner?: string;
  team?: string;
}

export interface IssueKeyResponse {
  label: string;
  value: string;
  keyId?: string;
  capabilities: string[];
  createdAt: string;
  createdBy: string;
  owner?: string;
  team?: string;
}

export interface RotateKeyResponse {
  label: string;
  value: string;
  rotatedAt: string;
}

export interface CapabilityResource {
  resource: string;
  actions: string[];
  scopeKeys: string[];
}

export interface KeyTemplate {
  name: string;
  description: string;
  capabilities: string[];
}

@Injectable({ providedIn: 'root' })
export class KeysService {
  constructor(private http: HttpClient) {}

  list(): Observable<{ keys: KeyRow[] }> {
    return this.http.get<{ keys: KeyRow[] }>('/api/v1/keys');
  }

  /** `ownerTeam` fields are sent only when given: without them the body is
   *  `{label, capabilities}` as before. */
  issue(label: string, capabilities: string[], ownerTeam?: KeyOwnerTeam): Observable<IssueKeyResponse> {
    const body: { label: string; capabilities: string[]; owner?: string; team?: string } = { label, capabilities };
    if (ownerTeam?.owner !== undefined) body.owner = ownerTeam.owner;
    if (ownerTeam?.team !== undefined) body.team = ownerTeam.team;
    return this.http.post<IssueKeyResponse>('/api/v1/keys', body);
  }

  /** Set, change or clear a key's owner and team (PATCH, admin only).
   *  Answers the key's list row. */
  update(label: string, changes: KeyOwnerTeam): Observable<KeyRow> {
    return this.http.patch<KeyRow>('/api/v1/keys/' + encodeURIComponent(label), changes);
  }

  revoke(label: string): Observable<{ status: string }> {
    return this.http.delete<{ status: string }>('/api/v1/keys/' + encodeURIComponent(label));
  }

  rotate(label: string): Observable<RotateKeyResponse> {
    return this.http.post<RotateKeyResponse>('/api/v1/keys/' + encodeURIComponent(label) + '/rotate', {});
  }

  capabilities(): Observable<{ resources: CapabilityResource[] }> {
    return this.http.get<{ resources: CapabilityResource[] }>('/api/v1/keys/capabilities/catalog');
  }

  templates(): Observable<{ templates: KeyTemplate[] }> {
    return this.http.get<{ templates: KeyTemplate[] }>('/api/v1/keys/templates');
  }
}
