package com.nexus.androidoptimizer.system

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.nexus.androidoptimizer.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseUpdateInfo(
    val latestVersion: String,
    val currentVersion: String,
    val hasUpdate: Boolean,
    val apkDownloadUrl: String?,
    val apkSizeBytes: Long,
    val releaseNotes: String,
    val releasePageUrl: String,
)

sealed class UpdateCheckOutcome {
    data class Success(val info: ReleaseUpdateInfo) : UpdateCheckOutcome()
    data class Error(val messageTh: String) : UpdateCheckOutcome()
}

/**
 * Zero-dependency In-App OTA Updater powered by GitHub Releases (NEXUSTE1/NexusBoost).
 * Checks latest release, downloads signed APK with live progress, and launches Android's
 * official FileProvider Package Installer for clean in-place upgrades.
 */
class AppUpdater(private val context: Context) {

    suspend fun checkForUpdate(): UpdateCheckOutcome = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val url = URL(GITHUB_LATEST_RELEASE_API)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "NexusBoost-Android/${BuildConfig.VERSION_NAME}")
            }
            val code = conn.responseCode
            if (code != 200) {
                return@withContext UpdateCheckOutcome.Error("เช็กเวอร์ชันไม่สำเร็จ (HTTP $code)")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").removePrefix("v").trim()
            val notes = json.optString("body", "").ifBlank { "ปรับปรุงความลื่นไหลและแก้ไขบัค" }
            val htmlUrl = json.optString("html_url", GITHUB_RELEASES_WEB)

            var apkUrl: String? = null
            var apkSize = 0L
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset.optString("browser_download_url", "").takeIf { it.isNotBlank() }
                        apkSize = asset.optLong("size", 0L)
                        break
                    }
                }
            }

            val current = BuildConfig.VERSION_NAME
            val isNewer = compareVersions(tag, current) > 0

            UpdateCheckOutcome.Success(
                ReleaseUpdateInfo(
                    latestVersion = tag.ifBlank { current },
                    currentVersion = current,
                    hasUpdate = isNewer && apkUrl != null,
                    apkDownloadUrl = apkUrl,
                    apkSizeBytes = apkSize,
                    releaseNotes = notes,
                    releasePageUrl = htmlUrl,
                )
            )
        } catch (e: Throwable) {
            UpdateCheckOutcome.Error("ไม่สามารถเชื่อมต่อเซิร์ฟเวอร์อัปเดตได้: ${e.localizedMessage ?: "No internet"}")
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun downloadUpdateApk(
        downloadUrl: String,
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val outDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(outDir, "NexusBoost-update.apk")
            if (outFile.exists()) outFile.delete()

            var currentUrl = downloadUrl
            var redirects = 0
            while (redirects < 6) {
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", "NexusBoost-Android/${BuildConfig.VERSION_NAME}")
                }
                val code = conn.responseCode
                if (code in 301..308) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrBlank()) return@withContext Result.failure(IllegalStateException("Invalid redirect"))
                    currentUrl = loc
                    redirects++
                } else {
                    break
                }
            }

            val activeConn = conn ?: return@withContext Result.failure(IllegalStateException("No connection"))
            if (activeConn.responseCode != 200) {
                return@withContext Result.failure(IllegalStateException("HTTP ${activeConn.responseCode}"))
            }

            val total = activeConn.contentLengthLong.coerceAtLeast(1L)
            var downloaded = 0L
            var lastPct = -1
            activeConn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct)
                        }
                    }
                    output.flush()
                }
            }
            onProgress(100)
            Result.success(outFile)
        } catch (e: Throwable) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    /** Returns true if Android allows this app to launch the APK package installer directly. */
    fun canInstallPackages(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun createInstallPermissionIntent(): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun launchApkInstaller(apkFile: File): Boolean {
        return try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        const val GITHUB_REPO = "NEXUSTE1/NexusBoost"
        const val GITHUB_LATEST_RELEASE_API = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
        const val GITHUB_RELEASES_WEB = "https://github.com/$GITHUB_REPO/releases/latest"

        /** Semver comparator: returns >0 if remote > local, 0 if equal, <0 if remote < local. */
        fun compareVersions(remote: String, local: String): Int {
            val r = remote.removePrefix("v").split('.').map { it.toIntOrNull() ?: 0 }
            val l = local.removePrefix("v").split('.').map { it.toIntOrNull() ?: 0 }
            val maxLen = maxOf(r.size, l.size)
            for (i in 0 until maxLen) {
                val rv = r.getOrElse(i) { 0 }
                val lv = l.getOrElse(i) { 0 }
                if (rv != lv) return rv.compareTo(lv)
            }
            return 0
        }
    }
}
