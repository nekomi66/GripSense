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
                "dumpsys window displays 2>/dev/null | grep -E 'mDisplayId=|mCurrentFocus|mFocusedApp|Window #[0-9]|mAttrs=|fl=|mSystemUiVisibility|mRequestedVisibleTypes'",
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

    private val displayIdRegex = Regex("""mDisplayId=(\d+)""")
    private val pkgRegex = Regex("""([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+)/(?:[A-Za-z0-9_.$]+)""")
    private val windowNoSlashPkgRegex = Regex("""Window\{[^}]*\bu\d+\s+([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+)\s*\}""")
    private val windowHashRegex = Regex("""Window\{([0-9a-fA-F]+)\b""")
    private val flHexRegex = Regex("""\bfl=0x([0-9a-fA-F]+)""")
    private val sysUiVisRegex = Regex("""mSystemUiVisibility=0x([0-9a-fA-F]+)""")
    private val reqVisIntRegex = Regex("""mRequestedVisibleTypes=(-?0x[0-9a-fA-F]+|-?\d+)""")

    private fun extractPackageName(line: String): String? {
        pkgRegex.find(line)?.let { return it.groupValues[1] }
        windowNoSlashPkgRegex.find(line)?.let { return it.groupValues[1] }
        return null
    }

    private fun isLineFullscreenIndicator(line: String): Boolean {
        if (line.contains("fl=") && (line.contains("FULLSCREEN") || line.contains("FLAG_FULLSCREEN"))) {
            return true
        }
        flHexRegex.find(line)?.let { m ->
            val flags = m.groupValues[1].toLongOrNull(16) ?: 0L
            if ((flags and 0x400L) != 0L) return true
        }
        sysUiVisRegex.find(line)?.let { m ->
            val vis = m.groupValues[1].toLongOrNull(16) ?: 0L
            // SYSTEM_UI_FLAG_FULLSCREEN (0x4) | IMMERSIVE (0x800) | IMMERSIVE_STICKY (0x1000)
            if ((vis and 0x1804L) != 0L) return true
        }
        if (line.contains("mRequestedVisibleTypes=")) {
            if (line.contains("statusBars=false")) return true
            reqVisIntRegex.find(line)?.let { m ->
                val raw = m.groupValues[1]
                val mask = when {
                    raw.startsWith("-0x", ignoreCase = true) -> raw.substring(3).toLongOrNull(16)?.unaryMinus()
                    raw.startsWith("0x", ignoreCase = true) -> raw.substring(2).toLongOrNull(16)
                    else -> raw.toLongOrNull()
                }
                // bit 0 represents statusBars in WindowInsets.Type; 0 means status bar hidden
                if (mask != null && (mask and 1L) == 0L) return true
            }
        }
        return false
    }

    private fun parseWindowDump(text: String) {
        var inDisplay0 = true
        var pkgFromFocus = ""
        var sawFocusLine = false
        var focusWindowHash: String? = null
        var inFocusedWindow = false
        var focusedFullscreen = false

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            val dispMatch = displayIdRegex.find(line)
            if (dispMatch != null) {
                val id = dispMatch.groupValues[1].toIntOrNull()
                inDisplay0 = (id == 0)
                inFocusedWindow = false
                continue
            }
            if (!inDisplay0) continue

            if (line.contains("mCurrentFocus") || line.contains("mFocusedApp")) {
                sawFocusLine = true
                if (line.contains("mCurrentFocus")) {
                    windowHashRegex.find(line)?.let { focusWindowHash = it.groupValues[1] }
                }
                val candidate = extractPackageName(line)
                if (candidate != null && !candidate.contains("systemui") && candidate != "android") {
                    pkgFromFocus = candidate
                }
                continue
            }

            if (line.startsWith("Window #")) {
                inFocusedWindow = when {
                    focusWindowHash != null -> line.contains("Window{$focusWindowHash ")
                    pkgFromFocus.isNotEmpty() -> line.contains(pkgFromFocus)
                    else -> false
                }
                continue
            }

            if (inFocusedWindow && !focusedFullscreen && isLineFullscreenIndicator(line)) {
                focusedFullscreen = true
            }
        }
        if (sawFocusLine) cachedForegroundPkg = pkgFromFocus
        cachedFullscreen = pkgFromFocus.isNotEmpty() && !freshProbeKeyboard() && focusedFullscreen
    }

    private fun parseKeyboardDump(text: String) {
        if (text.isBlank()) {
            clearProbeKeyboard()
            return
        }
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
