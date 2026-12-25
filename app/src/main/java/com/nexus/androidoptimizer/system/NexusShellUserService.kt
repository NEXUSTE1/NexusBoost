package com.nexus.androidoptimizer.system

import androidx.annotation.Keep
import com.nexus.androidoptimizer.INexusShellService
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running inside Shizuku's UID 2000 (ADB Shell) or UID 0 (Root) process.
 * Instantiated by Shizuku server via reflection (no-arg constructor).
 * Strictly executes bounded, timed shell commands for official Android Game Mode, PowerHAL,
 * SurfaceFlinger real FPS inspection, and safe RAM relief without requiring root or PC tether.
 */
@Keep
class NexusShellUserService : INexusShellService.Stub() {

    override fun destroy() {
        exitProcess(0)
    }

    override fun getUid(): Int {
        return android.os.Process.myUid()
    }

    override fun runCommand(cmd: String?, timeoutSec: Int): String {
        if (cmd.isNullOrBlank()) return "-1\nempty command"
        val safeTimeout = timeoutSec.coerceIn(2, 45).toLong()
        var proc: java.lang.Process? = null
        return try {
            proc = ProcessBuilder("sh", "-c", cmd)
                .redirectErrorStream(true)
                .start()

            val outBuf = ByteArrayOutputStream(4096)
            val readerThread = Thread {
                try {
                    val stream = proc.inputStream
                    val chunk = ByteArray(2048)
                    var total = 0
                    while (true) {
                        val n = stream.read(chunk)
                        if (n <= 0) break
                        if (total < MAX_OUTPUT_BYTES) {
                            val toWrite = minOf(n, MAX_OUTPUT_BYTES - total)
                            outBuf.write(chunk, 0, toWrite)
                            total += toWrite
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            readerThread.isDaemon = true
            readerThread.start()

            val finished = proc.waitFor(safeTimeout, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                readerThread.join(300L)
                return "-2\ntimeout after ${safeTimeout}s\n${outBuf.toString(Charsets.UTF_8.name())}"
            }
            readerThread.join(500L)
            val exitCode = proc.exitValue()
            "$exitCode\n${outBuf.toString(Charsets.UTF_8.name())}"
        } catch (t: Throwable) {
            "-3\n${t.javaClass.simpleName}: ${t.message ?: "exec failed"}"
        } finally {
            try {
                proc?.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val MAX_OUTPUT_BYTES = 64 * 1024
    }
}
