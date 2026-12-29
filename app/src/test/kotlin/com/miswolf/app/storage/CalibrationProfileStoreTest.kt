package com.miswolf.app.storage

import com.miswolf.domain.contracts.VoiceBaselineDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CalibrationProfileStoreTest {

    @Test
    fun negativeLatencyAndBaselinesRoundTripAndMapToDto() {
        val tempDir = Files.createTempDirectory("miswolf_cal_store_test").toFile()
        try {
            val file = File(tempDir, "calibration_profiles.json")
            val store = JsonFileCalibrationProfileStore(file)
            val chest = VoiceBaselineDto(
                f0MedianMidi = 57.0f,
                f0P10Midi = 55.5f,
                f0P90Midi = 58.5f,
                hnrMedianDb = 18.0f,
                cppMedianDb = 12.5f,
                h1H2MedianDb = 3.2f,
                rmsMedianDbfs = -16.0f,
                voicedDurationMs = 1800L,
            )
            val falsetto = VoiceBaselineDto(
                f0MedianMidi = 69.0f,
                f0P10Midi = 67.5f,
                f0P90Midi = 70.5f,
                hnrMedianDb = 15.0f,
                cppMedianDb = 10.2f,
                h1H2MedianDb = null,
                rmsMedianDbfs = -20.0f,
                voicedDurationMs = 1500L,
            )
            val routeKey = CalibrationProfile.compositeKey(15, 2, 48_000)
            val profile = CalibrationProfile(
                routeKey = routeKey,
                inputDeviceType = 15,
                outputDeviceType = 2,
                sampleRateHz = 48_000,
                noiseFloorDbfs = -62.5f,
                latencyOffsetMs = -20.0,
                floorClampRatio = 0.05f,
                updatedAtUtcMs = 1_700_000_000_000L,
                chestBaseline = chest,
                falsettoBaseline = falsetto,
            )
            store.save(profile)

            // Re-open with a fresh store instance to verify disk persistence.
            val reloaded = JsonFileCalibrationProfileStore(file).load(routeKey)
            assertNotNull(reloaded)
            assertEquals(-20.0, reloaded!!.latencyOffsetMs, 1e-6)
            assertEquals(-960L, reloaded.latencyOffsetSamples(48_000))
            assertEquals(chest, reloaded.chestBaseline)
            assertEquals(falsetto, reloaded.falsettoBaseline)

            val dto = reloaded.toDto(48_000)
            assertEquals(1, dto.schemaVersion)
            assertEquals(routeKey, dto.routeFingerprint)
            assertEquals(-960L, dto.latencyOffsetSamples)
            assertEquals(chest, dto.chestBaseline)
            assertEquals(falsetto, dto.falsettoBaseline)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun outOfRangeLatencyClampsToPlusMinus1000MsAndDropsNonFiniteBaseline() {
        val tempDir = Files.createTempDirectory("miswolf_cal_clamp_test").toFile()
        try {
            val file = File(tempDir, "calibration_profiles.json")
            val store = JsonFileCalibrationProfileStore(file)
            val routeKey = CalibrationProfile.compositeKey(1, 2, 48_000)
            store.save(
                CalibrationProfile(
                    routeKey = routeKey,
                    inputDeviceType = 1,
                    outputDeviceType = 2,
                    sampleRateHz = 48_000,
                    noiseFloorDbfs = -60.0f,
                    latencyOffsetMs = -2500.0,
                    floorClampRatio = 0.0f,
                    updatedAtUtcMs = 1_700_000_000_000L,
                    chestBaseline = VoiceBaselineDto(
                        f0MedianMidi = Float.NaN,
                        f0P10Midi = 55.0f,
                        f0P90Midi = 59.0f,
                        hnrMedianDb = 16.0f,
                        cppMedianDb = 11.0f,
                        h1H2MedianDb = null,
                        rmsMedianDbfs = -18.0f,
                        voicedDurationMs = 1000L,
                    ),
                ),
            )
            val reloaded = JsonFileCalibrationProfileStore(file).load(routeKey)!!
            assertEquals(-1000.0, reloaded.latencyOffsetMs, 1e-6)
            assertEquals(-48_000L, reloaded.latencyOffsetSamples(48_000))
            assertNull(reloaded.chestBaseline)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun extremeUpdatedAtUtcMsClampsInSanitizeAndToDto() {
        val tempDir = Files.createTempDirectory("miswolf_cal_epoch_test").toFile()
        try {
            val file = File(tempDir, "calibration_profiles.json")
            val store = JsonFileCalibrationProfileStore(file)
            val maxKey = CalibrationProfile.compositeKey(1, 2, 48_000)
            val minKey = CalibrationProfile.compositeKey(3, 4, 48_000)
            val maxProfile = CalibrationProfile(
                routeKey = maxKey,
                inputDeviceType = 1,
                outputDeviceType = 2,
                sampleRateHz = 48_000,
                noiseFloorDbfs = -60.0f,
                latencyOffsetMs = 0.0,
                floorClampRatio = 0.0f,
                updatedAtUtcMs = Long.MAX_VALUE,
            )
            val minProfile = maxProfile.copy(
                routeKey = minKey,
                inputDeviceType = 3,
                outputDeviceType = 4,
                updatedAtUtcMs = Long.MIN_VALUE,
            )

            assertEquals("9999-12-31T23:59:59.999Z", maxProfile.toDto().calibratedAtUtc)
            assertEquals("1970-01-01T00:00:00Z", minProfile.toDto().calibratedAtUtc)

            store.save(maxProfile)
            store.save(minProfile)
            val reloadedStore = JsonFileCalibrationProfileStore(file)
            val reloadedMax = reloadedStore.load(maxKey)!!
            val reloadedMin = reloadedStore.load(minKey)!!
            assertEquals(CalibrationProfile.MAX_EPOCH_MS, reloadedMax.updatedAtUtcMs)
            assertEquals(0L, reloadedMin.updatedAtUtcMs)
            assertEquals("9999-12-31T23:59:59.999Z", reloadedMax.toDto().calibratedAtUtc)
            assertEquals("1970-01-01T00:00:00Z", reloadedMin.toDto().calibratedAtUtc)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
