package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.ExtractedFeaturesDto
import com.miswolf.domain.contracts.MwFrameFlags
import kotlin.math.ceil

class PhraseStatsScratch {
    val f0Hist = IntArray(F0_BINS)
    val rmsHist = IntArray(RMS_BINS)
    val mDiffHist = IntArray(MDIFF_BINS)
    val workFloats = FloatArray(MAX_WORK_FLOATS)
    val voicedPrefixSum = IntArray(MAX_WORK_FLOATS + 1)
    val medianWindow = FloatArray(MEDIAN_WINDOW_MAX)
    val rChunk = FloatArray(R_CHUNK_SIZE)
    val lagScores = DoubleArray(LAG_COUNT)
    val dotSums = DoubleArray(LAG_COUNT)
    val uVoicedBits = LongArray(VOICED_BITSET_WORDS)
    val rVoicedBits = LongArray(VOICED_BITSET_WORDS)

    val estimatedBytes: Int =
        (f0Hist.size + rmsHist.size + mDiffHist.size + workFloats.size + voicedPrefixSum.size + medianWindow.size + rChunk.size) * 4 +
            (lagScores.size + dotSums.size + uVoicedBits.size + rVoicedBits.size) * 8

    fun resetF0Hist() {
        f0Hist.fill(0)
    }

    fun resetRmsHist() {
        rmsHist.fill(0)
    }

    fun resetMDiffHist() {
        mDiffHist.fill(0)
    }

    fun addF0(midi: Float) {
        if (!midi.isFinite()) return
        val bin = kotlin.math.floor((midi.toDouble() - F0_MIN) * F0_BINS_PER_UNIT + 0.5).toInt().coerceIn(0, F0_BINS - 1)
        f0Hist[bin]++
    }

    fun f0Percentile(p: Double, count: Int): Double =
        histPercentile(f0Hist, F0_MIN, F0_BINS_PER_UNIT, p, count)

    fun addRms(rmsDbfs: Float) {
        if (!rmsDbfs.isFinite()) return
        val bin = kotlin.math.floor((rmsDbfs.toDouble() - RMS_MIN) * RMS_BINS_PER_UNIT + 0.5).toInt().coerceIn(0, RMS_BINS - 1)
        rmsHist[bin]++
    }

    fun rmsPercentile(p: Double, count: Int): Double =
        histPercentile(rmsHist, RMS_MIN, RMS_BINS_PER_UNIT, p, count)

    fun addMDiff(diffSt: Float) {
        if (!diffSt.isFinite()) return
        val bin = kotlin.math.floor((diffSt.toDouble() - MDIFF_MIN) * MDIFF_BINS_PER_UNIT + 0.5).toInt().coerceIn(0, MDIFF_BINS - 1)
        mDiffHist[bin]++
    }

    fun mDiffMedian(count: Int): Double =
        histPercentile(mDiffHist, MDIFF_MIN, MDIFF_BINS_PER_UNIT, 0.5, count)

    fun computeVoicedRmsMedianDbfs(user: ExtractedFeaturesDto): Float {
        val n = minOf(user.frameCount, user.frameFlags.size, MAX_WORK_FLOATS)
        if (n <= 0) return 0.0f
        resetRmsHist()
        val rmsBase = MwChannel.RMS_DBFS * user.frameCount
        val soa = user.soaFeatures
        if (rmsBase + n > soa.size) return 0.0f
        val flags = user.frameFlags
        val validMask = MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_CLIPPED or MwFrameFlags.FLAG_DISCONTINUITY
        var count = 0
        for (i in 0 until n) {
            if ((flags[i].toInt() and validMask) == MwFrameFlags.FLAG_VOICED) {
                val v = soa[rmsBase + i]
                if (v.isFinite()) {
                    addRms(v)
                    count++
                }
            }
        }
        return if (count == 0) 0.0f else rmsPercentile(0.5, count).toFloat()
    }

    fun quickSelectMedian(count: Int): Float {
        if (count <= 0) return 0.0f
        if (count == 1) return if (workFloats[0].isFinite()) workFloats[0] else 0.0f
        val safeCount = minOf(count, workFloats.size)
        val mid = safeCount ushr 1
        val upper = quickSelectInPlace(mid, safeCount)
        if ((safeCount and 1) != 0) {
            return if (upper.isFinite()) upper else 0.0f
        }
        // After partitioning around mid, workFloats[0 until mid] contains all elements <= upper.
        var lower = workFloats[0]
        for (i in 1 until mid) {
            val v = workFloats[i]
            if (v > lower) lower = v
        }
        val med = lower + (upper - lower) * 0.5f
        return if (med.isFinite()) med else 0.0f
    }

    private fun quickSelectInPlace(targetIdx: Int, count: Int): Float {
        var left = 0
        var right = count - 1
        val arr = workFloats
        var iter = 0
        while (left < right) {
            if (iter++ >= INTROSELECT_MAX_ITER) {
                heapSortRange(arr, left, right)
                return arr[targetIdx]
            }
            val mid = (left + right) ushr 1
            val pivot = medianOfThree(arr[left], arr[mid], arr[right])
            var i = left
            var j = right
            while (true) {
                while (arr[i] < pivot) i++
                while (arr[j] > pivot) j--
                if (i >= j) break
                val tmp = arr[i]
                arr[i] = arr[j]
                arr[j] = tmp
                i++
                j--
            }
            if (targetIdx <= j) {
                right = j
            } else {
                left = j + 1
            }
        }
        return arr[targetIdx]
    }

    private fun heapSortRange(arr: FloatArray, left: Int, right: Int) {
        val len = right - left + 1
        if (len <= 1) return
        for (i in (len ushr 1) - 1 downTo 0) {
            siftDown(arr, left, i, len)
        }
        for (end in len - 1 downTo 1) {
            val tmp = arr[left]
            arr[left] = arr[left + end]
            arr[left + end] = tmp
            siftDown(arr, left, 0, end)
        }
    }

    private fun siftDown(arr: FloatArray, offset: Int, startIdx: Int, size: Int) {
        var root = startIdx
        while (true) {
            val child = (root shl 1) + 1
            if (child >= size) break
            var swapIdx = root
            if (arr[offset + swapIdx] < arr[offset + child]) {
                swapIdx = child
            }
            val rightChild = child + 1
            if (rightChild < size && arr[offset + swapIdx] < arr[offset + rightChild]) {
                swapIdx = rightChild
            }
            if (swapIdx == root) break
            val tmp = arr[offset + root]
            arr[offset + root] = arr[offset + swapIdx]
            arr[offset + swapIdx] = tmp
            root = swapIdx
        }
    }

    private fun medianOfThree(a: Float, b: Float, c: Float): Float {
        return when {
            (a <= b && b <= c) || (c <= b && b <= a) -> b
            (b <= a && a <= c) || (c <= a && a <= b) -> a
            else -> c
        }
    }

    fun insertionSortWindow(len: Int): Float {
        if (len <= 0) return 0.0f
        val arr = medianWindow
        for (i in 1 until len) {
            val key = arr[i]
            var j = i - 1
            while (j >= 0 && arr[j] > key) {
                arr[j + 1] = arr[j]
                j--
            }
            arr[j + 1] = key
        }
        val mid = len ushr 1
        val res = if ((len and 1) != 0) arr[mid] else arr[mid - 1] + (arr[mid] - arr[mid - 1]) * 0.5f
        return if (res.isFinite()) res else 0.0f
    }

    private fun histPercentile(
        hist: IntArray,
        minVal: Double,
        binsPerUnit: Double,
        p: Double,
        count: Int,
    ): Double {
        if (count <= 0) return 0.0
        val clampedP = p.coerceIn(0.0, 1.0)
        val rawRank = clampedP * count
        val targetRank = if (rawRank <= 1.0) 1 else ceil(rawRank).toInt().coerceAtMost(count)
        var acc = 0
        for (bin in hist.indices) {
            acc += hist[bin]
            if (acc >= targetRank) {
                val value = minVal + bin / binsPerUnit
                return if (value.isFinite()) value else 0.0
            }
        }
        return minVal + (hist.size - 1) / binsPerUnit
    }

    companion object {
        const val F0_BINS = 1440
        const val F0_MIN = 36.0
        const val F0_BINS_PER_UNIT = 24.0

        const val RMS_BINS = 1200
        const val RMS_MIN = -120.0
        const val RMS_BINS_PER_UNIT = 10.0

        const val MDIFF_BINS = 720
        const val MDIFF_MIN = -36.0
        const val MDIFF_BINS_PER_UNIT = 10.0

        const val MAX_WORK_FLOATS = 60_000
        const val MEDIAN_WINDOW_MAX = 25
        const val R_CHUNK_SIZE = 512
        const val LAG_COUNT = 51
        const val VOICED_BITSET_WORDS = (MAX_WORK_FLOATS + 63) / 64
        private const val INTROSELECT_MAX_ITER = 48
    }
}
