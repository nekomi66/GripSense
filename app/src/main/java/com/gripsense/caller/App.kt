package com.gripsense.caller

import android.app.Application
import com.gripsense.caller.statemachine.CallRuntime

/**
 * 主进程 Application 入口。
 * 仅初始化主进程轻量运行时（不注册任何传感器），IMU 仅在来电/二次面板窗口按需唤醒。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        // 动态取色（Material You）：主色跟随壁纸，背景/文字保持 Apple 中性层级
        com.google.android.material.color.DynamicColors.applyToActivitiesIfAvailable(this)
        instance = this
        com.gripsense.caller.engine.BundledModelAssetsLoader.ensureLoaded(this)
        CallRuntime.init(this)
    }

    companion object {
        lateinit var instance: App
            private set
        const val TAG: String = "GripSense"
    }
}
