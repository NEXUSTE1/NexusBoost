package com.nexus.androidoptimizer.framegen

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.app.NotificationCompat
import com.nexus.androidoptimizer.MainActivity
import com.nexus.androidoptimizer.R
import com.nexus.androidoptimizer.system.GameOverclockEngine
import com.nexus.androidoptimizer.system.NexusAutoBoostService
import com.nexus.androidoptimizer.system.ShizukuBridge
import com.nexus.androidoptimizer.system.SystemTelemetryReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Android 14-16 Compliant Foreground Service hosting Nexus v3.3 Ultra-Light FrameGen + Floating FPS HUD.
 *
 * v3.3 Performance & Zero-Blur Fixes:
 * 1. Scaled Hardware-Upscaled TextureView inside FrameLayout: EGL shades 1920x1200 (or 1440x900)
 *    instead of 2560x1600, letting Android HWC/MDP scale to 2.5K at 0% GPU cost!
 * 2. True Zero-Overhead Hide (`tv.visibility = View.INVISIBLE` + `lp.alpha = 0f`) when bypassed or
 *    outside the game (keeps SurfaceTexture alive without recreating FBOs while skipping HWUI/SF draw!).
 * 3. Eliminated 1-second Shizuku `dumpsys activity` spam: trusts Android 14-16 `onCapturedContentVisibilityChanged`
 *    + UsageStats, only polling Shizuku every 3.5s if needed!
 * 4. Feeds temperature & Linux PSI to `NexusFrameGenRenderer` off the GL thread (zero GL-thread I/O!).
 */
class NexusFrameGenService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var renderer: NexusFrameGenRenderer? = null

    private var overlayWm: WindowManager? = null
    private var overlayContainer: FrameLayout? = null
    private var overlayTextureView: TextureView? = null
    private var overlayLayoutParams: WindowManager.LayoutParams? = null
    private var activeVisibleAlpha: Float = 0.78f
    private var overlayCurrentlyVisible: Boolean = false
    private var surfaceReadyOnce: Boolean = false
    private var displayDpi: Int = 320

    private var hud: FloatingFpsHud? = null
    private var hudSyncJob: Job? = null
    private var telemetryReader: SystemTelemetryReader? = null
    private var ocEngine: GameOverclockEngine? = null

    private var currentMultiplier: Int = 2
    private var currentFastFlow: Boolean = false
    private var frameGenRunning: Boolean = false
    private var hudOnlyRunning: Boolean = false

    @Volatile private var capturedContentVisible: Boolean = true
    @Volatile private var foregroundAllowedForOverlay: Boolean = false
    private var lastShizukuFgCheckMs: Long = 0L
    private var cachedFgPkg: String? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post {
                stopFrameGenInternal("ระบบหยุดการจับภาพหน้าจอ (MediaProjection ถูกปิด)")
                if (!hudOnlyRunning) stopSelf()
            }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width >= 200 && height >= 200) {
                mainHandler.post { syncOverlayScaleAndTargets(width, height) }
            }
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            capturedContentVisible = isVisible
            applyRenderGate()
        }
    }

    override fun onCreate() {
        super.onCreate()
        com.nexus.androidoptimizer.ui.NexusLocale.init(this)
        telemetryReader = SystemTelemetryReader(this)
        ocEngine = GameOverclockEngine(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_ALL -> {
                hudOnlyRunning = false
                FrameGenStateHolder.setFloatingHudEnabled(this, false)
                stopFrameGenInternal(
                    com.nexus.androidoptimizer.ui.NexusLocale.t("ปิด FrameGen และแถบวัด FPS แล้ว", "Stopped FrameGen & FPS HUD")
                )
                hideHud()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_FRAMEGEN -> {
                stopFrameGenInternal(
                    com.nexus.androidoptimizer.ui.NexusLocale.t("ปิด FrameGen แล้ว", "FrameGen stopped")
                )
                if (!hudOnlyRunning) {
                    hideHud()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_UPDATE_OPTIONS -> {
                val rawM = intent.getIntExtra(EXTRA_MULTIPLIER, FrameGenStateHolder.getPreferredMultiplier(this))
                currentMultiplier = when (rawM) { 2, 3 -> rawM; else -> 0 }
                val newFastFlow = intent.getBooleanExtra(EXTRA_FAST_FLOW, FrameGenStateHolder.isFastFlowMode(this))
                val scaleChanged = newFastFlow != currentFastFlow
                currentFastFlow = newFastFlow
                renderer?.setOptions(currentMultiplier, currentFastFlow)
                if (scaleChanged) {
                    val c = overlayContainer
                    if (c != null && c.width >= 200 && c.height >= 200) {
                        syncOverlayScaleAndTargets(c.width, c.height)
                    }
                }
                return START_STICKY
            }
            ACTION_START_HUD_ONLY -> {
                if (!canShowAnyOverlay()) {
                    FrameGenStateHolder.setFloatingHudEnabled(this, false)
                    stopSelf()
                    return START_NOT_STICKY
                }
                val notif = buildNotification(
                    "Nexus Floating FPS & Drop Monitor",
                    com.nexus.androidoptimizer.ui.NexusLocale.t("กำลังแสดงแถบลอยวัด FPS เรียลไทม์ (0% GPU)", "Live real-time FPS HUD (0% GPU)")
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
                hudOnlyRunning = true
                FrameGenStateHolder.setFloatingHudEnabled(this, true)
                ensureHudVisible()
                startHudSyncLoop()
                return START_STICKY
            }
            ACTION_START_FRAMEGEN -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val rawM = intent.getIntExtra(EXTRA_MULTIPLIER, FrameGenStateHolder.getPreferredMultiplier(this))
                currentMultiplier = when (rawM) { 2, 3 -> rawM; else -> 0 }
                currentFastFlow = intent.getBooleanExtra(EXTRA_FAST_FLOW, FrameGenStateHolder.isFastFlowMode(this))

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    FrameGenStateHolder.resetInactive(
                        com.nexus.androidoptimizer.ui.NexusLocale.t("ผู้ใช้ยกเลิกการจับภาพหน้าจอ", "Screen capture canceled"),
                        null
                    )
                    if (!hudOnlyRunning) stopSelf()
                    return START_NOT_STICKY
                }
                if (!canShowAnyOverlay()) {
                    FrameGenStateHolder.resetInactive(
                        com.nexus.androidoptimizer.ui.NexusLocale.t("ต้องเปิดสิทธิ์ 'แสดงทับแอปอื่น (Overlay)' ก่อน", "Overlay permission required"),
                        com.nexus.androidoptimizer.ui.NexusLocale.t("กรุณาอนุญาต Display over other apps ก่อนเริ่ม FrameGen", "Please enable Display over other apps first")
                    )
                    if (!hudOnlyRunning) stopSelf()
                    return START_NOT_STICKY
                }

                val modeLabel = if (currentMultiplier == 0) "Auto 2–6×" else "${currentMultiplier}×"
                val notif = buildNotification(
                    "⚡ Nexus Ultra-Light FrameGen v3.6 ($modeLabel)",
                    com.nexus.androidoptimizer.ui.NexusLocale.t("Mixed-Precision FP16 • เบากว่าเดิม 4× (Mali-G57)", "Mixed-Precision FP16 • 4× lighter GPU load")
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                } else {
                    startForeground(NOTIF_ID, notif)
                }

                startFrameGenSession(resultCode, resultData)
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startFrameGenSession(resultCode: Int, resultData: Intent) {
        stopFrameGenInternal(com.nexus.androidoptimizer.ui.NexusLocale.t("กำลังเริ่มเซสชัน FrameGen v3.6...", "Starting FrameGen v3.6 session..."))
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        val mp = try {
            mpm?.getMediaProjection(resultCode, resultData)
        } catch (t: Throwable) {
            FrameGenStateHolder.resetInactive("เริ่ม MediaProjection ไม่สำเร็จ", t.localizedMessage)
            stopSelf()
            return
        }
        if (mp == null) {
            FrameGenStateHolder.resetInactive("ไม่ได้รับสิทธิ์ MediaProjection", "กรุณากดอนุญาตเริ่มจับภาพหน้าจอ")
            stopSelf()
            return
        }

        mp.registerCallback(projectionCallback, mainHandler)
        mediaProjection = mp
        frameGenRunning = true
        capturedContentVisible = true
        foregroundAllowedForOverlay = false
        overlayCurrentlyVisible = false
        surfaceReadyOnce = false

        val dispInfo = queryDisplayInfo()
        displayDpi = dispInfo.dpi
        val (capW, capH) = NexusFrameGenRenderer.scaleForMaliBandwidth(dispInfo.w, dispInfo.h, currentFastFlow)

        val a11y = NexusFrameGenAccessibilityService.instance
        val useTrustedA11y = a11y != null
        val targetWm = a11y?.getOverlayWindowManager()
            ?: (getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
        if (targetWm == null) {
            stopFrameGenInternal("ไม่พบ WindowManager")
            return
        }

        // Container fills screen; TextureView renders at crisp capW x capH and scales cleanly via HWC!
        val container = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }
        val tv = TextureView(this).apply {
            isOpaque = useTrustedA11y
            pivotX = 0f
            pivotY = 0f
            scaleX = dispInfo.w.toFloat() / capW.toFloat()
            scaleY = dispInfo.h.toFloat() / capH.toFloat()
        }
        container.addView(tv, FrameLayout.LayoutParams(capW, capH))
        container.addOnLayoutChangeListener { _, left, top, right, bottom, oldL, oldT, oldR, oldB ->
            val newW = right - left
            val newH = bottom - top
            val oldW = oldR - oldL
            val oldH = oldB - oldT
            if (newW >= 200 && newH >= 200 && (newW != oldW || newH != oldH)) {
                syncOverlayScaleAndTargets(newW, newH)
            }
        }

        val overlayType = when {
            useTrustedA11y -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }

        activeVisibleAlpha = if (useTrustedA11y) 1.0f else resolveSafeTouchPassthroughAlpha()

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // CRITICAL: start at alpha = 0f so there is ZERO dim/black screen while outside game!
            alpha = 0f
            preferredRefreshRate = dispInfo.maxHz
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && dispInfo.maxModeId > 0) {
                preferredDisplayModeId = dispInfo.maxModeId
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                surfaceReadyOnce = true
                // Immediately hide TextureView draw until renderer confirms >=2 frames & not bypassed!
                tv.visibility = View.INVISIBLE
                val r = NexusFrameGenRenderer(
                    outputSurfaceTexture = surface,
                    initialOutputW = width,
                    initialOutputH = height,
                    initialCaptureW = width,
                    initialCaptureH = height,
                    displayRefreshHz = dispInfo.maxHz,
                    fullOpacityTrustedMode = useTrustedA11y,
                    onInputSurfaceReady = { inputSurface: Surface, cw: Int, ch: Int ->
                        mainHandler.post {
                            attachVirtualDisplay(mp, inputSurface, cw, ch, displayDpi)
                        }
                    },
                    onOverlayVisibilitySuggested = { show ->
                        mainHandler.post { setOverlayAlphaVisible(show) }
                    },
                    onFatalError = { errMsg ->
                        mainHandler.post {
                            stopFrameGenInternal("FrameGen หยุดทำงาน", errMsg)
                            if (!hudOnlyRunning) stopSelf()
                        }
                    }
                )
                renderer = r
                r.start(currentMultiplier, currentFastFlow)
                applyRenderGate()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                renderer?.updateOutputSize(width, height)
                renderer?.updateCaptureSize(width, height)
                try {
                    virtualDisplay?.resize(width, height, displayDpi)
                } catch (_: Throwable) {
                }
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                renderer?.stop()
                renderer = null
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }

        try {
            targetWm.addView(container, lp)
            overlayWm = targetWm
            overlayContainer = container
            overlayTextureView = tv
            overlayLayoutParams = lp
        } catch (t: Throwable) {
            stopFrameGenInternal("สร้างหน้าต่างซ้อน FrameGen ไม่สำเร็จ", t.localizedMessage)
            return
        }

        FrameGenStateHolder.update {
            it.copy(
                active = true,
                multiplier = currentMultiplier,
                flowQualityFast = currentFastFlow,
                fullOpacityTrustedMode = useTrustedA11y,
                captureWidth = capW,
                captureHeight = capH,
                bypassActive = true,
                bypassReason = NexusFrameGenRenderer.BYPASS_WAIT_GAME,
                statusTh = "⏸ พร้อมแล้ว! สลับเข้าเกมได้เลย (พัก 0% GPU อัตโนมัติเมื่ออยู่นอกเกม)",
                lastErrorTh = null,
            )
        }

        ensureHudVisible()
        startHudSyncLoop()
    }

    private fun syncOverlayScaleAndTargets(displayW: Int, displayH: Int) {
        if (!frameGenRunning || displayW < 200 || displayH < 200) return
        val (targetW, targetH) = NexusFrameGenRenderer.scaleForMaliBandwidth(displayW, displayH, currentFastFlow)
        val tv = overlayTextureView ?: return
        val tvLp = tv.layoutParams as? FrameLayout.LayoutParams
        if (tvLp != null && (tvLp.width != targetW || tvLp.height != targetH)) {
            tvLp.width = targetW
            tvLp.height = targetH
            tv.layoutParams = tvLp
        }
        tv.pivotX = 0f
        tv.pivotY = 0f
        tv.scaleX = displayW.toFloat() / targetW.toFloat()
        tv.scaleY = displayH.toFloat() / targetH.toFloat()
        renderer?.updateOutputSize(targetW, targetH)
        renderer?.updateCaptureSize(targetW, targetH)
        try {
            virtualDisplay?.resize(targetW, targetH, displayDpi)
        } catch (_: Throwable) {
        }
    }

    private fun setOverlayAlphaVisible(visible: Boolean) {
        val wantVisible = visible && frameGenRunning && capturedContentVisible && foregroundAllowedForOverlay
        if (wantVisible == overlayCurrentlyVisible) return
        val container = overlayContainer ?: return
        val tv = overlayTextureView ?: return
        val lp = overlayLayoutParams ?: return
        val wm = overlayWm ?: return
        if (surfaceReadyOnce) {
            tv.visibility = if (wantVisible) View.VISIBLE else View.INVISIBLE
        }
        lp.alpha = if (wantVisible) activeVisibleAlpha else 0f
        try {
            wm.updateViewLayout(container, lp)
            overlayCurrentlyVisible = wantVisible
        } catch (_: Throwable) {
        }
    }

    private fun applyRenderGate() {
        val allowed = frameGenRunning && capturedContentVisible && foregroundAllowedForOverlay
        renderer?.setRenderAllowed(allowed)
        if (!allowed) {
            mainHandler.post { setOverlayAlphaVisible(false) }
        }
    }

    private fun isNonGameSystemUiPackage(pkg: String): Boolean {
        if (pkg == packageName) return true
        val lower = pkg.lowercase(Locale.US)
        return lower.contains("launcher") ||
            lower.contains("miui.home") ||
            lower.contains("systemui") ||
            lower.contains("settings") ||
            lower.contains("permissioncontroller") ||
            lower.contains("packageinstaller") ||
            lower.contains("nexus.androidoptimizer") ||
            lower == "android"
    }

    private fun attachVirtualDisplay(mp: MediaProjection, inputSurface: Surface, w: Int, h: Int, dpi: Int) {
        if (!frameGenRunning) return
        try {
            virtualDisplay?.release()
            virtualDisplay = mp.createVirtualDisplay(
                "NexusFrameGenVD",
                w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface,
                null,
                mainHandler
            )
        } catch (t: Throwable) {
            stopFrameGenInternal("สร้าง VirtualDisplay ไม่สำเร็จ", t.localizedMessage)
            if (!hudOnlyRunning) stopSelf()
        }
    }

    private fun resolveSafeTouchPassthroughAlpha(): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val im = getSystemService(Context.INPUT_SERVICE) as? InputManager
                if (im != null) {
                    val maxObs = im.maximumObscuringOpacityForTouch
                    return (maxObs - 0.02f).coerceIn(0.55f, 0.78f)
                }
            } catch (_: Throwable) {
            }
        }
        return 0.78f
    }

    private fun queryDisplayInfo(): DisplayInfoData {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(dm)
        val w = dm.widthPixels.coerceAtLeast(720)
        val h = dm.heightPixels.coerceAtLeast(720)
        val dpi = dm.densityDpi.coerceIn(160, 640)
        var maxHz = 60f
        var maxModeId = 0
        try {
            @Suppress("DEPRECATION")
            val disp = wm?.defaultDisplay
            if (disp != null) {
                maxHz = disp.refreshRate.coerceAtLeast(60f)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val curMode = disp.mode
                    for (m in disp.supportedModes) {
                        if (m.physicalWidth == curMode.physicalWidth &&
                            m.physicalHeight == curMode.physicalHeight &&
                            m.refreshRate >= maxHz
                        ) {
                            maxHz = m.refreshRate
                            maxModeId = m.modeId
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return DisplayInfoData(w, h, dpi, maxHz, maxModeId)
    }

    private fun ensureHudVisible() {
        if (hud == null) {
            hud = FloatingFpsHud(this) {
                val stopIntent = Intent(this, NexusFrameGenService::class.java).apply { action = ACTION_STOP_ALL }
                startService(stopIntent)
            }
        }
        hud?.show()
    }

    private fun hideHud() {
        hudSyncJob?.cancel()
        hudSyncJob = null
        hud?.hide()
        hud = null
    }

    private fun startHudSyncLoop() {
        if (hudSyncJob?.isActive == true) return
        hudSyncJob = serviceScope.launch {
            while (isActive && (frameGenRunning || hudOnlyRunning)) {
                try {
                    val now = System.currentTimeMillis()
                    val snap = telemetryReader?.readSnapshot()
                    val tempC = snap?.tempCelsius
                    val psiX100 = if (snap != null && snap.psiMemAvg10Pct >= 0f) (snap.psiMemAvg10Pct * 100f).toLong() else -1L

                    if (frameGenRunning) {
                        // Feed hardware telemetry to renderer OFF the GL thread!
                        renderer?.updateExternalTelemetry(tempC, psiX100)

                        // Gentle foreground gate: UsageStats (0ms) or Shizuku every 3.5s (NEVER every 1s!)
                        val usagePkg = ocEngine?.detectForegroundPackage()
                        val fgPkg = when {
                            MainActivity.isInForeground -> packageName
                            usagePkg != null -> usagePkg
                            ShizukuBridge.isReady() && capturedContentVisible && (now - lastShizukuFgCheckMs >= 3500L) -> {
                                lastShizukuFgCheckMs = now
                                ShizukuBridge.detectForegroundPackageViaShizuku().also { cachedFgPkg = it }
                            }
                            else -> cachedFgPkg
                        }
                        val allowed = when {
                            MainActivity.isInForeground -> false
                            fgPkg != null -> !isNonGameSystemUiPackage(fgPkg)
                            else -> capturedContentVisible
                        }
                        if (allowed != foregroundAllowedForOverlay) {
                            foregroundAllowedForOverlay = allowed
                            applyRenderGate()
                        }
                    }

                    val fg = FrameGenStateHolder.liveState.value
                    val auto = NexusAutoBoostService.liveStatus.value
                    if (fg.active) {
                        val pausedOutside = !foregroundAllowedForOverlay || !capturedContentVisible
                        hud?.updateMetrics(
                            realFps = if (pausedOutside) null else fg.realFps,
                            generatedFps = if (pausedOutside) null else fg.generatedFps,
                            multiplier = fg.effectiveMultiplier,
                            frameGenActive = true,
                            pausedOutsideGame = pausedOutside,
                            fpsDropLevel = if (pausedOutside) 0 else fg.fpsDropLevel,
                            sourceTag = if (fg.bypassActive) "BYPASS" else "NX3-FG",
                            bypassReason = fg.bypassReason,
                            tempCelsius = tempC,
                        )
                        val title = when {
                            pausedOutside -> com.nexus.androidoptimizer.ui.NexusLocale.t(
                                "⏸ Nexus FrameGen พักอยู่ (นอกเกม • 0% GPU)",
                                "⏸ Nexus FrameGen paused (outside game)"
                            )
                            fg.bypassReason == NexusFrameGenRenderer.BYPASS_THERMAL -> com.nexus.androidoptimizer.ui.NexusLocale.t(
                                "🛡️ พักกันเครื่องร้อนจัด (${fg.realFps.toInt()} FPS)",
                                "🛡️ Thermal Safety Pause (${fg.realFps.toInt()} FPS)"
                            )
                            fg.bypassActive -> com.nexus.androidoptimizer.ui.NexusLocale.t(
                                "✓ เกมลื่นเต็มจอแล้ว (แท้ ${fg.realFps.toInt()} FPS)",
                                "✓ Maxed Display Hz (${fg.realFps.toInt()} real FPS)"
                            )
                            else ->
                                String.format(Locale.US, "⚡ Always-On FG %d× • %.0f→%.0f FPS", fg.effectiveMultiplier, fg.realFps, fg.generatedFps)
                        }
                        updateNotification(title, fg.statusTh)
                    } else {
                        hud?.updateMetrics(
                            realFps = auto.realGameFps,
                            generatedFps = null,
                            multiplier = 1,
                            frameGenActive = false,
                            pausedOutsideGame = false,
                            fpsDropLevel = auto.fpsDropLevel,
                            sourceTag = auto.fpsSource,
                            bypassReason = "",
                            tempCelsius = tempC,
                        )
                    }
                } catch (_: Throwable) {
                }
                delay(500L)
            }
        }
    }

    private fun stopFrameGenInternal(statusTh: String, errorTh: String? = null) {
        frameGenRunning = false
        foregroundAllowedForOverlay = false
        overlayCurrentlyVisible = false
        surfaceReadyOnce = false
        try { renderer?.stop() } catch (_: Throwable) {}
        renderer = null

        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Throwable) {}
        mediaProjection = null

        try {
            val c = overlayContainer
            if (c != null) overlayWm?.removeViewImmediate(c)
        } catch (_: Throwable) {}
        overlayContainer = null
        overlayTextureView = null
        overlayLayoutParams = null
        overlayWm = null

        FrameGenStateHolder.resetInactive(statusTh, errorTh)
    }

    private fun canShowAnyOverlay(): Boolean {
        if (NexusFrameGenAccessibilityService.isConnected) return true
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
    }

    override fun onDestroy() {
        stopFrameGenInternal("ปิด FrameGen แล้ว")
        hideHud()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Nexus Real-Time FrameGen & FPS HUD",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "ควบคุมการแทรกเฟรมเรียลไทม์และแถบลอยวัด FPS ตก"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 10, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, NexusFrameGenService::class.java).apply {
            action = ACTION_STOP_ALL
        }
        val stopPending = PendingIntent.getService(
            this, 11, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_nav_dashboard)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, "หยุด", stopPending)
            .build()
    }

    private fun updateNotification(title: String, text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.notify(NOTIF_ID, buildNotification(title, text))
        } catch (_: Throwable) {
        }
    }

    private data class DisplayInfoData(val w: Int, val h: Int, val dpi: Int, val maxHz: Float, val maxModeId: Int)

    companion object {
        private const val CHANNEL_ID = "nexus_framegen_channel"
        private const val NOTIF_ID = 2305

        const val ACTION_START_FRAMEGEN = "com.nexus.androidoptimizer.ACTION_START_FRAMEGEN"
        const val ACTION_STOP_FRAMEGEN = "com.nexus.androidoptimizer.ACTION_STOP_FRAMEGEN"
        const val ACTION_START_HUD_ONLY = "com.nexus.androidoptimizer.ACTION_START_HUD_ONLY"
        const val ACTION_UPDATE_OPTIONS = "com.nexus.androidoptimizer.ACTION_UPDATE_OPTIONS"
        const val ACTION_STOP_ALL = "com.nexus.androidoptimizer.ACTION_STOP_ALL"

        const val EXTRA_RESULT_CODE = "fg_result_code"
        const val EXTRA_RESULT_DATA = "fg_result_data"
        const val EXTRA_MULTIPLIER = "fg_multiplier"
        const val EXTRA_FAST_FLOW = "fg_fast_flow"

        fun startFrameGen(
            context: Context,
            resultCode: Int,
            data: Intent,
            multiplier: Int,
            fastFlow: Boolean,
        ) {
            val intent = Intent(context, NexusFrameGenService::class.java).apply {
                action = ACTION_START_FRAMEGEN
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_MULTIPLIER, multiplier)
                putExtra(EXTRA_FAST_FLOW, fastFlow)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun startFloatingHudOnly(context: Context) {
            val intent = Intent(context, NexusFrameGenService::class.java).apply {
                action = ACTION_START_HUD_ONLY
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun updateLiveOptions(context: Context, multiplier: Int, fastFlow: Boolean) {
            if (!FrameGenStateHolder.liveState.value.active) return
            val intent = Intent(context, NexusFrameGenService::class.java).apply {
                action = ACTION_UPDATE_OPTIONS
                putExtra(EXTRA_MULTIPLIER, multiplier)
                putExtra(EXTRA_FAST_FLOW, fastFlow)
            }
            try {
                context.startService(intent)
            } catch (_: Throwable) {
            }
        }

        fun stopAll(context: Context) {
            val intent = Intent(context, NexusFrameGenService::class.java).apply {
                action = ACTION_STOP_ALL
            }
            try {
                context.startService(intent)
            } catch (_: Throwable) {
                context.stopService(Intent(context, NexusFrameGenService::class.java))
            }
        }
    }
}
