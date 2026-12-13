package com.visteon.cluster.companion.nav

import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavSourceCoordinatorTest {

    @Test
    fun `switches between demo and OsmAnd while isolating stray demo ticks and keeping seq monotonic`() {
        val coord = NavSourceCoordinator()
        assertEquals(NavSourceMode.DEMO, coord.snapshot().sourceMode)

        val demoStart = coord.startOrResumeDemo()
        assertNotNull(demoStart)
        assertEquals(1, demoStart!!.seq)
        assertEquals(NavStatus.NAVIGATING, demoStart.status)
        assertEquals(NavManeuver.STRAIGHT, demoStart.maneuver)
        assertTrue(coord.snapshot().isSimRunning)

        // Switching to OsmAnd pauses demo and emits IDLE so ESP32 clears demo maneuver
        val switchedToOsmAnd = coord.selectSource(NavSourceMode.OSMAND)
        assertNotNull(switchedToOsmAnd)
        assertEquals(2, switchedToOsmAnd!!.seq)
        assertEquals(NavStatus.IDLE, switchedToOsmAnd.status)
        assertEquals(NavSourceMode.OSMAND, coord.snapshot().sourceMode)
        assertFalse(coord.snapshot().isSimRunning)

        // Stray demo ticks or button calls must not leak while in OsmAnd mode
        assertNull(coord.tickDemo())
        assertNull(coord.nextDemoStep())

        // Live OsmAnd sample emits with continuous seq=3
        val live1 = coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 200,
                directionTurnType = 5, // TR
                nextTurnTypeCode = "TR",
                nextTurnName = "Church St",
                leftTimeSec = 180,
                leftDistanceM = 1_500
            )
        )
        assertNotNull(live1)
        assertEquals(3, live1!!.seq)
        assertEquals(NavManeuver.RIGHT, live1.maneuver)
        assertEquals("Church St", live1.street)
        assertEquals(OsmAndLinkStatus.NAVIGATING, coord.snapshot().osmAndStatus)

        // Identical OsmAnd sample is deduplicated (returns null, no BLE spam)
        val duplicate = coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 200,
                directionTurnType = 5,
                nextTurnTypeCode = "TR",
                nextTurnName = "Church St",
                leftTimeSec = 180,
                leftDistanceM = 1_500
            )
        )
        assertNull(duplicate)

        // Distance change emits seq=4
        val live2 = coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 150,
                directionTurnType = 5,
                nextTurnTypeCode = "TR",
                nextTurnName = "Church St",
                leftTimeSec = 175,
                leftDistanceM = 1_450
            )
        )
        assertNotNull(live2)
        assertEquals(4, live2!!.seq)
        assertEquals(150L, live2.distToTurnM)
    }

    @Test
    fun `clears active navigation to IDLE if OsmAnd link drops and ignores OsmAnd frames in demo mode`() {
        val coord = NavSourceCoordinator()
        coord.selectSource(NavSourceMode.OSMAND)

        val live = coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 100,
                directionTurnType = 2,
                nextTurnTypeCode = "TL",
                nextTurnName = "Park Rd",
                leftTimeSec = 60,
                leftDistanceM = 400
            )
        )
        assertNotNull(live)

        // If OsmAnd disconnects or loses permission while navigating, cluster resets to IDLE
        val dropped = coord.onOsmAndStateChanged(
            status = OsmAndLinkStatus.PERMISSION_REQUIRED,
            packageName = "net.osmand.plus",
            statusMessage = "Grant location & navigation permissions in OsmAnd"
        )
        assertNotNull(dropped)
        assertEquals(NavStatus.IDLE, dropped!!.status)
        assertEquals(NavManeuver.NONE, dropped.maneuver)

        // Switch back to DEMO; incoming OsmAnd samples do not overwrite Demo UI/BLE stream
        coord.selectSource(NavSourceMode.DEMO)
        val demoStep = coord.nextDemoStep()
        assertNotNull(demoStep)
        assertEquals(NavStatus.NAVIGATING, demoStep!!.status)

        val backgroundOsmAnd = coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 300,
                directionTurnType = 5,
                nextTurnTypeCode = "TR",
                nextTurnName = "Ignored Rd",
                leftTimeSec = 120,
                leftDistanceM = 900
            )
        )
        assertNull(backgroundOsmAnd)
        assertEquals(demoStep.street, coord.snapshot().frame.street)
    }

    @Test
    fun `detects OsmAnd arrival when route ends inside 150m arrival window`() {
        val coord = NavSourceCoordinator()
        coord.selectSource(NavSourceMode.OSMAND)

        coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = -1,
                directionTurnType = -1,
                leftTimeSec = 15,
                leftDistanceM = 45,
                currentTurnName = "Visteon Gate"
            )
        )
        val arrived = coord.onOsmAndSample(OsmAndNavSample(routeActive = false))
        assertNotNull(arrived)
        assertEquals(NavStatus.ARRIVED, arrived!!.status)
        assertEquals(NavManeuver.ARRIVE, arrived.maneuver)
        assertEquals(OsmAndLinkStatus.CONNECTED_IDLE, coord.snapshot().osmAndStatus)

        // Subsequent 1 Hz idle poll keeps ARRIVED visible instead of flashing back to IDLE
        assertNull(coord.onOsmAndSample(OsmAndNavSample(routeActive = false)))
        assertEquals(NavStatus.ARRIVED, coord.snapshot().frame.status)

        // Explicit reset clears ARRIVED back to IDLE
        val reset = coord.resetOsmAndToIdle()
        assertNotNull(reset)
        assertEquals(NavStatus.IDLE, reset!!.status)
        assertEquals(NavManeuver.NONE, reset.maneuver)
    }

    @Test
    fun `emits final ARRIVE at zero leftDistanceM and transitions to ARRIVED when route ends`() {
        val coord = NavSourceCoordinator()
        coord.selectSource(NavSourceMode.OSMAND)

        val finalApproach = coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 12,
                directionTurnType = -1,
                nextTurnTypeCode = null,
                currentTurnName = "Visteon Gate",
                leftTimeSec = 0,
                leftDistanceM = 0
            )
        )
        assertNotNull(finalApproach)
        assertEquals(NavStatus.NAVIGATING, finalApproach!!.status)
        assertEquals(NavManeuver.ARRIVE, finalApproach.maneuver)
        assertEquals(12L, finalApproach.distToTurnM)

        val arrived = coord.onOsmAndSample(OsmAndNavSample(routeActive = false))
        assertNotNull(arrived)
        assertEquals(NavStatus.ARRIVED, arrived!!.status)
        assertEquals(NavManeuver.ARRIVE, arrived.maneuver)
    }

    @Test
    fun `transitions to IDLE rather than ARRIVED when route cancels during REROUTING or far turn`() {
        val coord = NavSourceCoordinator()
        coord.selectSource(NavSourceMode.OSMAND)

        val rerouting = coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 30,
                directionTurnType = 12,
                nextTurnTypeCode = "OFFR",
                currentTurnName = "Side Rd",
                leftTimeSec = 30,
                leftDistanceM = 40
            )
        )
        assertNotNull(rerouting)
        assertEquals(NavStatus.REROUTING, rerouting!!.status)

        val cancelledRerouting = coord.onOsmAndSample(OsmAndNavSample(routeActive = false))
        assertNotNull(cancelledRerouting)
        assertEquals(NavStatus.IDLE, cancelledRerouting!!.status)
        assertEquals(NavManeuver.NONE, cancelledRerouting.maneuver)

        val farTurn = coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = -1,
                directionTurnType = 2,
                nextTurnTypeCode = "TL",
                nextTurnDistanceM = 400,
                nextTurnName = "Far Ave",
                leftTimeSec = 60,
                leftDistanceM = 0
            )
        )
        assertNotNull(farTurn)
        assertEquals(NavStatus.NAVIGATING, farTurn!!.status)
        assertEquals(400L, farTurn.distToTurnM)

        val cancelledFar = coord.onOsmAndSample(OsmAndNavSample(routeActive = false))
        assertNotNull(cancelledFar)
        assertEquals(NavStatus.IDLE, cancelledFar!!.status)
        assertEquals(NavManeuver.NONE, cancelledFar.maneuver)
    }

    @Test
    fun `does not resurrect stale ARRIVED across OSMAND to DEMO to OSMAND switch`() {
        val coord = NavSourceCoordinator()
        coord.selectSource(NavSourceMode.OSMAND)

        coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 40,
                directionTurnType = -1,
                leftDistanceM = 40,
                currentTurnName = "Visteon Gate"
            )
        )
        val arrived = coord.onOsmAndSample(OsmAndNavSample(routeActive = false))
        assertEquals(NavStatus.ARRIVED, arrived?.status)

        // Switch to DEMO, run demo, and switch back to OSMAND while OsmAnd is idle
        coord.selectSource(NavSourceMode.DEMO)
        val demo = coord.startOrResumeDemo()
        assertEquals(NavStatus.NAVIGATING, demo?.status)

        val backToOsmAnd = coord.selectSource(NavSourceMode.OSMAND)
        assertNotNull(backToOsmAnd)
        assertEquals(NavStatus.IDLE, backToOsmAnd!!.status)

        // Subsequent 1 Hz idle poll from OsmAnd must not resurrect the old trip's ARRIVED
        assertNull(coord.onOsmAndSample(OsmAndNavSample(routeActive = false)))
        assertEquals(NavStatus.IDLE, coord.snapshot().frame.status)

        // Same check when DEMO stays IDLE before switching back to OSMAND
        coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 20,
                directionTurnType = -1,
                leftDistanceM = 20
            )
        )
        assertEquals(NavStatus.ARRIVED, coord.onOsmAndSample(OsmAndNavSample(routeActive = false))?.status)
        coord.selectSource(NavSourceMode.DEMO)
        coord.resetDemoToIdle()
        assertNull(coord.selectSource(NavSourceMode.OSMAND))
        assertNull(coord.onOsmAndSample(OsmAndNavSample(routeActive = false)))
        assertEquals(NavStatus.IDLE, coord.snapshot().frame.status)
    }

    @Test
    fun `deduplicates startOrResumeDemo on paused leg and resetDemoToIdle when already IDLE`() {
        val coord = NavSourceCoordinator()

        // Already IDLE at startup: reset must not emit redundant frame or advance seq
        assertNull(coord.resetDemoToIdle())
        assertEquals(0, coord.snapshot().frame.seq)

        val started = coord.startOrResumeDemo()
        assertNotNull(started)
        assertEquals(1, started!!.seq)
        assertTrue(coord.snapshot().isSimRunning)

        // Pausing keeps current leg visible; resuming must not re-emit identical frame
        assertNull(coord.pauseDemo())
        assertFalse(coord.snapshot().isSimRunning)

        val resumed = coord.startOrResumeDemo()
        assertNull(resumed)
        assertTrue(coord.snapshot().isSimRunning)
        assertEquals(1, coord.snapshot().frame.seq)

        val reset = coord.resetDemoToIdle()
        assertNotNull(reset)
        assertEquals(NavStatus.IDLE, reset!!.status)
        assertEquals(2, reset.seq)

        // Repeating reset while IDLE is deduplicated
        assertNull(coord.resetDemoToIdle())
        assertEquals(2, coord.snapshot().frame.seq)
    }
}
