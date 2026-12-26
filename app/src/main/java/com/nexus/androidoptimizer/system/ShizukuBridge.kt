package com.nexus.androidoptimizer.system

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuDirectShell
import java.util.concurrent.atomic.AtomicBoolean

enum class ShizukuStatus(val labelTh: String) {
    NOT_INSTALLED("ยังไม่ติดตั้ง Shizuku"),
    STOPPED("Shizuku ยังไม่เปิดทำงาน"),
    NEED_PERMISSION("รอผู้ใช้กดอนุญาตสิทธิ์ Shizuku"),
    CONNECTING("กำลังเชื่อม Shizuku..."),
    READY_SHELL("✓ เชื่อมต่อ Shizuku แล้ว (UID 2000 • Direct Shell พร้อมทันที!)"),
    READY_ROOT("✓ เชื่อมต่อ Shizuku แล้ว (UID 0 • Root Direct Shell พร้อมทันที!)");

    val isReady: Boolean get() = this == READY_SHELL || this == READY_ROOT
}

data class ShellExecResult(
    val success: Boolean,
    val exitCode: Int,
    val output: String,
)

data class SurfaceFlingerSample(
    val layerName: String,
    val timestampsNs: LongArray,
    val refreshPeriodNs: Long,
)

/**
 * Instant Zero-Hang Shizuku Bridge (v2.6.0 — HyperOS 3 / MediaTek / Android 16 Verified Fix).
 *
 * Uses `ShizukuDirectShell` (`IShizukuService.newProcess` + `ShizukuRemoteProcess.waitForTimeout`)
 * directly through `shizuku_server`, completely bypassing Shizuku's UserService starter which
 * crashes on Xiaomi HyperOS 3 + MediaTek Android 16 (`LoadedApk.makeApplicationInner` NPE).
 *
 * Result: 0ms connection time as soon as Shizuku is running & authorized!
 */
object ShizukuBridge {

    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    private const val REQ_CODE_SHIZUKU = 2401

    private val initialized = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    private val _status = MutableStateFlow(ShizukuStatus.NOT_INSTALLED)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStateInternal()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        refreshStateInternal()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQ_CODE_SHIZUKU) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                refreshStateInternal()
            } else {
                _status.value = ShizukuStatus.NEED_PERMISSION
            }
        }
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        if (initialized.compareAndSet(false, true)) {
            try {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
            } catch (_: Throwable) {
            }
        }
        refreshStateInternal()
    }

    fun isShizukuInstalled(context: Context? = appContext): Boolean {
        val ctx = context ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.packageManager.getPackageInfo(SHIZUKU_PKG, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                ctx.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun refreshState(autoBind: Boolean = true, forceRetry: Boolean = false): ShizukuStatus {
        refreshStateInternal()
        return _status.value
    }

    private fun refreshStateInternal() {
        val ctx = appContext
        val binderAlive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (!binderAlive) {
            _status.value = if (isShizukuInstalled(ctx)) ShizukuStatus.STOPPED else ShizukuStatus.NOT_INSTALLED
            return
        }

        val hasPerm = try {
            if (Shizuku.isPreV11()) false
            else Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }

        if (!hasPerm) {
            _status.value = ShizukuStatus.NEED_PERMISSION
            return
        }

        val uid = try {
            Shizuku.getUid()
        } catch (_: Throwable) {
            2000
        }
        _status.value = if (uid == 0) ShizukuStatus.READY_ROOT else ShizukuStatus.READY_SHELL
    }

    fun requestPermissionOrOpenShizuku(context: Context): String {
        appContext = context.applicationContext
        val binderAlive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }

        if (!binderAlive) {
            return if (isShizukuInstalled(context)) {
                openShizukuApp(context)
                "กำลังเปิดแอป Shizuku — กด 'เริ่มทำงาน' (การดีบักไร้สาย) แล้วกลับมาที่ Nexus Boost ได้เลย"
            } else {
                openShizukuDownloadPage(context)
                "ยังไม่ได้ติดตั้ง Shizuku — กำลังเปิดหน้าดาวน์โหลด Shizuku (ฟรี ปลอดภัย ไม่ต้อง Root)"
            }
        }

        return try {
            if (Shizuku.isPreV11()) {
                "กรุณาอัปเดต Shizuku เป็นเวอร์ชันล่าสุด (v13+)"
            } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                refreshStateInternal()
                "✓ Shizuku Direct Shell เชื่อมต่อพร้อมทำงานทันทีแล้ว (ไม่ต้องรอ UserService)!"
            } else {
                Shizuku.requestPermission(REQ_CODE_SHIZUKU)
                "กรุณากด 'อนุญาตตลอดเวลา' ในหน้าต่าง Shizuku ที่เด้งขึ้นมา"
            }
        } catch (t: Throwable) {
            "เชื่อมต่อ Shizuku ไม่สำเร็จ: ${t.localizedMessage ?: "error"}"
        }
    }

    private fun openShizukuApp(context: Context) {
        try {
            val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return
            }
        } catch (_: Throwable) {
        }
        openShizukuDownloadPage(context)
    }

    fun openShizukuDownloadPage(context: Context) {
        try {
            val playIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$SHIZUKU_PKG")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(playIntent)
        } catch (_: Throwable) {
            try {
                val ghIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(ghIntent)
            } catch (_: Throwable) {
            }
        }
    }

    /** Instant check: ready immediately as soon as Shizuku Binder is alive & permission granted! */
    fun isReady(): Boolean {
        return try {
            val ok = Shizuku.pingBinder() &&
                !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            if (ok && !_status.value.isReady) {
                refreshStateInternal()
            }
            ok
        } catch (_: Throwable) {
            false
        }
    }

    /** Runs a quick `id` live test to prove Direct Shell works end-to-end on HyperOS 3 / Android 16. */
    suspend fun runSelfTest(): String = withContext(Dispatchers.IO) {
        if (!isReady()) {
            refreshStateInternal()
            return@withContext "สถานะ: ${_status.value.labelTh}"
        }
        val t0 = System.currentTimeMillis()
        val res = execShell("id", timeoutSec = 4)
        val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        if (res.success && res.output.contains("uid=")) {
            "✓ ทดสอบ Shizuku Direct Shell ผ่านจริง! (${res.output.trim().take(48)} • ${dt} ms)"
        } else {
            "⚠ Shizuku อนุญาตแล้วแต่คำสั่งตอบกลับ code=${res.exitCode}: ${res.output.take(100)}"
        }
    }

    /** Executes a privileged shell command directly via `shizuku_server` (`IShizukuService.newProcess`). */
    suspend fun execShell(cmd: String, timeoutSec: Int = 8): ShellExecResult = withContext(Dispatchers.IO) {
        if (!isReady()) {
            refreshStateInternal()
            return@withContext ShellExecResult(false, -10, "Shizuku not ready (${_status.value.name})")
        }
        val r = ShizukuDirectShell.exec(cmd, timeoutSec)
        if (!r.success && r.exitCode == -5) {
            refreshStateInternal()
        }
        ShellExecResult(success = r.success, exitCode = r.exitCode, output = r.output ?: "")
    }

    /**
     * Detects the REAL current foreground package via Shizuku without needing Usage Access
     * (bypasses Android 13-16 Restricted Settings completely on HyperOS 3!).
     */
    suspend fun detectForegroundPackageViaShizuku(): String? = withContext(Dispatchers.IO) {
        if (!isReady()) return@withContext null
        val cmd = "dumpsys activity activities 2>/dev/null | grep -E 'topResumedActivity|mResumedActivity|ResumedActivity' | head -n 3"
        val res = execShell(cmd, timeoutSec = 2)
        if (!res.success || res.output.isBlank()) return@withContext null
        val match = RESUMED_PKG_REGEX.find(res.output) ?: return@withContext null
        val pkg = match.groupValues[1]
        if (SAFE_PKG_REGEX.matches(pkg)) pkg else null
    }

    /**
     * Multi-source Android 14-16 real hardware frame timestamp sampler in ONE shell roundtrip!
     * Fixes HyperOS 3 / Android 16 issues:
     * 1. Excludes inactive `Background for` / `Bounds for` BLAST sub-layers that return 0 timestamps.
     * 2. Scans ALL candidate BLAST/SurfaceView layers for the target game and picks the first active one.
     * 3. Filters out SurfaceFlinger's INT64_MAX (`9223372036854775807`) unpresented-frame sentinel!
     * 4. Falls back automatically to `dumpsys gfxinfo <pkg> framestats` (HWUI/mixed games) if SurfaceFlinger
     *    returns empty on Android 16!
     */
    suspend fun sampleRealSurfaceFlingerTimestamps(targetGamePkg: String?): SurfaceFlingerSample? = withContext(Dispatchers.IO) {
        if (!isReady()) return@withContext null
        val ownPkg = appContext?.packageName ?: "com.nexus.androidoptimizer"
        val safePkg = targetGamePkg?.takeIf { SAFE_PKG_REGEX.matches(it) } ?: ""

        val script = buildString {
            // Auto-detect foreground package inside the same shell call if caller didn't supply one
            if (safePkg.isNotEmpty()) {
                append("PKG='$safePkg'; ")
            } else {
                append("PKG=\$(dumpsys activity activities 2>/dev/null | grep -E 'topResumedActivity|mResumedActivity|ResumedActivity' | head -n 1 | sed -n 's/.* \\([a-zA-Z0-9._]*\\)\\/.*/\\1/p'); ")
            }
            append("L=\$(dumpsys SurfaceFlinger --list 2>/dev/null | grep -v '$ownPkg' | grep -vE 'StatusBar|NavigationBar|Wallpaper|Background for|Bounds for|Letterbox|InputConsumer|ScreenDecor'); ")
            append("CANDS=''; ")
            append("if [ -n \"\$PKG\" ]; then CANDS=\$(printf '%s\\n' \"\$L\" | grep \"\$PKG\" | grep -E 'SurfaceView|BLAST' | tail -n 6); fi; ")
            append("[ -z \"\$CANDS\" ] && [ -n \"\$PKG\" ] && CANDS=\$(printf '%s\\n' \"\$L\" | grep \"\$PKG\" | tail -n 4); ")
            append("[ -z \"\$CANDS\" ] && CANDS=\$(printf '%s\\n' \"\$L\" | grep -E 'SurfaceView.*BLAST|SurfaceView\\[' | tail -n 6); ")
            append("FOUND=0; ")
            append("IFS=\$(printf '\\n'); ")
            append("for C in \$CANDS; do ")
            append("  OUT=\$(dumpsys SurfaceFlinger --latency \"\$C\" 2>/dev/null); ")
            append("  CNT=\$(printf '%s\\n' \"\$OUT\" | awk -F'\\t' 'NF>=2 && \$2>0 && \$2<9000000000000000000 {c++} END{print c+0}'); ")
            append("  if [ \"\$CNT\" -ge 3 ]; then ")
            append("    printf 'SOURCE=SURFACEFLINGER\\nLAYER=%s\\n%s\\n' \"\$C\" \"\$OUT\"; ")
            append("    FOUND=1; break; ")
            append("  fi; ")
            append("done; ")
            // Tier 2 fallback: official dumpsys gfxinfo <pkg> framestats
            append("if [ \"\$FOUND\" -eq 0 ] && [ -n \"\$PKG\" ]; then ")
            append("  GFX=\$(dumpsys gfxinfo \"\$PKG\" framestats 2>/dev/null | awk '/---PROFILEDATA---/{f=!f;next} f && /^[0-9]+,/ {print}'); ")
            append("  if [ -n \"\$GFX\" ]; then ")
            append("    printf 'SOURCE=GFXINFO\\nLAYER=%s\\n%s\\n' \"\$PKG\" \"\$GFX\"; ")
            append("  fi; ")
            append("fi")
        }

        val res = execShell(script, timeoutSec = 3)
        if (!res.success || res.output.isBlank()) return@withContext null

        val lines = res.output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.size < 4 || !lines[0].startsWith("SOURCE=")) return@withContext null

        val source = lines[0].removePrefix("SOURCE=").trim()
        val layerName = lines[1].removePrefix("LAYER=").trim()

        if (source == "SURFACEFLINGER") {
            val refreshNs = lines[2].toLongOrNull()?.takeIf { it in 1_000_000L..100_000_000L } ?: 16_666_666L
            val timestamps = ArrayList<Long>(lines.size)
            for (i in 3 until lines.size) {
                val cols = lines[i].split('\t')
                if (cols.size >= 2) {
                    val presentNs = cols[1].trim().toLongOrNull() ?: continue
                    // Filter out 0 and SurfaceFlinger's INT64_MAX unpresented sentinel!
                    if (presentNs in 1L..8_999_999_999_999_999_999L) {
                        timestamps.add(presentNs)
                    }
                }
            }
            if (timestamps.size < 3) return@withContext null
            timestamps.sort()
            return@withContext SurfaceFlingerSample(
                layerName = "$layerName [SF]",
                timestampsNs = timestamps.toLongArray(),
                refreshPeriodNs = refreshNs,
            )
        } else if (source == "GFXINFO") {
            val timestamps = ArrayList<Long>(lines.size)
            for (i in 2 until lines.size) {
                val cols = lines[i].split(',')
                // Column 13 = FrameCompleted (ns), Column 2 = Vsync (ns)
                val ts = (cols.getOrNull(13)?.trim()?.toLongOrNull()
                    ?: cols.getOrNull(2)?.trim()?.toLongOrNull()) ?: continue
                if (ts in 1L..8_999_999_999_999_999_999L) {
                    timestamps.add(ts)
                }
            }
            if (timestamps.size < 3) return@withContext null
            timestamps.sort()
            return@withContext SurfaceFlingerSample(
                layerName = "$layerName [GFX]",
                timestampsNs = timestamps.toLongArray(),
                refreshPeriodNs = 16_666_666L,
            )
        }
        null
    }

    private val SAFE_PKG_REGEX = Regex("^[a-zA-Z0-9._]+$")
    private val RESUMED_PKG_REGEX = Regex("\\s([a-zA-Z0-9._]+)/[a-zA-Z0-9._$]+")
}
