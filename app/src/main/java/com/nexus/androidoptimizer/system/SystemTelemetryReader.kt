package com.nexus.androidoptimizer.system

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import android.view.Display
import android.view.WindowManager
import com.nexus.androidoptimizer.nexus.NexusNative
import java.io.File
import kotlin.math.roundToInt

data class DeviceTelemetry(
    val totalRamKb: Long,
    val availRamKb: Long,
    val cachedRamKb: Long,
    val swapTotalKb: Long,
    val swapFreeKb: Long,
    val lowMemThresholdKb: Long,
    val isLowMemory: Boolean,
    val cpuCores: Int,
    val cpuLoadPct: Int,
    val cpuAvgFreqMhz: Int,
    val cpuMaxFreqMhz: Int,
    val cpuGovernor: String,
    val tempCelsius: Float,
    val thermalStatusLabel: String,
    val batteryPct: Int,
    val isCharging: Boolean,
    val isPowerSaveMode: Boolean,
    val storageTotalBytes: Long,
    val storageFreeBytes: Long,
    val storageFreePct: Int,
    val displayRefreshHz: Float,
    val maxSupportedRefreshHz: Float = displayRefreshHz,
    val frameBudgetUs: Long,
    val windowAnimScale: Float,
    val transitionAnimScale: Float,
    val animatorDurationScale: Float,
    val deviceModel: String,
    val androidVersionLabel: String,
    val psiMemAvg10Pct: Float = -1f,
    val nativeProbeActive: Boolean = false,
) {
    val maxAnimScaleX100: Int
        get() = (maxOf(windowAnimScale, transitionAnimScale, animatorDurationScale) * 100f).roundToInt()
}

/**
 * Defensive hardware & Android OS telemetry reader.
 * Uses Nexus v3.1 (NX3) zero-alloc native kernel probe first (single-syscall /proc/meminfo,
 * Linux PSI /proc/pressure/memory, /sys/class/thermal, cpufreq), falling back gracefully to
 * Android ActivityManager/BatteryManager whenever SELinux restricts sysfs/procfs.
 */
class SystemTelemetryReader(private val context: Context) {

    private var prevCpuTotal: Long = -1L
    private var prevCpuIdle: Long = -1L

    fun readSnapshot(): DeviceTelemetry {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager

        // 0. Nexus v3.1 zero-alloc single-call native kernel hardware probe!
        val nx3Hw = NexusNative.probeHardwareNx3()

        // 1. Memory info (NX3 single-syscall /proc/meminfo + ActivityManager fallback)
        val amInfo = ActivityManager.MemoryInfo()
        try {
            am?.getMemoryInfo(amInfo)
        } catch (_: Throwable) {
        }
        val procMem = if (nx3Hw != null && nx3Hw.memOk) emptyMap() else readProcMemInfo()
        val totalRamKb = (
            if (nx3Hw != null && nx3Hw.memOk) nx3Hw.totalRamKb
            else procMem["MemTotal"] ?: (amInfo.totalMem / 1024L)
        ).coerceAtLeast(1L)
        val availRamKb = (
            if (amInfo.availMem > 0L) amInfo.availMem / 1024L
            else if (nx3Hw != null && nx3Hw.memOk) nx3Hw.availRamKb
            else procMem["MemAvailable"] ?: 0L
        ).coerceIn(0L, totalRamKb)
        val cachedRamKb = (
            if (nx3Hw != null && nx3Hw.memOk) nx3Hw.cachedRamKb + nx3Hw.buffersRamKb
            else (procMem["Cached"] ?: 0L) + (procMem["Buffers"] ?: 0L)
        ).coerceAtLeast(0L)
        val swapTotalKb = (
            if (nx3Hw != null && nx3Hw.memOk) nx3Hw.swapTotalKb
            else procMem["SwapTotal"] ?: 0L
        ).coerceAtLeast(0L)
        val swapFreeKb = (
            if (nx3Hw != null && nx3Hw.memOk) nx3Hw.swapFreeKb
            else procMem["SwapFree"] ?: 0L
        ).coerceIn(0L, swapTotalKb)
        val lowMemThreshKb = (amInfo.threshold / 1024L).coerceAtLeast(0L)
        val psiPct = if (nx3Hw != null && nx3Hw.psiMemAvg10X100 >= 0L) {
            nx3Hw.psiMemAvg10X100 / 100f
        } else {
            -1f
        }

        // 2. CPU cores, frequencies & utilization (NX3 zero-alloc cpufreq + fallback)
        val cores = (nx3Hw?.cpuCores ?: Runtime.getRuntime().availableProcessors()).coerceAtLeast(1)
        val (avgMhz, maxMhz, freqRatioPct, governor) = if (nx3Hw != null && nx3Hw.cpuAvgCurKhz > 0L) {
            val curM = (nx3Hw.cpuAvgCurKhz / 1000L).toInt()
            val maxM = (nx3Hw.cpuAvgMaxKhz / 1000L).toInt().coerceAtLeast(curM)
            val ratioP = (nx3Hw.cpuThrottleRatioX1000 / 10L).toInt().coerceIn(5, 100)
            val gov = try {
                File("/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor").readText().trim().ifEmpty { "schedutil" }
            } catch (_: Throwable) {
                "nx3-native"
            }
            CpuFreqSnapshot(curM, maxM, ratioP, gov)
        } else {
            readCpuFreqAndGovernor(cores)
        }
        val procStatPct = readProcStatCpuPct()
        val cpuLoadPct = (procStatPct ?: freqRatioPct).coerceIn(0, 100)

        // 3. Battery & Thermal (NX3 thermal scanner + BatteryManager fallback)
        val (batteryPct, batteryTempC, isCharging) = readBatteryInfo()
        val thermalTempC = if (nx3Hw != null && nx3Hw.thermalMc in 15_000L..115_000L) {
            nx3Hw.thermalMc / 1000f
        } else {
            readThermalTempFallback(batteryTempC)
        }
        val thermalLabel = readThermalStatusLabel(pm, thermalTempC)
        val powerSave = try {
            pm?.isPowerSaveMode == true
        } catch (_: Throwable) {
            false
        }

        // 4. Storage (StatFs on /data)
        val (storTotal, storFree) = readStorageStats()
        val storFreePct = if (storTotal > 0L) {
            ((storFree * 100L) / storTotal).toInt().coerceIn(0, 100)
        } else 50

        // 5. Display current & hardware maximum refresh rate
        val (refreshHz, maxSupportedHz) = readDisplayRefreshRates()
        val budgetUs = (1_000_000f / refreshHz).roundToInt().toLong().coerceIn(4_000L, 33_333L)

        // 6. System animation scales
        val winScale = readGlobalFloat(Settings.Global.WINDOW_ANIMATION_SCALE, 1.0f)
        val transScale = readGlobalFloat(Settings.Global.TRANSITION_ANIMATION_SCALE, 1.0f)
        val animScale = readGlobalFloat(Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f)

        val model = listOfNotNull(Build.MANUFACTURER, Build.MODEL)
            .joinToString(" ")
            .replaceFirstChar { it.uppercase() }
            .trim()
        val ver = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

        return DeviceTelemetry(
            totalRamKb = totalRamKb,
            availRamKb = availRamKb,
            cachedRamKb = cachedRamKb,
            swapTotalKb = swapTotalKb,
            swapFreeKb = swapFreeKb,
            lowMemThresholdKb = lowMemThreshKb,
            isLowMemory = amInfo.lowMemory,
            cpuCores = cores,
            cpuLoadPct = cpuLoadPct,
            cpuAvgFreqMhz = avgMhz,
            cpuMaxFreqMhz = maxMhz,
            cpuGovernor = governor,
            tempCelsius = thermalTempC,
            thermalStatusLabel = thermalLabel,
            batteryPct = batteryPct,
            isCharging = isCharging,
            isPowerSaveMode = powerSave,
            storageTotalBytes = storTotal,
            storageFreeBytes = storFree,
            storageFreePct = storFreePct,
            displayRefreshHz = refreshHz,
            maxSupportedRefreshHz = maxSupportedHz,
            frameBudgetUs = budgetUs,
            windowAnimScale = winScale,
            transitionAnimScale = transScale,
            animatorDurationScale = animScale,
            deviceModel = model.ifEmpty { "Android Device" },
            androidVersionLabel = ver,
            psiMemAvg10Pct = psiPct,
            nativeProbeActive = nx3Hw != null && nx3Hw.memOk,
        )
    }

    private fun readProcMemInfo(): Map<String, Long> {
        val map = HashMap<String, Long>(8)
        try {
            File("/proc/meminfo").bufferedReader().useLines { lines ->
                lines.take(32).forEach { line ->
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val key = line.substring(0, colon).trim()
                        if (key == "MemTotal" || key == "MemAvailable" || key == "Cached" ||
                            key == "Buffers" || key == "SwapTotal" || key == "SwapFree"
                        ) {
                            val parts = line.substring(colon + 1).trim().split(Regex("\\s+"))
                            val value = parts.firstOrNull()?.toLongOrNull()
                            if (value != null) map[key] = value
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // SELinux restricted or unavailable; ActivityManager fallback handles it
        }
        return map
    }

    private data class CpuFreqSnapshot(
        val avgMhz: Int,
        val maxMhz: Int,
        val ratioPct: Int,
        val governor: String
    )

    private fun readCpuFreqAndGovernor(cores: Int): CpuFreqSnapshot {
        val laneCount = cores.coerceIn(1, 8)
        val curFreqsKhz = LongArray(8)
        val maxFreqsKhz = LongArray(8)
        var readableCores = 0
        var maxMhz = 0
        var governor = "schedutil"
        var foundGov = false

        for (i in 0 until laneCount) {
            val cur = readLongFile("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq")
            val max = readLongFile("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
            if (cur != null && cur > 0L) {
                curFreqsKhz[i] = cur
                readableCores++
            }
            if (max != null && max > 0L) {
                maxFreqsKhz[i] = max
                val m = (max / 1000L).toInt()
                if (m > maxMhz) maxMhz = m
            }
            if (!foundGov) {
                val g = readStringFile("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_governor")
                if (!g.isNullOrBlank()) {
                    governor = g.trim()
                    foundGov = true
                }
            }
        }

        if (readableCores == 0) {
            return CpuFreqSnapshot(0, 0, 25, if (foundGov) governor else "adaptive")
        }

        // Aggregate across up to 8 CPU cores using Nexus NXI ARM64 NEON sum_u64(8) kernel!
        val totalCurKhz = NexusNative.nxiSum8(curFreqsKhz)
        val totalMaxKhz = NexusNative.nxiSum8(maxFreqsKhz)
        val avgMhz = ((totalCurKhz / readableCores) / 1000L).toInt().coerceAtLeast(0)
        val ratioPct = if (totalMaxKhz > 0L) {
            ((totalCurKhz * 100L) / totalMaxKhz).toInt().coerceIn(5, 100)
        } else 30

        return CpuFreqSnapshot(avgMhz, maxMhz, ratioPct, governor)
    }

    private fun readProcStatCpuPct(): Int? {
        try {
            val firstLine = File("/proc/stat").bufferedReader().use { it.readLine() } ?: return null
            if (!firstLine.startsWith("cpu ")) return null
            val nums = firstLine.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
            if (nums.size < 4) return null
            val idle = nums[3] + (nums.getOrNull(4) ?: 0L)
            val total = nums.sum()
            val prevT = prevCpuTotal
            val prevI = prevCpuIdle
            prevCpuTotal = total
            prevCpuIdle = idle
            if (prevT > 0L && total > prevT) {
                val dt = total - prevT
                val di = (idle - prevI).coerceAtLeast(0L)
                return (((dt - di) * 100L) / dt).toInt().coerceIn(0, 100)
            }
        } catch (_: Throwable) {
            // Android 8+ SELinux blocks /proc/stat on most devices; fallback to cpufreq ratio
        }
        return null
    }

    private fun readBatteryInfo(): Triple<Int, Float, Boolean> {
        try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (intent != null) {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                val pct = if (level >= 0) (level * 100) / scale else 50
                val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 330)
                val tempC = (tempTenths / 10f).coerceIn(10f, 80f)
                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                return Triple(pct.coerceIn(0, 100), tempC, charging)
            }
        } catch (_: Throwable) {
        }
        return Triple(50, 33.0f, false)
    }

    private fun readThermalTempFallback(batteryTempC: Float): Float {
        // Battery temperature is reliably available across all Android OEMs without SELinux denial.
        return batteryTempC
    }

    private fun readThermalStatusLabel(pm: PowerManager?, tempC: Float): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
            try {
                return when (pm.currentThermalStatus) {
                    PowerManager.THERMAL_STATUS_NONE -> "ปกติ (เย็น)"
                    PowerManager.THERMAL_STATUS_LIGHT -> "อุ่นเล็กน้อย"
                    PowerManager.THERMAL_STATUS_MODERATE -> "อุ่น (ปานกลาง)"
                    PowerManager.THERMAL_STATUS_SEVERE -> "ร้อน (เริ่มลดความเร็ว)"
                    PowerManager.THERMAL_STATUS_CRITICAL,
                    PowerManager.THERMAL_STATUS_EMERGENCY,
                    PowerManager.THERMAL_STATUS_SHUTDOWN -> "ร้อนจัด (Throttling)"
                    else -> labelFromTemp(tempC)
                }
            } catch (_: Throwable) {
            }
        }
        return labelFromTemp(tempC)
    }

    private fun labelFromTemp(tempC: Float): String = when {
        tempC >= 43f -> "ร้อนจัด (Throttling)"
        tempC >= 39.5f -> "ร้อน"
        tempC >= 36f -> "อุ่นเล็กน้อย"
        else -> "ปกติ (เย็น)"
    }

    private fun readStorageStats(): Pair<Long, Long> {
        return try {
            val stat = StatFs(Environment.getDataDirectory().path)
            stat.totalBytes to stat.availableBytes
        } catch (_: Throwable) {
            0L to 0L
        }
    }

    @Suppress("DEPRECATION")
    private fun readDisplayRefreshRates(): Pair<Float, Float> {
        return try {
            val display: Display? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    context.display
                } catch (_: UnsupportedOperationException) {
                    (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay
                }
            } else {
                (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay
            }
            val cur = (display?.refreshRate ?: 60f).let { if (it in 24f..240f) it else 60f }
            val maxMode = try {
                display?.supportedModes?.maxOfOrNull { it.refreshRate } ?: cur
            } catch (_: Throwable) {
                cur
            }
            val safeMax = maxOf(cur, if (maxMode in 24f..240f) maxMode else cur)
            cur to safeMax
        } catch (_: Throwable) {
            60f to 60f
        }
    }

    private fun readGlobalFloat(key: String, defaultVal: Float): Float {
        return try {
            Settings.Global.getFloat(context.contentResolver, key, defaultVal)
        } catch (_: Throwable) {
            defaultVal
        }
    }

    private fun readLongFile(path: String): Long? {
        return try {
            File(path).readText().trim().toLongOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    private fun readStringFile(path: String): String? {
        return try {
            File(path).readText().trim()
        } catch (_: Throwable) {
            null
        }
    }
}
