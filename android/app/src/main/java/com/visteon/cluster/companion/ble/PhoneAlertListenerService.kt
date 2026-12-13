package com.visteon.cluster.companion.ble

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale

data class PhoneAlertCounts(
    val isRinging: Boolean = false,
    val missedCallCount: Int = 0,
    val messageCount: Int = 0
)

data class GoogleMapsNavUpdate(
    val frame: NavFrame,
    val summary: String
)

class PhoneAlertListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        syncInitialActiveState()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notif = sbn?.notification ?: return
        val pkg = sbn.packageName.orEmpty()

        // 1. Live Google Maps turn-by-turn navigation notification
        if (pkg == GOOGLE_MAPS_PKG) {
            parseGoogleMapsNotification(notif)?.let { update ->
                _googleMapsNav.value = update
            }
            return
        }

        if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        // Ignore pre-existing status bar notifications that were already posted before listener/BLE started
        val eventId = "${sbn.key}:${sbn.postTime}"
        if (sbn.postTime < listenerConnectedAtMs) {
            seenMessageEvents.add(eventId)
            seenMissedCallEvents.add(eventId)
            return
        }

        val category = notif.category.orEmpty()
        val extras = notif.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val combinedLower = "$title $text".lowercase(Locale.US)

        val isDialerPkg = pkg.contains("dialer") ||
            pkg.contains("incallui") ||
            pkg.contains("telecom") ||
            pkg.contains("contacts")

        // 2. Explicit Missed Call notification
        if (category == Notification.CATEGORY_MISSED_CALL ||
            (isDialerPkg && combinedLower.contains("missed call"))
        ) {
            if (seenMissedCallEvents.add(eventId)) {
                activeRingingKeys.clear()
                wasCallAnswered = false
                lastMissedRecordedAtMs = System.currentTimeMillis()
                _counts.update {
                    it.copy(
                        isRinging = false,
                        missedCallCount = (it.missedCallCount + 1).coerceAtMost(99)
                    )
                }
            }
            return
        }

        // 3. Incoming vs. Outgoing / Answered call state transitions
        if (category == Notification.CATEGORY_CALL || isDialerPkg) {
            val hasChronometer = notif.extras?.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false) == true
            val hasAnswerAction = notif.actions?.any { action ->
                val label = action.title?.toString()?.lowercase(Locale.US).orEmpty()
                label.contains("answer") || label.contains("accept") || label.contains("decline") || label.contains("reject")
            } == true

            val isOutgoingOrAnswered = hasChronometer ||
                combinedLower.contains("ongoing") ||
                combinedLower.contains("in call") ||
                combinedLower.contains("dialing") ||
                combinedLower.contains("calling") ||
                combinedLower.contains("ringing...")

            val isTrueIncoming = !isOutgoingOrAnswered &&
                (hasAnswerAction || notif.fullScreenIntent != null || combinedLower.contains("incoming"))

            when {
                isTrueIncoming -> {
                    wasCallAnswered = false
                    activeRingingKeys.add(sbn.key)
                    _counts.update { it.copy(isRinging = true) }
                }
                isOutgoingOrAnswered -> {
                    wasCallAnswered = true
                    activeRingingKeys.clear()
                    _counts.update { it.copy(isRinging = false) }
                }
            }
            return
        }

        // 4. Persistent unread message counter (SMS, WhatsApp, Telegram, etc.)
        val isMessage = category == Notification.CATEGORY_MESSAGE ||
            pkg.contains("messaging") ||
            pkg.contains("mms") ||
            pkg.contains("whatsapp") ||
            pkg.contains("telegram")

        if (isMessage) {
            if (seenMessageEvents.add(eventId)) {
                _counts.update {
                    it.copy(messageCount = (it.messageCount + 1).coerceAtMost(99))
                }
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        val pkg = sbn.packageName.orEmpty()

        if (pkg == GOOGLE_MAPS_PKG) {
            val idleFrame = NavFrame(
                seq = nextNavSeq(),
                status = NavStatus.IDLE,
                maneuver = NavManeuver.NONE,
                distToTurnM = 0L,
                etaMin = 0,
                remDist100m = 0,
                street = ""
            )
            _googleMapsNav.value = GoogleMapsNavUpdate(idleFrame, "Google Maps idle")
            return
        }

        if (activeRingingKeys.remove(key) && activeRingingKeys.isEmpty()) {
            val now = System.currentTimeMillis()
            val shouldIncrementFallback = !wasCallAnswered && (now - lastMissedRecordedAtMs > 2_000L)
            if (shouldIncrementFallback) {
                lastMissedRecordedAtMs = now
            }
            wasCallAnswered = false
            _counts.update {
                it.copy(
                    isRinging = false,
                    missedCallCount = if (shouldIncrementFallback) {
                        (it.missedCallCount + 1).coerceAtMost(99)
                    } else {
                        it.missedCallCount
                    }
                )
            }
        }
    }

    private fun syncInitialActiveState() {
        listenerConnectedAtMs = System.currentTimeMillis()
        val list = try {
            activeNotifications ?: emptyArray()
        } catch (_: SecurityException) {
            emptyArray()
        }
        for (sbn in list) {
            if (sbn.packageName == GOOGLE_MAPS_PKG) {
                parseGoogleMapsNotification(sbn.notification)?.let { _googleMapsNav.value = it }
            } else {
                val eventId = "${sbn.key}:${sbn.postTime}"
                seenMessageEvents.add(eventId)
                seenMissedCallEvents.add(eventId)
            }
        }
    }

    private fun parseGoogleMapsNotification(notif: Notification): GoogleMapsNavUpdate? {
        val extras = notif.extras ?: return null
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()

        val combined = listOf(title, text, bigText, subText)
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
        if (combined.isBlank()) return null

        val lower = combined.lowercase(Locale.US)
        val status = when {
            lower.contains("rerouting") -> NavStatus.REROUTING
            lower.contains("arrived") || lower.contains("destination") -> NavStatus.ARRIVED
            else -> NavStatus.NAVIGATING
        }

        val maneuver = when {
            status == NavStatus.ARRIVED -> NavManeuver.ARRIVE
            lower.contains("u-turn") || lower.contains("uturn") -> NavManeuver.UTURN_LEFT
            lower.contains("roundabout") -> NavManeuver.ROUNDABOUT
            lower.contains("sharp left") -> NavManeuver.SHARP_LEFT
            lower.contains("sharp right") -> NavManeuver.SHARP_RIGHT
            lower.contains("slight left") || lower.contains("keep left") -> NavManeuver.SLIGHT_LEFT
            lower.contains("slight right") || lower.contains("keep right") -> NavManeuver.SLIGHT_RIGHT
            lower.contains("left") -> NavManeuver.LEFT
            lower.contains("right") -> NavManeuver.RIGHT
            else -> NavManeuver.STRAIGHT
        }

        val distMeters = extractDistanceMeters(title.ifEmpty { combined })
        val etaMinutes = extractEtaMinutes(subText.ifEmpty { combined })
        val remDist100m = extractRemainingDist100m(subText.ifEmpty { combined })

        val streetCandidate = when {
            text.isNotBlank() && !text.equals(title, ignoreCase = true) -> text
            title.contains("·") -> title.substringAfter("·").trim()
            title.contains(" onto ", ignoreCase = true) -> title.substringAfter(" onto ", "").trim()
            title.contains(" toward ", ignoreCase = true) -> title.substringAfter(" toward ", "").trim()
            else -> title
        }.take(48)

        val frame = NavFrame(
            seq = nextNavSeq(),
            status = status,
            maneuver = maneuver,
            roundaboutExit = extractRoundaboutExit(lower),
            distToTurnM = distMeters,
            etaMin = etaMinutes,
            remDist100m = remDist100m,
            street = streetCandidate
        )
        return GoogleMapsNavUpdate(frame = frame, summary = combined)
    }

    private fun extractDistanceMeters(src: String): Long {
        val m = Regex("""(\d+(?:\.\d+)?)\s*(km|m)\b""", RegexOption.IGNORE_CASE).find(src) ?: return 0L
        val value = m.groupValues[1].toDoubleOrNull() ?: return 0L
        val unit = m.groupValues[2].lowercase(Locale.US)
        return if (unit == "km") (value * 1000.0).toLong() else value.toLong()
    }

    private fun extractEtaMinutes(src: String): Int {
        val hrMin = Regex("""(\d+)\s*hr?\s*(\d+)\s*min""", RegexOption.IGNORE_CASE).find(src)
        if (hrMin != null) {
            val h = hrMin.groupValues[1].toIntOrNull() ?: 0
            val mins = hrMin.groupValues[2].toIntOrNull() ?: 0
            return h * 60 + mins
        }
        val minOnly = Regex("""(\d+)\s*min\b""", RegexOption.IGNORE_CASE).find(src)
        return minOnly?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun extractRemainingDist100m(src: String): Int {
        val matches = Regex("""(\d+(?:\.\d+)?)\s*(km|m)\b""", RegexOption.IGNORE_CASE).findAll(src).toList()
        val last = matches.lastOrNull() ?: return 0
        val value = last.groupValues[1].toDoubleOrNull() ?: return 0
        val unit = last.groupValues[2].lowercase(Locale.US)
        return if (unit == "km") (value * 10.0).toInt() else (value / 100.0).toInt()
    }

    private fun extractRoundaboutExit(lower: String): Int {
        val m = Regex("""(\d+)(?:st|nd|rd|th)\s+exit""").find(lower)
        return m?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    companion object {
        private const val GOOGLE_MAPS_PKG = "com.google.android.apps.maps"

        private val _counts = MutableStateFlow(PhoneAlertCounts())
        val counts: StateFlow<PhoneAlertCounts> = _counts.asStateFlow()

        private val _googleMapsNav = MutableStateFlow<GoogleMapsNavUpdate?>(null)
        val googleMapsNav: StateFlow<GoogleMapsNavUpdate?> = _googleMapsNav.asStateFlow()

        private val activeRingingKeys = mutableSetOf<String>()
        private val seenMissedCallEvents = mutableSetOf<String>()
        private val seenMessageEvents = mutableSetOf<String>()
        private var wasCallAnswered = false
        private var lastMissedRecordedAtMs = 0L
        private var listenerConnectedAtMs = 0L
        private var navSeqCounter = 1

        private fun nextNavSeq(): Int {
            val s = navSeqCounter++
            if (navSeqCounter > 0xFFFF) navSeqCounter = 1
            return s
        }

        fun resetMissedCalls() {
            activeRingingKeys.clear()
            wasCallAnswered = false
            _counts.update { it.copy(isRinging = false, missedCallCount = 0) }
        }

        fun resetMessages() {
            _counts.update { it.copy(messageCount = 0) }
        }

        fun resetAll() {
            listenerConnectedAtMs = System.currentTimeMillis()
            activeRingingKeys.clear()
            wasCallAnswered = false
            _counts.value = PhoneAlertCounts(isRinging = false, missedCallCount = 0, messageCount = 0)
        }
    }
}
