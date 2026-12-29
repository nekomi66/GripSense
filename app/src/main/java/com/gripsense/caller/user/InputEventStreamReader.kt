package com.gripsense.caller.user

import android.os.SystemClock
import com.gripsense.caller.engine.RawTouchPoint
import com.gripsense.caller.engine.TouchFeatureExtractor
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * /dev/input/event* 原始二进制读取器（运行于 Shizuku UID 2000 独立进程）。
 *
 * 关键工程保障：
 * 1. 多候选触控节点按评分从高到低逐个「真实打开」FileInputStream——
 *    避免 File.canRead() 在 SELinux 下误判导致只试一个节点就放弃；华为 input_mt_wrapper 与物理触控 IC 节点均兼容。
 * 2. 24/16 字节 input_event 步长在流开始解析前一次性预检确定，解析中绝不切换步长，防止永久错位。
 * 3. 防幽灵手指与面积残留：
 *    - 同 slot 新 TRACKING_ID 到达时先清旧 major/orientation，防上一指接触面积污染下一指掌肉判定；
 *    - BTN_TOUCH 抬起(0) 但驱动漏发 TRACKING_ID=-1 且该 slot 本帧无 MT 更新时，在 SYN_REPORT 清空残留 active 槽位；
 *    - 协议 B（SLOT/TRACKING_ID）与协议 A（SYN_MT_REPORT）及单点 ABS_X/ABS_Y 全覆盖。
 * 4. 坐标量程自修正：仅在原始值超出标称范围时向外扩展 min/max，绝不因用户只点半边屏而错误缩放量程。
 */
class InputEventStreamReader(
    private val extractor: TouchFeatureExtractor,
    private val onSnapshotReady: (String) -> Unit
) {

    private data class DeviceSpec(
        val path: String,
        val name: String,
        val minX: Int,
        val maxX: Int,
        val minY: Int,
        val maxY: Int,
        val hasMtPosition: Boolean,
        val hasMtSlot: Boolean,
        val isFallbackRange: Boolean = false
    )

    private class SlotState {
        var active: Boolean = false
        var trackingId: Int = -1
        var rawX: Int = 0
        var rawY: Int = 0
        var major: Int = 0
        var orientation: Int = 0
    }

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var inputStream: FileInputStream? = null

    private var workerThread: Thread? = null

    @Volatile
    var statusMessage: String = "触控探针未启动"
        private set

    @Volatile
    var touchNodePath: String = ""
        private set

    fun isRunning(): Boolean = running

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        stopInternal(resetStatus = false)

        val candidates = discoverTouchDevices()
        if (candidates.isEmpty()) {
            statusMessage = "未找到可读取触摸屏节点（可能 SELinux 限制）· 已自动降级纯 IMU"
            return false
        }

        var lastError: String? = null
        for (device in candidates) {
            try {
                val stream = FileInputStream(device.path)
                inputStream = stream
                touchNodePath = device.path
                running = true
                statusMessage = "触控流监听中：${device.path}（${device.name}）· 本地特征解析"

                val t = Thread({ readLoop(stream, device) }, "grip-event-reader")
                t.isDaemon = true
                workerThread = t
                t.start()
                return true
            } catch (se: SecurityException) {
                lastError = "SELinux拒绝:${device.name}"
                continue
            } catch (t: Throwable) {
                lastError = "${device.name}:${t.javaClass.simpleName}"
                continue
            }
        }

        running = false
        inputStream = null
        statusMessage = "所有候选触控节点打开失败（${lastError ?: "无权限"}）· 已自动降级纯 IMU"
        return false
    }

    @Synchronized
    fun stop() {
        stopInternal(resetStatus = true)
    }

    private fun stopInternal(resetStatus: Boolean) {
        running = false
        val stream = inputStream
        inputStream = null
        try {
            stream?.close()
        } catch (_: IOException) {
        }
        val t = workerThread
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(500L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        workerThread = null
        if (resetStatus && statusMessage.startsWith("触控流监听中")) {
            statusMessage = "触控流已停止（息屏/待机零监听）"
        }
    }

    private fun readLoop(stream: FileInputStream, device: DeviceSpec) {
        val slots = Array(16) { SlotState() }
        val slotUpdatedInFrame = BooleanArray(16)
        val slotNewTrackingInFrame = BooleanArray(16)
        val slotDeactivatedInFrame = BooleanArray(16)
        var btnTouchReleasedThisFrame = false
        var currentSlot = 0

        // 协议 A / 单点临时变量
        val protocolAPoints = ArrayList<RawTouchPoint>(4)
        var protoAX: Int? = null
        var protoAY: Int? = null
        var protoAMajor: Int = 0
        var protoATrackId: Int = 1
        var protoAExplicitTrackId: Int? = null
        var protoAHadContacts: Boolean = false
        var btnTouchPressed: Boolean = false
        var sawBtnTouch: Boolean = false
        var droppingUntilSync: Boolean = false

        var structSize: Int = if (is64BitArch()) 24 else 16
        var layoutChecked: Boolean = false

        val carry = ByteArray(64)
        var carryLen = 0
        val readBuf = ByteArray(24 * 64)
        val combined = ByteArray(readBuf.size + 64)

        val minX = device.minX
        var maxX = device.maxX
        val minY = device.minY
        var maxY = device.maxY

        try {
            while (running && stream === inputStream) {
                val n = try {
                    stream.read(readBuf)
                } catch (_: IOException) {
                    -1
                }
                if (n <= 0) break

                System.arraycopy(carry, 0, combined, 0, carryLen)
                System.arraycopy(readBuf, 0, combined, carryLen, n)
                val total = carryLen + n

                if (!layoutChecked && total >= 24 * 4) {
                    structSize = decideStructSize(combined, total, structSize)
                    layoutChecked = true
                }

                var offset = 0
                var frameTimestamp = SystemClock.elapsedRealtime()

                while (offset + structSize <= total) {
                    val type: Int
                    val code: Int
                    val value: Int
                    if (structSize == 24) {
                        type = u16(combined, offset + 16)
                        code = u16(combined, offset + 18)
                        value = i32(combined, offset + 20)
                    } else {
                        type = u16(combined, offset + 8)
                        code = u16(combined, offset + 10)
                        value = i32(combined, offset + 12)
                    }
                    offset += structSize

                    if (type == 0 && code == 3) { // SYN_DROPPED：清空所有槽位并丢弃到下一 SYN_REPORT
                        droppingUntilSync = true
                        for (s in slots.indices) {
                            slots[s].active = false
                            slots[s].trackingId = -1
                            slots[s].major = 0
                            slots[s].orientation = 0
                        }
                        protocolAPoints.clear()
                        protoAX = null
                        protoAY = null
                        protoAMajor = 0
                        protoAExplicitTrackId = null
                        java.util.Arrays.fill(slotUpdatedInFrame, false)
                        java.util.Arrays.fill(slotNewTrackingInFrame, false)
                        java.util.Arrays.fill(slotDeactivatedInFrame, false)
                        btnTouchReleasedThisFrame = false
                        continue
                    }

                    if (droppingUntilSync) {
                        if (type == 0 && code == 0) {
                            droppingUntilSync = false
                            extractor.onTouchFrame(emptyList(), SystemClock.elapsedRealtime())
                        }
                        continue
                    }

                    when (type) {
                        0 -> { // EV_SYN
                            when (code) {
                                2 -> { // SYN_MT_REPORT（协议 A 单指边界）
                                    if (!device.hasMtSlot) {
                                        val rx = protoAX
                                        val ry = protoAY
                                        if (rx != null && ry != null && (btnTouchPressed || !sawBtnTouch)) {
                                            val slotIdx = protocolAPoints.size.coerceAtMost(15)
                                            protocolAPoints.add(
                                                RawTouchPoint(
                                                    slot = slotIdx,
                                                    trackingId = protoAExplicitTrackId ?: (protoATrackId + slotIdx),
                                                    xNorm = normalize(rx, minX, maxX),
                                                    yNorm = normalize(ry, minY, maxY),
                                                    major = protoAMajor,
                                                    orientation = 0
                                                )
                                            )
                                        }
                                    }
                                    protoAX = null
                                    protoAY = null
                                    protoAMajor = 0
                                    protoAExplicitTrackId = null
                                }

                                0 -> { // SYN_REPORT：提交一帧完整触点
                                    frameTimestamp = SystemClock.elapsedRealtime()

                                    // 防幽灵手指：
                                    // (a) 本帧 BTN_TOUCH 抬起且没有任何 slot 被显式置 TRACKING_ID=-1 →
                                    //     凡本帧未收到「新 TRACKING_ID」的槽位一律视为已抬起（兼容 BTN_TOUCH 与坐标同帧到达的驱动）；
                                    // (b) BTN_TOUCH 已松开且非本帧新按下、且无任何 slot 更新 → 同样清理。
                                    if (device.hasMtSlot) {
                                        if (btnTouchReleasedThisFrame) {
                                            var anyDeactivated = false
                                            for (s in slots.indices) if (slotDeactivatedInFrame[s]) { anyDeactivated = true; break }
                                            if (!anyDeactivated) {
                                                for (s in slots.indices) {
                                                    if (!slotNewTrackingInFrame[s]) {
                                                        slots[s].active = false
                                                        slots[s].trackingId = -1
                                                    }
                                                }
                                            }
                                        } else if (sawBtnTouch && !btnTouchPressed) {
                                            var anyUpdate = false
                                            for (s in slots.indices) if (slotUpdatedInFrame[s]) { anyUpdate = true; break }
                                            if (!anyUpdate) {
                                                for (s in slots.indices) {
                                                    slots[s].active = false
                                                    slots[s].trackingId = -1
                                                }
                                            }
                                        }
                                    }

                                    val batch = ArrayList<RawTouchPoint>(8)
                                    when {
                                        device.hasMtSlot -> {
                                            for (s in slots.indices) {
                                                val st = slots[s]
                                                if (st.active && st.trackingId >= 0) {
                                                    batch.add(
                                                        RawTouchPoint(
                                                            slot = s,
                                                            trackingId = st.trackingId,
                                                            xNorm = normalize(st.rawX, minX, maxX),
                                                            yNorm = normalize(st.rawY, minY, maxY),
                                                            major = st.major,
                                                            orientation = st.orientation
                                                        )
                                                    )
                                                }
                                            }
                                        }

                                        protocolAPoints.isNotEmpty() -> batch.addAll(protocolAPoints)

                                        else -> {
                                            val rx = protoAX
                                            val ry = protoAY
                                            val touchOk = btnTouchPressed || !sawBtnTouch
                                            if (rx != null && ry != null && touchOk) {
                                                batch.add(
                                                    RawTouchPoint(
                                                        slot = 0,
                                                        trackingId = protoAExplicitTrackId ?: protoATrackId,
                                                        xNorm = normalize(rx, minX, maxX),
                                                        yNorm = normalize(ry, minY, maxY),
                                                        major = protoAMajor,
                                                        orientation = 0
                                                    )
                                                )
                                            }
                                        }
                                    }

                                    if (!device.hasMtSlot) {
                                        if (batch.isNotEmpty()) {
                                            protoAHadContacts = true
                                        } else if (protoAHadContacts) {
                                            protoATrackId += 16
                                            protoAHadContacts = false
                                        }
                                    }

                                    protocolAPoints.clear()
                                    protoAX = null
                                    protoAY = null
                                    protoAMajor = 0
                                    protoAExplicitTrackId = null
                                    java.util.Arrays.fill(slotUpdatedInFrame, false)
                                    java.util.Arrays.fill(slotNewTrackingInFrame, false)
                                    java.util.Arrays.fill(slotDeactivatedInFrame, false)
                                    btnTouchReleasedThisFrame = false

                                    extractor.onTouchFrame(batch, frameTimestamp)
                                    if (extractor.consumePushDirty(frameTimestamp)) {
                                        onSnapshotReady("touch_dirty")
                                    }
                                }
                            }
                        }

                        3 -> { // EV_ABS
                            when {
                                code == 0x2f -> { // ABS_MT_SLOT
                                    currentSlot = value.coerceIn(0, slots.lastIndex)
                                }

                                device.hasMtPosition && code == 0x39 -> { // ABS_MT_TRACKING_ID
                                    val targetSlot = if (device.hasMtSlot) currentSlot else 0
                                    val st = slots[targetSlot]
                                    slotUpdatedInFrame[targetSlot] = true
                                    if (value < 0) {
                                        st.active = false
                                        st.trackingId = -1
                                        slotDeactivatedInFrame[targetSlot] = true
                                        protoAExplicitTrackId = null
                                    } else {
                                        if (st.trackingId != value) {
                                            st.major = 0
                                            st.orientation = 0
                                        }
                                        st.active = true
                                        st.trackingId = value
                                        slotNewTrackingInFrame[targetSlot] = true
                                        protoAExplicitTrackId = value
                                    }
                                }

                                device.hasMtPosition && isMtCoordCode(code) -> {
                                    val targetSlot = if (device.hasMtSlot) currentSlot else 0
                                    val st = slots[targetSlot]
                                    slotUpdatedInFrame[targetSlot] = true
                                    when (code) {
                                        0x35 -> if (device.isFallbackRange) {
                                            if (value in minX..65535) {
                                                if (value > maxX) maxX = value
                                                st.rawX = value
                                                protoAX = value
                                            }
                                        } else if (value >= minX - (maxX - minX) * 0.03 && value <= maxX + (maxX - minX) * 0.03) {
                                            val clamped = value.coerceIn(minX, maxX)
                                            st.rawX = clamped
                                            protoAX = clamped
                                        }

                                        0x36 -> if (device.isFallbackRange) {
                                            if (value in minY..65535) {
                                                if (value > maxY) maxY = value
                                                st.rawY = value
                                                protoAY = value
                                            }
                                        } else if (value >= minY - (maxY - minY) * 0.03 && value <= maxY + (maxY - minY) * 0.03) {
                                            val clamped = value.coerceIn(minY, maxY)
                                            st.rawY = clamped
                                            protoAY = clamped
                                        }

                                        0x30 -> { st.major = value; protoAMajor = value }
                                        0x34 -> st.orientation = value
                                    }
                                }

                                code == 0x00 || code == 0x35 -> { // ABS_X 兜底
                                    if (device.isFallbackRange && value in minX..65535 && value > maxX) {
                                        maxX = value
                                    }
                                    protoAX = value
                                    if (!device.hasMtPosition) legacySlotUpdate(slots, value, null)
                                }

                                code == 0x01 || code == 0x36 -> { // ABS_Y 兜底
                                    if (device.isFallbackRange && value in minY..65535 && value > maxY) {
                                        maxY = value
                                    }
                                    protoAY = value
                                    if (!device.hasMtPosition) legacySlotUpdate(slots, null, value)
                                }
                            }
                        }

                        1 -> { // EV_KEY
                            if (code == 0x14a) { // BTN_TOUCH
                                sawBtnTouch = true
                                val wasPressed = btnTouchPressed
                                if (value == 0) btnTouchReleasedThisFrame = true
                                btnTouchPressed = value != 0
                                if (!wasPressed && btnTouchPressed && !device.hasMtSlot) {
                                    protoATrackId += 16
                                    protoAHadContacts = false
                                }
                                if (value == 0) {
                                    protocolAPoints.clear()
                                    if (!device.hasMtPosition) {
                                        protoAX = null
                                        protoAY = null
                                    }
                                }
                            }
                        }
                    }
                }

                val remaining = total - offset
                if (remaining > 0) {
                    System.arraycopy(combined, offset, carry, 0, remaining)
                }
                carryLen = remaining.coerceAtMost(carry.size)
            }
        } catch (_: Throwable) {
            // 主动 close 触发退出属于正常停止路径
        } finally {
            try {
                stream.close()
            } catch (_: IOException) {
            }
            if (stream === inputStream) {
                inputStream = null
                running = false
                if (!statusMessage.contains("降级")) {
                    statusMessage = "触控流已停止（$touchNodePath）"
                }
            }
        }
    }

    private fun legacySlotUpdate(slots: Array<SlotState>, x: Int?, y: Int?) {
        val st = slots[0]
        if (x != null) st.rawX = x
        if (y != null) st.rawY = y
    }

    private fun isMtCoordCode(code: Int): Boolean =
        code == 0x35 || code == 0x36 || code == 0x30 || code == 0x34

    private fun is64BitArch(): Boolean {
        val arch = (System.getProperty("os.arch") ?: "").lowercase()
        return arch.contains("64")
    }

    private fun decideStructSize(buf: ByteArray, total: Int, initial: Int): Int {
        fun plausibility(stride: Int): Float {
            if (total < stride * 4) return if (stride == initial) 1f else 0f
            var checked = 0
            var ok = 0
            var off = 0
            while (off + stride <= total && checked < 16) {
                val t = u16(buf, off + if (stride == 24) 16 else 8)
                val c = u16(buf, off + if (stride == 24) 18 else 10)
                if (t in 0..5 && c in 0..511) ok++
                checked++
                off += stride
            }
            return if (checked == 0) 1f else ok.toFloat() / checked
        }
        val p24 = plausibility(24)
        val p16 = plausibility(16)
        return when {
            p24 >= 0.75f && p24 >= p16 -> 24
            p16 >= 0.75f && p16 > p24 -> 16
            else -> initial
        }
    }

    private fun discoverTouchDevices(): List<DeviceSpec> {
        val dump = ShellCommandRunner.run("getevent -pl 2>/dev/null", 2500L)
        val candidates = ArrayList<DeviceSpec>()
        if (dump.isNotBlank() && !dump.startsWith("ERR:")) {
            val blocks = dump.split(Regex("(?=add device \\d+:)"))
            for (block in blocks) {
                if (!block.startsWith("add device")) continue
                val header = block.lineSequence().firstOrNull() ?: continue
                val path = Regex("""/dev/input/event\d+""").find(header)?.value ?: continue
                var name = ""
                for (line in block.lineSequence()) {
                    val t = line.trim()
                    if (t.startsWith("name:")) {
                        name = t.substringAfter("name:").trim().trim('"')
                        break
                    }
                }
                val lowerName = name.lowercase()
                val isDedicatedStylus = (lowerName.contains("stylus") || lowerName.contains("pen")) &&
                    !lowerName.contains("touch") && !lowerName.contains("finger") &&
                    !lowerName.contains("sec_touchscreen")
                if (isDedicatedStylus) continue
                val xRange = parseAbsRange(block, "ABS_MT_POSITION_X", 0x35)
                    ?: parseAbsRange(block, "ABS_X", 0x00)
                val yRange = parseAbsRange(block, "ABS_MT_POSITION_Y", 0x36)
                    ?: parseAbsRange(block, "ABS_Y", 0x01)
                if (xRange == null || yRange == null) continue
                val hasMtPos = block.contains("ABS_MT_POSITION_X") ||
                    Regex("""(?m)^\s*0035\s*:""", RegexOption.IGNORE_CASE).containsMatchIn(block)
                val hasSlot = block.contains("ABS_MT_SLOT") ||
                    Regex("""(?m)^\s*002f\s*:""", RegexOption.IGNORE_CASE).containsMatchIn(block)
                candidates.add(
                    DeviceSpec(
                        path = path,
                        name = name,
                        minX = xRange.first,
                        maxX = xRange.second,
                        minY = yRange.first,
                        maxY = yRange.second,
                        hasMtPosition = hasMtPos,
                        hasMtSlot = hasSlot
                    )
                )
            }
        }

        val sorted = candidates.sortedByDescending { scoreDevice(it) }.toMutableList()

        // 仅当 getevent 未发现任何触摸节点时，按 sysfs 设备名过滤补充触控节点（绝不盲开电源键/传感器节点）
        if (sorted.isEmpty()) {
            val dir = File("/dev/input")
            val nodes = dir.listFiles { f -> f.name.startsWith("event") }?.sortedBy { it.name } ?: emptyList()
            for (n in nodes) {
                val sysName = try {
                    File("/sys/class/input/${n.name}/device/name").readText().trim().lowercase()
                } catch (_: Throwable) {
                    ""
                }
                val looksTouch = sysName.contains("touch") || sysName.contains("ts") ||
                    sysName.contains("fts") || sysName.contains("goodix") ||
                    sysName.contains("synaptics") || sysName.contains("input_mt") ||
                    sysName.contains("sec_") || sysName.contains("hisi_ts")
                if (looksTouch) {
                    sorted.add(
                        DeviceSpec(
                            path = n.absolutePath,
                            name = sysName.ifEmpty { "touch_${n.name}" },
                            minX = 0,
                            maxX = 1080,
                            minY = 0,
                            maxY = 2400,
                            hasMtPosition = true,
                            hasMtSlot = true,
                            isFallbackRange = true
                        )
                    )
                }
            }
        }
        return sorted
    }

    private fun scoreDevice(d: DeviceSpec): Int {
        var score = if (d.hasMtSlot) 20 else if (d.hasMtPosition) 10 else 0
        val name = d.name.lowercase()
        if (name.contains("input_mt_wrapper")) score += 14
        if (name.contains("touch") || name.contains("ts") || name.contains("finger")) score += 10
        if (name.contains("goodix") || name.contains("synaptics") || name.contains("fts") ||
            name.contains("huawei") || name.contains("hisi") || name.contains("sec_")
        ) score += 8
        if (name.startsWith("extra_")) score -= 30
        if (name.contains("pen") || name.contains("stylus")) score -= 25
        if (name.contains("key") || name.contains("gpio")) score -= 15
        return score
    }

    private fun parseAbsRange(block: String, name: String, code: Int): Pair<Int, Int>? {
        val codeHex = String.format("%04x", code)
        val patterns = listOf(
            Regex("""${Regex.escape(name)}\s*\(${codeHex}\)\s*:\s*value\s+-?\d+,\s*min\s+(-?\d+),\s*max\s+(-?\d+)""", RegexOption.IGNORE_CASE),
            Regex("""${Regex.escape(name)}[^\n]*?min\s+(-?\d+),\s*max\s+(-?\d+)""", RegexOption.IGNORE_CASE),
            Regex("""(?m)^\s*${codeHex}\s*:\s*value\s+-?\d+,\s*min\s+(-?\d+),\s*max\s+(-?\d+)""", RegexOption.IGNORE_CASE),
            Regex("""(?m)^\s*${codeHex}\s*:[^\n]*?min\s+(-?\d+),\s*max\s+(-?\d+)""", RegexOption.IGNORE_CASE)
        )
        for (regex in patterns) {
            val m = regex.find(block) ?: continue
            val minV = m.groupValues[1].toIntOrNull()
            val maxV = m.groupValues[2].toIntOrNull()
            if (minV != null && maxV != null && maxV > minV) {
                return Pair(minV, maxV)
            }
        }
        return null
    }

    private fun normalize(raw: Int, min: Int, max: Int): Float {
        val span = (max - min).toFloat()
        if (span <= 1f) return (raw / 1080f).coerceIn(0f, 1f)
        return ((raw - min) / span).coerceIn(0f, 1f)
    }

    private fun u16(b: ByteArray, off: Int): Int {
        return (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
    }

    private fun i32(b: ByteArray, off: Int): Int {
        return (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() shl 24))
    }
}
