package com.visteon.cluster.companion.sim

import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoRouteSimulatorTest {

    @Test
    fun `progresses through route legs and pauses upon arrival`() {
        val sim = DemoRouteSimulator()
        val start = sim.startOrResume()
        assertTrue(start.isRunning)
        assertEquals(1, start.frame.seq)
        assertEquals(NavStatus.NAVIGATING, start.frame.status)
        assertEquals(NavManeuver.STRAIGHT, start.frame.maneuver)
        assertEquals(350L, start.frame.distToTurnM)

        val tick1 = sim.tick()
        assertNotNull(tick1)
        assertEquals(250L, tick1!!.frame.distToTurnM)
        assertEquals(2, tick1.frame.seq)

        // Step manually through remaining legs until arrival
        var snap = sim.nextStep()
        assertEquals(NavManeuver.RIGHT, snap.frame.maneuver)
        snap = sim.nextStep()
        assertEquals(NavManeuver.ROUNDABOUT, snap.frame.maneuver)
        assertEquals(2, snap.frame.roundaboutExit)
        snap = sim.nextStep()
        assertEquals(NavManeuver.SHARP_LEFT, snap.frame.maneuver)
        snap = sim.nextStep()
        assertEquals(NavManeuver.KEEP_RIGHT, snap.frame.maneuver)
        snap = sim.nextStep()
        assertEquals(NavStatus.ARRIVED, snap.frame.status)
        assertEquals(NavManeuver.ARRIVE, snap.frame.maneuver)
        assertFalse(snap.isRunning)

        // Extra tick after arrival returns null (no spam)
        assertNull(sim.tick())

        // Reset returns to IDLE
        val idle = sim.resetToIdle()
        assertEquals(NavStatus.IDLE, idle.frame.status)
        assertEquals(NavManeuver.NONE, idle.frame.maneuver)
        assertFalse(idle.isRunning)
    }

    @Test
    fun `auto advances across legs pauses resumes and wraps seq`() {
        val sim = DemoRouteSimulator()
        var snap = sim.startOrResume()
        var steps = 1
        while (snap.isRunning && steps < 40) {
            snap = sim.tick() ?: break
            steps++
        }
        assertFalse(snap.isRunning)
        assertEquals(NavStatus.ARRIVED, snap.frame.status)
        assertEquals(NavManeuver.ARRIVE, snap.frame.maneuver)
        assertEquals(16, snap.frame.seq)

        // Pause and resume mid-leg preserves position
        val restarted = sim.startOrResume()
        assertTrue(restarted.isRunning)
        val paused = sim.pause()
        assertFalse(paused.isRunning)
        assertNull(sim.tick())
        val resumed = sim.startOrResume()
        assertTrue(resumed.isRunning)
        assertEquals(restarted.legIndex, resumed.legIndex)

        // Wrap seq past 255 -> 0 (current seq is 17 after restart above)
        repeat(238) {
            sim.nextStep()
        }
        assertEquals(255, sim.snapshot().frame.seq)
        val wrapped = sim.nextStep()
        assertEquals(0, wrapped.frame.seq)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects empty route leg list`() {
        DemoRouteSimulator(emptyList())
    }
}
