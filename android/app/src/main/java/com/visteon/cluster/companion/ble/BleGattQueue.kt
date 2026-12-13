package com.visteon.cluster.companion.ble

import java.util.ArrayDeque
import java.util.UUID

/**
 * Serializes GATT operations so at most one read, write, or CCCD write is in
 * flight at any instant, matching Android's single-in-flight GATT contract.
 * The queue holds no Android types; a [GattSession] performs each operation.
 *
 * Each attached GATT link has a distinct monotonic [sessionId]. Once an operation
 * times out, the current session is marked wedged, pending work is dropped, no
 * further operations are dispatched on that session, late callbacks are ignored,
 * and [onTimeoutRecovery] is invoked to tear down and recover the link.
 */
class BleGattQueue internal constructor(
    private val scheduler: TimeoutScheduler,
    private val timeoutMs: Long = BleConstants.GATT_OP_TIMEOUT_MS,
    private val onWriteOutcome: (WriteOutcome) -> Unit = {},
    private val onDescriptorOutcome: (DescriptorWriteOutcome) -> Unit = {},
    private val onTimeoutRecovery: (Operation, Long) -> Unit = { _, _ -> },
    private val onLog: (String) -> Unit = {}
) {
    internal interface TimeoutScheduler {
        fun schedule(delayMs: Long, task: Runnable)
        fun cancel(task: Runnable)
    }

    internal sealed class DispatchOutcome {
        data object Started : DispatchOutcome()
        data class Failed(
            val status: Int? = null,
            val reason: String
        ) : DispatchOutcome()
    }

    internal interface GattSession {
        fun dispatch(op: Operation): DispatchOutcome
    }

    enum class OpKind {
        READ_CHAR,
        WRITE_CHAR,
        WRITE_DESC
    }

    sealed class WriteOutcome {
        abstract val operation: Operation.WriteCharacteristic
        abstract val sessionId: Long

        data class Acknowledged(
            override val operation: Operation.WriteCharacteristic,
            override val sessionId: Long
        ) : WriteOutcome()

        data class Failed(
            override val operation: Operation.WriteCharacteristic,
            override val sessionId: Long,
            val status: Int?,
            val reason: String
        ) : WriteOutcome()
    }

    sealed class DescriptorWriteOutcome {
        abstract val operation: Operation.WriteDescriptor
        abstract val sessionId: Long

        data class Acknowledged(
            override val operation: Operation.WriteDescriptor,
            override val sessionId: Long
        ) : DescriptorWriteOutcome()

        data class Failed(
            override val operation: Operation.WriteDescriptor,
            override val sessionId: Long,
            val status: Int?,
            val reason: String
        ) : DescriptorWriteOutcome()
    }

    /** Operations name their target by characteristic UUID only; the adapter resolves it to a GATT object. */
    sealed class Operation(
        val kind: OpKind,
        val targetUuid: UUID,
        val coalesceKey: String? = null
    ) {
        class ReadCharacteristic(
            targetUuid: UUID
        ) : Operation(OpKind.READ_CHAR, targetUuid)

        class WriteCharacteristic(
            targetUuid: UUID,
            val payload: ByteArray,
            val writeType: Int = WRITE_TYPE_DEFAULT,
            coalesceKey: String? = null,
            val label: String = "write",
            val tag: Any? = null
        ) : Operation(OpKind.WRITE_CHAR, targetUuid, coalesceKey)

        class WriteDescriptor(
            targetUuid: UUID,
            val payload: ByteArray,
            val label: String = "cccd",
            val attempt: Int = 1
        ) : Operation(OpKind.WRITE_DESC, targetUuid) {
            fun retry(): WriteDescriptor = WriteDescriptor(
                targetUuid = targetUuid,
                payload = payload,
                label = label,
                attempt = attempt + 1
            )
        }

        fun matches(opKind: OpKind, uuid: UUID): Boolean =
            kind == opKind && targetUuid == uuid
    }

    private class InFlightOperation(
        val token: Long,
        val sessionId: Long,
        val operation: Operation
    )

    private val pending = ArrayDeque<Operation>()
    private var inFlight: InFlightOperation? = null
    private var activeSession: GattSession? = null
    private var activeSessionId: Long = 0L
    private var nextSessionId: Long = 1L
    private var nextOpToken: Long = 1L
    private var sessionWedged: Boolean = false

    private val timeoutRunnable = Runnable {
        val timedOut = inFlight ?: return@Runnable
        if (timedOut.sessionId != activeSessionId || sessionWedged) {
            return@Runnable
        }
        sessionWedged = true
        inFlight = null
        pending.clear()
        onLog("GATT operation timed out (${describe(timedOut.operation)}); recovering link")
        onTimeoutRecovery(timedOut.operation, timedOut.sessionId)
    }

    internal fun attachSession(session: GattSession?): Long {
        clear()
        activeSession = session
        activeSessionId = nextSessionId++
        sessionWedged = false
        return activeSessionId
    }

    fun enqueue(op: Operation): Boolean {
        if (activeSession == null || sessionWedged) {
            return false
        }
        if (op.coalesceKey != null && pending.isNotEmpty()) {
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().coalesceKey == op.coalesceKey) {
                    iterator.remove()
                }
            }
        }
        pending.addLast(op)
        drainNext()
        return true
    }

    fun onCharacteristicWrite(sessionId: Long, uuid: UUID, status: Int): WriteOutcome? {
        val current = matchAndComplete(sessionId, OpKind.WRITE_CHAR, uuid) ?: return null
        val writeOp = current.operation as Operation.WriteCharacteristic
        val outcome = if (status == STATUS_SUCCESS) {
            WriteOutcome.Acknowledged(writeOp, current.sessionId)
        } else {
            WriteOutcome.Failed(
                operation = writeOp,
                sessionId = current.sessionId,
                status = status,
                reason = "status=$status"
            )
        }
        onWriteOutcome(outcome)
        drainNext()
        return outcome
    }

    fun onOperationCompleted(
        sessionId: Long,
        kind: OpKind,
        uuid: UUID,
        status: Int = STATUS_SUCCESS
    ): Operation? {
        if (kind == OpKind.WRITE_CHAR) {
            return onCharacteristicWrite(sessionId, uuid, status)?.operation
        }
        val current = matchAndComplete(sessionId, kind, uuid) ?: return null
        if (kind == OpKind.WRITE_DESC) {
            val descOp = current.operation as Operation.WriteDescriptor
            val outcome = if (status == STATUS_SUCCESS) {
                DescriptorWriteOutcome.Acknowledged(descOp, current.sessionId)
            } else {
                DescriptorWriteOutcome.Failed(
                    operation = descOp,
                    sessionId = current.sessionId,
                    status = status,
                    reason = "status=$status"
                )
            }
            onDescriptorOutcome(outcome)
        }
        drainNext()
        return current.operation
    }

    private fun clear() {
        scheduler.cancel(timeoutRunnable)
        pending.clear()
        inFlight = null
    }

    private fun matchAndComplete(
        sessionId: Long,
        kind: OpKind,
        uuid: UUID
    ): InFlightOperation? {
        val current = inFlight
        if (
            activeSession == null ||
            sessionWedged ||
            sessionId != activeSessionId ||
            current == null ||
            current.sessionId != sessionId ||
            !current.operation.matches(kind, uuid)
        ) {
            onLog("Ignoring unmatched GATT callback ($kind ${uuid.toString().take(8)})")
            return null
        }
        scheduler.cancel(timeoutRunnable)
        inFlight = null
        return current
    }

    private fun drainNext() {
        val session = activeSession ?: return
        if (sessionWedged || inFlight != null || pending.isEmpty()) {
            return
        }

        val sessionId = activeSessionId
        val next = pending.removeFirst()
        val entry = InFlightOperation(
            token = nextOpToken++,
            sessionId = sessionId,
            operation = next
        )
        inFlight = entry
        scheduler.schedule(timeoutMs, timeoutRunnable)

        val outcome = try {
            session.dispatch(next)
        } catch (sec: SecurityException) {
            DispatchOutcome.Failed(reason = "security error: ${sec.message}")
        }

        if (outcome is DispatchOutcome.Failed) {
            // Only clear if timeout/detach didn't already replace this entry.
            if (inFlight?.token == entry.token) {
                scheduler.cancel(timeoutRunnable)
                inFlight = null
            }
            onLog("Failed to start GATT ${describe(next)} (${outcome.reason})")
            if (next is Operation.WriteCharacteristic) {
                onWriteOutcome(
                    WriteOutcome.Failed(
                        operation = next,
                        sessionId = sessionId,
                        status = outcome.status,
                        reason = outcome.reason
                    )
                )
            } else if (next is Operation.WriteDescriptor) {
                onDescriptorOutcome(
                    DescriptorWriteOutcome.Failed(
                        operation = next,
                        sessionId = sessionId,
                        status = outcome.status,
                        reason = outcome.reason
                    )
                )
            }
            drainNext()
        }
    }

    private fun describe(op: Operation): String = when (op) {
        is Operation.ReadCharacteristic -> "read(${op.targetUuid.toString().take(8)})"
        is Operation.WriteCharacteristic -> op.label
        is Operation.WriteDescriptor -> op.label
    }

    companion object {
        const val STATUS_SUCCESS = 0
        private const val WRITE_TYPE_DEFAULT = 2
    }
}
