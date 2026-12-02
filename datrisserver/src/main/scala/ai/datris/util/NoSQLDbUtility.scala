package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

trait NoSQLDbUtility {
    def getItemsKeysByKeyName(tableName: String, keyName: String): List[String]

    def getItemAttribute[T](tableName: String, keyName: String, key: String, attributeName: String): T

    def setItemNameValue(tableName: String, keyName: String, key: String, valueName: String, value: String): Unit

    def getItemJSON(tableName: String, keyName: String, key: String, valueName: String): Option[String]

    def putItemJSON(
        tableName: String,
        keyName: String,
        key: String,
        valueName: String,
        value: String,
        sortKeyName: String = null,
        sortKeyValue: Number = null,
        extraFields: java.util.Map[String, AnyRef] = null
    ): Unit

    def updateItemJSON(
        tableName: String,
        keyName: String,
        key: String,
        valueName: String,
        value: String,
        sortKeyName: String = null,
        sortKeyValue: Number = null
    ): Unit

    def deleteItemJSON(tableName: String, keyName: String, key: String, sortKeyName: String = null, sortKeyValue: Number = null): Unit

    def queryJSONItemsByKey(tableName: String, keyName: String, key: String): List[String]

    /** The item whose `keyName` equals `key` with the highest top-level
      * numeric `sortField`, holding only the top-level `fields`, as JSON; None
      * when no item matches. This default reads every matching item and picks
      * in memory; [[MongoDBUtil]] asks the store for that one document
      * (filter, sort descending, limit 1, projection). */
    def getNewestItemByKeyAsJSON(tableName: String, keyName: String, key: String, sortField: String, fields: Seq[String]): Option[String] = {
        val parsed = Option(queryJSONItemsByKey(tableName, keyName, key)).getOrElse(Nil).flatMap { json =>
            scala.util.Try(com.google.gson.JsonParser.parseString(json)).toOption.filter(_.isJsonObject).map(_.getAsJsonObject)
        }
        def num(o: com.google.gson.JsonObject): Double = {
            val e = o.get(sortField)
            if (e != null && e.isJsonPrimitive && e.getAsJsonPrimitive.isNumber) e.getAsDouble else Double.MinValue
        }
        if (parsed.isEmpty) None
        else {
            val newest = parsed.maxBy(num)
            val out = new com.google.gson.JsonObject()
            fields.foreach(f => if (newest.has(f)) out.add(f, newest.get(f)))
            Some(out.toString)
        }
    }

    /** Up to `limit` items whose `keyName` equals `key`, highest top-level
      * numeric `sortField` first, each holding only the top-level `fields`,
      * as JSON. This default reads every matching item and picks in memory;
      * [[MongoDBUtil]] asks the store (filter, sort descending, limit,
      * projection). */
    def getNewestItemsByKeyAsJSON(tableName: String, keyName: String, key: String, sortField: String, limit: Int, fields: Seq[String]): List[String] = {
        if (limit <= 0) return Nil
        val parsed = Option(queryJSONItemsByKey(tableName, keyName, key)).getOrElse(Nil).flatMap { json =>
            scala.util.Try(com.google.gson.JsonParser.parseString(json)).toOption.filter(_.isJsonObject).map(_.getAsJsonObject)
        }
        def num(o: com.google.gson.JsonObject): Double = {
            val e = o.get(sortField)
            if (e != null && e.isJsonPrimitive && e.getAsJsonPrimitive.isNumber) e.getAsDouble else Double.MinValue
        }
        parsed.sortBy(o => -num(o)).take(limit).map { o =>
            val out = new com.google.gson.JsonObject()
            fields.foreach(f => if (o.has(f)) out.add(f, o.get(f)))
            out.toString
        }
    }

    def getAllItemsAsJSON(tableName: String): List[String]

    def getPageOfItemsAsJSON(tableName: String, pageNbr: Int, maxPageSize: Int, sortField: String = null, sortDescending: Boolean = true): List[String]

    /** [[getPageOfItemsAsJSON]] over only the items whose `field` (a dotted
      * path into the stored document, such as `json.pipeline`) holds one of
      * `values` exactly: the same sort, the same skip (`pageNbr` *
      * `maxPageSize`) and limit, applied after the filter, so page n is
      * items [n * maxPageSize, (n + 1) * maxPageSize) of the matching items.
      * An item whose field is missing, null or not a string never matches.
      * This default reads every item and filters, sorts (on the top-level
      * numeric `sortField`) and pages in memory; a store that can filter in
      * its query overrides it ([[MongoDBUtil]]). */
    def getPageOfItemsWhereInAsJSON(
        tableName: String,
        field: String,
        values: Set[String],
        pageNbr: Int,
        maxPageSize: Int,
        sortField: String = null,
        sortDescending: Boolean = true
    ): List[String] = {
        if (values == null || values.isEmpty || maxPageSize <= 0) return Nil
        val path = field.split('.').toSeq
        def at(o: com.google.gson.JsonObject, keys: Seq[String]): Option[com.google.gson.JsonElement] =
            keys match {
                case Seq() => Some(o)
                case Seq(k) => if (o.has(k)) Some(o.get(k)) else None
                case k +: rest => if (o.has(k) && o.get(k).isJsonObject) at(o.getAsJsonObject(k), rest) else None
            }
        def str(e: com.google.gson.JsonElement): Option[String] =
            if (e != null && e.isJsonPrimitive && e.getAsJsonPrimitive.isString) Some(e.getAsString) else None
        def num(e: com.google.gson.JsonElement): Double =
            if (e != null && e.isJsonPrimitive && e.getAsJsonPrimitive.isNumber) e.getAsDouble else Double.MinValue
        val parsed = Option(getAllItemsAsJSON(tableName)).getOrElse(Nil).flatMap { json =>
            val o = scala.util.Try(com.google.gson.JsonParser.parseString(json)).toOption.filter(_.isJsonObject).map(_.getAsJsonObject)
            o.filter(d => at(d, path).flatMap(str).exists(values.contains)).map(d => (json, d))
        }
        val sorted =
            if (sortField == null) parsed
            else {
                val asc = parsed.sortBy { case (_, d) => num(at(d, Seq(sortField)).orNull) }
                if (sortDescending) asc.reverse else asc
            }
        sorted.drop(math.max(0, pageNbr) * maxPageSize).take(maxPageSize).map(_._1)
    }

    /** Indexed range query: returns rows where `sortField >= sinceEpochMs`, sorted desc,
     *  capped to `maxItems`. Used for time-window dashboards (ops activity, etc.)
     *  where fan-out by key would be slow at scale. The caller must have written
     *  rows with `sortField` populated via `putItemJSON(..., sortKeyName, sortKeyValue)`. */
    def getItemsSinceAsJSON(tableName: String, sortField: String, sinceEpochMs: Long, maxItems: Int): List[String]

    def insertJSON(tableName: String, json: String): Unit

    def deleteAll(tableName: String): Long

    def upsertJSON(tableName: String, keyFields: java.util.List[String], json: String): Unit
}
