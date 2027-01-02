package com.gripsense.caller.engine

import java.util.Locale
import kotlin.math.hypot

/**
 * 个人训练轨迹样本（纯 Kotlin 数据类，供本地持久化、AIDL 传输与导出复用）。
 *
 * points 中每个元素为四元组：[相对首点时间戳ms(浮点), xNorm, yNorm, major]。
 * 标签 label 在手指按下轨迹开启瞬间绑定，整条轨迹生命周期内不随中途切换标签而改变，防止串标。
 */
data class PersonalTrainingSample(
    val sampleId: String,
    val label: String,
    val recordedAtMs: Long,
    val durationMs: Long,
    val screenWidthPx: Float,
    val screenHeightPx: Float,
    val points: List<FloatArray>,
    val sampleType: String = TYPE_TOUCH,
    val imuPoints: List<FloatArray> = emptyList()
) {
    val nPoints: Int get() = if (sampleType == TYPE_IMU) imuPoints.size else points.size

    fun clonePoints(): List<FloatArray> = points.map { it.copyOf() }

    fun toJson(): String {
        val sb = StringBuilder(256 + nPoints * 40)
        sb.append("{\"format\":\"gripsense_personal_v1\"")
        sb.append(",\"type\":\"").append(sampleType).append("\"")
        sb.append(",\"sample_id\":\"").append(sampleId).append("\"")
        sb.append(",\"label\":\"").append(label).append("\"")
        sb.append(",\"recorded_at_ms\":").append(recordedAtMs)
        sb.append(",\"duration_ms\":").append(durationMs)
        sb.append(",\"screen_w_px\":").append(fmt(screenWidthPx))
        sb.append(",\"screen_h_px\":").append(fmt(screenHeightPx))
        sb.append(",\"n_points\":").append(nPoints)
        if (sampleType == TYPE_IMU) {
            sb.append(",\"imu_points\":[")
            for (i in imuPoints.indices) {
                if (i > 0) sb.append(',')
                val p = imuPoints[i]
                sb.append('[').append(p[0].toLong()).append(',')
                sb.append(fmt(p[1])).append(',')
                sb.append(fmt(p[2])).append(',')
                sb.append(fmt(p[3])).append(',')
                sb.append(fmt(p[4])).append(',')
                sb.append(fmt(p[5])).append(',')
                sb.append(fmt(p[6])).append(']')
            }
            sb.append("]}")
        } else {
            sb.append(",\"points\":[")
            for (i in points.indices) {
                if (i > 0) sb.append(',')
                val p = points[i]
                sb.append('[').append(p[0].toLong()).append(',')
                sb.append(fmt(p[1])).append(',')
                sb.append(fmt(p[2])).append(',')
                sb.append(p[3].toInt()).append(']')
            }
            sb.append("]}")
        }
        return sb.toString()
    }

    companion object {
        const val TYPE_TOUCH: String = "touch"
        const val TYPE_IMU: String = "imu"

        private val RE_TYPE = Regex("\"type\"\\s*:\\s*\"([^\"]*)\"")
        private val RE_RECORDED_AT = Regex("\"recorded_at_ms\"\\s*:\\s*(-?\\d+)")
        private val RE_DURATION = Regex("\"duration_ms\"\\s*:\\s*(-?\\d+)")
        private val RE_SAMPLE_ID = Regex("\"sample_id\"\\s*:\\s*\"([^\"]*)\"")
        private val RE_LABEL = Regex("\"label\"\\s*:\\s*\"([^\"]*)\"")
        private val RE_POINTS = Regex("\"points\"\\s*:\\s*\\[(.*)\\]\\s*\\}\\s*$")
        private val RE_IMU_POINTS = Regex("\"imu_points\"\\s*:\\s*\\[(.*)\\]\\s*\\}\\s*$")
        private val RE_POINT_ITEM = Regex("\\[([^\\]]+)\\]")
        private val RE_SCREEN_W = Regex("\"screen_w_px\"\\s*:\\s*(-?[0-9.]+)")
        private val RE_SCREEN_H = Regex("\"screen_h_px\"\\s*:\\s*(-?[0-9.]+)")

        private fun fmt(v: Float): String =
            if (v.isFinite()) String.format(Locale.US, "%.5f", v) else "0.00000"

        /** 解析本类导出的 JSON 字符串（供 App 重启恢复本地文件与主进程解析 AIDL 拉回数据）。 */
        fun fromJson(json: String): PersonalTrainingSample? {
            return try {
                fun longOf(m: MatchResult?): Long = m?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                fun strOf(m: MatchResult?): String = m?.groupValues?.get(1) ?: ""
                val label = strOf(RE_LABEL.find(json))
                if (label != "left" && label != "right") return null
                val recordedAt = longOf(RE_RECORDED_AT.find(json))
                val sid = strOf(RE_SAMPLE_ID.find(json)).ifBlank { "s_${recordedAt}" }
                val type = strOf(RE_TYPE.find(json)).ifBlank { TYPE_TOUCH }
                val sw = RE_SCREEN_W.find(json)?.groupValues?.get(1)?.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f } ?: 1080f
                val sh = RE_SCREEN_H.find(json)?.groupValues?.get(1)?.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f } ?: 2340f
                if (type == TYPE_IMU) {
                    val imuRaw = RE_IMU_POINTS.find(json)?.groupValues?.get(1) ?: return null
                    val imu = ArrayList<FloatArray>()
                    for (pm in RE_POINT_ITEM.findAll(imuRaw)) {
                        val parts = pm.groupValues[1].split(",")
                        if (parts.size >= 7) {
                            val vals = FloatArray(7)
                            var ok = true
                            for (k in 0 until 7) {
                                val v = parts[k].trim().toFloatOrNull()
                                if (v == null || !v.isFinite()) { ok = false; break }
                                vals[k] = v
                            }
                            if (ok) imu.add(vals)
                        }
                    }
                    if (imu.isEmpty()) return null
                    return PersonalTrainingSample(
                        sampleId = sid,
                        label = label,
                        recordedAtMs = recordedAt,
                        durationMs = longOf(RE_DURATION.find(json)),
                        screenWidthPx = sw,
                        screenHeightPx = sh,
                        points = emptyList(),
                        sampleType = TYPE_IMU,
                        imuPoints = imu
                    )
                }
                val ptsRaw = RE_POINTS.find(json)?.groupValues?.get(1) ?: return null
                val pts = ArrayList<FloatArray>()
                for (pm in RE_POINT_ITEM.findAll(ptsRaw)) {
                    val parts = pm.groupValues[1].split(",")
                    if (parts.size >= 4) {
                        val t = parts[0].trim().toFloatOrNull() ?: continue
                        val x = parts[1].trim().toFloatOrNull() ?: continue
                        val y = parts[2].trim().toFloatOrNull() ?: continue
                        val maj = parts[3].trim().toFloatOrNull() ?: 0f
                        if (!t.isFinite() || !x.isFinite() || !y.isFinite()) continue
                        pts.add(floatArrayOf(t, x, y, maj))
                    }
                }
                if (pts.isEmpty()) return null
                PersonalTrainingSample(
                    sampleId = sid,
                    label = label,
                    recordedAtMs = recordedAt,
                    durationMs = longOf(RE_DURATION.find(json)),
                    screenWidthPx = sw,
                    screenHeightPx = sh,
                    points = pts,
                    sampleType = TYPE_TOUCH
                )
            } catch (_: Throwable) {
                null
            }
        }

        /** 生成 CSV（长表格式，每点/每帧一行，便于 pandas / Excel 直接读取按 sample_id 分组）。 */
        fun toCsv(samples: List<PersonalTrainingSample>): String {
            val hasImu = samples.any { it.sampleType == TYPE_IMU }
            val sb = StringBuilder(1024)
            if (hasImu) {
                sb.append("sample_id,label,point_index,t_rel_ms,x_norm,y_norm,major,screen_w_px,screen_h_px,sample_type,ax,ay,az,gx,gy,gz\n")
            } else {
                sb.append("sample_id,label,point_index,t_rel_ms,x_norm,y_norm,major,screen_w_px,screen_h_px\n")
            }
            for (s in samples) {
                if (s.sampleType == TYPE_IMU) {
                    for (i in s.imuPoints.indices) {
                        val p = s.imuPoints[i]
                        sb.append(s.sampleId).append(',')
                        sb.append(s.label).append(',')
                        sb.append(i).append(',')
                        sb.append(p[0].toLong()).append(",,,0,")
                        sb.append(fmt(s.screenWidthPx)).append(',')
                        sb.append(fmt(s.screenHeightPx)).append(',')
                        sb.append(TYPE_IMU).append(',')
                        sb.append(fmt(p[1])).append(',')
                        sb.append(fmt(p[2])).append(',')
                        sb.append(fmt(p[3])).append(',')
                        sb.append(fmt(p[4])).append(',')
                        sb.append(fmt(p[5])).append(',')
                        sb.append(fmt(p[6])).append('\n')
                    }
                } else {
                    for (i in s.points.indices) {
                        val p = s.points[i]
                        sb.append(s.sampleId).append(',')
                        sb.append(s.label).append(',')
                        sb.append(i).append(',')
                        sb.append(p[0].toLong()).append(',')
                        sb.append(fmt(p[1])).append(',')
                        sb.append(fmt(p[2])).append(',')
                        sb.append(p[3].toInt()).append(',')
                        sb.append(fmt(s.screenWidthPx)).append(',')
                        sb.append(fmt(s.screenHeightPx))
                        if (hasImu) sb.append(',').append(TYPE_TOUCH).append(",,,,,,")
                        sb.append('\n')
                    }
                }
            }
            return sb.toString()
        }
    }
}

/**
 * 个人训练触控轨迹记录器（纯 Kotlin 内核，可在任意进程内存运行，JVM 可单测）。
 *
 * - 按硬件 slot 跟踪手指；轨迹标签在首点按下时绑定；
 * - 手指抬起（slot 消失）、换指（trackingId 变化）或停顿超时 400ms 自动结算；
 * - 停止采集（activeLabel = null）时不再开新轨迹，但已开启的旧轨迹继续跟踪到抬起并正常结算，不丢最后一笔。
 */
class PersonalTraceRecorder(
    private val minPoints: Int = 4,
    private val minChordW: Float = 0.020f,
    private val timeoutMs: Long = 400L,
    private val maxPending: Int = 1000
) {
    @Volatile
    var activeLabel: String? = null

    private class ActiveTrace(
        val label: String,
        val screenW: Float,
        val screenH: Float,
        val trackingId: Int,
        val startMs: Long
    ) {
        val raw = ArrayList<FloatArray>(64)
        var lastMs: Long = startMs

        fun add(nowMs: Long, x: Float, y: Float, major: Int) {
            lastMs = nowMs
            // 超长连续按压/画圈保护：原始点列达 2400 点后隔点抽稀一半，保留全路径与首尾相对时间，杜绝无限吃内存
            if (raw.size >= 2400) {
                val compact = ArrayList<FloatArray>(1200)
                var i = 0
                while (i < raw.size) {
                    compact.add(raw[i])
                    i += 2
                }
                raw.clear()
                raw.addAll(compact)
            }
            raw.add(floatArrayOf((nowMs - startMs).toFloat(), x, y, major.toFloat()))
        }
    }

    private val lock = Any()
    private val traces = HashMap<Int, ActiveTrace>()
    private val pending = ArrayList<PersonalTrainingSample>()
    private var counter: Long = 0L

    fun onFrame(points: List<RawTouchPoint>, nowMs: Long, screenW: Float, screenH: Float) {
        synchronized(lock) {
            // 1. 超时轨迹先结算
            val it = traces.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (nowMs - e.value.lastMs > timeoutMs) {
                    finishTrace(e.key, e.value)
                    it.remove()
                }
            }

            // 2. 帧内有效点按 slot 去重（保留同 slot 最后一个）
            val bySlot = HashMap<Int, RawTouchPoint>()
            for (p in points) {
                if (p.xNorm in -0.05f..1.05f && p.yNorm in -0.05f..1.05f) {
                    bySlot[p.slot] = p
                }
            }

            // 3. 不在当前帧的轨迹视为已抬手
            val presentSlots = bySlot.keys
            val sit = traces.entries.iterator()
            while (sit.hasNext()) {
                val e = sit.next()
                if (e.key !in presentSlots) {
                    finishTrace(e.key, e.value)
                    sit.remove()
                }
            }

            // 4. 更新或新建轨迹
            for ((slot, p) in bySlot) {
                val existing = traces[slot]
                if (existing == null) {
                    val lbl = activeLabel
                    if (lbl != null) {
                        val tr = ActiveTrace(lbl, screenW, screenH, p.trackingId, nowMs)
                        tr.add(nowMs, p.xNorm, p.yNorm, p.major)
                        traces[slot] = tr
                    }
                } else if (existing.trackingId != p.trackingId) {
                    finishTrace(slot, existing)
                    val lbl = activeLabel
                    if (lbl != null) {
                        val tr = ActiveTrace(lbl, screenW, screenH, p.trackingId, nowMs)
                        tr.add(nowMs, p.xNorm, p.yNorm, p.major)
                        traces[slot] = tr
                    } else {
                        traces.remove(slot)
                    }
                } else {
                    existing.add(nowMs, p.xNorm, p.yNorm, p.major)
                }
            }
        }
    }

    private fun finishTrace(slot: Int, tr: ActiveTrace) {
        if (tr.raw.size < minPoints) return
        val first = tr.raw.first()
        val last = tr.raw.last()
        val chord = hypot((last[1] - first[1]) * tr.screenW, (last[2] - first[2]) * tr.screenW)
        var pathLen = 0.0
        for (i in 1 until tr.raw.size) {
            val dx = (tr.raw[i][1] - tr.raw[i - 1][1]) * tr.screenW
            val dy = (tr.raw[i][2] - tr.raw[i - 1][2]) * tr.screenW
            pathLen += hypot(dx, dy)
        }
        if (chord < minChordW * tr.screenW && pathLen < minChordW * 1.6 * tr.screenW) return

        // 超长轨迹均匀抽稀到最多 400 点，控制导出体积
        val pts: List<FloatArray> = if (tr.raw.size <= 400) {
            tr.raw.map { it.copyOf() }
        } else {
            val out = ArrayList<FloatArray>(400)
            for (i in 0 until 400) {
                val idx = (i.toLong() * (tr.raw.size - 1) / 399L).toInt()
                out.add(tr.raw[idx].copyOf())
            }
            out
        }
        counter++
        val sid = "s${tr.startMs}_${slot}_${counter}"
        pending.add(
            PersonalTrainingSample(
                sampleId = sid,
                label = tr.label,
                recordedAtMs = tr.startMs,
                durationMs = (tr.lastMs - tr.startMs).coerceAtLeast(0L),
                screenWidthPx = tr.screenW,
                screenHeightPx = tr.screenH,
                points = pts
            )
        )
        // 待取队列硬上限（防远端长时间未被主进程拉取导致 OOM），超出时丢弃最旧未取样本
        while (pending.size > maxPending) {
            pending.removeAt(0)
        }
    }

    /** 排空当前已结算样本（线程安全，适合 AIDL 返回或主进程批量落盘）。 */
    fun drainSamples(maxCount: Int = 200): List<PersonalTrainingSample> {
        synchronized(lock) {
            if (pending.isEmpty()) return emptyList()
            val n = minOf(maxCount, pending.size)
            val out = ArrayList<PersonalTrainingSample>(n)
            for (i in 0 until n) out.add(pending[i])
            repeat(n) { pending.removeAt(0) }
            return out
        }
    }

    /** 强制结算所有尚未抬手的活动轨迹并返回（用于停止采集或排空）。 */
    fun flushAndDrain(): List<PersonalTrainingSample> {
        synchronized(lock) {
            val entries = traces.entries.toList()
            traces.clear()
            for ((slot, tr) in entries) {
                finishTrace(slot, tr)
            }
            return drainSamples(Int.MAX_VALUE)
        }
    }

    fun pendingCount(): Int = synchronized(lock) { pending.size }
    /** 结算超过 timeoutMs 未更新的轨迹（不中断仍在持续上报的活动轨迹）。 */
    fun expireStale(nowMs: Long) {
        synchronized(lock) {
            val it = traces.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (nowMs - e.value.lastMs > timeoutMs) {
                    finishTrace(e.key, e.value)
                    it.remove()
                }
            }
        }
    }

    /** 将仍在屏上的活动轨迹结算移入待取队列（不清空已有待取队列），配合 drainSamples 分批取走。 */
    fun finishActiveToPending() {
        synchronized(lock) {
            val entries = traces.entries.toList()
            traces.clear()
            for ((slot, tr) in entries) {
                finishTrace(slot, tr)
            }
        }
    }

    /** 清空未结算轨迹与未取走样本（用于用户点击「清空数据」后通知远端丢弃残留）。 */
    fun clearAll() {
        synchronized(lock) {
            traces.clear()
            pending.clear()
        }
    }
}
