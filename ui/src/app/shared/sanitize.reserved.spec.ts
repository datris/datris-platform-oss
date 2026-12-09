/**
 * Story: plans/stories/tap-small-leftovers-v1-66.md, Part B, Step 9.
 *
 * `reservedCatalogName(name)` (new export of ./sanitize) tells the catalog
 * forms that a name is a reserved word: `Uncataloged` or `All` in any case,
 * after trimming, the same rule as the server's `CatalogOps.assignRefusal`.
 * Blank (no catalog) and every ordinary name are not reserved. The forms call
 * it after `sanitizeCatalogName`; the result is truthy for a reserved name
 * (a message or `true`) and falsy otherwise.
 *
 * The helper is reached through the module namespace so this spec builds
 * before it is exported.
 */
import * as sanitize from './sanitize';

const mod: any = sanitize;

function reserved(name: string): any {
  expect(typeof mod.reservedCatalogName).withContext('reservedCatalogName is exported from shared/sanitize').toBe('function');
  return typeof mod.reservedCatalogName === 'function' ? mod.reservedCatalogName(name) : undefined;
}

describe('reservedCatalogName', () => {
  it('is truthy for Uncataloged and All in any case, trimmed', () => {
    for (const n of ['Uncataloged', 'uncataloged', 'UNCATALOGED', 'All', 'all', 'ALL', ' all ', 'aLL']) {
      expect(reserved(n)).withContext(n).toBeTruthy();
    }
  });

  it('is falsy for blank (no catalog) and for ordinary names, mixed case included', () => {
    for (const n of ['', '   ', 'Sales_Q3', 'Allowed', 'all-hands', 'All_2026', 'Uncataloged2', 'Finance']) {
      expect(reserved(n)).withContext(JSON.stringify(n)).toBeFalsy();
    }
  });

  it('applies to the name as sanitizeCatalogName leaves it', () => {
    expect(reserved(sanitize.sanitizeCatalogName('  All  '))).toBeTruthy();
    expect(reserved(sanitize.sanitizeCatalogName('Sales Q3'))).toBeFalsy();
  });

  it('passes today and after: sanitizeCatalogName keeps case and shape', () => {
    expect(sanitize.sanitizeCatalogName('Sales_Q3')).toBe('Sales_Q3');
    expect(sanitize.sanitizeCatalogName('  All  ')).toBe('All');
    expect(sanitize.sanitizeCatalogName('all hands')).toBe('all_hands');
  });
});
