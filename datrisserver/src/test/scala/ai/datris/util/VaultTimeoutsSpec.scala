package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.api.KeyStoreWorld
import ai.datris.testsupport.GlobalStateFixture
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.io.{BufferedReader, InputStreamReader}
import java.net.{InetAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/** Owner ruling 2026-12-09: connect and read timeouts on every Vault call
  * (5 s and 30 s, overridable by VAULT_OPEN_TIMEOUT / VAULT_READ_TIMEOUT,
  * the names the Vault driver itself reads). The settings parser as a pure
  * function; the driver configuration carrying the timeouts; and a Vault
  * endpoint that accepts a connection and never answers (a local
  * ServerSocket, no container): a read fails after the read timeout, as an
  * unreachable Vault fails it, and the key routes answer the existing 503
  * store text with no write sent. */
class VaultTimeoutsSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private def parse(env: (String, String)*): (VaultTimeouts, List[String]) = VaultTimeouts.parse(env.toMap.get)

    // ================================================================ the settings

    test("defaults: 5 s to connect, 30 s to read, no warning") {
        assert(VaultTimeouts.Defaults == VaultTimeouts(5, 30))
        assert(parse() == ((VaultTimeouts(5, 30), Nil)))
        assert(parse("VAULT_OPEN_TIMEOUT" -> "  ", "VAULT_READ_TIMEOUT" -> "") == ((VaultTimeouts(5, 30), Nil)))
    }

    test("overrides: positive whole seconds, surrounding spaces allowed") {
        assert(parse("VAULT_OPEN_TIMEOUT" -> "2", "VAULT_READ_TIMEOUT" -> " 120 ") == ((VaultTimeouts(2, 120), Nil)))
        assert(parse("VAULT_READ_TIMEOUT" -> "1")._1 == VaultTimeouts(5, 1))
    }

    for (bad <- Seq("0", "-3", "abc", "1.5", "30s", "99999999999"))
        test(s"a bad value ('$bad') falls back to the default with one warning naming the setting") {
            val (t, w) = parse("VAULT_OPEN_TIMEOUT" -> bad, "VAULT_READ_TIMEOUT" -> bad)
            assert(t == VaultTimeouts.Defaults)
            assert(w.size == 2, w)
            assert(w.head.startsWith("VAULT_OPEN_TIMEOUT=") && w.head.contains("default of 5 s"), w)
            assert(w(1).startsWith("VAULT_READ_TIMEOUT=") && w(1).contains("default of 30 s"), w)
        }

    test("an upper bound of one hour, so no millisecond value can overflow: 3600 is accepted, above it falls back with a warning") {
        assert(VaultTimeouts.MaxSeconds == 3600)
        assert(parse("VAULT_OPEN_TIMEOUT" -> "3600", "VAULT_READ_TIMEOUT" -> "3600") == ((VaultTimeouts(3600, 3600), Nil)))
        assert(VaultTimeouts.MaxSeconds.toLong * 1000L <= Int.MaxValue.toLong)
        for (big <- Seq("3601", "3000000", "2147483647")) {
            val (t, w) = parse("VAULT_OPEN_TIMEOUT" -> big, "VAULT_READ_TIMEOUT" -> big)
            assert(t == VaultTimeouts.Defaults && w.size == 2, (big, t, w))
            assert(w.forall(_.contains("from 1 to 3600")), w)
        }
    }

    test("one bad value does not affect the other") {
        val (t, w) = parse("VAULT_OPEN_TIMEOUT" -> "7", "VAULT_READ_TIMEOUT" -> "never")
        assert(t == VaultTimeouts(7, 30) && w.size == 1, (t, w))
    }

    // ================================================================ the driver configuration

    test("the built driver configuration carries the timeouts (defaults and overrides)") {
        val d = VaultSecretsUtilBuilder.config("http://127.0.0.1:8200", "t", VaultTimeouts.Defaults)
        assert(d.getOpenTimeout == 5 && d.getReadTimeout == 30, (d.getOpenTimeout, d.getReadTimeout))
        assert(d.getGlobalEngineVersion == 2)
        val o = VaultSecretsUtilBuilder.config("http://127.0.0.1:8200", "t", VaultTimeouts(2, 9))
        assert(o.getOpenTimeout == 2 && o.getReadTimeout == 9)
        val c = VaultSecretsUtilBuilder.clientFor("http://127.0.0.1:8200", "t", VaultTimeouts(3, 4))
        assert(c.vault != null)
    }

    // ================================================================ a Vault that never answers

    private var server: ServerSocket = _
    private val sockets = new CopyOnWriteArrayList[Socket]()
    private val requestLines = new CopyOnWriteArrayList[String]()
    private var acceptor: Thread = _

    /** Accepts every connection, reads the request line, never answers. */
    private def silentVault(): String = {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress)
        acceptor = new Thread(() => {
            try
                while (!server.isClosed) {
                    val s = server.accept()
                    sockets.add(s)
                    val line = new BufferedReader(new InputStreamReader(s.getInputStream, StandardCharsets.ISO_8859_1)).readLine()
                    if (line != null) requestLines.add(line)
                }
            catch { case _: Exception => () }
        })
        acceptor.setDaemon(true)
        acceptor.start()
        "http://127.0.0.1:" + server.getLocalPort
    }

    override def afterEach(): Unit =
        try {
            if (server != null) server.close()
            sockets.forEach(s => scala.util.Try(s.close()))
            sockets.clear()
            requestLines.clear()
            if (acceptor != null) acceptor.join(2000)
            server = null
            acceptor = null
        } finally super.afterEach()

    private def timed[A](f: => A): (A, Long) = {
        val t0 = System.nanoTime()
        val a = f
        (a, (System.nanoTime() - t0) / 1000000L)
    }

    test("a Vault that accepts and never answers: every read fails after the read timeout (1 s override), as an unreachable Vault does") {
        val client = VaultSecretsUtilBuilder.clientFor(silentVault(), "t", VaultTimeouts(1, 1))
        val (r, ms) = timed(client.tryGetSecretMap("test/api-keys"))
        assert(r.isFailure, r)
        assert(ms >= 900 && ms < 5000, "failed after " + ms + " ms")
        val (v, ms2) = timed(client.tryGetSecretMapVersioned("test/api-key-metadata"))
        assert(v.isFailure && ms2 < 5000, (v, ms2))
        // the legacy reader answers "absent" for any failure, as before
        assert(client.getSecretMap("test/other").isEmpty)
        // a write fails (throws) rather than hanging
        val (w, ms3) = timed(scala.util.Try(client.writeSecret("test/x", new java.util.HashMap[String, Object]())))
        assert(w.isFailure && ms3 < 5000, (w, ms3))
        val (d, ms4) = timed(scala.util.Try(client.deleteSecret("test/x")))
        assert(d.isFailure && ms4 < 5000, (d, ms4))
        assert(client.listSecrets("test").isEmpty)
    }

    test("a key write that times out (Vault may still apply it) answers 'the key store may have changed', not the plain write failure") {
        val silent = VaultSecretsUtilBuilder.clientFor(silentVault(), "t", VaultTimeouts(1, 1))
        val w = new KeyStoreWorld
        w.open()
        try {
            w.seedKeys()
            val before = w.fake.snapshot
            // reads answered by the in-memory store, writes sent to a Vault that never answers
            val reads = w.fake.backend
            KeyStoreReflect.setBackend(new SecretsManagerUtility {
                def getSecretMap(n: String): Option[java.util.Map[String, String]] = reads.getSecretMap(n)
                override def tryGetSecretMap(n: String) = reads.tryGetSecretMap(n)
                override def tryGetSecretMapVersioned(n: String) = reads.tryGetSecretMapVersioned(n)
                def listSecrets(p: String): List[String] = reads.listSecrets(p)
                def writeSecret(n: String, d: java.util.Map[String, Object]): Unit = silent.writeSecret(n, d)
                override def writeSecretCas(n: String, d: java.util.Map[String, Object], v: Long): Unit = silent.writeSecretCas(n, d, v)
                def deleteSecret(n: String): Unit = silent.deleteSecret(n)
            })
            for ((name, r) <- Seq("rotate" -> w.rotate("scoped"), "issue" -> w.issue("new-key", "pipeline:read"), "revoke" -> w.revoke("scoped"))) {
                assert(w.status(r) == 500, name + ": " + r.getBody)
                assert(w.error(r) == ai.datris.api.KeysAPIController.KeyStoreMayHaveChanged, name + ": " + r.getBody)
            }
            assert(w.fake.snapshot == before, "the in-memory store was written")
        } finally w.close()
    }

    test("the key routes over a Vault that never answers: 503 'Could not read the key store; nothing was changed', no write sent") {
        val client = VaultSecretsUtilBuilder.clientFor(silentVault(), "t", VaultTimeouts(1, 1))
        val w = new KeyStoreWorld
        w.open()
        try {
            KeyStoreReflect.setBackend(client)
            for ((name, r) <- Seq("rotate" -> w.rotate("scoped"), "issue" -> w.issue("new-key", "pipeline:read"), "revoke" -> w.revoke("scoped"))) {
                assert(w.status(r) == 503, name + ": " + r.getBody)
                assert(w.error(r) == KeyStoreWorld.KeyStoreUnreadable, name + ": " + r.getBody)
            }
            val methods = requestLines.toArray.toList.map(_.toString.takeWhile(_ != ' '))
            assert(methods.nonEmpty && methods.forall(_ == "GET"), "requests sent: " + requestLines)
        } finally w.close()
    }
}
