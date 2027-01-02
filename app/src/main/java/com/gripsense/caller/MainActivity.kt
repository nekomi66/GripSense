package com.gripsense.caller

import android.Manifest
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.gripsense.caller.ui.ColorPaletteDialog
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.gripsense.caller.calibration.CalibrationWizardActivity
import com.gripsense.caller.cloud.Announcement
import com.gripsense.caller.cloud.CloudCenter
import com.gripsense.caller.cloud.CloudResult
import com.gripsense.caller.cloud.CloudUrls
import com.gripsense.caller.cloud.ReleaseUpdate
import com.gripsense.caller.cloud.UpdateInstaller
import com.gripsense.caller.data.PrefsRepository
import com.gripsense.caller.engine.HandModelMode
import com.gripsense.caller.ui.UiStyle
import com.gripsense.caller.data.PersonalTrainingManager
import com.gripsense.caller.engine.RawTouchPoint
import com.gripsense.caller.debug.CallSimulator
import com.gripsense.caller.debug.GripVisualizerView
import com.gripsense.caller.overlay.CapsuleMaterialMode
import com.gripsense.caller.overlay.CapsuleSkinPreset
import com.gripsense.caller.permission.PermissionHealthChecker
import com.gripsense.caller.permission.RomPrivatePermissionRouter
import com.gripsense.caller.shizuku.ShizukuManager
import com.gripsense.caller.statemachine.CallRuntime
import com.gripsense.caller.statemachine.HandSide
import com.gripsense.caller.statemachine.OverlayEventBus
import com.gripsense.caller.statemachine.SimScene
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Material Design 3 风格主界面：
 * - 实时握姿与握持位置可视化（GripVisualizerView）
 * - MD3 MaterialCardView / MaterialButton / MaterialSwitch / Slider
 */
class MainActivity : AppCompatActivity() {

    private lateinit var prefs: PrefsRepository
    private lateinit var scrollView: androidx.core.widget.NestedScrollView
    private lateinit var bottomBar: View
    private lateinit var bottomNav: BottomNavigationView
    private lateinit var gripVisualizerView: GripVisualizerView
    private lateinit var permissionContainer: LinearLayout
    private lateinit var simSceneContainer: LinearLayout
    private lateinit var settingsSwitchContainer: LinearLayout
    private lateinit var labSwitchContainer: LinearLayout
    private lateinit var skinChipContainer: com.google.android.material.chip.ChipGroup
    private lateinit var customColorRow: View
    private lateinit var customColorSwatchContainer: com.google.android.material.chip.ChipGroup
    private lateinit var alwaysOnSensorContainer: LinearLayout
    private lateinit var tvRomInfo: TextView
    private lateinit var tvSimStatus: TextView
    private lateinit var tvLiveTelemetry: TextView
    private lateinit var tvShizukuSummary: TextView
    private lateinit var tvShizukuDetail: TextView
    private lateinit var tvEdgeInsetLabel: TextView
    private lateinit var tvPalmOffsetLabel: TextView
    private lateinit var tvCapsuleOpacityLabel: TextView
    private lateinit var tvSensitivityLabel: TextView
    private lateinit var tvBlacklistList: TextView
    private lateinit var tvCalibrationStatus: TextView
    private lateinit var tvMaterialDesc: TextView
    private lateinit var tvCapsuleFormDesc: TextView
    private lateinit var tvModelDesc: TextView
    private lateinit var tvVersion: TextView
    private lateinit var tvUpdateStatus: TextView
    private lateinit var tvAutoUpdateSummary: TextView
    private lateinit var tvUpdateBannerTitle: TextView
    private lateinit var tvUpdateBannerSummary: TextView
    private lateinit var cardUpdateBanner: View
    private lateinit var dotShizukuSummary: View

    private var suppressSliderCallback: Boolean = false
    private var labStreamSwitch: MaterialSwitch? = null
    private var labCapsuleSwitch: MaterialSwitch? = null
    private var defaultSideSwitch: MaterialSwitch? = null
    private var telemetrySwitch: MaterialSwitch? = null
    private var alwaysOnSensorSwitch: MaterialSwitch? = null
    private var autoUpdateSwitch: MaterialSwitch? = null
    private var capsuleShowHeadSwitch: MaterialSwitch? = null
    private val capsuleOptionRefreshers = mutableListOf<() -> Unit>()
    private var currentSettingsSubIndex: Int = -1
    private val settingsSubPageIds = intArrayOf(
        R.id.subSettingsCapsule, R.id.subSettingsSensor, R.id.subSettingsInteraction,
        R.id.subSettingsPermissions, R.id.subSettingsShizuku, R.id.subSettingsUpdates,
        R.id.subSettingsBackup, R.id.subSettingsStyle, R.id.subSettingsAbout
    )
    private val settingsSubTitles = arrayOf(
        "来电胶囊", "识别与传感", "交互与避让", "权限与环境自检",
        "Shizuku 特权增强", "更新与公告", "配置存档", "界面风格", "关于智感握姿"
    )
    private val settingsHomeListIds = intArrayOf(
        R.id.settingsHomeCapsuleList, R.id.settingsHomeSystemList, R.id.settingsHomeDataList,
        R.id.settingsHomeUiList, R.id.settingsHomeAboutList
    )
    private var lastRenderedShizukuState: ShizukuManager.ConnectionState? = null
    private val runtimePermRequestedOnce = mutableSetOf<String>()

    private var currentPage: Int = 0
    private var isStarted: Boolean = false
    private var pendingUpdate: ReleaseUpdate? = null
    private var updateFetchInFlight: Boolean = false
    private var announcementFetchInFlight: Boolean = false
    private var autoCloudAttemptedThisProcess: Boolean = false
    private var downloadReceiverRegistered: Boolean = false
    private var pendingUpdateToDownload: ReleaseUpdate? = null
    private var updateInstallInFlight: Boolean = false
    private var lastShownPage: Int = -1
    private var manualUpdateQueued: Boolean = false
    private var manualAnnouncementQueued: Boolean = false

    private val autoUpdateSchedulerRunnable = object : Runnable {
        override fun run() {
            if (!isStarted || isFinishing || isDestroyed) return
            maybeAutoCheckUpdateByInterval()
            scheduleNextAutoUpdateCheck()
        }
    }

    private val pageIds = intArrayOf(R.id.pageHome, R.id.pageCalib, R.id.pageLab, R.id.pageSettings)
    private val navIds = intArrayOf(R.id.nav_home, R.id.nav_calib, R.id.nav_lab, R.id.nav_settings)

    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val target = pendingUpdateToDownload
        pendingUpdateToDownload = null
        if (target != null && UpdateInstaller.canInstall(this)) {
            startUpdateDownload(target)
        }
    }

    @Volatile
    private var configIoInFlight: Boolean = false

    private val backupIoExecutor = java.util.concurrent.Executors.newCachedThreadPool { r ->
        Thread(r, "gripsense-cfg-ui-io").apply { isDaemon = true }
    }

    private val exportTrainJsonlLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val uri = res.data?.data
        if (uri != null) {
            PersonalTrainingManager.exportToUri(this, uri, "jsonl") { ok, count ->
                val msg = when {
                    !ok -> "导出失败，请重试或换个保存位置"
                    count <= 0 -> "当前没有可导出的样本，请先开启采集并握持或滑动手机"
                    else -> "已导出 $count 条个人训练样本（JSONL）"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                refreshTrainingDataUi()
            }
        }
    }

    private val exportTrainCsvLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val uri = res.data?.data
        if (uri != null) {
            PersonalTrainingManager.exportToUri(this, uri, "csv") { ok, count ->
                val msg = when {
                    !ok -> "导出失败，请重试或换个保存位置"
                    count <= 0 -> "当前没有可导出的样本，请先开启采集并握持或滑动手机"
                    else -> "已导出 $count 条个人训练样本（CSV）"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                refreshTrainingDataUi()
            }
        }
    }

    private val trainDataListener: () -> Unit = {
        runOnUiThread { refreshTrainingDataUi() }
    }

    private val exportConfigLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        if (configIoInFlight) {
            Toast.makeText(this, "正在处理配置文件，请稍候…", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        configIoInFlight = true
        val appCtx = applicationContext
        val ver = currentVersionName()
        Toast.makeText(this, "正在保存配置文件…", Toast.LENGTH_SHORT).show()
        backupIoExecutor.execute {
            val ok = try {
                val json = com.gripsense.caller.data.ConfigBackupManager.exportToJson(prefs, ver)
                com.gripsense.caller.data.ConfigBackupManager.writeToUri(appCtx, uri, json)
            } catch (_: Throwable) {
                false
            } finally {
                configIoInFlight = false
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(
                    this,
                    if (ok) "配置与校准存档已保存到指定路径" else "保存失败或超时，请改用「分享配置」保存",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private val importConfigLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        if (configIoInFlight) {
            Toast.makeText(this, "正在处理配置文件，请稍候…", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        configIoInFlight = true
        val appCtx = applicationContext
        Toast.makeText(this, "正在读取配置文件…", Toast.LENGTH_SHORT).show()
        backupIoExecutor.execute {
            val raw = try {
                com.gripsense.caller.data.ConfigBackupManager.readFromUri(appCtx, uri)
            } catch (_: Throwable) {
                null
            } finally {
                configIoInFlight = false
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (raw.isNullOrBlank()) {
                    Toast.makeText(this, "无法读取所选配置文件（或超时/文件超过 1MB）", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                try {
                    val summary = com.gripsense.caller.data.ConfigBackupManager.importFromJson(raw, prefs)
                    CallRuntime.reloadFromBackup()
                    refreshUiAfterConfigRestore()
                    if (UiStyle.isFresh(this) != (prefs.uiStyleName == UiStyle.FRESH)) recreate()
                    val calibInfo = if (summary.calibrationRestored) {
                        "，校准模板 左${summary.leftTemplateCount}/右${summary.rightTemplateCount}"
                    } else ""
                    Toast.makeText(
                        this,
                        "已恢复 ${summary.settingsCount} 项参数设置$calibInfo，并立即生效！",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (t: Throwable) {
                    Toast.makeText(this, "恢复失败：${t.message ?: "文件格式无效"}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val updateDownloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            if (id > 0L && id == prefs.pendingUpdateDownloadId) {
                handlePendingUpdateDownload(silent = false)
            }
        }
    }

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
        UiStyle.applyTheme(this)
        super.onCreate(savedInstanceState)
        setupEdgeToEdge()
        setContentView(R.layout.activity_main)

        prefs = PrefsRepository(this)
        pendingUpdateToDownload = ReleaseUpdate.fromJson(
            savedInstanceState?.getString(KEY_PENDING_UPDATE_TO_DOWNLOAD)
        )
        UpdateInstaller.pruneOldApks(
            this,
            keepFileName = if (prefs.pendingUpdateDownloadId > 0L) prefs.pendingUpdateFileName else null
        )

        scrollView = findViewById(R.id.scrollView)
        bottomBar = findViewById(R.id.bottomBar)
        bottomNav = findViewById(R.id.bottomNav)
        gripVisualizerView = findViewById(R.id.gripVisualizerView)
        gripVisualizerView.setOnClickListener {
            startActivity(Intent(this, com.gripsense.caller.calibration.CalibrationWizardActivity::class.java))
        }
        permissionContainer = findViewById(R.id.permissionContainer)
        simSceneContainer = findViewById(R.id.simSceneContainer)
        settingsSwitchContainer = findViewById(R.id.settingsSwitchContainer)
        labSwitchContainer = findViewById(R.id.labSwitchContainer)
        skinChipContainer = findViewById(R.id.skinChipContainer)
        customColorRow = findViewById(R.id.customColorRow)
        customColorSwatchContainer = findViewById(R.id.customColorSwatchContainer)
        alwaysOnSensorContainer = findViewById(R.id.alwaysOnSensorContainer)
        tvRomInfo = findViewById(R.id.tvRomInfo)
        tvSimStatus = findViewById(R.id.tvSimStatus)
        tvLiveTelemetry = findViewById(R.id.tvLiveTelemetry)
        tvShizukuSummary = findViewById(R.id.tvShizukuSummary)
        tvShizukuDetail = findViewById(R.id.tvShizukuDetail)
        tvEdgeInsetLabel = findViewById(R.id.tvEdgeInsetLabel)
        tvPalmOffsetLabel = findViewById(R.id.tvPalmOffsetLabel)
        tvCapsuleOpacityLabel = findViewById(R.id.tvCapsuleOpacityLabel)
        tvSensitivityLabel = findViewById(R.id.tvSensitivityLabel)
        tvBlacklistList = findViewById(R.id.tvBlacklistList)
        tvCalibrationStatus = findViewById(R.id.tvCalibrationStatus)
        tvMaterialDesc = findViewById(R.id.tvMaterialDesc)
        tvCapsuleFormDesc = findViewById(R.id.tvCapsuleFormDesc)
        tvModelDesc = findViewById(R.id.tvModelDesc)
        tvVersion = findViewById(R.id.tvVersion)
        tvUpdateStatus = findViewById(R.id.tvUpdateStatus)
        tvAutoUpdateSummary = findViewById(R.id.tvAutoUpdateSummary)
        autoUpdateSwitch = findViewById(R.id.switchAutoUpdate)
        tvUpdateBannerTitle = findViewById(R.id.tvUpdateBannerTitle)
        tvUpdateBannerSummary = findViewById(R.id.tvUpdateBannerSummary)
        cardUpdateBanner = findViewById(R.id.cardUpdateBanner)
        dotShizukuSummary = findViewById(R.id.dotShizukuSummary)

        tvRomInfo.text = RomPrivatePermissionRouter.deviceSummary(this)

        // 四个页面由底部导航切换：首页 / 校准 / 实验 / 设置
        bottomNav.setOnItemSelectedListener { item ->
            val index = navIds.indexOf(item.itemId)
            if (index >= 0) showPage(index)
            true
        }
        val initialPage = savedInstanceState?.getInt(KEY_SELECTED_PAGE, 0) ?: 0
        navigateToPage(initialPage)

        tvVersion.text = "v${currentVersionName()}"
        findViewById<View>(R.id.tvAboutAuthor).setOnClickListener {
            openWeb("https://github.com/nekomi66")
        }
        findViewById<View>(R.id.btnOpenRepo).setOnClickListener {
            openWeb("https://github.com/nekomi66/GripSense")
        }
        findViewById<View>(R.id.btnFeedbackEmail).setOnClickListener {
            openBugFeedbackEmail()
        }
        findViewById<View>(R.id.btnExportConfig).setOnClickListener {
            if (configIoInFlight) {
                Toast.makeText(this, "正在处理配置文件，请稍候…", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            try {
                exportConfigLauncher.launch(com.gripsense.caller.data.ConfigBackupManager.defaultBackupFileName())
            } catch (_: Throwable) {
                Toast.makeText(this, "系统文件选择器不可用，请使用「分享配置」保存", Toast.LENGTH_LONG).show()
            }
        }
        findViewById<View>(R.id.btnShareConfig).setOnClickListener {
            if (configIoInFlight) {
                Toast.makeText(this, "正在处理配置文件，请稍候…", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            configIoInFlight = true
            val appCtx = applicationContext
            val ver = currentVersionName()
            backupIoExecutor.execute {
                val shareIntent = try {
                    val json = com.gripsense.caller.data.ConfigBackupManager.exportToJson(prefs, ver)
                    com.gripsense.caller.data.ConfigBackupManager.createShareIntent(appCtx, json)
                } catch (_: Throwable) {
                    null
                } finally {
                    configIoInFlight = false
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (shareIntent != null) {
                        try {
                            startActivity(shareIntent)
                        } catch (_: Throwable) {
                            Toast.makeText(this, "未找到可用的分享应用", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        Toast.makeText(this, "生成分享文件失败", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        findViewById<View>(R.id.btnImportConfig).setOnClickListener {
            if (configIoInFlight) {
                Toast.makeText(this, "正在处理配置文件，请稍候…", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            try {
                importConfigLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            } catch (_: Throwable) {
                Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<View>(R.id.btnLiterature).setOnClickListener {
            showLiteratureDialog()
        }
        findViewById<View>(R.id.btnPrivacyPolicy).setOnClickListener {
            openWeb("https://github.com/nekomi66/GripSense/blob/main/PRIVACY.md")
        }
        findViewById<View>(R.id.btnLicense).setOnClickListener {
            openWeb("https://github.com/nekomi66/GripSense/blob/main/LICENSE")
        }
        findViewById<View>(R.id.btnHomeCalibrate).setOnClickListener {
            navigateToPage(1)
        }
        findViewById<View>(R.id.btnHomePermissions).setOnClickListener {
            navigateToPage(3)
        }
        findViewById<View>(R.id.btnOnboardingCalibrate).setOnClickListener {
            startActivity(Intent(this, CalibrationWizardActivity::class.java))
        }
        findViewById<View>(R.id.btnPhoneDiag).setOnClickListener {
            showPhoneActionDiagnostics()
        }

        setupCloudUi()

        findViewById<View>(R.id.btnRomKeepAlive).setOnClickListener {
            RomPrivatePermissionRouter.openForItem(this, "rom_popup")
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
        findViewById<View>(R.id.btnOpenAdvancedCalibration).setOnClickListener {
            startActivity(
                Intent(this, CalibrationWizardActivity::class.java)
                    .putExtra(CalibrationWizardActivity.EXTRA_ADVANCED_MODE, true)
            )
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

        setupUiStyleSelector()
        applyUiStyleVisuals()
        setupMaterialSegment()
        setupSkinSelector()
        setupCustomColorPicker()
        setupCapsuleFormSegment()
        setupCapsuleExtras()
        setupCapsuleModifiers()
        setupModelSegment()
        setupAlwaysOnSensorSwitch()
        setupSimSceneList()
        setupLabSwitches()
        setupTrainingDataCard()
        setupSettingsSwitches()
        setupSliders()
        setupBlacklistEditor()
        setupSettingsHome()
        if (initialPage == 3) openSettingsSubpage(savedInstanceState?.getInt(KEY_SETTINGS_SUBPAGE, -1) ?: -1)
        setupWindowInsets()
    }

    private fun setupCapsuleFormSegment() {
        val formPairs = listOf(
            R.id.segFormClassic to com.gripsense.caller.overlay.CapsuleFormStyle.CLASSIC_BUTTONS,
            R.id.segFormSwipe to com.gripsense.caller.overlay.CapsuleFormStyle.SWIPE_VERTICAL,
            R.id.segFormBubble to com.gripsense.caller.overlay.CapsuleFormStyle.BUBBLE_SLIM,
            R.id.segFormHorizontal to com.gripsense.caller.overlay.CapsuleFormStyle.HORIZONTAL_BAR,
            R.id.segFormMini to com.gripsense.caller.overlay.CapsuleFormStyle.MINI_FLOATING,
            R.id.segFormTrio to com.gripsense.caller.overlay.CapsuleFormStyle.TRIO,
            R.id.segFormPuck to com.gripsense.caller.overlay.CapsuleFormStyle.PUCK,
            R.id.segFormRibbon to com.gripsense.caller.overlay.CapsuleFormStyle.RIBBON,
            R.id.segFormCard to com.gripsense.caller.overlay.CapsuleFormStyle.CARD,
            R.id.segFormWave to com.gripsense.caller.overlay.CapsuleFormStyle.WAVE
        )
        for ((id, style) in formPairs) {
            findViewById<TextView>(id).setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                selectCapsuleForm(style)
            }
        }
        updateCapsuleFormSelection()
        findViewById<View>(R.id.btnPreviewCapsuleForm).setOnClickListener {
            triggerSimulatedCall(SimScene.STRANGER_NUMBER)
        }
    }

    /** 按键填充方式（实心 / 描边 / 柔和）与「显示来电信息」开关：即时生效并刷新悬浮胶囊。 */
    private fun setupCapsuleExtras() {
        val btnPairs = listOf(
            R.id.segBtnFill to "FILL",
            R.id.segBtnOutline to "OUTLINE",
            R.id.segBtnSoft to "SOFT"
        )
        for ((id, value) in btnPairs) {
            findViewById<TextView>(id).setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                prefs.capsuleButtonStyleName = value
                CallRuntime.refreshOverlayVisuals()
                updateCapsuleExtrasSelection()
            }
        }
        capsuleShowHeadSwitch = findViewById(R.id.switchShowHead)
        findViewById<View>(R.id.rowShowHead).setOnClickListener {
            capsuleShowHeadSwitch?.takeIf { sw -> sw.isEnabled }?.toggle()
        }
        styleSwitch(capsuleShowHeadSwitch!!)
        capsuleShowHeadSwitch!!.isChecked = prefs.capsuleShowHead
        capsuleShowHeadSwitch!!.setOnCheckedChangeListener { _, checked ->
            prefs.capsuleShowHead = checked
            CallRuntime.refreshOverlayVisuals()
        }
        updateCapsuleExtrasSelection()
        updateCapsuleFormSelection()
    }

    private fun updateCapsuleExtrasSelection() {
        val current = com.gripsense.caller.overlay.CapsuleButtonStyle.fromPref(prefs.capsuleButtonStyleName)
        UiStyle.styleSegmentButton(findViewById(R.id.segBtnFill), current == com.gripsense.caller.overlay.CapsuleButtonStyle.FILL)
        UiStyle.styleSegmentButton(findViewById(R.id.segBtnOutline), current == com.gripsense.caller.overlay.CapsuleButtonStyle.OUTLINE)
        UiStyle.styleSegmentButton(findViewById(R.id.segBtnSoft), current == com.gripsense.caller.overlay.CapsuleButtonStyle.SOFT)
        capsuleShowHeadSwitch?.let { sw ->
            if (sw.isChecked != prefs.capsuleShowHead) sw.isChecked = prefs.capsuleShowHead
        }
    }

    private fun selectCapsuleForm(style: com.gripsense.caller.overlay.CapsuleFormStyle) {
        prefs.capsuleFormStyle = style
        CallRuntime.refreshOverlayVisuals()
        updateCapsuleFormSelection()
    }

    /** 外观微调（尺寸 / 圆角 / 高光边框 / 投影 / 滑入动效 / 纵向位置 / 自定义三色）：改动即时作用于悬浮胶囊。 */
    private fun setupCapsuleModifiers() {
        capsuleOptionRefreshers.clear()
        capsuleOptionRefreshers += bindCapsuleOptionRow(
            listOf(R.id.segSizeXS to "XS", R.id.segSizeS to "S", R.id.segSizeM to "M", R.id.segSizeL to "L", R.id.segSizeXL to "XL"),
            { prefs.capsuleSizeName },
            { prefs.capsuleSizeName = it }
        )
        capsuleOptionRefreshers += bindCapsuleOptionRow(
            listOf(R.id.segCornerEdge to "EDGE", R.id.segCornerSquare to "SQUARE", R.id.segCornerRound to "ROUND", R.id.segCornerSoft to "SOFT", R.id.segCornerPill to "PILL"),
            { prefs.capsuleCornerName },
            { prefs.capsuleCornerName = it }
        )
        capsuleOptionRefreshers += bindCapsuleOptionRow(
            listOf(R.id.segEdgeOff to "OFF", R.id.segEdgeStd to "STD", R.id.segEdgeStrong to "STRONG"),
            { prefs.capsuleEdgeName },
            { prefs.capsuleEdgeName = it }
        )
        capsuleOptionRefreshers += bindCapsuleOptionRow(
            listOf(R.id.segShadowOff to "OFF", R.id.segShadowStd to "STD", R.id.segShadowStrong to "STRONG"),
            { prefs.capsuleShadowName },
            { prefs.capsuleShadowName = it }
        )
        capsuleOptionRefreshers += bindCapsuleOptionRow(
            listOf(
                R.id.segAnimSlide to "SLIDE",
                R.id.segAnimFade to "FADE",
                R.id.segAnimZoom to "ZOOM",
                R.id.segAnimNone to "NONE"
            ),
            { prefs.capsuleAnimName },
            { prefs.capsuleAnimName = it }
        )
        capsuleOptionRefreshers += bindCapsuleOptionRow(
            listOf(R.id.segPosMid to "MID", R.id.segPosHigh to "HIGH", R.id.segPosLow to "LOW"),
            { prefs.capsulePositionName },
            { prefs.capsulePositionName = it }
        )

        findViewById<View>(R.id.btnCustomColorA).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            pickCustomCapsuleColor("自定义主色 A", prefs.capsuleCustomColorA) { prefs.capsuleCustomColorA = it }
        }
        findViewById<View>(R.id.btnCustomColorB).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            pickCustomCapsuleColor("自定义辅色 B", prefs.capsuleCustomColorB) { prefs.capsuleCustomColorB = it }
        }
        findViewById<View>(R.id.btnCustomColorGlow).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            pickCustomCapsuleColor("自定义内发光色", prefs.capsuleCustomGlow) { prefs.capsuleCustomGlow = it }
        }
    }

    /** 绑定一排等宽分段按钮：点击写偏好 → 刷新悬浮胶囊 → 更新选中态；返回刷新函数供配置恢复时复用。 */
    private fun bindCapsuleOptionRow(
        options: List<Pair<Int, String>>,
        current: () -> String,
        onSelect: (String) -> Unit
    ): () -> Unit {
        val views = options.map { (id, value) -> findViewById<TextView>(id) to value }
        fun refresh() {
            val cur = current()
            for ((tv, value) in views) {
                UiStyle.styleSegmentButton(tv, value == cur)
            }
        }
        for ((tv, value) in views) {
            tv.setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onSelect(value)
                CallRuntime.refreshOverlayVisuals()
                refresh()
            }
        }
        refresh()
        return { refresh() }
    }

    /** 自定义三色任一通道：选色后切到「自定义」皮肤并刷新色板与悬浮胶囊。 */
    private fun pickCustomCapsuleColor(title: String, initialColor: Int, apply: (Int) -> Unit) {
        showCustomHexColorDialog(title, initialColor) { color ->
            apply(color)
            prefs.capsuleSkinPreset = CapsuleSkinPreset.CUSTOM
            CallRuntime.refreshOverlayVisuals()
            renderSkinChips()
            renderCustomColorSwatches()
        }
    }

    private fun updateCapsuleFormSelection() {
        val current = prefs.capsuleFormStyle
        val dp = resources.displayMetrics.density
        val pairs = listOf(
            R.id.segFormClassic to com.gripsense.caller.overlay.CapsuleFormStyle.CLASSIC_BUTTONS,
            R.id.segFormSwipe to com.gripsense.caller.overlay.CapsuleFormStyle.SWIPE_VERTICAL,
            R.id.segFormBubble to com.gripsense.caller.overlay.CapsuleFormStyle.BUBBLE_SLIM,
            R.id.segFormHorizontal to com.gripsense.caller.overlay.CapsuleFormStyle.HORIZONTAL_BAR,
            R.id.segFormMini to com.gripsense.caller.overlay.CapsuleFormStyle.MINI_FLOATING,
            R.id.segFormTrio to com.gripsense.caller.overlay.CapsuleFormStyle.TRIO,
            R.id.segFormPuck to com.gripsense.caller.overlay.CapsuleFormStyle.PUCK,
            R.id.segFormRibbon to com.gripsense.caller.overlay.CapsuleFormStyle.RIBBON,
            R.id.segFormCard to com.gripsense.caller.overlay.CapsuleFormStyle.CARD,
            R.id.segFormWave to com.gripsense.caller.overlay.CapsuleFormStyle.WAVE
        )
        for ((id, style) in pairs) {
            val tv = findViewById<TextView>(id)
            val selected = style == current
            UiStyle.styleSegmentButton(tv, selected)
        }
        tvCapsuleFormDesc.text = current.description

        // 极简微丸与双段侧条没有来电文字。
        val hasHead = current != com.gripsense.caller.overlay.CapsuleFormStyle.MINI_FLOATING &&
            current != com.gripsense.caller.overlay.CapsuleFormStyle.RIBBON
        val rowShowHead = findViewById<View>(R.id.rowShowHead)
        rowShowHead.isEnabled = hasHead
        rowShowHead.alpha = if (hasHead) 1f else 0.48f
        capsuleShowHeadSwitch?.isEnabled = hasHead
        findViewById<TextView>(R.id.tvShowHeadSubtitle).text = if (hasHead) {
            "姓名、号码与副标题；关闭后只保留头像与按键"
        } else {
            "当前形态不含来电文字，换一个形态后生效"
        }
    }

    private fun setupMaterialSegment() {
        updateMaterialSegmentSelection()
        findViewById<TextView>(R.id.segMatSystem).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            selectMaterial(CapsuleMaterialMode.SYSTEM_BLUR)
        }
        findViewById<TextView>(R.id.segMatFrosted).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            selectMaterial(CapsuleMaterialMode.FROSTED)
        }
        findViewById<TextView>(R.id.segMatLiquid).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            selectMaterial(CapsuleMaterialMode.LIQUID)
        }
        findViewById<TextView>(R.id.segMatSolid).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            selectMaterial(CapsuleMaterialMode.SOLID)
        }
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
            R.id.segMatLiquid to CapsuleMaterialMode.LIQUID,
            R.id.segMatSolid to CapsuleMaterialMode.SOLID
        )
        for ((id, mode) in pairs) {
            val tv = findViewById<TextView>(id)
            val selected = mode == current
            UiStyle.styleSegmentButton(tv, selected)
        }
        tvMaterialDesc.text = when (current) {
            CapsuleMaterialMode.SYSTEM_BLUR -> "原生毛玻璃：Android 12+ 开启系统实时模糊；低版本自动降级为精绘磨砂质感。"
            CapsuleMaterialMode.FROSTED -> "经典磨砂：细腻雾面颗粒噪点 + 柔光顶带 + 多层折射渐变，通透清晰。"
            CapsuleMaterialMode.LIQUID -> "液态玻璃：纯净折射底 + 双层棱线高光 + 入场/触摸时流动的镜面光泽。"
            CapsuleMaterialMode.SOLID -> "纯色：不依赖系统模糊的纯色渐变，最省电，低端机或系统关闭模糊时与预览一致。"
        }
    }

    private fun setupSkinSelector() {
        renderBundleChips()
        renderSkinChips()
    }

    private data class SkinBundle(
        val name: String, val skin: CapsuleSkinPreset, val material: String,
        val corner: String, val edge: String, val shadow: String, val button: String
    )

    private val skinBundles = listOf(
        SkinBundle("樱花糖果", CapsuleSkinPreset.SAKURA, "LIQUID", "PILL", "STRONG", "STD", "SOFT"),
        SkinBundle("暗夜霓虹", CapsuleSkinPreset.CYBER_NEON, "FROSTED", "SOFT", "STRONG", "STRONG", "FILL"),
        SkinBundle("极简白瓷", CapsuleSkinPreset.OBSIDIAN, "SOLID", "SQUARE", "OFF", "STD", "OUTLINE"),
        SkinBundle("深海琉璃", CapsuleSkinPreset.OCEAN, "LIQUID", "ROUND", "STD", "STRONG", "FILL")
    )

    /** 一键套装：同时设定配色 / 材质 / 圆角 / 边框 / 投影 / 按键样式。 */
    private fun renderBundleChips() {
        val box = findViewById<com.google.android.material.chip.ChipGroup>(R.id.skinBundleContainer)
        box.removeAllViews()
        val stroke = UiStyle.color(this, R.attr.gsAccent)
        val text = UiStyle.color(this, R.attr.gsAccent)
        for (b in skinBundles) {
            val chip = TextView(this).apply {
                this.text = b.name
                textSize = 12.5f
                setTextColor(text)
                setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
                minimumHeight = dp(48f)
                gravity = Gravity.CENTER
                isFocusable = true
                background = GradientDrawable().apply {
                    cornerRadius = dp(999f).toFloat()
                    setColor(Color.TRANSPARENT)
                    setStroke(maxOf(1, dp(1f)), stroke)
                }
                setOnClickListener { v ->
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    prefs.capsuleSkinPreset = b.skin
                    prefs.materialModeName = b.material
                    prefs.capsuleCornerName = b.corner
                    prefs.capsuleEdgeName = b.edge
                    prefs.capsuleShadowName = b.shadow
                    prefs.capsuleButtonStyleName = b.button
                    CallRuntime.refreshOverlayVisuals()
                    refreshAppearanceControls()
                    Toast.makeText(this@MainActivity, "已应用套装「${b.name}」", Toast.LENGTH_SHORT).show()
                }
            }
            box.addView(chip)
        }
    }

    private fun renderSkinChips() {
        skinChipContainer.removeAllViews()
        val current = prefs.capsuleSkinPreset
        val selectedBg = UiStyle.color(this, R.attr.gsAccentSoft)
        val selectedStroke = UiStyle.color(this, R.attr.gsAccent)
        val selectedText = UiStyle.color(this, R.attr.gsAccent)
        val normalBg = UiStyle.color(this, R.attr.gsSurface)
        val normalStroke = UiStyle.color(this, R.attr.gsHairline)
        val normalText = UiStyle.color(this, R.attr.gsTextPrimary)

        for (preset in CapsuleSkinPreset.entries) {
            val selected = preset == current
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12f), dp(7f), dp(14f), dp(7f))
                minimumHeight = dp(48f)
                isSelected = selected
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(999f).toFloat()
                    setColor(if (selected) selectedBg else normalBg)
                    setStroke(if (selected) maxOf(2, dp(1.5f)) else maxOf(1, dp(0.75f)), if (selected) selectedStroke else normalStroke)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { view ->
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    prefs.capsuleSkinPreset = preset
                    CallRuntime.refreshOverlayVisuals()
                    renderSkinChips()
                    renderCustomColorSwatches()
                }
            }

            val dotColor = if (preset == CapsuleSkinPreset.CUSTOM) {
                prefs.capsuleCustomTintColor
            } else {
                preset.previewHex
            }
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(10f), dp(10f)).apply {
                    marginEnd = dp(6f)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(dotColor)
                    setStroke(maxOf(1, dp(0.75f)), normalStroke)
                }
            }
            val label = TextView(this).apply {
                text = preset.label
                textSize = 12.5f
                setTextColor(if (selected) selectedText else normalText)
                setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            }
            chip.addView(dot)
            chip.addView(label)
            skinChipContainer.addView(chip)
        }
    }

    private fun setupCustomColorPicker() {
        renderCustomColorSwatches()
        findViewById<View>(R.id.btnCustomHexColor).setOnClickListener {
            showCustomHexColorDialog()
        }
    }

    private fun renderCustomColorSwatches() {
        customColorSwatchContainer.removeAllViews()
        val swatches = ColorPaletteDialog.PRESETS.copyOfRange(0, 12)
        val isCustom = prefs.capsuleSkinPreset == CapsuleSkinPreset.CUSTOM
        val currentRgb = prefs.capsuleCustomTintColor and 0x00FFFFFF
        val ringColor = UiStyle.color(this, R.attr.gsAccent)
        val subtleBorder = UiStyle.color(this, R.attr.gsHairline)

        for (color in swatches) {
            val selected = isCustom && ((color and 0x00FFFFFF) == currentRgb)
            val swatch = View(this).apply {
                isSelected = selected
                contentDescription = "主题色 #%06X".format(color and 0xFFFFFF)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                    if (selected) {
                        setStroke(dp(2.5f), ringColor)
                    } else {
                        setStroke(maxOf(1, dp(0.75f)), subtleBorder)
                    }
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { view ->
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    prefs.capsuleCustomTintColor = color
                    prefs.capsuleSkinPreset = CapsuleSkinPreset.CUSTOM
                    CallRuntime.refreshOverlayVisuals()
                    renderSkinChips()
                    renderCustomColorSwatches()
                }
            }
            customColorSwatchContainer.addView(swatch, dp(44f), dp(44f))
        }
        for ((id, color) in listOf(
            R.id.btnCustomColorA to prefs.capsuleCustomColorA,
            R.id.btnCustomColorB to prefs.capsuleCustomColorB,
            R.id.btnCustomColorGlow to prefs.capsuleCustomGlow
        )) {
            val button = findViewById<com.google.android.material.button.MaterialButton>(id)
            button.iconTint = null
            button.iconSize = dp(20f)
            button.icon = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                setStroke(maxOf(1, dp(1f)), subtleBorder)
            }
        }
    }

    private fun showCustomHexColorDialog() {
        showCustomHexColorDialog("自定义胶囊主题色", prefs.capsuleCustomTintColor) { color ->
            prefs.capsuleCustomTintColor = color
            prefs.capsuleSkinPreset = CapsuleSkinPreset.CUSTOM
            CallRuntime.refreshOverlayVisuals()
            renderSkinChips()
            renderCustomColorSwatches()
        }
    }

    private fun showCustomHexColorDialog(title: String, initialColor: Int, onApply: (Int) -> Unit) {
        ColorPaletteDialog.show(this, title, initialColor, onApply)
    }

    private fun setupAlwaysOnSensorSwitch() {
        alwaysOnSensorSwitch = addSwitchRow(
            alwaysOnSensorContainer,
            "始终保持传感器运行",
            "后台亮屏时持续预热握姿传感器，来电瞬间零延迟判定左右手（息屏自动暂停省电）",
            prefs.alwaysOnSensorEnabled
        ) { enabled ->
            prefs.alwaysOnSensorEnabled = enabled
            CallRuntime.refreshAllRuntimeSettings()
        }
    }

    private fun feedPersonalTrainingTouch(ev: MotionEvent) {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(1f)
        val h = dm.heightPixels.toFloat().coerceAtLeast(1f)
        if (ev.actionMasked == MotionEvent.ACTION_CANCEL || ev.actionMasked == MotionEvent.ACTION_UP) {
            PersonalTrainingManager.onUiTouchPoints(emptyList(), android.os.SystemClock.elapsedRealtime(), w, h)
            return
        }
        if (ev.actionMasked != MotionEvent.ACTION_DOWN && ev.actionMasked != MotionEvent.ACTION_MOVE &&
            ev.actionMasked != MotionEvent.ACTION_POINTER_DOWN && ev.actionMasked != MotionEvent.ACTION_POINTER_UP
        ) return
        val offX = ev.rawX - ev.getX(0)
        val offY = ev.rawY - ev.getY(0)
        val upIdx = if (ev.actionMasked == MotionEvent.ACTION_POINTER_UP) ev.actionIndex else -1
        val list = ArrayList<RawTouchPoint>(ev.pointerCount)
        for (i in 0 until ev.pointerCount) {
            if (i == upIdx) continue
            val pid = ev.getPointerId(i)
            val x = ((ev.getX(i) + offX) / w).coerceIn(0f, 1f)
            val y = ((ev.getY(i) + offY) / h).coerceIn(0f, 1f)
            val major = (ev.getSize(i).coerceAtLeast(0.02f) * 350f).toInt().coerceIn(4, 80)
            list.add(RawTouchPoint(pid % 16, pid + 1, x, y, major, 0))
        }
        PersonalTrainingManager.onUiTouchPoints(list, android.os.SystemClock.elapsedRealtime(), w, h)
    }

    private fun setupTrainingDataCard() {
        findViewById<TextView>(R.id.segTrainLabelLeft).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            prefs.trainingCaptureLabel = "left"
            PersonalTrainingManager.onLabelChanged("left")
            refreshTrainingDataUi()
        }
        findViewById<TextView>(R.id.segTrainLabelRight).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            prefs.trainingCaptureLabel = "right"
            PersonalTrainingManager.onLabelChanged("right")
            refreshTrainingDataUi()
        }
        findViewById<View>(R.id.btnToggleTrainCapture).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            try {
                val next = !prefs.trainingCaptureEnabled
                prefs.trainingCaptureEnabled = next
                PersonalTrainingManager.onCaptureStateChanged(next)
                if (next) {
                    Toast.makeText(
                        this,
                        "已开始采集（${if (prefs.trainingCaptureLabel == "left") "左手" else "右手"}）：自然握持手机或滑动屏幕即可自动记录",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(this, "已停止采集，数据已保存在本机，可直接导出或发给我", Toast.LENGTH_SHORT).show()
                }
                refreshTrainingDataUi()
            } catch (t: Throwable) {
                android.util.Log.e("GripSense", "toggle training capture failed", t)
                Toast.makeText(this, "操作失败：${t.javaClass.simpleName}", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<View>(R.id.btnExportTrainJsonl).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            launchTrainingExport("jsonl", "application/octet-stream", exportTrainJsonlLauncher)
        }
        findViewById<View>(R.id.btnExportTrainCsv).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            launchTrainingExport("csv", "text/csv", exportTrainCsvLauncher)
        }
        findViewById<View>(R.id.btnSendTrainData)?.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            sendTrainDataByEmail()
        }
        findViewById<View>(R.id.btnClearTrainData).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("清空全部个人训练数据？")
                .setMessage("将删除已采集的全部样本及本机存档，此操作不可恢复。建议先导出备份。")
                .setPositiveButton("全部删除") { _, _ ->
                    PersonalTrainingManager.clearAll()
                    Toast.makeText(this, "个人训练数据已清空", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("取消", null)
                .show()
        }
        refreshTrainingDataUi()
    }

    private fun launchTrainingExport(
        format: String,
        mime: String,
        launcher: androidx.activity.result.ActivityResultLauncher<Intent>
    ) {
        val total = PersonalTrainingManager.summaryCounts().first
        if (total <= 0 && !prefs.trainingCaptureEnabled) {
            Toast.makeText(this, "当前暂无已采集样本，请先点击「开始采集」握持或滑动手机", Toast.LENGTH_SHORT).show()
            return
        }
        val fileName = PersonalTrainingManager.defaultExportFileName(format)
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
            putExtra(Intent.EXTRA_TITLE, fileName)
        }
        try {
            launcher.launch(intent)
        } catch (_: Throwable) {
            // 部分系统无 SAF 文件选择器时，直接保存到应用外部下载目录并提示路径
            val dir = getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS) ?: filesDir
            val outFile = java.io.File(dir, fileName)
            PersonalTrainingManager.exportToFile(outFile, format) { ok, count ->
                val msg = when {
                    !ok -> "导出失败，请重试"
                    count <= 0 -> "当前没有可导出的样本，请先开启采集"
                    else -> "已导出 $count 条样本到：${outFile.absolutePath}"
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                refreshTrainingDataUi()
            }
        }
    }

    private fun refreshTrainingDataUi() {
        if (!::prefs.isInitialized) return
        val statusTv = findViewById<TextView>(R.id.tvTrainCaptureStatus) ?: return
        val hintTv = findViewById<TextView>(R.id.tvTrainChannelHint) ?: return
        val btnToggle = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnToggleTrainCapture) ?: return
        val segL = findViewById<TextView>(R.id.segTrainLabelLeft)
        val segR = findViewById<TextView>(R.id.segTrainLabelRight)
        UiStyle.styleSegmentButton(segL, prefs.trainingCaptureLabel == "left")
        UiStyle.styleSegmentButton(segR, prefs.trainingCaptureLabel == "right")

        val (total, lCount, rCount) = PersonalTrainingManager.summaryCounts()
        val enabled = prefs.trainingCaptureEnabled
        val labelText = if (prefs.trainingCaptureLabel == "left") "左手" else "右手"
        statusTv.text = if (enabled) {
            "● 正在采集（当前标签：$labelText）\n已存样本：左手 $lCount 条 · 右手 $rCount 条（共 $total 条）"
        } else {
            "未在采集 · 已存样本：左手 $lCount 条 · 右手 $rCount 条（共 $total 条）"
        }
        statusTv.setTextColor(
            if (enabled) UiStyle.color(this, R.attr.gsAccent) else UiStyle.color(this, R.attr.gsTextPrimary)
        )
        btnToggle.text = if (enabled) "停止采集" else "开始采集"
        hintTv.text = when {
            enabled && PersonalTrainingManager.activeChannel == "shizuku_global" ->
                "正在采集：传感器（每 1.5 秒自动记一条）+ 全局滑动轨迹（回到桌面或其他 App 滑动也会记录）。当前标签为「$labelText」，换手前请先切换标签或停止。"
            enabled ->
                "正在采集：传感器（每 1.5 秒自动记一条）+ 本页面滑动轨迹。自然握持手机或在页面滑动即可累计样本；当前标签为「$labelText」，换手前请先切换标签或停止。"
            else -> "提示：开启后会同时采集传感器数据与滑动轨迹；建议左右手各采集 20–60 条后点击「发给我」。"
        }

        val container = findViewById<LinearLayout>(R.id.trainSampleListContainer) ?: return
        container.removeAllViews()
        val dp = resources.displayMetrics.density
        val recent = PersonalTrainingManager.recentSamples(8)
        if (recent.isEmpty()) {
            val emptyTv = TextView(this)
            emptyTv.text = "（暂无样本）"
            emptyTv.textSize = 12f
            emptyTv.setTextColor(UiStyle.color(this, R.attr.gsTextSecondary))
            emptyTv.setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
            container.addView(emptyTv)
            return
        }
        for (s in recent) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())

            val info = TextView(this)
            val kind = if (s.sampleType == com.gripsense.caller.engine.PersonalTrainingSample.TYPE_IMU) "传感器" else "滑动"
            val unit = if (s.sampleType == com.gripsense.caller.engine.PersonalTrainingSample.TYPE_IMU) "帧" else "点"
            info.text = "${if (s.label == "left") "左" else "右"}手 · $kind · ${s.nPoints}$unit · ${"%.2f".format(s.durationMs / 1000f)}s"
            info.textSize = 12.5f
            info.setTextColor(UiStyle.color(this, R.attr.gsTextPrimary))
            val lpInfo = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            row.addView(info, lpInfo)

            fun smallBtn(label: String, onClick: () -> Unit): TextView {
                val tv = TextView(this)
                tv.text = label
                tv.textSize = 12.5f
                tv.setTextColor(UiStyle.color(this, R.attr.gsAccent))
                tv.setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
                tv.minWidth = (36 * dp).toInt()
                tv.minHeight = (36 * dp).toInt()
                tv.gravity = Gravity.CENTER
                tv.isClickable = true
                tv.isFocusable = true
                tv.setOnClickListener { onClick() }
                return tv
            }
            row.addView(smallBtn("左") { PersonalTrainingManager.relabel(s.sampleId, "left") })
            row.addView(smallBtn("右") { PersonalTrainingManager.relabel(s.sampleId, "right") })
            row.addView(smallBtn("删") { PersonalTrainingManager.deleteSample(s.sampleId) })
            container.addView(row)
        }
    }

    private fun setupUiStyleSelector() {
        updateUiStyleSegmentSelection()
        // segStyle1 = 原风格（默认），segStyle2 = 新风格
        findViewById<TextView>(R.id.segStyle1).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            selectUiStyle(UiStyle.ORIGINAL)
        }
        findViewById<TextView>(R.id.segStyle2).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            selectUiStyle(UiStyle.FRESH)
        }
    }

    private fun selectUiStyle(styleName: String) {
        if (prefs.uiStyleName == styleName) return
        prefs.uiStyleName = styleName
        recreate()
    }

    private fun updateUiStyleSegmentSelection() {
        val isOriginal = prefs.uiStyleName != UiStyle.FRESH
        UiStyle.styleSegmentButton(findViewById(R.id.segStyle1), isOriginal)
        UiStyle.styleSegmentButton(findViewById(R.id.segStyle2), !isOriginal)
    }

    private fun applyUiStyleVisuals() {
        updateUiStyleSegmentSelection()
        applyBottomBarStyle()
    }

    private fun applyBottomBarStyle() {
        val fresh = prefs.uiStyleName == UiStyle.FRESH
        val dp = resources.displayMetrics.density
        val lp = bottomNav.layoutParams as LinearLayout.LayoutParams
        if (fresh) {
            bottomBar.setBackgroundColor(Color.TRANSPARENT)
            bottomNav.background = ContextCompat.getDrawable(this, R.drawable.bg_bottom_nav_pill)
            bottomNav.backgroundTintList = null
            bottomNav.elevation = 4f * dp
            lp.leftMargin = (16 * dp).toInt()
            lp.rightMargin = (16 * dp).toInt()
            lp.topMargin = (8 * dp).toInt()
            lp.bottomMargin = (8 * dp).toInt()
            findViewById<View>(R.id.bottomBarDivider).visibility = View.GONE
        } else {
            bottomBar.setBackgroundColor(UiStyle.color(this, R.attr.gsCardBg))
            bottomNav.setBackgroundColor(UiStyle.color(this, R.attr.gsCardBg))
            bottomNav.elevation = 0f
            lp.leftMargin = 0
            lp.rightMargin = 0
            lp.topMargin = 0
            lp.bottomMargin = 0
            findViewById<View>(R.id.bottomBarDivider).visibility = View.VISIBLE
        }
        bottomNav.layoutParams = lp
        bottomBar.requestLayout()
    }

    private fun setupModelSegment() {
        updateModelSegmentSelection()
        findViewById<TextView>(R.id.segModelNew).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            selectModel(HandModelMode.LING_SEQ)
        }
        findViewById<TextView>(R.id.segModelBlend).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            selectModel(HandModelMode.BLEND)
        }
        findViewById<TextView>(R.id.segModelClassic).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            selectModel(HandModelMode.CLASSIC)
        }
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
            R.id.segModelNew to HandModelMode.LING_SEQ,
            R.id.segModelBlend to HandModelMode.BLEND,
            R.id.segModelClassic to HandModelMode.CLASSIC
        )
        for ((id, mode) in pairs) {
            val tv = findViewById<TextView>(id)
            UiStyle.styleSegmentButton(tv, mode == current)
        }
        tvModelDesc.text = when (current) {
            HandModelMode.LING_SEQ ->
                "灵序模型（默认推荐）：真正基于时序序列与物理几何的轻量网络（12,484 参数），内置镜像对称不偏科；未见用户单段准确率 91.91%，全量分组验证用户级 97.74%。"
            HandModelMode.BLEND ->
                "混合模式：灵序时序模型与经典内置模型按 70/30 共同投票，兼顾时序几何与经典样本近邻。"
            HandModelMode.CLASSIC ->
                "经典模型：之前的内置数据集模型（kNN + 位置基逻辑回归 + 概率表），用于对比或回退。"
            HandModelMode.NEW_LR ->
                "灵序模型（默认推荐）：已自动升级到新版时序几何模型。"
        } + " 个人校准模板优先级不变。"
    }

    private fun setupSimSceneList() {
        data class SceneRow(val scene: SimScene, val iconRes: Int, val title: String, val desc: String, val tint: Int)

        val rows = listOf(
            SceneRow(SimScene.LONG_NAME, R.drawable.ic_person_24, "已存长姓名", "跑马灯 + 微缩圆头像 · 由当前握姿决定弹出侧与高度", UiStyle.color(this, R.attr.gsAccent)),
            SceneRow(SimScene.STRANGER_NUMBER, R.drawable.ic_call_24, "陌生 11 位长号", "微缩分段数字 + 归属地/骚扰提示", ContextCompat.getColor(this, R.color.apple_orange)),
            SceneRow(SimScene.WECHAT_VIDEO, R.drawable.ic_videocam_24, "【实验功能】微信视频/语音来电", "实验功能（默认关闭 · 需在设置中手动开启）· 摄像机接听图标 + 「视频」高亮", UiStyle.color(this, R.attr.gsGreen)),
            SceneRow(SimScene.WECHAT_CLONE, R.drawable.ic_groups_24, "【实验功能】分身微信来电", "实验功能（默认关闭 · 需在设置中手动开启）· 双开识别 · 橙色分身角标", ContextCompat.getColor(this, R.color.apple_purple)),
            SceneRow(SimScene.EAR_PICKUP_PANEL, R.drawable.ic_speaker_24, "贴耳拿离二次面板", "免提/静音/挂断三键模式预览", UiStyle.color(this, R.attr.gsAccent))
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
            setBackgroundColor(UiStyle.color(this@MainActivity, R.attr.gsHairline))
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
            SettingSpec("privacy", "锁屏隐私脱敏", "锁定时显示「张* / 新来电」，解锁自动恢复", prefs.privacyRedactEnabled) {
                prefs.privacyRedactEnabled = it
                CallRuntime.refreshPrivacySettingNow()
            },
            SettingSpec("btMic", "蓝牙通话静音键", "蓝牙耳机连接时二次面板显示麦克风静音键", prefs.bluetoothMicMuteMode) {
                prefs.bluetoothMicMuteMode = it
                CallRuntime.refreshOverlayVisuals()
            },
            SettingSpec("telemetry", "顶部悬浮遥测条", "在状态栏下方显示实时 S 值、握位高度与门控状态", prefs.telemetryEnabled && Settings.canDrawOverlays(this)) {
                if (it && !Settings.canDrawOverlays(this)) {
                    telemetrySwitch?.isChecked = false
                    Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
                    RomPrivatePermissionRouter.openForItem(this, "overlay")
                } else {
                    CallRuntime.setTelemetryEnabled(it)
                }
            },
            SettingSpec("avoid", "相机/游戏自动避让", "真实来电遇到相机/游戏/投屏时静默避让", prefs.autoAvoidCameraGame) {
                prefs.autoAvoidCameraGame = it
            },
            SettingSpec("landscapeHide", "横屏时不显示胶囊", "转为横屏时不弹出，转回竖屏后恢复", prefs.landscapeHideCapsule) {
                prefs.landscapeHideCapsule = it
                CallRuntime.refreshOverlayVisuals()
            },
            SettingSpec(
                "voipWechat",
                "实验功能 · 微信语音/视频来电联动",
                "关闭后仅接管系统电话，不弹出微信/QQ/钉钉等第三方通话胶囊",
                prefs.voipWechatEnabled
            ) {
                prefs.voipWechatEnabled = it
            },
            SettingSpec(
                "cloneApp",
                "实验功能 · 分身微信/应用双开识别",
                "关闭后忽略应用分身/双开空间来电通知",
                prefs.cloneAppSupportEnabled
            ) {
                prefs.cloneAppSupportEnabled = it
            },
            SettingSpec(
                "voipA11y",
                "实验功能 · 无障碍辅助接听/挂断（微信/VoIP）",
                "微信等无原生接听接口时唤起通话界面并自动识别点击接听/挂断键（支持 Shizuku 一键激活与守护）",
                prefs.voipAccessibilityAssistEnabled
            ) { enabled ->
                prefs.voipAccessibilityAssistEnabled = enabled
                if (enabled && !com.gripsense.caller.service.VoipCallAccessibilityService.isConnected()) {
                    if (ShizukuManager.isReady()) {
                        shizukuIoExecutor.execute {
                            val ok = ShizukuManager.enableVoipAccessibilitySilent(this)
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                if (ok) {
                                    Toast.makeText(this, "已通过 Shizuku 一键激活无障碍辅助并开启守护", Toast.LENGTH_LONG).show()
                                } else {
                                    Toast.makeText(this, "Shizuku 激活未生效，请手动开启无障碍服务", Toast.LENGTH_LONG).show()
                                    RomPrivatePermissionRouter.openForItem(this, "a11y")
                                }
                                refreshPermissionCards()
                            }
                        }
                    } else {
                        Toast.makeText(this, "请在无障碍设置中开启「智感握姿 · 微信/VoIP 无障碍辅助」", Toast.LENGTH_LONG).show()
                        RomPrivatePermissionRouter.openForItem(this, "a11y")
                    }
                }
            }
        )

        settingsSwitchContainer.removeAllViews()
        for ((idx, spec) in specs.withIndex()) {
            val sw = addSwitchRow(settingsSwitchContainer, spec.title, spec.subtitle, spec.initial, spec.onChange)
            if (spec.key == "defaultSide") defaultSideSwitch = sw
            if (spec.key == "telemetry") telemetrySwitch = sw
            if (idx < specs.lastIndex) addHairline(settingsSwitchContainer, marginStartDp = 16f)
        }
    }

    private fun refreshAppearanceControls() {
        updateMaterialSegmentSelection()
        updateCapsuleFormSelection()
        updateCapsuleExtrasSelection()
        renderSkinChips()
        renderCustomColorSwatches()
        for (refresh in capsuleOptionRefreshers) refresh()
    }

    private fun refreshUiAfterConfigRestore() {
        refreshAppearanceControls()
        updateModelSegmentSelection()
        alwaysOnSensorSwitch?.let { sw ->
            if (sw.isChecked != prefs.alwaysOnSensorEnabled) {
                sw.isChecked = prefs.alwaysOnSensorEnabled
            }
        }
        setupSettingsSwitches()
        syncSlidersFromPrefs()
        updateBlacklistText()
        refreshCalibrationCard()
        refreshPermissionCards()
        syncAutoUpdateUi()
        refreshUpdateStatus()
        refreshSettingsHomeSummaries()
        scheduleNextAutoUpdateCheck()
    }

    private fun refreshCalibrationCard() {
        findViewById<android.view.View>(R.id.cardOnboarding).visibility =
            if (prefs.calibrationDone) android.view.View.GONE else android.view.View.VISIBLE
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
            "未校准（默认参数）：运行约 10 秒向导可标定个人翻腕极性、重力倾角偏置、左右手握姿原型与热区高度。"
        }
    }

    private fun syncDefaultSideSwitch() {
        val sw = defaultSideSwitch ?: return
        val wantRight = prefs.defaultSide == HandSide.RIGHT
        if (sw.isChecked != wantRight) {
            sw.isChecked = wantRight
        }
    }

    private fun syncTelemetrySwitch() {
        val sw = telemetrySwitch ?: return
        val wantOn = prefs.telemetryEnabled && Settings.canDrawOverlays(this)
        if (sw.isChecked != wantOn) {
            sw.isChecked = wantOn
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
        val onColor = UiStyle.color(this, R.attr.gsSwitchOn)
        val grayTrack = UiStyle.color(this, R.attr.gsSwitchTrack)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        sw.trackTintList = ColorStateList(states, intArrayOf(onColor, grayTrack))
        sw.thumbTintList = ColorStateList.valueOf(Color.WHITE)
        sw.trackDecorationTintList = ColorStateList.valueOf(Color.TRANSPARENT)
    }

    private fun syncSlidersFromPrefs() {
        val sliderEdge = findViewById<Slider>(R.id.seekEdgeInset)
        val sliderPalm = findViewById<Slider>(R.id.seekPalmOffset)
        val sliderOpacity = findViewById<Slider>(R.id.seekCapsuleOpacity)
        val sliderBlur = findViewById<Slider>(R.id.seekBlurRadius)
        val sliderSensitivity = findViewById<Slider>(R.id.seekSensitivity)

        suppressSliderCallback = true
        sliderEdge.value = prefs.edgeSafeInsetDp.toFloat().coerceIn(0f, 6f)
        sliderPalm.value = prefs.palmYOffsetDp.toFloat().coerceIn(40f, 60f)
        sliderOpacity.value = prefs.capsuleOpacityPercent.toFloat().coerceIn(30f, 100f)
        sliderBlur.value = prefs.capsuleBlurRadiusDp.toFloat().coerceIn(0f, 30f)
        sliderSensitivity.value = prefs.responseSensitivity.toFloat().coerceIn(0f, 100f)
        suppressSliderCallback = false
        updateEdgeLabel(sliderEdge.value.roundToInt())
        updatePalmLabel(sliderPalm.value.roundToInt())
        updateCapsuleOpacityLabel(sliderOpacity.value.roundToInt())
        updateCapsuleBlurLabel(sliderBlur.value.roundToInt())
        updateSensitivityLabel(sliderSensitivity.value.roundToInt())
    }

    private fun setupSliders() {
        val sliderEdge = findViewById<Slider>(R.id.seekEdgeInset)
        val sliderPalm = findViewById<Slider>(R.id.seekPalmOffset)
        val sliderOpacity = findViewById<Slider>(R.id.seekCapsuleOpacity)
        val sliderBlur = findViewById<Slider>(R.id.seekBlurRadius)
        val sliderSensitivity = findViewById<Slider>(R.id.seekSensitivity)

        syncSlidersFromPrefs()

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

        sliderOpacity.addOnChangeListener { _, value, fromUser ->
            val v = value.roundToInt()
            updateCapsuleOpacityLabel(v)
            if (suppressSliderCallback || !fromUser) return@addOnChangeListener
            prefs.capsuleOpacityPercent = v
            CallRuntime.refreshOverlayVisuals()
        }

        sliderBlur.addOnChangeListener { _, value, fromUser ->
            val v = value.roundToInt()
            updateCapsuleBlurLabel(v)
            if (suppressSliderCallback || !fromUser) return@addOnChangeListener
            prefs.capsuleBlurRadiusDp = v
            CallRuntime.refreshOverlayVisuals()
        }

        sliderSensitivity.addOnChangeListener { _, value, fromUser ->
            val v = value.roundToInt()
            updateSensitivityLabel(v)
            if (suppressSliderCallback || !fromUser) return@addOnChangeListener
            prefs.responseSensitivity = v
            CallRuntime.refreshAllRuntimeSettings()
        }
    }

    private data class InstalledAppItem(
        val packageName: String,
        val label: String,
        val isSystem: Boolean
    )

    private fun setupBlacklistEditor() {
        val input = findViewById<EditText>(R.id.etBlacklistInput)
        updateBlacklistText()
        findViewById<View>(R.id.btnPickBlacklistApps).setOnClickListener {
            openInstalledAppPickerDialog()
        }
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

    private fun openInstalledAppPickerDialog() {
        val btn = findViewById<View>(R.id.btnPickBlacklistApps)
        btn.isEnabled = false
        Toast.makeText(this, "正在读取本机已安装应用列表…", Toast.LENGTH_SHORT).show()
        val appCtx = applicationContext
        val currentSelected = LinkedHashSet(prefs.blacklistPackages)
        val selfPkg = packageName

        backupIoExecutor.execute {
            val items = loadInstalledAppsList(appCtx, selfPkg)
            runOnUiThread {
                btn.isEnabled = true
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (items.isEmpty()) {
                    Toast.makeText(this, "未读取到已安装应用，可在系统权限管理中允许「读取应用列表」或手动输入包名", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                showInstalledAppPickerDialog(items, currentSelected)
            }
        }
    }

    private fun loadInstalledAppsList(context: Context, selfPkg: String): List<InstalledAppItem> {
        val pm = context.packageManager
        val map = LinkedHashMap<String, InstalledAppItem>()
        try {
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(launcherIntent, 0)
            for (ri in resolved) {
                val ai = ri.activityInfo?.applicationInfo ?: continue
                val pkg = ai.packageName ?: continue
                if (pkg == selfPkg || map.containsKey(pkg)) continue
                val label = runCatching { ri.loadLabel(pm).toString().trim() }.getOrNull().orEmpty().ifBlank { pkg }
                val isSys = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 &&
                    (ai.flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                map[pkg] = InstalledAppItem(pkg, label, isSys)
            }
        } catch (_: Throwable) {
        }
        try {
            val installed = pm.getInstalledApplications(0)
            for (ai in installed) {
                val pkg = ai.packageName ?: continue
                if (pkg == selfPkg || map.containsKey(pkg)) continue
                val label = runCatching { pm.getApplicationLabel(ai).toString().trim() }.getOrNull().orEmpty().ifBlank { pkg }
                val isSys = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 &&
                    (ai.flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                map[pkg] = InstalledAppItem(pkg, label, isSys)
            }
        } catch (_: Throwable) {
        }
        return map.values.sortedWith(
            compareBy<InstalledAppItem> { it.isSystem }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
        )
    }

    private fun showInstalledAppPickerDialog(
        allItems: List<InstalledAppItem>,
        selectedSet: MutableSet<String>
    ) {
        val pm = packageManager
        val iconCache = HashMap<String, android.graphics.drawable.Drawable?>()
        var query = ""
        var showSystem = false
        val filtered = ArrayList<InstalledAppItem>()

        val searchBox = EditText(this).apply {
            hint = "搜索应用名或包名…"
            setSingleLine(true)
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_segment_track)
            textSize = 13.5f
        }
        val cbSystem = android.widget.CheckBox(this).apply {
            text = "显示系统应用"
            textSize = 12.5f
            setTextColor(UiStyle.color(this@MainActivity, R.attr.gsTextSecondary))
        }
        val tvCount = TextView(this).apply {
            textSize = 12f
            setTextColor(UiStyle.color(this@MainActivity, R.attr.gsAccent))
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(6f), 0, dp(4f))
            addView(cbSystem, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(tvCount)
        }

        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount(): Int = filtered.size
            override fun getItem(position: Int): InstalledAppItem = filtered[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View {
                val row = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(dp(6f), dp(9f), dp(6f), dp(9f))
                    val iv = ImageView(this@MainActivity).apply {
                        id = android.R.id.icon
                        layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f)).apply { marginEnd = dp(10f) }
                    }
                    val textCol = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        addView(TextView(this@MainActivity).apply {
                            id = android.R.id.text1
                            textSize = 14f
                            setTextColor(UiStyle.color(this@MainActivity, R.attr.gsTextPrimary))
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        })
                        addView(TextView(this@MainActivity).apply {
                            id = android.R.id.text2
                            textSize = 11.5f
                            setTextColor(UiStyle.color(this@MainActivity, R.attr.gsTextSecondary))
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        })
                    }
                    val cb = android.widget.CheckBox(this@MainActivity).apply {
                        id = android.R.id.checkbox
                        isClickable = false
                        isFocusable = false
                    }
                    addView(iv)
                    addView(textCol)
                    addView(cb)
                }
                val item = filtered[position]
                val iv = row.findViewById<ImageView>(android.R.id.icon)
                val tv1 = row.findViewById<TextView>(android.R.id.text1)
                val tv2 = row.findViewById<TextView>(android.R.id.text2)
                val cb = row.findViewById<android.widget.CheckBox>(android.R.id.checkbox)

                tv1.text = item.label
                tv2.text = item.packageName
                cb.isChecked = selectedSet.contains(item.packageName)
                val icon = iconCache.getOrPut(item.packageName) {
                    runCatching { pm.getApplicationIcon(item.packageName) }.getOrNull()
                }
                if (icon != null) {
                    iv.setImageDrawable(icon)
                } else {
                    iv.setImageResource(R.drawable.ic_call_24)
                }
                return row
            }
        }

        fun rebuildList() {
            val q = query.trim().lowercase(Locale.ROOT)
            filtered.clear()
            for (item in allItems) {
                val isSel = selectedSet.contains(item.packageName)
                if (!showSystem && item.isSystem && !isSel) continue
                if (q.isNotEmpty() &&
                    !item.label.lowercase(Locale.ROOT).contains(q) &&
                    !item.packageName.lowercase(Locale.ROOT).contains(q)
                ) continue
                filtered.add(item)
            }
            filtered.sortWith(
                compareByDescending<InstalledAppItem> { selectedSet.contains(it.packageName) }
                    .thenBy { it.isSystem }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
            )
            tvCount.text = "已选 ${selectedSet.size} 个"
            adapter.notifyDataSetChanged()
        }

        val listView = android.widget.ListView(this).apply {
            this.adapter = adapter
            divider = null
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(360f))
            setOnItemClickListener { _, _, position, _ ->
                val item = filtered.getOrNull(position) ?: return@setOnItemClickListener
                if (!selectedSet.remove(item.packageName)) {
                    selectedSet.add(item.packageName)
                }
                tvCount.text = "已选 ${selectedSet.size} 个"
                adapter.notifyDataSetChanged()
            }
        }

        searchBox.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                query = s?.toString().orEmpty()
                rebuildList()
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        cbSystem.setOnCheckedChangeListener { _, isChecked ->
            showSystem = isChecked
            rebuildList()
        }

        rebuildList()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(10f), dp(18f), dp(4f))
            addView(searchBox)
            addView(topBar)
            addView(listView)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("选择不再弹出智感胶囊的应用")
            .setView(root)
            .setPositiveButton("保存名单") { _, _ ->
                prefs.blacklistPackages = LinkedHashSet(selectedSet)
                updateBlacklistText()
                Toast.makeText(this, "已更新名单（共 ${selectedSet.size} 个应用）", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun updateBlacklistText() {
        val set = prefs.blacklistPackages.sorted()
        val container = findViewById<LinearLayout>(R.id.blacklistAppsContainer)
        container.removeAllViews()
        if (set.isEmpty()) {
            tvBlacklistList.text = "当前名单为空（打开所有应用时均正常弹出胶囊；模拟演示不受名单限制）"
            return
        }
        tvBlacklistList.text = "已加入名单（共 ${set.size} 个，点击右侧可单独移除）："
        val pm = packageManager
        for ((idx, pkg) in set.withIndex()) {
            val appLabel = runCatching {
                val ai = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(ai).toString().trim()
            }.getOrNull().orEmpty().ifBlank { pkg }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(10f), dp(7f), dp(6f), dp(7f))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10f).toFloat()
                    setColor(UiStyle.color(this@MainActivity, R.attr.gsSurface))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) topMargin = dp(6f)
                }
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(this@MainActivity).apply {
                    text = appLabel
                    textSize = 13f
                    setTextColor(UiStyle.color(this@MainActivity, R.attr.gsTextPrimary))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                if (appLabel != pkg) {
                    addView(TextView(this@MainActivity).apply {
                        text = pkg
                        textSize = 11f
                        setTextColor(UiStyle.color(this@MainActivity, R.attr.gsTextSecondary))
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                }
            }
            val removeBtn = TextView(this).apply {
                text = "移除"
                textSize = 12f
                setTextColor(UiStyle.color(this@MainActivity, R.attr.gsRed))
                setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
                setOnClickListener {
                    val next = prefs.blacklistPackages
                    next.remove(pkg)
                    prefs.blacklistPackages = next
                    updateBlacklistText()
                }
            }
            row.addView(textCol)
            row.addView(removeBtn)
            container.addView(row)
        }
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
                if (isFinishing || isDestroyed) return@runOnUiThread
                quickLearnRunning = false
                btnL.isEnabled = true
                btnR.isEnabled = true
                btnL.text = "左手握稳点我"
                btnR.text = "右手握稳点我"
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

    private fun updateCapsuleOpacityLabel(v: Int) {
        tvCapsuleOpacityLabel.text = "胶囊透明度：$v%"
    }

    private fun updateCapsuleBlurLabel(v: Int) {
        findViewById<TextView>(R.id.tvCapsuleBlurLabel).text = "毛玻璃模糊：${v}dp"
    }

    private fun updateSensitivityLabel(v: Int) {
        val desc = when {
            v <= 33 -> "稳重防误切"
            v <= 66 -> "标准均衡"
            else -> "极速跟手"
        }
        tvSensitivityLabel.text = "响应灵敏度：$v · $desc"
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
            ShizukuManager.ConnectionState.CONNECTED -> UiStyle.color(this, R.attr.gsGreen)
            ShizukuManager.ConnectionState.NEED_PERMISSION, ShizukuManager.ConnectionState.BINDING ->
                ContextCompat.getColor(this, R.color.apple_orange)
            else -> UiStyle.color(this, R.attr.gsTextSecondary)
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
            val binderAlive = ShizukuManager.pingBinderSafe()
            renderShizukuDetail(st, binderAlive, ShizukuManager.lastTouchMonitorStatus)
            if (st == ShizukuManager.ConnectionState.CONNECTED) {
                shizukuIoExecutor.execute {
                    val freshProbe = ShizukuManager.refreshTouchMonitorStatus()
                    val freshAlive = ShizukuManager.pingBinderSafe()
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (ShizukuManager.state == ShizukuManager.ConnectionState.CONNECTED) {
                            renderShizukuDetail(ShizukuManager.ConnectionState.CONNECTED, freshAlive, freshProbe)
                        }
                    }
                }
            }
        }
    }

    private fun renderShizukuDetail(
        st: ShizukuManager.ConnectionState,
        binderAlive: Boolean,
        probeStatus: String
    ) {
        tvShizukuDetail.text = buildString {
            append("连接状态：${st.name} · Binder ${if (binderAlive) "存活" else "未收到"}\n")
            if (st == ShizukuManager.ConnectionState.CONNECTED) {
                append("探针状态：$probeStatus\n")
            }
            append("能力说明：Shizuku 接通后开启全局边缘掌触/拇指触控流，精准识别左右手与握持高度；未连接时自动降级纯 IMU 融合。")
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_MOVE ||
            ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            CallRuntime.onUiMotionTouch(this, ev, currentFocus is EditText)
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL,
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> feedPersonalTrainingTouch(ev)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onStart() {
        super.onStart()
        isStarted = true
        CallRuntime.setForegroundPreviewActive(currentPage == 0)
        mainHandlerShizuku.removeCallbacks(shizukuUiRefreshRunnable)
        mainHandlerShizuku.post(shizukuUiRefreshRunnable)
        registerDownloadReceiver()
        refreshCachedUpdateBannerFromPrefs()
        maybeAutoCloud()
        scheduleNextAutoUpdateCheck()
        handlePendingUpdateDownload(silent = true)
    }

    override fun onResume() {
        super.onResume()
        PersonalTrainingManager.removeListener(trainDataListener)
        PersonalTrainingManager.addListener(trainDataListener)
        refreshTrainingDataUi()
        OverlayEventBus.listener = { message -> tvSimStatus.text = message }
        OverlayEventBus.telemetryListener = { text -> tvLiveTelemetry.text = text }
        OverlayEventBus.gripStateListener = { state -> gripVisualizerView.updateState(state) }
        tvSimStatus.text = OverlayEventBus.lastMessage
        tvLiveTelemetry.text = OverlayEventBus.lastTelemetry
        gripVisualizerView.updateState(OverlayEventBus.lastGripState)
        syncDefaultSideSwitch()
        syncTelemetrySwitch()
        syncAutoUpdateUi()

        refreshCalibrationCard()

        CallRuntime.refreshAllRuntimeSettings()
        ShizukuManager.refreshStatus()
        ShizukuManager.autoCheckAndPromptIfNeeded()
        refreshPermissionCards()
        refreshShizukuHeader(forceDetailRefresh = true)
        if (prefs.pendingUpdateDownloadId > 0L && UpdateInstaller.canInstall(this)) {
            handlePendingUpdateDownload(silent = true)
        }
    }

    override fun onStop() {
        isStarted = false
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
        mainHandlerShizuku.removeCallbacks(autoUpdateSchedulerRunnable)
        unregisterDownloadReceiver()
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
                    trailing.setTextColor(UiStyle.color(this, R.attr.gsAccent))
                }
                "shizuku" -> {
                    trailing.text = if (ShizukuManager.isReady()) "管理 ›" else "${item.actionLabel.ifEmpty { "连接" }} ›"
                    trailing.setTextColor(if (ShizukuManager.isReady()) UiStyle.color(this, R.attr.gsTextSecondary) else UiStyle.color(this, R.attr.gsAccent))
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
                            UiStyle.color(this, R.attr.gsAccent)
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
                    shizukuIoExecutor.execute {
                        ShizukuManager.notifyScreenInteractive(true)
                        val msg = ShizukuManager.refreshTouchMonitorStatus()
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            Toast.makeText(this, "Shizuku UserService 运行中 · $msg", Toast.LENGTH_LONG).show()
                            refreshPermissionCards()
                            refreshShizukuHeader(forceDetailRefresh = false)
                        }
                    }
                } else {
                    handleShizukuConnectClick()
                }
                return
            }

            "a11y" -> {
                if (!com.gripsense.caller.service.VoipCallAccessibilityService.isConnected() && ShizukuManager.isReady()) {
                    shizukuIoExecutor.execute {
                        val ok = ShizukuManager.enableVoipAccessibilitySilent(this)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            if (ok) {
                                prefs.voipAccessibilityAssistEnabled = true
                                setupSettingsSwitches()
                                Toast.makeText(this, "已通过 Shizuku 一键激活无障碍辅助并开启守护", Toast.LENGTH_LONG).show()
                            } else {
                                Toast.makeText(this, "Shizuku 激活未生效，已跳转系统无障碍设置", Toast.LENGTH_LONG).show()
                                RomPrivatePermissionRouter.openForItem(this, "a11y")
                            }
                            refreshPermissionCards()
                        }
                    }
                    return
                }
                RomPrivatePermissionRouter.openForItem(this, "a11y")
                return
            }

            "blur" -> {
                val cur = CapsuleMaterialMode.fromName(prefs.materialModeName)
                val next = when (cur) {
                    CapsuleMaterialMode.SYSTEM_BLUR -> CapsuleMaterialMode.FROSTED
                    CapsuleMaterialMode.FROSTED -> CapsuleMaterialMode.LIQUID
                    CapsuleMaterialMode.LIQUID -> CapsuleMaterialMode.SOLID
                    CapsuleMaterialMode.SOLID -> CapsuleMaterialMode.SYSTEM_BLUR
                }
                selectMaterial(next)
                Toast.makeText(this, "玻璃材质已切换为：${next.label}", Toast.LENGTH_SHORT).show()
                return
            }

            "screening" -> {
                RomPrivatePermissionRouter.openForItem(this, "screening")
                return
            }

            "phone", "contacts" -> {
                if (item.level != PermissionHealthChecker.LEVEL_OK && item.id !in runtimePermRequestedOnce) {
                    runtimePermRequestedOnce.add(item.id)
                    requestRuntimePermissionDirectly(item.id)
                    return
                }
                val ok = RomPrivatePermissionRouter.openForItem(this, item.id)
                if (!ok) {
                    Toast.makeText(this, "系统未找到对应设置入口，已为您保留应用详情页入口", Toast.LENGTH_SHORT).show()
                    try {
                        startActivity(RomPrivatePermissionRouter.appDetailsIntent(packageName))
                    } catch (_: Throwable) {
                    }
                }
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
            item.id in setOf("overlay", "nls", "a11y", "phone", "contacts", "notifications", "battery")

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
        val appCtx = applicationContext
        Toast.makeText(this, "正在通过 Shizuku 静默授予权限…", Toast.LENGTH_SHORT).show()
        shizukuIoExecutor.execute {
            val msg = ShizukuManager.silentGrantAll(appCtx)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                CallRuntime.refreshPhonePermissionRegistration()
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                refreshPermissionCards()
                refreshShizukuHeader(forceDetailRefresh = true)
            }
        }
    }

    // ==================== 页面、Insets 与云端功能 ====================

    private fun setupEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        val night = (resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
    }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(scrollView) { _, insets ->
            applyWindowInsets(insets)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(bottomBar) { _, insets ->
            applyWindowInsets(insets)
            insets
        }
        // bottomBar 首次测量出真实高度后，重新计算滚动内容的底部留白，避免最后一张卡片被导航栏遮住。
        bottomBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            ViewCompat.getRootWindowInsets(bottomBar)?.let { applyWindowInsets(it) }
        }
        ViewCompat.requestApplyInsets(scrollView)
    }

    private fun applyWindowInsets(insets: WindowInsetsCompat) {
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        scrollView.setPadding(bars.left, bars.top, bars.right, 0)
        bottomBar.setPadding(0, 0, 0, bars.bottom)
        val content = scrollView.getChildAt(0) ?: return
        val bottomPad = if (ime.bottom > 0) {
            ime.bottom + dp(18f)
        } else {
            bottomBar.height + dp(18f)
        }
        content.setPadding(
            content.paddingLeft,
            content.paddingTop,
            content.paddingRight,
            maxOf(bottomPad, dp(28f))
        )
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    // ==================== 设置页：首页入口 + 子页导航（对齐原型 设置 › 子页） ====================

    private fun setupSettingsHome() {
        val capsuleList = findViewById<LinearLayout>(R.id.settingsHomeCapsuleList)
        val systemList = findViewById<LinearLayout>(R.id.settingsHomeSystemList)
        val dataList = findViewById<LinearLayout>(R.id.settingsHomeDataList)
        val uiList = findViewById<LinearLayout>(R.id.settingsHomeUiList)
        val aboutList = findViewById<LinearLayout>(R.id.settingsHomeAboutList)
        addSettingsNavRow(capsuleList, 0)
        addSettingsNavRow(capsuleList, 1)
        addSettingsNavRow(capsuleList, 2)
        addSettingsNavRow(systemList, 3)
        addSettingsNavRow(systemList, 4)
        addSettingsNavRow(dataList, 5)
        addSettingsNavRow(dataList, 6)
        addSettingsNavRow(uiList, 7)
        addSettingsNavRow(aboutList, 8)
        findViewById<View>(R.id.btnSettingsBack).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            closeSettingsSubpage()
        }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (lastShownPage == 3 && currentSettingsSubIndex >= 0) {
                    closeSettingsSubpage()
                } else {
                    // 交回系统默认返回行为（结束 Activity）；调用后立刻恢复启用，避免下一次子页返回失效
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
        refreshSettingsHomeSummaries()
    }

    private fun addSettingsNavRow(container: LinearLayout, index: Int) {
        val row = LayoutInflater.from(this).inflate(R.layout.item_nav_setting, container, false)
        row.tag = index
        row.findViewById<TextView>(R.id.tvNavTitle).text = settingsSubTitles[index]
        row.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            openSettingsSubpage(index)
        }
        container.addView(row)
    }

    private fun refreshSettingsHomeSummaries() {
        for (listId in settingsHomeListIds) {
            val list = findViewById<LinearLayout>(listId)
            for (i in 0 until list.childCount) {
                val row = list.getChildAt(i)
                val index = row.tag as? Int ?: continue
                row.findViewById<TextView>(R.id.tvNavSubtitle).text = settingsHomeSummary(index)
            }
        }
    }

    private fun settingsHomeSummary(index: Int): String = when (index) {
        0 -> "${CapsuleMaterialMode.fromName(prefs.materialModeName).label} · ${prefs.capsuleFormStyle.label}"
        1 -> "${handModelModeLabel(prefs.handModelModeName)} · 灵敏度 ${prefs.responseSensitivity}"
        2 -> {
            val avoid = if (prefs.autoAvoidCameraGame) "自动避让已开启" else "自动避让已关闭"
            val landscape = if (prefs.landscapeHideCapsule) " · 横屏不显示" else ""
            "${prefs.blacklistPackages.size} 个应用不弹出 · $avoid$landscape"
        }
        3 -> "权限状态检查与一键补齐"
        4 -> "查看连接状态与授权方式"
        5 -> "当前版本 v${currentVersionName()} · 公告与自动检查"
        6 -> "导出、分享或恢复配置与校准"
        7 -> if (prefs.uiStyleName == UiStyle.FRESH) "新风格" else "原风格"
        else -> "GripSense 2.26.0 · 灵序 v42 融合版"
    }

    private fun handModelModeLabel(name: String): String = when (name) {
        "BLEND" -> "混合模型"
        "CLASSIC" -> "经典模型"
        else -> "灵序模型"
    }

    private fun openSettingsSubpage(index: Int) {
        if (index !in settingsSubPageIds.indices) return
        currentSettingsSubIndex = index
        findViewById<View>(R.id.settingsHomeContainer).visibility = View.GONE
        findViewById<View>(R.id.settingsSubContainer).visibility = View.VISIBLE
        findViewById<TextView>(R.id.tvSettingsSubTitle).text = settingsSubTitles[index]
        settingsSubPageIds.forEachIndexed { i, id ->
            findViewById<View>(id).visibility = if (i == index) View.VISIBLE else View.GONE
        }
        scrollView.scrollTo(0, 0)
    }

    /** 只切换可见性，不滚动（供 showPage 切回设置页时调用）。 */
    private fun resetSettingsSubpageState() {
        currentSettingsSubIndex = -1
        findViewById<View>(R.id.settingsHomeContainer).visibility = View.VISIBLE
        findViewById<View>(R.id.settingsSubContainer).visibility = View.GONE
        settingsSubPageIds.forEach { findViewById<View>(it).visibility = View.GONE }
    }

    private fun closeSettingsSubpage() {
        if (currentSettingsSubIndex < 0) return
        resetSettingsSubpageState()
        refreshSettingsHomeSummaries()
        scrollView.scrollTo(0, 0)
    }

    private fun showPage(index: Int) {
        val safe = index.coerceIn(0, pageIds.lastIndex)
        val targetView = findViewById<View>(pageIds[safe])
        if (lastShownPage == safe && targetView.visibility == View.VISIBLE) {
            // 再次点按「设置」标签时回到设置首页（标签栏重选回到根的惯例）
            if (safe == 3 && currentSettingsSubIndex >= 0) {
                resetSettingsSubpageState()
                refreshSettingsHomeSummaries()
                scrollView.scrollTo(0, 0)
            }
            return
        }
        val animateTransition = lastShownPage != -1 && lastShownPage != safe
        if (lastShownPage == 2 && safe != 2) {
            // 实验台开关只在实验页激活；切走页面立刻释放传感器流，兑现页面上的承诺。
            if (labStreamSwitch?.isChecked == true || labCapsuleSwitch?.isChecked == true) {
                labStreamSwitch?.isChecked = false
                labCapsuleSwitch?.isChecked = false
                CallRuntime.setLabStreaming(false, false)
            }
        }
        lastShownPage = safe
        currentPage = safe
        if (isStarted) {
            CallRuntime.setForegroundPreviewActive(safe == 0)
        }
        pageIds.forEachIndexed { i, id ->
            val page = findViewById<View>(id)
            page.animate().cancel()
            if (i == safe) {
                page.visibility = View.VISIBLE
                val animatorsEnabled = android.animation.ValueAnimator.areAnimatorsEnabled()
                if (animateTransition && animatorsEnabled) {
                    page.alpha = 0f
                    page.translationY = dp(6f).toFloat()
                    // HarmonyOS 快出慢停曲线 cubic-bezier(0.22, 1, 0.36, 1)，无弹跳
                    val curve = android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f)
                    val duration = if (UiStyle.isFresh(this)) 260L else 150L
                    page.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(duration)
                        .setInterpolator(curve)
                        .start()
                } else if (animateTransition) {
                    // 系统减弱动效开启时仅保留极短透明度反馈，关闭一切位移
                    page.alpha = 0f
                    page.translationY = 0f
                    page.animate().alpha(1f).setDuration(80L).start()
                } else {
                    page.alpha = 1f
                    page.translationY = 0f
                }
            } else {
                page.visibility = View.GONE
                page.alpha = 1f
                page.translationY = 0f
            }
        }
        if (safe == 2) {
            findViewById<TextView>(R.id.tvTouchDiag)?.text = CallRuntime.touchDiagnosticsSummary()
        }
        scrollView.scrollTo(0, 0)
        if (safe == 3) {
            // 切到设置页总是从设置首页开始
            if (currentSettingsSubIndex >= 0) resetSettingsSubpageState()
            refreshSettingsHomeSummaries()
        }
    }

    /**
     * 供按钮主动切页。
     *
     * 注意：不能在 showPage() 里回设 bottomNav.selectedItemId。Material 的
     * OnItemSelectedListener 在菜单项真正 setChecked 之前回调，listener 里再设一次
     * 同一个 selectedItemId 会再次进入 showPage -> 无限递归 -> StackOverflowError。
     * 点击切换和程序化切换都只在这里设置底部导航的选中项。
     */
    private fun navigateToPage(index: Int) {
        val safe = index.coerceIn(0, navIds.lastIndex)
        bottomNav.selectedItemId = navIds[safe]
        showPage(safe)
    }

    override fun onDestroy() {
        PersonalTrainingManager.removeListener(trainDataListener)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(KEY_SELECTED_PAGE, currentPage)
        outState.putInt(KEY_SETTINGS_SUBPAGE, currentSettingsSubIndex)
        pendingUpdateToDownload?.let { outState.putString(KEY_PENDING_UPDATE_TO_DOWNLOAD, it.toJson()) }
        super.onSaveInstanceState(outState)
    }

    private fun currentVersionCode(): Long {
        return try {
            val info = packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        } catch (_: Throwable) {
            0L
        }
    }

    private fun currentVersionName(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0.0.0"
        } catch (_: Throwable) {
            "0.0.0"
        }
    }

    private fun setupCloudUi() {
        refreshCachedUpdateBannerFromPrefs()
        syncAutoUpdateUi()
        autoUpdateSwitch?.let { sw ->
            styleSwitch(sw)
            sw.setOnCheckedChangeListener { _, isChecked ->
                if (prefs.autoUpdateCheckEnabled == isChecked) return@setOnCheckedChangeListener
                prefs.autoUpdateCheckEnabled = isChecked
                syncAutoUpdateUi()
                if (isChecked) {
                    maybeAutoCheckUpdateByInterval()
                    scheduleNextAutoUpdateCheck()
                } else {
                    mainHandlerShizuku.removeCallbacks(autoUpdateSchedulerRunnable)
                }
            }
        }
        findViewById<View>(R.id.btnAutoUpdateInterval).setOnClickListener {
            showAutoUpdateIntervalDialog()
        }
        findViewById<View>(R.id.btnCheckUpdate).setOnClickListener { checkForUpdate(manual = true) }
        findViewById<View>(R.id.btnAnnouncementsHeader).setOnClickListener { fetchAnnouncements(manual = true) }
        findViewById<View>(R.id.btnAnnouncements).setOnClickListener { fetchAnnouncements(manual = true) }
        findViewById<View>(R.id.btnUpdateBanner).setOnClickListener {
            val update = pendingUpdate
            if (update != null) {
                showUpdateDialog(update)
            } else {
                Toast.makeText(this, "暂无可用的更新信息", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refreshCachedUpdateBannerFromPrefs() {
        val cached = ReleaseUpdate.fromJson(prefs.cachedUpdateJson)
        if (cached != null && cached.isNewerThan(currentVersionCode(), currentVersionName())) {
            showUpdateBanner(cached)
        } else {
            prefs.cachedUpdateJson = null
            pendingUpdate = null
            cardUpdateBanner.visibility = View.GONE
            refreshUpdateStatus()
        }
    }

    private fun formatIntervalLabel(minutes: Int): String {
        return when {
            minutes < 60 -> "$minutes 分钟"
            minutes % 60 == 0 -> "${minutes / 60} 小时（$minutes 分钟）"
            else -> "${minutes / 60} 小时 ${minutes % 60} 分钟"
        }
    }

    private fun syncAutoUpdateUi() {
        val enabled = prefs.autoUpdateCheckEnabled
        val minutes = prefs.autoUpdateIntervalMinutes
        autoUpdateSwitch?.let { sw ->
            if (sw.isChecked != enabled) sw.isChecked = enabled
        }
        tvAutoUpdateSummary.text = if (enabled) {
            "前台每 ${formatIntervalLabel(minutes)} · 后台持续运行每 10 小时检查一次"
        } else {
            "已关闭（可在首页随时手动检查更新）"
        }
    }

    private fun showAutoUpdateIntervalDialog() {
        val cur = prefs.autoUpdateIntervalMinutes
        val input = EditText(this).apply {
            hint = "请输入分钟数（最低 30）"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(cur.toString())
            setSelection(text.length)
            setSingleLine(true)
            setPadding(dp(18f), dp(14f), dp(18f), dp(14f))
        }
        val presets = listOf(30 to "30 分钟", 60 to "1 小时", 180 to "3 小时", 360 to "6 小时", 1440 to "24 小时")
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10f), 0, 0)
        }
        for ((idx, pair) in presets.withIndex()) {
            val (mins, label) = pair
            val btn = TextView(this).apply {
                text = label
                textSize = 12f
                setTextColor(UiStyle.color(this@MainActivity, R.attr.gsAccent))
                setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(14f).toFloat()
                    setColor(UiStyle.color(this@MainActivity, R.attr.gsAccentSoft))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) marginStart = dp(6f)
                }
                setOnClickListener {
                    input.setText(mins.toString())
                    input.setSelection(input.text.length)
                }
            }
            chipRow.addView(btn)
        }
        val hScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(8f), dp(20f), dp(4f))
            addView(input)
            addView(hScroll)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("设置自动检查更新频率")
            .setMessage("自定义检查间隔（单位：分钟，最低 30 分钟，默认 30 分钟）。\n为节省电量与服务器配额，应用在后台持续运行时固定每 10 小时最多自动检查一次。")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val parsed = input.text.toString().trim().toIntOrNull()
                if (parsed == null || parsed < PrefsRepository.MIN_AUTO_UPDATE_INTERVAL_MINUTES) {
                    Toast.makeText(
                        this,
                        "自动检查间隔最低为 ${PrefsRepository.MIN_AUTO_UPDATE_INTERVAL_MINUTES} 分钟",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                prefs.autoUpdateIntervalMinutes = parsed
                prefs.autoUpdateCheckEnabled = true
                syncAutoUpdateUi()
                scheduleNextAutoUpdateCheck()
                Toast.makeText(this, "已设置前台每 ${formatIntervalLabel(parsed)} 自动检查更新", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refreshUpdateStatus() {
        val base = "当前版本 v${currentVersionName()}"
        val update = pendingUpdate
        val lastCheck = prefs.lastUpdateCheckAt
        tvUpdateStatus.text = when {
            update != null -> buildString {
                append(base)
                append("\n发现新版本 v${displayVersion(update)}")
                if (update.versionCode > 0L) append("（versionCode ${update.versionCode}）")
            }
            lastCheck > 0L -> "$base\n上次检查：${SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(lastCheck))}"
            else -> "$base\n尚未检查更新"
        }
    }

    private fun showUpdateBanner(update: ReleaseUpdate?) {
        pendingUpdate = update
        if (update != null) {
            cardUpdateBanner.visibility = View.VISIBLE
            tvUpdateBannerTitle.text = "发现新版本 v${displayVersion(update)}"
            tvUpdateBannerSummary.text = update.notes
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotBlank() }
                ?.take(90)
                ?: "从 GitHub Releases 获取更新"
        } else {
            cardUpdateBanner.visibility = View.GONE
        }
        refreshUpdateStatus()
    }

    private fun maybeAutoCloud() {
        if (!autoCloudAttemptedThisProcess) {
            autoCloudAttemptedThisProcess = true
            fetchAnnouncements(manual = false)
        }
        maybeAutoCheckUpdateByInterval()
    }

    private fun maybeAutoCheckUpdateByInterval() {
        if (!prefs.autoUpdateCheckEnabled) return
        val intervalMs = prefs.autoUpdateIntervalMinutes.coerceAtLeast(
            PrefsRepository.MIN_AUTO_UPDATE_INTERVAL_MINUTES
        ) * 60_000L
        if (System.currentTimeMillis() - prefs.lastUpdateCheckAt >= intervalMs) {
            checkForUpdate(manual = false)
        }
    }

    private fun scheduleNextAutoUpdateCheck() {
        mainHandlerShizuku.removeCallbacks(autoUpdateSchedulerRunnable)
        if (!isStarted || !prefs.autoUpdateCheckEnabled) return
        val intervalMs = prefs.autoUpdateIntervalMinutes.coerceAtLeast(
            PrefsRepository.MIN_AUTO_UPDATE_INTERVAL_MINUTES
        ) * 60_000L
        val elapsed = (System.currentTimeMillis() - prefs.lastUpdateCheckAt).coerceAtLeast(0L)
        val remaining = (intervalMs - elapsed).coerceAtLeast(60_000L)
        mainHandlerShizuku.postDelayed(autoUpdateSchedulerRunnable, remaining)
    }

    private fun checkForUpdate(manual: Boolean) {
        if (updateFetchInFlight) {
            if (manual) {
                manualUpdateQueued = true
                Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show()
            }
            return
        }
        updateFetchInFlight = true
        val button = findViewById<TextView>(R.id.btnCheckUpdate)
        val previousText = button.text
        if (manual) {
            button.isEnabled = false
            button.text = "检查中…"
        }
        CloudCenter.checkUpdate(currentVersionCode(), currentVersionName()) { result ->
            updateFetchInFlight = false
            if (isFinishing || isDestroyed) return@checkUpdate
            val showAsManual = manual || manualUpdateQueued
            manualUpdateQueued = false
            if (manual) {
                button.isEnabled = true
                button.text = previousText
            }
            when (result) {
                is CloudResult.Success -> {
                    prefs.lastUpdateCheckAt = System.currentTimeMillis()
                    val update = result.value
                    if (update != null) {
                        prefs.cachedUpdateJson = update.toJson()
                        showUpdateBanner(update)
                        if (showAsManual) showUpdateDialog(update)
                    } else {
                        prefs.cachedUpdateJson = null
                        showUpdateBanner(null)
                        if (showAsManual) Toast.makeText(this, "已是最新版本", Toast.LENGTH_SHORT).show()
                    }
                }
                is CloudResult.Failure -> {
                    refreshUpdateStatus()
                    if (showAsManual) {
                        showErrorDialog(
                            "检查更新失败",
                            "${result.message}\n\n请确认仓库 github.com/nekomi66/GripSense 已设为公开。"
                        )
                    }
                }
            }
        }
    }

    private fun showUpdateDialog(update: ReleaseUpdate) {
        val message: CharSequence = buildString {
            append("当前版本 v${currentVersionName()}\n")
            append("最新版本 v${displayVersion(update)}")
            if (update.versionCode > 0L) append("（versionCode ${update.versionCode}）")
            if (update.sizeBytes > 0L) {
                append("\n安装包大小：")
                append(String.format(Locale.getDefault(), "%.1f MB", update.sizeBytes / 1048576.0))
            }
            append("\n")
            if (!update.sha256.isNullOrBlank()) append("安装前会校验 SHA-256。\n")
            append("下载优先使用 Cloudflare 加速，失败会自动切回 GitHub 直连。\n")
            append("\n")
            append(update.notes.ifBlank { "本次更新包含界面优化与问题修复。" }.trim())
        }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("发现新版本 v${displayVersion(update)}")
            .setMessage(message)
            .setPositiveButton("下载并安装") { _, _ -> requestUpdateDownload(update) }
            .setNeutralButton("浏览器下载") { _, _ -> openWeb(CloudUrls.DIRECT_DL_URL) }
            .setNegativeButton("稍后", null)
        builder.show()
    }

    private fun displayVersion(update: ReleaseUpdate): String {
        return update.tagName.removePrefix("v").ifBlank { update.versionName }
    }

    private fun requestUpdateDownload(update: ReleaseUpdate) {
        if (prefs.pendingUpdateDownloadId > 0L) {
            val sameTarget = if (update.versionCode > 0L || prefs.pendingUpdateVersionCode > 0L) {
                prefs.pendingUpdateVersionCode == update.versionCode
            } else {
                prefs.pendingUpdateFileName == UpdateInstaller.fileNameFor(update)
            }
            if (sameTarget) {
                handlePendingUpdateDownload(silent = false)
                return
            }
            UpdateInstaller.cancel(this, prefs.pendingUpdateDownloadId)
            clearPendingUpdateDownload()
        }
        if (!UpdateInstaller.canInstall(this)) {
            pendingUpdateToDownload = update
            Toast.makeText(this, "请允许「安装未知应用」，授权后会自动继续下载", Toast.LENGTH_LONG).show()
            try {
                installPermissionLauncher.launch(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Throwable) {
                UpdateInstaller.openInstallPermissionSettings(this)
            }
            return
        }
        startUpdateDownload(update)
    }

    private fun startUpdateDownload(update: ReleaseUpdate) {
        val ticket = UpdateInstaller.enqueue(this, update)
        if (ticket == null) {
            showErrorDialog("无法开始下载", "系统下载服务不可用，或 GitHub 下载链接无效。")
            return
        }
        prefs.pendingUpdateDownloadId = ticket.id
        prefs.pendingUpdateFileName = ticket.fileName
        prefs.pendingUpdateSha = update.sha256
        prefs.pendingUpdateVersionCode = update.versionCode
        prefs.pendingUpdateMirrorUrl = update.mirrorUrl
        Toast.makeText(this, "已开始下载，完成后会拉起系统安装器", Toast.LENGTH_LONG).show()
    }

    private fun clearPendingUpdateDownload() {
        updateInstallInFlight = false
        prefs.pendingUpdateDownloadId = 0L
        prefs.pendingUpdateFileName = null
        prefs.pendingUpdateSha = null
        prefs.pendingUpdateVersionCode = 0L
        prefs.pendingUpdateMirrorUrl = null
    }

    private fun handlePendingUpdateDownload(silent: Boolean) {
        val id = prefs.pendingUpdateDownloadId
        if (id <= 0L) return
        val pendingCode = prefs.pendingUpdateVersionCode
        if (pendingCode > 0L && pendingCode <= currentVersionCode()) {
            clearPendingUpdateDownload()
            return
        }
        val snapshot = UpdateInstaller.query(this, id)
        if (snapshot == null) {
            if (!silent) Toast.makeText(this, "更新下载记录已失效，请重新检查更新", Toast.LENGTH_SHORT).show()
            clearPendingUpdateDownload()
            return
        }
        when (snapshot.status) {
            DownloadManager.STATUS_SUCCESSFUL -> {
                if (updateInstallInFlight) return
                updateInstallInFlight = true
                val fileName = prefs.pendingUpdateFileName
                val file = UpdateInstaller.downloadedFile(this, snapshot, fileName)
                if (file == null) {
                    if (!silent) showErrorDialog("更新包不存在", "下载已完成但文件不可访问，请重新检查更新。")
                    clearPendingUpdateDownload()
                    return
                }
                val sha = prefs.pendingUpdateSha
                if (!silent) Toast.makeText(this, "正在校验更新包…", Toast.LENGTH_SHORT).show()
                Thread {
                    val ok = UpdateInstaller.verifySha256(file, sha)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (!ok) {
                            file.delete()
                            clearPendingUpdateDownload()
                            if (!silent) {
                                showErrorDialog("更新包校验失败", "SHA-256 与 Release 声明不一致，已删除安装包，请稍后重试。")
                            }
                            return@runOnUiThread
                        }
                        if (!UpdateInstaller.canInstall(this)) {
                            updateInstallInFlight = false
                            if (!silent) {
                                Toast.makeText(
                                    this,
                                    "安装包已下载，请允许安装未知应用，返回后将自动安装",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            UpdateInstaller.openInstallPermissionSettings(this)
                            return@runOnUiThread
                        }
                        clearPendingUpdateDownload()
                        if (!UpdateInstaller.install(this, file)) {
                            if (!silent) {
                                showErrorDialog(
                                    "无法打开安装器",
                                    "系统未找到可用的 APK 安装器，请到文件管理器手动安装：${file.name}"
                                )
                            }
                        }
                    }
                }.start()
            }
            DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PENDING -> {
                if (!silent) {
                    val pct = if (snapshot.totalBytes > 0L) {
                        (snapshot.downloadedBytes * 100L / snapshot.totalBytes).toInt()
                    } else {
                        -1
                    }
                    Toast.makeText(
                        this,
                        if (pct >= 0) "更新包下载中 $pct%" else "更新包下载中…",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            DownloadManager.STATUS_PAUSED -> {
                if (!silent) {
                    Toast.makeText(
                        this,
                        "更新包下载已暂停（原因码 ${snapshot.reason}），等待网络恢复…",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            DownloadManager.STATUS_FAILED -> {
                val reason = snapshot.reason
                val mirror = prefs.pendingUpdateMirrorUrl
                val fileName = prefs.pendingUpdateFileName
                if (!mirror.isNullOrBlank() && !fileName.isNullOrBlank() &&
                    CloudUrls.isTrustedDownload(mirror)
                ) {
                    val oldId = prefs.pendingUpdateDownloadId
                    prefs.pendingUpdateMirrorUrl = null
                    UpdateInstaller.cancel(this, oldId)
                    val ticket = UpdateInstaller.enqueueUrl(
                        this,
                        mirror,
                        fileName,
                        "GripSense 更新"
                    )
                    if (ticket != null) {
                        prefs.pendingUpdateDownloadId = ticket.id
                        prefs.pendingUpdateFileName = ticket.fileName
                        if (!silent) {
                            Toast.makeText(
                                this,
                                "Cloudflare 加速下载失败，已自动切换 GitHub 直连重试",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        return
                    }
                }
                clearPendingUpdateDownload()
                if (!silent) {
                    showErrorDialog("更新包下载失败", "下载失败（原因码 $reason），请检查网络后重试。")
                }
            }
        }
    }

    @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag") // 仅 API<33 走无 flag 重载，该 flag 在旧系统不存在
    private fun registerDownloadReceiver() {
        if (downloadReceiverRegistered) return
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(updateDownloadReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(updateDownloadReceiver, filter)
            }
            downloadReceiverRegistered = true
        } catch (_: Throwable) {
        }
    }

    private fun unregisterDownloadReceiver() {
        if (!downloadReceiverRegistered) return
        try {
            unregisterReceiver(updateDownloadReceiver)
        } catch (_: Throwable) {
        }
        downloadReceiverRegistered = false
    }

    private fun fetchAnnouncements(manual: Boolean) {
        if (announcementFetchInFlight) {
            if (manual) {
                manualAnnouncementQueued = true
                Toast.makeText(this, "正在拉取公告…", Toast.LENGTH_SHORT).show()
            }
            return
        }
        announcementFetchInFlight = true
        CloudCenter.fetchAnnouncements { result ->
            announcementFetchInFlight = false
            if (isFinishing || isDestroyed) return@fetchAnnouncements
            val showAsManual = manual || manualAnnouncementQueued
            manualAnnouncementQueued = false
            when (result) {
                is CloudResult.Success -> {
                    prefs.cachedAnnouncementsJson = result.value.rawJson
                    val items = result.value.items
                    if (showAsManual) {
                        showAnnouncementList(items, fromCache = false, note = null)
                    } else {
                        val vc = currentVersionCode()
                        val unseen = items.filter { it.id !in prefs.seenAnnouncementIds && it.appliesToVersion(vc) }
                        if (unseen.isNotEmpty()) showAutoAnnouncements(unseen)
                    }
                }
                is CloudResult.Failure -> {
                    val cached = prefs.cachedAnnouncementsJson
                        ?.let { raw -> runCatching { CloudCenter.parseAnnouncements(raw) }.getOrNull() }
                        .orEmpty()
                    if (showAsManual) {
                        if (cached.isNotEmpty()) {
                            showAnnouncementList(cached, fromCache = true, note = result.message)
                        } else {
                            showErrorDialog(
                                "公告拉取失败",
                                "${result.message}\n\n请确认仓库已设为公开，或稍后再试。"
                            )
                        }
                    } else if (cached.isNotEmpty()) {
                        val vc = currentVersionCode()
                        val unseen = cached.filter { it.id !in prefs.seenAnnouncementIds && it.appliesToVersion(vc) }
                        if (unseen.isNotEmpty()) showAutoAnnouncements(unseen)
                    }
                }
            }
        }
    }

    private fun showAutoAnnouncements(items: List<Announcement>) {
        if (items.isEmpty()) return
        val firstLink = items.firstOrNull { it.link != null }?.link
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(if (items.size == 1) "云端公告" else "云端公告（${items.size} 条）")
            .setMessage(formatAnnouncements(items))
            .setPositiveButton("知道了", null)
            .setOnDismissListener { markAnnouncementsSeen(items) }
        if (firstLink != null) {
            builder.setNeutralButton(items.firstOrNull { it.link == firstLink }?.linkLabel ?: "查看详情") { _, _ ->
                openWeb(firstLink)
            }
        }
        builder.show()
    }

    private fun showAnnouncementList(items: List<Announcement>, fromCache: Boolean, note: String?) {
        if (items.isEmpty()) {
            showErrorDialog("云端公告", "当前没有公告。")
            return
        }
        val prefix = buildString {
            if (fromCache) {
                append("网络不可用，以下为上次缓存的公告。\n")
                if (!note.isNullOrBlank()) append("（$note）\n")
                append("\n")
            }
        }
        val message: CharSequence = if (prefix.isEmpty()) {
            formatAnnouncements(items)
        } else {
            SpannableStringBuilder(prefix).append(formatAnnouncements(items))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("云端公告")
            .setMessage(message)
            .setPositiveButton("关闭", null)
            .setOnDismissListener { markAnnouncementsSeen(items) }
            .show()
    }

    private fun markAnnouncementsSeen(items: List<Announcement>) {
        val seen = prefs.seenAnnouncementIds
        seen.addAll(items.map { it.id })
        prefs.seenAnnouncementIds = seen
    }

    private fun formatAnnouncements(items: List<Announcement>): CharSequence {
        val builder = SpannableStringBuilder()
        items.forEachIndexed { index, item ->
            if (index > 0) builder.append("\n\n")
            val level = when (item.level) {
                "important" -> "重要"
                "warning" -> "提醒"
                "success" -> "更新"
                else -> ""
            }
            if (level.isNotEmpty()) builder.append("【$level】")
            val titleStart = builder.length
            builder.append(item.title)
            builder.setSpan(
                StyleSpan(android.graphics.Typeface.BOLD),
                titleStart,
                builder.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (item.publishedAt.isNotBlank()) {
                builder.append("\n")
                builder.append(item.publishedAt.take(10))
            }
            if (item.content.isNotBlank()) {
                builder.append("\n\n")
                builder.append(item.content)
            }
            if (item.link != null) {
                builder.append("\n")
                builder.append(item.linkLabel ?: "查看详情")
                builder.append("：")
                builder.append(item.link)
            }
        }
        return builder
    }

    private fun openWeb(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Throwable) {
            Toast.makeText(this, "无法打开链接：$url", Toast.LENGTH_SHORT).show()
        }
    }

    /** 把个人训练数据导出为 JSONL 附件，并拉起邮件客户端的新建邮件界面发送给支持邮箱。 */
    private fun sendTrainDataByEmail() {
        val email = "support@7319520.xyz"
        val dir = java.io.File(cacheDir, "updates").apply { mkdirs() }
        val file = java.io.File(dir, PersonalTrainingManager.defaultExportFileName("jsonl"))
        PersonalTrainingManager.exportToFile(file, "jsonl") { ok, count ->
            if (isFinishing || isDestroyed) return@exportToFile
            if (!ok || count <= 0) {
                Toast.makeText(
                    this,
                    if (ok) "还没有可发送的训练样本，请先开启采集" else "生成数据文件失败，请重试",
                    Toast.LENGTH_SHORT
                ).show()
                return@exportToFile
            }
            val subject = "[GripSense 训练数据] v${currentVersionName()} (${Build.MANUFACTURER} ${Build.MODEL})"
            val body = "这是 GripSense 导出的握姿训练数据（$count 条，仅含传感器与滑动轨迹数据），请查收附件。\n" +
                "应用版本：v${currentVersionName()}\n设备：${Build.MANUFACTURER} ${Build.MODEL}\n" +
                "系统：Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n"
            val launched = try {
                val attach = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", file)
                sendMailWithAttachment(email, subject, body, attach)
            } catch (_: Throwable) {
                false
            }
            if (!launched) {
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("feedback_email", email))
                Toast.makeText(this, "未找到邮件客户端，已复制邮箱：$email", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * 带附件的新建邮件：ACTION_SEND 是 Android 上唯一能携带 EXTRA_STREAM 附件的邮件方式。
     * 邮件客户端通过 mailto 查询（与 Bug 反馈邮件一致）确定，优先直接打开默认邮件应用，
     * 避免把通用分享面板/附近分享等非邮件入口混进来。
     */
    private fun sendMailWithAttachment(email: String, subject: String, body: String, attach: Uri): Boolean {
        val mailProbe = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
        val mailPackages = packageManager.queryIntentActivities(mailProbe, 0)
            .map { it.activityInfo.packageName }.distinct()
        if (mailPackages.isEmpty()) return false

        val defaultPkg = packageManager.resolveActivity(mailProbe, 0)?.activityInfo?.packageName
            ?.takeIf { it in mailPackages }
        val orderedPkgs = buildList {
            if (defaultPkg != null) add(defaultPkg)
            for (p in mailPackages) if (p != defaultPkg) add(p)
        }

        fun buildSend(pkg: String?, mime: String): Intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            if (pkg != null) setPackage(pkg)
            putExtra(Intent.EXTRA_EMAIL, arrayOf(email))
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
            putExtra(Intent.EXTRA_STREAM, attach)
            clipData = android.content.ClipData.newUri(contentResolver, "训练数据附件", attach)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val mimeCandidates = listOf("message/rfc822", "application/octet-stream", "text/plain", "*/*")
        if (defaultPkg != null || orderedPkgs.size == 1) {
            for (targetPkg in orderedPkgs) {
                try {
                    grantUriPermission(targetPkg, attach, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Throwable) {
                }
                for (mime in mimeCandidates) {
                    try {
                        startActivity(buildSend(targetPkg, mime))
                        return true
                    } catch (_: Throwable) {
                    }
                }
            }
            return false
        }

        // 多个邮件客户端且未设置默认：仅保留真正支持邮件发送的目标，再交给选择器
        val mailComponents = mimeCandidates.asSequence()
            .flatMap { mime ->
                packageManager.queryIntentActivities(buildSend(null, mime), 0).asSequence()
                    .filter { it.activityInfo.packageName in mailPackages }
                    .map { android.content.ComponentName(it.activityInfo.packageName, it.activityInfo.name) to mime }
            }
            .distinctBy { it.first }
            .toList()
        if (mailComponents.isEmpty()) return false
        if (mailComponents.size == 1) {
            val (component, mime) = mailComponents.first()
            try {
                grantUriPermission(component.packageName, attach, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {
            }
            return try {
                startActivity(Intent(buildSend(null, mime)).setComponent(component))
                true
            } catch (_: Throwable) {
                false
            }
        }
        for (pkg in mailPackages) {
            try {
                grantUriPermission(pkg, attach, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {
            }
        }
        val preferredMime = mailComponents.firstOrNull { it.second == "message/rfc822" }?.second
            ?: mailComponents.first().second
        val allowed = mailComponents.map { it.first }.toSet()
        val exclude = packageManager.queryIntentActivities(buildSend(null, preferredMime), 0)
            .map { android.content.ComponentName(it.activityInfo.packageName, it.activityInfo.name) }
            .filter { it !in allowed }
            .toTypedArray()
        val chooser = Intent.createChooser(buildSend(null, preferredMime), "选择邮件应用发送给开发者")
        if (exclude.isNotEmpty()) chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, exclude)
        return try {
            startActivity(chooser)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun openBugFeedbackEmail() {
        val email = "support@7319520.xyz"
        val subject = "[GripSense Bug 反馈] v${currentVersionName()} (${Build.MANUFACTURER} ${Build.MODEL})"
        val body = buildString {
            appendLine("【出现场景】")
            appendLine("（例如：锁屏来电 / 后台刷视频来电 / 接听后免提静音挂断 / 校准验证等）")
            appendLine()
            appendLine("【复现步骤】")
            appendLine("1. ")
            appendLine("2. ")
            appendLine("3. ")
            appendLine()
            appendLine("【实际现象与期望结果】")
            appendLine()
            appendLine("【设备与版本信息】")
            appendLine("应用版本：v${currentVersionName()}")
            appendLine("设备型号：${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("系统版本：Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        }
        val uri = Uri.parse(
            "mailto:$email?subject=${Uri.encode(subject)}&body=${Uri.encode(body)}"
        )
        try {
            startActivity(Intent(Intent.ACTION_SENDTO, uri))
        } catch (_: Throwable) {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("feedback_email", email))
            Toast.makeText(this, "未找到邮件客户端，已复制反馈邮箱：$email", Toast.LENGTH_LONG).show()
        }
    }

    private fun showErrorDialog(title: String, message: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun showLiteratureDialog() {
        val text = getString(R.string.literature_list)
        val spannable = android.text.SpannableString(text)
        val doiRegex = Regex("""DOI:(10\.\S+)""")
        for (m in doiRegex.findAll(text)) {
            val doi = m.groupValues[1].trimEnd('.', ',', ')')
            spannable.setSpan(
                android.text.style.URLSpan("https://doi.org/$doi"),
                m.range.first,
                m.range.last + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        val textView = TextView(this).apply {
            setTextColor(UiStyle.color(this@MainActivity, R.attr.gsTextPrimary))
            textSize = 13.5f
            setLineSpacing(0f, 1.35f)
            setPadding(dp(20f), dp(10f), dp(20f), dp(10f))
            this.text = spannable
            movementMethod = LinkMovementMethod.getInstance()
            setTextIsSelectable(false)
        }
        val scroll = ScrollView(this).apply { addView(textView) }
        MaterialAlertDialogBuilder(this)
            .setTitle("引用资料与论文")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun showPhoneActionDiagnostics() {
        val textView = TextView(this).apply {
            setTextColor(UiStyle.color(this@MainActivity, R.attr.gsTextPrimary))
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
            setLineSpacing(0f, 1.3f)
            setPadding(dp(20f), dp(10f), dp(20f), dp(10f))
            text = CallRuntime.phoneActionDiagnostics()
        }
        val scroll = ScrollView(this).apply { addView(textView) }
        MaterialAlertDialogBuilder(this)
            .setTitle("电话接听 / 拒接自检")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .show()
    }

    private val shizukuUiRefreshRunnable = object : Runnable {
        override fun run() {
            refreshShizukuHeader(forceDetailRefresh = false)
            if (currentPage == 2) {
                val tvDiag = findViewById<TextView>(R.id.tvTouchDiag)
                if (tvDiag != null) tvDiag.text = CallRuntime.touchDiagnosticsSummary()
            }
            mainHandlerShizuku.postDelayed(this, 1500L)
        }
    }
    private val mainHandlerShizuku = android.os.Handler(android.os.Looper.getMainLooper())

    companion object {
        private const val KEY_SELECTED_PAGE = "gripsense_selected_page"
        private const val KEY_SETTINGS_SUBPAGE = "gripsense_settings_subpage"
        private const val KEY_PENDING_UPDATE_TO_DOWNLOAD = "gripsense_pending_update_to_download"
        private val shizukuIoExecutor: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "main-shizuku-io").apply { isDaemon = true }
            }
    }
}
