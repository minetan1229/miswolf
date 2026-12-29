package com.miswolf.app.separation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class MediaCodecPcmDownmixTest {

    @Test
    fun readPcm24PackedLittleEndian_handlesPositiveNegativeAndZero() {
        val buf = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
        // +8388607 (0x7FFFFF)
        buf.put(0xFF.toByte()).put(0xFF.toByte()).put(0x7F.toByte())
        // -8388608 (0x800000)
        buf.put(0x00.toByte()).put(0x00.toByte()).put(0x80.toByte())
        // 0
        buf.put(0x00.toByte()).put(0x00.toByte()).put(0x00.toByte())
        buf.flip()

        assertEquals(8388607.0f, MediaCodecSequentialDecoder.readPcm24PackedLittleEndian(buf), 0.0f)
        assertEquals(-8388608.0f, MediaCodecSequentialDecoder.readPcm24PackedLittleEndian(buf), 0.0f)
        assertEquals(0.0f, MediaCodecSequentialDecoder.readPcm24PackedLittleEndian(buf), 0.0f)
    }

    @Test
    fun downmixFrameToStereo_51And71StayNormalizedWithinUnitRange() {
        val out = FloatArray(2)
        val ch51 = floatArrayOf(1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f)
        MediaCodecSequentialDecoder.downmixFrameToStereo(ch51, 6, out, 0)
        assertEquals(1.0f, out[0], 1e-5f)
        assertEquals(1.0f, out[1], 1e-5f)

        val ch71 = floatArrayOf(1.0f, -1.0f, 0.5f, 1.0f, 1.0f, -1.0f, 1.0f, -1.0f)
        MediaCodecSequentialDecoder.downmixFrameToStereo(ch71, 8, out, 0)
        assertTrue(abs(out[0]) <= 1.0f)
        assertTrue(abs(out[1]) <= 1.0f)
    }

    @Test
    fun downmixFrameToStereo_threeChannelSymmetricCenterDownmix() {
        val out = FloatArray(2)
        val ch3 = floatArrayOf(1.0f, 1.0f, 1.0f)
        MediaCodecSequentialDecoder.downmixFrameToStereo(ch3, 3, out, 0)
        assertEquals(1.0f, out[0], 1e-5f)
        assertEquals(1.0f, out[1], 1e-5f)
    }
}
