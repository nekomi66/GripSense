package com.gripsense.caller.data

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.gripsense.caller.engine.PersonalTraceRecorder
import com.gripsense.caller.engine.PersonalTrainingSample
import com.gripsense.caller.engine.RawTouchPoint
import com.gripsense.caller.shizuku.ShizukuManager
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * 个人训练数据管理器（仅在 App 主进程运行）。
 *
 * 采集策略（双通道互补 + IMU 传感器）：
 * 1. 传感器通道：开启采集时按 25Hz 录制加速度计 + 陀螺仪窗口（每 1.5s 自动结算一条样本，停止或切换左右手标签时立即结算）；
 *    即使只握持手机不滑动，也能稳定生成握姿传感器训练样本；停止采集立即注销传感器零耗电。
 * 2. 触控通道：
 *    - 本页面触控（localRecorder）始终生效，不再因 Shizuku 绑定成功而被屏蔽；
 *    - 仅当 Shizuku 远端触控探针真正处于运行态（isRemoteTouchMonitorRunning == true）时才标记 shizuku_global 并拉取跨 App 轨迹；
 *    - 本地与远端同一笔滑动按时间戳（180ms 窗口 + 同标签）自动去重，既不丢本页滑动，也不重复记录。
 * 3. 磁盘与线程安全：所有磁盘读写与导出都在单线程 ioExecutor 串行执行；轮询线程独立于 ioExecutor，绝不阻塞导出/清空/改标签。
 */
object PersonalTrainingManager {

    private const val MAX_STORED_SAMPLES = 20_000
    private const val PULL_BATCH_SIZE = 24
    private const val MAX_PULL_ROUNDS_PER_TICK = 6
    private const val IMU_WINDOW_MS = 1500L
    private const val IMU_MIN_FLUSH_MS = 350L
    private const val IMU_MIN_FRAMES = 5
    private const val IMU_MAX_FRAMES_PER_WINDOW = 60

    private val lock = Any()
    private val fileLock = Any()
    private val allSamples = ArrayList<PersonalTrainingSample>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "grip-personal-train-io").apply { isDaemon = true }
    }

    private val localRecorder = PersonalTraceRecorder()

    @Volatile
    private var initialized = false

    @Volatile
    private var wasRecording = false

    /** 当前正在生效的触控通道说明（供 UI 显示）：shizuku_global / local_ui / none。 */
    @Volatile
    var activeChannel: String = "none"
        private set

    private var appContext: Context? = null
    private var storeFile: File? = null
    private var prefs: PrefsRepository? = null

    /** 清空时若远端暂不可达，置 true 并在后续 tick 重试 clearPending，直到远端确认。 */
    @Volatile
    private var remoteClearPending = false

    /** 以下状态只在单线程 ioExecutor 上访问，无需额外同步。 */
    private var shizukuFailStreak = 0
    private var lastNotifySig: String = ""

    /** 受 lock 保护，每次 clearAll 自增，防止后台磁盘加载覆盖刚执行的清空操作。 */
    private var dataVersion = 0L

    // ===== 专用 IMU 传感器窗口录制器（仅在用户开启采集时运行） =====
    private val imuLock = Any()
    private var imuRunning = false
    private var imuThread: HandlerThread? = null
    private var imuLabel: String = "left"
    private var imuWindowStartMs: Long = 0L
    private var imuLastSampleMs: Long = 0L
    private val imuBuffer = ArrayList<FloatArray>(64)
    private val lastAccel = FloatArray(3)
    private val lastGyro = FloatArray(3)
    private var hasAccel = false
    private var imuCounter: Long = 0L
    private val imuPending = ArrayList<PersonalTrainingSample>()

    private val imuListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            try {
                onSensorChangedInner(event)
            } catch (t: Throwable) {
                android.util.Log.e("GripSense", "imu sensor callback failed", t)
            }
        }

        private fun onSensorChangedInner(event: SensorEvent) {
            val nowMs = SystemClock.elapsedRealtime()
            val readySample: PersonalTrainingSample?
            synchronized(imuLock) {
                if (!imuRunning) return
                when (event.sensor.type) {
                    Sensor.TYPE_ACCELEROMETER -> {
                        lastAccel[0] = event.values[0]
                        lastAccel[1] = event.values[1]
                        lastAccel[2] = event.values[2]
                        hasAccel = true
                    }
                    Sensor.TYPE_GYROSCOPE -> {
                        lastGyro[0] = event.values[0]
                        lastGyro[1] = event.values[1]
                        lastGyro[2] = event.values[2]
                        return
                    }
                    else -> return
                }
                if (!hasAccel) return
                // 限频到约 25Hz（>= 36ms 一帧），控制单条样本大小
                if (imuLastSampleMs > 0L && nowMs - imuLastSampleMs < 36L) return
                imuLastSampleMs = nowMs
                if (imuWindowStartMs == 0L) imuWindowStartMs = nowMs
                val tRel = (nowMs - imuWindowStartMs).toFloat()
                if (imuBuffer.size < IMU_MAX_FRAMES_PER_WINDOW) {
                    imuBuffer.add(
                        floatArrayOf(
                            tRel,
                            lastAccel[0], lastAccel[1], lastAccel[2],
                            lastGyro[0], lastGyro[1], lastGyro[2]
                        )
                    )
                }
                readySample = if (nowMs - imuWindowStartMs >= IMU_WINDOW_MS && imuBuffer.size >= IMU_MIN_FRAMES) {
                    buildAndResetImuWindowLocked(nowMs)
                } else {
                    null
                }
            }
            if (readySample != null) {
                synchronized(imuLock) {
                    imuPending.add(readySample)
                    while (imuPending.size > 200) imuPending.removeAt(0)
                }
                ioExecutor.execute {
                    val batch = drainImuSamples()
                    if (batch.isNotEmpty()) {
                        appendSamples(batch)
                        notifyListenersIfChanged(force = true)
                    }
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private fun buildAndResetImuWindowLocked(nowMs: Long): PersonalTrainingSample? {
        if (imuBuffer.size < IMU_MIN_FRAMES) {
            imuBuffer.clear()
            imuWindowStartMs = 0L
            return null
        }
        val duration = (nowMs - imuWindowStartMs).coerceAtLeast(0L)
        if (duration < IMU_MIN_FLUSH_MS) {
            imuBuffer.clear()
            imuWindowStartMs = 0L
            return null
        }
        val dm = appContext?.resources?.displayMetrics
        val sw = dm?.widthPixels?.toFloat()?.takeIf { it > 0f } ?: 1080f
        val sh = dm?.heightPixels?.toFloat()?.takeIf { it > 0f } ?: 2340f
        imuCounter++
        val start = imuWindowStartMs
        val frames = imuBuffer.map { it.copyOf() }
        val lbl = imuLabel
        imuBuffer.clear()
        imuWindowStartMs = 0L
        return PersonalTrainingSample(
            sampleId = "imu_${start}_${imuCounter}",
            label = lbl,
            recordedAtMs = start,
            durationMs = duration,
            screenWidthPx = sw,
            screenHeightPx = sh,
            points = emptyList(),
            sampleType = PersonalTrainingSample.TYPE_IMU,
            imuPoints = frames
        )
    }

    private fun startImuRecorder(label: String) {
        val ctx = appContext ?: return
        val sm = ctx.getSystemService(SensorManager::class.java) ?: return
        synchronized(imuLock) {
            imuLabel = if (label == "right") "right" else "left"
            if (imuRunning) return
            val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
            val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            val ht = HandlerThread("grip-train-imu").apply { start() }
            val handler = Handler(ht.looper)
            imuBuffer.clear()
            imuWindowStartMs = 0L
            imuLastSampleMs = 0L
            hasAccel = false
            lastGyro.fill(0f)
            val ok = try {
                sm.registerListener(imuListener, accel, 40_000, handler)
            } catch (_: Throwable) {
                false
            }
            if (!ok) {
                try { sm.unregisterListener(imuListener) } catch (_: Throwable) {}
                ht.quitSafely()
                return
            }
            if (gyro != null) {
                try { sm.registerListener(imuListener, gyro, 40_000, handler) } catch (_: Throwable) {}
            }
            imuThread = ht
            imuRunning = true
        }
    }

    private fun stopImuRecorderAndFlush(): List<PersonalTrainingSample> {
        val ctx = appContext
        val sm = ctx?.getSystemService(SensorManager::class.java)
        val flushed: PersonalTrainingSample?
        val ht: HandlerThread?
        synchronized(imuLock) {
            val nowMs = SystemClock.elapsedRealtime()
            flushed = if (imuRunning) buildAndResetImuWindowLocked(nowMs) else null
            imuRunning = false
            ht = imuThread
            imuThread = null
            imuBuffer.clear()
            imuWindowStartMs = 0L
            imuLastSampleMs = 0L
        }
        if (sm != null) {
            try { sm.unregisterListener(imuListener) } catch (_: Throwable) {}
        }
        try { ht?.quitSafely() } catch (_: Throwable) {}
        val out = drainImuSamples().toMutableList()
        if (flushed != null) out.add(flushed)
        return out
    }

    private fun drainImuSamples(): List<PersonalTrainingSample> {
        synchronized(imuLock) {
            if (imuPending.isEmpty()) return emptyList()
            val out = ArrayList(imuPending)
            imuPending.clear()
            return out
        }
    }

    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            val appCtx = context.applicationContext ?: context
            appContext = appCtx
            storeFile = File(appCtx.filesDir, "personal_training_samples.jsonl")
            val p = PrefsRepository(appCtx)
            prefs = p
            // 安全默认：冷启动不自动恢复上次遗留的后台采集开关，必须由用户本次显式开启
            if (p.trainingCaptureEnabled) p.trainingCaptureEnabled = false
            initialized = true
        }
        // 磁盘加载放到 ioExecutor 串行执行，避免在 Application.onCreate 主线程解析大 JSONL 引发冷启动 ANR
        ioExecutor.execute {
            loadFromDiskSafely()
            notifyListenersIfChanged(force = true)
        }
        // 轮询线程独立于 ioExecutor：每次 tick 作为短任务提交，绝不阻塞导出/清空/改标签
        Thread({
            while (true) {
                try {
                    ioExecutor.submit { try { tick() } catch (_: Throwable) {} }.get()
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                }
                try {
                    Thread.sleep(900L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "grip-personal-train-ticker").apply { isDaemon = true }.start()
    }

    /** 用户在 UI 切换「开始/停止采集」时立即调用，免去等待 900ms 轮询延迟。 */
    fun onCaptureStateChanged(enabled: Boolean) {
        if (!initialized) return
        val label = if (prefs?.trainingCaptureLabel == "right") "right" else "left"
        if (enabled) {
            try {
                localRecorder.activeLabel = label
                startImuRecorder(label)
                ShizukuManager.ensureTouchMonitorRunningForTraining()
            } catch (t: Throwable) {
                android.util.Log.e("GripSense", "start training capture failed", t)
            }
        }
        ioExecutor.execute {
            try {
                tick()
            } catch (_: Throwable) {
            }
            notifyListenersIfChanged(force = true)
        }
    }

    /** 用户在采集中切换左手/右手标签时，立即结算当前 IMU 窗口并切换新标签，防止串标。 */
    fun onLabelChanged(newLabel: String) {
        val label = if (newLabel == "right") "right" else "left"
        if (prefs?.trainingCaptureEnabled == true) {
            localRecorder.activeLabel = label
        }
        val flushed: PersonalTrainingSample?
        synchronized(imuLock) {
            flushed = if (imuRunning && imuLabel != label) {
                buildAndResetImuWindowLocked(SystemClock.elapsedRealtime())
            } else {
                null
            }
            imuLabel = label
        }
        if (flushed != null) {
            ioExecutor.execute {
                appendSamples(listOf(flushed))
                notifyListenersIfChanged(force = true)
            }
        }
    }

    /** 供主进程 Activity.dispatchTouchEvent 直接投喂原始触点（始终生效，不再被 Shizuku 状态误屏蔽）。 */
    fun onUiTouchPoints(points: List<RawTouchPoint>, nowMs: Long, screenW: Float, screenH: Float) {
        try {
            if (!initialized) return
            val p = prefs ?: return
            if (!p.trainingCaptureEnabled) return
            val label = if (p.trainingCaptureLabel == "right") "right" else "left"
            localRecorder.activeLabel = label
            localRecorder.onFrame(points, nowMs, screenW, screenH)
        } catch (t: Throwable) {
            android.util.Log.e("GripSense", "record training touch failed", t)
        }
    }

    private fun tick() {
        val p = prefs ?: return
        val enabled = p.trainingCaptureEnabled
        val rawLabel = p.trainingCaptureLabel
        val label = if (rawLabel == "right") "right" else "left"

        // 若上次清空时远端掉线，先补清远端残留，防止 Shizuku 恢复后旧样本被重新拉回
        if (remoteClearPending) {
            val cleared = try {
                ShizukuManager.syncExchangeTrainingData("{\"enabled\":false,\"clearPending\":true,\"label\":\"$label\"}")
            } catch (_: Throwable) {
                null
            }
            if (cleared != null) remoteClearPending = false
        }

        if (enabled) {
            startImuRecorder(label)
            val imuBatch = drainImuSamples()
            if (imuBatch.isNotEmpty()) appendSamples(imuBatch)

            // 本地 UI 轨迹始终收集（永不因 Shizuku 探针无数据而被屏蔽）
            localRecorder.activeLabel = label
            localRecorder.expireStale(SystemClock.elapsedRealtime())
            val localBatch = localRecorder.drainSamples(500)
            if (localBatch.isNotEmpty()) appendSamples(localBatch)

            // 仅当远端全局触控探针真正处于运行态时才拉取跨 App 轨迹并标记 shizuku_global
            val remoteRunning = ShizukuManager.isRemoteTouchMonitorRunning()
            val cfg = "{\"enabled\":true,\"label\":\"$label\"}"
            val firstBatch = if (remoteRunning) {
                try {
                    ShizukuManager.syncExchangeTrainingData(cfg)
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }

            if (remoteRunning && firstBatch != null) {
                shizukuFailStreak = 0
                activeChannel = "shizuku_global"
                appendRemoteBatch(firstBatch)
                var batch: List<String> = firstBatch
                var rounds = 1
                while (batch.size >= PULL_BATCH_SIZE && rounds < MAX_PULL_ROUNDS_PER_TICK) {
                    val next: List<String> = (try {
                        ShizukuManager.syncExchangeTrainingData(cfg)
                    } catch (_: Throwable) {
                        null
                    }) ?: break
                    appendRemoteBatch(next)
                    batch = next
                    rounds++
                }
            } else {
                shizukuFailStreak++
                activeChannel = "local_ui"
            }
            wasRecording = true
            notifyListenersIfChanged(force = false)
        } else if (wasRecording) {
            activeChannel = "none"
            shizukuFailStreak = 0
            localRecorder.activeLabel = null
            val imuTail = stopImuRecorderAndFlush()
            if (imuTail.isNotEmpty()) appendSamples(imuTail)
            val localTail = localRecorder.flushAndDrain()
            if (localTail.isNotEmpty()) appendSamples(localTail)
            // 远端结算活动轨迹并循环排空直到尾部不足一批
            val cfgStop = "{\"enabled\":false,\"label\":\"$label\"}"
            var rounds = 0
            while (rounds < 30) {
                rounds++
                val tail: List<String> = (try {
                    ShizukuManager.syncExchangeTrainingData(cfgStop)
                } catch (_: Throwable) {
                    null
                }) ?: break
                appendRemoteBatch(tail)
                if (tail.size < PULL_BATCH_SIZE) break
                Thread.sleep(30L)
            }
            wasRecording = false
            notifyListenersIfChanged(force = true)
        } else if (imuRunning) {
            val imuTail = stopImuRecorderAndFlush()
            if (imuTail.isNotEmpty()) {
                appendSamples(imuTail)
                notifyListenersIfChanged(force = true)
            }
        }
    }

    private fun appendRemoteBatch(raw: List<String>) {
        if (raw.isEmpty()) return
        val parsed = raw.mapNotNull { PersonalTrainingSample.fromJson(it) }
        if (parsed.isNotEmpty()) appendSamples(parsed)
    }

    private fun appendSamples(incoming: List<PersonalTrainingSample>) {
        var needCompact = false
        val toAppend: List<PersonalTrainingSample>
        synchronized(lock) {
            if (incoming.isEmpty()) return
            val existingIds = allSamples.mapTo(HashSet()) { it.sampleId }
            val fresh = ArrayList<PersonalTrainingSample>(incoming.size)
            for (s in incoming) {
                if (s.sampleId in existingIds) continue
                // 本地与 Shizuku 全局通道可能对同一笔滑动各产一条：同为 touch、同标签且起始时间差 <= 180ms 视为重复
                if (s.sampleType == PersonalTrainingSample.TYPE_TOUCH) {
                    val dup = isDuplicateTouchStrokeLocked(s)
                    if (dup) continue
                }
                existingIds.add(s.sampleId)
                allSamples.add(s)
                fresh.add(s)
            }
            if (fresh.isEmpty()) return
            toAppend = fresh
            if (allSamples.size > MAX_STORED_SAMPLES) {
                val drop = allSamples.size - MAX_STORED_SAMPLES
                repeat(drop) { allSamples.removeAt(0) }
                needCompact = true
            }
        }
        appendToDisk(toAppend)
        if (needCompact) writeSnapshotToDiskNow()
    }

    private fun isDuplicateTouchStrokeLocked(candidate: PersonalTrainingSample): Boolean {
        val checkStart = (allSamples.size - 32).coerceAtLeast(0)
        for (i in allSamples.size - 1 downTo checkStart) {
            val prev = allSamples[i]
            if (prev.sampleType != PersonalTrainingSample.TYPE_TOUCH) continue
            if (prev.label != candidate.label) continue
            if (abs(prev.recordedAtMs - candidate.recordedAtMs) <= 180L) return true
        }
        return false
    }

    /** 仅在 ioExecutor 上调用。 */
    private fun appendToDisk(items: List<PersonalTrainingSample>) {
        val f = storeFile ?: return
        synchronized(fileLock) {
            try {
                f.parentFile?.mkdirs()
                FileOutputStream(f, true).use { out ->
                    for (s in items) {
                        out.write((s.toJson() + "\n").toByteArray(Charsets.UTF_8))
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** 仅在 ioExecutor 上调用；快照在写入时刻截取，保证与串行追加顺序严格一致。 */
    private fun writeSnapshotToDiskNow() {
        val f = storeFile ?: return
        val snapshot = synchronized(lock) { allSamples.toList() }
        synchronized(fileLock) {
            try {
                f.parentFile?.mkdirs()
                val tmp = File(f.parentFile, f.name + ".tmp")
                FileOutputStream(tmp, false).use { out ->
                    for (s in snapshot) {
                        out.write((s.toJson() + "\n").toByteArray(Charsets.UTF_8))
                    }
                }
                if (!tmp.renameTo(f)) {
                    f.writeText("", Charsets.UTF_8)
                    FileOutputStream(f, false).use { out ->
                        for (s in snapshot) {
                            out.write((s.toJson() + "\n").toByteArray(Charsets.UTF_8))
                        }
                    }
                    tmp.delete()
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun rewriteDiskAsync() {
        ioExecutor.execute { writeSnapshotToDiskNow() }
    }

    /** 在 ioExecutor 上执行：后台读文件 + 合并去重 + 超量/脏行一次性压缩。 */
    private fun loadFromDiskSafely() {
        val versionAtStart = synchronized(lock) { dataVersion }
        val f = storeFile ?: return
        if (!f.exists()) return
        val loaded = ArrayList<PersonalTrainingSample>()
        val seen = HashSet<String>()
        var badLines = 0
        try {
            f.forEachLine(Charsets.UTF_8) { line ->
                if (line.isNotBlank()) {
                    val s = PersonalTrainingSample.fromJson(line)
                    if (s != null && seen.add(s.sampleId)) loaded.add(s) else badLines++
                }
            }
        } catch (_: Throwable) {
        }
        var needCompact = badLines > 0
        synchronized(lock) {
            if (dataVersion != versionAtStart) return
            val existingIds = allSamples.mapTo(HashSet()) { it.sampleId }
            for (s in loaded) {
                if (s.sampleId !in existingIds) {
                    allSamples.add(s)
                    existingIds.add(s.sampleId)
                }
            }
            if (allSamples.size > MAX_STORED_SAMPLES) {
                val drop = allSamples.size - MAX_STORED_SAMPLES
                repeat(drop) { allSamples.removeAt(0) }
                needCompact = true
            }
        }
        if (needCompact) writeSnapshotToDiskNow()
    }

    fun summaryCounts(): Triple<Int, Int, Int> = synchronized(lock) {
        var l = 0
        var r = 0
        for (s in allSamples) {
            if (s.label == "left") l++ else r++
        }
        Triple(allSamples.size, l, r)
    }

    /** 返回最近 limit 条（最新在前）供列表展示。 */
    fun recentSamples(limit: Int = 10): List<PersonalTrainingSample> = synchronized(lock) {
        val n = minOf(limit, allSamples.size)
        val out = ArrayList<PersonalTrainingSample>(n)
        for (i in 0 until n) out.add(allSamples[allSamples.size - 1 - i])
        out
    }

    fun relabel(sampleId: String, newLabel: String) {
        if (newLabel != "left" && newLabel != "right") return
        synchronized(lock) {
            val idx = allSamples.indexOfFirst { it.sampleId == sampleId }
            if (idx < 0 || allSamples[idx].label == newLabel) return
            allSamples[idx] = allSamples[idx].copy(label = newLabel)
        }
        rewriteDiskAsync()
        notifyListeners()
    }

    fun deleteSample(sampleId: String) {
        synchronized(lock) {
            allSamples.removeAll { it.sampleId == sampleId }
        }
        rewriteDiskAsync()
        notifyListeners()
    }

    fun clearAll() {
        synchronized(lock) {
            allSamples.clear()
            dataVersion++
        }
        localRecorder.clearAll()
        synchronized(imuLock) {
            imuBuffer.clear()
            imuPending.clear()
            imuWindowStartMs = 0L
        }
        remoteClearPending = true
        ioExecutor.execute {
            val f = storeFile
            if (f != null) {
                synchronized(fileLock) {
                    try { f.delete() } catch (_: Throwable) {}
                    try {
                        val tmp = File(f.parentFile, f.name + ".tmp")
                        if (tmp.exists()) tmp.delete()
                    } catch (_: Throwable) {}
                }
            }
            val ok = try {
                ShizukuManager.syncExchangeTrainingData("{\"enabled\":false,\"clearPending\":true,\"label\":\"left\"}") != null
            } catch (_: Throwable) {
                false
            }
            if (ok) remoteClearPending = false
            notifyListenersIfChanged(force = true)
        }
        notifyListeners()
    }

    fun addListener(cb: () -> Unit) {
        listeners.add(cb)
    }

    fun removeListener(cb: () -> Unit) {
        listeners.remove(cb)
    }

    private fun notifyListeners() {
        mainHandler.post {
            for (cb in listeners) {
                try { cb() } catch (_: Throwable) {}
            }
        }
    }

    /** 只在样本总数、通道或开关状态真的变化时才通知 UI，避免每 0.9s 全量重建列表导致点击丢靶。 */
    private fun notifyListenersIfChanged(force: Boolean) {
        val total = synchronized(lock) { allSamples.size }
        val enabled = prefs?.trainingCaptureEnabled ?: false
        val label = prefs?.trainingCaptureLabel ?: "left"
        val sig = "$total:$activeChannel:$enabled:$label"
        if (!force && sig == lastNotifySig) return
        lastNotifySig = sig
        notifyListeners()
    }

    /** 导出前把本地触控、IMU 传感器、远端 Shizuku 积压样本全部收齐，确保刚采的数据不缺席。 */
    private fun collectAllPendingBeforeExportLockedOnIo() {
        val imuFlushed: PersonalTrainingSample?
        synchronized(imuLock) {
            imuFlushed = if (imuRunning) buildAndResetImuWindowLocked(SystemClock.elapsedRealtime()) else null
        }
        val imuBatch = drainImuSamples().toMutableList()
        if (imuFlushed != null) imuBatch.add(imuFlushed)
        if (imuBatch.isNotEmpty()) appendSamples(imuBatch)

        val local = localRecorder.flushAndDrain()
        if (local.isNotEmpty()) appendSamples(local)

        val p = prefs
        if (p != null && p.trainingCaptureEnabled && ShizukuManager.isRemoteTouchMonitorRunning()) {
            val label = if (p.trainingCaptureLabel == "right") "right" else "left"
            val cfg = "{\"enabled\":true,\"label\":\"$label\"}"
            var rounds = 0
            while (rounds < 4) {
                rounds++
                val batch: List<String> = (try {
                    ShizukuManager.syncExchangeTrainingData(cfg)
                } catch (_: Throwable) {
                    null
                }) ?: break
                appendRemoteBatch(batch)
                if (batch.size < PULL_BATCH_SIZE) break
            }
        }
    }

    private fun formatSamples(snapshot: List<PersonalTrainingSample>, format: String): String {
        return if (format == "csv") {
            PersonalTrainingSample.toCsv(snapshot)
        } else {
            buildString {
                for (s in snapshot) {
                    append(s.toJson()).append('\n')
                }
            }
        }
    }

    /** 通过 SAF 导出到用户选择的 uri。format: "jsonl" 或 "csv"。 */
    fun exportToUri(context: Context, uri: Uri, format: String, onDone: (Boolean, Int) -> Unit) {
        val appCtx = context.applicationContext ?: context
        ioExecutor.execute {
            collectAllPendingBeforeExportLockedOnIo()
            val snapshot = synchronized(lock) { allSamples.toList() }
            if (snapshot.isEmpty()) {
                mainHandler.post { onDone(true, 0) }
                return@execute
            }
            val ok = try {
                val text = formatSamples(snapshot, format)
                val stream = try {
                    appCtx.contentResolver.openOutputStream(uri, "wt")
                } catch (_: Throwable) {
                    null
                } ?: appCtx.contentResolver.openOutputStream(uri)
                ?: throw java.io.IOException("Cannot open output stream")
                stream.use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                true
            } catch (_: Throwable) {
                false
            }
            mainHandler.post { onDone(ok, snapshot.size) }
        }
    }

    /** 直接导出到本地文件（供邮件附件发送或系统文件选择器不可用时的兜底保存）。 */
    fun exportToFile(file: File, format: String, onDone: (Boolean, Int) -> Unit) {
        ioExecutor.execute {
            collectAllPendingBeforeExportLockedOnIo()
            val snapshot = synchronized(lock) { allSamples.toList() }
            if (snapshot.isEmpty()) {
                mainHandler.post { onDone(true, 0) }
                return@execute
            }
            val ok = try {
                file.parentFile?.mkdirs()
                val text = formatSamples(snapshot, format)
                FileOutputStream(file, false).use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                true
            } catch (_: Throwable) {
                false
            }
            mainHandler.post { onDone(ok, snapshot.size) }
        }
    }

    fun defaultExportFileName(format: String): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val ext = if (format == "csv") "csv" else "jsonl"
        return "gripsense_personal_$ts.$ext"
    }
}
