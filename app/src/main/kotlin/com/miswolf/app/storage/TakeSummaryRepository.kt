package com.miswolf.app.storage

import com.miswolf.app.diagnostics.DiagnosticRingLogger
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.domain.contracts.BaselineSource
import com.miswolf.domain.contracts.DiagnosisSummaryDto
import com.miswolf.domain.contracts.ExpressionAdviceDto
import com.miswolf.domain.contracts.FindingCategory
import com.miswolf.domain.contracts.FindingDto
import com.miswolf.domain.contracts.KaraokeMetricsDto
import com.miswolf.domain.contracts.ParamValue
import com.miswolf.domain.contracts.SingingMode
import com.miswolf.domain.contracts.SoloMetricsDto
import com.miswolf.domain.contracts.SourceSpanDto
import com.miswolf.domain.contracts.SuppressedNoteDto
import com.miswolf.domain.contracts.Tier0RejectReason
import com.miswolf.domain.contracts.Tier0Status
import com.miswolf.domain.contracts.Tier0Warning
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

data class StoredTakeRecord(
    val summary: DiagnosisSummaryDto,
    val songTitle: String?,
    val hasPcmAudio: Boolean,
    val hasSongAudio: Boolean,
    val isPinned: Boolean,
)

/**
 * Pure-JVM repository for persisting and loading `take_summary.json` metadata
 * using plugin-free `kotlinx.serialization.json`.
 *
 * `take_summary.json` is permanently excluded from LRU eviction (DD-5 §7.3).
 */
class TakeSummaryRepository(
    private val layout: MiswolfStorageLayout,
    private val lruManager: StorageLruManager? = null,
) {
    fun saveSummary(summary: DiagnosisSummaryDto) {
        val safeTakeId = MiswolfStorageLayout.requireSafeSegment(summary.takeId, "takeId")
        val targetFile = when (summary.mode) {
            SingingMode.SOLO -> layout.soloTakeSummaryFile(safeTakeId)
            SingingMode.KARAOKE -> {
                val rawSongId = summary.songId
                    ?: throw IllegalArgumentException("KARAOKE summary requires non-null songId")
                val safeSongId = MiswolfStorageLayout.requireSafeSegment(rawSongId, "songId")
                layout.takeSummaryFile(safeSongId, safeTakeId)
            }
        }
        val payload = encodeSummary(summary)
        val bytes = json.encodeToString(JsonObject.serializer(), payload).toByteArray(Charsets.UTF_8)
        MiswolfStorageLayout.atomicWriteBytes(targetFile, bytes)
    }

    fun loadSummary(takeId: String, mode: SingMode, songId: String?): StoredTakeRecord? {
        val safeTakeId = safeSegmentOrNull(takeId) ?: return null
        val (safeSongId, takeDir, summaryFile) = when (mode) {
            SingMode.SOLO -> {
                Triple(null, layout.soloTakeDir(safeTakeId), layout.soloTakeSummaryFile(safeTakeId))
            }
            SingMode.KARAOKE -> {
                val validatedSongId = songId?.let { safeSegmentOrNull(it) } ?: return null
                Triple(
                    validatedSongId,
                    layout.takeDir(validatedSongId, safeTakeId),
                    layout.takeSummaryFile(validatedSongId, safeTakeId),
                )
            }
        }

        val parentDirs = buildList {
            add(layout.rootDir)
            add(layout.takesDir)
            if (safeSongId == null) {
                add(layout.soloTakesDir)
            } else {
                add(layout.songTakesDir(safeSongId))
            }
            add(takeDir)
        }
        if (parentDirs.any { isSymlink(it) }) {
            return null
        }

        val rawBytes = readBoundedRegularFile(summaryFile, MAX_SUMMARY_BYTES) ?: return null
        val summary = try {
            val root = json.parseToJsonElement(rawBytes.toString(Charsets.UTF_8)).jsonObject
            decodeSummary(root)
        } catch (e: Exception) {
            DiagnosticRingLogger.shared.warn("TakeSummaryRepository", "Failed to parse ${summaryFile.name}: ${e.message}")
            return null
        }

        if (summary.takeId != safeTakeId ||
            summary.mode.toSingMode() != mode ||
            summary.songId != safeSongId
        ) {
            return null
        }

        val pcmFile = File(takeDir, MiswolfStorageLayout.USER_PCM_FILE)
        val hasPcmAudio = isNonEmptyRegularNonSymlink(pcmFile)

        val hasSongAudio = if (mode == SingMode.KARAOKE && safeSongId != null) {
            checkSongAudioAvailable(safeSongId)
        } else {
            false
        }

        val songTitle = if (mode == SingMode.KARAOKE && safeSongId != null) {
            readSongTitle(safeSongId)
        } else {
            null
        }

        val pinnedKeys = readPinnedTakeIds()
        val isPinned = safeTakeId in pinnedKeys

        return StoredTakeRecord(
            summary = summary,
            songTitle = songTitle,
            hasPcmAudio = hasPcmAudio,
            hasSongAudio = hasSongAudio,
            isPinned = isPinned,
        )
    }

    fun loadAllTakeRecords(): List<StoredTakeRecord> {
        if (isSymlink(layout.rootDir) || isSymlink(layout.takesDir)) {
            return emptyList()
        }
        val takesDir = layout.takesDir
        if (!isDirectoryNonSymlink(takesDir)) {
            return emptyList()
        }

        val pinnedTakeIds = readPinnedTakeIds()
        val records = mutableListOf<StoredTakeRecord>()

        // 1. Scan takes/_solo/*/
        val soloDir = layout.soloTakesDir
        if (isDirectoryNonSymlink(soloDir)) {
            val soloChildren = soloDir.listFiles().orEmpty()
            for (takeDir in soloChildren) {
                if (records.size >= MAX_HISTORY_RECORDS) break
                val takeId = safeSegmentOrNull(takeDir.name) ?: continue
                if (!isDirectoryNonSymlink(takeDir)) continue
                val record = readTakeRecordFromDir(
                    takeDir = takeDir,
                    expectedTakeId = takeId,
                    mode = SingMode.SOLO,
                    songId = null,
                    songTitle = null,
                    hasSongAudio = false,
                    pinnedTakeIds = pinnedTakeIds,
                )
                if (record != null) {
                    records.add(record)
                }
            }
        }

        // 2. Scan takes/<song_id>/*/ (skip _solo)
        val songDirs = takesDir.listFiles().orEmpty()
        for (songTakesDir in songDirs) {
            if (records.size >= MAX_HISTORY_RECORDS) break
            val dirName = songTakesDir.name
            if (dirName == MiswolfStorageLayout.SOLO_DIR_NAME) continue
            val songId = safeSegmentOrNull(dirName) ?: continue
            if (!isDirectoryNonSymlink(songTakesDir)) continue

            val songTitle = readSongTitle(songId)
            val hasSongAudio = checkSongAudioAvailable(songId)

            val takeChildren = songTakesDir.listFiles().orEmpty()
            for (takeDir in takeChildren) {
                if (records.size >= MAX_HISTORY_RECORDS) break
                val takeId = safeSegmentOrNull(takeDir.name) ?: continue
                if (!isDirectoryNonSymlink(takeDir)) continue
                val record = readTakeRecordFromDir(
                    takeDir = takeDir,
                    expectedTakeId = takeId,
                    mode = SingMode.KARAOKE,
                    songId = songId,
                    songTitle = songTitle,
                    hasSongAudio = hasSongAudio,
                    pinnedTakeIds = pinnedTakeIds,
                )
                if (record != null) {
                    records.add(record)
                }
            }
        }

        return records.sortedWith(
            compareByDescending<StoredTakeRecord> { it.summary.createdAtUtc }
                .thenByDescending { it.summary.takeId },
        )
    }

    private fun readTakeRecordFromDir(
        takeDir: File,
        expectedTakeId: String,
        mode: SingMode,
        songId: String?,
        songTitle: String?,
        hasSongAudio: Boolean,
        pinnedTakeIds: Set<String>,
    ): StoredTakeRecord? {
        val summaryFile = File(takeDir, MiswolfStorageLayout.TAKE_SUMMARY_JSON_FILE)
        val rawBytes = readBoundedRegularFile(summaryFile, MAX_SUMMARY_BYTES) ?: return null
        val summary = try {
            val root = json.parseToJsonElement(rawBytes.toString(Charsets.UTF_8)).jsonObject
            decodeSummary(root)
        } catch (e: Exception) {
            DiagnosticRingLogger.shared.warn("TakeSummaryRepository", "Failed to parse ${summaryFile.name}: ${e.message}")
            return null
        }

        if (summary.takeId != expectedTakeId ||
            summary.mode.toSingMode() != mode ||
            summary.songId != songId
        ) {
            return null
        }

        val pcmFile = File(takeDir, MiswolfStorageLayout.USER_PCM_FILE)
        val hasPcmAudio = isNonEmptyRegularNonSymlink(pcmFile)
        val isPinned = expectedTakeId in pinnedTakeIds

        return StoredTakeRecord(
            summary = summary,
            songTitle = songTitle,
            hasPcmAudio = hasPcmAudio,
            hasSongAudio = if (mode == SingMode.KARAOKE && songId != null) hasSongAudio else false,
            isPinned = isPinned,
        )
    }

    private fun checkSongAudioAvailable(songId: String): Boolean {
        if (isSymlink(layout.rootDir) || isSymlink(layout.songsDir)) return false
        val songDir = layout.songDir(songId)
        if (!isDirectoryNonSymlink(songDir)) return false
        val instFile = layout.songInstFile(songId)
        val refVocalFile = layout.songRefVocalFile(songId)
        return isNonEmptyRegularNonSymlink(instFile) && isNonEmptyRegularNonSymlink(refVocalFile)
    }

    private fun readSongTitle(songId: String): String? {
        if (isSymlink(layout.rootDir) || isSymlink(layout.songsDir)) return null
        val songDir = layout.songDir(songId)
        if (!isDirectoryNonSymlink(songDir)) return null
        val metaFile = layout.songMetaFile(songId)
        val bytes = readBoundedRegularFile(metaFile, MAX_META_BYTES) ?: return null
        return try {
            val root = json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
            val rawTitle = optionalString(root, "title") ?: return null
            sanitizeSongTitle(rawTitle)
        } catch (e: Exception) {
            DiagnosticRingLogger.shared.warn("TakeSummaryRepository", "Failed to parse meta.json for $songId: ${e.message}")
            null
        }
    }

    private fun readPinnedTakeIds(): Set<String> {
        val manager = lruManager ?: return emptySet()
        return manager.snapshot()
            .asSequence()
            .filter { it.kind == LruItemKind.USER_PCM && it.isPinned && it.takeId != null }
            .mapNotNull { it.takeId }
            .toSet()
    }

    companion object {
        const val MAX_SUMMARY_BYTES: Int = 256 * 1024
        const val MAX_META_BYTES: Int = 64 * 1024
        const val MAX_TITLE_LENGTH: Int = 120
        const val MAX_HISTORY_RECORDS: Int = 1_000

        private val json = Json {
            ignoreUnknownKeys = true
            allowSpecialFloatingPointValues = false
            isLenient = false
        }

        fun lruKeyForTake(mode: SingMode, songId: String?, takeId: String): String {
            return "user:$takeId"
        }

        private fun safeSegmentOrNull(segment: String): String? = try {
            MiswolfStorageLayout.requireSafeSegment(segment, "segment")
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun sanitizeSongTitle(raw: String): String? {
            val sb = StringBuilder(raw.length.coerceAtMost(MAX_TITLE_LENGTH))
            var prevSpace = true
            var i = 0
            while (i < raw.length) {
                val cp = raw.codePointAt(i)
                val charCount = Character.charCount(cp)
                i += charCount
                when {
                    Character.getType(cp) == Character.FORMAT.toInt() -> Unit
                    Character.isWhitespace(cp) -> {
                        if (!prevSpace) {
                            if (sb.length + 1 > MAX_TITLE_LENGTH) break
                            sb.append(' ')
                            prevSpace = true
                        }
                    }
                    Character.isISOControl(cp) -> Unit
                    else -> {
                        if (sb.length + charCount > MAX_TITLE_LENGTH) break
                        sb.appendCodePoint(cp)
                        prevSpace = false
                    }
                }
            }
            val cleaned = sb.toString().trim()
            return cleaned.takeIf { it.isNotEmpty() }
        }

        private fun SingingMode.toSingMode(): SingMode = when (this) {
            SingingMode.SOLO -> SingMode.SOLO
            SingingMode.KARAOKE -> SingMode.KARAOKE
        }

        private fun isSymlink(file: File): Boolean = try {
            Files.isSymbolicLink(file.toPath())
        } catch (_: Exception) {
            true
        }

        private fun isDirectoryNonSymlink(dir: File): Boolean = try {
            val path: Path = dir.toPath()
            !Files.isSymbolicLink(path) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            false
        }

        private fun isNonEmptyRegularNonSymlink(file: File): Boolean = try {
            val path: Path = file.toPath()
            !Files.isSymbolicLink(path) &&
                Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                Files.size(path) > 0L
        } catch (_: Exception) {
            false
        }

        private fun readBoundedRegularFile(file: File, maxBytes: Int): ByteArray? {
            return try {
                val path = file.toPath()
                if (Files.isSymbolicLink(path)) return null
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
                val size = Files.size(path)
                if (size < 0L || size > maxBytes.toLong()) return null
                Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
                    val out = ByteArrayOutputStream(size.toInt().coerceAtLeast(0))
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        total += read
                        if (total > maxBytes) return null
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }
            } catch (_: Exception) {
                null
            }
        }

        private fun encodeSummary(summary: DiagnosisSummaryDto): JsonObject = buildJsonObject {
            put("schema_version", summary.schemaVersion)
            put("take_id", summary.takeId)
            if (summary.songId != null) put("song_id", summary.songId)
            put("created_at_utc", summary.createdAtUtc)
            put("mode", encodeSingingMode(summary.mode))
            put("baseline_source", encodeBaselineSource(summary.baselineSource))
            put("tier0_status", encodeTier0Status(summary.tier0Status))
            val rejectReason = summary.tier0RejectReason
            if (rejectReason != null) {
                put("tier0_reject_reason", rejectReason.name)
            }
            put(
                "tier0_warnings",
                buildJsonArray {
                    for (warning in summary.tier0Warnings) {
                        add(JsonPrimitive(warning.name))
                    }
                },
            )
            put("octave_shift", summary.octaveShift)
            put("take_start_media_frame", summary.takeStartMediaFrame)
            put("solo_metrics", encodeSoloMetrics(summary.soloMetrics))
            val karaokeMetrics = summary.karaokeMetrics
            if (karaokeMetrics != null) {
                put("karaoke_metrics", encodeKaraokeMetrics(karaokeMetrics))
            }
            put(
                "priority_issues",
                buildJsonArray {
                    for (finding in summary.priorityIssues) {
                        add(encodeFinding(finding))
                    }
                },
            )
            put(
                "timbre_options",
                buildJsonArray {
                    for (finding in summary.timbreOptions) {
                        add(encodeFinding(finding))
                    }
                },
            )
            put(
                "expression_advice",
                buildJsonArray {
                    for (advice in summary.expressionAdvice) {
                        add(encodeExpressionAdvice(advice))
                    }
                },
            )
            put(
                "suppressed_notes",
                buildJsonArray {
                    for (note in summary.suppressedNotes) {
                        add(encodeSuppressedNote(note))
                    }
                },
            )
        }

        private fun encodeSoloMetrics(metrics: SoloMetricsDto): JsonObject = buildJsonObject {
            put("voiced_duration_ms", metrics.voicedDurationMs)
            put("pitch_stability_score", requireFinite(metrics.pitchStabilityScore, "pitch_stability_score"))
            put("dynamics_range_db", requireFinite(metrics.dynamicsRangeDb, "dynamics_range_db"))
            put("snr_db", requireFinite(metrics.snrDb, "snr_db"))
        }

        private fun encodeKaraokeMetrics(metrics: KaraokeMetricsDto): JsonObject = buildJsonObject {
            put("pitch_match_pct", requireFinite(metrics.pitchMatchPct, "pitch_match_pct"))
            put("rhythm_error_mean_ms", requireFinite(metrics.rhythmErrorMeanMs, "rhythm_error_mean_ms"))
            put("rhythm_abs_error_mean_ms", requireFinite(metrics.rhythmAbsErrorMeanMs, "rhythm_abs_error_mean_ms"))
            put("rhythm_error_sd_ms", requireFinite(metrics.rhythmErrorSdMs, "rhythm_error_sd_ms"))
            put("rhythm_lag_saturated", metrics.rhythmLagSaturated)
        }

        private fun encodeFinding(finding: FindingDto): JsonObject = buildJsonObject {
            put("rule_id", finding.ruleId)
            put("category", encodeFindingCategory(finding.category))
            put("tier", finding.tier)
            put("priority", finding.priority)
            put("is_vocal_safety_load", finding.isVocalSafetyLoad)
            put("message_key", finding.messageKey)
            put("params", encodeParams(finding.params))
            put("start_ms", finding.startMs)
            put("end_ms", finding.endMs)
            put("is_song_wide", finding.isSongWide)
        }

        private fun encodeExpressionAdvice(advice: ExpressionAdviceDto): JsonObject = buildJsonObject {
            put("rule_id", advice.ruleId)
            put("category", encodeFindingCategory(advice.category))
            put("tier", advice.tier)
            put("priority", advice.priority)
            put("is_vocal_safety_load", advice.isVocalSafetyLoad)
            put("message_key", advice.messageKey)
            put("params", encodeParams(advice.params))
            put(
                "source_span",
                buildJsonObject {
                    put("start_ms", advice.sourceSpan.startMs)
                    put("end_ms", advice.sourceSpan.endMs)
                    put("is_song_wide", advice.sourceSpan.isSongWide)
                },
            )
        }

        private fun encodeSuppressedNote(note: SuppressedNoteDto): JsonObject = buildJsonObject {
            put("rule_id", note.ruleId)
            put("message_key", note.messageKey)
            put("params", encodeParams(note.params))
        }

        private fun encodeParams(params: Map<String, ParamValue>): JsonObject = buildJsonObject {
            for ((k, v) in params) {
                when (v) {
                    is ParamValue.Str -> put(k, v.value)
                    is ParamValue.Num -> put(k, requireFinite(v.value, "params.$k"))
                    is ParamValue.IntVal -> put(k, v.value)
                    is ParamValue.Bool -> put(k, v.value)
                }
            }
        }

        private fun decodeSummary(obj: JsonObject): DiagnosisSummaryDto {
            val schemaVersion = obj["schema_version"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.int ?: 1
            require(schemaVersion == 1) { "Unsupported schema_version: $schemaVersion" }
            val takeId = requireString(obj, "take_id")
            val songId = optionalString(obj, "song_id")
            val createdAtUtc = requireString(obj, "created_at_utc")
            val mode = decodeSingingMode(requireString(obj, "mode"))
            val baselineSource = decodeBaselineSource(requireString(obj, "baseline_source"))
            val tier0Status = decodeTier0Status(requireString(obj, "tier0_status"))
            val tier0RejectReason = optionalString(obj, "tier0_reject_reason")
                ?.let { decodeTier0RejectReason(it) }
            val tier0Warnings = obj["tier0_warnings"]
                ?.takeUnless { it is JsonNull }
                ?.jsonArray
                ?.map { element ->
                    require(element is JsonPrimitive && element.isString) {
                        "tier0_warnings element must be a string"
                    }
                    decodeTier0Warning(element.content)
                }
                ?: emptyList()
            val octaveShift = obj["octave_shift"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.int ?: 0
            val takeStartMediaFrame = obj["take_start_media_frame"]
                ?.takeUnless { it is JsonNull }
                ?.jsonPrimitive
                ?.long
                ?: 0L
            val soloMetrics = decodeSoloMetrics(obj.getValue("solo_metrics").jsonObject)
            val karaokeMetrics = obj["karaoke_metrics"]
                ?.takeUnless { it is JsonNull }
                ?.jsonObject
                ?.let { decodeKaraokeMetrics(it) }
            val priorityIssues = obj["priority_issues"]
                ?.takeUnless { it is JsonNull }
                ?.jsonArray
                ?.map { decodeFinding(it.jsonObject) }
                ?: emptyList()
            val timbreOptions = obj["timbre_options"]
                ?.takeUnless { it is JsonNull }
                ?.jsonArray
                ?.map { decodeFinding(it.jsonObject) }
                ?: emptyList()
            val expressionAdvice = obj["expression_advice"]
                ?.takeUnless { it is JsonNull }
                ?.jsonArray
                ?.map { decodeExpressionAdvice(it.jsonObject) }
                ?: emptyList()
            val suppressedNotes = obj["suppressed_notes"]
                ?.takeUnless { it is JsonNull }
                ?.jsonArray
                ?.map { decodeSuppressedNote(it.jsonObject) }
                ?: emptyList()

            return DiagnosisSummaryDto(
                schemaVersion = schemaVersion,
                takeId = takeId,
                songId = songId,
                createdAtUtc = createdAtUtc,
                mode = mode,
                baselineSource = baselineSource,
                tier0Status = tier0Status,
                tier0RejectReason = tier0RejectReason,
                tier0Warnings = tier0Warnings,
                octaveShift = octaveShift,
                takeStartMediaFrame = takeStartMediaFrame,
                soloMetrics = soloMetrics,
                karaokeMetrics = karaokeMetrics,
                priorityIssues = priorityIssues,
                timbreOptions = timbreOptions,
                expressionAdvice = expressionAdvice,
                suppressedNotes = suppressedNotes,
            )
        }

        private fun decodeSoloMetrics(obj: JsonObject): SoloMetricsDto = SoloMetricsDto(
            voicedDurationMs = obj.getValue("voiced_duration_ms").jsonPrimitive.long,
            pitchStabilityScore = requireFinite(
                obj.getValue("pitch_stability_score").jsonPrimitive.double,
                "pitch_stability_score",
            ),
            dynamicsRangeDb = requireFinite(
                obj.getValue("dynamics_range_db").jsonPrimitive.double,
                "dynamics_range_db",
            ),
            snrDb = requireFinite(obj.getValue("snr_db").jsonPrimitive.double, "snr_db"),
        )

        private fun decodeKaraokeMetrics(obj: JsonObject): KaraokeMetricsDto = KaraokeMetricsDto(
            pitchMatchPct = requireFinite(
                obj.getValue("pitch_match_pct").jsonPrimitive.double,
                "pitch_match_pct",
            ),
            rhythmErrorMeanMs = requireFinite(
                obj.getValue("rhythm_error_mean_ms").jsonPrimitive.double,
                "rhythm_error_mean_ms",
            ),
            rhythmAbsErrorMeanMs = requireFinite(
                obj.getValue("rhythm_abs_error_mean_ms").jsonPrimitive.double,
                "rhythm_abs_error_mean_ms",
            ),
            rhythmErrorSdMs = requireFinite(
                obj.getValue("rhythm_error_sd_ms").jsonPrimitive.double,
                "rhythm_error_sd_ms",
            ),
            rhythmLagSaturated = obj.getValue("rhythm_lag_saturated").jsonPrimitive.boolean,
        )

        private fun decodeFinding(obj: JsonObject): FindingDto = FindingDto(
            ruleId = requireString(obj, "rule_id"),
            category = decodeFindingCategory(requireString(obj, "category")),
            tier = obj.getValue("tier").jsonPrimitive.int,
            priority = obj.getValue("priority").jsonPrimitive.int,
            isVocalSafetyLoad = obj.getValue("is_vocal_safety_load").jsonPrimitive.boolean,
            messageKey = requireString(obj, "message_key"),
            params = decodeParams(obj["params"]?.takeUnless { it is JsonNull }?.jsonObject),
            startMs = obj.getValue("start_ms").jsonPrimitive.long,
            endMs = obj.getValue("end_ms").jsonPrimitive.long,
            isSongWide = obj.getValue("is_song_wide").jsonPrimitive.boolean,
        )

        private fun decodeExpressionAdvice(obj: JsonObject): ExpressionAdviceDto {
            val spanObj = obj.getValue("source_span").jsonObject
            return ExpressionAdviceDto(
                ruleId = requireString(obj, "rule_id"),
                category = decodeFindingCategory(requireString(obj, "category")),
                tier = obj.getValue("tier").jsonPrimitive.int,
                priority = obj.getValue("priority").jsonPrimitive.int,
                isVocalSafetyLoad = obj.getValue("is_vocal_safety_load").jsonPrimitive.boolean,
                messageKey = requireString(obj, "message_key"),
                params = decodeParams(obj["params"]?.takeUnless { it is JsonNull }?.jsonObject),
                sourceSpan = SourceSpanDto(
                    startMs = spanObj.getValue("start_ms").jsonPrimitive.long,
                    endMs = spanObj.getValue("end_ms").jsonPrimitive.long,
                    isSongWide = spanObj.getValue("is_song_wide").jsonPrimitive.boolean,
                ),
            )
        }

        private fun decodeSuppressedNote(obj: JsonObject): SuppressedNoteDto = SuppressedNoteDto(
            ruleId = requireString(obj, "rule_id"),
            messageKey = requireString(obj, "message_key"),
            params = decodeParams(obj["params"]?.takeUnless { it is JsonNull }?.jsonObject),
        )

        private fun decodeParams(obj: JsonObject?): Map<String, ParamValue> {
            if (obj == null) return emptyMap()
            val result = LinkedHashMap<String, ParamValue>(obj.size)
            for ((k, v) in obj) {
                result[k] = decodeParamValue(v)
            }
            return result
        }

        private fun decodeParamValue(element: JsonElement): ParamValue {
            if (element is JsonNull || element !is JsonPrimitive) {
                throw IllegalArgumentException("ParamValue must be a non-null JSON primitive")
            }
            if (element.isString) return ParamValue.Str(element.content)
            element.booleanOrNull?.let { return ParamValue.Bool(it) }
            val raw = element.content
            if (!raw.contains('.') && !raw.contains('e') && !raw.contains('E')) {
                element.longOrNull?.let { return ParamValue.IntVal(it) }
            }
            val d = element.doubleOrNull
                ?: throw IllegalArgumentException("Unsupported ParamValue primitive: $raw")
            return ParamValue.Num(requireFinite(d, "ParamValue.Num"))
        }

        private fun requireString(obj: JsonObject, key: String): String {
            val element = obj[key]
                ?: throw IllegalArgumentException("Missing required string field: $key")
            require(element is JsonPrimitive && element.isString) {
                "Field '$key' must be a JSON string"
            }
            return element.content
        }

        private fun optionalString(obj: JsonObject, key: String): String? {
            val element = obj[key] ?: return null
            if (element is JsonNull) return null
            require(element is JsonPrimitive && element.isString) {
                "Field '$key' must be a JSON string or null"
            }
            return element.content
        }

        private fun encodeSingingMode(mode: SingingMode): String = when (mode) {
            SingingMode.SOLO -> "solo"
            SingingMode.KARAOKE -> "karaoke"
        }

        private fun decodeSingingMode(raw: String): SingingMode = when (raw) {
            "solo" -> SingingMode.SOLO
            "karaoke" -> SingingMode.KARAOKE
            else -> throw IllegalArgumentException("Unknown SingingMode: $raw")
        }

        private fun encodeBaselineSource(source: BaselineSource): String = when (source) {
            BaselineSource.CALIBRATED -> "calibrated"
            BaselineSource.AUTO_INFERRED -> "auto_inferred"
            BaselineSource.FALLBACK -> "fallback"
        }

        private fun decodeBaselineSource(raw: String): BaselineSource = when (raw) {
            "calibrated" -> BaselineSource.CALIBRATED
            "auto_inferred" -> BaselineSource.AUTO_INFERRED
            "fallback" -> BaselineSource.FALLBACK
            else -> throw IllegalArgumentException("Unknown BaselineSource: $raw")
        }

        private fun encodeTier0Status(status: Tier0Status): String = when (status) {
            Tier0Status.PASS -> "pass"
            Tier0Status.WARN -> "warn"
            Tier0Status.REJECT -> "reject"
        }

        private fun decodeTier0Status(raw: String): Tier0Status = when (raw) {
            "pass" -> Tier0Status.PASS
            "warn" -> Tier0Status.WARN
            "reject" -> Tier0Status.REJECT
            else -> throw IllegalArgumentException("Unknown Tier0Status: $raw")
        }

        private fun decodeTier0RejectReason(raw: String): Tier0RejectReason = when (raw) {
            "SYS_NON_FINITE" -> Tier0RejectReason.SYS_NON_FINITE
            "SYS_CLIPPING" -> Tier0RejectReason.SYS_CLIPPING
            "SYS_DISCONTINUITY_REJECT" -> Tier0RejectReason.SYS_DISCONTINUITY_REJECT
            "SYS_INSUFFICIENT_VOICED_DATA" -> Tier0RejectReason.SYS_INSUFFICIENT_VOICED_DATA
            else -> throw IllegalArgumentException("Unknown Tier0RejectReason: $raw")
        }

        private fun decodeTier0Warning(raw: String): Tier0Warning = when (raw) {
            "SYS_HIGH_NOISE" -> Tier0Warning.SYS_HIGH_NOISE
            "SYS_BT_MIC" -> Tier0Warning.SYS_BT_MIC
            "SYS_AGC_SUSPECTED" -> Tier0Warning.SYS_AGC_SUSPECTED
            "SYS_HPF_SUSPECTED" -> Tier0Warning.SYS_HPF_SUSPECTED
            "SYS_CLIP_WARN" -> Tier0Warning.SYS_CLIP_WARN
            "SYS_DISCONTINUITY_WARN" -> Tier0Warning.SYS_DISCONTINUITY_WARN
            "SYS_FLOOR_CLAMP_WARN" -> Tier0Warning.SYS_FLOOR_CLAMP_WARN
            else -> throw IllegalArgumentException("Unknown Tier0Warning: $raw")
        }

        private fun encodeFindingCategory(category: FindingCategory): String = when (category) {
            FindingCategory.PRIORITY -> "priority"
            FindingCategory.TIMBRE -> "timbre"
            FindingCategory.EXPRESSION_ADVICE -> "expression_advice"
        }

        private fun decodeFindingCategory(raw: String): FindingCategory = when (raw) {
            "priority" -> FindingCategory.PRIORITY
            "timbre" -> FindingCategory.TIMBRE
            "expression_advice" -> FindingCategory.EXPRESSION_ADVICE
            else -> throw IllegalArgumentException("Unknown FindingCategory: $raw")
        }

        private fun requireFinite(value: Double, label: String): Double {
            require(value.isFinite()) { "$label must be finite, got $value" }
            return value
        }
    }
}
