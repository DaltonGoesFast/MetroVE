/*
 * Copyright (c) 2019 Hemanth Savarala.
 *
 * Licensed under the GNU General Public License v3
 *
 * This is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by
 *  the Free Software Foundation either version 3 of the License, or (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 */
package code.name.monkey.retromusic.service

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.bluetooth.BluetoothDevice
import android.content.*
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Drawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.*
import android.os.Build.VERSION
import android.os.Build.VERSION_CODES
import android.os.PowerManager.WakeLock
import android.provider.MediaStore
import kotlin.math.roundToInt
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.content.getSystemService
import androidx.core.os.BundleCompat
import androidx.media.MediaBrowserServiceCompat
import androidx.preference.PreferenceManager
import code.name.monkey.appthemehelper.util.VersionUtils
import code.name.monkey.retromusic.*
import code.name.monkey.retromusic.appwidgets.*
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.activities.LockScreenActivity
import code.name.monkey.retromusic.appwidgets.*
import code.name.monkey.retromusic.auto.AutoMediaIDHelper
import code.name.monkey.retromusic.auto.AutoMusicProvider
import code.name.monkey.retromusic.extensions.showToast
import code.name.monkey.retromusic.extensions.toMediaSessionQueue
import code.name.monkey.retromusic.extensions.uri
import code.name.monkey.retromusic.glide.BlurTransformation
import code.name.monkey.retromusic.glide.RetroGlideExtension.getSongModel
import code.name.monkey.retromusic.glide.RetroGlideExtension.songCoverOptions
import code.name.monkey.retromusic.helper.ShuffleHelper.makeShuffleList
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.model.Song.Companion.emptySong
import code.name.monkey.retromusic.model.smartplaylist.AbsSmartPlaylist
import code.name.monkey.retromusic.providers.HistoryStore
import code.name.monkey.retromusic.providers.MusicPlaybackQueueStore
import code.name.monkey.retromusic.providers.SongPlayCountStore
import code.name.monkey.retromusic.repository.RealSongRepository
import code.name.monkey.retromusic.service.notification.PlayingNotification
import code.name.monkey.retromusic.service.notification.PlayingNotificationClassic
import code.name.monkey.retromusic.service.notification.PlayingNotificationImpl24
import code.name.monkey.retromusic.service.playback.Playback
import code.name.monkey.retromusic.service.playback.Playback.PlaybackCallbacks
import code.name.monkey.retromusic.util.DiagnosticLog
import code.name.monkey.retromusic.util.MusicUtil
import code.name.monkey.retromusic.util.MusicUtil.toggleFavorite
import code.name.monkey.retromusic.util.PackageValidator
import code.name.monkey.retromusic.util.PreferenceUtil.crossFadeDuration
import code.name.monkey.retromusic.util.PreferenceUtil.isAlbumArtOnLockScreen
import code.name.monkey.retromusic.util.PreferenceUtil.isBluetoothSpeaker
import code.name.monkey.retromusic.util.PreferenceUtil.isBlurredAlbumArt
import code.name.monkey.retromusic.util.PreferenceUtil.isClassicNotification
import code.name.monkey.retromusic.util.PreferenceUtil.isHeadsetPlugged
import code.name.monkey.retromusic.util.PreferenceUtil.isLockScreen
import code.name.monkey.retromusic.util.PreferenceUtil.isPauseOnZeroVolume
import code.name.monkey.retromusic.util.PreferenceUtil.playbackPitch
import code.name.monkey.retromusic.util.PreferenceUtil.playbackSchedule
import code.name.monkey.retromusic.util.PreferenceUtil.playbackScheduleResume
import code.name.monkey.retromusic.util.PreferenceUtil.playbackScheduleVolumePercent
import code.name.monkey.retromusic.util.PreferenceUtil.volumeEqualization
import code.name.monkey.retromusic.util.PreferenceUtil.playbackSpeed
import code.name.monkey.retromusic.util.logE
import code.name.monkey.retromusic.util.PreferenceUtil.registerOnSharedPreferenceChangedListener
import code.name.monkey.retromusic.util.PreferenceUtil.unregisterOnSharedPreferenceChangedListener
import code.name.monkey.retromusic.volume.AudioVolumeObserver
import code.name.monkey.retromusic.volume.OnAudioVolumeChangedListener
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.target.Target
import com.bumptech.glide.request.transition.Transition
import kotlinx.coroutines.*
import kotlinx.coroutines.Dispatchers.Default
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import org.koin.java.KoinJavaComponent.get
import java.util.*
import java.util.concurrent.atomic.AtomicInteger


/**
 * @author Karim Abou Zeid (kabouzeid), Andrew Neal. Modified by Prathamesh More
 */
class MusicService : MediaBrowserServiceCompat(),
    OnSharedPreferenceChangeListener, PlaybackCallbacks, OnAudioVolumeChangedListener {
    private val musicBind: IBinder = MusicBinder()

    @JvmField
    var nextPosition = -1

    @JvmField
    var pendingQuit = false

    private lateinit var playbackManager: PlaybackManager

    val playback: Playback? get() = playbackManager.playback

    private var mPackageValidator: PackageValidator? = null
    private val mMusicProvider = get<AutoMusicProvider>(AutoMusicProvider::class.java)
    private lateinit var storage: PersistentStorage
    private var trackEndedByCrossfade = false
    private val serviceScope = CoroutineScope(Job() + Main)

    @JvmField
    var position = -1
    private val appWidgetBig = AppWidgetBig.instance
    private val appWidgetCard = AppWidgetCard.instance
    private val appWidgetClassic = AppWidgetClassic.instance
    private val appWidgetSmall = AppWidgetSmall.instance
    private val appWidgetText = AppWidgetText.instance
    private val appWidgetMd3 = AppWidgetMD3.instance
    private val appWidgetCircle = AppWidgetCircle.instance
    private val widgetIntentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val command = intent.getStringExtra(EXTRA_APP_WIDGET_NAME)
            val ids = intent.getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS)
            if (command != null) {
                when (command) {
                    AppWidgetClassic.NAME -> {
                        appWidgetClassic.performUpdate(this@MusicService, ids)
                    }

                    AppWidgetSmall.NAME -> {
                        appWidgetSmall.performUpdate(this@MusicService, ids)
                    }

                    AppWidgetBig.NAME -> {
                        appWidgetBig.performUpdate(this@MusicService, ids)
                    }

                    AppWidgetCard.NAME -> {
                        appWidgetCard.performUpdate(this@MusicService, ids)
                    }

                    AppWidgetText.NAME -> {
                        appWidgetText.performUpdate(this@MusicService, ids)
                    }

                    AppWidgetMD3.NAME -> {
                        appWidgetMd3.performUpdate(this@MusicService, ids)
                    }

                    AppWidgetCircle.NAME -> {
                        appWidgetCircle.performUpdate(this@MusicService, ids)
                    }
                }
            }
        }
    }

    private val bluetoothConnectedIntentFilter = IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED)
    private var bluetoothConnectedRegistered = false
    private val headsetReceiverIntentFilter = IntentFilter(Intent.ACTION_HEADSET_PLUG)
    private var headsetReceiverRegistered = false
    private var mediaSession: MediaSessionCompat? = null
    private lateinit var mediaStoreObserver: ContentObserver
    private var musicPlayerHandlerThread: HandlerThread? = null
    private var notHandledMetaChangedForCurrentTrack = false
    private var originalPlayingQueue = ArrayList<Song>()

    @JvmField
    var playingQueue = ArrayList<Song>()

    private var playerHandler: Handler? = null

    private var playingNotification: PlayingNotification? = null

    private val updateFavoriteReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            isCurrentFavorite { isFavorite ->
                if (!isForeground) {
                    playingNotification?.updateMetadata(currentSong) {
                        playingNotification?.setPlaying(isPlaying)
                        playingNotification?.updateFavorite(isFavorite)
                        startForegroundOrNotify()
                    }
                } else {
                    playingNotification?.updateFavorite(isFavorite)
                    startForegroundOrNotify()
                }

                appWidgetCircle.notifyChange(this@MusicService, FAVORITE_STATE_CHANGED)
            }
        }
    }

    private val lockScreenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (isLockScreen && isPlaying) {
                val lockIntent = Intent(context, LockScreenActivity::class.java)
                lockIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                startActivity(lockIntent)
            }
        }
    }

    private var queuesRestored = false
    private var scheduleSkips = 0
    private val prepareGeneration = AtomicInteger()
    private val playRequest = AtomicInteger()
    private val scheduleSessionToken = AtomicInteger()
    @Volatile private var prepareInFlight = false
    @Volatile private var playWhenReady = false
    @Volatile private var scheduledStartPending = false
    @Volatile private var scheduleRecovering = false
    private var scheduleStartRetries = 0
    private var schedulePauseReceiverRegistered = false
    private var pausedByUnplug = false
    private var enforcingScheduleVolume = false
    private var stallSampleProgress = -1
    private var stallUnchangedCount = 0
    private val stallHandler = Handler(Looper.getMainLooper())
    private val scheduleRetryRunnable = Runnable {
        scheduleRecovering = false
        if (!scheduledStartPending || !PlaybackSchedule.shouldBePlaying()) return@Runnable
        if (playingQueue.isEmpty()) return@Runnable
        attemptScheduledPlayback("retry $scheduleStartRetries", reloadTrack = true)
    }
    private val stallCheckRunnable = object : Runnable {
        override fun run() {
            if (!PlaybackSchedule.shouldBePlaying() || !isPlaying) {
                return
            }
            val progress = songProgressMillis
            if (progress == stallSampleProgress) {
                stallUnchangedCount++
                if (stallUnchangedCount >= STALL_TICKS_BEFORE_SKIP) {
                    handleStalledTrack()
                    return
                }
            } else {
                stallSampleProgress = progress
                stallUnchangedCount = 0
            }
            stallHandler.postDelayed(this, STALL_SAMPLE_MS)
        }
    }

    private val schedulePauseReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action == ACTION_SCHEDULE_PAUSE && !PlaybackSchedule.shouldBePlaying()) {
                pausedByUnplug = false
                stopStallWatchdog()
                PlaybackSchedule.recordStop()
                pause(clearScheduleResume = true)
            }
        }
    }

    var repeatMode = 0
        private set(value) {
            when (value) {
                REPEAT_MODE_NONE, REPEAT_MODE_ALL, REPEAT_MODE_THIS -> {
                    field = value
                    PreferenceManager.getDefaultSharedPreferences(this).edit {
                        putInt(SAVED_REPEAT_MODE, value)
                    }
                    prepareNext()
                    handleAndSendChangeInternal(REPEAT_MODE_CHANGED)
                }
            }
        }

    @JvmField
    var shuffleMode = 0
    private val songPlayCountHelper = SongPlayCountHelper()

    private val bluetoothReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action
            if (action != null) {
                if (BluetoothDevice.ACTION_ACL_CONNECTED == action && isBluetoothSpeaker) {
                    @Suppress("Deprecation")
                    if (getSystemService<AudioManager>()!!.isBluetoothA2dpOn) {
                        DiagnosticLog.i("Output", "bluetooth audio connected; resuming playback")
                        play()
                    }
                }
            }
        }
    }

    private var receivedHeadsetConnected = false
    private val headsetReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (Intent.ACTION_HEADSET_PLUG != intent.action) return
            when (intent.getIntExtra("state", -1)) {
                0 -> {
                    if (PlaybackSchedule.shouldBePlaying()) {
                        if (PlaybackSchedule.requireJack) {
                            DiagnosticLog.i(
                                "Output",
                                "headphone jack unplugged; playback paused; resume blocked until the jack is connected"
                            )
                            pausedByUnplug = true
                            pause(clearScheduleResume = false)
                            PlaybackSchedule.recordProblem(PlaybackSchedule.PROBLEM_WAITING_JACK)
                        } else {
                            DiagnosticLog.i(
                                "Output",
                                "headphone jack unplugged during scheduled playback; still playing"
                            )
                        }
                    } else {
                        DiagnosticLog.i("Output", "headphone jack unplugged; playback paused")
                        pause()
                    }
                }
                1 -> {
                    DiagnosticLog.i("Output", "headphone jack connected")
                    if (PlaybackSchedule.shouldBePlaying() &&
                        PlaybackSchedule.requireJack &&
                        pausedByUnplug
                    ) {
                        pausedByUnplug = false
                        applyScheduleVolume()
                        PlaybackSchedule.recordStart()
                        if (currentSong != emptySong) {
                            DiagnosticLog.i("Schedule", "session resumed (jack reconnected)")
                            play()
                        } else {
                            receivedHeadsetConnected = true
                            serviceScope.launch {
                                beginScheduledPlayback(reason = "jack reconnected")
                            }
                        }
                    } else if (!PlaybackSchedule.shouldBePlaying() && isHeadsetPlugged) {
                        // Check whether the current song is empty which means the playing queue hasn't restored yet
                        if (currentSong != emptySong) {
                            play()
                        } else {
                            receivedHeadsetConnected = true
                        }
                    }
                }
            }
        }
    }
    private var throttledSeekHandler: ThrottledSeekHandler? = null
    private var uiThreadHandler: Handler? = null
    private var wakeLock: WakeLock? = null
    private var notificationManager: NotificationManager? = null
    private var isForeground = false
    override fun onCreate() {
        super.onCreate()
        val powerManager = getSystemService<PowerManager>()
        if (powerManager != null) {
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, javaClass.name)
        }
        wakeLock?.setReferenceCounted(false)
        musicPlayerHandlerThread = HandlerThread("PlaybackHandler")
        musicPlayerHandlerThread?.start()
        playerHandler = Handler(musicPlayerHandlerThread!!.looper)

        playbackManager = PlaybackManager(this)
        playbackManager.setCallbacks(this)
        setupMediaSession()

        uiThreadHandler = Handler(Looper.getMainLooper())
        ContextCompat.registerReceiver(this, widgetIntentReceiver, IntentFilter(APP_WIDGET_UPDATE), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(this, updateFavoriteReceiver, IntentFilter(FAVORITE_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        registerReceiver(lockScreenReceiver, IntentFilter(Intent.ACTION_SCREEN_ON))
        sessionToken = mediaSession?.sessionToken
        notificationManager = getSystemService()
        initNotification()
        mediaStoreObserver = MediaStoreObserver(this, playerHandler!!)
        throttledSeekHandler = ThrottledSeekHandler(this, Handler(mainLooper))
        contentResolver.registerContentObserver(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            true,
            mediaStoreObserver
        )
        contentResolver.registerContentObserver(
            MediaStore.Audio.Media.INTERNAL_CONTENT_URI,
            true,
            mediaStoreObserver
        )
        val audioVolumeObserver = AudioVolumeObserver(this)
        audioVolumeObserver.register(AudioManager.STREAM_MUSIC, this)
        registerOnSharedPreferenceChangedListener(this)
        restoreState()
        sendBroadcast(Intent("$RETRO_MUSIC_PACKAGE_NAME.RETRO_MUSIC_SERVICE_CREATED"))
        registerHeadsetEvents()
        registerBluetoothConnected()
        ContextCompat.registerReceiver(
            this,
            schedulePauseReceiver,
            IntentFilter(ACTION_SCHEDULE_PAUSE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        schedulePauseReceiverRegistered = true
        mPackageValidator = PackageValidator(this, R.xml.allowed_media_browser_callers)
        mMusicProvider.setMusicService(this)
        storage = PersistentStorage.getInstance(this)
        DiagnosticLog.i(
            "Service",
            "started (scheduleResume=$playbackScheduleResume, windowOpen=${PlaybackSchedule.shouldBePlaying()})"
        )
    }

    override fun onDestroy() {
        DiagnosticLog.i("Service", "stopped")
        unregisterReceiver(widgetIntentReceiver)
        unregisterReceiver(updateFavoriteReceiver)
        unregisterReceiver(lockScreenReceiver)
        if (schedulePauseReceiverRegistered) {
            unregisterReceiver(schedulePauseReceiver)
            schedulePauseReceiverRegistered = false
        }
        if (headsetReceiverRegistered) {
            unregisterReceiver(headsetReceiver)
            headsetReceiverRegistered = false
        }
        if (bluetoothConnectedRegistered) {
            unregisterReceiver(bluetoothReceiver)
            bluetoothConnectedRegistered = false
        }
        stopStallWatchdog()
        stallHandler.removeCallbacks(scheduleRetryRunnable)
        mediaSession?.isActive = false
        quit()
        releaseResources()
        serviceScope.cancel()
        contentResolver.unregisterContentObserver(mediaStoreObserver)
        unregisterOnSharedPreferenceChangedListener(this)
        wakeLock?.release()
        sendBroadcast(Intent("$RETRO_MUSIC_PACKAGE_NAME.RETRO_MUSIC_SERVICE_DESTROYED"))
    }

    private fun acquireWakeLock() {
        wakeLock?.acquire(30000)
    }

    private var pausedByZeroVolume = false
    override fun onAudioVolumeChanged(currentVolume: Int, maxVolume: Int) {
        if (enforcingScheduleVolume) return
        if (PlaybackSchedule.shouldBePlaying()) {
            applyScheduleVolume()
            return
        }
        if (isPauseOnZeroVolume) {
            if (isPlaying && currentVolume < 1) {
                pause()
                pausedByZeroVolume = true
            } else if (pausedByZeroVolume && currentVolume >= 1) {
                play()
                pausedByZeroVolume = false
            }
        }
    }

    fun addSong(position: Int, song: Song) {
        playingQueue.add(position, song)
        originalPlayingQueue.add(position, song)
        notifyChange(QUEUE_CHANGED)
    }

    fun addSong(song: Song) {
        playingQueue.add(song)
        originalPlayingQueue.add(song)
        notifyChange(QUEUE_CHANGED)
    }

    fun addSongs(position: Int, songs: List<Song>?) {
        playingQueue.addAll(position, songs!!)
        originalPlayingQueue.addAll(position, songs)
        notifyChange(QUEUE_CHANGED)
    }

    fun addSongs(songs: List<Song>?) {
        playingQueue.addAll(songs!!)
        originalPlayingQueue.addAll(songs)
        notifyChange(QUEUE_CHANGED)
    }

    fun back(force: Boolean) {
        if (songProgressMillis > 2000) {
            seek(0)
        } else {
            playPreviousSong(force)
        }
    }

    fun clearQueue() {
        DiagnosticLog.i("Queue", "cleared ${playingQueue.size} songs")
        playingQueue.clear()
        originalPlayingQueue.clear()
        setPosition(-1)
        notifyChange(QUEUE_CHANGED)
    }

    fun cycleRepeatMode() {
        repeatMode = when (repeatMode) {
            REPEAT_MODE_NONE -> REPEAT_MODE_ALL
            REPEAT_MODE_ALL -> REPEAT_MODE_THIS
            else -> REPEAT_MODE_NONE
        }
    }

    val audioSessionId: Int
        get() = playbackManager.audioSessionId

    val currentSong: Song
        get() = getSongAt(getPosition())

    val nextSong: Song?
        get() = if (isLastTrack && repeatMode == REPEAT_MODE_NONE) {
            null
        } else {
            getSongAt(getNextPosition(false))
        }

    private fun getNextPosition(force: Boolean): Int {
        var position = getPosition() + 1
        when (repeatMode) {
            REPEAT_MODE_ALL -> if (isLastTrack) {
                position = 0
            }

            REPEAT_MODE_THIS -> if (force) {
                if (isLastTrack) {
                    position = 0
                }
            } else {
                position -= 1
            }

            REPEAT_MODE_NONE -> if (isLastTrack) {
                position -= 1
            }

            else -> if (isLastTrack) {
                position -= 1
            }
        }
        return position
    }

    private fun getPosition(): Int {
        return position
    }

    private fun setPosition(position: Int) {
        openTrackAndPrepareNextAt(position) { success ->
            if (success) {
                notifyChange(PLAY_STATE_CHANGED)
            }
        }
    }

    private fun getPreviousPosition(force: Boolean): Int {
        var newPosition = getPosition() - 1
        when (repeatMode) {
            REPEAT_MODE_ALL -> if (newPosition < 0) {
                newPosition = playingQueue.size - 1
            }

            REPEAT_MODE_THIS -> if (force) {
                if (newPosition < 0) {
                    newPosition = playingQueue.size - 1
                }
            } else {
                newPosition = getPosition()
            }

            REPEAT_MODE_NONE -> if (newPosition < 0) {
                newPosition = 0
            }

            else -> if (newPosition < 0) {
                newPosition = 0
            }
        }
        return newPosition
    }

    fun getQueueDurationMillis(position: Int): Long {
        var duration: Long = 0
        for (i in position + 1 until playingQueue.size) {
            duration += playingQueue[i].duration
        }
        return duration
    }

    private fun getShuffleMode(): Int {
        return shuffleMode
    }

    fun setShuffleMode(shuffleMode: Int) {
        PreferenceManager.getDefaultSharedPreferences(this).edit {
            putInt(SAVED_SHUFFLE_MODE, shuffleMode)
        }
        when (shuffleMode) {
            SHUFFLE_MODE_SHUFFLE -> {
                this.shuffleMode = shuffleMode
                makeShuffleList(playingQueue, getPosition())
                position = 0
            }

            SHUFFLE_MODE_NONE -> {
                this.shuffleMode = shuffleMode
                val currentSongId = Objects.requireNonNull(currentSong).id
                playingQueue = ArrayList(originalPlayingQueue)
                var newPosition = 0
                for (song in playingQueue) {
                    if (song.id == currentSongId) {
                        newPosition = playingQueue.indexOf(song)
                    }
                }
                position = newPosition
            }
        }
        handleAndSendChangeInternal(SHUFFLE_MODE_CHANGED)
        notifyChange(QUEUE_CHANGED)
    }

    private fun getSongAt(position: Int): Song {
        return if ((position >= 0) && (position < playingQueue.size)) {
            playingQueue[position]
        } else {
            emptySong
        }
    }

    val songDurationMillis: Int
        get() = playbackManager.songDurationMillis

    val songProgressMillis: Int
        get() = playbackManager.songProgressMillis

    fun handleAndSendChangeInternal(what: String) {
        handleChangeInternal(what)
        sendChangeInternal(what)
    }

    private fun initNotification() {
        playingNotification = if (VERSION.SDK_INT >= VERSION_CODES.N
            && !isClassicNotification
        ) {
            PlayingNotificationImpl24.from(this, notificationManager!!, mediaSession!!)
        } else {
            PlayingNotificationClassic.from(this, notificationManager!!)
        }
    }

    private val isLastTrack: Boolean
        get() = getPosition() == playingQueue.size - 1

    val isPlaying: Boolean
        get() = playbackManager.isPlaying

    fun moveSong(from: Int, to: Int) {
        if (from == to) {
            return
        }
        val currentPosition = getPosition()
        val songToMove = playingQueue.removeAt(from)
        playingQueue.add(to, songToMove)
        if (getShuffleMode() == SHUFFLE_MODE_NONE) {
            val tmpSong = originalPlayingQueue.removeAt(from)
            originalPlayingQueue.add(to, tmpSong)
        }
        when {
            currentPosition in to until from -> {
                position = currentPosition + 1
            }

            currentPosition in (from + 1)..to -> {
                position = currentPosition - 1
            }

            from == currentPosition -> {
                position = to
            }
        }
        notifyChange(QUEUE_CHANGED)
    }

    private fun notifyChange(what: String) {
        handleAndSendChangeInternal(what)
        sendPublicIntent(what)
    }

    override fun onBind(intent: Intent): IBinder {
        // For Android auto, need to call super, or onGetRoot won't be called.
        return if ("android.media.browse.MediaBrowserService" == intent.action) {
            super.onBind(intent)!!
        } else musicBind
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?,
    ): BrowserRoot {


        // Check origin to ensure we're not allowing any arbitrary app to browse app contents
        return if (!mPackageValidator!!.isKnownCaller(clientPackageName, clientUid)) {
            // Request from an untrusted package: return an empty browser root
            BrowserRoot(AutoMediaIDHelper.MEDIA_ID_EMPTY_ROOT, null)
        } else {
            /**
             * By default return the browsable root. Treat the EXTRA_RECENT flag as a special case
             * and return the recent root instead.
             */
            val isRecentRequest = rootHints?.getBoolean(BrowserRoot.EXTRA_RECENT) ?: false
            val browserRootPath =
                if (isRecentRequest) AutoMediaIDHelper.RECENT_ROOT else AutoMediaIDHelper.MEDIA_ID_ROOT
            BrowserRoot(browserRootPath, null)
        }
    }

    override fun onLoadChildren(
        parentId: String,
        result: Result<List<MediaBrowserCompat.MediaItem>>,
    ) {
        if (parentId == AutoMediaIDHelper.RECENT_ROOT) {
            result.sendResult(listOf(storage.recentSong()))
        } else {
            result.sendResult(mMusicProvider.getChildren(parentId, resources))
        }
    }

    override fun onSharedPreferenceChanged(
        sharedPreferences: SharedPreferences, key: String,
    ) {
        when (key) {
            PLAYBACK_SPEED, PLAYBACK_PITCH -> {
                updateMediaSessionPlaybackState()
                playbackManager.setPlaybackSpeedPitch(playbackSpeed, playbackPitch)
            }

            VOLUME_EQUALIZATION, VOLUME_EQ_OVERNIGHT_SCAN -> {
                VolumeEqScanScheduler.update(this)
                if (key == VOLUME_EQUALIZATION) {
                    if (volumeEqualization) {
                        playbackManager.bindVolumeEqualizer(currentSong)
                        if (playingQueue.isNotEmpty()) {
                            VolumeEqualizer.prefetch(getSongAt(getNextPosition(false)))
                        }
                    } else {
                        VolumeEqualizer.disable()
                    }
                }
            }

            CROSS_FADE_DURATION -> {
                val progress = songProgressMillis
                val wasPlaying = isPlaying

                if (playbackManager.maybeSwitchToCrossFade(crossFadeDuration)) {
                    restorePlaybackState(wasPlaying, progress)
                } else {
                    playbackManager.setCrossFadeDuration(crossFadeDuration)
                }
            }

            ALBUM_ART_ON_LOCK_SCREEN, BLURRED_ALBUM_ART -> updateMediaSessionMetaData(::updateMediaSessionPlaybackState)
            COLORED_NOTIFICATION -> {
                playingNotification?.updateMetadata(currentSong) {
                    playingNotification?.setPlaying(isPlaying)
                    startForegroundOrNotify()
                }
            }

            CLASSIC_NOTIFICATION -> {
                updateNotification()
                playingNotification?.updateMetadata(currentSong) {
                    playingNotification?.setPlaying(isPlaying)
                    startForegroundOrNotify()
                }
            }

            TOGGLE_HEADSET, PLAYBACK_SCHEDULE, PLAYBACK_SCHEDULE_REQUIRE_JACK -> {
                registerHeadsetEvents()
                if (key == PLAYBACK_SCHEDULE_REQUIRE_JACK) {
                    onScheduleJackRequirementChanged()
                }
            }
            PLAYBACK_SCHEDULE_VOLUME -> {
                if (PlaybackSchedule.shouldBePlaying()) {
                    applyScheduleVolume()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_SCHEDULE_PLAY && PlaybackSchedule.shouldBePlaying()) {
            if (intent.getBooleanExtra(EXTRA_SCHEDULE_FRESH_SESSION, false) &&
                PlaybackSchedule.shuffleLibrary
            ) {
                // restoreState() is already in flight from onCreate. Do not let it
                // open the saved queue on top of this fresh shuffle.
                queuesRestored = true
            }
            playbackScheduleResume = true
            promoteForegroundForSchedule()
        } else if (action == null &&
            PlaybackSchedule.shouldBePlaying() &&
            playbackScheduleResume
        ) {
            promoteForegroundForSchedule()
        }
        if (action != null) {
            serviceScope.launch {
                when (action) {
                    ACTION_SCHEDULE_PLAY -> beginScheduledPlayback(
                        freshSession = intent.getBooleanExtra(
                            EXTRA_SCHEDULE_FRESH_SESSION,
                            false
                        ),
                        reason = intent.getStringExtra(EXTRA_SCHEDULE_REASON) ?: "alarm",
                    )
                    ACTION_SCHEDULE_PAUSE -> if (!PlaybackSchedule.shouldBePlaying()) pause()
                    else -> {
                        restoreQueuesAndPositionIfNecessary()
                        when (action) {
                            ACTION_TOGGLE_PAUSE -> if (isPlaying) {
                                pause()
                            } else {
                                play()
                            }

                            ACTION_PAUSE -> pause()
                            ACTION_PLAY -> play()
                            ACTION_PLAY_PLAYLIST -> playFromPlaylist(intent)
                            ACTION_REWIND -> back(true)
                            ACTION_SKIP -> playNextSong(true)
                            ACTION_STOP, ACTION_QUIT -> {
                                pendingQuit = false
                                quit()
                            }

                            ACTION_PENDING_QUIT -> pendingQuit = true
                            TOGGLE_FAVORITE -> toggleFavorite()
                        }
                    }
                }
            }
        } else if (PlaybackSchedule.shouldBePlaying() && playbackScheduleResume) {
            serviceScope.launch {
                beginScheduledPlayback(reason = "restore after process death")
            }
        }
        if (PlaybackSchedule.shouldBePlaying()) {
            when (action) {
                ACTION_PLAY, ACTION_SCHEDULE_PLAY -> playbackScheduleResume = true
                ACTION_TOGGLE_PAUSE -> playbackScheduleResume = !isPlaying
                ACTION_PAUSE, ACTION_STOP, ACTION_QUIT -> playbackScheduleResume = false
            }
        } else if (action == ACTION_PAUSE || action == ACTION_STOP || action == ACTION_QUIT) {
            playbackScheduleResume = false
        }
        return if (playbackScheduleResume && PlaybackSchedule.shouldBePlaying()) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }
    }

    override fun onPlaybackError(what: Int, extra: Int): Boolean {
        if (!scheduledStartPending || !PlaybackSchedule.shouldBePlaying()) {
            prepareInFlight = false
            playWhenReady = false
            return false
        }
        return recoverScheduledPlayback(what, extra)
    }

    override fun onTrackEnded() {
        acquireWakeLock()
        // if there is a timer finished, don't continue
        if (pendingQuit
            || repeatMode == REPEAT_MODE_NONE && isLastTrack
        ) {
            notifyChange(PLAY_STATE_CHANGED)
            seek(0, false)
            if (pendingQuit) {
                pendingQuit = false
                quit()
            }
        } else {
            playNextSong(false)
        }
        releaseWakeLock()
    }

    override fun onTrackEndedWithCrossfade() {
        trackEndedByCrossfade = true
        onTrackEnded()
    }

    override fun onTrackWentToNext() {
        if (pendingQuit || repeatMode == REPEAT_MODE_NONE && isLastTrack) {
            playbackManager.setNextDataSource(null)
            pause(false)
            seek(0, false)
            if (pendingQuit) {
                pendingQuit = false
                quit()
            }
        } else {
            position = nextPosition
            playbackManager.bindVolumeEqualizer(currentSong)
            prepareNextImpl()
            notifyChange(META_CHANGED)
        }
    }

    override fun onPlayStateChanged() {
        notifyChange(PLAY_STATE_CHANGED)
    }

    override fun onUnbind(intent: Intent): Boolean {
        if (!isPlaying) {
            stopSelf()
        }
        return true
    }

    fun openQueue(
        playingQueue: List<Song>?,
        startPosition: Int,
        startPlaying: Boolean,
    ) {
        if (!playingQueue.isNullOrEmpty()
            && startPosition >= 0 && startPosition < playingQueue.size
        ) {
            // it is important to copy the playing queue here first as we might add/remove songs later
            originalPlayingQueue = ArrayList(playingQueue)
            this.playingQueue = ArrayList(originalPlayingQueue)
            var position = startPosition
            if (shuffleMode == SHUFFLE_MODE_SHUFFLE) {
                makeShuffleList(this.playingQueue, startPosition)
                position = 0
            }
            if (startPlaying) {
                playSongAt(position)
            } else {
                setPosition(position)
            }
            notifyChange(QUEUE_CHANGED)
        }
    }

    /**
     * Replaces the playing queue the same way Shuffle All does
     * ([code.name.monkey.retromusic.helper.MusicPlayerRemote.openAndShuffleQueue]):
     * a random song starts, shuffle mode is turned on, and the previous queue is discarded.
     */
    private fun openAndShuffleQueue(songs: List<Song>, startPlaying: Boolean) {
        DiagnosticLog.i("Queue", "schedule shuffle-all ${songs.size} songs")
        if (songs.isEmpty()) return
        // Set the queue and shuffle once. Do not prepare a track here: openQueue()
        // would load a song, then session start would load it again and reset() the
        // player mid-prepare (MediaPlayer error -38).
        originalPlayingQueue = ArrayList(songs)
        playingQueue = ArrayList(songs)
        val startPosition = Random().nextInt(songs.size)
        if (shuffleMode != SHUFFLE_MODE_SHUFFLE) {
            position = startPosition
            setShuffleMode(SHUFFLE_MODE_SHUFFLE)
        } else {
            makeShuffleList(playingQueue, startPosition)
            position = 0
            handleAndSendChangeInternal(SHUFFLE_MODE_CHANGED)
            notifyChange(QUEUE_CHANGED)
        }
        if (startPlaying) {
            playSongAt(0)
        }
    }

    @Synchronized
    fun openTrackAndPrepareNextAt(position: Int, completion: (success: Boolean) -> Unit) {
        this.position = position
        openCurrent { success ->
            completion(success)
            if (success) {
                prepareNextImpl()
            }
            notifyChange(META_CHANGED)
            notHandledMetaChangedForCurrentTrack = false
        }
    }

    fun pause(force: Boolean = false, clearScheduleResume: Boolean = true) {
        playRequest.incrementAndGet()
        cancelScheduledStartRetry()
        playWhenReady = false
        scheduledStartPending = false
        if (PlaybackSchedule.isEnabled && clearScheduleResume) {
            playbackScheduleResume = false
            pausedByUnplug = false
        }
        stopStallWatchdog()
        playbackManager.pause(force) {
            notifyChange(PLAY_STATE_CHANGED)
        }
    }

    @Synchronized
    fun play() {
        if (scheduleBlocksWithoutJack()) {
            DiagnosticLog.i(
                "Output",
                "playback blocked: headphone jack required but not connected"
            )
            pausedByUnplug = true
            playbackScheduleResume = true
            PlaybackSchedule.recordProblem(PlaybackSchedule.PROBLEM_WAITING_JACK)
            return
        }
        if (prepareInFlight) {
            // A track is already preparing. Starting another load resets the player
            // and MediaPlayer reports error -38. Start once that prepare finishes.
            playWhenReady = true
            return
        }
        val prepared = playback?.isInitialized == true
        playbackManager.play { playSongAt(getPosition()) }
        if (notHandledMetaChangedForCurrentTrack) {
            handleChangeInternal(META_CHANGED)
            notHandledMetaChangedForCurrentTrack = false
        }
        if (PlaybackSchedule.shouldBePlaying()) {
            playbackScheduleResume = true
            pausedByUnplug = false
            applyScheduleVolume()
            resetStallWatchdog()
            startStallWatchdog()
        }
        if (scheduledStartPending && isPlaying) {
            onScheduledPlaybackConfirmed()
        } else if (scheduledStartPending && prepared && !isPlaying) {
            recoverScheduledPlayback(-38, 0)
        }
        notifyChange(PLAY_STATE_CHANGED)
    }

    fun playNextSong(force: Boolean) {
        playSongAt(getNextPosition(force))
    }

    fun playPreviousSong(force: Boolean) {
        playSongAt(getPreviousPosition(force))
    }

    fun playSongAt(position: Int) {
        // Every chromecast method needs to run on main thread or you are greeted with IllegalStateException
        // So it will use Main dispatcher
        // And by using Default dispatcher for local playback we are reduce the burden of main thread
        val request = playRequest.get()
        serviceScope.launch(if (playbackManager.isLocalPlayback) Default else Main) {
            openTrackAndPrepareNextAt(position) { success ->
                if (request != playRequest.get()) return@openTrackAndPrepareNextAt
                if (success) {
                    scheduleSkips = 0
                    resetStallWatchdog()
                    play()
                } else {
                    onScheduledTrackUnplayable(position)
                }
            }
        }
    }

    @Synchronized
    fun prepareNextImpl() {
        try {
            val nextPosition = getNextPosition(false)
            val nextSong = getSongAt(nextPosition)
            playbackManager.setNextDataSource(nextSong.uri.toString())
            VolumeEqualizer.prefetch(nextSong)
            this.nextPosition = nextPosition
        } catch (ignored: Exception) {
        }
    }

    fun toggleFavorite() {
        serviceScope.launch {
            toggleFavorite(currentSong)
            sendBroadcast(Intent(FAVORITE_STATE_CHANGED))
        }
    }

    fun isCurrentFavorite(completion: (isFavorite: Boolean) -> Unit) {
        serviceScope.launch(IO) {
            val isFavorite = MusicUtil.isFavorite(currentSong)
            withContext(Main) {
                completion(isFavorite)
            }
        }
    }

    fun quit() {
        pause()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        isForeground = false
        notificationManager?.cancel(PlayingNotification.NOTIFICATION_ID)

        stopSelf()
    }

    private fun releaseWakeLock() {
        if (wakeLock!!.isHeld) {
            wakeLock?.release()
        }
    }

    fun removeSong(position: Int) {
        if (getShuffleMode() == SHUFFLE_MODE_NONE) {
            playingQueue.removeAt(position)
            originalPlayingQueue.removeAt(position)
        } else {
            originalPlayingQueue.remove(playingQueue.removeAt(position))
        }
        rePosition(position)
        notifyChange(QUEUE_CHANGED)
    }

    private fun removeSongImpl(song: Song) {
        val deletePosition = playingQueue.indexOf(song)
        if (deletePosition != -1) {
            playingQueue.removeAt(deletePosition)
            rePosition(deletePosition)
        }

        val originalDeletePosition = originalPlayingQueue.indexOf(song)
        if (originalDeletePosition != -1) {
            originalPlayingQueue.removeAt(originalDeletePosition)
            rePosition(originalDeletePosition)
        }
    }

    fun removeSong(song: Song) {
        removeSongImpl(song)
        notifyChange(QUEUE_CHANGED)
    }

    fun removeSongs(songs: List<Song>) {
        for (song in songs) {
            removeSongImpl(song)
        }
        notifyChange(QUEUE_CHANGED)
    }

    private fun rePosition(deletedPosition: Int) {
        val currentPosition = getPosition()
        if (deletedPosition < currentPosition) {
            position = currentPosition - 1
        } else if (deletedPosition == currentPosition) {
            if (playingQueue.size > deletedPosition) {
                setPosition(position)
            } else {
                setPosition(position - 1)
            }
        }
    }

    private suspend fun restoreQueuesAndPositionIfNecessary() {
        if (queuesRestored || playingQueue.isNotEmpty()) return
        var restoredQueue: List<Song>
        var restoredOriginalQueue: List<Song>
        var restoredPosition: Int
        var restoredPositionInTrack: Int
        withContext(IO) {
            restoredQueue =
                MusicPlaybackQueueStore.getInstance(this@MusicService).savedPlayingQueue
            restoredOriginalQueue =
                MusicPlaybackQueueStore.getInstance(this@MusicService).savedOriginalPlayingQueue
            restoredPosition =
                PreferenceManager.getDefaultSharedPreferences(this@MusicService).getInt(
                    SAVED_POSITION, -1
                )
            restoredPositionInTrack =
                PreferenceManager.getDefaultSharedPreferences(this@MusicService).getInt(
                    SAVED_POSITION_IN_TRACK, -1
                )
        }
        // A fresh shuffle session may have claimed the player while the saved
        // queue was being read. Restoring now would load a second track.
        if (queuesRestored || playingQueue.isNotEmpty()) {
            queuesRestored = true
            return
        }
        if (restoredQueue.isNotEmpty() &&
            restoredQueue.size == restoredOriginalQueue.size &&
            restoredPosition != -1
        ) {
            originalPlayingQueue = ArrayList(restoredOriginalQueue)
            playingQueue = ArrayList(restoredQueue)
            position = restoredPosition
            openCurrent {
                prepareNext()
                if (restoredPositionInTrack > 0) {
                    seek(restoredPositionInTrack)
                }
                notHandledMetaChangedForCurrentTrack = true
                sendChangeInternal(META_CHANGED)
            }
            if (receivedHeadsetConnected) {
                play()
                receivedHeadsetConnected = false
            }
            sendChangeInternal(QUEUE_CHANGED)
            mediaSession?.setQueueTitle(getString(R.string.now_playing_queue))
            mediaSession?.setQueue(playingQueue.toMediaSessionQueue())
        }
        queuesRestored = true
    }

    fun runOnUiThread(runnable: Runnable?) {
        uiThreadHandler?.post(runnable!!)
    }

    fun savePositionInTrack() {
        PreferenceManager.getDefaultSharedPreferences(this).edit {
            putInt(SAVED_POSITION_IN_TRACK, songProgressMillis)
        }
    }

    @Synchronized
    fun seek(millis: Int, force: Boolean = true): Int {
        return try {
            val newPosition = playbackManager.seek(millis, force)
            throttledSeekHandler?.notifySeek()
            resetStallWatchdog()
            newPosition
        } catch (e: Exception) {
            -1
        }
    }

    // to let other apps know whats playing. i.e. last.fm (scrobbling) or musixmatch
    fun sendPublicIntent(what: String) {
        val intent = Intent(what.replace(RETRO_MUSIC_PACKAGE_NAME, MUSIC_PACKAGE_NAME))
        val song = currentSong
        intent.putExtra("id", song.id)
        intent.putExtra("artist", song.artistName)
        intent.putExtra("album", song.albumName)
        intent.putExtra("track", song.title)
        intent.putExtra("duration", song.duration)
        intent.putExtra("position", songProgressMillis.toLong())
        intent.putExtra("playing", isPlaying)
        intent.putExtra("scrobbling_source", RETRO_MUSIC_PACKAGE_NAME)
        @Suppress("Deprecation")
        sendStickyBroadcast(intent)
    }

    fun toggleShuffle() {
        if (getShuffleMode() == SHUFFLE_MODE_NONE) {
            setShuffleMode(SHUFFLE_MODE_SHUFFLE)
        } else {
            setShuffleMode(SHUFFLE_MODE_NONE)
        }
    }

    fun updateMediaSessionPlaybackState() {
        val stateBuilder = PlaybackStateCompat.Builder()
            .setActions(MEDIA_SESSION_ACTIONS)
            .setState(
                if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                songProgressMillis.toLong(),
                playbackSpeed
            )
        setCustomAction(stateBuilder)
        mediaSession?.setPlaybackState(stateBuilder.build())
    }

    private fun updateNotification() {
        if (playingNotification != null && currentSong.id != -1L) {
            stopForegroundAndNotification()
            initNotification()
        }
    }

    @SuppressLint("CheckResult")
    fun updateMediaSessionMetaData(onCompletion: () -> Unit) {
        Log.i(TAG, "onResourceReady: ")
        val song = currentSong
        if (song.id == -1L) {
            mediaSession?.setMetadata(null)
            return
        }
        val metaData = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, song.artistName)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ARTIST, song.albumArtist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, song.albumName)
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, song.title)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, song.duration)
            .putLong(
                MediaMetadataCompat.METADATA_KEY_TRACK_NUMBER,
                (getPosition() + 1).toLong()
            )
            .putLong(MediaMetadataCompat.METADATA_KEY_YEAR, song.year.toLong())
            .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, null)
            .putLong(MediaMetadataCompat.METADATA_KEY_NUM_TRACKS, playingQueue.size.toLong())

        // We must send the album art in METADATA_KEY_ALBUM_ART key on A13+ or
        // else album art is blurry in notification
        if (isAlbumArtOnLockScreen || VersionUtils.hasT()) {
            // val screenSize: Point = RetroUtil.getScreenSize(this)
            val request = Glide.with(this)
                .asBitmap()
                .songCoverOptions(song)
                .load(getSongModel(song))

            if (isBlurredAlbumArt) {
                request.transform(BlurTransformation.Builder(this@MusicService).build())
            }
            request.into(object :
                CustomTarget<Bitmap?>(Target.SIZE_ORIGINAL, Target.SIZE_ORIGINAL) {
                override fun onLoadFailed(errorDrawable: Drawable?) {
                    super.onLoadFailed(errorDrawable)
                    metaData.putBitmap(
                        MediaMetadataCompat.METADATA_KEY_ALBUM_ART,
                        BitmapFactory.decodeResource(
                            resources,
                            R.drawable.default_audio_art
                        )
                    )
                    mediaSession?.setMetadata(metaData.build())
                    onCompletion()
                }

                override fun onResourceReady(
                    resource: Bitmap,
                    transition: Transition<in Bitmap?>?,
                ) {
                    metaData.putBitmap(
                        MediaMetadataCompat.METADATA_KEY_ALBUM_ART,
                        resource
                    )
                    mediaSession?.setMetadata(metaData.build())
                    onCompletion()
                }

                override fun onLoadCleared(placeholder: Drawable?) {}
            })
        } else {
            mediaSession?.setMetadata(metaData.build())
            onCompletion()
        }
    }

    private fun handleChangeInternal(what: String) {
        when (what) {
            PLAY_STATE_CHANGED -> {
                updateMediaSessionPlaybackState()
                val isPlaying = isPlaying
                if (!isPlaying && songProgressMillis > 0) {
                    savePositionInTrack()
                }
                songPlayCountHelper.notifyPlayStateChanged(isPlaying)
                playingNotification?.setPlaying(isPlaying)
                startForegroundOrNotify()
            }

            FAVORITE_STATE_CHANGED -> {
                isCurrentFavorite { isFavorite ->
                    playingNotification?.updateFavorite(isFavorite)
                    startForegroundOrNotify()
                }
            }

            META_CHANGED -> {
                playingNotification?.updateMetadata(currentSong) { startForegroundOrNotify() }
                isCurrentFavorite { isFavorite ->
                    playingNotification?.updateFavorite(isFavorite)
                    startForegroundOrNotify()
                }

                // We must call updateMediaSessionPlaybackState after the load of album art is completed
                // if we are loading it or it won't be updated in the notification
                updateMediaSessionMetaData(::updateMediaSessionPlaybackState)
                savePosition()
                savePositionInTrack()
                if (PlaybackSchedule.shouldBePlaying() && isPlaying) {
                    resetStallWatchdog()
                    startStallWatchdog()
                }
                serviceScope.launch(IO) {
                    val currentSong = currentSong
                    HistoryStore.getInstance(this@MusicService).addSongId(currentSong.id)
                    if (songPlayCountHelper.shouldBumpPlayCount()) {
                        SongPlayCountStore.getInstance(this@MusicService)
                            .bumpPlayCount(songPlayCountHelper.song.id)
                    }
                    songPlayCountHelper.notifySongChanged(currentSong)
                    storage.saveSong(currentSong)
                }
            }

            QUEUE_CHANGED -> {
                mediaSession?.setQueueTitle(getString(R.string.now_playing_queue))
                mediaSession?.setQueue(playingQueue.toMediaSessionQueue())
                updateMediaSessionMetaData(::updateMediaSessionPlaybackState) // because playing queue size might have changed
                saveQueues()
                if (playingQueue.size > 0) {
                    prepareNext()
                } else {
                    stopForegroundAndNotification()
                }
            }
        }
    }

    /**
     * @param freshSession true when the schedule window is opening, not when an
     * in-progress session is restored after process death, a jack reconnect, or a
     * settings tweak. Only a fresh session may replace the queue.
     */
    private suspend fun beginScheduledPlayback(
        freshSession: Boolean = false,
        reason: String = "restore",
    ) {
        if (!PlaybackSchedule.shouldBePlaying()) {
            DiagnosticLog.i("Schedule", "session start skipped: window closed ($reason)")
            return
        }
        val token = scheduleSessionToken.incrementAndGet()
        try {
            val shuffleLibrary = freshSession && PlaybackSchedule.shuffleLibrary
            if (shuffleLibrary) {
                queuesRestored = true
                supersedeInFlightPrepare()
            }
            if (!shuffleLibrary) {
                restoreQueuesAndPositionIfNecessary()
            }
            if (shuffleLibrary || playingQueue.isEmpty()) {
                val songs = withContext(IO) { RealSongRepository(this@MusicService).songs() }
                if (token != scheduleSessionToken.get()) return
                if (songs.isEmpty()) {
                    if (shuffleLibrary) {
                        // The library query can be empty before the media store is ready.
                        // Fall back to the saved queue instead of starting silence.
                        queuesRestored = false
                        restoreQueuesAndPositionIfNecessary()
                    }
                    if (playingQueue.isEmpty()) {
                        playbackScheduleResume = false
                        stopForegroundAndNotification()
                        DiagnosticLog.w("Schedule", "session not started: no songs ($reason)")
                        return
                    }
                } else if (shuffleLibrary) {
                    // Skip restoring the previous queue so it cannot overwrite this one.
                    queuesRestored = true
                    openAndShuffleQueue(songs, false)
                } else {
                    openQueue(songs, 0, false)
                }
            }
            if (repeatMode != REPEAT_MODE_ALL) {
                repeatMode = REPEAT_MODE_ALL
            }
            playbackScheduleResume = true
            if (PlaybackSchedule.requireJack && !isWiredHeadsetConnected()) {
                pausedByUnplug = true
                PlaybackSchedule.recordProblem(PlaybackSchedule.PROBLEM_WAITING_JACK)
                DiagnosticLog.i(
                    "Schedule",
                    "session waiting: headphone jack required but not connected ($reason, fresh=$freshSession)"
                )
                return
            }
            if (token != scheduleSessionToken.get()) return
            pausedByUnplug = false
            applyScheduleVolume()
            PlaybackSchedule.recordStart()
            DiagnosticLog.i(
                "Schedule",
                "session started ($reason, fresh=$freshSession, tracks=${playingQueue.size})"
            )
            // A fresh shuffle must load the new queue once. play() on an already
            // initialized player would resume the previous song instead.
            startScheduledPlayback(
                reason,
                reloadTrack = freshSession && PlaybackSchedule.shuffleLibrary,
            )
        } catch (e: Exception) {
            DiagnosticLog.e("Schedule", "session start failed ($reason)", e)
            logE(e)
        }
    }

    private fun scheduleBlocksWithoutJack(): Boolean {
        return PlaybackSchedule.shouldBePlaying() &&
            PlaybackSchedule.requireJack &&
            !isWiredHeadsetConnected()
    }

    private fun onScheduleJackRequirementChanged() {
        if (!PlaybackSchedule.shouldBePlaying()) return
        if (PlaybackSchedule.requireJack) {
            if (isPlaying && !isWiredHeadsetConnected()) {
                pausedByUnplug = true
                pause(clearScheduleResume = false)
                PlaybackSchedule.recordProblem(PlaybackSchedule.PROBLEM_WAITING_JACK)
            }
        } else if (pausedByUnplug) {
            serviceScope.launch {
                beginScheduledPlayback(reason = "jack requirement turned off")
            }
        }
    }

    private fun isWiredHeadsetConnected(): Boolean {
        val audioManager = getSystemService<AudioManager>() ?: return false
        if (VERSION.SDK_INT >= VERSION_CODES.M) {
            return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
                device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    device.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
        }
        @Suppress("DEPRECATION")
        return audioManager.isWiredHeadsetOn
    }

    private fun applyScheduleVolume() {
        if (!PlaybackSchedule.shouldBePlaying()) return
        val audioManager = getSystemService<AudioManager>() ?: return
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return
        val target = (max * playbackScheduleVolumePercent / 100f)
            .roundToInt()
            .coerceIn(1, max)
        val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (current == target) return
        DiagnosticLog.i(
            "Schedule",
            "volume set to $target/$max (${playbackScheduleVolumePercent}%)"
        )
        enforcingScheduleVolume = true
        try {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        } finally {
            enforcingScheduleVolume = false
        }
    }

    private fun resetStallWatchdog() {
        stallSampleProgress = songProgressMillis
        stallUnchangedCount = 0
    }

    private fun startStallWatchdog() {
        stallHandler.removeCallbacks(stallCheckRunnable)
        if (!PlaybackSchedule.shouldBePlaying() || !isPlaying) return
        resetStallWatchdog()
        stallHandler.postDelayed(stallCheckRunnable, STALL_SAMPLE_MS)
    }

    private fun stopStallWatchdog() {
        stallHandler.removeCallbacks(stallCheckRunnable)
        stallUnchangedCount = 0
        stallSampleProgress = -1
    }

    private fun handleStalledTrack() {
        stopStallWatchdog()
        if (!PlaybackSchedule.shouldBePlaying() || playingQueue.isEmpty()) return
        PlaybackSchedule.recordProblem(PlaybackSchedule.PROBLEM_STALLED)
        val canSkip = playingQueue.size > 1 && scheduleSkips < playingQueue.size
        if (canSkip) {
            DiagnosticLog.w("Playback", "track stalled, skipping")
            scheduleSkips++
            playNextSong(true)
        } else {
            PlaybackSchedule.recordProblem(PlaybackSchedule.PROBLEM_GAVE_UP)
            DiagnosticLog.e("Playback", "track stalled, gave up")
            scheduleSkips = 0
            pause(clearScheduleResume = true)
        }
    }

    private fun promoteForegroundForSchedule() {
        if (isForeground) return
        try {
            val notification = NotificationCompat.Builder(
                this,
                PlayingNotification.NOTIFICATION_CHANNEL_ID
            )
                .setContentTitle(getString(R.string.playback_schedule_starting))
                .setSmallIcon(R.drawable.ic_notification)
                .setOngoing(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build()
            if (VersionUtils.hasQ()) {
                startForeground(
                    PlayingNotification.NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(PlayingNotification.NOTIFICATION_ID, notification)
            }
            isForeground = true
        } catch (e: Exception) {
            logE(e)
        }
    }

    private fun startForegroundOrNotify() {
        if (playingNotification != null && currentSong.id != -1L) {
            if (isForeground && !isPlaying) {
                // This makes the notification dismissible
                // We can't call stopForeground(false) on A12 though, which may result in crashes
                // when we call startForeground after that e.g. when Alarm goes off,
                if (!VersionUtils.hasS()) {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
                    isForeground = false
                }
            }
            if (!isForeground && isPlaying) {
                // Specify that this is a media service, if supported.
                if (VersionUtils.hasQ()) {
                    startForeground(
                        PlayingNotification.NOTIFICATION_ID, playingNotification!!.build(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                } else {
                    startForeground(
                        PlayingNotification.NOTIFICATION_ID,
                        playingNotification!!.build()
                    )
                }
                isForeground = true
            } else {
                // If we are already in foreground just update the notification
                notificationManager?.notify(
                    PlayingNotification.NOTIFICATION_ID, playingNotification!!.build()
                )
            }
        }
    }

    private fun stopForegroundAndNotification() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        notificationManager?.cancel(PlayingNotification.NOTIFICATION_ID)
        isForeground = false
    }

    private fun openCurrent(completion: (success: Boolean) -> Unit) {
        val force = if (!trackEndedByCrossfade) {
            true
        } else {
            trackEndedByCrossfade = false
            false
        }
        val generation = prepareGeneration.incrementAndGet()
        val request = playRequest.get()
        prepareInFlight = true
        playbackManager.setDataSource(currentSong, force) { success ->
            if (generation != prepareGeneration.get()) return@setDataSource
            prepareInFlight = false
            val startAfter = playWhenReady && success && request == playRequest.get()
            if (!success) playWhenReady = false
            completion(success)
            if (startAfter) {
                playWhenReady = false
                play()
            }
        }
    }

    private fun supersedeInFlightPrepare() {
        prepareGeneration.incrementAndGet()
        prepareInFlight = false
        playWhenReady = false
    }

    private fun startScheduledPlayback(reason: String, reloadTrack: Boolean) {
        cancelScheduledStartRetry()
        scheduledStartPending = true
        scheduleStartRetries = 0
        attemptScheduledPlayback(reason, reloadTrack)
    }

    private fun attemptScheduledPlayback(reason: String, reloadTrack: Boolean) {
        if (!PlaybackSchedule.shouldBePlaying() || playingQueue.isEmpty()) return
        if (scheduleBlocksWithoutJack()) {
            play()
            return
        }
        DiagnosticLog.i(
            "Schedule",
            "scheduled play attempt ($reason) \"${currentSong.title}\""
        )
        playbackManager.requestAudioFocus()
        if (reloadTrack) {
            playSongAt(getPosition())
        } else {
            play()
        }
    }

    private fun onScheduledPlaybackConfirmed() {
        if (!scheduledStartPending || !isPlaying) return
        cancelScheduledStartRetry()
        scheduledStartPending = false
        scheduleStartRetries = 0
        DiagnosticLog.i(
            "Schedule",
            "playback started (isPlaying=true) \"${currentSong.title}\""
        )
    }

    private fun recoverScheduledPlayback(what: Int, extra: Int): Boolean {
        if (!scheduledStartPending || !PlaybackSchedule.shouldBePlaying()) return false
        if (scheduleRecovering) return true
        scheduleRecovering = true
        prepareInFlight = false
        playWhenReady = false
        val trackFailed = isTrackFailure(what, extra)
        if (trackFailed || scheduleStartRetries >= SCHEDULE_START_MAX_RETRIES) {
            scheduleRecovering = false
            val why = if (trackFailed) "track failed" else "retries exhausted"
            DiagnosticLog.w(
                "Schedule",
                "scheduled play $why (what=$what extra=$extra), skipping"
            )
            scheduleStartRetries = 0
            onScheduledTrackUnplayable(getPosition())
            return true
        }
        scheduleStartRetries++
        val delayMs = SCHEDULE_RETRY_BACKOFF_MS * scheduleStartRetries
        DiagnosticLog.w(
            "Schedule",
            "scheduled play retry $scheduleStartRetries in ${delayMs}ms (what=$what extra=$extra)"
        )
        stallHandler.removeCallbacks(scheduleRetryRunnable)
        stallHandler.postDelayed(scheduleRetryRunnable, delayMs)
        return true
    }

    private fun onScheduledTrackUnplayable(position: Int) {
        playWhenReady = false
        val canSkip = PlaybackSchedule.shouldBePlaying() &&
            playingQueue.size > 1 &&
            scheduleSkips < playingQueue.size
        if (canSkip) {
            PlaybackSchedule.recordProblem(PlaybackSchedule.PROBLEM_UNPLAYABLE)
            DiagnosticLog.w(
                "Playback",
                "unplayable track at $position, skipping ($scheduleSkips)"
            )
            if (scheduleSkips == 0) {
                runOnUiThread {
                    showToast(R.string.unplayable_file)
                }
            }
            scheduleSkips++
            val next = if (position + 1 >= playingQueue.size) 0 else position + 1
            if (scheduledStartPending) {
                DiagnosticLog.i(
                    "Schedule",
                    "scheduled play attempt (next track) \"${getSongAt(next).title}\""
                )
            }
            playSongAt(next)
        } else {
            if (PlaybackSchedule.shouldBePlaying() && playingQueue.isNotEmpty()) {
                PlaybackSchedule.recordProblem(PlaybackSchedule.PROBLEM_GAVE_UP)
            }
            DiagnosticLog.e("Playback", "unplayable track at $position, gave up")
            scheduleSkips = 0
            scheduledStartPending = false
            cancelScheduledStartRetry()
            runOnUiThread {
                showToast(R.string.unplayable_file)
            }
        }
    }

    private fun isTrackFailure(what: Int, extra: Int): Boolean {
        return what == MediaPlayer.MEDIA_ERROR_IO ||
            what == MediaPlayer.MEDIA_ERROR_MALFORMED ||
            what == MediaPlayer.MEDIA_ERROR_UNSUPPORTED ||
            what == MediaPlayer.MEDIA_ERROR_TIMED_OUT ||
            extra == MediaPlayer.MEDIA_ERROR_IO ||
            extra == MediaPlayer.MEDIA_ERROR_MALFORMED ||
            extra == MediaPlayer.MEDIA_ERROR_UNSUPPORTED ||
            extra == MediaPlayer.MEDIA_ERROR_TIMED_OUT
    }

    private fun cancelScheduledStartRetry() {
        scheduleRecovering = false
        stallHandler.removeCallbacks(scheduleRetryRunnable)
    }

    fun switchToLocalPlayback() {
        playbackManager.switchToLocalPlayback(this::restorePlaybackState)
    }

    private fun restorePlaybackState(wasPlaying: Boolean, progress: Int) {
        playbackManager.setCallbacks(this)
        openTrackAndPrepareNextAt(position) { success ->
            if (success) {
                seek(progress)
                if (wasPlaying) {
                    play()
                } else {
                    pause()
                }
            }
        }
        playbackManager.setCrossFadeDuration(crossFadeDuration)
    }

    private fun playFromPlaylist(intent: Intent) {
        val playlist: AbsSmartPlaylist? = intent.extras?.let {
            BundleCompat.getParcelable(
                it,
                INTENT_EXTRA_PLAYLIST,
                AbsSmartPlaylist::class.java
            )
        }
        val shuffleMode = intent.getIntExtra(INTENT_EXTRA_SHUFFLE_MODE, getShuffleMode())
        if (playlist != null) {
            val playlistSongs = playlist.songs()
            if (playlistSongs.isNotEmpty()) {
                if (shuffleMode == SHUFFLE_MODE_SHUFFLE) {
                    val startPosition = Random().nextInt(playlistSongs.size)
                    openQueue(playlistSongs, startPosition, true)
                    setShuffleMode(shuffleMode)
                } else {
                    openQueue(playlistSongs, 0, true)
                }
            } else {
                runOnUiThread {
                    showToast(R.string.playlist_is_empty, Toast.LENGTH_LONG)
                }
            }
        } else {
            runOnUiThread {
                showToast(R.string.playlist_is_empty, Toast.LENGTH_LONG)
            }
        }
    }

    private fun prepareNext() {
        prepareNextImpl()
    }

    private fun registerBluetoothConnected() {
        Log.i(TAG, "registerBluetoothConnected: ")
        if (!bluetoothConnectedRegistered) {
            registerReceiver(bluetoothReceiver, bluetoothConnectedIntentFilter)
            bluetoothConnectedRegistered = true
        }
    }

    private fun registerHeadsetEvents() {
        val needReceiver = isHeadsetPlugged || (playbackSchedule && PlaybackSchedule.requireJack)
        if (needReceiver && !headsetReceiverRegistered) {
            registerReceiver(headsetReceiver, headsetReceiverIntentFilter)
            headsetReceiverRegistered = true
        } else if (!needReceiver && headsetReceiverRegistered) {
            unregisterReceiver(headsetReceiver)
            headsetReceiverRegistered = false
        }
    }

    private fun releaseResources() {
        playerHandler?.removeCallbacksAndMessages(null)
        musicPlayerHandlerThread?.quitSafely()
        playbackManager.release()
        mediaSession?.release()
    }

    fun restoreState(completion: () -> Unit = {}) {
        shuffleMode = PreferenceManager.getDefaultSharedPreferences(this).getInt(
            SAVED_SHUFFLE_MODE, 0
        )
        repeatMode = PreferenceManager.getDefaultSharedPreferences(this).getInt(
            SAVED_REPEAT_MODE, 0
        )
        handleAndSendChangeInternal(SHUFFLE_MODE_CHANGED)
        handleAndSendChangeInternal(REPEAT_MODE_CHANGED)
        serviceScope.launch {
            restoreQueuesAndPositionIfNecessary()
            completion()
        }
    }

    private fun savePosition() {
        PreferenceManager.getDefaultSharedPreferences(this).edit {
            putInt(SAVED_POSITION, getPosition())
        }
    }

    private fun saveQueues() {
        serviceScope.launch(IO) {
            MusicPlaybackQueueStore.getInstance(this@MusicService)
                .saveQueues(playingQueue, originalPlayingQueue)
        }
    }

    private fun sendChangeInternal(what: String) {
        sendBroadcast(Intent(what))
        appWidgetBig.notifyChange(this, what)
        appWidgetClassic.notifyChange(this, what)
        appWidgetSmall.notifyChange(this, what)
        appWidgetCard.notifyChange(this, what)
        appWidgetText.notifyChange(this, what)
        appWidgetMd3.notifyChange(this, what)
        appWidgetCircle.notifyChange(this, what)
    }

    private fun setCustomAction(stateBuilder: PlaybackStateCompat.Builder) {
        var repeatIcon = R.drawable.ic_repeat // REPEAT_MODE_NONE
        if (repeatMode == REPEAT_MODE_THIS) {
            repeatIcon = R.drawable.ic_repeat_one
        } else if (repeatMode == REPEAT_MODE_ALL) {
            repeatIcon = R.drawable.ic_repeat_white_circle
        }
        stateBuilder.addCustomAction(
            PlaybackStateCompat.CustomAction.Builder(
                CYCLE_REPEAT, getString(R.string.action_cycle_repeat), repeatIcon
            )
                .build()
        )
        val shuffleIcon =
            if (getShuffleMode() == SHUFFLE_MODE_NONE) R.drawable.ic_shuffle_off_circled else R.drawable.ic_shuffle_on_circled
        stateBuilder.addCustomAction(
            PlaybackStateCompat.CustomAction.Builder(
                TOGGLE_SHUFFLE, getString(R.string.action_toggle_shuffle), shuffleIcon
            )
                .build()
        )
    }

    private fun setupMediaSession() {
        val mediaButtonReceiverComponentName = ComponentName(
            applicationContext,
            MediaButtonIntentReceiver::class.java
        )

        val mediaButtonIntent = Intent(Intent.ACTION_MEDIA_BUTTON)
        mediaButtonIntent.component = mediaButtonReceiverComponentName
        val mediaButtonReceiverPendingIntent = PendingIntent.getBroadcast(
            applicationContext, 0, mediaButtonIntent,
            if (VersionUtils.hasMarshmallow()) PendingIntent.FLAG_IMMUTABLE else 0
        )
        mediaSession = MediaSessionCompat(
            this,
            BuildConfig.APPLICATION_ID,
            mediaButtonReceiverComponentName,
            mediaButtonReceiverPendingIntent
        )
        val mediaSessionCallback = MediaSessionCallback(this)
        mediaSession?.setCallback(mediaSessionCallback)
        mediaSession?.isActive = true
        mediaSession?.setMediaButtonReceiver(mediaButtonReceiverPendingIntent)
    }

    inner class MusicBinder : Binder() {
        val service: MusicService
            get() = this@MusicService
    }

    companion object {
        val TAG: String = MusicService::class.java.simpleName
        const val RETRO_MUSIC_PACKAGE_NAME = "code.name.monkey.retromusic"
        const val MUSIC_PACKAGE_NAME = "com.android.music"
        const val ACTION_TOGGLE_PAUSE = "$RETRO_MUSIC_PACKAGE_NAME.togglepause"
        const val ACTION_PLAY = "$RETRO_MUSIC_PACKAGE_NAME.play"
        const val ACTION_PLAY_PLAYLIST = "$RETRO_MUSIC_PACKAGE_NAME.play.playlist"
        const val ACTION_PAUSE = "$RETRO_MUSIC_PACKAGE_NAME.pause"
        const val ACTION_SCHEDULE_PLAY = "$RETRO_MUSIC_PACKAGE_NAME.schedule.play"
        const val ACTION_SCHEDULE_PAUSE = "$RETRO_MUSIC_PACKAGE_NAME.schedule.pause"
        const val EXTRA_SCHEDULE_FRESH_SESSION =
            "$RETRO_MUSIC_PACKAGE_NAME.schedule.fresh"
        const val EXTRA_SCHEDULE_REASON =
            "$RETRO_MUSIC_PACKAGE_NAME.schedule.reason"
        const val ACTION_STOP = "$RETRO_MUSIC_PACKAGE_NAME.stop"
        const val ACTION_SKIP = "$RETRO_MUSIC_PACKAGE_NAME.skip"
        const val ACTION_REWIND = "$RETRO_MUSIC_PACKAGE_NAME.rewind"
        const val ACTION_QUIT = "$RETRO_MUSIC_PACKAGE_NAME.quitservice"
        const val ACTION_PENDING_QUIT = "$RETRO_MUSIC_PACKAGE_NAME.pendingquitservice"
        const val INTENT_EXTRA_PLAYLIST = RETRO_MUSIC_PACKAGE_NAME + "intentextra.playlist"
        const val INTENT_EXTRA_SHUFFLE_MODE =
            "$RETRO_MUSIC_PACKAGE_NAME.intentextra.shufflemode"
        const val APP_WIDGET_UPDATE = "$RETRO_MUSIC_PACKAGE_NAME.appwidgetupdate"
        const val EXTRA_APP_WIDGET_NAME = RETRO_MUSIC_PACKAGE_NAME + "app_widget_name"

        // Do not change these three strings as it will break support with other apps (e.g. last.fm
        // scrobbling)
        const val META_CHANGED = "$RETRO_MUSIC_PACKAGE_NAME.metachanged"
        const val QUEUE_CHANGED = "$RETRO_MUSIC_PACKAGE_NAME.queuechanged"
        const val PLAY_STATE_CHANGED = "$RETRO_MUSIC_PACKAGE_NAME.playstatechanged"
        const val FAVORITE_STATE_CHANGED = "$RETRO_MUSIC_PACKAGE_NAME.favoritestatechanged"
        const val REPEAT_MODE_CHANGED = "$RETRO_MUSIC_PACKAGE_NAME.repeatmodechanged"
        const val SHUFFLE_MODE_CHANGED = "$RETRO_MUSIC_PACKAGE_NAME.shufflemodechanged"
        const val MEDIA_STORE_CHANGED = "$RETRO_MUSIC_PACKAGE_NAME.mediastorechanged"
        const val CYCLE_REPEAT = "$RETRO_MUSIC_PACKAGE_NAME.cyclerepeat"
        const val TOGGLE_SHUFFLE = "$RETRO_MUSIC_PACKAGE_NAME.toggleshuffle"
        const val TOGGLE_FAVORITE = "$RETRO_MUSIC_PACKAGE_NAME.togglefavorite"
        const val SAVED_POSITION = "POSITION"
        const val SAVED_POSITION_IN_TRACK = "POSITION_IN_TRACK"
        const val SAVED_SHUFFLE_MODE = "SHUFFLE_MODE"
        const val SAVED_REPEAT_MODE = "REPEAT_MODE"
        const val SHUFFLE_MODE_NONE = 0
        const val SHUFFLE_MODE_SHUFFLE = 1
        const val REPEAT_MODE_NONE = 0
        const val REPEAT_MODE_ALL = 1
        const val REPEAT_MODE_THIS = 2
        private const val MEDIA_SESSION_ACTIONS = (PlaybackStateCompat.ACTION_PLAY
                or PlaybackStateCompat.ACTION_PAUSE
                or PlaybackStateCompat.ACTION_PLAY_PAUSE
                or PlaybackStateCompat.ACTION_SKIP_TO_NEXT
                or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                or PlaybackStateCompat.ACTION_STOP
                or PlaybackStateCompat.ACTION_SEEK_TO)
        private const val STALL_SAMPLE_MS = 20_000L
        private const val STALL_TICKS_BEFORE_SKIP = 3
        private const val SCHEDULE_START_MAX_RETRIES = 3
        private const val SCHEDULE_RETRY_BACKOFF_MS = 400L
    }
}