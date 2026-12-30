package ai.datris.testsupport

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.util.{KeyStoreFake, NoSQLDbUtility, SecretsManagerUtility}
import com.google.gson.JsonParser

import scala.collection.mutable

/** The platform's config store (`ai.datris.util.NoSQLDbUtil`) in memory: one
  * row map per table, so a spec can run a controller's whole save, rename,
  * version-restore or catalog-restore path with no MongoDB.
  *
  * `NoSQLDbUtil` is a lazy val of the `ai.datris.util` package object with no
  * override of its own ([[ai.datris.util.PipelineConfigIO.dbOverride]] covers
  * the config table only, not the version history a save also writes), so
  * [[InMemoryPlatformStore.installed]] puts the fake in the lazy val's field
  * for the length of a block and takes it out again. It fails loudly when it
  * did not take effect.
  *
  * `SecretsUtil` is replaced with it, by an empty [[KeyStoreFake]] unless the
  * spec gives its own: it is a lazy val with no override either, and those
  * paths read secrets (a catalog restore looks up each one the archive
  * needs), which otherwise needs a Vault token and reads the Vault of the
  * machine the spec runs on. */
class InMemoryPlatformStore extends NoSQLDbUtility {

    private val tables = mutable.LinkedHashMap[String, mutable.LinkedHashMap[String, String]]()

    def table(name: String): mutable.LinkedHashMap[String, String] = synchronized(tables.getOrElseUpdate(name, mutable.LinkedHashMap()))

    override def getItemsKeysByKeyName(tableName: String, keyName: String): List[String] = table(tableName).keys.toList
    override def getItemAttribute[T](tableName: String, keyName: String, key: String, attributeName: String): T = null.asInstanceOf[T]
    override def setItemNameValue(tableName: String, keyName: String, key: String, valueName: String, value: String): Unit = ()
    override def getItemJSON(tableName: String, keyName: String, key: String, valueName: String): Option[String] = table(tableName).get(key)
    override def putItemJSON(
        tableName: String,
        keyName: String,
        key: String,
        valueName: String,
        value: String,
        sortKeyName: String,
        sortKeyValue: Number,
        extraFields: java.util.Map[String, AnyRef]
    ): Unit = { table(tableName).put(key, value); () }
    override def updateItemJSON(
        tableName: String,
        keyName: String,
        key: String,
        valueName: String,
        value: String,
        sortKeyName: String,
        sortKeyValue: Number
    ): Unit = { table(tableName).put(key, value); () }
    override def deleteItemJSON(tableName: String, keyName: String, key: String, sortKeyName: String, sortKeyValue: Number): Unit = {
        table(tableName).remove(key)
        ()
    }
    override def queryJSONItemsByKey(tableName: String, keyName: String, key: String): List[String] =
        table(tableName).values.toList.filter { json =>
            val o = JsonParser.parseString(json).getAsJsonObject
            o.has(keyName) && !o.get(keyName).isJsonNull && o.get(keyName).getAsString == key
        }
    override def getAllItemsAsJSON(tableName: String): List[String] = table(tableName).values.toList
    override def getPageOfItemsAsJSON(tableName: String, pageNbr: Int, maxPageSize: Int, sortField: String, sortDescending: Boolean): List[String] = Nil
    override def getItemsSinceAsJSON(tableName: String, sortField: String, sinceEpochMs: Long, maxItems: Int): List[String] = Nil

    /** Flat documents (the version history) are keyed on their `key` field. */
    override def insertJSON(tableName: String, json: String): Unit = {
        table(tableName).put(JsonParser.parseString(json).getAsJsonObject.get("key").getAsString, json)
        ()
    }
    override def deleteAll(tableName: String): Long = { val n = table(tableName).size; table(tableName).clear(); n.toLong }
    override def upsertJSON(tableName: String, keyFields: java.util.List[String], json: String): Unit = {
        val o = JsonParser.parseString(json).getAsJsonObject
        table(tableName).put(o.get(keyFields.get(0)).getAsString, json)
        ()
    }
}

object InMemoryPlatformStore {

    /** Runs `body` with `store` as `ai.datris.util.NoSQLDbUtil` and `secrets`
      * as `ai.datris.util.SecretsUtil`. */
    def installed[A](store: InMemoryPlatformStore, secrets: SecretsManagerUtility = new KeyStoreFake().backend)(body: => A): A =
        replaced("NoSQLDbUtil", store, ai.datris.util.NoSQLDbUtil) {
            replaced("SecretsUtil", secrets, ai.datris.util.SecretsUtil)(body)
        }

    /** Runs `body` with `fake` as the lazy val `name` of the `ai.datris.util`
      * package object; `current` reads that lazy val. */
    private def replaced[A](name: String, fake: AnyRef, current: => AnyRef)(body: => A): A = {
        val module: AnyRef = Class.forName("ai.datris.util.package$").getField("MODULE$").get(null)
        val value = module.getClass.getDeclaredField(name)
        value.setAccessible(true)
        val computed = module.getClass.getDeclaredField("bitmap$0")
        computed.setAccessible(true)
        // scalac gives each lazy val one bit of bitmap$0, in declaration order.
        val lazies = module.getClass.getDeclaredFields.filterNot(f => java.lang.reflect.Modifier.isStatic(f.getModifiers) || f.getName.startsWith("bitmap$"))
        val bit = 1 << lazies.indexWhere(_.getName == name)
        val before = value.get(module)
        val wasComputed = (computed.getByte(module) & bit) != 0
        def mark(on: Boolean): Unit = {
            val b = computed.getByte(module)
            computed.setByte(module, (if (on) b | bit else b & ~bit).toByte)
        }
        module.synchronized { value.set(module, fake); mark(on = true) }
        try {
            if (!(current eq fake)) throw new IllegalStateException("the in-memory store was not installed as " + name)
            body
        } finally module.synchronized { value.set(module, before); mark(on = wasComputed) }
    }
}
