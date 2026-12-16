package com.banglatube.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cacheRoot = File(context.cacheDir, "btv_audio_cache").apply { mkdirs() }
    private val worker = Executors.newFixedThreadPool(2)
    private val googleLock = Any()

    @Volatile private var cues: List<Cue> = emptyList()
    @Volatile private var currentVideoId: String = ""
    @Volatile private var sessionToken: Int = 0

    private val cachedFiles = ConcurrentHashMap<Int, File>()
    private val cachedEngine = ConcurrentHashMap<Int, String>()
    private val inFlight = mutableSetOf<Int>()

    private var mediaPlayer: MediaPlayer? = null
    private var isSpeaking = false
    private var isDucked = false
    private var currentVideoRate = 1.0f
    private var lastTickTime = -1.0
    private var lastPlayedIndex = -1
    private var speakingIndex = -1
    private var edgeCooldownUntil = 0L
    private var adPaused = false

    private var googleTts: TextToSpeech? = null
    @Volatile private var googleTtsReady = false
    private val googleWaiters = ConcurrentHashMap<String, Pair<CountDownLatch, AtomicBoolean>>()

    init {
        initGoogleTts()
    }

    private fun initGoogleTts() {
        googleTts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val tts = googleTts ?: return@TextToSpeech
                val rIn = tts.setLanguage(Locale("bn", "IN"))
                if (rIn == TextToSpeech.LANG_MISSING_DATA || rIn == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale("bn", "BD"))
                }
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        val p = googleWaiters.remove(utteranceId ?: return) ?: return
                        p.second.set(true)
                        p.first.countDown()
                    }
                    @Suppress("DEPRECATION")
                    override fun onError(utteranceId: String?) {
                        val p = googleWaiters.remove(utteranceId ?: return) ?: return
                        p.second.set(false)
                        p.first.countDown()
                    }
                    override fun onError(utteranceId: String?, errorCode: Int) {
                        val p = googleWaiters.remove(utteranceId ?: return) ?: return
                        p.second.set(false)
                        p.first.countDown()
                    }
                })
                googleTtsReady = true
            }
        }
    }

    fun clearForNewVideo(videoId: String) {
        mainHandler.post {
            sessionToken++
            currentVideoId = videoId
            cues = emptyList()
            stopPlaybackInternal(restoreAll = true)
            clearCacheFiles()
            lastPlayedIndex = -1
            lastTickTime = -1.0
            listener.onSubtitleDisplay("")
            listener.onEngineState("idle")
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
            if (newCues.isNotEmpty() && prefs.readerEnabled) {
                val initEngine = if (prefs.engineMode == PrefsStore.ENGINE_GOOGLE) "google" else "edge"
                listener.onEngineState(initEngine)
                val startIdx = findCueIndexForTime(maxOf(0.0, lastTickTime)).coerceAtLeast(0)
                prefetchAround(startIdx)
            } else {
                listener.onEngineState("idle")
            }
        }
    }

    fun reNormalizeCues(customWords: Map<String, String>) {
        mainHandler.post {
            if (cues.isEmpty()) return@post
            cues = cues.map { c ->
                val spoken = BanglaNormalizer.normalize(c.displayText, customWords).ifBlank { c.spokenText }
                Cue(c.start, c.end, c.displayText, spoken, c.slotEnd)
            }
            invalidateVoiceCache()
        }
    }

    fun invalidateVoiceCache() {
        mainHandler.post {
            sessionToken++
            edgeCooldownUntil = 0L
            stopPlaybackInternal(restoreAll = true)
            clearCacheFiles()
            lastPlayedIndex = -1
            if (cues.isNotEmpty() && prefs.readerEnabled) {
                val idx = findCueIndexForTime(maxOf(0.0, lastTickTime)).coerceAtLeast(0)
                prefetchAround(idx)
            }
        }
    }

    fun onReaderToggled(enabled: Boolean) {
        mainHandler.post {
            if (!enabled) {
                stopPlaybackInternal(restoreAll = true)
                listener.onSubtitleDisplay("")
                listener.onEngineState("idle")
            } else if (cues.isNotEmpty()) {
                lastPlayedIndex = -1
                val idx = findCueIndexForTime(maxOf(0.0, lastTickTime)).coerceAtLeast(0)
                prefetchAround(idx)
                listener.onEngineState(if (prefs.engineMode == PrefsStore.ENGINE_GOOGLE) "google" else "edge")
            }
        }
    }

    fun onVideoTick(videoId: String, currentTime: Double, isPaused: Boolean, isAd: Boolean) {
        mainHandler.post {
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
                listener.onEngineState(if (prefs.engineMode == PrefsStore.ENGINE_GOOGLE) "google" else "edge")
            }

            if (isPaused) {
                if (isSpeaking) {
                    try {
                        mediaPlayer?.let { if (it.isPlaying) it.pause() }
                    } catch (_: Exception) {
                    }
                    setVideoRate(1.0f)
                }
                return@post
            } else if (isSpeaking) {
                try {
                    mediaPlayer?.let { if (!it.isPlaying) it.start() }
                } catch (_: Exception) {
                }
            }

            val list = cues
            if (list.isEmpty()) return@post

            if (lastTickTime >= 0.0 && abs(currentTime - lastTickTime) > 1.8) {
                stopPlaybackInternal(restoreAll = true)
                lastPlayedIndex = -1
            }
            lastTickTime = currentTime

            val idx = findCueIndexForTime(currentTime)
            if (idx >= 0) {
                prefetchAround(idx)
                pruneOldCache(idx)

                if (!isSpeaking && idx != lastPlayedIndex) {
                    val cue = list[idx]
                    val file = cachedFiles[idx]
                    if (file != null && file.exists() && file.length() > 200) {
                        playCue(idx, cue, file, currentTime)
                    } else {
                        ensureSynthesized(idx, cue, sessionToken)
                    }
                }
            } else if (!isSpeaking) {
                val nextIdx = findNextCueIndex(currentTime)
                if (nextIdx >= 0) {
                    prefetchAround(nextIdx)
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
            if (t >= c.start - 0.15 && t < c.slotEnd - 0.05) {
                return i
            }
            if (c.start > t + 0.2) break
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

    private fun prefetchAround(centerIdx: Int) {
        val list = cues
        val token = sessionToken
        val end = minOf(list.size - 1, centerIdx + 4)
        for (i in centerIdx..end) {
            ensureSynthesized(i, list[i], token)
        }
    }

    private fun pruneOldCache(currentIdx: Int) {
        val keepFrom = currentIdx - 15
        if (keepFrom <= 0) return
        val keys = cachedFiles.keys.toList()
        for (k in keys) {
            if (k < keepFrom) {
                cachedFiles.remove(k)?.delete()
                cachedEngine.remove(k)
            }
        }
    }

    private fun ensureSynthesized(idx: Int, cue: Cue, token: Int) {
        if (cachedFiles.containsKey(idx)) return
        synchronized(inFlight) {
            if (inFlight.contains(idx)) return
            inFlight.add(idx)
        }
        val mode = prefs.engineMode
        val voice = prefs.voiceId

        worker.execute {
            try {
                if (token != sessionToken) return@execute
                var usedEngine = ""
                var outFile: File? = null

                val tryEdge = (mode == PrefsStore.ENGINE_EDGE) ||
                    (mode == PrefsStore.ENGINE_AUTO && System.currentTimeMillis() >= edgeCooldownUntil)

                if (tryEdge) {
                    val mp3 = File(cacheRoot, "cue_${token}_$idx.mp3")
                    val ok = EdgeTtsClient.synthesizeToFile(cue.spokenText, voice, mp3)
                    if (ok && token == sessionToken) {
                        outFile = mp3
                        usedEngine = "edge"
                    } else if (mode == PrefsStore.ENGINE_AUTO) {
                        edgeCooldownUntil = System.currentTimeMillis() + 45_000L
                    }
                }

                if (outFile == null && mode != PrefsStore.ENGINE_EDGE && token == sessionToken) {
                    val wav = File(cacheRoot, "cue_${token}_$idx.wav")
                    val ok = synthesizeWithGoogleTts(cue.spokenText, wav)
                    if (ok && token == sessionToken) {
                        outFile = wav
                        usedEngine = "google"
                    }
                }

                if (outFile != null && token == sessionToken) {
                    cachedFiles[idx] = outFile
                    cachedEngine[idx] = usedEngine
                }
            } finally {
                synchronized(inFlight) {
                    inFlight.remove(idx)
                }
            }
        }
    }

    private fun synthesizeWithGoogleTts(text: String, outFile: File): Boolean {
        if (!googleTtsReady) return false
        val tts = googleTts ?: return false
        synchronized(googleLock) {
            val uid = "g_" + UUID.randomUUID().toString()
            val latch = CountDownLatch(1)
            val okFlag = AtomicBoolean(false)
            googleWaiters[uid] = Pair(latch, okFlag)
            return try {
                outFile.parentFile?.mkdirs()
                val res = tts.synthesizeToFile(text, Bundle(), outFile, uid)
                if (res != TextToSpeech.SUCCESS) {
                    googleWaiters.remove(uid)
                    false
                } else {
                    latch.await(10, TimeUnit.SECONDS)
                    okFlag.get() && outFile.exists() && outFile.length() > 400
                }
            } catch (_: Exception) {
                googleWaiters.remove(uid)
                false
            }
        }
    }

    private fun playCue(idx: Int, cue: Cue, file: File, currentTime: Double) {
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
            val rawRatio = (audioDur / avail).toFloat()

            val baseSpd = prefs.baseSpeed
            val maxSpd = maxOf(prefs.maxSpeed, baseSpd)

            val voiceSpeed: Float
            val videoRate: Float

            if (rawRatio <= baseSpd) {
                voiceSpeed = baseSpd
                videoRate = 1.0f
            } else if (rawRatio <= maxSpd) {
                voiceSpeed = rawRatio
                videoRate = 1.0f
            } else {
                voiceSpeed = maxSpd
                videoRate = if (prefs.autoSlowEnabled) {
                    (maxSpd / rawRatio).coerceIn(0.65f, 0.94f)
                } else {
                    1.0f
                }
            }

            mediaPlayer = mp
            isSpeaking = true
            speakingIndex = idx
            lastPlayedIndex = idx

            mp.setOnCompletionListener {
                mainHandler.post {
                    onCueFinished(idx)
                }
            }
            mp.setOnErrorListener { _, _, _ ->
                mainHandler.post {
                    onCueFinished(idx)
                }
                true
            }

            setVideoVolume(prefs.duckVolume)
            setVideoRate(videoRate)

            val eng = cachedEngine[idx] ?: "edge"
            listener.onEngineState(if (videoRate < 0.98f) "slow" else eng)
            if (prefs.subtitleOverlayEnabled) {
                listener.onSubtitleDisplay(cue.displayText)
            } else {
                listener.onSubtitleDisplay("")
            }

            try {
                mp.playbackParams = mp.playbackParams.setSpeed(voiceSpeed).setPitch(1.0f)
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
        }
    }

    private fun onCueFinished(finishedIdx: Int) {
        if (speakingIndex != finishedIdx) return
        try { mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
        isSpeaking = false
        speakingIndex = -1

        setVideoRate(1.0f)
        val eng = cachedEngine[finishedIdx] ?: "edge"
        listener.onEngineState(eng)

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
        listener.onVideoVolume(clamped)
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
        cachedEngine.clear()
        synchronized(inFlight) { inFlight.clear() }
        cacheRoot.listFiles()?.forEach { try { it.delete() } catch (_: Exception) {} }
    }

    fun release() {
        stopPlaybackInternal(restoreAll = true)
        clearCacheFiles()
        worker.shutdownNow()
        try {
            googleTts?.stop()
            googleTts?.shutdown()
        } catch (_: Exception) {
        }
    }
}
