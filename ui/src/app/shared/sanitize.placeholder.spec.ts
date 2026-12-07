/**
 * Story: Three small tap access gaps, Part A
 * (plans/stories/tap-placeholder-name-and-small-gaps.md, Files: "ui/src/app/
 * shared/sanitize.ts — `isCatalogPlaceholder(tap)`").
 *
 * The UI decides "catalog placeholder" on the tap, not on its name: the same
 * test as the server's stored-tap test (`CatalogOps.Placeholder.genuine`,
 * today's `TapReferenceRules.genuinePlaceholder`): a name starting with
 * `__catalog__`, not an HTTP tap, no `scriptPath`, no `scriptRepoPath`, no
 * (non-blank) `secretName`. A real tap that carries the prefix is a tap.
 * `enabled` is not part of the test.
 *
 * Imported through the module namespace so this spec compiles before the
 * function exists.
 */
import * as sanitize from './sanitize';

describe('isCatalogPlaceholder (tap-placeholder-name-and-small-gaps)', () => {
  // Looked up by a computed key: the bundler refuses a static reference to a
  // missing export, and this spec must load before the function exists.
  const exported: Record<string, unknown> = { ...sanitize };
  const wanted = ['isCatalog', 'Placeholder'].join('');
  const fn = exported[wanted] as ((t: any) => boolean) | undefined;

  function check(t: any): boolean | undefined {
    expect(typeof fn).withContext('sanitize.ts exports isCatalogPlaceholder(tap)').toBe('function');
    return fn ? fn(t) : undefined;
  }

  const genuine = { name: '__catalog__Sales', description: 'Catalog placeholder', catalog: 'Sales', enabled: false };

  it('is true for the placeholder the Catalog page creates, enabled or not, and for a legacy one with no catalog field', () => {
    expect(check(genuine)).toBeTrue();
    expect(check({ ...genuine, enabled: true })).toBeTrue();
    expect(check({ name: '__catalog__Legacy' })).toBeTrue();
    expect(check({ ...genuine, secretName: '   ' })).withContext('a blank secret is no secret').toBeTrue();
  });

  it('is false for a real tap named with the prefix: a script, a repository script, a secret or an HTTP endpoint', () => {
    expect(check({ ...genuine, name: '__catalog__x', scriptPath: 'tap-scripts/__catalog__x_1a2b3c4d.py' })).toBeFalse();
    expect(check({ ...genuine, scriptStorage: 'github', scriptRepoPath: 'taps/__catalog__Sales.py' })).toBeFalse();
    expect(check({ ...genuine, secretName: 'weather' })).toBeFalse();
    expect(check({ ...genuine, scriptKind: 'http', endpointUrl: 'https://tap.example/run' })).toBeFalse();
  });

  it('is false for an ordinary tap and for nothing', () => {
    expect(check({ name: 'orders-tap', catalog: 'Sales' })).toBeFalse();
    expect(check(null)).toBeFalse();
    expect(check(undefined)).toBeFalse();
  });
});
