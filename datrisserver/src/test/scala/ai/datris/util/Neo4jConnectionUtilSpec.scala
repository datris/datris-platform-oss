package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisException, GraphConfig}
import org.neo4j.driver.AuthTokens
import org.neo4j.driver.exceptions._
import org.scalatest.funsuite.AnyFunSuite

import java.io.{ByteArrayOutputStream, DataInputStream}
import java.net.{InetAddress, ServerSocket, Socket}
import scala.collection.JavaConverters._
import scala.util.Try

/** Story: Neo4j graph destination, write path (plans/stories/neo4j-destination.md),
  * Step 5: connection failures as text naming the secret and the fix. */
class Neo4jConnectionUtilSpec extends AnyFunSuite {

    private def text(e: Throwable, uri: String = "bolt://graph.example.com:7687", database: Option[String] = None): Option[String] =
        Neo4jConnectionUtil.connectError(e, "graphdb", uri, database).map { d =>
            assert(d.getCause eq e)
            assert(d.getMessage.contains("graphdb") && d.getMessage.contains(e.getMessage), d.getMessage)
            d.getMessage
        }

    test("a rejected login names the secret's user and password") {
        for (
            e <- Seq(
                new AuthenticationException("Neo.ClientError.Security.Unauthorized", "The client is unauthorized"),
                new ClientException("Neo.ClientError.Security.AuthenticationRateLimit", "too many attempts")
            )
        ) assert(text(e).exists(m => m.contains("'user'") && m.contains("'password'")), text(e))
    }

    test("an unreachable server and a TLS failure name the secret's uri") {
        for (
            e <- Seq(
                new ServiceUnavailableException("Unable to connect"),
                new SecurityException("Failed to establish secured connection", new RuntimeException("PKIX"))
            )
        ) assert(text(e).exists(_.contains("'uri'")), text(e))
    }

    test("an unknown database names it and the config field, whichever driver exception carries the code") {
        val code = "Neo.ClientError.Database.DatabaseNotFound"
        for (e <- Seq(new ClientException(code, "not found"), new FatalDiscoveryException(code, "not found")))
            assert(text(e, database = Some("sales")).exists(m => m.contains("'sales'") && m.contains("destination.graph.database")), text(e))
    }

    test("a missing write right is named, without the server's text, which can name the secret's user; any other failure is left as it is") {
        val forbidden = new ClientException(
            "Neo.ClientError.Security.Forbidden",
            "Create node with labels 'Order' on database 'neo4j' is not allowed for user 'svc_graph' with roles [PUBLIC, reader]."
        )
        for (connecting <- Seq(true, false)) {
            val d = Neo4jConnectionUtil.connectError(forbidden, "graphdb", "bolt://h:7687", None, connecting).get
            assert(d.getMessage == "The graph database at bolt://h:7687 (credentialsSecret 'graphdb') refused the operation: " +
                "the secret's 'user' needs the right to write to the database.")
            assert(!printed(d).contains("svc_graph"), "nor in the stack trace, which the run's status keeps as its detail")
        }
        assert(text(new ClientException("Neo.ClientError.Schema.ConstraintValidationFailed", "exists")).isEmpty)
        assert(text(new DatrisException("Row 1")).isEmpty)
    }

    // ---- a password inside the uri: CredentialResolver refuses it (GraphCredentialsSpec); these hold without that ----

    /** Everything a log, status line or stack trace can print of `e`. */
    private def printed(e: Throwable): String = com.google.common.base.Throwables.getStackTraceAsString(e) + ErrorText.messageChain(e)

    // Every "pw" piece is placeholder text. The last ones are uris the driver
    // accepts, or refuses without a password in them.
    private val urisWithPassword = Seq(
        "bolt://u:placeholder-pw@h:x",
        "bolt://u:placeholder pw@h:7687",
        "bolt://u:placeholder/pw@h:7687",
        "bolt://u:placeholder@pw@h:7687",
        "bolt://u:placeholder-pw@my_host:7687",
        "bolt://h:7687?password=placeholder-pw",
        "neo4j://h:7687?password=placeholder-pw",
        "neo4j://u:placeholder-pw@h:7687"
    )
    private def hidesPassword(s: String, clue: String): Unit = assert(!s.contains("placeholder") && !s.contains("pw@"), clue + " -> " + s)

    test("a uri the driver refuses is reported without quoting it, in the text, the cause chain or the stack trace") {
        val refused = urisWithPassword.filterNot(_.startsWith("neo4j://")) :+ "bolt://my_host:7687"
        for (uri <- refused) {
            val e = intercept[DatrisException](Neo4jConnectionUtil.openDriver("graphdb", uri, AuthTokens.none(), None).close())
            assert(e.getMessage.contains("graphdb") && e.getMessage.contains("'uri'"), e.getMessage)
            assert(e.getCause == null, uri)
            hidesPassword(printed(e), uri)
        }
    }

    test("the uri is shown as it is only when it holds a host and port; otherwise its scheme alone") {
        for (uri <- Seq("bolt://graph.example.com:7687", "neo4j+s://x.databases.neo4j.io", "bolt://10.0.0.5", "bolt+ssc://[::1]:7687", "bolt://my_host:7687/"))
            assert(Neo4jConnectionUtil.displayUri(uri) == uri)
        for (uri <- urisWithPassword) assert(Neo4jConnectionUtil.displayUri(uri) == uri.takeWhile(_ != ':') + "://***", uri)
    }

    test("no connection failure passes on a uri with a password in it, whichever exception quotes it") {
        for (uri <- urisWithPassword) {
            val quoting = "failed for `" + uri + "`"
            val failures = Seq(
                new AuthenticationException("Neo.ClientError.Security.Unauthorized", quoting),
                new ClientException("Neo.ClientError.Security.Forbidden", quoting),
                new ClientException("Neo.ClientError.Security.CredentialsExpired", quoting),
                new ClientException("Neo.ClientError.Database.DatabaseNotFound", quoting),
                new SecurityException("TLS", new RuntimeException(quoting)),
                new ServiceUnavailableException("down", new RuntimeException("wrapped", new RuntimeException(quoting))),
                new SessionExpiredException(quoting),
                new IllegalArgumentException(quoting),
                new Neo4jException("other", new RuntimeException(quoting))
            )
            for (e <- failures) {
                val d = Neo4jConnectionUtil.connectError(e, "graphdb", uri, None).getOrElse(fail("passed on as it is: " + e))
                hidesPassword(printed(d), e.getClass.getSimpleName + " " + uri)
            }
            // One that does not quote it keeps the driver's message, and still hides the uri.
            hidesPassword(printed(Neo4jConnectionUtil.connectError(new ServiceUnavailableException("down"), "graphdb", uri, None).get), uri)
        }
    }

    test("an IllegalArgumentException raised during the load is not blamed on the secret's uri") {
        assert(text(new IllegalArgumentException("bad argument in the load")).isEmpty)
    }

    // ---- the real driver, against a server on a local port ----

    /** Accepts connections on a free local port and hands each to `answer`
      * after reading the 20-byte Bolt handshake; `f` gets the port. */
    private def withServer[T](answer: Socket => Unit)(f: Int => T): T = {
        val server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val accepting = new Thread(() =>
            while (!server.isClosed) Try {
                val socket = server.accept()
                val one = new Thread(() => {
                    Try { new DataInputStream(socket.getInputStream).readFully(new Array[Byte](20)); answer(socket) }
                    socket.close()
                })
                one.setDaemon(true)
                one.start()
            }
        )
        accepting.setDaemon(true)
        accepting.start()
        try f(server.getLocalPort)
        finally server.close()
    }

    private def send(socket: Socket, bytes: Array[Byte]): Unit = { socket.getOutputStream.write(bytes); socket.getOutputStream.flush() }

    private val http: Socket => Unit = send(_, "HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n".getBytes("US-ASCII"))

    /** Speaks Bolt 5.0 and answers every message with one struct of `tag` and a map of `fields`. */
    private def bolt(tag: Int, fields: (String, String)*): Socket => Unit = socket => {
        send(socket, Array[Byte](0, 0, 0, 5))
        val in = new DataInputStream(socket.getInputStream)
        val body = new ByteArrayOutputStream()
        body.write(0xb1)
        body.write(tag)
        body.write(0xa0 + fields.size)
        for ((k, v) <- fields; s <- Seq(k, v)) {
            val b = s.getBytes("UTF-8")
            body.write(0xd0)
            body.write(b.length)
            body.write(b)
        }
        val reply = Array[Byte](0, body.size.toByte) ++ body.toByteArray ++ Array[Byte](0, 0)
        while (true) {
            var size = in.readUnsignedShort()
            var read = 0
            while (size > 0) {
                in.readFully(new Array[Byte](size))
                read += size
                size = in.readUnsignedShort()
            }
            if (read > 0) send(socket, reply) // an empty message is a keep-alive
        }
    }
    private val healthy = bolt(0x70, "server" -> "Neo4j/5.0.0", "connection_id" -> "bolt-1")
    private def failing(code: String, message: String) = bolt(0x7f, "code" -> code, "message" -> message)

    /** Resolves a secret holding `uri` and runs `load` on it as a pipeline run
      * does. Gives the failure, and every status and log line (the driver's too). */
    private def run(uri: String)(load: => Unit): (Option[Throwable], Seq[String]) = {
        import ch.qos.logback.classic.spi.ILoggingEvent
        val root = org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[ch.qos.logback.classic.Logger]
        val logged = new ch.qos.logback.core.read.ListAppender[ILoggingEvent]()
        logged.start()
        root.addAppender(logged)
        val lines = new java.util.concurrent.ConcurrentLinkedQueue[String]()
        val failure =
            try Try {
                    val creds = CredentialResolver.resolveGraphFromSecret("graphdb", Map("uri" -> uri, "user" -> "loader", "password" -> "login-pw").asJava)
                    Neo4jConnectionUtil.withSession(creds, GraphConfig("graphdb", null, "L", null, relationships = null), Some(3), lines.add(_))(_ => load)
                }.failed.toOption
            finally root.detachAppender(logged)
        // A driver thread can still be logging: copy without iterating the live list.
        val events = logged.list.toArray(new Array[ILoggingEvent](0)).toSeq.filter(_ != null)
        (
            failure,
            lines.asScala.toList ++ events.map(e =>
                e.getFormattedMessage + Option(e.getThrowableProxy).map(ch.qos.logback.classic.spi.ThrowableProxyUtil.asString).getOrElse("")
            )
        )
    }
    private def failure(uri: String): String = run(uri)(fail("the load started")) match {
        case (Some(e: DatrisException), _) =>
            assert(e.getMessage.contains("credentialsSecret 'graphdb'") && e.getMessage.contains("'uri'"), uri + " -> " + e.getMessage)
            e.getMessage
        case (other, _) => fail(uri + " -> " + other)
    }

    test("no piece of a login in the uri reaches the error, the status lines or any log, the driver's own included") {
        val accepted = for (
            scheme <- CredentialResolver.GraphUriSchemes;
            // The first four are uris the driver opens, reading "placeholder-user" as the host.
            rest <- Seq(
                "placeholder-user:12/placeholder-pw@127.0.0.1:1",
                "placeholder-user:7312/placeholder-pw@127.0.0.1:1",
                "placeholder-user/placeholder-pw@127.0.0.1:1",
                "placeholder-user:12/placeholder-pw%40127.0.0.1:1",
                "placeholder-user:placeholder-pw@127.0.0.1:1",
                "placeholder-user:12?placeholder-pw@127.0.0.1:1",
                "placeholder-user:12#placeholder-pw@127.0.0.1:1",
                "127.0.0.1:1?password=placeholder-pw",
                "127.0.0.1:1/placeholder-pw"
            )
        ) yield scheme + "://" + rest
        for (uri <- accepted) {
            val (e, lines) = run(uri)(())
            val all = printed(e.getOrElse(fail("connected: " + uri))) + lines.mkString("\n")
            assert(!all.contains("placeholder") && !all.contains(":12") && !all.contains(":7312"), uri + " -> " + all)
        }
    }

    test("a host name that does not resolve names the secret, the uri and the host, on all six schemes") {
        for (scheme <- CredentialResolver.GraphUriSchemes) {
            val m = failure(scheme + "://nosuchhost.invalid:7687")
            assert(m.contains("cannot resolve the host name") && m.contains("unknown host nosuchhost.invalid"), m)
        }
    }

    test("a server that answers HTTP is named as the wrong port, with and without routing") {
        withServer(http) { port =>
            for (scheme <- Seq("bolt", "neo4j")) {
                val m = failure(scheme + "://127.0.0.1:" + port)
                assert(m.contains("HTTP port") && m.contains("7687"), m)
            }
        }
    }

    test("any other failure to connect still names the secret and the uri, and keeps the driver's message") {
        val servers = Seq[(Socket => Unit, String)](
            (send(_, "SSH-2.0-OpenSSH_9.0\r\n".getBytes("US-ASCII")), "unexpected protocol version"),
            (send(_, new Array[Byte](4)), "protocol versions"),
            (failing("Neo.TransientError.General.DatabaseUnavailable", "still starting"), "still starting"),
            (failing("Neo.ClientError.Request.Invalid", "bad request"), "bad request"),
            (_ => (), "Driver error: ")
        )
        for ((answer, message) <- servers) withServer(answer) { port =>
            val m = failure("bolt://127.0.0.1:" + port)
            assert(m.contains(message), m)
        }
    }

    test("once connected, a failure of the load keeps its type and text") {
        withServer(healthy) { port =>
            for (
                e <- Seq(
                    new DatrisException("Row 3: column 'order_id' is empty"),
                    new IllegalArgumentException("bad argument"),
                    new ClientException("Neo.ClientError.Schema.ConstraintValidationFailed", "exists"),
                    new TransientException("Neo.TransientError.Transaction.DeadlockDetected", "deadlock")
                )
            ) assert(run("bolt://127.0.0.1:" + port)(throw e)._1.exists(_ eq e), e)
            assert(run("bolt://127.0.0.1:" + port)(())._1.isEmpty)
        }
    }

    test("a blank database is the server's default") {
        def of(d: String) = Neo4jConnectionUtil.databaseOf(GraphConfig("s", d, "L", null, relationships = null))
        assert(of(null).isEmpty && of(" ").isEmpty && of(" sales ").contains("sales"))
    }
}
