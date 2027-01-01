package com.gripsense.caller.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.core.content.FileProvider
import com.gripsense.caller.engine.PosturePrototypeModel
import com.gripsense.caller.overlay.CapsuleFormStyle
import com.gripsense.caller.overlay.CapsuleSkinPreset
import com.gripsense.caller.statemachine.HandSide
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 参数设置与个人校准数据存档 / 恢复 / 分享管理器。
 *
 * - 支持通过系统文件选择器（SAF）保存到用户指定的任意目录；
 * - 支持通过 FileProvider 一键分享配置文件给微信 / QQ / 网盘 / 邮件；
 * - 支持从任意 JSON 存档恢复全部外观/传感/实验功能设置及完整个人握姿校准模板。
 */
object ConfigBackupManager {

    private const val FORMAT_VERSION = 1
    private const val APP_MAGIC = "GripSense"
    private const val MAX_IMPORT_BYTES = 1024 * 1024 // 1MB 安全上限

    data class RestoreSummary(
        val settingsCount: Int,
        val calibrationRestored: Boolean,
        val leftTemplateCount: Int,
        val rightTemplateCount: Int,
        val sourceVersion: String,
        val sourceDevice: String
    )

    fun defaultBackupFileName(): String {
        val ts = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        return "GripSense-Config-$ts.json"
    }

    fun exportToJson(prefs: PrefsRepository, appVersionName: String): String {
        val root = JSONObject()
        root.put("app", APP_MAGIC)
        root.put("formatVersion", FORMAT_VERSION)
        root.put("appVersion", appVersionName)
        root.put("exportedAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(Date()))
        root.put("device", "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")

        val settings = JSONObject().apply {
            put("defaultRightHand", prefs.defaultSide == HandSide.RIGHT)
            put("edgeSafeInsetDp", prefs.edgeSafeInsetDp)
            put("palmYOffsetDp", prefs.palmYOffsetDp)
            put("followFingerInDemo", prefs.followFingerInDemo)
            put("handModelModeName", prefs.handModelModeName)
            put("uiStyleName", prefs.uiStyleName)
            put("materialModeName", prefs.materialModeName)
            put("capsuleFormStyle", prefs.capsuleFormStyle.prefValue)
            put("capsuleSkinPreset", prefs.capsuleSkinPreset.prefValue)
            put("capsuleCustomTintColor", prefs.capsuleCustomTintColor)
            put("capsuleOpacityPercent", prefs.capsuleOpacityPercent)
            put("capsuleButtonStyleName", prefs.capsuleButtonStyleName)
            put("capsuleShowHead", prefs.capsuleShowHead)
            put("landscapeHideCapsule", prefs.landscapeHideCapsule)
            put("capsuleSizeName", prefs.capsuleSizeName)
            put("capsuleCornerName", prefs.capsuleCornerName)
            put("capsuleEdgeName", prefs.capsuleEdgeName)
            put("capsuleShadowName", prefs.capsuleShadowName)
            put("capsuleAnimName", prefs.capsuleAnimName)
            put("capsulePositionName", prefs.capsulePositionName)
            put("capsuleBlurRadiusDp", prefs.capsuleBlurRadiusDp)
            put("capsuleCustomColorA", prefs.capsuleCustomColorA)
            put("capsuleCustomColorB", prefs.capsuleCustomColorB)
            put("capsuleCustomGlow", prefs.capsuleCustomGlow)
            put("responseSensitivity", prefs.responseSensitivity)
            put("alwaysOnSensorEnabled", prefs.alwaysOnSensorEnabled)
            put("privacyRedactEnabled", prefs.privacyRedactEnabled)
            put("bluetoothMicMuteMode", prefs.bluetoothMicMuteMode)
            put("telemetryEnabled", prefs.telemetryEnabled)
            put("autoAvoidCameraGame", prefs.autoAvoidCameraGame)
            put("voipWechatEnabled", prefs.voipWechatEnabled)
            put("cloneAppSupportEnabled", prefs.cloneAppSupportEnabled)
            put("voipAccessibilityAssistEnabled", prefs.voipAccessibilityAssistEnabled)
            put("autoUpdateCheckEnabled", prefs.autoUpdateCheckEnabled)
            put("autoUpdateIntervalMinutes", prefs.autoUpdateIntervalMinutes)
            put("leftHotYRatio", prefs.hotYRatio(HandSide.LEFT).toDouble())
            put("rightHotYRatio", prefs.hotYRatio(HandSide.RIGHT).toDouble())
            val blArr = JSONArray()
            for (pkg in prefs.blacklistPackages.sorted()) blArr.put(pkg)
            put("blacklistPackages", blArr)
        }
        root.put("settings", settings)

        val proto = prefs.loadPosturePrototypes()
        val calibration = JSONObject().apply {
            put("calibrationDone", prefs.calibrationDone)
            put("imuPolaritySign", prefs.imuPolaritySign.toDouble())
            put("gravityRollBiasRad", prefs.gravityRollBiasRad.toDouble())
            put("gravityPolaritySign", prefs.gravityPolaritySign.toDouble())
            put("gravityMidpointLearned", prefs.gravityMidpointLearned)
            put("gravityMidpointRad", prefs.gravityMidpointRad.toDouble())
            put("gravityMidpointSign", prefs.gravityMidpointSign.toDouble())
            put("touchTransformText", prefs.touchTransformText ?: JSONObject.NULL)
            put("protoLeftRoll", proto.leftRoll.toDouble())
            put("protoLeftPitch", proto.leftPitch.toDouble())
            put("protoRightRoll", proto.rightRoll.toDouble())
            put("protoRightPitch", proto.rightPitch.toDouble())
            put("protoLeftWeight", proto.leftWeight.toDouble())
            put("protoRightWeight", proto.rightWeight.toDouble())
            put("protoLeftSamplesData", proto.leftSamplesData)
            put("protoRightSamplesData", proto.rightSamplesData)
        }
        root.put("calibration", calibration)
        return root.toString(2)
    }

    fun importFromJson(rawJson: String, prefs: PrefsRepository): RestoreSummary {
        val root = JSONObject(rawJson)
        val appTag = if (root.isNull("app")) "" else root.optString("app", "")
        if (appTag.isNotEmpty() && appTag != APP_MAGIC) {
            throw IllegalArgumentException("不是有效的 GripSense 配置文件（app=$appTag）")
        }
        val settingsObj = root.optJSONObject("settings")
        val calibObj = root.optJSONObject("calibration")
        if (settingsObj == null && calibObj == null) {
            throw IllegalArgumentException("配置文件缺少 settings 或 calibration 数据段")
        }

        var restoredCount = 0
        if (settingsObj != null) {
            if (settingsObj.has("defaultRightHand")) {
                prefs.defaultSide = if (settingsObj.optBoolean("defaultRightHand", true)) HandSide.RIGHT else HandSide.LEFT
                restoredCount++
            }
            if (settingsObj.has("edgeSafeInsetDp")) {
                prefs.edgeSafeInsetDp = settingsObj.optInt("edgeSafeInsetDp", 0)
                restoredCount++
            }
            if (settingsObj.has("palmYOffsetDp")) {
                prefs.palmYOffsetDp = settingsObj.optInt("palmYOffsetDp", 48)
                restoredCount++
            }
            if (settingsObj.has("followFingerInDemo")) {
                prefs.followFingerInDemo = settingsObj.optBoolean("followFingerInDemo", false)
                restoredCount++
            }
            if (settingsObj.has("handModelModeName") && !settingsObj.isNull("handModelModeName")) {
                prefs.handModelModeName = settingsObj.optString("handModelModeName", "LING_SEQ")
                restoredCount++
            }
            if (settingsObj.has("uiStyleName") && !settingsObj.isNull("uiStyleName")) {
                prefs.uiStyleName = settingsObj.optString("uiStyleName", "original")
                restoredCount++
            }
            if (settingsObj.has("materialModeName") && !settingsObj.isNull("materialModeName")) {
                prefs.materialModeName = settingsObj.optString("materialModeName", "SYSTEM_BLUR")
                restoredCount++
            }
            if (settingsObj.has("capsuleFormStyle") && !settingsObj.isNull("capsuleFormStyle")) {
                prefs.capsuleFormStyle = CapsuleFormStyle.fromPref(settingsObj.optString("capsuleFormStyle"))
                restoredCount++
            }
            if (settingsObj.has("capsuleSkinPreset") && !settingsObj.isNull("capsuleSkinPreset")) {
                prefs.capsuleSkinPreset = CapsuleSkinPreset.fromPref(settingsObj.optString("capsuleSkinPreset"))
                restoredCount++
            }
            if (settingsObj.has("capsuleCustomTintColor")) {
                prefs.capsuleCustomTintColor = settingsObj.optInt("capsuleCustomTintColor", CapsuleSkinPreset.CUSTOM.previewHex)
                restoredCount++
            }
            if (settingsObj.has("capsuleOpacityPercent")) {
                prefs.capsuleOpacityPercent = settingsObj.optInt("capsuleOpacityPercent", 100)
                restoredCount++
            }
            if (settingsObj.has("capsuleButtonStyleName") && !settingsObj.isNull("capsuleButtonStyleName")) {
                prefs.capsuleButtonStyleName = settingsObj.optString("capsuleButtonStyleName", "FILL")
                restoredCount++
            }
            if (settingsObj.has("capsuleShowHead")) {
                prefs.capsuleShowHead = settingsObj.optBoolean("capsuleShowHead", true)
                restoredCount++
            }
            if (settingsObj.has("landscapeHideCapsule")) {
                prefs.landscapeHideCapsule = settingsObj.optBoolean("landscapeHideCapsule", false)
                restoredCount++
            }
            if (settingsObj.has("capsuleSizeName") && !settingsObj.isNull("capsuleSizeName")) {
                prefs.capsuleSizeName = settingsObj.optString("capsuleSizeName", "M")
                restoredCount++
            }
            if (settingsObj.has("capsuleCornerName") && !settingsObj.isNull("capsuleCornerName")) {
                prefs.capsuleCornerName = settingsObj.optString("capsuleCornerName", "EDGE")
                restoredCount++
            }
            if (settingsObj.has("capsuleEdgeName") && !settingsObj.isNull("capsuleEdgeName")) {
                prefs.capsuleEdgeName = settingsObj.optString("capsuleEdgeName", "STD")
                restoredCount++
            }
            if (settingsObj.has("capsuleShadowName") && !settingsObj.isNull("capsuleShadowName")) {
                prefs.capsuleShadowName = settingsObj.optString("capsuleShadowName", "STD")
                restoredCount++
            }
            if (settingsObj.has("capsuleAnimName") && !settingsObj.isNull("capsuleAnimName")) {
                prefs.capsuleAnimName = settingsObj.optString("capsuleAnimName", "SLIDE")
                restoredCount++
            }
            if (settingsObj.has("capsulePositionName") && !settingsObj.isNull("capsulePositionName")) {
                prefs.capsulePositionName = settingsObj.optString("capsulePositionName", "MID")
                restoredCount++
            }
            if (settingsObj.has("capsuleBlurRadiusDp")) {
                prefs.capsuleBlurRadiusDp = settingsObj.optInt("capsuleBlurRadiusDp", 24)
                restoredCount++
            }
            if (settingsObj.has("capsuleCustomColorA")) {
                prefs.capsuleCustomColorA = settingsObj.optInt("capsuleCustomColorA", 0xFF38BDF8.toInt())
                restoredCount++
            }
            if (settingsObj.has("capsuleCustomColorB")) {
                prefs.capsuleCustomColorB = settingsObj.optInt("capsuleCustomColorB", 0xFF0369A1.toInt())
                restoredCount++
            }
            if (settingsObj.has("capsuleCustomGlow")) {
                prefs.capsuleCustomGlow = settingsObj.optInt("capsuleCustomGlow", 0xFFBAE6FD.toInt())
                restoredCount++
            }
            if (settingsObj.has("responseSensitivity")) {
                prefs.responseSensitivity = settingsObj.optInt("responseSensitivity", 50)
                restoredCount++
            }
            if (settingsObj.has("alwaysOnSensorEnabled")) {
                prefs.alwaysOnSensorEnabled = settingsObj.optBoolean("alwaysOnSensorEnabled", false)
                restoredCount++
            }
            if (settingsObj.has("privacyRedactEnabled")) {
                prefs.privacyRedactEnabled = settingsObj.optBoolean("privacyRedactEnabled", true)
                restoredCount++
            }
            if (settingsObj.has("bluetoothMicMuteMode")) {
                prefs.bluetoothMicMuteMode = settingsObj.optBoolean("bluetoothMicMuteMode", true)
                restoredCount++
            }
            if (settingsObj.has("telemetryEnabled")) {
                prefs.telemetryEnabled = settingsObj.optBoolean("telemetryEnabled", false)
                restoredCount++
            }
            if (settingsObj.has("autoAvoidCameraGame")) {
                prefs.autoAvoidCameraGame = settingsObj.optBoolean("autoAvoidCameraGame", false)
                restoredCount++
            }
            if (settingsObj.has("voipWechatEnabled")) {
                prefs.voipWechatEnabled = settingsObj.optBoolean("voipWechatEnabled", true)
                restoredCount++
            }
            if (settingsObj.has("cloneAppSupportEnabled")) {
                prefs.cloneAppSupportEnabled = settingsObj.optBoolean("cloneAppSupportEnabled", true)
                restoredCount++
            }
            if (settingsObj.has("voipAccessibilityAssistEnabled")) {
                prefs.voipAccessibilityAssistEnabled = settingsObj.optBoolean("voipAccessibilityAssistEnabled", false)
                restoredCount++
            }
            if (settingsObj.has("autoUpdateCheckEnabled")) {
                prefs.autoUpdateCheckEnabled = settingsObj.optBoolean("autoUpdateCheckEnabled", true)
                restoredCount++
            }
            if (settingsObj.has("autoUpdateIntervalMinutes")) {
                prefs.autoUpdateIntervalMinutes = settingsObj.optInt("autoUpdateIntervalMinutes", PrefsRepository.DEFAULT_AUTO_UPDATE_INTERVAL_MINUTES)
                restoredCount++
            }
            if (settingsObj.has("leftHotYRatio")) {
                val v = settingsObj.optDouble("leftHotYRatio", 0.62).toFloat()
                if (v.isFinite()) {
                    prefs.setHotYRatio(HandSide.LEFT, v)
                    restoredCount++
                }
            }
            if (settingsObj.has("rightHotYRatio")) {
                val v = settingsObj.optDouble("rightHotYRatio", 0.62).toFloat()
                if (v.isFinite()) {
                    prefs.setHotYRatio(HandSide.RIGHT, v)
                    restoredCount++
                }
            }
            val blArr = settingsObj.optJSONArray("blacklistPackages")
            if (blArr != null) {
                val set = LinkedHashSet<String>()
                for (i in 0 until blArr.length()) {
                    val item = blArr.optString(i, "").trim()
                    if (item.isNotEmpty()) set.add(item)
                }
                prefs.blacklistPackages = set
                restoredCount++
            }
        }

        var calibRestored = false
        var leftCount = 0
        var rightCount = 0
        if (calibObj != null) {
            if (calibObj.has("calibrationDone")) {
                prefs.calibrationDone = calibObj.optBoolean("calibrationDone", false)
            }
            if (calibObj.has("imuPolaritySign")) {
                val v = calibObj.optDouble("imuPolaritySign", 1.0).toFloat()
                if (v.isFinite()) prefs.imuPolaritySign = v
            }
            if (calibObj.has("gravityRollBiasRad")) {
                val v = calibObj.optDouble("gravityRollBiasRad", 0.0).toFloat()
                if (v.isFinite()) prefs.gravityRollBiasRad = v
            }
            if (calibObj.has("gravityPolaritySign")) {
                val v = calibObj.optDouble("gravityPolaritySign", 1.0).toFloat()
                if (v.isFinite()) prefs.gravityPolaritySign = v
            }
            if (calibObj.has("gravityMidpointLearned")) {
                val learned = calibObj.optBoolean("gravityMidpointLearned", false)
                val midRad = calibObj.optDouble("gravityMidpointRad", 0.0).toFloat()
                val sign = calibObj.optDouble("gravityMidpointSign", 1.0).toFloat()
                if (learned && midRad.isFinite() && sign.isFinite()) {
                    prefs.saveGravityMidpoint(midRad, sign)
                } else {
                    prefs.gravityMidpointLearned = false
                }
            }
            if (calibObj.has("touchTransformText")) {
                prefs.touchTransformText = if (calibObj.isNull("touchTransformText")) {
                    null
                } else {
                    calibObj.optString("touchTransformText", "").takeIf { it.isNotBlank() }
                }
            }
            val lSamples = if (calibObj.isNull("protoLeftSamplesData")) "" else calibObj.optString("protoLeftSamplesData", "")
            val rSamples = if (calibObj.isNull("protoRightSamplesData")) "" else calibObj.optString("protoRightSamplesData", "")
            val snap = PosturePrototypeModel.PrototypeSnapshot(
                leftRoll = calibObj.optDouble("protoLeftRoll", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
                leftPitch = calibObj.optDouble("protoLeftPitch", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
                rightRoll = calibObj.optDouble("protoRightRoll", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
                rightPitch = calibObj.optDouble("protoRightPitch", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
                leftWeight = calibObj.optDouble("protoLeftWeight", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
                rightWeight = calibObj.optDouble("protoRightWeight", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
                leftSamplesData = lSamples,
                rightSamplesData = rSamples
            )
            prefs.savePosturePrototypes(snap)
            leftCount = if (lSamples.isBlank()) 0 else lSamples.split(';').count { it.isNotBlank() }
            rightCount = if (rSamples.isBlank()) 0 else rSamples.split(';').count { it.isNotBlank() }
            calibRestored = true
        }

        val srcVersion = if (root.isNull("appVersion")) "" else root.optString("appVersion", "")
        val srcDevice = if (root.isNull("device")) "" else root.optString("device", "")
        return RestoreSummary(
            settingsCount = restoredCount,
            calibrationRestored = calibRestored,
            leftTemplateCount = leftCount,
            rightTemplateCount = rightCount,
            sourceVersion = srcVersion,
            sourceDevice = srcDevice
        )
    }

    private val ioPool = java.util.concurrent.Executors.newCachedThreadPool { r ->
        Thread(r, "gripsense-backup-io").apply { isDaemon = true }
    }

    fun writeToUri(context: Context, uri: Uri, json: String): Boolean {
        val appCtx = context.applicationContext ?: context
        val bytes = json.toByteArray(Charsets.UTF_8)
        val future = ioPool.submit<Boolean> {
            try {
                // 优先使用标准 "w" 模式，避免部分国产 ROM 的 DocumentsProvider 在 "wt" 模式下发生 Binder 挂起/卡死
                val os = try {
                    appCtx.contentResolver.openOutputStream(uri, "w")
                } catch (_: Throwable) {
                    appCtx.contentResolver.openOutputStream(uri)
                } ?: return@submit false
                os.use { stream ->
                    stream.write(bytes)
                    stream.flush()
                }
                true
            } catch (_: Throwable) {
                false
            }
        }
        return try {
            future.get(8L, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Throwable) {
            future.cancel(true)
            false
        }
    }

    fun readFromUri(context: Context, uri: Uri): String? {
        val appCtx = context.applicationContext ?: context
        val future = ioPool.submit<String?> {
            try {
                appCtx.contentResolver.openInputStream(uri)?.use { ins ->
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = ins.read(chunk)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_IMPORT_BYTES) return@submit null
                        buf.write(chunk, 0, n)
                    }
                    String(buf.toByteArray(), Charsets.UTF_8)
                }
            } catch (_: Throwable) {
                null
            }
        }
        return try {
            future.get(8L, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Throwable) {
            future.cancel(true)
            null
        }
    }

    fun createShareIntent(context: Context, json: String): Intent? {
        return try {
            val appCtx = context.applicationContext ?: context
            val dir = appCtx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return null
            if (!dir.exists()) dir.mkdirs()
            // 清理旧的临时备份文件，避免堆积
            dir.listFiles { f -> f.isFile && f.name.startsWith("GripSense-Config-") && f.name.endsWith(".json") }
                ?.forEach { runCatching { it.delete() } }
            val outFile = File(dir, defaultBackupFileName())
            outFile.writeText(json, Charsets.UTF_8)
            val contentUri = FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.files", outFile)
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, contentUri)
                putExtra(Intent.EXTRA_SUBJECT, "GripSense 配置与校准存档")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            Intent.createChooser(sendIntent, "分享 GripSense 配置文件")
        } catch (_: Throwable) {
            null
        }
    }
}
