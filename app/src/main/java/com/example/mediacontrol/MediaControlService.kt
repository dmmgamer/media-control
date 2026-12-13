package com.example.mediacontrol

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MediaControlService : Service() {

    private lateinit var hub: MediaHub
    private lateinit var session: MediaSession

    private var artSource: Bitmap? = null
    private var artCache: Bitmap? = null

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MediaControl:SleepTimer")
    }

    private val ticker = object : Runnable {
        override fun run() {
            val endAt = AppState.timerEndAt.value
            if (endAt == 0L) return
            if (System.currentTimeMillis() >= endAt) {
                pausePlayback()
                applyTimer(0L)
            } else {
                updateNotification()
                handler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        hub = MediaHub(this).also { it.start() }
        session = MediaSession(this, SESSION_TAG).apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = hub.play()
                override fun onPause() = hub.pause()
                override fun onSkipToNext() = hub.next()
                override fun onSkipToPrevious() = hub.previous()
                override fun onStop() = hub.pause()
            })
            setSessionActivity(activityPendingIntent())
            isActive = true
        }
        AppState.updateServiceRunning(true)
        startForegroundCompat(buildNotification())

        val savedEndAt = prefs.getLong(KEY_TIMER_END_AT, 0L)
        if (savedEndAt > System.currentTimeMillis()) {
            applyTimer(savedEndAt, prefs.getInt(KEY_TIMER_PRESET, 0))
        } else {
            applyTimer(0L)
        }

        scope.launch {
            combine(AppState.track, AppState.isPlaying) { track, playing -> track to playing }
                .collect { (track, playing) ->
                    session.setMetadata(buildMetadata(track))
                    session.setPlaybackState(buildPlaybackState(playing))
                    updateNotification()
                }
        }

        scope.launch {
            AppState.timerEndAt.collect { endAt ->
                handler.removeCallbacks(ticker)
                if (endAt > 0L) {
                    acquireWakeLock()
                    handler.post(ticker)
                } else {
                    releaseWakeLock()
                }
                updateNotification()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (val action = intent?.action) {
            ACTION_PLAY -> hub.play()
            ACTION_PAUSE -> hub.pause()
            ACTION_PLAY_PAUSE -> if (AppState.isPlaying.value) hub.pause() else hub.play()
            ACTION_NEXT -> hub.next()
            ACTION_PREVIOUS -> hub.previous()
            ACTION_START_TIMER -> {
                val seconds = intent?.getIntExtra(EXTRA_SECONDS, DEFAULT_SECONDS) ?: DEFAULT_SECONDS
                applyTimer(System.currentTimeMillis() + seconds * 1000L)
            }
            ACTION_CYCLE_TIMER -> {
                val next = when (prefs.getInt(KEY_TIMER_PRESET, 0)) {
                    60 -> 120
                    120 -> 160
                    160 -> 0
                    else -> 60
                }
                if (next == 0) {
                    applyTimer(0L)
                } else {
                    applyTimer(System.currentTimeMillis() + next * 60_000L, next)
                }
            }
            ACTION_TIMER_EXPIRE -> {
                pausePlayback()
                applyTimer(0L)
            }
            ACTION_CANCEL_TIMER -> applyTimer(0L)
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        startForegroundCompat(buildNotification())
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        releaseWakeLock()
        applyTimer(0L)
        scope.cancel()
        hub.stop()
        session.isActive = false
        session.release()
        AppState.updateServiceRunning(false)
        super.onDestroy()
    }

    private fun pausePlayback() {
        hub.refresh()
        hub.pause()
    }

    private fun applyTimer(endAt: Long, presetMinutes: Int = 0) {
        AppState.updateTimerEndAt(endAt)
        prefs.edit()
            .putLong(KEY_TIMER_END_AT, endAt)
            .putInt(KEY_TIMER_PRESET, presetMinutes)
            .apply()
        scheduleAlarm(endAt)
    }

    private fun scheduleAlarm(endAt: Long) {
        val alarmManager = getSystemService(AlarmManager::class.java)
        val operation = PendingIntent.getBroadcast(
            this,
            ALARM_REQUEST_CODE,
            Intent(this, TimerAlarmReceiver::class.java).setAction(ACTION_TIMER_EXPIRE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (endAt > 0L) {
            alarmManager.setAlarmClock(
                AlarmManager.AlarmClockInfo(endAt, activityPendingIntent()),
                operation
            )
        } else {
            alarmManager.cancel(operation)
        }
    }

    private fun acquireWakeLock() {
        if (!wakeLock.isHeld) {
            wakeLock.acquire(WAKE_LOCK_TIMEOUT)
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock.isHeld) {
            wakeLock.release()
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun startForegroundCompat(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val track = AppState.track.value
        val playing = AppState.isPlaying.value
        val remaining = (AppState.timerEndAt.value - System.currentTimeMillis()).coerceAtLeast(0L)

        val title = track.title.ifBlank { getString(R.string.no_player_title) }
        val artist = track.artist.ifBlank { getString(R.string.no_player_text) }

        val views = RemoteViews(packageName, R.layout.notification_media).apply {
            setTextViewText(R.id.txt_title, title)
            setTextViewText(R.id.txt_artist, artist)
            if (remaining > 0L) {
                setViewVisibility(R.id.txt_timer, View.VISIBLE)
                setTextViewText(
                    R.id.txt_timer,
                    getString(R.string.notification_timer_line, formatRemaining(remaining))
                )
            } else {
                setViewVisibility(R.id.txt_timer, View.GONE)
            }
            val art = track.art
            if (art !== artSource) {
                artSource = art
                artCache = art?.let { notificationArt(it) }
            }
            val scaled = artCache
            if (scaled != null) {
                setImageViewBitmap(R.id.img_art, scaled)
            } else {
                setImageViewResource(R.id.img_art, R.drawable.ic_notification)
            }
            setImageViewResource(
                R.id.btn_play_pause,
                if (playing) R.drawable.ic_pause else R.drawable.ic_play
            )
            setOnClickPendingIntent(R.id.btn_previous, servicePendingIntent(ACTION_PREVIOUS))
            setOnClickPendingIntent(
                R.id.btn_play_pause,
                servicePendingIntent(if (playing) ACTION_PAUSE else ACTION_PLAY)
            )
            setOnClickPendingIntent(R.id.btn_next, servicePendingIntent(ACTION_NEXT))
            setOnClickPendingIntent(R.id.btn_timer, servicePendingIntent(ACTION_CYCLE_TIMER))
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(artist)
            .setCustomContentView(views)
            .setCustomBigContentView(views)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(activityPendingIntent())
            .build()
    }

    private fun notificationArt(source: Bitmap): Bitmap {
        val side = minOf(source.width, source.height)
        val square = Bitmap.createBitmap(
            source,
            (source.width - side) / 2,
            (source.height - side) / 2,
            side,
            side
        )
        return if (side > ART_SIZE_PX) {
            Bitmap.createScaledBitmap(square, ART_SIZE_PX, ART_SIZE_PX, true)
        } else {
            square
        }
    }

    private fun buildMetadata(track: TrackInfo): MediaMetadata {
        val builder = MediaMetadata.Builder()
            .putString(
                MediaMetadata.METADATA_KEY_TITLE,
                track.title.ifBlank { getString(R.string.no_player_title) }
            )
            .putString(MediaMetadata.METADATA_KEY_ARTIST, track.artist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, track.album)
        track.art?.let { builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
        return builder.build()
    }

    private fun buildPlaybackState(playing: Boolean): PlaybackState =
        PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_STOP
            )
            .setState(
                if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                0L,
                1f
            )
            .build()

    private fun servicePendingIntent(action: String): PendingIntent =
        PendingIntent.getService(
            this,
            action.hashCode(),
            Intent(this, MediaControlService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun activityPendingIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    companion object {
        const val ACTION_PLAY = "com.example.mediacontrol.PLAY"
        const val ACTION_PAUSE = "com.example.mediacontrol.PAUSE"
        const val ACTION_PLAY_PAUSE = "com.example.mediacontrol.PLAY_PAUSE"
        const val ACTION_NEXT = "com.example.mediacontrol.NEXT"
        const val ACTION_PREVIOUS = "com.example.mediacontrol.PREVIOUS"
        const val ACTION_START_TIMER = "com.example.mediacontrol.START_TIMER"
        const val ACTION_CYCLE_TIMER = "com.example.mediacontrol.CYCLE_TIMER"
        const val ACTION_TIMER_EXPIRE = "com.example.mediacontrol.TIMER_EXPIRE"
        const val ACTION_CANCEL_TIMER = "com.example.mediacontrol.CANCEL_TIMER"
        const val ACTION_STOP = "com.example.mediacontrol.STOP"
        const val EXTRA_SECONDS = "seconds"

        const val PREFS_NAME = "media_control_prefs"
        const val KEY_TIMER_END_AT = "timer_end_at"
        const val KEY_TIMER_PRESET = "timer_preset_minutes"

        private const val CHANNEL_ID = "media_control"
        private const val NOTIFICATION_ID = 1001
        private const val SESSION_TAG = "MediaControlSession"
        private const val DEFAULT_SECONDS = 60 * 60
        private const val ALARM_REQUEST_CODE = 2001
        private const val ART_SIZE_PX = 256
        private const val WAKE_LOCK_TIMEOUT = 4L * 60L * 60L * 1000L
    }
}
