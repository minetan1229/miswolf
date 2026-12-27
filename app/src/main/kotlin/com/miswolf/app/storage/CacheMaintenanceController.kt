package com.miswolf.app.storage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

data class CacheUsageSnapshot(
    val tempFilesBytes: Long,
    val separatedAudioBytes: Long,
) {
    val usedCacheBytes: Long
        get() = saturatingAdd(tempFilesBytes, separatedAudioBytes)
}

data class CacheDeleteResult(
    val deletedFiles: Int,
    val bytesFreed: Long,
    val skippedLeasedSongIds: List<String> = emptyList(),
    val failedCount: Int = 0,
)

data class AppSettingsSnapshot(
    val selectedModelId: String = DEFAULT_MODEL_ID,
    val cacheLimitMib: Int = DEFAULT_CACHE_LIMIT_MIB,
) {
    companion object {
        const val MODEL_UMXHQ: String = "umxhq"
        const val MODEL_HTDEMUCS: String = "htdemucs"
        const val DEFAULT_MODEL_ID: String = MODEL_UMXHQ

        const val CACHE_LIMIT_512_MIB: Int = 512
        const val CACHE_LIMIT_1024_MIB: Int = 1024
        const val DEFAULT_CACHE_LIMIT_MIB: Int = CACHE_LIMIT_512_MIB
    }
}

interface AppPreferencesStore {
    fun load(): AppSettingsSnapshot
    fun save(settings: AppSettingsSnapshot)
}

class JsonFileAppPreferencesStore(
    private val file: File,
) : AppPreferencesStore {
    private val lock = Any()

    override fun load(): AppSettingsSnapshot = synchronized(lock) {
        val path = file.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS) ||
            Files.isSymbolicLink(path) ||
            !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
        ) {
            if (Files.isSymbolicLink(path)) {
                System.err.println(
                    "JsonFileAppPreferencesStore: ignoring symlink preferences file: ${file.absolutePath}",
                )
            }
            return AppSettingsSnapshot()
        }
        return try {
            val size = Files.size(path)
            if (size > MAX_PREFS_BYTES) {
                System.err.println(
                    "JsonFileAppPreferencesStore: preferences file exceeds limit ($size > $MAX_PREFS_BYTES), falling back to defaults: ${file.absolutePath}",
                )
                return AppSettingsSnapshot()
            }
            val content = file.readText(Charsets.UTF_8)
            val obj = json.parseToJsonElement(content).jsonObject
            val modelId = obj[KEY_SELECTED_MODEL_ID]?.jsonPrimitive?.contentOrNull
                ?: AppSettingsSnapshot.DEFAULT_MODEL_ID
            val cacheLimitMib = obj[KEY_CACHE_LIMIT_MIB]?.jsonPrimitive?.intOrNull
                ?: AppSettingsSnapshot.DEFAULT_CACHE_LIMIT_MIB
            AppSettingsSnapshot(
                selectedModelId = normalizeModelId(modelId),
                cacheLimitMib = normalizeCacheLimitMib(cacheLimitMib),
            )
        } catch (e: Exception) {
            val reason = e.message ?: e::class.java.simpleName
            System.err.println(
                "JsonFileAppPreferencesStore: failed to parse preferences ($reason), " +
                    "falling back to defaults: ${file.absolutePath}",
            )
            AppSettingsSnapshot()
        }
    }

    override fun save(settings: AppSettingsSnapshot) = synchronized(lock) {
        val path = file.toPath()
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(path)) {
            throw java.io.IOException("Refusing to overwrite symlink preferences file: ${file.absolutePath}")
        }
        val payload = buildJsonObject {
            put(KEY_SELECTED_MODEL_ID, normalizeModelId(settings.selectedModelId))
            put(KEY_CACHE_LIMIT_MIB, normalizeCacheLimitMib(settings.cacheLimitMib))
        }
        val encoded = json.encodeToString(JsonObject.serializer(), payload).toByteArray(Charsets.UTF_8)
        if (encoded.size > MAX_PREFS_BYTES) {
            throw java.io.IOException("Encoded preferences exceed MAX_PREFS_BYTES (${encoded.size} > $MAX_PREFS_BYTES)")
        }
        MiswolfStorageLayout.atomicWriteBytes(file, encoded)
    }

    companion object {
        const val MAX_PREFS_BYTES: Int = 64 * 1024

        private const val KEY_SELECTED_MODEL_ID: String = "selected_model_id"
        private const val KEY_CACHE_LIMIT_MIB: String = "cache_limit_mib"

        private val json = Json {
            ignoreUnknownKeys = true
        }
    }
}

class CacheMaintenanceController(
    private val layout: MiswolfStorageLayout,
    private val leaseManager: ActiveTakeLeaseManager,
    private val lruManager: StorageLruManager? = null,
    private val prefsStore: AppPreferencesStore? = null,
) {
    fun computeUsage(): CacheUsageSnapshot {
        val tempBytes = saturatingAdd(
            sumRegularFilesBytes(layout.stagingDir),
            sumRegularFilesBytes(layout.deletingDir),
        )
        val separatedBytes = computeSeparatedAudioBytes()
        return CacheUsageSnapshot(
            tempFilesBytes = tempBytes,
            separatedAudioBytes = separatedBytes,
        )
    }

    fun deleteTempFiles(
        activeStagingDirNames: Set<String> = emptySet(),
        forceDeleteValidCheckpoints: Boolean = false,
    ): CacheDeleteResult {
        val nowUtcMs = System.currentTimeMillis()
        var deletedFiles = 0
        var bytesFreed = 0L
        var failedCount = 0

        val deletingChildren = layout.deletingDir.listFiles().orEmpty()
        for (child in deletingChildren) {
            if (leaseManager.isDeletingSlotActive(child.name)) continue
            val stats = deleteEntryWithStats(child)
            deletedFiles += stats.deletedFiles
            bytesFreed = saturatingAdd(bytesFreed, stats.bytesFreed)
            failedCount += stats.failedCount
        }

        val stagingChildren = layout.stagingDir.listFiles().orEmpty()
        for (child in stagingChildren) {
            val childPath = child.toPath()
            if (Files.isSymbolicLink(childPath)) {
                if (!child.delete() && Files.exists(childPath, LinkOption.NOFOLLOW_LINKS)) {
                    failedCount += 1
                }
                continue
            }
            if (!Files.isDirectory(childPath, LinkOption.NOFOLLOW_LINKS)) {
                val stats = deleteEntryWithStats(child)
                deletedFiles += stats.deletedFiles
                bytesFreed = saturatingAdd(bytesFreed, stats.bytesFreed)
                failedCount += stats.failedCount
                continue
            }
            if (child.name in activeStagingDirNames) {
                continue
            }
            if (!forceDeleteValidCheckpoints && hasValidNonExpiredCheckpoint(child, nowUtcMs)) {
                val outDir = File(child, MiswolfStorageLayout.OUT_DIR_NAME)
                val outFiles = outDir.listFiles().orEmpty()
                for (outFile in outFiles) {
                    if (isRegularNonSymlinkFile(outFile) && outFile.name.endsWith(".tmp")) {
                        val size = safeFileSize(outFile)
                        if (outFile.delete()) {
                            deletedFiles += 1
                            bytesFreed = saturatingAdd(bytesFreed, size)
                        } else if (Files.exists(outFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                            failedCount += 1
                        }
                    }
                }
                continue
            }

            val stats = deleteEntryWithStats(child)
            deletedFiles += stats.deletedFiles
            bytesFreed = saturatingAdd(bytesFreed, stats.bytesFreed)
            failedCount += stats.failedCount
        }

        return CacheDeleteResult(
            deletedFiles = deletedFiles,
            bytesFreed = bytesFreed,
            failedCount = failedCount,
        )
    }

    fun deleteSeparatedAudio(): CacheDeleteResult {
        val songDirs = layout.songsDir.listFiles().orEmpty()
        var deletedFiles = 0
        var bytesFreed = 0L
        val skippedLeased = mutableListOf<String>()
        var failedCount = 0

        for (songDir in songDirs) {
            val dirPath = songDir.toPath()
            if (Files.isSymbolicLink(dirPath) || !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
                continue
            }
            val songId = songDir.name
            val existingTargets = SEPARATED_AUDIO_FILENAMES
                .map { name -> File(songDir, name) }
                .filter { target -> isRegularNonSymlinkFile(target) }

            if (existingTargets.isEmpty()) {
                continue
            }

            val fileCount = existingTargets.size
            var targetBytes = 0L
            for (file in existingTargets) {
                targetBytes = saturatingAdd(targetBytes, safeFileSize(file))
            }

            when (leaseManager.twoPhaseDeleteAll(ActiveTakeLeaseManager.songKey(songId), existingTargets)) {
                TwoPhaseDeleteResult.Deleted -> {
                    deletedFiles += fileCount
                    bytesFreed = saturatingAdd(bytesFreed, targetBytes)
                    lruManager?.remove(ActiveTakeLeaseManager.songKey(songId))
                }
                TwoPhaseDeleteResult.InUse,
                TwoPhaseDeleteResult.AlreadyDeleting,
                -> {
                    skippedLeased.add(songId)
                }
                TwoPhaseDeleteResult.NotFound -> Unit
                is TwoPhaseDeleteResult.Failed -> {
                    failedCount += 1
                }
            }
        }

        return CacheDeleteResult(
            deletedFiles = deletedFiles,
            bytesFreed = bytesFreed,
            skippedLeasedSongIds = skippedLeased,
            failedCount = failedCount,
        )
    }

    fun loadSettings(): AppSettingsSnapshot {
        val loaded = prefsStore?.load() ?: AppSettingsSnapshot()
        return AppSettingsSnapshot(
            selectedModelId = normalizeModelId(loaded.selectedModelId),
            cacheLimitMib = normalizeCacheLimitMib(loaded.cacheLimitMib),
        )
    }

    fun saveSettings(settings: AppSettingsSnapshot) {
        val normalized = AppSettingsSnapshot(
            selectedModelId = normalizeModelId(settings.selectedModelId),
            cacheLimitMib = normalizeCacheLimitMib(settings.cacheLimitMib),
        )
        prefsStore?.save(normalized)
        lruManager?.updateMaxBytes(normalized.cacheLimitMib.toLong() * BYTES_PER_MIB)
    }

    private fun hasValidNonExpiredCheckpoint(jobDir: File, nowUtcMs: Long): Boolean {
        val checkpointFile = File(jobDir, MiswolfStorageLayout.CHECKPOINT_JSON_FILE)
        if (!isRegularNonSymlinkFile(checkpointFile)) return false
        val ageMs = nowUtcMs - jobDir.lastModified()
        if (ageMs > MiswolfStorageLayout.ORPHAN_TTL_MS) return false
        return try {
            val size = Files.size(checkpointFile.toPath())
            if (size <= 0L || size > JsonFileAppPreferencesStore.MAX_PREFS_BYTES) return false
            val content = checkpointFile.readText(Charsets.UTF_8)
            checkpointJson.parseToJsonElement(content) is JsonObject
        } catch (_: Exception) {
            false
        }
    }

    private data class DeleteStats(
        val deletedFiles: Int = 0,
        val bytesFreed: Long = 0L,
        val failedCount: Int = 0,
    )

    private fun deleteEntryWithStats(entry: File): DeleteStats {
        val path = entry.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return DeleteStats()
        }
        if (Files.isSymbolicLink(path)) {
            return if (entry.delete() || !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                DeleteStats()
            } else {
                DeleteStats(failedCount = 1)
            }
        }
        if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            val size = safeFileSize(entry)
            return if (entry.delete()) {
                DeleteStats(deletedFiles = 1, bytesFreed = size)
            } else if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                DeleteStats()
            } else {
                DeleteStats(failedCount = 1)
            }
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            return DeleteStats()
        }

        var deletedFiles = 0
        var bytesFreed = 0L
        var failedCount = 0
        val children = entry.listFiles().orEmpty()
        for (child in children) {
            val childStats = deleteEntryWithStats(child)
            deletedFiles += childStats.deletedFiles
            bytesFreed = saturatingAdd(bytesFreed, childStats.bytesFreed)
            failedCount += childStats.failedCount
        }
        if (!entry.delete() && Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            failedCount += 1
        }
        return DeleteStats(
            deletedFiles = deletedFiles,
            bytesFreed = bytesFreed,
            failedCount = failedCount,
        )
    }

    private fun computeSeparatedAudioBytes(): Long {
        val songDirs = layout.songsDir.listFiles().orEmpty()
        var total = 0L
        for (songDir in songDirs) {
            val dirPath = songDir.toPath()
            if (Files.isSymbolicLink(dirPath) || !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
                continue
            }
            for (fileName in SEPARATED_AUDIO_FILENAMES) {
                val target = File(songDir, fileName)
                if (isRegularNonSymlinkFile(target)) {
                    total = saturatingAdd(total, safeFileSize(target))
                }
            }
        }
        return total
    }

    private fun sumRegularFilesBytes(root: File): Long = countAndSizeRegularFiles(root).second

    private fun countAndSizeRegularFiles(root: File): Pair<Int, Long> {
        val rootPath = root.toPath()
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(rootPath)) {
            return 0 to 0L
        }
        if (Files.isRegularFile(rootPath, LinkOption.NOFOLLOW_LINKS)) {
            return 1 to safeFileSize(root)
        }
        if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) {
            return 0 to 0L
        }
        var count = 0
        var total = 0L
        val children = root.listFiles().orEmpty()
        for (child in children) {
            val childStats = countAndSizeRegularFiles(child)
            count += childStats.first
            total = saturatingAdd(total, childStats.second)
        }
        return count to total
    }

    private fun isRegularNonSymlinkFile(file: File): Boolean {
        val path = file.toPath()
        return Files.exists(path, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isSymbolicLink(path) &&
            Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
    }

    private fun safeFileSize(file: File): Long = try {
        Files.size(file.toPath()).coerceAtLeast(0L)
    } catch (_: Exception) {
        0L
    }

    companion object {
        const val BYTES_PER_MIB: Long = 1024L * 1024L

        private val checkpointJson = Json {
            ignoreUnknownKeys = true
        }

        private val SEPARATED_AUDIO_FILENAMES: List<String> = listOf(
            MiswolfStorageLayout.INST_PCM_FILE,
            MiswolfStorageLayout.REF_VOCAL_PCM_FILE,
            MiswolfStorageLayout.REF_FEATURES_BIN_FILE,
        )
    }
}

private fun normalizeModelId(modelId: String): String = when (modelId) {
    AppSettingsSnapshot.MODEL_HTDEMUCS -> AppSettingsSnapshot.MODEL_HTDEMUCS
    else -> AppSettingsSnapshot.MODEL_UMXHQ
}

private fun normalizeCacheLimitMib(cacheLimitMib: Int): Int = when (cacheLimitMib) {
    AppSettingsSnapshot.CACHE_LIMIT_1024_MIB -> AppSettingsSnapshot.CACHE_LIMIT_1024_MIB
    else -> AppSettingsSnapshot.CACHE_LIMIT_512_MIB
}

private fun saturatingAdd(a: Long, b: Long): Long {
    val safeA = a.coerceAtLeast(0L)
    val safeB = b.coerceAtLeast(0L)
    return if (safeA > Long.MAX_VALUE - safeB) Long.MAX_VALUE else safeA + safeB
}
