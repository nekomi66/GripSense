package com.gripsense.caller.cloud

import android.os.Handler
import android.os.Looper
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * 只依赖 GitHub 的云端能力：
 * - 更新：读取仓库 GitHub Releases（tag 形如 v2.19.0，资产 GripSense-*.apk + update.json）；
 * - 公告：读取仓库 main 分支的 announcements.json。
 *
 * 不保存、不需要也不接受任何 GitHub Token；仓库公开后 App 以匿名方式访问。
 */
object CloudCenter {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private const val USER_AGENT = "GripSense-Android"

    private data class HttpResult(val code: Int, val body: String)

    private fun get(url: String, accept: String = "application/vnd.github+json"): HttpResult {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 15_000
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
        404 -> "找不到仓库内容（HTTP 404）：仓库可能尚未公开，或公告文件不存在"
        403 -> "GitHub 拒绝了本次请求（HTTP 403），可能触发了匿名调用频率限制，请稍后再试"
        429 -> "GitHub 请求过于频繁（HTTP 429），请稍后再试"
        else -> {
            val rate = try {
                JSONObject(body).optString("message").take(80)
            } catch (_: Throwable) {
                ""
            }
            if (rate.isNotBlank()) "GitHub 返回 HTTP $code：$rate" else "GitHub 返回 HTTP $code"
        }
    }

    private fun httpFailure(code: Int, body: String): CloudResult.Failure =
        CloudResult.Failure(describeHttpFailure(code, body))

    private fun networkFailure(t: Throwable): CloudResult.Failure =
        CloudResult.Failure("无法连接 GitHub：${t.message ?: "网络不可用"}（请检查网络与代理）")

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
        val res = get(CloudUrls.RELEASES_URL)
        if (res.code !in 200..299) return httpFailure(res.code, res.body)
        val array = try {
            JSONArray(res.body)
        } catch (_: Throwable) {
            return CloudResult.Failure("GitHub 返回的 Release 数据格式异常")
        }

        data class Candidate(val semver: SemVer, val release: JSONObject, val assets: JSONArray)
        val candidates = ArrayList<Candidate>()
        for (i in 0 until array.length()) {
            val release = array.optJSONObject(i) ?: continue
            if (release.optBoolean("draft", false)) continue
            if (release.optBoolean("prerelease", false)) continue
            val semver = SemVer.parse(release.optString("tag_name")) ?: continue
            val assets = release.optJSONArray("assets") ?: JSONArray()
            candidates.add(Candidate(semver, release, assets))
        }
        candidates.sortWith(
            compareByDescending<Candidate> { it.semver }.thenByDescending { it.release.optString("published_at") }
        )

        val currentSemver = SemVer.parse(currentVersionName) ?: SemVer(0, 0, 0)
        for (candidate in candidates) {
            val apkAssets = ArrayList<JSONObject>()
            var metaAssetUrl: String? = null
            for (j in 0 until candidate.assets.length()) {
                val asset = candidate.assets.optJSONObject(j) ?: continue
                val name = asset.optString("name")
                val url = asset.optString("browser_download_url")
                if (name.endsWith(".apk", ignoreCase = true)) apkAssets.add(asset)
                if (name == "update.json" && CloudUrls.isTrustedAsset(url)) metaAssetUrl = url
            }
            if (apkAssets.isEmpty()) continue

            var meta: JSONObject? = null
            if (metaAssetUrl != null) {
                val metaRes = get(metaAssetUrl, "application/octet-stream")
                if (metaRes.code in 200..299) {
                    meta = try {
                        JSONObject(metaRes.body)
                    } catch (_: Throwable) {
                        null
                    }
                }
            }

            val metaVersionCode = meta?.optLong("versionCode", 0L) ?: 0L
            if (meta != null && metaVersionCode > 0L) {
                if (metaVersionCode <= currentVersionCode) {
                    // 已安装版本不低于 Release 声明的版本，继续看更旧的 Release 没有意义。
                    return CloudResult.Success(null)
                }
            } else {
                if (candidate.semver <= currentSemver) continue
            }

            val wantApkName = meta?.optString("apk")?.takeIf { it.isNotBlank() }
            var apkAsset = if (wantApkName != null) {
                apkAssets.firstOrNull { it.optString("name") == wantApkName }
            } else {
                apkAssets.firstOrNull()
            }
            if (apkAsset == null) apkAsset = apkAssets.firstOrNull() ?: continue
            val apkUrl = apkAsset.optString("browser_download_url")
            if (!CloudUrls.isTrustedDownload(apkUrl)) continue

            val releaseNotes = meta?.optString("notes")?.takeIf { it.isNotBlank() }
                ?: candidate.release.optString("body")
            return CloudResult.Success(
                ReleaseUpdate(
                    versionCode = metaVersionCode,
                    versionName = meta?.optString("versionName")?.takeIf { it.isNotBlank() }
                        ?: candidate.semver.toString(),
                    tagName = candidate.release.optString("tag_name"),
                    apkUrl = apkUrl,
                    apkName = apkAsset.optString("name"),
                    sha256 = meta?.optString("sha256")?.takeIf { it.isNotBlank() },
                    sizeBytes = meta?.optLong("size", 0L) ?: apkAsset.optLong("size", 0L),
                    notes = releaseNotes.take(6000),
                    htmlUrl = CloudUrls.safeWebUrl(candidate.release.optString("html_url")) ?: "",
                    publishedAt = candidate.release.optString("published_at")
                )
            )
        }
        return CloudResult.Success(null)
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
        val url = "${CloudUrls.ANNOUNCEMENTS_URL}?ts=${System.currentTimeMillis()}"
        val res = get(url, "application/json")
        if (res.code !in 200..299) return httpFailure(res.code, res.body)
        val items = try {
            parseAnnouncements(res.body)
        } catch (_: Throwable) {
            return CloudResult.Failure("announcements.json 格式异常，请检查公告文件")
        }
        return CloudResult.Success(AnnouncementPayload(items, res.body))
    }

    fun parseAnnouncements(raw: String): List<Announcement> {
        val array: JSONArray = if (raw.trimStart().startsWith("[")) {
            JSONArray(raw)
        } else {
            val root = JSONObject(raw)
            root.optJSONArray("announcements") ?: root.optJSONArray("items") ?: JSONArray()
        }
        val today = LocalDate.now()
        val list = ArrayList<Announcement>()
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val title = o.optString("title").trim()
            val content = o.optString("content").trim()
            if (title.isEmpty() && content.isEmpty()) continue
            val expires = o.optString("expiresAt").trim()
            if (expires.length >= 10) {
                val expired = try {
                    LocalDate.parse(expires.substring(0, 10)).isBefore(today)
                } catch (_: Throwable) {
                    false
                }
                if (expired) continue
            }
            val id = o.optString("id").trim().ifEmpty {
                "${title.hashCode()}-${o.optString("publishedAt").take(10)}"
            }
            val link = CloudUrls.safeWebUrl(o.optString("link"))
            list.add(
                Announcement(
                    id = id,
                    title = title.ifEmpty { "公告" },
                    content = content,
                    level = o.optString("level", "info").lowercase(),
                    link = link,
                    linkLabel = o.optString("linkLabel").takeIf { it.isNotBlank() },
                    publishedAt = o.optString("publishedAt"),
                    expiresAt = expires,
                    pinned = o.optBoolean("pinned", false)
                )
            )
        }
        return list.sortedWith(
            compareByDescending<Announcement> { it.pinned }.thenByDescending { it.publishedAt }
        )
    }
}
