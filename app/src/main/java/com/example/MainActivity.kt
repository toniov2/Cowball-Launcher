package com.example

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class MainActivity : ComponentActivity() {

    companion object {
        const val OFFICIAL_GAME_URL = "https://toniov2.github.io/cowball/"
        const val HUB_URL = "https://appassets.androidplatform.net/assets/www/index.html"
        const val BUILD_BASE_URL = "https://appassets.androidplatform.net/build/"
        const val PREFS_NAME = "cowball_hub_prefs"
        private const val ZIP_BUFFER_SIZE = 65536
        private val CORS_HEADERS = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, OPTIONS",
            "Cache-Control" to "no-cache"
        )
    }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var rootContainer: FrameLayout
    private lateinit var gameWebView: WebView
    private lateinit var hubWebView: WebView
    private lateinit var boosterBar: LinearLayout
    private lateinit var boosterPill: TextView
    private lateinit var fixErrorPill: TextView
    private lateinit var crashBanner: LinearLayout
    private lateinit var crashBannerText: TextView

    private lateinit var hubAssetLoader: WebViewAssetLoader
    private lateinit var gameAssetLoader: WebViewAssetLoader

    private var pendingZipSlotId: String? = null
    private var pendingExportSlotId: String? = null
    private var activeSlotId: String? = null
    private var isInGameMode: Boolean = false
    private var isBoosterOpen: Boolean = false
    private var isIdeOverlayOpen: Boolean = false
    private var gameSessionStartMs: Long = 0L
    private var lastBackPressMs: Long = 0L

    private var currentPreset: String = "balanced"
    private var currentUiScale: String = "1.0"
    private var currentHaptics: Boolean = true
    private var currentGamepad: Boolean = true
    private var currentDprScale: String = "auto"
    private var currentFpsLimit: Int = 0
    private var currentAntialias: Boolean = true
    private var currentHapticStrength: String = "medium"
    private var currentMuteAudio: Boolean = false
    private var currentAutoCrashBanner: Boolean = true
    private var currentBackGuard: Boolean = true
    private var currentAutoFadeHud: Boolean = true
    private var currentGfxFilter: String = "standard"
    private var currentAutoDynamicRes: Boolean = true
    private var currentAnisoLevel: Int = 4
    private var currentVignette: Boolean = false
    private var currentFastCacheFirst: Boolean = true
    private var currentAdvancedMode: Boolean = false
    private val hudFadeRunnable = Runnable {
        if (currentAutoFadeHud && isInGameMode && !isBoosterOpen && !isIdeOverlayOpen) {
            boosterBar.animate().alpha(0.55f).setDuration(350).start()
        }
    }

    private var detectedRefreshRateHz: Int = 60
    private var lastFps: Int = 60
    private var lastFrameTimeMs: Int = 16
    private var lastDynDprPct: Int = 100
    private var lastOnePercentLow: Int = 60
    private var zeroFpsSinceMs: Long = 0L
    private var gamePageLoadedAtMs: Long = 0L
    private var freezeAlertShown: Boolean = false
    private var gamepadTesterActive: Boolean = false

    private var cutoutLeftPx: Int = 0
    private var cutoutTopPx: Int = 0
    private var cutoutRightPx: Int = 0

    private val zipPickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        val slotId = pendingZipSlotId
        pendingZipSlotId = null
        if (uri != null && slotId != null) {
            extractZipToSlot(uri, slotId)
        } else if (slotId != null) {
            evalHubJs("window.onZipCancelled && window.onZipCancelled(${JSONObject.quote(slotId)})")
        }
    }

    private val zipExportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? ->
        val slotId = pendingExportSlotId
        pendingExportSlotId = null
        if (uri != null && slotId != null) {
            exportSlotToUri(slotId, uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableImmersiveFullscreen()
        enableHighRefreshRate()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setupAssetLoaders()
        setupViews()
        setupCutoutInsets()
        setupBackHandler()

        hubWebView.loadUrl(HUB_URL)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enableImmersiveFullscreen()
        }
    }

    override fun onResume() {
        super.onResume()
        hubWebView.onResume()
        if (isInGameMode && !isBoosterOpen && !isIdeOverlayOpen) {
            gameWebView.onResume()
        }
        enableImmersiveFullscreen()
    }

    override fun onPause() {
        if (isInGameMode) {
            gameWebView.onPause()
        }
        hubWebView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        ioScope.cancel()
        gameWebView.destroy()
        hubWebView.destroy()
        super.onDestroy()
    }

    private fun enableHighRefreshRate() {
        try {
            val activeDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay
            } ?: return

            val currentMode = activeDisplay.mode
            detectedRefreshRateHz = kotlin.math.round(currentMode.refreshRate).toInt().coerceAtLeast(60)
            val modes = activeDisplay.supportedModes
            val bestMode = modes
                .filter { it.physicalWidth == currentMode.physicalWidth && it.physicalHeight == currentMode.physicalHeight }
                .maxByOrNull { it.refreshRate }
                ?: modes.maxByOrNull { it.refreshRate }

            if (bestMode != null) {
                detectedRefreshRateHz = kotlin.math.round(bestMode.refreshRate).toInt().coerceAtLeast(60)
                if (bestMode.modeId != currentMode.modeId) {
                    val params = window.attributes
                    params.preferredDisplayModeId = bestMode.modeId
                    window.attributes = params
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
    }

    private fun setupAssetLoaders() {
        val buildsHandler = BuildsPathHandler(File(filesDir, "builds"))
        val assetsHandler = WebViewAssetLoader.AssetsPathHandler(this)

        hubAssetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", assetsHandler)
            .addPathHandler("/build/", buildsHandler)
            .build()

        gameAssetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/build/", buildsHandler)
            .addPathHandler("/assets/", assetsHandler)
            .build()
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun setupViews() {
        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0F1114"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        gameWebView = WebView(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#0F1114"))
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            configureCommonSettings(this, isGame = true)
            addJavascriptInterface(CowballGameBridge(), "CowballGameBridge")
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                    val lvl = when (consoleMessage.messageLevel()) {
                        ConsoleMessage.MessageLevel.ERROR -> "error"
                        ConsoleMessage.MessageLevel.WARNING -> "warn"
                        else -> "info"
                    }
                    if (lvl == "error" || lvl == "warn") {
                        forwardGameLog(
                            lvl,
                            consoleMessage.message(),
                            consoleMessage.sourceId() ?: "game",
                            consoleMessage.lineNumber()
                        )
                    }
                    return true
                }
            }
            webViewClient = GameWebViewClient()
        }

        hubWebView = WebView(this).apply {
            visibility = View.VISIBLE
            setBackgroundColor(Color.parseColor("#0F1114"))
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            configureCommonSettings(this, isGame = false)
            addJavascriptInterface(CowballNative(), "CowballNative")
            webChromeClient = WebChromeClient()
            webViewClient = HubWebViewClient()
        }

        boosterBar = createDraggableBoosterBar()
        crashBanner = createCrashBanner()

        rootContainer.addView(
            gameWebView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        rootContainer.addView(
            hubWebView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        rootContainer.addView(boosterBar)
        rootContainer.addView(crashBanner)

        setContentView(rootContainer)
    }

    private fun setupCutoutInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val density = resources.displayMetrics.density
            cutoutLeftPx = cutout.left
            cutoutTopPx = cutout.top
            cutoutRightPx = cutout.right

            (boosterBar.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.topMargin = (14 * density).toInt() + cutoutTopPx
                lp.marginEnd = (16 * density).toInt() + cutoutRightPx
                boosterBar.layoutParams = lp
            }
            (crashBanner.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.topMargin = (14 * density).toInt() + cutoutTopPx
                crashBanner.layoutParams = lp
            }

            val padL = (cutout.left / density).toInt()
            val padR = (cutout.right / density).toInt()
            val padT = (cutout.top / density).toInt()
            val padB = (cutout.bottom / density).toInt()
            evalHubJs("window.onApplySafeInsets && window.onApplySafeInsets($padL,$padT,$padR,$padB)")
            insets
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureCommonSettings(webView: WebView, isGame: Boolean) {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            if (isGame) {
                setSupportZoom(false)
            }
        }
        webView.isHapticFeedbackEnabled = true
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        if (isGame) {
            webView.settings.setNeedInitialFocus(false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                webView.settings.offscreenPreRaster = false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createDraggableBoosterBar(): LinearLayout {
        val density = resources.displayMetrics.density
        val displayFont = try {
            ResourcesCompat.getFont(this, R.font.space_grotesk) ?: android.graphics.Typeface.DEFAULT_BOLD
        } catch (_: Throwable) {
            android.graphics.Typeface.DEFAULT_BOLD
        }
        val uiFont = try {
            ResourcesCompat.getFont(this, R.font.plus_jakarta_sans) ?: android.graphics.Typeface.DEFAULT_BOLD
        } catch (_: Throwable) {
            android.graphics.Typeface.DEFAULT_BOLD
        }

        val bar = LinearLayout(this).apply {
            visibility = View.GONE
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((5 * density).toInt(), (5 * density).toInt(), (5 * density).toInt(), (5 * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f
                setColor(Color.argb(232, 16, 20, 28))
                setStroke((1.15f * density).toInt(), Color.argb(64, 255, 255, 255))
            }
            elevation = 16 * density
        }

        boosterPill = TextView(this).apply {
            text = "⚡ 60 FPS"
            setTextColor(Color.parseColor("#F2F5FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = android.graphics.Typeface.create(displayFont, android.graphics.Typeface.BOLD)
            setPadding((12 * density).toInt(), (7 * density).toInt(), (11 * density).toInt(), (7 * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f
                setColor(Color.argb(220, 30, 36, 48))
                setStroke((0.8f * density).toInt(), Color.argb(38, 255, 255, 255))
            }
            contentDescription = "Панель Game Booster"
        }

        fixErrorPill = TextView(this).apply {
            text = "🛠️ Фикс"
            setTextColor(Color.parseColor("#032613"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = android.graphics.Typeface.create(uiFont, android.graphics.Typeface.BOLD)
            setPadding((12 * density).toInt(), (7 * density).toInt(), (13 * density).toInt(), (7 * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f
                setColor(Color.parseColor("#3DDC84"))
            }
            contentDescription = "Исправить ошибку через AI"
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams((6 * density).toInt(), 1)
        }
        bar.addView(boosterPill)
        bar.addView(spacer)
        bar.addView(fixErrorPill)

        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = (14 * density).toInt()
            marginEnd = (16 * density).toInt()
        }
        bar.layoutParams = lp

        var downRawX = 0f
        var downRawY = 0f
        var dX = 0f
        var dY = 0f
        var moved = false

        val dragHelper: (MotionEvent, () -> Unit) -> Boolean = { event, onClick ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mainHandler.removeCallbacks(hudFadeRunnable)
                    bar.animate().alpha(1f).scaleX(0.95f).scaleY(0.95f).setDuration(90).start()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dX = bar.x - event.rawX
                    dY = bar.y - event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val distX = kotlin.math.abs(event.rawX - downRawX)
                    val distY = kotlin.math.abs(event.rawY - downRawY)
                    if (distX > 10 || distY > 10) {
                        moved = true
                        val minX = cutoutLeftPx.toFloat()
                        val maxX = (rootContainer.width - bar.width - cutoutRightPx).coerceAtLeast(0).toFloat()
                        val minY = cutoutTopPx.toFloat()
                        val maxY = (rootContainer.height - bar.height).coerceAtLeast(0).toFloat()
                        bar.x = (event.rawX + dX).coerceIn(minX, maxX.coerceAtLeast(minX))
                        bar.y = (event.rawY + dY).coerceIn(minY, maxY.coerceAtLeast(minY))
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    bar.animate().scaleX(1f).scaleY(1f).setDuration(180).setInterpolator(OvershootInterpolator(1.3f)).start()
                    if (!moved && event.actionMasked == MotionEvent.ACTION_UP) {
                        onClick()
                    } else {
                        val snapX = if (bar.x + bar.width / 2f < rootContainer.width / 2f) {
                            (12 * density) + cutoutLeftPx
                        } else {
                            (rootContainer.width - bar.width - 12 * density - cutoutRightPx).coerceAtLeast(0f)
                        }
                        bar.animate().x(snapX).setDuration(210).setInterpolator(OvershootInterpolator(0.9f)).start()
                        scheduleHudAutoFade()
                    }
                    true
                }
                else -> false
            }
        }

        boosterPill.setOnTouchListener { _, event -> dragHelper(event) { openBoosterOverlay(initialTab = "booster") } }
        fixErrorPill.setOnTouchListener { _, event -> dragHelper(event) { openInGameErrorFixer() } }
        bar.setOnTouchListener { _, event -> dragHelper(event) { openBoosterOverlay(initialTab = "booster") } }
        return bar
    }

    private fun scheduleHudAutoFade() {
        mainHandler.removeCallbacks(hudFadeRunnable)
        if (currentAutoFadeHud) {
            mainHandler.postDelayed(hudFadeRunnable, 3500L)
        } else {
            boosterBar.alpha = 1f
        }
    }

    private fun createCrashBanner(): LinearLayout {
        val density = resources.displayMetrics.density
        val uiFont = try {
            ResourcesCompat.getFont(this, R.font.plus_jakarta_sans) ?: android.graphics.Typeface.DEFAULT_BOLD
        } catch (_: Throwable) {
            android.graphics.Typeface.DEFAULT_BOLD
        }
        val banner = LinearLayout(this).apply {
            visibility = View.GONE
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((18 * density).toInt(), (10 * density).toInt(), (18 * density).toInt(), (10 * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f
                setColor(Color.argb(242, 26, 22, 28))
                setStroke((1.3f * density).toInt(), Color.argb(155, 255, 180, 171))
            }
            elevation = 18 * density
        }

        crashBannerText = TextView(this).apply {
            text = "⚠️ Обнаружен сбой в коде — Починить через AI"
            setTextColor(Color.parseColor("#FFDAD6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = android.graphics.Typeface.create(uiFont, android.graphics.Typeface.BOLD)
        }
        banner.addView(crashBannerText)

        banner.setOnClickListener {
            banner.visibility = View.GONE
            openInGameErrorFixer()
        }

        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = (14 * density).toInt()
        }
        banner.layoutParams = lp
        return banner
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isIdeOverlayOpen || isBoosterOpen) {
                    closeBoosterOverlayInternal()
                    return
                }
                if (isInGameMode && !currentBackGuard) {
                    exitToHubInternal()
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 2000L) {
                    if (isInGameMode) {
                        exitToHubInternal()
                    } else {
                        finish()
                    }
                } else {
                    lastBackPressMs = now
                    Toast.makeText(
                        this@MainActivity,
                        "Нажмите ещё раз или используйте меню",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (gamepadTesterActive && (event.source and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
                event.source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK)
        ) {
            val payload = JSONObject().apply {
                put("type", if (event.action == KeyEvent.ACTION_DOWN) "keydown" else "keyup")
                put("keyCode", event.keyCode)
                put("keyName", KeyEvent.keyCodeToString(event.keyCode))
                put("deviceName", event.device?.name ?: "Gamepad")
            }
            evalHubJs("window.onNativeGamepadEvent && window.onNativeGamepadEvent($payload)")
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (gamepadTesterActive && (event.source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK)) {
            val payload = JSONObject().apply {
                put("type", "axis")
                put("lx", event.getAxisValue(MotionEvent.AXIS_X).toDouble())
                put("ly", event.getAxisValue(MotionEvent.AXIS_Y).toDouble())
                put("rx", event.getAxisValue(MotionEvent.AXIS_Z).toDouble())
                put("ry", event.getAxisValue(MotionEvent.AXIS_RZ).toDouble())
                put("deviceName", event.device?.name ?: "Gamepad")
            }
            evalHubJs("window.onNativeGamepadEvent && window.onNativeGamepadEvent($payload)")
        }
        return super.onGenericMotionEvent(event)
    }

    private fun evalHubJs(script: String) {
        mainHandler.post {
            hubWebView.evaluateJavascript(script, null)
        }
    }

    private fun openInGameErrorFixer() {
        mainHandler.post {
            val snapshotScript = """
                (function() {
                    try {
                        var scripts = Array.prototype.slice.call(document.scripts || []).map(function(s){ return s.src || '[inline]'; }).slice(0, 12);
                        var htmlHead = (document.documentElement && document.documentElement.outerHTML || '').slice(0, 6000);
                        return JSON.stringify({
                            url: location.href,
                            title: document.title,
                            scripts: scripts,
                            htmlSnippet: htmlHead
                        });
                    } catch (e) {
                        return JSON.stringify({ url: location.href, error: String(e) });
                    }
                })();
            """.trimIndent()
            gameWebView.evaluateJavascript(snapshotScript) { rawJson ->
                val safePayload = if (rawJson != null && rawJson != "null") rawJson else "\"{}\""
                evalHubJs("window.onLiveSiteContext && window.onLiveSiteContext($safePayload)")
                openBoosterOverlay(initialTab = "ide")
            }
        }
    }

    private fun openBoosterOverlay(initialTab: String) {
        mainHandler.post {
            boosterBar.visibility = View.GONE
            crashBanner.visibility = View.GONE
            if (initialTab == "ide") {
                isBoosterOpen = false
                isIdeOverlayOpen = true
                hubWebView.setBackgroundColor(Color.parseColor("#0F1114"))
            } else {
                isBoosterOpen = true
                isIdeOverlayOpen = false
                hubWebView.setBackgroundColor(Color.TRANSPARENT)
            }
            hubWebView.visibility = View.VISIBLE
            hubWebView.bringToFront()
            val slotArg = JSONObject.quote(activeSlotId ?: "official")
            evalHubJs("window.onOpenGameBooster && window.onOpenGameBooster(${JSONObject.quote(initialTab)}, $slotArg)")
        }
    }

    private fun closeBoosterOverlayInternal() {
        mainHandler.post {
            isBoosterOpen = false
            isIdeOverlayOpen = false
            if (isInGameMode) {
                hubWebView.visibility = View.GONE
                gameWebView.onResume()
                boosterBar.alpha = 1f
                boosterBar.visibility = View.VISIBLE
                boosterBar.bringToFront()
                scheduleHudAutoFade()
            } else {
                hubWebView.setBackgroundColor(Color.parseColor("#0F1114"))
                hubWebView.visibility = View.VISIBLE
            }
            evalHubJs("window.onCloseGameBooster && window.onCloseGameBooster()")
        }
    }

    private fun exitToHubInternal() {
        mainHandler.post {
            mainHandler.removeCallbacks(hudFadeRunnable)
            isInGameMode = false
            isBoosterOpen = false
            isIdeOverlayOpen = false
            activeSlotId = null
            boosterBar.visibility = View.GONE
            crashBanner.visibility = View.GONE
            gameWebView.loadUrl("about:blank")
            gameWebView.onPause()
            gameWebView.visibility = View.GONE
            hubWebView.setBackgroundColor(Color.parseColor("#0F1114"))
            hubWebView.visibility = View.VISIBLE
            hubWebView.bringToFront()
            evalHubJs("window.onReturnedToHub && window.onReturnedToHub()")
        }
    }

    private fun forwardGameLog(level: String, message: String, file: String, line: Int) {
        val obj = JSONObject().apply {
            put("level", level)
            put("message", message)
            put("file", file)
            put("line", line)
            put("timestamp", System.currentTimeMillis())
        }
        evalHubJs("window.onGameLog && window.onGameLog($obj)")
        if (currentAutoCrashBanner && level == "error" && isInGameMode && !isBoosterOpen && !isIdeOverlayOpen) {
            mainHandler.post {
                crashBannerText.text = "⚠️ Обнаружен сбой в коде — Починить через AI"
                crashBanner.visibility = View.VISIBLE
                crashBanner.bringToFront()
            }
        }
    }

    private fun buildGameInjectionScript(): String {
        val antialias = currentAntialias && currentPreset != "eco"
        val targetDpr = when (currentDprScale) {
            "0.6", "0.75", "1.0", "1.25" -> currentDprScale
            else -> when (currentPreset) {
                "eco" -> "0.75"
                "balanced" -> "1.0"
                else -> "Math.min(window.__nativeDpr || window.devicePixelRatio || 2, 3)"
            }
        }
        val uiScale = currentUiScale
        val hapticsEnabled = currentHaptics
        val fpsLimit = currentFpsLimit
        val muteAudio = currentMuteAudio
        val gfxFilter = JSONObject.quote(currentGfxFilter)
        val autoDynamicRes = currentAutoDynamicRes
        val anisoLevel = if (currentPreset == "eco") 1 else currentAnisoLevel
        val vignetteEnabled = currentVignette
        val isEco = currentPreset == "eco"

        return """
            (function() {
                if (window.location && window.location.href === 'about:blank') return;
                if (window.__cowballInjected) return;
                window.__cowballInjected = true;
                window.__nativeDpr = window.devicePixelRatio || 1;
                window.__dynDprScale = 1.0;
                window.__autoDynamicRes = $autoDynamicRes;
                window.__cowballGfxFilter = $gfxFilter;
                window.__cowballVignette = $vignetteEnabled;
                window.__cowballGlInfo = { renderer: 'WebGL2', isWebGL2: true, maxTex: 0, maxAniso: $anisoLevel };
                window.__cowballLastFps = 60;
                window.__cowballLastLow1 = 60;
                window.__cowballLastFrameMs = 16;

                window.__cowballSetDynamicRes = function(enabled) {
                    window.__autoDynamicRes = !!enabled;
                    if (!enabled && window.__dynDprScale !== 1.0) {
                        window.__dynDprScale = 1.0;
                        window.dispatchEvent(new Event('resize'));
                    }
                };

                // 1. Preset DPR + Adaptive Dynamic Resolution override
                try {
                    Object.defineProperty(window, 'devicePixelRatio', {
                        configurable: true,
                        get: function() {
                            var base = Number($targetDpr) || 1;
                            var scale = window.__dynDprScale || 1.0;
                            return Math.max(0.55, Math.round(base * scale * 100) / 100);
                        }
                    });
                } catch (e) {}

                // 1b. Optional FPS Frame Pacer
                if ($fpsLimit > 0) {
                    var origRaf = window.requestAnimationFrame.bind(window);
                    var minIntervalMs = 1000 / $fpsLimit;
                    var lastFrameTs = 0;
                    window.requestAnimationFrame = function(cb) {
                        return origRaf(function step(ts) {
                            if (!lastFrameTs || ts - lastFrameTs >= minIntervalMs - 1.5) {
                                lastFrameTs = ts;
                                cb(ts);
                            } else {
                                origRaf(step);
                            }
                        });
                    };
                }

                // 2. WebGL2 High-Performance, Low-Latency & Anisotropic Texture Pipeline
                var origGetContext = HTMLCanvasElement.prototype.getContext;
                HTMLCanvasElement.prototype.getContext = function(type, attrs) {
                    if (type === 'webgl' || type === 'webgl2' || type === 'experimental-webgl') {
                        var nextAttrs = Object.assign({}, attrs || {}, {
                            powerPreference: 'high-performance',
                            antialias: $antialias,
                            desynchronized: true
                        });
                        var ctx = origGetContext.call(this, type, nextAttrs);
                        if (ctx && !ctx.__cowballShaderHooked) {
                            ctx.__cowballShaderHooked = true;
                            try {
                                ctx.hint(ctx.GENERATE_MIPMAP_HINT, $isEco ? ctx.FASTEST : ctx.NICEST);
                                var dbg = ctx.getExtension('WEBGL_debug_renderer_info');
                                var ren = dbg ? (ctx.getParameter(dbg.UNMASKED_RENDERER_WEBGL) || 'WebGL2') : 'WebGL2';
                                window.__cowballGlInfo.renderer = String(ren);
                                window.__cowballGlInfo.isWebGL2 = (type === 'webgl2');
                                window.__cowballGlInfo.maxTex = ctx.getParameter(ctx.MAX_TEXTURE_SIZE) || 4096;
                            } catch (e) {}

                            var anisoTarget = $anisoLevel;
                            if (anisoTarget > 1) {
                                var anisoExt = ctx.getExtension('EXT_texture_filter_anisotropic') ||
                                    ctx.getExtension('MOZ_EXT_texture_filter_anisotropic') ||
                                    ctx.getExtension('WEBKIT_EXT_texture_filter_anisotropic');
                                if (anisoExt) {
                                    var maxAniso = ctx.getParameter(anisoExt.MAX_TEXTURE_MAX_ANISOTROPY_EXT) || 4;
                                    var applyAniso = Math.min(maxAniso, anisoTarget);
                                    window.__cowballGlInfo.maxAniso = applyAniso;
                                    if (ctx.generateMipmap) {
                                        var origGenMip = ctx.generateMipmap.bind(ctx);
                                        ctx.generateMipmap = function(target) {
                                            origGenMip(target);
                                            try {
                                                ctx.texParameterf(target, anisoExt.TEXTURE_MAX_ANISOTROPY_EXT, applyAniso);
                                            } catch (e) {}
                                        };
                                    }
                                    if (ctx.texParameteri) {
                                        var origTexParamI = ctx.texParameteri.bind(ctx);
                                        ctx.texParameteri = function(target, pname, param) {
                                            origTexParamI(target, pname, param);
                                            if (target === ctx.TEXTURE_2D && pname === ctx.TEXTURE_MIN_FILTER &&
                                                (param === ctx.LINEAR_MIPMAP_LINEAR || param === ctx.LINEAR_MIPMAP_NEAREST)) {
                                                try {
                                                    ctx.texParameterf(target, anisoExt.TEXTURE_MAX_ANISOTROPY_EXT, applyAniso);
                                                } catch (e) {}
                                            }
                                        };
                                    }
                                }
                            }

                            var origCompile = ctx.compileShader.bind(ctx);
                            ctx.compileShader = function(shader) {
                                origCompile(shader);
                                try {
                                    if (!ctx.getShaderParameter(shader, ctx.COMPILE_STATUS)) {
                                        var log = ctx.getShaderInfoLog(shader) || 'WebGL Shader Compile Error';
                                        window.CowballGameBridge && window.CowballGameBridge.reportLog('error', 'WebGL Shader: ' + log, 'webgl-shader', 0);
                                    }
                                } catch (err) {}
                            };
                        }
                        return ctx;
                    }
                    return origGetContext.call(this, type, attrs);
                };

                // 3. AudioContext auto-resume & optional Mute
                var audioContexts = [];
                var OrigAudioCtx = window.AudioContext || window.webkitAudioContext;
                if (OrigAudioCtx) {
                    var WrappedAudioCtx = function() {
                        var instance = new OrigAudioCtx();
                        if ($muteAudio) {
                            try { instance.suspend(); } catch (e) {}
                        }
                        audioContexts.push(instance);
                        return instance;
                    };
                    WrappedAudioCtx.prototype = OrigAudioCtx.prototype;
                    if (window.AudioContext) window.AudioContext = WrappedAudioCtx;
                    if (window.webkitAudioContext) window.webkitAudioContext = WrappedAudioCtx;
                }
                function wakeAudio() {
                    if ($muteAudio) {
                        document.querySelectorAll('audio, video').forEach(function(m){ m.muted = true; });
                        return;
                    }
                    for (var i = 0; i < audioContexts.length; i++) {
                        try {
                            if (audioContexts[i].state === 'suspended') audioContexts[i].resume();
                        } catch (e) {}
                    }
                }
                window.addEventListener('touchstart', wakeAudio, { passive: true, capture: true });
                window.addEventListener('pointerdown', wakeAudio, { passive: true, capture: true });

                // 4. Touch lock, GPU Compositor Layering, Live Graphics Filter, Vignette & Safe UI Scale CSS
                var gfxStyleEl = null;
                var vignetteEl = null;
                function buildFilterCss(mode) {
                    if (mode === 'vibrant') return 'contrast(1.08) saturate(1.26) brightness(1.03)';
                    if (mode === 'hdr') return 'contrast(1.15) saturate(1.20) brightness(1.05)';
                    if (mode === 'esport') return 'contrast(1.12) saturate(1.14) brightness(1.07)';
                    if (mode === 'night') return 'contrast(1.06) saturate(0.94) brightness(0.92) sepia(0.05)';
                    return 'none';
                }
                window.__cowballApplyGfxFilter = function(mode) {
                    window.__cowballGfxFilter = mode || 'standard';
                    var target = document.head || document.documentElement;
                    if (!target) return;
                    if (!gfxStyleEl) {
                        gfxStyleEl = document.createElement('style');
                        target.appendChild(gfxStyleEl);
                    }
                    var cssFilter = buildFilterCss(mode);
                    gfxStyleEl.textContent = 'canvas { will-change: transform; transition: filter 0.22s ease; filter: ' + cssFilter + '; }';
                    if (vignetteEl) {
                        vignetteEl.style.opacity = window.__cowballVignette ? (mode === 'night' ? '0.88' : '0.68') : '0';
                    }
                };
                window.__cowballSetVignette = function(enabled) {
                    window.__cowballVignette = !!enabled;
                    if (!vignetteEl && document.body) {
                        vignetteEl = document.createElement('div');
                        vignetteEl.id = '__cowball_vignette';
                        vignetteEl.style.cssText = 'position:fixed;inset:0;pointer-events:none;z-index:2147483640;background:radial-gradient(circle at center,transparent 56%,rgba(4,7,12,0.44) 100%);transition:opacity 0.25s ease;opacity:0;';
                        document.body.appendChild(vignetteEl);
                    }
                    if (vignetteEl) {
                        vignetteEl.style.opacity = window.__cowballVignette ? (window.__cowballGfxFilter === 'night' ? '0.88' : '0.68') : '0';
                    }
                };

                window.__cowballGetPerfSnapshot = function() {
                    var c = document.querySelector('canvas');
                    return JSON.stringify({
                        renderer: window.__cowballGlInfo.renderer,
                        isWebGL2: window.__cowballGlInfo.isWebGL2,
                        maxTex: window.__cowballGlInfo.maxTex,
                        maxAniso: window.__cowballGlInfo.maxAniso,
                        effectiveDpr: window.devicePixelRatio || 1,
                        dynDprPct: Math.round((window.__dynDprScale || 1) * 100),
                        fps: window.__cowballLastFps,
                        onePercentLow: window.__cowballLastLow1,
                        maxFrameMs: window.__cowballLastFrameMs,
                        filter: window.__cowballGfxFilter,
                        vignette: window.__cowballVignette,
                        canvasWidth: c ? c.width : 0,
                        canvasHeight: c ? c.height : 0
                    });
                };

                function injectStyle() {
                    var target = document.head || document.documentElement;
                    if (!target) return false;
                    var style = document.createElement('style');
                    style.textContent = 'html, body, canvas { touch-action: none !important; -webkit-user-select: none !important; user-select: none !important; -webkit-touch-callout: none !important; overscroll-behavior: none !important; } ' +
                        (('$uiScale' !== '1.0') ? 'button, .controls, .touch-controls, #controls, #hud, .hud { zoom: $uiScale; }' : '');
                    target.appendChild(style);
                    window.__cowballApplyGfxFilter($gfxFilter);
                    window.__cowballSetVignette($vignetteEnabled);
                    return true;
                }
                if (!injectStyle()) {
                    document.addEventListener('DOMContentLoaded', injectStyle, { once: true });
                }
                window.addEventListener('contextmenu', function(e) { e.preventDefault(); }, true);

                // 5. Haptics bridge
                if ($hapticsEnabled) {
                    var origVibrate = navigator.vibrate ? navigator.vibrate.bind(navigator) : null;
                    navigator.vibrate = function(pattern) {
                        try {
                            var ms = Array.isArray(pattern) ? (pattern[0] || 30) : (pattern || 30);
                            window.CowballGameBridge && window.CowballGameBridge.vibrate(ms > 45 ? 'heavy' : 'light');
                        } catch (e) {}
                        return origVibrate ? origVibrate(pattern) : true;
                    };
                    window.addEventListener('pointerdown', function(ev) {
                        var tag = (ev.target && ev.target.tagName || '').toLowerCase();
                        if (tag === 'button' || (ev.target && ev.target.closest && ev.target.closest('button'))) {
                            window.CowballGameBridge && window.CowballGameBridge.vibrate('light');
                        }
                    }, { passive: true, capture: true });
                }

                // 6. Runtime Crash & Console Interceptor
                window.addEventListener('error', function(ev) {
                    window.CowballGameBridge && window.CowballGameBridge.reportLog(
                        'error',
                        ev.message || 'Uncaught Error',
                        ev.filename || 'unknown',
                        ev.lineno || 0
                    );
                });
                window.addEventListener('unhandledrejection', function(ev) {
                    var msg = (ev.reason && (ev.reason.stack || ev.reason.message)) || String(ev.reason);
                    window.CowballGameBridge && window.CowballGameBridge.reportLog('error', 'UnhandledPromise: ' + msg, 'promise', 0);
                });
                var origErr = console.error.bind(console);
                console.error = function() {
                    try {
                        var txt = Array.prototype.slice.call(arguments).map(function(a){ return typeof a === 'object' ? JSON.stringify(a) : String(a); }).join(' ');
                        window.CowballGameBridge && window.CowballGameBridge.reportLog('error', txt, 'console', 0);
                    } catch (e) {}
                    return origErr.apply(console, arguments);
                };
                var origWarn = console.warn.bind(console);
                console.warn = function() {
                    try {
                        var txt = Array.prototype.slice.call(arguments).map(function(a){ return typeof a === 'object' ? JSON.stringify(a) : String(a); }).join(' ');
                        window.CowballGameBridge && window.CowballGameBridge.reportLog('warn', txt, 'console', 0);
                    } catch (e) {}
                    return origWarn.apply(console, arguments);
                };

                // 7. Live FPS, 1% Low, Frametime & Adaptive Resolution Loop
                var frames = 0;
                var lastCheck = performance.now();
                var lastFrame = lastCheck;
                var maxFrameMs = 16;
                var lowStreak = 0;
                var highStreak = 0;
                var lastDynSwitch = 0;
                function tickFps(now) {
                    frames++;
                    var dt = now - lastFrame;
                    if (dt > maxFrameMs) maxFrameMs = dt;
                    lastFrame = now;
                    if (now - lastCheck >= 500) {
                        var fps = Math.round((frames * 1000) / (now - lastCheck));
                        var worstFps = maxFrameMs > 1 ? Math.min(fps, Math.max(1, Math.round(1000 / maxFrameMs))) : fps;
                        var dynPct = Math.round((window.__dynDprScale || 1.0) * 100);
                        window.__cowballLastFps = fps;
                        window.__cowballLastLow1 = worstFps;
                        window.__cowballLastFrameMs = Math.round(maxFrameMs);
                        if (window.CowballGameBridge) {
                            if (window.CowballGameBridge.reportTelemetry) {
                                window.CowballGameBridge.reportTelemetry(fps, Math.round(maxFrameMs), dynPct, worstFps);
                            } else {
                                window.CowballGameBridge.reportFps(fps, Math.round(maxFrameMs));
                            }
                        }
                        if (window.__autoDynamicRes && now - lastDynSwitch > 4500) {
                            if (fps > 0 && fps < 42) {
                                lowStreak++;
                                highStreak = 0;
                                if (lowStreak >= 3 && window.__dynDprScale > 0.68) {
                                    window.__dynDprScale = Math.max(0.68, Math.round((window.__dynDprScale - 0.14) * 100) / 100);
                                    lowStreak = 0;
                                    lastDynSwitch = now;
                                    window.dispatchEvent(new Event('resize'));
                                }
                            } else if (fps >= 55) {
                                highStreak++;
                                lowStreak = 0;
                                if (highStreak >= 6 && window.__dynDprScale < 1.0) {
                                    window.__dynDprScale = Math.min(1.0, Math.round((window.__dynDprScale + 0.12) * 100) / 100);
                                    highStreak = 0;
                                    lastDynSwitch = now;
                                    window.dispatchEvent(new Event('resize'));
                                }
                            }
                        }
                        frames = 0;
                        maxFrameMs = 0;
                        lastCheck = now;
                    }
                    requestAnimationFrame(tickFps);
                }
                requestAnimationFrame(tickFps);
            })();
        """.trimIndent()
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun extractZipToSlot(uri: Uri, slotId: String) {
        ioScope.launch {
            try {
                val buildsRoot = File(filesDir, "builds")
                val slotDir = File(buildsRoot, slotId)
                if (slotDir.exists()) slotDir.deleteRecursively()
                slotDir.mkdirs()

                val totalBytes = queryUriSize(uri).coerceAtLeast(1L)
                var readBytes = 0L
                var fileCount = 0
                val buffer = ByteArray(ZIP_BUFFER_SIZE)

                val rawStream = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Не удалось открыть выбранный ZIP-файл")

                val countingStream = object : BufferedInputStream(rawStream, ZIP_BUFFER_SIZE) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val r = super.read(b, off, len)
                        if (r > 0) readBytes += r
                        return r
                    }
                }

                ZipInputStream(countingStream).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val name = entry.name
                        if (!name.startsWith("__MACOSX/") && !name.endsWith(".DS_Store")) {
                            val destFile = File(slotDir, name)
                            val canonicalSlot = slotDir.canonicalPath
                            val canonicalDest = destFile.canonicalPath
                            if (!canonicalDest.startsWith(canonicalSlot + File.separator) && canonicalDest != canonicalSlot) {
                                throw SecurityException("Zip Path Traversal blocked: $name")
                            }

                            if (entry.isDirectory) {
                                destFile.mkdirs()
                            } else {
                                destFile.parentFile?.mkdirs()
                                BufferedOutputStream(FileOutputStream(destFile), ZIP_BUFFER_SIZE).use { bos ->
                                    var len = zis.read(buffer)
                                    while (len > 0) {
                                        bos.write(buffer, 0, len)
                                        len = zis.read(buffer)
                                    }
                                    bos.flush()
                                }
                                fileCount++
                                val pct = ((readBytes * 100L) / totalBytes).toInt().coerceIn(5, 96)
                                val progJson = JSONObject().apply {
                                    put("slotId", slotId)
                                    put("percent", pct)
                                    put("fileName", name)
                                    put("count", fileCount)
                                }
                                evalHubJs("window.onZipProgress && window.onZipProgress($progJson)")
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }

                if (fileCount == 0) {
                    slotDir.deleteRecursively()
                    throw IllegalStateException("Выбранный файл не является валидным .zip архивом или пуст")
                }

                promoteSingleNestedRoot(slotDir)
                val rawSources = detectRawSources(slotDir)

                val totalSize = computeDirSize(slotDir)
                val resultJson = JSONObject().apply {
                    put("ok", true)
                    put("slotId", slotId)
                    put("fileCount", countFiles(slotDir))
                    put("sizeBytes", totalSize)
                    put("rawSourcesDetected", rawSources.first)
                    put("rawSourcesHint", rawSources.second)
                    put("hasIndexHtml", File(slotDir, "index.html").exists())
                }
                evalHubJs("window.onZipComplete && window.onZipComplete($resultJson)")
            } catch (t: Throwable) {
                val errJson = JSONObject().apply {
                    put("ok", false)
                    put("slotId", slotId)
                    put("error", t.message ?: "Ошибка распаковки ZIP")
                }
                evalHubJs("window.onZipComplete && window.onZipComplete($errJson)")
            }
        }
    }

    private fun promoteSingleNestedRoot(slotDir: File) {
        repeat(2) {
            if (File(slotDir, "index.html").exists()) return
            val children = slotDir.listFiles()?.filter {
                it.name != "__MACOSX" && it.name != ".DS_Store" && it.name != "_backups"
            } ?: return
            val dirToPromote = when {
                children.size == 1 && children[0].isDirectory -> children[0]
                else -> children.firstOrNull { it.isDirectory && it.name == "dist" && File(it, "index.html").exists() }
            } ?: return

            val tempDir = File(slotDir.parentFile, "${slotDir.name}_promote_${System.nanoTime()}")
            if (!dirToPromote.renameTo(tempDir)) {
                dirToPromote.copyRecursively(tempDir, overwrite = true)
            }
            slotDir.deleteRecursively()
            if (!tempDir.renameTo(slotDir)) {
                tempDir.copyRecursively(slotDir, overwrite = true)
                tempDir.deleteRecursively()
            }
        }
    }

    private fun unwrapSingleTopFolder(slotDir: File) {
        val children = slotDir.listFiles()?.filter {
            it.name != "__MACOSX" && it.name != ".DS_Store" && it.name != "_backups"
        } ?: return
        if (children.size == 1 && children[0].isDirectory) {
            val topDir = children[0]
            val tempDir = File(slotDir.parentFile, "${slotDir.name}_unwrap_${System.nanoTime()}")
            if (!topDir.renameTo(tempDir)) {
                topDir.copyRecursively(tempDir, overwrite = true)
            }
            slotDir.deleteRecursively()
            if (!tempDir.renameTo(slotDir)) {
                tempDir.copyRecursively(slotDir, overwrite = true)
                tempDir.deleteRecursively()
            }
        }
    }

    private fun detectRawSources(slotDir: File): Pair<Boolean, String> {
        val hasViteOrPkg = File(slotDir, "vite.config.ts").exists() ||
            File(slotDir, "vite.config.js").exists() ||
            File(slotDir, "package.json").exists()
        val assetsDir = File(slotDir, "assets")
        val hasCompiledBundles = assetsDir.exists() && (assetsDir.listFiles()?.any {
            it.extension.equals("js", ignoreCase = true) || it.extension.equals("mjs", ignoreCase = true)
        } == true)
        val indexFile = File(slotDir, "index.html")
        val indexRefsRawTs = if (indexFile.exists()) {
            val txt = indexFile.readText()
            txt.contains("/src/main.ts") || txt.contains("/src/main.tsx") || txt.contains("./src/main.")
        } else false

        return if ((hasViteOrPkg && !hasCompiledBundles) || indexRefsRawTs) {
            true to "Загружены сырые исходники (vite.config.ts / package.json) без скомпилированного бандла в assets/. Соберите проект: npm install && npm run build, затем упакуйте содержимое папки dist/ в ZIP."
        } else {
            false to ""
        }
    }

    private fun queryUriSize(uri: Uri): Long {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0) cursor.getLong(idx) else 1024L * 1024L
                } else 1024L * 1024L
            } ?: (1024L * 1024L)
        } catch (_: Throwable) {
            1024L * 1024L
        }
    }

    private fun computeDirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        dir.walkTopDown().forEach {
            if (it.isFile && !it.absolutePath.contains("${File.separator}_backups${File.separator}")) {
                sum += it.length()
            }
        }
        return sum
    }

    private fun countFiles(dir: File): Int {
        if (!dir.exists()) return 0
        return dir.walkTopDown().count {
            it.isFile && !it.absolutePath.contains("${File.separator}_backups${File.separator}")
        }
    }

    private fun mimeTypeFor(path: String): String {
        val ext = path.substringAfterLast('.', "").lowercase(Locale.US)
        return when (ext) {
            "html", "htm" -> "text/html"
            "js", "mjs", "cjs", "jsx" -> "application/javascript"
            "ts", "tsx", "glsl", "vert", "frag", "wgsl", "txt", "md", "yml", "yaml", "toml", "scss" -> "text/plain"
            "css" -> "text/css"
            "wasm" -> "application/wasm"
            "glb" -> "model/gltf-binary"
            "gltf" -> "model/gltf+json"
            "obj" -> "text/plain"
            "bin" -> "application/octet-stream"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            "mp3" -> "audio/mpeg"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "json" -> "application/json"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            else -> "application/octet-stream"
        }
    }

    private fun exportSlotToUri(slotId: String, destUri: Uri) {
        ioScope.launch {
            try {
                val baseDir = if (slotId == "official") {
                    File(filesDir, "official_cache")
                } else {
                    File(File(filesDir, "builds"), slotId)
                }
                if (!baseDir.exists()) throw IllegalStateException("Слот пуст")
                val basePath = baseDir.canonicalPath
                val buffer = ByteArray(ZIP_BUFFER_SIZE)
                var count = 0
                contentResolver.openOutputStream(destUri)?.use { rawOut ->
                    ZipOutputStream(BufferedOutputStream(rawOut, ZIP_BUFFER_SIZE)).use { zos ->
                        baseDir.walkTopDown()
                            .filter { it.isFile && !it.canonicalPath.contains("${File.separator}_backups${File.separator}") }
                            .forEach { file ->
                                val rel = file.canonicalPath.removePrefix(basePath)
                                    .trimStart(File.separatorChar)
                                    .replace(File.separatorChar, '/')
                                zos.putNextEntry(ZipEntry(rel))
                                BufferedInputStream(FileInputStream(file), ZIP_BUFFER_SIZE).use { bis ->
                                    var len = bis.read(buffer)
                                    while (len > 0) {
                                        zos.write(buffer, 0, len)
                                        len = bis.read(buffer)
                                    }
                                }
                                zos.closeEntry()
                                count++
                            }
                    }
                } ?: throw IllegalStateException("Не удалось открыть файл для записи")

                val res = JSONObject().apply {
                    put("ok", true)
                    put("slotId", slotId)
                    put("fileCount", count)
                }
                evalHubJs("window.onExportZipComplete && window.onExportZipComplete($res)")
            } catch (t: Throwable) {
                val err = JSONObject().apply {
                    put("ok", false)
                    put("slotId", slotId)
                    put("error", t.message ?: "Ошибка экспорта ZIP")
                }
                evalHubJs("window.onExportZipComplete && window.onExportZipComplete($err)")
            }
        }
    }

    private fun buildCorsResponse(file: File): WebResourceResponse {
        val mime = mimeTypeFor(file.name)
        val encoding = if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json" || mime == "image/svg+xml") "utf-8" else null
        return WebResourceResponse(
            mime,
            encoding,
            200,
            "OK",
            CORS_HEADERS,
            BufferedInputStream(FileInputStream(file), ZIP_BUFFER_SIZE)
        )
    }

    private inner class BuildsPathHandler(private val buildsRoot: File) : WebViewAssetLoader.PathHandler {
        override fun handle(path: String): WebResourceResponse? {
            return try {
                val clean = path.trimStart('/').substringBefore('?').substringBefore('#')
                val target = File(buildsRoot, clean)
                val canonicalRoot = buildsRoot.canonicalPath
                val canonicalTarget = target.canonicalPath
                if (!canonicalTarget.startsWith(canonicalRoot + File.separator)) {
                    return null
                }
                if (!target.exists() || !target.isFile) {
                    return null
                }
                buildCorsResponse(target)
            } catch (_: Throwable) {
                null
            }
        }
    }

    private inner class HubWebViewClient : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest
        ): WebResourceResponse? {
            return hubAssetLoader.shouldInterceptRequest(request.url)
        }
    }

    private inner class GameWebViewClient : WebViewClient() {
        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            if (url == "about:blank") return
            gamePageLoadedAtMs = System.currentTimeMillis()
            zeroFpsSinceMs = 0L
            freezeAlertShown = false
            view.evaluateJavascript(buildGameInjectionScript(), null)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            super.onPageFinished(view, url)
            if (url == "about:blank") return
            view.evaluateJavascript(buildGameInjectionScript(), null)
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError
        ) {
            if (request.isForMainFrame && request.url.toString() != "about:blank") {
                forwardGameLog(
                    "error",
                    "Ошибка загрузки (${error.errorCode}): ${error.description}",
                    request.url.toString(),
                    0
                )
            }
        }

        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest
        ): WebResourceResponse? {
            val url = request.url
            val urlStr = url.toString()

            val slot = activeSlotId
            if (slot != null && slot != "official" && url.host == "appassets.androidplatform.net") {
                val reqPath = (url.path ?: "").substringBefore('?').substringBefore('#')
                if (!reqPath.startsWith("/build/") && !reqPath.startsWith("/assets/www/")) {
                    val rel = reqPath.trimStart('/')
                    val localFile = File(File(filesDir, "builds/$slot"), rel)
                    if (localFile.exists() && localFile.isFile) {
                        return buildCorsResponse(localFile)
                    }
                }
                return gameAssetLoader.shouldInterceptRequest(url)
            }

            if (slot == "official" && (urlStr.startsWith(OFFICIAL_GAME_URL) || urlStr == OFFICIAL_GAME_URL.trimEnd('/'))) {
                val relPath = urlStr.removePrefix(OFFICIAL_GAME_URL)
                    .removePrefix(OFFICIAL_GAME_URL.trimEnd('/'))
                    .trimStart('/')
                    .substringBefore('?')
                    .substringBefore('#')
                    .ifEmpty { "index.html" }
                    .let { if (it.endsWith("/")) "${it}index.html" else it }

                val cacheDir = File(filesDir, "official_cache")
                val cachedFile = File(cacheDir, relPath)
                val isStaticAsset = relPath != "index.html" && !relPath.endsWith(".html")
                if (cachedFile.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator) && cachedFile.exists() && cachedFile.isFile && cachedFile.length() > 0) {
                    if (!isNetworkAvailable() || (currentFastCacheFirst && isStaticAsset)) {
                        return buildCorsResponse(cachedFile)
                    }
                }

                if (isNetworkAvailable() && request.method.equals("GET", ignoreCase = true)) {
                    try {
                        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                            connectTimeout = if (isStaticAsset) 5000 else 2500
                            readTimeout = if (isStaticAsset) 10000 else 4000
                            requestMethod = "GET"
                        }
                        if (conn.responseCode in 200..299) {
                            val bytes = conn.inputStream.readBytes()
                            cachedFile.parentFile?.mkdirs()
                            FileOutputStream(cachedFile).use { it.write(bytes) }
                            val mime = mimeTypeFor(cachedFile.name)
                            val encoding = if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json") "utf-8" else null
                            return WebResourceResponse(mime, encoding, 200, "OK", CORS_HEADERS, ByteArrayInputStream(bytes))
                        }
                    } catch (_: Throwable) {
                        if (cachedFile.exists() && cachedFile.isFile) {
                            return buildCorsResponse(cachedFile)
                        }
                    }
                }
            }

            return gameAssetLoader.shouldInterceptRequest(url)
        }
    }

    inner class CowballGameBridge {
        @JavascriptInterface
        fun reportFps(fps: Int, frameTimeMs: Int) {
            reportTelemetry(fps, frameTimeMs, lastDynDprPct, lastOnePercentLow)
        }

        @JavascriptInterface
        fun reportTelemetry(fps: Int, frameTimeMs: Int, dynDprPct: Int, onePercentLow: Int) {
            lastFps = fps
            lastFrameTimeMs = frameTimeMs
            lastDynDprPct = dynDprPct
            lastOnePercentLow = onePercentLow
            val now = System.currentTimeMillis()
            if (fps == 0 && gamePageLoadedAtMs > 0 && now - gamePageLoadedAtMs > 4500L) {
                if (zeroFpsSinceMs == 0L) zeroFpsSinceMs = now
                if (currentAutoCrashBanner && now - zeroFpsSinceMs > 3000L && !freezeAlertShown) {
                    freezeAlertShown = true
                    mainHandler.post {
                        crashBannerText.text = "⚠️ Зависание (0 FPS) — Открыть AI-Отладчик"
                        crashBanner.visibility = View.VISIBLE
                        crashBanner.bringToFront()
                    }
                }
            } else {
                zeroFpsSinceMs = 0L
            }

            mainHandler.post {
                val dprSuffix = if (dynDprPct < 100) " • ${dynDprPct}%" else ""
                boosterPill.text = "⚡ $fps FPS$dprSuffix"
                val fpsColor = when {
                    fps >= 50 -> Color.parseColor("#A6F4C5")
                    fps >= 30 -> Color.parseColor("#FFD573")
                    else -> Color.parseColor("#FFB4AB")
                }
                boosterPill.setTextColor(fpsColor)
            }
            if (isBoosterOpen) {
                evalHubJs("window.onBoosterTelemetry && window.onBoosterTelemetry($fps, $frameTimeMs, $dynDprPct, $onePercentLow)")
            }
        }

        @JavascriptInterface
        fun reportLog(level: String, message: String, file: String, line: Int) {
            forwardGameLog(level, message, file, line)
        }

        @JavascriptInterface
        fun vibrate(intensity: String) {
            if (!currentHaptics) return
            triggerNativeVibration(intensity)
        }
    }

    private fun triggerNativeVibration(intensity: String) {
        val factor = when (currentHapticStrength) {
            "soft" -> 0.55f
            "strong" -> 1.45f
            else -> 1.0f
        }
        val baseDur = when (intensity) {
            "heavy" -> 50L
            "error" -> 85L
            else -> 18L
        }
        val durationMs = (baseDur * factor).toLong().coerceIn(8L, 140L)
        val baseAmp = when (intensity) {
            "heavy" -> 200
            "error" -> 255
            else -> 85
        }
        val amp = (baseAmp * factor).toInt().coerceIn(30, 255)
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, amp))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(durationMs)
            }
        } catch (_: Throwable) {
        }
    }

    inner class CowballNative {

        @JavascriptInterface
        fun getDefaultApiKey(): String {
            val key = BuildConfig.GEMINI_API_KEY.trim()
            return if (key.isNotEmpty() && key != "MY_GEMINI_API_KEY") key else ""
        }

        @JavascriptInterface
        fun getDeviceCapabilities(): String {
            return JSONObject().apply {
                put("refreshRateHz", detectedRefreshRateHz)
                put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
                put("androidSdk", Build.VERSION.SDK_INT)
            }.toString()
        }

        @JavascriptInterface
        fun pickAndImportZip(slotId: String) {
            mainHandler.post {
                pendingZipSlotId = slotId
                zipPickerLauncher.launch("*/*")
            }
        }

        @JavascriptInterface
        fun getSlotsInfo(): String {
            val arr = JSONArray()
            val buildsRoot = File(filesDir, "builds")
            listOf("slot_a", "slot_b", "slot_c").forEach { id ->
                val dir = File(buildsRoot, id)
                val fCount = countFiles(dir)
                val obj = JSONObject().apply {
                    put("slotId", id)
                    put("exists", dir.exists() && fCount > 0)
                    put("hasIndexHtml", File(dir, "index.html").exists())
                    put("isRepoSource", dir.exists() && detectRawSources(dir).first)
                    put("sizeBytes", computeDirSize(dir))
                    put("fileCount", fCount)
                    put("lastModified", if (dir.exists()) dir.lastModified() else 0L)
                }
                arr.put(obj)
            }
            val officialCache = File(filesDir, "official_cache")
            val res = JSONObject().apply {
                put("slots", arr)
                put("officialCached", File(officialCache, "index.html").exists())
                put("officialCacheSize", computeDirSize(officialCache))
                put("officialCacheFiles", countFiles(officialCache))
                put("officialCacheTime", if (officialCache.exists()) officialCache.lastModified() else 0L)
            }
            return res.toString()
        }

        @JavascriptInterface
        fun deleteSlot(slotId: String): String {
            val dir = File(File(filesDir, "builds"), slotId)
            val deleted = if (dir.exists()) dir.deleteRecursively() else true
            return JSONObject().apply { put("ok", deleted) }.toString()
        }

        @JavascriptInterface
        fun listBuildFiles(slotId: String): String {
            val baseDir = if (slotId == "official") {
                File(filesDir, "official_cache")
            } else {
                File(File(filesDir, "builds"), slotId)
            }
            val list = JSONArray()
            if (baseDir.exists()) {
                val basePath = baseDir.canonicalPath
                baseDir.walkTopDown()
                    .filter { it.isFile && !it.canonicalPath.contains("${File.separator}_backups${File.separator}") }
                    .sortedBy { it.canonicalPath }
                    .forEach { file ->
                        val rel = file.canonicalPath.removePrefix(basePath).trimStart(File.separatorChar)
                            .replace(File.separatorChar, '/')
                        val backupFile = File(File(baseDir, "_backups"), "$rel.bak")
                        list.put(JSONObject().apply {
                            put("path", rel)
                            put("name", file.name)
                            put("size", file.length())
                            put("hasBackup", backupFile.exists())
                        })
                    }
            }
            return list.toString()
        }

        @JavascriptInterface
        fun readBuildFile(slotId: String, relativePath: String): String {
            return try {
                val baseDir = if (slotId == "official") {
                    File(filesDir, "official_cache")
                } else {
                    File(File(filesDir, "builds"), slotId)
                }
                val target = File(baseDir, relativePath)
                if (!target.canonicalPath.startsWith(baseDir.canonicalPath + File.separator)) {
                    throw SecurityException("Invalid path")
                }
                val content = target.readText(Charsets.UTF_8)
                JSONObject().apply {
                    put("ok", true)
                    put("content", content)
                }.toString()
            } catch (t: Throwable) {
                JSONObject().apply {
                    put("ok", false)
                    put("error", t.message ?: "Ошибка чтения файла")
                }.toString()
            }
        }

        @JavascriptInterface
        fun writeBuildFile(slotId: String, relativePath: String, content: String): String {
            return try {
                val baseDir = if (slotId == "official") {
                    File(filesDir, "official_cache")
                } else {
                    File(File(filesDir, "builds"), slotId)
                }
                val target = File(baseDir, relativePath)
                if (!target.canonicalPath.startsWith(baseDir.canonicalPath + File.separator)) {
                    throw SecurityException("Invalid path")
                }
                val backupDir = File(baseDir, "_backups")
                val backupFile = File(backupDir, "$relativePath.bak")
                if (target.exists()) {
                    backupFile.parentFile?.mkdirs()
                    target.copyTo(backupFile, overwrite = true)
                }
                target.parentFile?.mkdirs()
                target.writeText(content, Charsets.UTF_8)
                JSONObject().apply {
                    put("ok", true)
                    put("hasBackup", backupFile.exists())
                }.toString()
            } catch (t: Throwable) {
                JSONObject().apply {
                    put("ok", false)
                    put("error", t.message ?: "Ошибка записи файла")
                }.toString()
            }
        }

        @JavascriptInterface
        fun restoreBackup(slotId: String, relativePath: String): String {
            return try {
                val baseDir = if (slotId == "official") {
                    File(filesDir, "official_cache")
                } else {
                    File(File(filesDir, "builds"), slotId)
                }
                val target = File(baseDir, relativePath)
                val backupFile = File(File(baseDir, "_backups"), "$relativePath.bak")
                if (!target.canonicalPath.startsWith(baseDir.canonicalPath + File.separator)) {
                    throw SecurityException("Invalid path")
                }
                if (!backupFile.exists()) {
                    return JSONObject().apply {
                        put("ok", false)
                        put("error", "Резервная копия не найдена")
                    }.toString()
                }
                val restored = backupFile.readText(Charsets.UTF_8)
                target.writeText(restored, Charsets.UTF_8)
                JSONObject().apply {
                    put("ok", true)
                    put("content", restored)
                }.toString()
            } catch (t: Throwable) {
                JSONObject().apply {
                    put("ok", false)
                    put("error", t.message ?: "Ошибка отката")
                }.toString()
            }
        }

        @JavascriptInterface
        fun deleteBuildFile(slotId: String, relativePath: String): String {
            return try {
                val baseDir = if (slotId == "official") {
                    File(filesDir, "official_cache")
                } else {
                    File(File(filesDir, "builds"), slotId)
                }
                val target = File(baseDir, relativePath)
                if (!target.canonicalPath.startsWith(baseDir.canonicalPath + File.separator)) {
                    throw SecurityException("Invalid path")
                }
                if (target.exists()) {
                    val backupFile = File(File(baseDir, "_backups"), "$relativePath.bak")
                    backupFile.parentFile?.mkdirs()
                    target.copyTo(backupFile, overwrite = true)
                    target.delete()
                }
                JSONObject().apply { put("ok", true) }.toString()
            } catch (t: Throwable) {
                JSONObject().apply {
                    put("ok", false)
                    put("error", t.message ?: "Ошибка удаления файла")
                }.toString()
            }
        }

        @JavascriptInterface
        fun exportSlotZip(slotId: String) {
            mainHandler.post {
                pendingExportSlotId = slotId
                zipExportLauncher.launch("cowball_${slotId}.zip")
            }
        }

        @JavascriptInterface
        fun evalInGame(jsCode: String) {
            mainHandler.post {
                if (!isInGameMode) {
                    val err = JSONObject().apply {
                        put("ok", false)
                        put("result", "Игра не запущена — запустите матч для live-консоли.")
                    }
                    evalHubJs("window.onGameEvalResult && window.onGameEvalResult($err)")
                    return@post
                }
                val wrapped = """
                    (function() {
                        try {
                            var r = eval(${JSONObject.quote(jsCode)});
                            if (typeof r === 'undefined') return 'undefined';
                            if (typeof r === 'object') return JSON.stringify(r, null, 2);
                            return String(r);
                        } catch (e) {
                            return 'Error: ' + (e && e.message ? e.message : String(e));
                        }
                    })();
                """.trimIndent()
                gameWebView.evaluateJavascript(wrapped) { raw ->
                    val payload = JSONObject().apply {
                        put("ok", true)
                        put("result", raw ?: "null")
                    }
                    evalHubJs("window.onGameEvalResult && window.onGameEvalResult($payload)")
                }
            }
        }

        @JavascriptInterface
        fun toggleGameMuteLive(muted: Boolean) {
            currentMuteAudio = muted
            mainHandler.post {
                if (isInGameMode) {
                    val js = "document.querySelectorAll('audio, video').forEach(function(m){ m.muted = $muted; });"
                    gameWebView.evaluateJavascript(js, null)
                }
            }
        }

        @JavascriptInterface
        fun setOverlayAccentColor(hexColor: String) {
            mainHandler.post {
                try {
                    val color = Color.parseColor(hexColor)
                    (fixErrorPill.background as? GradientDrawable)?.setColor(color)
                } catch (_: Throwable) {
                }
            }
        }

        @JavascriptInterface
        fun setGameGraphicsLive(filterMode: String) {
            currentGfxFilter = filterMode
            mainHandler.post {
                if (isInGameMode) {
                    gameWebView.evaluateJavascript(
                        "window.__cowballApplyGfxFilter && window.__cowballApplyGfxFilter(${JSONObject.quote(filterMode)})",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun setDynamicResLive(enabled: Boolean) {
            currentAutoDynamicRes = enabled
            mainHandler.post {
                if (isInGameMode) {
                    gameWebView.evaluateJavascript(
                        "window.__cowballSetDynamicRes && window.__cowballSetDynamicRes($enabled)",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun setVignetteLive(enabled: Boolean) {
            currentVignette = enabled
            mainHandler.post {
                if (isInGameMode) {
                    gameWebView.evaluateJavascript(
                        "window.__cowballSetVignette && window.__cowballSetVignette($enabled)",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun setAdvancedModeLive(enabled: Boolean) {
            currentAdvancedMode = enabled
            mainHandler.post {
                if (::fixErrorPill.isInitialized) {
                    fixErrorPill.visibility = if (enabled) View.VISIBLE else View.GONE
                }
            }
        }

        @JavascriptInterface
        fun runGameDiagnostics() {
            mainHandler.post {
                if (!isInGameMode) {
                    evalHubJs("window.onGameDiagnosticsResult && window.onGameDiagnosticsResult({\"ok\":false})")
                    return@post
                }
                gameWebView.evaluateJavascript("window.__cowballGetPerfSnapshot && window.__cowballGetPerfSnapshot()") { raw ->
                    val safe = if (raw != null && raw != "null") raw else "\"{}\""
                    evalHubJs("window.onGameDiagnosticsResult && window.onGameDiagnosticsResult($safe)")
                }
            }
        }

        @JavascriptInterface
        fun getRecentScreenshots(): String {
            val arr = JSONArray()
            val dir = File(filesDir, "screenshots")
            if (dir.exists()) {
                dir.listFiles()
                    ?.filter { it.isFile && it.name.endsWith(".jpg") }
                    ?.sortedByDescending { it.lastModified() }
                    ?.take(10)
                    ?.forEach { file ->
                        try {
                            val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                            val metaFile = File(dir, file.name.removeSuffix(".jpg") + ".json")
                            val meta = if (metaFile.exists()) {
                                try { JSONObject(metaFile.readText()) } catch (_: Throwable) { JSONObject() }
                            } else JSONObject()
                            arr.put(JSONObject().apply {
                                put("name", file.name)
                                put("time", file.lastModified())
                                put("dataUrl", "data:image/jpeg;base64,$b64")
                                put("fps", meta.optInt("fps", 0))
                                put("low1", meta.optInt("low1", 0))
                                put("frameMs", meta.optInt("frameMs", 0))
                                put("dprPct", meta.optInt("dprPct", 100))
                                put("filter", meta.optString("filter", "standard"))
                                put("aniso", meta.optInt("aniso", 4))
                                put("slot", meta.optString("slot", ""))
                                put("ramMb", meta.optInt("ramMb", 0))
                            })
                        } catch (_: Throwable) {}
                    }
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun deleteScreenshot(fileName: String): String {
            val dir = File(filesDir, "screenshots")
            val safeName = File(fileName).name
            var deleted = false
            if (safeName.endsWith(".jpg")) {
                val jpg = File(dir, safeName)
                val meta = File(dir, safeName.removeSuffix(".jpg") + ".json")
                if (jpg.canonicalPath.startsWith(dir.canonicalPath + File.separator)) {
                    deleted = jpg.delete()
                    meta.delete()
                }
            }
            return JSONObject().apply { put("ok", deleted) }.toString()
        }

        @JavascriptInterface
        fun launchGame(slotId: String, configJson: String) {
            try {
                val cfg = JSONObject(configJson)
                currentPreset = cfg.optString("preset", "balanced")
                currentUiScale = cfg.optString("uiScale", "1.0")
                currentHaptics = cfg.optBoolean("haptics", true)
                currentGamepad = cfg.optBoolean("gamepad", true)
                currentDprScale = cfg.optString("dprScale", "auto")
                currentFpsLimit = cfg.optInt("fpsLimit", 0)
                currentAntialias = cfg.optBoolean("antialias", true)
                currentHapticStrength = cfg.optString("hapticStrength", "medium")
                currentMuteAudio = cfg.optBoolean("muteAudio", false)
                currentAutoCrashBanner = cfg.optBoolean("autoCrashBanner", true)
                currentBackGuard = cfg.optBoolean("backGuard", true)
                currentAutoFadeHud = cfg.optBoolean("autoFadeHud", true)
                currentGfxFilter = cfg.optString("gfxFilter", "standard")
                currentAutoDynamicRes = cfg.optBoolean("autoDynamicRes", true)
                currentAnisoLevel = cfg.optInt("anisoLevel", 4)
                currentVignette = cfg.optBoolean("vignette", false)
                currentFastCacheFirst = cfg.optBoolean("fastCacheFirst", true)
                currentAdvancedMode = cfg.optBoolean("advancedMode", false)
            } catch (_: Throwable) {
            }

            mainHandler.post {
                activeSlotId = slotId
                isInGameMode = true
                isBoosterOpen = false
                isIdeOverlayOpen = false
                gameSessionStartMs = System.currentTimeMillis()
                lastFps = 60
                crashBanner.visibility = View.GONE
                hubWebView.visibility = View.GONE
                gameWebView.visibility = View.VISIBLE
                gameWebView.onResume()
                boosterPill.text = "⚡ 60 FPS"
                fixErrorPill.visibility = if (currentAdvancedMode) View.VISIBLE else View.GONE
                boosterBar.alpha = 1f
                boosterBar.visibility = View.VISIBLE
                boosterBar.bringToFront()
                scheduleHudAutoFade()

                val targetUrl = if (slotId == "official") {
                    OFFICIAL_GAME_URL
                } else {
                    "${BUILD_BASE_URL}${slotId}/index.html"
                }
                gameWebView.loadUrl(targetUrl)
            }
        }

        @JavascriptInterface
        fun clearOfficialCache(): String {
            val cacheDir = File(filesDir, "official_cache")
            val ok = if (cacheDir.exists()) cacheDir.deleteRecursively() else true
            return JSONObject().apply { put("ok", ok) }.toString()
        }

        @JavascriptInterface
        fun enterIdeFromBooster() {
            mainHandler.post {
                isBoosterOpen = false
                isIdeOverlayOpen = true
                hubWebView.setBackgroundColor(Color.parseColor("#0F1114"))
            }
        }

        @JavascriptInterface
        fun restartGame() {
            mainHandler.post {
                if (isInGameMode) {
                    closeBoosterOverlayInternal()
                    gameWebView.reload()
                }
            }
        }

        @JavascriptInterface
        fun exitToHub() {
            exitToHubInternal()
        }

        @JavascriptInterface
        fun closeBoosterOverlay() {
            closeBoosterOverlayInternal()
        }

        @JavascriptInterface
        fun clearRam(): String {
            mainHandler.post {
                gameWebView.clearCache(false)
                System.gc()
                Runtime.getRuntime().gc()
            }
            return getTelemetry()
        }

        @JavascriptInterface
        fun takeScreenshot() {
            mainHandler.post {
                val wasBooster = isBoosterOpen
                if (wasBooster) {
                    hubWebView.visibility = View.INVISIBLE
                }
                mainHandler.postDelayed({
                    captureAndSaveScreenshot(restoreBooster = wasBooster)
                }, 80L)
            }
        }

        @JavascriptInterface
        fun getTelemetry(): String {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)

            val runtime = Runtime.getRuntime()
            val appUsedMb = ((runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)).toInt()
            val totalSysMb = (memInfo.totalMem / (1024L * 1024L)).toInt()
            val availSysMb = (memInfo.availMem / (1024L * 1024L)).toInt()

            val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tempDeci = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 320) ?: 320
            val tempC = tempDeci / 10.0

            val sessionSec = if (gameSessionStartMs > 0L) {
                ((System.currentTimeMillis() - gameSessionStartMs) / 1000L).toInt()
            } else 0

            return JSONObject().apply {
                put("fps", lastFps)
                put("low1", lastOnePercentLow)
                put("frameMs", lastFrameTimeMs)
                put("dynDprPct", lastDynDprPct)
                put("appRamMb", appUsedMb)
                put("sysAvailMb", availSysMb)
                put("sysTotalMb", totalSysMb)
                put("batteryTempC", tempC)
                put("sessionSec", sessionSec)
            }.toString()
        }

        @JavascriptInterface
        fun vibrate(intensity: String) {
            if (currentHaptics) {
                triggerNativeVibration(intensity)
            }
        }

        @JavascriptInterface
        fun savePreference(key: String, value: String) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(key, value)
                .apply()
        }

        @JavascriptInterface
        fun loadPreference(key: String): String {
            return getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(key, "") ?: ""
        }

        @JavascriptInterface
        fun setGamepadTesterActive(active: Boolean) {
            gamepadTesterActive = active
        }

        @JavascriptInterface
        fun cacheOfficialGame() {
            ioScope.launch {
                val cacheDir = File(filesDir, "official_cache")
                cacheDir.mkdirs()
                try {
                    val indexBytes = downloadBytes(OFFICIAL_GAME_URL)
                        ?: throw IllegalStateException("Не удалось скачать index.html с GitHub Pages")
                    File(cacheDir, "index.html").writeBytes(indexBytes)
                    val html = String(indexBytes, Charsets.UTF_8)

                    val assetRegex = Regex("""(?:src|href)=["']([^"']+)["']""")
                    val targets = mutableSetOf<String>()
                    assetRegex.findAll(html).forEach { match ->
                        val ref = match.groupValues[1]
                        if (!ref.startsWith("http") && !ref.startsWith("data:") && !ref.startsWith("#")) {
                            targets.add(ref.trimStart('/', '.').trimStart('/'))
                        }
                    }

                    val allTargets = targets.toList()
                    val downloaded = mutableSetOf<String>()
                    var done = 0
                    val total = (allTargets.size + 1).coerceAtLeast(1)

                    for (rel in allTargets) {
                        if (!downloaded.add(rel)) continue
                        val fullUrl = OFFICIAL_GAME_URL + rel
                        val bytes = downloadBytes(fullUrl)
                        if (bytes != null) {
                            val outFile = File(cacheDir, rel)
                            if (outFile.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator)) {
                                outFile.parentFile?.mkdirs()
                                outFile.writeBytes(bytes)
                                if (rel.endsWith(".js") || rel.endsWith(".mjs") || rel.endsWith(".css")) {
                                    val jsText = String(bytes, Charsets.UTF_8)
                                    val extraRegex = Regex("""["']([^"']+\.(?:js|mjs|glb|gltf|png|jpg|webp|svg|hdr|mp3|ogg|wav|wasm|json|css|woff2?|ttf))["']""")
                                    extraRegex.findAll(jsText).forEach { m ->
                                        val sub = m.groupValues[1].trimStart('/', '.').trimStart('/')
                                        if (!sub.startsWith("http") && sub.length < 120 && downloaded.add(sub)) {
                                            downloadBytes(OFFICIAL_GAME_URL + sub)?.let { subBytes ->
                                                val subFile = File(cacheDir, sub)
                                                if (subFile.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator)) {
                                                    subFile.parentFile?.mkdirs()
                                                    subFile.writeBytes(subBytes)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        done++
                        val pct = ((done * 100) / total).coerceIn(10, 99)
                        evalHubJs("window.onOfficialCacheProgress && window.onOfficialCacheProgress($pct, ${JSONObject.quote(rel)})")
                    }

                    val okObj = JSONObject().apply {
                        put("ok", true)
                        put("sizeBytes", computeDirSize(cacheDir))
                        put("fileCount", countFiles(cacheDir))
                    }
                    evalHubJs("window.onOfficialCacheComplete && window.onOfficialCacheComplete($okObj)")
                } catch (t: Throwable) {
                    val errObj = JSONObject().apply {
                        put("ok", false)
                        put("error", t.message ?: "Ошибка кэширования")
                    }
                    evalHubJs("window.onOfficialCacheComplete && window.onOfficialCacheComplete($errObj)")
                }
            }
        }

        @JavascriptInterface
        fun downloadGithubRepo(repoSlugOrUrl: String, slotIdRaw: String) {
            val slotId = if (slotIdRaw in listOf("slot_a", "slot_b", "slot_c")) slotIdRaw else "slot_a"
            ioScope.launch {
                val cleanSlug = repoSlugOrUrl.trim()
                    .replace(Regex("^https?://github\\.com/"), "")
                    .replace(Regex("\\.git$"), "")
                    .split("/tree/")[0]
                    .split("/blob/")[0]
                    .trim('/')
                    .ifEmpty { "toniov2/cowball" }
                val parts = cleanSlug.split('/').filter { it.isNotBlank() }
                val slug = if (parts.size >= 2) "${parts[0]}/${parts[1]}" else "toniov2/cowball"

                try {
                    val startProg = JSONObject().apply {
                        put("slotId", slotId)
                        put("percent", 8)
                        put("phase", "Подключение к GitHub ($slug)...")
                        put("fileName", slug)
                        put("count", 0)
                    }
                    evalHubJs("window.onRepoDownloadProgress && window.onRepoDownloadProgress($startProg)")

                    val candidates = listOf(
                        "https://api.github.com/repos/$slug/zipball",
                        "https://codeload.github.com/$slug/zip/refs/heads/main",
                        "https://codeload.github.com/$slug/zip/refs/heads/master"
                    )

                    var openedConn: HttpURLConnection? = null
                    var openedStream: java.io.InputStream? = null
                    var lastErr = "Не удалось подключиться к GitHub"

                    for (cand in candidates) {
                        val res = openRedirectingStream(cand)
                        if (res.first != null && res.second != null) {
                            openedConn = res.first
                            openedStream = res.second
                            break
                        } else if (res.third != null) {
                            lastErr = res.third!!
                        }
                    }

                    val stream = openedStream ?: throw IllegalStateException(lastErr)
                    val buildsRoot = File(filesDir, "builds")
                    val slotDir = File(buildsRoot, slotId)
                    if (slotDir.exists()) slotDir.deleteRecursively()
                    slotDir.mkdirs()

                    var fileCount = 0
                    val buffer = ByteArray(ZIP_BUFFER_SIZE)
                    val dlProg = JSONObject().apply {
                        put("slotId", slotId)
                        put("percent", 20)
                        put("phase", "Скачивание и распаковка архива...")
                        put("fileName", "$slug.zip")
                        put("count", 0)
                    }
                    evalHubJs("window.onRepoDownloadProgress && window.onRepoDownloadProgress($dlProg)")

                    try {
                        ZipInputStream(BufferedInputStream(stream, ZIP_BUFFER_SIZE)).use { zis ->
                            var entry = zis.nextEntry
                            while (entry != null) {
                                val name = entry.name
                                if (!name.startsWith("__MACOSX/") && !name.endsWith(".DS_Store") && !name.contains("/.git/")) {
                                    val destFile = File(slotDir, name)
                                    val canonicalSlot = slotDir.canonicalPath
                                    val canonicalDest = destFile.canonicalPath
                                    if (!canonicalDest.startsWith(canonicalSlot + File.separator) && canonicalDest != canonicalSlot) {
                                        throw SecurityException("Zip Path Traversal blocked: $name")
                                    }
                                    if (entry.isDirectory) {
                                        destFile.mkdirs()
                                    } else {
                                        destFile.parentFile?.mkdirs()
                                        BufferedOutputStream(FileOutputStream(destFile), ZIP_BUFFER_SIZE).use { bos ->
                                            var len = zis.read(buffer)
                                            while (len > 0) {
                                                bos.write(buffer, 0, len)
                                                len = zis.read(buffer)
                                            }
                                            bos.flush()
                                        }
                                        fileCount++
                                        if (fileCount <= 10 || fileCount % 4 == 0) {
                                            val pct = (22 + (fileCount * 2).coerceAtMost(72)).coerceIn(22, 95)
                                            val shortName = name.substringAfter('/')
                                            val prog = JSONObject().apply {
                                                put("slotId", slotId)
                                                put("percent", pct)
                                                put("phase", "Распаковка файлов ($fileCount)...")
                                                put("fileName", shortName)
                                                put("count", fileCount)
                                            }
                                            evalHubJs("window.onRepoDownloadProgress && window.onRepoDownloadProgress($prog)")
                                        }
                                    }
                                }
                                zis.closeEntry()
                                entry = zis.nextEntry
                            }
                        }
                    } finally {
                        try { openedConn?.disconnect() } catch (_: Throwable) {}
                    }

                    if (fileCount == 0) {
                        slotDir.deleteRecursively()
                        throw IllegalStateException("Репозиторий пуст или архив повреждён")
                    }

                    unwrapSingleTopFolder(slotDir)
                    val totalSize = computeDirSize(slotDir)
                    val actualCount = countFiles(slotDir)
                    val rawSources = detectRawSources(slotDir)

                    val okObj = JSONObject().apply {
                        put("ok", true)
                        put("slotId", slotId)
                        put("repo", slug)
                        put("fileCount", actualCount)
                        put("sizeBytes", totalSize)
                        put("hasIndexHtml", File(slotDir, "index.html").exists())
                        put("isRepoSource", rawSources.first)
                    }
                    evalHubJs("window.onRepoDownloadComplete && window.onRepoDownloadComplete($okObj)")
                } catch (t: Throwable) {
                    val errObj = JSONObject().apply {
                        put("ok", false)
                        put("slotId", slotId)
                        put("repo", slug)
                        put("error", t.message ?: "Ошибка скачивания репозитория")
                    }
                    evalHubJs("window.onRepoDownloadComplete && window.onRepoDownloadComplete($errObj)")
                }
            }
        }

        @JavascriptInterface
        fun httpPost(reqId: String, urlStr: String, headersJson: String, bodyStr: String) {
            ioScope.launch {
                try {
                    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 20000
                        readTimeout = 90000
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        val headers = JSONObject(headersJson)
                        val keys = headers.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            setRequestProperty(k, headers.getString(k))
                        }
                    }
                    conn.outputStream.use { os ->
                        os.write(bodyStr.toByteArray(Charsets.UTF_8))
                        os.flush()
                    }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val respText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                    val payload = JSONObject().apply {
                        put("reqId", reqId)
                        put("status", code)
                        put("body", respText)
                    }
                    evalHubJs("window.onNativeHttpResult && window.onNativeHttpResult($payload)")
                } catch (t: Throwable) {
                    val payload = JSONObject().apply {
                        put("reqId", reqId)
                        put("status", 0)
                        put("error", t.message ?: "Network error")
                    }
                    evalHubJs("window.onNativeHttpResult && window.onNativeHttpResult($payload)")
                }
            }
        }

        @JavascriptInterface
        fun httpGet(reqId: String, urlStr: String, headersJson: String) {
            ioScope.launch {
                try {
                    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 15000
                        readTimeout = 30000
                        val headers = JSONObject(headersJson)
                        val keys = headers.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            setRequestProperty(k, headers.getString(k))
                        }
                    }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val respText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                    val payload = JSONObject().apply {
                        put("reqId", reqId)
                        put("status", code)
                        put("body", respText)
                    }
                    evalHubJs("window.onNativeHttpResult && window.onNativeHttpResult($payload)")
                } catch (t: Throwable) {
                    val payload = JSONObject().apply {
                        put("reqId", reqId)
                        put("status", 0)
                        put("error", t.message ?: "Network error")
                    }
                    evalHubJs("window.onNativeHttpResult && window.onNativeHttpResult($payload)")
                }
            }
        }
    }

    private fun openRedirectingStream(startUrl: String): Triple<HttpURLConnection?, java.io.InputStream?, String?> {
        var current = startUrl
        var lastCode = 0
        for (hop in 0..6) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 45000
                requestMethod = "GET"
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Cowball27-Android")
                setRequestProperty("Accept", "application/vnd.github+json, application/zip, */*")
            }
            val code = conn.responseCode
            lastCode = code
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) return Triple(null, null, "Пустой редирект GitHub (HTTP $code)")
                current = URL(URL(current), loc).toString()
                continue
            }
            if (code in 200..299) {
                return Triple(conn, conn.inputStream, null)
            }
            val errMsg = try { conn.errorStream?.bufferedReader()?.readText()?.take(120) } catch (_: Throwable) { null }
            conn.disconnect()
            return Triple(null, null, "GitHub HTTP $code${if (!errMsg.isNullOrBlank()) ": $errMsg" else ""}")
        }
        return Triple(null, null, "Слишком много редиректов GitHub (HTTP $lastCode)")
    }

    private fun downloadBytes(urlStr: String): ByteArray? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 12000
                requestMethod = "GET"
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.readBytes()
            } else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun captureAndSaveScreenshot(restoreBooster: Boolean) {
        val w = gameWebView.width.coerceAtLeast(1)
        val h = gameWebView.height.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

        val saveBlock: (Bitmap) -> Unit = { bmp ->
            ioScope.launch {
                val saved = saveBitmapToGallery(bmp)
                val runtime = Runtime.getRuntime()
                val appUsedMb = ((runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)).toInt()
                val metaObj = JSONObject().apply {
                    put("slot", activeSlotId ?: "official")
                    put("fps", lastFps)
                    put("low1", lastOnePercentLow)
                    put("frameMs", lastFrameTimeMs)
                    put("dprPct", lastDynDprPct)
                    put("filter", currentGfxFilter)
                    put("aniso", if (currentPreset == "eco") 1 else currentAnisoLevel)
                    put("ramMb", appUsedMb)
                }
                val thumbResult = saveScreenshotThumbnail(bmp, metaObj)
                mainHandler.post {
                    if (restoreBooster) {
                        hubWebView.visibility = View.VISIBLE
                    }
                    val payload = JSONObject().apply {
                        put("ok", saved || thumbResult.first.isNotEmpty())
                        put("previewUrl", thumbResult.first)
                        put("name", thumbResult.second)
                        put("fps", lastFps)
                        put("low1", lastOnePercentLow)
                        put("dprPct", lastDynDprPct)
                        put("filter", currentGfxFilter)
                        put("aniso", if (currentPreset == "eco") 1 else currentAnisoLevel)
                    }
                    evalHubJs("window.onScreenshotSaved && window.onScreenshotSaved($payload)")
                    val msg = if (saved) "Сохранено в галерею! (Pictures/Cowball)" else "Скриншот добавлен в галерею хаба"
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val loc = IntArray(2)
            gameWebView.getLocationInWindow(loc)
            val rect = Rect(loc[0], loc[1], loc[0] + w, loc[1] + h)
            try {
                PixelCopy.request(window, rect, bitmap, { copyResult ->
                    if (copyResult == PixelCopy.SUCCESS) {
                        saveBlock(bitmap)
                    } else {
                        val canvas = android.graphics.Canvas(bitmap)
                        gameWebView.draw(canvas)
                        saveBlock(bitmap)
                    }
                }, mainHandler)
            } catch (_: Throwable) {
                val canvas = android.graphics.Canvas(bitmap)
                gameWebView.draw(canvas)
                saveBlock(bitmap)
            }
        } else {
            val canvas = android.graphics.Canvas(bitmap)
            gameWebView.draw(canvas)
            saveBlock(bitmap)
        }
    }

    private fun saveScreenshotThumbnail(bitmap: Bitmap, meta: JSONObject): Pair<String, String> {
        return try {
            val dir = File(filesDir, "screenshots")
            dir.mkdirs()
            val maxW = 540
            val ratio = (maxW.toFloat() / bitmap.width.coerceAtLeast(1)).coerceAtMost(1f)
            val tw = (bitmap.width * ratio).toInt().coerceAtLeast(1)
            val th = (bitmap.height * ratio).toInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(bitmap, tw, th, true)
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 86, baos)
            val bytes = baos.toByteArray()
            val ts = System.currentTimeMillis()
            val fileName = "shot_${ts}.jpg"
            File(dir, fileName).writeBytes(bytes)
            File(dir, "shot_${ts}.json").writeText(meta.toString())
            val oldJpgs = dir.listFiles()?.filter { it.name.endsWith(".jpg") }?.sortedByDescending { it.lastModified() }?.drop(10)
            oldJpgs?.forEach { old ->
                old.delete()
                File(dir, old.name.removeSuffix(".jpg") + ".json").delete()
            }
            ("data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)) to fileName
        } catch (_: Throwable) {
            "" to ""
        }
    }

    private fun saveBitmapToGallery(bitmap: Bitmap): Boolean {
        return try {
            val fileName = "Cowball_${System.currentTimeMillis()}.png"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Cowball")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return false
            contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }
}
