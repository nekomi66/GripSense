package com.gripsense.caller.util

import android.content.Context
import android.os.Build
import android.view.WindowManager
import java.util.concurrent.Executor
import java.util.function.Consumer

/**
 * 系统级跨窗口实时模糊支持判断与开关监听。
 *
 * 注意：HUAWEI P40 Pro 的 HarmonyOS 4.2 底层 API 为 29（Android 10），
 * 不支持 API 31+ 的 FLAG_BLUR_BEHIND / blurBehindRadius，isApiSupported() 返回 false，
 * 悬浮窗自动采用“高透磨砂半透明底 + 0.5dp 高光描边 + elevation 投影”降级材质。
 */
object BlurSupport {

    const val DEFAULT_BLUR_BEHIND_RADIUS_DP = 18f

    fun isApiSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    fun describeStatus(context: Context, crossWindowEnabled: Boolean): String {
        val sdk = Build.VERSION.SDK_INT
        return if (!isApiSupported()) {
            "不支持系统级模糊（当前 API $sdk < 31），已自动降级磨砂半透明底 + 细描边 + 投影"
        } else if (crossWindowEnabled) {
            "支持并已开启 Android 12+ 原生背景模糊（FLAG_BLUR_BEHIND）"
        } else {
            "系统实时模糊被当前 ROM/系统开关关闭，已自动降级磨砂半透明材质"
        }
    }
}

/**
 * 监听 Android 12+ 系统级跨窗口模糊是否可用（部分国产 ROM 可在系统层面关闭模糊）。
 * 非 API 31+ 设备上 start()/stop() 为空操作，无任何异常风险。
 */
class BlurMonitor(
    context: Context,
    private val onBlurChanged: (Boolean) -> Unit
) {
    private val windowManager: WindowManager? =
        context.getSystemService(WindowManager::class.java)

    @Volatile
    var isCrossWindowBlurEnabled: Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        try {
            windowManager?.isCrossWindowBlurEnabled == true
        } catch (_: Throwable) {
            false
        }
    } else {
        false
    }
        private set

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private val executor: Executor = Executor { runnable -> mainHandler.post(runnable) }

    private val consumer: Consumer<Boolean> = Consumer<Boolean> { enabled ->
        isCrossWindowBlurEnabled = enabled
        onBlurChanged(enabled)
    }

    private var started = false

    fun start() {
        if (started || !BlurSupport.isApiSupported()) return
        try {
            windowManager?.addCrossWindowBlurEnabledListener(executor, consumer)
            started = true
        } catch (_: Throwable) {
            started = false
            isCrossWindowBlurEnabled = false
            onBlurChanged(false)
        }
    }

    fun stop() {
        if (!started || !BlurSupport.isApiSupported()) return
        try {
            windowManager?.removeCrossWindowBlurEnabledListener(consumer)
        } catch (_: Throwable) {
            // 系统服务异常时忽略注销失败
        } finally {
            started = false
        }
    }
}
