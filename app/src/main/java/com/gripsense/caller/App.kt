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
        // 固定品牌色：同一套界面在每台设备上保持一致，避免壁纸动态色把蓝/绿语义色打乱。
        instance = this
        com.gripsense.caller.engine.BundledModelAssetsLoader.ensureLoaded(this)
        CallRuntime.init(this)
        com.gripsense.caller.service.CallOverlayService.ensureRunning(this)
    }

    companion object {
        lateinit var instance: App
            private set
        const val TAG: String = "GripSense"
    }
}
