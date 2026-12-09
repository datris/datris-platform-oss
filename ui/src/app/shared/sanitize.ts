export function sanitizeLabel(name: string): string {
  return name.toLowerCase().trim()
    .replace(/\s+/g, '_')
    .replace(/[^a-z0-9_-]/g, '')
    .replace(/_+/g, '_').replace(/-+/g, '-')
    .replace(/^[_-]+|[_-]+$/g, '');
}

/** Catalog names: same shape as sanitizeLabel but case is kept. Catalogs are
 *  display groupings, so "Sales_Q3" stays "Sales_Q3". Whitespace runs become
 *  `_`, characters outside [A-Za-z0-9_-] are dropped, repeats of `_` / `-`
 *  collapse and leading/trailing `_` / `-` are trimmed. Must stay in step with
 *  the server's CatalogOps.LabelRule (^[A-Za-z0-9_-]+$). */
export function sanitizeCatalogName(name: string): string {
  return name.trim()
    .replace(/\s+/g, '_')
    .replace(/[^A-Za-z0-9_-]/g, '')
    .replace(/_+/g, '_').replace(/-+/g, '-')
    .replace(/^[_-]+|[_-]+$/g, '');
}

/** Catalog names compare case-sensitively on the server, so a name that
 *  differs from an existing catalog only by case would create a second catalog
 *  next to it. Returns the existing name that matches `name` ignoring case but
 *  not exactly, or null when there is none (an exact match is not a twin). */
export function findCaseTwin(name: string, existing: string[]): string | null {
  const lower = name.toLowerCase();
  return existing.find(e => e !== name && e.toLowerCase() === lower) ?? null;
}

/** Name prefix of the hidden taps that keep an empty catalog visible. */
export const CATALOG_PLACEHOLDER_PREFIX = '__catalog__';

/** A catalog placeholder tap, decided on the tap, never on its name alone
 *  (same test as the server's CatalogOps.Placeholder.genuine): a name
 *  starting with `__catalog__`, not an HTTP tap, no `scriptPath`, no
 *  `scriptRepoPath`, no (non-blank) `secretName`. A real tap that carries the
 *  prefix (created before new taps were refused the prefix) is a tap.
 *  `enabled` is not part of the test. */
export function isCatalogPlaceholder(t: any): boolean {
  if (!t) return false;
  const blank = (v: any) => v == null || String(v).trim() === '';
  return (t.name || '').startsWith(CATALOG_PLACEHOLDER_PREFIX) &&
    String(t.scriptKind || '').toLowerCase() !== 'http' &&
    blank(t.scriptPath) && blank(t.scriptRepoPath) && blank(t.secretName);
}

/** Catalog a tap contributes to the catalog list: its `catalog` field, or for
 *  a `__catalog__` placeholder with an empty field (legacy), the name suffix.
 *  Same rule the Catalog tab uses to group placeholders. Empty when none. */
export function tapCatalogName(t: any): string {
  if (!t) return '';
  if (t.catalog) return t.catalog;
  return isCatalogPlaceholder(t) ? (t.name || '').substring(CATALOG_PLACEHOLDER_PREFIX.length) : '';
}

/** Message shown when a catalog create or rename hits a case-only twin. */
export function caseTwinMessage(twin: string): string {
  return `'${twin}' already exists with different capitalisation. Catalog names are case-sensitive, so this would create a second catalog.`;
}

export function sanitizeIdentifier(name: string): string {
  return name.toLowerCase().trim()
    .replace(/[\s-]+/g, '_')
    .replace(/[^a-z0-9_]/g, '')
    .replace(/_+/g, '_').replace(/^_|_$/g, '');
}

/** The server's reserved catalog words (CatalogOps.assignRefusal): `Uncataloged`
 *  and `All` (the search chat's word for every catalog), in any case, after
 *  trimming. Returns the message the server would answer for `name`, or ''
 *  when it is not reserved (blank means no catalog and is never reserved).
 *  Forms call it after `sanitizeCatalogName`. */
export function reservedCatalogName(name: string | null | undefined): string {
  const n = (name ?? '').trim();
  if (!n) return '';
  const lower = n.toLowerCase();
  if (lower !== 'uncataloged' && lower !== 'all') return '';
  return `'${n}' is reserved and cannot be used as a catalog name. Leave catalog empty for no catalog, or choose another name.`;
}
