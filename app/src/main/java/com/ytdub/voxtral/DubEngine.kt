package com.ytdub.voxtral

import android.media.MediaMetadataRetriever
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class DubCue(
    val start: Double,
    val end: Double,
    val orig: String,
    var tr: String = ""
)

object DubEngine {

    // YouTube rejects old InnerTube clients with HTTP 400. Keep these values
    // aligned with a currently supported Android client.
    private const val YT_CLIENT_VERSION = "21.26.364"
    private const val YT_ANDROID_SDK = 30
    private const val YT_USER_AGENT =
        "com.google.android.youtube/$YT_CLIENT_VERSION (Linux; U; Android 11) gzip"

    fun extractVideoId(raw: String): String {
        val text = raw.trim()
        if (text.matches(Regex("[a-zA-Z0-9_-]{11}"))) return text
        return try {
            val u = URL(if (text.startsWith("http")) text else "https://$text")
            when {
                u.host.contains("youtu.be") -> u.path.trimStart('/').take(11)
                else -> {
                    val q = u.query ?: ""
                    val vMatch = Regex("(?:^|&)v=([a-zA-Z0-9_-]{11})").find(q)
                    if (vMatch != null) return vMatch.groupValues[1]
                    val sMatch = Regex("/(?:shorts|embed|live)/([a-zA-Z0-9_-]{11})").find(u.path)
                    sMatch?.groupValues?.get(1) ?: ""
                }
            }
        } catch (_: Exception) {
            Regex("(?:v=|youtu\\.be/|/shorts/)([a-zA-Z0-9_-]{11})").find(text)?.groupValues?.get(1) ?: ""
        }
    }

    fun fetchCaptions(videoId: String): List<DubCue> {
        val playerBody = JSONObject()
            .put("videoId", videoId)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
            .put(
                "context", JSONObject().put(
                    "client", JSONObject()
                        .put("clientName", "ANDROID")
                        .put("clientVersion", YT_CLIENT_VERSION)
                        .put("androidSdkVersion", YT_ANDROID_SDK)
                        .put("osName", "Android")
                        .put("osVersion", "11")
                        .put("hl", "en")
                        .put("gl", "US")
                )
            )
        val pConn = (URL("https://www.youtube.com/youtubei/v1/player").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000
            readTimeout = 20000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", YT_USER_AGENT)
            setRequestProperty("X-YouTube-Client-Name", "3")
            setRequestProperty("X-YouTube-Client-Version", YT_CLIENT_VERSION)
            setRequestProperty("Origin", "https://www.youtube.com")
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        }
        pConn.outputStream.use { it.write(playerBody.toString().toByteArray(Charsets.UTF_8)) }
        val pCode = pConn.responseCode
        val pText = (if (pCode in 200..299) pConn.inputStream else pConn.errorStream).bufferedReader().use { it.readText() }
        if (pCode !in 200..299) throw IllegalStateException("Player HTTP $pCode")

        val tracks = JSONObject(pText)
            .optJSONObject("captions")
            ?.optJSONObject("playerCaptionsTracklistRenderer")
            ?.optJSONArray("captionTracks")
            ?: throw IllegalStateException("No captionTracks for $videoId")
        if (tracks.length() == 0) throw IllegalStateException("Empty captionTracks")

        var chosen = tracks.getJSONObject(0)
        for (i in 0 until tracks.length()) {
            val tr = tracks.getJSONObject(i)
            if (tr.optString("kind") != "asr") { chosen = tr; break }
        }
        val baseUrl = chosen.getString("baseUrl")
        val fmtRegex = Regex("([?&])fmt=[^&]*")
        val capUrl = if (fmtRegex.containsMatchIn(baseUrl)) {
            fmtRegex.replace(baseUrl) { m -> m.groupValues[1] + "fmt=json3" }
        } else {
            baseUrl + (if (baseUrl.contains("?")) "&" else "?") + "fmt=json3"
        }

        val cConn = (URL(capUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 20000
            setRequestProperty("User-Agent", YT_USER_AGENT)
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        }
        val cCode = cConn.responseCode
        if (cCode !in 200..299) throw IllegalStateException("Captions HTTP $cCode")
        val cText = cConn.inputStream.bufferedReader().use { it.readText() }

        val rawCues = mutableListOf<DubCue>()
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
                rawCues.add(DubCue(start, start + dur, text))
            }
        } else {
            val rx = Regex("<text start=\"([0-9.]+)\"(?: dur=\"([0-9.]+)\")?[^>]*>([\\s\\S]*?)</text>")
            for (m in rx.findAll(trimmed)) {
                val start = m.groupValues[1].toDoubleOrNull() ?: continue
                val dur = (m.groupValues[2].toDoubleOrNull() ?: 2.5).coerceAtLeast(0.8)
                val raw = m.groupValues[3]
                    .replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .replace("&#39;", "'")
                    .replace(Regex("<[^>]+>"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (raw.isNotEmpty()) rawCues.add(DubCue(start, start + dur, raw))
            }
        }
        if (rawCues.isEmpty()) throw IllegalStateException("Parsed 0 cues")
        return mergeCues(rawCues)
    }

    private fun mergeCues(cues: List<DubCue>): List<DubCue> {
        val merged = mutableListOf<DubCue>()
        for (c in cues) {
            val prev = merged.lastOrNull()
            if (prev != null && prev.orig.length < 70 && (c.start - prev.end) < 0.7 && (c.end - prev.start) < 6.5) {
                merged[merged.lastIndex] = prev.copy(end = c.end, orig = (prev.orig + " " + c.orig).trim())
            } else {
                merged.add(c.copy())
            }
        }
        return merged
    }

    fun translateItems(
        apiKey: String,
        rawModel: String,
        lang: String,
        itemsJson: String
    ): JSONObject {
        if (apiKey.isBlank()) throw IllegalStateException("No OpenRouter API key")
        val model = if (rawModel.contains("gemini-3.8-live", true) || rawModel.isBlank()) {
            "google/gemini-3.5-flash-lite"
        } else rawModel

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
        val respText = (if (code in 200..299) conn.inputStream else conn.errorStream).bufferedReader().use { it.readText() }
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

        return try {
            JSONObject(content)
        } catch (_: Exception) {
            val m = Regex("\\{[\\s\\S]*\\}").find(content)?.value
                ?: throw IllegalStateException("Bad JSON: ${content.take(150)}")
            JSONObject(m)
        }
    }

    fun synthesizeToFile(
        outFile: File,
        apiKey: String,
        model: String,
        rawVoice: String,
        text: String
    ) {
        if (outFile.exists() && outFile.length() > 100) return
        if (apiKey.isBlank()) throw IllegalStateException("No API key")
        val isVoxtral = model.contains("voxtral", true)
        var voice = rawVoice.ifBlank { if (isVoxtral) "voice_3150" else "Zephyr" }
        if (isVoxtral && !Regex("^(voice_\\d+|(en|gb|fr)_[a-z]+_[a-z]+)$", RegexOption.IGNORE_CASE).matches(voice)) {
            voice = "voice_3150"
        }
        val body = JSONObject()
            .put("model", model.ifBlank { "mistralai/voxtral-mini-tts-3-1" })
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
    }

    fun audioDurationMs(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceAtLeast(0L)
                ?: 0L
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }
}
