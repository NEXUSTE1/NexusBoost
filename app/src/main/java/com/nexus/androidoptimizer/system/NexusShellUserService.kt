package com.nexus.androidoptimizer.system

import androidx.annotation.Keep
import com.nexus.androidoptimizer.INexusShellService
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * High-speed persistent Shizuku Daemon UserService running inside UID 2000 (Shell) or UID 0 (Root).
 * Stays warm across reconnects (`daemon = true`) so command latency is ~10-25ms instead of
 * spawning a new JVM process on every reconnect.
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
            proc = ProcessBuilder("/system/bin/sh", "-c", cmd)
                .redirectErrorStream(true)
                .start()

            val outBuf = ByteArrayOutputStream(4096)
            val readerThread = Thread {
                try {
                    val stream = proc.inputStream
                    val chunk = ByteArray(4096)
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
                readerThread.join(60L)
                return "-2\ntimeout after ${safeTimeout}s\n${outBuf.toString(Charsets.UTF_8.name())}"
            }
            // Stream hits EOF immediately upon child exit; short join prevents any tail stall
            readerThread.join(80L)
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
