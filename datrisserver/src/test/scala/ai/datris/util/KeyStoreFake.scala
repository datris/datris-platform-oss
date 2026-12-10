package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisException, ResolvedKey}

import java.lang.reflect.{InvocationTargetException, Method}
import java.util.concurrent.CopyOnWriteArrayList
import scala.collection.JavaConverters._
import scala.collection.mutable
import scala.util.{Failure, Success, Try}

/** Story: Key and secret writes refuse to proceed when the store could not be
  * read (plans/stories/api-key-store-write-after-failed-read.md).
  *
  * An in-memory secret store standing in for Vault behind
  * `SecretMapStore.backendOverride`. Its backend is [[KeyStoreBackend]] (a
  * Java shell), so it answers `tryGetSecretMapVersioned` and `writeSecretCas`
  * and compiles before and after those members exist.
  *
  * Reads of a path marked failing behave as the real `VaultSecretsUtil` does
  * at v1.66.0: `getSecretMap` answers None (the root cause the story fixes),
  * `tryGetSecretMap` and `tryGetSecretMapVersioned` answer Failure. A path not
  * stored is a definite "not found". Every stored path carries a KV v2 style
  * version (1 on the first write, +1 per write); `writeSecretCas` with any
  * other version than the stored one (0 for an absent path) throws the story's
  * `SecretWriteConflict` and stores nothing. */
final class KeyStoreFake {

    import KeyStoreFake._

    private val lock = new Object
    private val data = mutable.LinkedHashMap[String, (Map[String, String], Long)]()
    private val failing = mutable.Map[String, ReadFailure]()
    private val refused = mutable.Map[String, Int]()
    private val lost = mutable.Set[String]()

    /** Every write or delete call the backend received, refused ones included. */
    val attempts = new CopyOnWriteArrayList[Write]()

    /** The writes and deletes that changed the store. */
    val writes = new CopyOnWriteArrayList[Write]()

    /** Every read call, (method, path). */
    val reads = new CopyOnWriteArrayList[(String, String)]()

    def seed(path: String, m: Map[String, String]): Unit = lock.synchronized {
        val v = data.get(path).map(_._2).getOrElse(0L)
        data(path) = (m, v + 1)
    }

    /** A writer outside this process (the vault CLI): bumps the version, not recorded in [[writes]]. */
    def outsideWrite(path: String, m: Map[String, String]): Unit = seed(path, m)

    def failRead(path: String, f: ReadFailure): Unit = lock.synchronized { failing(path) = f }
    def healRead(path: String): Unit = lock.synchronized { failing -= path }

    /** Writes to `path` are answered with HTTP `status` (thrown, as `writeSecret` does after Decision 3). */
    def refuseWrites(path: String, status: Int): Unit = lock.synchronized { refused(path) = status }

    /** Writes to `path` are applied, but the answer is lost (connection reset after Vault stored it). */
    def loseWriteResponses(path: String): Unit = lock.synchronized { lost += path }

    def get(path: String): Option[Map[String, String]] = lock.synchronized(data.get(path).map(_._1))
    def version(path: String): Long = lock.synchronized(data.get(path).map(_._2).getOrElse(0L))
    def snapshot: Map[String, Map[String, String]] = lock.synchronized(data.map { case (k, (m, _)) => k -> m }.toMap)

    def writesTo(path: String): List[Write] = writes.asScala.toList.filter(_.path == path)
    def attemptsTo(path: String): List[Write] = attempts.asScala.toList.filter(_.path == path)

    /** Every value stored anywhere (to prove none leaks into a response body). */
    def allValues: Set[String] = lock.synchronized(data.values.flatMap(_._1.values).filter(_.length >= 6).toSet)

    private def readFailure(path: String): Option[ReadFailure] = lock.synchronized(failing.get(path))

    private def doWrite(op: String, path: String, m: Map[String, String], cas: Option[Long]): Unit = lock.synchronized {
        val w = Write(op, path, m, cas)
        attempts.add(w)
        refused.get(path).foreach(st => throw new DatrisException("Vault write returned HTTP " + st))
        cas.foreach { expected =>
            val current = data.get(path).map(_._2).getOrElse(0L)
            if (current != expected) throw KeyStoreReflect.newConflict("check-and-set parameter did not match the current version")
        }
        if (op == "delete") data -= path
        else data(path) = (m, data.get(path).map(_._2).getOrElse(0L) + 1)
        writes.add(w)
        if (lost.contains(path)) throw new java.io.IOException("Connection reset by peer: http://vault.internal:8200/v1/secret/data/" + path)
    }

    private def javaMap(m: Map[String, String]): java.util.Map[String, String] = {
        val j = new java.util.LinkedHashMap[String, String]()
        m.foreach { case (k, v) => j.put(k, v) }
        j
    }

    private def versionedJavaShape: Boolean =
        classOf[SecretsManagerUtility].getMethods.find(_.getName == "tryGetSecretMapVersioned")
            .exists(_.getGenericReturnType.getTypeName.contains("java.util.Map"))

    private def handle(method: String, args: Array[AnyRef]): AnyRef = {
        val a: Seq[AnyRef] = if (args == null) Nil else args.toSeq
        method match {
            case "getSecretMap" =>
                val p = a.head.asInstanceOf[String]
                reads.add("getSecretMap" -> p)
                if (readFailure(p).isDefined) None // v1.66.0 VaultSecretsUtil: any failure reads as absent
                else get(p).map(javaMap)
            case "tryGetSecretMap" =>
                val p = a.head.asInstanceOf[String]
                reads.add("tryGetSecretMap" -> p)
                readFailure(p) match {
                    case Some(f) => Failure(f.error(p))
                    case None => Success(get(p).map(javaMap))
                }
            case "tryGetSecretMapVersioned" =>
                val p = a.head.asInstanceOf[String]
                reads.add("tryGetSecretMapVersioned" -> p)
                val javaShape = versionedJavaShape
                readFailure(p) match {
                    case Some(f) => Failure(f.error(p))
                    case None =>
                        val got = lock.synchronized(data.get(p))
                        Success(got.map { case (m, v) => (if (javaShape) javaMap(m) else m, java.lang.Long.valueOf(v)) })
                }
            case "listSecrets" =>
                val prefix = a.head.asInstanceOf[String] + "/"
                lock.synchronized(data.keys.filter(_.startsWith(prefix)).map(_.stripPrefix(prefix)).toList.sorted)
            case "writeSecret" =>
                doWrite("write", a.head.asInstanceOf[String], asStringMap(a(1)), None)
                null
            case "writeSecretCas" =>
                val v = a(2) match {
                    case l: java.lang.Long => l.longValue
                    case other => throw new AssertionError("writeSecretCas version of unexpected type " + other)
                }
                doWrite("write", a.head.asInstanceOf[String], asStringMap(a(1)), Some(v))
                null
            case "deleteSecret" =>
                doWrite("delete", a.head.asInstanceOf[String], Map.empty, None)
                null
            case other => throw new AssertionError("KeyStoreFake: unexpected backend call " + other)
        }
    }

    val backend: SecretsManagerUtility = new KeyStoreBackend((method: String, args: Array[AnyRef]) => handle(method, args))
}

object KeyStoreFake {

    case class Write(op: String, path: String, data: Map[String, String], cas: Option[Long])

    /** A read that could not be completed, as the real backend reports it. */
    sealed abstract class ReadFailure(val name: String) {
        def error(path: String): Throwable
        override def toString: String = name
    }

    /** Connection reset: the message carries a Vault URL and exception text, which no answer may repeat. */
    case object Error extends ReadFailure("error") {
        def error(path: String): Throwable =
            new java.io.IOException("Connection reset by peer: http://vault.internal:8200/v1/secret/data/" + path)
    }

    case object Timeout extends ReadFailure("timeout") {
        def error(path: String): Throwable = new java.net.SocketTimeoutException("Read timed out")
    }

    /** A 403 (expired/revoked token, a policy without read), classified by the real readResult. */
    case object Forbidden extends ReadFailure("forbidden") {
        def error(path: String): Throwable = VaultSecretsUtil.readResult(403, new java.util.HashMap[String, String]()).failed.get
    }

    /** A sealed or failing Vault (503). */
    case object Sealed extends ReadFailure("sealed") {
        def error(path: String): Throwable = VaultSecretsUtil.readResult(503, new java.util.HashMap[String, String]()).failed.get
    }

    val Failures: Seq[ReadFailure] = Seq(Error, Timeout, Forbidden, Sealed)

    /** Text of any of the injected failures; none may appear in an answer. */
    val LeakMarkers: Seq[String] = Seq("http://", "vault.internal", "Connection reset", "Read timed out", "HTTP 403", "HTTP 503", "secret/data")

    def asStringMap(x: AnyRef): Map[String, String] = x match {
        case j: java.util.Map[_, _] => j.asScala.toMap.map { case (k, v) => String.valueOf(k) -> String.valueOf(v) }
        case s: scala.collection.Map[_, _] => s.toMap.map { case (k, v) => String.valueOf(k) -> String.valueOf(v) }
        case other => throw new AssertionError("a secret map of unexpected type " + other)
    }

    /** The real validator's resolution over stored maps (the `resolveKey` core). */
    def resolve(apiKey: String, keys: Map[String, String], metadata: Map[String, String]): ResolvedKey =
        APIKeyValidator.resolveAgainst(apiKey, keys, metadata)
}

/** Calls the members the story adds, by name, so its specs compile before
  * those members exist (the [[TapDefinitionWritesReflect]] pattern). A missing
  * member fails only the test that needs it, with an AssertionError naming it.
  *
  * Seams (plans/stories/api-key-store-write-after-failed-read.md, Files + Steps 1-2):
  * {{{
  * object SecretMapStore {                                       // ai.datris.util
  *   // The backend every read and write of rows 1-12 goes through
  *   // (KeysAPIController incl. listKeys, SecretsAPIController.putSecret /
  *   // deleteSecret / mirrorUiKeyIntoApiKeys, RecoveryKey.ensure /
  *   // grantMissingCapabilities): this when set, else SecretsUtil.
  *   private[datris] var backendOverride: SecretsManagerUtility
  *   // Called with the path after each read, inside that path's lock.
  *   private[datris] var afterReadHook: String => Unit
  *   def update(path: String, removes: Set[String] = Set.empty)
  *             (change: Map[String, String] => Option[Map[String, String]]): <any>
  * }
  * trait SecretsManagerUtility {
  *   def tryGetSecretMapVersioned(name: String): Try[Option[(java.util.Map[String, String] | Map[String, String], Long)]]
  *   def writeSecretCas(name: String, data: java.util.Map[String, Object], version: Long): Unit
  * }
  * object VaultSecretsUtil { def writeResult(status: Int): Try[Unit] | Boolean | Unit (throwing) }
  * class StoreUnreadableException(...)   // simple name; thrown by update on a failed read
  * class SecretWriteConflict(message: String)  // simple name; ai.datris.util, .model or .api
  * }}} */
private[datris] object KeyStoreReflect {

    private val Story = "plans/stories/api-key-store-write-after-failed-read.md"

    def module(fqcn: String): AnyRef =
        try Class.forName(fqcn + "$").getField("MODULE$").get(null)
        catch {
            case _: ClassNotFoundException => throw new AssertionError("no object " + fqcn + " (added by " + Story + ")")
        }

    private def store: AnyRef = module("ai.datris.util.SecretMapStore")

    private def methods(target: AnyRef): Seq[Method] = target.getClass.getDeclaredMethods.toSeq ++ target.getClass.getMethods.toSeq

    private def named(target: AnyRef, name: String, arity: Int, shape: String): Method = {
        val found = methods(target).filter(m => (m.getName == name || m.getName.endsWith("$$" + name)) && m.getParameterCount == arity)
        if (found.isEmpty)
            throw new AssertionError(target.getClass.getName.stripSuffix("$") + " has no member " + name + shape + " (added by " + Story + ")")
        val m = found.head
        m.setAccessible(true)
        m
    }

    private def invoke(m: Method, target: AnyRef, args: AnyRef*): AnyRef =
        try m.invoke(target, args: _*)
        catch { case e: InvocationTargetException => throw e.getCause }

    /** Point SecretMapStore at `backend` (null: back to SecretsUtil). */
    def setBackend(backend: SecretsManagerUtility): Unit = {
        invoke(named(store, "backendOverride_$eq", 1, ": var backendOverride: SecretsManagerUtility"), store, backend)
        ()
    }

    def setAfterReadHook(f: String => Unit): Unit = {
        invoke(named(store, "afterReadHook_$eq", 1, ": var afterReadHook: String => Unit"), store, f)
        ()
    }

    /** Best effort reset; never fails a test that already failed on a missing seam. */
    def reset(): Unit = {
        try setBackend(null)
        catch { case _: Throwable => () }
        try setAfterReadHook((_: String) => ())
        catch { case _: Throwable => () }
    }

    def update(path: String, removes: Set[String])(change: Map[String, String] => Option[Map[String, String]]): Unit = {
        invoke(
            named(store, "update", 3, "(path: String, removes: Set[String] = Set.empty)(change: Map[String, String] => Option[Map[String, String]])"),
            store,
            path,
            removes,
            change
        )
        ()
    }

    /** True when `VaultSecretsUtil.writeResult(status)` reports success. Accepts
      * a Try, a Boolean, or Unit-that-throws. */
    def writeSucceeds(status: Int): Boolean = {
        val m = named(VaultSecretsUtil, "writeResult", 1, "(status: Int)")
        try {
            invoke(m, VaultSecretsUtil, Integer.valueOf(status)) match {
                case t: Try[_] => t.isSuccess
                case b: java.lang.Boolean => b.booleanValue
                case _ => true
            }
        } catch {
            case _: AssertionError => throw new AssertionError("writeResult threw an AssertionError")
            case _: Throwable => false
        }
    }

    def tryGetSecretMapVersioned(util: SecretsManagerUtility, name: String): Try[Option[(Map[String, String], Long)]] = {
        val m = named(util, "tryGetSecretMapVersioned", 1, "(name: String): Try[Option[(Map, Long)]]")
        invoke(m, util, name).asInstanceOf[Try[Option[(AnyRef, AnyRef)]]].map(_.map { case (map, v) =>
            (KeyStoreFake.asStringMap(map), v.asInstanceOf[java.lang.Number].longValue)
        })
    }

    def writeSecretCas(util: SecretsManagerUtility, name: String, data: Map[String, String], version: Long): Unit = {
        val m = named(util, "writeSecretCas", 3, "(name: String, data: java.util.Map[String, Object], version: Long)")
        val dataArg: AnyRef =
            if (m.getParameterTypes()(1).isAssignableFrom(classOf[java.util.LinkedHashMap[_, _]])) {
                val j = new java.util.LinkedHashMap[String, Object]()
                data.foreach { case (k, v) => j.put(k, v) }
                j
            } else data
        invoke(m, util, name, dataArg, java.lang.Long.valueOf(version))
        ()
    }

    private val ExceptionPackages = Seq("ai.datris.util", "ai.datris.model", "ai.datris.api")

    private def exceptionClass(simple: String): Class[_] =
        ExceptionPackages.iterator.map(p => Try(Class.forName(p + "." + simple)).toOption).collectFirst { case Some(c) => c }
            .getOrElse(throw new AssertionError("no class " + simple + " in " + ExceptionPackages.mkString(", ") + " (added by " + Story + ")"))

    /** A SecretWriteConflict, as the backend throws it on a CAS mismatch. */
    def newConflict(message: String): Throwable = {
        val c = exceptionClass("SecretWriteConflict")
        val ctors = c.getConstructors.toSeq
        val built = ctors.find(k => k.getParameterCount == 1 && k.getParameterTypes()(0) == classOf[String]).map(_.newInstance(message))
            .orElse(ctors.find(_.getParameterCount == 0).map(_.newInstance()))
            .getOrElse(throw new AssertionError("SecretWriteConflict needs a (message: String) or no-argument constructor"))
        built.asInstanceOf[Throwable]
    }

    def isNamed(t: Throwable, simple: String): Boolean = t != null && t.getClass.getSimpleName == simple
}
