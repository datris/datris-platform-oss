package ai.datris.ledger

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import org.springframework.context.SmartLifecycle
import org.springframework.stereotype.Component

/** Runs the access ledger's shutdown flush inside Spring's context close, as
  * [[ai.datris.audit.AuditLogLifecycle]] does for the audit log: phase 0
  * stops after the embedded web server (requests have stopped arriving and
  * their records are queued) and before Spring Boot shuts logging down.
  * While this bean is running, AccessLedger's own JVM hook stands aside. */
@Component
class AccessLedgerLifecycle extends SmartLifecycle {
    @volatile private var running = false

    override def start(): Unit = {
        AccessLedger.lifecycleManaged = true
        running = true
    }

    override def stop(): Unit = {
        try AccessLedger.shutdownFlush()
        finally running = false
    }

    override def isRunning: Boolean = running

    override def getPhase: Int = 0
}
