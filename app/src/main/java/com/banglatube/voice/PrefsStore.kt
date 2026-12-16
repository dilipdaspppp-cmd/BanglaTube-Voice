package com.banglatube.voice

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class BookmarkItem(val title: String, val url: String)
data class VoiceOption(val id: String, val label: String)

class PrefsStore(context: Context) {
    private val sp = context.getSharedPreferences("banglatube_voice_prefs", Context.MODE_PRIVATE)

    companion object {
        const val ENGINE_AUTO = "auto"
        const val ENGINE_EDGE = "edge"
        const val ENGINE_GOOGLE = "google"

        val VOICE_OPTIONS = listOf(
            VoiceOption("bn-IN-TanishaaNeural", "পশ্চিমবঙ্গ নারী (তানিশা)"),
            VoiceOption("bn-IN-BashkarNeural", "পশ্চিমবঙ্গ পুরুষ (ভাস্কর)"),
            VoiceOption("bn-BD-NabanitaNeural", "বাংলাদেশ নারী (নবনীতা)"),
            VoiceOption("bn-BD-PradeepNeural", "বাংলাদেশ পুরুষ (প্রদীপ)")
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

    var engineMode: String
        get() = sp.getString("engine_mode", ENGINE_AUTO) ?: ENGINE_AUTO
        set(v) = sp.edit().putString("engine_mode", v).apply()

    var voiceId: String
        get() = sp.getString("voice_id", VOICE_OPTIONS[0].id) ?: VOICE_OPTIONS[0].id
        set(v) = sp.edit().putString("voice_id", v).apply()

    var baseSpeed: Float
        get() = sp.getFloat("base_speed", 1.0f).coerceIn(0.85f, 1.35f)
        set(v) = sp.edit().putFloat("base_speed", v.coerceIn(0.85f, 1.35f)).apply()

    var maxSpeed: Float
        get() = sp.getFloat("max_speed", 1.50f).coerceIn(1.20f, 1.80f)
        set(v) = sp.edit().putFloat("max_speed", v.coerceIn(1.20f, 1.80f)).apply()

    var duckVolume: Float
        get() = sp.getFloat("duck_volume", 0.0f).coerceIn(0.0f, 0.35f)
        set(v) = sp.edit().putFloat("duck_volume", v.coerceIn(0.0f, 0.35f)).apply()

    var gapRestoreSec: Float
        get() = sp.getFloat("gap_restore_sec", 1.8f).coerceIn(0.5f, 4.0f)
        set(v) = sp.edit().putFloat("gap_restore_sec", v.coerceIn(0.5f, 4.0f)).apply()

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
