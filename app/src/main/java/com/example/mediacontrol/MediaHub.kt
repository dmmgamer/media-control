package com.example.mediacontrol

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper

class MediaHub(context: Context) {

    private val appContext = context.applicationContext
    private val sessionManager = appContext.getSystemService(MediaSessionManager::class.java)
    private val listenerComponent = ComponentName(appContext, MediaNotificationListener::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var target: MediaController? = null

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = publish()

        override fun onPlaybackStateChanged(state: PlaybackState?) = publish()

        override fun onSessionDestroyed() {
            detach()
            publish()
        }
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { refresh() }

    fun start() {
        refresh()
        try {
            sessionManager.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent)
        } catch (_: SecurityException) {
            // 未授予通知使用权时 getActiveSessions 同样不可用，界面会提示授权
        }
    }

    fun stop() {
        detach()
        try {
            sessionManager.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: SecurityException) {
        }
    }

    private fun refresh() {
        val sessions = try {
            sessionManager.getActiveSessions(listenerComponent)
        } catch (_: SecurityException) {
            emptyList()
        }
        val picked = sessions.firstOrNull { it.packageName == NETEASE_PACKAGE }
            ?: sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: sessions.firstOrNull()
        if (picked != null && picked.sessionToken != target?.sessionToken) {
            detach()
            target = picked
            picked.registerCallback(controllerCallback, mainHandler)
        }
        publish()
    }

    private fun detach() {
        target?.unregisterCallback(controllerCallback)
        target = null
    }

    private fun publish() {
        val controller = target
        if (controller == null) {
            AppState.updateTrack(TrackInfo())
            AppState.updatePlaying(false)
            return
        }
        val metadata = controller.metadata
        AppState.updateTrack(
            TrackInfo(
                title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
                artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(),
                album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty(),
                art = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                    ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            )
        )
        AppState.updatePlaying(controller.playbackState?.state == PlaybackState.STATE_PLAYING)
    }

    fun play() {
        target?.transportControls?.play()
    }

    fun pause() {
        target?.transportControls?.pause()
    }

    fun next() {
        target?.transportControls?.skipToNext()
    }

    fun previous() {
        target?.transportControls?.skipToPrevious()
    }

    companion object {
        private const val NETEASE_PACKAGE = "com.netease.cloudmusic"
    }
}
