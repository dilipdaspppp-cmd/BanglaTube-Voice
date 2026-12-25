package com.banglatube.voice

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BookmarkItem(val title: String, val url: String)

class PrefsStore(context: Context) {
    private val sp = context.getSharedPreferences("banglatube_voice_prefs", Context.MODE_PRIVATE)
    private val usageLock = Any()

    companion object {
        const val DEFAULT_GEMINI_MODEL = "gemini-3.1-flash-lite-preview"

        val DEFAULT_MODEL_LIST = listOf(
            "gemini-3.1-flash-lite-preview",
            "gemini-3.1-flash-lite",
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash",
            "gemini-2.0-flash-lite",
            "gemini-2.0-flash"
        )

        private val DEFAULT_CUSTOM_WORDS = linkedMapOf(
            "Grock" to "গ্রক",
            "Grok" to "গ্রক",
            "Colossus" to "কলোসাস",
            "xAI" to "এক্স এ আই",
            "XAI" to "এক্স এ আই"
        )
    }

    var readerEnabled: Boolean
        get() = sp.getBoolean("reader_enabled", true)
        set(v) = sp.edit().putBoolean("reader_enabled", v).apply()

    var voiceName: String
        get() = sp.getString("google_voice_name", "") ?: ""
        set(v) = sp.edit().putString("google_voice_name", v).apply()

    var colabGradioUrl: String
        get() = (sp.getString("colab_gradio_url", "") ?: "").trim()
        set(v) = sp.edit().putString("colab_gradio_url", v.trim()).apply()

    var geminiModel: String
        get() = (sp.getString("gemini_model", DEFAULT_GEMINI_MODEL) ?: DEFAULT_GEMINI_MODEL).trim()
            .ifBlank { DEFAULT_GEMINI_MODEL }
        set(v) = sp.edit().putString("gemini_model", v.trim().ifBlank { DEFAULT_GEMINI_MODEL }).apply()

    var geminiKey1: String
        get() = (sp.getString("gemini_key_1", "") ?: "").trim()
        set(v) = sp.edit().putString("gemini_key_1", v.trim()).apply()

    var geminiKey2: String
        get() = (sp.getString("gemini_key_2", "") ?: "").trim()
        set(v) = sp.edit().putString("gemini_key_2", v.trim()).apply()

    var geminiKey3: String
        get() = (sp.getString("gemini_key_3", "") ?: "").trim()
        set(v) = sp.edit().putString("gemini_key_3", v.trim()).apply()

    fun getGeminiKeys(): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        val k1 = geminiKey1
        val k2 = geminiKey2
        val k3 = geminiKey3
        if (k1.isNotEmpty()) out.add(1 to k1)
        if (k2.isNotEmpty()) out.add(2 to k2)
        if (k3.isNotEmpty()) out.add(3 to k3)
        return out
    }

    private fun todayDateStr(): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    fun incrementApiUsage(slot: Int) {
        if (slot !in 1..3) return
        synchronized(usageLock) {
            val today = todayDateStr()
            val savedDate = sp.getString("api_usage_date", "") ?: ""
            val ed = sp.edit()
            if (savedDate != today) {
                ed.putString("api_usage_date", today)
                ed.putInt("api_usage_1", 0)
                ed.putInt("api_usage_2", 0)
                ed.putInt("api_usage_3", 0)
                ed.putInt("api_usage_$slot", 1)
            } else {
                val cur = sp.getInt("api_usage_$slot", 0)
                ed.putInt("api_usage_$slot", cur + 1)
            }
            ed.apply()
        }
    }

    fun getTodayApiUsage(): Triple<Int, Int, Int> {
        synchronized(usageLock) {
            val today = todayDateStr()
            val savedDate = sp.getString("api_usage_date", "") ?: ""
            if (savedDate != today) return Triple(0, 0, 0)
            return Triple(
                sp.getInt("api_usage_1", 0),
                sp.getInt("api_usage_2", 0),
                sp.getInt("api_usage_3", 0)
            )
        }
    }

    fun getCachedModels(): MutableList<String> {
        val raw = sp.getString("gemini_models_json", null)
        val out = mutableListOf<String>()
        if (!raw.isNullOrBlank()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val m = arr.optString(i, "").trim()
                    if (m.isNotEmpty() && !out.contains(m)) out.add(m)
                }
            } catch (_: Exception) {
            }
        }
        if (out.isEmpty()) {
            out.addAll(DEFAULT_MODEL_LIST)
        }
        val cur = geminiModel
        if (cur.isNotBlank() && !out.contains(cur)) {
            out.add(0, cur)
        }
        return out
    }

    fun saveCachedModels(models: List<String>) {
        val arr = JSONArray()
        val seen = LinkedHashSet<String>()
        for (m in models) {
            val clean = m.trim()
            if (clean.isNotEmpty() && seen.add(clean)) {
                arr.put(clean)
            }
        }
        sp.edit().putString("gemini_models_json", arr.toString()).apply()
    }

    var baseSpeed: Float
        get() = sp.getFloat("base_speed", 1.0f).coerceIn(0.85f, 1.35f)
        set(v) = sp.edit().putFloat("base_speed", v.coerceIn(0.85f, 1.35f)).apply()

    var maxSpeed: Float
        get() = sp.getFloat("max_speed", 1.50f).coerceIn(1.20f, 1.80f)
        set(v) = sp.edit().putFloat("max_speed", v.coerceIn(1.20f, 1.80f)).apply()

    var voicePitch: Float
        get() = sp.getFloat("voice_pitch", 1.0f).coerceIn(0.75f, 1.25f)
        set(v) = sp.edit().putFloat("voice_pitch", v.coerceIn(0.75f, 1.25f)).apply()

    var duckVolume: Float
        get() = sp.getFloat("duck_volume", 0.0f).coerceIn(0.0f, 0.35f)
        set(v) = sp.edit().putFloat("duck_volume", v.coerceIn(0.0f, 0.35f)).apply()

    var gapRestoreSec: Float
        get() = sp.getFloat("gap_restore_sec", 1.8f).coerceIn(0.5f, 4.0f)
        set(v) = sp.edit().putFloat("gap_restore_sec", v.coerceIn(0.5f, 4.0f)).apply()

    var ytCcFontSize: Int
        get() = sp.getInt("yt_cc_font_size", 9).coerceIn(7, 18)
        set(v) = sp.edit().putInt("yt_cc_font_size", v.coerceIn(7, 18)).apply()

    var autoSlowEnabled: Boolean
        get() = sp.getBoolean("auto_slow", true)
        set(v) = sp.edit().putBoolean("auto_slow", v).apply()

    var subtitleOverlayEnabled: Boolean
        get() = sp.getBoolean("subtitle_overlay", true)
        set(v) = sp.edit().putBoolean("subtitle_overlay", v).apply()

    var backgroundPlayEnabled: Boolean
        get() = sp.getBoolean("bg_play", true)
        set(v) = sp.edit().putBoolean("bg_play", v).apply()

    fun getCustomWords(): LinkedHashMap<String, String> {
        val raw = sp.getString("custom_words_json", null)
        if (raw.isNullOrBlank()) {
            return LinkedHashMap(DEFAULT_CUSTOM_WORDS)
        }
        val map = LinkedHashMap<String, String>()
        try {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k, "")
                if (k.isNotBlank() && v.isNotBlank()) {
                    map[k] = v
                }
            }
        } catch (_: Exception) {
            return LinkedHashMap(DEFAULT_CUSTOM_WORDS)
        }
        return map
    }

    fun saveCustomWords(map: Map<String, String>) {
        val obj = JSONObject()
        for ((k, v) in map) {
            if (k.isNotBlank() && v.isNotBlank()) {
                obj.put(k.trim(), v.trim())
            }
        }
        sp.edit().putString("custom_words_json", obj.toString()).apply()
    }

    fun getBookmarks(): MutableList<BookmarkItem> {
        val raw = sp.getString("bookmarks_json", "[]") ?: "[]"
        val out = mutableListOf<BookmarkItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val title = o.optString("title", "")
                val url = o.optString("url", "")
                if (url.isNotBlank()) {
                    out.add(BookmarkItem(if (title.isBlank()) url else title, url))
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun saveBookmarks(items: List<BookmarkItem>) {
        val arr = JSONArray()
        for (it in items) {
            val o = JSONObject()
            o.put("title", it.title)
            o.put("url", it.url)
            arr.put(o)
        }
        sp.edit().putString("bookmarks_json", arr.toString()).apply()
    }

    fun addBookmark(title: String, url: String) {
        val list = getBookmarks()
        list.removeAll { it.url == url }
        list.add(0, BookmarkItem(title.ifBlank { url }, url))
        saveBookmarks(list)
    }

    fun removeBookmark(url: String) {
        val list = getBookmarks()
        list.removeAll { it.url == url }
        saveBookmarks(list)
    }
}
