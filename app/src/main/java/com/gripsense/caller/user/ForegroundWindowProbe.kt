package com.gripsense.caller.user

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 前台包名与软键盘可见性探针（运行于 UID 2000 进程）。
 *
 * 低功耗优化：
 * - 旧版每 800ms 交替 fork 两次 sh+dumpsys；现合并为「单条 shell 命令一次 fork」并拉长到 1000ms，
 *   shell 进程创建开销直接减半以上；
 * - screenInteractive 初始为 false，只有主进程明确下发 startTouchMonitor（屏幕点亮）后才工作，息屏立即停轮询；
 * - AIDL getter 只读 @Volatile 内存字段，绝不在 Binder 线程 fork shell。
 */
class ForegroundWindowProbe {

    @Volatile
    var screenInteractive: Boolean = false

    @Volatile
    private var cachedForegroundPkg: String = ""

    @Volatile
    private var cachedKeyboardShown: Boolean = false
    @Volatile private var cachedKeyboardAtMs: Long = 0L

    private fun clearProbeKeyboard() {
        cachedKeyboardShown = false
        cachedKeyboardAtMs = 0L
    }

    private fun freshProbeKeyboard(): Boolean {
        val t = cachedKeyboardAtMs
        val age = android.os.SystemClock.elapsedRealtime() - t
        val fresh = t > 0L && age in 0L..3200L
        if (!fresh && cachedKeyboardShown) clearProbeKeyboard()
        return fresh && cachedKeyboardShown
    }

    @Volatile
    private var cachedFullscreen: Boolean = false

    private var executor: ScheduledExecutorService? = null

    fun start() {
        if (executor != null) return
        val ex = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "grip-window-probe").apply { isDaemon = true }
        }
        executor = ex
        ex.scheduleWithFixedDelay({
            try {
                refreshTick()
            } catch (_: Throwable) {
            }
        }, 400L, 1000L, TimeUnit.MILLISECONDS)
    }

    fun stop() {
        clearProbeKeyboard()
        try {
            executor?.shutdownNow()
        } catch (_: Throwable) {
        }
        executor = null
    }

    private fun refreshTick() {
        if (!screenInteractive) {
            clearProbeKeyboard()
            return
        }
        val out = ShellCommandRunner.run(
            "dumpsys input_method 2>/dev/null | grep -E 'mInputShown|mIsInputViewShown|mImeWindowVis'; " +
                "echo __WIN_SPLIT__; " +
                "dumpsys window 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp'",
            1400L
        )
        if (out.isBlank() || out.trimStart().startsWith("ERR:")) {
            clearProbeKeyboard()
            return
        }
        val parts = out.split("__WIN_SPLIT__")
        parseKeyboardDump(parts.getOrElse(0) { "" })
        if (parts.size > 1) parseWindowDump(parts[1])
    }

    private val imeVisRegex = Regex("""mImeWindowVis=(0x[0-9a-fA-F]+|\d+)""")

    private fun parseWindowDump(text: String) {
        var pkgFromFocus = ""
        var sawFocusLine = false
        val pkgRegex = Regex("""([A-Za-z0-9_.]+)/(?:[A-Za-z0-9_.$]+)""")
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.contains("mCurrentFocus") || line.contains("mFocusedApp")) {
                sawFocusLine = true
                val m = pkgRegex.find(line)
                if (m != null) {
                    val candidate = m.groupValues[1]
                    if (!candidate.contains("systemui") && candidate != "android") {
                        pkgFromFocus = candidate
                    }
                }
            }
        }
        if (sawFocusLine) cachedForegroundPkg = pkgFromFocus
        cachedFullscreen = pkgFromFocus.isNotEmpty() && !freshProbeKeyboard() && text.contains("FULLSCREEN")
    }

    private fun parseKeyboardDump(text: String) {
        if (text.isBlank()) return
        var sawField = false
        var shown = false
        for (line in text.lineSequence()) {
            val t = line.trim()
            if (t.contains("mInputShown=") || t.contains("mIsInputViewShown=")) {
                sawField = true
            }
            // v18 真机修复（华为 P40/HarmonyOS）：mImeWindowVis 的 bit1 在该 ROM 上
            // 键盘隐藏时也置位，旧逻辑据此误判键盘常开，融合被永久冻结（姿态权重恒 0）。
            // 只认 mInputShown=true 这一明确字段，不再用 vis 位与 mIsInputViewShown 单独判定。
            if (t.contains("mInputShown=true")) {
                shown = true
            }
        }
        if (sawField) {
            cachedKeyboardShown = shown
            cachedKeyboardAtMs = android.os.SystemClock.elapsedRealtime()
        } else {
            clearProbeKeyboard()
        }
    }

    fun foregroundPackage(): String = cachedForegroundPkg

    fun isInputMethodShown(): Boolean = freshProbeKeyboard()

    fun isForegroundFullscreen(): Boolean = cachedFullscreen
}
