package com.gripsense.caller.extract

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import com.gripsense.caller.statemachine.CapsuleSession
import java.util.concurrent.ConcurrentHashMap

/**
 * 联系人/号码补全器：
 * - 缓存 CallScreeningService 捕获的运营商来电真实号码（解决部分 ROM 通知栏隐藏完整号码问题）；
 * - READ_CONTACTS 权限下异步后台查询 PhoneLookup 补全联系人姓名（不阻塞主线程），结果短缓存 120s。
 */
object ContactEnricher {

    private data class CachedName(val name: String?, val timestampMs: Long)

    private val nameCache = ConcurrentHashMap<String, CachedName>()
    private val screeningNumbers = ArrayList<Pair<String, Long>>()

    fun recordScreeningNumber(number: String) {
        val clean = number.filter { it.isDigit() || it == '+' }
        if (clean.length < 5) return
        synchronized(screeningNumbers) {
            val now = System.currentTimeMillis()
            screeningNumbers.removeAll { now - it.second > 30_000L }
            screeningNumbers.add(Pair(clean, now))
            if (screeningNumbers.size > 8) screeningNumbers.removeAt(0)
        }
    }

    private fun recentScreeningNumber(): String? = synchronized(screeningNumbers) {
        val now = System.currentTimeMillis()
        screeningNumbers.lastOrNull { now - it.second <= 30_000L }?.first
    }

    /**
     * 尝试用 CallScreening 捕获号码或通讯录联系人补全当前会话（返回 null 表示无需变更）。
     */
    fun enrich(session: CapsuleSession, onResult: (CapsuleSession) -> Unit): CapsuleSession? {
        if (session.isSimulated || session.isSecondaryInCall) return null

        val context = try {
            com.gripsense.caller.App.instance.applicationContext
        } catch (_: Throwable) {
            return null
        }

        val currentDigits = session.title.filter { it.isDigit() }
        val isMaskedNumber = session.title.contains("····") || session.title.contains("****") || session.title.contains("···")
        val looksLikeMaskedOrUnknown = session.title.isBlank() ||
            session.title.contains("未知") ||
            session.title.contains("隐私") ||
            session.title.contains("私人号码") ||
            session.title.equals("unknown", ignoreCase = true) ||
            session.title.equals("private", ignoreCase = true) ||
            isMaskedNumber

        var working = session
        val scrNum = if (session.isCarrierCall) recentScreeningNumber() else null
        val scrMatchesMasked = if (!scrNum.isNullOrEmpty() && isMaskedNumber) {
            val tail4 = currentDigits.takeLast(4)
            tail4.length < 4 || scrNum.endsWith(tail4)
        } else {
            true
        }
        val usableScrNum = if (session.isCarrierCall && !scrNum.isNullOrEmpty() && scrMatchesMasked) scrNum else null

        if (looksLikeMaskedOrUnknown && !isMaskedNumber && session.isCarrierCall && !usableScrNum.isNullOrEmpty()) {
            val formatted = if (usableScrNum.length == 11) {
                "${usableScrNum.substring(0, 3)}····${usableScrNum.substring(7)}"
            } else usableScrNum
            working = working.copy(
                title = formatted,
                titleSp = 10.5f,
                avatarLabel = "",
                subtitle = "手机来电"
            )
        }

        // 查询通讯录（单线程后台执行器）
        val hasContactsPermission = ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED

        // 优先用 CallScreening 捕获的完整号码（仅限运营商来电），避免被脱敏后的 "138····8848"（仅 7 位）污染查询
        val lookupNumber = when {
            !usableScrNum.isNullOrEmpty() && (isMaskedNumber || looksLikeMaskedOrUnknown || currentDigits.length < 10) -> usableScrNum
            currentDigits.length >= 7 && !isMaskedNumber -> currentDigits
            else -> usableScrNum.orEmpty()
        }

        val shouldLookupContact = hasContactsPermission && lookupNumber.isNotEmpty() &&
            (isMaskedNumber || looksLikeMaskedOrUnknown || currentDigits.length >= 7)

        if (shouldLookupContact) {
            nameCache[lookupNumber]?.let { cached ->
                if (System.currentTimeMillis() - cached.timestampMs < 120_000L) {
                    val merged = applyContactName(working, cached.name)
                    if (merged != null) {
                        return merged
                    }
                    return if (working != session) working else null
                }
            }

            val appContext = context.applicationContext
            val finalWorking = working
            lookupExecutor.execute {
                val foundName = queryContactName(appContext, lookupNumber)
                nameCache[lookupNumber] = CachedName(foundName, System.currentTimeMillis())
                if (!foundName.isNullOrBlank()) {
                    val merged = applyContactName(finalWorking, foundName)
                    if (merged != null) {
                        onResult(merged)
                    }
                }
            }
        }

        return if (working != session) working else null
    }

    private val lookupExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "grip-contact-lookup").apply { isDaemon = true }
    }

    private fun applyContactName(session: CapsuleSession, name: String?): CapsuleSession? {
        if (name.isNullOrBlank()) return null
        val isCurrentlyNumber = session.title.count { it.isDigit() } >= 7 ||
            session.title.contains("····") ||
            session.avatarLabel.isEmpty()
        if (!isCurrentlyNumber) return null
        return session.copy(
            title = name,
            titleSp = 12f,
            avatarLabel = name.take(1)
        )
    }

    private fun queryContactName(context: Context, number: String): String? {
        return try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(number)
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)
                } else null
            }
        } catch (_: Throwable) {
            null
        }
    }
}
