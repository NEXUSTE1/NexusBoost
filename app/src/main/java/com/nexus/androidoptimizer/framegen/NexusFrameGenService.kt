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
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.nexus.androidoptimizer.MainActivity
import com.nexus.androidoptimizer.R
import com.nexus.androidoptimizer.system.NexusAutoBoostService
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
 * Android 14-16 Compliant Foreground Service hosting:
 * 1) Real-Time OpenGL ES 3.0 Optical-Flow Frame Generation (`MediaProjection` + GPU `TextureView` overlay)
 * 2) Standalone Floating FPS & FPS-Drop Monitor HUD (works even without MediaProjection!)
 *
 * Touch-Passthrough Safety on Android 12-16:
 * - If user enabled optional `NexusFrameGenAccessibilityService`: hosts a trusted
 *   `TYPE_ACCESSIBILITY_OVERLAY` at 100% full opacity (`alpha = 1.0f`) with full touch passthrough.
 * - Otherwise (default instant mode): hosts a `TYPE_APPLICATION_OVERLAY` `TextureView` with
 *   `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE` and `alpha <= InputManager.maximumObscuringOpacityForTouch - 0.02f`
 *   (~0.78f), guaranteeing 100% reliable touch passthrough without needing Accessibility!
 */
class NexusFrameGenService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var renderer: NexusFrameGenRenderer? = null

    private var overlayWm: WindowManager? = null
    private var overlayTextureView: TextureView? = null
    private var hud: FloatingFpsHud? = null
    private var hudSyncJob: Job? = null
    private var telemetryReader: SystemTelemetryReader? = null

    private var currentMultiplier: Int = 2
    private var currentFastFlow: Boolean = true
    private var frameGenRunning: Boolean = false
    private var hudOnlyRunning: Boolean = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post {
                stopFrameGenInternal("ระบบหยุดการจับภาพหน้าจอ (MediaProjection ถูกปิด)")
                if (!hudOnlyRunning) stopSelf()
            }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width >= 200 && height >= 200) {
                renderer?.updateCaptureSize(width, height)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        telemetryReader = SystemTelemetryReader(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_ALL -> {
                hudOnlyRunning = false
                FrameGenStateHolder.setFloatingHudEnabled(this, false)
                stopFrameGenInternal("ปิด FrameGen และแถบวัด FPS แล้ว")
                hideHud()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_FRAMEGEN -> {
                stopFrameGenInternal("ปิด FrameGen แล้ว")
                if (!hudOnlyRunning) {
                    hideHud()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_UPDATE_OPTIONS -> {
                currentMultiplier = intent.getIntExtra(EXTRA_MULTIPLIER, FrameGenStateHolder.getPreferredMultiplier(this)).coerceIn(2, 3)
                currentFastFlow = intent.getBooleanExtra(EXTRA_FAST_FLOW, FrameGenStateHolder.isFastFlowMode(this))
                renderer?.setOptions(currentMultiplier, currentFastFlow)
                return START_STICKY
            }
            ACTION_START_HUD_ONLY -> {
                if (!canShowAnyOverlay()) {
                    FrameGenStateHolder.setFloatingHudEnabled(this, false)
                    stopSelf()
                    return START_NOT_STICKY
                }
                val notif = buildNotification("Nexus Floating FPS & Drop Monitor", "กำลังแสดงแถบลอยวัด FPS เรียลไทม์")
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
                currentMultiplier = intent.getIntExtra(EXTRA_MULTIPLIER, FrameGenStateHolder.getPreferredMultiplier(this)).coerceIn(2, 3)
                currentFastFlow = intent.getBooleanExtra(EXTRA_FAST_FLOW, FrameGenStateHolder.isFastFlowMode(this))

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    FrameGenStateHolder.resetInactive("ผู้ใช้ยกเลิกการจับภาพหน้าจอ", null)
                    if (!hudOnlyRunning) stopSelf()
                    return START_NOT_STICKY
                }
                if (!canShowAnyOverlay()) {
                    FrameGenStateHolder.resetInactive(
                        "ต้องเปิดสิทธิ์ 'แสดงทับแอปอื่น (Overlay)' ก่อน",
                        "กรุณาอนุญาต Display over other apps เพื่อแสดงผล FrameGen"
                    )
                    if (!hudOnlyRunning) stopSelf()
                    return START_NOT_STICKY
                }

                // Android 14-16 STRICT RULE: startForeground(MEDIA_PROJECTION) MUST precede getMediaProjection()!
                val notif = buildNotification(
                    "⚡ Nexus FrameGen ${currentMultiplier}× กำลังทำงาน",
                    "แทรกเฟรมเรียลไทม์ด้วย Mali GLES 3.0 Optical Flow + ตรวจ FPS ตก"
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
        stopFrameGenInternal("กำลังเริ่มเซสชัน FrameGen ใหม่...")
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

        // Android 14-16 STRICT RULE: registerCallback MUST precede createVirtualDisplay()!
        mp.registerCallback(projectionCallback, mainHandler)
        mediaProjection = mp
        frameGenRunning = true

        val (rawW, rawH, densityDpi, maxHz) = queryDisplayInfo()
        val (capW, capH) = NexusFrameGenRenderer.scaleForMaliBandwidth(rawW, rawH)

        // Attach fullscreen touch-passthrough TextureView overlay on main thread
        val a11y = NexusFrameGenAccessibilityService.instance
        val useTrustedA11y = a11y != null
        val targetWm = a11y?.getOverlayWindowManager()
            ?: (getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
        if (targetWm == null) {
            stopFrameGenInternal("ไม่พบ WindowManager")
            return
        }

        val tv = TextureView(this).apply {
            isOpaque = false
        }

        val overlayType = when {
            useTrustedA11y -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }

        val safeAlpha = if (useTrustedA11y) {
            1.0f
        } else {
            resolveSafeTouchPassthroughAlpha()
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            alpha = safeAlpha
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                val r = NexusFrameGenRenderer(
                    outputSurfaceTexture = surface,
                    initialCaptureW = capW,
                    initialCaptureH = capH,
                    displayRefreshHz = maxHz,
                    fullOpacityTrustedMode = useTrustedA11y,
                    onInputSurfaceReady = { inputSurface: Surface, cw: Int, ch: Int ->
                        mainHandler.post {
                            attachVirtualDisplay(mp, inputSurface, cw, ch, densityDpi)
                        }
                    },
                    onFatalError = { errMsg ->
                        mainHandler.post {
                            stopFrameGenInternal("FrameGen หยุดทำงาน", errMsg)
                            if (!hudOnlyRunning) stopSelf()
                        }
                    }
                )
                r.updateOutputSize(width, height)
                renderer = r
                r.start(currentMultiplier, currentFastFlow)
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                renderer?.updateOutputSize(width, height)
                val (newCapW, newCapH) = NexusFrameGenRenderer.scaleForMaliBandwidth(width, height)
                renderer?.updateCaptureSize(newCapW, newCapH)
                try {
                    virtualDisplay?.resize(newCapW, newCapH, densityDpi)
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
            targetWm.addView(tv, lp)
            overlayWm = targetWm
            overlayTextureView = tv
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
                statusTh = "⚡ กำลังเปิด NX3 Optical-Flow ${currentMultiplier}× (รอภาพจากเกม...)",
                lastErrorTh = null,
            )
        }

        // Always show compact draggable FPS + Stop Pill above the game!
        ensureHudVisible()
        startHudSyncLoop()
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

    private fun queryDisplayInfo(): QuadDisplay {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(dm)
        val w = dm.widthPixels.coerceAtLeast(720)
        val h = dm.heightPixels.coerceAtLeast(720)
        val dpi = dm.densityDpi.coerceIn(160, 640)
        var maxHz = 60f
        try {
            @Suppress("DEPRECATION")
            val disp = wm?.defaultDisplay
            if (disp != null) {
                maxHz = disp.refreshRate.coerceAtLeast(60f)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    for (m in disp.supportedModes) {
                        if (m.refreshRate > maxHz) maxHz = m.refreshRate
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return QuadDisplay(w, h, dpi, maxHz)
    }

    private fun ensureHudVisible() {
        if (hud == null) {
            hud = FloatingFpsHud(this) {
                // 1-tap X button on floating pill cleanly stops FrameGen + HUD right from inside any game!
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
                    val fg = FrameGenStateHolder.liveState.value
                    val auto = NexusAutoBoostService.liveStatus.value
                    val tempC = telemetryReader?.readSnapshot()?.tempCelsius
                    if (fg.active) {
                        hud?.updateMetrics(
                            realFps = fg.realFps,
                            generatedFps = fg.generatedFps,
                            multiplier = fg.effectiveMultiplier,
                            frameGenActive = true,
                            fpsDropLevel = fg.fpsDropLevel,
                            sourceTag = "NX3-FG",
                            tempCelsius = tempC,
                        )
                        val title = String.format(
                            Locale.US,
                            "⚡ Nexus FrameGen %d× • %.0f→%.0f FPS",
                            fg.effectiveMultiplier, fg.realFps, fg.generatedFps
                        )
                        updateNotification(title, fg.statusTh)
                    } else {
                        hud?.updateMetrics(
                            realFps = auto.realGameFps,
                            generatedFps = null,
                            multiplier = 1,
                            frameGenActive = false,
                            fpsDropLevel = auto.fpsDropLevel,
                            sourceTag = auto.fpsSource,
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
        try {
            renderer?.stop()
        } catch (_: Throwable) {
        }
        renderer = null

        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
        mediaProjection = null

        try {
            val tv = overlayTextureView
            if (tv != null) overlayWm?.removeViewImmediate(tv)
        } catch (_: Throwable) {
        }
        overlayTextureView = null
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
            .addAction(0, "หยุด FrameGen", stopPending)
            .build()
    }

    private fun updateNotification(title: String, text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.notify(NOTIF_ID, buildNotification(title, text))
        } catch (_: Throwable) {
        }
    }

    private data class QuadDisplay(val w: Int, val h: Int, val dpi: Int, val maxHz: Float)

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
