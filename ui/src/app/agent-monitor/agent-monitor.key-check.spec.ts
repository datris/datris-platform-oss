/**
 * Review follow-up: GET /api/v1/mcp/activity answers a key-check fault or a
 * key-store outage with 503 {"error": "..."}. The Agents tab shows that text
 * (the body's `error`, not Angular's "Http failure response ..." line), in
 * its error and in the connection header. A request that got no answer at
 * all still reads "mcp-server unreachable".
 */
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA } from '@angular/core';
import { HttpErrorResponse } from '@angular/common/http';
import { Subject } from 'rxjs';

import { AgentMonitorComponent } from './agent-monitor.component';
import { AgentMonitorService } from '../agent-monitor.service';

describe('AgentMonitorComponent — a key check the server could not make', () => {
  let fixture: ComponentFixture<AgentMonitorComponent>;
  let component: AgentMonitorComponent;
  let answers: Subject<any>;

  beforeEach(async () => {
    answers = new Subject<any>();
    const svc = {
      getActivity: () => answers.asObservable(),
      clearActivity: () => answers.asObservable()
    };
    await TestBed.configureTestingModule({
      declarations: [AgentMonitorComponent],
      schemas: [CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA],
      providers: [{ provide: AgentMonitorService, useValue: svc }]
    }).compileComponents();
    fixture = TestBed.createComponent(AgentMonitorComponent);
    component = fixture.componentInstance;
    fixture.detectChanges(); // ngOnInit: the first poll subscribes
  });

  afterEach(() => fixture.destroy());

  function header(): string {
    const el = (fixture.nativeElement as HTMLElement).querySelector('.conn-label');
    return el ? (el.textContent || '').trim() : '';
  }

  it('a 503 key-check fault shows the server\'s text, not the transport message', () => {
    answers.error(new HttpErrorResponse({
      status: 503,
      statusText: 'Service Unavailable',
      url: '/api/v1/mcp/activity?since=0',
      error: { error: 'API key could not be checked' }
    }));
    fixture.detectChanges();
    expect(component.connected).toBeFalse();
    expect(component.error).toBe('API key could not be checked');
    expect(header()).toBe('API key could not be checked');
  });

  it('a 503 key-store outage shows "API key store unavailable"', () => {
    answers.error(new HttpErrorResponse({ status: 503, error: { error: 'API key store unavailable' } }));
    fixture.detectChanges();
    expect(header()).toBe('API key store unavailable');
  });

  it('a proxy\'s HTML error page (nginx 502 while the server is down) reads "mcp-server unreachable"', () => {
    answers.error(new HttpErrorResponse({
      status: 502,
      statusText: 'Bad Gateway',
      error: '<html><head><title>502 Bad Gateway</title></head><body><center><h1>502 Bad Gateway</h1></center><hr><center>nginx</center></body></html>'
    }));
    fixture.detectChanges();
    expect(component.connected).toBeFalse();
    expect(header()).toBe('mcp-server unreachable');
  });

  it('a JSON error body sent as text still names its error', () => {
    answers.error(new HttpErrorResponse({ status: 503, error: '{"error": "API key could not be checked"}' }));
    fixture.detectChanges();
    expect(header()).toBe('API key could not be checked');
  });

  it('no answer at all still reads "mcp-server unreachable"', () => {
    answers.error(new HttpErrorResponse({ status: 0, statusText: 'Unknown Error', error: new ProgressEvent('error') }));
    fixture.detectChanges();
    expect(component.connected).toBeFalse();
    expect(header()).toBe('mcp-server unreachable');
  });
});
