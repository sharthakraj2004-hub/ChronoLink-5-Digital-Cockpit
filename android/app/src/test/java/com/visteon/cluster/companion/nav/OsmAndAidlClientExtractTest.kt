package com.visteon.cluster.companion.nav

import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OsmAndAidlClientExtractTest {

    @Test
    fun `extracts valid turn bundle fields and direction info`() {
        val turnMap = mapOf<String, Any?>(
            "next_turn_type" to "TL",
            "next_turn_distance" to 240,
            "next_turn_name" to "MG Road",
            "current_turn_name" to "Brigade Rd"
        )

        val sample = OsmAndAidlClient.extractNavSample(
            turnLookup = turnMap::get,
            leftTimeSec = 300,
            leftDistanceM = 2_400,
            directionDistanceM = 235,
            directionTurnType = 2,
            isLeftSide = true
        )

        assertEquals(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 235,
                directionTurnType = 2,
                isLeftSide = true,
                nextTurnTypeCode = "TL",
                nextTurnDistanceM = 240,
                nextTurnName = "MG Road",
                currentTurnName = "Brigade Rd",
                leftTimeSec = 300,
                leftDistanceM = 2_400
            ),
            sample
        )
    }

    @Test
    fun `returns null nextTurnDistanceM for null or non-Int values and preserves mapper fallback`() {
        val invalidValues: List<Any?> = listOf(null, "250", 250L, 250.5, true)

        for (rawDistance in invalidValues) {
            val turnMap = mapOf<String, Any?>(
                "next_turn_type" to "TR",
                "next_turn_distance" to rawDistance,
                "next_turn_name" to "Church St"
            )

            val sample = OsmAndAidlClient.extractNavSample(
                turnLookup = turnMap::get,
                leftTimeSec = 180,
                leftDistanceM = 1_250,
                directionDistanceM = -1,
                directionTurnType = -1,
                isLeftSide = false
            )

            assertNull("Expected null for rawDistance=$rawDistance", sample.nextTurnDistanceM)

            val frame = OsmAndTurnMapper.toNavFrame(sample, seq = 1)
            assertEquals(NavStatus.NAVIGATING, frame.status)
            assertEquals(NavManeuver.RIGHT, frame.maneuver)
            assertEquals("rawDistance=$rawDistance must fall back to leftDistanceM", 1_250L, frame.distToTurnM)
        }
    }

    @Test
    fun `preserves legitimate zero nextTurnDistanceM and missing key as null`() {
        val zeroDistSample = OsmAndAidlClient.extractNavSample(
            turnLookup = mapOf<String, Any?>("next_turn_distance" to 0)::get,
            leftTimeSec = 30,
            leftDistanceM = 500
        )
        assertEquals(0, zeroDistSample.nextTurnDistanceM)

        val missingKeySample = OsmAndAidlClient.extractNavSample(
            turnLookup = emptyMap<String, Any?>()::get,
            leftTimeSec = 30,
            leftDistanceM = 500
        )
        assertNull(missingKeySample.nextTurnDistanceM)
    }

    @Test
    fun `returns null for non-String turn text fields without throwing`() {
        val turnMap = mapOf<String, Any?>(
            "next_turn_type" to 99,
            "next_turn_name" to listOf("Main St"),
            "current_turn_name" to 1234L
        )

        val sample = OsmAndAidlClient.extractNavSample(
            turnLookup = turnMap::get,
            leftTimeSec = 60,
            leftDistanceM = 400
        )

        assertTrue(sample.routeActive)
        assertNull(sample.nextTurnTypeCode)
        assertNull(sample.nextTurnName)
        assertNull(sample.currentTurnName)
    }

    @Test
    fun `derives routeActive from turn bundle, remaining time or distance, or valid direction`() {
        val idle = OsmAndAidlClient.extractNavSample(
            turnLookup = null,
            leftTimeSec = 0,
            leftDistanceM = 0,
            directionDistanceM = -1,
            directionTurnType = -1
        )
        assertFalse(idle.routeActive)

        val partialDirectionOnly = OsmAndAidlClient.extractNavSample(
            turnLookup = null,
            leftTimeSec = 0,
            leftDistanceM = 0,
            directionDistanceM = 50,
            directionTurnType = -1
        )
        assertFalse(partialDirectionOnly.routeActive)

        assertTrue(
            OsmAndAidlClient.extractNavSample(
                turnLookup = emptyMap<String, Any?>()::get,
                leftTimeSec = 0,
                leftDistanceM = 0
            ).routeActive
        )
        assertTrue(
            OsmAndAidlClient.extractNavSample(
                turnLookup = null,
                leftTimeSec = 0,
                leftDistanceM = 1
            ).routeActive
        )
        assertTrue(
            OsmAndAidlClient.extractNavSample(
                turnLookup = null,
                leftTimeSec = 1,
                leftDistanceM = 0
            ).routeActive
        )
        assertTrue(
            OsmAndAidlClient.extractNavSample(
                turnLookup = null,
                leftTimeSec = 0,
                leftDistanceM = 0,
                directionDistanceM = 0,
                directionTurnType = 1
            ).routeActive
        )
    }

    @Test
    fun `pending bind skips duplicate connect within timeout, expires after timeout, and respects forceRebind`() {
        val pkg = "net.osmand.plus"

        // Within 5s window and forceRebind=false -> skip duplicate bindService.
        assertTrue(
            OsmAndAidlClient.shouldSkipPendingBind(
                isBound = true,
                isBindingPending = true,
                boundPackage = pkg,
                targetPackage = pkg,
                hasProxy = false,
                forceRebind = false,
                nowMs = 13_999L,
                bindStartedAtMs = 10_000L
            )
        )

        // At or past 5s pending timeout -> allow fresh rebind.
        assertFalse(
            OsmAndAidlClient.shouldSkipPendingBind(
                isBound = true,
                isBindingPending = true,
                boundPackage = pkg,
                targetPackage = pkg,
                hasProxy = false,
                forceRebind = false,
                nowMs = 15_000L,
                bindStartedAtMs = 10_000L
            )
        )

        // Explicit user reconnect (forceRebind=true) never skips even right after bind started.
        assertFalse(
            OsmAndAidlClient.shouldSkipPendingBind(
                isBound = true,
                isBindingPending = true,
                boundPackage = pkg,
                targetPackage = pkg,
                hasProxy = false,
                forceRebind = true,
                nowMs = 10_050L,
                bindStartedAtMs = 10_000L
            )
        )

        // forceRebind=true must NOT skip even when an existing proxy is already bound.
        assertTrue(
            OsmAndAidlClient.shouldSkipExistingProxy(
                forceRebind = false,
                isBound = true,
                hasProxy = true,
                boundPackage = pkg,
                targetPackage = pkg
            )
        )
        assertFalse(
            OsmAndAidlClient.shouldSkipExistingProxy(
                forceRebind = true,
                isBound = true,
                hasProxy = true,
                boundPackage = pkg,
                targetPackage = pkg
            )
        )
    }

    @Test
    fun `stale directionInfo expires on idle grace window and TTL so route end and nextTurnDistanceM work`() {
        // Active turnInfo keeps recent directionInfo valid until DIRECTION_STALE_TTL_MS.
        assertFalse(
            OsmAndAidlClient.isDirectionInfoStale(
                hasTurnInfo = true,
                leftDistanceM = 500,
                leftTimeSec = 60,
                ageMs = OsmAndAidlClient.DIRECTION_STALE_TTL_MS - 1L
            )
        )
        assertTrue(
            OsmAndAidlClient.isDirectionInfoStale(
                hasTurnInfo = true,
                leftDistanceM = 500,
                leftTimeSec = 60,
                ageMs = OsmAndAidlClient.DIRECTION_STALE_TTL_MS
            )
        )

        // Idle appInfo clears stale directionInfo once DIRECTION_IDLE_GRACE_MS elapses.
        assertFalse(
            OsmAndAidlClient.isDirectionInfoStale(
                hasTurnInfo = false,
                leftDistanceM = 0,
                leftTimeSec = 0,
                ageMs = OsmAndAidlClient.DIRECTION_IDLE_GRACE_MS - 1L
            )
        )
        assertTrue(
            OsmAndAidlClient.isDirectionInfoStale(
                hasTurnInfo = false,
                leftDistanceM = 0,
                leftTimeSec = 0,
                ageMs = OsmAndAidlClient.DIRECTION_IDLE_GRACE_MS
            )
        )
    }
}
