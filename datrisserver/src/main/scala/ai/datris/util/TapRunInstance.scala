package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

/** This server process's identity on a tap's running mark
  * (plans/stories/tap-definition-writes-serialised.md, Decision 5 (a)): a
  * random id fixed for the life of the JVM. A run stamps it on the tap as
  * `lastRunInstance` with `lastRunStatus = "running"`, so a later start of
  * the server can tell a mark left by an earlier process
  * ([[TapRunningReset]]). Not a lease and not a leader election: two
  * processes on one config DB are still not coordinated. */
object TapRunInstance {
    val id: String = java.util.UUID.randomUUID().toString
}
