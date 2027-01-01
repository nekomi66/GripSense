package com.gripsense.caller.data

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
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

/**
 * 个人训练数据管理器（仅在 App 主进程运行）。
 *
 * 线程与磁盘一致性约定：
 * - 所有磁盘读取、追加、重写、删除都只发生在同一个单线程 ioExecutor 上，且重写快照在任务执行时才截取，杜绝主线程旧快照覆盖新追加数据；
 * - 内存 allSamples 的读写统一经 lock 保护；clearAll 通过 dataVersion 使正在后台读取的旧磁盘快照失效；
 * - 远端 Shizuku 单批最多返回 24 条（与 GripUserService 对应），每轮 tick 最多拉 6 批，兼顾吞吐与 Binder 1MB 事务上限。
 */
object PersonalTrainingManager {

    private const val MAX_STORED_SAMPLES = 20_000
    private const val PULL_BATCH_SIZE = 24
    private const val MAX_PULL_ROUNDS_PER_TICK = 6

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

    /** 当前正在生效的采集通道说明（供 UI 显示）：shizuku_global / local_ui / none。 */
    @Volatile
    var activeChannel: String = "none"
        private set

    private var storeFile: File? = null
    private var prefs: PrefsRepository? = null

    /** 清空时若远端暂不可达，置 true 并在后续 tick 重试 clearPending，直到远端确认。 */
    @Volatile
    private var remoteClearPending = false

    /** 以下三个状态只在单线程 ioExecutor 上访问，无需额外同步。 */
    private var shizukuFailStreak = 0
    private var lastNotifySig: String = ""

    /** 受 lock 保护，每次 clearAll 自增，防止后台磁盘加载覆盖刚执行的清空操作。 */
    private var dataVersion = 0L

    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            val appCtx = context.applicationContext ?: context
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
        // 轮询线程独立于 ioExecutor：旧实现把死循环放进单线程 ioExecutor，导致导出/清空/改标签等任务永远排不上队，
        // 用户点击导出后回调不触发、界面无响应最终被系统杀掉。现在每次 tick 作为短任务提交到 ioExecutor 串行执行。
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

    /** 供主进程 Activity.dispatchTouchEvent 直接投喂原始触点（保证未连 Shizuku 时也能在本页面划屏采集）。 */
    fun onUiTouchPoints(points: List<RawTouchPoint>, nowMs: Long, screenW: Float, screenH: Float) {
        if (!initialized) return
        val p = prefs ?: return
        if (!p.trainingCaptureEnabled) return
        if (activeChannel == "shizuku_global") return
        localRecorder.activeLabel = p.trainingCaptureLabel
        localRecorder.onFrame(points, nowMs, screenW, screenH)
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
            val cfg = "{\"enabled\":true,\"label\":\"$label\"}"
            val firstBatch = try {
                ShizukuManager.syncExchangeTrainingData(cfg)
            } catch (_: Throwable) {
                null
            }
            if (firstBatch != null) {
                shizukuFailStreak = 0
                activeChannel = "shizuku_global"
                // 切回全局通道时把本地已结算样本收走、丢弃本地未结算活动轨迹（全局流已包含同一触点，避免重复）
                val localSettled = localRecorder.drainSamples(1000)
                if (localSettled.isNotEmpty()) appendSamples(localSettled)
                localRecorder.clearAll()
                localRecorder.activeLabel = null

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
                if (activeChannel == "shizuku_global" && shizukuFailStreak < 3) {
                    // 偶发一次 Binder 抖动不立即切本地，避免本地与远端双通道同时录同一手指
                    localRecorder.activeLabel = null
                } else {
                    if (activeChannel == "shizuku_global") {
                        localRecorder.clearAll()
                    }
                    activeChannel = "local_ui"
                    localRecorder.activeLabel = label
                    localRecorder.expireStale(android.os.SystemClock.elapsedRealtime())
                    val local = localRecorder.drainSamples(500)
                    if (local.isNotEmpty()) appendSamples(local)
                }
            }
            wasRecording = true
            notifyListenersIfChanged(force = false)
        } else if (wasRecording) {
            activeChannel = "none"
            shizukuFailStreak = 0
            localRecorder.activeLabel = null
            val localTail = localRecorder.flushAndDrain()
            if (localTail.isNotEmpty()) appendSamples(localTail)
            // 远端结算活动轨迹并循环排空直到尾部不足一批（单批 24 条体积小，不会撑爆 Binder 缓冲区）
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
            val fresh = incoming.filter { it.sampleId !in existingIds }
            if (fresh.isEmpty()) return
            toAppend = fresh
            allSamples.addAll(fresh)
            if (allSamples.size > MAX_STORED_SAMPLES) {
                val drop = allSamples.size - MAX_STORED_SAMPLES
                repeat(drop) { allSamples.removeAt(0) }
                needCompact = true
            }
        }
        appendToDisk(toAppend)
        if (needCompact) writeSnapshotToDiskNow()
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
                // Linux/Android 上 renameTo 对已存在目标是原子替换，无需先 delete 目标文件（避免删后崩进程丢档）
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
            if (dataVersion != versionAtStart) {
                // 读取期间用户执行了清空，丢弃本次旧磁盘快照
                return
            }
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

    /**
     * 通过 SAF 导出到用户选择的 uri。format: "jsonl" 或 "csv"。
     * 导出前会把本地已结算样本和远端最近刚结算的积压批次尽量收进来，保证刚采集的数据不缺席。
     */
    fun exportToUri(context: Context, uri: Uri, format: String, onDone: (Boolean, Int) -> Unit) {
        val appCtx = context.applicationContext ?: context
        ioExecutor.execute {
            val local = localRecorder.drainSamples(2000)
            if (local.isNotEmpty()) appendSamples(local)
            val p = prefs
            if (p != null && p.trainingCaptureEnabled && activeChannel == "shizuku_global") {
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
            val snapshot = synchronized(lock) { allSamples.toList() }
            val ok = try {
                val text = if (format == "csv") {
                    PersonalTrainingSample.toCsv(snapshot)
                } else {
                    buildString {
                        for (s in snapshot) {
                            append(s.toJson()).append('\n')
                        }
                    }
                }
                // mode "wt" 明确截断目标文件，不支持 wt 的 provider 回退默认 "w"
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

    fun defaultExportFileName(format: String): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val ext = if (format == "csv") "csv" else "jsonl"
        return "gripsense_personal_$ts.$ext"
    }
}
