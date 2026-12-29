package com.gripsense.caller.extract

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Process
import android.service.notification.StatusBarNotification
import com.gripsense.caller.statemachine.CapsuleSession
import com.gripsense.caller.statemachine.HandSide
import com.gripsense.caller.util.BitmapCircleUtil
import com.gripsense.caller.util.ScreenMetricsUtil
import java.util.concurrent.ConcurrentHashMap

/**
 * 来电通知解析器（规格书 3.1、3.2、3.4、5.2）：
 *
 * 触发判定：
 * - CATEGORY_CALL 且具备来电特征（非纯“通话中”状态通知）；
 * - 含 fullScreenIntent 且含接听/挂断特征；
 * - 明确匹配到“接听”Action 的 VoIP/电话通知；
 * - 区分来电响铃（RINGING）与通话进行常驻通知（ONGOING，无接听按钮且有挂断/结束按钮且文案提示通话中）。
 *
 * 信息提取：
 * - EXTRA_TITLE（联系人姓名或陌生号码）+ EXTRA_TEXT（归属地/骚扰标记/邀请文案）；
 * - LargeIcon 微缩圆头像（18dp）+ 来源应用 12dp 小图标；
 * - UserHandle 与主空间比较识别双开/分身应用（[分身] 角标）；
 * - 接听/挂断 Action 的 PendingIntent 独立捕获并绑定到会话。
 */
class CallNotificationParser(private val context: Context) {

    @Suppress("DEPRECATION")
    private fun callStyleExtraIntent(n: Notification, key: String): PendingIntent? {
        if (Build.VERSION.SDK_INT < 31) return null
        val extras = n.extras ?: return null
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                extras.getParcelable(key, PendingIntent::class.java)
            } else {
                extras.getParcelable(key) as? PendingIntent
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun isCallStyleNotification(n: Notification): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        val tpl = n.extras?.getString(Notification.EXTRA_TEMPLATE) ?: return false
        return tpl.contains("CallStyle", ignoreCase = true)
    }

    private fun isOngoingText(n: Notification): Boolean {
        val title = extractExtraText(n, Notification.EXTRA_TITLE)
        val text = extractExtraText(n, Notification.EXTRA_TEXT)
        val hint = "$title $text"
        return hint.contains("通话中") || hint.contains("正在通话") ||
            hint.contains("通话时长") || hint.contains("on a call", ignoreCase = true)
    }

    fun isOngoingIndicators(n: Notification): Boolean {
        if (isOngoingText(n)) return true
        if (n.extras?.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false) == true) return true
        if (Build.VERSION.SDK_INT >= 31 &&
            callStyleExtraIntent(n, Notification.EXTRA_HANG_UP_INTENT) != null &&
            callStyleExtraIntent(n, Notification.EXTRA_ANSWER_INTENT) == null
        ) return true
        if (resolveSpeakerAction(n) != null || findMuteAction(n) != null) return true
        return false
    }

    private fun isDialingOrOutgoingText(hint: String): Boolean {
        return hint.contains("正在拨打") || hint.contains("呼叫中") ||
            hint.contains("dialing", ignoreCase = true) ||
            hint.contains("calling", ignoreCase = true)
    }

    private fun isSpeakerOrMuteAction(action: Notification.Action): Boolean {
        return actionTitleMatches(action.title, SPEAKER_KEYWORDS) ||
            actionTitleMatches(action.title, MUTE_KEYWORDS)
    }

    /**
     * 无文字纯图标 Action 的位置兜底：
     * - 不再因 FLAG_ONGOING_EVENT 拒绝（真实来电横幅普遍带该标志），改为以非“通话中”特征兜底；
     * - 遇到通话中特征（chronometer/HANG_UP_INTENT/免提/静音按钮）一律拒绝，绝不把 [免提, 静音, 挂断] 误判为来电响铃；
     * - API 31+ CallStyle 按钮顺序为 [拒接, 接听]，不假设 index 0 为接听。
     */
    private fun fallbackCarrierAcceptAction(n: Notification, pkg: String): Notification.Action? {
        val actions = n.actions ?: return null
        if (actions.size < 2) return null
        if (isOngoingIndicators(n)) return null
        if (Build.VERSION.SDK_INT >= 31 && callStyleExtraIntent(n, Notification.EXTRA_HANG_UP_INTENT) != null) return null
        if (resolveSpeakerAction(n) != null || findMuteAction(n) != null) return null
        val hint = "${extractExtraText(n, Notification.EXTRA_TITLE)} ${extractExtraText(n, Notification.EXTRA_TEXT)}"
        val titles = actions.mapNotNull { it.title?.toString() }
        if (CallActionClassifier.shouldSuppressFallbackAccept(
                actionTitles = titles,
                hintText = hint,
                hasExplicitAccept = hasExplicitAcceptAction(n),
                isOngoingEvent = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0,
                hasFullScreenIntent = n.fullScreenIntent != null
            )
        ) {
            return null
        }
        if (!isCarrierPackage(pkg) && n.category != Notification.CATEGORY_CALL && n.fullScreenIntent == null) return null
        return if (isCallStyleNotification(n)) {
            actions.lastOrNull { it.actionIntent != null }
        } else {
            actions.firstOrNull { it.actionIntent != null }
        }
    }

    private fun fallbackCarrierDeclineAction(n: Notification, pkg: String, resolvedAccept: Notification.Action?): Notification.Action? {
        val actions = n.actions ?: return null
        if (!isCarrierPackage(pkg) && n.category != Notification.CATEGORY_CALL && n.fullScreenIntent == null) return null
        val candidates = actions.filter {
            it.actionIntent != null && it != resolvedAccept && !isSpeakerOrMuteAction(it)
        }
        if (candidates.isEmpty()) return null
        if (actions.size == 1) {
            val ongoingCall = isOngoingIndicators(n) ||
                (n.category == Notification.CATEGORY_CALL && (n.flags and Notification.FLAG_ONGOING_EVENT) != 0)
            return if (ongoingCall) candidates.firstOrNull() else null
        }
        return if (isCallStyleNotification(n)) {
            candidates.firstOrNull()
        } else {
            candidates.lastOrNull()
        }
    }

    fun resolveAcceptIntent(n: Notification, pkg: String): PendingIntent? {
        if (Build.VERSION.SDK_INT >= 31) {
            callStyleExtraIntent(n, Notification.EXTRA_ANSWER_INTENT)?.let { return it }
        }
        return (findAcceptAction(n) ?: fallbackCarrierAcceptAction(n, pkg))?.actionIntent
    }

    fun resolveDeclineIntent(n: Notification, pkg: String, resolvedAcceptAction: Notification.Action? = null): PendingIntent? {
        if (Build.VERSION.SDK_INT >= 31) {
            callStyleExtraIntent(n, Notification.EXTRA_DECLINE_INTENT)?.let { return it }
            callStyleExtraIntent(n, Notification.EXTRA_HANG_UP_INTENT)?.let { return it }
        }
        return (findDeclineAction(n) ?: fallbackCarrierDeclineAction(n, pkg, resolvedAcceptAction))?.actionIntent
    }

    /**
     * 通话中三键面板专用的挂断 PendingIntent：
     * 优先 EXTRA_HANG_UP_INTENT，其次明确「挂断/结束通话/hang up」文字按钮；
     * 只有在已判定为通话中通知时才退回 EXTRA_DECLINE_INTENT，绝不按位置猜「静音/免提」按钮当挂断。
     * 返回 null 时调用方应保留原有可用的挂断 PI。
     */
    fun resolveHangUpIntent(n: Notification, pkg: String): PendingIntent? {
        if (Build.VERSION.SDK_INT >= 31) {
            callStyleExtraIntent(n, Notification.EXTRA_HANG_UP_INTENT)?.let { return it }
        }
        findHangUpAction(n)?.actionIntent?.let { return it }
        if (isOngoingInCallOnly(n, pkg) ||
            (n.category == Notification.CATEGORY_CALL && n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        ) {
            if (Build.VERSION.SDK_INT >= 31) {
                callStyleExtraIntent(n, Notification.EXTRA_DECLINE_INTENT)?.let { return it }
            }
            findDeclineAction(n)?.actionIntent?.let { return it }
        }
        return null
    }

    fun hasExplicitAcceptAction(n: Notification): Boolean {
        if (Build.VERSION.SDK_INT >= 31) {
            if (callStyleExtraIntent(n, Notification.EXTRA_ANSWER_INTENT) != null) return true
        }
        return findAcceptAction(n) != null
    }

    fun findHangUpAction(n: Notification): Notification.Action? {
        return n.actions?.firstOrNull { CallActionClassifier.hasHangUpKeyword(it.title) }
    }

    fun resolveSpeakerAction(n: Notification): Notification.Action? {
        return n.actions?.firstOrNull { it.actionIntent != null && actionTitleMatches(it.title, SPEAKER_KEYWORDS) }
    }

    fun findMuteAction(n: Notification): Notification.Action? {
        return n.actions?.firstOrNull { it.actionIntent != null && actionTitleMatches(it.title, MUTE_KEYWORDS) }
    }

    fun resolveSpeakerIntent(n: Notification): Pair<PendingIntent?, Boolean?> {
        val action = resolveSpeakerAction(n) ?: return Pair(null, null)
        val t = action.title?.toString()?.trim()?.lowercase().orEmpty()
        // 仅在按钮文字明确表达当前开关态时才推断布尔值；华为/小米/OPPO 等静态「免提」「扬声器」按钮一律返回 null，
        // 避免通知每秒刷新通话计时时把用户刚点亮的免提绿灯冲回 false。
        val isOn: Boolean? = when {
            t.contains("关闭免提") || t.contains("关闭扬声器") || t.contains("切回听筒") ||
                t.contains("已开免提") || t.contains("speaker off") || t.contains("turn off speaker") -> true
            t.contains("开启免提") || t.contains("打开免提") || t.contains("开启扬声器") ||
                t.contains("speaker on") || t.contains("turn on speaker") -> false
            else -> null
        }
        return Pair(action.actionIntent, isOn)
    }

    fun resolveMuteIntent(n: Notification): Pair<PendingIntent?, Boolean?> {
        val action = findMuteAction(n) ?: return Pair(null, null)
        val t = action.title?.toString()?.trim()?.lowercase().orEmpty()
        val isOn: Boolean? = when {
            t.contains("取消静音") || t.contains("解除静音") || t.contains("已静音") ||
                t.contains("unmute") -> true
            t.contains("开启静音") || t.contains("打开静音") -> false
            else -> null
        }
        return Pair(action.actionIntent, isOn)
    }

    companion object {
        private val VOIP_PACKAGE_LABELS = mapOf(
            "com.tencent.mm" to "微信",
            "com.tencent.wework" to "企微",
            "com.dingtalk" to "钉钉",
            "com.alibaba.android.rimet" to "钉钉",
            "com.ss.android.lark" to "飞书",
            "com.huawei.meetime" to "畅连",
            "org.telegram.messenger" to "TG"
        )

        private val KNOWN_CALL_PACKAGES = setOf(
            "com.android.incallui", "com.android.phone", "com.android.dialer",
            "com.google.android.dialer", "com.huawei.incallui", "com.hihonor.incallui",
            "com.huawei.meetime", "com.tencent.mm", "com.tencent.wework",
            "com.dingtalk", "com.alibaba.android.rimet", "com.ss.android.lark",
            "org.telegram.messenger"
        )

        private val DECLINE_KEYWORDS = listOf(
            "挂断", "挂机", "拒接", "拒绝", "结束通话", "结束", "decline", "reject",
            "hang up", "hangup", "end call", "end_call"
        )
        private val ACCEPT_KEYWORDS = listOf("接听", "接受", "应答", "accept", "answer")
        private val SPEAKER_KEYWORDS = listOf("免提", "扬声器", "扩音", "speaker", "speakerphone")
        private val MUTE_KEYWORDS = listOf("静音", "取消静音", "麦克风", "闭麦", "mute", "unmute")
        private val MISSED_CALL_KEYWORDS = listOf("未接", "missed call", "语音信箱", "voicemail", "回拨", "call back")
    }

    private val iconCache = android.util.LruCache<String, Bitmap>(32)
    private val missingIconPackages = ConcurrentHashMap.newKeySet<String>()
    private val phoneRegex = Regex("""(\+?\d[\d\s\-]{5,20}\d)""")

    fun isCarrierPackage(pkg: String): Boolean {
        return pkg.contains("incallui", ignoreCase = true) ||
            pkg.contains("callui", ignoreCase = true) ||
            pkg.contains("telecom", ignoreCase = true) ||
            pkg.contains("dialer", ignoreCase = true) ||
            pkg == "com.android.phone" ||
            pkg == "com.android.telecom" ||
            pkg == "com.android.contacts" // 部分国产 ROM 拨号通知挂在联系人/电话包下
    }

    fun isVoipPackage(pkg: String): Boolean {
        return VOIP_PACKAGE_LABELS.containsKey(pkg)
    }

    private fun extractExtraText(n: Notification, key: String): String {
        return n.extras?.getCharSequence(key)?.toString()?.trim().orEmpty()
    }

    private fun isMissedOrVoicemailNotification(n: Notification): Boolean {
        if (n.category == Notification.CATEGORY_MISSED_CALL) return true
        val title = extractExtraText(n, Notification.EXTRA_TITLE)
        val text = extractExtraText(n, Notification.EXTRA_TEXT)
        val combined = "$title $text"
        return MISSED_CALL_KEYWORDS.any { combined.contains(it, ignoreCase = true) }
    }

    /**
     * 判断是否为响铃中的来电通知。
     */
    fun isIncomingRingingNotification(sbn: StatusBarNotification): Boolean {
        val isTestCall = com.gripsense.caller.debug.CallSimulator.isTestCallNotification(sbn.notification)
        if (sbn.packageName == context.packageName && !isTestCall) return false
        val n = sbn.notification ?: return false
        if (isMissedOrVoicemailNotification(n)) return false
        if (isOngoingInCallOnly(n, sbn.packageName)) return false

        val categoryCall = n.category == Notification.CATEGORY_CALL
        val fsi = n.fullScreenIntent != null
        val knownPkg = KNOWN_CALL_PACKAGES.contains(sbn.packageName) || isCarrierPackage(sbn.packageName) || isTestCall

        val accept = resolveAcceptIntent(n, sbn.packageName)
        if (accept != null && (categoryCall || fsi || knownPkg)) return true

        val title = extractExtraText(n, Notification.EXTRA_TITLE)
        val text = extractExtraText(n, Notification.EXTRA_TEXT)
        val hint = "$title $text"
        if (isDialingOrOutgoingText(hint)) return false

        val decline = resolveDeclineIntent(n, sbn.packageName) != null

        if (categoryCall && (knownPkg || isCarrierPackage(sbn.packageName))) return true
        if (fsi && (decline || knownPkg)) return true
        if (knownPkg && decline && sbn.isOngoing) return true
        return false
    }

    /**
     * 通话进行中的常驻通知（如微信通话接通后带免提/挂断按钮，或运营商通话中横幅）。
     */
    fun isOngoingInCallOnly(n: Notification, pkg: String): Boolean {
        val accept = resolveAcceptIntent(n, pkg)
        if (accept != null) return false
        val decline = resolveDeclineIntent(n, pkg) != null
        val title = extractExtraText(n, Notification.EXTRA_TITLE)
        val text = extractExtraText(n, Notification.EXTRA_TEXT)
        val hint = "$title $text"
        val ongoingIndicators = isOngoingIndicators(n)
        return (n.category == Notification.CATEGORY_CALL && n.flags and Notification.FLAG_ONGOING_EVENT != 0 &&
            decline && !hint.contains("邀请") && !hint.contains("来电")) ||
            ((isVoipPackage(pkg) || isCarrierPackage(pkg) || n.category == Notification.CATEGORY_CALL) &&
                decline && ongoingIndicators && !hint.contains("邀请") && !hint.contains("来电"))
    }

    fun isStrictInCallNotification(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification ?: return false
        if (n.category != Notification.CATEGORY_CALL ||
            n.flags and Notification.FLAG_ONGOING_EVENT == 0
        ) return false
        if (isIncomingRingingNotification(sbn)) return false
        if (resolveAcceptIntent(n, sbn.packageName) != null) return false
        return resolveDeclineIntent(n, sbn.packageName) != null
    }

    fun isInCallLike(sbn: StatusBarNotification): Boolean =
        isStrictInCallNotification(sbn) ||
            (sbn.notification?.let { isOngoingInCallOnly(it, sbn.packageName) } == true)

    fun parseIncomingSession(sbn: StatusBarNotification, defaultSide: HandSide): CapsuleSession? {
        if (!isIncomingRingingNotification(sbn)) return null
        val n = sbn.notification ?: return null
        val pkg = sbn.packageName

        val rawTitle = extractExtraText(n, Notification.EXTRA_TITLE)
        val rawText = extractExtraText(n, Notification.EXTRA_TEXT).ifEmpty {
            extractExtraText(n, Notification.EXTRA_BIG_TEXT)
        }

        if (rawTitle.isBlank() && rawText.isBlank()) return null

        val titleLooksLikeNumber = containsLongDigits(rawTitle)
        val combinedText = "$rawTitle $rawText"
        val isVideo = combinedText.contains("视频") || combinedText.contains("video", ignoreCase = true)

        val clone = detectClone(sbn)
        val srcLabel = friendlySourceLabel(pkg)
        val srcIcon = loadSourceAppIcon(pkg)
        val avatar = loadLargeIconCircle(n)

        val digits = extractDigits(rawTitle).ifEmpty { extractDigits(rawText) }
        val title: String
        val subtitle: String
        val titleSp: Float

        if (titleLooksLikeNumber && rawTitle.isNotBlank()) {
            // 陌生来电：微缩分段号（如 138····8848）
            title = formatMicroNumber(rawTitle, digits)
            titleSp = 10.5f
            subtitle = buildStrangerSubtitle(rawText, srcLabel, isVideo)
        } else {
            // 已存联系人或昵称
            title = rawTitle.ifBlank { rawText.take(10) }
            titleSp = 12f
            subtitle = when {
                isVideo -> "$srcLabel 视频来电"
                digits.length >= 7 && !isVoipPackage(pkg) -> "尾号${digits.takeLast(4)}"
                rawText.isNotBlank() && rawText.length <= 6 && !rawText.contains("邀请") -> rawText
                else -> if (isVoipPackage(pkg)) "$srcLabel 语音来电" else if (digits.length >= 4) "尾号${digits.takeLast(4)}" else "手机来电"
            }
        }

        val acceptAction = findAcceptAction(n) ?: fallbackCarrierAcceptAction(n, pkg)
        val acceptPi = resolveAcceptIntent(n, pkg)
        val declinePi = resolveDeclineIntent(n, pkg, acceptAction)
        val carrier = isCarrierPackage(pkg)

        return CapsuleSession(
            sessionId = "call_${sbn.key}",
            notificationKey = sbn.key,
            packageName = pkg,
            sourceLabel = srcLabel,
            sourceAppIcon = srcIcon,
            title = title,
            subtitle = subtitle,
            titleSp = titleSp,
            isVideo = isVideo,
            isClone = clone,
            isSecondaryInCall = false,
            isSimulated = false,
            avatarBitmap = avatar,
            avatarLabel = if (titleLooksLikeNumber || title.isBlank()) "" else title.take(1),
            avatarColor = colorForName(title),
            side = defaultSide,
            timestampMs = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis(),
            acceptActionIntent = acceptPi,
            declineActionIntent = declinePi,
            contentIntent = n.contentIntent,
            isCarrierCall = carrier
        )
    }

    private fun buildStrangerSubtitle(rawText: String, srcLabel: String, isVideo: Boolean): String {
        if (isVoipPackage(srcLabelToPackageFallback(srcLabel)) && isVideo) return "$srcLabel 视频来电"
        if (rawText.isBlank()) return srcLabel
        // 去除与标题重复的数字部分，保留归属地/标记
        val cleaned = phoneRegex.replace(rawText, "").replace(" ", "").trim()
        return when {
            cleaned.length in 2..6 -> cleaned
            cleaned.isBlank() -> if (isVideo) "$srcLabel 视频来电" else srcLabel
            else -> cleaned.take(6)
        }
    }

    private fun srcLabelToPackageFallback(label: String): String {
        return VOIP_PACKAGE_LABELS.entries.firstOrNull { it.value == label }?.key ?: ""
    }

    private fun containsLongDigits(text: String): Boolean {
        return text.count { it.isDigit() } >= 7
    }

    private fun extractDigits(text: String): String {
        val m = phoneRegex.find(text) ?: return ""
        return m.groupValues[1].filter { it.isDigit() }
    }

    private fun formatMicroNumber(raw: String, digits: String): String {
        if (digits.length == 11 && digits.startsWith("1")) {
            return "${digits.substring(0, 3)}····${digits.substring(7)}"
        }
        if (digits.length >= 9) {
            return "${digits.take(3)}···${digits.takeLast(4)}"
        }
        return raw.replace(" ", "").take(13)
    }

    fun friendlySourceLabel(pkg: String): String {
        if (isCarrierPackage(pkg)) return "手机"
        VOIP_PACKAGE_LABELS[pkg]?.let { return it }
        return try {
            val pm = context.packageManager
            val label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            label.take(4)
        } catch (_: Throwable) {
            "来电"
        }
    }

    fun loadSourceAppIcon(pkg: String): Bitmap? {
        if (pkg.isBlank()) return null
        iconCache.get(pkg)?.let { return it }
        if (missingIconPackages.contains(pkg)) return null
        return try {
            val d = context.packageManager.getApplicationIcon(pkg)
            val bmp = BitmapCircleUtil.drawableToBitmap(d, ScreenMetricsUtil.dp(context, 12f))
            iconCache.put(pkg, bmp)
            bmp
        } catch (_: Throwable) {
            missingIconPackages.add(pkg)
            null
        }
    }

    private fun loadLargeIconCircle(n: Notification): Bitmap? {
        return try {
            val icon = n.getLargeIcon() ?: return null
            val drawable = icon.loadDrawable(context) ?: return null
            BitmapCircleUtil.iconToCircle(
                drawable,
                ScreenMetricsUtil.dp(context, 18f),
                Color.argb(90, 255, 255, 255)
            )
        } catch (_: Throwable) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun detectClone(sbn: StatusBarNotification): Boolean {
        return try {
            val uid = sbn.userId
            if (uid == -1) return false // UserHandle.USER_ALL
            val user = sbn.user
            val myUser = Process.myUserHandle()
            if (user != null) {
                if (user == myUser) return false
                return true
            }
            // 部分华为分身 userId=999 与主用户对象不一致
            uid != 0 && uid != 10
        } catch (_: Throwable) {
            false
        }
    }

    private fun colorForName(title: String): Int {
        val palette = intArrayOf(
            Color.rgb(38, 132, 216), Color.rgb(22, 163, 74), Color.rgb(124, 92, 210),
            Color.rgb(219, 112, 42), Color.rgb(196, 64, 110), Color.rgb(22, 150, 160)
        )
        val idx = (title.hashCode() and 0x7FFFFFFF) % palette.size
        return palette[idx]
    }

    private fun actionTitleMatches(title: CharSequence?, keywords: List<String>): Boolean {
        if (keywords == ACCEPT_KEYWORDS) return CallActionClassifier.hasAcceptKeyword(title)
        val t = title?.toString()?.trim()?.lowercase() ?: return false
        if (t.isEmpty()) return false
        return keywords.any { t.contains(it.lowercase()) }
    }

    fun findAcceptAction(n: Notification): Notification.Action? {
        return n.actions?.firstOrNull { actionTitleMatches(it.title, ACCEPT_KEYWORDS) }
    }

    fun findDeclineAction(n: Notification): Notification.Action? {
        return n.actions?.firstOrNull { actionTitleMatches(it.title, DECLINE_KEYWORDS) }
    }

    private fun findActionIntents(n: Notification): Pair<PendingIntent?, PendingIntent?> {
        val accept = findAcceptAction(n)?.actionIntent
        val decline = findDeclineAction(n)?.actionIntent
        return Pair(accept, decline)
    }
}
