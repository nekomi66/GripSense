package com.gripsense.caller.engine

import com.gripsense.caller.statemachine.HandSide
import kotlin.math.max
import kotlin.math.min

/** 握持侧观测值。UNKNOWN 表示证据不足、无法判定，不计入任何一侧。 */
enum class GripSide { LEFT, RIGHT, UNKNOWN }

/** 健康提醒类型。 */
enum class GripReminderType { SWITCH_HAND, TAKE_BREAK }

/** 一条健康提醒。[activeMs] 为触发时对应的活跃时长（连续同手或连续使用）。 */
data class GripReminder(
    val type: GripReminderType,
    val side: GripSide,
    val activeMs: Long,
    val message: String
)

/**
 * 握姿健康统计快照（当日）。
 *
 * @property leftRatio 左手活跃握持占比 0..1，无数据时为 0
 * @property hourlyActiveMs 24 个时段的活跃握持毫秒数（本地时区）
 * @property currentStreakActiveMs 当前连续同手活跃握持时长
 */
data class GripHealthSnapshot(
    val dayKey: Long,
    val leftMs: Long,
    val rightMs: Long,
    val leftRatio: Float,
    val rightRatio: Float,
    val switchCount: Int,
    val totalActiveMs: Long,
    val currentSide: GripSide,
    val currentStreakActiveMs: Long,
    val longestStreakMs: Long,
    val sessionActiveMs: Long,
    val hourlyActiveMs: List<Long>
)

/**
 * 握姿健康统计引擎：左右手使用比例、握持时长、换手次数、休息/换手提醒判定。
 *
 * 纯 Kotlin、无 Android 依赖。输入是带时间戳的事件流，输出快照与提醒。
 *
 * 防误统计设计：
 * - UNKNOWN 或置信度低于 [Config.minConfidence] 的观测不计入任何一侧；
 * - 只有「活跃租约」内的时间才算握持：每次触摸活跃事件把租约延长
 *   [Config.touchActiveWindowMs]，长时间无触摸（看视频把手机放桌上等）自动停计；
 * - 息屏立即停计，亮屏后需新的触摸活跃才恢复；
 * - 换手需新侧持续 [Config.minDwellMs] 才确认，防识别抖动刷换手次数，
 *   确认前的短暂时间仍记在旧侧（保守）；
 * - 跨天自动重置当日统计（连续同手时长保留，避免午夜误清提醒状态）。
 *
 * 时间以毫秒 epoch 传入；[Config.zoneOffsetMs] 决定「一天」与小时桶的边界，
 * 默认 UTC+8，集成时可传 TimeZone.getDefault().getOffset(now)。
 *
 * 线程：非线程安全，集成时请在单一线程（主线程/运行时线程）调用。
 */
class GripHealthStats(
    private val config: Config = Config()
) {
    data class Config(
        /** 观测置信度下限，低于此值按 UNKNOWN 处理。 */
        val minConfidence: Float = 0.5f,
        /** 一次触摸活跃后，之后多久内算「活跃握持」。 */
        val touchActiveWindowMs: Long = 60_000L,
        /** 换手确认所需的最小持续时间，防抖。 */
        val minDwellMs: Long = 2_000L,
        /** 连续同手活跃握持达到此时长，建议换手。默认 20 分钟。 */
        val switchHandThresholdMs: Long = 20 * 60_000L,
        /** 连续活跃使用达到此时长，建议休息。默认 45 分钟。 */
        val takeBreakThresholdMs: Long = 45 * 60_000L,
        /** 非活跃间隔达到此时长，视为已休息，连续使用计时清零。默认 5 分钟。 */
        val breakResetIdleMs: Long = 5 * 60_000L,
        /** 同类提醒的最小间隔，避免反复打扰。默认 10 分钟。 */
        val reminderCooldownMs: Long = 10 * 60_000L,
        /** 时区偏移（毫秒），决定跨天与小时桶。默认 UTC+8。 */
        val zoneOffsetMs: Long = 8 * 3_600_000L
    )

    // 当日统计
    private var dayKey: Long = Long.MIN_VALUE
    private var leftMs: Long = 0
    private var rightMs: Long = 0
    private var switchCount: Int = 0
    private val hourlyActiveMs = LongArray(24)
    private var longestStreakMs: Long = 0

    // 当前状态
    private var currentSide: GripSide = GripSide.UNKNOWN
    private var pendingSide: GripSide = GripSide.UNKNOWN
    private var pendingSinceMs: Long = 0
    private var streakActiveMs: Long = 0
    private var sessionActiveMs: Long = 0
    private var screenOn: Boolean = true
    private var activeUntilMs: Long = Long.MIN_VALUE
    private var lastTickMs: Long = Long.MIN_VALUE
    private var lastActiveEndMs: Long = Long.MIN_VALUE / 4

    // 提醒冷却
    private var lastSwitchReminderMs: Long = Long.MIN_VALUE / 4
    private var lastBreakReminderMs: Long = Long.MIN_VALUE / 4

    // ---------- 事件输入 ----------

    /**
     * 握持侧观测。集成点：CallRuntime 侧别提交/融合引擎输出变化时调用，
     * 也可以周期性喂当前判定（如每秒一次），引擎内部做防抖与计时。
     */
    fun onSideEvent(timestampMs: Long, side: GripSide, confidence: Float) {
        advanceTo(timestampMs)
        val effective = if (confidence >= config.minConfidence) side else GripSide.UNKNOWN
        when {
            effective == GripSide.UNKNOWN -> {
                // 证据消失：取消待确认换手，但不立刻清当前侧；
                // 若长时间 UNKNOWN，活跃租约到期后自然停计。
                pendingSide = GripSide.UNKNOWN
            }
            effective == currentSide -> pendingSide = GripSide.UNKNOWN
            currentSide == GripSide.UNKNOWN -> {
                // 首次确定侧别：直接采纳，不算换手。
                currentSide = effective
                streakActiveMs = 0
                pendingSide = GripSide.UNKNOWN
            }
            else -> {
                if (pendingSide != effective) {
                    pendingSide = effective
                    pendingSinceMs = timestampMs
                }
                maybeConfirmPending(timestampMs)
            }
        }
    }

    /** HandSide 便捷重载（CallRuntime 内部类型）。 */
    fun onSideEvent(timestampMs: Long, side: HandSide?, confidence: Float) {
        onSideEvent(
            timestampMs,
            when (side) {
                HandSide.LEFT -> GripSide.LEFT
                HandSide.RIGHT -> GripSide.RIGHT
                null -> GripSide.UNKNOWN
            },
            confidence
        )
    }

    /** 触摸活跃心跳：有真实触摸/滑动时调用，延长活跃租约。 */
    fun onTouchActivity(timestampMs: Long) {
        advanceTo(timestampMs)
        if (screenOn) {
            activeUntilMs = max(activeUntilMs, timestampMs + config.touchActiveWindowMs)
        }
    }

    /** 息屏/亮屏。息屏立即停计并作废活跃租约；亮屏不自动恢复，需新的触摸活跃。 */
    fun onScreenInteractive(timestampMs: Long, interactive: Boolean) {
        advanceTo(timestampMs)
        screenOn = interactive
        if (!interactive) activeUntilMs = Long.MIN_VALUE
    }

    // ---------- 输出 ----------

    /** 当前快照。会先把计时推进到 [nowMs]（含待确认换手的到期确认）。 */
    fun snapshot(nowMs: Long): GripHealthSnapshot {
        advanceTo(nowMs)
        maybeConfirmPending(nowMs)
        val total = leftMs + rightMs
        return GripHealthSnapshot(
            dayKey = dayKey,
            leftMs = leftMs,
            rightMs = rightMs,
            leftRatio = if (total > 0) leftMs.toFloat() / total else 0f,
            rightRatio = if (total > 0) rightMs.toFloat() / total else 0f,
            switchCount = switchCount,
            totalActiveMs = total,
            currentSide = currentSide,
            currentStreakActiveMs = streakActiveMs,
            longestStreakMs = max(longestStreakMs, streakActiveMs),
            sessionActiveMs = sessionActiveMs,
            hourlyActiveMs = hourlyActiveMs.toList()
        )
    }

    /**
     * 判定当前是否应提醒。返回的提醒会记入冷却期，同类提醒
     * [Config.reminderCooldownMs] 内不重复返回；换手后换手提醒冷却清零。
     * 集成时建议每 30~60 秒或侧别变化时调用一次。
     */
    fun evaluateReminders(nowMs: Long): List<GripReminder> {
        advanceTo(nowMs)
        maybeConfirmPending(nowMs)
        val out = mutableListOf<GripReminder>()
        if (currentSide != GripSide.UNKNOWN &&
            streakActiveMs >= config.switchHandThresholdMs &&
            nowMs - lastSwitchReminderMs >= config.reminderCooldownMs
        ) {
            lastSwitchReminderMs = nowMs
            val other = if (currentSide == GripSide.LEFT) "右手" else "左手"
            out += GripReminder(
                GripReminderType.SWITCH_HAND, currentSide, streakActiveMs,
                "已连续用${if (currentSide == GripSide.LEFT) "左" else "右"}手握持较久，换$other 握一会儿吧"
            )
        }
        if (sessionActiveMs >= config.takeBreakThresholdMs &&
            nowMs - lastBreakReminderMs >= config.reminderCooldownMs
        ) {
            lastBreakReminderMs = nowMs
            out += GripReminder(
                GripReminderType.TAKE_BREAK, currentSide, sessionActiveMs,
                "已连续使用较久，放下手机活动一下手腕和眼睛吧"
            )
        }
        return out
    }

    // ---------- 序列化（供 PrefsRepository 存一个字符串） ----------

    /**
     * 紧凑编码当日状态。格式 v2（兼容 v1 解码），分号分隔，小时桶逗号分隔。
     * 注意：恢复后活跃租约不保留（进程重启后需新的触摸活跃才继续计时），
     * 这是刻意的防误统计：重启间隔不应被算成握持。
     */
    fun encode(): String {
        val hourly = hourlyActiveMs.joinToString(",")
        return listOf(
            "v2", dayKey, leftMs, rightMs, switchCount, hourly,
            currentSide.name, streakActiveMs, longestStreakMs, sessionActiveMs,
            lastSwitchReminderMs, lastBreakReminderMs, lastActiveEndMs
        ).joinToString(";")
    }

    /** 从 [encode] 的字符串恢复；格式不符时静默保持原状态（原子解析），返回是否成功。 */
    fun decode(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return try {
            val p = text.split(";")
            val isV2 = p.size == 13 && p[0] == "v2"
            val isV1 = p.size == 12 && p[0] == "v1"
            if (!isV2 && !isV1) return false

            val parsedDayKey = p[1].toLong()
            val parsedLeftMs = p[2].toLong().coerceAtLeast(0)
            val parsedRightMs = p[3].toLong().coerceAtLeast(0)
            val parsedSwitchCount = p[4].toInt().coerceAtLeast(0)
            val parsedHourly = p[5].split(",").map { it.toLong().coerceAtLeast(0) }
            if (parsedHourly.size != 24) return false
            val parsedSide = GripSide.valueOf(p[6])
            val parsedStreakMs = p[7].toLong().coerceAtLeast(0)
            val parsedLongestStreakMs = p[8].toLong().coerceAtLeast(0)
            val parsedSessionMs = if (isV2) p[9].toLong().coerceAtLeast(0) else 0L
            val parsedLastSwitchRemMs = p[10].toLong()
            val parsedLastBreakRemMs = p[11].toLong()
            val parsedLastActiveEndMs = if (isV2) p[12].toLong() else Long.MIN_VALUE / 4

            // 全部解析校验通过后再原子写入实例状态
            dayKey = parsedDayKey
            leftMs = parsedLeftMs
            rightMs = parsedRightMs
            switchCount = parsedSwitchCount
            parsedHourly.forEachIndexed { i, v -> hourlyActiveMs[i] = v }
            currentSide = parsedSide
            streakActiveMs = parsedStreakMs
            longestStreakMs = parsedLongestStreakMs
            sessionActiveMs = parsedSessionMs
            lastSwitchReminderMs = parsedLastSwitchRemMs
            lastBreakReminderMs = parsedLastBreakRemMs
            // 恢复后不继承活跃租约与计时锚点，下一个事件重新起算。
            activeUntilMs = Long.MIN_VALUE
            lastTickMs = Long.MIN_VALUE
            lastActiveEndMs = parsedLastActiveEndMs
            pendingSide = GripSide.UNKNOWN
            true
        } catch (_: Exception) {
            false
        }
    }

    // ---------- 内部计时 ----------

    private fun dayKeyOf(tsMs: Long): Long =
        Math.floorDiv(tsMs + config.zoneOffsetMs, DAY_MS)

    private fun hourOf(tsMs: Long): Int =
        (Math.floorMod(tsMs + config.zoneOffsetMs, DAY_MS) / HOUR_MS).toInt()

    /** 把计时推进到 [tsMs]：结算 [lastTick, ts] 内真正活跃的区间。 */
    private fun advanceTo(tsMs: Long) {
        if (dayKey == Long.MIN_VALUE) dayKey = dayKeyOf(tsMs)
        if (lastTickMs == Long.MIN_VALUE) {
            lastTickMs = tsMs
            rollDayIfNeeded(tsMs)
            return
        }
        if (tsMs <= lastTickMs) return

        var cursor = lastTickMs
        // 活跃区间与 [cursor, ts] 的交集；息屏或侧别未知时为空。
        val activeEnd = if (screenOn && currentSide != GripSide.UNKNOWN) {
            min(tsMs, activeUntilMs)
        } else {
            Long.MIN_VALUE
        }
        if (activeEnd > cursor) {
            // 长时间非活跃后恢复：连续使用计时清零（视为已休息）。
            if (lastActiveEndMs != Long.MIN_VALUE / 4 &&
                cursor - lastActiveEndMs >= config.breakResetIdleMs
            ) {
                sessionActiveMs = 0
            }
            while (cursor < activeEnd) {
                // 待确认换手到期点：到期前记旧侧、到期后记新侧，避免整段误记。
                val confirmAt = if (pendingSide != GripSide.UNKNOWN &&
                    pendingSide != currentSide
                ) {
                    pendingSinceMs + config.minDwellMs
                } else {
                    Long.MAX_VALUE
                }
                if (confirmAt <= cursor) {
                    rollDayIfNeeded(cursor)
                    maybeConfirmPending(cursor)
                    continue
                }
                // 按小时/天边界切分，保证小时桶与跨天重置准确。
                val local = cursor + config.zoneOffsetMs
                val nextHourBoundary = (Math.floorDiv(local, HOUR_MS) + 1) * HOUR_MS - config.zoneOffsetMs
                val segEnd = min(min(activeEnd, nextHourBoundary), confirmAt)
                rollDayIfNeeded(cursor)
                val dur = segEnd - cursor
                if (dur > 0) accrue(dur, hourOf(cursor))
                cursor = segEnd
                if (cursor >= confirmAt) {
                    rollDayIfNeeded(cursor)
                    maybeConfirmPending(cursor)
                }
            }
            lastActiveEndMs = activeEnd
            // 活跃段结束后若已闲置足够久，连续使用计时清零（视为已休息）。
            if (tsMs - lastActiveEndMs >= config.breakResetIdleMs) {
                sessionActiveMs = 0
            }
        } else if (lastActiveEndMs != Long.MIN_VALUE / 4 &&
            tsMs - lastActiveEndMs >= config.breakResetIdleMs
        ) {
            sessionActiveMs = 0
        }
        rollDayIfNeeded(tsMs)
        lastTickMs = tsMs
    }

    private fun accrue(durationMs: Long, hour: Int) {
        when (currentSide) {
            GripSide.LEFT -> leftMs += durationMs
            GripSide.RIGHT -> rightMs += durationMs
            GripSide.UNKNOWN -> return
        }
        hourlyActiveMs[hour] += durationMs
        streakActiveMs += durationMs
        sessionActiveMs += durationMs
        if (streakActiveMs > longestStreakMs) longestStreakMs = streakActiveMs
    }

    private fun rollDayIfNeeded(tsMs: Long) {
        val key = dayKeyOf(tsMs)
        if (key != dayKey) {
            dayKey = key
            leftMs = 0
            rightMs = 0
            switchCount = 0
            hourlyActiveMs.fill(0)
            longestStreakMs = 0
            // streak/session 保留：跨午夜的连续使用仍应触发提醒。
        }
    }

    private fun maybeConfirmPending(nowMs: Long) {
        if (pendingSide == GripSide.UNKNOWN || pendingSide == currentSide) return
        if (nowMs - pendingSinceMs < config.minDwellMs) return
        currentSide = pendingSide
        pendingSide = GripSide.UNKNOWN
        switchCount++
        streakActiveMs = 0
        lastSwitchReminderMs = Long.MIN_VALUE / 4 // 换手后重新允许提醒
    }

    private companion object {
        const val HOUR_MS = 3_600_000L
        const val DAY_MS = 24 * HOUR_MS
    }
}
