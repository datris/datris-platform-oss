package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.mongodb.{MongoClientSettings, MongoCommandException, MongoNamespace, ServerAddress}
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.{IndexModel, IndexOptions}
import org.bson.{BsonDocument, BsonInt32, BsonString, Document}
import org.bson.conversions.Bson

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.util.concurrent.TimeUnit
import scala.collection.JavaConverters._
import scala.collection.mutable

/** A stand-in for the access ledger's Mongo collection that knows only about
  * indexes (plans/stories/access-ledger-store-exact-reads.md). No Mongo.
  *
  * It answers `createIndex`, `createIndexes` and `dropIndex` the way MongoDB
  * does for the cases `AuditLog.ensureIndexes` relies on:
  *   - creating an index whose name exists with other options (a TTL changed,
  *     added or removed) throws MongoCommandException code 85
  *     (IndexOptionsConflict);
  *   - dropping an index that does not exist throws code 27 (IndexNotFound).
  * Any other collection method fails the test with the method's name, so a
  * spec that sees "fake collection: insertOne" knows the ledger wrote to the
  * collection where it should have used its persist seam.
  *
  * `failCreateIndex` makes every createIndex throw (a store that refuses
  * index creation at startup). */
final class FakeIndexCollection(val table: String = "test-access-ledger") {

    /** name -> (keys, expireAfterSeconds) */
    val indexes: mutable.LinkedHashMap[String, (BsonDocument, Option[Long])] = mutable.LinkedHashMap()

    @volatile var failCreateIndex: Boolean = false
    val calls: mutable.ArrayBuffer[String] = mutable.ArrayBuffer[String]()

    def ttlSeconds(name: String): Option[Long] = synchronized(indexes.get(name).flatMap(_._2))
    def has(name: String): Boolean = synchronized(indexes.contains(name))

    private def commandError(code: Int, msg: String): MongoCommandException =
        new MongoCommandException(
            new BsonDocument("ok", new BsonInt32(0)).append("code", new BsonInt32(code)).append("errmsg", new BsonString(msg)),
            new ServerAddress()
        )

    private def toBson(b: Bson): BsonDocument = b.toBsonDocument(classOf[Document], MongoClientSettings.getDefaultCodecRegistry)

    private def defaultName(keys: BsonDocument): String =
        keys.entrySet().asScala.map { e =>
            val v = e.getValue
            val s = if (v.isNumber) v.asNumber().intValue().toString else if (v.isString) v.asString().getValue else v.toString
            e.getKey + "_" + s
        }.mkString("_")

    private def create(keys: Bson, opts: IndexOptions): String = synchronized {
        calls += "createIndex"
        if (failCreateIndex) throw commandError(13, "not authorized to create an index")
        val k = toBson(keys)
        val o = Option(opts).getOrElse(new IndexOptions())
        val name = Option(o.getName).getOrElse(defaultName(k))
        val ttl = Option(o.getExpireAfter(TimeUnit.SECONDS)).map(_.longValue())
        indexes.get(name) match {
            case Some((existingKeys, existingTtl)) if existingKeys == k && existingTtl == ttl => name
            case Some(_) => throw commandError(85, "Index with name: " + name + " already exists with different options")
            case None =>
                indexes.put(name, (k, ttl))
                name
        }
    }

    private def drop(nameOrKeys: Any): Unit = synchronized {
        calls += "dropIndex"
        val name = nameOrKeys match {
            case s: String => s
            case b: Bson => defaultName(toBson(b))
            case other => throw new IllegalArgumentException("fake collection: dropIndex(" + other + ")")
        }
        if (indexes.remove(name).isEmpty) throw commandError(27, "index not found with name [" + name + "]")
    }

    val collection: MongoCollection[Document] = Proxy.newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[MongoCollection[_]]),
        new InvocationHandler {
            override def invoke(proxy: Any, m: Method, args: Array[AnyRef]): AnyRef = {
                val a: Seq[AnyRef] = Option(args).map(_.toSeq).getOrElse(Nil)
                m.getName match {
                    case "createIndex" =>
                        val keys = a.collectFirst { case b: Bson => b }.getOrElse(throw new IllegalArgumentException("createIndex without keys"))
                        val opts = a.collectFirst { case o: IndexOptions => o }.orNull
                        create(keys, opts)
                    case "createIndexes" =>
                        val models = a.collectFirst { case l: java.util.List[_] => l.asScala.toList }.getOrElse(Nil)
                        models.collect { case im: IndexModel => create(im.getKeys, im.getOptions) }.asJava
                    case "dropIndex" =>
                        drop(a.find(x => x.isInstanceOf[String] || x.isInstanceOf[Bson]).orNull)
                        null
                    case "getNamespace" => new MongoNamespace("datris", table)
                    case "toString" => "FakeIndexCollection(" + table + ")"
                    case "hashCode" => Integer.valueOf(System.identityHashCode(proxy))
                    case "equals" => java.lang.Boolean.valueOf(a.headOption.exists(_ eq proxy.asInstanceOf[AnyRef]))
                    case other =>
                        synchronized(calls += other)
                        throw new UnsupportedOperationException("fake collection: " + other)
                }
            }
        }
    ).asInstanceOf[MongoCollection[Document]]
}
