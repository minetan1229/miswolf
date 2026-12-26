package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.FindingCategory
import com.miswolf.domain.contracts.ParamValue
import com.miswolf.domain.contracts.PhraseBoundary
import com.miswolf.domain.contracts.Tier0Warning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AggregationAndDedupTest {

    private fun stubPhraseRule(
        ruleId: String,
        findings: List<RuleFinding>,
    ): DiagnosisRule = object : DiagnosisRule {
        override val ruleId: String = ruleId
        override val category: FindingCategory = FindingCategory.PRIORITY
        override val tier: Int = 1
        override val priority: Int = 80
        override val scope: RuleScope = RuleScope.PHRASE
        override val requiresRef: Boolean = false
        override val isVocalSafetyLoad: Boolean = false
        override val baselineRequirement: BaselineRequirement = BaselineRequirement.NONE
        override val suppressedByWarnings: Set<Tier0Warning> = emptySet()

        override fun evaluate(ctx: DiagnosisContext): List<RuleFinding> = findings
    }

    private fun makeFinding(
        ruleId: String,
        startMs: Long,
        endMs: Long,
        severityScore: Double,
        eligiblePhrases: Int,
        phraseIndex: Int = 0,
    ): RuleFinding = RuleFinding(
        ruleId = ruleId,
        category = FindingCategory.PRIORITY,
        tier = 1,
        priority = 80,
        isVocalSafetyLoad = false,
        messageKey = "issue.pit_tail_drop",
        params = mapOf(
            "tail_ms" to ParamValue.IntVal(150L),
            "drop_cent" to ParamValue.Num(-50.0),
            "phrase_count" to ParamValue.IntVal(1L),
        ),
        startMs = startMs,
        endMs = endMs,
        isSongWide = false,
        severityScore = severityScore,
        phraseIndex = phraseIndex,
        eligiblePhrases = eligiblePhrases,
    )

    private fun baseInput(frameCount: Int = 1000): DiagnosisInput {
        val phrases = listOf(PhraseBoundary(0, frameCount))
        val user = TestFeatureFixtures.buildFeatures(frameCount = frameCount, phrases = phrases)
        return DiagnosisInput(
            takeId = "agg_dedup_take",
            createdAtUtc = "2026-12-26T00:00:00Z",
            userFeatures = user,
            tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = frameCount * 10L),
            calibration = TestFeatureFixtures.defaultCalibration(),
        )
    }

    @Test
    fun symmetricRepeatGateBoundaries() {
        val ruleId = "TEST_GATE"
        // 1 of 4 (25%) -> excluded
        val oneOfFour = DiagnosisEngine(
            listOf(stubPhraseRule(ruleId, listOf(makeFinding(ruleId, 0, 500, 10.0, eligiblePhrases = 4))))
        ).diagnose(baseInput())
        assertTrue(oneOfFour.priorityIssues.isEmpty())

        // 1 of 2 (50% but count < 2) -> excluded
        val oneOfTwo = DiagnosisEngine(
            listOf(stubPhraseRule(ruleId, listOf(makeFinding(ruleId, 0, 500, 10.0, eligiblePhrases = 2))))
        ).diagnose(baseInput())
        assertTrue(oneOfTwo.priorityIssues.isEmpty())

        // 2 of 6 (33.3% < 40%) -> excluded
        val twoOfSix = DiagnosisEngine(
            listOf(
                stubPhraseRule(
                    ruleId,
                    listOf(
                        makeFinding(ruleId, 0, 500, 10.0, eligiblePhrases = 6, phraseIndex = 0),
                        makeFinding(ruleId, 3000, 3500, 12.0, eligiblePhrases = 6, phraseIndex = 1),
                    ),
                )
            )
        ).diagnose(baseInput())
        assertTrue(twoOfSix.priorityIssues.isEmpty())

        // 2 of 5 (40.0%) -> kept (not song-wide)
        val twoOfFive = DiagnosisEngine(
            listOf(
                stubPhraseRule(
                    ruleId,
                    listOf(
                        makeFinding(ruleId, 0, 500, 10.0, eligiblePhrases = 5, phraseIndex = 0),
                        makeFinding(ruleId, 3000, 3500, 12.0, eligiblePhrases = 5, phraseIndex = 1),
                    ),
                )
            )
        ).diagnose(baseInput())
        assertEquals(2, twoOfFive.priorityIssues.size)
        assertTrue(twoOfFive.priorityIssues.all { !it.isSongWide })
        assertTrue(twoOfFive.priorityIssues.all { it.params["phrase_count"] == ParamValue.IntVal(2L) })
    }

    @Test
    fun songWidePromotionAt60Percent() {
        val ruleId = "TEST_PROMOTE"
        val input = baseInput(frameCount = 1200) // totalDurationMs = 12_000ms
        val threeOfFive = DiagnosisEngine(
            listOf(
                stubPhraseRule(
                    ruleId,
                    listOf(
                        makeFinding(ruleId, 1000, 1500, 10.0, eligiblePhrases = 5, phraseIndex = 0),
                        makeFinding(ruleId, 4000, 4500, 25.0, eligiblePhrases = 5, phraseIndex = 1),
                        makeFinding(ruleId, 7000, 7500, 15.0, eligiblePhrases = 5, phraseIndex = 2),
                    ),
                )
            )
        ).diagnose(input)

        assertEquals(1, threeOfFive.priorityIssues.size)
        val promoted = threeOfFive.priorityIssues[0]
        assertTrue(promoted.isSongWide)
        assertEquals(0L, promoted.startMs)
        assertEquals(12_000L, promoted.endMs)
        assertEquals(ParamValue.IntVal(3L), promoted.params["phrase_count"])
    }

    @Test
    fun anchorDedupWithin1500MsMergesAndBeyondStaysSeparate() {
        val ruleId = "TEST_DEDUP"
        // Case 1: gap == 1500ms => merged into 1, endMs = max, higher severityScore wins
        val merged = DiagnosisEngine(
            listOf(
                stubPhraseRule(
                    ruleId,
                    listOf(
                        makeFinding(ruleId, 1000, 1400, severityScore = 10.0, eligiblePhrases = 5, phraseIndex = 0),
                        makeFinding(ruleId, 2500, 3200, severityScore = 30.0, eligiblePhrases = 5, phraseIndex = 1),
                    ),
                )
            )
        ).diagnose(baseInput())
        assertEquals(1, merged.priorityIssues.size)
        assertEquals(2500L, merged.priorityIssues[0].startMs)
        assertEquals(3200L, merged.priorityIssues[0].endMs)
        assertFalse(merged.priorityIssues[0].isSongWide)

        // Case 2: tie severityScore within 1500ms => earliest startMs wins, endMs = max
        val tie = DiagnosisEngine(
            listOf(
                stubPhraseRule(
                    ruleId,
                    listOf(
                        makeFinding(ruleId, 1000, 1400, severityScore = 20.0, eligiblePhrases = 5, phraseIndex = 0),
                        makeFinding(ruleId, 2000, 2900, severityScore = 20.0, eligiblePhrases = 5, phraseIndex = 1),
                    ),
                )
            )
        ).diagnose(baseInput())
        assertEquals(1, tie.priorityIssues.size)
        assertEquals(1000L, tie.priorityIssues[0].startMs)
        assertEquals(2900L, tie.priorityIssues[0].endMs)

        // Case 3: gap == 1501ms (> 1500ms) => stays separate (2 findings)
        val separate = DiagnosisEngine(
            listOf(
                stubPhraseRule(
                    ruleId,
                    listOf(
                        makeFinding(ruleId, 1000, 1400, severityScore = 10.0, eligiblePhrases = 5, phraseIndex = 0),
                        makeFinding(ruleId, 2501, 3200, severityScore = 30.0, eligiblePhrases = 5, phraseIndex = 1),
                    ),
                )
            )
        ).diagnose(baseInput())
        assertEquals(2, separate.priorityIssues.size)
        assertEquals(1000L, separate.priorityIssues[0].startMs)
        assertEquals(2501L, separate.priorityIssues[1].startMs)
    }
}
