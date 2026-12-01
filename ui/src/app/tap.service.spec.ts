/**
 * Story: Change a tap's owner from the UI (plans/stories/tap-change-owner-ui.md),
 * Step 1, Acceptance "tap.service.spec.ts".
 *
 * `TapService.changeTapOwner(name, owner: {user?, key?})` POSTs to
 * `/api/v1/tap/owner` with `{name, user}` or `{name, key}`: exactly one of
 * the two reaches the wire. The server's 200 body is returned as is.
 *
 * The method is reached through `as any` so this spec compiles before the
 * implementation exists and fails at runtime ("is not a function").
 */
import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';

import { TapService } from './tap.service';

describe('TapService — change owner', () => {
  let service: any;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting()]
    });
    service = TestBed.inject(TapService) as any;
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  /** The body as it goes over the wire (undefined fields are not sent). */
  function wire(body: any): any {
    const b = typeof body === 'string' ? JSON.parse(body) : body;
    return JSON.parse(JSON.stringify(b));
  }

  it('changeTapOwner posts name and user to /api/v1/tap/owner', () => {
    expect(typeof service.changeTapOwner).withContext('TapService.changeTapOwner').toBe('function');
    if (typeof service.changeTapOwner !== 'function') return;
    let body: any;
    service.changeTapOwner('tap_one', { user: 'ed' }).subscribe((b: any) => body = b);
    const req = http.expectOne('/api/v1/tap/owner');
    expect(req.request.method).toBe('POST');
    expect(wire(req.request.body)).toEqual({ name: 'tap_one', user: 'ed' });
    const answer = { name: 'tap_one', owner: 'session:ed', previousOwner: 'ci-bot', changed: true, warnings: ['w1'] };
    req.flush(answer);
    expect(body).toEqual(answer);
  });

  it('changeTapOwner posts name and key, never both', () => {
    expect(typeof service.changeTapOwner).withContext('TapService.changeTapOwner').toBe('function');
    if (typeof service.changeTapOwner !== 'function') return;
    service.changeTapOwner('tap_one', { key: 'ci-bot' }).subscribe();
    const req = http.expectOne('/api/v1/tap/owner');
    expect(req.request.method).toBe('POST');
    const sent = wire(req.request.body);
    expect(sent).toEqual({ name: 'tap_one', key: 'ci-bot' });
    expect('user' in sent).withContext('no user field next to key').toBeFalse();
    req.flush({ name: 'tap_one', owner: 'ci-bot', previousOwner: 'session:ed', changed: true, warnings: [] });
  });
});
