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
     * Single-roundtrip SurfaceFlinger real hardware frame timestamp sampler!
     * Finds the active game SurfaceView/BLAST layer and dumps `--latency` in ONE fast shell call.
     */
    suspend fun sampleRealSurfaceFlingerTimestamps(targetGamePkg: String?): SurfaceFlingerSample? = withContext(Dispatchers.IO) {
        if (!isReady()) return@withContext null
        val ownPkg = appContext?.packageName ?: "com.nexus.androidoptimizer"
        val safePkg = targetGamePkg?.takeIf { SAFE_PKG_REGEX.matches(it) } ?: ""

        val script = buildString {
            append("L=\$(dumpsys SurfaceFlinger --list 2>/dev/null | grep -v '$ownPkg' | grep -vE 'StatusBar|NavigationBar|Wallpaper'); ")
            if (safePkg.isNotEmpty()) {
                append("T=\$(printf '%s\\n' \"\$L\" | grep '$safePkg' | grep -E 'SurfaceView|BLAST' | tail -n 1); ")
                append("[ -z \"\$T\" ] && T=\$(printf '%s\\n' \"\$L\" | grep '$safePkg' | tail -n 1); ")
            } else {
                append("T=''; ")
            }
            append("[ -z \"\$T\" ] && T=\$(printf '%s\\n' \"\$L\" | grep -i 'roblox' | grep -E 'SurfaceView|BLAST' | tail -n 1); ")
            append("[ -z \"\$T\" ] && T=\$(printf '%s\\n' \"\$L\" | grep 'SurfaceView' | tail -n 1); ")
            append("[ -z \"\$T\" ] && exit 0; ")
            append("printf 'LAYER=%s\\n' \"\$T\"; ")
            append("dumpsys SurfaceFlinger --latency \"\$T\" 2>/dev/null")
        }

        val res = execShell(script, timeoutSec = 3)
        if (!res.success || res.output.isBlank()) return@withContext null

        val lines = res.output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.size < 4 || !lines[0].startsWith("LAYER=")) return@withContext null

        val layerName = lines[0].removePrefix("LAYER=").trim()
        val refreshNs = lines[1].toLongOrNull() ?: 16_666_666L
        val timestamps = ArrayList<Long>(lines.size)
        for (i in 2 until lines.size) {
            val cols = lines[i].split('\t')
            if (cols.size >= 2) {
                val presentNs = cols[1].trim().toLongOrNull() ?: continue
                if (presentNs > 0L) timestamps.add(presentNs)
            }
        }
        if (timestamps.size < 2) return@withContext null
        SurfaceFlingerSample(
            layerName = layerName,
            timestampsNs = timestamps.toLongArray(),
            refreshPeriodNs = refreshNs,
        )
    }

    private val SAFE_PKG_REGEX = Regex("^[a-zA-Z0-9._]+$")
}
