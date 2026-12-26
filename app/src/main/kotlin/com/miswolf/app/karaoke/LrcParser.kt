package com.miswolf.app.karaoke

/**
 * Immutable lyric line parsed from an LRC file.
 */
data class LrcLine(
    val timeMs: Long,
    val text: String,
)

/**
 * Sorted, immutable LRC lyric track supporting O(log N) binary-search lookup.
 * Zero `android.*` / `androidx.*` dependencies.
 */
class LrcTrack(
    val lines: List<LrcLine>,
) {
    val isEmpty: Boolean
        get() = lines.isEmpty()

    /**
     * Returns the active lyric line at [positionMs], or `null` if empty or before the first timestamp.
     */
    fun findLineAt(positionMs: Long): String? {
        if (lines.isEmpty() || positionMs < lines[0].timeMs) {
            return null
        }
        var lo = 0
        var hi = lines.size - 1
        var best = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].timeMs <= positionMs) {
                best = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return if (best >= 0) lines[best].text else null
    }

    /**
     * Returns the start timestamp of the next lyric line strictly after [positionMs],
     * or `-1L` if none exists.
     */
    fun findNextLineStartMs(positionMs: Long): Long {
        if (lines.isEmpty()) {
            return -1L
        }
        var lo = 0
        var hi = lines.size - 1
        var best = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].timeMs > positionMs) {
                best = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        return if (best >= 0) lines[best].timeMs else -1L
    }
}

/**
 * Pure-Kotlin LRC lyric parser with strict size/line bounds, Unicode format/control stripping,
 * multi-timestamp support, and `[offset:±ms]` header tag handling.
 */
object LrcParser {
    const val MAX_LRC_BYTES: Int = 256 * 1024
    const val MAX_LRC_LINES: Int = 2000
    const val MAX_LINE_LENGTH: Int = 512

    private val TAG_REGEX = Regex("""\[([^\[\]\r\n]+)]""")
    private val TIME_TAG_REGEX = Regex("""^(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?$""")
    private val OFFSET_TAG_REGEX = Regex("""^offset\s*:\s*([+-]?\d+)$""", RegexOption.IGNORE_CASE)

    fun parse(rawText: String): LrcTrack {
        if (rawText.isEmpty()) {
            return LrcTrack(emptyList())
        }

        val bounded = truncateToUtf8Bytes(rawText, MAX_LRC_BYTES)
        var offsetMs = 0L
        val entries = ArrayList<LrcLine>(64)
        val timestamps = ArrayList<Long>(4)

        var lineStart = 0
        val len = bounded.length
        while (lineStart < len) {
            var lineEnd = lineStart
            while (lineEnd < len && bounded[lineEnd] != '\n' && bounded[lineEnd] != '\r') {
                lineEnd++
            }
            val rawLine = bounded.substring(lineStart, lineEnd)
            // Advance past \r\n, \n, or \r
            lineStart = if (lineEnd < len && bounded[lineEnd] == '\r' && lineEnd + 1 < len && bounded[lineEnd + 1] == '\n') {
                lineEnd + 2
            } else {
                lineEnd + 1
            }

            if (rawLine.isEmpty()) continue

            timestamps.clear()
            var lastTagEnd = 0
            var matchedAnyTag = false

            var match = TAG_REGEX.find(rawLine, 0)
            while (match != null && match.range.first == lastTagEnd) {
                matchedAnyTag = true
                val inner = match.groupValues[1].trim()
                val timeMatch = TIME_TAG_REGEX.matchEntire(inner)
                if (timeMatch != null) {
                    val parsedMs = parseTimestampMs(timeMatch)
                    if (parsedMs >= 0L) {
                        timestamps.add(parsedMs)
                    }
                } else {
                    val offsetMatch = OFFSET_TAG_REGEX.matchEntire(inner)
                    if (offsetMatch != null) {
                        offsetMs = offsetMatch.groupValues[1].toLongOrNull() ?: offsetMs
                    }
                }
                lastTagEnd = match.range.last + 1
                match = TAG_REGEX.find(rawLine, lastTagEnd)
            }

            if (!matchedAnyTag || timestamps.isEmpty()) {
                continue
            }

            if (entries.size >= MAX_LRC_LINES) {
                continue
            }

            val cleanedText = sanitizeText(rawLine.substring(lastTagEnd))
            if (cleanedText.isEmpty()) {
                continue
            }

            for (ts in timestamps) {
                if (entries.size >= MAX_LRC_LINES) break
                entries.add(LrcLine(timeMs = ts, text = cleanedText))
            }
        }

        if (entries.isEmpty()) {
            return LrcTrack(emptyList())
        }

        if (offsetMs != 0L) {
            for (i in entries.indices) {
                val item = entries[i]
                val shifted = applyOffsetClamped(item.timeMs, offsetMs)
                entries[i] = item.copy(timeMs = shifted)
            }
        }

        // Kotlin sortBy delegates to TimSort, which is stable for equal timestamps.
        entries.sortBy { it.timeMs }
        return LrcTrack(entries)
    }

    private fun parseTimestampMs(match: MatchResult): Long {
        val minutes = match.groupValues[1].toLongOrNull() ?: return -1L
        val seconds = match.groupValues[2].toLongOrNull() ?: return -1L
        if (seconds < 0L || seconds >= 60L) return -1L
        val fracRaw = match.groupValues[3]
        val millis = when (fracRaw.length) {
            0 -> 0L
            1 -> (fracRaw.toLongOrNull() ?: return -1L) * 100L
            2 -> (fracRaw.toLongOrNull() ?: return -1L) * 10L
            else -> fracRaw.substring(0, 3).toLongOrNull() ?: return -1L
        }
        return minutes * 60_000L + seconds * 1_000L + millis
    }

    private fun applyOffsetClamped(timeMs: Long, offsetMs: Long): Long {
        val result = if (offsetMs > 0L && timeMs > Long.MAX_VALUE - offsetMs) {
            Long.MAX_VALUE
        } else if (offsetMs == Long.MIN_VALUE || (offsetMs < 0L && timeMs < -offsetMs)) {
            0L
        } else {
            timeMs + offsetMs
        }
        return maxOf(0L, result)
    }

    private fun sanitizeText(raw: String): String {
        val sb = StringBuilder(minOf(raw.length, MAX_LINE_LENGTH))
        var pendingSpace = false
        var i = 0
        while (i < raw.length && sb.length < MAX_LINE_LENGTH) {
            val cp = raw.codePointAt(i)
            val charCount = Character.charCount(cp)
            val type = Character.getType(cp)
            val isFormatOrBidi = type == Character.FORMAT.toInt()
            val isControl = Character.isISOControl(cp)

            if (isFormatOrBidi) {
                i += charCount
                continue
            }

            if (Character.isWhitespace(cp)) {
                if (sb.isNotEmpty()) {
                    pendingSpace = true
                }
            } else if (isControl) {
                i += charCount
                continue
            } else {
                val needed = (if (pendingSpace) 1 else 0) + charCount
                if (sb.length + needed > MAX_LINE_LENGTH) {
                    break
                }
                if (pendingSpace) {
                    sb.append(' ')
                    pendingSpace = false
                }
                sb.appendCodePoint(cp)
            }
            i += charCount
        }
        return sb.toString()
    }

    private fun truncateToUtf8Bytes(input: String, maxBytes: Int): String {
        if (input.length <= maxBytes / 3) {
            return input
        }
        var byteCount = 0
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            val charCount = Character.charCount(cp)
            val utf8Len = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (byteCount + utf8Len > maxBytes) {
                return input.substring(0, i)
            }
            byteCount += utf8Len
            i += charCount
        }
        return input
    }
}
