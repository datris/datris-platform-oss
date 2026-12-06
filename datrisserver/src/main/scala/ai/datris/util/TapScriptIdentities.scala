package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.TapConfig

import java.util.concurrent.ConcurrentHashMap

/** Script identities ([[TapScriptIdentity]]) remembered by script reference,
  * so a writer can decide under a tap's lock without reading a script there
  * (plans/stories/tap-writes-serialised.md, lock order: nothing but the tap's
  * own document and state inside a tap lock). `apply` computes and remembers
  * (call it outside the lock); `known` answers only what is remembered and
  * otherwise throws [[TapScriptIdentities.Unknown]], which
  * [[TapScriptIdentities.underTapLock]] catches outside the lock to compute
  * the identity and try again. Two taps with the same script reference (the
  * reference fields and the HTTP endpoint) have the same identity. */
final class TapScriptIdentities(compute: TapConfig => Option[String]) {
    private val remembered = new ConcurrentHashMap[TapScriptIdentities.Ref, Option[String]]()

    /** The identity of `t`, computed (and remembered) when not yet known. */
    def apply(t: TapConfig): Option[String] =
        if (t == null) compute(t)
        else {
            val ref = TapScriptIdentities.ref(t)
            val held = remembered.get(ref)
            if (held != null) held
            else {
                val id = compute(t)
                remembered.put(ref, id)
                id
            }
        }

    /** The remembered identity of `t`; [[TapScriptIdentities.Unknown]] when none is. */
    val known: TapConfig => Option[String] = (t: TapConfig) =>
        if (t == null) None
        else {
            val held = remembered.get(TapScriptIdentities.ref(t))
            if (held != null) held else throw new TapScriptIdentities.Unknown(this, t)
        }
}

object TapScriptIdentities {
    private case class Ref(http: Boolean, endpointUrl: String, storage: String, path: String, repoPath: String, commitSha: String)

    private def ref(t: TapConfig): Ref = Ref(t.isHttp, t.endpointUrl, t.scriptStorage, t.scriptPath, t.scriptRepoPath, t.scriptCommitSha)

    /** Thrown by `known` for an identity not yet computed. A control throwable,
      * so no `catch { case e: Exception => }` on the way swallows it. */
    final class Unknown(val from: TapScriptIdentities, val tap: TapConfig) extends Throwable with scala.util.control.ControlThrowable

    /** How often [[underTapLock]] retries before it gives up. */
    val Attempts = 3

    /** `body` under `TapConfigIO.withTapLock(tapName)`. When it needs an
      * identity not yet computed (`known` threw), the lock is released, the
      * identity computed and `body` run again, at most [[Attempts]] times in
      * all: None when it still needed one (the tap kept changing). `body`
      * must decide before it writes anything. */
    def underTapLock[T](tapName: String)(body: => T): Option[T] = {
        var attempt = 0
        while (attempt < Attempts) {
            attempt += 1
            try return Some(TapConfigIO.withTapLock(tapName)(body))
            catch { case u: Unknown => u.from(u.tap) }
        }
        None
    }
}
