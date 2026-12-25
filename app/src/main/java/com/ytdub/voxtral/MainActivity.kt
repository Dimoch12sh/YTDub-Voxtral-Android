package com.ytdub.voxtral

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var webView: WebView
    private lateinit var urlInput: EditText
    private lateinit var dubBtn: Button
    private lateinit var statusView: TextView
    private lateinit var subView: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    // TTS is synthesized ahead of playback so the voice starts with its subtitle.
    private val ioPool = Executors.newFixedThreadPool(6)
    private var mediaPlayer: MediaPlayer? = null
    private var mediaCallbackName: String? = null
    private var dubEnabled = false
    private lateinit var dubJs: String

    private val voxtralVoices = arrayOf(
        "voice_3150", "voice_447", "voice_478", "voice_485",
        "en_paul_neutral", "en_paul_happy", "en_paul_sad", "en_paul_excited",
        "gb_oliver_neutral", "gb_jane_neutral", "fr_marie_neutral",
        "voice_3149", "voice_3147", "voice_591", "voice_590"
    )
    private val targetLangs = arrayOf("uk", "ru", "en", "pl", "de", "es", "fr", "it")

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("ytdub_voxtral", MODE_PRIVATE)
        dubJs = assets.open("dub_core.js").bufferedReader().use { it.readText() }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F0F0F"))
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(10, 10, 10, 10)
            setBackgroundColor(Color.parseColor("#181818"))
        }

        urlInput = EditText(this).apply {
            hint = "YouTube URL/ID"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            textSize = 13f
            isSingleLine = true
            setBackgroundColor(Color.parseColor("#2A2A2A"))
            setPadding(14, 10, 14, 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val goBtn = smallBtn("▶", "#333333") { loadVideoFromInput(urlInput.text.toString()) }
        dubBtn = smallBtn("DUB OFF", "#444444") { toggleDub() }
        val bubbleBtn = smallBtn("🫧", "#2D5A88") { launchBubbleForCurrentVideo() }
        val setBtn = smallBtn("⚙", "#333333") { showSettingsDialog() }

        bar.addView(urlInput)
        bar.addView(goBtn, marginLp(6))
        bar.addView(dubBtn, marginLp(6))
        bar.addView(bubbleBtn, marginLp(6))
        bar.addView(setBtn, marginLp(6))

        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.userAgentString =
                "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    injectCore()
                }
            }
        }

        subView = TextView(this).apply {
            text = ""
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(20, 10, 20, 10)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B3000000"))
                cornerRadius = 12f
            }
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply { setMargins(24, 0, 24, 24) }
        }

        frame.addView(webView)
        frame.addView(subView)

        statusView = TextView(this).apply {
            text = "Готово. 🫧 — запуск поверх додатку YouTube"
            textSize = 12f
            setTextColor(Color.parseColor("#B0B0B0"))
            setBackgroundColor(Color.parseColor("#181818"))
            setPadding(16, 8, 16, 8)
            isSingleLine = true
        }

        root.addView(bar)
        root.addView(frame)
        root.addView(statusView)
        setContentView(root)

        handleShareIntent(intent) ?: webView.loadUrl("https://m.youtube.com")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?): Boolean? {
        val rawUrl = when {
            intent?.action == Intent.ACTION_SEND && intent.type == "text/plain" -> {
                val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return null
                Regex("(https?://[^\\s]+)").find(shared)?.value ?: shared
            }
            intent?.action == Intent.ACTION_VIEW && intent.data != null -> intent.data.toString()
            else -> return null
        }
        urlInput.setText(rawUrl)
        val apiKey = prefs.getString("api_key", "") ?: ""
        if (apiKey.isNotBlank() && !dubEnabled) {
            dubEnabled = true
            dubBtn.text = "DUB ON"
            dubBtn.setBackgroundColor(Color.parseColor("#1B8F4A"))
        }
        loadVideoFromInput(rawUrl)
        return true
    }

    private fun launchBubbleForCurrentVideo() {
        val apiKey = prefs.getString("api_key", "") ?: ""
        if (apiKey.isBlank()) {
            Toast.makeText(this, "Спочатку введи OpenRouter API Key у ⚙", Toast.LENGTH_SHORT).show()
            showSettingsDialog()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Дай дозвіл «Поверх інших вікон»", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val notifOk = NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
        if (!notifOk) {
            Toast.makeText(this, "Увімкни доступ до сповіщень для синхронізації з YouTube", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            return
        }
        val vid = DubEngine.extractVideoId(urlInput.text.toString()).ifBlank {
            DubEngine.extractVideoId(webView.url ?: "")
        }
        if (vid.isBlank()) {
            Toast.makeText(this, "Відкрий або встав YouTube відео", Toast.LENGTH_SHORT).show()
            return
        }
        val svcIntent = Intent(this, OverlayDubService::class.java).putExtra(OverlayDubService.EXTRA_VIDEO_ID, vid)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svcIntent) else startService(svcIntent)
        // Open official YouTube app for the same video!
        try {
            val ytIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$vid")).apply {
                setPackage("com.google.android.youtube")
            }
            startActivity(ytIntent)
        } catch (_: Exception) {
            Toast.makeText(this, "Bubble запущено! Відкрий відео в YouTube", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && dubEnabled) {
            try {
                enterPictureInPictureMode(android.app.PictureInPictureParams.Builder().build())
            } catch (_: Exception) {}
        }
    }

    private fun loadVideoFromInput(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return
        val url = when {
            text.startsWith("http://") || text.startsWith("https://") -> text
            text.matches(Regex("[a-zA-Z0-9_-]{11}")) -> "https://m.youtube.com/watch?v=$text"
            else -> "https://m.youtube.com/results?search_query=${java.net.URLEncoder.encode(text, "UTF-8")}"
        }
        webView.loadUrl(url)
    }

    private fun injectCore() {
        webView.evaluateJavascript(dubJs, null)
        val duck = prefs.getInt("duck_pct", 20) / 100.0
        webView.evaluateJavascript("window.__ytDubSetEnabled(${dubEnabled}, ${duck});", null)
    }

    private fun toggleDub() {
        val apiKey = prefs.getString("api_key", "") ?: ""
        if (!dubEnabled && apiKey.isBlank()) {
            Toast.makeText(this, "Спочатку введи OpenRouter API Key у ⚙", Toast.LENGTH_SHORT).show()
            showSettingsDialog()
            return
        }
        dubEnabled = !dubEnabled
        dubBtn.text = if (dubEnabled) "DUB ON" else "DUB OFF"
        dubBtn.setBackgroundColor(Color.parseColor(if (dubEnabled) "#1B8F4A" else "#444444"))
        injectCore()
    }

    private fun showSettingsDialog() {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 24, 36, 8)
        }
        val keyEt = field("OpenRouter API Key (sk-or-v1-...)", prefs.getString("api_key", "") ?: "", true)
        val modelEt = field("Модель перекладу", prefs.getString("model", "google/gemini-3.5-flash-lite") ?: "")
        val ttsModelEt = field("TTS Модель", prefs.getString("tts_model", "mistralai/voxtral-mini-tts-3-1") ?: "")
        val duckEt = field("Гучність оригіналу (%)", prefs.getInt("duck_pct", 20).toString()).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val voiceSpin = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, voxtralVoices)
            setSelection(voxtralVoices.indexOf(prefs.getString("voice", "voice_3150")).coerceAtLeast(0))
        }
        val langSpin = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, targetLangs)
            setSelection(targetLangs.indexOf(prefs.getString("lang", "uk")).coerceAtLeast(0))
        }

        wrap.addView(label("OpenRouter API Key"))
        wrap.addView(keyEt)
        wrap.addView(label("Модель перекладу"))
        wrap.addView(modelEt)
        wrap.addView(label("TTS Модель"))
        wrap.addView(ttsModelEt)
        wrap.addView(label("Голос Voxtral"))
        wrap.addView(voiceSpin)
        wrap.addView(label("Мова перекладу"))
        wrap.addView(langSpin)
        wrap.addView(label("Гучність оригіналу у WebView (0-100%)"))
        wrap.addView(duckEt)

        AlertDialog.Builder(this)
            .setTitle("Налаштування YT Dub Voxtral")
            .setView(wrap)
            .setPositiveButton("Зберегти") { _, _ ->
                prefs.edit()
                    .putString("api_key", keyEt.text.toString().trim())
                    .putString("model", modelEt.text.toString().trim().ifEmpty { "google/gemini-3.5-flash-lite" })
                    .putString("tts_model", ttsModelEt.text.toString().trim().ifEmpty { "mistralai/voxtral-mini-tts-3-1" })
                    .putString("voice", voxtralVoices[voiceSpin.selectedItemPosition])
                    .putString("lang", targetLangs[langSpin.selectedItemPosition])
                    .putInt("duck_pct", duckEt.text.toString().toIntOrNull()?.coerceIn(0, 100) ?: 20)
                    .apply()
                statusView.text = "Налаштування збережено"
                if (dubEnabled) injectCore()
            }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    private fun label(txt: String) = TextView(this).apply { text = txt; setPadding(0, 12, 0, 2) }
    private fun field(hintTxt: String, value: String, password: Boolean = false) = EditText(this).apply {
        hint = hintTxt; setText(value); isSingleLine = true
        if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
    private fun smallBtn(text: String, hex: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text; textSize = 12f; setTextColor(Color.WHITE)
        setBackgroundColor(Color.parseColor(hex))
        minimumWidth = 0; minWidth = 0; setPadding(16, 8, 16, 8)
        setOnClickListener { onClick() }
    }
    private fun marginLp(left: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { leftMargin = left }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
    override fun onDestroy() {
        stopMedia(); ioPool.shutdownNow(); super.onDestroy()
    }
    private fun stopMedia() {
        try { mediaPlayer?.stop(); mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
        mediaCallbackName = null
    }

    private fun ttsCacheFile(cacheKey: String): File {
        val model = prefs.getString("tts_model", "mistralai/voxtral-mini-tts-3-1") ?: ""
        val voice = prefs.getString("voice", "voice_3150") ?: ""
        val lang = prefs.getString("lang", "uk") ?: ""
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$cacheKey|$model|$voice|$lang".toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        val safeKey = cacheKey.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return File(cacheDir, "tts_${safeKey}_$digest.mp3")
    }

    private fun finishMediaPlayer(player: MediaPlayer, callbackName: String?) {
        if (mediaPlayer === player) {
            mediaPlayer = null
            mediaCallbackName = null
        }
        try { player.release() } catch (_: Exception) {}
        if (!callbackName.isNullOrBlank()) {
            webView.evaluateJavascript("window.$callbackName && window.$callbackName();", null)
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface fun setStatus(msg: String) { mainHandler.post { statusView.text = msg } }
        @JavascriptInterface fun setSubtitle(text: String) {
            mainHandler.post { subView.text = text; subView.visibility = if (text.isBlank()) View.GONE else View.VISIBLE }
        }
        @JavascriptInterface fun stopAudio() { mainHandler.post { stopMedia() } }
        @JavascriptInterface
        fun pauseAudio() {
            mainHandler.post {
                try { if (mediaPlayer?.isPlaying == true) mediaPlayer?.pause() } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun resumeAudio() {
            mainHandler.post {
                try {
                    val player = mediaPlayer
                    if (player != null && !player.isPlaying) player.start()
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun fetchCaptions(videoId: String, cbName: String) {
            ioPool.execute {
                val result = try {
                    val cues = DubEngine.fetchCaptions(videoId)
                    val arr = JSONArray()
                    for (c in cues) arr.put(JSONObject().put("start", c.start).put("end", c.end).put("orig", c.orig))
                    JSONObject().put("cues", arr).toString()
                } catch (e: Exception) {
                    JSONObject().put("error", e.message ?: "caption error").toString()
                }
                val escaped = JSONObject.quote(result)
                mainHandler.post { webView.evaluateJavascript("window.$cbName && window.$cbName($escaped);", null) }
            }
        }

        @JavascriptInterface
        fun translateBatch(itemsJson: String, cbName: String) {
            ioPool.execute {
                val result = try {
                    DubEngine.translateItems(
                        prefs.getString("api_key", "") ?: "",
                        prefs.getString("model", "google/gemini-3.5-flash-lite") ?: "google/gemini-3.5-flash-lite",
                        prefs.getString("lang", "uk") ?: "uk",
                        itemsJson
                    ).toString()
                } catch (e: Exception) {
                    JSONObject().put("error", e.message ?: "error").toString()
                }
                val escaped = JSONObject.quote(result)
                mainHandler.post { webView.evaluateJavascript("window.$cbName && window.$cbName($escaped);", null) }
            }
        }

        @JavascriptInterface
        fun synthesizeTts(cacheKey: String, text: String, cbName: String) {
            ioPool.execute {
                val outFile = ttsCacheFile(cacheKey)
                val statusStr = try {
                    DubEngine.synthesizeToFile(
                        outFile,
                        prefs.getString("api_key", "") ?: "",
                        prefs.getString("tts_model", "mistralai/voxtral-mini-tts-3-1") ?: "mistralai/voxtral-mini-tts-3-1",
                        prefs.getString("voice", "voice_3150") ?: "voice_3150",
                        text
                    )
                    JSONObject()
                        .put("ok", true)
                        .put("durationMs", DubEngine.audioDurationMs(outFile))
                        .toString()
                } catch (e: Exception) {
                    JSONObject()
                        .put("ok", false)
                        .put("error", e.message ?: "TTS error")
                        .toString()
                }
                val escaped = JSONObject.quote(statusStr)
                mainHandler.post { webView.evaluateJavascript("window.$cbName && window.$cbName($escaped);", null) }
            }
        }

        @JavascriptInterface
        fun playCachedTts(cacheKey: String, rate: Double, cbName: String) {
            mainHandler.post {
                val file = ttsCacheFile(cacheKey)
                if (!file.exists()) {
                    webView.evaluateJavascript("window.$cbName && window.$cbName();", null)
                    return@post
                }
                stopMedia()
                try {
                    mediaCallbackName = cbName
                    mediaPlayer = MediaPlayer().apply {
                        setDataSource(file.absolutePath)
                        setOnCompletionListener { finishMediaPlayer(it, cbName) }
                        setOnErrorListener { player, _, _ -> finishMediaPlayer(player, cbName); true }
                        prepare()
                        try {
                            playbackParams = playbackParams
                                .setSpeed(rate.toFloat().coerceIn(0.5f, 2.0f))
                                .setPitch(1f)
                        } catch (_: Exception) {}
                        start()
                    }
                } catch (e: Exception) {
                    mediaCallbackName = null
                    statusView.text = "Помилка відтворення: ${e.message}"
                    webView.evaluateJavascript("window.$cbName && window.$cbName();", null)
                }
            }
        }
    }
}
