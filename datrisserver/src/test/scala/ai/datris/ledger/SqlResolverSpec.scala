package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.{CountDownLatch, LinkedBlockingQueue, TimeUnit}

/** plans/stories/access-ledger-sql-tables.md, Decision 3: the resolver's
  * bounds on its own instance (no ledger, no global state): exactly one
  * delivery per hand-off, `parse-busy` at once when every parse thread is
  * busy and the pending queue is full, `parse-timeout` at the bound, a
  * throwing resolver neither kills a thread nor blocks the next one. */
class SqlResolverSpec extends AnyFunSuite {

    private def withResolver(threads: Int, capacity: Int)(f: SqlResolver => Unit): Unit = {
        val r = new SqlResolver(threads, capacity, 4L * 1024 * 1024, "sql-resolver-spec")
        try f(r)
        finally r.shutdownNow()
    }

    private def ok(s: String): ResolvedAccess = ResolvedAccess("rows", Nil, unresolvedReason = None)

    test("full: parse-busy at once, never blocking and never dropping") {
        withResolver(1, 1) { r =>
            val release = new CountDownLatch(1)
            val out = new LinkedBlockingQueue[ResolvedAccess]()
            val stuck: String => ResolvedAccess = s => { release.await(30, TimeUnit.SECONDS); ok(s) }
            try {
                r.submit("a", stuck, 30000L, None, out.add(_)) // the parse thread
                r.submit("b", stuck, 30000L, None, out.add(_)) // the one queue slot
                val t0 = System.nanoTime()
                r.submit("c", stuck, 30000L, None, out.add(_)) // no room
                assert(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 1000L, "never blocks")
                val busy = out.poll(5, TimeUnit.SECONDS)
                assert(busy != null && busy.unresolvedReason.contains("parse-busy"), busy)
                assert(r.pending == 2)
            } finally release.countDown()
            val rest = Seq(out.poll(10, TimeUnit.SECONDS), out.poll(10, TimeUnit.SECONDS))
            assert(rest.forall(a => a != null && a.unresolvedReason.isEmpty), rest)
            assert(r.awaitIdle(5000L))
            assert(out.isEmpty, "exactly one delivery each")
        }
    }

    test("over the bound: parse-timeout once; the late answer is discarded") {
        withResolver(1, 4) { r =>
            val release = new CountDownLatch(1)
            val out = new LinkedBlockingQueue[ResolvedAccess]()
            r.submit("a", s => { release.await(30, TimeUnit.SECONDS); ok(s) }, 50L, None, out.add(_))
            val first = out.poll(10, TimeUnit.SECONDS)
            assert(first != null && first.unresolvedReason.contains("parse-timeout"), first)
            release.countDown()
            // The next hand-off runs once the stuck one returned.
            r.submit("b", ok, 10000L, None, out.add(_))
            val next = out.poll(10, TimeUnit.SECONDS)
            assert(next != null && next.unresolvedReason.isEmpty, next)
            assert(out.poll(200, TimeUnit.MILLISECONDS) == null, "no second delivery of the timed-out one")
            assert(r.pending == 0)
        }
    }

    test("a resolver that throws anything is resolve-failed with its class, and the thread keeps working") {
        withResolver(1, 4) { r =>
            val out = new LinkedBlockingQueue[ResolvedAccess]()
            for (t <- Seq[Throwable](new StackOverflowError(), new OutOfMemoryError("test"), new RuntimeException("x"), new LinkageError("y"))) {
                r.submit("a", _ => throw t, 10000L, None, out.add(_))
                val a = out.poll(10, TimeUnit.SECONDS)
                assert(a != null && a.unresolvedReason.contains("resolve-failed: " + t.getClass.getSimpleName), a)
            }
            r.submit("b", _ => null, 10000L, None, out.add(_))
            assert(out.poll(10, TimeUnit.SECONDS).unresolvedReason.contains("resolve-failed"))
            // A delivery that throws does not stop the thread either.
            r.submit("c", ok, 10000L, None, _ => throw new IllegalStateException("deliver"))
            r.submit("d", ok, 10000L, None, out.add(_))
            val d = out.poll(10, TimeUnit.SECONDS)
            assert(d != null && d.unresolvedReason.isEmpty, d)
        }
    }

    test("the parse runs on a parse thread with the tenant the request had") {
        withResolver(1, 4) { r =>
            val seen = new LinkedBlockingQueue[String]()
            val env = LedgerFixtures.baseEnv().copy(environment = "tenant-x")
            r.submit(
                "a",
                s => { seen.add(Thread.currentThread().getName + "|" + ai.datris.model.TenantContext.get().map(_.environment).getOrElse("none")); ok(s) },
                10000L,
                Some(env),
                _ => ()
            )
            val v = seen.poll(10, TimeUnit.SECONDS)
            assert(v != null && v.startsWith("sql-resolver-spec-parse-") && v.endsWith("|tenant-x"), v)
            r.submit("b", s => { seen.add(ai.datris.model.TenantContext.get().map(_.environment).getOrElse("none")); ok(s) }, 10000L, None, _ => ())
            assert(seen.poll(10, TimeUnit.SECONDS) == "none", "a tenant is not carried over to the next resolution")
        }
    }

    test("a timed-out resolution still waiting for a parse thread leaves the queue; its resolver never runs") {
        withResolver(1, 4) { r =>
            val release = new CountDownLatch(1)
            val out = new LinkedBlockingQueue[ResolvedAccess]()
            val ran = new java.util.concurrent.atomic.AtomicInteger(0)
            try {
                r.submit("a", s => { release.await(30, TimeUnit.SECONDS); ok(s) }, 30000L, None, out.add(_))
                r.submit("b", s => { ran.incrementAndGet(); ok(s) }, 50L, None, out.add(_))
                val b = out.poll(10, TimeUnit.SECONDS)
                assert(b != null && b.unresolvedReason.contains("parse-timeout"), b)
            } finally release.countDown()
            assert(out.poll(10, TimeUnit.SECONDS).unresolvedReason.isEmpty, "a's own answer")
            assert(r.awaitIdle(5000L))
            r.submit("c", ok, 10000L, None, out.add(_))
            assert(out.poll(10, TimeUnit.SECONDS) != null)
            assert(ran.get == 0, "the removed task did not run")
        }
    }

    test("expirePending: every resolution still pending is delivered parse-timeout at once") {
        withResolver(1, 4) { r =>
            val release = new CountDownLatch(1)
            val out = new LinkedBlockingQueue[ResolvedAccess]()
            try {
                r.submit("a", s => { release.await(30, TimeUnit.SECONDS); ok(s) }, 60000L, None, out.add(_))
                r.submit("b", ok, 60000L, None, out.add(_))
                r.expirePending()
                val got = Seq(out.poll(5, TimeUnit.SECONDS), out.poll(5, TimeUnit.SECONDS))
                assert(got.forall(a => a != null && a.unresolvedReason.contains("parse-timeout")), got)
                assert(r.pending == 0)
            } finally release.countDown()
            assert(out.poll(300, TimeUnit.MILLISECONDS) == null, "no second delivery")
        }
    }
}
