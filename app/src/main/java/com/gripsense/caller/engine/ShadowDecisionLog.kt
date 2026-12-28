package com.gripsense.caller.engine

import com.gripsense.caller.statemachine.HandSide

/**
 * 影子模式决策日志：只记录、不影响决策。用于度量误切换与用户纠正率，
 * 回答「模型到底有没有用」而不是靠离线准确率自嗨。
 * 脱敏：只存时间戳、侧别、手动/自动标记与置信度，不存号码/内容。
 */
class ShadowDecisionLog(private val capacity: Int = 500) {

    data class Event(
        val tsMs: Long,
        val side: HandSide,
        val manual: Boolean,
        val confidence: Float
    )

    private val events = ArrayDeque<Event>()

    @Synchronized
    fun record(tsMs: Long, side: HandSide, manual: Boolean, confidence: Float) {
        events.addLast(Event(tsMs, side, manual, confidence.coerceIn(0f, 1f)))
        while (events.size > capacity) events.removeFirst()
    }

    data class Stats(
        val autoSwitches: Int,
        val manualSwitches: Int,
        /** 自动切换后 5 秒内被用户手动切回的次数（误切换代理指标） */
        val corrections: Int,
        val correctionRate: Float
    )

    @Synchronized
    fun stats(correctionWindowMs: Long = 5_000L): Stats {
        val list = events.toList()
        var auto = 0
        var manual = 0
        var corrections = 0
        for (i in list.indices) {
            val e = list[i]
            if (e.manual) manual++ else auto++
            if (!e.manual) {
                val next = list.getOrNull(i + 1)
                if (next != null && next.manual && next.side != e.side &&
                    next.tsMs - e.tsMs in 0..correctionWindowMs
                ) corrections++
            }
        }
        return Stats(auto, manual, corrections, if (auto == 0) 0f else corrections.toFloat() / auto)
    }

    @Synchronized
    fun encode(): String = events.joinToString(";") {
        "${it.tsMs},${if (it.side == HandSide.LEFT) 0 else 1},${if (it.manual) 1 else 0},${(it.confidence * 100).toInt()}"
    }

    @Synchronized
    fun decode(data: String?) {
        events.clear()
        if (data.isNullOrBlank()) return
        for (part in data.split(";")) {
            val f = part.split(",")
            if (f.size != 4) continue
            val ts = f[0].toLongOrNull() ?: continue
            val side = if (f[1] == "0") HandSide.LEFT else HandSide.RIGHT
            val manual = f[2] == "1"
            val conf = (f[3].toIntOrNull() ?: 0) / 100f
            events.addLast(Event(ts, side, manual, conf))
            while (events.size > capacity) events.removeFirst()
        }
    }

    @Synchronized
    fun clear() = events.clear()
}
