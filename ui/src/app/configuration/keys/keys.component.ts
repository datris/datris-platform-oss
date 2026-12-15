import { Component, OnDestroy, OnInit } from '@angular/core';
import { Subscription } from 'rxjs';
import { filter } from 'rxjs/operators';
import { ConfigAssistantStateService } from '../../config-chat/config-assistant-state.service';
import {
  KeysService,
  KeyRow,
  IssueKeyResponse,
  RotateKeyResponse,
  KeyOwnerTeam,
  CapabilityResource,
  KeyTemplate
} from './keys.service';

/** Admin-only Keys tab inside Configuration. Lists every API key the platform
 *  recognizes, lets the operator issue scoped keys, rotate values, and revoke.
 *
 *  Values are server-generated and shown ONCE in a modal at issue / rotate
 *  time — same UX as Stripe restricted keys and GitHub fine-grained PATs.
 *  Listing this view never returns key values. */
@Component({
    selector: 'app-keys',
    templateUrl: './keys.component.html',
    styleUrl: './keys.component.css',
    standalone: false
})
export class KeysComponent implements OnInit, OnDestroy {
  private chatSub?: Subscription;

  keys: KeyRow[] = [];
  loading = false;
  error = '';

  // Capability metadata for the issue wizard.
  capabilityCatalog: CapabilityResource[] = [];
  templates: KeyTemplate[] = [];

  // Issue wizard state.
  showWizard = false;
  wizardStep: 1 | 2 = 1;
  wizardLabel = '';
  wizardTemplate = '';                 // selected template name, '' for blank
  wizardCapabilities: string[] = [];   // one capability string per row
  wizardOwner = '';                    // optional: the person the key works for
  wizardTeam = '';                     // optional: the team it works for
  wizardError = '';
  wizardSubmitting = false;

  // Show-once modal — appears after issue or rotate. The value is in plaintext
  // here, then disappears as soon as the modal is dismissed.
  shownKey: { label: string; value: string; isNew: boolean } | null = null;
  copied = false;

  // Revoke confirmation modal.
  revokeTarget: KeyRow | null = null;
  revokeBusy = false;

  // Owner / team edit modal.
  editTarget: KeyRow | null = null;
  editOwner = '';
  editTeam = '';
  editError = '';
  editBusy = false;

  constructor(private keysService: KeysService, private chatState: ConfigAssistantStateService) {}

  ngOnInit(): void {
    // Reload when the configuration chat changes this sub-tab's setting.
    this.chatSub = this.chatState.changed$
      .pipe(filter(e => e.tab === 'keys'))
      .subscribe(() => this.refresh());
    this.refresh();
    this.keysService.capabilities().subscribe({
      next: (resp) => { this.capabilityCatalog = resp.resources; },
      error: () => { /* non-fatal — wizard falls back to free text */ }
    });
    this.keysService.templates().subscribe({
      next: (resp) => { this.templates = resp.templates; },
      error: () => { /* non-fatal — blank template is still available */ }
    });
  }

  ngOnDestroy(): void {
    this.chatSub?.unsubscribe();
  }

  // ------- list -------

  refresh(): void {
    this.loading = true;
    this.error = '';
    this.keysService.list().subscribe({
      next: (resp) => { this.keys = resp.keys || []; this.loading = false; },
      error: (err) => {
        this.error = err?.error?.error || 'Failed to load keys';
        this.loading = false;
      }
    });
  }

  hasLegacyKeys(): boolean {
    return this.keys.some(k => k.isLegacyFullAccess && !k.revoked);
  }

  /** True when an active key holds a capability whose scope the platform
   *  does not apply. Worded without the mode: by default such a capability
   *  grants nothing, under DATRIS_KEY_INERT_SCOPES=allow it grants the
   *  whole route. */
  hasInertKeys(): boolean {
    return this.keys.some(k => !k.revoked && (k.inertCapabilities?.length ?? 0) > 0);
  }

  isInert(row: KeyRow, cap: string): boolean {
    return (row.inertCapabilities ?? []).includes(cap);
  }

  readonly inertChipTitle =
    'The platform does not apply this scope on this capability, so the key is not limited the way it reads. ' +
    'Issue a replacement key with the capability unscoped or with a supported scope, then revoke this one.';

  // ------- issue wizard -------

  openWizard(): void {
    this.showWizard = true;
    this.wizardStep = 1;
    this.wizardLabel = '';
    this.wizardTemplate = '';
    this.wizardCapabilities = [];
    this.wizardOwner = '';
    this.wizardTeam = '';
    this.wizardError = '';
  }

  closeWizard(): void {
    this.showWizard = false;
  }

  applyTemplate(name: string): void {
    this.wizardTemplate = name;
    if (!name) {
      this.wizardCapabilities = [];
      return;
    }
    const t = this.templates.find(x => x.name === name);
    if (t) this.wizardCapabilities = [...t.capabilities];
  }

  addCapabilityRow(): void {
    this.wizardCapabilities = [...this.wizardCapabilities, ''];
  }

  updateCapabilityRow(index: number, value: string): void {
    this.wizardCapabilities = this.wizardCapabilities.map((c, i) => i === index ? value : c);
  }

  removeCapabilityRow(index: number): void {
    this.wizardCapabilities = this.wizardCapabilities.filter((_, i) => i !== index);
  }

  goToReview(): void {
    this.wizardError = '';
    const labelOk = /^[a-z0-9_-]{1,64}$/.test(this.wizardLabel);
    if (!labelOk) {
      this.wizardError = 'Label must be 1-64 chars of lowercase letters, digits, dash, underscore';
      return;
    }
    if (this.keys.some(k => k.label === this.wizardLabel && !k.revoked)) {
      this.wizardError = "A key with label '" + this.wizardLabel + "' already exists";
      return;
    }
    const cleaned = this.wizardCapabilities.map(c => c.trim()).filter(c => c.length > 0);
    if (cleaned.length === 0) {
      this.wizardError = 'At least one capability is required';
      return;
    }
    this.wizardCapabilities = cleaned;
    this.wizardStep = 2;
  }

  submitIssue(): void {
    this.wizardError = '';
    this.wizardSubmitting = true;
    // Owner and team are sent only when filled: with neither, the call (and
    // the request body) is exactly what it was before they existed.
    const ownerTeam: KeyOwnerTeam = {};
    const owner = KeysComponent.cleanText(this.wizardOwner);
    const team = KeysComponent.cleanText(this.wizardTeam);
    if (owner) ownerTeam.owner = owner;
    if (team) ownerTeam.team = team;
    const call = (owner || team)
      ? this.keysService.issue(this.wizardLabel, this.wizardCapabilities, ownerTeam)
      : this.keysService.issue(this.wizardLabel, this.wizardCapabilities);
    call.subscribe({
      next: (resp: IssueKeyResponse) => {
        this.wizardSubmitting = false;
        this.showWizard = false;
        this.shownKey = { label: resp.label, value: resp.value, isNew: true };
        this.copied = false;
        this.refresh();
      },
      error: (err) => {
        this.wizardSubmitting = false;
        this.wizardError = err?.error?.error || 'Failed to issue key';
      }
    });
  }

  // ------- owner / team edit -------

  /** Keys that take no owner or team (the server answers 400): `ui` acts
   *  for whoever is signed in, the recovery agent's key (RecoveryKey.Label
   *  on the server) for the platform. */
  static readonly ReservedOwnerTeamLabels: ReadonlyMap<string, string> = new Map([
    ['ui', 'This key acts for whoever is signed in'],
    ['recovery-agent', 'This key acts for the platform']
  ]);

  /** Revoked keys and legacy keys (no metadata) cannot be given an owner or
   *  team (the server answers 409), nor the reserved keys (400). */
  canEdit(row: KeyRow): boolean {
    return !row.revoked && !row.isLegacyFullAccess && !KeysComponent.ReservedOwnerTeamLabels.has(row.label);
  }

  /** Why Edit is disabled on `row`, or null when it is enabled. */
  editDisabledTitle(row: KeyRow): string | null {
    if (this.canEdit(row)) return null;
    if (row.revoked) return 'A revoked key cannot be edited';
    if (row.isLegacyFullAccess) return 'A legacy key has no metadata: issue a scoped replacement to give it an owner or team';
    return KeysComponent.ReservedOwnerTeamLabels.get(row.label) ?? null;
  }

  /** Owner and team as the server stores them: NFC, edge spaces removed
   *  (JavaScript's trim removes the Unicode spaces the server does). */
  static cleanText(s: string | null | undefined): string {
    return (s || '').normalize('NFC').trim();
  }

  openEdit(row: KeyRow): void {
    this.editTarget = row;
    this.editOwner = row.owner ?? '';
    this.editTeam = row.team ?? '';
    this.editError = '';
  }

  /** Ignored while a save is in flight, so its answer cannot close a
   *  dialog opened afterwards for another key. */
  cancelEdit(): void {
    if (this.editBusy) return;
    this.editTarget = null;
  }

  /** Sends only the fields whose trimmed value changed; a cleared field
   *  sends '' (the server removes it). Nothing changed: just closes. */
  saveEdit(): void {
    const row = this.editTarget;
    if (!row) return;
    const changes: KeyOwnerTeam = {};
    const owner = KeysComponent.cleanText(this.editOwner);
    const team = KeysComponent.cleanText(this.editTeam);
    if (owner !== KeysComponent.cleanText(row.owner)) changes.owner = owner;
    if (team !== KeysComponent.cleanText(row.team)) changes.team = team;
    if (changes.owner === undefined && changes.team === undefined) {
      this.editTarget = null;
      return;
    }
    this.editError = '';
    this.editBusy = true;
    this.keysService.update(row.label, changes).subscribe({
      next: () => {
        this.editBusy = false;
        if (this.editTarget === row) this.editTarget = null;
        this.refresh();
      },
      error: (err) => {
        this.editBusy = false;
        if (this.editTarget === row) this.editError = err?.error?.error || 'Failed to update key';
      }
    });
  }

  // ------- rotate -------

  rotate(row: KeyRow): void {
    if (!confirm("Rotate '" + row.label + "'?\n\nThe current value will stop working immediately. Anyone using it will need the new value.")) {
      return;
    }
    this.keysService.rotate(row.label).subscribe({
      next: (resp: RotateKeyResponse) => {
        this.shownKey = { label: resp.label, value: resp.value, isNew: false };
        this.copied = false;
        this.refresh();
      },
      error: (err) => {
        this.error = err?.error?.error || 'Failed to rotate key';
      }
    });
  }

  // ------- revoke -------

  askRevoke(row: KeyRow): void {
    this.revokeTarget = row;
  }

  cancelRevoke(): void {
    this.revokeTarget = null;
  }

  confirmRevoke(): void {
    if (!this.revokeTarget) return;
    const label = this.revokeTarget.label;
    this.revokeBusy = true;
    this.keysService.revoke(label).subscribe({
      next: () => {
        this.revokeBusy = false;
        this.revokeTarget = null;
        this.refresh();
      },
      error: (err) => {
        this.revokeBusy = false;
        this.error = err?.error?.error || 'Failed to revoke key';
      }
    });
  }

  // ------- show-once modal helpers -------

  dismissShownKey(): void {
    this.shownKey = null;
    this.copied = false;
  }

  copyValue(): void {
    if (!this.shownKey) return;
    navigator.clipboard.writeText(this.shownKey.value).then(() => {
      this.copied = true;
      setTimeout(() => { this.copied = false; }, 2000);
    });
  }

  // ------- formatting -------

  statusLabel(row: KeyRow): string {
    if (row.revoked) return 'revoked';
    if (row.isLegacyFullAccess) return 'legacy';
    return 'active';
  }

  trackByLabel(_: number, row: KeyRow): string {
    return row.label;
  }

  trackByIndex(i: number): number {
    return i;
  }
}
