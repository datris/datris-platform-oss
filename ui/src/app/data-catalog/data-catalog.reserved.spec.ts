/**
 * Story: plans/stories/tap-small-leftovers-v1-66.md, Part B, review
 * follow-ups 3 and 6: `Uncataloged` and `All` (any case) are reserved catalog
 * names. Create Catalog refuses them before any save (typed value kept, the
 * reason inline under the input), and the Restore-as name of the import panel
 * explains why Restore is disabled for them.
 */
import { ComponentFixture, TestBed, fakeAsync, tick, flush, discardPeriodicTasks } from '@angular/core/testing';
import { CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { provideRouter } from '@angular/router';
import { of, Subject } from 'rxjs';

import { DataCatalogComponent } from './data-catalog.component';
import { TapService } from '../tap.service';
import { PipelineService } from '../pipeline.service';
import { AuthService } from '../auth.service';
import { CatalogAssistantStateService } from '../catalog-chat/catalog-assistant-state.service';

const Reserved = 'is reserved and cannot be used as a catalog name';

describe('DataCatalogComponent — reserved catalog names', () => {
  let fixture: ComponentFixture<DataCatalogComponent>;
  let component: any;
  let el: HTMLElement;
  let tapSvc: any;
  let pipeSvc: any;

  beforeEach(async () => {
    sessionStorage.removeItem('catalog.expanded');
    tapSvc = {
      getTaps: jasmine.createSpy('getTaps').and.returnValue(of([{ name: '__catalog__Sales', catalog: 'Sales', description: 'Catalog placeholder' }])),
      deleteTap: jasmine.createSpy('deleteTap').and.returnValue(of({})),
      createOrUpdateTap: jasmine.createSpy('createOrUpdateTap').and.returnValue(of({}))
    };
    pipeSvc = {
      getPipelines: jasmine.createSpy('getPipelines').and.returnValue(of([])),
      restoreCatalog: jasmine.createSpy('restoreCatalog').and.returnValue(of({}))
    };
    await TestBed.configureTestingModule({
      declarations: [DataCatalogComponent],
      imports: [FormsModule],
      schemas: [CUSTOM_ELEMENTS_SCHEMA, NO_ERRORS_SCHEMA],
      providers: [
        provideRouter([]),
        { provide: TapService, useValue: tapSvc },
        { provide: PipelineService, useValue: pipeSvc },
        { provide: AuthService, useValue: { canWrite: () => true } },
        { provide: CatalogAssistantStateService, useValue: { changed$: new Subject<void>(), seedDraft: () => {} } }
      ]
    }).compileComponents();
    fixture = TestBed.createComponent(DataCatalogComponent);
    component = fixture.componentInstance as any;
    el = fixture.nativeElement as HTMLElement;
  });

  function fa(body: () => void) {
    return fakeAsync(() => {
      body();
      fixture.destroy();
      discardPeriodicTasks();
      flush();
    });
  }

  function settle(): void {
    fixture.detectChanges();
    tick();
    fixture.detectChanges();
  }

  for (const typed of ['All', 'all', ' ALL ', 'Uncataloged']) {
    it(`Create Catalog with '${typed}' sends nothing, keeps the typed name and says why inline`, fa(() => {
      settle();
      component.showCreateModal = true;
      component.newCatalogName = typed;
      component.createCatalog();
      settle();
      expect(tapSvc.createOrUpdateTap).not.toHaveBeenCalled();
      expect(component.showCreateModal).toBeTrue();
      expect(component.newCatalogName).toBe(typed.trim());
      const hint = el.querySelector('.create-catalog-error');
      expect(hint).withContext('.create-catalog-error').not.toBeNull();
      expect(hint?.textContent || '').toContain(Reserved);
      expect(el.querySelector('.move-error-banner')).toBeNull();
    }));
  }

  it('Create Catalog with an ordinary mixed-case name still saves the placeholder', fa(() => {
    settle();
    component.showCreateModal = true;
    component.newCatalogName = 'Allowed';
    component.createCatalog();
    settle();
    expect(tapSvc.createOrUpdateTap).toHaveBeenCalledTimes(1);
    expect(tapSvc.createOrUpdateTap.calls.mostRecent().args[0].catalog).toBe('Allowed');
    expect(el.querySelector('.create-catalog-error')).toBeNull();
  }));

  it('the import panel explains a reserved Restore-as name and Restore stays disabled', fa(() => {
    settle();
    component.showImportPanel = true;
    component.importFile = new File([new Uint8Array([1])], 'x.zip');
    component.importName = 'all';
    settle();
    expect(component.canRestore()).toBeFalse();
    expect(component.importNameReserved).toContain(Reserved);
    expect(component.canImport).toBeTrue();
    const hint = el.querySelector('.import-name-reserved');
    expect(hint).withContext('.import-name-reserved').not.toBeNull();
    expect(hint?.textContent || '').toContain(Reserved);
    component.importName = 'Sales_Q3';
    settle();
    expect(component.importNameReserved).toBe('');
    expect(el.querySelector('.import-name-reserved')).toBeNull();
  }));
});
