package ai.datris.testsupport

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.auth.ScopeDenialFixtures
import ai.datris.model._
import ai.datris.util.{KeyStoreFake, PlatformCollectionFixtures}

import java.io.{ByteArrayOutputStream, DataInputStream}
import java.net.{InetAddress, ServerSocket, Socket}
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.JavaConverters._
import scala.collection.mutable
import scala.util.Try

/** A graph database inside the test JVM: it speaks as much Bolt 5.0 as the
  * real driver needs, on a free loopback port, so a spec can run a delete or
  * a destination check through `Neo4jConnectionUtil` with no Neo4j and no test
  * seam in the production code.
  *
  * It holds node counts by label and `_datris_pipeline` stamp (None: a node
  * without one) and knows three statements: `RETURN 1` (what `withSession`
  * opens the database with), the stamped delete and the foreign-node probe.
  * Any other text is answered with a syntax error. `refuseLogin` answers the
  * login as Neo4j answers a wrong password. `deletesInTime` deletes are
  * answered; the ones after them run into their transaction timeout.
  * `deletesBeforeLoss` deletes are answered; the next one takes the server
  * down with its connection. */
class FakeGraphServer(refuseLogin: Boolean = false, deletesInTime: Int = Int.MaxValue, deletesBeforeLoss: Int = Int.MaxValue) extends AutoCloseable {
    import FakeGraphServer._

    private val server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val nodes = mutable.Map[(String, Option[String]), Long]()
    private val received = new CopyOnWriteArrayList[Sent]()

    /** Connections accepted: 0 proves that nothing was contacted. */
    val connections = new AtomicInteger(0)

    val uri: String = "bolt://127.0.0.1:" + server.getLocalPort

    /** `count` more nodes of `label` with the stamp `owner` (null: none). */
    def add(label: String, owner: String, count: Long): Unit =
        nodes.synchronized { nodes((label, Option(owner))) = count + nodes.getOrElse((label, Option(owner)), 0L) }

    /** The nodes of `label` with the stamp `owner` (null: none). */
    def count(label: String, owner: String): Long = nodes.synchronized(nodes.getOrElse((label, Option(owner)), 0L))

    /** The statements received, in order, without `RETURN 1`. */
    def sent: List[Sent] = received.asScala.toList.filterNot(_.text == "RETURN 1")

    private val limits = new CopyOnWriteArrayList[Option[Any]]()

    /** The transaction timeout (ms) of each statement received, in order, without `RETURN 1`. */
    def timeouts: List[Option[Any]] = limits.asScala.toList

    private def deletes: Int = sent.count(s => Delete.findFirstIn(s.text).isDefined)

    override def close(): Unit = server.close()

    /** (column name, values) of `text`, or None for a text it does not know. */
    private def execute(text: String, params: Map[String, Any]): Option[(String, Seq[Long])] = nodes.synchronized {
        val owner = params.get("owner").flatMap(Option(_)).map(_.toString)
        text match {
            case "RETURN 1" => Some("1" -> Seq(1L))
            case Delete(label, limit, column) =>
                val key = (label, owner)
                // `= null` matches nothing in Cypher, not the nodes without a stamp.
                val deleted = if (owner.isEmpty) 0L else math.min(limit.toLong, nodes.getOrElse(key, 0L))
                if (deleted > 0) nodes(key) -= deleted
                Some(column -> Seq(deleted))
            case Probe(label) =>
                // `<> null` matches nothing either.
                val foreign = nodes.exists { case ((l, stamp), n) => l == label && n > 0 && (stamp.isEmpty || (owner.isDefined && stamp != owner)) }
                Some("1" -> (if (foreign) Seq(1L) else Nil))
            case _ => None
        }
    }

    private def serve(socket: Socket): Unit = {
        val in = new DataInputStream(socket.getInputStream)
        val out = socket.getOutputStream
        in.readFully(new Array[Byte](20)) // the handshake: magic and the versions offered
        out.write(Array[Byte](0, 0, 0, 5))
        def reply(tag: Int, field: Any): Unit = {
            val body = new ByteArrayOutputStream()
            body.write(0xb1)
            body.write(tag)
            pack(body, field)
            out.write(Array((body.size >> 8).toByte, body.size.toByte) ++ body.toByteArray ++ Array[Byte](0, 0))
            out.flush()
        }
        def success(fields: (String, Any)*): Unit = reply(0x70, fields.toMap)
        def failure(code: String, message: String): Unit = reply(0x7f, Map("code" -> code, "message" -> message))
        var failed = false
        var rows: Seq[Long] = Nil
        var begun: Map[String, Any] = Map.empty // of the open transaction
        while (true) {
            val message = new Unpacker(readMessage(in))
            message.tag match {
                case 0x01 if refuseLogin => failure("Neo.ClientError.Security.Unauthorized", "The client is unauthorized due to authentication failure.")
                case 0x01 => success("server" -> "Neo4j/5.0.0", "connection_id" -> "bolt-1")
                case 0x02 => return // GOODBYE
                case 0x0f => failed = false; success() // RESET
                case _ if failed => reply(0x7e, Map.empty)
                case 0x11 => begun = message.next().asInstanceOf[Map[String, Any]]; success() // BEGIN
                case 0x10 => // RUN
                    val text = message.next().asInstanceOf[String]
                    val params = message.next().asInstanceOf[Map[String, Any]]
                    val options = begun ++ message.next().asInstanceOf[Map[String, Any]]
                    received.add(Sent(text, params))
                    if (text != "RETURN 1") limits.add(options.get("tx_timeout"))
                    if (deletes > deletesBeforeLoss) { close(); return }
                    if (deletes > deletesInTime) {
                        failed = true
                        failure("Neo.ClientError.Transaction.TransactionTimedOutClientConfiguration", "The transaction has been terminated.")
                    } else execute(text, params) match {
                        case Some((column, values)) => rows = values; success("fields" -> Seq(column))
                        case None => failed = true; failure("Neo.ClientError.Statement.SyntaxError", "FakeGraphServer does not know: " + text)
                    }
                case 0x3f => rows.foreach(v => reply(0x71, Seq(v))); rows = Nil; success() // PULL
                case _ => begun = Map.empty; success() // COMMIT, ROLLBACK, DISCARD
            }
        }
    }

    private val accepting = new Thread(() =>
        while (!server.isClosed) Try {
            val socket = server.accept()
            connections.incrementAndGet()
            val one = new Thread(() => { Try(serve(socket)); socket.close() }, "fake-graph-connection")
            one.setDaemon(true)
            one.start()
        }
    )
    accepting.setDaemon(true)
    accepting.start()
}

object FakeGraphServer {

    case class Sent(text: String, params: Map[String, Any])

    private val Delete = """MATCH \(n:`(\w+)`\) WHERE n\.`_datris_pipeline` = \$owner WITH n LIMIT (\d+) DETACH DELETE n RETURN count\(\*\) AS (\w+)""".r
    private val Probe = """MATCH \(n:`(\w+)`\) WHERE n\.`_datris_pipeline` IS NULL OR n\.`_datris_pipeline` <> \$owner RETURN 1 LIMIT 1""".r

    /** The Platform secret [[withPlatform]] stores. */
    val SecretName = "graphdb"

    /** A pipeline of catalog Sales that writes `label` on the server [[SecretName]] points at. */
    def pipeline(name: String, ownerId: String, label: String = "Order"): PipelineConfig = PipelineConfig(
        name = name,
        catalog = "Sales",
        source = Source(
            schemaProperties = SchemaProperties(null, List(SchemaField("order_id", "int"), SchemaField("amount", "double")).asJava),
            fileAttributes = FileAttributes(csvAttributes = CsvAttributes())
        ),
        destination = Destination(graph =
            GraphConfig(SecretName, database = null, label = label, keyFields = List("order_id").asJava, relationships = null, ownerId = ownerId)
        )
    )

    /** Runs `f` with a server, closed after it. */
    def using[A](refuseLogin: Boolean = false, deletesInTime: Int = Int.MaxValue, deletesBeforeLoss: Int = Int.MaxValue)(f: FakeGraphServer => A): A = {
        val server = new FakeGraphServer(refuseLogin, deletesInTime, deletesBeforeLoss)
        try f(server)
        finally server.close()
    }

    /** A Bolt address nothing listens on: the port was free a moment ago. */
    def unreachableUri(): String = {
        val s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        try "bolt://127.0.0.1:" + s.getLocalPort
        finally s.close()
    }

    /** Runs `body` on an in-memory platform (config store and secrets, API keys
      * off) whose Platform secret [[SecretName]] points at `uri`; `more` are
      * further Platform secrets and their addresses. */
    def withPlatform[A](uri: String, more: Map[String, String] = Map.empty)(body: => A): A = GlobalStateFixture.around {
        val env = PlatformCollectionFixtures.named(ScopeDenialFixtures.auditEnv().copy(useApiKeys = false, useAuditLog = false))
        GlobalStateFixture.installEnv(env)
        val secrets = new KeyStoreFake
        for ((name, at) <- more + (SecretName -> uri))
            secrets.seed(env.environment + "/" + name, Map("uri" -> at, "user" -> "loader", "password" -> "placeholder"))
        InMemoryPlatformStore.installed(new InMemoryPlatformStore, secrets.backend)(body)
    }

    /** One message without its chunk headers; empty messages are keep-alives. */
    private def readMessage(in: DataInputStream): Array[Byte] = {
        val body = new ByteArrayOutputStream()
        while (body.size == 0) {
            var size = in.readUnsignedShort()
            while (size > 0) {
                val chunk = new Array[Byte](size)
                in.readFully(chunk)
                body.write(chunk)
                size = in.readUnsignedShort()
            }
        }
        body.toByteArray
    }

    /** PackStream, the value types these messages use. */
    private def pack(out: ByteArrayOutputStream, value: Any): Unit = value match {
        case n: Long =>
            out.write(0xcb)
            out.write(java.nio.ByteBuffer.allocate(8).putLong(n).array)
        case s: String =>
            val b = s.getBytes("UTF-8")
            out.write(0xd1)
            out.write(b.length >> 8)
            out.write(b.length)
            out.write(b)
        case list: Seq[_] =>
            out.write(0x90 + list.size)
            list.foreach(pack(out, _))
        case map: Map[_, _] =>
            out.write(0xa0 + map.size)
            map.foreach { case (k, v) => pack(out, k); pack(out, v) }
    }

    /** A message's tag and, in order, its fields. */
    private class Unpacker(bytes: Array[Byte]) {
        private val in = java.nio.ByteBuffer.wrap(bytes)
        in.get() // the structure marker
        val tag: Int = in.get() & 0xff

        private def length(marker: Int, first: Int): Int = marker - first match {
            case 0 => in.get() & 0xff
            case 1 => in.getShort() & 0xffff
            case _ => in.getInt()
        }
        private def text(size: Int): String = { val b = new Array[Byte](size); in.get(b); new String(b, "UTF-8") }
        private def list(size: Int): Seq[Any] = List.fill(size)(next())
        private def map(size: Int): Map[String, Any] = List.fill(size)(next().asInstanceOf[String] -> next()).toMap

        def next(): Any = in.get() & 0xff match {
            case m if m < 0x80 => m.toLong
            case m if m >= 0xf0 => (m - 0x100).toLong
            case m if m < 0x90 => text(m - 0x80)
            case m if m < 0xa0 => list(m - 0x90)
            case m if m < 0xb0 => map(m - 0xa0)
            case 0xc0 => null
            case 0xc1 => in.getDouble()
            case 0xc2 => false
            case 0xc3 => true
            case 0xc8 => in.get().toLong
            case 0xc9 => in.getShort().toLong
            case 0xca => in.getInt().toLong
            case 0xcb => in.getLong()
            case m if m >= 0xd0 && m <= 0xd2 => text(length(m, 0xd0))
            case m if m >= 0xd4 && m <= 0xd6 => list(length(m, 0xd4))
            case m if m >= 0xd8 && m <= 0xda => map(length(m, 0xd8))
            case m => throw new IllegalArgumentException("PackStream marker " + m)
        }
    }
}
