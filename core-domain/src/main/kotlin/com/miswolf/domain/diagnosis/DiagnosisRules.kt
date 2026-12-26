package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.BaselineSource
import com.miswolf.domain.contracts.FindingCategory
import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.ParamValue
import com.miswolf.domain.contracts.SingingMode
import com.miswolf.domain.contracts.SourceSpanDto
import com.miswolf.domain.contracts.Tier0Warning
import com.miswolf.domain.diagnosis.DiagnosisFormatting.midiToNoteName
import com.miswolf.domain.diagnosis.DiagnosisFormatting.round1
import com.miswolf.domain.diagnosis.DiagnosisFormatting.round2
import kotlin.math.abs

class VocStrainHighRule : DiagnosisRule {
    override val ruleId: String = "VOC_STRAIN_HIGH"
    override val category: FindingCategory = FindingCategory.PRIORITY
    override val tier: Int = 1
    override val priority: Int = 98
    override val scope: RuleScope = RuleScope.PHRASE
    override val requiresRef: Boolean = false
    override val isVocalSafetyLoad: Boolean = true
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.REQUIRED_OR_STRICT_SAFETY
    override val suppressedByWarnings: Set<Tier0Warning> = emptySet()

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        val eligible = ctx.phraseStats.filter { it.isHighRegister && !it.isFalsettoRegister }
        if (eligible.isEmpty()) return emptyList()

        val hasAgc = Tier0Warning.SYS_AGC_SUSPECTED in ctx.warningSet
        val isCalibrated = ctx.baseline.source == BaselineSource.CALIBRATED
        val chestCppBaseline = ctx.baseline.chestCppMedianDb

        val findings = ArrayList<RuleFinding>()
        for (p in eligible) {
            if (!p.hasJitterShimmerValid) continue
            val wobble = p.jitterMaxPct > 3.5 || (!hasAgc && p.shimmerMaxPct > 7.0)
            if (!wobble) continue

            val unstable = if (isCalibrated && chestCppBaseline != null) {
                p.cppMedianDb < chestCppBaseline - 2.5 || p.madCent > 45.0
            } else {
                p.madCent > 45.0
            }
            if (!unstable) continue

            val stabilityDropPct = round1(((p.madCent - 20.0) / 0.8).coerceIn(0.0, 100.0))
            findings.add(
                RuleFinding(
                    ruleId = ruleId,
                    category = category,
                    tier = tier,
                    priority = priority,
                    isVocalSafetyLoad = isVocalSafetyLoad,
                    messageKey = "issue.voc_strain_high",
                    params = mapOf(
                        "note_name" to ParamValue.Str(midiToNoteName(p.f0MedianMidi)),
                        "stability_drop_pct" to ParamValue.Num(stabilityDropPct),
                    ),
                    startMs = p.startMs,
                    endMs = p.endMs,
                    isSongWide = false,
                    severityScore = maxOf(p.madCent, p.jitterMaxPct * 10.0),
                    phraseIndex = p.phraseIndex,
                    eligiblePhrases = eligible.size,
                )
            )
        }
        return findings
    }
}

class VocFalsettoPushRule : DiagnosisRule {
    override val ruleId: String = "VOC_FALSETTO_PUSH"
    override val category: FindingCategory = FindingCategory.PRIORITY
    override val tier: Int = 1
    override val priority: Int = 95
    override val scope: RuleScope = RuleScope.PHRASE
    override val requiresRef: Boolean = false
    override val isVocalSafetyLoad: Boolean = true
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.REQUIRED_OR_STRICT_SAFETY
    override val suppressedByWarnings: Set<Tier0Warning> = emptySet()

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        val falsettoBaseline = ctx.input.calibration?.falsettoBaseline
        val falsettoCppBaseline = ctx.baseline.falsettoCppMedianDb ?: falsettoBaseline?.cppMedianDb?.toDouble()
        val useCalibratedFalsetto = falsettoBaseline != null && falsettoCppBaseline != null

        val eligible = if (useCalibratedFalsetto) {
            ctx.phraseStats.filter { it.isFalsettoRegister }
        } else {
            ctx.phraseStats.filter { it.isUnCalibratedHigh85 }
        }
        if (eligible.isEmpty()) return emptyList()

        val findings = ArrayList<RuleFinding>()
        for (p in eligible) {
            val matched = if (useCalibratedFalsetto) {
                (p.cppMedianDb < falsettoCppBaseline!! - 3.0) && (p.madCent > 45.0 || p.hasDropout)
            } else {
                (p.madCent > 45.0) && p.hasDropout
            }
            if (!matched) continue

            val durationSec = round2((p.endMs - p.startMs) / 1000.0)
            findings.add(
                RuleFinding(
                    ruleId = ruleId,
                    category = category,
                    tier = tier,
                    priority = priority,
                    isVocalSafetyLoad = isVocalSafetyLoad,
                    messageKey = "issue.voc_falsetto_push",
                    params = mapOf(
                        "note_name" to ParamValue.Str(midiToNoteName(p.f0MedianMidi)),
                        "duration_sec" to ParamValue.Num(durationSec),
                    ),
                    startMs = p.startMs,
                    endMs = p.endMs,
                    isSongWide = false,
                    severityScore = p.madCent + if (p.hasDropout) 50.0 else 0.0,
                    phraseIndex = p.phraseIndex,
                    eligiblePhrases = eligible.size,
                )
            )
        }
        return findings
    }
}

class PitLandingUnstableRule : DiagnosisRule {
    override val ruleId: String = "PIT_LANDING_UNSTABLE"
    override val category: FindingCategory = FindingCategory.PRIORITY
    override val tier: Int = 1
    override val priority: Int = 88
    override val scope: RuleScope = RuleScope.PHRASE
    override val requiresRef: Boolean = false
    override val isVocalSafetyLoad: Boolean = false
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.NONE
    override val suppressedByWarnings: Set<Tier0Warning> = emptySet()

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        val eligible = ctx.phraseStats.filter { it.landingErrorAbsCent != null }
        if (eligible.isEmpty()) return emptyList()

        val findings = ArrayList<RuleFinding>()
        for (p in eligible) {
            val err = p.landingErrorAbsCent ?: continue
            if (err <= 40.0) continue

            findings.add(
                RuleFinding(
                    ruleId = ruleId,
                    category = category,
                    tier = tier,
                    priority = priority,
                    isVocalSafetyLoad = isVocalSafetyLoad,
                    messageKey = "issue.pit_landing_unstable",
                    params = mapOf(
                        "error_cent" to ParamValue.Num(round1(err)),
                        "phrase_count" to ParamValue.IntVal(1L),
                    ),
                    startMs = p.startMs,
                    endMs = p.endMs,
                    isSongWide = false,
                    severityScore = err,
                    phraseIndex = p.phraseIndex,
                    eligiblePhrases = eligible.size,
                )
            )
        }
        return findings
    }
}

class RhyHighVarianceRule : DiagnosisRule {
    override val ruleId: String = "RHY_HIGH_VARIANCE"
    override val category: FindingCategory = FindingCategory.PRIORITY
    override val tier: Int = 1
    override val priority: Int = 86
    override val scope: RuleScope = RuleScope.SONG_WIDE
    override val requiresRef: Boolean = true
    override val isVocalSafetyLoad: Boolean = false
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.NONE
    override val suppressedByWarnings: Set<Tier0Warning> = setOf(Tier0Warning.SYS_BT_MIC)

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        val align = ctx.alignment ?: return emptyList()
        if (align.rhythmLagSaturated || align.validRhythmPhrases < 2 || align.rhythmErrorSdMs < 45.0) {
            return emptyList()
        }
        return listOf(
            RuleFinding(
                ruleId = ruleId,
                category = category,
                tier = tier,
                priority = priority,
                isVocalSafetyLoad = isVocalSafetyLoad,
                messageKey = "issue.rhy_high_variance",
                params = mapOf(
                    "rhythm_sd_ms" to ParamValue.Num(round1(align.rhythmErrorSdMs)),
                ),
                startMs = 0L,
                endMs = ctx.totalDurationMs,
                isSongWide = true,
                severityScore = align.rhythmErrorSdMs,
            )
        )
    }
}

class PitHighFlatRule : DiagnosisRule {
    override val ruleId: String = "PIT_HIGH_FLAT"
    override val category: FindingCategory = FindingCategory.PRIORITY
    override val tier: Int = 1
    override val priority: Int = 85
    override val scope: RuleScope = RuleScope.PHRASE
    override val requiresRef: Boolean = true
    override val isVocalSafetyLoad: Boolean = false
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.NONE
    override val suppressedByWarnings: Set<Tier0Warning> = emptySet()

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        val eligible = ctx.phraseStats.filter { it.isHighRegister && it.pitchErrorMedianCent != null }
        if (eligible.isEmpty()) return emptyList()

        val findings = ArrayList<RuleFinding>()
        for (p in eligible) {
            val err = p.pitchErrorMedianCent ?: continue
            if (err > -35.0) continue

            findings.add(
                RuleFinding(
                    ruleId = ruleId,
                    category = category,
                    tier = tier,
                    priority = priority,
                    isVocalSafetyLoad = isVocalSafetyLoad,
                    messageKey = "issue.pit_high_flat",
                    params = mapOf(
                        "note_name" to ParamValue.Str(midiToNoteName(p.f0MedianMidi)),
                        "median_error_cent" to ParamValue.Num(round1(err)),
                        "phrase_count" to ParamValue.IntVal(1L),
                    ),
                    startMs = p.startMs,
                    endMs = p.endMs,
                    isSongWide = false,
                    severityScore = abs(err),
                    phraseIndex = p.phraseIndex,
                    eligiblePhrases = eligible.size,
                )
            )
        }
        return findings
    }
}

class PitTailDropRule : DiagnosisRule {
    override val ruleId: String = "PIT_TAIL_DROP"
    override val category: FindingCategory = FindingCategory.PRIORITY
    override val tier: Int = 1
    override val priority: Int = 84
    override val scope: RuleScope = RuleScope.PHRASE
    override val requiresRef: Boolean = false
    override val isVocalSafetyLoad: Boolean = false
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.NONE
    override val suppressedByWarnings: Set<Tier0Warning> = emptySet()

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        val eligible = ctx.phraseStats.filter { p ->
            p.tailDeltaCent != null &&
                (ctx.mode != SingingMode.KARAOKE || (p.refTailDeltaCent != null && p.refTailDeltaCent > -25.0))
        }
        if (eligible.isEmpty()) return emptyList()

        val findings = ArrayList<RuleFinding>()
        for (p in eligible) {
            val delta = p.tailDeltaCent ?: continue
            if (delta <= -150.0 || delta > -35.0) continue

            findings.add(
                RuleFinding(
                    ruleId = ruleId,
                    category = category,
                    tier = tier,
                    priority = priority,
                    isVocalSafetyLoad = isVocalSafetyLoad,
                    messageKey = "issue.pit_tail_drop",
                    params = mapOf(
                        "tail_ms" to ParamValue.IntVal(p.tailFrames * 10L),
                        "drop_cent" to ParamValue.Num(round1(delta)),
                        "phrase_count" to ParamValue.IntVal(1L),
                    ),
                    startMs = p.startMs,
                    endMs = p.endMs,
                    isSongWide = false,
                    severityScore = abs(delta),
                    phraseIndex = p.phraseIndex,
                    eligiblePhrases = eligible.size,
                )
            )
        }
        return findings
    }
}

class PitHighSharpRule : DiagnosisRule {
    override val ruleId: String = "PIT_HIGH_SHARP"
    override val category: FindingCategory = FindingCategory.PRIORITY
    override val tier: Int = 1
    override val priority: Int = 82
    override val scope: RuleScope = RuleScope.PHRASE
    override val requiresRef: Boolean = true
    override val isVocalSafetyLoad: Boolean = false
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.NONE
    override val suppressedByWarnings: Set<Tier0Warning> = emptySet()

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        val eligible = ctx.phraseStats.filter { it.isHighRegister && it.pitchErrorMedianCent != null }
        if (eligible.isEmpty()) return emptyList()

        val findings = ArrayList<RuleFinding>()
        for (p in eligible) {
            val err = p.pitchErrorMedianCent ?: continue
            if (err < 35.0) continue

            findings.add(
                RuleFinding(
                    ruleId = ruleId,
                    category = category,
                    tier = tier,
                    priority = priority,
                    isVocalSafetyLoad = isVocalSafetyLoad,
                    messageKey = "issue.pit_high_sharp",
                    params = mapOf(
                        "note_name" to ParamValue.Str(midiToNoteName(p.f0MedianMidi)),
                        "median_error_cent" to ParamValue.Num(round1(err)),
                        "phrase_count" to ParamValue.IntVal(1L),
                    ),
                    startMs = p.startMs,
                    endMs = p.endMs,
                    isSongWide = false,
                    severityScore = abs(err),
                    phraseIndex = p.phraseIndex,
                    eligiblePhrases = eligible.size,
                )
            )
        }
        return findings
    }
}

class VocFalsettoAiryRule : DiagnosisRule {
    override val ruleId: String = "VOC_FALSETTO_AIRY"
    override val category: FindingCategory = FindingCategory.PRIORITY
    override val tier: Int = 2
    override val priority: Int = 78
    override val scope: RuleScope = RuleScope.PHRASE
    override val requiresRef: Boolean = false
    override val isVocalSafetyLoad: Boolean = false
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.OPTIONAL_DEMOTE
    override val suppressedByWarnings: Set<Tier0Warning> = setOf(
        Tier0Warning.SYS_HIGH_NOISE,
        Tier0Warning.SYS_AGC_SUSPECTED,
        Tier0Warning.SYS_HPF_SUSPECTED,
        Tier0Warning.SYS_BT_MIC,
    )

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        if (ctx.baseline.source == BaselineSource.FALLBACK) return emptyList()

        val baseHnr = ctx.baseline.falsettoHnrMedianDb
            ?: ctx.baseline.chestHnrMedianDb
            ?: ctx.baseline.midHnrMedianDb
            ?: return emptyList()
        val midRmsBaseline = ctx.baseline.chestRmsMedianDbfs
            ?: ctx.baseline.midRmsMedianDbfs
            ?: return emptyList()

        val hasFalsettoBaseline = ctx.input.calibration?.falsettoBaseline != null
        val eligible = ctx.phraseStats.filter { p ->
            val inRegister = if (hasFalsettoBaseline) p.isFalsettoRegister else p.isUnCalibratedHigh85
            val notRefWhisper = ctx.mode != SingingMode.KARAOKE ||
                p.refRmsDeltaFromMidDb == null ||
                p.refRmsDeltaFromMidDb > -6.0
            inRegister && notRefWhisper
        }
        if (eligible.isEmpty()) return emptyList()

        val demote = !hasFalsettoBaseline || ctx.soloMetrics.pitchStabilityScore >= 75.0
        val outCategory = if (demote) FindingCategory.TIMBRE else FindingCategory.PRIORITY
        val outMessageKey = if (demote) "timbre.falsetto_airy_opt" else "issue.voc_falsetto_airy"

        val findings = ArrayList<RuleFinding>()
        for (p in eligible) {
            if (p.hasDropout || p.madCent > 45.0) continue
            val rmsDeltaDb = p.rmsMedianDbfs - midRmsBaseline
            if (p.hnrMedianDb >= baseHnr - 4.0 || rmsDeltaDb >= -8.0) continue

            findings.add(
                RuleFinding(
                    ruleId = ruleId,
                    category = outCategory,
                    tier = tier,
                    priority = priority,
                    isVocalSafetyLoad = isVocalSafetyLoad,
                    messageKey = outMessageKey,
                    params = mapOf(
                        "rms_delta_db" to ParamValue.Num(round1(rmsDeltaDb)),
                    ),
                    startMs = p.startMs,
                    endMs = p.endMs,
                    isSongWide = false,
                    severityScore = abs(rmsDeltaDb),
                    phraseIndex = p.phraseIndex,
                    eligiblePhrases = eligible.size,
                )
            )
        }
        return findings
    }
}

class DynFlatContrastRule : DiagnosisRule {
    override val ruleId: String = "DYN_FLAT_CONTRAST"
    override val category: FindingCategory = FindingCategory.PRIORITY
    override val tier: Int = 2
    override val priority: Int = 72
    override val scope: RuleScope = RuleScope.SONG_WIDE
    override val requiresRef: Boolean = false
    override val isVocalSafetyLoad: Boolean = false
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.NONE
    override val suppressedByWarnings: Set<Tier0Warning> = setOf(
        Tier0Warning.SYS_HIGH_NOISE,
        Tier0Warning.SYS_AGC_SUSPECTED,
        Tier0Warning.SYS_BT_MIC,
    )

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        val rangeDb = ctx.soloMetrics.dynamicsRangeDb
        if (rangeDb >= 6.0) return emptyList()

        return listOf(
            RuleFinding(
                ruleId = ruleId,
                category = category,
                tier = tier,
                priority = priority,
                isVocalSafetyLoad = isVocalSafetyLoad,
                messageKey = "issue.dyn_flat_contrast",
                params = mapOf(
                    "dynamics_range_db" to ParamValue.Num(round1(rangeDb)),
                ),
                startMs = 0L,
                endMs = ctx.totalDurationMs,
                isSongWide = true,
                severityScore = (6.0 - rangeDb).coerceAtLeast(0.0),
            )
        )
    }
}

class ProCoreMuddyRule : DiagnosisRule {
    override val ruleId: String = "PRO_CORE_MUDDY"
    override val category: FindingCategory = FindingCategory.PRIORITY
    override val tier: Int = 2
    override val priority: Int = 70
    override val scope: RuleScope = RuleScope.PHRASE
    override val requiresRef: Boolean = false
    override val isVocalSafetyLoad: Boolean = false
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.OPTIONAL_DEMOTE
    override val suppressedByWarnings: Set<Tier0Warning> = setOf(
        Tier0Warning.SYS_HIGH_NOISE,
        Tier0Warning.SYS_HPF_SUSPECTED,
        Tier0Warning.SYS_BT_MIC,
    )

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        if (ctx.baseline.source == BaselineSource.FALLBACK) return emptyList()
        val midCore = ctx.baseline.midCoreMedianDb ?: return emptyList()
        val eligible = ctx.phraseStats
        if (eligible.isEmpty()) return emptyList()

        val demote = ctx.baseline.source == BaselineSource.AUTO_INFERRED
        val outCategory = if (demote) FindingCategory.TIMBRE else FindingCategory.PRIORITY
        val outMessageKey = if (demote) "timbre.core_soft" else "issue.pro_core_muddy"

        val findings = ArrayList<RuleFinding>()
        for (p in eligible) {
            val coreDeltaDb = p.coreMedianDb - midCore
            if (coreDeltaDb >= -4.0 || p.coreMedianDb >= -14.0) continue

            findings.add(
                RuleFinding(
                    ruleId = ruleId,
                    category = outCategory,
                    tier = tier,
                    priority = priority,
                    isVocalSafetyLoad = isVocalSafetyLoad,
                    messageKey = outMessageKey,
                    params = mapOf(
                        "core_delta_db" to ParamValue.Num(round1(coreDeltaDb)),
                    ),
                    startMs = p.startMs,
                    endMs = p.endMs,
                    isSongWide = false,
                    severityScore = abs(coreDeltaDb),
                    phraseIndex = p.phraseIndex,
                    eligiblePhrases = eligible.size,
                )
            )
        }
        return findings
    }
}

class OptGrooveLaidbackRule : DiagnosisRule {
    override val ruleId: String = "OPT_GROOVE_LAIDBACK"
    override val category: FindingCategory = FindingCategory.TIMBRE
    override val tier: Int = 3
    override val priority: Int = 45
    override val scope: RuleScope = RuleScope.SONG_WIDE
    override val requiresRef: Boolean = true
    override val isVocalSafetyLoad: Boolean = false
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.NONE
    override val suppressedByWarnings: Set<Tier0Warning> = setOf(Tier0Warning.SYS_BT_MIC)

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        val align = ctx.alignment ?: return emptyList()
        if (align.rhythmLagSaturated || align.validRhythmPhrases < 2) return emptyList()
        if (align.rhythmErrorMeanMs !in 25.0..85.0 || align.rhythmErrorSdMs >= 25.0) return emptyList()

        return listOf(
            RuleFinding(
                ruleId = ruleId,
                category = category,
                tier = tier,
                priority = priority,
                isVocalSafetyLoad = isVocalSafetyLoad,
                messageKey = "timbre.groove_laidback",
                params = mapOf(
                    "rhythm_mean_ms" to ParamValue.Num(round1(align.rhythmErrorMeanMs)),
                    "rhythm_sd_ms" to ParamValue.Num(round1(align.rhythmErrorSdMs)),
                ),
                startMs = 0L,
                endMs = ctx.totalDurationMs,
                isSongWide = true,
                severityScore = abs(align.rhythmErrorMeanMs),
            )
        )
    }
}

class OptGrooveAheadRule : DiagnosisRule {
    override val ruleId: String = "OPT_GROOVE_AHEAD"
    override val category: FindingCategory = FindingCategory.TIMBRE
    override val tier: Int = 3
    override val priority: Int = 44
    override val scope: RuleScope = RuleScope.SONG_WIDE
    override val requiresRef: Boolean = true
    override val isVocalSafetyLoad: Boolean = false
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.NONE
    override val suppressedByWarnings: Set<Tier0Warning> = setOf(Tier0Warning.SYS_BT_MIC)

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        val align = ctx.alignment ?: return emptyList()
        if (align.rhythmLagSaturated || align.validRhythmPhrases < 2) return emptyList()
        if (align.rhythmErrorMeanMs !in -85.0..-25.0 || align.rhythmErrorSdMs >= 25.0) return emptyList()

        return listOf(
            RuleFinding(
                ruleId = ruleId,
                category = category,
                tier = tier,
                priority = priority,
                isVocalSafetyLoad = isVocalSafetyLoad,
                messageKey = "timbre.groove_ahead",
                params = mapOf(
                    "rhythm_mean_ms" to ParamValue.Num(round1(align.rhythmErrorMeanMs)),
                    "rhythm_sd_ms" to ParamValue.Num(round1(align.rhythmErrorSdMs)),
                ),
                startMs = 0L,
                endMs = ctx.totalDurationMs,
                isSongWide = true,
                severityScore = abs(align.rhythmErrorMeanMs),
            )
        )
    }
}

class OptHuskyTimbreRule : DiagnosisRule {
    override val ruleId: String = "OPT_HUSKY_TIMBRE"
    override val category: FindingCategory = FindingCategory.TIMBRE
    override val tier: Int = 3
    override val priority: Int = 40
    override val scope: RuleScope = RuleScope.SONG_WIDE
    override val requiresRef: Boolean = false
    override val isVocalSafetyLoad: Boolean = false
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.OPTIONAL_DEMOTE
    override val suppressedByWarnings: Set<Tier0Warning> = setOf(
        Tier0Warning.SYS_HIGH_NOISE,
        Tier0Warning.SYS_HPF_SUSPECTED,
        Tier0Warning.SYS_BT_MIC,
    )

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        if (ctx.baseline.source == BaselineSource.FALLBACK) return emptyList()
        if (ctx.soloMetrics.pitchStabilityScore < 75.0) return emptyList()
        val midHnr = ctx.baseline.midHnrMedianDb ?: return emptyList()
        val baseHnr = ctx.baseline.chestHnrMedianDb ?: return emptyList()

        val deltaDb = midHnr - baseHnr
        if (deltaDb !in -6.0..-2.0) return emptyList()

        return listOf(
            RuleFinding(
                ruleId = ruleId,
                category = category,
                tier = tier,
                priority = priority,
                isVocalSafetyLoad = isVocalSafetyLoad,
                messageKey = "timbre.husky_stable",
                params = mapOf(
                    "stability_score" to ParamValue.Num(round1(ctx.soloMetrics.pitchStabilityScore)),
                    "hnr_delta_db" to ParamValue.Num(round1(deltaDb)),
                ),
                startMs = 0L,
                endMs = ctx.totalDurationMs,
                isSongWide = true,
                severityScore = abs(deltaDb),
            )
        )
    }
}

class OptCentroidLiftRule : DiagnosisRule {
    override val ruleId: String = "OPT_CENTROID_LIFT"
    override val category: FindingCategory = FindingCategory.TIMBRE
    override val tier: Int = 3
    override val priority: Int = 38
    override val scope: RuleScope = RuleScope.PHRASE
    override val requiresRef: Boolean = false
    override val isVocalSafetyLoad: Boolean = false
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.OPTIONAL_DEMOTE
    override val suppressedByWarnings: Set<Tier0Warning> = setOf(
        Tier0Warning.SYS_HIGH_NOISE,
        Tier0Warning.SYS_HPF_SUSPECTED,
        Tier0Warning.SYS_BT_MIC,
    )

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        if (ctx.baseline.source == BaselineSource.FALLBACK) return emptyList()
        val midCentroid = ctx.baseline.midCentroidMedianHz ?: return emptyList()
        val eligible = ctx.phraseStats.filter { it.isHighRegister }
        if (eligible.isEmpty()) return emptyList()

        val findings = ArrayList<RuleFinding>()
        for (p in eligible) {
            if (p.centroidMedianHz < midCentroid + 300.0 || p.centroidMedianHz < 2200.0) continue
            val deltaHz = p.centroidMedianHz - midCentroid

            findings.add(
                RuleFinding(
                    ruleId = ruleId,
                    category = category,
                    tier = tier,
                    priority = priority,
                    isVocalSafetyLoad = isVocalSafetyLoad,
                    messageKey = "timbre.centroid_lift",
                    params = mapOf(
                        "centroid_delta_hz" to ParamValue.Num(round1(deltaHz)),
                    ),
                    startMs = p.startMs,
                    endMs = p.endMs,
                    isSongWide = false,
                    severityScore = deltaHz,
                    phraseIndex = p.phraseIndex,
                    eligiblePhrases = eligible.size,
                )
            )
        }
        return findings
    }
}

class AdvRefVibratoRule : DiagnosisRule {
    override val ruleId: String = "ADV_REF_VIBRATO"
    override val category: FindingCategory = FindingCategory.EXPRESSION_ADVICE
    override val tier: Int = 4
    override val priority: Int = 20
    override val scope: RuleScope = RuleScope.PHRASE
    override val requiresRef: Boolean = true
    override val isVocalSafetyLoad: Boolean = false
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.NONE
    override val suppressedByWarnings: Set<Tier0Warning> = setOf(
        Tier0Warning.SYS_HIGH_NOISE,
        Tier0Warning.SYS_AGC_SUSPECTED,
        Tier0Warning.SYS_BT_MIC,
        Tier0Warning.SYS_CLIP_WARN,
        Tier0Warning.SYS_DISCONTINUITY_WARN,
    )

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        val refInput = ctx.input.reference as? DiagnosisReferenceInput.Present ?: return emptyList()
        val align = ctx.alignment ?: return emptyList()
        val ref = refInput.features
        val user = ctx.input.userFeatures
        val refSpans = ref.vibratoSpans
        if (refSpans.isEmpty()) return emptyList()

        val userSpans = user.vibratoSpans
        val takeStartFrame = align.takeStartFrame
        val alignedLen = align.alignedLen
        val tuningOffsetSt = ref.tuningOffsetCent.toDouble() / 100.0
        val octaveShiftSt = align.octaveShift * 12.0
        val voicedPrefixSum = ctx.voicedPrefixSum
        val userCenter = ctx.userCenterF0Aligned
        val frameCount = user.frameCount
        val scratch = ctx.scratch

        val findings = ArrayList<RuleFinding>()
        var uIdx = 0
        var cachedNoteIdx = -1
        var cachedMedianErr: Double? = null

        for (span in refSpans) {
            if (span.noteIndex !in ref.guideNotes.indices) continue
            val note = ref.guideNotes[span.noteIndex]
            if ((note.noteFlags and MwNoteFlags.HIGH_CONF_NUANCE_ELIGIBLE) == 0) continue

            val ns = note.startFrame - takeStartFrame
            val ne = note.endFrame - takeStartFrame
            if (ns < 0 || ne > alignedLen || ns >= ne) continue

            val ss = span.startFrame - takeStartFrame
            val se = span.endFrame - takeStartFrame
            if (ss < 0 || se > alignedLen || ss >= se) continue

            if (!hasRequiredVoicedOverlap(voicedPrefixSum, ns, ne)) continue
            val medianErr = if (span.noteIndex == cachedNoteIdx) {
                cachedMedianErr
            } else {
                val computed = computeNoteMedianErrorCent(
                    user = user,
                    userCenter = userCenter,
                    frameCount = frameCount,
                    ns = ns,
                    ne = ne,
                    refNoteMidi = note.medianMidiF32.toDouble(),
                    tuningOffsetSt = tuningOffsetSt,
                    octaveShiftSt = octaveShiftSt,
                    scratch = scratch,
                )
                cachedNoteIdx = span.noteIndex
                cachedMedianErr = computed
                computed
            } ?: continue
            if (!medianErr.isFinite() || abs(medianErr) > 50.0) continue

            while (uIdx < userSpans.size && userSpans[uIdx].endFrame <= ss) {
                uIdx++
            }
            var hasOverlap = false
            var probe = uIdx
            while (probe < userSpans.size && userSpans[probe].startFrame < se) {
                if (userSpans[probe].endFrame > ss) {
                    hasOverlap = true
                    break
                }
                probe++
            }
            if (hasOverlap) continue

            findings.add(
                RuleFinding(
                    ruleId = ruleId,
                    category = category,
                    tier = tier,
                    priority = priority,
                    isVocalSafetyLoad = isVocalSafetyLoad,
                    messageKey = "advice.ref_vibrato_tail",
                    params = mapOf(
                        "note_name" to ParamValue.Str(midiToNoteName(note.medianMidiF32.toDouble())),
                        "ref_rate_hz" to ParamValue.Num(round1(span.rateHz.toDouble())),
                        "ref_extent_cent" to ParamValue.Num(round1(span.extentCent.toDouble())),
                    ),
                    startMs = ss * 10L,
                    endMs = se * 10L,
                    isSongWide = false,
                    severityScore = span.extentCent.toDouble(),
                    sourceSpan = SourceSpanDto(
                        startMs = span.startFrame * 10L,
                        endMs = span.endFrame * 10L,
                        isSongWide = false,
                    ),
                )
            )
        }
        return findings
    }
}

class AdvRefScoopRule : DiagnosisRule {
    override val ruleId: String = "ADV_REF_SCOOP"
    override val category: FindingCategory = FindingCategory.EXPRESSION_ADVICE
    override val tier: Int = 4
    override val priority: Int = 18
    override val scope: RuleScope = RuleScope.PHRASE
    override val requiresRef: Boolean = true
    override val isVocalSafetyLoad: Boolean = false
    override val baselineRequirement: BaselineRequirement = BaselineRequirement.NONE
    override val suppressedByWarnings: Set<Tier0Warning> = setOf(
        Tier0Warning.SYS_HIGH_NOISE,
        Tier0Warning.SYS_AGC_SUSPECTED,
        Tier0Warning.SYS_BT_MIC,
        Tier0Warning.SYS_CLIP_WARN,
        Tier0Warning.SYS_DISCONTINUITY_WARN,
    )

    override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> {
        val refInput = ctx.input.reference as? DiagnosisReferenceInput.Present ?: return emptyList()
        val align = ctx.alignment ?: return emptyList()
        val ref = refInput.features
        val user = ctx.input.userFeatures
        val refSpans = ref.scoopSpans
        if (refSpans.isEmpty()) return emptyList()

        val userSpans = user.scoopSpans
        val takeStartFrame = align.takeStartFrame
        val alignedLen = align.alignedLen
        val tuningOffsetSt = ref.tuningOffsetCent.toDouble() / 100.0
        val octaveShiftSt = align.octaveShift * 12.0
        val voicedPrefixSum = ctx.voicedPrefixSum
        val userCenter = ctx.userCenterF0Aligned
        val frameCount = user.frameCount
        val scratch = ctx.scratch

        val findings = ArrayList<RuleFinding>()
        var uIdx = 0
        var cachedNoteIdx = -1
        var cachedMedianErr: Double? = null

        for (span in refSpans) {
            if (span.noteIndex !in ref.guideNotes.indices) continue
            val note = ref.guideNotes[span.noteIndex]
            if ((note.noteFlags and MwNoteFlags.HIGH_CONF_NUANCE_ELIGIBLE) == 0) continue

            val ns = note.startFrame - takeStartFrame
            val ne = note.endFrame - takeStartFrame
            if (ns < 0 || ne > alignedLen || ns >= ne) continue

            val ss = span.startFrame - takeStartFrame
            val se = span.endFrame - takeStartFrame
            if (ss < 0 || se > alignedLen || ss >= se) continue

            if (!hasRequiredVoicedOverlap(voicedPrefixSum, ns, ne)) continue
            val medianErr = if (span.noteIndex == cachedNoteIdx) {
                cachedMedianErr
            } else {
                val computed = computeNoteMedianErrorCent(
                    user = user,
                    userCenter = userCenter,
                    frameCount = frameCount,
                    ns = ns,
                    ne = ne,
                    refNoteMidi = note.medianMidiF32.toDouble(),
                    tuningOffsetSt = tuningOffsetSt,
                    octaveShiftSt = octaveShiftSt,
                    scratch = scratch,
                )
                cachedNoteIdx = span.noteIndex
                cachedMedianErr = computed
                computed
            } ?: continue
            if (!medianErr.isFinite() || abs(medianErr) > 50.0) continue

            while (uIdx < userSpans.size && userSpans[uIdx].endFrame <= ss) {
                uIdx++
            }
            var hasOverlap = false
            var probe = uIdx
            while (probe < userSpans.size && userSpans[probe].startFrame < se) {
                if (userSpans[probe].endFrame > ss) {
                    hasOverlap = true
                    break
                }
                probe++
            }
            if (hasOverlap) continue

            val positiveDepth = abs(span.depthCent.toDouble())
            findings.add(
                RuleFinding(
                    ruleId = ruleId,
                    category = category,
                    tier = tier,
                    priority = priority,
                    isVocalSafetyLoad = isVocalSafetyLoad,
                    messageKey = "advice.ref_scoop_onset",
                    params = mapOf(
                        "note_name" to ParamValue.Str(midiToNoteName(note.medianMidiF32.toDouble())),
                        "ref_depth_cent" to ParamValue.Num(round1(positiveDepth)),
                    ),
                    startMs = ss * 10L,
                    endMs = se * 10L,
                    isSongWide = false,
                    severityScore = positiveDepth,
                    sourceSpan = SourceSpanDto(
                        startMs = span.startFrame * 10L,
                        endMs = span.endFrame * 10L,
                        isSongWide = false,
                    ),
                )
            )
        }
        return findings
    }
}

private fun hasRequiredVoicedOverlap(voicedPrefixSum: IntArray, ns: Int, ne: Int): Boolean {
    if (ns < 0 || ne <= ns || ne >= voicedPrefixSum.size) return false
    val voicedFrames = voicedPrefixSum[ne] - voicedPrefixSum[ns]
    return voicedFrames.toDouble() / (ne - ns).toDouble() >= 0.50
}

private fun computeNoteMedianErrorCent(
    user: com.miswolf.domain.contracts.ExtractedFeaturesDto,
    userCenter: FloatArray,
    frameCount: Int,
    ns: Int,
    ne: Int,
    refNoteMidi: Double,
    tuningOffsetSt: Double,
    octaveShiftSt: Double,
    scratch: PhraseStatsScratch,
): Double? {
    val len = ne - ns
    if (len <= 0 || !refNoteMidi.isFinite()) return null
    val work = scratch.workFloats
    val cap = work.size
    var count = 0
    val f0Base = MwChannel.F0_MIDI * frameCount
    val refTargetAligned = refNoteMidi - tuningOffsetSt
    for (f in ns until ne) {
        if ((user.frameFlags[f].toInt() and MwFrameFlags.FLAG_VOICED) == 0) continue
        val uAligned = if (f < userCenter.size && userCenter[f] > 0f && userCenter[f].isFinite()) {
            // userCenterF0Aligned already includes (-tuningOffsetSt + octaveShiftSt).
            userCenter[f].toDouble()
        } else {
            val raw = user.soaFeatures[f0Base + f]
            if (!raw.isFinite() || raw <= 0f) continue
            raw.toDouble() - tuningOffsetSt + octaveShiftSt
        }
        val err = (uAligned - refTargetAligned) * 100.0
        if (err.isFinite() && count < cap) {
            work[count++] = err.toFloat()
        }
    }
    if (count == 0) return null
    val median = scratch.quickSelectMedian(count).toDouble()
    return if (median.isFinite()) median else null
}
