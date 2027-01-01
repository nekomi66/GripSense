package com.gripsense.caller.user

import android.content.Context
import android.os.SystemClock
import com.gripsense.caller.engine.TouchFeatureExtractor
import com.gripsense.caller.ipc.IGripUserService
import com.gripsense.caller.ipc.ITouchFeatureCallback
import com.gripsense.caller.ipc.TouchFeatureSnapshot
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Method
import kotlin.system.exitProcess

/**
 * Shizuku UserService（严格按官方规范）：
 * - 直接继承 IGripUserService.Stub（自身实现 IBinder）；
 * - 不继承 android.app.Service，不调用 Context#registerReceiver；
 * - 屏幕亮灭由主进程监听系统广播后经 AIDL 下发 startTouchMonitor / stopTouchMonitor；
 * - 触控特征在本地纯 Kotlin 引擎 TouchFeatureExtractor 计算，仅回传压缩统计快照（不回传原始坐标序列）。
 */
class GripUserService : IGripUserService.Stub {

    @Volatile
    private var appContext: Context? = null

    private val audioBinderToken = android.os.Binder()

    constructor() {
        // Shizuku 无参构造兜底：尝试通过 ActivityThread 获取当前 Application 以读取 APK assets
        try {
            val at = Class.forName("android.app.ActivityThread")
            val app = at.getMethod("currentApplication").invoke(null) as? Context
            if (app != null) {
                appContext = app
                com.gripsense.caller.engine.BundledModelAssetsLoader.ensureLoaded(app)
            }
        } catch (_: Throwable) {
        }
    }

    constructor(context: Context) : this() {
        appContext = context.applicationContext ?: context
        com.gripsense.caller.engine.BundledModelAssetsLoader.ensureLoaded(context)
    }

    private val extractor = TouchFeatureExtractor()
    private val trainingRecorder = com.gripsense.caller.engine.PersonalTraceRecorder(maxPending = 600)

    @Volatile
    private var lastTrainingSyncMs: Long = 0L
    private val windowProbe = ForegroundWindowProbe()
    private val callbacks = android.os.RemoteCallbackList<ITouchFeatureCallback>()
    private val callbackLock = Any()

    private val reader = InputEventStreamReader(extractor) {
        pushLatestSnapshot()
    }

    @Volatile
    private var clientWantsTouch: Boolean = false

    init {
        extractor.trainingCaptureListener = { pts, now, w, h ->
            // 心跳租约：主进程每 ~0.9s 轮询续期一次；主进程被杀/崩溃超过 5s 未续期时自动停止开新轨迹，防止后台无限采集吃内存
            if (trainingRecorder.activeLabel != null && now - lastTrainingSyncMs > 5_000L) {
                trainingRecorder.activeLabel = null
            }
            trainingRecorder.onFrame(pts, now, w, h)
        }
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("L")
            } catch (_: Throwable) {
            }
        }
        try {
            windowProbe.start()
        } catch (_: Throwable) {
        }
    }

    override fun getProtocolVersion(): Int = PROTOCOL_VERSION

    @Volatile
    private var lastTouchStartFailMs: Long = 0L

    private val touchControlExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "grip-touch-control").apply { isDaemon = true }
    }

    override fun destroy() {
        clientWantsTouch = false
        windowProbe.screenInteractive = false
        try {
            windowProbe.stop()
        } catch (_: Throwable) {
        }
        try {
            reader.stop()
        } catch (_: Throwable) {
        }
        try {
            synchronized(callbackLock) {
                callbacks.kill()
            }
        } catch (_: Throwable) {
        }
        try {
            touchControlExecutor.shutdownNow()
        } catch (_: Throwable) {
        }
        exitProcess(0)
    }

    override fun startTouchMonitor(): Boolean {
        clientWantsTouch = true
        windowProbe.screenInteractive = true
        // getevent -pl 探测与节点打开放到专用线程执行，Binder 线程立即返回，绝不阻塞主进程主线程
        touchControlExecutor.execute {
            if (!clientWantsTouch) return@execute
            val now = SystemClock.elapsedRealtime()
            // 上次启动失败（如 SELinux 全面拒绝节点）后 10s 内不重复 fork getevent 尝试，避免空耗功耗
            if (lastTouchStartFailMs > 0L && now - lastTouchStartFailMs < 10_000L) return@execute
            try {
                val ok = reader.start()
                if (ok) lastTouchStartFailMs = 0L else lastTouchStartFailMs = now
                pushLatestSnapshot()
            } catch (_: Throwable) {
                lastTouchStartFailMs = now
            }
        }
        return true
    }

    override fun stopTouchMonitor() {
        clientWantsTouch = false
        windowProbe.screenInteractive = false
        touchControlExecutor.execute {
            try {
                reader.stop()
            } catch (_: Throwable) {
            }
        }
    }

    override fun isTouchMonitorRunning(): Boolean = try {
        reader.isRunning()
    } catch (_: Throwable) {
        false
    }

    override fun getTouchMonitorStatus(): String = try {
        reader.statusMessage
    } catch (_: Throwable) {
        "探针状态读取异常"
    }

    override fun setTouchTransform(swapAxes: Boolean, invertX: Boolean, invertY: Boolean, scaleX: Float, offsetX: Float, scaleY: Float, offsetY: Float) {
        extractor.setTransform(
            com.gripsense.caller.engine.TouchTransform(swapAxes, invertX, invertY, scaleX, offsetX, scaleY, offsetY)
        )
    }

    override fun setHandModelMode(modeName: String?) {
        com.gripsense.caller.engine.HandModelModeRegistry.mode =
            com.gripsense.caller.engine.HandModelMode.fromName(modeName)
    }

    /** 接收主进程下发的采集开关/当前手标签，返回最近结算的样本 JSON 列表（由主进程负责写私有目录）。 */
    override fun exchangeTrainingData(configJson: String?): List<String> {
        return try {
            val obj = org.json.JSONObject(configJson ?: "{}")
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (obj.optBoolean("clearPending", false)) {
                trainingRecorder.clearAll()
                return emptyList()
            }
            val enabled = obj.optBoolean("enabled", false)
            val rawLabel = obj.optString("label", "")
            val label = if (rawLabel == "left" || rawLabel == "right") rawLabel else "left"
            if (enabled) lastTrainingSyncMs = nowMs
            trainingRecorder.activeLabel = if (enabled) label else null
            if (!enabled) {
                trainingRecorder.finishActiveToPending()
            }
            trainingRecorder.expireStale(nowMs)
            // 单批限 24 条：防止 120 条长轨迹 JSON 超过 Binder 1MB 事务上限导致 TransactionTooLargeException（样本已出队即丢）
            trainingRecorder.drainSamples(24).map { it.toJson() }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    override fun setScreenMetrics(widthPx: Int, heightPx: Int) {
        extractor.setScreenMetrics(widthPx, heightPx)
    }

    override fun setKeyboardVisible(visible: Boolean) {
        extractor.setKeyboardVisible(visible, SystemClock.elapsedRealtime())
    }

    override fun resetTouchMemory(factor: Float) {
        extractor.resetMemory(factor, SystemClock.elapsedRealtime())
    }

    override fun getTouchSnapshot(): TouchFeatureSnapshot {
        val now = SystemClock.elapsedRealtime()
        return TouchFeatureSnapshot.fromData(extractor.getFeatureData(now))
    }

    override fun registerCallback(callback: ITouchFeatureCallback) {
        try {
            callbacks.register(callback)
            pushLatestSnapshot()
        } catch (_: Throwable) {
        }
    }

    override fun unregisterCallback(callback: ITouchFeatureCallback) {
        try {
            callbacks.unregister(callback)
        } catch (_: Throwable) {
        }
    }

    override fun getForegroundPackage(): String = try {
        windowProbe.foregroundPackage()
    } catch (_: Throwable) {
        ""
    }

    override fun isInputMethodShown(): Boolean = try {
        windowProbe.isInputMethodShown()
    } catch (_: Throwable) {
        false
    }

    override fun isForegroundFullscreen(): Boolean = try {
        windowProbe.isForegroundFullscreen()
    } catch (_: Throwable) {
        false
    }

    override fun executeShell(command: String): String {
        if (command.isBlank()) return ""
        return ShellCommandRunner.run(command, 3500L)
    }

    override fun silentGrantNotificationListener(componentFlat: String): Boolean {
        if (!SAFE_ARG_REGEX.matches(componentFlat)) return false
        val res = ShellCommandRunner.runArgs(
            listOf("cmd", "notification", "allow_listener", componentFlat),
            2500L
        )
        return res.exitCode == 0 && !res.output.contains("Exception", ignoreCase = true)
    }

    override fun silentGrantOverlay(): Boolean {
        val res = ShellCommandRunner.runArgs(
            listOf("appops", "set", "com.gripsense.caller", "SYSTEM_ALERT_WINDOW", "allow"),
            2000L
        )
        return res.exitCode == 0
    }

    override fun silentAddBatteryWhitelist(packageName: String): Boolean {
        if (!SAFE_ARG_REGEX.matches(packageName)) return false
        val res = ShellCommandRunner.runArgs(
            listOf("dumpsys", "deviceidle", "whitelist", "+$packageName"),
            2000L
        )
        return res.exitCode == 0
    }

    override fun sendKeyEvent(keyCode: Int): Boolean {
        // 通过 shell 命令成功后输出显式标记判断真实执行结果，而非仅看 Binder 是否通信成功
        val out = ShellCommandRunner.run("input keyevent $keyCode && echo __KEY_OK__", 2500L)
        return out.contains("__KEY_OK__")
    }

    override fun telecomAction(action: Int): Boolean {
        return try {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService: Method = smClass.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, "telecom") as? android.os.IBinder ?: return false
            val stubClass = Class.forName("com.android.internal.telecom.ITelecomService\$Stub")
            val asInterface = stubClass.getMethod("asInterface", android.os.IBinder::class.java)
            val service = asInterface.invoke(null, binder) ?: return false
            val targetName = if (action == 1) "acceptRingingCall" else "endCall"

            val methods = service.javaClass.methods.filter { it.name == targetName }
            val sorted = methods.sortedBy { m -> m.parameterTypes.size }
            val callingPkg = if (android.os.Process.myUid() == 2000) "com.android.shell" else "com.gripsense.caller"
            for (m in sorted) {
                val args = ArrayList<Any?>()
                var supported = true
                for (p in m.parameterTypes) {
                    when {
                        p == String::class.java -> args.add(callingPkg)
                        p == Int::class.javaPrimitiveType || p == Int::class.javaObjectType -> args.add(0)
                        p == Boolean::class.javaPrimitiveType || p == Boolean::class.javaObjectType -> args.add(false)
                        else -> {
                            supported = false
                            break
                        }
                    }
                }
                if (!supported) continue
                try {
                    m.isAccessible = true
                    val res = m.invoke(service, *args.toTypedArray())
                    if (res is Boolean && !res) continue
                    return true
                } catch (_: Throwable) {
                    continue
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun getAudioService(): Any? {
        return try {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService: Method = smClass.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, "audio") as? android.os.IBinder ?: return null
            val stubClass = Class.forName("android.media.IAudioService\$Stub")
            val asInterface = stubClass.getMethod("asInterface", android.os.IBinder::class.java)
            asInterface.invoke(null, binder)
        } catch (_: Throwable) {
            null
        }
    }

    override fun setSpeakerphoneOn(on: Boolean): Boolean {
        val callingPkg = if (android.os.Process.myUid() == 2000) "com.android.shell" else "com.gripsense.caller"
        // 1. API 31+ 优先尝试通过 AudioManager.setCommunicationDevice / clearCommunicationDevice
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            try {
                val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                if (am != null) {
                    if (on) {
                        val speaker = am.availableCommunicationDevices.firstOrNull {
                            it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                        }
                        if (speaker != null && am.setCommunicationDevice(speaker)) {
                            return true
                        }
                    } else {
                        am.clearCommunicationDevice()
                        return true
                    }
                }
            } catch (_: Throwable) {
            }
        }
        // 2. 反射调用 IAudioService.setSpeakerphoneOn（兼容各 Android 版本重载）
        try {
            val audioService = getAudioService()
            if (audioService != null) {
                val methods = audioService.javaClass.methods
                    .filter { it.name == "setSpeakerphoneOn" }
                    .sortedBy { it.parameterTypes.size }
                for (m in methods) {
                    val args = ArrayList<Any?>()
                    var supported = true
                    for (p in m.parameterTypes) {
                        when {
                            p == Boolean::class.javaPrimitiveType || p == Boolean::class.javaObjectType -> args.add(on)
                            p == android.os.IBinder::class.java -> args.add(audioBinderToken)
                            p == String::class.java -> args.add(callingPkg)
                            p == Int::class.javaPrimitiveType || p == Int::class.javaObjectType -> args.add(0)
                            else -> {
                                supported = false
                                break
                            }
                        }
                    }
                    if (!supported) continue
                    try {
                        m.isAccessible = true
                        val res = m.invoke(audioService, *args.toTypedArray())
                        if (res is Boolean && !res) continue
                        return true
                    } catch (_: Throwable) {
                        continue
                    }
                }
            }
        } catch (_: Throwable) {
        }
        // 3. AudioManager 传统接口兜底
        try {
            val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            if (am != null) {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = on
                return true
            }
        } catch (_: Throwable) {
        }
        return false
    }

    override fun setMicrophoneMute(muted: Boolean): Boolean {
        val callingPkg = if (android.os.Process.myUid() == 2000) "com.android.shell" else "com.gripsense.caller"
        // 1. 反射调用 IAudioService.setMicrophoneMute（匹配常见重载：(Boolean, String, Int, String) / (Boolean, String, Int) / (Boolean, String)）
        try {
            val audioService = getAudioService()
            if (audioService != null) {
                val methods = audioService.javaClass.methods
                    .filter { it.name == "setMicrophoneMute" }
                    .sortedByDescending { it.parameterTypes.size }
                for (m in methods) {
                    val params = m.parameterTypes
                    val args: Array<Any?>? = when {
                        params.size == 4 &&
                            (params[0] == Boolean::class.javaPrimitiveType || params[0] == Boolean::class.javaObjectType) &&
                            params[1] == String::class.java &&
                            (params[2] == Int::class.javaPrimitiveType || params[2] == Int::class.javaObjectType) &&
                            params[3] == String::class.java -> arrayOf(muted, callingPkg, 0, null)
                        params.size == 3 &&
                            (params[0] == Boolean::class.javaPrimitiveType || params[0] == Boolean::class.javaObjectType) &&
                            params[1] == String::class.java &&
                            (params[2] == Int::class.javaPrimitiveType || params[2] == Int::class.javaObjectType) -> arrayOf(muted, callingPkg, 0)
                        params.size == 2 &&
                            (params[0] == Boolean::class.javaPrimitiveType || params[0] == Boolean::class.javaObjectType) &&
                            params[1] == String::class.java -> arrayOf(muted, callingPkg)
                        params.size == 1 &&
                            (params[0] == Boolean::class.javaPrimitiveType || params[0] == Boolean::class.javaObjectType) -> arrayOf(muted)
                        else -> null
                    }
                    if (args == null) continue
                    try {
                        m.isAccessible = true
                        val res = m.invoke(audioService, *args)
                        if (res is Boolean && !res) continue
                        return true
                    } catch (_: Throwable) {
                        continue
                    }
                }
            }
        } catch (_: Throwable) {
        }
        // 2. AudioManager 兜底
        try {
            val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            if (am != null) {
                am.isMicrophoneMute = muted
                return true
            }
        } catch (_: Throwable) {
        }
        return false
    }

    private fun pushLatestSnapshot() {
        val now = SystemClock.elapsedRealtime()
        val snap = TouchFeatureSnapshot.fromData(extractor.getFeatureData(now))
        synchronized(callbackLock) {
            var began = false
            try {
                val n = callbacks.beginBroadcast()
                began = true
                for (i in 0 until n) {
                    try {
                        callbacks.getBroadcastItem(i).onTouchSnapshotChanged(snap)
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
            } finally {
                if (began) {
                    try {
                        callbacks.finishBroadcast()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    companion object {
        const val PROTOCOL_VERSION: Int = 15
        private val SAFE_ARG_REGEX = Regex("^[A-Za-z0-9._/]+$")
    }
}
