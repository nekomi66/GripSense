package com.gripsense.caller.permission

import android.app.Activity
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.util.Locale

object RomPrivatePermissionRouter {

    private fun getSystemProperty(key: String): String {
        return try {
            val spClass = Class.forName("android.os.SystemProperties")
            val method = spClass.getMethod("get", String::class.java)
            (method.invoke(null, key) as? String).orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    fun isHuaweiOrHarmony(): Boolean {
        val m = Build.MANUFACTURER.lowercase(Locale.ROOT)
        val b = Build.BRAND.lowercase(Locale.ROOT)
        return m.contains("huawei") || m.contains("honor") || b.contains("huawei") ||
            b.contains("honor") || getSystemProperty("ro.build.version.emui").isNotEmpty()
    }

    fun deviceSummary(context: Context): String {
        val sdk = Build.VERSION.SDK_INT
        val emui = getSystemProperty("ro.build.version.emui")
        val harmony = getSystemProperty("hw_sc.build.platform.version")
        val osLabel = buildString {
            if (harmony.isNotEmpty()) append("HarmonyOS ").append(harmony).append(" · ")
            if (emui.isNotEmpty()) append(emui)
        }.ifBlank { Build.VERSION.RELEASE }

        return "${Build.BRAND.uppercase(Locale.ROOT)} ${Build.MODEL} · $osLabel · API $sdk"
    }

    fun privatePermissionHint(): String {
        val manufacturer = Build.MANUFACTURER.lowercase(Locale.ROOT)
        return when {
            isHuaweiOrHarmony() -> "华为/鸿蒙建议手动允许「自启动、后台活动、后台弹出界面、锁屏显示」"
            manufacturer.contains("xiaomi") || manufacturer.contains("redmi") ->
                "小米/澎湃需开启「后台弹出界面、锁屏显示、自启动」"
            manufacturer.contains("oppo") || manufacturer.contains("oneplus") || manufacturer.contains("realme") ->
                "OPPO/一加需开启「后台弹出界面与自启动」"
            manufacturer.contains("vivo") || manufacturer.contains("iqoo") ->
                "vivo/iQOO 需在「后台弹出界面 / 自启动」放行"
            else -> "原生 Android 通常只需悬浮窗与通知监听权限"
        }
    }

    /**
     * 手动开启精确路径指引（用于跳转不可达或跳错页时给用户明确兜底指引）。
     */
    fun manualGuideForItem(itemId: String): String {
        val app = "智感握姿来电"
        return when (itemId) {
            "overlay" -> if (isHuaweiOrHarmony()) {
                "鸿蒙手动路径：设置 → 应用和服务 → 应用管理 → $app → 权限 → 显示在其他应用上层（或在设置顶部搜索「悬浮窗」/「其他应用上层」）。"
            } else {
                "手动路径：设置 → 应用 → $app → 高级/权限 → 显示在其他应用上层（悬浮窗）。"
            }
            "nls" -> "手动路径：设置 → 通知和状态栏（或系统）→ 通知使用权 / 特殊应用访问 → 通知读取权限 → 找到「$app」并开启。\n注：若为侧载安装，需先在「应用详情页 → 右上角菜单 → 允许受限设置」放行后开关才会亮。"
            "a11y" -> "实验功能（可选）：设置 → 无障碍 → 已下载的应用 → 开启「智感握姿 · 微信/VoIP 无障碍辅助」。\n注：侧载安装若开关置灰，请先到「应用详情页 → 右上角菜单 → 允许受限设置」放行；若已连接 Shizuku，点击该项可直接一键静默激活并自动保活守护。"
            "phone" -> "手动路径：应用详情页 → 权限 → 电话（允许）。包含读取通话状态、接听电话与拨打电话权限。"
            "contacts" -> "手动路径：应用详情页 → 权限 → 通讯录（允许）。"
            "notifications" -> "手动路径：应用详情页 → 通知管理 → 允许通知。"
            "dnd" -> "手动路径：设置 → 声音和振动 → 免打扰 → 特殊权限/应用免打扰 → 允许「$app」；或在设置中直接搜索「勿扰权限」。"
            "battery" -> "手动路径：应用详情页 → 耗电详情/电池 → 启动管理（手动管理：允许自启动、允许后台活动）或电池优化中设为「不允许优化」。"
            "screening" -> "手动路径：设置中搜索「来电筛选」或「默认应用 → 来电筛选（Call Screening）」→ 勾选「$app」。"
            else -> "手动路径：手机管家 → 应用启动管理 → $app（设为手动管理并开启全部后台选项）；权限管理中开启「后台弹出界面」与「锁屏显示」。"
        }
    }

    fun appDetailsIntent(packageName: String): Intent {
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * 逐个尝试 startActivity，以「真实是否抛出异常」为准判断可达性。
     * 不使用 intent.resolveActivity() 预过滤：Android 11+ 包可见性限制下，未声明 <queries> 的
     * 华为 systemmanager 显式组件 Intent 会被 resolveActivity 误报为 null，导致明明能跳的私有页被跳过。
     */
    private fun tryIntentsInOrder(activity: Activity, candidates: List<Intent>, fallback: Intent): Boolean {
        for (candidate in candidates) {
            try {
                val intent = Intent(candidate)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                activity.startActivity(intent)
                return true
            } catch (_: Throwable) {
                continue
            }
        }
        return try {
            activity.startActivity(Intent(fallback).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 点击权限列表项立即直达对应的系统设置页（不弹中间说明框）。
     */
    fun openForItem(activity: Activity, itemId: String): Boolean {
        val pkg = activity.packageName
        val fallback = appDetailsIntent(pkg)

        return when (itemId) {
            "overlay" -> tryIntentsInOrder(
                activity,
                listOf(
                    // 包名直达优先：直接打开本 App 的悬浮窗开关页
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$pkg")),
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                ),
                fallback
            )

            "nls" -> {
                val detail = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                        Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                        ComponentName(
                            pkg,
                            "com.gripsense.caller.service.IncomingNotificationListenerService"
                        ).flattenToString()
                    )
                } else null
                val candidates = ArrayList<Intent>()
                if (detail != null) candidates.add(detail)
                candidates.add(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                tryIntentsInOrder(activity, candidates, fallback)
            }

            "phone", "contacts" -> {
                tryIntentsInOrder(activity, listOf(appDetailsIntent(pkg)), fallback)
            }

            "notifications" -> tryIntentsInOrder(
                activity,
                listOf(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg),
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra("app_package", pkg)
                ),
                fallback
            )

            "dnd" -> tryIntentsInOrder(
                activity,
                listOf(
                    Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                ),
                fallback
            )

            "a11y" -> tryIntentsInOrder(
                activity,
                listOf(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                ),
                fallback
            )

            "battery" -> {
                val pm = activity.getSystemService(android.os.PowerManager::class.java)
                val alreadyWhitelisted = pm?.isIgnoringBatteryOptimizations(pkg) == true
                val candidates = if (alreadyWhitelisted) {
                    listOf(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } else {
                    // 未加白名单时直接弹本应用的电池优化白名单授权框（一键允许），失败回退列表页
                    listOf(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg")),
                        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    )
                }
                tryIntentsInOrder(activity, candidates, fallback)
            }

            "screening" -> openScreeningRole(activity)
            "rom_popup" -> tryIntentsInOrder(activity, romPopupCandidates(activity), fallback)
            else -> tryIntentsInOrder(activity, listOf(fallback), fallback)
        }
    }

    fun createScreeningRoleIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val rm = context.getSystemService(RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)) {
                    return rm.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING)
                }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun openScreeningRole(activity: Activity): Boolean {
        val fallback = appDetailsIntent(activity.packageName)
        if (PermissionHealthChecker.isCallScreeningRoleHeld(activity)) {
            return tryIntentsInOrder(activity, listOf(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)), fallback)
        }
        val roleIntent = createScreeningRoleIntent(activity)
        if (roleIntent != null) {
            try {
                // RoleManager.createRequestRoleIntent 必须用 startActivityForResult 启动，否则系统因 callingPackage 为空直接拒绝
                activity.startActivityForResult(roleIntent, 2009)
                return true
            } catch (_: Throwable) {
            }
        }
        return tryIntentsInOrder(activity, listOf(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)), fallback)
    }

    private fun romPopupCandidates(context: Context): List<Intent> {
        val pkg = context.packageName
        val manufacturer = Build.MANUFACTURER.lowercase(Locale.ROOT)
        val huaweiList = listOf(
            Intent().setComponent(ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")),
            Intent().setComponent(ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity")),
            Intent().setComponent(ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity")),
            Intent().setComponent(ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.appcontrol.activity.StartupAppControlActivity")),
            Intent("huawei.intent.action.HSM_BOOTAPP_MANAGER"),
            Intent().setComponent(ComponentName("com.huawei.systemmanager", "com.huawei.permissionmanager.ui.MainActivity")),
            Intent().setComponent(ComponentName("com.hihonor.systemmanager", "com.hihonor.permissionmanager.ui.MainActivity")),
            Intent("huawei.intent.action.HSM_PERMISSION_MANAGER")
        )
        val xiaomiList = listOf(
            Intent("miui.intent.action.APP_PERM_EDITOR").putExtra("extra_pkgname", pkg),
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
        )
        val oppoList = listOf(
            Intent().setComponent(ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"))
        )
        val vivoList = listOf(
            Intent().setComponent(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
            Intent().setComponent(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.SoftPermissionDetailActivity")).putExtra("packagename", pkg)
        )
        val generic = listOf(appDetailsIntent(pkg))

        return when {
            isHuaweiOrHarmony() -> huaweiList + generic
            manufacturer.contains("xiaomi") || manufacturer.contains("redmi") -> xiaomiList + generic
            manufacturer.contains("oppo") || manufacturer.contains("oneplus") || manufacturer.contains("realme") -> oppoList + generic
            manufacturer.contains("vivo") || manufacturer.contains("iqoo") -> vivoList + generic
            else -> generic
        }
    }
}
