package com.miswolf.separation

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

object TukeyOlaMath {
    const val MAX_CHUNK_SAMPLES = ModelManifestValidator.MAX_CHUNK_SAMPLES

    fun computeHop(chunkSamples: Int, overlapSamples: Int): Int {
        require(chunkSamples in 1..MAX_CHUNK_SAMPLES) {
            "chunkSamples must be in [1, $MAX_CHUNK_SAMPLES]: $chunkSamples"
        }
        require(overlapSamples > 0 && overlapSamples <= chunkSamples / 2) {
            "overlapSamples must be in (0, chunkSamples / 2]: $overlapSamples (chunkSamples=$chunkSamples)"
        }
        return chunkSamples - overlapSamples
    }

    fun computeTotalChunks(
        totalFrames: Long,
        chunkSamples: Int,
        overlapSamples: Int,
    ): Int {
        val hop = computeHop(chunkSamples, overlapSamples)
        require(totalFrames > 0L) { "totalFrames must be positive: $totalFrames" }
        val chunkLong = chunkSamples.toLong()
        if (totalFrames <= chunkLong) {
            return 1
        }
        val remaining = totalFrames - chunkLong
        // Overflow-safe ceil(remaining / hop) since remaining >= 1L
        val extraChunks = (remaining - 1L) / hop.toLong() + 1L
        require(extraChunks <= Int.MAX_VALUE.toLong() - 1L) {
            "totalFrames $totalFrames exceeds maximum addressable chunk count"
        }
        return 1 + extraChunks.toInt()
    }

    fun computeChunkStartFrame(chunkIdx: Int, hop: Int): Long {
        require(chunkIdx >= 0) { "chunkIdx must be non-negative: $chunkIdx" }
        require(hop > 0) { "hop must be positive: $hop" }
        return chunkIdx.toLong() * hop.toLong()
    }

    fun computeCommitFrames(
        chunkIdx: Int,
        totalChunks: Int,
        totalFrames: Long,
        chunkSamples: Int,
        overlapSamples: Int,
    ): Int {
        val hop = computeHop(chunkSamples, overlapSamples)
        require(totalFrames > 0L) { "totalFrames must be positive: $totalFrames" }
        require(totalChunks > 0) { "totalChunks must be positive: $totalChunks" }
        require(chunkIdx in 0 until totalChunks) {
            "chunkIdx $chunkIdx out of bounds for totalChunks $totalChunks"
        }
        return if (chunkIdx < totalChunks - 1) {
            hop
        } else {
            val chunkStart = computeChunkStartFrame(chunkIdx, hop)
            val remaining = totalFrames - chunkStart
            require(remaining in 1L..chunkSamples.toLong()) {
                "Invalid final chunk commit frames: $remaining (chunkStart=$chunkStart, totalFrames=$totalFrames)"
            }
            remaining.toInt()
        }
    }
}

class TukeyOlaProcessor(
    val chunkSamples: Int,
    val overlapSamples: Int,
    val stemCount: Int = 1,
) {
    val hopSamples: Int = TukeyOlaMath.computeHop(chunkSamples, overlapSamples)

    // Store fadeIn only; fadeOut[i] == 1.0f - fadeIn[i] guarantees exact COLA unity sum and halves LUT RAM.
    private val fadeIn: FloatArray
    private val olaTails: Array<FloatArray>

    init {
        require(stemCount > 0) { "stemCount must be positive: $stemCount" }
        val oDouble = overlapSamples.toDouble()
        fadeIn = FloatArray(overlapSamples) { n ->
            (0.5 * (1.0 - cos(PI * n.toDouble() / oDouble))).toFloat()
        }
        olaTails = Array(stemCount) { FloatArray(overlapSamples * 2) }
    }

    fun reset() {
        for (tail in olaTails) {
            tail.fill(0.0f)
        }
    }

    fun processPlanarChunkToInterleaved(
        chunkIdx: Int,
        totalChunks: Int,
        totalFrames: Long,
        planarStem: FloatArray,
        outInterleaved: FloatArray,
        stemIndex: Int = 0,
    ): Int {
        require(stemIndex in 0 until stemCount) {
            "stemIndex $stemIndex out of bounds for stemCount $stemCount"
        }
        val expectedPlanarSize = chunkSamples * 2
        require(planarStem.size >= expectedPlanarSize) {
            "planarStem too small: ${planarStem.size} < $expectedPlanarSize"
        }
        val commitFrames = TukeyOlaMath.computeCommitFrames(
            chunkIdx = chunkIdx,
            totalChunks = totalChunks,
            totalFrames = totalFrames,
            chunkSamples = chunkSamples,
            overlapSamples = overlapSamples,
        )
        require(outInterleaved.size >= commitFrames * 2) {
            "outInterleaved too small: ${outInterleaved.size} < ${commitFrames * 2}"
        }

        // Independent 2-condition boundary rule (never else-if).
        // When totalChunks == 1, neither fade-in nor fade-out is applied and no tail is written.
        val applyFadeIn = (chunkIdx > 0)
        val applyFadeOut = (chunkIdx < totalChunks - 1)
        val tail = olaTails[stemIndex]

        // When applyFadeOut is true, commitFrames == hopSamples so n never reaches [hopSamples, chunkSamples).
        for (n in 0 until commitFrames) {
            var left: Float
            var right: Float
            if (applyFadeIn && n < overlapSamples) {
                val w = fadeIn[n]
                val tailIdx = n * 2
                left = planarStem[n] * w + tail[tailIdx]
                right = planarStem[chunkSamples + n] * w + tail[tailIdx + 1]
            } else {
                left = planarStem[n]
                right = planarStem[chunkSamples + n]
            }

            val outIdx = n * 2
            outInterleaved[outIdx] = left
            outInterleaved[outIdx + 1] = right
        }

        if (applyFadeOut) {
            for (i in 0 until overlapSamples) {
                val n = hopSamples + i
                val w = 1.0f - fadeIn[i]
                val tailIdx = i * 2
                tail[tailIdx] = planarStem[n] * w
                tail[tailIdx + 1] = planarStem[chunkSamples + n] * w
            }
        }

        return commitFrames
    }

    fun exportTailLittleEndian(stemIndex: Int): ByteArray {
        require(stemIndex in 0 until stemCount) {
            "stemIndex $stemIndex out of bounds for stemCount $stemCount"
        }
        val tail = olaTails[stemIndex]
        val bytes = ByteArray(overlapSamples * 8)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until overlapSamples * 2) {
            buffer.putFloat(tail[i])
        }
        return bytes
    }

    fun importTailLittleEndian(stemIndex: Int, bytes: ByteArray) {
        require(stemIndex in 0 until stemCount) {
            "stemIndex $stemIndex out of bounds for stemCount $stemCount"
        }
        val expectedBytes = overlapSamples * 8
        require(bytes.size == expectedBytes) {
            "Invalid tail byte size: ${bytes.size}, expected $expectedBytes"
        }
        val floatCount = overlapSamples * 2
        val validateBuf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until floatCount) {
            val v = validateBuf.getFloat()
            require(v.isFinite()) { "Non-finite float in OLA tail at index $i: $v" }
        }
        val tail = olaTails[stemIndex]
        val loadBuf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until floatCount) {
            tail[i] = loadBuf.getFloat()
        }
    }
}

/**
 * Numerically stable 1-pass Welford online Pearson correlation estimator for stereo PCM.
 * Avoids catastrophic cancellation on long tracks (up to 26.46M frames) and DC-biased signals.
 */
class OnlineStereoCorrelation {
    private var meanL: Double = 0.0
    private var meanR: Double = 0.0
    private var m2L: Double = 0.0
    private var m2R: Double = 0.0
    private var coMoment: Double = 0.0
    var count: Long = 0L
        private set

    fun addInterleaved(interleaved: FloatArray, frameCount: Int) {
        require(frameCount >= 0) { "frameCount must be non-negative: $frameCount" }
        require(frameCount <= Int.MAX_VALUE / 2 && interleaved.size >= frameCount * 2) {
            "interleaved buffer too small: ${interleaved.size} < ${frameCount.toLong() * 2L}"
        }
        for (i in 0 until frameCount) {
            val lf = interleaved[i * 2]
            val rf = interleaved[i * 2 + 1]
            require(lf.isFinite() && rf.isFinite()) {
                "Non-finite stereo sample at frame $i: L=$lf, R=$rf"
            }
            val l = lf.toDouble()
            val r = rf.toDouble()
            count += 1L
            val deltaL = l - meanL
            val deltaR = r - meanR
            meanL += deltaL / count.toDouble()
            meanR += deltaR / count.toDouble()
            val deltaL2 = l - meanL
            val deltaR2 = r - meanR
            m2L += deltaL * deltaL2
            m2R += deltaR * deltaR2
            coMoment += deltaL * deltaR2
        }
    }

    fun correlation(): Double {
        if (count < 2L) {
            return 0.0
        }
        if (m2L <= 0.0 || m2R <= 0.0) {
            return 0.0
        }
        val denom = sqrt(m2L * m2R)
        if (denom <= 0.0 || !denom.isFinite()) {
            return 0.0
        }
        val corr = coMoment / denom
        if (!corr.isFinite()) {
            return 0.0
        }
        return corr.coerceIn(-1.0, 1.0)
    }
}
