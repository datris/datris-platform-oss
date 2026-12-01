import { Observable, throwError } from 'rxjs';
import { catchError, map, switchMap } from 'rxjs/operators';

/**
 * The tap editor's repair of a script upload refused because the caller may
 * not load into the stored tap's target pipeline (the server's rule-6 answer,
 * plans/stories/tap-runs-hold-owner-scope-enforced.md). The server checks the
 * upload against the STORED target, so an edit that points the tap at a
 * pipeline the caller may load into saves that target first (with the stored
 * script reference and no schedule), then stores the script; the editor's
 * final save re-applies the schedule.
 */

/** The machine field of the server's rule-6 answer (`code` in the error body). */
export const SCRIPT_TARGET_REFUSED_CODE = 'tap_script_target_refused';

/** Starts the message shown when the script upload is refused again after the
 *  repair save: the tap now has the new target, the previous script and no
 *  schedule. */
export const HALF_SAVED_PREFIX =
  'Saved with the new target but the previous script, and without its schedule; the new script was not stored: ';

/** What the repair answers on failure: `halfSaved` when the intermediate save
 *  went through and the second upload failed; `saveFailed` when the
 *  intermediate save itself failed (nothing changed). */
export interface RepairFailure {
  halfSaved: boolean;
  saveFailed: boolean;
  cause: any;
}

export interface RepairResult {
  stored: any;
  repaired: boolean;
}

/** True only for the server's rule-6 answer, never by matching prose. */
export function isScriptTargetRefusal(err: any): boolean {
  return !!err && (err.status === 403 || err.status === 404) &&
    !!err.error && typeof err.error === 'object' && err.error.code === SCRIPT_TARGET_REFUSED_CODE;
}

/**
 * Store the script; on the rule-6 answer, when `targetChanged`, save `config`
 * with `cronExpression: null` and store again (one retry). Any other error is
 * passed through unchanged.
 */
export function storeOrRepairTarget(
  store: () => Observable<any>,
  save: (config: any) => Observable<any>,
  config: any,
  targetChanged: boolean
): Observable<RepairResult> {
  return store().pipe(
    map(stored => ({ stored, repaired: false })),
    catchError(err => {
      if (!targetChanged || !isScriptTargetRefusal(err)) return throwError(() => err);
      const unscheduled = { ...config, cronExpression: null };
      return save(unscheduled).pipe(
        catchError(saveErr => throwError(() => ({ halfSaved: false, saveFailed: true, cause: saveErr } as RepairFailure))),
        switchMap(() =>
          store().pipe(
            map(stored => ({ stored, repaired: true })),
            catchError(again => throwError(() => ({ halfSaved: true, saveFailed: false, cause: again } as RepairFailure)))
          )
        )
      );
    })
  );
}
