package com.gripsense.caller.statemachine

import android.app.PendingIntent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import com.gripsense.caller.privacy.PrivacyRedactor

enum class SimScene {
    LONG_NAME,
    STRANGER_NUMBER,
    WECHAT_VIDEO,
    WECHAT_CLONE,
    EAR_PICKUP_PANEL
}

data class CapsuleSession(
    val sessionId: String,
    val notificationKey: String? = null,
    val packageName: String = "",
    val sourceLabel: String = "手机",
    val sourceAppIcon: Bitmap? = null,
    val title: String,
    val subtitle: String,
    val titleSp: Float = 12f,
    val isVideo: Boolean = false,
    val isClone: Boolean = false,
    val isSecondaryInCall: Boolean = false,
    val isSimulated: Boolean = false,
    val avatarBitmap: Bitmap? = null,
    val avatarLabel: String = "",
    val avatarColor: Int = Color.GRAY,
    val side: HandSide = HandSide.RIGHT,
    val timestampMs: Long = System.currentTimeMillis(),
    val acceptActionIntent: PendingIntent? = null,
    val declineActionIntent: PendingIntent? = null,
    val contentIntent: PendingIntent? = null,
    val isCarrierCall: Boolean = false,
    val collapsedBySwipe: Boolean = false,
    val speakerActionIntent: PendingIntent? = null,
    val muteActionIntent: PendingIntent? = null,
    val speakerActionIsOn: Boolean? = null,
    val muteActionIsOn: Boolean? = null
) {
    fun displayTitle(redact: Boolean): String =
        if (redact && !isSimulated) PrivacyRedactor.maskTitle(title) else title

    fun displaySubtitle(redact: Boolean): String =
        if (redact && !isSimulated) PrivacyRedactor.maskSubtitle(sourceLabel) else subtitle
}

data class LiveGripUiState(
    val side: HandSide = HandSide.RIGHT,
    val scoreS: Float = 0f,
    val gripYRatio: Float = 0.62f,
    val gripZoneLabel: String = "中位握持",
    val gripSourceTag: String = "待机",
    val tierLabel: String = "待机",
    val rollDeg: Float = 0f,
    val pitchDeg: Float = 45f,
    val handoffCount: Int = 0,
    val hasActiveGripTouch: Boolean = false,
    val active: Boolean = false
)

object OverlayEventBus {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var listener: ((String) -> Unit)? = null

    @Volatile
    var telemetryListener: ((String) -> Unit)? = null

    @Volatile
    var gripStateListener: ((LiveGripUiState) -> Unit)? = null

    @Volatile
    var lastMessage: String = "就绪：点击模拟场景或开启真实通知联动"

    @Volatile
    var lastTelemetry: String = "STANDBY · IMU 零唤醒 · 待命中"

    @Volatile
    var lastGripState: LiveGripUiState = LiveGripUiState()

    fun post(message: String) {
        lastMessage = message
        val deliver: () -> Unit = { listener?.invoke(message) }
        if (Looper.myLooper() == Looper.getMainLooper()) deliver() else mainHandler.post(deliver)
    }

    fun postTelemetry(text: String) {
        lastTelemetry = text
        val deliver: () -> Unit = { telemetryListener?.invoke(text) }
        if (Looper.myLooper() == Looper.getMainLooper()) deliver() else mainHandler.post(deliver)
    }

    fun postGripState(state: LiveGripUiState) {
        lastGripState = state
        val deliver: () -> Unit = { gripStateListener?.invoke(state) }
        if (Looper.myLooper() == Looper.getMainLooper()) deliver() else mainHandler.post(deliver)
    }
}
