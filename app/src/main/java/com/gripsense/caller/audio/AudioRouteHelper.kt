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
                val commOk = if (enabled) {
                    val speaker = am.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    val ok = if (speaker != null) {
                        runCatching { am.setCommunicationDevice(speaker) }.getOrDefault(false)
                    } else {
                        false
                    }
                    runCatching { am.isSpeakerphoneOn = true }
                    ok
                } else {
                    val targetDevice = am.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                    }
                    val ok = if (targetDevice != null) {
                        runCatching { am.setCommunicationDevice(targetDevice) }.getOrDefault(false)
                    } else {
                        false
                    }
                    val clearedOrSet = if (ok) {
                        true
                    } else {
                        runCatching { am.clearCommunicationDevice(); true }.getOrDefault(false)
                    }
                    runCatching { am.isSpeakerphoneOn = false }
                    clearedOrSet
                }
                return commOk || am.isSpeakerphoneOn == enabled
            }
            if (am.mode != AudioManager.MODE_IN_CALL && am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
            }
            am.isSpeakerphoneOn = enabled
            am.isSpeakerphoneOn == enabled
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

    fun setMicrophoneMute(desiredMuted: Boolean): Pair<Boolean, Boolean> {
        return try {
            val am = audioManager ?: return Pair(false, false)
            am.isMicrophoneMute = desiredMuted
            val actual = am.isMicrophoneMute
            Pair(actual == desiredMuted, actual)
        } catch (_: Throwable) {
            Pair(false, isMicrophoneMuted())
        }
    }

    fun toggleMicrophoneMute(): Pair<Boolean, Boolean> {
        return try {
            val am = audioManager ?: return Pair(false, false)
            val next = !am.isMicrophoneMute
            setMicrophoneMute(next)
        } catch (_: Throwable) {
            Pair(false, isMicrophoneMuted())
        }
    }

    fun shouldUseMicMuteButton(bluetoothMicMuteModeEnabled: Boolean): Boolean {
        return bluetoothMicMuteModeEnabled && hasBluetoothCallDevice()
    }
}
