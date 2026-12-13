package com.visteon.cluster.companion.sim

import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus

data class RouteLeg(
    val status: NavStatus,
    val maneuver: NavManeuver,
    val roundaboutExit: Int = 0,
    val startDistM: Long,
    val distStepM: Long,
    val etaMin: Int,
    val remDist100m: Int,
    val street: String
)

data class SimulatorSnapshot(
    val isRunning: Boolean,
    val legIndex: Int,
    val totalLegs: Int,
    val frame: NavFrame
)

class DemoRouteSimulator(
    private val legs: List<RouteLeg> = DEFAULT_LEGS
) {
    init {
        require(legs.isNotEmpty()) { "DemoRouteSimulator requires at least one route leg" }
    }

    private var seq = 0
    private var legIndex = 0
    private var currentDistM = 0L
    private var running = false
    private var hasStarted = false
    private var currentFrame = NavFrame(seq = 0, status = NavStatus.IDLE, maneuver = NavManeuver.NONE)

    val isRunning: Boolean get() = running

    fun snapshot(): SimulatorSnapshot = SimulatorSnapshot(
        isRunning = running,
        legIndex = legIndex,
        totalLegs = legs.size,
        frame = currentFrame
    )

    fun startOrResume(): SimulatorSnapshot {
        if (!hasStarted || currentFrame.status == NavStatus.ARRIVED || currentFrame.status == NavStatus.IDLE) {
            legIndex = 0
            currentDistM = legs.first().startDistM
            hasStarted = true
            running = true
            emitCurrentLeg()
        } else {
            running = true
        }
        return snapshot()
    }

    fun pause(): SimulatorSnapshot {
        running = false
        return snapshot()
    }

    fun resetToIdle(): SimulatorSnapshot {
        running = false
        hasStarted = false
        legIndex = 0
        currentDistM = 0L
        seq = nextSeq()
        currentFrame = NavFrame(
            seq = seq,
            status = NavStatus.IDLE,
            maneuver = NavManeuver.NONE,
            roundaboutExit = 0,
            distToTurnM = 0L,
            etaMin = 0,
            remDist100m = 0,
            street = ""
        )
        return snapshot()
    }

    fun nextStep(): SimulatorSnapshot {
        if (!hasStarted || currentFrame.status == NavStatus.IDLE) {
            legIndex = 0
            hasStarted = true
        } else {
            legIndex = (legIndex + 1) % legs.size
        }
        val leg = legs[legIndex]
        currentDistM = leg.startDistM
        if (leg.status == NavStatus.ARRIVED) {
            running = false
        }
        emitCurrentLeg()
        return snapshot()
    }

    fun tick(): SimulatorSnapshot? {
        if (!running) {
            return null
        }

        val leg = legs[legIndex]
        if (leg.status == NavStatus.ARRIVED) {
            running = false
            return null
        }

        if (leg.distStepM > 0L && currentDistM > leg.distStepM) {
            currentDistM = (currentDistM - leg.distStepM).coerceAtLeast(0L)
            emitCurrentLeg()
            return snapshot()
        }

        if (legIndex + 1 < legs.size) {
            legIndex += 1
            val nextLeg = legs[legIndex]
            currentDistM = nextLeg.startDistM
            if (nextLeg.status == NavStatus.ARRIVED) {
                running = false
            }
            emitCurrentLeg()
            return snapshot()
        }

        running = false
        return null
    }

    private fun emitCurrentLeg() {
        val leg = legs[legIndex]
        seq = nextSeq()
        currentFrame = NavFrame(
            seq = seq,
            status = leg.status,
            maneuver = leg.maneuver,
            roundaboutExit = leg.roundaboutExit,
            distToTurnM = currentDistM,
            etaMin = leg.etaMin,
            remDist100m = leg.remDist100m,
            street = leg.street
        )
    }

    private fun nextSeq(): Int = (seq + 1) and 0xFF

    companion object {
        val DEFAULT_LEGS: List<RouteLeg> = listOf(
            RouteLeg(
                status = NavStatus.NAVIGATING,
                maneuver = NavManeuver.STRAIGHT,
                startDistM = 350L,
                distStepM = 100L,
                etaMin = 8,
                remDist100m = 32,
                street = "Main St"
            ),
            RouteLeg(
                status = NavStatus.NAVIGATING,
                maneuver = NavManeuver.RIGHT,
                startDistM = 240L,
                distStepM = 80L,
                etaMin = 6,
                remDist100m = 24,
                street = "Oak Ave"
            ),
            RouteLeg(
                status = NavStatus.NAVIGATING,
                maneuver = NavManeuver.ROUNDABOUT,
                roundaboutExit = 2,
                startDistM = 300L,
                distStepM = 100L,
                etaMin = 4,
                remDist100m = 16,
                street = "Ring Rd (Exit 2)"
            ),
            RouteLeg(
                status = NavStatus.NAVIGATING,
                maneuver = NavManeuver.SHARP_LEFT,
                startDistM = 200L,
                distStepM = 70L,
                etaMin = 2,
                remDist100m = 8,
                street = "Tech Park Dr"
            ),
            RouteLeg(
                status = NavStatus.NAVIGATING,
                maneuver = NavManeuver.KEEP_RIGHT,
                startDistM = 120L,
                distStepM = 60L,
                etaMin = 1,
                remDist100m = 3,
                street = "Gate B Access"
            ),
            RouteLeg(
                status = NavStatus.ARRIVED,
                maneuver = NavManeuver.ARRIVE,
                startDistM = 0L,
                distStepM = 0L,
                etaMin = 0,
                remDist100m = 0,
                street = "Test Lab Destination"
            )
        )
    }
}
