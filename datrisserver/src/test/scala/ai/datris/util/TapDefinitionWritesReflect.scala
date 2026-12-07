package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{EntityVersion, TapConfig}
import com.google.gson.{Gson, JsonParser}

import java.lang.reflect.{InvocationTargetException, Method}
import java.util.concurrent.locks.ReentrantLock

/** Calls the members plans/stories/tap-definition-writes-serialised.md adds,
  * by name, so its specs compile before those members exist (the
  * [[TapWritesReflect]] pattern). A missing member fails only the test that
  * needs it, with an AssertionError naming the member and the shape the specs
  * expect. Once the members exist these calls keep working unchanged.
  *
  * Also [[TapLockProbe]]: whether the calling thread holds a tap's lock or the
  * catalog lock, read from the lock objects themselves (no timing). */
private[datris] object TapDefinitionWritesReflect {

    private val Story = "plans/stories/tap-definition-writes-serialised.md"

    /** The Scala object `fqcn`, or an AssertionError naming it. */
    def module(fqcn: String): AnyRef =
        try Class.forName(fqcn + "$").getField("MODULE$").get(null)
        catch {
            case _: ClassNotFoundException => throw new AssertionError("no object " + fqcn + " (added by " + Story + ")")
        }

    private def matches(m: Method, name: String): Boolean = m.getName == name || m.getName.endsWith("$$" + name)

    private def boxed(c: Class[_]): Class[_] =
        if (!c.isPrimitive) c
        else if (c == classOf[Int]) classOf[java.lang.Integer]
        else if (c == classOf[Long]) classOf[java.lang.Long]
        else if (c == classOf[Boolean]) classOf[java.lang.Boolean]
        else c

    private def accepts(m: Method, args: Seq[AnyRef]): Boolean =
        m.getParameterCount == args.size && m.getParameterTypes.toSeq.zip(args).forall { case (p, a) =>
            a == null && !p.isPrimitive || a != null && boxed(p).isAssignableFrom(a.getClass)
        }

    /** Invoke member `name` of `target` with `args`, rethrowing what it threw. */
    def call(target: AnyRef, name: String, shape: String, args: AnyRef*): AnyRef = {
        val found = (target.getClass.getDeclaredMethods.toSeq ++ target.getClass.getMethods.toSeq).filter(m => matches(m, name) && accepts(m, args))
        if (found.isEmpty)
            throw new AssertionError(target.getClass.getName.stripSuffix("$") + " has no member " + name + shape + " (added by " + Story + ")")
        val m = found.head
        m.setAccessible(true)
        try m.invoke(target, args: _*)
        catch { case e: InvocationTargetException => throw e.getCause }
    }

    // ---------------------------------------------------------------- Part 1: TapConfigIO

    /** {{{
      * def createVersionedWith(tap: TapConfig, changeNote: String, actor: String,
      *                         readTap: String => TapConfig, write: TapConfig => Unit,
      *                         latestVersion: String => Int, append: EntityVersion => Unit,
      *                         afterWrite: String => Unit): Option[TapConfig]
      * }}}
      * [[TapConfigIO.writeVersionedWith]] made create-if-absent: under
      * `withTapLock(tap.name)` the tap is read; a stored tap of that name
      * answers None and nothing is written, appended, settled or cleaned up;
      * else exactly what writeVersionedWith does (TapScriptAuthor.settle
      * included), Some(the written tap). `createVersioned(tap, note, actor)`
      * is it over the real store. */
    def createVersionedWith(
        tap: TapConfig,
        changeNote: String,
        actor: String,
        readTap: String => TapConfig,
        write: TapConfig => Unit,
        latestVersion: String => Int,
        append: EntityVersion => Unit,
        afterWrite: String => Unit
    ): Option[TapConfig] =
        call(
            TapConfigIO,
            "createVersionedWith",
            "(tap: TapConfig, changeNote: String, actor: String, readTap: String => TapConfig, write: TapConfig => Unit, " +
                "latestVersion: String => Int, append: EntityVersion => Unit, afterWrite: String => Unit): Option[TapConfig]",
            tap,
            changeNote,
            actor,
            readTap,
            write,
            latestVersion,
            append,
            afterWrite
        ).asInstanceOf[Option[TapConfig]]

    /** {{{
      * def updateIfSame[T](tapName: String, expected: TapConfig, read: String => TapConfig = <real read>)
      *                    (still: TapConfig => Boolean)(write: TapConfig => T): Either[String, T]
      * }}}
      * The locked single-field helper of N3 and N4. Under
      * `withTapLock(tapName)`: the tap is read; nothing stored -> Left("missing");
      * a different tap stored (`!sameTap(expected, stored)`) -> Left("replaced");
      * another owner than `expected`'s, or `still(stored)` false ->
      * Left("changed"); otherwise Right(write(stored)) (`write` runs on the
      * tap read under the lock, inside the lock). */
    def updateIfSame[T](tapName: String, expected: TapConfig, read: String => TapConfig)(still: TapConfig => Boolean)(
        write: TapConfig => T
    ): Either[String, T] =
        call(
            TapConfigIO,
            "updateIfSame",
            "[T](tapName: String, expected: TapConfig, read: String => TapConfig)(still: TapConfig => Boolean)(write: TapConfig => T): Either[String, T]",
            tapName,
            expected,
            read,
            still,
            write
        ).asInstanceOf[Either[String, T]]

    /** {{{ object EntityVersionAPIController { def sameRestoreTarget(checked: TapConfig, locked: TapConfig): Boolean } }}}
      * Pure: both null, or the same tap (`sameTap`), `sameTapGuardState` and the same `targetPipeline`. */
    def sameRestoreTarget(checked: TapConfig, locked: TapConfig): Boolean =
        call(
            module("ai.datris.api.EntityVersionAPIController"),
            "sameRestoreTarget",
            "(checked: TapConfig, locked: TapConfig): Boolean",
            checked,
            locked
        ).asInstanceOf[java.lang.Boolean].booleanValue()

    // ---------------------------------------------------------------- Part 2: running mark

    private val gson = new Gson

    /** The stored `lastRunInstance` of `t` (null when absent), read through
      * Gson so this compiles before the field exists. */
    def instanceOf(t: TapConfig): String =
        if (t == null) null
        else {
            val e = JsonParser.parseString(gson.toJson(t)).getAsJsonObject.get("lastRunInstance")
            if (e == null || e.isJsonNull) null else e.getAsString
        }

    /** `t` with `lastRunInstance = id`, built through Gson. Fails when the
      * field does not exist (Gson drops an unknown property). */
    def withInstance(t: TapConfig, id: String): TapConfig = {
        val o = JsonParser.parseString(gson.toJson(t)).getAsJsonObject
        if (id == null) o.remove("lastRunInstance") else o.addProperty("lastRunInstance", id)
        val out = gson.fromJson(o, classOf[TapConfig])
        if (id != null && instanceOf(out) != id) throw new AssertionError("TapConfig has no field lastRunInstance (added by " + Story + ", Decision 5)")
        out
    }

    /** {{{ object TapRunInstance { val id: String } }}} a random id per JVM, fixed for its life. */
    def thisInstance: String = call(module("ai.datris.util.TapRunInstance"), "id", ": String").asInstanceOf[String]

    /** {{{
      * object TapRunner {
      *   // the in-memory registry `liveRuns` of this process's runs in progress (a count per tap: runs may overlap)
      *   private[util] def registerLiveRun(tapName: String): Unit
      *   private[util] def unregisterLiveRun(tapName: String): Unit
      *   private[util] def isLive(tapName: String): Boolean
      * }
      * }}} */
    def registerLiveRun(tapName: String): Unit = { call(TapRunner, "registerLiveRun", "(tapName: String): Unit", tapName); () }
    def unregisterLiveRun(tapName: String): Unit = { call(TapRunner, "unregisterLiveRun", "(tapName: String): Unit", tapName); () }
    def isLive(tapName: String): Boolean = call(TapRunner, "isLive", "(tapName: String): Boolean", tapName).asInstanceOf[java.lang.Boolean].booleanValue()

    private def reset: AnyRef = module("ai.datris.util.TapRunningReset")

    /** {{{ object TapRunningReset { val RestartMessage: String } }}} */
    def restartMessage: String = call(reset, "RestartMessage", ": String").asInstanceOf[String]

    /** {{{
      * object TapRunningReset {
      *   def atStartup(): Unit                     // production: every stored tap, the real store
      *   def onTick(taps: Seq[TapConfig]): Unit    // production: the real store
      *   /** The startup rule over seams: a tap marked running whose mark carries
      *     * another instance's id or none is reset (TapConfigIO.updateStored(name, read, write),
      *     * written only when the stored mark is still the one seen: status,
      *     * lastRunTime and instance). Names of the taps reset. */
      *   private[util] def atStartupWith(taps: Seq[TapConfig], read: String => TapConfig, write: TapConfig => Unit): Seq[String]
      *   /** The tick rule over seams: only a mark carrying TapRunInstance.id with
      *     * no live run of that tap (TapRunner.isLive), checked again under the lock. */
      *   private[util] def onTickWith(taps: Seq[TapConfig], read: String => TapConfig, write: TapConfig => Unit): Seq[String]
      * }
      * }}} */
    def atStartupWith(taps: Seq[TapConfig], read: String => TapConfig, write: TapConfig => Unit): Seq[String] =
        call(
            reset,
            "atStartupWith",
            "(taps: Seq[TapConfig], read: String => TapConfig, write: TapConfig => Unit): Seq[String]",
            taps.toList,
            read,
            write
        ).asInstanceOf[Seq[String]]

    def onTickWith(taps: Seq[TapConfig], read: String => TapConfig, write: TapConfig => Unit): Seq[String] =
        call(
            reset,
            "onTickWith",
            "(taps: Seq[TapConfig], read: String => TapConfig, write: TapConfig => Unit): Seq[String]",
            taps.toList,
            read,
            write
        ).asInstanceOf[Seq[String]]

    // ---------------------------------------------------------------- Part 3: startup seed

    /** {{{
      * object VersionBackfill {
      *   /** seedTaps over seams: for each tap, under TapConfigIO.withTapLock(tap.name),
      *     * latestVersion == 0 then append the seed (version max(tap.version, 1),
      *     * note "(seeded from pre-versioning state)", createdBy "system"); a
      *     * failure seeding one tap is logged and the next tap is seeded.
      *     * Returns how many were seeded. */
      *   private[util] def seedTapsWith(taps: Seq[TapConfig], latestVersion: String => Int, append: EntityVersion => Unit): Int
      * }
      * }}} */
    def seedTapsWith(taps: Seq[TapConfig], latestVersion: String => Int, append: EntityVersion => Unit): Int =
        call(
            VersionBackfill,
            "seedTapsWith",
            "(taps: Seq[TapConfig], latestVersion: String => Int, append: EntityVersion => Unit): Int",
            taps.toList,
            latestVersion,
            append
        ).asInstanceOf[java.lang.Integer].intValue()
}

/** Whether the calling thread holds a lock, read from the lock objects
  * (`TapConfigIO.tapLocks`, `CatalogOps.catalogLock`). Deterministic: no
  * probe thread, no wait. Fails with a plain message if the lock storage
  * is renamed. */
private[datris] object TapLockProbe {

    private def field(target: AnyRef, name: String): AnyRef = {
        val f = target.getClass.getDeclaredFields
            .find(f => f.getName == name || f.getName.endsWith("$$" + name))
            .getOrElse(throw new AssertionError(target.getClass.getName + " has no field " + name + " (TapLockProbe reads it)"))
        f.setAccessible(true)
        f.get(target)
    }

    private def tapLocks: java.util.concurrent.ConcurrentHashMap[String, ReentrantLock] =
        field(TapConfigIO, "tapLocks").asInstanceOf[java.util.concurrent.ConcurrentHashMap[String, ReentrantLock]]

    /** The calling thread holds the lock of tap `name`. */
    def tapHeld(name: String): Boolean = Option(tapLocks.get(name)).exists(_.isHeldByCurrentThread)

    /** The names of the tap locks the calling thread holds. */
    def tapsHeld: Set[String] = {
        import scala.collection.JavaConverters._
        tapLocks.asScala.collect { case (n, l) if l.isHeldByCurrentThread => n }.toSet
    }

    /** The calling thread holds the catalog lock. */
    def catalogHeld: Boolean = field(CatalogOps, "catalogLock").asInstanceOf[ReentrantLock].isHeldByCurrentThread
}
