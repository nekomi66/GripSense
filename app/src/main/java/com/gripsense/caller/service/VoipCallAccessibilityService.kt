package com.gripsense.caller.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.gripsense.caller.App

/**
 * 微信 / VoIP 通话无障碍辅助接听与挂断服务（实验功能，默认关闭，用户主动开启才生效）。
 *
 * 隐私与功耗原则：
 * - 平时完全静默，不读取任何屏幕内容；
 * - 仅在用户主动点击侧边胶囊「接听」或「挂断」后的 4.5 秒窗口期内，查找目标通话应用屏幕上的接听/挂断按钮并代点一次；
 * - 点击成功或超时后立即撤防，绝不常驻扫描或上传任何数据。
 */
class VoipCallAccessibilityService : AccessibilityService() {

    private data class PendingAction(
        val targetPackage: String,
        val isAnswer: Boolean,
        val expiresAtElapsedMs: Long,
        val onPerformed: (Boolean) -> Unit
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private var scanRunnable: Runnable? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        Log.i(App.TAG, "VoipCallAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val req = pendingAction ?: return
        if (SystemClock.elapsedRealtime() > req.expiresAtElapsedMs) {
            finishPending(req, success = false)
            return
        }
        val pkg = event?.packageName?.toString().orEmpty()
        if (req.targetPackage.isNotBlank() && pkg.isNotBlank() && pkg != req.targetPackage) {
            // 仍扫描 interactive windows（部分来电弹窗以独立窗口显示），但不盲目跳过
        }
        tryPerformPendingAction(req)
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        cancelScanLoop()
        super.onDestroy()
    }

    private fun startScanLoop() {
        cancelScanLoop()
        val r = object : Runnable {
            override fun run() {
                val req = pendingAction ?: return
                if (SystemClock.elapsedRealtime() > req.expiresAtElapsedMs) {
                    finishPending(req, success = false)
                    return
                }
                if (tryPerformPendingAction(req)) return
                mainHandler.postDelayed(this, 180L)
            }
        }
        scanRunnable = r
        mainHandler.postDelayed(r, 150L)
    }

    private fun cancelScanLoop() {
        scanRunnable?.let { mainHandler.removeCallbacks(it) }
        scanRunnable = null
    }

    private fun tryPerformPendingAction(req: PendingAction): Boolean {
        val primaryRoots = ArrayList<AccessibilityNodeInfo>()
        val secondaryRoots = ArrayList<AccessibilityNodeInfo>()
        try {
            val winList = windows
            if (winList != null) {
                for (w in winList) {
                    val root = try { w.root } catch (_: Throwable) { null } ?: continue
                    val rootPkg = root.packageName?.toString().orEmpty()
                    when {
                        req.targetPackage.isBlank() || rootPkg == req.targetPackage -> primaryRoots.add(root)
                        rootPkg == "com.android.systemui" -> secondaryRoots.add(root)
                        else -> safeRecycle(root)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        if (primaryRoots.isEmpty()) {
            val active = try { rootInActiveWindow } catch (_: Throwable) { null }
            if (active != null) {
                val rootPkg = active.packageName?.toString().orEmpty()
                when {
                    req.targetPackage.isBlank() || rootPkg == req.targetPackage -> primaryRoots.add(active)
                    rootPkg == "com.android.systemui" -> secondaryRoots.add(active)
                    else -> safeRecycle(active)
                }
            }
        }

        var clicked = false
        try {
            for (root in primaryRoots) {
                val target = findMatchingButton(root, req.isAnswer, strictExactOnly = false)
                if (target != null) {
                    clicked = clickNodeOrParent(target)
                    safeRecycle(target)
                    if (clicked) break
                }
            }
            if (!clicked) {
                // 兼容悬浮通知横幅挂在 SystemUI 窗口下的场景（仅使用精确通话按钮关键词，防止误点系统栏其他按钮）
                for (root in secondaryRoots) {
                    val target = findMatchingButton(root, req.isAnswer, strictExactOnly = true)
                    if (target != null) {
                        clicked = clickNodeOrParent(target)
                        safeRecycle(target)
                        if (clicked) break
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(App.TAG, "VoipCallAccessibilityService scan error: ${t.message}")
        } finally {
            for (r in primaryRoots) safeRecycle(r)
            for (r in secondaryRoots) safeRecycle(r)
        }

        if (clicked) {
            finishPending(req, success = true)
            return true
        }
        return false
    }

    private fun finishPending(req: PendingAction, success: Boolean) {
        synchronized(LOCK) {
            if (pendingAction !== req) return
            pendingAction = null
        }
        cancelScanLoop()
        mainHandler.post {
            try {
                req.onPerformed(success)
            } catch (_: Throwable) {
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun findMatchingButton(
        root: AccessibilityNodeInfo,
        isAnswer: Boolean,
        strictExactOnly: Boolean
    ): AccessibilityNodeInfo? {
        val keywords = if (isAnswer) ANSWER_KEYWORDS else DECLINE_KEYWORDS
        val excludeKeywords = if (isAnswer) ANSWER_EXCLUDES else DECLINE_EXCLUDES
        val idHints = if (isAnswer) ANSWER_ID_HINTS else DECLINE_ID_HINTS
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(AccessibilityNodeInfo.obtain(root))

        var fallbackMatch: AccessibilityNodeInfo? = null
        var visited = 0
        try {
            while (queue.isNotEmpty() && visited < 260) {
                val node = queue.removeFirst()
                visited++
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val resId = node.viewIdResourceName?.lowercase().orEmpty()
                val combined = "$text $desc".trim().lowercase()
                if (node.isVisibleToUser && node.isEnabled) {
                    val excluded = combined.isNotEmpty() && excludeKeywords.any { combined.contains(it) }
                    if (!excluded) {
                        val exact = combined.isNotEmpty() && keywords.any { kw ->
                            text.equals(kw, ignoreCase = true) || desc.equals(kw, ignoreCase = true)
                        }
                        if (exact && hasClickableAncestor(node)) {
                            fallbackMatch?.let { safeRecycle(it) }
                            return node
                        }
                        if (!strictExactOnly) {
                            val partial = combined.isNotEmpty() && keywords.any { kw -> combined.contains(kw) }
                            val idMatch = resId.isNotEmpty() && idHints.any { hint -> resId.contains(hint) }
                            if ((partial || idMatch) && fallbackMatch == null && hasClickableAncestor(node)) {
                                fallbackMatch = AccessibilityNodeInfo.obtain(node)
                            }
                        }
                    }
                }
                val childCount = node.childCount
                for (i in 0 until childCount) {
                    val child = node.getChild(i) ?: continue
                    queue.add(child)
                }
                safeRecycle(node)
            }
        } finally {
            while (queue.isNotEmpty()) safeRecycle(queue.removeFirst())
        }
        return fallbackMatch
    }

    private fun hasClickableAncestor(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable) return true
        var cur = node.parent
        var depth = 0
        while (cur != null && depth < 4) {
            val clickable = cur.isClickable
            val next = cur.parent
            safeRecycle(cur)
            if (clickable) {
                next?.let { safeRecycle(it) }
                return true
            }
            cur = next
            depth++
        }
        cur?.let { safeRecycle(it) }
        return false
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        var cur = node.parent
        var depth = 0
        while (cur != null && depth < 4) {
            if (cur.isClickable) {
                val ok = cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                safeRecycle(cur)
                if (ok) return true
                return false
            }
            val next = cur.parent
            safeRecycle(cur)
            cur = next
            depth++
        }
        cur?.let { safeRecycle(it) }
        return false
    }

    @Suppress("DEPRECATION")
    private fun safeRecycle(node: AccessibilityNodeInfo) {
        try {
            node.recycle()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private val LOCK = Any()

        @Volatile
        private var activeInstance: VoipCallAccessibilityService? = null

        @Volatile
        private var pendingAction: PendingAction? = null

        private val ANSWER_KEYWORDS = listOf(
            "接听", "语音接听", "视频接听", "接受", "接通", "answer", "accept"
        )
        private val ANSWER_EXCLUDES = listOf(
            "语音转文字", "转语音", "切到语音", "转为语音", "留言", "自动接听"
        )
        private val DECLINE_KEYWORDS = listOf(
            "挂断", "拒绝", "拒接", "结束通话", "挂机", "decline", "reject", "hang up", "end call"
        )
        private val DECLINE_EXCLUDES = listOf(
            "静音", "免提", "扬声器", "mute", "speaker"
        )
        private val ANSWER_ID_HINTS = listOf(
            "voip_accept", "call_accept", "btn_accept", "btn_answer", "accept_call", "answer_call"
        )
        private val DECLINE_ID_HINTS = listOf(
            "voip_reject", "voip_hangup", "call_reject", "btn_hangup", "btn_reject", "btn_decline", "end_call"
        )

        fun isConnected(): Boolean = activeInstance != null

        fun isEnabledInSettings(context: Context): Boolean {
            return try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                val target = ComponentName(context, VoipCallAccessibilityService::class.java)
                val flat = target.flattenToString()
                val shortFlat = target.flattenToShortString()
                enabled.split(':').any { entry ->
                    entry.equals(flat, ignoreCase = true) || entry.equals(shortFlat, ignoreCase = true)
                }
            } catch (_: Throwable) {
                false
            }
        }

        /**
         * 预约一次短时无障碍点击（默认 4.5s 自动过期），返回是否已成功预约。
         */
        fun armAction(
            targetPackage: String,
            isAnswer: Boolean,
            timeoutMs: Long = 4500L,
            onPerformed: (Boolean) -> Unit
        ): Boolean {
            val svc = activeInstance ?: return false
            val req = PendingAction(
                targetPackage = targetPackage,
                isAnswer = isAnswer,
                expiresAtElapsedMs = SystemClock.elapsedRealtime() + timeoutMs,
                onPerformed = onPerformed
            )
            synchronized(LOCK) {
                pendingAction = req
            }
            svc.mainHandler.post {
                if (pendingAction === req && !svc.tryPerformPendingAction(req)) {
                    svc.startScanLoop()
                }
            }
            return true
        }

        fun cancelPending() {
            synchronized(LOCK) {
                pendingAction = null
            }
            activeInstance?.let { svc ->
                svc.mainHandler.post { svc.cancelScanLoop() }
            }
        }
    }
}
