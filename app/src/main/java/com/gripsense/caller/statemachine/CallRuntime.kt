@file:Suppress("DEPRECATION")

package com.gripsense.caller.statemachine

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.service.notification.StatusBarNotification
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.gripsense.caller.App
import com.gripsense.caller.action.CallActionExecutor
import com.gripsense.caller.audio.AudioRouteHelper
import com.gripsense.caller.data.PrefsRepository
import com.gripsense.caller.debug.CallSimulator
import com.gripsense.caller.debug.TelemetryOverlayController
import com.gripsense.caller.engine.GateEvaluator
import com.gripsense.caller.engine.ImuTuning
import com.gripsense.caller.engine.TouchFeatureData
import com.gripsense.caller.engine.TouchTransform
import com.gripsense.caller.engine.TouchTransformCalibrator
import com.gripsense.caller.engine.TouchFeatureExtractor
import android.view.MotionEvent
import com.gripsense.caller.engine.GripFusionEngine
import com.gripsense.caller.engine.YAxisEstimator
import com.gripsense.caller.extract.CallNotificationParser
import com.gripsense.caller.extract.ContactEnricher
import com.gripsense.caller.filter.ForegroundBlacklistFilter
import com.gripsense.caller.ipc.TouchFeatureSnapshot
import com.gripsense.caller.overlay.CapsuleFormStyle
import com.gripsense.caller.overlay.OverlayWindowController
import com.gripsense.caller.permission.PermissionHealthChecker
import com.gripsense.caller.service.CallOverlayService
import com.gripsense.caller.service.IncomingNotificationListenerService
import com.gripsense.caller.shizuku.ShizukuManager
import com.gripsense.caller.sensor.ImuOnDemandSampler
import com.gripsense.caller.sensor.ProximitySensorMonitor
import com.gripsense.caller.util.HapticUtil
import com.gripsense.caller.util.ScreenMetricsUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 主进程核心业务运行时（单例）。
 *
 * 本轮重点修正：
 * 1. 接听/挂断「真实状态核验闭环」：不再把 PendingIntent.send() 未抛异常当作成功；而是分轨发送 -> 延时读取真实电话状态与通知存活核验
 *    -> 未生效自动升级下一轨 -> 全部失败保留面板并给出明确诊断，绝不收起假装成功。动作执行期间防连点。
 * 2. 演示默认使用传感器判定左右手：模拟弹出即启动 50Hz IMU 与融合循环，初始侧取当前传感器/触控先验，后续换手由融合引擎真实驱动；
 *    用户也可通过偏好开关切换为「指尖位置演示」对比跟手位置。
 * 3. 测试通知闭环：自家测试通知由解析器专用放行，通知原生 Action 触发后撤销横幅触发 NLS onNotificationRemoved 完整闭环。
 * 4. 实验台传感器数据流：仅当首页开启且页面在前台时采样，离开/关闭立即释放，待机零唤醒。
 */
@Suppress("DEPRECATION")
object CallRuntime : OverlayWindowController.HostCallbacks {

    private const val PROVISIONAL_CARRIER_SESSION_ID = "carrier_ringing_provisional"
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastImuReregisterMs: Long = 0L

    // Kimi Flash 三轮排查：真相源=activeNotifications，看门狗以会话存在为准，不靠 phoneState
    private val notificationRemovalTasks = mutableMapOf<String, Runnable>()
    private val reverifyTasks = mutableMapOf<String, Runnable>()
    private var offhookVerifyRunnable: Runnable? = null
    private var idleConfirmRunnable: Runnable? = null
    private var watchdogOn = false
    private val watchdogTask = object : Runnable {
        override fun run() {
            if (!watchdogOn) return
            val valid = stack.activeSessions().filter { !it.collapsedBySwipe && !it.isSimulated && !it.isSecondaryInCall }
            if (valid.isEmpty()) {
                watchdogOn = false
                return
            }
            if (fusionJob?.isActive != true) startImuAndFusionLoop()
            val cur = overlayController.displayedSessionId()
            val displayed = overlayController.currentDisplayedSession()
            val displayedInCallStillAlive = displayed != null && displayed.isSecondaryInCall &&
                stack.activeSessions().any { it.sessionId == displayed.sessionId }
            if (!overlayController.isDismissing() && displayedInCallStillAlive &&
                phoneState != TelephonyManager.CALL_STATE_RINGING
            ) {
                // 通话中三键面板仍存活且系统并非处于 RINGING：看门狗绝不抢占为响铃面板
                mainHandler.postDelayed(this, 1500L)
                return
            }
            if (!overlayController.isDismissing() &&
                (cur == null || valid.none { it.sessionId == cur })
            ) {
                showRealSession(valid.first(), isNewArrival = false)
            }
            mainHandler.postDelayed(this, 1500L)
        }
    }

    private fun ensureWatchdog() {
        if (watchdogOn) return
        watchdogOn = true
        mainHandler.removeCallbacks(watchdogTask)
        mainHandler.post(watchdogTask)
    }

    private fun startRingOverlayWatchdog() = ensureWatchdog()

    private fun stopRingOverlayWatchdog() {
        watchdogOn = false
        mainHandler.removeCallbacks(watchdogTask)
    }

    private fun scheduleReverify(key: String, delayMs: Long, reason: String) {
        reverifyTasks.remove(key)?.let { mainHandler.removeCallbacks(it) }
        notificationRemovalTasks.remove(key)?.let { mainHandler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                if (reverifyTasks[key] !== this) return
                reverifyTasks.remove(key)
                reverifyNow(key, reason)
            }
        }
        reverifyTasks[key] = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun reverifyNow(key: String, reason: String) {
        val list = runCatching {
            IncomingNotificationListenerHolder.activeInstance?.activeNotifications?.toList()
        }.getOrNull()
        val cs = readCallStateSafe()

        // A. 该 key（或同包/运营商域）对应的通话中三键会话：只凭强结束证据销毁，绝不因 remove->post 重建误杀
        val targetSbnForPkg = list?.firstOrNull { it.key == key }?.packageName
        val inCallSession = stack.activeSessions().firstOrNull {
            it.isSecondaryInCall && !it.isSimulated &&
                (it.notificationKey == key ||
                    (targetSbnForPkg != null && (it.packageName == targetSbnForPkg ||
                        (it.isCarrierCall && parser.isCarrierPackage(targetSbnForPkg)))))
        }
        if (inCallSession != null) {
            val pkg = inCallSession.packageName
            val related = list.orEmpty().filter {
                it.packageName == pkg || (inCallSession.isCarrierCall && parser.isCarrierPackage(it.packageName))
            }
            val hasOngoing = related.any { parser.isInCallLike(it) }
            val hasRingingForKey = list.orEmpty().any {
                it.key == inCallSession.notificationKey && parser.isIncomingRingingNotification(it)
            }
            val shouldDrop = InCallStatePolicy.shouldDropInCallSession(cs, hasOngoing, hasRingingForKey)
            if (shouldDrop) {
                removeInCallSessionConfirmed(inCallSession, "通话已结束，侧边通话控制已同步收起")
            } else {
                val ongoingSbn = related.firstOrNull { parser.isInCallLike(it) }
                val hangUpPi = ongoingSbn?.notification?.let { n ->
                    parser.resolveHangUpIntent(n, ongoingSbn.packageName)
                }
                if (hangUpPi != null && hangUpPi != inCallSession.declineActionIntent) {
                    val updated = inCallSession.copy(declineActionIntent = hangUpPi)
                    stack.upsert(updated, preserveCollapsed = true)
                    if (overlayController.isShowing() &&
                        overlayController.currentDisplayedSession()?.sessionId == updated.sessionId
                    ) {
                        overlayController.updateSessionContent(updated)
                    }
                }
                if (stack.ringingCount() > 0) ensureWatchdog()
            }
            return
        }

        if (list == null) {
            if (stack.ringingCount() > 0) ensureWatchdog()
            return
        }
        val existing = stack.findByNotificationKey(key)
        val sbn = list.firstOrNull { it.key == key }
        if (existing != null && existing.isSecondaryInCall) {
            val carrierStillOffhook = existing.isCarrierCall && phoneState == TelephonyManager.CALL_STATE_OFFHOOK
            val sameKeyOngoing = sbn != null && parser.isInCallLike(sbn)
            val pkgOngoing = list.any {
                ((existing.packageName.isNotBlank() && it.packageName == existing.packageName) ||
                    (existing.isCarrierCall && parser.isCarrierPackage(it.packageName))) &&
                    parser.isInCallLike(it)
            }
            if (carrierStillOffhook || sameKeyOngoing || pkgOngoing) {
                return
            }
            removeInCallSessionConfirmed(existing, "通话已结束，侧边通话面板已同步销毁")
            return
        }
        if (existing != null && !existing.isSecondaryInCall) {
            if (sbn != null && parser.isInCallLike(sbn)) {
                transitionSessionToInCall(existing, ongoingSbn = sbn, reason = "已接通，切换为免提/静音/挂断通话控制")
                return
            }
            if (sbn == null && existing.isCarrierCall && phoneState == TelephonyManager.CALL_STATE_OFFHOOK) {
                val ongoingSbn = list.firstOrNull { parser.isCarrierPackage(it.packageName) && parser.isInCallLike(it) }
                transitionSessionToInCall(existing, ongoingSbn = ongoingSbn, reason = "已接通通话，切换为免提/静音/挂断控制")
                return
            }
        }
        val drop = if (sbn == null) true else parser.isInCallLike(sbn)
        if (drop) dropSessionByKey(key, reason) else if (stack.ringingCount() > 0) ensureWatchdog()
    }

    private fun removeInCallSessionConfirmed(session: CapsuleSession, message: String) {
        stack.removeById(session.sessionId)
        if (pendingActionSessionId == session.sessionId) {
            pendingActionJob?.cancel()
            pendingActionJob = null
            pendingActionSessionId = null
        }
        val stillActive = stack.activeSessions().any { it.sessionId == session.sessionId }
        if (stillActive) return
        val displayed = overlayController.currentDisplayedSession()
        if (displayed != null && displayed.sessionId == session.sessionId) {
            advanceOrDismissAfterSessionEnd(message)
        } else if (message.isNotBlank()) {
            OverlayEventBus.post(message)
        }
    }

    private fun dropSessionByKey(key: String, reason: String) {
        val target = stack.findByNotificationKey(key)
        if (target != null && target.isSecondaryInCall && target.isCarrierCall &&
            phoneState == TelephonyManager.CALL_STATE_OFFHOOK
        ) {
            return
        }
        val removed = stack.removeByNotificationKey(key)
        // 已是三键态的会话不在此路径误删（由 removeInCallSessionConfirmed 统一处理）
        if (removed != null && removed.isSecondaryInCall) {
            stack.upsert(removed, preserveCollapsed = true)
            return
        }
        if (removed != null && pendingActionSessionId == removed.sessionId) {
            pendingActionJob?.cancel()
            pendingActionJob = null
            pendingActionSessionId = null
        }
        if (stack.ringingCount() == 0) {
            actionExecutor.restoreMutedRingIfNeeded()
        }
        val displayed = overlayController.currentDisplayedSession()
        if (displayed != null && displayed.isSecondaryInCall &&
            stack.activeSessions().any { it.sessionId == displayed.sessionId }
        ) {
            // 当前正显示通话中三键面板，清理残留响铃记录时绝不动它
            return
        }
        val cur = overlayController.displayedSessionId()
        if (cur != null && stack.activeSessions().any { it.sessionId == cur && it.isSecondaryInCall }) {
            return
        }
        val rest = stack.activeSessions().filter { !it.collapsedBySwipe && !it.isSimulated && !it.isSecondaryInCall }
        if (cur != null && rest.any { it.sessionId == cur }) {
            if (stack.ringingCount() > 0) ensureWatchdog()
            return
        }
        val next = rest.firstOrNull()
        if (next != null) {
            showRealSession(next, isNewArrival = false)
            if (stack.ringingCount() > 0) ensureWatchdog()
        } else {
            closeOverlayAndStopSensors("通话已结束，侧边悬浮面板已同步销毁")
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var appContext: Context
    private lateinit var prefs: PrefsRepository
    private lateinit var parser: CallNotificationParser
    private lateinit var actionExecutor: CallActionExecutor
    private lateinit var audioRouteHelper: AudioRouteHelper
    private lateinit var blacklistFilter: ForegroundBlacklistFilter
    private lateinit var gateEvaluator: GateEvaluator
    private lateinit var fusionEngine: GripFusionEngine

    private val stack = ActiveCallStack()
    private lateinit var overlayController: OverlayWindowController
    private lateinit var telemetryController: TelemetryOverlayController
    private val proximityMonitorHolder = arrayOfNulls<ProximitySensorMonitor>(1)
    private var imuSampler: ImuOnDemandSampler? = null

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    var notificationListenerConnected: Boolean = false
        private set

    private var phoneState: Int = TelephonyManager.CALL_STATE_IDLE
    private var fusionJob: Job? = null
    private var pressLocked: Boolean = false
    private var lastSwitchTriggerMs: Long = 0L
    private var manualOverrideUntilMs: Long = 0L
    private var lastOnlineLearnMs: Long = 0L
    @Volatile
    private var forceTelemetryRefresh: Boolean = false

    @Volatile
    private var latestTouchData: TouchFeatureData? = null

    private val localUiTouchExtractor = TouchFeatureExtractor()
    private val postureModel = com.gripsense.caller.engine.PosturePrototypeModel()
    private val shadowLog = com.gripsense.caller.engine.ShadowDecisionLog()

    @Volatile
    private var foregroundPreviewActive: Boolean = false

    @Volatile
    private var manualLearnUntilMs: Long = 0L
    // 速记代次：连点左右速记时旧任务的延迟回调不得覆盖新任务（Kimi 评审 P0 竞态类）
    private var learnGeneration: Int = 0

    private var lastProtoSaveMs: Long = 0L
    private val touchCalibrator = TouchTransformCalibrator()

    @Volatile
    private var lastLocalUiTouchMs: Long = 0L

    @Volatile
    private var lastUiTouchXNorm: Float = -1f

    @Volatile
    private var lastUiTouchYNorm: Float = -1f

    private var lastUiCalSampleMs: Long = 0L

    @Volatile
    private var localUiKeyboardVisible: Boolean = false

    /** 本地键盘标志只在 App 内触摸新鲜时有效（v9）：旧版离开 App 后标志残留，来电被永久判为键盘冻结。 */
    private fun effectiveLocalKeyboardVisible(nowMs: Long): Boolean =
        localUiKeyboardVisible && lastLocalUiTouchMs > 0L && nowMs - lastLocalUiTouchMs <= 4000L

    fun clearLocalUiState() {
        localUiKeyboardVisible = false
        localUiTouchExtractor.setKeyboardVisible(false, android.os.SystemClock.elapsedRealtime())
    }
    private var lastRawTouchTimeFedMs: Long = 0L

    @Volatile
    private var appliedTouchTransform: TouchTransform = TouchTransform()

    @Volatile
    private var touchStreamRunningCache: Boolean = false

    @Volatile
    private var keyboardVisibleCache: Boolean = false
    private var keyboardCacheValueMs: Long = 0L

    private fun freshCachedKeyboard(nowMs: Long = android.os.SystemClock.elapsedRealtime()): Boolean {
        val t = keyboardCacheValueMs
        return keyboardVisibleCache && t > 0L && (nowMs - t) in 0L..1600L
    }

    private var lastKeyboardSentState: Boolean = false
    private var keyboardCacheRefreshMs: Long = 0L
    private var lastTouchHealthCheckMs: Long = 0L

    // 动作核验状态
    private var pendingActionSessionId: String? = null
    private var pendingActionJob: Job? = null

    // 传感器实验台状态（仅 UI 前台开启时激活）
    @Volatile
    private var labStreaming: Boolean = false
    private var labDemoSessionId: String? = null

    private val ongoingCallNotifMap = HashMap<String, Long>()
    private var lastKnownCallerTitle: String = "通话中"
    private var secondaryTogglePreviewState: Boolean = false
    private var secondaryMutePreviewState: Boolean = false
    /** 三键纵排（TRIO）来电态点了「免提」：接听成功后自动打开扬声器，只生效一次。 */
    private var answerWithSpeakerPending: Boolean = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            mainHandler.post {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> onScreenOn()
                    Intent.ACTION_SCREEN_OFF -> onScreenOff()
                    Intent.ACTION_USER_PRESENT -> refreshPrivacyState()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private val phoneStateListener = object : PhoneStateListener() {
        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            mainHandler.post { handlePhoneStateChanged(state, phoneNumber) }
        }
    }

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
        prefs = PrefsRepository(appContext)
        com.gripsense.caller.engine.HandModelModeRegistry.mode =
            com.gripsense.caller.engine.HandModelMode.fromName(prefs.handModelModeName)
        parser = CallNotificationParser(appContext)
        actionExecutor = CallActionExecutor(appContext).apply {
            onVoipAccessibilityResult = { sessionId, isAnswer, clicked ->
                if (clicked) {
                    voipA11yClickedSessionId = sessionId
                    voipA11yClickedIsAnswer = isAnswer
                }
            }
        }
        audioRouteHelper = AudioRouteHelper(appContext)
        blacklistFilter = ForegroundBlacklistFilter(appContext)
        gateEvaluator = GateEvaluator()
        fusionEngine = GripFusionEngine()

        overlayController = OverlayWindowController(appContext)
        overlayController.hostCallbacks = this
        overlayController.redactForDisplay = shouldRedactNow()
        telemetryController = TelemetryOverlayController(appContext)

        ShizukuManager.init(appContext)
        ShizukuManager.statusListener = { state ->
            mainHandler.post { onShizukuStateChanged(state) }
        }
        localUiTouchExtractor.setScreenMetrics(
            ScreenMetricsUtil.screenSize(appContext).x,
            ScreenMetricsUtil.screenSize(appContext).y
        )
        postureModel.restore(prefs.loadPosturePrototypes())
        shadowLog.decode(prefs.shadowDecisionLogData)
        appliedTouchTransform = TouchTransform.deserialize(prefs.touchTransformText)
        ShizukuManager.applyTouchTransform(appliedTouchTransform)

        ShizukuManager.snapshotListener = { snap ->
            val d = snap.toFeatureData()
            latestTouchData = d
            if (d.rawXNorm >= 0f && d.rawInputTimeMs > 0L) {
                mainHandler.post {
                    if (d.rawInputTimeMs > lastRawTouchTimeFedMs) {
                        lastRawTouchTimeFedMs = d.rawInputTimeMs
                        touchCalibrator.addRawTouch(d.rawXNorm, d.rawYNorm, d.rawInputTimeMs)
                    }
                }
            }
        }
        fusionEngine.updateTuning(currentImuTuning())
        // 注意：不再挂接「动态 IMU 极性在线翻转持久化」与「盲换手回填模板」回调，二者是旧版左右自污染的根源。
        fusionEngine.onGravityMidpointLearned = { midRad, sign ->
            mainHandler.post {
                prefs.saveGravityMidpoint(midRad, sign)
                fusionEngine.updateTuning(currentImuTuning())
            }
        }

        registerScreenReceiver()
        registerPhoneStateListener()

        if (isScreenInteractive()) {
            ShizukuManager.notifyScreenInteractive(true)
        }

        syncTelemetryWindowVisibility()
        if (hasActiveSensorDemand()) {
            startImuAndFusionLoop()
        } else {
            OverlayEventBus.postTelemetry("STANDBY · IMU 零唤醒 · 待机")
        }
    }

    private fun registerScreenReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                appContext.registerReceiver(screenReceiver, filter)
            }
        } catch (t: Throwable) {
            Log.w(App.TAG, "registerScreenReceiver failed", t)
        }
    }

    private fun registerPhoneStateListener() {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) return
        try {
            val tm = appContext.getSystemService(TelephonyManager::class.java)
            tm?.listen(phoneStateListener, PhoneStateListener.LISTEN_CALL_STATE)
        } catch (t: Throwable) {
            Log.w(App.TAG, "listen phone state failed", t)
        }
    }

    fun refreshPhonePermissionRegistration() {
        mainHandler.post { registerPhoneStateListener() }
    }

    private fun isScreenInteractive(): Boolean {
        val pm = appContext.getSystemService(PowerManager::class.java)
        return pm?.isInteractive != false
    }

    private fun shouldRedactNow(): Boolean {
        if (!prefs.privacyRedactEnabled) return false
        val km = appContext.getSystemService(KeyguardManager::class.java) ?: return false
        return try { km.isKeyguardLocked } catch (_: Throwable) { false }
    }

    private fun refreshPrivacyState() {
        overlayController.redactForDisplay = shouldRedactNow()
    }

    private fun onScreenOn() {
        if (hasActiveSensorDemand()) {
            startImuAndFusionLoop()
        }
        ShizukuManager.refreshStatus()
        ShizukuManager.notifyScreenInteractive(true)
        refreshPrivacyState()
        val next = stack.nextDisplaySession()
        if (next != null && !overlayController.isShowing() && notificationListenerConnected && !next.collapsedBySwipe) {
            showRealSession(next, isNewArrival = false)
        }
    }

    private fun onScreenOff() {
        if (!hasActiveSensorDemand()) {
            stopImuSamplerNow()
        }
        touchStreamRunningCache = false
        ShizukuManager.notifyScreenInteractive(false)
        refreshPrivacyState()
    }

    private fun onShizukuStateChanged(state: ShizukuManager.ConnectionState) {
        if (state != ShizukuManager.ConnectionState.CONNECTED) {
            touchStreamRunningCache = false
            latestTouchData = null
        } else if (isScreenInteractive()) {
            touchStreamRunningCache = true
            ShizukuManager.notifyScreenInteractive(true)
            lastTouchHealthCheckMs = 0L
        }
    }

    // ==================== 通知监听与双向同步 ====================

    fun onNotificationListenerConnected(service: IncomingNotificationListenerService) {
        mainHandler.post {
            notificationListenerConnected = true
            try {
                val active = service.activeNotifications ?: emptyArray()
                for (sbn in active) {
                    handlePostedStatusBarNotification(sbn)
                }
            } catch (_: Throwable) {
            }
            OverlayEventBus.post("通知监听服务已连接 · 真实来电联动已就绪")
        }
    }

    fun onNotificationListenerDisconnected() {
        mainHandler.post { notificationListenerConnected = false }
    }

    fun onNotificationListenerDestroyed(service: IncomingNotificationListenerService) {
        mainHandler.post { notificationListenerConnected = false }
    }

    fun onNotificationPosted(sbn: StatusBarNotification) {
        mainHandler.post {
            if (!initialized) return@post
            notificationRemovalTasks.remove(sbn.key)?.let { mainHandler.removeCallbacks(it) }
            reverifyTasks.remove(sbn.key)?.let { mainHandler.removeCallbacks(it) }
            handlePostedStatusBarNotification(sbn)
        }
    }

    fun onCarrierIncomingHint(number: String?) {
        mainHandler.post {
            if (!initialized) return@post
            if (!number.isNullOrBlank()) {
                ContactEnricher.recordScreeningNumber(number)
            }
            if (!notificationListenerConnected && PermissionHealthChecker.isNotificationListenerEnabled(appContext)) {
                IncomingNotificationListenerService.kick(appContext)
            }
            startImuAndFusionLoop()
            val activeList = runCatching {
                IncomingNotificationListenerHolder.activeInstance?.activeNotifications?.toList()
            }.getOrNull().orEmpty()
            for (sbn in activeList) {
                if (parser.isIncomingRingingNotification(sbn) && stack.findByNotificationKey(sbn.key) == null) {
                    handlePostedStatusBarNotification(sbn)
                }
            }
            val hasCarrierRinging = stack.activeSessions().any {
                !it.isSimulated && it.isCarrierCall && !it.isSecondaryInCall
            }
            if (!hasCarrierRinging && android.provider.Settings.canDrawOverlays(appContext)) {
                val rawNum = number?.takeIf { it.isNotBlank() }
                val digits = rawNum?.filter { it.isDigit() }.orEmpty()
                val displayTitle = when {
                    digits.length == 11 && digits.startsWith("1") -> "${digits.substring(0, 3)}····${digits.substring(7)}"
                    digits.length >= 9 -> "${digits.take(3)}···${digits.takeLast(4)}"
                    rawNum != null -> rawNum
                    else -> "来电"
                }
                val provisional = CapsuleSession(
                    sessionId = PROVISIONAL_CARRIER_SESSION_ID,
                    notificationKey = null,
                    packageName = "com.android.incallui",
                    sourceLabel = "手机",
                    title = displayTitle,
                    subtitle = "手机来电",
                    titleSp = if (digits.length >= 7) 10.5f else 12f,
                    isCarrierCall = true,
                    side = prefs.defaultSide
                )
                val immediate = ContactEnricher.enrich(provisional) { enriched ->
                    mainHandler.post { onContactEnriched(enriched) }
                }
                handleNewRingingSession(immediate ?: provisional)
            }
        }
    }

    private fun updateInCallSessionFromSbn(existing: CapsuleSession, sbn: StatusBarNotification) {
        val n = sbn.notification ?: return
        val updatedDecline = parser.resolveDeclineIntent(n, sbn.packageName) ?: existing.declineActionIntent
        val (speakerPi, speakerIsOn) = parser.resolveSpeakerIntent(n)
        val (mutePi, muteIsOn) = parser.resolveMuteIntent(n)
        val updated = existing.copy(
            notificationKey = sbn.key,
            packageName = sbn.packageName.ifBlank { existing.packageName },
            declineActionIntent = updatedDecline,
            speakerActionIntent = speakerPi ?: existing.speakerActionIntent,
            muteActionIntent = mutePi ?: existing.muteActionIntent,
            speakerActionIsOn = speakerIsOn ?: existing.speakerActionIsOn,
            muteActionIsOn = muteIsOn ?: existing.muteActionIsOn
        )
        if (existing.notificationKey != sbn.key) {
            stack.removeById(existing.sessionId)
        }
        stack.upsert(updated, preserveCollapsed = true)
        if (overlayController.isShowing() && overlayController.currentDisplayedSession()?.sessionId == updated.sessionId) {
            overlayController.updateSessionContent(updated)
            if (speakerIsOn != null) secondaryTogglePreviewState = speakerIsOn
            if (muteIsOn != null) secondaryMutePreviewState = muteIsOn
            if (speakerIsOn != null || muteIsOn != null) {
                refreshSecondaryButtonVisual()
            }
        }
    }

    @Volatile
    private var voipA11yClickedSessionId: String? = null

    @Volatile
    private var voipA11yClickedIsAnswer: Boolean = false

    private fun handlePostedStatusBarNotification(sbn: StatusBarNotification) {
        val n = sbn.notification ?: return
        if (prefs.blacklistPackages.contains(sbn.packageName)) return
        val isCarrierPkg = parser.isCarrierPackage(sbn.packageName)
        if (!isCarrierPkg && !prefs.voipWechatEnabled) return

        if (parser.isInCallLike(sbn)) {
            synchronized(ongoingCallNotifMap) {
                ongoingCallNotifMap[sbn.key] = System.currentTimeMillis()
            }
            val title = n.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()
            if (!title.isNullOrBlank()) lastKnownCallerTitle = title
            startProximityIfNeeded()
            val existing = stack.findByNotificationKey(sbn.key)?.takeIf { it.isSecondaryInCall }
                ?: stack.findInCallByKeyOrPackage(sbn.key, sbn.packageName, isCarrierPkg)
                ?: stack.findByNotificationKey(sbn.key)
                ?: stack.activeSessions().firstOrNull {
                    !it.isSimulated && (
                        (it.packageName.isNotBlank() && it.packageName == sbn.packageName) ||
                            (it.isCarrierCall && isCarrierPkg)
                        )
                }
            if (existing != null) {
                if (!existing.isSecondaryInCall) {
                    transitionSessionToInCall(existing, ongoingSbn = sbn, reason = "已接通，切换为免提/静音/挂断通话控制")
                } else {
                    updateInCallSessionFromSbn(existing, sbn)
                }
            }
            return
        }

        if (!parser.isIncomingRingingNotification(sbn)) return
        val parsed = parser.parseIncomingSession(sbn, prefs.defaultSide) ?: return
        if (parsed.isClone && !prefs.cloneAppSupportEnabled) return
        lastKnownCallerTitle = parsed.title

        val immediate = ContactEnricher.enrich(parsed) { enriched ->
            mainHandler.post { onContactEnriched(enriched) }
        }
        val sessionToShow = immediate ?: parsed

        val existing = stack.findByNotificationKey(sbn.key)
        // 防回跳核心：已进入通话中三键态（同会话或同包/运营商通话域），且系统并非处于 RINGING 新来电状态，
        // 迟到的响铃重放/误分类的通话控制通知一律忽略，绝不把 isSecondaryInCall 覆盖回 false。
        val sameInCall = existing?.isSecondaryInCall == true
        val pkgInCall = stack.activeInCallSessions().any {
            it.packageName == sbn.packageName || (it.isCarrierCall && parser.isCarrierPackage(sbn.packageName))
        }
        val csNow = readCallStateSafe()
        if (InCallStatePolicy.shouldSuppressRingingRegression(
                sameSessionAlreadyInCall = sameInCall,
                samePackageInCallActive = pkgInCall,
                callState = csNow,
                hasExplicitAcceptAction = parser.hasExplicitAcceptAction(n)
            )
        ) {
            val targetInCall = (existing?.takeIf { it.isSecondaryInCall })
                ?: stack.findInCallByKeyOrPackage(sbn.key, sbn.packageName, parser.isCarrierPackage(sbn.packageName))
            if (targetInCall != null) {
                val hangUpPi = parser.resolveHangUpIntent(n, sbn.packageName)
                if (hangUpPi != null && hangUpPi != targetInCall.declineActionIntent) {
                    val updated = targetInCall.copy(declineActionIntent = hangUpPi)
                    stack.upsert(updated, preserveCollapsed = true)
                    if (overlayController.isShowing() &&
                        overlayController.currentDisplayedSession()?.sessionId == updated.sessionId
                    ) {
                        overlayController.updateSessionContent(updated)
                    }
                }
            }
            return
        }
        if (existing != null) {
            if (existing.isSecondaryInCall) {
                // 仅当确认是呼叫等待/第二通真实新来电（上面策略已放行）且 sessionId 不同才新建；
                // 若 sessionId 相同也保持三键不降级。
                handleNewRingingSession(sessionToShow)
                return
            }
            val merged = sessionToShow.copy(
                side = existing.side,
                timestampMs = existing.timestampMs,
                collapsedBySwipe = existing.collapsedBySwipe
            )
            stack.upsert(merged)
            if (overlayController.isShowing() && overlayController.currentDisplayedSession()?.notificationKey == sbn.key) {
                overlayController.updateSessionContent(merged)
            } else if (!merged.collapsedBySwipe) {
                showRealSession(merged, isNewArrival = false)
            }
            startRingOverlayWatchdog()
            return
        }

        // 若此前已通过 InCallScreeningService / CALL_STATE_RINGING 秒弹了临时运营商会话，则原位升级（保留当前侧与窗口，零闪烁）
        val provisional = if (sessionToShow.isCarrierCall) {
            stack.activeSessions().firstOrNull { it.sessionId == PROVISIONAL_CARRIER_SESSION_ID }
        } else {
            null
        }
        if (provisional != null) {
            stack.removeById(provisional.sessionId)
            val upgraded = sessionToShow.copy(
                side = if (overlayController.isShowing()) overlayController.currentSide() else provisional.side,
                timestampMs = provisional.timestampMs,
                collapsedBySwipe = provisional.collapsedBySwipe
            )
            stack.upsert(upgraded)
            if (overlayController.isShowing() && overlayController.currentDisplayedSession()?.sessionId == provisional.sessionId) {
                overlayController.updateSessionContent(upgraded)
            } else if (!upgraded.collapsedBySwipe) {
                showRealSession(upgraded, isNewArrival = false)
            }
            startRingOverlayWatchdog()
            return
        }

        handleNewRingingSession(sessionToShow)
    }

    private fun onContactEnriched(enriched: CapsuleSession) {
        val current = enriched.notificationKey?.let { stack.findByNotificationKey(it) }
            ?: stack.activeSessions().firstOrNull { it.sessionId == enriched.sessionId }
            ?: return
        val merged = current.copy(
            title = enriched.title,
            titleSp = enriched.titleSp,
            avatarLabel = enriched.avatarLabel
        )
        stack.upsert(merged)
        if (overlayController.isShowing() && overlayController.currentDisplayedSession()?.sessionId == merged.sessionId) {
            overlayController.updateSessionContent(merged)
        }
    }

    fun onNotificationRemoved(notificationKey: String) {
        mainHandler.post {
            if (!initialized) return@post
            val removedOngoing = synchronized(ongoingCallNotifMap) {
                ongoingCallNotifMap.remove(notificationKey) != null
            }
            val matchingInCall = stack.activeSessions().any {
                it.isSecondaryInCall && !it.isSimulated && it.notificationKey == notificationKey
            }
            if (removedOngoing) {
                stopProximityIfIdle()
            }
            val pendingRemoved = stack.findByNotificationKey(notificationKey)
            if (pendingRemoved != null && pendingActionSessionId == pendingRemoved.sessionId) {
                OverlayEventBus.post("原来电通知已变化，正在核对通话状态…")
            }
            // 不立即删：通话中会话 500ms（remove->repost 重建/换 key 窗口期），响铃会话 1200ms 后复核 activeNotifications
            val reverifyDelayMs = if (matchingInCall || phoneState == TelephonyManager.CALL_STATE_OFFHOOK) 500L else 1200L
            scheduleReverify(notificationKey, reverifyDelayMs, "removed")
        }
    }

    private fun handleNewRingingSession(session: CapsuleSession) {
        val suppressReason = blacklistFilter.suppressionReason(session.isSimulated)
        if (suppressReason != null) {
            stack.upsert(session.copy(collapsedBySwipe = true))
            OverlayEventBus.post("来电静默避让：$suppressReason（系统原横幅正常保留）")
            return
        }
        showRealSession(session, isNewArrival = true)
        startRingOverlayWatchdog()
    }

    // ==================== 传感器实验台接口 ====================

    /**
     * 首页前台预热：用户正在模拟器/测试页停留时，提前以 ~83Hz 采样 IMU，使换手姿态学习与测试按下即响应；
     * 离开本页面（onStop）立即关闭，若来电或窗口仍活跃则继续服务通话，息屏时强制注销，坚守待机零唤醒红线。
     */
    fun setForegroundPreviewActive(active: Boolean) {
        mainHandler.post {
            foregroundPreviewActive = active
            if (active && isScreenInteractive()) {
                // 回到首页时从磁盘重载校准模板（v17）：校准保存与运行时内存脱节时
                // （如保存回调与进程状态竞态），保证首页立刻用上最新模板。
                postureModel.restore(prefs.loadPosturePrototypes())
                startImuAndFusionLoop()
                if (!overlayController.isShowing()) {
                    // 首页/测试页预览会话初始化施密特触发器（修复旧版 beginNewSession 未调用导致 committedSide 默认卡 RIGHT 且 inInitialWindow=false）
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    fusionEngine.updateTuning(currentImuTuning())
                    fusionEngine.beginNewSession(initialSensorSuggestedSide(), currentPriorScore(), nowMs)
                }
            } else {
                checkIdleTeardown(forceStopIfNoDemand = true)
            }
        }
    }

    /**
     * 2 秒握姿速记：点击后前 1.5s 供用户换到目标手自然握稳，后 0.35s 高频采集快滚转角与俯仰角均值写入原型锚点。
     */
    fun learnCurrentGripAs(side: HandSide, onFinished: (Boolean, String) -> Unit) {
        mainHandler.post {
            val generation = ++learnGeneration
            manualLearnUntilMs = android.os.SystemClock.elapsedRealtime() + 2800L
            startImuAndFusionLoop()

            mainHandler.postDelayed({
                if (generation != learnGeneration) return@postDelayed
                val rollSamples = ArrayList<Float>(20)
                val pitchSamples = ArrayList<Float>(20)
                val gyroSamples = ArrayList<Float>(20)
                val sampler = ImuSampleCollector(rollSamples, pitchSamples, gyroSamples)
                sampler.startCollecting {
                    if (generation != learnGeneration) return@startCollecting
                    if (rollSamples.size < 14) {
                        onFinished(false, "未采集到足够的传感器数据，请确认传感器正常、握稳后重试（旧模板未被覆盖）")
                        return@startCollecting
                    }
                    val meanRoll = rollSamples.average().toFloat()
                    val meanPitch = pitchSamples.average().toFloat()
                    val meanGyro = gyroSamples.average().toFloat()
                    val rollSpread = (rollSamples.maxOrNull() ?: 0f) - (rollSamples.minOrNull() ?: 0f)
                    // 速记失败绝不覆盖旧模板（v9）：晃动/漂移样本写进去只会越学越不准
                    if (meanGyro > 0.45f || rollSpread > 0.10f) {
                        onFinished(false, "采样时机身晃动或握姿漂移太大，已保留旧模板。请用${side.label()}自然握稳后重试")
                        return@startCollecting
                    }
                    // 取前/中/后三段子均值并「整体替换」该手旧模板（防止旧错误模板残留），立即生效
                    val n = rollSamples.size
                    val cleanPoints = ArrayList<Pair<Float, Float>>(3)
                    for (segIdx in 0..2) {
                        val from = segIdx * n / 3
                        val to = ((segIdx + 1) * n / 3).coerceAtMost(n)
                        if (to > from) {
                            val sr = rollSamples.subList(from, to).average().toFloat()
                            val sp = pitchSamples.subList(from, to).average().toFloat()
                            cleanPoints.add(sr to sp)
                        }
                    }
                    if (cleanPoints.isNotEmpty()) {
                        postureModel.replaceSamplesForHand(side, cleanPoints)
                    }
                    prefs.savePosturePrototypes(postureModel.toSnapshot())
                    val nowDone = android.os.SystemClock.elapsedRealtime()
                    // 用户刚用这只手握稳采了 1 秒：立即把当前锁定侧切到这只手并强制立刻刷新首页大字卡片与遥测，所见即所得
                    fusionEngine.syncLockedSide(side, nowDone)
                    manualOverrideUntilMs = nowDone + 2000L
                    forceTelemetryRefresh = true
                    val gyroHint = ""
                    val nextHint = if (postureModel.isReady) "双侧模板已齐，不摸屏也能自动判左右手" else "再用另一只手点一次速记即可完成双向全自动"
                    val msg = "已记录${side.label()}握姿模板并切至${side.label()}判定（滚转角 ${"%.1f".format(Math.toDegrees(meanRoll.toDouble()))}°）$gyroHint · $nextHint"
                    OverlayEventBus.post(msg)
                    onFinished(true, msg)
                }
            }, 1500L)
        }
    }

    private class ImuSampleCollector(
        private val rollOut: ArrayList<Float>,
        private val pitchOut: ArrayList<Float>,
        private val gyroOut: ArrayList<Float>
    ) {
        private val h = Handler(Looper.getMainLooper())
        fun startCollecting(onDone: () -> Unit) {
            tick(0, onDone)
        }
        private fun tick(n: Int, onDone: () -> Unit) {
            if (n >= 20) {
                onDone()
                return
            }
            val sampler = CallRuntime.currentImuSamplerRef()
            if (sampler != null) {
                val est = sampler.currentEstimate()
                if (est.sensorAgeMs <= 200L) {
                    rollOut.add(est.rollRad)
                    pitchOut.add(est.pitchRad)
                    gyroOut.add(est.gyroMag)
                }
            }
            h.postDelayed({ tick(n + 1, onDone) }, 50L)
        }
    }

    private fun currentImuSamplerRef(): ImuOnDemandSampler? = imuSampler

    fun posturePrototypeStatusText(): String = postureModel.describeStatus()

    fun setLabStreaming(enabled: Boolean, linkedCapsule: Boolean) {
        mainHandler.post {
            labStreaming = enabled
            if (enabled) {
                startImuAndFusionLoop()
                if (!linkedCapsule && labDemoSessionId != null) {
                    labDemoSessionId?.let { stack.removeById(it) }
                    labDemoSessionId = null
                    if (overlayController.currentDisplayedSession()?.subtitle == "实验台联动") {
                        overlayController.dismissAnimated("已关闭实验台联动胶囊")
                    }
                }
                if (linkedCapsule && !overlayController.isShowing()) {
                    val side = initialSensorSuggestedSide()
                    val demo = CallSimulator.buildSession(SimScene.LONG_NAME, side).copy(
                        title = "传感器实时握姿",
                        subtitle = "实验台联动"
                    )
                    labDemoSessionId = demo.sessionId
                    stack.upsert(demo)
                    fusionEngine.updateTuning(currentImuTuning())
                    fusionEngine.beginNewSession(side, currentPriorScore(), android.os.SystemClock.elapsedRealtime())
                    overlayController.showSession(demo, prefs.hotYRatio(side), "传感器演示")
                }
            } else {
                // 移除实验台演示会话并收起对应窗口（若当前显示的是实验台窗口）
                labDemoSessionId?.let { demoId -> stack.removeById(demoId) }
                labDemoSessionId = null
                val current = overlayController.currentDisplayedSession()
                if (current != null && current.subtitle == "实验台联动") {
                    overlayController.dismissAnimated("实验台已关闭，联动演示胶囊已收起") {
                        checkIdleTeardown(forceStopIfNoDemand = true)
                    }
                }
                checkIdleTeardown(forceStopIfNoDemand = true)
            }
        }
    }

    private fun currentPriorScore(): Float {
        val s = fusionEngine.smoothedS
        return if (abs(s) > 0.1f) s else 0f
    }

    private fun currentImuTuning(): ImuTuning = ImuTuning(
        imuPolaritySign = prefs.imuPolaritySign,
        gravityRollBiasRad = prefs.gravityRollBiasRad,
        gravityPolaritySign = prefs.gravityPolaritySign,
        calibrationDone = prefs.calibrationDone,
        hasGravityMidpoint = prefs.gravityMidpointLearned,
        gravityMidpointRad = prefs.gravityMidpointRad,
        gravityMidpointSign = prefs.gravityMidpointSign,
        responseSensitivity = prefs.responseSensitivity
    )

    /**
     * 依据当前最新触控/传感器缓存给出建议初始侧（纯内存读取，绝不阻塞主线程做 Binder IPC）。
     */
    private fun initialSensorSuggestedSide(): HandSide {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val (snap, ok) = bestTouchSnapshot(nowMs)
        if (ok && snap != null && !snap.keyboardFiltered && !snap.multiFingerSuppressed) {
            val touchAge = if (snap.evidenceTimestampMs > 0L) (nowMs - snap.evidenceTimestampMs).coerceAtLeast(0L) else Long.MAX_VALUE
            // 1. 确认的实时掌肉接触（非环握四指）
            if (snap.hasPalmContact && nowMs - snap.palmLastMs <= 1500L) {
                return if (snap.palmIsLeft) HandSide.LEFT else HandSide.RIGHT
            }
            // 2. 当前手指正在屏上且触点 X 标定后方向明确
            if (snap.liveTouchActive && snap.lastTouchXNorm in 0f..1f) {
                val d = com.gripsense.caller.engine.TouchCalibrationModel.clickDirection(snap.lastTouchXNorm)
                if (abs(d) >= 0.22f) return if (d < 0f) HandSide.LEFT else HandSide.RIGHT
            }
            // 3. 用户专属握姿模板（纯传感器不摸屏）
            val estImu0 = imuSampler?.currentEstimate()
            if (estImu0 != null && estImu0.sensorAgeMs <= 600L) {
                val (pDir, pConf) = postureModel.estimate(estImu0.rollRad, estImu0.pitchRad, estImu0.gyroMag)
                if (pConf >= 0.28f && abs(pDir) >= 0.22f) return if (pDir < 0f) HandSide.LEFT else HandSide.RIGHT
            }
            // 4. 近 3 秒内标定后的触控方向记忆
            if (touchAge <= 3000L && snap.confidence >= 0.28f && abs(snap.directionScore) >= 0.25f) {
                return if (snap.directionScore < 0f) HandSide.LEFT else HandSide.RIGHT
            }
        }
        // 已学习左右握姿原型：当前机身静态握持姿态直接决定初始弹出侧（不摸屏幕也精准落在握持手）
        run {
            val estImu = imuSampler?.currentEstimate()
            if (estImu != null && estImu.sensorAgeMs <= 600L) {
                val (pDir, pConf) = postureModel.estimate(estImu.rollRad, estImu.pitchRad, estImu.gyroMag)
                if (pConf >= 0.28f && abs(pDir) >= 0.22f) {
                    return if (pDir < 0f) HandSide.LEFT else HandSide.RIGHT
                }
            }
        }
        if (abs(fusionEngine.smoothedS) > 0.22f) {
            return if (fusionEngine.smoothedS < 0f) HandSide.LEFT else HandSide.RIGHT
        }
        return prefs.defaultSide
    }

    /**
     * 最优触控快照来源：
     * - 近 3.5s 内用户在本 App 界面触摸 → 使用 Android 框架精确坐标喂入的本地提取器结果（100% 左右准确，不依赖 Shizuku 量程）；
     * - 其他场景（其他 App / 桌面 / 锁屏）→ 使用 Shizuku 触控流快照（已叠加自动标定的坐标变换）。
     */
    private fun bestTouchSnapshot(nowMs: Long): Pair<TouchFeatureData?, Boolean> {
        if (nowMs - lastLocalUiTouchMs <= 3500L && lastLocalUiTouchMs > 0L) {
            val local = localUiTouchExtractor.getFeatureData(nowMs)
            if (local.confidence > 0.05f || local.liveTouchActive) {
                return Pair(local, true)
            }
        }
        val remote = latestTouchData
        val remoteOk = ShizukuManager.isReady() && (touchStreamRunningCache || remote != null)
        return Pair(remote, remoteOk)
    }

    /**
     * 主进程接收 Android 框架精确触点事件（由 MainActivity.dispatchTouchEvent 调用）：
     * 1. 喂入本地提取器，作为本 App 内的精确左右手输入；
     * 2. 与 Shizuku 原始触控流做时间配对，自动计算坐标缩放/对调/反相校正变换并下发到 UserService。
     */
    private val activeUiPointers = LinkedHashMap<Int, Int>() // pointerId -> assignedSlot

    fun onUiMotionTouch(context: Context, ev: MotionEvent, uiKeyboardVisible: Boolean = false) {
        localUiKeyboardVisible = uiKeyboardVisible
        localUiTouchExtractor.setKeyboardVisible(uiKeyboardVisible, android.os.SystemClock.elapsedRealtime())
        val size = ScreenMetricsUtil.screenSize(context)
        if (size.x <= 0 || size.y <= 0) return
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val framePts = ArrayList<com.gripsense.caller.engine.RawTouchPoint>(4)

        synchronized(activeUiPointers) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activeUiPointers.clear()
                    activeUiPointers[ev.getPointerId(0)] = 0
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    val pid = ev.getPointerId(ev.actionIndex)
                    val usedSlots = activeUiPointers.values.toSet()
                    var slot = 0
                    while (slot in usedSlots && slot < 16) slot++
                    activeUiPointers[pid] = slot
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val pidUp = ev.getPointerId(ev.actionIndex)
                    activeUiPointers.remove(pidUp)
                }
            }

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                    for (i in 0 until ev.pointerCount) {
                        val pid = ev.getPointerId(i)
                        if (ev.actionMasked == MotionEvent.ACTION_POINTER_UP && pid == ev.getPointerId(ev.actionIndex)) continue
                        val slot = activeUiPointers[pid] ?: run {
                            val s = i.coerceAtMost(15)
                            activeUiPointers[pid] = s
                            s
                        }
                        // ev.rawX/rawY 对应 pointer 0 的屏幕坐标，加上各指相对 pointer 0 的偏移得到每指屏幕坐标
                        val offX = ev.rawX - ev.getX(0)
                        val offY = ev.rawY - ev.getY(0)
                        val sx = ((ev.getX(i) + offX) / size.x.toFloat()).coerceIn(0f, 1f)
                        val sy = ((ev.getY(i) + offY) / size.y.toFloat()).coerceIn(0f, 1f)
                        val sz = ev.getSize(i)
                        val major = if (sz > 0.001f) (sz * 350f).toInt().coerceIn(4, 80) else 10
                        framePts.add(com.gripsense.caller.engine.RawTouchPoint(slot, pid + 1, sx, sy, major, 0))
                        if (i == 0) {
                            lastUiTouchXNorm = sx
                            lastUiTouchYNorm = sy
                        }
                    }
                    lastLocalUiTouchMs = nowMs
                    localUiTouchExtractor.onTouchFrame(framePts, nowMs)

                    // 只在非键盘、单指触点做自动坐标标定配对，避免多指/键盘触点错配出翻转矩阵
                    if (!uiKeyboardVisible && ev.pointerCount == 1 && framePts.isNotEmpty()) {
                        val p0 = framePts[0]
                        val shouldSample = ev.actionMasked == MotionEvent.ACTION_DOWN || (nowMs - lastUiCalSampleMs >= 400L)
                        if (shouldSample && p0.yNorm in 0.06f..0.95f) {
                            lastUiCalSampleMs = nowMs
                            val est = touchCalibrator.addUiTouch(p0.xNorm, p0.yNorm, nowMs)
                            applyCalibratedTransformIfChanged(est)
                        }
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    activeUiPointers.clear()
                    localUiTouchExtractor.onTouchFrame(emptyList(), nowMs)
                }
            }
        }
    }

    private fun applyCalibratedTransformIfChanged(newT: TouchTransform?) {
        if (newT == null || newT.keyString() == appliedTouchTransform.keyString()) return
        appliedTouchTransform = newT
        prefs.touchTransformText = newT.serialize()
        ShizukuManager.applyTouchTransform(newT)
        val modeDesc = when {
            newT.swapAxes -> "XY 轴对调"
            newT.invertX || newT.invertY -> "坐标轴反相"
            abs(newT.scaleX - 1f) > 0.03f || abs(newT.offsetX) > 0.03f -> "线性量程缩放/偏移"
            else -> "精细校准"
        }
        OverlayEventBus.post("已用 ${touchCalibrator.currentPairCount()} 组配对触点自动校正原始坐标（$modeDesc），其他 App 内触控映射同步生效")
    }

    /**
     * 跟手测试板点按：立即用当前指尖精确位置（侧 + 高度）弹出胶囊并启动实时融合。
     */
    fun triggerDemoAtCurrentUiTouch(scene: SimScene = SimScene.LONG_NAME) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val (snap, _) = bestTouchSnapshot(nowMs)
        val side = if (snap != null && snap.lastTouchXNorm in 0f..1f) {
            if (snap.lastTouchXNorm < 0.5f) HandSide.LEFT else HandSide.RIGHT
        } else prefs.defaultSide
        val yRatio = when {
            snap != null && snap.thumbLiveYNorm in 0.08f..0.95f -> snap.thumbLiveYNorm
            snap != null && snap.lastTouchYNorm in 0.08f..0.95f -> snap.lastTouchYNorm
            else -> prefs.hotYRatio(side)
        }
        val session = CallSimulator.buildSession(scene, side)
        showRealSession(session, isNewArrival = true, explicitInitialRatio = yRatio)
        OverlayEventBus.post("指尖位置直出：${side.label()} · 高度 ${(yRatio * 100).roundToInt()}%（按住左右滑动可实时切边）")
    }

    fun resetTouchAndGravityCalibration() {
        appliedTouchTransform = TouchTransform()
        prefs.touchTransformText = null
        ShizukuManager.applyTouchTransform(appliedTouchTransform)
        touchCalibrator.reset()
        prefs.clearGravityMidpoint()
        prefs.gravityRollBiasRad = 0f
        prefs.gravityPolaritySign = 1f
        prefs.imuPolaritySign = 1f
        postureModel.clear()
        prefs.clearPosturePrototypes()
        fusionEngine.updateTuning(currentImuTuning())
        fusionEngine.resetMidpointLearningProgress()
        OverlayEventBus.post("已重置坐标校正、重力中点与左右握姿原型模板，重新自适应标定")
    }

    fun touchDiagnosticsSummary(): String {
        val uiX = if (lastUiTouchXNorm >= 0f) "%.2f".format(lastUiTouchXNorm) else "--"
        val rawX = latestTouchData?.let { if (it.rawXNorm >= 0f) "%.2f".format(it.rawXNorm) else "--" } ?: "--"
        val corrX = latestTouchData?.let { if (it.lastTouchXNorm >= 0f) "%.2f".format(it.lastTouchXNorm) else "--" } ?: "--"
        val t = appliedTouchTransform
        val tState = if (t.isIdentity) "恒等" else "scale=%.2f/off=%.2f/swap=%s".format(t.scaleX, t.offsetX, t.swapAxes)
        val gravState = if (prefs.gravityMidpointLearned) "已学习中点" else "未学习中点(限幅防漂)"
        return "触点X：框架=$uiX · 原始=$rawX → 校正后=$corrX\n映射：$tState · 握姿原型：${postureModel.describeStatus()}\n${com.gripsense.caller.engine.BundledHandModelRegistry.statusSummary}"
    }

    // ==================== 弹出与定位 ====================

    fun showSimulatedScene(scene: SimScene, explicitSide: HandSide?) {
        startImuAndFusionLoop()
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val (bestSnap, bestOk) = bestTouchSnapshot(nowMs)
        val fingerPreferredSide: HandSide? = if (prefs.followFingerInDemo && bestOk && bestSnap != null &&
            bestSnap.lastTouchXNorm in 0f..1f && nowMs - bestSnap.lastTouchElapsedMs <= 3500L
        ) {
            if (bestSnap.lastTouchXNorm < 0.5f) HandSide.LEFT else HandSide.RIGHT
        } else null

        if (scene == SimScene.EAR_PICKUP_PANEL) {
            ensureForegroundKeepAliveService()
            val side = explicitSide ?: fingerPreferredSide ?: initialSensorSuggestedSide()
            val s = CallSimulator.buildSession(SimScene.EAR_PICKUP_PANEL, side)
            stack.upsert(s)
            fusionEngine.updateTuning(currentImuTuning())
            fusionEngine.beginNewSession(side, currentPriorScore(), nowMs)
            val currentGate = run {
                val est = imuSampler?.currentEstimate() ?: com.gripsense.caller.engine.ImuEstimate()
                val landscape = appContext.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                gateEvaluator.evaluate(est.gx, est.gy, est.gz, est.gyroMag, landscape, false)
            }
            val yEst = YAxisEstimator.estimate(
                side = side,
                snapshot = if (bestOk) bestSnap else null,
                nowElapsedMs = nowMs,
                leftHotRatio = prefs.hotYRatio(HandSide.LEFT),
                rightHotRatio = prefs.hotYRatio(HandSide.RIGHT),
                screenHeightPx = ScreenMetricsUtil.screenSize(appContext).y,
                palmOffsetPx = ScreenMetricsUtil.dp(appContext, prefs.palmYOffsetDp.toFloat()),
                lyingOffsetRatio = currentGate.lyingOffsetRatio,
                pitchDeg = currentGate.pitchDeg
            )
            overlayController.showSession(s, yEst.first, yEst.second)
            OverlayEventBus.post("模拟二次面板已弹出 · 传感器实时融合运行中 · ${side.label()}（${yEst.second}）")
            return
        }

        val side = explicitSide ?: fingerPreferredSide ?: initialSensorSuggestedSide()
        val session = CallSimulator.buildSession(scene, side)
        val explicitRatio: Float? = if (prefs.followFingerInDemo && bestOk && bestSnap != null &&
            bestSnap.lastTouchYNorm in 0.15f..0.94f &&
            nowMs - bestSnap.lastTouchElapsedMs <= 3500L
        ) bestSnap.lastTouchYNorm else null
        showRealSession(session, isNewArrival = true, explicitInitialRatio = explicitRatio)
    }

    /** 仅看屏幕方向（不是加速度计躺姿）：平放在桌上未必是横屏，屏幕转成横屏才算。 */
    private fun isLandscapeScreen(): Boolean =
        appContext.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    private fun showRealSession(session: CapsuleSession, isNewArrival: Boolean, explicitInitialRatio: Float? = null) {
        // 「横屏时不显示胶囊」：新来电（含模拟来电）在横屏时静默跳过弹出，不创建悬浮窗；已接通的通话面板不受影响。
        if (isNewArrival && prefs.landscapeHideCapsule && isLandscapeScreen()) {
            OverlayEventBus.post("横屏时不显示胶囊：已跳过本次弹出")
            return
        }
        // 最终安全网：任何路径（看门狗/重连补投/电话状态回调/联系人补全）都不能在通话中三键仍有效时改弹响铃双键，
        // 除非系统真实处于 CALL_STATE_RINGING（如呼叫等待/第二通新来电）。
        if (!session.isSimulated && !session.isSecondaryInCall) {
            val activeInCall = stack.activeInCallSessions().firstOrNull { !it.isSimulated }
            if (activeInCall != null) {
                val cs = readCallStateSafe()
                val allowNewRing = cs == TelephonyManager.CALL_STATE_RINGING && session.acceptActionIntent != null
                if (!allowNewRing) {
                    if (!overlayController.isShowing()) {
                        showRealSession(activeInCall, isNewArrival = false)
                    } else if (overlayController.currentDisplayedSession()?.sessionId != activeInCall.sessionId) {
                        overlayController.updateSessionContent(activeInCall)
                    }
                    return
                }
            }
        }
        ensureForegroundKeepAliveService()
        // 先启动 IMU 再定初始侧（v9）：旧版待机来电时 sampler 为 null，姿态模板根本用不上；
        // 同时清掉可能残留的按压锁/本地键盘标志，避免新会话一开始就被冻结。
        if (isNewArrival) {
            pressLocked = false
            clearLocalUiState()
        }
        startImuAndFusionLoop()
        val imuAgeAtStart = imuSampler?.currentEstimate()?.sensorAgeMs ?: Long.MAX_VALUE

        val nowMs = android.os.SystemClock.elapsedRealtime()
        val (snapshot, touchStreamOk) = bestTouchSnapshot(nowMs)

        // 初始左右侧：近 4 秒真实触点/掌肉位置优先（手在哪里弹哪里），否则取触控方向与 IMU 融合先验
        val initialSide: HandSide = when {
            !session.isSimulated -> initialSensorSuggestedSide()
            session.isSimulated && overlayController.isShowing() && !isNewArrival -> {
                overlayController.currentSide()
            }
            session.isSimulated -> session.side
            else -> initialSensorSuggestedSide()
        }

        val screenH = ScreenMetricsUtil.screenSize(appContext).y
        val palmOffsetPx = ScreenMetricsUtil.dp(appContext, prefs.palmYOffsetDp.toFloat())

        val currentGate = run {
            val est = imuSampler?.currentEstimate() ?: com.gripsense.caller.engine.ImuEstimate()
            val landscape = appContext.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
            gateEvaluator.evaluate(est.gx, est.gy, est.gz, est.gyroMag, landscape, false)
        }
        val yPair: Pair<Float, String> = YAxisEstimator.estimate(
            side = initialSide,
            snapshot = if (touchStreamOk) snapshot else null,
            nowElapsedMs = nowMs,
            leftHotRatio = prefs.hotYRatio(HandSide.LEFT),
            rightHotRatio = prefs.hotYRatio(HandSide.RIGHT),
            screenHeightPx = screenH,
            palmOffsetPx = palmOffsetPx,
            explicitTouchRatio = explicitInitialRatio,
            allowRecentTouchPriority = true,
            lyingOffsetRatio = currentGate.lyingOffsetRatio,
            pitchDeg = currentGate.pitchDeg
        )

        val positioned = session.copy(
            side = initialSide,
            collapsedBySwipe = false,
            timestampMs = if (isNewArrival) System.currentTimeMillis() else session.timestampMs
        )
        stack.upsert(positioned, preserveCollapsed = false)
        overlayController.redactForDisplay = shouldRedactNow()

        if (isNewArrival || !overlayController.isShowing() || overlayController.currentDisplayedSession()?.sessionId != positioned.sessionId) {
            fusionEngine.updateTuning(currentImuTuning())
            fusionEngine.beginNewSession(
                initialSide,
                if (snapshot != null && touchStreamOk && !snapshot.keyboardFiltered && !snapshot.multiFingerSuppressed &&
                    snapshot.confidence >= 0.20f && snapshot.evidenceTimestampMs > 0L &&
                    (nowMs - snapshot.evidenceTimestampMs) < 3000L
                ) snapshot.directionScore else 0f,
                nowMs
            )
        }

        overlayController.showSession(positioned, yPair.first, yPair.second)
        if (!positioned.isSimulated && isNewArrival) {
            // 冷启动纠正：传感器预热后尽快重评初始侧（冷启动时加测 120ms/300ms），避免卡在默认右侧
            val sideAtStart = positioned.side
            val sessionIdAtStart = positioned.sessionId
            val checkDelays = if (imuAgeAtStart > 600L) longArrayOf(120L, 300L, 900L) else longArrayOf(900L)
            for (delayMs in checkDelays) {
                mainHandler.postDelayed({
                    if (overlayController.isShowing() &&
                        overlayController.currentDisplayedSession()?.sessionId == sessionIdAtStart &&
                        overlayController.currentSide() == sideAtStart &&
                        android.os.SystemClock.elapsedRealtime() >= manualOverrideUntilMs
                    ) {
                        val suggested = initialSensorSuggestedSide()
                        if (suggested != sideAtStart) requestSwitchToSide(suggested, manual = false)
                    }
                }, delayMs)
            }
        }
        startProximityIfNeeded()

        OverlayEventBus.post(
            "弹出「${positioned.title}」· ${positioned.side.label()} · 接听圆心高度 ${(yPair.first * 100).roundToInt()}%（${yPair.second}）· 传感器判定运行中"
        )
    }

    // ==================== 动作与状态核验闭环（核心） ====================

    override fun onPrimaryAction(session: CapsuleSession) {
        if (session.isSecondaryInCall) {
            handleSecondaryPrimaryToggle(session)
            return
        }

        if (session.isSimulated) {
            HapticUtil.acceptCrisp(appContext)
            prefs.learnYRatio(session.side, overlayController.currentTargetYRatio())
            transitionSessionToInCall(session, ongoingSbn = null, reason = "已模拟接听「${session.title}」· 切换为免提/静音/挂断")
            return
        }

        if (pendingActionSessionId != null) {
            OverlayEventBus.post("上一动作正在核验结果，请稍候（防重复指令）")
            return
        }

        prefs.learnYRatio(session.side, overlayController.currentTargetYRatio())
        pendingActionSessionId = session.sessionId
        pendingActionJob = scope.launch {
            runVerifiedActionLoop(session, isAnswer = true)
        }
    }

    override fun onMuteAction(session: CapsuleSession) {
        if (!session.isSecondaryInCall) {
            // 三键纵排（TRIO）来电态的中间键是「免提」：接听，并在接通后自动打开扬声器
            if (prefs.capsuleFormStyle == CapsuleFormStyle.TRIO) {
                answerWithSpeakerPending = true
                onPrimaryAction(session)
            }
            return
        }
        if (session.isSimulated) {
            secondaryMutePreviewState = !secondaryMutePreviewState
            refreshSecondaryButtonVisual()
            HapticUtil.touchTick(appContext)
            OverlayEventBus.post("通话中预览：麦克风${if (secondaryMutePreviewState) "已静音" else "已取消静音"}")
            return
        }
        val enriched = enrichInCallActionIntents(session)
        val currentlyMuted = enriched.muteActionIsOn ?: secondaryMutePreviewState
        val targetMuted = !currentlyMuted
        val (ok, muted) = actionExecutor.executeMuteToggle(enriched, targetMuted)
        if (ok) {
            secondaryMutePreviewState = muted
            refreshSecondaryButtonVisual()
        }
        OverlayEventBus.post(if (ok) "麦克风${if (muted) "已静音" else "已取消静音"}" else "麦克风静音切换被系统拒绝")
    }

    override fun onSecondaryAction(session: CapsuleSession) {
        if (session.isSimulated) {
            HapticUtil.declineDouble(appContext)
            prefs.learnYRatio(session.side, overlayController.currentTargetYRatio())
            stack.removeById(session.sessionId)
            advanceOrDismissAfterSessionEnd("已模拟挂断「${session.title}」（微沉双震）")
            return
        }

        if (pendingActionSessionId != null) {
            OverlayEventBus.post("上一动作正在核验结果，请稍候（防重复指令）")
            return
        }

        prefs.learnYRatio(session.side, overlayController.currentTargetYRatio())
        pendingActionSessionId = session.sessionId
        pendingActionJob = scope.launch {
            runVerifiedActionLoop(session, isAnswer = false)
        }
    }

    /**
     * 分轨执行 + 延时状态核验 + 失败自动升级下一轨。
     */
    private suspend fun runVerifiedActionLoop(session: CapsuleSession, isAnswer: Boolean) {
        try {
            runVerifiedActionLoopInner(session, isAnswer)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            OverlayEventBus.post("接听/挂断执行异常，面板已保留，可重试")
        } finally {
            com.gripsense.caller.service.VoipCallAccessibilityService.cancelPending()
            if (pendingActionSessionId == session.sessionId) {
                pendingActionSessionId = null
            }
        }
    }

    private suspend fun runVerifiedActionLoopInner(session: CapsuleSession, isAnswer: Boolean) {
        val label = if (isAnswer) "接听" else "挂断"
        voipA11yClickedSessionId = null
        var workingSession = session
        if (!isAnswer && workingSession.isSecondaryInCall) {
            val liveSbn = findActiveOngoingSbn(workingSession)
            val liveDecline = liveSbn?.notification?.let { parser.resolveDeclineIntent(it, liveSbn.packageName) }
            if (liveDecline != null) {
                workingSession = workingSession.copy(
                    notificationKey = liveSbn.key,
                    declineActionIntent = liveDecline
                )
            }
        }
        val maxSteps = actionExecutor.maxSteps(workingSession, isAnswer)
        val triedChannels = ArrayList<String>()
        val defaultPollDelays = longArrayOf(120L, 150L, 200L, 250L, 300L, 400L, 500L)
        val voipA11yPollDelays = longArrayOf(150L, 200L, 250L, 300L, 400L, 500L, 500L, 600L, 600L, 700L)

        for (step in 0 until maxSteps) {
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) return

            if (isAnswer && isSessionInCallNow(workingSession)) {
                finishVerifiedAction(workingSession, isAnswer = true, "已接通通话，切换为免提/静音/挂断控制")
                return
            }

            if (isAnswer && workingSession.isCarrierCall) {
                val csNow = readCallStateSafe()
                val stillRingingNow = isNotificationStillRinging(workingSession)
                if (csNow == TelephonyManager.CALL_STATE_IDLE && stillRingingNow == false) {
                    finishVerifiedAction(workingSession, isAnswer = false, "来电已结束，已停止接听重试")
                    return
                }
            }

            // 发送前先检查是否已达成（例如用户已在顶部横幅手动接听/挂断）
            val preState = verifyDesiredCallState(workingSession, isAnswer)
            if (preState == VerifyState.REACHED) {
                finishVerifiedAction(workingSession, isAnswer, "电话已处于${label}后状态")
                return
            }

            val attempt = withContext(Dispatchers.IO) { actionExecutor.executeStep(workingSession, isAnswer, step) }
            OverlayEventBus.post("正在$label：尝试「${attempt.channelLabel}」...")
            triedChannels.add("${attempt.channelLabel}${if (attempt.dispatched) "" else "（未能发送）"}")

            if (attempt.dispatched) {
                val delays = if (!workingSession.isCarrierCall && step == 1) voipA11yPollDelays else defaultPollDelays
                // 快速自适应轮询观察真实状态变化
                for (waitMs in delays) {
                    delay(waitMs)
                    if (!kotlinx.coroutines.currentCoroutineContext().isActive) return
                    if (isAnswer && isSessionInCallNow(workingSession)) {
                        finishVerifiedAction(workingSession, isAnswer = true, "已接通通话，切换为免提/静音/挂断控制")
                        return
                    }
                    if (isAnswer && workingSession.isCarrierCall) {
                        val csWait = readCallStateSafe()
                        val stillRingingWait = isNotificationStillRinging(workingSession)
                        if (csWait == TelephonyManager.CALL_STATE_IDLE && stillRingingWait == false) {
                            finishVerifiedAction(workingSession, isAnswer = false, "来电已结束，已停止接听重试")
                            return
                        }
                    }
                    val st = verifyDesiredCallState(workingSession, isAnswer)
                    if (st == VerifyState.REACHED) {
                        finishVerifiedAction(workingSession, isAnswer, "已通过「${attempt.channelLabel}」完成$label")
                        return
                    }
                }
                // 若通道已投递但无法核验（例如缺少电话权限且通知监听又断开），对投递成功的 PendingIntent 记为待确认成功处理：
                if (stUnverifiableButDispatched(isAnswer, workingSession)) {
                    finishVerifiedAction(workingSession, isAnswer, "已向「${attempt.channelLabel}」发送$label 指令（未获状态回执，请留意系统提示）")
                    return
                }
            }
        }

        // 所有通道均未确认生效：绝不误切通话中三键；若为微信/VoIP 未开启无障碍辅助接听，拉起目标应用让用户直接点按
        pendingActionSessionId = null
        answerWithSpeakerPending = false
        if (!workingSession.isCarrierCall) {
            val a11yActive = prefs.voipAccessibilityAssistEnabled &&
                com.gripsense.caller.service.VoipCallAccessibilityService.isConnected()
            if (a11yActive) {
                HapticUtil.touchTick(appContext)
                OverlayEventBus.post(
                    "已唤起「${workingSession.sourceLabel}」通话界面，但未自动匹配到${label}按钮，请直接在屏幕点按"
                )
                return
            }
            val launched = actionExecutor.launchVoipAppUi(workingSession)
            if (launched) {
                HapticUtil.touchTick(appContext)
                OverlayEventBus.post(
                    "已拉起「${workingSession.sourceLabel}」通话界面；在设置开启「实验功能 · 无障碍辅助接听」可自动点按${label}键"
                )
                return
            }
        }
        HapticUtil.declineDouble(appContext)
        val hint = buildFailureDiagnostic(workingSession, isAnswer, triedChannels)
        OverlayEventBus.post("【${label}未生效】侧边面板已保留。$hint")
    }

    private enum class VerifyState { REACHED, NOT_REACHED, UNVERIFIABLE }

    private fun readCallStateSafe(): Int {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) return -1
        return try {
            appContext.getSystemService(TelephonyManager::class.java)?.callState ?: -1
        } catch (_: Throwable) {
            -1
        }
    }

    private fun findActiveOngoingSbn(session: CapsuleSession): StatusBarNotification? {
        val list = runCatching {
            IncomingNotificationListenerHolder.activeInstance?.activeNotifications?.toList()
        }.getOrNull().orEmpty()
        return list.firstOrNull { sbn ->
            (session.notificationKey != null && sbn.key == session.notificationKey && parser.isInCallLike(sbn)) ||
                (session.packageName.isNotBlank() && sbn.packageName == session.packageName && parser.isInCallLike(sbn)) ||
                (session.isCarrierCall && parser.isCarrierPackage(sbn.packageName) && parser.isInCallLike(sbn))
        }
    }

    private fun enrichInCallActionIntents(session: CapsuleSession): CapsuleSession {
        if (session.speakerActionIntent != null && session.muteActionIntent != null) return session
        val liveSbn = findActiveOngoingSbn(session) ?: return session
        val n = liveSbn.notification ?: return session
        val (speakerPi, speakerIsOn) = parser.resolveSpeakerIntent(n)
        val (mutePi, muteIsOn) = parser.resolveMuteIntent(n)
        val declinePi = parser.resolveDeclineIntent(n, liveSbn.packageName)
        return session.copy(
            notificationKey = liveSbn.key,
            declineActionIntent = declinePi ?: session.declineActionIntent,
            speakerActionIntent = speakerPi ?: session.speakerActionIntent,
            muteActionIntent = mutePi ?: session.muteActionIntent,
            speakerActionIsOn = speakerIsOn ?: session.speakerActionIsOn,
            muteActionIsOn = muteIsOn ?: session.muteActionIsOn
        )
    }

    private fun isOngoingNotificationStillActive(session: CapsuleSession): Boolean? {
        if (!notificationListenerConnected) return null
        return try {
            val listener = IncomingNotificationListenerHolder.activeInstance ?: return null
            val list = listener.activeNotifications ?: return null
            list.any { sbn ->
                (session.notificationKey != null && sbn.key == session.notificationKey) ||
                    (session.packageName.isNotBlank() && sbn.packageName == session.packageName && parser.isInCallLike(sbn)) ||
                    (session.isCarrierCall && parser.isCarrierPackage(sbn.packageName) && parser.isInCallLike(sbn))
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun isNotificationStillRinging(session: CapsuleSession): Boolean? {
        if (!notificationListenerConnected) return null
        val key = session.notificationKey ?: return null
        return try {
            val listener = IncomingNotificationListenerHolder.activeInstance ?: return null
            val list = listener.activeNotifications ?: return null
            val match = list.firstOrNull { it.key == key } ?: return false // 原通知已消失
            parser.isIncomingRingingNotification(match)
        } catch (_: Throwable) {
            null
        }
    }

    private fun verifyDesiredCallState(session: CapsuleSession, isAnswer: Boolean): VerifyState {
        val cs = readCallStateSafe()
        val a11yConfirmed = voipA11yClickedSessionId == session.sessionId && voipA11yClickedIsAnswer == isAnswer

        // P0 挂断核验：通话中态（isSecondaryInCall）绝不能以 isNotificationStillRinging == false 误判为已挂断
        if (session.isSecondaryInCall && !isAnswer) {
            if (session.isCarrierCall && cs != -1) {
                return if (cs == TelephonyManager.CALL_STATE_IDLE) VerifyState.REACHED else VerifyState.NOT_REACHED
            }
            if (!session.isCarrierCall && a11yConfirmed && !isAudioInCall()) {
                return VerifyState.REACHED
            }
            val ongoingActive = isOngoingNotificationStillActive(session)
            return when (ongoingActive) {
                false -> {
                    if (session.isCarrierCall && cs == -1 && isAudioInCall()) {
                        VerifyState.NOT_REACHED
                    } else {
                        VerifyState.REACHED
                    }
                }
                true -> VerifyState.NOT_REACHED
                null -> if (session.isCarrierCall && !isAudioInCall()) VerifyState.REACHED else VerifyState.UNVERIFIABLE
            }
        }

        val stillRinging = isNotificationStillRinging(session)
        if (session.isCarrierCall && cs != -1) {
            // 呼叫等待场景下系统电话本就处于 OFFHOOK，只要来电通知仍在响铃就不能提前判为已接听
            if (isAnswer && cs == TelephonyManager.CALL_STATE_OFFHOOK && stillRinging != true) return VerifyState.REACHED
            if (!isAnswer && cs == TelephonyManager.CALL_STATE_IDLE) return VerifyState.REACHED
        }

        // VoIP（微信等）接听严格核验：通知横幅被拉起页面冲掉不等于已接通，必须有真实通话音频、通话中通知或无障碍成功点按佐证
        if (!session.isCarrierCall && isAnswer) {
            if (a11yConfirmed || findActiveOngoingSbn(session) != null || isAudioInCall()) {
                return VerifyState.REACHED
            }
            return VerifyState.NOT_REACHED
        }

        return when (stillRinging) {
            false -> {
                // 原响铃通知消失或已变成通话中常驻通知。
                when {
                    !isAnswer -> VerifyState.REACHED
                    cs == TelephonyManager.CALL_STATE_OFFHOOK -> VerifyState.REACHED
                    // 没有 READ_PHONE_STATE 时，用公共 AudioManager 模式做旁证：
                    // 接听后系统会切到 MODE_IN_CALL；若仍为响铃/普通模式则不能算成功。
                    cs == -1 && isAudioInCall() -> VerifyState.REACHED
                    else -> VerifyState.NOT_REACHED
                }
            }
            true -> {
                if (!isAnswer && session.isCarrierCall && cs == TelephonyManager.CALL_STATE_IDLE) {
                    VerifyState.REACHED
                } else if (!isAnswer && !session.isCarrierCall && a11yConfirmed) {
                    VerifyState.REACHED
                } else {
                    VerifyState.NOT_REACHED
                }
            }
            null -> {
                // 无法查询通知存活
                if (cs == -1) {
                    if (isAnswer && isAudioInCall()) VerifyState.REACHED else VerifyState.UNVERIFIABLE
                } else {
                    VerifyState.NOT_REACHED
                }
            }
        }
    }

    private fun isAudioInCall(): Boolean {
        return try {
            val audio = appContext.getSystemService(android.media.AudioManager::class.java) ?: return false
            audio.mode == android.media.AudioManager.MODE_IN_CALL ||
                audio.mode == android.media.AudioManager.MODE_IN_COMMUNICATION
        } catch (_: Throwable) {
            false
        }
    }

    private fun stUnverifiableButDispatched(isAnswer: Boolean, session: CapsuleSession): Boolean {
        // 若系统状态与通知监听均不可读，只有在通知监听完全断开时才按“已发送指令”收尾，避免误判
        return notificationListenerConnected.not()
    }

    private fun isSessionInCallNow(session: CapsuleSession): Boolean {
        return stack.activeSessions().any {
            it.isSecondaryInCall && !it.collapsedBySwipe &&
                (it.sessionId == session.sessionId ||
                    (session.notificationKey != null && it.notificationKey == session.notificationKey))
        }
    }

    private fun finishVerifiedAction(session: CapsuleSession, isAnswer: Boolean, message: String) {
        pendingActionSessionId = null
        // 无论接听还是挂断，外滑静音过的铃声都应在响铃结束后恢复；接听时同样要恢复。
        actionExecutor.restoreMutedRingIfNeeded()
        if (isAnswer && !isSessionInCallNow(session) && !session.isSecondaryInCall) {
            val ongoingSbn = findActiveOngoingSbn(session)
            transitionSessionToInCall(session, ongoingSbn = ongoingSbn, reason = message)
            return
        }
        stack.removeById(session.sessionId)
        OverlayEventBus.post(message)
        advanceOrDismissAfterSessionEnd(null)
    }

    private fun transitionSessionToInCall(
        source: CapsuleSession,
        ongoingSbn: StatusBarNotification?,
        reason: String
    ) {
        pendingActionJob?.cancel()
        pendingActionJob = null
        pendingActionSessionId = null

        source.notificationKey?.let { key ->
            reverifyTasks.remove(key)?.let { mainHandler.removeCallbacks(it) }
            notificationRemovalTasks.remove(key)?.let { mainHandler.removeCallbacks(it) }
        }
        ongoingSbn?.key?.let { key ->
            reverifyTasks.remove(key)?.let { mainHandler.removeCallbacks(it) }
            notificationRemovalTasks.remove(key)?.let { mainHandler.removeCallbacks(it) }
        }

        stopRingOverlayWatchdog()

        // 幂等合并：优先复用栈内已有的同通知/同包通话中会话身份，保持 sessionId 不变，
        // 避免 CapsuleView 误判为新会话触发重排/免疫期重置/流光闪烁。
        val existingInCall = stack.findInCallByKeyOrPackage(
            ongoingSbn?.key ?: source.notificationKey,
            ongoingSbn?.packageName?.takeIf { it.isNotBlank() } ?: source.packageName,
            source.isCarrierCall || parser.isCarrierPackage(source.packageName)
        )
        val stableSessionId = existingInCall?.sessionId ?: source.sessionId

        // 清理同 key 的响铃记录与可能被 Telecom 换 key 前的残留响铃副本
        source.notificationKey?.let { stack.removeByNotificationKey(it) }
        stack.removeById(source.sessionId)
        if (existingInCall != null) stack.removeById(existingInCall.sessionId)

        val resolvedSbn = ongoingSbn ?: if (!source.isSimulated) findActiveOngoingSbn(source) else null
        val resolvedNotif = resolvedSbn?.notification
        val ongoingHangUp = resolvedNotif?.let { n ->
            parser.resolveHangUpIntent(n, resolvedSbn.packageName)
                ?: parser.resolveDeclineIntent(n, resolvedSbn.packageName)
        }
        val (speakerPi, speakerIsOn) = resolvedNotif?.let { parser.resolveSpeakerIntent(it) } ?: Pair(null, null)
        val (mutePi, muteIsOn) = resolvedNotif?.let { parser.resolveMuteIntent(it) } ?: Pair(null, null)

        val activeSide = if (overlayController.isShowing()) overlayController.currentSide() else source.side
        val inCallSession = source.copy(
            sessionId = stableSessionId,
            notificationKey = resolvedSbn?.key ?: existingInCall?.notificationKey,
            packageName = resolvedSbn?.packageName?.takeIf { it.isNotBlank() } ?: source.packageName,
            subtitle = if (!source.isSimulated && audioRouteHelper.hasBluetoothCallDevice()) "蓝牙通话中" else "通话中",
            isSecondaryInCall = true,
            side = activeSide,
            acceptActionIntent = null,
            declineActionIntent = ongoingHangUp ?: existingInCall?.declineActionIntent ?: source.declineActionIntent,
            collapsedBySwipe = false,
            speakerActionIntent = speakerPi ?: existingInCall?.speakerActionIntent,
            muteActionIntent = mutePi ?: existingInCall?.muteActionIntent,
            speakerActionIsOn = speakerIsOn ?: existingInCall?.speakerActionIsOn,
            muteActionIsOn = muteIsOn ?: existingInCall?.muteActionIsOn
        )
        stack.upsert(inCallSession, preserveCollapsed = false)

        // 首次进入三键态时读取系统免提/静音状态；已在三键态时不重复覆盖用户刚切换的状态
        if (existingInCall == null || !source.isSecondaryInCall) {
            secondaryTogglePreviewState = if (source.isSimulated) false else (speakerIsOn ?: audioRouteHelper.isSpeakerOn())
            secondaryMutePreviewState = if (source.isSimulated) false else (muteIsOn ?: audioRouteHelper.isMicrophoneMuted())
        } else {
            if (speakerIsOn != null) secondaryTogglePreviewState = speakerIsOn
            if (muteIsOn != null) secondaryMutePreviewState = muteIsOn
        }
        if (overlayController.isShowing()) {
            overlayController.updateSessionContent(inCallSession)
        } else {
            overlayController.showSession(inCallSession, prefs.hotYRatio(activeSide), "通话中控制")
        }
        overlayController.setInCallToggleStates(secondaryTogglePreviewState, secondaryMutePreviewState)
        if (answerWithSpeakerPending) {
            answerWithSpeakerPending = false
            // 三键纵排「免提」接听：接通瞬间若扬声器尚未开启，立即补开一次
            if (!secondaryTogglePreviewState) {
                handleSecondaryPrimaryToggle(inCallSession)
            }
        }
        if (!source.isSimulated) {
            startProximityIfNeeded()
        }
        OverlayEventBus.post(reason)
    }

    private fun buildFailureDiagnostic(
        session: CapsuleSession,
        isAnswer: Boolean,
        triedChannels: List<String>
    ): String {
        val hasPhonePerm = ContextCompat.checkSelfPermission(appContext, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        val shizukuReady = ShizukuManager.isReady()
        return buildString {
            append("已尝试全部可用通道均未确认生效。")
            if (triedChannels.isNotEmpty()) {
                append("通道：${triedChannels.joinToString("；")}。")
            }
            if (isAnswer && session.acceptActionIntent == null) {
                append("该通知未提供「接听」按钮动作；")
            }
            if (!isAnswer && session.declineActionIntent == null) {
                append("该通知未提供「拒接/挂断」按钮动作；")
            }
            if (!hasPhonePerm) append("原因：未授予「接听电话/电话」权限；")
            if (!shizukuReady) append("建议：授予电话权限或连接 Shizuku 后点「一键静默授权」以启用 Shell 兜底挂断/接听；")
            append("顶部系统原生来电横幅未受影响，可下拉手动${if (isAnswer) "接听" else "挂断"}。")
        }
    }

    /**
     * 电话接听/拒接连路自检（实验页展示）。
     * 只读取权限、监听状态、当前来电通知的动作按钮与可用通道，不修改任何通话或系统设置。
     */
    fun phoneActionDiagnostics(): String {
        if (!initialized) return "运行时尚未初始化，请重新打开应用后再试。"
        val readGranted = ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED
        val answerGranted = ContextCompat.checkSelfPermission(appContext, Manifest.permission.ANSWER_PHONE_CALLS) ==
            PackageManager.PERMISSION_GRANTED
        val callGranted = ContextCompat.checkSelfPermission(appContext, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        val cs = readCallStateSafe()
        val stateLabel = when (cs) {
            TelephonyManager.CALL_STATE_IDLE -> "空闲"
            TelephonyManager.CALL_STATE_RINGING -> "响铃中"
            TelephonyManager.CALL_STATE_OFFHOOK -> "通话中"
            else -> "未知（未授权或无服务）"
        }
        val nlsGranted = PermissionHealthChecker.isNotificationListenerEnabled(appContext)
        var ringingCount = 0
        var withAccept = 0
        var withDecline = 0
        try {
            val service = IncomingNotificationListenerHolder.activeInstance
            val active = service?.activeNotifications
            if (active != null) {
                for (sbn in active) {
                    if (!parser.isIncomingRingingNotification(sbn)) continue
                    ringingCount++
                    val parsed = parser.parseIncomingSession(sbn, prefs.defaultSide) ?: continue
                    if (parsed.acceptActionIntent != null) withAccept++
                    if (parsed.declineActionIntent != null) withDecline++
                }
            }
        } catch (_: Throwable) {
        }
        val telecomAvailable = try {
            appContext.getSystemService(android.telecom.TelecomManager::class.java) != null
        } catch (_: Throwable) {
            false
        }
        val shizukuReady = ShizukuManager.isReady()
        return buildString {
            appendLine("接听 / 拒接通道自检")
            appendLine("────────────────")
            appendLine("READ_PHONE_STATE：${if (readGranted) "已授权" else "未授权（无法读通话状态）"}")
            appendLine("ANSWER_PHONE_CALLS：${if (answerGranted) "已授权" else "未授权（Telecom 接听/挂断不可用）"}")
            appendLine("CALL_PHONE：${if (callGranted) "已授权" else "未授权"}")
            appendLine("当前通话状态：$stateLabel")
            appendLine("TelecomManager：${if (telecomAvailable) "可用" else "不可用"}")
            appendLine("通知监听：系统${if (nlsGranted) "已授权" else "未授权"} · 服务${if (notificationListenerConnected) "已连接" else "未连接"}")
            appendLine("当前响铃通知：$ringingCount 条（接听按钮 $withAccept · 拒接按钮 $withDecline）")
            appendLine("Shizuku 兜底：${if (shizukuReady) "已连接" else "未连接/不可用"}")
            appendLine()
            appendLine("真实来电执行顺序")
            appendLine("接听：通知「接听」→ TelecomManager.acceptRingingCall() → Shizuku")
            appendLine("拒接：TelecomManager.endCall() → 通知「拒接」→ Shizuku")
            appendLine("执行后以通话状态 / 原通知变化 / 音频模式核验，失败会保留侧边面板并提示原因。")
            appendLine()
            appendLine("提示")
            appendLine("· 没有正在响铃的真实来电时，无法模拟真正接通；")
            appendLine("  可在「实验」页发送测试来电横幅，验证侧边胶囊的按钮链路。")
            appendLine("· 微信等 VoIP 应用若通知里没有接听/拒接按钮，")
            appendLine("  只能打开应用手动操作，这是应用自身限制。")
        }
    }

    /** 测试通知原生按钮被点击回调（横幅撤销后由 NLS onNotificationRemoved 驱动同步销毁） */
    fun onTestBannerNativeAction(isAnswer: Boolean) {
        mainHandler.post {
            OverlayEventBus.post("测试横幅「${if (isAnswer) "接听" else "挂断"}」动作已执行（通知原生 Action），横幅已撤销并触发侧边同步销毁")
        }
    }

    private fun handleSecondaryPrimaryToggle(session: CapsuleSession) {
        if (session.isSimulated) {
            secondaryTogglePreviewState = !secondaryTogglePreviewState
            refreshSecondaryButtonVisual()
            HapticUtil.touchTick(appContext)
            OverlayEventBus.post(
                "通话中预览：免提已${if (secondaryTogglePreviewState) "开启" else "关闭"}（真实通话将真实切换扬声器）"
            )
            return
        }

        val enriched = enrichInCallActionIntents(session)
        val currentlyOn = enriched.speakerActionIsOn ?: secondaryTogglePreviewState
        val target = !currentlyOn
        val ok = actionExecutor.executeSpeakerToggle(enriched, target)
        if (ok) {
            secondaryTogglePreviewState = target
            refreshSecondaryButtonVisual()
        }
        OverlayEventBus.post(if (ok) "扬声器已${if (target) "开启（免提）" else "关闭（听筒）"}" else "扬声器切换失败")
    }

    private fun refreshSecondaryButtonVisual() {
        overlayController.setInCallToggleStates(secondaryTogglePreviewState, secondaryMutePreviewState)
    }

    override fun onOutsideSwipeSilence(session: CapsuleSession) {
        val msg = actionExecutor.executeOutsideSwipeSilence(session)
        if (!session.isSimulated) {
            stack.markCollapsedBySwipe(session.sessionId)
        } else {
            stack.removeById(session.sessionId)
        }
        overlayController.dismissAnimated(msg) {
            stopImuSamplerIfNoDemand()
            val stillRinging = stack.activeSessions().any { it.collapsedBySwipe && !it.isSecondaryInCall }
            if (stillRinging) {
                overlayController.showEdgeHandle(session.side)
            }
            checkIdleTeardown()
        }
    }

    override fun onEdgeHandleRestoreClicked() {
        val collapsed = stack.activeSessions().firstOrNull { it.collapsedBySwipe } ?: return
        stack.markExpanded(collapsed.sessionId)
        showRealSession(collapsed, isNewArrival = false)
    }

    override fun onDragYLearned(side: HandSide, ratio: Float) {
        prefs.learnYRatio(side, ratio)
        val learned = (prefs.hotYRatio(side) * 100f).roundToInt()
        OverlayEventBus.post("高度微调已自学习：${side.label()}偏好热区更新为 $learned%（0.15 权重）")
    }

    override fun onPressLockChanged(locked: Boolean) {
        pressLocked = locked
    }

    override fun isBluetoothMicMutePreferred(): Boolean {
        return prefs.bluetoothMicMuteMode && audioRouteHelper.hasBluetoothCallDevice()
    }

    fun shouldUseBluetoothMicMute(): Boolean = prefs.bluetoothMicMuteMode

    private fun advanceOrDismissAfterSessionEnd(message: String?) {
        overlayController.hideEdgeHandle()
        val displayed = overlayController.currentDisplayedSession()
        val displayedInCallAlive = displayed != null && displayed.isSecondaryInCall &&
            stack.activeSessions().any { it.sessionId == displayed.sessionId }
        if (displayedInCallAlive) {
            if (message != null) OverlayEventBus.post(message)
            return
        }
        val activeInCall = stack.activeInCallSessions().firstOrNull { !it.isSimulated }
        if (activeInCall != null && readCallStateSafe() != TelephonyManager.CALL_STATE_IDLE) {
            if (overlayController.isShowing() &&
                overlayController.currentDisplayedSession()?.sessionId == activeInCall.sessionId
            ) {
                overlayController.updateSessionContent(activeInCall)
                if (message != null) OverlayEventBus.post(message)
            } else {
                showRealSession(activeInCall, isNewArrival = false)
            }
            return
        }
        val next = stack.nextDisplaySession()
        if (next != null) {
            showRealSession(next, isNewArrival = false)
        } else {
            closeOverlayAndStopSensors(message)
        }
    }

    private fun closeOverlayAndStopSensors(message: String?) {
        answerWithSpeakerPending = false
        actionExecutor.restoreMutedRingIfNeeded()
        stopRingOverlayWatchdog()
        overlayController.hideEdgeHandle()
        overlayController.dismissAnimated(message) {
            checkIdleTeardown(forceStopIfNoDemand = true)
        }
    }

    // ==================== 电话状态与贴耳拿离 ====================

    private fun handlePhoneStateChanged(state: Int, phoneNumber: String? = null) {
        phoneState = state
        when (state) {
            TelephonyManager.CALL_STATE_IDLE -> {
                offhookVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
                offhookVerifyRunnable = null
                actionExecutor.restoreMutedRingIfNeeded()
                val activeNotifs = runCatching {
                    IncomingNotificationListenerHolder.activeInstance?.activeNotifications?.toList()
                }.getOrNull()
                synchronized(ongoingCallNotifMap) {
                    if (activeNotifs != null) {
                        val activeByKey = activeNotifs.associateBy { it.key }
                        val it = ongoingCallNotifMap.entries.iterator()
                        while (it.hasNext()) {
                            val sbn = activeByKey[it.next().key]
                            if (sbn == null || parser.isCarrierPackage(sbn.packageName)) {
                                it.remove()
                            }
                        }
                    } else {
                        ongoingCallNotifMap.clear()
                    }
                }
                val provisionalRemoved = stack.removeById(PROVISIONAL_CARRIER_SESSION_ID)
                if (provisionalRemoved != null && overlayController.displayedSessionId() == provisionalRemoved.sessionId) {
                    advanceOrDismissAfterSessionEnd("来电已结束，侧边面板已同步销毁")
                }
                stack.activeSessions().filter { !it.isSimulated && !it.isSecondaryInCall }.forEach { sess ->
                    sess.notificationKey?.let { scheduleReverify(it, 300L, "idle") }
                }
                // 三键会话延迟 1200ms 复核：鸿蒙/多卡在接听切换期偶发瞬时 IDLE 或初始 IDLE 回调，立即删会导致三键被拆掉又重建
                idleConfirmRunnable?.let { mainHandler.removeCallbacks(it) }
                val idleTask = Runnable {
                    idleConfirmRunnable = null
                    if (phoneState != TelephonyManager.CALL_STATE_IDLE) return@Runnable
                    val keys = stack.activeInCallSessions().filter { !it.isSimulated }
                        .mapNotNull { it.notificationKey }.distinct()
                    for (k in keys) reverifyNow(k, "idle_confirmed")
                    stopProximityIfIdle()
                }
                idleConfirmRunnable = idleTask
                mainHandler.postDelayed(idleTask, 1200L)
                stopProximityIfIdle()
            }

            TelephonyManager.CALL_STATE_OFFHOOK -> {
                idleConfirmRunnable?.let { mainHandler.removeCallbacks(it) }
                idleConfirmRunnable = null
                offhookVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
                offhookVerifyRunnable = null
                actionExecutor.restoreMutedRingIfNeeded()
                val activeNotifs = runCatching {
                    IncomingNotificationListenerHolder.activeInstance?.activeNotifications?.toList()
                }.getOrNull().orEmpty()
                val ringingCarriers = stack.activeSessions().filter {
                    !it.isSimulated && it.isCarrierCall && !it.isSecondaryInCall
                }
                for (sess in ringingCarriers) {
                    val ongoingSbn = activeNotifs.firstOrNull {
                        (sess.notificationKey != null && it.key == sess.notificationKey && parser.isInCallLike(it)) ||
                            (parser.isCarrierPackage(it.packageName) && parser.isInCallLike(it))
                    }
                    // 接听后立即从接听键切换为免提/静音/挂断三键，避免残留接听按钮
                    transitionSessionToInCall(sess, ongoingSbn = ongoingSbn, reason = "已接通通话，切换为免提/静音/挂断控制")
                }
                startProximityIfNeeded()
            }

            TelephonyManager.CALL_STATE_RINGING -> {
                idleConfirmRunnable?.let { mainHandler.removeCallbacks(it) }
                idleConfirmRunnable = null
                offhookVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
                offhookVerifyRunnable = null
                startProximityIfNeeded()
                onCarrierIncomingHint(phoneNumber)
                startRingOverlayWatchdog()
                val next = stack.nextDisplaySession()
                if (next != null && !overlayController.isShowing()) {
                    showRealSession(next, isNewArrival = false)
                }
            }
        }
    }

    private fun isInActiveCall(): Boolean {
        val now = System.currentTimeMillis()
        synchronized(ongoingCallNotifMap) {
            val it = ongoingCallNotifMap.entries.iterator()
            while (it.hasNext()) if (now - it.next().value > 2 * 3600_000L) it.remove()
        }
        if (phoneState == TelephonyManager.CALL_STATE_OFFHOOK) return true
        if (phoneState == TelephonyManager.CALL_STATE_RINGING) return false
        return synchronized(ongoingCallNotifMap) { ongoingCallNotifMap.isNotEmpty() }
    }

    private fun startProximityIfNeeded() {
        val mon = proximityMonitorHolder[0] ?: ProximitySensorMonitor(appContext, object : ProximitySensorMonitor.Callback {
            override fun onNearChanged(isNear: Boolean, screenInteractive: Boolean) = Unit

            override fun onNearToFar(screenInteractive: Boolean) {
                mainHandler.post { onProximityNearToFar(screenInteractive) }
            }
        }).also { proximityMonitorHolder[0] = it }

        if (phoneState == TelephonyManager.CALL_STATE_RINGING || isInActiveCall()) {
            mon.start()
        }
    }

    private fun stopProximityIfIdle() {
        if (phoneState == TelephonyManager.CALL_STATE_IDLE && !isInActiveCall()) {
            proximityMonitorHolder[0]?.stop()
        }
    }

    private fun onProximityNearToFar(screenInteractive: Boolean) {
        imuSampler?.openDynamicWindow(1200L)
        val showingRinging = overlayController.isShowing() &&
            overlayController.currentDisplayedSession()?.isSecondaryInCall == false
        if (isInActiveCall() && screenInteractive && !showingRinging) {
            ensureForegroundKeepAliveService()
            // 先启动 IMU 采样再评估初始侧，避免冷启动时 sampler 为 null
            startImuAndFusionLoop()
            val side = initialSensorSuggestedSide()
            val ongoingKeys = synchronized(ongoingCallNotifMap) {
                ongoingCallNotifMap.entries.sortedByDescending { it.value }.map { it.key }
            }
            val activeNotifs = runCatching {
                IncomingNotificationListenerHolder.activeInstance?.activeNotifications?.toList()
            }.getOrNull().orEmpty()
            val ongoingSbn = ongoingKeys.firstNotNullOfOrNull { k ->
                activeNotifs.firstOrNull { it.key == k }
            } ?: activeNotifs.firstOrNull { parser.isInCallLike(it) }
            val ongoingNotif = ongoingSbn?.notification
            val ongoingDeclinePi = ongoingNotif?.let { n ->
                parser.resolveDeclineIntent(n, ongoingSbn.packageName)
            }
            val (speakerPi, speakerIsOn) = ongoingNotif?.let { parser.resolveSpeakerIntent(it) } ?: Pair(null, null)
            val (mutePi, muteIsOn) = ongoingNotif?.let { parser.resolveMuteIntent(it) } ?: Pair(null, null)
            val isCarrier = phoneState == TelephonyManager.CALL_STATE_OFFHOOK ||
                (ongoingSbn != null && parser.isCarrierPackage(ongoingSbn.packageName))
            val s = CapsuleSession(
                sessionId = "incall_secondary_${System.currentTimeMillis()}",
                notificationKey = ongoingSbn?.key,
                packageName = ongoingSbn?.packageName.orEmpty(),
                sourceLabel = ongoingSbn?.let { parser.friendlySourceLabel(it.packageName) } ?: "通话",
                title = lastKnownCallerTitle.ifBlank { "通话中" },
                subtitle = if (audioRouteHelper.hasBluetoothCallDevice()) "蓝牙通话中" else "通话中",
                isSecondaryInCall = true,
                isSimulated = false,
                side = side,
                declineActionIntent = ongoingDeclinePi,
                isCarrierCall = isCarrier,
                speakerActionIntent = speakerPi,
                muteActionIntent = mutePi,
                speakerActionIsOn = speakerIsOn,
                muteActionIsOn = muteIsOn
            )
            stack.upsert(s)
            fusionEngine.updateTuning(currentImuTuning())
            fusionEngine.beginNewSession(side, 0f, android.os.SystemClock.elapsedRealtime())
            overlayController.showSession(s, prefs.hotYRatio(side), "二次面板热区")
            secondaryTogglePreviewState = speakerIsOn ?: audioRouteHelper.isSpeakerOn()
            secondaryMutePreviewState = muteIsOn ?: audioRouteHelper.isMicrophoneMuted()
            overlayController.setInCallToggleStates(secondaryTogglePreviewState, secondaryMutePreviewState)
            OverlayEventBus.post("贴耳后拿离且屏幕点亮：已拉起通话中二次面板")
        }
    }

    // ==================== 手动控制与 UI 刷新 ====================

    fun manualSwitchHand() {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (overlayController.isShowing()) {
            val next = overlayController.currentSide().opposite()
            requestSwitchToSide(next, manual = true)
        } else {
            // 手动切边只切边、不写模板（v9）：用户点切边不等于当前持机手就是目标手，
            // 移动途中点击还会把过渡姿势写成高可信模板，是模板越用越不准的主因之一。
            // 教 App 认手请走校准向导或握姿速记（有平稳校验）。
            val next = fusionEngine.committedSide().opposite()
            prefs.defaultSide = next
            fusionEngine.syncLockedSide(next, nowMs)
            manualOverrideUntilMs = nowMs + 2000L
            forceTelemetryRefresh = true
            OverlayEventBus.post("已切至${next.label()}（2秒内保持不自动跳回；想教它认手请用校准/速记）")
        }
    }

    fun manualDismissOverlay(reason: String) {
        pendingActionJob?.cancel()
        pendingActionSessionId = null
        for (s in stack.activeSessions()) {
            if (s.isSimulated) {
                stack.removeById(s.sessionId)
            } else {
                // 真实来电手动收起时标记为 collapsedBySwipe，避免 IMU 融合循环继续空转耗电
                stack.markCollapsedBySwipe(s.sessionId)
            }
        }
        if (overlayController.isShowing()) {
            overlayController.dismissAnimated(reason) { checkIdleTeardown(true) }
        } else {
            overlayController.hideEdgeHandle()
            OverlayEventBus.post(reason)
        }
        refreshEdgeHandleVisibilityIfNeeded()
        checkIdleTeardown(true)
    }

    private fun refreshEdgeHandleVisibilityIfNeeded() {
        val stillRinging = stack.activeSessions().any { it.collapsedBySwipe && !it.isSecondaryInCall }
        if (!stillRinging) overlayController.hideEdgeHandle()
    }

    fun refreshOverlayVisuals() {
        overlayController.refreshVisualOptions()
    }

    fun refreshAllRuntimeSettings() {
        if (::prefs.isInitialized) {
            com.gripsense.caller.engine.HandModelModeRegistry.mode =
                com.gripsense.caller.engine.HandModelMode.fromName(prefs.handModelModeName)
        }
        overlayController.refreshVisualOptions()
        fusionEngine.updateTuning(currentImuTuning())
        syncTelemetryWindowVisibility()
        if (initialized) {
            if (hasActiveSensorDemand()) {
                startImuAndFusionLoop()
            } else {
                checkIdleTeardown(forceStopIfNoDemand = true)
            }
        }
    }

    fun saveCalibratedPostureAnchors(leftRollRad: Float, rightRollRad: Float) {
        saveCalibratedPostureSamples(listOf(leftRollRad to 0f), listOf(rightRollRad to 0f))
    }

    fun saveCalibratedPostureSamples(
        leftSamples: List<Pair<Float, Float>>,
        rightSamples: List<Pair<Float, Float>>
    ) {
        mainHandler.post {
            for ((r, p) in leftSamples) postureModel.learnExplicit(HandSide.LEFT, r, p)
            for ((r, p) in rightSamples) postureModel.learnExplicit(HandSide.RIGHT, r, p)
            prefs.savePosturePrototypes(postureModel.toSnapshot())
        }
    }

    /** 校准向导保存时：整体替换左右手模板（避免旧坏模板残留），写入内存与磁盘，并立即强制刷新首页显示。 */
    fun replaceCalibratedHandSamples(
        leftSamples: List<Pair<Float, Float>>,
        rightSamples: List<Pair<Float, Float>>,
        gravityMid: Triple<Float, Float, Boolean>? = null
    ) {
        mainHandler.post {
            // 只替换本次非空的一侧，避免用户只重录左手时把已有右手模板清空
            if (leftSamples.isNotEmpty()) postureModel.replaceSamplesForHand(HandSide.LEFT, leftSamples)
            if (rightSamples.isNotEmpty()) postureModel.replaceSamplesForHand(HandSide.RIGHT, rightSamples)
            prefs.savePosturePrototypes(postureModel.toSnapshot())
            if (gravityMid != null && gravityMid.third) {
                prefs.saveGravityMidpoint(gravityMid.first, gravityMid.second)
            } else {
                prefs.clearGravityMidpoint()
            }
            fusionEngine.updateTuning(currentImuTuning())
            val nowMs = android.os.SystemClock.elapsedRealtime()
            fusionEngine.updateTuning(currentImuTuning())
            // 若当前已有左手握姿模板吻合，立即同步锁定显示侧，保证用户返回首页立刻看到新模型效果
            val est = imuSampler?.currentEstimate()
            if (est != null && est.sensorAgeMs <= 600L) {
                val (pDir, pConf) = postureModel.estimate(est.rollRad, est.pitchRad, est.gyroMag)
                if (pConf >= 0.22f && abs(pDir) >= 0.25f) {
                    fusionEngine.syncLockedSide(if (pDir < 0f) HandSide.LEFT else HandSide.RIGHT, nowMs)
                }
            }
            forceTelemetryRefresh = true
        }
    }

    fun refreshCalibrationTuning() {
        fusionEngine.updateTuning(currentImuTuning())
        OverlayEventBus.post("个人校准参数已生效（重力极性 ${if (prefs.gravityPolaritySign > 0) "+1" else "-1"}，IMU 极性 ${if (prefs.imuPolaritySign > 0) "+1" else "-1"}）")
    }

    /** 从配置文件恢复存档后调用，将校准模板、重力中点、模型与全部外观/传感参数立即热加载到内存。 */
    fun reloadFromBackup() {
        if (!initialized) return
        val restoredMode = com.gripsense.caller.engine.HandModelMode.fromName(prefs.handModelModeName)
        com.gripsense.caller.engine.HandModelModeRegistry.mode = restoredMode
        ShizukuManager.applyHandModelMode(restoredMode)
        postureModel.restore(prefs.loadPosturePrototypes())
        fusionEngine.updateTuning(currentImuTuning())
        refreshAllRuntimeSettings()
        refreshPrivacySettingNow()
        syncTelemetryWindowVisibility()
    }

    fun isOverlayShowingForUi(): Boolean = overlayController.isShowing()

    fun isCrossWindowBlurEnabledNow(): Boolean = overlayController.isCrossWindowBlurEnabledNow()

    fun refreshPrivacySettingNow() {
        overlayController.redactForDisplay = shouldRedactNow()
    }

    fun setTelemetryEnabled(enabled: Boolean) {
        prefs.telemetryEnabled = enabled
        syncTelemetryWindowVisibility()
    }

    private fun syncTelemetryWindowVisibility() {
        if (prefs.telemetryEnabled) {
            if (!telemetryController.isShowing()) {
                telemetryController.show("S=0.00 STANDBY · 遥测已开启")
            }
        } else {
            telemetryController.hide()
        }
    }

    // ==================== 按需 IMU 与 40Hz 融合循环 ====================

    private fun startImuAndFusionLoop() {
        val sampler = imuSampler ?: ImuOnDemandSampler(appContext, prefs, object : ImuOnDemandSampler.Callback {
            override fun onWristFlipImpulse() {
                mainHandler.post {
                    ShizukuManager.resetTouchMemory(0.25f)
                    localUiTouchExtractor.resetMemory(0.25f, android.os.SystemClock.elapsedRealtime())
                    fusionEngine.onWristFlipReset()
                }
            }

            override fun onPickUpAnchor(reason: String) {
                Log.d(App.TAG, "PickUp anchor: $reason")
            }
        }).also { imuSampler = it }

        sampler.start()
        startProximityIfNeeded()
        startFusionLoop()
    }

    private fun stopImuSamplerNow() {
        imuSampler?.stop()
        imuSampler = null
        fusionJob?.cancel()
        fusionJob = null
        if (!isInActiveCall() && phoneState == TelephonyManager.CALL_STATE_IDLE) {
            proximityMonitorHolder[0]?.stop()
        }
        // 保持 CallOverlayService 轻量级前台服务常驻，仅停止 IMU/距离传感器，防止后台来电时系统静默拦截 SensorManager 事件
        OverlayEventBus.postGripState(
            LiveGripUiState(
                side = prefs.defaultSide,
                gripYRatio = prefs.hotYRatio(prefs.defaultSide),
                gripZoneLabel = YAxisEstimator.gripZoneLabel(prefs.hotYRatio(prefs.defaultSide)),
                gripSourceTag = "待机",
                tierLabel = "待机",
                active = false
            )
        )
        if (!prefs.telemetryEnabled) {
            OverlayEventBus.postTelemetry("STANDBY · IMU 已注销（待机零唤醒）")
        } else {
            telemetryController.update("STANDBY · IMU OFF")
        }
    }

    private fun stopImuSamplerIfNoDemand() {
        checkIdleTeardown(forceStopIfNoDemand = true)
    }

    private fun hasImmediateSensorDemand(nowMs: Long = android.os.SystemClock.elapsedRealtime()): Boolean {
        return overlayController.isShowing() ||
            nowMs < manualLearnUntilMs ||
            stack.activeSessions().any { !it.collapsedBySwipe }
    }

    private fun hasActiveSensorDemand(nowMs: Long = android.os.SystemClock.elapsedRealtime()): Boolean {
        if (hasImmediateSensorDemand(nowMs)) return true
        if (!isScreenInteractive()) return false
        return labStreaming || foregroundPreviewActive || prefs.alwaysOnSensorEnabled
    }

    private fun checkIdleTeardown(forceStopIfNoDemand: Boolean = false) {
        if (!hasActiveSensorDemand()) {
            stopImuSamplerNow()
        }
        stopProximityIfIdle()
    }

    private fun startFusionLoop() {
        if (fusionJob != null && fusionJob!!.isActive) return
        fusionEngine.updateTuning(currentImuTuning())
        fusionJob = scope.launch {
            var lastTickMs = android.os.SystemClock.elapsedRealtime()
            var lastTelemetryMs = 0L
            var lastGripFollowMs = 0L
            var healthQueryInFlight = false
            var kbQueryInFlight = false

            while (isActive) {
                val nowMs = android.os.SystemClock.elapsedRealtime()
                val dtMs = (nowMs - lastTickMs).coerceIn(1L, 500L)
                lastTickMs = nowMs

                val screenOn = isScreenInteractive()

                // 异步健康检查（1.5s 一次，IPC 全在 IO 线程，主线程零阻塞）
                if (nowMs - lastTouchHealthCheckMs >= 1500L && !healthQueryInFlight) {
                    lastTouchHealthCheckMs = nowMs
                    if (ShizukuManager.isReady()) {
                        healthQueryInFlight = true
                        mainHandler.postDelayed({ healthQueryInFlight = false }, 1200L)
                        ShizukuManager.asyncQueryTouchMonitorHealth { running, _ ->
                            touchStreamRunningCache = running && isScreenInteractive()
                            if (!running && isScreenInteractive()) {
                                ShizukuManager.notifyScreenInteractive(true)
                            }
                            healthQueryInFlight = false
                        }
                    } else {
                        touchStreamRunningCache = false
                    }
                }

                // 异步软键盘状态（350ms 一次，变化时异步下发给触控提取器）
                if (nowMs - keyboardCacheRefreshMs >= 350L && !kbQueryInFlight) {
                    keyboardCacheRefreshMs = nowMs
                    if (ShizukuManager.isReady() && screenOn) {
                        kbQueryInFlight = true
                        mainHandler.postDelayed({ kbQueryInFlight = false }, 1000L)
                        ShizukuManager.asyncQueryKeyboardVisible { kb ->
                            keyboardVisibleCache = kb
                            keyboardCacheValueMs = android.os.SystemClock.elapsedRealtime()
                            if (kb != lastKeyboardSentState) {
                                lastKeyboardSentState = kb
                                ShizukuManager.setKeyboardVisibleToProbe(kb)
                            }
                            kbQueryInFlight = false
                        }
                    } else {
                        keyboardVisibleCache = false
                        if (lastKeyboardSentState) {
                            lastKeyboardSentState = false
                            ShizukuManager.setKeyboardVisibleToProbe(false)
                        }
                    }
                }

                val rawImuEst0 = imuSampler?.currentEstimate() ?: com.gripsense.caller.engine.ImuEstimate()
                // 传感器停滞/未启动时弃权（v9）：旧姿势不能继续参与门控与左右判定，
                // 否则来电中途换手时融合拿着几秒前的 roll 永远不切。此时只靠触控。
                val imuFresh = rawImuEst0.sensorAgeMs <= 600L
                if (!imuFresh && screenOn && nowMs - lastImuReregisterMs >= 3000L) {
                    lastImuReregisterMs = nowMs
                    imuSampler?.reRegisterIfNoEvents(1500L)
                }
                val rawImuEst = if (imuFresh) rawImuEst0 else rawImuEst0.copy(gyroMag = 0f, linMag = 0f, imuConf = 0f)
                val landscape = appContext.resources.configuration.orientation ==
                    android.content.res.Configuration.ORIENTATION_LANDSCAPE
                val gate = if (imuFresh) {
                    gateEvaluator.evaluate(
                        rawImuEst.gx, rawImuEst.gy, rawImuEst.gz, rawImuEst.gyroMag, landscape,
                        // 首页预览时本 App 在前台且无输入框，远程键盘探针误报不得冻结融合（v18）
                        ((freshCachedKeyboard(nowMs) && !foregroundPreviewActive) || effectiveLocalKeyboardVisible(nowMs)) && screenOn
                    )
                } else {
                    com.gripsense.caller.engine.GateSnapshot(
                        status = com.gripsense.caller.engine.GateStatus.NORMAL,
                        allowTouch = true, allowTouchSwitch = true,
                        allowImuSwitch = false, allowStaticGravity = false,
                        gravityWeightCap = 0f, pitchDeg = 45f, lyingOffsetRatio = 0f
                    )
                }

                // 原型在线自学习（双侧对称窗口 + 按真实间隔限频 600ms）：
                // 使用覆盖左右各自真实点击均值的对称窗口 highConfidenceHandLabel，不再把左手 0.437 的典型落点拒之门外
                val localFresh = screenOn && !localUiKeyboardVisible && lastLocalUiTouchMs > 0L && nowMs - lastLocalUiTouchMs <= 3000L
                val labelSnap = if (localFresh) localUiTouchExtractor.getFeatureData(nowMs) else latestTouchData
                val touchEvTime = labelSnap?.evidenceTimestampMs ?: 0L
                val touchAge = if (touchEvTime > 0L) (nowMs - touchEvTime).coerceAtLeast(0L) else Long.MAX_VALUE
                var label: HandSide? = null
                // 在线学习大幅收紧（v9，防模板污染）：触点位置不等于持机手。
                // 只在「手指正在屏上 + 深区触点 + 触控方向与标签一致 + 与当前已确认侧一致
                // + 机身平稳 + IMU 新鲜」时才强化当前侧模板，绝不凭一次跨屏点击教反手。
                if (screenOn && imuFresh && gate.status == com.gripsense.caller.engine.GateStatus.NORMAL &&
                    rawImuEst.gyroMag < 0.35f && rawImuEst.linMag < 0.6f &&
                    labelSnap != null && !labelSnap.keyboardFiltered && !labelSnap.multiFingerSuppressed &&
                    labelSnap.liveTouchActive && touchAge <= 300L &&
                    nowMs - lastOnlineLearnMs >= 600L
                ) {
                    if (labelSnap.lastTouchXNorm in 0f..1f) {
                        val candidate = com.gripsense.caller.engine.TouchCalibrationModel.highConfidenceHandLabel(labelSnap.lastTouchXNorm)
                        val dirAgrees = candidate != null &&
                            ((candidate.isLeft && labelSnap.directionScore <= -0.30f) ||
                                (!candidate.isLeft && labelSnap.directionScore >= 0.30f))
                        val palmAgrees = labelSnap.hasPalmContact.not() ||
                            (labelSnap.palmIsLeft == candidate?.isLeft)
                        if (candidate != null && dirAgrees && palmAgrees && candidate == fusionEngine.committedSide()) {
                            label = candidate
                        }
                    }
                }
                if (label != null && nowMs >= manualOverrideUntilMs) {
                    val realDtSec = if (lastOnlineLearnMs <= 0L) 0.6 else ((nowMs - lastOnlineLearnMs).coerceIn(300L, 5000L) / 1000.0)
                    lastOnlineLearnMs = nowMs
                    postureModel.learnOnline(label, rawImuEst.rollRad, rawImuEst.pitchRad, realDtSec)
                    if (nowMs - lastProtoSaveMs >= 2000L) {
                        lastProtoSaveMs = nowMs
                        prefs.savePosturePrototypes(postureModel.toSnapshot())
                    }
                }

                val (pDir, pConf) = if (imuFresh) {
                    postureModel.estimate(rawImuEst.rollRad, rawImuEst.pitchRad, rawImuEst.gyroMag)
                } else Pair(0f, 0f)
                val imuEst = rawImuEst.copy(postureDir = pDir, postureConf = pConf)

                val remoteTouchAvailable = ShizukuManager.isReady() && touchStreamRunningCache && screenOn
                val touchAvailable: Boolean
                val snapForFuse: TouchFeatureData?
                if (localFresh) {
                    touchAvailable = true
                    snapForFuse = localUiTouchExtractor.getFeatureData(nowMs)
                } else {
                    touchAvailable = remoteTouchAvailable
                    snapForFuse = if (remoteTouchAvailable) latestTouchData else null
                }

                val result = fusionEngine.fuse(
                    snapshot = snapForFuse,
                    imu = imuEst,
                    gate = gate,
                    touchStreamAvailable = touchAvailable,
                    nowElapsedMs = nowMs,
                    dtMs = dtMs,
                    pressLocked = pressLocked || overlayController.isPressLocked() || nowMs < manualOverrideUntilMs
                )

                val screenH = ScreenMetricsUtil.screenSize(appContext).y
                val palmOffsetPx = ScreenMetricsUtil.dp(appContext, prefs.palmYOffsetDp.toFloat())

                // 提议-提交闭环：
                // 1) 悬浮窗显示时：由窗口控制器做屏外绕行后提交；
                // 2) 悬浮窗未显示（首页可视化/实验台/待机）：也必须立即提交到施密特锁，否则 committedSide 永远卡在会话初始侧（默认 RIGHT）！
                if (screenOn && !pressLocked && !overlayController.isPressLocked()) {
                    val proposal = result.suggestedSwitch
                    if (overlayController.isShowing()) {
                        if (proposal != null) {
                            if (proposal != overlayController.currentSide()) {
                                requestSwitchToSide(proposal, manual = false)
                            } else {
                                fusionEngine.commitSwitch(proposal, nowMs)
                            }
                        } else if (nowMs - lastGripFollowMs >= 220L && snapForFuse != null && !snapForFuse.keyboardFiltered) {
                            val activeSideRef = overlayController.currentSide()
                            val sideGripFresh = if (activeSideRef.isLeft) {
                                snapForFuse.leftGripYNorm > 0f && (nowMs - snapForFuse.leftGripLastMs) <= 1200L
                            } else {
                                snapForFuse.rightGripYNorm > 0f && (nowMs - snapForFuse.rightGripLastMs) <= 1200L
                            }
                            val sameSideLive = snapForFuse.liveTouchActive && snapForFuse.lastTouchXNorm in 0f..1f &&
                                if (activeSideRef.isLeft) snapForFuse.lastTouchXNorm <= 0.45f else snapForFuse.lastTouchXNorm >= 0.55f
                            if (sideGripFresh || sameSideLive) {
                                lastGripFollowMs = nowMs
                                val yNow = YAxisEstimator.estimate(
                                    side = activeSideRef, snapshot = snapForFuse, nowElapsedMs = nowMs,
                                    leftHotRatio = prefs.hotYRatio(HandSide.LEFT), rightHotRatio = prefs.hotYRatio(HandSide.RIGHT),
                                    screenHeightPx = screenH, palmOffsetPx = palmOffsetPx, explicitTouchRatio = null,
                                    allowRecentTouchPriority = false, lyingOffsetRatio = gate.lyingOffsetRatio, pitchDeg = gate.pitchDeg
                                )
                                overlayController.smoothUpdateGripY(yNow.first, yNow.second)
                            }
                        }
                    } else if (proposal != null && proposal != fusionEngine.committedSide()) {
                        fusionEngine.commitSwitch(proposal, nowMs)
                    }
                    // 状态对账（v9）：动画被取消等原因导致胶囊停在旧侧、融合已提交新侧时，
                    // 旧版因不再产生 proposal 而永久分叉；现周期性补一次换边。
                    if (overlayController.isShowing() && proposal == null &&
                        fusionEngine.committedSide() != overlayController.currentSide() &&
                        nowMs - lastSwitchTriggerMs >= 900L && nowMs >= manualOverrideUntilMs
                    ) {
                        requestSwitchToSide(fusionEngine.committedSide(), manual = false)
                    }
                }

                val activeSideNow = if (overlayController.isShowing()) overlayController.currentSide() else fusionEngine.committedSide()
                val committedCount = fusionEngine.autoSwitchCount()
                val effectiveResult = result.copy(
                    committedSide = fusionEngine.committedSide(),
                    suggestedSwitch = null,
                    autoSwitchCount = committedCount
                )
                val liveGripYEst = YAxisEstimator.estimate(
                    side = activeSideNow,
                    snapshot = snapForFuse,
                    nowElapsedMs = nowMs,
                    leftHotRatio = prefs.hotYRatio(HandSide.LEFT),
                    rightHotRatio = prefs.hotYRatio(HandSide.RIGHT),
                    screenHeightPx = screenH,
                    palmOffsetPx = palmOffsetPx,
                    explicitTouchRatio = null,
                    allowRecentTouchPriority = false,
                    lyingOffsetRatio = gate.lyingOffsetRatio,
                    pitchDeg = gate.pitchDeg
                )

                if (forceTelemetryRefresh || nowMs - lastTelemetryMs >= 140L) {
                    forceTelemetryRefresh = false
                    lastTelemetryMs = nowMs
                    val text = formatTelemetryDetailed(effectiveResult, imuEst, snapForFuse, liveGripYEst)
                    OverlayEventBus.postTelemetry(text)
                    if (prefs.telemetryEnabled) telemetryController.update(text)
                    val hasGripTouch = snapForFuse != null && !snapForFuse.keyboardFiltered &&
                        (snapForFuse.liveTouchActive || snapForFuse.hasPalmContact ||
                            (activeSideNow.isLeft && snapForFuse.leftGripYNorm > 0f) ||
                            (!activeSideNow.isLeft && snapForFuse.rightGripYNorm > 0f))
                    val inManualHold = nowMs < manualOverrideUntilMs || pressLocked
                    val hasPostureEv = result.postureWeight >= 0.12f
                    val hasTouchEv = result.touchWeight >= 0.06f
                    val unlearnedFallback = !inManualHold && !hasPostureEv && !hasTouchEv
                    val cardTierLabel = when {
                        unlearnedFallback -> "未学习·兜底"
                        inManualHold && result.tier == com.gripsense.caller.engine.EvidenceTier.FROZEN -> "手动已锁定"
                        else -> result.tier.label
                    }
                    OverlayEventBus.postGripState(
                        LiveGripUiState(
                            side = activeSideNow,
                            scoreS = result.s,
                            gripYRatio = liveGripYEst.first,
                            gripZoneLabel = YAxisEstimator.gripZoneLabel(liveGripYEst.first),
                            gripSourceTag = if (unlearnedFallback) "点屏幕或速记教它识别" else liveGripYEst.second,
                            tierLabel = cardTierLabel,
                            rollDeg = Math.toDegrees(imuEst.rollFastRad.toDouble()).toFloat(),
                            pitchDeg = gate.pitchDeg,
                            handoffCount = committedCount,
                            hasActiveGripTouch = hasGripTouch,
                            active = true
                        )
                    )
                }

                if (!hasActiveSensorDemand(nowMs)) break
                val alwaysOnOnly = !hasImmediateSensorDemand(nowMs) &&
                    !labStreaming && !foregroundPreviewActive && prefs.alwaysOnSensorEnabled
                delay(if (alwaysOnOnly) 50L else 20L)
            }
            stopImuSamplerNow()
        }
    }

    private fun requestSwitchToSide(targetSide: HandSide, manual: Boolean) {
        if (!overlayController.isShowing()) return
        val curSession = overlayController.currentDisplayedSession() ?: return
        if (overlayController.isPressLocked() || pressLocked) return

        val nowMs = android.os.SystemClock.elapsedRealtime()
        val estImu = imuSampler?.currentEstimate() ?: com.gripsense.caller.engine.ImuEstimate()
        val palmOffsetPx = ScreenMetricsUtil.dp(appContext, prefs.palmYOffsetDp.toFloat())
        val landscape = appContext.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val gateNow = gateEvaluator.evaluate(
            estImu.gx, estImu.gy, estImu.gz, estImu.gyroMag, landscape,
            freshCachedKeyboard() || effectiveLocalKeyboardVisible(nowMs)
        )
        val (bestSnap, bestOk) = bestTouchSnapshot(nowMs)

        val yEst = YAxisEstimator.estimate(
            side = targetSide,
            snapshot = if (bestOk) bestSnap else null,
            nowElapsedMs = nowMs,
            leftHotRatio = prefs.hotYRatio(HandSide.LEFT),
            rightHotRatio = prefs.hotYRatio(HandSide.RIGHT),
            screenHeightPx = ScreenMetricsUtil.screenSize(appContext).y,
            palmOffsetPx = palmOffsetPx,
            explicitTouchRatio = null,
            allowRecentTouchPriority = false,
            lyingOffsetRatio = gateNow.lyingOffsetRatio,
            pitchDeg = gateNow.pitchDeg
        )
        val moved = curSession.copy(side = targetSide)
        // 事务化换边（v9）：悬浮窗接受后才提交融合/session 状态；
        // 旧版先 commit 再动画，被按压锁拒绝或动画取消后三方状态永久分叉且不再重试。
        val accepted = overlayController.switchToSide(targetSide, yEst.first, yEst.second, moved)
        if (!accepted) return
        lastSwitchTriggerMs = nowMs
        // 影子模式：只记录决策与纠正，不影响本次切换；数据脱敏、可清除
        shadowLog.record(System.currentTimeMillis(), targetSide, manual, if (manual) 1f else kotlin.math.abs(fusionEngine.smoothedS))
        prefs.shadowDecisionLogData = shadowLog.encode()
        stack.upsert(moved)
        if (manual) {
            fusionEngine.syncLockedSide(targetSide, nowMs)
            // 手动切边不写模板（理由见 manualSwitchHand），只给短保护期防立刻跳回
            manualOverrideUntilMs = nowMs + 2000L
            forceTelemetryRefresh = true
        } else if (targetSide != fusionEngine.committedSide()) {
            fusionEngine.commitSwitch(targetSide, nowMs)
        }
        OverlayEventBus.post(
            "${if (manual) "手动" else "智感换手"}切至${targetSide.label()} · 高度 ${(yEst.first * 100).roundToInt()}%（${yEst.second} · ${YAxisEstimator.gripZoneLabel(yEst.first)}）"
        )
    }

    private fun formatTelemetryDetailed(
        r: com.gripsense.caller.engine.FusionResult,
        imu: com.gripsense.caller.engine.ImuEstimate,
        snap: TouchFeatureData?,
        gripYEst: Pair<Float, String>
    ): String {
        val sStr = if (r.s >= 0f) "+%.2f".format(r.s) else "%.2f".format(r.s)

        val touchW = "触控:%.2f(w%.2f)".format(r.touchDir, r.touchWeight)
        val imuW = "IMU:%.2f(w%.2f)".format(r.imuDir, r.imuWeight)
        val rollDeg = Math.toDegrees(imu.rollFastRad.toDouble()).roundToInt()
        val yPct = (gripYEst.first * 100).roundToInt()
        val sideNow = if (overlayController.isShowing()) overlayController.currentSide().label() else r.committedSide.label()
        val inManualHold = android.os.SystemClock.elapsedRealtime() < manualOverrideUntilMs || r.pressLocked
        val hasPostureEv = r.postureWeight >= 0.12f
        val hasTouchEv = r.touchWeight >= 0.06f
        val handLabel = when {
            inManualHold -> if (r.committedSide.isLeft) "左手已锁定(手动/速记)" else "右手已锁定(手动/速记)"
            !hasPostureEv && !hasTouchEv -> "握姿待识别(暂靠${r.committedSide.label()}兜底)"
            hasPostureEv && r.postureWeight >= r.touchWeight -> if (r.committedSide.isLeft) "左手判定(传感器)" else "右手判定(传感器)"
            else -> if (r.committedSide.isLeft) "左手判定(触控)" else "右手判定(触控)"
        }
        val tX = snap?.let { if (it.lastTouchXNorm >= 0f) "%.2f".format(it.lastTouchXNorm) else "--" } ?: "--"
        val line1 = "S=$sStr → $handLabel · $sideNow · [${r.tier.label}] · 握位:${yPct}%(${gripYEst.second})"
        val pStr = "姿:%.2f(w%.2f)".format(r.postureDir, r.postureWeight)
        val line2 = "$touchW | $imuW | $pStr | 触点X:$tX"
        val line3 = "滚转${rollDeg}° 倾角${r.gate.pitchDeg.toInt()}° | ω%.1f | 换手#${r.autoSwitchCount} | ${r.touchStreamState}".format(imu.gyroMag)
        return "$line1\n$line2\n$line3"
    }

    private fun ensureForegroundKeepAliveService() {
        try {
            CallOverlayService.ensureRunning(appContext)
        } catch (_: Throwable) {
            try {
                appContext.startService(Intent(appContext, CallOverlayService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    fun onOverlayServiceStarted(service: CallOverlayService) {
        mainHandler.post {
            if (!initialized) return@post
            if (hasActiveSensorDemand()) {
                startImuAndFusionLoop()
            }
            val sampler = imuSampler
            if (sampler != null && sampler.isRunning()) {
                val age = sampler.currentEstimate().sensorAgeMs
                if (age > 600L) {
                    sampler.stop()
                    sampler.start()
                }
            }
        }
    }

    fun onOverlayServiceDestroyed(service: CallOverlayService) {
        mainHandler.post {
            if (!initialized) return@post
            telemetryController.hide()
            if (overlayController.isShowing() && stack.activeSessions().isEmpty()) {
                overlayController.removeWindowImmediate()
            }
        }
    }
}

/**
 * 保存当前存活的 NotificationListenerService 实例引用，供动作核验查询 activeNotifications（仅内存引用，不持有跨进程资源）。
 */
object IncomingNotificationListenerHolder {
    @Volatile
    var activeInstance: IncomingNotificationListenerService? = null
}
