import { Injectable } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable } from 'rxjs';

@Injectable({
  providedIn: 'root'
})
export class TapService {
  constructor(private http: HttpClient) { }

  getTaps(): Observable<any[]> {
    return this.http.get<any[]>('/api/v1/taps');
  }

  getTap(name: string): Observable<any> {
    return this.http.get<any>('/api/v1/tap?name=' + encodeURIComponent(name));
  }

  createOrUpdateTap(config: any): Observable<any> {
    return this.http.post<any>('/api/v1/tap', config);
  }

  deleteTap(name: string): Observable<any> {
    return this.http.delete<any>('/api/v1/tap?name=' + encodeURIComponent(name));
  }

  generateCron(description: string): Observable<any> {
    return this.http.post<any>('/api/v1/tap/cron', { description });
  }

  brainstorm(messages: Array<{role: string, content: string}>, currentDescription: string, tapType?: string): Observable<any> {
    return this.http.post<any>('/api/v1/tap/brainstorm', { messages, currentDescription, tapType: tapType || 'structured' });
  }

  /** `catalog`: the catalog the tap will be saved in; the server judges the
   *  secret there (null: the catalog a save would assign). */
  generateScript(description: string, tapName: string, oldScriptPath?: string, secretName?: string, tapType?: string, catalog?: string): Observable<any> {
    return this.http.post<any>('/api/v1/tap/generate', { description, tapName, oldScriptPath: oldScriptPath || null, secretName: secretName || null, tapType: tapType || 'structured', catalog: catalog || null });
  }

  /** Live phase of an in-flight generateScript call for this tap — polled
   *  while the blocking generate request runs, so the wait shows real
   *  progress ({active, phase, attempt, elapsedSeconds, phaseElapsedSeconds,
   *  provider, model} — provider/model are the CodeGen config generating the
   *  script; older servers omit them). */
  generateStatus(tapName: string): Observable<any> {
    return this.http.get<any>('/api/v1/tap/generate/status', { params: { tap: tapName } });
  }

  storeScript(tapName: string, script: string, oldScriptPath?: string, storage?: string, baseCommitSha?: string): Observable<any> {
    return this.http.post<any>('/api/v1/tap/script', {
      tapName, script,
      oldScriptPath: oldScriptPath || null,
      storage: storage || null,
      baseCommitSha: baseCommitSha || null
    });
  }

  /** Take over a stored tap's script: store its current script again with
   *  `takeOverScript`, which writes a tap version naming the caller as the
   *  tap's last script editor. An explicit action only (the Change owner
   *  dialog); never sent by an ordinary save. */
  takeOverScript(tapName: string, script: string): Observable<any> {
    return this.http.post<any>('/api/v1/tap/script', { tapName, script, takeOverScript: true });
  }

  testTap(config: any): Observable<any> {
    const url = config.testLimit
      ? '/api/v1/tap/test?testLimit=' + encodeURIComponent(config.testLimit)
      : '/api/v1/tap/test';
    return this.http.post<any>(url, config);
  }

  /** `testLimit` (mode=test only) asks for a larger preview; omitted, the
   *  body is unchanged and the server previews its default row count. */
  runTap(name: string, mode: 'run' | 'test' = 'test', testLimit?: number): Observable<any> {
    const body: any = { name, mode };
    if (testLimit !== undefined && testLimit !== null) body.testLimit = testLimit;
    return this.http.post<any>('/api/v1/tap/run', body);
  }

  fixScript(tapName: string, script: string, diagnosis: string, logs: string, error: string, oldScriptPath?: string, priorIterations?: any[]): Observable<any> {
    return this.http.post<any>('/api/v1/tap/fix', { tapName, script, diagnosis, logs, error, oldScriptPath: oldScriptPath || null, priorIterations: JSON.stringify(priorIterations || []) });
  }

  optimizeScript(tapName: string, script: string, recordCount: number, durationMs: number, logs: string, oldScriptPath?: string, priorIterations?: any[]): Observable<any> {
    return this.http.post<any>('/api/v1/tap/optimize', { tapName, script, recordCount, durationMs, logs, oldScriptPath: oldScriptPath || null, priorIterations: JSON.stringify(priorIterations || []) });
  }

  reviewScript(tapName: string, script: string, recordCount: number, durationMs: number, logs: string, oldScriptPath?: string, priorIterations?: any[]): Observable<any> {
    return this.http.post<any>('/api/v1/tap/review', { tapName, script, recordCount, durationMs, logs, oldScriptPath: oldScriptPath || null, priorIterations: JSON.stringify(priorIterations || []) });
  }

  getTapLogs(name: string): Observable<any[]> {
    return this.http.get<any[]>('/api/v1/tap/logs?name=' + encodeURIComponent(name));
  }

  // All-taps time-range query for the Ops activity dashboard. Server-side
  // indexed scan on the created_at field, capped to `limit` rows.
  getAllTapLogsSince(sinceEpochMs: number, limit: number = 2000): Observable<any[]> {
    const url = '/api/v1/tap/logs/all?since=' + sinceEpochMs + '&limit=' + limit;
    return this.http.get<any[]>(url);
  }

  getTapLedger(name: string): Observable<any[]> {
    return this.http.get<any[]>('/api/v1/tap/ledger?name=' + encodeURIComponent(name));
  }

  deleteLedgerEntry(name: string, uri: string): Observable<any> {
    return this.http.delete<any>('/api/v1/tap/ledger?name=' + encodeURIComponent(name) + '&uri=' + encodeURIComponent(uri));
  }

  clearLedger(name: string): Observable<any> {
    return this.http.delete<any>('/api/v1/tap/ledger?name=' + encodeURIComponent(name));
  }

  // --- Incremental-sync state (bookmarks) -----------------------------------
  getTapState(name: string): Observable<any> {
    return this.http.get<any>('/api/v1/tap/state?name=' + encodeURIComponent(name));
  }

  resetTapState(name: string): Observable<any> {
    return this.http.delete<any>('/api/v1/tap/state?name=' + encodeURIComponent(name));
  }

  getPipelines(): Observable<any[]> {
    return this.http.get<any[]>('/api/v1/pipelines');
  }

  getAvailableVectorStores(): Observable<string[]> {
    return this.http.get<string[]>('/api/v1/vector-stores/available');
  }

  // --- Definition version history -------------------------------------------
  getTapVersions(name: string): Observable<any[]> {
    return this.http.get<any[]>('/api/v1/tap/versions?name=' + encodeURIComponent(name));
  }

  getTapVersion(name: string, version: number): Observable<any> {
    return this.http.get<any>('/api/v1/tap/version?name=' + encodeURIComponent(name) + '&version=' + version);
  }

  diffTapVersions(name: string, version: number, against: number): Observable<any> {
    return this.http.get<any>('/api/v1/tap/version/diff?name=' + encodeURIComponent(name) +
      '&version=' + version + '&against=' + against);
  }

  restoreTapVersion(name: string, version: number): Observable<any> {
    return this.http.post<any>('/api/v1/tap/version/restore?name=' + encodeURIComponent(name) +
      '&version=' + version, {});
  }

  /** Hand a tap to another user or API key (administrators only; the server
   *  decides). Exactly one of `user` and `key` is sent. The 200 body is
   *  `{name, owner, previousOwner, changed, warnings}`. */
  changeTapOwner(name: string, owner: { user?: string, key?: string }): Observable<any> {
    const body: any = { name };
    if (owner.user) body.user = owner.user;
    else if (owner.key) body.key = owner.key;
    return this.http.post<any>('/api/v1/tap/owner', body);
  }
}
