package com.ytdub.voxtral

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors

class OverlayDubService : Service() {

    companion object {
        const val EXTRA_VIDEO_ID = "video_id"
        const val CHANNEL_ID = "ytdub_overlay_ch"
        const val NOTIF_ID = 4201
    }

    private lateinit var wm: WindowManager
    private lateinit var audioManager: AudioManager
    private lateinit var prefs: SharedPreferences

    private var bubbleView: TextView? = null
    private var subView: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioPool = Executors.newFixedThreadPool(6)

    private var mediaPlayer: MediaPlayer? = null
    private var focusRequest: AudioFocusRequest? = null
    private var dubActive = true
    private var currentVideoId = ""
    @Volatile private var cues: List<DubCue> = emptyList()
    private val audioReady = mutableSetOf<Int>()
    private val audioDurations = mutableMapOf<Int, Double>()
    private val ttsInFlight = mutableSetOf<Int>()
    private var lastCueIdx = -1
    private var stoppedForCueIdx = -1

    private val syncRunnable = object : Runnable {
        override fun run() {
            if (dubActive) tickSync()
            mainHandler.postDelayed(this, 250L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        prefs = getSharedPreferences("ytdub_voxtral", MODE_PRIVATE)
        createChannel()
        startForeground(NOTIF_ID, buildNotif("YT Dub Voxtral — Bubble готовий"))
        showOverlay()
        mainHandler.post(syncRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val vid = intent?.getStringExtra(EXTRA_VIDEO_ID)?.trim().orEmpty()
        if (vid.isNotEmpty() && vid != currentVideoId) {
            loadVideo(vid)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(syncRunnable)
        stopAudioAndReleaseFocus()
        ioPool.shutdownNow()
        try { bubbleView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { subView?.let { wm.removeView(it) } } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "YT Dub Bubble", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
    }

    private fun buildNotif(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("YT Dub Voxtral")
            .setContentText(text)
            .setOngoing(true)
            .build()

    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlay() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        // Draggable Bubble
        bubbleView = TextView(this).apply {
            text = "DUB"
            textSize = 11f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(24, 24, 24, 24)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E61B8F4A"))
            }
        }

        bubbleParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 30
            y = 260
        }

        var initX = 0; var initY = 0; var touchX = 0f; var touchY = 0f; var moved = false
        bubbleView?.setOnTouchListener { _, ev ->
            val p = bubbleParams ?: return@setOnTouchListener false
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = p.x; initY = p.y
                    touchX = ev.rawX; touchY = ev.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - touchX).toInt()
                    val dy = (ev.rawY - touchY).toInt()
                    if (kotlin.math.abs(dx) > 8 || kotlin.math.abs(dy) > 8) moved = true
                    p.x = initX + dx
                    p.y = initY + dy
                    try { wm.updateViewLayout(bubbleView, p) } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        dubActive = !dubActive
                        updateBubbleStyle()
                        if (dubActive) {
                            lastCueIdx = -1
                            stoppedForCueIdx = -1
                        } else {
                            stopAudioAndReleaseFocus()
                            setSubText("")
                        }
                    }
                    true
                }
                else -> false
            }
        }
        bubbleView?.setOnLongClickListener {
            stopSelf()
            true
        }

        // Floating Subtitle pill
        subView = TextView(this).apply {
            text = ""
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(24, 12, 24, 12)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC000000"))
                cornerRadius = 16f
            }
            visibility = View.GONE
        }
        val subParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM
            y = 140
        }

        try { wm.addView(bubbleView, bubbleParams) } catch (_: Exception) {}
        try { wm.addView(subView, subParams) } catch (_: Exception) {}
    }

    private fun updateBubbleStyle() {
        mainHandler.post {
            bubbleView?.text = if (dubActive) "DUB" else "OFF"
            bubbleView?.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(if (dubActive) "#E61B8F4A" else "#E6555555"))
            }
        }
    }

    private fun setSubText(text: String) {
        mainHandler.post {
            subView?.text = text
            subView?.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        }
    }

    private fun loadVideo(videoId: String) {
        currentVideoId = videoId
        cues = emptyList()
        audioReady.clear()
        audioDurations.clear()
        ttsInFlight.clear()
        lastCueIdx = -1
        stoppedForCueIdx = -1
        setSubText("Завантажую субтитри ($videoId)...")

        ioPool.execute {
            try {
                val loaded = DubEngine.fetchCaptions(videoId)
                cues = loaded
                setSubText("Знайдено ${loaded.size} фраз. Перекладаю...")

                val apiKey = prefs.getString("api_key", "") ?: ""
                val model = prefs.getString("model", "google/gemini-3.5-flash-lite") ?: "google/gemini-3.5-flash-lite"
                val lang = prefs.getString("lang", "uk") ?: "uk"

                val batchSize = 12
                var i = 0
                while (i < loaded.size && currentVideoId == videoId) {
                    val arr = JSONArray()
                    val end = (i + batchSize).coerceAtMost(loaded.size)
                    for (k in i until end) {
                        arr.put(JSONObject().put("i", k).put("t", loaded[k].orig))
                    }
                    val resp = DubEngine.translateItems(apiKey, model, lang, arr.toString())
                    val items = resp.optJSONArray("items") ?: JSONArray()
                    for (m in 0 until items.length()) {
                        val it = items.getJSONObject(m)
                        val idx = it.optInt("i", -1)
                        val tr = it.optString("t", "")
                        if (idx in loaded.indices && tr.isNotBlank()) loaded[idx].tr = tr
                    }
                    if (i == 0) setSubText("Перекладено! Запусти відео в YouTube")
                    i += batchSize
                }
            } catch (e: Exception) {
                setSubText("Помилка: ${e.message}")
            }
        }
    }

    private fun requestTts(idx: Int) {
        val list = cues
        if (idx !in list.indices) return
        val cue = list[idx]
        if (cue.tr.isBlank()) return
        synchronized(audioReady) {
            if (idx in audioReady || idx in ttsInFlight) return
            ttsInFlight.add(idx)
        }
        val vid = currentVideoId
        val outFile = overlayCacheFile(vid, idx)
        ioPool.execute {
            try {
                DubEngine.synthesizeToFile(
                    outFile,
                    prefs.getString("api_key", "") ?: "",
                    prefs.getString("tts_model", "mistralai/voxtral-mini-tts-3-1") ?: "mistralai/voxtral-mini-tts-3-1",
                    prefs.getString("voice", "voice_3150") ?: "voice_3150",
                    cue.tr
                )
                val durationSec = DubEngine.audioDurationMs(outFile) / 1000.0
                synchronized(audioReady) {
                    if (currentVideoId == vid) {
                        audioDurations[idx] = durationSec.coerceAtLeast(0.3)
                        audioReady.add(idx)
                    }
                    ttsInFlight.remove(idx)
                }
            } catch (e: Exception) {
                synchronized(audioReady) { ttsInFlight.remove(idx) }
                setSubText("TTS: ${e.message}")
            }
        }
    }

    private fun tickSync() {
        val list = cues
        if (list.isEmpty()) return
        val pos = MediaTracker.getCurrentPositionSec()
        val idx = list.indexOfFirst { pos >= it.start - 0.15 && pos <= it.end + 0.15 }
        if (idx == -1) {
            if (lastCueIdx != -1 || stoppedForCueIdx != -1) {
                stopAudioAndReleaseFocus()
                lastCueIdx = -1
                stoppedForCueIdx = -1
            }
            return
        }

        // Time-based rolling window (at least two, at most six translated cues).
        val windowEnd = pos + 25.0 * kotlin.math.max(1.0, MediaTracker.speed.toDouble())
        var scheduled = 0
        for (i in idx until list.size) {
            if (scheduled >= 6) break
            val next = list[i]
            if (scheduled >= 2 && next.start > windowEnd) break
            if (next.tr.isBlank()) continue
            scheduled++
            requestTts(i)
        }

        val cue = list[idx]
        setSubText(cue.tr.ifBlank { cue.orig })

        if (!MediaTracker.isPlaying()) {
            if (lastCueIdx != -1 || stoppedForCueIdx != -1) {
                stopAudioAndReleaseFocus()
                lastCueIdx = -1
                stoppedForCueIdx = -1
            }
        } else if (idx != lastCueIdx) {
            val ready = synchronized(audioReady) { idx in audioReady }
            if (ready) {
                lastCueIdx = idx
                stoppedForCueIdx = -1
                playWithDuck(overlayCacheFile(currentVideoId, idx), overlayPlaybackRate(idx))
            } else if (stoppedForCueIdx != idx) {
                // Cut the previous sentence as soon as the next subtitle is active.
                stoppedForCueIdx = idx
                stopAudioAndReleaseFocus()
            }
        }
    }

    private fun requestDuckFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .build()
            focusRequest = req
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        }
    }

    private fun releaseDuckFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        } catch (_: Exception) {}
    }

    private fun overlayCacheFile(videoId: String, idx: Int): File {
        val model = prefs.getString("tts_model", "mistralai/voxtral-mini-tts-3-1") ?: ""
        val voice = prefs.getString("voice", "voice_3150") ?: ""
        val lang = prefs.getString("lang", "uk") ?: ""
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$videoId|$idx|$model|$voice|$lang".toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        return File(cacheDir, "ov_${videoId}_${idx}_$digest.mp3")
    }

    private fun overlayPlaybackRate(idx: Int): Double {
        val list = cues
        val cue = list.getOrNull(idx) ?: return 1.0
        val duration = synchronized(audioReady) { audioDurations[idx] ?: 1.0 }
        val slot = (cue.end - cue.start).coerceAtLeast(0.8)
        var available = slot
        var needed = duration / available
        if (needed > 1.35) {
            var borrow = 0.0
            for (i in idx + 1 until kotlin.math.min(list.size, idx + 4)) {
                val otherSlot = (list[i].end - list[i].start).coerceAtLeast(0.8)
                val otherDur = synchronized(audioReady) { audioDurations[i] } ?: otherSlot
                borrow += (otherSlot - otherDur).coerceAtLeast(0.0)
            }
            available += borrow.coerceAtMost(2.0)
            needed = duration / available
        }
        return needed.coerceIn(1.0, 1.8)
    }

    private fun playWithDuck(file: File, rate: Double = 1.0) {
        if (!file.exists()) return
        stopAudioAndReleaseFocus()
        try {
            requestDuckFocus()
            mediaPlayer = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    it.release()
                    if (mediaPlayer === it) mediaPlayer = null
                    releaseDuckFocus()
                }
                prepare()
                try {
                    playbackParams = playbackParams
                        .setSpeed(rate.toFloat().coerceIn(0.9f, 1.8f))
                        .setPitch(1f)
                } catch (_: Exception) {}
                start()
            }
        } catch (e: Exception) {
            releaseDuckFocus()
        }
    }

    private fun stopAudioAndReleaseFocus() {
        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
        releaseDuckFocus()
    }
}
