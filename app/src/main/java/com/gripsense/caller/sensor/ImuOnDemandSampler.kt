package com.gripsense.caller.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.gripsense.caller.data.PrefsRepository
import com.gripsense.caller.engine.ImuEstimate
import com.gripsense.caller.engine.ImuFeatureModel
import com.gripsense.caller.engine.ImuTuning

/**
 * 按需 50Hz IMU 采样器（Android SensorManager 薄封装层）：
 * - 真正的物理特征数学模型在纯 Kotlin 的 ImuFeatureModel 中实现（可单测回放）；
 * - 仅在来电 RINGING、二次面板弹出或实验台开启期间注册加速度计、陀螺仪（50Hz）与光线（低频）；
 * - 停止时立即 unregisterListener 并退出 HandlerThread，待机/收起后 IMU 零唤醒；
 * - 回调切回主线程抛给上层 CallRuntime 处理（resetTouchMemory 等操作通过 ShizukuManager 异步或安全执行）。
 */
class ImuOnDemandSampler(
    context: Context,
    private val prefs: PrefsRepository,
    private val callback: Callback
) {

    interface Callback {
        fun onWristFlipImpulse()
        fun onPickUpAnchor(reason: String)
    }

    private val appContext = context.applicationContext
    private val sensorManager: SensorManager? =
        appContext.getSystemService(SensorManager::class.java)

    private val model = ImuFeatureModel()

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var lastEventMs: Long = 0L

    @Volatile
    private var startedAtMs: Long = 0L

    private var thread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private val mainHandler = Handler(android.os.Looper.getMainLooper())

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!running) return
            // 必须用系统时钟（v17 真机修复）：部分机型（华为 P40 实测）传感器硬件时间戳
            // 基准与 elapsedRealtime 不一致，用 event.timestamp 算出的 sensorAge 巨大，
            // 融合层误判传感器停滞、握姿证据永远弃权（校准了也一直“待识别”）。
            // 校准向导一直用 elapsedRealtime 所以校准能成功；运行时统一同一时钟。
            val sensorMs = SystemClock.elapsedRealtime()
            lastEventMs = sensorMs
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    model.onAccelerometer(event.values[0], event.values[1], event.values[2], sensorMs, event.timestamp)
                    drainModelEvents()
                }
                Sensor.TYPE_GYROSCOPE -> {
                    model.onGyroscope(event.values[0], event.values[1], event.values[2], sensorMs, event.timestamp)
                    drainModelEvents()
                }
                Sensor.TYPE_LIGHT -> {
                    model.onLight(event.values[0], sensorMs)
                    drainModelEvents()
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private fun drainModelEvents() {
        if (!running) return
        val events = model.drainEvents()
        if (events.isEmpty()) return
        for (ev in events) {
            when (ev) {
                is ImuFeatureModel.ImuEvent.WristFlip -> mainHandler.post { callback.onWristFlipImpulse() }
                is ImuFeatureModel.ImuEvent.Pickup -> mainHandler.post { callback.onPickUpAnchor(ev.reason) }
            }
        }
    }

    @Synchronized
    fun start() {
        if (running) return
        val sm = sensorManager ?: return
        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val light = sm.getDefaultSensor(Sensor.TYPE_LIGHT)

        val ht = HandlerThread("grip-imu-50hz").apply { start() }
        thread = ht
        val handler = Handler(ht.looper)
        workerHandler = handler

        model.reset()
        lastEventMs = 0L
        var any = false
        if (accel != null) {
            val ok = sm.registerListener(listener, accel, 12_000, handler)
            any = any || ok
        }
        if (gyro != null) {
            val ok = sm.registerListener(listener, gyro, 12_000, handler)
            any = any || ok
        }
        if (light != null && any) {
            sm.registerListener(listener, light, 200_000, handler)
        }
        if (!any) {
            try { sm.unregisterListener(listener) } catch (_: Throwable) {}
            ht.quitSafely()
            thread = null
            workerHandler = null
            return
        }

        val now = SystemClock.elapsedRealtime()
        startedAtMs = now
        running = true
        model.forceOpenDynamicWindow(now, 1200L)
    }

    @Synchronized
    fun stop() {
        running = false
        lastEventMs = 0L
        startedAtMs = 0L
        mainHandler.removeCallbacksAndMessages(null)
        try {
            sensorManager?.unregisterListener(listener)
        } catch (_: Throwable) {
        }
        try {
            thread?.quitSafely()
        } catch (_: Throwable) {
        }
        thread = null
        workerHandler = null
        model.reset()
    }

    @Synchronized
    fun reRegisterIfNoEvents(maxAgeMs: Long = 1500L): Boolean {
        if (!running) return false
        val now = SystemClock.elapsedRealtime()
        val age = now - (if (lastEventMs == 0L) startedAtMs else lastEventMs)
        if (age < maxAgeMs) return false
        stop()
        start()
        return running
    }

    fun isRunning(): Boolean = running

    fun openDynamicWindow(durationMs: Long) {
        model.openDynamicWindow(SystemClock.elapsedRealtime(), durationMs)
    }

    fun currentEstimate(): ImuEstimate {
        return model.currentEstimate(SystemClock.elapsedRealtime(), readTuning())
    }

    fun readTuning(): ImuTuning = ImuTuning(
        imuPolaritySign = prefs.imuPolaritySign,
        gravityRollBiasRad = prefs.gravityRollBiasRad,
        gravityPolaritySign = prefs.gravityPolaritySign,
        calibrationDone = prefs.calibrationDone,
        hasGravityMidpoint = prefs.gravityMidpointLearned,
        gravityMidpointRad = prefs.gravityMidpointRad,
        gravityMidpointSign = prefs.gravityMidpointSign,
        responseSensitivity = prefs.responseSensitivity
    )
}
