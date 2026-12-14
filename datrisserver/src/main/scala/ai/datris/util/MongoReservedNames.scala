package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{Database, DatrisEnvironment, MongoDBConfig}

import java.util.Locale

/** The MongoDB names that hold no pipeline data, and the rule built on them,
  * shared by the query route, the metadata listings, pipeline saves, the
  * MongoDB loader and pipeline delete. Pure, no I/O.
  *
  *   - MongoDB's own databases ([[SystemDatabases]]): refused outright.
  *   - `system.` collections, in every database.
  *   - Platform collections ([[platformCollection]]) in the internal database
  *     (`mongodb.internalDatabase`): the collections the platform keeps its
  *     own state in. Other collections there are data collections.
  *
  * Database names are compared ignoring case and surrounding whitespace
  * (MongoDB refuses two databases differing only in case, and a
  * case-insensitive file system can map them to one). Collection names are
  * compared exactly: MongoDB treats them case-sensitively on every platform
  * (storage files are not named after collections), and the platform spells
  * each of its own one way. */
object MongoReservedNames {

    /** MongoDB's own databases. */
    val SystemDatabases: Seq[String] = Seq("admin", "local", "config")

    /** Body text of a save refusal and of a failed load. */
    val DestinationRefusal: String =
        "A MongoDB destination must be a data collection, and a new destination must be in a data database. Choose another database or collection name."

    private def norm(s: String): String = s.trim

    /** Whether `a` and `b` name the same database (ignoring case and
      * surrounding whitespace). False when either is null or blank. */
    def sameDatabase(a: String, b: String): Boolean =
        a != null && b != null && norm(b).nonEmpty && {
            val x = norm(a)
            val y = norm(b)
            x.equalsIgnoreCase(y) || x.toLowerCase(Locale.ROOT) == y.toLowerCase(Locale.ROOT) || x.toUpperCase(Locale.ROOT) == y.toUpperCase(Locale.ROOT)
        }

    /** Whether `dbName` is one of MongoDB's own databases. */
    def systemDatabase(dbName: String): Boolean = SystemDatabases.exists(sameDatabase(dbName, _))

    private def internalName(env: DatrisEnvironment): String =
        Option(env).flatMap(e => Option(e.mongoDbConfig)).map(_.internalDatabase).orNull

    /** Whether `dbName` is the platform's internal database. */
    def isInternal(dbName: String, env: DatrisEnvironment): Boolean = sameDatabase(dbName, internalName(env))

    /** Whether `collection` is a `system.` collection (ignoring case and
      * surrounding whitespace). A dotted name such as `a.b` is an ordinary
      * collection in its database. */
    def collectionReserved(collection: String): Boolean =
        collection != null && collection.trim.toLowerCase(Locale.ROOT).startsWith("system.")

    /** This environment's platform collection names, current and legacy. */
    def platformNames(env: DatrisEnvironment): Seq[String] =
        if (env == null) Nil else env.platformCollectionNames ++ env.legacyPlatformCollectionNames

    /** The part after the environment prefix of each of [[platformNames]]. */
    def platformSuffixes(env: DatrisEnvironment): Seq[String] =
        if (env == null) Nil
        else {
            val prefix = env.environment + "-"
            platformNames(env).filter(_.startsWith(prefix)).map(_.stripPrefix(prefix)).filter(_.nonEmpty).distinct
        }

    /** Whether `collection` is a platform collection: exactly one of this
      * environment's names ([[platformNames]]). Exact, case-sensitive. */
    def platformCollection(collection: String, env: DatrisEnvironment): Boolean =
        collection != null && env != null && platformNames(env).contains(collection)

    /** Whether `collection` in `dbName` is never read, listed or written: in a
      * system database, a `system.` collection, or a platform collection in
      * the internal database. */
    def protectedCollection(dbName: String, collection: String, env: DatrisEnvironment): Boolean =
        systemDatabase(dbName) || collectionReserved(collection) || (isInternal(dbName, env) && platformCollection(collection, env))

    /** The install's data database: `mongodb.database`. */
    def dataDatabase(env: DatrisEnvironment): String =
        if (env == null) null else Option(env.mongoDbConfig).map(_.database).orNull

    /** Whether the install's data database is its internal database. */
    def dataDatabaseIsInternal(env: DatrisEnvironment): Boolean = isInternal(dataDatabase(env), env)

    /** The placeholder auto-generated configs carry for a database name
      * (AISchemaUtil templates, the tap-create template). A save replaces it
      * ([[saveDatabase]]); a stored one is an ordinary MongoDB database name. */
    val Placeholder: String = "DATABASE_NAME"

    /** The characters the MongoDB driver refuses in a database name
      * (`MongoNamespace.checkDatabaseNameValidity`). */
    val ProhibitedDatabaseChars: Seq[Char] = Seq('\u0000', '/', '\\', ' ', '"', '.')

    /** Whether `name` is usable as a MongoDB database name as stored: exactly
      * the driver's rule, not null, not empty and none of
      * [[ProhibitedDatabaseChars]] (a space among them, so a blank or
      * space-padded name is refused; a tab or newline is not). Unusable means
      * the driver refuses it, so no collection can exist under it. */
    def usableName(name: String): Boolean =
        name != null && name.nonEmpty && !name.exists(ProhibitedDatabaseChars.contains)

    /** The database the MongoDB loader writes `db` to, the delete drops its
      * collection from, the shared-dataset key and lineage name: its `dbName`
      * exactly as stored. None when the driver refuses it ([[usableName]]:
      * null, empty, a space, `.`, `/`, `\`, `"` or NUL): such a config loads
      * nothing (the run fails) and a delete drops nothing. Never defaulted
      * after the save. */
    def storedDatabase(db: Database): Option[String] =
        Option(db).map(_.dbName).filter(usableName)

    /** Whether `name` passes the save's naming rule for a database name
      * (letters, digits and `_`; [[DatabaseDestinationNames.problem]]). */
    private def saveableName(name: String): Boolean = name != null && name.matches("[A-Za-z0-9_]+")

    /** Whether `d` can be the save default: passes the save's naming rule,
      * is not a MongoDB system database and is not [[Placeholder]]. */
    private def usableAsDefault(d: String): Boolean = saveableName(d) && !systemDatabase(d) && d != Placeholder

    /** Whether `mongodb.database` is set but cannot be the save default (it
      * fails the save's naming rule, is a system database or is the
      * placeholder), so a blank save falls back to `postgres.database`.
      * False when it is unset. */
    def dataDatabaseUnusableAsDefault(env: DatrisEnvironment): Boolean = {
        val d = dataDatabase(env)
        d != null && d.nonEmpty && !usableAsDefault(d)
    }

    /** The database a blank or placeholder MongoDB name becomes on save:
      * `mongodb.database` (the install's data database, which the default
      * read-back query uses) when it can be ([[dataDatabaseUnusableAsDefault]]),
      * else `postgres.database` (the default before this rule). */
    def defaultSaveDatabase(env: DatrisEnvironment): String = {
        val d = dataDatabase(env)
        if (usableAsDefault(d)) d else Option(env).map(_.postgresDatabase).orNull
    }

    /** Whether `name` is what a save replaces: null, `""` or [[Placeholder]]. */
    def needsDefault(name: String): Boolean = name == null || name.isEmpty || name == Placeholder

    /** The `dbName` a save stores for a MongoDB block. Null, `""` or the
      * placeholder become the stored config's database when `stored` (the
      * stored config of this name) is a MongoDB destination with a usable
      * name, so a re-save never moves a pipeline; otherwise
      * [[defaultSaveDatabase]]. Any other value is kept as given (the save's
      * naming rule refuses whitespace, padding and other characters).
      * `stored` is evaluated only for a name that needs replacing. */
    def saveDatabase(db: Database, env: DatrisEnvironment, stored: => Database = null): String = {
        val n = Option(db).map(_.dbName).orNull
        if (!needsDefault(n)) n
        else
            Option(stored).filter(_.useMongoDB).flatMap(storedDatabase).getOrElse(defaultSaveDatabase(env))
    }

    /** [[DestinationRefusal]] when `db` is a MongoDB destination whose
      * collection is protected ([[protectedCollection]]) in the database it
      * names (as stored; a system database is recognised in any case and
      * with padding, though a padded name never loads). Applies to every
      * pipeline, stored or new: the loader, delete and every save use it.
      * None otherwise. */
    def protectedProblem(db: Database, env: DatrisEnvironment): Option[String] =
        if (db == null || !db.useMongoDB) None
        else if (protectedCollection(db.dbName, db.table, env)) Some(DestinationRefusal)
        else None

    /** Whether `db` and `stored` name the same MongoDB destination: both
      * MongoDB, the same collection, and usable database names
      * ([[storedDatabase]]) that are the same database. A config with no
      * usable name is no destination. */
    def sameMongoDestination(db: Database, stored: Database, env: DatrisEnvironment): Boolean =
        db != null && stored != null && db.useMongoDB && stored.useMongoDB && db.table == stored.table && {
            (storedDatabase(db), storedDatabase(stored)) match {
                case (Some(a), Some(b)) => sameDatabase(a, b)
                case _ => false
            }
        }

    /** The save rule: [[protectedProblem]], and for a destination that is not
      * `stored`'s ([[sameMongoDestination]]) one in the internal database,
      * unless the install's data database is the internal database. */
    def destinationProblem(db: Database, env: DatrisEnvironment, stored: Database): Option[String] =
        protectedProblem(db, env).orElse(
            if (db == null || !db.useMongoDB || sameMongoDestination(db, stored, env) || dataDatabaseIsInternal(env)) None
            else if (isInternal(db.dbName, env)) Some(DestinationRefusal)
            else None
        )

    /** The startup warning for a configuration whose data database is its
      * internal database; None when they differ. */
    def sharedDatabaseWarning(cfg: MongoDBConfig): Option[String] =
        if (cfg != null && sameDatabase(cfg.database, cfg.internalDatabase))
            Some(
                "mongodb.database and mongodb.internalDatabase name the same database; pipeline data and platform state share it. " +
                    "Use separate databases."
            )
        else None
}
