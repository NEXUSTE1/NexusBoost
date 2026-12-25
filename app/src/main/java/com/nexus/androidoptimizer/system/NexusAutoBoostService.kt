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

data class AutoBoostLiveStatus(
    val running: Boolean = false,
    val activeGamePkg: String? = null,
    val lastActionTh: String = "ปิดการทำงานอัตโนมัติ",
    val boostCyclesCompleted: Int = 0,
    val cpuFloorPct: Int = 30,
    val thermalGuardActive: Boolean = false,
)

/**
 * Persistent Foreground Service powering the Master ON/OFF Automatic Booster & Game Overclock Guard.
 * Runs Nexus NX2 kernels (`memory_pressure.nx2`, `game_overclock_governor.nx2`) in a low-overhead
 * background loop, auto-detects launched games via UsageStatsManager, sweeps background RAM hogs
 * only when needed, applies/restores hardware boost cleanly, and stops with zero leaks on OFF.
 */
class NexusAutoBoostService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null

    private lateinit var telemetryReader: SystemTelemetryReader
    private lateinit var optimizerEngine: AndroidOptimizerEngine
    private lateinit var ocEngine: GameOverclockEngine

    private var lastAppliedGamePkg: String? = null
    private var lastTrimTimestampMs: Long = 0L
    private var boostCycles: Int = 0

    override fun onCreate() {
        super.onCreate()
        NexusNative.ensureInitialized()
        telemetryReader = SystemTelemetryReader(this)
        optimizerEngine = AndroidOptimizerEngine(this)
        ocEngine = GameOverclockEngine(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ocEngine.setAutoBoostEnabled(false)
            shutdownCleanly()
            return START_NOT_STICKY
        }

        ocEngine.setAutoBoostEnabled(true)
        val notif = buildNotification("Nexus Auto-Boost เปิดทำงาน", "กำลังเฝ้าคุม RAM, เฟรมเรต และเกมอัตโนมัติ")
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
            lastActionTh = "เปิดทำงานอัตโนมัติแล้ว (Nexus NX2 Governor Active)"
        )

        monitorJob = serviceScope.launch {
            while (isActive && ocEngine.isAutoBoostEnabled()) {
                try {
                    val snap = telemetryReader.readSnapshot()
                    val mem = NexusNative.classifyMemory(
                        snap.totalRamKb, snap.availRamKb, snap.cachedRamKb,
                        snap.swapTotalKb, snap.swapFreeKb, snap.lowMemThresholdKb
                    )
                    val fgPkg = ocEngine.detectForegroundPackage()
                    val inGame = fgPkg != null && ocEngine.isKnownGamePackage(fgPkg)
                    val tier = ocEngine.getOverclockTier()
                    val priv = optimizerEngine.checkPrivileges()

                    // Evaluate Nexus NX2 Game Overclock Governor!
                    val plan = NexusNative.computeGameOverclock(
                        ocLevel = tier.level,
                        inGame = inGame,
                        frameScore = 82, // conservative background estimate when overlay inactive
                        memPressure = mem.compositePressure,
                        tempCx10 = (snap.tempCelsius * 10f).toInt(),
                        batteryPct = snap.batteryPct,
                    )

                    var actionText = if (inGame) {
                        "กำลังเร่งประสิทธิภาพเกม: $fgPkg (CPU Floor ${plan.targetCpuMinPct}%)"
                    } else {
                        "เฝ้าระวังอัตโนมัติ • RAM ${mem.ramUsedPct}% • ${String.format(java.util.Locale.US, "%.1f°C", snap.tempCelsius)}"
                    }

                    // 1. Apply Game Overclock whenever a game enters foreground (or tier > 0 in game)
                    if (inGame && fgPkg != lastAppliedGamePkg) {
                        lastAppliedGamePkg = fgPkg
                        optimizerEngine.runSmartBoost(PerformanceMode.GAME)
                        val ocRes = ocEngine.applyOverclockPlan(plan, fgPkg, snap.displayRefreshHz, priv)
                        boostCycles++
                        actionText = "⚡ ตรวจพบเกม $fgPkg: ${ocRes.summaryTh}"
                    } else if (!inGame && lastAppliedGamePkg != null) {
                        // Game closed -> safely restore hardware clocks!
                        lastAppliedGamePkg = null
                        ocEngine.restoreHardwareClocks(priv)
                        actionText = "ออกจากเกมแล้ว • คืนค่าความเร็วปกติเพื่อประหยัดแบต"
                    } else if (plan.shouldAutoTrimRam && (System.currentTimeMillis() - lastTrimTimestampMs) > 25_000L) {
                        // Automatic periodic RAM sweep when NX2 detects high pressure
                        lastTrimTimestampMs = System.currentTimeMillis()
                        val rep = optimizerEngine.runSmartBoost(
                            if (inGame) PerformanceMode.GAME else optimizerEngine.getSelectedMode()
                        )
                        boostCycles++
                        actionText = "Auto-Trim RAM (+${rep.ramFreedMb} MB) • แรงดัน ${rep.pressureAfter}%"
                    } else if (plan.thermalGuardActive && inGame && priv.hasRootAccess) {
                        // Re-apply stepped-down clocks smoothly when overheating
                        ocEngine.applyOverclockPlan(plan, fgPkg, snap.displayRefreshHz, priv)
                        actionText = "Thermal Guard ทำงาน (${String.format(java.util.Locale.US, "%.1f°C", snap.tempCelsius)}) ลดความร้อนกันเฟรมตก"
                    }

                    _liveStatus.value = AutoBoostLiveStatus(
                        running = true,
                        activeGamePkg = if (inGame) fgPkg else null,
                        lastActionTh = actionText,
                        boostCyclesCompleted = boostCycles,
                        cpuFloorPct = plan.targetCpuMinPct,
                        thermalGuardActive = plan.thermalGuardActive,
                    )

                    val title = if (inGame) {
                        "Nexus Game OC Active (${tier.labelTh})"
                    } else {
                        "Nexus Auto-Boost กำลังทำงาน (${tier.labelTh})"
                    }
                    updateNotification(title, actionText)
                } catch (_: Throwable) {
                }

                // Faster polling (4s) while gaming or high tier, gentler (8s) when idle to save battery
                delay(if (lastAppliedGamePkg != null) 4_000L else 8_000L)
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
                    lastActionTh = "ปิดการทำงานอัตโนมัติแล้ว (คืนค่า OS ปกติ)"
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        _liveStatus.value = _liveStatus.value.copy(running = false)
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
                description = "แสดงสถานะการทำงานอัตโนมัติของ Nexus Auto-Boost & Game Overclock"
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
            .addAction(0, "ปิดการทำงาน", stopPending)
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
