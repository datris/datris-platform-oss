package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{CodeRepoConfig, TapConfig}

import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}

/** Reaches the members plans/stories/tap-repository-script-guard-enforced.md
  * adds, by name, so its specs compile before those members exist (the
  * [[TapDefinitionWritesReflect]] pattern). A missing member fails only the
  * test that needs it, with an AssertionError naming the member and the
  * shape the specs expect. Once the members exist these calls keep working
  * unchanged.
  *
  * The seams:
  * {{{
  * object TapRunner {
  *   trait Effects {
  *     /** The enabled code repository configuration, read at most once per
  *       * run and only for a tap with TapReferenceRules.effectiveRepo
  *       * defined. Default: CodeRepoConfigIO.readEnabled(). May throw. */
  *     def enabledRepo(): Option[CodeRepoConfig] = CodeRepoConfigIO.readEnabled()
  *   }
  *   /** Some(run error) when a run that reads the stored script would read a
  *     * repository script outside the tap script area; None for an HTTP tap,
  *     * a built-in tap, a genuine placeholder, an empty scriptRepoPath and a
  *     * disabled repository (enabledRepo None). The second argument is the
  *     * enabled configuration, as an Option or as a thunk read only for a
  *     * repository tap; an optional trailing String (the run's
  *     * scriptOverride) is passed null. */
  *   def scriptAreaRefusal(tap: TapConfig, enabledRepo: Option[CodeRepoConfig]): Option[String]
  *   //   or (tap: TapConfig, enabledRepo: () => Option[CodeRepoConfig]): Option[String]
  * }
  * case class TapScriptResult(..., scriptOutsideArea: Boolean = false)
  * }}}
  * The run spec builds `TapRunner.Effects` as a dynamic proxy so it can
  * answer `enabledRepo` before the trait declares it: every abstract member
  * is answered by the spec, every other member runs its trait default. */
private[datris] object TapRepositoryGuardReflect {

    val Story = "plans/stories/tap-repository-script-guard-enforced.md"

    private def matches(m: Method, name: String): Boolean = m.getName == name || m.getName.endsWith("$$" + name)

    /** `TapRunner.Effects.enabledRepo()` when declared. */
    def effectsHasEnabledRepo: Boolean =
        classOf[TapRunner.Effects].getMethods.exists(m => m.getName == "enabledRepo" && m.getParameterCount == 0)

    private def refusalMethod: Option[Method] = {
        val cls = TapRunner.getClass
        (cls.getDeclaredMethods.toSeq ++ cls.getMethods.toSeq).find { m =>
            matches(m, "scriptAreaRefusal") && (m.getParameterCount == 2 || m.getParameterCount == 3) &&
            m.getParameterTypes()(0) == classOf[TapConfig]
        }
    }

    private def flagMethod: Option[Method] =
        classOf[TapScriptResult].getMethods.find(m => m.getName == "scriptOutsideArea" && m.getParameterCount == 0)

    /** The seams not present yet, each with its expected shape. */
    def missing: Seq[String] =
        (if (effectsHasEnabledRepo) Nil else Seq("TapRunner.Effects.enabledRepo(): Option[CodeRepoConfig]")) ++
            (if (refusalMethod.isDefined) Nil
             else Seq("TapRunner.scriptAreaRefusal(tap: TapConfig, enabledRepo: Option[CodeRepoConfig] or () => Option[CodeRepoConfig]): Option[String]")) ++
            (if (flagMethod.isDefined) Nil else Seq("TapScriptResult.scriptOutsideArea: Boolean"))

    /** Fails now, naming every missing seam (so a run that would otherwise
      * reach the live store is never started before the guard exists). */
    def requireSeams(): Unit =
        if (missing.nonEmpty) throw new AssertionError("missing (added by " + Story + "): " + missing.mkString("; "))

    /** `TapRunner.scriptAreaRefusal(tap, enabledRepo)`. `repo` is called at
      * most once, and only when the member takes the configuration itself
      * (an Option) or calls the thunk it is given. */
    def scriptAreaRefusal(tap: TapConfig, repo: () => Option[CodeRepoConfig]): Option[String] = {
        val m = refusalMethod.getOrElse(
            throw new AssertionError(
                "TapRunner has no member scriptAreaRefusal(tap: TapConfig, enabledRepo: Option[CodeRepoConfig] or () => Option[CodeRepoConfig]): Option[String] (added by " +
                    Story + ")"
            )
        )
        val second: AnyRef = m.getParameterTypes()(1) match {
            case p if classOf[scala.Function0[_]].isAssignableFrom(p) => repo
            case p if classOf[Option[_]].isAssignableFrom(p) => repo()
            case p => throw new AssertionError("scriptAreaRefusal's second parameter is " + p.getName + ", expected Option[CodeRepoConfig] or a thunk")
        }
        val args: Seq[AnyRef] = if (m.getParameterCount == 3) Seq(tap, second, null) else Seq(tap, second)
        m.setAccessible(true)
        try m.invoke(TapRunner, args: _*).asInstanceOf[Option[String]]
        catch { case e: InvocationTargetException => throw e.getCause }
    }

    /** `result.scriptOutsideArea`. */
    def scriptOutsideArea(result: TapScriptResult): Boolean = {
        val m = flagMethod.getOrElse(throw new AssertionError("TapScriptResult has no field scriptOutsideArea: Boolean (added by " + Story + ")"))
        m.invoke(result).asInstanceOf[java.lang.Boolean].booleanValue()
    }

    /** A `TapRunner.Effects` whose members `answer` handles by name: Some(v)
      * is the member's result (Some(null) for a Unit member), None runs the
      * trait's default (an abstract member answered None fails the test). */
    def effects(answer: (String, Array[AnyRef]) => Option[AnyRef]): TapRunner.Effects =
        Proxy
            .newProxyInstance(
                classOf[TapRunner.Effects].getClassLoader,
                Array[Class[_]](classOf[TapRunner.Effects]),
                new InvocationHandler {
                    override def invoke(proxy: AnyRef, m: Method, args: Array[AnyRef]): AnyRef = {
                        val a = Option(args).getOrElse(Array.empty[AnyRef])
                        m.getName match {
                            case "toString" if a.isEmpty => "TapRepositoryGuardEffects"
                            case "hashCode" if a.isEmpty => Int.box(System.identityHashCode(proxy))
                            case "equals" if a.length == 1 => Boolean.box(proxy eq a(0))
                            case name =>
                                answer(name, a) match {
                                    case Some(v) => v
                                    case None =>
                                        if (m.isDefault) InvocationHandler.invokeDefault(proxy, m, a: _*)
                                        else throw new AssertionError("unexpected TapRunner.Effects call: " + name)
                                }
                        }
                    }
                }
            )
            .asInstanceOf[TapRunner.Effects]
}
