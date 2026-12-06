/**
 * Review round 1, finding 3 (plans/stories/tap-runs-hold-owner-scope-enforced.md):
 * the tap editor's repair of a script upload refused for the stored target.
 *
 *  - Only the server's rule-6 answer (`code: "tap_script_target_refused"`)
 *    triggers it, and only when the edit points the tap at another target.
 *  - The intermediate save carries the new target with the stored script and
 *    NO schedule (`cronExpression: null`); the final save re-applies it.
 *  - A second refused upload leaves the tap saved with the new target, the
 *    previous script and no schedule, and says so.
 */
import { of, throwError, Observable } from 'rxjs';
import {
  SCRIPT_TARGET_REFUSED_CODE,
  HALF_SAVED_PREFIX,
  isScriptTargetRefusal,
  storeOrRepairTarget,
  RepairFailure
} from './tap-script-target-repair';

function refusal(code?: string, status = 403): any {
  return { status, error: code ? { error: 'capability denied', code } : { error: 'capability denied' } };
}

describe('tap editor: script upload refused for the stored target', () => {
  const config = { name: 't', targetPipeline: 'b', cronExpression: '0 0 * * * ?', enabled: true, scriptPath: 'tap-scripts/t_old.py' };

  function run(storeAnswers: Array<() => Observable<any>>, targetChanged = true) {
    const saves: any[] = [];
    let call = 0;
    const store = () => storeAnswers[Math.min(call++, storeAnswers.length - 1)]();
    const save = (c: any) => { saves.push(c); return of({}); };
    let result: any = null;
    let failure: any = null;
    storeOrRepairTarget(store, save, config, targetChanged).subscribe({ next: r => (result = r), error: e => (failure = e) });
    return { saves, result, failure, calls: () => call };
  }

  it('recognises only the rule-6 answer', () => {
    expect(isScriptTargetRefusal(refusal(SCRIPT_TARGET_REFUSED_CODE))).toBeTrue();
    expect(isScriptTargetRefusal(refusal(SCRIPT_TARGET_REFUSED_CODE, 404))).toBeTrue();
    expect(isScriptTargetRefusal(refusal())).toBeFalse();
    expect(isScriptTargetRefusal(refusal('something_else'))).toBeFalse();
    expect(isScriptTargetRefusal({ status: 409, error: { code: SCRIPT_TARGET_REFUSED_CODE } })).toBeFalse();
    expect(isScriptTargetRefusal(null)).toBeFalse();
  });

  it('repairs: saves the new target unscheduled with the stored script, then stores the script', () => {
    const r = run([() => throwError(() => refusal(SCRIPT_TARGET_REFUSED_CODE)), () => of({ scriptPath: 'tap-scripts/t_new.py' })]);
    expect(r.failure).toBeNull();
    expect(r.result).toEqual({ stored: { scriptPath: 'tap-scripts/t_new.py' }, repaired: true });
    expect(r.saves.length).toBe(1);
    expect(r.saves[0].targetPipeline).toBe('b');
    expect(r.saves[0].scriptPath).toBe('tap-scripts/t_old.py');
    expect(r.saves[0].cronExpression).toBeNull();
    expect(config.cronExpression).toBe('0 0 * * * ?');
  });

  it('another 403 (shared file, not own file, tap scope) does not trigger the repair', () => {
    const other = refusal();
    const r = run([() => throwError(() => other)]);
    expect(r.saves.length).toBe(0);
    expect(r.failure).toBe(other);
    expect(r.calls()).toBe(1);
  });

  it('the rule-6 answer on an edit that keeps the target is not repaired', () => {
    const r = run([() => throwError(() => refusal(SCRIPT_TARGET_REFUSED_CODE))], false);
    expect(r.saves.length).toBe(0);
    expect(r.failure.status).toBe(403);
  });

  it('a second refusal reports the half-saved tap: new target, previous script, no schedule', () => {
    const second = refusal();
    const r = run([() => throwError(() => refusal(SCRIPT_TARGET_REFUSED_CODE)), () => throwError(() => second)]);
    expect(r.saves.length).toBe(1);
    expect(r.saves[0].cronExpression).toBeNull();
    const f = r.failure as RepairFailure;
    expect(f.halfSaved).toBeTrue();
    expect(f.cause).toBe(second);
    expect(HALF_SAVED_PREFIX).toContain('Saved with the new target but the previous script');
  });

  it('a failed intermediate save is reported as a save failure, with nothing half-saved', () => {
    const saveErr = { status: 403, error: { error: 'no' } };
    let failure: any = null;
    storeOrRepairTarget(
      () => throwError(() => refusal(SCRIPT_TARGET_REFUSED_CODE)),
      () => throwError(() => saveErr),
      config,
      true
    ).subscribe({ error: e => (failure = e) });
    expect(failure.halfSaved).toBeFalse();
    expect(failure.saveFailed).toBeTrue();
    expect(failure.cause).toBe(saveErr);
  });
});
