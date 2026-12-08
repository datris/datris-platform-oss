package ai.datris.audit

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.policy.FakePendingActionCollection
import ai.datris.util.MongoDBUtil
import com.mongodb.client.{FindIterable, MongoCollection, MongoCursor, MongoDatabase}
import jakarta.servlet.http.{HttpServletRequest, HttpServletResponse}
import org.bson.conversions.Bson
import org.bson.types.ObjectId
import org.bson.{BsonDocument, Document}
import org.mockito.ArgumentMatchers.{any, anyInt, anyString}
import org.mockito.Mockito.{mock, when}
import org.mockito.invocation.InvocationOnMock
import org.springframework.web.bind.annotation.RequestParam

import scala.collection.JavaConverters._
import scala.collection.mutable

/** The read side of the audit log over memory, for
  * plans/stories/approval-replay-audit-actor.md (Acceptance: the
  * `approvalId=` / `requester=` filters and the CSV columns).
  *
  * SEAM (named by these specs, not by the story): `AuditLogIO` reads its
  * collection through
  * {{{
  * object AuditLogIO {
  *   /** null = the package NoSQLDbUtil (Mongo); specs set an in-memory one. */
  *   @volatile private[datris] var dbOverride: MongoDBUtil = null
  * }
  * }}}
  * the same shape as `PendingActionIO.dbOverride`. It is set reflectively so
  * the test tree compiles before the seam exists; [[install]] answers false
  * when it does not.
  *
  * The fake holds stored audit documents (`_id` an ObjectId, as the writer
  * thread mints them) and answers `find(filter).sort(_id desc).limit(n)`.
  * Filters are evaluated by [[FakePendingActionCollection.matches]]: field
  * equality on dotted paths, `$and`, `$or`, `$eq`, `$ne`, `$exists`, `$in`;
  * any other operator throws, so a filter the fake does not understand
  * fails the spec instead of passing it. */
class AuditLogReadFake {

    private val docs = mutable.ArrayBuffer[Document]()
    private val evaluator = new FakePendingActionCollection
    val filters: mutable.ArrayBuffer[BsonDocument] = mutable.ArrayBuffer()

    /** An entry as the writer stores it: [[AuditEntry.toDocument]] plus an `_id`. */
    def add(e: AuditEntry): Document = addDoc(e.toDocument)

    def addDoc(d: Document): Document = synchronized {
        val c = new Document(d)
        if (!c.containsKey("_id")) c.put("_id", new ObjectId())
        docs += c
        c
    }

    def all: List[Document] = synchronized(docs.toList)

    private def find(filter: Bson): FindIterable[Document] = {
        val f = Option(filter).map(_.toBsonDocument()).getOrElse(new BsonDocument())
        synchronized(filters += f)
        var limit = 0
        def results(): List[Document] = synchronized {
            val hits = docs.toList.filter(d => evaluator.matches(d.toBsonDocument(), f))
            val newestFirst = hits.sortBy(_.getObjectId("_id")).reverse
            if (limit > 0) newestFirst.take(limit) else newestFirst
        }
        val it = mock(classOf[FindIterable[_]]).asInstanceOf[FindIterable[Document]]
        when(it.limit(anyInt())).thenAnswer { (i: InvocationOnMock) => limit = i.getArgument[Int](0); it }
        when(it.sort(any(classOf[Bson]))).thenAnswer((_: InvocationOnMock) => it)
        when(it.first()).thenAnswer((_: InvocationOnMock) => results().headOption.orNull)
        when(it.iterator()).thenAnswer { (_: InvocationOnMock) =>
            val rows = results().iterator
            val c = mock(classOf[MongoCursor[_]]).asInstanceOf[MongoCursor[Document]]
            when(c.hasNext).thenAnswer((_: InvocationOnMock) => rows.hasNext)
            when(c.next()).thenAnswer((_: InvocationOnMock) => rows.next())
            c
        }
        it
    }

    val collection: MongoCollection[Document] = {
        val c = mock(classOf[MongoCollection[_]]).asInstanceOf[MongoCollection[Document]]
        when(c.find(any(classOf[Bson]))).thenAnswer((i: InvocationOnMock) => find(i.getArgument[Bson](0)))
        when(c.find()).thenAnswer((_: InvocationOnMock) => find(new BsonDocument()))
        c
    }

    val database: MongoDatabase = {
        val db = mock(classOf[MongoDatabase])
        when(db.getCollection(anyString())).thenReturn(collection)
        db
    }
}

object AuditLogReadFake {

    private def setter = AuditLogIO.getClass.getMethods.find(_.getName == "dbOverride_$eq")

    /** True when `AuditLogIO.dbOverride` exists (and is now set to `fake`). */
    def install(fake: AuditLogReadFake): Boolean =
        setter match {
            case Some(m) => m.invoke(AuditLogIO, new MongoDBUtil(fake.database)); true
            case None => false
        }

    def uninstall(): Unit = setter.foreach(_.invoke(AuditLogIO, null))

    val SeamMissing: String =
        "AuditLogIO.dbOverride (a MongoDBUtil, null = Mongo, as PendingActionIO.dbOverride) does not exist: the audit-log read specs need it"

    /** Calls a controller method whose `@RequestParam`s are bound by name
      * from `params` (absent = null, as Spring binds a missing optional
      * parameter), with `request` / `response` for the servlet arguments.
      * Fails naming the parameter when `required` names one the method does
      * not take (the story adds `requester` and `approvalId`). */
    def invoke(
        target: AnyRef,
        name: String,
        params: Map[String, String],
        request: HttpServletRequest = null,
        response: HttpServletResponse = null
    ): AnyRef = {
        val m = target.getClass.getMethods.find(_.getName == name).getOrElse(throw new NoSuchMethodException(name))
        val names = paramNames(target, name)
        val missing = params.keySet.diff(names.toSet)
        if (missing.nonEmpty) throw new MissingParam(name + " has no @RequestParam " + missing.mkString(", ") + " (has " + names.mkString(", ") + ")")
        val args: Array[AnyRef] = m.getParameters.zip(m.getParameterAnnotations).map { case (p, anns) =>
            anns.collectFirst { case rp: RequestParam => if (rp.name().nonEmpty) rp.name() else rp.value() } match {
                case Some(n) =>
                    params.get(n) match {
                        case Some(v) if p.getType == classOf[Integer] => Integer.valueOf(v)
                        case Some(v) => v
                        case None => null
                    }
                case None =>
                    if (classOf[HttpServletRequest].isAssignableFrom(p.getType)) request
                    else if (classOf[HttpServletResponse].isAssignableFrom(p.getType)) response
                    else null
            }
        }
        m.invoke(target, args: _*)
    }

    final class MissingParam(msg: String) extends RuntimeException(msg)

    /** The `@RequestParam` names of a controller method, in order. */
    def paramNames(target: AnyRef, name: String): Seq[String] = {
        val m = target.getClass.getMethods.find(_.getName == name).getOrElse(throw new NoSuchMethodException(name))
        m.getParameterAnnotations.toSeq.flatMap(_.collectFirst { case rp: RequestParam => if (rp.name().nonEmpty) rp.name() else rp.value() })
    }

    /** The documents of a list answer, as JSON objects. */
    def entriesOf(body: String): List[com.google.gson.JsonObject] =
        com.google.gson.JsonParser.parseString(body).getAsJsonObject.getAsJsonArray("entries").asScala.toList.map(_.getAsJsonObject)
}
