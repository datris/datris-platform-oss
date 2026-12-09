import { Component, EventEmitter, HostListener, Input, OnInit, Output } from '@angular/core';
import { TapService } from '../../tap.service';
import { AuthService, UserListItem } from '../../auth.service';
import { KeyRow, KeysService } from '../../configuration/keys/keys.service';
import { httpErrorText } from '../../shared/http-error';

/** Key labels the server never accepts as a tap owner
 *  (`TapOwnerChange.ReservedLabels` and its reserved prefixes). */
const RESERVED_LABELS = ['anonymous', 'recovery-agent', 'system', 'agent'];
const RESERVED_PREFIXES = ['session:', 'tap:'];

/** How a stored tap owner (`createdByKeyLabel`) reads in the UI:
 *  "session:ed" -> "ed (user)", a key label -> "<label> (API key)",
 *  null, blank or "anonymous" -> "none (not limited)". */
export function ownerLabel(raw: string | null | undefined): string {
  const v = (raw ?? '').trim();
  if (!v || v === 'anonymous') return 'none (not limited)';
  if (v.startsWith('session:')) return v.substring('session:'.length) + ' (user)';
  return v + ' (API key)';
}

/** The API keys a tap owner may be picked from: no revoked key, no reserved
 *  label. A convenience only; the server is the authority. */
export function eligibleKeys(rows: KeyRow[] | null | undefined): KeyRow[] {
  return (rows || []).filter(k =>
    !!k && !!k.label && !k.revoked &&
    !RESERVED_LABELS.includes(k.label) &&
    !RESERVED_PREFIXES.some(p => k.label.startsWith(p)));
}

/** "full access" for a legacy full-access key or one holding unscoped `*:*`,
 *  otherwise "scoped". */
export function keyReach(k: KeyRow): string {
  return k.isLegacyFullAccess || (k.capabilities || []).includes('*:*') ? 'full access' : 'scoped';
}

let nextDialogId = 0;

/**
 * Change a tap's owner (administrators): pick a user or API key, confirm,
 * then show what the server answered, including the tap self-check
 * warnings verbatim. The server decides who may change an owner and to
 * whom; nothing here is a security filter.
 */
@Component({
  selector: 'app-tap-owner-dialog',
  templateUrl: './tap-owner-dialog.component.html',
  styleUrls: ['./tap-owner-dialog.component.css'],
  standalone: false
})
export class TapOwnerDialogComponent implements OnInit {
  /** The tap's name. */
  @Input() name = '';
  /** The tap's stored owner (`createdByKeyLabel`, raw). */
  @Input() currentOwner: string | null | undefined = null;
  /** The tap's recorded script author (`scriptAuthor`, raw): who last changed its code. */
  @Input() scriptAuthor: string | null | undefined = null;
  /** Its kind (`scriptAuthorKind`): 'user' | 'key' | 'history' | 'none', or absent (not recorded yet). */
  @Input() scriptAuthorKind: string | null | undefined = null;
  /** The dialog was dismissed (after a change too). */
  @Output() closed = new EventEmitter<void>();
  /** Emitted once per 200 answer with `changed: true`; carries the answer. */
  @Output() changed = new EventEmitter<any>();

  readonly radioName = 'tap-owner-side-' + (nextDialogId++);

  step: 'pick' | 'confirm' | 'done' = 'pick';
  side: 'user' | 'key' = 'key';

  users: UserListItem[] = [];
  usersLoading = false;
  usersError = '';
  keys: KeyRow[] = [];
  keysLoading = false;
  keysError = '';

  selectedUser = '';
  selectedKey = '';

  busy = false;
  error = '';
  result: any = null;

  constructor(private tapService: TapService, public auth: AuthService, private keysService: KeysService) {}

  get usersOffered(): boolean { return !!this.auth.userAuthEnabled; }

  ngOnInit(): void {
    if (this.usersOffered) {
      this.side = 'user';
      this.usersLoading = true;
      this.auth.listUsers().subscribe({
        next: (rows) => { this.users = rows || []; this.usersLoading = false; },
        error: (err) => { this.usersError = httpErrorText(err, 'request failed'); this.usersLoading = false; }
      });
    }
    this.keysLoading = true;
    this.keysService.list().subscribe({
      next: (res) => { this.keys = eligibleKeys(res?.keys); this.keysLoading = false; },
      error: (err) => { this.keysError = httpErrorText(err, 'request failed'); this.keysLoading = false; }
    });
  }

  get currentLabel(): string { return ownerLabel(this.currentOwner); }

  /** The read-only "Script author" line, or '' when the tap carries no user,
   *  key or history author. A user or key reads as an owner does; a history
   *  author (a version author recorded from the tap's history, which may be a
   *  user's name or a key's label) is shown as stored. */
  get scriptAuthorLabel(): string {
    const author = (this.scriptAuthor ?? '').trim();
    if (!author) return '';
    switch (this.scriptAuthorKind) {
      case 'user':
      case 'key':
        return ownerLabel(author);
      case 'history':
        return author;
      default:
        return '';
    }
  }

  userOptionText(u: UserListItem): string {
    return u.username + ' (' + u.role + (u.restricted ? ', restricted' : '') + ')';
  }

  keyOptionText(k: KeyRow): string {
    return k.label + ' (' + keyReach(k) + ')';
  }

  setSide(side: 'user' | 'key'): void {
    if (this.busy) return;
    this.side = side;
    this.error = '';
  }

  setUser(value: string): void { this.selectedUser = (value || '').trim(); this.error = ''; }
  setKey(value: string): void { this.selectedKey = (value || '').trim(); this.error = ''; }

  /** The chosen owner, or null while nothing is chosen. */
  get pending(): { user: string } | { key: string } | null {
    if (this.side === 'user') return this.selectedUser ? { user: this.selectedUser } : null;
    return this.selectedKey ? { key: this.selectedKey } : null;
  }

  get pendingLabel(): string {
    const p: any = this.pending;
    if (!p) return '';
    return p.user ? p.user + ' (user)' : p.key + ' (API key)';
  }

  next(): void {
    if (!this.pending || this.busy) return;
    this.error = '';
    this.step = 'confirm';
  }

  back(): void {
    if (this.busy) return;
    this.step = 'pick';
  }

  confirm(): void {
    const owner = this.pending;
    if (!owner || this.busy) return;
    this.busy = true;
    this.error = '';
    this.tapService.changeTapOwner(this.name, owner).subscribe({
      next: (res) => {
        this.busy = false;
        this.result = res || {};
        this.step = 'done';
        if (this.result.changed === true) this.changed.emit(this.result);
      },
      error: (err) => {
        this.busy = false;
        this.error = httpErrorText(err, 'The owner could not be changed.');
        this.step = 'pick';
      }
    });
  }

  takeOverBusy = false;
  takeOverDone = '';
  takeOverError = '';

  /** The last script editors the change answer says still hold the tap's reads. */
  get heldBy(): string[] {
    const h = this.result?.lastScriptEditors;
    return Array.isArray(h) ? h.map((x: any) => String(x)) : [];
  }

  /** The signed-in user's name, or '' with sign-in off. */
  get signedInAs(): string {
    if (!this.auth.userAuthEnabled) return '';
    return this.auth.current()?.username || '';
  }

  /** Take over the tap's script (`takeOverScript`, no script sent): the
   *  signed-in user becomes its last script editor with one version of the
   *  unchanged tap. Shows who that is now, or the server's refusal verbatim. */
  takeOver(): void {
    if (this.takeOverBusy || !this.signedInAs) return;
    this.takeOverBusy = true;
    this.takeOverError = '';
    this.takeOverDone = '';
    this.tapService.takeOverScript(this.name).subscribe({
      next: (res) => {
        this.takeOverBusy = false;
        if (res && res.error) { this.takeOverError = String(res.error); return; }
        const who = res?.scriptEditor ? ownerLabel(String(res.scriptEditor)) : ownerLabel('session:' + this.signedInAs);
        // A repeat by the identity already recorded as the script author
        // writes nothing: the server answers `changed: false`.
        const unchanged = res?.changed === false || String(res?.changed) === 'false';
        this.takeOverDone = unchanged
          ? 'You already hold this script. Nothing was changed.'
          : 'The last script editor is now ' + who + '.';
        // The recorded script author is now the taker: show it as the server
        // recorded it, else as the signed-in user who took it over.
        if (res?.scriptAuthor && res?.scriptAuthorKind) {
          this.scriptAuthor = String(res.scriptAuthor);
          this.scriptAuthorKind = String(res.scriptAuthorKind);
        } else {
          const editor = res?.scriptEditor ? String(res.scriptEditor) : this.signedInAs;
          this.scriptAuthor = editor.startsWith('session:') ? editor : 'session:' + editor;
          this.scriptAuthorKind = 'user';
        }
      },
      error: (err) => { this.takeOverBusy = false; this.takeOverError = httpErrorText(err, 'The script could not be taken over.'); }
    });
  }

  get warnings(): string[] {
    const w = this.result?.warnings;
    return Array.isArray(w) ? w.map((x: any) => String(x)) : [];
  }

  label(raw: string | null | undefined): string { return ownerLabel(raw); }

  @HostListener('document:keydown.escape')
  onEscape(): void { this.close(); }

  close(): void {
    if (this.busy || this.takeOverBusy) return;
    this.closed.emit();
  }
}
