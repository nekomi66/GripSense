package com.gripsense.caller.cloud

import java.net.URI
import org.json.JSONObject

internal fun JSONObject.optStringSafe(name: String, fallback: String = ""): String {
    if (isNull(name)) return fallback
    return optString(name, fallback)
}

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
        val remote = SemVer.parse(versionName) ?: SemVer.parse(tagName) ?: return false
        val current = SemVer.parse(currentVersionName) ?: SemVer(0, 0, 0)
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
                val apkUrl = o.optStringSafe("apkUrl")
                if (!CloudUrls.isTrustedDownload(apkUrl)) return null
                val mirrorUrl = o.optStringSafe("mirrorUrl").takeIf {
                    it.isNotBlank() && CloudUrls.isTrustedDownload(it)
                }
                ReleaseUpdate(
                    versionCode = o.optLong("versionCode"),
                    versionName = o.optStringSafe("versionName"),
                    tagName = o.optStringSafe("tagName"),
                    apkUrl = apkUrl,
                    apkName = o.optStringSafe("apkName"),
                    sha256 = o.optStringSafe("sha256").takeIf { it.isNotBlank() },
                    sizeBytes = o.optLong("sizeBytes"),
                    notes = o.optStringSafe("notes"),
                    htmlUrl = CloudUrls.safeWebUrl(o.optStringSafe("htmlUrl")) ?: "",
                    publishedAt = o.optStringSafe("publishedAt"),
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
    val pinned: Boolean = false,
    val minVersionCode: Long = 0L,
    val maxVersionCode: Long = 0L
) {
    /** 当前版本是否适用该公告（用于自动弹窗过滤，避免已更新到最新版仍被旧升级公告打扰）。 */
    fun appliesToVersion(currentVersionCode: Long): Boolean {
        if (currentVersionCode <= 0L) return true
        if (minVersionCode > 0L && currentVersionCode < minVersionCode) return false
        if (maxVersionCode > 0L && currentVersionCode > maxVersionCode) return false
        return true
    }
}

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
    const val DIRECT_DL_URL = "$PROXY_BASE/dl"
    const val PROXY_WORKERS_BASE = "https://gripsense-proxy.1258995808.workers.dev"
    val PROXY_BASES = listOf(PROXY_BASE, PROXY_WORKERS_BASE)

    private val SAFE_SEGMENT = Regex("""^[A-Za-z0-9._+-]+$""")

    fun isSafeSegment(value: String): Boolean =
        value != "." && value != ".." && SAFE_SEGMENT.matches(value)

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

    private fun hasValidApkSegments(rawTail: String): Boolean {
        val segments = rawTail.split('/')
        if (segments.size != 2) return false
        val (tag, apkName) = segments
        return isSafeSegment(tag) &&
            isSafeSegment(apkName) &&
            apkName.endsWith(".apk", ignoreCase = true)
    }

    fun isGithubDownload(url: String): Boolean {
        if (!url.startsWith(DOWNLOAD_PREFIX)) return false
        return try {
            val uri = URI(url)
            if (uri.scheme != "https" || uri.host != "github.com" || uri.port != -1) return false
            if (uri.query != null || uri.fragment != null || uri.userInfo != null) return false
            val rawPath = uri.rawPath ?: return false
            val expectedPrefix = "/$OWNER/$REPO/releases/download/"
            if (!rawPath.startsWith(expectedPrefix)) return false
            hasValidApkSegments(rawPath.removePrefix(expectedPrefix))
        } catch (_: Throwable) {
            false
        }
    }

    fun proxyBaseOf(url: String): String? {
        val uri = try {
            URI(url)
        } catch (_: Throwable) {
            return null
        }
        if (uri.scheme != "https" || uri.port != -1) return null
        if (uri.query != null || uri.fragment != null || uri.userInfo != null) return null
        val rawPath = uri.rawPath ?: return null
        if (!rawPath.startsWith("/download/")) return null
        if (!hasValidApkSegments(rawPath.removePrefix("/download/"))) return null
        for (base in PROXY_BASES) {
            val baseUri = URI(base)
            if (uri.host == baseUri.host && url.startsWith("$base/download/")) {
                return base
            }
        }
        return null
    }

    fun isTrustedDownload(url: String): Boolean {
        return isGithubDownload(url) || proxyBaseOf(url) != null
    }

    fun toGithubDownload(proxyUrl: String): String? {
        val base = proxyBaseOf(proxyUrl)
        if (base != null) {
            return DOWNLOAD_PREFIX + proxyUrl.removePrefix("$base/download/")
        }
        return if (isGithubDownload(proxyUrl)) proxyUrl else null
    }

    fun safeWebUrl(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        return try {
            val uri = URI(value)
            if ((uri.scheme == "https" || uri.scheme == "http") && !uri.host.isNullOrBlank()) {
                value
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }
}
