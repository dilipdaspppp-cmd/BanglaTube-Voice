package com.banglatube.voice

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class GeminiTranslator(
    context: Context,
    private val prefs: PrefsStore
) {

    interface Callback {
        fun onBatchTranslated(videoId: String, updates: Map<Int, Pair<String, String>>)
        fun onStatusNotice(message: String)
    }

    companion object {
        private const val MAX_CACHED_VIDEOS = 15
        private const val SYSTEM_PROMPT =
            "You are a fast, natural Bengali (Bangla) subtitle translator for YouTube videos. " +
            "Translate each numbered line into clear, natural spoken Bengali suitable for text-to-speech. " +
            "Keep the exact [number] prefix for every line. " +
            "Do not merge, split, skip, or add lines. Output ONLY the translated numbered lines."

        private val EXCLUDED_MODEL_TAGS = listOf(
            "image", "imagen", "veo", "embedding", "aqa", "tts", "audio",
            "live", "lyria", "robotics", "computer-use", "deep-research",
            "vision", "dialog", "learnlm"
        )
    }

    private val transCacheDir = File(context.applicationContext.filesDir, "btv_trans_cache").apply { mkdirs() }
    private val cacheFileLock = Any()

    private val translationExecutor = Executors.newSingleThreadExecutor()
    private val checkExecutor = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger(0)
    private val checkGen = AtomicInteger(0)
    private val keyCooldownUntil = LongArray(4) // 1..3
    private val lineRe = Regex("^\\s*\\[(\\d+)\\]\\s*(.+)$")
    private val safeFileRe = Regex("[^A-Za-z0-9_-]")
    private val stateLock = Any()

    private var activeVideoId = ""
    private var activeCues: List<Cue> = emptyList()
    private var activeCustomWords: Map<String, String> = emptyMap()
    private var activeCallback: Callback? = null
    private val translatedIndices = mutableSetOf<Int>()
    private val attemptedIndices = mutableSetOf<Int>()
    private var workerRunning = false
    private var activeWorkerGen = 0
    private var pendingStartIdx = -1
    private var consecutiveFail = 0
    private var cooldownUntilMs = 0L

    @Volatile private var currentKeySlot = 1
    @Volatile private var shutdownFlag = false

    private fun cacheFileFor(videoId: String): File {
        val safe = safeFileRe.replace(videoId, "_").take(64).ifBlank { "vid" }
        return File(transCacheDir, "$safe.json")
    }

    fun loadCachedTranslations(videoId: String): Map<String, String> {
        if (videoId.isBlank()) return emptyMap()
        synchronized(cacheFileLock) {
            val f = cacheFileFor(videoId)
            if (!f.exists()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            try {
                val obj = JSONObject(f.readText(Charsets.UTF_8))
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optString(k, "")
                    if (k.isNotBlank() && v.isNotBlank()) out[k] = v
                }
                f.setLastModified(System.currentTimeMillis())
            } catch (_: Exception) {
            }
            return out
        }
    }

    private fun saveCachedTranslations(videoId: String, entries: Map<String, String>) {
        if (videoId.isBlank() || entries.isEmpty()) return
        synchronized(cacheFileLock) {
            try {
                transCacheDir.mkdirs()
                val f = cacheFileFor(videoId)
                val obj = if (f.exists()) {
                    try { JSONObject(f.readText(Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
                } else {
                    JSONObject()
                }
                for ((src, dst) in entries) {
                    if (src.isNotBlank() && dst.isNotBlank()) {
                        obj.put(src, dst)
                    }
                }
                f.writeText(obj.toString(), Charsets.UTF_8)
                f.setLastModified(System.currentTimeMillis())
                pruneOldCacheFilesLocked()
            } catch (_: Exception) {
            }
        }
    }

    private fun pruneOldCacheFilesLocked() {
        val files = transCacheDir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") } ?: return
        if (files.size <= MAX_CACHED_VIDEOS) return
        val sorted = files.sortedByDescending { it.lastModified() }
        for (i in MAX_CACHED_VIDEOS until sorted.size) {
            try { sorted[i].delete() } catch (_: Exception) {}
        }
    }

    fun getCachedVideoCount(): Int {
        synchronized(cacheFileLock) {
            return transCacheDir.listFiles()?.count { it.isFile && it.name.endsWith(".json") } ?: 0
        }
    }

    fun clearTranslationCache(): Int {
        synchronized(cacheFileLock) {
            val files = transCacheDir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") } ?: return 0
            var removed = 0
            for (f in files) {
                if (try { f.delete() } catch (_: Exception) { false }) removed++
            }
            return removed
        }
    }

    fun resetForVideo(videoId: String) {
        generation.incrementAndGet()
        synchronized(stateLock) {
            activeVideoId = videoId
            activeCues = emptyList()
            activeCallback = null
            translatedIndices.clear()
            attemptedIndices.clear()
            pendingStartIdx = -1
            workerRunning = false
            consecutiveFail = 0
            cooldownUntilMs = 0L
        }
    }

    fun pauseTranslation() {
        generation.incrementAndGet()
        synchronized(stateLock) {
            pendingStartIdx = -1
            workerRunning = false
        }
    }

    fun cancelAll() {
        pauseTranslation()
    }

    fun cancelChecks() {
        checkGen.incrementAndGet()
    }

    fun resetKeyCooldowns() {
        for (i in keyCooldownUntil.indices) {
            keyCooldownUntil[i] = 0L
        }
        currentKeySlot = 1
        synchronized(stateLock) {
            consecutiveFail = 0
            cooldownUntilMs = 0L
            attemptedIndices.clear()
        }
    }

    fun getSelectedModelName(): String = prefs.geminiModel

    fun requestWindowTranslation(
        videoId: String,
        cues: List<Cue>,
        startCueIndex: Int,
        customWords: Map<String, String>,
        callback: Callback
    ) {
        if (shutdownFlag || videoId.isBlank() || cues.isEmpty()) return
        if (prefs.getGeminiKeys().isEmpty()) return

        val now = System.currentTimeMillis()
        var shouldLaunch = false
        var myGen = 0

        synchronized(stateLock) {
            if (now < cooldownUntilMs) return
            if (activeVideoId != videoId) {
                activeVideoId = videoId
                translatedIndices.clear()
                attemptedIndices.clear()
                consecutiveFail = 0
                cooldownUntilMs = 0L
            }
            activeCues = cues
            activeCustomWords = customWords
            activeCallback = callback

            val total = cues.size
            val safeStart = startCueIndex.coerceIn(0, total - 1)
            val lookEnd = minOf(total - 1, safeStart + 6)
            var needsWork = false
            for (i in safeStart..lookEnd) {
                if (i !in translatedIndices && i !in attemptedIndices && !cues[i].readyToSpeak) {
                    needsWork = true
                    break
                }
            }
            if (!needsWork) return

            pendingStartIdx = safeStart
            if (!workerRunning) {
                myGen = generation.get()
                activeWorkerGen = myGen
                workerRunning = true
                shouldLaunch = true
            }
        }

        if (shouldLaunch) {
            translationExecutor.execute {
                runWindowLoop(videoId, myGen)
            }
        }
    }

    private fun runWindowLoop(videoId: String, myGen: Int) {
        try {
            while (true) {
                var cuesSnap: List<Cue> = emptyList()
                var customSnap: Map<String, String> = emptyMap()
                var cbSnap: Callback? = null
                var linesToSend: List<Pair<Int, String>> = emptyList()

                synchronized(stateLock) {
                    if (shutdownFlag || myGen != generation.get() || activeVideoId != videoId || pendingStartIdx < 0) {
                        if (activeWorkerGen == myGen) workerRunning = false
                        return
                    }
                    if (System.currentTimeMillis() < cooldownUntilMs) {
                        pendingStartIdx = -1
                        if (activeWorkerGen == myGen) workerRunning = false
                        return
                    }

                    val startIdx = pendingStartIdx
                    pendingStartIdx = -1
                    cuesSnap = activeCues
                    customSnap = activeCustomWords
                    cbSnap = activeCallback

                    val total = cuesSnap.size
                    if (total == 0) return

                    val safeStart = startIdx.coerceIn(0, total - 1)
                    val lookEnd = minOf(total - 1, safeStart + 6)
                    var firstMissing = -1
                    for (i in safeStart..lookEnd) {
                        if (i !in translatedIndices && i !in attemptedIndices && !cuesSnap[i].readyToSpeak) {
                            firstMissing = i
                            break
                        }
                    }
                    if (firstMissing < 0) {
                        if (pendingStartIdx >= 0) return@synchronized
                        if (activeWorkerGen == myGen) workerRunning = false
                        return
                    }

                    val batchSize = if (translatedIndices.isEmpty()) 10 else 16
                    val picked = mutableListOf<Pair<Int, String>>()
                    var idx = firstMissing
                    while (idx < total && picked.size < batchSize) {
                        if (idx !in translatedIndices && idx !in attemptedIndices && !cuesSnap[idx].readyToSpeak) {
                            picked.add(idx to cuesSnap[idx].displayText)
                        }
                        idx++
                    }
                    linesToSend = picked
                }

                if (linesToSend.isEmpty() || cbSnap == null) continue

                val batchRes = translateBatchWithRotation(linesToSend, cbSnap!!)
                if (shutdownFlag || myGen != generation.get()) return

                if (batchRes.modelBroken) {
                    synchronized(stateLock) {
                        cooldownUntilMs = System.currentTimeMillis() + 3_600_000L
                        pendingStartIdx = -1
                        if (activeWorkerGen == myGen) workerRunning = false
                    }
                    return
                }

                val translated = batchRes.translations
                if (translated != null && translated.isNotEmpty()) {
                    val updates = LinkedHashMap<Int, Pair<String, String>>()
                    val origByIdx = linesToSend.toMap()
                    val cachePairs = LinkedHashMap<String, String>()
                    for ((idx, bnRaw) in translated) {
                        val cleanBn = bnRaw.trim()
                        if (cleanBn.isNotEmpty()) {
                            val spoken = BanglaNormalizer.normalize(cleanBn, customSnap).ifBlank { cleanBn }
                            updates[idx] = cleanBn to spoken
                            val orig = origByIdx[idx]
                            if (!orig.isNullOrBlank()) {
                                cachePairs[orig] = cleanBn
                            }
                        }
                    }
                    synchronized(stateLock) {
                        consecutiveFail = 0
                        if (activeVideoId == videoId) {
                            // কোনো লাইন মডেল স্কিপ করলেও যেন বারবার রিকোয়েস্ট না যায়
                            for ((sentIdx, _) in linesToSend) {
                                attemptedIndices.add(sentIdx)
                            }
                            translatedIndices.addAll(updates.keys)
                        }
                    }
                    if (cachePairs.isNotEmpty()) {
                        saveCachedTranslations(videoId, cachePairs)
                    }
                    if (updates.isNotEmpty()) {
                        cbSnap!!.onBatchTranslated(videoId, updates)
                    }
                } else {
                    var hitLimit = false
                    synchronized(stateLock) {
                        consecutiveFail++
                        if (consecutiveFail >= 2) {
                            cooldownUntilMs = System.currentTimeMillis() + 30_000L
                            pendingStartIdx = -1
                            hitLimit = true
                        }
                    }
                    if (hitLimit) {
                        cbSnap!!.onStatusNotice("সব Gemini API Key-এর লিমিট শেষ বা নেটওয়ার্ক সমস্যা — কিছুক্ষণ পর আবার চেষ্টা করুন")
                    }
                }
            }
        } finally {
            synchronized(stateLock) {
                if (activeWorkerGen == myGen) {
                    workerRunning = false
                }
            }
        }
    }

    fun fetchTextModels(onDone: (Boolean, List<String>, String) -> Unit) {
        val keys = prefs.getGeminiKeys()
        if (keys.isEmpty()) {
            onDone(false, emptyList(), "আগে কমপক্ষে একটি Gemini API Key বসান")
            return
        }
        val myCheck = checkGen.incrementAndGet()
        checkExecutor.execute {
            if (shutdownFlag || myCheck != checkGen.get()) return@execute
            var lastErr = "মডেল তালিকা আনা যায়নি"
            for ((slot, key) in keys) {
                if (shutdownFlag || myCheck != checkGen.get()) return@execute
                var conn: HttpURLConnection? = null
                try {
                    val url = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100"
                    conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10000
                        readTimeout = 15000
                        setRequestProperty("x-goog-api-key", key)
                    }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val body = if (stream != null) {
                        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
                    } else {
                        ""
                    }
                    if (code in 200..299) {
                        val filtered = parseTextModelsFromList(body)
                        if (filtered.isNotEmpty()) {
                            prefs.saveCachedModels(filtered)
                            onDone(true, filtered, "✅ ${filtered.size}টি চালু টেক্সট মডেল পাওয়া গেছে (Key $slot)")
                            return@execute
                        } else {
                            lastErr = "কোনো টেক্সট মডেল পাওয়া যায়নি"
                        }
                    } else {
                        lastErr = "Key $slot এরর ($code)"
                    }
                } catch (e: Exception) {
                    lastErr = "নেটওয়ার্ক সমস্যা: ${e.message ?: ""}"
                } finally {
                    try { conn?.disconnect() } catch (_: Exception) {}
                }
            }
            if (!shutdownFlag && myCheck == checkGen.get()) {
                onDone(false, emptyList(), "❌ $lastErr")
            }
        }
    }

    private fun parseTextModelsFromList(json: String): List<String> {
        val found = LinkedHashSet<String>()
        try {
            val root = JSONObject(json)
            val arr = root.optJSONArray("models") ?: return emptyList()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val methods = obj.optJSONArray("supportedGenerationMethods") ?: continue
                var supportsText = false
                for (j in 0 until methods.length()) {
                    if (methods.optString(j, "") == "generateContent") {
                        supportsText = true
                        break
                    }
                }
                if (!supportsText) continue

                val id = obj.optString("name", "").removePrefix("models/").trim()
                val low = id.lowercase(Locale.ROOT)
                if (!low.startsWith("gemini-")) continue
                if (EXCLUDED_MODEL_TAGS.any { low.contains(it) }) continue
                found.add(id)
            }
        } catch (_: Exception) {
            return emptyList()
        }

        return found.sortedWith(compareBy<String>(
            { m ->
                val l = m.lowercase(Locale.ROOT)
                when {
                    l.contains("flash-lite") -> 0
                    l.contains("flash") -> 1
                    l.contains("pro") -> 2
                    else -> 3
                }
            },
            { m -> -extractVersionScore(m) },
            { it }
        ))
    }

    private fun extractVersionScore(name: String): Double {
        val m = Regex("gemini-(\\d+(?:\\.\\d+)?)").find(name.lowercase(Locale.ROOT))
        return m?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
    }

    fun checkModelLive(
        modelName: String,
        onDone: (Boolean, String) -> Unit
    ) {
        val cleanModel = modelName.trim()
        if (cleanModel.isEmpty()) {
            onDone(false, "⚠ কোনো মডেল সিলেক্ট করা হয়নি")
            return
        }
        val keys = prefs.getGeminiKeys()
        if (keys.isEmpty()) {
            onDone(false, "⚠ চেক করতে আগে কমপক্ষে Key 1 বসান")
            return
        }

        val myCheck = checkGen.incrementAndGet()
        checkExecutor.execute {
            if (shutdownFlag || myCheck != checkGen.get()) return@execute
            val sb = StringBuilder()
            var anyOk = false
            var modelNotFound = false

            for ((slot, key) in keys) {
                if (shutdownFlag || myCheck != checkGen.get()) return@execute
                val t0 = System.currentTimeMillis()
                prefs.incrementApiUsage(slot)
                val res = executeHttpRequest(cleanModel, key, "[0] Hello")
                val ms = System.currentTimeMillis() - t0
                if (shutdownFlag || myCheck != checkGen.get()) return@execute

                when {
                    res.ok -> {
                        anyOk = true
                        sb.append("✅ Key $slot: কাজ করছে (${ms}ms)\n")
                    }
                    res.code == 404 -> {
                        modelNotFound = true
                        sb.append("❌ মডেল '$cleanModel' বন্ধ বা পাওয়া যায়নি (404)\n")
                        break
                    }
                    res.code == 429 -> {
                        sb.append("⚠ Key $slot: লিমিট শেষ (429)\n")
                    }
                    res.code == 400 || res.code == 401 || res.code == 403 -> {
                        sb.append("❌ Key $slot: কী ভুল বা ব্লক (${res.code})\n")
                    }
                    else -> {
                        sb.append("❌ Key $slot: এরর (${res.code})\n")
                    }
                }
            }

            if (shutdownFlag || myCheck != checkGen.get()) return@execute
            val header = when {
                anyOk -> "✅ '$cleanModel' প্রস্তুত — এটি দিয়ে অনুবাদ চলবে:\n"
                modelNotFound -> "❌ এই মডেলটি চালু নেই — চাইলে '🗑 মুছুন' চেপে বাদ দিন:\n"
                else -> "⚠ '$cleanModel' এখন সাড়া দেয়নি:\n"
            }
            onDone(anyOk, (header + sb.toString()).trim())
        }
    }

    private data class BatchOutcome(
        val translations: Map<Int, String>?,
        val modelBroken: Boolean = false
    )

    private fun translateBatchWithRotation(
        items: List<Pair<Int, String>>,
        callback: Callback
    ): BatchOutcome {
        val keys = prefs.getGeminiKeys()
        if (keys.isEmpty()) return BatchOutcome(null)
        val model = prefs.geminiModel

        val prompt = buildString {
            for ((idx, txt) in items) {
                append('[').append(idx).append("] ").append(txt.replace('\n', ' ')).append('\n')
            }
        }.trim()

        val now = System.currentTimeMillis()
        val ordered = mutableListOf<Pair<Int, String>>()
        val startPos = keys.indexOfFirst { it.first >= currentKeySlot }.let { if (it < 0) 0 else it }
        for (i in keys.indices) {
            ordered.add(keys[(startPos + i) % keys.size])
        }

        val ready = ordered.filter { now >= keyCooldownUntil[it.first] }
        val candidates = if (ready.isNotEmpty()) ready else ordered

        for (attemptIdx in candidates.indices) {
            val (slot, key) = candidates[attemptIdx]
            currentKeySlot = slot
            prefs.incrementApiUsage(slot)
            val res = executeHttpRequest(model, key, prompt)

            if (res.ok) {
                val parsed = parseNumberedOutput(res.text, items)
                if (parsed.isNotEmpty()) return BatchOutcome(parsed)
            } else if (res.code == 404) {
                callback.onStatusNotice("মডেল '$model' বন্ধ বা পাওয়া যায়নি (404) — ⚙ সেটিংস থেকে অন্য চালু মডেল সিলেক্ট করুন")
                return BatchOutcome(null, modelBroken = true)
            } else if (res.code == 429) {
                keyCooldownUntil[slot] = System.currentTimeMillis() + 65_000L
                val nextSlot = candidates.getOrNull(attemptIdx + 1)?.first
                if (nextSlot != null) {
                    currentKeySlot = nextSlot
                    callback.onStatusNotice("Gemini Key $slot লিমিট শেষ — Key $nextSlot-এ সুইচ হয়েছে")
                }
            } else if (res.code == 400 || res.code == 401 || res.code == 403) {
                keyCooldownUntil[slot] = System.currentTimeMillis() + 600_000L
                val nextSlot = candidates.getOrNull(attemptIdx + 1)?.first
                if (nextSlot != null) {
                    currentKeySlot = nextSlot
                    callback.onStatusNotice("Gemini Key $slot কাজ করছে না — Key $nextSlot-এ সুইচ হয়েছে")
                }
            } else if (res.code == 500 || res.code == 503) {
                try { Thread.sleep(1000) } catch (_: Exception) {}
                prefs.incrementApiUsage(slot)
                val retry = executeHttpRequest(model, key, prompt)
                if (retry.ok) {
                    val parsed = parseNumberedOutput(retry.text, items)
                    if (parsed.isNotEmpty()) return BatchOutcome(parsed)
                }
            }
        }
        return BatchOutcome(null)
    }

    private data class ApiResult(val ok: Boolean, val code: Int, val text: String, val error: String)

    private fun executeHttpRequest(model: String, apiKey: String, userPrompt: String): ApiResult {
        var conn: HttpURLConnection? = null
        return try {
            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12000
                readTimeout = 25000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }

            val body = JSONObject().apply {
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT)))
                })
                put("contents", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                }))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.2)
                })
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { w ->
                w.write(body.toString())
                w.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respText = if (stream != null) {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            } else {
                ""
            }

            if (code in 200..299) {
                val extracted = extractTextFromResponse(respText)
                if (extracted.isNotBlank()) {
                    ApiResult(true, code, extracted, "")
                } else {
                    ApiResult(false, code, "", "Empty response")
                }
            } else {
                ApiResult(false, code, "", respText)
            }
        } catch (e: Exception) {
            ApiResult(false, -1, "", e.message ?: "Network error")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun extractTextFromResponse(json: String): String {
        return try {
            val root = JSONObject(json)
            val cands = root.optJSONArray("candidates") ?: return ""
            if (cands.length() == 0) return ""
            val content = cands.optJSONObject(0)?.optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                if (p.optBoolean("thought", false)) continue
                val t = p.optString("text", "")
                if (t.isNotEmpty()) sb.append(t)
            }
            sb.toString().trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun parseNumberedOutput(raw: String, sentItems: List<Pair<Int, String>>): Map<Int, String> {
        val out = LinkedHashMap<Int, String>()
        val validIds = sentItems.map { it.first }.toSet()
        for (line in raw.replace("\r", "").split("\n")) {
            val m = lineRe.find(line) ?: continue
            val idx = m.groupValues[1].toIntOrNull() ?: continue
            val txt = m.groupValues[2].trim()
            if (idx in validIds && txt.isNotEmpty()) {
                out[idx] = txt
            }
        }
        if (out.isEmpty()) {
            val plain = raw.replace("\r", "").split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            if (plain.size == sentItems.size) {
                for (i in sentItems.indices) {
                    out[sentItems[i].first] = plain[i]
                }
            }
        }
        return out
    }

    fun shutdown() {
        shutdownFlag = true
        generation.incrementAndGet()
        checkGen.incrementAndGet()
        translationExecutor.shutdownNow()
        checkExecutor.shutdownNow()
    }
}
