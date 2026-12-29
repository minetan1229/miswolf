package com.miswolf.app.separation

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.miswolf.app.nativebridge.MwStatus
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Synchronous pull-based MediaExtractor + MediaCodec sequential decoder per DD-5 §3.3 #2.
 *
 * Guarantees:
 * - Never calls `seekTo`.
 * - Rejects DRM / encrypted streams with [MwStatus.ERR_FORMAT_CORRUPT].
 * - Re-reads sample rate, channel count, and PCM encoding on every `INFO_OUTPUT_FORMAT_CHANGED`.
 * - Accepts `ENCODING_PCM_16BIT`, `ENCODING_PCM_FLOAT`, and (API 31+) `ENCODING_PCM_24BIT_PACKED` / `ENCODING_PCM_32BIT`.
 * - Duplicates mono (1ch) to stereo L/R, normalizes 3..8ch surround to stereo, and rejects >8ch or mid-stream SR/channel changes.
 * - Enforces 600.0s (26,460,000 frames @ 44.1kHz) limit with [MwStatus.ERR_SONG_TOO_LONG].
 * - Resamples non-44.1kHz streams to 44.1kHz stereo using a stateful windowed-sinc resampler.
 * - Releases codec, extractor, and ParcelFileDescriptor idempotently in [close] / `finally`.
 */
class MediaCodecSequentialDecoder private constructor(
    override val inputSha256: String,
    private val extractor: MediaExtractor,
    private val codec: MediaCodec,
    private val pfd: ParcelFileDescriptor?,
    override val estimatedDurationSeconds: Double,
    private val targetSampleRate: Int = TARGET_SAMPLE_RATE,
) : AudioPcm44kSource {

    private val closed = AtomicBoolean(false)
    private val bufferInfo = MediaCodec.BufferInfo()

    private var inputEos = false
    private var outputEos = false
    private var consecutiveTryAgain = 0
    private var lastProgressElapsedMs: Long = SystemClock.elapsedRealtime()
    private var channelScratch = FloatArray(MAX_SUPPORTED_CHANNELS)

    private var activeSampleRate: Int = -1
    private var activeChannelCount: Int = -1
    private var activePcmEncoding: Int = AudioFormat.ENCODING_PCM_16BIT

    // Bounded FIFO holding decoded stereo Float32 interleaved samples at targetSampleRate.
    private var pendingStereo = FloatArray(PENDING_BUFFER_INITIAL_FRAMES * 2)
    private var pendingReadFrame = 0
    private var pendingWriteFrame = 0

    // Raw decoded stereo buffer at activeSampleRate (before resampling).
    private var decodedSourceBuf = FloatArray(DECODED_SCRATCH_FRAMES * 2)
    private var resampler: StreamingStereoResampler? = null
    private val resamplerSink: (Float, Float) -> Unit = ::appendPendingSingleFrame

    private var totalDecodedFrames44k: Long = 0L

    override fun skipFrames(frames: Long) {
        require(frames >= 0L) { "frames must be non-negative: $frames" }
        if (frames == 0L) return
        val scratch = FloatArray(SKIP_CHUNK_FRAMES * 2)
        var remaining = frames
        while (remaining > 0L) {
            val toRead = minOf(remaining, SKIP_CHUNK_FRAMES.toLong()).toInt()
            val n = readFrames(scratch, toRead)
            if (n <= 0) {
                throw SeparationAbortException(
                    MwStatus.ERR_FORMAT_CORRUPT,
                    "Unexpected EOF while skipping $frames frames (remaining=$remaining)",
                )
            }
            remaining -= n.toLong()
        }
    }

    override fun readFrames(outInterleaved: FloatArray, maxFrames: Int): Int {
        if (closed.get()) {
            throw SeparationAbortException(MwStatus.ERR_INTERNAL, "Decoder is already closed")
        }
        if (maxFrames <= 0) return 0
        require(outInterleaved.size >= maxFrames * 2) {
            "outInterleaved too small: ${outInterleaved.size} < ${maxFrames * 2}"
        }

        consecutiveTryAgain = 0
        lastProgressElapsedMs = SystemClock.elapsedRealtime()
        var produced = 0
        while (produced < maxFrames) {
            val available = pendingWriteFrame - pendingReadFrame
            if (available > 0) {
                val copyCount = minOf(available, maxFrames - produced)
                System.arraycopy(
                    pendingStereo,
                    pendingReadFrame * 2,
                    outInterleaved,
                    produced * 2,
                    copyCount * 2,
                )
                pendingReadFrame += copyCount
                produced += copyCount
                if (pendingReadFrame == pendingWriteFrame) {
                    pendingReadFrame = 0
                    pendingWriteFrame = 0
                }
                continue
            }

            if (outputEos) {
                break
            }

            if (available >= MAX_PENDING_FRAMES) {
                continue
            }

            pumpCodecOnce()
        }
        return produced
    }

    private fun pumpCodecOnce() {
        var madeProgress = false
        try {
            if (!inputEos) {
                val inIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                if (inIndex >= 0) {
                    madeProgress = true
                    val inputBuffer = codec.getInputBuffer(inIndex)
                    if (inputBuffer == null) {
                        throw SeparationAbortException(
                            MwStatus.ERR_FORMAT_CORRUPT,
                            "MediaCodec returned null input buffer",
                        )
                    }
                    inputBuffer.clear()
                    val sampleSize = extractor.readSampleData(inputBuffer, 0)
                    if (sampleSize < 0) {
                        codec.queueInputBuffer(
                            inIndex,
                            0,
                            0,
                            0L,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        )
                        inputEos = true
                    } else {
                        val flags = extractor.sampleFlags
                        if ((flags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
                            throw SeparationAbortException(
                                MwStatus.ERR_FORMAT_CORRUPT,
                                "Encrypted audio sample detected",
                            )
                        }
                        val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                        codec.queueInputBuffer(inIndex, 0, sampleSize, ptsUs, 0)
                        extractor.advance()
                    }
                }
            }

            val outIndex = codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
            when {
                outIndex >= 0 -> {
                    madeProgress = true
                    try {
                        if (bufferInfo.size > 0) {
                            ensureFormatInitialized(codec.outputFormat)
                            val outBuf = codec.getOutputBuffer(outIndex)
                                ?: throw SeparationAbortException(
                                    MwStatus.ERR_FORMAT_CORRUPT,
                                    "MediaCodec returned null output buffer",
                                )
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            outBuf.order(ByteOrder.nativeOrder())
                            consumeDecodedPcm(outBuf)
                        }
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputEos = true
                            resampler?.flush(resamplerSink)
                        }
                    } finally {
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                }

                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    madeProgress = true
                    applyOutputFormatChange(codec.outputFormat)
                }

                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!madeProgress) {
                        consecutiveTryAgain += 1
                        val stalledMs = SystemClock.elapsedRealtime() - lastProgressElapsedMs
                        if (consecutiveTryAgain > MAX_CONSECUTIVE_TRY_AGAIN || stalledMs >= STALL_TIMEOUT_MS) {
                            throw SeparationAbortException(
                                MwStatus.ERR_FORMAT_CORRUPT,
                                "MediaCodec stalled: tryAgain=$consecutiveTryAgain, elapsedMs=$stalledMs",
                            )
                        }
                    }
                }
            }
            if (madeProgress) {
                consecutiveTryAgain = 0
                lastProgressElapsedMs = SystemClock.elapsedRealtime()
            }
        } catch (e: MediaCodec.CodecException) {
            throw SeparationAbortException(
                MwStatus.ERR_FORMAT_CORRUPT,
                "MediaCodec error: ${e.diagnosticInfo}",
                e,
            )
        } catch (e: IllegalStateException) {
            throw SeparationAbortException(
                MwStatus.ERR_FORMAT_CORRUPT,
                "MediaCodec illegal state: ${e.message}",
                e,
            )
        }
    }

    private fun ensureFormatInitialized(format: MediaFormat) {
        if (activeSampleRate <= 0 || activeChannelCount <= 0) {
            applyOutputFormatChange(format)
        }
    }

    private fun applyOutputFormatChange(format: MediaFormat) {
        if (!format.containsKey(MediaFormat.KEY_SAMPLE_RATE) ||
            !format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
        ) {
            throw SeparationAbortException(
                MwStatus.ERR_FORMAT_CORRUPT,
                "Output format missing sample rate or channel count",
            )
        }

        val sr = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val ch = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }

        if (sr <= 0) {
            throw SeparationAbortException(MwStatus.ERR_FORMAT_CORRUPT, "Invalid sample rate: $sr")
        }
        if (ch !in 1..MAX_SUPPORTED_CHANNELS) {
            throw SeparationAbortException(
                MwStatus.ERR_FORMAT_CORRUPT,
                "Unsupported channel count: $ch (supported: 1..$MAX_SUPPORTED_CHANNELS)",
            )
        }
        if (!isSupportedPcmEncoding(encoding)) {
            throw SeparationAbortException(
                MwStatus.ERR_FORMAT_CORRUPT,
                "Unsupported PCM encoding: $encoding",
            )
        }

        // Reject mid-stream sample rate or channel count changes per DD-5 §3.3 #2.
        if (activeSampleRate > 0 && (sr != activeSampleRate || ch != activeChannelCount)) {
            throw SeparationAbortException(
                MwStatus.ERR_FORMAT_CORRUPT,
                "Mid-stream format change rejected: (${activeSampleRate}Hz/${activeChannelCount}ch) -> (${sr}Hz/${ch}ch)",
            )
        }

        activeSampleRate = sr
        activeChannelCount = ch
        activePcmEncoding = encoding
        if (sr != targetSampleRate && resampler == null) {
            resampler = StreamingStereoResampler(sr, targetSampleRate)
        }
    }

    private fun consumeDecodedPcm(buffer: ByteBuffer) {
        val bytesPerSample = pcmBytesPerSample(activePcmEncoding)
        if (bytesPerSample <= 0) {
            throw SeparationAbortException(
                MwStatus.ERR_FORMAT_CORRUPT,
                "Unsupported PCM encoding: $activePcmEncoding",
            )
        }
        val ch = activeChannelCount
        val frameBytes = bytesPerSample * ch
        val frameCount = buffer.remaining() / frameBytes
        if (frameCount <= 0) return

        val requiredFloatCount = frameCount * 2
        if (decodedSourceBuf.size < requiredFloatCount) {
            decodedSourceBuf = FloatArray(requiredFloatCount)
        }

        val is24Bit = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            activePcmEncoding == AudioFormat.ENCODING_PCM_24BIT_PACKED
        val is32Bit = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            activePcmEncoding == AudioFormat.ENCODING_PCM_32BIT

        for (i in 0 until frameCount) {
            for (c in 0 until ch) {
                val sample = when {
                    activePcmEncoding == AudioFormat.ENCODING_PCM_16BIT ->
                        buffer.short.toFloat() * PCM_16_SCALE
                    activePcmEncoding == AudioFormat.ENCODING_PCM_FLOAT -> {
                        val f = buffer.float
                        if (!f.isFinite()) {
                            throw SeparationAbortException(
                                MwStatus.ERR_NON_FINITE_DETECTED,
                                "Non-finite decoded PCM sample at frame $i ch $c",
                            )
                        }
                        f
                    }
                    is24Bit -> readPcm24PackedLittleEndian(buffer) * PCM_24_SCALE
                    is32Bit -> buffer.int.toFloat() * PCM_32_SCALE
                    else -> throw SeparationAbortException(
                        MwStatus.ERR_FORMAT_CORRUPT,
                        "Unsupported PCM encoding: $activePcmEncoding",
                    )
                }
                channelScratch[c] = sample
            }
            val base = i * 2
            downmixFrameToStereo(channelScratch, ch, decodedSourceBuf, base)
        }

        val activeResampler = resampler
        if (activeResampler == null) {
            appendPendingStereo(decodedSourceBuf, frameCount)
        } else {
            activeResampler.process(decodedSourceBuf, frameCount, resamplerSink)
        }
    }

    private fun appendPendingStereo(interleaved: FloatArray, frameCount: Int) {
        if (frameCount <= 0) return
        val newTotal = totalDecodedFrames44k + frameCount.toLong()
        if (newTotal > SeparationOrchestrator.MAX_DURATION_FRAMES_44K) {
            throw SeparationAbortException(
                MwStatus.ERR_SONG_TOO_LONG,
                "Decoded audio exceeds 600s limit ($newTotal > ${SeparationOrchestrator.MAX_DURATION_FRAMES_44K} frames)",
            )
        }
        ensurePendingCapacity(frameCount)
        System.arraycopy(interleaved, 0, pendingStereo, pendingWriteFrame * 2, frameCount * 2)
        pendingWriteFrame += frameCount
        totalDecodedFrames44k = newTotal
    }

    private fun appendPendingSingleFrame(left: Float, right: Float) {
        val newTotal = totalDecodedFrames44k + 1L
        if (newTotal > SeparationOrchestrator.MAX_DURATION_FRAMES_44K) {
            throw SeparationAbortException(
                MwStatus.ERR_SONG_TOO_LONG,
                "Decoded audio exceeds 600s limit ($newTotal > ${SeparationOrchestrator.MAX_DURATION_FRAMES_44K} frames)",
            )
        }
        ensurePendingCapacity(1)
        val idx = pendingWriteFrame * 2
        pendingStereo[idx] = left
        pendingStereo[idx + 1] = right
        pendingWriteFrame += 1
        totalDecodedFrames44k = newTotal
    }

    private fun ensurePendingCapacity(additionalFrames: Int) {
        val currentFrames = pendingWriteFrame - pendingReadFrame
        val requiredFrames = currentFrames + additionalFrames
        val capacityFrames = pendingStereo.size / 2
        if (pendingWriteFrame + additionalFrames <= capacityFrames) {
            return
        }
        if (requiredFrames <= capacityFrames) {
            System.arraycopy(
                pendingStereo,
                pendingReadFrame * 2,
                pendingStereo,
                0,
                currentFrames * 2,
            )
            pendingReadFrame = 0
            pendingWriteFrame = currentFrames
            return
        }
        val newCapacityFrames = if (requiredFrames <= MAX_PENDING_FRAMES) {
            minOf(maxOf(capacityFrames * 2, requiredFrames), MAX_PENDING_FRAMES)
        } else {
            throw SeparationAbortException(
                MwStatus.ERR_OUT_OF_MEMORY,
                "Pending stereo decode buffer exceeded cap ($requiredFrames > $MAX_PENDING_FRAMES frames)",
            )
        }
        val grown = FloatArray(newCapacityFrames * 2)
        System.arraycopy(pendingStereo, pendingReadFrame * 2, grown, 0, currentFrames * 2)
        pendingStereo = grown
        pendingReadFrame = 0
        pendingWriteFrame = currentFrames
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            codec.stop()
        } catch (_: Exception) {
            // Safe cleanup when decoder failed before starting.
        }
        try {
            codec.release()
        } catch (_: Exception) {
            // Best-effort release.
        }
        try {
            extractor.release()
        } catch (_: Exception) {
            // Best-effort release.
        }
        try {
            pfd?.close()
        } catch (_: Exception) {
            // Best-effort release.
        }
    }

    companion object {
        const val TARGET_SAMPLE_RATE = 44_100
        const val MAX_PENDING_FRAMES = 2 * 343_980
        const val MAX_SUPPORTED_CHANNELS = 8
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val MAX_CONSECUTIVE_TRY_AGAIN = 200
        private const val STALL_TIMEOUT_MS = 5_000L
        private const val PCM_16_SCALE = 1.0f / 32768.0f
        private const val PCM_24_SCALE = 1.0f / 8388608.0f
        private const val PCM_32_SCALE = 1.0f / 2147483648.0f
        private const val SQRT_HALF = 0.70710677f
        private const val NORM_5_1 = 1.0f / (1.0f + SQRT_HALF + SQRT_HALF)
        private const val NORM_7_1 = 1.0f / (1.0f + SQRT_HALF + 0.5f + 0.5f)

        internal fun isSupportedPcmEncoding(encoding: Int): Boolean {
            if (encoding == AudioFormat.ENCODING_PCM_16BIT ||
                encoding == AudioFormat.ENCODING_PCM_FLOAT
            ) {
                return true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED ||
                    encoding == AudioFormat.ENCODING_PCM_32BIT
                ) {
                    return true
                }
            }
            return false
        }

        internal fun pcmBytesPerSample(encoding: Int): Int {
            return when {
                encoding == AudioFormat.ENCODING_PCM_16BIT -> 2
                encoding == AudioFormat.ENCODING_PCM_FLOAT -> 4
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    encoding == AudioFormat.ENCODING_PCM_32BIT -> 4
                else -> -1
            }
        }

        internal fun readPcm24PackedLittleEndian(buffer: ByteBuffer): Float {
            val b0 = buffer.get().toInt() and 0xFF
            val b1 = buffer.get().toInt() and 0xFF
            val b2 = buffer.get().toInt() // signed high byte for sign extension
            val signed24 = (b2 shl 16) or (b1 shl 8) or b0
            return signed24.toFloat()
        }

        /**
         * Downmixes 1..8 channels into stereo L/R with gain normalization so full-scale
         * coherent signals do not clip beyond [-1, 1].
         */
        internal fun downmixFrameToStereo(
            channels: FloatArray,
            channelCount: Int,
            outInterleaved: FloatArray,
            outOffset: Int,
        ) {
            when (channelCount) {
                1 -> {
                    val m = channels[0]
                    outInterleaved[outOffset] = m
                    outInterleaved[outOffset + 1] = m
                }
                2 -> {
                    outInterleaved[outOffset] = channels[0]
                    outInterleaved[outOffset + 1] = channels[1]
                }
                3 -> {
                    // 3.0 layout (FL, FR, FC): distribute center symmetrically to L and R
                    val fc = channels[2] * SQRT_HALF
                    val norm = 1.0f / (1.0f + SQRT_HALF)
                    outInterleaved[outOffset] = (channels[0] + fc) * norm
                    outInterleaved[outOffset + 1] = (channels[1] + fc) * norm
                }
                6 -> {
                    // Standard 5.1 layout: FL, FR, FC, LFE, BL, BR
                    val fc = channels[2] * SQRT_HALF
                    outInterleaved[outOffset] = (channels[0] + fc + channels[4] * SQRT_HALF) * NORM_5_1
                    outInterleaved[outOffset + 1] = (channels[1] + fc + channels[5] * SQRT_HALF) * NORM_5_1
                }
                8 -> {
                    // Standard 7.1 layout: FL, FR, FC, LFE, BL, BR, SL, SR
                    val fc = channels[2] * SQRT_HALF
                    outInterleaved[outOffset] =
                        (channels[0] + fc + (channels[4] + channels[6]) * 0.5f) * NORM_7_1
                    outInterleaved[outOffset + 1] =
                        (channels[1] + fc + (channels[5] + channels[7]) * 0.5f) * NORM_7_1
                }
                else -> {
                    var sumL = 0.0f
                    var sumR = 0.0f
                    var cntL = 0
                    var cntR = 0
                    for (c in 0 until channelCount) {
                        if ((c and 1) == 0) {
                            sumL += channels[c]
                            cntL++
                        } else {
                            sumR += channels[c]
                            cntR++
                        }
                    }
                    outInterleaved[outOffset] = if (cntL > 0) sumL / cntL.toFloat() else 0.0f
                    outInterleaved[outOffset + 1] = if (cntR > 0) sumR / cntR.toFloat() else outInterleaved[outOffset]
                }
            }
        }
        private const val PENDING_BUFFER_INITIAL_FRAMES = 32_768
        private const val DECODED_SCRATCH_FRAMES = 16_384
        private const val SKIP_CHUNK_FRAMES = 16_384

        fun openFromFile(file: File, inputSha256: String): MediaCodecSequentialDecoder {
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            return openFromPfd(pfd, inputSha256)
        }

        fun openFromUri(
            context: Context,
            uri: Uri,
            inputSha256: String,
        ): MediaCodecSequentialDecoder {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: throw SeparationAbortException(
                    MwStatus.ERR_IO_FAILED,
                    "Unable to open audio URI: $uri",
                )
            return openFromPfd(pfd, inputSha256)
        }

        private fun openFromPfd(
            pfd: ParcelFileDescriptor,
            inputSha256: String,
        ): MediaCodecSequentialDecoder {
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                extractor.setDataSource(pfd.fileDescriptor)
                if (extractor.drmInitData != null) {
                    throw SeparationAbortException(
                        MwStatus.ERR_FORMAT_CORRUPT,
                        "DRM-protected audio stream is not supported",
                    )
                }

                val trackIndex = findFirstAudioTrack(extractor)
                if (trackIndex < 0) {
                    throw SeparationAbortException(
                        MwStatus.ERR_FORMAT_CORRUPT,
                        "No audio/ track found in container",
                    )
                }

                extractor.selectTrack(trackIndex)
                val trackFormat = extractor.getTrackFormat(trackIndex)
                val mime = trackFormat.getString(MediaFormat.KEY_MIME)
                    ?: throw SeparationAbortException(
                        MwStatus.ERR_FORMAT_CORRUPT,
                        "Audio track missing MIME type",
                    )

                val durationUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                    trackFormat.getLong(MediaFormat.KEY_DURATION)
                } else {
                    0L
                }
                val estimatedSeconds = (durationUs.coerceAtLeast(0L)).toDouble() / 1_000_000.0

                val createdCodec = MediaCodec.createDecoderByType(mime)
                codec = createdCodec
                createdCodec.configure(trackFormat, null, null, 0)
                createdCodec.start()

                return MediaCodecSequentialDecoder(
                    inputSha256 = inputSha256,
                    extractor = extractor,
                    codec = createdCodec,
                    pfd = pfd,
                    estimatedDurationSeconds = estimatedSeconds,
                )
            } catch (e: CancellationException) {
                releaseQuietly(codec, extractor, pfd)
                throw e
            } catch (e: SeparationAbortException) {
                releaseQuietly(codec, extractor, pfd)
                throw e
            } catch (e: IOException) {
                releaseQuietly(codec, extractor, pfd)
                throw SeparationAbortException(
                    MwStatus.ERR_IO_FAILED,
                    "I/O error opening audio stream: ${e.message}",
                    e,
                )
            } catch (e: SecurityException) {
                releaseQuietly(codec, extractor, pfd)
                throw SeparationAbortException(
                    MwStatus.ERR_IO_FAILED,
                    "Permission error opening audio stream: ${e.message}",
                    e,
                )
            } catch (e: MediaCodec.CodecException) {
                releaseQuietly(codec, extractor, pfd)
                throw SeparationAbortException(
                    MwStatus.ERR_FORMAT_CORRUPT,
                    "Failed to initialize MediaCodec decoder: ${e.diagnosticInfo}",
                    e,
                )
            } catch (e: Exception) {
                releaseQuietly(codec, extractor, pfd)
                throw SeparationAbortException(
                    MwStatus.ERR_FORMAT_CORRUPT,
                    "Failed to open audio stream: ${e.message}",
                    e,
                )
            }
        }

        private fun findFirstAudioTrack(extractor: MediaExtractor): Int {
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    return i
                }
            }
            return -1
        }

        private fun releaseQuietly(
            codec: MediaCodec?,
            extractor: MediaExtractor,
            pfd: ParcelFileDescriptor,
        ) {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
            try {
                pfd.close()
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * Stateful streaming resampler converting arbitrary input sample rates to 44.1kHz stereo Float32
 * using a precomputed 64-phase x 32-tap Blackman-windowed polyphase FIR table.
 */
internal class StreamingStereoResampler(
    inputSampleRate: Int,
    outputSampleRate: Int,
) {
    private val ratio: Double = inputSampleRate.toDouble() / outputSampleRate.toDouble()
    private val cutoff: Double = minOf(1.0, outputSampleRate.toDouble() / inputSampleRate.toDouble()) * 0.92
    private val historyLen = TAPS_PER_PHASE + 4

    // Precomputed 64 phases x 32 taps row-major FIR coefficient table.
    private val polyphaseTable: FloatArray = buildPolyphaseTable(cutoff)

    private val ringL = FloatArray(historyLen)
    private val ringR = FloatArray(historyLen)
    private var ringWrite = 0
    private var samplesSeen: Long = 0L
    private var nextOutputPos: Double = HALF_TAPS.toDouble()

    fun process(
        interleaved: FloatArray,
        frameCount: Int,
        emit: (left: Float, right: Float) -> Unit,
    ) {
        for (i in 0 until frameCount) {
            val base = i * 2
            ringL[ringWrite] = interleaved[base]
            ringR[ringWrite] = interleaved[base + 1]
            ringWrite = (ringWrite + 1) % historyLen
            samplesSeen += 1L

            while (nextOutputPos + HALF_TAPS.toDouble() < samplesSeen.toDouble()) {
                emitOne(emit)
                nextOutputPos += ratio
            }
        }
    }

    /**
     * Flushes remaining buffered input samples at EOF so trailing output frames are not dropped.
     */
    fun flush(emit: (left: Float, right: Float) -> Unit) {
        if (samplesSeen <= 0L) return
        while (nextOutputPos < samplesSeen.toDouble()) {
            emitOne(emit)
            nextOutputPos += ratio
        }
    }

    private fun emitOne(emit: (left: Float, right: Float) -> Unit) {
        val center = nextOutputPos.toLong()
        val frac = nextOutputPos - center.toDouble()
        val phase = (frac * NUM_PHASES.toDouble()).toInt().coerceIn(0, NUM_PHASES - 1)
        val tableBase = phase * TAPS_PER_PHASE

        var sumL = 0.0
        var sumR = 0.0
        for (t in 0 until TAPS_PER_PHASE) {
            val k = t - (HALF_TAPS - 1)
            val sampleIdx = center + k.toLong()
            if (sampleIdx < 0L || sampleIdx >= samplesSeen) continue
            val age = (samplesSeen - 1L - sampleIdx).toInt()
            if (age < 0 || age >= historyLen) continue
            val ringIdx = (ringWrite - 1 - age + historyLen) % historyLen
            val w = polyphaseTable[tableBase + t].toDouble()
            sumL += ringL[ringIdx].toDouble() * w
            sumR += ringR[ringIdx].toDouble() * w
        }
        emit(sumL.toFloat(), sumR.toFloat())
    }

    companion object {
        const val NUM_PHASES = 64
        const val TAPS_PER_PHASE = 32
        private const val HALF_TAPS = TAPS_PER_PHASE / 2

        private fun buildPolyphaseTable(cutoff: Double): FloatArray {
            val table = FloatArray(NUM_PHASES * TAPS_PER_PHASE)
            val doubleRow = DoubleArray(TAPS_PER_PHASE)
            for (phase in 0 until NUM_PHASES) {
                val frac = phase.toDouble() / NUM_PHASES.toDouble()
                var sum = 0.0
                for (t in 0 until TAPS_PER_PHASE) {
                    val k = t - (HALF_TAPS - 1)
                    val x = k.toDouble() - frac
                    val sinc = if (abs(x) < 1e-8) {
                        cutoff
                    } else {
                        val px = PI * x
                        sin(px * cutoff) / px
                    }
                    val u = (x / HALF_TAPS.toDouble() + 1.0) * 0.5
                    val blackman = if (u < 0.0 || u > 1.0) {
                        0.0
                    } else {
                        0.42 - 0.5 * cos(2.0 * PI * u) + 0.08 * cos(4.0 * PI * u)
                    }
                    val coeff = sinc * blackman
                    doubleRow[t] = coeff
                    sum += coeff
                }
                val norm = if (sum != 0.0) 1.0 / sum else 1.0
                val rowBase = phase * TAPS_PER_PHASE
                for (t in 0 until TAPS_PER_PHASE) {
                    table[rowBase + t] = (doubleRow[t] * norm).toFloat()
                }
            }
            return table
        }
    }
}
