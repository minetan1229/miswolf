package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.DiagnosisSummaryDto
import com.miswolf.domain.contracts.ExpressionAdviceDto
import com.miswolf.domain.contracts.FindingCategory
import com.miswolf.domain.contracts.FindingDto
import com.miswolf.domain.contracts.ParamValue
import com.miswolf.domain.contracts.SourceSpanDto
import com.miswolf.domain.contracts.SuppressedNoteDto
import com.miswolf.domain.contracts.Tier0Status
import com.miswolf.domain.contracts.Tier0Warning
import com.miswolf.domain.diagnosis.DiagnosisFormatting.round1
import com.miswolf.domain.diagnosis.DiagnosisFormatting.round2

class DiagnosisEngine(
    rules: List<DiagnosisRule> = defaultRules(),
) {
    private val orderedRules: List<DiagnosisRule> = rules.sortedBy { it.ruleId }

    fun diagnose(input: DiagnosisInput): DiagnosisSummaryDto =
        diagnose(input, PhraseStatsScratch())

    fun diagnose(input: DiagnosisInput, scratch: PhraseStatsScratch): DiagnosisSummaryDto {
        // Step 1: Compute aligned bounds + voicedRmsMedianDbfs, run Tier-0 Guard.
        val bounds = CrossTrackAlignment.computeAlignedBounds(input.userFeatures, input.reference)
        val voicedRmsMedianDbfs = scratch.computeVoicedRmsMedianDbfs(input.userFeatures)
        val tier0 = Tier0Guard.evaluate(input, bounds.phrases, voicedRmsMedianDbfs)
        if (tier0.status == Tier0Status.REJECT) {
            return Tier0Guard.buildRejectSummary(input, tier0.rejectReason!!)
        }

        // Step 2: Cross-track alignment (Present only).
        val refPresent = input.reference as? DiagnosisReferenceInput.Present
        val alignment = if (refPresent != null) {
            CrossTrackAlignment.align(
                user = input.userFeatures,
                ref = refPresent,
                alignedPhrases = bounds.phrases,
                takeStartFrame = bounds.takeStartFrame,
                alignedLen = bounds.alignedLen,
                scratch = scratch,
            )
        } else {
            null
        }

        // Step 3: Build DiagnosisContext (PhraseStats + baseline resolution + metrics).
        val ctx = PhraseStatsBuilder.buildContext(
            input = input,
            tier0 = tier0,
            alignedPhrases = bounds.phrases,
            takeStartFrame = bounds.takeStartFrame,
            alignedLen = bounds.alignedLen,
            alignment = alignment,
            scratch = scratch,
        )

        // Step 4: Evaluate eligible rules deterministically (independent of input list order).
        val rawByRule = LinkedHashMap<String, List<RuleFinding>>()
        val ruleMeta = LinkedHashMap<String, DiagnosisRule>()
        for (rule in orderedRules) {
            if (rule.requiresRef && refPresent == null) continue
            if (rule.suppressedByWarnings.any { it in ctx.warningSet }) continue
            val produced = rule.evaluate(ctx)
            if (produced.isNotEmpty()) {
                rawByRule[rule.ruleId] = produced
                ruleMeta[rule.ruleId] = rule
            }
        }

        // Step 5 & 6: Symmetric repeat gate & song-wide promotion (PHRASE rules excluding EXPRESSION_ADVICE).
        val postGateFindings = ArrayList<RuleFinding>()
        for ((ruleId, ruleFindings) in rawByRule) {
            val rule = ruleMeta[ruleId]!!
            if (rule.scope == RuleScope.PHRASE && rule.category != FindingCategory.EXPRESSION_ADVICE) {
                val eligiblePhrases = ruleFindings.first().eligiblePhrases
                val matchedPhrases = ruleFindings.size
                if (eligiblePhrases <= 0 || matchedPhrases < 2) continue
                val ratio = matchedPhrases.toDouble() / eligiblePhrases.toDouble()
                if (ratio < 0.40) continue

                if (ratio >= 0.60) {
                    val rep = selectRepresentative(ruleFindings)
                    val mergedParams = LinkedHashMap(rep.params)
                    if ("phrase_count" in mergedParams) {
                        mergedParams["phrase_count"] = ParamValue.IntVal(matchedPhrases.toLong())
                    }
                    // Aggregate mean metrics factually across matchedPhrases for song-wide promotion
                    for (meanKey in PROMOTED_MEAN_PARAM_KEYS) {
                        if (meanKey in mergedParams) {
                            var sum = 0.0
                            var cnt = 0
                            for (f in ruleFindings) {
                                val v = (f.params[meanKey] as? ParamValue.Num)?.value
                                if (v != null && v.isFinite()) {
                                    sum += v
                                    cnt++
                                }
                            }
                            if (cnt > 0) {
                                mergedParams[meanKey] = ParamValue.Num(round1(sum / cnt))
                            }
                        }
                    }
                    if (ruleId == "VOC_FALSETTO_PUSH") {
                        val totalDurationSec = ruleFindings.sumOf { f ->
                            (f.params["duration_sec"] as? ParamValue.Num)?.value ?: ((f.endMs - f.startMs) / 1000.0)
                        }
                        mergedParams["duration_sec"] = ParamValue.Num(round2(totalDurationSec))
                    }
                    postGateFindings.add(
                        rep.copy(
                            params = mergedParams,
                            startMs = 0L,
                            endMs = ctx.totalDurationMs,
                            isSongWide = true,
                        )
                    )
                } else {
                    for (f in ruleFindings) {
                        if ("phrase_count" in f.params) {
                            val newParams = LinkedHashMap(f.params)
                            newParams["phrase_count"] = ParamValue.IntVal(matchedPhrases.toLong())
                            postGateFindings.add(f.copy(params = newParams))
                        } else {
                            postGateFindings.add(f)
                        }
                    }
                }
            } else {
                postGateFindings.addAll(ruleFindings)
            }
        }

        // Post-gate deterministic mutual exclusion between VOC_STRAIN_HIGH and VOC_FALSETTO_PUSH:
        // Executed AFTER the repeat gate so a non-recurring (single-phrase) VOC_STRAIN_HIGH match
        // cannot strip phrases from a legitimately recurring VOC_FALSETTO_PUSH finding.
        // Deterministic tie-breaker: when both survive the repeat gate on overlapping scope,
        // VOC_STRAIN_HIGH takes precedence over VOC_FALSETTO_PUSH.
        val survivingStrain = postGateFindings.filter { it.ruleId == "VOC_STRAIN_HIGH" }
        if (survivingStrain.isNotEmpty() && postGateFindings.any { it.ruleId == "VOC_FALSETTO_PUSH" }) {
            val strainSongWide = survivingStrain.any { it.isSongWide }
            val strainPhraseIndices = HashSet<Int>(survivingStrain.size * 2)
            for (s in survivingStrain) {
                if (s.phraseIndex >= 0) strainPhraseIndices.add(s.phraseIndex)
            }
            val removedAny = postGateFindings.removeAll { f ->
                if (f.ruleId != "VOC_FALSETTO_PUSH") {
                    false
                } else if (strainSongWide) {
                    true
                } else if (f.isSongWide) {
                    // Phrase-level strain does not erase a song-wide falsetto push unless strain is also song-wide.
                    false
                } else if (f.phraseIndex >= 0 && f.phraseIndex in strainPhraseIndices) {
                    true
                } else {
                    survivingStrain.any { s -> f.startMs < s.endMs && f.endMs > s.startMs }
                }
            }
            if (removedAny) {
                val remainingPhraseFalsetto = postGateFindings.filter {
                    it.ruleId == "VOC_FALSETTO_PUSH" && !it.isSongWide
                }
                if (remainingPhraseFalsetto.isNotEmpty()) {
                    val eligible = remainingPhraseFalsetto.first().eligiblePhrases
                    val remCount = remainingPhraseFalsetto.size
                    val remRatio = if (eligible > 0) remCount.toDouble() / eligible.toDouble() else 0.0
                    if (remCount < 2 || remRatio < 0.40) {
                        postGateFindings.removeAll { it.ruleId == "VOC_FALSETTO_PUSH" && !it.isSongWide }
                    } else {
                        for (idx in postGateFindings.indices) {
                            val item = postGateFindings[idx]
                            if (item.ruleId == "VOC_FALSETTO_PUSH" && !item.isSongWide && "phrase_count" in item.params) {
                                val updated = LinkedHashMap(item.params)
                                updated["phrase_count"] = ParamValue.IntVal(remCount.toLong())
                                postGateFindings[idx] = item.copy(params = updated)
                            }
                        }
                    }
                }
            }
        }

        // Step 7: Vocal safety cross-suppression (O(P log K) via merged sorted intervals).
        val hasStrainHigh = postGateFindings.any { it.ruleId == "VOC_STRAIN_HIGH" }
        var hasSongWideFalsettoPush = false
        val falsettoIntervalsRaw = ArrayList<RuleFinding>()
        for (f in postGateFindings) {
            if (f.ruleId == "VOC_FALSETTO_PUSH") {
                if (f.isSongWide) hasSongWideFalsettoPush = true
                falsettoIntervalsRaw.add(f)
            }
        }
        val hasFalsettoPush = falsettoIntervalsRaw.isNotEmpty()
        val mergedFalsettoStarts: LongArray
        val mergedFalsettoEnds: LongArray
        if (hasFalsettoPush && !hasSongWideFalsettoPush) {
            falsettoIntervalsRaw.sortBy { it.startMs }
            val starts = LongArray(falsettoIntervalsRaw.size)
            val ends = LongArray(falsettoIntervalsRaw.size)
            var mSize = 0
            for (fp in falsettoIntervalsRaw) {
                if (mSize == 0 || fp.startMs > ends[mSize - 1]) {
                    starts[mSize] = fp.startMs
                    ends[mSize] = fp.endMs
                    mSize++
                } else {
                    ends[mSize - 1] = maxOf(ends[mSize - 1], fp.endMs)
                }
            }
            mergedFalsettoStarts = starts.copyOf(mSize)
            mergedFalsettoEnds = ends.copyOf(mSize)
        } else {
            mergedFalsettoStarts = LongArray(0)
            mergedFalsettoEnds = LongArray(0)
        }

        val suppressedMap = LinkedHashMap<Pair<String, String>, SuppressedNoteDto>()
        val afterCrossSuppression = ArrayList<RuleFinding>(postGateFindings.size)
        for (f in postGateFindings) {
            if (hasStrainHigh && f.ruleId in STRAIN_SUPPRESSED_TARGETS) {
                val key = f.ruleId to "VOC_STRAIN_HIGH"
                suppressedMap.putIfAbsent(
                    key,
                    SuppressedNoteDto(
                        ruleId = f.ruleId,
                        messageKey = "suppress.strain_root_cause",
                        params = mapOf("primary_rule_id" to ParamValue.Str("VOC_STRAIN_HIGH")),
                    )
                )
                continue
            }
            if (hasFalsettoPush && f.ruleId in FALSETTO_SUPPRESSED_TARGETS) {
                val overlapsFalsetto = hasSongWideFalsettoPush || f.isSongWide ||
                    overlapsMergedIntervals(mergedFalsettoStarts, mergedFalsettoEnds, f.startMs, f.endMs)
                if (overlapsFalsetto) {
                    val key = f.ruleId to "VOC_FALSETTO_PUSH"
                    suppressedMap.putIfAbsent(
                        key,
                        SuppressedNoteDto(
                            ruleId = f.ruleId,
                            messageKey = "suppress.strain_root_cause",
                            params = mapOf("primary_rule_id" to ParamValue.Str("VOC_FALSETTO_PUSH")),
                        )
                    )
                    continue
                }
            }
            afterCrossSuppression.add(f)
        }

        val suppressedNotes = suppressedMap.values
            .sortedWith(
                compareBy<SuppressedNoteDto>(
                    { it.ruleId },
                    { it.messageKey },
                    { (it.params["primary_rule_id"] as? ParamValue.Str)?.value ?: "" },
                )
            )

        // Step 8: all_fired_rules (before top-N cap) & expression_advice suppression.
        val allFiredRules = afterCrossSuppression
        val suppressAdvice = (input.reference is DiagnosisReferenceInput.Absent) ||
            ctx.warningSet.any { it in ADVICE_SUPPRESS_WARNINGS } ||
            allFiredRules.any { it.isVocalSafetyLoad }

        val rawMain = allFiredRules.filter { it.category != FindingCategory.EXPRESSION_ADVICE }
        val rawAdvice = if (suppressAdvice) {
            emptyList()
        } else {
            allFiredRules.filter { it.category == FindingCategory.EXPRESSION_ADVICE }
        }

        // Step 9: 1,500ms anchor deduplication (O(F log F)).
        val dedupedMain = deduplicateByAnchor(rawMain)
        val dedupedAdvice = deduplicateByAnchor(rawAdvice)

        // Step 10: Deterministic sort & JSON cap (max 10 per category).
        val findingComparator = compareBy<RuleFinding>(
            { it.tier },
            { -it.priority },
            { it.ruleId },
            { it.startMs },
            { it.endMs },
            { it.phraseIndex },
        )
        val priorityIssues = dedupedMain
            .filter { it.category == FindingCategory.PRIORITY }
            .sortedWith(findingComparator)
            .take(MAX_FINDINGS_PER_CATEGORY)
            .map { it.toFindingDto() }

        val timbreOptions = dedupedMain
            .filter { it.category == FindingCategory.TIMBRE }
            .sortedWith(findingComparator)
            .take(MAX_FINDINGS_PER_CATEGORY)
            .map { it.toFindingDto() }

        val expressionAdvice = dedupedAdvice
            .map { it.toExpressionAdviceDto() }
            .sortedWith(
                compareBy<ExpressionAdviceDto>(
                    { it.tier },
                    { -it.priority },
                    { it.ruleId },
                    { it.sourceSpan.startMs },
                    { it.sourceSpan.endMs },
                )
            )
            .take(MAX_FINDINGS_PER_CATEGORY)

        return DiagnosisSummaryDto(
            takeId = input.takeId,
            songId = refPresent?.songId,
            createdAtUtc = input.createdAtUtc,
            mode = ctx.mode,
            baselineSource = ctx.baseline.source,
            tier0Status = tier0.status,
            tier0RejectReason = tier0.rejectReason,
            tier0Warnings = tier0.warnings,
            octaveShift = alignment?.octaveShift ?: 0,
            takeStartMediaFrame = refPresent?.takeStartMediaFrame ?: 0L,
            soloMetrics = ctx.soloMetrics,
            karaokeMetrics = ctx.karaokeMetrics,
            priorityIssues = priorityIssues,
            timbreOptions = timbreOptions,
            expressionAdvice = expressionAdvice,
            suppressedNotes = suppressedNotes,
        )
    }

    private fun overlapsMergedIntervals(
        starts: LongArray,
        ends: LongArray,
        queryStart: Long,
        queryEnd: Long,
    ): Boolean {
        if (starts.isEmpty() || queryStart >= queryEnd) return false
        // Find first interval with ends[idx] > queryStart
        var lo = 0
        var hi = ends.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (ends[mid] <= queryStart) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        return lo < starts.size && starts[lo] < queryEnd
    }

    private fun selectRepresentative(findings: List<RuleFinding>): RuleFinding =
        findings.minWith(
            compareBy<RuleFinding>(
                { -it.severityScore },
                { it.startMs },
                { it.endMs },
                { it.phraseIndex },
            )
        )

    private fun deduplicateByAnchor(findings: List<RuleFinding>): List<RuleFinding> {
        if (findings.isEmpty()) return emptyList()

        val result = ArrayList<RuleFinding>(findings.size)
        val nonSongWide = ArrayList<RuleFinding>(findings.size)
        for (f in findings) {
            if (f.isSongWide) {
                result.add(f)
            } else {
                nonSongWide.add(f)
            }
        }
        if (nonSongWide.isEmpty()) return result

        nonSongWide.sortWith(
            compareBy<RuleFinding>(
                { it.ruleId },
                { it.startMs },
                { -it.severityScore },
                { it.endMs },
                { it.phraseIndex },
            )
        )

        var anchorStartMs = nonSongWide[0].startMs
        var mergedEndMs = nonSongWide[0].endMs
        var mergedSourceEndMs = nonSongWide[0].sourceSpan?.endMs ?: -1L
        var rep = nonSongWide[0]

        for (i in 1 until nonSongWide.size) {
            val curr = nonSongWide[i]
            if (curr.ruleId == rep.ruleId && curr.startMs - anchorStartMs <= ANCHOR_DEDUP_MS) {
                mergedEndMs = maxOf(mergedEndMs, curr.endMs)
                if (curr.sourceSpan != null) {
                    mergedSourceEndMs = maxOf(mergedSourceEndMs, curr.sourceSpan.endMs)
                }
                if (curr.severityScore > rep.severityScore ||
                    (curr.severityScore == rep.severityScore && curr.startMs < rep.startMs)
                ) {
                    rep = curr
                }
            } else {
                result.add(finalizeMerged(rep, mergedEndMs, mergedSourceEndMs))
                anchorStartMs = curr.startMs
                mergedEndMs = curr.endMs
                mergedSourceEndMs = curr.sourceSpan?.endMs ?: -1L
                rep = curr
            }
        }
        result.add(finalizeMerged(rep, mergedEndMs, mergedSourceEndMs))
        return result
    }

    private fun finalizeMerged(rep: RuleFinding, mergedEndMs: Long, mergedSourceEndMs: Long): RuleFinding {
        val updatedSource = rep.sourceSpan?.let { sp ->
            if (mergedSourceEndMs >= sp.endMs) sp.copy(endMs = mergedSourceEndMs) else sp
        }
        return rep.copy(endMs = mergedEndMs, sourceSpan = updatedSource)
    }

    private fun RuleFinding.toFindingDto(): FindingDto = FindingDto(
        ruleId = ruleId,
        category = category,
        tier = tier,
        priority = priority,
        isVocalSafetyLoad = isVocalSafetyLoad,
        messageKey = messageKey,
        params = params,
        startMs = startMs,
        endMs = endMs,
        isSongWide = isSongWide,
    )

    private fun RuleFinding.toExpressionAdviceDto(): ExpressionAdviceDto = ExpressionAdviceDto(
        ruleId = ruleId,
        category = category,
        tier = tier,
        priority = priority,
        isVocalSafetyLoad = isVocalSafetyLoad,
        messageKey = messageKey,
        params = params,
        sourceSpan = sourceSpan ?: SourceSpanDto(
            startMs = startMs,
            endMs = endMs,
            isSongWide = isSongWide,
        ),
    )

    companion object {
        private const val ANCHOR_DEDUP_MS = 1500L
        private const val MAX_FINDINGS_PER_CATEGORY = 10

        private val STRAIN_SUPPRESSED_TARGETS = setOf(
            "PIT_HIGH_FLAT",
            "PIT_HIGH_SHARP",
            "OPT_CENTROID_LIFT",
        )

        private val FALSETTO_SUPPRESSED_TARGETS = setOf(
            "PIT_HIGH_FLAT",
            "PIT_HIGH_SHARP",
        )

        private val PROMOTED_MEAN_PARAM_KEYS = setOf(
            "error_cent",
            "median_error_cent",
            "drop_cent",
        )

        private val ADVICE_SUPPRESS_WARNINGS = setOf(
            Tier0Warning.SYS_HIGH_NOISE,
            Tier0Warning.SYS_BT_MIC,
            Tier0Warning.SYS_AGC_SUSPECTED,
            Tier0Warning.SYS_CLIP_WARN,
            Tier0Warning.SYS_DISCONTINUITY_WARN,
        )

        fun defaultRules(): List<DiagnosisRule> = listOf(
            VocStrainHighRule(),
            VocFalsettoPushRule(),
            PitLandingUnstableRule(),
            RhyHighVarianceRule(),
            PitHighFlatRule(),
            PitTailDropRule(),
            PitHighSharpRule(),
            VocFalsettoAiryRule(),
            DynFlatContrastRule(),
            ProCoreMuddyRule(),
            OptGrooveLaidbackRule(),
            OptGrooveAheadRule(),
            OptHuskyTimbreRule(),
            OptCentroidLiftRule(),
            AdvRefVibratoRule(),
            AdvRefScoopRule(),
        )
    }
}
