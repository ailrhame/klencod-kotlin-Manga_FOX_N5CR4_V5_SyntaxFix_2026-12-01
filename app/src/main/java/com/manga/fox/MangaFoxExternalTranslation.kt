package com.manga.fox

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Optional translation fallbacks. Network use is explicitly opt-in and never replaces local Qwen. */
internal object MangaFoxExternalTranslation {
    data class Result(val text: String, val provider: String)

    fun translate(context: Context, source: String): Result? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (source.isBlank() || source.length > 1200) return null
        val normalized = source.trim()
        val cacheKey = "ext_zh_ar_${normalized.hashCode()}"
        prefs.getString(cacheKey, null)?.takeIf { it.isNotBlank() }?.let {
            return Result(it, "cache")
        }
        if (prefs.getBoolean("external_libre_enabled", false)) {
            runCatching { libreTranslate(context, normalized) }.getOrNull()
                ?.takeIf(::isPlausibleArabic)?.let {
                    prefs.edit().putString(cacheKey, it).apply()
                    return Result(it, "LibreTranslate")
                }
        }
        if (prefs.getBoolean("external_mymemory_enabled", false)) {
            runCatching { myMemoryTranslate(normalized) }.getOrNull()
                ?.takeIf(::isPlausibleArabic)?.let {
                    prefs.edit().putString(cacheKey, it).apply()
                    return Result(it, "MyMemory")
                }
        }
        return null
    }

    private fun libreTranslate(context: Context, text: String): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val base = (prefs.getString("external_libre_url", "") ?: "").trim().trimEnd('/')
        require(base.startsWith("https://", true)) { "LibreTranslate requires an HTTPS server URL" }
        val payload = JSONObject().put("q", text).put("source", "zh").put("target", "ar").put("format", "text")
        val key = MangaFoxSecureSecretStore.get(context, MangaFoxApiProvider.LIBRE).orEmpty()
        if (key.isNotBlank()) payload.put("api_key", key)
        val response = request("$base/translate", "POST", payload.toString(), "application/json")
        return JSONObject(response).optString("translatedText", "").trim()
    }

    private fun myMemoryTranslate(text: String): String {
        // MyMemory documents a 500-byte maximum per query; never send a truncated bubble.
        require(text.toByteArray(Charsets.UTF_8).size <= 500) { "Bubble exceeds MyMemory's 500-byte request limit" }
        val query = URLEncoder.encode(text, "UTF-8")
        val url = "https://api.mymemory.translated.net/get?q=$query&langpair=zh-CN%7Car"
        val response = request(url, "GET", null, null)
        val root = JSONObject(response)
        val status = root.optString("responseStatus", "")
        require(status == "200" || status == "" ) { root.optString("responseDetails", "MyMemory request failed") }
        return root.optJSONObject("responseData")?.optString("translatedText", "")?.trim().orEmpty()
    }

    private fun request(address: String, method: String, body: String?, contentType: String?): String {
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 9000
            readTimeout = 12000
            useCaches = false
            setRequestProperty("Accept", "application/json")
            if (contentType != null) setRequestProperty("Content-Type", contentType)
            if (body != null) doOutput = true
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val payload = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            check(code in 200..299) { "Translation service HTTP $code: ${payload.take(160)}" }
            return payload
        } finally { connection.disconnect() }
    }

    private fun isPlausibleArabic(value: String): Boolean {
        if (value.isBlank() || value.any { it in '\u4E00'..'\u9FFF' }) return false
        val letters = value.count { it.isLetter() }.coerceAtLeast(1)
        val arabic = value.count { it in '\u0600'..'\u06FF' || it in '\u0750'..'\u077F' }
        return arabic >= 2 && arabic.toDouble() / letters >= 0.35 && value.length < 900
    }
}
