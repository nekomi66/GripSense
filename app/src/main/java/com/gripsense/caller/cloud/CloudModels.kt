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
    val publishedAt: String,
    val mirrorUrl: String? = null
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
        put("mirrorUrl", mirrorUrl ?: "")
    }.toString()

    companion object {
        fun fromJson(text: String?): ReleaseUpdate? {
            if (text.isNullOrBlank()) return null
            return try {
                val o = JSONObject(text)
                val apkUrl = o.optString("apkUrl")
                if (!CloudUrls.isTrustedDownload(apkUrl)) return null
                val mirrorUrl = o.optString("mirrorUrl").takeIf {
                    it.isNotBlank() && CloudUrls.isTrustedDownload(it)
                }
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
                    publishedAt = o.optString("publishedAt"),
                    mirrorUrl = mirrorUrl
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

    const val ANNOUNCEMENTS_URL = "https://raw.githubusercontent.com/$OWNER/$REPO/$BRANCH/announcements.json"
    const val DOWNLOAD_PREFIX = "https://github.com/$OWNER/$REPO/releases/download/"
    const val LATEST_UPDATE_URL = "https://github.com/$OWNER/$REPO/releases/latest/download/update.json"
    const val RELEASE_PAGE_PREFIX = "https://github.com/$OWNER/$REPO/releases/tag/"

    // Cloudflare reverse proxies (custom domain first, then the workers.dev fallback).
    const val PROXY_BASE = "https://gripsense.7319520.xyz"
    const val PROXY_WORKERS_BASE = "https://gripsense-proxy.1258995808.workers.dev"
    val PROXY_BASES = listOf(PROXY_BASE, PROXY_WORKERS_BASE)

    private val SAFE_SEGMENT = Regex("""^[A-Za-z0-9._+-]+$""")

    fun isSafeSegment(value: String): Boolean = SAFE_SEGMENT.matches(value)

    fun proxyLatestUrl(base: String): String = "$base/latest.json"

    fun proxyAnnouncementsUrl(base: String): String = "$base/announcements.json"

    fun githubDownloadUrl(tag: String, apkName: String): String? =
        if (isSafeSegment(tag) && isSafeSegment(apkName)) "$DOWNLOAD_PREFIX$tag/$apkName" else null

    fun proxyDownloadUrl(base: String, tag: String, apkName: String): String? =
        if (base in PROXY_BASES && isSafeSegment(tag) && isSafeSegment(apkName)) {
            "$base/download/$tag/$apkName"
        } else {
            null
        }

    fun releasePageUrl(tag: String): String =
        if (isSafeSegment(tag)) "$RELEASE_PAGE_PREFIX$tag" else "https://github.com/$OWNER/$REPO/releases"

    fun isGithubDownload(url: String): Boolean {
        if (!url.startsWith(DOWNLOAD_PREFIX)) return false
        return try {
            val uri = URI(url)
            uri.scheme == "https" && uri.host == "github.com"
        } catch (_: Throwable) {
            false
        }
    }

    fun proxyBaseOf(url: String): String? {
        for (base in PROXY_BASES) {
            if (url.startsWith("$base/download/")) return base
        }
        return null
    }

    fun isTrustedDownload(url: String): Boolean {
        return isGithubDownload(url) || proxyBaseOf(url) != null
    }

    fun toGithubDownload(proxyUrl: String): String? {
        for (base in PROXY_BASES) {
            val prefix = "$base/download/"
            if (proxyUrl.startsWith(prefix)) return DOWNLOAD_PREFIX + proxyUrl.removePrefix(prefix)
        }
        return if (isGithubDownload(proxyUrl)) proxyUrl else null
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
