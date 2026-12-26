package com.miswolf.app.ui.navigation

import kotlinx.serialization.Serializable

@Serializable
enum class SingMode {
    SOLO,
    KARAOKE,
}

@Serializable
data object HomeRoute

@Serializable
data object KaraokeRoute

@Serializable
data object GrowthRoute

@Serializable
data class SingRoute(
    val mode: SingMode,
    val songId: String? = null,
    val focusRuleId: String? = null,
    val loopStartMs: Long? = null,
    val loopEndMs: Long? = null,
    val octaveShift: Int = 0,
) {
    init {
        when (mode) {
            SingMode.KARAOKE -> require(!songId.isNullOrBlank()) {
                "KARAOKE mode requires non-blank songId"
            }
            SingMode.SOLO -> require(songId == null) {
                "SOLO mode requires songId == null"
            }
        }
        require(octaveShift in -2..2) {
            "octaveShift must be in -2..2, got $octaveShift"
        }
        val hasStart = loopStartMs != null
        val hasEnd = loopEndMs != null
        require(hasStart == hasEnd) {
            "loopStartMs and loopEndMs must both be set or both be null"
        }
        if (loopStartMs != null && loopEndMs != null) {
            require(loopStartMs >= 0L && loopEndMs > loopStartMs) {
                "Invalid loop range: [$loopStartMs, $loopEndMs)"
            }
        }
    }
}

@Serializable
data class DiagnosisRoute(
    val takeId: String,
    val mode: SingMode,
    val songId: String? = null,
)

/**
 * Clamps finding A/B loops by +/-1,000 ms within [0, totalDurationMs] per DD-6 §2.
 */
object AbLoopClamp {
    const val PADDING_MS: Long = 1_000L

    fun clampFindingLoop(
        startMs: Long,
        endMs: Long,
        isSongWide: Boolean,
        totalDurationMs: Long,
    ): Pair<Long, Long>? {
        if (isSongWide || totalDurationMs <= 0L || endMs <= startMs) {
            return null
        }
        val clampedStart = if (startMs < Long.MIN_VALUE + PADDING_MS) {
            0L
        } else {
            (startMs - PADDING_MS).coerceAtLeast(0L)
        }
        val clampedEnd = if (endMs > Long.MAX_VALUE - PADDING_MS) {
            totalDurationMs
        } else {
            (endMs + PADDING_MS).coerceAtMost(totalDurationMs)
        }
        return if (clampedEnd > clampedStart) clampedStart to clampedEnd else null
    }
}
