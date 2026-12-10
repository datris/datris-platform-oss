import { Component, OnInit, OnDestroy } from '@angular/core';
import { ActivatedRoute, Router } from '@angular/router';
import { Subscription } from 'rxjs';
import { TapService } from '../tap.service';
import { httpErrorText } from '../shared/http-error';

@Component({
    selector: 'app-tap-run',
    templateUrl: './tap-run.component.html',
    styleUrls: ['./tap-run.component.css'],
    standalone: false
})
export class TapRunComponent implements OnInit, OnDestroy {
  tapName = '';
  description = '';
  targetPipeline = '';
  loading = true;
  running = false;
  hasRun = false;
  mode: 'run' | 'test' = 'test';

  get pushToPipeline(): boolean { return this.mode === 'run'; }
  set pushToPipeline(v: boolean) { this.mode = v ? 'run' : 'test'; }

  status = '';
  recordCount = 0;
  records: any = null;
  logs = '';
  error = '';
  persisted: boolean | null = null;
  persistedReason = '';
  publisherToken = '';
  // The pipeline the run answered it loaded into (`targetPipeline` of the
  // run's response: the new name when the run followed a rename).
  loadedInto = '';

  /** The pipeline the rows were sent to: the run's answer once it came, the
   * tap's target as read when the page opened before that. */
  get sentTo(): string { return this.loadedInto || this.targetPipeline; }

  private runSub: Subscription | null = null;

  constructor(
    private route: ActivatedRoute,
    private router: Router,
    private tapService: TapService
  ) { }

  ngOnInit(): void {
    this.tapName = this.route.snapshot.paramMap.get('name') || '';
    if (this.tapName) {
      this.loadTap();
    }
  }

  ngOnDestroy(): void {
    if (this.runSub) {
      this.runSub.unsubscribe();
    }
  }

  loadTap(): void {
    this.tapService.getTap(this.tapName).subscribe({
      next: (tap) => {
        this.description = tap.description || '';
        this.targetPipeline = tap.targetPipeline || '';
        this.loading = false;
      },
      error: () => {
        this.error = 'Failed to load tap';
        this.loading = false;
      }
    });
  }

  runTap(): void {
    this.running = true;
    this.hasRun = false;
    this.status = '';
    this.error = '';
    this.logs = '';
    this.records = null;
    this.recordCount = 0;
    this.loadedInto = '';

    this.runSub = this.tapService.runTap(this.tapName, this.mode).subscribe({
      next: (result) => {
        this.status = result.status || 'unknown';
        this.recordCount = result.recordCount || 0;
        this.records = result.records || [];
        this.logs = result.logs || '';
        this.error = result.error || '';
        this.persisted = typeof result.persisted === 'boolean' ? result.persisted : null;
        this.persistedReason = result.persistedReason || '';
        this.publisherToken = result.publisherToken || '';
        this.loadedInto = result.targetPipeline || '';
        this.running = false;
        this.hasRun = true;
      },
      error: (err) => {
        this.status = 'failure';
        this.error = httpErrorText(err, 'Unknown error').substring(0, 500);
        this.running = false;
        this.hasRun = true;
      }
    });
  }

  getColumns(): string[] {
    if (!this.records || !Array.isArray(this.records) || this.records.length === 0) return [];
    return Object.keys(this.records[0]);
  }

  getPreviewRows(): any[] {
    if (!this.records || !Array.isArray(this.records)) return [];
    return this.records.slice(0, 20);
  }

  backToTaps(): void {
    this.router.navigate(['/catalog']);
  }
}
