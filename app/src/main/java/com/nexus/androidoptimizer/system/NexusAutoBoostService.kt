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
    val lastActionTh: String = "ปิดการทำงานอัตโนมัติ",
    val boostCyclesCompleted: Int = 0,
    val totalRamFreedMb: Long = 0L,
    val cpuFloorPct: Int = 30,
    val thermalGuardActive: Boolean = false,
)

/**
 * Persistent Foreground Service driven on every tick by Nexus NX2 (`continuous_oc_daemon.nx2`
 * and `surfaceflinger_fps.nx2` compiled into `libnexus_opt.so`).
 *
 * Works CONTINUOUSLY in Roblox & all games EVEN WITHOUT Usage Access (bypassing Android 13-16
 * Restricted Settings block) when Continuous Game OC Lock is enabled (default ON!).
 * When Shizuku is connected, enforces real Android 12-16 PowerHAL Fixed-Performance + Game Mode
 * + GPU Downscale and reads real SurfaceFlinger Game FPS continuously!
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
    private var boostCycles: Int = 0
    private var totalRamFreedMb: Long = 0L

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
            ACTION_BOOST_NOW -> {
                // Force immediate sweep on next tick without blocking UI
                lastSweepMs = 0L
                lastClockMs = 0L
            }
        }

        ocEngine.setAutoBoostEnabled(true)
        val notif = buildNotification(
            "Nexus Continuous OC เปิดทำงาน",
            "กำลังรัน Nexus NX2 Daemon คุมเกมและ RAM ต่อเนื่องอัตโนมัติ"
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
            lastActionTh = "เริ่มทำงานต่อเนื่องแล้ว (Nexus NX2 Continuous Daemon)"
        )

        monitorJob = serviceScope.launch {
            while (isActive && ocEngine.isAutoBoostEnabled()) {
                var sleepMs = 4000L
                try {
                    val now = System.currentTimeMillis()
                    val snap = telemetryReader.readSnapshot()
                    val mem = NexusNative.classifyMemory(
                        snap.totalRamKb, snap.availRamKb, snap.cachedRamKb,
                        snap.swapTotalKb, snap.swapFreeKb, snap.lowMemThresholdKb
                    )
                    val availMb = snap.availRamKb / 1024L
                    val continuousLock = ocEngine.isContinuousGameOcLock()
                    val fgPkg = ocEngine.detectForegroundPackage()
                    val detectedGame = fgPkg != null && ocEngine.isKnownGamePackage(fgPkg)
                    val tier = ocEngine.getOverclockTier()
                    val effectiveTier = if (tier == OverclockTier.OFF && continuousLock) OverclockTier.OVERCLOCK else tier
                    val priv = optimizerEngine.checkPrivileges()
                    val shizukuReady = priv.hasShizukuAccess

                    val elapsedSweep = if (lastSweepMs == 0L) 60_000L else (now - lastSweepMs)
                    val elapsedClock = if (lastClockMs == 0L) 60_000L else (now - lastClockMs)

                    // Native Nexus NX2 Continuous Daemon State Machine (continuous_oc_daemon.nx2)
                    val decision = NexusNative.stepContinuousDaemon(
                        ocLevel = effectiveTier.level,
                        continuousLock = continuousLock,
                        detectedGame = detectedGame,
                        memPressure = mem.compositePressure,
                        availRamMb = availMb,
                        tempCx10 = (snap.tempCelsius * 10f).toInt(),
                        elapsedSweepMs = elapsedSweep,
                        elapsedClockMs = elapsedClock,
                    )
                    sleepMs = decision.nextTickMs

                    val activeGamePkg = if (detectedGame) fgPkg else null
                    val gameModeActive = decision.activeMode == 2 || decision.activeMode == 3

                    // Sample REAL SurfaceFlinger Game FPS via Shizuku + Nexus NX2 (`surfaceflinger_fps.nx2`)
                    var liveRealFps: Float? = null
                    var liveFrameScore = 78
                    if (shizukuReady && gameModeActive) {
                        val sfSample = ShizukuBridge.sampleRealSurfaceFlingerTimestamps(activeGamePkg)
                        if (sfSample != null && sfSample.timestampsNs.size >= 3) {
                            val sfRes = NexusNative.analyzeSurfaceFlingerFps(sfSample.timestampsNs, snap.frameBudgetUs)
                            if (sfRes.validIntervals >= 2L) {
                                liveRealFps = sfRes.realFps
                                liveFrameScore = sfRes.gameSmoothnessScore
                            }
                        }
                    }

                    var statusLine = buildString {
                        append(
                            when {
                                decision.activeMode == 3 -> "Thermal Guard"
                                shizukuReady && continuousLock -> "Shizuku Real OC"
                                continuousLock -> "Continuous OC"
                                else -> "Auto Guard"
                            }
                        )
                        if (liveRealFps != null) {
                            append(" • เกมจริง ${String.format(Locale.US, "%.1f", liveRealFps)} FPS")
                        }
                        append(" • RAM ว่าง ${availMb}MB (${mem.ramUsedPct}%) • ${String.format(Locale.US, "%.1f°C", snap.tempCelsius)}")
                    }

                    // 1. Continuous Automatic RAM & Background Process Sweeper (zero manual tapping!)
                    if (decision.doRamSweep || (detectedGame && fgPkg != lastAppliedGamePkg)) {
                        lastSweepMs = now
                        val rep = optimizerEngine.runSmartBoost(
                            mode = if (gameModeActive) PerformanceMode.GAME else optimizerEngine.getSelectedMode(),
                            protectPkg = activeGamePkg
                        )
                        boostCycles++
                        totalRamFreedMb += rep.ramFreedMb
                        val fpsTag = liveRealFps?.let { " • เกมจริง ${String.format(Locale.US, "%.1f", it)} FPS" } ?: ""
                        statusLine = "⚡ Auto-Sweep #$boostCycles: ว่าง ${rep.ramAfterAvailMb}MB (+${rep.ramFreedMb}MB)$fpsTag"
                    }

                    // 2. Continuous Clock / Shizuku Game Mode Reinforcement (defeats OEM daemon resets!)
                    if (decision.doClockEnforce || (detectedGame && fgPkg != lastAppliedGamePkg)) {
                        lastClockMs = now
                        lastAppliedGamePkg = activeGamePkg
                        val plan = NexusNative.computeGameOverclock(
                            ocLevel = effectiveTier.level,
                            inGame = gameModeActive,
                            frameScore = liveFrameScore,
                            memPressure = mem.compositePressure,
                            tempCx10 = (snap.tempCelsius * 10f).toInt(),
                            batteryPct = snap.batteryPct,
                        )
                        val ocRes = ocEngine.applyOverclockPlan(plan, activeGamePkg, snap.maxSupportedRefreshHz, priv)
                        val fpsTag = liveRealFps?.let { " • เกมจริง ${String.format(Locale.US, "%.1f", it)} FPS" } ?: ""
                        if (ocRes.appliedKernelLevel) {
                            statusLine = "🔥 Kernel OC: CPU ${decision.targetCpuFloorPct}% • GPU T${decision.targetGpuTier}$fpsTag • ${String.format(Locale.US, "%.1f°C", snap.tempCelsius)}"
                        } else if (ocRes.appliedShizukuGameOc) {
                            statusLine = "⚡ Shizuku OC (${snap.maxSupportedRefreshHz.toInt()}Hz + Scale ${ocRes.activePlan.targetDownscaleX100}%)$fpsTag"
                        }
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
                        realGameFps = liveRealFps,
                        lastActionTh = statusLine,
                        boostCyclesCompleted = boostCycles,
                        totalRamFreedMb = totalRamFreedMb,
                        cpuFloorPct = decision.targetCpuFloorPct,
                        thermalGuardActive = decision.activeMode == 3,
                    )

                    val notifTitle = when {
                        decision.activeMode == 3 -> "Nexus Thermal Guard (${String.format(Locale.US, "%.1f°C", snap.tempCelsius)})"
                        liveRealFps != null -> "Nexus OC • เกมจริง ${String.format(Locale.US, "%.1f", liveRealFps)} FPS (#$boostCycles)"
                        shizukuReady && decision.activeMode == 2 -> "Nexus Shizuku Real OC (${effectiveTier.labelTh}) • #$boostCycles"
                        decision.activeMode == 2 -> "Nexus Continuous Game OC (${effectiveTier.labelTh}) • #$boostCycles"
                        else -> "Nexus Auto-Boost เปิดทำงาน • #$boostCycles"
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_nav_dashboard)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, "เร่งทันที", boostNowPending)
            .addAction(0, "ปิด", stopPending)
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
