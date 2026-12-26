package com.miswolf.app.karaoke

import com.miswolf.app.diagnosis.CompareMixCalculator
import com.miswolf.app.diagnosis.DiagnosisAnalysisPipeline
import com.miswolf.app.ui.canvas.SingCanvasFrameState
import com.miswolf.app.ui.state.CompareMixPreset
import com.miswolf.domain.contracts.ExtractedFeaturesDto
import com.miswolf.domain.contracts.GuideNote as DomainGuideNote
import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.PhraseBoundary
import com.miswolf.domain.contracts.SingingMode
import com.miswolf.domain.contracts.Tier0Status
import com.miswolf.domain.contracts.Tier0Warning
import com.miswolf.domain.diagnosis.MwChannel
import com.miswolf.domain.diagnosis.Tier0GuardInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.exp
import kotlin.math.sin

/**
 * Pure-Kotlin JVM unit tests for M3-02 karaoke engines, compare mix calculator,
 * guide window sync, and 30,000-frame diagnosis pipeline.
 */
class M302KaraokeAndCompareTest {

    // -------------------------------------------------------------------------
    // LrcParser tests
    // -------------------------------------------------------------------------

    @Test
    fun lrcParserHandlesMultiTimestampsMetadataAndSorting() {
        val raw = """
            [ar:Test Artist]
            [ti:Test Song]
            [al:Album]
            [00:10.50][00:40.250]Chorus line
            [00:05]Intro line
            [00:20.1]Verse line
            [00:25.00]
            Plain un-tagged noise
        """.trimIndent()

        val track = LrcParser.parse(raw)
        assertFalse(track.isEmpty)
        assertEquals(4, track.lines.size)

        assertEquals(LrcLine(5_000L, "Intro line"), track.lines[0])
        assertEquals(LrcLine(10_500L, "Chorus line"), track.lines[1])
        assertEquals(LrcLine(20_100L, "Verse line"), track.lines[2])
        assertEquals(LrcLine(40_250L, "Chorus line"), track.lines[3])

        // Binary search lookups
        assertNull(track.findLineAt(0L))
        assertNull(track.findLineAt(4_999L))
        assertEquals("Intro line", track.findLineAt(5_000L))
        assertEquals("Intro line", track.findLineAt(10_499L))
        assertEquals("Chorus line", track.findLineAt(10_500L))
        assertEquals("Verse line", track.findLineAt(39_999L))
        assertEquals("Chorus line", track.findLineAt(60_000L))

        // Next line start lookups
        assertEquals(5_000L, track.findNextLineStartMs(0L))
        assertEquals(10_500L, track.findNextLineStartMs(5_000L))
        assertEquals(40_250L, track.findNextLineStartMs(20_100L))
        assertEquals(-1L, track.findNextLineStartMs(40_250L))
        assertEquals(-1L, track.findNextLineStartMs(99_999L))
    }

    @Test
    fun lrcParserAppliesPositiveAndNegativeOffsetWithClamping() {
        val positive = LrcParser.parse("[offset:+500]\n[00:01.00]Line A\n[00:02.00]Line B")
        assertEquals(1_500L, positive.lines[0].timeMs)
        assertEquals(2_500L, positive.lines[1].timeMs)

        val negative = LrcParser.parse("[offset:-500]\n[00:00.20]Clamped\n[00:01.00]Shifted")
        assertEquals(0L, negative.lines[0].timeMs)
        assertEquals(500L, negative.lines[1].timeMs)
    }

    @Test
    fun lrcParserStripsBidiFormatAndControlCharsAndCollapsesWhitespace() {
        val raw = "[00:01.00]  Hello\u202E\u200F\u200B\uFEFF\u0007\t\tWorld   \u2066!\u2069  "
        val track = LrcParser.parse(raw)
        assertEquals(1, track.lines.size)
        assertEquals("Hello World !", track.lines[0].text)
    }

    @Test
    fun lrcParserEnforcesMaxBytesAndMaxLinesCaps() {
        val manyLines = buildString {
            for (i in 0 until 2_500) {
                val mins = i / 60
                val secs = i % 60
                append("[%02d:%02d.00]Line %d\n".format(mins, secs, i))
            }
        }
        val cappedTrack = LrcParser.parse(manyLines)
        assertEquals(LrcParser.MAX_LRC_LINES, cappedTrack.lines.size)

        val hugeRaw = "[00:01.00]" + "a".repeat(LrcParser.MAX_LRC_BYTES + 4096) + "\n[00:02.00]Dropped"
        val byteCapped = LrcParser.parse(hugeRaw)
        assertEquals(1, byteCapped.lines.size)
        assertEquals(1_000L, byteCapped.lines[0].timeMs)

        val empty = LrcParser.parse("")
        assertTrue(empty.isEmpty)
        assertNull(empty.findLineAt(0L))
        assertEquals(-1L, empty.findNextLineStartMs(0L))
    }

    // -------------------------------------------------------------------------
    // KaraokeGuideTrack & SingCanvasFrameState guide window tests
    // -------------------------------------------------------------------------

    @Test
    fun guideTrackPartitionsPagesInto4sTo8sAndDetectsPhraseGaps() {
        val notes = listOf(
            // Phrase 1: 0..2000, 2100..4200
            GuideNote(startMs = 0L, endMs = 2_000L, medianMidi = 60.0f),
            GuideNote(startMs = 2_100L, endMs = 4_200L, medianMidi = 62.0f),
            // Gap = 800ms >= 500ms -> phrase start at 5000ms (inside [4000, 8000])
            GuideNote(startMs = 5_000L, endMs = 7_000L, medianMidi = 64.0f),
            GuideNote(startMs = 7_200L, endMs = 9_500L, medianMidi = 65.0f),
            // Gap = 600ms >= 500ms -> phrase start at 10100ms
            GuideNote(startMs = 10_100L, endMs = 12_500L, medianMidi = 67.0f),
            // Invalid notes filtered out
            GuideNote(startMs = 13_000L, endMs = 13_000L, medianMidi = 69.0f),
            GuideNote(startMs = 13_000L, endMs = 14_000L, medianMidi = Float.NaN),
        )

        val track = KaraokeGuideTrack.fromNotes(notes, tuningOffsetCent = 12.0f)
        assertEquals(5, track.allNotes.size)
        assertEquals(12.0f, track.tuningOffsetCent, 1e-5f)
        assertTrue(track.allNotes[0].isPhraseStart)
        assertFalse(track.allNotes[1].isPhraseStart)
        assertTrue(track.allNotes[2].isPhraseStart)
        assertFalse(track.allNotes[3].isPhraseStart)
        assertTrue(track.allNotes[4].isPhraseStart)

        assertTrue(track.pages.size >= 2)
        for (page in track.pages) {
            val dur = page.endMs - page.startMs
            assertTrue(
                "Page ${page.pageIndex} duration $dur outside [4000, 8000]",
                dur in KaraokeGuideTrack.MIN_PAGE_MS..KaraokeGuideTrack.MAX_PAGE_MS,
            )
        }

        // Pitch lookup & rests
        assertEquals(60.0f, track.findGuideMidiAt(1_000L), 1e-4f)
        assertTrue(track.findGuideMidiAt(4_500L).isNaN())
        assertEquals(64.0f, track.findGuideMidiAt(5_000L), 1e-4f)
        assertTrue(track.findGuideMidiAt(99_000L).isNaN())

        // Page index lookup
        assertEquals(0, track.findPageIndexAt(0L))
        assertEquals(0, track.findPageIndexAt(4_000L))
        assertEquals(1, track.findPageIndexAt(5_000L))

        // Zero-allocation breath cue + SingCanvasFrameState.computeBreathCueProgress
        val out = LongArray(2)
        assertTrue(track.findNextBreathCue(4_200L, out))
        assertEquals(5_000L, out[0])
        assertEquals(800L, out[1])

        // Progress checks across boundary conditions
        assertTrue(SingCanvasFrameState.computeBreathCueProgress(1_000L, 600L, 499L) < 0.0f)
        val pStart = SingCanvasFrameState.computeBreathCueProgress(5_000L, 4_200L, 800L)
        val pMid = SingCanvasFrameState.computeBreathCueProgress(5_000L, 4_600L, 800L)
        val pEnd = SingCanvasFrameState.computeBreathCueProgress(5_000L, 5_000L, 800L)
        assertEquals(0.0f, pStart, 1e-4f)
        assertEquals(0.5f, pMid, 1e-4f)
        assertEquals(1.0f, pEnd, 1e-4f)
        assertTrue(SingCanvasFrameState.computeBreathCueProgress(5_000L, 3_799L, 2_000L) < 0.0f)
        assertTrue(SingCanvasFrameState.computeBreathCueProgress(5_000L, 5_001L, 2_000L) < 0.0f)
    }

    @Test
    fun guideTrackFromVoicedF0FramesSegmentsContiguousRuns() {
        val f0 = FloatArray(1_000) { Float.NaN }
        val voiced = BooleanArray(1_000)
        // Run 1: frames 100..199 (1000..2000ms) around MIDI 60
        for (i in 100 until 200) {
            voiced[i] = true
            f0[i] = if (i == 150) 72.0f else 60.0f // outlier should not shift median
        }
        // Rest: frames 200..259 (600ms >= 500ms)
        // Run 2: frames 260..359 (2600..3600ms) at MIDI 64
        for (i in 260 until 360) {
            voiced[i] = true
            f0[i] = 64.0f
        }

        val track = KaraokeGuideTrack.fromVoicedF0Frames(f0, voiced)
        assertEquals(2, track.allNotes.size)
        assertEquals(1_000L, track.allNotes[0].startMs)
        assertEquals(2_000L, track.allNotes[0].endMs)
        assertEquals(60.0f, track.allNotes[0].medianMidi, 1e-4f)
        assertEquals(2_600L, track.allNotes[1].startMs)
        assertEquals(3_600L, track.allNotes[1].endMs)
        assertEquals(64.0f, track.allNotes[1].medianMidi, 1e-4f)
        assertTrue(track.allNotes[1].isPhraseStart)

        // Sync into SingCanvasFrameState SoA window (setGuideTrack only updates activeGuideTrack)
        val frameState = SingCanvasFrameState()
        frameState.setGuideTrack(track)
        assertEquals(0, frameState.guideNoteCount)
        frameState.syncGuideWindow(1_000L)
        assertEquals(2, frameState.guideNoteCount)
        assertEquals(1_000L, frameState.guideStartMs[0])
        assertEquals(60.0f, frameState.guideMidi[0], 1e-4f)
        assertEquals(2_600L, frameState.guideStartMs[1])
        assertEquals(64.0f, frameState.guideMidi[1], 1e-4f)

        frameState.reset()
        assertEquals(0, frameState.guideNoteCount)
        assertEquals(0L, frameState.currentPageStartMs)
        assertEquals(0L, frameState.currentPageEndMs)
    }

    // -------------------------------------------------------------------------
    // CompareMixCalculator tests
    // -------------------------------------------------------------------------

    @Test
    fun compareMixEqualPowerInvariantAndPresets() {
        for (step in 0..10) {
            val alpha = step / 10.0f
            val (refW, userW) = CompareMixCalculator.computeEqualPowerGains(alpha)
            val powerSum = refW * refW + userW * userW
            assertEquals("Power sum at alpha=$alpha", 1.0f, powerSum, 1e-5f)
        }

        val refOnly = CompareMixCalculator.computeMix(CompareMixPreset.REF_ONLY, lrSplit = false)
        assertEquals(1.0f, refOnly.refWeight, 1e-5f)
        assertEquals(0.0f, refOnly.userWeight, 1e-5f)
        assertEquals(CompareMixCalculator.DEFAULT_INST_WEIGHT, refOnly.instWeight, 1e-5f)
        assertFalse(refOnly.lrSplit)

        val balanced = CompareMixCalculator.computeMix(CompareMixPreset.BALANCED, lrSplit = true)
        assertEquals(0.70710677f, balanced.refWeight, 1e-4f)
        assertEquals(0.70710677f, balanced.userWeight, 1e-4f)
        assertTrue(balanced.lrSplit)

        val userOnly = CompareMixCalculator.computeMix(CompareMixPreset.USER_ONLY, lrSplit = false)
        assertEquals(0.0f, userOnly.refWeight, 1e-5f)
        assertEquals(1.0f, userOnly.userWeight, 1e-5f)
    }

    @Test
    fun compareMixRmsMatchingClampsAndHandlesSilenceOrNaN() {
        // Normal delta within bounds
        assertEquals(6.0f, CompareMixCalculator.computeRmsMatchGainDb(-14.0f, -20.0f), 1e-5f)
        // Clamped to +12 dB
        assertEquals(12.0f, CompareMixCalculator.computeRmsMatchGainDb(-10.0f, -35.0f), 1e-5f)
        // Clamped to -12 dB
        assertEquals(-12.0f, CompareMixCalculator.computeRmsMatchGainDb(-35.0f, -10.0f), 1e-5f)
        // Silence floor and non-finite -> 0.0f
        assertEquals(0.0f, CompareMixCalculator.computeRmsMatchGainDb(-65.0f, -20.0f), 1e-5f)
        assertEquals(0.0f, CompareMixCalculator.computeRmsMatchGainDb(-20.0f, -65.0f), 1e-5f)
        assertEquals(0.0f, CompareMixCalculator.computeRmsMatchGainDb(Float.NaN, -20.0f), 1e-5f)
        assertEquals(0.0f, CompareMixCalculator.computeRmsMatchGainDb(-20.0f, Float.POSITIVE_INFINITY), 1e-5f)

        // Linear gain applied and clamped to [0, 2]
        val boosted = CompareMixCalculator.computeMix(
            preset = CompareMixPreset.USER_ONLY,
            lrSplit = true,
            refRmsDbfs = -10.0f,
            userRmsDbfs = -40.0f,
            instWeight = 5.0f,
        )
        assertEquals(12.0f, boosted.rmsMatchGainDb, 1e-5f)
        assertEquals(2.0f, boosted.userWeight, 1e-5f)
        assertEquals(2.0f, boosted.instWeight, 1e-5f)
    }

    // -------------------------------------------------------------------------
    // DiagnosisAnalysisPipeline tests (30,000 frames / 5-minute Karaoke)
    // -------------------------------------------------------------------------

    @Test
    fun diagnosisPipelineAnalyzes30kFramesUnder250MsWithNormalizedPeaks() {
        val frameCount = 30_000
        val phraseLen = 400
        val gapLen = 100
        val step = phraseLen + gapLen
        val phrases = ArrayList<PhraseBoundary>()
        val domainGuideNotes = ArrayList<DomainGuideNote>()
        val rms100fps = FloatArray(frameCount)

        var pStart = 0
        while (pStart + phraseLen <= frameCount) {
            val pEnd = pStart + phraseLen
            phrases.add(PhraseBoundary(pStart, pEnd))
            val targetMidi = if ((domainGuideNotes.size % 3) == 0) 70.0f else 62.0f
            domainGuideNotes.add(
                DomainGuideNote(
                    startFrame = pStart + 20,
                    endFrame = pEnd - 20,
                    targetMidiQ = targetMidi.toInt() * 4,
                    noteFlags = 0x01,
                    medianMidiF32 = targetMidi,
                    meanPitchConf = 0.92f,
                ),
            )
            pStart += step
        }

        val userSoa = FloatArray(MwChannel.NUM_CHANNELS * frameCount)
        val userFlags = ByteArray(frameCount)
        val refSoa = FloatArray(MwChannel.NUM_CHANNELS * frameCount)
        val refFlags = ByteArray(frameCount)

        for (f in 0 until frameCount) {
            val phase = f % step
            val voiced = phase < phraseLen
            if (!voiced) {
                rms100fps[f] = -58.0f
                userSoa[MwChannel.RMS_DBFS * frameCount + f] = -58.0f
                refSoa[MwChannel.RMS_DBFS * frameCount + f] = -55.0f
                continue
            }
            val phraseIdx = f / step
            val baseMidi = if ((phraseIdx % 3) == 0) 70.0f else 62.0f
            val localOnset = phase % 100
            val flux = exp(-(localOnset * localOnset) / 18.0).toFloat()
            val rmsVal = -20.0f + 5.0f * sin(f * 0.015).toFloat()
            rms100fps[f] = rmsVal

            refFlags[f] = MwFrameFlags.FLAG_VOICED.toByte()
            refSoa[MwChannel.F0_MIDI * frameCount + f] = baseMidi
            refSoa[MwChannel.PITCH_CONF * frameCount + f] = 0.92f
            refSoa[MwChannel.VOICED_MASK * frameCount + f] = 1.0f
            refSoa[MwChannel.RMS_DBFS * frameCount + f] = -20.0f + 4.0f * sin(f * 0.01).toFloat()
            refSoa[MwChannel.HNR_DB * frameCount + f] = 18.0f
            refSoa[MwChannel.CPP_DB * frameCount + f] = 14.0f
            refSoa[MwChannel.SPECTRAL_FLUX * frameCount + f] = flux
            refSoa[MwChannel.SINGER_CORE_DB * frameCount + f] = -6.0f
            refSoa[MwChannel.CENTROID_HZ * frameCount + f] = 1800.0f

            userFlags[f] = (MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_JITTER_SHIMMER_VALID).toByte()
            userSoa[MwChannel.F0_MIDI * frameCount + f] = baseMidi + 0.08f * sin(f * 0.2).toFloat()
            userSoa[MwChannel.PITCH_CONF * frameCount + f] = 0.90f
            userSoa[MwChannel.VOICED_MASK * frameCount + f] = 1.0f
            userSoa[MwChannel.RMS_DBFS * frameCount + f] = rmsVal
            userSoa[MwChannel.HNR_DB * frameCount + f] = 17.5f
            userSoa[MwChannel.CPP_DB * frameCount + f] = 13.5f
            userSoa[MwChannel.SPECTRAL_FLUX * frameCount + f] = flux
            userSoa[MwChannel.SINGER_CORE_DB * frameCount + f] = -6.5f
            userSoa[MwChannel.CENTROID_HZ * frameCount + f] = 1850.0f
            userSoa[MwChannel.JITTER_PCT * frameCount + f] = 0.8f
            userSoa[MwChannel.SHIMMER_PCT * frameCount + f] = 2.5f
        }

        val userFeatures = ExtractedFeaturesDto(
            sourceType = 3,
            frameCount = frameCount,
            totalSamples = frameCount.toLong() * 480L,
            globalValidFlags = 0,
            tuningOffsetCent = 0.0f,
            soaFeatures = userSoa,
            frameFlags = userFlags,
            phraseBoundaries = phrases,
            guideNotes = emptyList(),
            vibratoSpans = emptyList(),
            scoopSpans = emptyList(),
        )
        val refFeatures = ExtractedFeaturesDto(
            sourceType = 1,
            frameCount = frameCount,
            totalSamples = frameCount.toLong() * 480L,
            globalValidFlags = 3,
            tuningOffsetCent = 0.0f,
            soaFeatures = refSoa,
            frameFlags = refFlags,
            phraseBoundaries = phrases,
            guideNotes = domainGuideNotes,
            vibratoSpans = emptyList(),
            scoopSpans = emptyList(),
        )

        val pipeline = DiagnosisAnalysisPipeline()
        // Warm up JIT once before measuring elapsedMs
        pipeline.analyze(userFeatures, refFeatures, rms100fps, waveformWidth = 1024)
        val result = pipeline.analyze(userFeatures, refFeatures, rms100fps, waveformWidth = 1024)

        assertEquals(Tier0Status.PASS, result.summary.tier0Status)
        assertEquals(SingingMode.KARAOKE, result.summary.mode)
        assertNotNull(result.summary.karaokeMetrics)
        assertEquals(1024, result.waveformPeaks.size)
        assertTrue(result.waveformPeaks.all { it.isFinite() && it in 0.0f..1.0f })
        assertTrue(
            "Expected 30k-frame pipeline elapsedMs (${result.elapsedMs}ms) < 250ms",
            result.elapsedMs < 250L,
        )
    }

    // -------------------------------------------------------------------------
    // Batch 1 regression tests
    // -------------------------------------------------------------------------

    @Test
    fun guideTrackNormalizesOverlappingNotesWithoutFalseBreathCue() {
        val overlapping = listOf(
            // Long note 0..5000 completely covers a shorter note 1000..2000,
            // and a third note starts at 2200..6000 (which overlaps 0..5000).
            GuideNote(startMs = 0L, endMs = 5_000L, medianMidi = 60.0f),
            GuideNote(startMs = 1_000L, endMs = 2_000L, medianMidi = 64.0f),
            GuideNote(startMs = 2_200L, endMs = 6_000L, medianMidi = 67.0f),
            // Real gap of 1000ms after 6000ms -> phrase start at 7000ms.
            GuideNote(startMs = 7_000L, endMs = 8_000L, medianMidi = 72.0f),
        )

        val track = KaraokeGuideTrack.fromNotes(overlapping)
        // Notes must be strictly non-overlapping and sorted.
        for (i in 1 until track.allNotes.size) {
            assertTrue(
                "Note $i starts at ${track.allNotes[i].startMs} before prev end ${track.allNotes[i - 1].endMs}",
                track.allNotes[i].startMs >= track.allNotes[i - 1].endMs,
            )
        }
        // Covered note 1000..2000 dropped; third note trimmed to 5000..6000.
        assertEquals(3, track.allNotes.size)
        assertEquals(60.0f, track.findGuideMidiAt(1_500L), 1e-4f)
        assertEquals(60.0f, track.findGuideMidiAt(4_999L), 1e-4f)
        assertEquals(67.0f, track.findGuideMidiAt(5_000L), 1e-4f)
        assertTrue(track.findGuideMidiAt(6_500L).isNaN())
        assertEquals(72.0f, track.findGuideMidiAt(7_500L), 1e-4f)

        // Only the first note and the 7000ms note (after real 1000ms gap) are phrase starts.
        assertTrue(track.allNotes[0].isPhraseStart)
        assertFalse(track.allNotes[1].isPhraseStart)
        assertTrue(track.allNotes[2].isPhraseStart)

        val out = LongArray(2)
        assertTrue(track.findNextBreathCue(1_000L, out))
        assertEquals(7_000L, out[0])
        assertEquals(1_000L, out[1])

        // Adjacent pages must never overlap.
        for (i in 1 until track.pages.size) {
            assertTrue(
                "Page $i starts at ${track.pages[i].startMs} before prev end ${track.pages[i - 1].endMs}",
                track.pages[i].startMs >= track.pages[i - 1].endMs,
            )
        }
    }

    @Test
    fun guideTrackSplitsLongSingleNoteAndPreventsShortThenLongPageOverlap() {
        val singleLong = KaraokeGuideTrack.fromNotes(
            listOf(GuideNote(startMs = 0L, endMs = 12_000L, medianMidi = 65.0f)),
        )
        assertEquals(2, singleLong.allNotes.size)
        assertEquals(0L, singleLong.allNotes[0].startMs)
        assertEquals(8_000L, singleLong.allNotes[0].endMs)
        assertEquals(8_000L, singleLong.allNotes[1].startMs)
        assertEquals(12_000L, singleLong.allNotes[1].endMs)
        assertFalse(singleLong.allNotes[1].isPhraseStart)
        assertEquals(12_000L, singleLong.totalDurationMs)

        for (page in singleLong.pages) {
            assertTrue(page.endMs - page.startMs <= KaraokeGuideTrack.MAX_PAGE_MS)
            for (n in page.notes) {
                assertTrue(n.startMs >= page.startMs && n.endMs <= page.endMs)
            }
        }
        for (i in 1 until singleLong.pages.size) {
            assertTrue(singleLong.pages[i].startMs >= singleLong.pages[i - 1].endMs)
        }

        // Short note followed by long note (8000ms) -> pages must never overlap.
        val shortThenLong = KaraokeGuideTrack.fromNotes(
            listOf(
                GuideNote(startMs = 0L, endMs = 1_000L, medianMidi = 60.0f),
                GuideNote(startMs = 1_200L, endMs = 9_200L, medianMidi = 62.0f),
            ),
        )
        assertEquals(2, shortThenLong.pages.size)
        assertEquals(0L, shortThenLong.pages[0].startMs)
        assertEquals(1_200L, shortThenLong.pages[0].endMs)
        assertEquals(1_200L, shortThenLong.pages[1].startMs)
        assertEquals(9_200L, shortThenLong.pages[1].endMs)
        assertEquals(9_200L, shortThenLong.totalDurationMs)
        assertTrue(shortThenLong.pages[1].startMs >= shortThenLong.pages[0].endMs)
    }

    @Test
    fun lrcParserHandlesLongMinValueOffsetLineLengthClampAndUtf8Boundary() {
        // Long.MIN_VALUE offset must not overflow (-Long.MIN_VALUE == Long.MIN_VALUE).
        val minOffset = LrcParser.parse("[offset:${Long.MIN_VALUE}]\n[00:05.00]Safe line")
        assertEquals(1, minOffset.lines.size)
        assertEquals(0L, minOffset.lines[0].timeMs)
        assertEquals("Safe line", minOffset.lines[0].text)

        // Single-line clamp to MAX_LINE_LENGTH (512).
        val longLine = "[00:01.00]" + "x".repeat(1_200)
        val clamped = LrcParser.parse(longLine)
        assertEquals(1, clamped.lines.size)
        assertEquals(LrcParser.MAX_LINE_LENGTH, clamped.lines[0].text.length)

        // Multi-byte UTF-8 truncation safety (3-byte CJK chars around MAX_LRC_BYTES).
        val cjkPayload = "[00:01.00]" + "\u6F22".repeat(LrcParser.MAX_LRC_BYTES / 3 + 100)
        val cjkTrack = LrcParser.parse(cjkPayload)
        assertEquals(1, cjkTrack.lines.size)
        assertTrue(cjkTrack.lines[0].text.length <= LrcParser.MAX_LINE_LENGTH)
        // Verify no unpaired surrogates.
        for (ch in cjkTrack.lines[0].text) {
            assertFalse(ch.isSurrogate())
        }
    }

    @Test
    fun frameStateCachesGuidePageAndHandlesConcurrentSetAndSync() {
        val trackA = KaraokeGuideTrack.fromNotes(
            listOf(
                GuideNote(startMs = 0L, endMs = 2_000L, medianMidi = 60.0f),
                GuideNote(startMs = 5_000L, endMs = 7_000L, medianMidi = 64.0f),
            ),
        )
        val trackB = KaraokeGuideTrack.fromNotes(
            listOf(
                GuideNote(startMs = 0L, endMs = 3_000L, medianMidi = 67.0f),
            ),
        )
        val state = SingCanvasFrameState()
        state.setGuideTrack(trackA)
        state.syncGuideWindow(500L)
        assertEquals(1, state.guideNoteCount)
        assertEquals(60.0f, state.guideMidi[0], 1e-4f)
        // O(1) cache hit inside same page keeps same window.
        state.syncGuideWindow(1_500L)
        assertEquals(1, state.guideNoteCount)
        assertEquals(60.0f, state.guideMidi[0], 1e-4f)
        // Moving to page 2 updates window.
        state.syncGuideWindow(5_500L)
        assertEquals(1, state.guideNoteCount)
        assertEquals(64.0f, state.guideMidi[0], 1e-4f)
        // Replacing track invalidates cache even at same timestamp.
        state.setGuideTrack(trackB)
        state.syncGuideWindow(500L)
        assertEquals(1, state.guideNoteCount)
        assertEquals(67.0f, state.guideMidi[0], 1e-4f)

        // Concurrent stress test: background writer calls setGuideTrack while UI reader calls syncGuideWindow.
        val failed = AtomicBoolean(false)
        val done = CountDownLatch(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            executor.submit {
                try {
                    for (i in 0 until 5_000) {
                        val next = when (i % 3) {
                            0 -> trackA
                            1 -> trackB
                            else -> null
                        }
                        state.setGuideTrack(next)
                    }
                } catch (_: Throwable) {
                    failed.set(true)
                } finally {
                    done.countDown()
                }
            }
            executor.submit {
                try {
                    for (i in 0 until 5_000) {
                        state.syncGuideWindow((i % 8) * 1_000L)
                    }
                } catch (_: Throwable) {
                    failed.set(true)
                } finally {
                    done.countDown()
                }
            }
            assertTrue("Concurrent stress test timed out", done.await(10, TimeUnit.SECONDS))
            assertFalse("Concurrent setGuideTrack/syncGuideWindow threw an exception", failed.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun diagnosisPipelinePropagatesCustomTier0RejectAndWarnStatus() {
        val frameCount = 200
        val userSoa = FloatArray(MwChannel.NUM_CHANNELS * frameCount)
        val userFlags = ByteArray(frameCount)
        for (f in 0 until frameCount) {
            userFlags[f] = MwFrameFlags.FLAG_VOICED.toByte()
            userSoa[MwChannel.F0_MIDI * frameCount + f] = 60.0f
            userSoa[MwChannel.PITCH_CONF * frameCount + f] = 0.9f
            userSoa[MwChannel.VOICED_MASK * frameCount + f] = 1.0f
            userSoa[MwChannel.RMS_DBFS * frameCount + f] = -20.0f
        }
        val userFeatures = ExtractedFeaturesDto(
            sourceType = 3,
            frameCount = frameCount,
            totalSamples = frameCount.toLong() * 480L,
            globalValidFlags = 0,
            tuningOffsetCent = 0.0f,
            soaFeatures = userSoa,
            frameFlags = userFlags,
            phraseBoundaries = listOf(PhraseBoundary(0, frameCount)),
            guideNotes = emptyList(),
            vibratoSpans = emptyList(),
            scoopSpans = emptyList(),
        )
        val pipeline = DiagnosisAnalysisPipeline()

        // Custom Tier0 input with discontinuity -> REJECT
        val rejectTier0 = Tier0GuardInput(
            recordedSamples = userFeatures.totalSamples,
            discontinuitySamples = 10_000L,
            nonFiniteCount = 0L,
            voicedDurationMs = 2_000L,
            rawClipRatio = 0.0f,
            clipRatioVoiced = 0.0f,
            agcSuspected = false,
            hpfSuspected = false,
            noiseFloorDbfs = -60.0f,
            floorClampRatio = 0.0f,
            isBtMic = false,
        )
        val rejectRes = pipeline.analyze(
            userFeatures = userFeatures,
            takeId = "take_reject_test",
            createdAtUtc = "2026-12-26T12:00:00Z",
            tier0Input = rejectTier0,
        )
        assertEquals(Tier0Status.REJECT, rejectRes.summary.tier0Status)
        assertEquals("take_reject_test", rejectRes.summary.takeId)
        assertEquals("2026-12-26T12:00:00Z", rejectRes.summary.createdAtUtc)

        // Custom Tier0 input with BT mic -> WARN
        val warnTier0 = Tier0GuardInput(
            recordedSamples = userFeatures.totalSamples,
            discontinuitySamples = 0L,
            nonFiniteCount = 0L,
            voicedDurationMs = 2_000L,
            rawClipRatio = 0.0f,
            clipRatioVoiced = 0.0f,
            agcSuspected = false,
            hpfSuspected = false,
            noiseFloorDbfs = -60.0f,
            floorClampRatio = 0.0f,
            isBtMic = true,
        )
        val warnRes = pipeline.analyze(
            userFeatures = userFeatures,
            takeId = "take_warn_test",
            tier0Input = warnTier0,
        )
        assertEquals(Tier0Status.WARN, warnRes.summary.tier0Status)
        assertTrue(warnRes.summary.tier0Warnings.contains(Tier0Warning.SYS_BT_MIC))
    }
}
