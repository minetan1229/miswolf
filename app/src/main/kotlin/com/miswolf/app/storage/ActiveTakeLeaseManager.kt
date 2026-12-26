package com.miswolf.app.storage

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

sealed interface TwoPhaseDeleteResult {
    data object Deleted : TwoPhaseDeleteResult
    data object NotFound : TwoPhaseDeleteResult
    data object InUse : TwoPhaseDeleteResult
    data object AlreadyDeleting : TwoPhaseDeleteResult
    data class Failed(val reason: String, val cause: Throwable? = null) : TwoPhaseDeleteResult
}

data class OrphanRecoveryReport(
    val deletedDeletingEntries: Int,
    val deletedStagingDirs: Int,
    val deletedTmpFiles: Int,
)

/**
 * Idempotent lease token preventing double-release reference count underflow.
 */
class LeaseToken internal constructor(
    val key: String,
    private val onRelease: (String) -> Unit,
) : Closeable {
    private val closed = AtomicBoolean(false)

    val isClosed: Boolean
        get() = closed.get()

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            onRelease(key)
        }
    }
}

/**
 * Combined lease token holding `song_id` and `take_id` in strict global lock order.
 */
class SongAndTakeLease internal constructor(
    val songLease: LeaseToken,
    val takeLease: LeaseToken,
) : Closeable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                takeLease.close()
            } finally {
                songLease.close()
            }
        }
    }
}

/**
 * Zero-TOCTOU lease manager serializing `acquire`, `release`, and two-phase deletion
 * under a single lock (DD-5 §7.2).
 */
class ActiveTakeLeaseManager(
    private val layout: MiswolfStorageLayout,
) {
    private val lock = Any()
    private val refCounts = HashMap<String, Int>()
    private val deletingKeys = HashSet<String>()
    private val activeDeletingSlots = LinkedHashSet<String>()

    /**
     * Acquires a lease for [key]. Returns `null` immediately if [key] is currently being deleted.
     */
    fun acquire(key: String): LeaseToken? {
        synchronized(lock) {
            if (key in deletingKeys) {
                return null
            }
            val current = refCounts[key] ?: 0
            check(current < Int.MAX_VALUE) { "Lease refCount overflow for key: $key" }
            refCounts[key] = current + 1
            return LeaseToken(key = key, onRelease = ::release)
        }
    }

    /**
     * Acquires leases in the fixed global order `song_id -> take_id`.
     * Automatically rolls back the `song_id` lease if `take_id` acquisition fails.
     */
    fun acquireSongAndTake(songId: String, takeId: String): SongAndTakeLease? {
        val songLease = acquire(songKey(songId)) ?: return null
        val takeLease = acquire(takeKey(takeId))
        if (takeLease == null) {
            songLease.close()
            return null
        }
        return SongAndTakeLease(songLease = songLease, takeLease = takeLease)
    }

    fun activeRefCount(key: String): Int = synchronized(lock) {
        refCounts[key] ?: 0
    }

    fun isDeleting(key: String): Boolean = synchronized(lock) {
        key in deletingKeys
    }

    internal fun isDeletingSlotActive(slotName: String): Boolean = synchronized(lock) {
        slotName in activeDeletingSlots
    }

    /**
     * Performs two-phase deletion for a single target by delegating to [twoPhaseDeleteAll].
     */
    fun twoPhaseDelete(key: String, target: File): TwoPhaseDeleteResult =
        twoPhaseDeleteAll(key, listOf(target))

    /**
     * Performs atomic batch two-phase deletion for [targets]:
     * 1. Under the single lock, verifies `refCount == 0`, marks [key] as deleting, and
     *    atomically renames all existing non-symlink targets into a single `deleting/<uuid>/` slot.
     * 2. Outside the lock, fsyncs affected parent directories and recursively removes
     *    the staged deletion slot directory.
     */
    fun twoPhaseDeleteAll(key: String, targets: List<File>): TwoPhaseDeleteResult {
        if (targets.isEmpty()) {
            return TwoPhaseDeleteResult.NotFound
        }
        val validatedTargets = targets.map { target ->
            val safeName = MiswolfStorageLayout.requireSafeSegment(target.name, "target.name")
            target to safeName
        }

        var slotDir: File? = null
        var slotName: String? = null
        val movedPairs = mutableListOf<Pair<File, File>>()
        val parentsToFsync = LinkedHashSet<File>()
        var markedDeleting = false
        var slotCreated = false
        var moveError: Throwable? = null

        try {
            synchronized(lock) {
                if (key in deletingKeys) {
                    return TwoPhaseDeleteResult.AlreadyDeleting
                }
                if ((refCounts[key] ?: 0) > 0) {
                    return TwoPhaseDeleteResult.InUse
                }
                val existingTargets = validatedTargets.filter { (target, _) ->
                    val path = target.toPath()
                    Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path)
                }
                if (existingTargets.isEmpty()) {
                    return TwoPhaseDeleteResult.NotFound
                }

                deletingKeys.add(key)
                markedDeleting = true

                val uuid = UUID.randomUUID().toString()
                val createdSlot = layout.deletingSlotDir(uuid)
                slotDir = createdSlot
                slotName = createdSlot.name
                activeDeletingSlots.add(createdSlot.name)
                if (!createdSlot.exists() && !createdSlot.mkdirs()) {
                    return TwoPhaseDeleteResult.Failed("Failed to create deleting slot: ${createdSlot.absolutePath}")
                }
                slotCreated = true

                try {
                    for ((index, pair) in existingTargets.withIndex()) {
                        val (target, safeName) = pair
                        val stagedName = if (existingTargets.size == 1) safeName else "${index}_$safeName"
                        val stagedTarget = File(createdSlot, stagedName)
                        MiswolfStorageLayout.moveAtomically(target, stagedTarget)
                        movedPairs.add(target to stagedTarget)
                        target.parentFile?.let { parentsToFsync.add(it) }
                    }
                } catch (t: Throwable) {
                    moveError = t
                    for ((original, staged) in movedPairs.asReversed()) {
                        try {
                            MiswolfStorageLayout.moveAtomically(staged, original)
                        } catch (_: Throwable) {
                            // Leave in slotDir for orphan recovery if rollback fails.
                        }
                    }
                }
            }

            val resolvedSlotDir = slotDir
                ?: return TwoPhaseDeleteResult.Failed("Deleting slot was not initialized")

            if (moveError != null) {
                if (slotCreated) {
                    try {
                        resolvedSlotDir.deleteRecursively()
                    } catch (_: Throwable) {
                        // Best-effort cleanup outside lock.
                    }
                }
                return TwoPhaseDeleteResult.Failed("Atomic rename to deleting slot failed", moveError)
            }

            for (parent in parentsToFsync) {
                if (parent.isDirectory) {
                    MiswolfStorageLayout.fsyncDirectory(parent)
                }
            }

            val deleted = resolvedSlotDir.deleteRecursively()
            return if (deleted || !resolvedSlotDir.exists()) {
                TwoPhaseDeleteResult.Deleted
            } else {
                TwoPhaseDeleteResult.Failed("Failed to delete staged slot: ${resolvedSlotDir.absolutePath}")
            }
        } catch (t: Throwable) {
            return TwoPhaseDeleteResult.Failed(
                "Two-phase delete failed: ${t.message ?: t::class.java.simpleName}",
                t,
            )
        } finally {
            if (markedDeleting || slotName != null) {
                synchronized(lock) {
                    slotName?.let { activeDeletingSlots.remove(it) }
                    if (markedDeleting) {
                        deletingKeys.remove(key)
                    }
                }
            }
        }
    }

    /**
     * Recovers orphan artifacts on startup per DD-5 §7.2:
     * - Leftover entries under `deleting/` (skipping slots currently in-flight)
     * - Orphan `staging/<job_id>/` directories not in [activeJobIds] that either lack
     *   `checkpoint.json` or are older than 7 days
     * - Leftover `staging/<job_id>/out/ .tmp` files for inactive jobs
     */
    fun recoverOrphans(
        activeJobIds: Set<String>,
        nowUtcMs: Long,
    ): OrphanRecoveryReport {
        val deletingTargets: List<File>
        val stagingDirsToRemove = mutableListOf<File>()
        val tmpFilesToRemove = mutableListOf<File>()

        synchronized(lock) {
            deletingTargets = layout.deletingDir.listFiles().orEmpty()
                .filter { it.name !in activeDeletingSlots }
                .toList()

            val stagingChildren = layout.stagingDir.listFiles().orEmpty()
            for (jobDir in stagingChildren) {
                if (!jobDir.isDirectory) continue
                val jobId = jobDir.name
                if (jobId in activeJobIds) continue

                val checkpointFile = File(jobDir, MiswolfStorageLayout.CHECKPOINT_JSON_FILE)
                val ageMs = nowUtcMs - jobDir.lastModified()
                val shouldRemoveDir = !checkpointFile.exists() || ageMs > ORPHAN_STAGING_MAX_AGE_MS

                if (shouldRemoveDir) {
                    stagingDirsToRemove.add(jobDir)
                } else {
                    val outDir = File(jobDir, MiswolfStorageLayout.OUT_DIR_NAME)
                    val outFiles = outDir.listFiles().orEmpty()
                    for (outFile in outFiles) {
                        if (outFile.isFile && outFile.name.endsWith(".tmp")) {
                            tmpFilesToRemove.add(outFile)
                        }
                    }
                }
            }
        }

        var deletedDeleting = 0
        for (child in deletingTargets) {
            if (child.deleteRecursively()) {
                deletedDeleting += 1
            }
        }

        var deletedStaging = 0
        for (jobDir in stagingDirsToRemove) {
            if (jobDir.deleteRecursively()) {
                deletedStaging += 1
            }
        }

        var deletedTmp = 0
        for (outFile in tmpFilesToRemove) {
            if (outFile.delete()) {
                deletedTmp += 1
            }
        }

        return OrphanRecoveryReport(
            deletedDeletingEntries = deletedDeleting,
            deletedStagingDirs = deletedStaging,
            deletedTmpFiles = deletedTmp,
        )
    }

    private fun release(key: String) {
        synchronized(lock) {
            val current = refCounts[key] ?: return
            if (current <= 1) {
                refCounts.remove(key)
            } else {
                refCounts[key] = current - 1
            }
        }
    }

    companion object {
        const val ORPHAN_STAGING_MAX_AGE_MS: Long = 7L * 24L * 60L * 60L * 1000L

        fun songKey(songId: String): String = "song:$songId"

        fun takeKey(takeId: String): String = "take:$takeId"
    }
}
