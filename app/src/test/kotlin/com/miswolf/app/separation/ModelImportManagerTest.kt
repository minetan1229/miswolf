package com.miswolf.app.separation

import com.miswolf.app.storage.MiswolfStorageLayout
import com.miswolf.separation.SeparationStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class ModelImportManagerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun validManifestJson(
        modelId: String = "umxhq_v1",
        sourceType: Int = 1,
        license: String = "MIT",
        sha256: String,
    ): ByteArray {
        val json = """
            {
              "schema_version": 1,
              "model_id": "$modelId",
              "source_type": $sourceType,
              "license": "$license",
              "sha256": "$sha256",
              "sample_rate": 44100,
              "chunk_samples": 264600,
              "overlap_samples": 44100,
              "min_ram_gb": 4,
              "nuance_pitch_conf_threshold": 0.75
            }
        """.trimIndent()
        return json.toByteArray(StandardCharsets.UTF_8)
    }

    @Test
    fun importModel_succeedsAndListsInstalledModel() {
        val layout = MiswolfStorageLayout(tempFolder.root)
        val onnxPayload = "fake-onnx-model-binary-content".toByteArray(StandardCharsets.UTF_8)
        val manifestBytes = validManifestJson(sha256 = sha256Hex(onnxPayload))
        val manager = ModelImportManager(
            layout = layout,
            storageProvider = AvailableStorageProvider { 2L * 1024L * 1024L * 1024L },
            isSeparationActive = { false },
        )

        val result = manager.importModel(
            manifestBytes = manifestBytes,
            openOnnxStream = { ByteArrayInputStream(onnxPayload) },
            estimatedOnnxBytes = onnxPayload.size.toLong(),
        )

        assertTrue(result is ModelImportResult.Success)
        val installed = (result as ModelImportResult.Success).model
        assertEquals("umxhq_v1", installed.manifest.modelId)
        assertTrue(installed.modelFile.isFile)
        assertTrue(installed.manifestFile.isFile)
        assertEquals(onnxPayload.toList(), installed.modelFile.readBytes().toList())

        val listed = manager.listInstalledModels()
        assertEquals(1, listed.size)
        assertEquals("umxhq_v1", listed[0].manifest.modelId)
    }

    @Test
    fun importModel_rejectsSha256MismatchAndCleansStaging() {
        val layout = MiswolfStorageLayout(tempFolder.root)
        val onnxPayload = "tampered-onnx-bytes".toByteArray(StandardCharsets.UTF_8)
        val wrongHash = "a".repeat(64)
        val manifestBytes = validManifestJson(sha256 = wrongHash)
        val manager = ModelImportManager(
            layout = layout,
            storageProvider = AvailableStorageProvider { 2L * 1024L * 1024L * 1024L },
        )

        val result = manager.importModel(
            manifestBytes = manifestBytes,
            openOnnxStream = { ByteArrayInputStream(onnxPayload) },
            estimatedOnnxBytes = onnxPayload.size.toLong(),
        )

        assertTrue(result is ModelImportResult.Failure)
        assertEquals(SeparationStatus.ERR_FORMAT_CORRUPT, (result as ModelImportResult.Failure).statusCode)
        assertTrue(manager.listInstalledModels().isEmpty())
        val leftoverTmp = layout.modelDir("umxhq_v1").listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue(leftoverTmp.isEmpty())
    }

    @Test
    fun importModel_rejectsWhenSeparationActive() {
        val layout = MiswolfStorageLayout(tempFolder.root)
        val onnxPayload = "payload".toByteArray(StandardCharsets.UTF_8)
        val manager = ModelImportManager(
            layout = layout,
            storageProvider = AvailableStorageProvider { 2L * 1024L * 1024L * 1024L },
            isSeparationActive = { true },
        )

        val result = manager.importModel(
            manifestBytes = validManifestJson(sha256 = sha256Hex(onnxPayload)),
            openOnnxStream = { ByteArrayInputStream(onnxPayload) },
        )

        assertTrue(result is ModelImportResult.Failure)
        assertEquals(SeparationStatus.ERR_BUSY, (result as ModelImportResult.Failure).statusCode)
    }

    @Test
    fun importModel_rejectsInsufficientFreeSpace() {
        val layout = MiswolfStorageLayout(tempFolder.root)
        val onnxPayload = "payload".toByteArray(StandardCharsets.UTF_8)
        val manager = ModelImportManager(
            layout = layout,
            storageProvider = AvailableStorageProvider { 1024L },
        )

        val result = manager.importModel(
            manifestBytes = validManifestJson(sha256 = sha256Hex(onnxPayload)),
            openOnnxStream = { ByteArrayInputStream(onnxPayload) },
            estimatedOnnxBytes = 100L * 1024L * 1024L,
        )

        assertTrue(result is ModelImportResult.Failure)
        assertEquals(SeparationStatus.ERR_DISK_FULL, (result as ModelImportResult.Failure).statusCode)
    }

    @Test
    fun importModel_rejectsUnknownJsonFieldAndInvalidLicense() {
        val layout = MiswolfStorageLayout(tempFolder.root)
        val onnxPayload = "payload".toByteArray(StandardCharsets.UTF_8)
        val unknownFieldJson = """
            {
              "schema_version": 1,
              "model_id": "umxhq_v1",
              "source_type": 1,
              "license": "MIT",
              "sha256": "${sha256Hex(onnxPayload)}",
              "sample_rate": 44100,
              "chunk_samples": 264600,
              "overlap_samples": 44100,
              "min_ram_gb": 4,
              "nuance_pitch_conf_threshold": 0.75,
              "unexpected": true
            }
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val manager = ModelImportManager(
            layout = layout,
            storageProvider = AvailableStorageProvider { 2L * 1024L * 1024L * 1024L },
        )

        val result = manager.importModel(
            manifestBytes = unknownFieldJson,
            openOnnxStream = { ByteArrayInputStream(onnxPayload) },
        )
        assertTrue(result is ModelImportResult.Failure)
        assertEquals(SeparationStatus.ERR_FORMAT_CORRUPT, (result as ModelImportResult.Failure).statusCode)
    }

    @Test
    fun importModel_convertsSecurityExceptionFromOnnxStreamToFailure() {
        val layout = MiswolfStorageLayout(tempFolder.root)
        val onnxPayload = "payload".toByteArray(StandardCharsets.UTF_8)
        val manager = ModelImportManager(
            layout = layout,
            storageProvider = AvailableStorageProvider { 2L * 1024L * 1024L * 1024L },
        )

        val result = manager.importModel(
            manifestBytes = validManifestJson(sha256 = sha256Hex(onnxPayload)),
            openOnnxStream = { throw SecurityException("SAF permission revoked") },
            estimatedOnnxBytes = onnxPayload.size.toLong(),
        )

        assertTrue(result is ModelImportResult.Failure)
        assertEquals(SeparationStatus.ERR_IO_FAILED, (result as ModelImportResult.Failure).statusCode)
        assertTrue(manager.listInstalledModels().isEmpty())
    }
}
