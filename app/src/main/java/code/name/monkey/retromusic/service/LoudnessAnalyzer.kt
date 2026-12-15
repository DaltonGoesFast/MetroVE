package code.name.monkey.retromusic.service

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import code.name.monkey.retromusic.extensions.uri
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.util.logE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Gain that brings a track's average level near [TARGET_RMS_DB].
 * [peak] is the largest absolute sample seen, from 0 to about 1.
 */
internal data class MeasuredLoudness(
    val gainDb: Float,
    val peak: Float,
) {
    companion object {
        val UNITY = MeasuredLoudness(0f, 1f)
    }
}

/**
 * Estimates track loudness by decoding a few slices to PCM.
 * Used when ReplayGain tags are missing (typical for ytdlnis downloads).
 * Target matches ReplayGain 2.0's -18 LUFS reference as closely as a fast
 * RMS pass can; tagged files still prefer real ReplayGain values.
 */
internal object LoudnessAnalyzer {
    private const val TARGET_RMS_DB = -18f
    private const val MIN_GAIN_DB = -15f
    private const val MAX_GAIN_DB = 12f
    private const val WINDOW_SECONDS = 5
    private const val WINDOW_DEADLINE_MS = 1500L
    private val SLICE_FRACTIONS = doubleArrayOf(0.12, 0.37, 0.62, 0.87)

    private val decodeLock = Mutex()

    suspend fun measure(context: Context, song: Song): MeasuredLoudness? {
        val job = coroutineContext[Job]
        return decodeLock.withLock {
            if (job?.isActive == false) throw CancellationException()
            measureBlocking(context, song) { job?.isActive != false }
        }
    }

    private fun measureBlocking(context: Context, song: Song, isActive: () -> Boolean): MeasuredLoudness? {
        val source = openSource(context, song) ?: return null
        var codec: MediaCodec? = null
        try {
            val extractor = source.extractor
            val track = selectAudioTrack(extractor) ?: return null
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            extractor.selectTrack(track)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            var sampleRate = format.intOr(MediaFormat.KEY_SAMPLE_RATE, 44100)
            var channels = format.intOr(MediaFormat.KEY_CHANNEL_COUNT, 2).coerceAtLeast(1)
            val durationUs = when {
                format.containsKey(MediaFormat.KEY_DURATION) -> format.getLong(MediaFormat.KEY_DURATION)
                song.duration > 0 -> song.duration * 1000
                else -> 0L
            }

            var sumSq = 0.0
            var count = 0L
            var peak = 0f
            val starts = sliceStarts(durationUs)
            for (index in starts.indices) {
                if (!isActive()) throw CancellationException()
                if (index > 0) {
                    extractor.seekTo(starts[index], MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    codec.flush()
                }
                val window = decodeWindow(extractor, codec, sampleRate, channels, isActive)
                sampleRate = window.sampleRate
                channels = window.channels
                if (window.count < 1000) continue
                val rms = sqrt(window.sumSq / window.count)
                // Skip near-silence so a quiet intro does not set the gain for the whole song.
                if (rms < 1e-3) continue
                sumSq += window.sumSq
                count += window.count
                if (window.peak > peak) peak = window.peak
            }

            if (count < 8000) return null
            val rms = sqrt(sumSq / count).toFloat().coerceAtLeast(1e-7f)
            val rmsDb = 20f * log10(rms)
            if (rmsDb < -50f) return MeasuredLoudness.UNITY
            val gainDb = (TARGET_RMS_DB - rmsDb).coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
            val safePeak = if (peak <= 0f) 1f else peak.coerceAtMost(4f)
            return MeasuredLoudness(gainDb, safePeak).withClipProtection()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logE("Loudness ${song.title}: ${e.message}")
            return null
        } finally {
            codec?.let {
                try {
                    it.stop()
                } catch (_: Exception) {
                }
                try {
                    it.release()
                } catch (_: Exception) {
                }
            }
            source.close()
        }
    }

    private fun sliceStarts(durationUs: Long): LongArray {
        val windowUs = WINDOW_SECONDS * 1_000_000L
        if (durationUs < windowUs * 3) return longArrayOf(0L)
        val maxStart = (durationUs - windowUs).coerceAtLeast(0L)
        return LongArray(SLICE_FRACTIONS.size) { index ->
            (durationUs * SLICE_FRACTIONS[index]).toLong().coerceIn(0L, maxStart)
        }
    }

    private fun decodeWindow(
        extractor: MediaExtractor,
        codec: MediaCodec,
        initialSampleRate: Int,
        initialChannels: Int,
        isActive: () -> Boolean,
    ): WindowStats {
        var sumSq = 0.0
        var count = 0L
        var peak = 0f
        var sampleRate = initialSampleRate.coerceAtLeast(8000)
        var channels = initialChannels.coerceAtLeast(1)
        var encoding = AudioFormat.ENCODING_PCM_16BIT
        var inputEos = false
        val deadline = SystemClock.elapsedRealtime() + WINDOW_DEADLINE_MS
        val info = MediaCodec.BufferInfo()
        while (SystemClock.elapsedRealtime() < deadline && isActive()) {
            if (!inputEos) {
                val inIndex = codec.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val buffer = codec.getInputBuffer(inIndex)
                    val size = if (buffer != null) extractor.readSampleData(buffer, 0) else -1
                    if (buffer == null || size < 0) {
                        codec.queueInputBuffer(
                            inIndex,
                            0,
                            0,
                            0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        inputEos = true
                    } else {
                        codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            when (val outIndex = codec.dequeueOutputBuffer(info, 10_000)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> if (inputEos) break
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = codec.outputFormat
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                        fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                    ) {
                        encoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    }
                    sampleRate = fmt.intOr(MediaFormat.KEY_SAMPLE_RATE, sampleRate).coerceAtLeast(8000)
                    channels = fmt.intOr(MediaFormat.KEY_CHANNEL_COUNT, channels).coerceAtLeast(1)
                }
                else -> if (outIndex >= 0) {
                    if (info.size > 0) {
                        codec.getOutputBuffer(outIndex)?.let { buffer ->
                            val pcm = readPcm(buffer, info, encoding)
                            sumSq += pcm.sumSq
                            count += pcm.count
                            if (pcm.peak > peak) peak = pcm.peak
                        }
                    }
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(outIndex, false)
                    val limit = sampleRate.toLong() * channels * WINDOW_SECONDS
                    if (count >= limit || eos) break
                }
            }
        }
        return WindowStats(sumSq, count, peak, sampleRate, channels)
    }

    private fun readPcm(buffer: ByteBuffer, info: MediaCodec.BufferInfo, encoding: Int): PcmStats {
        val view = buffer.duplicate().order(ByteOrder.nativeOrder())
        view.position(info.offset)
        view.limit(info.offset + info.size)
        var sumSq = 0.0
        var count = 0L
        var peak = 0f
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val floats = view.asFloatBuffer()
            while (floats.hasRemaining()) {
                val sample = floats.get()
                val magnitude = abs(sample)
                if (magnitude > peak) peak = magnitude
                sumSq += (sample * sample).toDouble()
                count++
            }
        } else {
            val shorts = view.asShortBuffer()
            while (shorts.hasRemaining()) {
                val sample = shorts.get() / 32768f
                val magnitude = abs(sample)
                if (magnitude > peak) peak = magnitude
                sumSq += (sample * sample).toDouble()
                count++
            }
        }
        return PcmStats(sumSq, count, peak)
    }

    private fun selectAudioTrack(extractor: MediaExtractor): Int? {
        for (index in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) return index
        }
        return null
    }

    private fun openSource(context: Context, song: Song): Source? {
        if (song.id > 0) {
            try {
                val pfd = context.contentResolver.openFileDescriptor(song.uri, "r")
                if (pfd != null) {
                    val extractor = MediaExtractor()
                    try {
                        extractor.setDataSource(pfd.fileDescriptor)
                        return Source(extractor, pfd)
                    } catch (e: Exception) {
                        extractor.release()
                        pfd.close()
                    }
                }
            } catch (_: Exception) {
            }
        }
        if (song.data.isNotBlank()) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(song.data)
                return Source(extractor, null)
            } catch (_: Exception) {
                extractor.release()
            }
        }
        return null
    }

    private fun MediaFormat.intOr(key: String, fallback: Int): Int {
        return if (containsKey(key)) getInteger(key) else fallback
    }

    private class Source(
        val extractor: MediaExtractor,
        private val pfd: ParcelFileDescriptor?,
    ) : Closeable {
        override fun close() {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
            try {
                pfd?.close()
            } catch (_: Exception) {
            }
        }
    }

    private data class WindowStats(
        val sumSq: Double,
        val count: Long,
        val peak: Float,
        val sampleRate: Int,
        val channels: Int,
    )

    private data class PcmStats(
        val sumSq: Double,
        val count: Long,
        val peak: Float,
    )
}
