package com.visteon.cluster.companion.ble

import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleGattQueueTest {

    private class FakeTimeoutScheduler : BleGattQueue.TimeoutScheduler {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()

        override fun schedule(delayMs: Long, task: Runnable) {
            scheduled.add(delayMs to task)
        }

        override fun cancel(task: Runnable) {
            scheduled.removeAll { it.second === task }
        }

        fun firePendingTimeout(): Boolean {
            val task = scheduled.removeFirstOrNull()?.second ?: return false
            task.run()
            return true
        }
    }

    private class FakeGattSession(
        private val onDispatch: (BleGattQueue.Operation) -> BleGattQueue.DispatchOutcome = {
            BleGattQueue.DispatchOutcome.Started
        }
    ) : BleGattQueue.GattSession {
        val dispatched = mutableListOf<BleGattQueue.Operation>()

        override fun dispatch(op: BleGattQueue.Operation): BleGattQueue.DispatchOutcome {
            dispatched.add(op)
            return onDispatch(op)
        }
    }

    private fun navWriteOp(seq: Int): BleGattQueue.Operation.WriteCharacteristic {
        val frame = NavFrame(
            seq = seq,
            status = NavStatus.NAVIGATING,
            maneuver = NavManeuver.LEFT,
            distToTurnM = 120L,
            street = "Main St"
        )
        return BleGattQueue.Operation.WriteCharacteristic(
            targetUuid = BleConstants.NAV_FRAME_CHAR_UUID,
            payload = byteArrayOf(1, seq.toByte()),
            coalesceKey = "NAV_FRAME",
            label = "nav(seq=$seq)",
            tag = frame
        )
    }

    @Test
    fun `timeout wedges session drops pending op B and ignores late success callback for A`() {
        val scheduler = FakeTimeoutScheduler()
        val outcomes = mutableListOf<BleGattQueue.WriteOutcome>()
        val recoveries = mutableListOf<Pair<BleGattQueue.Operation, Long>>()
        val logs = mutableListOf<String>()
        val queue = BleGattQueue(
            scheduler = scheduler,
            timeoutMs = 4_000L,
            onWriteOutcome = { outcomes.add(it) },
            onTimeoutRecovery = { op, sid -> recoveries.add(op to sid) },
            onLog = { logs.add(it) }
        )

        val session1 = FakeGattSession()
        val session1Id = queue.attachSession(session1)

        val opA = navWriteOp(seq = 1)
        val opB = navWriteOp(seq = 2)

        assertTrue(queue.enqueue(opA))
        assertTrue(queue.enqueue(opB))
        assertEquals(listOf(opA), session1.dispatched)
        // One operation in flight, so exactly one timeout is armed.
        assertEquals(1, scheduler.scheduled.size)

        // Frame A times out at 4000 ms while Frame B is pending.
        assertTrue(scheduler.firePendingTimeout())

        assertTrue(scheduler.scheduled.isEmpty())
        assertEquals(listOf(opA to session1Id), recoveries)
        // Frame B must NEVER be dispatched on the wedged session.
        assertEquals(listOf(opA), session1.dispatched)
        assertTrue(outcomes.isEmpty())

        // Late success callback for Frame A on the wedged session must be ignored.
        val lateResult = queue.onCharacteristicWrite(
            sessionId = session1Id,
            uuid = BleConstants.NAV_FRAME_CHAR_UUID,
            status = BleGattQueue.STATUS_SUCCESS
        )
        assertNull(lateResult)
        assertTrue(outcomes.isEmpty())
        assertEquals(listOf(opA), session1.dispatched)

        // Further enqueues on the wedged session are rejected.
        assertFalse(queue.enqueue(navWriteOp(seq = 3)))
        assertEquals(listOf(opA), session1.dispatched)
    }

    @Test
    fun `late callback from timed out session 1 never acknowledges frame B on session 2`() {
        val scheduler = FakeTimeoutScheduler()
        val outcomes = mutableListOf<BleGattQueue.WriteOutcome>()
        val queue = BleGattQueue(
            scheduler = scheduler,
            onWriteOutcome = { outcomes.add(it) }
        )

        val session1 = FakeGattSession()
        val session1Id = queue.attachSession(session1)
        val opA = navWriteOp(seq = 10)
        assertTrue(queue.enqueue(opA))
        assertTrue(scheduler.firePendingTimeout())

        // Recovery attaches a fresh GATT session and dispatches Frame B.
        val session2 = FakeGattSession()
        val session2Id = queue.attachSession(session2)
        val opB = navWriteOp(seq = 11)
        assertTrue(queue.enqueue(opB))
        assertEquals(listOf(opB), session2.dispatched)

        // Late callback tagged with session1Id arrives while Frame B is in flight on session 2.
        val opC = navWriteOp(seq = 12)
        assertTrue(queue.enqueue(opC))
        assertNull(
            queue.onCharacteristicWrite(
                sessionId = session1Id,
                uuid = BleConstants.NAV_FRAME_CHAR_UUID,
                status = BleGattQueue.STATUS_SUCCESS
            )
        )
        // Frame B is still in flight: no outcome, and Frame C has not been dispatched.
        assertTrue(outcomes.isEmpty())
        assertEquals(listOf(opB), session2.dispatched)

        // Genuine callback on session 2 acknowledges Frame B, which lets Frame C start.
        val confirmed = queue.onCharacteristicWrite(
            sessionId = session2Id,
            uuid = BleConstants.NAV_FRAME_CHAR_UUID,
            status = BleGattQueue.STATUS_SUCCESS
        )
        assertEquals(BleGattQueue.WriteOutcome.Acknowledged(opB, session2Id), confirmed)
        assertEquals(listOf(confirmed), outcomes)
        assertEquals(listOf(opB, opC), session2.dispatched)
    }

    @Test
    fun `unmatched and failed write callbacks never emit Acknowledged`() {
        val scheduler = FakeTimeoutScheduler()
        val outcomes = mutableListOf<BleGattQueue.WriteOutcome>()
        val queue = BleGattQueue(
            scheduler = scheduler,
            onWriteOutcome = { outcomes.add(it) }
        )

        val session = FakeGattSession()
        val sessionId = queue.attachSession(session)

        // Unmatched write callback when nothing is in flight.
        assertNull(
            queue.onCharacteristicWrite(
                sessionId = sessionId,
                uuid = BleConstants.NAV_FRAME_CHAR_UUID,
                status = BleGattQueue.STATUS_SUCCESS
            )
        )
        assertTrue(outcomes.isEmpty())

        // Unmatched write callback while a ReadCharacteristic is in flight.
        val readOp = BleGattQueue.Operation.ReadCharacteristic(BleConstants.TELEMETRY_CHAR_UUID)
        assertTrue(queue.enqueue(readOp))
        // A write queued behind the read must wait for it.
        val opFailed = navWriteOp(seq = 21)
        assertTrue(queue.enqueue(opFailed))
        assertNull(
            queue.onCharacteristicWrite(
                sessionId = sessionId,
                uuid = BleConstants.NAV_FRAME_CHAR_UUID,
                status = BleGattQueue.STATUS_SUCCESS
            )
        )
        assertTrue(outcomes.isEmpty())
        assertEquals(listOf(readOp), session.dispatched)

        // Complete the read; the queued write starts.
        assertEquals(
            readOp,
            queue.onOperationCompleted(sessionId, BleGattQueue.OpKind.READ_CHAR, BleConstants.TELEMETRY_CHAR_UUID)
        )
        assertEquals(listOf(readOp, opFailed), session.dispatched)
        // then test a failed write (status=133).
        val opSuccess = navWriteOp(seq = 22)
        assertTrue(queue.enqueue(opSuccess))

        val failedOutcome = queue.onCharacteristicWrite(
            sessionId = sessionId,
            uuid = BleConstants.NAV_FRAME_CHAR_UUID,
            status = 133
        )
        assertEquals(
            BleGattQueue.WriteOutcome.Failed(opFailed, sessionId, status = 133, reason = "status=133"),
            failedOutcome
        )
        // Queue advances to opSuccess after matched GATT callback.
        assertEquals(listOf(readOp, opFailed, opSuccess), session.dispatched)

        val ackOutcome = queue.onCharacteristicWrite(
            sessionId = sessionId,
            uuid = BleConstants.NAV_FRAME_CHAR_UUID,
            status = BleGattQueue.STATUS_SUCCESS
        )
        assertEquals(BleGattQueue.WriteOutcome.Acknowledged(opSuccess, sessionId), ackOutcome)
        assertEquals(listOf(failedOutcome, ackOutcome), outcomes)
    }

    @Test
    fun `synchronous dispatch failure emits Failed outcome and advances queue`() {
        val scheduler = FakeTimeoutScheduler()
        val outcomes = mutableListOf<BleGattQueue.WriteOutcome>()
        var failFirst = true
        val session = FakeGattSession {
            if (failFirst) {
                failFirst = false
                BleGattQueue.DispatchOutcome.Failed(status = 201, reason = "status=201")
            } else {
                BleGattQueue.DispatchOutcome.Started
            }
        }
        val queue = BleGattQueue(
            scheduler = scheduler,
            onWriteOutcome = { outcomes.add(it) }
        )

        val sessionId = queue.attachSession(session)
        val op1 = navWriteOp(seq = 1)
        val op2 = BleGattQueue.Operation.ReadCharacteristic(BleConstants.BATTERY_LEVEL_CHAR_UUID)
        assertTrue(queue.enqueue(op1))
        assertTrue(queue.enqueue(op2))

        // op1 failed synchronously -> Failed outcome emitted, timeout cancelled, op2 started immediately.
        assertEquals(
            listOf(BleGattQueue.WriteOutcome.Failed(op1, sessionId, status = 201, reason = "status=201")),
            outcomes
        )
        assertEquals(listOf(op1, op2), session.dispatched)
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(op2, queue.onOperationCompleted(sessionId, BleGattQueue.OpKind.READ_CHAR, BleConstants.BATTERY_LEVEL_CHAR_UUID))
        assertTrue(scheduler.scheduled.isEmpty())
    }

    @Test
    fun `synchronous WriteDescriptor dispatch failure emits DescriptorWriteOutcome Failed`() {
        val scheduler = FakeTimeoutScheduler()
        val descOutcomes = mutableListOf<BleGattQueue.DescriptorWriteOutcome>()
        val session = FakeGattSession {
            BleGattQueue.DispatchOutcome.Failed(status = 201, reason = "status=201")
        }
        val queue = BleGattQueue(
            scheduler = scheduler,
            onDescriptorOutcome = { descOutcomes.add(it) }
        )

        val sessionId = queue.attachSession(session)
        val op = BleGattQueue.Operation.WriteDescriptor(
            targetUuid = BleConstants.TELEMETRY_CHAR_UUID,
            payload = byteArrayOf(0x01, 0x00),
            label = "Cluster Telemetry CCCD"
        )
        assertTrue(queue.enqueue(op))
        assertEquals(
            listOf(BleGattQueue.DescriptorWriteOutcome.Failed(op, sessionId, status = 201, reason = "status=201")),
            descOutcomes
        )
        assertTrue(scheduler.scheduled.isEmpty())
    }
}
