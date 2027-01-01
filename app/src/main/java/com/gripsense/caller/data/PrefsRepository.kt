package com.gripsense.caller.data

import android.content.Context
import com.gripsense.caller.statemachine.HandSide
import com.gripsense.caller.util.ScreenMetricsUtil

class PrefsRepository(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        migrateLegacyLearnedCachesIfNeeded()
    }

    /**
     * 算法大版本升级时一次性清理旧版自学习缓存（握姿原型、重力中点、坐标自动翻转、动态 IMU 极性）。
     * 旧版本存在把左手滚转写进右手模板、把 X 轴误标为反相并持久化的问题；不清除会导致换新算法仍被旧毒数据带偏。
     * 用户手动设置的默认弹出侧、左右热区高度、材质等偏好全部保留。
     */
    private fun migrateLegacyLearnedCachesIfNeeded() {
        synchronized(MIGRATION_LOCK) {
            val ver = prefs.getInt(KEY_ALGO_MODEL_VERSION, 0)
            if (ver < CURRENT_ALGO_MODEL_VERSION) {
                prefs.edit()
                    .remove("proto_l_roll").remove("proto_l_pitch")
                    .remove("proto_r_roll").remove("proto_r_pitch")
                    .remove("proto_l_w").remove("proto_r_w")
                    .remove(KEY_PROTO_L_SAMPLES).remove(KEY_PROTO_R_SAMPLES)
                    .putBoolean(KEY_GRAV_MID_LEARNED, false)
                    .remove(KEY_GRAV_MID_RAD)
                    .remove(KEY_GRAV_MID_SIGN)
                    .remove(KEY_GRAVITY_BIAS)
                    .remove(KEY_TOUCH_TRANSFORM)
                    .putFloat(KEY_IMU_POLARITY, 1f)
                    // v9：旧模板可能已被在线误标/手动切换污染，极性与校准完成标志一并重置，
                    // 升级后请重新做一次左右手校准（默认侧、材质等偏好保留）
                    .putFloat(KEY_GRAVITY_POLARITY, 1f)
                    .putBoolean(KEY_CALIBRATION_DONE, false)
                    .putInt(KEY_ALGO_MODEL_VERSION, CURRENT_ALGO_MODEL_VERSION)
                    .apply()
            }
        }
    }

    var defaultSide: HandSide
        get() = if (prefs.getBoolean(KEY_DEFAULT_RIGHT, true)) HandSide.RIGHT else HandSide.LEFT
        set(value) {
            prefs.edit().putBoolean(KEY_DEFAULT_RIGHT, value == HandSide.RIGHT).apply()
        }

    var edgeSafeInsetDp: Int
        get() = prefs.getInt(KEY_EDGE_INSET_DP, 0).coerceIn(0, 6)
        set(value) {
            prefs.edit().putInt(KEY_EDGE_INSET_DP, value.coerceIn(0, 6)).apply()
        }

    var followFingerInDemo: Boolean
        get() = prefs.getBoolean(KEY_FOLLOW_FINGER, false)
        set(value) {
            prefs.edit().putBoolean(KEY_FOLLOW_FINGER, value).apply()
        }

    /**
     * 左右手识别模型选择：LING_SEQ / BLEND / CLASSIC，见 engine.HandModelMode。
     * 升级一次性迁移：本版本首次读取时，把旧默认 BLEND 与已淘汰的 NEW_LR（以及历史 CLASSIC）统一切到 LING_SEQ；
     * 迁移标记写入后，用户后续手动选择的模式不再被强制覆盖。
     */
    /** 页面风格："original"（原风格，默认）/ "fresh"（新风格）。 */
    /** 个人训练数据采集开关（默认关闭，用户显式开启后才记录）。 */
    var trainingCaptureEnabled: Boolean
        get() = prefs.getBoolean(KEY_TRAINING_CAPTURE_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_TRAINING_CAPTURE_ENABLED, value).apply()
        }

    /** 当前个人训练数据采集的手标签："left" 或 "right"。 */
    var trainingCaptureLabel: String
        get() = if (prefs.getString(KEY_TRAINING_CAPTURE_LABEL, "left") == "right") "right" else "left"
        set(value) {
            prefs.edit().putString(KEY_TRAINING_CAPTURE_LABEL, if (value == "right") "right" else "left").apply()
        }

    var uiStyleName: String
        get() {
            // 融合版：Apple 外观（新风格）为默认；旧用户已保存的 original 仍尊重
            val raw = prefs.getString(KEY_UI_STYLE_NAME, "fresh") ?: "fresh"
            return if (raw == "fresh" || raw == "style1" || raw == "harmony") "fresh" else "original"
        }
        set(value) {
            prefs.edit().putString(KEY_UI_STYLE_NAME, value).apply()
        }

    var handModelModeName: String
        get() {
            if (!prefs.getBoolean(KEY_HAND_MODEL_MODE_LINGSEQ_MIGRATED, false)) {
                prefs.edit()
                    .putString(KEY_HAND_MODEL_MODE, "LING_SEQ")
                    .putBoolean(KEY_HAND_MODEL_MODE_LINGSEQ_MIGRATED, true)
                    .apply()
                return "LING_SEQ"
            }
            return prefs.getString(KEY_HAND_MODEL_MODE, "LING_SEQ") ?: "LING_SEQ"
        }
        set(value) {
            prefs.edit()
                .putString(KEY_HAND_MODEL_MODE, value)
                .putBoolean(KEY_HAND_MODEL_MODE_LINGSEQ_MIGRATED, true)
                .apply()
        }

    var materialModeName: String
        get() = prefs.getString(KEY_MATERIAL_MODE, "SYSTEM_BLUR") ?: "SYSTEM_BLUR"
        set(value) {
            prefs.edit().putString(KEY_MATERIAL_MODE, value).apply()
        }

    var layoutModeB: Boolean
        get() = capsuleFormStyle == com.gripsense.caller.overlay.CapsuleFormStyle.BUBBLE_SLIM
        set(value) {
            capsuleFormStyle = if (value) {
                com.gripsense.caller.overlay.CapsuleFormStyle.BUBBLE_SLIM
            } else {
                com.gripsense.caller.overlay.CapsuleFormStyle.CLASSIC_BUTTONS
            }
        }

    var capsuleFormStyle: com.gripsense.caller.overlay.CapsuleFormStyle
        get() = com.gripsense.caller.overlay.CapsuleFormStyle.fromPref(
            prefs.getString(KEY_CAPSULE_FORM_STYLE, null),
            legacyLayoutModeB = prefs.getBoolean(KEY_LAYOUT_B, false)
        )
        set(value) {
            prefs.edit()
                .putString(KEY_CAPSULE_FORM_STYLE, value.prefValue)
                .putBoolean(KEY_LAYOUT_B, value == com.gripsense.caller.overlay.CapsuleFormStyle.BUBBLE_SLIM)
                .apply()
        }

    var capsuleSkinPreset: com.gripsense.caller.overlay.CapsuleSkinPreset
        get() = com.gripsense.caller.overlay.CapsuleSkinPreset.fromPref(
            prefs.getString(KEY_CAPSULE_SKIN_PRESET, com.gripsense.caller.overlay.CapsuleSkinPreset.OBSIDIAN.name)
        )
        set(value) {
            prefs.edit().putString(KEY_CAPSULE_SKIN_PRESET, value.name).apply()
        }

    /** 自定义皮肤主色 A（兼容旧键 capsule_custom_tint，读取时回退旧键）。 */
    var capsuleCustomColorA: Int
        get() = if (prefs.contains(KEY_CAPSULE_CUSTOM_COLOR_A)) {
            prefs.getInt(KEY_CAPSULE_CUSTOM_COLOR_A, 0xFF38BDF8.toInt())
        } else {
            prefs.getInt(KEY_CAPSULE_CUSTOM_TINT, 0xFF38BDF8.toInt())
        }
        set(value) {
            prefs.edit().putInt(KEY_CAPSULE_CUSTOM_COLOR_A, value).apply()
        }

    /** 旧属性名保留为别名：老代码（色板、HEX 弹窗）只设这个字段，仍写入主色 A。 */
    var capsuleCustomTintColor: Int
        get() = capsuleCustomColorA
        set(value) {
            capsuleCustomColorA = value
        }

    /** 自定义皮肤辅色 B（渐变第二色）。 */
    var capsuleCustomColorB: Int
        get() = prefs.getInt(KEY_CAPSULE_CUSTOM_COLOR_B, 0xFF0369A1.toInt())
        set(value) {
            prefs.edit().putInt(KEY_CAPSULE_CUSTOM_COLOR_B, value).apply()
        }

    /** 自定义皮肤内发光色。 */
    var capsuleCustomGlow: Int
        get() = prefs.getInt(KEY_CAPSULE_CUSTOM_GLOW, 0xFFBAE6FD.toInt())
        set(value) {
            prefs.edit().putInt(KEY_CAPSULE_CUSTOM_GLOW, value).apply()
        }

    /** 尺寸档位：S（紧凑，0.88）× M（标准，1.00）× L（大，1.14）。 */
    var capsuleSizeName: String
        get() = prefs.getString(KEY_CAPSULE_SIZE, "M") ?: "M"
        set(value) {
            prefs.edit().putString(KEY_CAPSULE_SIZE, value).apply()
        }

    /** 圆角：EDGE（贴边，默认）/ ROUND（圆润 24dp）/ PILL（全圆）。 */
    var capsuleCornerName: String
        get() = prefs.getString(KEY_CAPSULE_CORNER, "EDGE") ?: "EDGE"
        set(value) {
            prefs.edit().putString(KEY_CAPSULE_CORNER, value).apply()
        }

    /** 高光边框：OFF（关闭）/ STD（标准，默认）/ STRONG（强）。 */
    var capsuleEdgeName: String
        get() = prefs.getString(KEY_CAPSULE_EDGE, "STD") ?: "STD"
        set(value) {
            prefs.edit().putString(KEY_CAPSULE_EDGE, value).apply()
        }

    /** 投影：OFF（关闭）/ STD（标准，默认）/ STRONG（强）。 */
    var capsuleShadowName: String
        get() = prefs.getString(KEY_CAPSULE_SHADOW, "STD") ?: "STD"
        set(value) {
            prefs.edit().putString(KEY_CAPSULE_SHADOW, value).apply()
        }

    /** 滑入动效：SLIDE（侧滑，默认）/ FADE（淡入）/ ZOOM（缩放）/ NONE（无）。 */
    var capsuleAnimName: String
        get() = prefs.getString(KEY_CAPSULE_ANIM, "SLIDE") ?: "SLIDE"
        set(value) {
            prefs.edit().putString(KEY_CAPSULE_ANIM, value).apply()
        }

    /** 纵向位置：MID（居中，默认）/ HIGH（偏高）/ LOW（偏低）。 */
    var capsulePositionName: String
        get() = prefs.getString(KEY_CAPSULE_POSITION, "MID") ?: "MID"
        set(value) {
            prefs.edit().putString(KEY_CAPSULE_POSITION, value).apply()
        }

    /** 系统背景模糊半径（dp，0–30；默认 24；0 表示不启用系统模糊）。 */
    var capsuleBlurRadiusDp: Int
        get() = prefs.getInt(KEY_CAPSULE_BLUR_RADIUS, 24).coerceIn(0, 30)
        set(value) {
            prefs.edit().putInt(KEY_CAPSULE_BLUR_RADIUS, value.coerceIn(0, 30)).apply()
        }

    var capsuleOpacityPercent: Int
        get() = prefs.getInt(KEY_CAPSULE_OPACITY_PERCENT, 100).coerceIn(30, 100)
        set(value) {
            prefs.edit().putInt(KEY_CAPSULE_OPACITY_PERCENT, value.coerceIn(30, 100)).apply()
        }

    /** 胶囊按键填充方式：FILL（实心，默认）/ OUTLINE（描边）/ SOFT（柔和）。 */
    var capsuleButtonStyleName: String
        get() = prefs.getString(KEY_CAPSULE_BUTTON_STYLE, "FILL") ?: "FILL"
        set(value) {
            prefs.edit().putString(KEY_CAPSULE_BUTTON_STYLE, value).apply()
        }

    /** 是否显示来电信息（姓名 / 副标题 / 号码 / 分隔线），默认开；关闭后只保留头像与按键。 */
    var capsuleShowHead: Boolean
        get() = prefs.getBoolean(KEY_CAPSULE_SHOW_HEAD, true)
        set(value) {
            prefs.edit().putBoolean(KEY_CAPSULE_SHOW_HEAD, value).apply()
        }

    /** 横屏时不显示胶囊（默认关）：只抑制来电弹出，不影响已接通的通话面板与握姿门限。 */
    var landscapeHideCapsule: Boolean
        get() = prefs.getBoolean(KEY_LANDSCAPE_HIDE_CAPSULE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_LANDSCAPE_HIDE_CAPSULE, value).apply()
        }

    var responseSensitivity: Int
        get() = prefs.getInt(KEY_RESPONSE_SENSITIVITY, 50).coerceIn(0, 100)
        set(value) {
            prefs.edit().putInt(KEY_RESPONSE_SENSITIVITY, value.coerceIn(0, 100)).apply()
        }

    var alwaysOnSensorEnabled: Boolean
        get() = prefs.getBoolean(KEY_ALWAYS_ON_SENSOR, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ALWAYS_ON_SENSOR, value).apply()
        }

    fun readCapsuleAppearance(blurActive: Boolean): com.gripsense.caller.overlay.CapsuleAppearance {
        val customA = capsuleCustomColorA
        return com.gripsense.caller.overlay.CapsuleAppearance(
            formStyle = capsuleFormStyle,
            materialMode = com.gripsense.caller.overlay.CapsuleMaterialMode.fromName(materialModeName),
            skinPreset = capsuleSkinPreset,
            customTintColor = customA,
            opacityPercent = capsuleOpacityPercent,
            blurActive = blurActive,
            buttonStyle = com.gripsense.caller.overlay.CapsuleButtonStyle.fromPref(capsuleButtonStyleName),
            showHead = capsuleShowHead,
            sizePreset = com.gripsense.caller.overlay.CapsuleSizePreset.fromPref(capsuleSizeName),
            cornerStyle = com.gripsense.caller.overlay.CapsuleCornerStyle.fromPref(capsuleCornerName),
            edgeStyle = com.gripsense.caller.overlay.CapsuleEdgeStyle.fromPref(capsuleEdgeName),
            shadowStyle = com.gripsense.caller.overlay.CapsuleShadowStyle.fromPref(capsuleShadowName),
            animStyle = com.gripsense.caller.overlay.CapsuleAnimStyle.fromPref(capsuleAnimName),
            positionPreset = com.gripsense.caller.overlay.CapsulePositionPreset.fromPref(capsulePositionName),
            blurRadiusDp = capsuleBlurRadiusDp,
            customColorA = customA,
            customColorB = capsuleCustomColorB,
            customGlow = capsuleCustomGlow
        )
    }

    var privacyRedactEnabled: Boolean
        get() = prefs.getBoolean(KEY_PRIVACY_REDACT, true)
        set(value) {
            prefs.edit().putBoolean(KEY_PRIVACY_REDACT, value).apply()
        }

    var bluetoothMicMuteMode: Boolean
        get() = prefs.getBoolean(KEY_BT_MIC_MODE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_BT_MIC_MODE, value).apply()
        }

    var telemetryEnabled: Boolean
        get() = prefs.getBoolean(KEY_TELEMETRY, false)
        set(value) {
            prefs.edit().putBoolean(KEY_TELEMETRY, value).apply()
        }

    var palmYOffsetDp: Int
        get() = prefs.getInt(KEY_PALM_Y_OFFSET, 48).coerceIn(40, 60)
        set(value) {
            prefs.edit().putInt(KEY_PALM_Y_OFFSET, value.coerceIn(40, 60)).apply()
        }

    var autoAvoidCameraGame: Boolean
        get() = prefs.getBoolean(KEY_AUTO_AVOID_CAMERA, false)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_AVOID_CAMERA, value).apply()
        }

    /** 实验功能：微信/第三方 VoIP 语音与视频来电联动（默认关闭，需手动开启；关闭时仅接管系统电话） */
    var voipWechatEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOIP_WECHAT_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_VOIP_WECHAT_ENABLED, value).apply()
        }

    /** 实验功能：微信/应用分身来电识别（默认关闭，需手动开启） */
    var cloneAppSupportEnabled: Boolean
        get() = prefs.getBoolean(KEY_CLONE_APP_SUPPORT_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_CLONE_APP_SUPPORT_ENABLED, value).apply()
        }

    /** 实验功能：微信/VoIP 无障碍自动识别屏幕按钮接听/挂断（默认关闭，即使 Shizuku 一键补齐也不自动开启） */
    var voipAccessibilityAssistEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOIP_A11Y_ASSIST_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_VOIP_A11Y_ASSIST_ENABLED, value).apply()
        }

    var blacklistPackages: MutableSet<String>
        get() = HashSet(prefs.getStringSet(KEY_BLACKLIST, emptySet()) ?: emptySet())
        set(value) {
            prefs.edit().putStringSet(KEY_BLACKLIST, HashSet(value)).apply()
        }

    var imuPolaritySign: Float
        get() = prefs.getFloat(KEY_IMU_POLARITY, 1f)
        set(value) {
            prefs.edit().putFloat(KEY_IMU_POLARITY, if (value < 0f) -1f else 1f).apply()
        }

    var gravityRollBiasRad: Float
        get() = prefs.getFloat(KEY_GRAVITY_BIAS, 0f)
        set(value) {
            prefs.edit().putFloat(KEY_GRAVITY_BIAS, value).apply()
        }

    var gravityPolaritySign: Float
        get() = prefs.getFloat(KEY_GRAVITY_POLARITY, 1f)
        set(value) {
            prefs.edit().putFloat(KEY_GRAVITY_POLARITY, if (value < 0f) -1f else 1f).apply()
        }

    var gravityMidpointLearned: Boolean
        get() = prefs.getBoolean(KEY_GRAV_MID_LEARNED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_GRAV_MID_LEARNED, value).apply()
        }

    var gravityMidpointRad: Float
        get() = prefs.getFloat(KEY_GRAV_MID_RAD, 0f)
        set(value) {
            prefs.edit().putFloat(KEY_GRAV_MID_RAD, value).apply()
        }

    var gravityMidpointSign: Float
        get() = prefs.getFloat(KEY_GRAV_MID_SIGN, 1f)
        set(value) {
            prefs.edit().putFloat(KEY_GRAV_MID_SIGN, if (value < 0f) -1f else 1f).apply()
        }

    var touchTransformText: String?
        get() = prefs.getString(KEY_TOUCH_TRANSFORM, null)
        set(value) {
            prefs.edit().putString(KEY_TOUCH_TRANSFORM, value).apply()
        }

    fun savePosturePrototypes(snap: com.gripsense.caller.engine.PosturePrototypeModel.PrototypeSnapshot) {
        prefs.edit()
            .putFloat("proto_l_roll", snap.leftRoll)
            .putFloat("proto_l_pitch", snap.leftPitch)
            .putFloat("proto_r_roll", snap.rightRoll)
            .putFloat("proto_r_pitch", snap.rightPitch)
            .putFloat("proto_l_w", snap.leftWeight)
            .putFloat("proto_r_w", snap.rightWeight)
            .putString(KEY_PROTO_L_SAMPLES, snap.leftSamplesData)
            .putString(KEY_PROTO_R_SAMPLES, snap.rightSamplesData)
            .apply()
    }

    fun loadPosturePrototypes(): com.gripsense.caller.engine.PosturePrototypeModel.PrototypeSnapshot {
        return com.gripsense.caller.engine.PosturePrototypeModel.PrototypeSnapshot(
            leftRoll = prefs.getFloat("proto_l_roll", 0f),
            leftPitch = prefs.getFloat("proto_l_pitch", 0f),
            rightRoll = prefs.getFloat("proto_r_roll", 0f),
            rightPitch = prefs.getFloat("proto_r_pitch", 0f),
            leftWeight = prefs.getFloat("proto_l_w", 0f),
            rightWeight = prefs.getFloat("proto_r_w", 0f),
            leftSamplesData = prefs.getString(KEY_PROTO_L_SAMPLES, "") ?: "",
            rightSamplesData = prefs.getString(KEY_PROTO_R_SAMPLES, "") ?: ""
        )
    }

    fun clearPosturePrototypes() {
        prefs.edit()
            .remove("proto_l_roll").remove("proto_l_pitch")
            .remove("proto_r_roll").remove("proto_r_pitch")
            .remove("proto_l_w").remove("proto_r_w")
            .remove(KEY_PROTO_L_SAMPLES).remove(KEY_PROTO_R_SAMPLES)
            .apply()
    }

    fun saveGravityMidpoint(midpointRad: Float, sign: Float) {
        prefs.edit()
            .putBoolean(KEY_GRAV_MID_LEARNED, true)
            .putFloat(KEY_GRAV_MID_RAD, midpointRad)
            .putFloat(KEY_GRAV_MID_SIGN, if (sign < 0f) -1f else 1f)
            .apply()
    }

    fun clearGravityMidpoint() {
        prefs.edit().putBoolean(KEY_GRAV_MID_LEARNED, false).remove(KEY_GRAV_MID_RAD).remove(KEY_GRAV_MID_SIGN).apply()
    }

    var shadowDecisionLogData: String?
        get() = prefs.getString("shadow_decision_log", null)
        set(value) {
            prefs.edit().putString("shadow_decision_log", value).apply()
        }

    var calibrationDone: Boolean
        get() = prefs.getBoolean(KEY_CALIBRATION_DONE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_CALIBRATION_DONE, value).apply()
        }

    // ==================== 云端更新与公告 ====================

    /** 是否开启自动检查更新（默认开启）。 */
    var autoUpdateCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_UPDATE_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_UPDATE_ENABLED, value).apply()
        }

    /** 自动检查更新间隔（分钟），默认 30 分钟，最低 30 分钟。 */
    var autoUpdateIntervalMinutes: Int
        get() = prefs.getInt(KEY_AUTO_UPDATE_INTERVAL_MINUTES, DEFAULT_AUTO_UPDATE_INTERVAL_MINUTES)
            .coerceAtLeast(MIN_AUTO_UPDATE_INTERVAL_MINUTES)
        set(value) {
            prefs.edit()
                .putInt(KEY_AUTO_UPDATE_INTERVAL_MINUTES, value.coerceAtLeast(MIN_AUTO_UPDATE_INTERVAL_MINUTES))
                .apply()
        }

    /** 上次成功/尝试检查更新的时间（毫秒）。 */
    var lastUpdateCheckAt: Long
        get() = prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_UPDATE_CHECK, value).apply()
        }

    /** 最近一次发现的可用更新（ReleaseUpdate JSON），用于下次启动直接展示横幅。 */
    var cachedUpdateJson: String?
        get() = prefs.getString(KEY_CACHED_UPDATE, null)
        set(value) {
            prefs.edit().putString(KEY_CACHED_UPDATE, value).apply()
        }

    /** 已看过的公告 ID 集合（按插入顺序持久化，超出 300 条时淘汰最早记录）。 */
    var seenAnnouncementIds: MutableSet<String>
        get() {
            val ordered = LinkedHashSet<String>()
            val raw = prefs.getString(KEY_SEEN_ANNOUNCEMENTS_ORDERED, null)
            if (raw != null) {
                try {
                    val arr = org.json.JSONArray(raw)
                    for (i in 0 until arr.length()) {
                        val id = arr.optString(i)
                        if (id.isNotEmpty()) ordered.add(id)
                    }
                    return ordered
                } catch (_: Throwable) {
                }
            }
            val legacy = try {
                prefs.getStringSet(KEY_SEEN_ANNOUNCEMENTS, emptySet())
            } catch (_: Throwable) {
                emptySet()
            }
            if (legacy != null) ordered.addAll(legacy)
            return ordered
        }
        set(value) {
            val keep = value.toList().takeLast(300)
            val arr = org.json.JSONArray()
            for (id in keep) arr.put(id)
            prefs.edit()
                .putString(KEY_SEEN_ANNOUNCEMENTS_ORDERED, arr.toString())
                .remove(KEY_SEEN_ANNOUNCEMENTS)
                .apply()
        }

    /** 最近一次拉到的公告原文，网络不可用时用于离线回显。 */
    var cachedAnnouncementsJson: String?
        get() = prefs.getString(KEY_CACHED_ANNOUNCEMENTS, null)
        set(value) {
            prefs.edit().putString(KEY_CACHED_ANNOUNCEMENTS, value).apply()
        }

    var pendingUpdateDownloadId: Long
        get() = prefs.getLong(KEY_PENDING_DOWNLOAD_ID, 0L)
        set(value) {
            prefs.edit().putLong(KEY_PENDING_DOWNLOAD_ID, value).apply()
        }

    var pendingUpdateFileName: String?
        get() = prefs.getString(KEY_PENDING_DOWNLOAD_FILE, null)
        set(value) {
            prefs.edit().putString(KEY_PENDING_DOWNLOAD_FILE, value).apply()
        }

    var pendingUpdateSha: String?
        get() = prefs.getString(KEY_PENDING_DOWNLOAD_SHA, null)
        set(value) {
            prefs.edit().putString(KEY_PENDING_DOWNLOAD_SHA, value).apply()
        }

    var pendingUpdateVersionCode: Long
        get() = prefs.getLong(KEY_PENDING_DOWNLOAD_VERSION_CODE, 0L)
        set(value) {
            prefs.edit().putLong(KEY_PENDING_DOWNLOAD_VERSION_CODE, value).apply()
        }

    /** Cloudflare 加速下载失败时改走 GitHub 直连的备用地址。 */
    var pendingUpdateMirrorUrl: String?
        get() = prefs.getString(KEY_PENDING_DOWNLOAD_MIRROR_URL, null)
        set(value) {
            prefs.edit().putString(KEY_PENDING_DOWNLOAD_MIRROR_URL, value).apply()
        }

    fun hotYRatio(side: HandSide): Float {
        val key = if (side.isLeft) KEY_LEFT_HOT_Y else KEY_RIGHT_HOT_Y
        return ScreenMetricsUtil.clampTargetRatio(prefs.getFloat(key, DEFAULT_HOT_Y_RATIO))
    }

    fun setHotYRatio(side: HandSide, ratio: Float) {
        val key = if (side.isLeft) KEY_LEFT_HOT_Y else KEY_RIGHT_HOT_Y
        prefs.edit().putFloat(key, ScreenMetricsUtil.clampTargetRatio(ratio)).apply()
    }

    fun learnYRatio(side: HandSide, observedRatio: Float) {
        val old = hotYRatio(side)
        val clampedObserved = ScreenMetricsUtil.clampTargetRatio(observedRatio)
        val blended = old * (1f - SELF_LEARN_WEIGHT) + clampedObserved * SELF_LEARN_WEIGHT
        setHotYRatio(side, blended)
    }

    fun saveCalibration(
        leftRatio: Float,
        rightRatio: Float,
        imuPolarity: Float,
        gravityBiasRad: Float,
        gravityPolarity: Float
    ) {
        prefs.edit()
            .putFloat(KEY_LEFT_HOT_Y, ScreenMetricsUtil.clampTargetRatio(leftRatio))
            .putFloat(KEY_RIGHT_HOT_Y, ScreenMetricsUtil.clampTargetRatio(rightRatio))
            .putFloat(KEY_IMU_POLARITY, if (imuPolarity < 0f) -1f else 1f)
            .putFloat(KEY_GRAVITY_BIAS, gravityBiasRad)
            .putFloat(KEY_GRAVITY_POLARITY, if (gravityPolarity < 0f) -1f else 1f)
            .putBoolean(KEY_CALIBRATION_DONE, true)
            .apply()
    }

    companion object {
        private val MIGRATION_LOCK = Any()
        private const val PREFS_NAME = "grip_sense_prefs"
        private const val KEY_DEFAULT_RIGHT = "default_right_hand"
        private const val KEY_LEFT_HOT_Y = "left_hot_y_ratio"
        private const val KEY_RIGHT_HOT_Y = "right_hot_y_ratio"
        private const val KEY_EDGE_INSET_DP = "edge_safe_inset_dp"
        private const val KEY_MATERIAL_MODE = "material_mode"
        private const val KEY_TRAINING_CAPTURE_ENABLED = "training_capture_enabled"
        private const val KEY_TRAINING_CAPTURE_LABEL = "training_capture_label"
        private const val KEY_UI_STYLE_NAME = "ui_style_name"
        private const val KEY_HAND_MODEL_MODE = "hand_model_mode"
        private const val KEY_HAND_MODEL_MODE_LINGSEQ_MIGRATED = "hand_model_mode_lingseq_migrated_v1"
        private const val KEY_FOLLOW_FINGER = "follow_finger_demo"
        private const val KEY_LAYOUT_B = "layout_mode_b"
        private const val KEY_CAPSULE_FORM_STYLE = "capsule_form_style"
        private const val KEY_CAPSULE_SKIN_PRESET = "capsule_skin_preset"
        private const val KEY_CAPSULE_CUSTOM_TINT = "capsule_custom_tint"
        private const val KEY_CAPSULE_OPACITY_PERCENT = "capsule_opacity_percent"
        private const val KEY_CAPSULE_BUTTON_STYLE = "capsule_button_style"
        private const val KEY_CAPSULE_SHOW_HEAD = "capsule_show_head"
        private const val KEY_LANDSCAPE_HIDE_CAPSULE = "landscape_hide_capsule"
        private const val KEY_CAPSULE_CUSTOM_COLOR_A = "capsule_custom_color_a"
        private const val KEY_CAPSULE_CUSTOM_COLOR_B = "capsule_custom_color_b"
        private const val KEY_CAPSULE_CUSTOM_GLOW = "capsule_custom_glow"
        private const val KEY_CAPSULE_SIZE = "capsule_size"
        private const val KEY_CAPSULE_CORNER = "capsule_corner"
        private const val KEY_CAPSULE_EDGE = "capsule_edge"
        private const val KEY_CAPSULE_SHADOW = "capsule_shadow"
        private const val KEY_CAPSULE_ANIM = "capsule_anim"
        private const val KEY_CAPSULE_POSITION = "capsule_position"
        private const val KEY_CAPSULE_BLUR_RADIUS = "capsule_blur_radius_dp"
        private const val KEY_RESPONSE_SENSITIVITY = "response_sensitivity"
        private const val KEY_ALWAYS_ON_SENSOR = "always_on_sensor_enabled"
        private const val KEY_PRIVACY_REDACT = "privacy_redact_enabled"
        private const val KEY_BT_MIC_MODE = "bt_mic_mute_mode"
        private const val KEY_TELEMETRY = "telemetry_enabled"
        private const val KEY_PALM_Y_OFFSET = "palm_y_offset_dp"
        private const val KEY_AUTO_AVOID_CAMERA = "auto_avoid_camera_game"
        private const val KEY_VOIP_WECHAT_ENABLED = "voip_wechat_enabled"
        private const val KEY_CLONE_APP_SUPPORT_ENABLED = "clone_app_support_enabled"
        private const val KEY_VOIP_A11Y_ASSIST_ENABLED = "voip_a11y_assist_enabled"
        private const val KEY_BLACKLIST = "foreground_blacklist"
        private const val KEY_IMU_POLARITY = "imu_polarity_sign"
        private const val KEY_GRAVITY_BIAS = "gravity_roll_bias_rad"
        private const val KEY_GRAVITY_POLARITY = "gravity_polarity_sign"
        private const val KEY_CALIBRATION_DONE = "calibration_done"
        private const val KEY_GRAV_MID_LEARNED = "gravity_mid_learned"
        private const val KEY_GRAV_MID_RAD = "gravity_mid_rad"
        private const val KEY_GRAV_MID_SIGN = "gravity_mid_sign"
        private const val KEY_TOUCH_TRANSFORM = "touch_coord_transform"
        private const val KEY_PROTO_L_SAMPLES = "proto_l_samples"
        private const val KEY_PROTO_R_SAMPLES = "proto_r_samples"
        private const val KEY_ALGO_MODEL_VERSION = "algo_model_version"
        private const val CURRENT_ALGO_MODEL_VERSION = 9
        private const val DEFAULT_HOT_Y_RATIO = 0.62f
        private const val KEY_AUTO_UPDATE_ENABLED = "auto_update_check_enabled"
        private const val KEY_AUTO_UPDATE_INTERVAL_MINUTES = "auto_update_interval_minutes"
        const val MIN_AUTO_UPDATE_INTERVAL_MINUTES = 30
        const val DEFAULT_AUTO_UPDATE_INTERVAL_MINUTES = 30
        private const val KEY_LAST_UPDATE_CHECK = "last_update_check_at"
        private const val KEY_CACHED_UPDATE = "cached_update_json"
        private const val KEY_SEEN_ANNOUNCEMENTS = "seen_announcement_ids"
        private const val KEY_SEEN_ANNOUNCEMENTS_ORDERED = "seen_announcement_ids_ordered"
        private const val KEY_CACHED_ANNOUNCEMENTS = "cached_announcements_json"
        private const val KEY_PENDING_DOWNLOAD_ID = "pending_update_download_id"
        private const val KEY_PENDING_DOWNLOAD_FILE = "pending_update_download_file"
        private const val KEY_PENDING_DOWNLOAD_SHA = "pending_update_download_sha"
        private const val KEY_PENDING_DOWNLOAD_VERSION_CODE = "pending_update_download_version_code"
        private const val KEY_PENDING_DOWNLOAD_MIRROR_URL = "pending_update_download_mirror_url"
        const val SELF_LEARN_WEIGHT = 0.15f
    }
}
