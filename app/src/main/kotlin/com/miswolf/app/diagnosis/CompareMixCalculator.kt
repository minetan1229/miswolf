package com.miswolf.app.diagnosis

import com.miswolf.app.ui.state.CompareMixPreset
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * Computed compare-playback mix gains matching DD-1 `nativeSetCompareMix` bounds.
 */
data class CompareMixGains(
    val refWeight: Float,
    val userWeight: Float,
    val instWeight: Float,
    val lrSplit: Boolean,
    val rmsMatchGainDb: Float,
)

/**
 * Pure-Kotlin equal-power crossfade and RMS-matched gain calculator for Compare Mode.
 */
object CompareMixCalculator {
    const val DEFAULT_INST_WEIGHT: Float = 0.7f
    const val MIN_RMS_MATCH_DB: Float = -12.0f
    const val MAX_RMS_MATCH_DB: Float = 12.0f
    const val SILENCE_FLOOR_DBFS: Float = -60.0f

    private const val MIN_WEIGHT: Float = 0.0f
    private const val MAX_WEIGHT: Float = 2.0f
    private const val HALF_PI: Double = PI * 0.5

    /**
     * Returns the RMS matching gain in dB clamped to `[-12.0, +12.0]`, or `0.0f` if
     * either level is non-finite or below [SILENCE_FLOOR_DBFS].
     */
    fun computeRmsMatchGainDb(refRmsDbfs: Float, userRmsDbfs: Float): Float {
        if (!refRmsDbfs.isFinite() || !userRmsDbfs.isFinite()) return 0.0f
        if (refRmsDbfs < SILENCE_FLOOR_DBFS || userRmsDbfs < SILENCE_FLOOR_DBFS) return 0.0f
        return (refRmsDbfs - userRmsDbfs).coerceIn(MIN_RMS_MATCH_DB, MAX_RMS_MATCH_DB)
    }

    /**
     * Computes equal-power crossfade weights `(refWeight, userWeight)` for `alpha in [0, 1]`
     * such that `ref^2 + user^2 == 1.0`.
     */
    fun computeEqualPowerGains(alpha: Float): Pair<Float, Float> {
        val clamped = if (alpha.isFinite()) alpha.coerceIn(0.0f, 1.0f) else 0.5f
        val angle = clamped.toDouble() * HALF_PI
        val refGain = cos(angle).toFloat()
        val userGain = sin(angle).toFloat()
        return refGain to userGain
    }

    fun presetToAlpha(preset: CompareMixPreset): Float = when (preset) {
        CompareMixPreset.REF_ONLY -> 0.0f
        CompareMixPreset.BALANCED -> 0.5f
        CompareMixPreset.USER_ONLY -> 1.0f
    }

    fun computeMix(
        preset: CompareMixPreset,
        lrSplit: Boolean,
        refRmsDbfs: Float = Float.NaN,
        userRmsDbfs: Float = Float.NaN,
        instWeight: Float = DEFAULT_INST_WEIGHT,
    ): CompareMixGains {
        val alpha = presetToAlpha(preset)
        val (baseRef, baseUser) = computeEqualPowerGains(alpha)
        val rmsMatchGainDb = computeRmsMatchGainDb(refRmsDbfs, userRmsDbfs)
        val linearMatch = 10.0.pow(rmsMatchGainDb.toDouble() / 20.0).toFloat()
        val safeInst = if (instWeight.isFinite()) instWeight.coerceIn(MIN_WEIGHT, MAX_WEIGHT) else DEFAULT_INST_WEIGHT
        return CompareMixGains(
            refWeight = baseRef.coerceIn(MIN_WEIGHT, MAX_WEIGHT),
            userWeight = (baseUser * linearMatch).coerceIn(MIN_WEIGHT, MAX_WEIGHT),
            instWeight = safeInst,
            lrSplit = lrSplit,
            rmsMatchGainDb = rmsMatchGainDb,
        )
    }
}
