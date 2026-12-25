package com.miswolf.domain.contracts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.CRC32

class RefFeaturesBinaryParserTest {
    private val goldenBin: File
        get() {
            val candidates = listOf(
                File("../contracts/v1/golden/ref_features_v2.bin"),
                File("contracts/v1/golden/ref_features_v2.bin"),
            )
            return candidates.first { it.isFile }
        }

    private fun recomputeCrc(bytes: ByteArray) {
        val crc = CRC32()
        crc.update(bytes, 0, bytes.size - 4)
        val v = crc.value
        val n = bytes.size
        bytes[n - 4] = (v and 0xFFL).toByte()
        bytes[n - 3] = ((v ushr 8) and 0xFFL).toByte()
        bytes[n - 2] = ((v ushr 16) and 0xFFL).toByte()
        bytes[n - 1] = ((v ushr 24) and 0xFFL).toByte()
    }

    @Test
    fun parsesGoldenBinaryBitExact() {
        val bytes = goldenBin.readBytes()
        val result = RefFeaturesBinaryParser.parse(
            reader = ByteArrayBinaryReader(bytes),
            expectedSourceMask = RefFeaturesBinaryParser.SOURCE_MASK_REF,
            verifyCrc32 = true,
        )
        assertTrue("Expected Success but got $result", result is BinaryParseResult.Success)
        val feat = (result as BinaryParseResult.Success).features
        assertEquals(1, feat.sourceType)
        assertEquals(10, feat.frameCount)
        assertEquals(6368L, feat.totalSamples)
        assertEquals(3, feat.globalValidFlags)
        assertEquals(12.5f, feat.tuningOffsetCent, 0.0f)
        assertEquals(1, feat.phraseBoundaries.size)
        assertEquals(PhraseBoundary(1, 9), feat.phraseBoundaries[0])
        assertEquals(1, feat.guideNotes.size)
        assertEquals(69, feat.guideNotes[0].targetMidiQ)
        assertEquals(1, feat.vibratoSpans.size)
        assertEquals(5.5f, feat.vibratoSpans[0].rateHz, 0.0f)
        assertEquals(1, feat.scoopSpans.size)
        assertEquals(-140.0f, feat.scoopSpans[0].depthCent, 0.0f)
    }

    @Test
    fun rejectsCorruptCrcVersionPaddingReservedAndNan() {
        val valid = goldenBin.readBytes()

        // CRC mismatch
        val badCrc = valid.copyOf().also { it[0x24] = (it[0x24].toInt() xor 1).toByte() }
        assertEquals(
            MwStatus.ERR_CRC_MISMATCH,
            (RefFeaturesBinaryParser.parse(ByteArrayBinaryReader(badCrc), RefFeaturesBinaryParser.SOURCE_MASK_REF, true) as BinaryParseResult.Failure).statusCode
        )

        // Version mismatch
        val badVer = valid.copyOf().also { it[0x04] = 1; recomputeCrc(it) }
        assertEquals(
            MwStatus.ERR_VERSION_MISMATCH,
            (RefFeaturesBinaryParser.parse(ByteArrayBinaryReader(badVer), RefFeaturesBinaryParser.SOURCE_MASK_REF, true) as BinaryParseResult.Failure).statusCode
        )

        // Non-zero padding after frame_flags
        val badPad = valid.copyOf().also { it[128 + 120 * 4 + 10] = 0x55; recomputeCrc(it) }
        assertEquals(
            MwStatus.ERR_FORMAT_CORRUPT,
            (RefFeaturesBinaryParser.parse(ByteArrayBinaryReader(badPad), RefFeaturesBinaryParser.SOURCE_MASK_REF, true) as BinaryParseResult.Failure).statusCode
        )

        // NaN in SoA channel 0
        val badNan = valid.copyOf().also {
            val bits = Float.NaN.toBits()
            it[128] = (bits and 0xFF).toByte()
            it[129] = ((bits ushr 8) and 0xFF).toByte()
            it[130] = ((bits ushr 16) and 0xFF).toByte()
            it[131] = ((bits ushr 24) and 0xFF).toByte()
            recomputeCrc(it)
        }
        assertEquals(
            MwStatus.ERR_NON_FINITE_DETECTED,
            (RefFeaturesBinaryParser.parse(ByteArrayBinaryReader(badNan), RefFeaturesBinaryParser.SOURCE_MASK_REF, true) as BinaryParseResult.Failure).statusCode
        )
    }
}
