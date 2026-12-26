package com.miswolf.app.ui.navigation

import com.miswolf.app.ui.state.ActiveTakeLeaseRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-Kotlin JVM unit tests for [SingRoute], [AbLoopClamp], and [ActiveTakeLeaseRegistry]
 * per DD-6 §2, §3, and §7. Zero `android.*` / `androidx.*` dependencies.
 */
class NavigationAndLoopClampTest {

    @Test(expected = IllegalArgumentException::class)
    fun soloWithNonNullSongIdThrows() {
        SingRoute(mode = SingMode.SOLO, songId = "song-1")
    }

    @Test(expected = IllegalArgumentException::class)
    fun karaokeWithNullSongIdThrows() {
        SingRoute(mode = SingMode.KARAOKE, songId = null)
    }

    @Test(expected = IllegalArgumentException::class)
    fun karaokeWithBlankSongIdThrows() {
        SingRoute(mode = SingMode.KARAOKE, songId = "   ")
    }

    @Test(expected = IllegalArgumentException::class)
    fun octaveShiftBelowMinThrows() {
        SingRoute(mode = SingMode.SOLO, octaveShift = -3)
    }

    @Test(expected = IllegalArgumentException::class)
    fun octaveShiftAboveMaxThrows() {
        SingRoute(mode = SingMode.SOLO, octaveShift = 3)
    }

    @Test(expected = IllegalArgumentException::class)
    fun unpairedLoopStartThrows() {
        SingRoute(mode = SingMode.SOLO, loopStartMs = 1_000L, loopEndMs = null)
    }

    @Test(expected = IllegalArgumentException::class)
    fun unpairedLoopEndThrows() {
        SingRoute(mode = SingMode.SOLO, loopStartMs = null, loopEndMs = 2_000L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun loopEndEqualToStartThrows() {
        SingRoute(mode = SingMode.SOLO, loopStartMs = 2_000L, loopEndMs = 2_000L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun loopEndBeforeStartThrows() {
        SingRoute(mode = SingMode.SOLO, loopStartMs = 3_000L, loopEndMs = 2_000L)
    }

    @Test
    fun validRoutesSucceed() {
        val solo = SingRoute(
            mode = SingMode.SOLO,
            octaveShift = -2,
        )
        assertEquals(SingMode.SOLO, solo.mode)
        assertNull(solo.songId)
        assertEquals(-2, solo.octaveShift)

        val karaoke = SingRoute(
            mode = SingMode.KARAOKE,
            songId = "song-abc",
            focusRuleId = "PIT_HIGH_FLAT",
            loopStartMs = 10_000L,
            loopEndMs = 15_000L,
            octaveShift = 2,
        )
        assertEquals(SingMode.KARAOKE, karaoke.mode)
        assertEquals("song-abc", karaoke.songId)
        assertEquals(10_000L, karaoke.loopStartMs)
        assertEquals(15_000L, karaoke.loopEndMs)
        assertEquals(2, karaoke.octaveShift)
    }

    @Test
    fun abLoopClampExpandsAndClampsToSongBounds() {
        // Interior range expands by +/-1000ms
        assertEquals(
            4_000L to 11_000L,
            AbLoopClamp.clampFindingLoop(
                startMs = 5_000L,
                endMs = 10_000L,
                isSongWide = false,
                totalDurationMs = 60_000L,
            ),
        )

        // Clamps to 0 and totalDurationMs
        assertEquals(
            0L to 12_000L,
            AbLoopClamp.clampFindingLoop(
                startMs = 400L,
                endMs = 11_500L,
                isSongWide = false,
                totalDurationMs = 12_000L,
            ),
        )

        // Song-wide returns null
        assertNull(
            AbLoopClamp.clampFindingLoop(
                startMs = 0L,
                endMs = 10_000L,
                isSongWide = true,
                totalDurationMs = 60_000L,
            ),
        )

        // endMs <= startMs returns null
        assertNull(
            AbLoopClamp.clampFindingLoop(
                startMs = 5_000L,
                endMs = 5_000L,
                isSongWide = false,
                totalDurationMs = 60_000L,
            ),
        )
        assertNull(
            AbLoopClamp.clampFindingLoop(
                startMs = 6_000L,
                endMs = 5_000L,
                isSongWide = false,
                totalDurationMs = 60_000L,
            ),
        )
        // Non-positive totalDurationMs returns null
        assertNull(
            AbLoopClamp.clampFindingLoop(
                startMs = 0L,
                endMs = 1_000L,
                isSongWide = false,
                totalDurationMs = 0L,
            ),
        )
    }

    @Test
    fun abLoopClampSaturatesLongMinAndMaxWithoutOverflow() {
        assertEquals(
            0L to 60_000L,
            AbLoopClamp.clampFindingLoop(
                startMs = Long.MIN_VALUE,
                endMs = Long.MAX_VALUE,
                isSongWide = false,
                totalDurationMs = 60_000L,
            ),
        )
        assertEquals(
            58_000L to 60_000L,
            AbLoopClamp.clampFindingLoop(
                startMs = 59_000L,
                endMs = Long.MAX_VALUE - 500L,
                isSongWide = false,
                totalDurationMs = 60_000L,
            ),
        )
        assertEquals(
            0L to 1_500L,
            AbLoopClamp.clampFindingLoop(
                startMs = Long.MIN_VALUE + 500L,
                endMs = 500L,
                isSongWide = false,
                totalDurationMs = 60_000L,
            ),
        )
    }

    @Test
    fun activeTakeLeaseRegistryIsIdempotentAndTracksRefCounts() {
        val registry = ActiveTakeLeaseRegistry()
        assertEquals(0, registry.activeSongCount())
        assertEquals(0, registry.activeTakeCount())

        val token1 = registry.acquire(songId = "song-1", takeId = "take-1")
        val token2 = registry.acquire(songId = "song-1", takeId = "take-2")

        assertTrue(registry.isSongLeased("song-1"))
        assertTrue(registry.isTakeLeased("take-1"))
        assertTrue(registry.isTakeLeased("take-2"))
        assertEquals(1, registry.activeSongCount())
        assertEquals(2, registry.activeTakeCount())

        // Closing token1 once releases take-1, keeps song-1 leased because token2 holds it
        token1.close()
        assertTrue(token1.isClosed)
        assertTrue(registry.isSongLeased("song-1"))
        assertFalse(registry.isTakeLeased("take-1"))
        assertTrue(registry.isTakeLeased("take-2"))
        assertEquals(1, registry.activeSongCount())
        assertEquals(1, registry.activeTakeCount())

        // Idempotent duplicate close must NOT double-decrement song-1 refCount
        token1.close()
        assertTrue(registry.isSongLeased("song-1"))
        assertEquals(1, registry.activeSongCount())

        // Closing token2 releases remaining references
        token2.close()
        assertTrue(token2.isClosed)
        assertFalse(registry.isSongLeased("song-1"))
        assertFalse(registry.isTakeLeased("take-2"))
        assertEquals(0, registry.activeSongCount())
        assertEquals(0, registry.activeTakeCount())
    }
}
