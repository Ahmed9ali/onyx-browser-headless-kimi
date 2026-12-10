package com.onyx.browser.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.media.app.NotificationCompat.MediaStyle
import com.onyx.browser.MainActivity
import com.onyx.browser.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Foreground Service that handles persistent background audio/video playback
 * and presents a rich MediaStyle notification (mini music player) with lockscreen
 * controls, play/pause, scrubbable seekbar, and app relaunch.
 */
class MediaPlaybackService : Service() {

    interface MediaActionListener {
        fun onPlayMedia()
        fun onPauseMedia()
        fun onSeekMedia(deltaSeconds: Int)
        fun onSeekToMedia(positionMs: Long)
        fun onSkipNextMedia()
        fun onSkipPreviousMedia()
        fun onStopMedia()
    }

    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var notificationManager: NotificationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private val serviceScope = CoroutineScope(Dispatchers.Main + Job())
    private var artworkJob: Job? = null

    // --- UI-lag fix: throttle notification updates ---
    private val mainHandler = Handler(Looper.getMainLooper())
    private var notificationUpdatePending = false
    private var lastNotificationUpdateMs = 0L

    // Cache built notification & its key inputs to avoid unnecessary rebuilds
    private var cachedNotification: Notification? = null
    private var cachedIsPlaying: Boolean = false
    private var cachedArtworkBitmap: Bitmap? = null

    // Lazy-decode fallback icon once, not on every buildNotification() call
    private var fallbackIcon: Bitmap? = null
    private fun getFallbackIcon(): Bitmap? {
        if (fallbackIcon == null) {
            fallbackIcon = try {
                BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher)
            } catch (_: Exception) { null }
        }
        return fallbackIcon
    }

    // --- Audio Focus Management (Brave & Android Media Standard) ---
    // Audio focus is owned by the Chromium WebView media session (AudioFocusDelegate).
    // Requesting a second AUDIOFOCUS_GAIN here steals focus from the WebView in the same
    // process, which makes Chromium pause playback and causes a pause/resume fight.
    // This service only provides the foreground lifecycle, MediaSession and notification.

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // Match Brave: Preserve playback through screen lock gap
                    if (isMediaPlaying) {
                        acquireWakeLock()
                    }
                }
                Intent.ACTION_USER_PRESENT, Intent.ACTION_SCREEN_ON -> {
                    if (isMediaPlaying) {
                        acquireWakeLock()
                    }
                }
                AudioManager.ACTION_AUDIO_BECOMING_NOISY -> {
                    // Match Brave: Pause playback when headphones or Bluetooth audio are disconnected
                    if (isMediaPlaying) {
                        MediaPlaybackBridge.isExplicitUserPause = true
                        isMediaPlaying = false
                        releaseWakeLock()
                        updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
                        mediaActionListener?.onPauseMedia()
                        scheduleNotificationUpdate(force = true)
                    }
                }
            }
        }
    }

    private fun registerSystemReceivers() {
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenStateReceiver, filter)
            }
        } catch (_: Exception) {}
    }

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OnyxBrowser:MediaWakeLock")
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wifiManager?.createWifiLock(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
            },
            "OnyxBrowser:MediaWifiLock"
        )
        createNotificationChannel()
        setupMediaSession()
        registerSystemReceivers()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Media Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows controls for web audio and video playback"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(null, null)
                enableVibration(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun setupMediaSession() {
        mediaSession = MediaSessionCompat(this, "OnyxMediaSession").apply {
            setFlags(
                MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                        MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    MediaPlaybackBridge.isExplicitUserPause = false
                    isMediaPlaying = true
                    acquireWakeLock()
                    updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
                    mediaActionListener?.onPlayMedia()
                    scheduleNotificationUpdate(force = true)
                }

                override fun onPause() {
                    MediaPlaybackBridge.isExplicitUserPause = true
                    isMediaPlaying = false
                    releaseWakeLock()
                    updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
                    mediaActionListener?.onPauseMedia()
                    scheduleNotificationUpdate(force = true)
                }

                override fun onSkipToNext() {
                    mediaActionListener?.onSkipNextMedia()
                }

                override fun onSkipToPrevious() {
                    mediaActionListener?.onSkipPreviousMedia()
                }

                override fun onFastForward() {
                    mediaActionListener?.onSeekMedia(10)
                }

                override fun onRewind() {
                    mediaActionListener?.onSeekMedia(-10)
                }

                override fun onSeekTo(pos: Long) {
                    currentPositionMs = pos
                    updatePlaybackState(
                        if (isMediaPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
                    )
                    mediaActionListener?.onSeekToMedia(pos)
                    scheduleNotificationUpdate(force = false)
                }

                override fun onStop() {
                    isMediaPlaying = false
                    releaseWakeLock()
                    mediaActionListener?.onStopMedia()
                    stopForegroundCompat()
                    stopSelf()
                }
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val title = intent?.getStringExtra(EXTRA_TITLE)
        val artist = intent?.getStringExtra(EXTRA_ARTIST)
        val artworkUrl = intent?.getStringExtra(EXTRA_ARTWORK_URL)
        val position = intent?.getLongExtra(EXTRA_POSITION, currentPositionMs) ?: currentPositionMs
        val duration = intent?.getLongExtra(EXTRA_DURATION, currentDurationMs) ?: currentDurationMs

        currentPositionMs = position
        currentDurationMs = duration

        if (!title.isNullOrBlank()) currentTitle = title
        if (!artist.isNullOrBlank()) currentArtist = artist

        if (!artworkUrl.isNullOrBlank() && (artworkUrl != currentArtworkUrl || currentArtworkBitmap == null)) {
            currentArtworkUrl = artworkUrl
            loadArtworkAsync(artworkUrl)
        }

        when (action) {
            ACTION_PLAY -> {
                MediaPlaybackBridge.isExplicitUserPause = false
                isMediaPlaying = true
                acquireWakeLock()
                updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
                mediaActionListener?.onPlayMedia()
                startForegroundCompat(buildNotification())
            }
            ACTION_PAUSE -> {
                MediaPlaybackBridge.isExplicitUserPause = true
                isMediaPlaying = false
                releaseWakeLock()
                updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
                mediaActionListener?.onPauseMedia()
                startForegroundCompat(buildNotification())
            }
            ACTION_REWIND -> {
                mediaActionListener?.onSeekMedia(-10)
            }
            ACTION_FORWARD -> {
                mediaActionListener?.onSeekMedia(10)
            }
            ACTION_STOP -> {
                MediaPlaybackBridge.isExplicitUserPause = true
                isMediaPlaying = false
                releaseWakeLock()
                mediaActionListener?.onStopMedia()
                stopForegroundCompat()
                try {
                    notificationManager.cancel(NOTIFICATION_ID)
                } catch (_: Exception) {}
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_DISMISS -> {
                isMediaPlaying = false
                releaseWakeLock()
                stopForegroundCompat()
                try {
                    notificationManager.cancel(NOTIFICATION_ID)
                } catch (_: Exception) {}
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_STATE -> {
                val playing = intent.getBooleanExtra(EXTRA_IS_PLAYING, true)
                isMediaPlaying = playing
                if (playing) {
                    acquireWakeLock()
                } else {
                    releaseWakeLock()
                }
                updatePlaybackState(
                    if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
                )
                startForegroundCompat(buildNotification())
            }
            ACTION_UPDATE_PROGRESS -> {
                // Only update MediaSession playback state (seekbar position) — do NOT rebuild
                // or re-post the full notification. This prevents UI jank from binder IPC spam
                // on every timeupdate event (~250ms interval).
                updatePlaybackState(
                    if (isMediaPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
                )
                // Schedule a throttled notification refresh (max once per 5s for progress)
                scheduleNotificationUpdate(force = false)
            }
            else -> {
                // Initial start
                if (isMediaPlaying) {
                    acquireWakeLock()
                } else {
                    releaseWakeLock()
                }
                updatePlaybackState(
                    if (isMediaPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
                )
                startForegroundCompat(buildNotification())
            }
        }

        // Never let the system resurrect an empty media notification after a process kill.
        return START_NOT_STICKY
    }

    /**
     * Throttled notification update dispatcher.
     * - force=true: post update immediately (play/pause state change).
     * - force=false: only post if 5+ seconds have elapsed since last update (progress tick).
     * This eliminates the main cause of UI lag: rapid-fire binder IPC to NotificationManager
     * triggered by every timeupdate JS event.
     */
    private fun scheduleNotificationUpdate(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (force) {
            mainHandler.removeCallbacks(notificationUpdateRunnable)
            notificationUpdatePending = false
            lastNotificationUpdateMs = now
            doUpdateNotification()
            return
        }
        // Throttle: only refresh notification at most once every 5 seconds for progress
        val elapsed = now - lastNotificationUpdateMs
        if (elapsed >= NOTIFICATION_THROTTLE_MS) {
            mainHandler.removeCallbacks(notificationUpdateRunnable)
            notificationUpdatePending = false
            lastNotificationUpdateMs = now
            doUpdateNotification()
        } else if (!notificationUpdatePending) {
            notificationUpdatePending = true
            mainHandler.postDelayed(notificationUpdateRunnable, NOTIFICATION_THROTTLE_MS - elapsed)
        }
    }

    private val notificationUpdateRunnable = Runnable {
        notificationUpdatePending = false
        lastNotificationUpdateMs = SystemClock.elapsedRealtime()
        doUpdateNotification()
    }

    private fun doUpdateNotification() {
        try {
            val n = buildNotification()
            // Always call startForeground to guarantee the notification stays attached to
            // the foreground service and won't be dismissed by the OS on newer Android versions.
            startForegroundCompat(n)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update media notification", e)
        }
    }

    private fun loadArtworkAsync(urlStr: String) {
        artworkJob?.cancel()
        artworkJob = serviceScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                try {
                    val original = if (urlStr.startsWith("data:image/", ignoreCase = true)) {
                        val commaIndex = urlStr.indexOf(',')
                        if (commaIndex != -1) {
                            val base64Data = urlStr.substring(commaIndex + 1)
                            val decodedBytes = android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT)
                            BitmapFactory.decodeByteArray(decodedBytes, 0, decodedBytes.size)
                        } else null
                    } else {
                        val url = URL(urlStr)
                        val conn = (url.openConnection() as HttpURLConnection).apply {
                            connectTimeout = 4000
                            readTimeout = 4000
                            doInput = true
                        }
                        conn.connect()
                        val input = conn.inputStream
                        val decoded = BitmapFactory.decodeStream(input)
                        input.close()
                        conn.disconnect()
                        decoded
                    }

                    // Scale down to max 512x512 to preserve memory
                    if (original != null && (original.width > 512 || original.height > 512)) {
                        val maxDim = maxOf(original.width, original.height)
                        val factor = 512f / maxDim
                        Bitmap.createScaledBitmap(
                            original,
                            (original.width * factor).toInt(),
                            (original.height * factor).toInt(),
                            true
                        )
                    } else {
                        original
                    }
                } catch (_: Exception) {
                    null
                }
            }
            if (bitmap != null) {
                currentArtworkBitmap = bitmap
                cachedArtworkBitmap = null // invalidate cache so next build picks it up
                updatePlaybackState(
                    if (isMediaPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
                )
                scheduleNotificationUpdate(force = true)
            }
        }
    }

    private fun updatePlaybackState(state: Int) {
        val actions = PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_FAST_FORWARD or
                PlaybackStateCompat.ACTION_REWIND or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                PlaybackStateCompat.ACTION_SEEK_TO or
                PlaybackStateCompat.ACTION_STOP

        val speed = if (state == PlaybackStateCompat.STATE_PLAYING) 1.0f else 0.0f

        mediaSession.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(state, currentPositionMs, speed, SystemClock.elapsedRealtime())
                .build()
        )

        val metadataBuilder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, currentTitle)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, currentArtist)

        if (currentDurationMs > 0) {
            metadataBuilder.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, currentDurationMs)
        }

        // Use cached artwork to avoid repeated BitmapFactory.decodeResource calls
        val art = currentArtworkBitmap ?: getFallbackIcon()

        if (art != null) {
            metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
            metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, art)
        }

        mediaSession.setMetadata(metadataBuilder.build())
    }

    private fun getMediaPendingIntent(requestCode: Int, actionName: String): PendingIntent {
        val intent = Intent(this, MediaPlaybackService::class.java).apply { action = actionName }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }

    private fun buildNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val rewindIntent = getMediaPendingIntent(1, ACTION_REWIND)

        val playPauseAction = if (isMediaPlaying) {
            val pauseIntent = getMediaPendingIntent(2, ACTION_PAUSE)
            NotificationCompat.Action.Builder(R.drawable.ic_pause, "Pause", pauseIntent).build()
        } else {
            val playIntent = getMediaPendingIntent(5, ACTION_PLAY)
            NotificationCompat.Action.Builder(R.drawable.ic_play_arrow, "Play", playIntent).build()
        }

        val forwardIntent = getMediaPendingIntent(3, ACTION_FORWARD)
        val stopIntent = getMediaPendingIntent(4, ACTION_STOP)

        // Use cached or current artwork, fallback to lazy-decoded launcher icon
        val largeIcon = currentArtworkBitmap ?: getFallbackIcon()

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_play_circle)
            .setLargeIcon(largeIcon)
            .setContentTitle(currentTitle)
            .setContentText(currentArtist)
            .setContentIntent(contentPendingIntent)
            .setDeleteIntent(stopIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(isMediaPlaying)
            .setSilent(true)                                          // No sound/vibration on update
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)       // Correct category for media
            .setColorized(false)
            .addAction(R.drawable.ic_fast_rewind, "Rewind 10s", rewindIntent)
            .addAction(playPauseAction)
            .addAction(R.drawable.ic_fast_forward, "Forward 10s", forwardIntent)
            .addAction(R.drawable.ic_close, "Close", stopIntent)
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
                    .setShowCancelButton(false)
            )
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)         // Bumped from LOW for visibility
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground service", e)
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
        try {
            notificationManager.cancel(NOTIFICATION_ID)
        } catch (_: Exception) {}
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(60 * 60 * 1000L) // 60 min safety timeout
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        } catch (_: Exception) {}
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        try {
            val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(applicationContext)
            if (prefs.isClearOnExitEnabled) {
                prefs.hasPendingExitClearance = true
                com.onyx.browser.privacy.ClearDataOnExitHelper.clearAllBrowsingDataSync(applicationContext)
                prefs.hasPendingExitClearance = false
            }
            isMediaPlaying = false
            isServiceRunning = false
            releaseWakeLock()
            stopForegroundCompat()
            stopSelf()
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        super.onDestroy()
        isServiceRunning = false
        mainHandler.removeCallbacks(notificationUpdateRunnable)
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: Exception) {}
        artworkJob?.cancel()
        currentArtworkBitmap = null
        fallbackIcon = null
        releaseWakeLock()
        isMediaPlaying = false
        stopForegroundCompat()
        try {
            notificationManager.cancel(NOTIFICATION_ID)
        } catch (_: Exception) {}
        try {
            mediaSession.isActive = false
            mediaSession.release()
        } catch (_: Exception) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "MediaPlaybackService"
        const val CHANNEL_ID = "onyx_media_playback_channel"
        const val NOTIFICATION_ID = 4040

        // Throttle progress-triggered notification rebuilds to once every 5 seconds
        private const val NOTIFICATION_THROTTLE_MS = 5000L

        const val ACTION_PLAY = "com.onyx.browser.action.MEDIA_PLAY"
        const val ACTION_PAUSE = "com.onyx.browser.action.MEDIA_PAUSE"
        const val ACTION_REWIND = "com.onyx.browser.action.MEDIA_REWIND"
        const val ACTION_FORWARD = "com.onyx.browser.action.MEDIA_FORWARD"
        const val ACTION_STOP = "com.onyx.browser.action.MEDIA_STOP"
        const val ACTION_DISMISS = "com.onyx.browser.action.MEDIA_DISMISS"
        const val ACTION_UPDATE_STATE = "com.onyx.browser.action.MEDIA_UPDATE_STATE"
        const val ACTION_UPDATE_PROGRESS = "com.onyx.browser.action.MEDIA_UPDATE_PROGRESS"

        const val EXTRA_TITLE = "extra_media_title"
        const val EXTRA_ARTIST = "extra_media_artist"
        const val EXTRA_ARTWORK_URL = "extra_media_artwork_url"
        const val EXTRA_IS_PLAYING = "extra_is_playing"
        const val EXTRA_POSITION = "extra_media_position"
        const val EXTRA_DURATION = "extra_media_duration"

        @Volatile var isServiceRunning: Boolean = false
        @Volatile var isMediaPlaying: Boolean = false
        @Volatile var currentTitle: String = "Web Media"
        @Volatile var currentArtist: String = "Manta Browser"
        @Volatile var currentArtworkUrl: String? = null
        @Volatile var currentArtworkBitmap: Bitmap? = null
        @Volatile var currentPositionMs: Long = 0L
        @Volatile var currentDurationMs: Long = 0L

        var mediaActionListener: MediaActionListener? = null

        /**
         * Sends a command to the service. A running service is already foreground, so a plain
         * startService() is used; startForegroundService() is only needed for the first start.
         * This avoids ForegroundServiceStartNotAllowedException on Android 12+ when playlist
         * updates arrive while the app is in the background.
         */
        private fun dispatch(context: Context, intent: Intent) {
            if (isServiceRunning || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                context.startService(intent)
            } else {
                context.startForegroundService(intent)
                isServiceRunning = true
            }
        }

        fun start(
            context: Context,
            title: String,
            artist: String,
            artworkUrl: String? = null,
            positionMs: Long = 0L,
            durationMs: Long = 0L,
            isPlaying: Boolean = true
        ) {
            currentTitle = title.ifBlank { "Web Media" }
            currentArtist = artist.ifBlank { "Manta Browser" }
            currentArtworkUrl = artworkUrl
            currentPositionMs = positionMs
            currentDurationMs = durationMs
            isMediaPlaying = isPlaying

            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                putExtra(EXTRA_TITLE, currentTitle)
                putExtra(EXTRA_ARTIST, currentArtist)
                putExtra(EXTRA_ARTWORK_URL, currentArtworkUrl)
                putExtra(EXTRA_POSITION, currentPositionMs)
                putExtra(EXTRA_DURATION, currentDurationMs)
                putExtra(EXTRA_IS_PLAYING, isPlaying)
            }
            try {
                dispatch(context, intent)
            } catch (e: Exception) {
                Log.e(TAG, "Error starting MediaPlaybackService", e)
            }
        }

        fun updateState(
            context: Context,
            isPlaying: Boolean,
            positionMs: Long = currentPositionMs,
            durationMs: Long = currentDurationMs,
            title: String? = null,
            artist: String? = null,
            artworkUrl: String? = null
        ) {
            isMediaPlaying = isPlaying
            currentPositionMs = positionMs
            currentDurationMs = durationMs
            if (!title.isNullOrBlank()) currentTitle = title
            if (!artist.isNullOrBlank()) currentArtist = artist
            if (!artworkUrl.isNullOrBlank()) currentArtworkUrl = artworkUrl

            if (!isServiceRunning && !isPlaying) {
                return
            }

            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                action = ACTION_UPDATE_STATE
                putExtra(EXTRA_IS_PLAYING, isPlaying)
                putExtra(EXTRA_TITLE, currentTitle)
                putExtra(EXTRA_ARTIST, currentArtist)
                putExtra(EXTRA_ARTWORK_URL, currentArtworkUrl)
                putExtra(EXTRA_POSITION, currentPositionMs)
                putExtra(EXTRA_DURATION, currentDurationMs)
            }
            try {
                dispatch(context, intent)
            } catch (e: Exception) {
                Log.e(TAG, "Error updating MediaPlaybackService state", e)
            }
        }

        fun updateProgress(context: Context, positionMs: Long, durationMs: Long) {
            currentPositionMs = positionMs
            currentDurationMs = durationMs

            if (!isServiceRunning) return

            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                action = ACTION_UPDATE_PROGRESS
                putExtra(EXTRA_POSITION, positionMs)
                putExtra(EXTRA_DURATION, durationMs)
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {}
        }

        fun updateMetadata(
            context: Context,
            title: String,
            artist: String,
            artworkUrl: String?,
            positionMs: Long,
            durationMs: Long
        ) {
            currentTitle = title
            currentArtist = artist
            currentArtworkUrl = artworkUrl
            currentPositionMs = positionMs
            currentDurationMs = durationMs

            if (!isServiceRunning && !isMediaPlaying) return

            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                action = ACTION_UPDATE_STATE
                putExtra(EXTRA_IS_PLAYING, isMediaPlaying)
                putExtra(EXTRA_TITLE, currentTitle)
                putExtra(EXTRA_ARTIST, currentArtist)
                putExtra(EXTRA_ARTWORK_URL, currentArtworkUrl)
                putExtra(EXTRA_POSITION, currentPositionMs)
                putExtra(EXTRA_DURATION, currentDurationMs)
            }
            try {
                dispatch(context, intent)
            } catch (_: Exception) {}
        }

        fun stop(context: Context) {
            isMediaPlaying = false
            isServiceRunning = false
            currentArtworkBitmap = null
            currentTitle = "Web Media"
            currentArtist = "Manta Browser"
            currentArtworkUrl = null
            currentPositionMs = 0L
            currentDurationMs = 0L

            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                try {
                    context.stopService(intent)
                } catch (_: Exception) {}
            }
            try {
                context.stopService(Intent(context, MediaPlaybackService::class.java))
            } catch (_: Exception) {}
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                nm?.cancel(NOTIFICATION_ID)
            } catch (_: Exception) {}
        }

        fun stopNotificationOnly(context: Context) {
            isMediaPlaying = false
            currentArtworkBitmap = null

            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                action = ACTION_DISMISS
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                try {
                    context.stopService(intent)
                } catch (_: Exception) {}
            }
            try {
                context.stopService(Intent(context, MediaPlaybackService::class.java))
            } catch (_: Exception) {}
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                nm?.cancel(NOTIFICATION_ID)
            } catch (_: Exception) {}
        }
    }
}
