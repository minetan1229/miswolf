package com.miswolf.separation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ModelManifestValidationTest {

    private val validSha = "a".repeat(64)
    private val umxhq = BuiltinModelPresets.umxhqVocalsV1(validSha)
    private val htdemucs = BuiltinModelPresets.htdemucsFp16WeightsV1(validSha)
    private val mib = 1024L * 1024L

    private fun assertInvalid(result: ModelValidationResult, expectedCode: Int? = null) {
        assertTrue("Expected Invalid, got $result", result is ModelValidationResult.Invalid)
        if (expectedCode != null) {
            val invalid = result as ModelValidationResult.Invalid
            assertEquals(expectedCode, invalid.statusCode)
        }
    }

    @Test
    fun builtinPresetsPassManifestValidation() {
        assertEquals(ModelValidationResult.Valid, ModelManifestValidator.validateManifest(umxhq))
        assertEquals(ModelValidationResult.Valid, ModelManifestValidator.validateManifest(htdemucs))
    }

    @Test
    fun rejectsInvalidSchemaVersion() {
        assertInvalid(
            ModelManifestValidator.validateManifest(umxhq.copy(schemaVersion = 0)),
            SeparationStatus.ERR_FORMAT_CORRUPT,
        )
        assertInvalid(
            ModelManifestValidator.validateManifest(umxhq.copy(schemaVersion = 2)),
            SeparationStatus.ERR_FORMAT_CORRUPT,
        )
    }

    @Test
    fun rejectsInvalidModelIdPathTraversalAndTrailingNewline() {
        val badIds = listOf("../evil", "a/b", "Model1", "", "model-1", "foo bar", "umxhq_vocals_v1\n")
        for (badId in badIds) {
            assertInvalid(
                ModelManifestValidator.validateManifest(umxhq.copy(modelId = badId)),
                SeparationStatus.ERR_INVALID_ARG,
            )
        }
    }

    @Test
    fun rejectsInvalidSourceType() {
        assertInvalid(
            ModelManifestValidator.validateManifest(umxhq.copy(sourceType = 0)),
            SeparationStatus.ERR_INVALID_ARG,
        )
        assertInvalid(
            ModelManifestValidator.validateManifest(umxhq.copy(sourceType = 3)),
            SeparationStatus.ERR_INVALID_ARG,
        )
    }

    @Test
    fun rejectsInvalidPlaceholderAndTrailingNewlineSha256() {
        val badHashes = listOf(
            "a".repeat(63),
            "a".repeat(65),
            "A".repeat(64),
            "g".repeat(64),
            "",
            "0".repeat(64),
            "a".repeat(64) + "\n",
        )
        for (hash in badHashes) {
            assertInvalid(
                ModelManifestValidator.validateManifest(umxhq.copy(sha256 = hash)),
                SeparationStatus.ERR_FORMAT_CORRUPT,
            )
        }
    }

    @Test
    fun rejectsInvalidAudioAndThresholdFields() {
        assertInvalid(
            ModelManifestValidator.validateManifest(umxhq.copy(sampleRate = 48_000)),
            SeparationStatus.ERR_INVALID_ARG,
        )
        assertInvalid(
            ModelManifestValidator.validateManifest(umxhq.copy(chunkSamples = 0)),
            SeparationStatus.ERR_INVALID_ARG,
        )
        assertInvalid(
            ModelManifestValidator.validateManifest(umxhq.copy(chunkSamples = -100)),
            SeparationStatus.ERR_INVALID_ARG,
        )
        assertInvalid(
            ModelManifestValidator.validateManifest(
                umxhq.copy(chunkSamples = ModelManifestValidator.MAX_CHUNK_SAMPLES + 1),
            ),
            SeparationStatus.ERR_INVALID_ARG,
        )
        assertInvalid(
            ModelManifestValidator.validateManifest(umxhq.copy(overlapSamples = 0)),
            SeparationStatus.ERR_INVALID_ARG,
        )
        assertInvalid(
            ModelManifestValidator.validateManifest(
                umxhq.copy(overlapSamples = umxhq.chunkSamples / 2 + 1),
            ),
            SeparationStatus.ERR_INVALID_ARG,
        )
        assertInvalid(
            ModelManifestValidator.validateManifest(umxhq.copy(minRamGb = 0)),
            SeparationStatus.ERR_INVALID_ARG,
        )
        assertInvalid(
            ModelManifestValidator.validateManifest(umxhq.copy(nuancePitchConfThreshold = Float.NaN)),
            SeparationStatus.ERR_INVALID_ARG,
        )
        assertInvalid(
            ModelManifestValidator.validateManifest(
                umxhq.copy(nuancePitchConfThreshold = Float.POSITIVE_INFINITY),
            ),
            SeparationStatus.ERR_INVALID_ARG,
        )
        assertInvalid(
            ModelManifestValidator.validateManifest(umxhq.copy(nuancePitchConfThreshold = 0.49f)),
            SeparationStatus.ERR_INVALID_ARG,
        )
        assertInvalid(
            ModelManifestValidator.validateManifest(umxhq.copy(nuancePitchConfThreshold = 1.01f)),
            SeparationStatus.ERR_INVALID_ARG,
        )
    }

    @Test
    fun validateLicenseStringAllowsOnlyMitAndApache2() {
        assertTrue(ModelManifestValidator.validateLicenseString("MIT"))
        assertTrue(ModelManifestValidator.validateLicenseString("Apache-2.0"))

        val disallowed = listOf("GPL-3.0", "LGPL-2.1", "BSD-3-Clause", "AGPL-3.0", "", "mit")
        for (license in disallowed) {
            assertFalse("Expected $license to be rejected", ModelManifestValidator.validateLicenseString(license))
        }
    }

    @Test
    fun ramGateEnforcesUmxhqHtdemucsAndCustomMinRamGb() {
        // umxhq total RAM boundary
        assertInvalid(
            ModelManifestValidator.validateRamGate(
                umxhq,
                DeviceMemoryInfo(3_499_999_999L, 512L * mib, isLowMemory = false),
            ),
            SeparationStatus.ERR_OUT_OF_MEMORY,
        )
        assertEquals(
            ModelValidationResult.Valid,
            ModelManifestValidator.validateRamGate(
                umxhq,
                DeviceMemoryInfo(3_500_000_000L, 512L * mib, isLowMemory = false),
            ),
        )
        assertInvalid(
            ModelManifestValidator.validateRamGate(
                umxhq,
                DeviceMemoryInfo(4_000_000_000L, 512L * mib - 1L, isLowMemory = false),
            ),
            SeparationStatus.ERR_OUT_OF_MEMORY,
        )
        assertInvalid(
            ModelManifestValidator.validateRamGate(
                umxhq,
                DeviceMemoryInfo(8_000_000_000L, 4_000L * mib, isLowMemory = true),
            ),
            SeparationStatus.ERR_OUT_OF_MEMORY,
        )

        // htdemucs 6GB-class real-device margin (5.4 GB rejected vs 5.5 GB accepted)
        assertInvalid(
            ModelManifestValidator.validateRamGate(
                htdemucs,
                DeviceMemoryInfo(5_400_000_000L, 1_400L * mib, isLowMemory = false),
            ),
            SeparationStatus.ERR_OUT_OF_MEMORY,
        )
        assertEquals(
            ModelValidationResult.Valid,
            ModelManifestValidator.validateRamGate(
                htdemucs,
                DeviceMemoryInfo(5_500_000_000L, 1_400L * mib, isLowMemory = false),
            ),
        )
        assertInvalid(
            ModelManifestValidator.validateRamGate(
                htdemucs,
                DeviceMemoryInfo(6_000_000_000L, 1_400L * mib - 1L, isLowMemory = false),
            ),
            SeparationStatus.ERR_OUT_OF_MEMORY,
        )

        // Custom higher minRamGb=8 requires >= 7.5 GB total RAM
        assertInvalid(
            ModelManifestValidator.validateRamGate(
                umxhq.copy(minRamGb = 8),
                DeviceMemoryInfo(6_000_000_000L, 2_000L * mib, isLowMemory = false),
            ),
            SeparationStatus.ERR_OUT_OF_MEMORY,
        )
    }

    @Test
    fun validateSessionMetadataAcceptsValidAndRejectsMismatches() {
        val umxIn = listOf(TensorSpec("input", longArrayOf(1L, 2L, umxhq.chunkSamples.toLong()), true))
        val umxOut = listOf(TensorSpec("vocals", longArrayOf(1L, 2L, umxhq.chunkSamples.toLong()), true))
        assertEquals(
            ModelValidationResult.Valid,
            ModelManifestValidator.validateSessionMetadata(umxhq, umxIn, umxOut),
        )

        val htIn = listOf(TensorSpec("input", longArrayOf(1L, 2L, htdemucs.chunkSamples.toLong()), true))
        val htOut = listOf(
            TensorSpec("vocals", longArrayOf(1L, 2L, htdemucs.chunkSamples.toLong()), true),
            TensorSpec("no_vocals", longArrayOf(1L, 2L, htdemucs.chunkSamples.toLong()), true),
        )
        assertEquals(
            ModelValidationResult.Valid,
            ModelManifestValidator.validateSessionMetadata(htdemucs, htIn, htOut),
        )

        // Wrong dtype
        assertInvalid(
            ModelManifestValidator.validateSessionMetadata(
                umxhq,
                listOf(TensorSpec("input", longArrayOf(1L, 2L, umxhq.chunkSamples.toLong()), false)),
                umxOut,
            ),
            SeparationStatus.ERR_FORMAT_CORRUPT,
        )

        // Wrong rank
        assertInvalid(
            ModelManifestValidator.validateSessionMetadata(
                umxhq,
                listOf(TensorSpec("input", longArrayOf(2L, umxhq.chunkSamples.toLong()), true)),
                umxOut,
            ),
            SeparationStatus.ERR_FORMAT_CORRUPT,
        )

        // Wrong channel count
        assertInvalid(
            ModelManifestValidator.validateSessionMetadata(
                umxhq,
                umxIn,
                listOf(TensorSpec("vocals", longArrayOf(1L, 1L, umxhq.chunkSamples.toLong()), true)),
            ),
            SeparationStatus.ERR_FORMAT_CORRUPT,
        )

        // Blank input name
        assertInvalid(
            ModelManifestValidator.validateSessionMetadata(
                umxhq,
                listOf(TensorSpec("  ", longArrayOf(1L, 2L, umxhq.chunkSamples.toLong()), true)),
                umxOut,
            ),
            SeparationStatus.ERR_FORMAT_CORRUPT,
        )

        // Wrong output tensor name
        assertInvalid(
            ModelManifestValidator.validateSessionMetadata(
                umxhq,
                umxIn,
                listOf(TensorSpec("drums", longArrayOf(1L, 2L, umxhq.chunkSamples.toLong()), true)),
            ),
            SeparationStatus.ERR_FORMAT_CORRUPT,
        )

        // Extra unexpected output tensor for single-stem model
        assertInvalid(
            ModelManifestValidator.validateSessionMetadata(
                umxhq,
                umxIn,
                listOf(
                    TensorSpec("vocals", longArrayOf(1L, 2L, umxhq.chunkSamples.toLong()), true),
                    TensorSpec("no_vocals", longArrayOf(1L, 2L, umxhq.chunkSamples.toLong()), true),
                ),
            ),
            SeparationStatus.ERR_FORMAT_CORRUPT,
        )

        // Missing second stem for htdemucs
        assertInvalid(
            ModelManifestValidator.validateSessionMetadata(
                htdemucs,
                htIn,
                listOf(TensorSpec("vocals", longArrayOf(1L, 2L, htdemucs.chunkSamples.toLong()), true)),
            ),
            SeparationStatus.ERR_FORMAT_CORRUPT,
        )
    }

    @Test
    fun modelFileVerifierEnforcesSha256CacheConsistencyAndPathContainment() {
        val tempDir = Files.createTempDirectory("miswolf_model_verify_").toFile()
        val outsideFile = Files.createTempFile("miswolf_outside_", ".onnx").toFile()
        try {
            val modelFile = File(tempDir, "model.onnx")
            modelFile.writeText("initial-model-bytes-v1")
            outsideFile.writeText("outside")
            val expectedSha = ModelFileVerifier.computeSha256Hex(modelFile)
            val originalSize = modelFile.length()
            val originalModified = modelFile.lastModified()

            // Path containment check
            assertTrue(ModelFileVerifier.isPathWithinRoot(tempDir, modelFile))
            assertFalse(ModelFileVerifier.isPathWithinRoot(tempDir, outsideFile))
            assertFalse(ModelFileVerifier.isPathWithinRoot(tempDir, File(tempDir, "../${outsideFile.name}")))

            // Full SHA-256 verification
            assertTrue(ModelFileVerifier.verifyFileIntegrity(modelFile, expectedSha))
            assertFalse(ModelFileVerifier.verifyFileIntegrity(modelFile, "0".repeat(64)))

            // Mismatched expectedSha256 is rejected
            assertFalse(
                ModelFileVerifier.verifyFileIntegrity(
                    file = modelFile,
                    expectedSha256 = "f".repeat(64),
                ),
            )

            // Same-size AND same-mtime tampering MUST be detected (no metadata cache bypass)
            modelFile.writeText("tampered-model-byte-v2")
            assertEquals(originalSize, modelFile.length())
            modelFile.setLastModified(originalModified)
            assertFalse(
                ModelFileVerifier.verifyFileIntegrity(
                    file = modelFile,
                    expectedSha256 = expectedSha,
                ),
            )

            // Missing file returns false
            assertFalse(
                ModelFileVerifier.verifyFileIntegrity(File(tempDir, "missing.onnx"), expectedSha),
            )
        } finally {
            tempDir.deleteRecursively()
            outsideFile.delete()
        }
    }
    @Test
    fun parseAndValidateManifestJsonRejectsUnknownFieldsAndNonFiniteNumbers() {
        val unknownFieldJson = """
            {
              "schema_version": 1,
              "model_id": "umxhq_vocals_v1",
              "source_type": 1,
              "license": "MIT",
              "sample_rate": 44100,
              "chunk_samples": 264600,
              "overlap_samples": 44100,
              "min_ram_gb": 4,
              "sha256": "$validSha",
              "nuance_pitch_conf_threshold": 0.75,
              "unexpected_extra_key": true
            }
        """.trimIndent()
        val (parsedUnknown, resUnknown) = ModelManifestValidator.parseAndValidateManifestJson(unknownFieldJson)
        assertEquals(null, parsedUnknown)
        assertInvalid(resUnknown, SeparationStatus.ERR_FORMAT_CORRUPT)

        val nanJson = """
            {
              "schema_version": 1,
              "model_id": "umxhq_vocals_v1",
              "source_type": 1,
              "license": "MIT",
              "sample_rate": 44100,
              "chunk_samples": 264600,
              "overlap_samples": 44100,
              "min_ram_gb": 4,
              "sha256": "$validSha",
              "nuance_pitch_conf_threshold": NaN
            }
        """.trimIndent()
        val (parsedNan, resNan) = ModelManifestValidator.parseAndValidateManifestJson(nanJson)
        assertEquals(null, parsedNan)
        assertInvalid(resNan, SeparationStatus.ERR_FORMAT_CORRUPT)
    }
}
