package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.ExtractedFeaturesDto
import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.PhraseBoundary
import kotlin.math.abs
import kotlin.math.sqrt

object CrossTrackAlignment {
    private const val HOP_SAMPLES_PER_FRAME = 480L
    private const val MIN_OCTAVE_FRAMES = 50
    private const val OCTAVE_MSE_RATIO = 0.85
    private const val MAX_LAG = 25
    private const val MIN_OVERLAP_VOICED = 15
    private const val MIN_DENOM = 1e-12
    private const val CANCELLATION_GUARD_RATIO = 1e-6
    private const val MIN_RHYTHM_PHRASE_FRAMES = 50
    private const val FRAME_MS = 10.0

    data class AlignedBounds(
        val phrases: List<PhraseBoundary>,
        val takeStartFrame: Int,
        val alignedLen: Int,
    )

    fun computeAlignedBounds(
        user: ExtractedFeaturesDto,
        reference: DiagnosisReferenceInput,
    ): AlignedBounds {
        val userLen = minOf(user.frameCount, user.frameFlags.size, PhraseStatsScratch.MAX_WORK_FLOATS)
            .coerceAtLeast(0)
        return when (reference) {
            is DiagnosisReferenceInput.Absent -> {
                val rawPhrases = user.phraseBoundaries
                val mapped = ArrayList<PhraseBoundary>(rawPhrases.size)
                for (i in rawPhrases.indices) {
                    val p = rawPhrases[i]
                    val s = p.startFrame.coerceIn(0, userLen)
                    val e = p.endFrame.coerceIn(0, userLen)
                    if (s < e) {
                        mapped.add(PhraseBoundary(s, e))
                    }
                }
                AlignedBounds(
                    phrases = mapped,
                    takeStartFrame = 0,
                    alignedLen = userLen,
                )
            }
            is DiagnosisReferenceInput.Present -> {
                val refLen = minOf(reference.features.frameCount, reference.features.frameFlags.size)
                    .coerceAtLeast(0)
                val takeStartFrame = (reference.takeStartMediaFrame / HOP_SAMPLES_PER_FRAME)
                    .coerceIn(0L, refLen.toLong())
                    .toInt()
                val alignedLen = minOf(userLen, maxOf(0, refLen - takeStartFrame))
                val windowEnd = takeStartFrame + alignedLen
                val rawPhrases = reference.features.phraseBoundaries
                val mapped = ArrayList<PhraseBoundary>(rawPhrases.size)
                for (i in rawPhrases.indices) {
                    val p = rawPhrases[i]
                    if (p.endFrame <= takeStartFrame || p.startFrame >= windowEnd) continue
                    val s = maxOf(0, p.startFrame - takeStartFrame)
                    val e = minOf(alignedLen, p.endFrame - takeStartFrame)
                    if (s < e) {
                        mapped.add(PhraseBoundary(s, e))
                    }
                }
                AlignedBounds(
                    phrases = mapped,
                    takeStartFrame = takeStartFrame,
                    alignedLen = alignedLen,
                )
            }
        }
    }

    fun align(
        user: ExtractedFeaturesDto,
        ref: DiagnosisReferenceInput.Present,
        alignedPhrases: List<PhraseBoundary>,
        takeStartFrame: Int,
        alignedLen: Int,
        scratch: PhraseStatsScratch,
    ): CrossTrackAlignmentResult {
        val refFeatures = ref.features
        val safeAlignedLen = minOf(
            alignedLen,
            PhraseStatsScratch.MAX_WORK_FLOATS,
            user.frameFlags.size,
            maxOf(0, refFeatures.frameFlags.size - takeStartFrame),
        ).coerceAtLeast(0)

        val octaveShift = computeOctaveShift(user, refFeatures, takeStartFrame, safeAlignedLen, scratch)

        if (safeAlignedLen < MIN_OVERLAP_VOICED) {
            return CrossTrackAlignmentResult(
                octaveShift = octaveShift,
                takeStartFrame = takeStartFrame,
                alignedLen = safeAlignedLen,
                globalRhythmLagMs = 0.0,
                rhythmErrorMeanMs = 0.0,
                rhythmAbsErrorMeanMs = 0.0,
                rhythmErrorSdMs = 0.0,
                rhythmLagSaturated = true,
                validRhythmPhrases = 0,
            )
        }

        val uFluxBase = MwChannel.SPECTRAL_FLUX * user.frameCount
        val rFluxBase = MwChannel.SPECTRAL_FLUX * refFeatures.frameCount
        val validMask = MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_DISCONTINUITY
        val uMasked = scratch.workFloats
        val uVoicedBits = scratch.uVoicedBits
        val rVoicedBits = scratch.rVoicedBits
        val wordCount = (safeAlignedLen + 63) ushr 6
        uVoicedBits.fill(0L, 0, wordCount)
        rVoicedBits.fill(0L, 0, wordCount)

        val uSoa = user.soaFeatures
        val rSoa = refFeatures.soaFeatures
        val uFlags = user.frameFlags
        val rFlags = refFeatures.frameFlags
        for (i in 0 until safeAlignedLen) {
            val wIdx = i ushr 6
            val bit = 1L shl (i and 63)
            if ((uFlags[i].toInt() and validMask) == MwFrameFlags.FLAG_VOICED) {
                uVoicedBits[wIdx] = uVoicedBits[wIdx] or bit
                val v = uSoa[uFluxBase + i]
                uMasked[i] = if (v.isFinite()) v else 0.0f
            } else {
                uMasked[i] = 0.0f
            }
            val ri = takeStartFrame + i
            if ((rFlags[ri].toInt() and validMask) == MwFrameFlags.FLAG_VOICED) {
                rVoicedBits[wIdx] = rVoicedBits[wIdx] or bit
            }
        }

        val globalLagMs = computeBestLagMs(
            uMasked = uMasked,
            rSoa = rSoa,
            rFlags = rFlags,
            rFluxBase = rFluxBase,
            takeStartFrame = takeStartFrame,
            uVoicedBits = uVoicedBits,
            rVoicedBits = rVoicedBits,
            start = 0,
            len = safeAlignedLen,
            lagScores = scratch.lagScores,
            dotSums = scratch.dotSums,
            rChunk = scratch.rChunk,
        )
        val globalSaturated = globalLagMs.isNaN()

        var validCount = 0
        var sumLag = 0.0
        var sumAbsLag = 0.0
        val phraseLags = DoubleArray(alignedPhrases.size)

        for (i in alignedPhrases.indices) {
            val p = alignedPhrases[i]
            val pStart = p.startFrame.coerceIn(0, safeAlignedLen)
            val pEnd = p.endFrame.coerceIn(pStart, safeAlignedLen)
            val pLen = pEnd - pStart
            if (pLen < MIN_RHYTHM_PHRASE_FRAMES) continue
            val lagMs = computeBestLagMs(
                uMasked = uMasked,
                rSoa = rSoa,
                rFlags = rFlags,
                rFluxBase = rFluxBase,
                takeStartFrame = takeStartFrame,
                uVoicedBits = uVoicedBits,
                rVoicedBits = rVoicedBits,
                start = pStart,
                len = pLen,
                lagScores = scratch.lagScores,
                dotSums = scratch.dotSums,
                rChunk = scratch.rChunk,
            )
            if (lagMs.isFinite()) {
                phraseLags[validCount++] = lagMs
                sumLag += lagMs
                sumAbsLag += abs(lagMs)
            }
        }

        if (validCount == 0) {
            return CrossTrackAlignmentResult(
                octaveShift = octaveShift,
                takeStartFrame = takeStartFrame,
                alignedLen = safeAlignedLen,
                globalRhythmLagMs = if (globalSaturated) 0.0 else globalLagMs,
                rhythmErrorMeanMs = 0.0,
                rhythmAbsErrorMeanMs = 0.0,
                rhythmErrorSdMs = 0.0,
                rhythmLagSaturated = true,
                validRhythmPhrases = 0,
            )
        }

        val mean = sumLag / validCount
        val absMean = sumAbsLag / validCount
        var sumSqDiff = 0.0
        for (i in 0 until validCount) {
            val d = phraseLags[i] - mean
            sumSqDiff += d * d
        }
        val sd = sqrt(sumSqDiff / validCount)

        return CrossTrackAlignmentResult(
            octaveShift = octaveShift,
            takeStartFrame = takeStartFrame,
            alignedLen = safeAlignedLen,
            globalRhythmLagMs = if (globalSaturated) 0.0 else globalLagMs,
            rhythmErrorMeanMs = if (mean.isFinite()) mean else 0.0,
            rhythmAbsErrorMeanMs = if (absMean.isFinite()) absMean else 0.0,
            rhythmErrorSdMs = if (sd.isFinite()) sd else 0.0,
            rhythmLagSaturated = globalSaturated,
            validRhythmPhrases = validCount,
        )
    }

    private fun computeOctaveShift(
        user: ExtractedFeaturesDto,
        ref: ExtractedFeaturesDto,
        takeStartFrame: Int,
        alignedLen: Int,
        scratch: PhraseStatsScratch,
    ): Int {
        if (alignedLen <= 0) return 0
        scratch.resetMDiffHist()
        val uF0Base = MwChannel.F0_MIDI * user.frameCount
        val rF0Base = MwChannel.F0_MIDI * ref.frameCount
        val uSoa = user.soaFeatures
        val rSoa = ref.soaFeatures
        val uFlags = user.frameFlags
        val rFlags = ref.frameFlags
        val uBadMask = MwFrameFlags.FLAG_CLIPPED or MwFrameFlags.FLAG_DISCONTINUITY
        val rBadMask = MwFrameFlags.FLAG_DISCONTINUITY

        var count = 0
        for (i in 0 until alignedLen) {
            val uFl = uFlags[i].toInt() and 0xFF
            val rFl = rFlags[i + takeStartFrame].toInt() and 0xFF
            if ((uFl and MwFrameFlags.FLAG_VOICED) != 0 &&
                (rFl and MwFrameFlags.FLAG_VOICED) != 0 &&
                (uFl and uBadMask) == 0 &&
                (rFl and rBadMask) == 0
            ) {
                val e0 = uSoa[uF0Base + i] - rSoa[rF0Base + i + takeStartFrame]
                if (e0.isFinite()) {
                    scratch.addMDiff(e0)
                    count++
                }
            }
        }
        if (count < MIN_OCTAVE_FRAMES) return 0

        val mDiff = scratch.mDiffMedian(count)
        val candidate = when {
            mDiff in 11.0..13.0 -> -1
            mDiff in -13.0..-11.0 -> 1
            else -> 0
        }
        if (candidate == 0) return 0

        val shiftSt = candidate * 12.0
        var sumSq0 = 0.0
        var sumSqCand = 0.0
        for (i in 0 until alignedLen) {
            val uFl = uFlags[i].toInt() and 0xFF
            val rFl = rFlags[i + takeStartFrame].toInt() and 0xFF
            if ((uFl and MwFrameFlags.FLAG_VOICED) != 0 &&
                (rFl and MwFrameFlags.FLAG_VOICED) != 0 &&
                (uFl and uBadMask) == 0 &&
                (rFl and rBadMask) == 0
            ) {
                val e0 = (uSoa[uF0Base + i] - rSoa[rF0Base + i + takeStartFrame]).toDouble()
                if (e0.isFinite()) {
                    val ec = e0 + shiftSt
                    sumSq0 += e0 * e0
                    sumSqCand += ec * ec
                }
            }
        }
        val mse0 = sumSq0 / count
        val mseCand = sumSqCand / count
        return if (mseCand < mse0 * OCTAVE_MSE_RATIO) candidate else 0
    }

    /**
     * Returns interpolated lag in ms when valid and non-saturated; Double.NaN otherwise.
     */
    private fun computeBestLagMs(
        uMasked: FloatArray,
        rSoa: FloatArray,
        rFlags: ByteArray,
        rFluxBase: Int,
        takeStartFrame: Int,
        uVoicedBits: LongArray,
        rVoicedBits: LongArray,
        start: Int,
        len: Int,
        lagScores: DoubleArray,
        dotSums: DoubleArray,
        rChunk: FloatArray,
    ): Double {
        if (len < MIN_OVERLAP_VOICED) return Double.NaN
        val validMask = MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_DISCONTINUITY

        var totalU2 = 0.0
        var totalR2 = 0.0
        var uVoicedTotal = 0
        var rVoicedTotal = 0
        val end = start + len
        for (i in start until end) {
            val uv = uMasked[i].toDouble()
            totalU2 += uv * uv
            if (uv != 0.0 || ((uVoicedBits[i ushr 6] ushr (i and 63)) and 1L) != 0L) {
                uVoicedTotal++
            }
            val ri = takeStartFrame + i
            if ((rFlags[ri].toInt() and validMask) == MwFrameFlags.FLAG_VOICED) {
                rVoicedTotal++
                val rv = rSoa[rFluxBase + ri].toDouble()
                if (rv.isFinite()) {
                    totalR2 += rv * rv
                }
            }
        }
        if (uVoicedTotal < MIN_OVERLAP_VOICED || rVoicedTotal < MIN_OVERLAP_VOICED ||
            totalU2 < MIN_DENOM || totalR2 < MIN_DENOM
        ) {
            return Double.NaN
        }

        var bestLag = 0
        var bestScore = Double.NEGATIVE_INFINITY
        var anyValid = false

        dotSums.fill(0.0)
        val innerStart = MAX_LAG
        val innerEnd = len - MAX_LAG
        val rBaseOff = takeStartFrame + start
        if (innerStart < innerEnd) {
            val chunkSize = rChunk.size
            var cStart = innerStart
            while (cStart < innerEnd) {
                val cEnd = minOf(cStart + chunkSize, innerEnd)
                val cLen = cEnd - cStart
                var anyNonZero = false
                for (k in 0 until cLen) {
                    val ri = rBaseOff + cStart + k
                    val v = if ((rFlags[ri].toInt() and validMask) == MwFrameFlags.FLAG_VOICED) {
                        val raw = rSoa[rFluxBase + ri]
                        if (raw.isFinite()) raw else 0.0f
                    } else {
                        0.0f
                    }
                    rChunk[k] = v
                    if (v != 0.0f) anyNonZero = true
                }
                if (anyNonZero) {
                    var lag = -MAX_LAG
                    while (lag <= MAX_LAG - 3) {
                        var s0 = 0.0
                        var s1 = 0.0
                        var s2 = 0.0
                        var s3 = 0.0
                        val u0 = start + lag + cStart
                        val u1 = u0 + 1
                        val u2 = u0 + 2
                        val u3 = u0 + 3
                        for (k in 0 until cLen) {
                            val rv = rChunk[k].toDouble()
                            s0 += uMasked[u0 + k].toDouble() * rv
                            s1 += uMasked[u1 + k].toDouble() * rv
                            s2 += uMasked[u2 + k].toDouble() * rv
                            s3 += uMasked[u3 + k].toDouble() * rv
                        }
                        val baseIdx = lag + MAX_LAG
                        dotSums[baseIdx] += s0
                        dotSums[baseIdx + 1] += s1
                        dotSums[baseIdx + 2] += s2
                        dotSums[baseIdx + 3] += s3
                        lag += 4
                    }
                    while (lag <= MAX_LAG) {
                        var s = 0.0
                        val uOff = start + lag + cStart
                        for (k in 0 until cLen) {
                            s += uMasked[uOff + k].toDouble() * rChunk[k].toDouble()
                        }
                        dotSums[lag + MAX_LAG] += s
                        lag++
                    }
                }
                cStart = cEnd
            }
        }

        for (lag in -MAX_LAG..MAX_LAG) {
            val idx = lag + MAX_LAG
            val tStart = if (lag < 0) -lag else 0
            val tEnd = if (lag > 0) len - lag else len
            val overlapLen = tEnd - tStart
            if (overlapLen < MIN_OVERLAP_VOICED ||
                !hasBitOverlapAtLeast(
                    uVoicedBits,
                    start + lag + tStart,
                    rVoicedBits,
                    start + tStart,
                    overlapLen,
                    MIN_OVERLAP_VOICED,
                )
            ) {
                lagScores[idx] = Double.NaN
                continue
            }

            // O(|lag|) boundary adjustment with catastrophic-cancellation fallback
            var sumU2 = totalU2
            var sumR2 = totalR2
            if (lag > 0) {
                for (k in 0 until lag) {
                    val uv = uMasked[start + k].toDouble()
                    sumU2 -= uv * uv
                    val rv = rFluxAt(rSoa, rFlags, rFluxBase, takeStartFrame + end - 1 - k, validMask)
                    sumR2 -= rv * rv
                }
            } else if (lag < 0) {
                val absLag = -lag
                for (k in 0 until absLag) {
                    val uv = uMasked[end - 1 - k].toDouble()
                    sumU2 -= uv * uv
                    val rv = rFluxAt(rSoa, rFlags, rFluxBase, takeStartFrame + start + k, validMask)
                    sumR2 -= rv * rv
                }
            }

            val uOff = start + lag
            if (sumU2 < totalU2 * CANCELLATION_GUARD_RATIO || sumU2 < 0.0) {
                var exactU2 = 0.0
                for (t in tStart until tEnd) {
                    val uv = uMasked[uOff + t].toDouble()
                    exactU2 += uv * uv
                }
                sumU2 = exactU2
            }
            if (sumR2 < totalR2 * CANCELLATION_GUARD_RATIO || sumR2 < 0.0) {
                var exactR2 = 0.0
                for (t in tStart until tEnd) {
                    val rv = rFluxAt(rSoa, rFlags, rFluxBase, rBaseOff + t, validMask)
                    exactR2 += rv * rv
                }
                sumR2 = exactR2
            }

            if (sumU2 < MIN_DENOM || sumR2 < MIN_DENOM) {
                lagScores[idx] = Double.NaN
                continue
            }
            val denom = sqrt(sumU2 * sumR2)
            if (denom < MIN_DENOM || !denom.isFinite()) {
                lagScores[idx] = Double.NaN
                continue
            }

            var sumUR = dotSums[idx]
            if (innerStart < innerEnd) {
                for (t in tStart until innerStart) {
                    val rv = rFluxAt(rSoa, rFlags, rFluxBase, rBaseOff + t, validMask)
                    if (rv != 0.0) sumUR += uMasked[uOff + t].toDouble() * rv
                }
                for (t in innerEnd until tEnd) {
                    val rv = rFluxAt(rSoa, rFlags, rFluxBase, rBaseOff + t, validMask)
                    if (rv != 0.0) sumUR += uMasked[uOff + t].toDouble() * rv
                }
            } else {
                for (t in tStart until tEnd) {
                    val rv = rFluxAt(rSoa, rFlags, rFluxBase, rBaseOff + t, validMask)
                    if (rv != 0.0) sumUR += uMasked[uOff + t].toDouble() * rv
                }
            }

            val score = sumUR / denom
            if (!score.isFinite()) {
                lagScores[idx] = Double.NaN
                continue
            }
            lagScores[idx] = score
            if (!anyValid || score > bestScore) {
                anyValid = true
                bestScore = score
                bestLag = lag
            }
        }

        if (!anyValid || abs(bestLag) == MAX_LAG) {
            return Double.NaN
        }

        val bestIdx = bestLag + MAX_LAG
        val rPrev = lagScores[bestIdx - 1]
        val rNext = lagScores[bestIdx + 1]
        var delta = 0.0
        if (rPrev.isFinite() && rNext.isFinite()) {
            val denom = rPrev - 2.0 * bestScore + rNext
            if (denom < -MIN_DENOM) {
                delta = (0.5 * (rPrev - rNext) / denom).coerceIn(-0.5, 0.5)
            }
        }
        val lagMs = (bestLag + delta) * FRAME_MS
        return if (lagMs.isFinite()) lagMs else Double.NaN
    }

    private fun rFluxAt(
        rSoa: FloatArray,
        rFlags: ByteArray,
        rFluxBase: Int,
        ri: Int,
        validMask: Int,
    ): Double {
        if ((rFlags[ri].toInt() and validMask) != MwFrameFlags.FLAG_VOICED) return 0.0
        val rv = rSoa[rFluxBase + ri].toDouble()
        return if (rv.isFinite()) rv else 0.0
    }

    private fun hasBitOverlapAtLeast(
        uBits: LongArray,
        uStart: Int,
        rBits: LongArray,
        rStart: Int,
        len: Int,
        target: Int,
    ): Boolean {
        var remaining = len
        var uPos = uStart
        var rPos = rStart
        var acc = 0
        while (remaining > 0) {
            val uWord = extractWord(uBits, uPos)
            val rWord = extractWord(rBits, rPos)
            var both = uWord and rWord
            if (remaining < 64) {
                both = both and ((1L shl remaining) - 1L)
            }
            acc += both.countOneBits()
            if (acc >= target) return true
            remaining -= 64
            uPos += 64
            rPos += 64
        }
        return false
    }

    private fun extractWord(bits: LongArray, bitPos: Int): Long {
        val wordIdx = bitPos ushr 6
        val shift = bitPos and 63
        val lo = bits[wordIdx] ushr shift
        if (shift == 0 || wordIdx + 1 >= bits.size) return lo
        return lo or (bits[wordIdx + 1] shl (64 - shift))
    }
}
