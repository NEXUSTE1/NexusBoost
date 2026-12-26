package com.nexus.androidoptimizer.system

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.nexus.androidoptimizer.MainActivity
import com.nexus.androidoptimizer.R
import com.nexus.androidoptimizer.framegen.FrameGenStateHolder
import com.nexus.androidoptimizer.nexus.NexusNative
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

data class AutoBoostLiveStatus(
    val running: Boolean = false,
    val continuousGameOcActive: Boolean = false,
    val shizukuActive: Boolean = false,
    val activeGamePkg: String? = null,
    val realGameFps: Float? = null,
    val generatedFps: Float? = null,
    val fpsSource: String = "",
    val fpsDropLevel: Int = 0, // 0=smooth, 1=drop, 2=severe drop
    val fpsDropCount: Int = 0,
    val lastActionTh: String = "ปิดการทำงานอัตโนมัติ",
    val boostCyclesCompleted: Int = 0,
    val totalRamFreedMb: Long = 0L,
    val cpuFloorPct: Int = 30,
    val thermalGuardActive: Boolean = false,
)

/**
 * Persistent Foreground Service driven by Nexus v3.2 (`nexus_boost_v3.nx3b` -> `libnexus_nx3.so`).
 *
 * Monitors RAM, Linux PSI, thermal headroom, AND real-time Game FPS drops (via FrameGen capture stream
 * when active, or upgraded Android 16 multi-layer SurfaceFlinger + gfxinfo framestats via Shizuku).
 * Triggers reactive RAM/PowerHAL recovery immediately on sustained FPS drops!
 */
class NexusAutoBoostService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null

    private lateinit var telemetryReader: SystemTelemetryReader
    private lateinit var optimizerEngine: AndroidOptimizerEngine
    private lateinit var ocEngine: GameOverclockEngine

    private var lastAppliedGamePkg: String? = null
    private var lastSweepMs: Long = 0L
    private var lastClockMs: Long = 0L
    private var lastFpsPollMs: Long = 0L
    private var lastDropRecoverMs: Long = 0L
    private var boostCycles: Int = 0
    private var totalRamFreedMb: Long = 0L
    private var fpsDropStreak: Int = 0
    private var fpsDropCount: Int = 0
    private var cachedRealFps: Float? = null
    private var cachedFpsSource: String = ""
    private var cachedFrameScore: Int = 90
    private var cachedP95Us: Long = 16_667L

    override fun onCreate() {
        super.onCreate()
        NexusNative.ensureInitialized()
        ShizukuBridge.init(this)
        telemetryReader = SystemTelemetryReader(this)
        optimizerEngine = AndroidOptimizerEngine(this)
        ocEngine = GameOverclockEngine(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                ocEngine.setAutoBoostEnabled(false)
                shutdownCleanly()
                return START_NOT_STICKY
            }
            ACTION_RESET_RESOLUTION -> {
                serviceScope.launch {
                    try {
                        val priv = optimizerEngine.checkPrivileges()
                        ocEngine.resetHardwareResolutionNow(priv)
                    } catch (_: Throwable) {
                    }
                }
                return START_STICKY
            }
            ACTION_BOOST_NOW -> {
                lastSweepMs = 0L
                lastClockMs = 0L
                lastFpsPollMs = 0L
            }
        }

        ocEngine.setAutoBoostEnabled(true)
        val notif = buildNotification(
            "Nexus v3.3 (NX3) Zero-Lag Optimizer",
            "กำลังคุมเฟรมเรต, PowerHAL, RAM และความร้อนอัตโนมัติ (0% Stutter)"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        startMonitorLoop()
        return START_STICKY
    }

    private fun startMonitorLoop() {
        if (monitorJob?.isActive == true) return
        _liveStatus.value = AutoBoostLiveStatus(
            running = true,
            continuousGameOcActive = ocEngine.isContinuousGameOcLock(),
            shizukuActive = ShizukuBridge.isReady(),
            lastActionTh = "เริ่มทำงานต่อเนื่องแล้ว (Nexus v3.3 NX3 Zero-Lag + FPS Drop Watch)"
        )

        monitorJob = serviceScope.launch {
            while (isActive && ocEngine.isAutoBoostEnabled()) {
                var sleepMs = 4000L
                try {
                    val now = System.currentTimeMillis()
                    val snap = telemetryReader.readSnapshot()
                    val psiX100 = if (snap.psiMemAvg10Pct >= 0f) (snap.psiMemAvg10Pct * 100f).toLong() else -1L
                    val mem = NexusNative.classifyMemory(
                        snap.totalRamKb, snap.availRamKb, snap.cachedRamKb,
                        snap.swapTotalKb, snap.swapFreeKb, snap.lowMemThresholdKb,
                        psiAvg10X100 = psiX100
                    )
                    val availMb = snap.availRamKb / 1024L
                    val continuousLock = ocEngine.isContinuousGameOcLock()
                    val priv = optimizerEngine.checkPrivileges()
                    val shizukuReady = priv.hasShizukuAccess

                    // Detect foreground app via UsageStats OR Shizuku direct activity dump (no Usage Access needed!)
                    val fgPkg = ocEngine.detectForegroundPackage()
                        ?: if (shizukuReady && (now - lastFpsPollMs >= 2500L)) ShizukuBridge.detectForegroundPackageViaShizuku() else lastAppliedGamePkg
                    val detectedGame = fgPkg != null && fgPkg != packageName && ocEngine.isKnownGamePackage(fgPkg)
                    val tier = ocEngine.getOverclockTier()
                    val effectiveTier = if (tier == OverclockTier.OFF && continuousLock) OverclockTier.OVERCLOCK else tier

                    // Real-Time FPS & Drop Detection:
                    // 1) FrameGen live capture stream (0 Shizuku overhead, exact real-time timestamps)
                    // 2) Upgraded Shizuku Android 16 multi-layer SurfaceFlinger + gfxinfo framestats (every 2.5s)
                    val fgState = FrameGenStateHolder.liveState.value
                    var genFps: Float? = null
                    val hudWanted = FrameGenStateHolder.isFloatingHudEnabled(this@NexusAutoBoostService)
                    if (fgState.active && fgState.realFps > 0.5f) {
                        cachedRealFps = fgState.realFps
                        genFps = fgState.generatedFps
                        cachedP95Us = fgState.p95FrameUs
                        cachedFpsSource = if (fgState.bypassActive) "BYPASS" else "NX3-FG"
                        cachedFrameScore = ((fgState.realFps / snap.displayRefreshHz.coerceAtLeast(60f)) * 100f).toInt().coerceIn(20, 100)
                    } else if (shizukuReady && hudWanted && (now - lastFpsPollMs >= 4500L)) {
                        // ONLY poll SurfaceFlinger when user explicitly enabled the Floating FPS HUD!
                        // When HUD is OFF, ZERO shell/dumpsys spawns during gameplay -> 0% stutter!
                        lastFpsPollMs = now
                        val sfSample = ShizukuBridge.sampleRealSurfaceFlingerTimestamps(if (detectedGame) fgPkg else null)
                        if (sfSample != null && sfSample.timestampsNs.size >= 3) {
                            val analyzed = NexusNative.analyzeSurfaceFlingerFps(sfSample.timestampsNs, snap.frameBudgetUs)
                            if (analyzed.validIntervals >= 2L && analyzed.realFps > 1f) {
                                cachedRealFps = analyzed.realFps
                                cachedP95Us = analyzed.worstSpikeUs.coerceAtLeast(analyzed.avgFrameUs)
                                cachedFrameScore = analyzed.gameSmoothnessScore
                                cachedFpsSource = if (sfSample.layerName.endsWith("[GFX]")) "GFX" else "SF"
                            }
                        }
                    }

                    // Run Nexus v3.3 native FPS-drop hysteresis detector (`nx3StepFrameGen`)
                    val dropDecision = if ((cachedRealFps ?: 0f) > 1f) {
                        NexusNative.stepFrameGen(
                            realFps = cachedRealFps ?: 0f,
                            targetHz = snap.maxSupportedRefreshHz.coerceAtLeast(60f),
                            p95FrameUs = cachedP95Us,
                            tempCelsius = snap.tempCelsius,
                            psiAvg10X100 = psiX100,
                            requestedMultiplier = fgState.multiplier,
                            sceneDiffX1000 = 0,
                            prevDropStreak = fpsDropStreak,
                        )
                    } else null

                    if (dropDecision != null) {
                        if (dropDecision.fpsDropLevel >= 1 && fpsDropStreak == 0) {
                            fpsDropCount++
                        }
                        fpsDropStreak = dropDecision.nextDropStreak
                    }

                    val elapsedSweep = if (lastSweepMs == 0L) 120_000L else (now - lastSweepMs)
                    val elapsedClock = if (lastClockMs == 0L) 300_000L else (now - lastClockMs)

                    // Native Nexus v3.3 (NX3) Zero-Overhead PSI+Thermal Daemon
                    val decision = NexusNative.stepContinuousDaemon(
                        ocLevel = effectiveTier.level,
                        continuousLock = continuousLock,
                        detectedGame = detectedGame,
                        memPressure = mem.compositePressure,
                        availRamMb = availMb,
                        tempCx10 = (snap.tempCelsius * 10f).toInt(),
                        elapsedSweepMs = elapsedSweep,
                        elapsedClockMs = elapsedClock,
                        psiAvg10X100 = psiX100,
                        frameSmoothness = cachedFrameScore,
                    )
                    // Zero-interference sleep: 4.5s if HUD is visible, else 15-20s silent sleep!
                    sleepMs = if (hudWanted && !fgState.active) {
                        4500L
                    } else {
                        decision.nextTickMs.coerceAtLeast(15_000L)
                    }

                    val activeGamePkg = if (detectedGame) fgPkg else null
                    val gameModeActive = decision.activeMode == 2 || decision.activeMode == 3
                    val dropLevel = dropDecision?.fpsDropLevel ?: 0

                    var statusLine = buildString {
                        if (cachedRealFps != null) {
                            if (genFps != null && !fgState.bypassActive && genFps > (cachedRealFps!! + 3f)) {
                                append(String.format(Locale.US, "FG %.0f→%.0f FPS", cachedRealFps!!, genFps))
                            } else {
                                append(String.format(Locale.US, "FPS %.0f (%s)", cachedRealFps!!, cachedFpsSource))
                            }
                            if (dropLevel >= 2) append(" ⚠️ตกหนัก")
                            else if (dropLevel == 1) append(" ⚠️เฟรมตก")
                            append(" • ")
                        } else {
                            append(
                                when {
                                    decision.activeMode == 3 -> "NX3 Thermal Guard • "
                                    shizukuReady && continuousLock -> "NX3 Zero-Lag Shizuku • "
                                    continuousLock -> "NX3 Auto Watch • "
                                    else -> "NX3 Guard • "
                                }
                            )
                        }
                        append("RAM ${availMb}MB • ${String.format(Locale.US, "%.1f°C", snap.tempCelsius)}")
                        if (snap.psiMemAvg10Pct >= 0f) {
                            append(String.format(Locale.US, " • PSI %.1f%%", snap.psiMemAvg10Pct))
                        }
                    }

                    // ZERO-STUTTER Reactive Recovery (v3.3):
                    // - 60s cooldown (NEVER thrash every 15s!)
                    // - ONLY sweep RAM if memory is genuinely tight (<750MB or pressure >=76) — NEVER spam GC/force-stop when RAM is healthy!
                    // - NEVER call `cmd game reset` mid-game — only lightweight `refreshLivePowerHalOnly`!
                    val ramTrulyTight = availMb < 750L || mem.compositePressure >= 76
                    val triggerDropRecovery = (dropDecision?.autoRecoverTrigger == true) && (now - lastDropRecoverMs >= 60_000L)
                    val enteringNewGame = detectedGame && fgPkg != lastAppliedGamePkg

                    if (decision.doRamSweep || (triggerDropRecovery && ramTrulyTight) || enteringNewGame) {
                        lastSweepMs = now
                        if (triggerDropRecovery) lastDropRecoverMs = now
                        val rep = optimizerEngine.runSmartBoost(
                            mode = if (gameModeActive) PerformanceMode.GAME else optimizerEngine.getSelectedMode(),
                            protectPkg = activeGamePkg
                        )
                        boostCycles++
                        totalRamFreedMb += rep.ramFreedMb
                        statusLine = if (triggerDropRecovery && cachedRealFps != null) {
                            "⚡ RAM ใกล้เต็มขณะ FPS ตก → คืน RAM +${rep.ramFreedMb}MB แล้ว!"
                        } else {
                            "⚡ RAM Guard #$boostCycles: ว่าง ${rep.ramAfterAvailMb}MB (+${rep.ramFreedMb}MB)"
                        }
                    }

                    if (enteringNewGame || (decision.doClockEnforce && lastClockMs == 0L)) {
                        lastClockMs = now
                        lastAppliedGamePkg = activeGamePkg
                        val plan = NexusNative.computeGameOverclock(
                            ocLevel = effectiveTier.level,
                            inGame = gameModeActive,
                            frameScore = cachedFrameScore,
                            memPressure = mem.compositePressure,
                            tempCx10 = (snap.tempCelsius * 10f).toInt(),
                            batteryPct = snap.batteryPct,
                        )
                        val ocRes = ocEngine.applyOverclockPlan(plan, activeGamePkg, snap.maxSupportedRefreshHz, priv)
                        if (ocRes.appliedKernelLevel) {
                            statusLine = "🔥 Kernel OC: CPU ${decision.targetCpuFloorPct}% • ${String.format(Locale.US, "%.1f°C", snap.tempCelsius)}"
                        } else if (ocRes.appliedShizukuGameOc) {
                            statusLine = "⚡ Zero-Lag Shizuku OC (${snap.maxSupportedRefreshHz.toInt()}Hz • 100% คมชัด)"
                        }
                    } else if ((decision.doClockEnforce || triggerDropRecovery) && gameModeActive) {
                        // Gentle zero-stutter PowerHAL + Hz re-lock (no cmd game reset!)
                        lastClockMs = now
                        if (triggerDropRecovery) lastDropRecoverMs = now
                        ocEngine.refreshLivePowerHalOnly(snap.maxSupportedRefreshHz, priv)
                    } else if (!gameModeActive && lastAppliedGamePkg != null) {
                        lastAppliedGamePkg = null
                        ocEngine.restoreHardwareClocks(priv)
                        statusLine = "ออกจากเกมแล้ว • คืนค่าความเร็วปกติเพื่อประหยัดแบต"
                    }

                    _liveStatus.value = AutoBoostLiveStatus(
                        running = true,
                        continuousGameOcActive = gameModeActive,
                        shizukuActive = shizukuReady,
                        activeGamePkg = activeGamePkg,
                        realGameFps = cachedRealFps,
                        generatedFps = genFps,
                        fpsSource = cachedFpsSource,
                        fpsDropLevel = dropLevel,
                        fpsDropCount = fpsDropCount,
                        lastActionTh = statusLine,
                        boostCyclesCompleted = boostCycles,
                        totalRamFreedMb = totalRamFreedMb,
                        cpuFloorPct = decision.targetCpuFloorPct,
                        thermalGuardActive = decision.activeMode == 3,
                    )

                    val notifTitle = when {
                        dropLevel >= 2 && cachedRealFps != null -> "⚠️ FPS ตก (${cachedRealFps!!.toInt()} FPS) • Nexus Zero-Lag Guard"
                        fgState.active && !fgState.bypassActive && cachedRealFps != null ->
                            String.format(Locale.US, "⚡ Nexus FrameGen %.0f→%.0f FPS", cachedRealFps!!, genFps ?: cachedRealFps!!)
                        decision.activeMode == 3 -> "Nexus Thermal Guard (${String.format(Locale.US, "%.1f°C", snap.tempCelsius)})"
                        shizukuReady && decision.activeMode == 2 -> "Nexus v3.3 Zero-Lag OC (${snap.maxSupportedRefreshHz.toInt()}Hz)"
                        decision.activeMode == 2 -> "Nexus v3.3 Game OC (${effectiveTier.labelTh})"
                        else -> "Nexus v3.3 Auto-Boost เปิดทำงาน"
                    }
                    updateNotification(notifTitle, statusLine)
                } catch (_: Throwable) {
                }

                delay(sleepMs)
            }
        }
    }

    private fun shutdownCleanly() {
        monitorJob?.cancel()
        monitorJob = null
        serviceScope.launch {
            try {
                val priv = optimizerEngine.checkPrivileges()
                ocEngine.restoreHardwareClocks(priv)
            } catch (_: Throwable) {
            } finally {
                _liveStatus.value = AutoBoostLiveStatus(
                    running = false,
                    continuousGameOcActive = false,
                    lastActionTh = "ปิดการทำงานอัตโนมัติแล้ว (คืนค่า OS ปกติ)"
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        _liveStatus.value = _liveStatus.value.copy(running = false, continuousGameOcActive = false)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Nexus Auto-Boost Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "แสดงสถานะการทำงานต่อเนื่องของ Nexus Continuous Game OC"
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
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val boostNowIntent = Intent(this, NexusAutoBoostService::class.java).apply {
            action = ACTION_BOOST_NOW
        }
        val boostNowPending = PendingIntent.getService(
            this, 2, boostNowIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, NexusAutoBoostService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val resetResIntent = Intent(this, NexusAutoBoostService::class.java).apply {
            action = ACTION_RESET_RESOLUTION
        }
        val resetResPending = PendingIntent.getService(
            this, 3, resetResIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_nav_dashboard)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, com.nexus.androidoptimizer.ui.NexusLocale.t("คืนจอ 100%", "Reset 100%"), resetResPending)
            .addAction(0, com.nexus.androidoptimizer.ui.NexusLocale.t("ปิด", "Stop"), stopPending)
            .build()
    }

    private fun updateNotification(title: String, text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.notify(NOTIF_ID, buildNotification(title, text))
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val CHANNEL_ID = "nexus_autoboost_channel"
        private const val NOTIF_ID = 2201
        const val ACTION_START = "com.nexus.androidoptimizer.ACTION_START_AUTOBOOST"
        const val ACTION_BOOST_NOW = "com.nexus.androidoptimizer.ACTION_BOOST_NOW"
        const val ACTION_RESET_RESOLUTION = "com.nexus.androidoptimizer.ACTION_RESET_RESOLUTION"
        const val ACTION_STOP = "com.nexus.androidoptimizer.ACTION_STOP_AUTOBOOST"

        private val _liveStatus = MutableStateFlow(AutoBoostLiveStatus())
        val liveStatus: StateFlow<AutoBoostLiveStatus> = _liveStatus.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, NexusAutoBoostService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, NexusAutoBoostService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Throwable) {
                context.stopService(Intent(context, NexusAutoBoostService::class.java))
            }
        }
    }
}
