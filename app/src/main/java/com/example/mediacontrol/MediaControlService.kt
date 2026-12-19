package com.example.mediacontrol

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.support.v4.media.session.MediaSessionCompat
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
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
    private var panelArtSource: Bitmap? = null
    private var panelArtCache: Bitmap? = null
    private var placeholderCache: Bitmap? = null
    private var cachedNight = false
    private val buttonCache = HashMap<Int, Bitmap>()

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
                updatePanelNotification()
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
                    updatePanelNotification()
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
                updatePanelNotification()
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
        getSystemService(NotificationManager::class.java).cancel(PANEL_NOTIFICATION_ID)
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

    /**
     * 系统在暂停或没有播放器时会收起媒体卡片，这时补一条普通常驻面板，
     * 保证锁屏上始终有可操作的上一曲/播放/下一曲/定时按键。
     */
    private fun updatePanelNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        if (AppState.isPlaying.value) {
            manager.cancel(PANEL_NOTIFICATION_ID)
        } else {
            manager.notify(PANEL_NOTIFICATION_ID, buildPanelNotification())
        }
    }

    private fun buildNotification(): Notification {
        val track = AppState.track.value
        val playing = AppState.isPlaying.value
        val remaining = (AppState.timerEndAt.value - System.currentTimeMillis()).coerceAtLeast(0L)

        val title = track.title.ifBlank { getString(R.string.no_player_title) }
        val artist = track.artist.ifBlank { getString(R.string.no_player_text) }
        val text = if (remaining > 0L) {
            getString(R.string.notification_text_with_timer, artist, formatRemaining(remaining))
        } else {
            artist
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setLargeIcon(currentArtBitmap())
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(activityPendingIntent())
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(MediaSessionCompat.Token.fromToken(session.sessionToken))
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .addAction(
                R.drawable.ic_prev,
                getString(R.string.action_previous),
                servicePendingIntent(ACTION_PREVIOUS)
            )
            .addAction(
                if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                getString(if (playing) R.string.action_pause else R.string.action_play),
                servicePendingIntent(if (playing) ACTION_PAUSE else ACTION_PLAY)
            )
            .addAction(
                R.drawable.ic_next,
                getString(R.string.action_next),
                servicePendingIntent(ACTION_NEXT)
            )
            .addAction(
                R.drawable.ic_timer,
                getString(R.string.action_timer),
                servicePendingIntent(ACTION_CYCLE_TIMER)
            )
            .build()
    }

    private fun buildPanelNotification(): Notification {
        val track = AppState.track.value
        val playing = AppState.isPlaying.value
        val remaining = (AppState.timerEndAt.value - System.currentTimeMillis()).coerceAtLeast(0L)

        val night = isNightMode()
        if (night != cachedNight) {
            cachedNight = night
            buttonCache.clear()
            placeholderCache = null
        }

        val title = track.title.ifBlank { getString(R.string.no_player_title) }
        val artist = track.artist.ifBlank { getString(R.string.no_player_text) }
        val timerText = if (remaining > 0L) {
            getString(R.string.notification_timer_line, formatRemaining(remaining))
        } else {
            null
        }

        val views = RemoteViews(packageName, R.layout.notification_media).apply {
            setTextViewText(R.id.txt_title, title)
            setTextColor(R.id.txt_title, if (night) Color.WHITE else COLOR_TEXT_DAY)
            setTextViewText(R.id.txt_artist, artist)
            setTextColor(
                R.id.txt_artist,
                if (night) COLOR_TEXT_NIGHT_SECONDARY else COLOR_TEXT_DAY_SECONDARY
            )
            if (timerText != null) {
                setViewVisibility(R.id.txt_timer, View.VISIBLE)
                setTextViewText(R.id.txt_timer, timerText)
            } else {
                setViewVisibility(R.id.txt_timer, View.GONE)
            }
            setTextColor(R.id.txt_timer, if (night) COLOR_ACCENT_NIGHT else COLOR_ACCENT_DAY)
            setImageViewBitmap(R.id.img_art, panelArtBitmap(night))
            setImageViewBitmap(R.id.btn_previous, buttonBitmap(R.drawable.ic_prev, night, false))
            setImageViewBitmap(
                R.id.btn_play_pause,
                buttonBitmap(if (playing) R.drawable.ic_pause else R.drawable.ic_play, night, false)
            )
            setImageViewBitmap(R.id.btn_next, buttonBitmap(R.drawable.ic_next, night, false))
            setImageViewBitmap(R.id.btn_timer, buttonBitmap(R.drawable.ic_timer, night, true))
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
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(activityPendingIntent())
            .build()
    }

    private fun isNightMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun currentArtBitmap(): Bitmap? {
        val art = AppState.track.value.art
        if (art !== artSource) {
            artSource = art
            artCache = art?.let { squareArt(it, ART_MAX_PX) }
        }
        return artCache
    }

    private fun panelArtBitmap(night: Boolean): Bitmap {
        val art = AppState.track.value.art
        if (art !== panelArtSource) {
            panelArtSource = art
            panelArtCache = art?.let { squareArt(it, PANEL_ART_MAX_PX) }
        }
        return panelArtCache ?: placeholderArt(night)
    }

    private fun squareArt(source: Bitmap, maxPx: Int): Bitmap {
        val side = minOf(source.width, source.height)
        val square = Bitmap.createBitmap(
            source,
            (source.width - side) / 2,
            (source.height - side) / 2,
            side,
            side
        )
        return if (side > maxPx) {
            Bitmap.createScaledBitmap(square, maxPx, maxPx, true)
        } else {
            square
        }
    }

    private fun buttonBitmap(iconRes: Int, night: Boolean, accent: Boolean): Bitmap {
        val key = iconRes * 4 + (if (night) 1 else 0) + (if (accent) 2 else 0)
        buttonCache[key]?.let { return it }

        val size = (BUTTON_SIZE_DP * resources.displayMetrics.density).toInt()
            .coerceAtMost(BUTTON_MAX_PX)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawCircle(
            size / 2f,
            size / 2f,
            size / 2f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (night) COLOR_CIRCLE_NIGHT else COLOR_CIRCLE_DAY
            }
        )
        val icon = ContextCompat.getDrawable(this, iconRes)?.mutate()
        if (icon != null) {
            icon.setTint(
                when {
                    accent && night -> COLOR_ACCENT_NIGHT
                    accent -> COLOR_ACCENT_DAY
                    night -> Color.WHITE
                    else -> COLOR_TEXT_DAY
                }
            )
            val inset = (size * BUTTON_ICON_INSET).toInt()
            icon.setBounds(inset, inset, size - inset, size - inset)
            icon.draw(canvas)
        }
        buttonCache[key] = bitmap
        return bitmap
    }

    private fun placeholderArt(night: Boolean): Bitmap {
        placeholderCache?.let { return it }

        val size = (PANEL_ART_SIZE_DP * resources.displayMetrics.density).toInt()
            .coerceAtMost(PANEL_ART_MAX_PX)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(if (night) COLOR_CIRCLE_NIGHT else COLOR_CIRCLE_DAY)
        val icon = ContextCompat.getDrawable(this, R.drawable.ic_notification)?.mutate()
        if (icon != null) {
            icon.setTint(if (night) Color.WHITE else COLOR_TEXT_DAY)
            val inset = (size * 0.28f).toInt()
            icon.setBounds(inset, inset, size - inset, size - inset)
            icon.draw(canvas)
        }
        placeholderCache = bitmap
        return bitmap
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
        private const val PANEL_NOTIFICATION_ID = 1003
        private const val SESSION_TAG = "MediaControlSession"
        private const val DEFAULT_SECONDS = 60 * 60
        private const val ALARM_REQUEST_CODE = 2001
        private const val ART_MAX_PX = 320
        private const val PANEL_ART_SIZE_DP = 72f
        private const val PANEL_ART_MAX_PX = 144
        private const val BUTTON_SIZE_DP = 48f
        private const val BUTTON_MAX_PX = 120
        private const val BUTTON_ICON_INSET = 0.22f
        private const val WAKE_LOCK_TIMEOUT = 4L * 60L * 60L * 1000L

        private const val COLOR_TEXT_DAY = 0xFF1F1F1F.toInt()
        private const val COLOR_TEXT_DAY_SECONDARY = 0x99000000.toInt()
        private const val COLOR_TEXT_NIGHT_SECONDARY = 0xB3FFFFFF.toInt()
        private const val COLOR_ACCENT_DAY = 0xFF1A73E8.toInt()
        private const val COLOR_ACCENT_NIGHT = 0xFF8AB4F8.toInt()
        private const val COLOR_CIRCLE_DAY = 0x14000000
        private const val COLOR_CIRCLE_NIGHT = 0x26FFFFFF
    }
}
