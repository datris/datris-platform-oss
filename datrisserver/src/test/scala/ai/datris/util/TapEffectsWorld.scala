package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{TapConfig, TapRunLog}

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList}

/** In-memory tap and tap-state stores behind a `TapRunner.Effects` built as
  * a dynamic proxy, for the specs of plans/stories/tap-writes-serialised.md.
  * A proxy (rather than a Scala fake) answers the Effects members that story
  * adds (`updateRunState`, `readStateRow`, `commitStateIfUnchanged`) without
  * referring to them at compile time, so the specs compile before and after
  * they exist. Every call is answered as production answers it, over these
  * maps:
  *  - `writeTap(t)`: `TapConfigIO.writeRunStateWith(t, read, write)` (what
  *    `ProductionEffects.writeTap` does);
  *  - `updateRunState(tap, delta)`: `TapConfigIO.updateRunState(tap, read, write)(delta)`;
  *  - `commitState(s)`: a blind put (what `TapStateIO.write` does);
  *  - `commitStateIfUnchanged(expected, next, tap)`:
  *    `TapStateIO.commitIfUnchanged(expected, next, tap, readRow, writeRow, readTap)`.
  * `duringScript` runs inside the script (`TapScriptRunner.executeOverride`),
  * i.e. after the run read the tap and its state and before it writes its
  * outcome: what another writer does while the tap is running. */
private[util] class TapEffectsWorld(initial: Seq[TapConfig], initialStates: Seq[TapState] = Nil) {
    val taps = new ConcurrentHashMap[String, TapConfig]()
    initial.foreach(t => taps.put(t.name, t))
    val states = new ConcurrentHashMap[String, TapState]()
    initialStates.foreach(s => states.put(s.name, s))

    val calls = new CopyOnWriteArrayList[String]()
    val wholeWrites = new CopyOnWriteArrayList[TapConfig]()
    val deltas = new CopyOnWriteArrayList[(TapConfig, TapConfig => TapConfig)]()
    val blindCommits = new CopyOnWriteArrayList[TapState]()
    val expectedRows = new CopyOnWriteArrayList[Option[TapState]]()
    val runLogs = new CopyOnWriteArrayList[TapRunLog]()

    val readTap: String => TapConfig = n => taps.get(n)
    val writeTapDoc: TapConfig => Unit = t => { taps.put(t.name, t); () }
    val readRow: String => TapState = n => states.get(n)
    val writeRow: TapState => Unit = s => { states.put(s.name, s); () }

    private val handler = new InvocationHandler {
        override def invoke(proxy: Any, m: Method, args: Array[AnyRef]): AnyRef = {
            val a: Array[AnyRef] = if (args == null) Array.empty[AnyRef] else args
            m.getName match {
                case "toString" => "TapEffectsWorld"
                case "hashCode" => Integer.valueOf(System.identityHashCode(this))
                case "equals" => java.lang.Boolean.valueOf(a(0).asInstanceOf[AnyRef] eq proxy.asInstanceOf[AnyRef])
                case n =>
                    calls.add(n)
                    n match {
                        case "writeTap" =>
                            val t = a(0).asInstanceOf[TapConfig]
                            wholeWrites.add(t)
                            TapConfigIO.writeRunStateWith(t, readTap, writeTapDoc)
                            null
                        case "updateRunState" =>
                            val t = a(0).asInstanceOf[TapConfig]
                            val delta = a(1).asInstanceOf[TapConfig => TapConfig]
                            deltas.add((t, delta))
                            TapWritesReflect.updateRunState(t, readTap, writeTapDoc)(delta)
                            null
                        case "readState" => Option(states.get(a(0).asInstanceOf[String])).map(_.state).orNull
                        case "readStateRow" => states.get(a(0).asInstanceOf[String])
                        case "commitState" =>
                            val s = a(0).asInstanceOf[TapState]
                            blindCommits.add(s)
                            states.put(s.name, s)
                            null
                        case "commitStateIfUnchanged" =>
                            val expected = a(0).asInstanceOf[TapState]
                            expectedRows.add(Option(expected))
                            java.lang.Boolean.valueOf(
                                TapWritesReflect.commitIfUnchanged(
                                    expected,
                                    a(1).asInstanceOf[TapState],
                                    a(2).asInstanceOf[TapConfig],
                                    readRow,
                                    writeRow,
                                    readTap
                                )
                            )
                        case "writeRunLog" => runLogs.add(a(0).asInstanceOf[TapRunLog]); null
                        case "readPipeline" => null
                        case "submit" => "pt-1"
                        case "resolveOwner" => ai.datris.auth.TapPrincipal.Full
                        case "resolveLastEditor" => Nil
                        // plans/stories/tap-script-author-field.md: the run asks who
                        // last changed the code; these taps record no author.
                        case "resolveScriptAuthor" => Nil
                        case other => throw new AssertionError("unexpected TapRunner.Effects call: " + other)
                    }
            }
        }
    }

    val effects: TapRunner.Effects =
        Proxy.newProxyInstance(classOf[TapRunner.Effects].getClassLoader, Array[Class[_]](classOf[TapRunner.Effects]), handler).asInstanceOf[TapRunner.Effects]

    @volatile var duringScript: () => Unit = () => ()

    /** Run `tap` in `mode` with this world's effects; the script answers `result`. */
    def run(tap: TapConfig, result: TapScriptResult, mode: String = "run", trigger: String = "manual"): TapScriptResult = {
        val savedEffects = TapRunner.effects
        val savedExec = TapScriptRunner.executeOverride
        TapRunner.effects = effects
        TapScriptRunner.executeOverride = (_: TapConfig, _: String, _: String) => { duringScript(); result }
        try TapRunner.run(tap, mode = mode, trigger = trigger, scriptOverride = "# spec\n")
        finally {
            TapRunner.effects = savedEffects
            TapScriptRunner.executeOverride = savedExec
        }
    }
}
