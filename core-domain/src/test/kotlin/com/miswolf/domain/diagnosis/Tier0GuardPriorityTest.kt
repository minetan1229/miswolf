package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.PhraseBoundary
import com.miswolf.domain.contracts.Tier0RejectReason
import com.miswolf.domain.contracts.Tier0Status
import org.junit.Assert.assertEquals
import org.junit.Test

class Tier0GuardPriorityTest {

    @Test
    fun zeroVoicedDurationWithSmallDiscontinuityRejectsAsInsufficientVoiced() {
        val input = DiagnosisInput(
            takeId = "take-zero-voiced",
            createdAtUtc = "2026-12-27T00:00:00Z",
            userFeatures = TestFeatureFixtures.buildFeatures(
                frameCount = 200,
                phrases = emptyList(),
                defaultRms = -50.0f,
                defaultFlags = 0,
            ),
            tier0Input = TestFeatureFixtures.defaultTier0(
                nonFiniteCount = 0L,
                rawClipRatio = 0.0f,
                discontinuitySamples = 16L, // Small glitch below 9600-sample hard reject
                voicedDurationMs = 0L,
                clipRatioVoiced = 0.0f,
            ),
            reference = DiagnosisReferenceInput.Absent,
        )

        val outcome = Tier0Guard.evaluate(input, emptyList(), -50.0f)

        assertEquals(Tier0Status.REJECT, outcome.status)
        assertEquals(Tier0RejectReason.SYS_INSUFFICIENT_VOICED_DATA, outcome.rejectReason)
    }

    @Test
    fun highDiscontinuityStillRejectsWhenVoicedDurationIsSufficient() {
        val phrases = listOf(PhraseBoundary(0, 800))
        val input = DiagnosisInput(
            takeId = "take-high-disc",
            createdAtUtc = "2026-12-27T00:00:00Z",
            userFeatures = TestFeatureFixtures.buildFeatures(
                frameCount = 800,
                phrases = phrases,
                defaultRms = -20.0f,
                defaultFlags = MwFrameFlags.FLAG_VOICED,
            ),
            tier0Input = TestFeatureFixtures.defaultTier0(
                nonFiniteCount = 0L,
                rawClipRatio = 0.0f,
                discontinuitySamples = 48_000L,
                voicedDurationMs = 8_000L,
                clipRatioVoiced = 0.0f,
            ),
            reference = DiagnosisReferenceInput.Absent,
        )

        val outcome = Tier0Guard.evaluate(input, phrases, -20.0f)

        assertEquals(Tier0Status.REJECT, outcome.status)
        assertEquals(Tier0RejectReason.SYS_DISCONTINUITY_REJECT, outcome.rejectReason)
    }
}
