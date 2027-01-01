package com.gripsense.caller

import android.app.Application
import android.provider.Settings
import android.util.Log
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
        // 各模块独立兜底：任一模块初始化失败不应让整个应用冷启动闪退
        try { com.gripsense.caller.engine.BundledModelAssetsLoader.ensureLoaded(this) } catch (t: Throwable) { Log.e(TAG, "model loader init failed", t) }
        try { com.gripsense.caller.data.PersonalTrainingManager.init(this) } catch (t: Throwable) { Log.e(TAG, "training manager init failed", t) }
        try { CallRuntime.init(this) } catch (t: Throwable) { Log.e(TAG, "CallRuntime init failed", t) }
        if (Settings.canDrawOverlays(this)) {
            try {
                com.gripsense.caller.service.CallOverlayService.ensureRunning(this)
            } catch (t: Throwable) {
                Log.w(TAG, "App.onCreate failed to start CallOverlayService: ${t.javaClass.simpleName}: ${t.message}")
            }
        } else {
            Log.d(TAG, "App.onCreate skipped CallOverlayService start: overlay permission not granted")
        }
    }

    companion object {
        lateinit var instance: App
            private set
        const val TAG: String = "GripSense"
    }
}
