/**
 * Story: tap script references and secrets enforced (review round 1,
 * finding 1). The server judges a tap secret in the catalog the tap will be
 * saved in, so `generateScript` sends the wizard's catalog; with no catalog
 * the field is null (the server then uses the catalog a save would assign).
 */
import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';

import { TapService } from './tap.service';

describe('TapService — generate sends the catalog', () => {
  let service: TapService;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
    service = TestBed.inject(TapService);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('generateScript posts the catalog with the tap name and secret', () => {
    (service.generateScript as any)('fetch it', 'new-tap', undefined, 'weather', 'structured', 'Sales').subscribe();
    const req = http.expectOne('/api/v1/tap/generate');
    expect(req.request.body.catalog).toBe('Sales');
    expect(req.request.body.tapName).toBe('new-tap');
    expect(req.request.body.secretName).toBe('weather');
    req.flush({});
  });

  it('generateScript sends a null catalog when none is chosen', () => {
    service.generateScript('fetch it', 'new-tap').subscribe();
    const req = http.expectOne('/api/v1/tap/generate');
    expect(req.request.body.catalog).toBeNull();
    req.flush({});
  });
});
