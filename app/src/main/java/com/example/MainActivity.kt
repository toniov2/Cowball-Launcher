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
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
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
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.ZipInputStream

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
    private val hudFadeRunnable = Runnable {
        if (currentAutoFadeHud && isInGameMode && !isBoosterOpen && !isIdeOverlayOpen) {
            boosterBar.animate().alpha(0.55f).setDuration(350).start()
        }
    }

    private var detectedRefreshRateHz: Int = 60
    private var lastFps: Int = 60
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
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createDraggableBoosterBar(): LinearLayout {
        val density = resources.displayMetrics.density
        val bar = LinearLayout(this).apply {
            visibility = View.GONE
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f
                setColor(Color.argb(226, 20, 24, 30))
                setStroke((1.1f * density).toInt(), Color.argb(95, 255, 255, 255))
            }
            elevation = 12 * density
        }

        boosterPill = TextView(this).apply {
            text = "⚡ 60 FPS"
            setTextColor(Color.parseColor("#ECEFF4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding((11 * density).toInt(), (6 * density).toInt(), (10 * density).toInt(), (6 * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f
                setColor(Color.argb(210, 34, 40, 48))
            }
            contentDescription = "Панель Game Booster"
        }

        fixErrorPill = TextView(this).apply {
            text = "🛠️ Фикс"
            setTextColor(Color.parseColor("#062615"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding((11 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())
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
                    bar.animate().alpha(1f).setDuration(120).start()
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
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        onClick()
                    } else {
                        val snapX = if (bar.x + bar.width / 2f < rootContainer.width / 2f) {
                            (12 * density) + cutoutLeftPx
                        } else {
                            (rootContainer.width - bar.width - 12 * density - cutoutRightPx).coerceAtLeast(0f)
                        }
                        bar.animate().x(snapX).setDuration(180).start()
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
        val banner = LinearLayout(this).apply {
            visibility = View.GONE
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((16 * density).toInt(), (9 * density).toInt(), (16 * density).toInt(), (9 * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f
                setColor(Color.argb(242, 24, 28, 35))
                setStroke((1.4f * density).toInt(), Color.parseColor("#FFB4AB"))
            }
            elevation = 16 * density
        }

        crashBannerText = TextView(this).apply {
            text = "⚠️ Обнаружен сбой в коде — Починить через AI"
            setTextColor(Color.parseColor("#FFDAD6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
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

        return """
            (function() {
                if (window.location && window.location.href === 'about:blank') return;
                if (window.__cowballInjected) return;
                window.__cowballInjected = true;
                window.__nativeDpr = window.devicePixelRatio || 1;

                // 1. Preset DPR override
                try {
                    Object.defineProperty(window, 'devicePixelRatio', {
                        configurable: true,
                        get: function() { return $targetDpr; }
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

                // 2. WebGL High-Performance & Low-Latency Context Override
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

                // 4. Touch lock & Safe UI Scale CSS (waits safely for DOM root)
                function injectStyle() {
                    var target = document.head || document.documentElement;
                    if (!target) return false;
                    var style = document.createElement('style');
                    style.textContent = 'html, body, canvas { touch-action: none !important; -webkit-user-select: none !important; user-select: none !important; -webkit-touch-callout: none !important; overscroll-behavior: none !important; } ' +
                        (('$uiScale' !== '1.0') ? 'button, .controls, .touch-controls, #controls, #hud, .hud { zoom: $uiScale; }' : '');
                    target.appendChild(style);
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

                // 7. Live FPS & Frametime Telemetry Loop
                var frames = 0;
                var lastCheck = performance.now();
                var lastFrame = lastCheck;
                var maxFrameMs = 16;
                function tickFps(now) {
                    frames++;
                    var dt = now - lastFrame;
                    if (dt > maxFrameMs) maxFrameMs = dt;
                    lastFrame = now;
                    if (now - lastCheck >= 500) {
                        var fps = Math.round((frames * 1000) / (now - lastCheck));
                        window.CowballGameBridge && window.CowballGameBridge.reportFps(fps, Math.round(maxFrameMs));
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
            "js", "mjs" -> "application/javascript"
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
            "glsl", "vert", "frag", "txt", "md" -> "text/plain"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            else -> "application/octet-stream"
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
                if (cachedFile.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator) && cachedFile.exists() && cachedFile.isFile) {
                    if (!isNetworkAvailable()) {
                        return buildCorsResponse(cachedFile)
                    }
                }

                if (isNetworkAvailable() && request.method.equals("GET", ignoreCase = true)) {
                    try {
                        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 8000
                            readTimeout = 12000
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
            lastFps = fps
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
                boosterPill.text = "⚡ $fps FPS"
            }
            if (isBoosterOpen) {
                evalHubJs("window.onBoosterTelemetry && window.onBoosterTelemetry($fps, $frameTimeMs)")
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
                    var done = 0
                    val total = (allTargets.size + 1).coerceAtLeast(1)

                    for (rel in allTargets) {
                        val fullUrl = OFFICIAL_GAME_URL + rel
                        val bytes = downloadBytes(fullUrl)
                        if (bytes != null) {
                            val outFile = File(cacheDir, rel)
                            if (outFile.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator)) {
                                outFile.parentFile?.mkdirs()
                                outFile.writeBytes(bytes)
                                if (rel.endsWith(".js") || rel.endsWith(".mjs")) {
                                    val jsText = String(bytes, Charsets.UTF_8)
                                    val extraRegex = Regex("""["']([^"']+\.(?:glb|gltf|png|jpg|webp|mp3|ogg|wav|wasm|json|css))["']""")
                                    extraRegex.findAll(jsText).forEach { m ->
                                        val sub = m.groupValues[1].trimStart('/', '.').trimStart('/')
                                        if (!sub.startsWith("http") && sub.length < 120) {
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
                mainHandler.post {
                    if (restoreBooster) {
                        hubWebView.visibility = View.VISIBLE
                    }
                    val msg = if (saved) "Сохранено в галерею! (Pictures/Cowball)" else "Не удалось сохранить скриншот"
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
