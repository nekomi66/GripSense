package com.gripsense.caller.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager

/**
 * 距离传感器值守器（独立于 50Hz IMU，微瓦级超低功耗）：
 * - 仅在来电 RINGING 或通话 OFFHOOK 期间注册，待机/IDLE 时绝不注册；
 * - 用于两类触发：① 拿起/掏出锚点（近 → 远）通知 IMU 开启 1.2s 高权重窗口；
 *   ② 贴耳拿离（OFFHOOK 通话中近 → 远且屏幕点亮）触发二次悬浮面板。
 */
class ProximitySensorMonitor(
    context: Context,
    private val callback: Callback
) {

    interface Callback {
        fun onNearChanged(isNear: Boolean, screenInteractive: Boolean)
        fun onNearToFar(screenInteractive: Boolean)
    }

    private val appContext: Context = context.applicationContext

    private val sensorManager: SensorManager? =
        appContext.getSystemService(SensorManager::class.java)

    private val proximitySensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)

    @Volatile
    private var maxRange: Float = 5f

    @Volatile
    private var registered: Boolean = false

    @Volatile
    var isNear: Boolean = false
        private set

    @Volatile
    private var hasInitialValue: Boolean = false

    val hasSensor: Boolean get() = proximitySensor != null

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val value = event.values[0]
            val near = value < maxRange && value < 5.0f
            val wasNear = isNear
            isNear = near
            if (!hasInitialValue) {
                hasInitialValue = true
                return
            }
            if (near != wasNear) {
                val pm = appContext.getSystemService(android.os.PowerManager::class.java)
                val interactive = pm?.isInteractive != false
                callback.onNearChanged(near, interactive)
                if (wasNear && !near) {
                    callback.onNearToFar(interactive)
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    @Synchronized
    fun start() {
        if (registered || proximitySensor == null) return
        maxRange = proximitySensor.maximumRange
        try {
            registered = sensorManager?.registerListener(
                listener,
                proximitySensor,
                SensorManager.SENSOR_DELAY_NORMAL
            ) ?: false
        } catch (_: Throwable) {
            registered = false
        }
    }

    @Synchronized
    fun stop() {
        if (!registered) return
        try {
            sensorManager?.unregisterListener(listener)
        } catch (_: Throwable) {
        }
        registered = false
        hasInitialValue = false
        isNear = false
    }

    fun isRegistered(): Boolean = registered
}
