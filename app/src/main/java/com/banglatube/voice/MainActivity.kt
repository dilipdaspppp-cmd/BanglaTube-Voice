package com.banglatube.voice

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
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
import android.text.Editable
import android.text.TextWatcher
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
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale
import kotlin.math.abs

class MainActivity : Activity(), AudioCoordinator.Listener {

    companion object {
        private const val REQ_PICK_SRT = 2001
        private const val REQ_NOTIF_PERM = 2002
        private const val HOME_URL = "https://m.youtube.com"
        private const val NOTICE_DURATION_MS = 6000L
    }

    private lateinit var prefs: PrefsStore
    private lateinit var coordinator: AudioCoordinator
    private lateinit var translator: GeminiTranslator

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: BackgroundWebView
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var subtitleOverlay: TextView
    private lateinit var noticeBanner: TextView
    private lateinit var floatingPill: LinearLayout
    private lateinit var statusDot: View
    private lateinit var pillToggleText: TextView
    private lateinit var pillSettingsBtn: TextView

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var backCallbackObj: Any? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var hideNoticeRunnable: Runnable? = null
    private var secondToastRunnable: Runnable? = null
    private var activeToast: Toast? = null
    private var noticeSeq = 0
    private var openDialogCount = 0

    @Volatile private var currentVideoId: String = ""
    @Volatile private var currentPageTitle: String = "YouTube"
    @Volatile private var currentPageUrl: String = HOME_URL
    @Volatile private var lastLoadedSig: String = ""
    @Volatile private var geminiEnabledForCurrentVideo: Boolean = false
    @Volatile private var colabEnabledForCurrentVideo: Boolean = false
    @Volatile private var currentRawCues: List<Cue> = emptyList()
    private var manualSrtLoadedForVideo: String = ""
    private var isExiting: Boolean = false

    private val urlExtractRe = Regex("https?://[^\\s]+")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = PrefsStore(this)
        coordinator = AudioCoordinator(this, prefs, this)
        translator = GeminiTranslator(this, prefs)
        PlaybackKeepAliveService.onExitRequested = { exitAppCompletely() }

        rootContainer = findViewById(R.id.rootContainer)
        webView = findViewById(R.id.webView)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)
        subtitleOverlay = findViewById(R.id.subtitleOverlay)
        noticeBanner = findViewById(R.id.noticeBanner)
        floatingPill = findViewById(R.id.floatingPill)
        statusDot = findViewById(R.id.statusDot)
        pillToggleText = findViewById(R.id.pillToggleText)
        pillSettingsBtn = findViewById(R.id.pillSettingsBtn)

        setupNoticeBanner()
        setupWebView()
        setupFloatingPill()
        registerSystemBackHandler()
        updatePillUi()
        requestNotifPermissionIfNeeded()

        val sharedUrl = extractSharedUrl(intent)
        webView.loadUrl(sharedUrl ?: HOME_URL)
    }

    private fun setupNoticeBanner() {
        val gd = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 14f * resources.displayMetrics.density
            setColor(Color.parseColor("#EE1E1E1E"))
            setStroke((1f * resources.displayMetrics.density).toInt().coerceAtLeast(1), Color.parseColor("#77FFFFFF"))
        }
        noticeBanner.background = gd
        noticeBanner.setOnClickListener {
            hideNoticeRunnable?.let { mainHandler.removeCallbacks(it) }
            noticeBanner.visibility = View.GONE
        }
    }

    private fun showNotice(message: String, durationMs: Long = NOTICE_DURATION_MS) {
        if (isExiting || message.isBlank()) return
        runOnUiThread {
            if (isExiting) return@runOnUiThread
            noticeSeq++
            val mySeq = noticeSeq

            hideNoticeRunnable?.let { mainHandler.removeCallbacks(it) }
            secondToastRunnable?.let { mainHandler.removeCallbacks(it) }

            noticeBanner.text = message
            noticeBanner.visibility = View.VISIBLE
            noticeBanner.bringToFront()

            val hideR = Runnable {
                if (mySeq == noticeSeq) {
                    noticeBanner.visibility = View.GONE
                }
            }
            hideNoticeRunnable = hideR
            mainHandler.postDelayed(hideR, durationMs)

            if (openDialogCount > 0) {
                try { activeToast?.cancel() } catch (_: Exception) {}
                val t1 = Toast.makeText(this, message, Toast.LENGTH_LONG)
                activeToast = t1
                t1.show()
                if (durationMs >= 5000L) {
                    val r2 = Runnable {
                        if (!isExiting && mySeq == noticeSeq && openDialogCount > 0) {
                            try { activeToast?.cancel() } catch (_: Exception) {}
                            val t2 = Toast.makeText(this, message, Toast.LENGTH_SHORT)
                            activeToast = t2
                            t2.show()
                        }
                    }
                    secondToastRunnable = r2
                    mainHandler.postDelayed(r2, 3200L)
                }
            }
        }
    }

    private fun showTrackedDialog(dialog: AlertDialog, extraOnDismiss: (() -> Unit)? = null) {
        openDialogCount++
        dialog.setOnDismissListener {
            openDialogCount = (openDialogCount - 1).coerceAtLeast(0)
            extraOnDismiss?.invoke()
        }
        dialog.show()
    }

    private fun registerSystemBackHandler() {
        if (Build.VERSION.SDK_INT >= 33) {
            val cb = OnBackInvokedCallback {
                handleBackNavigation()
            }
            backCallbackObj = cb
            try {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    cb
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun isHomePageUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return true
        return try {
            val uri = Uri.parse(url)
            val host = (uri.host ?: "").lowercase(Locale.ROOT)
            if (!host.contains("youtube.com")) return false
            val path = uri.path ?: ""
            val hasVid = !uri.getQueryParameter("v").isNullOrBlank()
            !hasVid && (path.isEmpty() || path == "/")
        } catch (_: Exception) {
            false
        }
    }

    private fun handleBackNavigation() {
        if (customView != null) {
            webView.webChromeClient?.onHideCustomView()
            return
        }
        val curUrl = webView.url ?: currentPageUrl
        if (isHomePageUrl(curUrl)) {
            showExitConfirmDialog()
            return
        }
        if (webView.canGoBack()) {
            val beforeUrl = curUrl
            webView.goBack()
            mainHandler.postDelayed({
                if (!isExiting && (webView.url ?: currentPageUrl) == beforeUrl) {
                    webView.loadUrl(HOME_URL)
                }
            }, 450)
        } else {
            webView.loadUrl(HOME_URL)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val sharedUrl = extractSharedUrl(intent)
        if (!sharedUrl.isNullOrBlank()) {
            webView.loadUrl(sharedUrl)
            showNotice("শেয়ার করা ইউটিউব ভিডিও খোলা হচ্ছে...")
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
                noticeBanner.bringToFront()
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

        val openDropdown = View.OnClickListener {
            if (!dragging) {
                showPillDropdown()
            }
        }
        pillToggleText.setOnClickListener(openDropdown)
        statusDot.setOnClickListener(openDropdown)

        pillSettingsBtn.setOnClickListener {
            if (!dragging) {
                showControlDialog()
            }
        }
    }

    private fun triggerSubtitleReload() {
        manualSrtLoadedForVideo = ""
        lastLoadedSig = ""
        currentRawCues = emptyList()
        translator.resetForVideo(currentVideoId)
        coordinator.clearForNewVideo(currentVideoId, preserveTime = true)
        webView.evaluateJavascript("window.__btvForceReloadSubs && window.__btvForceReloadSubs();", null)
        showNotice("সাবটাইটেল নতুন করে খোঁজা হচ্ছে...")
    }

    private fun showPillDropdown() {
        val popup = PopupMenu(this, floatingPill)
        val menu = popup.menu

        val readerLabel = if (prefs.readerEnabled) {
            "✅ বাংলা চালু  (বন্ধ করুন)"
        } else {
            "⬜ বাংলা বন্ধ  (চালু করুন)"
        }
        val geminiLabel = if (geminiEnabledForCurrentVideo) {
            "🤖 Gemini অনুবাদ: চালু  (বন্ধ করুন)"
        } else {
            "⬜ Gemini অনুবাদ: বন্ধ  (চালু করুন)"
        }
        val colabLabel = if (colabEnabledForCurrentVideo) {
            "🚀 Colab অনুবাদ: চালু  (বন্ধ করুন)"
        } else {
            "⬜ Colab অনুবাদ: বন্ধ  (চালু করুন)"
        }
        val linkLabel = if (prefs.colabGradioUrl.isNotBlank()) {
            "🔗 Gradio লিংক বদলান (সেভ আছে)"
        } else {
            "🔗 Gradio লিংক দিন"
        }

        menu.add(0, 1, 0, readerLabel)
        menu.add(0, 2, 1, geminiLabel)
        menu.add(0, 3, 2, colabLabel)
        menu.add(0, 4, 3, linkLabel)
        menu.add(0, 5, 4, "🔄 সাবটাইটেল রিলোড করুন")

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    val next = !prefs.readerEnabled
                    prefs.readerEnabled = next
                    if (!next) {
                        geminiEnabledForCurrentVideo = false
                        colabEnabledForCurrentVideo = false
                        translator.pauseTranslation()
                    }
                    syncReaderFlagToJs()
                    updatePillUi()
                    coordinator.onReaderToggled(next)
                    showNotice(
                        if (next) "বাংলা ভয়েস চালু হয়েছে" else "বাংলা ভয়েস ও অনুবাদ বন্ধ করা হয়েছে"
                    )
                    true
                }
                2 -> {
                    toggleGeminiForCurrentVideo()
                    true
                }
                3 -> {
                    toggleColabForCurrentVideo()
                    true
                }
                4 -> {
                    showColabLinkDialog(autoEnableAfterSave = false)
                    true
                }
                5 -> {
                    triggerSubtitleReload()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun syncReaderFlagToJs() {
        val rFlag = if (prefs.readerEnabled) "true" else "false"
        webView.evaluateJavascript("window.__btvReaderOn = $rFlag;", null)
    }

    private fun toggleGeminiForCurrentVideo() {
        val next = !geminiEnabledForCurrentVideo
        if (next) {
            if (prefs.getGeminiKeys().isEmpty()) {
                showNotice("আগে Gemini API Key বসান")
                showGeminiKeysDialog()
                return
            }
            val vid = currentVideoId
            if (vid.isBlank()) {
                showNotice("আগে একটি ইউটিউব ভিডিও খুলুন")
                return
            }
            translator.pauseTranslation()
            colabEnabledForCurrentVideo = false
            geminiEnabledForCurrentVideo = true
            if (!prefs.readerEnabled) {
                prefs.readerEnabled = true
                syncReaderFlagToJs()
                coordinator.onReaderToggled(true)
            }
            updatePillUi()

            translator.resetKeyCooldowns()
            val raw = currentRawCues
            if (raw.isNotEmpty()) {
                val curSec = coordinator.getLatestVideoTime()
                val startIdx = raw.indexOfFirst { it.slotEnd > curSec }.let { if (it < 0) 0 else it }
                requestOnDemandTranslation(vid, startIdx)
                showNotice("Gemini (${prefs.geminiModel}) চালু — বর্তমান অংশ অনুবাদ হচ্ছে...")
            } else {
                lastLoadedSig = ""
                webView.evaluateJavascript("window.__btvForceReloadSubs && window.__btvForceReloadSubs();", null)
                showNotice("Gemini অনুবাদ চালু — সাবটাইটেল খোঁজা হচ্ছে...")
            }
        } else {
            geminiEnabledForCurrentVideo = false
            translator.pauseTranslation()
            updatePillUi()
            showNotice("Gemini অনুবাদ বন্ধ (নতুন API খরচ হবে না)")
        }
    }

    private fun enableColabNow() {
        val vid = currentVideoId
        if (vid.isBlank()) {
            showNotice("লিংক সেভ হয়েছে — এবার যেকোনো ভিডিও খুলে ড্রপডাউন থেকে Colab চালু করুন")
            return
        }
        translator.pauseTranslation()
        geminiEnabledForCurrentVideo = false
        colabEnabledForCurrentVideo = true
        if (!prefs.readerEnabled) {
            prefs.readerEnabled = true
            syncReaderFlagToJs()
            coordinator.onReaderToggled(true)
        }
        updatePillUi()

        translator.resetKeyCooldowns()
        val raw = currentRawCues
        if (raw.isNotEmpty()) {
            val curSec = coordinator.getLatestVideoTime()
            val startIdx = raw.indexOfFirst { it.slotEnd > curSec }.let { if (it < 0) 0 else it }
            requestOnDemandTranslation(vid, startIdx)
            showNotice("Colab (Gradio) চালু — বর্তমান অংশ অনুবাদ হচ্ছে...")
        } else {
            lastLoadedSig = ""
            webView.evaluateJavascript("window.__btvForceReloadSubs && window.__btvForceReloadSubs();", null)
            showNotice("Colab অনুবাদ চালু — সাবটাইটেল খোঁজা হচ্ছে...")
        }
    }

    private fun toggleColabForCurrentVideo() {
        val next = !colabEnabledForCurrentVideo
        if (next) {
            if (prefs.colabGradioUrl.isBlank()) {
                showColabLinkDialog(autoEnableAfterSave = true)
                return
            }
            enableColabNow()
        } else {
            colabEnabledForCurrentVideo = false
            translator.pauseTranslation()
            updatePillUi()
            showNotice("Colab অনুবাদ বন্ধ করা হয়েছে")
        }
    }

    private fun showColabLinkDialog(autoEnableAfterSave: Boolean) {
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 20, 36, 20)
        }
        scroll.addView(box)

        var dialogOpen = true

        box.addView(TextView(this).apply {
            text = "Google Colab থেকে পাওয়া Gradio লিংকটি এখানে পেস্ট করুন (যেমন: https://xxxx.gradio.live)। লিংকটি সেভ হয়ে থাকবে — Colab বন্ধ থাকলে ড্রপডাউন থেকেই আবার Gemini চালু করতে পারবেন।"
            textSize = 12.5f
            setTextColor(Color.parseColor("#BDBDBD"))
            setPadding(0, 0, 0, 12)
        })

        val etUrl = EditText(this).apply {
            hint = "https://xxxx.gradio.live"
            setText(prefs.colabGradioUrl)
            setSingleLine(true)
        }
        box.addView(etUrl)

        val statusTv = TextView(this).apply {
            text = if (prefs.colabGradioUrl.isNotBlank()) {
                "বর্তমান সেভ করা লিংক: ${prefs.colabGradioUrl}"
            } else {
                "কোনো Gradio লিংক সেভ করা নেই।"
            }
            textSize = 12.5f
            setTextColor(Color.parseColor("#FFD54F"))
            setPadding(12, 12, 12, 12)
            setBackgroundColor(Color.parseColor("#262626"))
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 12, 0, 0)
        }

        val pasteBtn = Button(this).apply {
            text = "📋 পেস্ট করুন"
            isAllCaps = false
            setBackgroundColor(Color.parseColor("#37474F"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 6
            }
            setOnClickListener {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val clipData = cm?.primaryClip
                    val clip = if (clipData != null && clipData.itemCount > 0) {
                        clipData.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()?.trim() ?: ""
                    } else {
                        ""
                    }
                    if (clip.isNotBlank()) {
                        val foundUrl = urlExtractRe.find(clip)?.value ?: clip
                        etUrl.setText(foundUrl)
                        etUrl.setSelection(foundUrl.length)
                        statusTv.setTextColor(Color.parseColor("#81C784"))
                        statusTv.text = "পেস্ট করা হয়েছে — এখন '🧪 চেক করুন' বা 'সেভ ও চালু করুন' চাপুন।"
                    } else {
                        showNotice("ক্লিপবোর্ডে কোনো লিংক কপি করা নেই")
                    }
                } catch (_: Exception) {
                    showNotice("পেস্ট করা যায়নি — বক্সে চেপে ধরে পেস্ট করুন")
                }
            }
        }

        val testBtn = Button(this).apply {
            text = "🧪 চেক করুন"
            isAllCaps = false
            setBackgroundColor(Color.parseColor("#1565C0"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = 6
            }
            setOnClickListener {
                val raw = etUrl.text.toString().trim()
                val norm = translator.normalizeColabUrl(raw)
                if (norm.isEmpty()) {
                    statusTv.setTextColor(Color.parseColor("#FF8A65"))
                    statusTv.text = "⚠ আগে Gradio লিংক পেস্ট করুন"
                    return@setOnClickListener
                }
                etUrl.setText(norm)
                statusTv.setTextColor(Color.parseColor("#FFD54F"))
                statusTv.text = "⏳ Colab মডেলের সাথে কানেক্ট ও টেস্ট করা হচ্ছে..."
                translator.testColabGradioUrl(norm) { ok, report ->
                    mainHandler.post {
                        if (!dialogOpen) return@post
                        statusTv.setTextColor(
                            if (ok) Color.parseColor("#81C784") else Color.parseColor("#FF8A65")
                        )
                        statusTv.text = report
                    }
                }
            }
        }

        btnRow.addView(pasteBtn)
        btnRow.addView(testBtn)
        box.addView(btnRow)

        val stLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 12 }
        box.addView(statusTv, stLp)

        val saveBtnLabel = if (autoEnableAfterSave || currentVideoId.isNotBlank()) {
            "সেভ ও চালু করুন"
        } else {
            "সেভ করুন"
        }

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("🔗 Colab Gradio লিংক")
            .setView(scroll)
            .setPositiveButton(saveBtnLabel) { _, _ ->
                val norm = translator.normalizeColabUrl(etUrl.text.toString())
                if (norm.isEmpty()) {
                    showNotice("কোনো বৈধ লিংক দেওয়া হয়নি")
                    return@setPositiveButton
                }
                prefs.colabGradioUrl = norm
                translator.clearGradioEndpointCache()
                if (currentVideoId.isNotBlank() || autoEnableAfterSave) {
                    enableColabNow()
                } else {
                    showNotice("Gradio লিংক সেভ হয়েছে — ভিডিও খুলে ড্রপডাউন থেকে Colab চালু করুন")
                }
            }
            .setNeutralButton("লিংক মুছুন") { _, _ ->
                prefs.colabGradioUrl = ""
                translator.clearGradioEndpointCache()
                if (colabEnabledForCurrentVideo) {
                    colabEnabledForCurrentVideo = false
                    translator.pauseTranslation()
                    updatePillUi()
                }
                showNotice("সেভ করা Gradio লিংক মুছে ফেলা হয়েছে")
            }
            .setNegativeButton("বন্ধ", null)
            .create()

        showTrackedDialog(dialog) {
            dialogOpen = false
            translator.cancelChecks()
        }
    }

    private fun updatePillUi() {
        pillToggleText.text = when {
            !prefs.readerEnabled -> "বাংলা বন্ধ ▾"
            colabEnabledForCurrentVideo -> "বাংলা+Colab ▾"
            geminiEnabledForCurrentVideo -> "বাংলা+AI ▾"
            else -> "বাংলা চালু ▾"
        }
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
        val readerFlag = if (prefs.readerEnabled) "true" else "false"
        val ccSizePx = prefs.ytCcFontSize
        val js = "(function(){\n" +
            "  window.__btvBgPlay = " + bgFlag + ";\n" +
            "  window.__btvReaderOn = " + readerFlag + ";\n" +
            "  window.__btvCcSize = " + ccSizePx + ";\n" +
            "  if (window.__btvSetCcSize) { window.__btvSetCcSize(" + ccSizePx + "); }\n" +
            "  if (window.__btvInstalled) { return; }\n" +
            "  window.__btvInstalled = true;\n" +
            "  window.__btvLastVid = '';\n" +
            "  window.__btvLoadedVid = '';\n" +
            "  window.__btvSentSig = '';\n" +
            "  window.__btvWasAd = false;\n" +
            "  window.__btvDesiredVol = 1.0;\n" +
            "  window.__btvDesiredRate = 1.0;\n" +
            "  window.__btvVolAnim = null;\n" +
            "  window.__btvTracksByVid = {};\n" +
            "  window.__btvRawCache = {};\n" +
            "  function getMainVideo(){\n" +
            "    var v = document.querySelector('#movie_player video, video.html5-main-video');\n" +
            "    if (v) return v;\n" +
            "    var all = document.querySelectorAll('video');\n" +
            "    for (var i = 0; i < all.length; i++) {\n" +
            "      if (all[i] && all[i].duration && all[i].duration > 0) return all[i];\n" +
            "    }\n" +
            "    return all.length ? all[0] : null;\n" +
            "  }\n" +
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
            "  function detectFmt(text){\n" +
            "    if (!text || text.length < 20) return '';\n" +
            "    var t = text.trim();\n" +
            "    if (t.indexOf('<html') === 0 || t.indexOf('<!DOCTYPE') === 0) return '';\n" +
            "    if (t.charAt(0) === '{' && t.indexOf('\"segs\"') !== -1) return 'json3';\n" +
            "    if (t.indexOf('WEBVTT') === 0 && t.indexOf('-->') !== -1) return 'vtt';\n" +
            "    if (t.indexOf('<text') !== -1 || t.indexOf('<p') !== -1) return 'xml';\n" +
            "    return '';\n" +
            "  }\n" +
            "  function acceptCaptured(vid, text, label){\n" +
            "    if (!vid || getVid() !== vid || isAdPlaying()) return false;\n" +
            "    var fmt = detectFmt(text);\n" +
            "    if (!fmt) return false;\n" +
            "    var sig = vid + '|' + fmt + '|' + text.length + '|' + text.slice(0, 80) + '|' + text.slice(-80);\n" +
            "    if (window.__btvSentSig === sig && window.__btvLoadedVid === vid) return true;\n" +
            "    window.__btvSentSig = sig;\n" +
            "    window.__btvRawCache[vid] = { fmt: fmt, text: text, label: label || 'প্লেয়ার' };\n" +
            "    window.__btvLoadedVid = vid;\n" +
            "    AndroidBridge.onSubtitlesLoaded(vid, fmt, text, label || 'প্লেয়ার');\n" +
            "    return true;\n" +
            "  }\n" +
            "  function extractTracksFromObj(pr){\n" +
            "    try { return pr && pr.captions && pr.captions.playerCaptionsTracklistRenderer && pr.captions.playerCaptionsTracklistRenderer.captionTracks || null; } catch(e){ return null; }\n" +
            "  }\n" +
            "  function pickCleanTrack(tracks, vid){\n" +
            "    if (!tracks || !tracks.length) return null;\n" +
            "    var valid = tracks.filter(function(t){ return t && t.baseUrl && urlMatchesVid(t.baseUrl, vid); });\n" +
            "    if (!valid.length) return null;\n" +
            "    var bn = valid.find(function(t){ return (t.languageCode||'').indexOf('bn') === 0; });\n" +
            "    if (bn) return { url: bn.baseUrl, label: 'বাংলা' };\n" +
            "    var en = valid.find(function(t){ return (t.languageCode||'').indexOf('en') === 0 && t.kind !== 'asr'; });\n" +
            "    if (en) return { url: en.baseUrl, label: 'ইংরেজি' };\n" +
            "    var enAsr = valid.find(function(t){ return (t.languageCode||'').indexOf('en') === 0; });\n" +
            "    if (enAsr) return { url: enAsr.baseUrl, label: 'ইংরেজি অটো' };\n" +
            "    return { url: valid[0].baseUrl, label: valid[0].languageCode || 'মূল ভাষা' };\n" +
            "  }\n" +
            "  var origFetch = window.fetch;\n" +
            "  window.fetch = function(input, init){\n" +
            "    var urlStr = (typeof input === 'string') ? input : (input && input.url ? input.url : '');\n" +
            "    var resPromise = origFetch.apply(this, arguments);\n" +
            "    try {\n" +
            "      if (urlStr && urlStr.indexOf('/api/timedtext') !== -1 && urlStr.indexOf('__btv=1') === -1) {\n" +
            "        var vidNow = getVid();\n" +
            "        if (vidNow && !isAdPlaying() && urlMatchesVid(urlStr, vidNow)) {\n" +
            "          resPromise.then(function(resp){\n" +
            "            if (resp && resp.ok) {\n" +
            "              resp.clone().text().then(function(txt){\n" +
            "                acceptCaptured(vidNow, txt, 'প্লেয়ার');\n" +
            "              }).catch(function(){});\n" +
            "            }\n" +
            "          }).catch(function(){});\n" +
            "        }\n" +
            "      } else if (urlStr && urlStr.indexOf('/youtubei/v1/player') !== -1) {\n" +
            "        resPromise.then(function(resp){\n" +
            "          try {\n" +
            "            resp.clone().json().then(function(data){\n" +
            "              var pVid = data && data.videoDetails && data.videoDetails.videoId;\n" +
            "              var tr = extractTracksFromObj(data);\n" +
            "              if (pVid && tr && tr.length) { window.__btvTracksByVid[pVid] = tr; }\n" +
            "            }).catch(function(){});\n" +
            "          } catch(e){}\n" +
            "        }).catch(function(){});\n" +
            "      }\n" +
            "    } catch(e){}\n" +
            "    return resPromise;\n" +
            "  };\n" +
            "  var origOpen = XMLHttpRequest.prototype.open;\n" +
            "  XMLHttpRequest.prototype.open = function(method, url){\n" +
            "    this.__btvUrl = (typeof url === 'string') ? url : '';\n" +
            "    return origOpen.apply(this, arguments);\n" +
            "  };\n" +
            "  var origSend = XMLHttpRequest.prototype.send;\n" +
            "  XMLHttpRequest.prototype.send = function(){\n" +
            "    var xhr = this;\n" +
            "    if (xhr.__btvUrl && xhr.__btvUrl.indexOf('/api/timedtext') !== -1 && xhr.__btvUrl.indexOf('__btv=1') === -1) {\n" +
            "      xhr.addEventListener('load', function(){\n" +
            "        try {\n" +
            "          var vidNow = getVid();\n" +
            "          if (vidNow && !isAdPlaying() && urlMatchesVid(xhr.__btvUrl, vidNow)) {\n" +
            "            if (!xhr.responseType || xhr.responseType === 'text') {\n" +
            "              acceptCaptured(vidNow, xhr.responseText, 'প্লেয়ার');\n" +
            "            }\n" +
            "          }\n" +
            "        } catch(e){}\n" +
            "      });\n" +
            "    } else if (xhr.__btvUrl && xhr.__btvUrl.indexOf('/youtubei/v1/player') !== -1) {\n" +
            "      xhr.addEventListener('load', function(){\n" +
            "        try {\n" +
            "          var data = JSON.parse(xhr.responseText);\n" +
            "          var pVid = data && data.videoDetails && data.videoDetails.videoId;\n" +
            "          var tr = extractTracksFromObj(data);\n" +
            "          if (pVid && tr && tr.length) { window.__btvTracksByVid[pVid] = tr; }\n" +
            "        } catch(e){}\n" +
            "      });\n" +
            "    }\n" +
            "    return origSend.apply(this, arguments);\n" +
            "  };\n" +
            "  function clickCcOnce(forceToggle){\n" +
            "    try {\n" +
            "      if (isAdPlaying()) return false;\n" +
            "      var ccBtn = document.querySelector('button.ytm-closed-captioning-button, .ytp-subtitles-button, button[aria-label*=\"Caption\"], button[aria-label*=\"Subtitle\"], button[aria-label*=\"সাবটাইটেল\"]');\n" +
            "      if (!ccBtn) return false;\n" +
            "      var pressed = ccBtn.getAttribute('aria-pressed') === 'true';\n" +
            "      if (pressed && forceToggle) {\n" +
            "        ccBtn.click();\n" +
            "        setTimeout(function(){ try { if (!isAdPlaying()) ccBtn.click(); } catch(e){} }, 350);\n" +
            "        return true;\n" +
            "      } else if (!pressed) {\n" +
            "        ccBtn.click();\n" +
            "        return true;\n" +
            "      }\n" +
            "      return false;\n" +
            "    } catch(e){ return false; }\n" +
            "  }\n" +
            "  function singleFallbackFetch(vid){\n" +
            "    if (!vid || getVid() !== vid || isAdPlaying() || window.__btvLoadedVid === vid) return;\n" +
            "    var tracks = window.__btvTracksByVid[vid] || null;\n" +
            "    if (!tracks) {\n" +
            "      try {\n" +
            "        var mp = document.getElementById('movie_player');\n" +
            "        if (mp && typeof mp.getPlayerResponse === 'function') {\n" +
            "          var mpr = mp.getPlayerResponse();\n" +
            "          if (mpr && mpr.videoDetails && mpr.videoDetails.videoId === vid) tracks = extractTracksFromObj(mpr);\n" +
            "        }\n" +
            "      } catch(e){}\n" +
            "    }\n" +
            "    if (!tracks) {\n" +
            "      try {\n" +
            "        var pr = window.ytInitialPlayerResponse;\n" +
            "        if (pr && pr.videoDetails && pr.videoDetails.videoId === vid) tracks = extractTracksFromObj(pr);\n" +
            "      } catch(e){}\n" +
            "    }\n" +
            "    var best = pickCleanTrack(tracks, vid);\n" +
            "    if (!best || !best.url) return;\n" +
            "    var sep = best.url.indexOf('?') === -1 ? '?' : '&';\n" +
            "    origFetch.call(window, best.url + sep + '__btv=1', { credentials: 'include' })\n" +
            "      .then(function(r){ return r.ok ? r.text() : ''; })\n" +
            "      .then(function(txt){ acceptCaptured(vid, txt, best.label); })\n" +
            "      .catch(function(){});\n" +
            "  }\n" +
            "  function scheduleQuietCapture(vid){\n" +
            "    setTimeout(function(){\n" +
            "      if (window.__btvReaderOn && getVid() === vid && !isAdPlaying() && window.__btvLoadedVid !== vid) {\n" +
            "        singleFallbackFetch(vid);\n" +
            "      }\n" +
            "    }, 1800);\n" +
            "  }\n" +
            "  window.__btvForceReloadSubs = function(){\n" +
            "    var vid = getVid();\n" +
            "    if (!vid) { AndroidBridge.onReloadNotice('আগে একটি ইউটিউব ভিডিও খুলুন'); return; }\n" +
            "    if (isAdPlaying()) { AndroidBridge.onReloadNotice('বিজ্ঞাপন চলছে — অ্যাড শেষ বা স্কিপ করে আবার ট্যাপ করুন'); return; }\n" +
            "    window.__btvSentSig = '';\n" +
            "    var cached = window.__btvRawCache[vid];\n" +
            "    if (cached && cached.text) {\n" +
            "      window.__btvLoadedVid = vid;\n" +
            "      AndroidBridge.onSubtitlesLoaded(vid, cached.fmt, cached.text, cached.label);\n" +
            "      return;\n" +
            "    }\n" +
            "    window.__btvLoadedVid = '';\n" +
            "    clickCcOnce(true);\n" +
            "    setTimeout(function(){\n" +
            "      if (getVid() === vid && window.__btvLoadedVid !== vid) { singleFallbackFetch(vid); }\n" +
            "    }, 1500);\n" +
            "    setTimeout(function(){\n" +
            "      if (getVid() === vid && window.__btvLoadedVid !== vid) {\n" +
            "        AndroidBridge.onReloadNotice('সাবটাইটেল পাওয়া যায়নি — ভিডিওর CC বাটন অন করে মূল ভাষা (যেমন English) দিন');\n" +
            "      }\n" +
            "    }, 3500);\n" +
            "  };\n" +
            "  function applyVolNow(v){\n" +
            "    var vidEl = getMainVideo();\n" +
            "    if (vidEl) { try { var cv = Math.max(0, Math.min(1, v)); vidEl.volume = cv; vidEl.muted = (cv <= 0.001); } catch(e){} }\n" +
            "  }\n" +
            "  window.__btvSetVolume = function(target){\n" +
            "    target = Math.max(0, Math.min(1, target));\n" +
            "    if (window.__btvVolAnim) { clearInterval(window.__btvVolAnim); window.__btvVolAnim = null; }\n" +
            "    var vidEl = getMainVideo();\n" +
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
            "    var vidEl = getMainVideo();\n" +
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
            "      window.__btvSentSig = '';\n" +
            "      window.__btvWasAd = isAd;\n" +
            "      if (window.__btvVolAnim) { clearInterval(window.__btvVolAnim); window.__btvVolAnim = null; }\n" +
            "      window.__btvDesiredVol = 1.0;\n" +
            "      window.__btvDesiredRate = 1.0;\n" +
            "      applyVolNow(1.0);\n" +
            "      AndroidBridge.onVideoChanged(vid, document.title || 'YouTube', location.href);\n" +
            "      if (vid && !isAd) { scheduleQuietCapture(vid); }\n" +
            "    } else if (window.__btvWasAd && !isAd && vid) {\n" +
            "      window.__btvWasAd = false;\n" +
            "      if (window.__btvLoadedVid !== vid) { scheduleQuietCapture(vid); }\n" +
            "    } else {\n" +
            "      window.__btvWasAd = isAd;\n" +
            "    }\n" +
            "    var vidEl = getMainVideo();\n" +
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

    private fun requestOnDemandTranslation(videoId: String, aroundCueIndex: Int) {
        val useColab = colabEnabledForCurrentVideo
        val useGemini = geminiEnabledForCurrentVideo
        if ((!useColab && !useGemini) || !prefs.readerEnabled) return
        if (videoId.isBlank() || videoId != currentVideoId) return
        val raw = currentRawCues
        if (raw.isEmpty()) return

        translator.requestWindowTranslation(
            videoId = videoId,
            cues = raw,
            startCueIndex = aroundCueIndex,
            customWords = prefs.getCustomWords(),
            useColab = useColab,
            callback = object : GeminiTranslator.Callback {
                override fun onBatchTranslated(vid: String, updates: Map<Int, Pair<String, String>>) {
                    if (vid == currentVideoId) {
                        val snap = currentRawCues
                        if (snap.isNotEmpty()) {
                            val copy = snap.toMutableList()
                            for ((idx, pair) in updates) {
                                if (idx in copy.indices) {
                                    val old = copy[idx]
                                    copy[idx] = Cue(old.start, old.end, old.displayText, pair.second, old.slotEnd, readyToSpeak = true)
                                }
                            }
                            currentRawCues = copy
                        }
                        coordinator.updateTranslatedBatch(vid, updates)
                    }
                }

                override fun onStatusNotice(message: String) {
                    showNotice(message)
                }
            }
        )
    }

    override fun onNeedTranslation(videoId: String, aroundCueIndex: Int) {
        requestOnDemandTranslation(videoId, aroundCueIndex)
    }

    private fun handleNonBanglaCues(videoId: String, rawCues: List<Cue>, customWords: Map<String, String>) {
        val cachedMap = translator.loadCachedTranslations(videoId)
        val rawTracker = mutableListOf<Cue>()
        val coordCues = mutableListOf<Cue>()
        var cachedHits = 0

        for (c in rawCues) {
            val savedBn = cachedMap[c.displayText]
            if (!savedBn.isNullOrBlank()) {
                cachedHits++
                val spoken = BanglaNormalizer.normalize(savedBn, customWords).ifBlank { savedBn }
                rawTracker.add(Cue(c.start, c.end, c.displayText, spoken, c.slotEnd, readyToSpeak = true))
                coordCues.add(Cue(c.start, c.end, savedBn, spoken, c.slotEnd, readyToSpeak = true))
            } else {
                rawTracker.add(Cue(c.start, c.end, c.displayText, c.spokenText, c.slotEnd, readyToSpeak = false))
                coordCues.add(Cue(c.start, c.end, c.displayText, c.spokenText, c.slotEnd, readyToSpeak = false))
            }
        }

        currentRawCues = rawTracker
        translator.resetForVideo(videoId)
        coordinator.loadCues(videoId, coordCues)

        if (cachedHits == rawCues.size && rawCues.isNotEmpty()) {
            geminiEnabledForCurrentVideo = false
            colabEnabledForCurrentVideo = false
            runOnUiThread { updatePillUi() }
            if (prefs.readerEnabled) {
                showNotice("সেভ করা বাংলা অনুবাদ প্রস্তুত (০ API খরচ): ${rawCues.size}টি বাক্য")
            }
            return
        }

        if (!geminiEnabledForCurrentVideo && !colabEnabledForCurrentVideo) {
            if (prefs.readerEnabled) {
                if (cachedHits > 0) {
                    showNotice("আগে সেভ করা $cachedHits/${rawCues.size}টি বাক্য চলছে — বাকিটা অনুবাদ করতে Gemini বা Colab অন করুন")
                } else {
                    showNotice("সাবটাইটেল প্রস্তুত (${rawCues.size} বাক্য) — বাংলা অনুবাদ চাইলে বাটন থেকে Gemini বা Colab অন করুন")
                }
            }
            return
        }

        if (colabEnabledForCurrentVideo) {
            if (prefs.colabGradioUrl.isBlank()) {
                showNotice("ড্রপডাউন থেকে আগে Colab Gradio লিংক দিন")
                return
            }
            val curSec = coordinator.getLatestVideoTime()
            val startIdx = rawTracker.indexOfFirst { it.slotEnd > curSec }.let { if (it < 0) 0 else it }
            showNotice("Colab (Gradio) দিয়ে বর্তমান অংশ অনুবাদ হচ্ছে...")
            requestOnDemandTranslation(videoId, startIdx)
            return
        }

        if (prefs.getGeminiKeys().isEmpty()) {
            showNotice("বাংলা অনুবাদের জন্য ⚙ সেটিংসে Gemini API Key বসান")
            return
        }

        val curSec = coordinator.getLatestVideoTime()
        val startIdx = rawTracker.indexOfFirst { it.slotEnd > curSec }.let { if (it < 0) 0 else it }
        showNotice("Gemini (${prefs.geminiModel}) দিয়ে বর্তমান অংশ অনুবাদ হচ্ছে...")
        requestOnDemandTranslation(videoId, startIdx)
    }

    inner class YouTubeBridge {
        @JavascriptInterface
        fun onVideoChanged(videoId: String, title: String, url: String) {
            currentVideoId = videoId
            currentPageTitle = title
            currentPageUrl = url
            manualSrtLoadedForVideo = ""
            lastLoadedSig = ""
            currentRawCues = emptyList()
            geminiEnabledForCurrentVideo = false
            colabEnabledForCurrentVideo = false
            translator.resetForVideo(videoId)
            coordinator.clearForNewVideo(videoId, preserveTime = false)
            runOnUiThread { updatePillUi() }
        }

        @JavascriptInterface
        fun onSubtitlesLoaded(videoId: String, format: String, payload: String, label: String) {
            if (videoId.isBlank() || videoId != currentVideoId) return
            if (manualSrtLoadedForVideo == videoId) return

            val sig = "$videoId|$format|${payload.length}|${payload.take(80)}|${payload.takeLast(80)}"
            if (sig == lastLoadedSig) return
            lastLoadedSig = sig

            val customWords = prefs.getCustomWords()
            val cues = when (format) {
                "json3" -> SubtitleEngine.parseJson3(payload, customWords)
                "vtt" -> SubtitleEngine.parseSrtOrVtt(payload, customWords)
                else -> SubtitleEngine.parseXmlTimedText(payload, customWords)
            }
            if (cues.isEmpty()) {
                lastLoadedSig = ""
                return
            }

            if (SubtitleEngine.isMostlyBangla(cues)) {
                currentRawCues = emptyList()
                geminiEnabledForCurrentVideo = false
                colabEnabledForCurrentVideo = false
                translator.resetForVideo(videoId)
                coordinator.loadCues(videoId, cues)
                runOnUiThread { updatePillUi() }
                showNotice("বাংলা সাবটাইটেল প্রস্তুত ($label · ০ API খরচ): ${cues.size}টি বাক্য")
            } else {
                handleNonBanglaCues(videoId, cues, customWords)
            }
        }

        @JavascriptInterface
        fun onReloadNotice(msg: String) {
            showNotice(msg)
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
        if (!ready) {
            showNotice(message)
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
                showNotice("ফোনের Settings > System > Text-to-speech খুলুন")
            }
        }
    }

    private fun exitAppCompletely() {
        if (isExiting) return
        isExiting = true
        PlaybackKeepAliveService.onExitRequested = null
        PlaybackKeepAliveService.stop(this)
        translator.shutdown()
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
        mainHandler.postDelayed({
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

        showTrackedDialog(dialog)
    }

    private fun showGeminiKeysDialog() {
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 20, 36, 20)
        }
        scroll.addView(box)

        val uiHandler = Handler(Looper.getMainLooper())
        var pendingManualCheck: Runnable? = null
        var suppressEditWatcher = false
        var ignoreSpinnerUntilMs = 0L
        var dialogOpen = true

        val (u1, u2, u3) = prefs.getTodayApiUsage()
        box.addView(TextView(this).apply {
            text = "আজকের API খরচ: Key1: $u1 · Key2: $u2 · Key3: $u3\nযেকোনো টেক্সট মডেল সিলেক্ট করলেই অ্যাপ নিজে থেকে চেক করে দেখাবে সেটি চালু আছে কি না।"
            textSize = 12.5f
            setTextColor(Color.parseColor("#BDBDBD"))
            setPadding(0, 0, 0, 10)
        })

        fun makeKeyInput(label: String, initial: String): EditText {
            box.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(Color.WHITE)
                setPadding(0, 8, 0, 4)
            })
            val et = EditText(this).apply {
                hint = "AIzaSy..."
                setText(initial)
                setSingleLine(true)
            }
            box.addView(et)
            return et
        }

        val et1 = makeKeyInput("Gemini API Key 1:", prefs.geminiKey1)
        val et2 = makeKeyInput("Gemini API Key 2 (ব্যাকআপ ১):", prefs.geminiKey2)
        val et3 = makeKeyInput("Gemini API Key 3 (ব্যাকআপ ২):", prefs.geminiKey3)

        fun persistKeysFromInputs() {
            prefs.geminiKey1 = et1.text.toString()
            prefs.geminiKey2 = et2.text.toString()
            prefs.geminiKey3 = et3.text.toString()
        }

        val modelList = prefs.getCachedModels()
        val modelAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            modelList
        )

        val liveStatusTv = TextView(this).apply {
            text = if (prefs.getGeminiKeys().isEmpty()) {
                "আগে API Key বসিয়ে তারপর মডেল সিলেক্ট করুন।"
            } else {
                "⏳ '${prefs.geminiModel}' চেক করা হচ্ছে..."
            }
            textSize = 12.5f
            setTextColor(Color.parseColor("#FFD54F"))
            setPadding(12, 12, 12, 12)
            setBackgroundColor(Color.parseColor("#262626"))
        }

        fun runAutoCheck(modelName: String) {
            pendingManualCheck?.let { uiHandler.removeCallbacks(it) }
            persistKeysFromInputs()
            val clean = modelName.trim()
            if (clean.isEmpty()) {
                liveStatusTv.setTextColor(Color.parseColor("#FF8A65"))
                liveStatusTv.text = "⚠ মডেলের নাম খালি রাখা যাবে না"
                return
            }
            if (prefs.getGeminiKeys().isEmpty()) {
                liveStatusTv.setTextColor(Color.parseColor("#FFD54F"))
                liveStatusTv.text = "⚠ চেক করতে আগে কমপক্ষে Key 1 বসান"
                return
            }
            liveStatusTv.setTextColor(Color.parseColor("#FFD54F"))
            liveStatusTv.text = "⏳ '$clean' অটো চেক করা হচ্ছে..."
            translator.checkModelLive(clean) { ok, report ->
                uiHandler.post {
                    if (!dialogOpen) return@post
                    liveStatusTv.setTextColor(
                        if (ok) Color.parseColor("#81C784") else Color.parseColor("#FF8A65")
                    )
                    liveStatusTv.text = report
                }
            }
        }

        val fetchModelsBtn = Button(this).apply {
            text = "🔍 গুগল থেকে চালু টেক্সট মডেল আনুন"
            isAllCaps = false
            setBackgroundColor(Color.parseColor("#1565C0"))
            setTextColor(Color.WHITE)
        }
        val fetchLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 16 }
        box.addView(fetchModelsBtn, fetchLp)

        box.addView(TextView(this).apply {
            text = "টেক্সট জেনারেটর মডেল সিলেক্ট করুন (সিলেক্ট করলেই অটো চেক হবে):"
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(0, 14, 0, 4)
        })

        val modelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val modelSpinner = Spinner(this).apply {
            adapter = modelAdapter
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val deleteModelBtn = Button(this).apply {
            text = "🗑 মুছুন"
            textSize = 12f
            isAllCaps = false
            setBackgroundColor(Color.parseColor("#B71C1C"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = 8 }
        }
        modelRow.addView(modelSpinner)
        modelRow.addView(deleteModelBtn)
        box.addView(modelRow)

        box.addView(TextView(this).apply {
            text = "বাছাই করা / নতুন কাস্টম মডেলের নাম:"
            textSize = 12.5f
            setTextColor(Color.parseColor("#BDBDBD"))
            setPadding(0, 10, 0, 4)
        })

        val etModel = EditText(this).apply {
            hint = "যেমন: gemini-3.1-flash-lite"
            setText(prefs.geminiModel)
            setSingleLine(true)
        }
        box.addView(etModel)

        val statusLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 12 }
        box.addView(liveStatusTv, statusLp)

        val initIdx = modelList.indexOf(prefs.geminiModel).coerceAtLeast(0)
        modelSpinner.setSelection(initIdx)

        modelSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (System.currentTimeMillis() < ignoreSpinnerUntilMs) return
                if (position !in modelList.indices) return
                val picked = modelList[position]
                suppressEditWatcher = true
                etModel.setText(picked)
                etModel.setSelection(picked.length)
                suppressEditWatcher = false
                runAutoCheck(picked)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        deleteModelBtn.setOnClickListener {
            if (modelList.size <= 1) {
                showNotice("অন্তত ১টি মডেল তালিকায় থাকতে হবে")
                return@setOnClickListener
            }
            val pos = modelSpinner.selectedItemPosition
            if (pos !in modelList.indices) return@setOnClickListener
            val removed = modelList.removeAt(pos)
            prefs.saveCachedModels(modelList)
            val newIdx = pos.coerceAtMost(modelList.size - 1)
            val nextModel = modelList[newIdx]
            if (prefs.geminiModel == removed) {
                prefs.geminiModel = nextModel
            }
            ignoreSpinnerUntilMs = System.currentTimeMillis() + 350L
            modelAdapter.notifyDataSetChanged()
            modelSpinner.setSelection(newIdx)
            suppressEditWatcher = true
            etModel.setText(nextModel)
            etModel.setSelection(nextModel.length)
            suppressEditWatcher = false
            showNotice("তালিকা থেকে মুছে ফেলা হয়েছে: $removed")
            runAutoCheck(nextModel)
        }

        etModel.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressEditWatcher) return
                pendingManualCheck?.let { uiHandler.removeCallbacks(it) }
                val typed = s?.toString()?.trim() ?: ""
                if (typed.length >= 6) {
                    val r = Runnable {
                        if (dialogOpen) runAutoCheck(typed)
                    }
                    pendingManualCheck = r
                    uiHandler.postDelayed(r, 1200)
                }
            }
        })

        fetchModelsBtn.setOnClickListener {
            persistKeysFromInputs()
            if (prefs.getGeminiKeys().isEmpty()) {
                liveStatusTv.setTextColor(Color.parseColor("#FF8A65"))
                liveStatusTv.text = "⚠ আগে কমপক্ষে Key 1 বসান"
                return@setOnClickListener
            }
            liveStatusTv.setTextColor(Color.parseColor("#FFD54F"))
            liveStatusTv.text = "⏳ গুগল সার্ভার থেকে চালু টেক্সট মডেল আনা হচ্ছে..."
            translator.fetchTextModels { ok, freshModels, msg ->
                uiHandler.post {
                    if (!dialogOpen) return@post
                    if (ok && freshModels.isNotEmpty()) {
                        val wanted = etModel.text.toString().trim()
                        modelList.clear()
                        modelList.addAll(freshModels)
                        val idx = modelList.indexOf(wanted).let { if (it >= 0) it else 0 }
                        val chosen = modelList[idx]
                        ignoreSpinnerUntilMs = System.currentTimeMillis() + 350L
                        modelAdapter.notifyDataSetChanged()
                        modelSpinner.setSelection(idx)
                        suppressEditWatcher = true
                        etModel.setText(chosen)
                        etModel.setSelection(chosen.length)
                        suppressEditWatcher = false
                        showNotice(msg)
                        runAutoCheck(chosen)
                    } else {
                        liveStatusTv.setTextColor(Color.parseColor("#FF8A65"))
                        liveStatusTv.text = msg
                    }
                }
            }
        }

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("🔑 Gemini মডেল ও API Key (৩টি)")
            .setView(scroll)
            .setPositiveButton("সেভ করুন") { _, _ ->
                persistKeysFromInputs()
                val chosenModel = etModel.text.toString().trim().ifBlank { prefs.geminiModel }
                if (!modelList.contains(chosenModel)) {
                    modelList.add(0, chosenModel)
                }
                prefs.saveCachedModels(modelList)
                prefs.geminiModel = chosenModel
                translator.resetKeyCooldowns()
                val cnt = prefs.getGeminiKeys().size
                showNotice("সেভ হয়েছে · মডেল: $chosenModel ($cnt টি Key)")
                if (cnt > 0 && geminiEnabledForCurrentVideo && currentVideoId.isNotBlank() && currentRawCues.isNotEmpty()) {
                    val curSec = coordinator.getLatestVideoTime()
                    val startIdx = currentRawCues.indexOfFirst { it.slotEnd > curSec }.let { if (it < 0) 0 else it }
                    requestOnDemandTranslation(currentVideoId, startIdx)
                }
            }
            .setNegativeButton("বন্ধ", null)
            .create()

        showTrackedDialog(dialog) {
            dialogOpen = false
            pendingManualCheck?.let { uiHandler.removeCallbacks(it) }
            translator.cancelChecks()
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

        val keyCount = prefs.getGeminiKeys().size
        val (u1, u2, u3) = prefs.getTodayApiUsage()
        val cachedVideos = translator.getCachedVideoCount()
        val transStateTxt = when {
            colabEnabledForCurrentVideo -> "Colab চালু"
            geminiEnabledForCurrentVideo -> "Gemini চালু"
            else -> "বন্ধ"
        }
        val colabSavedTxt = if (prefs.colabGradioUrl.isNotBlank()) "সেভ আছে" else "নেই"
        val statusTv = TextView(this).apply {
            val prefix = if (coordinator.isTtsReady()) "✅ " else "⚠ "
            text = prefix + coordinator.getTtsStatusSummary() +
                "\n🤖 অনুবাদ: $transStateTxt · মডেল: ${prefs.geminiModel} ($keyCount/৩ Key)" +
                "\n🔗 Colab লিংক: $colabSavedTxt · 📊 আজকের API: K1:$u1 · K2:$u2 · K3:$u3"
            textSize = 12.5f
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

        var curPitch = prefs.voicePitch
        val pitchLbl = addLabel(String.format(Locale.US, "কণ্ঠের পিচ (ভারী ↔ মিষ্টি): %.2f×", curPitch))
        val pitchBar = SeekBar(this).apply {
            max = 50
            progress = ((curPitch - 0.75f) * 100).toInt().coerceIn(0, 50)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    curPitch = 0.75f + p / 100f
                    pitchLbl.text = String.format(Locale.US, "কণ্ঠের পিচ (ভারী ↔ মিষ্টি): %.2f×", curPitch)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(pitchBar)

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
                prefs.voicePitch = curPitch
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
                showNotice("সেটিংস সংরক্ষণ হয়েছে")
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

        addActionBtn("🔗 Colab Gradio লিংক ($colabSavedTxt)", Color.parseColor("#00695C")) {
            showColabLinkDialog(autoEnableAfterSave = false)
        }
        addActionBtn("🔑 Gemini মডেল ও API Key ($keyCount/৩টি)", Color.parseColor("#6A1B9A")) {
            showGeminiKeysDialog()
        }
        addActionBtn("🔄 সাবটাইটেল আবার খুঁজুন (Reload)", Color.parseColor("#2E7D32")) {
            triggerSubtitleReload()
        }
        addActionBtn("🗑 সেভ করা অনুবাদ মুছুন ($cachedVideos/১৫টি ভিডিও)", Color.parseColor("#4E342E")) {
            val cleared = translator.clearTranslationCache()
            showNotice(
                if (cleared > 0) "$cleared টি ভিডিওর সেভ করা অনুবাদ মুছে ফেলা হয়েছে"
                else "কোনো সেভ করা অনুবাদ ছিল না"
            )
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

        showTrackedDialog(dialog)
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
            showNotice("ফাইল পিকার খোলা যায়নি")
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
                val customWords = prefs.getCustomWords()
                val cues = SubtitleEngine.parseSrtOrVtt(sb.toString(), customWords)
                if (cues.isEmpty()) {
                    showNotice("ফাইলে কোনো বৈধ সাবটাইটেল পাওয়া যায়নি")
                } else {
                    manualSrtLoadedForVideo = currentVideoId
                    lastLoadedSig = ""
                    if (SubtitleEngine.isMostlyBangla(cues)) {
                        currentRawCues = emptyList()
                        geminiEnabledForCurrentVideo = false
                        colabEnabledForCurrentVideo = false
                        translator.resetForVideo(currentVideoId)
                        coordinator.loadCues(currentVideoId, cues)
                        updatePillUi()
                        showNotice("নিজস্ব বাংলা সাবটাইটেল লোড হয়েছে: ${cues.size}টি বাক্য")
                    } else {
                        handleNonBanglaCues(currentVideoId, cues, customWords)
                    }
                }
            } catch (e: Exception) {
                showNotice("সাবটাইটেল পড়া যায়নি: ${e.message}")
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
            showNotice("বুকমার্কে যোগ হয়েছে")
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
        showTrackedDialog(dialog)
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
                showNotice("যোগ হয়েছে: $k -> $v")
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

        showTrackedDialog(dialog)
    }

    override fun onPause() {
        super.onPause()
        if (isExiting) return
        val hasActiveVideo = currentVideoId.isNotBlank() && !isHomePageUrl(webView.url ?: currentPageUrl)
        webView.allowBackgroundPlayback = prefs.backgroundPlayEnabled && hasActiveVideo
        if (prefs.backgroundPlayEnabled && hasActiveVideo) {
            PlaybackKeepAliveService.start(this)
        } else {
            PlaybackKeepAliveService.stop(this)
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
        handleBackNavigation()
    }

    override fun onDestroy() {
        hideNoticeRunnable?.let { mainHandler.removeCallbacks(it) }
        secondToastRunnable?.let { mainHandler.removeCallbacks(it) }
        if (Build.VERSION.SDK_INT >= 33) {
            val cb = backCallbackObj as? OnBackInvokedCallback
            if (cb != null) {
                try { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb) } catch (_: Exception) {}
            }
            backCallbackObj = null
        }
        PlaybackKeepAliveService.onExitRequested = null
        PlaybackKeepAliveService.stop(this)
        translator.shutdown()
        if (!isExiting) {
            coordinator.release()
            try { webView.destroy() } catch (_: Exception) {}
        }
        super.onDestroy()
    }
}
