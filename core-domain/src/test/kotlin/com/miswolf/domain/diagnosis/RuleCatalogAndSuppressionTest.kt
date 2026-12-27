package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.BaselineSource
import com.miswolf.domain.contracts.DiagnosisSummaryDto
import com.miswolf.domain.contracts.FindingCategory
import com.miswolf.domain.contracts.GuideNote
import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.ParamValue
import com.miswolf.domain.contracts.PhraseBoundary
import com.miswolf.domain.contracts.ScoopSpan
import com.miswolf.domain.contracts.SingingMode
import com.miswolf.domain.contracts.Tier0Status
import com.miswolf.domain.contracts.Tier0Warning
import com.miswolf.domain.contracts.VibratoSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleCatalogAndSuppressionTest {

    private val engine = DiagnosisEngine()

    private fun assertAllMessageParamsValid(summary: DiagnosisSummaryDto) {
        for (f in summary.priorityIssues) {
            val errors = MessageKeyCatalog.validateParams(f.messageKey, f.params)
            assertTrue("Invalid params for ${f.ruleId} (${f.messageKey}): $errors", errors.isEmpty())
        }
        for (f in summary.timbreOptions) {
            val errors = MessageKeyCatalog.validateParams(f.messageKey, f.params)
            assertTrue("Invalid params for ${f.ruleId} (${f.messageKey}): $errors", errors.isEmpty())
        }
        for (a in summary.expressionAdvice) {
            val errors = MessageKeyCatalog.validateParams(a.messageKey, a.params)
            assertTrue("Invalid params for ${a.ruleId} (${a.messageKey}): $errors", errors.isEmpty())
        }
        for (s in summary.suppressedNotes) {
            val errors = MessageKeyCatalog.validateParams(s.messageKey, s.params)
            assertTrue("Invalid params for ${s.ruleId} (${s.messageKey}): $errors", errors.isEmpty())
        }
    }

    @Test
    fun defaultRulesHasAll16UniqueDd4RuleIds() {
        val rules = DiagnosisEngine.defaultRules()
        assertEquals(16, rules.size)
        val ids = rules.map { it.ruleId }.toSet()
        assertEquals(16, ids.size)

        val expectedIds = setOf(
            "VOC_STRAIN_HIGH",
            "VOC_FALSETTO_PUSH",
            "PIT_LANDING_UNSTABLE",
            "RHY_HIGH_VARIANCE",
            "PIT_HIGH_FLAT",
            "PIT_TAIL_DROP",
            "PIT_HIGH_SHARP",
            "VOC_FALSETTO_AIRY",
            "DYN_FLAT_CONTRAST",
            "PRO_CORE_MUDDY",
            "OPT_GROOVE_LAIDBACK",
            "OPT_GROOVE_AHEAD",
            "OPT_HUSKY_TIMBRE",
            "OPT_CENTROID_LIFT",
            "ADV_REF_VIBRATO",
            "ADV_REF_SCOOP",
        )
        assertEquals(expectedIds, ids)
    }

    @Test
    fun vocStrainHighFiresAndCrossSuppressesPitchAndCentroidLift() {
        val frameCount = 400
        val phrases = listOf(
            PhraseBoundary(0, 100),
            PhraseBoundary(100, 200),
            PhraseBoundary(200, 300),
            PhraseBoundary(300, 400),
        )
        // Phrases 0, 1: mid-range (MIDI 56) to establish p75 below high phrases
        // Phrases 2, 3: high-range (MIDI 70) with jitter > 3.5, MAD > 45c, flat pitch, bright centroid
        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            sourceType = 1,
            phrases = phrases,
            defaultF0 = 56.0f,
            defaultRms = -20.0f,
            perFrame = { f, soa, _, n ->
                if (f >= 200) {
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 70.0f)
                }
            },
        )
        val user = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            sourceType = 3,
            phrases = phrases,
            defaultF0 = 56.0f,
            defaultRms = -20.0f,
            defaultCpp = 14.0f,
            defaultCentroid = 1600.0f,
            perFrame = { f, soa, flags, n ->
                if (f in 200 until 400) {
                    val fl = MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_JITTER_SHIMMER_VALID
                    flags[f] = fl.toByte()
                    // Alternating +/- 0.65 st around 69.3 st => MAD ~ 65c, median ~ -70c flat vs ref 70.0
                    val offset = if ((f / 2) % 2 == 0) 0.65f else -0.65f
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 69.3f + offset)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.JITTER_PCT, f, 4.5f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.SHIMMER_PCT, f, 4.0f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.CPP_DB, f, 10.0f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.CENTROID_HZ, f, 2500.0f)
                }
            },
        )

        val summary = engine.diagnose(
            DiagnosisInput(
                takeId = "strain_suppress",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = user,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L),
                reference = DiagnosisReferenceInput.Present("song_1", ref),
                calibration = TestFeatureFixtures.defaultCalibration(includeFalsetto = false),
            )
        )

        assertEquals(Tier0Status.PASS, summary.tier0Status)
        assertTrue(summary.priorityIssues.any { it.ruleId == "VOC_STRAIN_HIGH" })
        assertFalse(summary.priorityIssues.any { it.ruleId == "PIT_HIGH_FLAT" })
        assertFalse(summary.priorityIssues.any { it.ruleId == "PIT_HIGH_SHARP" })
        assertFalse(summary.timbreOptions.any { it.ruleId == "OPT_CENTROID_LIFT" })

        val suppressedIds = summary.suppressedNotes.map { it.ruleId }.toSet()
        assertTrue("Expected PIT_HIGH_FLAT in suppressedNotes", "PIT_HIGH_FLAT" in suppressedIds)
        assertTrue("Expected OPT_CENTROID_LIFT in suppressedNotes", "OPT_CENTROID_LIFT" in suppressedIds)
        for (note in summary.suppressedNotes) {
            assertEquals("suppress.strain_root_cause", note.messageKey)
            assertEquals(ParamValue.Str("VOC_STRAIN_HIGH"), note.params["primary_rule_id"])
        }
        assertAllMessageParamsValid(summary)
    }

    @Test
    fun vocStrainHighCrossSuppressesPitHighSharp() {
        val frameCount = 400
        val phrases = listOf(
            PhraseBoundary(0, 95),
            PhraseBoundary(100, 195),
            PhraseBoundary(200, 295),
            PhraseBoundary(300, 395),
        )
        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            sourceType = 1,
            phrases = phrases,
            defaultF0 = 56.0f,
            perFrame = { f, soa, _, n ->
                if (f >= 200) {
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 68.0f)
                }
            },
        )
        val user = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            sourceType = 3,
            phrases = phrases,
            defaultF0 = 56.0f,
            defaultCpp = 14.0f,
            perFrame = { f, soa, flags, n ->
                if (f % 100 >= 95) {
                    flags[f] = 0
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 0.0f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.VOICED_MASK, f, 0.0f)
                } else if (f >= 200) {
                    flags[f] = (MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_JITTER_SHIMMER_VALID).toByte()
                    // Around 68.6 st (+60c sharp vs ref 68.0) with MAD ~ 65c
                    val offset = if ((f / 2) % 2 == 0) 0.65f else -0.65f
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 68.6f + offset)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.JITTER_PCT, f, 4.5f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.CPP_DB, f, 10.0f)
                }
            },
        )

        val summary = engine.diagnose(
            DiagnosisInput(
                takeId = "strain_sharp",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = user,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L),
                reference = DiagnosisReferenceInput.Present("song_1", ref),
                calibration = TestFeatureFixtures.defaultCalibration(includeFalsetto = false),
            )
        )

        assertTrue(summary.priorityIssues.any { it.ruleId == "VOC_STRAIN_HIGH" })
        assertFalse(summary.priorityIssues.any { it.ruleId == "PIT_HIGH_SHARP" })
        assertTrue(summary.suppressedNotes.any { it.ruleId == "PIT_HIGH_SHARP" })
        assertAllMessageParamsValid(summary)
    }

    @Test
    fun vocFalsettoPushCalibratedAndUncalibratedAndBeltNonFalseTrigger() {
        val frameCount = 400
        val phrases = listOf(
            PhraseBoundary(0, 100),
            PhraseBoundary(100, 200),
            PhraseBoundary(200, 300),
            PhraseBoundary(300, 400),
        )
        // Calibrated falsetto: cpp < falsetto.cpp (12.0) - 3.0 = 9.0, mad > 45c
        val calUser = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 56.0f,
            defaultCpp = 14.0f,
            perFrame = { f, soa, _, n ->
                if (f >= 200) {
                    val offset = if ((f / 2) % 2 == 0) 0.6f else -0.6f
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 73.0f + offset)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.CPP_DB, f, 7.0f)
                }
            },
        )
        val calSummary = engine.diagnose(
            DiagnosisInput(
                takeId = "falsetto_cal",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = calUser,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L),
                calibration = TestFeatureFixtures.defaultCalibration(includeFalsetto = true, falsettoP10 = 70.0f, falsettoCpp = 12.0f),
            )
        )
        assertTrue(calSummary.priorityIssues.any { it.ruleId == "VOC_FALSETTO_PUSH" })
        assertAllMessageParamsValid(calSummary)

        // Uncalibrated belt (NO dropout): must NOT false-trigger VOC_FALSETTO_PUSH
        val uncalBeltUser = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 56.0f,
            defaultCpp = 14.0f,
            perFrame = { f, soa, _, n ->
                if (f >= 200) {
                    val offset = if ((f / 2) % 2 == 0) 0.6f else -0.6f
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 73.0f + offset)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.CPP_DB, f, 7.0f)
                }
            },
        )
        val uncalBeltSummary = engine.diagnose(
            DiagnosisInput(
                takeId = "falsetto_uncal_belt",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = uncalBeltUser,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L),
                calibration = TestFeatureFixtures.defaultCalibration(includeFalsetto = false),
            )
        )
        assertFalse(
            "Uncalibrated belt without dropout must NOT trigger VOC_FALSETTO_PUSH",
            uncalBeltSummary.priorityIssues.any { it.ruleId == "VOC_FALSETTO_PUSH" }
        )

        // Uncalibrated WITH dropout (unvoiced gap of 5 frames surrounded by voiced frames): MUST fire
        val uncalDropoutUser = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 56.0f,
            defaultCpp = 14.0f,
            perFrame = { f, soa, flags, n ->
                if (f >= 200) {
                    val rel = f % 100
                    if (rel in 45..49) {
                        flags[f] = 0
                        TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 0.0f)
                        TestFeatureFixtures.setCh(soa, n, MwChannel.VOICED_MASK, f, 0.0f)
                    } else {
                        // 3-step oscillation so 25-frame moving median settles at 73.0 while MAD = 60c (> 45c)
                        val offset = when (f % 3) { 0 -> 0.6f; 1 -> 0.0f; else -> -0.6f }
                        TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 73.0f + offset)
                        TestFeatureFixtures.setCh(soa, n, MwChannel.CPP_DB, f, 7.0f)
                    }
                }
            },
        )
        val uncalDropoutSummary = engine.diagnose(
            DiagnosisInput(
                takeId = "falsetto_uncal_dropout",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = uncalDropoutUser,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 3900L),
                calibration = TestFeatureFixtures.defaultCalibration(includeFalsetto = false),
            )
        )
        assertTrue(uncalDropoutSummary.priorityIssues.any { it.ruleId == "VOC_FALSETTO_PUSH" })
        assertAllMessageParamsValid(uncalDropoutSummary)
    }

    @Test
    fun vocFalsettoPushPastIndex3StillSuppressesExpressionAdvice() {
        // Inject 4 synthetic non-safety higher-priority rules so VOC_FALSETTO_PUSH sits at index 4 (past top-3 UI cutoff).
        val stubRules = (0 until 4).map { idx ->
            object : DiagnosisRule {
                override val ruleId: String = "STUB_TOP_$idx"
                override val category: FindingCategory = FindingCategory.PRIORITY
                override val tier: Int = 1
                override val priority: Int = 100 - (if (idx >= 2) idx + 1 else idx) // 100, 99, 97, 96 -> all > 95
                override val scope: RuleScope = RuleScope.SONG_WIDE
                override val requiresRef: Boolean = false
                override val isVocalSafetyLoad: Boolean = false
                override val baselineRequirement: BaselineRequirement = BaselineRequirement.NONE
                override val suppressedByWarnings: Set<Tier0Warning> = emptySet()

                override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> = listOf(
                    RuleFinding(
                        ruleId = ruleId,
                        category = category,
                        tier = tier,
                        priority = priority,
                        isVocalSafetyLoad = false,
                        messageKey = "issue.dyn_flat_contrast",
                        params = mapOf("dynamics_range_db" to ParamValue.Num(2.0)),
                        startMs = 0L,
                        endMs = ctx.totalDurationMs,
                        isSongWide = true,
                        severityScore = 100.0,
                    )
                )
            }
        }
        val customEngine = DiagnosisEngine(DiagnosisEngine.defaultRules() + stubRules)

        val frameCount = 400
        val phrases = listOf(
            PhraseBoundary(0, 100),
            PhraseBoundary(100, 200),
            PhraseBoundary(200, 300),
            PhraseBoundary(300, 400),
        )
        val guideNotes = listOf(
            GuideNote(0, 100, 56, MwNoteFlags.HIGH_CONF_NUANCE_ELIGIBLE, 56.0f, 0.9f),
        )
        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            sourceType = 1,
            phrases = phrases,
            guideNotes = guideNotes,
            vibratoSpans = listOf(VibratoSpan(0, 50, 100, 5.5f, 35.0f)),
            scoopSpans = listOf(ScoopSpan(0, 0, 15, 60.0f)),
            defaultF0 = 56.0f,
            perFrame = { f, soa, _, n ->
                if (f >= 200) {
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 73.0f)
                }
            },
        )
        val user = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 56.0f,
            defaultCpp = 14.0f,
            perFrame = { f, soa, _, n ->
                if (f >= 200) {
                    val offset = if ((f / 2) % 2 == 0) 0.6f else -0.6f
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 73.0f + offset)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.CPP_DB, f, 7.0f)
                }
            },
        )

        val summary = customEngine.diagnose(
            DiagnosisInput(
                takeId = "falsetto_index4_suppress",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = user,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L),
                reference = DiagnosisReferenceInput.Present("song_1", ref),
                calibration = TestFeatureFixtures.defaultCalibration(includeFalsetto = true, falsettoP10 = 70.0f, falsettoCpp = 12.0f),
            )
        )

        val falsettoIndex = summary.priorityIssues.indexOfFirst { it.ruleId == "VOC_FALSETTO_PUSH" }
        assertTrue("Expected VOC_FALSETTO_PUSH at index >= 4, got $falsettoIndex", falsettoIndex >= 4)
        assertTrue("expressionAdvice must be empty when VOC_FALSETTO_PUSH fired even past index 3", summary.expressionAdvice.isEmpty())
    }

    @Test
    fun pitTailDropFiresOnMinus50CentExcludesFallOffAndRefDrop() {
        val frameCount = 400
        val phrases = listOf(
            PhraseBoundary(0, 100),
            PhraseBoundary(100, 200),
            PhraseBoundary(200, 300),
            PhraseBoundary(300, 400),
        )
        // Tail for 100-frame phrase: 15 frames (85..99)
        fun makeTailUser(dropSemitones: Float) = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 60.0f,
            perFrame = { f, soa, _, n ->
                val rel = f % 100
                if (rel >= 85) {
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 60.0f + dropSemitones)
                }
            },
        )

        // -50 cent drop => fires
        val fires = engine.diagnose(
            DiagnosisInput(
                takeId = "tail_50c",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = makeTailUser(-0.50f),
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L),
                calibration = TestFeatureFixtures.defaultCalibration(),
            )
        )
        assertTrue(fires.priorityIssues.any { it.ruleId == "PIT_TAIL_DROP" })
        assertAllMessageParamsValid(fires)

        // -180 cent intentional fall-off (< -150c) => excluded
        val fallOff = engine.diagnose(
            DiagnosisInput(
                takeId = "tail_falloff",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = makeTailUser(-1.80f),
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L),
                calibration = TestFeatureFixtures.defaultCalibration(),
            )
        )
        assertFalse(fallOff.priorityIssues.any { it.ruleId == "PIT_TAIL_DROP" })

        // Karaoke where ref also drops -30 cent (<= -25c) => excluded
        val refWithDrop = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            sourceType = 1,
            phrases = phrases,
            defaultF0 = 60.0f,
            perFrame = { f, soa, _, n ->
                val rel = f % 100
                if (rel >= 85) {
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 59.70f)
                }
            },
        )
        val karaokeExcluded = engine.diagnose(
            DiagnosisInput(
                takeId = "tail_karaoke_ref_drop",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = makeTailUser(-0.50f),
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L),
                reference = DiagnosisReferenceInput.Present("song_1", refWithDrop),
                calibration = TestFeatureFixtures.defaultCalibration(),
            )
        )
        assertFalse(karaokeExcluded.priorityIssues.any { it.ruleId == "PIT_TAIL_DROP" })
    }

    @Test
    fun baselineSourceDemotionAndSafetyNonDemotion() {
        val frameCount = 400
        val phrases = listOf(
            PhraseBoundary(0, 100),
            PhraseBoundary(100, 200),
            PhraseBoundary(200, 300),
            PhraseBoundary(300, 400),
        )
        // Phrases 0, 1: mid-range (MIDI 56) with core -6.0 dB (so auto-inferred midCore = -6.0 dB)
        // Phrases 2, 3: high-range (MIDI 70) with core -16.0 dB (delta -10 < -4, abs -16 < -14)
        //                 and jitter 4.5, MAD 60c => VOC_STRAIN_HIGH fires as safety rule
        val autoUser = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 56.0f,
            defaultCore = -6.0f,
            perFrame = { f, soa, flags, n ->
                if (f >= 200) {
                    flags[f] = (MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_JITTER_SHIMMER_VALID).toByte()
                    val offset = if ((f / 2) % 2 == 0) 0.6f else -0.6f
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 70.0f + offset)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.SINGER_CORE_DB, f, -16.0f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.JITTER_PCT, f, 4.5f)
                }
            },
        )
        val autoSummary = engine.diagnose(
            DiagnosisInput(
                takeId = "baseline_auto",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = autoUser,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L),
                calibration = null,
            )
        )
        assertEquals(BaselineSource.AUTO_INFERRED, autoSummary.baselineSource)
        assertTrue(autoSummary.priorityIssues.any { it.ruleId == "VOC_STRAIN_HIGH" })
        assertFalse(autoSummary.priorityIssues.any { it.ruleId == "PRO_CORE_MUDDY" })
        val demotedCore = autoSummary.timbreOptions.firstOrNull { it.ruleId == "PRO_CORE_MUDDY" }
        assertTrue("PRO_CORE_MUDDY should demote to timbreOptions under AUTO_INFERRED", demotedCore != null)
        assertEquals("timbre.core_soft", demotedCore!!.messageKey)
        assertEquals(FindingCategory.TIMBRE, demotedCore.category)
        assertAllMessageParamsValid(autoSummary)

        // FALLBACK: < 100 mid-range frames (2 high phrases of 40 + 1 mid phrase of 40 => mid=40 < 100)
        val fbPhrases3 = listOf(
            PhraseBoundary(0, 40),
            PhraseBoundary(40, 80),
            PhraseBoundary(80, 120),
        )
        val fbUser3 = TestFeatureFixtures.buildFeatures(
            frameCount = 120,
            phrases = fbPhrases3,
            defaultF0 = 56.0f,
            defaultCore = -6.0f,
            perFrame = { f, soa, flags, n ->
                if (f >= 40) {
                    flags[f] = (MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_JITTER_SHIMMER_VALID).toByte()
                    val offset = if ((f / 2) % 2 == 0) 0.6f else -0.6f
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 70.0f + offset)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.SINGER_CORE_DB, f, -16.0f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.JITTER_PCT, f, 4.5f)
                }
            },
        )
        val fbSummary = engine.diagnose(
            DiagnosisInput(
                takeId = "baseline_fallback",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = fbUser3,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 1200L),
                calibration = null,
            )
        )
        assertEquals(BaselineSource.FALLBACK, fbSummary.baselineSource)
        assertTrue("Safety rule must still fire under FALLBACK", fbSummary.priorityIssues.any { it.ruleId == "VOC_STRAIN_HIGH" })
        assertFalse(fbSummary.priorityIssues.any { it.ruleId == "PRO_CORE_MUDDY" })
        assertFalse(fbSummary.timbreOptions.any { it.ruleId == "PRO_CORE_MUDDY" })
        assertAllMessageParamsValid(fbSummary)

        // VOC_FALSETTO_AIRY demoted to timbre.falsetto_airy_opt when falsettoBaseline == null
        val airyUser = TestFeatureFixtures.buildFeatures(
            frameCount = 400,
            phrases = phrases,
            defaultF0 = 56.0f,
            defaultHnr = 18.0f,
            defaultRms = -20.0f,
            perFrame = { f, soa, _, n ->
                if (f >= 200) {
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 72.0f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.HNR_DB, f, 10.0f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.RMS_DBFS, f, -32.0f)
                }
            },
        )
        val airyDemotedSummary = engine.diagnose(
            DiagnosisInput(
                takeId = "airy_demoted",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = airyUser,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L),
                calibration = TestFeatureFixtures.defaultCalibration(includeFalsetto = false),
            )
        )
        val airyOpt = airyDemotedSummary.timbreOptions.firstOrNull { it.ruleId == "VOC_FALSETTO_AIRY" }
        assertTrue("VOC_FALSETTO_AIRY should demote to timbreOptions when falsettoBaseline == null", airyOpt != null)
        assertEquals("timbre.falsetto_airy_opt", airyOpt!!.messageKey)
        assertAllMessageParamsValid(airyDemotedSummary)
    }

    @Test
    fun btMicSuppressesRhythmTimbreAdviceButNotPitchOrSafety() {
        val frameCount = 400
        val phrases = listOf(
            PhraseBoundary(0, 100),
            PhraseBoundary(100, 200),
            PhraseBoundary(200, 300),
            PhraseBoundary(300, 400),
        )
        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            sourceType = 1,
            phrases = phrases,
            guideNotes = listOf(GuideNote(0, 100, 56, MwNoteFlags.HIGH_CONF_NUANCE_ELIGIBLE, 56.0f, 0.9f)),
            vibratoSpans = listOf(VibratoSpan(0, 50, 100, 5.5f, 35.0f)),
            defaultF0 = 56.0f,
            defaultFlux = 0.0f,
            perFrame = { f, soa, _, n ->
                val rel = f % 100
                if (rel == 20) TestFeatureFixtures.setCh(soa, n, MwChannel.SPECTRAL_FLUX, f, 10.0f)
                if (f >= 200) TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 70.0f)
            },
        )
        val user = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 56.0f,
            defaultRms = -20.0f,
            defaultFlux = 0.0f,
            perFrame = { f, soa, flags, n ->
                val rel = f % 100
                if (rel == 25) TestFeatureFixtures.setCh(soa, n, MwChannel.SPECTRAL_FLUX, f, 10.0f) // +50ms laidback
                if (f >= 200) {
                    flags[f] = (MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_JITTER_SHIMMER_VALID).toByte()
                    val offset = if ((f / 2) % 2 == 0) 0.6f else -0.6f
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 70.0f + offset)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.JITTER_PCT, f, 4.5f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.CENTROID_HZ, f, 2500.0f)
                }
            },
        )
        val summary = engine.diagnose(
            DiagnosisInput(
                takeId = "bt_mic_test",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = user,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L, isBtMic = true),
                reference = DiagnosisReferenceInput.Present("song_1", ref),
                calibration = TestFeatureFixtures.defaultCalibration(includeFalsetto = false),
            )
        )
        assertTrue(Tier0Warning.SYS_BT_MIC in summary.tier0Warnings)
        assertTrue("VOC_STRAIN_HIGH must NOT be suppressed by SYS_BT_MIC", summary.priorityIssues.any { it.ruleId == "VOC_STRAIN_HIGH" })
        assertFalse(summary.priorityIssues.any { it.ruleId == "RHY_HIGH_VARIANCE" })
        assertTrue("timbreOptions must be suppressed by SYS_BT_MIC", summary.timbreOptions.isEmpty())
        assertTrue("expressionAdvice must be suppressed by SYS_BT_MIC", summary.expressionAdvice.isEmpty())
    }

    @Test
    fun agcDisablesShimmerButJitterAloneStillFiresVocStrainHigh() {
        val frameCount = 400
        val phrases = listOf(
            PhraseBoundary(0, 100),
            PhraseBoundary(100, 200),
            PhraseBoundary(200, 300),
            PhraseBoundary(300, 400),
        )
        // Shimmer-only (>7.0) with AGC => must NOT fire
        val shimmerOnlyUser = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 56.0f,
            perFrame = { f, soa, flags, n ->
                if (f >= 200) {
                    flags[f] = (MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_JITTER_SHIMMER_VALID).toByte()
                    val offset = if ((f / 2) % 2 == 0) 0.6f else -0.6f
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 70.0f + offset)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.JITTER_PCT, f, 1.0f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.SHIMMER_PCT, f, 10.0f)
                }
            },
        )
        val agcShimmerSummary = engine.diagnose(
            DiagnosisInput(
                takeId = "agc_shimmer_only",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = shimmerOnlyUser,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L, agcSuspected = true),
                calibration = TestFeatureFixtures.defaultCalibration(includeFalsetto = false),
            )
        )
        assertTrue(Tier0Warning.SYS_AGC_SUSPECTED in agcShimmerSummary.tier0Warnings)
        assertFalse("Shimmer alone must be ignored under SYS_AGC_SUSPECTED", agcShimmerSummary.priorityIssues.any { it.ruleId == "VOC_STRAIN_HIGH" })

        // Jitter-only (>3.5) with AGC => MUST still fire
        val jitterOnlyUser = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 56.0f,
            perFrame = { f, soa, flags, n ->
                if (f >= 200) {
                    flags[f] = (MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_JITTER_SHIMMER_VALID).toByte()
                    val offset = if ((f / 2) % 2 == 0) 0.6f else -0.6f
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 70.0f + offset)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.JITTER_PCT, f, 4.5f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.SHIMMER_PCT, f, 1.0f)
                }
            },
        )
        val agcJitterSummary = engine.diagnose(
            DiagnosisInput(
                takeId = "agc_jitter_only",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = jitterOnlyUser,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L, agcSuspected = true),
                calibration = TestFeatureFixtures.defaultCalibration(includeFalsetto = false),
            )
        )
        assertTrue("Jitter alone must still fire VOC_STRAIN_HIGH under SYS_AGC_SUSPECTED", agcJitterSummary.priorityIssues.any { it.ruleId == "VOC_STRAIN_HIGH" })
        assertAllMessageParamsValid(agcJitterSummary)
    }

    @Test
    fun grooveVarianceHuskyDynFlatAndAdviceRulesFireCorrectly() {
        val frameCount = 400
        val phrases = listOf(
            PhraseBoundary(0, 100),
            PhraseBoundary(100, 200),
            PhraseBoundary(200, 300),
            PhraseBoundary(300, 400),
        )
        val guideNotes = listOf(
            GuideNote(0, 100, 60, MwNoteFlags.HIGH_CONF_NUANCE_ELIGIBLE, 60.0f, 0.9f),
        )

        // 1. OPT_GROOVE_LAIDBACK (+40ms consistent lag) + DYN_FLAT_CONTRAST (range < 6 dB) + OPT_HUSKY_TIMBRE (mid HNR 14 vs chest 18 => -4 dB) + ADV_REF_VIBRATO + ADV_REF_SCOOP
        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            sourceType = 1,
            phrases = phrases,
            guideNotes = guideNotes,
            vibratoSpans = listOf(VibratoSpan(0, 50, 95, 5.5f, 35.0f)),
            scoopSpans = listOf(ScoopSpan(0, 0, 15, 65.0f)),
            defaultF0 = 60.0f,
            defaultFlux = 0.0f,
            perFrame = { f, soa, _, n ->
                if (f % 100 == 20) TestFeatureFixtures.setCh(soa, n, MwChannel.SPECTRAL_FLUX, f, 10.0f)
            },
        )
        val laidbackUser = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 60.0f,
            defaultRms = -20.0f,
            defaultHnr = 14.0f,
            defaultFlux = 0.0f,
            perFrame = { f, soa, _, n ->
                if (f % 100 == 24) TestFeatureFixtures.setCh(soa, n, MwChannel.SPECTRAL_FLUX, f, 10.0f) // +40ms
            },
        )
        val laidbackSummary = engine.diagnose(
            DiagnosisInput(
                takeId = "groove_laidback",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = laidbackUser,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L),
                reference = DiagnosisReferenceInput.Present("song_1", ref),
                calibration = TestFeatureFixtures.defaultCalibration(chestHnr = 18.0f),
            )
        )
        assertEquals(SingingMode.KARAOKE, laidbackSummary.mode)
        assertTrue(laidbackSummary.priorityIssues.any { it.ruleId == "DYN_FLAT_CONTRAST" })
        assertTrue(laidbackSummary.timbreOptions.any { it.ruleId == "OPT_GROOVE_LAIDBACK" })
        assertTrue(laidbackSummary.timbreOptions.any { it.ruleId == "OPT_HUSKY_TIMBRE" })
        assertTrue(laidbackSummary.expressionAdvice.any { it.ruleId == "ADV_REF_VIBRATO" })
        assertTrue(laidbackSummary.expressionAdvice.any { it.ruleId == "ADV_REF_SCOOP" })
        assertAllMessageParamsValid(laidbackSummary)

        // 2. OPT_GROOVE_AHEAD (-40ms consistent lag)
        val aheadUser = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 60.0f,
            defaultFlux = 0.0f,
            perFrame = { f, soa, _, n ->
                if (f % 100 == 16) TestFeatureFixtures.setCh(soa, n, MwChannel.SPECTRAL_FLUX, f, 10.0f) // -40ms
            },
        )
        val aheadSummary = engine.diagnose(
            DiagnosisInput(
                takeId = "groove_ahead",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = aheadUser,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L),
                reference = DiagnosisReferenceInput.Present("song_1", ref),
                calibration = TestFeatureFixtures.defaultCalibration(),
            )
        )
        assertTrue(aheadSummary.timbreOptions.any { it.ruleId == "OPT_GROOVE_AHEAD" })
        assertAllMessageParamsValid(aheadSummary)

        // 3. RHY_HIGH_VARIANCE (lags: -80ms, +80ms, -80ms, +80ms => SD = 80ms >= 45ms)
        val highVarUser = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 60.0f,
            defaultFlux = 0.0f,
            perFrame = { f, soa, _, n ->
                val pIdx = f / 100
                val rel = f % 100
                val targetRel = if (pIdx % 2 == 0) 12 else 28 // -80ms vs +80ms relative to 20
                if (rel == targetRel) TestFeatureFixtures.setCh(soa, n, MwChannel.SPECTRAL_FLUX, f, 10.0f)
            },
        )
        val highVarSummary = engine.diagnose(
            DiagnosisInput(
                takeId = "rhy_high_var",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = highVarUser,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L),
                reference = DiagnosisReferenceInput.Present("song_1", ref),
                calibration = TestFeatureFixtures.defaultCalibration(),
            )
        )
        assertTrue(highVarSummary.priorityIssues.any { it.ruleId == "RHY_HIGH_VARIANCE" })
        assertAllMessageParamsValid(highVarSummary)
    }
    @Test
    fun singlePhraseStrainFailureDoesNotStripRecurringFalsettoPush() {
        val frameCount = 600
        val phrases = listOf(
            PhraseBoundary(0, 100),
            PhraseBoundary(100, 200),
            PhraseBoundary(200, 300),
            PhraseBoundary(300, 400),
            PhraseBoundary(400, 500),
            PhraseBoundary(500, 600),
        )
        // Uncalibrated falsetto fallback (includeFalsetto = false) where VOC_STRAIN_HIGH (>= p75)
        // and VOC_FALSETTO_PUSH (>= p85 with dropout + MAD > 45c) genuinely overlap!
        // Phrases 0..3: mid-range (MIDI 56) -> p75 < 73, p85 < 73
        // Phrase 4 (400..500): high (MIDI 73), jitter 4.5 (triggers VOC_STRAIN_HIGH on 1/2 high phrases -> fails repeat gate),
        //                      AND dropout (frames 440..448 unvoiced) + MAD > 45c + low CPP -> triggers VOC_FALSETTO_PUSH
        // Phrase 5 (500..600): high (MIDI 73), jitter 1.0 (no VOC_STRAIN_HIGH),
        //                      AND dropout (frames 540..548 unvoiced) + MAD > 45c + low CPP -> triggers VOC_FALSETTO_PUSH
        // Result: VOC_STRAIN_HIGH has 1 raw match (fails repeat gate); VOC_FALSETTO_PUSH has 2/2 matches -> MUST survive!
        val user = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            sourceType = 3,
            phrases = phrases,
            defaultF0 = 56.0f,
            defaultCpp = 14.0f,
            perFrame = { f, soa, flags, n ->
                if (f in 400 until 600) {
                    val isDropoutGap = (f in 440 until 448) || (f in 540 until 548)
                    if (isDropoutGap) {
                        flags[f] = 0
                        TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 0.0f)
                        TestFeatureFixtures.setCh(soa, n, MwChannel.VOICED_MASK, f, 0.0f)
                    } else {
                        flags[f] = (MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_JITTER_SHIMMER_VALID).toByte()
                        val offset = if ((f / 2) % 2 == 0) 0.65f else -0.65f
                        TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 73.0f + offset)
                        TestFeatureFixtures.setCh(soa, n, MwChannel.JITTER_PCT, f, if (f < 500) 4.5f else 1.0f)
                        TestFeatureFixtures.setCh(soa, n, MwChannel.SHIMMER_PCT, f, if (f < 500) 4.0f else 1.0f)
                        TestFeatureFixtures.setCh(soa, n, MwChannel.CPP_DB, f, 7.0f)
                    }
                }
            },
        )
        val summary = engine.diagnose(
            DiagnosisInput(
                takeId = "post_gate_mutual_excl",
                createdAtUtc = "2026-12-27T00:00:00Z",
                userFeatures = user,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 5000L),
                calibration = TestFeatureFixtures.defaultCalibration(includeFalsetto = false),
            ),
        )
        assertFalse(summary.priorityIssues.any { it.ruleId == "VOC_STRAIN_HIGH" })
        assertTrue(
            "VOC_FALSETTO_PUSH must survive when single-phrase VOC_STRAIN_HIGH failed repeat gate",
            summary.priorityIssues.any { it.ruleId == "VOC_FALSETTO_PUSH" },
        )
        assertAllMessageParamsValid(summary)
    }
}
