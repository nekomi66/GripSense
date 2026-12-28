package com.gripsense.caller.cloud

import java.net.URI
import org.json.JSONObject

data class ReleaseUpdate(
    val versionCode: Long,
    val versionName: String,
    val tagName: String,
    val apkUrl: String,
    val apkName: String,
    val sha256: String?,
    val sizeBytes: Long,
    val notes: String,
    val htmlUrl: String,
    val publishedAt: String
) {
    fun isNewerThan(currentVersionCode: Long, currentVersionName: String): Boolean {
        if (versionCode > 0L) return versionCode > currentVersionCode
        val remote = SemVer.parse(versionName) ?: return false
        val current = SemVer.parse(currentVersionName) ?: return false
        return remote > current
    }

    fun toJson(): String = JSONObject().apply {
        put("versionCode", versionCode)
        put("versionName", versionName)
        put("tagName", tagName)
        put("apkUrl", apkUrl)
        put("apkName", apkName)
        put("sha256", sha256 ?: "")
        put("sizeBytes", sizeBytes)
        put("notes", notes)
        put("htmlUrl", htmlUrl)
        put("publishedAt", publishedAt)
    }.toString()

    companion object {
        fun fromJson(text: String?): ReleaseUpdate? {
            if (text.isNullOrBlank()) return null
            return try {
                val o = JSONObject(text)
                val apkUrl = o.optString("apkUrl")
                if (!CloudUrls.isTrustedDownload(apkUrl)) return null
                ReleaseUpdate(
                    versionCode = o.optLong("versionCode"),
                    versionName = o.optString("versionName"),
                    tagName = o.optString("tagName"),
                    apkUrl = apkUrl,
                    apkName = o.optString("apkName"),
                    sha256 = o.optString("sha256").takeIf { it.isNotBlank() },
                    sizeBytes = o.optLong("sizeBytes"),
                    notes = o.optString("notes"),
                    htmlUrl = CloudUrls.safeWebUrl(o.optString("htmlUrl")) ?: "",
                    publishedAt = o.optString("publishedAt")
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}

data class Announcement(
    val id: String,
    val title: String,
    val content: String,
    val level: String = "info",
    val link: String? = null,
    val linkLabel: String? = null,
    val publishedAt: String = "",
    val expiresAt: String = "",
    val pinned: Boolean = false
)

data class AnnouncementPayload(
    val items: List<Announcement>,
    val rawJson: String
)

sealed class CloudResult<out T> {
    data class Success<T>(val value: T) : CloudResult<T>()
    data class Failure(val message: String) : CloudResult<Nothing>()
}

internal object CloudUrls {
    const val OWNER = "nekomi66"
    const val REPO = "GripSense"
    const val BRANCH = "main"

    const val API_BASE = "https://api.github.com/repos/$OWNER/$REPO"
    const val RELEASES_URL = "$API_BASE/releases?per_page=40"
    const val ANNOUNCEMENTS_URL = "https://raw.githubusercontent.com/$OWNER/$REPO/$BRANCH/announcements.json"
    const val DOWNLOAD_PREFIX = "https://github.com/$OWNER/$REPO/releases/download/"

    fun isTrustedDownload(url: String): Boolean {
        if (!url.startsWith(DOWNLOAD_PREFIX)) return false
        return try {
            val uri = URI(url)
            uri.scheme == "https" && uri.host == "github.com"
        } catch (_: Throwable) {
            false
        }
    }

    fun isTrustedAsset(url: String): Boolean {
        if (!url.startsWith("https://github.com/$OWNER/$REPO/releases/download/")) return false
        return try {
            val uri = URI(url)
            uri.scheme == "https" && uri.host == "github.com"
        } catch (_: Throwable) {
            false
        }
    }

    fun safeWebUrl(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        return try {
            val uri = URI(value)
            if (uri.scheme == "https" || uri.scheme == "http") value else null
        } catch (_: Throwable) {
            null
        }
    }
}
