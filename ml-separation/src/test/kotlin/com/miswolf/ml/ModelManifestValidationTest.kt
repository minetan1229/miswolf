package com.miswolf.ml

import com.miswolf.domain.contracts.ModelLicense
import com.miswolf.domain.contracts.ModelManifestDto
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelManifestValidationTest {
    private val validUmXhq = ModelManifestDto(
        schemaVersion = 1,
        modelId = "umxhq_vocals_v1",
        sourceType = 1,
        license = ModelLicense.MIT,
        sampleRate = 44100,
        chunkSamples = 264600,
        overlapSamples = 44100,
        minRamGb = 4,
        sha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
        nuancePitchConfThreshold = 0.75f,
    )

    private class FakeMemory(
        override val totalRamBytes: Long,
        override val availRamBytes: Long,
        override val isLowMemory: Boolean = false,
    ) : DeviceMemoryProvider

    @Test
    fun rejectsPathTraversalModelId() {
        val bad = validUmXhq.copy(modelId = "../evil")
        assertTrue(ModelManifestValidator.validate(bad) is ManifestValidationResult.Invalid)
    }

    @Test
    fun enforcesHtDemucsRealDeviceRamMargin() {
        val htdemucs = validUmXhq.copy(
            modelId = "htdemucs_fp16weights_v1",
            sourceType = 2,
            chunkSamples = 343980,
            minRamGb = 6,
        )
        assertTrue(
            ModelManifestValidator.validate(
                htdemucs,
                FakeMemory(totalRamBytes = 5_400_000_000L, availRamBytes = 2_000_000_000L)
            ) is ManifestValidationResult.Invalid
        )
        assertTrue(
            ModelManifestValidator.validate(
                htdemucs,
                FakeMemory(totalRamBytes = 5_500_000_000L, availRamBytes = 1_500_000_000L)
            ) is ManifestValidationResult.Valid
        )
    }
}
