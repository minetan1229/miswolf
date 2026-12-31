package com.miswolf.app.storage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import com.miswolf.app.diagnostics.DiagnosticRingLogger
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Storage eviction classification per DD-5 §7.3.
 * Note: `meta.json` and `take_summary.json` are permanently protected and never indexed here.
 */
enum class LruItemKind {
    USER_PCM,
    SONG_LARGE_SET,
}

/**
 * Metadata index entry for global lifecycle-separated LRU eviction.
 */
data class LruEntry(
    val key: String,
    val kind: LruItemKind,
    val songId: String?,
    val takeId: String?,
    val sizeBytes: Long,
    val lastAccessedUtcMs: Long,
    val isPinned: Boolean,
    val targetFiles: List<File>,
) {
    init {
        require(sizeBytes >= 0L) { "sizeBytes must be non-negative, got $sizeBytes" }
    }
}

/**
 * Persistence interface for lightweight LRU metadata index (DD-5 §7.3).
 */
interface LruIndexStore {
    fun load(): List<LruEntry>
    fun save(entries: List<LruEntry>)
}

/**
 * JSON file-backed [LruIndexStore] using [MiswolfStorageLayout.atomicWriteBytes]
 * for durable atomic persistence.
 */
class JsonFileLruIndexStore(
    private val indexFile: File,
    private val allowedRootDir: File? = indexFile.parentFile,
) : LruIndexStore {
    override fun load(): List<LruEntry> {
        if (!indexFile.exists() || !indexFile.isFile) {
            return emptyList()
        }
        return try {
            val content = indexFile.readText(Charsets.UTF_8)
            val root = json.parseToJsonElement(content).jsonArray
            root.map { element ->
                val obj = element.jsonObject
                LruEntry(
                    key = obj.getValue("key").jsonPrimitive.content,
                    kind = LruItemKind.valueOf(obj.getValue("kind").jsonPrimitive.content),
                    songId = obj["song_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content,
                    takeId = obj["take_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content,
                    sizeBytes = obj.getValue("size_bytes").jsonPrimitive.long,
                    lastAccessedUtcMs = obj.getValue("last_accessed_utc_ms").jsonPrimitive.long,
                    isPinned = obj.getValue("is_pinned").jsonPrimitive.boolean,
                    targetFiles = obj.getValue("target_file_paths").jsonArray.mapNotNull { elem ->
                        val rawPath = elem.jsonPrimitive.content
                        if (rawPath.isBlank()) return@mapNotNull null
                        val file = File(rawPath)
                        val rootPrefix = allowedRootDir?.canonicalFile?.path?.let { root ->
                            if (root.endsWith(File.separator)) root else root + File.separator
                        }
                        if (rootPrefix != null) {
                            val canon = runCatching { file.canonicalPath }.getOrNull() ?: return@mapNotNull null
                            if (!canon.startsWith(rootPrefix)) return@mapNotNull null
                        }
                        file
                    },
                )
            }
        } catch (e: Exception) {
            DiagnosticRingLogger.shared.warn(
                "JsonFileLruIndexStore",
                "Corrupt LRU index ${indexFile.name}; quarantining and rebuilding: ${e.message}",
            )
            runCatching {
                val corruptCopy = File(indexFile.parentFile, "${indexFile.name}.corrupt")
                if (corruptCopy.exists()) corruptCopy.delete()
                indexFile.renameTo(corruptCopy)
            }
            emptyList()
        }
    }

    override fun save(entries: List<LruEntry>) {
        val payload = buildJsonArray {
            for (entry in entries) {
                add(
                    buildJsonObject {
                        put("key", entry.key)
                        put("kind", entry.kind.name)
                        if (entry.songId != null) put("song_id", entry.songId)
                        if (entry.takeId != null) put("take_id", entry.takeId)
                        put("size_bytes", entry.sizeBytes)
                        put("last_accessed_utc_ms", entry.lastAccessedUtcMs)
                        put("is_pinned", entry.isPinned)
                        put(
                            "target_file_paths",
                            buildJsonArray {
                                for (file in entry.targetFiles) {
                                    add(JsonPrimitive(file.path))
                                }
                            },
                        )
                    },
                )
            }
        }
        val encoded = json.encodeToString(JsonArray.serializer(), payload).toByteArray(Charsets.UTF_8)
        MiswolfStorageLayout.atomicWriteBytes(indexFile, encoded)
    }

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
        }
    }
}

data class LruEvictionReport(
    val evictedKeys: List<String>,
    val skippedLeasedKeys: List<String>,
    val bytesFreed: Long,
    val remainingBytes: Long,
)

/**
 * Global LRU storage manager enforcing DD-5 §7.3 eviction priority:
 * 1. Per karaoke song (excluding `_solo`): if unpinned `user.pcm` count exceeds 10,
 *    evict oldest unleased `user.pcm` entries until count <= 10.
 * 2. While total bytes exceed [maxBytes]: evict oldest unleased, unpinned `user.pcm`
 *    (including `_solo`).
 * 3. If still over [maxBytes]: evict oldest unleased, unpinned song large file sets
 *    (`inst.pcm`, `ref_vocal.pcm`, `ref_features.bin`), permanently preserving
 *    `meta.json` and `take_summary.json`.
 */
class StorageLruManager(
    private val leaseManager: ActiveTakeLeaseManager,
    maxBytes: Long = DEFAULT_MAX_BYTES,
    private val indexStore: LruIndexStore? = null,
) {
    private val lock = Any()
    private val enforceLock = Any()
    private val persistLock = Any()
    private val persistGeneration = AtomicLong(0L)
    private var lastPersistedGeneration: Long = 0L
    private val evictingKeys = HashSet<String>()
    private val entries = LinkedHashMap<String, LruEntry>()

    @Volatile
    var maxBytes: Long = maxBytes
        private set

    init {
        require(maxBytes in 1L..HARD_MAX_BYTES) {
            "maxBytes must be in 1..$HARD_MAX_BYTES, got $maxBytes"
        }
    }

    private var indexLoaded: Boolean = (indexStore == null)

    private fun ensureLoadedLocked() {
        if (indexLoaded) return
        indexLoaded = true
        val store = indexStore ?: return
        val restored = store.load()
        for (entry in restored) {
            runCatching {
                validateProtectedFiles(entry)
                entries[entry.key] = entry
            }.onFailure { err ->
                DiagnosticRingLogger.shared.warn("StorageLruManager", "Skipping invalid LRU entry ${entry.key}: ${err.message}")
            }
        }
    }

    fun updateMaxBytes(newMaxBytes: Long) {
        require(newMaxBytes in 1L..HARD_MAX_BYTES) {
            "maxBytes must be in 1..$HARD_MAX_BYTES, got $newMaxBytes"
        }
        synchronized(lock) {
            ensureLoadedLocked()
            maxBytes = newMaxBytes
        }
    }

    fun upsert(entry: LruEntry) {
        validateProtectedFiles(entry)
        val snap = synchronized(lock) {
            ensureLoadedLocked()
            entries[entry.key] = entry
            capturePersistSnapshotLocked()
        }
        persistOffLock(snap)
    }

    fun touch(key: String, accessedUtcMs: Long) {
        val snap = synchronized(lock) {
            ensureLoadedLocked()
            val existing = entries[key] ?: return
            entries[key] = existing.copy(lastAccessedUtcMs = accessedUtcMs)
            capturePersistSnapshotLocked()
        }
        persistOffLock(snap)
    }

    fun setPinned(key: String, pinned: Boolean) {
        val snap = synchronized(lock) {
            ensureLoadedLocked()
            val existing = entries[key] ?: return
            if (pinned && key in evictingKeys) return
            entries[key] = existing.copy(isPinned = pinned)
            capturePersistSnapshotLocked()
        }
        persistOffLock(snap)
    }

    fun togglePinnedByTakeId(takeId: String): Boolean? {
        var nextPinned: Boolean? = null
        val snap = synchronized(lock) {
            ensureLoadedLocked()
            val existing = entries.values.firstOrNull {
                it.kind == LruItemKind.USER_PCM && it.takeId == takeId && it.key !in evictingKeys
            } ?: return@synchronized null
            val toggled = !existing.isPinned
            entries[existing.key] = existing.copy(isPinned = toggled)
            nextPinned = toggled
            capturePersistSnapshotLocked()
        }
        if (snap != null) {
            persistOffLock(snap)
        }
        return nextPinned
    }

    fun remove(key: String): LruEntry? {
        var removed: LruEntry? = null
        val snap = synchronized(lock) {
            ensureLoadedLocked()
            removed = entries.remove(key)
            if (removed != null) capturePersistSnapshotLocked() else null
        }
        if (snap != null) {
            persistOffLock(snap)
        }
        return removed
    }

    fun totalBytes(): Long = synchronized(lock) {
            ensureLoadedLocked()
        entries.values.sumOf { it.sizeBytes }
    }

    fun snapshot(): List<LruEntry> = synchronized(lock) {
            ensureLoadedLocked()
        entries.values.toList()
    }

    fun enforceBudget(): LruEvictionReport = synchronized(enforceLock) {
        val evictedKeys = mutableListOf<String>()
        val skippedLeasedKeys = mutableListOf<String>()
        var bytesFreed = 0L
        val limit = maxBytes

        try {
            // Step 1: Per karaoke song cap (max 10 unpinned user.pcm, excluding _solo).
            val karaokeSongs: Map<String, List<LruEntry>> = synchronized(lock) {
                ensureLoadedLocked()
                entries.values
                    .filter {
                        it.kind == LruItemKind.USER_PCM &&
                            !it.isPinned &&
                            it.songId != null &&
                            it.songId != MiswolfStorageLayout.SOLO_DIR_NAME
                    }
                    .groupBy { it.songId!! }
            }

            for ((_, songTakes) in karaokeSongs) {
                if (songTakes.size <= MAX_UNPINNED_KARAOKE_TAKES_PER_SONG) continue
                val excessCount = songTakes.size - MAX_UNPINNED_KARAOKE_TAKES_PER_SONG
                val candidates = songTakes.sortedWith(
                    compareBy<LruEntry> { it.lastAccessedUtcMs }.thenBy { it.key },
                )
                var removedForSong = 0
                for (candidate in candidates) {
                    if (removedForSong >= excessCount) break
                    if (tryEvictEntry(candidate, persistImmediately = false)) {
                        evictedKeys.add(candidate.key)
                        bytesFreed += candidate.sizeBytes
                        removedForSong += 1
                    } else {
                        skippedLeasedKeys.add(candidate.key)
                    }
                }
            }

            // Step 2: Global cap — evict oldest unleased, unpinned user.pcm first (including _solo).
            if (totalBytes() > limit) {
                val userPcmCandidates = synchronized(lock) {
                    ensureLoadedLocked()
                    entries.values
                        .filter { it.kind == LruItemKind.USER_PCM && !it.isPinned }
                        .sortedWith(compareBy<LruEntry> { it.lastAccessedUtcMs }.thenBy { it.key })
                }
                for (candidate in userPcmCandidates) {
                    if (totalBytes() <= limit) break
                    if (tryEvictEntry(candidate, persistImmediately = false)) {
                        evictedKeys.add(candidate.key)
                        bytesFreed += candidate.sizeBytes
                    } else if (candidate.key !in skippedLeasedKeys) {
                        skippedLeasedKeys.add(candidate.key)
                    }
                }
            }

            // Step 3: Global cap — evict oldest unleased, unpinned song large file sets.
            if (totalBytes() > limit) {
                val songCandidates = synchronized(lock) {
                    ensureLoadedLocked()
                    entries.values
                        .filter { it.kind == LruItemKind.SONG_LARGE_SET && !it.isPinned }
                        .sortedWith(compareBy<LruEntry> { it.lastAccessedUtcMs }.thenBy { it.key })
                }
                for (candidate in songCandidates) {
                    if (totalBytes() <= limit) break
                    if (tryEvictEntry(candidate, persistImmediately = false)) {
                        evictedKeys.add(candidate.key)
                        bytesFreed += candidate.sizeBytes
                    } else if (candidate.key !in skippedLeasedKeys) {
                        skippedLeasedKeys.add(candidate.key)
                    }
                }
            }
        } finally {
            if (evictedKeys.isNotEmpty()) {
                val snap = synchronized(lock) {
                    ensureLoadedLocked()
                    capturePersistSnapshotLocked()
                }
                persistOffLock(snap)
            }
        }

        LruEvictionReport(
            evictedKeys = evictedKeys,
            skippedLeasedKeys = skippedLeasedKeys,
            bytesFreed = bytesFreed,
            remainingBytes = totalBytes(),
        )
    }

    private fun tryEvictEntry(entry: LruEntry, persistImmediately: Boolean = true): Boolean {
        val current = synchronized(lock) {
            ensureLoadedLocked()
            val latest = entries[entry.key]
            if (latest == null || latest.isPinned || entry.key in evictingKeys) {
                return false
            }
            evictingKeys.add(entry.key)
            latest
        }

        return try {
            val leaseKey = when (current.kind) {
                LruItemKind.USER_PCM -> {
                    if (current.takeId != null) ActiveTakeLeaseManager.takeKey(current.takeId) else current.key
                }
                LruItemKind.SONG_LARGE_SET -> {
                    if (current.songId != null) ActiveTakeLeaseManager.songKey(current.songId) else current.key
                }
            }

            val result = leaseManager.twoPhaseDeleteAll(leaseKey, current.targetFiles)
            val succeeded = result is TwoPhaseDeleteResult.Deleted || result is TwoPhaseDeleteResult.NotFound

            if (succeeded) {
                val snap = synchronized(lock) {
                    ensureLoadedLocked()
                    entries.remove(current.key)
                    if (persistImmediately) capturePersistSnapshotLocked() else null
                }
                if (snap != null) {
                    persistOffLock(snap)
                }
            }
            succeeded
        } finally {
            synchronized(lock) {
            ensureLoadedLocked()
                evictingKeys.remove(entry.key)
            }
        }
    }

    private fun capturePersistSnapshotLocked(): Pair<Long, List<LruEntry>>? {
        if (indexStore == null) return null
        val gen = persistGeneration.incrementAndGet()
        return gen to entries.values.toList()
    }

    private fun persistOffLock(snapshot: Pair<Long, List<LruEntry>>?) {
        val store = indexStore ?: return
        val (gen, list) = snapshot ?: return
        synchronized(persistLock) {
            if (gen <= lastPersistedGeneration) {
                return
            }
            runCatching {
                store.save(list)
                lastPersistedGeneration = gen
            }
        }
    }

    private fun validateProtectedFiles(entry: LruEntry) {
        for (file in entry.targetFiles) {
            require(!file.isDirectory) {
                "Directories must not be added to LRU index: ${file.path}"
            }
            val rawName = file.name.lowercase()
            val canonicalName = try {
                file.canonicalFile.name.lowercase()
            } catch (_: Exception) {
                rawName
            }
            require(
                rawName != MiswolfStorageLayout.META_JSON_FILE &&
                    rawName != MiswolfStorageLayout.TAKE_SUMMARY_JSON_FILE &&
                    canonicalName != MiswolfStorageLayout.META_JSON_FILE &&
                    canonicalName != MiswolfStorageLayout.TAKE_SUMMARY_JSON_FILE,
            ) {
                "Protected metadata file must never be added to LRU index: ${file.name}"
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 512L * 1024L * 1024L
        const val HARD_MAX_BYTES: Long = 1_024L * 1024L * 1024L
        const val MAX_UNPINNED_KARAOKE_TAKES_PER_SONG: Int = 10
    }
}
