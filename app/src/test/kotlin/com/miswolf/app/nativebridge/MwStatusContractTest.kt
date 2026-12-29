package com.miswolf.app.nativebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MwStatusContractTest {

    @Test
    fun allMwStatusErrorCodesAreUnique() {
        val codes = MwStatus.allErrorCodes()
        assertEquals(
            "Duplicate MwStatus error code detected",
            codes.size,
            codes.toSet().size,
        )
        assertNotEquals(MwStatus.ERR_BUSY, MwStatus.ERR_INVALID_STATE)
        assertNotEquals(MwStatus.ERR_AUDIO_TIMEOUT, MwStatus.ERR_AUDIO_DISCONNECTED)
        assertNotEquals(MwStatus.ERR_DISK_FULL, MwStatus.ERR_IO_FAILED)
    }

    @Test
    fun realtimePitchSlotIndicesMatchContractsV2() {
        assertEquals(0, RealtimePitchSlot.F0_MIDI)
        assertEquals(1, RealtimePitchSlot.SMOOTHED_F0_MIDI)
        assertEquals(2, RealtimePitchSlot.PITCH_CONFIDENCE)
        assertEquals(3, RealtimePitchSlot.VOICED_FLAG)
        assertEquals(4, RealtimePitchSlot.RMS_DBFS)
        assertEquals(5, RealtimePitchSlot.CLIPPING_FLAG)
        assertEquals(6, RealtimePitchSlot.DISCONTINUITY_FLAG)
        assertEquals(7, RealtimePitchSlot.FLOAT_COUNT)
    }
}
