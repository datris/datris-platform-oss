package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import java.lang.reflect.{InvocationTargetException, Method}

/** Calls the members plans/stories/tap-writes-serialised.md adds
  * (`TapConfigIO.withTapLock`, `updateStored`, `updateRunState`,
  * `runFieldsOf`, `testFieldsOf`, `writeVersionedWith`, `lockWaitWarnMs`,
  * `TapStateIO.commitIfUnchanged`) by name, so the specs for that story
  * compile before those members exist, as `QuerySafetyReflect` does for the
  * query stories. A missing member fails the test that needs it with an
  * `AssertionError` naming it, instead of breaking the whole test build.
  * Once the members exist the specs may call them directly; the calls here
  * keep working unchanged. */
private[datris] object TapWritesReflect {

    def tapConfigIO: AnyRef = TapConfigIO
    def tapStateIO: AnyRef = TapStateIO

    private def matches(m: Method, name: String): Boolean = m.getName == name || m.getName.endsWith("$$" + name)

    private def boxed(c: Class[_]): Class[_] =
        if (!c.isPrimitive) c
        else if (c == classOf[Int]) classOf[java.lang.Integer]
        else if (c == classOf[Long]) classOf[java.lang.Long]
        else if (c == classOf[Boolean]) classOf[java.lang.Boolean]
        else if (c == classOf[Double]) classOf[java.lang.Double]
        else c

    private def accepts(m: Method, args: Seq[AnyRef]): Boolean =
        m.getParameterCount == args.size && m.getParameterTypes.toSeq.zip(args).forall { case (p, a) =>
            a == null && !p.isPrimitive || a != null && boxed(p).isAssignableFrom(a.getClass)
        }

    /** The member `name` of `target` taking `args`, or an AssertionError naming it. */
    def method(target: AnyRef, name: String, args: Seq[AnyRef], shape: String): Method = {
        val found = (target.getClass.getDeclaredMethods.toSeq ++ target.getClass.getMethods.toSeq).filter(m => matches(m, name) && accepts(m, args))
        if (found.isEmpty)
            throw new AssertionError(
                target.getClass.getName.stripSuffix("$") + " has no member " + name + shape + " (added by plans/stories/tap-writes-serialised.md)"
            )
        val m = found.head
        m.setAccessible(true)
        m
    }

    /** Invoke `name` on `target` with `args`, rethrowing what the member itself threw. */
    def call(target: AnyRef, name: String, shape: String, args: AnyRef*): AnyRef = {
        val m = method(target, name, args, shape)
        try m.invoke(target, args: _*)
        catch { case e: InvocationTargetException => throw e.getCause }
    }

    // ---------------------------------------------------------------- TapConfigIO

    def withTapLock[T](tapName: String)(body: => T): T =
        call(tapConfigIO, "withTapLock", "[T](tapName: String)(body: => T): T", tapName, (() => body): Function0[T]).asInstanceOf[T]

    def updateStored(tapName: String, read: String => ai.datris.model.TapConfig, write: ai.datris.model.TapConfig => Unit)(
        f: ai.datris.model.TapConfig => ai.datris.model.TapConfig
    ): Unit = {
        call(
            tapConfigIO,
            "updateStored",
            "(tapName: String, read: String => TapConfig, write: TapConfig => Unit)(f: TapConfig => TapConfig): Unit",
            tapName,
            read,
            write,
            f
        )
        ()
    }

    def updateRunState(tap: ai.datris.model.TapConfig, read: String => ai.datris.model.TapConfig, write: ai.datris.model.TapConfig => Unit)(
        delta: ai.datris.model.TapConfig => ai.datris.model.TapConfig
    ): Unit = {
        call(
            tapConfigIO,
            "updateRunState",
            "(tap: TapConfig, read: String => TapConfig, write: TapConfig => Unit)(delta: TapConfig => TapConfig): Unit",
            tap,
            read,
            write,
            delta
        )
        ()
    }

    def runFieldsOf(src: ai.datris.model.TapConfig): ai.datris.model.TapConfig => ai.datris.model.TapConfig =
        call(tapConfigIO, "runFieldsOf", "(src: TapConfig): TapConfig => TapConfig", src)
            .asInstanceOf[ai.datris.model.TapConfig => ai.datris.model.TapConfig]

    def testFieldsOf(src: ai.datris.model.TapConfig): ai.datris.model.TapConfig => ai.datris.model.TapConfig =
        call(tapConfigIO, "testFieldsOf", "(src: TapConfig): TapConfig => TapConfig", src)
            .asInstanceOf[ai.datris.model.TapConfig => ai.datris.model.TapConfig]

    def writeVersionedWith(
        tap: ai.datris.model.TapConfig,
        changeNote: String,
        actor: String,
        readTap: String => ai.datris.model.TapConfig,
        write: ai.datris.model.TapConfig => Unit,
        latestVersion: String => Int,
        append: ai.datris.model.EntityVersion => Unit,
        afterWrite: String => Unit
    ): ai.datris.model.TapConfig =
        call(
            tapConfigIO,
            "writeVersionedWith",
            "(tap: TapConfig, changeNote: String, actor: String, readTap: String => TapConfig, write: TapConfig => Unit, " +
                "latestVersion: String => Int, append: EntityVersion => Unit, afterWrite: String => Unit): TapConfig",
            tap,
            changeNote,
            actor,
            readTap,
            write,
            latestVersion,
            append,
            afterWrite
        ).asInstanceOf[ai.datris.model.TapConfig]

    def lockWaitWarnMs: Long =
        call(tapConfigIO, "lockWaitWarnMs", ": Long (a @volatile var, default 5000)").asInstanceOf[java.lang.Long].longValue()

    def setLockWaitWarnMs(ms: Long): Unit = {
        call(tapConfigIO, "lockWaitWarnMs_$eq", "_=(ms: Long) (a @volatile var, default 5000)", java.lang.Long.valueOf(ms))
        ()
    }

    // ---------------------------------------------------------------- TapStateIO

    def commitIfUnchanged(
        expected: TapState,
        next: TapState,
        tap: ai.datris.model.TapConfig,
        readRow: String => TapState,
        writeRow: TapState => Unit,
        readTap: String => ai.datris.model.TapConfig
    ): Boolean =
        call(
            tapStateIO,
            "commitIfUnchanged",
            "(expected: TapState, next: TapState, tap: TapConfig, readRow: String => TapState, writeRow: TapState => Unit, " +
                "readTap: String => TapConfig): Boolean",
            expected,
            next,
            tap,
            readRow,
            writeRow,
            readTap
        ).asInstanceOf[java.lang.Boolean].booleanValue()
}
