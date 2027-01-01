package com.gripsense.caller.permission

import android.Manifest
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.gripsense.caller.overlay.CapsuleMaterialMode
import com.gripsense.caller.service.IncomingNotificationListenerService
import com.gripsense.caller.shizuku.ShizukuManager
import com.gripsense.caller.statemachine.CallRuntime
import com.gripsense.caller.util.BlurSupport

object PermissionHealthChecker {

    const val LEVEL_OK = 0
    const val LEVEL_WARN = 1
    const val LEVEL_INFO = 2

    data class Item(
        val id: String,
        val title: String,
        val statusText: String,
        val level: Int,
        val actionLabel: String
    )

    fun isNotificationListenerEnabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            try {
                val nm = context.getSystemService(NotificationManager::class.java)
                if (nm != null) {
                    val component = ComponentName(context, IncomingNotificationListenerService::class.java)
                    return nm.isNotificationListenerAccessGranted(component)
                }
            } catch (_: Throwable) {
            }
        }
        return try {
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                ?: return false
            flat.split(':').any { it.substringBefore('/').trim() == context.packageName }
        } catch (_: Throwable) {
            false
        }
    }

    private fun hasPerm(context: Context, p: String): Boolean =
        ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    fun isCallScreeningRoleHeld(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        return try {
            val rm = context.getSystemService(RoleManager::class.java) ?: return false
            rm.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) && rm.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)
        } catch (_: Throwable) {
            false
        }
    }

    fun buildItems(context: Context, materialMode: CapsuleMaterialMode): List<Item> {
        val items = ArrayList<Item>()

        val overlay = Settings.canDrawOverlays(context)
        items.add(
            Item(
                "overlay",
                "悬浮窗权限（核心必需）",
                if (overlay) "已授予 · 可在任意应用与来电横幅之上显示贴边胶囊" else "未授予 · 点击开启「显示在其他应用上层」",
                if (overlay) LEVEL_OK else LEVEL_WARN,
                if (overlay) "管理" else "去开启"
            )
        )

        val nlsSys = isNotificationListenerEnabled(context)
        val nlsRun = CallRuntime.notificationListenerConnected
        items.add(
            Item(
                "nls",
                "通知监听权限（真实来电联动主通道）",
                when {
                    nlsSys && nlsRun -> "已授权且服务运行中 · 来电/横幅消失双向实时同步"
                    nlsSys -> "系统已授权 · 监听服务正在重绑（稍等片刻自动连上）"
                    else -> "未授权 · 开启后自动识别电话/微信/畅连等来电；侧载安装需先在应用详情允许「受限设置」"
                },
                if (nlsSys && nlsRun) LEVEL_OK else LEVEL_WARN,
                if (nlsSys) "查看" else "去开启"
            )
        )

        val phoneOk = hasPerm(context, Manifest.permission.READ_PHONE_STATE) &&
            hasPerm(context, Manifest.permission.ANSWER_PHONE_CALLS) &&
            hasPerm(context, Manifest.permission.CALL_PHONE)
        items.add(
            Item(
                "phone",
                "电话权限组（接听挂断 / 通话状态）",
                if (phoneOk) "已授予全部电话权限 · 支持 TelecomManager 接听挂断与 OFFHOOK 贴耳拿离"
                else "需授予「读取通话状态 / 接听电话 / 拨打电话」用于双轨接听挂断与贴耳检测",
                if (phoneOk) LEVEL_OK else LEVEL_WARN,
                if (phoneOk) "管理" else "去授权"
            )
        )

        val contactsOk = hasPerm(context, Manifest.permission.READ_CONTACTS)
        items.add(
            Item(
                "contacts",
                "通讯录权限（姓名补全）",
                if (contactsOk) "已授予 · 配合 CallScreening 缓存补全陌生号码联系人姓名"
                else "未授予（可选）· 开启后可为隐藏号码通知补全联系人备注姓名",
                if (contactsOk) LEVEL_OK else LEVEL_INFO,
                if (contactsOk) "管理" else "去授权"
            )
        )

        val notifOk = context.getSystemService(NotificationManager::class.java)
            ?.areNotificationsEnabled() == true &&
            (Build.VERSION.SDK_INT < 33 ||
                hasPerm(context, Manifest.permission.POST_NOTIFICATIONS))
        items.add(
            Item(
                "notifications",
                "通知发送权限（前台保活与测试通知）",
                if (notifOk) "已具备通知发送能力（「发真实测试通知」功能依赖此权限）"
                else "未授予 · 开启后才能发自测来电横幅",
                if (notifOk) LEVEL_OK else LEVEL_WARN,
                if (notifOk) "管理" else "去授权"
            )
        )

        val nm = context.getSystemService(NotificationManager::class.java)
        val dnd = nm?.isNotificationPolicyAccessGranted == true
        items.add(
            Item(
                "dnd",
                "勿扰访问权限（外滑真静音）",
                if (dnd) "已授予 · 真实来电向外推胶囊可静音本次铃声且不挂断"
                else "未授予（可选）· 未开启时外滑只收起胶囊，不修改铃声音量",
                if (dnd) LEVEL_OK else LEVEL_INFO,
                if (dnd) "管理" else "去开启"
            )
        )

        val pm = context.getSystemService(PowerManager::class.java)
        val battery = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        items.add(
            Item(
                "battery",
                "电池优化白名单（后台保活）",
                if (battery) "已加入白名单" else "未加入 · 建议在手机管家中同时允许自启动与后台活动",
                if (battery) LEVEL_OK else LEVEL_WARN,
                if (battery) "查看" else "去设置"
            )
        )

        val a11yConnected = com.gripsense.caller.service.VoipCallAccessibilityService.isConnected()
        val a11yEnabled = a11yConnected || com.gripsense.caller.service.VoipCallAccessibilityService.isEnabledInSettings(context)
        items.add(
            Item(
                "a11y",
                "实验功能 · 无障碍辅助接听（微信/VoIP）",
                when {
                    a11yConnected -> "已连接运行中 · 微信等 VoIP 来电点接听/挂断可自动识别屏幕按钮（Shizuku 已守护）"
                    a11yEnabled -> "系统已开启 · 等待无障碍服务连接"
                    else -> "默认不开启（可选）· 即使 Shizuku 一键补齐也不会自动开启；需用微信辅助接听时可手动点此开启"
                },
                if (a11yConnected) LEVEL_OK else LEVEL_INFO,
                if (a11yConnected) "管理" else "去开启"
            )
        )

        // Shizuku 实时连接态 + UserService 触控探针状态
        val shState = ShizukuManager.state
        val shDesc = when (shState) {
            ShizukuManager.ConnectionState.CONNECTED -> {
                val probeStatus = ShizukuManager.lastTouchMonitorStatus
                "已连接 UserService（UID ${ShizukuManager.currentShizukuUid()}）· $probeStatus"
            }
            ShizukuManager.ConnectionState.BINDING -> "Shizuku 运行中 · 正在绑定 UserService 进程..."
            ShizukuManager.ConnectionState.NEED_PERMISSION -> "Shizuku 已运行 · 待授予本应用 Shizuku 权限（可点下方授权按钮）"
            ShizukuManager.ConnectionState.DISCONNECTED -> "Shizuku 未启动 · 当前已自动降级为纯应用模式（核心功能正常）"
            ShizukuManager.ConnectionState.NOT_INSTALLED -> "未安装 Shizuku · 当前为纯应用模式（纯 IMU 拿起波形 + 通知 PendingIntent）"
        }
        items.add(
            Item(
                "shizuku",
                "Shizuku 增强与触控流探针",
                shDesc,
                if (shState == ShizukuManager.ConnectionState.CONNECTED) LEVEL_OK else LEVEL_INFO,
                if (shState == ShizukuManager.ConnectionState.NEED_PERMISSION || shState == ShizukuManager.ConnectionState.DISCONNECTED) "连接" else ""
            )
        )

        // 来电筛选角色（号码兜底）
        if (Build.VERSION.SDK_INT >= 29) {
            val held = isCallScreeningRoleHeld(context)
            items.add(
                Item(
                    "screening",
                    "来电筛选角色（运营商号码兜底，可选）",
                    if (held) "已设为系统来电筛选应用 · 只读缓存号码并立即放行，绝不拦截电话"
                    else "未设置（可选）· 设置后补全部分 ROM 隐藏号码；本服务只读放行绝不拦截来电",
                    if (held) LEVEL_OK else LEVEL_INFO,
                    if (held) "管理" else "去设置"
                )
            )
        }

        // 玻璃材质与真实系统模糊能力（不再硬编码 true）
        val realCrossBlur = BlurSupport.isApiSupported() && CallRuntime.isCrossWindowBlurEnabledNow()
        val blurDetail = when (materialMode) {
            CapsuleMaterialMode.SYSTEM_BLUR -> BlurSupport.describeStatus(context, realCrossBlur)
            CapsuleMaterialMode.FROSTED -> "经典磨砂（自绘雾面颗粒，不依赖系统模糊开关）· 点击切换材质"
            CapsuleMaterialMode.LIQUID -> "液态玻璃（自绘折射高光，不依赖系统模糊开关）· 点击切换材质"
            CapsuleMaterialMode.SOLID -> "纯色渐变（不依赖系统模糊，最省电）· 点击切换材质"
        }
        items.add(
            Item(
                "blur",
                "玻璃材质与系统模糊能力",
                "${materialMode.label} · $blurDetail",
                LEVEL_INFO,
                "切换"
            )
        )

        items.add(
            Item(
                "rom_popup",
                "后台弹出界面 / 锁屏显示 / 自启动",
                RomPrivatePermissionRouter.privatePermissionHint(),
                LEVEL_WARN,
                "去设置"
            )
        )

        return items
    }
}
