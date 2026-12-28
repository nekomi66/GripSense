package com.gripsense.caller.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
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
    private const val USER_SERVICE_VERSION = 12
    private const val USER_SERVICE_TAG = "grip_touch_probe"
    private const val USER_SERVICE_PROCESS_SUFFIX = "grip_probe"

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

    var statusListener: ((ConnectionState) -> Unit)? = null
    var snapshotListener: ((TouchFeatureSnapshot) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "grip-shizuku-ipc").apply { isDaemon = true }
        }
    private var initialized = false
    private var connectAttempts = 0
    private var retryRunnable: Runnable? = null
    private var lastAutoPromptMs: Long = 0L

    @Volatile
    private var touchTransform: com.gripsense.caller.engine.TouchTransform =
        com.gripsense.caller.engine.TouchTransform()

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
                remoteService = proxy
                bindingInProgress = false
                connectAttempts = 0
                cancelRetry()

                try {
                    proxy.registerCallback(callbackStub)
                } catch (t: Throwable) {
                    Log.w(App.TAG, "registerCallback failed", t)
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
                            } catch (_: Throwable) {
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
                    }
                }

                setState(ConnectionState.CONNECTED)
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

    @Synchronized
    fun connect(context: Context) {
        appContext = context.applicationContext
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
            retryRunnable = null
            if (!isReady()) {
                bindingInProgress = false
                try {
                    Shizuku.unbindUserService(userServiceArgs, serviceConnection, false)
                } catch (_: Throwable) {
                }
                connectAttempts++
                val ctx = appContext
                if (connectAttempts < 3 && ctx != null && isShizukuPermissionGranted()) {
                    mainHandler.postDelayed({ connect(ctx) }, 800L)
                } else {
                    setState(ConnectionState.DISCONNECTED)
                }
            }
        }
        retryRunnable = r
        mainHandler.postDelayed(r, 4500L)
    }

    private fun cancelRetry() {
        retryRunnable?.let { mainHandler.removeCallbacks(it) }
        retryRunnable = null
    }

    private fun handleServiceLost(newState: ConnectionState) {
        remoteService = null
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
        } catch (_: Throwable) {
            false
        }
    }

    private fun safeGetTouchStatus(proxy: IGripUserService): String {
        return try {
            proxy.touchMonitorStatus ?: "状态未知"
        } catch (_: Throwable) {
            "状态读取失败"
        }
    }

    fun fetchTouchSnapshot(): TouchFeatureSnapshot? {
        val s = remoteService ?: return null
        return try {
            s.touchSnapshot
        } catch (t: Throwable) {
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
            } catch (_: Throwable) {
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
            } catch (_: Throwable) {
            }
        }
    }

    private fun sendTransformToProxy(proxy: IGripUserService, t: com.gripsense.caller.engine.TouchTransform) {
        proxy.setTouchTransform(t.swapAxes, t.invertX, t.invertY, t.scaleX, t.offsetX, t.scaleY, t.offsetY)
    }

    fun setKeyboardVisibleToProbe(visible: Boolean) {
        val s = remoteService ?: return
        ioExecutor.execute {
            try {
                s.setKeyboardVisible(visible)
            } catch (_: Throwable) {
            }
        }
    }

    fun resetTouchMemory(factor: Float) {
        val s = remoteService ?: return
        ioExecutor.execute {
            try {
                s.resetTouchMemory(factor)
            } catch (_: Throwable) {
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
            val running = try { s.isTouchMonitorRunning } catch (_: Throwable) { false }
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
            val kb = try { s.isInputMethodShown } catch (_: Throwable) { false }
            mainHandler.post { onResult(kb) }
        }
    }

    fun getForegroundPackageCached(): String? {
        val s = remoteService ?: return null
        return try {
            s.foregroundPackage?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    fun isInputMethodShownCached(): Boolean {
        val s = remoteService ?: return false
        return try {
            s.isInputMethodShown
        } catch (_: Throwable) {
            false
        }
    }

    fun sendKeyEvent(keyCode: Int): Boolean {
        val s = remoteService ?: return false
        return try {
            s.sendKeyEvent(keyCode)
        } catch (_: Throwable) {
            false
        }
    }

    fun telecomAction(action: Int): Boolean {
        val s = remoteService ?: return false
        return try {
            s.telecomAction(action)
        } catch (_: Throwable) {
            false
        }
    }

    fun executeShell(command: String): String? {
        val s = remoteService ?: return null
        return try {
            s.executeShell(command)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 使用 Shizuku UID 2000 权限一键静默授予本应用所有运行时权限与特殊权限，彻底绕开设置页跳转失败/权限拿不到。
     */
    fun silentGrantAll(context: Context): String {
        val s = remoteService ?: return "Shizuku 未连接，无法执行静默授权"
        val pkg = context.packageName
        val flat = "$pkg/com.gripsense.caller.service.IncomingNotificationListenerService"
        val script = StringBuilder()
        val permissions = arrayListOf(
            "android.permission.READ_PHONE_STATE",
            "android.permission.ANSWER_PHONE_CALLS",
            "android.permission.CALL_PHONE",
            "android.permission.READ_CONTACTS"
        )
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            permissions.add("android.permission.POST_NOTIFICATIONS")
        }
        for (p in permissions) {
            script.append("pm grant $pkg $p; ")
        }
        script.append("appops set $pkg ANSWER_PHONE_CALLS allow; ")
        script.append("appops set $pkg CALL_PHONE allow; ")
        script.append("appops set $pkg SYSTEM_ALERT_WINDOW allow; ")
        script.append("cmd notification allow_listener $flat; ")
        script.append("dumpsys deviceidle whitelist +$pkg; ")
        script.append("echo GRANT_DONE;")

        return try {
            val out = s.executeShell(script.toString()) ?: ""
            if (out.contains("GRANT_DONE")) {
                "已通过 Shizuku 静默授予：电话/接听挂断/通讯录${if (android.os.Build.VERSION.SDK_INT >= 33) "/通知" else ""}权限、悬浮窗、通知监听与电池白名单"
            } else {
                "执行返回：${out.take(120)}"
            }
        } catch (t: Throwable) {
            "静默授权异常：${t.javaClass.simpleName}"
        }
    }

    fun release() {
        try {
            if (remoteService != null) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            }
        } catch (_: Throwable) {
        }
        remoteService = null
    }
}
