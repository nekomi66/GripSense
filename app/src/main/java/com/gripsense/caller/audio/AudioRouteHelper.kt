package com.gripsense.caller.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * 音频路由助手：检测蓝牙耳机/车机通话设备（SCO/HFP），并支持麦克风静音切换。
 */
class AudioRouteHelper(private val context: Context) {

    private val audioManager: AudioManager? =
        context.getSystemService(AudioManager::class.java)

    fun hasBluetoothCallDevice(): Boolean {
        val am = audioManager ?: return false
        return try {
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            outputs.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= 31 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET) ||
                    (Build.VERSION.SDK_INT >= 28 && it.type == AudioDeviceInfo.TYPE_HEARING_AID)
            }
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("DEPRECATION")
    fun isSpeakerOn(): Boolean {
        val am = audioManager ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= 31) {
                am.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || am.isSpeakerphoneOn
            } else {
                am.isSpeakerphoneOn
            }
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("DEPRECATION")
    fun setSpeakerOn(enabled: Boolean): Boolean {
        return try {
            val am = audioManager ?: return false
            if (Build.VERSION.SDK_INT >= 31) {
                if (enabled) {
                    val speaker = am.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speaker != null && am.setCommunicationDevice(speaker)) {
                        return true
                    }
                } else {
                    am.clearCommunicationDevice()
                }
            }
            if (am.mode != AudioManager.MODE_IN_CALL && am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
            }
            am.isSpeakerphoneOn = enabled
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun isMicrophoneMuted(): Boolean {
        return try {
            audioManager?.isMicrophoneMute == true
        } catch (_: Throwable) {
            false
        }
    }

    fun toggleMicrophoneMute(): Pair<Boolean, Boolean> {
        return try {
            val am = audioManager ?: return Pair(false, false)
            val next = !am.isMicrophoneMute
            am.isMicrophoneMute = next
            Pair(true, next)
        } catch (_: Throwable) {
            Pair(false, false)
        }
    }

    fun shouldUseMicMuteButton(bluetoothMicMuteModeEnabled: Boolean): Boolean {
        return bluetoothMicMuteModeEnabled && hasBluetoothCallDevice()
    }
}
