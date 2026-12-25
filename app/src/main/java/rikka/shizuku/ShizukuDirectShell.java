package rikka.shizuku;

import androidx.annotation.Keep;
import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuService;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Direct shizuku_server shell execution channel inside package `rikka.shizuku`.
 *
 * Why this exists:
 * On Xiaomi HyperOS 3 + MediaTek + Android 16 (e.g., Redmi Pad 2 25040RP0AG / Helio G100-Ultra),
 * Shizuku's UserService starter crashes internally inside `LoadedApk.makeApplicationInner`
 * (ActivityThread.mBoundApplication == null), causing `bindUserService()` to hang forever.
 * Calling `Shizuku.requireService().newProcess(...)` runs directly inside `shizuku_server`
 * (UID 2000 / UID 0) with zero UserService startup, zero reflection, and ~10ms latency!
 */
@Keep
public final class ShizukuDirectShell {

    private static final int MAX_OUTPUT_BYTES = 64 * 1024;

    public static final class DirectResult {
        public final boolean success;
        public final int exitCode;
        public final String output;

        public DirectResult(boolean success, int exitCode, String output) {
            this.success = success;
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    private ShizukuDirectShell() {
    }

    public static DirectResult exec(String cmd, int timeoutSec) {
        if (cmd == null || cmd.trim().isEmpty()) {
            return new DirectResult(false, -1, "empty command");
        }
        int safeTimeout = Math.max(2, Math.min(45, timeoutSec));
        ShizukuRemoteProcess proc = null;
        try {
            IShizukuService svc = Shizuku.requireService();
            IRemoteProcess remote = svc.newProcess(
                new String[]{"/system/bin/sh", "-c", cmd},
                null,
                null
            );
            if (remote == null) {
                return new DirectResult(false, -2, "shizuku newProcess returned null");
            }
            proc = new ShizukuRemoteProcess(remote);

            final ByteArrayOutputStream outBuf = new ByteArrayOutputStream(4096);
            final ByteArrayOutputStream errBuf = new ByteArrayOutputStream(1024);
            final InputStream stdout = proc.getInputStream();
            final InputStream stderr = proc.getErrorStream();

            Thread outReader = new Thread(() -> drainBounded(stdout, outBuf, MAX_OUTPUT_BYTES), "nx-sz-out");
            Thread errReader = new Thread(() -> drainBounded(stderr, errBuf, 16 * 1024), "nx-sz-err");
            outReader.setDaemon(true);
            errReader.setDaemon(true);
            outReader.start();
            errReader.start();

            boolean finished = proc.waitForTimeout(safeTimeout, TimeUnit.SECONDS);
            if (!finished) {
                try {
                    proc.destroy();
                } catch (Throwable ignored) {
                }
                outReader.join(80L);
                errReader.join(50L);
                return new DirectResult(false, -3, "timeout after " + safeTimeout + "s");
            }

            outReader.join(150L);
            errReader.join(80L);

            int exitCode;
            try {
                exitCode = proc.exitValue();
            } catch (Throwable t) {
                exitCode = -4;
            }

            String outStr = outBuf.toString(StandardCharsets.UTF_8.name());
            String errStr = errBuf.toString(StandardCharsets.UTF_8.name());
            String combined = errStr.isEmpty()
                ? outStr
                : (outStr.isEmpty() ? errStr : (outStr + "\n" + errStr));
            return new DirectResult(exitCode == 0, exitCode, combined);
        } catch (Throwable t) {
            return new DirectResult(false, -5, t.getClass().getSimpleName() + ": " + (t.getMessage() != null ? t.getMessage() : "shizuku exec error"));
        } finally {
            if (proc != null) {
                try {
                    proc.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void drainBounded(InputStream is, ByteArrayOutputStream dst, int limitBytes) {
        if (is == null) return;
        byte[] buf = new byte[4096];
        int total = 0;
        try {
            int n;
            while ((n = is.read(buf)) > 0) {
                if (total < limitBytes) {
                    int w = Math.min(n, limitBytes - total);
                    dst.write(buf, 0, w);
                    total += w;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                is.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
