package com.gripsense.caller.cloud

import android.os.Handler
import android.os.Looper
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * 只依赖 GitHub（经 Cloudflare Worker 反代加速）的云端能力：
 * - 更新：读取 GitHub Releases latest/download/update.json 元数据，再下载同名 APK；
 * - 公告：读取仓库 main 分支的 announcements.json。
 *
 * 不保存、不需要也不接受任何 GitHub Token；仓库公开后 App 以匿名方式访问。
 */
object CloudCenter {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private const val USER_AGENT = "GripSense-Android"
    private val SHA256_HEX = Regex("""^[0-9a-fA-F]{64}$""")

    private data class HttpResult(val code: Int, val body: String)

    private fun get(url: String, accept: String = "application/vnd.github+json"): HttpResult {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 6_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", accept)
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("Pragma", "no-cache")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            HttpResult(code, body)
        } finally {
            conn.disconnect()
        }
    }

    private fun describeHttpFailure(code: Int, body: String): String = when (code) {
        404 -> "找不到云端内容（HTTP 404）：仓库可能尚未公开，或资源尚未发布"
        403 -> "云端服务拒绝了请求（HTTP 403），可能被网络策略或 Cloudflare 拦截，请稍后再试"
        429 -> "请求过于频繁（HTTP 429），请稍后再试"
        else -> {
            val rate = try {
                JSONObject(body).optStringSafe("message").take(80)
            } catch (_: Throwable) {
                ""
            }
            if (rate.isNotBlank()) "GitHub 返回 HTTP $code：$rate" else "GitHub 返回 HTTP $code"
        }
    }

    private fun httpFailure(code: Int, body: String): CloudResult.Failure =
        CloudResult.Failure(describeHttpFailure(code, body))

    private fun networkFailure(t: Throwable): CloudResult.Failure =
        CloudResult.Failure("无法连接更新服务：${t.message ?: "网络不可用"}（请检查网络或代理）")

    // ==================== 更新检查 ====================

    fun checkUpdate(
        currentVersionCode: Long,
        currentVersionName: String,
        callback: (CloudResult<ReleaseUpdate?>) -> Unit
    ) {
        scope.launch {
            val result = try {
                fetchUpdateBlocking(currentVersionCode, currentVersionName)
            } catch (t: Throwable) {
                networkFailure(t)
            }
            mainHandler.post { callback(result) }
        }
    }

    private fun fetchUpdateBlocking(currentVersionCode: Long, currentVersionName: String): CloudResult<ReleaseUpdate?> {
        var lastFailure: CloudResult.Failure? = null
        // Prefer the Cloudflare proxies, then fall back to GitHub's /releases/latest/download URL.
        // This avoids the anonymous GitHub API rate limit entirely.
        for (proxyBase in CloudUrls.PROXY_BASES) {
            val attempt = try {
                fetchLatestUpdate(proxyBase, CloudUrls.proxyLatestUrl(proxyBase), currentVersionCode, currentVersionName)
            } catch (t: Throwable) {
                networkFailure(t)
            }
            if (attempt is CloudResult.Success) return attempt
            if (attempt is CloudResult.Failure) lastFailure = attempt
        }
        val direct = try {
            fetchLatestUpdate(null, CloudUrls.LATEST_UPDATE_URL, currentVersionCode, currentVersionName)
        } catch (t: Throwable) {
            networkFailure(t)
        }
        if (direct is CloudResult.Success) return direct
        if (direct is CloudResult.Failure) lastFailure = direct
        return lastFailure ?: CloudResult.Failure("无法获取更新信息")
    }

    private fun fetchLatestUpdate(
        proxyBase: String?,
        url: String,
        currentVersionCode: Long,
        currentVersionName: String
    ): CloudResult<ReleaseUpdate?> {
        val res = get(url, "application/json")
        if (res.code !in 200..299) return httpFailure(res.code, res.body)
        val json = try {
            JSONObject(res.body)
        } catch (_: Throwable) {
            return CloudResult.Failure("更新元数据格式异常")
        }

        val rawVersionName = json.optStringSafe("versionName").trim()
        val tag = json.optStringSafe("tag").trim().ifBlank {
            if (rawVersionName.isNotBlank()) "v${rawVersionName.substringBefore("-")}" else ""
        }
        val apkName = json.optStringSafe("apk").trim()
        val versionName = rawVersionName.ifBlank { tag.removePrefix("v") }
        if (tag.isBlank() || !CloudUrls.isSafeSegment(tag) ||
            apkName.isBlank() || !CloudUrls.isSafeSegment(apkName) ||
            !apkName.endsWith(".apk", ignoreCase = true)
        ) {
            return CloudResult.Failure("更新元数据缺少有效的 tag 或 apk 文件名")
        }

        val sha256 = json.optStringSafe("sha256").trim()
        if (!SHA256_HEX.matches(sha256)) {
            return CloudResult.Failure("更新元数据缺少有效的 SHA-256 校验值")
        }

        val versionCode = json.optLong("versionCode", 0L)
        if (versionCode > 0L) {
            if (versionCode <= currentVersionCode) return CloudResult.Success(null)
        } else {
            val remote = SemVer.parse(versionName) ?: SemVer.parse(tag)
            val current = SemVer.parse(currentVersionName) ?: SemVer(0, 0, 0)
            if (remote == null || remote <= current) return CloudResult.Success(null)
        }

        val githubUrl = CloudUrls.githubDownloadUrl(tag, apkName)
            ?: return CloudResult.Failure("更新元数据中的下载路径无效")
        val proxyUrl = if (proxyBase != null) CloudUrls.proxyDownloadUrl(proxyBase, tag, apkName) else null
        val notes = json.optStringSafe("notes").trim().ifBlank { "本次更新包含界面优化与问题修复。" }
        return CloudResult.Success(
            ReleaseUpdate(
                versionCode = versionCode,
                versionName = versionName,
                tagName = tag,
                apkUrl = proxyUrl ?: githubUrl,
                apkName = apkName,
                sha256 = sha256,
                sizeBytes = json.optLong("size", 0L),
                notes = notes.take(6000),
                htmlUrl = CloudUrls.releasePageUrl(tag),
                publishedAt = json.optStringSafe("builtAt"),
                mirrorUrl = if (proxyUrl != null) githubUrl else null
            )
        )
    }

    // ==================== 云端公告 ====================

    fun fetchAnnouncements(callback: (CloudResult<AnnouncementPayload>) -> Unit) {
        scope.launch {
            val result = try {
                fetchAnnouncementsBlocking()
            } catch (t: Throwable) {
                networkFailure(t)
            }
            mainHandler.post { callback(result) }
        }
    }

    private fun fetchAnnouncementsBlocking(): CloudResult<AnnouncementPayload> {
        var lastFailure: CloudResult.Failure? = null
        val sources = ArrayList<Pair<String?, String>>()
        for (proxyBase in CloudUrls.PROXY_BASES) {
            sources.add(proxyBase to CloudUrls.proxyAnnouncementsUrl(proxyBase))
        }
        sources.add(null to "${CloudUrls.ANNOUNCEMENTS_URL}?ts=${System.currentTimeMillis()}")
        for ((_, url) in sources) {
            val res = try {
                get(url, "application/json")
            } catch (t: Throwable) {
                lastFailure = networkFailure(t)
                continue
            }
            if (res.code !in 200..299) {
                lastFailure = httpFailure(res.code, res.body)
                continue
            }
            val items = try {
                parseAnnouncements(res.body)
            } catch (_: Throwable) {
                lastFailure = CloudResult.Failure("announcements.json 格式异常，请检查公告文件")
                continue
            }
            return CloudResult.Success(AnnouncementPayload(items, res.body))
        }
        return lastFailure ?: CloudResult.Failure("无法获取公告")
    }

    fun parseAnnouncements(raw: String): List<Announcement> {
        val array: JSONArray = if (raw.trimStart().startsWith("[")) {
            JSONArray(raw)
        } else {
            val root = JSONObject(raw)
            root.optJSONArray("announcements")
                ?: root.optJSONArray("items")
                ?: throw JSONException("Missing announcements/items array")
        }
        val today = LocalDate.now()
        val list = ArrayList<Announcement>()
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val title = o.optStringSafe("title").trim()
            val content = o.optStringSafe("content").trim()
            if (title.isEmpty() && content.isEmpty()) continue
            val expires = o.optStringSafe("expiresAt").trim()
            if (expires.length >= 10) {
                val expired = try {
                    LocalDate.parse(expires.substring(0, 10)).isBefore(today)
                } catch (_: Throwable) {
                    false
                }
                if (expired) continue
            }
            val id = o.optStringSafe("id").trim().ifEmpty {
                "${title.hashCode()}-${o.optStringSafe("publishedAt").take(10)}"
            }
            val link = CloudUrls.safeWebUrl(o.optStringSafe("link"))
            list.add(
                Announcement(
                    id = id,
                    title = title.ifEmpty { "公告" },
                    content = content,
                    level = o.optStringSafe("level", "info").lowercase(Locale.ROOT),
                    link = link,
                    linkLabel = o.optStringSafe("linkLabel").takeIf { it.isNotBlank() },
                    publishedAt = o.optStringSafe("publishedAt"),
                    expiresAt = expires,
                    pinned = o.optBoolean("pinned", false),
                    minVersionCode = o.optLong("minVersionCode", 0L),
                    maxVersionCode = o.optLong("maxVersionCode", 0L)
                )
            )
        }
        return list.sortedWith(
            compareByDescending<Announcement> { it.pinned }.thenByDescending { it.publishedAt }
        )
    }
}
