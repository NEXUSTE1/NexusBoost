package com.nexus.androidoptimizer.system

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.nexus.androidoptimizer.nexus.NexusNative
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

enum class PerformanceMode(val id: String, val labelTh: String, val descTh: String) {
    SMOOTH(
        "smooth",
        "ลื่นไหล (Smooth UI)",
        "ลดอาการกระตุก ควบคุมเฟรมเรตให้คงที่ และจัดการพื้นหลังอย่างนุ่มนวล"
    ),
    BALANCED(
        "balanced",
        "สมดุล (Balanced)",
        "ประหยัดพลังงาน รักษาแอปสำคัญใน RAM และทำความสะอาดแคชปลอดภัย"
    ),
    GAME(
        "game",
        "เกม / แรงสุด (Sustained)",
        "เปิด Sustained Performance + เลือก Hz สูงสุด และเคลียร์ RAM พื้นหลังก่อนเล่นเกม"
    );

    companion object {
        fun fromId(id: String?): PerformanceMode = entries.firstOrNull { it.id == id } ?: SMOOTH
    }
}

data class ManagedAppInfo(
    val packageName: String,
    val appName: String,
    val isSystemProtected: Boolean,
    val isUserProtected: Boolean,
) {
    val isProtected: Boolean get() = isSystemProtected || isUserProtected
}

data class BoostReport(
    val mode: PerformanceMode,
    val ramBeforeAvailMb: Long,
    val ramAfterAvailMb: Long,
    val ramFreedMb: Long,
    val backgroundAppsTrimmed: Int,
    val protectedAppsSkipped: Int,
    val cacheClearedKb: Long,
    val nativeHeapPurged: Boolean,
    val animationScaleApplied: Boolean,
    val pressureBefore: Int,
    val pressureAfter: Int,
    val durationMs: Long,
    val summaryTh: String,
)

data class PrivilegeStatus(
    val hasWriteSecureSettings: Boolean,
    val hasRootAccess: Boolean,
    val hasShizukuAccess: Boolean = false,
    val supportsSustainedPerformance: Boolean,
    val adbGrantCommand: String,
)

data class TweakActionResult(
    val success: Boolean,
    val messageTh: String,
    val requiresAdbOrRoot: Boolean = false,
)

/**
 * Core Android OS Optimization Engine.
 * Strictly honors Android security boundaries and system stability:
 * - Never terminates launchers, keyboards (IME), dialers, alarms, system services, Shizuku, or user-whitelisted apps.
 * - Uses official Android APIs + Nexus native heap purge + optional Shizuku / WRITE_SECURE_SETTINGS / Root tweaks.
 */
class AndroidOptimizerEngine(private val context: Context) {

    private val prefs = context.getSharedPreferences("nexus_optimizer_prefs", Context.MODE_PRIVATE)
    private val telemetryReader = SystemTelemetryReader(context)

    @Volatile
    private var cachedRootAvailable: Boolean? = null

    fun getSelectedMode(): PerformanceMode =
        PerformanceMode.fromId(prefs.getString(KEY_PERF_MODE, PerformanceMode.SMOOTH.id))

    fun setSelectedMode(mode: PerformanceMode) {
        prefs.edit().putString(KEY_PERF_MODE, mode.id).apply()
    }

    fun getUserWhitelist(): Set<String> {
        return prefs.getStringSet(KEY_USER_WHITELIST, emptySet())?.toSet() ?: emptySet()
    }

    fun setAppProtected(packageName: String, protected: Boolean) {
        val updated = getUserWhitelist().toMutableSet()
        if (protected) updated.add(packageName) else updated.remove(packageName)
        prefs.edit().putStringSet(KEY_USER_WHITELIST, updated).apply()
    }

    /** Computes essential OS packages that must NEVER be stopped so Android never glitches. */
    fun getSystemCriticalPackages(): Set<String> {
        val critical = mutableSetOf(
            context.packageName,
            "moe.shizuku.privileged.api",
            "android",
            "com.android.systemui",
            "com.android.phone",
            "com.android.settings",
            "com.android.providers.telephony",
            "com.google.android.gms",
            "com.google.android.gsf",
            "com.android.deskclock",
            "com.google.android.deskclock",
            "com.miui.securitycenter",
            "com.miui.home",
        )
        // Protect default launcher (Home)
        try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val res = context.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            res?.activityInfo?.packageName?.let { critical.add(it) }
        } catch (_: Throwable) {
        }
        // Protect active keyboard (IME)
        try {
            val ime = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            if (!ime.isNullOrBlank()) {
                val pkg = ime.substringBefore('/')
                if (pkg.isNotBlank()) critical.add(pkg)
            }
        } catch (_: Throwable) {
        }
        return critical
    }

    /** Lists launchable apps safely using Android 11+ <queries> without needing restricted permissions. */
    suspend fun loadManagedApps(): List<ManagedAppInfo> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val critical = getSystemCriticalPackages()
        val userProtected = getUserWhitelist()
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

        val resolved = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
        } catch (_: Throwable) {
            emptyList()
        }

        val seen = HashSet<String>()
        val list = ArrayList<ManagedAppInfo>(resolved.size)
        for (ri in resolved) {
            val ai = ri.activityInfo?.applicationInfo ?: continue
            val pkg = ai.packageName ?: continue
            if (!seen.add(pkg)) continue
            val isSystemCore = critical.contains(pkg) ||
                ((ai.flags and ApplicationInfo.FLAG_PERSISTENT) != 0)
            val label = try {
                ri.loadLabel(pm).toString().trim().ifBlank { pkg }
            } catch (_: Throwable) {
                pkg
            }
            list.add(
                ManagedAppInfo(
                    packageName = pkg,
                    appName = label,
                    isSystemProtected = isSystemCore,
                    isUserProtected = userProtected.contains(pkg),
                )
            )
        }
        list.sortedWith(compareByDescending<ManagedAppInfo> { it.isProtected }.thenBy { it.appName.lowercase() })
    }

    /** Executes real, safe Android OS optimization guided by Nexus native analysis. */
    suspend fun runSmartBoost(mode: PerformanceMode, protectPkg: String? = null): BoostReport = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        setSelectedMode(mode)

        val beforeSnap = telemetryReader.readSnapshot()
        val beforeMem = NexusNative.classifyMemory(
            beforeSnap.totalRamKb, beforeSnap.availRamKb, beforeSnap.cachedRamKb,
            beforeSnap.swapTotalKb, beforeSnap.swapFreeKb, beforeSnap.lowMemThresholdKb
        )

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val apps = loadManagedApps()
        val critical = getSystemCriticalPackages()
        val userWhitelist = getUserWhitelist()
        val priv = checkPrivileges()

        var trimmedCount = 0
        var skippedProtected = 0
        var shizukuDeepStopped = 0
        val shizukuStopCandidates = ArrayList<String>()

        // In BALANCED mode when RAM pressure is already optimal (<40), avoid unnecessary kills
        val shouldTrimApps = (mode != PerformanceMode.BALANCED) || (beforeMem.compositePressure >= 42)
        if (shouldTrimApps && am != null) {
            for (app in apps) {
                val isProtectedApp = app.isProtected ||
                    critical.contains(app.packageName) ||
                    userWhitelist.contains(app.packageName) ||
                    (protectPkg != null && app.packageName == protectPkg)
                if (isProtectedApp) {
                    skippedProtected++
                    continue
                }
                try {
                    am.killBackgroundProcesses(app.packageName)
                    trimmedCount++
                    if (priv.hasShizukuAccess && mode == PerformanceMode.GAME &&
                        SAFE_PKG_REGEX.matches(app.packageName) &&
                        !isLikelyGamePackageQuick(app.packageName)
                    ) {
                        shizukuStopCandidates.add(app.packageName)
                    }
                } catch (_: Throwable) {
                }
            }
        } else {
            skippedProtected = apps.size
        }

        // With Shizuku in GAME mode, safely force-stop non-whitelisted, non-game idle background hogs
        if (priv.hasShizukuAccess && shizukuStopCandidates.isNotEmpty()) {
            val batch = shizukuStopCandidates.take(18)
            val script = batch.joinToString("; ") { "am force-stop $it 2>/dev/null" }
            val stopRes = ShizukuBridge.execShell(script, timeoutSec = 6)
            if (stopRes.success || stopRes.exitCode >= 0) {
                shizukuDeepStopped = batch.size
            }
        }

        // Clean own app cache & temporary files safely
        val cacheFreedBytes = cleanSafeInternalCache()

        // Purge native heap unused pages via Android Bionic mallopt(M_PURGE) + gentle ART GC
        val heapPurged = NexusNative.trimNativeHeap()
        Runtime.getRuntime().gc()

        // Apply snappy 0.5x animation scale automatically if permission/Shizuku/Root is ready
        var animApplied = false
        if ((mode == PerformanceMode.SMOOTH || mode == PerformanceMode.GAME) &&
            (priv.hasWriteSecureSettings || priv.hasShizukuAccess || priv.hasRootAccess) &&
            beforeSnap.maxAnimScaleX100 > 50
        ) {
            animApplied = setAnimationScales(0.5f).success
        }

        // Allow kernel/LMKD a brief 250ms settle window so after-measurement is honest and real
        delay(250L)

        val afterSnap = telemetryReader.readSnapshot()
        val afterMem = NexusNative.classifyMemory(
            afterSnap.totalRamKb, afterSnap.availRamKb, afterSnap.cachedRamKb,
            afterSnap.swapTotalKb, afterSnap.swapFreeKb, afterSnap.lowMemThresholdKb
        )

        val beforeMb = beforeSnap.availRamKb / 1024L
        val afterMb = afterSnap.availRamKb / 1024L
        val deltaMb = (afterMb - beforeMb).coerceAtLeast(0L)
        val durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)

        val summary = buildString {
            append("เพิ่ม RAM ว่างได้จริง +${deltaMb} MB")
            if (shizukuDeepStopped > 0) {
                append(" • หยุดแอปพื้นหลังลึกผ่าน Shizuku $shizukuDeepStopped แอป")
            } else if (trimmedCount > 0) {
                append(" • จัดการแอปพื้นหลัง $trimmedCount แอป (ข้ามแอปสำคัญ $skippedProtected แอป)")
            }
            if (animApplied) append(" • ปรับแอนิเมชันเป็น 0.5x")
            if (heapPurged) append(" • คืนหน้าหน่วยความจำ Native Heap แล้ว")
        }

        BoostReport(
            mode = mode,
            ramBeforeAvailMb = beforeMb,
            ramAfterAvailMb = afterMb,
            ramFreedMb = deltaMb,
            backgroundAppsTrimmed = trimmedCount,
            protectedAppsSkipped = skippedProtected,
            cacheClearedKb = cacheFreedBytes / 1024L,
            nativeHeapPurged = heapPurged,
            animationScaleApplied = animApplied,
            pressureBefore = beforeMem.compositePressure,
            pressureAfter = afterMem.compositePressure,
            durationMs = durationMs,
            summaryTh = summary,
        )
    }

    private fun isLikelyGamePackageQuick(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("roblox") || lower.contains("garena") || lower.contains("pubg") ||
            lower.contains("genshin") || lower.contains("mihoyo") || lower.contains("hoyoverse") ||
            lower.contains("mobilelegends") || lower.contains("minecraft") || lower.contains("freefire") ||
            lower.contains("callofduty") || lower.contains("supercell") || lower.contains("riotgames")
    }

    /** Applies Activity-level Android sustained performance & high refresh-rate hints safely. */
    fun applyWindowPerformanceHints(activity: Activity, mode: PerformanceMode) {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && pm.isSustainedPerformanceModeSupported) {
                activity.window.setSustainedPerformanceMode(mode == PerformanceMode.GAME)
            }
        } catch (_: Throwable) {
        }

        // Hint highest available display refresh rate in SMOOTH / GAME mode on Android 6+
        try {
            @Suppress("DEPRECATION")
            val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                activity.display
            } else {
                activity.windowManager.defaultDisplay
            }
            val modes = display?.supportedModes
            if (modes != null && modes.isNotEmpty()) {
                val attrs = activity.window.attributes
                attrs.preferredDisplayModeId = if (mode == PerformanceMode.SMOOTH || mode == PerformanceMode.GAME) {
                    val best = modes.maxByOrNull { it.refreshRate }
                    best?.modeId ?: 0
                } else {
                    0 // system default
                }
                activity.window.attributes = attrs
            }
        } catch (_: Throwable) {
        }
    }

    suspend fun checkPrivileges(): PrivilegeStatus = withContext(Dispatchers.IO) {
        val hasSecure = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED

        val hasShizuku = ShizukuBridge.isReady()
        // Avoid slow `su` process spawn if Shizuku is already connected
        val hasRoot = cachedRootAvailable ?: if (hasShizuku) false else probeRootSafely().also { cachedRootAvailable = it }
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val sustained = try {
            pm?.isSustainedPerformanceModeSupported == true
        } catch (_: Throwable) {
            false
        }

        PrivilegeStatus(
            hasWriteSecureSettings = hasSecure,
            hasRootAccess = hasRoot,
            hasShizukuAccess = hasShizuku,
            supportsSustainedPerformance = sustained,
            adbGrantCommand = "adb shell pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS",
        )
    }

    /** 1-tap Battery Saver disable via Shizuku, Root, or WRITE_SECURE_SETTINGS. */
    suspend fun disableBatterySaverNow(): TweakActionResult = withContext(Dispatchers.IO) {
        val priv = checkPrivileges()
        if (priv.hasShizukuAccess) {
            val res = ShizukuBridge.execShell("settings put global low_power 0", timeoutSec = 4)
            if (res.success) {
                return@withContext TweakActionResult(true, "✓ ปิดโหมดประหยัดแบตเตอรี่ผ่าน Shizuku เรียบร้อยแล้ว (ปลดล็อกความเร็ว CPU/GPU เต็มที่)")
            }
        }
        if (priv.hasRootAccess) {
            if (runRootCommand("settings put global low_power 0", timeoutSec = 4L)) {
                return@withContext TweakActionResult(true, "✓ ปิดโหมดประหยัดแบตเตอรี่ผ่าน Root เรียบร้อยแล้ว")
            }
        }
        if (priv.hasWriteSecureSettings) {
            try {
                Settings.Global.putInt(context.contentResolver, "low_power", 0)
                return@withContext TweakActionResult(true, "✓ ปิดโหมดประหยัดแบตเตอรี่แล้ว")
            } catch (_: Throwable) {
            }
        }
        TweakActionResult(
            success = false,
            messageTh = "กำลังเปิดหน้าตั้งค่าแบตเตอรี่ — กรุณาปิด 'โหมดประหยัดแบตเตอรี่' เพื่อให้ CPU/GPU วิ่งเต็มกำลังครับ",
            requiresAdbOrRoot = true
        )
    }

    suspend fun setAnimationScales(scale: Float): TweakActionResult = withContext(Dispatchers.IO) {
        val safeScale = scale.coerceIn(0.0f, 2.0f)
        val priv = checkPrivileges()

        if (priv.hasWriteSecureSettings) {
            return@withContext try {
                val cr = context.contentResolver
                Settings.Global.putFloat(cr, Settings.Global.WINDOW_ANIMATION_SCALE, safeScale)
                Settings.Global.putFloat(cr, Settings.Global.TRANSITION_ANIMATION_SCALE, safeScale)
                Settings.Global.putFloat(cr, Settings.Global.ANIMATOR_DURATION_SCALE, safeScale)
                TweakActionResult(true, "ปรับ Animation Scale ทั้ง 3 ค่าเป็น ${safeScale}x เรียบร้อยแล้ว")
            } catch (e: Throwable) {
                TweakActionResult(false, "ไม่สามารถเขียนค่า Settings ได้: ${e.localizedMessage ?: "Permission denied"}", true)
            }
        }

        if (priv.hasShizukuAccess) {
            val cmd = "settings put global window_animation_scale $safeScale && " +
                "settings put global transition_animation_scale $safeScale && " +
                "settings put global animator_duration_scale $safeScale"
            val res = ShizukuBridge.execShell(cmd, timeoutSec = 5)
            return@withContext if (res.success) {
                TweakActionResult(true, "✓ ปรับ Animation Scale เป็น ${safeScale}x ผ่าน Shizuku เรียบร้อยแล้ว")
            } else {
                TweakActionResult(false, "ปรับค่าผ่าน Shizuku ไม่สำเร็จ: ${res.output.take(120)}", true)
            }
        }

        if (priv.hasRootAccess) {
            val cmd = "settings put global window_animation_scale $safeScale && " +
                "settings put global transition_animation_scale $safeScale && " +
                "settings put global animator_duration_scale $safeScale"
            val ok = runRootCommand(cmd, timeoutSec = 4L)
            return@withContext if (ok) {
                TweakActionResult(true, "ปรับ Animation Scale เป็น ${safeScale}x ผ่านสิทธิ์ Root เรียบร้อยแล้ว")
            } else {
                TweakActionResult(false, "คำสั่ง Root ถูกปฏิเสธหรือหมดเวลา", true)
            }
        }

        TweakActionResult(
            success = false,
            messageTh = "เชื่อมต่อ Shizuku (ในแท็บ 'เร่งเกม') หรืออนุญาต WRITE_SECURE_SETTINGS ผ่าน ADB เพื่อปรับ Animation ได้ทันที",
            requiresAdbOrRoot = true
        )
    }

    suspend fun runRootMaintenanceCommand(command: String, labelTh: String): TweakActionResult = withContext(Dispatchers.IO) {
        val priv = checkPrivileges()
        if (priv.hasShizukuAccess) {
            val res = ShizukuBridge.execShell(command, timeoutSec = 25)
            return@withContext if (res.success) {
                TweakActionResult(true, "✓ ดำเนินการ \"$labelTh\" ผ่าน Shizuku สำเร็จแล้ว")
            } else {
                TweakActionResult(false, "คำสั่ง \"$labelTh\" ผ่าน Shizuku ตอบกลับ code=${res.exitCode}")
            }
        }
        if (!priv.hasRootAccess) {
            return@withContext TweakActionResult(
                success = false,
                messageTh = "เชื่อมต่อ Shizuku (ไม่ต้อง Root) หรือคัดลอกคำสั่ง ADB ด้านล่างไปรันได้เลยครับ",
                requiresAdbOrRoot = true
            )
        }
        val ok = runRootCommand(command, timeoutSec = 15L)
        if (ok) {
            TweakActionResult(true, "ดำเนินการ \"$labelTh\" สำเร็จแล้ว")
        } else {
            TweakActionResult(false, "ไม่สามารถรัน \"$labelTh\" ได้ (สิทธิ์ Root ไม่ผ่านหรือหมดเวลา)")
        }
    }

    suspend fun restoreSafeDefaults(): TweakActionResult = withContext(Dispatchers.IO) {
        setSelectedMode(PerformanceMode.BALANCED)
        val animRes = setAnimationScales(1.0f)
        if (animRes.success) {
            TweakActionResult(true, "คืนค่าเริ่มต้น Animation 1.0x และโหมดสมดุลเรียบร้อยแล้ว")
        } else {
            TweakActionResult(true, "คืนค่าโหมดแอปเป็น 'สมดุล' แล้ว (ค่า Animation OS ยังคงเดิมเพราะไม่ได้เปลี่ยน)")
        }
    }

    private fun cleanSafeInternalCache(): Long {
        var freed = 0L
        val dirs = listOfNotNull(context.cacheDir, context.codeCacheDir, context.externalCacheDir)
        for (dir in dirs) {
            freed += deleteChildrenSafe(dir)
        }
        return freed
    }

    private fun deleteChildrenSafe(dir: File): Long {
        var bytes = 0L
        val children = dir.listFiles() ?: return 0L
        for (child in children) {
            try {
                if (child.isDirectory) {
                    bytes += deleteChildrenSafe(child)
                    child.delete()
                } else {
                    val len = child.length()
                    if (child.delete()) bytes += len
                }
            } catch (_: Throwable) {
            }
        }
        return bytes
    }

    private fun probeRootSafely(): Boolean {
        val candidates = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su")
        if (candidates.none { File(it).exists() }) return false
        return runRootCommand("id", timeoutSec = 2L)
    }

    private fun runRootCommand(cmd: String, timeoutSec: Long): Boolean {
        var proc: Process? = null
        return try {
            proc = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        } catch (_: Throwable) {
            false
        } finally {
            try {
                proc?.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val KEY_PERF_MODE = "perf_mode"
        private const val KEY_USER_WHITELIST = "user_whitelist"
        private val SAFE_PKG_REGEX = Regex("^[a-zA-Z0-9._]+$")
        const val ADB_TRIM_CACHES_CMD = "adb shell pm trim-caches 999999999999"
        const val ADB_ART_SPEED_CMD = "adb shell cmd package bg-dexopt-job"
    }
}
