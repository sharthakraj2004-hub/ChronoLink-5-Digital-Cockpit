package com.visteon.cluster.companion.nav

import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavProtocol
import com.visteon.cluster.companion.protocol.NavStatus

/**
 * Snapshot of raw navigation state extracted from OsmAnd AIDL (`ADirectionInfo` + `AppInfoParams`).
 * Kept Android-framework-free so mapping logic can be verified directly on the JVM.
 */
data class OsmAndNavSample(
    val routeActive: Boolean,
    val directionDistanceM: Int = -1,
    val directionTurnType: Int = -1,
    val isLeftSide: Boolean = false,
    val nextTurnTypeCode: String? = null,
    val nextTurnDistanceM: Int? = null,
    val nextTurnName: String? = null,
    val currentTurnName: String? = null,
    val leftTimeSec: Int = 0,
    val leftDistanceM: Int = 0
)

/** Maps OsmAnd `TurnType` codes/IDs and route progress into packed cluster [NavFrame]s. */
object OsmAndTurnMapper {

    private const val OFFR_TURN_TYPE_ID = 12
    private const val ARRIVAL_WINDOW_M = 150

    private val TURN_CODE_MAP = mapOf(
        "C" to NavManeuver.STRAIGHT,
        "TL" to NavManeuver.LEFT,
        "TSLL" to NavManeuver.SLIGHT_LEFT,
        "TSHL" to NavManeuver.SHARP_LEFT,
        "TR" to NavManeuver.RIGHT,
        "TSLR" to NavManeuver.SLIGHT_RIGHT,
        "TSHR" to NavManeuver.SHARP_RIGHT,
        "KL" to NavManeuver.KEEP_LEFT,
        "KR" to NavManeuver.KEEP_RIGHT,
        "TU" to NavManeuver.UTURN_LEFT,
        "TRU" to NavManeuver.UTURN_RIGHT
    )

    // Matches net.osmand.router.TurnType integer constants (1..14).
    private val TURN_ID_MAP = mapOf(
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

    fun mapTurn(turnCode: String?, turnTypeId: Int = -1): Pair<NavManeuver, Int> {
        val normalized = turnCode?.trim()?.uppercase()
        if (!normalized.isNullOrEmpty()) {
            TURN_CODE_MAP[normalized]?.let { return it to 0 }
            if (normalized.startsWith("RNDB") || normalized.startsWith("RNLB")) {
                val exit = normalized.substring(4).toIntOrNull()?.coerceIn(0, 255) ?: 0
                return NavManeuver.ROUNDABOUT to exit
            }
        }
        val fallback = TURN_ID_MAP[turnTypeId] ?: NavManeuver.NONE
        return fallback to 0
    }

    fun approachDistanceM(sample: OsmAndNavSample): Int = when {
        sample.leftDistanceM > 0 -> sample.leftDistanceM
        sample.directionDistanceM >= 0 -> sample.directionDistanceM
        sample.nextTurnDistanceM != null && sample.nextTurnDistanceM > 0 -> sample.nextTurnDistanceM
        else -> 0
    }

    fun toNavFrame(
        sample: OsmAndNavSample,
        seq: Int,
        wasNavigating: Boolean = false,
        prevApproachDistanceM: Int = 0
    ): NavFrame {
        val maskedSeq = seq and 0xFF
        if (!sample.routeActive) {
            return if (wasNavigating && prevApproachDistanceM in 0..ARRIVAL_WINDOW_M) {
                NavFrame(
                    seq = maskedSeq,
                    status = NavStatus.ARRIVED,
                    maneuver = NavManeuver.ARRIVE,
                    street = "Destination"
                )
            } else {
                NavFrame(
                    seq = maskedSeq,
                    status = NavStatus.IDLE,
                    maneuver = NavManeuver.NONE
                )
            }
        }

        val etaMin = if (sample.leftTimeSec <= 0) {
            0
        } else {
            ((sample.leftTimeSec.toLong() + 59L) / 60L).coerceAtMost(0xFFFFL).toInt()
        }
        val remDist100m = if (sample.leftDistanceM <= 0) {
            0
        } else {
            ((sample.leftDistanceM.toLong() + 50L) / 100L).coerceIn(1L, 0xFFFFL).toInt()
        }

        val isOffRoute = sample.directionTurnType == OFFR_TURN_TYPE_ID ||
            sample.nextTurnTypeCode?.trim().equals("OFFR", ignoreCase = true)
        if (isOffRoute) {
            return NavFrame(
                seq = maskedSeq,
                status = NavStatus.REROUTING,
                maneuver = NavManeuver.NONE,
                distToTurnM = sample.directionDistanceM.coerceAtLeast(0).toLong(),
                etaMin = etaMin,
                remDist100m = remDist100m,
                street = pickStreet(sample.currentTurnName, fallback = "Rerouting...")
            )
        }

        if (sample.nextTurnTypeCode.isNullOrBlank() && sample.directionTurnType < 0) {
            return NavFrame(
                seq = maskedSeq,
                status = NavStatus.NAVIGATING,
                maneuver = NavManeuver.ARRIVE,
                distToTurnM = maxOf(0, sample.directionDistanceM, sample.leftDistanceM).toLong(),
                etaMin = etaMin,
                remDist100m = remDist100m,
                street = pickStreet(sample.currentTurnName, fallback = "Destination")
            )
        }

        val (maneuver, roundaboutExit) = mapTurn(sample.nextTurnTypeCode, sample.directionTurnType)
        val distToTurnM = when {
            sample.directionDistanceM >= 0 -> sample.directionDistanceM.toLong()
            sample.nextTurnDistanceM != null && sample.nextTurnDistanceM >= 0 -> sample.nextTurnDistanceM.toLong()
            else -> sample.leftDistanceM.coerceAtLeast(0).toLong()
        }

        return NavFrame(
            seq = maskedSeq,
            status = NavStatus.NAVIGATING,
            maneuver = maneuver,
            roundaboutExit = roundaboutExit,
            distToTurnM = distToTurnM,
            etaMin = etaMin,
            remDist100m = remDist100m,
            street = pickStreet(sample.nextTurnName, sample.currentTurnName, fallback = "")
        )
    }

    private fun pickStreet(vararg candidates: String?, fallback: String): String {
        for (candidate in candidates) {
            if (candidate == null) continue
            val sanitized = NavProtocol.sanitizeControlChars(candidate).trim()
            if (sanitized.isNotEmpty()) {
                return sanitized
            }
        }
        return fallback
    }
}
