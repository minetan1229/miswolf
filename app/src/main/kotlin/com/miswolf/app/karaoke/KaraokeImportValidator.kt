package com.miswolf.app.karaoke

import com.miswolf.app.nativebridge.MwStatus
import java.util.Locale

data class SafAudioMetadata(
    val uri: String,
    val displayName: String,
    val mimeType: String?,
    val durationMs: Long,
)

sealed interface ImportValidationResult {
    data class Valid(
        val metadata: SafAudioMetadata,
        val sanitizedTitle: String,
    ) : ImportValidationResult

    data class Rejected(
        val statusCode: Int,
        val userMessage: String,
    ) : ImportValidationResult
}

enum class GeometricPattern {
    DIAGONAL_BANDS,
    CONCENTRIC_ARCS,
    GRID_BLOCKS,
    WAVE_BARS,
}

data class GeometricCoverSpec(
    val pattern: GeometricPattern,
    val accentVariant: Int,
    val seedBits: Int,
)

object KaraokeImportValidator {
    const val MAX_DURATION_MS: Long = 600_000L
    const val MAX_TITLE_LENGTH: Int = 120

    private const val DEFAULT_TITLE: String = "名称未設定の曲"
    private const val FNV_OFFSET_BASIS_32: Int = 0x811c9dc5.toInt()
    private const val FNV_PRIME_32: Int = 0x01000193
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val SUPPORTED_AUDIO_EXTENSIONS: Set<String> = setOf(
        ".mp3",
        ".wav",
        ".flac",
        ".m4a",
        ".aac",
        ".ogg",
        ".opus",
        ".webm",
    )

    fun validate(metadata: SafAudioMetadata): ImportValidationResult {
        val uri = metadata.uri.trim()
        if (uri.isEmpty() || !uri.startsWith("content://", ignoreCase = true)) {
            return ImportValidationResult.Rejected(
                statusCode = MwStatus.ERR_INVALID_ARG,
                userMessage = "音声ファイルを選択できませんでした（content:// URI のみ対応しています）。",
            )
        }
        val mime = metadata.mimeType
        val formatSupported = if (mime.isNullOrBlank()) {
            hasKnownAudioExtension(metadata.displayName)
        } else {
            isSupportedAudioMime(mime)
        }
        if (!formatSupported) {
            return ImportValidationResult.Rejected(
                statusCode = MwStatus.ERR_FORMAT_CORRUPT,
                userMessage = "対応していないファイル形式です。音声ファイルを選択してください。",
            )
        }
        if (metadata.durationMs <= 0L) {
            return ImportValidationResult.Rejected(
                statusCode = MwStatus.ERR_FORMAT_CORRUPT,
                userMessage = "音声ファイルの長さを読み取れませんでした。",
            )
        }
        if (metadata.durationMs > MAX_DURATION_MS) {
            return ImportValidationResult.Rejected(
                statusCode = MwStatus.ERR_SONG_TOO_LONG,
                userMessage = "10分を超える音源は取り込めません（上限 10:00）。",
            )
        }
        return ImportValidationResult.Valid(
            metadata = metadata,
            sanitizedTitle = sanitizeTitle(metadata.displayName),
        )
    }

    fun formatDurationMs(durationMs: Long): String {
        val clampedMs = durationMs.coerceAtLeast(0L)
        val totalSeconds = clampedMs / 1_000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
    }

    fun geometricFallbackSpec(songId: String): GeometricCoverSpec {
        val hash = fnv1a32(songId)
        val unsignedHash = hash.toUInt()
        val patterns = GeometricPattern.entries
        val pattern = patterns[(unsignedHash % patterns.size.toUInt()).toInt()]
        val accentVariant = ((unsignedHash shr 2) % 4u).toInt()
        return GeometricCoverSpec(
            pattern = pattern,
            accentVariant = accentVariant,
            seedBits = hash,
        )
    }

    private fun isSupportedAudioMime(mimeType: String): Boolean {
        val normalized = mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (normalized == "application/ogg") return true
        if (normalized.startsWith("audio/")) {
            val subtype = normalized.removePrefix("audio/").trim()
            return subtype.isNotEmpty()
        }
        return false
    }

    private fun hasKnownAudioExtension(displayName: String): Boolean {
        val cleaned = stripControlAndFormatChars(displayName).trim().lowercase(Locale.ROOT)
        return SUPPORTED_AUDIO_EXTENSIONS.any { ext -> cleaned.endsWith(ext) }
    }

    private fun stripControlAndFormatChars(input: String): String = buildString(input.length) {
        for (ch in input) {
            if (Character.getType(ch) == Character.FORMAT.toInt()) continue
            if (ch.isISOControl()) {
                if (ch.isWhitespace()) append(' ')
            } else {
                append(ch)
            }
        }
    }

    private fun sanitizeTitle(displayName: String): String {
        val noControl = stripControlAndFormatChars(displayName)
        val collapsed = WHITESPACE_REGEX.replace(noControl, " ").trim()
        val lastDot = collapsed.lastIndexOf('.')
        val withoutExt = if (lastDot > 0) {
            collapsed.substring(0, lastDot)
        } else {
            collapsed
        }
        val cleaned = withoutExt.trim().take(MAX_TITLE_LENGTH).trim()
        return cleaned.ifEmpty { DEFAULT_TITLE }
    }

    private fun fnv1a32(input: String): Int {
        var hash = FNV_OFFSET_BASIS_32
        val bytes = input.toByteArray(Charsets.UTF_8)
        for (b in bytes) {
            hash = hash xor (b.toInt() and 0xff)
            hash *= FNV_PRIME_32
        }
        return hash
    }
}
