package com.gripsense.caller

import android.Manifest
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.gripsense.caller.calibration.CalibrationWizardActivity
import com.gripsense.caller.data.PrefsRepository
import com.gripsense.caller.engine.HandModelMode
import com.gripsense.caller.debug.CallSimulator
import com.gripsense.caller.debug.GripVisualizerView
import com.gripsense.caller.overlay.CapsuleMaterialMode
import com.gripsense.caller.permission.PermissionHealthChecker
import com.gripsense.caller.permission.RomPrivatePermissionRouter
import com.gripsense.caller.shizuku.ShizukuManager
import com.gripsense.caller.statemachine.CallRuntime
import com.gripsense.caller.statemachine.HandSide
import com.gripsense.caller.statemachine.OverlayEventBus
import com.gripsense.caller.statemachine.SimScene
import kotlin.math.roundToInt

/**
 * Apple HIG + Material Design 3 融合风格主界面：
 * - 实时握姿与握持位置可视化（GripVisualizerView）
 * - MD3 MaterialCardView / MaterialButton / MaterialSwitch / Slider + Apple 分组卡片留白与语义色
 */
class MainActivity : AppCompatActivity() {

    private lateinit var prefs: PrefsRepository
    private lateinit var gripVisualizerView: GripVisualizerView
    private lateinit var permissionContainer: LinearLayout
    private lateinit var simSceneContainer: LinearLayout
    private lateinit var settingsSwitchContainer: LinearLayout
    private lateinit var labSwitchContainer: LinearLayout
    private lateinit var tvRomInfo: TextView
    private lateinit var tvSimStatus: TextView
    private lateinit var tvLiveTelemetry: TextView
    private lateinit var tvShizukuSummary: TextView
    private lateinit var tvShizukuDetail: TextView
    private lateinit var tvEdgeInsetLabel: TextView
    private lateinit var tvPalmOffsetLabel: TextView
    private lateinit var tvBlacklistList: TextView
    private lateinit var tvCalibrationStatus: TextView
    private lateinit var tvMaterialDesc: TextView
    private lateinit var tvModelDesc: TextView
    private lateinit var dotShizukuSummary: View

    private var suppressSliderCallback: Boolean = false
    private var labStreamSwitch: MaterialSwitch? = null
    private var labCapsuleSwitch: MaterialSwitch? = null
    private var defaultSideSwitch: MaterialSwitch? = null
    private var lastRenderedShizukuState: ShizukuManager.ConnectionState? = null

    private val multiPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        CallRuntime.refreshPhonePermissionRegistration()
        refreshPermissionCards()
        val deniedAll = it.values.isNotEmpty() && !it.containsValue(true)
        if (deniedAll) {
            Toast.makeText(this, "部分权限被系统拒绝/设为不再询问，可点击「应用详情页」手动开启，或使用 Shizuku 静默授予", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = PrefsRepository(this)

        gripVisualizerView = findViewById(R.id.gripVisualizerView)
        gripVisualizerView.setOnClickListener {
            startActivity(Intent(this, com.gripsense.caller.calibration.CalibrationWizardActivity::class.java))
        }
        permissionContainer = findViewById(R.id.permissionContainer)
        simSceneContainer = findViewById(R.id.simSceneContainer)
        settingsSwitchContainer = findViewById(R.id.settingsSwitchContainer)
        labSwitchContainer = findViewById(R.id.labSwitchContainer)
        tvRomInfo = findViewById(R.id.tvRomInfo)
        tvSimStatus = findViewById(R.id.tvSimStatus)
        tvLiveTelemetry = findViewById(R.id.tvLiveTelemetry)
        tvShizukuSummary = findViewById(R.id.tvShizukuSummary)
        tvShizukuDetail = findViewById(R.id.tvShizukuDetail)
        tvEdgeInsetLabel = findViewById(R.id.tvEdgeInsetLabel)
        tvPalmOffsetLabel = findViewById(R.id.tvPalmOffsetLabel)
        tvBlacklistList = findViewById(R.id.tvBlacklistList)
        tvCalibrationStatus = findViewById(R.id.tvCalibrationStatus)
        tvMaterialDesc = findViewById(R.id.tvMaterialDesc)
        tvModelDesc = findViewById(R.id.tvModelDesc)
        dotShizukuSummary = findViewById(R.id.dotShizukuSummary)

        tvRomInfo.text = RomPrivatePermissionRouter.deviceSummary(this)

        // 多页面导航（v20）：首页 / 校准 / 设置 / 关于，一次只显示一页
        val pages = listOf(R.id.pageHome, R.id.pageSettings, R.id.pageLab)
        val tabs = listOf(R.id.tabHome, R.id.tabSettings, R.id.tabLab)
        fun showPage(index: Int) {
            pages.forEachIndexed { i, id ->
                findViewById<View>(id).visibility = if (i == index) View.VISIBLE else View.GONE
            }
            tabs.forEachIndexed { i, id ->
                val tv = findViewById<android.widget.TextView>(id)
                tv.setTypeface(null, if (i == index) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                tv.setTextColor(
                    if (i == index) com.google.android.material.color.MaterialColors.getColor(tv, com.google.android.material.R.attr.colorPrimary) else getColor(R.color.text_secondary)
                )

            }
        }
        tabs.forEachIndexed { i, id -> findViewById<View>(id).setOnClickListener { showPage(i) } }
                // 文献列表：DOI 直链可点击
        run {
            val tv = findViewById<android.widget.TextView>(R.id.tvLiterature)
            val text = getString(R.string.literature_list)
            val spannable = android.text.SpannableString(text)
            val doiRegex = Regex("""DOI:(10\.\S+)""")
            for (m in doiRegex.findAll(text)) {
                val doi = m.groupValues[1].trimEnd('.', ',', ')')
                spannable.setSpan(
                    android.text.style.URLSpan("https://doi.org/" + doi),
                    m.range.first, m.range.last + 1,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            tv.text = spannable
            tv.movementMethod = android.text.method.LinkMovementMethod.getInstance()
        }
        findViewById<View>(R.id.tvAboutAuthor).setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/nekomi66")))
        }


        findViewById<View>(R.id.btnRefreshPerms).setOnClickListener {
            ShizukuManager.refreshStatus()
            refreshPermissionCards()
            refreshShizukuHeader(forceDetailRefresh = true)
        }

        findViewById<View>(R.id.btnShizukuQuick).setOnClickListener { handleShizukuConnectClick() }
        findViewById<View>(R.id.btnShizukuConnect).setOnClickListener { handleShizukuConnectClick() }
        findViewById<View>(R.id.btnShizukuSilentGrant).setOnClickListener {
            if (!ShizukuManager.isReady()) {
                Toast.makeText(this, "请先连接并授权 Shizuku UserService", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            MaterialAlertDialogBuilder(this)
                .setTitle("Shizuku 一键静默授予全部权限")
                .setMessage("将静默授予：电话接听/挂断/通话状态、通讯录、通知、悬浮窗、通知监听与电池白名单。\n\n注意：Android 系统在授予电话/通讯录等运行时权限后，可能会自动重启一次本应用进程（系统标准安全机制，重启后权限已生效）。")
                .setPositiveButton("立即执行") { _, _ -> performShizukuSilentGrant() }
                .setNegativeButton("取消", null)
                .show()
        }

        findViewById<View>(R.id.btnSwitchSide).setOnClickListener {
            CallRuntime.manualSwitchHand()
            syncDefaultSideSwitch()
        }
        findViewById<View>(R.id.btnDismissOverlay).setOnClickListener { CallRuntime.manualDismissOverlay("已手动收起侧边胶囊") }
        findViewById<View>(R.id.btnSendRealTestNotif).setOnClickListener {
            val ok = CallSimulator.postRealTestCallNotification(this)
            Toast.makeText(
                this,
                if (ok) "已发送真实测试横幅（带接听/挂断按钮），观察侧边是否由通知监听弹出" else "发送失败：请先允许通知权限",
                Toast.LENGTH_LONG
            ).show()
        }
        findViewById<View>(R.id.btnCancelTestNotif).setOnClickListener {
            CallSimulator.cancelRealTestCallNotification(this)
            Toast.makeText(this, "已撤销测试横幅（若侧边自动同步销毁即验证通过）", Toast.LENGTH_SHORT).show()
        }

        findViewById<View>(R.id.btnOpenCalibration).setOnClickListener {
            startActivity(Intent(this, CalibrationWizardActivity::class.java))
        }

        findViewById<com.gripsense.caller.debug.TouchTestPadView>(R.id.touchTestPad).apply {
            onPadTap = {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
                    RomPrivatePermissionRouter.openForItem(this@MainActivity, "overlay")
                } else {
                    CallRuntime.triggerDemoAtCurrentUiTouch()
                }
            }
            onPadLongPress = {
                CallRuntime.resetTouchAndGravityCalibration()
                Toast.makeText(this@MainActivity, "已重置触控坐标、重力中点与握姿原型模板", Toast.LENGTH_SHORT).show()
                findViewById<TextView>(R.id.tvTouchDiag).text = CallRuntime.touchDiagnosticsSummary()
            }
        }
        findViewById<Button>(R.id.btnLearnLeftGrip).setOnClickListener { startQuickGripLearn(HandSide.LEFT) }
        findViewById<Button>(R.id.btnLearnRightGrip).setOnClickListener { startQuickGripLearn(HandSide.RIGHT) }

        setupMaterialSegment()
        setupModelSegment()
        setupSimSceneList()
        setupLabSwitches()
        setupSettingsSwitches()
        setupSliders()
        setupBlacklistEditor()
    }

    private fun setupMaterialSegment() {
        updateMaterialSegmentSelection()
        findViewById<TextView>(R.id.segMatSystem).setOnClickListener { selectMaterial(CapsuleMaterialMode.SYSTEM_BLUR) }
        findViewById<TextView>(R.id.segMatFrosted).setOnClickListener { selectMaterial(CapsuleMaterialMode.FROSTED) }
        findViewById<TextView>(R.id.segMatLiquid).setOnClickListener { selectMaterial(CapsuleMaterialMode.LIQUID) }
    }

    private fun selectMaterial(mode: CapsuleMaterialMode) {
        prefs.materialModeName = mode.name
        CallRuntime.refreshAllRuntimeSettings()
        updateMaterialSegmentSelection()
        refreshPermissionCards()
    }

    private fun updateMaterialSegmentSelection() {
        val current = CapsuleMaterialMode.fromName(prefs.materialModeName)
        val dp = resources.displayMetrics.density
        val pairs = listOf(
            R.id.segMatSystem to CapsuleMaterialMode.SYSTEM_BLUR,
            R.id.segMatFrosted to CapsuleMaterialMode.FROSTED,
            R.id.segMatLiquid to CapsuleMaterialMode.LIQUID
        )
        for ((id, mode) in pairs) {
            val tv = findViewById<TextView>(id)
            val selected = mode == current
            if (selected) {
                val bg = GradientDrawable()
                bg.shape = GradientDrawable.RECTANGLE
                bg.cornerRadius = 7 * dp
                bg.setColor(ContextCompat.getColor(this, R.color.segment_selected))
                tv.background = bg
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                tv.setTypeface(null, android.graphics.Typeface.BOLD)
                tv.elevation = 2 * dp
            } else {
                tv.background = null
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                tv.setTypeface(null, android.graphics.Typeface.NORMAL)
                tv.elevation = 0f
            }
        }
        tvMaterialDesc.text = when (current) {
            CapsuleMaterialMode.SYSTEM_BLUR -> "原生毛玻璃：Android 12+ 开启系统实时模糊；低版本自动降级为精绘磨砂质感。"
            CapsuleMaterialMode.FROSTED -> "经典磨砂：细腻雾面颗粒噪点 + 柔光顶带 + 多层折射渐变，通透清晰。"
            CapsuleMaterialMode.LIQUID -> "液态玻璃：纯净折射底 + 双层棱线高光 + 入场/触摸时流动的镜面光泽。"
        }
    }

    private fun setupModelSegment() {
        updateModelSegmentSelection()
        findViewById<TextView>(R.id.segModelBlend).setOnClickListener { selectModel(HandModelMode.BLEND) }
        findViewById<TextView>(R.id.segModelNew).setOnClickListener { selectModel(HandModelMode.NEW_LR) }
        findViewById<TextView>(R.id.segModelClassic).setOnClickListener { selectModel(HandModelMode.CLASSIC) }
    }

    private fun selectModel(mode: HandModelMode) {
        prefs.handModelModeName = mode.name
        // 本进程注册表 + 下发 Shizuku UserService 进程，立即生效无需重启
        ShizukuManager.applyHandModelMode(mode)
        CallRuntime.refreshAllRuntimeSettings()
        updateModelSegmentSelection()
    }

    private fun updateModelSegmentSelection() {
        val current = HandModelMode.fromName(prefs.handModelModeName)
        val dp = resources.displayMetrics.density
        val pairs = listOf(
            R.id.segModelBlend to HandModelMode.BLEND,
            R.id.segModelNew to HandModelMode.NEW_LR,
            R.id.segModelClassic to HandModelMode.CLASSIC
        )
        for ((id, mode) in pairs) {
            val tv = findViewById<TextView>(id)
            if (mode == current) {
                val bg = GradientDrawable()
                bg.shape = GradientDrawable.RECTANGLE
                bg.cornerRadius = 7 * dp
                bg.setColor(ContextCompat.getColor(this, R.color.segment_selected))
                tv.background = bg
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                tv.setTypeface(null, android.graphics.Typeface.BOLD)
                tv.elevation = 2 * dp
            } else {
                tv.background = null
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                tv.setTypeface(null, android.graphics.Typeface.NORMAL)
                tv.elevation = 0f
            }
        }
        tvModelDesc.text = when (current) {
            HandModelMode.BLEND ->
                "混合（推荐）：经典内置模型与新训练模型按 65/35 共同投票，兼顾两者长处。"
            HandModelMode.NEW_LR ->
                "新训练模型：PeerJ CS-487 数据全量重训的逻辑回归，按用户分组验证单轨迹 89.7%、多轨迹聚合 96.2%，左手识别更均衡。"
            HandModelMode.CLASSIC ->
                "经典模型：之前的内置数据集模型（kNN + 位置基逻辑回归 + 概率表），即 v9 修复版的触控判定。"
        } + " 个人校准模板在三种模式下优先级不变。"
    }

    private fun setupSimSceneList() {
        data class SceneRow(val scene: SimScene, val iconRes: Int, val title: String, val desc: String, val tint: Int)

        val rows = listOf(
            SceneRow(SimScene.LONG_NAME, R.drawable.ic_person_24, "已存长姓名", "跑马灯 + 微缩圆头像 · 由当前握姿决定弹出侧与高度", Color.rgb(0, 122, 255)),
            SceneRow(SimScene.STRANGER_NUMBER, R.drawable.ic_call_24, "陌生 11 位长号", "微缩分段数字 + 归属地/骚扰提示", Color.rgb(255, 149, 0)),
            SceneRow(SimScene.WECHAT_VIDEO, R.drawable.ic_videocam_24, "微信视频来电", "摄像机接听图标 + 「视频」高亮", Color.rgb(52, 199, 89)),
            SceneRow(SimScene.WECHAT_CLONE, R.drawable.ic_groups_24, "微信分身来电", "双开识别 · 橙色分身角标", Color.rgb(175, 82, 222)),
            SceneRow(SimScene.EAR_PICKUP_PANEL, R.drawable.ic_speaker_24, "贴耳拿离二次面板", "免提/挂断双键模式预览", Color.rgb(90, 200, 250))
        )

        val inflater = LayoutInflater.from(this)
        val dp = resources.displayMetrics.density
        for ((index, row) in rows.withIndex()) {
            val v = inflater.inflate(R.layout.item_sim_scene, simSceneContainer, false)
            val icon = v.findViewById<ImageView>(R.id.ivSceneIcon)
            val title = v.findViewById<TextView>(R.id.tvSceneTitle)
            val desc = v.findViewById<TextView>(R.id.tvSceneDesc)

            val bg = GradientDrawable()
            bg.shape = GradientDrawable.RECTANGLE
            bg.cornerRadius = 10 * dp
            bg.setColor(row.tint)
            icon.background = bg
            icon.setImageResource(row.iconRes)

            title.text = row.title
            desc.text = row.desc
            v.setOnClickListener { triggerSimulatedCall(row.scene) }
            simSceneContainer.addView(v)
            if (index < rows.lastIndex) addHairline(simSceneContainer)
        }
    }

    private fun addHairline(parent: LinearLayout, marginStartDp: Float = 67f) {
        val d = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                maxOf(1, (resources.displayMetrics.density * 0.5f).toInt())
            ).apply {
                marginStart = (resources.displayMetrics.density * marginStartDp).toInt()
                marginEnd = (resources.displayMetrics.density * 20f).toInt()
            }
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.hairline))
            alpha = 0.45f
        }
        parent.addView(d)
    }

    private fun setupLabSwitches() {
        labStreamSwitch = addSwitchRow(
            labSwitchContainer,
            "实验台实时传感器流",
            "仅在本页开启时注册高频 IMU 融合，离开自动释放",
            false
        ) { enabled ->
            if (!enabled && labCapsuleSwitch?.isChecked == true) {
                labCapsuleSwitch?.isChecked = false
            }
            CallRuntime.setLabStreaming(enabled, enabled && labCapsuleSwitch?.isChecked == true)
        }

        addHairline(labSwitchContainer, marginStartDp = 20f)

        labCapsuleSwitch = addSwitchRow(
            labSwitchContainer,
            "实验台联动侧边胶囊",
            "开启后自动启动传感器流并弹出演示胶囊，换手与握高实时跟手",
            false
        ) { enabled ->
            if (enabled) {
                if (!Settings.canDrawOverlays(this)) {
                    labCapsuleSwitch?.isChecked = false
                    Toast.makeText(this, "请先授予悬浮窗权限后再开启联动胶囊", Toast.LENGTH_SHORT).show()
                    RomPrivatePermissionRouter.openForItem(this, "overlay")
                    return@addSwitchRow
                }
                if (labStreamSwitch?.isChecked != true) {
                    labStreamSwitch?.isChecked = true
                }
                CallRuntime.setLabStreaming(true, true)
            } else {
                CallRuntime.setLabStreaming(labStreamSwitch?.isChecked == true, false)
            }
        }
    }

    private fun setupSettingsSwitches() {
        data class SettingSpec(
            val key: String,
            val title: String,
            val subtitle: String,
            val initial: Boolean,
            val onChange: (Boolean) -> Unit
        )

        val specs = listOf(
            SettingSpec("defaultSide", "默认右手侧弹出", "作为无传感器证据时的兜底侧", prefs.defaultSide == HandSide.RIGHT) {
                prefs.defaultSide = if (it) HandSide.RIGHT else HandSide.LEFT
            },
            SettingSpec("followFinger", "指尖位置演示", "开启后点击模拟场景直接跟随最近触点侧与高度弹出", prefs.followFingerInDemo) {
                prefs.followFingerInDemo = it
            },
            SettingSpec("layoutModeB", "排版方案 B 小气泡", "64dp 极窄胶囊 + 外伸气泡，2.5 秒自动收起", prefs.layoutModeB) {
                prefs.layoutModeB = it
                CallRuntime.refreshOverlayVisuals()
            },
            SettingSpec("privacy", "锁屏隐私脱敏", "锁定时显示「张* / 新来电」，解锁自动恢复", prefs.privacyRedactEnabled) {
                prefs.privacyRedactEnabled = it
                CallRuntime.refreshPrivacySettingNow()
            },
            SettingSpec("btMic", "蓝牙通话静音键", "蓝牙耳机连接时二次面板显示麦克风静音键", prefs.bluetoothMicMuteMode) {
                prefs.bluetoothMicMuteMode = it
                CallRuntime.refreshOverlayVisuals()
            },
            SettingSpec("telemetry", "顶部悬浮遥测条", "在状态栏下方显示实时 S 值、握位高度与门控状态", prefs.telemetryEnabled) {
                if (it && !Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
                    RomPrivatePermissionRouter.openForItem(this, "overlay")
                } else {
                    CallRuntime.setTelemetryEnabled(it)
                }
            },
            SettingSpec("avoid", "相机/游戏自动避让", "真实来电遇到相机/游戏/投屏时静默避让", prefs.autoAvoidCameraGame) {
                prefs.autoAvoidCameraGame = it
            }
        )

        for ((idx, spec) in specs.withIndex()) {
            val sw = addSwitchRow(settingsSwitchContainer, spec.title, spec.subtitle, spec.initial, spec.onChange)
            if (spec.key == "defaultSide") defaultSideSwitch = sw
            if (idx < specs.lastIndex) addHairline(settingsSwitchContainer, marginStartDp = 16f)
        }
    }

    private fun syncDefaultSideSwitch() {
        val sw = defaultSideSwitch ?: return
        val wantRight = prefs.defaultSide == HandSide.RIGHT
        if (sw.isChecked != wantRight) {
            sw.isChecked = wantRight
        }
    }

    private fun addSwitchRow(
        parent: LinearLayout,
        title: String,
        subtitle: String,
        initial: Boolean,
        onChange: (Boolean) -> Unit
    ): MaterialSwitch {
        val v = LayoutInflater.from(this).inflate(R.layout.item_switch_setting, parent, false)
        v.findViewById<TextView>(R.id.tvSwitchTitle).text = title
        v.findViewById<TextView>(R.id.tvSwitchSubtitle).text = subtitle
        val sw = v.findViewById<MaterialSwitch>(R.id.switchWidget)
        styleSwitch(sw)
        sw.isChecked = initial

        var notifying = false
        sw.setOnCheckedChangeListener { _, isChecked ->
            if (notifying) return@setOnCheckedChangeListener
            notifying = true
            onChange(isChecked)
            notifying = false
        }
        v.setOnClickListener { sw.toggle() }
        parent.addView(v)
        return sw
    }

    private fun styleSwitch(sw: MaterialSwitch) {
        val green = ContextCompat.getColor(this, R.color.apple_green)
        val grayTrack = ContextCompat.getColor(this, R.color.surface_container_highest)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        sw.trackTintList = ColorStateList(states, intArrayOf(green, grayTrack))
        sw.thumbTintList = ColorStateList.valueOf(Color.WHITE)
        sw.trackDecorationTintList = ColorStateList.valueOf(Color.TRANSPARENT)
    }

    private fun setupSliders() {
        val sliderEdge = findViewById<Slider>(R.id.seekEdgeInset)
        val sliderPalm = findViewById<Slider>(R.id.seekPalmOffset)

        suppressSliderCallback = true
        sliderEdge.value = prefs.edgeSafeInsetDp.toFloat().coerceIn(0f, 6f)
        sliderPalm.value = prefs.palmYOffsetDp.toFloat().coerceIn(40f, 60f)
        suppressSliderCallback = false
        updateEdgeLabel(sliderEdge.value.roundToInt())
        updatePalmLabel(sliderPalm.value.roundToInt())

        sliderEdge.addOnChangeListener { _, value, fromUser ->
            val v = value.roundToInt()
            updateEdgeLabel(v)
            if (suppressSliderCallback || !fromUser) return@addOnChangeListener
            prefs.edgeSafeInsetDp = v
            CallRuntime.refreshOverlayVisuals()
        }

        sliderPalm.addOnChangeListener { _, value, fromUser ->
            val v = value.roundToInt()
            updatePalmLabel(v)
            if (suppressSliderCallback || !fromUser) return@addOnChangeListener
            prefs.palmYOffsetDp = v
        }
    }

    private fun setupBlacklistEditor() {
        val input = findViewById<EditText>(R.id.etBlacklistInput)
        updateBlacklistText()
        findViewById<View>(R.id.btnAddBlacklist).setOnClickListener {
            val pkg = input.text.toString().trim()
            if (pkg.isEmpty() || !pkg.contains('.')) {
                Toast.makeText(this, "请输入完整包名（含 '.'）", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val set = prefs.blacklistPackages
            set.add(pkg)
            prefs.blacklistPackages = set
            input.text.clear()
            updateBlacklistText()
        }
        findViewById<View>(R.id.btnClearBlacklist).setOnClickListener {
            prefs.blacklistPackages = mutableSetOf()
            updateBlacklistText()
        }
    }

    private fun updateBlacklistText() {
        val set = prefs.blacklistPackages
        tvBlacklistList.text = if (set.isEmpty()) "黑名单为空（模拟会话不触发避让）" else "黑名单：${set.joinToString("、")}"
    }

    private var quickLearnRunning = false

    private fun startQuickGripLearn(side: HandSide) {
        if (quickLearnRunning) return
        quickLearnRunning = true
        val btnL = findViewById<Button>(R.id.btnLearnLeftGrip)
        val btnR = findViewById<Button>(R.id.btnLearnRightGrip)
        btnL.isEnabled = false
        btnR.isEnabled = false

        val btnTarget = if (side == HandSide.LEFT) btnL else btnR
        btnTarget.text = if (side.isLeft) "请左手握稳…" else "请右手握稳…"
        Toast.makeText(this, "现在请用${side.label()}自然握稳手机别动：1.5 秒后自动采 1 秒，采完界面立即显示${side.label()}判定", Toast.LENGTH_LONG).show()

        CallRuntime.learnCurrentGripAs(side) { _, msg ->
            runOnUiThread {
                quickLearnRunning = false
                btnL.isEnabled = true
                btnR.isEnabled = true
                btnL.text = "左手握稳点我"
                btnR.text = "右手握稳点我"
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                findViewById<TextView>(R.id.tvTouchDiag).text = CallRuntime.touchDiagnosticsSummary()
            }
        }
    }

    private fun updateEdgeLabel(v: Int) {
        tvEdgeInsetLabel.text = "曲面屏边缘内边距：$v dp（0–6 dp）"
    }

    private fun updatePalmLabel(v: Int) {
        tvPalmOffsetLabel.text = "掌触/握位向上跨度补偿：-$v dp"
    }

    private fun handleShizukuConnectClick() {
        ShizukuManager.refreshStatus()
        when (ShizukuManager.state) {
            ShizukuManager.ConnectionState.CONNECTED -> {
                Toast.makeText(this, "Shizuku 已连接（UID ${ShizukuManager.currentShizukuUid()}），UserService 已就绪", Toast.LENGTH_SHORT).show()
            }
            ShizukuManager.ConnectionState.BINDING -> Toast.makeText(this, "正在绑定探针进程...", Toast.LENGTH_SHORT).show()
            ShizukuManager.ConnectionState.NEED_PERMISSION -> {
                val requested = ShizukuManager.requestPermission()
                if (!requested) Toast.makeText(this, "权限请求调用失败，请确认 Shizuku 版本 ≥ v11", Toast.LENGTH_SHORT).show()
            }
            else -> {
                if (ShizukuManager.pingBinderSafe()) {
                    ShizukuManager.requestPermission()
                    ShizukuManager.connect(this)
                } else {
                    MaterialAlertDialogBuilder(this)
                        .setTitle("未检测到 Shizuku 运行 Binder")
                        .setMessage("请确认 Shizuku 已启动。激活后在本页停留 1–2 秒或点击「重新检测」将自动弹出授权框。")
                        .setPositiveButton("重新检测") { _, _ ->
                            ShizukuManager.refreshStatus()
                            if (ShizukuManager.pingBinderSafe()) ShizukuManager.requestPermission()
                            refreshPermissionCards()
                            refreshShizukuHeader(forceDetailRefresh = true)
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
        }
        refreshPermissionCards()
        refreshShizukuHeader(forceDetailRefresh = true)
    }

    private fun refreshShizukuHeader(forceDetailRefresh: Boolean = false) {
        val st = ShizukuManager.state
        val ready = ShizukuManager.isReady()
        val dotColor = when (st) {
            ShizukuManager.ConnectionState.CONNECTED -> ContextCompat.getColor(this, R.color.apple_green)
            ShizukuManager.ConnectionState.NEED_PERMISSION, ShizukuManager.ConnectionState.BINDING ->
                ContextCompat.getColor(this, R.color.apple_orange)
            else -> ContextCompat.getColor(this, R.color.text_secondary)
        }
        val dotBg = (dotShizukuSummary.background as? GradientDrawable) ?: GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            dotShizukuSummary.background = this
        }
        dotBg.setColor(dotColor)

        tvShizukuSummary.text = when (st) {
            ShizukuManager.ConnectionState.CONNECTED -> "Shizuku 已连接 · UID ${ShizukuManager.currentShizukuUid()}"
            ShizukuManager.ConnectionState.BINDING -> "Shizuku 已授权 · 正在绑定探针..."
            ShizukuManager.ConnectionState.NEED_PERMISSION -> "Shizuku 运行中 · 等待授予权限"
            ShizukuManager.ConnectionState.DISCONNECTED -> "Shizuku 未运行 · 纯应用 IMU 模式"
            ShizukuManager.ConnectionState.NOT_INSTALLED -> "未安装 Shizuku · 纯应用 IMU 模式"
        }
        findViewById<TextView>(R.id.btnShizukuQuick).text = if (ready) "已连接" else "连接 ›"

        if (forceDetailRefresh || st != lastRenderedShizukuState) {
            lastRenderedShizukuState = st
            tvShizukuDetail.text = buildString {
                append("连接状态：${st.name} · Binder ${if (ShizukuManager.pingBinderSafe()) "存活" else "未收到"}\n")
                if (st == ShizukuManager.ConnectionState.CONNECTED) {
                    append("探针状态：${ShizukuManager.refreshTouchMonitorStatus()}\n")
                }
                append("能力说明：Shizuku 接通后开启全局边缘掌触/拇指触控流，精准识别左右手与握持高度；未连接时自动降级纯 IMU 融合。")
            }
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_MOVE ||
            ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            CallRuntime.onUiMotionTouch(this, ev, currentFocus is EditText)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onStart() {
        super.onStart()
        CallRuntime.setForegroundPreviewActive(true)
        mainHandlerShizuku.removeCallbacks(shizukuUiRefreshRunnable)
        mainHandlerShizuku.post(shizukuUiRefreshRunnable)
    }

    override fun onResume() {
        super.onResume()
        OverlayEventBus.listener = { message -> tvSimStatus.text = message }
        OverlayEventBus.telemetryListener = { text -> tvLiveTelemetry.text = text }
        OverlayEventBus.gripStateListener = { state -> gripVisualizerView.updateState(state) }
        tvSimStatus.text = OverlayEventBus.lastMessage
        tvLiveTelemetry.text = OverlayEventBus.lastTelemetry
        gripVisualizerView.updateState(OverlayEventBus.lastGripState)
        syncDefaultSideSwitch()

        findViewById<android.view.View>(R.id.cardOnboarding).visibility =
            if (prefs.calibrationDone) android.view.View.GONE else android.view.View.VISIBLE
        findViewById<android.view.View>(R.id.btnOnboardingCalibrate).setOnClickListener {
            startActivity(Intent(this, CalibrationWizardActivity::class.java))
        }
        val qualityModel = com.gripsense.caller.engine.PosturePrototypeModel()
        qualityModel.restore(prefs.loadPosturePrototypes())
        val quality = qualityModel.calibrationQuality()
        val qualityText = when {
            quality < 0 -> "校准质量：数据不足"
            quality >= 80 -> "校准质量 $quality 分（优秀）"
            quality >= 55 -> "校准质量 $quality 分（可用）"
            else -> "校准质量 $quality 分（偏低，建议重新校准）"
        }
        tvCalibrationStatus.text = if (prefs.calibrationDone) {
            "已个人校准：左手热区 ${(prefs.hotYRatio(HandSide.LEFT) * 100).toInt()}%，右手热区 ${(prefs.hotYRatio(HandSide.RIGHT) * 100).toInt()}%，IMU 极性 ${if (prefs.imuPolaritySign > 0) "+" else "-"}1。$qualityText。"
        } else {
            "未校准（默认参数）：运行 30 秒向导可标定个人翻腕极性、重力倾角偏置、左右手握姿原型与热区高度。"
        }

        CallRuntime.refreshAllRuntimeSettings()
        ShizukuManager.refreshStatus()
        ShizukuManager.autoCheckAndPromptIfNeeded()
        refreshPermissionCards()
        refreshShizukuHeader(forceDetailRefresh = true)
    }

    override fun onStop() {
        CallRuntime.clearLocalUiState()
        CallRuntime.setForegroundPreviewActive(false)
        if (labStreamSwitch?.isChecked == true || labCapsuleSwitch?.isChecked == true) {
            labStreamSwitch?.isChecked = false
            labCapsuleSwitch?.isChecked = false
            CallRuntime.setLabStreaming(false, false)
        }
        OverlayEventBus.listener = null
        OverlayEventBus.telemetryListener = null
        OverlayEventBus.gripStateListener = null
        mainHandlerShizuku.removeCallbacks(shizukuUiRefreshRunnable)
        super.onStop()
    }

    private fun triggerSimulatedCall(scene: SimScene) {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
            showPermissionGuideDialog(
                PermissionHealthChecker.Item("overlay", "悬浮窗权限", "", PermissionHealthChecker.LEVEL_WARN, "")
            )
            return
        }
        CallRuntime.showSimulatedScene(scene, explicitSide = null)
    }

    private fun refreshPermissionCards() {
        permissionContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val items = PermissionHealthChecker.buildItems(this, CapsuleMaterialMode.fromName(prefs.materialModeName))

        for ((index, item) in items.withIndex()) {
            val row = inflater.inflate(R.layout.item_permission_check, permissionContainer, false)
            row.findViewById<TextView>(R.id.tvPermTitle).text = item.title
            val statusTv = row.findViewById<TextView>(R.id.tvPermStatus)
            val trailing = row.findViewById<TextView>(R.id.tvPermTrailing)
            val dotView = row.findViewById<View>(R.id.dotPermStatus)
            statusTv.text = item.statusText

            val dotColorRes = when (item.level) {
                PermissionHealthChecker.LEVEL_OK -> R.color.status_ok
                PermissionHealthChecker.LEVEL_WARN -> R.color.status_warn
                else -> R.color.status_info
            }
            dotView.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(this@MainActivity, dotColorRes))
            }

            when (item.id) {
                "blur" -> {
                    trailing.text = "切换 ›"
                    trailing.setTextColor(ContextCompat.getColor(this, R.color.apple_blue))
                }
                "shizuku" -> {
                    trailing.text = if (ShizukuManager.isReady()) "管理 ›" else "${item.actionLabel.ifEmpty { "连接" }} ›"
                    trailing.setTextColor(if (ShizukuManager.isReady()) ContextCompat.getColor(this, R.color.text_secondary) else ContextCompat.getColor(this, R.color.apple_blue))
                }
                else -> {
                    trailing.text = if (item.level == PermissionHealthChecker.LEVEL_OK) {
                        "已开启 ›"
                    } else if (item.actionLabel.isNotEmpty()) {
                        "${item.actionLabel} ›"
                    } else {
                        "详情 ›"
                    }
                    trailing.setTextColor(
                        if (item.level == PermissionHealthChecker.LEVEL_OK) {
                            ContextCompat.getColor(this, R.color.status_ok)
                        } else {
                            ContextCompat.getColor(this, R.color.apple_blue)
                        }
                    )
                }
            }

            row.setOnClickListener { onPermissionRowClicked(item) }
            row.setOnLongClickListener {
                showPermissionGuideDialog(item)
                true
            }
            permissionContainer.addView(row)

            if (index < items.lastIndex) addHairline(permissionContainer, marginStartDp = 39f)
        }
    }

    private fun onPermissionRowClicked(item: PermissionHealthChecker.Item) {
        when (item.id) {
            "shizuku" -> {
                if (ShizukuManager.isReady()) {
                    ShizukuManager.notifyScreenInteractive(true)
                    val msg = ShizukuManager.refreshTouchMonitorStatus()
                    Toast.makeText(this, "Shizuku UserService 运行中 · $msg", Toast.LENGTH_LONG).show()
                } else {
                    handleShizukuConnectClick()
                }
                return
            }

            "blur" -> {
                val cur = CapsuleMaterialMode.fromName(prefs.materialModeName)
                val next = when (cur) {
                    CapsuleMaterialMode.SYSTEM_BLUR -> CapsuleMaterialMode.FROSTED
                    CapsuleMaterialMode.FROSTED -> CapsuleMaterialMode.LIQUID
                    CapsuleMaterialMode.LIQUID -> CapsuleMaterialMode.SYSTEM_BLUR
                }
                selectMaterial(next)
                Toast.makeText(this, "玻璃材质已切换为：${next.label}", Toast.LENGTH_SHORT).show()
                return
            }

            "screening" -> {
                RomPrivatePermissionRouter.openForItem(this, "screening")
                return
            }

            else -> {
                val ok = RomPrivatePermissionRouter.openForItem(this, item.id)
                if (!ok) {
                    Toast.makeText(this, "系统未找到对应设置入口，已为您保留应用详情页入口", Toast.LENGTH_SHORT).show()
                    try {
                        startActivity(RomPrivatePermissionRouter.appDetailsIntent(packageName))
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private fun showPermissionGuideDialog(item: PermissionHealthChecker.Item) {
        val guide = RomPrivatePermissionRouter.manualGuideForItem(item.id)
        val canShizuku = ShizukuManager.isReady() &&
            item.id in setOf("overlay", "nls", "phone", "contacts", "notifications", "battery")

        val options = if (canShizuku) {
            arrayOf("前往系统设置开启", "弹系统权限授权框（电话/通讯录/通知）", "打开应用详情页（最稳妥入口）", "使用 Shizuku 静默补齐（可能重启本应用一次）", "取消")
        } else {
            arrayOf("前往系统设置开启", "弹系统权限授权框（电话/通讯录/通知）", "打开应用详情页（最稳妥入口）", "取消")
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(item.title)
            .setMessage(guide)
            .setItems(options) { _, which ->
                when (options[which]) {
                    "前往系统设置开启" -> RomPrivatePermissionRouter.openForItem(this, item.id)
                    "弹系统权限授权框（电话/通讯录/通知）" -> requestRuntimePermissionDirectly(item.id)
                    "打开应用详情页（最稳妥入口）" -> {
                        try {
                            startActivity(RomPrivatePermissionRouter.appDetailsIntent(packageName))
                        } catch (_: Throwable) {
                            Toast.makeText(this, "无法打开应用详情页", Toast.LENGTH_SHORT).show()
                        }
                    }
                    "使用 Shizuku 静默补齐（可能重启本应用一次）" -> {
                        MaterialAlertDialogBuilder(this)
                            .setTitle("确认使用 Shizuku 静默补齐？")
                            .setMessage("系统将授予所需权限，授予运行时权限时本应用进程可能被系统自动重启一次（权限已生效，非故障）。")
                            .setPositiveButton("执行") { _, _ -> performShizukuSilentGrant() }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                    else -> Unit
                }
            }
            .show()
    }

    private fun requestRuntimePermissionDirectly(itemId: String) {
        when (itemId) {
            "phone" -> multiPermissionLauncher.launch(
                arrayOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.ANSWER_PHONE_CALLS, Manifest.permission.CALL_PHONE)
            )
            "contacts" -> multiPermissionLauncher.launch(arrayOf(Manifest.permission.READ_CONTACTS))
            "notifications" -> {
                if (Build.VERSION.SDK_INT >= 33) multiPermissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                else Toast.makeText(this, "当前系统版本默认允许通知，无需申请", Toast.LENGTH_SHORT).show()
            }
            "overlay" -> RomPrivatePermissionRouter.openForItem(this, "overlay")
            else -> Toast.makeText(this, "该权限为特殊设置页开关，请使用「前往系统设置开启」", Toast.LENGTH_SHORT).show()
        }
    }

    private fun performShizukuSilentGrant() {
        if (!ShizukuManager.isReady()) {
            Toast.makeText(this, "Shizuku 未连接，执行取消", Toast.LENGTH_SHORT).show()
            return
        }
        val msg = ShizukuManager.silentGrantAll(this)
        CallRuntime.refreshPhonePermissionRegistration()
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        refreshPermissionCards()
        refreshShizukuHeader(forceDetailRefresh = true)
    }

    private val shizukuUiRefreshRunnable = object : Runnable {
        override fun run() {
            refreshShizukuHeader(forceDetailRefresh = false)
            val tvDiag = findViewById<TextView>(R.id.tvTouchDiag)
            if (tvDiag != null) tvDiag.text = CallRuntime.touchDiagnosticsSummary()
            mainHandlerShizuku.postDelayed(this, 1500L)
        }
    }
    private val mainHandlerShizuku = android.os.Handler(android.os.Looper.getMainLooper())
}
