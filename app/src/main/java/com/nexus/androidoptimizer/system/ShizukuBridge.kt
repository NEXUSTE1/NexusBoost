package com.nexus.androidoptimizer.system

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import com.nexus.androidoptimizer.BuildConfig
import com.nexus.androidoptimizer.INexusShellService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

enum class ShizukuStatus(val labelTh: String) {
    NOT_INSTALLED("ยังไม่ติดตั้ง Shizuku"),
    STOPPED("Shizuku ยังไม่เปิดทำงาน"),
    NEED_PERMISSION("รอผู้ใช้กดอนุญาตสิทธิ์ Shizuku"),
    CONNECTING("กำลังเชื่อม Shizuku Shell..."),
    READY_SHELL("เชื่อมต่อ Shizuku แล้ว (UID 2000 • Non-Root)"),
    READY_ROOT("เชื่อมต่อ Shizuku แล้ว (UID 0 • Root)");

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
 * Thread-safe singleton bridge to Shizuku (v13.1.5) UserService.
 * Shared cleanly between the UI (OptimizerViewModel) and background daemon (NexusAutoBoostService).
 * Completely safe when Shizuku is absent or stopped — never crashes or blocks the UI thread.
 */
object ShizukuBridge {

    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    private const val REQ_CODE_SHIZUKU = 2401

    private val initialized = AtomicBoolean(false)
    private val bindRequested = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var shellService: INexusShellService? = null

    @Volatile
    private var cachedUid: Int = -1

    private val _status = MutableStateFlow(ShizukuStatus.NOT_INSTALLED)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStateInternal(autoBind = true)
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shellService = null
        bindRequested.set(false)
        cachedUid = -1
        refreshStateInternal(autoBind = false)
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQ_CODE_SHIZUKU) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                refreshStateInternal(autoBind = true)
            } else {
                _status.value = ShizukuStatus.NEED_PERMISSION
            }
        }
    }

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            bindRequested.set(false)
            if (binder != null && binder.pingBinder()) {
                val svc = INexusShellService.Stub.asInterface(binder)
                shellService = svc
                cachedUid = try {
                    svc.uid
                } catch (_: Throwable) {
                    try { Shizuku.getUid() } catch (_: Throwable) { 2000 }
                }
                _status.value = if (cachedUid == 0) ShizukuStatus.READY_ROOT else ShizukuStatus.READY_SHELL
            } else {
                shellService = null
                refreshStateInternal(autoBind = false)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            bindRequested.set(false)
            cachedUid = -1
            refreshStateInternal(autoBind = false)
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
        refreshStateInternal(autoBind = true)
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

    fun refreshState(autoBind: Boolean = true): ShizukuStatus {
        refreshStateInternal(autoBind)
        return _status.value
    }

    private fun refreshStateInternal(autoBind: Boolean) {
        val ctx = appContext
        val binderAlive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (!binderAlive) {
            shellService = null
            bindRequested.set(false)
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
            shellService = null
            _status.value = ShizukuStatus.NEED_PERMISSION
            return
        }

        val svc = shellService
        if (svc != null && svc.asBinder().pingBinder()) {
            _status.value = if (cachedUid == 0) ShizukuStatus.READY_ROOT else ShizukuStatus.READY_SHELL
            return
        }

        if (autoBind) {
            bindServiceInternal()
        } else {
            _status.value = ShizukuStatus.CONNECTING
        }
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
                "กำลังเปิดแอป Shizuku — กด 'เริ่มทำงาน' (Wireless Debugging) แล้วกลับมาที่ Nexus Boost ได้เลย"
            } else {
                openShizukuDownloadPage(context)
                "ยังไม่ได้ติดตั้ง Shizuku — กำลังเปิดหน้าดาวน์โหลด Shizuku (ฟรี ปลอดภัย ไม่ต้อง Root)"
            }
        }

        return try {
            if (Shizuku.isPreV11()) {
                "กรุณาอัปเดต Shizuku เป็นเวอร์ชันล่าสุด (v13+)"
            } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                bindServiceInternal()
                "ได้รับสิทธิ์ Shizuku แล้ว กำลังเชื่อมต่อ UserService..."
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

    private fun buildUserServiceArgs(): Shizuku.UserServiceArgs? {
        val ctx = appContext ?: return null
        return Shizuku.UserServiceArgs(
            ComponentName(ctx.packageName, NexusShellUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("nexus_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private fun bindServiceInternal() {
        val args = buildUserServiceArgs() ?: return
        if (shellService?.asBinder()?.pingBinder() == true) return
        if (!bindRequested.compareAndSet(false, true)) return
        _status.value = ShizukuStatus.CONNECTING
        try {
            Shizuku.bindUserService(args, userServiceConnection)
        } catch (_: Throwable) {
            bindRequested.set(false)
            refreshStateInternal(autoBind = false)
        }
    }

    fun isReady(): Boolean {
        val svc = shellService
        return svc != null && svc.asBinder().pingBinder()
    }

    suspend fun ensureBoundAndReady(waitMs: Long = 1800L): Boolean = withContext(Dispatchers.IO) {
        if (isReady()) return@withContext true
        refreshStateInternal(autoBind = true)
        if (_status.value != ShizukuStatus.CONNECTING && !_status.value.isReady) {
            return@withContext false
        }
        val deadline = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < deadline) {
            if (isReady()) return@withContext true
            delay(80L)
        }
        isReady()
    }

    /** Executes a privileged shell command through Shizuku UID 2000/0 UserService. */
    suspend fun execShell(cmd: String, timeoutSec: Int = 8): ShellExecResult = withContext(Dispatchers.IO) {
        if (!ensureBoundAndReady()) {
            return@withContext ShellExecResult(false, -10, "Shizuku not connected")
        }
        val svc = shellService ?: return@withContext ShellExecResult(false, -10, "Shizuku service null")
        try {
            val raw = svc.runCommand(cmd, timeoutSec) ?: return@withContext ShellExecResult(false, -11, "null response")
            val nl = raw.indexOf('\n')
            val code = if (nl > 0) raw.substring(0, nl).trim().toIntOrNull() ?: -1 else raw.trim().toIntOrNull() ?: -1
            val out = if (nl >= 0 && nl + 1 < raw.length) raw.substring(nl + 1) else ""
            ShellExecResult(success = (code == 0), exitCode = code, output = out)
        } catch (t: Throwable) {
            shellService = null
            refreshStateInternal(autoBind = false)
            ShellExecResult(false, -12, t.localizedMessage ?: "Binder error")
        }
    }

    /**
     * Reads REAL hardware frame present timestamps directly from Android SurfaceFlinger!
     * Finds the active game/foreground SurfaceView/BLAST layer (prioritizing targetGamePkg),
     * calls `dumpsys SurfaceFlinger --latency "<layer>"`, and extracts column 2 (actualPresentTime ns)
     * for zero-allocation analysis in compiled Nexus NX2 (`surfaceflinger_fps.nx2`).
     */
    suspend fun sampleRealSurfaceFlingerTimestamps(targetGamePkg: String?): SurfaceFlingerSample? = withContext(Dispatchers.IO) {
        if (!isReady()) return@withContext null

        val listRes = execShell("dumpsys SurfaceFlinger --list", timeoutSec = 3)
        if (!listRes.success || listRes.output.isBlank()) return@withContext null

        val lines = listRes.output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        // Priority order: target game SurfaceView/BLAST -> any game SurfaceView -> any visible app SurfaceView/BLAST
        val candidateLayer = selectBestSurfaceLayer(lines, targetGamePkg) ?: return@withContext null
        val escapedLayer = candidateLayer.replace("\"", "\\\"")
        val latRes = execShell("dumpsys SurfaceFlinger --latency \"$escapedLayer\"", timeoutSec = 3)
        if (!latRes.success || latRes.output.isBlank()) return@withContext null

        val latLines = latRes.output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (latLines.size < 3) return@withContext null

        val refreshNs = latLines[0].toLongOrNull() ?: 16_666_666L
        val timestamps = ArrayList<Long>(latLines.size)
        for (i in 1 until latLines.size) {
            val cols = latLines[i].split('\t')
            if (cols.size >= 2) {
                val presentNs = cols[1].trim().toLongOrNull() ?: continue
                if (presentNs > 0L) {
                    timestamps.add(presentNs)
                }
            }
        }
        if (timestamps.size < 2) return@withContext null
        SurfaceFlingerSample(
            layerName = candidateLayer,
            timestampsNs = timestamps.toLongArray(),
            refreshPeriodNs = refreshNs,
        )
    }

    private fun selectBestSurfaceLayer(layers: List<String>, targetGamePkg: String?): String? {
        val ownPkg = appContext?.packageName ?: "com.nexus.androidoptimizer"
        fun isUsableSurface(line: String): Boolean {
            if (line.contains(ownPkg)) return false
            if (line.contains("StatusBar") || line.contains("NavigationBar") || line.contains("Wallpaper")) return false
            return line.contains("SurfaceView") || line.contains("BLAST") || line.contains("BufferStateLayer")
        }

        if (!targetGamePkg.isNullOrBlank()) {
            layers.lastOrNull { it.contains(targetGamePkg) && isUsableSurface(it) && it.contains("SurfaceView") }?.let { return it }
            layers.lastOrNull { it.contains(targetGamePkg) && isUsableSurface(it) }?.let { return it }
            layers.lastOrNull { it.contains(targetGamePkg) && it.contains("#") }?.let { return it }
        }

        // Fallback: look for popular game layers (e.g. Roblox SurfaceView) or any active SurfaceView
        layers.lastOrNull { isUsableSurface(it) && it.contains("roblox", ignoreCase = true) }?.let { return it }
        layers.lastOrNull { isUsableSurface(it) && it.contains("SurfaceView") }?.let { return it }
        return null
    }
}
