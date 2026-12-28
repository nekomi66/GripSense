package com.gripsense.caller.filter

import android.content.Context
import android.hardware.display.DisplayManager
import com.gripsense.caller.data.PrefsRepository
import com.gripsense.caller.shizuku.ShizukuManager

/**
 * 前台应用黑名单与形态避让：
 * - 用户自定义黑名单包名（Shizuku 可用时读取前台包名精确匹配）
 * - 可选自动避让相机/录像/游戏（常见相机包名 + 竖屏游戏特征包名）
 * - 投屏/演示显示（Presentation Display）激活时自动避让
 * 注意：避让只影响侧边悬浮代理，绝不干扰系统原生来电横幅。
 */
class ForegroundBlacklistFilter(private val context: Context) {

    private val prefs = PrefsRepository(context)
    private val displayManager: DisplayManager? =
        context.getSystemService(DisplayManager::class.java)

    companion object {
        private val CAMERA_PACKAGES = setOf(
            "com.huawei.camera", "com.android.camera", "com.android.camera2",
            "com.sec.android.app.camera", "com.miui.camera", "com.oplus.camera",
            "com.oppo.camera", "com.vivo.camera"
        )
        private val COMMON_GAME_PACKAGES = setOf(
            "com.tencent.tmgp.sgame", "com.tencent.tmgp.pubgmhd", "com.miHoYo.Yuanshen",
            "com.miHoYo.hkrpg", "com.tencent.jkchess"
        )
    }

    /**
     * 返回 null 表示允许弹出；返回非空字符串表示需静默避让的原因说明。
     * @param isSimulated 模拟器调试会话绕过黑名单，保证调试按钮永远可见效果。
     */
    fun suppressionReason(isSimulated: Boolean): String? {
        if (isSimulated) return null
        val prefsNow = prefs

        if (isPresentationDisplayActive()) {
            return "检测到投屏/外接演示屏幕，已静默避让"
        }

        val foregroundPkg = ShizukuManager.getForegroundPackageCached()

        val blacklist = prefsNow.blacklistPackages
        if (!foregroundPkg.isNullOrBlank() && blacklist.contains(foregroundPkg)) {
            return "前台应用 $foregroundPkg 在黑名单中，已静默避让"
        }

        if (prefsNow.autoAvoidCameraGame && !foregroundPkg.isNullOrBlank()) {
            if (CAMERA_PACKAGES.contains(foregroundPkg)) {
                return "相机/录像场景自动避让：$foregroundPkg"
            }
            if (COMMON_GAME_PACKAGES.contains(foregroundPkg) ||
                foregroundPkg.contains("game", ignoreCase = true) && !foregroundPkg.contains("gms")
            ) {
                return "游戏场景自动避让：$foregroundPkg"
            }
        }
        return null
    }

    fun isPresentationDisplayActive(): Boolean {
        return try {
            val dm = displayManager ?: return false
            dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).isNotEmpty()
        } catch (_: Throwable) {
            false
        }
    }
}
