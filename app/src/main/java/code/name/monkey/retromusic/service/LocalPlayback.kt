package code.name.monkey.retromusic.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import androidx.annotation.CallSuper
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import code.name.monkey.appthemehelper.util.VersionUtils
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.extensions.showToast
import code.name.monkey.retromusic.service.playback.Playback
import code.name.monkey.retromusic.util.DiagnosticLog
import code.name.monkey.retromusic.util.PreferenceUtil.isAudioFocusEnabled
import code.name.monkey.retromusic.util.PreferenceUtil.playbackPitch
import code.name.monkey.retromusic.util.PreferenceUtil.playbackSpeed
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

abstract class LocalPlayback(val context: Context) : Playback, MediaPlayer.OnErrorListener,
    MediaPlayer.OnCompletionListener {

    private val sourceGeneration = AtomicInteger()

    private val becomingNoisyReceiverIntentFilter =
        IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)

    private val audioManager: AudioManager? = context.getSystemService()

    private var becomingNoisyReceiverRegistered = false
    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != null
                && intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY
            ) {
                if (PlaybackSchedule.shouldBePlaying()) {
                    DiagnosticLog.i(
                        "Output",
                        "audio output changed during scheduled playback; not pausing"
                    )
                    return
                }
                DiagnosticLog.i("Output", "audio output disconnected; pausing")
                val serviceIntent = Intent(context, MusicService::class.java)
                serviceIntent.action = MusicService.ACTION_PAUSE
                context.startService(serviceIntent)
            }
        }
    }

    private var isPausedByTransientLossOfFocus = false

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (PlaybackSchedule.shouldBePlaying() && focusChange != AudioManager.AUDIOFOCUS_GAIN) {
            DiagnosticLog.i("AudioFocus", "ignored ${focusName(focusChange)} during scheduled playback")
            return@OnAudioFocusChangeListener
        }
        DiagnosticLog.i("AudioFocus", focusName(focusChange))
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (!isPlaying && isPausedByTransientLossOfFocus) {
                    start()
                    callbacks?.onPlayStateChanged()
                    isPausedByTransientLossOfFocus = false
                }
                setVolume(Volume.NORMAL)
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Lost focus for an unbounded amount of time: stop playback and release media playback
                if (!isAudioFocusEnabled) {
                    pause()
                    callbacks?.onPlayStateChanged()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Lost focus for a short time, but we have to stop
                // playback. We don't release the media playback because playback
                // is likely to resume
                val wasPlaying = isPlaying
                pause()
                callbacks?.onPlayStateChanged()
                isPausedByTransientLossOfFocus = wasPlaying
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Lost focus for a short time, but it's ok to keep playing
                // at an attenuated level
                setVolume(Volume.DUCK)
            }
        }
    }

    private val audioFocusRequest: AudioFocusRequestCompat =
        AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN)
            .setOnAudioFocusChangeListener(audioFocusListener)
            .setAudioAttributes(
                AudioAttributesCompat.Builder()
                    .setContentType(AudioAttributesCompat.CONTENT_TYPE_MUSIC).build()
            ).build()

    @CallSuper
    override fun start(): Boolean {
        if (!requestAudioFocus()) {
            context.showToast(R.string.audio_focus_denied)
        }
        registerBecomingNoisyReceiver()
        return true
    }

    @CallSuper
    override fun requestAudioFocus(): Boolean = requestFocus()

    /**
     * Drops prepared/error callbacks from a load that [setDataSourceImpl] or
     * [onError] has already replaced. A stale callback must not call start,
     * seek, or getDuration on the player now being prepared.
     */
    protected fun abandonSourceCallbacks() {
        sourceGeneration.incrementAndGet()
    }

    @CallSuper
    override fun stop() {
        abandonFocus()
        unregisterBecomingNoisyReceiver()
    }

    @CallSuper
    override fun pause(): Boolean {
        unregisterBecomingNoisyReceiver()
        return true
    }

    /**
     * @param player The [MediaPlayer] to use
     * @param path The path of the file, or the http/rtsp URL of the stream you want to play
     * @return True if the <code>player</code> has been prepared and is ready to play, false otherwise
     */
    fun setDataSourceImpl(
        player: MediaPlayer,
        path: String,
        completion: (success: Boolean) -> Unit,
    ) {
        val generation = sourceGeneration.incrementAndGet()
        val delivered = AtomicBoolean(false)
        fun finish(success: Boolean) {
            if (generation != sourceGeneration.get()) return
            if (!delivered.compareAndSet(false, true)) return
            completion(success)
        }
        // Drop the previous listener before reset. reset() while prepareAsync is
        // still running otherwise delivers error -38 (INVALID_OPERATION) and the
        // old listener releases the player this load is about to use.
        detachPlayerCallbacks(player)
        try {
            player.reset()
        } catch (e: Exception) {
            DiagnosticLog.e("Playback", "reset before setDataSource failed", e)
            finish(false)
            return
        }
        try {
            if (path.startsWith("content://")) {
                player.setDataSource(context, path.toUri())
            } else {
                player.setDataSource(path)
            }
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            // PlaybackParams is illegal in the Initialized state (after setDataSource,
            // before prepare). Unity speed/pitch is the default and must not be set
            // here; a device reports that as MediaPlayer error -38. Non-default
            // speed is applied once prepare has finished.
            player.setOnPreparedListener {
                if (generation != sourceGeneration.get()) return@setOnPreparedListener
                player.setOnPreparedListener(null)
                applyPlaybackParams(player)
                finish(true)
            }
            player.setOnCompletionListener { mediaPlayer ->
                if (generation != sourceGeneration.get()) return@setOnCompletionListener
                onCompletion(mediaPlayer)
            }
            player.setOnErrorListener { mediaPlayer, what, extra ->
                if (generation != sourceGeneration.get()) return@setOnErrorListener true
                onError(mediaPlayer, what, extra)
            }
            player.prepareAsync()
        } catch (e: Exception) {
            DiagnosticLog.e("Playback", "setDataSource failed", e)
            finish(false)
            e.printStackTrace()
        }
    }

    private fun detachPlayerCallbacks(player: MediaPlayer) {
        try {
            player.setOnPreparedListener(null)
            player.setOnCompletionListener(null)
            player.setOnErrorListener(null)
        } catch (_: Exception) {
        }
    }

    private fun applyPlaybackParams(player: MediaPlayer) {
        if (!VersionUtils.hasMarshmallow()) return
        val speed = playbackSpeed
        val pitch = playbackPitch
        if (speed == 1f && pitch == 1f) return
        try {
            val wasPlaying = player.isPlaying
            player.playbackParams = PlaybackParams().setSpeed(speed).setPitch(pitch)
            // Some releases start playback when params are applied. Leave the
            // player paused so start() still requests audio focus.
            if (!wasPlaying && player.isPlaying) {
                player.pause()
            }
        } catch (e: Exception) {
            DiagnosticLog.w("Playback", "playback params not applied: ${e.message}")
        }
    }

    private fun unregisterBecomingNoisyReceiver() {
        if (becomingNoisyReceiverRegistered) {
            context.unregisterReceiver(becomingNoisyReceiver)
            becomingNoisyReceiverRegistered = false
        }
    }

    private fun registerBecomingNoisyReceiver() {
        if (!becomingNoisyReceiverRegistered) {
            context.registerReceiver(
                becomingNoisyReceiver,
                becomingNoisyReceiverIntentFilter
            )
            becomingNoisyReceiverRegistered = true
        }
    }

    private fun requestFocus(): Boolean {
        val granted = AudioManagerCompat.requestAudioFocus(
            audioManager!!,
            audioFocusRequest
        ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        DiagnosticLog.i("AudioFocus", if (granted) "request granted" else "request denied")
        return granted
    }

    private fun focusName(focusChange: Int): String {
        return when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> "gain"
            AudioManager.AUDIOFOCUS_LOSS -> "loss"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "loss_transient"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "loss_transient_can_duck"
            else -> focusChange.toString()
        }
    }

    private fun abandonFocus() {
        AudioManagerCompat.abandonAudioFocusRequest(audioManager!!, audioFocusRequest)
    }

    protected var requestedVolume = Volume.NORMAL

    object Volume {
        /**
         * The volume we set the media player to when we lose audio focus, but are
         * allowed to reduce the volume instead of stopping playback.
         */
        const val DUCK = 0.2f

        /** The volume we set the media player when we have audio focus.  */
        const val NORMAL = 1.0f
    }
}