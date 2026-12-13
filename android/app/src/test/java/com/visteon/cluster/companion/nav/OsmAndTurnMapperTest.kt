package com.visteon.cluster.companion.nav

import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class OsmAndTurnMapperTest {

    @Test
    fun `maps active OsmAnd turn info and direction info into navigating frame`() {
        val sample = OsmAndNavSample(
            routeActive = true,
            directionDistanceM = 240,
            directionTurnType = 2, // TurnType.TL
            isLeftSide = false,
            nextTurnTypeCode = "TL",
            nextTurnDistanceM = 250,
            nextTurnName = "MG Road",
            currentTurnName = "Brigade Rd",
            leftTimeSec = 310, // 5m 10s -> 6 min ceil
            leftDistanceM = 2_460 // 24.6 -> 25 (2.5 km)
        )

        val frame = OsmAndTurnMapper.toNavFrame(sample, seq = 17)

        assertEquals(
            NavFrame(
                seq = 17,
                status = NavStatus.NAVIGATING,
                maneuver = NavManeuver.LEFT,
                roundaboutExit = 0,
                distToTurnM = 240L,
                etaMin = 6,
                remDist100m = 25,
                street = "MG Road"
            ),
            frame
        )
    }

    @Test
    fun `maps roundabout codes and direction integer fallback codes`() {
        val roundabout = OsmAndNavSample(
            routeActive = true,
            directionDistanceM = 180,
            directionTurnType = 13,
            nextTurnTypeCode = "RNDB2",
            nextTurnDistanceM = 180,
            nextTurnName = "Ring Rd",
            leftTimeSec = 60,
            leftDistanceM = 950
        )
        val rFrame = OsmAndTurnMapper.toNavFrame(roundabout, seq = 1)
        assertEquals(NavManeuver.ROUNDABOUT, rFrame.maneuver)
        assertEquals(2, rFrame.roundaboutExit)
        assertEquals(1, rFrame.etaMin)
        assertEquals(10, rFrame.remDist100m)

        val leftSideRoundabout = roundabout.copy(
            isLeftSide = true,
            directionTurnType = 14,
            nextTurnTypeCode = "RNLB3"
        )
        val rlFrame = OsmAndTurnMapper.toNavFrame(leftSideRoundabout, seq = 2)
        assertEquals(NavManeuver.ROUNDABOUT, rlFrame.maneuver)
        assertEquals(3, rlFrame.roundaboutExit)

        // Fallback to ADirectionInfo.turnType integer when turnInfo bundle code is absent
        val fallbackTurnCodes = mapOf(
            1 to NavManeuver.STRAIGHT,
            2 to NavManeuver.LEFT,
            3 to NavManeuver.SLIGHT_LEFT,
            4 to NavManeuver.SHARP_LEFT,
            5 to NavManeuver.RIGHT,
            6 to NavManeuver.SLIGHT_RIGHT,
            7 to NavManeuver.SHARP_RIGHT,
            8 to NavManeuver.KEEP_LEFT,
            9 to NavManeuver.KEEP_RIGHT,
            10 to NavManeuver.UTURN_LEFT,
            11 to NavManeuver.UTURN_RIGHT,
            13 to NavManeuver.ROUNDABOUT,
            14 to NavManeuver.ROUNDABOUT
        )
        for ((code, expectedManeuver) in fallbackTurnCodes) {
            val mapped = OsmAndTurnMapper.toNavFrame(
                OsmAndNavSample(
                    routeActive = true,
                    directionDistanceM = 120,
                    directionTurnType = code,
                    nextTurnTypeCode = null
                ),
                seq = 3
            )
            assertEquals("turnType=$code", expectedManeuver, mapped.maneuver)
        }
    }

    @Test
    fun `maps off-route final approach arrived and cancelled idle transitions`() {
        val offRoute = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 45,
                directionTurnType = 12, // TurnType.OFFR
                nextTurnTypeCode = "OFFR",
                currentTurnName = "Residency Rd",
                leftTimeSec = 180,
                leftDistanceM = 1_200
            ),
            seq = 4
        )
        assertEquals(NavStatus.REROUTING, offRoute.status)
        assertEquals(NavManeuver.NONE, offRoute.maneuver)
        assertEquals(45L, offRoute.distToTurnM)
        assertEquals("Residency Rd", offRoute.street)

        // Final leg: route active with remaining distance, no next turn left
        val finalLeg = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = -1,
                directionTurnType = -1,
                nextTurnTypeCode = null,
                currentTurnName = "Test Lab Gate",
                leftTimeSec = 25,
                leftDistanceM = 80
            ),
            seq = 5
        )
        assertEquals(NavStatus.NAVIGATING, finalLeg.status)
        assertEquals(NavManeuver.ARRIVE, finalLeg.maneuver)
        assertEquals(80L, finalLeg.distToTurnM)
        assertEquals(1, finalLeg.etaMin)
        assertEquals(1, finalLeg.remDist100m) // non-zero distance rounds up to at least 0.1 km
        assertEquals("Test Lab Gate", finalLeg.street)

        // Route clears when destination was within arrival window (0..150 m) -> ARRIVED
        val arrived = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(routeActive = false),
            seq = 6,
            wasNavigating = true,
            prevApproachDistanceM = 40
        )
        assertEquals(NavStatus.ARRIVED, arrived.status)
        assertEquals(NavManeuver.ARRIVE, arrived.maneuver)

        val arrivedAtZero = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(routeActive = false),
            seq = 6,
            wasNavigating = true,
            prevApproachDistanceM = 0
        )
        assertEquals(NavStatus.ARRIVED, arrivedAtZero.status)
        assertEquals(NavManeuver.ARRIVE, arrivedAtZero.maneuver)

        val arrivedAtWindowEdge = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(routeActive = false),
            seq = 6,
            wasNavigating = true,
            prevApproachDistanceM = 150
        )
        assertEquals(NavStatus.ARRIVED, arrivedAtWindowEdge.status)

        // Route clears when cancelled outside arrival window or during REROUTING -> IDLE
        val cancelled = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(routeActive = false),
            seq = 7,
            wasNavigating = true,
            prevApproachDistanceM = 151
        )
        assertEquals(NavStatus.IDLE, cancelled.status)
        assertEquals(NavManeuver.NONE, cancelled.maneuver)
        assertEquals("", cancelled.street)

        val cancelledFromRerouting = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(routeActive = false),
            seq = 7,
            wasNavigating = false,
            prevApproachDistanceM = 40
        )
        assertEquals(NavStatus.IDLE, cancelledFromRerouting.status)
        assertEquals(NavManeuver.NONE, cancelledFromRerouting.maneuver)
    }

    @Test
    fun `saturates huge leftTimeSec and leftDistanceM without 32-bit Int overflow`() {
        val boundary = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 500,
                directionTurnType = 2,
                nextTurnTypeCode = "TL",
                nextTurnName = "Main St",
                leftTimeSec = Int.MAX_VALUE - 58,
                leftDistanceM = Int.MAX_VALUE - 49
            ),
            seq = 8
        )
        assertEquals(0xFFFF, boundary.etaMin)
        assertEquals(0xFFFF, boundary.remDist100m)

        val maxValues = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 500,
                directionTurnType = 2,
                nextTurnTypeCode = "TL",
                nextTurnName = "Main St",
                leftTimeSec = Int.MAX_VALUE,
                leftDistanceM = Int.MAX_VALUE
            ),
            seq = 9
        )
        assertEquals(0xFFFF, maxValues.etaMin)
        assertEquals(0xFFFF, maxValues.remDist100m)
    }

    @Test
    fun `falls back past control-char-only street candidates`() {
        val nextOnlyControls = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 120,
                directionTurnType = 2,
                nextTurnTypeCode = "TL",
                nextTurnName = "\u0007\u001F\u007F",
                currentTurnName = "Brigade Rd"
            ),
            seq = 10
        )
        assertEquals("Brigade Rd", nextOnlyControls.street)

        val allControls = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 120,
                directionTurnType = 2,
                nextTurnTypeCode = "TL",
                nextTurnName = "\u0007\u001F\u007F",
                currentTurnName = "\u0000\u0008\u001B"
            ),
            seq = 11
        )
        assertEquals("", allControls.street)

        val reroutingControls = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 35,
                directionTurnType = 12,
                nextTurnTypeCode = "OFFR",
                currentTurnName = "\u0007\u001F\u007F"
            ),
            seq = 12
        )
        assertEquals("Rerouting...", reroutingControls.street)

        val arriveControls = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 15,
                directionTurnType = -1,
                nextTurnTypeCode = null,
                currentTurnName = "\u0007\u001F\u007F",
                leftDistanceM = 15
            ),
            seq = 13
        )
        assertEquals("Destination", arriveControls.street)

        val embeddedControls = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 100,
                directionTurnType = 5,
                nextTurnTypeCode = "TR",
                nextTurnName = "\u0007MG\u0008Rd\u007F"
            ),
            seq = 14
        )
        assertEquals("MG Rd", embeddedControls.street)

        val c1Controls = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 100,
                directionTurnType = 5,
                nextTurnTypeCode = "TR",
                nextTurnName = "\u0080\u0085\u009F",
                currentTurnName = "Residency\u0085Rd"
            ),
            seq = 17
        )
        assertEquals("Residency Rd", c1Controls.street)
    }

    @Test
    fun `emits final-leg ARRIVE when leftDistanceM drops to zero`() {
        val withDirectionDist = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 12,
                directionTurnType = -1,
                nextTurnTypeCode = null,
                currentTurnName = "Test Lab Gate",
                leftTimeSec = 0,
                leftDistanceM = 0
            ),
            seq = 15
        )
        assertEquals(NavStatus.NAVIGATING, withDirectionDist.status)
        assertEquals(NavManeuver.ARRIVE, withDirectionDist.maneuver)
        assertEquals(12L, withDirectionDist.distToTurnM)
        assertEquals(0, withDirectionDist.remDist100m)
        assertEquals("Test Lab Gate", withDirectionDist.street)

        val atZeroMeters = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = -1,
                directionTurnType = -1,
                nextTurnTypeCode = null,
                currentTurnName = null,
                leftTimeSec = 0,
                leftDistanceM = 0
            ),
            seq = 16
        )
        assertEquals(NavStatus.NAVIGATING, atZeroMeters.status)
        assertEquals(NavManeuver.ARRIVE, atZeroMeters.maneuver)
        assertEquals(0L, atZeroMeters.distToTurnM)
        assertEquals("Destination", atZeroMeters.street)
    }
}
