package com.banglatube.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class AudioCoordinator(
    private val context: Context,
    private val prefs: PrefsStore,
    private val listener: Listener
) {

    interface Listener {
        fun onEngineState(state: String)
        fun onSubtitleDisplay(text: String)
        fun onVideoVolume(volume: Float)
        fun onVideoRate(rate: Float)
        fun onTtsStatus(ready: Boolean, message: String)
        fun onNeedTranslation(videoId: String, aroundCueIndex: Int)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cacheRoot = File(context.cacheDir, "btv_audio_cache").apply { mkdirs() }
    private val worker = Executors.newSingleThreadExecutor()
    private val googleLock = Any()

    @Volatile private var released = false
    @Volatile private var cues: List<Cue> = emptyList()
    @Volatile private var currentVideoId: String = ""
    @Volatile private var sessionToken: Int = 0
    @Volatile private var latestVideoTime: Double = 0.0

    private val cachedFiles = ConcurrentHashMap<Int, File>()
    private val cachedDurations = ConcurrentHashMap<Int, Double>()
    private val inFlight = mutableSetOf<Int>()

    private var mediaPlayer: MediaPlayer? = null
    private var isSpeaking = false
    private var isDucked = false
    private var currentTargetVolume = 1.0f
    private var currentVideoRate = 1.0f
    private var lastTickTime = -1.0
    private var lastPlayedIndex = -1
    private var speakingIndex = -1
    private var adPaused = false
    private var lastTransReqIdx = -1
    private var lastTransReqMs = 0L

    private var googleTts: TextToSpeech? = null
    @Volatile private var googleTtsReady = false
    @Volatile private var ttsStatusMessage = "Google TTS চালু হচ্ছে..."
    @Volatile private var directSpeakMode = false
    private var synthFailCount = 0
    private var activeDirectUtteranceId: String = ""
    private var availableBanglaVoices: List<Voice> = emptyList()
    private val googleWaiters = ConcurrentHashMap<String, Pair<CountDownLatch, AtomicBoolean>>()

    init {
        initGoogleTts(preferGoogleEngine = true)
    }

    private fun initGoogleTts(preferGoogleEngine: Boolean) {
        if (released) return
        val initListener = TextToSpeech.OnInitListener { status ->
            if (released) return@OnInitListener
            if (status == TextToSpeech.SUCCESS) {
                setupGoogleTtsEngine()
            } else if (preferGoogleEngine) {
                try { googleTts?.shutdown() } catch (_: Exception) {}
                googleTts = null
                initGoogleTts(preferGoogleEngine = false)
            } else {
                googleTtsReady = false
                ttsStatusMessage = "ফোনের Google TTS চালু করা যায়নি। সেটিংস থেকে Google TTS চেক করুন।"
                listener.onEngineState("error")
                listener.onTtsStatus(false, ttsStatusMessage)
            }
        }
        googleTts = if (preferGoogleEngine) {
            TextToSpeech(context.applicationContext, initListener, "com.google.android.tts")
        } else {
            TextToSpeech(context.applicationContext, initListener)
        }
    }

    private fun setupGoogleTtsEngine() {
        val tts = googleTts ?: return
        try {
            tts.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
        } catch (_: Exception) {
        }

        val bnIn = Locale.Builder().setLanguage("bn").setRegion("IN").build()
        val bnBd = Locale.Builder().setLanguage("bn").setRegion("BD").build()
        val bnAny = Locale.Builder().setLanguage("bn").build()

        val found = mutableListOf<Voice>()
        try {
            val all = tts.voices
            if (all != null) {
                for (v in all) {
                    val lang = v.locale?.language?.lowercase(Locale.ROOT) ?: ""
                    val nm = v.name?.lowercase(Locale.ROOT) ?: ""
                    if (lang == "bn" || nm.startsWith("bn-") || nm.startsWith("bn_")) {
                        found.add(v)
                    }
                }
            }
        } catch (_: Exception) {
        }

        found.sortWith(compareBy<Voice>(
            { if (it.locale?.country.equals("IN", ignoreCase = true)) 0 else 1 },
            { if (it.isNetworkConnectionRequired) 1 else 0 },
            { it.name }
        ))
        availableBanglaVoices = found

        var langOk = false
        val savedName = prefs.voiceName
        if (savedName.isNotBlank()) {
            val match = found.firstOrNull { it.name == savedName }
            if (match != null) {
                if (tts.setVoice(match) == TextToSpeech.SUCCESS) {
                    langOk = true
                }
            }
        }

        if (!langOk) {
            val rIn = tts.setLanguage(bnIn)
            if (rIn >= TextToSpeech.LANG_AVAILABLE) {
                langOk = true
            } else {
                val rBd = tts.setLanguage(bnBd)
                if (rBd >= TextToSpeech.LANG_AVAILABLE) {
                    langOk = true
                } else {
                    val rAny = tts.setLanguage(bnAny)
                    if (rAny >= TextToSpeech.LANG_AVAILABLE) {
                        langOk = true
                    } else if (found.isNotEmpty()) {
                        langOk = (tts.setVoice(found[0]) == TextToSpeech.SUCCESS)
                    }
                }
            }
        }

        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                val id = utteranceId ?: return
                val waiter = googleWaiters.remove(id)
                if (waiter != null) {
                    waiter.second.set(true)
                    waiter.first.countDown()
                    return
                }
                if (id == activeDirectUtteranceId) {
                    val idx = speakingIndex
                    mainHandler.post { onCueFinished(idx) }
                }
            }
            @Suppress("DEPRECATION")
            override fun onError(utteranceId: String?) {
                handleUtteranceError(utteranceId)
            }
            override fun onError(utteranceId: String?, errorCode: Int) {
                handleUtteranceError(utteranceId)
            }
        })

        googleTtsReady = langOk
        if (langOk) {
            val countInfo = if (found.isNotEmpty()) " (${found.size}টি বাংলা কণ্ঠ)" else ""
            ttsStatusMessage = "Google TTS প্রস্তুত$countInfo"
            listener.onTtsStatus(true, ttsStatusMessage)
            mainHandler.post {
                if (cues.any { it.readyToSpeak } && prefs.readerEnabled) {
                    listener.onEngineState("ready")
                    val idx = findPrefetchStartIndex(currentRefTime())
                    if (idx >= 0) prefetchAround(idx)
                } else {
                    listener.onEngineState("idle")
                }
            }
        } else {
            ttsStatusMessage = "ফোনে বাংলা Google TTS ডেটা ডাউনলোড নেই। সেটিংস থেকে Google TTS খুলে বাংলা ডাউনলোড করুন।"
            listener.onEngineState("error")
            listener.onTtsStatus(false, ttsStatusMessage)
        }
    }

    private fun handleUtteranceError(utteranceId: String?) {
        val id = utteranceId ?: return
        val waiter = googleWaiters.remove(id)
        if (waiter != null) {
            waiter.second.set(false)
            waiter.first.countDown()
            return
        }
        if (id == activeDirectUtteranceId) {
            val idx = speakingIndex
            mainHandler.post { onCueFinished(idx) }
        }
    }

    private fun currentRefTime(): Double = if (lastTickTime >= 0.0) lastTickTime else latestVideoTime

    fun getTtsStatusSummary(): String = ttsStatusMessage
    fun isTtsReady(): Boolean = googleTtsReady
    fun getLatestVideoTime(): Double = latestVideoTime

    fun getBanglaVoiceOptions(): List<Pair<String, String>> {
        val out = mutableListOf("" to "অটো (সেরা বাংলা কণ্ঠ)")
        for ((idx, v) in availableBanglaVoices.withIndex()) {
            val region = when {
                v.locale?.country.equals("IN", ignoreCase = true) -> "পশ্চিমবঙ্গ"
                v.locale?.country.equals("BD", ignoreCase = true) -> "বাংলাদেশ"
                else -> "বাংলা"
            }
            val mode = if (v.isNetworkConnectionRequired) "অনলাইন" else "অফলাইন"
            val shortCode = v.name.substringAfterLast("-").take(10)
            out.add(v.name to "$region কণ্ঠ ${idx + 1} ($mode · $shortCode)")
        }
        return out
    }

    fun applyVoiceSelection() {
        val tts = googleTts ?: return
        synchronized(googleLock) {
            val wanted = prefs.voiceName
            if (wanted.isNotBlank()) {
                val match = availableBanglaVoices.firstOrNull { it.name == wanted }
                if (match != null) {
                    try { tts.setVoice(match) } catch (_: Exception) {}
                }
            } else {
                val bnIn = Locale.Builder().setLanguage("bn").setRegion("IN").build()
                val r = tts.setLanguage(bnIn)
                if (r < TextToSpeech.LANG_AVAILABLE) {
                    tts.setLanguage(Locale.Builder().setLanguage("bn").setRegion("BD").build())
                }
            }
        }
        directSpeakMode = false
        synthFailCount = 0
        invalidateVoiceCache()
    }

    fun clearForNewVideo(videoId: String, preserveTime: Boolean = false) {
        mainHandler.post {
            sessionToken++
            currentVideoId = videoId
            cues = emptyList()
            stopPlaybackInternal(restoreAll = true)
            clearCacheFiles()
            currentTargetVolume = 1.0f
            isDucked = false
            lastPlayedIndex = -1
            lastTickTime = -1.0
            lastTransReqIdx = -1
            lastTransReqMs = 0L
            if (!preserveTime) {
                latestVideoTime = 0.0
            }
            listener.onSubtitleDisplay("")
            listener.onEngineState(if (googleTtsReady) "idle" else "error")
        }
    }

    fun loadCues(videoId: String, newCues: List<Cue>) {
        mainHandler.post {
            sessionToken++
            currentVideoId = videoId
            cues = newCues
            stopPlaybackInternal(restoreAll = true)
            clearCacheFiles()
            lastPlayedIndex = -1
            lastTransReqIdx = -1
            lastTransReqMs = 0L
            val anyReady = newCues.any { it.readyToSpeak }
            if (anyReady && prefs.readerEnabled) {
                if (googleTtsReady) {
                    listener.onEngineState("ready")
                    val startIdx = findPrefetchStartIndex(currentRefTime())
                    if (startIdx >= 0) prefetchAround(startIdx)
                } else {
                    listener.onEngineState("error")
                }
            } else {
                listener.onEngineState(if (googleTtsReady) "idle" else "error")
            }
        }
    }

    fun updateTranslatedBatch(videoId: String, updates: Map<Int, Pair<String, String>>) {
        mainHandler.post {
            if (released || videoId != currentVideoId || cues.isEmpty()) return@post
            val updated = cues.toMutableList()
            var changed = false
            for ((idx, pair) in updates) {
                if (idx in updated.indices) {
                    val old = updated[idx]
                    updated[idx] = Cue(old.start, old.end, pair.first, pair.second, old.slotEnd, true)
                    cachedFiles.remove(idx)?.delete()
                    cachedDurations.remove(idx)
                    changed = true
                }
            }
            if (changed) {
                cues = updated
                if (prefs.readerEnabled && googleTtsReady) {
                    listener.onEngineState("ready")
                    val curIdx = findPrefetchStartIndex(currentRefTime())
                    if (curIdx >= 0) prefetchAround(curIdx)
                }
            }
        }
    }

    fun reNormalizeCues(customWords: Map<String, String>) {
        mainHandler.post {
            if (cues.isEmpty()) return@post
            cues = cues.map { c ->
                if (!c.readyToSpeak) {
                    c
                } else {
                    val spoken = BanglaNormalizer.normalize(c.displayText, customWords).ifBlank { c.spokenText }
                    Cue(c.start, c.end, c.displayText, spoken, c.slotEnd, true)
                }
            }
            invalidateVoiceCache()
        }
    }

    fun invalidateVoiceCache() {
        mainHandler.post {
            sessionToken++
            stopPlaybackInternal(restoreAll = true)
            clearCacheFiles()
            lastPlayedIndex = -1
            if (cues.any { it.readyToSpeak } && prefs.readerEnabled && googleTtsReady) {
                val idx = findPrefetchStartIndex(currentRefTime())
                if (idx >= 0) prefetchAround(idx)
            }
        }
    }

    fun onReaderToggled(enabled: Boolean) {
        mainHandler.post {
            if (!enabled) {
                stopPlaybackInternal(restoreAll = true)
                listener.onSubtitleDisplay("")
                listener.onEngineState("idle")
            } else if (cues.any { it.readyToSpeak }) {
                lastPlayedIndex = -1
                if (googleTtsReady) {
                    val idx = findPrefetchStartIndex(currentRefTime())
                    if (idx >= 0) prefetchAround(idx)
                    listener.onEngineState("ready")
                } else {
                    listener.onEngineState("error")
                }
            }
        }
    }

    private fun computeDubbingLeadDelay(cue: Cue, audioDur: Double): Double {
        if (audioDur <= 0.1) return 0.0
        val cueSpan = (cue.end - cue.start).coerceAtLeast(0.5)
        val slotSpan = (cue.slotEnd - cue.start).coerceAtLeast(cueSpan)
        val baseSpd = prefs.baseSpeed.toDouble().coerceAtLeast(0.85)
        val gentleFloor = minOf(baseSpd, 0.88)
        val gentleSpd = (baseSpd - 0.10).coerceAtLeast(gentleFloor)
        val estSpokenDur = audioDur / gentleSpd
        val excess = cueSpan - estSpokenDur
        if (excess <= 0.35) return 0.0
        val maxSafeDelay = (slotSpan - estSpokenDur - 0.15).coerceAtLeast(0.0)
        return minOf(0.65, excess * 0.35, maxSafeDelay).coerceAtLeast(0.0)
    }

    fun onVideoTick(videoId: String, currentTime: Double, isPaused: Boolean, isAd: Boolean) {
        latestVideoTime = currentTime
        mainHandler.post {
            if (released) return@post
            if (videoId.isNotEmpty() && currentVideoId.isNotEmpty() && videoId != currentVideoId) {
                return@post
            }

            if (!prefs.readerEnabled) {
                if (isSpeaking || isDucked || currentVideoRate != 1.0f) {
                    stopPlaybackInternal(restoreAll = true)
                }
                return@post
            }

            if (isAd) {
                if (!adPaused) {
                    adPaused = true
                    stopPlaybackInternal(restoreAll = true)
                    listener.onSubtitleDisplay("")
                    listener.onEngineState("ad")
                }
                return@post
            } else if (adPaused) {
                adPaused = false
                lastPlayedIndex = -1
                val anyReady = cues.any { it.readyToSpeak }
                listener.onEngineState(if (!googleTtsReady) "error" else if (anyReady) "ready" else "idle")
            }

            if (isPaused) {
                if (isSpeaking) {
                    if (directSpeakMode) {
                        stopPlaybackInternal(restoreAll = false)
                        lastPlayedIndex = -1
                    } else {
                        try { mediaPlayer?.let { if (it.isPlaying) it.pause() } } catch (_: Exception) {}
                    }
                    setVideoRate(1.0f)
                }
                return@post
            } else if (isSpeaking && !directSpeakMode) {
                try { mediaPlayer?.let { if (!it.isPlaying) it.start() } } catch (_: Exception) {}
            }

            val list = cues
            if (list.isEmpty()) return@post

            if (lastTickTime >= 0.0 && abs(currentTime - lastTickTime) > 1.8) {
                stopPlaybackInternal(restoreAll = true)
                lastPlayedIndex = -1
                lastTransReqIdx = -1
            }
            lastTickTime = currentTime

            val lookStart = findPrefetchStartIndex(currentTime)
            if (lookStart >= 0) {
                val lookEnd = minOf(list.size - 1, lookStart + 6)
                var hasUntranslated = false
                for (i in lookStart..lookEnd) {
                    if (!list[i].readyToSpeak) {
                        hasUntranslated = true
                        break
                    }
                }
                if (hasUntranslated) {
                    val now = System.currentTimeMillis()
                    if (lookStart != lastTransReqIdx || (now - lastTransReqMs) >= 1200L) {
                        lastTransReqIdx = lookStart
                        lastTransReqMs = now
                        listener.onNeedTranslation(currentVideoId, lookStart)
                    }
                }
            }

            if (!googleTtsReady) return@post

            val idx = findCueIndexForTime(currentTime)
            if (idx >= 0) {
                val cue = list[idx]
                if (!cue.readyToSpeak) {
                    return@post
                }
                if (!directSpeakMode) {
                    prefetchAround(idx)
                    pruneOldCache(idx)
                }

                if (!isSpeaking && idx != lastPlayedIndex) {
                    if (directSpeakMode) {
                        val estDur = maxOf(0.8, cue.spokenText.length * 0.085)
                        val delay = computeDubbingLeadDelay(cue, estDur)
                        if (currentTime >= cue.start + delay) {
                            playCueDirect(idx, cue, currentTime)
                        }
                    } else {
                        val file = cachedFiles[idx]
                        if (file != null && file.exists() && file.length() > 100) {
                            val dur = cachedDurations[idx] ?: 0.0
                            val delay = computeDubbingLeadDelay(cue, dur)
                            if (currentTime >= cue.start + delay) {
                                playCueFromFile(idx, cue, file, currentTime)
                            }
                        } else {
                            ensureSynthesized(idx, cue, sessionToken)
                        }
                    }
                }
            } else if (!isSpeaking) {
                val nextIdx = findNextCueIndex(currentTime)
                if (nextIdx >= 0) {
                    if (!directSpeakMode) prefetchAround(nextIdx)
                    val gapToNext = list[nextIdx].start - currentTime
                    if (isDucked && gapToNext >= prefs.gapRestoreSec) {
                        setVideoVolume(1.0f)
                        listener.onSubtitleDisplay("")
                    }
                } else if (isDucked) {
                    setVideoVolume(1.0f)
                    listener.onSubtitleDisplay("")
                }
            }
        }
    }

    private fun findCueIndexForTime(t: Double): Int {
        val list = cues
        for (i in list.indices) {
            val c = list[i]
            // বক্তা বলার আগে নয় — ঠিক সময় শুরু হলেই বাক্যটি ধরবে
            if (t >= c.start - 0.02 && t < c.slotEnd - 0.04) {
                return i
            }
            if (c.start > t + 0.15) break
        }
        return -1
    }

    private fun findNextCueIndex(t: Double): Int {
        val list = cues
        for (i in list.indices) {
            if (list[i].start > t) return i
        }
        return -1
    }

    private fun findPrefetchStartIndex(t: Double): Int {
        val cur = findCueIndexForTime(t)
        if (cur >= 0) return cur
        return findNextCueIndex(t)
    }

    private fun prefetchAround(centerIdx: Int) {
        if (directSpeakMode || !googleTtsReady) return
        val list = cues
        val token = sessionToken
        val end = minOf(list.size - 1, centerIdx + 4)
        for (i in centerIdx..end) {
            if (list[i].readyToSpeak) {
                ensureSynthesized(i, list[i], token)
            }
        }
    }

    private fun pruneOldCache(currentIdx: Int) {
        val keepFrom = currentIdx - 15
        if (keepFrom <= 0) return
        val keys = cachedFiles.keys.toList()
        for (k in keys) {
            if (k < keepFrom) {
                cachedFiles.remove(k)?.delete()
                cachedDurations.remove(k)
            }
        }
    }

    private fun readAudioDurationSec(file: File): Double {
        var mmr: MediaMetadataRetriever? = null
        return try {
            mmr = MediaMetadataRetriever()
            mmr.setDataSource(file.absolutePath)
            val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (ms > 0L) ms / 1000.0 else 0.0
        } catch (_: Exception) {
            0.0
        } finally {
            try { mmr?.release() } catch (_: Exception) {}
        }
    }

    private fun ensureSynthesized(idx: Int, cue: Cue, token: Int) {
        if (!cue.readyToSpeak || directSpeakMode || !googleTtsReady || cachedFiles.containsKey(idx)) return
        synchronized(inFlight) {
            if (inFlight.contains(idx)) return
            inFlight.add(idx)
        }

        worker.execute {
            try {
                if (released || token != sessionToken || directSpeakMode) return@execute
                val wav = File(cacheRoot, "cue_${token}_$idx.wav")
                val ok = synthesizeWithGoogleTts(cue.spokenText, wav)
                if (ok && !released && token == sessionToken) {
                    synthFailCount = 0
                    val durSec = readAudioDurationSec(wav)
                    if (durSec > 0.0) {
                        cachedDurations[idx] = durSec
                    }
                    cachedFiles[idx] = wav
                } else if (!released && token == sessionToken) {
                    synthFailCount++
                    if (synthFailCount >= 2) {
                        directSpeakMode = true
                        mainHandler.post { lastPlayedIndex = -1 }
                    }
                }
            } finally {
                synchronized(inFlight) {
                    inFlight.remove(idx)
                }
            }
        }
    }

    private fun synthesizeWithGoogleTts(text: String, outFile: File): Boolean {
        if (!googleTtsReady || released) return false
        val tts = googleTts ?: return false
        synchronized(googleLock) {
            val uid = "g_" + UUID.randomUUID().toString()
            val latch = CountDownLatch(1)
            val okFlag = AtomicBoolean(false)
            googleWaiters[uid] = Pair(latch, okFlag)
            return try {
                outFile.parentFile?.mkdirs()
                tts.setSpeechRate(1.0f)
                tts.setPitch(1.0f)
                val params = Bundle().apply {
                    putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, uid)
                }
                val res = tts.synthesizeToFile(text, params, outFile, uid)
                if (res != TextToSpeech.SUCCESS) {
                    googleWaiters.remove(uid)
                    false
                } else {
                    latch.await(12, TimeUnit.SECONDS)
                    okFlag.get() && outFile.exists() && outFile.length() > 100
                }
            } catch (_: Exception) {
                googleWaiters.remove(uid)
                false
            }
        }
    }

    private fun computeSpeedAndRate(audioDur: Double, avail: Double): Pair<Float, Float> {
        val rawRatio = (audioDur / avail.coerceAtLeast(0.45)).toFloat()
        val baseSpd = prefs.baseSpeed
        val maxSpd = maxOf(prefs.maxSpeed, baseSpd)

        return if (rawRatio < baseSpd) {
            // বাংলা বাক্য ইংরেজির চেয়ে ছোট হলে স্বাভাবিক সীমায় ধীরস্থির বলা (baseSpd ০.৮৫× হলেও নিরাপদ)
            val gentleFloor = minOf(baseSpd, (baseSpd - 0.12f).coerceAtLeast(0.88f))
            Pair(rawRatio.coerceIn(gentleFloor, baseSpd), 1.0f)
        } else if (rawRatio <= maxSpd) {
            Pair(rawRatio, 1.0f)
        } else {
            val videoRate = if (prefs.autoSlowEnabled) {
                (maxSpd / rawRatio).coerceIn(0.65f, 0.94f)
            } else {
                1.0f
            }
            Pair(maxSpd, videoRate)
        }
    }

    private fun playCueFromFile(idx: Int, cue: Cue, file: File, currentTime: Double) {
        stopPlaybackInternal(restoreAll = false)
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(file.absolutePath)
            mp.prepare()

            val audioDur = (mp.duration / 1000.0).coerceAtLeast(0.25)
            val avail = (cue.slotEnd - currentTime).coerceAtLeast(0.45)
            val (voiceSpeed, videoRate) = computeSpeedAndRate(audioDur, avail)

            mediaPlayer = mp
            isSpeaking = true
            speakingIndex = idx
            lastPlayedIndex = idx

            mp.setOnCompletionListener {
                mainHandler.post { onCueFinished(idx) }
            }
            mp.setOnErrorListener { _, _, _ ->
                mainHandler.post { onCueFinished(idx) }
                true
            }

            setVideoVolume(prefs.duckVolume)
            setVideoRate(videoRate)

            listener.onEngineState(if (videoRate < 0.98f) "slow" else "ready")
            listener.onSubtitleDisplay(if (prefs.subtitleOverlayEnabled) cue.displayText else "")

            try {
                mp.playbackParams = mp.playbackParams.setSpeed(voiceSpeed).setPitch(prefs.voicePitch)
            } catch (_: Exception) {
            }
            if (!mp.isPlaying) {
                mp.start()
            }
        } catch (_: Exception) {
            try { mp.release() } catch (_: Exception) {}
            mediaPlayer = null
            isSpeaking = false
            speakingIndex = -1
            setVideoRate(1.0f)
            playCueDirect(idx, cue, currentTime)
        }
    }

    private fun playCueDirect(idx: Int, cue: Cue, currentTime: Double) {
        val tts = googleTts ?: return
        stopPlaybackInternal(restoreAll = false)
        val estDur = maxOf(0.8, cue.spokenText.length * 0.085)
        val avail = (cue.slotEnd - currentTime).coerceAtLeast(0.45)
        val (voiceSpeed, videoRate) = computeSpeedAndRate(estDur, avail)

        val uid = "d_" + UUID.randomUUID().toString()
        activeDirectUtteranceId = uid
        isSpeaking = true
        speakingIndex = idx
        lastPlayedIndex = idx

        setVideoVolume(prefs.duckVolume)
        setVideoRate(videoRate)
        listener.onEngineState(if (videoRate < 0.98f) "slow" else "ready")
        listener.onSubtitleDisplay(if (prefs.subtitleOverlayEnabled) cue.displayText else "")

        try {
            tts.setSpeechRate(voiceSpeed)
            tts.setPitch(prefs.voicePitch)
            val params = Bundle().apply {
                putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, uid)
            }
            val res = tts.speak(cue.spokenText, TextToSpeech.QUEUE_FLUSH, params, uid)
            if (res != TextToSpeech.SUCCESS) {
                onCueFinished(idx)
            }
        } catch (_: Exception) {
            onCueFinished(idx)
        }
    }

    private fun onCueFinished(finishedIdx: Int) {
        if (speakingIndex != finishedIdx) return
        try { mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
        activeDirectUtteranceId = ""
        isSpeaking = false
        speakingIndex = -1

        setVideoRate(1.0f)
        listener.onEngineState(if (googleTtsReady) "ready" else "error")

        val list = cues
        val nextIdx = finishedIdx + 1
        val gapToNext = if (nextIdx < list.size) list[nextIdx].start - lastTickTime else 999.0
        if (gapToNext >= prefs.gapRestoreSec) {
            setVideoVolume(1.0f)
            listener.onSubtitleDisplay("")
        }
    }

    private fun stopPlaybackInternal(restoreAll: Boolean) {
        try {
            mediaPlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        } catch (_: Exception) {
        }
        mediaPlayer = null
        if (activeDirectUtteranceId.isNotEmpty()) {
            activeDirectUtteranceId = ""
            try { googleTts?.stop() } catch (_: Exception) {}
        }
        isSpeaking = false
        speakingIndex = -1
        if (restoreAll) {
            setVideoRate(1.0f)
            setVideoVolume(1.0f)
        }
    }

    private fun setVideoVolume(vol: Float) {
        val clamped = vol.coerceIn(0.0f, 1.0f)
        isDucked = clamped < 0.95f
        if (abs(clamped - currentTargetVolume) > 0.01f) {
            currentTargetVolume = clamped
            listener.onVideoVolume(clamped)
        }
    }

    private fun setVideoRate(rate: Float) {
        val clamped = rate.coerceIn(0.5f, 1.0f)
        if (abs(clamped - currentVideoRate) > 0.01f) {
            currentVideoRate = clamped
            listener.onVideoRate(clamped)
        }
    }

    private fun clearCacheFiles() {
        cachedFiles.clear()
        cachedDurations.clear()
        synchronized(inFlight) { inFlight.clear() }
        cacheRoot.listFiles()?.forEach { try { it.delete() } catch (_: Exception) {} }
    }

    fun release() {
        released = true
        stopPlaybackInternal(restoreAll = true)
        clearCacheFiles()
        worker.shutdownNow()
        try {
            googleTts?.stop()
            googleTts?.shutdown()
        } catch (_: Exception) {
        }
        googleTts = null
    }
}
