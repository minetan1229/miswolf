package com.miswolf.separation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class TukeyOlaReconstructionTest {

    private val chunkSamples = 1024
    private val overlapSamples = 256
    private val hopSamples = chunkSamples - overlapSamples
    private val sampleRate = 44_100.0

    private fun extractPlanarChunk(
        left: FloatArray,
        right: FloatArray,
        chunkStart: Int,
        c: Int,
    ): FloatArray {
        val planar = FloatArray(c * 2)
        for (n in 0 until c) {
            val idx = chunkStart + n
            if (idx < left.size) {
                planar[n] = left[idx]
                planar[c + n] = right[idx]
            }
        }
        return planar
    }

    private fun reconstructFull(
        left: FloatArray,
        right: FloatArray,
        c: Int = chunkSamples,
        o: Int = overlapSamples,
    ): Pair<FloatArray, Int> {
        val nTotal = left.size.toLong()
        val hop = TukeyOlaMath.computeHop(c, o)
        val totalChunks = TukeyOlaMath.computeTotalChunks(nTotal, c, o)
        val processor = TukeyOlaProcessor(c, o, stemCount = 1)
        val out = FloatArray(left.size * 2)
        val chunkOut = FloatArray(c * 2)
        var cursor = 0

        for (chunkIdx in 0 until totalChunks) {
            val start = TukeyOlaMath.computeChunkStartFrame(chunkIdx, hop).toInt()
            val planar0 = extractPlanarChunk(left, right, start, c)
            val committed = processor.processPlanarChunkToInterleaved(
                chunkIdx = chunkIdx,
                totalChunks = totalChunks,
                totalFrames = nTotal,
                planarStem = planar0,
                outInterleaved = chunkOut,
                stemIndex = 0,
            )
            System.arraycopy(chunkOut, 0, out, cursor * 2, committed * 2)
            cursor += committed
        }
        return out to cursor
    }

    private fun maxAbsError(
        expectedL: FloatArray,
        expectedR: FloatArray,
        actualInterleaved: FloatArray,
    ): Float {
        var maxErr = 0.0f
        for (i in expectedL.indices) {
            val errL = abs(expectedL[i] - actualInterleaved[i * 2])
            val errR = abs(expectedR[i] - actualInterleaved[i * 2 + 1])
            if (errL > maxErr) maxErr = errL
            if (errR > maxErr) maxErr = errR
        }
        return maxErr
    }

    @Test
    fun constantStereoSignalReconstructsWithColaAccuracy() {
        val n = 3500
        val left = FloatArray(n) { 1.0f }
        val right = FloatArray(n) { 1.0f }

        val (actual, totalFrames) = reconstructFull(left, right)
        assertEquals(n, totalFrames)
        val err = maxAbsError(left, right, actual)
        assertTrue("Expected maxAbsError < 1e-6f, got $err", err < 1e-6f)
    }

    @Test
    fun stereoSineWaveReconstructsWithColaAccuracy() {
        val n = 3500
        val left = FloatArray(n) { i -> sin(2.0 * PI * 440.0 * i / sampleRate).toFloat() }
        val right = FloatArray(n) { i -> sin(2.0 * PI * 660.0 * i / sampleRate).toFloat() }

        val (actual, totalFrames) = reconstructFull(left, right)
        assertEquals(n, totalFrames)
        val err = maxAbsError(left, right, actual)
        assertTrue("Expected maxAbsError < 1e-6f, got $err", err < 1e-6f)
    }

    @Test
    fun boundaryLengthsOneFrameExactChunkAndHalfOverlapReconstructAccurately() {
        // N == 1
        val (out1, frames1) = reconstructFull(floatArrayOf(0.75f), floatArrayOf(-0.25f))
        assertEquals(1, frames1)
        assertEquals(0.75f, out1[0], 0.0f)
        assertEquals(-0.25f, out1[1], 0.0f)

        // N == C (exact 1 chunk)
        val leftC = FloatArray(chunkSamples) { i -> sin(2.0 * PI * 440.0 * i / sampleRate).toFloat() }
        val rightC = FloatArray(chunkSamples) { i -> sin(2.0 * PI * 660.0 * i / sampleRate).toFloat() }
        val (outC, framesC) = reconstructFull(leftC, rightC)
        assertEquals(chunkSamples, framesC)
        assertTrue(maxAbsError(leftC, rightC, outC) == 0.0f)

        // O == C / 2 (maximum legal 50% overlap)
        val nHalf = 2500
        val leftHalf = FloatArray(nHalf) { i -> sin(2.0 * PI * 440.0 * i / sampleRate).toFloat() }
        val rightHalf = FloatArray(nHalf) { i -> sin(2.0 * PI * 660.0 * i / sampleRate).toFloat() }
        val (outHalf, framesHalf) = reconstructFull(leftHalf, rightHalf, c = 1024, o = 512)
        assertEquals(nHalf, framesHalf)
        assertTrue(maxAbsError(leftHalf, rightHalf, outHalf) < 1e-6f)
    }

    @Test
    fun ultraShortSingleChunkUsesExactUnityWeightsAndLeavesTailZero() {
        val n = 512
        val left = FloatArray(n) { i -> sin(2.0 * PI * 440.0 * i / sampleRate).toFloat() }
        val right = FloatArray(n) { i -> sin(2.0 * PI * 660.0 * i / sampleRate).toFloat() }

        val totalChunks = TukeyOlaMath.computeTotalChunks(n.toLong(), chunkSamples, overlapSamples)
        assertEquals(1, totalChunks)

        val processor = TukeyOlaProcessor(chunkSamples, overlapSamples, stemCount = 1)
        val planar = extractPlanarChunk(left, right, 0, chunkSamples)
        val chunkOut = FloatArray(chunkSamples * 2)
        val committed = processor.processPlanarChunkToInterleaved(
            chunkIdx = 0,
            totalChunks = totalChunks,
            totalFrames = n.toLong(),
            planarStem = planar,
            outInterleaved = chunkOut,
            stemIndex = 0,
        )
        assertEquals(n, committed)
        for (i in 0 until n) {
            assertEquals("L mismatch at frame $i", left[i], chunkOut[i * 2], 0.0f)
            assertEquals("R mismatch at frame $i", right[i], chunkOut[i * 2 + 1], 0.0f)
        }

        val tailBytes = processor.exportTailLittleEndian(0)
        assertEquals(overlapSamples * 8, tailBytes.size)
        val buf = ByteBuffer.wrap(tailBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until overlapSamples * 2) {
            assertEquals("Expected tail[$i] to remain 0.0f", 0.0f, buf.getFloat(), 0.0f)
        }
    }

    @Test
    fun fractionalLengthCPlusOneReconstructsExactFrameCount() {
        val n = chunkSamples + 1
        val left = FloatArray(n) { i -> sin(2.0 * PI * 440.0 * i / sampleRate).toFloat() }
        val right = FloatArray(n) { i -> sin(2.0 * PI * 660.0 * i / sampleRate).toFloat() }

        val totalChunks = TukeyOlaMath.computeTotalChunks(n.toLong(), chunkSamples, overlapSamples)
        assertEquals(2, totalChunks)
        val finalCommit = TukeyOlaMath.computeCommitFrames(
            chunkIdx = 1,
            totalChunks = totalChunks,
            totalFrames = n.toLong(),
            chunkSamples = chunkSamples,
            overlapSamples = overlapSamples,
        )
        assertEquals(1 + overlapSamples, finalCommit)

        val (actual, totalFrames) = reconstructFull(left, right)
        assertEquals(n, totalFrames)
        val err = maxAbsError(left, right, actual)
        assertTrue("Expected maxAbsError < 1e-6f, got $err", err < 1e-6f)
    }

    @Test
    fun zeroTotalFramesAndOverflowAreRejectedWithIllegalArgumentException() {
        try {
            TukeyOlaMath.computeTotalChunks(0L, chunkSamples, overlapSamples)
            fail("Expected IllegalArgumentException for totalFrames == 0L")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        try {
            TukeyOlaMath.computeCommitFrames(0, 1, 0L, chunkSamples, overlapSamples)
            fail("Expected IllegalArgumentException for totalFrames == 0L")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        try {
            TukeyOlaMath.computeTotalChunks(Long.MAX_VALUE, chunkSamples, overlapSamples)
            fail("Expected IllegalArgumentException for Long.MAX_VALUE overflow")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun importTailRejectsNonFiniteValuesWithoutCorruptingState() {
        val processor = TukeyOlaProcessor(chunkSamples, overlapSamples, stemCount = 1)
        val corruptBytes = ByteArray(overlapSamples * 8)
        val buf = ByteBuffer.wrap(corruptBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.putFloat(0.25f)
        buf.putFloat(Float.NaN)

        try {
            processor.importTailLittleEndian(0, corruptBytes)
            fail("Expected IllegalArgumentException for NaN in OLA tail")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        val untouched = ByteBuffer.wrap(processor.exportTailLittleEndian(0)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0.0f, untouched.getFloat(), 0.0f)
    }

    @Test
    fun checkpointPauseResumeMatchesUninterruptedSingleStem() {
        verifyPauseResumeMatchesUninterrupted(stemCount = 1)
    }

    @Test
    fun checkpointPauseResumeMatchesUninterruptedTwoStemHtdemucs() {
        verifyPauseResumeMatchesUninterrupted(stemCount = 2)
    }

    private fun verifyPauseResumeMatchesUninterrupted(stemCount: Int) {
        val n = 3500
        val stemsL = Array(stemCount) { s ->
            FloatArray(n) { i ->
                sin(2.0 * PI * (440.0 + s * 110.0) * i / sampleRate).toFloat()
            }
        }
        val stemsR = Array(stemCount) { s ->
            FloatArray(n) { i ->
                sin(2.0 * PI * (660.0 + s * 110.0) * i / sampleRate).toFloat()
            }
        }
        val totalChunks = TukeyOlaMath.computeTotalChunks(n.toLong(), chunkSamples, overlapSamples)
        assertTrue("Need multiple chunks for pause/resume test", totalChunks > 2)

        // Uninterrupted run
        val fullProc = TukeyOlaProcessor(chunkSamples, overlapSamples, stemCount)
        val fullOut = Array(stemCount) { FloatArray(n * 2) }
        val tmp = FloatArray(chunkSamples * 2)
        var fullCursor = 0
        for (chunkIdx in 0 until totalChunks) {
            val start = TukeyOlaMath.computeChunkStartFrame(chunkIdx, hopSamples).toInt()
            var committed = 0
            for (s in 0 until stemCount) {
                val planar = extractPlanarChunk(stemsL[s], stemsR[s], start, chunkSamples)
                committed = fullProc.processPlanarChunkToInterleaved(
                    chunkIdx = chunkIdx,
                    totalChunks = totalChunks,
                    totalFrames = n.toLong(),
                    planarStem = planar,
                    outInterleaved = tmp,
                    stemIndex = s,
                )
                System.arraycopy(tmp, 0, fullOut[s], fullCursor * 2, committed * 2)
            }
            fullCursor += committed
        }
        assertEquals(n, fullCursor)

        // Pause after chunk 1, export tail(s), resume on fresh processor
        val firstProc = TukeyOlaProcessor(chunkSamples, overlapSamples, stemCount)
        val resumedOut = Array(stemCount) { FloatArray(n * 2) }
        var resumedCursor = 0
        for (chunkIdx in 0..1) {
            val start = TukeyOlaMath.computeChunkStartFrame(chunkIdx, hopSamples).toInt()
            var committed = 0
            for (s in 0 until stemCount) {
                val planar = extractPlanarChunk(stemsL[s], stemsR[s], start, chunkSamples)
                committed = firstProc.processPlanarChunkToInterleaved(
                    chunkIdx = chunkIdx,
                    totalChunks = totalChunks,
                    totalFrames = n.toLong(),
                    planarStem = planar,
                    outInterleaved = tmp,
                    stemIndex = s,
                )
                System.arraycopy(tmp, 0, resumedOut[s], resumedCursor * 2, committed * 2)
            }
            resumedCursor += committed
        }
        val exportedTails = Array(stemCount) { s -> firstProc.exportTailLittleEndian(s) }

        val resumedProc = TukeyOlaProcessor(chunkSamples, overlapSamples, stemCount)
        for (s in 0 until stemCount) {
            resumedProc.importTailLittleEndian(s, exportedTails[s])
        }
        for (chunkIdx in 2 until totalChunks) {
            val start = TukeyOlaMath.computeChunkStartFrame(chunkIdx, hopSamples).toInt()
            var committed = 0
            for (s in 0 until stemCount) {
                val planar = extractPlanarChunk(stemsL[s], stemsR[s], start, chunkSamples)
                committed = resumedProc.processPlanarChunkToInterleaved(
                    chunkIdx = chunkIdx,
                    totalChunks = totalChunks,
                    totalFrames = n.toLong(),
                    planarStem = planar,
                    outInterleaved = tmp,
                    stemIndex = s,
                )
                System.arraycopy(tmp, 0, resumedOut[s], resumedCursor * 2, committed * 2)
            }
            resumedCursor += committed
        }
        assertEquals(n, resumedCursor)

        for (s in 0 until stemCount) {
            var maxDiff = 0.0f
            for (i in fullOut[s].indices) {
                val diff = abs(fullOut[s][i] - resumedOut[s][i])
                if (diff > maxDiff) maxDiff = diff
            }
            assertTrue(
                "Stem $s pause/resume maxDiff $maxDiff >= 1e-6f",
                maxDiff < 1e-6f,
            )
            val errVsInput = maxAbsError(stemsL[s], stemsR[s], resumedOut[s])
            assertTrue(
                "Stem $s reconstruction maxAbsError $errVsInput >= 1e-6f",
                errVsInput < 1e-6f,
            )
        }
    }

    @Test
    fun onlineStereoCorrelationIsStableWithDcBiasAndRejectsNaN() {
        val empty = OnlineStereoCorrelation()
        assertEquals(0.0, empty.correlation(), 0.0)

        val silence = OnlineStereoCorrelation()
        silence.addInterleaved(FloatArray(128), 64)
        assertEquals(0.0, silence.correlation(), 0.0)

        val identical = OnlineStereoCorrelation()
        val sameBuf = FloatArray(1024 * 2)
        for (i in 0 until 1024) {
            val v = sin(2.0 * PI * 440.0 * i / sampleRate).toFloat()
            sameBuf[i * 2] = v
            sameBuf[i * 2 + 1] = v
        }
        identical.addInterleaved(sameBuf, 1024)
        assertEquals(1.0, identical.correlation(), 1e-9)

        val inverted = OnlineStereoCorrelation()
        val invBuf = FloatArray(1024 * 2)
        for (i in 0 until 1024) {
            val v = sin(2.0 * PI * 440.0 * i / sampleRate).toFloat()
            invBuf[i * 2] = v
            invBuf[i * 2 + 1] = -v
        }
        inverted.addInterleaved(invBuf, 1024)
        assertEquals(-1.0, inverted.correlation(), 1e-9)

        // Large DC bias + tiny AC signal (Welford avoids catastrophic cancellation)
        val dcBiased = OnlineStereoCorrelation()
        val dcBuf = FloatArray(1024 * 2)
        for (i in 0 until 1024) {
            val ac = 1e-3f * sin(2.0 * PI * 440.0 * i / sampleRate).toFloat()
            dcBuf[i * 2] = 1000.0f + ac
            dcBuf[i * 2 + 1] = 1000.0f + ac
        }
        dcBiased.addInterleaved(dcBuf, 1024)
        assertEquals(1.0, dcBiased.correlation(), 1e-6)

        // Rejects NaN sample
        try {
            dcBiased.addInterleaved(floatArrayOf(Float.NaN, 0.0f), 1)
            fail("Expected IllegalArgumentException for NaN sample")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }
}
