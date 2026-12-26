package com.miswolf.app.karaoke

/**
 * Immutable guide melody note span in milliseconds and MIDI pitch.
 */
data class GuideNote(
    val startMs: Long,
    val endMs: Long,
    val medianMidi: Float,
    val isPhraseStart: Boolean = false,
)

/**
 * Sequential guide melody page bounded to [KaraokeGuideTrack.MIN_PAGE_MS]..[KaraokeGuideTrack.MAX_PAGE_MS].
 */
data class GuidePage(
    val pageIndex: Int,
    val startMs: Long,
    val endMs: Long,
    val notes: List<GuideNote>,
)

/**
 * Pure-Kotlin karaoke guide melody track with paged binary search and zero-allocation
 * breath-cue lookup. Zero `android.*` / `androidx.*` dependencies.
 */
class KaraokeGuideTrack(
    val pages: List<GuidePage>,
    val allNotes: List<GuideNote>,
    val tuningOffsetCent: Float = 0.0f,
) {
    private val phraseCueStartMs: LongArray
    private val phraseCueGapMs: LongArray

    init {
        var cueCount = 0
        var maxEndMsSoFar = 0L
        for (i in allNotes.indices) {
            val n = allNotes[i]
            val gap = if (i == 0) n.startMs else n.startMs - maxEndMsSoFar
            if (n.isPhraseStart && gap >= PHRASE_GAP_THRESHOLD_MS) {
                cueCount++
            }
            if (n.endMs > maxEndMsSoFar) {
                maxEndMsSoFar = n.endMs
            }
        }
        phraseCueStartMs = LongArray(cueCount)
        phraseCueGapMs = LongArray(cueCount)
        var w = 0
        maxEndMsSoFar = 0L
        for (i in allNotes.indices) {
            val n = allNotes[i]
            val gap = if (i == 0) n.startMs else n.startMs - maxEndMsSoFar
            if (n.isPhraseStart && gap >= PHRASE_GAP_THRESHOLD_MS) {
                phraseCueStartMs[w] = n.startMs
                phraseCueGapMs[w] = gap
                w++
            }
            if (n.endMs > maxEndMsSoFar) {
                maxEndMsSoFar = n.endMs
            }
        }
    }

    val totalDurationMs: Long
        get() = when {
            pages.isNotEmpty() -> pages.last().endMs
            allNotes.isNotEmpty() -> allNotes.last().endMs
            else -> 0L
        }

    /**
     * Binary-searches the page index for [timeMs]. Returns `0` if empty.
     */
    fun findPageIndexAt(timeMs: Long): Int {
        if (pages.isEmpty()) return 0
        if (timeMs <= pages[0].startMs) return 0
        var lo = 0
        var hi = pages.size - 1
        var best = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (pages[mid].startMs <= timeMs) {
                best = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return best
    }

    /**
     * Returns the guide MIDI pitch at [timeMs], or `Float.NaN` during rests.
     */
    fun findGuideMidiAt(timeMs: Long): Float {
        if (allNotes.isEmpty()) return Float.NaN
        var lo = 0
        var hi = allNotes.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val note = allNotes[mid]
            when {
                timeMs < note.startMs -> hi = mid - 1
                timeMs >= note.endMs -> lo = mid + 1
                else -> return note.medianMidi
            }
        }
        return Float.NaN
    }

    /**
     * Zero-allocation breath cue lookup. Writes `outStartAndGap[0] = nextPhraseStartMs`
     * and `outStartAndGap[1] = gapMs`, returning `true` iff a future phrase start exists
     * with `gapMs >= 500L` and `nextPhraseStartMs >= currentMs`.
     */
    fun findNextBreathCue(currentMs: Long, outStartAndGap: LongArray): Boolean {
        val count = phraseCueStartMs.size
        if (count == 0 || outStartAndGap.size < 2) return false
        var lo = 0
        var hi = count - 1
        var best = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (phraseCueStartMs[mid] >= currentMs) {
                best = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        if (best < 0) return false
        outStartAndGap[0] = phraseCueStartMs[best]
        outStartAndGap[1] = phraseCueGapMs[best]
        return true
    }

    companion object {
        const val MIN_PAGE_MS: Long = 4_000L
        const val MAX_PAGE_MS: Long = 8_000L
        const val PHRASE_GAP_THRESHOLD_MS: Long = 500L
        private const val FRAME_STEP_MS: Long = 10L

        /**
         * Sanitizes, sorts, normalizes overlapping notes, splits notes longer than
         * [MAX_PAGE_MS], detects phrase starts (`gap >= 500ms` or first note), and
         * partitions [notes] into sequential non-overlapping pages per DD-6 §4.2.
         */
        fun fromNotes(
            notes: List<GuideNote>,
            tuningOffsetCent: Float = 0.0f,
        ): KaraokeGuideTrack {
            val valid = ArrayList<GuideNote>(notes.size)
            for (n in notes) {
                if (n.startMs >= 0L && n.endMs > n.startMs && n.medianMidi.isFinite()) {
                    valid.add(n)
                }
            }
            if (valid.isEmpty()) {
                return KaraokeGuideTrack(emptyList(), emptyList(), tuningOffsetCent)
            }

            valid.sortWith(compareBy<GuideNote>({ it.startMs }, { it.endMs }))

            // Normalize overlapping notes so they are strictly non-overlapping, and split
            // any single note longer than MAX_PAGE_MS into sequential chunks.
            val normalized = ArrayList<GuideNote>(valid.size)
            var prevEndMs = Long.MIN_VALUE
            for (curr in valid) {
                val trimmedStart = if (prevEndMs != Long.MIN_VALUE && curr.startMs < prevEndMs) {
                    prevEndMs
                } else {
                    curr.startMs
                }
                if (trimmedStart >= curr.endMs) {
                    continue
                }
                var chunkStart = trimmedStart
                while (chunkStart < curr.endMs) {
                    val chunkEnd = minOf(curr.endMs, chunkStart + MAX_PAGE_MS)
                    normalized.add(
                        curr.copy(
                            startMs = chunkStart,
                            endMs = chunkEnd,
                        ),
                    )
                    chunkStart = chunkEnd
                }
                prevEndMs = curr.endMs
            }

            if (normalized.isEmpty()) {
                return KaraokeGuideTrack(emptyList(), emptyList(), tuningOffsetCent)
            }

            val processed = ArrayList<GuideNote>(normalized.size)
            var maxEndMsSoFar = 0L
            for (i in normalized.indices) {
                val curr = normalized[i]
                val isPhraseStart = if (i == 0) {
                    true
                } else {
                    curr.startMs - maxEndMsSoFar >= PHRASE_GAP_THRESHOLD_MS
                }
                processed.add(curr.copy(isPhraseStart = isPhraseStart))
                if (curr.endMs > maxEndMsSoFar) {
                    maxEndMsSoFar = curr.endMs
                }
            }

            val pages = ArrayList<GuidePage>()
            var idx = 0
            val totalNotes = processed.size
            while (idx < totalNotes) {
                val pageStart = processed[idx].startMs
                var splitIdx = -1

                // Prefer the latest phrase boundary inside [MIN_PAGE_MS, MAX_PAGE_MS].
                var scan = idx + 1
                while (scan < totalNotes) {
                    val candidate = processed[scan]
                    val elapsedFromPageStart = candidate.startMs - pageStart
                    if (elapsedFromPageStart > MAX_PAGE_MS) {
                        break
                    }
                    if (candidate.isPhraseStart && elapsedFromPageStart >= MIN_PAGE_MS) {
                        splitIdx = scan
                    }
                    scan++
                }

                val endIdxExclusive: Int
                val rawPageEnd: Long
                if (splitIdx > idx) {
                    endIdxExclusive = splitIdx
                    rawPageEnd = processed[splitIdx - 1].endMs
                } else {
                    var lastFit = idx
                    while (lastFit + 1 < totalNotes && processed[lastFit + 1].endMs - pageStart <= MAX_PAGE_MS) {
                        lastFit++
                    }
                    endIdxExclusive = lastFit + 1
                    rawPageEnd = processed[lastFit].endMs
                }

                var pageEnd = (rawPageEnd.coerceAtLeast(pageStart + MIN_PAGE_MS))
                    .coerceAtMost(pageStart + MAX_PAGE_MS)
                if (endIdxExclusive < totalNotes) {
                    val nextStartMs = processed[endIdxExclusive].startMs
                    pageEnd = minOf(pageEnd, nextStartMs)
                    if (pageEnd < rawPageEnd) {
                        pageEnd = rawPageEnd
                    }
                }
                val pageNotes = processed.subList(idx, endIdxExclusive).toList()
                pages.add(
                    GuidePage(
                        pageIndex = pages.size,
                        startMs = pageStart,
                        endMs = pageEnd,
                        notes = pageNotes,
                    ),
                )
                idx = endIdxExclusive
            }

            return KaraokeGuideTrack(pages, processed, tuningOffsetCent)
        }

        /**
         * Segments 100fps reference vocal F0 frames into contiguous [GuideNote] spans
         * (using median MIDI per span) and delegates to [fromNotes].
         */
        fun fromVoicedF0Frames(
            f0Midi100fps: FloatArray,
            voiced100fps: BooleanArray,
            tuningOffsetCent: Float = 0.0f,
        ): KaraokeGuideTrack {
            val count = minOf(f0Midi100fps.size, voiced100fps.size)
            if (count <= 0) {
                return KaraokeGuideTrack(emptyList(), emptyList(), tuningOffsetCent)
            }

            val notes = ArrayList<GuideNote>()
            var scratch = FloatArray(64)
            var i = 0
            while (i < count) {
                if (!voiced100fps[i] || !f0Midi100fps[i].isFinite()) {
                    i++
                    continue
                }
                val runStart = i
                var runLen = 0
                while (i < count && voiced100fps[i] && f0Midi100fps[i].isFinite()) {
                    if (runLen >= scratch.size) {
                        scratch = scratch.copyOf(scratch.size * 2)
                    }
                    scratch[runLen++] = f0Midi100fps[i]
                    i++
                }
                if (runLen > 0) {
                    scratch.sort(0, runLen)
                    val mid = runLen / 2
                    val median = if (runLen % 2 == 1) {
                        scratch[mid]
                    } else {
                        (scratch[mid - 1] + scratch[mid]) * 0.5f
                    }
                    notes.add(
                        GuideNote(
                            startMs = runStart * FRAME_STEP_MS,
                            endMs = i * FRAME_STEP_MS,
                            medianMidi = median,
                        ),
                    )
                }
            }
            return fromNotes(notes, tuningOffsetCent)
        }
    }
}
