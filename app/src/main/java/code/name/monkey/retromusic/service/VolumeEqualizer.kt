package code.name.monkey.retromusic.service

import android.content.Context
import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.util.PreferenceUtil
import code.name.monkey.retromusic.util.logD
import code.name.monkey.retromusic.util.logE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow

/**
 * Keeps songs near the same loudness for mixed store / ytdlnis libraries.
 *
 * Order of preference:
 * 1. ReplayGain / R128 tags in the file (same source Vinyl, Lotus, rsgain use)
 * 2. Cached on-device measurement for untagged downloads
 * 3. Fresh measurement, then cached
 *
 * Android 9+ applies gain with a limiter so quiet tracks can be boosted safely.
 */
object VolumeEqualizer {
    private const val RAMP_STEPS = 6
    private const val RAMP_STEP_MS = 40L

    var onPlayerVolumeChanged: ((sessionId: Int) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessions = ConcurrentHashMap<Int, SessionEq>()
    private val recentSessions = ArrayDeque<Int>()
    private val inFlight = ConcurrentHashMap<String, Deferred<MeasuredLoudness>>()

    private var appContext: Context? = null
    private var cache: GainCache? = null
    private var job = SupervisorJob()
    private var scope = CoroutineScope(job + Dispatchers.IO)

    @Volatile
    private var running = false

    @Volatile
    private var mode = Mode.UNKNOWN

    private enum class Mode { UNKNOWN, EFFECT, PLAYER_VOLUME }

    fun attach(context: Context) {
        ensureCache(context)
        running = true
    }

    /**
     * Opens the on-disk gain cache without enabling playback leveling.
     * Overnight scanning uses this so songs are ready before store hours.
     */
    fun ensureCache(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (cache == null) cache = GainCache(app)
        if (!job.isActive) {
            job = SupervisorJob()
            scope = CoroutineScope(job + Dispatchers.IO)
        }
    }

    fun shutdown() {
        running = false
        onPlayerVolumeChanged = null
        onMain {
            releaseAll()
        }
        // Keep the cache and IO scope so overnight scanning can continue.
    }

    fun isCached(song: Song): Boolean {
        if (song.id < 0) return true
        val store = cache ?: return false
        return store.get(cacheKey(song)) != null
    }

    fun coverage(songs: List<Song>): Pair<Int, Int> {
        val store = cache ?: return 0 to songs.size
        var cached = 0
        for (song in songs) {
            if (song.id < 0 || store.get(cacheKey(song)) != null) cached++
        }
        return cached to songs.size
    }

    /**
     * Measures [song] into the cache if needed.
     * @return true when a new measurement was written
     */
    suspend fun ensureMeasured(context: Context, song: Song): Boolean {
        if (song.id < 0) return false
        ensureCache(context)
        val key = cacheKey(song)
        if (cache?.get(key) != null) return false
        try {
            startMeasure(context, song, key).await()
        } catch (_: CancellationException) {
            return false
        }
        return cache?.get(key) != null
    }

    fun disable() {
        onMain {
            releaseAll()
            onPlayerVolumeChanged?.invoke(0)
        }
    }

    fun releaseSessionEffects() {
        onMain { releaseAll() }
    }

    /**
     * @param keepOtherSessions true while two players overlap, as in crossfade
     */
    fun bind(sessionId: Int, song: Song, keepOtherSessions: Boolean) {
        if (!running || sessionId == 0 || song.id < 0) return
        if (!PreferenceUtil.volumeEqualization) return
        val context = appContext ?: return
        val key = cacheKey(song)
        cache?.get(key)?.let { cached ->
            onMain {
                retain(sessionId, keepOtherSessions)
                apply(sessionId, key, cached, song.title, animate = false)
            }
            return
        }
        if (LooperMatchesMain()) {
            if (sessions[sessionId]?.songKey == key) return
            retain(sessionId, keepOtherSessions)
            replaceWithPending(sessionId, key)
            awaitMeasure(context, sessionId, song, key)
        } else {
            mainHandler.post { bind(sessionId, song, keepOtherSessions) }
        }
    }

    fun prefetch(song: Song) {
        if (!running || !PreferenceUtil.volumeEqualization || song.id < 0) return
        val context = appContext ?: return
        val key = cacheKey(song)
        if (cache?.get(key) != null || inFlight.containsKey(key)) return
        startMeasure(context, song, key)
    }

    fun scaleVolume(sessionId: Int, volume: Float): Float {
        if (!running) return volume
        val factor = sessions[sessionId]?.volumeFactor ?: 1f
        if (factor == 1f) return volume
        return (volume * factor).coerceIn(0f, 1f)
    }

    private fun awaitMeasure(context: Context, sessionId: Int, song: Song, key: String) {
        val deferred = startMeasure(context, song, key)
        scope.launch {
            val measured = try {
                deferred.await()
            } catch (_: CancellationException) {
                return@launch
            }
            onMain {
                if (sessions[sessionId]?.songKey != key) return@onMain
                apply(sessionId, key, measured, song.title, animate = true)
            }
        }
    }

    private fun startMeasure(context: Context, song: Song, key: String): Deferred<MeasuredLoudness> {
        inFlight[key]?.let { return it }
        val slot = AtomicReference<Deferred<MeasuredLoudness>>()
        val deferred = scope.async(start = CoroutineStart.LAZY) {
            try {
                val measured = resolveLoudness(context, song)
                cache?.put(key, measured)
                measured
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logE(e)
                cache?.put(key, MeasuredLoudness.UNITY)
                MeasuredLoudness.UNITY
            } finally {
                slot.get()?.let { inFlight.remove(key, it) }
            }
        }
        slot.set(deferred)
        val existing = inFlight.putIfAbsent(key, deferred)
        if (existing != null) {
            deferred.cancel()
            return existing
        }
        deferred.start()
        return deferred
    }

    private fun replaceWithPending(sessionId: Int, key: String) {
        val previous = sessions[sessionId]
        previous?.rampJob?.cancel()
        releaseEffect(previous?.effect)
        val factorChanged = previous != null && previous.volumeFactor != 1f
        sessions[sessionId] = SessionEq(songKey = key, pending = true)
        if (factorChanged) onPlayerVolumeChanged?.invoke(sessionId)
    }

    private fun apply(
        sessionId: Int,
        key: String,
        measured: MeasuredLoudness,
        title: String,
        animate: Boolean,
    ) {
        val session = sessions[sessionId] ?: SessionEq(songKey = key, pending = false)
        session.rampJob?.cancel()
        session.songKey = key
        session.pending = false
        session.peak = measured.peak
        sessions[sessionId] = session
        logD("level $title: ${measured.gainDb} dB")

        val target = measured.gainDb
        if (abs(target) < 0.5f) {
            releaseEffect(session.effect)
            session.effect = null
            session.gainDb = 0f
            updateFactor(sessionId, session, 1f)
            return
        }
        if (!animate || abs(session.gainDb - target) < 0.5f) {
            push(sessionId, session, target)
            return
        }
        val from = session.gainDb
        session.rampJob = scope.launch {
            for (step in 1..RAMP_STEPS) {
                val gain = from + (target - from) * (step.toFloat() / RAMP_STEPS)
                withContext(Dispatchers.Main) {
                    val current = sessions[sessionId] ?: return@withContext
                    if (current.songKey != key) return@withContext
                    push(sessionId, current, gain)
                }
                delay(RAMP_STEP_MS)
            }
        }
    }

    private fun push(sessionId: Int, session: SessionEq, gainDb: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && tryEffect(sessionId, session, gainDb)) {
            session.gainDb = gainDb
            updateFactor(sessionId, session, 1f)
            return
        }
        mode = Mode.PLAYER_VOLUME
        val (factor, millibels) = playerFallback(gainDb, session.peak)
        tryEnhancer(session, sessionId, millibels)
        session.gainDb = gainDb
        updateFactor(sessionId, session, factor)
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun tryEffect(sessionId: Int, session: SessionEq, gainDb: Float): Boolean {
        if (mode == Mode.PLAYER_VOLUME) return false
        val existing = session.effect as? DynamicsProcessing
        if (existing != null) {
            try {
                DynamicsGain.update(existing, gainDb)
                mode = Mode.EFFECT
                return true
            } catch (e: Exception) {
                releaseEffect(existing)
                session.effect = null
            }
        } else if (session.effect != null) {
            releaseEffect(session.effect)
            session.effect = null
        }
        val created = DynamicsGain.create(sessionId, gainDb)
        if (created == null) {
            mode = Mode.PLAYER_VOLUME
            logE("DynamicsProcessing unavailable; loud tracks can still be turned down")
            return false
        }
        mode = Mode.EFFECT
        session.effect = created
        return true
    }

    private fun tryEnhancer(session: SessionEq, sessionId: Int, millibels: Int) {
        val existing = session.effect as? LoudnessEnhancer
        try {
            if (millibels <= 0) {
                existing?.enabled = false
                return
            }
            if (existing != null) {
                existing.setTargetGain(millibels)
                existing.enabled = true
                return
            }
            val created = LoudnessEnhancer(sessionId)
            created.setTargetGain(millibels)
            created.enabled = true
            session.effect = created
        } catch (e: Exception) {
            logE("LoudnessEnhancer: ${e.message}")
        }
    }

    private fun playerFallback(gainDb: Float, peak: Float): Pair<Float, Int> {
        val linear = 10f.pow(gainDb / 20f)
        val safe = min(linear, 0.98f / peak.coerceAtLeast(0.01f))
        return if (safe >= 1f) {
            val db = 20f * log10(safe)
            1f to (db * 100f).toInt().coerceIn(0, 1000)
        } else {
            safe.coerceIn(0.05f, 1f) to 0
        }
    }

    private fun updateFactor(sessionId: Int, session: SessionEq, factor: Float) {
        if (session.volumeFactor == factor) return
        session.volumeFactor = factor
        onPlayerVolumeChanged?.invoke(sessionId)
    }

    private fun retain(sessionId: Int, keepOtherSessions: Boolean) {
        recentSessions.remove(sessionId)
        recentSessions.addLast(sessionId)
        val keep = if (keepOtherSessions) 2 else 1
        while (recentSessions.size > keep) {
            val drop = recentSessions.removeFirst()
            if (drop != sessionId) clearSession(drop)
        }
    }

    private fun clearSession(sessionId: Int) {
        val session = sessions.remove(sessionId) ?: return
        session.rampJob?.cancel()
        releaseEffect(session.effect)
    }

    private fun releaseAll() {
        recentSessions.clear()
        val ids = sessions.keys.toList()
        ids.forEach { clearSession(it) }
    }

    private fun releaseEffect(effect: AudioEffect?) {
        if (effect == null) return
        try {
            effect.enabled = false
        } catch (_: Exception) {
        }
        try {
            effect.release()
        } catch (_: Exception) {
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun LooperMatchesMain(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    /**
     * Prefer ReplayGain tags; only decode audio when the file is untagged.
     */
    private suspend fun resolveLoudness(context: Context, song: Song): MeasuredLoudness {
        ReplayGainTagReader.read(song)?.toMeasured()?.let { tagged ->
            logD("ReplayGain ${song.title}: ${tagged.gainDb} dB")
            return tagged
        }
        return LoudnessAnalyzer.measure(context, song) ?: MeasuredLoudness.UNITY
    }

    private fun cacheKey(song: Song): String {
        val length = try {
            val file = File(song.data)
            if (file.exists()) file.length() else 0L
        } catch (_: Exception) {
            0L
        }
        // v2: ReplayGain-first + -18 dB measurement target
        return "v2:${song.id}:${song.dateModified}:${song.duration}:$length"
    }

    private class SessionEq(
        var songKey: String,
        var pending: Boolean,
        var gainDb: Float = 0f,
        var peak: Float = 1f,
        var effect: AudioEffect? = null,
        @Volatile var volumeFactor: Float = 1f,
        var rampJob: Job? = null,
    )
}

@RequiresApi(Build.VERSION_CODES.P)
private object DynamicsGain {
    fun create(sessionId: Int, gainDb: Float): DynamicsProcessing? {
        for (channels in intArrayOf(2, 1)) {
            try {
                return build(sessionId, gainDb, channels)
            } catch (e: Exception) {
                logE("DynamicsProcessing($channels): ${e.message}")
            }
        }
        return null
    }

    fun update(effect: DynamicsProcessing, gainDb: Float) {
        effect.setInputGainAllChannelsTo(gainDb)
    }

    private fun build(sessionId: Int, gainDb: Float, channelCount: Int): DynamicsProcessing {
        val builder = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_TIME_RESOLUTION,
            channelCount,
            false,
            0,
            false,
            0,
            false,
            0,
            true
        )
        builder.setPreferredFrameDuration(10f)
        val config = builder.build()
        config.setInputGainAllChannelsTo(gainDb)
        for (channel in 0 until channelCount) {
            val limiter = config.getLimiterByChannelIndex(channel)
            limiter.setEnabled(true)
            limiter.setAttackTime(5f)
            limiter.setReleaseTime(80f)
            limiter.setRatio(10f)
            limiter.setThreshold(-1.5f)
            limiter.setPostGain(0f)
            config.setLimiterByChannelIndex(channel, limiter)
        }
        val effect = DynamicsProcessing(0, sessionId, config)
        effect.enabled = true
        return effect
    }
}

private class GainCache(context: Context) {
    private val file = File(context.filesDir, "volume_eq_cache_v2.txt")
    private val map = HashMap<String, MeasuredLoudness>()
    private val lock = Any()
    private var loaded = false

    fun get(key: String): MeasuredLoudness? {
        synchronized(lock) {
            ensureLoaded()
            return map[key]
        }
    }

    fun put(key: String, value: MeasuredLoudness) {
        synchronized(lock) {
            ensureLoaded()
            if (map[key] == value) return
            map[key] = value
            persist()
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!file.exists()) return
        file.forEachLine { line ->
            val parts = line.split('\t')
            if (parts.size != 3) return@forEachLine
            val gain = parts[1].toFloatOrNull() ?: return@forEachLine
            val peak = parts[2].toFloatOrNull() ?: return@forEachLine
            map[parts[0]] = MeasuredLoudness(gain, peak)
        }
    }

    private fun persist() {
        val text = buildString {
            map.forEach { (key, value) ->
                append(key)
                append('\t')
                append(value.gainDb)
                append('\t')
                append(value.peak)
                append('\n')
            }
        }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (file.exists() && !file.delete()) {
            file.writeText(text)
            tmp.delete()
            return
        }
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
    }
}
