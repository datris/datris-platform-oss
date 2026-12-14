package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.mongodb.client.model.{Filters, ReplaceOptions}
import com.mongodb.client.{ClientSession, MongoClient, MongoDatabase}
import ai.datris.model.{DatrisEnvironment, DatrisException}
import org.bson.Document
import org.bson.json.{JsonMode, JsonWriterSettings}

import scala.collection.JavaConverters._

class MongoDBUtil(database: MongoDatabase) extends NoSQLDbUtility with SessionDateFieldWrites {

    private val jsonSettings = JsonWriterSettings.builder().outputMode(JsonMode.RELAXED).build()

    /** Every write method runs through this: after a write to the pipeline
      * config table (`PipelineConfigIO`'s, or any writer that bypassed it),
      * the access ledger's held pipeline list is dropped
      * ([[PipelineConfigIO.configsChanged]]: cheap, never throws, a no-op
      * with the ledger off). A runtime guard under the write layer, so a
      * writer that reaches the table another way is still seen. */
    private def writing[A](tableName: String)(body: => A): A =
        try body
        finally MongoDBUtil.wrote(database, tableName)

    override def getItemsKeysByKeyName(tableName: String, keyName: String): List[String] = {
        val collection = database.getCollection(tableName)
        collection.find()
            .projection(new Document(keyName, 1).append("_id", 0))
            .asScala
            .map(doc => doc.getString(keyName))
            .toList
    }

    override def getItemAttribute[T](tableName: String, keyName: String, key: String, attributeName: String): T = {
        val collection = database.getCollection(tableName)
        val doc = collection.find(Filters.eq(keyName, key)).first()
        if (doc == null)
            throw new DatrisException(s"Configuration error: item with $keyName=$key was not found in collection $tableName")
        doc.get(attributeName).asInstanceOf[T]
    }

    override def setItemNameValue(tableName: String, keyName: String, key: String, valueName: String, value: String): Unit = writing(tableName) {
        val collection = database.getCollection(tableName)
        val doc = new Document(keyName, key).append(valueName, value)
        collection.replaceOne(
            Filters.eq(keyName, key),
            doc,
            new ReplaceOptions().upsert(true)
        )
    }

    override def getItemJSON(tableName: String, keyName: String, key: String, valueName: String): Option[String] = {
        val collection = database.getCollection(tableName)
        val doc = collection.find(Filters.eq(keyName, key)).first()

        if (doc == null)
            None
        else if (valueName == null)
            Some(doc.toJson(jsonSettings))
        else {
            val value = doc.get(valueName)
            if (value == null) None
            else value match {
                case d: Document => Some(d.toJson(jsonSettings))
                case s: String => Some(s)
                case other => Some(other.toString)
            }
        }
    }

    override def putItemJSON(
        tableName: String,
        keyName: String,
        key: String,
        valueName: String,
        value: String,
        sortKeyName: String = null,
        sortKeyValue: Number = null,
        extraFields: java.util.Map[String, AnyRef] = null
    ): Unit = writing(tableName) {
        val collection = database.getCollection(tableName)
        val valueDoc = Document.parse(value)

        val doc = new Document(keyName, key)
            .append(valueName, valueDoc)

        if (sortKeyName != null)
            doc.append(sortKeyName, sortKeyValue.longValue(): java.lang.Long)

        if (extraFields != null) {
            extraFields.asScala.foreach { case (k, v) => if (v != null) doc.append(k, v) }
        }

        collection.replaceOne(
            buildKeyFilter(keyName, key, sortKeyName, sortKeyValue),
            doc,
            new ReplaceOptions().upsert(true)
        )
    }

    override def updateItemJSON(
        tableName: String,
        keyName: String,
        key: String,
        valueName: String,
        value: String,
        sortKeyName: String = null,
        sortKeyValue: Number = null
    ): Unit = writing(tableName) {
        val collection = database.getCollection(tableName)
        val valueDoc = Document.parse(value)

        val update = new Document("$set", new Document(valueName, valueDoc))

        collection.updateOne(
            buildKeyFilter(keyName, key, sortKeyName, sortKeyValue),
            update
        )
    }

    override def deleteItemJSON(tableName: String, keyName: String, key: String, sortKeyName: String = null, sortKeyValue: Number = null): Unit =
        writing(tableName) {
            val collection = database.getCollection(tableName)
            collection.deleteOne(buildKeyFilter(keyName, key, sortKeyName, sortKeyValue))
        }

    override def queryJSONItemsByKey(tableName: String, keyName: String, key: String): List[String] = {
        val collection = database.getCollection(tableName)
        collection.find(Filters.eq(keyName, key))
            .asScala
            .map(doc => doc.toJson(jsonSettings))
            .toList
    }

    override def getNewestItemByKeyAsJSON(tableName: String, keyName: String, key: String, sortField: String, fields: Seq[String]): Option[String] = {
        val collection = database.getCollection(tableName)
        val projection = new Document("_id", 0)
        fields.foreach(f => projection.append(f, 1))
        Option(
            collection.find(Filters.eq(keyName, key))
                .sort(new Document(sortField, -1))
                .limit(1)
                .projection(projection)
                .first()
        ).map(_.toJson(jsonSettings))
    }

    override def getNewestItemsByKeyAsJSON(
        tableName: String,
        keyName: String,
        key: String,
        sortField: String,
        limit: Int,
        fields: Seq[String]
    ): List[String] = {
        if (limit <= 0) return Nil
        val collection = database.getCollection(tableName)
        val projection = new Document("_id", 0)
        fields.foreach(f => projection.append(f, 1))
        collection.find(Filters.eq(keyName, key))
            .sort(new Document(sortField, -1))
            .limit(limit)
            .projection(projection)
            .asScala
            .map(_.toJson(jsonSettings))
            .toList
    }

    override def getAllItemsAsJSON(tableName: String): List[String] = {
        val collection = database.getCollection(tableName)
        collection.find()
            .asScala
            .map(doc => doc.toJson(jsonSettings))
            .toList
    }

    override def getPageOfItemsAsJSON(
        tableName: String,
        pageNbr: Int,
        maxPageSize: Int,
        sortField: String = null,
        sortDescending: Boolean = true
    ): List[String] = {
        val collection = database.getCollection(tableName)
        var query = collection.find()
        if (sortField != null)
            query = query.sort(new Document(sortField, if (sortDescending) -1 else 1))
        query.skip(pageNbr * maxPageSize)
            .limit(maxPageSize)
            .asScala
            .map(doc => doc.toJson(jsonSettings))
            .toList
    }

    /** One query: `field` `$in` `values` (sorted, so the query is the same
      * for the same set), sorted on `sortField`, skip `pageNbr` *
      * `maxPageSize`, limit `maxPageSize`. A query document is limited to
      * 16 MiB, so `values` must fit well inside it (about 60,000 names of
      * 255 bytes); a larger set is refused by the server and the read
      * throws. No query for an empty set. */
    override def getPageOfItemsWhereInAsJSON(
        tableName: String,
        field: String,
        values: Set[String],
        pageNbr: Int,
        maxPageSize: Int,
        sortField: String = null,
        sortDescending: Boolean = true
    ): List[String] = {
        if (values == null || values.isEmpty) return Nil
        val collection = database.getCollection(tableName)
        var query = collection.find(Filters.in(field, values.toSeq.sorted.asJava))
        if (sortField != null)
            query = query.sort(new Document(sortField, if (sortDescending) -1 else 1))
        query.skip(pageNbr * maxPageSize)
            .limit(maxPageSize)
            .asScala
            .map(doc => doc.toJson(jsonSettings))
            .toList
    }

    override def getItemsSinceAsJSON(tableName: String, sortField: String, sinceEpochMs: Long, maxItems: Int): List[String] = {
        val collection = database.getCollection(tableName)
        collection.find(Filters.gte(sortField, sinceEpochMs: java.lang.Long))
            .sort(new Document(sortField, -1))
            .limit(maxItems)
            .asScala
            .map(doc => doc.toJson(jsonSettings))
            .toList
    }

    override def insertJSON(tableName: String, json: String): Unit = writing(tableName) {
        val collection = database.getCollection(tableName)
        val doc = Document.parse(json)
        collection.insertOne(doc)
    }

    def insertJSON(tableName: String, json: String, session: ClientSession): Unit = writing(tableName) {
        val collection = database.getCollection(tableName)
        val doc = Document.parse(json)
        collection.insertOne(session, doc)
    }

    override def deleteAll(tableName: String): Long = writing(tableName) {
        val collection = database.getCollection(tableName)
        collection.deleteMany(new Document()).getDeletedCount
    }

    def deleteAll(tableName: String, session: ClientSession): Long = writing(tableName) {
        val collection = database.getCollection(tableName)
        collection.deleteMany(session, new Document()).getDeletedCount
    }

    override def upsertJSON(tableName: String, keyFields: java.util.List[String], json: String): Unit = writing(tableName) {
        val collection = database.getCollection(tableName)
        val doc = Document.parse(json)

        val filter = MongoDBUtil.keyFilter(doc, keyFields.asScala.toList)

        collection.replaceOne(filter, doc, new ReplaceOptions().upsert(true))
    }

    def upsertJSON(tableName: String, keyFields: java.util.List[String], json: String, session: ClientSession): Unit = writing(tableName) {
        val collection = database.getCollection(tableName)
        val doc = Document.parse(json)

        val filter = MongoDBUtil.keyFilter(doc, keyFields.asScala.toList)

        collection.replaceOne(session, filter, doc, new ReplaceOptions().upsert(true))
    }

    /** Raw collection handle for callers that need filtered / cursor queries
      * the generic trait doesn't model (the audit log's paginated reads). */
    def collection(tableName: String): com.mongodb.client.MongoCollection[Document] =
        database.getCollection(tableName)

    /** Create a TTL index on a BSON Date field. Mongo auto-deletes documents whose
      * field value is older than `expireAfterSeconds` past now. Idempotent — Mongo
      * accepts re-creation of an identical index. The field MUST be a BSON Date
      * (java.util.Date) — strings and numbers are silently ignored by the TTL monitor. */
    def ensureTtlIndex(tableName: String, fieldName: String, expireAfterSeconds: Long): Unit = {
        val collection = database.getCollection(tableName)
        val options = new com.mongodb.client.model.IndexOptions().expireAfter(expireAfterSeconds, java.util.concurrent.TimeUnit.SECONDS)
        collection.createIndex(new Document(fieldName, 1), options)
    }

    /** Insert a session-style document with a BSON Date field (`expiresAt`) so the
      * TTL index on the same field can purge it. Used by SessionStore. */
    def insertWithDateField(tableName: String, json: String, dateFieldName: String, dateValueEpochMillis: Long): Unit = writing(tableName) {
        val collection = database.getCollection(tableName)
        val doc = Document.parse(json)
        doc.put(dateFieldName, new java.util.Date(dateValueEpochMillis))
        collection.insertOne(doc)
    }

    /** Replace the one document whose `keyName` equals `key` with `json` plus a
      * BSON Date field, without inserting when none matches. The document keeps
      * its `_id`; fields absent from `json` are removed. True when a document
      * matched. Used by SessionStore (renew, and the rewrite of a session
      * stored in the earlier shape). */
    def replaceWithDateField(tableName: String, keyName: String, key: String, json: String, dateFieldName: String, dateValueEpochMillis: Long): Boolean =
        writing(tableName) {
            val collection = database.getCollection(tableName)
            val doc = Document.parse(json)
            doc.put(dateFieldName, new java.util.Date(dateValueEpochMillis))
            collection.replaceOne(Filters.eq(keyName, key), doc).getMatchedCount > 0
        }

    /** Create a unique index on `fieldName` over the documents that have the
      * field (a partial index), so documents without it never conflict.
      * Idempotent: Mongo accepts re-creation of an identical index. */
    def ensureUniqueIndexWhereExists(tableName: String, fieldName: String): Unit = {
        val collection = database.getCollection(tableName)
        val options = new com.mongodb.client.model.IndexOptions()
            .unique(true)
            .partialFilterExpression(Filters.exists(fieldName, true))
        collection.createIndex(new Document(fieldName, 1), options)
    }

    /** Create a plain (non-unique) compound index on `keys`, in order, each
      * field ascending (1) or descending (-1). Idempotent: Mongo accepts
      * re-creation of an identical index. Blocks until the build finishes
      * (MongoDB 4.2+ builds hold an exclusive lock only at the start and the
      * end, so reads and writes on the collection go on during the build). */
    def ensureCompoundIndex(tableName: String, keys: Seq[(String, Int)]): Unit = {
        val collection = database.getCollection(tableName)
        val doc = new Document()
        keys.foreach { case (field, dir) => doc.append(field, dir) }
        collection.createIndex(doc)
    }

    private def buildKeyFilter(keyName: String, key: String, sortKeyName: String, sortKeyValue: Number): org.bson.conversions.Bson = {
        if (sortKeyName != null) {
            val concreteValue: java.lang.Long = sortKeyValue.longValue()
            Filters.and(Filters.eq(keyName, key), Filters.eq(sortKeyName, concreteValue))
        } else
            Filters.eq(keyName, key)
    }
}

object MongoDBUtil {

    /** After a write to `tableName` in `database`: the pipeline config table
      * of the current environment (its table name, in its platform database)
      * drops the access ledger's held list. A write before the environment is
      * set, or to a user database, is a plain no-op (no throw and catch per
      * write). Never throws. */
    private[datris] def wrote(database: MongoDatabase, tableName: String): Unit =
        try {
            val env = DatrisEnvironment.current
            if (env != null && tableName != null && tableName == env.pipelineTableName) {
                val config = env.mongoDbConfig
                if (config != null && database != null && database.getName == config.internalDatabase)
                    PipelineConfigIO.configsChanged(tableName)
            }
        } catch { case scala.util.control.NonFatal(_) => () }

    /** The upsert's match on `keyFields`, taken from `doc`: one
      * `{field: {$eq: value}}` clause per key field (ANDed when there are
      * several), so a key value is always compared as a value, whatever it
      * holds. A key field name starting with `$` cannot name a document
      * field and is refused, as is a key field missing from the document. */
    private[util] def keyFilter(doc: Document, keyFields: Seq[String]): org.bson.conversions.Bson = {
        val clauses = keyFields.map { keyField =>
            if (keyField == null || keyField.startsWith("$"))
                throw new DatrisException(
                    "Key field '" + keyField + "' cannot be matched: a MongoDB key field name must not start with '$'"
                )
            val value = doc.get(keyField)
            if (value == null)
                throw new DatrisException("Key field '" + keyField + "' not found in document")
            new Document(keyField, new Document("$eq", value)): org.bson.conversions.Bson
        }
        if (clauses.size == 1) clauses.head else Filters.and(clauses.asJava)
    }

    /** The Mongo error code (and code name, when the server sent one) of a
      * failure, for a log line: `" (code N[ NAME])"`, or "" when the failure
      * is not a Mongo one. Never the driver's message text. */
    def mongoErrorCode(e: Throwable): String = e match {
        case c: com.mongodb.MongoCommandException =>
            " (code " + c.getErrorCode + Option(c.getErrorCodeName).filter(_.nonEmpty).map(" " + _).getOrElse("") + ")"
        case m: com.mongodb.MongoException => " (code " + m.getCode + ")"
        case _ => ""
    }
}

object MongoDBUtilBuilder {
    private def createClient(connectionString: String): MongoClient = {
        val connString = new com.mongodb.ConnectionString(connectionString)
        val settings = com.mongodb.MongoClientSettings.builder()
            .applyConnectionString(connString)
            .build()
        com.mongodb.client.MongoClients.create(settings)
    }

    // Default client from DatrisEnvironment (cached)
    private lazy val defaultClient: MongoClient =
        createClient(DatrisEnvironment.current.mongoDbConfig.connectionString)

    // Default: internal platform database (pipeline configs, run status, etc.).
    // User-facing Mongo ops must pass an explicit database name via the other overloads.
    def build(): NoSQLDbUtility = {
        new MongoDBUtil(defaultClient.getDatabase(DatrisEnvironment.current.mongoDbConfig.internalDatabase))
    }

    // Override database only (reuses default connection)
    def build(databaseName: String): NoSQLDbUtility = {
        new MongoDBUtil(defaultClient.getDatabase(databaseName))
    }

    // Override both connection string and database
    def build(connectionString: String, databaseName: String): NoSQLDbUtility = {
        val client = createClient(connectionString)
        new MongoDBUtil(client.getDatabase(databaseName))
    }

    // Returns the MongoClient alongside MongoDBUtil — needed for session-based transactions
    def buildWithClient(connectionString: String, databaseName: String): (MongoClient, MongoDBUtil) = {
        val client = createClient(connectionString)
        (client, new MongoDBUtil(client.getDatabase(databaseName)))
    }
}
