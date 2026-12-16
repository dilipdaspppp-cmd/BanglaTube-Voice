package com.banglatube.voice

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale
import kotlin.math.abs

class MainActivity : Activity(), AudioCoordinator.Listener {

    companion object {
        private const val REQ_PICK_SRT = 2001
        private const val REQ_NOTIF_PERM = 2002
        private const val HOME_URL = "https://m.youtube.com"
    }

    private lateinit var prefs: PrefsStore
    private lateinit var coordinator: AudioCoordinator

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: BackgroundWebView
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var subtitleOverlay: TextView
    private lateinit var floatingPill: LinearLayout
    private lateinit var statusDot: View
    private lateinit var pillToggleText: TextView
    private lateinit var pillSettingsBtn: TextView

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    @Volatile private var currentVideoId: String = ""
    @Volatile private var currentPageTitle: String = "YouTube"
    @Volatile private var currentPageUrl: String = HOME_URL
    private var manualSrtLoadedForVideo: String = ""

    private val urlExtractRe = Regex("https?://[^\\s]+")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = PrefsStore(this)
        coordinator = AudioCoordinator(this, prefs, this)

        rootContainer = findViewById(R.id.rootContainer)
        webView = findViewById(R.id.webView)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)
        subtitleOverlay = findViewById(R.id.subtitleOverlay)
        floatingPill = findViewById(R.id.floatingPill)
        statusDot = findViewById(R.id.statusDot)
        pillToggleText = findViewById(R.id.pillToggleText)
        pillSettingsBtn = findViewById(R.id.pillSettingsBtn)

        setupWebView()
        setupFloatingPill()
        updatePillUi()
        requestNotifPermissionIfNeeded()

        val sharedUrl = extractSharedUrl(intent)
        webView.loadUrl(sharedUrl ?: HOME_URL)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val sharedUrl = extractSharedUrl(intent)
        if (!sharedUrl.isNullOrBlank()) {
            webView.loadUrl(sharedUrl)
            Toast.makeText(this, "শেয়ার করা ইউটিউব ভিডিও খোলা হচ্ছে...", Toast.LENGTH_SHORT).show()
        }
    }

    private fun extractSharedUrl(intent: Intent?): String? {
        if (intent == null) return null
        if (Intent.ACTION_SEND == intent.action && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return null
            val match = urlExtractRe.find(shared)?.value ?: return null
            return if (match.contains("youtube.com") || match.contains("youtu.be")) match else null
        }
        return null
    }

    private fun requestNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF_PERM)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webView.allowBackgroundPlayback = prefs.backgroundPlayEnabled
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.builtInZoomControls = false
        s.displayZoomControls = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.userAgentString = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(YouTubeBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    return false
                }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!url.isNullOrBlank()) currentPageUrl = url
                injectControllerJs()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank()) currentPageTitle = title
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                fullscreenContainer.addView(
                    view,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                fullscreenContainer.visibility = View.VISIBLE
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
                floatingPill.bringToFront()
                subtitleOverlay.bringToFront()
            }

            override fun onHideCustomView() {
                if (customView == null) return
                fullscreenContainer.removeView(customView)
                fullscreenContainer.visibility = View.GONE
                customView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatingPill() {
        var dX = 0f
        var dY = 0f
        var startRawX = 0f
        var startRawY = 0f
        var dragging = false

        val dragListener = View.OnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dX = floatingPill.x - ev.rawX
                    dY = floatingPill.y - ev.rawY
                    startRawX = ev.rawX
                    startRawY = ev.rawY
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dist = abs(ev.rawX - startRawX) + abs(ev.rawY - startRawY)
                    if (dist > 14f) {
                        dragging = true
                        val maxX = (rootContainer.width - floatingPill.width).coerceAtLeast(0).toFloat()
                        val maxY = (rootContainer.height - floatingPill.height).coerceAtLeast(0).toFloat()
                        floatingPill.x = (ev.rawX + dX).coerceIn(0f, maxX)
                        floatingPill.y = (ev.rawY + dY).coerceIn(0f, maxY)
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP -> dragging
                else -> false
            }
        }

        floatingPill.setOnTouchListener(dragListener)
        statusDot.setOnTouchListener(dragListener)
        pillToggleText.setOnTouchListener(dragListener)
        pillSettingsBtn.setOnTouchListener(dragListener)

        pillToggleText.setOnClickListener {
            if (!dragging) {
                val next = !prefs.readerEnabled
                prefs.readerEnabled = next
                updatePillUi()
                coordinator.onReaderToggled(next)
                Toast.makeText(
                    this,
                    if (next) "বাংলা ভয়েস চালু হয়েছে" else "বাংলা ভয়েস বন্ধ করা হয়েছে",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        pillSettingsBtn.setOnClickListener {
            if (!dragging) {
                showControlDialog()
            }
        }
    }

    private fun updatePillUi() {
        pillToggleText.text = getString(
            if (prefs.readerEnabled) R.string.pill_reader_on else R.string.pill_reader_off
        )
        if (!prefs.readerEnabled) {
            setStatusDotColor(Color.parseColor("#9E9E9E"))
        }
    }

    private fun setStatusDotColor(color: Int) {
        val bg = statusDot.background
        if (bg is GradientDrawable) {
            bg.setColor(color)
        } else {
            val gd = GradientDrawable()
            gd.shape = GradientDrawable.OVAL
            gd.setColor(color)
            statusDot.background = gd
        }
    }

    private fun injectControllerJs() {
        val bgFlag = if (prefs.backgroundPlayEnabled) "true" else "false"
        val js = "(function(){\n" +
            "  window.__btvBgPlay = " + bgFlag + ";\n" +
            "  if (window.__btvInstalled) { return; }\n" +
            "  window.__btvInstalled = true;\n" +
            "  window.__btvLastVid = '';\n" +
            "  window.__btvLoadedVid = '';\n" +
            "  window.__btvDesiredVol = 1.0;\n" +
            "  window.__btvDesiredRate = 1.0;\n" +
            "  window.__btvFetching = false;\n" +
            "  try {\n" +
            "    var hdDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'hidden');\n" +
            "    var vsDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'visibilityState');\n" +
            "    Object.defineProperty(document, 'hidden', { configurable: true, get: function(){ return window.__btvBgPlay ? false : (hdDesc && hdDesc.get ? hdDesc.get.call(document) : false); } });\n" +
            "    Object.defineProperty(document, 'visibilityState', { configurable: true, get: function(){ return window.__btvBgPlay ? 'visible' : (vsDesc && vsDesc.get ? vsDesc.get.call(document) : 'visible'); } });\n" +
            "  } catch(e){}\n" +
            "  document.addEventListener('visibilitychange', function(e){ if (window.__btvBgPlay) { e.stopImmediatePropagation(); } }, true);\n" +
            "  function getVid(){\n" +
            "    try {\n" +
            "      var u = new URL(location.href);\n" +
            "      if (u.pathname.indexOf('/shorts/') === 0) return u.pathname.split('/')[2] || '';\n" +
            "      return u.searchParams.get('v') || '';\n" +
            "    } catch(e){ return ''; }\n" +
            "  }\n" +
            "  function ensureBanglaUrl(rawUrl){\n" +
            "    try {\n" +
            "      var u = new URL(rawUrl, location.origin);\n" +
            "      var lang = (u.searchParams.get('lang') || '').toLowerCase();\n" +
            "      if (lang.indexOf('bn') !== 0) { u.searchParams.set('tlang', 'bn'); }\n" +
            "      u.searchParams.set('fmt', 'json3');\n" +
            "      return u.toString();\n" +
            "    } catch(e){ return rawUrl; }\n" +
            "  }\n" +
            "  function pickBestTrack(tracks){\n" +
            "    if (!tracks || !tracks.length) return null;\n" +
            "    var bnManual = tracks.find(function(t){ return (t.languageCode||'').indexOf('bn') === 0 && t.kind !== 'asr'; });\n" +
            "    if (bnManual) return { url: bnManual.baseUrl, needTrans: false, label: 'বাংলা' };\n" +
            "    var bnAsr = tracks.find(function(t){ return (t.languageCode||'').indexOf('bn') === 0; });\n" +
            "    if (bnAsr) return { url: bnAsr.baseUrl, needTrans: false, label: 'বাংলা অটো' };\n" +
            "    var enManual = tracks.find(function(t){ return (t.languageCode||'').indexOf('en') === 0 && t.kind !== 'asr'; });\n" +
            "    if (enManual) return { url: enManual.baseUrl, needTrans: true, label: 'অনুবাদ (EN->BN)' };\n" +
            "    var anyManual = tracks.find(function(t){ return t.kind !== 'asr'; });\n" +
            "    if (anyManual) return { url: anyManual.baseUrl, needTrans: true, label: 'অনুবাদ (BN)' };\n" +
            "    var enAsr = tracks.find(function(t){ return (t.languageCode||'').indexOf('en') === 0; });\n" +
            "    var chosen = enAsr || tracks[0];\n" +
            "    return { url: chosen.baseUrl, needTrans: true, label: 'অটো-অনুবাদ (BN)' };\n" +
            "  }\n" +
            "  function sendPayload(vid, text, label){\n" +
            "    if (!text || text.length < 20) return false;\n" +
            "    var fmt = text.trim().charAt(0) === '{' ? 'json3' : 'xml';\n" +
            "    window.__btvLoadedVid = vid;\n" +
            "    AndroidBridge.onSubtitlesLoaded(vid, fmt, text, label || 'বাংলা');\n" +
            "    return true;\n" +
            "  }\n" +
            "  var origFetch = window.fetch;\n" +
            "  window.fetch = function(input, init){\n" +
            "    var urlStr = (typeof input === 'string') ? input : (input && input.url ? input.url : '');\n" +
            "    if (urlStr && urlStr.indexOf('/api/timedtext') !== -1 && urlStr.indexOf('__btv=1') === -1) {\n" +
            "      var vidNow = getVid();\n" +
            "      if (vidNow && window.__btvLoadedVid !== vidNow) {\n" +
            "        var bnUrl = ensureBanglaUrl(urlStr) + '&__btv=1';\n" +
            "        origFetch.call(window, bnUrl, { credentials: 'include' }).then(function(r){ return r.text(); }).then(function(txt){\n" +
            "          if (!sendPayload(vidNow, txt, 'লাইভ-ট্র্যাক')) {\n" +
            "            origFetch.call(window, urlStr + '&__btv=1', { credentials: 'include' }).then(function(r2){ return r2.text(); }).then(function(t2){ sendPayload(vidNow, t2, 'মূল-ট্র্যাক'); }).catch(function(){});\n" +
            "          }\n" +
            "        }).catch(function(){});\n" +
            "      }\n" +
            "    }\n" +
            "    return origFetch.apply(this, arguments);\n" +
            "  };\n" +
            "  var origOpen = XMLHttpRequest.prototype.open;\n" +
            "  XMLHttpRequest.prototype.open = function(method, url){\n" +
            "    if (typeof url === 'string' && url.indexOf('/api/timedtext') !== -1 && url.indexOf('__btv=1') === -1) {\n" +
            "      var vidNow = getVid();\n" +
            "      if (vidNow && window.__btvLoadedVid !== vidNow) {\n" +
            "        var bnUrl = ensureBanglaUrl(url) + '&__btv=1';\n" +
            "        origFetch.call(window, bnUrl, { credentials: 'include' }).then(function(r){ return r.text(); }).then(function(txt){ sendPayload(vidNow, txt, 'লাইভ-XHR'); }).catch(function(){});\n" +
            "      }\n" +
            "    }\n" +
            "    return origOpen.apply(this, arguments);\n" +
            "  };\n" +
            "  function fetchFromTracks(vid, tracks){\n" +
            "    var best = pickBestTrack(tracks);\n" +
            "    if (!best || !best.url) return Promise.resolve(false);\n" +
            "    var target = ensureBanglaUrl(best.url) + '&__btv=1';\n" +
            "    return origFetch.call(window, target, { credentials: 'include' })\n" +
            "      .then(function(r){ return r.text(); })\n" +
            "      .then(function(txt){\n" +
            "        if (sendPayload(vid, txt, best.label)) return true;\n" +
            "        var xmlUrl = target.replace('fmt=json3', 'fmt=srv3');\n" +
            "        return origFetch.call(window, xmlUrl, { credentials: 'include' })\n" +
            "          .then(function(r2){ return r2.text(); })\n" +
            "          .then(function(t2){ return sendPayload(vid, t2, best.label); });\n" +
            "      }).catch(function(){ return false; });\n" +
            "  }\n" +
            "  function extractTracksFromObj(pr){\n" +
            "    try { return pr && pr.captions && pr.captions.playerCaptionsTracklistRenderer && pr.captions.playerCaptionsTracklistRenderer.captionTracks || null; } catch(e){ return null; }\n" +
            "  }\n" +
            "  window.__btvReloadSubs = function(forceVid){\n" +
            "    var vid = forceVid || getVid();\n" +
            "    if (!vid || window.__btvFetching) return;\n" +
            "    window.__btvFetching = true;\n" +
            "    window.__btvLoadedVid = '';\n" +
            "    var p = Promise.resolve(false);\n" +
            "    try {\n" +
            "      var mp = document.getElementById('movie_player');\n" +
            "      if (mp && typeof mp.getPlayerResponse === 'function') {\n" +
            "        var mpr = mp.getPlayerResponse();\n" +
            "        if (mpr && mpr.videoDetails && mpr.videoDetails.videoId === vid) {\n" +
            "          var mtr = extractTracksFromObj(mpr);\n" +
            "          if (mtr) p = fetchFromTracks(vid, mtr);\n" +
            "        }\n" +
            "      }\n" +
            "    } catch(e){}\n" +
            "    p = p.then(function(ok){\n" +
            "      if (ok) return true;\n" +
            "      try {\n" +
            "        var pr = window.ytInitialPlayerResponse;\n" +
            "        if (pr && pr.videoDetails && pr.videoDetails.videoId === vid) {\n" +
            "          var tr = extractTracksFromObj(pr);\n" +
            "          if (tr) return fetchFromTracks(vid, tr);\n" +
            "        }\n" +
            "      } catch(e){}\n" +
            "      return false;\n" +
            "    });\n" +
            "    p.then(function(ok){\n" +
            "      if (ok) return true;\n" +
            "      return origFetch.call(window, 'https://m.youtube.com/watch?v=' + encodeURIComponent(vid), { credentials: 'include' })\n" +
            "        .then(function(r){ return r.text(); })\n" +
            "        .then(function(html){\n" +
            "          var marker = '\"captionTracks\":[';\n" +
            "          if (html.indexOf(marker) === -1 && html.indexOf('captionTracks') !== -1) {\n" +
            "            html = html.replace(/\\\\x([0-9a-fA-F]{2})/g, function(_, h){ return String.fromCharCode(parseInt(h, 16)); });\n" +
            "          }\n" +
            "          var pos = html.indexOf(marker);\n" +
            "          if (pos === -1) return false;\n" +
            "          var start = pos + marker.length - 1;\n" +
            "          var depth = 0, end = -1;\n" +
            "          for (var i = start; i < html.length && i < start + 60000; i++) {\n" +
            "            var ch = html.charAt(i);\n" +
            "            if (ch === '[') depth++;\n" +
            "            else if (ch === ']') { depth--; if (depth === 0) { end = i + 1; break; } }\n" +
            "          }\n" +
            "          if (end === -1) return false;\n" +
            "          var tracks = JSON.parse(html.substring(start, end));\n" +
            "          return fetchFromTracks(vid, tracks);\n" +
            "        });\n" +
            "    }).then(function(ok){\n" +
            "      window.__btvFetching = false;\n" +
            "      if (!ok && window.__btvLoadedVid !== vid) {\n" +
            "        var ccBtn = document.querySelector('.ytp-subtitles-button, button[aria-label*=\"Caption\"], button[aria-label*=\"Subtitle\"]');\n" +
            "        if (ccBtn && ccBtn.getAttribute('aria-pressed') === 'false') { try { ccBtn.click(); } catch(e){} }\n" +
            "        AndroidBridge.onSubtitleError(vid, 'সাবটাইটেল খোঁজা হচ্ছে...');\n" +
            "      }\n" +
            "    }).catch(function(){\n" +
            "      window.__btvFetching = false;\n" +
            "    });\n" +
            "  };\n" +
            "  window.__btvSetVolume = function(v){\n" +
            "    window.__btvDesiredVol = v;\n" +
            "    var vidEl = document.querySelector('video');\n" +
            "    if (vidEl) { try { vidEl.volume = Math.max(0, Math.min(1, v)); vidEl.muted = (v <= 0.001); } catch(e){} }\n" +
            "  };\n" +
            "  window.__btvSetRate = function(r){\n" +
            "    window.__btvDesiredRate = r;\n" +
            "    var vidEl = document.querySelector('video');\n" +
            "    if (vidEl) { try { vidEl.playbackRate = Math.max(0.5, Math.min(1.5, r)); } catch(e){} }\n" +
            "  };\n" +
            "  setInterval(function(){\n" +
            "    var vid = getVid();\n" +
            "    if (vid && vid !== window.__btvLastVid) {\n" +
            "      window.__btvLastVid = vid;\n" +
            "      window.__btvLoadedVid = '';\n" +
            "      window.__btvDesiredVol = 1.0;\n" +
            "      window.__btvDesiredRate = 1.0;\n" +
            "      AndroidBridge.onVideoChanged(vid, document.title || 'YouTube', location.href);\n" +
            "      setTimeout(function(){ window.__btvReloadSubs(vid); }, 700);\n" +
            "    }\n" +
            "    var vidEl = document.querySelector('video');\n" +
            "    if (vidEl && vid) {\n" +
            "      var isAd = !!document.querySelector('.ad-showing, .ad-interrupting, .ytp-ad-player-overlay, .ytp-ad-text, ytm-promoted-sparkles-web-renderer');\n" +
            "      if (!isAd) {\n" +
            "        if (Math.abs(vidEl.volume - window.__btvDesiredVol) > 0.03) {\n" +
            "          try { vidEl.volume = window.__btvDesiredVol; vidEl.muted = (window.__btvDesiredVol <= 0.001); } catch(e){}\n" +
            "        }\n" +
            "        if (Math.abs(vidEl.playbackRate - window.__btvDesiredRate) > 0.02) {\n" +
            "          try { vidEl.playbackRate = window.__btvDesiredRate; } catch(e){}\n" +
            "        }\n" +
            "      }\n" +
            "      AndroidBridge.onVideoTick(vid, vidEl.currentTime || 0, !!vidEl.paused, isAd);\n" +
            "    }\n" +
            "  }, 120);\n" +
            "})();"
        webView.evaluateJavascript(js, null)
    }

    inner class YouTubeBridge {
        @JavascriptInterface
        fun onVideoChanged(videoId: String, title: String, url: String) {
            currentVideoId = videoId
            currentPageTitle = title
            currentPageUrl = url
            manualSrtLoadedForVideo = ""
            coordinator.clearForNewVideo(videoId)
        }

        @JavascriptInterface
        fun onSubtitlesLoaded(videoId: String, format: String, payload: String, label: String) {
            if (manualSrtLoadedForVideo == videoId) return
            val customWords = prefs.getCustomWords()
            val cues = if (format == "json3") {
                SubtitleEngine.parseJson3(payload, customWords)
            } else {
                SubtitleEngine.parseXmlTimedText(payload, customWords)
            }
            if (cues.isNotEmpty()) {
                coordinator.loadCues(videoId, cues)
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        "সাবটাইটেল পাওয়া গেছে ($label): ${cues.size}টি পূর্ণ বাক্য",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        @JavascriptInterface
        fun onSubtitleError(videoId: String, reason: String) {
            if (manualSrtLoadedForVideo == videoId) return
            runOnUiThread {
                setStatusDotColor(Color.parseColor("#9E9E9E"))
            }
        }

        @JavascriptInterface
        fun onVideoTick(videoId: String, currentTime: Double, isPaused: Boolean, isAd: Boolean) {
            coordinator.onVideoTick(videoId, currentTime, isPaused, isAd)
        }
    }

    override fun onEngineState(state: String) {
        runOnUiThread {
            val col = when (state) {
                "edge" -> Color.parseColor("#4CAF50")
                "google" -> Color.parseColor("#FFC107")
                "ad", "slow" -> Color.parseColor("#FF7043")
                else -> Color.parseColor("#9E9E9E")
            }
            setStatusDotColor(col)
        }
    }

    override fun onSubtitleDisplay(text: String) {
        runOnUiThread {
            if (text.isBlank() || !prefs.subtitleOverlayEnabled || !prefs.readerEnabled) {
                subtitleOverlay.visibility = View.GONE
            } else {
                subtitleOverlay.text = text
                subtitleOverlay.visibility = View.VISIBLE
            }
        }
    }

    override fun onVideoVolume(volume: Float) {
        runOnUiThread {
            val v = String.format(Locale.US, "%.2f", volume)
            webView.evaluateJavascript("window.__btvSetVolume && window.__btvSetVolume($v);", null)
        }
    }

    override fun onVideoRate(rate: Float) {
        runOnUiThread {
            val r = String.format(Locale.US, "%.2f", rate)
            webView.evaluateJavascript("window.__btvSetRate && window.__btvSetRate($r);", null)
        }
    }

    private fun showControlDialog() {
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 24, 36, 24)
        }
        scroll.addView(box)

        fun addLabel(txt: String): TextView {
            val tv = TextView(this).apply {
                text = txt
                textSize = 13f
                setTextColor(Color.parseColor("#E0E0E0"))
                setPadding(0, 14, 0, 6)
            }
            box.addView(tv)
            return tv
        }

        addLabel("ভয়েস ইঞ্জিন (ব্লক হলে অটো ব্যাকআপ):")
        val engineModes = listOf(
            PrefsStore.ENGINE_AUTO to "অটো (Edge-TTS + Google ব্যাকআপ)",
            PrefsStore.ENGINE_EDGE to "শুধু Edge-TTS (স্বাভাবিক কণ্ঠ)",
            PrefsStore.ENGINE_GOOGLE to "শুধু Google TTS (অফলাইন)"
        )
        val engineSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                engineModes.map { it.second }
            )
            val idx = engineModes.indexOfFirst { it.first == prefs.engineMode }.coerceAtLeast(0)
            setSelection(idx)
        }
        box.addView(engineSpinner)

        addLabel("বাংলা কণ্ঠ (Edge-TTS):")
        val voiceSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                PrefsStore.VOICE_OPTIONS.map { it.label }
            )
            val idx = PrefsStore.VOICE_OPTIONS.indexOfFirst { it.id == prefs.voiceId }.coerceAtLeast(0)
            setSelection(idx)
        }
        box.addView(voiceSpinner)

        var curBaseSpd = prefs.baseSpeed
        val baseSpdLbl = addLabel(String.format(Locale.US, "স্বাভাবিক বলার গতি: %.2f×", curBaseSpd))
        val baseSpdBar = SeekBar(this).apply {
            max = 50
            progress = ((curBaseSpd - 0.85f) * 100).toInt().coerceIn(0, 50)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    curBaseSpd = 0.85f + p / 100f
                    baseSpdLbl.text = String.format(Locale.US, "স্বাভাবিক বলার গতি: %.2f×", curBaseSpd)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(baseSpdBar)

        var curMaxSpd = prefs.maxSpeed
        val maxSpdLbl = addLabel(String.format(Locale.US, "সর্বোচ্চ অটো-স্পিড (যান্ত্রিকতা রোধে): %.2f×", curMaxSpd))
        val maxSpdBar = SeekBar(this).apply {
            max = 60
            progress = ((curMaxSpd - 1.20f) * 100).toInt().coerceIn(0, 60)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    curMaxSpd = 1.20f + p / 100f
                    maxSpdLbl.text = String.format(Locale.US, "সর্বোচ্চ অটো-স্পিড (যান্ত্রিকতা রোধে): %.2f×", curMaxSpd)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(maxSpdBar)

        var curDuckVol = prefs.duckVolume
        val duckLbl = addLabel("পড়ার সময় ইউটিউব ভলিউম: ${(curDuckVol * 100).toInt()}%")
        val duckBar = SeekBar(this).apply {
            max = 35
            progress = (curDuckVol * 100).toInt().coerceIn(0, 35)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    curDuckVol = p / 100f
                    duckLbl.text = "পড়ার সময় ইউটিউব ভলিউম: $p%"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(duckBar)

        var curGap = prefs.gapRestoreSec
        val gapLbl = addLabel(String.format(Locale.US, "নরমাল ভলিউমে ফেরার বিরতি: %.1f সেকেন্ড", curGap))
        val gapBar = SeekBar(this).apply {
            max = 35
            progress = ((curGap - 0.5f) * 10).toInt().coerceIn(0, 35)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    curGap = 0.5f + p / 10f
                    gapLbl.text = String.format(Locale.US, "নরমাল ভলিউমে ফেরার বিরতি: %.1f সেকেন্ড", curGap)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(gapBar)

        val swAutoSlow = Switch(this).apply {
            text = "বড় লাইনে ইউটিউব অটো-স্লো (০.৬৫×–০.৯৪×)"
            isChecked = prefs.autoSlowEnabled
            setPadding(0, 14, 0, 10)
        }
        box.addView(swAutoSlow)

        val swOverlay = Switch(this).apply {
            text = "ভিডিওর নিচে বাংলা সাবটাইটেল দেখান"
            isChecked = prefs.subtitleOverlayEnabled
            setPadding(0, 10, 0, 10)
        }
        box.addView(swOverlay)

        val swBgPlay = Switch(this).apply {
            text = "ব্যাকগ্রাউন্ড প্লে (স্ক্রিন বন্ধেও চলবে)"
            isChecked = prefs.backgroundPlayEnabled
            setPadding(0, 10, 0, 14)
        }
        box.addView(swBgPlay)

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("BanglaTube Voice সেটিংস")
            .setView(scroll)
            .setPositiveButton("সেভ করুন") { _, _ ->
                val newEngine = engineModes[engineSpinner.selectedItemPosition].first
                val newVoice = PrefsStore.VOICE_OPTIONS[voiceSpinner.selectedItemPosition].id
                val voiceChanged = (newEngine != prefs.engineMode) || (newVoice != prefs.voiceId)

                prefs.engineMode = newEngine
                prefs.voiceId = newVoice
                prefs.baseSpeed = curBaseSpd
                prefs.maxSpeed = curMaxSpd
                prefs.duckVolume = curDuckVol
                prefs.gapRestoreSec = curGap
                prefs.autoSlowEnabled = swAutoSlow.isChecked
                prefs.subtitleOverlayEnabled = swOverlay.isChecked
                prefs.backgroundPlayEnabled = swBgPlay.isChecked

                webView.allowBackgroundPlayback = prefs.backgroundPlayEnabled
                val bgJs = if (prefs.backgroundPlayEnabled) "true" else "false"
                webView.evaluateJavascript("window.__btvBgPlay = $bgJs;", null)
                if (!prefs.subtitleOverlayEnabled) subtitleOverlay.visibility = View.GONE
                if (voiceChanged) coordinator.invalidateVoiceCache()
                Toast.makeText(this, "সেটিংস সংরক্ষণ হয়েছে", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("বন্ধ", null)
            .create()

        fun addActionBtn(label: String, onClick: () -> Unit) {
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                setOnClickListener {
                    dialog.dismiss()
                    onClick()
                }
            }
            box.addView(b)
        }

        addActionBtn("📂 নিজের .srt / .vtt সাবটাইটেল লোড করুন") { openSrtPicker() }
        addActionBtn("⭐ চ্যানেল ও ভিডিও বুকমার্ক") { showBookmarksDialog() }
        addActionBtn("🗣 নিজস্ব উচ্চারণ তালিকা (Custom Words)") { showCustomWordsDialog() }
        addActionBtn("🔄 সাবটাইটেল আবার খুঁজুন (Reload)") {
            manualSrtLoadedForVideo = ""
            webView.evaluateJavascript("window.__btvReloadSubs && window.__btvReloadSubs();", null)
            Toast.makeText(this, "সাবটাইটেল রিলোড করা হচ্ছে...", Toast.LENGTH_SHORT).show()
        }
        addActionBtn("🏠 ইউটিউব হোম পেজে ফিরুন") { webView.loadUrl(HOME_URL) }

        dialog.show()
    }

    private fun openSrtPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_SRT)
        } catch (_: Exception) {
            Toast.makeText(this, "ফাইল পিকার খোলা যায়নি", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_SRT && resultCode == RESULT_OK) {
            val uri: Uri = data?.data ?: return
            try {
                val sb = StringBuilder()
                contentResolver.openInputStream(uri)?.use { stream ->
                    BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            sb.append(line).append('\n')
                            line = reader.readLine()
                        }
                    }
                }
                val cues = SubtitleEngine.parseSrtOrVtt(sb.toString(), prefs.getCustomWords())
                if (cues.isEmpty()) {
                    Toast.makeText(this, "ফাইলে কোনো বৈধ সাবটাইটেল পাওয়া যায়নি", Toast.LENGTH_LONG).show()
                } else {
                    manualSrtLoadedForVideo = currentVideoId
                    coordinator.loadCues(currentVideoId, cues)
                    Toast.makeText(this, "নিজস্ব সাবটাইটেল লোড হয়েছে: ${cues.size}টি বাক্য", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this, "সাবটাইটেল পড়া যায়নি: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showBookmarksDialog() {
        val list = prefs.getBookmarks()
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 20, 32, 20)
        }
        scroll.addView(box)

        val saveBtn = Button(this).apply {
            text = "+ বর্তমান পেজ বুকমার্ক করুন"
            isAllCaps = false
        }
        box.addView(saveBtn)

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("সংরক্ষিত চ্যানেল ও ভিডিও")
            .setView(scroll)
            .setNegativeButton("বন্ধ", null)
            .create()

        saveBtn.setOnClickListener {
            val u = webView.url ?: currentPageUrl
            val t = webView.title ?: currentPageTitle
            prefs.addBookmark(t, u)
            Toast.makeText(this, "বুকমার্কে যোগ হয়েছে", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
            showBookmarksDialog()
        }

        if (list.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "এখনো কোনো বুকমার্ক নেই। কোনো চ্যানেল বা প্লেলিস্ট খুলে ওপরের বাটনে ট্যাপ করুন।"
                setPadding(8, 24, 8, 12)
                setTextColor(Color.parseColor("#BDBDBD"))
            })
        } else {
            for (item in list) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 10, 0, 10)
                }
                val openTv = TextView(this).apply {
                    text = item.title
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        dialog.dismiss()
                        webView.loadUrl(item.url)
                    }
                }
                val delBtn = Button(this).apply {
                    text = "মুছুন"
                    textSize = 12f
                    setOnClickListener {
                        prefs.removeBookmark(item.url)
                        dialog.dismiss()
                        showBookmarksDialog()
                    }
                }
                row.addView(openTv)
                row.addView(delBtn)
                box.addView(row)
            }
        }
        dialog.show()
    }

    private fun showCustomWordsDialog() {
        val map = prefs.getCustomWords()
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 20, 32, 20)
        }
        scroll.addView(box)

        val etSrc = EditText(this).apply { hint = "সাবটাইটেলের শব্দ (যেমন: Grok)" }
        val etDst = EditText(this).apply { hint = "বাংলা উচ্চারণ (যেমন: গ্রক)" }
        val addBtn = Button(this).apply {
            text = "+ নতুন উচ্চারণ যোগ করুন"
            isAllCaps = false
        }
        box.addView(etSrc)
        box.addView(etDst)
        box.addView(addBtn)

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("নিজস্ব উচ্চারণ তালিকা")
            .setView(scroll)
            .setNegativeButton("বন্ধ", null)
            .create()

        addBtn.setOnClickListener {
            val k = etSrc.text.toString().trim()
            val v = etDst.text.toString().trim()
            if (k.isNotEmpty() && v.isNotEmpty()) {
                map[k] = v
                prefs.saveCustomWords(map)
                coordinator.reNormalizeCues(map)
                Toast.makeText(this, "যোগ হয়েছে: $k -> $v", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                showCustomWordsDialog()
            }
        }

        for ((k, v) in map) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 8, 0, 8)
            }
            val tv = TextView(this).apply {
                text = "$k  →  $v"
                textSize = 14f
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val del = Button(this).apply {
                text = "×"
                setOnClickListener {
                    map.remove(k)
                    prefs.saveCustomWords(map)
                    coordinator.reNormalizeCues(map)
                    dialog.dismiss()
                    showCustomWordsDialog()
                }
            }
            row.addView(tv)
            row.addView(del)
            box.addView(row)
        }

        dialog.show()
    }

    override fun onPause() {
        super.onPause()
        webView.allowBackgroundPlayback = prefs.backgroundPlayEnabled
        if (prefs.backgroundPlayEnabled) {
            PlaybackKeepAliveService.start(this)
        } else {
            webView.onPause()
        }
    }

    override fun onResume() {
        super.onResume()
        PlaybackKeepAliveService.stop(this)
        webView.onResume()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (customView != null) {
            webView.webChromeClient?.onHideCustomView()
            return
        }
        if (webView.canGoBack()) {
            webView.goBack()
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        PlaybackKeepAliveService.stop(this)
        coordinator.release()
        webView.destroy()
        super.onDestroy()
    }
}
