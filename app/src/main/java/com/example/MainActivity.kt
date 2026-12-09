package com.example

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ComponentCallbacks2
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
import android.os.PerformanceHintManager
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.util.LruCache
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class MainActivity : ComponentActivity() {

    companion object {
        const val OFFICIAL_GAME_URL = "https://toniov2.github.io/cowball/"
        const val HUB_URL = "https://appassets.androidplatform.net/assets/www/index.html"
        const val BUILD_BASE_URL = "https://appassets.androidplatform.net/build/"
        const val PREFS_NAME = "cowball_hub_prefs"
        private const val ZIP_BUFFER_SIZE = 131072
        private const val RAM_CACHE_MAX_BYTES = 24 * 1024 * 1024
        private const val RAM_CACHE_SINGLE_FILE_LIMIT = 4 * 1024 * 1024
        private val CORS_HEADERS = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, OPTIONS",
            "Cache-Control" to "no-store"
        )
        private val IMMUTABLE_CORS_HEADERS = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, OPTIONS",
            "Cache-Control" to "public, max-age=31536000, immutable"
        )
    }

    private data class CachedWebAsset(
        val mime: String,
        val encoding: String?,
        val bytes: ByteArray,
        val immutable: Boolean
    )

    private val ramAssetCache = object : LruCache<String, CachedWebAsset>(RAM_CACHE_MAX_BYTES) {
        override fun sizeOf(key: String, value: CachedWebAsset): Int = value.bytes.size.coerceAtLeast(1)
    }
    private val ramCacheKeys = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private val ioThreadIdx = AtomicInteger(0)
    private val ioExecutor = Executors.newFixedThreadPool(
        (Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2).coerceIn(4, 10)
    ) { runnable ->
        Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            } catch (_: Throwable) {}
            runnable.run()
        }, "cowball-bg-${ioThreadIdx.incrementAndGet()}")
    }
    private val ioScope = CoroutineScope(SupervisorJob() + ioExecutor.asCoroutineDispatcher())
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
    private var currentPerfProfile: String = "balanced"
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
    private var activeRefreshRateHz: Int = 60
    private var cpuCoreCount: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
    private var totalSysRamMb: Int = 4096
    private var dynamicRamCacheMaxBytes: Int = RAM_CACHE_MAX_BYTES
    private var perfHintSessionObj: Any? = null
    private var lastHintTargetNs: Long = 0L
    private var perfHintActive: Boolean = false
    private var lastBatteryTempC: Double = 32.0
    private var lastBatteryTempReadMs: Long = 0L
    private var lastThermalNotifyMs: Long = 0L

    private var lastFps: Int = 60
    private var lastFrameTimeMs: Int = 16
    private var lastDynDprPct: Int = 100
    private var lastOnePercentLow: Int = 60
    private var zeroFpsSinceMs: Long = 0L
    private var gamePageLoadedAtMs: Long = 0L
    private var freezeAlertShown: Boolean = false
    private var gamepadTesterActive: Boolean = false
    private var lastDisplayedPillText: String = ""
    private var lastDisplayedPillColor: Int = 0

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

        recomputeResourceBudgets()
        enableImmersiveFullscreen()
        enableHighRefreshRate()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setupAssetLoaders()
        setupViews()
        updateWebViewResourceAllocation()
        setupCutoutInsets()
        setupBackHandler()

        hubWebView.loadUrl(HUB_URL)
        ioScope.launch {
            prewarmSlotIntoMemory("official")
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enableImmersiveFullscreen()
        }
    }

    override fun onResume() {
        super.onResume()
        if (::hubWebView.isInitialized && (!isInGameMode || isBoosterOpen || isIdeOverlayOpen)) {
            hubWebView.onResume()
        }
        if (isInGameMode && !isBoosterOpen && !isIdeOverlayOpen) {
            gameWebView.onResume()
        }
        updateWebViewResourceAllocation()
        enableImmersiveFullscreen()
    }

    override fun onPause() {
        if (isInGameMode) {
            gameWebView.onPause()
        }
        if (::hubWebView.isInitialized) {
            hubWebView.onPause()
        }
        super.onPause()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> {
                ramAssetCache.evictAll()
                ramCacheKeys.clear()
                if (::gameWebView.isInitialized && !isInGameMode) {
                    mainHandler.post { gameWebView.clearCache(false) }
                }
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                ramAssetCache.trimToSize((dynamicRamCacheMaxBytes / 2).coerceAtLeast(4 * 1024 * 1024))
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        ramAssetCache.evictAll()
        ramCacheKeys.clear()
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                (perfHintSessionObj as? PerformanceHintManager.Session)?.close()
            } catch (_: Throwable) {}
            perfHintSessionObj = null
        }
        ioScope.cancel()
        ioExecutor.shutdownNow()
        if (::gameWebView.isInitialized) gameWebView.destroy()
        if (::hubWebView.isInitialized) hubWebView.destroy()
        super.onDestroy()
    }

    private fun computeTotalSystemRamMb(): Int {
        return try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            (memInfo.totalMem / (1024L * 1024L)).toInt().coerceAtLeast(1024)
        } catch (_: Throwable) {
            4096
        }
    }

    private fun recomputeResourceBudgets() {
        totalSysRamMb = computeTotalSystemRamMb()
        cpuCoreCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val baseBytes = when {
            totalSysRamMb <= 3072 -> 10 * 1024 * 1024
            totalSysRamMb <= 5120 -> 18 * 1024 * 1024
            totalSysRamMb <= 7168 -> 28 * 1024 * 1024
            else -> 40 * 1024 * 1024
        }
        val mult = when (currentPerfProfile) {
            "ram_saver" -> 0.50
            "cpu" -> 1.15
            else -> 1.0
        }
        dynamicRamCacheMaxBytes = (baseBytes * mult).toInt().coerceIn(8 * 1024 * 1024, 48 * 1024 * 1024)
        ramAssetCache.resize(dynamicRamCacheMaxBytes)
    }

    private fun preferredCompilerWorkers(): Int {
        return when (currentPerfProfile) {
            "ram_saver" -> 2
            "cpu" -> (cpuCoreCount - 1).coerceIn(2, 8)
            else -> cpuCoreCount.coerceIn(2, 6)
        }
    }

    private fun updateCpuPerformanceHintSession(targetHz: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val safeHz = targetHz.coerceIn(30, 240)
        val targetNs = 1_000_000_000L / safeHz
        try {
            val mgr = getSystemService(PerformanceHintManager::class.java) ?: return
            val existing = perfHintSessionObj as? PerformanceHintManager.Session
            if (existing == null) {
                val created = mgr.createHintSession(intArrayOf(Process.myTid()), targetNs)
                perfHintSessionObj = created
                lastHintTargetNs = targetNs
                perfHintActive = created != null
            } else if (lastHintTargetNs != targetNs) {
                existing.updateTargetWorkDuration(targetNs)
                lastHintTargetNs = targetNs
            }
        } catch (_: Throwable) {
            perfHintActive = false
        }
    }

    private fun reportFrameWorkDurationNs(frameTimeMs: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            val session = perfHintSessionObj as? PerformanceHintManager.Session ?: return
            val clampedMs = frameTimeMs.coerceIn(1, 100)
            session.reportActualWorkDuration(clampedMs * 1_000_000L)
        } catch (_: Throwable) {}
    }

    private fun readBatteryTempCachedC(): Double {
        val now = System.currentTimeMillis()
        if (now - lastBatteryTempReadMs > 2000L) {
            lastBatteryTempReadMs = now
            val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tempDeci = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 320) ?: 320
            lastBatteryTempC = tempDeci / 10.0
        }
        return lastBatteryTempC
    }

    private fun updateWebViewResourceAllocation() {
        if (!::hubWebView.isInitialized || !::gameWebView.isInitialized) return
        val gameExclusive = isInGameMode && !isBoosterOpen && !isIdeOverlayOpen
        if (gameExclusive) {
            hubWebView.setLayerType(View.LAYER_TYPE_NONE, null)
            gameWebView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                gameWebView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                hubWebView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
            }
        } else if (isInGameMode) {
            hubWebView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            gameWebView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                hubWebView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                gameWebView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
        } else {
            hubWebView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            gameWebView.setLayerType(View.LAYER_TYPE_NONE, null)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                hubWebView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                gameWebView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
            }
        }
    }

    private fun desiredGameRefreshHz(): Int {
        if (currentFpsLimit > 0) return currentFpsLimit.coerceIn(30, detectedRefreshRateHz)
        return when {
            currentPreset == "eco" -> 60
            currentPerfProfile == "ram_saver" -> 60
            currentPreset == "ultra" || currentPerfProfile == "gpu" -> detectedRefreshRateHz
            else -> 60.coerceAtMost(detectedRefreshRateHz)
        }
    }

    private fun applyDisplayRefreshMode(targetHz: Int) {
        try {
            val activeDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay
            } ?: return

            val currentMode = activeDisplay.mode
            val sameResModes = activeDisplay.supportedModes
                .filter { it.physicalWidth == currentMode.physicalWidth && it.physicalHeight == currentMode.physicalHeight }
                .ifEmpty { activeDisplay.supportedModes.toList() }

            val maxMode = sameResModes.maxByOrNull { it.refreshRate } ?: currentMode
            detectedRefreshRateHz = kotlin.math.round(maxMode.refreshRate).toInt().coerceAtLeast(60)

            val desiredMode = sameResModes
                .filter { kotlin.math.round(it.refreshRate).toInt() >= targetHz }
                .minByOrNull { it.refreshRate }
                ?: maxMode

            activeRefreshRateHz = kotlin.math.round(desiredMode.refreshRate).toInt().coerceAtLeast(60)
            if (desiredMode.modeId != currentMode.modeId) {
                val params = window.attributes
                params.preferredDisplayModeId = desiredMode.modeId
                window.attributes = params
            }
            updateCpuPerformanceHintSession(activeRefreshRateHz)
        } catch (_: Throwable) {
        }
    }

    private fun enableHighRefreshRate() {
        applyDisplayRefreshMode(240)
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            webView.settings.isAlgorithmicDarkeningAllowed = false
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
        val uiFont = try {
            ResourcesCompat.getFont(this, R.font.inter) ?: android.graphics.Typeface.DEFAULT_BOLD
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
            text = "60 FPS"
            setTextColor(Color.parseColor("#F2F5FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = android.graphics.Typeface.create(uiFont, android.graphics.Typeface.BOLD)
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
            text = "Фикс"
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
            ResourcesCompat.getFont(this, R.font.inter) ?: android.graphics.Typeface.DEFAULT_BOLD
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

        val alertDot = TextView(this).apply {
            text = "!"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#690005"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = android.graphics.Typeface.create(uiFont, android.graphics.Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#FFB4AB"))
            }
            val sz = (18 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                marginEnd = (9 * density).toInt()
            }
        }
        banner.addView(alertDot)

        crashBannerText = TextView(this).apply {
            text = "Обнаружен сбой в коде — Починить через AI"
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
            updateWebViewResourceAllocation()
            hubWebView.onResume()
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
                hubWebView.onPause()
                gameWebView.onResume()
                updateWebViewResourceAllocation()
                boosterBar.alpha = 1f
                boosterBar.visibility = View.VISIBLE
                boosterBar.bringToFront()
                scheduleHudAutoFade()
            } else {
                hubWebView.onResume()
                hubWebView.setBackgroundColor(Color.parseColor("#0F1114"))
                hubWebView.visibility = View.VISIBLE
                updateWebViewResourceAllocation()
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
            hubWebView.onResume()
            hubWebView.setBackgroundColor(Color.parseColor("#0F1114"))
            hubWebView.visibility = View.VISIBLE
            hubWebView.bringToFront()
            updateWebViewResourceAllocation()
            applyDisplayRefreshMode(detectedRefreshRateHz)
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
                crashBannerText.text = "Обнаружен сбой в коде — Починить через AI"
                crashBanner.visibility = View.VISIBLE
                crashBanner.bringToFront()
            }
        }
    }

    private fun buildGameInjectionScript(): String {
        val isEco = currentPreset == "eco"
        val isUltra = currentPreset == "ultra"
        val isRamSaver = currentPerfProfile == "ram_saver"
        val isGpuBoost = currentPerfProfile == "gpu"
        val isCpuBoost = currentPerfProfile == "cpu"
        val antialias = currentAntialias && !isEco && !isRamSaver
        val targetDpr = when (currentDprScale) {
            "0.6", "0.75", "1.0", "1.25" -> currentDprScale
            else -> when {
                isEco -> "0.72"
                isUltra && isRamSaver -> "Math.min(window.__nativeDpr || window.devicePixelRatio || 1.25, 1.25)"
                isUltra -> "Math.min(window.__nativeDpr || window.devicePixelRatio || 1.5, 1.65)"
                else -> "1.0"
            }
        }
        val uiScale = currentUiScale
        val hapticsEnabled = currentHaptics
        val fpsLimit = currentFpsLimit
        val muteAudio = currentMuteAudio
        val gfxFilter = JSONObject.quote(currentGfxFilter)
        val perfProfileQuoted = JSONObject.quote(currentPerfProfile)
        val autoDynamicRes = currentAutoDynamicRes
        val anisoLevel = when {
            isEco -> 1
            isRamSaver -> currentAnisoLevel.coerceAtMost(2)
            else -> currentAnisoLevel
        }
        val vignetteEnabled = currentVignette
        val minDynDpr = when {
            isGpuBoost -> 0.78
            isCpuBoost -> 0.58
            else -> 0.60
        }
        val displayRefreshHz = activeRefreshRateHz.coerceAtLeast(60)
        val dynTargetFps = when {
            fpsLimit > 0 -> fpsLimit
            isUltra || isGpuBoost -> displayRefreshHz
            else -> displayRefreshHz.coerceAtMost(60)
        }
        val powerPref = if (isEco) "low-power" else "high-performance"

        return """
            (function() {
                if (window.location && window.location.href === 'about:blank') return;
                if (window.__cowballInjected) return;
                window.__cowballInjected = true;
                window.__nativeDpr = window.devicePixelRatio || 1;
                window.__dynDprScale = 1.0;
                window.__thermalDprCap = 1.0;
                window.__autoDynamicRes = $autoDynamicRes;
                window.__cowballPerfProfile = $perfProfileQuoted;
                window.__cowballMinDynDpr = $minDynDpr;
                window.__cowballGfxFilter = $gfxFilter;
                window.__cowballVignette = $vignetteEnabled;
                window.__cowballTargetFps = $dynTargetFps;
                window.__cowballGlInfo = { renderer: 'WebGL2', isWebGL2: true, maxTex: 0, maxAniso: $anisoLevel };
                window.__cowballLastFps = 60;
                window.__cowballLastLow1 = 60;
                window.__cowballLastFrameMs = 16;

                var pendingResizeRaf = 0;
                function scheduleSyncedResize() {
                    if (pendingResizeRaf) return;
                    pendingResizeRaf = (window.requestAnimationFrame || setTimeout)(function() {
                        pendingResizeRaf = 0;
                        window.dispatchEvent(new Event('resize'));
                    });
                }

                window.__cowballSetDynamicRes = function(enabled) {
                    window.__autoDynamicRes = !!enabled;
                    if (!enabled && (window.__dynDprScale !== 1.0 || window.__thermalDprCap !== 1.0)) {
                        window.__dynDprScale = 1.0;
                        window.__thermalDprCap = 1.0;
                        scheduleSyncedResize();
                    }
                };

                window.__cowballSetPerfProfile = function(profile) {
                    window.__cowballPerfProfile = profile || 'balanced';
                    window.__cowballMinDynDpr = (profile === 'gpu') ? 0.78 : (profile === 'cpu' ? 0.58 : 0.60);
                };

                window.__cowballNotifyThermal = function(tempC) {
                    if (!window.__autoDynamicRes) return;
                    var warnC = (window.__cowballPerfProfile === 'gpu') ? 43.0 : (window.__cowballPerfProfile === 'ram_saver' ? 39.0 : 40.5);
                    var nextCap = 1.0;
                    if (tempC >= warnC + 2.5) nextCap = 0.78;
                    else if (tempC >= warnC) nextCap = 0.86;
                    if (nextCap !== window.__thermalDprCap) {
                        window.__thermalDprCap = nextCap;
                        scheduleSyncedResize();
                    }
                };

                // 1. Preset DPR + Adaptive Thermal/Frametime Dynamic Resolution override
                try {
                    Object.defineProperty(window, 'devicePixelRatio', {
                        configurable: true,
                        get: function() {
                            var base = Number($targetDpr) || 1;
                            var scale = Math.min(window.__dynDprScale || 1.0, window.__thermalDprCap || 1.0);
                            return Math.max(0.55, Math.round(base * scale * 100) / 100);
                        }
                    });
                } catch (e) {}

                // 1b. Drift-free FPS Frame Pacer (zero wrapper overhead when Unlimited/Auto)
                if ($fpsLimit > 0) {
                    var origRaf = window.requestAnimationFrame.bind(window);
                    var minIntervalMs = 1000 / $fpsLimit;
                    var nextTargetTs = 0;
                    window.requestAnimationFrame = function(cb) {
                        return origRaf(function step(ts) {
                            if (!nextTargetTs) nextTargetTs = ts;
                            if (ts + 2.5 >= nextTargetTs) {
                                nextTargetTs += minIntervalMs;
                                if (ts - nextTargetTs > minIntervalMs) nextTargetTs = ts + minIntervalMs;
                                cb(ts);
                            } else {
                                origRaf(step);
                            }
                        });
                    };
                }

                // 2. WebGL2 Low-Latency Desynchronized + Anisotropic Texture Pipeline
                var origGetContext = HTMLCanvasElement.prototype.getContext;
                HTMLCanvasElement.prototype.getContext = function(type, attrs) {
                    if (type === '2d') {
                        var attrs2d = Object.assign({}, attrs || {}, { desynchronized: ${!isEco} });
                        return origGetContext.call(this, type, attrs2d);
                    }
                    if (type === 'webgl' || type === 'webgl2' || type === 'experimental-webgl') {
                        var nextAttrs = Object.assign({}, attrs || {}, {
                            powerPreference: '$powerPref',
                            antialias: $antialias,
                            desynchronized: ${!isEco},
                            preserveDrawingBuffer: false
                        });
                        var ctx = origGetContext.call(this, type, nextAttrs);
                        if (!ctx && nextAttrs.desynchronized) {
                            nextAttrs.desynchronized = false;
                            ctx = origGetContext.call(this, type, nextAttrs);
                        }
                        if (ctx && !ctx.__cowballShaderHooked) {
                            ctx.__cowballShaderHooked = true;
                            try {
                                ctx.hint(ctx.GENERATE_MIPMAP_HINT, ${(isEco || isRamSaver)} ? ctx.FASTEST : ($anisoLevel >= 8 ? ctx.NICEST : ctx.DONT_CARE));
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
                                    var anisoConst = anisoExt.TEXTURE_MAX_ANISOTROPY_EXT;
                                    window.__cowballGlInfo.maxAniso = applyAniso;
                                    if (ctx.generateMipmap) {
                                        var origGenMip = ctx.generateMipmap.bind(ctx);
                                        ctx.generateMipmap = function(target) {
                                            origGenMip(target);
                                            try { ctx.texParameterf(target, anisoConst, applyAniso); } catch (e) {}
                                        };
                                    }
                                    if (ctx.texParameteri) {
                                        var origTexParamI = ctx.texParameteri.bind(ctx);
                                        ctx.texParameteri = function(target, pname, param) {
                                            origTexParamI(target, pname, param);
                                            if (target === 3553 && pname === 10241 && (param === 9987 || param === 9985)) {
                                                try { ctx.texParameterf(3553, anisoConst, applyAniso); } catch (e) {}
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

                // 4. Touch lock, GPU Layering (zero extra filter pass in standard mode), Vignette & UI Scale
                var gfxStyleEl = null;
                var vignetteEl = null;
                function buildFilterCss(mode) {
                    if (mode === 'vibrant') return 'contrast(1.08) saturate(1.26) brightness(1.03)';
                    if (mode === 'hdr') return 'contrast(1.15) saturate(1.20) brightness(1.05)';
                    if (mode === 'esport') return 'contrast(1.12) saturate(1.14) brightness(1.07)';
                    if (mode === 'night') return 'contrast(1.06) saturate(0.94) brightness(0.92) sepia(0.05)';
                    return '';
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
                    gfxStyleEl.textContent = cssFilter
                        ? ('canvas { transform: translateZ(0); filter: ' + cssFilter + '; }')
                        : 'canvas { transform: translateZ(0); }';
                    if (vignetteEl) {
                        vignetteEl.style.opacity = window.__cowballVignette ? (mode === 'night' ? '0.88' : '0.68') : '0';
                    }
                };
                window.__cowballSetVignette = function(enabled) {
                    window.__cowballVignette = !!enabled;
                    if (!vignetteEl && document.body) {
                        vignetteEl = document.createElement('div');
                        vignetteEl.id = '__cowball_vignette';
                        vignetteEl.style.cssText = 'position:fixed;inset:0;pointer-events:none;z-index:2147483640;background:radial-gradient(circle at center,transparent 56%,rgba(4,7,12,0.44) 100%);transition:opacity 0.22s ease;opacity:0;';
                        document.body.appendChild(vignetteEl);
                    }
                    if (vignetteEl) {
                        vignetteEl.style.opacity = window.__cowballVignette ? (window.__cowballGfxFilter === 'night' ? '0.88' : '0.68') : '0';
                    }
                };

                window.__cowballGetPerfSnapshot = function() {
                    var c = document.querySelector('canvas');
                    var effScale = Math.min(window.__dynDprScale || 1, window.__thermalDprCap || 1);
                    return JSON.stringify({
                        renderer: window.__cowballGlInfo.renderer,
                        isWebGL2: window.__cowballGlInfo.isWebGL2,
                        maxTex: window.__cowballGlInfo.maxTex,
                        maxAniso: window.__cowballGlInfo.maxAniso,
                        effectiveDpr: window.devicePixelRatio || 1,
                        dynDprPct: Math.round(effScale * 100),
                        thermalCapPct: Math.round((window.__thermalDprCap || 1) * 100),
                        perfProfile: window.__cowballPerfProfile,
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
                        (('$uiScale' !== '1.0') ? '.controls, .touch-controls, #controls, #hud, .hud { transform: scale($uiScale); transform-origin: center; }' : '');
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

                // 7. Zero-GC Frametime Ring Buffer (real 1% Low) & Refresh/Thermal-Aware Adaptive Resolution
                var frames = 0;
                var lastCheck = performance.now();
                var lastFrame = lastCheck;
                var maxFrameMs = 16;
                var dtRing = new Float64Array(64);
                var dtRingCount = 0;
                var dtRingIdx = 0;
                var lowStreak = 0;
                var highStreak = 0;
                var lastDynSwitch = 0;
                var lowThreshFps = Math.max(24, Math.round(window.__cowballTargetFps * 0.80));
                var highThreshFps = Math.max(28, Math.round(window.__cowballTargetFps * 0.94));

                function tickFps(now) {
                    frames++;
                    var dt = now - lastFrame;
                    if (dt > 0.5 && dt < 2000) {
                        dtRing[dtRingIdx] = dt;
                        dtRingIdx = (dtRingIdx + 1) & 63;
                        if (dtRingCount < 64) dtRingCount++;
                        if (dt > maxFrameMs) maxFrameMs = dt;
                    }
                    lastFrame = now;
                    if (now - lastCheck >= 500) {
                        var fps = Math.round((frames * 1000) / (now - lastCheck));
                        var p99Ms = maxFrameMs;
                        if (dtRingCount >= 8) {
                            var top1 = 0, top2 = 0;
                            for (var r = 0; r < dtRingCount; r++) {
                                var v = dtRing[r];
                                if (v >= top1) { top2 = top1; top1 = v; }
                                else if (v > top2) { top2 = v; }
                            }
                            p99Ms = top2 > 1 ? top2 : top1;
                        }
                        var low1Fps = p99Ms > 1 ? Math.min(fps, Math.max(1, Math.round(1000 / p99Ms))) : fps;
                        var effScale = Math.min(window.__dynDprScale || 1.0, window.__thermalDprCap || 1.0);
                        var dynPct = Math.round(effScale * 100);
                        window.__cowballLastFps = fps;
                        window.__cowballLastLow1 = low1Fps;
                        window.__cowballLastFrameMs = Math.round(maxFrameMs);
                        if (window.CowballGameBridge) {
                            if (window.CowballGameBridge.reportTelemetry) {
                                window.CowballGameBridge.reportTelemetry(fps, Math.round(maxFrameMs), dynPct, low1Fps);
                            } else {
                                window.CowballGameBridge.reportFps(fps, Math.round(maxFrameMs));
                            }
                        }
                        var minFloor = window.__cowballMinDynDpr || 0.60;
                        if (window.__autoDynamicRes && now - lastDynSwitch > 2400) {
                            if (fps > 0 && fps < lowThreshFps) {
                                lowStreak++;
                                highStreak = 0;
                                if (lowStreak >= 2 && window.__dynDprScale > minFloor) {
                                    window.__dynDprScale = Math.max(minFloor, Math.round((window.__dynDprScale - 0.12) * 100) / 100);
                                    lowStreak = 0;
                                    lastDynSwitch = now;
                                    scheduleSyncedResize();
                                }
                            } else if (fps >= highThreshFps) {
                                highStreak++;
                                lowStreak = 0;
                                if (highStreak >= 5 && window.__dynDprScale < 1.0) {
                                    window.__dynDprScale = Math.min(1.0, Math.round((window.__dynDprScale + 0.10) * 100) / 100);
                                    highStreak = 0;
                                    lastDynSwitch = now;
                                    scheduleSyncedResize();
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
                var compiledOk = NativeProjectCompiler.isCompiled(slotDir)
                var compileSummary = ""
                var compileTimeMs = 0L
                if (detectRawSources(slotDir).first || !compiledOk) {
                    val compRes = NativeProjectCompiler.compileSlot(
                        slotDir = slotDir,
                        repoSlug = "",
                        sharedVendorCacheDir = getSharedVendorCacheDir(),
                        maxWorkers = preferredCompilerWorkers()
                    ) { pct, phase, fileName ->
                        val progJson = JSONObject().apply {
                            put("slotId", slotId)
                            put("percent", pct)
                            put("fileName", if (fileName.isNotEmpty()) "$phase ($fileName)" else phase)
                            put("count", fileCount)
                        }
                        evalHubJs("window.onZipProgress && window.onZipProgress($progJson)")
                    }
                    compiledOk = compRes.ok
                    compileSummary = compRes.summary
                    compileTimeMs = compRes.compileTimeMs
                }

                evictSlotRamCache(slotId)
                prewarmSlotIntoMemory(slotId)

                val totalSize = computeDirSize(slotDir)
                val resultJson = JSONObject().apply {
                    put("ok", true)
                    put("slotId", slotId)
                    put("fileCount", countFiles(slotDir))
                    put("sizeBytes", totalSize)
                    put("isCompiled", compiledOk)
                    put("compiledSummary", compileSummary)
                    put("compileTimeMs", compileTimeMs)
                    put("rawSourcesDetected", false)
                    put("rawSourcesHint", "")
                    put("hasIndexHtml", File(slotDir, "index.html").exists() || compiledOk)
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
        if (NativeProjectCompiler.isCompiled(slotDir)) {
            return false to ""
        }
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
            true to "Требуется локальная компиляция исходников"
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
            if (it.isFile &&
                !it.absolutePath.contains("${File.separator}_backups${File.separator}") &&
                !it.absolutePath.contains("${File.separator}_compiled${File.separator}")
            ) {
                sum += it.length()
            }
        }
        return sum
    }

    private fun countFiles(dir: File): Int {
        if (!dir.exists()) return 0
        return dir.walkTopDown().count {
            it.isFile &&
                !it.absolutePath.contains("${File.separator}_backups${File.separator}") &&
                !it.absolutePath.contains("${File.separator}_compiled${File.separator}")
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

    private fun resolveSlotDir(slotId: String): File {
        if (slotId == "official") {
            val nativeOfficial = File(File(filesDir, "builds"), "official")
            val legacyCache = File(filesDir, "official_cache")
            return if (nativeOfficial.exists() || !legacyCache.exists()) nativeOfficial else legacyCache
        }
        return File(File(filesDir, "builds"), slotId)
    }

    private fun getSharedVendorCacheDir(): File = File(filesDir, "vendor_cache_v4")

    private fun ramCacheKey(slotId: String, relPath: String): String {
        val clean = relPath.trimStart('/').substringBefore('?').substringBefore('#')
        return "$slotId/$clean"
    }

    private fun evictSlotRamCache(slotId: String) {
        val prefix = "$slotId/"
        val toRemove = synchronized(ramCacheKeys) {
            ramCacheKeys.filter { it.startsWith(prefix) }
        }
        toRemove.forEach { key ->
            ramAssetCache.remove(key)
            ramCacheKeys.remove(key)
        }
    }

    private fun evictOtherSlotsRamCache(keepSlotId: String) {
        val keepPrefix = "$keepSlotId/"
        val toRemove = synchronized(ramCacheKeys) {
            ramCacheKeys.filter { !it.startsWith(keepPrefix) }
        }
        toRemove.forEach { key ->
            ramAssetCache.remove(key)
            ramCacheKeys.remove(key)
        }
    }

    private fun prewarmSlotIntoMemory(slotId: String): Int {
        val slotDir = File(File(filesDir, "builds"), slotId)
        if (!slotDir.exists()) return 0
        val compiledDir = File(slotDir, "_compiled")
        val targetRoot = if (compiledDir.exists()) compiledDir else slotDir
        val rootPath = targetRoot.canonicalPath
        val isRamSaver = currentPerfProfile == "ram_saver"
        val singleFileLimit = if (isRamSaver) 1536L * 1024L else RAM_CACHE_SINGLE_FILE_LIMIT.toLong()
        val totalBudgetCap = (dynamicRamCacheMaxBytes * (if (isRamSaver) 55L else 85L)) / 100L
        var loadedCount = 0
        var totalLoadedBytes = 0L

        try {
            val files = targetRoot.walkTopDown()
                .filter { f ->
                    val ext = f.extension.lowercase(Locale.US)
                    f.isFile &&
                        !f.canonicalPath.contains("${File.separator}_backups${File.separator}") &&
                        f.name != ".cowball_compiled.json" &&
                        f.length() in 1L..singleFileLimit &&
                        (!isRamSaver || ext in setOf("html", "js", "mjs", "css", "json", "glsl", "vert", "frag"))
                }
                .sortedBy { f ->
                    val ext = f.extension.lowercase(Locale.US)
                    val pathLower = f.canonicalPath.replace(File.separatorChar, '/').lowercase(Locale.US)
                    val basePriority = when (ext) {
                        "html" -> 0
                        "js", "mjs", "css" -> 1
                        "json", "wasm", "woff", "woff2", "ttf" -> 2
                        "webp", "png", "jpg", "jpeg" -> 3
                        else -> 4
                    }
                    if (pathLower.contains("/src/legacy/") || pathLower.contains("/aistudio/") || pathLower.contains(".test.")) {
                        basePriority + 10
                    } else {
                        basePriority
                    }
                }
                .toList()

            for (file in files) {
                if (totalLoadedBytes >= totalBudgetCap) break
                val rel = file.canonicalPath.removePrefix(rootPath).trimStart(File.separatorChar).replace(File.separatorChar, '/')
                val cacheRel = if (targetRoot === compiledDir) "_compiled/$rel" else rel
                val key = ramCacheKey(slotId, cacheRel)
                if (ramAssetCache.get(key) == null) {
                    val bytes = file.readBytes()
                    val mime = mimeTypeFor(file.name)
                    val encoding = if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json" || mime == "image/svg+xml") "utf-8" else null
                    val ext = file.extension.lowercase(Locale.US)
                    val immutable = ext in setOf("mjs", "glb", "gltf", "png", "jpg", "jpeg", "webp", "svg", "mp3", "ogg", "wav", "woff", "woff2", "ttf", "wasm")
                    ramAssetCache.put(key, CachedWebAsset(mime, encoding, bytes, immutable))
                    ramCacheKeys.add(key)
                    if (targetRoot === compiledDir) {
                        val altKey = ramCacheKey(slotId, rel)
                        ramAssetCache.put(altKey, CachedWebAsset(mime, encoding, bytes, immutable))
                        ramCacheKeys.add(altKey)
                    }
                    totalLoadedBytes += bytes.size
                    loadedCount++
                }
            }
        } catch (_: Throwable) {
        }
        return loadedCount
    }

    private fun injectEarlyRuntimeIntoHtml(htmlBytes: ByteArray): ByteArray {
        return try {
            val html = String(htmlBytes, Charsets.UTF_8)
            if (html.contains("data-cowball-boot=\"1\"")) return htmlBytes
            val bootScript = """<script data-cowball-boot="1">${buildGameInjectionScript()}</script>"""
            val patched = when {
                html.contains("<head>", ignoreCase = true) -> {
                    val idx = html.indexOf("<head>", ignoreCase = true) + 6
                    html.substring(0, idx) + "\n  $bootScript\n" + html.substring(idx)
                }
                html.contains("<head ", ignoreCase = true) -> {
                    val start = html.indexOf("<head ", ignoreCase = true)
                    val close = html.indexOf('>', start)
                    if (close > 0) html.substring(0, close + 1) + "\n  $bootScript\n" + html.substring(close + 1)
                    else "$bootScript\n$html"
                }
                else -> "$bootScript\n$html"
            }
            patched.toByteArray(Charsets.UTF_8)
        } catch (_: Throwable) {
            htmlBytes
        }
    }

    private fun buildMemoryCorsResponse(cached: CachedWebAsset, injectEarlyHtml: Boolean): WebResourceResponse {
        val bytes = if (injectEarlyHtml && cached.mime == "text/html") {
            injectEarlyRuntimeIntoHtml(cached.bytes)
        } else {
            cached.bytes
        }
        val baseHeaders = if (cached.immutable) IMMUTABLE_CORS_HEADERS else CORS_HEADERS
        val headers = baseHeaders + ("Content-Length" to bytes.size.toString())
        return WebResourceResponse(
            cached.mime,
            cached.encoding,
            200,
            "OK",
            headers,
            ByteArrayInputStream(bytes)
        )
    }

    private fun buildCorsResponse(file: File, injectEarlyHtml: Boolean = false): WebResourceResponse {
        val mime = mimeTypeFor(file.name)
        val encoding = if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json" || mime == "image/svg+xml") "utf-8" else null
        val ext = file.extension.lowercase(Locale.US)
        val immutable = ext in setOf("mjs", "glb", "gltf", "png", "jpg", "jpeg", "webp", "svg", "mp3", "ogg", "wav", "woff", "woff2", "ttf", "wasm")
        val baseHeaders = if (immutable) IMMUTABLE_CORS_HEADERS else CORS_HEADERS

        if (injectEarlyHtml && mime == "text/html") {
            val bytes = injectEarlyRuntimeIntoHtml(file.readBytes())
            val headers = baseHeaders + ("Content-Length" to bytes.size.toString())
            return WebResourceResponse(mime, encoding, 200, "OK", headers, ByteArrayInputStream(bytes))
        }

        val len = file.length()
        val headers = if (len > 0L) baseHeaders + ("Content-Length" to len.toString()) else baseHeaders
        return WebResourceResponse(
            mime,
            encoding,
            200,
            "OK",
            headers,
            BufferedInputStream(FileInputStream(file), ZIP_BUFFER_SIZE)
        )
    }

    private fun resolveLocalSlotAsset(slotDir: File, relPath: String): File? {
        val clean = relPath.trimStart('/').substringBefore('?').substringBefore('#')
        if (clean.isEmpty() || clean.startsWith("_backups") || clean == ".cowball_compiled.json") return null
        val canonicalSlot = slotDir.canonicalPath
        val candidates = listOf(
            File(slotDir, clean),
            File(slotDir, "_compiled/$clean"),
            File(slotDir, "public/$clean"),
            File(slotDir, "$clean.js"),
            File(slotDir, "_compiled/$clean.js"),
            File(slotDir, "$clean/index.js"),
            File(slotDir, "_compiled/$clean/index.js")
        )
        for (cand in candidates) {
            if (cand.canonicalPath.startsWith(canonicalSlot + File.separator) && cand.exists() && cand.isFile) {
                return cand
            }
        }
        return null
    }

    private inner class BuildsPathHandler(private val buildsRoot: File) : WebViewAssetLoader.PathHandler {
        override fun handle(path: String): WebResourceResponse? {
            return try {
                val clean = path.trimStart('/').substringBefore('?').substringBefore('#')
                val slotName = clean.substringBefore('/')
                val rest = clean.substringAfter('/', "")
                val isGameEntryHtml = rest.equals("index.html", true) || rest.equals("_compiled/index.html", true)

                if (slotName.isNotEmpty() && rest.isNotEmpty()) {
                    ramAssetCache.get(ramCacheKey(slotName, rest))?.let {
                        return buildMemoryCorsResponse(it, injectEarlyHtml = isGameEntryHtml)
                    }
                }

                val directTarget = File(buildsRoot, clean)
                val canonicalRoot = buildsRoot.canonicalPath
                val canonicalTarget = directTarget.canonicalPath
                if (!canonicalTarget.startsWith(canonicalRoot + File.separator)) {
                    return null
                }
                if (directTarget.exists() && directTarget.isFile) {
                    return buildCorsResponse(directTarget, injectEarlyHtml = isGameEntryHtml)
                }
                if (slotName.isNotEmpty() && rest.isNotEmpty()) {
                    val slotDir = File(buildsRoot, slotName)
                    resolveLocalSlotAsset(slotDir, rest)?.let {
                        return buildCorsResponse(it, injectEarlyHtml = isGameEntryHtml)
                    }
                }
                null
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
            if (slot != null && url.host == "appassets.androidplatform.net") {
                val reqPath = (url.path ?: "").substringBefore('?').substringBefore('#')
                if (!reqPath.startsWith("/build/") && !reqPath.startsWith("/assets/www/")) {
                    val rel = reqPath.trimStart('/')
                    ramAssetCache.get(ramCacheKey(slot, rel))?.let {
                        return buildMemoryCorsResponse(it, injectEarlyHtml = rel.equals("index.html", true))
                    }
                    val slotDir = File(File(filesDir, "builds"), slot)
                    resolveLocalSlotAsset(slotDir, rel)?.let {
                        return buildCorsResponse(it, injectEarlyHtml = it.name.equals("index.html", true))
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
                val isHtmlEntry = relPath == "index.html" || relPath.endsWith("/index.html", true)

                val cacheDir = File(filesDir, "official_cache")
                val cachedFile = File(cacheDir, relPath)
                if (cachedFile.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator) && cachedFile.exists() && cachedFile.isFile && cachedFile.length() > 0) {
                    if (!isNetworkAvailable() || currentFastCacheFirst) {
                        return buildCorsResponse(cachedFile, injectEarlyHtml = isHtmlEntry)
                    }
                }

                if (isNetworkAvailable() && request.method.equals("GET", ignoreCase = true)) {
                    var conn: HttpURLConnection? = null
                    try {
                        val isStaticAsset = !isHtmlEntry && !relPath.endsWith(".html")
                        conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                            connectTimeout = if (isStaticAsset) 5000 else 2500
                            readTimeout = if (isStaticAsset) 10000 else 4000
                            requestMethod = "GET"
                        }
                        if (conn.responseCode in 200..299) {
                            val rawBytes = conn.inputStream.readBytes()
                            cachedFile.parentFile?.mkdirs()
                            FileOutputStream(cachedFile).use { it.write(rawBytes) }
                            val mime = mimeTypeFor(cachedFile.name)
                            val encoding = if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json") "utf-8" else null
                            val respBytes = if (isHtmlEntry) injectEarlyRuntimeIntoHtml(rawBytes) else rawBytes
                            val headers = CORS_HEADERS + ("Content-Length" to respBytes.size.toString())
                            return WebResourceResponse(mime, encoding, 200, "OK", headers, ByteArrayInputStream(respBytes))
                        }
                    } catch (_: Throwable) {
                        if (cachedFile.exists() && cachedFile.isFile) {
                            return buildCorsResponse(cachedFile, injectEarlyHtml = isHtmlEntry)
                        }
                    } finally {
                        try { conn?.disconnect() } catch (_: Throwable) {}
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
            reportFrameWorkDurationNs(frameTimeMs)
            val now = System.currentTimeMillis()
            if (now - lastThermalNotifyMs > 3000L && isInGameMode) {
                lastThermalNotifyMs = now
                val tempC = readBatteryTempCachedC()
                mainHandler.post {
                    if (isInGameMode) {
                        gameWebView.evaluateJavascript(
                            "window.__cowballNotifyThermal && window.__cowballNotifyThermal($tempC)",
                            null
                        )
                    }
                }
            }
            if (fps == 0 && gamePageLoadedAtMs > 0 && now - gamePageLoadedAtMs > 4500L) {
                if (zeroFpsSinceMs == 0L) zeroFpsSinceMs = now
                if (currentAutoCrashBanner && now - zeroFpsSinceMs > 3000L && !freezeAlertShown) {
                    freezeAlertShown = true
                    mainHandler.post {
                        crashBannerText.text = "Зависание (0 FPS) — Открыть AI-Отладчик"
                        crashBanner.visibility = View.VISIBLE
                        crashBanner.bringToFront()
                    }
                }
            } else {
                zeroFpsSinceMs = 0L
            }

            val dprSuffix = if (dynDprPct < 100) " • ${dynDprPct}%" else ""
            val nextText = "$fps FPS$dprSuffix"
            val nextColor = when {
                fps >= 50 -> Color.parseColor("#A6F4C5")
                fps >= 30 -> Color.parseColor("#FFD573")
                else -> Color.parseColor("#FFB4AB")
            }
            if (nextText != lastDisplayedPillText || nextColor != lastDisplayedPillColor) {
                lastDisplayedPillText = nextText
                lastDisplayedPillColor = nextColor
                mainHandler.post {
                    boosterPill.text = nextText
                    boosterPill.setTextColor(nextColor)
                }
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
                put("activeRefreshHz", activeRefreshRateHz)
                put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
                put("androidSdk", Build.VERSION.SDK_INT)
                put("cpuCores", cpuCoreCount)
                put("sysTotalMb", totalSysRamMb)
                put("ramBudgetMb", (dynamicRamCacheMaxBytes / (1024L * 1024L)).toInt())
                put("perfProfile", currentPerfProfile)
                put("perfHintSupported", Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            }.toString()
        }

        @JavascriptInterface
        fun setPerfProfileLive(profile: String) {
            currentPerfProfile = when (profile) {
                "gpu", "cpu", "ram_saver" -> profile
                else -> "balanced"
            }
            recomputeResourceBudgets()
            mainHandler.post {
                if (isInGameMode) {
                    applyDisplayRefreshMode(desiredGameRefreshHz())
                    gameWebView.evaluateJavascript(
                        "window.__cowballSetPerfProfile && window.__cowballSetPerfProfile(${JSONObject.quote(currentPerfProfile)})",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun pickAndImportZip(slotId: String) {
            mainHandler.post {
                pendingZipSlotId = slotId
                zipPickerLauncher.launch("*/*")
            }
        }

        @JavascriptInterface
        fun prewarmSlot(slotId: String) {
            val targetId = if (slotId in listOf("official", "slot_a", "slot_b", "slot_c")) slotId else "official"
            ioScope.launch {
                prewarmSlotIntoMemory(targetId)
            }
        }

        @JavascriptInterface
        fun getSlotsInfo(): String {
            val arr = JSONArray()
            val buildsRoot = File(filesDir, "builds")
            listOf("slot_a", "slot_b", "slot_c").forEach { id ->
                val dir = File(buildsRoot, id)
                val fCount = countFiles(dir)
                val isComp = NativeProjectCompiler.isCompiled(dir)
                val mf = NativeProjectCompiler.readManifest(dir)
                val obj = JSONObject().apply {
                    put("slotId", id)
                    put("exists", dir.exists() && fCount > 0)
                    put("hasIndexHtml", File(dir, "index.html").exists() || isComp)
                    put("isCompiled", isComp)
                    put("compiledJsCount", mf?.optInt("compiledJsCount", 0) ?: 0)
                    put("vendorCount", mf?.optInt("vendorCount", 0) ?: 0)
                    put("compileTimeMs", mf?.optLong("compileTimeMs", 0L) ?: 0L)
                    put("preloadedCount", mf?.optInt("preloadedCount", 0) ?: 0)
                    put("isRepoSource", dir.exists() && !isComp && detectRawSources(dir).first)
                    put("sizeBytes", computeDirSize(dir))
                    put("fileCount", fCount)
                    put("lastModified", if (dir.exists()) dir.lastModified() else 0L)
                }
                arr.put(obj)
            }
            val nativeOfficialDir = File(buildsRoot, "official")
            val officialCompiled = NativeProjectCompiler.isCompiled(nativeOfficialDir)
            val officialMf = NativeProjectCompiler.readManifest(nativeOfficialDir)
            val officialCache = File(filesDir, "official_cache")
            val res = JSONObject().apply {
                put("slots", arr)
                put("officialCompiled", officialCompiled)
                put("officialCompiledSize", computeDirSize(nativeOfficialDir))
                put("officialCompiledFiles", countFiles(nativeOfficialDir))
                put("officialCompiledTime", if (nativeOfficialDir.exists()) nativeOfficialDir.lastModified() else 0L)
                put("officialCompiledJs", officialMf?.optInt("compiledJsCount", 0) ?: 0)
                put("officialCompiledVendors", officialMf?.optInt("vendorCount", 0) ?: 0)
                put("officialCompileTimeMs", officialMf?.optLong("compileTimeMs", 0L) ?: 0L)
                put("officialPreloadedCount", officialMf?.optInt("preloadedCount", 0) ?: 0)
                put("officialCached", officialCompiled || File(officialCache, "index.html").exists())
                put("officialCacheSize", if (officialCompiled) computeDirSize(nativeOfficialDir) else computeDirSize(officialCache))
                put("officialCacheFiles", if (officialCompiled) countFiles(nativeOfficialDir) else countFiles(officialCache))
                put("officialCacheTime", if (officialCompiled) nativeOfficialDir.lastModified() else if (officialCache.exists()) officialCache.lastModified() else 0L)
                put("ramCacheBytes", ramAssetCache.size())
            }
            return res.toString()
        }

        @JavascriptInterface
        fun compileSlot(slotId: String) {
            val targetId = if (slotId in listOf("official", "slot_a", "slot_b", "slot_c")) slotId else "slot_a"
            ioScope.launch {
                val slotDir = File(File(filesDir, "builds"), targetId)
                try {
                    val prevRepo = NativeProjectCompiler.readManifest(slotDir)?.optString("repo", "") ?: ""
                    val res = NativeProjectCompiler.compileSlot(
                        slotDir = slotDir,
                        repoSlug = prevRepo,
                        sharedVendorCacheDir = getSharedVendorCacheDir(),
                        maxWorkers = preferredCompilerWorkers()
                    ) { pct, phase, fileName ->
                        val prog = JSONObject().apply {
                            put("slotId", targetId)
                            put("percent", pct)
                            put("phase", phase)
                            put("fileName", fileName)
                        }
                        evalHubJs("window.onCompileProgress && window.onCompileProgress($prog)")
                    }
                    evictSlotRamCache(targetId)
                    val prewarmed = if (res.ok) prewarmSlotIntoMemory(targetId) else 0
                    val out = JSONObject().apply {
                        put("ok", res.ok)
                        put("slotId", targetId)
                        put("compiledJsCount", res.compiledJsCount)
                        put("vendorCount", res.vendorCount)
                        put("compileTimeMs", res.compileTimeMs)
                        put("cacheHits", res.cacheHits)
                        put("preloadedCount", res.preloadedCount)
                        put("ramPrewarmed", prewarmed)
                        put("summary", res.summary)
                        put("error", res.error)
                    }
                    evalHubJs("window.onCompileComplete && window.onCompileComplete($out)")
                } catch (t: Throwable) {
                    val err = JSONObject().apply {
                        put("ok", false)
                        put("slotId", targetId)
                        put("error", t.message ?: "Ошибка компиляции")
                    }
                    evalHubJs("window.onCompileComplete && window.onCompileComplete($err)")
                }
            }
        }

        @JavascriptInterface
        fun deleteSlot(slotId: String): String {
            evictSlotRamCache(slotId)
            val dir = File(File(filesDir, "builds"), slotId)
            val deleted = if (dir.exists()) dir.deleteRecursively() else true
            return JSONObject().apply { put("ok", deleted) }.toString()
        }

        @JavascriptInterface
        fun listBuildFiles(slotId: String): String {
            val baseDir = resolveSlotDir(slotId)
            val list = JSONArray()
            if (baseDir.exists()) {
                val basePath = baseDir.canonicalPath
                baseDir.walkTopDown()
                    .filter {
                        it.isFile &&
                            !it.canonicalPath.contains("${File.separator}_backups${File.separator}") &&
                            !it.canonicalPath.contains("${File.separator}_compiled${File.separator}") &&
                            it.name != ".cowball_compiled.json"
                    }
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
                val baseDir = resolveSlotDir(slotId)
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
                val baseDir = resolveSlotDir(slotId)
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
                val hotRecompiled = NativeProjectCompiler.recompileSingleFile(baseDir, relativePath, getSharedVendorCacheDir())
                evictSlotRamCache(slotId)
                JSONObject().apply {
                    put("ok", true)
                    put("hasBackup", backupFile.exists())
                    put("hotRecompiled", hotRecompiled)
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
                val baseDir = resolveSlotDir(slotId)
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
                NativeProjectCompiler.recompileSingleFile(baseDir, relativePath, getSharedVendorCacheDir())
                evictSlotRamCache(slotId)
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
                val baseDir = resolveSlotDir(slotId)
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
                currentPerfProfile = cfg.optString("perfProfile", "balanced")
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

            recomputeResourceBudgets()
            if (currentPerfProfile == "ram_saver" || totalSysRamMb <= 6144) {
                evictOtherSlotsRamCache(slotId)
            }

            val slotDir = File(File(filesDir, "builds"), slotId)
            val hasSourcesOnDisk = slotDir.exists() && (File(slotDir, "index.html").exists() || File(slotDir, "src").isDirectory)
            val needsRecompile = hasSourcesOnDisk && !NativeProjectCompiler.isCompiled(slotDir)

            ioScope.launch {
                if (needsRecompile) {
                    val prevRepo = NativeProjectCompiler.readManifest(slotDir)?.optString("repo", "") ?: ""
                    NativeProjectCompiler.compileSlot(
                        slotDir = slotDir,
                        repoSlug = prevRepo,
                        sharedVendorCacheDir = getSharedVendorCacheDir(),
                        maxWorkers = preferredCompilerWorkers()
                    ) { _, _, _ -> }
                    evictSlotRamCache(slotId)
                }
                prewarmSlotIntoMemory(slotId)
                if (needsRecompile) {
                    mainHandler.post {
                        if (isInGameMode && activeSlotId == slotId) {
                            val targetUrl = if (NativeProjectCompiler.isCompiled(slotDir)) {
                                "${BUILD_BASE_URL}${slotId}/${NativeProjectCompiler.getEntryRelativePath(slotDir)}"
                            } else if (slotId == "official") {
                                OFFICIAL_GAME_URL
                            } else {
                                "${BUILD_BASE_URL}${slotId}/index.html"
                            }
                            gameWebView.loadUrl(targetUrl)
                        }
                    }
                }
            }

            mainHandler.post {
                activeSlotId = slotId
                isInGameMode = true
                isBoosterOpen = false
                isIdeOverlayOpen = false
                gameSessionStartMs = System.currentTimeMillis()
                lastFps = 60
                lastFrameTimeMs = 16
                lastDynDprPct = 100
                zeroFpsSinceMs = 0L
                freezeAlertShown = false
                lastDisplayedPillText = ""
                crashBanner.visibility = View.GONE
                hubWebView.visibility = View.GONE
                hubWebView.onPause()
                gameWebView.visibility = View.VISIBLE
                gameWebView.onResume()
                updateWebViewResourceAllocation()
                applyDisplayRefreshMode(desiredGameRefreshHz())
                boosterPill.text = "60 FPS"
                fixErrorPill.visibility = if (currentAdvancedMode) View.VISIBLE else View.GONE
                boosterBar.alpha = 1f
                boosterBar.visibility = View.VISIBLE
                boosterBar.bringToFront()
                scheduleHudAutoFade()

                if (needsRecompile) {
                    gameWebView.loadDataWithBaseURL(
                        null,
                        "<!DOCTYPE html><html><body style='margin:0;background:#0b0e14;color:#cbd5e1;font-family:sans-serif;display:flex;align-items:center;justify-content:center;height:100vh'><div>Обновляем локальную сборку...</div></body></html>",
                        "text/html",
                        "utf-8",
                        null
                    )
                } else {
                    val targetUrl = if (NativeProjectCompiler.isCompiled(slotDir)) {
                        val entryRel = NativeProjectCompiler.getEntryRelativePath(slotDir)
                        "${BUILD_BASE_URL}${slotId}/$entryRel"
                    } else if (slotId == "official") {
                        OFFICIAL_GAME_URL
                    } else {
                        "${BUILD_BASE_URL}${slotId}/index.html"
                    }
                    gameWebView.loadUrl(targetUrl)
                }
            }
        }

        @JavascriptInterface
        fun clearOfficialCache(): String {
            evictSlotRamCache("official")
            val cacheDir = File(filesDir, "official_cache")
            val nativeOfficialDir = File(File(filesDir, "builds"), "official")
            val vendorCacheDir = getSharedVendorCacheDir()
            val ok1 = if (cacheDir.exists()) cacheDir.deleteRecursively() else true
            val ok2 = if (nativeOfficialDir.exists()) nativeOfficialDir.deleteRecursively() else true
            val ok3 = if (vendorCacheDir.exists()) vendorCacheDir.deleteRecursively() else true
            return JSONObject().apply { put("ok", ok1 && ok2 && ok3) }.toString()
        }

        @JavascriptInterface
        fun enterIdeFromBooster() {
            mainHandler.post {
                isBoosterOpen = false
                isIdeOverlayOpen = true
                hubWebView.onResume()
                hubWebView.setBackgroundColor(Color.parseColor("#0F1114"))
                updateWebViewResourceAllocation()
            }
        }

        @JavascriptInterface
        fun restartGame() {
            mainHandler.post {
                if (isInGameMode) {
                    zeroFpsSinceMs = 0L
                    freezeAlertShown = false
                    lastFps = 60
                    lastDisplayedPillText = ""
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
            activeSlotId?.let { evictOtherSlotsRamCache(it) } ?: run {
                ramAssetCache.evictAll()
                ramCacheKeys.clear()
            }
            ramAssetCache.trimToSize((dynamicRamCacheMaxBytes / 2).coerceAtLeast(4 * 1024 * 1024))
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
            val ramCacheMb = (ramAssetCache.size() / (1024L * 1024L)).toInt()
            val ramBudgetMb = (dynamicRamCacheMaxBytes / (1024L * 1024L)).toInt()
            val tempC = readBatteryTempCachedC()

            val sessionSec = if (gameSessionStartMs > 0L) {
                ((System.currentTimeMillis() - gameSessionStartMs) / 1000L).toInt()
            } else 0

            return JSONObject().apply {
                put("fps", lastFps)
                put("low1", lastOnePercentLow)
                put("frameMs", lastFrameTimeMs)
                put("dynDprPct", lastDynDprPct)
                put("appRamMb", appUsedMb)
                put("ramCacheMb", ramCacheMb)
                put("ramBudgetMb", ramBudgetMb)
                put("sysAvailMb", availSysMb)
                put("sysTotalMb", totalSysMb)
                put("cpuCores", cpuCoreCount)
                put("panelMaxHz", detectedRefreshRateHz)
                put("activeRefreshHz", activeRefreshRateHz)
                put("perfProfile", currentPerfProfile)
                put("perfHintActive", perfHintActive)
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
                    val targets = linkedSetOf<String>()
                    assetRegex.findAll(html).forEach { match ->
                        val ref = match.groupValues[1]
                        if (!ref.startsWith("http") && !ref.startsWith("data:") && !ref.startsWith("#")) {
                            targets.add(ref.trimStart('/', '.').trimStart('/'))
                        }
                    }

                    val allTargets = targets.toList()
                    val downloaded = java.util.Collections.synchronizedSet(mutableSetOf<String>())
                    val done = AtomicInteger(0)
                    val total = (allTargets.size + 1).coerceAtLeast(1)
                    val sem = Semaphore(6)
                    val extraRegex = Regex("""["']([^"']+\.(?:js|mjs|glb|gltf|png|jpg|webp|svg|hdr|mp3|ogg|wav|wasm|json|css|woff2?|ttf))["']""")

                    val subTargets = java.util.Collections.synchronizedSet(linkedSetOf<String>())
                    allTargets.map { rel ->
                        async {
                            if (!downloaded.add(rel)) return@async
                            sem.withPermit {
                                val bytes = downloadBytes(OFFICIAL_GAME_URL + rel)
                                if (bytes != null) {
                                    val outFile = File(cacheDir, rel)
                                    if (outFile.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator)) {
                                        outFile.parentFile?.mkdirs()
                                        outFile.writeBytes(bytes)
                                        if (rel.endsWith(".js") || rel.endsWith(".mjs") || rel.endsWith(".css")) {
                                            val jsText = String(bytes, Charsets.UTF_8)
                                            extraRegex.findAll(jsText).forEach { m ->
                                                val sub = m.groupValues[1].trimStart('/', '.').trimStart('/')
                                                if (!sub.startsWith("http") && sub.length < 120) {
                                                    subTargets.add(sub)
                                                }
                                            }
                                        }
                                    }
                                }
                                val d = done.incrementAndGet()
                                val pct = ((d * 80) / total).coerceIn(10, 82)
                                evalHubJs("window.onOfficialCacheProgress && window.onOfficialCacheProgress($pct, ${JSONObject.quote(rel)})")
                            }
                        }
                    }.awaitAll()

                    val subList = subTargets.filter { downloaded.add(it) }
                    val subDone = AtomicInteger(0)
                    subList.map { sub ->
                        async {
                            sem.withPermit {
                                downloadBytes(OFFICIAL_GAME_URL + sub)?.let { subBytes ->
                                    val subFile = File(cacheDir, sub)
                                    if (subFile.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator)) {
                                        subFile.parentFile?.mkdirs()
                                        subFile.writeBytes(subBytes)
                                    }
                                }
                                val sd = subDone.incrementAndGet()
                                if (subList.isNotEmpty() && (sd % 3 == 0 || sd == subList.size)) {
                                    val pct = 82 + (sd * 17 / subList.size)
                                    evalHubJs("window.onOfficialCacheProgress && window.onOfficialCacheProgress(${pct.coerceIn(82, 99)}, ${JSONObject.quote(sub)})")
                                }
                            }
                        }
                    }.awaitAll()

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
            val slotId = if (slotIdRaw in listOf("official", "slot_a", "slot_b", "slot_c")) slotIdRaw else "slot_a"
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
                        put("phase", "Быстрое подключение к GitHub CDN ($slug)...")
                        put("fileName", slug)
                        put("count", 0)
                    }
                    evalHubJs("window.onRepoDownloadProgress && window.onRepoDownloadProgress($startProg)")

                    // Direct codeload CDN first (avoids api.github.com 60 req/hr limit and 302 redirect hop)
                    val candidates = listOf(
                        "https://codeload.github.com/$slug/zip/refs/heads/main",
                        "https://codeload.github.com/$slug/zip/refs/heads/master",
                        "https://api.github.com/repos/$slug/zipball"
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
                    // Preserve existing _compiled/vendor across repo updates for instant rebuilds
                    val oldVendor = File(slotDir, "_compiled/vendor")
                    val savedVendor = if (oldVendor.exists()) {
                        File(buildsRoot, "${slotId}_vendor_keep_${System.nanoTime()}").also { tmp ->
                            oldVendor.copyRecursively(tmp, overwrite = true)
                        }
                    } else null
                    evictSlotRamCache(slotId)
                    if (slotDir.exists()) slotDir.deleteRecursively()
                    slotDir.mkdirs()

                    var fileCount = 0
                    val buffer = ByteArray(ZIP_BUFFER_SIZE)
                    val dlProg = JSONObject().apply {
                        put("slotId", slotId)
                        put("percent", 16)
                        put("phase", "Скачивание архива с GitHub...")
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
                                        if (fileCount <= 8 || fileCount % 6 == 0) {
                                            val pct = (18 + (fileCount * 36 / 35).coerceAtMost(34)).coerceIn(18, 52)
                                            val shortName = name.substringAfter('/')
                                            val prog = JSONObject().apply {
                                                put("slotId", slotId)
                                                put("percent", pct)
                                                put("phase", "Распаковка ($fileCount ф.)...")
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
                        savedVendor?.deleteRecursively()
                        slotDir.deleteRecursively()
                        throw IllegalStateException("Репозиторий пуст или архив повреждён")
                    }

                    unwrapSingleTopFolder(slotDir)
                    if (savedVendor != null && savedVendor.exists()) {
                        val targetVendor = File(slotDir, "_compiled/vendor")
                        targetVendor.mkdirs()
                        savedVendor.copyRecursively(targetVendor, overwrite = true)
                        savedVendor.deleteRecursively()
                    }

                    // Compile downloaded sources locally on Android (multithreaded + shared vendor cache)
                    val compileRes = NativeProjectCompiler.compileSlot(
                        slotDir = slotDir,
                        repoSlug = slug,
                        sharedVendorCacheDir = getSharedVendorCacheDir(),
                        maxWorkers = preferredCompilerWorkers()
                    ) { pct, phase, fileName ->
                        val prog = JSONObject().apply {
                            put("slotId", slotId)
                            put("percent", pct)
                            put("phase", phase)
                            put("fileName", fileName)
                            put("count", fileCount)
                        }
                        evalHubJs("window.onRepoDownloadProgress && window.onRepoDownloadProgress($prog)")
                    }

                    val prewarmed = if (compileRes.ok) prewarmSlotIntoMemory(slotId) else 0
                    val totalSize = computeDirSize(slotDir)
                    val actualCount = countFiles(slotDir)

                    val okObj = JSONObject().apply {
                        put("ok", true)
                        put("slotId", slotId)
                        put("repo", slug)
                        put("fileCount", actualCount)
                        put("sizeBytes", totalSize)
                        put("hasIndexHtml", File(slotDir, "index.html").exists() || compileRes.ok)
                        put("isCompiled", compileRes.ok)
                        put("compiledJsCount", compileRes.compiledJsCount)
                        put("vendorCount", compileRes.vendorCount)
                        put("compileTimeMs", compileRes.compileTimeMs)
                        put("preloadedCount", compileRes.preloadedCount)
                        put("ramPrewarmed", prewarmed)
                        put("compiledSummary", compileRes.summary)
                        put("isRepoSource", false)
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
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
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
                } finally {
                    try { conn?.disconnect() } catch (_: Throwable) {}
                }
            }
        }

        @JavascriptInterface
        fun httpGet(reqId: String, urlStr: String, headersJson: String) {
            ioScope.launch {
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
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
                } finally {
                    try { conn?.disconnect() } catch (_: Throwable) {}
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
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 12000
                requestMethod = "GET"
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.readBytes()
            } else null
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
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
