package com.ytdub.voxtral

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Html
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var webView: WebView
    private lateinit var urlInput: EditText
    private lateinit var dubBtn: Button
    private lateinit var statusView: TextView
    private lateinit var subView: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioPool = Executors.newFixedThreadPool(4)
    private var mediaPlayer: MediaPlayer? = null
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

        // Top control bar
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12, 10, 12, 10)
            setBackgroundColor(Color.parseColor("#181818"))
        }

        urlInput = EditText(this).apply {
            hint = "YouTube URL або ID"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            textSize = 13f
            isSingleLine = true
            setBackgroundColor(Color.parseColor("#2A2A2A"))
            setPadding(16, 10, 16, 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val goBtn = smallBtn("▶", "#333333") { loadVideoFromInput(urlInput.text.toString()) }
        dubBtn = smallBtn("DUB OFF", "#444444") { toggleDub() }
        val setBtn = smallBtn("⚙", "#333333") { showSettingsDialog() }

        bar.addView(urlInput)
        bar.addView(goBtn, marginLp(8))
        bar.addView(dubBtn, marginLp(8))
        bar.addView(setBtn, marginLp(8))

        // WebView + subtitle overlay container
        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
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
            ).apply {
                setMargins(24, 0, 24, 24)
            }
        }

        frame.addView(webView)
        frame.addView(subView)

        // Status bar
        statusView = TextView(this).apply {
            text = "Готово. Вкажи OpenRouter API Key у ⚙"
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
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return null
            val match = Regex("(https?://[^\\s]+)").find(shared)?.value ?: shared
            urlInput.setText(match)
            loadVideoFromInput(match)
            return true
        }
        return null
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
        val duckEt = field("Гучність оригіналу під час озвучки (%)", prefs.getInt("duck_pct", 20).toString()).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }

        val voiceLbl = TextView(this).apply { text = "Голос Voxtral"; setPadding(0, 12, 0, 4) }
        val voiceSpin = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, voxtralVoices)
            val saved = prefs.getString("voice", "voice_3150")
            setSelection(voxtralVoices.indexOf(saved).coerceAtLeast(0))
        }

        val langLbl = TextView(this).apply { text = "Мова перекладу"; setPadding(0, 12, 0, 4) }
        val langSpin = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, targetLangs)
            val saved = prefs.getString("lang", "uk")
            setSelection(targetLangs.indexOf(saved).coerceAtLeast(0))
        }

        wrap.addView(label("OpenRouter API Key"))
        wrap.addView(keyEt)
        wrap.addView(label("Модель перекладу"))
        wrap.addView(modelEt)
        wrap.addView(label("TTS Модель"))
        wrap.addView(ttsModelEt)
        wrap.addView(voiceLbl)
        wrap.addView(voiceSpin)
        wrap.addView(langLbl)
        wrap.addView(langSpin)
        wrap.addView(label("Гучність оригіналу (0-100%)"))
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

    private fun label(txt: String) = TextView(this).apply {
        text = txt
        setPadding(0, 12, 0, 2)
    }

    private fun field(hintTxt: String, value: String, password: Boolean = false) = EditText(this).apply {
        hint = hintTxt
        setText(value)
        isSingleLine = true
        if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }

    private fun smallBtn(text: String, hex: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.parseColor(hex))
        minimumWidth = 0
        minWidth = 0
        setPadding(20, 8, 20, 8)
        setOnClickListener { onClick() }
    }

    private fun marginLp(left: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { leftMargin = left }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        stopMedia()
        ioPool.shutdownNow()
        super.onDestroy()
    }

    private fun stopMedia() {
        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun setStatus(msg: String) {
            mainHandler.post { statusView.text = msg }
        }

        @JavascriptInterface
        fun setSubtitle(text: String) {
            mainHandler.post {
                subView.text = text
                subView.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
            }
        }

        @JavascriptInterface
        fun stopAudio() {
            mainHandler.post { stopMedia() }
        }

        @JavascriptInterface
        fun fetchCaptions(videoId: String, cbName: String) {
            ioPool.execute {
                val result = try {
                    // 1. Call YouTube InnerTube player endpoint as ANDROID client (fresh tracks, bypasses SPA stale DOM)
                    val ytClientVersion = "21.26.364"
                    val ytUserAgent = "com.google.android.youtube/$ytClientVersion (Linux; U; Android 11) gzip"
                    val playerBody = JSONObject()
                        .put("videoId", videoId)
                        .put(
                            "context", JSONObject().put(
                                "client", JSONObject()
                                    .put("clientName", "ANDROID")
                                    .put("clientVersion", ytClientVersion)
                                    .put("androidSdkVersion", 30)
                                    .put("osName", "Android")
                                    .put("osVersion", "11")
                                    .put("userAgent", ytUserAgent)
                                    .put("hl", "en")
                                    .put("gl", "US")
                            )
                        )
                    val pConn = (URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 15000
                        readTimeout = 20000
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("User-Agent", ytUserAgent)
                        setRequestProperty("X-YouTube-Client-Name", "3")
                        setRequestProperty("X-YouTube-Client-Version", ytClientVersion)
                    }
                    pConn.outputStream.use { it.write(playerBody.toString().toByteArray(Charsets.UTF_8)) }
                    val pCode = pConn.responseCode
                    val pText = (if (pCode in 200..299) pConn.inputStream else pConn.errorStream).bufferedReader().use { it.readText() }
                    if (pCode !in 200..299) throw IllegalStateException("Player HTTP $pCode: ${pText.take(180)}")

                    val player = JSONObject(pText)
                    val playability = player.optJSONObject("playabilityStatus")
                    val playStatus = playability?.optString("status").orEmpty()
                    if (playStatus.isNotEmpty() && playStatus != "OK") {
                        val reason = playability?.optString("reason").orEmpty()
                        throw IllegalStateException(("YouTube $playStatus: $reason").trim(':', ' ').take(220))
                    }
                    val tracks = player
                        .optJSONObject("captions")
                        ?.optJSONObject("playerCaptionsTracklistRenderer")
                        ?.optJSONArray("captionTracks")
                        ?: throw IllegalStateException("No captionTracks for $videoId")
                    if (tracks.length() == 0) throw IllegalStateException("Empty captionTracks")

                    // Prefer non-ASR track, else first track
                    var chosen = tracks.getJSONObject(0)
                    for (i in 0 until tracks.length()) {
                        val tr = tracks.getJSONObject(i)
                        if (tr.optString("kind") != "asr") { chosen = tr; break }
                    }
                    val baseUrl = chosen.getString("baseUrl")
                    // baseUrl already contains fmt=srv3. Replace it instead of appending a duplicate fmt.
                    val cleanBaseUrl = Regex("[?&]fmt=[^&]*").replace(baseUrl, "")
                    val sep = if (cleanBaseUrl.contains("?")) "&" else "?"
                    val capUrl = cleanBaseUrl + sep + "fmt=json3"

                    val cConn = (URL(capUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 15000
                        readTimeout = 20000
                        setRequestProperty("User-Agent", ytUserAgent)
                        setRequestProperty("Accept", "application/json")
                    }
                    val cCode = cConn.responseCode
                    if (cCode !in 200..299) throw IllegalStateException("Captions HTTP $cCode")
                    val cText = cConn.inputStream.bufferedReader().use { it.readText() }

                    val cues = JSONArray()
                    val trimmed = cText.trim()
                    if (trimmed.startsWith("{")) {
                        val events = JSONObject(trimmed).optJSONArray("events") ?: JSONArray()
                        for (i in 0 until events.length()) {
                            val ev = events.getJSONObject(i)
                            val segs = ev.optJSONArray("segs") ?: continue
                            val sb = StringBuilder()
                            for (j in 0 until segs.length()) {
                                sb.append(segs.getJSONObject(j).optString("utf8"))
                            }
                            val text = sb.toString().replace(Regex("\\s+"), " ").trim()
                            if (text.isEmpty()) continue
                            val start = ev.optLong("tStartMs", 0L) / 1000.0
                            val dur = (ev.optLong("dDurationMs", 2500L) / 1000.0).coerceAtLeast(0.8)
                            cues.put(JSONObject().put("start", start).put("end", start + dur).put("orig", text))
                        }
                    } else {
                        // Fallback: accept both legacy <text start="..."> and current <p t="..."> XML.
                        val rx = Regex("<(text|p)\\b([^>]*)>([\\s\\S]*?)</\\1>", RegexOption.IGNORE_CASE)
                        val attrRx = Regex("([a-zA-Z]+)=\"([^\"]*)\"")
                        for (m in rx.findAll(trimmed)) {
                            val tag = m.groupValues[1].lowercase()
                            val attrs = attrRx.findAll(m.groupValues[2]).associate { it.groupValues[1] to it.groupValues[2] }
                            val start = if (tag == "p") {
                                (attrs["t"]?.toDoubleOrNull() ?: continue) / 1000.0
                            } else {
                                attrs["start"]?.toDoubleOrNull() ?: continue
                            }
                            val dur = (if (tag == "p") {
                                (attrs["d"]?.toDoubleOrNull() ?: 2500.0) / 1000.0
                            } else {
                                attrs["dur"]?.toDoubleOrNull() ?: 2.5
                            }).coerceAtLeast(0.8)
                            val raw = Html.fromHtml(m.groupValues[3], Html.FROM_HTML_MODE_LEGACY)
                                .toString()
                                .replace('\u00A0', ' ')
                                .replace(Regex("\\s+"), " ")
                                .trim()
                            if (raw.isNotEmpty()) {
                                cues.put(JSONObject().put("start", start).put("end", start + dur).put("orig", raw))
                            }
                        }
                    }
                    if (cues.length() == 0) throw IllegalStateException("Parsed 0 cues")
                    JSONObject().put("cues", cues).toString()
                } catch (e: Exception) {
                    JSONObject().put("error", e.message ?: "caption error").toString()
                }
                val escaped = JSONObject.quote(result)
                mainHandler.post {
                    webView.evaluateJavascript("window.$cbName && window.$cbName($escaped);", null)
                }
            }
        }

        @JavascriptInterface
        fun translateBatch(itemsJson: String, cbName: String) {
            ioPool.execute {
                val apiKey = prefs.getString("api_key", "") ?: ""
                val rawModel = prefs.getString("model", "google/gemini-3.5-flash-lite") ?: "google/gemini-3.5-flash-lite"
                val model = if (rawModel.contains("gemini-3.8-live", true)) "google/gemini-3.5-flash-lite" else rawModel
                val lang = prefs.getString("lang", "uk") ?: "uk"
                val result = try {
                    if (apiKey.isBlank()) throw IllegalStateException("No OpenRouter API key")
                    val prompt = "Translate YouTube subtitle items naturally into language code \"$lang\". " +
                        "Return strictly valid JSON with no extra text: {\"items\":[{\"i\":<index>,\"t\":\"translation\"}]}. " +
                        "Items: $itemsJson"
                    val body = JSONObject()
                        .put("model", model)
                        .put("temperature", 0.3)
                        .put("response_format", JSONObject().put("type", "json_object"))
                        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
                    val conn = (URL("https://openrouter.ai/api/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 15000
                        readTimeout = 30000
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("Authorization", "Bearer $apiKey")
                    }
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val respText = stream.bufferedReader().use { it.readText() }
                    if (code !in 200..299) throw IllegalStateException("HTTP $code: ${respText.take(200)}")
                    val content = JSONObject(respText)
                        .getJSONArray("choices")
                        .getJSONObject(0)
                        .getJSONObject("message")
                        .getString("content")
                        .trim()
                        .replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
                        .replace(Regex("\\s*```$"), "")
                        .trim()
                    val jsonObj = try {
                        JSONObject(content)
                    } catch (_: Exception) {
                        val m = Regex("\\{[\\s\\S]*\\}").find(content)?.value ?: throw IllegalStateException("Bad JSON: ${content.take(150)}")
                        JSONObject(m)
                    }
                    jsonObj.toString()
                } catch (e: Exception) {
                    JSONObject().put("error", e.message ?: "error").toString()
                }
                val escaped = JSONObject.quote(result)
                mainHandler.post {
                    webView.evaluateJavascript("window.$cbName && window.$cbName($escaped);", null)
                }
            }
        }

        @JavascriptInterface
        fun synthesizeTts(cacheKey: String, text: String, cbName: String) {
            ioPool.execute {
                val outFile = File(cacheDir, "tts_${cacheKey.replace(Regex("[^a-zA-Z0-9_-]"), "_")}.mp3")
                val statusStr = if (outFile.exists() && outFile.length() > 100) {
                    "OK"
                } else {
                    try {
                        val apiKey = prefs.getString("api_key", "") ?: ""
                        if (apiKey.isBlank()) throw IllegalStateException("No API key")
                        val model = prefs.getString("tts_model", "mistralai/voxtral-mini-tts-3-1") ?: "mistralai/voxtral-mini-tts-3-1"
                        val isVoxtral = model.contains("voxtral", true)
                        var voice = prefs.getString("voice", "voice_3150") ?: "voice_3150"
                        if (isVoxtral && !Regex("^(voice_\\d+|(en|gb|fr)_[a-z]+_[a-z]+)$", RegexOption.IGNORE_CASE).matches(voice)) {
                            voice = "voice_3150"
                        }
                        val body = JSONObject()
                            .put("model", model)
                            .put("input", text)
                            .put("voice", voice)
                            .put("response_format", if (isVoxtral) "mp3" else "wav")
                        if (!isVoxtral) body.put("speed", 1)

                        val conn = (URL("https://openrouter.ai/api/v1/audio/speech").openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            connectTimeout = 15000
                            readTimeout = 30000
                            doOutput = true
                            setRequestProperty("Content-Type", "application/json")
                            setRequestProperty("Authorization", "Bearer $apiKey")
                        }
                        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                        val code = conn.responseCode
                        if (code !in 200..299) {
                            val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                            throw IllegalStateException("HTTP $code: ${err.take(200)}")
                        }
                        FileOutputStream(outFile).use { fos ->
                            conn.inputStream.copyTo(fos)
                        }
                        "OK"
                    } catch (e: Exception) {
                        e.message ?: "TTS error"
                    }
                }
                val escaped = JSONObject.quote(statusStr)
                mainHandler.post {
                    webView.evaluateJavascript("window.$cbName && window.$cbName($escaped);", null)
                }
            }
        }

        @JavascriptInterface
        fun playCachedTts(cacheKey: String) {
            mainHandler.post {
                val file = File(cacheDir, "tts_${cacheKey.replace(Regex("[^a-zA-Z0-9_-]"), "_")}.mp3")
                if (!file.exists()) return@post
                stopMedia()
                try {
                    mediaPlayer = MediaPlayer().apply {
                        setDataSource(file.absolutePath)
                        setOnCompletionListener { it.release(); if (mediaPlayer === it) mediaPlayer = null }
                        prepare()
                        start()
                    }
                } catch (e: Exception) {
                    statusView.text = "Помилка відтворення: ${e.message}"
                }
            }
        }
    }
}
