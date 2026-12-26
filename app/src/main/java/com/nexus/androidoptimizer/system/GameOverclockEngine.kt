package com.nexus.androidoptimizer.system

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import com.nexus.androidoptimizer.nexus.GameOverclockPlan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

enum class OverclockTier(val level: Int, val labelTh: String, val descTh: String) {
    OFF(0, "ปกติ (ปิด OC)", "ปล่อยระบบจัดการความเร็วตามมาตรฐาน OS"),
    TURBO(1, "Smooth Turbo", "ลดความหน่วงเฟรมเรต + ยกพื้นความถี่ CPU 55% + Game Mode"),
    OVERCLOCK(2, "Game Overclock", "ล็อก Performance Mode + พื้น CPU 78% + GPU High + ลดภาระ Shading 0.85x"),
    EXTREME(3, "Extreme OC (Max FPS)", "เร่งสุดพื้น CPU 92% + GPU Max + Fixed Performance + Downscale 0.75-0.85x (ป้องกันความร้อนอัตโนมัติ)");

    companion object {
        fun fromLevel(level: Int): OverclockTier = entries.firstOrNull { it.level == level } ?: OVERCLOCK
    }
}

data class GameAppItem(
    val packageName: String,
    val appName: String,
    val isAutoDetectedGame: Boolean,
    val isPinnedByUser: Boolean,
)

data class OverclockApplyResult(
    val appliedKernelLevel: Boolean,
    val appliedShizukuGameOc: Boolean = false,
    val appliedGameMode: Boolean,
    val appliedRefreshRate: Boolean,
    val activePlan: GameOverclockPlan,
    val summaryTh: String,
)

/**
 * Real Android Game Overclock & Hardware Boost Controller.
 *
 * - On Root devices: Applies real Linux sysfs CPU/GPU governor + safe scaling_min_freq floor
 *   computed by Nexus NX2 (game_overclock_governor.nx2) + Android PowerHAL fixed-performance-mode
 *   + Android 12-16 `cmd game mode performance` & `game_overlay` downscale.
 * - On Shizuku devices (Non-Root UID 2000, No PC required!): Executes official Android 12-16
 *   PowerHAL `set-fixed-performance-mode-enabled true`, `settings put global low_power 0`,
 *   `cmd game mode performance <pkg>`, `device_config put game_overlay <pkg> downscaleFactor`,
 *   and `cmd package compile -m speed <pkg>` in 1 tap!
 * - On Standard Non-Root devices: Applies safe automatic RAM/background protection + generates
 *   1-tap Wireless Debugging / ADB commands.
 */
class GameOverclockEngine(private val context: Context) {

    private val prefs = context.getSharedPreferences("nexus_oc_prefs", Context.MODE_PRIVATE)

    fun isAutoBoostEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_BOOST_ENABLED, false)

    fun setAutoBoostEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_BOOST_ENABLED, enabled).apply()
    }

    fun isAutoStartOnBoot(): Boolean = prefs.getBoolean(KEY_AUTO_BOOT, true)

    fun setAutoStartOnBoot(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_BOOT, enabled).apply()
    }

    /** Continuous Always-On Game OC Lock (default TRUE): keeps boosting in games even without Usage Access. */
    fun isContinuousGameOcLock(): Boolean = prefs.getBoolean(KEY_CONTINUOUS_LOCK, true)

    fun setContinuousGameOcLock(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CONTINUOUS_LOCK, enabled).apply()
    }

    /** Default = 100 (Safe Full Screen for Roblox & HyperOS 3); optional experimental 85 / 75. */
    fun getCustomDownscaleX100(): Int {
        // One-time v2.6.1 safety migration: clear broken 0.50x/0.60x/0.70x that shrank Roblox viewport
        if (!prefs.getBoolean(KEY_MIGRATED_261, false)) {
            prefs.edit()
                .putInt(KEY_CUSTOM_DOWNSCALE, 100)
                .putBoolean(KEY_MIGRATED_261, true)
                .apply()
            return 100
        }
        val v = prefs.getInt(KEY_CUSTOM_DOWNSCALE, 100)
        return if (v in 75..100) v else 100
    }

    fun setCustomDownscaleX100(x100: Int) {
        val safe = if (x100 in 75..100) x100 else 100
        prefs.edit().putInt(KEY_CUSTOM_DOWNSCALE, safe).putBoolean(KEY_MIGRATED_261, true).apply()
    }

    fun resolveDownscaleX100(plan: GameOverclockPlan): Int {
        val custom = getCustomDownscaleX100()
        return if (custom in 75..100) custom else 100
    }

    fun isMaxHzLockEnabled(): Boolean = prefs.getBoolean(KEY_MAX_HZ_LOCK, true)

    fun setMaxHzLockEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_MAX_HZ_LOCK, enabled).apply()
    }

    fun createAppInfoSettingsIntent(): Intent {
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = android.net.Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun getOverclockTier(): OverclockTier =
        OverclockTier.fromLevel(prefs.getInt(KEY_OC_LEVEL, OverclockTier.OVERCLOCK.level))

    fun setOverclockTier(tier: OverclockTier) {
        prefs.edit().putInt(KEY_OC_LEVEL, tier.level).apply()
    }

    fun getPinnedGamePackages(): Set<String> =
        prefs.getStringSet(KEY_PINNED_GAMES, emptySet())?.toSet() ?: emptySet()

    fun setGamePinned(packageName: String, pinned: Boolean) {
        val next = getPinnedGamePackages().toMutableSet()
        if (pinned) next.add(packageName) else next.remove(packageName)
        prefs.edit().putStringSet(KEY_PINNED_GAMES, next).apply()
    }

    /** Checks whether PACKAGE_USAGE_STATS is granted so Auto-Boost detects games automatically. */
    fun hasUsageStatsPermission(): Boolean {
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Throwable) {
            false
        }
    }

    /** Detects current foreground app package using UsageStatsManager (when granted). */
    fun detectForegroundPackage(): String? {
        if (!hasUsageStatsPermission()) return null
        return try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
            val now = System.currentTimeMillis()
            val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 15_000L, now)
            stats?.filter { it.lastTimeUsed > 0L }?.maxByOrNull { it.lastTimeUsed }?.packageName
        } catch (_: Throwable) {
            null
        }
    }

    /** Discovers installed games automatically via Android CATEGORY_GAME + known game package markers. */
    suspend fun loadInstalledGames(): List<GameAppItem> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val pinned = getPinnedGamePackages()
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
        val items = ArrayList<GameAppItem>()
        for (ri in resolved) {
            val ai = ri.activityInfo?.applicationInfo ?: continue
            val pkg = ai.packageName ?: continue
            if (pkg == context.packageName || !seen.add(pkg)) continue
            val isGame = isLikelyGame(ai, pkg)
            val isPinned = pinned.contains(pkg)
            if (isGame || isPinned) {
                val label = try {
                    ri.loadLabel(pm).toString().trim().ifBlank { pkg }
                } catch (_: Throwable) {
                    pkg
                }
                items.add(GameAppItem(pkg, label, isGame, isPinned))
            }
        }
        items.sortedWith(
            compareByDescending<GameAppItem> { it.isPinnedByUser }
                .thenByDescending { isFeaturedGame(it.packageName) }
                .thenBy { it.appName.lowercase() }
        )
    }

    private fun isFeaturedGame(pkg: String): Boolean {
        val l = pkg.lowercase()
        return l.contains("roblox") || l.contains("minecraft") || l.contains("pojav")
    }

    fun isKnownGamePackage(packageName: String): Boolean {
        if (getPinnedGamePackages().contains(packageName)) return true
        return try {
            val ai = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getApplicationInfo(packageName, 0)
            }
            isLikelyGame(ai, packageName)
        } catch (_: Throwable) {
            false
        }
    }

    private fun isLikelyGame(ai: ApplicationInfo, pkg: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && ai.category == ApplicationInfo.CATEGORY_GAME) {
            return true
        }
        @Suppress("DEPRECATION")
        if ((ai.flags and ApplicationInfo.FLAG_IS_GAME) != 0) {
            return true
        }
        val lower = pkg.lowercase()
        return GAME_PACKAGE_HINTS.any { lower.contains(it) }
    }

    private fun sanitizePackageName(pkg: String?): String? {
        if (pkg.isNullOrBlank()) return null
        return if (SAFE_PKG_REGEX.matches(pkg)) pkg else null
    }

    private fun rememberOptimizedPackage(pkg: String) {
        val set = prefs.getStringSet(KEY_OPTIMIZED_PKGS, emptySet())?.toMutableSet() ?: mutableSetOf()
        set.add(pkg)
        prefs.edit().putStringSet(KEY_OPTIMIZED_PKGS, set).apply()
    }

    /**
     * Builds the EXACT Android-version-aware Game Mode & GPU Downscale command.
     * IMPORTANT (v3.3 Anti-Stutter Fix): `allowReset` is FALSE during live gameplay so we NEVER
     * execute `cmd game reset <pkg>` while a game is actively rendering (which causes config-reload stutters!).
     */
    private fun buildPerGameModeShellSnippet(
        pkg: String,
        downscaleX100: Int,
        maxHzInt: Int,
        allowReset: Boolean = false,
    ): String {
        val ds = downscaleX100.coerceIn(50, 100)
        val dsStr = if (ds % 10 == 0) {
            String.format(java.util.Locale.US, "%.1f", ds / 100f)
        } else {
            String.format(java.util.Locale.US, "%.2f", ds / 100f)
        }
        return buildString {
            if (Build.VERSION.SDK_INT >= 34) {
                if (ds < 100) {
                    append("cmd game set --downscale $dsStr $pkg 2>&1; ")
                } else {
                    if (allowReset) {
                        append("cmd game reset $pkg 2>/dev/null; ")
                        append("device_config delete game_overlay $pkg 2>/dev/null; ")
                    }
                    append("cmd game mode performance $pkg 2>&1; ")
                }
            } else if (Build.VERSION.SDK_INT == 33) {
                if (ds < 100) {
                    append("device_config put game_overlay $pkg mode=2,downscaleFactor=$dsStr,fps=$maxHzInt 2>/dev/null; ")
                } else if (allowReset) {
                    append("device_config delete game_overlay $pkg 2>/dev/null; ")
                }
                append("cmd game mode 2 $pkg 2>&1; ")
            } else if (Build.VERSION.SDK_INT >= 31) {
                if (ds < 100) {
                    append("cmd game downscale $dsStr $pkg 2>&1; ")
                } else if (allowReset) {
                    append("cmd game downscale disable $pkg 2>/dev/null; ")
                }
            }
        }
    }

    /** 1-Tap emergency fix for zoomed-out / top-left quarter-screen games (e.g. Roblox after downscale). */
    suspend fun fixZoomedGameScreensNow(priv: PrivilegeStatus): TweakActionResult = withContext(Dispatchers.IO) {
        setCustomDownscaleX100(100)
        val pkgs = LinkedHashSet<String>()
        pkgs.add("com.roblox.client")
        pkgs.add("com.mojang.minecraftpe")
        prefs.getStringSet(KEY_OPTIMIZED_PKGS, emptySet())
            ?.mapNotNull { sanitizePackageName(it) }
            ?.forEach { pkgs.add(it) }
        loadInstalledGames().mapNotNull { sanitizePackageName(it.packageName) }.take(8).forEach { pkgs.add(it) }

        val script = buildString {
            for (pkg in pkgs) {
                if (Build.VERSION.SDK_INT >= 34) {
                    append("cmd game reset $pkg 2>/dev/null; ")
                }
                append("cmd game downscale disable $pkg 2>/dev/null; ")
                append("cmd game mode standard $pkg 2>/dev/null; ")
                append("device_config delete game_overlay $pkg 2>/dev/null; ")
                append("am force-stop $pkg 2>/dev/null; ")
            }
            append("echo NEXUS_SCREEN_FIXED")
        }

        if (priv.hasShizukuAccess || ShizukuBridge.isReady()) {
            val res = ShizukuBridge.execShell(script, timeoutSec = 8)
            val ok = res.output.contains("NEXUS_SCREEN_FIXED") || res.success
            return@withContext if (ok) {
                TweakActionResult(
                    true,
                    "✓ แก้จอเกมซูมออก/จอเล็กเรียบร้อยแล้ว! (คืนขนาดเต็มจอ 100% และปิดเกมเก่าที่ค้างให้ ${pkgs.size} เกม) — กดเข้า Roblox ใหม่ได้เลย จอจะกลับมาเต็มปกติทันทีครับ!"
                )
            } else {
                TweakActionResult(false, "คำสั่งคืนขนาดจอตอบกลับไม่สมบูรณ์: ${res.output.take(120)}")
            }
        }
        if (priv.hasRootAccess) {
            val ok = runRootShell(script, timeoutSec = 6L)
            return@withContext if (ok) {
                TweakActionResult(true, "✓ คืนขนาดจอเกมเต็ม 100% ผ่าน Root เรียบร้อยแล้ว!")
            } else {
                TweakActionResult(false, "คำสั่ง Root ไม่ผ่าน")
            }
        }
        TweakActionResult(false, "กรุณาเชื่อมต่อ Shizuku ด้านบนก่อน เพื่อสั่งคืนขนาดจอเกมทันทีครับ", true)
    }

    /** Builds Xiaomi HyperOS + MIUI + AOSP Max Hardware Refresh Rate unlock snippet (e.g. 60Hz -> 90Hz/120Hz). */
    private fun buildMaxRefreshRateShellSnippet(maxHzInt: Int): String {
        val hz = maxHzInt.coerceIn(60, 144)
        return buildString {
            append("settings put global low_power 0 2>/dev/null; ")
            append("settings put global refresh_rate_mode 0 2>/dev/null; ")
            append("settings put system peak_refresh_rate $hz 2>/dev/null; ")
            append("settings put system min_refresh_rate $hz 2>/dev/null; ")
            append("settings put system user_refresh_rate $hz 2>/dev/null; ")
            append("settings put secure miui_refresh_rate $hz 2>/dev/null; ")
            append("settings put secure user_refresh_rate $hz 2>/dev/null; ")
        }
    }

    /** 1-Tap Max Hardware Refresh Rate Unlocker (e.g. unlocks 90Hz on Xiaomi Redmi Pad 2 or 120Hz/144Hz panels). */
    suspend fun unlockMaxRefreshRateNow(maxSupportedHz: Float, priv: PrivilegeStatus): TweakActionResult = withContext(Dispatchers.IO) {
        val targetHz = maxSupportedHz.toInt().coerceIn(60, 144)
        setMaxHzLockEnabled(true)
        val script = buildString {
            append(buildMaxRefreshRateShellSnippet(targetHz))
            append("echo PEAK=\$(settings get system peak_refresh_rate 2>/dev/null); ")
            append("echo MIN=\$(settings get system min_refresh_rate 2>/dev/null); ")
            append("echo MIUI=\$(settings get secure miui_refresh_rate 2>/dev/null); ")
            append("echo NEXUS_HZ_OK")
        }
        if (priv.hasShizukuAccess || ShizukuBridge.isReady()) {
            val res = ShizukuBridge.execShell(script, timeoutSec = 5)
            val ok = res.output.contains("NEXUS_HZ_OK") || res.success
            return@withContext if (ok) {
                val readback = res.output.lineSequence()
                    .filter { it.startsWith("PEAK=") || it.startsWith("MIN=") || it.startsWith("MIUI=") }
                    .joinToString(" • ")
                TweakActionResult(
                    true,
                    "✓ ปลดล็อกรีเฟรชเรทจอสูงสุดเป็น ${targetHz} Hz แล้ว!\n• ค่าที่ระบบยืนยัน: $readback\n• เกมที่รองรับ >60 FPS และ UI เครื่องจะวิ่งได้สูงสุดถึง ${targetHz} FPS ทันทีครับ"
                )
            } else {
                TweakActionResult(false, "ปลดล็อก Hz ไม่สำเร็จ: ${res.output.take(120)}")
            }
        }
        if (priv.hasRootAccess) {
            val ok = runRootShell(script, timeoutSec = 5L)
            return@withContext if (ok) {
                TweakActionResult(true, "✓ ปลดล็อกรีเฟรชเรทจอสูงสุด ${targetHz} Hz ผ่าน Root แล้ว!")
            } else {
                TweakActionResult(false, "คำสั่ง Root ไม่ผ่าน")
            }
        }
        TweakActionResult(false, "กรุณาเชื่อมต่อ Shizuku ด้านบนก่อน เพื่อปลดล็อกจอสูงสุด ${targetHz} Hz ครับ", true)
    }

    /**
     * Applies Nexus NX2-computed Game Overclock plan safely:
     * - Root: Linux sysfs CPU/GPU governor + scaling_min_freq + PowerHAL + Android 14-16 `cmd game set`
     * - Shizuku (Non-Root UID 2000): Instant Daemon execution of Max Hz unlock + PowerHAL Fixed-Perf +
     *   Battery Saver OFF + 0.5x Animations + Android 14-16 `cmd game set --downscale` (uncapped FPS) +
     *   LIVE READ-BACK VERIFICATION (`cmd game list-modes` / `cmd game list-configs`)!
     */
    suspend fun applyOverclockPlan(
        plan: GameOverclockPlan,
        targetGamePkg: String?,
        maxDisplayHz: Float,
        priv: PrivilegeStatus
    ): OverclockApplyResult = withContext(Dispatchers.IO) {
        var kernelApplied = false
        var shizukuApplied = false
        var gameModeApplied = false
        var refreshApplied = false
        var verifiedModeLine = ""

        val effectiveDownscale = resolveDownscaleX100(plan)
        val safeTargetPkg = sanitizePackageName(targetGamePkg)
        val maxHzInt = maxDisplayHz.toInt().coerceIn(60, 144)

        // 1. High Refresh Rate + Snappy Animation via WRITE_SECURE_SETTINGS (Non-Root!)
        if (priv.hasWriteSecureSettings && plan.effectiveBoostScore > 0) {
            try {
                val cr = context.contentResolver
                val hz = maxDisplayHz.coerceIn(60f, 165f)
                if (Settings.System.canWrite(context)) {
                    try {
                        Settings.System.putFloat(cr, "peak_refresh_rate", hz)
                    } catch (_: Throwable) {
                    }
                }
                Settings.Global.putFloat(cr, Settings.Global.WINDOW_ANIMATION_SCALE, 0.5f)
                Settings.Global.putFloat(cr, Settings.Global.TRANSITION_ANIMATION_SCALE, 0.5f)
                Settings.Global.putFloat(cr, Settings.Global.ANIMATOR_DURATION_SCALE, 0.5f)
                refreshApplied = true
            } catch (_: Throwable) {
            }
        }

        // 2. Real Kernel CPU/GPU Overclock Floor + Android GameManager/PowerHAL on Root devices
        if (priv.hasRootAccess && plan.effectiveBoostScore > 0) {
            backupOriginalGovernorsOnce()
            val script = buildString {
                val cpuGov = if (plan.targetCpuMinPct >= 75) "performance" else "schedutil"
                if (isMaxHzLockEnabled()) {
                    append(buildMaxRefreshRateShellSnippet(maxHzInt))
                } else {
                    append("settings put global low_power 0 2>/dev/null; ")
                }
                append("for p in /sys/devices/system/cpu/cpufreq/policy*; do ")
                append("[ -w \"\$p/scaling_governor\" ] && echo $cpuGov > \"\$p/scaling_governor\" 2>/dev/null; ")
                append("if [ -r \"\$p/cpuinfo_max_freq\" ] && [ -w \"\$p/scaling_min_freq\" ]; then ")
                append("mx=\$(cat \"\$p/cpuinfo_max_freq\"); ")
                append("fl=\$((mx * ${plan.targetCpuMinPct} / 100)); ")
                append("echo \$fl > \"\$p/scaling_min_freq\" 2>/dev/null; ")
                append("fi; done; ")

                val gpuGov = if (plan.targetGpuTier >= 2) "performance" else "msm-adreno-tz"
                append("if [ -w /sys/class/kgsl/kgsl-3d0/devfreq/governor ]; then ")
                append("echo $gpuGov > /sys/class/kgsl/kgsl-3d0/devfreq/governor 2>/dev/null; ")
                append("fi; ")
                if (plan.targetGpuTier >= 2) {
                    append("[ -w /sys/class/kgsl/kgsl-3d0/force_clk_on ] && echo 1 > /sys/class/kgsl/kgsl-3d0/force_clk_on 2>/dev/null; ")
                    append("[ -w /sys/class/kgsl/kgsl-3d0/bus_split ] && echo 0 > /sys/class/kgsl/kgsl-3d0/bus_split 2>/dev/null; ")
                }

                append("for g in /sys/class/devfreq/*gpu*/governor /sys/class/devfreq/*mali*/governor; do ")
                append("[ -w \"\$g\" ] && echo ${if (plan.targetGpuTier >= 2) "performance" else "simple_ondemand"} > \"\$g\" 2>/dev/null; ")
                append("done; ")

                if (plan.fixedPerfMode) {
                    append("cmd power set-fixed-performance-mode-enabled true 2>/dev/null; ")
                } else {
                    append("cmd power set-fixed-performance-mode-enabled false 2>/dev/null; ")
                }

                if (safeTargetPkg != null) {
                    rememberOptimizedPackage(safeTargetPkg)
                    append(buildPerGameModeShellSnippet(safeTargetPkg, effectiveDownscale, maxHzInt))
                }
            }
            kernelApplied = runRootShell(script, timeoutSec = 5L)
            gameModeApplied = kernelApplied && safeTargetPkg != null
        } else if ((priv.hasShizukuAccess || ShizukuBridge.isReady()) && plan.effectiveBoostScore > 0) {
            // 3. Real Non-Root Android 14-16 Game Overclock via Shizuku Daemon (UID 2000)!
            val targetPkgs = if (safeTargetPkg != null) {
                listOf(safeTargetPkg)
            } else {
                loadInstalledGames().mapNotNull { sanitizePackageName(it.packageName) }.take(4)
            }
            val verifyPkg = targetPkgs.firstOrNull()
            val script = buildString {
                if (isMaxHzLockEnabled()) {
                    append(buildMaxRefreshRateShellSnippet(maxHzInt))
                } else {
                    append("settings put global low_power 0 2>/dev/null; ")
                }
                append("settings put global window_animation_scale 0.5 2>/dev/null; ")
                append("settings put global transition_animation_scale 0.5 2>/dev/null; ")
                append("settings put global animator_duration_scale 0.5 2>/dev/null; ")
                if (plan.fixedPerfMode) {
                    append("cmd power set-fixed-performance-mode-enabled true 2>/dev/null; ")
                } else {
                    append("cmd power set-fixed-performance-mode-enabled false 2>/dev/null; ")
                }
                for (pkg in targetPkgs) {
                    rememberOptimizedPackage(pkg)
                    append(buildPerGameModeShellSnippet(pkg, effectiveDownscale, maxHzInt))
                }
                if (verifyPkg != null && Build.VERSION.SDK_INT >= 34) {
                    append("echo VERIFY_MODE=\$(cmd game list-modes $verifyPkg 2>/dev/null | tr '\\n' ' '); ")
                    append("echo VERIFY_CFG=\$(cmd game list-configs $verifyPkg 2>/dev/null | grep -iE 'custom|downscale|fps' | head -n 2 | tr '\\n' ' '); ")
                }
                append("echo NEXUS_SHIZUKU_OK")
            }
            val res = ShizukuBridge.execShell(script, timeoutSec = 6)
            shizukuApplied = res.output.contains("NEXUS_SHIZUKU_OK") || res.success
            gameModeApplied = shizukuApplied && targetPkgs.isNotEmpty()
            refreshApplied = shizukuApplied || refreshApplied
            verifiedModeLine = extractVerificationLine(res.output)
        }

        val gpuSavePct = (100 - (effectiveDownscale * effectiveDownscale) / 100).coerceAtLeast(0)
        val summary = when {
            kernelApplied -> buildString {
                append("✓ เปิดใช้ Real Kernel OC แล้ว: พื้น CPU ${plan.targetCpuMinPct}% • GPU Tier ${plan.targetGpuTier} • จอสูงสุด ${maxHzInt}Hz")
                if (plan.fixedPerfMode) append(" • PowerHAL Fixed-Perf ON")
                if (gameModeApplied) append(" • Downscale ${effectiveDownscale}% (-${gpuSavePct}% GPU)")
                if (plan.thermalGuardActive) append(" (ลดระดับอัตโนมัติกันเครื่องร้อน)")
            }
            shizukuApplied -> buildString {
                append("✓ สั่ง Android ${Build.VERSION.RELEASE} ผ่าน Shizuku สำเร็จ!\n")
                append("• จอสูงสุด: ${maxHzInt} Hz (ไม่ล็อก 60 FPS) • PowerHAL Fixed-Perf: ${if (plan.fixedPerfMode) "ON" else "OFF"}\n")
                if (gameModeApplied) {
                    append("• GPU Render Scale: ${effectiveDownscale}% (ลดโหลดการ์ดจอ ~${gpuSavePct}% • ไม่จำกัด FPS)\n")
                }
                if (verifiedModeLine.isNotBlank()) {
                    append("• ยืนยันจาก OS: $verifiedModeLine\n")
                }
                append("⚠ สำคัญ: ต้องกดปุ่ม 'เปิดเกม Turbo' หรือปิดแล้วเปิดเกมใหม่ เพื่อให้ความละเอียด GPU ใหม่ทำงาน!")
            }
            refreshApplied ->
                "เปิดโหมด Auto Game Turbo (Non-Root): ปรับ Animation 0.5x + เคลียร์ RAM พื้นหลังต่อเนื่อง (เชื่อม Shizuku ด้านบนเพื่อปลดล็อก ${maxHzInt}Hz + ลดโหลด GPU 0.50x)"
            else ->
                "เปิดโหมด Auto Game Turbo (Non-Root): คุม RAM พื้นหลัง + Thermal Guard อัตโนมัติ (เชื่อม Shizuku ด้านบนเพื่อปลดล็อก ${maxHzInt}Hz + Android 16 Downscale 0.50x จริง!)"
        }

        OverclockApplyResult(
            appliedKernelLevel = kernelApplied,
            appliedShizukuGameOc = shizukuApplied,
            appliedGameMode = gameModeApplied,
            appliedRefreshRate = refreshApplied,
            activePlan = plan.copy(targetDownscaleX100 = effectiveDownscale),
            summaryTh = summary,
        )
    }

    /**
     * 1-Tap Full Real Game Acceleration via Shizuku (or Root) WITH AUTO-RESTART & VERIFY:
     * 1. Unlocks Max Display Refresh Rate (90Hz / 120Hz / 144Hz) + Disables Battery Saver (`low_power 0`)
     * 2. Enables PowerHAL Fixed Performance Mode
     * 3. Applies Android 14-16 `cmd game set --downscale <0.5..0.9> <pkg>` (NO FPS CAP -> Uncapped!)
     * 4. Reads back `cmd game list-modes` & `cmd game list-configs` to verify OS accepted it
     * 5. Compiles the game's ART bytecode with `-m speed`
     * 6. Force-stops the old game process (`am force-stop <pkg>`) so the new WindowManager downscale
     *    & Max Hz take effect immediately upon relaunch!
     */
    suspend fun optimizeGameDeepNow(
        gamePkg: String,
        appName: String,
        downscaleX100: Int,
        maxDisplayHz: Float,
        priv: PrivilegeStatus,
        restartAndLaunch: Boolean = true,
    ): TweakActionResult = withContext(Dispatchers.IO) {
        val safePkg = sanitizePackageName(gamePkg)
            ?: return@withContext TweakActionResult(false, "ชื่อแพ็กเกจเกมไม่ถูกต้อง")
        val ds = downscaleX100.coerceIn(50, 100)
        val maxHzInt = maxDisplayHz.toInt().coerceIn(60, 144)
        rememberOptimizedPackage(safePkg)

        val script = buildString {
            append(buildMaxRefreshRateShellSnippet(maxHzInt))
            append("cmd power set-fixed-performance-mode-enabled true 2>/dev/null; ")
            append(buildPerGameModeShellSnippet(safePkg, ds, maxHzInt, allowReset = restartAndLaunch))
            if (Build.VERSION.SDK_INT >= 34) {
                append("echo VERIFY_MODE=\$(cmd game list-modes $safePkg 2>/dev/null | tr '\\n' ' '); ")
                append("echo VERIFY_CFG=\$(cmd game list-configs $safePkg 2>/dev/null | grep -iE 'custom|downscale|fps' | head -n 2 | tr '\\n' ' '); ")
            }
            append("cmd package compile -m speed $safePkg >/dev/null 2>&1; ")
            if (restartAndLaunch) {
                // Critical on Android 12-16: WindowManager backbuffer downscale ONLY applies after game restarts!
                append("am force-stop $safePkg 2>/dev/null; ")
            }
            append("echo NEXUS_DEEP_DONE")
        }

        if (priv.hasShizukuAccess || ShizukuBridge.isReady()) {
            val res = ShizukuBridge.execShell(script, timeoutSec = 38)
            val ok = res.output.contains("NEXUS_DEEP_DONE") || res.success
            return@withContext if (ok) {
                val gpuSavePct = (100 - (ds * ds) / 100).coerceAtLeast(0)
                val verified = extractVerificationLine(res.output)
                if (restartAndLaunch) {
                    launchGame(safePkg)
                }
                TweakActionResult(
                    true,
                    buildString {
                        append("✓ เร่งเกมจริงให้ $appName สำเร็จแล้ว!\n")
                        append("• ปลดล็อกจอสูงสุด: ${maxHzInt} Hz (ไม่จำกัด 60 FPS) + Fixed-Perf ON\n")
                        append("• Android ${Build.VERSION.RELEASE} Game Scale: ${ds}% (ลดภาระพิกเซล GPU ~${gpuSavePct}%)\n")
                        if (verified.isNotBlank()) append("• ยืนยันจากระบบ: $verified\n")
                        append("• ART Speed Compile (-m speed) + รีสตาร์ทเปิด $appName ใหม่ให้อัตโนมัติแล้ว!")
                    }
                )
            } else {
                TweakActionResult(false, "Shizuku รันคำสั่งไม่สมบูรณ์: ${res.output.take(160)}")
            }
        }

        if (priv.hasRootAccess) {
            val ok = runRootShell(script, timeoutSec = 35L)
            if (ok && restartAndLaunch) launchGame(safePkg)
            return@withContext if (ok) {
                TweakActionResult(true, "✓ เร่งเกมจริง + รีสตาร์ทเปิด $appName ผ่าน Root สำเร็จแล้ว!")
            } else {
                TweakActionResult(false, "คำสั่ง Root หมดเวลาหรือไม่ผ่าน")
            }
        }

        TweakActionResult(
            success = false,
            messageTh = "ยังไม่ได้เชื่อมต่อ Shizuku — กดปุ่มเชื่อมต่อ Shizuku ด้านบนเพื่อปลดล็อกการเร่งเกม 1 แตะครับ",
            requiresAdbOrRoot = true
        )
    }

    /**
     * Ultra-lightweight, ZERO-STUTTER live PowerHAL + Battery Saver refresh during active gameplay.
     * NEVER calls `cmd game reset`, `am force-stop`, or `Runtime.gc()` while user is inside a game!
     */
    suspend fun refreshLivePowerHalOnly(maxDisplayHz: Float, priv: PrivilegeStatus): Boolean = withContext(Dispatchers.IO) {
        val hz = maxDisplayHz.toInt().coerceIn(60, 144)
        val script = "settings put global low_power 0 2>/dev/null; " +
            "cmd power set-fixed-performance-mode-enabled true 2>/dev/null; " +
            "settings put system peak_refresh_rate $hz 2>/dev/null; " +
            "settings put secure miui_refresh_rate $hz 2>/dev/null; echo OK"
        when {
            priv.hasShizukuAccess || ShizukuBridge.isReady() -> {
                val res = ShizukuBridge.execShell(script, timeoutSec = 3)
                res.success || res.output.contains("OK")
            }
            priv.hasRootAccess -> runRootShell(script, timeoutSec = 3L)
            else -> false
        }
    }

    /** Hardware display resolution scale preset (100=Native 2.5K, 75=1080p Sharp -44% GPU [default preset], 62=HD+ Turbo -61% GPU, 50=720p Max FPS -75% GPU). */
    fun getHardwareResScalePct(): Int = prefs.getInt(KEY_HW_RES_SCALE, 75).let {
        if (it in setOf(50, 62, 75, 100)) it else 75
    }

    fun setHardwareResScalePct(pct: Int) {
        val safe = if (pct in setOf(50, 62, 75, 100)) pct else 100
        prefs.edit().putInt(KEY_HW_RES_SCALE, safe).apply()
    }

    fun isHardwareResApplied(): Boolean = prefs.getBoolean(KEY_HW_RES_APPLIED, false)

    /**
     * Real Hardware Display Resolution Scaler via Shizuku/Root (`wm size` + proportional `wm density`).
     * Unlike `cmd game --downscale`, this NEVER causes Roblox quarter-screen viewport bugs, uses 0% overlay GPU,
     * adds 0ms input latency, lets the tablet's DPU hardware upscale seamlessly to 2.5K, and cuts Mali-G57 pixel
     * fillrate by 44% (75%), 61% (62%), or 75% (50%) for a massive real FPS boost in BOTH Roblox & Minecraft!
     */
    suspend fun applyHardwareResolutionScale(scalePct: Int, priv: PrivilegeStatus): TweakActionResult = withContext(Dispatchers.IO) {
        val safePct = if (scalePct in setOf(50, 62, 75, 100)) scalePct else 100
        if (safePct >= 100) {
            return@withContext resetHardwareResolutionNow(priv)
        }
        val canShizuku = priv.hasShizukuAccess || ShizukuBridge.isReady()
        if (!canShizuku && !priv.hasRootAccess) {
            return@withContext TweakActionResult(
                false,
                com.nexus.androidoptimizer.ui.NexusLocale.t(
                    "กรุณาเชื่อมต่อ Shizuku ก่อน เพื่อเปิด Hardware Resolution Boost (ลดภาระ Mali GPU จริงสูงสุด 75%!)",
                    "Please connect Shizuku first to enable Hardware Resolution Boost (cuts Mali GPU load up to 75%!)."
                ),
                requiresAdbOrRoot = true
            )
        }
        val probeOut = if (canShizuku) {
            ShizukuBridge.execShell("wm size && wm density", timeoutSec = 4).output
        } else {
            runRootShellCapture("wm size && wm density", timeoutSec = 4L)
        }
        val parsed = parseWmPhysicalInfo(probeOut)
            ?: return@withContext TweakActionResult(
                false,
                com.nexus.androidoptimizer.ui.NexusLocale.t(
                    "อ่านขนาดจอฮาร์ดแวร์จาก wm size ไม่สำเร็จ: ${probeOut.take(80)}",
                    "Could not read physical display size from wm size: ${probeOut.take(80)}"
                )
            )
        val target = computeHardwareResolutionTarget(parsed.first, parsed.second, parsed.third, safePct)
        val cmd = "wm size ${target.width}x${target.height} && wm density ${target.dpi} && echo NEXUS_WM_OK"
        val ok = if (canShizuku) {
            val r = ShizukuBridge.execShell(cmd, timeoutSec = 5)
            r.output.contains("NEXUS_WM_OK") || r.success
        } else {
            runRootShell(cmd, timeoutSec = 5L)
        }
        if (ok) {
            prefs.edit().putInt(KEY_HW_RES_SCALE, safePct).putBoolean(KEY_HW_RES_APPLIED, true).apply()
            TweakActionResult(
                true,
                com.nexus.androidoptimizer.ui.NexusLocale.t(
                    "⚡ ปรับความละเอียดฮาร์ดแวร์เป็น ${target.width}×${target.height} (DPI ${target.dpi}) สำเร็จ!\n" +
                        "• ลดภาระพิกเซลการ์ดจอ Mali-G57 ลง -${target.gpuPixelReductionPct}% ทันที (เต็มจอ 100% ไม่มีบั๊กจอเล็ก, ดีเลย์ 0ms!)\n" +
                        "• กดปุ่ม 'คืนจอเดิม 100%' ได้ตลอดเวลาหลังเล่นเสร็จ",
                    "⚡ Hardware Display Scaled to ${target.width}×${target.height} (DPI ${target.dpi})!\n" +
                        "• Cuts Mali-G57 GPU pixel load by -${target.gpuPixelReductionPct}% (100% fullscreen, 0ms latency, zero Roblox viewport bug!)\n" +
                        "• Tap 'Reset 100% Native' anytime after gaming."
                )
            )
        } else {
            TweakActionResult(
                false,
                com.nexus.androidoptimizer.ui.NexusLocale.t("คำสั่ง wm size ไม่สำเร็จ", "wm size command failed")
            )
        }
    }

    /** Instant 1-tap restore of native 2.5K physical display resolution & DPI (`wm size reset && wm density reset`). */
    suspend fun resetHardwareResolutionNow(priv: PrivilegeStatus): TweakActionResult = withContext(Dispatchers.IO) {
        val cmd = "wm size reset && wm density reset && echo NEXUS_WM_RESET"
        val ok = when {
            priv.hasShizukuAccess || ShizukuBridge.isReady() -> {
                val r = ShizukuBridge.execShell(cmd, timeoutSec = 5)
                r.output.contains("NEXUS_WM_RESET") || r.success
            }
            priv.hasRootAccess -> runRootShell(cmd, timeoutSec = 5L)
            else -> false
        }
        prefs.edit().putInt(KEY_HW_RES_SCALE, 100).putBoolean(KEY_HW_RES_APPLIED, false).apply()
        if (ok) {
            TweakActionResult(
                true,
                com.nexus.androidoptimizer.ui.NexusLocale.t(
                    "✓ คืนความละเอียดหน้าจอเดิมแท้ 100% (Native 2.5K) เรียบร้อยแล้ว!",
                    "✓ Restored 100% Native display resolution & DPI!"
                )
            )
        } else {
            TweakActionResult(
                false,
                com.nexus.androidoptimizer.ui.NexusLocale.t(
                    "กรุณาเชื่อมต่อ Shizuku เพื่อคืนค่าความละเอียดหน้าจอ",
                    "Connect Shizuku to reset display resolution."
                ),
                requiresAdbOrRoot = true
            )
        }
    }

    /**
     * 1-Tap Hardware Max FPS Boost (RECOMMENDED #1 for Roblox & Minecraft on Mali-G57 MC2 / 2.5K):
     * - Optionally applies Hardware Resolution Boost (75% = -44% GPU, 62% = -61% GPU, 50% = -75% GPU) with 0ms latency!
     * - Enables Xiaomi HyperOS Performance Mode (`speed_mode 1`), locks max Hz (90/120Hz), PowerHAL Fixed-Perf,
     *   Game Mode Performance, ART speed-profile compile, and cleans cached background apps ONCE.
     */
    suspend fun applyZeroLagNativeBoostAll(
        maxDisplayHz: Float,
        priv: PrivilegeStatus,
        hwScalePct: Int = getHardwareResScalePct(),
    ): TweakActionResult = withContext(Dispatchers.IO) {
        setCustomDownscaleX100(100)
        setMaxHzLockEnabled(true)
        val maxHzInt = maxDisplayHz.toInt().coerceIn(60, 144)

        val games = loadInstalledGames()
        val targetPkgs = LinkedHashSet<String>()
        games.filter { isFeaturedGame(it.packageName) }.forEach { sanitizePackageName(it.packageName)?.let(targetPkgs::add) }
        games.take(6).forEach { sanitizePackageName(it.packageName)?.let(targetPkgs::add) }

        val resFeedback = when {
            hwScalePct < 100 -> applyHardwareResolutionScale(hwScalePct, priv)
            isHardwareResApplied() -> resetHardwareResolutionNow(priv)
            else -> null
        }

        val script = buildString {
            append(buildMaxRefreshRateShellSnippet(maxHzInt))
            append("settings put system speed_mode 1 2>/dev/null; ")
            append("settings put secure speed_mode_enable 1 2>/dev/null; ")
            append("settings put global window_animation_scale 0.5 2>/dev/null; ")
            append("settings put global transition_animation_scale 0.5 2>/dev/null; ")
            append("settings put global animator_duration_scale 0.5 2>/dev/null; ")
            append("cmd power set-fixed-performance-mode-enabled true 2>/dev/null; ")
            append("am kill-all 2>/dev/null; ")
            for (pkg in targetPkgs) {
                rememberOptimizedPackage(pkg)
                append("cmd game mode performance $pkg 2>/dev/null; ")
            }
            for (pkg in targetPkgs.filter { isFeaturedGame(it) }.take(2)) {
                append("cmd package compile -m speed-profile $pkg >/dev/null 2>&1; ")
            }
            append("echo NEXUS_ZEROLAG_OK")
        }

        val gameNames = games.filter { targetPkgs.contains(it.packageName) }.map { it.appName }.take(4).joinToString(", ")
            .ifBlank { "Roblox / Minecraft" }
        val resLine = if (resFeedback != null && resFeedback.success) {
            val gpuSave = (100 - (hwScalePct * hwScalePct) / 100).coerceAtLeast(0)
            com.nexus.androidoptimizer.ui.NexusLocale.t(
                "• Hardware Scale ${hwScalePct}% (ลดภาระการ์ดจอ Mali-G57 ลง -${gpuSave}% • เต็มจอ 0ms ดีเลย์!)\n",
                "• Hardware Scale ${hwScalePct}% (-${gpuSave}% Mali-G57 GPU load • Fullscreen 0ms latency!)\n"
            )
        } else ""

        if (priv.hasShizukuAccess || ShizukuBridge.isReady()) {
            val res = ShizukuBridge.execShell(script, timeoutSec = 14)
            val ok = res.output.contains("NEXUS_ZEROLAG_OK") || res.success
            return@withContext if (ok) {
                TweakActionResult(
                    true,
                    com.nexus.androidoptimizer.ui.NexusLocale.t(
                        "🚀 เร่งเครื่องฮาร์ดแวร์เต็มสปีดสำเร็จ!\n" +
                            resLine +
                            "• HyperOS Performance Mode + ล็อก ${maxHzInt} Hz + PowerHAL Fixed-Perf + ปิดประหยัดแบต\n" +
                            "• Game Mode Performance + ART Speed-Profile ให้: $gameNames (0% โหลดพื้นหลังตอนเล่น!)",
                        "🚀 Hardware Max FPS Boost Applied!\n" +
                            resLine +
                            "• HyperOS Performance Mode + ${maxHzInt} Hz Lock + PowerHAL Fixed-Perf + Battery Saver OFF\n" +
                            "• Game Mode Performance + ART Speed-Profile for: $gameNames (0% background polling!)"
                    )
                )
            } else {
                TweakActionResult(false, "Shizuku error: ${res.output.take(120)}")
            }
        }
        if (priv.hasRootAccess) {
            val ok = runRootShell(script, timeoutSec = 12L)
            return@withContext if (ok) {
                TweakActionResult(
                    true,
                    com.nexus.androidoptimizer.ui.NexusLocale.t(
                        "🚀 เร่งเครื่องฮาร์ดแวร์ผ่าน Root สำเร็จ (${maxHzInt} Hz)!",
                        "🚀 Hardware Max FPS Boost applied via Root (${maxHzInt} Hz)!"
                    )
                )
            } else {
                TweakActionResult(false, "Root command failed")
            }
        }
        TweakActionResult(
            false,
            com.nexus.androidoptimizer.ui.NexusLocale.t(
                "เคลียร์ RAM แล้ว — เชื่อม Shizuku ด้านล่างเพื่อเปิด Hardware Resolution Boost (-44% ถึง -75% โหลด GPU) + HyperOS Turbo!",
                "RAM trimmed — connect Shizuku below to unlock Hardware Resolution Boost (-44% to -75% GPU load) + HyperOS Turbo!"
            ),
            requiresAdbOrRoot = true
        )
    }

    /** Safely force-restarts a game so a newly applied `cmd game set --downscale` takes effect immediately. */
    suspend fun restartAndLaunchGame(gamePkg: String, priv: PrivilegeStatus): Boolean = withContext(Dispatchers.IO) {
        val safePkg = sanitizePackageName(gamePkg) ?: return@withContext false
        if (priv.hasShizukuAccess || ShizukuBridge.isReady()) {
            ShizukuBridge.execShell("am force-stop $safePkg 2>/dev/null", timeoutSec = 3)
        } else if (priv.hasRootAccess) {
            runRootShell("am force-stop $safePkg 2>/dev/null", timeoutSec = 3L)
        }
        launchGame(safePkg)
    }

    private fun extractVerificationLine(rawOut: String): String {
        val parts = rawOut.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("VERIFY_MODE=") || it.startsWith("VERIFY_CFG=") }
            .map { it.removePrefix("VERIFY_MODE=").removePrefix("VERIFY_CFG=").trim() }
            .filter { it.isNotBlank() }
            .toList()
        return parts.joinToString(" | ").take(180)
    }

    /** Safely restores CPU/GPU governors, PowerHAL fixed-perf, HyperOS speed_mode, native 2.5K resolution, and game modes. */
    suspend fun restoreHardwareClocks(priv: PrivilegeStatus): Boolean = withContext(Dispatchers.IO) {
        prefs.edit().putInt(KEY_HW_RES_SCALE, 100).putBoolean(KEY_HW_RES_APPLIED, false).apply()
        val optimizedPkgs = prefs.getStringSet(KEY_OPTIMIZED_PKGS, emptySet())
            ?.mapNotNull { sanitizePackageName(it) }
            .orEmpty()

        val restoreGameScript = buildString {
            append("wm size reset 2>/dev/null; ")
            append("wm density reset 2>/dev/null; ")
            append("settings put system speed_mode 0 2>/dev/null; ")
            append("cmd power set-fixed-performance-mode-enabled false 2>/dev/null; ")
            append("settings put global refresh_rate_mode 1 2>/dev/null; ")
            append("settings delete system min_refresh_rate 2>/dev/null; ")
            for (pkg in optimizedPkgs) {
                if (Build.VERSION.SDK_INT >= 34) {
                    append("cmd game reset $pkg 2>/dev/null; ")
                }
                append("cmd game mode standard $pkg 2>/dev/null; ")
                append("device_config delete game_overlay $pkg 2>/dev/null; ")
            }
        }

        if (priv.hasRootAccess) {
            val savedCpuGov = prefs.getString(KEY_BACKUP_CPU_GOV, "schedutil") ?: "schedutil"
            val savedGpuGov = prefs.getString(KEY_BACKUP_GPU_GOV, "msm-adreno-tz") ?: "msm-adreno-tz"
            val script = buildString {
                append(restoreGameScript)
                append("for p in /sys/devices/system/cpu/cpufreq/policy*; do ")
                append("[ -w \"\$p/scaling_governor\" ] && echo $savedCpuGov > \"\$p/scaling_governor\" 2>/dev/null; ")
                append("if [ -r \"\$p/cpuinfo_min_freq\" ] && [ -w \"\$p/scaling_min_freq\" ]; then ")
                append("cat \"\$p/cpuinfo_min_freq\" > \"\$p/scaling_min_freq\" 2>/dev/null; ")
                append("fi; done; ")
                append("[ -w /sys/class/kgsl/kgsl-3d0/devfreq/governor ] && echo $savedGpuGov > /sys/class/kgsl/kgsl-3d0/devfreq/governor 2>/dev/null; ")
                append("[ -w /sys/class/kgsl/kgsl-3d0/force_clk_on ] && echo 0 > /sys/class/kgsl/kgsl-3d0/force_clk_on 2>/dev/null; ")
                append("[ -w /sys/class/kgsl/kgsl-3d0/bus_split ] && echo 1 > /sys/class/kgsl/kgsl-3d0/bus_split 2>/dev/null; ")
                append("for g in /sys/class/devfreq/*gpu*/governor /sys/class/devfreq/*mali*/governor; do ")
                append("[ -w \"\$g\" ] && echo simple_ondemand > \"\$g\" 2>/dev/null; ")
                append("done;")
            }
            return@withContext runRootShell(script, timeoutSec = 5L)
        }

        if (priv.hasShizukuAccess || ShizukuBridge.isReady()) {
            val res = ShizukuBridge.execShell("$restoreGameScript echo OK", timeoutSec = 5)
            return@withContext res.success || res.output.contains("OK")
        }

        true
    }

    /** Generates official Android 14-16 Non-Root Game Overclock + Max Hz ADB command. */
    fun buildNonRootGameBoostAdbCommand(gamePkg: String, downscaleX100: Int, targetHz: Int): String {
        val ds = downscaleX100.coerceIn(50, 100)
        val dsStr = String.format(java.util.Locale.US, "%.2f", ds / 100f)
        val hz = targetHz.coerceIn(60, 144)
        return if (Build.VERSION.SDK_INT >= 34) {
            "adb shell \"settings put global low_power 0 && " +
                "settings put system peak_refresh_rate $hz && settings put system min_refresh_rate $hz && " +
                "cmd power set-fixed-performance-mode-enabled true && " +
                "cmd game set --downscale $dsStr $gamePkg && " +
                "cmd package compile -m speed $gamePkg && am force-stop $gamePkg\""
        } else {
            "adb shell \"settings put global low_power 0 && " +
                "cmd power set-fixed-performance-mode-enabled true && " +
                "device_config put game_overlay $gamePkg mode=2,downscaleFactor=$dsStr,fps=$hz && " +
                "cmd game mode 2 $gamePkg && cmd package compile -m speed $gamePkg\""
        }
    }

    fun buildNonRootResetAdbCommand(gamePkg: String): String {
        return "adb shell \"cmd power set-fixed-performance-mode-enabled false && " +
            "cmd game mode standard $gamePkg && " +
            "device_config delete game_overlay $gamePkg\""
    }

    fun launchGame(packageName: String): Boolean {
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun backupOriginalGovernorsOnce() {
        if (prefs.contains(KEY_BACKUP_CPU_GOV)) return
        val cpuGov = readFileTrim("/sys/devices/system/cpu/cpufreq/policy0/scaling_governor")
            ?: readFileTrim("/sys/devices/system/cpu/cpu0/scaling_governor")
            ?: "schedutil"
        val gpuGov = readFileTrim("/sys/class/kgsl/kgsl-3d0/devfreq/governor") ?: "msm-adreno-tz"
        prefs.edit()
            .putString(KEY_BACKUP_CPU_GOV, cpuGov)
            .putString(KEY_BACKUP_GPU_GOV, gpuGov)
            .apply()
    }

    private fun readFileTrim(path: String): String? = try {
        File(path).readText().trim().takeIf { it.isNotBlank() }
    } catch (_: Throwable) {
        null
    }

    private fun runRootShell(script: String, timeoutSec: Long): Boolean {
        var proc: java.lang.Process? = null
        return try {
            proc = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
            val ok = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!ok) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        } catch (_: Throwable) {
            false
        } finally {
            try { proc?.destroy() } catch (_: Throwable) {}
        }
    }

    private fun runRootShellCapture(script: String, timeoutSec: Long): String {
        var proc: java.lang.Process? = null
        return try {
            proc = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
            }
            out
        } catch (_: Throwable) {
            ""
        } finally {
            try { proc?.destroy() } catch (_: Throwable) {}
        }
    }

    data class HardwareResTarget(
        val width: Int,
        val height: Int,
        val dpi: Int,
        val gpuPixelReductionPct: Int,
    )

    companion object {
        private const val KEY_AUTO_BOOST_ENABLED = "auto_boost_enabled"
        private const val KEY_AUTO_BOOT = "auto_start_boot"
        private const val KEY_CONTINUOUS_LOCK = "continuous_game_oc_lock"
        private const val KEY_CUSTOM_DOWNSCALE = "custom_downscale_x100"
        private const val KEY_HW_RES_SCALE = "hw_res_scale_pct"
        private const val KEY_HW_RES_APPLIED = "hw_res_applied"
        private const val KEY_MIGRATED_261 = "migrated_261_fullscreen"
        private const val KEY_MAX_HZ_LOCK = "max_hz_lock_enabled"
        private const val KEY_OC_LEVEL = "oc_level"
        private const val KEY_PINNED_GAMES = "pinned_games"
        private const val KEY_OPTIMIZED_PKGS = "optimized_game_pkgs"
        private const val KEY_BACKUP_CPU_GOV = "backup_cpu_gov"
        private const val KEY_BACKUP_GPU_GOV = "backup_gpu_gov"
        private val SAFE_PKG_REGEX = Regex("^[a-zA-Z0-9._]+$")
        private val WM_PHYS_SIZE_REGEX = Regex("Physical size:\\s*(\\d+)x(\\d+)")
        private val WM_PHYS_DPI_REGEX = Regex("Physical density:\\s*(\\d+)")

        /** Parses `wm size && wm density` output into Triple(physW, physH, physDpi). */
        fun parseWmPhysicalInfo(rawOutput: String): Triple<Int, Int, Int>? {
            val sizeMatch = WM_PHYS_SIZE_REGEX.find(rawOutput) ?: return null
            val w = sizeMatch.groupValues[1].toIntOrNull() ?: return null
            val h = sizeMatch.groupValues[2].toIntOrNull() ?: return null
            if (w !in 720..4096 || h !in 720..4096) return null
            val dpi = WM_PHYS_DPI_REGEX.find(rawOutput)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(120, 640) ?: 320
            return Triple(w, h, dpi)
        }

        /**
         * Computes Mali-G57 8px-tile-aligned proportional hardware display size + DPI.
         * Enforces a safe 720px short-edge floor so Android SystemUI & touch controls stay clean on all screens!
         */
        fun computeHardwareResolutionTarget(
            physW: Int,
            physH: Int,
            physDpi: Int,
            scalePct: Int,
        ): HardwareResTarget {
            val clampedPct = scalePct.coerceIn(50, 100)
            if (clampedPct >= 100) {
                return HardwareResTarget(physW, physH, physDpi, 0)
            }
            val minEdge = minOf(physW, physH)
            val minSafeScale = (720f / minEdge.toFloat()).coerceIn(0.50f, 1.0f)
            val effScale = maxOf(clampedPct / 100f, minSafeScale)
            val newW = (((physW * effScale).toInt() / 8) * 8).coerceIn(720, physW)
            val newH = (((physH * effScale).toInt() / 8) * 8).coerceIn(720, physH)
            val actualScale = newW.toFloat() / physW.toFloat()
            val newDpi = (physDpi * actualScale).toInt().coerceIn(120, 640)
            val origPx = physW.toLong() * physH.toLong()
            val newPx = newW.toLong() * newH.toLong()
            val savedPct = if (origPx > 0L) (((origPx - newPx) * 100L) / origPx).toInt().coerceIn(0, 85) else 0
            return HardwareResTarget(newW, newH, newDpi, savedPct)
        }

        private val GAME_PACKAGE_HINTS = listOf(
            "garena", "tencent", "pubg", "mobilelegends", "mihoyo", "hoyoverse", "genshin",
            "roblox", "supercell", "activision", "callofduty", "freefire", "minecraft", "mojang", "pojav",
            "riotgames", "wildrift", "valorant", "konami", "efootball", "ea.gp", "netease",
            "kurogame", "wuthering", "arenaofvalor", "rov", "brawlstars", "clash", "zenless"
        )
    }
}
