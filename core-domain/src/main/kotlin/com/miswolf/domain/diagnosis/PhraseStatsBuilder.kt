package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.BaselineSource
import com.miswolf.domain.contracts.CalibrationProfileDto
import com.miswolf.domain.contracts.ExtractedFeaturesDto
import com.miswolf.domain.contracts.KaraokeMetricsDto
import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.PhraseBoundary
import com.miswolf.domain.contracts.ScoopSpan
import com.miswolf.domain.contracts.SingingMode
import com.miswolf.domain.contracts.SoloMetricsDto
import kotlin.math.abs
import kotlin.math.roundToInt

object PhraseStatsBuilder {
    private const val FRAME_MS_LONG = 10L
    private const val FRAME_MS_DOUBLE = 10.0
    private const val AUTO_INFERRED_MIN_FRAMES = 100
    private const val HALF_MEDIAN_WINDOW = 12
    private const val TAIL_MIN_FRAMES = 25
    private const val LANDING_FRAMES = 10
    private const val DROPOUT_MIN_VOICED = 10
    private const val DROPOUT_MIN_GAP = 2
    private const val DROPOUT_MAX_GAP = 15
    private const val PITCH_MATCH_TOLERANCE_CENT = 35.0
    private const val BAD_MASK = MwFrameFlags.FLAG_CLIPPED or MwFrameFlags.FLAG_DISCONTINUITY

    fun buildContext(
        input: DiagnosisInput,
        tier0: Tier0EvaluationResult,
        alignedPhrases: List<PhraseBoundary>,
        takeStartFrame: Int,
        alignedLen: Int,
        alignment: CrossTrackAlignmentResult?,
        scratch: PhraseStatsScratch,
    ): DiagnosisContext {
        val user = input.userFeatures
        val rawStride = user.frameCount
        val n = minOf(rawStride, user.frameFlags.size, PhraseStatsScratch.MAX_WORK_FLOATS).coerceAtLeast(0)
        val soa = user.soaFeatures
        val flags = user.frameFlags
        val refPresent = input.reference as? DiagnosisReferenceInput.Present
        val mode = if (refPresent != null) SingingMode.KARAOKE else SingingMode.SOLO
        val warningSet = if (tier0.warnings.isEmpty()) emptySet() else LinkedHashSet(tier0.warnings)

        val f0Base = MwChannel.F0_MIDI * rawStride
        val rmsBase = MwChannel.RMS_DBFS * rawStride
        val hnrBase = MwChannel.HNR_DB * rawStride
        val cppBase = MwChannel.CPP_DB * rawStride
        val coreBase = MwChannel.SINGER_CORE_DB * rawStride
        val centBase = MwChannel.CENTROID_HZ * rawStride
        val jitBase = MwChannel.JITTER_PCT * rawStride
        val shimBase = MwChannel.SHIMMER_PCT * rawStride

        // Pass 1a: Fast incremental W=25 moving median on contiguous voiced runs + aligned F0
        val tuningOffsetSt = if (refPresent != null) refPresent.features.tuningOffsetCent.toDouble() / 100.0 else 0.0
        val octaveShiftSt = if (alignment != null) alignment.octaveShift * 12.0 else 0.0
        val f0ShiftFloat = (if (refPresent != null) (-tuningOffsetSt + octaveShiftSt) else 0.0).toFloat()
        val userCenterF0Aligned = FloatArray(n)
        computeSlidingMovingMedian(soa, flags, n, f0Base, f0ShiftFloat, scratch.medianWindow, userCenterF0Aligned)

        // Pass 1b: voicedPrefixSum + user smoothed F0 & RMS histograms
        val prefix = scratch.voicedPrefixSum
        prefix[0] = 0
        scratch.resetF0Hist()
        scratch.resetRmsHist()

        var validF0Count = 0
        var validRmsCount = 0
        for (i in 0 until n) {
            val fl = flags[i].toInt() and 0xFF
            val voiced = (fl and MwFrameFlags.FLAG_VOICED) != 0
            prefix[i + 1] = prefix[i] + if (voiced) 1 else 0
            if (voiced && (fl and BAD_MASK) == 0) {
                val f0Smoothed = userCenterF0Aligned[i] - f0ShiftFloat
                if (f0Smoothed.isFinite() && f0Smoothed > 0.0f) {
                    scratch.addF0(f0Smoothed)
                    validF0Count++
                }
                val rms = soa[rmsBase + i]
                if (rms.isFinite()) {
                    scratch.addRms(rms)
                    validRmsCount++
                }
            }
        }

        val userF0P25 = scratch.f0Percentile(0.25, validF0Count)
        val userF0P60 = scratch.f0Percentile(0.60, validF0Count)
        val userF0P75 = scratch.f0Percentile(0.75, validF0Count)
        val userF0P85 = scratch.f0Percentile(0.85, validF0Count)

        val rmsP10 = scratch.rmsPercentile(0.10, validRmsCount)
        val rmsP95 = scratch.rmsPercentile(0.95, validRmsCount)
        val dynamicsRangeDb = finiteOrZero(if (validRmsCount >= 2) rmsP95 - rmsP10 else 0.0)

        // Optional reference F0 p75 and ref mid RMS median
        var highRegisterThresholdMidi = userF0P75
        var refMidRmsMedianDb: Double? = null
        if (refPresent != null && alignedLen > 0) {
            val ref = refPresent.features
            val rN = ref.frameCount
            val rSoa = ref.soaFeatures
            val rFlags = ref.frameFlags
            val rF0Base = MwChannel.F0_MIDI * rN
            val rRmsBase = MwChannel.RMS_DBFS * rN
            scratch.resetF0Hist()
            scratch.resetRmsHist()
            var refF0Count = 0
            var refRmsCount = 0
            val rValidMask = MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_DISCONTINUITY
            for (i in 0 until alignedLen) {
                val ri = i + takeStartFrame
                if ((rFlags[ri].toInt() and rValidMask) == MwFrameFlags.FLAG_VOICED) {
                    val f0 = rSoa[rF0Base + ri]
                    if (f0.isFinite()) {
                        scratch.addF0(f0)
                        refF0Count++
                    }
                    val rms = rSoa[rRmsBase + ri]
                    if (rms.isFinite()) {
                        scratch.addRms(rms)
                        refRmsCount++
                    }
                }
            }
            if (refF0Count > 0) {
                highRegisterThresholdMidi = scratch.f0Percentile(0.75, refF0Count)
            }
            if (refRmsCount > 0) {
                refMidRmsMedianDb = finiteOrZero(scratch.rmsPercentile(0.5, refRmsCount))
            }
        }

        // Resolve mid-range medians & baseline
        var midCount = 0
        var midCoreMedian: Double? = null
        var midCentroidMedian: Double? = null
        var midHnrMedian: Double? = null
        var midCppMedian: Double? = null
        var midRmsMedian: Double? = null

        val work = scratch.workFloats
        val workCap = work.size

        // Collect mid-range frame counts and compute medians reusing workFloats
        val hasChestCalibration = input.calibration?.chestBaseline != null
        if (validF0Count > 0) {
            midCount = collectMidChannel(soa, flags, n, f0Base, coreBase, userF0P25, userF0P60, work, workCap)
            if (midCount > 0) {
                midCoreMedian = finiteOrZero(scratch.quickSelectMedian(midCount).toDouble())
                val centCount = collectMidChannel(soa, flags, n, f0Base, centBase, userF0P25, userF0P60, work, workCap)
                if (centCount > 0) {
                    midCentroidMedian = finiteOrZero(scratch.quickSelectMedian(centCount).toDouble())
                }
                val hnrCount = collectMidChannel(soa, flags, n, f0Base, hnrBase, userF0P25, userF0P60, work, workCap)
                if (hnrCount > 0) {
                    midHnrMedian = finiteOrZero(scratch.quickSelectMedian(hnrCount).toDouble())
                }
                if (!hasChestCalibration && midCount >= AUTO_INFERRED_MIN_FRAMES) {
                    val cppCount = collectMidChannel(soa, flags, n, f0Base, cppBase, userF0P25, userF0P60, work, workCap)
                    if (cppCount > 0) {
                        midCppMedian = finiteOrZero(scratch.quickSelectMedian(cppCount).toDouble())
                    }
                    val rmsCount = collectMidChannel(soa, flags, n, f0Base, rmsBase, userF0P25, userF0P60, work, workCap)
                    if (rmsCount > 0) {
                        midRmsMedian = finiteOrZero(scratch.quickSelectMedian(rmsCount).toDouble())
                    }
                }
            }
        }

        val baseline = resolveBaseline(
            calibration = input.calibration,
            midCount = midCount,
            midHnrMedian = midHnrMedian,
            midCppMedian = midCppMedian,
            midRmsMedian = midRmsMedian,
            midCoreMedian = midCoreMedian,
            midCentroidMedian = midCentroidMedian,
        )

        // Pass 2: userCenterF0Aligned already computed via incremental W=25 sliding window in Pass 1a

        // Pitch stability score on steady non-vibrato non-scoop voiced frames
        val pitchStabilityScore = computePitchStabilityScore(user, f0Base, scratch)

        // Karaoke metrics
        val karaokeMetrics = if (refPresent != null && alignment != null) {
            val pitchMatchPct = computePitchMatchPct(
                user = user,
                ref = refPresent.features,
                userCenterF0Aligned = userCenterF0Aligned,
                takeStartFrame = takeStartFrame,
                alignedLen = alignedLen,
                tuningOffsetSt = tuningOffsetSt,
            )
            KaraokeMetricsDto(
                pitchMatchPct = finiteOrZero(pitchMatchPct),
                rhythmErrorMeanMs = finiteOrZero(alignment.rhythmErrorMeanMs),
                rhythmAbsErrorMeanMs = finiteOrZero(alignment.rhythmAbsErrorMeanMs),
                rhythmErrorSdMs = finiteOrZero(alignment.rhythmErrorSdMs),
                rhythmLagSaturated = alignment.rhythmLagSaturated,
            )
        } else {
            null
        }

        val voicedDurationMs = prefix[n].toLong() * FRAME_MS_LONG
        val soloMetrics = SoloMetricsDto(
            voicedDurationMs = voicedDurationMs,
            pitchStabilityScore = finiteOrZero(pitchStabilityScore),
            dynamicsRangeDb = dynamicsRangeDb,
            snrDb = finiteOrZero(tier0.snrDb),
        )

        // Pass 3: Per-phrase stats
        val scoopSpans = user.scoopSpans
        var scoopPtr = 0
        val falsettoThresh = baseline.falsettoRegisterThresholdMidi
        val refFeatures = refPresent?.features
        val refGuideNotes = refFeatures?.guideNotes ?: emptyList()
        var gnPtr = 0

        val phraseStatsList = ArrayList<PhraseStats>(alignedPhrases.size)
        for (pIdx in alignedPhrases.indices) {
            val p = alignedPhrases[pIdx]
            val ps = p.startFrame.coerceIn(0, n)
            val pe = p.endFrame.coerceIn(ps, n)
            val voicedFrames = prefix[pe] - prefix[ps]

            var validCount = 0
            var jitShimValid = false
            var jitterMax = 0.0
            var shimmerMax = 0.0

            // Collect F0 median first (and check jitter/shimmer max)
            for (i in ps until pe) {
                val fl = flags[i].toInt() and 0xFF
                if ((fl and MwFrameFlags.FLAG_VOICED) != 0 && (fl and BAD_MASK) == 0) {
                    val f0 = soa[f0Base + i]
                    if (f0.isFinite() && validCount < workCap) {
                        work[validCount++] = f0
                    }
                    if ((fl and MwFrameFlags.FLAG_JITTER_SHIMMER_VALID) != 0) {
                        jitShimValid = true
                        val jit = soa[jitBase + i].toDouble()
                        val shim = soa[shimBase + i].toDouble()
                        if (jit.isFinite() && jit > jitterMax) jitterMax = jit
                        if (shim.isFinite() && shim > shimmerMax) shimmerMax = shim
                    }
                }
            }
            val f0Median = if (validCount > 0) finiteOrZero(scratch.quickSelectMedian(validCount).toDouble()) else 0.0

            val rmsMedian = collectPhraseChannelMedian(soa, flags, ps, pe, rmsBase, scratch)
            val hnrMedian = collectPhraseChannelMedian(soa, flags, ps, pe, hnrBase, scratch)
            val cppMedian = collectPhraseChannelMedian(soa, flags, ps, pe, cppBase, scratch)
            val coreMedian = collectPhraseChannelMedian(soa, flags, ps, pe, coreBase, scratch)
            val centroidMedian = collectPhraseChannelMedian(soa, flags, ps, pe, centBase, scratch)

            // MAD in cents around f0Median
            var madCount = 0
            for (i in ps until pe) {
                val fl = flags[i].toInt() and 0xFF
                if ((fl and MwFrameFlags.FLAG_VOICED) != 0 && (fl and BAD_MASK) == 0) {
                    val f0 = soa[f0Base + i]
                    if (f0.isFinite() && madCount < workCap) {
                        work[madCount++] = (abs(f0.toDouble() - f0Median) * 100.0).toFloat()
                    }
                }
            }
            val madCent = if (madCount > 0) finiteOrZero(scratch.quickSelectMedian(madCount).toDouble()) else 0.0

            // Dropout detection: unvoiced gap of 2..15 frames surrounded by voiced frames
            val hasDropout = detectDropout(flags, ps, pe, voicedFrames)

            // Pitch error median (karaoke only)
            var pitchErrorMedianCent: Double? = null
            if (refFeatures != null && alignedLen > 0) {
                val rN = refFeatures.frameCount
                val rF0Base = MwChannel.F0_MIDI * rN
                val rSoa = refFeatures.soaFeatures
                val rFlags = refFeatures.frameFlags
                while (gnPtr < refGuideNotes.size && refGuideNotes[gnPtr].endFrame - takeStartFrame <= ps) {
                    gnPtr++
                }
                var localGn = gnPtr
                var errCount = 0
                val pEndAligned = minOf(pe, alignedLen)
                for (i in ps until pEndAligned) {
                    val ri = i + takeStartFrame
                    val uFl = flags[i].toInt() and 0xFF
                    val rFl = rFlags[ri].toInt() and 0xFF
                    if ((uFl and MwFrameFlags.FLAG_VOICED) != 0 &&
                        (rFl and MwFrameFlags.FLAG_VOICED) != 0 &&
                        (uFl and BAD_MASK) == 0 &&
                        (rFl and MwFrameFlags.FLAG_DISCONTINUITY) == 0
                    ) {
                        while (localGn < refGuideNotes.size && refGuideNotes[localGn].endFrame - takeStartFrame <= i) {
                            localGn++
                        }
                        val inGuide = localGn < refGuideNotes.size &&
                            refGuideNotes[localGn].startFrame - takeStartFrame <= i
                        val refRaw = if (inGuide) {
                            refGuideNotes[localGn].medianMidiF32.toDouble()
                        } else {
                            rSoa[rF0Base + ri].toDouble()
                        }
                        val err = (userCenterF0Aligned[i].toDouble() - (refRaw - tuningOffsetSt)) * 100.0
                        if (err.isFinite() && errCount < workCap) {
                            work[errCount++] = err.toFloat()
                        }
                    }
                }
                if (errCount > 0) {
                    pitchErrorMedianCent = finiteOrZero(scratch.quickSelectMedian(errCount).toDouble())
                }
            }

            // Tail delta (DD-4 §4.2): phrase >= 25 frames
            val pLen = pe - ps
            var tailFrames = 0
            var tailDeltaCent: Double? = null
            var refTailDeltaCent: Double? = null
            var refRmsDeltaFromMidDb: Double? = null
            if (pLen >= TAIL_MIN_FRAMES) {
                val durMs = pLen * FRAME_MS_DOUBLE
                tailFrames = maxOf(1, (minOf(150.0, 0.25 * durMs) / FRAME_MS_DOUBLE).roundToInt())
                val split = pe - tailFrames
                if (split > ps) {
                    val bodyMed = collectRangeF0Median(soa, flags, ps, split, f0Base, scratch)
                    val tailMed = collectRangeF0Median(soa, flags, split, pe, f0Base, scratch)
                    if (bodyMed != null && tailMed != null) {
                        tailDeltaCent = finiteOrZero((tailMed - bodyMed) * 100.0)
                    }
                    if (refFeatures != null) {
                        val rN = refFeatures.frameCount
                        val rF0Base = MwChannel.F0_MIDI * rN
                        val rPs = (ps + takeStartFrame).coerceIn(0, rN)
                        val rSplit = (split + takeStartFrame).coerceIn(rPs, rN)
                        val rPe = (pe + takeStartFrame).coerceIn(rSplit, rN)
                        val rBody = collectRangeF0Median(refFeatures.soaFeatures, refFeatures.frameFlags, rPs, rSplit, rF0Base, scratch)
                        val rTail = collectRangeF0Median(refFeatures.soaFeatures, refFeatures.frameFlags, rSplit, rPe, rF0Base, scratch)
                        if (rBody != null && rTail != null) {
                            refTailDeltaCent = finiteOrZero((rTail - rBody) * 100.0)
                        }
                    }
                }
            }

            // Reference phrase F0 median (for Karaoke high-register classification independent of user flat/sharp)
            var refPhraseF0Median: Double? = null
            if (refFeatures != null) {
                val rN = refFeatures.frameCount
                val rF0Base = MwChannel.F0_MIDI * rN
                val rPs = (ps + takeStartFrame).coerceIn(0, rN)
                val rPe = (pe + takeStartFrame).coerceIn(rPs, rN)
                refPhraseF0Median = collectRangeF0Median(refFeatures.soaFeatures, refFeatures.frameFlags, rPs, rPe, rF0Base, scratch)
            }

            // Reference phrase RMS delta from mid (only needed for VOC_FALSETTO_AIRY register phrases)
            val needsRefRms = (falsettoThresh != null && f0Median >= falsettoThresh - 1e-4) || f0Median >= userF0P85 - 1e-4
            if (refFeatures != null && refMidRmsMedianDb != null && needsRefRms) {
                val rN = refFeatures.frameCount
                val rRmsBase = MwChannel.RMS_DBFS * rN
                val rPs = (ps + takeStartFrame).coerceIn(0, rN)
                val rPe = (pe + takeStartFrame).coerceIn(rPs, rN)
                var rRmsCount = 0
                for (ri in rPs until rPe) {
                    val rFl = refFeatures.frameFlags[ri].toInt() and 0xFF
                    if ((rFl and MwFrameFlags.FLAG_VOICED) != 0 && (rFl and MwFrameFlags.FLAG_DISCONTINUITY) == 0) {
                        val v = refFeatures.soaFeatures[rRmsBase + ri]
                        if (v.isFinite() && rRmsCount < workCap) {
                            work[rRmsCount++] = v
                        }
                    }
                }
                if (rRmsCount > 0) {
                    val rPhraseRmsMed = scratch.quickSelectMedian(rRmsCount).toDouble()
                    refRmsDeltaFromMidDb = finiteOrZero(rPhraseRmsMed - refMidRmsMedianDb)
                }
            }

            // Landing error (first 10 frames / 100ms, excluding confirmed scoop spans)
            while (scoopPtr < scoopSpans.size && scoopSpans[scoopPtr].endFrame <= ps) {
                scoopPtr++
            }
            val landingEnd = minOf(pe, ps + LANDING_FRAMES)
            val landingErrorAbsCent = computeLandingError(
                user = user,
                userCenterF0Aligned = userCenterF0Aligned,
                f0Base = f0Base,
                ps = ps,
                landingEnd = landingEnd,
                f0Median = f0Median,
                scoopSpans = scoopSpans,
                scoopStartIdx = scoopPtr,
                refFeatures = refFeatures,
                refGuideNotes = refGuideNotes,
                gnStartIdx = gnPtr,
                takeStartFrame = takeStartFrame,
                alignedLen = alignedLen,
                tuningOffsetSt = tuningOffsetSt,
            )

            phraseStatsList.add(
                PhraseStats(
                    phraseIndex = pIdx,
                    startFrame = ps,
                    endFrame = pe,
                    startMs = ps.toLong() * FRAME_MS_LONG,
                    endMs = pe.toLong() * FRAME_MS_LONG,
                    voicedFrames = voicedFrames,
                    f0MedianMidi = f0Median,
                    rmsMedianDbfs = rmsMedian,
                    hnrMedianDb = hnrMedian,
                    cppMedianDb = cppMedian,
                    coreMedianDb = coreMedian,
                    centroidMedianHz = centroidMedian,
                    jitterMaxPct = finiteOrZero(jitterMax),
                    shimmerMaxPct = finiteOrZero(shimmerMax),
                    hasJitterShimmerValid = jitShimValid,
                    madCent = madCent,
                    hasDropout = hasDropout,
                    isHighRegister = if (refPhraseF0Median != null) {
                        refPhraseF0Median >= highRegisterThresholdMidi - 1e-4
                    } else {
                        f0Median >= highRegisterThresholdMidi - 1e-4
                    },
                    isFalsettoRegister = falsettoThresh != null && f0Median >= falsettoThresh - 1e-4,
                    isUnCalibratedHigh85 = f0Median >= userF0P85 - 1e-4,
                    pitchErrorMedianCent = pitchErrorMedianCent,
                    landingErrorAbsCent = landingErrorAbsCent,
                    tailDeltaCent = tailDeltaCent,
                    tailFrames = tailFrames,
                    refTailDeltaCent = refTailDeltaCent,
                    refRmsDeltaFromMidDb = refRmsDeltaFromMidDb,
                )
            )
        }

        return DiagnosisContext(
            input = input,
            mode = mode,
            tier0 = tier0,
            warningSet = warningSet,
            alignment = alignment,
            baseline = baseline,
            highRegisterThresholdMidi = highRegisterThresholdMidi,
            userF0P85Midi = userF0P85,
            totalDurationMs = n.toLong() * FRAME_MS_LONG,
            alignedPhrases = alignedPhrases,
            phraseStats = phraseStatsList,
            soloMetrics = soloMetrics,
            karaokeMetrics = karaokeMetrics,
            voicedPrefixSum = prefix,
            userCenterF0Aligned = userCenterF0Aligned,
            scratch = scratch,
        )
    }

    private fun resolveBaseline(
        calibration: CalibrationProfileDto?,
        midCount: Int,
        midHnrMedian: Double?,
        midCppMedian: Double?,
        midRmsMedian: Double?,
        midCoreMedian: Double?,
        midCentroidMedian: Double?,
    ): ResolvedBaseline {
        val chest = calibration?.chestBaseline
        val falsetto = calibration?.falsettoBaseline
        val source = when {
            chest != null -> BaselineSource.CALIBRATED
            midCount >= AUTO_INFERRED_MIN_FRAMES -> BaselineSource.AUTO_INFERRED
            else -> BaselineSource.FALLBACK
        }
        return ResolvedBaseline(
            source = source,
            chestHnrMedianDb = chest?.hnrMedianDb?.toDouble() ?: if (source == BaselineSource.AUTO_INFERRED) midHnrMedian else null,
            chestCppMedianDb = chest?.cppMedianDb?.toDouble() ?: if (source == BaselineSource.AUTO_INFERRED) midCppMedian else null,
            chestRmsMedianDbfs = chest?.rmsMedianDbfs?.toDouble() ?: if (source == BaselineSource.AUTO_INFERRED) midRmsMedian else null,
            falsettoHnrMedianDb = falsetto?.hnrMedianDb?.toDouble(),
            falsettoCppMedianDb = falsetto?.cppMedianDb?.toDouble(),
            falsettoRmsMedianDbfs = falsetto?.rmsMedianDbfs?.toDouble(),
            falsettoRegisterThresholdMidi = falsetto?.f0P10Midi?.toDouble(),
            midCoreMedianDb = midCoreMedian,
            midCentroidMedianHz = midCentroidMedian,
            midHnrMedianDb = midHnrMedian,
            midRmsMedianDbfs = midRmsMedian,
        )
    }

    private fun collectMidChannel(
        soa: FloatArray,
        flags: ByteArray,
        n: Int,
        f0Base: Int,
        chBase: Int,
        p25: Double,
        p60: Double,
        work: FloatArray,
        cap: Int,
    ): Int {
        var count = 0
        for (i in 0 until n) {
            val fl = flags[i].toInt() and 0xFF
            if ((fl and MwFrameFlags.FLAG_VOICED) != 0 && (fl and BAD_MASK) == 0) {
                val f0 = soa[f0Base + i].toDouble()
                if (f0 >= p25 - 1e-4 && f0 <= p60 + 1e-4) {
                    val v = soa[chBase + i]
                    if (v.isFinite() && count < cap) {
                        work[count++] = v
                    }
                }
            }
        }
        return count
    }

    private fun collectPhraseChannelMedian(
        soa: FloatArray,
        flags: ByteArray,
        ps: Int,
        pe: Int,
        chBase: Int,
        scratch: PhraseStatsScratch,
    ): Double {
        val work = scratch.workFloats
        val cap = work.size
        var count = 0
        for (i in ps until pe) {
            val fl = flags[i].toInt() and 0xFF
            if ((fl and MwFrameFlags.FLAG_VOICED) != 0 && (fl and BAD_MASK) == 0) {
                val v = soa[chBase + i]
                if (v.isFinite() && count < cap) {
                    work[count++] = v
                }
            }
        }
        return if (count == 0) 0.0 else finiteOrZero(scratch.quickSelectMedian(count).toDouble())
    }

    private fun collectRangeF0Median(
        soa: FloatArray,
        flags: ByteArray,
        start: Int,
        end: Int,
        f0Base: Int,
        scratch: PhraseStatsScratch,
    ): Double? {
        val work = scratch.workFloats
        val cap = work.size
        var count = 0
        for (i in start until end) {
            val fl = flags[i].toInt() and 0xFF
            if ((fl and MwFrameFlags.FLAG_VOICED) != 0 && (fl and BAD_MASK) == 0) {
                val v = soa[f0Base + i]
                if (v.isFinite() && count < cap) {
                    work[count++] = v
                }
            }
        }
        return if (count == 0) null else finiteOrZero(scratch.quickSelectMedian(count).toDouble())
    }

    private fun detectDropout(flags: ByteArray, ps: Int, pe: Int, voicedFrames: Int): Boolean {
        if (voicedFrames < DROPOUT_MIN_VOICED) return false
        var seenVoiced = false
        var gapLen = 0
        var gapHasDiscontinuity = false
        for (i in ps until pe) {
            val fl = flags[i].toInt() and 0xFF
            val voiced = (fl and MwFrameFlags.FLAG_VOICED) != 0
            if (voiced) {
                if (seenVoiced && !gapHasDiscontinuity && gapLen in DROPOUT_MIN_GAP..DROPOUT_MAX_GAP) {
                    return true
                }
                seenVoiced = true
                gapLen = 0
                gapHasDiscontinuity = false
            } else if (seenVoiced) {
                if ((fl and MwFrameFlags.FLAG_DISCONTINUITY) != 0) {
                    gapHasDiscontinuity = true
                }
                gapLen++
            }
        }
        return false
    }

    private fun computePitchStabilityScore(
        user: ExtractedFeaturesDto,
        f0Base: Int,
        scratch: PhraseStatsScratch,
    ): Double {
        val n = minOf(user.frameCount, user.frameFlags.size, PhraseStatsScratch.MAX_WORK_FLOATS)
        val soa = user.soaFeatures
        val flags = user.frameFlags
        val vibSpans = user.vibratoSpans
        val scoopSpans = user.scoopSpans
        var vibPtr = 0
        var scoopPtr = 0

        val work = scratch.workFloats
        val cap = work.size
        var devCount = 0
        var weightedMadSum = 0.0

        var idx = 0
        while (idx < n) {
            val fl = flags[idx].toInt() and 0xFF
            if ((fl and MwFrameFlags.FLAG_VOICED) == 0 || (fl and BAD_MASK) != 0) {
                idx++
                continue
            }
            val runStart = idx
            while (idx < n) {
                val f = flags[idx].toInt() and 0xFF
                if ((f and MwFrameFlags.FLAG_VOICED) == 0 || (f and BAD_MASK) != 0) break
                idx++
            }
            val runEnd = idx
            var runValid = 0
            for (i in runStart until runEnd) {
                while (vibPtr < vibSpans.size && vibSpans[vibPtr].endFrame <= i) vibPtr++
                while (scoopPtr < scoopSpans.size && scoopSpans[scoopPtr].endFrame <= i) scoopPtr++
                val inVib = vibPtr < vibSpans.size && vibSpans[vibPtr].startFrame <= i
                val inScoop = scoopPtr < scoopSpans.size && scoopSpans[scoopPtr].startFrame <= i
                if (!inVib && !inScoop) {
                    val f0 = soa[f0Base + i]
                    if (f0.isFinite() && runValid < cap) {
                        work[runValid++] = f0
                    }
                }
            }
            if (runValid < 2) continue
            val runMedian = scratch.quickSelectMedian(runValid).toDouble()
            for (j in 0 until runValid) {
                work[j] = (abs(work[j].toDouble() - runMedian) * 100.0).toFloat()
            }
            val runMad = scratch.quickSelectMedian(runValid).toDouble()
            weightedMadSum += runMad * runValid
            devCount += runValid
        }

        if (devCount == 0) return 0.0
        val madCent = weightedMadSum / devCount
        return finiteOrZero((100.0 - 2.0 * madCent).coerceIn(0.0, 100.0))
    }

    private fun computePitchMatchPct(
        user: ExtractedFeaturesDto,
        ref: ExtractedFeaturesDto,
        userCenterF0Aligned: FloatArray,
        takeStartFrame: Int,
        alignedLen: Int,
        tuningOffsetSt: Double,
    ): Double {
        if (alignedLen <= 0) return 0.0
        val uFlags = user.frameFlags
        val rFlags = ref.frameFlags
        val rSoa = ref.soaFeatures
        val rF0Base = MwChannel.F0_MIDI * ref.frameCount
        val guideNotes = ref.guideNotes
        var gnIdx = 0

        var evaluated = 0
        var matched = 0
        for (i in 0 until alignedLen) {
            val ri = i + takeStartFrame
            val uFl = uFlags[i].toInt() and 0xFF
            val rFl = rFlags[ri].toInt() and 0xFF
            if ((uFl and MwFrameFlags.FLAG_VOICED) != 0 &&
                (rFl and MwFrameFlags.FLAG_VOICED) != 0 &&
                (uFl and BAD_MASK) == 0 &&
                (rFl and MwFrameFlags.FLAG_DISCONTINUITY) == 0
            ) {
                while (gnIdx < guideNotes.size && guideNotes[gnIdx].endFrame - takeStartFrame <= i) {
                    gnIdx++
                }
                val inGuide = gnIdx < guideNotes.size && guideNotes[gnIdx].startFrame - takeStartFrame <= i
                val refRaw = if (inGuide) {
                    guideNotes[gnIdx].medianMidiF32.toDouble()
                } else {
                    rSoa[rF0Base + ri].toDouble()
                }
                val diffCent = abs(userCenterF0Aligned[i].toDouble() - (refRaw - tuningOffsetSt)) * 100.0
                if (diffCent.isFinite()) {
                    evaluated++
                    if (diffCent <= PITCH_MATCH_TOLERANCE_CENT) matched++
                }
            }
        }
        return if (evaluated == 0) 0.0 else (matched.toDouble() / evaluated.toDouble()) * 100.0
    }

    private fun computeLandingError(
        user: ExtractedFeaturesDto,
        userCenterF0Aligned: FloatArray,
        f0Base: Int,
        ps: Int,
        landingEnd: Int,
        f0Median: Double,
        scoopSpans: List<ScoopSpan>,
        scoopStartIdx: Int,
        refFeatures: ExtractedFeaturesDto?,
        refGuideNotes: List<com.miswolf.domain.contracts.GuideNote>,
        gnStartIdx: Int,
        takeStartFrame: Int,
        alignedLen: Int,
        tuningOffsetSt: Double,
    ): Double? {
        val uSoa = user.soaFeatures
        val uFlags = user.frameFlags
        var scoopPtr = scoopStartIdx
        var gnPtr = gnStartIdx
        var sumAbsErr = 0.0
        var count = 0

        for (i in ps until landingEnd) {
            while (scoopPtr < scoopSpans.size && scoopSpans[scoopPtr].endFrame <= i) scoopPtr++
            if (scoopPtr < scoopSpans.size && scoopSpans[scoopPtr].startFrame <= i) continue

            val uFl = uFlags[i].toInt() and 0xFF
            if ((uFl and MwFrameFlags.FLAG_VOICED) == 0 || (uFl and BAD_MASK) != 0) continue

            if (refFeatures != null && i < alignedLen) {
                val ri = i + takeStartFrame
                val rFl = refFeatures.frameFlags[ri].toInt() and 0xFF
                if ((rFl and MwFrameFlags.FLAG_VOICED) == 0 || (rFl and MwFrameFlags.FLAG_DISCONTINUITY) != 0) continue
                while (gnPtr < refGuideNotes.size && refGuideNotes[gnPtr].endFrame - takeStartFrame <= i) gnPtr++
                val inGuide = gnPtr < refGuideNotes.size && refGuideNotes[gnPtr].startFrame - takeStartFrame <= i
                val refRaw = if (inGuide) {
                    refGuideNotes[gnPtr].medianMidiF32.toDouble()
                } else {
                    refFeatures.soaFeatures[MwChannel.F0_MIDI * refFeatures.frameCount + ri].toDouble()
                }
                val err = abs(userCenterF0Aligned[i].toDouble() - (refRaw - tuningOffsetSt)) * 100.0
                if (err.isFinite()) {
                    sumAbsErr += err
                    count++
                }
            } else if (refFeatures == null) {
                val err = abs(uSoa[f0Base + i].toDouble() - f0Median) * 100.0
                if (err.isFinite()) {
                    sumAbsErr += err
                    count++
                }
            }
        }
        return if (count == 0) null else finiteOrZero(sumAbsErr / count)
    }

    private fun computeSlidingMovingMedian(
        soa: FloatArray,
        flags: ByteArray,
        n: Int,
        f0Base: Int,
        f0ShiftFloat: Float,
        win: FloatArray,
        outAligned: FloatArray,
    ) {
        var idx = 0
        while (idx < n) {
            if ((flags[idx].toInt() and MwFrameFlags.FLAG_VOICED) == 0 || !soa[f0Base + idx].isFinite()) {
                idx++
                continue
            }
            val runStart = idx
            while (idx < n && (flags[idx].toInt() and MwFrameFlags.FLAG_VOICED) != 0 && soa[f0Base + idx].isFinite()) {
                idx++
            }
            val runEnd = idx
            var wLen = 0
            val initEnd = minOf(runEnd - 1, runStart + HALF_MEDIAN_WINDOW)
            for (j in runStart..initEnd) {
                val v = soa[f0Base + j]
                val safeV = if (v.isFinite()) v else 0.0f
                // insertion into sorted win[0 until wLen]
                var k = wLen - 1
                while (k >= 0 && win[k] > safeV) {
                    win[k + 1] = win[k]
                    k--
                }
                win[k + 1] = safeV
                wLen++
            }
            for (i in runStart until runEnd) {
                if (i > runStart) {
                    val removeIdx = i - HALF_MEDIAN_WINDOW - 1
                    if (removeIdx >= runStart) {
                        val rv = soa[f0Base + removeIdx]
                        val oldVal = if (rv.isFinite()) rv else 0.0f
                        // binary search oldVal in win[0 until wLen]
                        var lo = 0
                        var hi = wLen - 1
                        var pos = 0
                        while (lo <= hi) {
                            val mid = (lo + hi) ushr 1
                            val mv = win[mid]
                            if (mv < oldVal) {
                                lo = mid + 1
                            } else if (mv > oldVal) {
                                hi = mid - 1
                            } else {
                                pos = mid
                                break
                            }
                        }
                        for (k in pos until wLen - 1) {
                            win[k] = win[k + 1]
                        }
                        wLen--
                    }
                    val addIdx = i + HALF_MEDIAN_WINDOW
                    if (addIdx < runEnd) {
                        val av = soa[f0Base + addIdx]
                        val newVal = if (av.isFinite()) av else 0.0f
                        var k = wLen - 1
                        while (k >= 0 && win[k] > newVal) {
                            win[k + 1] = win[k]
                            k--
                        }
                        win[k + 1] = newVal
                        wLen++
                    }
                }
                val mid = wLen ushr 1
                val med = if ((wLen and 1) != 0) win[mid] else win[mid - 1] + (win[mid] - win[mid - 1]) * 0.5f
                val aligned = med + f0ShiftFloat
                outAligned[i] = if (aligned.isFinite()) aligned else 0.0f
            }
        }
    }

    private fun finiteOrZero(v: Double): Double = if (v.isFinite()) v else 0.0
}
