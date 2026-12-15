package code.name.monkey.retromusic.service

import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.util.logE
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.Tag
import org.jaudiotagger.tag.flac.FlacTag
import org.jaudiotagger.tag.mp4.Mp4Tag
import org.jaudiotagger.tag.vorbiscomment.VorbisCommentTag
import java.io.File
import java.util.Locale
import kotlin.math.pow

/**
 * Reads ReplayGain 2.0 / R128 tags the same way established players do.
 * Based on Vinyl Music Player's extractor (GPL-3), cleaned up for Metro.
 */
object ReplayGainTagReader {
    private const val TRACK_GAIN = "REPLAYGAIN_TRACK_GAIN"
    private const val ALBUM_GAIN = "REPLAYGAIN_ALBUM_GAIN"
    private const val TRACK_PEAK = "REPLAYGAIN_TRACK_PEAK"
    private const val ALBUM_PEAK = "REPLAYGAIN_ALBUM_PEAK"
    private const val R128_TRACK = "R128_TRACK_GAIN"
    private const val R128_ALBUM = "R128_ALBUM_GAIN"
    private const val ITUNES = "----:com.apple.iTunes:"

    data class Tags(
        val trackGainDb: Float? = null,
        val albumGainDb: Float? = null,
        val trackPeak: Float = 1f,
        val albumPeak: Float = 1f,
    ) {
        val hasGain: Boolean get() = trackGainDb != null || albumGainDb != null

        /** Store playlists are mixed, so track gain is preferred. */
        internal fun toMeasured(): MeasuredLoudness? {
            val gain = trackGainDb ?: albumGainDb ?: return null
            val peak = when {
                trackGainDb != null -> trackPeak
                else -> albumPeak
            }.coerceIn(0.01f, 4f)
            return MeasuredLoudness(gain, peak).withClipProtection()
        }
    }

    fun read(song: Song): Tags? {
        val path = song.data
        if (path.isBlank()) return null
        val file = File(path)
        if (!file.isFile || !file.canRead()) return null
        return try {
            val audio = AudioFileIO.read(file)
            val tag = audio.tag ?: return null
            parse(tag)
        } catch (e: Exception) {
            logE("ReplayGain ${song.title}: ${e.message}")
            null
        }
    }

    private fun parse(tag: Tag): Tags? {
        val map = when (tag) {
            is VorbisCommentTag, is FlacTag -> parseNamed(tag)
            is Mp4Tag -> parseMp4(tag)
            else -> parseId3(tag)
        }
        if (map.isEmpty()) return null

        val track = map[TRACK_GAIN] ?: r128ToDb(map[R128_TRACK])
        val album = map[ALBUM_GAIN] ?: r128ToDb(map[R128_ALBUM])
        if (track == null && album == null) return null

        return Tags(
            trackGainDb = track,
            albumGainDb = album,
            trackPeak = map[TRACK_PEAK] ?: 1f,
            albumPeak = map[ALBUM_PEAK] ?: 1f,
        )
    }

    private fun parseNamed(tag: Tag): MutableMap<String, Float> {
        val out = HashMap<String, Float>()
        readField(tag, TRACK_GAIN, out)
        readField(tag, ALBUM_GAIN, out)
        readField(tag, TRACK_PEAK, out)
        readField(tag, ALBUM_PEAK, out)
        readField(tag, R128_TRACK, out)
        readField(tag, R128_ALBUM, out)
        return out
    }

    private fun parseMp4(tag: Tag): MutableMap<String, Float> {
        val out = parseNamed(tag)
        readField(tag, ITUNES + TRACK_GAIN, out, TRACK_GAIN)
        readField(tag, ITUNES + ALBUM_GAIN, out, ALBUM_GAIN)
        readField(tag, ITUNES + TRACK_PEAK, out, TRACK_PEAK)
        readField(tag, ITUNES + ALBUM_PEAK, out, ALBUM_PEAK)
        return out
    }

    private fun parseId3(tag: Tag): Map<String, Float> {
        val out = HashMap<String, Float>()
        // Common: TXXX:REPLAYGAIN_TRACK_GAIN
        for (key in listOf(TRACK_GAIN, ALBUM_GAIN, TRACK_PEAK, ALBUM_PEAK, R128_TRACK, R128_ALBUM)) {
            readField(tag, "TXXX:$key", out, key)
            readField(tag, key, out)
        }
        if (out.isNotEmpty()) return out

        // Fallback: walk TXXX frames and match description text.
        if (!tag.hasField("TXXX")) return out
        try {
            for (field in tag.getFields("TXXX")) {
                val text = field.toString()
                val upper = text.uppercase(Locale.US)
                val key = when {
                    upper.contains(TRACK_GAIN) -> TRACK_GAIN
                    upper.contains(ALBUM_GAIN) -> ALBUM_GAIN
                    upper.contains(TRACK_PEAK) -> TRACK_PEAK
                    upper.contains(ALBUM_PEAK) -> ALBUM_PEAK
                    upper.contains(R128_TRACK) -> R128_TRACK
                    upper.contains(R128_ALBUM) -> R128_ALBUM
                    else -> null
                } ?: continue
                if (out.containsKey(key)) continue
                parseFloat(text)?.let { out[key] = it }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun readField(
        tag: Tag,
        fieldId: String,
        out: MutableMap<String, Float>,
        storeAs: String = fieldId,
    ) {
        if (out.containsKey(storeAs)) return
        try {
            if (!tag.hasField(fieldId)) return
            parseFloat(tag.getFirst(fieldId))?.let { out[storeAs] = it }
        } catch (_: Exception) {
        }
    }

    /** Opus R128 gain is often Q7.8 fixed-point (1/256 dB); plain RG tags are already dB. */
    private fun r128ToDb(raw: Float?): Float? {
        if (raw == null) return null
        return if (kotlin.math.abs(raw) > 64f) raw / 256f else raw
    }

    private fun parseFloat(raw: String?): Float? {
        if (raw.isNullOrBlank()) return null
        // Prefer the value side of "desc; value" TXXX dumps.
        val candidate = raw.substringAfterLast(';').ifBlank { raw }
        val cleaned = candidate.replace(Regex("[^0-9.+-]"), "")
        if (cleaned.isBlank() || cleaned == "-" || cleaned == "+" || cleaned == ".") return null
        return cleaned.toFloatOrNull()
    }
}

/** Prevent positive gain from pushing peaks above full scale. */
internal fun MeasuredLoudness.withClipProtection(maxPeak: Float = 0.99f): MeasuredLoudness {
    if (gainDb <= 0f) return this
    val linear = 10f.pow(gainDb / 20f)
    val projected = linear * peak.coerceAtLeast(0.01f)
    if (projected <= maxPeak) return this
    val adjustment = 20f * kotlin.math.log10(projected / maxPeak)
    return copy(gainDb = (gainDb - adjustment).coerceAtMost(gainDb))
}
