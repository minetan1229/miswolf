package com.miswolf.app.ui.canvas

import com.miswolf.app.karaoke.KaraokeGuideTrack
import kotlin.math.abs

/**
 * Pure-Kotlin zero-allocation frame ring buffer, median smoother, and RLE span engine
 * for Sing Canvas per DD-6 §4.
 */
class SingCanvasFrameState {
    // Pre-allocated JNI poll arrays (DD-1 §4.3)
    val jniMediaFrame: LongArray = LongArray(2)
    val jniPitch: FloatArray = FloatArray(7)

    // Pre-allocated SoA ring buffer (100fps time slots)
    val timesMs: LongArray = LongArray(RING_CAPACITY)
    val midiValues: FloatArray = FloatArray(RING_CAPACITY)
    val flags: ByteArray = ByteArray(RING_CAPACITY)

    // Pre-allocated 250ms moving median scratch array (25 frames at 100fps)
    val medianScratch: FloatArray = FloatArray(MEDIAN_WINDOW_FRAMES)

    // Pre-allocated RLE spans: triplets of (startMs: Int, endMs: Int, matchedFlag: Int)
    val rleSpans: IntArray = IntArray(MAX_RLE_SPANS * 3)

    // Pre-allocated guide note SoA arrays for zero-allocation Draw-phase rendering
    val guideStartMs: LongArray = LongArray(MAX_VISIBLE_GUIDE_NOTES)
    val guideEndMs: LongArray = LongArray(MAX_VISIBLE_GUIDE_NOTES)
    val guideMidi: FloatArray = FloatArray(MAX_VISIBLE_GUIDE_NOTES)
    var guideNoteCount: Int = 0
        private set
    var currentPageStartMs: Long = 0L
        private set
    var currentPageEndMs: Long = 0L
        private set
    val breathCueScratch: LongArray = LongArray(2)

    @Volatile
    var activeGuideTrack: KaraokeGuideTrack? = null
        private set

    @Volatile
    var stateVersion: Long = 0L
        private set

    // UI/Draw-thread-only cache for O(1) syncGuideWindow fast path
    private var syncedTrack: KaraokeGuideTrack? = null
    private var syncedPageIndex: Int = -1

    var headIndex: Int = 0
        private set
    var frameCount: Int = 0
        private set
    var lastDspFrameSeq: Long = Long.MIN_VALUE
        private set
    private var hasReceivedFrame: Boolean = false
    var rleSpanCount: Int = 0
        private set
    var latestDisplayFrame: Long = 0L
        private set
    var latestMedianMidi: Float = Float.NaN
        private set
    var latestMatched: Boolean = false
        private set

    fun setGuideTrack(track: KaraokeGuideTrack?) {
        activeGuideTrack = track
        stateVersion += 1L
    }

    /**
     * Zero-allocation sync of the active page's guide notes into [guideStartMs],
     * [guideEndMs], and [guideMidi] for Draw-phase rendering.
     */
    fun syncGuideWindow(currentMs: Long) {
        val track = activeGuideTrack
        if (track == null || track.pages.isEmpty()) {
            guideNoteCount = 0
            currentPageStartMs = 0L
            currentPageEndMs = 0L
            syncedTrack = null
            syncedPageIndex = -1
            return
        }
        if (track === syncedTrack && guideNoteCount > 0 && currentMs >= currentPageStartMs && currentMs < currentPageEndMs) {
            return
        }
        val pageIdx = track.findPageIndexAt(currentMs)
        val page = track.pages[pageIdx]
        val notes = page.notes
        val copyCount = minOf(notes.size, MAX_VISIBLE_GUIDE_NOTES)
        for (i in 0 until copyCount) {
            val n = notes[i]
            guideStartMs[i] = n.startMs
            guideEndMs[i] = n.endMs
            guideMidi[i] = n.medianMidi
        }
        guideNoteCount = copyCount
        currentPageStartMs = page.startMs
        currentPageEndMs = page.endMs
        syncedTrack = track
        syncedPageIndex = pageIdx
    }

    fun reset() {
        headIndex = 0
        frameCount = 0
        lastDspFrameSeq = Long.MIN_VALUE
        hasReceivedFrame = false
        rleSpanCount = 0
        latestDisplayFrame = 0L
        latestMedianMidi = Float.NaN
        latestMatched = false
        guideNoteCount = 0
        currentPageStartMs = 0L
        currentPageEndMs = 0L
        syncedTrack = null
        syncedPageIndex = -1
        breathCueScratch[0] = 0L
        breathCueScratch[1] = 0L
        stateVersion += 1L
    }

    /**
     * Ingests a real-time frame from JNI buffers.
     *
     * Returns `true` if the frame was accepted and appended; `false` if duplicate or out-of-order `dspFrameSeq`.
     */
    fun ingestRealtimeFrame(
        mediaFramePos: Long,
        dspFrameSeq: Long,
        smoothedF0Midi: Float,
        voiced: Boolean,
        latencyOffsetSamples: Long,
        guideMidi: Float,
        tuningOffsetCent: Float = 0.0f,
        octaveShift: Int = 0,
        clipping: Boolean = false,
        discontinuity: Boolean = false,
    ): Boolean {
        if (hasReceivedFrame && dspFrameSeq <= lastDspFrameSeq) {
            return false
        }
        hasReceivedFrame = true
        lastDspFrameSeq = dspFrameSeq

        val displayFrame = computeDisplayFrame(mediaFramePos, latencyOffsetSamples)
        latestDisplayFrame = displayFrame
        val timeMs = displayFrame / FRAMES_PER_MS

        var flagBits = 0
        if (voiced && smoothedF0Midi.isFinite()) {
            flagBits = flagBits or FLAG_VOICED.toInt()
        }
        if (clipping) {
            flagBits = flagBits or FLAG_CLIPPING.toInt()
        }
        if (discontinuity) {
            flagBits = flagBits or FLAG_DISCONTINUITY.toInt()
        }

        val writeIdx = headIndex
        timesMs[writeIdx] = timeMs
        midiValues[writeIdx] = if (smoothedF0Midi.isFinite()) smoothedF0Midi else 0.0f
        flags[writeIdx] = flagBits.toByte()

        headIndex = (headIndex + 1) % RING_CAPACITY
        if (frameCount < RING_CAPACITY) {
            frameCount++
        }

        val medianMidi = computeMovingMedian250ms(timeMs)
        latestMedianMidi = medianMidi

        val adjustedMedian = if (medianMidi.isFinite()) {
            medianMidi - tuningOffsetCent / 100.0f + octaveShift * 12.0f
        } else {
            Float.NaN
        }
        val adjustedGuide = if (guideMidi.isFinite()) {
            guideMidi - tuningOffsetCent / 100.0f
        } else {
            Float.NaN
        }
        val isMatched = if (adjustedMedian.isFinite() && adjustedGuide.isFinite()) {
            abs((adjustedMedian - adjustedGuide) * 100.0f) <= MATCH_THRESHOLD_CENT
        } else {
            false
        }
        if (isMatched) {
            flagBits = flagBits or FLAG_MATCHED.toInt()
        }
        if (voiced && medianMidi.isFinite() && guideMidi.isFinite() && adjustedMedian > adjustedGuide) {
            flagBits = flagBits or FLAG_PITCH_HIGH.toInt()
        }
        flags[writeIdx] = flagBits.toByte()
        latestMatched = isMatched

        appendOrMergeRleSpan(timeMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(), if (isMatched) 1 else 0)
        return true
    }

    /**
     * Computes 250ms moving median over valid voiced frames using in-place insertion sort
     * on [medianScratch]. Returns `Float.NaN` if fewer than 3 voiced frames exist in window.
     */
    private fun computeMovingMedian250ms(currentTimeMs: Long): Float {
        val windowStartMs = currentTimeMs - MEDIAN_WINDOW_MS
        var sampleCount = 0
        val available = frameCount
        var idx = headIndex - 1
        if (idx < 0) idx += RING_CAPACITY

        var scanned = 0
        while (scanned < available && scanned < MAX_MEDIAN_SCAN_FRAMES && sampleCount < MEDIAN_WINDOW_FRAMES) {
            val t = timesMs[idx]
            if (t < windowStartMs) break
            val isVoiced = (flags[idx].toInt() and FLAG_VOICED.toInt()) != 0
            val midi = midiValues[idx]
            if (isVoiced && midi.isFinite()) {
                medianScratch[sampleCount++] = midi
            }
            idx--
            if (idx < 0) idx += RING_CAPACITY
            scanned++
        }

        if (sampleCount < MIN_VOICED_FOR_MEDIAN) {
            return Float.NaN
        }

        // In-place insertion sort (zero allocation)
        for (i in 1 until sampleCount) {
            val key = medianScratch[i]
            var j = i - 1
            while (j >= 0 && medianScratch[j] > key) {
                medianScratch[j + 1] = medianScratch[j]
                j--
            }
            medianScratch[j + 1] = key
        }

        val mid = sampleCount / 2
        return if (sampleCount % 2 == 1) {
            medianScratch[mid]
        } else {
            (medianScratch[mid - 1] + medianScratch[mid]) * 0.5f
        }
    }

    private fun appendOrMergeRleSpan(timeMs: Int, matchedFlag: Int) {
        val endMs = (timeMs.toLong() + FRAME_STEP_MS).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (rleSpanCount == 0) {
            rleSpans[0] = timeMs
            rleSpans[1] = endMs
            rleSpans[2] = matchedFlag
            rleSpanCount = 1
            return
        }

        val lastIdx = (rleSpanCount - 1) * 3
        val lastEnd = rleSpans[lastIdx + 1]
        val lastFlag = rleSpans[lastIdx + 2]

        if (lastFlag == matchedFlag) {
            rleSpans[lastIdx + 1] = maxOf(lastEnd, endMs)
            return
        }

        if (rleSpanCount >= MAX_RLE_SPANS) {
            // Clamp guard: safely merge into tail span rather than overflowing.
            rleSpans[lastIdx + 1] = maxOf(lastEnd, endMs)
            return
        }

        val newIdx = rleSpanCount * 3
        rleSpans[newIdx] = timeMs
        rleSpans[newIdx + 1] = endMs
        rleSpans[newIdx + 2] = matchedFlag
        rleSpanCount++
    }

    companion object {
        const val RING_CAPACITY: Int = 1024
        const val MEDIAN_WINDOW_FRAMES: Int = 25
        const val MAX_MEDIAN_SCAN_FRAMES: Int = 50
        const val MEDIAN_WINDOW_MS: Long = 250L
        const val MIN_VOICED_FOR_MEDIAN: Int = 3
        const val MAX_RLE_SPANS: Int = 400
        const val MAX_VISIBLE_GUIDE_NOTES: Int = 128
        const val DSP_DELAY_COMPENSATION_SAMPLES: Long = 1504L
        const val MATCH_THRESHOLD_CENT: Float = 35.0f
        const val FRAMES_PER_MS: Long = 48L
        const val FRAME_STEP_MS: Int = 10

        const val FLAG_VOICED: Byte = 1
        const val FLAG_MATCHED: Byte = 2
        const val FLAG_PITCH_HIGH: Byte = 4
        const val FLAG_CLIPPING: Byte = 8
        const val FLAG_DISCONTINUITY: Byte = 16

        /**
         * Canonical latency-compensated display frame per DD-6 §4.1 / DD-3 §3,
         * overflow-safe.
         */
        fun computeDisplayFrame(mediaFramePos: Long, latencyOffsetSamples: Long): Long {
            if (mediaFramePos <= DSP_DELAY_COMPENSATION_SAMPLES) return 0L
            val lat = maxOf(0L, latencyOffsetSamples)
            val afterDelay = mediaFramePos - DSP_DELAY_COMPENSATION_SAMPLES
            return if (lat >= afterDelay) 0L else afterDelay - lat
        }

        /**
         * Computes breath cue progress in `[0f, 1f]` when `gapMs >= 500L` and
         * remaining time is within `0..1200` ms. Returns `-1.0f` when hidden (zero boxing).
         */
        fun computeBreathCueProgress(
            nextPhraseStartMs: Long,
            currentMs: Long,
            gapMs: Long,
        ): Float {
            if (gapMs < 500L) return -1.0f
            if (nextPhraseStartMs < currentMs) return -1.0f
            val remMs = nextPhraseStartMs - currentMs
            if (remMs > 1200L) return -1.0f
            val cueDur = gapMs.coerceIn(500L, 1200L)
            if (remMs > cueDur) return -1.0f
            return ((cueDur - remMs).toFloat() / cueDur.toFloat()).coerceIn(0.0f, 1.0f)
        }

        /**
         * Downsamples 100fps `rms_dbfs` into [width] bucket max peaks normalized from
         * `[-60f, 0f]` dBFS to `[0f, 1f]`. Non-finite values map to `0.0f`.
         */
        fun computeWaveformPeaks(
            rmsDbfs: FloatArray,
            width: Int = RING_CAPACITY,
        ): FloatArray {
            if (width <= 0) return FloatArray(0)
            val peaks = FloatArray(width)
            if (rmsDbfs.isEmpty()) return peaks

            val total = rmsDbfs.size
            for (x in 0 until width) {
                val start = ((x.toLong() * total) / width).toInt()
                val end = (((x + 1L) * total) / width).toInt().coerceAtLeast(start + 1).coerceAtMost(total)
                var maxNorm = 0.0f
                for (i in start until end) {
                    val v = rmsDbfs[i]
                    if (!v.isFinite()) continue
                    val clamped = v.coerceIn(-60.0f, 0.0f)
                    val norm = (clamped + 60.0f) / 60.0f
                    if (norm > maxNorm) {
                        maxNorm = norm
                    }
                }
                peaks[x] = maxNorm
            }
            return peaks
        }
    }
}
