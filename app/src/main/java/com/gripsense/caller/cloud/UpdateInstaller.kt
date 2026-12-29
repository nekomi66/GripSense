package com.gripsense.caller.cloud

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest

/**
 * 通过系统 DownloadManager 下载 GitHub Release 里的 APK，再用 FileProvider 拉起系统安装器。
 * 不做静默安装：APK 由用户确认安装，符合 Android 安全模型。
 */
object UpdateInstaller {

    data class DownloadTicket(val id: Long, val fileName: String)

    data class DownloadSnapshot(
        val status: Int,
        val reason: Int,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val localUri: String? = null
    )

    private val SHA256_HEX = Regex("""^[0-9a-fA-F]{64}$""")

    fun fileNameFor(update: ReleaseUpdate): String {
        val safe = update.versionName
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "update" }
            .take(48)
        return "GripSense-$safe.apk"
    }

    fun enqueue(context: Context, update: ReleaseUpdate): DownloadTicket? {
        return enqueueUrl(
            context = context,
            url = update.apkUrl,
            fileName = fileNameFor(update),
            title = "GripSense ${update.versionName}"
        )
    }

    fun enqueueUrl(context: Context, url: String, fileName: String, title: String): DownloadTicket? {
        if (!CloudUrls.isTrustedDownload(url)) return null
        val dm = context.getSystemService(DownloadManager::class.java) ?: return null
        val safeName = fileName
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(80)
            .ifBlank { "GripSense-update.apk" }
            .let { if (it.endsWith(".apk", ignoreCase = true)) it else "$it.apk" }
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return null
        try {
            pruneOldApks(context, keepFileName = null)
            val target = File(dir, safeName)
            if (target.exists()) target.delete()
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setTitle(title)
                setDescription("正在下载更新安装包")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, safeName)
                setMimeType("application/vnd.android.package-archive")
                addRequestHeader("User-Agent", "GripSense-Android")
                setAllowedOverMetered(true)
                setAllowedOverRoaming(false)
            }
            return DownloadTicket(dm.enqueue(request), safeName)
        } catch (_: Throwable) {
            return null
        }
    }

    fun pruneOldApks(context: Context, keepFileName: String? = null) {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return
        try {
            dir.listFiles()?.forEach { file ->
                if (file.isFile &&
                    file.name.startsWith("GripSense-") &&
                    file.name.endsWith(".apk", ignoreCase = true) &&
                    file.name != keepFileName
                ) {
                    file.delete()
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun cancel(context: Context, downloadId: Long) {
        if (downloadId <= 0L) return
        try {
            context.getSystemService(DownloadManager::class.java)?.remove(downloadId)
        } catch (_: Throwable) {
        }
    }

    fun query(context: Context, downloadId: Long): DownloadSnapshot? {
        if (downloadId <= 0L) return null
        val dm = context.getSystemService(DownloadManager::class.java) ?: return null
        return try {
            val cursor = dm.query(DownloadManager.Query().setFilterById(downloadId)) ?: return null
            cursor.use {
                if (!it.moveToFirst()) return null
                val localUriIdx = it.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
                val localUri = if (localUriIdx >= 0) it.getString(localUriIdx) else null
                DownloadSnapshot(
                    status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
                    reason = if (it.getColumnIndex(DownloadManager.COLUMN_REASON) >= 0) {
                        it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    } else 0,
                    downloadedBytes = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                    totalBytes = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                    localUri = localUri
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun downloadedFile(context: Context, fileName: String): File? {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return null
        return File(dir, fileName).takeIf { it.isFile }
    }

    fun downloadedFile(context: Context, snapshot: DownloadSnapshot?, fallbackFileName: String?): File? {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return null
        val dirCanonical = try {
            dir.canonicalPath
        } catch (_: Throwable) {
            return null
        }
        val uriStr = snapshot?.localUri
        if (!uriStr.isNullOrBlank()) {
            try {
                val uri = Uri.parse(uriStr)
                if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                    val candidate = File(uri.path!!)
                    val candCanonical = candidate.canonicalPath
                    if (candCanonical.startsWith("$dirCanonical${File.separator}") && candidate.isFile) {
                        return candidate
                    }
                }
            } catch (_: Throwable) {
            }
        }
        if (!fallbackFileName.isNullOrBlank()) {
            return downloadedFile(context, fallbackFileName)
        }
        return null
    }

    fun verifySha256(file: File, expected: String?): Boolean {
        val normalized = expected?.trim().orEmpty()
        if (normalized.length != 64 || !SHA256_HEX.matches(normalized)) return false
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            actual.equals(normalized, ignoreCase = true)
        } catch (_: Throwable) {
            false
        }
    }

    fun canInstall(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()
    }

    fun openInstallPermissionSettings(context: Context): Boolean {
        val pkg = context.packageName
        val candidates = listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$pkg")),
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return true
            } catch (_: Throwable) {
                continue
            }
        }
        return false
    }

    /**
     * 拉起系统安装器。返回 false 表示无法读取安装包或没有可用安装器。
     */
    fun install(context: Context, file: File): Boolean {
        if (!file.isFile) return false
        return try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
