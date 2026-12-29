package com.miswolf.domain.contracts

import java.util.zip.CRC32

object MwStatus {
    const val OK: Int = 0
    const val ERR_INVALID_ARG: Int = -101
    const val ERR_INVALID_STATE: Int = -102
    const val ERR_BUFFER_TOO_SMALL: Int = -103
    const val ERR_SONG_TOO_LONG: Int = -104
    const val ERR_CANCELLED: Int = -105
    const val ERR_BUSY: Int = -106
    const val ERR_AUDIO_OPEN_FAILED: Int = -201
    const val ERR_AUDIO_DISCONNECTED: Int = -202
    const val ERR_AUDIO_FOCUS_LOST: Int = -203
    const val ERR_AUDIO_ZERO_SILENCE: Int = -204
    const val ERR_CALIBRATION_LOW_SNR: Int = -205
    const val ERR_AUDIO_TIMEOUT: Int = -206
    const val ERR_CRC_MISMATCH: Int = -301
    const val ERR_VERSION_MISMATCH: Int = -302
    const val ERR_NON_FINITE_DETECTED: Int = -303
    const val ERR_FORMAT_CORRUPT: Int = -304
    const val ERR_IO_FAILED: Int = -401
    const val ERR_OUT_OF_MEMORY: Int = -402
    const val ERR_DISK_FULL: Int = -403
    const val ERR_INTERNAL: Int = -500

    fun allErrorCodes(): List<Int> = listOf(
        ERR_INVALID_ARG,
        ERR_INVALID_STATE,
        ERR_BUFFER_TOO_SMALL,
        ERR_SONG_TOO_LONG,
        ERR_CANCELLED,
        ERR_BUSY,
        ERR_AUDIO_OPEN_FAILED,
        ERR_AUDIO_DISCONNECTED,
        ERR_AUDIO_FOCUS_LOST,
        ERR_AUDIO_ZERO_SILENCE,
        ERR_CALIBRATION_LOW_SNR,
        ERR_AUDIO_TIMEOUT,
        ERR_CRC_MISMATCH,
        ERR_VERSION_MISMATCH,
        ERR_NON_FINITE_DETECTED,
        ERR_FORMAT_CORRUPT,
        ERR_IO_FAILED,
        ERR_OUT_OF_MEMORY,
        ERR_DISK_FULL,
        ERR_INTERNAL,
    )
}

object MwFrameFlags {
    const val FLAG_VOICED: Int = 0x01
    const val FLAG_H1_H2_VALID: Int = 0x02
    const val FLAG_JITTER_SHIMMER_VALID: Int = 0x04
    const val FLAG_CLIPPED: Int = 0x08
    const val FLAG_DISCONTINUITY: Int = 0x10
    const val FLAG_GAP_FILLED: Int = 0x20
    const val FLAG_RESERVED_MASK: Int = 0xC0
}

interface BinaryReader {
    val sizeBytes: Int
    fun getByte(offset: Int): Byte
    fun getU16Le(offset: Int): Int
    fun getI16Le(offset: Int): Short
    fun getU32Le(offset: Int): Long
    fun getF32Le(offset: Int): Float
    fun computeCrc32(length: Int): Long
}

class ByteArrayBinaryReader(private val bytes: ByteArray) : BinaryReader {
    override val sizeBytes: Int get() = bytes.size

    override fun getByte(offset: Int): Byte = bytes[offset]

    override fun getU16Le(offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    override fun getI16Le(offset: Int): Short = getU16Le(offset).toShort()

    override fun getU32Le(offset: Int): Long =
        (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

    override fun getF32Le(offset: Int): Float =
        Float.fromBits(getU32Le(offset).toInt())

    override fun computeCrc32(length: Int): Long {
        val crc = CRC32()
        crc.update(bytes, 0, length)
        return crc.value
    }
}

data class PhraseBoundary(val startFrame: Int, val endFrame: Int)

data class GuideNote(
    val startFrame: Int,
    val endFrame: Int,
    val targetMidiQ: Int,
    val noteFlags: Int,
    val medianMidiF32: Float,
    val meanPitchConf: Float,
)

data class VibratoSpan(
    val noteIndex: Int,
    val startFrame: Int,
    val endFrame: Int,
    val rateHz: Float,
    val extentCent: Float,
)

data class ScoopSpan(
    val noteIndex: Int,
    val startFrame: Int,
    val endFrame: Int,
    val depthCent: Float,
)

class ExtractedFeaturesDto(
    val sourceType: Int,
    val frameCount: Int,
    val totalSamples: Long,
    val globalValidFlags: Int,
    val tuningOffsetCent: Float,
    val soaFeatures: FloatArray,
    val frameFlags: ByteArray,
    val phraseBoundaries: List<PhraseBoundary>,
    val guideNotes: List<GuideNote>,
    val vibratoSpans: List<VibratoSpan>,
    val scoopSpans: List<ScoopSpan>,
)

sealed interface BinaryParseResult {
    data class Success(val features: ExtractedFeaturesDto) : BinaryParseResult
    data class Failure(val statusCode: Int, val reason: String) : BinaryParseResult
}

object RefFeaturesBinaryParser {
    const val HEADER_SIZE = 128
    const val FORMAT_VERSION_V2 = 2
    const val DSP_ALGO_VERSION_CURRENT = 1L
    const val SAMPLE_RATE_HZ = 48000L
    const val FRAME_SIZE = 2048
    const val HOP_SAMPLES = 480
    const val WINDOW_CENTER_OFFSET = 1024
    const val NUM_CHANNELS = 12
    const val LAYOUT_CHANNEL_MAJOR_SOA_F32_LE = 1
    const val MAX_FRAMES = 60_000
    const val MAX_TOTAL_SAMPLES = 28_800_000L
    const val MAX_PHRASES = 2_048
    const val MAX_GUIDE_NOTES = 8_192
    const val MAX_VIBRATO_SPANS = 2_048
    const val MAX_SCOOP_SPANS = 8_192
    const val MIN_BINARY_BYTES = 132
    const val MAX_BINARY_BYTES = 3_407_872

    const val SOURCE_MASK_REF = (1 shl 1) or (1 shl 2)
    const val SOURCE_MASK_USER = 1 shl 3

    private fun align4(n: Long): Long = (n + 3L) and 3L.inv()

    fun parse(
        reader: BinaryReader,
        expectedSourceMask: Int,
        verifyCrc32: Boolean,
    ): BinaryParseResult {
        val len = reader.sizeBytes
        if (len < MIN_BINARY_BYTES || len > MAX_BINARY_BYTES) {
            return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Invalid size: $len")
        }
        if (verifyCrc32) {
            val expectedCrc = reader.getU32Le(len - 4)
            val actualCrc = reader.computeCrc32(len - 4)
            if (actualCrc != expectedCrc) {
                return BinaryParseResult.Failure(MwStatus.ERR_CRC_MISMATCH, "CRC32 mismatch")
            }
        }
        if (reader.getByte(0).toInt() != 'M'.code ||
            reader.getByte(1).toInt() != 'W'.code ||
            reader.getByte(2).toInt() != 'R'.code ||
            reader.getByte(3).toInt() != 'F'.code
        ) {
            return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Invalid magic")
        }

        val formatVer = reader.getU16Le(0x04)
        val headerSz = reader.getU16Le(0x06)
        val dspVer = reader.getU32Le(0x08)
        if (formatVer != FORMAT_VERSION_V2 || dspVer != DSP_ALGO_VERSION_CURRENT) {
            return BinaryParseResult.Failure(MwStatus.ERR_VERSION_MISMATCH, "Version mismatch")
        }
        if (headerSz != HEADER_SIZE ||
            reader.getU32Le(0x0C) != SAMPLE_RATE_HZ ||
            reader.getU16Le(0x10) != FRAME_SIZE ||
            reader.getU16Le(0x12) != HOP_SAMPLES ||
            reader.getU16Le(0x14) != WINDOW_CENTER_OFFSET ||
            reader.getU16Le(0x16) != NUM_CHANNELS ||
            (reader.getByte(0x18).toInt() and 0xFF) != LAYOUT_CHANNEL_MAJOR_SOA_F32_LE ||
            reader.getU16Le(0x1A) != 0 ||
            reader.getU32Le(0x78) != 0L ||
            reader.getU32Le(0x7C) != 0L
        ) {
            return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Fixed header field mismatch")
        }

        val sourceType = reader.getByte(0x19).toInt() and 0xFF
        if (sourceType >= 8 || (expectedSourceMask and (1 shl sourceType)) == 0) {
            return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Unexpected source_type: $sourceType")
        }

        val frameCountLong = reader.getU32Le(0x1C)
        val globalValidFlags = reader.getU32Le(0x20)
        val tuningOffsetCent = reader.getF32Le(0x24)
        if ((globalValidFlags and 0x3L.inv()) != 0L) {
            return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Reserved global_valid_flags set")
        }
        if (!tuningOffsetCent.isFinite()) {
            return BinaryParseResult.Failure(MwStatus.ERR_NON_FINITE_DETECTED, "Non-finite tuning_offset_cent")
        }
        if (sourceType == 3 && (globalValidFlags and 0x1L) != 0L) {
            return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "User take cannot set tuning-estimated global flag")
        }
        if (tuningOffsetCent < -50.0f || tuningOffsetCent > 50.0f ||
            (sourceType == 3 && tuningOffsetCent != 0.0f)
        ) {
            return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Invalid tuning_offset_cent")
        }

        val payloadTotalBytes = reader.getU32Le(0x70)
        val totalSamples = reader.getU32Le(0x74)
        if (frameCountLong < 1L || frameCountLong > MAX_FRAMES ||
            totalSamples < 1L || totalSamples > MAX_TOTAL_SAMPLES ||
            (payloadTotalBytes % 4L) != 0L ||
            128L + payloadTotalBytes + 4L != len.toLong()
        ) {
            return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Invalid frame/sample/payload count")
        }
        val frameCount = frameCountLong.toInt()

        val s0Off = reader.getU32Le(0x28); val s0Cnt = reader.getU32Le(0x2C); val s0Str = reader.getU32Le(0x30)
        val s1Off = reader.getU32Le(0x34); val s1Cnt = reader.getU32Le(0x38); val s1Str = reader.getU32Le(0x3C)
        val s2Off = reader.getU32Le(0x40); val s2Cnt = reader.getU32Le(0x44); val s2Str = reader.getU32Le(0x48)
        val s3Off = reader.getU32Le(0x4C); val s3Cnt = reader.getU32Le(0x50); val s3Str = reader.getU32Le(0x54)
        val s4Off = reader.getU32Le(0x58); val s4Cnt = reader.getU32Le(0x5C); val s4Str = reader.getU32Le(0x60)
        val s5Off = reader.getU32Le(0x64); val s5Cnt = reader.getU32Le(0x68); val s5Str = reader.getU32Le(0x6C)

        val expOff0 = 128L
        val expOff1 = align4(expOff0 + frameCountLong * NUM_CHANNELS * 4L)
        val expOff2 = align4(expOff1 + frameCountLong)
        val expOff3 = align4(expOff2 + s2Cnt * 8L)
        val expOff4 = align4(expOff3 + s3Cnt * 20L)
        val expOff5 = align4(expOff4 + s4Cnt * 20L)
        val expEnd = align4(expOff5 + s5Cnt * 16L)

        if (s0Off != expOff0 || s0Cnt != frameCountLong * NUM_CHANNELS || s0Str != 4L ||
            s1Off != expOff1 || s1Cnt != frameCountLong || s1Str != 1L ||
            s2Off != expOff2 || s2Cnt > MAX_PHRASES || s2Str != 8L ||
            s3Off != expOff3 || s3Cnt > MAX_GUIDE_NOTES || s3Str != 20L ||
            s4Off != expOff4 || s4Cnt > MAX_VIBRATO_SPANS || s4Str != 20L ||
            s5Off != expOff5 || s5Cnt > MAX_SCOOP_SPANS || s5Str != 16L ||
            expEnd != 128L + payloadTotalBytes
        ) {
            return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Section descriptor mismatch")
        }

        for (pad in (expOff1 + frameCountLong).toInt() until expOff2.toInt()) {
            if (reader.getByte(pad).toInt() != 0) {
                return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Non-zero alignment padding")
            }
        }

        val frameFlags = ByteArray(frameCount)
        val flagsBase = s1Off.toInt()
        for (f in 0 until frameCount) {
            val b = reader.getByte(flagsBase + f)
            val fi = b.toInt() and 0xFF
            if ((fi and MwFrameFlags.FLAG_RESERVED_MASK) != 0) {
                return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Reserved frame_flags bit set")
            }
            val voiced = (fi and MwFrameFlags.FLAG_VOICED) != 0
            val clean = (fi and (MwFrameFlags.FLAG_CLIPPED or MwFrameFlags.FLAG_DISCONTINUITY)) == 0
            if ((fi and MwFrameFlags.FLAG_H1_H2_VALID) != 0) {
                if (sourceType != 3 || !voiced || !clean) {
                    return BinaryParseResult.Failure(
                        MwStatus.ERR_FORMAT_CORRUPT,
                        "FLAG_H1_H2_VALID requires user take, voiced, and clean frame",
                    )
                }
            }
            if ((fi and MwFrameFlags.FLAG_JITTER_SHIMMER_VALID) != 0) {
                if (!voiced || !clean) {
                    return BinaryParseResult.Failure(
                        MwStatus.ERR_FORMAT_CORRUPT,
                        "FLAG_JITTER_SHIMMER_VALID requires voiced and clean frame",
                    )
                }
            }
            frameFlags[f] = b
        }

        val soaCount = s0Cnt.toInt()
        val soa = FloatArray(soaCount)
        val soaBase = s0Off.toInt()
        for (ch in 0 until NUM_CHANNELS) {
            val chBase = ch * frameCount
            for (f in 0 until frameCount) {
                val idx = chBase + f
                val v = reader.getF32Le(soaBase + idx * 4)
                if (!v.isFinite()) {
                    return BinaryParseResult.Failure(MwStatus.ERR_NON_FINITE_DETECTED, "Non-finite SoA value")
                }
                if (!isChannelValid(ch, v, frameFlags[f].toInt() and 0xFF)) {
                    return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Out-of-range channel $ch")
                }
                soa[idx] = v
            }
        }

        val phrases = ArrayList<PhraseBoundary>(s2Cnt.toInt())
        var prevEnd = 0
        var p = s2Off.toInt()
        for (i in 0 until s2Cnt.toInt()) {
            val st = reader.getU32Le(p).toInt()
            val en = reader.getU32Le(p + 4).toInt()
            if (st < prevEnd || st >= en || en > frameCount) {
                return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Invalid phrase boundary")
            }
            prevEnd = en
            phrases.add(PhraseBoundary(st, en))
            p += 8
        }

        val guideNotes = ArrayList<GuideNote>(s3Cnt.toInt())
        p = s3Off.toInt()
        for (i in 0 until s3Cnt.toInt()) {
            val st = reader.getU32Le(p).toInt()
            val en = reader.getU32Le(p + 4).toInt()
            val targetQ = reader.getI16Le(p + 8).toInt()
            val flags = reader.getU16Le(p + 10)
            val med = reader.getF32Le(p + 12)
            val conf = reader.getF32Le(p + 16)
            if (!med.isFinite() || !conf.isFinite()) {
                return BinaryParseResult.Failure(MwStatus.ERR_NON_FINITE_DETECTED, "Non-finite guide note")
            }
            if (st < 0 || st >= en || en > frameCount || targetQ !in 36..96 || (flags and 0x1.inv()) != 0 ||
                med < 36.0f || med > 96.0f || conf < 0.0f || conf > 1.0f
            ) {
                return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Invalid guide note")
            }
            guideNotes.add(GuideNote(st, en, targetQ, flags, med, conf))
            p += 20
        }

        val vibratoSpans = ArrayList<VibratoSpan>(s4Cnt.toInt())
        p = s4Off.toInt()
        var prevVibNoteIdx = -1
        var prevVibStart = -1
        var prevVibEnd = -1
        for (i in 0 until s4Cnt.toInt()) {
            val noteIdx = reader.getU32Le(p).toInt()
            val st = reader.getU32Le(p + 4).toInt()
            val en = reader.getU32Le(p + 8).toInt()
            val rate = reader.getF32Le(p + 12)
            val ext = reader.getF32Le(p + 16)
            if (!rate.isFinite() || !ext.isFinite()) {
                return BinaryParseResult.Failure(MwStatus.ERR_NON_FINITE_DETECTED, "Non-finite vibrato span")
            }
            if (noteIdx < 0 || noteIdx >= guideNotes.size || st < 0 || st >= en || en > frameCount ||
                rate < 4.5f || rate > 7.5f || ext < 20.0f || ext > 120.0f
            ) {
                return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Invalid vibrato span")
            }
            val note = guideNotes[noteIdx]
            if (st < note.startFrame || en > note.endFrame) {
                return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Vibrato span outside guide note bounds")
            }
            if (i > 0) {
                if (noteIdx < prevVibNoteIdx ||
                    (noteIdx == prevVibNoteIdx && st < prevVibEnd)
                ) {
                    return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Unsorted or overlapping vibrato spans")
                }
            }
            prevVibNoteIdx = noteIdx
            prevVibStart = st
            prevVibEnd = en
            vibratoSpans.add(VibratoSpan(noteIdx, st, en, rate, ext))
            p += 20
        }

        val scoopSpans = ArrayList<ScoopSpan>(s5Cnt.toInt())
        p = s5Off.toInt()
        var prevScoopNoteIdx = -1
        var prevScoopStart = -1
        for (i in 0 until s5Cnt.toInt()) {
            val noteIdx = reader.getU32Le(p).toInt()
            val st = reader.getU32Le(p + 4).toInt()
            val en = reader.getU32Le(p + 8).toInt()
            val depth = reader.getF32Le(p + 12)
            if (!depth.isFinite()) {
                return BinaryParseResult.Failure(MwStatus.ERR_NON_FINITE_DETECTED, "Non-finite scoop span")
            }
            if (noteIdx < 0 || noteIdx >= guideNotes.size || st < 0 || st >= en || en > frameCount ||
                depth < -300.0f || depth > -80.0f
            ) {
                return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Invalid scoop span")
            }
            val note = guideNotes[noteIdx]
            // Scoop onset may begin up to 22 frames before note.startFrame (rising onset) but must end inside note.
            if (en <= note.startFrame || en > note.endFrame || st.toLong() + 22L < note.startFrame.toLong()) {
                return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Scoop span outside guide note bounds")
            }
            if (i > 0 && noteIdx <= prevScoopNoteIdx) {
                return BinaryParseResult.Failure(MwStatus.ERR_FORMAT_CORRUPT, "Unsorted or duplicate-note scoop spans")
            }
            prevScoopNoteIdx = noteIdx
            prevScoopStart = st
            scoopSpans.add(ScoopSpan(noteIdx, st, en, depth))
            p += 16
        }

        return BinaryParseResult.Success(
            ExtractedFeaturesDto(
                sourceType = sourceType,
                frameCount = frameCount,
                totalSamples = totalSamples,
                globalValidFlags = globalValidFlags.toInt(),
                tuningOffsetCent = tuningOffsetCent,
                soaFeatures = soa,
                frameFlags = frameFlags,
                phraseBoundaries = phrases,
                guideNotes = guideNotes,
                vibratoSpans = vibratoSpans,
                scoopSpans = scoopSpans,
            )
        )
    }

    private fun isChannelValid(ch: Int, v: Float, flags: Int): Boolean {
        val voiced = (flags and MwFrameFlags.FLAG_VOICED) != 0
        return when (ch) {
            0 -> if (voiced) v in 36.0f..96.0f else v == 0.0f
            1 -> v in 0.0f..1.0f
            2 -> v == (if (voiced) 1.0f else 0.0f)
            3 -> v in -120.0f..0.0f
            4 -> if (voiced) v in -20.0f..40.0f else v == 0.0f
            5 -> if (voiced) v in 0.0f..30.0f else v == 0.0f
            6 -> v in 0.0f..1e6f
            7 -> if (voiced) v in -40.0f..20.0f else v == 0.0f
            8 -> if (voiced) v in 0.0f..24000.0f else v == 0.0f
            9 -> if ((flags and MwFrameFlags.FLAG_H1_H2_VALID) != 0) v in -30.0f..30.0f else v == 0.0f
            10 -> if ((flags and MwFrameFlags.FLAG_JITTER_SHIMMER_VALID) != 0) v in 0.0f..20.0f else v == 0.0f
            11 -> if ((flags and MwFrameFlags.FLAG_JITTER_SHIMMER_VALID) != 0) v in 0.0f..30.0f else v == 0.0f
            else -> false
        }
    }
}
