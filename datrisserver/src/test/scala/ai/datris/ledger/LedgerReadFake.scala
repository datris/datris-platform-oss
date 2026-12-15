package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.AuditActorInfo
import com.mongodb.{MongoClientSettings, MongoNamespace}
import com.mongodb.client.{MongoCollection, MongoDatabase}
import org.bson._
import org.bson.conversions.Bson
import org.bson.types.ObjectId
import org.springframework.web.bind.annotation.RequestParam

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.time.Instant
import java.util.regex.Pattern
import scala.collection.JavaConverters._
import scala.collection.mutable

/** The access ledger's collection over memory, for the read side
  * (plans/stories/access-ledger-api-mcp-ui.md, story 4 of the access ledger
  * set). No Mongo.
  *
  * SEAM ASSUMED (named by these specs; no new process-wide state): the read
  * side `AccessLedgerIO` reads the same collection the writer does, through
  * the existing `AccessLedger.collectionOverride`
  * {{{
  * // ai.datris.ledger.AccessLedger (exists, story 1)
  * @volatile private[datris] var collectionOverride: String => MongoCollection[Document] = null
  * }}}
  * applied to `DatrisEnvironment.current.accessLedgerTableName`; null = the
  * Mongo config store. GlobalStateFixture already restores it.
  *
  * The same fake also stands in for the audit log's collection (through the
  * existing `AuditLogIO.dbOverride`, a MongoDBUtil over [[database]]) where a
  * spec needs the audit-log read path.
  *
  * What it answers, the way MongoDB does for the cases the read side needs:
  *   - `find(filter)` with `sort`, `limit`, `skip` (any other FindIterable
  *     option returns the iterable unchanged), `iterator`, `cursor`, `first`,
  *     `into`, `forEach`;
  *   - `distinct(field[, filter], class)`, `countDocuments([filter])`,
  *     `estimatedDocumentCount`;
  *   - `createIndex` / `createIndexes` / `dropIndex` (recorded, always accepted).
  * Filters: `$and`, `$or`, `$nor`, `$eq`, `$ne`, `$gt`, `$gte`, `$lt`, `$lte`,
  * `$in`, `$nin`, `$exists`, `$regex` (+ `$options`), a BSON regular
  * expression, `$not`, `$elemMatch`, on dotted paths that traverse arrays as
  * MongoDB does. Any other operator ($where, $expr, $function, ...) and any
  * other collection method (aggregate, every write) throws, so a read side
  * that writes, aggregates or builds an operator the fake does not know
  * fails the spec instead of passing it. Every filter seen is kept in
  * [[filters]] and every operator in [[operatorsSeen]]. */
final class LedgerReadFake(val table: String = LedgerFixtures.Table) {

    private val docs = mutable.ArrayBuffer[(Document, BsonDocument)]()
    val filters: mutable.ArrayBuffer[BsonDocument] = mutable.ArrayBuffer()
    val calls: mutable.ArrayBuffer[String] = mutable.ArrayBuffer()
    val indexes: mutable.ArrayBuffer[BsonDocument] = mutable.ArrayBuffer()

    private def toBson(b: Bson): BsonDocument =
        if (b == null) new BsonDocument() else b.toBsonDocument(classOf[Document], MongoClientSettings.getDefaultCodecRegistry)

    /** A stored document as the writer stores it: `rec.toDocument` plus an `_id`
      * minted at the record's own time (so `_id` order is `ts` order when
      * records are added oldest first). */
    def add(rec: AccessRecord): Document = addDoc(rec.toDocument, Some(rec.ts))

    def addDoc(d: Document, at: Option[Instant] = None): Document = synchronized {
        val c = new Document(d)
        if (!c.containsKey("_id")) c.put("_id", at.map(t => new ObjectId(java.util.Date.from(t))).getOrElse(new ObjectId()))
        docs += (c -> toBson(c))
        c
    }

    def size: Int = synchronized(docs.size)
    def finds: Int = synchronized(calls.count(c => c == "find" || c == "distinct" || c == "countDocuments"))

    /** Every `$`-operator in every filter the read side sent. */
    def operatorsSeen: Set[String] = synchronized(filters.toList.flatMap(f => LedgerReadFake.operators(f)).toSet)

    private def matching(filter: BsonDocument): List[(Document, BsonDocument)] = synchronized {
        filters += filter
        docs.toList.filter { case (_, b) => LedgerReadFake.matches(b, filter) }
    }

    private def sorted(rows: List[(Document, BsonDocument)], sort: Option[BsonDocument]): List[(Document, BsonDocument)] =
        sort match {
            case None => rows
            case Some(s) =>
                val keys = s.entrySet().asScala.toList.map(e => e.getKey -> (if (e.getValue.isNumber && e.getValue.asNumber().intValue() < 0) -1 else 1))
                rows.sortWith { case ((_, a), (_, b)) =>
                    keys.iterator.map { case (k, dir) =>
                        dir * LedgerReadFake.compareOpt(LedgerReadFake.values(a, k).headOption, LedgerReadFake.values(b, k).headOption)
                    }.find(_ != 0).exists(_ < 0)
                }
        }

    private def cursorOver(rows: List[Document]): AnyRef = {
        val it = rows.iterator
        Proxy.newProxyInstance(
            getClass.getClassLoader,
            Array(classOf[com.mongodb.client.MongoCursor[_]]),
            new InvocationHandler {
                override def invoke(proxy: Any, m: Method, args: Array[AnyRef]): AnyRef = m.getName match {
                    case "hasNext" => java.lang.Boolean.valueOf(it.hasNext)
                    case "next" => it.next()
                    case "tryNext" => if (it.hasNext) it.next() else null
                    case "available" => Integer.valueOf(if (it.hasNext) 1 else 0)
                    case "close" => null
                    case "getServerCursor" | "getServerAddress" => null
                    case "forEachRemaining" =>
                        val f = args(0).asInstanceOf[java.util.function.Consumer[AnyRef]]
                        it.foreach(f.accept); null
                    case "toString" => "LedgerReadFake.cursor"
                    case "hashCode" => Integer.valueOf(System.identityHashCode(proxy))
                    case "equals" => java.lang.Boolean.valueOf(args(0).asInstanceOf[AnyRef] eq proxy.asInstanceOf[AnyRef])
                    case other => throw new UnsupportedOperationException("LedgerReadFake cursor: " + other)
                }
            }
        )
    }

    /** A Find/Distinct iterable over `results()`; every option that returns
      * the iterable type is accepted (sort/limit/skip are applied). */
    private def iterable(iface: Class[_], initialFilter: BsonDocument, project: List[(Document, BsonDocument)] => List[AnyRef]): AnyRef = {
        var filter = initialFilter
        var sort: Option[BsonDocument] = None
        var limit = 0
        var skip = 0
        def results(): List[AnyRef] = {
            val rows = sorted(matching(filter), sort).drop(skip)
            project(if (limit > 0) rows.take(limit) else rows)
        }
        lazy val self: AnyRef = Proxy.newProxyInstance(
            getClass.getClassLoader,
            Array(iface),
            new InvocationHandler {
                override def invoke(proxy: Any, m: Method, args: Array[AnyRef]): AnyRef = {
                    val a: Seq[AnyRef] = Option(args).map(_.toSeq).getOrElse(Nil)
                    m.getName match {
                        case "filter" => filter = toBson(a.head.asInstanceOf[Bson]); proxy.asInstanceOf[AnyRef]
                        case "sort" => sort = Option(a.head.asInstanceOf[Bson]).map(toBson); proxy.asInstanceOf[AnyRef]
                        case "limit" => limit = a.head.asInstanceOf[Integer].intValue(); proxy.asInstanceOf[AnyRef]
                        case "skip" => skip = a.head.asInstanceOf[Integer].intValue(); proxy.asInstanceOf[AnyRef]
                        case "iterator" | "cursor" => cursorOver(results().asInstanceOf[List[Document]])
                        case "first" => results().headOption.orNull
                        case "into" =>
                            val target = a.head.asInstanceOf[java.util.Collection[AnyRef]]
                            results().foreach(target.add)
                            target
                        case "forEach" =>
                            val f = a.head.asInstanceOf[java.util.function.Consumer[AnyRef]]
                            results().foreach(f.accept); null
                        case "spliterator" => java.util.Spliterators.spliteratorUnknownSize(results().asJava.iterator(), 0)
                        case "toString" => "LedgerReadFake." + iface.getSimpleName
                        case "hashCode" => Integer.valueOf(System.identityHashCode(proxy))
                        case "equals" => java.lang.Boolean.valueOf(a.headOption.exists(_ eq proxy.asInstanceOf[AnyRef]))
                        case other if iface.isAssignableFrom(m.getReturnType) => proxy.asInstanceOf[AnyRef] // an option: projection, batchSize, maxTime, ...
                        case other => throw new UnsupportedOperationException("LedgerReadFake " + iface.getSimpleName + ": " + other)
                    }
                }
            }
        )
        self
    }

    val collection: MongoCollection[Document] = Proxy.newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[MongoCollection[_]]),
        new InvocationHandler {
            override def invoke(proxy: Any, m: Method, args: Array[AnyRef]): AnyRef = {
                val a: Seq[AnyRef] = Option(args).map(_.toSeq).getOrElse(Nil)
                val filterArg = a.collectFirst { case b: Bson => toBson(b) }.getOrElse(new BsonDocument())
                m.getName match {
                    case "find" =>
                        synchronized(calls += "find")
                        iterable(classOf[com.mongodb.client.FindIterable[_]], filterArg, rows => rows.map(r => new Document(r._1)))
                    case "distinct" =>
                        synchronized(calls += "distinct")
                        val field = a.head.asInstanceOf[String]
                        iterable(
                            classOf[com.mongodb.client.DistinctIterable[_]],
                            filterArg,
                            rows => rows.flatMap(r => LedgerReadFake.values(r._2, field)).flatMap(LedgerReadFake.plain).distinct
                        )
                    case "countDocuments" =>
                        synchronized(calls += "countDocuments")
                        java.lang.Long.valueOf(matching(filterArg).size.toLong)
                    case "estimatedDocumentCount" => java.lang.Long.valueOf(size.toLong)
                    case "createIndex" =>
                        synchronized { calls += "createIndex"; indexes += filterArg }
                        "idx_" + indexes.size
                    case "createIndexes" =>
                        synchronized(calls += "createIndexes")
                        java.util.Collections.emptyList[String]()
                    case "dropIndex" => synchronized(calls += "dropIndex"); null
                    case "getNamespace" => new MongoNamespace("datris", table)
                    case "toString" => "LedgerReadFake(" + table + ")"
                    case "hashCode" => Integer.valueOf(System.identityHashCode(proxy))
                    case "equals" => java.lang.Boolean.valueOf(a.headOption.exists(_ eq proxy.asInstanceOf[AnyRef]))
                    case other =>
                        synchronized(calls += other)
                        throw new UnsupportedOperationException(
                            "LedgerReadFake collection: " + other + " (the read side only finds, counts and lists distinct values)"
                        )
                }
            }
        }
    ).asInstanceOf[MongoCollection[Document]]

    val database: MongoDatabase = Proxy.newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[MongoDatabase]),
        new InvocationHandler {
            override def invoke(proxy: Any, m: Method, args: Array[AnyRef]): AnyRef = m.getName match {
                case "getCollection" => collection
                case "getName" => "datris"
                case "toString" => "LedgerReadFake.database"
                case "hashCode" => Integer.valueOf(System.identityHashCode(proxy))
                case "equals" => java.lang.Boolean.valueOf(args(0).asInstanceOf[AnyRef] eq proxy.asInstanceOf[AnyRef])
                case other => throw new UnsupportedOperationException("LedgerReadFake database: " + other)
            }
        }
    ).asInstanceOf[MongoDatabase]
}

object LedgerReadFake {

    // ---------------------------------------------------------------- evaluator

    def operators(v: BsonValue): List[String] = v match {
        case d: BsonDocument => d.entrySet().asScala.toList.flatMap(e => (if (e.getKey.startsWith("$")) List(e.getKey) else Nil) ++ operators(e.getValue))
        case a: BsonArray => a.getValues.asScala.toList.flatMap(operators)
        case _ => Nil
    }

    /** Every value at `path`, traversing arrays as MongoDB does (an array at
      * the end contributes its elements and itself). */
    def values(d: BsonValue, path: String): List[BsonValue] = {
        def walk(v: BsonValue, parts: List[String]): List[BsonValue] = (v, parts) match {
            case (x, Nil) =>
                x match {
                    case a: BsonArray => a.getValues.asScala.toList :+ a
                    case other => List(other)
                }
            case (doc: BsonDocument, p :: rest) => if (doc.containsKey(p)) walk(doc.get(p), rest) else Nil
            case (arr: BsonArray, p :: rest) =>
                if (p.nonEmpty && p.forall(_.isDigit)) {
                    val i = p.toInt
                    if (i < arr.size) walk(arr.get(i), rest) else Nil
                } else arr.getValues.asScala.toList.flatMap(e => walk(e, parts))
            case _ => Nil
        }
        walk(d, path.split('.').toList)
    }

    /** The plain Java value of a BSON scalar (distinct answers). */
    def plain(v: BsonValue): Option[AnyRef] = v match {
        case s: BsonString => Some(s.getValue)
        case b: BsonBoolean => Some(java.lang.Boolean.valueOf(b.getValue))
        case i: BsonInt32 => Some(Integer.valueOf(i.getValue))
        case l: BsonInt64 => Some(java.lang.Long.valueOf(l.getValue))
        case d: BsonDouble => Some(java.lang.Double.valueOf(d.getValue))
        case _: BsonArray => None
        case _: BsonNull => None
        case other => Some(other)
    }

    private def rank(v: BsonValue): Int = v.getBsonType match {
        case BsonType.NULL => 1
        case BsonType.INT32 | BsonType.INT64 | BsonType.DOUBLE | BsonType.DECIMAL128 => 2
        case BsonType.STRING => 3
        case BsonType.DOCUMENT => 4
        case BsonType.ARRAY => 5
        case BsonType.OBJECT_ID => 7
        case BsonType.BOOLEAN => 8
        case BsonType.DATE_TIME => 9
        case _ => 10
    }

    private def num(v: BsonValue): Double = v.asNumber().doubleValue()

    /** None when the two cannot be ordered against each other (type bracketing). */
    def compare(a: BsonValue, b: BsonValue): Option[Int] =
        if (a.isNumber && b.isNumber) Some(java.lang.Double.compare(num(a), num(b)))
        else if (a.getBsonType != b.getBsonType) None
        else
            a match {
                case s: BsonString => Some(s.getValue.compareTo(b.asString().getValue))
                case d: BsonDateTime => Some(java.lang.Long.compare(d.getValue, b.asDateTime().getValue))
                case o: BsonObjectId => Some(o.getValue.compareTo(b.asObjectId().getValue))
                case x: BsonBoolean => Some(java.lang.Boolean.compare(x.getValue, b.asBoolean().getValue))
                case _ => if (a == b) Some(0) else None
            }

    def compareOpt(a: Option[BsonValue], b: Option[BsonValue]): Int = (a, b) match {
        case (None, None) => 0
        case (None, _) => -1
        case (_, None) => 1
        case (Some(x), Some(y)) => compare(x, y).getOrElse(Integer.compare(rank(x), rank(y)))
    }

    private def eqv(a: BsonValue, b: BsonValue): Boolean =
        if (a.isNumber && b.isNumber) num(a) == num(b) else a == b

    private def regexOf(pattern: String, options: String): Pattern = {
        var flags = 0
        Option(options).getOrElse("").foreach {
            case 'i' => flags |= Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
            case 'm' => flags |= Pattern.MULTILINE
            case 's' => flags |= Pattern.DOTALL
            case 'x' => flags |= Pattern.COMMENTS
            case other => throw new UnsupportedOperationException("LedgerReadFake: regex option " + other)
        }
        Pattern.compile(pattern, flags)
    }

    private def regexMatches(cands: List[BsonValue], p: Pattern): Boolean =
        cands.exists(c => c.isString && p.matcher(c.asString().getValue).find())

    private def equalsSem(cands: List[BsonValue], v: BsonValue): Boolean = v match {
        case _: BsonNull => cands.isEmpty || cands.exists(_.isNull)
        case r: BsonRegularExpression => regexMatches(cands, regexOf(r.getPattern, r.getOptions))
        case _ => cands.exists(c => eqv(c, v))
    }

    private def isOperatorDoc(v: BsonValue): Boolean =
        v.isDocument && !v.asDocument().isEmpty && v.asDocument().keySet().asScala.forall(_.startsWith("$"))

    private def fieldMatches(d: BsonDocument, path: String, cond: BsonValue): Boolean = {
        val cands = values(d, path)
        if (isOperatorDoc(cond)) {
            val ops = cond.asDocument()
            ops.entrySet().asScala.forall { e =>
                val v = e.getValue
                e.getKey match {
                    case "$eq" => equalsSem(cands, v)
                    case "$ne" => !equalsSem(cands, v)
                    case "$gt" => cands.exists(c => compare(c, v).exists(_ > 0))
                    case "$gte" => cands.exists(c => compare(c, v).exists(_ >= 0))
                    case "$lt" => cands.exists(c => compare(c, v).exists(_ < 0))
                    case "$lte" => cands.exists(c => compare(c, v).exists(_ <= 0))
                    case "$in" => v.asArray().getValues.asScala.exists(w => equalsSem(cands, w))
                    case "$nin" => !v.asArray().getValues.asScala.exists(w => equalsSem(cands, w))
                    case "$exists" => cands.nonEmpty == v.asBoolean().getValue
                    case "$regex" =>
                        val opts = Option(ops.get("$options")).map(_.asString().getValue).orNull
                        v match {
                            case r: BsonRegularExpression => regexMatches(cands, regexOf(r.getPattern, Option(opts).getOrElse(r.getOptions)))
                            case s => regexMatches(cands, regexOf(s.asString().getValue, opts))
                        }
                    case "$options" => true
                    case "$not" => !fieldMatches(d, path, v)
                    case "$elemMatch" =>
                        cands.exists {
                            case sub: BsonDocument => matches(sub, v.asDocument())
                            case _ => false
                        }
                    case other => throw new UnsupportedOperationException("LedgerReadFake: field operator " + other)
                }
            }
        } else equalsSem(cands, cond)
    }

    def matches(d: BsonDocument, f: BsonDocument): Boolean =
        f.entrySet().asScala.forall { e =>
            e.getKey match {
                case "$and" => e.getValue.asArray().getValues.asScala.forall(x => matches(d, x.asDocument()))
                case "$or" => e.getValue.asArray().getValues.asScala.exists(x => matches(d, x.asDocument()))
                case "$nor" => !e.getValue.asArray().getValues.asScala.exists(x => matches(d, x.asDocument()))
                case op if op.startsWith("$") => throw new UnsupportedOperationException("LedgerReadFake: filter operator " + op)
                case path => fieldMatches(d, path, e.getValue)
            }
        }

    // ---------------------------------------------------------------- records

    def keyActor(label: String): AuditActorInfo = AuditActorInfo("api-key", label, keyLabel = Some(label), keyId = Some("kid-" + label))
    def assistantActor(username: String): AuditActorInfo =
        AuditActorInfo("assistant", "session:" + username, keyLabel = Some("ui"), username = Some(username), role = Some("editor"))
    def userActor(username: String): AuditActorInfo =
        AuditActorInfo("user", "session:" + username, username = Some(username), role = Some("editor"))
    def tapActor(name: String): AuditActorInfo = AuditActorInfo("tap", "tap:" + name)

    def exact(id: String, pipelines: String*): AccessDataset =
        AccessDataset(Some(id), id.stripPrefix("dataset:").takeWhile(_ != ':'), pipelines, ResolvedAccess.Exact)
    def notDatris(kind: String, table: String): AccessDataset = AccessDataset(None, kind, Nil, ResolvedAccess.NotDatris, table = Some(table))

    def record(
        ts: Instant,
        actor: AuditActorInfo,
        datasets: Seq[AccessDataset] = Nil,
        route: String = "POST /api/v1/query/objectstore",
        access: String = "query:objectstore",
        accessType: String = "rows",
        outcome: String = "success",
        pipeline: Option[String] = None,
        unresolvedReason: Option[String] = None,
        keyOwner: Option[String] = None,
        keyTeam: Option[String] = None,
        agentSession: Option[String] = None,
        reason: Option[String] = None,
        rowCount: Option[Long] = Some(10L)
    ): AccessRecord =
        AccessRecord(
            ts = ts,
            actor = actor,
            route = route,
            access = access,
            accessType = accessType,
            datasets = datasets,
            outcome = outcome,
            agentSession = agentSession,
            reason = reason,
            pipeline = pipeline,
            unresolvedReason = unresolvedReason,
            rowCount = rowCount,
            tableName = LedgerFixtures.Table,
            keyOwner = keyOwner,
            keyTeam = keyTeam
        )

    // ---------------------------------------------------------------- controller calls

    /** The `@RequestParam` names of a controller method, in order. */
    def paramNames(target: AnyRef, name: String): Seq[String] = {
        val m = target.getClass.getMethods.find(_.getName == name).getOrElse(throw new NoSuchMethodException(name))
        m.getParameterAnnotations.toSeq.flatMap(_.collectFirst { case rp: RequestParam => if (rp.name().nonEmpty) rp.name() else rp.value() })
    }

    /** The declared type of one `@RequestParam` of a controller method. */
    def paramType(target: AnyRef, name: String, param: String): Class[_] = {
        val m = target.getClass.getMethods.find(_.getName == name).getOrElse(throw new NoSuchMethodException(name))
        m.getParameters.zip(m.getParameterAnnotations).collectFirst {
            case (p, anns) if anns.exists { case rp: RequestParam => (if (rp.name().nonEmpty) rp.name() else rp.value()) == param; case _ => false } =>
                p.getType
        }.getOrElse(throw new NoSuchElementException(name + " has no @RequestParam " + param))
    }

    final class BindFailure(msg: String) extends RuntimeException(msg)

    /** Calls a controller method with its `@RequestParam`s bound by name from
      * `params` as Spring binds them (absent = null; a String, Integer/int,
      * Long or Boolean parameter converted from the text; a value Spring
      * could not convert is a [[BindFailure]], which Spring answers 400), and
      * `request` / `response` for the servlet arguments. Fails naming any
      * parameter in `params` the method does not take. */
    def invoke(
        target: AnyRef,
        name: String,
        params: Map[String, String],
        request: jakarta.servlet.http.HttpServletRequest = null,
        response: jakarta.servlet.http.HttpServletResponse = null
    ): AnyRef = {
        val m = target.getClass.getMethods.find(_.getName == name).getOrElse(throw new NoSuchMethodException(name))
        val names = paramNames(target, name)
        val missing = params.keySet.diff(names.toSet)
        if (missing.nonEmpty)
            throw new IllegalArgumentException(name + " has no @RequestParam " + missing.mkString(", ") + " (has " + names.mkString(", ") + ")")
        val args: Array[AnyRef] = m.getParameters.zip(m.getParameterAnnotations).map { case (p, anns) =>
            anns.collectFirst { case rp: RequestParam => if (rp.name().nonEmpty) rp.name() else rp.value() } match {
                case Some(n) =>
                    params.get(n) match {
                        case None => null
                        case Some(v) =>
                            val t = p.getType
                            try {
                                if (t == classOf[Integer] || t == java.lang.Integer.TYPE) Integer.valueOf(v.trim)
                                else if (t == classOf[java.lang.Long] || t == java.lang.Long.TYPE) java.lang.Long.valueOf(v.trim)
                                else if (t == classOf[java.lang.Boolean] || t == java.lang.Boolean.TYPE) {
                                    v.trim.toLowerCase match {
                                        case "true" | "on" | "yes" | "1" => java.lang.Boolean.TRUE
                                        case "false" | "off" | "no" | "0" => java.lang.Boolean.FALSE
                                        case _ => throw new BindFailure(n + "=" + v)
                                    }
                                } else v
                            } catch { case _: NumberFormatException => throw new BindFailure(n + "=" + v) }
                    }
                case None =>
                    if (classOf[jakarta.servlet.http.HttpServletRequest].isAssignableFrom(p.getType)) request
                    else if (classOf[jakarta.servlet.http.HttpServletResponse].isAssignableFrom(p.getType)) response
                    else null
            }
        }
        try m.invoke(target, args: _*)
        catch { case e: java.lang.reflect.InvocationTargetException => throw e.getCause }
    }

    // ---------------------------------------------------------------- CSV

    /** RFC 4180: the whole body to rows (quoted fields may hold commas,
      * doubled quotes and line breaks; a record ends at LF or CRLF). */
    def parseCsv(body: String): List[List[String]] = {
        val rows = mutable.ListBuffer[List[String]]()
        val row = mutable.ListBuffer[String]()
        val cur = new StringBuilder
        var inQ = false
        var started = false
        var i = 0
        def endField(): Unit = { row += cur.toString; cur.clear() }
        def endRow(): Unit = { endField(); rows += row.toList; row.clear(); started = false }
        while (i < body.length) {
            val c = body.charAt(i)
            if (inQ) {
                if (c == '"' && i + 1 < body.length && body.charAt(i + 1) == '"') { cur += '"'; i += 1 }
                else if (c == '"') inQ = false
                else cur += c
            } else if (c == '"') { inQ = true; started = true }
            else if (c == ',') { endField(); started = true }
            else if (c == '\r' && i + 1 < body.length && body.charAt(i + 1) == '\n') { endRow(); i += 1 }
            else if (c == '\n') endRow()
            else { cur += c; started = true }
            i += 1
        }
        if (started || cur.nonEmpty || row.nonEmpty) endRow()
        rows.toList
    }
}
