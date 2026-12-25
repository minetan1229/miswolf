package com.miswolf.domain.contracts

import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class ContractFixturesRoundTripTest {
    private val fixturesDir: File
        get() {
            val candidates = listOf(
                File("../contracts/v1/fixtures"),
                File("contracts/v1/fixtures"),
            )
            return candidates.first { it.isDirectory }
        }

    @Test
    fun diagnosisFixturesRoundTripStrict() {
        val names = listOf(
            "diagnosis_karaoke_pass.json",
            "diagnosis_solo_pass.json",
            "diagnosis_tier0_reject.json",
            "diagnosis_safety_suppress.json",
        )
        for (name in names) {
            val raw = File(fixturesDir, name).readText()
            val decoded = ContractJson.strict.decodeFromString<DiagnosisSummaryDto>(raw)
            val reencoded = ContractJson.strict.encodeToString(decoded)
            val redecoded = ContractJson.strict.decodeFromString<DiagnosisSummaryDto>(reencoded)
            assertEquals("Round-trip mismatch for $name", decoded, redecoded)
        }
    }

    @Test
    fun diagnosisV1CompatDefaultsEmptyAdviceAndZeroStartFrame() {
        val raw = File(fixturesDir, "diagnosis_karaoke_v1_compat.json").readText()
        val decoded = ContractJson.strict.decodeFromString<DiagnosisSummaryDto>(raw)
        assertTrue(decoded.expressionAdvice.isEmpty())
        assertEquals(0L, decoded.takeStartMediaFrame)
        assertEquals(-1, decoded.octaveShift)
    }

    @Test
    fun diagnosisSafetySuppressHasEmptyAdviceAndSuppressedNote() {
        val raw = File(fixturesDir, "diagnosis_safety_suppress.json").readText()
        val decoded = ContractJson.strict.decodeFromString<DiagnosisSummaryDto>(raw)
        assertTrue(decoded.expressionAdvice.isEmpty())
        assertEquals(1, decoded.suppressedNotes.size)
        assertEquals("PIT_HIGH_FLAT", decoded.suppressedNotes[0].ruleId)
        assertEquals(480000L, decoded.takeStartMediaFrame)
    }

    @Test
    fun diagnosisSoloOmitsSongIdAndKaraokeMetrics() {
        val raw = File(fixturesDir, "diagnosis_solo_pass.json").readText()
        val decoded = ContractJson.strict.decodeFromString<DiagnosisSummaryDto>(raw)
        assertNull(decoded.songId)
        assertNull(decoded.karaokeMetrics)
    }

    @Test
    fun calibrationAndManifestFixturesRoundTrip() {
        val calRaw = File(fixturesDir, "calibration_profile_v1.json").readText()
        val cal = ContractJson.strict.decodeFromString<CalibrationProfileDto>(calRaw)
        assertEquals(cal, ContractJson.strict.decodeFromString<CalibrationProfileDto>(ContractJson.strict.encodeToString(cal)))

        val manRaw = File(fixturesDir, "model_manifest_umxhq.json").readText()
        val man = ContractJson.strict.decodeFromString<ModelManifestDto>(manRaw)
        assertEquals(ModelLicense.MIT, man.license)
        assertEquals(man, ContractJson.strict.decodeFromString<ModelManifestDto>(ContractJson.strict.encodeToString(man)))
    }

    @Test
    fun rejectsUnknownLicenseAndNonFiniteNumbers() {
        val badLicense = File(fixturesDir, "model_manifest_umxhq.json").readText()
            .replace("\"MIT\"", "\"GPL-3.0\"")
        try {
            ContractJson.strict.decodeFromString<ModelManifestDto>(badLicense)
            fail("Expected GPL-3.0 license to be rejected")
        } catch (_: SerializationException) {
            // expected
        }

        val badNan = File(fixturesDir, "diagnosis_solo_pass.json").readText()
            .replace("86.0", "NaN")
        try {
            ContractJson.strict.decodeFromString<DiagnosisSummaryDto>(badNan)
            fail("Expected NaN to be rejected")
        } catch (_: SerializationException) {
            // expected
        }
    }
}
