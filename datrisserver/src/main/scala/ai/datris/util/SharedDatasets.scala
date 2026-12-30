package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{GraphRelationship, PipelineConfig}

import java.util.Locale
import scala.collection.JavaConverters._

/** Identity of the structured datasets a pipeline writes (a Postgres, SQL
  * Server, Snowflake or Databricks table, a MongoDB collection, an
  * object-store prefix, a Kafka topic, an ActiveMQ queue, a graph label), normalised the way
  * each destination resolves the name. Pure; no I/O. Used by the
  * hidden-writer save rule (a caller who cannot see every pipeline may not
  * point a pipeline at a dataset a hidden pipeline writes) and the structured
  * delete guard (a table or collection another pipeline also writes is kept).
  *
  * This is a second key beside `LineageService.DatasetRef.id`, which stays as
  * it is (stored run-lineage docs key on it). Over-matching is the safe
  * direction: the account / credentials secret is not part of the key.
  *
  * Families: `pgtable` (a Postgres destination table and a pgvector table are
  * the same Postgres object when schema and table match and the databases
  * match or the pgvector database is unknown; each name compared on the
  * first 63 UTF-8 bytes PostgreSQL keeps, [[PgIdentifier.kept]]), `mongodb`, `snowflake`,
  * `databricks`, `sqlserver`, `objectstore` (prefix containment on a
  * path-segment boundary, as `ObjectStoreSpark.destinationsOverlap`), `kafka`,
  * `activemq`, `neo4j` (the database, folded because Neo4j ignores its case
  * and empty for the server's default, and the label, compared exactly).
  * Vector stores other than pgvector have no key here (the
  * vector-container rule owns them). */
object SharedDatasets {

    /** What the keys depend on outside the config: the environment's default
      * bucket and the pgvector secret's database (None = unknown, matches any
      * Postgres database). */
    case class Env(defaultBucket: String, pgvectorDatabase: Option[String])

    /** `family` is the identity space, `kind` the destination kind (the
      * `LineageService` dataset kind, or `scratch`), `parts` the normalised
      * coordinates. */
    case class Key(family: String, kind: String, parts: Seq[String])

    /** Families the delete guard keeps when shared. Not `neo4j`: every node
      * carries its owner's id, so a delete removes this pipeline's nodes and
      * leaves the other writers' in the same label. Writes do collide (the
      * last writer of a key owns the node), so the label still has a key. */
    val StructuredFamilies: Set[String] = Set("pgtable", "mongodb", "snowflake", "databricks", "sqlserver")

    /** Database marker for an unknown pgvector database. */
    private val UnknownDatabase = ""

    private def blank(s: String): Boolean = s == null || s.trim.isEmpty
    private def orEmpty(s: String): String = if (s == null) "" else s
    private def lower(s: String): String = orEmpty(s).toLowerCase(Locale.ROOT)

    /** The database of a JDBC URL (last path segment, query string
      * stripped); None when the URL has no database path. */
    def databaseOfJdbcUrl(jdbcUrl: String): Option[String] =
        Option(jdbcUrl).flatMap { u =>
            val noQuery = u.takeWhile(_ != '?')
            val afterProtocol = noQuery.replaceFirst("^[^:]+:[^:]+://", "")
            val slash = afterProtocol.indexOf('/')
            if (slash < 0) None
            else Option(afterProtocol.substring(slash + 1).split('/').lastOption.getOrElse("")).map(_.trim).filter(_.nonEmpty)
        }

    /** The key of one table (collection for `mongodb`) of a structured
      * destination engine from its raw coordinates, normalised as that engine
      * resolves the name: `postgres` as given (the loader quotes names) with
      * schema `public` when blank; `snowflake` and `databricks` through the
      * connection utilities' `effectiveName`; `sqlserver` lower-cased with the
      * default schema when blank; `mongodb` (database, collection) as given,
      * `schema` unused. [[keysOf]] builds its table keys with this, and the
      * access ledger builds the key of a table named in caller SQL with it,
      * so the two cannot drift. Throws IllegalArgumentException for another
      * engine. */
    def tableKey(engine: String, database: String, schema: String, table: String): Key = engine match {
        case "postgres" => Key("pgtable", "postgres", Seq(orEmpty(database), if (blank(schema)) "public" else schema, orEmpty(table)))
        case "mongodb" => Key("mongodb", "mongodb", Seq(orEmpty(database), orEmpty(table)))
        case "snowflake" => Key("snowflake", "snowflake", Seq(database, schema, table).map(s => SnowflakeConnectionUtil.effectiveName(orEmpty(s))))
        case "databricks" => Key("databricks", "databricks", Seq(database, schema, table).map(s => DatabricksConnectionUtil.effectiveName(orEmpty(s))))
        case "sqlserver" =>
            val sc = if (blank(schema)) SqlServerConnectionUtil.DefaultSchema else schema.trim
            Key("sqlserver", "sqlserver", Seq(lower(database), lower(sc), lower(table)))
        case other => throw new IllegalArgumentException("no table key for engine " + other)
    }

    /** Every shared-dataset key the config's destination names.
      * `withScratch` adds a scratch destination's folder
      * (`_scratch/<name>` in the default bucket); only a hidden pipeline's
      * scratch folder is a dataset to the hidden-writer rule. */
    def keysOf(c: PipelineConfig, env: Env, withScratch: Boolean = false): Seq[Key] = {
        if (c == null || c.destination == null) return Nil
        val d = c.destination
        val out = Seq.newBuilder[Key]
        if (d.database != null) {
            val db = d.database
            if (db.usePostgres && !blank(db.table)) out += tableKey("postgres", db.dbName, db.schema, db.table)
            // The database the loader writes to, exactly as stored; none (no
            // key) when the stored name is unusable: such a config loads nothing.
            if (db.useMongoDB && !blank(db.table))
                MongoReservedNames.storedDatabase(db).foreach(database => out += tableKey("mongodb", database, null, db.table))
            if (db.useSnowflake && !blank(db.table)) out += tableKey("snowflake", db.dbName, db.schema, db.table)
            if (db.useDatabricks && !blank(db.table)) out += tableKey("databricks", db.dbName, db.schema, db.table)
            if (db.useSqlServer && !blank(db.table)) out += tableKey("sqlserver", db.dbName, db.schema, db.table)
        }
        if (d.objectStore != null) {
            val os = d.objectStore
            val bucket = if (os.destinationBucketOverride != null) os.destinationBucketOverride else env.defaultBucket
            out += Key("objectstore", "objectstore", Seq(orEmpty(bucket), ObjectStoreSpark.normalizePrefix(os.prefixKey)))
        }
        if (d.kafka != null && !blank(d.kafka.topic)) out += Key("kafka", "kafka", Seq(d.kafka.topic))
        if (d.activeMQ != null && !blank(d.activeMQ.queueName)) out += Key("activemq", "activemq", Seq(d.activeMQ.queueName))
        if (d.pgvector != null && !blank(d.pgvector.tableName)) {
            val database = env.pgvectorDatabase.getOrElse(UnknownDatabase)
            val schema = if (blank(d.pgvector.schemaName)) "public" else d.pgvector.schemaName
            out += Key("pgtable", "pgvector", Seq(database, schema, d.pgvector.tableName))
        }
        if (d.graph != null && !blank(d.graph.label))
            out += Key("neo4j", "neo4j", Seq(lower(Neo4jConnectionUtil.databaseOf(d.graph).orNull), d.graph.label))
        if (withScratch && d.scratch != null && !blank(c.name))
            out += Key("objectstore", "scratch", Seq(orEmpty(env.defaultBucket), "_scratch/" + c.name))
        out.result()
    }

    /** True when `a` and `b` are (or, for object stores, contain) the same data. */
    def overlaps(a: Key, b: Key): Boolean = {
        if (a == null || b == null || a.family != b.family) return false
        a.family match {
            case "objectstore" =>
                if (a.parts.head != b.parts.head) false
                else {
                    val pa = a.parts(1)
                    val pb = b.parts(1)
                    pa.isEmpty || pb.isEmpty || pa == pb || pa.startsWith(pb + "/") || pb.startsWith(pa + "/")
                }
            case "pgtable" =>
                // PostgreSQL keeps only the first 63 UTF-8 bytes of a name, so
                // the database, schema and table compare as it keeps them (the
                // keys and labels keep the configured names).
                def same(i: Int): Boolean = PgIdentifier.kept(a.parts(i)) == PgIdentifier.kept(b.parts(i))
                val sameObject = same(1) && same(2)
                val crossKind = a.kind == "pgvector" || b.kind == "pgvector"
                sameObject && (same(0) ||
                    (crossKind && (pgvectorUnknown(a) || pgvectorUnknown(b))))
            case _ => a.parts == b.parts
        }
    }

    /** Whether two graph destinations may write the same nodes: the same label
      * (exactly), and the same database (without case) or either one blank. A
      * blank database is the server's default, whose name only the server
      * knows, so it may be any named one. For the one-authoritative-writer rule
      * (`LineageService.authorityProblem`), whose caller can say otherwise; a
      * rule that allows something on a match needs [[overlaps]]. */
    def graphMayMatch(databaseA: String, labelA: String, databaseB: String, labelB: String): Boolean = {
        val a = lower(databaseA).trim
        val b = lower(databaseB).trim
        labelA == labelB && (a.isEmpty || b.isEmpty || a == b)
    }

    /** [[overlaps]] for the hidden-writer refusal: a graph label goes by its
      * name alone, on any database of any server. Two database names can be
      * one database (the server's default, an alias), which only the server
      * knows, and this refusal is the only check an API key meets. */
    private def mayOverlap(a: Key, b: Key): Boolean =
        if (a.family == "neo4j" && b.family == "neo4j") a.parts.last == b.parts.last
        else overlaps(a, b)

    private def pgvectorUnknown(k: Key): Boolean = k.kind == "pgvector" && k.parts.head == UnknownDatabase

    /** One label a graph destination writes into, for the hidden-writer rule
      * only. `via` is None for the pipeline's own label and the relationship
      * for a target label, where a load creates nodes that hold only a key,
      * and a constraint. A target label is not a dataset the pipeline is the
      * writer of (another pipeline normally loads it), so [[keysOf]], and
      * with it every other rule, leaves it out. Two are equal only when
      * nothing a load goes by differs: the secret names the server, so the
      * same label with another secret is another place. */
    private case class GraphWrite(key: Key, secret: String, via: Option[GraphRelationship])

    private def graphWrites(c: PipelineConfig, env: Env): Seq[GraphWrite] = {
        if (c == null || c.destination == null || c.destination.graph == null) return Nil
        val g = c.destination.graph
        val secret = orEmpty(g.credentialsSecret).trim
        val database = lower(Neo4jConnectionUtil.databaseOf(g).orNull)
        val targets = Option(g.relationships).map(_.asScala.toList).getOrElse(Nil)
            .filter(r => r != null && !blank(r.targetLabel))
            // As a load reads them: no direction is `out`, and columns ignore case.
            .map(r => r.copy(sourceField = lower(r.sourceField), direction = Option(r.direction).getOrElse("out")))
        keysOf(c, env).filter(_.family == "neo4j").map(GraphWrite(_, secret, None)) ++
            targets.map(r => GraphWrite(Key("neo4j", "neo4j", Seq(database, r.targetLabel)), secret, Some(r)))
    }

    /** What the candidate writes that its stored config (null for a new
      * pipeline) does not: what the hidden-writer rule checks. A graph label
      * is new when the label, its database, its secret or, for a target
      * label, its relationship is. */
    def freshWrites(candidate: PipelineConfig, stored: PipelineConfig, env: Env): Seq[Key] = {
        val kept = keysOf(stored, env).toSet
        val keptGraph = graphWrites(stored, env).toSet
        (keysOf(candidate, env).filterNot(k => k.family == "neo4j" || kept.contains(k)) ++
            graphWrites(candidate, env).filterNot(keptGraph.contains).map(_.key)).distinct
    }

    /** Keys the candidate names that its stored config (same name, null for
      * a new pipeline) does not ([[freshWrites]]), and that a pipeline with another name for
      * which `visible` is false also writes (its scratch folder included).
      * A dataset unchanged from the stored config never conflicts
      * (grandfathered sharers). */
    def hiddenWriterConflicts(
        candidate: PipelineConfig,
        stored: PipelineConfig,
        others: Seq[PipelineConfig],
        visible: PipelineConfig => Boolean,
        env: Env
    ): Seq[Key] = hiddenWriterConflicts(candidate, stored, others, visible, env, storedVisible = true)

    /** As above; `storedVisible = false` (the caller cannot see the stored
      * config of the same name) makes the stored config a hidden writer like
      * any other: reusing its name grandfathers nothing. */
    def hiddenWriterConflicts(
        candidate: PipelineConfig,
        stored: PipelineConfig,
        others: Seq[PipelineConfig],
        visible: PipelineConfig => Boolean,
        env: Env,
        storedVisible: Boolean
    ): Seq[Key] = {
        if (candidate == null) return Nil
        val storedHidden = stored != null && !storedVisible
        val fresh = freshWrites(candidate, if (storedHidden) null else stored, env)
        if (fresh.isEmpty) return Nil
        val hidden = others.filter(o => o != null && o.name != candidate.name && !visible(o)) ++
            (if (storedHidden) Seq(stored) else Nil)
        if (hidden.isEmpty) return Nil
        val hiddenKeys = hidden.flatMap(o => keysOf(o, env, withScratch = true) ++ graphWrites(o, env).map(_.key))
        fresh.filter(k => hiddenKeys.exists(h => mayOverlap(k, h)))
    }

    /** The config's structured keys (tables and collections) that another
      * pipeline also writes, with those pipelines: data a delete must keep.
      * A pgvector-pgvector pair is left to `VectorContainers`. */
    def sharedOnDelete(config: PipelineConfig, others: Seq[PipelineConfig], env: Env): Seq[(Key, Seq[PipelineConfig])] = {
        if (config == null) return Nil
        val own = keysOf(config, env).filter(k => StructuredFamilies.contains(k.family))
        if (own.isEmpty) return Nil
        val rest = others.filter(o => o != null && o.name != config.name)
        own
            .map { k =>
                k -> rest.filter { o =>
                    keysOf(o, env).exists(ok =>
                        StructuredFamilies.contains(ok.family) && !(k.kind == "pgvector" && ok.kind == "pgvector") && overlaps(k, ok)
                    )
                }
            }
            .filter(_._2.nonEmpty)
    }

    /** Human label, e.g. "postgres table datris.public.orders",
      * "mongodb collection datris.events". */
    def label(k: Key): String = {
        val coords = k.parts.filter(_.nonEmpty).mkString(".")
        k.kind match {
            case "pgvector" => "pgvector table " + k.parts.drop(1).mkString(".")
            case "mongodb" => "mongodb collection " + coords
            case "objectstore" | "scratch" => "object-store prefix " + coords
            case "kafka" => "kafka topic " + coords
            case "activemq" => "activemq queue " + coords
            case "neo4j" => "neo4j nodes of this pipeline in label `" + k.parts.last + "`"
            case kind => kind + " table " + coords
        }
    }

    /** A graph label without its database, for a rule that may match across
      * databases: naming the caller's would say the other pipeline is on it. */
    def graphLabel(label: String): String = "neo4j label `" + label + "`"

    /** Save refusal for a dataset a pipeline hidden from the caller writes.
      * Never names a pipeline or catalog, and is the same whatever the
      * candidate's `authoritative` flag says. */
    def refusalMessage(datasetName: String): String =
        "The destination " + datasetName + " is already in use by another pipeline. Choose another destination."

    /** Save warning for a destination the stored config named and the saved
      * config no longer does (the data there is not dropped, and a delete
      * removes only what the pipeline writes to now). Never says "error" or
      * "exception" (the MCP server reads those words in a save body as a
      * failure); `label` is the caller's own earlier destination. */
    def leftOnSaveMessage(label: String): String =
        "This pipeline no longer writes to " + label +
            ". The data already there is kept and will not be removed when this pipeline is deleted; remove it yourself if it is no longer needed."

    /** [[leftOnSaveMessage]] for a graph destination that is still one, with
      * another label, database or secret. Two settings can reach one database
      * (a blank name and the default's, an alias, two secrets for one server),
      * which only the server knows, so it does not promise the nodes stay. */
    def graphMovedOnSaveMessage(storedLabel: String): String =
        "This pipeline's neo4j label, database or credentials secret changed. A delete or truncate removes only the nodes this pipeline wrote in the " +
            "label, database and server it points at when it runs. The nodes it wrote in label `" + storedLabel + "` under the earlier setting stay, " +
            "unless the new setting reaches the same place; in that case they are still this pipeline's nodes and will be removed with it."

    /** True when the object-store location `outer` equals or contains
      * `inner` (same bucket; containment on a path-segment boundary). An
      * empty prefix contains only an empty prefix: a delete never removes an
      * empty prefix, so it does not cover the files under another one. False
      * for any other family. */
    def containsLocation(outer: Key, inner: Key): Boolean =
        outer != null && inner != null && outer.family == "objectstore" && inner.family == "objectstore" &&
            outer.parts.head == inner.parts.head && {
                val po = outer.parts(1)
                val pi = inner.parts(1)
                po == pi || (po.nonEmpty && pi.startsWith(po + "/"))
            }

    /** Delete warning for a kept shared table or collection; names the other
      * pipelines only when given. */
    def keptOnDeleteMessage(label: String, visibleNames: Option[Seq[String]]): String =
        visibleNames.filter(_.nonEmpty) match {
            case Some(ns) => "Kept " + label + ": pipeline(s) " + ns.map("'" + _ + "'").mkString(", ") + " also write to it."
            case None => "Kept " + label + ": another pipeline also writes to it."
        }
}
