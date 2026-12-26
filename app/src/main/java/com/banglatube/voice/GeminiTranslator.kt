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
            "Keep the exact [number] prefix for every line on its own line. " +
            "Do not merge, split, skip, or add lines. Output ONLY the translated numbered lines."

        private const val COLAB_PROMPT_PREFIX =
            "Translate each numbered subtitle line below into natural spoken Bengali (Bangla) for voice narration. " +
            "Keep EVERY numbered item on a SEPARATE line with its exact English digit prefix like [1], [2], [3]. " +
            "Do NOT merge lines into one paragraph and do NOT add any notes. Output ONLY the translated numbered lines:\n\n"

        private val EXCLUDED_MODEL_TAGS = listOf(
            "image", "imagen", "veo", "embedding", "aqa", "tts", "audio",
            "live", "lyria", "robotics", "computer-use", "deep-research",
            "vision", "dialog", "learnlm"
        )

        private val SKIP_GRADIO_ENDPOINTS = listOf(
            "clear", "reset", "delete", "retry", "undo", "like", "vote",
            "flag", "stop", "cancel", "load", "example", "new_chat", "newchat"
        )
    }

    private data class GradioParamSpec(
        val name: String,
        val label: String,
        val component: String,
        val type: String,
        val hasDefault: Boolean,
        val defaultVal: Any?
    )

    private data class GradioEndpointSpec(
        val baseUrl: String,
        val apiPrefix: String,
        val endpointName: String,
        val isUnnamed: Boolean,
        val fnIndex: Int,
        val promptParamIdx: Int,
        val promptIsMultimodal: Boolean,
        val params: List<GradioParamSpec>
    )

    private val transCacheDir = File(context.applicationContext.filesDir, "btv_trans_cache").apply { mkdirs() }
    private val cacheFileLock = Any()

    private val translationExecutor = Executors.newSingleThreadExecutor()
    private val checkExecutor = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger(0)
    private val checkGen = AtomicInteger(0)
    private val keyCooldownUntil = LongArray(4) // 1..3
    private val lineRe = Regex("^\\s*\\[(\\d+)\\]\\s*(.+)$")
    private val altLineRe = Regex("^\\s*(?:\\*\\*)?(?:\\[)?(\\d+)(?:\\]|[.:)])(?:\\*\\*)?\\s*(.+)$")
    private val bracketMarkerRe = Regex("(?:^|[\\r\\n\\s])\\[(\\d+)\\]\\s*")
    private val boldBracketRe = Regex("\\*\\*\\s*(\\[[0-9\u09E6-\u09EF]+\\])\\s*\\*\\*")
    private val bnBracketDigitsRe = Regex("\\[([0-9\u09E6-\u09EF]+)\\]")
    private val bnLineStartDigitsRe = Regex("(^|\\n)\\s*([0-9\u09E6-\u09EF]+)([.:)])")
    private val codeFenceRe = Regex("```[a-zA-Z]*\\s*|```")
    private val multiSpaceRe = Regex("\\s+")
    private val thinkTagRe = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
    private val unclosedThinkRe = Regex("<think>[\\s\\S]*$", RegexOption.IGNORE_CASE)
    private val safeFileRe = Regex("[^A-Za-z0-9_-]")
    private val stateLock = Any()

    private var activeVideoId = ""
    private var activeCues: List<Cue> = emptyList()
    private var activeCustomWords: Map<String, String> = emptyMap()
    private var activeCallback: Callback? = null
    private var activeUseColab: Boolean = false
    private val translatedIndices = mutableSetOf<Int>()
    private val attemptedIndices = mutableSetOf<Int>()
    private var workerRunning = false
    private var activeWorkerGen = 0
    private var pendingStartIdx = -1
    private var consecutiveFail = 0
    private var cooldownUntilMs = 0L

    @Volatile private var cachedGradioSpec: GradioEndpointSpec? = null
    @Volatile private var currentKeySlot = 1
    @Volatile private var shutdownFlag = false

    fun normalizeColabUrl(raw: String): String {
        val trimmed = raw.trim().substringBefore("?").substringBefore("#").trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    fun clearGradioEndpointCache() {
        cachedGradioSpec = null
    }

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
        useColab: Boolean = false,
        callback: Callback
    ) {
        if (shutdownFlag || videoId.isBlank() || cues.isEmpty()) return
        if (useColab) {
            if (normalizeColabUrl(prefs.colabGradioUrl).isEmpty()) return
        } else {
            if (prefs.getGeminiKeys().isEmpty()) return
        }

        val now = System.currentTimeMillis()
        var shouldLaunch = false
        var myGen = 0

        synchronized(stateLock) {
            if (activeUseColab != useColab) {
                generation.incrementAndGet()
                workerRunning = false
                consecutiveFail = 0
                cooldownUntilMs = 0L
                attemptedIndices.clear()
                activeUseColab = useColab
            }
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
                runWindowLoop(videoId, myGen, useColab)
            }
        }
    }

    private fun runWindowLoop(videoId: String, myGen: Int, useColab: Boolean) {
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

                    // Colab-এ ছোট ব্যাচ (৪–৫টি লাইন) যাতে লোকাল মডেল লাইন মিশিয়ে না ফেলে এবং টাইম সিঙ্ক ঠিক থাকে
                    val batchSize = if (useColab) {
                        if (translatedIndices.isEmpty()) 4 else 5
                    } else {
                        if (translatedIndices.isEmpty()) 10 else 16
                    }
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

                val batchRes = if (useColab) {
                    translateBatchWithColab(linesToSend)
                } else {
                    translateBatchWithRotation(linesToSend, cbSnap!!)
                }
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
                            cooldownUntilMs = System.currentTimeMillis() + (if (useColab) 20_000L else 30_000L)
                            pendingStartIdx = -1
                            hitLimit = true
                        }
                    }
                    if (hitLimit) {
                        val msg = if (useColab) {
                            "Colab Gradio লিংক সাড়া দিচ্ছে না — Colab চালু আছে কি না দেখুন বা ড্রপডাউন থেকে Gemini চালু করুন"
                        } else {
                            "সব Gemini API Key-এর লিমিট শেষ বা নেটওয়ার্ক সমস্যা — কিছুক্ষণ পর আবার চেষ্টা করুন"
                        }
                        cbSnap!!.onStatusNotice(msg)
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

    //==========================================
    // Colab Gradio অটো-ডিটেক্ট ও সিঙ্ক-নিরাপদ অনুবাদ ইঞ্জিন
    //==========================================
    fun testColabGradioUrl(rawUrl: String, onDone: (Boolean, String) -> Unit) {
        val baseUrl = normalizeColabUrl(rawUrl)
        if (baseUrl.isEmpty()) {
            onDone(false, "⚠ আগে একটি Gradio লিংক পেস্ট করুন")
            return
        }
        val myCheck = checkGen.incrementAndGet()
        checkExecutor.execute {
            if (shutdownFlag || myCheck != checkGen.get()) return@execute
            cachedGradioSpec = null
            val t0 = System.currentTimeMillis()
            val testPrompt = COLAB_PROMPT_PREFIX + "[1] Hello, how are you?"
            val res = executeColabRequest(baseUrl, testPrompt)
            val ms = System.currentTimeMillis() - t0
            if (shutdownFlag || myCheck != checkGen.get()) return@execute

            if (res.ok) {
                val cleaned = cleanModelReply(res.text)
                val parsed = parseColabOutput(cleaned, listOf(0 to "Hello, how are you?"))
                val sample = (parsed[0] ?: cleaned).replace("\n", " ").take(45)
                val secStr = String.format(Locale.US, "%.1f", ms / 1000.0)
                onDone(true, "✅ Colab যুক্ত হয়েছে (${secStr}s) · নমুনা: $sample")
            } else {
                val errShort = res.error.replace("\n", " ").take(70)
                val codeTxt = if (res.code > 0) " (${res.code})" else ""
                onDone(false, "❌ Colab কানেক্ট হয়নি$codeTxt — লিংক মেয়াদ শেষ বা Colab বন্ধ থাকতে পারে ($errShort)")
            }
        }
    }

    private fun translateBatchWithColab(items: List<Pair<Int, String>>): BatchOutcome {
        val baseUrl = normalizeColabUrl(prefs.colabGradioUrl)
        if (baseUrl.isEmpty()) return BatchOutcome(null)

        // প্রতি ব্যাচে সবসময় [1], [2], [3]... করে পাঠানো (যাতে লোকাল মডেল বড় নম্বর দেখে গুলিয়ে না ফেলে)
        val prompt = buildString {
            append(COLAB_PROMPT_PREFIX)
            for (i in items.indices) {
                append('[').append(i + 1).append("] ")
                    .append(items[i].second.replace('\n', ' '))
                    .append('\n')
            }
        }.trim()

        var res = executeColabRequest(baseUrl, prompt)
        if (!res.ok && (res.code == 404 || res.code == 422 || res.code == 500 || res.code == -1)) {
            cachedGradioSpec = null
            res = executeColabRequest(baseUrl, prompt)
        }
        if (res.ok) {
            val cleaned = cleanModelReply(res.text)
            val parsed = parseColabOutput(cleaned, items)
            if (parsed.isNotEmpty()) return BatchOutcome(parsed)
        }
        return BatchOutcome(null)
    }

    private fun executeColabRequest(baseUrl: String, prompt: String): ApiResult {
        val low = baseUrl.lowercase(Locale.ROOT)
        if (low.endsWith("/v1/chat/completions") || low.endsWith("/v1")) {
            val endpoint = if (low.endsWith("/v1")) "$baseUrl/chat/completions" else baseUrl
            return executeOpenAiCompatRequest(endpoint, prompt)
        }

        val spec = discoverGradioEndpoint(baseUrl)
        if (spec != null) {
            val res = callGradioSpec(spec, prompt)
            if (res.ok) return res
            if (spec.isUnnamed) return res
        }

        val fallbacks = listOf(
            Pair("/gradio_api", "chat"),
            Pair("/gradio_api", "predict"),
            Pair("", "chat"),
            Pair("", "predict")
        )
        var lastRes = ApiResult(false, -1, "", "Gradio endpoint পাওয়া যায়নি")
        for ((prefix, ep) in fallbacks) {
            if (shutdownFlag) return lastRes
            val fbSpec = GradioEndpointSpec(
                baseUrl = baseUrl,
                apiPrefix = prefix,
                endpointName = ep,
                isUnnamed = false,
                fnIndex = 0,
                promptParamIdx = 0,
                promptIsMultimodal = false,
                params = listOf(GradioParamSpec("message", "", "Textbox", "string", false, null))
            )
            val r = callGradioSpec(fbSpec, prompt)
            if (r.ok) {
                cachedGradioSpec = fbSpec
                return r
            }
            lastRes = r
        }
        return lastRes
    }

    private fun executeOpenAiCompatRequest(endpoint: String, prompt: String): ApiResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15000
                readTimeout = 90000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            val body = JSONObject().apply {
                put("model", "default")
                put("temperature", 0.2)
                put("messages", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                }))
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { w ->
                w.write(body.toString())
                w.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = if (stream != null) BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() } else ""
            if (code in 200..299) {
                val root = JSONObject(text)
                val msg = root.optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content", "")?.trim() ?: ""
                if (msg.isNotBlank()) ApiResult(true, code, msg, "")
                else ApiResult(false, code, "", "Empty response")
            } else {
                ApiResult(false, code, "", text)
            }
        } catch (e: Exception) {
            ApiResult(false, -1, "", e.message ?: "Network error")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun discoverGradioEndpoint(baseUrl: String): GradioEndpointSpec? {
        val cached = cachedGradioSpec
        if (cached != null && cached.baseUrl == baseUrl) return cached

        val prefixes = listOf("/gradio_api", "")
        for (prefix in prefixes) {
            if (shutdownFlag) return null
            val infoText = fetchHttpGet("$baseUrl$prefix/info") ?: continue
            val parsed = parseGradioInfo(baseUrl, prefix, infoText)
            if (parsed != null) {
                cachedGradioSpec = parsed
                return parsed
            }
        }
        return null
    }

    private fun fetchHttpGet(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 15000
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode in 200..299) {
                BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun parseGradioInfo(baseUrl: String, apiPrefix: String, infoJson: String): GradioEndpointSpec? {
        return try {
            val root = JSONObject(infoJson)
            val candidates = mutableListOf<Pair<Int, GradioEndpointSpec>>()

            val named = root.optJSONObject("named_endpoints")
            if (named != null) {
                val keys = named.keys()
                while (keys.hasNext()) {
                    val rawName = keys.next()
                    val epObj = named.optJSONObject(rawName) ?: continue
                    val spec = buildEndpointSpec(baseUrl, apiPrefix, rawName, false, 0, epObj) ?: continue
                    val lowName = rawName.lowercase(Locale.ROOT)
                    if (SKIP_GRADIO_ENDPOINTS.any { lowName.contains(it) }) continue
                    val score = when {
                        lowName.contains("translate") -> 0
                        lowName == "/chat" || lowName.contains("chat") -> 1
                        lowName == "/respond" || lowName.contains("respond") -> 2
                        lowName == "/predict" || lowName.contains("predict") -> 3
                        lowName.contains("generate") || lowName.contains("submit") -> 4
                        else -> 10
                    }
                    candidates.add(score to spec)
                }
            }

            if (candidates.isNotEmpty()) {
                return candidates.minByOrNull { it.first }?.second
            }

            val unnamed = root.optJSONObject("unnamed_endpoints")
            if (unnamed != null) {
                val keys = unnamed.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val fnIdx = key.toIntOrNull() ?: continue
                    val epObj = unnamed.optJSONObject(key) ?: continue
                    val spec = buildEndpointSpec(baseUrl, apiPrefix, key, true, fnIdx, epObj) ?: continue
                    candidates.add(fnIdx to spec)
                }
            }
            candidates.minByOrNull { it.first }?.second
        } catch (_: Exception) {
            null
        }
    }

    private fun buildEndpointSpec(
        baseUrl: String,
        apiPrefix: String,
        rawName: String,
        isUnnamed: Boolean,
        fnIndex: Int,
        epObj: JSONObject
    ): GradioEndpointSpec? {
        val paramsArr = epObj.optJSONArray("parameters") ?: return null
        val params = mutableListOf<GradioParamSpec>()
        var promptIdx = -1
        var bestParamScore = 999
        var promptIsMultimodal = false

        for (i in 0 until paramsArr.length()) {
            val pObj = paramsArr.optJSONObject(i) ?: continue
            val pName = pObj.optString("parameter_name", "").trim()
            val label = pObj.optString("label", "").trim()
            val comp = pObj.optString("component", "").trim()
            val pyType = pObj.optJSONObject("python_type")?.optString("type", "") ?: ""
            val rawType = pObj.optJSONObject("type")?.optString("type", "") ?: ""
            val effType = if (rawType.isNotBlank()) rawType else pyType
            val hasDef = pObj.optBoolean("parameter_has_default", false)
            val defVal: Any? = if (hasDef && pObj.has("parameter_default") && !pObj.isNull("parameter_default")) {
                pObj.get("parameter_default")
            } else {
                null
            }
            params.add(GradioParamSpec(pName, label, comp, effType, hasDef, defVal))

            val compLow = comp.lowercase(Locale.ROOT)
            val nameLow = (pName + " " + label).lowercase(Locale.ROOT)
            val isTextLike = compLow.contains("textbox") ||
                compLow.contains("multimodal") ||
                effType.equals("string", ignoreCase = true) ||
                effType.equals("str", ignoreCase = true)

            if (isTextLike && !nameLow.contains("system") && !nameLow.contains("api_key")) {
                val pScore = when {
                    nameLow.contains("message") || nameLow.contains("msg") -> 0
                    nameLow.contains("prompt") || nameLow.contains("text") || nameLow.contains("input") -> 1
                    compLow.contains("multimodal") -> 2
                    compLow.contains("textbox") -> 3
                    else -> 5 + i
                }
                if (pScore < bestParamScore) {
                    bestParamScore = pScore
                    promptIdx = i
                    promptIsMultimodal = compLow.contains("multimodal")
                }
            }
        }

        if (promptIdx < 0) return null
        return GradioEndpointSpec(
            baseUrl = baseUrl,
            apiPrefix = apiPrefix,
            endpointName = rawName.trimStart('/'),
            isUnnamed = isUnnamed,
            fnIndex = fnIndex,
            promptParamIdx = promptIdx,
            promptIsMultimodal = promptIsMultimodal,
            params = params
        )
    }

    private fun buildGradioDataArray(spec: GradioEndpointSpec, prompt: String): JSONArray {
        val arr = JSONArray()
        for (i in spec.params.indices) {
            val p = spec.params[i]
            if (i == spec.promptParamIdx) {
                if (spec.promptIsMultimodal) {
                    arr.put(JSONObject().apply {
                        put("text", prompt)
                        put("files", JSONArray())
                    })
                } else {
                    arr.put(prompt)
                }
                continue
            }

            val compLow = p.component.lowercase(Locale.ROOT)
            val typeLow = p.type.lowercase(Locale.ROOT)
            val nameLow = (p.name + " " + p.label).lowercase(Locale.ROOT)

            if (compLow.contains("chatbot") || typeLow.contains("list") || typeLow == "array") {
                arr.put(JSONArray())
            } else if (typeLow.contains("bool") || compLow.contains("checkbox")) {
                if (nameLow.contains("think") || nameLow.contains("reason")) {
                    arr.put(false)
                } else if (p.hasDefault && p.defaultVal is Boolean) {
                    arr.put(p.defaultVal)
                } else {
                    arr.put(false)
                }
            } else if (p.hasDefault && p.defaultVal != null) {
                when (val dv = p.defaultVal) {
                    is Boolean -> arr.put(dv)
                    is Int -> arr.put(dv)
                    is Long -> arr.put(dv)
                    is Double -> arr.put(dv)
                    is String -> arr.put(dv)
                    is JSONArray -> arr.put(dv)
                    is JSONObject -> arr.put(dv)
                    else -> arr.put(dv.toString())
                }
            } else if (typeLow.contains("int") || typeLow.contains("float") || typeLow.contains("number")) {
                arr.put(0)
            } else if (typeLow.contains("str") || compLow.contains("textbox")) {
                arr.put("")
            } else {
                arr.put(JSONObject.NULL)
            }
        }
        return arr
    }

    private fun callGradioSpec(spec: GradioEndpointSpec, prompt: String): ApiResult {
        val dataArr = buildGradioDataArray(spec, prompt)

        if (spec.isUnnamed) {
            var conn: HttpURLConnection? = null
            return try {
                val url = "${spec.baseUrl}${spec.apiPrefix}/run/predict"
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15000
                    readTimeout = 90000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                val body = JSONObject().apply {
                    put("fn_index", spec.fnIndex)
                    put("data", dataArr)
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { w ->
                    w.write(body.toString())
                    w.flush()
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val resp = if (stream != null) BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() } else ""
                if (code in 200..299) {
                    val outArr = JSONObject(resp).optJSONArray("data")
                    val txt = if (outArr != null) extractTextFromGradioData(outArr, prompt) else ""
                    if (txt.isNotBlank()) ApiResult(true, code, txt, "")
                    else ApiResult(false, code, "", "Empty Gradio output")
                } else {
                    ApiResult(false, code, "", resp)
                }
            } catch (e: Exception) {
                ApiResult(false, -1, "", e.message ?: "Network error")
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }

        // Gradio 4/5 Two-Step Call API: POST -> event_id -> GET SSE stream
        var postConn: HttpURLConnection? = null
        val eventId: String
        try {
            val callUrl = "${spec.baseUrl}${spec.apiPrefix}/call/${spec.endpointName}"
            postConn = (URL(callUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15000
                readTimeout = 30000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            val body = JSONObject().put("data", dataArr)
            OutputStreamWriter(postConn.outputStream, Charsets.UTF_8).use { w ->
                w.write(body.toString())
                w.flush()
            }
            val code = postConn.responseCode
            val stream = if (code in 200..299) postConn.inputStream else postConn.errorStream
            val resp = if (stream != null) BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() } else ""
            if (code !in 200..299) {
                return ApiResult(false, code, "", resp)
            }
            eventId = JSONObject(resp).optString("event_id", "").trim()
            if (eventId.isEmpty()) {
                return ApiResult(false, code, "", "Missing event_id")
            }
        } catch (e: Exception) {
            return ApiResult(false, -1, "", e.message ?: "Gradio POST failed")
        } finally {
            try { postConn?.disconnect() } catch (_: Exception) {}
        }

        var getConn: HttpURLConnection? = null
        return try {
            val sseUrl = "${spec.baseUrl}${spec.apiPrefix}/call/${spec.endpointName}/$eventId"
            getConn = (URL(sseUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 90000
                setRequestProperty("Accept", "text/event-stream")
            }
            val code = getConn.responseCode
            if (code !in 200..299) {
                val err = getConn.errorStream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } } ?: ""
                return ApiResult(false, code, "", err)
            }

            var lastEvent = ""
            var completedJson = ""
            var lastGeneratingJson = ""
            var errPayload = ""

            BufferedReader(InputStreamReader(getConn.inputStream, Charsets.UTF_8)).use { reader ->
                var line = reader.readLine()
                while (line != null && !shutdownFlag) {
                    when {
                        line.startsWith("event:") -> {
                            lastEvent = line.substringAfter("event:").trim()
                        }
                        line.startsWith("data:") -> {
                            val d = line.substringAfter("data:").trim()
                            when (lastEvent) {
                                "complete" -> {
                                    completedJson = d
                                    break
                                }
                                "generating" -> {
                                    lastGeneratingJson = d
                                }
                                "error" -> {
                                    errPayload = d
                                    break
                                }
                            }
                        }
                    }
                    line = reader.readLine()
                }
            }

            if (errPayload.isNotBlank()) {
                return ApiResult(false, 500, "", errPayload)
            }

            val finalJson = completedJson.ifBlank { lastGeneratingJson }
            if (finalJson.isBlank()) {
                return ApiResult(false, code, "", "Empty SSE response")
            }

            val outArr = JSONArray(finalJson)
            val reply = extractTextFromGradioData(outArr, prompt)
            if (reply.isNotBlank()) {
                ApiResult(true, code, reply, "")
            } else {
                ApiResult(false, code, "", "Could not parse Gradio output")
            }
        } catch (e: Exception) {
            ApiResult(false, -1, "", e.message ?: "Gradio stream error")
        } finally {
            try { getConn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun extractContentField(obj: JSONObject): String {
        val raw = obj.opt("content") ?: return ""
        if (raw is String) return raw.trim()
        if (raw is JSONArray) {
            val sb = StringBuilder()
            for (i in 0 until raw.length()) {
                val part = raw.opt(i)
                if (part is String) {
                    sb.append(part)
                } else if (part is JSONObject) {
                    val t = part.optString("text", "")
                    if (t.isNotEmpty()) sb.append(t)
                }
            }
            return sb.toString().trim()
        }
        return ""
    }

    private fun extractTextFromGradioData(arr: JSONArray, sentPrompt: String): String {
        val candidates = mutableListOf<String>()

        for (i in 0 until arr.length()) {
            val el = arr.opt(i) ?: continue
            when (el) {
                is String -> {
                    val s = el.trim()
                    if (s.isNotEmpty() && s != sentPrompt) candidates.add(s)
                }
                is JSONArray -> {
                    if (el.length() > 0) {
                        for (k in el.length() - 1 downTo 0) {
                            val item = el.opt(k)
                            if (item is JSONObject) {
                                val role = item.optString("role", "")
                                if (role.equals("assistant", ignoreCase = true) || role.isEmpty()) {
                                    val c = extractContentField(item)
                                    if (c.isNotEmpty() && c != sentPrompt) {
                                        candidates.add(c)
                                        break
                                    }
                                }
                            } else if (item is JSONArray && item.length() >= 2) {
                                val bot = item.optString(1, "").trim()
                                if (bot.isNotEmpty() && bot != sentPrompt) {
                                    candidates.add(bot)
                                    break
                                }
                            }
                        }
                    }
                }
                is JSONObject -> {
                    val t = el.optString("text", "").ifBlank {
                        extractContentField(el).ifBlank { el.optString("value", "") }
                    }.trim()
                    if (t.isNotEmpty() && t != sentPrompt) candidates.add(t)
                }
            }
        }

        if (candidates.isEmpty()) return ""
        val numberedMatch = candidates.firstOrNull { c ->
            val cl = normalizeMarkers(cleanModelReply(c))
            bracketMarkerRe.containsMatchIn(cl)
        }
        return numberedMatch ?: candidates.first()
    }

    private fun bnDigitsToAscii(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            if (ch in '\u09E6'..'\u09EF') {
                sb.append(('0'.code + (ch.code - '\u09E6'.code)).toChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun cleanModelReply(raw: String): String {
        var s = thinkTagRe.replace(raw, "")
        if (s.contains("<think>", ignoreCase = true)) {
            s = unclosedThinkRe.replace(s, "")
        }
        s = codeFenceRe.replace(s, "")
        return s.replace("\r", "").trim()
    }

    private fun normalizeMarkers(raw: String): String {
        var s = boldBracketRe.replace(raw, "$1")
        s = bnBracketDigitsRe.replace(s) { m -> "[${bnDigitsToAscii(m.groupValues[1])}]" }
        s = bnLineStartDigitsRe.replace(s) { m -> "${m.groupValues[1]}${bnDigitsToAscii(m.groupValues[2])}${m.groupValues[3]}" }
        return s
    }

    private fun cleanCueSlice(raw: String, cutAtBlankLine: Boolean): String {
        val base = if (cutAtBlankLine) raw.substringBefore("\n\n") else raw
        return multiSpaceRe.replace(base.replace('\n', ' '), " ")
            .trim()
            .removePrefix(":")
            .removePrefix("-")
            .trim()
    }

    private fun splitSentencesKeepingPunct(text: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        for (i in text.indices) {
            val ch = text[i]
            sb.append(ch)
            val isEnd = (ch == '।' || ch == '?' || ch == '!' || ch == '؟') ||
                (ch == '.' && (i + 1 >= text.length || text[i + 1].isWhitespace()))
            if (isEnd) {
                val s = sb.toString().trim()
                if (s.isNotEmpty()) out.add(s)
                sb.setLength(0)
            }
        }
        val rem = sb.toString().trim()
        if (rem.isNotEmpty()) out.add(rem)
        return out
    }

    private fun distributeSegments(
        segments: List<String>,
        sentItems: List<Pair<Int, String>>
    ): Map<Int, String> {
        val out = LinkedHashMap<Int, String>()
        if (segments.isEmpty() || sentItems.isEmpty()) return out

        val n = sentItems.size
        val m = segments.size

        if (m <= n) {
            for (i in 0 until m) {
                out[sentItems[i].first] = segments[i]
            }
            return out
        }

        val totalSrc = sentItems.sumOf { it.second.length.coerceAtLeast(1) }.toDouble()
        val totalSeg = segments.sumOf { it.length.coerceAtLeast(1) }.toDouble()
        var segPos = 0

        for (i in 0 until n) {
            if (segPos >= m) break
            if (i == n - 1) {
                out[sentItems[i].first] = segments.subList(segPos, m).joinToString(" ")
                break
            }
            val remainingItemsAfter = (n - 1) - i
            val targetChars = (sentItems[i].second.length.coerceAtLeast(1) / totalSrc) * totalSeg
            val sb = StringBuilder(segments[segPos])
            segPos++
            while (segPos < m - remainingItemsAfter) {
                val nextLen = segments[segPos].length
                val distNow = kotlin.math.abs(sb.length - targetChars)
                val distWithNext = kotlin.math.abs((sb.length + 1 + nextLen) - targetChars)
                if (distWithNext < distNow) {
                    sb.append(' ').append(segments[segPos])
                    segPos++
                } else {
                    break
                }
            }
            out[sentItems[i].first] = sb.toString().trim()
        }
        return out
    }

    private fun extractByBracketMarkers(
        text: String,
        validIds: Set<Int>,
        requireAscending: Boolean
    ): Map<Int, String> {
        val out = LinkedHashMap<Int, String>()
        val matches = mutableListOf<Pair<Int, MatchResult>>()
        val seen = HashSet<Int>()
        var lastId = Int.MIN_VALUE

        for (m in bracketMarkerRe.findAll(text)) {
            val id = m.groupValues[1].toIntOrNull() ?: continue
            if (id !in validIds || id in seen) continue
            if (requireAscending && id < lastId) continue
            seen.add(id)
            lastId = id
            matches.add(id to m)
        }

        for (k in matches.indices) {
            val (id, curMatch) = matches[k]
            val startPos = curMatch.range.last + 1
            val isLast = (k == matches.size - 1)
            val endPos = if (!isLast) matches[k + 1].second.range.first else text.length
            if (startPos < endPos && startPos <= text.length) {
                val slice = cleanCueSlice(text.substring(startPos, endPos), cutAtBlankLine = isLast)
                if (slice.isNotEmpty()) {
                    out[id] = slice
                }
            }
        }
        return out
    }

    private fun parseColabOutput(raw: String, sentItems: List<Pair<Int, String>>): Map<Int, String> {
        if (sentItems.isEmpty()) return emptyMap()
        val text = normalizeMarkers(raw)
        val n = sentItems.size

        // ১. এক লাইনে বা একাধিক লাইনে থাকা [1]..[N] (অথবা 0-based [0]..[N-1]) আলাদা করে ধরা
        val oneBasedIds = (1..n).toSet()
        val zeroBasedIds = (0 until n).toSet()
        val oneBasedMap = extractByBracketMarkers(text, oneBasedIds, requireAscending = true)
        val zeroBasedMap = extractByBracketMarkers(text, zeroBasedIds, requireAscending = true)

        val mapped = LinkedHashMap<Int, String>()
        if (zeroBasedMap.containsKey(0) && zeroBasedMap.size > oneBasedMap.size) {
            for ((localIdx, txt) in zeroBasedMap) {
                if (localIdx in 0 until n) mapped[sentItems[localIdx].first] = txt
            }
        } else if (oneBasedMap.isNotEmpty()) {
            for ((localNum, txt) in oneBasedMap) {
                if (localNum in 1..n) mapped[sentItems[localNum - 1].first] = txt
            }
        }

        // ২. ব্র্যাকেট না থাকলে "1. ..." বা "1) ..." ফরম্যাট ধরা
        if (mapped.isEmpty()) {
            val lines = text.split("\n")
            val altOne = LinkedHashMap<Int, String>()
            val altZero = LinkedHashMap<Int, String>()
            for (line in lines) {
                val m = altLineRe.find(line) ?: continue
                val num = m.groupValues[1].toIntOrNull() ?: continue
                val txt = cleanCueSlice(m.groupValues[2], cutAtBlankLine = false)
                if (txt.isEmpty()) continue
                if (num in 1..n && num !in altOne) altOne[num] = txt
                if (num in 0 until n && num !in altZero) altZero[num] = txt
            }
            if (altZero.containsKey(0) && altZero.size > altOne.size) {
                for ((localIdx, txt) in altZero) mapped[sentItems[localIdx].first] = txt
            } else if (altOne.isNotEmpty()) {
                for ((localNum, txt) in altOne) mapped[sentItems[localNum - 1].first] = txt
            }
        }

        // ৩. প্যারাগ্রাফ মার্জ গার্ড: সব লাইন [1]-এ ঢুকে গেলে বাক্য কেটে আসল টাইমস্ট্যাম্পগুলোতে ভাগ করে দেওয়া
        if (n > 1 && mapped.size == 1) {
            val singleText = mapped.values.first()
            val sentences = splitSentencesKeepingPunct(singleText)
            val firstSrcLen = sentItems[0].second.length.coerceAtLeast(1)
            if (sentences.size >= n || (sentences.size >= 2 && singleText.length > firstSrcLen * 2 + 25)) {
                return distributeSegments(sentences, sentItems)
            }
        }

        if (mapped.isNotEmpty()) return mapped

        // ৪. মডেল কোনো নম্বর না দিয়েই অনুবাদ করলে লাইন বা বাক্য অনুযায়ী ভাগ করা
        val plainLines = text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        if (plainLines.size == n) {
            for (i in 0 until n) {
                mapped[sentItems[i].first] = plainLines[i]
            }
            return mapped
        }
        if (n == 1) {
            val single = cleanCueSlice(text, cutAtBlankLine = true)
            if (single.isNotEmpty()) mapped[sentItems[0].first] = single
            return mapped
        }
        val flat = cleanCueSlice(text.replace("\n", " "), cutAtBlankLine = false)
        val sentences = splitSentencesKeepingPunct(flat)
        if (sentences.size >= 2) {
            return distributeSegments(sentences, sentItems)
        }
        return emptyMap()
    }

    //==========================================
    // Gemini মডেল তালিকা, লাইভ চেক ও অনুবাদ
    //==========================================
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
        val text = normalizeMarkers(cleanModelReply(raw))
        val validIds = sentItems.map { it.first }.toSet()

        val bracketOut = extractByBracketMarkers(text, validIds, requireAscending = false)
        if (bracketOut.isNotEmpty()) {
            if (sentItems.size > 1 && bracketOut.size == 1) {
                val onlyTxt = bracketOut.values.first()
                val sents = splitSentencesKeepingPunct(onlyTxt)
                val firstSrcLen = sentItems[0].second.length.coerceAtLeast(1)
                if (sents.size >= sentItems.size || (sents.size >= 2 && onlyTxt.length > firstSrcLen * 2 + 25)) {
                    return distributeSegments(sents, sentItems)
                }
            }
            return bracketOut
        }

        val out = LinkedHashMap<Int, String>()
        val lines = text.split("\n")
        for (line in lines) {
            val m = lineRe.find(line) ?: altLineRe.find(line) ?: continue
            val idx = m.groupValues[1].toIntOrNull() ?: continue
            val txt = cleanCueSlice(m.groupValues[2], cutAtBlankLine = false)
            if (idx in validIds && txt.isNotEmpty()) {
                out[idx] = txt
            }
        }
        if (out.isEmpty()) {
            val plain = lines.map { it.trim() }.filter { it.isNotEmpty() }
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
