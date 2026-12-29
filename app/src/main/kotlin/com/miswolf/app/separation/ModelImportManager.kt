package com.miswolf.app.separation

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.miswolf.app.storage.MiswolfStorageLayout
import com.miswolf.domain.contracts.ContractJson
import com.miswolf.domain.contracts.ModelManifestDto
import com.miswolf.separation.ModelFileVerifier
import com.miswolf.separation.ModelManifestValidator
import com.miswolf.separation.ModelValidationResult
import com.miswolf.separation.SeparationStatus
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.UUID

data class InstalledModelInfo(
    val manifest: ModelManifestDto,
    val modelDir: File,
    val modelFile: File,
    val manifestFile: File,
)

sealed interface ModelImportResult {
    data class Success(val model: InstalledModelInfo) : ModelImportResult
    data class Failure(
        val statusCode: Int,
        val userMessage: String,
        val detail: String,
    ) : ModelImportResult
}

/**
 * Validates and atomically installs user-supplied ONNX separation models (`model_manifest.json` +
 * `model.onnx`) into `filesDir/miswolf/models/<model_id>/` per DD-5 §3.1.
 *
 * Pure-JVM entry point [importModel] is directly unit-testable without Android framework mocks.
 */
class ModelImportManager(
    private val layout: MiswolfStorageLayout,
    private val storageProvider: AvailableStorageProvider = AvailableStorageProvider { dir ->
        val probe = if (dir.exists()) dir else (dir.parentFile ?: dir)
        probe.usableSpace
    },
    private val isSeparationActive: () -> Boolean = { false },
) {
    private val importLock = Any()

    /**
     * Lists all valid, non-symlink installed models under `layout.modelsDir`.
     * Preferred order: higher `sourceType` (`htdemucs` = 2) first, then `modelId`.
     */
    fun listInstalledModels(): List<InstalledModelInfo> {
        val modelsRoot = layout.modelsDir
        if (!modelsRoot.isDirectory || Files.isSymbolicLink(modelsRoot.toPath())) {
            return emptyList()
        }
        val entries = modelsRoot.listFiles() ?: return emptyList()
        val result = ArrayList<InstalledModelInfo>()
        for (dir in entries) {
            if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) continue
            if (!ModelFileVerifier.isDirectoryWithinRoot(modelsRoot, dir)) continue
            val manifestFile = File(dir, MODEL_MANIFEST_FILE_NAME)
            val modelFile = File(dir, MODEL_ONNX_FILE_NAME)
            if (!manifestFile.isFile || Files.isSymbolicLink(manifestFile.toPath())) continue
            if (!modelFile.isFile || Files.isSymbolicLink(modelFile.toPath())) continue
            if (!ModelFileVerifier.isPathWithinRoot(dir, manifestFile)) continue
            if (!ModelFileVerifier.isPathWithinRoot(dir, modelFile)) continue
            val rawJson = runCatching {
                val len = manifestFile.length()
                if (len <= 0L || len > MAX_MANIFEST_BYTES) return@runCatching null
                manifestFile.readText(StandardCharsets.UTF_8)
            }.getOrNull() ?: continue
            val (manifest, validation) = ModelManifestValidator.parseAndValidateManifestJson(rawJson)
            if (manifest != null && validation is ModelValidationResult.Valid && manifest.modelId == dir.name) {
                result.add(
                    InstalledModelInfo(
                        manifest = manifest,
                        modelDir = dir,
                        modelFile = modelFile,
                        manifestFile = manifestFile,
                    ),
                )
            }
        }
        return result.sortedWith(
            compareByDescending<InstalledModelInfo> { it.manifest.sourceType }
                .thenBy { it.manifest.modelId },
        )
    }

    /**
     * Imports a model manifest and ONNX binary stream into [stagingRootDir], verifies SHA-256
     * against `manifest.sha256`, and atomically promotes both files into
     * `layout.modelDir(manifest.modelId)`.
     */
    fun importModel(
        manifestBytes: ByteArray,
        openOnnxStream: () -> InputStream,
        estimatedOnnxBytes: Long = -1L,
    ): ModelImportResult = synchronized(importLock) {
        importModelLocked(manifestBytes, openOnnxStream, estimatedOnnxBytes)
    }

    private fun importModelLocked(
        manifestBytes: ByteArray,
        openOnnxStream: () -> InputStream,
        estimatedOnnxBytes: Long,
    ): ModelImportResult {
        if (isSeparationActive()) {
            return ModelImportResult.Failure(
                statusCode = SeparationStatus.ERR_BUSY,
                userMessage = "音源分離の実行中はモデルを導入できません。完了または一時停止後に再試行してください。",
                detail = "Separation is currently active",
            )
        }
        if (manifestBytes.isEmpty() || manifestBytes.size > MAX_MANIFEST_BYTES) {
            return ModelImportResult.Failure(
                statusCode = SeparationStatus.ERR_FORMAT_CORRUPT,
                userMessage = "モデルマニフェスト（JSON）のサイズが不正です。",
                detail = "Manifest byte length out of bounds: ${manifestBytes.size}",
            )
        }

        val manifestJson = String(manifestBytes, StandardCharsets.UTF_8)
        val (manifest, validation) = ModelManifestValidator.parseAndValidateManifestJson(manifestJson)
        if (manifest == null || validation !is ModelValidationResult.Valid) {
            val reason = (validation as? ModelValidationResult.Invalid)?.reason ?: "Invalid manifest"
            val code = (validation as? ModelValidationResult.Invalid)?.statusCode
                ?: SeparationStatus.ERR_FORMAT_CORRUPT
            return ModelImportResult.Failure(
                statusCode = code,
                userMessage = "モデルマニフェストの検証に失敗しました（MIT / Apache-2.0 準拠の有効な JSON を選択してください）。",
                detail = reason,
            )
        }

        if (estimatedOnnxBytes > MAX_MODEL_ONNX_BYTES) {
            return ModelImportResult.Failure(
                statusCode = SeparationStatus.ERR_INVALID_ARG,
                userMessage = "モデルファイルサイズが上限（1.5GB）を超えています。",
                detail = "Estimated ONNX size exceeds limit: $estimatedOnnxBytes",
            )
        }

        val requiredBytes = if (estimatedOnnxBytes > 0L) {
            estimatedOnnxBytes.coerceAtMost(MAX_MODEL_ONNX_BYTES) + SPACE_SAFETY_MARGIN_BYTES
        } else {
            DEFAULT_REQUIRED_FREE_BYTES
        }
        if (!layout.modelsDir.exists() && !layout.modelsDir.mkdirs()) {
            return ModelImportResult.Failure(
                statusCode = SeparationStatus.ERR_IO_FAILED,
                userMessage = "モデル保存領域の作成に失敗しました。",
                detail = "Failed to create models dir: ${layout.modelsDir.absolutePath}",
            )
        }
        val availableBytes = runCatching { storageProvider.availableBytes(layout.modelsDir) }.getOrDefault(0L)
        if (availableBytes < requiredBytes) {
            return ModelImportResult.Failure(
                statusCode = SeparationStatus.ERR_DISK_FULL,
                userMessage = "空き容量が不足しているためモデルを導入できません。",
                detail = "Available $availableBytes < required $requiredBytes bytes",
            )
        }

        if (Files.isSymbolicLink(layout.modelsDir.toPath())) {
            return ModelImportResult.Failure(
                statusCode = SeparationStatus.ERR_INVALID_ARG,
                userMessage = "モデル保存領域が不正です。",
                detail = "Models root is a symbolic link: ${layout.modelsDir.absolutePath}",
            )
        }
        val targetDir = layout.modelDir(manifest.modelId)
        if (Files.isSymbolicLink(targetDir.toPath())) {
            return ModelImportResult.Failure(
                statusCode = SeparationStatus.ERR_INVALID_ARG,
                userMessage = "モデル保存パスが不正です。",
                detail = "Target dir is a symbolic link: ${targetDir.absolutePath}",
            )
        }
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            return ModelImportResult.Failure(
                statusCode = SeparationStatus.ERR_IO_FAILED,
                userMessage = "モデル保存ディレクトリの作成に失敗しました。",
                detail = "Failed to create target dir: ${targetDir.absolutePath}",
            )
        }
        if (!ModelFileVerifier.isDirectoryWithinRoot(layout.modelsDir, targetDir)) {
            return ModelImportResult.Failure(
                statusCode = SeparationStatus.ERR_INVALID_ARG,
                userMessage = "モデル保存パスが不正です。",
                detail = "Target dir escapes models root: ${targetDir.absolutePath}",
            )
        }

        // Clean up any orphaned staging files left by a prior crash in targetDir.
        targetDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith(".$MODEL_ONNX_FILE_NAME.") && f.name.endsWith(".tmp")) {
                runCatching { f.delete() }
            }
        }

        // Stage directly inside targetDir to guarantee same-filesystem atomic rename.
        val stagedOnnx = File(targetDir, ".${MODEL_ONNX_FILE_NAME}.${UUID.randomUUID()}.tmp")
        var promoted = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var totalCopied = 0L
            val buffer = ByteArray(STREAM_BUFFER_BYTES)

            openOnnxStream().use { input ->
                FileOutputStream(stagedOnnx, false).use { out ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        totalCopied += read.toLong()
                        if (totalCopied > MAX_MODEL_ONNX_BYTES) {
                            return ModelImportResult.Failure(
                                statusCode = SeparationStatus.ERR_INVALID_ARG,
                                userMessage = "モデルファイルサイズが上限（1.5GB）を超えています。",
                                detail = "Streamed ONNX size exceeded $MAX_MODEL_ONNX_BYTES bytes",
                            )
                        }
                        digest.update(buffer, 0, read)
                        out.write(buffer, 0, read)
                    }
                    out.flush()
                    out.fd.sync()
                }
            }

            if (totalCopied <= 0L) {
                return ModelImportResult.Failure(
                    statusCode = SeparationStatus.ERR_FORMAT_CORRUPT,
                    userMessage = "空のモデルファイルは導入できません。",
                    detail = "ONNX stream was empty",
                )
            }

            val actualSha256 = digest.digest().joinToString(separator = "") { b ->
                "%02x".format(b.toInt() and 0xFF)
            }
            if (!actualSha256.equals(manifest.sha256, ignoreCase = false)) {
                return ModelImportResult.Failure(
                    statusCode = SeparationStatus.ERR_FORMAT_CORRUPT,
                    userMessage = "モデルの SHA-256 チェックサムがマニフェストと一致しません。",
                    detail = "SHA-256 mismatch: expected=${manifest.sha256}, actual=$actualSha256",
                )
            }

            val finalOnnx = File(targetDir, MODEL_ONNX_FILE_NAME)
            val finalManifest = File(targetDir, MODEL_MANIFEST_FILE_NAME)
            if (Files.isSymbolicLink(finalOnnx.toPath()) || Files.isSymbolicLink(finalManifest.toPath())) {
                return ModelImportResult.Failure(
                    statusCode = SeparationStatus.ERR_INVALID_ARG,
                    userMessage = "モデル保存先に不正なリンクが存在します。",
                    detail = "Refusing to overwrite symbolic link in ${targetDir.absolutePath}",
                )
            }

            // Re-check separation exclusivity immediately before promotion.
            if (isSeparationActive()) {
                return ModelImportResult.Failure(
                    statusCode = SeparationStatus.ERR_BUSY,
                    userMessage = "音源分離が開始されたためモデル反映を中止しました。",
                    detail = "Separation became active during model import",
                )
            }

            MiswolfStorageLayout.moveAtomically(stagedOnnx, finalOnnx)
            promoted = true
            val canonicalManifestBytes = ContractJson.strict
                .encodeToString(manifest)
                .toByteArray(StandardCharsets.UTF_8)
            MiswolfStorageLayout.atomicWriteBytes(finalManifest, canonicalManifestBytes)
            MiswolfStorageLayout.fsyncDirectory(targetDir)

            return ModelImportResult.Success(
                InstalledModelInfo(
                    manifest = manifest,
                    modelDir = targetDir,
                    modelFile = finalOnnx,
                    manifestFile = finalManifest,
                ),
            )
        } catch (e: IOException) {
            return ModelImportResult.Failure(
                statusCode = SeparationStatus.ERR_IO_FAILED,
                userMessage = "モデルファイルの読み込みまたは保存に失敗しました。",
                detail = e.message ?: "I/O error during model import",
            )
        } catch (e: SecurityException) {
            return ModelImportResult.Failure(
                statusCode = SeparationStatus.ERR_IO_FAILED,
                userMessage = "モデルファイルへのアクセス権限が無効です。ファイルを再選択してください。",
                detail = e.message ?: "Security error during model import",
            )
        } catch (e: RuntimeException) {
            if (e is java.util.concurrent.CancellationException) throw e
            return ModelImportResult.Failure(
                statusCode = SeparationStatus.ERR_IO_FAILED,
                userMessage = "モデルファイルの読み込みまたは保存に失敗しました。",
                detail = e.message ?: "Unexpected error during model import",
            )
        } finally {
            if (!promoted && stagedOnnx.exists()) {
                stagedOnnx.delete()
            }
        }
    }

    /**
     * Android SAF convenience wrapper reading both `model_manifest.json` and `model.onnx` from
     * ContentResolver URIs.
     */
    fun importFromContentUris(
        context: Context,
        manifestUri: Uri,
        onnxUri: Uri,
    ): ModelImportResult {
        val resolver = context.applicationContext.contentResolver
        val manifestBytes = try {
            resolver.openInputStream(manifestUri)?.use { stream ->
                val out = ByteArray(MAX_MANIFEST_BYTES + 1)
                var total = 0
                while (total < out.size) {
                    val read = stream.read(out, total, out.size - total)
                    if (read <= 0) break
                    total += read
                }
                if (total == 0 || total > MAX_MANIFEST_BYTES) {
                    return ModelImportResult.Failure(
                        statusCode = SeparationStatus.ERR_FORMAT_CORRUPT,
                        userMessage = "モデルマニフェスト（JSON）のサイズが不正です。",
                        detail = "Manifest stream size invalid: $total",
                    )
                }
                out.copyOf(total)
            } ?: return ModelImportResult.Failure(
                statusCode = SeparationStatus.ERR_IO_FAILED,
                userMessage = "モデルマニフェストを開けませんでした。",
                detail = "openInputStream returned null for $manifestUri",
            )
        } catch (e: Exception) {
            return ModelImportResult.Failure(
                statusCode = SeparationStatus.ERR_IO_FAILED,
                userMessage = "モデルマニフェストの読み込みに失敗しました。",
                detail = e.message ?: "Failed to read manifest URI",
            )
        }

        val estimatedSize = queryUriSizeBytes(context, onnxUri)
        return importModel(
            manifestBytes = manifestBytes,
            openOnnxStream = {
                resolver.openInputStream(onnxUri)
                    ?: throw IOException("openInputStream returned null for $onnxUri")
            },
            estimatedOnnxBytes = estimatedSize,
        )
    }

    private fun queryUriSizeBytes(context: Context, uri: Uri): Long {
        return runCatching {
            context.applicationContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else -1L
                } else {
                    -1L
                }
            } ?: -1L
        }.getOrDefault(-1L)
    }

    companion object {
        const val MODEL_ONNX_FILE_NAME = "model.onnx"
        const val MODEL_MANIFEST_FILE_NAME = "model_manifest.json"
        private const val MODEL_IMPORT_STAGING_SUBDIR = "model_import"
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val MAX_MANIFEST_BYTES = 64 * 1024
        private const val MAX_MODEL_ONNX_BYTES = 1_500_000_000L
        private const val SPACE_SAFETY_MARGIN_BYTES = 64L * 1024L * 1024L
        private const val DEFAULT_REQUIRED_FREE_BYTES = 256L * 1024L * 1024L
    }
}
