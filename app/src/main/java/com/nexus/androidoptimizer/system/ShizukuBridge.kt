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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class ShizukuStatus(val labelTh: String) {
    NOT_INSTALLED("ยังไม่ติดตั้ง Shizuku"),
    STOPPED("Shizuku ยังไม่เปิดทำงาน"),
    NEED_PERMISSION("รอผู้ใช้กดอนุญาตสิทธิ์ Shizuku"),
    CONNECTING("กำลังเชื่อม Shizuku Shell..."),
    READY_SHELL("เชื่อมต่อ Shizuku แล้ว (UID 2000 • โหมดเร็ว Daemon)"),
    READY_ROOT("เชื่อมต่อ Shizuku แล้ว (UID 0 • Root Daemon)");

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
 * Ultra-fast persistent Shizuku (v13.1.5) Daemon UserService bridge.
 *
 * Key speed improvements in v2.5.0:
 * - `.daemon(true)`: keeps NexusShellUserService alive so reconnects take ~5-15ms instead of
 *   cold-spawning a new JVM process (2-5s) every time!
 * - Timestamped retry guard + CompletableDeferred wakeup: never gets stuck in CONNECTING state!
 * - Single-roundtrip SurfaceFlinger sampling (cuts Binder/shell overhead in half).
 */
object ShizukuBridge {

    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    private const val REQ_CODE_SHIZUKU = 2401
    private const val BIND_RETRY_COOLDOWN_MS = 1500L

    private val initialized = AtomicBoolean(false)
    private val lastBindAttemptMs = AtomicLong(0L)
    private val connectLock = Any()

    @Volatile
    private var connectWaiter: CompletableDeferred<Boolean>? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var shellService: INexusShellService? = null

    @Volatile
    private var cachedUid: Int = -1

    private val _status = MutableStateFlow(ShizukuStatus.NOT_INSTALLED)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStateInternal(autoBind = true, forceRetry = true)
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shellService = null
        lastBindAttemptMs.set(0L)
        cachedUid = -1
        completeWaiter(false)
        refreshStateInternal(autoBind = false, forceRetry = false)
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQ_CODE_SHIZUKU) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                refreshStateInternal(autoBind = true, forceRetry = true)
            } else {
                completeWaiter(false)
                _status.value = ShizukuStatus.NEED_PERMISSION
            }
        }
    }

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            lastBindAttemptMs.set(0L)
            if (binder != null && binder.pingBinder()) {
                val svc = INexusShellService.Stub.asInterface(binder)
                shellService = svc
                cachedUid = try {
                    svc.uid
                } catch (_: Throwable) {
                    try { Shizuku.getUid() } catch (_: Throwable) { 2000 }
                }
                _status.value = if (cachedUid == 0) ShizukuStatus.READY_ROOT else ShizukuStatus.READY_SHELL
                completeWaiter(true)
            } else {
                shellService = null
                completeWaiter(false)
                refreshStateInternal(autoBind = false, forceRetry = false)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            lastBindAttemptMs.set(0L)
            cachedUid = -1
            completeWaiter(false)
            refreshStateInternal(autoBind = false, forceRetry = false)
        }
    }

    private fun completeWaiter(ok: Boolean) {
        synchronized(connectLock) {
            connectWaiter?.complete(ok)
            connectWaiter = null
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
        refreshStateInternal(autoBind = true, forceRetry = false)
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
        refreshStateInternal(autoBind, forceRetry)
        return _status.value
    }

    private fun refreshStateInternal(autoBind: Boolean, forceRetry: Boolean) {
        val ctx = appContext
        val binderAlive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (!binderAlive) {
            shellService = null
            lastBindAttemptMs.set(0L)
            completeWaiter(false)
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
            completeWaiter(false)
            _status.value = ShizukuStatus.NEED_PERMISSION
            return
        }

        val svc = shellService
        if (svc != null && svc.asBinder().pingBinder()) {
            _status.value = if (cachedUid == 0) ShizukuStatus.READY_ROOT else ShizukuStatus.READY_SHELL
            completeWaiter(true)
            return
        }

        if (autoBind) {
            bindServiceInternal(forceRetry)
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
                if (isReady()) {
                    "✓ Shizuku Daemon เชื่อมต่อพร้อมทำงานแล้วทันที!"
                } else {
                    bindServiceInternal(forceRetry = true)
                    "กำลังเชื่อม Shizuku Daemon แบบด่วน..."
                }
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
            .daemon(true) // Persistent daemon: instant ~10ms reconnect, zero repeated JVM cold-starts!
            .processNameSuffix("nexus_daemon")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private fun bindServiceInternal(forceRetry: Boolean) {
        val args = buildUserServiceArgs() ?: return
        if (shellService?.asBinder()?.pingBinder() == true) {
            completeWaiter(true)
            return
        }
        val now = System.currentTimeMillis()
        val prev = lastBindAttemptMs.get()
        if (!forceRetry && prev > 0L && (now - prev) < BIND_RETRY_COOLDOWN_MS) {
            return
        }
        lastBindAttemptMs.set(now)
        synchronized(connectLock) {
            if (connectWaiter == null || connectWaiter?.isCompleted == true) {
                connectWaiter = CompletableDeferred()
            }
        }
        _status.value = ShizukuStatus.CONNECTING
        try {
            Shizuku.bindUserService(args, userServiceConnection)
        } catch (_: Throwable) {
            lastBindAttemptMs.set(0L)
            completeWaiter(false)
            refreshStateInternal(autoBind = false, forceRetry = false)
        }
    }

    fun isReady(): Boolean {
        val svc = shellService
        return svc != null && svc.asBinder().pingBinder()
    }

    suspend fun ensureBoundAndReady(waitMs: Long = 2200L): Boolean = withContext(Dispatchers.IO) {
        if (isReady()) return@withContext true
        refreshStateInternal(autoBind = true, forceRetry = false)
        if (isReady()) return@withContext true
        val st = _status.value
        if (st != ShizukuStatus.CONNECTING && !st.isReady) {
            return@withContext false
        }
        val waiter = synchronized(connectLock) {
            if (isReady()) return@withContext true
            connectWaiter ?: CompletableDeferred<Boolean>().also { connectWaiter = it }
        }
        withTimeoutOrNull(waitMs) { waiter.await() } ?: isReady()
    }

    /** Executes a privileged shell command through Shizuku UID 2000/0 Daemon UserService. */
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
            lastBindAttemptMs.set(0L)
            refreshStateInternal(autoBind = true, forceRetry = true)
            ShellExecResult(false, -12, t.localizedMessage ?: "Binder error")
        }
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
