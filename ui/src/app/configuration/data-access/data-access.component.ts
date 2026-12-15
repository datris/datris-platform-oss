import { Component, OnDestroy, OnInit } from '@angular/core';
import { Subject, Subscription } from 'rxjs';
import { debounceTime } from 'rxjs/operators';
import { AccessEntry, AccessFacets, AccessFilter, AccessStatus, DataAccessService } from './data-access.service';

type Range = '1h' | '24h' | '7d' | '30d' | 'custom';

/** Admin-only Data Access sub-tab inside Configuration: the data access
 *  ledger, who read which data. Read-only; records are removed only by the
 *  retention setting. Reading this view is not itself recorded; the CSV
 *  export is, in the audit log. */
@Component({
    selector: 'app-data-access',
    templateUrl: './data-access.component.html',
    styleUrl: './data-access.component.css',
    standalone: false
})
export class DataAccessComponent implements OnInit, OnDestroy {
  status: AccessStatus | null = null;
  facets: AccessFacets | null = null;
  entries: AccessEntry[] = [];
  nextCursor?: string;
  loading = false;
  loadingMore = false;
  exporting = false;
  error = '';
  /** Set when the last export ended with the server's `# truncated` marker line. */
  exportNotice = '';

  range: Range = '24h';
  customSince = '';
  customUntil = '';

  filter: AccessFilter = {};
  readonly pageSize = 100;

  selected: AccessEntry | null = null;

  private textInput$ = new Subject<void>();
  private sub: Subscription = this.textInput$.pipe(debounceTime(300)).subscribe(() => this.reload());

  constructor(private svc: DataAccessService) {}

  ngOnInit(): void {
    this.svc.status().subscribe({
      next: (s) => {
        this.status = s;
        if (s.enabled) {
          this.svc.facets().subscribe({ next: (f) => (this.facets = f), error: () => { this.facets = null; /* the filters stay free text, with no suggestions */ } });
          this.reload();
        }
      },
      error: (err) => { this.error = this.errorText(err, 'Failed to read the data access ledger status'); }
    });
  }

  ngOnDestroy(): void {
    this.sub.unsubscribe();
  }

  get enabled(): boolean {
    return !!this.status?.enabled;
  }

  // ------- filters -------

  private effectiveFilter(): AccessFilter {
    const f: AccessFilter = { ...this.filter };
    const hours: Record<string, number> = { '1h': 1, '24h': 24, '7d': 24 * 7, '30d': 24 * 30 };
    if (this.range === 'custom') {
      f.since = this.customSince ? new Date(this.customSince).toISOString() : undefined;
      f.until = this.customUntil ? new Date(this.customUntil).toISOString() : undefined;
    } else {
      f.since = new Date(Date.now() - hours[this.range] * 3600 * 1000).toISOString();
      f.until = undefined;
    }
    return f;
  }

  onTextInput(): void {
    this.textInput$.next();
  }

  setRange(r: Range): void {
    this.range = r;
    if (r !== 'custom') this.reload();
  }

  clearFilters(): void {
    this.filter = {};
    this.range = '24h';
    this.customSince = '';
    this.customUntil = '';
    this.reload();
  }

  get hasFilters(): boolean {
    return Object.values(this.filter).some(v => v !== undefined && v !== null && String(v).trim() !== '') || this.range !== '24h';
  }

  // ------- data -------

  reload(): void {
    if (!this.enabled) return;
    this.loading = true;
    this.error = '';
    this.selected = null;
    this.svc.list(this.effectiveFilter(), this.pageSize).subscribe({
      next: (page) => {
        this.entries = page.entries || [];
        this.nextCursor = page.nextCursor;
        this.loading = false;
      },
      error: (err) => {
        this.entries = [];
        this.nextCursor = undefined;
        this.error = this.errorText(err, 'Failed to load the data access ledger');
        this.loading = false;
      }
    });
  }

  loadMore(): void {
    if (!this.nextCursor || this.loadingMore) return;
    this.loadingMore = true;
    this.svc.list(this.effectiveFilter(), this.pageSize, this.nextCursor).subscribe({
      next: (page) => {
        this.entries = this.entries.concat(page.entries || []);
        this.nextCursor = page.nextCursor;
        this.loadingMore = false;
      },
      error: (err) => {
        this.error = this.errorText(err, 'Failed to load more');
        this.loadingMore = false;
      }
    });
  }

  select(e: AccessEntry): void {
    this.selected = this.selected?.id === e.id ? null : e;
  }

  exportCsv(): void {
    this.exporting = true;
    this.error = '';
    this.exportNotice = '';
    this.svc.exportCsv(this.effectiveFilter()).subscribe({
      next: (blob) => {
        this.checkTruncated(blob);
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = 'datris-access-ledger.csv';
        a.click();
        setTimeout(() => URL.revokeObjectURL(url), 1000);
        this.exporting = false;
      },
      error: (err) => {
        this.error = this.errorText(err, 'Export failed');
        this.exporting = false;
      }
    });
  }

  /** The server ends a cut-short export with a `# truncated: ...` line; look at the
   *  file's tail only (cheap) and say so beside the button.
   *  Only the last line counts, and only when it holds no double quote: the server's
   *  marker never does, while a data cell holding a line break is always quoted, so
   *  a `# truncated:` line from inside a cell is followed by that cell's closing quote
   *  on the same, last line (the row then ends with its outcome cell). */
  private checkTruncated(blob: Blob): void {
    if (!blob || typeof blob.slice !== 'function') return;
    const start = Math.max(0, blob.size - 512);
    const tail = blob.slice(start);
    if (typeof (tail as any).text !== 'function') return;
    (tail as any).text().then((t: string) => {
      const m = truncatedMarker(t, start === 0);
      if (m !== null) this.exportNotice = 'The downloaded file was cut short: ' + m;
    }).catch(() => { /* the file itself still says so */ });
  }

  /** The server's `error` text; a blob error body (the export) is shown generically. */
  private errorText(err: any, fallback: string): string {
    const e = err?.error;
    if (e && typeof e === 'object' && typeof e.error === 'string' && e.error) return e.error;
    if (typeof e === 'string' && e) {
      try { const o = JSON.parse(e); if (o?.error) return o.error; } catch { /* not JSON */ }
    }
    return fallback;
  }

  // ------- display helpers -------

  actorDisplay(e: AccessEntry): string {
    const a = e.actor;
    switch (a.type) {
      case 'assistant': return `${a.username || a.label} via Assistant`;
      case 'tap': return `tap ${a.label.replace(/^tap:/, '')}`;
      case 'user': return a.username || a.label;
      default: return a.label;
    }
  }

  ownerTeam(e: AccessEntry): string {
    return [e.keyOwner, e.keyTeam].filter(v => !!v).join(' / ');
  }

  datasetDisplay(e: AccessEntry): string {
    const ds = e.datasets || [];
    if (ds.length === 0) return '—';
    return ds.map(d => d.datasetId || d.table || d.kind || '?').join(', ');
  }

  /** The resolution in words, with the reason when unresolved. Exact reads say "exact" only. */
  resolutionText(e: AccessEntry): string {
    if (e.resolution === 'exact') return 'exact';
    if (e.resolution === 'not-datris') return 'not-datris (flagged)';
    const reason = e.unresolvedReason || (e.datasets || []).map(d => d.unresolvedReason).find(r => !!r);
    return reason ? `unresolved: ${reason} (flagged)` : 'unresolved (flagged)';
  }

  resolutionTitle(e: AccessEntry): string {
    if (e.resolution === 'not-datris') return 'Flagged: a table no pipeline writes';
    if (e.resolution === 'unresolved') return 'Flagged: the datasets this read touched could not be determined';
    return 'Every dataset this read touched is known';
  }

  formatTs(ts: string): string {
    const d = new Date(ts);
    return isNaN(d.getTime()) ? ts : d.toLocaleString();
  }

  json(e: AccessEntry): string {
    return JSON.stringify(e, null, 2);
  }

  trackById(_i: number, e: AccessEntry): string {
    return e.id;
  }
}

/** The text after `# truncated:` when the export's last line is the server's marker
 *  (see `checkTruncated`), else null. `fromStart` is false when `tail` is a slice that
 *  may begin inside a line: the marker must then follow a line break in the slice. */
export function truncatedMarker(tail: string, fromStart = true): string | null {
  const re = fromStart ? /(?:^|\n)# truncated:([^"\n]*)\n?$/ : /\n# truncated:([^"\n]*)\n?$/;
  const m = re.exec(tail ?? '');
  return m ? m[1].trim() : null;
}
