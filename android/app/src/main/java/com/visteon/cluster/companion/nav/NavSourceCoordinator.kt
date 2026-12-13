package com.visteon.cluster.companion.nav

import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import com.visteon.cluster.companion.sim.DemoRouteSimulator

enum class NavSourceMode(val label: String) {
    GOOGLE_MAPS("GOOGLE MAPS"),
    DEMO("DEMO"),
    OSMAND("OSMAND")
}

enum class OsmAndLinkStatus(val label: String) {
    DISCONNECTED("DISCONNECTED"),
    NOT_INSTALLED("NOT INSTALLED"),
    BINDING("BINDING"),
    PERMISSION_REQUIRED("NEED PERMISSION"),
    CONNECTED_IDLE("OSMAND IDLE"),
    NAVIGATING("OSMAND LIVE")
}

data class NavUiSnapshot(
    val sourceMode: NavSourceMode,
    val isSimRunning: Boolean,
    val legIndex: Int,
    val totalLegs: Int,
    val osmAndStatus: OsmAndLinkStatus,
    val osmAndPackage: String?,
    val statusMessage: String,
    val frame: NavFrame
)

/**
 * Coordinates exclusive navigation output between Google Maps notifications,
 * [DemoRouteSimulator], and OsmAnd AIDL, keeping BLE sequence numbers monotonic
 * across source switches and deduplicating identical frames.
 */
class NavSourceCoordinator(
    private val simulator: DemoRouteSimulator = DemoRouteSimulator()
) {
    private var seq = 0
    private var sourceMode = NavSourceMode.GOOGLE_MAPS
    private var activeFrame = idleFrame(seq = 0)

    private var googleMapsMessage = "Start a route in Google Maps on your phone"
    private var latestGoogleMapsFrame = idleFrame(seq = 0)

    private var osmAndStatus = OsmAndLinkStatus.DISCONNECTED
    private var osmAndPackage: String? = null
    private var osmAndMessage = "OsmAnd not connected."
    private var wasOsmAndNavigating = false
    private var prevOsmAndApproachDistM = 0
    private var latestOsmAndFrame = idleFrame(seq = 0)

    fun snapshot(): NavUiSnapshot {
        val simSnap = simulator.snapshot()
        val statusMsg = when (sourceMode) {
            NavSourceMode.GOOGLE_MAPS -> googleMapsMessage
            NavSourceMode.DEMO -> if (simSnap.isRunning) {
                "Demo running • leg ${simSnap.legIndex + 1}/${simSnap.totalLegs}"
            } else {
                "Demo ready • leg ${simSnap.legIndex + 1}/${simSnap.totalLegs}"
            }
            NavSourceMode.OSMAND -> osmAndMessage
        }
        return NavUiSnapshot(
            sourceMode = sourceMode,
            isSimRunning = simSnap.isRunning,
            legIndex = simSnap.legIndex,
            totalLegs = simSnap.totalLegs,
            osmAndStatus = osmAndStatus,
            osmAndPackage = osmAndPackage,
            statusMessage = statusMsg,
            frame = activeFrame
        )
    }

    fun selectSource(mode: NavSourceMode): NavFrame? {
        if (mode == sourceMode) {
            return null
        }
        if (mode == NavSourceMode.GOOGLE_MAPS) {
            simulator.pause()
            sourceMode = NavSourceMode.GOOGLE_MAPS
            return emitIfChanged(latestGoogleMapsFrame)
        }
        if (mode == NavSourceMode.OSMAND) {
            simulator.pause()
            sourceMode = NavSourceMode.OSMAND
            val target = if (osmAndStatus == OsmAndLinkStatus.NAVIGATING) {
                latestOsmAndFrame
            } else {
                val hadNonIdleFrame = latestOsmAndFrame.status != NavStatus.IDLE
                clearOsmAndRouteState()
                if (osmAndStatus == OsmAndLinkStatus.CONNECTED_IDLE && hadNonIdleFrame) {
                    osmAndMessage = connectedIdleMessage()
                }
                latestOsmAndFrame
            }
            return emitIfChanged(target)
        }

        sourceMode = NavSourceMode.DEMO
        return emitIfChanged(simulator.snapshot().frame)
    }

    fun onGoogleMapsUpdate(frame: NavFrame, summary: String): NavFrame? {
        latestGoogleMapsFrame = frame
        googleMapsMessage = if (frame.status == NavStatus.IDLE) {
            "Start a route in Google Maps on your phone"
        } else {
            "Google Maps Live • $summary"
        }
        if (sourceMode != NavSourceMode.GOOGLE_MAPS) {
            return null
        }
        return emitIfChanged(frame)
    }

    fun resetGoogleMapsToIdle(): NavFrame? {
        latestGoogleMapsFrame = idleFrame(seq = 0)
        googleMapsMessage = "Start a route in Google Maps on your phone"
        if (sourceMode != NavSourceMode.GOOGLE_MAPS) {
            return null
        }
        return emitIfChanged(latestGoogleMapsFrame)
    }

    fun startOrResumeDemo(): NavFrame? {
        if (sourceMode != NavSourceMode.DEMO) return null
        val snap = simulator.startOrResume()
        return emitIfChanged(snap.frame)
    }

    fun pauseDemo(): NavFrame? {
        if (sourceMode != NavSourceMode.DEMO) return null
        simulator.pause()
        return null
    }

    fun nextDemoStep(): NavFrame? {
        if (sourceMode != NavSourceMode.DEMO) return null
        val snap = simulator.nextStep()
        return emit(snap.frame)
    }

    fun resetDemoToIdle(): NavFrame? {
        if (sourceMode != NavSourceMode.DEMO) return null
        val snap = simulator.resetToIdle()
        return emitIfChanged(snap.frame)
    }

    fun tickDemo(): NavFrame? {
        if (sourceMode != NavSourceMode.DEMO) return null
        val snap = simulator.tick() ?: return null
        return emit(snap.frame)
    }

    fun onOsmAndStateChanged(
        status: OsmAndLinkStatus,
        packageName: String?,
        statusMessage: String
    ): NavFrame? {
        osmAndStatus = status
        osmAndPackage = packageName
        osmAndMessage = statusMessage
        if (status != OsmAndLinkStatus.CONNECTED_IDLE && status != OsmAndLinkStatus.NAVIGATING) {
            clearOsmAndRouteState()
            if (sourceMode == NavSourceMode.OSMAND) {
                return emitIfChanged(latestOsmAndFrame)
            }
        }
        return null
    }

    fun resetOsmAndToIdle(): NavFrame? {
        if (sourceMode != NavSourceMode.OSMAND) return null
        clearOsmAndRouteState()
        if (osmAndStatus == OsmAndLinkStatus.NAVIGATING) {
            osmAndStatus = OsmAndLinkStatus.CONNECTED_IDLE
        }
        if (osmAndStatus == OsmAndLinkStatus.CONNECTED_IDLE) {
            osmAndMessage = connectedIdleMessage()
        }
        return emitIfChanged(latestOsmAndFrame)
    }

    fun onOsmAndSample(sample: OsmAndNavSample): NavFrame? {
        val mapped = if (!sample.routeActive &&
            !wasOsmAndNavigating &&
            latestOsmAndFrame.status == NavStatus.ARRIVED
        ) {
            latestOsmAndFrame
        } else {
            OsmAndTurnMapper.toNavFrame(
                sample = sample,
                seq = seq,
                wasNavigating = wasOsmAndNavigating,
                prevApproachDistanceM = prevOsmAndApproachDistM
            )
        }
        val isNavigating = sample.routeActive && mapped.status == NavStatus.NAVIGATING
        wasOsmAndNavigating = isNavigating
        prevOsmAndApproachDistM = if (isNavigating) {
            OsmAndTurnMapper.approachDistanceM(sample)
        } else {
            0
        }
        latestOsmAndFrame = mapped
        osmAndStatus = if (sample.routeActive) {
            OsmAndLinkStatus.NAVIGATING
        } else {
            OsmAndLinkStatus.CONNECTED_IDLE
        }
        osmAndMessage = when (mapped.status) {
            NavStatus.NAVIGATING -> "Live route active (${osmAndPackage ?: "OsmAnd"})"
            NavStatus.REROUTING -> "Rerouting (${osmAndPackage ?: "OsmAnd"})"
            NavStatus.ARRIVED -> "Arrived at destination"
            NavStatus.IDLE -> connectedIdleMessage()
        }

        if (sourceMode != NavSourceMode.OSMAND) {
            return null
        }
        return emitIfChanged(mapped)
    }

    private fun clearOsmAndRouteState() {
        wasOsmAndNavigating = false
        prevOsmAndApproachDistM = 0
        latestOsmAndFrame = idleFrame(seq = 0)
    }

    private fun connectedIdleMessage(): String {
        return "Connected to ${osmAndPackage ?: "OsmAnd"} • Start a route in OsmAnd"
    }

    private fun emitIfChanged(candidate: NavFrame): NavFrame? {
        return if (sameNavContent(activeFrame, candidate)) null else emit(candidate)
    }

    private fun emit(frame: NavFrame): NavFrame {
        seq = (seq + 1) and 0xFF
        val stamped = frame.copy(seq = seq)
        activeFrame = stamped
        return stamped
    }

    companion object {
        private fun idleFrame(seq: Int) = NavFrame(
            seq = seq,
            status = NavStatus.IDLE,
            maneuver = NavManeuver.NONE
        )

        private fun sameNavContent(a: NavFrame, b: NavFrame): Boolean {
            return a.status == b.status &&
                a.maneuver == b.maneuver &&
                a.roundaboutExit == b.roundaboutExit &&
                a.distToTurnM == b.distToTurnM &&
                a.etaMin == b.etaMin &&
                a.remDist100m == b.remDist100m &&
                a.street == b.street
        }
    }
}
