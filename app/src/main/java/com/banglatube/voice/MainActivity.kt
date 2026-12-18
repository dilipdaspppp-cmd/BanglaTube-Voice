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
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.speech.tts.TextToSpeech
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
    private var isExiting: Boolean = false

    private val urlExtractRe = Regex("https?://[^\\s]+")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = PrefsStore(this)
        coordinator = AudioCoordinator(this, prefs, this)
        PlaybackKeepAliveService.onExitRequested = { exitAppCompletely() }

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
        val ccSizePx = prefs.ytCcFontSize
        val js = "(function(){\n" +
            "  window.__btvBgPlay = " + bgFlag + ";\n" +
            "  window.__btvCcSize = " + ccSizePx + ";\n" +
            "  if (window.__btvSetCcSize) { window.__btvSetCcSize(" + ccSizePx + "); }\n" +
            "  if (window.__btvInstalled) { return; }\n" +
            "  window.__btvInstalled = true;\n" +
            "  window.__btvLastVid = '';\n" +
            "  window.__btvLoadedVid = '';\n" +
            "  window.__btvWasAd = false;\n" +
            "  window.__btvReloadGen = 0;\n" +
            "  window.__btvDesiredVol = 1.0;\n" +
            "  window.__btvDesiredRate = 1.0;\n" +
            "  window.__btvVolAnim = null;\n" +
            "  window.__btvFetching = false;\n" +
            "  window.__btvTracksByVid = {};\n" +
            "  window.__btvSetCcSize = function(px){\n" +
            "    window.__btvCcSize = px;\n" +
            "    var css = '.ytp-caption-window-container, .ytp-caption-window-container *, .caption-window, .caption-window *, .ytp-caption-segment, .captions-text, .captions-text *, .caption-visual-line, ytm-caption-window-container, ytm-caption-window-container *, .ytm-caption-window-container, .ytm-caption-window-container * { font-size: ' + px + 'px !important; line-height: 1.12 !important; } ' +\n" +
            "      '.caption-window, .ytp-caption-window-bottom, .ytp-caption-window-top, ytm-caption-window-container { padding: 1px 4px !important; max-width: 92% !important; } ' +\n" +
            "      '.ytp-caption-segment { padding: 0px 2px !important; } ' +\n" +
            "      'video::cue { font-size: ' + px + 'px !important; }';\n" +
            "    var st = document.getElementById('__btv_cc_style');\n" +
            "    if (!st) {\n" +
            "      st = document.createElement('style');\n" +
            "      st.id = '__btv_cc_style';\n" +
            "      (document.head || document.documentElement).appendChild(st);\n" +
            "    }\n" +
            "    st.textContent = css;\n" +
            "  };\n" +
            "  window.__btvSetCcSize(window.__btvCcSize);\n" +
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
            "  function isAdPlaying(){\n" +
            "    try {\n" +
            "      var p = document.getElementById('movie_player');\n" +
            "      if (p && p.classList && (p.classList.contains('ad-showing') || p.classList.contains('ad-interrupting'))) return true;\n" +
            "      return !!document.querySelector('.ad-showing, .ad-interrupting, .ytp-ad-player-overlay, .ytp-ad-player-overlay-layout, .ytp-ad-text, .ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-ad-preview-container');\n" +
            "    } catch(e){ return false; }\n" +
            "  }\n" +
            "  function urlMatchesVid(rawUrl, vid){\n" +
            "    try {\n" +
            "      var u = new URL(rawUrl, location.origin);\n" +
            "      var uv = u.searchParams.get('v');\n" +
            "      if (uv && vid && uv !== vid) return false;\n" +
            "      return true;\n" +
            "    } catch(e){ return true; }\n" +
            "  }\n" +
            "  function buildSubUrl(rawUrl, fmt){\n" +
            "    try {\n" +
            "      var u = new URL(rawUrl, location.origin);\n" +
            "      var lang = (u.searchParams.get('lang') || '').toLowerCase();\n" +
            "      if (lang.indexOf('bn') === 0) { u.searchParams.delete('tlang'); }\n" +
            "      else { u.searchParams.set('tlang', 'bn'); }\n" +
            "      if (fmt) { u.searchParams.set('fmt', fmt); } else { u.searchParams.delete('fmt'); }\n" +
            "      u.searchParams.set('__btv', '1');\n" +
            "      return u.toString();\n" +
            "    } catch(e){ return rawUrl; }\n" +
            "  }\n" +
            "  function rankTracks(tracks, vid){\n" +
            "    if (!tracks || !tracks.length) return [];\n" +
            "    var valid = tracks.filter(function(t){ return t && t.baseUrl && urlMatchesVid(t.baseUrl, vid); });\n" +
            "    if (!valid.length) return [];\n" +
            "    var scored = valid.map(function(t){\n" +
            "      var lc = (t.languageCode || '').toLowerCase();\n" +
            "      var isAsr = (t.kind === 'asr');\n" +
            "      var transOk = (t.isTranslatable !== false);\n" +
            "      var score = 50, label = 'অটো-অনুবাদ (BN)';\n" +
            "      if (lc.indexOf('bn') === 0 && !isAsr) { score = 1; label = 'বাংলা'; }\n" +
            "      else if (lc.indexOf('bn') === 0) { score = 2; label = 'বাংলা অটো'; }\n" +
            "      else if (lc.indexOf('en') === 0 && !isAsr && transOk) { score = 3; label = 'অনুবাদ (EN->BN)'; }\n" +
            "      else if (!isAsr && transOk) { score = 4; label = 'অনুবাদ (BN)'; }\n" +
            "      else if (lc.indexOf('en') === 0 && transOk) { score = 5; label = 'অটো-অনুবাদ (EN->BN)'; }\n" +
            "      else if (transOk) { score = 6; label = 'অটো-অনুবাদ (BN)'; }\n" +
            "      else if (lc.indexOf('en') === 0) { score = 7; label = 'অনুবাদ চেষ্টা (BN)'; }\n" +
            "      else { score = 8; label = 'সাবটাইটেল'; }\n" +
            "      return { url: t.baseUrl, label: label, score: score };\n" +
            "    });\n" +
            "    scored.sort(function(a, b){ return a.score - b.score; });\n" +
            "    return scored.slice(0, 3);\n" +
            "  }\n" +
            "  function sendPayload(vid, text, label, gen){\n" +
            "    if (gen !== undefined && gen !== window.__btvReloadGen) return false;\n" +
            "    if (!vid || getVid() !== vid) return false;\n" +
            "    if (!text || text.length < 20) return false;\n" +
            "    var trimmed = text.trim();\n" +
            "    if (trimmed.indexOf('<html') === 0 || trimmed.indexOf('<!DOCTYPE') === 0) return false;\n" +
            "    var fmt = 'xml';\n" +
            "    if (trimmed.charAt(0) === '{') {\n" +
            "      if (trimmed.indexOf('\"segs\"') === -1) return false;\n" +
            "      fmt = 'json3';\n" +
            "    } else if (trimmed.indexOf('WEBVTT') === 0) {\n" +
            "      if (trimmed.indexOf('-->') === -1) return false;\n" +
            "      fmt = 'vtt';\n" +
            "    } else {\n" +
            "      if (trimmed.indexOf('<text') === -1 && trimmed.indexOf('<p') === -1) return false;\n" +
            "    }\n" +
            "    window.__btvLoadedVid = vid;\n" +
            "    AndroidBridge.onSubtitlesLoaded(vid, fmt, text, label || 'বাংলা');\n" +
            "    return true;\n" +
            "  }\n" +
            "  function extractTracksFromObj(pr){\n" +
            "    try { return pr && pr.captions && pr.captions.playerCaptionsTracklistRenderer && pr.captions.playerCaptionsTracklistRenderer.captionTracks || null; } catch(e){ return null; }\n" +
            "  }\n" +
            "  function extractTracksFromHtml(html){\n" +
            "    var marker = '\"captionTracks\":[';\n" +
            "    if (html.indexOf(marker) === -1 && html.indexOf('captionTracks') !== -1) {\n" +
            "      html = html.replace(/\\\\x([0-9a-fA-F]{2})/g, function(_, h){ return String.fromCharCode(parseInt(h, 16)); });\n" +
            "    }\n" +
            "    var pos = html.indexOf(marker);\n" +
            "    if (pos === -1) return null;\n" +
            "    var start = pos + marker.length - 1;\n" +
            "    var depth = 0, end = -1, inStr = false, esc = false;\n" +
            "    for (var i = start; i < html.length && i < start + 120000; i++) {\n" +
            "      var ch = html.charAt(i);\n" +
            "      if (inStr) {\n" +
            "        if (esc) { esc = false; }\n" +
            "        else if (ch === '\\\\') { esc = true; }\n" +
            "        else if (ch === '\"') { inStr = false; }\n" +
            "      } else {\n" +
            "        if (ch === '\"') { inStr = true; }\n" +
            "        else if (ch === '[') { depth++; }\n" +
            "        else if (ch === ']') { depth--; if (depth === 0) { end = i + 1; break; } }\n" +
            "      }\n" +
            "    }\n" +
            "    if (end === -1) return null;\n" +
            "    try { return JSON.parse(html.substring(start, end)); } catch(e){ return null; }\n" +
            "  }\n" +
            "  var origFetch = window.fetch;\n" +
            "  function tryOneTrack(vid, tr, gen){\n" +
            "    var fmts = ['json3', 'srv3', 'vtt', ''];\n" +
            "    var chain = Promise.resolve(false);\n" +
            "    fmts.forEach(function(f){\n" +
            "      chain = chain.then(function(ok){\n" +
            "        if (ok || gen !== window.__btvReloadGen || window.__btvLoadedVid === vid) return ok;\n" +
            "        var target = buildSubUrl(tr.url, f);\n" +
            "        return origFetch.call(window, target, { credentials: 'include' })\n" +
            "          .then(function(r){ return r.ok ? r.text() : ''; })\n" +
            "          .then(function(txt){ return sendPayload(vid, txt, tr.label, gen); })\n" +
            "          .catch(function(){ return false; });\n" +
            "      });\n" +
            "    });\n" +
            "    return chain;\n" +
            "  }\n" +
            "  function fetchFromTracks(vid, tracks, gen){\n" +
            "    var list = rankTracks(tracks, vid);\n" +
            "    if (!list.length) return Promise.resolve(false);\n" +
            "    var chain = Promise.resolve(false);\n" +
            "    list.forEach(function(tr){\n" +
            "      chain = chain.then(function(ok){\n" +
            "        if (ok || gen !== window.__btvReloadGen || window.__btvLoadedVid === vid) return ok;\n" +
            "        return tryOneTrack(vid, tr, gen);\n" +
            "      });\n" +
            "    });\n" +
            "    return chain;\n" +
            "  }\n" +
            "  function fetchViaInnerTube(vid){\n" +
            "    try {\n" +
            "      var apiKey = (window.ytcfg && window.ytcfg.get) ? window.ytcfg.get('INNERTUBE_API_KEY') : '';\n" +
            "      var ctx = (window.ytcfg && window.ytcfg.get) ? window.ytcfg.get('INNERTUBE_CONTEXT') : null;\n" +
            "      if (!apiKey || !ctx) return Promise.resolve(null);\n" +
            "      var url = location.origin + '/youtubei/v1/player?key=' + encodeURIComponent(apiKey) + '&__btv=1';\n" +
            "      return origFetch.call(window, url, {\n" +
            "        method: 'POST',\n" +
            "        credentials: 'include',\n" +
            "        headers: { 'Content-Type': 'application/json' },\n" +
            "        body: JSON.stringify({ context: ctx, videoId: vid })\n" +
            "      }).then(function(r){ return r.ok ? r.json() : null; })\n" +
            "        .then(function(data){\n" +
            "          if (data && data.videoDetails && data.videoDetails.videoId === vid) {\n" +
            "            return extractTracksFromObj(data);\n" +
            "          }\n" +
            "          return null;\n" +
            "        }).catch(function(){ return null; });\n" +
            "    } catch(e){ return Promise.resolve(null); }\n" +
            "  }\n" +
            "  function toggleCcForCapture(){\n" +
            "    try {\n" +
            "      if (isAdPlaying()) return;\n" +
            "      var ccBtn = document.querySelector('button.ytm-closed-captioning-button, .ytp-subtitles-button, button[aria-label*=\"Caption\"], button[aria-label*=\"Subtitle\"], button[aria-label*=\"সাবটাইটেল\"]');\n" +
            "      if (!ccBtn) return;\n" +
            "      if (ccBtn.getAttribute('aria-pressed') === 'true') {\n" +
            "        ccBtn.click();\n" +
            "        setTimeout(function(){ try { if (!isAdPlaying()) ccBtn.click(); } catch(e){} }, 350);\n" +
            "      } else {\n" +
            "        ccBtn.click();\n" +
            "      }\n" +
            "    } catch(e){}\n" +
            "  }\n" +
            "  window.fetch = function(input, init){\n" +
            "    var urlStr = (typeof input === 'string') ? input : (input && input.url ? input.url : '');\n" +
            "    var resPromise = origFetch.apply(this, arguments);\n" +
            "    try {\n" +
            "      if (urlStr && urlStr.indexOf('/youtubei/v1/player') !== -1 && urlStr.indexOf('__btv=1') === -1) {\n" +
            "        resPromise.then(function(resp){\n" +
            "          try {\n" +
            "            resp.clone().json().then(function(data){\n" +
            "              var pVid = data && data.videoDetails && data.videoDetails.videoId;\n" +
            "              var tr = extractTracksFromObj(data);\n" +
            "              if (pVid && tr && tr.length) {\n" +
            "                window.__btvTracksByVid[pVid] = tr;\n" +
            "                if (getVid() === pVid && !isAdPlaying() && window.__btvLoadedVid !== pVid) {\n" +
            "                  fetchFromTracks(pVid, tr, window.__btvReloadGen);\n" +
            "                }\n" +
            "              }\n" +
            "            }).catch(function(){});\n" +
            "          } catch(e){}\n" +
            "        }).catch(function(){});\n" +
            "      } else if (urlStr && urlStr.indexOf('/api/timedtext') !== -1 && urlStr.indexOf('__btv=1') === -1) {\n" +
            "        var vidNow = getVid();\n" +
            "        if (vidNow && !isAdPlaying() && urlMatchesVid(urlStr, vidNow) && window.__btvLoadedVid !== vidNow) {\n" +
            "          var g = window.__btvReloadGen;\n" +
            "          tryOneTrack(vidNow, { url: urlStr, label: 'লাইভ-ট্র্যাক' }, g);\n" +
            "        }\n" +
            "      }\n" +
            "    } catch(e){}\n" +
            "    return resPromise;\n" +
            "  };\n" +
            "  var origOpen = XMLHttpRequest.prototype.open;\n" +
            "  XMLHttpRequest.prototype.open = function(method, url){\n" +
            "    this.__btvUrl = (typeof url === 'string') ? url : '';\n" +
            "    if (this.__btvUrl.indexOf('/api/timedtext') !== -1 && this.__btvUrl.indexOf('__btv=1') === -1) {\n" +
            "      var vidNow = getVid();\n" +
            "      if (vidNow && !isAdPlaying() && urlMatchesVid(this.__btvUrl, vidNow) && window.__btvLoadedVid !== vidNow) {\n" +
            "        var g = window.__btvReloadGen;\n" +
            "        tryOneTrack(vidNow, { url: this.__btvUrl, label: 'লাইভ-XHR' }, g);\n" +
            "      }\n" +
            "    }\n" +
            "    return origOpen.apply(this, arguments);\n" +
            "  };\n" +
            "  var origSend = XMLHttpRequest.prototype.send;\n" +
            "  XMLHttpRequest.prototype.send = function(){\n" +
            "    var xhr = this;\n" +
            "    if (xhr.__btvUrl && xhr.__btvUrl.indexOf('/youtubei/v1/player') !== -1 && xhr.__btvUrl.indexOf('__btv=1') === -1) {\n" +
            "      xhr.addEventListener('load', function(){\n" +
            "        try {\n" +
            "          var data = JSON.parse(xhr.responseText);\n" +
            "          var pVid = data && data.videoDetails && data.videoDetails.videoId;\n" +
            "          var tr = extractTracksFromObj(data);\n" +
            "          if (pVid && tr && tr.length) {\n" +
            "            window.__btvTracksByVid[pVid] = tr;\n" +
            "            if (getVid() === pVid && !isAdPlaying() && window.__btvLoadedVid !== pVid) {\n" +
            "              fetchFromTracks(pVid, tr, window.__btvReloadGen);\n" +
            "            }\n" +
            "          }\n" +
            "        } catch(e){}\n" +
            "      });\n" +
            "    }\n" +
            "    return origSend.apply(this, arguments);\n" +
            "  };\n" +
            "  window.__btvReloadSubs = function(forceVid, allowClickCc, isManual){\n" +
            "    var vid = forceVid || getVid();\n" +
            "    if (!vid) return;\n" +
            "    if (!isManual && (window.__btvFetching || window.__btvLoadedVid === vid)) return;\n" +
            "    if (!isManual && isAdPlaying()) return;\n" +
            "    var gen = window.__btvReloadGen;\n" +
            "    window.__btvFetching = true;\n" +
            "    var p = Promise.resolve(false);\n" +
            "    if (!isManual) {\n" +
            "      try {\n" +
            "        var cachedTr = window.__btvTracksByVid[vid];\n" +
            "        if (cachedTr && cachedTr.length) p = fetchFromTracks(vid, cachedTr, gen);\n" +
            "      } catch(e){}\n" +
            "    }\n" +
            "    p = p.then(function(ok){\n" +
            "      if (ok || gen !== window.__btvReloadGen || window.__btvLoadedVid === vid) return true;\n" +
            "      try {\n" +
            "        var mp = document.getElementById('movie_player');\n" +
            "        if (mp && typeof mp.getPlayerResponse === 'function') {\n" +
            "          var mpr = mp.getPlayerResponse();\n" +
            "          if (mpr && mpr.videoDetails && mpr.videoDetails.videoId === vid) {\n" +
            "            var mtr = extractTracksFromObj(mpr);\n" +
            "            if (mtr) return fetchFromTracks(vid, mtr, gen);\n" +
            "          }\n" +
            "        }\n" +
            "      } catch(e){}\n" +
            "      return false;\n" +
            "    });\n" +
            "    p = p.then(function(ok){\n" +
            "      if (ok || gen !== window.__btvReloadGen || window.__btvLoadedVid === vid) return true;\n" +
            "      try {\n" +
            "        var pr = window.ytInitialPlayerResponse;\n" +
            "        if (pr && pr.videoDetails && pr.videoDetails.videoId === vid) {\n" +
            "          var tr = extractTracksFromObj(pr);\n" +
            "          if (tr) return fetchFromTracks(vid, tr, gen);\n" +
            "        }\n" +
            "      } catch(e){}\n" +
            "      return false;\n" +
            "    });\n" +
            "    p = p.then(function(ok){\n" +
            "      if (ok || gen !== window.__btvReloadGen || window.__btvLoadedVid === vid) return true;\n" +
            "      return fetchViaInnerTube(vid).then(function(tr){\n" +
            "        if (!tr || !tr.length) return false;\n" +
            "        window.__btvTracksByVid[vid] = tr;\n" +
            "        return fetchFromTracks(vid, tr, gen);\n" +
            "      });\n" +
            "    });\n" +
            "    p.then(function(ok){\n" +
            "      if (ok || gen !== window.__btvReloadGen || window.__btvLoadedVid === vid) return true;\n" +
            "      return origFetch.call(window, 'https://m.youtube.com/watch?v=' + encodeURIComponent(vid) + '&__btv=1', { credentials: 'include' })\n" +
            "        .then(function(r){ return r.text(); })\n" +
            "        .then(function(html){\n" +
            "          var tracks = extractTracksFromHtml(html);\n" +
            "          if (!tracks) return false;\n" +
            "          window.__btvTracksByVid[vid] = tracks;\n" +
            "          return fetchFromTracks(vid, tracks, gen);\n" +
            "        });\n" +
            "    }).then(function(ok){\n" +
            "      if (gen === window.__btvReloadGen) window.__btvFetching = false;\n" +
            "      if (!ok && gen === window.__btvReloadGen && window.__btvLoadedVid !== vid) {\n" +
            "        if (allowClickCc && !isAdPlaying()) { toggleCcForCapture(); }\n" +
            "        if (isManual) {\n" +
            "          setTimeout(function(){\n" +
            "            if (gen === window.__btvReloadGen && window.__btvLoadedVid !== vid) {\n" +
            "              AndroidBridge.onReloadNotice('এই ভিডিওতে কোনো সাবটাইটেল পাওয়া যায়নি (চাইলে নিজের .srt লোড করুন)');\n" +
            "            }\n" +
            "          }, 2500);\n" +
            "        } else {\n" +
            "          AndroidBridge.onSubtitleError(vid, 'সাবটাইটেল পাওয়া যায়নি');\n" +
            "        }\n" +
            "      }\n" +
            "    }).catch(function(){\n" +
            "      if (gen === window.__btvReloadGen) window.__btvFetching = false;\n" +
            "    });\n" +
            "  };\n" +
            "  window.__btvForceReloadSubs = function(){\n" +
            "    var vid = getVid();\n" +
            "    if (!vid) {\n" +
            "      AndroidBridge.onReloadNotice('আগে একটি ইউটিউব ভিডিও খুলুন');\n" +
            "      return;\n" +
            "    }\n" +
            "    if (isAdPlaying()) {\n" +
            "      AndroidBridge.onReloadNotice('বিজ্ঞাপন চলছে — অ্যাড শেষ বা স্কিপ করে আবার ট্যাপ করুন');\n" +
            "      return;\n" +
            "    }\n" +
            "    window.__btvReloadGen++;\n" +
            "    window.__btvFetching = false;\n" +
            "    window.__btvLoadedVid = '';\n" +
            "    delete window.__btvTracksByVid[vid];\n" +
            "    window.__btvReloadSubs(vid, true, true);\n" +
            "  };\n" +
            "  function applyVolNow(v){\n" +
            "    var vidEl = document.querySelector('video');\n" +
            "    if (vidEl) { try { var cv = Math.max(0, Math.min(1, v)); vidEl.volume = cv; vidEl.muted = (cv <= 0.001); } catch(e){} }\n" +
            "  }\n" +
            "  window.__btvSetVolume = function(target){\n" +
            "    target = Math.max(0, Math.min(1, target));\n" +
            "    if (window.__btvVolAnim) { clearInterval(window.__btvVolAnim); window.__btvVolAnim = null; }\n" +
            "    var vidEl = document.querySelector('video');\n" +
            "    var cur = vidEl ? (vidEl.muted ? 0.0 : vidEl.volume) : window.__btvDesiredVol;\n" +
            "    if (target <= cur + 0.02) {\n" +
            "      window.__btvDesiredVol = target;\n" +
            "      applyVolNow(target);\n" +
            "      return;\n" +
            "    }\n" +
            "    var startVol = cur;\n" +
            "    var durationMs = 1000;\n" +
            "    var startTime = Date.now();\n" +
            "    window.__btvDesiredVol = startVol;\n" +
            "    applyVolNow(startVol);\n" +
            "    window.__btvVolAnim = setInterval(function(){\n" +
            "      var frac = Math.min(1, (Date.now() - startTime) / durationMs);\n" +
            "      var eased = frac * frac * (3 - 2 * frac);\n" +
            "      var vNow = startVol + (target - startVol) * eased;\n" +
            "      window.__btvDesiredVol = vNow;\n" +
            "      applyVolNow(vNow);\n" +
            "      if (frac >= 1) {\n" +
            "        clearInterval(window.__btvVolAnim);\n" +
            "        window.__btvVolAnim = null;\n" +
            "        window.__btvDesiredVol = target;\n" +
            "        applyVolNow(target);\n" +
            "      }\n" +
            "    }, 40);\n" +
            "  };\n" +
            "  window.__btvSetRate = function(r){\n" +
            "    window.__btvDesiredRate = r;\n" +
            "    var vidEl = document.querySelector('video');\n" +
            "    if (vidEl) { try { vidEl.playbackRate = Math.max(0.5, Math.min(1.5, r)); } catch(e){} }\n" +
            "  };\n" +
            "  setInterval(function(){\n" +
            "    if (!document.getElementById('__btv_cc_style') && window.__btvSetCcSize) {\n" +
            "      window.__btvSetCcSize(window.__btvCcSize || 9);\n" +
            "    }\n" +
            "    var vid = getVid();\n" +
            "    var isAd = isAdPlaying();\n" +
            "    if (vid !== window.__btvLastVid) {\n" +
            "      window.__btvLastVid = vid;\n" +
            "      window.__btvLoadedVid = '';\n" +
            "      window.__btvFetching = false;\n" +
            "      window.__btvReloadGen++;\n" +
            "      window.__btvWasAd = isAd;\n" +
            "      if (window.__btvVolAnim) { clearInterval(window.__btvVolAnim); window.__btvVolAnim = null; }\n" +
            "      window.__btvDesiredVol = 1.0;\n" +
            "      window.__btvDesiredRate = 1.0;\n" +
            "      applyVolNow(1.0);\n" +
            "      AndroidBridge.onVideoChanged(vid, document.title || 'YouTube', location.href);\n" +
            "      if (vid && !isAd) {\n" +
            "        setTimeout(function(){ window.__btvReloadSubs(vid, false, false); }, 600);\n" +
            "        setTimeout(function(){ window.__btvReloadSubs(vid, true, false); }, 2200);\n" +
            "        setTimeout(function(){ window.__btvReloadSubs(vid, false, false); }, 4500);\n" +
            "      }\n" +
            "    } else if (window.__btvWasAd && !isAd && vid) {\n" +
            "      window.__btvWasAd = false;\n" +
            "      if (window.__btvLoadedVid !== vid) {\n" +
            "        window.__btvFetching = false;\n" +
            "        setTimeout(function(){ window.__btvReloadSubs(vid, false, false); }, 400);\n" +
            "        setTimeout(function(){ window.__btvReloadSubs(vid, true, false); }, 1800);\n" +
            "        setTimeout(function(){ window.__btvReloadSubs(vid, false, false); }, 3800);\n" +
            "      }\n" +
            "    } else {\n" +
            "      window.__btvWasAd = isAd;\n" +
            "    }\n" +
            "    var vidEl = document.querySelector('video');\n" +
            "    if (vidEl && vid) {\n" +
            "      if (!isAd) {\n" +
            "        if (!window.__btvVolAnim && Math.abs(vidEl.volume - window.__btvDesiredVol) > 0.03) {\n" +
            "          applyVolNow(window.__btvDesiredVol);\n" +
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
            if (videoId.isBlank() || videoId != currentVideoId) return
            if (manualSrtLoadedForVideo == videoId) return
            val customWords = prefs.getCustomWords()
            val cues = when (format) {
                "json3" -> SubtitleEngine.parseJson3(payload, customWords)
                "vtt" -> SubtitleEngine.parseSrtOrVtt(payload, customWords)
                else -> SubtitleEngine.parseXmlTimedText(payload, customWords)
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
                if (coordinator.isTtsReady()) {
                    setStatusDotColor(Color.parseColor("#9E9E9E"))
                }
            }
        }

        @JavascriptInterface
        fun onReloadNotice(msg: String) {
            runOnUiThread {
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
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
                "ready" -> Color.parseColor("#4CAF50")
                "ad", "slow" -> Color.parseColor("#FF7043")
                "error" -> Color.parseColor("#E53935")
                else -> Color.parseColor("#9E9E9E")
            }
            setStatusDotColor(col)
        }
    }

    override fun onTtsStatus(ready: Boolean, message: String) {
        runOnUiThread {
            if (!ready) {
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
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
            if (!isExiting) {
                val v = String.format(Locale.US, "%.2f", volume)
                webView.evaluateJavascript("window.__btvSetVolume && window.__btvSetVolume($v);", null)
            }
        }
    }

    override fun onVideoRate(rate: Float) {
        runOnUiThread {
            if (!isExiting) {
                val r = String.format(Locale.US, "%.2f", rate)
                webView.evaluateJavascript("window.__btvSetRate && window.__btvSetRate($r);", null)
            }
        }
    }

    private fun openSystemTtsSettings() {
        try {
            val intent = Intent("com.android.settings.TTS_SETTINGS")
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
            } catch (_: Exception) {
                Toast.makeText(this, "ফোনের Settings > System > Text-to-speech খুলুন", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun exitAppCompletely() {
        if (isExiting) return
        isExiting = true
        PlaybackKeepAliveService.onExitRequested = null
        PlaybackKeepAliveService.stop(this)
        coordinator.release()
        try {
            webView.allowBackgroundPlayback = false
            webView.evaluateJavascript("var v=document.querySelector('video');if(v){v.pause();v.muted=true;}", null)
            webView.stopLoading()
            webView.onPause()
            webView.loadUrl("about:blank")
            webView.destroy()
        } catch (_: Exception) {
        }
        finishAndRemoveTask()
        Handler(Looper.getMainLooper()).postDelayed({
            Process.killProcess(Process.myPid())
        }, 150)
    }

    private fun showExitConfirmDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 24)
        }
        val msg = TextView(this).apply {
            text = "সাধারণভাবে বেরিয়ে গেলে একটু পর আবার খুললেই ঠিক এখান থেকেই দেখতে পারবেন।"
            textSize = 14f
            setTextColor(Color.parseColor("#E0E0E0"))
            setPadding(0, 0, 0, 20)
        }
        box.addView(msg)

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("BanglaTube Voice থেকে বের হবেন?")
            .setView(box)
            .create()

        fun addDialogBtn(label: String, bgColor: Int, onClick: () -> Unit) {
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                setBackgroundColor(bgColor)
                setTextColor(Color.WHITE)
                setOnClickListener {
                    dialog.dismiss()
                    onClick()
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 14
            }
            box.addView(b, lp)
        }

        addDialogBtn("↩ সাধারণভাবে বেরিয়ে যান (মিনিমাইজ)", Color.parseColor("#1976D2")) {
            moveTaskToBack(true)
        }
        addDialogBtn("⏻ সম্পূর্ণ বন্ধ করুন (ব্যাকগ্রাউন্ডসহ Exit)", Color.parseColor("#C62828")) {
            exitAppCompletely()
        }
        addDialogBtn("বাতিল (ভিডিও দেখব)", Color.parseColor("#424242")) {
        }

        dialog.show()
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

        val statusTv = TextView(this).apply {
            val prefix = if (coordinator.isTtsReady()) "✅ " else "⚠ "
            text = prefix + coordinator.getTtsStatusSummary()
            textSize = 13f
            setTextColor(if (coordinator.isTtsReady()) Color.parseColor("#81C784") else Color.parseColor("#FF8A65"))
            setPadding(0, 0, 0, 10)
        }
        box.addView(statusTv)

        addLabel("বাংলা কণ্ঠ (Google TTS):")
        val voiceOpts = coordinator.getBanglaVoiceOptions()
        val voiceSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                voiceOpts.map { it.second }
            )
            val idx = voiceOpts.indexOfFirst { it.first == prefs.voiceName }.coerceAtLeast(0)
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

        var curCcSize = prefs.ytCcFontSize
        val ccSizeLbl = addLabel("ইউটিউব CC লেখার সাইজ: ${curCcSize}px (একদম ছোট = ৭–৯)")
        val ccSizeBar = SeekBar(this).apply {
            max = 11
            progress = (curCcSize - 7).coerceIn(0, 11)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    curCcSize = 7 + p
                    ccSizeLbl.text = "ইউটিউব CC লেখার সাইজ: ${curCcSize}px (একদম ছোট = ৭–৯)"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(ccSizeBar)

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
                val newVoice = voiceOpts[voiceSpinner.selectedItemPosition].first
                val voiceChanged = (newVoice != prefs.voiceName)

                prefs.voiceName = newVoice
                prefs.baseSpeed = curBaseSpd
                prefs.maxSpeed = curMaxSpd
                prefs.duckVolume = curDuckVol
                prefs.gapRestoreSec = curGap
                prefs.ytCcFontSize = curCcSize
                prefs.autoSlowEnabled = swAutoSlow.isChecked
                prefs.subtitleOverlayEnabled = swOverlay.isChecked
                prefs.backgroundPlayEnabled = swBgPlay.isChecked

                webView.allowBackgroundPlayback = prefs.backgroundPlayEnabled
                val bgJs = if (prefs.backgroundPlayEnabled) "true" else "false"
                webView.evaluateJavascript("window.__btvBgPlay = $bgJs;", null)
                webView.evaluateJavascript("window.__btvSetCcSize && window.__btvSetCcSize($curCcSize);", null)
                if (!prefs.subtitleOverlayEnabled) subtitleOverlay.visibility = View.GONE
                if (voiceChanged) coordinator.applyVoiceSelection()
                Toast.makeText(this, "সেটিংস সংরক্ষণ হয়েছে", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("বন্ধ", null)
            .create()

        fun addActionBtn(label: String, bgColor: Int? = null, onClick: () -> Unit) {
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                if (bgColor != null) {
                    setBackgroundColor(bgColor)
                    setTextColor(Color.WHITE)
                }
                setOnClickListener {
                    dialog.dismiss()
                    onClick()
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 10
            }
            box.addView(b, lp)
        }

        addActionBtn("🔄 সাবটাইটেল আবার খুঁজুন (Reload)", Color.parseColor("#2E7D32")) {
            manualSrtLoadedForVideo = ""
            coordinator.clearForNewVideo(currentVideoId)
            webView.evaluateJavascript("window.__btvForceReloadSubs && window.__btvForceReloadSubs();", null)
            Toast.makeText(this, "সাবটাইটেল নতুন করে খোঁজা হচ্ছে...", Toast.LENGTH_SHORT).show()
        }
        addActionBtn("📂 নিজের .srt / .vtt সাবটাইটেল লোড করুন") { openSrtPicker() }
        addActionBtn("⭐ চ্যানেল ও ভিডিও বুকমার্ক") { showBookmarksDialog() }
        addActionBtn("🗣 নিজস্ব উচ্চারণ তালিকা (Custom Words)") { showCustomWordsDialog() }
        addActionBtn("🎙 ফোনের Google TTS ভয়েস সেটিংস") { openSystemTtsSettings() }
        addActionBtn("🏠 ইউটিউব হোম পেজে ফিরুন") { webView.loadUrl(HOME_URL) }
        addActionBtn("↩ সাধারণভাবে বেরিয়ে যান (মিনিমাইজ)", Color.parseColor("#1976D2")) {
            moveTaskToBack(true)
        }
        addActionBtn("⏻ অ্যাপ সম্পূর্ণ বন্ধ করুন (Exit)", Color.parseColor("#C62828")) {
            exitAppCompletely()
        }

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
        if (isExiting) return
        webView.allowBackgroundPlayback = prefs.backgroundPlayEnabled
        if (prefs.backgroundPlayEnabled) {
            PlaybackKeepAliveService.start(this)
        } else {
            webView.onPause()
        }
    }

    override fun onResume() {
        super.onResume()
        if (isExiting) return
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
        showExitConfirmDialog()
    }

    override fun onDestroy() {
        PlaybackKeepAliveService.onExitRequested = null
        PlaybackKeepAliveService.stop(this)
        if (!isExiting) {
            coordinator.release()
            try { webView.destroy() } catch (_: Exception) {}
        }
        super.onDestroy()
    }
}
