package com.gripsense.caller.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.gripsense.caller.App
import com.gripsense.caller.ipc.IGripUserService
import com.gripsense.caller.ipc.ITouchFeatureCallback
import com.gripsense.caller.ipc.TouchFeatureSnapshot
import com.gripsense.caller.user.GripUserService
import com.gripsense.caller.util.ScreenMetricsUtil
import rikka.shizuku.Shizuku

/**
 * 主进程 Shizuku 生命周期管理（配合官方 ShizukuProvider Binder 投递通道）。
 *
 * 完整链路：
 * 1. App 启动时系统先实例化 AndroidManifest 中声明的 ShizukuProvider，Shizuku 服务端通过它把 Binder 投递进本进程；
 * 2. addBinderReceivedListenerSticky 立即回调 → pingBinder 为 true → 检查权限；
 * 3. 未授权时弹出官方 Shizuku 授权请求框（App 前台 onResume 时也会自动补申请一次，绝不静默漏弹）；
 * 4. 已授权自动 bindUserService 拉起继承 IGripUserService.Stub 的探针进程；
 * 5. 断连/Binder 死亡/解绑异常立即清空代理并将 Touch 权重归 0，平滑降级纯应用模式。
 */
object ShizukuManager {

    const val REQUEST_PERMISSION_CODE = 7821
    private const val USER_SERVICE_VERSION = GripUserService.PROTOCOL_VERSION
    private const val USER_SERVICE_TAG = "grip_touch_probe"
    private const val USER_SERVICE_PROCESS_SUFFIX = "grip_probe"
    private val SAFE_PKG_REGEX = Regex("^[A-Za-z0-9._]+$")

    enum class ConnectionState {
        NOT_INSTALLED,
        DISCONNECTED,
        NEED_PERMISSION,
        BINDING,
        CONNECTED
    }

    @Volatile
    var state: ConnectionState = ConnectionState.NOT_INSTALLED
        private set

    @Volatile
    private var remoteService: IGripUserService? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var bindingInProgress: Boolean = false

    @Volatile
    var lastTouchMonitorStatus: String = "触控探针未启动"
        private set

    @Volatile
    var statusListener: ((ConnectionState) -> Unit)? = null

    @Volatile
    var snapshotListener: ((TouchFeatureSnapshot) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "grip-shizuku-ipc").apply { isDaemon = true }
        }
    private val retryLock = Any()

    @Volatile
    private var initialized = false

    @Volatile
    private var connectAttempts = 0

    @Volatile
    private var retryRunnable: Runnable? = null

    @Volatile
    private var delayedRetryRunnable: Runnable? = null

    private var lastAutoPromptMs: Long = 0L

    @Volatile
    private var touchTransform: com.gripsense.caller.engine.TouchTransform =
        com.gripsense.caller.engine.TouchTransform()

    @Volatile
    private var cachedFgPkg: String? = null

    @Volatile
    private var cachedFgPkgAtMs: Long = 0L

    private val fgPkgRefreshPending = java.util.concurrent.atomic.AtomicBoolean(false)

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(App.instance.packageName, GripUserService::class.java.name)
        )
            .daemon(false)
            .tag(USER_SERVICE_TAG)
            .version(USER_SERVICE_VERSION)
            .processNameSuffix(USER_SERVICE_PROCESS_SUFFIX)
            .debuggable(false)
    }

    private val permissionListener = object : Shizuku.OnRequestPermissionResultListener {
        override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
            if (requestCode != REQUEST_PERMISSION_CODE) return
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                appContext?.let { connect(it) }
            } else {
                setState(ConnectionState.NEED_PERMISSION)
            }
        }
    }

    private val binderReceivedListener = object : Shizuku.OnBinderReceivedListener {
        override fun onBinderReceived() {
            refreshStatus()
            appContext?.let { ctx ->
                if (isShizukuPermissionGranted()) {
                    if (!isReady()) connect(ctx)
                } else if (pingBinderSafe()) {
                    requestPermission()
                }
            }
        }
    }

    private val binderDeadListener = object : Shizuku.OnBinderDeadListener {
        override fun onBinderDead() {
            handleServiceLost(ConnectionState.DISCONNECTED)
        }
    }

    private val callbackStub = object : ITouchFeatureCallback.Stub() {
        override fun onTouchSnapshotChanged(snapshot: TouchFeatureSnapshot) {
            if (state == ConnectionState.CONNECTED) {
                snapshotListener?.invoke(snapshot)
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            try {
                if (service == null || !service.isBinderAlive) {
                    handleServiceLost(ConnectionState.DISCONNECTED)
                    return
                }
                val proxy = IGripUserService.Stub.asInterface(service)
                val remoteVersion = try {
                    proxy.protocolVersion
                } catch (t: Throwable) {
                    Log.w(App.TAG, "Failed to query UserService protocolVersion", t)
                    -1
                }
                if (remoteVersion != GripUserService.PROTOCOL_VERSION) {
                    Log.w(
                        App.TAG,
                        "UserService protocol mismatch: remote=$remoteVersion expected=${GripUserService.PROTOCOL_VERSION}, removing and rebinding"
                    )
                    remoteService = null
                    bindingInProgress = false
                    cancelRetry()
                    try {
                        Shizuku.unbindUserService(userServiceArgs, this, true)
                    } catch (_: Throwable) {
                    }
                    connectAttempts++
                    val ctx = appContext
                    if (connectAttempts < 3 && ctx != null && isShizukuPermissionGranted()) {
                        scheduleDelayedRetry(ctx, 500L)
                    } else {
                        setState(ConnectionState.DISCONNECTED)
                    }
                    return
                }

                remoteService = proxy
                bindingInProgress = false
                connectAttempts = 0
                cancelRetry()
                setState(ConnectionState.CONNECTED)

                try {
                    proxy.registerCallback(callbackStub)
                } catch (t: Throwable) {
                    Log.w(App.TAG, "registerCallback failed", t)
                    onRemoteError(t)
                }
                val ctxRef = appContext
                ioExecutor.execute {
                    try {
                        if (ctxRef != null) {
                            val size = ScreenMetricsUtil.screenSize(ctxRef)
                            proxy.setScreenMetrics(size.x, size.y)
                            try {
                                proxy.setHandModelMode(
                                    com.gripsense.caller.engine.HandModelModeRegistry.mode.name
                                )
                            } catch (t: Throwable) {
                                onRemoteError(t)
                            }
                            val pm = ctxRef.getSystemService(PowerManager::class.java)
                            sendTransformToProxy(proxy, touchTransform)
                            if (pm?.isInteractive != false) {
                                proxy.startTouchMonitor()
                            }
                        }
                        lastTouchMonitorStatus = safeGetTouchStatus(proxy)
                    } catch (t: Throwable) {
                        Log.w(App.TAG, "UserService initial sync failed", t)
                        onRemoteError(t)
                    }
                }
            } catch (t: Throwable) {
                Log.e(App.TAG, "onServiceConnected failed", t)
                handleServiceLost(ConnectionState.DISCONNECTED)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            handleServiceLost(ConnectionState.DISCONNECTED)
        }
    }

    @JvmStatic
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
        val initPrefs = com.gripsense.caller.data.PrefsRepository(context)
        touchTransform = com.gripsense.caller.engine.TouchTransform.deserialize(
            initPrefs.touchTransformText
        )
        com.gripsense.caller.engine.HandModelModeRegistry.mode =
            com.gripsense.caller.engine.HandModelMode.fromName(initPrefs.handModelModeName)
        try {
            Shizuku.addRequestPermissionResultListener(permissionListener)
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
        } catch (t: Throwable) {
            Log.w(App.TAG, "Shizuku listener registration failed", t)
        }
        // ShizukuProvider 在 Application.onCreate 前已完成 Binder 注入；主动做一次状态检查
        refreshStatus()
        if (pingBinderSafe()) {
            if (isShizukuPermissionGranted()) {
                appContext?.let { connect(it) }
            } else {
                requestPermission()
            }
        }
    }

    fun isShizukuInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun pingBinderSafe(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun currentShizukuUid(): Int {
        return try {
            if (!pingBinderSafe()) -1 else Shizuku.getUid()
        } catch (_: Throwable) {
            -1
        }
    }

    fun isShizukuPermissionGranted(): Boolean {
        return try {
            if (!pingBinderSafe()) return false
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun refreshStatus(): ConnectionState {
        val ctx = appContext
        if (!pingBinderSafe()) {
            remoteService = null
            val installed = ctx?.let { isShizukuInstalled(it) } ?: false
            setState(if (installed) ConnectionState.DISCONNECTED else ConnectionState.NOT_INSTALLED)
            return state
        }
        if (!isShizukuPermissionGranted()) {
            remoteService = null
            setState(ConnectionState.NEED_PERMISSION)
            return state
        }
        val svc = remoteService
        if (svc != null && isBinderAliveSafe(svc)) {
            setState(ConnectionState.CONNECTED)
        } else {
            remoteService = null
            if (!bindingInProgress) setState(ConnectionState.DISCONNECTED)
        }
        return state
    }

    /** 供 MainActivity onResume 调用：Shizuku 已激活但权限未授予时自动弹出官方权限申请框（带节流防重复弹窗） */
    fun autoCheckAndPromptIfNeeded() {
        if (!pingBinderSafe()) return
        if (isShizukuPermissionGranted()) {
            if (!isReady() && !bindingInProgress) appContext?.let { connect(it) }
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastAutoPromptMs > 8000L) {
            lastAutoPromptMs = now
            requestPermission()
        }
    }

    fun requestPermission(): Boolean {
        return try {
            if (!pingBinderSafe()) return false
            if (Shizuku.isPreV11()) return false
            Shizuku.requestPermission(REQUEST_PERMISSION_CODE)
            true
        } catch (_: Throwable) {
            setState(ConnectionState.DISCONNECTED)
            false
        }
    }

    fun connect(context: Context) {
        connectInternal(context, isRetry = false)
    }

    @Synchronized
    private fun connectInternal(context: Context, isRetry: Boolean) {
        appContext = context.applicationContext
        if (!isRetry) {
            connectAttempts = 0
        }
        if (!isShizukuPermissionGranted()) {
            refreshStatus()
            if (pingBinderSafe()) requestPermission()
            return
        }
        if (isReady() || bindingInProgress) return

        bindingInProgress = true
        setState(ConnectionState.BINDING)
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
            scheduleConnectTimeout()
        } catch (t: Throwable) {
            Log.e(App.TAG, "bindUserService failed", t)
            bindingInProgress = false
            remoteService = null
            setState(ConnectionState.DISCONNECTED)
        }
    }

    private fun scheduleConnectTimeout() {
        cancelRetry()
        val r = Runnable {
            synchronized(retryLock) {
                retryRunnable = null
            }
            if (!isReady()) {
                bindingInProgress = false
                try {
                    Shizuku.unbindUserService(userServiceArgs, serviceConnection, false)
                } catch (_: Throwable) {
                }
                connectAttempts++
                val ctx = appContext
                if (connectAttempts < 3 && ctx != null && isShizukuPermissionGranted()) {
                    scheduleDelayedRetry(ctx, 800L)
                } else {
                    setState(ConnectionState.DISCONNECTED)
                }
            }
        }
        synchronized(retryLock) {
            retryRunnable = r
            mainHandler.postDelayed(r, 4500L)
        }
    }

    private fun scheduleDelayedRetry(ctx: Context, delayMs: Long) {
        val delayed = Runnable {
            synchronized(retryLock) {
                delayedRetryRunnable = null
            }
            connectInternal(ctx, isRetry = true)
        }
        synchronized(retryLock) {
            delayedRetryRunnable?.let { mainHandler.removeCallbacks(it) }
            delayedRetryRunnable = delayed
            mainHandler.postDelayed(delayed, delayMs)
        }
    }

    private fun cancelRetry() {
        synchronized(retryLock) {
            retryRunnable?.let { mainHandler.removeCallbacks(it) }
            retryRunnable = null
            delayedRetryRunnable?.let { mainHandler.removeCallbacks(it) }
            delayedRetryRunnable = null
        }
    }

    private fun onRemoteError(t: Throwable) {
        if (t is android.os.RemoteException) {
            mainHandler.post {
                try {
                    Shizuku.unbindUserService(userServiceArgs, serviceConnection, false)
                } catch (_: Throwable) {
                }
                handleServiceLost(ConnectionState.DISCONNECTED)
            }
        }
    }

    private fun handleServiceLost(newState: ConnectionState) {
        remoteService = null
        cachedFgPkg = null
        cachedFgPkgAtMs = 0L
        bindingInProgress = false
        cancelRetry()
        setState(newState)
    }

    private fun setState(s: ConnectionState) {
        if (state == s) return
        state = s
        mainHandler.post { statusListener?.invoke(s) }
    }

    private fun isBinderAliveSafe(s: IGripUserService): Boolean {
        return try {
            s.asBinder().isBinderAlive
        } catch (_: Throwable) {
            false
        }
    }

    fun isReady(): Boolean {
        val s = remoteService ?: return false
        return state == ConnectionState.CONNECTED && isBinderAliveSafe(s)
    }

    fun isTouchStreamHealthy(): Boolean {
        if (!isReady()) return false
        return try {
            remoteService?.isTouchMonitorRunning == true
        } catch (t: Throwable) {
            onRemoteError(t)
            false
        }
    }

    private fun safeGetTouchStatus(proxy: IGripUserService): String {
        return try {
            proxy.touchMonitorStatus ?: "状态未知"
        } catch (t: Throwable) {
            onRemoteError(t)
            "状态读取失败"
        }
    }

    fun fetchTouchSnapshot(): TouchFeatureSnapshot? {
        val s = remoteService ?: return null
        return try {
            s.touchSnapshot
        } catch (t: Throwable) {
            onRemoteError(t)
            handleServiceLost(ConnectionState.DISCONNECTED)
            null
        }
    }

    fun refreshTouchMonitorStatus(): String {
        val s = remoteService ?: return lastTouchMonitorStatus
        lastTouchMonitorStatus = safeGetTouchStatus(s)
        return lastTouchMonitorStatus
    }

    fun notifyScreenInteractive(interactive: Boolean) {
        val s = remoteService ?: return
        ioExecutor.execute {
            try {
                if (interactive) {
                    val ctx = appContext
                    if (ctx != null) {
                        val size = ScreenMetricsUtil.screenSize(ctx)
                        s.setScreenMetrics(size.x, size.y)
                    }
                    s.startTouchMonitor()
                } else {
                    s.stopTouchMonitor()
                }
                lastTouchMonitorStatus = safeGetTouchStatus(s)
            } catch (t: Throwable) {
                onRemoteError(t)
                mainHandler.post { handleServiceLost(ConnectionState.DISCONNECTED) }
            }
        }
    }

    fun currentTouchTransform(): com.gripsense.caller.engine.TouchTransform = touchTransform

    fun applyTouchTransform(transform: com.gripsense.caller.engine.TouchTransform) {
        touchTransform = transform
        val s = remoteService ?: return
        ioExecutor.execute {
            try {
                sendTransformToProxy(s, transform)
            } catch (t: Throwable) {
                onRemoteError(t)
            }
        }
    }

    /** 设置页切换左右手识别模型后调用：更新本进程注册表并下发到 UserService 进程。 */
    fun applyHandModelMode(mode: com.gripsense.caller.engine.HandModelMode) {
        com.gripsense.caller.engine.HandModelModeRegistry.mode = mode
        val s = remoteService ?: return
        ioExecutor.execute {
            try {
                s.setHandModelMode(mode.name)
            } catch (t: Throwable) {
                onRemoteError(t)
            }
        }
    }

    private fun sendTransformToProxy(proxy: IGripUserService, t: com.gripsense.caller.engine.TouchTransform) {
        proxy.setTouchTransform(t.swapAxes, t.invertX, t.invertY, t.scaleX, t.offsetX, t.scaleY, t.offsetY)
    }

    /**
     * 个人训练数据采集：同步调用 UserService 排空样本（仅限在后台工作线程调用！）。
     * 返回 null 表示 Shizuku 远端服务当前不可用，主进程应回退到本地 UI 触点采集。
     */
    /** 用户主动开启个人训练数据采集时，确保远端全局触控流处于运行状态（后台线程调用）。 */
    fun ensureTouchMonitorRunningForTraining() {
        val svc = remoteService ?: return
        ioExecutor.execute {
            try {
                if (!svc.isTouchMonitorRunning) svc.startTouchMonitor()
            } catch (_: Throwable) {
            }
        }
    }

    /** 检查远端全局触控探针是否真正处于运行态（仅在后台线程调用）。 */
    fun isRemoteTouchMonitorRunning(): Boolean {
        val s = remoteService ?: return false
        return try {
            s.isTouchMonitorRunning
        } catch (_: Throwable) {
            false
        }
    }

    fun syncExchangeTrainingData(configJson: String): List<String>? {
        val s = remoteService ?: return null
        return try {
            s.exchangeTrainingData(configJson)
        } catch (_: Throwable) {
            null
        }
    }

    fun setKeyboardVisibleToProbe(visible: Boolean) {
        val s = remoteService ?: return
        ioExecutor.execute {
            try {
                s.setKeyboardVisible(visible)
            } catch (t: Throwable) {
                onRemoteError(t)
            }
        }
    }

    fun resetTouchMemory(factor: Float) {
        val s = remoteService ?: return
        ioExecutor.execute {
            try {
                s.resetTouchMemory(factor)
            } catch (t: Throwable) {
                onRemoteError(t)
            }
        }
    }

    /**
     * 后台异步查询触控探针运行健康度（绝不阻塞主线程），回调切回主线程。
     */
    fun asyncQueryTouchMonitorHealth(onResult: (running: Boolean, statusText: String) -> Unit) {
        val s = remoteService
        if (s == null || state != ConnectionState.CONNECTED) {
            onResult(false, "未连接")
            return
        }
        ioExecutor.execute {
            val running = try {
                s.isTouchMonitorRunning
            } catch (t: Throwable) {
                onRemoteError(t)
                false
            }
            val text = safeGetTouchStatus(s)
            lastTouchMonitorStatus = text
            mainHandler.post { onResult(running, text) }
        }
    }

    /**
     * 后台异步查询软键盘可见性（探针内存缓存读取），回调切回主线程。
     */
    fun asyncQueryKeyboardVisible(onResult: (visible: Boolean) -> Unit) {
        val s = remoteService
        if (s == null || state != ConnectionState.CONNECTED) {
            onResult(false)
            return
        }
        ioExecutor.execute {
            val kb = try {
                s.isInputMethodShown
            } catch (t: Throwable) {
                onRemoteError(t)
                false
            }
            mainHandler.post { onResult(kb) }
        }
    }

    fun getForegroundPackageCached(): String? {
        val s = remoteService ?: return null
        val now = SystemClock.elapsedRealtime()
        if ((cachedFgPkgAtMs == 0L || now - cachedFgPkgAtMs > 800L) &&
            fgPkgRefreshPending.compareAndSet(false, true)
        ) {
            cachedFgPkgAtMs = now
            ioExecutor.execute {
                try {
                    cachedFgPkg = s.foregroundPackage?.takeIf { it.isNotBlank() }
                    cachedFgPkgAtMs = SystemClock.elapsedRealtime()
                } catch (t: Throwable) {
                    onRemoteError(t)
                } finally {
                    fgPkgRefreshPending.set(false)
                }
            }
        }
        return cachedFgPkg
    }

    fun isInputMethodShownCached(): Boolean {
        val s = remoteService ?: return false
        return try {
            s.isInputMethodShown
        } catch (t: Throwable) {
            onRemoteError(t)
            false
        }
    }

    fun sendKeyEvent(keyCode: Int): Boolean {
        val s = remoteService ?: return false
        return try {
            s.sendKeyEvent(keyCode)
        } catch (t: Throwable) {
            onRemoteError(t)
            false
        }
    }

    fun telecomAction(action: Int): Boolean {
        val s = remoteService ?: return false
        return try {
            s.telecomAction(action)
        } catch (t: Throwable) {
            onRemoteError(t)
            false
        }
    }

    fun setSpeakerphoneOn(on: Boolean): Boolean {
        val s = remoteService ?: return false
        return try {
            s.setSpeakerphoneOn(on)
        } catch (t: Throwable) {
            onRemoteError(t)
            false
        }
    }

    fun setMicrophoneMute(muted: Boolean): Boolean {
        val s = remoteService ?: return false
        return try {
            s.setMicrophoneMute(muted)
        } catch (t: Throwable) {
            onRemoteError(t)
            false
        }
    }

    fun executeShell(command: String): String? {
        val s = remoteService ?: return null
        return try {
            s.executeShell(command)
        } catch (t: Throwable) {
            onRemoteError(t)
            null
        }
    }

    /**
     * 使用 Shizuku UID 2000 权限一键静默授予本应用所有运行时权限与特殊权限，彻底绕开设置页跳转失败/权限拿不到。
     */
    fun silentGrantAll(context: Context): String {
        val s = remoteService ?: return "Shizuku 未连接，无法执行静默授权"
        val pkg = context.packageName
        if (!SAFE_PKG_REGEX.matches(pkg)) return "包名非法，无法执行静默授权"
        val flat = "$pkg/com.gripsense.caller.service.IncomingNotificationListenerService"
        val permissions = arrayListOf(
            "android.permission.READ_PHONE_STATE",
            "android.permission.ANSWER_PHONE_CALLS",
            "android.permission.CALL_PHONE",
            "android.permission.READ_CONTACTS"
        )
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            permissions.add("android.permission.POST_NOTIFICATIONS")
        }

        var succeeded = 0
        var failed = 0
        var criticalFailed = 0
        val failedItems = ArrayList<String>()

        return try {
            for (p in permissions) {
                val out = s.executeShell("pm grant $pkg $p && echo __GRANT_OK__") ?: ""
                if (out.contains("__GRANT_OK__")) {
                    succeeded++
                } else {
                    failed++
                    criticalFailed++
                    failedItems.add(p.substringAfterLast('.'))
                }
            }

            // 辅助 appops（部分 ROM 可能无此 op，不计入关键失败）
            for (op in listOf("ANSWER_PHONE_CALLS", "CALL_PHONE")) {
                val out = s.executeShell("appops set $pkg $op allow && echo __GRANT_OK__") ?: ""
                if (out.contains("__GRANT_OK__")) {
                    succeeded++
                } else {
                    failed++
                    failedItems.add("appops:$op")
                }
            }

            if (s.silentGrantOverlay()) {
                succeeded++
            } else {
                failed++
                criticalFailed++
                failedItems.add("悬浮窗")
            }

            if (s.silentGrantNotificationListener(flat)) {
                succeeded++
            } else {
                failed++
                criticalFailed++
                failedItems.add("通知监听")
            }

            if (s.silentAddBatteryWhitelist(pkg)) {
                succeeded++
            } else {
                failed++
                failedItems.add("电池白名单")
            }

            when {
                failed == 0 ->
                    "已通过 Shizuku 静默授予：电话/接听挂断/通讯录${if (android.os.Build.VERSION.SDK_INT >= 33) "/通知" else ""}权限、悬浮窗、通知监听与电池白名单（实验无障碍默认不开启）"
                criticalFailed == 0 ->
                    "核心权限已静默授予（成功 $succeeded 项，非关键项跳过 $failed 项：${failedItems.take(3).joinToString(", ")}）"
                else ->
                    "部分授权失败（成功 $succeeded 项，失败 $failed 项：${failedItems.take(4).joinToString(", ")}）"
            }
        } catch (t: android.os.RemoteException) {
            onRemoteError(t)
            "静默授权失败：Shizuku 连接已断开"
        } catch (t: Throwable) {
            "静默授权异常：${t.javaClass.simpleName}"
        }
    }

    private val SAFE_A11Y_ENTRY_REGEX = Regex("^[A-Za-z0-9._/\$]+$")

    @Volatile
    private var lastA11yProtectMs: Long = 0L

    /**
     * 通过 Shizuku 一键静默激活 VoipCallAccessibilityService（安全追加，绝不覆盖用户已开启的其他无障碍服务）。
     */
    fun enableVoipAccessibilitySilent(context: Context): Boolean {
        val s = remoteService ?: return false
        val pkg = context.packageName
        if (!SAFE_PKG_REGEX.matches(pkg)) return false
        val fullFlat = "$pkg/com.gripsense.caller.service.VoipCallAccessibilityService"
        val shortFlat = "$pkg/.service.VoipCallAccessibilityService"
        return try {
            val currentRaw = (s.executeShell("settings get secure enabled_accessibility_services") ?: "").trim()
            val entries = if (currentRaw.isBlank() || currentRaw == "null") {
                ArrayList()
            } else {
                currentRaw.split(':')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && it != "null" && SAFE_A11Y_ENTRY_REGEX.matches(it) }
                    .toCollection(ArrayList())
            }
            val alreadyPresent = entries.any {
                it.equals(fullFlat, ignoreCase = true) || it.equals(shortFlat, ignoreCase = true)
            }
            if (!alreadyPresent) {
                entries.add(fullFlat)
            }
            val merged = entries.joinToString(":")
            val cmd = "settings put secure enabled_accessibility_services '$merged' && settings put secure accessibility_enabled 1 && echo __A11Y_OK__"
            val out = s.executeShell(cmd) ?: ""
            out.contains("__A11Y_OK__")
        } catch (t: android.os.RemoteException) {
            onRemoteError(t)
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 无障碍保活守护：当用户开启了「实验功能 · 无障碍辅助接听」且 Shizuku 已连接，
     * 若系统后台静默关闭了无障碍服务，则后台异步自动重新激活（每 30 秒最多触发一次）。
     */
    fun protectVoipAccessibilityIfNeeded(context: Context) {
        if (!isReady()) return
        val appCtx = context.applicationContext ?: context
        val prefs = com.gripsense.caller.data.PrefsRepository(appCtx)
        if (!prefs.voipAccessibilityAssistEnabled) return
        if (com.gripsense.caller.service.VoipCallAccessibilityService.isConnected()) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastA11yProtectMs < 25_000L) return
        lastA11yProtectMs = now
        ioExecutor.execute {
            enableVoipAccessibilitySilent(appCtx)
        }
    }

    fun release() {
        cancelRetry()
        bindingInProgress = false
        connectAttempts = 0
        statusListener = null
        snapshotListener = null
        val svc = remoteService
        remoteService = null
        cachedFgPkg = null
        cachedFgPkgAtMs = 0L
        if (svc != null) {
            try {
                svc.unregisterCallback(callbackStub)
            } catch (_: Throwable) {
            }
            try {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            } catch (_: Throwable) {
            }
        }
        try {
            Shizuku.removeRequestPermissionResultListener(permissionListener)
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
        } catch (_: Throwable) {
        }
        initialized = false
        state = ConnectionState.DISCONNECTED
    }
}
