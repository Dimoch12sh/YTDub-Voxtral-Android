package com.ytdub.voxtral

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.service.notification.NotificationListenerService

object MediaTracker {
    @Volatile var activePackage: String = ""
    @Volatile var title: String = ""
    @Volatile var state: Int = PlaybackState.STATE_NONE
    @Volatile var posMs: Long = 0L
    @Volatile var updateElapsedMs: Long = 0L
    @Volatile var speed: Float = 1.0f
    @Volatile var durationMs: Long = 0L

    fun isPlaying(): Boolean = state == PlaybackState.STATE_PLAYING

    fun getCurrentPositionSec(): Double {
        val elapsed = if (isPlaying() && updateElapsedMs > 0L) {
            ((SystemClock.elapsedRealtime() - updateElapsedMs) * speed).toLong()
        } else 0L
        return ((posMs + elapsed).coerceAtLeast(0L)) / 1000.0
    }

    fun updateFromController(controller: MediaController?) {
        if (controller == null) return
        val pkg = controller.packageName ?: return
        activePackage = pkg
        val pb = controller.playbackState
        if (pb != null) {
            state = pb.state
            posMs = pb.position
            updateElapsedMs = if (pb.lastPositionUpdateTime > 0L) pb.lastPositionUpdateTime else SystemClock.elapsedRealtime()
            speed = if (pb.playbackSpeed > 0f) pb.playbackSpeed else 1.0f
        }
        val md = controller.metadata
        if (md != null) {
            title = md.getString(MediaMetadata.METADATA_KEY_TITLE) ?: title
            durationMs = md.getLong(MediaMetadata.METADATA_KEY_DURATION)
        }
    }
}

class YouTubeMediaListener : NotificationListenerService() {

    private val ytPackages = setOf(
        "com.google.android.youtube",
        "app.revanced.android.youtube",
        "com.google.android.apps.youtube.music"
    )

    private var activeController: MediaController? = null

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            MediaTracker.updateFromController(activeController)
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            MediaTracker.updateFromController(activeController)
        }
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        pickController(controllers)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val comp = ComponentName(this, YouTubeMediaListener::class.java)
            msm.addOnActiveSessionsChangedListener(sessionsListener, comp)
            pickController(msm.getActiveSessions(comp))
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        try { activeController?.unregisterCallback(callback) } catch (_: Exception) {}
        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            msm.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun pickController(controllers: List<MediaController>?) {
        val chosen = controllers?.firstOrNull { it.packageName in ytPackages } ?: return
        if (activeController?.sessionToken == chosen.sessionToken) {
            MediaTracker.updateFromController(chosen)
            return
        }
        try { activeController?.unregisterCallback(callback) } catch (_: Exception) {}
        activeController = chosen
        chosen.registerCallback(callback)
        MediaTracker.updateFromController(chosen)
    }
}
