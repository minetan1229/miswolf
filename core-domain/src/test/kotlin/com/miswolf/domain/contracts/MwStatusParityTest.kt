package com.miswolf.domain.contracts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MwStatusParityTest {

    private fun resolveContractsHeader(): File {
        val candidates = listOf(
            File("../cpp/dsp_core/include/miswolf/contracts_v2.h"),
            File("cpp/dsp_core/include/miswolf/contracts_v2.h"),
        )
        return candidates.firstOrNull { it.isFile } ?: error("contracts_v2.h not found from cwd=${File(".").absolutePath}; tried=${candidates.map { it.path }}")
    }

    @Test
    fun kotlinMwStatusMatchesCppContractsV2Header() {
        val headerText = resolveContractsHeader().readText()
        val enumBlock = Regex("""enum\s+MwStatus\s*:\s*int32_t\s*\{([^}]+)\}""")
            .find(headerText)
            ?.groupValues
            ?.get(1)
            ?: error("enum MwStatus not found in contracts_v2.h")

        val cppEntries = Regex("""MW_([A-Z0-9_]+)\s*=\s*(-?\d+)""")
            .findAll(enumBlock)
            .associate { it.groupValues[1] to it.groupValues[2].toInt() }

        val kotlinEntries = mapOf(
            "OK" to MwStatus.OK,
            "ERR_INVALID_ARG" to MwStatus.ERR_INVALID_ARG,
            "ERR_INVALID_STATE" to MwStatus.ERR_INVALID_STATE,
            "ERR_BUFFER_TOO_SMALL" to MwStatus.ERR_BUFFER_TOO_SMALL,
            "ERR_SONG_TOO_LONG" to MwStatus.ERR_SONG_TOO_LONG,
            "ERR_CANCELLED" to MwStatus.ERR_CANCELLED,
            "ERR_BUSY" to MwStatus.ERR_BUSY,
            "ERR_AUDIO_OPEN_FAILED" to MwStatus.ERR_AUDIO_OPEN_FAILED,
            "ERR_AUDIO_DISCONNECTED" to MwStatus.ERR_AUDIO_DISCONNECTED,
            "ERR_AUDIO_FOCUS_LOST" to MwStatus.ERR_AUDIO_FOCUS_LOST,
            "ERR_AUDIO_ZERO_SILENCE" to MwStatus.ERR_AUDIO_ZERO_SILENCE,
            "ERR_CALIBRATION_LOW_SNR" to MwStatus.ERR_CALIBRATION_LOW_SNR,
            "ERR_AUDIO_TIMEOUT" to MwStatus.ERR_AUDIO_TIMEOUT,
            "ERR_CRC_MISMATCH" to MwStatus.ERR_CRC_MISMATCH,
            "ERR_VERSION_MISMATCH" to MwStatus.ERR_VERSION_MISMATCH,
            "ERR_NON_FINITE_DETECTED" to MwStatus.ERR_NON_FINITE_DETECTED,
            "ERR_FORMAT_CORRUPT" to MwStatus.ERR_FORMAT_CORRUPT,
            "ERR_IO_FAILED" to MwStatus.ERR_IO_FAILED,
            "ERR_OUT_OF_MEMORY" to MwStatus.ERR_OUT_OF_MEMORY,
            "ERR_DISK_FULL" to MwStatus.ERR_DISK_FULL,
            "ERR_INTERNAL" to MwStatus.ERR_INTERNAL,
        )

        assertEquals(21, cppEntries.size)
        assertEquals(cppEntries, kotlinEntries)
        assertEquals(20, MwStatus.allErrorCodes().size)
        assertEquals(
            kotlinEntries.values.filter { it < 0 }.toSet(),
            MwStatus.allErrorCodes().toSet(),
        )
        assertEquals(20, MwStatus.allErrorCodes().toSet().size)
        assertTrue(MwStatus.allErrorCodes().all { it < 0 })
    }
}
